"""Explicit installs in a private user cache. No global environment changes."""

import hashlib
from importlib import metadata
import json
import os
from pathlib import Path
import platform
import shutil
import stat
import subprocess
import sys
import sysconfig
import tarfile
import tempfile
from urllib.request import urlopen
import venv
import zipfile


HERE = Path(__file__).resolve().parent
SLANG = json.loads((HERE / "slang.lock.json").read_text())
PACKAGES = ("slang", "cuda", "webgpu", "vcpkg", "validators", "dxc", "renderdoc", "naga")
NAGA = "30.0.2"
NAGA_SHA = "473dda3f32f3e73239cc348210f8ad88e52995749f0a7c0ce14093039534b140"
RENDERDOC = "200361c2761da1ca77a2acfe0c37e8db5839ba7cb9f204e8394d66dad7e6336a"
# RenderDoc 1.47 embeds Python 3.8. Its _ctypes module still links libffi.so.6.
LIBFFI = "d4d748d897e8e53aa239ead23a18724a1a30085cc6ca41a8c31b3b1e1b3452f4"
# NVIDIA redistrib_12.9.1.json, matching the CUDA wheels in cuda.lock.
CUDA_REDIST = {
    "cuda_nvcc": ("12.9.86", "7a1a5b652e5ef85c82b721d10672fc9a2dbaab44e9bd3c65a69517bf53998c35"),
    "cuda_cccl": ("12.9.27", "8b1a5095669e94f2f9afd7715533314d418179e9452be61e2fde4c82a3e542aa"),
}
DXC = {
    "linux-x86_64": ("linux_dxc_2026_11_25.x86_x64.tar.gz",
                     "71ee050836a94a9086dd8dfae37c7aa82e7bec55743f4601c3c38d6fb648f005"),
    "windows-x86_64": ("dxc_2026_11_26.zip",
                       "c3a3a2ae487b80907671eb2b141749a875fe316f50de228d1bf20eb96374f113"),
}
BASELINE = json.loads((HERE.parents[1] / "vcpkg.json").read_text())["builtin-baseline"]
VALIDATORS = ("spirv-as", "spirv-dis", "spirv-opt", "spirv-val", "glslangValidator")


def host():
    system = {"darwin": "macos", "win32": "windows"}.get(sys.platform, sys.platform)
    machine = platform.machine().lower()
    return system + "-" + {"amd64": "x86_64", "arm64": "aarch64"}.get(machine, machine)


def cache():
    if os.environ.get("SLANG_VERIFY_CACHE"):
        return Path(os.environ["SLANG_VERIFY_CACHE"]).expanduser().absolute()
    if sys.platform == "win32":
        base = Path(os.environ.get("LOCALAPPDATA", Path.home() / "AppData/Local"))
    elif sys.platform == "darwin":
        base = Path.home() / "Library/Caches"
    else:
        base = Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache"))
    return base / "slang-verification"


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def destination(name):
    if name in ("vcpkg", "validators"):
        key = BASELINE
    elif name == "naga":
        if host() != "linux-x86_64":
            raise ValueError("managed Naga requires Linux x86-64")
        key = NAGA_SHA
    elif name == "renderdoc":
        if host() != "linux-x86_64":
            raise ValueError("managed RenderDoc requires Linux x86-64")
        key = hashlib.sha256((RENDERDOC + LIBFFI).encode()).hexdigest()
    elif name == "dxc":
        if host() not in DXC:
            raise ValueError(f"no pinned DXC for {host()}")
        key = DXC[host()][1]
    elif name == "slang":
        key = SLANG["sha256"].get(host())
        if not key:
            raise ValueError(f"no Slang distribution for {host()}")
        if host() == "linux-x86_64":
            key += "-preview"
    else:
        if host() != "linux-x86_64" or not (12 <= sys.version_info.minor <= 14):
            raise ValueError(f"{name} requires Linux x86-64 and CPython 3.12–3.14")
        inputs = (HERE / f"{name}.lock").read_bytes()
        if name == "cuda":
            inputs += json.dumps(CUDA_REDIST, sort_keys=True).encode()
        key = sysconfig.get_config_var("SOABI") + "-" + hashlib.sha256(inputs).hexdigest()
    return cache() / host() / name / key


def inventory(root):
    files = {}
    for path in sorted(root.rglob("*")):
        if path == root / "inventory.json":
            continue
        key = path.relative_to(root).as_posix()
        if path.is_symlink():
            files[key] = "link:" + str(path.readlink())
        elif path.is_file():
            files[key] = digest(path)
    return files


def installed(name):
    root = destination(name)
    if not root.exists():
        return None
    if name == "vcpkg":
        binary = root / ("vcpkg.exe" if os.name == "nt" else "vcpkg")
        if not binary.is_file() or subprocess.check_output(
                ["git", "rev-parse", "HEAD"], cwd=root, text=True, timeout=15).strip() != BASELINE:
            raise ValueError(f"incompatible vcpkg checkout: {root}")
        return root
    record = root / "inventory.json"
    if (root.is_symlink() or not record.is_file() or record.is_symlink()
            or json.loads(record.read_text(encoding="utf-8")) != inventory(root)):
        raise ValueError(f"changed or incomplete {name} cache; remove {root} and provision again")
    return root


def unpack(archive, root):
    # ZipFile does not restore executable bits or shared-library aliases.
    with zipfile.ZipFile(archive) as bundle:
        aliases = []
        for entry in bundle.infolist():
            path = root / entry.filename
            if "\\" in entry.filename or ":" in entry.filename or not path.resolve().is_relative_to(root.resolve()):
                raise ValueError("unsafe SDK member")
            mode = entry.external_attr >> 16
            if stat.S_ISLNK(mode):
                target = bundle.read(entry).decode()
                if Path(target).name != target or target in ("", ".", ".."):
                    raise ValueError("unsafe SDK alias")
                aliases.append((path, target))
            else:
                bundle.extract(entry, root)
                if mode & 0o111 and not entry.is_dir():
                    path.chmod(0o755)
        for path, target in aliases:
            path.symlink_to(target)


def compiler(root):
    return root / "bin" / ("slangc.exe" if os.name == "nt" else "slangc")


def version(binary):
    result = subprocess.run([binary, "-version"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, timeout=15, check=True)
    return result.stdout.strip()


def install_slang(root):
    release = SLANG["version"]
    filename = f"slang-{release}-{host()}.zip"
    archive = root / filename
    downloads = os.environ.get("VCPKG_DOWNLOADS")
    if not downloads and os.environ.get("VCPKG_ROOT"):
        downloads = str(Path(os.environ["VCPKG_ROOT"]) / "downloads")
    if downloads and (Path(downloads) / filename).is_file():
        shutil.copyfile(Path(downloads) / filename, archive)
    else:
        url = f"https://github.com/shader-slang/slang/releases/download/v{release}/{filename}"
        with urlopen(url, timeout=90) as response, archive.open("xb") as stream:
            shutil.copyfileobj(response, stream)
    if digest(archive) != SLANG["sha256"][host()]:
        raise ValueError("Slang archive SHA-256 mismatch")
    unpack(archive, root)
    archive.unlink()
    if host() == "linux-x86_64":
        # The IDE worker loads only the library beside the configured compiler.
        library = root / "lib/libslang-compiler.so"
        if not library.is_file():
            raise ValueError("missing Slang preview library")
        (root / "bin" / library.name).symlink_to("../lib/" + library.name)
    if version(compiler(root)) != release:
        raise ValueError("unexpected Slang version")


def dxc_path(root):
    return root / ("bin/x64/dxc.exe" if os.name == "nt" else "bin/dxc")


def install_dxc(root):
    filename, expected = DXC[host()]
    url = f"https://github.com/microsoft/DirectXShaderCompiler/releases/download/v1.10.2611/{filename}"
    archive = root.parent / filename
    with urlopen(url, timeout=90) as response, archive.open("xb") as stream:
        shutil.copyfileobj(response, stream)
    if digest(archive) != expected:
        raise ValueError("DXC archive SHA-256 mismatch")
    if filename.endswith(".zip"):
        unpack(archive, root)
    else:
        with tarfile.open(archive) as bundle:
            bundle.extractall(root, filter="data")
    subprocess.run([dxc_path(root), "--version"], timeout=15, check=True)


def install_naga(root):
    archive = root.parent / "naga-cli.crate"
    url = f"https://static.crates.io/crates/naga-cli/naga-cli-{NAGA}.crate"
    with urlopen(url, timeout=60) as response, archive.open("xb") as stream:
        shutil.copyfileobj(response, stream)
    if digest(archive) != NAGA_SHA:
        raise ValueError("Naga archive SHA-256 mismatch")
    with tarfile.open(archive) as bundle:
        bundle.extractall(root.parent, filter="data")
    source = root.parent / f"naga-cli-{NAGA}"
    subprocess.run(["cargo", "build", "--locked", "--jobs", "1", "--target-dir", source / "target"],
                   cwd=source, env=dict(os.environ, CARGO_PROFILE_DEV_DEBUG="0"), check=True, timeout=900)
    shutil.copy2(source / "target/debug/naga", root / "naga")


def install_renderdoc(root):
    archive = root.parent / "renderdoc.tar.gz"
    with urlopen("https://renderdoc.org/stable/1.47/renderdoc_1.47.tar.gz", timeout=90) as response:
        with archive.open("xb") as stream:
            shutil.copyfileobj(response, stream)
    if digest(archive) != RENDERDOC:
        raise ValueError("RenderDoc archive SHA-256 mismatch")
    with tarfile.open(archive) as bundle:
        bundle.extractall(root, filter="data")
    sdk = root / "renderdoc_1.47"
    ffi = root.parent / "libffi6.deb"
    with urlopen("https://archive.debian.org/debian/pool/main/libf/libffi/libffi6_3.2.1-9_amd64.deb",
                 timeout=60) as response, ffi.open("xb") as stream:
        shutil.copyfileobj(response, stream)
    if digest(ffi) != LIBFFI:
        raise ValueError("libffi archive SHA-256 mismatch")
    data = root.parent / "data.tar.xz"
    with data.open("xb") as stream:
        subprocess.run(["ar", "p", ffi, data.name], stdout=stream, check=True)
    with tarfile.open(data) as bundle:
        for source, destination in (("./usr/lib/x86_64-linux-gnu/libffi.so.6.0.4", "libffi.so.6"),
                                    ("./usr/share/doc/libffi6/copyright", "libffi.copyright")):
            with bundle.extractfile(source) as contents:
                (sdk / "lib" / destination).write_bytes(contents.read())
    layer = sdk / "etc/vulkan/implicit_layer.d/renderdoc_capture.json"
    manifest = json.loads(layer.read_text())
    manifest["layer"]["library_path"] = "../../../lib/librenderdoc.so"
    layer.write_text(json.dumps(manifest, indent=2))
    subprocess.run([sdk / "bin/renderdoccmd", "version"], timeout=15, check=True)


def install_nvcc(root, runtime):
    # Keep the wheel's standalone ptxas and NVRTC independent of NVCC.
    for component, (release, expected) in CUDA_REDIST.items():
        folder = f"{component}-linux-x86_64-{release}-archive"
        archive = root.parent / (folder + ".tar.xz")
        url = f"https://developer.download.nvidia.com/compute/cuda/redist/{component}/linux-x86_64/{archive.name}"
        with urlopen(url, timeout=90) as response, archive.open("xb") as stream:
            shutil.copyfileobj(response, stream)
        if digest(archive) != expected:
            raise ValueError(f"{component} archive SHA-256 mismatch")
        with tarfile.open(archive) as bundle:
            bundle.extractall(root, filter="data")
        (root / folder).rename(root / component)
    sdk = root / "cuda_nvcc"
    for headers in (runtime, root / "cuda_cccl"):
        shutil.copytree(headers / "include", sdk / "include", dirs_exist_ok=True)
    output = subprocess.check_output([sdk / "bin/nvcc", "--version"], text=True, timeout=15)
    if "V" + CUDA_REDIST["cuda_nvcc"][0] not in output.split():
        raise ValueError("unexpected NVCC version")


def install_wheels(name, root):
    # A private interpreter is necessary for the isolated (-I) WebGPU worker.
    installer = root.parent / "installer"
    venv.EnvBuilder(with_pip=True, symlinks=True).create(installer)
    venv.EnvBuilder(symlinks=True).create(root)
    python = root / "bin/python"
    subprocess.run([installer / "bin/python", "-I", "-m", "pip", "--python", python,
                    "--isolated", "--disable-pip-version-check", "install",
                    "--only-binary=:all:", "--require-hashes", "--no-compile", "-r", HERE / f"{name}.lock"],
                   check=True, timeout=600)
    if name == "cuda":
        pkg = next(root.glob("lib/python*/site-packages/nvidia"))
        (pkg / "cuda_nvrtc/lib/libnvrtc.so").symlink_to("libnvrtc.so.12")
        subprocess.run([pkg / "cuda_nvcc/bin/ptxas", "--version"], check=True, timeout=15)
        install_nvcc(root, pkg / "cuda_runtime")
        probe = f"import ctypes; ctypes.CDLL({str(pkg / 'cuda_nvrtc/lib/libnvrtc.so')!r})"
    else:
        probe = "import wgpu; assert wgpu.__version__ == '0.33.0'"
    subprocess.run([python, "-IB", "-c", probe], check=True, timeout=30)


def install_vcpkg(root):
    subprocess.run(["git", "init", "-q", root], check=True, timeout=30)
    subprocess.run(["git", "fetch", "--depth=1", "https://github.com/microsoft/vcpkg.git", BASELINE],
                   cwd=root, check=True, timeout=300)
    subprocess.run(["git", "checkout", "--detach", BASELINE], cwd=root, check=True, timeout=60)
    bootstrap = "bootstrap-vcpkg.bat" if os.name == "nt" else "bootstrap-vcpkg.sh"
    subprocess.run([root / bootstrap, "-disableMetrics"], cwd=root, check=True, timeout=300,
                   env={**os.environ, "VCPKG_ROOT": str(root)})


def triplet():
    system, arch = host().split("-", 1)
    if arch not in ("x86_64", "aarch64") or system not in ("linux", "windows", "macos"):
        raise ValueError(f"no managed vcpkg triplet for {host()}")
    return {"x86_64": "x64", "aarch64": "arm64"}[arch] + "-" + {"macos": "osx"}.get(system, system)


def install_validators(root):
    if not installed("vcpkg"):
        provision("vcpkg")
    checkout = installed("vcpkg")
    binary = checkout / ("vcpkg.exe" if os.name == "nt" else "vcpkg")
    env = {**os.environ, "VCPKG_ROOT": str(checkout), "VCPKG_DISABLE_METRICS": "1"}
    subprocess.run([binary, "install", "--classic", "--triplet=" + triplet(),
                    "--x-install-root=" + str(root), "spirv-tools[tools]", "glslang[tools]"],
                   cwd=checkout, env=env, timeout=3600, check=True)
    for name, binary in validator_paths(root).items():
        if not binary:
            raise ValueError(f"vcpkg did not provide {name}")
        subprocess.run([binary, "--version"], check=True, timeout=15)


def validator_paths(root):
    tools = root / triplet() / "tools"
    return {name: shutil.which(name, path=str(tools / ("glslang" if name == "glslangValidator" else "spirv-tools")))
            for name in VALIDATORS}


def provision(name):
    root = installed(name)
    if root:
        print(f"{name}: verified cache {root}", flush=True)
        return
    root = destination(name)
    root.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=root.parent) as temp:
        stage = Path(temp) / "package"
        stage.mkdir()
        if name == "slang":
            install_slang(stage)
        elif name == "vcpkg":
            install_vcpkg(stage)
        elif name == "validators":
            install_validators(stage)
        elif name == "dxc":
            install_dxc(stage)
        elif name == "renderdoc":
            install_renderdoc(stage)
        elif name == "naga":
            install_naga(stage)
        else:
            install_wheels(name, stage)
        if name != "vcpkg":
            (stage / "inventory.json").write_text(json.dumps(inventory(stage), indent=2), encoding="utf-8")
        stage.rename(root)
    print(f"{name}: installed {root}", flush=True)


def resolve(tools, requirements):
    """Resolve only requested capabilities."""
    tools = dict(tools)
    if "naga" in requirements and host() == "linux-x86_64":
        root = installed("naga")
        if root:
            tools["naga"] = str(root / "naga")
    if "renderdoccmd" in requirements and host() == "linux-x86_64":
        root = installed("renderdoc")
        if root:
            sdk = root / "renderdoc_1.47"
            tools["renderdoc"] = str(sdk)
            for name in ("renderdoccmd", "qrenderdoc"):
                tools[name] = str(sdk / "bin" / name)
    if "vcpkg" in requirements and not os.environ.get("VCPKG_ROOT"):
        checkout = installed("vcpkg")
        if checkout:
            tools["vcpkg"] = str(checkout / ("vcpkg.exe" if os.name == "nt" else "vcpkg"))
    if requirements.intersection(VALIDATORS):
        root = installed("validators")
        if root:
            tools.update(validator_paths(root))
            tools["validators"] = str(root)
    if host() in DXC and ("dxc" in requirements or "spirv-as" in requirements):
        sdk = installed("dxc")
        if sdk:
            tools["dxc"] = str(dxc_path(sdk))
            tools["dxc_root"] = str(sdk)
    if "slangc" in requirements:
        binary = tools.get("slangc")
        if not binary and os.environ.get("SLANGC"):
            raise ValueError("SLANGC does not point to an executable")
        if binary and version(binary) != SLANG["version"]:
            if os.environ.get("SLANGC"):
                raise ValueError(f"requires Slang {SLANG['version']}: {binary}")
            binary = None
        if not binary:
            root = installed("slang")
            binary = str(compiler(root)) if root else None
            if binary and version(binary) != SLANG["version"]:
                raise ValueError(f"requires Slang {SLANG['version']}: {binary}")
        tools["slangc"] = binary
    for name, capabilities in (("cuda", {"ptxas", "nvcc"}), ("webgpu", {"webgpu"})):
        if requirements.intersection(capabilities) and host() == "linux-x86_64":
            if name == "webgpu":
                try:
                    if metadata.version("wgpu") == "0.33.0":
                        tools[name] = sys.prefix
                        continue
                except metadata.PackageNotFoundError:
                    pass
            root = installed(name)
            if root:
                tools[name] = str(root)
                if name == "cuda":
                    tools["nvcc"] = str(root / "cuda_nvcc/bin/nvcc")
                    tools["ptxas"] = str(next(root.glob("lib/python*/site-packages/nvidia/cuda_nvcc/bin/ptxas")))
    return tools


def environment(tools):
    env = os.environ.copy()
    if tools.get("naga"):
        env["PATH"] = os.pathsep.join((str(Path(tools["naga"]).parent), env.get("PATH", "")))
    if tools.get("slangc"):
        env["SLANGC"] = str(Path(tools["slangc"]).absolute())
    if tools.get("renderdoc"):
        sdk = Path(tools["renderdoc"])
        env["PATH"] = os.pathsep.join((str(sdk / "bin"), env.get("PATH", "")))
        env["VK_ADD_IMPLICIT_LAYER_PATH"] = str(sdk / "etc/vulkan/implicit_layer.d")
        env["CMAKE_INCLUDE_PATH"] = str(sdk / "include")
        env["SLANG_RENDERDOC_QT_PLATFORM"] = "xcb"
        env["SLANG_RENDERDOC_PYLIBS"] = str(sdk / "share/renderdoc/pylibs")
        env["LD_LIBRARY_PATH"] = os.pathsep.join(filter(None, (str(sdk / "lib"), env.get("LD_LIBRARY_PATH"))))
    if tools.get("vcpkg"):
        env["VCPKG_ROOT"] = str(Path(tools["vcpkg"]).parent)
    if tools.get("validators"):
        bins = Path(tools["validators"]) / triplet() / "tools"
        env["PATH"] = os.pathsep.join([str(bins / "spirv-tools"), str(bins / "glslang"), env.get("PATH", "")])
    if tools.get("dxc_root"):
        sdk = Path(tools["dxc_root"])
        env["PATH"] = os.pathsep.join((str(dxc_path(sdk).parent), env.get("PATH", "")))
        if sys.platform == "linux":
            env["LD_LIBRARY_PATH"] = os.pathsep.join(filter(None, (str(sdk / "lib"), env.get("LD_LIBRARY_PATH"))))
    if tools.get("cuda"):
        pkg = next(Path(tools["cuda"]).glob("lib/python*/site-packages/nvidia"))
        env["CUDA_PATH"] = str(pkg / "cuda_runtime")
        env["PATH"] = os.pathsep.join((str(pkg / "cuda_nvcc/bin"), str(Path(tools["cuda"]) / "cuda_nvcc/bin"),
                                      env.get("PATH", "")))
        libraries = (str(pkg / "cuda_nvrtc/lib"), env.get("LD_LIBRARY_PATH"))
        env["LD_LIBRARY_PATH"] = os.pathsep.join(filter(None, libraries))
    return env

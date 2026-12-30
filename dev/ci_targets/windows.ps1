# Keep the developer shell active in the process that starts the harness.
$vswhere = "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe"
$installation = & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
if (!$installation) {
    throw 'Visual Studio with MSVC x64 tools is required'
}
& "$installation\Common7\Tools\Launch-VsDevShell.ps1" -Arch amd64 -HostArch amd64 -SkipAutomaticLocation

# Select a complete SDK so Slang can load the compiler and validator DLLs.
$sdkBin = Join-Path $env:WindowsSdkDir 'bin'
$dxc = Get-ChildItem "$sdkBin\10.*\x64\dxc.exe" -File |
    Where-Object {
        $bin = $_.DirectoryName
        (Test-Path "$bin\dxcompiler.dll" -PathType Leaf) -and
            (Test-Path "$bin\dxil.dll" -PathType Leaf) -and
            (Test-Path "$bin\fxc.exe" -PathType Leaf)
    } |
    Sort-Object { [version]$_.Directory.Parent.Name } -Descending |
    Select-Object -First 1
if (!$dxc) {
    throw "No complete x64 Windows SDK with DXC, DXIL and FXC found under $sdkBin"
}
$env:PATH = "$($dxc.DirectoryName);$env:PATH"
Get-Command cl.exe, link.exe, rc.exe, dxc.exe, fxc.exe -ErrorAction Stop
if (!(Test-Path "$env:SystemRoot\System32\d3dcompiler_47.dll" -PathType Leaf)) {
    throw 'FXC requires d3dcompiler_47.dll'
}
dxc.exe --version
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

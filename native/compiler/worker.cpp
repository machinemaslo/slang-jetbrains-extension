// Isolated SDK host. Only the IDE creates requests; project code is never executed.
#ifdef _WIN32
#define NOMINMAX
#include <winsock2.h>
#include <windows.h>
#include <psapi.h>
#include <fcntl.h>
#include <io.h>
#else
#include <arpa/inet.h>
#include <dlfcn.h>
#include <sys/resource.h>
#include <unistd.h>
#ifdef __APPLE__
#include <mach/mach.h>
#endif
#endif
#include <slang.h>
#include <slang-com-ptr.h>
#include <atomic>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <map>
#include <set>
#include <stdexcept>
#include <string>
#include <vector>

namespace fs = std::filesystem;
using std::string;
constexpr uint32_t protocol = 0x534c4703;
constexpr size_t maxFrame = 40 << 20;

static void require(bool ok)
{
    if (!ok) throw std::runtime_error("invalid compilation or frame");
}

struct Frame
{
    string data;
    size_t offset = 0;

    uint32_t number()
    {
        require(data.size() - offset >= 4);
        uint32_t word;
        std::memcpy(&word, data.data() + offset, 4);
        offset += 4;
        return ntohl(word);
    }

    string text()
    {
        auto length = number();
        require(length <= data.size() - offset);
        auto value = data.substr(offset, length);
        offset += length;
        require(value.find('\0') == string::npos);
        return value;
    }

    void put(uint32_t value)
    {
        auto word = htonl(value);
        data.append(reinterpret_cast<const char*>(&word), 4);
    }

    void bytes(const void* value, size_t size)
    {
        require(size <= maxFrame && data.size() + size + 4 <= maxFrame);
        put(static_cast<uint32_t>(size));
        if (size) data.append(static_cast<const char*>(value), size);
    }

    void send()
    {
        require(data.size() <= maxFrame);
        auto length = htonl(static_cast<uint32_t>(data.size()));
        std::cout.write(reinterpret_cast<const char*>(&length), 4);
        std::cout.write(data.data(), data.size()).flush();
        require(std::cout.good());
    }
};

template<typename T>
static bool matches(const SlangUUID& id)
{
    const auto expected = T::getTypeGuid();
    return std::memcmp(&expected, &id, sizeof(id)) == 0;
}

class Blob final : public ISlangBlob
{
    std::atomic<uint32_t> refs{1};
    string data;

public:
    explicit Blob(string value) : data(std::move(value)) {}
    SlangResult queryInterface(const SlangUUID& id, void** out) override
    {
        *out = nullptr;
        if (!matches<ISlangBlob>(id) && !matches<ISlangUnknown>(id)) return SLANG_E_NO_INTERFACE;
        *out = this;
        addRef();
        return SLANG_OK;
    }
    uint32_t addRef() override { return ++refs; }
    uint32_t release() override
    {
        auto count = --refs;
        if (!count) delete this;
        return count;
    }
    const void* getBufferPointer() override { return data.c_str(); }
    size_t getBufferSize() override { return data.size(); }
};

// Preserve path identity even when two modules have the same name and bytes.
class Inputs final : public ISlangFileSystemExt
{
    std::map<string, string> edits;
    size_t remaining = 64 << 20;

public:
    std::set<string> reads, misses;
    bool incomplete = false;

    explicit Inputs(Frame& frame)
    {
        auto count = frame.number();
        require(count <= 2048);
        while (count--)
        {
            auto path = frame.text();
            auto original = fs::u8path(path);
            require(original.is_absolute() && edits.emplace(original.lexically_normal().u8string(), frame.text()).second);
        }
    }

    void* castAs(const SlangUUID& id) override
    {
        return matches<ISlangFileSystemExt>(id) || matches<ISlangFileSystem>(id) ||
               matches<ISlangCastable>(id) || matches<ISlangUnknown>(id)
            ? this : nullptr;
    }
    SlangResult queryInterface(const SlangUUID& id, void** out) override
    {
        *out = castAs(id);
        return *out ? SLANG_OK : SLANG_E_NO_INTERFACE;
    }
    uint32_t addRef() override { return 1; }
    uint32_t release() override { return 1; }
    OSPathKind getOSPathKind() override { return OSPathKind::Direct; }
    void clearCache() override {}
    SlangResult enumeratePathContents(const char*, FileSystemContentsCallBack, void*) override
    {
        incomplete = true;
        return SLANG_E_NOT_IMPLEMENTED;
    }
    SlangResult calcCombinedPath(SlangPathType type, const char* base, const char* path, ISlangBlob** out) override
    {
        auto root = fs::u8path(base);
        if (type == SLANG_PATH_TYPE_FILE) root = root.parent_path();
        *out = new Blob((root / fs::u8path(path)).u8string());
        return SLANG_OK;
    }
    SlangResult getPath(PathKind kind, const char* path, ISlangBlob** out) override
    {
        if (kind == PathKind::Canonical) return getFileUniqueIdentity(path, out);
        *out = new Blob(fs::u8path(path).lexically_normal().u8string());
        return SLANG_OK;
    }
    SlangResult getFileUniqueIdentity(const char* path, ISlangBlob** out) override
    {
        *out = nullptr;
        SlangPathType type;
        auto result = getPathType(path, &type);
        if (SLANG_SUCCEEDED(result)) *out = new Blob(fs::u8path(path).lexically_normal().u8string());
        return result;
    }
    SlangResult getPathType(const char* filename, SlangPathType* out) override
    {
        auto path = fs::u8path(filename);
        auto name = path.lexically_normal().u8string();
        std::error_code error;
        auto status = fs::status(path, error);
        if (!path.is_absolute() || name.size() > 4096 || reads.size() + misses.size() >= 2048 ||
            (error && error != std::errc::no_such_file_or_directory))
        {
            incomplete = true;
            return SLANG_E_CANNOT_OPEN;
        }
        if (!fs::exists(status))
        {
            misses.insert(name);
            return SLANG_E_NOT_FOUND;
        }
#ifndef _WIN32
        if (fs::canonical(path, error) != path.lexically_normal() || error) incomplete = true;
#endif
        *out = fs::is_directory(status) ? SLANG_PATH_TYPE_DIRECTORY : SLANG_PATH_TYPE_FILE;
        return SLANG_OK;
    }
    SlangResult loadFile(const char* filename, ISlangBlob** out) override
    {
        *out = nullptr;
        try
        {
            auto path = fs::u8path(filename);
            SlangPathType type;
            auto status = getPathType(filename, &type);
            if (SLANG_FAILED(status)) return status;
            require(type == SLANG_PATH_TYPE_FILE);
            auto name = path.lexically_normal().u8string();
            auto edit = edits.find(name);
            if (edit != edits.end())
            {
                require(edit->second.size() <= remaining);
                remaining -= edit->second.size();
                *out = new Blob(edit->second);
            }
            else
            {
                require(fs::is_regular_file(path));
                auto size = fs::file_size(path);
                require(size <= remaining);
                remaining -= size;
                std::ifstream file(path, std::ios::binary);
                string contents(size, '\0');
                require(file.read(contents.data(), size).good() && file.peek() == EOF);
                *out = new Blob(std::move(contents));
            }
            reads.insert(name);
            return SLANG_OK;
        }
        catch (...)
        {
            incomplete = true;
            return SLANG_E_CANNOT_OPEN;
        }
    }
};

class Diagnostics final : public ISlangWriter
{
    string buffer;
    size_t limit;
public:
    explicit Diagnostics(size_t maximum = 1 << 20) : limit(maximum) {}
    string text;
    SlangResult queryInterface(const SlangUUID& id, void** out) override
    {
        *out = matches<ISlangWriter>(id) || matches<ISlangUnknown>(id) ? this : nullptr;
        return *out ? SLANG_OK : SLANG_E_NO_INTERFACE;
    }
    uint32_t addRef() override { return 1; }
    uint32_t release() override { return 1; }
    char* beginAppendBuffer(size_t size) override
    {
        require(size <= limit);
        buffer.resize(size);
        return buffer.data();
    }
    SlangResult endAppendBuffer(char* data, size_t size) override
    {
        require(data == buffer.data() && size <= buffer.size());
        return write(data, size);
    }
    SlangResult write(const char* data, size_t size) override
    {
        require(size <= limit - text.size());
        text.append(data, size);
        return SLANG_OK;
    }
    void flush() override {}
    SlangBool isConsole() override { return false; }
    SlangResult setMode(SlangWriterMode) override { return SLANG_OK; }
};

class Compiler
{
#ifdef _WIN32
    HMODULE library;
#else
    void* library;
#endif
    template<typename T>
    T symbol(const char* name)
    {
#ifdef _WIN32
        auto function = reinterpret_cast<T>(GetProcAddress(library, name));
#else
        auto function = reinterpret_cast<T>(dlsym(library, name));
#endif
        require(function != nullptr);
        return function;
    }

    Slang::ComPtr<slang::IGlobalSession> global;
    string installation;

public:
    Compiler(const fs::path& path, const fs::path& bin) : installation(bin.u8string())
    {
        require(path.is_absolute() && bin.is_absolute());
#ifdef _WIN32
        library = LoadLibraryExW(path.c_str(), nullptr, LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_DEFAULT_DIRS);
#else
        library = dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL);
#endif
        require(library != nullptr);
        auto tag = symbol<decltype(&spGetBuildTagString)>("spGetBuildTagString")();
        require(tag && *tag && std::strlen(tag) <= 128);
        auto create = symbol<decltype(&slang_createGlobalSession)>("slang_createGlobalSession");
        require(SLANG_SUCCEEDED(create(SLANG_API_VERSION, global.writeRef())));
        Frame hello;
        hello.put(protocol);
        hello.bytes(tag, std::strlen(tag));
        hello.send();
    }

    void compile(uint32_t operation, Frame& input, Frame& output)
    {
        auto count = input.number();
        require(count > 2 && count <= 8192);
        std::vector<string> args;
        while (count--) args.push_back(input.text());
        require(args[args.size() - 2] == "--" && fs::u8path(args.back()).is_absolute());
        static const std::set<string> targets{
            "spirv", "hlsl", "glsl", "wgsl", "cuda", "metal", "cpp", "dxbc", "dxil", "dxbc-asm",
            "dxil-asm", "spirv-asm", "ptx", "metallib", "metallib-asm", "llvm-shader-ir", "slangvm", "hpp", "cuh"
        };
        static const std::set<string> frontendTargets{
            "c", "torch", "host-cpp", "exe", "shader-sharedlib", "sharedlib",
            "host-callable", "object-code", "host-host-callable", "wgsl-spirv-asm", "wgsl-spirv",
            "host-object-code", "llvm-host-ir", "cuobj"
        };
        static const std::set<string> probes{
            "-get-dxc-path", "-get-fxc-path", "-get-llvm-path", "-get-nvrtc-path",
            "-get-metal-path", "-get-spirv-dis-path"
        };
        bool frontend = false;
        string target;
        // Analysis callers supply only language settings and paths. Select all
        // compiler switches here; never accept output flags from project data.
        const bool build = operation == 1;
        const bool preprocess = operation == 3;
        const bool module = operation == 4 || operation == 5;
        const bool dump = operation == 5;
        size_t end = args.size() - 2;
        if (build)
        {
            require(end >= 2 && args[end - 2] == "-o");
            auto destination = fs::u8path(args[end - 1]);
            require(destination.is_absolute() && destination.stem() == "shader" && !fs::exists(destination));
            end -= 2;
        }
        else
        {
            string depfile;
            if (module)
            {
                require(end > 0);
                depfile = args[--end];
                auto path = fs::u8path(depfile);
                require(path.is_absolute() && path.extension() == ".d" && !fs::exists(path));
                auto product = path.replace_extension(".slang-module");
                require(!fs::exists(product));
                args.erase(args.begin() + end);
                args.insert(args.end() - 2, {"-depfile", depfile, "-o", product.u8string()});
                if (dump) args.insert(args.end() - 2, {"-g1", "-dump-ir"});
                args.insert(args.end() - 2, {"-notes-disable", "88"});
            }
            else if (preprocess) args.insert(args.end() - 2, {"-E", "-warnings-disable", "15205"});
            else args.insert(args.end() - 2, "-no-codegen");
            if (!preprocess) args.insert(args.end() - 2, "-enable-machine-readable-diagnostics");
        }
        for (size_t i = 0; i < end; ++i)
        {
            const auto& option = args[i];
            if (option == "-lang" || option == "-I" || (build && (option == "-target" ||
                option == "-entry" || option == "-stage" || option == "-profile")))
            {
                require(++i < end && !args[i].empty() && args[i][0] != '-');
                if (option == "-target")
                {
                    require(target.empty());
                    target = args[i];
                }
            }
            else if (!build) require(option.rfind("-D", 0) == 0 || option == "-matrix-layout-row-major" ||
                                     option == "-matrix-layout-column-major");
            else if (option == "-no-codegen") frontend = true;
            else require(probes.count(option) || option.rfind("-D", 0) == 0 || option == "-matrix-layout-row-major" ||
                         option == "-matrix-layout-column-major" || option == "-emit-spirv-directly" ||
                         option == "-enable-machine-readable-diagnostics" ||
                         (option.size() == 3 && option[0] == '-' && (option[1] == 'O' || option[1] == 'g') &&
                          option[2] >= '0' && option[2] <= '3'));
        }
        require(!build || targets.count(target) || (frontend && frontendTargets.count(target)));
        const bool cpp = target == "cpp" || target == "hpp";
        if (!frontend && (cpp || target == "cuda" || target == "cuh" || target == "ptx"))
        {
            auto bin = fs::u8path(installation);
            auto root = bin.filename() == "bin" ? bin.parent_path() : bin.parent_path().parent_path();
            auto header = root / "include" / (cpp ? "slang-cpp-prelude.h" : "slang-cuda-prelude.h");
            if (fs::is_regular_file(header) && (bin.filename() == "bin" || bin.filename() == "shader-slang"))
            {
                require(header.u8string().find_first_of("\"\r\n") == string::npos);
                auto prelude = "#include \"" + header.generic_u8string() + "\"\n\n";
                global->setLanguagePrelude(cpp ? SLANG_SOURCE_LANGUAGE_CPP : SLANG_SOURCE_LANGUAGE_CUDA,
                                           prelude.c_str());
            }
        }
        Inputs files(input);
        require(input.offset == input.data.size());
        std::vector<const char*> argv;
        for (auto& arg : args) argv.push_back(arg.c_str());
        Diagnostics diagnostics(dump ? 16 << 20 : 1 << 20);
        Diagnostics standardOutput(16 << 20);
        Slang::ComPtr<slang::ICompileRequest> request;
        // Each revision has its own request, filesystem and diagnostic writers.
        auto create = symbol<decltype(&spCreateCompileRequest)>("spCreateCompileRequest");
        request.attach(create(global.get()));
        require(request != nullptr);
        request->setFileSystem(&files);
        request->addSearchPath(installation.c_str());
        for (unsigned i = 0; i < SLANG_WRITER_CHANNEL_COUNT_OF; ++i)
            request->setWriter(SlangWriterChannel(i), &diagnostics);
        if (preprocess) request->setWriter(SLANG_WRITER_CHANNEL_STD_OUTPUT, &standardOutput);
        // Ask the SDK to apply its standard layout defaults and emit directly to
        // the IDE-owned output path. No executable is invoked to compile Slang.
        request->setCommandLineCompilerMode();
        bool success = SLANG_SUCCEEDED(request->processCommandLineArguments(argv.data(), argv.size())) &&
                       SLANG_SUCCEEDED(request->compile());
        require(!files.incomplete);
        require(success || !diagnostics.text.empty());
        output.put(success ? 0 : 1);
        output.bytes(diagnostics.text.data(), diagnostics.text.size());
        output.bytes(standardOutput.text.data(), standardOutput.text.size());
        if (success && build)
        {
            int total = request->getDependencyFileCount();
            require(total > 0 && total <= 2048);
            for (int i = 0; i < total; ++i)
            {
                auto path = request->getDependencyFilePath(i);
                require(path && fs::u8path(path).is_absolute());
                files.reads.insert(fs::u8path(path).lexically_normal().u8string());
            }
        }
        require(!files.incomplete && files.reads.size() <= 2048);
        for (auto paths : {&files.reads, &files.misses})
        {
            output.put(paths->size());
            for (const auto& path : *paths) output.bytes(path.data(), path.size());
        }
    }
};

static uint32_t residentKiB()
{
#ifdef _WIN32
    PROCESS_MEMORY_COUNTERS stats{};
    require(GetProcessMemoryInfo(GetCurrentProcess(), &stats, sizeof(stats)));
    return static_cast<uint32_t>(stats.WorkingSetSize / 1024);
#elif defined(__APPLE__)
    mach_task_basic_info_data_t info{};
    mach_msg_type_number_t count = MACH_TASK_BASIC_INFO_COUNT;
    require(task_info(mach_task_self(), MACH_TASK_BASIC_INFO, reinterpret_cast<task_info_t>(&info), &count) == KERN_SUCCESS);
    return static_cast<uint32_t>(info.resident_size / 1024);
#else
    // ru_maxrss can include the launching JVM's resident set before exec.
    size_t pages, resident;
    require(bool(std::ifstream("/proc/self/statm") >> pages >> resident));
    return static_cast<uint32_t>(resident * sysconf(_SC_PAGESIZE) / 1024);
#endif
}

#ifdef _WIN32
static void CALLBACK expire(PTP_CALLBACK_INSTANCE, void*, PTP_TIMER)
{
    TerminateProcess(GetCurrentProcess(), 1);
}

static void alarm(unsigned seconds)
{
    static auto timer = CreateThreadpoolTimer(expire, nullptr, nullptr);
    require(timer != nullptr);
    LARGE_INTEGER interval;
    interval.QuadPart = -10000000LL * seconds;
    FILETIME due{interval.LowPart, static_cast<DWORD>(interval.HighPart)};
    SetThreadpoolTimer(timer, &due, 0, 0);
}

int wmain(int argc, wchar_t** argv)
#else
int main(int argc, char** argv)
#endif
try
{
    require(argc == 3);
#ifdef _WIN32
    require(_setmode(_fileno(stdin), _O_BINARY) != -1 && _setmode(_fileno(stdout), _O_BINARY) != -1);
    auto job = CreateJobObjectW(nullptr, nullptr);
    JOBOBJECT_EXTENDED_LIMIT_INFORMATION limits{};
    limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_PROCESS_MEMORY;
    limits.ProcessMemoryLimit = 2ULL << 30;
    require(job && SetInformationJobObject(job, JobObjectExtendedLimitInformation, &limits, sizeof(limits)) &&
            AssignProcessToJobObject(job, GetCurrentProcess()));
#else
    rlimit core{0, 0};
    require(setrlimit(RLIMIT_CORE, &core) == 0);
#ifndef __APPLE__
    rlimit memory{2ULL << 30, 2ULL << 30};
    require(setrlimit(RLIMIT_AS, &memory) == 0);
#endif
#endif
    Compiler compiler(argv[1], argv[2]);
    uint32_t length;
    for (int requests = 1; ; ++requests)
    {
        alarm(60);
        if (!std::cin.read(reinterpret_cast<char*>(&length), 4)) break;
        alarm(15);
        length = ntohl(length);
        require(length >= 12 && length <= maxFrame);
        Frame input{string(length, '\0')}, output;
        require(std::cin.read(input.data.data(), length).good() && input.number() == protocol);
        auto id = input.number();
        auto operation = input.number();
        output.put(protocol);
        output.put(id);
        if (operation == 0) break;
        require(operation >= 1 && operation <= 5);
        compiler.compile(operation, input, output);
        const bool retire = residentKiB() > 512 * 1024 || requests == 512;
        output.put(retire);
        output.send();
        if (retire) break;
    }
    return 0;
}
catch (...)
{
    return 1;
}

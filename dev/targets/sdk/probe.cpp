// Linux feasibility probe and sequential worker for trusted developer fixtures.
#include <slang.h>
#include <slang-com-ptr.h>
#include <sys/resource.h>
#include <unistd.h>
#include <chrono>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

using Slang::ComPtr;
using Clock = std::chrono::steady_clock;

static long micros(Clock::time_point start)
{
    return std::chrono::duration_cast<std::chrono::microseconds>(Clock::now() - start).count();
}

static void check(bool ok, const char* operation, slang::IBlob* diagnostics = nullptr)
{
    if (ok) return;
    if (diagnostics)
        std::cerr.write(static_cast<const char*>(diagnostics->getBufferPointer()), diagnostics->getBufferSize());
    throw std::runtime_error(operation);
}

static void describe(slang::ProgramLayout* layout)
{
    check(layout && layout->getEntryPointCount() == 1, "invalid program layout");
    for (unsigned i = 0; i < layout->getParameterCount(); ++i)
    {
        auto param = layout->getParameterByIndex(i);
        if (!param->getName() || std::string(param->getName()) != "tiles") continue;
        auto record = param->getTypeLayout()->getElementTypeLayout();
        check(record && record->getFieldCount() == 3, "invalid tile layout");
        std::cout << ' ' << record->getSize();
        for (unsigned j = 0; j < record->getFieldCount(); ++j)
        {
            auto field = record->getFieldByIndex(j);
            std::cout << ' ' << field->getName() << ' ' << field->getOffset();
        }
        return;
    }
    throw std::runtime_error("no tiles binding");
}

static ComPtr<slang::IComponentType> linkProgram(
    slang::IGlobalSession* global, const std::string& source,
    const std::vector<slang::TargetDesc>& targets, ComPtr<slang::ISession>& session)
{
    // A fresh session for each revision: the SDK caches modules by name.
    slang::SessionDesc desc = {};
    desc.targets = targets.data();
    desc.targetCount = targets.size();
    desc.defaultMatrixLayoutMode = SLANG_MATRIX_LAYOUT_COLUMN_MAJOR;
    check(SLANG_SUCCEEDED(global->createSession(desc, session.writeRef())), "create session");
    ComPtr<slang::IBlob> errors;
    auto module = session->loadModuleFromSourceString("fill", "fill.slang", source.c_str(), errors.writeRef());
    check(module, "load module", errors);
    ComPtr<slang::IEntryPoint> entry;
    check(SLANG_SUCCEEDED(module->findEntryPointByName("main", entry.writeRef())), "find entry");
    slang::IComponentType* components[] = {module, entry};
    ComPtr<slang::IComponentType> program, linked;
    auto result = session->createCompositeComponentType(components, 2, program.writeRef(), errors.writeRef());
    check(SLANG_SUCCEEDED(result), "compose", errors);
    result = program->link(linked.writeRef(), errors.writeRef());
    check(SLANG_SUCCEEDED(result), "link", errors);
    return linked;
}

static void compile(slang::IGlobalSession* global, const std::string& source,
                    const std::vector<slang::TargetDesc>& targets, int iteration)
{
    const auto start = Clock::now();
    ComPtr<slang::ISession> session;
    auto linked = linkProgram(global, source, targets, session);
    const auto frontend = micros(start);
    ComPtr<slang::IBlob> errors;
    for (size_t i = 0; i < targets.size(); ++i)
    {
        const auto targetStart = Clock::now();
        const char* name = targets[i].format == SLANG_SPIRV ? "spirv" : "hlsl";
        std::cout << "layout " << iteration << ' ' << i << ' ' << name;
        describe(linked->getLayout(i));
        ComPtr<slang::IBlob> code;
        auto result = linked->getEntryPointCode(0, i, code.writeRef(), errors.writeRef());
        check(SLANG_SUCCEEDED(result) && code && code->getBufferSize(), "generate code", errors);
        std::cout << ' ' << micros(targetStart) << '\n';
        std::ofstream output(std::to_string(iteration) + "." + name, std::ios::binary);
        output.write(static_cast<const char*>(code->getBufferPointer()), code->getBufferSize());
        output.close();
        check(output.good(), "write artifact");
    }
    std::cout << "sample " << iteration << ' ' << frontend;
}

#ifdef TRUSTED_SEQUENCE
// Compiled only for the fixed local sequence fixture. No request or file supplies JIT input.
static void dispatchSequence(slang::IGlobalSession* global)
{
    slang::CompilerOptionEntry method = {slang::CompilerOptionName::EmitCPUMethod, {{}, SLANG_EMIT_CPU_VIA_LLVM}};
    slang::TargetDesc target = {};
    target.format = SLANG_SHADER_HOST_CALLABLE;
    target.compilerOptionEntries = &method;
    target.compilerOptionEntryCount = 1;
    ComPtr<slang::ISession> session;
    auto program = linkProgram(global, TRUSTED_SEQUENCE, {target}, session);
    ComPtr<slang::IBlob> errors;
    ComPtr<ISlangSharedLibrary> library;
    auto result = program->getEntryPointHostCallable(0, 0, library.writeRef(), errors.writeRef());
    check(SLANG_SUCCEEDED(result) && library, "LLVM host callable", errors);
    check(!library->findFuncByName("missing_sequence_Group"), "unexpected missing entry");
    struct Globals { uint32_t* data; size_t count; };
    using Group = void (*)(uint32_t*, void*, Globals*);
    auto group = reinterpret_cast<Group>(library->findFuncByName("main_Group"));
    check(group, "missing main_Group");
    uint32_t values[] = {123, 0, 0, 0, 0, 456};
    Globals globals = {values + 1, 4};
    uint32_t id[3] = {};
    group(id, nullptr, &globals);
    check(values[0] == 123 && values[5] == 456, "overwritten guard word");
    std::cout << "sequence";
    for (size_t i = 1; i <= 4; ++i) std::cout << ' ' << values[i];
    std::cout << '\n';
}
#endif

static std::vector<slang::TargetDesc> targetList(slang::IGlobalSession* global, const std::string& order)
{
    std::vector<slang::TargetDesc> targets;
    for (char target : order)
    {
        check(target == 's' || target == 'h', "unknown target");
        slang::TargetDesc desc = {};
        desc.format = target == 's' ? SLANG_SPIRV : SLANG_HLSL;
        desc.profile = global->findProfile(target == 's' ? "spirv_1_5" : "sm_6_0");
        targets.push_back(desc);
    }
    return targets;
}

static void sample()
{
    // Sample after destroying the revision's session. Linux ru_maxrss is a high-water mark.
    rusage usage = {};
    check(getrusage(RUSAGE_SELF, &usage) == 0, "read memory");
    long pages = 0, resident = 0;
    std::ifstream statm("/proc/self/statm");
    check(bool(statm >> pages >> resident), "read resident pages");
    std::cout << ' ' << usage.ru_maxrss << ' ' << resident * sysconf(_SC_PAGESIZE) / 1024 << std::endl;
}

static void serve(slang::IGlobalSession* global)
{
    // The parent replaces the snapshot only between replies. Never accept paths or flags.
    for (int i = 0; i < 64; ++i)
    {
        char request[4];
        if (!std::cin.getline(request, sizeof(request))) return;
        const std::string order(request);
        check(order == "s" || order == "h" || order == "sh" || order == "hs", "invalid order");
        std::ifstream file("fill.slang", std::ios::binary | std::ios::ate);
        const auto size = file.tellg();
        check(size > 0 && size <= 256 * 1024, "invalid snapshot size");
        std::string source(size, '\0');
        file.seekg(0);
        check(bool(file.read(source.data(), size)) && source.find('\0') == std::string::npos, "invalid snapshot");
        compile(global, source, targetList(global, order), i);
        sample();
    }
}

int main(int argc, char** argv)
try
{
    const bool worker = argc == 2 && std::string(argv[1]) == "--worker";
#ifdef TRUSTED_SEQUENCE
    if (argc == 1)
    {
        ComPtr<slang::IGlobalSession> global;
        check(SLANG_SUCCEEDED(slang::createGlobalSession(global.writeRef())), "create global session");
        dispatchSequence(global);
        return 0;
    }
#endif
    check(worker || argc >= 4, "usage: probe --worker | TARGETS REPETITIONS SOURCE [EDIT ...]");
    if (worker) alarm(120);
    const auto start = Clock::now();
    ComPtr<slang::IGlobalSession> global;
    check(SLANG_SUCCEEDED(slang::createGlobalSession(global.writeRef())), "create global session");
    std::cout << "global " << global->getBuildTagString() << ' ' << micros(start) << '\n';
    if (worker)
    {
        serve(global);
        return 0;
    }
    const auto targets = targetList(global, argv[1]);
    std::vector<std::string> revisions;
    for (int i = 3; i < argc; ++i)
    {
        std::ifstream file(argv[i]);
        revisions.emplace_back(std::istreambuf_iterator<char>(file), std::istreambuf_iterator<char>());
        check(!revisions.back().empty(), "missing revision");
    }
    const int count = std::stoi(argv[2]);
    check(count > 0 && count <= 100, "invalid repetition count");
    for (int i = 0; i < count; ++i)
    {
        compile(global, revisions[i % revisions.size()], targets, i);
        sample();
    }
    return 0;
}
catch (const std::exception& error)
{
    std::cerr << error.what() << '\n';
    return 1;
}

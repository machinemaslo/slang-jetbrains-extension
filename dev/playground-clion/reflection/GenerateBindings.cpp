#include "jb-slanglsp-reflection-meta.hpp"

#include <slang.h>
#include <slang-com-ptr.h>

#include <iostream>
#include <sstream>

using Slang::ComPtr;
namespace meta = jb_slanglsp::reflection;
namespace fs = std::filesystem;

static void require(bool condition, const char* message, slang::IBlob* diagnostics = nullptr) {
    if (!condition) {
        if (diagnostics) {
            std::cerr.write(static_cast<const char*>(diagnostics->getBufferPointer()), diagnostics->getBufferSize());
        }
        throw std::runtime_error(message);
    }
}

static void write_file(const fs::path& path, std::string_view bytes) {
    if (fs::is_regular_file(path) && meta::read_binary(path) == bytes) {
        return;
    }
    std::ofstream output(path, std::ios::binary);
    output.exceptions(std::ios::badbit | std::ios::failbit);
    output.write(bytes.data(), static_cast<std::streamsize>(bytes.size()));
    output.close();
}

static bool identifier(std::string_view text) {
    const auto start = [](char c) { return c == '_' || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'); };
    return !text.empty() && start(text.front()) &&
        std::all_of(text.begin() + 1, text.end(), [&](char c) { return start(c) || (c >= '0' && c <= '9'); });
}

static std::string render_cpp_header(
    slang::TypeLayoutReflection* layout, std::string_view name, const fs::path& output,
    meta::ReflectionMetadata& metadata, slang::ISession& session
) {
    const auto size = layout->getSize();
    const auto alignment = layout->getAlignment();
    require(identifier(name) && size && size < SLANG_UNKNOWN_SIZE && alignment > 0, "Unsupported playground layout");

    std::ostringstream header;
    std::ostringstream checks;
    header << "#pragma once\n\n#include <cstddef>\n\nstruct alignas(" << alignment << ") ";
    const auto name_offset = static_cast<std::size_t>(header.tellp());
    header << name << "\n{\n";
    metadata.record(session, layout, {output, name_offset, name_offset + name.size()});
    checks << "static_assert(sizeof(" << name << ") == " << size << ");\n";
    for (unsigned i = 0; i < layout->getFieldCount(); ++i) {
        const auto field = layout->getFieldByIndex(i);
        const auto member = field->getName();
        require(member && identifier(member) && field->getType()->getScalarType() == slang::TypeReflection::Float32,
                "The playground generator supports only named float32 fields");
        header << "    float ";
        const auto member_offset = static_cast<std::size_t>(header.tellp());
        const auto member_name = std::string_view(member);
        header << member_name << ";\n";
        metadata.record(session, field, {output, member_offset, member_offset + member_name.size()});
        checks << "static_assert(offsetof(" << name << ", " << member_name << ") == "
               << name << "::fieldOffsets[" << i << "]);\n";
    }

    header << "\n    static constexpr std::size_t fieldOffsets[] = {\n";
    for (unsigned i = 0; i < layout->getFieldCount(); ++i) {
        const auto field = layout->getFieldByIndex(i);
        header << "        ";
        const auto offset_begin = static_cast<std::size_t>(header.tellp());
        header << field->getOffset();
        const auto offset_end = static_cast<std::size_t>(header.tellp());
        metadata.record(session, field, {output, offset_begin, offset_end}, meta::Relationship::DerivedValue);
        header << ", // " << field->getName() << '\n';
    }

    header << "    };\n};\n\n" << checks.str();
    return header.str();
}

static void generate(
    const meta::BuildVariant& build, const fs::path& shader, const fs::path& header, std::string_view cpp_name,
    const std::vector<fs::path>& input_paths
) {
    meta::ReflectionMetadata metadata(build);
    const auto snapshot = meta::read_binary(shader);
    require(snapshot.find('\0') == std::string::npos, "Unexpected NUL byte in the shader");
    for (const auto& path : input_paths) {
        metadata.readInput(path);
    }

    ComPtr<slang::IGlobalSession> global;
    require(SLANG_SUCCEEDED(slang::createGlobalSession(global.writeRef())), "Could not start Slang");
    slang::TargetDesc target;
    target.format = SLANG_SPIRV;
    slang::SessionDesc settings;
    settings.targets = &target;
    settings.targetCount = 1;
    ComPtr<slang::ISession> session;
    require(SLANG_SUCCEEDED(metadata.createSession(*global, settings, session.writeRef())),
            "Could not create the Slang session");

    ComPtr<slang::IBlob> diagnostics;
    const auto module = metadata.loadModuleFromSource(*session, "reflection", shader, snapshot, diagnostics.writeRef());
    require(module, "Could not load reflection.slang", diagnostics);

    ComPtr<slang::IEntryPoint> entry;
    require(SLANG_SUCCEEDED(module->findEntryPointByName("reflectionMain", entry.writeRef())), "Missing reflectionMain");
    slang::IComponentType* components[] = {module, entry};
    ComPtr<slang::IComponentType> program;
    require(SLANG_SUCCEEDED(session->createCompositeComponentType(components, 2, program.writeRef())),
        "Could not compose the Slang program");
    ComPtr<slang::IComponentType> linked;
    auto status = program->link(linked.writeRef(), diagnostics.writeRef());
    require(SLANG_SUCCEEDED(status), "Could not link the Slang program", diagnostics);
    ComPtr<slang::IBlob> code;
    status = linked->getEntryPointCode(0, 0, code.writeRef(), diagnostics.writeRef());
    require(SLANG_SUCCEEDED(status), "Could not emit SPIR-V", diagnostics);

    const auto layout = linked->getLayout();
    require(layout && layout->getParameterCount() > 0, "No reflected parameters");
    const auto parameter = layout->getParameterByIndex(0);
    require(parameter->getName() && std::string_view(parameter->getName()) == "material", "The first parameter must be material");
    const auto buffer = parameter->getTypeLayout();
    require(buffer->getKind() == slang::TypeReflection::Kind::ConstantBuffer, "material must be a constant buffer");
    const auto element = buffer->getElementTypeLayout();
    require(element && element->getKind() == slang::TypeReflection::Kind::Struct, "material must contain a struct");

    fs::create_directories(header.parent_path());
    const auto generated_cpp = render_cpp_header(element, cpp_name, header, metadata, *session);
    write_file(header, generated_cpp);
    write_file(header.parent_path() / "reflection.spv",
        {static_cast<const char*>(code->getBufferPointer()), code->getBufferSize()});
    const auto result = metadata.publish();
    if (!result) {
        throw std::runtime_error(result.error);
    }
    for (const auto& diagnostic : result.diagnostics) {
        std::cerr << "Reflection metadata: " << diagnostic.message << '\n';
    }
}

static int run(const std::vector<std::string>& args) {
    const bool cmake = args.size() == 9 && args[1] == "cmake";
    const bool msbuild = args.size() == 11 && args[1] == "msbuild";
    if (!cmake && !msbuild) {
        std::cerr << "Usage: generate cmake WORKSPACE BUILD TARGET CONFIG SHADER HEADER CPP_NAME\n"
                  << "       generate msbuild WORKSPACE INTDIR VCXPROJ CONFIG SHADER HEADER CPP_NAME PLATFORM SLN\n";
        return 2;
    }
    try {
        const auto workspace = fs::u8path(args[2]);
        const auto build_directory = fs::u8path(args[3]);
        const auto shader = fs::u8path(args[6]);
        const auto header = fs::u8path(args[7]);
        const auto& cpp_name = args[8];
        if (cmake) {
            const meta::BuildVariant build{workspace, build_directory, meta::CMakeTarget{args[4], args[5]}};
            generate(build, shader, header, cpp_name, {});
        } else {
            const auto project = fs::u8path(args[4]);
            const meta::BuildVariant build{workspace, build_directory, meta::MSBuildProject{project, args[5], args[9]}};
            generate(build, shader, header, cpp_name, {fs::u8path(args[10]), project});
        }
        return 0;
    } catch (const std::exception& error) {
        std::cerr << "Playground: " << error.what() << '\n';
        return 1;
    }
}

#ifdef _WIN32
int wmain(int argc, wchar_t** argv) {
    std::vector<std::string> args;
    for (int i = 0; i < argc; ++i) {
        args.push_back(fs::path(argv[i]).u8string());
    }
    return run(args);
}
#else
int main(int argc, char** argv) {
    return run({argv, argv + argc});
}
#endif

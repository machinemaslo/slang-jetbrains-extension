#include "jb-slanglsp-reflection-meta.hpp"

#include <slang-com-ptr.h>

#include <cassert>
#include <iostream>

namespace m = jb_slanglsp::reflection;

static void write_file(const m::fs::path& path, std::string_view bytes) {
    std::ofstream output(path, std::ios::binary);
    output.exceptions(std::ios::badbit | std::ios::failbit);
    output.write(bytes.data(), static_cast<std::streamsize>(bytes.size()));
}

static void check_editor_offsets() {
    const auto rejects_boundary = [](const m::detail::Snapshot& file, std::size_t boundary) {
        try {
            file.editor.offset(file.bytes, boundary);
            return false;
        } catch (const std::runtime_error&) {
            return true;
        }
    };

    const std::string prefix(1020, ' ');
    const m::detail::Snapshot ascii({}, prefix + "ASCII\rByteRange\n");
    const auto after_cr = prefix.size() + std::string_view{"ASCII\r"}.size();
    assert(ascii.editor.length == ascii.bytes.size());
    assert(ascii.editor.offset(ascii.bytes, 0) == 0);
    assert(ascii.editor.offset(ascii.bytes, after_cr) == after_cr);
    assert(ascii.editor.offset(ascii.bytes, ascii.bytes.size()) == ascii.bytes.size());
    assert(rejects_boundary(ascii, ascii.bytes.size() + 1));
    assert(ascii.editor.hash == m::detail::sha256(prefix + "ASCII\nByteRange\n"));

    const m::detail::Snapshot unicode({}, "\xef\xbb\xbf" + prefix + "\xc3\xa9\r\n\xf0\x9f\xa7\xaa\r");
    const auto first_unicode = 3 + prefix.size();
    assert(unicode.editor.offset(unicode.bytes, 3) == 0);
    assert(unicode.editor.offset(unicode.bytes, first_unicode) == prefix.size());
    assert(unicode.editor.offset(unicode.bytes, first_unicode + 4) == prefix.size() + 2);
    assert(unicode.editor.offset(unicode.bytes, unicode.bytes.size()) == prefix.size() + 5);
    assert(unicode.editor.length == prefix.size() + 5);
    assert(unicode.editor.hash == m::detail::sha256(prefix + "\xc3\xa9\n\xf0\x9f\xa7\xaa\n"));
    assert(rejects_boundary(unicode, 2));
    assert(rejects_boundary(unicode, first_unicode + 1));
    assert(rejects_boundary(unicode, first_unicode + 3));
    assert(rejects_boundary(unicode, first_unicode + 5));

    assert(rejects_boundary(m::detail::Snapshot({}, "\xc3"), 0));
}

static void check_captured_file(const m::fs::path& workspace) {
    const auto file = workspace / "captured.slang";
    const auto path = m::detail::path_text(file);
    const std::string original = "\xef\xbb\xbfint First;\r\n\r\n/*\xc3\xa9*/ int Middle;\n\rint Last;";
    write_file(file, original);

    Slang::ComPtr<m::detail::CaptureFileSystem> filesystem(new m::detail::CaptureFileSystem(nullptr));
    Slang::ComPtr<ISlangBlob> blob;
    assert(SLANG_SUCCEEDED(filesystem->loadFile(path.c_str(), blob.writeRef())));
    const auto* source = filesystem->captured_source(path.c_str()).second;
    assert(source->bytes().data() == blob->getBufferPointer());
    slang::SourceLocation location{};
    location.line = 4;
    location.column = 5;
    assert(source->identifier_offset(location, "Last") == original.find("Last"));
    location.line = 1;
    assert(source->identifier_offset(location, "First") == original.find("First"));
    location.line = 3;
    location.column = 11;
    assert(source->identifier_offset(location, "Middle") == original.find("Middle"));

    std::string wide = "/*";
    for (int i = 0; i < 140; ++i) {
        wide += "\xc3\xa9\xf0\x9f\xa7\xaa";
    }
    wide += "*/ int Wide;\r" + std::string(4096, ' ') +
        "int Ascii; #define VALUE \\\r\nint Hidden;\n\rint Visible;";
    Slang::ComPtr<ISlangBlob> wide_blob(new m::detail::FileBlob(wide));
    const m::detail::CapturedFile generated(wide_blob);
    location.line = 1;
    location.column = 290;
    assert(generated.identifier_offset(location, "Wide") == wide.find("Wide"));
    location.line = 2;
    location.column = 4101;
    assert(generated.identifier_offset(location, "Ascii") == wide.find("Ascii"));
    location.line = 4;
    location.column = 5;
    assert(generated.identifier_offset(location, "Visible") == wide.find("Visible"));
    location.line = 3;
    bool directive_rejected = false;
    try {
        generated.identifier_offset(location, "Hidden");
    } catch (const std::runtime_error& error) {
        directive_rejected = std::string_view(error.what()) == "Slang declaration location points into a preprocessor directive";
    }
    assert(directive_rejected);

    filesystem->clearCache();
    blob.setNull();
    assert(source->bytes() == original);
    write_file(file, "int Changed;\n");
    assert(SLANG_SUCCEEDED(filesystem->loadFile(path.c_str(), blob.writeRef())));
    assert(m::detail::blob_bytes(*blob) == "int Changed;\n");
    bool rejected = false;
    try {
        filesystem->captured_source(path.c_str());
    } catch (const std::runtime_error&) {
        rejected = true;
    }
    assert(rejected);
}

static void record_source_file(
    m::ReflectionMetadata& recorder,
    slang::IGlobalSession& global,
    const m::fs::path& shader_path,
    const std::vector<m::GeneratedCppSpan>& destinations
) {
    Slang::ComPtr<slang::ISession> session;
    assert(SLANG_SUCCEEDED(recorder.createSession(global, {}, session.writeRef())));
    auto* module = recorder.loadModuleFromSource(*session, "fixture", shader_path, m::read_binary(shader_path));
    if (!module || module->getModuleReflection()->getChildrenCount() != 1) {
        throw std::runtime_error("Expected one declaration in the fixture shader");
    }
    auto* declaration = module->getModuleReflection()->getChild(0);
    for (const auto& destination : destinations) {
        recorder.record(*session, declaration, destination);
    }
}

class FixtureFileSystem final : public m::detail::RefCounted<FixtureFileSystem, ISlangFileSystem> {
public:
    static constexpr std::string_view shared_bytes = "public struct RecordedPaint { public int shade; };\n";

    ISlangFileSystem* getInterface(const SlangUUID& guid) {
        return guid == ISlangUnknown::getTypeGuid() || guid == ISlangCastable::getTypeGuid() ||
                       guid == ISlangFileSystem::getTypeGuid() ? this : nullptr;
    }

    SLANG_NO_THROW void* SLANG_MCALL castAs(const SlangUUID& guid) override {
        return getInterface(guid);
    }

    SLANG_NO_THROW SlangResult SLANG_MCALL loadFile(const char* path, ISlangBlob** blob) override {
        *blob = nullptr;
        const std::string_view name(path);
        if (name.substr(name.find_last_of("/\\") + 1) != "recorder_shared.slang") {
            return SLANG_E_NOT_FOUND;
        }
        *blob = slang_createBlob(shared_bytes.data(), shared_bytes.size());
        return *blob ? SLANG_OK : SLANG_FAIL;
    }
};

static void check_recorder(
    slang::IGlobalSession& global, const m::fs::path& workspace, const m::fs::path& build_directory,
    const m::fs::path& output, std::string_view output_bytes
) {
    const auto recorder_build = build_directory / "recorder";
    m::fs::create_directory(recorder_build);
    const auto recorder_output = recorder_build / output.filename();
    write_file(recorder_output, output_bytes);
    const auto entry = workspace / "recorder_entry.slang";
    const auto imported = workspace / "recorder_shared.slang";
    const auto memory = workspace / "recorder_memory.slang";
    constexpr std::string_view entry_bytes = "import recorder_shared;\r\nRecordedPaint value;\r\n";
    write_file(entry, entry_bytes);
    write_file(imported, "public struct RecordedPaint { public float shade; };\n");
    const std::string memory_bytes = "\xef\xbb\xbfstruct /* caf\xc3\xa9 */ MemoryPaint { float shade; };\r\n";
    write_file(memory, memory_bytes);

    m::ReflectionMetadata recorder({workspace, recorder_build, m::CMakeTarget{"render target", "Recorder"}});
    assert(recorder.readInput(recorder_output) == output_bytes);
    const auto search_path = workspace.string();
    const char* search_paths[] = {search_path.c_str()};
    slang::SessionDesc description;
    description.searchPaths = search_paths;
    description.searchPathCount = 1;
    constexpr std::string_view descriptor = "{\r\n    16, 4\r\n}";
    const auto descriptor_offset = output_bytes.find(descriptor);
    assert(descriptor_offset != std::string_view::npos);
    const m::GeneratedCppSpan descriptor_span{recorder_output, descriptor_offset, descriptor_offset + descriptor.size()};
    {
        Slang::ComPtr<slang::ISession> session;
        assert(SLANG_SUCCEEDED(recorder.createSession(global, description, session.writeRef())));
        auto* entry_module = session->loadModule("recorder_entry");
        assert(entry_module);
        auto* imported_module = session->loadModule("recorder_shared");
        assert(imported_module);
        const auto begin = output_bytes.find("HostPaint");
        const m::GeneratedCppSpan destination{recorder_output, begin, begin + std::string_view{"HostPaint"}.size()};
        auto* declaration = imported_module->getModuleReflection()->getChild(0);
        recorder.record(*session, declaration->getType(), destination);
        recorder.record(*session, declaration, destination);
        recorder.record(*session, declaration, descriptor_span, m::Relationship::DerivedValue);
    }
    {
        Slang::ComPtr<slang::ISession> session;
        assert(SLANG_SUCCEEDED(recorder.createSession(global, description, session.writeRef())));
        auto* module = recorder.loadModuleFromSource(*session, "recorder_memory", memory, memory_bytes);
        assert(module);
        const auto begin = output_bytes.find("HostPaintView");
        auto* declaration = module->getModuleReflection()->getChild(0);
        recorder.record(*session, declaration, {recorder_output, begin, begin + std::string_view{"HostPaintView"}.size()});
        recorder.record(*session, declaration, descriptor_span, m::Relationship::DerivedValue);
    }

    const auto first = recorder.publish();
    if (!first) {
        throw std::runtime_error(first.error);
    }
    const auto pack = m::fs::directory_iterator(recorder_build / ".jb-slanglsp/reflection/v1")->path();
    const auto committed = m::read_binary(pack);
    write_file(entry, "import recorder_shared;\r\nRecordedPaint changed_after_compile;\r\n");
    assert(!recorder.publish());
    assert(m::read_binary(pack) == committed);
    write_file(entry, entry_bytes);
    write_file(recorder_output, "// generated output changed\n");
    assert(!recorder.publish());
    assert(m::read_binary(pack) == committed);
    write_file(recorder_output, output_bytes);

    m::ReflectionMetadata custom_recorder({workspace, recorder_build, m::CMakeTarget{"render target", "Custom"}});
    Slang::ComPtr<ISlangFileSystem> custom_filesystem(new FixtureFileSystem);
    description.fileSystem = custom_filesystem.get();
    Slang::ComPtr<slang::ISession> custom_session;
    assert(SLANG_SUCCEEDED(custom_recorder.createSession(global, description, custom_session.writeRef())));
    assert(custom_recorder.loadModuleFromSource(*custom_session, "recorder_entry", entry, m::read_binary(entry)));
    auto* custom_import = custom_session->loadModule("recorder_shared");
    assert(custom_import);
    auto* declaration = custom_import->getModuleReflection()->getChild(0);
    assert(declaration->getType()->getFieldByIndex(0)->getType()->getScalarType() == slang::TypeReflection::Int32);
    const auto begin = output_bytes.find("HostPaint");
    custom_recorder.record(*custom_session, declaration,
                           {recorder_output, begin, begin + std::string_view{"HostPaint"}.size()});
    const auto stale = custom_recorder.publish();
    assert(!stale);
    const auto original_import = m::read_binary(imported);
    write_file(imported, FixtureFileSystem::shared_bytes);
    const auto updated = custom_recorder.publish();
    if (!updated) {
        throw std::runtime_error(updated.error);
    }
    const auto invalid = descriptor_offset + 2; // The LF half of a CRLF has no document offset.
    custom_recorder.record(*custom_session, declaration, {recorder_output, invalid, invalid + 1}, m::Relationship::DerivedValue);
    assert(!custom_recorder.publish());
    write_file(imported, original_import);
}

static void check_typed_origins(
    slang::IGlobalSession& global, const m::fs::path& workspace, const m::fs::path& build_directory
) {
    const auto source = workspace / "typed-origins.slang";
    const std::string source_bytes =
        "namespace Left { struct Twin { float shade; }; }\n"
        "namespace Right { struct Twin { int shade; }; }\n"
        "typealias TwinAlias = Left::Twin;\n"
        "struct Box<T> { T item; T weight; struct Nested { T element; }; };\n"
        "enum PaintKind { Flat, Glossy }\n"
        "ConstantBuffer<Left::Twin> paintParameters;\n"
        "int shade(int value) { return value; }\n"
        "float shade(float value) { return value; }\n"
        "T identity<T>(T value) { return value; }\n"
        "[shader(\"compute\")][numthreads(1,1,1)] void paintMain() {}\n";
    write_file(source, source_bytes);
    const auto output = build_directory / "recorder" / "typed-origins.hpp";
    const std::string output_bytes =
        "struct CppLeft {};\nstruct CppRight {};\nstruct CppBox {};\nstruct CppKind {};\n"
        "struct CppBoxView {};\nstruct CppBoxNested {};\n"
        "int cppField, cppFloatBoxField, cppIntBoxField, cppKindMember, cppParameter, cppFunction, cppEntry, unresolved;\n"
        "int cppLeftIdentity, cppRightIdentity, cppFloatBoxWeight, cppIntBoxWeight;\n";
    write_file(output, output_bytes);
    const auto destination = [&](std::string_view name) {
        const auto begin = output_bytes.find(name);
        assert(begin != std::string::npos);
        return m::GeneratedCppSpan{output, begin, begin + name.size()};
    };

    m::ReflectionMetadata recorder({workspace, output.parent_path(), m::CMakeTarget{"render target", "Typed"}});
    slang::TargetDesc target;
    target.format = SLANG_SPIRV;
    slang::SessionDesc description;
    description.targets = &target;
    description.targetCount = 1;
    Slang::ComPtr<slang::ISession> session;
    assert(SLANG_SUCCEEDED(recorder.createSession(global, description, session.writeRef())));
    m::detail::DeclarationIndex declarations;
    declarations.update(*session);
    auto* module = recorder.loadModuleFromSource(*session, "typed", source, source_bytes);
    assert(module);

    Slang::ComPtr<slang::IEntryPoint> entry;
    Slang::ComPtr<slang::IComponentType> combined;
    Slang::ComPtr<slang::IComponentType> linked;
    assert(SLANG_SUCCEEDED(module->findEntryPointByName("paintMain", entry.writeRef())));
    slang::IComponentType* components[] = {module, entry};
    assert(SLANG_SUCCEEDED(session->createCompositeComponentType(components, 2, combined.writeRef())));
    assert(SLANG_SUCCEEDED(combined->link(linked.writeRef())));
    auto* layout = linked->getLayout();
    assert(layout);
    auto* parameter = layout->getParameterByIndex(0);
    assert(parameter);
    auto* left_layout = parameter->getTypeLayout()->getElementTypeLayout();
    assert(left_layout);
    auto* right = layout->findTypeByName("Right::Twin");
    auto* float_box = layout->findTypeByName("Box<float>");
    auto* int_box = layout->findTypeByName("Box<int>");
    auto* nested_box = layout->findTypeByName("Box<float>::Nested");
    auto* kind = layout->findTypeByName("PaintKind");
    assert(right && float_box && int_box && nested_box && kind);
    auto* int_box_layout = layout->getTypeLayout(int_box);
    assert(int_box_layout && int_box_layout->getFieldCount() == 2);

    // An exact type miss before indexing a module must not survive the module update.
    assert(!declarations.resolve(float_box).declaration);
    declarations.update(*session);
    assert(declarations.resolve(float_box).declaration == float_box->getGenericContainer()->getInnerDecl());

    recorder.record(*session, left_layout, destination("CppLeft"));
    recorder.record(*session, layout->findTypeByName("TwinAlias"), destination("CppLeft"));
    recorder.record(*session, right, destination("CppRight"));
    recorder.record(*session, float_box, destination("CppBox"));
    recorder.record(*session, nested_box, destination("CppBoxNested"));
    recorder.record(*session, float_box, destination("CppBoxView"));
    recorder.record(*session, float_box->getGenericContainer(), destination("CppBox"));
    recorder.record(*session, float_box->getFieldByIndex(0), destination("cppFloatBoxField"));
    recorder.record(*session, int_box_layout->getFieldByIndex(0), destination("cppIntBoxField"));
    recorder.record(*session, float_box->getFieldByIndex(1), destination("cppFloatBoxWeight"));
    recorder.record(*session, int_box_layout->getFieldByIndex(1), destination("cppIntBoxWeight"));
    recorder.record(*session, kind, destination("CppKind"));
    for (auto* declaration : module->getModuleReflection()->getChildrenOfKind<slang::DeclReflection::Kind::Enum>()) {
        recorder.record(*session, declaration->getChild(0), destination("cppKindMember"));
    }
    recorder.record(*session, parameter, destination("cppParameter"));
    recorder.record(*session, left_layout->getFieldByIndex(0)->getVariable(), destination("cppField"));
    auto* overloads = layout->findFunctionByName("shade");
    assert(overloads && overloads->isOverloaded() && overloads->getOverloadCount() == 2);
    for (unsigned index = 0; index < overloads->getOverloadCount(); ++index) {
        auto* overload = overloads->getOverload(index);
        if (overload->getReturnType()->getScalarType() == slang::TypeReflection::Int32) {
            recorder.record(*session, overload, destination("cppFunction"));
        }
    }
    auto* generic_function = layout->findFunctionByName("identity");
    assert(generic_function);
    auto* left = left_layout->getType();
    auto* left_identity = generic_function->specializeWithArgTypes(1, &left);
    auto* right_identity = generic_function->specializeWithArgTypes(1, &right);
    assert(left_identity && right_identity && left_identity != right_identity);
    recorder.record(*session, left_identity, destination("cppLeftIdentity"));
    recorder.record(*session, right_identity, destination("cppRightIdentity"));
    recorder.record(*session, layout->getEntryPointByIndex(0), destination("cppEntry"));
    recorder.record(*session, entry.get(), destination("cppEntry"));

    recorder.record(*session, overloads, destination("unresolved"));
    recorder.record(*session, left_layout->getFieldByIndex(0)->getType(), destination("unresolved"));
    recorder.record(*session, layout, destination("unresolved"));

    const auto remapped_file = workspace / "remapped.slang";
    const std::string remapped_bytes =
        "namespace A {\nstruct Same { float field; };\n}\n"
        "namespace B {\n# /* comment */ li\\\nne 1\nstruct Same { float field; };\n}\n";
    write_file(remapped_file, remapped_bytes);
    Slang::ComPtr<slang::ISession> remapped_session;
    assert(SLANG_SUCCEEDED(recorder.createSession(global, description, remapped_session.writeRef())));
    auto* remapped = recorder.loadModuleFromSource(*remapped_session, "remapped", remapped_file, remapped_bytes);
    assert(remapped);
    auto* wrong_location = remapped->getModuleReflection()->getChild(1)->getChild(0);
    slang::SourceLocation location;
    assert(SLANG_SUCCEEDED(remapped_session->getDeclSourceLocation(wrong_location, &location)));
    assert(location.line == 2 && location.column == 8);
    recorder.record(*remapped_session, wrong_location, destination("unresolved"));

    const auto macro_file = workspace / "macro-origin.slang";
    const std::string macro_bytes = "#define DECLARE struct Hidden { float field; };\nDECLARE\n";
    write_file(macro_file, macro_bytes);
    auto* macro_module = recorder.loadModuleFromSource(*session, "macro_origin", macro_file, macro_bytes);
    assert(macro_module);
    recorder.record(*session, macro_module->getModuleReflection()->getChild(0), destination("unresolved"));

    linked.setNull();
    combined.setNull();
    entry.setNull();

    const auto result = recorder.publish();
    if (!result) {
        throw std::runtime_error(result.error);
    }
    for (const auto& diagnostic : result.diagnostics) {
        std::cerr << diagnostic.message << '\n';
    }
    assert(result.diagnostics.size() == 5);
    assert(result.diagnostics[0].issue == m::MappingIssue::AmbiguousDeclaration);
    assert(result.diagnostics[1].issue == m::MappingIssue::NoSourceDeclaration);
    assert(result.diagnostics[2].issue == m::MappingIssue::UnsupportedReflection);
    assert(result.diagnostics[3].issue == m::MappingIssue::UnverifiedLocation);
    assert(result.diagnostics[4].issue == m::MappingIssue::UnverifiedLocation);
}

int main(int argc, char** argv) {
    if (argc != 3) {
        return 2;
    }
    const m::fs::path workspace(argv[1]);
    const m::fs::path build_directory(argv[2]);
    check_editor_offsets();
    check_captured_file(workspace);
    const m::BuildVariant build{workspace, build_directory, m::CMakeTarget{"render target", "Debug"}};
    const auto output = build_directory / "bindings.hpp";
    const std::string cpp_bytes =
        "// Non-ASCII UTF-8 before the declaration: caf\xc3\xa9.\r\n"
        "struct HostPaint { float shade; };\r\n"
        "struct HostPaintView { float shade; };\r\n"
        "inline constexpr int descriptor[] = {\r\n    16, 4\r\n};\r\n";
    write_file(output, cpp_bytes);

    const std::string initial_source = "\xef\xbb\xbfstruct /* caf\xc3\xa9 */ Paint { float shade; };\r\n";
    const std::string moved_source = "\xef\xbb\xbf\r\n" + initial_source.substr(3);
    const std::string retired_source = "struct RetiredPaint { float shade; };\n";
    const auto shader = workspace / "caf\xc3\xa9 material.slang";
    const auto retired_shader = workspace / "retired.slang";
    const auto input = workspace / "build receipt.bin";
    const std::string receipt(128 * 1024 + 17, '\0');
    write_file(shader, initial_source);
    write_file(retired_shader, retired_source);
    write_file(input, receipt);

    Slang::ComPtr<slang::IGlobalSession> global_session;
    if (SLANG_FAILED(slang::createGlobalSession(global_session.writeRef()))) {
        throw std::runtime_error("Could not create the Slang global session");
    }
    const auto span = [&](std::string_view name) {
        const auto start = cpp_bytes.find(name);
        assert(start != std::string::npos);
        return m::GeneratedCppSpan{output, start, start + name.size()};
    };
    const std::vector<m::GeneratedCppSpan> destinations{span("HostPaint"), span("HostPaintView")};
    m::ReflectionMetadata initial(build);
    assert(initial.readInput(input) == receipt);
    record_source_file(initial, *global_session, shader, destinations);
    record_source_file(initial, *global_session, retired_shader, destinations);
    auto result = initial.publish();
    if (!result) {
        std::cerr << result.error << '\n';
        return 1;
    }

    // Keep the generated header byte-for-byte identical, but shift the source.
    write_file(shader, moved_source);
    assert(!initial.publish());
    m::ReflectionMetadata rebuilt(build);
    assert(rebuilt.readInput(input) == receipt);
    record_source_file(rebuilt, *global_session, shader, destinations);
    result = rebuilt.publish();
    if (!result) {
        std::cerr << result.error << '\n';
        return 1;
    }

    const auto metadata = build_directory / ".jb-slanglsp" / "reflection" / "v1";
    const auto pack = m::fs::directory_iterator(metadata)->path();
    const auto committed = m::read_binary(pack);
    assert(rebuilt.publish());
    assert(m::read_binary(pack) == committed);

    auto modified_receipt = receipt;
    modified_receipt.back() = '\1';
    for (const auto& bytes : {receipt.substr(0, receipt.size() - 1), std::move(modified_receipt), receipt + 'x'}) {
        write_file(input, bytes);
        assert(!rebuilt.publish());
        assert(m::read_binary(pack) == committed);
    }
    write_file(input, receipt);

    const std::string oversized_configuration(64 * 1024 + 1, 'x');
    const m::BuildVariant oversized_build{
        workspace, build_directory, m::CMakeTarget{"render target", oversized_configuration}
    };
    assert(!m::ReflectionMetadata(oversized_build).publish());

    m::ReflectionMetadata colliding_input(build);
    assert(colliding_input.readInput(pack) == committed);
    assert(!colliding_input.publish());

    m::ReflectionMetadata wrong_offset(build);
    auto incomplete_identifier = span("HostPaint");
    --incomplete_identifier.end;
    record_source_file(wrong_offset, *global_session, shader, {incomplete_identifier});
    assert(!wrong_offset.publish());

    const auto link = build_directory / "escaped.hpp";
    m::fs::create_symlink(shader, link);
    m::ReflectionMetadata escaped_output(build);
    auto escaped_span = span("HostPaint");
    escaped_span.file = link;
    record_source_file(escaped_output, *global_session, shader, {escaped_span});
    assert(!escaped_output.publish());
    assert(m::read_binary(pack) == committed);

    // An empty batch replaces a populated variant without affecting another variant.
    const m::BuildVariant release{workspace, build_directory, m::CMakeTarget{"render target", "Release"}};
    m::ReflectionMetadata release_metadata(release);
    record_source_file(release_metadata, *global_session, shader, destinations);
    assert(release_metadata.publish());
    assert(m::ReflectionMetadata(release).publish());
    assert(m::read_binary(pack) == committed);
    assert(m::read_binary(output) == cpp_bytes);
    assert(m::read_binary(shader) == moved_source);

    const auto project_build = build_directory / "project-build";
    m::fs::create_directory(project_build);
    const auto project = workspace / "host" / "Renderer.vcxproj";
    const m::BuildVariant checked{workspace, project_build, m::MSBuildProject{project, "Checked", "x64"}};
    assert(m::ReflectionMetadata(checked).publish());
    const m::BuildVariant missing_platform{workspace, project_build, m::MSBuildProject{project, "Checked", ""}};
    bool rejected = false;
    try {
        m::ReflectionMetadata invalid(missing_platform);
    } catch (const std::runtime_error&) {
        rejected = true;
    }
    assert(rejected);

    check_recorder(*global_session, workspace, build_directory, output, cpp_bytes);
    check_typed_origins(*global_session, workspace, build_directory);
}

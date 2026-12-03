#ifndef JB_SLANGLSP_REFLECTION_META_HPP
#define JB_SLANGLSP_REFLECTION_META_HPP

// Increment for a new bundled helper release, independently of the pack format version.
#define JB_SLANGLSP_REFLECTION_META_VERSION 1

/**
 * \file
 * \brief C++17 API for writing Slang-to-C++ navigation metadata.
 */

#include <slang.h>
#include <slang-com-helper.h>
#include <slang-com-ptr.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <limits>
#include <map>
#include <mutex>
#include <set>
#include <stdexcept>
#include <string>
#include <string_view>
#include <tuple>
#include <utility>
#include <variant>
#include <vector>

namespace jb_slanglsp::reflection {

namespace fs = std::filesystem;

/** Identity of a CMake target in one build configuration. */
struct CMakeTarget {
    std::string_view name;
    std::string_view configuration = {};
};

/** Identity of an MSBuild project in one project configuration and platform. */
struct MSBuildProject {
    fs::path project_file;
    std::string_view configuration;
    std::string_view platform;
};

/** The workspace, output directory, and build-system identity of one pack. */
struct BuildVariant {
    fs::path workspace_root;
    fs::path build_directory;
    std::variant<CMakeTarget, MSBuildProject> target;
};

/** A nonempty, half-open UTF-8 byte range in the final generated file, including any BOM and CR bytes. */
struct GeneratedCppSpan {
    fs::path file;
    std::size_t begin;
    std::size_t end;
};

/** How a generated span relates to its Slang source declaration. */
enum class Relationship {
    Declaration, ///< A generated declaration identifier eligible for symbol actions.
    DerivedValue, ///< Generated text computed from this declaration; navigation only.
};

/** Why a recorded reflection object could not be linked to source. */
enum class MappingIssue {
    NoSourceDeclaration,
    AmbiguousDeclaration,
    UnverifiedLocation,
    UnsupportedReflection,
};

/** A generated range omitted because its source declaration could not be verified. */
struct MappingDiagnostic {
    GeneratedCppSpan generated;
    MappingIssue issue;
    std::string message;
};

/** Publication failure, if any, plus the diagnostics for omitted links. */
struct MetadataWriteResult {
    std::string error;
    std::vector<MappingDiagnostic> diagnostics = {};

    /** Return true if `error` is empty. */
    explicit operator bool() const noexcept {
        return error.empty();
    }
};

/**
 * Read a file as raw bytes without newline conversion.
 * \throws std::runtime_error If the file cannot be opened or read.
 */
inline std::string read_binary(const fs::path& path);

/** \cond */
// Implementation details.

namespace detail {

enum class FileRoot { workspace, build_directory };

struct FilePath {
    FileRoot root;
    fs::path path;
};

struct DeclarationIdentifier {
    std::string_view name;
    std::size_t byte_offset;
};

inline void require(bool accepted, const char* message) {
    if (!accepted) {
        throw std::runtime_error(message);
    }
}

inline bool valid_utf8(std::string_view text) {
    for (std::size_t i = 0; i < text.size();) {
        const auto lead = static_cast<unsigned char>(text[i++]);
        if (lead < 0x80) {
            continue;
        }
        const unsigned count = lead >= 0xc2 && lead <= 0xdf ? 1 :
            lead >= 0xe0 && lead <= 0xef ? 2 : lead >= 0xf0 && lead <= 0xf4 ? 3 : 0;
        if (count == 0 || count > text.size() - i) {
            return false;
        }
        const auto second = static_cast<unsigned char>(text[i]);
        if ((lead == 0xe0 && second < 0xa0) || (lead == 0xed && second >= 0xa0) ||
            (lead == 0xf0 && second < 0x90) || (lead == 0xf4 && second >= 0x90)) {
            return false;
        }
        for (unsigned j = 0; j < count; ++j) {
            if ((static_cast<unsigned char>(text[i++]) & 0xc0) != 0x80) {
                return false;
            }
        }
    }
    return true;
}

inline bool identifier_start(unsigned char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' || c >= 0x80;
}

inline bool identifier_byte(unsigned char c) {
    return identifier_start(c) || (c >= '0' && c <= '9');
}

inline void check_name(std::string_view bytes, DeclarationIdentifier declaration) {
    const auto [name, begin] = declaration;
    require(!name.empty() && valid_utf8(name) && identifier_start(name.front()) &&
                std::all_of(name.begin(), name.end(), identifier_byte),
            "Expected an unqualified declaration identifier");
    require(begin <= bytes.size() && name.size() <= bytes.size() - begin,
            "Declaration byte range is outside the file");
    const auto end = begin + name.size();
    const bool starts_after_bom = begin == 3 && bytes.substr(0, 3) == "\xef\xbb\xbf";
    require(bytes.substr(begin, name.size()) == name &&
                (begin == 0 || starts_after_bom || !identifier_byte(bytes[begin - 1])) &&
                (end == bytes.size() || !identifier_byte(bytes[end])),
            "Declaration byte range does not select the complete identifier");
}

using Digest = std::array<unsigned char, 32>;

// Keep these limits in sync with the IDE's v1 decoder (ReflectionPack.kt).
inline constexpr std::size_t max_identity_field = 64 * 1024;
inline constexpr std::size_t max_index_size = 32 * 1024 * 1024;
inline constexpr std::size_t max_record_size = 16 * 1024 * 1024;
inline constexpr std::size_t max_items_per_record = 131'072;
inline constexpr std::size_t index_entry_size = Digest{}.size() + 8 + 8;

// SHA-256 (FIPS 180-4). Private to the writer; no crypto library or tool is needed.
inline Digest sha256(std::string_view data) {
    constexpr std::array<std::uint32_t, 64> k{
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
        0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
        0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
    };
    std::array<std::uint32_t, 8> state{
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
    };
    const auto rotate = [](std::uint32_t value, unsigned count) {
        return (value >> count) | (value << (32 - count));
    };
    const auto block = [&](const unsigned char* bytes) {
        std::array<std::uint32_t, 64> w{};
        for (unsigned i = 0; i < 16; ++i) {
            for (unsigned j = 0; j < 4; ++j) {
                w[i] = (w[i] << 8) | bytes[i * 4 + j];
            }
        }
        for (unsigned i = 16; i < 64; ++i) {
            const auto x = w[i - 15];
            const auto y = w[i - 2];
            w[i] = w[i - 16] + (rotate(x, 7) ^ rotate(x, 18) ^ (x >> 3)) +
                w[i - 7] + (rotate(y, 17) ^ rotate(y, 19) ^ (y >> 10));
        }
        auto [a, b, c, d, e, f, g, h] = state;
        for (unsigned i = 0; i < 64; ++i) {
            const auto t1 = h + (rotate(e, 6) ^ rotate(e, 11) ^ rotate(e, 25)) +
                ((e & f) ^ (~e & g)) + k[i] + w[i];
            const auto t2 = (rotate(a, 2) ^ rotate(a, 13) ^ rotate(a, 22)) +
                ((a & b) ^ (a & c) ^ (b & c));
            h = g;
            g = f;
            f = e;
            e = d + t1;
            d = c;
            c = b;
            b = a;
            a = t1 + t2;
        }
        const std::array<std::uint32_t, 8> result{a, b, c, d, e, f, g, h};
        for (unsigned i = 0; i < state.size(); ++i) {
            state[i] += result[i];
        }
    };
    const auto* bytes = reinterpret_cast<const unsigned char*>(data.data());
    const auto complete = data.size() - data.size() % 64;
    for (std::size_t offset = 0; offset < complete; offset += 64) {
        block(bytes + offset);
    }
    std::array<unsigned char, 128> tail{};
    const auto rest = data.size() - complete;
    if (rest != 0) {
        std::copy_n(bytes + complete, rest, tail.begin());
    }
    tail[rest] = 0x80;
    const unsigned padded = rest < 56 ? 64 : 128;
    const auto bits = static_cast<std::uint64_t>(data.size()) * 8;
    for (unsigned i = 0; i < 8; ++i) {
        tail[padded - 1 - i] = static_cast<unsigned char>(bits >> (i * 8));
    }
    block(tail.data());
    if (padded == 128) {
        block(tail.data() + 64);
    }
    Digest digest{};
    std::size_t i = 0;
    for (const auto value : state) {
        for (int shift = 24; shift >= 0; shift -= 8) {
            digest[i++] = static_cast<unsigned char>(value >> shift);
        }
    }
    return digest;
}

inline std::string hex_digest(const Digest& digest) {
    std::string hex;
    hex.reserve(digest.size() * 2);
    for (const auto byte : digest) {
        hex += "0123456789abcdef"[byte >> 4];
        hex += "0123456789abcdef"[byte & 0xf];
    }
    return hex;
}

template<std::size_t Size>
inline void append_bytes(std::string& output, const std::array<unsigned char, Size>& bytes) {
    output.append(reinterpret_cast<const char*>(bytes.data()), bytes.size());
}

template<std::size_t Size>
inline void append_le(std::string& output, std::uint64_t value) {
    std::array<unsigned char, Size> bytes{};
    for (auto& byte : bytes) {
        byte = static_cast<unsigned char>(value);
        value >>= 8;
    }
    append_bytes(output, bytes);
}

inline void append_count(std::string& output, std::size_t count) {
    require(count <= (std::numeric_limits<std::uint32_t>::max)(), "Reflection metadata count exceeds v1 limits");
    append_le<4>(output, count);
}

inline void append_item_count(std::string& record, std::size_t count) {
    require(count <= max_items_per_record, "Reflection metadata item count exceeds the IDE reader limit");
    append_count(record, count);
}

inline void append_text(std::string& output, std::string_view text) {
    append_count(output, text.size());
    output += text;
}

inline void check_text(std::string_view value) {
    require(valid_utf8(value) && std::none_of(value.begin(), value.end(), [](unsigned char c) {
        return c < 0x20 || c == 0x7f;
    }), "Build identity and paths must be UTF-8 without control characters");
}

inline void check_relative(std::string_view path) {
    check_text(path);
    require(!path.empty() && path.front() != '/' && path.find('\\') == std::string_view::npos &&
                !(path.size() >= 2 && path[1] == ':'),
            "Expected a portable root-relative path");
    while (true) {
        const auto slash = path.find('/');
        const auto part = path.substr(0, slash);
        require(!part.empty() && part != "." && part != "..", "Path escapes its declared root");
        if (slash == std::string_view::npos) {
            return;
        }
        path.remove_prefix(slash + 1);
    }
}

inline std::string path_text(const fs::path& path) {
    const auto utf8 = path.generic_u8string();
    return {utf8.begin(), utf8.end()};
}

inline fs::path utf8_path(const std::string& path) {
#if defined(__cpp_char8_t)
    return fs::path(std::u8string(path.begin(), path.end()));
#else
    return fs::u8path(path);
#endif
}

inline void skip_directive_trivia(std::string_view& text) {
    while (!text.empty()) {
        if (text.front() == ' ' || text.front() == '\t' || text.front() == '\r' ||
            text.front() == '\n' || text.front() == '\v' || text.front() == '\f') {
            text.remove_prefix(1);
        } else if (text.size() >= 2 && text.front() == '\\' && (text[1] == '\r' || text[1] == '\n')) {
            text.remove_prefix(2);
        } else if (text.substr(0, 2) == "/*") {
            const auto end = text.find("*/", 2);
            text.remove_prefix(end == std::string_view::npos ? text.size() : end + 2);
        } else {
            break;
        }
    }
}

inline bool may_remap_locations(const fs::path& file, std::string_view bytes) {
    const auto extension = file.extension();
    if (extension == ".slang-module" || extension == ".slang-lib" || extension == ".map" ||
        bytes.find("sourceMappingURL") != std::string_view::npos) {
        return true;
    }
    for (auto hash = bytes.find('#'); hash != std::string_view::npos; hash = bytes.find('#', hash + 1)) {
        auto directive = bytes.substr(hash + 1);
        skip_directive_trivia(directive);
        if (!directive.empty() && directive.front() >= '0' && directive.front() <= '9') {
            return true;
        }
        std::string_view line_keyword = "line";
        while (!line_keyword.empty() && !directive.empty() && line_keyword.front() == directive.front()) {
            directive.remove_prefix(1);
            line_keyword.remove_prefix(1);
            skip_directive_trivia(directive);
        }
        if (line_keyword.empty()) {
            return true;
        }
    }
    return false;
}

inline bool is_directive_location(std::string_view bytes, std::size_t offset) {
    auto newline = bytes.substr(0, offset).find_last_of("\r\n");
    while (newline != std::string_view::npos) {
        auto start = newline;
        if (start > 0 && (bytes[start - 1] == '\r' || bytes[start - 1] == '\n') &&
            bytes[start - 1] != bytes[start]) {
            --start;
        }
        if (start == 0 || bytes[start - 1] != '\\') {
            break;
        }
        newline = bytes.substr(0, start - 1).find_last_of("\r\n");
    }
    const auto begin = newline == std::string_view::npos ? 0 : newline + 1;
    return bytes.substr(begin, offset - begin).find('#') != std::string_view::npos;
}

template<class Derived, class Interface>
class RefCounted : public Interface {
public:
    SLANG_NO_THROW SlangResult SLANG_MCALL queryInterface(const SlangUUID& guid, void** object) override {
        *object = static_cast<Derived*>(this)->getInterface(guid);
        if (!*object) {
            return SLANG_E_NO_INTERFACE;
        }
        addRef();
        return SLANG_OK;
    }

    SLANG_NO_THROW std::uint32_t SLANG_MCALL addRef() override {
        return ++references;
    }

    SLANG_NO_THROW std::uint32_t SLANG_MCALL release() override {
        const auto remaining = --references;
        if (remaining == 0) {
            delete static_cast<Derived*>(this);
        }
        return remaining;
    }

private:
    std::atomic<std::uint32_t> references{0};
};

class FileBlob final : public RefCounted<FileBlob, ISlangBlob> {
public:
    explicit FileBlob(std::string contents) : bytes(std::move(contents)) {}

    void* getInterface(const SlangUUID& guid) {
        if (guid == ISlangUnknown::getTypeGuid()) {
            return static_cast<ISlangUnknown*>(this);
        }
        return guid == ISlangBlob::getTypeGuid() ? static_cast<ISlangBlob*>(this) : nullptr;
    }

    SLANG_NO_THROW const void* SLANG_MCALL getBufferPointer() override {
        return bytes.c_str();
    }

    SLANG_NO_THROW std::size_t SLANG_MCALL getBufferSize() override {
        return bytes.size();
    }

private:
    std::string bytes;
};

class CaptureFileSystem final : public RefCounted<CaptureFileSystem, ISlangMutableFileSystem> {
public:
    explicit CaptureFileSystem(ISlangFileSystem* original) : delegate(original) {
        if (delegate) {
            delegate->queryInterface(SLANG_IID_PPV_ARGS(extended.writeRef()));
            delegate->queryInterface(SLANG_IID_PPV_ARGS(writable.writeRef()));
        }
    }

    void* getInterface(const SlangUUID& guid) {
        if (guid == ISlangUnknown::getTypeGuid()) {
            return static_cast<ISlangUnknown*>(this);
        }
        if (guid == ISlangCastable::getTypeGuid()) {
            return static_cast<ISlangCastable*>(this);
        }
        if (guid == ISlangFileSystem::getTypeGuid()) {
            return static_cast<ISlangFileSystem*>(this);
        }
        if (guid == ISlangFileSystemExt::getTypeGuid() && (!delegate || extended)) {
            return static_cast<ISlangFileSystemExt*>(this);
        }
        if (guid == ISlangMutableFileSystem::getTypeGuid() && writable) {
            return static_cast<ISlangMutableFileSystem*>(this);
        }
        return nullptr;
    }

    SLANG_NO_THROW void* SLANG_MCALL castAs(const SlangUUID& guid) override {
        return getInterface(guid);
    }

    SLANG_NO_THROW SlangResult SLANG_MCALL loadFile(const char* path, ISlangBlob** blob) override {
        SlangResult status = SLANG_OK;
        if (delegate) {
            status = delegate->loadFile(path, blob);
            if (SLANG_FAILED(status)) {
                return status;
            }
        } else {
            *blob = nullptr;
            try {
                const auto file = native_path(path);
                if (!fs::is_regular_file(file)) {
                    return SLANG_E_NOT_FOUND;
                }
                auto loaded = load_native(file);
                *blob = loaded.detach();
            } catch (...) {
                return SLANG_E_CANNOT_OPEN;
            }
        }
        if (*blob) {
            const auto size = (*blob)->getBufferSize();
            const auto* data = static_cast<const char*>((*blob)->getBufferPointer());
            capture_source_bytes(path, size == 0 ? std::string_view{} : std::string_view(data, size));
        }
        return status;
    }

    SLANG_NO_THROW SlangResult SLANG_MCALL getFileUniqueIdentity(const char* path, ISlangBlob** identity) override {
        if (extended) {
            return extended->getFileUniqueIdentity(path, identity);
        }
        return getPath(PathKind::Canonical, path, identity);
    }

    SLANG_NO_THROW SlangResult SLANG_MCALL calcCombinedPath(
        SlangPathType from_type, const char* from, const char* path, ISlangBlob** combined
    ) override {
        if (extended) {
            return extended->calcCombinedPath(from_type, from, path, combined);
        }
        try {
            const auto base = native_path(from);
            *combined = make_blob(path_text((from_type == SLANG_PATH_TYPE_FILE ? base.parent_path() : base) /
                                           native_path(path)));
            return SLANG_OK;
        } catch (...) {
            return SLANG_FAIL;
        }
    }

    SLANG_NO_THROW SlangResult SLANG_MCALL getPathType(const char* path, SlangPathType* type) override {
        if (extended) {
            return extended->getPathType(path, type);
        }
        try {
            const auto status = fs::status(native_path(path));
            if (!fs::exists(status)) {
                return SLANG_E_NOT_FOUND;
            }
            *type = fs::is_directory(status) ? SLANG_PATH_TYPE_DIRECTORY : SLANG_PATH_TYPE_FILE;
            return SLANG_OK;
        } catch (...) {
            return SLANG_FAIL;
        }
    }

    SLANG_NO_THROW SlangResult SLANG_MCALL getPath(PathKind kind, const char* path, ISlangBlob** result) override {
        if (extended) {
            return extended->getPath(kind, path, result);
        }
        try {
            const auto file = native_path(path);
            auto resolved = file.lexically_normal();
            if (kind != PathKind::Simplified) {
                std::error_code error;
                const auto canonical = native_identity(file, error);
                if (!error) {
                    resolved = canonical;
                } else if (kind == PathKind::Canonical) {
                    return SLANG_E_NOT_FOUND;
                }
            }
            *result = make_blob(path_text(resolved));
            return SLANG_OK;
        } catch (...) {
            return SLANG_FAIL;
        }
    }

    SLANG_NO_THROW void SLANG_MCALL clearCache() override {
        if (extended) {
            extended->clearCache();
        } else if (!delegate) {
            std::lock_guard<std::mutex> lock(mutex);
            native_blobs.clear();
        }
    }

    SLANG_NO_THROW SlangResult SLANG_MCALL enumeratePathContents(
        const char* path, FileSystemContentsCallBack callback, void* data
    ) override {
        if (extended) {
            return extended->enumeratePathContents(path, callback, data);
        }
        try {
            for (const auto& entry : fs::directory_iterator(native_path(path))) {
                const auto name = path_text(entry.path().filename());
                callback(entry.is_directory() ? SLANG_PATH_TYPE_DIRECTORY : SLANG_PATH_TYPE_FILE, name.c_str(), data);
            }
            return SLANG_OK;
        } catch (...) {
            return SLANG_E_NOT_FOUND;
        }
    }

    SLANG_NO_THROW OSPathKind SLANG_MCALL getOSPathKind() override {
        return extended ? extended->getOSPathKind() : OSPathKind::Direct;
    }

    SLANG_NO_THROW SlangResult SLANG_MCALL saveFile(const char* path, const void* data, std::size_t size) override {
        return writable ? writable->saveFile(path, data, size) : SLANG_E_NOT_IMPLEMENTED;
    }

    SLANG_NO_THROW SlangResult SLANG_MCALL saveFileBlob(const char* path, ISlangBlob* blob) override {
        return writable ? writable->saveFileBlob(path, blob) : SLANG_E_NOT_IMPLEMENTED;
    }

    SLANG_NO_THROW SlangResult SLANG_MCALL remove(const char* path) override {
        return writable ? writable->remove(path) : SLANG_E_NOT_IMPLEMENTED;
    }

    SLANG_NO_THROW SlangResult SLANG_MCALL createDirectory(const char* path) override {
        return writable ? writable->createDirectory(path) : SLANG_E_NOT_IMPLEMENTED;
    }

    void capture_source_bytes(const char* path, std::string_view bytes) {
        try {
            const auto file = os_path(path);
            require(!file.empty(), "Slang source has no path on disk");
            remember(path, file, bytes);
        } catch (...) {
            // Metadata errors must not change the result of a successful compiler read.
            failed = true;
        }
    }

    std::pair<fs::path, std::string_view> captured_source(const char* path) {
        require(!failed, "Could not capture consistent bytes from Slang's filesystem reads");
        {
            std::lock_guard<std::mutex> lock(mutex);
            const auto alias = source_paths.find(path);
            if (alias != source_paths.end()) {
                return alias->second;
            }
        }
        const auto os_file = os_path(path);
        require(!os_file.empty(), "Slang source has no path on disk");
        const auto canonical = fs::canonical(os_file);
        auto file = fs::absolute(os_file).lexically_normal();
        std::error_code error;
        if (!fs::equivalent(file, canonical, error)) {
            file = canonical;
        }
        std::lock_guard<std::mutex> lock(mutex);
        const auto captured = sources.find(canonical);
        require(captured != sources.end(), "Slang source was not captured during compilation");
        return {file, captured->second};
    }

    std::map<fs::path, std::string_view> captured_files() {
        std::lock_guard<std::mutex> lock(mutex);
        require(!failed, "Could not capture consistent bytes from Slang's filesystem reads");
        std::map<fs::path, std::string_view> captured;
        for (const auto& entry : source_paths) {
            const auto& [path, bytes] = entry.second;
            captured.try_emplace(path, bytes);
        }
        return captured;
    }

    bool has_remapped_locations() const {
        return remapped;
    }

private:
    using CapturedSource = std::pair<fs::path, std::string_view>;

    Slang::ComPtr<ISlangFileSystem> delegate;
    Slang::ComPtr<ISlangFileSystemExt> extended;
    Slang::ComPtr<ISlangMutableFileSystem> writable;
    std::mutex mutex;
    std::map<fs::path, Slang::ComPtr<ISlangBlob>> native_blobs;
    std::map<fs::path, std::string> sources;
    std::map<std::string, CapturedSource, std::less<>> source_paths;
    std::atomic<bool> failed{false};
    std::atomic<bool> remapped{false};

    static fs::path native_path(std::string path) {
        std::replace(path.begin(), path.end(), '\\', '/');
        return utf8_path(path);
    }

    static fs::path native_identity(const fs::path& path, std::error_code& error) {
#ifdef _WIN32
        // Slang's default Windows filesystem uses _wfullpath, which does not resolve links.
        return fs::absolute(path, error).lexically_normal();
#else
        return fs::canonical(path, error);
#endif
    }

    Slang::ComPtr<ISlangBlob> load_native(const fs::path& file) {
        std::error_code error;
        const auto identity = native_identity(file, error);
        if (error) {
            throw fs::filesystem_error("Cannot resolve Slang input", file, error);
        }
        std::lock_guard<std::mutex> lock(mutex);
        const auto found = native_blobs.find(identity);
        if (found != native_blobs.end()) {
            return found->second;
        }
        Slang::ComPtr<ISlangBlob> blob(new FileBlob(read_binary(file)));
        return native_blobs.emplace(identity, std::move(blob)).first->second;
    }

    void remember(const char* compiler_path, const fs::path& path, std::string_view bytes) {
        const auto canonical = fs::canonical(path);
        auto file = fs::absolute(path).lexically_normal();
        std::error_code error;
        if (!fs::equivalent(file, canonical, error)) {
            file = canonical;
        }
        std::lock_guard<std::mutex> lock(mutex);
        const auto [captured, inserted] = sources.try_emplace(canonical, bytes);
        if (inserted && may_remap_locations(file, bytes)) {
            remapped = true;
        }
        const auto [alias, new_alias] = source_paths.try_emplace(compiler_path, CapturedSource{file, captured->second});
        if ((!inserted && captured->second != bytes) || (!new_alias && alias->second.first != file)) {
            failed = true;
        }
    }

    static ISlangBlob* make_blob(std::string contents) {
        Slang::ComPtr<ISlangBlob> blob(new FileBlob(std::move(contents)));
        return blob.detach();
    }

    fs::path os_path(const char* path) {
        if (getOSPathKind() == OSPathKind::Direct) {
            return native_path(path);
        }
        Slang::ComPtr<ISlangBlob> mapped;
        if (extended && getOSPathKind() == OSPathKind::OperatingSystem &&
            SLANG_SUCCEEDED(extended->getPath(PathKind::OperatingSystem, path, mapped.writeRef())) && mapped) {
            return native_path(static_cast<const char*>(mapped->getBufferPointer()));
        }
        return {};
    }
};

inline std::size_t slang_identifier_offset(
    std::string_view bytes,
    const slang::SourceLocation& location,
    std::string_view name
) {
    std::size_t begin = bytes.substr(0, 3) == "\xef\xbb\xbf" ? 3 : 0;
    for (SlangInt line = 1; line < location.line; ++line) {
        const auto newline = bytes.find_first_of("\r\n", begin);
        require(newline != std::string_view::npos, "Slang declaration line is outside the file");
        begin = newline + 1;
        if (begin < bytes.size() && (bytes[begin] == '\r' || bytes[begin] == '\n') &&
            bytes[begin] != bytes[newline]) {
            ++begin;
        }
    }

    const auto end = (std::min)(bytes.find_first_of("\r\n", begin), bytes.size());
    // Slang counts Unicode code points, so UTF-8 continuation bytes do not start columns.
    SlangInt column = 1;
    for (auto offset = begin; offset < end; ++offset) {
        const auto byte = static_cast<unsigned char>(bytes[offset]);
        if ((byte & 0xc0) == 0x80) {
            continue;
        }
        if (column == location.column) {
            require(name.size() <= end - offset, "Slang declaration identifier crosses a line");
            check_name(bytes, {name, offset});
            return offset;
        }
        ++column;
    }
    throw std::runtime_error("Slang declaration column is outside the line");
}

struct DeclarationResolution {
    slang::DeclReflection* declaration = nullptr;
    MappingIssue issue = MappingIssue::NoSourceDeclaration;
    const char* message = "Slang did not expose a source declaration for this reflection object";
};

class DeclarationIndex {
public:
    void update(slang::ISession& session) {
        std::vector<slang::DeclReflection*> pending;
        const auto count = session.getLoadedModuleCount();
        for (; indexed_modules < count; ++indexed_modules) {
            if (auto* module = session.getLoadedModule(indexed_modules)) {
                pending.push_back(module->getModuleReflection());
            }
        }
        while (!pending.empty()) {
            auto* declaration = pending.back();
            pending.pop_back();
            if (!declaration || !declarations.insert(declaration).second) {
                continue;
            }
            add(types, declared_type(declaration), declaration);
            add(variables, declaration->asVariable(), declaration);
            add(functions, declaration->asFunction(), declaration);
            append_children(pending, declaration);
        }
    }

    DeclarationResolution resolve(slang::DeclReflection* declaration) const {
        if (declarations.find(declaration) == declarations.end()) {
            return {};
        }
        if (declaration->getKind() == slang::DeclReflection::Kind::Generic) {
            return resolve(declaration->asGeneric());
        }
        return {declaration};
    }

    DeclarationResolution resolve(slang::TypeReflection* type) const {
        const auto direct = find(types, type);
        if (!type || direct.declaration || direct.issue == MappingIssue::AmbiguousDeclaration) {
            return direct;
        }
        return resolve_specialized_type(type);
    }

    DeclarationResolution resolve(slang::TypeLayoutReflection* layout) const {
        return layout ? resolve(layout->getType()) : DeclarationResolution{};
    }

    DeclarationResolution resolve(slang::VariableReflection* variable) const {
        const auto direct = find(variables, variable);
        if (!variable || direct.declaration || direct.issue == MappingIssue::AmbiguousDeclaration) {
            return direct;
        }
        return resolve_specialized_field(variable);
    }

    DeclarationResolution resolve(slang::VariableLayoutReflection* layout) const {
        return layout ? resolve(layout->getVariable()) : DeclarationResolution{};
    }

    DeclarationResolution resolve(slang::FunctionReflection* function) const {
        if (function && function->isOverloaded()) {
            return {nullptr, MappingIssue::AmbiguousDeclaration, "Select a concrete Slang function overload"};
        }
        const auto direct = find(functions, function);
        if (!function || direct.declaration || direct.issue == MappingIssue::AmbiguousDeclaration) {
            return direct;
        }

        // The C API exposes the original declaration independent of its substitutions.
        auto* declaration = spReflectionFunction_asDecl(reinterpret_cast<SlangReflectionFunction*>(function));
        return resolve(reinterpret_cast<slang::DeclReflection*>(declaration));
    }

    DeclarationResolution resolve(slang::EntryPointReflection* entry) const {
        return entry ? resolve(entry->getFunction()) : DeclarationResolution{};
    }

    DeclarationResolution resolve(slang::IEntryPoint* entry) const {
        return entry ? resolve(entry->getFunctionReflection()) : DeclarationResolution{};
    }

    DeclarationResolution resolve(slang::GenericReflection* generic) const {
        if (generic) {
            auto* inner = generic->getInnerDecl();
            if (declarations.find(inner) != declarations.end()) {
                return {inner};
            }
        }
        return {};
    }

    template<class Reflected>
    DeclarationResolution resolve(Reflected*) const {
        return {nullptr, MappingIssue::UnsupportedReflection, "This reflection kind has no supported declaration lookup"};
    }

private:
    template<class Reflected>
    using Identities = std::map<Reflected*, slang::DeclReflection*>;

    SlangInt indexed_modules = 0;
    std::set<slang::DeclReflection*> declarations;
    Identities<slang::TypeReflection> types;
    Identities<slang::VariableReflection> variables;
    Identities<slang::FunctionReflection> functions;

    static slang::TypeReflection* declared_type(slang::DeclReflection* declaration) {
        using Kind = slang::DeclReflection::Kind;
        const auto kind = declaration->getKind();
        // Aliases can return the same TypeReflection* as their underlying type.
        // The SDK exposes a distinct declaration kind for structs and enums.
        return kind == Kind::Struct || kind == Kind::Enum ? declaration->getType() : nullptr;
    }

    static void append_children(
        std::vector<slang::DeclReflection*>& pending, slang::DeclReflection* declaration
    ) {
        if (declaration->getKind() == slang::DeclReflection::Kind::Generic) {
            if (auto* generic = declaration->asGeneric()) {
                pending.push_back(generic->getInnerDecl());
            }
        }
        for (auto* child : declaration->getChildren()) {
            pending.push_back(child);
        }
    }

    template<class Reflected>
    static void add(Identities<Reflected>& index, Reflected* reflected, slang::DeclReflection* declaration) {
        if (reflected) {
            const auto [found, inserted] = index.try_emplace(reflected, declaration);
            if (!inserted && found->second != declaration) {
                found->second = nullptr;
            }
        }
    }

    static DeclarationResolution ambiguous() {
        return {nullptr, MappingIssue::AmbiguousDeclaration, "Multiple declarations match the same Slang reflection identity"};
    }

    template<class Reflected>
    static DeclarationResolution find(const Identities<Reflected>& index, Reflected* reflected) {
        const auto found = index.find(reflected);
        if (found == index.end()) {
            return {};
        }
        return found->second ? DeclarationResolution{found->second} : ambiguous();
    }

    DeclarationResolution resolve_specialized_field(slang::VariableReflection* field) const {
        auto* generic = field->getGenericContainer();
        auto* owner = generic ? generic->getInnerDecl() : nullptr;
        if (!owner || declarations.find(owner) == declarations.end() ||
            owner->getKind() != slang::DeclReflection::Kind::Struct) {
            return {};
        }
        auto* type = owner->getType();
        if (!type) {
            return {};
        }

        // Fields from the type carry the enclosing generic context needed to replay the substitution.
        slang::VariableReflection* origin = nullptr;
        for (unsigned index = 0, count = type->getFieldCount(); index < count; ++index) {
            auto* candidate = type->getFieldByIndex(index);
            if (candidate && candidate->applySpecializations(generic) == field) {
                if (origin) {
                    return ambiguous();
                }
                origin = candidate;
            }
        }
        if (!origin || !origin->getName() || !origin->getType()) {
            return {};
        }

        // The SDK has no variable-to-declaration conversion. Find the verified field in its owner.
        const std::string_view name = origin->getName();
        const auto* field_type = origin->getType();
        slang::DeclReflection* match = nullptr;
        for (auto* child : owner->getChildren()) {
            auto* variable = child->asVariable();
            if (variable && variable->getName() && name == variable->getName() &&
                variable->getType() == field_type) {
                if (match) {
                    return ambiguous();
                }
                match = child;
            }
        }
        return resolve(match);
    }

    DeclarationResolution resolve_specialized_type(slang::TypeReflection* type) const {
        auto* generic = type->getGenericContainer();
        auto* generic_declaration = generic ? generic->getInnerDecl() : nullptr;
        if (declarations.find(generic_declaration) == declarations.end()) {
            return {};
        }
        // The SDK provides the generic scope but can return a different handle for
        // a specialization. Apply the same substitution and require exact identity.
        slang::DeclReflection* match = nullptr;
        std::set<slang::DeclReflection*> visited;
        std::vector<slang::DeclReflection*> pending{generic_declaration};
        while (!pending.empty()) {
            auto* declaration = pending.back();
            pending.pop_back();
            if (!declaration || !visited.insert(declaration).second) {
                continue;
            }
            if (auto* candidate = declared_type(declaration);
                candidate && candidate->applySpecializations(generic) == type) {
                if (match) {
                    return ambiguous();
                }
                match = declaration;
            }
            append_children(pending, declaration);
        }
        return {match};
    }
};

inline std::string relative_to(const fs::path& path, const fs::path& root) {
    auto relative = path_text(path.lexically_relative(root));
    check_relative(relative);
    return relative;
}

inline char root_tag(FileRoot root) {
    switch (root) {
    case FileRoot::workspace:
        return '\0';
    case FileRoot::build_directory:
        return '\1';
    }
    throw std::runtime_error("Unknown reflection metadata root");
}

inline void append_range(std::string& record, std::size_t begin, std::size_t end) {
    append_le<8>(record, begin);
    append_le<8>(record, end);
}

struct Snapshot {
    fs::path physical_path;
    std::string bytes;
    Digest hash;
    bool utf8;

    Snapshot(fs::path path, std::string contents)
        : physical_path(std::move(path)), bytes(std::move(contents)), hash(sha256(bytes)), utf8(valid_utf8(bytes)) {}
};

class Files {
public:
    const fs::path project;
    const fs::path build;

    Files(const fs::path& workspace_root, const fs::path& build_directory)
        : project(absolute_directory(workspace_root)),
          build(absolute_directory(build_directory)),
          real_project(fs::canonical(project)),
          real_build(fs::canonical(build)) {}

    using Key = std::pair<FileRoot, std::string>;

    Key key(const FilePath& file) const {
        root_tag(file.root);
        const auto& base = file.root == FileRoot::workspace ? project : build;
        const auto path = (base / file.path).lexically_normal();
        return {file.root, relative_to(path, base)};
    }

    const Snapshot& read(const Key& key) {
        if (const auto found = snapshots.find(key); found != snapshots.end()) {
            return found->second;
        }
        const bool in_project = key.first == FileRoot::workspace;
        const auto path = fs::canonical((in_project ? project : build) / utf8_path(key.second));
        relative_to(path, in_project ? real_project : real_build);
        require(fs::is_regular_file(path), "Reflection input is not a regular file");
        return snapshots.try_emplace(key, path, read_binary(path)).first->second;
    }

    void check_pack_path(const fs::path& path) const {
        const auto parent = fs::weakly_canonical(path.parent_path());
        relative_to(parent, real_build);
        const auto real_path = fs::weakly_canonical(parent / path.filename());
        for (const auto& entry : snapshots) {
            require(entry.second.physical_path != real_path, "Reflection pack would replace a source, input, or output");
        }
    }

private:
    const fs::path real_project;
    const fs::path real_build;
    std::map<Key, Snapshot> snapshots;

    static fs::path absolute_directory(const fs::path& path) {
        require(!path.empty() && fs::is_directory(path), "Expected an existing project or build directory");
        // Preserve workspace spelling in the index key; check real paths separately for containment.
        return fs::absolute(path).lexically_normal();
    }
};

inline void append_file(std::string& record, const Files::Key& key, const Snapshot& file) {
    record += root_tag(key.first);
    append_text(record, key.second);
    append_bytes(record, file.hash);
}

struct Record {
    Digest key;
    std::string bytes;
};

struct Pack {
    fs::path path;
    std::string header;
    std::vector<Record> records;
    std::map<Files::Key, std::size_t> file_ids;
    std::string file_table;
    std::set<std::size_t> inputs;

    std::size_t file_id(const Files::Key& key, const Snapshot& file) {
        const auto [entry, inserted] = file_ids.try_emplace(key, file_ids.size());
        if (inserted) {
            append_file(file_table, key, file);
            require(file_table.size() <= max_index_size - 4, "Reflection metadata file table exceeds 32 MiB");
        }
        return entry->second;
    }

    void add_input(Files& files, const FilePath& path, std::string_view expected) {
        const auto key = files.key(path);
        const auto& file = files.read(key);
        require(file.bytes == expected, "Reflection input changed since generation");
        inputs.insert(file_id(key, file));
    }
};

inline void atomic_write(const Pack& pack) {
    // A suffix for the temporary file, not part of the protocol. Exactly one
    // writer may own a pack; readers only ever open its final name.
    static std::atomic<unsigned long long> serial{0};
    auto temporary = pack.path;
    temporary += ".tmp-" + std::to_string(std::chrono::steady_clock::now().time_since_epoch().count()) +
        "-" + std::to_string(serial.fetch_add(1, std::memory_order_relaxed));
    require(fs::symlink_status(temporary).type() == fs::file_type::not_found,
            "Reflection metadata temporary file already exists");
    try {
        std::ofstream output(temporary, std::ios::binary);
        output.exceptions(std::ios::failbit | std::ios::badbit);
        const auto write = [&](std::string_view bytes) {
            require(bytes.size() <= static_cast<std::size_t>((std::numeric_limits<std::streamsize>::max)()),
                    "Reflection metadata is too large to write");
            output.write(bytes.data(), static_cast<std::streamsize>(bytes.size()));
        };
        write(pack.header);
        for (const auto& record : pack.records) {
            write(record.bytes);
        }
        output.close();
        fs::rename(temporary, pack.path);
    } catch (...) {
        std::error_code ignored;
        fs::remove(temporary, ignored);
        throw;
    }
}

inline std::array<std::string, 4> build_fields(const BuildVariant& build, const Files& files) {
    if (const auto* target = std::get_if<CMakeTarget>(&build.target)) {
        require(!target->name.empty(), "Reflection metadata needs a CMake target");
        return {"cmake", std::string(target->name), std::string(target->configuration), {}};
    }
    const auto& project = std::get<MSBuildProject>(build.target);
    require(!project.configuration.empty() && !project.platform.empty(),
            "MSBuild metadata needs a project configuration and platform");
    return {"msbuild", files.key({FileRoot::workspace, project.project_file}).second,
            std::string(project.configuration), std::string(project.platform)};
}

struct GeneratedRange {
    FilePath file;
    std::size_t begin;
    std::size_t end;
    Relationship relationship;
};

struct SourceMapping {
    std::size_t end;
    std::vector<GeneratedRange> destinations;
};

using SourceMappings = std::map<std::size_t, SourceMapping>;

inline bool is_range_boundary(std::string_view bytes, std::size_t offset) {
    if (offset == bytes.size()) {
        return true;
    }
    return (static_cast<unsigned char>(bytes[offset]) & 0xc0) != 0x80 &&
        !(offset > 0 && bytes[offset - 1] == '\r' && bytes[offset] == '\n');
}

inline Record encode_source(
    Files& files,
    Pack& pack,
    const Files::Key& source_key,
    const Snapshot& source,
    const SourceMappings& mappings
) {
    Record record{sha256(source_key.second), {}};
    append_count(record.bytes, pack.file_id(source_key, source));
    append_item_count(record.bytes, mappings.size());
    std::size_t previous_end = 0;
    for (const auto& [begin, mapping] : mappings) {
        const auto& [end, destinations] = mapping;
        require(begin >= previous_end && begin < end && end <= source.bytes.size(),
                "Invalid or overlapping Slang declaration range");
        require(!destinations.empty(), "A mapping needs at least one generated C++ range");
        previous_end = end;
        append_range(record.bytes, begin, end);
        append_item_count(record.bytes, destinations.size());

        std::set<std::tuple<fs::path, std::size_t, std::size_t, Relationship>> seen;
        for (const auto& destination : destinations) {
            const auto key = files.key(destination.file);
            const auto& output = files.read(key);
            const auto bytes = std::string_view(output.bytes);
            const auto start = destination.begin;
            const auto stop = destination.end;
            const auto bom = bytes.substr(0, 3) == "\xef\xbb\xbf" ? 3u : 0u;
            require(output.utf8 && start >= bom && start < stop && stop <= bytes.size() &&
                        is_range_boundary(bytes, start) && is_range_boundary(bytes, stop),
                    "Generated C++ range must match UTF-8 document boundaries");
            if (destination.relationship == Relationship::Declaration) {
                check_name(bytes, {bytes.substr(start, stop - start), start});
            } else {
                require(destination.relationship == Relationship::DerivedValue, "Unknown reflection relationship");
            }
            require(seen.emplace(output.physical_path, start, stop, destination.relationship).second,
                    "Duplicate generated C++ range");
            append_count(record.bytes, pack.file_id(key, output));
            append_range(record.bytes, start, stop);
            record.bytes += destination.relationship == Relationship::Declaration ? '\0' : '\1';
        }
    }
    require(record.bytes.size() <= max_record_size, "Reflection metadata shader record exceeds 16 MiB");
    return record;
}

inline void append_index(std::string& header, std::vector<Record>& records) {
    std::sort(records.begin(), records.end(), [](const Record& a, const Record& b) {
        return a.key < b.key;
    });
    const auto max_offset = (std::numeric_limits<std::uint64_t>::max)();
    std::uint64_t offset = header.size() + index_entry_size * records.size();
    const Digest* previous = nullptr;
    for (const auto& record : records) {
        require(!previous || *previous < record.key, "Duplicate shader path or digest in reflection pack");
        require(record.bytes.size() <= max_offset - offset, "Reflection pack is too large");
        append_bytes(header, record.key);
        append_le<8>(header, offset);
        append_le<8>(header, record.bytes.size());
        offset += record.bytes.size();
        previous = &record.key;
    }
}

inline Pack start_pack(const Files& files, const std::array<std::string, 4>& fields, std::size_t source_count) {
    require(source_count <= max_index_size / index_entry_size,
            "Reflection metadata index exceeds 32 MiB");
    for (const auto& field : fields) {
        require(field.size() <= max_identity_field, "Reflection metadata build identity field exceeds 64 KiB");
        check_text(field);
    }
    const auto& [system, target, configuration, platform] = fields;
    const auto variant = hex_digest(sha256(system + "\n" + target + "\n" + configuration + "\n" + platform));
    Pack pack{files.build / ".jb-slanglsp" / "reflection" / "v1" / (variant + ".pack"),
              std::string("JBSLRPK\0", 8), {}, {}, {}, {}};
    append_le<4>(pack.header, 1);
    append_count(pack.header, source_count);
    for (const auto& field : fields) {
        append_text(pack.header, field);
    }
    pack.records.reserve(source_count);
    return pack;
}

inline void publish_pack(const Files& files, Pack& pack) {
    append_count(pack.header, 4 + pack.file_table.size());
    append_item_count(pack.header, pack.file_ids.size());
    pack.header += pack.file_table;
    append_item_count(pack.header, pack.inputs.size());
    for (const auto id : pack.inputs) {
        append_count(pack.header, id);
    }
    append_index(pack.header, pack.records);
    files.check_pack_path(pack.path);
    fs::create_directories(pack.path.parent_path());
    atomic_write(pack);
}

} // namespace detail

inline std::string read_binary(const fs::path& path) {
    std::ifstream input(path, std::ios::binary);
    if (!input) {
        throw std::runtime_error("Cannot open reflection input: " + path.string());
    }
    input.exceptions(std::ios::badbit);
    return {std::istreambuf_iterator<char>(input), std::istreambuf_iterator<char>()};
}

/** \endcond */

/** Captures the compiler reads and source provenance for one published build variant. */
class ReflectionMetadata {
public:
    /**
     * Start a batch for one build variant.
     * \param build_variant The MSBuild project file may be absolute or relative to the workspace.
     */
    explicit ReflectionMetadata(const BuildVariant& build_variant)
        : workspace_root(fs::absolute(build_variant.workspace_root).lexically_normal()),
          build_directory(fs::absolute(build_variant.build_directory).lexically_normal()),
          build_identity(detail::build_fields(build_variant, detail::Files(workspace_root, build_directory))) {}

    ReflectionMetadata(const ReflectionMetadata&) = delete;
    ReflectionMetadata& operator=(const ReflectionMetadata&) = delete;

    /**
     * Create a Slang session that captures the actual bytes returned by compiler file reads.
     * The supplied session description, including its filesystem, remains owned by the caller.
     */
    SlangResult createSession(
        slang::IGlobalSession& global, const slang::SessionDesc& description, slang::ISession** result
    ) {
        *result = nullptr;
        auto capture = Slang::ComPtr<detail::CaptureFileSystem>(new detail::CaptureFileSystem(description.fileSystem));
        auto settings = description;
        settings.fileSystem = capture.get();
        Slang::ComPtr<slang::ISession> session;
        const auto status = global.createSession(settings, session.writeRef());
        if (SLANG_SUCCEEDED(status) && session) {
            sessions.emplace(session.get(), SessionCapture{session, std::move(capture), {}, false});
            *result = session.detach();
        }
        return status;
    }

    /**
     * Load an in-memory module and capture the supplied bytes at its on-disk source path.
     * Disk-backed module loading through the session is captured automatically.
     */
    slang::IModule* loadModuleFromSource(
        slang::ISession& session, const char* name, const fs::path& source_file, std::string_view bytes,
        slang::IBlob** diagnostics = nullptr
    ) {
        auto& capture = session_capture(session);
        const auto path = detail::path_text(source_file);
        Slang::ComPtr<slang::IBlob> source(new detail::FileBlob{std::string(bytes)});
        auto* module = session.loadModuleFromSource(name, path.c_str(), source.get(), diagnostics);
        if (module) {
            capture.files->capture_source_bytes(path.c_str(), bytes);
        }
        return module;
    }

    /** Read a generator input as raw bytes and track it for freshness validation. */
    const std::string& readInput(const fs::path& input) {
        const auto file = absolute_path(input);
        const auto found = extra_inputs.find(file);
        if (found != extra_inputs.end()) {
            return found->second;
        }
        return extra_inputs.emplace(file, read_binary(file)).first->second;
    }

    /**
     * Record a generated range and the declaration that contributes to it.
     * \param relationship Use DerivedValue for literals, expressions, or other
     * generated text that should only support navigation. Call once per
     * contributing reflection object when a range has multiple origins.
     * \pre The reflection object belongs to the supplied session and is still alive.
     * The declaration is resolved during this call. Unresolved objects are
     * omitted from the pack and reported in publish()'s diagnostics.
     */
    template<class Reflected>
    void record(
        slang::ISession& session, Reflected* reflected, const GeneratedCppSpan& generated,
        Relationship relationship = Relationship::Declaration
    ) {
        auto& capture = session_capture(session);
        detail::require(generated.begin < generated.end, "Generated C++ range is empty or reversed");
        const auto generated_file = absolute_path(generated.file);
        capture.declarations.update(session);
        const auto resolution = capture.declarations.resolve(reflected);
        if (!resolution.declaration) {
            diagnostics.push_back({generated, resolution.issue, resolution.message});
            return;
        }

        CapturedDeclaration origin;
        try {
            origin = resolve_location(session, *capture.files.get(), resolution.declaration);
            const auto relative = origin.file.lexically_relative(workspace_root);
            detail::require(!relative.empty() && *relative.begin() != "..",
                            "Slang declaration is outside the workspace");
        } catch (const std::runtime_error& error) {
            diagnostics.push_back({generated, MappingIssue::UnverifiedLocation, error.what()});
            return;
        }

        auto& source = sources.try_emplace(origin.file, RecordedSource{origin.bytes, {}}).first->second;
        detail::require(source.bytes == origin.bytes, "Slang sessions used different bytes for the same source file");
        auto& mapping = source.mappings.try_emplace(
            origin.offset, RecordedMapping{std::string(origin.name), {}}).first->second;
        detail::require(mapping.name == origin.name, "Conflicting Slang identifiers at the same byte offset");
        mapping.generated[generated_file].emplace(generated.begin, generated.end, relationship);
        capture.used = true;
    }

    /** Report a missing reflection object for a generated range. */
    void record(
        slang::ISession& session, std::nullptr_t, const GeneratedCppSpan& generated,
        Relationship relationship = Relationship::Declaration
    ) {
        record(session, static_cast<slang::DeclReflection*>(nullptr), generated, relationship);
    }

    /**
     * Validate the captured inputs and atomically replace the build variant's pack.
     * \pre All generated files have been closed. No other writer owns this variant.
     * \return On failure, `error` describes the problem and the previous pack remains in place.
     */
    MetadataWriteResult publish() {
        try {
            detail::Files files(workspace_root, build_directory);
            auto pack = detail::start_pack(files, build_identity, sources.size());
            for (const auto& [path, bytes] : captured_dependencies()) {
                pack.add_input(files, rooted_path(path), bytes);
            }
            for (const auto& [source_path, recorded] : sources) {
                const auto source_key = files.key(rooted_path(source_path));
                const auto& source = files.read(source_key);
                detail::require(source.utf8 && source.bytes == recorded.bytes,
                                "Slang source is not UTF-8 or changed since generation");

                detail::SourceMappings mappings;
                for (const auto& [offset, recorded_mapping] : recorded.mappings) {
                    auto& mapping = mappings.try_emplace(
                        offset, detail::SourceMapping{offset + recorded_mapping.name.size(), {}}).first->second;
                    for (const auto& [path, spans] : recorded_mapping.generated) {
                        const auto file = rooted_path(path);
                        for (const auto& [begin, end, relationship] : spans) {
                            mapping.destinations.push_back({file, begin, end, relationship});
                        }
                    }
                }
                pack.records.push_back(detail::encode_source(files, pack, source_key, source, mappings));
            }
            detail::publish_pack(files, pack);
            return {{}, diagnostics};
        } catch (const std::exception& error) {
            return {error.what(), diagnostics};
        }
    }

private:
    struct SessionCapture {
        Slang::ComPtr<slang::ISession> session;
        Slang::ComPtr<detail::CaptureFileSystem> files;
        detail::DeclarationIndex declarations;
        bool used;
    };

    struct CapturedDeclaration {
        fs::path file;
        std::string_view bytes;
        std::string_view name;
        std::size_t offset = 0;
    };

    struct RecordedMapping {
        std::string name;
        std::map<fs::path, std::set<std::tuple<std::size_t, std::size_t, Relationship>>> generated;
    };

    struct RecordedSource {
        std::string_view bytes;
        std::map<std::size_t, RecordedMapping> mappings;
    };

    const fs::path workspace_root;
    const fs::path build_directory;
    const std::array<std::string, 4> build_identity;
    std::map<slang::ISession*, SessionCapture> sessions;
    std::map<fs::path, RecordedSource> sources;
    std::map<fs::path, std::string> extra_inputs;
    std::vector<MappingDiagnostic> diagnostics;

    static CapturedDeclaration resolve_location(
        slang::ISession& session, detail::CaptureFileSystem& files, slang::DeclReflection* declaration
    ) {
        // The public SDK returns nominal locations, even for remapped sources.
        detail::require(!files.has_remapped_locations(), "Slang source locations may be remapped in this session");
        slang::SourceLocation location;
        detail::require(SLANG_SUCCEEDED(session.getDeclSourceLocation(declaration, &location)) &&
                            location.filePath && *location.filePath && location.line > 0 && location.column > 0,
                        "Slang did not report an exact declaration location");
        auto [file, bytes] = files.captured_source(location.filePath);
        const auto* name = declaration->getName();
        detail::require(name && *name, "Slang declaration does not have a name");
        const auto offset = detail::slang_identifier_offset(bytes, location, name);
        detail::require(!detail::is_directive_location(bytes, offset),
                        "Slang declaration location points into a preprocessor directive");
        return {std::move(file), bytes, name, offset};
    }

    static fs::path absolute_path(const fs::path& path) {
        return fs::absolute(path).lexically_normal();
    }

    SessionCapture& session_capture(slang::ISession& session) {
        const auto found = sessions.find(&session);
        detail::require(found != sessions.end(), "Create the Slang session through ReflectionMetadata");
        return found->second;
    }

    detail::FilePath rooted_path(const fs::path& path) const {
        if (sources.find(path) != sources.end()) {
            return {detail::FileRoot::workspace, path};
        }
        const auto relative = path.lexically_relative(build_directory);
        const bool in_build = !relative.empty() && *relative.begin() != "..";
        return {in_build ? detail::FileRoot::build_directory : detail::FileRoot::workspace, path};
    }

    std::map<fs::path, std::string_view> captured_dependencies() const {
        std::map<fs::path, std::string_view> dependencies(extra_inputs.begin(), extra_inputs.end());
        for (const auto& [session, capture] : sessions) {
            if (!capture.used) {
                continue;
            }
            detail::require(!capture.files->has_remapped_locations(),
                            "Slang loaded a source with remapped locations after recording a declaration");
            for (SlangInt i = 0, count = session->getLoadedModuleCount(); i < count; ++i) {
                // In-memory modules must go through the recorder too. Dependency paths
                // can be opaque filesystem identities, so use the captured reads for them.
                const auto* path = session->getLoadedModule(i)->getFilePath();
                detail::require(path && *path, "Slang module has no source path");
                capture.files->captured_source(path);
            }
            for (const auto& [file, bytes] : capture.files->captured_files()) {
                const auto [found, inserted] = dependencies.try_emplace(file, bytes);
                detail::require(inserted || found->second == bytes, "Generator inputs changed between Slang sessions");
            }
        }
        return dependencies;
    }
};

} // namespace jb_slanglsp::reflection

#endif // JB_SLANGLSP_REFLECTION_META_HPP

#ifndef JB_SLANGLSP_REFLECTION_META_HPP
#define JB_SLANGLSP_REFLECTION_META_HPP

/** Version of the bundled helper header, independent of the metadata pack format version. */
#define JB_SLANGLSP_REFLECTION_META_VERSION 1

/**
 * \file
 * \brief C++17 API for adding Slang-to-C++ navigation to an existing bindings generator.
 *
 * Create one jb_slanglsp::reflection::ReflectionMetadata object for the C++ target and
 * configuration whose bindings you are generating. Create your Slang sessions through that
 * object, record the generated ranges while emitting C++, and publish once after writing
 * and closing all generated files. The helper resolves the Slang source locations and
 * writes the metadata; your generator still decides what C++ to emit.
 */

#include <slang.h>
#include <slang-com-helper.h>
#include <slang-com-ptr.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <bitset>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <exception>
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

/** API for mapping generated C++ back to Slang declarations. */
namespace jb_slanglsp::reflection {

/** Shorthand for the filesystem types used by the helper. */
namespace fs = std::filesystem;

/** Identity of the CMake target that consumes the generated bindings. */
struct CMakeTarget {
    std::string_view name; ///< CMake target name of the consumer, not of the generator executable.
    std::string_view configuration = {}; ///< Exact CMake build configuration name; empty for an unnamed configuration.
};

/** Identity of the MSBuild C++ project that consumes the generated bindings. */
struct MSBuildProject {
    /**
     * Path to the consuming `.vcxproj`, not the generator project or the `.sln`.
     * May be absolute or relative to BuildVariant::workspace_root.
     */
    fs::path project_file;
    std::string_view configuration; ///< Required project configuration, such as `Debug`.
    std::string_view platform; ///< Required project platform, such as `x64`.
};

/** Identifies the build whose navigation metadata is being published. */
struct BuildVariant {
    fs::path workspace_root; ///< Existing IDE workspace directory containing the Slang declarations to map.
    /**
     * Existing build directory where the helper publishes the metadata pack.
     * Generated C++ files can live elsewhere within the build directory or workspace.
     */
    fs::path build_directory;
    std::variant<CMakeTarget, MSBuildProject> target; ///< Identity of the C++ consumer for this build.
};

/**
 * A nonempty, half-open byte range in the final UTF-8 C++ file.
 * Count bytes from the start of the file, including any BOM and carriage returns.
 */
struct GeneratedCppSpan {
    fs::path file; ///< Generated file inside the workspace or build directory; relative paths use the working directory.
    std::size_t begin; ///< Zero-based byte offset of the first character in the range.
    std::size_t end; ///< Byte offset immediately after the range; both offsets must be UTF-8 character boundaries.
};

/** How a generated span relates to its Slang source declaration. */
enum class Relationship {
    Declaration, ///< The complete generated declaration identifier, eligible for C++ symbol actions.
    DerivedValue, ///< Generated text such as a field-offset literal; navigation only.
};

/** Why a recorded reflection object could not be linked to source. */
enum class MappingIssue {
    NoSourceDeclaration, ///< No source declaration could be identified for the supplied object.
    AmbiguousDeclaration, ///< More than one declaration could match, or the function represents an overload set.
    UnverifiedLocation, ///< The declaration location could not be verified against a captured workspace source file.
    UnsupportedReflection, ///< This reflection object type has no supported declaration lookup.
};

/** A failed attempt to link a generated range to a Slang declaration. */
struct MappingDiagnostic {
    GeneratedCppSpan generated; ///< The generated range passed to ReflectionMetadata::record().
    MappingIssue issue; ///< The reason this mapping was omitted.
    std::string message; ///< Human-readable explanation of the omission.
};

/** Outcome of publishing a batch of navigation mappings. */
struct MetadataWriteResult {
    std::string error; ///< Publication failure message, or empty if the pack was written.
    std::vector<MappingDiagnostic> diagnostics = {}; ///< Skipped mappings, including when publication succeeds.

    /** Return whether publication succeeded. Skipped mappings do not make this false. */
    explicit operator bool() const noexcept {
        return error.empty();
    }
};

/**
 * Read a file as raw bytes without newline conversion.
 * \param path File to read; relative paths use the working directory.
 * \return The exact file bytes.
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
inline constexpr std::size_t reverse_entry_size = 4 + 4 + 4 + 4 + 4;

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

inline std::string_view blob_bytes(ISlangBlob& blob) {
    const auto size = blob.getBufferSize();
    return size == 0 ? std::string_view{} :
        std::string_view(static_cast<const char*>(blob.getBufferPointer()), size);
}

inline bool same_bytes(std::string_view left, std::string_view right) {
    return left.size() == right.size() && (left.data() == right.data() || left == right);
}

/** Owns the exact bytes seen by Slang, with a line index only for files mapped by the generator. */
class CapturedFile {
public:
    explicit CapturedFile(Slang::ComPtr<ISlangBlob> contents) : contents(std::move(contents)) {}

    std::string_view bytes() const {
        return blob_bytes(*contents.get());
    }

    std::size_t identifier_offset(const slang::SourceLocation& location, std::string_view name) const {
        const auto text = bytes();
        std::call_once(index_source, [&] { index = build_index(text); });

        require(location.line > 0 && static_cast<std::size_t>(location.line) <= index.line_ends.size(),
                "Slang declaration line is outside the file");
        const auto line = static_cast<std::size_t>(location.line - 1);
        const auto begin = line == 0 ? after_bom(text) : after_newline(text, index.line_ends[line - 1]);
        const auto end = index.line_ends[line];
        require(location.column > 0, "Slang declaration column is outside the line");
        const auto offset = column_offset(text, line, begin, end, static_cast<std::size_t>(location.column - 1));
        require(name.size() <= end - offset, "Slang declaration identifier crosses a line");
        check_name(text, {name, offset});

        const auto directive = std::upper_bound(
            index.directives.begin(), index.directives.end(), offset,
            [](std::size_t byte, const DirectiveRange& range) { return byte < range.begin; });
        require(directive == index.directives.begin() || offset >= std::prev(directive)->end,
                "Slang declaration location points into a preprocessor directive");
        return offset;
    }

private:
    static constexpr std::size_t column_stride = 64;

    struct WideLine {
        std::size_t line;
        std::size_t first_checkpoint;
        std::size_t checkpoint_count;
    };

    struct DirectiveRange {
        std::size_t begin;
        std::size_t end;
    };

    struct SourceIndex {
        std::vector<std::size_t> line_ends;
        std::vector<WideLine> wide_lines;
        std::vector<std::size_t> checkpoints;
        std::vector<DirectiveRange> directives;
    };

    Slang::ComPtr<ISlangBlob> contents;
    mutable std::once_flag index_source;
    mutable SourceIndex index;

    static SourceIndex build_index(std::string_view text) {
        SourceIndex result;
        auto begin = after_bom(text);
        auto hash = std::string_view::npos;
        while (true) {
            const auto newline = text.find_first_of("\r\n", begin);
            const auto end = std::min(newline, text.size());
            const auto line = text.substr(begin, end - begin);
            // A hash anywhere in the logical line's prefix makes the location ambiguous.
            if (hash == std::string_view::npos) {
                const auto mark = line.find('#');
                if (mark != std::string_view::npos) {
                    hash = begin + mark;
                }
            }
            if (hash != std::string_view::npos && (end == text.size() || end == begin || text[end - 1] != '\\')) {
                result.directives.push_back({hash + 1, end});
                hash = std::string_view::npos;
            }
            // Short lines can scan their columns directly. A wide ASCII line only needs its end;
            // a wide UTF-8 line needs sparse checkpoints to bound the number of skipped bytes.
            if (line.size() > column_stride && std::any_of(line.begin(), line.end(), is_continuation)) {
                const auto first = result.checkpoints.size();
                std::size_t column = 0;
                for (auto byte = begin; byte < end; ++byte) {
                    if (!is_continuation(text[byte]) && column++ % column_stride == 0) {
                        result.checkpoints.push_back(byte);
                    }
                }
                result.wide_lines.push_back({result.line_ends.size(), first, result.checkpoints.size() - first});
            }
            result.line_ends.push_back(end);
            if (newline == std::string_view::npos) {
                return result;
            }
            begin = after_newline(text, end);
        }
    }

    std::size_t column_offset(
        std::string_view text, std::size_t line, std::size_t begin, std::size_t end, std::size_t column
    ) const {
        if (end - begin > column_stride) {
            const auto wide = std::lower_bound(
                index.wide_lines.begin(), index.wide_lines.end(), line,
                [](const WideLine& candidate, std::size_t number) { return candidate.line < number; });
            if (wide == index.wide_lines.end() || wide->line != line) {
                require(column < end - begin, "Slang declaration column is outside the line");
                return begin + column;
            }
            const auto block = column / column_stride;
            require(block < wide->checkpoint_count, "Slang declaration column is outside the line");
            begin = index.checkpoints[wide->first_checkpoint + block];
            column %= column_stride;
        }

        // Slang counts code points, so a UTF-8 continuation byte does not advance the column.
        for (auto offset = begin; offset < end; ++offset) {
            if (is_continuation(text[offset])) {
                continue;
            }
            if (column == 0) {
                return offset;
            }
            --column;
        }
        throw std::runtime_error("Slang declaration column is outside the line");
    }

    static bool is_continuation(char byte) {
        return (static_cast<unsigned char>(byte) & 0xc0) == 0x80;
    }

    static std::size_t after_bom(std::string_view text) {
        return text.substr(0, 3) == "\xef\xbb\xbf" ? 3u : 0u;
    }

    static std::size_t after_newline(std::string_view text, std::size_t end) {
        const auto next = end + 1;
        return next < text.size() && (text[next] == '\r' || text[next] == '\n') && text[next] != text[end] ?
            next + 1 : next;
    }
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
            capture_source(path, *blob, !delegate);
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

    void capture_source(const char* path, ISlangBlob* blob, bool share_blob) {
        try {
            const auto file = os_path(path);
            require(!file.empty(), "Slang source has no path on disk");
            remember(path, file, blob, share_blob);
        } catch (...) {
            // Metadata errors must not change the result of a successful compiler read.
            failed = true;
        }
    }

    std::pair<fs::path, const CapturedFile*> captured_source(const char* path) {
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
        return {file, &captured->second};
    }

    std::map<fs::path, std::string_view> captured_files() {
        std::lock_guard<std::mutex> lock(mutex);
        require(!failed, "Could not capture consistent bytes from Slang's filesystem reads");
        std::map<fs::path, std::string_view> captured;
        for (const auto& entry : source_paths) {
            const auto& [path, source] = entry.second;
            captured.try_emplace(path, source->bytes());
        }
        return captured;
    }

    bool has_remapped_locations() const {
        return remapped;
    }

private:
    using CapturedSource = std::pair<fs::path, const CapturedFile*>;

    Slang::ComPtr<ISlangFileSystem> delegate;
    Slang::ComPtr<ISlangFileSystemExt> extended;
    Slang::ComPtr<ISlangMutableFileSystem> writable;
    std::mutex mutex;
    std::map<fs::path, Slang::ComPtr<ISlangBlob>> native_blobs;
    std::map<fs::path, CapturedFile> sources;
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

    void remember(const char* compiler_path, const fs::path& path, ISlangBlob* blob, bool share_blob) {
        const auto canonical = fs::canonical(path);
        auto file = fs::absolute(path).lexically_normal();
        std::error_code error;
        if (!fs::equivalent(file, canonical, error)) {
            file = canonical;
        }
        std::lock_guard<std::mutex> lock(mutex);
        auto captured = sources.find(canonical);
        if (captured == sources.end()) {
            // Only our FileBlob guarantees immutable storage. Copy bytes from a custom filesystem.
            Slang::ComPtr<ISlangBlob> contents(share_blob ? blob : new FileBlob(std::string(blob_bytes(*blob))));
            captured = sources.try_emplace(canonical, std::move(contents)).first;
            if (may_remap_locations(file, captured->second.bytes())) {
                remapped = true;
            }
        } else if (!same_bytes(captured->second.bytes(), blob_bytes(*blob))) {
            failed = true;
        }
        const auto [alias, new_alias] = source_paths.try_emplace(compiler_path, CapturedSource{file, &captured->second});
        if (!new_alias && alias->second.first != file) {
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
        if (indexed_modules < count) {
            specialized_fields.clear();
            specialized_types.clear();
            specialized_type_scopes.clear();
        }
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

        const auto cached = specialized_types.find(type);
        if (cached != specialized_types.end()) {
            return cached->second;
        }

        // The exact handle and its resolution (including misses) are valid for this session's module index.
        const auto resolution = resolve_specialized_type(type);
        if (specialized_types.size() == 256) {
            specialized_types.clear();
        }
        specialized_types.emplace(type, resolution);
        return resolution;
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

    using FieldResolutions = std::map<slang::VariableReflection*, DeclarationResolution>;
    struct SpecializedFields {
        slang::GenericReflection* generic;
        FieldResolutions resolutions;
    };

    struct SpecializedTypes {
        slang::GenericReflection* generic;
        Identities<slang::TypeReflection> resolutions;
        bool complete = true;
    };

    SlangInt indexed_modules = 0;
    std::set<slang::DeclReflection*> declarations;
    Identities<slang::TypeReflection> types;
    Identities<slang::VariableReflection> variables;
    Identities<slang::FunctionReflection> functions;
    mutable std::vector<SpecializedFields> specialized_fields;
    mutable std::map<slang::TypeReflection*, DeclarationResolution> specialized_types;
    mutable std::vector<SpecializedTypes> specialized_type_scopes;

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
        const auto cached = std::find_if(
            specialized_fields.begin(), specialized_fields.end(),
            [generic](const auto& entry) { return entry.generic == generic; }
        );
        if (cached == specialized_fields.end()) {
            // Generators often walk all fields of a specialization together. Keep only the recent ones.
            if (specialized_fields.size() == 8) {
                specialized_fields.pop_back();
            }
            auto resolutions = index_specialized_fields(owner, generic);
            specialized_fields.insert(specialized_fields.begin(), {generic, std::move(resolutions)});
        } else {
            std::rotate(specialized_fields.begin(), cached, cached + 1);
        }
        const auto& resolutions = specialized_fields.front().resolutions;
        const auto found = resolutions.find(field);
        return found == resolutions.end() ? DeclarationResolution{} : found->second;
    }

    FieldResolutions index_specialized_fields(slang::DeclReflection* owner, slang::GenericReflection* generic) const {
        auto* type = owner->getType();
        const auto count = type ? type->getFieldCount() : 0;
        if (count == 0) {
            return {};
        }

        // The SDK has no variable-to-declaration conversion. Index the owner's children by name and type.
        std::map<std::string_view, Identities<slang::TypeReflection>> children;
        for (auto* child : owner->getChildren()) {
            if (auto* variable = child->asVariable(); variable && variable->getName()) {
                auto& named = children[variable->getName()];
                const auto [entry, inserted] = named.try_emplace(variable->getType(), child);
                if (!inserted) {
                    entry->second = nullptr;
                }
            }
        }

        // Fields from the type carry the enclosing generic context needed to replay the substitution.
        FieldResolutions resolutions;
        for (unsigned index = 0; index < count; ++index) {
            auto* origin = type->getFieldByIndex(index);
            auto* field = origin ? origin->applySpecializations(generic) : nullptr;
            if (!field) {
                continue;
            }
            const auto [entry, inserted] = resolutions.try_emplace(field);
            if (!inserted) {
                entry->second = ambiguous();
                continue;
            }
            const auto* name = origin->getName();
            auto* field_type = origin->getType();
            if (name && field_type) {
                const auto named = children.find(name);
                if (named != children.end()) {
                    const auto child = named->second.find(field_type);
                    if (child != named->second.end()) {
                        entry->second = child->second ? resolve(child->second) : ambiguous();
                    }
                }
            }
        }
        return resolutions;
    }

    DeclarationResolution resolve_specialized_type(slang::TypeReflection* type) const {
        auto* generic = type->getGenericContainer();
        auto* generic_declaration = generic ? generic->getInnerDecl() : nullptr;
        if (declarations.find(generic_declaration) == declarations.end()) {
            return {};
        }

        const auto cached = std::find_if(
            specialized_type_scopes.begin(), specialized_type_scopes.end(),
            [generic](const auto& entry) { return entry.generic == generic; }
        );
        if (cached != specialized_type_scopes.end()) {
            std::rotate(specialized_type_scopes.begin(), cached, cached + 1);
            const auto& scope = specialized_type_scopes.front();
            return scope.complete ? find(scope.resolutions, type) :
                scan_specialized_types(generic_declaration, generic, type, nullptr);
        }

        if (specialized_type_scopes.size() == 8) {
            specialized_type_scopes.pop_back();
        }
        SpecializedTypes scope{generic, {}};
        const auto resolution = scan_specialized_types(generic_declaration, generic, type, &scope);
        specialized_type_scopes.insert(specialized_type_scopes.begin(), std::move(scope));
        return resolution;
    }

    static DeclarationResolution scan_specialized_types(
        slang::DeclReflection* owner, slang::GenericReflection* generic, slang::TypeReflection* requested,
        SpecializedTypes* scope
    ) {
        // Replay the substitution once for all nested types in this scope. Only exact
        // reflection identities can establish an origin; names can be ambiguous.
        DeclarationResolution match;
        std::set<slang::DeclReflection*> visited;
        std::vector<slang::DeclReflection*> pending{owner};
        while (!pending.empty()) {
            auto* declaration = pending.back();
            pending.pop_back();
            if (!declaration || !visited.insert(declaration).second) {
                continue;
            }

            if (auto* candidate = declared_type(declaration)) {
                auto* type = candidate->applySpecializations(generic);
                if (scope && scope->complete) {
                    add(scope->resolutions, type, declaration);
                    if (scope->resolutions.size() > 4096) {
                        // Keep resolving the requested type, but leave very large scopes
                        // to the bounded cache of individual query results.
                        scope->resolutions.clear();
                        scope->complete = false;
                    }
                }
                if (type == requested) {
                    match = match.declaration || match.issue == MappingIssue::AmbiguousDeclaration ?
                        ambiguous() : DeclarationResolution{declaration};
                    if (match.issue == MappingIssue::AmbiguousDeclaration && (!scope || !scope->complete)) {
                        return match;
                    }
                }
            }
            append_children(pending, declaration);
        }
        return match;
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
    append_count(record, begin);
    append_count(record, end);
}

inline bool is_range_boundary(std::string_view bytes, std::size_t offset) {
    if (offset == bytes.size()) {
        return true;
    }
    return (static_cast<unsigned char>(bytes[offset]) & 0xc0) != 0x80 &&
        !(offset > 0 && bytes[offset - 1] == '\r' && bytes[offset] == '\n');
}

// Pack ranges count UTF-16 units after removing the UTF-8 BOM and folding CRLF and CR to LF.
// The editor fingerprint hashes that same normalized text encoded as UTF-8.
struct EditorText {
    std::size_t length = 0;
    Digest hash{};

    EditorText(std::string_view bytes, bool utf8, const Digest& raw_hash) : valid(utf8) {
        if (!utf8) {
            return;
        }
        first_byte = bytes.substr(0, 3) == "\xef\xbb\xbf" ? 3 : 0;
        const bool normalize = first_byte != 0 || bytes.find('\r') != std::string_view::npos;
        if (first_byte == 0 && (!normalize || bytes.find("\r\n") == std::string_view::npos) &&
            std::all_of(bytes.begin(), bytes.end(), [](unsigned char character) { return character < 0x80; })) {
            length = bytes.size();
            if (normalize) {
                // Standalone CRs change the normalized hash but keep the same offsets.
                std::string normalized(bytes);
                std::replace(normalized.begin(), normalized.end(), '\r', '\n');
                hash = sha256(normalized);
            } else {
                hash = raw_hash;
            }
            return;
        }

        std::string normalized;
        if (normalize) {
            normalized.reserve(bytes.size());
        }
        std::size_t skipped = first_byte;
        for (auto byte = first_byte; byte < bytes.size();) {
            const auto width = character_width(bytes, byte);
            const auto code_units = width == 4 ? 2u : 1u;
            for (std::size_t extra = code_units; extra < width; ++extra) {
                const auto offset = byte + extra;
                const auto block = offset / block_bytes;
                if (corrections.empty() || corrections.back().block != block) {
                    corrections.push_back({block, skipped, 0});
                }
                corrections.back().mask |= std::uint64_t{1} << (offset % block_bytes);
                ++skipped;
            }
            if (normalize) {
                if (bytes[byte] == '\r') {
                    normalized += '\n';
                } else {
                    normalized += bytes.substr(byte, width);
                }
            }
            length += code_units;
            byte += width;
        }
        hash = normalize ? sha256(normalized) : raw_hash;
    }

    std::size_t offset(std::string_view bytes, std::size_t boundary) const {
        require(valid && boundary >= first_byte && boundary <= bytes.size(),
                "Range is outside the UTF-8 editor text");
        if (corrections.empty()) {
            return boundary - first_byte;
        }

        require(is_range_boundary(bytes, boundary), "Range splits an editor character");
        const auto block = boundary / block_bytes;
        const auto next = std::upper_bound(corrections.begin(), corrections.end(), block,
            [](std::size_t value, const Correction& correction) { return value < correction.block; });
        if (next == corrections.begin()) {
            return boundary - first_byte;
        }
        const auto& prior = *std::prev(next);
        const auto mask = prior.block == block
            ? prior.mask & ((std::uint64_t{1} << (boundary % block_bytes)) - 1)
            : prior.mask;
        return boundary - prior.skipped_before - std::bitset<block_bytes>(mask).count();
    }

private:
    static constexpr std::size_t block_bytes = 64;

    // Each marked byte contributes no additional UTF-16 unit. Plain blocks need no entry.
    struct Correction {
        std::size_t block;
        std::size_t skipped_before;
        std::uint64_t mask;
    };

    bool valid;
    std::size_t first_byte = 0;
    std::vector<Correction> corrections;

    static std::size_t character_width(std::string_view bytes, std::size_t byte) {
        const auto lead = static_cast<unsigned char>(bytes[byte]);
        if (lead == '\r' && byte + 1 < bytes.size() && bytes[byte + 1] == '\n') {
            return 2;
        }
        return lead < 0x80 ? 1 : lead < 0xe0 ? 2 : lead < 0xf0 ? 3 : 4;
    }
};

struct Snapshot {
    fs::path physical_path;
    std::string bytes;
    Digest hash;
    bool utf8;
    EditorText editor;

    Snapshot(fs::path path, std::string contents)
        : physical_path(std::move(path)), bytes(std::move(contents)), hash(sha256(bytes)),
          utf8(valid_utf8(bytes)), editor(bytes, utf8, hash) {}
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
        auto path = resolve_file(key);
        auto bytes = read_binary(path);
        return snapshots.try_emplace(key, std::move(path), std::move(bytes)).first->second;
    }

    void verify_input(const Key& key, std::string_view expected) {
        const auto path = resolve_file(key);
        std::ifstream input(path, std::ios::binary);
        if (!input) {
            throw std::runtime_error("Cannot open reflection input: " + path.string());
        }
        input.exceptions(std::ios::badbit);
        std::array<char, 64 * 1024> buffer;
        do {
            input.read(buffer.data(), static_cast<std::streamsize>(buffer.size()));
            const auto count = static_cast<std::size_t>(input.gcount());
            require(count <= expected.size() && expected.substr(0, count) == std::string_view(buffer.data(), count),
                    "Reflection input changed since generation");
            expected.remove_prefix(count);
        } while (input);
        require(input.eof(), "Cannot read reflection input");
        require(expected.empty(), "Reflection input changed since generation");
    }

    void check_pack_path(const fs::path& path) const {
        const auto parent = fs::weakly_canonical(path.parent_path());
        relative_to(parent, real_build);
        const auto real_path = fs::weakly_canonical(parent / path.filename());
        require(physical_paths.find(real_path) == physical_paths.end(),
                "Reflection pack would replace a source, input, or output");
    }

private:
    const fs::path real_project;
    const fs::path real_build;
    std::map<Key, Snapshot> snapshots;
    std::set<fs::path> physical_paths;

    fs::path resolve_file(const Key& key) {
        const bool in_project = key.first == FileRoot::workspace;
        auto path = fs::canonical((in_project ? project : build) / utf8_path(key.second));
        relative_to(path, in_project ? real_project : real_build);
        require(fs::is_regular_file(path), "Reflection input is not a regular file");
        physical_paths.insert(path);
        return path;
    }

    static fs::path absolute_directory(const fs::path& path) {
        require(!path.empty() && fs::is_directory(path), "Expected an existing project or build directory");
        // Preserve workspace spelling in the index key; check real paths separately for containment.
        return fs::absolute(path).lexically_normal();
    }
};

inline void append_file(std::string& record, const Files::Key& key, const Digest& hash, const EditorText* editor) {
    record += root_tag(key.first);
    append_text(record, key.second);
    append_bytes(record, hash);
    if (editor) {
        require(editor->length <= (std::numeric_limits<std::int32_t>::max)(),
                "Reflection file exceeds editor offset limits");
        append_count(record, editor->length);
        append_bytes(record, editor->hash);
    } else {
        // v1's NO_EDITOR_TEXT marker for a raw-only fingerprint.
        append_count(record, (std::numeric_limits<std::uint32_t>::max)());
        append_bytes(record, Digest{});
    }
}

struct ReverseRow {
    std::uint32_t begin, end, shader, binding, destination;

    bool operator<(const ReverseRow& other) const {
        return std::tie(begin, end, shader, binding, destination) <
            std::tie(other.begin, other.end, other.shader, other.binding, other.destination);
    }
};

struct Record {
    Digest key;
    std::string bytes;
    std::size_t source;
};

struct Pack {
    struct OutputFile {
        const Snapshot& snapshot;
        std::size_t id;
        std::vector<ReverseRow>& reverse;
    };

    fs::path path;
    std::string header;
    std::vector<Record> records;
    std::map<Files::Key, std::size_t> file_ids;
    std::string file_table;
    std::set<std::size_t> inputs;
    std::map<std::size_t, std::vector<ReverseRow>> reverse;
    std::map<FileRoot, std::map<fs::path, OutputFile>> outputs;

    std::size_t file_id(const Files::Key& key, const Snapshot& file) {
        return file_id(key, file.hash, file.utf8 ? &file.editor : nullptr);
    }

    const OutputFile& output(Files& files, const FilePath& file) {
        auto& by_path = outputs[file.root];
        if (const auto found = by_path.find(file.path); found != by_path.end()) {
            return found->second;
        }
        const auto key = files.key(file);
        const auto& snapshot = files.read(key);
        const auto id = file_id(key, snapshot);
        return by_path.try_emplace(file.path, OutputFile{snapshot, id, reverse[id]}).first->second;
    }

    void add_input(Files& files, const FilePath& path, std::string_view expected, bool mapped) {
        const auto key = files.key(path);
        if (mapped) {
            const auto& file = files.read(key);
            require(file.bytes == expected, "Reflection input changed since generation");
            inputs.insert(file_id(key, file));
        } else {
            files.verify_input(key, expected);
            inputs.insert(file_id(key, sha256(expected), nullptr));
        }
    }

private:
    std::size_t file_id(const Files::Key& key, const Digest& hash, const EditorText* editor) {
        const auto [entry, inserted] = file_ids.try_emplace(key, file_ids.size());
        if (inserted) {
            append_file(file_table, key, hash, editor);
            require(file_table.size() <= max_index_size - 4, "Reflection metadata file table exceeds 32 MiB");
        }
        return entry->second;
    }
};

inline void atomic_write(const Pack& pack) {
    // A suffix for the temporary file, not part of the protocol. Exactly one
    // writer may own a pack; readers only ever open its final name.
    static std::atomic<unsigned long long> serial{0};
    auto temporary = pack.path;
    temporary += ".tmp-" + std::to_string(std::chrono::steady_clock::now().time_since_epoch().count()) +
        "-" + std::to_string(serial.fetch_add(1, std::memory_order_relaxed));
#if defined(__cpp_lib_ios_noreplace) && __cpp_lib_ios_noreplace >= 202207L
    constexpr auto open_mode = std::ios::binary | std::ios::noreplace;
#else
    constexpr auto open_mode = std::ios::binary;
    require(fs::symlink_status(temporary).type() == fs::file_type::not_found,
            "Reflection metadata temporary file already exists");
#endif
    bool created = false;
    try {
        std::ofstream output(temporary, open_mode);
        created = output.is_open();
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
        if (!pack.reverse.empty()) {
            constexpr auto block_size = (64 * 1024 / reverse_entry_size) * reverse_entry_size;
            std::string block;
            block.reserve(block_size);
            for (const auto& [_, rows] : pack.reverse) {
                for (const auto& [begin, end, shader, binding, destination] : rows) {
                    append_range(block, begin, end);
                    append_count(block, shader);
                    append_count(block, binding);
                    append_count(block, destination);
                    if (block.size() == block_size) {
                        write(block);
                        block.clear();
                    }
                }
            }
            if (!block.empty()) {
                write(block);
            }
        }
        output.close();
        fs::rename(temporary, pack.path);
    } catch (...) {
        if (created) {
            std::error_code ignored;
            fs::remove(temporary, ignored);
        }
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

inline void add_source(
    Files& files,
    Pack& pack,
    const Files::Key& source_key,
    const Snapshot& source,
    const SourceMappings& mappings
) {
    Record record{sha256(source_key.second), {}, pack.records.size()};
    append_count(record.bytes, pack.file_id(source_key, source));
    append_item_count(record.bytes, mappings.size());
    std::size_t previous_end = 0;
    std::size_t binding_index = 0;
    for (const auto& [begin, mapping] : mappings) {
        const auto& [end, destinations] = mapping;
        require(begin >= previous_end && begin < end && end <= source.bytes.size(),
                "Invalid or overlapping Slang declaration range");
        require(!destinations.empty(), "A mapping needs at least one generated C++ range");
        previous_end = end;
        append_range(record.bytes, source.editor.offset(source.bytes, begin), source.editor.offset(source.bytes, end));
        append_item_count(record.bytes, destinations.size());

        std::set<std::tuple<fs::path, std::size_t, std::size_t, Relationship>> seen;
        std::size_t destination_index = 0;
        for (const auto& destination : destinations) {
            const auto& [output, id, reverse] = pack.output(files, destination.file);
            const auto bytes = std::string_view(output.bytes);
            const auto start = destination.begin;
            const auto stop = destination.end;
            require(output.utf8 && start < stop && stop <= bytes.size(),
                    "Generated C++ range must match UTF-8 document boundaries");
            const auto editor_begin = output.editor.offset(bytes, start);
            const auto editor_end = output.editor.offset(bytes, stop);
            if (destination.relationship == Relationship::Declaration) {
                check_name(bytes, {bytes.substr(start, stop - start), start});
            } else {
                require(destination.relationship == Relationship::DerivedValue, "Unknown reflection relationship");
            }
            if (destinations.size() > 1) {
                require(seen.emplace(output.physical_path, start, stop, destination.relationship).second,
                        "Duplicate generated C++ range");
            }
            append_count(record.bytes, id);
            append_range(record.bytes, editor_begin, editor_end);
            record.bytes += destination.relationship == Relationship::Declaration ? '\0' : '\1';
            require(reverse.size() < max_index_size / reverse_entry_size, "Reflection reverse record exceeds 32 MiB");
            reverse.push_back({static_cast<std::uint32_t>(editor_begin), static_cast<std::uint32_t>(editor_end),
                static_cast<std::uint32_t>(record.source), static_cast<std::uint32_t>(binding_index),
                static_cast<std::uint32_t>(destination_index++)});
        }
        ++binding_index;
    }
    require(record.bytes.size() <= max_record_size, "Reflection metadata shader record exceeds 16 MiB");
    pack.records.push_back(std::move(record));
}

inline void append_index(std::string& header, const std::vector<Record>& records) {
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

inline void append_reverse_directory(Pack& pack) {
    if (pack.reverse.empty()) {
        append_item_count(pack.header, 0);
        return;
    }

    // Rows were grouped as sources were encoded. Resolve their ordinals after sorting source digests.
    std::vector<std::uint32_t> ordinals(pack.records.size());
    for (std::size_t shader = 0; shader < pack.records.size(); ++shader) {
        ordinals[pack.records[shader].source] = static_cast<std::uint32_t>(shader);
    }
    append_item_count(pack.header, pack.reverse.size());
    for (auto& [file, rows] : pack.reverse) {
        append_count(pack.header, file);
        append_count(pack.header, rows.size() * reverse_entry_size);
        for (auto& row : rows) {
            row.shader = ordinals[row.shader];
        }
        std::sort(rows.begin(), rows.end());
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
    Pack pack;
    pack.path = files.build / ".jb-slanglsp" / "reflection" / "v1" / (variant + ".pack");
    pack.header.assign("JBSLRPK\1", 8);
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
    std::sort(pack.records.begin(), pack.records.end(), [](const Record& a, const Record& b) {
        return a.key < b.key;
    });
    append_reverse_directory(pack);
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

    // Read small files without a separate size query. For larger files the size
    // is only an allocation hint: the stream remains the source of truth.
    std::array<char, 8192> chunk;
    input.read(chunk.data(), chunk.size());
    std::string bytes(chunk.data(), static_cast<std::size_t>(input.gcount()));
    if (input && input.peek() != std::char_traits<char>::eof()) {
        std::error_code error;
        const auto size = fs::file_size(path, error);
        constexpr std::uintmax_t max_preallocation = 16 * 1024 * 1024;
        const auto target = static_cast<std::size_t>(std::min(size, max_preallocation));
        if (!error && target > bytes.size()) {
            const auto start = bytes.size();
            const auto remaining = static_cast<std::streamsize>(target - start);
#if defined(__cpp_lib_string_resize_and_overwrite) && __cpp_lib_string_resize_and_overwrite >= 202110L
            std::exception_ptr failure;
            bytes.resize_and_overwrite(target, [&](char* destination, std::size_t) noexcept {
                try {
                    input.read(destination + start, remaining);
                    return start + static_cast<std::size_t>(input.gcount());
                } catch (...) {
                    failure = std::current_exception();
                    return start;
                }
            });
            if (failure) {
                std::rethrow_exception(failure);
            }
#else
            bytes.resize(target);
            input.read(bytes.data() + start, remaining);
            bytes.resize(start + static_cast<std::size_t>(input.gcount()));
#endif
        }

        while (input) {
            input.read(chunk.data(), chunk.size());
            bytes.append(chunk.data(), static_cast<std::size_t>(input.gcount()));
        }
    }
    if (input.bad() || !input.eof()) {
        throw std::runtime_error("Cannot read reflection input: " + path.string());
    }
    return bytes;
}

/** \endcond */

/**
 * Collects Slang source provenance and generated C++ ranges for one build variant.
 * Use the same object for all shaders and generated files that should appear in that variant's pack.
 */
class ReflectionMetadata {
public:
    /**
     * Start collecting mappings for one build variant.
     * \param build_variant Workspace, build directory, and identity of the C++ consumer.
     * The helper copies the paths and identity strings it needs.
     * \throws std::runtime_error If a directory is missing or the build identity is invalid.
     */
    explicit ReflectionMetadata(const BuildVariant& build_variant)
        : workspace_root(fs::absolute(build_variant.workspace_root).lexically_normal()),
          build_directory(fs::absolute(build_variant.build_directory).lexically_normal()),
          build_identity(detail::build_fields(build_variant, detail::Files(workspace_root, build_directory))) {}

    ReflectionMetadata(const ReflectionMetadata&) = delete; ///< A metadata batch cannot be copied.
    ReflectionMetadata& operator=(const ReflectionMetadata&) = delete; ///< A metadata batch cannot be copy-assigned.

    /**
     * Create a Slang session that captures the bytes actually read by the compiler.
     * Use this in place of `IGlobalSession::createSession()` for every session whose
     * reflection objects you pass to record(). Load disk-backed modules through the
     * returned session as usual.
     * \param global Existing Slang global session.
     * \param description Your existing session settings. The helper wraps the supplied
     * filesystem without modifying the description.
     * \param[out] result Receives the Slang session reference on success; set to null otherwise.
     * \return The result of creating the Slang session.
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
     * Load a module from memory and capture the exact bytes given to Slang.
     * Use this instead of calling `ISession::loadModuleFromSource()` directly.
     * Pass your existing source buffer if it is already loaded.
     *
     * \code{.cpp}
     * const auto bytes = jb_slanglsp::reflection::read_binary(sourcePath);
     * Slang::ComPtr<slang::IBlob> diagnostics;
     * auto* module = metadata.loadModuleFromSource(
     *     *session, "material", sourcePath, bytes, diagnostics.writeRef());
     * \endcode
     *
     * \param session Session created by createSession() on this object.
     * \param name Slang module name.
     * \param source_file On-disk path of the original Slang source. To map declarations,
     * use a source file inside the workspace.
     * \param bytes Exact source bytes to compile. They must match the saved file when
     * publish() validates the inputs; providing a path does not map rewritten source to that file.
     * \param[out] diagnostics Optional Slang compiler diagnostics.
     * \return The loaded module, or null if Slang could not load it.
     * \throws std::runtime_error If the session was not created by this object.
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
            capture.files->capture_source(path.c_str(), source.get(), true);
        }
        return module;
    }

    /**
     * Read and track a file your generator uses outside Slang, such as a C++ template.
     * Generate from the returned bytes so publish() can verify exactly what the generator read.
     * Repeated reads of the same normalized path return the original snapshot.
     *
     * \code{.cpp}
     * const auto& templateText = metadata.readInput(templatePath);
     * const auto output = renderBindings(templateText, reflectedTypes);
     * \endcode
     *
     * \param input File inside the workspace or build directory; relative paths use the working directory.
     * \return Raw file bytes, valid until this object is destroyed.
     * \throws std::runtime_error If the file cannot be opened or read.
     */
    const std::string& readInput(const fs::path& input) {
        const auto file = absolute_path(input);
        const auto found = extra_inputs.find(file);
        if (found != extra_inputs.end()) {
            return found->second;
        }
        return extra_inputs.emplace(file, read_binary(file)).first->second;
    }

    /**
     * Link a generated C++ range to the Slang declaration it came from.
     * Call once per contributing reflection object if the same range has several origins.
     * The helper resolves the source location here; unresolved or unverified links are
     * skipped and reported in MetadataWriteResult::diagnostics.
     *
     * \code{.cpp}
     * const auto begin = output.size(); // output is the std::string written to headerPath.
     * output += cppFieldName;
     * metadata.record(*session, fieldLayout, {headerPath, begin, output.size()});
     * \endcode
     *
     * \tparam Reflected Slang reflection type: `DeclReflection`, `TypeReflection`,
     * `TypeLayoutReflection`, `VariableReflection`, `VariableLayoutReflection`,
     * `FunctionReflection`, `EntryPointReflection`, `IEntryPoint`, or `GenericReflection`.
     * For an overloaded function, pass the chosen overload rather than the overload set.
     * \param session Session created by createSession() on this object.
     * \param reflected Live reflection object belonging to that session.
     * \param generated Byte range in the final generated C++ file. For a declaration,
     * select the complete unqualified C++ identifier; it may differ from the Slang name.
     * \param relationship Use Relationship::Declaration for a C++ declaration or
     * Relationship::DerivedValue for literals, expressions, or other navigation-only text.
     * \throws std::runtime_error If the session is unregistered, the range is empty or
     * reversed, or the same source was read with conflicting contents.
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

        auto& source = sources.try_emplace(origin.file, RecordedSource{origin.source, {}, {}}).first->second;
        source.verify(origin.source);
        auto& mapping = source.mappings.try_emplace(
            origin.offset, RecordedMapping{std::string(origin.name), {}}).first->second;
        detail::require(mapping.name == origin.name, "Conflicting Slang identifiers at the same byte offset");
        mapping.generated[generated_file].emplace(generated.begin, generated.end, relationship);
        capture.used = true;
    }

    /**
     * Report that no Slang reflection object is available for a generated range.
     * Records a diagnostic without adding a mapping.
     * \param session Session created by createSession() on this object.
     * \param generated Generated range for which the source object is missing.
     * \param relationship Relationship the generator intended for this range.
     * \throws std::runtime_error If the session is unregistered or the range is empty or reversed.
     */
    void record(
        slang::ISession& session, std::nullptr_t, const GeneratedCppSpan& generated,
        Relationship relationship = Relationship::Declaration
    ) {
        record(session, static_cast<slang::DeclReflection*>(nullptr), generated, relationship);
    }

    /**
     * Validate the captured inputs and atomically replace the build variant's metadata pack.
     * Each call writes the complete set of mappings collected by this object, without
     * merging an existing pack. Write and close all generated files before calling this.
     * \pre No other writer is publishing metadata for the same build variant.
     * \return On failure, MetadataWriteResult::error describes the problem and any
     * previous pack stays in place. Check MetadataWriteResult::diagnostics even on
     * success for mappings that were skipped.
     */
    MetadataWriteResult publish() {
        try {
            detail::Files files(workspace_root, build_directory);
            auto pack = detail::start_pack(files, build_identity, sources.size());
            const auto outputs = mapped_outputs();
            for (const auto& [path, bytes] : captured_dependencies()) {
                // Reuse the validated disk snapshot for range encoding only where it will be needed.
                const bool mapped = sources.find(path) != sources.end() || outputs.find(path) != outputs.end();
                pack.add_input(files, rooted_path(path), bytes, mapped);
            }
            for (const auto& [source_path, recorded] : sources) {
                const auto source_key = files.key(rooted_path(source_path));
                const auto& source = files.read(source_key);
                detail::require(source.utf8 && source.bytes == recorded.original->bytes(),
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
                detail::add_source(files, pack, source_key, source, mappings);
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
        const detail::CapturedFile* source = nullptr;
        std::string_view name;
        std::size_t offset = 0;
    };

    struct RecordedMapping {
        std::string name;
        std::map<fs::path, std::set<std::tuple<std::size_t, std::size_t, Relationship>>> generated;
    };

    struct RecordedSource {
        const detail::CapturedFile* original;
        std::map<std::size_t, RecordedMapping> mappings;
        std::vector<const detail::CapturedFile*> verified;

        void verify(const detail::CapturedFile* source) {
            if (source == original || std::find(verified.begin(), verified.end(), source) != verified.end()) {
                return;
            }
            detail::require(detail::same_bytes(original->bytes(), source->bytes()),
                            "Slang sessions used different bytes for the same source file");
            verified.push_back(source);
        }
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
        auto [file, source] = files.captured_source(location.filePath);
        const auto* name = declaration->getName();
        detail::require(name && *name, "Slang declaration does not have a name");
        const auto offset = source->identifier_offset(location, name);
        return {std::move(file), source, name, offset};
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

    std::set<fs::path> mapped_outputs() const {
        std::set<fs::path> outputs;
        for (const auto& [source_path, source] : sources) {
            for (const auto& [offset, mapping] : source.mappings) {
                for (const auto& [path, spans] : mapping.generated) {
                    outputs.insert(path);
                }
            }
        }
        return outputs;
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

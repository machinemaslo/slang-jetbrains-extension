#include <algorithm>
#include <cstdint>
#include <fstream>
#include <iterator>
#include <sstream>
#include <stdexcept>
#include <string>
#include <string_view>
#include <tuple>
#include <vector>

// Independent encoder for the fixture's range links.
static void number(std::ostream& out, std::uint64_t value, unsigned width) {
    for (unsigned i = 0; i < width; ++i) {
        out.put(static_cast<char>(value & 0xff));
        value >>= 8;
    }
}

static void text(std::ostream& out, std::string_view value) {
    number(out, value.size(), 4);
    out << value;
}

static void digest(std::ostream& out, const std::string& hex) {
    if (hex.size() != 64) {
        throw std::runtime_error("Expected a fixture SHA-256 digest");
    }
    for (std::size_t i = 0; i < hex.size(); i += 2) {
        number(out, std::stoul(hex.substr(i, 2), nullptr, 16), 1);
    }
}

static std::string read(const char* path) {
    std::ifstream input(path, std::ios::binary);
    input.exceptions(std::ios::badbit | std::ios::failbit);
    return {std::istreambuf_iterator<char>(input), std::istreambuf_iterator<char>()};
}

static std::size_t editor_length(std::string_view bytes) {
    std::size_t length = 0;
    for (std::size_t i = bytes.substr(0, 3) == "\xef\xbb\xbf" ? 3 : 0; i < bytes.size(); ++i) {
        const auto byte = static_cast<unsigned char>(bytes[i]);
        if ((byte & 0xc0) != 0x80 && !(i > 0 && bytes[i - 1] == '\r' && byte == '\n')) {
            length += byte >= 0xf0 ? 2 : 1;
        }
    }
    return length;
}

static std::size_t fixture_offset(std::string_view bytes, std::string_view name) {
    const auto offset = bytes.find(name);
    if (offset == std::string::npos) {
        throw std::runtime_error("Fixture declaration not found");
    }
    return editor_length(bytes.substr(0, offset));
}

static void range(std::ostream& out, std::size_t offset, std::size_t length) {
    number(out, offset, 4);
    number(out, offset + length, 4);
}

static void destination(std::ostream& out, std::size_t offset, std::size_t length, int relationship) {
    number(out, 2, 4); // Output file ID
    range(out, offset, length);
    number(out, relationship, 1);
}

static void snapshot(std::ostream& out, int root, const char* path, const char* hash,
                     std::string_view contents, const char* editor_hash) {
    number(out, root, 1);
    text(out, path);
    digest(out, hash);
    number(out, editor_length(contents), 4);
    digest(out, editor_hash);
}

int main(int argc, char** argv) {
    if (argc != 18) {
        return 2;
    }
    const auto source = read(argv[6]);
    const auto generated = read(argv[10]);
    std::ostringstream preamble;
    preamble.write("JBSLRPK\1", 8);
    number(preamble, 1, 4);
    number(preamble, 1, 4);
    text(preamble, "cmake");
    text(preamble, "host");
    text(preamble, argv[2]); // Configuration
    text(preamble, "");

    std::ostringstream files;
    number(files, 3, 4);
    snapshot(files, 0, argv[4], argv[5], source, argv[14]);
    snapshot(files, 0, argv[12], argv[13], read(argv[17]), argv[16]);
    snapshot(files, 1, argv[8], argv[9], generated, argv[15]);
    const auto table = files.str();
    number(preamble, table.size(), 4);
    preamble << table;
    number(preamble, 1, 4);
    number(preamble, 1, 4); // Input file ID

    std::vector<std::tuple<std::size_t, std::size_t, int, int>> reverse;
    std::ostringstream record;
    number(record, 0, 4); // Slang file ID
    number(record, 3, 4);
    range(record, fixture_offset(source, argv[7]), std::string_view(argv[7]).size());
    number(record, 1, 4);
    const auto type_offset = fixture_offset(generated, argv[11]);
    const auto type_length = std::string_view(argv[11]).size();
    destination(record, type_offset, type_length, 0);
    reverse.emplace_back(type_offset, type_offset + type_length, 0, 0);

    constexpr std::string_view descriptor = "{\r\n    16, 4\r\n}";
    const auto descriptor_offset = fixture_offset(generated, descriptor);
    const auto member_offset = fixture_offset(generated, "roughness;");
    const auto member_length = std::string_view("roughness").size();
    range(record, fixture_offset(source, "roughness;"), member_length);
    number(record, 2, 4);
    destination(record, member_offset, member_length, 0);
    reverse.emplace_back(member_offset, member_offset + member_length, 1, 0);
    destination(record, descriptor_offset, editor_length(descriptor), 1);
    reverse.emplace_back(descriptor_offset, descriptor_offset + editor_length(descriptor), 1, 1);
    range(record, fixture_offset(source, " material;") + 1, std::string_view("material").size());
    number(record, 1, 4);
    constexpr std::string_view value = "16, 4";
    const auto value_offset = fixture_offset(generated, value);
    destination(record, value_offset, value.size(), 1);
    reverse.emplace_back(value_offset, value_offset + value.size(), 2, 0);

    number(preamble, 1, 4); // One reverse record
    number(preamble, 2, 4); // Output file ID
    number(preamble, reverse.size() * 20, 4);

    const auto prefix = preamble.str();
    const auto body = record.str();
    std::ofstream output(argv[1], std::ios::binary);
    output.exceptions(std::ios::badbit | std::ios::failbit);
    output << prefix;
    digest(output, argv[3]); // Shader key
    number(output, prefix.size() + 48, 8);
    number(output, body.size(), 8);
    output << body;
    std::sort(reverse.begin(), reverse.end());
    for (const auto& [begin, end, binding, destination_index] : reverse) {
        range(output, begin, end - begin);
        number(output, 0, 4); // Shader record ordinal
        number(output, binding, 4);
        number(output, destination_index, 4);
    }
    output.close();
}

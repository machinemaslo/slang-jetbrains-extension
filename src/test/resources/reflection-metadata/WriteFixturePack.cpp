#include <cstdint>
#include <fstream>
#include <iterator>
#include <sstream>
#include <stdexcept>
#include <string>
#include <string_view>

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

static std::size_t fixture_offset(const char* path, std::string_view name) {
    std::ifstream input(path, std::ios::binary);
    input.exceptions(std::ios::badbit | std::ios::failbit);
    const std::string bytes{std::istreambuf_iterator<char>(input), std::istreambuf_iterator<char>()};
    const auto offset = bytes.find(name);
    if (offset == std::string::npos) {
        throw std::runtime_error("Fixture declaration not found");
    }
    return offset;
}

static void range(std::ostream& out, std::size_t offset, std::size_t length) {
    number(out, offset, 8);
    number(out, offset + length, 8);
}

static void destination(std::ostream& out, std::size_t offset, std::size_t length, int relationship) {
    number(out, 2, 4); // Output file ID
    range(out, offset, length);
    number(out, relationship, 1);
}

static void snapshot(std::ostream& out, int root, const char* path, const char* hash) {
    number(out, root, 1);
    text(out, path);
    digest(out, hash);
}

int main(int argc, char** argv) {
    if (argc != 14) {
        return 2;
    }
    std::ostringstream preamble;
    preamble.write("JBSLRPK\0", 8);
    number(preamble, 1, 4);
    number(preamble, 1, 4);
    text(preamble, "cmake");
    text(preamble, "host");
    text(preamble, argv[2]); // Configuration
    text(preamble, "");

    std::ostringstream files;
    number(files, 3, 4);
    snapshot(files, 0, argv[4], argv[5]);
    snapshot(files, 0, argv[12], argv[13]);
    snapshot(files, 1, argv[8], argv[9]);
    const auto table = files.str();
    number(preamble, table.size(), 4);
    preamble << table;
    number(preamble, 1, 4);
    number(preamble, 1, 4); // Input file ID

    std::ostringstream record;
    number(record, 0, 4); // Slang file ID
    number(record, 3, 4);
    range(record, fixture_offset(argv[6], argv[7]), std::string_view(argv[7]).size());
    number(record, 1, 4);
    destination(record, fixture_offset(argv[10], argv[11]), std::string_view(argv[11]).size(), 0);

    constexpr std::string_view descriptor = "{\r\n    16, 4\r\n}";
    const auto generated = fixture_offset(argv[10], descriptor);
    range(record, fixture_offset(argv[6], "roughness;"), std::string_view("roughness").size());
    number(record, 2, 4);
    destination(record, fixture_offset(argv[10], "roughness;"), std::string_view("roughness").size(), 0);
    destination(record, generated, descriptor.size(), 1);
    range(record, fixture_offset(argv[6], " material;") + 1, std::string_view("material").size());
    number(record, 1, 4);
    destination(record, generated, descriptor.size(), 1);

    const auto prefix = preamble.str();
    const auto body = record.str();
    std::ofstream output(argv[1], std::ios::binary);
    output.exceptions(std::ios::badbit | std::ios::failbit);
    output << prefix;
    digest(output, argv[3]); // Shader key
    number(output, prefix.size() + 48, 8);
    number(output, body.size(), 8);
    output << body;
    output.close();
}

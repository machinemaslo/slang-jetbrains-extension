#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <fcntl.h>
#include <mutex>
#include <sys/mman.h>
#include <unistd.h>

namespace observation {
using Digest = std::array<unsigned char, 32>;
constexpr size_t capacity = 512;
constexpr size_t slots = 64;
constexpr uint64_t magic = 0x534c414e47000001ULL;

// Fixed-width little-endian protocol shared with SubmissionJournal.kt (Linux x86-64).
// File creation and allocation happen once, before the first device is returned.
struct Entry {
    uint64_t stamp;
    uint64_t queue;
    uint64_t count;
    Digest hashes[capacity];
};
struct Journal {
    uint64_t version;
    uint64_t pid;
    uint64_t latest;
    uint64_t incomplete;
    Entry entries[slots];
};
static_assert(sizeof(Journal) == 32 + slots * (24 + capacity * 32));
static_assert(std::atomic_ref<uint64_t>::is_always_lock_free);

class Publisher {
    using Sha256 = unsigned char* (*)(const unsigned char*, size_t, unsigned char*);
    void* crypto = nullptr;
    Sha256 sha = nullptr;
    Journal* data = nullptr;
    std::mutex output;
public:
    Publisher() noexcept {
        auto path = std::getenv("SLANG_RENDERDOC_SUBMITTED");
        if (!path) return;
        for (auto library : {"libcrypto.so.3", "libcrypto.so.4"}) {
            crypto = dlopen(library, RTLD_NOW | RTLD_LOCAL);
            if (crypto) break;
        }
        if (!crypto) return;
        sha = reinterpret_cast<Sha256>(dlsym(crypto, "SHA256"));
        if (!sha) return;
        char name[4096];
        auto n = std::snprintf(name, sizeof(name), "%s.%d", path, getpid());
        if (n <= 0 || size_t(n) >= sizeof(name)) return;
        int fd = open(name, O_CREAT | O_EXCL | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0600);
        if (fd < 0) return;
        void* memory = MAP_FAILED;
        if (!posix_fallocate(fd, 0, sizeof(Journal))) {
            memory = mmap(nullptr, sizeof(Journal), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        }
        close(fd);
        if (memory == MAP_FAILED) return;
        data = new (memory) Journal{};
        data->pid = getpid();
        std::atomic_ref(data->version).store(magic);
    }
    ~Publisher() {
        if (data) munmap(data, sizeof(Journal));
        if (crypto) dlclose(crypto);
    }
    bool available() const noexcept { return data && data->pid == uint64_t(getpid()); }
    bool digest(const uint32_t* code, size_t size, Digest& result) const noexcept {
        return available() && sha(reinterpret_cast<const unsigned char*>(code), size, result.data());
    }
    void incomplete() noexcept {
        if (available()) std::atomic_ref(data->incomplete).store(1);
    }
    void publish(uint64_t queue, const Digest* hashes, size_t count) {
        if (!available() || !count) return;
        std::lock_guard guard(output);
        const auto sequence = data->latest + 1;
        auto& row = data->entries[(sequence - 1) % slots];
        // Readers reject torn or overwritten slots by checking the stamp before and after copying.
        std::atomic_ref(row.stamp).store(0);
        row.queue = queue;
        row.count = count;
        std::copy_n(hashes, count, row.hashes);
        std::atomic_ref(row.stamp).store(sequence);
        std::atomic_ref(data->latest).store(sequence);
    }
};
}

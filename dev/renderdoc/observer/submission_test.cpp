// Exercise A -> B -> A directly in memory, including submissions with only a bind.
#include "journal.h"
#include <vulkan/vulkan_raii.hpp>
#include <slang.h>
#include <openssl/sha.h>
#include <chrono>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <memory>
#include <filesystem>
#include <string_view>

using Clock = std::chrono::steady_clock;

int main(int argc, char** argv) try {
    const bool wrap = argc == 2 && std::string_view(argv[1]) == "--wrap";
    const size_t revisions = wrap ? 2 * observation::slots + 1 : 3;
    struct Cleanup {
        std::string path;
        ~Cleanup() {
            if (!path.empty()) std::remove(path.c_str());
        }
    } cleanup;
    if (auto prefix = std::getenv("SLANG_RENDERDOC_SUBMITTED")) {
        auto path = std::string(prefix) + "." + std::to_string(getpid());
        if (std::filesystem::exists(path)) throw std::runtime_error("journal already exists");
        cleanup.path = path;
    }
    vk::raii::Context context;
    const vk::ApplicationInfo app{"Reload test", 1, nullptr, 0, VK_API_VERSION_1_3};
    vk::raii::Instance instance(context, vk::InstanceCreateInfo{{}, &app});
    auto devices = instance.enumeratePhysicalDevices();
    const auto& gpu = devices.at(0);
    auto families = gpu.getQueueFamilyProperties();
    uint32_t family = 0;
    while (!(families.at(family).queueFlags & vk::QueueFlagBits::eCompute)) ++family;
    const float priority = 1;
    const vk::DeviceQueueCreateInfo queues{{}, family, 1, &priority};
    vk::PhysicalDeviceSynchronization2Features sync{true};
    vk::DeviceCreateInfo info{{}, queues};
    info.pNext = &sync;
    vk::raii::Device device(gpu, info);
    vk::raii::Queue queue(device, family, 0);
    vk::raii::PipelineLayout layout(device, vk::PipelineLayoutCreateInfo{});
    vk::raii::CommandPool pool(device, vk::CommandPoolCreateInfo{{}, family});
    auto buffers = device.allocateCommandBuffers({*pool, vk::CommandBufferLevel::ePrimary, 1});
    auto& cmd = buffers.front();
    std::unique_ptr<SlangSession, decltype(&spDestroySession)> session(spCreateSession(), spDestroySession);
    if (!session) throw std::runtime_error("Slang session failed");
    std::string previous;
    uint64_t sequence = 0;
    vk::raii::Pipeline prior(nullptr);
    for (size_t revision = 0; revision < revisions; ++revision) {
        const int width = 1 + revision % 2;
        std::unique_ptr<SlangCompileRequest, decltype(&spDestroyCompileRequest)> request(
            spCreateCompileRequest(session.get()), spDestroyCompileRequest);
        auto unit = spAddTranslationUnit(request.get(), SLANG_SOURCE_LANGUAGE_SLANG, "reload");
        auto source = "[shader(\"compute\")] [numthreads(" + std::to_string(width) + ",1,1)] void main() {}";
        spAddTranslationUnitSourceString(request.get(), unit, "reload.slang", source.c_str());
        spSetCodeGenTarget(request.get(), SLANG_SPIRV);
        spSetTargetFlags(request.get(), 0, SLANG_TARGET_FLAG_GENERATE_WHOLE_PROGRAM |
            SLANG_TARGET_FLAG_GENERATE_SPIRV_DIRECTLY);
        spAddEntryPoint(request.get(), unit, "main", SLANG_STAGE_COMPUTE);
        if (SLANG_FAILED(spCompile(request.get()))) throw std::runtime_error(spGetDiagnosticOutput(request.get()));
        ISlangBlob* code = nullptr;
        if (SLANG_FAILED(spGetTargetCodeBlob(request.get(), 0, &code)) || !code) {
            throw std::runtime_error(spGetDiagnosticOutput(request.get()));
        }
        std::unique_ptr<ISlangBlob, decltype([](ISlangBlob* b) { b->release(); })> blob(code);
        auto bytes = static_cast<const uint32_t*>(code->getBufferPointer());
        auto size = code->getBufferSize();
        unsigned char hash[SHA256_DIGEST_LENGTH];
        SHA256(reinterpret_cast<const unsigned char*>(bytes), size, hash);
        char expected[65];
        for (size_t i = 0; i < sizeof(hash); ++i) std::snprintf(expected + i * 2, 3, "%02x", hash[i]);
        if (previous == expected) throw std::runtime_error("revision did not change");
        vk::raii::ShaderModule module(device, vk::ShaderModuleCreateInfo{{}, size, bytes});
        const vk::PipelineShaderStageCreateInfo stage{{}, vk::ShaderStageFlagBits::eCompute, *module, "main"};
        vk::raii::Pipeline pipeline(device, nullptr, vk::ComputePipelineCreateInfo{{}, stage, *layout});
        module.clear();
        auto check = [&](const std::string& wanted) {
            if (auto path = std::getenv("SLANG_RENDERDOC_SUBMITTED")) {
                std::ifstream file(std::string(path) + "." + std::to_string(getpid()), std::ios::binary);
                auto journal = std::make_unique<observation::Journal>();
                if (!file.read(reinterpret_cast<char*>(journal.get()), sizeof(*journal)) ||
                    journal->version != observation::magic || journal->incomplete || journal->latest != sequence)
                    throw std::runtime_error("unexpected submission sequence");
                if (!sequence) return;
                auto& row = journal->entries[(sequence - 1) % observation::slots];
                if (row.count != 1 || row.stamp != sequence) throw std::runtime_error("invalid shader batch");
                std::string observed;
                for (auto byte : row.hashes[0]) {
                    char pair[3];
                    std::snprintf(pair, sizeof(pair), "%02x", byte);
                    observed += pair;
                }
                if (observed != wanted) throw std::runtime_error("unexpected submitted shader: " + observed);
            }
        };
        vk::CommandBufferSubmitInfo command{*cmd};
        cmd.begin({});
        cmd.bindPipeline(vk::PipelineBindPoint::eCompute, *pipeline);
        cmd.end();
        queue.submit2(vk::SubmitInfo2{{}, {}, command}, nullptr);
        queue.waitIdle();
        check(previous);
        pool.reset({});
        cmd.begin({});
        if (sequence) cmd.bindPipeline(vk::PipelineBindPoint::eCompute, *prior);
        cmd.bindPipeline(vk::PipelineBindPoint::eCompute, *pipeline);
        cmd.dispatch(1, 1, 1);
        cmd.end();
        check(previous);
        queue.submit2(vk::SubmitInfo2{{}, {}, command}, nullptr);
        queue.waitIdle();
        ++sequence;
        check(expected);
        previous = expected;
        pool.reset({});
        cmd.begin({});
        auto start = Clock::now();
        const int count = wrap ? 100 : 50000;
        for (int i = 0; i < count; ++i) cmd.bindPipeline(vk::PipelineBindPoint::eCompute, *pipeline);
        auto elapsed = std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now() - start);
        cmd.end();
        pool.reset({});
        prior = std::move(pipeline);
        std::cout << expected << " bind(ns) " << elapsed.count() / count << '\n';
    }
} catch (const std::exception& error) {
    std::cerr << error.what() << '\n';
    return 1;
}

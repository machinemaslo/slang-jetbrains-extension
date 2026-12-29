// Launch-local Vulkan layer. Submission is a recapture hint, never proof of execution.
#include <vulkan/vk_layer.h>
#include "journal.h"
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <mutex>
#include <vector>
#include <unordered_set>
#include <type_traits>
#include <unordered_map>

namespace {
using namespace observation;
Publisher& publisher() {
    static Publisher instance;
    return instance;
}
struct Command {
    VkCommandPool pool;
    VkPipeline graphics = nullptr;
    VkPipeline compute = nullptr;
    VkPipeline last = nullptr;
    std::unordered_set<VkPipeline> work;
    void reset() {
        graphics = compute = last = nullptr;
        work.clear();
    }
};
struct Batch {
    uint64_t id = 0;
    size_t count = 0;
    std::array<Digest, capacity> hashes;
    bool operator==(const Batch& other) const {
        return count == other.count && std::equal(hashes.begin(), hashes.begin() + count, other.hashes.begin());
    }
};
#define COMMANDS(X) \
    X(CmdBindPipeline) X(CmdDraw) X(CmdDrawIndexed) X(CmdDrawIndirect) X(CmdDrawIndexedIndirect) \
    X(CmdDrawIndirectCount) X(CmdDrawIndexedIndirectCount) X(CmdDrawIndirectCountKHR) X(CmdDrawIndexedIndirectCountKHR) \
    X(CmdDispatch) X(CmdDispatchIndirect) X(CmdDispatchBase) X(CmdDispatchBaseKHR) X(CmdBindShadersEXT)
struct Instance {
    VkInstance handle;
    PFN_vkGetInstanceProcAddr get;
};
struct Device {
    VkDevice handle;
    PFN_vkGetDeviceProcAddr get;
#define MEMBER(name) PFN_vk##name name;
    COMMANDS(MEMBER)
#undef MEMBER
    PFN_vkQueueSubmit submit;
    PFN_vkQueueSubmit2 submit2;
    PFN_vkQueueSubmit2KHR submit2KHR;
    std::mutex lock;
    std::atomic<bool> enabled{false};
    std::unordered_map<VkShaderModule, Digest> modules;
    std::unordered_map<VkPipeline, std::vector<Digest>> pipelines;
    std::unordered_map<VkCommandBuffer, Command> commands;
    std::unordered_map<VkQueue, Batch> previous;

    template<class F> void observe(F&& callback) noexcept {
        if (!enabled.load(std::memory_order_relaxed)) return;
        try {
            std::lock_guard guard(lock);
            callback();
        } catch (...) {
            enabled = false;
            publisher().incomplete();
        }
    }
};
std::mutex registry;
std::unordered_map<void*, Instance> instances;
std::unordered_map<void*, std::shared_ptr<Device>> devices;
// Invalidate thread-local command pointers only when handles can be recycled.
std::atomic<uint64_t> generation{1};
std::atomic<uint64_t> queueIdentity{1};

// Vulkan dispatchable objects share their loader dispatch table with their parent.
template<class T> void* key(T object) {
    if (!object) return nullptr;
    void* table;
    std::memcpy(&table, object, sizeof(table));
    return table;
}
template<class T> std::shared_ptr<Device> lookup(T object) {
    std::lock_guard guard(registry);
    auto found = devices.find(key(object));
    if (found == devices.end()) throw VK_ERROR_DEVICE_LOST;
    return found->second;
}
template<class T> Instance parent(T object) {
    std::lock_guard guard(registry);
    auto found = instances.find(key(object));
    return found == instances.end() ? Instance{} : found->second;
}
template<class T> T* link(const void* next, VkStructureType type) {
    while (next) {
        VkBaseInStructure base;
        std::memcpy(&base, next, sizeof(base));
        if (base.sType == type) {
            auto item = static_cast<const T*>(next);
            if (item->function == VK_LAYER_LINK_INFO) return const_cast<T*>(item);
        }
        next = base.pNext;
    }
    return nullptr;
}
VKAPI_ATTR VkResult VKAPI_CALL createInstance(const VkInstanceCreateInfo* info, const VkAllocationCallbacks* alloc, VkInstance* out) {
    auto chain = link<VkLayerInstanceCreateInfo>(info->pNext, VK_STRUCTURE_TYPE_LOADER_INSTANCE_CREATE_INFO);
    if (!chain || !chain->u.pLayerInfo) return VK_ERROR_INITIALIZATION_FAILED;
    auto get = chain->u.pLayerInfo->pfnNextGetInstanceProcAddr;
    chain->u.pLayerInfo = chain->u.pLayerInfo->pNext;
    auto create = reinterpret_cast<PFN_vkCreateInstance>(get(nullptr, "vkCreateInstance"));
    auto result = create(info, alloc, out);
    if (result == VK_SUCCESS) {
        try {
            std::lock_guard guard(registry);
            instances.emplace(key(*out), Instance{*out, get});
        } catch (...) {
            reinterpret_cast<PFN_vkDestroyInstance>(get(*out, "vkDestroyInstance"))(*out, alloc);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
    }
    return result;
}
VKAPI_ATTR void VKAPI_CALL destroyInstance(VkInstance instance, const VkAllocationCallbacks* alloc) {
    if (!instance) return;
    auto next = parent(instance);
    if (!next.get) return;
    auto destroy = reinterpret_cast<PFN_vkDestroyInstance>(next.get(instance, "vkDestroyInstance"));
    {
        std::lock_guard guard(registry);
        instances.erase(key(instance));
    }
    destroy(instance, alloc);
}
VKAPI_ATTR VkResult VKAPI_CALL createDevice(VkPhysicalDevice physical, const VkDeviceCreateInfo* info,
                                             const VkAllocationCallbacks* alloc, VkDevice* out) {
    auto chain = link<VkLayerDeviceCreateInfo>(info->pNext, VK_STRUCTURE_TYPE_LOADER_DEVICE_CREATE_INFO);
    if (!chain || !chain->u.pLayerInfo) return VK_ERROR_INITIALIZATION_FAILED;
    auto next = chain->u.pLayerInfo;
    auto instance = parent(physical).handle;
    if (!instance) return VK_ERROR_INITIALIZATION_FAILED;
    auto create = reinterpret_cast<PFN_vkCreateDevice>(next->pfnNextGetInstanceProcAddr(instance, "vkCreateDevice"));
    auto get = next->pfnNextGetDeviceProcAddr;
    chain->u.pLayerInfo = next->pNext;
    auto result = create(physical, info, alloc, out);
    if (result == VK_SUCCESS) try {
        auto device = std::make_shared<Device>();
        device->handle = *out;
        device->get = get;
#define LOAD(name) device->name = reinterpret_cast<PFN_vk##name>(get(*out, "vk" #name));
        COMMANDS(LOAD)
#undef LOAD
        device->submit = reinterpret_cast<PFN_vkQueueSubmit>(get(*out, "vkQueueSubmit"));
        device->enabled = publisher().available();
        device->submit2 = reinterpret_cast<PFN_vkQueueSubmit2>(get(*out, "vkQueueSubmit2"));
        device->submit2KHR = reinterpret_cast<PFN_vkQueueSubmit2KHR>(get(*out, "vkQueueSubmit2KHR"));
        std::lock_guard guard(registry);
        devices[key(*out)] = device;
        ++generation;
    } catch (...) {
        reinterpret_cast<PFN_vkDestroyDevice>(get(*out, "vkDestroyDevice"))(*out, alloc);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    return result;
}
#define NEXT(name) reinterpret_cast<PFN_vk##name>(d->get(d->handle, "vk" #name))
VKAPI_ATTR void VKAPI_CALL destroyDevice(VkDevice device, const VkAllocationCallbacks* alloc) {
    if (!device) return;
    auto d = lookup(device);
    auto destroy = NEXT(DestroyDevice);
    {
        std::lock_guard guard(registry);
        devices.erase(key(device));
        ++generation;
    }
    destroy(device, alloc);
}
VKAPI_ATTR VkResult VKAPI_CALL createShaderModule(VkDevice device, const VkShaderModuleCreateInfo* info,
                                                   const VkAllocationCallbacks* alloc, VkShaderModule* out) {
    auto d = lookup(device);
    auto result = NEXT(CreateShaderModule)(device, info, alloc, out);
    if (result == VK_SUCCESS && info->pCode && d->enabled) {
        Digest hash;
        if (publisher().digest(info->pCode, info->codeSize, hash)) {
            d->observe([&] { d->modules[*out] = hash; });
        } else publisher().incomplete();
    }
    return result;
}
VKAPI_ATTR void VKAPI_CALL destroyShaderModule(VkDevice device, VkShaderModule module, const VkAllocationCallbacks* alloc) {
    auto d = lookup(device);
    d->observe([&] { d->modules.erase(module); });
    NEXT(DestroyShaderModule)(device, module, alloc);
}
void record(Device& d, VkPipeline pipeline, uint32_t count, const VkPipelineShaderStageCreateInfo* stages) {
    if (!pipeline) return;
    auto& hashes = d.pipelines[pipeline];
    hashes.clear();
    for (uint32_t i = 0; i < count; ++i) {
        auto module = d.modules.find(stages[i].module);
        if (module == d.modules.end()) {
            hashes.clear();
            publisher().incomplete();
            return;
        }
        hashes.push_back(module->second);
    }
}
VKAPI_ATTR VkResult VKAPI_CALL createGraphicsPipelines(VkDevice device, VkPipelineCache cache, uint32_t count,
    const VkGraphicsPipelineCreateInfo* info, const VkAllocationCallbacks* alloc, VkPipeline* out) {
    auto d = lookup(device);
    auto result = NEXT(CreateGraphicsPipelines)(device, cache, count, info, alloc, out);
    d->observe([&] {
        for (uint32_t i = 0; i < count; ++i) {
            const auto& item = info[i];
            if (item.flags & VK_PIPELINE_CREATE_LIBRARY_BIT_KHR || !item.stageCount) {
                publisher().incomplete();
                continue;
            }
            record(*d, out[i], item.stageCount, item.pStages);
        }
    });
    return result;
}
VKAPI_ATTR VkResult VKAPI_CALL createComputePipelines(VkDevice device, VkPipelineCache cache, uint32_t count,
    const VkComputePipelineCreateInfo* info, const VkAllocationCallbacks* alloc, VkPipeline* out) {
    auto d = lookup(device);
    auto result = NEXT(CreateComputePipelines)(device, cache, count, info, alloc, out);
    d->observe([&] {
        for (uint32_t i = 0; i < count; ++i) record(*d, out[i], 1, &info[i].stage);
    });
    return result;
}
VKAPI_ATTR void VKAPI_CALL destroyPipeline(VkDevice device, VkPipeline pipeline, const VkAllocationCallbacks* alloc) {
    auto d = lookup(device);
    d->observe([&] { d->pipelines.erase(pipeline); });
    NEXT(DestroyPipeline)(device, pipeline, alloc);
}
VKAPI_ATTR VkResult VKAPI_CALL allocateCommandBuffers(VkDevice device, const VkCommandBufferAllocateInfo* info,
                                                      VkCommandBuffer* out) {
    auto d = lookup(device);
    auto result = NEXT(AllocateCommandBuffers)(device, info, out);
    if (result == VK_SUCCESS) d->observe([&] {
        for (uint32_t i = 0; i < info->commandBufferCount; ++i) d->commands[out[i]].pool = info->commandPool;
    });
    return result;
}
VKAPI_ATTR void VKAPI_CALL destroyCommandPool(VkDevice device, VkCommandPool pool, const VkAllocationCallbacks* alloc) {
    auto d = lookup(device);
    d->observe([&] {
        ++generation;
        std::erase_if(d->commands, [&](const auto& entry) { return entry.second.pool == pool; });
    });
    NEXT(DestroyCommandPool)(device, pool, alloc);
}
VKAPI_ATTR VkResult VKAPI_CALL resetCommandPool(VkDevice device, VkCommandPool pool, VkCommandPoolResetFlags flags) {
    auto d = lookup(device);
    auto result = NEXT(ResetCommandPool)(device, pool, flags);
    if (result == VK_SUCCESS) d->observe([&] {
        for (auto& [cmd, state] : d->commands) if (state.pool == pool) state.reset();
    });
    return result;
}
VKAPI_ATTR VkResult VKAPI_CALL resetCommandBuffer(VkCommandBuffer cmd, VkCommandBufferResetFlags flags) {
    auto d = lookup(cmd);
    auto result = NEXT(ResetCommandBuffer)(cmd, flags);
    if (result == VK_SUCCESS) d->observe([&] { d->commands.at(cmd).reset(); });
    return result;
}
VKAPI_ATTR VkResult VKAPI_CALL beginCommandBuffer(VkCommandBuffer cmd, const VkCommandBufferBeginInfo* info) {
    auto d = lookup(cmd);
    auto result = NEXT(BeginCommandBuffer)(cmd, info);
    if (result == VK_SUCCESS) d->observe([&] { d->commands.at(cmd).reset(); });
    return result;
}
VKAPI_ATTR void VKAPI_CALL freeCommandBuffers(VkDevice device, VkCommandPool pool, uint32_t count, const VkCommandBuffer* cmds) {
    auto d = lookup(device);
    d->observe([&] {
        ++generation;
        for (uint32_t i = 0; i < count; ++i) d->commands.erase(cmds[i]);
    });
    NEXT(FreeCommandBuffers)(device, pool, count, cmds);
}
// Vulkan requires external synchronization of command-buffer recording. Map nodes
// stay address-stable across rehashes; free/pool/device destruction invalidates the cache.
struct Recording {
    uint64_t version;
    VkCommandBuffer cmd;
    Device* device;
    Command* state;
};
Recording recording(VkCommandBuffer cmd) {
    static thread_local Recording cached{};
    auto version = generation.load(std::memory_order_acquire);
    if (cached.version == version && cached.cmd == cmd) return cached;
    auto d = lookup(cmd);
    Command* state = nullptr;
    d->observe([&] { state = &d->commands.at(cmd); });
    cached = {version, cmd, d.get(), state};
    return cached;
}
VKAPI_ATTR void VKAPI_CALL bindPipeline(VkCommandBuffer cmd, VkPipelineBindPoint point, VkPipeline pipeline) {
    auto [version, handle, device, state] = recording(cmd);
    device->CmdBindPipeline(cmd, point, pipeline);
    if (!state || !device->enabled) return;
    if (point == VK_PIPELINE_BIND_POINT_GRAPHICS) state->graphics = pipeline;
    else if (point == VK_PIPELINE_BIND_POINT_COMPUTE) state->compute = pipeline;
    else publisher().incomplete();
}
VKAPI_ATTR void VKAPI_CALL bindShaders(VkCommandBuffer cmd, uint32_t count, const VkShaderStageFlagBits* stages,
                                      const VkShaderEXT* shaders) {
    auto r = recording(cmd);
    r.device->CmdBindShadersEXT(cmd, count, stages, shaders);
    if (r.state && r.device->enabled) {
        r.state->compute = r.state->graphics = nullptr;
        publisher().incomplete();
    }
}
template<auto downstream, bool compute, class... Args>
VKAPI_ATTR void VKAPI_CALL execute(VkCommandBuffer cmd, Args... args) {
    auto r = recording(cmd);
    (r.device->*downstream)(cmd, args...);
    if (!r.state || !r.device->enabled) return;
    auto pipeline = compute ? r.state->compute : r.state->graphics;
    if (!pipeline || pipeline == r.state->last) return;
    try {
        if (r.state->work.size() >= capacity) {
            publisher().incomplete();
            return;
        }
        r.state->work.insert(pipeline);
        r.state->last = pipeline;
    } catch (...) {
        r.device->enabled = false;
        publisher().incomplete();
    }
}
VKAPI_ATTR void VKAPI_CALL executeCommands(VkCommandBuffer primary, uint32_t count, const VkCommandBuffer* secondary) {
    auto d = lookup(primary);
    NEXT(CmdExecuteCommands)(primary, count, secondary);
    d->observe([&] {
        auto& state = d->commands.at(primary);
        state.compute = state.graphics = nullptr;
        for (uint32_t i = 0; i < count; ++i) {
            for (auto pipeline : d->commands.at(secondary[i]).work) {
                if (state.work.size() >= capacity) {
                    publisher().incomplete();
                    return;
                }
                state.work.insert(pipeline);
            }
        }
    });
}
template<auto downstream, class Info>
VKAPI_ATTR VkResult VKAPI_CALL submit(VkQueue queue, uint32_t count, const Info* infos, VkFence fence) {
    auto d = lookup(queue);
    auto next = d.get()->*downstream;
    if (!next) return VK_ERROR_EXTENSION_NOT_PRESENT;
    Batch batch;
    d->observe([&] {
        auto collect = [&](VkCommandBuffer cmd) {
            for (auto pipeline : d->commands.at(cmd).work) {
                auto found = d->pipelines.find(pipeline);
                if (found == d->pipelines.end()) continue;
                for (const auto& hash : found->second) {
                    if (batch.count == capacity) {
                        publisher().incomplete();
                        return;
                    }
                    batch.hashes[batch.count++] = hash;
                }
            }
        };
        for (uint32_t i = 0; i < count; ++i) {
            if constexpr (std::is_same_v<Info, VkSubmitInfo>) {
                for (uint32_t j = 0; j < infos[i].commandBufferCount; ++j) collect(infos[i].pCommandBuffers[j]);
            } else {
                for (uint32_t j = 0; j < infos[i].commandBufferInfoCount; ++j)
                    collect(infos[i].pCommandBufferInfos[j].commandBuffer);
            }
        }
    });
    auto result = next(queue, count, infos, fence);
    if (result == VK_SUCCESS && batch.count) d->observe([&] {
        auto begin = batch.hashes.begin();
        std::sort(begin, begin + batch.count);
        batch.count = std::unique(begin, begin + batch.count) - begin;
        auto& prior = d->previous[queue];
        if (!prior.id) {
            prior.id = queueIdentity.fetch_add(1, std::memory_order_relaxed);
        }
        if (prior == batch) return;
        publisher().publish(prior.id, batch.hashes.data(), batch.count);
        prior.count = batch.count;
        std::copy_n(begin, batch.count, prior.hashes.begin());
    });
    return result;
}
// No C++ exception can escape a Vulkan entry point. Optional observation failures
// are handled inside the callback so downstream Vulkan results are preserved.
template<class Signature, Signature function> struct Boundary;
template<class R, class... Args, R (*function)(Args...)>
struct Boundary<R (*)(Args...), function> {
    static R VKAPI_CALL invoke(Args... args) noexcept {
        try {
            return function(args...);
        } catch (...) {
            if constexpr (std::is_same_v<R, VkResult>) return VK_ERROR_DEVICE_LOST;
            else if constexpr (!std::is_void_v<R>) return nullptr;
        }
    }
};
PFN_vkVoidFunction intercept(const char* name, PFN_vkVoidFunction next) {
    if (!next) return nullptr;
#define HOOK(api, ...) if (!std::strcmp(name, "vk" #api)) \
    return reinterpret_cast<PFN_vkVoidFunction>(&Boundary<PFN_vk##api, __VA_ARGS__>::invoke)
    HOOK(DestroyDevice, destroyDevice);
    HOOK(CreateShaderModule, createShaderModule);
    HOOK(DestroyShaderModule, destroyShaderModule);
    HOOK(CreateGraphicsPipelines, createGraphicsPipelines);
    HOOK(CreateComputePipelines, createComputePipelines);
    HOOK(DestroyPipeline, destroyPipeline);
    HOOK(BeginCommandBuffer, beginCommandBuffer);
    HOOK(AllocateCommandBuffers, allocateCommandBuffers);
    HOOK(ResetCommandBuffer, resetCommandBuffer);
    HOOK(ResetCommandPool, resetCommandPool);
    HOOK(DestroyCommandPool, destroyCommandPool);
    HOOK(FreeCommandBuffers, freeCommandBuffers);
    HOOK(CmdBindPipeline, bindPipeline);
    HOOK(CmdBindShadersEXT, bindShaders);
#define WORK(api, compute) HOOK(api, execute<&Device::api, compute>)
    WORK(CmdDraw, false);
    WORK(CmdDrawIndexed, false);
    WORK(CmdDrawIndirect, false);
    WORK(CmdDrawIndexedIndirect, false);
    WORK(CmdDrawIndirectCount, false);
    WORK(CmdDrawIndexedIndirectCount, false);
    WORK(CmdDrawIndirectCountKHR, false);
    WORK(CmdDrawIndexedIndirectCountKHR, false);
    WORK(CmdDispatch, true);
    WORK(CmdDispatchIndirect, true);
    WORK(CmdDispatchBase, true);
    WORK(CmdDispatchBaseKHR, true);
    HOOK(CmdExecuteCommands, executeCommands);
    HOOK(QueueSubmit, submit<&Device::submit>);
    HOOK(QueueSubmit2, submit<&Device::submit2>);
    HOOK(QueueSubmit2KHR, submit<&Device::submit2KHR>);
    return next;
}
VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL deviceProc(VkDevice device, const char* name) {
    HOOK(GetDeviceProcAddr, deviceProc);
    return intercept(name, lookup(device)->get(device, name));
}
VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL instanceProc(VkInstance instance, const char* name) {
    HOOK(GetInstanceProcAddr, instanceProc);
    HOOK(CreateInstance, createInstance);
    if (!instance) return nullptr;
    HOOK(GetDeviceProcAddr, deviceProc);
    HOOK(DestroyInstance, destroyInstance);
    HOOK(CreateDevice, createDevice);
    auto next = parent(instance);
    return next.get ? intercept(name, next.get(instance, name)) : nullptr;
}
}

extern "C" __attribute__((visibility("default"))) VkResult VKAPI_CALL
vkNegotiateLoaderLayerInterfaceVersion(VkNegotiateLayerInterface* api) {
    if (api->loaderLayerInterfaceVersion < 2) return VK_ERROR_INITIALIZATION_FAILED;
    api->loaderLayerInterfaceVersion = 2;
    api->pfnGetInstanceProcAddr = Boundary<PFN_vkGetInstanceProcAddr, instanceProc>::invoke;
    api->pfnGetDeviceProcAddr = Boundary<PFN_vkGetDeviceProcAddr, deviceProc>::invoke;
    api->pfnGetPhysicalDeviceProcAddr = nullptr;
    return VK_SUCCESS;
}

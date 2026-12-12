#include <vulkan/vulkan_raii.hpp>
#include <renderdoc_app.h>
#include <bit>
#include <dlfcn.h>
#include <fstream>
#include <iostream>

namespace {
constexpr vk::Extent2D size{256, 256};
constexpr vk::Format format = vk::Format::eR8G8B8A8Unorm;
constexpr vk::ImageSubresourceRange color{vk::ImageAspectFlagBits::eColor, 0, 1, 0, 1};
constexpr auto target = vk::ImageLayout::eColorAttachmentOptimal;
constexpr auto sampled = vk::ImageLayout::eShaderReadOnlyOptimal;

struct Texture {
    vk::raii::DeviceMemory memory{nullptr};
    vk::raii::Image image;
    vk::raii::ImageView view{nullptr};

    explicit Texture(const vk::raii::Device& device)
        : image(device, vk::ImageCreateInfo{
            {}, vk::ImageType::e2D, format, {size.width, size.height, 1}, 1, 1,
            vk::SampleCountFlagBits::e1, vk::ImageTiling::eOptimal,
            vk::ImageUsageFlagBits::eColorAttachment | vk::ImageUsageFlagBits::eSampled})
    {
        const auto requirements = image.getMemoryRequirements();
        memory = vk::raii::DeviceMemory(device, vk::MemoryAllocateInfo{
            requirements.size, static_cast<uint32_t>(std::countr_zero(requirements.memoryTypeBits))});
        image.bindMemory(*memory, 0);
        view = vk::raii::ImageView(device, vk::ImageViewCreateInfo{ {}, *image, vk::ImageViewType::e2D, format, {}, color });
    }

    void transition(const vk::raii::CommandBuffer& cmd, bool read = false) const
    {
        using Stage = vk::PipelineStageFlagBits;
        using Access = vk::AccessFlagBits;
        vk::ImageMemoryBarrier barrier{
            read ? Access::eColorAttachmentWrite : vk::AccessFlags{},
            read ? Access::eShaderRead : Access::eColorAttachmentWrite,
            read ? target : vk::ImageLayout::eUndefined, read ? sampled : target,
            VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED, *image, color};
        cmd.pipelineBarrier(read ? Stage::eColorAttachmentOutput : Stage::eTopOfPipe,
                            read ? Stage::eFragmentShader : Stage::eColorAttachmentOutput, {}, {}, {}, barrier);
    }

    vk::RenderingAttachmentInfo attachment() const
    {
        return {*view, target, {}, {}, {}, vk::AttachmentLoadOp::eDontCare, vk::AttachmentStoreOp::eStore};
    }
};

vk::raii::ShaderModule shader(const vk::raii::Device& device, const char* path)
{
    std::ifstream file(path, std::ios::binary | std::ios::ate);
    const auto bytes = file.tellg();
    if (bytes <= 0 || bytes % 4 != 0) {
        throw std::runtime_error(path);
    }
    std::vector<uint32_t> words(bytes / 4);
    file.seekg(0);
    file.read(reinterpret_cast<char*>(words.data()), bytes);
    if (!file) {
        throw std::runtime_error(path);
    }
    return vk::raii::ShaderModule(device, vk::ShaderModuleCreateInfo{{}, words});
}

vk::raii::Pipeline pipeline(const vk::raii::Device& device, vk::PipelineLayout layout,
                            const char* fragment, uint32_t count)
{
    auto vertex = shader(device, "fullscreen.vert.spv");
    auto pixel = shader(device, fragment);
    const std::array stages{
        vk::PipelineShaderStageCreateInfo{{}, vk::ShaderStageFlagBits::eVertex, *vertex, "main"},
        vk::PipelineShaderStageCreateInfo{{}, vk::ShaderStageFlagBits::eFragment, *pixel, "main"}};
    const vk::PipelineVertexInputStateCreateInfo inputs;
    const vk::PipelineInputAssemblyStateCreateInfo assembly{{}, vk::PrimitiveTopology::eTriangleList};
    const vk::Viewport viewport{0, 0, 256, 256, 0, 1};
    const vk::Rect2D rect{{0, 0}, size};
    const vk::PipelineViewportStateCreateInfo viewports{{}, viewport, rect};
    vk::PipelineRasterizationStateCreateInfo raster;
    raster.lineWidth = 1;
    const vk::PipelineMultisampleStateCreateInfo samples;
    std::vector<vk::PipelineColorBlendAttachmentState> masks(count);
    for (auto& mask : masks) {
        mask.colorWriteMask = vk::ColorComponentFlags(0xf);
    }
    vk::PipelineColorBlendStateCreateInfo blend;
    blend.setAttachments(masks);
    const std::vector formats(count, format);
    vk::PipelineRenderingCreateInfo rendering;
    rendering.setColorAttachmentFormats(formats);
    vk::GraphicsPipelineCreateInfo info{
        {}, stages, &inputs, &assembly, nullptr, &viewports, &raster, &samples, nullptr, &blend, nullptr, layout};
    info.pNext = &rendering;
    return vk::raii::Pipeline(device, nullptr, info);
}
}

int main() try {
    auto getApi = reinterpret_cast<pRENDERDOC_GetAPI>(dlsym(RTLD_DEFAULT, "RENDERDOC_GetAPI"));
    RENDERDOC_API_1_1_2* capture = nullptr;
    if (!getApi || !getApi(eRENDERDOC_API_Version_1_1_2, reinterpret_cast<void**>(&capture))) {
        throw std::runtime_error("Run with renderdoccmd capture or launch from RenderDoc.");
    }
    vk::raii::Context context;
    const vk::ApplicationInfo app{"Slang Playground", 1, nullptr, 0, VK_API_VERSION_1_3};
    vk::raii::Instance instance(context, vk::InstanceCreateInfo{{}, &app});
    const auto devices = instance.enumeratePhysicalDevices();
    const auto& gpu = devices.at(0);
    const auto families = gpu.getQueueFamilyProperties();
    uint32_t family = 0;
    while (!(families.at(family).queueFlags & vk::QueueFlagBits::eGraphics)) {
        ++family;
    }
    const float priority = 1;
    const vk::DeviceQueueCreateInfo queues{{}, family, 1, &priority};
    vk::PhysicalDeviceDynamicRenderingFeatures dynamic{true};
    vk::DeviceCreateInfo deviceInfo{{}, queues};
    deviceInfo.pNext = &dynamic;
    vk::raii::Device device(gpu, deviceInfo);
    vk::raii::Queue queue(device, family, 0);
    Texture sky(device), emission(device), finalColor(device);
    const auto type = vk::DescriptorType::eSampledImage;
    const vk::DescriptorSetLayoutBinding binding{1, type, 1, vk::ShaderStageFlagBits::eFragment};
    const vk::raii::DescriptorSetLayout empty(device, vk::DescriptorSetLayoutCreateInfo{});
    const vk::raii::DescriptorSetLayout input(device, vk::DescriptorSetLayoutCreateInfo{{}, binding});
    const std::array layouts{*empty, *empty, *input};
    const vk::raii::PipelineLayout layout(device, vk::PipelineLayoutCreateInfo{{}, layouts});
    const vk::DescriptorPoolSize poolSize{type, 1};
    vk::raii::DescriptorPool pool(device, vk::DescriptorPoolCreateInfo{
        vk::DescriptorPoolCreateFlagBits::eFreeDescriptorSet, 1, poolSize});
    const auto sets = device.allocateDescriptorSets(vk::DescriptorSetAllocateInfo{*pool, *input});
    const vk::DescriptorImageInfo image{{}, *emission.view, sampled};
    device.updateDescriptorSets(vk::WriteDescriptorSet{*sets[0], 1, 0, type, image}, {});
    auto resolve = pipeline(device, *layout, "resolve.frag.spv", 2);
    auto tonemap = pipeline(device, *layout, "tonemap.frag.spv", 1);
    vk::raii::CommandPool commands(device, vk::CommandPoolCreateInfo{{}, family});
    const auto buffers = device.allocateCommandBuffers({*commands, vk::CommandBufferLevel::ePrimary, 1});
    const auto& cmd = buffers[0];
    auto draw = [&](vk::Pipeline pass, const auto& colors) {
        vk::RenderingInfo rendering{{}, {{0, 0}, size}, 1};
        rendering.setColorAttachments(colors);
        cmd.beginRendering(rendering);
        cmd.bindPipeline(vk::PipelineBindPoint::eGraphics, pass);
        cmd.draw(3, 1, 0, 0);
        cmd.endRendering();
    };

    auto handle = RENDERDOC_DEVICEPOINTER_FROM_VKINSTANCE(static_cast<VkInstance>(*instance));
    capture->StartFrameCapture(handle, nullptr);
    cmd.begin({});
    sky.transition(cmd);
    emission.transition(cmd);
    finalColor.transition(cmd);
    draw(*resolve, std::array{sky.attachment(), emission.attachment()});
    emission.transition(cmd, true);
    cmd.bindDescriptorSets(vk::PipelineBindPoint::eGraphics, *layout, 2, *sets[0], {});
    draw(*tonemap, std::array{finalColor.attachment()});
    cmd.end();
    queue.submit(vk::SubmitInfo{{}, {}, *cmd}, nullptr);
    queue.waitIdle();
    if (!capture->EndFrameCapture(handle, nullptr)) {
        throw std::runtime_error("RenderDoc capture failed");
    }
    std::cout << "Captured resolve and tonemap on " << gpu.getProperties().deviceName.data() << '\n';
} catch (const std::exception& error) {
    std::cerr << error.what() << '\n';
    return 1;
}

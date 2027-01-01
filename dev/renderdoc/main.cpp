#include <vulkan/vulkan_raii.hpp>
#include <renderdoc_app.h>
#include <bit>
#include <dlfcn.h>
#include <fstream>
#include <iostream>
#include <limits>
#include <optional>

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

    explicit Texture(const vk::raii::Device& device, uint32_t levels = 1, vk::Format type = format,
                     vk::ImageSubresourceRange range = color)
        : image(device, vk::ImageCreateInfo{
            {}, vk::ImageType::e2D, type, {size.width * levels, size.height * levels, 1}, levels, levels,
            vk::SampleCountFlagBits::e1, vk::ImageTiling::eOptimal,
            (type == vk::Format::eD32Sfloat ? vk::ImageUsageFlagBits::eDepthStencilAttachment :
                vk::ImageUsageFlagBits::eColorAttachment) | vk::ImageUsageFlagBits::eSampled |
                vk::ImageUsageFlagBits::eTransferSrc | vk::ImageUsageFlagBits::eTransferDst})
    {
        const auto requirements = image.getMemoryRequirements();
        memory = vk::raii::DeviceMemory(device, vk::MemoryAllocateInfo{
            requirements.size, static_cast<uint32_t>(std::countr_zero(requirements.memoryTypeBits))});
        image.bindMemory(*memory, 0);
        view = vk::raii::ImageView(device, vk::ImageViewCreateInfo{ {}, *image, vk::ImageViewType::e2D, type, {}, range });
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

int main(int argc, char**) try {
    const bool extended = argc > 1;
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
    vk::PhysicalDeviceInlineUniformBlockFeatures inlineFeature{true};
    if (extended) dynamic.pNext = &inlineFeature;
    vk::DeviceCreateInfo deviceInfo{{}, queues};
    deviceInfo.pNext = &dynamic;
    vk::raii::Device device(gpu, deviceInfo);
    vk::raii::Queue queue(device, family, 0);
    Texture sky(device), emission(device), finalColor(device);
    Texture copied(device, 2);
    const vk::ImageSubresourceRange depthRange{vk::ImageAspectFlagBits::eDepth, 0, 1, 0, 1};
    std::optional<Texture> hdr, depth;
    if (extended) {
        hdr.emplace(device, 1, vk::Format::eR32G32B32A32Sfloat);
        depth.emplace(device, 1, vk::Format::eD32Sfloat, depthRange);
    }
    const vk::ImageSubresourceRange slice{vk::ImageAspectFlagBits::eColor, 1, 1, 1, 1};
    const vk::ImageViewCreateInfo alias{{}, *copied.image, vk::ImageViewType::e2D, format, {}, slice};
    vk::raii::ImageView firstView(device, alias), otherView(device, alias);
    vk::raii::DeviceMemory memory{nullptr};
    vk::raii::Buffer tiles(device, vk::BufferCreateInfo{{}, 480, vk::BufferUsageFlagBits::eStorageBuffer});
    const auto requirements = tiles.getMemoryRequirements();
    memory = vk::raii::DeviceMemory(device, vk::MemoryAllocateInfo{
        requirements.size, static_cast<uint32_t>(std::countr_zero(requirements.memoryTypeBits))});
    tiles.bindMemory(*memory, 0);
    const auto type = vk::DescriptorType::eSampledImage;
    const vk::DescriptorSetLayoutBinding binding{1, type, 1, vk::ShaderStageFlagBits::eFragment};
    const vk::raii::DescriptorSetLayout empty(device, vk::DescriptorSetLayoutCreateInfo{});
    const auto storage = vk::DescriptorType::eStorageBuffer;
    const auto inlineType = vk::DescriptorType::eInlineUniformBlock;
    // Keep inline uniforms out of graphics sets. Lavapipe can fault when a
    // compute-only inline block shares the descriptor set used for drawing.
    const auto stages = vk::ShaderStageFlagBits::eFragment | vk::ShaderStageFlagBits::eCompute;
    const vk::DescriptorSetLayoutBinding buffer{2, storage, 1, stages};
    std::vector bindings{binding, buffer};
    // Exercise an inactive descriptor in both sets without exposing the
    // inline uniform to graphics. Only slots 1 and 2 are read by blend.
    if (extended) bindings.emplace_back(3, type, 1, vk::ShaderStageFlagBits::eFragment);
    const vk::raii::DescriptorSetLayout input(device, vk::DescriptorSetLayoutCreateInfo{{}, bindings});
    const std::array layouts{*empty, *empty, *input};
    const vk::raii::PipelineLayout layout(device, vk::PipelineLayoutCreateInfo{{}, layouts});
    vk::raii::DescriptorSetLayout computeInput{nullptr};
    vk::raii::PipelineLayout computeLayout{nullptr};
    std::vector inputs{*input, *input, *input};
    std::vector poolSize{vk::DescriptorPoolSize{type, 7}, vk::DescriptorPoolSize{storage, 4}};
    if (extended) {
        constexpr auto compute = vk::ShaderStageFlagBits::eCompute;
        const std::array resources{binding, buffer, vk::DescriptorSetLayoutBinding{3, inlineType, 16, compute}};
        computeInput = vk::raii::DescriptorSetLayout(device, vk::DescriptorSetLayoutCreateInfo{{}, resources});
        const std::array sets{*empty, *empty, *computeInput};
        const vk::PushConstantRange push{compute, 0, 8};
        computeLayout = vk::raii::PipelineLayout(device, vk::PipelineLayoutCreateInfo{{}, sets, push});
        inputs.push_back(*computeInput);
        poolSize.emplace_back(inlineType, 16);
    }
    vk::DescriptorPoolInlineUniformBlockCreateInfo inlinePool{1};
    vk::DescriptorPoolCreateInfo poolInfo{vk::DescriptorPoolCreateFlagBits::eFreeDescriptorSet, 4, poolSize};
    if (extended) poolInfo.pNext = &inlinePool;
    vk::raii::DescriptorPool pool(device, poolInfo);
    const auto sets = device.allocateDescriptorSets(vk::DescriptorSetAllocateInfo{*pool, inputs});
    const std::array views{*emission.view, *firstView, *otherView};
    for (size_t i = 0; i < sets.size(); ++i) {
        const vk::DescriptorBufferInfo range{*tiles, 0, 480};
        device.updateDescriptorSets(vk::WriteDescriptorSet{*sets[i], 2, 0, storage, {}, range}, {});
        const vk::DescriptorImageInfo image{{}, i < views.size() ? views[i] : views[0], sampled};
        device.updateDescriptorSets(vk::WriteDescriptorSet{*sets[i], 1, 0, type, image}, {});
        if (i < views.size()) {
            if (extended) device.updateDescriptorSets(vk::WriteDescriptorSet{*sets[i], 3, 0, type, image}, {});
        } else {
            const std::array color{1.f, 0.f, 0.f, 1.f};
            const vk::WriteDescriptorSetInlineUniformBlock data{sizeof(color), color.data()};
            vk::WriteDescriptorSet write{*sets[i], 3, 0, 16, inlineType};
            write.pNext = &data;
            device.updateDescriptorSets(write, {});
        }
    }
    auto resolve = pipeline(device, *layout, "resolve.frag.spv", 2);
    auto tonemap = pipeline(device, *layout, "tonemap.frag.spv", 1);
    vk::raii::Pipeline fill{nullptr}, blend{nullptr}, stripped{nullptr};
    if (extended) {
        auto module = shader(device, "fill.comp.spv");
        const vk::PipelineShaderStageCreateInfo stage{{}, vk::ShaderStageFlagBits::eCompute, *module, "main"};
        fill = vk::raii::Pipeline(device, nullptr, vk::ComputePipelineCreateInfo{{}, stage, *computeLayout});
        blend = pipeline(device, *layout, "blend.frag.spv", 1);
        stripped = pipeline(device, *layout, "stripped.spv", 1);
    }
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
    if (extended) {
        using Stage = vk::PipelineStageFlagBits;
        using Access = vk::AccessFlagBits;
        using Layout = vk::ImageLayout;
        cmd.bindPipeline(vk::PipelineBindPoint::eCompute, *fill);
        cmd.bindDescriptorSets(vk::PipelineBindPoint::eCompute, *computeLayout, 2, *sets.back(), {});
        const std::array settings{0.25f, 0.5f};
        cmd.pushConstants<float>(*computeLayout, vk::ShaderStageFlagBits::eCompute, 0, settings);
        cmd.dispatch(1, 1, 1);
        auto consume = [&](size_t index, vk::Pipeline pass) {
            const vk::MemoryBarrier barrier{Access::eColorAttachmentWrite | Access::eShaderWrite,
                                            Access::eColorAttachmentWrite | Access::eColorAttachmentRead |
                                                Access::eShaderRead};
            cmd.pipelineBarrier(Stage::eAllCommands, Stage::eAllCommands, {}, barrier, {}, {});
            cmd.bindDescriptorSets(vk::PipelineBindPoint::eGraphics, *layout, 2, *sets[index], {});
            auto attachment = finalColor.attachment();
            // A changed target, an identical rewrite, then an undefined prior value.
            if (index < 2) attachment.loadOp = vk::AttachmentLoadOp::eLoad;
            draw(pass, std::array{attachment});
        };
        consume(0, *blend);
        const auto src = Layout::eTransferSrcOptimal, dst = Layout::eTransferDstOptimal;
        const std::array barriers{
            vk::ImageMemoryBarrier{Access::eShaderRead, Access::eTransferRead, sampled, src,
                VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED, *emission.image, color},
            vk::ImageMemoryBarrier{{}, Access::eTransferWrite, Layout::eUndefined, dst,
                VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED, *copied.image, slice}};
        cmd.pipelineBarrier(Stage::eFragmentShader, Stage::eTransfer, {}, {}, {}, barriers);
        const auto aspect = vk::ImageAspectFlagBits::eColor;
        const vk::ImageCopy copy{{aspect, 0, 0, 1}, {}, {aspect, 1, 1, 1}, {}, {256, 256, 1}};
        cmd.copyImage(*emission.image, src, *copied.image, dst, copy);
        const vk::ImageMemoryBarrier ready{Access::eTransferWrite, Access::eShaderRead, dst, sampled,
            VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED, *copied.image, slice};
        cmd.pipelineBarrier(Stage::eTransfer, Stage::eFragmentShader, {}, {}, {}, ready);
        consume(1, *blend);
        consume(2, *stripped);

        hdr->transition(cmd);
        constexpr auto depthLayout = Layout::eDepthStencilAttachmentOptimal;
        const vk::ImageMemoryBarrier depthReady{{}, Access::eDepthStencilAttachmentWrite,
            Layout::eUndefined, depthLayout, VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED, *depth->image, depthRange};
        cmd.pipelineBarrier(Stage::eTopOfPipe, Stage::eEarlyFragmentTests | Stage::eLateFragmentTests,
                            {}, {}, {}, depthReady);
        auto colorTarget = hdr->attachment();
        colorTarget.loadOp = vk::AttachmentLoadOp::eClear;
        colorTarget.clearValue = vk::ClearColorValue{std::array{-2.f, 4.f, 0.5f, 1.f}};
        vk::RenderingAttachmentInfo depthTarget{*depth->view, depthLayout, {}, {}, {},
            vk::AttachmentLoadOp::eClear, vk::AttachmentStoreOp::eStore, vk::ClearDepthStencilValue{0.75f, 0}};
        vk::RenderingInfo rendering{{}, {{0, 0}, size}, 1};
        rendering.setColorAttachments(colorTarget).setPDepthAttachment(&depthTarget);
        cmd.beginRendering(rendering);
        const auto invalid = vk::ClearColorValue{std::array{std::numeric_limits<float>::quiet_NaN(),
            std::numeric_limits<float>::infinity(), 8.f, 1.f}};
        const std::array clears{
            vk::ClearAttachment{vk::ImageAspectFlagBits::eColor, 0, invalid},
            vk::ClearAttachment{vk::ImageAspectFlagBits::eDepth, 0, vk::ClearDepthStencilValue{0.25f, 0}}};
        cmd.clearAttachments(clears, vk::ClearRect{{{32, 48}, {64, 32}}, 0, 1});
        cmd.endRendering();
    }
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

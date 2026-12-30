#include <windows.h>
#include <d3d11.h>
#include <d3d12.h>
#include <dxgi1_4.h>
#include <wrl/client.h>
#include <cstdio>
#include <cstring>
#include <cwchar>
#include <fstream>
#include <iterator>
#include <vector>

using Microsoft::WRL::ComPtr;
using Bytes = std::vector<char>;

// fill.comp.slang: b0, b1; one structured element at u0.
constexpr float settings[] = {2, 7, 0, 0};
constexpr float material[] = {3, 4, 5, 6};
constexpr float expected[] = {2, 3, 4, 5, 6, 7};
constexpr UINT stride = sizeof(expected);

struct Failure {
    int code;
};

void check(HRESULT hr, const char* operation) {
    if (FAILED(hr)) {
        std::fprintf(stderr, "%s: HRESULT 0x%08lX\n", operation, static_cast<unsigned long>(hr));
        throw Failure{hr == DXGI_ERROR_UNSUPPORTED || hr == DXGI_ERROR_NOT_FOUND ||
                      hr == E_NOINTERFACE ? 2 : 1};
    }
}

void verify(const void* data) {
    float actual[6];
    std::memcpy(actual, data, stride);
    std::printf("Tile:");
    for (float value : actual) std::printf(" %g", value);
    std::puts("");
    if (std::memcmp(actual, expected, stride)) throw Failure{1};
    std::puts("READBACK_OK");
}

void warp11(const Bytes& shader) {
    ComPtr<ID3D11Device> device;
    ComPtr<ID3D11DeviceContext> context;
    const D3D_FEATURE_LEVEL level = D3D_FEATURE_LEVEL_11_0;
    check(D3D11CreateDevice(nullptr, D3D_DRIVER_TYPE_WARP, nullptr, 0, &level, 1, D3D11_SDK_VERSION,
                            &device, nullptr, &context), "D3D11 WARP FL11_0");
    std::puts("WARP_READY");
    if (shader.empty()) return;

    ComPtr<ID3D11ComputeShader> compute;
    check(device->CreateComputeShader(shader.data(), shader.size(), nullptr, &compute), "DXBC shader");
    context->CSSetShader(compute.Get(), nullptr, 0);
    D3D11_BUFFER_DESC desc{};
    desc.ByteWidth = 16;
    desc.BindFlags = D3D11_BIND_CONSTANT_BUFFER;
    auto constant = [&](const float* values) {
        D3D11_SUBRESOURCE_DATA initial{values, 0, 0};
        ComPtr<ID3D11Buffer> buffer;
        check(device->CreateBuffer(&desc, &initial, &buffer), "constant buffer");
        return buffer;
    };
    auto b0 = constant(settings);
    auto b1 = constant(material);
    ID3D11Buffer* constants[] = {b0.Get(), b1.Get()};
    context->CSSetConstantBuffers(0, 2, constants);

    desc.ByteWidth = stride;
    desc.BindFlags = D3D11_BIND_UNORDERED_ACCESS;
    desc.MiscFlags = D3D11_RESOURCE_MISC_BUFFER_STRUCTURED;
    desc.StructureByteStride = stride;
    ComPtr<ID3D11Buffer> tiles;
    check(device->CreateBuffer(&desc, nullptr, &tiles), "structured buffer");
    D3D11_UNORDERED_ACCESS_VIEW_DESC view{};
    view.ViewDimension = D3D11_UAV_DIMENSION_BUFFER;
    view.Buffer.NumElements = 1;
    ComPtr<ID3D11UnorderedAccessView> uav;
    check(device->CreateUnorderedAccessView(tiles.Get(), &view, &uav), "structured UAV");
    context->CSSetUnorderedAccessViews(0, 1, uav.GetAddressOf(), nullptr);
    context->Dispatch(1, 1, 1);
    desc = {};
    desc.ByteWidth = stride;
    desc.Usage = D3D11_USAGE_STAGING;
    desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
    ComPtr<ID3D11Buffer> staging;
    check(device->CreateBuffer(&desc, nullptr, &staging), "staging buffer");
    context->CopyResource(staging.Get(), tiles.Get());
    D3D11_MAPPED_SUBRESOURCE mapped{};
    check(context->Map(staging.Get(), 0, D3D11_MAP_READ, 0, &mapped), "readback");
    verify(mapped.pData);
    context->Unmap(staging.Get(), 0);
}

void warp12(const Bytes& shader) {
    ComPtr<IDXGIFactory4> factory;
    check(CreateDXGIFactory1(IID_PPV_ARGS(&factory)), "DXGI factory");
    ComPtr<IDXGIAdapter> adapter;
    check(factory->EnumWarpAdapter(IID_PPV_ARGS(&adapter)), "WARP adapter");
    ComPtr<ID3D12Device> device;
    check(D3D12CreateDevice(adapter.Get(), D3D_FEATURE_LEVEL_11_0, IID_PPV_ARGS(&device)), "D3D12 WARP");
    D3D12_FEATURE_DATA_SHADER_MODEL model{D3D_SHADER_MODEL_6_0};
    HRESULT support = device->CheckFeatureSupport(D3D12_FEATURE_SHADER_MODEL, &model, sizeof(model));
    if (support == E_INVALIDARG || (SUCCEEDED(support) && model.HighestShaderModel < D3D_SHADER_MODEL_6_0)) {
        std::puts("WARP lacks shader model 6.0");
        throw Failure{2};
    }
    check(support, "shader model 6.0");
    std::puts("WARP_READY");
    if (shader.empty()) return;

    // Root descriptors support structured UAVs without counters.
    D3D12_ROOT_PARAMETER params[3]{};
    for (UINT slot = 0; slot < 2; ++slot) {
        params[slot].ParameterType = D3D12_ROOT_PARAMETER_TYPE_32BIT_CONSTANTS;
        params[slot].Constants = {slot, 0, 4};
    }
    params[2].ParameterType = D3D12_ROOT_PARAMETER_TYPE_UAV;
    D3D12_ROOT_SIGNATURE_DESC signature{3, params, 0, nullptr, D3D12_ROOT_SIGNATURE_FLAG_NONE};
    ComPtr<ID3DBlob> blob;
    check(D3D12SerializeRootSignature(&signature, D3D_ROOT_SIGNATURE_VERSION_1, &blob, nullptr), "root layout");
    ComPtr<ID3D12RootSignature> root;
    check(device->CreateRootSignature(0, blob->GetBufferPointer(), blob->GetBufferSize(),
                                      IID_PPV_ARGS(&root)), "root signature");
    D3D12_COMPUTE_PIPELINE_STATE_DESC pipeline{};
    pipeline.pRootSignature = root.Get();
    pipeline.CS = {shader.data(), shader.size()};
    ComPtr<ID3D12PipelineState> state;
    check(device->CreateComputePipelineState(&pipeline, IID_PPV_ARGS(&state)), "DXIL pipeline");

    auto buffer = [&](D3D12_HEAP_TYPE type, D3D12_RESOURCE_FLAGS flags, D3D12_RESOURCE_STATES initial) {
        D3D12_HEAP_PROPERTIES heap{};
        heap.Type = type;
        heap.CreationNodeMask = heap.VisibleNodeMask = 1;
        D3D12_RESOURCE_DESC desc{};
        desc.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
        desc.Width = stride;
        desc.Height = 1;
        desc.DepthOrArraySize = 1;
        desc.MipLevels = 1;
        desc.SampleDesc.Count = 1;
        desc.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
        desc.Flags = flags;
        ComPtr<ID3D12Resource> resource;
        check(device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE, &desc, initial, nullptr,
                                               IID_PPV_ARGS(&resource)), "buffer");
        return resource;
    };
    auto tiles = buffer(D3D12_HEAP_TYPE_DEFAULT, D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS,
                        D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
    auto staging = buffer(D3D12_HEAP_TYPE_READBACK, D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COPY_DEST);
    D3D12_COMMAND_QUEUE_DESC queueDesc{};
    queueDesc.Type = D3D12_COMMAND_LIST_TYPE_DIRECT;
    ComPtr<ID3D12CommandQueue> queue;
    check(device->CreateCommandQueue(&queueDesc, IID_PPV_ARGS(&queue)), "queue");
    ComPtr<ID3D12CommandAllocator> allocator;
    check(device->CreateCommandAllocator(queueDesc.Type, IID_PPV_ARGS(&allocator)), "allocator");
    ComPtr<ID3D12GraphicsCommandList> list;
    check(device->CreateCommandList(0, queueDesc.Type, allocator.Get(), state.Get(), IID_PPV_ARGS(&list)), "list");
    list->SetComputeRootSignature(root.Get());
    list->SetComputeRoot32BitConstants(0, 4, settings, 0);
    list->SetComputeRoot32BitConstants(1, 4, material, 0);
    list->SetComputeRootUnorderedAccessView(2, tiles->GetGPUVirtualAddress());
    list->Dispatch(1, 1, 1);
    D3D12_RESOURCE_BARRIER barrier{};
    barrier.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    barrier.Transition = {tiles.Get(), 0, D3D12_RESOURCE_STATE_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COPY_SOURCE};
    list->ResourceBarrier(1, &barrier);
    list->CopyResource(staging.Get(), tiles.Get());
    check(list->Close(), "close");
    ID3D12CommandList* lists[] = {list.Get()};
    queue->ExecuteCommandLists(1, lists);
    ComPtr<ID3D12Fence> fence;
    check(device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&fence)), "fence");
    check(queue->Signal(fence.Get(), 1), "signal");
    // A null event blocks the caller; the harness bounds the helper's lifetime.
    check(fence->SetEventOnCompletion(1, nullptr), "wait");
    check(device->GetDeviceRemovedReason(), "device");
    void* mapped = nullptr;
    check(staging->Map(0, nullptr, &mapped), "readback");
    verify(mapped);
    D3D12_RANGE written{0, 0};
    staging->Unmap(0, &written);
}

int wmain(int argc, wchar_t** argv) {
    std::setvbuf(stdout, nullptr, _IONBF, 0);
    if (argc != 2 && argc != 3) return 1;
    Bytes shader;
    if (argc == 3) {
        std::ifstream stream(argv[2], std::ios::binary);
        shader.assign(std::istreambuf_iterator<char>(stream), std::istreambuf_iterator<char>());
        if (shader.empty() || stream.bad()) return 1;
    }
    try {
        if (!wcscmp(argv[1], L"d3d11")) warp11(shader);
        else if (!wcscmp(argv[1], L"d3d12")) warp12(shader);
        else return 1;
    } catch (Failure failure) {
        return failure.code;
    }
    return 0;
}

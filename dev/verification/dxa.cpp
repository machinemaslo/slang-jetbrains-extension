// Linux DXC releases ship the assembler API but omit the dxa executable.
// Exercise the plugin's two-argument invocation with the real DXC assembler.
#include <dxc/dxcapi.h>
#include <fstream>
#include <iostream>
#include <iterator>
#include <string>

int main(int argc, char** argv) {
    if (argc != 3 || std::string(argv[2]).find("-o=") != 0) return 2;
    std::ifstream input(argv[1], std::ios::binary);
    if (!input) return 2;
    std::string data(std::istreambuf_iterator<char>{input}, {});
    CComPtr<IDxcUtils> utils;
    CComPtr<IDxcAssembler> assembler;
    CComPtr<IDxcBlobEncoding> source;
    CComPtr<IDxcOperationResult> result;
    HRESULT status;
    if (FAILED(DxcCreateInstance(CLSID_DxcUtils, IID_PPV_ARGS(&utils))) ||
        FAILED(DxcCreateInstance(CLSID_DxcAssembler, IID_PPV_ARGS(&assembler))) ||
        FAILED(utils->CreateBlob(data.data(), data.size(), DXC_CP_UTF8, &source)) ||
        FAILED(assembler->AssembleToContainer(source, &result)) ||
        FAILED(result->GetStatus(&status))) return 2;
    if (FAILED(status)) {
        CComPtr<IDxcBlobEncoding> errors;
        if (SUCCEEDED(result->GetErrorBuffer(&errors)) && errors)
            std::cerr.write(static_cast<const char*>(errors->GetBufferPointer()), errors->GetBufferSize());
        std::cerr << "\nAssembly failed.\n";
        return 1;
    }
    CComPtr<IDxcBlob> binary;
    if (FAILED(result->GetResult(&binary)) || !binary) return 2;
    std::ofstream file(argv[2] + 3, std::ios::binary);
    file.write(static_cast<const char*>(binary->GetBufferPointer()), binary->GetBufferSize());
    file.close();
    return file ? 0 : 2;
}

"""Exercise the D3D12 adapter with RenderDoc's Python types, without a Windows replay device."""

import os
from pathlib import Path
import subprocess
import sys
from types import SimpleNamespace


def check_roots():
    import renderdoc as rd
    from bindings import RootPorts, constant_source, root_layout

    signature = rd.D3D12RootSignature()
    root = rd.D3D12RootParam()
    root.visibility = rd.ShaderStageMask.Compute
    root.constants = bytes(16)
    root.space = 2
    signature.parameters.append(root)
    table = rd.D3D12RootParam()
    table.visibility = rd.ShaderStageMask.Compute
    for category in (rd.DescriptorCategory.ReadOnlyResource, rd.DescriptorCategory.ReadWriteResource):
        span = rd.D3D12RootTableRange()
        span.category = category
        span.space = 2
        span.count = 0xffffffff if category == rd.DescriptorCategory.ReadWriteResource else 1
        table.tableRanges.append(span)
    signature.parameters.append(table)
    descriptor = rd.D3D12RootParam()
    descriptor.visibility = rd.ShaderStageMask.Pixel
    descriptor.descriptor.type = rd.DescriptorType.ConstantBuffer
    descriptor.space = 2
    signature.parameters.append(descriptor)
    signature.staticSamplers.append(rd.D3D12StaticSampler())
    layout = root_layout(SimpleNamespace(rootSignature=signature, descriptorHeaps=[]), lambda *args: None)
    ports = RootPorts(layout)
    assert len(ports.slots()) == 5
    assert any(slot["count"] == -1 for slot in ports.slots())
    for stage, prefix, group in [(rd.ShaderStage.Compute, "b", 0), (rd.ShaderStage.Pixel, "b", 2),
                                 (rd.ShaderStage.Compute, "t", 1), (rd.ShaderStage.Compute, "u", 1)]:
        access = {}
        ports.attach(access, stage, prefix, 2, 0)
        assert access["groupIndex"] == group
        assert access["address"] == f"{prefix}0, space2"
    assert len(ports.slots()) == 5
    pipe = SimpleNamespace(IsCaptureVK=lambda: False, IsCaptureD3D12=lambda: True)
    block = SimpleNamespace(fixedBindSetOrSpace=2, fixedBindNumber=0, compileConstants=False, bufferBacked=True)
    data = rd.Descriptor()
    data.flags = rd.DescriptorFlags.InlineData
    assert constant_source(pipe, block, data, layout, rd.ShaderStage.Compute) == "RootConstants"
    assert constant_source(pipe, block, data, layout, rd.ShaderStage.Pixel) != "RootConstants"


def check_dxil():
    from dxil import directions

    for profile in ("cs_6_0", "cs_6_6"):
        for mode in ("PLAIN", "MIXED", "ATOMIC"):
            command = [os.environ.get("DXC", "dxc"), "-T", profile, "-D" + mode,
                       str(Path(__file__).with_name("registers.hlsl"))]
            text = subprocess.check_output(command, text=True)
            expected = "WRITE" if mode == "PLAIN" else "MODIFY"
            assert directions(text).get((2, 0), "MODIFY") == expected


if __name__ == "__main__":
    helpers = Path(__file__).resolve().parents[2] / "src/main/resources/renderdoc"
    sys.path.insert(0, str(helpers))
    sys.dont_write_bytecode = True
    check_dxil()
    print("DXIL checks passed")

"""Exercise Vulkan attachment mappings and D3D12 register classes with RenderDoc's Python types."""

import os
from pathlib import Path
import subprocess
import sys
from types import SimpleNamespace


def check_color_locations(controller, action):
    """Keep the playground's two real attachments and vary the Vulkan output mapping."""
    import renderdoc as rd
    import graph_inputs
    import pipeline_state

    controller.SetFrameEvent(action.eventId, True)
    targets = controller.GetPipelineState().GetOutputTargets()
    uses = {str(target.resource): {"ColorTarget"} for target in targets}
    renderpass = SimpleNamespace(resourceId=rd.ResourceId.Null(), dynamic=True, subpass=0)
    state = SimpleNamespace(currentPass=SimpleNamespace(renderpass=renderpass))
    replay = SimpleNamespace(GetVulkanPipelineState=lambda: state, GetPipelineState=controller.GetPipelineState,
                             SetFrameEvent=controller.SetFrameEvent, GetAPIProperties=controller.GetAPIProperties)

    def reflect(pipe, stage, pipeline):
        if stage == rd.ShaderStage.Pixel:
            return "fragment", {0, 1, 2}, [], []

    for locations, slots in (([], [0, 1]), ([2, 0xffffffff], [2, -1])):
        renderpass.colorAttachmentLocations = locations
        event = dict(id=action.eventId, flags=["Drawcall"], accesses=[], shaders=[])
        graph_inputs.pipeline(replay, event, uses, reflect, SimpleNamespace(collect=lambda *args: None))
        outputs = event["accesses"]
        assert [output["slot"] for output in outputs] == slots
        assert outputs[0]["partial"] and outputs[0]["directColor"]
        assert outputs[1]["mode"] == ("OTHER" if slots[1] < 0 else "WRITE")
        rows = pipeline_state.pipeline(replay, action, {})
        labels = [row["label"] for row in rows if row["group"] == "targets"]
        assert labels[0] == f"SV_Target{slots[0]}"
        assert labels[1] == ("Attachment[1] · VK_ATTACHMENT_UNUSED" if slots[1] < 0 else "SV_Target1")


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

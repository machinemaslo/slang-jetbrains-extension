// Reflection navigation demo: select and build the playground target in CLion.
// 1. Run Find C++ Usages on this struct name to see uses of MaterialConstants.
// 2. Ctrl+Middle Click on roughness (Cmd+Middle Click on macOS) to show its C++ usages.
// 3. Run Go to Generated C++ on roughness and choose the generated value to open its field offset.
//    With the caret on that value, run Go to Slang Source to jump back to roughness.
struct PlaygroundMaterial
{
    float roughness;
    float metallic;
};

ConstantBuffer<PlaygroundMaterial> material;
RWStructuredBuffer<float> outputValues;

float getRoughness(PlaygroundMaterial value)
{
    return value.roughness;
}

float getMetallic(PlaygroundMaterial value)
{
    return value.metallic;
}

[shader("compute")]
[numthreads(1, 1, 1)]
void reflectionMain(uint3 id : SV_DispatchThreadID)
{
    outputValues[id.x] = getRoughness(material) + getMetallic(material);
}

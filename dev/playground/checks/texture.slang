Texture2D<float4> image;

[shader("fragment")]
float4 readPixel() : SV_Target
{
    // The last component selects a mip level. Change -1 to 0.
    return image.Load(int3(0, 0, -1));
}

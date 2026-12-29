#include "lighting-options.slangh"

// Change PREVIEW_QUALITY in the header to 0, 1 or 2. Inactive branches dim before saving.
// region Lighting preview
/** Shade a surface using the selected quality setting. */
public float3 shadeSurface(float3 color, float roughness)
{
#if PREVIEW_QUALITY == 0
    return color;
#elif PREVIEW_QUALITY == 1
#if PREVIEW_CLAMP
    return saturate(color * (1.0 - roughness));
#else
    return color * (1.0 - roughness);
#endif
#else
    float3 result = float3(0.0);
    for (int sampleIndex = 0; sampleIndex < 4; ++sampleIndex)
        result += color * (1.0 - roughness * 0.25 * sampleIndex);
    return result * 0.25;
#endif
}
// endregion

// Intentionally unused helper for unused-symbol highlighting.
float unusedHelper(float value)
{
    return value * 2.0;
}

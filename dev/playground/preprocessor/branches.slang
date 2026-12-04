#include "lighting-options.slangh"

// Change PREVIEW_QUALITY to 0, 1, or 2 in lighting-options.slangh.
// The inactive bodies should dim as you edit the header, even before saving it.

// region Lighting preview
namespace LightingPreview
{
    struct Surface
    {
        float3 color;
        float roughness;
    };

    /**
     * Compare three lighting variants in the editor.
     * The balanced variant is active by default.
     */
    float3 shade(Surface surface)
    {
#if PREVIEW_QUALITY == 0
        // Fast variant
        return surface.color;
#elif PREVIEW_QUALITY == 1
        // Balanced variant
#if PREVIEW_CLAMP
        return saturate(surface.color * (1.0 - surface.roughness));
#else
        return surface.color * (1.0 - surface.roughness);
#endif
#else
        // High-quality variant
        float3 result = float3(0.0);
        for (int sampleIndex = 0; sampleIndex < 4; ++sampleIndex)
        {
            result += surface.color * (1.0 - surface.roughness * 0.25 * sampleIndex);
        }
        return result * 0.25;
#endif
    }
}
// endregion

#include "fill.cpp"
#include "abi.h"
#include <cstdio>
#include <cstring>

#ifdef WRONG_STRIDE
static_assert(sizeof(Tile_0) == 48, "incorrect Tile stride");
#endif

int main(int argc, char** argv)
{
    const Tile_0 guard = {-9, {-8, -7, -6, -5}, -4};
    Tile_0 tiles[] = {guard, guard};
    FillSettings_0 settings = {2, 0.5f};
    Material_0 material = {{-1, 3, 4, 5}};
    GlobalParams_0 globals = {{tiles, 2}, &settings, &material};
    ComputeVaryingInput groups = {};
    if (argc == 1)
        groups.endGroupID = {1, 1, 1};
    else if (argc != 2 || std::strcmp(argv[1], "--empty") != 0)
        return 2;
    main_0(&groups, nullptr, &globals);

    const float expected[] = {2, -1, 3, 4, 5, 0.5f};
    static_assert(sizeof(Tile_0) == sizeof(expected));
    if (std::memcmp(&tiles[1], &guard, sizeof(guard)) != 0)
        return 3;
    if (std::memcmp(&tiles[0], expected, sizeof(expected)) != 0)
    {
        std::puts("readback mismatch");
        return 1;
    }
    const auto& tile = tiles[0];
    const auto& tint = tile.tint_0;
    std::printf("%g %g %g %g %g %g\n", tile.scale_0, tint.x, tint.y, tint.z, tint.w, tile.weight_0);
}

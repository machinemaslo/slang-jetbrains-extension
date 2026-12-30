#include <stddef.h>
#include <stdint.h>
#include <type_traits>

#ifdef __CUDA__
#include "declarations.cuh"
__device__ float callScale(ScaleParams* params) { return scale(params, 1.f); }
#else
#include "interface.hpp"
#endif

static_assert(std::is_standard_layout_v<ScaleParams>);
static_assert(sizeof(ScaleParams) == 8 && alignof(ScaleParams) == 4);
static_assert(std::is_same_v<decltype(ScaleParams::factor), float>);
static_assert(std::is_same_v<decltype(ScaleParams::count), uint32_t>);
static_assert(offsetof(ScaleParams, factor) == 0);
static_assert(offsetof(ScaleParams, count) == COUNT_OFFSET, "unexpected count offset");
static_assert(std::is_same_v<decltype(&scale), float (*)(ScaleParams*, float)>);

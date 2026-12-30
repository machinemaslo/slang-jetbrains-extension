#pragma once
#include <cstddef>

namespace app {
struct Particle {
    float age;
    float position[3];
};
}

static_assert(sizeof(app::Particle) == 16);
static_assert(offsetof(app::Particle, position) == 4);

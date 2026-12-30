// Follow either warning to particle.hpp. Try ScalarDataLayout to match the host.
// @host-layout app::Particle -> particles header=particle.hpp
struct Particle
{
    float age;
    float3 position;
};
StructuredBuffer<Particle, Std430DataLayout> particles;

[shader("fragment")]
float4 readParticle() : SV_Target
{
    Particle p = particles[0];
    return float4(p.position, p.age);
}

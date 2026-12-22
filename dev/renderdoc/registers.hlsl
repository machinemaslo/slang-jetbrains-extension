// DXIL direction regression fixture, including overlapping register numbers.
cbuffer Settings : register(b0, space2)
{
    uint index;
};

StructuredBuffer<uint> source : register(t0, space2);
RWStructuredBuffer<uint> destination : register(u0, space2);

[numthreads(1, 1, 1)]
void main()
{
#if defined(ATOMIC)
    InterlockedAdd(destination[index], source[index]);
#elif defined(MIXED)
    destination[index] += source[index];
#else
    destination[index] = source[index];
#endif
}

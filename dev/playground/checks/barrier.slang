// All eight lanes must reach the group barrier. Remove the if line to fix it.
[shader("compute")]
[numthreads(8, 1, 1)]
void synchronize(uint lane : SV_GroupIndex)
{
    if (lane == 0)
        GroupMemoryBarrierWithGroupSync();
}

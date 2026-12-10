module cuda_dispatch;

// Compile with: slangc cuda_dispatch.slang -entry dispatchMain -target cuda -o cuda_dispatch.cu
RWStructuredBuffer<uint> outputValues;

void writeSample()
{
    outputValues[0] = 7;
}

[shader("compute")]
[numthreads(1, 1, 1)]
void dispatchMain()
{
    __dispatch_kernel(writeSample, uint3(1, 1, 1), uint3(1, 1, 1));
}

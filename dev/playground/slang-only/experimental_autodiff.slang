module experimental_autodiff;

// To compile the function extension, add -experimental-feature -DPLAYGROUND_EXPERIMENTAL_AUTODIFF.
// Stock slangd does not enable experimental features; the default branch uses a regular custom derivative.
float square(float x)
{
    return x * x;
}

#if defined(PLAYGROUND_EXPERIMENTAL_AUTODIFF)
// __apply saves the context that the custom backward pass needs.
struct SquareContext
{
    float slope;

    void operator()(out float inputGradient, float outputGradient)
    {
        inputGradient = outputGradient * slope;
    }
}

__func_extension __apply(square)(float x) -> Tuple<float, SquareContext>
{
    return makeTuple(x * x, SquareContext(2.0 * x));
}
#else
[BackwardDerivativeOf(square)]
void squareBackward(inout DifferentialPair<float> x, float outputGradient)
{
    x = diffPair(x.p, outputGradient * (2.0 * x.p));
}
#endif

StructuredBuffer<float> inputs;
RWStructuredBuffer<float2> valuesAndGradients;

[shader("compute")]
[numthreads(1, 1, 1)]
void experimentalAutodiffMain(uint3 id : SV_DispatchThreadID)
{
    let x = inputs[id.x];
    var pair = diffPair(x);
    bwd_diff(square)(pair, 1.0);
    valuesAndGradients[id.x] = float2(square(x), pair.d);
}

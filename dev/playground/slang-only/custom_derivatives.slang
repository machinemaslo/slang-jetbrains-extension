module custom_derivatives;

// https://docs.shader-slang.org/en/latest/external/slang/docs/user-guide/07-autodiff.html#user-defined-derivative-functions
[ForwardDerivative(squareForward)]
[BackwardDerivative(squareBackward)]
float square(float x)
{
    return x * x;
}

DifferentialPair<float> squareForward(DifferentialPair<float> x)
{
    return diffPair(square(x.p), 2.0 * x.p * x.d);
}

void squareBackward(inout DifferentialPair<float> x, float outputGradient)
{
    x = diffPair(x.p, 2.0 * x.p * outputGradient);
}

float squaredLength(float2 position)
{
    return dot(position, position);
}

[ForwardDerivativeOf(squaredLength)]
DifferentialPair<float> squaredLengthForward(DifferentialPair<float2> position)
{
    return diffPair(squaredLength(position.p), 2.0 * dot(position.p, position.d));
}

[BackwardDerivativeOf(squaredLength)]
void squaredLengthBackward(inout DifferentialPair<float2> position, float outputGradient)
{
    position = diffPair(position.p, 2.0 * position.p * outputGradient);
}

// Keep the clamped curve for ordinary calls and differentiate the unclamped model.
[PrimalSubstitute(unclampedSquare)]
float clampedSquare(float x)
{
    return saturate(x * x);
}

[Differentiable]
float unclampedSquare(float x)
{
    return x * x;
}

float quantizedSquare(float x)
{
    return round(x * x * 16.0) / 16.0;
}

// The back-referencing form associates the model without editing the original function.
[PrimalSubstituteOf(quantizedSquare)]
[Differentiable]
float continuousSquare(float x)
{
    return x * x;
}

StructuredBuffer<float2> inputs;
RWStructuredBuffer<float4> derivatives;
RWStructuredBuffer<float4> substitutes;

[shader("compute")]
[numthreads(1, 1, 1)]
void customDerivativesMain(uint3 id : SV_DispatchThreadID)
{
    let position = inputs[id.x];
    let x = position.x;
    let forward = fwd_diff(square)(diffPair(x, 1.0));
    let vectorForward = fwd_diff(squaredLength)(diffPair(position, float2(1.0, 0.0)));

    var backward = diffPair(x);
    bwd_diff(square)(backward, 1.0);

    var vectorBackward = diffPair(position);
    bwd_diff(squaredLength)(vectorBackward, 1.0);

    let clampedForward = fwd_diff(clampedSquare)(diffPair(x, 1.0));
    let quantizedForward = fwd_diff(quantizedSquare)(diffPair(x, 1.0));
    derivatives[id.x] = float4(forward.d, backward.d, vectorForward.d, vectorBackward.d.x);
    substitutes[id.x] = float4(clampedSquare(x), clampedForward.d, quantizedSquare(x), quantizedForward.d);
}

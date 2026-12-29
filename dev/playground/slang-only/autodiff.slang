module autodiff;

// Follow the qualified function through a higher-order call and its derivatives.
func twice<T>(operation: functype(T) -> T, value: T) -> T
{
    return operation(operation(value));
}

namespace Curves
{
    [Differentiable]
    float square(float x)
    {
        return x * x;
    }
}

typealias SquareFunction = __func_as_type(Curves::square);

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

// Optional: compile with -experimental-feature -DPLAYGROUND_EXPERIMENTAL_AUTODIFF.
#if defined(PLAYGROUND_EXPERIMENTAL_AUTODIFF)
float cubic(float x)
{
    return x * x * x;
}

struct CubicContext
{
    float slope;

    void operator()(out float inputGradient, float outputGradient)
    {
        inputGradient = outputGradient * slope;
    }
}

__func_extension __apply(cubic)(float x) -> Tuple<float, CubicContext>
{
    return makeTuple(x * x * x, CubicContext(3.0 * x * x));
}
#endif

StructuredBuffer<float2> gInputs;
RWStructuredBuffer<float4> gDerivatives;
RWStructuredBuffer<float4> gSubstitutes;
RWStructuredBuffer<float4> gAutomatic;

[shader("compute")]
[numthreads(1, 1, 1)]
void gradientMain(uint3 id : SV_DispatchThreadID)
{
    let position = gInputs[id.x];
    let x = position.x;
    let repeated = twice(Curves::square, x);
    let slope = __fwd_diff(Curves::square)(diffPair(x, 1.0));
    let second = fwd_diff(fwd_diff(Curves::square))(diffPair(diffPair(x, 1.0), diffPair(1.0, 0.0)));
    var pair = diffPair(x);
#if defined(PLAYGROUND_EXPERIMENTAL_AUTODIFF)
    bwd_diff(cubic)(pair, 1.0);
#else
    __bwd_diff(Curves::square)(pair, 1.0);
#endif
    gAutomatic[id.x] = float4(repeated, slope.getDifferential(), pair.d, second.d.d);

    let forward = fwd_diff(square)(diffPair(x, 1.0));
    let vectorForward = fwd_diff(squaredLength)(diffPair(position, float2(1.0, 0.0)));

    var backward = diffPair(x);
    bwd_diff(square)(backward, 1.0);

    var vectorBackward = diffPair(position);
    bwd_diff(squaredLength)(vectorBackward, 1.0);

    let clampedForward = fwd_diff(clampedSquare)(diffPair(x, 1.0));
    let quantizedForward = fwd_diff(quantizedSquare)(diffPair(x, 1.0));
    gDerivatives[id.x] = float4(forward.d, backward.d, vectorForward.d, vectorBackward.d.x);
    gSubstitutes[id.x] = float4(clampedSquare(x), clampedForward.d, quantizedSquare(x), quantizedForward.d);
}

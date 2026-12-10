module function_arguments;

// Slang's functype syntax lets a function take another function as an argument.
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

// Inspect the qualified callable in a function argument, a derivative, and a type alias.
typealias SquareFunction = __func_as_type(Curves::square);

StructuredBuffer<float> inputs;
RWStructuredBuffer<float4> outputs;

[shader("compute")]
[numthreads(1, 1, 1)]
void functionArgumentsMain(uint3 id : SV_DispatchThreadID)
{
    let x = inputs[id.x];
    let repeated = twice(Curves::square, x);
    let forward = __fwd_diff(Curves::square)(diffPair(x, 1.0));

    var backward = diffPair(x);
    __bwd_diff(Curves::square)(backward, 1.0);

    let secondOrder = fwd_diff(fwd_diff(Curves::square))(diffPair(diffPair(x, 1.0), diffPair(1.0, 0.0)));
    outputs[id.x] = float4(repeated, forward.getDifferential(), backward.d, secondOrder.d.d);
}

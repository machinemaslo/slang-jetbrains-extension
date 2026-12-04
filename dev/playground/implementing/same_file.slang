typealias Real = float;

Real adjust(Real input);
float adjust(int input);

float adjust(float value)
{
    return value * 0.5;
}

float adjust(int value)
{
    return float(value) + 1.0;
}

interface IValue {}

struct SampleValue : IValue
{
    float value;
}

T identity<T : IValue>(T input);

U identity<U>(U value) where U : IValue
{
    return value;
}

// The preprocessor controls the namespace braces. Neither disconnected function should link.
#if 1
namespace Preview
{
#endif

float disconnected(float input);

#if 1
}
#endif

float disconnected(float value)
{
    return value;
}

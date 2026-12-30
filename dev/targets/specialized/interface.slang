__extern_cpp struct ScaleParams
{
    __extern_cpp float factor;
    __extern_cpp uint count;
};

export __extern_cpp float scale(ScaleParams params, float value)
{
    return params.count > 0 ? value * params.factor : 0.0f;
}

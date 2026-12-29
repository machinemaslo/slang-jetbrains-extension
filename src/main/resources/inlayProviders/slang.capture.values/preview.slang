struct Settings {
    float exposure/*<# = 0.25 #>*/;
};
[[vk::push_constant]] ConstantBuffer<Settings> settings;

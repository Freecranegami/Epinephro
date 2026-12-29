#version 450
// Removes stray vectors: of the 3 x 3 around here, keeps the one closest to all the others (a vector median).
layout(set = 0, binding = 0) uniform sampler2D src;
layout(push_constant) uniform PC { vec4 p; } pc;     // xy: one vector texel
layout(location = 0) in highp vec2 uv;
layout(location = 0) out vec2 o;
void main() {
    highp vec2 v[9];
    for (int i = 0; i < 9; i++) v[i] = textureLod(src, uv + (vec2(i % 3, i / 3) - 1.0) * pc.p.xy, 0.0).rg;
    highp float bd = 1e9;
    o = v[4];
    for (int i = 0; i < 9; i++) {
        highp float d = 0.0;
        for (int j = 0; j < 9; j++) d += length(v[i] - v[j]);
        if (d < bd) { bd = d; o = v[i]; }
    }
}

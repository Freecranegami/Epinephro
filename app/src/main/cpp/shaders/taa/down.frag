#version 450
// Half-size copy of a brightness picture, for the coarser levels of the Better motion search.
layout(set = 0, binding = 0) uniform sampler2D src;
layout(push_constant) uniform PC { vec4 p; } pc;     // xy: one source texel
layout(location = 0) in highp vec2 uv;
layout(location = 0) out float o;
void main() {
    highp vec2 t = pc.p.xy;
    o = 0.25 * (textureLod(src, uv + vec2(-t.x, -t.y), 0.0).r + textureLod(src, uv + vec2(t.x, -t.y), 0.0).r
              + textureLod(src, uv + vec2(-t.x,  t.y), 0.0).r + textureLod(src, uv + vec2(t.x,  t.y), 0.0).r);
}

#version 450
// A quarter-size brightness copy of the game's picture, for the motion search.
layout(set = 0, binding = 0) uniform sampler2D cur;
layout(push_constant) uniform PC { vec4 p; } pc;     // xy: one source texel
layout(location = 0) in highp vec2 uv;
layout(location = 0) out float o;
void main() {
    highp vec2 t = pc.p.xy;
    vec3 c = textureLod(cur, uv + vec2(-t.x, -t.y), 0.0).rgb + textureLod(cur, uv + vec2(t.x, -t.y), 0.0).rgb
           + textureLod(cur, uv + vec2(-t.x,  t.y), 0.0).rgb + textureLod(cur, uv + vec2(t.x,  t.y), 0.0).rgb;
    o = sqrt(max(dot(c * 0.25, vec3(0.299, 0.587, 0.114)), 0.0));
}

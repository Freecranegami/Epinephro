#version 450
// The history, sharpened, back into the game's picture. The history itself stays unsharpened.
layout(set = 0, binding = 0) uniform sampler2D hist;
layout(push_constant) uniform PC { vec4 p; } pc;     // xy: one texel, z: strength
layout(location = 0) in highp vec2 uv;
layout(location = 0) out vec4 o;
void main() {
    highp vec2 t = pc.p.xy;
    vec3 c = textureLod(hist, uv, 0.0).rgb;
    vec3 n = textureLod(hist, uv - vec2(0.0, t.y), 0.0).rgb, s = textureLod(hist, uv + vec2(0.0, t.y), 0.0).rgb;
    vec3 w = textureLod(hist, uv - vec2(t.x, 0.0), 0.0).rgb, e = textureLod(hist, uv + vec2(t.x, 0.0), 0.0).rgb;
    vec3 lo = min(c, min(min(n, s), min(w, e))), hi = max(c, max(max(n, s), max(w, e)));
    vec3 d = (c - 0.25 * (n + s + w + e)) * pc.p.z;
    d = max(d, d * 0.6);          // darkening is held back more than brightening: dark rims are what the eye picks out
    o = vec4(clamp(c + d, lo, hi), 1.0);
}

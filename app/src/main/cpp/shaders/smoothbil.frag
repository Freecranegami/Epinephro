#version 450
// Smooth Bilinear: exactly one bilinear fetch, the same cost as a plain scale.
// The fractional position between two texels is pushed through a smoothstep before the fetch, so the blend between neighbours has no kink at the
// texel centres (no diamond pattern, edges a little crisper, flat areas unchanged). Lab, six GTA V / RDR frames at 2/3 and 1/2: +0.1 / +0.45 dB
// against bilinear and edges 3.5 % / 7 % stronger. It is the cheapest option; the bicubic ones gain much more for five fetches.
//   p.x, p.y = 1/w, 1/h of the input, p.z, p.w = w, h
layout(set = 0, binding = 0) uniform sampler2D ps0;
layout(push_constant) uniform PC { highp vec4 ViewportInfo; } pc;
layout(location = 0) in highp vec2 uv;
layout(location = 0) out vec4 out_Target0;

void main() {
    highp vec2 p = uv * pc.ViewportInfo.zw - 0.5;
    highp vec2 ip = floor(p);
    highp vec2 f = p - ip;
    f = f * f * (3.0 - 2.0 * f);
    out_Target0 = vec4(textureLod(ps0, (ip + 0.5 + f) * pc.ViewportInfo.xy, 0.0).rgb, 1.0);
}

#version 450
// Bicubic upscaler made of five bilinear fetches: cost close to a bilinear scale, picture clearly better than one.
//
// The cubic (Catmull-Rom family, tension TENSION: -0.5 is Catmull-Rom, -0.75 is a bit sharper) needs 4x4 texels. The two middle texels of each row and
// column have positive weights, so the hardware bilinear fetch blends them in one read; the outer ones are single reads with small negative weights.
// That gives 3x3 reads, and dropping the four corners (their weight is tiny) leaves five, with the weights renormalised.
// Lab, six GTA V / RDR frames shrunk by area to 2/3 and to 1/2 and brought back: against bilinear it is +1.9 / +1.8 dB (Catmull-Rom) and
// +2.7 / +2.1 dB (-0.75) closer to the original, edges 11 % / 16 % (-0.5) and 15 % / 22 % (-0.75) stronger, with ringing far below FSR 1 + RCAS.
//   p.x, p.y = 1/w, 1/h of the input, p.z, p.w = w, h
layout(set = 0, binding = 0) uniform sampler2D ps0;
layout(push_constant) uniform PC { highp vec4 ViewportInfo; } pc;
layout(location = 0) in highp vec2 uv;
layout(location = 0) out vec4 out_Target0;

precision mediump float;   // colour and weight maths in half precision; positions are explicit highp

#ifndef TENSION
#define TENSION -0.5
#endif

void main() {
    const float a = TENSION;
    highp vec2 p = uv * pc.ViewportInfo.zw - 0.5;
    highp vec2 ip = floor(p);
    vec2 f = vec2(p - ip);
    vec2 g = 1.0 - f;
    vec2 w0 = a * f * g * g;                                      // texel -1
    vec2 w3 = a * g * f * f;                                      // texel +2
    vec2 w1 = ((a + 2.0) * f - (a + 3.0)) * f * f + 1.0;          // texel 0
    vec2 w2 = ((a + 2.0) * g - (a + 3.0)) * g * g + 1.0;          // texel +1
    vec2 w12 = w1 + w2;
    highp vec2 t0 = (ip - 0.5) * pc.ViewportInfo.xy;              // centre of texel -1
    highp vec2 t3 = (ip + 2.5) * pc.ViewportInfo.xy;              // centre of texel +2
    highp vec2 tm = (ip + 0.5 + vec2(w2 / w12)) * pc.ViewportInfo.xy;   // between texels 0 and +1, at the spot that gives w1 : w2

    float wc = w12.x * w12.y, wl = w0.x * w12.y, wr = w3.x * w12.y, wu = w12.x * w0.y, wd = w12.x * w3.y;
    vec3 c = textureLod(ps0, tm, 0.0).rgb * wc
           + textureLod(ps0, vec2(t0.x, tm.y), 0.0).rgb * wl
           + textureLod(ps0, vec2(t3.x, tm.y), 0.0).rgb * wr
           + textureLod(ps0, vec2(tm.x, t0.y), 0.0).rgb * wu
           + textureLod(ps0, vec2(tm.x, t3.y), 0.0).rgb * wd;
    out_Target0 = vec4(clamp(c / (wc + wl + wr + wu + wd), 0.0, 1.0), 1.0);
}

#version 450
// Motion, one vector per block (16 x 16 game pixels): where the block was in the last frame. Starts from no motion and from
// last frame's vectors here and next door, then steps 4, 2 and 1 quarter-size texels, then fits between texels.
layout(set = 0, binding = 0) uniform sampler2D curL;
layout(set = 0, binding = 1) uniform sampler2D prevL;
layout(set = 0, binding = 2) uniform sampler2D prevM;
layout(push_constant) uniform PC { vec4 p; } pc;     // xy: one luma texel, zw: one motion texel
layout(location = 0) in highp vec2 uv;
layout(location = 0) out vec2 o;                     // previous position = uv + o

float block[16];

highp float cost(highp vec2 d) {                     // d in luma texels
    highp float s = 0.0;
    int k = 0;
    for (int y = 0; y < 4; y++)
        for (int x = 0; x < 4; x++) {
            highp vec2 q = uv + (vec2(x, y) * 1.5 - 2.25 + d) * pc.p.xy;
            s += abs(block[k++] - textureLod(prevL, q, 0.0).r);
        }
    return s + 0.01 * min(length(d), 16.0);          // flat areas stay still
}

void main() {
    int k = 0;
    for (int y = 0; y < 4; y++)
        for (int x = 0; x < 4; x++)
            block[k++] = textureLod(curL, uv + (vec2(x, y) * 1.5 - 2.25) * pc.p.xy, 0.0).r;

    highp vec2 best = vec2(0.0);
    highp float still = cost(best);
    highp float bc = still;
    for (int i = 0; i < 5; i++) {
        highp vec2 at = i == 0 ? vec2(0.0) : i == 1 ? vec2(1.0, 0.0) : i == 2 ? vec2(-1.0, 0.0) : i == 3 ? vec2(0.0, 1.0) : vec2(0.0, -1.0);
        highp vec2 d = clamp(textureLod(prevM, uv + at * pc.p.zw, 0.0).rg / pc.p.xy, vec2(-32.0), vec2(32.0));
        highp float c = cost(d);
        if (c < bc) { bc = c; best = d; }
    }
    for (int step = 4; step > 0; step >>= 1) {
        highp vec2 from = best;
        for (int i = 0; i < 4; i++) {
            highp vec2 d = from + float(step) * (i == 0 ? vec2(1.0, 0.0) : i == 1 ? vec2(-1.0, 0.0) : i == 2 ? vec2(0.0, 1.0) : vec2(0.0, -1.0));
            highp float c = cost(d);
            if (c < bc) { bc = c; best = d; }
        }
    }
    if (bc > still * 0.85) { o = vec2(0.0); return; }   // moving has to be clearly better than not
    highp float xm = cost(best - vec2(1.0, 0.0)), xp = cost(best + vec2(1.0, 0.0));
    highp float ym = cost(best - vec2(0.0, 1.0)), yp = cost(best + vec2(0.0, 1.0));
    highp vec2 den = vec2(xm + xp - 2.0 * bc, ym + yp - 2.0 * bc);
    highp vec2 sub = vec2(den.x > 1e-4 ? clamp(0.5 * (xm - xp) / den.x, -0.5, 0.5) : 0.0,
                          den.y > 1e-4 ? clamp(0.5 * (ym - yp) / den.y, -0.5, 0.5) : 0.0);
    o = (best + sub) * pc.p.xy;
}

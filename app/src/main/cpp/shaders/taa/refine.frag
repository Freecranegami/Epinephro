#version 450
// The Better motion search, run from coarse to fine. Each level starts from the best of: no motion, the coarser level's
// vectors here and next door, and last frame's final vector; then searches around that. Vectors are in uv units, so every
// level reads every other level's without scaling.
layout(set = 0, binding = 0) uniform sampler2D curL;
layout(set = 0, binding = 1) uniform sampler2D prevL;
layout(set = 0, binding = 2) uniform sampler2D parentM;
layout(set = 0, binding = 3) uniform sampler2D lastM;
layout(push_constant) uniform PC { vec4 p; } pc;     // xy: one luma texel of this level, z: first step, w: 1 on the finest level
layout(location = 0) in highp vec2 uv;
layout(location = 0) out vec2 o;                     // previous position = uv + o

float block[16];

highp float cost(highp vec2 d) {                     // d in this level's luma texels
    highp float s = 0.0;
    int k = 0;
    for (int y = 0; y < 4; y++)
        for (int x = 0; x < 4; x++) {
            highp vec2 q = uv + (vec2(x, y) - 1.5 + d) * pc.p.xy;
            s += abs(block[k++] - textureLod(prevL, q, 0.0).r);
        }
    return s + 0.008 * min(length(d), 16.0);         // flat areas stay still
}

highp vec2 toTexels(vec2 v) { return clamp(v / pc.p.xy, vec2(-64.0), vec2(64.0)); }

void main() {
    int k = 0;
    for (int y = 0; y < 4; y++)
        for (int x = 0; x < 4; x++)
            block[k++] = textureLod(curL, uv + (vec2(x, y) - 1.5) * pc.p.xy, 0.0).r;

    highp vec2 best = vec2(0.0);
    highp float still = cost(best);
    highp float bc = still;
    highp vec2 pt = 1.0 / vec2(textureSize(parentM, 0));
    for (int i = 0; i < 6; i++) {
        highp vec2 at = i == 1 ? vec2(1.0, 0.0) : i == 2 ? vec2(-1.0, 0.0) : i == 3 ? vec2(0.0, 1.0) : i == 4 ? vec2(0.0, -1.0) : vec2(0.0);
        highp vec2 d = toTexels(i == 5 ? textureLod(lastM, uv, 0.0).rg : textureLod(parentM, uv + at * pt, 0.0).rg);
        highp float c = cost(d);
        if (c < bc) { bc = c; best = d; }
    }
    for (float step = pc.p.z; step >= 1.0; step *= 0.5) {
        highp vec2 from = best;
        for (int i = 0; i < 4; i++) {
            highp vec2 d = from + step * (i == 0 ? vec2(1.0, 0.0) : i == 1 ? vec2(-1.0, 0.0) : i == 2 ? vec2(0.0, 1.0) : vec2(0.0, -1.0));
            highp float c = cost(d);
            if (c < bc) { bc = c; best = d; }
        }
    }
    if (pc.p.w < 0.5) { o = best * pc.p.xy; return; }
    if (bc > still * 0.85) { o = vec2(0.0); return; }   // moving has to be clearly better than not
    highp float xm = cost(best - vec2(1.0, 0.0)), xp = cost(best + vec2(1.0, 0.0));
    highp float ym = cost(best - vec2(0.0, 1.0)), yp = cost(best + vec2(0.0, 1.0));
    highp vec2 den = vec2(xm + xp - 2.0 * bc, ym + yp - 2.0 * bc);
    highp vec2 sub = vec2(den.x > 1e-4 ? clamp(0.5 * (xm - xp) / den.x, -0.5, 0.5) : 0.0,
                          den.y > 1e-4 ? clamp(0.5 * (ym - yp) / den.y, -0.5, 0.5) : 0.0);
    o = (best + sub) * pc.p.xy;
}

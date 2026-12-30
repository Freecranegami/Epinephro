#version 450
// The temporal resolve: blend this frame into the history, following the motion; old colour that does not fit this frame's
// neighbourhood is pulled into it (that is what keeps ghosts short).
layout(set = 0, binding = 0) uniform sampler2D cur;
layout(set = 0, binding = 1) uniform sampler2D hist;
layout(set = 0, binding = 2) uniform sampler2D motion;
layout(push_constant) uniform PC { vec4 p; } pc;     // xy: one texel, zw: size
layout(location = 0) in highp vec2 uv;
layout(location = 0) out vec4 o;

vec3 toY(vec3 c)   { return vec3(dot(c, vec3(0.25, 0.5, 0.25)), dot(c, vec3(0.5, 0.0, -0.5)), dot(c, vec3(-0.25, 0.5, -0.25))); }
vec3 toRGB(vec3 y) { return vec3(y.x + y.y - y.z, y.x + y.z, y.x - y.y - y.z); }

// Catmull-Rom in five bilinear reads: following motion with plain bilinear would blur more with every frame
vec3 sharpHistory(highp vec2 at) {
    highp vec2 pos = at * pc.p.zw;
    highp vec2 c = floor(pos - 0.5) + 0.5;
    vec2 f = pos - c;
    vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
    vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
    vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
    vec2 w3 = f * f * (-0.5 + 0.5 * f);
    vec2 w12 = w1 + w2;
    highp vec2 t0 = (c - 1.0) * pc.p.xy, t3 = (c + 2.0) * pc.p.xy, t12 = (c + w2 / w12) * pc.p.xy;
    vec3 r = textureLod(hist, vec2(t12.x, t0.y), 0.0).rgb * (w12.x * w0.y)
           + textureLod(hist, vec2(t0.x, t12.y), 0.0).rgb * (w0.x * w12.y)
           + textureLod(hist, t12, 0.0).rgb * (w12.x * w12.y)
           + textureLod(hist, vec2(t3.x, t12.y), 0.0).rgb * (w3.x * w12.y)
           + textureLod(hist, vec2(t12.x, t3.y), 0.0).rgb * (w12.x * w3.y);
    float w = w12.x * w0.y + w0.x * w12.y + w12.x * w12.y + w3.x * w12.y + w12.x * w3.y;
    return max(r / w, vec3(0.0));
}

void main() {
    vec3 c = toY(textureLod(cur, uv, 0.0).rgb);
    vec3 lo = c, hi = c, m1 = c, m2 = c * c;
    for (int y = -1; y <= 1; y++)
        for (int x = -1; x <= 1; x++) {
            if (x == 0 && y == 0) continue;
            vec3 n = toY(textureLod(cur, uv + vec2(x, y) * pc.p.xy, 0.0).rgb);
            lo = min(lo, n); hi = max(hi, n); m1 += n; m2 += n * n;
        }
    highp vec2 d = textureLod(motion, uv, 0.0).rg;
    highp vec2 at = uv + d;
    vec4 still = textureLod(hist, uv, 0.0);
    bool moved = dot(abs(d * pc.p.zw), vec2(1.0)) > 0.25;
    vec3 h;
    float alpha = 0.1;
    // a block's motion is not every pixel's: a HUD over a moving scene fits its own old place much better
    if (moved && abs(toY(still.rgb).x - c.x) < 0.5 * abs(toY(textureLod(hist, at, 0.0).rgb).x - c.x)) { at = uv; d = vec2(0.0); moved = false; }
    h = toY(moved ? sharpHistory(at) : still.rgb);
    vec3 mean = m1 / 9.0;
    vec3 dev = sqrt(max(m2 / 9.0 - mean * mean, vec3(0.0))) * 1.25;
    vec3 bmin = max(lo, mean - dev), bmax = min(hi, mean + dev);
    vec3 mid = 0.5 * (bmin + bmax), half_ = 0.5 * (bmax - bmin) + vec3(0.002);
    vec3 off = h - mid;
    vec3 over = abs(off) / half_;
    float worst = max(over.x, max(over.y, over.z));
    if (worst > 1.0) h = mid + off / worst;
    alpha = mix(alpha, 0.3, clamp(length(d * pc.p.zw) / 24.0, 0.0, 1.0));
    if (still.a < 0.5 || any(lessThan(at, vec2(0.0))) || any(greaterThan(at, vec2(1.0)))) alpha = 1.0;   // nothing to remember yet
    // text and its outline: old colour that still differs strongly after the clamp is mostly left behind, or it shows as
    // a dark shade around letters. (No weighting by brightness either: that favoured the darker of the two.)
    alpha = max(alpha, 0.75 * smoothstep(0.2, 0.5, abs(h.x - c.x)));
    o = vec4(toRGB(mix(h, c, alpha)), 1.0);
}

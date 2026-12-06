#include "ReShadeUI.fxh"

/*
    Epi HDR (Epinephro): gives an ordinary 8-bit game picture the finish of a high-dynamic-range one.
      1. Highlights are stretched back above white (inverse tone mapping, after Landis 2002 and Banterle et al. 2006).
      2. A bloom from a pyramid of 13-tap down-samples with a brightness-weighted first step (no flashing single pixels) and a
         "scatter" blend on the way up (the method of the 2014 Call of Duty: Advanced Warfare post-processing talk, also used by Unity).
      3. A gentle auto exposure (log-average brightness, smoothed over time, limited to a few tenths of a stop).
      4. A soft shoulder brings everything back under white, so bright areas roll off instead of clipping.
      5. Optional light shafts: the brightest blob in the picture is taken as the light and the bright areas are smeared towards
         it (a screen-space radial blur, Mitchell 2004/2007). Needs the light on screen; fades out when there is none.
      6. Dithered output (interleaved gradient noise, Jimenez 2014) so the stretch causes no banding.
    Written for this app. The techniques are published methods, the code is original.
*/

uniform float Strength < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Strength [Epi HDR]";
	ui_tooltip = "Mix between the original picture and the finished one.";
> = 1.0;

uniform float Expansion < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Highlight expansion [Epi HDR]";
	ui_tooltip = "How far the bright areas are stretched above white before they are rolled off again. More punch in lights, sky and fire.";
> = 0.45;

uniform float BloomStrength < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 2.0;
	ui_label = "Bloom strength [Epi HDR]";
> = 0.5;

uniform float BloomThreshold < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.5;
	ui_label = "Bloom threshold [Epi HDR]";
	ui_tooltip = "Only light brighter than this glows. Lower makes more of the picture glow.";
> = 0.7;

uniform float BloomSize < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.2; ui_max = 0.95;
	ui_label = "Bloom size [Epi HDR]";
	ui_tooltip = "Low: a tight glow. High: a wide, soft haze.";
> = 0.7;

uniform float Shoulder < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.3; ui_max = 0.95;
	ui_label = "Highlight roll-off start [Epi HDR]";
	ui_tooltip = "Brightness where the soft roll-off to white begins. Lower: softer, flatter highlights. Higher: closer to the original.";
> = 0.65;

uniform float Adapt < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Auto exposure [Epi HDR]";
	ui_tooltip = "Brightens dark scenes and calms bright ones, slowly, like an eye. 0 = off.";
> = 0.35;

uniform float AdaptRange < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.1; ui_max = 2.0;
	ui_label = "Auto exposure range (stops) [Epi HDR]";
> = 0.7;

uniform float AdaptSpeed < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.2; ui_max = 4.0;
	ui_label = "Auto exposure speed [Epi HDR]";
	ui_tooltip = "Seconds the eye takes to adjust.";
> = 1.2;

uniform float ShaftStrength < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 2.0;
	ui_label = "Light shafts [Epi HDR]";
	ui_tooltip = "Rays from the brightest light in the picture, through gaps in whatever is in front of it. 0 = off.";
> = 0.0;

uniform float ShaftThreshold < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.3; ui_max = 2.0;
	ui_label = "Light shaft threshold [Epi HDR]";
	ui_tooltip = "How bright an area has to be to cast shafts. Higher: only the sun, not white walls.";
> = 0.9;

uniform float ShaftLength < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.2; ui_max = 1.0;
	ui_label = "Light shaft length [Epi HDR]";
> = 0.8;

uniform float ShaftWarmth < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Light shaft colour [Epi HDR]";
	ui_tooltip = "0 = white rays, 1 = the colour of the light itself.";
> = 0.6;

uniform float frametime < source = "frametime"; >;

#include "ReShade.fxh"

// ---- pyramid and helper textures -------------------------------------------------------------------------------------------
texture EpiH0 { Width = BUFFER_WIDTH / 2;  Height = BUFFER_HEIGHT / 2;  Format = RGBA16F; };
texture EpiH1 { Width = BUFFER_WIDTH / 4;  Height = BUFFER_HEIGHT / 4;  Format = RGBA16F; };
texture EpiH2 { Width = BUFFER_WIDTH / 8;  Height = BUFFER_HEIGHT / 8;  Format = RGBA16F; };
texture EpiH3 { Width = BUFFER_WIDTH / 16; Height = BUFFER_HEIGHT / 16; Format = RGBA16F; };
texture EpiH4 { Width = BUFFER_WIDTH / 32; Height = BUFFER_HEIGHT / 32; Format = RGBA16F; };
texture EpiH5 { Width = BUFFER_WIDTH / 64; Height = BUFFER_HEIGHT / 64; Format = RGBA16F; };
texture EpiU3 { Width = BUFFER_WIDTH / 16; Height = BUFFER_HEIGHT / 16; Format = RGBA16F; };
texture EpiU2 { Width = BUFFER_WIDTH / 8;  Height = BUFFER_HEIGHT / 8;  Format = RGBA16F; };
texture EpiU1 { Width = BUFFER_WIDTH / 4;  Height = BUFFER_HEIGHT / 4;  Format = RGBA16F; };
texture EpiU0 { Width = BUFFER_WIDTH / 2;  Height = BUFFER_HEIGHT / 2;  Format = RGBA16F; };
texture EpiU4 { Width = BUFFER_WIDTH / 32; Height = BUFFER_HEIGHT / 32; Format = RGBA16F; };
texture EpiShaft { Width = BUFFER_WIDTH / 4; Height = BUFFER_HEIGHT / 4; Format = RGBA16F; };
// kept between frames: x = log2 of the scene's average brightness (smoothed), y = 1 once it holds a value
texture EpiExpA { Width = 1; Height = 1; Format = RGBA32F; };
texture EpiExpB { Width = 1; Height = 1; Format = RGBA32F; };
// kept between frames: x, y = where the light is (0..1), z = how strong, w = 1 once it holds a value
texture EpiLitA { Width = 1; Height = 1; Format = RGBA32F; };
texture EpiLitB { Width = 1; Height = 1; Format = RGBA32F; };

sampler sH0 { Texture = EpiH0; };
sampler sH1 { Texture = EpiH1; };
sampler sH2 { Texture = EpiH2; };
sampler sH3 { Texture = EpiH3; };
sampler sH4 { Texture = EpiH4; };
sampler sH5 { Texture = EpiH5; };
sampler sU4 { Texture = EpiU4; };
sampler sU3 { Texture = EpiU3; };
sampler sU2 { Texture = EpiU2; };
sampler sU1 { Texture = EpiU1; };
sampler sU0 { Texture = EpiU0; };
sampler sShaft { Texture = EpiShaft; };
sampler sExpA { Texture = EpiExpA; MagFilter = POINT; MinFilter = POINT; };
sampler sExpB { Texture = EpiExpB; MagFilter = POINT; MinFilter = POINT; };
sampler sLitA { Texture = EpiLitA; MagFilter = POINT; MinFilter = POINT; };
sampler sLitB { Texture = EpiLitB; MagFilter = POINT; MinFilter = POINT; };

// ---- helpers ------------------------------------------------------------------------------------------------------------------
float3 ToLinear(float3 c) { return lerp(c / 12.92, pow((c + 0.055) / 1.055, 2.4), step(0.04045, c)); }
float3 ToSRGB(float3 c)   { c = saturate(c); return lerp(c * 12.92, 1.055 * pow(c, 1.0 / 2.4) - 0.055, step(0.0031308, c)); }
float Luma(float3 c) { return dot(c, float3(0.2126, 0.7152, 0.0722)); }

// the stretch of the bright end (above white), applied to the linear picture
float3 Expand(float3 lin)
{
	float l = Luma(lin);
	float m = smoothstep(0.5, 1.0, l);
	return lin * (1.0 + Expansion * m);
}

// 13 taps around uv, px = the source's texel size
float4 Down13(sampler s, float2 uv, float2 px)
{
	float4 a = tex2D(s, uv + px * float2(-2.0,  2.0));
	float4 b = tex2D(s, uv + px * float2( 0.0,  2.0));
	float4 c = tex2D(s, uv + px * float2( 2.0,  2.0));
	float4 d = tex2D(s, uv + px * float2(-2.0,  0.0));
	float4 e = tex2D(s, uv);
	float4 f = tex2D(s, uv + px * float2( 2.0,  0.0));
	float4 g = tex2D(s, uv + px * float2(-2.0, -2.0));
	float4 h = tex2D(s, uv + px * float2( 0.0, -2.0));
	float4 i = tex2D(s, uv + px * float2( 2.0, -2.0));
	float4 j = tex2D(s, uv + px * float2(-1.0,  1.0));
	float4 k = tex2D(s, uv + px * float2( 1.0,  1.0));
	float4 l = tex2D(s, uv + px * float2(-1.0, -1.0));
	float4 m = tex2D(s, uv + px * float2( 1.0, -1.0));
	return e * 0.125 + (a + c + g + i) * 0.03125 + (b + d + f + h) * 0.0625 + (j + k + l + m) * 0.125;
}

// 3x3 tent filter, px = the (smaller) source's texel size
float4 Tent(sampler s, float2 uv, float2 px)
{
	float4 r  = tex2D(s, uv + px * float2(-1.0,  1.0)) + tex2D(s, uv + px * float2( 1.0,  1.0))
	          + tex2D(s, uv + px * float2(-1.0, -1.0)) + tex2D(s, uv + px * float2( 1.0, -1.0));
	float4 e  = tex2D(s, uv + px * float2( 0.0,  1.0)) + tex2D(s, uv + px * float2( 0.0, -1.0))
	          + tex2D(s, uv + px * float2( 1.0,  0.0)) + tex2D(s, uv + px * float2(-1.0,  0.0));
	return (r + e * 2.0 + tex2D(s, uv) * 4.0) * (1.0 / 16.0);
}

float Ign(float2 p) { return frac(52.9829189 * frac(dot(p, float2(0.06711056, 0.00583715)))); }

// ---- passes -------------------------------------------------------------------------------------------------------------------
// first step: from the game's picture. rgb = the stretched, thresholded bright part (brightness-weighted so that one hot pixel
// does not flash); a = log2 of the scene's ordinary brightness for the auto exposure
float4 PS_First(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float2 px = BUFFER_PIXEL_SIZE;
	float3 t[13];
	t[0]  = tex2D(ReShade::BackBuffer, uv + px * float2(-2.0,  2.0)).rgb;
	t[1]  = tex2D(ReShade::BackBuffer, uv + px * float2( 0.0,  2.0)).rgb;
	t[2]  = tex2D(ReShade::BackBuffer, uv + px * float2( 2.0,  2.0)).rgb;
	t[3]  = tex2D(ReShade::BackBuffer, uv + px * float2(-2.0,  0.0)).rgb;
	t[4]  = tex2D(ReShade::BackBuffer, uv).rgb;
	t[5]  = tex2D(ReShade::BackBuffer, uv + px * float2( 2.0,  0.0)).rgb;
	t[6]  = tex2D(ReShade::BackBuffer, uv + px * float2(-2.0, -2.0)).rgb;
	t[7]  = tex2D(ReShade::BackBuffer, uv + px * float2( 0.0, -2.0)).rgb;
	t[8]  = tex2D(ReShade::BackBuffer, uv + px * float2( 2.0, -2.0)).rgb;
	t[9]  = tex2D(ReShade::BackBuffer, uv + px * float2(-1.0,  1.0)).rgb;
	t[10] = tex2D(ReShade::BackBuffer, uv + px * float2( 1.0,  1.0)).rgb;
	t[11] = tex2D(ReShade::BackBuffer, uv + px * float2(-1.0, -1.0)).rgb;
	t[12] = tex2D(ReShade::BackBuffer, uv + px * float2( 1.0, -1.0)).rgb;
	float3 lin[13];
	float logsum = 0.0;
	[unroll] for (int n = 0; n < 13; n++)
	{
		lin[n] = ToLinear(t[n]);
		logsum += log2(Luma(lin[n]) + 0.0005);
	}
	// five overlapping groups, each weighted by 1 / (1 + brightness)
	float3 g0 = (lin[9] + lin[10] + lin[11] + lin[12]) * 0.25;
	float3 g1 = (lin[0] + lin[1] + lin[3] + lin[4]) * 0.25;
	float3 g2 = (lin[1] + lin[2] + lin[4] + lin[5]) * 0.25;
	float3 g3 = (lin[3] + lin[4] + lin[6] + lin[7]) * 0.25;
	float3 g4 = (lin[4] + lin[5] + lin[7] + lin[8]) * 0.25;
	float3 s0 = Expand(g0), s1 = Expand(g1), s2 = Expand(g2), s3 = Expand(g3), s4 = Expand(g4);
	float w0 = 0.5 / (1.0 + Luma(s0)), w1 = 0.125 / (1.0 + Luma(s1)), w2 = 0.125 / (1.0 + Luma(s2)), w3 = 0.125 / (1.0 + Luma(s3)), w4 = 0.125 / (1.0 + Luma(s4));
	float3 avg = (s0 * w0 + s1 * w1 + s2 * w2 + s3 * w3 + s4 * w4) / (w0 + w1 + w2 + w3 + w4);
	float l = Luma(avg);
	avg *= max(l - BloomThreshold, 0.0) / max(l, 0.0001);   // only what is over the threshold
	return float4(avg, logsum / 13.0);
}

float4 PS_Down1(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return Down13(sH0, uv, 2.0 * BUFFER_PIXEL_SIZE); }
float4 PS_Down2(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return Down13(sH1, uv, 4.0 * BUFFER_PIXEL_SIZE); }
float4 PS_Down3(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return Down13(sH2, uv, 8.0 * BUFFER_PIXEL_SIZE); }
float4 PS_Down4(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return Down13(sH3, uv, 16.0 * BUFFER_PIXEL_SIZE); }
float4 PS_Down5(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return Down13(sH4, uv, 32.0 * BUFFER_PIXEL_SIZE); }

float4 PS_Up4(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return float4(lerp(tex2D(sH4, uv).rgb, Tent(sH5, uv, 64.0 * BUFFER_PIXEL_SIZE).rgb, BloomSize), 0.0); }
float4 PS_Up3(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return float4(lerp(tex2D(sH3, uv).rgb, Tent(sU4, uv, 32.0 * BUFFER_PIXEL_SIZE).rgb, BloomSize), 0.0); }
float4 PS_Up2(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return float4(lerp(tex2D(sH2, uv).rgb, Tent(sU3, uv, 16.0 * BUFFER_PIXEL_SIZE).rgb, BloomSize), 0.0); }
float4 PS_Up1(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return float4(lerp(tex2D(sH1, uv).rgb, Tent(sU2, uv, 8.0 * BUFFER_PIXEL_SIZE).rgb, BloomSize), 0.0); }
float4 PS_Up0(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return float4(lerp(tex2D(sH0, uv).rgb, Tent(sU1, uv, 4.0 * BUFFER_PIXEL_SIZE).rgb, BloomSize), 0.0); }

// the scene's average brightness (the geometric mean, from the log values in H5's alpha), smoothed over time
float4 PS_Exposure(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float sum = 0.0;
	[unroll] for (int y = 0; y < 3; y++)
	[unroll] for (int x = 0; x < 3; x++)
		sum += tex2D(sH5, float2((x + 0.5) / 3.0, (y + 0.5) / 3.0)).a;
	float cur = sum / 9.0;
	float4 prev = tex2D(sExpA, 0.5);
	float dt = clamp(frametime, 1.0, 250.0) * 0.001;
	float k = 1.0 - exp(-dt / max(AdaptSpeed, 0.05));
	float v = prev.y > 0.5 ? lerp(prev.x, cur, k) : cur;
	return float4(v, 1.0, 0.0, 0.0);
}
float4 PS_ExposureKeep(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return tex2D(sExpB, 0.5); }

// where the light is: the centre of mass of what is brighter than the shaft threshold, over a coarse grid of H4
float4 PS_Light(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float2 acc = 0.0;
	float wsum = 0.0;
	[loop] for (int y = 0; y < 12; y++)
	[loop] for (int x = 0; x < 12; x++)
	{
		float2 p = float2((x + 0.5) / 12.0, (y + 0.5) / 12.0);
		float l = Luma(tex2D(sH4, p).rgb);
		float w = max(l - ShaftThreshold * 0.5, 0.0);
		w *= w;
		acc += p * w;
		wsum += w;
	}
	float2 pos = wsum > 0.0001 ? acc / wsum : float2(0.5, 0.5);
	float str = saturate(wsum * 0.35);
	float4 prev = tex2D(sLitA, 0.5);
	float dt = clamp(frametime, 1.0, 250.0) * 0.001;
	float k = 1.0 - exp(-dt / 0.15);
	float4 cur = float4(pos, str, 1.0);
	return prev.w > 0.5 ? lerp(prev, cur, k) : cur;
}
float4 PS_LightKeep(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return tex2D(sLitB, 0.5); }

// the shafts: from every pixel, walk towards the light and add up the bright areas on the way
float4 PS_Shaft(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	if (ShaftStrength <= 0.0) return 0.0;
	float4 lit = tex2D(sLitA, 0.5);
	float2 dir = (lit.xy - uv) * ShaftLength;
	float jitter = Ign(vpos.xy);
	float3 acc = 0.0;
	float decay = 1.0;
	[loop] for (int i = 0; i < 24; i++)
	{
		float t = (i + jitter) / 24.0;
		float3 s = tex2D(sH1, uv + dir * t).rgb;
		float l = Luma(s);
		float m = smoothstep(ShaftThreshold * 0.6, ShaftThreshold * 0.6 + 0.4, l);
		acc += s * m * decay;
		decay *= 0.93;
	}
	acc *= (1.0 / 24.0);
	// stay away from the light itself, where all rays meet
	float2 d = (uv - lit.xy) * float2(BUFFER_ASPECT_RATIO, 1.0);
	float fade = smoothstep(0.02, 0.18, length(d));
	return float4(acc * fade * lit.z, 0.0);
}

float3 PS_Compose(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float3 c = tex2D(ReShade::BackBuffer, uv).rgb;
	float3 v = Expand(ToLinear(c));

	// auto exposure
	float avgLog = tex2D(sExpA, 0.5).x;
	float stops = clamp(Adapt * (log2(0.18) - avgLog), -AdaptRange, AdaptRange);
	v *= exp2(stops);

	// bloom and shafts, in linear light
	v += tex2D(sU0, uv).rgb * BloomStrength;
	if (ShaftStrength > 0.0)
	{
		float3 lc = normalize(max(tex2D(sH4, tex2D(sLitA, 0.5).xy).rgb, 0.0001));
		float3 tint = lerp(float3(1.0, 1.0, 1.0), lc * 1.7320508, ShaftWarmth);
		v += tex2D(sShaft, uv).rgb * tint * ShaftStrength;
	}

	// soft shoulder: identity up to the knee, then an exponential roll-off that reaches white at the stretched white point
	float k = Shoulder;
	float W = 1.0 + Expansion;
	float mx = max(v.r, max(v.g, v.b));
	float outW = k + (1.0 - k) * (1.0 - exp(-(W - k) / (1.0 - k)));
	float norm = (1.0 - k) / max(outW - k, 0.0001);
	float o = mx;
	if (mx > k)
		o = k + (1.0 - k) * (1.0 - exp(-(mx - k) / (1.0 - k)));
	o = mx > k ? k + (o - k) * norm : o;
	v *= min(o, 1.0) / max(mx, 0.0001);

	float3 outc = ToSRGB(v);
	outc += (Ign(vpos.xy) - 0.5) * (1.0 / 255.0);
	return lerp(c, saturate(outc), Strength);
}

technique EpiHDR
{
	pass First  { VertexShader = PostProcessVS; PixelShader = PS_First;  RenderTarget = EpiH0; }
	pass Down1  { VertexShader = PostProcessVS; PixelShader = PS_Down1;  RenderTarget = EpiH1; }
	pass Down2  { VertexShader = PostProcessVS; PixelShader = PS_Down2;  RenderTarget = EpiH2; }
	pass Down3  { VertexShader = PostProcessVS; PixelShader = PS_Down3;  RenderTarget = EpiH3; }
	pass Down4  { VertexShader = PostProcessVS; PixelShader = PS_Down4;  RenderTarget = EpiH4; }
	pass Down5  { VertexShader = PostProcessVS; PixelShader = PS_Down5;  RenderTarget = EpiH5; }
	pass Up4    { VertexShader = PostProcessVS; PixelShader = PS_Up4;    RenderTarget = EpiU4; }
	pass Up3    { VertexShader = PostProcessVS; PixelShader = PS_Up3;    RenderTarget = EpiU3; }
	pass Up2    { VertexShader = PostProcessVS; PixelShader = PS_Up2;    RenderTarget = EpiU2; }
	pass Up1    { VertexShader = PostProcessVS; PixelShader = PS_Up1;    RenderTarget = EpiU1; }
	pass Up0    { VertexShader = PostProcessVS; PixelShader = PS_Up0;    RenderTarget = EpiU0; }
	pass Exposure     { VertexShader = PostProcessVS; PixelShader = PS_Exposure;     RenderTarget = EpiExpB; }
	pass ExposureKeep { VertexShader = PostProcessVS; PixelShader = PS_ExposureKeep; RenderTarget = EpiExpA; }
	pass Light        { VertexShader = PostProcessVS; PixelShader = PS_Light;        RenderTarget = EpiLitB; }
	pass LightKeep    { VertexShader = PostProcessVS; PixelShader = PS_LightKeep;    RenderTarget = EpiLitA; }
	pass Shaft  { VertexShader = PostProcessVS; PixelShader = PS_Shaft;  RenderTarget = EpiShaft; }
	pass Compose { VertexShader = PostProcessVS; PixelShader = PS_Compose; }
}

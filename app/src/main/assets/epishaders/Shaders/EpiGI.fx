#include "ReShadeUI.fxh"

/*
    Epi GI (Epinephro): lightweight screen-space global illumination, made for Adreno's tile memory (needs "Depth capture").
    A quarter-resolution pass gathers 8 colours from a wide ring around each pixel, keeping only those on surfaces at a similar
    distance (they are what light would bounce off), so a red wall tints the floor beside it. The result is averaged over frames
    at quarter resolution (small 8-bit targets, no mip chain, no large kernels), then added to the picture with a depth-aware
    upsample. Needs the depth captured from the game; does nothing without it.
    Written for this app. The idea is that of screen-space directional occlusion and image-space radiosity
    (Ritschel et al., 2009) in its cheapest form. No third-party code.
*/

uniform float Strength < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Strength [Epi GI]";
> = 0.5;

uniform float Radius < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.03; ui_max = 0.3;
	ui_label = "Reach (screen height) [Epi GI]";
	ui_tooltip = "How far colour is gathered from. Larger spreads the bounce wider and softer.";
> = 0.12;

uniform float Depth < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.02; ui_max = 0.5;
	ui_label = "Depth match [Epi GI]";
	ui_tooltip = "How close in distance (a share of the pixel's own) a neighbour must be to bounce light onto it.";
> = 0.12;

uniform float Smoothing < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.05; ui_max = 0.6;
	ui_label = "Frame blending [Epi GI]";
	ui_tooltip = "Share of the newest frame in the average. Lower: smoother but slower to follow movement.";
> = 0.25;

uniform float FarNear < __UNIFORM_SLIDER_FLOAT1
	ui_min = 100.0; ui_max = 100000.0;
	ui_label = "Far / near ratio [Epi GI]";
> = 3000.0;

uniform int DepthMode <
	ui_type = "combo";
	ui_items = "Automatic\0Normal\0Reversed\0";
	ui_label = "Depth direction [Epi GI]";
> = 0;

uniform float4 depthinfo < source = "depthinfo"; >;
uniform int framecount < source = "framecount"; >;

#include "ReShade.fxh"

texture EpiGICur  { Width = BUFFER_WIDTH / 4; Height = BUFFER_HEIGHT / 4; Format = RGBA8; };
texture EpiGIAcc  { Width = BUFFER_WIDTH / 4; Height = BUFFER_HEIGHT / 4; Format = RGBA8; };
texture EpiGIPrev { Width = BUFFER_WIDTH / 4; Height = BUFFER_HEIGHT / 4; Format = RGBA8; };
sampler sCur  { Texture = EpiGICur; };
sampler sAcc  { Texture = EpiGIAcc; };
sampler sPrev { Texture = EpiGIPrev; };
sampler sDepth { Texture = ReShade::DepthBufferTex; MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };

float3 ToLinear(float3 c) { return lerp(c / 12.92, pow((c + 0.055) / 1.055, 2.4), step(0.04045, c)); }
float3 ToSRGB(float3 c)   { c = saturate(c); return lerp(c * 12.92, 1.055 * pow(c, 1.0 / 2.4) - 0.055, step(0.0031308, c)); }

float LinZ(float d)
{
	bool rev = (DepthMode == 2) || (DepthMode == 0 && depthinfo.x > 0.5);
	float F = FarNear;
	return rev ? F / (d * (F - 1.0) + 1.0) : F / (F - d * (F - 1.0));
}
float DepthAt(float2 uv) { return LinZ(tex2Dlod(sDepth, float4(uv, 0.0, 0.0)).r); }

float4 PS_Gather(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	if (depthinfo.z < 0.5) return float4(0.0, 0.0, 0.0, 0.0);
	float zc = DepthAt(uv);
	if (zc > FarNear * 0.98) return float4(0.0, 0.0, 0.0, 0.0);
	float2 cell = floor(vpos.xy) % 2.0;
	float rot = (cell.x + cell.y * 2.0 + (framecount % 4) * 4.0) / 16.0 * 6.2831853;
	float3 acc = 0.0; float wsum = 0.0;
	[unroll] for (int i = 0; i < 8; i++)
	{
		float a = rot + i * 2.3999632;
		float r = 0.25 + 0.75 * (i + 0.5) / 8.0;
		float2 q;
		q = uv + float2(cos(a) * r * Radius * BUFFER_HEIGHT * BUFFER_RCP_WIDTH, sin(a) * r * Radius);
		float zs = DepthAt(q);
		float rel = abs(zs - zc) / max(zc, 1.0);
		float w = 1.0 - smoothstep(Depth, Depth * 2.0, rel);
		float3 col = ToLinear(tex2Dlod(ReShade::BackBuffer, float4(q, 0.0, 0.0)).rgb);
		acc += col * w;
		wsum += w;
	}
	float3 gi = acc / 8.0;                                   // empty directions count as dark: less bounce at open edges
	return float4(saturate(gi * 0.5), 1.0);
}

float4 PS_Blend(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float4 cur = tex2D(sCur, uv);
	float4 prev = tex2D(sPrev, uv);
	float k = (prev.a < 0.5) ? 1.0 : Smoothing;
	return float4(lerp(prev.rgb, cur.rgb, k), cur.a);
}

float4 PS_Keep(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return tex2D(sAcc, uv); }

float3 PS_Compose(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float3 c = tex2D(ReShade::BackBuffer, uv).rgb;
	if (depthinfo.z < 0.5 || Strength <= 0.0) return c;
	float2 px = BUFFER_PIXEL_SIZE;
	float zc = DepthAt(uv);
	float3 sum = 0.0; float wsum = 0.0;
	[unroll] for (int k = 0; k < 4; k++)
	{
		float2 q = uv + float2((k & 1) ? 2.0 : -2.0, (k & 2) ? 2.0 : -2.0) * px * 2.0;
		float zs = DepthAt(q);
		float w = 1.0 / (0.003 + abs(zs - zc) / max(zc, 1.0));
		float4 g = tex2D(sAcc, q);
		sum += g.rgb * w;
		wsum += w;
	}
	float3 gi = sum / wsum;
	float3 lin = ToLinear(c);
	float l = dot(lin, float3(0.2126, 0.7152, 0.0722));
	lin += lin * gi * Strength * 2.0 * (1.0 - smoothstep(0.6, 1.0, l));   // light that bounces, tinted by the surface it lands on
	return ToSRGB(lin);
}

technique EpiGI
{
	pass Gather  { VertexShader = PostProcessVS; PixelShader = PS_Gather; RenderTarget = EpiGICur; }
	pass Blend   { VertexShader = PostProcessVS; PixelShader = PS_Blend; RenderTarget = EpiGIAcc; }
	pass Keep    { VertexShader = PostProcessVS; PixelShader = PS_Keep; RenderTarget = EpiGIPrev; }
	pass Compose { VertexShader = PostProcessVS; PixelShader = PS_Compose; }
}

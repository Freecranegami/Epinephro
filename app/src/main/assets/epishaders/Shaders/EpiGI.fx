#include "ReShadeUI.fxh"

/*
    Global illumination (Epinephro): a lightweight screen-space colour bounce (needs "Depth capture").
    It does not trace anything and does not need surface normals, so it cannot produce grain. The picture is boxed down to
    1/16 size together with each block's distance, then blurred widely with a depth-aware weight, so a pixel is lit by the
    average light of the surfaces around it that are at a similar distance (and by the open sky, a little). Each pixel then
      - takes on a share of the colour of that surrounding light (a floor beside a red wall turns warm), and
      - receives light from surroundings brighter than itself (a shaded corner is filled by the lit wall next to it).
    Everything is smooth by construction and averaged over frames. Cost: well under one tap per pixel.
    Written for this app from the idea of diffuse interreflection as a depth-aware local average. No third-party code.
*/

uniform float Strength < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 2.0;
	ui_label = "Colour bleeding [GI]";
	ui_tooltip = "How much surfaces take on the colour of the light around them.";
> = 1.0;

uniform float Fill < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 2.0;
	ui_label = "Bounce light [GI]";
	ui_tooltip = "How much darker places are lit by brighter surroundings.";
> = 0.6;

uniform float Radius < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.05; ui_max = 0.5;
	ui_label = "Reach (screen height) [GI]";
	ui_tooltip = "How far around a pixel light is gathered from.";
> = 0.2;

uniform float SkyLight < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Sky light [GI]";
	ui_tooltip = "How much the open sky lights nearby surfaces with its colour.";
> = 0.35;

uniform float Range < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.3; ui_max = 3.0;
	ui_label = "Depth tolerance [GI]";
	ui_tooltip = "Higher lets light come from surfaces at more different distances. Lower keeps it to the same surface and its neighbours.";
> = 1.0;

uniform float Smoothing < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.05; ui_max = 1.0;
	ui_label = "Frame blending [GI]";
	ui_tooltip = "Share of the newest frame in the average. Lower: steadier but slower to follow movement.";
> = 0.3;

uniform float FarNear < __UNIFORM_SLIDER_FLOAT1
	ui_min = 100.0; ui_max = 100000.0;
	ui_label = "Far / near ratio [GI]";
> = 3000.0;

uniform int DepthMode <
	ui_type = "combo";
	ui_items = "Automatic\0Normal\0Reversed\0";
	ui_label = "Depth direction [GI]";
> = 0;

uniform float4 depthinfo < source = "depthinfo"; >;

#include "ReShade.fxh"

#define LW (BUFFER_WIDTH / 16)
#define LH (BUFFER_HEIGHT / 16)

texture EpiGIDown { Width = BUFFER_WIDTH / 16; Height = BUFFER_HEIGHT / 16; Format = RGBA8; };
texture EpiGIH    { Width = BUFFER_WIDTH / 16; Height = BUFFER_HEIGHT / 16; Format = RGBA8; };
texture EpiGIV    { Width = BUFFER_WIDTH / 16; Height = BUFFER_HEIGHT / 16; Format = RGBA8; };
texture EpiGIAcc  { Width = BUFFER_WIDTH / 16; Height = BUFFER_HEIGHT / 16; Format = RGBA8; };
texture EpiGIPrev { Width = BUFFER_WIDTH / 16; Height = BUFFER_HEIGHT / 16; Format = RGBA8; };
sampler sDown { Texture = EpiGIDown; };
sampler sH    { Texture = EpiGIH; };
sampler sV    { Texture = EpiGIV; };
sampler sAcc  { Texture = EpiGIAcc; MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
sampler sPrev { Texture = EpiGIPrev; MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
sampler sDepth { Texture = ReShade::DepthBufferTex; MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };

float3 ToLinear(float3 c) { return lerp(c / 12.92, pow((c + 0.055) / 1.055, 2.4), step(0.04045, c)); }
float3 ToSRGB(float3 c)   { c = saturate(c); return lerp(c * 12.92, 1.055 * pow(c, 1.0 / 2.4) - 0.055, step(0.0031308, c)); }
float Lum(float3 c) { return dot(c, float3(0.2126, 0.7152, 0.0722)); }

float LinZ(float d)
{
	bool rev = (DepthMode == 2) || (DepthMode == 0 && depthinfo.x > 0.5);
	float F = FarNear;
	return rev ? F / (d * (F - 1.0) + 1.0) : F / (F - d * (F - 1.0));
}
// the stored distance: log scale between near and far, 0.004 .. 1.0 (1.0 = sky)
float DistAt(float2 uv)
{
	float z = LinZ(tex2Dlod(sDepth, float4(uv, 0.0, 0.0)).r);
	if (z > FarNear * 0.98) return 1.0;
	return 0.004 + 0.98 * saturate(log2(max(z, 1.0)) / log2(FarNear));
}
float Gate(float dc, float dn)
{
	if (dn > 0.995) return SkyLight * 0.5;                              // open sky
	float x = abs(dc - dn) / (0.05 * Range);                            // flat for small differences (a tilted road), sharp for real edges
	return exp(-x * x);
}

// the picture and its distance, boxed down to one texel per 16x16 pixels
float4 PS_Down(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float3 acc = 0.0; float d = 0.0; float sky = 0.0;
	[unroll] for (int y = 0; y < 4; y++)
		[unroll] for (int x = 0; x < 4; x++)
		{
			float2 q = uv + (float2(x, y) - 1.5) * 4.0 * BUFFER_PIXEL_SIZE;
			acc += tex2Dlod(ReShade::BackBuffer, float4(q, 0.0, 0.0)).rgb;
			float dd = DistAt(q);
			if (dd > 0.995) sky += 1.0; else d += dd;
		}
	float scene = 16.0 - sky;
	float dist = (sky > 8.0) ? 1.0 : d / max(scene, 1.0);               // mostly sky: count it as sky
	return float4(acc / 16.0, dist);
}

float4 Blur(sampler s, float2 uv, float2 dir)
{
	float4 c0 = tex2Dlod(s, float4(uv, 0.0, 0.0));
	float stride = max(Radius * LH / 6.0, 0.6);
	float3 acc = 0.0; float wsum = 0.0;
	[unroll] for (int i = -6; i <= 6; i++)
	{
		float2 q = uv + dir * (float)i * stride;
		float4 c = tex2Dlod(s, float4(q, 0.0, 0.0));
		float g = exp(-(float)(i * i) / 24.0);                         // gaussian over the 13 taps
		float w = g * Gate(c0.a, c.a);
		acc += ToLinear(c.rgb) * w; wsum += w;
	}
	return float4(ToSRGB(acc / max(wsum, 1e-4)), c0.a);
}
float4 PS_BlurH(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return Blur(sDown, uv, float2(1.0 / LW, 0.0)); }
float4 PS_BlurV(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return Blur(sH, uv, float2(0.0, 1.0 / LH)); }

float4 PS_Blend(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float4 cur = tex2D(sV, uv);
	float4 prev = tex2D(sPrev, uv);
	float k = (prev.a < 0.002 || abs(prev.a - cur.a) > 0.04) ? 1.0 : Smoothing;      // new content or a new distance: take the new value
	return float4(lerp(prev.rgb, cur.rgb, k), cur.a);
}
float4 PS_Keep(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return tex2D(sAcc, uv); }

float3 PS_Compose(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float3 c = tex2D(ReShade::BackBuffer, uv).rgb;
	if (depthinfo.z < 0.5) return c;
	float dc = DistAt(uv);
	if (dc > 0.995) return c;
	// the four nearest texels, each weighted by how close its distance is to this pixel's
	float2 pf = uv * float2(LW, LH) - 0.5;
	float2 i0 = floor(pf), fr = pf - i0;
	float3 sum = 0.0; float wsum = 0.0;
	[unroll] for (int k = 0; k < 4; k++)
	{
		float2 pi = clamp(i0 + float2(k & 1, k >> 1), 0.0, float2(LW - 1, LH - 1));
		float4 t = tex2Dlod(sAcc, float4((pi + 0.5) / float2(LW, LH), 0.0, 0.0));
		float bil = ((k & 1) ? fr.x : 1.0 - fr.x) * ((k >> 1) ? fr.y : 1.0 - fr.y);
		float xx = abs(dc - t.a) / (0.05 * Range);
		float w = bil * (0.03 + exp(-xx * xx));
		sum += ToLinear(t.rgb) * w; wsum += w;
	}
	float3 B = sum / max(wsum, 1e-4);                                   // the light around this pixel
	float3 lin = ToLinear(c);
	float l = Lum(lin);
	float lb = Lum(B);
	float3 tint = B / max(lb, 0.02);                                     // its colour, with the brightness taken out
	tint = lerp(1.0.xxx, tint, saturate(Strength * 0.6));
	float room = 1.0 - smoothstep(0.6, 1.0, l);                          // very bright surfaces are left alone
	float3 outc = lin * lerp(1.0.xxx, tint, room);                       // takes on the colour of the surrounding light
	outc += B * saturate(lb - l) * Fill * room;                          // brighter surroundings light a darker pixel
	return ToSRGB(outc);
}

technique EpiGI
{
	pass Down    { VertexShader = PostProcessVS; PixelShader = PS_Down; RenderTarget = EpiGIDown; }
	pass BlurH   { VertexShader = PostProcessVS; PixelShader = PS_BlurH; RenderTarget = EpiGIH; }
	pass BlurV   { VertexShader = PostProcessVS; PixelShader = PS_BlurV; RenderTarget = EpiGIV; }
	pass Blend   { VertexShader = PostProcessVS; PixelShader = PS_Blend; RenderTarget = EpiGIAcc; }
	pass Keep    { VertexShader = PostProcessVS; PixelShader = PS_Keep; RenderTarget = EpiGIPrev; }
	pass Compose { VertexShader = PostProcessVS; PixelShader = PS_Compose; }
}

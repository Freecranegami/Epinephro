#include "ReShadeUI.fxh"

/*
    Epi Fog (Epinephro): screen-space volumetric fog with light shafts, from the captured depth (needs "Depth capture").
    Fog thickens with distance and toward the ground, drifts slowly (animated noise), and a light source in the sky sends shafts
    through it: a half-resolution pass marches from every pixel toward the light and counts how much of the way is open sky, so
    trees, buildings and walls cast shafts in the fog. Distance is on a logarithmic scale between near and far, so the sliders
    behave alike in every game. Written for this app from classic radial-blur light scattering and exponential fog. No third-party code.
*/

uniform float3 FogColor < __UNIFORM_COLOR_FLOAT3
	ui_label = "Fog colour [Epi Fog]";
> = float3(0.70, 0.74, 0.80);

uniform float3 LightColor < __UNIFORM_COLOR_FLOAT3
	ui_label = "Light colour [Epi Fog]";
> = float3(1.0, 0.86, 0.62);

uniform float Density < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Fog amount [Epi Fog]";
> = 0.45;

uniform float Start < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 0.9;
	ui_label = "Starts at (share of the view distance) [Epi Fog]";
> = 0.15;

uniform float Ground < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Thicker near the ground [Epi Fog]";
	ui_tooltip = "Makes the fog denser toward the bottom of the screen, like mist lying on the ground.";
> = 0.4;

uniform float Drift < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Patchiness and drift [Epi Fog]";
	ui_tooltip = "How much the fog varies in thickness, and moves slowly. 0 is even fog.";
> = 0.35;

uniform float Shafts < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 2.0;
	ui_label = "Light shaft strength [Epi Fog]";
> = 0.8;

uniform int LightMode <
	ui_type = "combo";
	ui_items = "Automatic (brightest sky)\0Manual (sliders below)\0";
	ui_label = "Light position [Epi Fog]";
	ui_tooltip = "Automatic looks for the brightest open sky in the picture (the sun or a bright patch) and follows it smoothly. If there is none on screen, the shafts fade out.";
> = 0;

uniform float SunX < __UNIFORM_SLIDER_FLOAT1
	ui_min = -1.0; ui_max = 2.0;
	ui_label = "Light position, across [Epi Fog]";
	ui_tooltip = "Where the light sits on screen (0 left, 1 right). Outside 0 to 1 puts it off screen.";
> = 0.7;

uniform float SunY < __UNIFORM_SLIDER_FLOAT1
	ui_min = -1.0; ui_max = 1.5;
	ui_label = "Light position, down [Epi Fog]";
	ui_tooltip = "0 is the top of the screen, 1 the bottom. Negative puts the light above the screen.";
> = -0.15;

uniform float FarNear < __UNIFORM_SLIDER_FLOAT1
	ui_min = 100.0; ui_max = 100000.0;
	ui_label = "Far / near ratio [Epi Fog]";
> = 3000.0;

uniform int DepthMode <
	ui_type = "combo";
	ui_items = "Automatic\0Normal\0Reversed\0";
	ui_label = "Depth direction [Epi Fog]";
> = 0;

uniform float4 depthinfo < source = "depthinfo"; >;
uniform float timer < source = "timer"; >;

#include "ReShade.fxh"

texture EpiFogSunCur  { Width = 1; Height = 1; Format = RGBA16F; };
texture EpiFogSunAcc  { Width = 1; Height = 1; Format = RGBA16F; };
texture EpiFogSunPrev { Width = 1; Height = 1; Format = RGBA16F; };
sampler sSunCur  { Texture = EpiFogSunCur; };
sampler sSunAcc  { Texture = EpiFogSunAcc; };
sampler sSunPrev { Texture = EpiFogSunPrev; };
texture EpiFogShaft { Width = BUFFER_WIDTH / 2; Height = BUFFER_HEIGHT / 2; Format = R8; };
sampler sShaft { Texture = EpiFogShaft; };
sampler sDepth { Texture = ReShade::DepthBufferTex; MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };

float3 ToLinear(float3 c) { return lerp(c / 12.92, pow((c + 0.055) / 1.055, 2.4), step(0.04045, c)); }
float3 ToSRGB(float3 c)   { c = saturate(c); return lerp(c * 12.92, 1.055 * pow(c, 1.0 / 2.4) - 0.055, step(0.0031308, c)); }
float Ign(float2 p) { return frac(52.9829189 * frac(dot(p, float2(0.06711056, 0.00583715)))); }
float Hash(float2 p) { p = frac(p * float2(123.34, 456.21)); p += dot(p, p + 45.32); return frac(p.x * p.y); }
float VNoise(float2 p)
{
	float2 i = floor(p), f = frac(p);
	f = f * f * (3.0 - 2.0 * f);
	return lerp(lerp(Hash(i), Hash(i + float2(1, 0)), f.x), lerp(Hash(i + float2(0, 1)), Hash(i + float2(1, 1)), f.x), f.y);
}

float LinZ(float d)
{
	bool rev = (DepthMode == 2) || (DepthMode == 0 && depthinfo.x > 0.5);
	float F = FarNear;
	return rev ? F / (d * (F - 1.0) + 1.0) : F / (F - d * (F - 1.0));
}
float OpenSky(float2 uv)
{
	float z = LinZ(tex2Dlod(sDepth, float4(uv, 0.0, 0.0)).r);
	return smoothstep(FarNear * 0.9, FarNear * 0.99, z);
}

// finds the light: the centre of the brightest open sky, from a coarse grid of the screen (one pixel does all of it)
float4 PS_SunFind(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	if (depthinfo.z < 0.5) return float4(0.5, 0.0, 0.0, 0.0);
	float2 sum = 0.0; float ws = 0.0;
	[loop] for (int y = 0; y < 9; y++)
	{
		[loop] for (int x = 0; x < 16; x++)
		{
			float2 q = (float2(x, y) + 0.5) / float2(16.0, 9.0);
			float sky = OpenSky(q);
			if (sky > 0.0)
			{
				float3 col = ToLinear(tex2Dlod(ReShade::BackBuffer, float4(q, 0.0, 0.0)).rgb);
				float lum = dot(col, float3(0.2126, 0.7152, 0.0722));
				float w = sky * pow(saturate((lum - 0.25) / 0.75), 3.0);
				sum += q * w; ws += w;
			}
		}
	}
	if (ws < 0.02) return float4(0.5, 0.0, 0.0, 0.0);
	return float4(sum / ws, saturate(ws / 2.0), 1.0);
}
float4 PS_SunBlend(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float4 cur = tex2D(sSunCur, float2(0.5, 0.5));
	float4 prev = tex2D(sSunPrev, float2(0.5, 0.5));
	if (cur.a < 0.5 && cur.b <= 0.0) return float4(prev.xy, prev.b * 0.95, 1.0);     // no light in view: keep the last place, fade out
	float k = prev.b <= 0.001 ? 1.0 : 0.06;
	return float4(lerp(prev.xy, cur.xy, k), lerp(prev.b, cur.b, 0.1), 1.0);
}
float4 PS_SunKeep(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return tex2D(sSunAcc, float2(0.5, 0.5)); }

// how much of the way from this pixel toward the light is open sky (light that reaches the air along that line)
float PS_Shaft(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	if (depthinfo.z < 0.5) return 0.0;
	float2 sun = float2(SunX, SunY);
	float conf = 1.0;
	if (LightMode == 0) { float4 a = tex2Dlod(sSunAcc, float4(0.5, 0.5, 0.0, 0.0)); sun = a.xy; conf = saturate(a.b * 3.0); }
	float2 d = (sun - uv);
	float len = length(d);
	float2 step_ = d / 14.0;
	float j = Ign(vpos.xy);
	float acc = 0.0, wsum = 0.0, w = 1.0;
	[unroll] for (int i = 0; i < 14; i++)
	{
		float2 q = uv + step_ * (i + j);
		acc += OpenSky(q) * w;
		wsum += w;
		w *= 0.93;
	}
	float s = acc / wsum;
	return s * saturate(1.3 - len * 0.7) * conf;                           // weaker far from the light
}

float3 PS_Fog(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float3 c = tex2D(ReShade::BackBuffer, uv).rgb;
	if (depthinfo.z < 0.5 || Density <= 0.0) return c;
	float2 px = BUFFER_PIXEL_SIZE;
	float z = LinZ(tex2Dlod(sDepth, float4(uv, 0.0, 0.0)).r);
	bool sky = z > FarNear * 0.98;
	float nd = sky ? 1.0 : saturate(log2(max(z, 1.0)) / log2(FarNear));
	float t = saturate((nd - Start) / max(1.0 - Start, 0.01));
	float n = VNoise(uv * float2(5.0 * BUFFER_WIDTH * BUFFER_RCP_HEIGHT, 5.0) + float2(timer * 0.00004, timer * 0.00002) + nd * 3.0);
	float patch = lerp(1.0, 0.35 + 1.3 * n, Drift);
	float ground = lerp(1.0, 0.4 + 1.2 * smoothstep(0.15, 1.0, uv.y), Ground);
	float fog = saturate((1.0 - exp(-2.8 * t)) * Density * 1.3 * patch * ground);
	// shafts, upsampled with respect to depth edges
	float sh = 0.0, wsum = 0.0;
	[unroll] for (int k = 0; k < 4; k++)
	{
		float2 q = uv + float2((k & 1) ? 1.0 : -1.0, (k & 2) ? 1.0 : -1.0) * px;
		float zs = LinZ(tex2Dlod(sDepth, float4(q, 0.0, 0.0)).r);
		float w = 1.0 / (0.003 + abs(zs - z) / max(z, 1.0));
		sh += tex2D(sShaft, q).r * w; wsum += w;
	}
	sh /= wsum;
	float3 lin = ToLinear(c);
	float3 fogc = ToLinear(FogColor);
	float3 lit = ToLinear(LightColor);
	// the light sits in the fog: shafts need fog to show up in, and are brightest where there is a lot of it
	float3 scatter = lit * sh * Shafts * (0.15 + fog) * Density * 2.2 * (sky ? 0.5 : 1.0);
	lin = lerp(lin, fogc * (1.0 + sh * 0.3), fog * (sky ? 0.5 : 1.0));
	lin += scatter;
	return ToSRGB(lin);
}

technique EpiFog
{
	pass SunFind  { VertexShader = PostProcessVS; PixelShader = PS_SunFind; RenderTarget = EpiFogSunCur; }
	pass SunBlend { VertexShader = PostProcessVS; PixelShader = PS_SunBlend; RenderTarget = EpiFogSunAcc; }
	pass SunKeep  { VertexShader = PostProcessVS; PixelShader = PS_SunKeep; RenderTarget = EpiFogSunPrev; }
	pass Shaft { VertexShader = PostProcessVS; PixelShader = PS_Shaft; RenderTarget = EpiFogShaft; }
	pass Fog   { VertexShader = PostProcessVS; PixelShader = PS_Fog; }
}

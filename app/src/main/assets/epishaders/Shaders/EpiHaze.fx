#include "ReShadeUI.fxh"

/*
    Epi Haze (Epinephro): atmospheric haze from the captured depth (needs "Depth capture").
    Distant things lose contrast and colour and drift toward the colour of the air, as they do in a real landscape (aerial perspective).
    The sky can also glow toward the horizon. Distance is counted on a logarithmic scale between the camera's near and far planes,
    so the sliders work the same in every game whatever its units.
    Written for this app from the classic exponential fog and aerial perspective models. No third-party code.
*/

uniform int AirMode <
	ui_type = "combo";
	ui_items = "Automatic (from the sky)\0Custom colour\0";
	ui_label = "Air colour source [Haze]";
	ui_tooltip = "Automatic takes the colour of the sky in view (or of the picture when there is none), slightly greyed.";
> = 0;

uniform float3 HazeColor < __UNIFORM_COLOR_FLOAT3
	ui_label = "Custom air colour [Haze]";
> = float3(0.62, 0.72, 0.86);

uniform float Density < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Amount [Haze]";
> = 0.4;

uniform float Start < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 0.95;
	ui_label = "Starts at (share of the view distance) [Haze]";
	ui_tooltip = "Haze begins this far along the log distance scale. Higher: only the far scenery is hazy.";
> = 0.35;

uniform float Curve < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.5; ui_max = 4.0;
	ui_label = "Thickness curve [Haze]";
	ui_tooltip = "Higher: haze stays thin for longer and thickens quickly near the far end.";
> = 1.6;

uniform float Desaturate < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Colour loss with distance [Haze]";
> = 0.4;

uniform float SkyGlow < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Horizon glow on the sky [Haze]";
	ui_tooltip = "Blends the sky toward the air colour near the horizon (the lower part of the screen).";
> = 0.3;

uniform float FarNear < __UNIFORM_SLIDER_FLOAT1
	ui_min = 100.0; ui_max = 100000.0;
	ui_label = "Far / near ratio [Haze]";
> = 3000.0;

uniform int DepthMode <
	ui_type = "combo";
	ui_items = "Automatic\0Normal\0Reversed\0";
	ui_label = "Depth direction [Haze]";
> = 0;

uniform float4 depthinfo < source = "depthinfo"; >;

#include "ReShade.fxh"

sampler sDepth { Texture = ReShade::DepthBufferTex; MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };

float3 ToLinear(float3 c) { return lerp(c / 12.92, pow((c + 0.055) / 1.055, 2.4), step(0.04045, c)); }
float Lum(float3 c) { return dot(c, float3(0.2126, 0.7152, 0.0722)); }
float3 ToSRGB(float3 c)   { c = saturate(c); return lerp(c * 12.92, 1.055 * pow(c, 1.0 / 2.4) - 0.055, step(0.0031308, c)); }

float3 ToLinear_(float3 c) { return ToLinear(c); }
float LinZ(float d)
{
	bool rev = (DepthMode == 2) || (DepthMode == 0 && depthinfo.x > 0.5);
	float F = FarNear;
	return rev ? F / (d * (F - 1.0) + 1.0) : F / (F - d * (F - 1.0));
}


// What this scene looks like right now: the nearest and farthest distances in view (log scale) and the colour of the sky (or, with no sky, of
// the whole picture). Read from a coarse grid by one tiny pass and smoothed over time, so the effect needs no per-game distance settings.
texture EpiHazeStatCur  { Width = 2; Height = 1; Format = RGBA16F; };
texture EpiHazeStatAcc  { Width = 2; Height = 1; Format = RGBA16F; };
texture EpiHazeStatPrev { Width = 2; Height = 1; Format = RGBA16F; };
sampler sStatCur  { Texture = EpiHazeStatCur;  MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
sampler sStatAcc  { Texture = EpiHazeStatAcc;  MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
sampler sStatPrev { Texture = EpiHazeStatPrev; MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };

float4 PS_Stat(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	if (depthinfo.z < 0.5) return float4(0.0, log2(FarNear), 0.0, 0.5);
	float lo = 1e9, hi = -1e9, skyN = 0.0, sceneN = 0.0;
	float3 skyC = 0.0, sceneC = 0.0;
	[loop] for (int y = 0; y < 9; y++)
	{
		[loop] for (int x = 0; x < 16; x++)
		{
			float2 q = (float2(x, y) + 0.5) / float2(16.0, 9.0);
			float z = LinZ(tex2Dlod(sDepth, float4(q, 0.0, 0.0)).r);
			float3 col = ToLinear(tex2Dlod(ReShade::BackBuffer, float4(q, 0.0, 0.0)).rgb);
			if (z > FarNear * 0.98) { skyN += 1.0; skyC += col; }
			else { float lz = log2(max(z, 1.0)); lo = min(lo, lz); hi = max(hi, lz); sceneN += 1.0; sceneC += col; }
		}
	}
	if (sceneN < 1.0) { lo = 0.0; hi = log2(FarNear); }
	hi = max(hi, lo + 1.5);
	if (vpos.x < 1.0) return float4(lo, hi, skyN, 1.0);
	float3 air = (skyN >= 4.0) ? skyC / skyN : (sceneN > 0.0 ? sceneC / sceneN : float3(0.5, 0.5, 0.5));
	return float4(air, 1.0);
}
float4 PS_StatBlend(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float4 cur = tex2D(sStatCur, uv);
	float4 prev = tex2D(sStatPrev, uv);
	float k = (prev.a < 0.9) ? 1.0 : 0.06;
	return float4(lerp(prev.rgb, cur.rgb, k), 1.0);
}
float4 PS_StatKeep(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return tex2D(sStatAcc, uv); }

float3 PS_Haze(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float3 c = tex2D(ReShade::BackBuffer, uv).rgb;
	if (depthinfo.z < 0.5 || Density <= 0.0) return c;
	float z = LinZ(tex2Dlod(sDepth, float4(uv, 0.0, 0.0)).r);
	float3 lin = ToLinear(c);
	float4 rg = tex2Dlod(sStatAcc, float4(0.25, 0.5, 0.0, 0.0));
	float3 skyc = tex2Dlod(sStatAcc, float4(0.75, 0.5, 0.0, 0.0)).rgb;
	float3 air = (AirMode == 0) ? lerp(Lum(skyc).xxx, skyc, 0.7) : ToLinear(HazeColor);
	float nd = saturate((log2(max(z, 1.0)) - rg.x) / max(rg.y - rg.x, 1.0));       // 0 = the nearest thing in view, 1 = the farthest
	if (z > FarNear * 0.98)                                      // sky
	{
		lin = lerp(lin, air, SkyGlow * smoothstep(0.2, 1.0, uv.y));
		return ToSRGB(lin);
	}
	float t = pow(saturate((nd - Start) / max(1.0 - Start, 0.01)), Curve);
	float h = 1.0 - exp(-3.0 * t);
	h = saturate(h * Density * 1.25);
	float l = dot(lin, float3(0.2126, 0.7152, 0.0722));
	lin = lerp(lin, l.xxx, Desaturate * h);                      // far colours wash out
	lin = lerp(lin, air, h);
	return ToSRGB(lin);
}

technique EpiHaze
{
	pass Stat      { VertexShader = PostProcessVS; PixelShader = PS_Stat; RenderTarget = EpiHazeStatCur; }
	pass StatBlend { VertexShader = PostProcessVS; PixelShader = PS_StatBlend; RenderTarget = EpiHazeStatAcc; }
	pass StatKeep  { VertexShader = PostProcessVS; PixelShader = PS_StatKeep; RenderTarget = EpiHazeStatPrev; }
	pass Haze { VertexShader = PostProcessVS; PixelShader = PS_Haze; }
}

#include "ReShadeUI.fxh"

/*
    Epi Haze (Epinephro): atmospheric haze from the captured depth (needs "Depth capture").
    Distant things lose contrast and colour and drift toward the colour of the air, as they do in a real landscape (aerial perspective).
    The sky can also glow toward the horizon. Distance is counted on a logarithmic scale between the camera's near and far planes,
    so the sliders work the same in every game whatever its units.
    Written for this app from the classic exponential fog and aerial perspective models. No third-party code.
*/

uniform float3 HazeColor < __UNIFORM_COLOR_FLOAT3
	ui_label = "Air colour [Epi Haze]";
> = float3(0.62, 0.72, 0.86);

uniform float Density < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Amount [Epi Haze]";
> = 0.55;

uniform float Start < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 0.95;
	ui_label = "Starts at (share of the view distance) [Epi Haze]";
	ui_tooltip = "Haze begins this far along the log distance scale. Higher: only the far scenery is hazy.";
> = 0.35;

uniform float Curve < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.5; ui_max = 4.0;
	ui_label = "Thickness curve [Epi Haze]";
	ui_tooltip = "Higher: haze stays thin for longer and thickens quickly near the far end.";
> = 1.6;

uniform float Desaturate < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Colour loss with distance [Epi Haze]";
> = 0.4;

uniform float SkyGlow < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Horizon glow on the sky [Epi Haze]";
	ui_tooltip = "Blends the sky toward the air colour near the horizon (the lower part of the screen).";
> = 0.3;

uniform float FarNear < __UNIFORM_SLIDER_FLOAT1
	ui_min = 100.0; ui_max = 100000.0;
	ui_label = "Far / near ratio [Epi Haze]";
> = 3000.0;

uniform int DepthMode <
	ui_type = "combo";
	ui_items = "Automatic\0Normal\0Reversed\0";
	ui_label = "Depth direction [Epi Haze]";
> = 0;

uniform float4 depthinfo < source = "depthinfo"; >;

#include "ReShade.fxh"

sampler sDepth { Texture = ReShade::DepthBufferTex; MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };

float3 ToLinear(float3 c) { return lerp(c / 12.92, pow((c + 0.055) / 1.055, 2.4), step(0.04045, c)); }
float3 ToSRGB(float3 c)   { c = saturate(c); return lerp(c * 12.92, 1.055 * pow(c, 1.0 / 2.4) - 0.055, step(0.0031308, c)); }

float LinZ(float d)
{
	bool rev = (DepthMode == 2) || (DepthMode == 0 && depthinfo.x > 0.5);
	float F = FarNear;
	return rev ? F / (d * (F - 1.0) + 1.0) : F / (F - d * (F - 1.0));
}

float3 PS_Haze(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float3 c = tex2D(ReShade::BackBuffer, uv).rgb;
	if (depthinfo.z < 0.5 || Density <= 0.0) return c;
	float z = LinZ(tex2Dlod(sDepth, float4(uv, 0.0, 0.0)).r);
	float3 lin = ToLinear(c);
	float3 air = ToLinear(HazeColor);
	float nd = saturate(log2(max(z, 1.0)) / log2(FarNear));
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
	pass Haze { VertexShader = PostProcessVS; PixelShader = PS_Haze; }
}

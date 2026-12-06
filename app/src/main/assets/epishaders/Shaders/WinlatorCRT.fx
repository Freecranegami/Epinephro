#include "ReShadeUI.fxh"

/*
    Winlator CRT: the "CRT" screen effect of Winlator Bionic (StevenMXZ's Winlator Ludashi, GPL-3.0), ported to ReShade FX.
    A slight red/blue shift at the edges (chromatic aberration) and fine dark grid lines across the picture.
    The defaults are Winlator's own numbers.
*/

uniform float Aberration < __UNIFORM_SLIDER_FLOAT1
	ui_min = 1.0; ui_max = 1.02;
	ui_step = 0.0005;
	ui_label = "Colour fringe (1 = none) [Winlator CRT]";
> = 1.0025;

uniform float LineDensity < __UNIFORM_SLIDER_FLOAT1
	ui_min = 64.0; ui_max = 2048.0;
	ui_step = 16.0;
	ui_label = "Line density [Winlator CRT]";
> = 1024.0;

uniform float VerticalLines < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 0.5;
	ui_step = 0.005;
	ui_label = "Vertical lines darkness [Winlator CRT]";
> = 0.0625;

uniform float HorizontalLines < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 0.5;
	ui_step = 0.005;
	ui_label = "Scanlines darkness [Winlator CRT]";
> = 0.1875;

#include "ReShade.fxh"

float3 PS_WinlatorCRT(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float3 c = tex2D(ReShade::BackBuffer, uv).rgb;
	c.r = tex2D(ReShade::BackBuffer, (uv - 0.5) * Aberration + 0.5).r;
	c.b = tex2D(ReShade::BackBuffer, (uv - 0.5) / Aberration + 0.5).b;
	float sx = abs(sin(uv.x * LineDensity)) * VerticalLines;
	float sy = abs(sin(uv.y * LineDensity)) * HorizontalLines;
	return lerp(c, float3(0.0, 0.0, 0.0), sx + sy);
}

technique WinlatorCRT
{
	pass
	{
		VertexShader = PostProcessVS;
		PixelShader = PS_WinlatorCRT;
	}
}

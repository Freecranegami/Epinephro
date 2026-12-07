#include "ReShadeUI.fxh"

/*
    Epi GI (Epinephro): lightweight screen-space global illumination made for Adreno's tile memory (needs "Depth capture").
    Surface normals are rebuilt from the depth. A quarter-resolution pass gathers 12 colours from a wide area around each pixel
    out of a small blurred copy of the picture (so the taps are cheap and steady), and lets each one light the pixel by the
    angle between the pixel's normal and the direction to it and by distance: a floor next to a red wall picks up red, a
    ceiling above a lit floor picks up its warmth, and shaded corners are filled with the colour of what surrounds them.
    The result is averaged over frames at quarter resolution (8-bit targets, no mip chain), then added to the picture, tinted by
    the surface it lands on, using a depth-aware upsample.
    Written for this app. The idea is that of image-space radiosity and screen-space directional occlusion
    (Ritschel et al., 2009) in its cheapest form. No third-party code.
*/

uniform float Strength < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 2.0;
	ui_label = "Strength [Epi GI]";
> = 1.0;

uniform float Radius < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.03; ui_max = 0.4;
	ui_label = "Reach (screen height) [Epi GI]";
	ui_tooltip = "How far light is gathered from. Larger spreads the bounce wider and softer.";
> = 0.16;

uniform float Fill < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Shadow fill [Epi GI]";
	ui_tooltip = "Also lifts dark areas with the colour of their surroundings (light that reaches them from around). 0 gives colour bleeding only.";
> = 0.25;

uniform float Range < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.05; ui_max = 1.0;
	ui_label = "Depth range [Epi GI]";
	ui_tooltip = "Neighbours much farther or nearer than this share of the pixel's own distance give no light to it.";
> = 0.4;

uniform float FieldOfView < __UNIFORM_SLIDER_FLOAT1
	ui_min = 30.0; ui_max = 120.0;
	ui_label = "Field of view (degrees) [Epi GI]";
	ui_tooltip = "The game's vertical field of view, roughly. Used to rebuild surface angles from depth.";
> = 60.0;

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

texture EpiGIColor { Width = BUFFER_WIDTH / 4; Height = BUFFER_HEIGHT / 4; Format = RGBA8; };
texture EpiGICur   { Width = BUFFER_WIDTH / 4; Height = BUFFER_HEIGHT / 4; Format = RGBA8; };
texture EpiGIAcc   { Width = BUFFER_WIDTH / 4; Height = BUFFER_HEIGHT / 4; Format = RGBA8; };
texture EpiGIPrev  { Width = BUFFER_WIDTH / 4; Height = BUFFER_HEIGHT / 4; Format = RGBA8; };
sampler sColor { Texture = EpiGIColor; };
sampler sCur   { Texture = EpiGICur; };
sampler sAcc   { Texture = EpiGIAcc; };
sampler sPrev  { Texture = EpiGIPrev; };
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

// position in camera space (x right, y down, z forward), in units of the near plane
float3 PosAt(float2 uv, float z)
{
	float t = tan(radians(FieldOfView) * 0.5);
	return float3((uv.x - 0.5) * 2.0 * t * (BUFFER_WIDTH * BUFFER_RCP_HEIGHT) * z, (uv.y - 0.5) * 2.0 * t * z, z);
}

// a small blurred copy of the picture: the taps read this, so they are cheap and do not flicker
float4 PS_Down(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float2 px = BUFFER_PIXEL_SIZE * 2.0;
	float3 a = tex2D(ReShade::BackBuffer, uv + float2(-px.x, -px.y)).rgb;
	float3 b = tex2D(ReShade::BackBuffer, uv + float2( px.x, -px.y)).rgb;
	float3 c = tex2D(ReShade::BackBuffer, uv + float2(-px.x,  px.y)).rgb;
	float3 d = tex2D(ReShade::BackBuffer, uv + float2( px.x,  px.y)).rgb;
	return float4((a + b + c + d) * 0.25, 1.0);
}

float4 PS_Gather(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	if (depthinfo.z < 0.5) return float4(0.0, 0.0, 0.0, 0.0);
	float zc = DepthAt(uv);
	if (zc > FarNear * 0.98) return float4(0.0, 0.0, 0.0, 0.0);
	float2 px = BUFFER_PIXEL_SIZE;
	float3 P = PosAt(uv, zc);
	// normal from the neighbours on the nearer side of each axis
	float zl = DepthAt(uv - float2(2.0 * px.x, 0.0)), zr = DepthAt(uv + float2(2.0 * px.x, 0.0));
	float zu = DepthAt(uv - float2(0.0, 2.0 * px.y)), zd = DepthAt(uv + float2(0.0, 2.0 * px.y));
	float3 dx = (abs(zr - zc) < abs(zc - zl)) ? PosAt(uv + float2(2.0 * px.x, 0.0), zr) - P : P - PosAt(uv - float2(2.0 * px.x, 0.0), zl);
	float3 dy = (abs(zd - zc) < abs(zc - zu)) ? PosAt(uv + float2(0.0, 2.0 * px.y), zd) - P : P - PosAt(uv - float2(0.0, 2.0 * px.y), zu);
	float3 n = normalize(cross(dx, dy));
	if (dot(n, P) > 0.0) n = -n;                                      // faces the camera
	float2 cell = floor(vpos.xy) % 2.0;
	float rot = (cell.x + cell.y * 2.0 + (framecount % 4) * 4.0) / 16.0 * 6.2831853;
	float rw = Radius * zc * 2.0 * tan(radians(FieldOfView) * 0.5);   // the reach in world units at this distance
	float3 acc = 0.0;
	[unroll] for (int i = 0; i < 12; i++)
	{
		float a = rot + i * 2.3999632;
		float r = 0.12 + 0.88 * (i + 0.5) / 12.0;
		float2 q = uv + float2(cos(a) * BUFFER_HEIGHT * BUFFER_RCP_WIDTH, sin(a)) * r * Radius;
		float zs = DepthAt(q);
		float3 v = PosAt(q, zs) - P;
		float d2 = dot(v, v);
		float dl = sqrt(d2) + 1e-4;
		float cosr = saturate(dot(n, v / dl));                         // the sample is in front of this surface's plane
		float fall = 1.0 / (1.0 + d2 / (rw * rw * 0.5));
		float rel = abs(zs - zc) / max(zc, 1.0);
		float w = cosr * fall * (1.0 - smoothstep(Range, Range * 2.0, rel));
		float3 col = ToLinear(tex2Dlod(sColor, float4(q, 0.0, 0.0)).rgb);
		acc += col * w;
	}
	float3 gi = acc / 12.0 * 2.0;
	return float4(saturate(gi * 0.5), 1.0);                            // stored halved so it fits 8 bits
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
	if (zc > FarNear * 0.98) return c;
	float3 sum = 0.0; float wsum = 0.0;
	[unroll] for (int k = 0; k < 4; k++)
	{
		float2 q = uv + float2((k & 1) ? 2.0 : -2.0, (k & 2) ? 2.0 : -2.0) * px * 2.0;
		float zs = DepthAt(q);
		float w = 1.0 / (0.003 + abs(zs - zc) / max(zc, 1.0));
		sum += tex2D(sAcc, q).rgb * w;
		wsum += w;
	}
	float3 gi = sum / wsum * 2.0;
	float3 lin = ToLinear(c);
	float l = dot(lin, float3(0.2126, 0.7152, 0.0722));
	float room = 1.0 - smoothstep(0.55, 1.0, l);                       // already very bright surfaces take less
	float3 bounce = lin * gi * 2.5 + gi * Fill * 0.5 * (1.0 - l);      // tinted by the surface, plus a little light into the shade
	lin += bounce * Strength * room;
	return ToSRGB(lin);
}

technique EpiGI
{
	pass Down    { VertexShader = PostProcessVS; PixelShader = PS_Down; RenderTarget = EpiGIColor; }
	pass Gather  { VertexShader = PostProcessVS; PixelShader = PS_Gather; RenderTarget = EpiGICur; }
	pass Blend   { VertexShader = PostProcessVS; PixelShader = PS_Blend; RenderTarget = EpiGIAcc; }
	pass Keep    { VertexShader = PostProcessVS; PixelShader = PS_Keep; RenderTarget = EpiGIPrev; }
	pass Compose { VertexShader = PostProcessVS; PixelShader = PS_Compose; }
}

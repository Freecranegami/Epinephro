#include "ReShadeUI.fxh"

/*
    Epi GI (Epinephro): lightweight screen-space global illumination made for Adreno's tile memory (needs "Depth capture").
    Screen probes: one probe for every 16x16 pixels. Each probe looks around itself in the (heavily blurred) picture and keeps,
    for six directions (an ambient cube), the colour of the light arriving from that side, counting only things that stand
    above its own surface. Every pixel then reads the four probes around it, picks the sides its surface faces (normals rebuilt from
    depth) and is tinted by that light: a floor next to a red wall picks up red, shaded corners take the colour of their surroundings.
    Probes are smooth by construction, so the result has no grain; it is also averaged over frames. The whole effect costs about
    one tap per pixel: probes 1/256 of the pixels, blurred colour 1/256.
    Written for this app. Screen probes are the approach of Lumen-style and mobile radiance-probe GI (Wright et al. 2022; Arm 2024),
    here in a screen-only form. No third-party code.
*/

uniform float Strength < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 2.0;
	ui_label = "Strength [Epi GI]";
> = 1.0;

uniform float Radius < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.05; ui_max = 0.5;
	ui_label = "Reach (screen height) [Epi GI]";
	ui_tooltip = "How far around each probe light is gathered from. Larger: wider, softer bounce.";
> = 0.2;

uniform float Fill < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Shadow fill [Epi GI]";
	ui_tooltip = "Also lifts dark areas with the colour of their surroundings. 0 gives colour bleeding only.";
> = 0.2;

uniform float Range < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.1; ui_max = 2.0;
	ui_label = "Depth range [Epi GI]";
	ui_tooltip = "Things much nearer or farther than this share of the distance give no light.";
> = 0.6;

uniform float FieldOfView < __UNIFORM_SLIDER_FLOAT1
	ui_min = 30.0; ui_max = 120.0;
	ui_label = "Field of view (degrees) [Epi GI]";
	ui_tooltip = "The game's vertical field of view, roughly. Used to rebuild surface angles from depth.";
> = 60.0;

uniform float Smoothing < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.05; ui_max = 1.0;
	ui_label = "Frame blending [Epi GI]";
	ui_tooltip = "Share of the newest frame in the average. Lower: smoother but slower to follow movement.";
> = 0.2;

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

#include "ReShade.fxh"

#define PW (BUFFER_WIDTH / 16)
#define PH (BUFFER_HEIGHT / 16)

texture EpiGIColor { Width = BUFFER_WIDTH / 16; Height = BUFFER_HEIGHT / 16; Format = RGBA8; };
texture EpiGIProbe { Width = (BUFFER_WIDTH / 16) * 3; Height = (BUFFER_HEIGHT / 16) * 2; Format = RGBA8; };
texture EpiGIAcc   { Width = (BUFFER_WIDTH / 16) * 3; Height = (BUFFER_HEIGHT / 16) * 2; Format = RGBA8; };
texture EpiGIPrev  { Width = (BUFFER_WIDTH / 16) * 3; Height = (BUFFER_HEIGHT / 16) * 2; Format = RGBA8; };
sampler sColor { Texture = EpiGIColor; };
sampler sProbe { Texture = EpiGIProbe; MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
sampler sAcc   { Texture = EpiGIAcc;   MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
sampler sPrev  { Texture = EpiGIPrev;  MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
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

// the surface normal at a pixel, from the nearer neighbour on each axis; faces the camera
float3 NormalAt(float2 uv, float zc, float3 P, float step_)
{
	float2 px = BUFFER_PIXEL_SIZE * step_ * max(depthinfo.w, 1.0);
	float zl = DepthAt(uv - float2(px.x, 0.0)), zr = DepthAt(uv + float2(px.x, 0.0));
	float zu = DepthAt(uv - float2(0.0, px.y)), zd = DepthAt(uv + float2(0.0, px.y));
	float3 dx = (abs(zr - zc) < abs(zc - zl)) ? PosAt(uv + float2(px.x, 0.0), zr) - P : P - PosAt(uv - float2(px.x, 0.0), zl);
	float3 dy = (abs(zd - zc) < abs(zc - zu)) ? PosAt(uv + float2(0.0, px.y), zd) - P : P - PosAt(uv - float2(0.0, px.y), zu);
	float3 n = cross(dx, dy);
	n = n / max(length(n), 1e-6);
	return (dot(n, P) > 0.0) ? -n : n;
}

// the picture, boxed down to one pixel per 16x16
float4 PS_Down(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float3 acc = 0.0;
	[unroll] for (int y = 0; y < 4; y++)
		[unroll] for (int x = 0; x < 4; x++)
			acc += tex2Dlod(ReShade::BackBuffer, float4(uv + (float2(x, y) - 1.5) * 4.0 * BUFFER_PIXEL_SIZE, 0.0, 0.0)).rgb;
	return float4(acc / 16.0, 1.0);
}

// one output pixel = one side (0..5: +x -x +y -y +z -z) of one probe
float4 PS_Probe(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	if (depthinfo.z < 0.5) return float4(0.0, 0.0, 0.0, 0.0);
	float2 ip = floor(vpos.xy);
	float2 tile = floor(ip / float2(3.0, 2.0));
	int f = (int)(ip.x - tile.x * 3.0) + (int)(ip.y - tile.y * 2.0) * 3;
	float3 fd = (f == 0) ? float3(1, 0, 0) : (f == 1) ? float3(-1, 0, 0) : (f == 2) ? float3(0, 1, 0) : (f == 3) ? float3(0, -1, 0) : (f == 4) ? float3(0, 0, 1) : float3(0, 0, -1);
	float2 puv = (tile + 0.5) / float2(PW, PH);
	float zc = DepthAt(puv);
	if (zc > FarNear * 0.98) return float4(0.0, 0.0, 0.0, 1.0);
	float3 P = PosAt(puv, zc);
	float3 n = NormalAt(puv, zc, P, 3.0);
	float rw = Radius * zc * 2.0 * tan(radians(FieldOfView) * 0.5);
	float3 acc = 0.0;
	[unroll] for (int i = 0; i < 20; i++)
	{
		float a = i * 2.3999632;
		float r = 0.1 + 0.9 * sqrt((i + 0.5) / 20.0);
		float2 q = puv + float2(cos(a) * BUFFER_HEIGHT * BUFFER_RCP_WIDTH, sin(a)) * r * Radius;
		float zs = DepthAt(q);
		float3 v = PosAt(q, zs) - P;
		float d2 = dot(v, v);
		float3 vn = v * rsqrt(d2 + 1e-8);
		float above = saturate(dot(n, vn) * 2.0);                          // only what stands above the probe's own surface
		float side = saturate(dot(fd, vn));                                // and lies toward this side
		float fall = 1.0 / (1.0 + d2 / (rw * rw * 0.5));
		float rel = abs(zs - zc) / max(zc, 1.0);
		float w = above * side * fall * (1.0 - smoothstep(Range, Range * 2.0, rel));
		acc += ToLinear(tex2Dlod(sColor, float4(q, 0.0, 0.0)).rgb) * w;
	}
	return float4(sqrt(saturate(acc / 20.0 * 3.0)), 1.0);
}

float4 PS_Blend(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float4 cur = tex2D(sProbe, uv);
	float4 prev = tex2D(sPrev, uv);
	float k = (prev.a < 0.5) ? 1.0 : Smoothing;
	return float4(lerp(prev.rgb, cur.rgb, k), 1.0);
}

float4 PS_Keep(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return tex2D(sAcc, uv); }

float3 Cube(float2 probe, float3 n)
{
	float3 w = n * n;
	int fx = n.x > 0.0 ? 0 : 1, fy = n.y > 0.0 ? 2 : 3, fz = n.z > 0.0 ? 4 : 5;
	float2 inv = 1.0 / float2(PW * 3.0, PH * 2.0);
	float3 cx = tex2Dlod(sAcc, float4((probe * float2(3.0, 2.0) + float2(fx % 3, fx / 3) + 0.5) * inv, 0.0, 0.0)).rgb;
	float3 cy = tex2Dlod(sAcc, float4((probe * float2(3.0, 2.0) + float2(fy % 3, fy / 3) + 0.5) * inv, 0.0, 0.0)).rgb;
	float3 cz = tex2Dlod(sAcc, float4((probe * float2(3.0, 2.0) + float2(fz % 3, fz / 3) + 0.5) * inv, 0.0, 0.0)).rgb;
	return cx * cx * w.x + cy * cy * w.y + cz * cz * w.z;
}

float3 PS_Compose(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float3 c = tex2D(ReShade::BackBuffer, uv).rgb;
	if (depthinfo.z < 0.5 || Strength <= 0.0) return c;
	float zc = DepthAt(uv);
	if (zc > FarNear * 0.98) return c;
	float3 P = PosAt(uv, zc);
	float3 n = NormalAt(uv, zc, P, 2.0);
	float2 pf = uv * float2(PW, PH) - 0.5;
	float2 i0 = floor(pf), fr = pf - i0;
	float3 sum = 0.0; float wsum = 0.0;
	[unroll] for (int k = 0; k < 4; k++)
	{
		float2 pi = clamp(i0 + float2(k & 1, k >> 1), 0.0, float2(PW - 1, PH - 1));
		float2 puv = (pi + 0.5) / float2(PW, PH);
		float bil = ((k & 1) ? fr.x : 1.0 - fr.x) * ((k >> 1) ? fr.y : 1.0 - fr.y);
		float rel = abs(DepthAt(puv) - zc) / max(zc, 1.0);
		float w = bil / (0.02 + rel * 10.0);
		sum += Cube(pi, n) * w;
		wsum += w;
	}
	float3 gi = sum / max(wsum, 1e-4);
	float3 lin = ToLinear(c);
	float l = dot(lin, float3(0.2126, 0.7152, 0.0722));
	float room = 1.0 - smoothstep(0.55, 1.0, l);                       // very bright surfaces take less
	float3 bounce = lin * gi * 4.0 + gi * Fill * (1.0 - l);            // tinted by the surface, plus a little light into the shade
	lin += bounce * Strength * room;
	return ToSRGB(lin);
}

technique EpiGI
{
	pass Down    { VertexShader = PostProcessVS; PixelShader = PS_Down; RenderTarget = EpiGIColor; }
	pass Probe   { VertexShader = PostProcessVS; PixelShader = PS_Probe; RenderTarget = EpiGIProbe; }
	pass Blend   { VertexShader = PostProcessVS; PixelShader = PS_Blend; RenderTarget = EpiGIAcc; }
	pass Keep    { VertexShader = PostProcessVS; PixelShader = PS_Keep; RenderTarget = EpiGIPrev; }
	pass Compose { VertexShader = PostProcessVS; PixelShader = PS_Compose; }
}

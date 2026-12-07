#include "ReShadeUI.fxh"

/*
    Epi AO (Epinephro): a very light ambient occlusion from the depth the layer captures from the game (needs "Depth capture").
    Eight samples a pixel at half resolution, then a depth-aware upsample. It is scale-free: it needs no projection matrix and no
    camera numbers. Each sample is compared with where the plane through the centre pixel (its depth slope) would be, and counts as
    an occluder when it is nearer by a small fraction of the depth, so slanted floors and walls do not darken themselves.
    Written for this app. The idea of comparing depth with the local surface is that of horizon-based and Alchemy ambient obscurance
    (2008, 2011), and of unsharp masking the depth buffer (Luft et al., 2006). No third-party code.
    When no depth was captured (the game's depth is multisampled, or Depth capture is off) it does nothing.
*/

uniform float Strength < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Strength [Epi AO]";
> = 0.85;

uniform float Radius < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.005; ui_max = 0.08;
	ui_label = "Radius (screen height) [Epi AO]";
	ui_tooltip = "How far from a pixel the darkening reaches, as a fraction of the screen height. Small: contact shadows. Large: soft, wide shading.";
> = 0.04;

uniform float Sensitivity < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.002; ui_max = 0.05;
	ui_label = "Sensitivity [Epi AO]";
	ui_tooltip = "How much nearer than the surface something must be, as a share of its distance, to shade a pixel. Lower: more shading, more noise on flat ground.";
> = 0.007;

uniform float Reach < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.05; ui_max = 1.0;
	ui_label = "Depth reach [Epi AO]";
	ui_tooltip = "Things much nearer than this share of the distance are ignored, so a pole in front of a wall does not leave a dark halo on it.";
> = 0.25;

uniform float FadeDistance < __UNIFORM_SLIDER_FLOAT1
	ui_min = 20.0; ui_max = 3000.0;
	ui_label = "Fade with distance [Epi AO]";
	ui_tooltip = "Shading fades out beyond this distance (in units of the camera's near plane, about 10 cm in many games).";
> = 400.0;

uniform float FarNear < __UNIFORM_SLIDER_FLOAT1
	ui_min = 100.0; ui_max = 100000.0;
	ui_label = "Far / near ratio [Epi AO]";
	ui_tooltip = "The camera's far plane divided by its near plane. Only changes how distances are counted. 3000 suits most games.";
> = 3000.0;

uniform int DepthMode <
	ui_type = "combo";
	ui_items = "Automatic\0Normal\0Reversed\0";
	ui_label = "Depth direction [Epi AO]";
	ui_tooltip = "Automatic uses what the layer saw (reversed depth is cleared to 0). If the shading sits on the wrong things, try the other.";
> = 0;

uniform float4 depthinfo < source = "depthinfo"; >;

#include "ReShade.fxh"

texture EpiAOHalf { Width = BUFFER_WIDTH / 2; Height = BUFFER_HEIGHT / 2; Format = R8; };
sampler sAO { Texture = EpiAOHalf; };
sampler sDepth { Texture = ReShade::DepthBufferTex; MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };

float3 ToLinear(float3 c) { return lerp(c / 12.92, pow((c + 0.055) / 1.055, 2.4), step(0.04045, c)); }
float3 ToSRGB(float3 c)   { c = saturate(c); return lerp(c * 12.92, 1.055 * pow(c, 1.0 / 2.4) - 0.055, step(0.0031308, c)); }
float Ign(float2 p) { return frac(52.9829189 * frac(dot(p, float2(0.06711056, 0.00583715)))); }

// distance in units of the near plane, from the stored depth
float LinZ(float d)
{
	bool rev = (DepthMode == 2) || (DepthMode == 0 && depthinfo.x > 0.5);
	float F = FarNear;
	return rev ? F / (d * (F - 1.0) + 1.0) : F / (F - d * (F - 1.0));
}
float DepthAt(float2 uv) { return LinZ(tex2Dlod(sDepth, float4(uv, 0.0, 0.0)).r); }

float PS_AO(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	if (depthinfo.z < 0.5) return 1.0;
	float2 px = BUFFER_PIXEL_SIZE;
	float DS = max(depthinfo.w, 1.0);                          // 2 when the captured depth is half size
	float zc = DepthAt(uv);
	if (zc > FarNear * 0.98) return 1.0;                      // sky
	// the surface's slope in depth, per pixel, from the neighbours on its own side
	float zl = DepthAt(uv - float2(2.0 * DS * px.x, 0.0)), zr = DepthAt(uv + float2(2.0 * DS * px.x, 0.0));
	float zu = DepthAt(uv - float2(0.0, 2.0 * DS * px.y)), zd = DepthAt(uv + float2(0.0, 2.0 * DS * px.y));
	float gx = (abs(zr - zc) < abs(zc - zl) ? (zr - zc) : (zc - zl)) * 0.5 / DS;
	float gy = (abs(zd - zc) < abs(zc - zu) ? (zd - zc) : (zc - zu)) * 0.5 / DS;
	float R = Radius * BUFFER_HEIGHT;
	// a 3x3 repeating pattern of start angles: the 3x3 blur in the composite then cancels the pattern exactly, so nothing crawls
	float2 cell = floor(vpos.xy) % 3.0;
	float rot = (cell.x + cell.y * 3.0) / 9.0 * 6.2831853;
	float acc = 0.0;
	[unroll] for (int i = 0; i < 8; i++)
	{
		float a = rot + i * 2.3999632;
		float r = sqrt((i + 0.5) / 8.0);
		float2 o = float2(cos(a), sin(a)) * r * R;               // in pixels
		float zs = DepthAt(uv + o * px);
		float zp = zc + gx * o.x + gy * o.y;                      // where the surface would be there
		float rel = (zp - zs) / max(zc, 1.0);                      // > 0: the sample is in front of the surface
		float occ = smoothstep(Sensitivity, Sensitivity * 3.0, rel) * (1.0 - smoothstep(Reach, Reach * 2.0, rel));
		acc += occ * (1.0 - 0.4 * r);
	}
	float fade = 1.0 - smoothstep(FadeDistance, FadeDistance * 3.0, zc);
	return 1.0 - saturate(acc / 8.0 * 2.2) * fade;
}

float3 PS_Compose(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float3 c = tex2D(ReShade::BackBuffer, uv).rgb;
	if (depthinfo.z < 0.5 || Strength <= 0.0) return c;
	float2 px = BUFFER_PIXEL_SIZE;
	float zc = DepthAt(uv);
	float sum = 0.0, wsum = 0.0;
	[unroll] for (int k = 0; k < 9; k++)
	{
		float2 o = float2(k % 3 - 1, k / 3 - 1) * 2.0 * px;     // one half-resolution pixel apart
		float2 q = uv + o;
		float zs = DepthAt(q);
		float w = 1.0 / (0.003 + abs(zs - zc) / max(zc, 1.0));
		sum += tex2D(sAO, q).r * w;
		wsum += w;
	}
	float vis = sum / wsum;
	float3 lin = ToLinear(c);
	float l = dot(lin, float3(0.2126, 0.7152, 0.0722));
	vis = lerp(vis, 1.0, 0.5 * smoothstep(0.7, 1.0, l));          // very bright things (lights, UI) keep their glow
	lin *= lerp(1.0, vis, Strength);
	return lerp(c, ToSRGB(lin), 1.0);
}

technique EpiAO
{
	pass AO      { VertexShader = PostProcessVS; PixelShader = PS_AO; RenderTarget = EpiAOHalf; }
	pass Compose { VertexShader = PostProcessVS; PixelShader = PS_Compose; }
}

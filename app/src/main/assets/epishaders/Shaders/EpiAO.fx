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
	ui_label = "Strength [AO]";
> = 0.85;

uniform float Radius < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.005; ui_max = 0.08;
	ui_label = "Radius (screen height) [AO]";
	ui_tooltip = "How far from a pixel the darkening reaches, as a fraction of the screen height. Small: contact shadows. Large: soft, wide shading.";
> = 0.04;

uniform float Sensitivity < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.002; ui_max = 0.05;
	ui_label = "Sensitivity [AO]";
	ui_tooltip = "How much nearer than the surface something must be, as a share of its distance, to shade a pixel. Lower: more shading, more noise on flat ground.";
> = 0.007;

uniform float Reach < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.05; ui_max = 1.0;
	ui_label = "Depth reach [AO]";
	ui_tooltip = "Things much nearer than this share of the distance are ignored, so a pole in front of a wall does not leave a dark halo on it.";
> = 0.25;

uniform float FadeDistance < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.1; ui_max = 1.0;
	ui_label = "Fade with distance [AO]";
	ui_tooltip = "Shading fades out toward the far end of what is in view (0.1 = early, 1 = never). Far depth is too coarse to shade reliably.";
> = 0.55;

uniform float Smoothing < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.1; ui_max = 1.0;
	ui_label = "Frame blending [AO]";
	ui_tooltip = "Share of the newest frame in the average. Lower: steadier on grass and fine detail, with slight trailing in motion.";
> = 0.4;

uniform float FarNear < __UNIFORM_SLIDER_FLOAT1
	ui_min = 100.0; ui_max = 100000.0;
	ui_label = "Far / near ratio [AO]";
	ui_tooltip = "The camera's far plane divided by its near plane. Only changes how distances are counted. 3000 suits most games.";
> = 3000.0;

uniform int DepthMode <
	ui_type = "combo";
	ui_items = "Automatic\0Normal\0Reversed\0";
	ui_label = "Depth direction [AO]";
	ui_tooltip = "Automatic uses what the layer saw (reversed depth is cleared to 0). If the shading sits on the wrong things, try the other.";
> = 0;

uniform float4 depthinfo < source = "depthinfo"; >;

#include "ReShade.fxh"

texture EpiAOHalf { Width = BUFFER_WIDTH / 2; Height = BUFFER_HEIGHT / 2; Format = R8; };
texture EpiAOAcc  { Width = BUFFER_WIDTH / 2; Height = BUFFER_HEIGHT / 2; Format = R8; };
texture EpiAOPrev { Width = BUFFER_WIDTH / 2; Height = BUFFER_HEIGHT / 2; Format = R8; };
sampler sAO { Texture = EpiAOHalf; };
sampler sAcc { Texture = EpiAOAcc; };
sampler sPrev { Texture = EpiAOPrev; };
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

float Lum(float3 c) { return dot(c, float3(0.2126, 0.7152, 0.0722)); }
// What this scene looks like right now: the nearest and farthest distances in view (log scale) and the colour of the sky (or, with no sky, of
// the whole picture). Read from a coarse grid by one tiny pass and smoothed over time, so the effect needs no per-game distance settings.
texture EpiAOStatCur  { Width = 2; Height = 1; Format = RGBA16F; };
texture EpiAOStatAcc  { Width = 2; Height = 1; Format = RGBA16F; };
texture EpiAOStatPrev { Width = 2; Height = 1; Format = RGBA16F; };
sampler sStatCur  { Texture = EpiAOStatCur;  MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
sampler sStatAcc  { Texture = EpiAOStatAcc;  MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
sampler sStatPrev { Texture = EpiAOStatPrev; MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };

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


float PS_AO(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	if (depthinfo.z < 0.5) return 0.0;
	float2 px = BUFFER_PIXEL_SIZE;
	float DS = max(depthinfo.w, 1.0);                          // 2 when the captured depth is half size
	float zc = DepthAt(uv);
	if (zc > FarNear * 0.98) return 0.0;                      // sky
	float4 rg = tex2Dlod(sStatAcc, float4(0.25, 0.5, 0.0, 0.0));
	float nd = saturate((log2(max(zc, 1.0)) - rg.x) / max(rg.y - rg.x, 1.0));      // 0 = nearest in view, 1 = farthest
	float fade = 1.0 - smoothstep(FadeDistance, FadeDistance + 0.35, nd);
	if (fade <= 0.001) return 0.0;
	// the surface's slope in depth, per pixel, from the neighbours on its own side
	float zl = DepthAt(uv - float2(3.0 * DS * px.x, 0.0)), zr = DepthAt(uv + float2(3.0 * DS * px.x, 0.0));
	float zu = DepthAt(uv - float2(0.0, 3.0 * DS * px.y)), zd = DepthAt(uv + float2(0.0, 3.0 * DS * px.y));
	float gx = (abs(zr - zc) < abs(zc - zl) ? (zr - zc) : (zc - zl)) / (3.0 * DS);
	float gy = (abs(zd - zc) < abs(zc - zu) ? (zd - zc) : (zc - zu)) / (3.0 * DS);
	float R = Radius * BUFFER_HEIGHT;
	// a 3x3 repeating pattern of start angles: the 3x3 blur in the composite then cancels the pattern exactly, so nothing crawls
	float2 cell = floor(vpos.xy) % 3.0;
	float rot = (cell.x + cell.y * 3.0) / 9.0 * 6.2831853;
	float acc = 0.0;
	float Sens = Sensitivity * (1.0 + 3.0 * nd);               // far depth is coarser: ask for more
	[unroll] for (int i = 0; i < 8; i++)
	{
		float a = rot + i * 2.3999632;
		float r = 0.3 + 0.7 * sqrt((i + 0.5) / 8.0);
		float2 o = float2(cos(a), sin(a)) * r * R;               // in pixels
		float zs = DepthAt(uv + o * px);
		float zp = zc + gx * o.x + gy * o.y;                      // where the surface would be there
		float rel = (zp - zs) / max(zc, 1.0);                      // > 0: the sample is in front of the surface
		float occ = smoothstep(Sens, Sens * 3.0, rel) * (1.0 - smoothstep(Reach, Reach * 2.0, rel));
		acc += occ * (1.0 - 0.4 * r);
	}
	return saturate(acc / 8.0 * 2.2) * fade;                     // how much it is occluded, 0 = not at all
}

float PS_Blend(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	return lerp(tex2D(sPrev, uv).r, tex2D(sAO, uv).r, Smoothing);
}
float PS_Keep(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return tex2D(sAcc, uv).r; }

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
		sum += tex2D(sAcc, q).r * w;
		wsum += w;
	}
	float vis = 1.0 - sum / wsum;
	float3 lin = ToLinear(c);
	float l = dot(lin, float3(0.2126, 0.7152, 0.0722));
	vis = lerp(vis, 1.0, 0.5 * smoothstep(0.7, 1.0, l));          // very bright things (lights, UI) keep their glow
	lin *= lerp(1.0, vis, Strength);
	return lerp(c, ToSRGB(lin), 1.0);
}

technique EpiAO
{
	pass Stat      { VertexShader = PostProcessVS; PixelShader = PS_Stat; RenderTarget = EpiAOStatCur; }
	pass StatBlend { VertexShader = PostProcessVS; PixelShader = PS_StatBlend; RenderTarget = EpiAOStatAcc; }
	pass StatKeep  { VertexShader = PostProcessVS; PixelShader = PS_StatKeep; RenderTarget = EpiAOStatPrev; }
	pass AO      { VertexShader = PostProcessVS; PixelShader = PS_AO; RenderTarget = EpiAOHalf; }
	pass Blend   { VertexShader = PostProcessVS; PixelShader = PS_Blend; RenderTarget = EpiAOAcc; }
	pass Keep    { VertexShader = PostProcessVS; PixelShader = PS_Keep; RenderTarget = EpiAOPrev; }
	pass Compose { VertexShader = PostProcessVS; PixelShader = PS_Compose; }
}

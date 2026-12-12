#include "ReShadeUI.fxh"

/*
    Material realism (Epinephro): material-aware relighting and texture enhancement, cheap enough for budget phones.
    Idea (a light cousin of "neural rendering", with nothing that can invent pixels):
      1. A pass at 1/4 size looks at the colour and the fine texture around each pixel and gives it soft odds of being
         skin, foliage, rough (rock, ground, wood, cloth) or glossy. Sky is left alone. The odds are averaged over frames.
      2. A second 1/4-size pass turns those odds, plus the captured depth if there is one (normals, sun direction found from the
         brightest sky), into a smooth colour gain: skin gets warm scattered shadows, foliage glows through where it is bright,
         surfaces facing the sun are lifted and the others a little less lit, glossy surfaces get a soft edge sheen.
      3. One full-size pass applies the gain, then adds texture detail by the material: foliage and rock get their fine texture
         restored and lifted (a two-scale boost, strongest where the texture is weaker than its coarse structure suggests),
         glossy edges get crisper, skin is smoothed slightly.
    It makes apparent detail from what the frame already hints at; it does not add detail that is not there.
    Works without depth (no sun or sheen terms then). The "Show materials" view colours what it recognised, for tuning.
    Written for this app. No third-party code.
*/

uniform float Realism < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Overall amount [Realism]";
> = 1.0;

uniform float Detail < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Texture detail [Realism]";
	ui_tooltip = "Restores and lifts fine texture on foliage, rock, ground, cloth and glossy surfaces. Smooths skin a little.";
> = 0.8;

uniform float Relight < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Sun relighting [Realism]";
	ui_tooltip = "Needs Depth capture. Lifts surfaces that face the light and darkens those that face away, using the sun found in the sky.";
> = 0.5;

uniform float Scatter < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Skin warmth [Realism]";
	ui_tooltip = "Warm, softly lit shadows on skin-coloured smooth surfaces.";
> = 0.6;

uniform float Foliage < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Foliage glow [Realism]";
	ui_tooltip = "Bright leaves glow yellow-green as if light came through them; deep shade gets deeper.";
> = 0.5;

uniform float Gloss < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Glossy sheen [Realism]";
	ui_tooltip = "Needs Depth capture. A soft sheen toward the edges of glossy surfaces.";
> = 0.4;

uniform float Shine < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Metal shine [Realism]";
	ui_tooltip = "Makes the bright spots on metal and other glossy surfaces brighter, whiter and slightly spread, like specular glints. Works without Depth capture.";
> = 0.6;

uniform float Texture < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Added texture [Realism]";
	ui_tooltip = "Paints texture that the game does not have onto the materials it recognised: wood grain and grit, stone and ground grit, skin pores, leaf texture, and faint fingerprints and smudges on metal. The texture follows the scene's movement; it fades while the camera moves fast.";
> = 0.6;

uniform float GlassAmt < __UNIFORM_SLIDER_FLOAT1
	ui_min = 0.0; ui_max = 1.0;
	ui_label = "Glass [Realism]";
	ui_tooltip = "Recognises smooth, clear-looking panes (windows, visors, bottles, screens in the world) and gives them a cool tint, a moving reflection streak and bright sparkles on their edges. Recognition is by smoothness, brightness and cool tone, so it can pick up some other smooth surfaces; lower it or use the Material view if it does.";
> = 0.5;

uniform int ShowMaterials <
	ui_type = "combo";
	ui_items = "Off\0Show materials\0Split: left is the original\0";
	ui_label = "Material view [Realism]";
	ui_tooltip = "Colours what the effect recognised: pink skin, green foliage, orange rough, cyan glossy, blue glass. Send a screenshot if it is wrong.";
> = 0;

uniform float FieldOfView < __UNIFORM_SLIDER_FLOAT1
	ui_min = 30.0; ui_max = 120.0;
	ui_label = "Field of view (degrees) [Realism]";
> = 60.0;

uniform float FarNear < __UNIFORM_SLIDER_FLOAT1
	ui_min = 100.0; ui_max = 100000.0;
	ui_label = "Far / near ratio [Realism]";
> = 3000.0;

uniform int DepthMode <
	ui_type = "combo";
	ui_items = "Automatic\0Normal\0Reversed\0";
	ui_label = "Depth direction [Realism]";
> = 0;

uniform float4 depthinfo < source = "depthinfo"; >;

#include "ReShade.fxh"

texture EpiMatCur  { Width = BUFFER_WIDTH / 4; Height = BUFFER_HEIGHT / 4; Format = RGBA8; };
texture EpiMatAcc  { Width = BUFFER_WIDTH / 4; Height = BUFFER_HEIGHT / 4; Format = RGBA8; };
texture EpiMatPrev { Width = BUFFER_WIDTH / 4; Height = BUFFER_HEIGHT / 4; Format = RGBA8; };
texture EpiMatGain { Width = BUFFER_WIDTH / 4; Height = BUFFER_HEIGHT / 4; Format = RGBA8; };
texture EpiDetailTex < source = "EpiDetail.png"; > { Width = 256; Height = 256; Format = RGBA8; };
texture EpiMatStatCur  { Width = 2; Height = 1; Format = RGBA16F; };
texture EpiMatStatAcc  { Width = 2; Height = 1; Format = RGBA16F; };
texture EpiMatStatPrev { Width = 2; Height = 1; Format = RGBA16F; };
texture EpiMatGlass    { Width = BUFFER_WIDTH / 4; Height = BUFFER_HEIGHT / 4; Format = R8; };
texture EpiMatLuma     { Width = BUFFER_WIDTH / 4; Height = BUFFER_HEIGHT / 4; Format = RGBA8; };
texture EpiMatLumaPrev { Width = BUFFER_WIDTH / 4; Height = BUFFER_HEIGHT / 4; Format = RGBA8; };
texture EpiMatOri      { Width = BUFFER_WIDTH / 4; Height = BUFFER_HEIGHT / 4; Format = RGBA8; };
texture EpiMatSad      { Width = 9; Height = 9; Format = RGBA32F; };
texture EpiMatOff      { Width = 1; Height = 1; Format = RGBA32F; };
texture EpiMatOffPrev  { Width = 1; Height = 1; Format = RGBA32F; };
texture EpiMatSunCur  { Width = 1; Height = 1; Format = RGBA16F; };
texture EpiMatSunAcc  { Width = 1; Height = 1; Format = RGBA16F; };
texture EpiMatSunPrev { Width = 1; Height = 1; Format = RGBA16F; };
sampler sLumaP     { Texture = EpiMatLuma;     MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
sampler sLumaPrevP { Texture = EpiMatLumaPrev; MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
sampler sDetail { Texture = EpiDetailTex; AddressU = REPEAT; AddressV = REPEAT; };
sampler sStatCur  { Texture = EpiMatStatCur;  MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
sampler sStatAcc  { Texture = EpiMatStatAcc;  MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
sampler sStatPrev { Texture = EpiMatStatPrev; MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
sampler sGlass { Texture = EpiMatGlass; };
sampler sOri       { Texture = EpiMatOri; };
sampler sSad       { Texture = EpiMatSad;      MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
sampler sOff       { Texture = EpiMatOff;      MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
sampler sOffPrev   { Texture = EpiMatOffPrev;  MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
sampler sCur  { Texture = EpiMatCur; };
sampler sAcc  { Texture = EpiMatAcc; };
sampler sPrev { Texture = EpiMatPrev; MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };
sampler sGain { Texture = EpiMatGain; };
sampler sSunCur  { Texture = EpiMatSunCur; };
sampler sSunAcc  { Texture = EpiMatSunAcc; };
sampler sSunPrev { Texture = EpiMatSunPrev; };
sampler sDepth { Texture = ReShade::DepthBufferTex; MagFilter = POINT; MinFilter = POINT; MipFilter = POINT; };

float3 ToLinear(float3 c) { return lerp(c / 12.92, pow((c + 0.055) / 1.055, 2.4), step(0.04045, c)); }
float Luma(float3 c) { return dot(c, float3(0.299, 0.587, 0.114)); }

float LinZ(float d)
{
	bool rev = (DepthMode == 2) || (DepthMode == 0 && depthinfo.x > 0.5);
	float F = FarNear;
	return rev ? F / (d * (F - 1.0) + 1.0) : F / (F - d * (F - 1.0));
}
float DepthAt(float2 uv) { return LinZ(tex2Dlod(sDepth, float4(uv, 0.0, 0.0)).r); }
bool HasDepth() { return depthinfo.z > 0.5; }

float3 PosAt(float2 uv, float z)
{
	float t = tan(radians(FieldOfView) * 0.5);
	return float3((uv.x - 0.5) * 2.0 * t * (BUFFER_WIDTH * BUFFER_RCP_HEIGHT) * z, (uv.y - 0.5) * 2.0 * t * z, z);
}
float3 NormalAt(float2 uv, float zc, float3 P, float step_)
{
	float2 px = BUFFER_PIXEL_SIZE * step_;
	float zl = DepthAt(uv - float2(px.x, 0.0)), zr = DepthAt(uv + float2(px.x, 0.0));
	float zu = DepthAt(uv - float2(0.0, px.y)), zd = DepthAt(uv + float2(0.0, px.y));
	float3 dx = (abs(zr - zc) < abs(zc - zl)) ? PosAt(uv + float2(px.x, 0.0), zr) - P : P - PosAt(uv - float2(px.x, 0.0), zl);
	float3 dy = (abs(zd - zc) < abs(zc - zu)) ? PosAt(uv + float2(0.0, px.y), zd) - P : P - PosAt(uv - float2(0.0, px.y), zu);
	float3 n = cross(dx, dy);
	n = n / max(length(n), 1e-6);
	return (dot(n, P) > 0.0) ? -n : n;
}

// ---- the sun: the centre of the brightest open sky (needs depth), smoothed over time
float OpenSky(float2 uv)
{
	float z = DepthAt(uv);
	return smoothstep(FarNear * 0.9, FarNear * 0.99, z);
}
float4 PS_SunFind(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	if (!HasDepth()) return float4(0.5, 0.0, 0.0, 0.0);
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
	if (cur.a < 0.5 && cur.b <= 0.0) return float4(prev.xy, prev.b * 0.95, 1.0);
	float k = prev.b <= 0.001 ? 1.0 : 0.06;
	return float4(lerp(prev.xy, cur.xy, k), lerp(prev.b, cur.b, 0.1), 1.0);
}
float4 PS_SunKeep(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return tex2D(sSunAcc, float2(0.5, 0.5)); }

// ---- where the picture moved since the last frame (one shift for the whole screen), so added texture can move with the scene
float4 PS_Luma(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	if (Texture < 0.001) return 0.0;
	float3 a = tex2Dlod(ReShade::BackBuffer, float4(uv + 2.0 * BUFFER_PIXEL_SIZE * float2(-1, -1), 0.0, 0.0)).rgb
	         + tex2Dlod(ReShade::BackBuffer, float4(uv + 2.0 * BUFFER_PIXEL_SIZE * float2( 1, -1), 0.0, 0.0)).rgb
	         + tex2Dlod(ReShade::BackBuffer, float4(uv + 2.0 * BUFFER_PIXEL_SIZE * float2(-1,  1), 0.0, 0.0)).rgb
	         + tex2Dlod(ReShade::BackBuffer, float4(uv + 2.0 * BUFFER_PIXEL_SIZE * float2( 1,  1), 0.0, 0.0)).rgb;
	float l = Luma(a * 0.25);
	return float4(l, l, l, 1.0);
}
float4 PS_LumaKeep(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return tex2Dlod(sLumaP, float4(uv, 0.0, 0.0)); }

// one output pixel per candidate shift (-4..4 texels each way): how much the two frames differ if the picture moved by that much
float4 PS_Sad(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	if (Texture < 0.001) return 0.0;
	float2 d = floor(vpos.xy) - 4.0;
	float2 tx = 4.0 * BUFFER_PIXEL_SIZE;
	float sum = 0.0;
	[loop] for (int y = 0; y < 6; y++)
		[loop] for (int x = 0; x < 8; x++)
		{
			float2 q = (float2(x, y) + 0.5) / float2(8.0, 6.0) * 0.9 + 0.05;
			sum += abs(tex2Dlod(sLumaP, float4(q, 0.0, 0.0)).r - tex2Dlod(sLumaPrevP, float4(q - d * tx, 0.0, 0.0)).r);
		}
	return float4(sum / 48.0, 0.0, 0.0, 1.0);
}
float SadAt(float ix, float iy) { return tex2Dlod(sSad, float4((ix + 0.5) / 9.0, (iy + 0.5) / 9.0, 0.0, 0.0)).r; }
float4 PS_Pick(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	if (Texture < 0.001) return 0.0;
	float best = 1e9, mean = 0.0; float bx = 4.0, by = 4.0;
	[loop] for (int y = 0; y < 9; y++)
		[loop] for (int x = 0; x < 9; x++)
		{
			float v = SadAt(x, y);
			mean += v;
			if (v < best) { best = v; bx = x; by = y; }
		}
	mean /= 81.0;
	float sx = 0.0, sy = 0.0;
	if (bx > 0.5 && bx < 7.5) { float a = SadAt(bx - 1.0, by), c = SadAt(bx + 1.0, by); sx = clamp(0.5 * (a - c) / (a - 2.0 * best + c + 1e-6), -0.5, 0.5); }
	if (by > 0.5 && by < 7.5) { float a = SadAt(bx, by - 1.0), c = SadAt(bx, by + 1.0); sy = clamp(0.5 * (a - c) / (a - 2.0 * best + c + 1e-6), -0.5, 0.5); }
	float2 shift = (float2(bx, by) - 4.0 + float2(sx, sy)) * 4.0;               // in pixels
	float conf = saturate((mean - best) / (mean + 1e-4) * 3.0) * (1.0 - smoothstep(0.03, 0.08, best));
	if (conf < 0.15) shift = 0.0;                                              // nothing to follow: stay put
	float4 prev = tex2Dlod(sOffPrev, float4(0.5, 0.5, 0.0, 0.0));
	float2 off = prev.xy + shift;
	off = off - floor(off / 16384.0) * 16384.0;
	return float4(off, length(shift), conf);
}
float4 PS_OffKeep(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return tex2Dlod(sOff, float4(0.5, 0.5, 0.0, 0.0)); }

// which way the structure runs here (for grain that follows the surface)
float4 PS_Ori(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	if (Texture < 0.001) return 0.0;
	float2 t = 4.0 * BUFFER_PIXEL_SIZE;
	float gxx = 0.0, gyy = 0.0, gxy = 0.0;
	[unroll] for (int i = 0; i < 4; i++)
	{
		float2 o = float2((i & 1) ? 0.5 : -0.5, (i & 2) ? 0.5 : -0.5) * t;
		float gx = tex2Dlod(sLumaP, float4(uv + o + float2(t.x, 0.0), 0.0, 0.0)).r - tex2Dlod(sLumaP, float4(uv + o - float2(t.x, 0.0), 0.0, 0.0)).r;
		float gy = tex2Dlod(sLumaP, float4(uv + o + float2(0.0, t.y), 0.0, 0.0)).r - tex2Dlod(sLumaP, float4(uv + o - float2(0.0, t.y), 0.0, 0.0)).r;
		gxx += gx * gx; gyy += gy * gy; gxy += gx * gy;
	}
	float c2 = gxx - gyy, s2 = 2.0 * gxy, mag = gxx + gyy + 1e-5;
	float coh = sqrt(c2 * c2 + s2 * s2) / mag;
	return float4(0.5 + 0.5 * c2 / mag, 0.5 + 0.5 * s2 / mag, coh * saturate(mag * 40.0), 1.0);
}

// ---- texture that is not in the game
float Hh(float2 p) { p = frac(p * float2(0.1031, 0.1030)); p += dot(p, p.yx + 33.33); return frac((p.x + p.y) * p.x); }
float Vn(float2 p)
{
	float2 i = floor(p), f = frac(p);
	f = f * f * (3.0 - 2.0 * f);
	return lerp(lerp(Hh(i), Hh(i + float2(1, 0)), f.x), lerp(Hh(i + float2(0, 1)), Hh(i + float2(1, 1)), f.x), f.y);
}

// ---- 1. what each pixel looks like: soft odds of skin / foliage / rough / glossy
float Bump(float h, float c, float w) { float d = abs(frac(h - c + 0.5) - 0.5); return 1.0 - smoothstep(0.0, w, d); }

// the scene's overall tint (so skin and leaves are judged against it, not against a blue night or an orange sunset) and how much of the
// frame looks like skin (when most of it does, it is warm ground or sand, not skin)
float4 PS_Stat(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float3 sum = 0.0; float k = 0.0;
	if (uv.x < 0.5)
	{
		[loop] for (int y = 0; y < 8; y++)
			[loop] for (int x = 0; x < 8; x++)
				sum += tex2Dlod(ReShade::BackBuffer, float4((float2(x, y) + 0.5) / 8.0, 0.0, 0.0)).rgb;
		return float4(sum / 64.0, 1.0);
	}
	[loop] for (int y2 = 0; y2 < 8; y2++)
		[loop] for (int x2 = 0; x2 < 8; x2++)
			k += tex2Dlod(sCur, float4((float2(x2, y2) + 0.5) / 8.0, 0.0, 0.0)).x;
	float sp = tex2Dlod(sStatPrev, float4(0.75, 0.5, 0.0, 0.0)).g;
	if (sp < 0.05) sp = 1.0;
	float raw = k / 64.0 / sp;
	return float4(raw, saturate(0.045 / max(raw, 0.045)), 0.0, 1.0);
}
float4 PS_StatBlend(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float4 c = tex2Dlod(sStatCur, float4(uv, 0.0, 0.0)), p = tex2Dlod(sStatPrev, float4(uv, 0.0, 0.0));
	if (p.a < 0.5) return c;
	return lerp(p, c, 0.06);
}
float4 PS_StatKeep(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return tex2Dlod(sStatAcc, float4(uv, 0.0, 0.0)); }

float4 PS_Mat(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float3 m = 0.0; float ym = 0.0; float ymax = 0.0; float ymin = 1.0;
	float yv[9];
	[unroll] for (int i = 0; i < 9; i++)
	{
		float2 o = float2(i % 3 - 1, i / 3 - 1) * 2.0 * BUFFER_PIXEL_SIZE;
		float3 c = tex2Dlod(ReShade::BackBuffer, float4(uv + o, 0.0, 0.0)).rgb;
		m += c; yv[i] = Luma(c); ym += yv[i]; ymax = max(ymax, yv[i]); ymin = min(ymin, yv[i]);
	}
	m /= 9.0; ym /= 9.0;
	float3 sc = tex2Dlod(sStatAcc, float4(0.25, 0.5, 0.0, 0.0)).rgb;
	float skinScale = tex2Dlod(sStatAcc, float4(0.75, 0.5, 0.0, 0.0)).g;
	if (sc.r + sc.g + sc.b < 0.01) { sc = 1.0; skinScale = 1.0; }
	if (skinScale < 0.05) skinScale = 1.0;
	sc = clamp(sc / ((sc.r + sc.g + sc.b) / 3.0), 0.5, 2.0);
	m = m / (1.0 + (sc - 1.0) * 0.8);                                    // judge hues against the scene's own tint
	float te = 0.0;
	[unroll] for (int j = 0; j < 9; j++) te += abs(yv[j] - ym);
	te = saturate(te / 9.0 * 12.0);                                   // fine texture strength
	float mx = max(m.r, max(m.g, m.b)), mn = min(m.r, min(m.g, m.b));
	float sat = (mx - mn) / (mx + 1e-3);
	float h = 0.0;
	float dd = mx - mn + 1e-4;
	if (mx == m.r) h = frac((m.g - m.b) / dd / 6.0);
	else if (mx == m.g) h = (2.0 + (m.b - m.r) / dd) / 6.0;
	else h = (4.0 + (m.r - m.g) / dd) / 6.0;
	// text, outlines and other UI edges swing from near-black to near-white in a few pixels; natural texture does not
	float hard = smoothstep(0.32, 0.55, ymax - ymin);
	float skin = Bump(h, 0.065, 0.06) * smoothstep(0.1, 0.2, sat) * (1.0 - smoothstep(0.6, 0.8, sat)) * smoothstep(0.1, 0.22, ym) * (1.0 - smoothstep(0.3, 0.65, te)) * (1.0 - hard) * skinScale;
	float fol  = Bump(h, 0.27, 0.22) * smoothstep(0.1, 0.22, sat) * (1.0 - smoothstep(0.7, 0.9, sat)) * smoothstep(0.08, 0.25, te) * (1.0 - hard) * (1.0 - 0.8 * Bump(h, 0.065, 0.06));
	float rough = smoothstep(0.22, 0.45, te) * (1.0 - smoothstep(0.6, 0.9, te)) * (1.0 - hard) * (1.0 - max(skin, fol));
	float gloss = smoothstep(0.1, 0.3, ymax - ym) * smoothstep(0.45, 0.75, ymax) * (1.0 - fol) * (1.0 - hard);
	// sky is left alone
	float sky;
	if (HasDepth()) sky = (DepthAt(uv) > FarNear * 0.98) ? 1.0 : 0.0;
	else sky = smoothstep(0.6, 0.35, uv.y) * (1.0 - smoothstep(0.05, 0.15, te)) * smoothstep(0.5, 0.7, ym) * (1.0 - smoothstep(0.3, 0.4, sat));
	float4 w = float4(skin, fol, rough, gloss);
	float s = w.x + w.y + w.z + w.w;
	if (s > 1.0) w /= s;
	return w * (1.0 - sky);
}

float4 PS_Blend(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	return lerp(tex2D(sPrev, uv), tex2D(sCur, uv), 0.25);
}
float4 PS_Keep(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target { return tex2D(sAcc, uv); }

// ---- glass: smooth, bright-ish, cool or neutral, with a brighter reflection somewhere inside it; not skin, leaves or rough surface
float4 PS_Glass(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	if (GlassAmt < 0.001) return 0.0;
	float2 t = 3.0 * BUFFER_PIXEL_SIZE;
	float3 c0 = tex2Dlod(ReShade::BackBuffer, float4(uv, 0.0, 0.0)).rgb;
	float3 c1 = tex2Dlod(ReShade::BackBuffer, float4(uv + t * float2(1, 0), 0.0, 0.0)).rgb;
	float3 c2 = tex2Dlod(ReShade::BackBuffer, float4(uv - t * float2(1, 0), 0.0, 0.0)).rgb;
	float3 c3 = tex2Dlod(ReShade::BackBuffer, float4(uv + t * float2(0, 1), 0.0, 0.0)).rgb;
	float3 c4 = tex2Dlod(ReShade::BackBuffer, float4(uv - t * float2(0, 1), 0.0, 0.0)).rgb;
	float3 m = (c0 + c1 + c2 + c3 + c4) * 0.2;
	float y0 = Luma(c0), y1 = Luma(c1), y2 = Luma(c2), y3 = Luma(c3), y4 = Luma(c4);
	float ym = (y0 + y1 + y2 + y3 + y4) * 0.2;
	float te = (abs(y0 - ym) + abs(y1 - ym) + abs(y2 - ym) + abs(y3 - ym) + abs(y4 - ym)) * 0.2;
	float hard = smoothstep(0.3, 0.55, max(max(y0, y1), max(max(y2, y3), y4)) - min(min(y0, y1), min(min(y2, y3), y4)));
	float mx = max(m.r, max(m.g, m.b)), mn = min(m.r, min(m.g, m.b));
	float sat = (mx - mn) / (mx + 1e-3);
	float cool = saturate((m.b - m.r) * 6.0 + 0.35);                           // blue-ish or neutral, not warm
	float smooth_ = 1.0 - smoothstep(0.012, 0.05, te);
	float bright = smoothstep(0.3, 0.5, ym) * (1.0 - smoothstep(0.85, 0.97, ym));
	float4 w = tex2Dlod(sAcc, float4(uv, 0.0, 0.0));
	float notOther = 1.0 - saturate(w.x + w.y + w.z + 0.5 * w.w);
	float lowSat = 1.0 - smoothstep(0.22, 0.45, sat);
	float g = smooth_ * bright * cool * lowSat * notOther * (1.0 - hard);
	if (HasDepth() && DepthAt(uv) > FarNear * 0.98) g = 0.0;                    // sky is not glass
	else if (!HasDepth()) g *= smoothstep(0.2, 0.5, uv.y);                      // no depth: the top of the screen is mostly sky
	return float4(g, 0.0, 0.0, 1.0);
}

// ---- 2. the smooth lighting gain and the detail map, from the odds (and the depth, if any)
float4 PS_Gain(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float2 t = 4.0 * BUFFER_PIXEL_SIZE;
	float4 w = tex2Dlod(sAcc, float4(uv, 0.0, 0.0)) * 0.4
	         + tex2Dlod(sAcc, float4(uv + float2(t.x, 0.0), 0.0, 0.0)) * 0.15 + tex2Dlod(sAcc, float4(uv - float2(t.x, 0.0), 0.0, 0.0)) * 0.15
	         + tex2Dlod(sAcc, float4(uv + float2(0.0, t.y), 0.0, 0.0)) * 0.15 + tex2Dlod(sAcc, float4(uv - float2(0.0, t.y), 0.0, 0.0)) * 0.15;
	float3 m = 0.0;
	[unroll] for (int i = 0; i < 4; i++)
		m += tex2Dlod(ReShade::BackBuffer, float4(uv + float2((i & 1) ? 2.0 : -2.0, (i & 2) ? 2.0 : -2.0) * BUFFER_PIXEL_SIZE, 0.0, 0.0)).rgb;
	m *= 0.25;
	float l = Luma(m);
	float3 gain = 1.0;
	if (HasDepth())
	{
		float z = DepthAt(uv);
		if (z < FarNear * 0.98)
		{
			float3 P = PosAt(uv, z);
			float3 n = NormalAt(uv, z, P, 4.0);
			float4 sun = tex2Dlod(sSunAcc, float4(0.5, 0.5, 0.0, 0.0));
			float tn = tan(radians(FieldOfView) * 0.5);
			float3 L = normalize(float3((sun.x - 0.5) * 2.0 * tn * (BUFFER_WIDTH * BUFFER_RCP_HEIGHT), (sun.y - 0.5) * 2.0 * tn, 1.0));
			float3 Ld = normalize(float3(0.3, -0.8, 0.5));                  // no sun in view: light from above
			L = lerp(Ld, L, saturate(sun.z * 4.0));
			float d = saturate(dot(n, L));
			gain *= lerp(1.0, (0.55 + 0.9 * d) / (0.55 + 0.9 * 0.5), Relight);
			float fres = pow(1.0 - saturate(-n.z), 3.0);
			gain += w.w * Gloss * fres * 0.25 * (0.5 + d);
		}
	}
	float3 skinG = float3(1.0 + 0.14 * (1.0 - l), 1.0 + 0.04 * (1.0 - l), 1.0 - 0.04 * (1.0 - l)) * (1.0 + 0.12 * (1.0 - l) * (1.0 - l));
	float3 folG = float3(1.0 + 0.22 * l, 1.0 + 0.18 * l, 1.0 - 0.08 * l) * (1.0 - 0.10 * (1.0 - l));
	gain *= lerp(1.0.xxx, skinG, w.x * Scatter);
	gain *= lerp(1.0.xxx, folG, w.y * Foliage);
	gain = clamp(1.0 + (gain - 1.0) * 1.8, 0.5, 1.5);                         // stronger: this is meant to be seen
	float dk = Detail * 1.6 * (0.9 * w.y + 0.9 * w.z + 0.7 * w.w) - 0.8 * Detail * w.x;
	return float4(gain - 0.5, 0.5 + 0.5 * clamp(dk, -1.0, 1.0));
}

// ---- 3. apply
float3 PS_Compose(float4 vpos : SV_Position, float2 uv : TexCoord) : SV_Target
{
	float3 c = tex2D(ReShade::BackBuffer, uv).rgb;
	float4 g = tex2D(sGain, uv);
	if (ShowMaterials == 2 && uv.x < 0.5) return c;
	if (ShowMaterials == 1)
	{
		float4 w = tex2D(sAcc, uv);
		float3 col = w.x * float3(1.0, 0.55, 0.65) + w.y * float3(0.2, 0.9, 0.2) + w.z * float3(0.9, 0.6, 0.2) + w.w * float3(0.2, 0.9, 1.0);
		float gv = tex2D(sGlass, uv).r;
		col = lerp(col, float3(0.25, 0.4, 1.0), gv);
		return lerp(c, col, 0.55 * saturate(w.x + w.y + w.z + w.w + gv));
	}
	float3 gain = lerp(1.0.xxx, g.rgb + 0.5, Realism);
	float dk = (g.a - 0.5) * 2.0 * Realism;
	float2 px = BUFFER_PIXEL_SIZE;
	float3 m1 = (tex2D(ReShade::BackBuffer, uv + px * float2(1, 1)).rgb + tex2D(ReShade::BackBuffer, uv + px * float2(-1, 1)).rgb
	           + tex2D(ReShade::BackBuffer, uv + px * float2(1, -1)).rgb + tex2D(ReShade::BackBuffer, uv + px * float2(-1, -1)).rgb) * 0.25;
	float3 t0 = tex2D(ReShade::BackBuffer, uv + px * float2(3, 0)).rgb, t1 = tex2D(ReShade::BackBuffer, uv + px * float2(-3, 0)).rgb;
	float3 t2 = tex2D(ReShade::BackBuffer, uv + px * float2(0, 3)).rgb, t3 = tex2D(ReShade::BackBuffer, uv + px * float2(0, -3)).rgb;
	float3 m2 = (t0 + t1 + t2 + t3) * 0.25;
	float y = Luma(c), y1 = Luma(m1), y2 = Luma(m2);
	float b0 = y - y1, b1 = y1 - y2;
	float add = 0.0;
	if (dk > 0.0)
	{
		float restore = clamp(abs(b1) / (abs(b0) + 0.004), 1.0, 3.0);       // texture weaker than its coarse structure suggests: lift it
		add = clamp(dk * (1.4 * b0 * pow(restore, 0.7) + 0.9 * b1), -0.14, 0.14);
	}
	float3 o = c * gain;
	float yo = Luma(o);
	o *= clamp((yo + add + 1e-3) / (yo + 1e-3), 0.7, 1.4);
	if (dk < 0.0) o = lerp(o, m1 * gain, -dk * 0.6);                        // skin: a little smoothing
	// ---- added texture (follows the scene's movement; fades while the camera moves fast)
	float4 offs = tex2Dlod(sOff, float4(0.5, 0.5, 0.0, 0.0));
	float stab = (1.0 - smoothstep(8.0, 24.0, offs.z));
	float4 cw = tex2D(sAcc, uv);
	if (Texture > 0.001 && stab > 0.01 && (cw.x + cw.y + cw.z + cw.w) > 0.04)
	{
		float sc = BUFFER_HEIGHT / 1080.0;
		float2 p = (vpos.xy + offs.xy) / sc;
		float4 ori = tex2D(sOri, uv);
		float th = 0.5 * atan2(ori.y - 0.5, ori.x - 0.5) + 1.5708;               // along the surface's structure
		float2 T = float2(cos(th), sin(th)), Nn = float2(-T.y, T.x);
		float2 q = float2(dot(p, T), dot(p, Nn));
		float coh = ori.z;
		float tex = 0.0;
		float mx = max(o.r, max(o.g, o.b)), mn = min(o.r, min(o.g, o.b));
		float warm = saturate((o.r - o.b) * 4.0) * smoothstep(0.15, 0.3, (mx - mn) / (mx + 1e-3));
		if (cw.z > 0.04)
		{
			float woodGrain = (Vn(float2(q.x * 0.04, q.y * 0.35)) - 0.5) * 2.0 + (Vn(float2(q.x * 0.09, q.y * 1.1)) - 0.5);
			float woodReal = (tex2Dlod(sDetail, float4(q / 256.0 * 1.3, 0.0, 0.0)).r - 0.5) * 6.5;               // real wood grain photo, laid along the surface direction
			float wood = lerp((Vn(p * 0.3) - 0.5) * 2.0, woodGrain * 0.5 + woodReal * 0.8, coh) + (Hh(floor(p * 0.8)) - 0.5) * 0.3;
			float stone = (tex2Dlod(sDetail, float4(p / 256.0 * 0.9, 0.0, 0.0)).a - 0.5) * 6.5 * 0.7 + (Vn(p * 0.35) - 0.5) * 0.6 + (Hh(floor(p * 0.7)) - 0.5) * 0.4;
			tex += cw.z * lerp(stone * 0.9, wood * 1.1, warm) * 0.10;
		}
		if (cw.x > 0.04)
		{
			float pore = step(0.9, Hh(floor(p * 0.55))) * (-1.0) + (Vn(p * 0.9) - 0.5) * 0.4;
			tex += cw.x * pore * 0.06;
		}
		if (cw.y > 0.04)
		{
			float leaf = (tex2Dlod(sDetail, float4(p / 256.0 * 1.1, 0.0, 0.0)).b - 0.5) * 6.5 * 0.8 + (Vn(p * 0.5) - 0.5) * 0.5;
			tex += cw.y * leaf * 0.07;
		}
		if (cw.w > 0.04)
		{
			float2 cell = floor(p / 70.0);
			float r1 = Hh(cell + 7.1), r2 = Hh(cell + 19.7), r3 = Hh(cell + 3.3);
			float2 ctr = (cell + 0.25 + 0.5 * float2(r2, r3)) * 70.0;
			float dist = length((p - ctr) * float2(1.0, 1.35));
			float smudge = smoothstep(34.0, 10.0, dist) * step(0.5, r1);          // sparse fingerprint-sized patches
			float ridges = sin(dist * 1.5 + 3.0 * Vn(p * 0.06) + r1 * 6.0);
			float spotv = smoothstep(0.03, 0.15, y - y2) * smoothstep(0.45, 0.8, y);
			float foil = (tex2Dlod(sDetail, float4(p / 256.0 * 0.8, 0.0, 0.0)).g - 0.5) * 6.5;                // crinkled-metal micro scratches
			tex += cw.w * (smudge * (ridges * 0.12 * (0.35 + 1.2 * spotv) - 0.03) + foil * 0.035);
		}
		float lf = 1.0 - pow(abs(2.0 * Luma(o) - 1.0), 4.0);                    // less where it is nearly black or white
		o *= 1.0 + tex * Texture * Realism * lf * stab * 1.5;
	}
	// glass: cool tint, a slow reflection streak that moves with the scene, and sparkles where the pane has bright points
	float gv = tex2D(sGlass, uv).r * GlassAmt * Realism;
	if (gv > 0.01)
	{
		float2 gp = (vpos.xy + offs.xy) / (BUFFER_HEIGHT / 1080.0);
		float band = frac((gp.x * 0.6 + gp.y * 0.8) / 260.0 + 0.2 * Vn(gp * 0.004));
		float streak = smoothstep(0.0, 0.08, band) * (1.0 - smoothstep(0.08, 0.2, band)) + 0.5 * smoothstep(0.3, 0.33, band) * (1.0 - smoothstep(0.33, 0.37, band));
		float edge = smoothstep(0.02, 0.12, abs(y - y2));
		float sp = smoothstep(0.03, 0.12, y - y2) * smoothstep(0.5, 0.85, y);
		o = lerp(o, o * float3(0.93, 1.0, 1.08), gv);                                   // cool tint
		o += float3(0.95, 0.98, 1.0) * (streak * 0.10 * stab + edge * 0.05 + sp * 0.25) * gv * (1.0 - 0.5 * y);
	}
	// shine: on glossy and metallic surfaces the bright spots get brighter and whiter, and a little of them spreads to the pixels around
	float gl = tex2D(sAcc, uv).w * Shine * Realism;
	if (gl > 0.001)
	{
		float spot = smoothstep(0.03, 0.15, y - y2) * smoothstep(0.45, 0.8, y);
		float near = saturate((max(max(Luma(t0), Luma(t1)), max(Luma(t2), Luma(t3))) - 0.7) * 4.0) * (1.0 - spot);
		float3 white = lerp(float3(1.0, 1.0, 1.0), normalize(o + 1e-3) * 1.7, 0.25);      // nearly white, a touch of the metal's own colour
		o = lerp(o, white, saturate(spot * 0.55 * gl * 2.0));
		o += white * near * 0.18 * gl * 2.0;
	}
	return saturate(o);
}

technique EpiMaterial
{
	pass SunFind  { VertexShader = PostProcessVS; PixelShader = PS_SunFind; RenderTarget = EpiMatSunCur; }
	pass SunBlend { VertexShader = PostProcessVS; PixelShader = PS_SunBlend; RenderTarget = EpiMatSunAcc; }
	pass SunKeep  { VertexShader = PostProcessVS; PixelShader = PS_SunKeep; RenderTarget = EpiMatSunPrev; }
	pass Luma     { VertexShader = PostProcessVS; PixelShader = PS_Luma; RenderTarget = EpiMatLuma; }
	pass Sad      { VertexShader = PostProcessVS; PixelShader = PS_Sad; RenderTarget = EpiMatSad; }
	pass LumaKeep { VertexShader = PostProcessVS; PixelShader = PS_LumaKeep; RenderTarget = EpiMatLumaPrev; }
	pass Pick     { VertexShader = PostProcessVS; PixelShader = PS_Pick; RenderTarget = EpiMatOff; }
	pass OffKeep  { VertexShader = PostProcessVS; PixelShader = PS_OffKeep; RenderTarget = EpiMatOffPrev; }
	pass Ori      { VertexShader = PostProcessVS; PixelShader = PS_Ori; RenderTarget = EpiMatOri; }
	pass Stat      { VertexShader = PostProcessVS; PixelShader = PS_Stat; RenderTarget = EpiMatStatCur; }
	pass StatBlend { VertexShader = PostProcessVS; PixelShader = PS_StatBlend; RenderTarget = EpiMatStatAcc; }
	pass StatKeep  { VertexShader = PostProcessVS; PixelShader = PS_StatKeep; RenderTarget = EpiMatStatPrev; }
	pass Mat      { VertexShader = PostProcessVS; PixelShader = PS_Mat; RenderTarget = EpiMatCur; }
	pass Blend    { VertexShader = PostProcessVS; PixelShader = PS_Blend; RenderTarget = EpiMatAcc; }
	pass Keep     { VertexShader = PostProcessVS; PixelShader = PS_Keep; RenderTarget = EpiMatPrev; }
	pass Glass    { VertexShader = PostProcessVS; PixelShader = PS_Glass; RenderTarget = EpiMatGlass; }
	pass Gain     { VertexShader = PostProcessVS; PixelShader = PS_Gain; RenderTarget = EpiMatGain; }
	pass Compose  { VertexShader = PostProcessVS; PixelShader = PS_Compose; }
}

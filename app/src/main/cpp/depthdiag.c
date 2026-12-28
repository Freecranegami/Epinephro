// Depth buffer diagnostic (LAS_DEPTHDIAG=1). Nothing is changed in the game: this only watches which depth images the game
// makes, which render passes use them, how many draws each gets and what the pass does with the depth at its end, then
// prints a summary into the log. It answers: could screen-space effects (ambient occlusion, depth fog, depth of field)
// read this game's depth, and what would the layer have to change to get it?
// It is also the depth CAPTURE (LAS_DEPTHCAP=1): the layer keeps the scene's depth (adds the sampled and copy usage to depth images,
// turns "discard at the end of the pass" into "store"), picks the scene depth image each frame from these same counters, copies
// it into an image of its own right after its pass ends, and hands that image to EpiShaders (effects read it as ReShade's depth).
#include <android/log.h>
#include <vulkan/vulkan.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define TAG "vkshim"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

static int g_cap = -1, g_diag = -1, g_half = 0, g_cp_half = 0, g_taa = 0;   /* g_taa: TAA only needs to know which pass is the scene */
int vkshim_dd_on(void) {
    if (g_diag < 0) {
        const char *e = getenv("LAS_DEPTHDIAG"), *c = getenv("LAS_DEPTHCAP");
        g_diag = (e && e[0] == '1') ? 1 : 0; g_cap = (c && c[0] == '1') ? 1 : 0;
        { const char *t = getenv("LAS_TAA"); g_taa = (t && t[0] == '1'); }
        { const char *hh = getenv("LAS_DEPTHHALF"); g_half = (hh && hh[0] == '1'); }
        if (g_diag) LOGI("depthdiag: on");
        if (g_cap) LOGI("depthcap: on (the scene's depth is kept and copied for EpiShaders)");
    }
    return g_diag || g_cap || g_taa;
}
int vkshim_dd_diag(void) { vkshim_dd_on(); return g_diag > 0; }
static int cap_on(void) { vkshim_dd_on(); return g_cap > 0; }
extern void *vkshim_real_proc(const char *);
extern VkPhysicalDevice vkshim_phys_of(VkDevice);

// ---- small tables ----
#define NMAP 2048
typedef struct { uint64_t k[NMAP]; int v[NMAP]; } map_t;
static int map_get(const map_t *m, uint64_t k) {
    if (!k) return -1;
    uint32_t i = (uint32_t)((k * 0x9E3779B97F4A7C15ull) >> 53) & (NMAP - 1);
    for (int p = 0; p < NMAP; p++) {
        uint32_t j = (i + p) & (NMAP - 1);
        if (!m->k[j]) return -1;
        if (m->k[j] == k) return m->v[j];
    }
    return -1;
}
static void map_put(map_t *m, uint64_t k, int v) {
    if (!k) return;
    uint32_t i = (uint32_t)((k * 0x9E3779B97F4A7C15ull) >> 53) & (NMAP - 1);
    for (int p = 0; p < NMAP; p++) {
        uint32_t j = (i + p) & (NMAP - 1);
        if (!m->k[j] || m->k[j] == k) { m->k[j] = k; m->v[j] = v; return; }
    }
}

#define NI 128
typedef struct {
    uint64_t handle;
    uint32_t fmt, w, h, layers, samples, usage, flags;
    // the window since the last summary
    uint64_t passes, draws;
    uint32_t aw, ah;                    // last render area
    uint32_t load, store, sload, sstore, fin;
    float clear; int has_clear;
    int colorN; uint32_t color0;
    int secondary;                      // passes that run secondary command buffers (their draws are not counted here)
    int dynamic;                        // seen through dynamic rendering (no render pass object)
    // capture: what this image did since the last present
    uint64_t fdraws; uint32_t fpasses; int fcolor;
} dd_img;
typedef struct {
    int depth;                          // attachment index of the depth attachment, -1 none
    uint32_t fmt, samples, load, store, sload, sstore, init, fin;
    int colorN; uint32_t color0;
} dd_rp;
#define MAXV 10
typedef struct { int rp; uint64_t views[MAXV]; int n; uint32_t w, h; int imageless; } dd_fb;

static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static dd_img g_img[NI]; static int g_ni;
static dd_rp g_rp[512]; static int g_nrp;
static dd_fb g_fb[2048]; static int g_nfb;
static map_t m_img, m_view, m_rp, m_fb;
static uint64_t g_nodepth_passes, g_nodepth_draws, g_untracked_passes;
static volatile uint64_t g_orphan_draws;
static uint64_t g_frames, g_frames_total;

static int is_depth_fmt(uint32_t f) { return f >= 124 && f <= 130; }
static const char *fmt_name(uint32_t f) {
    switch (f) {
    case 124: return "D16_UNORM"; case 125: return "X8_D24_UNORM"; case 126: return "D32_SFLOAT"; case 127: return "S8_UINT";
    case 128: return "D16_UNORM_S8"; case 129: return "D24_UNORM_S8"; case 130: return "D32_SFLOAT_S8";
    case 37: return "RGBA8_UNORM"; case 43: return "RGBA8_SRGB"; case 44: return "BGRA8_UNORM"; case 50: return "BGRA8_SRGB";
    case 64: return "A2B10G10R10"; case 97: return "RGBA16_SFLOAT"; case 109: return "RGBA32_SFLOAT"; case 122: return "B10G11R11_UFLOAT";
    default: return "fmt?";
    }
}
static const char *load_name(uint32_t o) { return o == 0 ? "LOAD" : o == 1 ? "CLEAR" : o == 2 ? "DONT_CARE" : o == 1000400000u ? "NONE" : "?"; }
static const char *store_name(uint32_t o) { return o == 0 ? "STORE" : o == 1 ? "DONT_CARE" : o == 1000301000u ? "NONE" : "?"; }
static const char *layout_name(uint32_t l) {
    switch (l) {
    case 0: return "UNDEFINED"; case 1: return "GENERAL"; case 2: return "COLOR_ATTACHMENT"; case 3: return "DEPTH_STENCIL_ATTACHMENT";
    case 4: return "DEPTH_STENCIL_READ_ONLY"; case 5: return "SHADER_READ_ONLY"; case 6: return "TRANSFER_SRC"; case 7: return "TRANSFER_DST";
    case 1000117000: return "DEPTH_READ_ONLY_STENCIL_ATT"; case 1000117001: return "DEPTH_ATT_STENCIL_READ_ONLY";
    case 1000241000: return "DEPTH_ATTACHMENT"; case 1000241001: return "DEPTH_READ_ONLY";
    default: return "layout?";
    }
}
static void usage_str(uint32_t u, char *o, size_t n) {
    o[0] = 0;
    if (u & 0x1) strncat(o, "transfer_src ", n - strlen(o) - 1);
    if (u & 0x4) strncat(o, "SAMPLED ", n - strlen(o) - 1);
    if (u & 0x20) strncat(o, "depth_att ", n - strlen(o) - 1);
    if (u & 0x40) strncat(o, "TRANSIENT ", n - strlen(o) - 1);
    if (u & 0x80) strncat(o, "input_att ", n - strlen(o) - 1);
    if (!o[0]) strncat(o, "-", n - 1);
}

static long now_ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000L + t.tv_nsec / 1000000L; }

// ---- creation hooks (called after the real call) ----
void vkshim_dd_image(long info, long pImage, long r) {
    if (!vkshim_dd_on() || r != 0 || !info || !pImage) return;
    const uint32_t *v = (const uint32_t *)info;           // VkImageCreateInfo
    if (v[5] != 1 || !is_depth_fmt(v[6])) return;         // 2D depth formats only
    uint64_t h = *(const uint64_t *)pImage;
    pthread_mutex_lock(&g_mu);
    if (g_ni < NI) {
        dd_img *d = &g_img[g_ni];
        memset(d, 0, sizeof *d);
        d->handle = h; d->flags = v[4]; d->fmt = v[6]; d->w = v[7]; d->h = v[8]; d->layers = v[11]; d->samples = v[12]; d->usage = v[14];
        map_put(&m_img, h, g_ni);
        g_ni++;
    }
    pthread_mutex_unlock(&g_mu);
}

void vkshim_dd_view(long info, long pView, long r) {
    if (!vkshim_dd_on() || r != 0 || !info || !pView) return;
    uint64_t image = *(const uint64_t *)(info + 24), view = *(const uint64_t *)pView;
    pthread_mutex_lock(&g_mu);
    int i = map_get(&m_img, image);
    if (i >= 0) map_put(&m_view, view, i);
    pthread_mutex_unlock(&g_mu);
}

// ver 1: VkRenderPassCreateInfo, ver 2: VkRenderPassCreateInfo2
void vkshim_dd_rp(long info, long pRP, long r, long ver) {
    if (!vkshim_dd_on() || r != 0 || !info || !pRP) return;
    const unsigned char *p = (const unsigned char *)info;
    uint32_t nat = *(const uint32_t *)(p + 20), nsub = *(const uint32_t *)(p + 32);
    const unsigned char *at = *(const unsigned char **)(p + 24), *sub = *(const unsigned char **)(p + 40);
    size_t atsz = ver == 2 ? 56 : 36, subsz = ver == 2 ? 88 : 72;
    if (!at || !sub || !nsub || nat > 32) return;
    dd_rp rp; memset(&rp, 0, sizeof rp); rp.depth = -1;
    // the first subpass that has a depth attachment decides; the colour count and format come from the first subpass
    int color_done = 0;
    for (uint32_t s = 0; s < nsub && s < 8; s++) {
        const unsigned char *sd = sub + s * subsz;
        uint32_t ncol; const unsigned char *pcol, *pdep; size_t refsz;
        if (ver == 2) { ncol = *(const uint32_t *)(sd + 40); pcol = *(const unsigned char **)(sd + 48); pdep = *(const unsigned char **)(sd + 64); refsz = 32; }
        else { ncol = *(const uint32_t *)(sd + 24); pcol = *(const unsigned char **)(sd + 32); pdep = *(const unsigned char **)(sd + 48); refsz = 8; }
        size_t aoff = ver == 2 ? 16 : 0;                   // the attachment index inside a reference
        if (!color_done) {
            rp.colorN = (int)ncol; color_done = 1;
            if (ncol && pcol) {
                uint32_t ci = *(const uint32_t *)(pcol + aoff);
                if (ci < nat) rp.color0 = *(const uint32_t *)(at + ci * atsz + (ver == 2 ? 20 : 4));
            }
            (void)refsz;
        }
        if (pdep && rp.depth < 0) {
            uint32_t di = *(const uint32_t *)(pdep + aoff);
            if (di < nat) rp.depth = (int)di;
        }
    }
    if (rp.depth >= 0) {
        const unsigned char *a = at + (size_t)rp.depth * atsz;
        size_t o = ver == 2 ? 20 : 4;                      // format
        rp.fmt = *(const uint32_t *)(a + o); rp.samples = *(const uint32_t *)(a + o + 4);
        rp.load = *(const uint32_t *)(a + o + 8); rp.store = *(const uint32_t *)(a + o + 12);
        rp.sload = *(const uint32_t *)(a + o + 16); rp.sstore = *(const uint32_t *)(a + o + 20);
        rp.init = *(const uint32_t *)(a + o + 24); rp.fin = *(const uint32_t *)(a + o + 28);
    }
    uint64_t h = *(const uint64_t *)pRP;
    pthread_mutex_lock(&g_mu);
    if (g_nrp < 512) { g_rp[g_nrp] = rp; map_put(&m_rp, h, g_nrp); g_nrp++; }
    pthread_mutex_unlock(&g_mu);
}

void vkshim_dd_fb(long info, long pFB, long r) {
    if (!vkshim_dd_on() || r != 0 || !info || !pFB) return;
    const unsigned char *p = (const unsigned char *)info;   // VkFramebufferCreateInfo
    dd_fb f; memset(&f, 0, sizeof f);
    f.imageless = (*(const uint32_t *)(p + 16) & 1) != 0;
    uint64_t rpH = *(const uint64_t *)(p + 24);
    uint32_t n = *(const uint32_t *)(p + 32);
    const uint64_t *views = *(const uint64_t *const *)(p + 40);
    f.w = *(const uint32_t *)(p + 48); f.h = *(const uint32_t *)(p + 52);
    if (!f.imageless && views) { f.n = n > MAXV ? MAXV : (int)n; for (int i = 0; i < f.n; i++) f.views[i] = views[i]; }
    uint64_t h = *(const uint64_t *)pFB;
    pthread_mutex_lock(&g_mu);
    f.rp = map_get(&m_rp, rpH);
    if (g_nfb < 2048) { g_fb[g_nfb] = f; map_put(&m_fb, h, g_nfb); g_nfb++; }
    pthread_mutex_unlock(&g_mu);
}

// ---- recording: the pass this thread is inside ----
typedef struct { int valid; int img; uint64_t draws; uint32_t aw, ah; uint32_t load, store, sload, sstore, fin; float clear; int has_clear; int colorN; uint32_t color0; int secondary, dynamic; } dd_pass;
static __thread dd_pass tl;
// what the pass that just ended wants copied (set by vkshim_dd_end, used by vkshim_cap_after right after the real end call)
static __thread struct { int want; uint64_t img; uint32_t fmt, w, h, fin; } tcopy;
static volatile int g_chosen = -1;
static volatile int g_lastclear = -1;   // 1 = the scene depth is cleared to 0 (reversed Z), 0 = to 1, -1 = not cleared in view

// VkRenderPassBeginInfo; contents is 1 for secondary command buffers (0 when unknown)
void vkshim_dd_begin(long info, long contents) {
    if (!vkshim_dd_on() || !info) return;
    const unsigned char *p = (const unsigned char *)info;
    uint64_t rpH = *(const uint64_t *)(p + 16), fbH = *(const uint64_t *)(p + 24);
    memset(&tl, 0, sizeof tl);
    tl.valid = 1; tl.img = -1; tl.secondary = contents == 1;
    tl.aw = *(const uint32_t *)(p + 40); tl.ah = *(const uint32_t *)(p + 44);
    uint32_t ncv = *(const uint32_t *)(p + 48);
    const unsigned char *cv = *(const unsigned char *const *)(p + 56);
    pthread_mutex_lock(&g_mu);
    int ri = map_get(&m_rp, rpH), fi = map_get(&m_fb, fbH);
    if (ri >= 0) {
        const dd_rp *rp = &g_rp[ri];
        tl.colorN = rp->colorN; tl.color0 = rp->color0;
        if (rp->depth >= 0) {
            tl.load = rp->load; tl.store = rp->store; tl.sload = rp->sload; tl.sstore = rp->sstore; tl.fin = rp->fin;
            if (fi >= 0 && rp->depth < g_fb[fi].n) tl.img = map_get(&m_view, g_fb[fi].views[rp->depth]);
            if (tl.img < 0) tl.img = -2;                   // a depth pass whose image we did not see being made
            if (rp->load == 1 && cv && (uint32_t)rp->depth < ncv) { tl.clear = *(const float *)(cv + 16 * (size_t)rp->depth); tl.has_clear = 1; }
        }
    }
    pthread_mutex_unlock(&g_mu);
}

// VkRenderingInfo (dynamic rendering). Returns the info to pass on: with the capture on, a copy whose depth attachment is stored.
long vkshim_dd_begin_dyn(long info) {
    if (!vkshim_dd_on() || !info) return info;
    const unsigned char *p = (const unsigned char *)info;
    memset(&tl, 0, sizeof tl);
    tl.valid = 1; tl.img = -1; tl.dynamic = 1;
    tl.aw = *(const uint32_t *)(p + 28); tl.ah = *(const uint32_t *)(p + 32);
    tl.colorN = (int)*(const uint32_t *)(p + 44);
    const unsigned char *d = *(const unsigned char *const *)(p + 56);
    if (!d) return info;
    uint64_t view = *(const uint64_t *)(d + 16);
    tl.fin = *(const uint32_t *)(d + 24);
    tl.load = *(const uint32_t *)(d + 44); tl.store = *(const uint32_t *)(d + 48);
    if (tl.load == 1) { tl.clear = *(const float *)(d + 52); tl.has_clear = 1; }
    pthread_mutex_lock(&g_mu);
    tl.img = map_get(&m_view, view);
    int samples1 = tl.img >= 0 && g_img[tl.img].samples == 1;
    pthread_mutex_unlock(&g_mu);
    if (tl.img < 0) tl.img = -2;
    // only the chosen scene depth needs to be kept: every other pass keeps discarding its depth (that saves memory bandwidth on tile GPUs)
    if (cap_on() && tl.store == 1 && tl.colorN > 0 && samples1 && (g_chosen < 0 || tl.img == g_chosen)) {
        static __thread unsigned char ri[72], di[72];
        memcpy(ri, p, 72); memcpy(di, d, 72);
        *(uint32_t *)(di + 48) = 0;                         // STORE
        *(const unsigned char **)(ri + 56) = di;
        tl.store = 0;
        return (long)ri;
    }
    return info;
}

/* is the pass this thread is beginning the scene's? (for TAA's jitter; passes drawn from secondary buffers can't be moved) */
int vkshim_dd_scene_pass(int *cleared) {
    if (!tl.valid || tl.secondary || tl.img < 0 || tl.img != g_chosen) return 0;
    *cleared = tl.has_clear;
    return 1;
}

void vkshim_dd_draw(void) {
    if (!vkshim_dd_on()) return;
    if (tl.valid) tl.draws++; else __atomic_add_fetch(&g_orphan_draws, 1, __ATOMIC_RELAXED);
}

void vkshim_dd_end(void) {
    if (!vkshim_dd_on() || !tl.valid) return;
    pthread_mutex_lock(&g_mu);
    if (tl.img >= 0 && tl.img < g_ni) {
        dd_img *d = &g_img[tl.img];
        d->passes++; d->draws += tl.draws; d->aw = tl.aw; d->ah = tl.ah;
        d->load = tl.load; d->store = tl.store; d->sload = tl.sload; d->sstore = tl.sstore; d->fin = tl.fin;
        if (tl.has_clear) { d->clear = tl.clear; d->has_clear = 1; }
        d->colorN = tl.colorN; d->color0 = tl.color0;
        if (tl.secondary) d->secondary++;
        if (tl.dynamic) d->dynamic = 1;
        d->fpasses++; d->fdraws += tl.draws; if (tl.colorN > 0) d->fcolor = 1;
        // the chosen scene depth: copy it right after this pass ends (only a pass that kept its depth, and drew something)
        if (g_cap > 0 && tl.img == g_chosen && tl.store == 0 && (tl.draws >= 8 || tl.secondary) && d->samples == 1) {
            tcopy.want = 1; tcopy.img = d->handle; tcopy.fmt = d->fmt; tcopy.w = d->w; tcopy.h = d->h; tcopy.fin = tl.fin;
            g_lastclear = d->has_clear ? (d->clear < 0.5f ? 1 : 0) : -1;
        }
    } else if (tl.img == -2) {
        g_untracked_passes++;
    } else {
        g_nodepth_passes++; g_nodepth_draws += tl.draws;
    }
    pthread_mutex_unlock(&g_mu);
    tl.valid = 0;
}

// ---- the summary ----
static int cmp_draws(const void *a, const void *b) {
    const dd_img *x = *(const dd_img *const *)a, *y = *(const dd_img *const *)b;
    if (x->draws != y->draws) return x->draws < y->draws ? 1 : -1;
    uint64_t ax = (uint64_t)x->w * x->h, ay = (uint64_t)y->w * y->h;
    return ax < ay ? 1 : ax > ay ? -1 : 0;
}

static void summary(long secs) {
    pthread_mutex_lock(&g_mu);
    double fr = g_frames ? (double)g_frames : 1.0;
    dd_img *act[NI]; int na = 0;
    uint32_t sizes[64][2]; int nsz = 0;
    for (int i = 0; i < g_ni; i++) {
        if (g_img[i].passes) act[na++] = &g_img[i];
        int seen = 0;
        for (int k = 0; k < nsz; k++) if (sizes[k][0] == g_img[i].w && sizes[k][1] == g_img[i].h) { seen = 1; break; }
        if (!seen && nsz < 64) { sizes[nsz][0] = g_img[i].w; sizes[nsz][1] = g_img[i].h; nsz++; }
    }
    qsort(act, na, sizeof act[0], cmp_draws);
    LOGI("depthdiag: ---- t=%lds, %llu frames in this window: %d depth images created in total (%d different sizes), %d used by render passes ----",
         secs, (unsigned long long)g_frames, g_ni, nsz, na);
    for (int i = 0; i < na && i < 6; i++) {
        const dd_img *d = act[i];
        char u[96]; usage_str(d->usage, u, sizeof u);
        LOGI("depthdiag: #%d %s %ux%u x%u samples=%u usage=[%s]%s | per frame: passes %.1f draws %.0f%s | depth load=%s store=%s%s | stencil load=%s store=%s | ends in %s | colour: %d x %s | render area %ux%u",
             i + 1, fmt_name(d->fmt), d->w, d->h, d->layers, d->samples, u,
             (d->flags & 0x1) ? " sparse" : "",
             d->passes / fr, d->draws / fr, d->secondary ? " (+secondary command buffers, draws not counted)" : "",
             d->dynamic ? "(dynamic rendering)" : load_name(d->load), d->dynamic ? "(dynamic rendering)" : store_name(d->store),
             d->has_clear ? (d->clear < 0.5f ? " clear=0.0 (reversed Z)" : " clear=1.0 (normal Z)") : "",
             load_name(d->sload), store_name(d->sstore), layout_name(d->fin), d->colorN, fmt_name(d->color0), d->aw, d->ah);
    }
    if (na > 0) {
        const dd_img *d = act[0];
        char adv[400]; adv[0] = 0;
        if (d->samples > 1) strcat(adv, " multisampled (needs a resolve first);");
        if (d->usage & 0x40) strcat(adv, " TRANSIENT (cannot be sampled, may never reach memory);");
        else if (!(d->usage & 0x4)) strcat(adv, " not sampleable yet (the layer would add the SAMPLED usage);");
        else strcat(adv, " the game already samples it (a good sign);");
        if (!d->dynamic) {
            if (d->store == 1) strcat(adv, " the pass discards the depth at its end (the layer would have to change that to STORE: costs bandwidth);");
            else if (d->store == 0) strcat(adv, " the pass keeps the depth (readable after the pass);");
        } else strcat(adv, " dynamic rendering: see its store operation in the game's own code;");
        if (d->secondary) strcat(adv, " draws come from secondary command buffers;");
        LOGI("depthdiag: main candidate: #1 (%s %ux%u):%s", fmt_name(d->fmt), d->w, d->h, adv);
    } else {
        LOGI("depthdiag: no render pass used a depth image we saw created (the game may use its own depth in another way, or the depth was made before the layer started)");
    }
    LOGI("depthdiag: passes without depth: %llu (%llu draws); depth passes on images not seen created: %llu; draws outside any pass (secondary command buffers): %llu",
         (unsigned long long)g_nodepth_passes, (unsigned long long)g_nodepth_draws, (unsigned long long)g_untracked_passes,
         (unsigned long long)g_orphan_draws);
    // start a new window
    for (int i = 0; i < g_ni; i++) { g_img[i].passes = 0; g_img[i].draws = 0; g_img[i].secondary = 0; }
    g_nodepth_passes = g_nodepth_draws = g_untracked_passes = 0; g_orphan_draws = 0; g_frames = 0;
    pthread_mutex_unlock(&g_mu);
}

static void cap_select(void);
void vkshim_dd_present(void) {
    if (!vkshim_dd_on()) return;
    if (g_cap > 0 || g_taa) cap_select();
    if (g_diag <= 0) return;
    static const long marks[] = { 6000, 15000, 40000, 120000 };
    static long t0; static int next;
    long t = now_ms();
    if (!t0) t0 = t;
    __atomic_add_fetch(&g_frames, 1, __ATOMIC_RELAXED);
    g_frames_total++;
    if (next < 4 && t - t0 >= marks[next]) { next++; summary((t - t0) / 1000); }
}


// =====================================================================================================================
// Depth capture
// =====================================================================================================================
static VkDevice g_dev;
static struct { VkImage img; VkDeviceMemory mem; VkImageView view; uint32_t fmt, w, h; } g_cp;   // the copy EpiShaders reads
static volatile unsigned g_gen;            // changes whenever the copy's image changes
static volatile unsigned long g_copyframe; // the frame count at the last copy
static unsigned long g_frameno;
static int g_cap_dead, g_cap_made;

#define PF(T, name) static T name; if (!name) name = (T)vkshim_real_proc(#name)

static int fmt_ok(VkDevice dev, uint32_t fmt, VkFormatFeatureFlags need) {
    static uint32_t seen[8]; static int ok[8]; static int n;
    for (int i = 0; i < n; i++) if (seen[i] == fmt) return ok[i];
    VkPhysicalDevice ph = vkshim_phys_of(dev);
    PFN_vkGetPhysicalDeviceFormatProperties gfp = (PFN_vkGetPhysicalDeviceFormatProperties)vkshim_real_proc("vkGetPhysicalDeviceFormatProperties");
    if (!ph || !gfp) return 0;
    VkFormatProperties fp; gfp(ph, (VkFormat)fmt, &fp);
    int r = (fp.optimalTilingFeatures & need) == need;
    if (n < 8) { seen[n] = fmt; ok[n] = r; n++; }
    return r;
}

// can the format be blitted both ways (needed to shrink the depth while copying it)?
static int blit_ok(VkDevice dev, uint32_t fmt) {
    static uint32_t seen; static int ok = -1;
    if (ok >= 0 && seen == fmt) return ok;
    VkPhysicalDevice ph = vkshim_phys_of(dev);
    PFN_vkGetPhysicalDeviceFormatProperties gfp = (PFN_vkGetPhysicalDeviceFormatProperties)vkshim_real_proc("vkGetPhysicalDeviceFormatProperties");
    ok = 0; seen = fmt;
    if (ph && gfp) { VkFormatProperties fp; gfp(ph, (VkFormat)fmt, &fp);
        VkFormatFeatureFlags need = VK_FORMAT_FEATURE_BLIT_SRC_BIT | VK_FORMAT_FEATURE_BLIT_DST_BIT;
        ok = (fp.optimalTilingFeatures & need) == need; }
    return ok;
}

// vkCreateImage, before: the scene depth must be readable and copyable. Returns the info to pass on.
long vkshim_cap_image(long dev, long info) {
    if (!cap_on() || !info) return info;
    if (!g_dev) g_dev = (VkDevice)dev;
    const uint32_t *v = (const uint32_t *)info;           // VkImageCreateInfo
    if (v[4] & 0x7) return info;                          // sparse
    if (v[5] != 1 || !is_depth_fmt(v[6]) || v[12] != 1 || v[13] != 0) return info;   // 2D, depth format, one sample, optimal tiling
    uint32_t usage = v[14];
    if (!(usage & 0x20)) return info;                     // not a depth attachment
    if ((usage & 0x5) == 0x5 && !(usage & 0x40)) return info;   // already sampleable and copyable, nothing to add
    if (!fmt_ok((VkDevice)dev, v[6], VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT | VK_FORMAT_FEATURE_TRANSFER_SRC_BIT)) return info;
    static __thread uint32_t buf[24];
    memcpy(buf, v, 88);
    buf[14] = (usage | 0x1 | 0x4) & ~0x40u;               // + transfer source, + sampled, - transient
    return (long)buf;
}

// vkCreateRenderPass / 2: a colour pass that discards its (single sample) depth at the end keeps it instead. ver 1 or 2.
long vkshim_cap_rp(long info, long ver) {
    if (!cap_on() || !info) return info;
    const unsigned char *p = (const unsigned char *)info;
    uint32_t nat = *(const uint32_t *)(p + 20), nsub = *(const uint32_t *)(p + 32);
    const unsigned char *at = *(const unsigned char *const *)(p + 24), *sub = *(const unsigned char *const *)(p + 40);
    size_t atsz = ver == 2 ? 56 : 36, subsz = ver == 2 ? 88 : 72, o = ver == 2 ? 20 : 4;
    if (!at || !sub || !nsub || !nat || nat > 32) return info;
    int need = 0;
    for (uint32_t i = 0; i < nat; i++) {
        const unsigned char *a = at + i * atsz;
        if (is_depth_fmt(*(const uint32_t *)(a + o)) && *(const uint32_t *)(a + o + 4) == 1 && *(const uint32_t *)(a + o + 12) == 1) need = 1;
    }
    if (!need) return info;
    int colour = 0;
    for (uint32_t s2 = 0; s2 < nsub && s2 < 8; s2++) {
        const unsigned char *sd = sub + s2 * subsz;
        uint32_t ncol = ver == 2 ? *(const uint32_t *)(sd + 40) : *(const uint32_t *)(sd + 24);
        if (ncol) colour = 1;
    }
    if (!colour) return info;                             // a depth-only pass (a shadow map) already keeps its depth
    static __thread unsigned char rpb[96], atb[32 * 56];
    memcpy(rpb, p, ver == 2 ? 80 : 64);
    memcpy(atb, at, nat * atsz);
    for (uint32_t i = 0; i < nat; i++) {
        unsigned char *a = atb + i * atsz;
        if (is_depth_fmt(*(uint32_t *)(a + o)) && *(uint32_t *)(a + o + 4) == 1 && *(uint32_t *)(a + o + 12) == 1) *(uint32_t *)(a + o + 12) = 0;   // STORE
    }
    *(const unsigned char **)(rpb + 24) = atb;
    return (long)rpb;
}

// once per frame: the scene depth is the depth image of a colour pass, one sample, that did the most drawing (or, when the draws are in
// secondary command buffers and cannot be counted, the biggest picture)
static void cap_select(void) {
    pthread_mutex_lock(&g_mu);
    g_frameno++;
    int best = -1; double bs = 0; int msaa = 0;
    for (int i = 0; i < g_ni; i++) {
        dd_img *d = &g_img[i];
        if (!d->fpasses || !d->fcolor) continue;
        if (d->samples != 1 || d->layers != 1) { msaa = 1; continue; }
        if (d->w < 128 || d->h < 128) continue;
        double sc = (double)d->fdraws + 10.0 * ((double)d->w * d->h / (1280.0 * 720.0));
        if (i == g_chosen) sc *= 1.4;                     // stick with the last choice unless another is clearly better
        if (sc > bs) { bs = sc; best = i; }
    }
    static int logged_msaa, last = -2;
    if (best < 0 && msaa && !logged_msaa) { logged_msaa = 1; LOGI("depthcap: the scene depth is multisampled, not captured (EpiShaders effects that need depth stay off)"); }
    if (best != last) {
        last = best;
        if (best >= 0) { const dd_img *d = &g_img[best]; LOGI("depthcap: scene depth = %s %ux%u (%.0f draws a frame, clear %s)", fmt_name(d->fmt), d->w, d->h, (double)d->fdraws, d->has_clear ? (d->clear < 0.5f ? "0 (reversed Z)" : "1") : "none seen"); }
        else LOGI("depthcap: no scene depth found this frame");
    }
    g_chosen = best;
    for (int i = 0; i < g_ni; i++) { g_img[i].fdraws = 0; g_img[i].fpasses = 0; g_img[i].fcolor = 0; }
    pthread_mutex_unlock(&g_mu);
}

static int cap_make(uint32_t fmt, uint32_t w, uint32_t h) {
    if (g_cp.img && g_cp.fmt == fmt && g_cp.w == w && g_cp.h == h) return 1;
    if (g_cap_dead || !g_dev || g_cap_made >= 4) return 0;
    PF(PFN_vkCreateImage, vkCreateImage); PF(PFN_vkGetImageMemoryRequirements, vkGetImageMemoryRequirements);
    PF(PFN_vkAllocateMemory, vkAllocateMemory); PF(PFN_vkBindImageMemory, vkBindImageMemory); PF(PFN_vkCreateImageView, vkCreateImageView);
    PFN_vkGetPhysicalDeviceMemoryProperties gmp = (PFN_vkGetPhysicalDeviceMemoryProperties)vkshim_real_proc("vkGetPhysicalDeviceMemoryProperties");
    VkPhysicalDevice ph = vkshim_phys_of(g_dev);
    if (!vkCreateImage || !vkGetImageMemoryRequirements || !vkAllocateMemory || !vkBindImageMemory || !vkCreateImageView || !gmp || !ph) { g_cap_dead = 1; LOGI("depthcap: off, missing Vulkan functions"); return 0; }
    if (!fmt_ok(g_dev, fmt, VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT | VK_FORMAT_FEATURE_TRANSFER_DST_BIT)) { g_cap_dead = 1; LOGI("depthcap: off, this GPU cannot sample depth format %u", fmt); return 0; }
    VkImageCreateInfo ci; memset(&ci, 0, sizeof ci);
    ci.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO; ci.imageType = VK_IMAGE_TYPE_2D; ci.format = (VkFormat)fmt;
    int half = g_half && blit_ok(g_dev, fmt);
    ci.extent.width = half ? (w + 1) / 2 : w; ci.extent.height = half ? (h + 1) / 2 : h; ci.extent.depth = 1; ci.mipLevels = 1; ci.arrayLayers = 1; ci.samples = VK_SAMPLE_COUNT_1_BIT;
    ci.tiling = VK_IMAGE_TILING_OPTIMAL; ci.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    ci.sharingMode = VK_SHARING_MODE_EXCLUSIVE; ci.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    VkImage im = 0; VkDeviceMemory mem = 0; VkImageView vw = 0;
    if (vkCreateImage(g_dev, &ci, NULL, &im) != VK_SUCCESS) { g_cap_dead = 1; LOGI("depthcap: off, could not make the depth copy"); return 0; }
    VkMemoryRequirements mr; vkGetImageMemoryRequirements(g_dev, im, &mr);
    VkPhysicalDeviceMemoryProperties mp; gmp(ph, &mp);
    uint32_t ti = 0xFFFFFFFFu;
    for (uint32_t i = 0; i < mp.memoryTypeCount; i++)
        if ((mr.memoryTypeBits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) && !(mp.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_LAZILY_ALLOCATED_BIT)) { ti = i; break; }
    if (ti == 0xFFFFFFFFu) for (uint32_t i = 0; i < 32; i++) if (mr.memoryTypeBits & (1u << i)) { ti = i; break; }
    VkMemoryAllocateInfo ai; memset(&ai, 0, sizeof ai); ai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO; ai.allocationSize = mr.size; ai.memoryTypeIndex = ti;
    if (vkAllocateMemory(g_dev, &ai, NULL, &mem) != VK_SUCCESS || vkBindImageMemory(g_dev, im, mem, 0) != VK_SUCCESS) { g_cap_dead = 1; LOGI("depthcap: off, no memory for the depth copy"); return 0; }
    VkImageViewCreateInfo vi; memset(&vi, 0, sizeof vi);
    vi.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO; vi.image = im; vi.viewType = VK_IMAGE_VIEW_TYPE_2D; vi.format = (VkFormat)fmt;
    vi.subresourceRange.aspectMask = VK_IMAGE_ASPECT_DEPTH_BIT; vi.subresourceRange.levelCount = 1; vi.subresourceRange.layerCount = 1;
    if (vkCreateImageView(g_dev, &vi, NULL, &vw) != VK_SUCCESS) { g_cap_dead = 1; LOGI("depthcap: off, no view of the depth copy"); return 0; }
    // an earlier copy (the game changed its depth size) is left alone: command buffers still in flight may use it
    g_cp.img = im; g_cp.mem = mem; g_cp.view = vw; g_cp.fmt = fmt; g_cp.w = w; g_cp.h = h; g_cp_half = half; g_cap_made++;
    __atomic_add_fetch(&g_gen, 1, __ATOMIC_RELEASE);
    LOGI("depthcap: depth copy made, %ux%u%s, format %s", w, h, half ? " (kept at half size)" : "", fmt_name(fmt));
    return 1;
}

// right after the real vkCmdEndRenderPass / vkCmdEndRendering of the scene pass: copy its depth
void vkshim_cap_after(long cmd) {
    if (!tcopy.want) return;
    tcopy.want = 0;
    if (!cap_on() || g_cap_dead) return;
    uint32_t fin = tcopy.fin;
    if (!(fin == 1 || fin == 3 || fin == 4 || fin == 5)) return;           // layouts we know how to leave the image in
    if (!cap_make(tcopy.fmt, tcopy.w, tcopy.h)) return;
    PF(PFN_vkCmdPipelineBarrier, vkCmdPipelineBarrier); PF(PFN_vkCmdCopyImage, vkCmdCopyImage); PF(PFN_vkCmdBlitImage, vkCmdBlitImage);
    if (!vkCmdPipelineBarrier || !vkCmdCopyImage || (g_cp_half && !vkCmdBlitImage)) return;
    VkImageAspectFlags both = (tcopy.fmt == 128 || tcopy.fmt == 129 || tcopy.fmt == 130) ? (VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT) : VK_IMAGE_ASPECT_DEPTH_BIT;
    VkImageMemoryBarrier b[2]; memset(b, 0, sizeof b);
    for (int i = 0; i < 2; i++) { b[i].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER; b[i].srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED; b[i].dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
                   b[i].subresourceRange.aspectMask = both; b[i].subresourceRange.levelCount = 1; b[i].subresourceRange.layerCount = 1; }
    b[0].image = (VkImage)tcopy.img; b[0].oldLayout = (VkImageLayout)fin; b[0].newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    b[0].srcAccessMask = VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT; b[0].dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
    b[1].image = g_cp.img; b[1].oldLayout = VK_IMAGE_LAYOUT_UNDEFINED; b[1].newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    b[1].srcAccessMask = VK_ACCESS_SHADER_READ_BIT; b[1].dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    vkCmdPipelineBarrier((VkCommandBuffer)cmd, VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 2, b);
    VkImageCopy rg; memset(&rg, 0, sizeof rg);
    rg.srcSubresource.aspectMask = VK_IMAGE_ASPECT_DEPTH_BIT; rg.srcSubresource.layerCount = 1;
    rg.dstSubresource = rg.srcSubresource; rg.extent.width = tcopy.w; rg.extent.height = tcopy.h; rg.extent.depth = 1;
    if (g_cp_half) {
        VkImageBlit bl; memset(&bl, 0, sizeof bl);
        bl.srcSubresource.aspectMask = VK_IMAGE_ASPECT_DEPTH_BIT; bl.srcSubresource.layerCount = 1; bl.dstSubresource = bl.srcSubresource;
        bl.srcOffsets[1].x = (int32_t)tcopy.w; bl.srcOffsets[1].y = (int32_t)tcopy.h; bl.srcOffsets[1].z = 1;
        bl.dstOffsets[1].x = (int32_t)((tcopy.w + 1) / 2); bl.dstOffsets[1].y = (int32_t)((tcopy.h + 1) / 2); bl.dstOffsets[1].z = 1;
        vkCmdBlitImage((VkCommandBuffer)cmd, (VkImage)tcopy.img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, g_cp.img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &bl, VK_FILTER_NEAREST);
    } else
    vkCmdCopyImage((VkCommandBuffer)cmd, (VkImage)tcopy.img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, g_cp.img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &rg);
    b[0].oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL; b[0].newLayout = (VkImageLayout)fin;
    b[0].srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT; b[0].dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
    b[1].oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL; b[1].newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    b[1].srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT; b[1].dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    vkCmdPipelineBarrier((VkCommandBuffer)cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, NULL, 0, NULL, 2, b);
    g_copyframe = g_frameno;
}

// for the effects: the copy's view (0 when there is none or it is stale) and what is known about its depth values.
// info: [0] 1 = reversed Z, 0 = normal, -1 = unknown; [1] 0 (far/near unknown); [2] 1 when valid; [3] 0
unsigned vkshim_cap_state(uint64_t *view, float *info) {
    // the view stays bound while it exists (rebinding is costly); "fresh" says whether this frame's scene was copied recently
    int fresh = cap_on() && g_cp.view && g_frameno - g_copyframe < 6;
    *view = (cap_on() && g_cp.view) ? (uint64_t)g_cp.view : 0;
    info[0] = (float)g_lastclear; info[1] = 0.0f; info[2] = fresh ? 1.0f : 0.0f; info[3] = g_cp_half ? 2.0f : 1.0f;
    return g_gen;
}

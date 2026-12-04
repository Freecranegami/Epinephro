/* Screen recorder, video only. The game's final picture is copied by the GPU into the input surface of a hardware video encoder.
 *
 * The app (Recorder.kt) creates the MediaCodec, hands over its input surface and starts/stops through a small shared file (LAS_REC_CTL,
 * the same way the performance overlay's frame counter works; the game's libraries may hold their own copy of this shim, so a
 * file is the one channel both sides see). At each vkQueuePresentKHR while recording this file:
 *   - acquires an image of a second swapchain, made on the encoder's surface,
 *   - submits one command buffer that blits the picture about to be presented into that image,
 *   - presents it to the encoder, and lets the game's own present wait on the same submit.
 * The game's swapchain images have to allow TRANSFER_SRC: LAS_REC=1 adds that flag when the swapchain is made.
 * Nothing here waits on the encoder: when it has no free buffer the frame is dropped.
 * The encoder stays idle (no cost) until a recording is started. */
#define VK_USE_PLATFORM_ANDROID_KHR
#include <vulkan/vulkan.h>
#include <vulkan/vulkan_android.h>
#include <android/log.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "GuestHost", __VA_ARGS__)
extern void *vkshim_real_proc(const char *name);
extern int vkshim_q_family(VkQueue q, uint32_t *family);
extern VkPhysicalDevice vkshim_phys_of(VkDevice d);
extern VkInstance vkshim_instance(void);

typedef long (*rec_f2)(long, long);

/* ---- the control file (little endian, 4096 bytes) ---- */
typedef struct {
    int32_t magic;          /* 0 */
    volatile int32_t cmd;   /* 4:  written by the app: 1 = start, 2 = stop */
    int64_t win;            /* 8:  ANativeWindow* of the encoder's input surface */
    int32_t w, h, fps;      /* 16, 20, 24: size of the video, frames per second to keep (0 = all) */
    int32_t pad0;           /* 28 */
    volatile int32_t state; /* 32: written here: 0 idle, 1 recording, -1 failed (see msg) */
    volatile int32_t srcw, srch;   /* 36, 40: size of the picture the game presents */
    int32_t pad1;           /* 44 */
    volatile int64_t frames, dropped;   /* 48, 56 */
    char msg[192];          /* 64 */
} Ctl;
static Ctl *g_ctl;
static int g_ctl_state;     /* 0 = not looked at, 1 = being set up, 2 = done */

static void ctl_init(void) {
    if (!__sync_bool_compare_and_swap(&g_ctl_state, 0, 1)) return;
    const char *f = getenv("LAS_REC_CTL");
    if (f && *f) {
        int fd = open(f, O_RDWR);
        if (fd >= 0) {
            void *m = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
            close(fd);
            if (m != MAP_FAILED) { g_ctl = (Ctl *)m; LOGI("recorder: ready (starts from the app)"); }
        }
    }
    g_ctl_state = 2;
}

int vkshim_rec_wanted(void) {
    static int s = -1;
    if (s < 0) { const char *e = getenv("LAS_REC"); s = (e && *e == '1') ? 1 : 0; }
    return s;
}

static void say(const char *m) { if (g_ctl) { strncpy(g_ctl->msg, m, sizeof g_ctl->msg - 1); g_ctl->msg[sizeof g_ctl->msg - 1] = 0; } }

/* ---- the swapchains the game made ---- */
#define MAXS 6
typedef struct { VkSwapchainKHR sc; VkDevice dev; uint32_t w, h; VkFormat fmt; int usable; uint32_t n; VkImage img[16]; int have; } Src;
static Src g_src[MAXS];
static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;

static struct {
    PFN_vkGetInstanceProcAddr Gipa;
    PFN_vkCreateAndroidSurfaceKHR CreateSurf; PFN_vkDestroySurfaceKHR DestroySurf;
    PFN_vkGetPhysicalDeviceSurfaceSupportKHR Support; PFN_vkGetPhysicalDeviceSurfaceCapabilitiesKHR Caps; PFN_vkGetPhysicalDeviceSurfaceFormatsKHR Fmts;
    PFN_vkGetPhysicalDeviceFormatProperties FmtProps;
    PFN_vkCreateSwapchainKHR CreateSc; PFN_vkDestroySwapchainKHR DestroySc; PFN_vkGetSwapchainImagesKHR GetImgs;
    PFN_vkAcquireNextImageKHR Acquire; PFN_vkQueuePresentKHR Present; PFN_vkQueueSubmit Submit; PFN_vkDeviceWaitIdle WaitIdle;
    PFN_vkCreateCommandPool CreatePool; PFN_vkDestroyCommandPool DestroyPool; PFN_vkAllocateCommandBuffers AllocCb; PFN_vkResetCommandBuffer ResetCb;
    PFN_vkBeginCommandBuffer Begin; PFN_vkEndCommandBuffer End; PFN_vkCmdPipelineBarrier Barrier; PFN_vkCmdBlitImage Blit;
    PFN_vkCreateSemaphore CreateSem; PFN_vkDestroySemaphore DestroySem; PFN_vkCreateFence CreateFence; PFN_vkDestroyFence DestroyFence;
    PFN_vkGetFenceStatus FenceStatus; PFN_vkResetFences ResetFences;
} F;
static int g_fn = 0;
static int fn_init(void) {
    if (g_fn) return g_fn > 0;
    const char *missing = NULL;
#define LD(f, n) do { *(void **)&F.f = vkshim_real_proc("vk" n); if (!F.f && !missing) missing = "vk" n; } while (0)
    LD(Gipa, "GetInstanceProcAddr");
    LD(Support, "GetPhysicalDeviceSurfaceSupportKHR"); LD(Caps, "GetPhysicalDeviceSurfaceCapabilitiesKHR"); LD(Fmts, "GetPhysicalDeviceSurfaceFormatsKHR");
    LD(FmtProps, "GetPhysicalDeviceFormatProperties");
    LD(CreateSc, "CreateSwapchainKHR"); LD(DestroySc, "DestroySwapchainKHR"); LD(GetImgs, "GetSwapchainImagesKHR");
    LD(Acquire, "AcquireNextImageKHR"); LD(Present, "QueuePresentKHR"); LD(Submit, "QueueSubmit"); LD(WaitIdle, "DeviceWaitIdle");
    LD(CreatePool, "CreateCommandPool"); LD(DestroyPool, "DestroyCommandPool"); LD(AllocCb, "AllocateCommandBuffers"); LD(ResetCb, "ResetCommandBuffer");
    LD(Begin, "BeginCommandBuffer"); LD(End, "EndCommandBuffer"); LD(Barrier, "CmdPipelineBarrier"); LD(Blit, "CmdBlitImage");
    LD(CreateSem, "CreateSemaphore"); LD(DestroySem, "DestroySemaphore"); LD(CreateFence, "CreateFence"); LD(DestroyFence, "DestroyFence");
    LD(FenceStatus, "GetFenceStatus"); LD(ResetFences, "ResetFences");
#undef LD
    /* the Android surface functions belong to the instance; the shim table may not carry them, so ask for them by instance */
    VkInstance inst = vkshim_instance();
    if (!missing && inst) {
        *(void **)&F.CreateSurf = (void *)F.Gipa(inst, "vkCreateAndroidSurfaceKHR");
        *(void **)&F.DestroySurf = (void *)F.Gipa(inst, "vkDestroySurfaceKHR");
        if (!F.CreateSurf) missing = "vkCreateAndroidSurfaceKHR";
        else if (!F.DestroySurf) missing = "vkDestroySurfaceKHR";
    } else if (!missing) missing = "the instance handle";
    if (missing) { LOGI("recorder: unavailable, missing %s", missing); say("the Vulkan layer lacks a function the recorder needs"); g_fn = -1; return 0; }
    g_fn = 1;
    return 1;
}

/* ---- a recording session ---- */
#define NS 3
static struct {
    int active;
    VkDevice dev; VkPhysicalDevice phys; uint32_t family;
    VkSurfaceKHR surf; VkSwapchainKHR sc; uint32_t nimg; VkImage img[16]; VkFormat fmt;
    VkCommandPool pool; VkCommandBuffer cb[NS]; VkFence fence[NS]; int fence_used[NS];
    VkSemaphore acq[NS], src[NS], rec[NS];
    uint32_t w, h; int fps; int64_t last; uint32_t k;
    Src *from;
    uint64_t frames, dropped; int64_t logAt;
} R;
static int g_want;                 /* a start was asked for and not yet satisfied */
static struct { int64_t win; int w, h, fps; } g_req;

static int64_t now_ns(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return (int64_t)t.tv_sec * 1000000000LL + t.tv_nsec; }

static Src *find_src(VkSwapchainKHR sc) { for (int i = 0; i < MAXS; i++) if (g_src[i].sc == sc && sc) return &g_src[i]; return NULL; }

/* called when the game's (or our full-size) swapchain is made */
void vkshim_rec_swapchain(long device, long sc, uint32_t w, uint32_t h, int fmt, int usable) {
    ctl_init();
    if (!g_ctl || !sc) return;
    pthread_mutex_lock(&g_mu);
    Src *s = find_src((VkSwapchainKHR)sc);
    if (!s) for (int i = 0; i < MAXS; i++) if (!g_src[i].sc) { s = &g_src[i]; break; }
    if (s) { memset(s, 0, sizeof *s); s->sc = (VkSwapchainKHR)sc; s->dev = (VkDevice)device; s->w = w; s->h = h; s->fmt = (VkFormat)fmt; s->usable = usable; }
    pthread_mutex_unlock(&g_mu);
    if (s && usable) { g_ctl->srcw = (int32_t)w; g_ctl->srch = (int32_t)h; }
}

static void teardown(void) {
    if (R.dev && F.WaitIdle) F.WaitIdle(R.dev);
    for (int i = 0; i < NS; i++) {
        if (R.fence[i]) F.DestroyFence(R.dev, R.fence[i], NULL);
        if (R.acq[i]) F.DestroySem(R.dev, R.acq[i], NULL);
        if (R.src[i]) F.DestroySem(R.dev, R.src[i], NULL);
        if (R.rec[i]) F.DestroySem(R.dev, R.rec[i], NULL);
    }
    if (R.pool) F.DestroyPool(R.dev, R.pool, NULL);
    if (R.sc) F.DestroySc(R.dev, R.sc, NULL);
    if (R.surf) F.DestroySurf(vkshim_instance(), R.surf, NULL);
    memset(&R, 0, sizeof R);
}

void vkshim_rec_destroyed(long sc) {
    if (!sc) return;
    pthread_mutex_lock(&g_mu);
    Src *s = find_src((VkSwapchainKHR)sc);
    if (s) { if (R.from == s) R.from = NULL; memset(s, 0, sizeof *s); }
    pthread_mutex_unlock(&g_mu);
}

static void fail(const char *why) {
    LOGI("recorder: stopped, %s", why);
    say(why);
    if (R.active || R.dev) teardown();
    if (g_ctl) g_ctl->state = -1;
    g_want = 0;
}

static int session_start(VkQueue queue, Src *s) {
    memset(&R, 0, sizeof R);
    R.dev = s->dev; R.phys = vkshim_phys_of(s->dev);
    uint32_t fam;
    if (!R.phys || !vkshim_q_family(queue, &fam)) { fail("the game's queue is not known"); return -1; }
    R.family = fam;
    R.w = (uint32_t)g_req.w; R.h = (uint32_t)g_req.h; R.fps = g_req.fps;
    /* read-back check: the picture's format has to be blittable from */
    VkFormatProperties fp; F.FmtProps(R.phys, s->fmt, &fp);
    if (!(fp.optimalTilingFeatures & VK_FORMAT_FEATURE_BLIT_SRC_BIT)) { fail("the game's picture format can't be copied from"); return -1; }
    VkAndroidSurfaceCreateInfoKHR sci = { .sType = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR, .window = (struct ANativeWindow *)(intptr_t)g_req.win };
    if (F.CreateSurf(vkshim_instance(), &sci, NULL, &R.surf) != VK_SUCCESS) { R.surf = VK_NULL_HANDLE; fail("Vulkan could not use the encoder's surface"); return -1; }
    VkBool32 sup = VK_FALSE;
    if (F.Support(R.phys, fam, R.surf, &sup) != VK_SUCCESS || !sup) { fail("the encoder's surface can't be presented to from the game's queue"); return -1; }
    VkSurfaceCapabilitiesKHR caps;
    if (F.Caps(R.phys, R.surf, &caps) != VK_SUCCESS) { fail("the encoder's surface has no capabilities"); return -1; }
    if (!(caps.supportedUsageFlags & VK_IMAGE_USAGE_TRANSFER_DST_BIT)) { fail("the encoder's surface can't be written by a copy"); return -1; }
    /* the same encoding as the source: an sRGB picture goes to an sRGB image, otherwise the blit would change its brightness */
    int srcSrgb = (s->fmt == VK_FORMAT_R8G8B8A8_SRGB || s->fmt == VK_FORMAT_B8G8R8A8_SRGB);
    VkSurfaceFormatKHR fm[32]; uint32_t nf = 32;
    VkResult fr = F.Fmts(R.phys, R.surf, &nf, fm);
    if (fr != VK_SUCCESS && fr != VK_INCOMPLETE) { fail("the encoder's surface lists no formats"); return -1; }
    int pick = -1;
    for (uint32_t i = 0; i < nf && pick < 0; i++) {
        int sr = (fm[i].format == VK_FORMAT_R8G8B8A8_SRGB || fm[i].format == VK_FORMAT_B8G8R8A8_SRGB);
        int un = (fm[i].format == VK_FORMAT_R8G8B8A8_UNORM || fm[i].format == VK_FORMAT_B8G8R8A8_UNORM);
        if ((srcSrgb ? sr : un) && fm[i].colorSpace == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) pick = (int)i;
    }
    if (pick < 0) for (uint32_t i = 0; i < nf && pick < 0; i++)
        if ((fm[i].format == VK_FORMAT_R8G8B8A8_UNORM || fm[i].format == VK_FORMAT_B8G8R8A8_UNORM) && fm[i].colorSpace == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) pick = (int)i;
    if (pick < 0) { fail("no 8-bit format on the encoder's surface"); return -1; }
    R.fmt = fm[pick].format;
    VkSwapchainCreateInfoKHR ci = { .sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR, .surface = R.surf,
        .minImageCount = caps.minImageCount < 3 ? 3 : caps.minImageCount, .imageFormat = R.fmt, .imageColorSpace = fm[pick].colorSpace,
        .imageExtent = { R.w, R.h }, .imageArrayLayers = 1, .imageUsage = VK_IMAGE_USAGE_TRANSFER_DST_BIT,
        .imageSharingMode = VK_SHARING_MODE_EXCLUSIVE, .preTransform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR,
        .compositeAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR, .presentMode = VK_PRESENT_MODE_FIFO_KHR, .clipped = VK_TRUE };
    if (caps.maxImageCount && ci.minImageCount > caps.maxImageCount) ci.minImageCount = caps.maxImageCount;
    if (!(caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)) ci.compositeAlpha = (VkCompositeAlphaFlagBitsKHR)(caps.supportedCompositeAlpha & -caps.supportedCompositeAlpha);
    if (caps.currentExtent.width != 0xFFFFFFFFu && (caps.currentExtent.width != R.w || caps.currentExtent.height != R.h)) {
        LOGI("recorder: the encoder's surface is %ux%u, not %ux%u; using its size", caps.currentExtent.width, caps.currentExtent.height, R.w, R.h);
        ci.imageExtent = caps.currentExtent; R.w = caps.currentExtent.width; R.h = caps.currentExtent.height;
    }
    VkResult cr = F.CreateSc(R.dev, &ci, NULL, &R.sc);
    if (cr != VK_SUCCESS) { R.sc = VK_NULL_HANDLE; char b[80]; snprintf(b, sizeof b, "the encoder's swapchain failed (%d)", (int)cr); fail(b); return -1; }
    if (F.GetImgs(R.dev, R.sc, &R.nimg, NULL) != VK_SUCCESS || R.nimg == 0 || R.nimg > 16 || F.GetImgs(R.dev, R.sc, &R.nimg, R.img) != VK_SUCCESS) { fail("the encoder's swapchain has no usable images"); return -1; }
    VkCommandPoolCreateInfo pci = { .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT, .queueFamilyIndex = fam };
    if (F.CreatePool(R.dev, &pci, NULL, &R.pool) != VK_SUCCESS) { R.pool = VK_NULL_HANDLE; fail("no command pool"); return -1; }
    VkCommandBufferAllocateInfo ai = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, .commandPool = R.pool, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = NS };
    if (F.AllocCb(R.dev, &ai, R.cb) != VK_SUCCESS) { fail("no command buffers"); return -1; }
    VkSemaphoreCreateInfo sm = { .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO };
    VkFenceCreateInfo fc = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    for (int i = 0; i < NS; i++)
        if (F.CreateSem(R.dev, &sm, NULL, &R.acq[i]) || F.CreateSem(R.dev, &sm, NULL, &R.src[i]) || F.CreateSem(R.dev, &sm, NULL, &R.rec[i]) ||
            F.CreateFence(R.dev, &fc, NULL, &R.fence[i])) { fail("no synchronisation objects"); return -1; }
    R.from = s; R.active = 1; R.last = 0; R.k = 0; R.logAt = now_ns();
    g_ctl->state = 1; g_ctl->frames = 0; g_ctl->dropped = 0; say("");
    LOGI("recorder: recording started: %ux%u from the game's %ux%u (format %d -> %d), %d fps, %u encoder images", R.w, R.h, s->w, s->h, (int)s->fmt, (int)R.fmt, R.fps, R.nimg);
    return 0;
}

static void barrier(VkCommandBuffer cb, VkImage im, VkImageLayout from, VkImageLayout to, VkAccessFlags sa, VkAccessFlags da) {
    VkImageMemoryBarrier b = { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .srcAccessMask = sa, .dstAccessMask = da, .oldLayout = from, .newLayout = to,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = im,
        .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } };
    F.Barrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, NULL, 0, NULL, 1, &b);
}

/* Called for every present of the game (from cas.c). Passes straight through unless a recording is on. */
long vkshim_rec_present(long queue, long ppi, rec_f2 real) {
    if (g_ctl_state != 2) ctl_init();
    if (!g_ctl) return real(queue, ppi);
    int cmd = g_ctl->cmd;
    if (cmd == 1) {
        g_ctl->cmd = 0;
        if (R.active) { LOGI("recorder: a new recording was asked for while one was open: closing the old one"); teardown(); }
        { g_req.win = g_ctl->win; g_req.w = g_ctl->w; g_req.h = g_ctl->h; g_req.fps = g_ctl->fps; g_want = 1; g_ctl->state = 0; say(""); }
    } else if (cmd == 2) {
        g_ctl->cmd = 0; g_want = 0;
        if (R.active) { LOGI("recorder: recording stopped (%llu frames, %llu dropped)", (unsigned long long)R.frames, (unsigned long long)R.dropped); teardown(); }
        g_ctl->state = 0;
    }
    if (!g_want && !R.active) return real(queue, ppi);
    const VkPresentInfoKHR *pi = (const VkPresentInfoKHR *)ppi;
    if (!pi || pi->swapchainCount != 1 || pi->waitSemaphoreCount > 8) return real(queue, ppi);
    if (fn_init() == 0) { g_want = 0; g_ctl->state = -1; return real(queue, ppi); }
    pthread_mutex_lock(&g_mu);
    Src *s = find_src(pi->pSwapchains[0]);
    int usable = s && s->usable;
    pthread_mutex_unlock(&g_mu);
    if (!s) return real(queue, ppi);
    if (!usable) {
        if (g_want) { g_want = 0; LOGI("recorder: this swapchain can't be recorded (its images don't allow copying from)"); say("the game's picture can't be read: its swapchain lacks the copy flag"); g_ctl->state = -1; }
        return real(queue, ppi);
    }
    if (g_want && !R.active) { g_want = 0; if (session_start((VkQueue)queue, s) != 0) return real(queue, ppi); }
    if (!R.active || R.from != s) return real(queue, ppi);
    uint32_t idx = pi->pImageIndices[0];
    if (!s->have) {
        uint32_t n = 0;
        if (F.GetImgs(s->dev, s->sc, &n, NULL) != VK_SUCCESS || n == 0 || n > 16 || F.GetImgs(s->dev, s->sc, &n, s->img) != VK_SUCCESS) { fail("the game's images can't be read"); return real(queue, ppi); }
        s->n = n; s->have = 1;
    }
    if (idx >= s->n) return real(queue, ppi);
    /* frame rate: keep the frames that fit the target (a little early is fine) */
    int64_t t = now_ns();
    if (R.fps > 0 && R.last && t - R.last < 1000000000LL / R.fps - 1500000) { R.dropped++; g_ctl->dropped = (int64_t)R.dropped; return real(queue, ppi); }
    uint32_t k = R.k % NS;
    if (R.fence_used[k]) {
        if (F.FenceStatus(R.dev, R.fence[k]) != VK_SUCCESS) { R.dropped++; g_ctl->dropped = (int64_t)R.dropped; return real(queue, ppi); }   /* an earlier copy is still running */
        F.ResetFences(R.dev, 1, &R.fence[k]); R.fence_used[k] = 0;
    }
    uint32_t j = 0;
    VkResult ar = F.Acquire(R.dev, R.sc, 2000000ull, R.acq[k], VK_NULL_HANDLE, &j);
    if (ar != VK_SUCCESS && ar != VK_SUBOPTIMAL_KHR) {
        if (ar == VK_NOT_READY || ar == VK_TIMEOUT) { R.dropped++; g_ctl->dropped = (int64_t)R.dropped; return real(queue, ppi); }      /* the encoder is busy: skip this frame */
        char b[80]; snprintf(b, sizeof b, "the encoder's surface failed (%d)", (int)ar); fail(b); return real(queue, ppi);
    }
    if (j >= R.nimg) { fail("the encoder's image index is out of range"); return real(queue, ppi); }
    VkImage dst = R.img[j];
    VkImage srcIm = s->img[idx];
    VkCommandBuffer cb = R.cb[k];
    F.ResetCb(cb, 0);
    VkCommandBufferBeginInfo bi = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT };
    F.Begin(cb, &bi);
    barrier(cb, srcIm, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
    barrier(cb, dst, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0, VK_ACCESS_TRANSFER_WRITE_BIT);
    VkImageBlit bl = { .srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, .srcOffsets = { { 0, 0, 0 }, { (int32_t)s->w, (int32_t)s->h, 1 } },
                       .dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, .dstOffsets = { { 0, 0, 0 }, { (int32_t)R.w, (int32_t)R.h, 1 } } };
    F.Blit(cb, srcIm, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &bl, VK_FILTER_LINEAR);
    barrier(cb, dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, VK_ACCESS_TRANSFER_WRITE_BIT, 0);
    barrier(cb, srcIm, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_MEMORY_READ_BIT);
    F.End(cb);
    VkSemaphore waits[9]; VkPipelineStageFlags stages[9]; uint32_t nw = 0;
    for (uint32_t i = 0; i < pi->waitSemaphoreCount; i++) { waits[nw] = pi->pWaitSemaphores[i]; stages[nw++] = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT; }
    waits[nw] = R.acq[k]; stages[nw++] = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
    VkSemaphore sigs[2] = { R.src[k], R.rec[k] };
    VkSubmitInfo si = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .waitSemaphoreCount = nw, .pWaitSemaphores = waits, .pWaitDstStageMask = stages,
        .commandBufferCount = 1, .pCommandBuffers = &cb, .signalSemaphoreCount = 2, .pSignalSemaphores = sigs };
    VkResult sr = F.Submit((VkQueue)queue, 1, &si, R.fence[k]);
    if (sr != VK_SUCCESS) {
        char b[80]; snprintf(b, sizeof b, "the copy's submit failed (%d)", (int)sr);
        fail(b); return real(queue, ppi);       /* nothing was consumed: the game's present goes out untouched */
    }
    R.fence_used[k] = 1;
    VkPresentInfoKHR rp = { .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR, .waitSemaphoreCount = 1, .pWaitSemaphores = &R.rec[k], .swapchainCount = 1, .pSwapchains = &R.sc, .pImageIndices = &j };
    VkResult pr = F.Present((VkQueue)queue, &rp);
    R.k++; R.last = t; R.frames++; g_ctl->frames = (int64_t)R.frames;
    if (R.frames == 1 || R.frames == 120) LOGI("recorder: frame %llu sent to the encoder (image %u)", (unsigned long long)R.frames, j);
    if (pr != VK_SUCCESS && pr != VK_SUBOPTIMAL_KHR) {
        char b[80]; snprintf(b, sizeof b, "the encoder's surface refused a frame (%d)", (int)pr);
        VkPresentInfoKHR p3 = *pi; p3.waitSemaphoreCount = 1; p3.pWaitSemaphores = &R.src[k];
        long gr = real(queue, (long)&p3);       /* the game's frame still goes out (it waits for the copy), then the recording ends */
        fail(b);
        return gr;
    }
    VkPresentInfoKHR p2 = *pi;
    p2.waitSemaphoreCount = 1;
    p2.pWaitSemaphores = &R.src[k];
    if (t - R.logAt >= 5000000000LL) { LOGI("recorder: %llu frames sent, %llu dropped", (unsigned long long)R.frames, (unsigned long long)R.dropped); R.logAt = t; }
    return real(queue, (long)&p2);
}

#include <android/log.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include "taa.h"

static const uint32_t vs_spv[] = {
#include "taa_full.inc"
};
static const uint32_t luma_spv[] = {
#include "taa_luma.inc"
};
static const uint32_t motion_spv[] = {
#include "taa_motion.inc"
};
static const uint32_t resolve_spv[] = {
#include "taa_resolve.inc"
};
static const uint32_t sharpen_spv[] = {
#include "taa_sharpen.inc"
};
static const uint32_t down_spv[] = {
#include "taa_down.inc"
};
static const uint32_t refine_spv[] = {
#include "taa_refine.inc"
};
static const uint32_t median_spv[] = {
#include "taa_median.inc"
};

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "vkshim", __VA_ARGS__)
#define MAXN 16
#define JITTERS 8

extern void *vkshim_real_proc(const char *);
extern VkPhysicalDevice vkshim_phys_of(VkDevice);
extern int vkshim_dd_scene_pass(int *cleared);

int vkshim_taa_wanted(void) {
    static int s = -1;
    if (s < 0) { const char *e = getenv("LAS_TAA"); s = e && e[0] == '1'; }
    return s;
}

/* ---- jitter ---- */
static volatile unsigned g_phase;                 /* which of the sub-pixel offsets this frame uses */
static volatile unsigned long g_presents, g_phase_at, g_jittered;
/* Halton (2,3), centred on zero, in pixels */
static const float JX[JITTERS] = { 0.0f, -0.25f, 0.25f, -0.375f, 0.125f, -0.125f, 0.375f, -0.4375f };
static const float JY[JITTERS] = { -0.1667f, 0.1667f, -0.3889f, -0.0556f, 0.2778f, -0.2778f, 0.0556f, 0.3889f };

static __thread struct { long cmd; int have, scene; VkViewport vp; } tv;

static void set_viewport(long cmd, const VkViewport *v) {
    static PFN_vkCmdSetViewport f;
    if (!f) f = (PFN_vkCmdSetViewport)vkshim_real_proc("vkCmdSetViewport");
    if (f) f((VkCommandBuffer)cmd, 0, 1, v);
}

static VkViewport shifted(VkViewport v) {
    unsigned p = g_phase % JITTERS;
    v.x += JX[p]; v.y += JY[p];
    return v;
}

void vkshim_taa_begin(long cmd) {
    if (!vkshim_taa_wanted()) return;
    if (tv.cmd != cmd) { tv.cmd = cmd; tv.have = 0; }
    int cleared = 0;
    tv.scene = vkshim_dd_scene_pass(&cleared);
    if (!tv.scene) return;
    /* one offset per frame: it moves on when the scene's depth is cleared for a new one, so that a depth pre-pass and the
     * colour passes after it line up exactly */
    if (cleared && g_phase_at != g_presents + 1) { g_phase_at = g_presents + 1; g_phase++; }
    g_jittered++;
    if (tv.have) { VkViewport v = shifted(tv.vp); set_viewport(cmd, &v); }
}

void vkshim_taa_end(long cmd) {
    if (!tv.scene || tv.cmd != cmd) return;
    tv.scene = 0;
    if (tv.have) set_viewport(cmd, &tv.vp);       /* what follows (HUD, full-screen passes) is not moved */
}

long vkshim_taa_viewport(long cmd, long first, long count, long p) {
    if (!vkshim_taa_wanted() || !p || (uint32_t)first != 0 || (uint32_t)count < 1) return p;
    if (tv.cmd != cmd) { tv.cmd = cmd; tv.have = 0; tv.scene = 0; }
    tv.vp = *(const VkViewport *)p; tv.have = 1;
    if (!tv.scene || (uint32_t)count > 16) return p;
    static __thread VkViewport out[16];
    for (uint32_t i = 0; i < (uint32_t)count; i++) out[i] = shifted(((const VkViewport *)p)[i]);
    return (long)out;
}

/* ---- the resolve ---- */
#define FUNCS(X) X(CreateImage) X(DestroyImage) X(GetImageMemoryRequirements) X(AllocateMemory) X(FreeMemory) X(BindImageMemory) \
    X(CreateImageView) X(DestroyImageView) X(CreateSampler) X(DestroySampler) X(CreateRenderPass) X(DestroyRenderPass) X(CreateFramebuffer) X(DestroyFramebuffer) \
    X(CreateShaderModule) X(DestroyShaderModule) X(CreateDescriptorSetLayout) X(DestroyDescriptorSetLayout) X(CreatePipelineLayout) X(DestroyPipelineLayout) \
    X(CreateGraphicsPipelines) X(DestroyPipeline) X(CreateDescriptorPool) X(DestroyDescriptorPool) X(AllocateDescriptorSets) X(UpdateDescriptorSets) \
    X(CreateCommandPool) X(DestroyCommandPool) X(AllocateCommandBuffers) X(BeginCommandBuffer) X(EndCommandBuffer) X(CmdPipelineBarrier) X(CmdBeginRenderPass) \
    X(CmdEndRenderPass) X(CmdBindPipeline) X(CmdBindDescriptorSets) X(CmdPushConstants) X(CmdSetViewport) X(CmdSetScissor) X(CmdDraw) X(CmdClearColorImage) \
    X(QueueSubmit) X(QueueWaitIdle)
static struct {
#define X(n) PFN_vk##n n;
    FUNCS(X)
#undef X
} V;

typedef struct { VkImage img; VkDeviceMemory mem; VkImageView view; VkFramebuffer fb; VkExtent2D size; } Tex;

struct vkshim_taa {
    VkDevice dev; uint32_t n; VkExtent2D size;
    int phase, started, dead;
    int better;                                  /* LAS_TAA_MOTION=1: coarse-to-fine motion search, finer vectors */
    unsigned long frames;
    Tex L[2], M[2], H[2];                        /* luma, motion, history: this frame's and the last one's */
    Tex L2[2], L3[2], C, D, F;                   /* Better only: 1/8 and 1/16 luma; coarse, middle and fine vectors */
    VkSampler samp; VkDescriptorSetLayout dsl; VkPipelineLayout pl; VkDescriptorPool dp; VkCommandPool pool;
    VkRenderPass rp[4];                          /* luma, motion, history, the game's image */
    VkPipeline pipe[7];                          /* luma, motion, resolve, sharpen; Better: halve, refine, median */
    VkFramebuffer gfb[MAXN];
    VkDescriptorSet dsL[MAXN], dsM[2], dsR[MAXN][2], dsS[2];
    VkDescriptorSet dsD2[2], dsD3[2], dsC[2], dsD[2], dsF[2], dsMed[2];
    VkCommandBuffer cmd[MAXN][2], init;
};

#define CK(what, call) do { VkResult r_ = (call); if (r_ != VK_SUCCESS) { LOGI("taa: off, %s failed (%d)", what, (int)r_); return 0; } } while (0)

static uint32_t memtype(VkDevice dev, uint32_t bits) {
    PFN_vkGetPhysicalDeviceMemoryProperties gmp = (PFN_vkGetPhysicalDeviceMemoryProperties)vkshim_real_proc("vkGetPhysicalDeviceMemoryProperties");
    VkPhysicalDevice ph = vkshim_phys_of(dev);
    if (gmp && ph) {
        VkPhysicalDeviceMemoryProperties mp; gmp(ph, &mp);
        for (uint32_t i = 0; i < mp.memoryTypeCount; i++)
            if ((bits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) && !(mp.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_LAZILY_ALLOCATED_BIT)) return i;
    }
    for (uint32_t i = 0; i < 32; i++) if (bits & (1u << i)) return i;
    return 0;
}

static int make_tex(vkshim_taa *t, Tex *x, VkFormat f, uint32_t w, uint32_t h, VkRenderPass rp) {
    x->size.width = w; x->size.height = h;
    VkImageCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D, .format = f, .extent = { w, h, 1 }, .mipLevels = 1, .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED };
    CK("create image", V.CreateImage(t->dev, &ci, NULL, &x->img));
    VkMemoryRequirements mr; V.GetImageMemoryRequirements(t->dev, x->img, &mr);
    VkMemoryAllocateInfo ai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = mr.size, .memoryTypeIndex = memtype(t->dev, mr.memoryTypeBits) };
    CK("allocate memory", V.AllocateMemory(t->dev, &ai, NULL, &x->mem));
    CK("bind memory", V.BindImageMemory(t->dev, x->img, x->mem, 0));
    VkImageViewCreateInfo vi = { .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .image = x->img, .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = f,
        .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } };
    CK("create view", V.CreateImageView(t->dev, &vi, NULL, &x->view));
    VkFramebufferCreateInfo fi = { .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO, .renderPass = rp, .attachmentCount = 1, .pAttachments = &x->view, .width = w, .height = h, .layers = 1 };
    CK("create framebuffer", V.CreateFramebuffer(t->dev, &fi, NULL, &x->fb));
    return 1;
}

static int make_pass(vkshim_taa *t, VkRenderPass *rp, VkFormat f, VkImageLayout final) {
    VkAttachmentDescription a = { .format = f, .samples = VK_SAMPLE_COUNT_1_BIT, .loadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE, .storeOp = VK_ATTACHMENT_STORE_OP_STORE,
        .stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE, .stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED, .finalLayout = final };
    VkAttachmentReference ref = { 0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL };
    VkSubpassDescription sub = { .pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS, .colorAttachmentCount = 1, .pColorAttachments = &ref };
    VkSubpassDependency dep[2] = {
        { VK_SUBPASS_EXTERNAL, 0, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
          VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, 0 },
        { 0, VK_SUBPASS_EXTERNAL, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT, 0 } };
    VkRenderPassCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO, .attachmentCount = 1, .pAttachments = &a, .subpassCount = 1, .pSubpasses = &sub,
        .dependencyCount = 2, .pDependencies = dep };
    CK("create render pass", V.CreateRenderPass(t->dev, &ci, NULL, rp));
    return 1;
}

static int make_pipe(vkshim_taa *t, VkShaderModule vs, const uint32_t *spv, size_t size, VkRenderPass rp, VkPipeline *out) {
    VkShaderModuleCreateInfo mc = { .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, .codeSize = size, .pCode = spv };
    VkShaderModule fs;
    CK("create shader", V.CreateShaderModule(t->dev, &mc, NULL, &fs));
    VkPipelineShaderStageCreateInfo st[2] = {
        { .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_VERTEX_BIT, .module = vs, .pName = "main" },
        { .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_FRAGMENT_BIT, .module = fs, .pName = "main" } };
    VkPipelineVertexInputStateCreateInfo vi = { .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO };
    VkPipelineInputAssemblyStateCreateInfo ia = { .sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO, .topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST };
    VkPipelineViewportStateCreateInfo vp = { .sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO, .viewportCount = 1, .scissorCount = 1 };
    VkPipelineRasterizationStateCreateInfo rs = { .sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO, .polygonMode = VK_POLYGON_MODE_FILL,
        .cullMode = VK_CULL_MODE_NONE, .lineWidth = 1.0f };
    VkPipelineMultisampleStateCreateInfo ms = { .sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO, .rasterizationSamples = VK_SAMPLE_COUNT_1_BIT };
    VkPipelineColorBlendAttachmentState ba = { .colorWriteMask = 0xF };
    VkPipelineColorBlendStateCreateInfo bl = { .sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO, .attachmentCount = 1, .pAttachments = &ba };
    VkDynamicState dyn[2] = { VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR };
    VkPipelineDynamicStateCreateInfo ds = { .sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO, .dynamicStateCount = 2, .pDynamicStates = dyn };
    VkGraphicsPipelineCreateInfo gp = { .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO, .stageCount = 2, .pStages = st, .pVertexInputState = &vi,
        .pInputAssemblyState = &ia, .pViewportState = &vp, .pRasterizationState = &rs, .pMultisampleState = &ms, .pColorBlendState = &bl, .pDynamicState = &ds,
        .layout = t->pl, .renderPass = rp };
    VkResult r = V.CreateGraphicsPipelines(t->dev, VK_NULL_HANDLE, 1, &gp, NULL, out);
    V.DestroyShaderModule(t->dev, fs, NULL);
    CK("create pipeline", r);
    return 1;
}

static int make_set(vkshim_taa *t, VkDescriptorSet *ds, VkImageView a, VkImageView b, VkImageView c, VkImageView e) {
    VkDescriptorSetAllocateInfo ai = { .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO, .descriptorPool = t->dp, .descriptorSetCount = 1, .pSetLayouts = &t->dsl };
    CK("allocate descriptors", V.AllocateDescriptorSets(t->dev, &ai, ds));
    const VkImageView v[4] = { a, b, c, e };
    VkDescriptorImageInfo ii[4];
    VkWriteDescriptorSet w[4];
    for (int i = 0; i < 4; i++) {
        ii[i] = (VkDescriptorImageInfo){ t->samp, v[i], VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL };
        w[i] = (VkWriteDescriptorSet){ .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = *ds, .dstBinding = (uint32_t)i,
            .descriptorCount = 1, .descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, .pImageInfo = &ii[i] };
    }
    V.UpdateDescriptorSets(t->dev, 4, w, 0, NULL);
    return 1;
}

static void pass(vkshim_taa *t, VkCommandBuffer cb, VkRenderPass rp, VkPipeline pipe, VkFramebuffer fb, VkExtent2D size, VkDescriptorSet ds, const float *pc) {
    VkRenderPassBeginInfo bi = { .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO, .renderPass = rp, .framebuffer = fb, .renderArea = { { 0, 0 }, size } };
    VkViewport vp = { 0, 0, (float)size.width, (float)size.height, 0, 1 };
    VkRect2D sc = { { 0, 0 }, size };
    V.CmdBeginRenderPass(cb, &bi, VK_SUBPASS_CONTENTS_INLINE);
    V.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe);
    V.CmdSetViewport(cb, 0, 1, &vp);
    V.CmdSetScissor(cb, 0, 1, &sc);
    V.CmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, t->pl, 0, 1, &ds, 0, NULL);
    V.CmdPushConstants(cb, t->pl, VK_SHADER_STAGE_FRAGMENT_BIT, 0, 16, pc);
    V.CmdDraw(cb, 3, 1, 0, 0);
    V.CmdEndRenderPass(cb);
}

static int build(vkshim_taa *t, uint32_t family, VkFormat fmt, const VkImage *img, const VkImageView *view) {
    VkDevice d = t->dev;
    uint32_t w = t->size.width, h = t->size.height;
    uint32_t lw = (w + 3) / 4, lh = (h + 3) / 4;
    const int better = t->better;
    const uint32_t w2 = (lw + 1) / 2, h2 = (lh + 1) / 2, w3 = (w2 + 1) / 2, h3 = (h2 + 1) / 2;
    /* vectors: one per 16 x 16 game pixels, or per 8 x 8 with the Better search */
    const uint32_t mw = better ? (lw + 1) / 2 : (lw + 3) / 4, mh = better ? (lh + 1) / 2 : (lh + 3) / 4;
    /* 10 bits are enough for ordinary swapchain formats; an sRGB one is blended in linear light, which needs more in the darks */
    const int srgb = fmt == VK_FORMAT_R8G8B8A8_SRGB || fmt == VK_FORMAT_B8G8R8A8_SRGB || fmt == VK_FORMAT_A8B8G8R8_SRGB_PACK32;
    const VkFormat hf = srgb ? VK_FORMAT_R16G16B16A16_SFLOAT : VK_FORMAT_A2B10G10R10_UNORM_PACK32;

    VkSamplerCreateInfo si = { .sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO, .magFilter = VK_FILTER_LINEAR, .minFilter = VK_FILTER_LINEAR,
        .addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE, .addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE, .addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE };
    CK("create sampler", V.CreateSampler(d, &si, NULL, &t->samp));
    VkDescriptorSetLayoutBinding b[4];
    for (int i = 0; i < 4; i++) b[i] = (VkDescriptorSetLayoutBinding){ (uint32_t)i, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, VK_SHADER_STAGE_FRAGMENT_BIT, NULL };
    VkDescriptorSetLayoutCreateInfo lc = { .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, .bindingCount = 4, .pBindings = b };
    CK("create set layout", V.CreateDescriptorSetLayout(d, &lc, NULL, &t->dsl));
    VkPushConstantRange pr = { VK_SHADER_STAGE_FRAGMENT_BIT, 0, 16 };
    VkPipelineLayoutCreateInfo plc = { .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO, .setLayoutCount = 1, .pSetLayouts = &t->dsl, .pushConstantRangeCount = 1, .pPushConstantRanges = &pr };
    CK("create pipeline layout", V.CreatePipelineLayout(d, &plc, NULL, &t->pl));

    const VkFormat f[4] = { VK_FORMAT_R8_UNORM, VK_FORMAT_R16G16_SFLOAT, hf, fmt };
    for (int i = 0; i < 4; i++)
        if (!make_pass(t, &t->rp[i], f[i], i == 3 ? VK_IMAGE_LAYOUT_PRESENT_SRC_KHR : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)) return 0;
    VkShaderModuleCreateInfo mc = { .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, .codeSize = sizeof vs_spv, .pCode = vs_spv };
    VkShaderModule vs;
    CK("create vertex shader", V.CreateShaderModule(d, &mc, NULL, &vs));
    int ok = make_pipe(t, vs, luma_spv, sizeof luma_spv, t->rp[0], &t->pipe[0]) && make_pipe(t, vs, motion_spv, sizeof motion_spv, t->rp[1], &t->pipe[1])
          && make_pipe(t, vs, resolve_spv, sizeof resolve_spv, t->rp[2], &t->pipe[2]) && make_pipe(t, vs, sharpen_spv, sizeof sharpen_spv, t->rp[3], &t->pipe[3]);
    if (ok && better) ok = make_pipe(t, vs, down_spv, sizeof down_spv, t->rp[0], &t->pipe[4]) && make_pipe(t, vs, refine_spv, sizeof refine_spv, t->rp[1], &t->pipe[5])
                        && make_pipe(t, vs, median_spv, sizeof median_spv, t->rp[1], &t->pipe[6]);
    V.DestroyShaderModule(d, vs, NULL);
    if (!ok) return 0;
    for (int p = 0; p < 2; p++)
        if (!make_tex(t, &t->L[p], f[0], lw, lh, t->rp[0]) || !make_tex(t, &t->M[p], f[1], mw, mh, t->rp[1]) || !make_tex(t, &t->H[p], hf, w, h, t->rp[2])) return 0;
    if (better) {
        for (int p = 0; p < 2; p++)
            if (!make_tex(t, &t->L2[p], f[0], w2, h2, t->rp[0]) || !make_tex(t, &t->L3[p], f[0], w3, h3, t->rp[0])) return 0;
        if (!make_tex(t, &t->C, f[1], (w3 + 1) / 2, (h3 + 1) / 2, t->rp[1]) || !make_tex(t, &t->D, f[1], (w2 + 1) / 2, (h2 + 1) / 2, t->rp[1]) ||
            !make_tex(t, &t->F, f[1], mw, mh, t->rp[1])) return 0;
    }
    for (uint32_t i = 0; i < t->n; i++) {
        VkFramebufferCreateInfo fi = { .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO, .renderPass = t->rp[3], .attachmentCount = 1, .pAttachments = &view[i], .width = w, .height = h, .layers = 1 };
        CK("create framebuffer", V.CreateFramebuffer(d, &fi, NULL, &t->gfb[i]));
    }

    VkDescriptorPoolSize ps = { VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, (3 * t->n + 16) * 4 };
    VkDescriptorPoolCreateInfo pc_ = { .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO, .maxSets = 3 * t->n + 16, .poolSizeCount = 1, .pPoolSizes = &ps };
    CK("create descriptor pool", V.CreateDescriptorPool(d, &pc_, NULL, &t->dp));
    for (int p = 0; p < 2; p++) {
        if (!make_set(t, &t->dsM[p], t->L[p].view, t->L[1 - p].view, t->M[1 - p].view, t->M[1 - p].view)) return 0;
        if (!make_set(t, &t->dsS[p], t->H[p].view, t->H[p].view, t->H[p].view, t->H[p].view)) return 0;
        if (!better) continue;
        const VkImageView last = t->M[1 - p].view;
        if (!make_set(t, &t->dsD2[p], t->L[p].view, t->L[p].view, t->L[p].view, t->L[p].view) ||
            !make_set(t, &t->dsD3[p], t->L2[p].view, t->L2[p].view, t->L2[p].view, t->L2[p].view) ||
            !make_set(t, &t->dsC[p], t->L3[p].view, t->L3[1 - p].view, last, last) ||
            !make_set(t, &t->dsD[p], t->L2[p].view, t->L2[1 - p].view, t->C.view, last) ||
            !make_set(t, &t->dsF[p], t->L[p].view, t->L[1 - p].view, t->D.view, last) ||
            !make_set(t, &t->dsMed[p], t->F.view, t->F.view, t->F.view, t->F.view)) return 0;
    }
    for (uint32_t i = 0; i < t->n; i++) {
        if (!make_set(t, &t->dsL[i], view[i], view[i], view[i], view[i])) return 0;
        for (int p = 0; p < 2; p++) if (!make_set(t, &t->dsR[i][p], view[i], t->H[1 - p].view, t->M[p].view, t->M[p].view)) return 0;
    }

    VkCommandPoolCreateInfo cp = { .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, .queueFamilyIndex = family };
    CK("create command pool", V.CreateCommandPool(d, &cp, NULL, &t->pool));
    VkCommandBufferAllocateInfo ca = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, .commandPool = t->pool, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 1 };
    CK("allocate command buffer", V.AllocateCommandBuffers(d, &ca, &t->init));
    for (uint32_t i = 0; i < t->n; i++)
        for (int p = 0; p < 2; p++) CK("allocate command buffer", V.AllocateCommandBuffers(d, &ca, &t->cmd[i][p]));

    VkImageSubresourceRange rng = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
    /* once: everything that is read before it is first written starts as zeroes */
    VkCommandBufferBeginInfo bi = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
    CK("begin", V.BeginCommandBuffer(t->init, &bi));
    for (int p = 0; p < 2; p++) {
        const Tex *x[5] = { &t->L[p], &t->M[p], &t->H[p], &t->L2[p], &t->L3[p] };
        for (int k = 0; k < (better ? 5 : 3); k++) {
            VkImageMemoryBarrier m = { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
                .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED, .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = x[k]->img, .subresourceRange = rng };
            V.CmdPipelineBarrier(t->init, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &m);
            VkClearColorValue zero; memset(&zero, 0, sizeof zero);
            V.CmdClearColorImage(t->init, x[k]->img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &zero, 1, &rng);
            m.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT; m.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
            m.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL; m.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
            V.CmdPipelineBarrier(t->init, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, NULL, 0, NULL, 1, &m);
        }
    }
    CK("end", V.EndCommandBuffer(t->init));

    const char *se = getenv("LAS_TAA_SHARP");
    const float sharp = se ? (float)atof(se) : 0.5f;
    for (uint32_t i = 0; i < t->n; i++) {
        for (int p = 0; p < 2; p++) {
            VkCommandBuffer cb = t->cmd[i][p];
            VkCommandBufferBeginInfo ri = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, .flags = VK_COMMAND_BUFFER_USAGE_SIMULTANEOUS_USE_BIT };
            CK("begin", V.BeginCommandBuffer(cb, &ri));
            VkImageMemoryBarrier m = { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT, .dstAccessMask = VK_ACCESS_SHADER_READ_BIT,
                .oldLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, .newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = img[i], .subresourceRange = rng };
            V.CmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0, 0, NULL, 0, NULL, 1, &m);
            const float pl[4] = { 1.0f / w, 1.0f / h, 0, 0 };
            pass(t, cb, t->rp[0], t->pipe[0], t->L[p].fb, t->L[p].size, t->dsL[i], pl);
            if (!better) {
                const float pm[4] = { 1.0f / lw, 1.0f / lh, 1.0f / mw, 1.0f / mh };
                pass(t, cb, t->rp[1], t->pipe[1], t->M[p].fb, t->M[p].size, t->dsM[p], pm);
            } else {
                const float h_1[4] = { 1.0f / lw, 1.0f / lh, 0, 0 };
                pass(t, cb, t->rp[0], t->pipe[4], t->L2[p].fb, t->L2[p].size, t->dsD2[p], h_1);
                const float h_2[4] = { 1.0f / w2, 1.0f / h2, 0, 0 };
                pass(t, cb, t->rp[0], t->pipe[4], t->L3[p].fb, t->L3[p].size, t->dsD3[p], h_2);
                const float mc[4] = { 1.0f / w3, 1.0f / h3, 4, 0 };      /* reaches furthest */
                pass(t, cb, t->rp[1], t->pipe[5], t->C.fb, t->C.size, t->dsC[p], mc);
                const float md[4] = { 1.0f / w2, 1.0f / h2, 1, 0 };
                pass(t, cb, t->rp[1], t->pipe[5], t->D.fb, t->D.size, t->dsD[p], md);
                const float mf[4] = { 1.0f / lw, 1.0f / lh, 1, 1 };
                pass(t, cb, t->rp[1], t->pipe[5], t->F.fb, t->F.size, t->dsF[p], mf);
                const float med[4] = { 1.0f / mw, 1.0f / mh, 0, 0 };
                pass(t, cb, t->rp[1], t->pipe[6], t->M[p].fb, t->M[p].size, t->dsMed[p], med);
            }
            const float pr_[4] = { 1.0f / w, 1.0f / h, (float)w, (float)h };
            pass(t, cb, t->rp[2], t->pipe[2], t->H[p].fb, t->H[p].size, t->dsR[i][p], pr_);
            const float ps_[4] = { 1.0f / w, 1.0f / h, sharp, 0 };
            pass(t, cb, t->rp[3], t->pipe[3], t->gfb[i], t->size, t->dsS[p], ps_);
            CK("end", V.EndCommandBuffer(cb));
        }
    }
    return 1;
}

vkshim_taa *vkshim_taa_create(VkDevice dev, uint32_t family, VkFormat fmt, VkExtent2D size, uint32_t n, const VkImage *img, const VkImageView *view) {
    if (n > MAXN || size.width < 64 || size.height < 64) { LOGI("taa: off, %u images of %ux%u", n, size.width, size.height); return NULL; }
#define X(nm) if (!V.nm) V.nm = (PFN_vk##nm)vkshim_real_proc("vk" #nm); if (!V.nm) { LOGI("taa: off, vk" #nm " missing"); return NULL; }
    FUNCS(X)
#undef X
    vkshim_taa *t = calloc(1, sizeof *t);
    if (!t) return NULL;
    t->dev = dev; t->n = n; t->size = size;
    const char *mq = getenv("LAS_TAA_MOTION");
    t->better = mq && mq[0] == '1';
    if (!build(t, family, fmt, img, view)) { vkshim_taa_destroy(t); return NULL; }
    LOGI("taa: on, %ux%u (format %d), %s motion search", size.width, size.height, (int)fmt, t->better ? "better" : "fast");
    return t;
}

VkCommandBuffer vkshim_taa_frame(vkshim_taa *t, VkQueue q, uint32_t idx) {
    if (!t || t->dead || idx >= t->n) return VK_NULL_HANDLE;
    if (!t->started) {
        VkSubmitInfo si = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &t->init };
        if (V.QueueSubmit(q, 1, &si, VK_NULL_HANDLE) != VK_SUCCESS || V.QueueWaitIdle(q) != VK_SUCCESS) { t->dead = 1; LOGI("taa: off, setup submit failed"); return VK_NULL_HANDLE; }
        t->started = 1;
    }
    g_presents++;
    if (++t->frames == 600) LOGI(g_jittered ? "taa: jitter applied to %lu scene passes so far" : "taa: no jitter (%lu): no scene pass found, only the temporal blend runs", g_jittered);
    t->phase ^= 1;
    return t->cmd[idx][t->phase];
}

void vkshim_taa_destroy(vkshim_taa *t) {
    if (!t) return;
    VkDevice d = t->dev;                          /* the caller has waited for the device */
    if (t->pool) V.DestroyCommandPool(d, t->pool, NULL);
    if (t->dp) V.DestroyDescriptorPool(d, t->dp, NULL);
    for (int i = 0; i < MAXN; i++) if (t->gfb[i]) V.DestroyFramebuffer(d, t->gfb[i], NULL);
    for (int p = 0; p < 2; p++) {
        Tex *x[8] = { &t->L[p], &t->M[p], &t->H[p], &t->L2[p], &t->L3[p], p ? NULL : &t->C, p ? NULL : &t->D, p ? NULL : &t->F };
        for (int k = 0; k < 8; k++) {
            if (!x[k]) continue;
            if (x[k]->fb) V.DestroyFramebuffer(d, x[k]->fb, NULL);
            if (x[k]->view) V.DestroyImageView(d, x[k]->view, NULL);
            if (x[k]->img) V.DestroyImage(d, x[k]->img, NULL);
            if (x[k]->mem) V.FreeMemory(d, x[k]->mem, NULL);
        }
    }
    for (int i = 0; i < 7; i++) if (t->pipe[i]) V.DestroyPipeline(d, t->pipe[i], NULL);
    for (int i = 0; i < 4; i++) {
        if (t->rp[i]) V.DestroyRenderPass(d, t->rp[i], NULL);
    }
    if (t->pl) V.DestroyPipelineLayout(d, t->pl, NULL);
    if (t->dsl) V.DestroyDescriptorSetLayout(d, t->dsl, NULL);
    if (t->samp) V.DestroySampler(d, t->samp, NULL);
    free(t);
}

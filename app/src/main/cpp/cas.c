/* CAS (FidelityFX Contrast Adaptive Sharpening) applied to every frame the game presents.
 *
 * The shim's vkCreateSwapchainKHR / vkQueuePresentKHR / vkDestroySwapchainKHR wrappers call into this file.
 * Per swapchain, on the first present, this file creates: a private copy image, a full-screen pipeline running the
 * CAS fragment shader, and one pre-recorded command buffer per swapchain image. At present time the game's wait
 * semaphores are moved onto one extra submit that does:  swapchain image -> copy into private image ->
 * CAS shader draws private image back into the swapchain image. The present then waits on that submit.
 * Any failure switches CAS off for that swapchain and the frame is presented untouched.
 *
 * CAS algorithm: Copyright (c) 2019 Advanced Micro Devices, Inc., MIT licence (GPUOpen FidelityFX CAS).
 * The shader in cas_spv.h is a GLSL port of its CasFilter (see tools/cas.frag in the repository).
 */
#include <vulkan/vulkan.h>
#include <android/log.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <time.h>
#include "cas_spv.h"
#include "fxaa_spv.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "GuestHost", __VA_ARGS__)
extern void *vkshim_real_proc(const char *name);
#include "pacer.h"
extern int vkshim_sgsr_create(long, long, long, long, long (*)(long, long, long, long, long, long, long, long), long *);
extern int vkshim_sgsr_present(long, long, long (*)(long, long), long *);
extern int vkshim_sgsr_destroy(long, long, long, void (*)(long, long, long, long));
extern long vkshim_sgsr_images(long, long, long, long, long (*)(long, long, long, long));
extern int vkshim_rec_wanted(void);
extern void vkshim_rec_swapchain(long, long, uint32_t, uint32_t, int, int);
extern void vkshim_rec_destroyed(long);
extern long vkshim_rec_present(long, long, long (*)(long, long));
typedef long (*cas_f8)(long, long, long, long, long, long, long, long);
typedef long (*cas_f2)(long, long);
typedef void (*cas_f4v)(long, long, long, long);

#define MAXIMG 8
#define MAXSC 4
#define MAXQ 16
#define MAXDEV 4

static struct {
    PFN_vkCreateImage CreateImage; PFN_vkDestroyImage DestroyImage; PFN_vkGetImageMemoryRequirements GetImageMemoryRequirements;
    PFN_vkAllocateMemory AllocateMemory; PFN_vkFreeMemory FreeMemory; PFN_vkBindImageMemory BindImageMemory;
    PFN_vkCreateImageView CreateImageView; PFN_vkDestroyImageView DestroyImageView;
    PFN_vkCreateSampler CreateSampler; PFN_vkDestroySampler DestroySampler;
    PFN_vkCreateRenderPass CreateRenderPass; PFN_vkDestroyRenderPass DestroyRenderPass;
    PFN_vkCreateFramebuffer CreateFramebuffer; PFN_vkDestroyFramebuffer DestroyFramebuffer;
    PFN_vkCreateShaderModule CreateShaderModule; PFN_vkDestroyShaderModule DestroyShaderModule;
    PFN_vkCreateDescriptorSetLayout CreateDescriptorSetLayout; PFN_vkDestroyDescriptorSetLayout DestroyDescriptorSetLayout;
    PFN_vkCreatePipelineLayout CreatePipelineLayout; PFN_vkDestroyPipelineLayout DestroyPipelineLayout;
    PFN_vkCreateGraphicsPipelines CreateGraphicsPipelines; PFN_vkDestroyPipeline DestroyPipeline;
    PFN_vkCreateDescriptorPool CreateDescriptorPool; PFN_vkDestroyDescriptorPool DestroyDescriptorPool;
    PFN_vkAllocateDescriptorSets AllocateDescriptorSets; PFN_vkUpdateDescriptorSets UpdateDescriptorSets;
    PFN_vkCreateCommandPool CreateCommandPool; PFN_vkDestroyCommandPool DestroyCommandPool;
    PFN_vkAllocateCommandBuffers AllocateCommandBuffers;
    PFN_vkBeginCommandBuffer BeginCommandBuffer; PFN_vkEndCommandBuffer EndCommandBuffer;
    PFN_vkCmdPipelineBarrier CmdPipelineBarrier; PFN_vkCmdCopyImage CmdCopyImage;
    PFN_vkCmdBeginRenderPass CmdBeginRenderPass; PFN_vkCmdEndRenderPass CmdEndRenderPass;
    PFN_vkCmdBindPipeline CmdBindPipeline; PFN_vkCmdBindDescriptorSets CmdBindDescriptorSets;
    PFN_vkCmdPushConstants CmdPushConstants; PFN_vkCmdDraw CmdDraw;
    PFN_vkCreateSemaphore CreateSemaphore; PFN_vkDestroySemaphore DestroySemaphore;
    PFN_vkQueueSubmit QueueSubmit; PFN_vkGetSwapchainImagesKHR GetSwapchainImagesKHR;
    PFN_vkGetPhysicalDeviceMemoryProperties GetPhysicalDeviceMemoryProperties; PFN_vkDeviceWaitIdle DeviceWaitIdle;
} F;
static int g_fn_state = 0;                       /* 0 = not tried, 1 = ready, -1 = a function is missing */

static int cas_fn_init(void) {
    if (g_fn_state) return g_fn_state > 0;
    const char *missing = NULL;
#define LOAD(n) do { F.n = (PFN_vk##n)vkshim_real_proc("vk" #n); if (!F.n && !missing) missing = #n; } while (0)
    LOAD(CreateImage); LOAD(DestroyImage); LOAD(GetImageMemoryRequirements); LOAD(AllocateMemory); LOAD(FreeMemory);
    LOAD(BindImageMemory); LOAD(CreateImageView); LOAD(DestroyImageView); LOAD(CreateSampler); LOAD(DestroySampler);
    LOAD(CreateRenderPass); LOAD(DestroyRenderPass); LOAD(CreateFramebuffer); LOAD(DestroyFramebuffer);
    LOAD(CreateShaderModule); LOAD(DestroyShaderModule); LOAD(CreateDescriptorSetLayout); LOAD(DestroyDescriptorSetLayout);
    LOAD(CreatePipelineLayout); LOAD(DestroyPipelineLayout); LOAD(CreateGraphicsPipelines); LOAD(DestroyPipeline);
    LOAD(CreateDescriptorPool); LOAD(DestroyDescriptorPool); LOAD(AllocateDescriptorSets); LOAD(UpdateDescriptorSets);
    LOAD(CreateCommandPool); LOAD(DestroyCommandPool); LOAD(AllocateCommandBuffers); LOAD(BeginCommandBuffer);
    LOAD(EndCommandBuffer); LOAD(CmdPipelineBarrier); LOAD(CmdCopyImage); LOAD(CmdBeginRenderPass); LOAD(CmdEndRenderPass);
    LOAD(CmdBindPipeline); LOAD(CmdBindDescriptorSets); LOAD(CmdPushConstants); LOAD(CmdDraw); LOAD(CreateSemaphore);
    LOAD(DestroySemaphore); LOAD(QueueSubmit); LOAD(GetSwapchainImagesKHR); LOAD(GetPhysicalDeviceMemoryProperties);
    LOAD(DeviceWaitIdle);
#undef LOAD
    if (missing) { LOGI("cas: off, the driver has no vk%s", missing); g_fn_state = -1; return 0; }
    g_fn_state = 1;
    return 1;
}

/* ---------- tracked handles ---------- */
static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static struct { VkQueue q; uint32_t family; } g_queues[MAXQ];
static int g_nq = 0;
static struct { VkDevice dev; VkPhysicalDevice phys; } g_devs[MAXDEV];
static int g_ndev = 0;

typedef struct {
    int used, ready, failed;
    VkSwapchainKHR sc; VkDevice dev; VkFormat fmt; VkExtent2D ext;
    uint32_t n; VkImage imgs[MAXIMG]; VkImageView views[MAXIMG]; VkFramebuffer fbs[MAXIMG];
    VkCommandBuffer cmds[MAXIMG]; VkSemaphore sems[MAXIMG];
    VkImage priv; VkDeviceMemory pmem; VkImageView pview; VkSampler samp;
    VkRenderPass rp; VkDescriptorSetLayout dsl; VkPipelineLayout pl; VkPipeline pipe;
    VkDescriptorPool dp; VkDescriptorSet ds; VkCommandPool pool; VkShaderModule vs, fs;
    /* FXAA: its own shaders, a linear sampler, and (FXAA followed by CAS) an intermediate image and second pass */
    VkShaderModule fvs, ffs; VkSampler sampL; VkImage mid; VkDeviceMemory midmem; VkImageView midview; VkFramebuffer midfb;
    VkRenderPass rpmid; VkPipeline pipe2; VkDescriptorSet ds2;
    unsigned long presents;
} Cas;
static Cas g_cas[MAXSC];

static int fxaa_on(void) {
    static int s = -1;
    if (s < 0) { const char *e = getenv("LAS_FXAA"); s = (e && *e == '1') ? 1 : 0; }
    return s;
}

static float cas_strength(void) {
    static float s = -2.0f;
    if (s < -1.0f) {
        const char *e = getenv("LAS_CAS");
        s = (e && *e) ? (float)atof(e) : 0.0f;
        if (s < 0.0f) s = 0.0f;
        if (s > 1.0f) s = 1.0f;
    }
    return s;
}

void vkshim_cas_getqueue(long dev, long family, long pq) {
    (void)dev;
    if (!pq) return;
    VkQueue q = *(VkQueue *)pq;
    pthread_mutex_lock(&g_mu);
    for (int i = 0; i < g_nq; i++) if (g_queues[i].q == q) { g_queues[i].family = (uint32_t)family; q = NULL; break; }
    if (q && g_nq < MAXQ) { g_queues[g_nq].q = q; g_queues[g_nq].family = (uint32_t)family; g_nq++; }
    pthread_mutex_unlock(&g_mu);
}
void vkshim_cas_getqueue2(long dev, long pinfo, long pq) {
    if (!pinfo) return;
    /* VkDeviceQueueInfo2: sType@0 pNext@8 flags@16 queueFamilyIndex@20 queueIndex@24 */
    vkshim_cas_getqueue(dev, (long)*(uint32_t *)((char *)pinfo + 20), pq);
}
void vkshim_cas_device(long phys, long dev) {
    pthread_mutex_lock(&g_mu);
    if (g_ndev < MAXDEV) { g_devs[g_ndev].dev = (VkDevice)dev; g_devs[g_ndev].phys = (VkPhysicalDevice)phys; g_ndev++; }
    pthread_mutex_unlock(&g_mu);
}

static int queue_family(VkQueue q, uint32_t *out) {
    int ok = 0;
    pthread_mutex_lock(&g_mu);
    for (int i = 0; i < g_nq; i++) if (g_queues[i].q == q) { *out = g_queues[i].family; ok = 1; break; }
    pthread_mutex_unlock(&g_mu);
    return ok;
}
static VkPhysicalDevice phys_of(VkDevice d) {
    VkPhysicalDevice p = NULL;
    pthread_mutex_lock(&g_mu);
    for (int i = 0; i < g_ndev; i++) if (g_devs[i].dev == d) { p = g_devs[i].phys; break; }
    pthread_mutex_unlock(&g_mu);
    return p;
}
/* used by sgsr.c */
int vkshim_q_family(VkQueue q, uint32_t *family) { return queue_family(q, family); }
VkPhysicalDevice vkshim_phys_of(VkDevice d) { return phys_of(d); }
uint32_t vkshim_first_queue_family(int *ok) {
    uint32_t f = 0; *ok = 0;
    pthread_mutex_lock(&g_mu);
    if (g_nq > 0) { f = g_queues[0].family; *ok = 1; }
    pthread_mutex_unlock(&g_mu);
    return f;
}

static Cas *find(VkSwapchainKHR sc) {
    for (int i = 0; i < MAXSC; i++) if (g_cas[i].used && g_cas[i].sc == sc) return &g_cas[i];
    return NULL;
}

/* ---------- teardown (also used for a half-built state) ---------- */
static void cas_teardown(Cas *c) {
    VkDevice d = c->dev;
    if (c->pool) F.DestroyCommandPool(d, c->pool, NULL);           /* frees its command buffers */
    for (uint32_t i = 0; i < MAXIMG; i++) {
        if (c->sems[i]) F.DestroySemaphore(d, c->sems[i], NULL);
        if (c->fbs[i]) F.DestroyFramebuffer(d, c->fbs[i], NULL);
        if (c->views[i]) F.DestroyImageView(d, c->views[i], NULL);
    }
    if (c->pipe2) F.DestroyPipeline(d, c->pipe2, NULL);
    if (c->midfb) F.DestroyFramebuffer(d, c->midfb, NULL);
    if (c->rpmid) F.DestroyRenderPass(d, c->rpmid, NULL);
    if (c->midview) F.DestroyImageView(d, c->midview, NULL);
    if (c->mid) F.DestroyImage(d, c->mid, NULL);
    if (c->midmem) F.FreeMemory(d, c->midmem, NULL);
    if (c->fvs) F.DestroyShaderModule(d, c->fvs, NULL);
    if (c->ffs) F.DestroyShaderModule(d, c->ffs, NULL);
    if (c->sampL) F.DestroySampler(d, c->sampL, NULL);
    if (c->pipe) F.DestroyPipeline(d, c->pipe, NULL);
    if (c->dp) F.DestroyDescriptorPool(d, c->dp, NULL);
    if (c->pl) F.DestroyPipelineLayout(d, c->pl, NULL);
    if (c->dsl) F.DestroyDescriptorSetLayout(d, c->dsl, NULL);
    if (c->rp) F.DestroyRenderPass(d, c->rp, NULL);
    if (c->vs) F.DestroyShaderModule(d, c->vs, NULL);
    if (c->fs) F.DestroyShaderModule(d, c->fs, NULL);
    if (c->samp) F.DestroySampler(d, c->samp, NULL);
    if (c->pview) F.DestroyImageView(d, c->pview, NULL);
    if (c->priv) F.DestroyImage(d, c->priv, NULL);
    if (c->pmem) F.FreeMemory(d, c->pmem, NULL);
    VkSwapchainKHR sc = c->sc; VkDevice dev = c->dev; VkFormat fmt = c->fmt; VkExtent2D ext = c->ext; int failed = c->failed;
    memset(c, 0, sizeof *c);
    c->used = 1; c->failed = failed; c->sc = sc; c->dev = dev; c->fmt = fmt; c->ext = ext;
}

#define STEP(what, call) do { VkResult r_ = (call); if (r_ != VK_SUCCESS) { \
    LOGI("cas: off for this swapchain, %s failed (%d)", what, (int)r_); c->failed = 1; cas_teardown(c); return; } } while (0)

static uint32_t pick_memtype(VkDevice dev, uint32_t bits) {
    VkPhysicalDevice phys = phys_of(dev);
    if (phys) {
        VkPhysicalDeviceMemoryProperties mp;
        F.GetPhysicalDeviceMemoryProperties(phys, &mp);
        for (uint32_t i = 0; i < mp.memoryTypeCount; i++)
            if ((bits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)) return i;
    }
    for (uint32_t i = 0; i < 32; i++) if (bits & (1u << i)) return i;
    return 0;
}

static VkResult mk_rp(Cas *c, int toRead, VkRenderPass *out) {
    /* toRead: an intermediate target (starts undefined, is read by the next pass); otherwise the swapchain image */
    VkAttachmentDescription ad = { .format = c->fmt, .samples = VK_SAMPLE_COUNT_1_BIT,
        .loadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE, .storeOp = VK_ATTACHMENT_STORE_OP_STORE,
        .stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE, .stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE,
        .initialLayout = toRead ? VK_IMAGE_LAYOUT_UNDEFINED : VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
        .finalLayout = toRead ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_PRESENT_SRC_KHR };
    VkAttachmentReference ar = { 0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL };
    VkSubpassDescription sp = { .pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS, .colorAttachmentCount = 1, .pColorAttachments = &ar };
    VkSubpassDependency dep[2] = {
        { .srcSubpass = VK_SUBPASS_EXTERNAL, .dstSubpass = 0, .srcStageMask = VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
          .dstStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, .srcAccessMask = VK_ACCESS_SHADER_READ_BIT,
          .dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT },
        { .srcSubpass = 0, .dstSubpass = VK_SUBPASS_EXTERNAL, .srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
          .dstStageMask = VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, .srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
          .dstAccessMask = VK_ACCESS_SHADER_READ_BIT } };
    VkRenderPassCreateInfo rpi = { .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO, .attachmentCount = 1, .pAttachments = &ad,
        .subpassCount = 1, .pSubpasses = &sp, .dependencyCount = toRead ? 2u : 0u, .pDependencies = dep };
    return F.CreateRenderPass(c->dev, &rpi, NULL, out);
}

static VkResult mk_pipe(Cas *c, VkShaderModule vs, VkShaderModule fs, VkRenderPass rp, VkPipeline *out) {
    VkPipelineShaderStageCreateInfo st[2] = {
        { .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_VERTEX_BIT, .module = vs, .pName = "main" },
        { .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .stage = VK_SHADER_STAGE_FRAGMENT_BIT, .module = fs, .pName = "main" } };
    VkPipelineVertexInputStateCreateInfo vi = { .sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO };
    VkPipelineInputAssemblyStateCreateInfo ia = { .sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO,
        .topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST };
    VkViewport vp = { 0, 0, (float)c->ext.width, (float)c->ext.height, 0, 1 };
    VkRect2D sc = { { 0, 0 }, c->ext };
    VkPipelineViewportStateCreateInfo vs2 = { .sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO,
        .viewportCount = 1, .pViewports = &vp, .scissorCount = 1, .pScissors = &sc };
    VkPipelineRasterizationStateCreateInfo rs = { .sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO,
        .polygonMode = VK_POLYGON_MODE_FILL, .cullMode = VK_CULL_MODE_NONE, .frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE, .lineWidth = 1.0f };
    VkPipelineMultisampleStateCreateInfo ms = { .sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO,
        .rasterizationSamples = VK_SAMPLE_COUNT_1_BIT };
    VkPipelineColorBlendAttachmentState cba = { .blendEnable = VK_FALSE,
        .colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT | VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT };
    VkPipelineColorBlendStateCreateInfo cb = { .sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO,
        .attachmentCount = 1, .pAttachments = &cba };
    VkGraphicsPipelineCreateInfo gpi = { .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO, .stageCount = 2, .pStages = st,
        .pVertexInputState = &vi, .pInputAssemblyState = &ia, .pViewportState = &vs2, .pRasterizationState = &rs,
        .pMultisampleState = &ms, .pColorBlendState = &cb, .layout = c->pl, .renderPass = rp, .subpass = 0,
        .basePipelineIndex = -1 };
    return F.CreateGraphicsPipelines(c->dev, VK_NULL_HANDLE, 1, &gpi, NULL, out);
}

static void draw_pass(Cas *c, VkCommandBuffer cb, VkRenderPass rp, VkFramebuffer fb, VkPipeline pipe, VkDescriptorSet ds, float *sharp) {
    VkRenderPassBeginInfo rbi = { .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO, .renderPass = rp, .framebuffer = fb,
        .renderArea = { { 0, 0 }, c->ext } };
    F.CmdBeginRenderPass(cb, &rbi, VK_SUBPASS_CONTENTS_INLINE);
    F.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, pipe);
    F.CmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, c->pl, 0, 1, &ds, 0, NULL);
    F.CmdPushConstants(cb, c->pl, VK_SHADER_STAGE_FRAGMENT_BIT, 0, 4, sharp);
    F.CmdDraw(cb, 3, 1, 0, 0);
    F.CmdEndRenderPass(cb);
}

static void cas_setup_impl(Cas *c, VkQueue queue) {
    VkDevice d = c->dev;
    uint32_t family;
    int fx = fxaa_on(), sh = cas_strength() > 0.0f, two = fx && sh;      /* two: FXAA first, then CAS */
    if (!queue_family(queue, &family)) { LOGI("cas: off, the present queue's family is unknown"); c->failed = 1; return; }

    uint32_t n = 0;
    STEP("get swapchain images (count)", F.GetSwapchainImagesKHR(d, c->sc, &n, NULL));
    if (n == 0 || n > MAXIMG) { LOGI("cas: off, %u swapchain images", n); c->failed = 1; return; }
    c->n = n;
    STEP("get swapchain images", F.GetSwapchainImagesKHR(d, c->sc, &n, c->imgs));

    VkImageCreateInfo ici = { .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D, .format = c->fmt,
        .extent = { c->ext.width, c->ext.height, 1 }, .mipLevels = 1, .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_OPTIMAL, .usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED };
    STEP("create image", F.CreateImage(d, &ici, NULL, &c->priv));
    VkMemoryRequirements mr;
    F.GetImageMemoryRequirements(d, c->priv, &mr);
    VkMemoryAllocateInfo mai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = mr.size,
        .memoryTypeIndex = pick_memtype(d, mr.memoryTypeBits) };
    STEP("allocate memory", F.AllocateMemory(d, &mai, NULL, &c->pmem));
    STEP("bind memory", F.BindImageMemory(d, c->priv, c->pmem, 0));
    if (two) {
        ici.usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
        STEP("create intermediate image", F.CreateImage(d, &ici, NULL, &c->mid));
        F.GetImageMemoryRequirements(d, c->mid, &mr);
        mai.allocationSize = mr.size; mai.memoryTypeIndex = pick_memtype(d, mr.memoryTypeBits);
        STEP("allocate intermediate memory", F.AllocateMemory(d, &mai, NULL, &c->midmem));
        STEP("bind intermediate memory", F.BindImageMemory(d, c->mid, c->midmem, 0));
    }

    VkImageSubresourceRange rng = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
    VkImageViewCreateInfo vci = { .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .viewType = VK_IMAGE_VIEW_TYPE_2D,
        .format = c->fmt, .components = { 0, 0, 0, 0 }, .subresourceRange = rng };
    vci.image = c->priv;
    STEP("create private view", F.CreateImageView(d, &vci, NULL, &c->pview));
    if (two) { vci.image = c->mid; STEP("create intermediate view", F.CreateImageView(d, &vci, NULL, &c->midview)); }
    for (uint32_t i = 0; i < n; i++) {
        vci.image = c->imgs[i];
        STEP("create swapchain view", F.CreateImageView(d, &vci, NULL, &c->views[i]));
    }

    VkSamplerCreateInfo sci = { .sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO, .magFilter = VK_FILTER_NEAREST, .minFilter = VK_FILTER_NEAREST,
        .mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST, .addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
        .addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE, .addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE,
        .maxLod = 0.25f, .borderColor = VK_BORDER_COLOR_FLOAT_TRANSPARENT_BLACK };
    STEP("create sampler", F.CreateSampler(d, &sci, NULL, &c->samp));
    if (fx) {
        sci.magFilter = VK_FILTER_LINEAR; sci.minFilter = VK_FILTER_LINEAR;
        STEP("create linear sampler", F.CreateSampler(d, &sci, NULL, &c->sampL));
    }

    STEP("create render pass", mk_rp(c, 0, &c->rp));
    for (uint32_t i = 0; i < n; i++) {
        VkFramebufferCreateInfo fi = { .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO, .renderPass = c->rp, .attachmentCount = 1,
            .pAttachments = &c->views[i], .width = c->ext.width, .height = c->ext.height, .layers = 1 };
        STEP("create framebuffer", F.CreateFramebuffer(d, &fi, NULL, &c->fbs[i]));
    }
    if (two) {
        STEP("create intermediate render pass", mk_rp(c, 1, &c->rpmid));
        VkFramebufferCreateInfo fi = { .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO, .renderPass = c->rpmid, .attachmentCount = 1,
            .pAttachments = &c->midview, .width = c->ext.width, .height = c->ext.height, .layers = 1 };
        STEP("create intermediate framebuffer", F.CreateFramebuffer(d, &fi, NULL, &c->midfb));
    }

    VkDescriptorSetLayoutBinding b = { .binding = 0, .descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
        .descriptorCount = 1, .stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT };
    VkDescriptorSetLayoutCreateInfo dli = { .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, .bindingCount = 1, .pBindings = &b };
    STEP("create descriptor set layout", F.CreateDescriptorSetLayout(d, &dli, NULL, &c->dsl));
    VkPushConstantRange pcr = { VK_SHADER_STAGE_FRAGMENT_BIT, 0, 4 };
    VkPipelineLayoutCreateInfo pli = { .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO, .setLayoutCount = 1, .pSetLayouts = &c->dsl,
        .pushConstantRangeCount = 1, .pPushConstantRanges = &pcr };
    STEP("create pipeline layout", F.CreatePipelineLayout(d, &pli, NULL, &c->pl));
    uint32_t nsets = two ? 2 : 1;
    VkDescriptorPoolSize ps = { VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, nsets };
    VkDescriptorPoolCreateInfo dpi = { .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO, .maxSets = nsets, .poolSizeCount = 1, .pPoolSizes = &ps };
    STEP("create descriptor pool", F.CreateDescriptorPool(d, &dpi, NULL, &c->dp));
    VkDescriptorSetLayout lays[2] = { c->dsl, c->dsl };
    VkDescriptorSet sets[2] = { VK_NULL_HANDLE, VK_NULL_HANDLE };
    VkDescriptorSetAllocateInfo dai = { .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO, .descriptorPool = c->dp,
        .descriptorSetCount = nsets, .pSetLayouts = lays };
    STEP("allocate descriptor sets", F.AllocateDescriptorSets(d, &dai, sets));
    c->ds = sets[0]; c->ds2 = sets[1];
    VkDescriptorImageInfo dii = { fx ? c->sampL : c->samp, c->pview, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL };
    VkWriteDescriptorSet wds = { .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = c->ds, .descriptorCount = 1,
        .descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, .pImageInfo = &dii };
    F.UpdateDescriptorSets(d, 1, &wds, 0, NULL);
    if (two) {
        VkDescriptorImageInfo dii2 = { c->samp, c->midview, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL };
        wds.dstSet = c->ds2; wds.pImageInfo = &dii2;
        F.UpdateDescriptorSets(d, 1, &wds, 0, NULL);
    }

    VkShaderModuleCreateInfo smi = { .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO };
    if (sh) {
        smi.codeSize = sizeof cas_vs_spv; smi.pCode = cas_vs_spv;
        STEP("create vertex shader", F.CreateShaderModule(d, &smi, NULL, &c->vs));
        smi.codeSize = sizeof cas_fs_spv; smi.pCode = cas_fs_spv;
        STEP("create fragment shader", F.CreateShaderModule(d, &smi, NULL, &c->fs));
    }
    if (fx) {
        smi.codeSize = sizeof fxaa_vs_spv; smi.pCode = fxaa_vs_spv;
        STEP("create FXAA vertex shader", F.CreateShaderModule(d, &smi, NULL, &c->fvs));
        smi.codeSize = sizeof fxaa_fs_spv; smi.pCode = fxaa_fs_spv;
        STEP("create FXAA fragment shader", F.CreateShaderModule(d, &smi, NULL, &c->ffs));
    }
    if (two) {
        STEP("create FXAA pipeline", mk_pipe(c, c->fvs, c->ffs, c->rpmid, &c->pipe));
        STEP("create CAS pipeline", mk_pipe(c, c->vs, c->fs, c->rp, &c->pipe2));
    } else if (fx) {
        STEP("create FXAA pipeline", mk_pipe(c, c->fvs, c->ffs, c->rp, &c->pipe));
    } else {
        STEP("create CAS pipeline", mk_pipe(c, c->vs, c->fs, c->rp, &c->pipe));
    }

    VkCommandPoolCreateInfo cpi = { .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, .queueFamilyIndex = family };
    STEP("create command pool", F.CreateCommandPool(d, &cpi, NULL, &c->pool));
    VkCommandBufferAllocateInfo cai = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, .commandPool = c->pool,
        .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = n };
    STEP("allocate command buffers", F.AllocateCommandBuffers(d, &cai, c->cmds));
    VkSemaphoreCreateInfo semi = { .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO };
    for (uint32_t i = 0; i < n; i++) STEP("create semaphore", F.CreateSemaphore(d, &semi, NULL, &c->sems[i]));

    float sharp = cas_strength();
    for (uint32_t i = 0; i < n; i++) {
        VkCommandBuffer cb2 = c->cmds[i];
        VkCommandBufferBeginInfo bi = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
        STEP("begin command buffer", F.BeginCommandBuffer(cb2, &bi));

        /* 1. swapchain image: PRESENT_SRC -> TRANSFER_SRC; private image: discard -> TRANSFER_DST */
        VkImageMemoryBarrier b1[2] = {
            { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT, .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT,
              .oldLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
              .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = c->imgs[i], .subresourceRange = rng },
            { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_SHADER_READ_BIT, .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
              .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED, .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
              .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = c->priv, .subresourceRange = rng } };
        F.CmdPipelineBarrier(cb2, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 2, b1);

        VkImageCopy cp = { .srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, .dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
            .extent = { c->ext.width, c->ext.height, 1 } };
        F.CmdCopyImage(cb2, c->imgs[i], VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, c->priv, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &cp);

        /* 2. private image -> shader read; swapchain image -> colour attachment */
        VkImageMemoryBarrier b2[2] = {
            { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .dstAccessMask = VK_ACCESS_SHADER_READ_BIT,
              .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, .newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
              .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = c->priv, .subresourceRange = rng },
            { .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT, .dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
              .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, .newLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
              .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = c->imgs[i], .subresourceRange = rng } };
        F.CmdPipelineBarrier(cb2, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
            0, 0, NULL, 0, NULL, 2, b2);

        /* 3. the filter(s): private image -> [intermediate image ->] swapchain image */
        if (two) {
            draw_pass(c, cb2, c->rpmid, c->midfb, c->pipe, c->ds, &sharp);
            draw_pass(c, cb2, c->rp, c->fbs[i], c->pipe2, c->ds2, &sharp);
        } else {
            draw_pass(c, cb2, c->rp, c->fbs[i], c->pipe, c->ds, &sharp);
        }
        STEP("end command buffer", F.EndCommandBuffer(cb2));
    }
    c->ready = 1;
    LOGI("cas: ready: %u images, format %d, %ux%u, %s%s strength %.2f", n, (int)c->fmt, c->ext.width, c->ext.height,
         fx ? "FXAA" : "", two ? " + CAS" : (sh ? "CAS" : ""), sharp);
}

/* The game's present thread has a small stack and creating the pipeline runs the driver's shader compiler,
 * which needs a lot of it (the first test crashed there with a stack overflow). So setup runs on its own thread. */
struct setup_arg { Cas *c; VkQueue q; };
static void *setup_thread(void *p) { struct setup_arg *a = p; cas_setup_impl(a->c, a->q); return NULL; }
static void cas_setup(Cas *c, VkQueue queue) {
    struct setup_arg a = { c, queue };
    pthread_attr_t at; pthread_t t;
    pthread_attr_init(&at);
    pthread_attr_setstacksize(&at, 4u << 20);
    if (pthread_create(&t, &at, setup_thread, &a) != 0) {
        LOGI("cas: off, couldn't start the setup thread");
        c->failed = 1; pthread_attr_destroy(&at); return;
    }
    pthread_join(t, NULL);
    pthread_attr_destroy(&at);
}

/* ---------- custom resolution: what the game is told the surface size is ---------- */
typedef long (*cas_f3)(long, long, long);
extern int vkshim_sgsr_enabled(void);
static void res_apply(VkSurfaceCapabilitiesKHR *c) {
    /* A rotated screen (the usual state of a landscape game): OpenGL ES through ANGLE then builds a swapchain pre-rotated to the
     * screen's native orientation, which the effects/upscalers can't work on. While the layer takes over the swapchain, tell the
     * game the surface is not rotated; the system turns the finished picture, as it does for any Vulkan game. */
    if (c->currentTransform != VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR && vkshim_sgsr_enabled()) {
        static int said = 0;
        if (!said) { said = 1; LOGI("surface: transform 0x%x hidden from the game (reported as not rotated)", (unsigned)c->currentTransform); }
        c->currentTransform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
        c->supportedTransforms |= VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
    }
    const char *sw = getenv("LAS_RES_W"), *sh = getenv("LAS_RES_H");
    int w = sw ? atoi(sw) : 0, h = sh ? atoi(sh) : 0;
    if (w <= 0 || h <= 0 || c->currentExtent.width == 0xFFFFFFFFu) return;
    static int logged = 0;
    if (!logged) { logged = 1; LOGI("resolution: surface size %ux%u reported to the game as %dx%d", c->currentExtent.width, c->currentExtent.height, w, h); }
    c->currentExtent.width = (uint32_t)w; c->currentExtent.height = (uint32_t)h;
    if (c->minImageExtent.width > (uint32_t)w) c->minImageExtent.width = (uint32_t)w;
    if (c->minImageExtent.height > (uint32_t)h) c->minImageExtent.height = (uint32_t)h;
    if (c->maxImageExtent.width < (uint32_t)w) c->maxImageExtent.width = (uint32_t)w;
    if (c->maxImageExtent.height < (uint32_t)h) c->maxImageExtent.height = (uint32_t)h;
}
long vkshim_res_caps(long phys, long surf, long pcaps, cas_f3 real) {
    long r = real(phys, surf, pcaps);
    if (r == VK_SUCCESS && pcaps) res_apply((VkSurfaceCapabilitiesKHR *)pcaps);
    return r;
}
long vkshim_res_caps2(long phys, long pinfo, long pcaps, cas_f3 real) {
    long r = real(phys, pinfo, pcaps);
    if (r == VK_SUCCESS && pcaps) res_apply(&((VkSurfaceCapabilities2KHR *)pcaps)->surfaceCapabilities);
    return r;
}

/* ---------- entry points called from the generated shim ---------- */
long vkshim_cas_create(long device, long pci, long palloc, long psc, cas_f8 real) {
    /* An opaque swapchain: with INHERIT or a blended mode the picture's alpha reaches the compositor, and the phone's recents
     * screenshot of the game then looks see-through. A game never needs its picture blended with what is behind the window. */
    VkSwapchainCreateInfoKHR opq;
    const long pciOrig = pci; int recUsage = 0;
    if (pci) {
        opq = *(const VkSwapchainCreateInfoKHR *)pci;
        if (opq.compositeAlpha != VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR) {
            static int said = 0;
            if (!said) { said = 1; LOGI("swapchain: composite alpha %d changed to opaque", (int)opq.compositeAlpha); }
            opq.compositeAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
            pci = (long)&opq;
        }
        /* the recorder copies the picture out of the swapchain's images: they must allow it (only when recording is switched on for this game) */
        if (vkshim_rec_wanted() && !(opq.imageUsage & VK_IMAGE_USAGE_TRANSFER_SRC_BIT)) { opq.imageUsage |= VK_IMAGE_USAGE_TRANSFER_SRC_BIT; pci = (long)&opq; recUsage = 1; }
    }
    vkshim_pace_flush();             /* nothing may still be presenting to a swapchain this one replaces */
    { long sr; if (vkshim_sgsr_create(device, pci, palloc, psc, real, &sr)) return sr; }
    if ((cas_strength() <= 0.0f && !fxaa_on()) || !pci || !psc || !cas_fn_init()) {
        long used = pci;
        long r0 = real(device, pci, palloc, psc, 0, 0, 0, 0);
        if (r0 != VK_SUCCESS && recUsage) { recUsage = 0; used = pciOrig; LOGI("recorder: the swapchain refused the copy flag (%d); this game can't be recorded", (int)r0); r0 = real(device, pciOrig, palloc, psc, 0, 0, 0, 0); }
        if (r0 == VK_SUCCESS && used && psc) { const VkSwapchainCreateInfoKHR *c0 = (const VkSwapchainCreateInfoKHR *)used;
            vkshim_rec_swapchain(device, (long)*(VkSwapchainKHR *)psc, c0->imageExtent.width, c0->imageExtent.height, (int)c0->imageFormat,
                                 (c0->imageUsage & VK_IMAGE_USAGE_TRANSFER_SRC_BIT) != 0); }
        return r0;
    }
    VkSwapchainCreateInfoKHR ci = *(const VkSwapchainCreateInfoKHR *)pci;
    int slot = -1;
    pthread_mutex_lock(&g_mu);
    for (int i = 0; i < MAXSC; i++) if (!g_cas[i].used) { slot = i; break; }
    pthread_mutex_unlock(&g_mu);
    if (slot < 0 || ci.imageArrayLayers != 1 || (ci.flags & VK_SWAPCHAIN_CREATE_PROTECTED_BIT_KHR))
        return real(device, pci, palloc, psc, 0, 0, 0, 0);
    /* the copy needs to read the images and the CAS pass draws into them */
    ci.imageUsage |= VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
    long r = real(device, (long)&ci, palloc, psc, 0, 0, 0, 0);
    if (r != VK_SUCCESS) {
        LOGI("cas: swapchain with extra usage flags failed (%d), creating it untouched", (int)r);
        return real(device, pci, palloc, psc, 0, 0, 0, 0);
    }
    Cas *c = &g_cas[slot];
    memset(c, 0, sizeof *c);
    c->used = 1; c->sc = *(VkSwapchainKHR *)psc; c->dev = (VkDevice)device; c->fmt = ci.imageFormat; c->ext = ci.imageExtent;
    vkshim_rec_swapchain(device, (long)c->sc, ci.imageExtent.width, ci.imageExtent.height, (int)ci.imageFormat, 1);    /* CAS's own flags already include the copy flag */
    LOGI("cas: swapchain created: format %d, %ux%u, min images %u (setup happens at the first present)",
         (int)ci.imageFormat, ci.imageExtent.width, ci.imageExtent.height, ci.minImageCount);
    return r;
}

/* Frame pacing: LAS_PACE_FPS = target frames per second (0 = off). Every present is held until the next slot of a fixed timeline
 * (sleep for most of the wait, spin for the last 0.6 ms), so frames leave evenly spaced. The timeline is absolute, so it does not
 * drift; if the game falls more than one slot behind, the timeline restarts from now instead of rushing to catch up. */
static int64_t pace_now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return (int64_t)t.tv_sec * 1000000000LL + t.tv_nsec; }
static void pace_frame(void) {
    static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
    static int fps = -1; static int64_t next, step, last, logAt, worst, sum; static int cnt, late;
    if (fps < 0) { const char *e = getenv("LAS_PACE_FPS"); fps = e ? atoi(e) : 0; if (fps < 0 || fps > 240) fps = 0; step = fps > 0 ? 1000000000LL / fps : 0;
                   if (fps) LOGI("pace: frame limiter on, %d fps (%.2f ms per frame)", fps, step / 1e6); }
    if (!fps) return;
    pthread_mutex_lock(&mu);
    int64_t now = pace_now();
    if (!next) { next = now; logAt = now; }
    if (now > next + step) { next = now; late++; }               /* the game missed a slot: restart the timeline */
    int64_t target = next;
    next += step;
    pthread_mutex_unlock(&mu);
    if (target > now) {
        int64_t coarse = target - 600000;
        if (coarse > now) { struct timespec ts = { coarse / 1000000000LL, coarse % 1000000000LL }; clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, NULL); }
        while (pace_now() < target) { }
    }
    now = pace_now();
    pthread_mutex_lock(&mu);
    if (last) { int64_t d = now - last; sum += d; cnt++; if (d > worst) worst = d; }
    last = now;
    if (now - logAt >= 5000000000LL && cnt) {
        LOGI("pace: %d frames in %.1f s, average %.2f ms, worst %.2f ms, %d missed slots (target %.2f ms)", cnt, (now - logAt) / 1e9, sum / 1e6 / cnt, worst / 1e6, late, step / 1e6);
        logAt = now; sum = 0; cnt = 0; worst = 0; late = 0;
    }
    pthread_mutex_unlock(&mu);
}

static cas_f2 g_real_present;
static long rec_wrap(long queue, long ppi) {
    vkshim_pace_lock();
    long r = vkshim_rec_present(queue, ppi, g_real_present);
    vkshim_pace_unlock();
    return r;
}

long vkshim_cas_present(long queue, long ppi, cas_f2 real0) {
    g_real_present = real0;
    cas_f2 real = rec_wrap;          /* every present of the game goes through the recorder's check (a plain pass-through when not recording) */
    pace_frame();
    { long sr; if (vkshim_sgsr_present(queue, ppi, real, &sr)) return sr; }
    const VkPresentInfoKHR *pi = (const VkPresentInfoKHR *)ppi;
    if (pi && pi->swapchainCount == 1 && pi->waitSemaphoreCount <= 8 && cas_fn_init()) {
        Cas *c = find(pi->pSwapchains[0]);
        if (c && !c->failed) {
            if (!c->ready) cas_setup(c, (VkQueue)queue);
            uint32_t idx = pi->pImageIndices[0];
            if (c->ready && idx < c->n) {
                VkPipelineStageFlags stages[8];
                for (int i = 0; i < 8; i++) stages[i] = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
                VkSubmitInfo si = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .waitSemaphoreCount = pi->waitSemaphoreCount,
                    .pWaitSemaphores = pi->pWaitSemaphores, .pWaitDstStageMask = stages, .commandBufferCount = 1,
                    .pCommandBuffers = &c->cmds[idx], .signalSemaphoreCount = 1, .pSignalSemaphores = &c->sems[idx] };
                vkshim_pace_lock();
                VkResult sr = F.QueueSubmit((VkQueue)queue, 1, &si, VK_NULL_HANDLE);
                vkshim_pace_unlock();
                if (sr == VK_SUCCESS) {
                    VkPresentInfoKHR p2 = *pi;
                    p2.waitSemaphoreCount = 1;
                    p2.pWaitSemaphores = &c->sems[idx];
                    unsigned long k = ++c->presents;
                    if (k == 1 || k == 2 || k == 300) LOGI("cas: frame %lu sharpened (image %u)", k, idx);
                    return real(queue, (long)&p2);
                }
                LOGI("cas: off, the extra submit failed (%d)", (int)sr);
                c->failed = 1;      /* resources stay allocated until the swapchain is destroyed */
            }
        }
    }
    return real(queue, ppi);
}

void vkshim_cas_destroy(long device, long swapchain, long palloc, cas_f4v real) {
    vkshim_pace_flush();
    vkshim_rec_destroyed(swapchain);
    if (vkshim_sgsr_destroy(device, swapchain, palloc, real)) return;
    Cas *c = swapchain ? find((VkSwapchainKHR)swapchain) : NULL;
    if (c) {
        if (g_fn_state > 0) {
            if (c->ready || c->failed) { F.DeviceWaitIdle((VkDevice)device); cas_teardown(c); }
        }
        pthread_mutex_lock(&g_mu);
        memset(c, 0, sizeof *c);
        pthread_mutex_unlock(&g_mu);
    }
    real(device, swapchain, palloc, 0);
}

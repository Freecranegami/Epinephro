// Frame generation with the ZeroFG engine (ZeroFGLabs/ZeroFG, Apache-2.0 OR GPL-2.0-or-later, used here under Apache-2.0),
// behind the same C interface as the Lossless Scaling and Win-FG cores (las_lsfg_*), so the shim (sgsr.c) can use any of them.
// The engine's sources are in engine/, unchanged.
//
// The shim hands over two RGBA16F images (the game's previous and current frame, in GENERAL layout) and one RGBA16F image to
// fill with a generated frame. ZeroFG only records commands: this file submits them on the game's queue.
// Two extra entry points beyond the other cores: las_fg_frames (generated frames per real frame: 1, 2 or 3 for 2x, 3x, 4x)
// and las_fg_present_at (make the i-th of them).
#include <android/log.h>
#include <vulkan/vulkan.h>

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <map>
#include <memory>
#include <string>

#include "zerofg/zerofg.h"

#define EXPORT extern "C" __attribute__((visibility("default")))
#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "GuestHost", __VA_ARGS__)

namespace {

constexpr int kSlots = 8;          // one submission in flight per slot; the engine wants more contexts than frames per pair
constexpr unsigned long kReport = 120;   // log the average GPU time every this many generated frames

#define FUNCS(X) \
    X(QueueSubmit) X(DeviceWaitIdle) X(CreateImageView) X(DestroyImageView) X(CreateCommandPool) X(DestroyCommandPool) \
    X(AllocateCommandBuffers) X(FreeCommandBuffers) X(BeginCommandBuffer) X(EndCommandBuffer) X(CmdPipelineBarrier) \
    X(CreateFence) X(DestroyFence) X(WaitForFences) X(ResetFences) X(CreateQueryPool) X(DestroyQueryPool) \
    X(GetQueryPoolResults) X(CmdResetQueryPool) X(CmdWriteTimestamp)

struct Dispatch {
#define X(n) PFN_vk##n n = nullptr;
    FUNCS(X)
#undef X
};

struct Ctx {
    VkImage in[2] {};
    VkImage out = VK_NULL_HANDLE;
    VkImageView vin[2] {};
    VkImageView vout = VK_NULL_HANDLE;
    VkExtent2D ext {};
    VkFormat fmt = VK_FORMAT_UNDEFINED;
    VkCommandBuffer cb[kSlots] {};
    VkFence fence[kSlots] {};
    bool used[kSlots] {};
    bool timed[kSlots] {};
    VkQueryPool queries = VK_NULL_HANDLE;
    std::unique_ptr<zerofg::Interpolator> fg;
    unsigned long frames = 0;      // real frames seen
    unsigned long records = 0;     // generated frames recorded (picks the slot)
    double ms = 0;
    unsigned long msCount = 0;
};

Dispatch g_dd;
VkDevice g_dev = VK_NULL_HANDLE;
VkQueue g_queue = VK_NULL_HANDLE;
VkCommandPool g_pool = VK_NULL_HANDLE;
zerofg::CreateInfo g_info;
float g_nsPerTick = 0;             // 0: the GPU has no usable timestamps
int g_multiplier = 2;
bool g_ready = false;
std::map<int, Ctx *> g_ctx;
int g_nextId = 1;

void setErr(char *err, int n, const std::string &m) {
    if (err && n > 0) std::snprintf(err, static_cast<size_t>(n), "%s", m.c_str());
}

const char *statusName(zerofg::Status s) {
    switch (s) {
        case zerofg::Status::kSuccess: return "success";
        case zerofg::Status::kInvalidArgument: return "invalid argument";
        case zerofg::Status::kUnsupported: return "not supported by this GPU driver";
        case zerofg::Status::kOutOfMemory: return "out of memory";
        case zerofg::Status::kVulkanError: return "Vulkan error";
    }
    return "unknown";
}

// What the device offers. The shim enabled these on the game's device before it was created (vkshim_lsfg_predevice).
zerofg::Capabilities capabilities(PFN_vkGetInstanceProcAddr gipa, VkInstance inst, VkPhysicalDevice phys) {
    zerofg::Capabilities c;
    auto features2 = reinterpret_cast<PFN_vkGetPhysicalDeviceFeatures2>(gipa(inst, "vkGetPhysicalDeviceFeatures2"));
    auto props2 = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties2>(gipa(inst, "vkGetPhysicalDeviceProperties2"));
    if (!features2 || !props2) return c;
    VkPhysicalDeviceVulkan13Features f13 { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES };
    VkPhysicalDeviceVulkan12Features f12 { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES, &f13 };
    VkPhysicalDeviceFeatures2 f2 { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, &f12 };
    features2(phys, &f2);
    VkPhysicalDeviceSubgroupSizeControlProperties sizes { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_SIZE_CONTROL_PROPERTIES };
    VkPhysicalDeviceSubgroupProperties sub { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES, &sizes };
    VkPhysicalDeviceProperties2 p2 { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, &sub };
    props2(phys, &p2);
    c.effective_api_version = p2.properties.apiVersion < VK_API_VERSION_1_3 ? p2.properties.apiVersion : VK_API_VERSION_1_3;
    c.synchronization2_enabled = f13.synchronization2 == VK_TRUE;
    c.shader_storage_image_extended_formats_enabled = f2.features.shaderStorageImageExtendedFormats == VK_TRUE;
    c.shader_float16_supported = c.shader_float16_enabled = f12.shaderFloat16 == VK_TRUE;
    c.subgroup_size = sub.subgroupSize;
    c.subgroup_min_size = sizes.minSubgroupSize;
    c.subgroup_max_size = sizes.maxSubgroupSize;
    c.subgroup_supported_operations = sub.supportedOperations;
    c.subgroup_supported_stages = sub.supportedStages;
    return c;
}

void memBarrier(VkCommandBuffer cb) {
    VkMemoryBarrier m { VK_STRUCTURE_TYPE_MEMORY_BARRIER };
    m.srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT;
    m.dstAccessMask = VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT;
    g_dd.CmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 1, &m, 0, nullptr, 0, nullptr);
}

bool makeView(VkImage img, VkFormat fmt, VkImageView &v) {
    VkImageViewCreateInfo vi { VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO };
    vi.image = img; vi.viewType = VK_IMAGE_VIEW_TYPE_2D; vi.format = fmt;
    vi.subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
    return g_dd.CreateImageView(g_dev, &vi, nullptr, &v) == VK_SUCCESS;
}

zerofg::Image wrap(const Ctx *c, VkImage image, VkImageView view, uint64_t sequence) {
    zerofg::Image i;
    i.image = image;
    i.view = view;
    i.layout = VK_IMAGE_LAYOUT_GENERAL;
    i.format = c->fmt;
    i.width = c->ext.width;
    i.height = c->ext.height;
    i.usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    i.sequence = sequence;
    return i;
}

void destroyCtx(Ctx *c) {
    if (!c) return;
    g_dd.DeviceWaitIdle(g_dev);
    c->fg.reset();
    for (int i = 0; i < kSlots; i++) if (c->fence[i]) g_dd.DestroyFence(g_dev, c->fence[i], nullptr);
    if (c->cb[0]) g_dd.FreeCommandBuffers(g_dev, g_pool, kSlots, c->cb);
    if (c->queries) g_dd.DestroyQueryPool(g_dev, c->queries, nullptr);
    for (int i = 0; i < 2; i++) if (c->vin[i]) g_dd.DestroyImageView(g_dev, c->vin[i], nullptr);
    if (c->vout) g_dd.DestroyImageView(g_dev, c->vout, nullptr);
    delete c;
}

// The slot's last submission is finished: add its GPU time to the average.
void readTime(Ctx *c, int slot) {
    if (!c->timed[slot]) return;
    c->timed[slot] = false;
    uint64_t t[2] {};
    if (g_dd.GetQueryPoolResults(g_dev, c->queries, static_cast<uint32_t>(slot * 2), 2, sizeof t, t, sizeof t[0], VK_QUERY_RESULT_64_BIT) != VK_SUCCESS) return;
    c->ms += static_cast<double>(t[1] - t[0]) * g_nsPerTick / 1e6;
    if (++c->msCount == kReport) {
        LOG("zerofg: a generated frame takes %.2f ms of GPU time at %ux%u (average of %lu)", c->ms / static_cast<double>(c->msCount),
            c->ext.width, c->ext.height, c->msCount);
        c->ms = 0; c->msCount = 0;
    }
}

int present(int id, int index, char *err, int errlen) {
    auto it = g_ctx.find(id);
    if (it == g_ctx.end()) { setErr(err, errlen, "no such context"); return -1; }
    Ctx *c = it->second;
    if (index == 1) c->frames++;
    if (c->frames < 2) return 0;        // nothing to blend the first frame with
    const unsigned long newest = (c->frames - 1) & 1, older = newest ^ 1;
    const int slot = static_cast<int>(c->records++ % kSlots);
    if (c->used[slot]) {
        if (g_dd.WaitForFences(g_dev, 1, &c->fence[slot], VK_TRUE, 2000000000ull) != VK_SUCCESS) { setErr(err, errlen, "the GPU is stuck"); return -1; }
        g_dd.ResetFences(g_dev, 1, &c->fence[slot]);
        c->used[slot] = false;
        readTime(c, slot);
    }
    VkCommandBuffer cb = c->cb[slot];
    VkCommandBufferBeginInfo bi { VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    if (g_dd.BeginCommandBuffer(cb, &bi) != VK_SUCCESS) { setErr(err, errlen, "begin"); return -1; }
    memBarrier(cb);                      // the frame copy, and the last use of the output image, are done first
    if (c->queries) {
        g_dd.CmdResetQueryPool(cb, c->queries, static_cast<uint32_t>(slot * 2), 2);
        g_dd.CmdWriteTimestamp(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, c->queries, static_cast<uint32_t>(slot * 2));
    }
    const zerofg::Status s = c->fg->Interpolate(cb, static_cast<uint32_t>(slot),
                                                wrap(c, c->in[older], c->vin[older], c->frames - 1),
                                                wrap(c, c->in[newest], c->vin[newest], c->frames),
                                                static_cast<float>(index) / static_cast<float>(g_multiplier),
                                                wrap(c, c->out, c->vout, 0));
    if (s != zerofg::Status::kSuccess) {
        g_dd.EndCommandBuffer(cb);
        setErr(err, errlen, std::string("generate: ") + statusName(s));
        return -1;
    }
    memBarrier(cb);                      // and the shim's next submit sees the finished frame
    if (c->queries) g_dd.CmdWriteTimestamp(cb, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, c->queries, static_cast<uint32_t>(slot * 2 + 1));
    if (g_dd.EndCommandBuffer(cb) != VK_SUCCESS) { setErr(err, errlen, "end"); return -1; }
    VkSubmitInfo si { VK_STRUCTURE_TYPE_SUBMIT_INFO };
    si.commandBufferCount = 1; si.pCommandBuffers = &cb;
    if (g_dd.QueueSubmit(g_queue, 1, &si, c->fence[slot]) != VK_SUCCESS) { setErr(err, errlen, "submit"); return -1; }
    c->used[slot] = true;
    c->timed[slot] = c->queries != VK_NULL_HANDLE;
    return 0;
}

}  // namespace

EXPORT int las_fg_frames(void) {
    const char *e = std::getenv("LAS_ZFG_MULT");
    const int m = e ? std::atoi(e) : 2;
    return (m < 2 ? 2 : m > 4 ? 4 : m) - 1;
}

// returns 0 on success. Only the handles are used: perf, flowScale, generated, hdr and dll belong to the Lossless Scaling core
EXPORT int las_lsfg_init(void *gipa, void *instance, void *phys, void *dev, uint32_t qfam, void *queue,
                         int /*perf*/, float /*flowScale*/, int /*generated*/, int /*hdr*/, const char * /*dll*/, char *err, int errlen) {
    if (g_ready) return 0;
    auto get = reinterpret_cast<PFN_vkGetInstanceProcAddr>(gipa);
    auto inst = reinterpret_cast<VkInstance>(instance);
    auto pd = reinterpret_cast<VkPhysicalDevice>(phys);
    g_dev = reinterpret_cast<VkDevice>(dev);
    g_queue = reinterpret_cast<VkQueue>(queue);
    auto gdpa = reinterpret_cast<PFN_vkGetDeviceProcAddr>(get(inst, "vkGetDeviceProcAddr"));
    if (!gdpa) { setErr(err, errlen, "no vkGetDeviceProcAddr"); return -1; }
#define X(n) g_dd.n = reinterpret_cast<PFN_vk##n>(gdpa(g_dev, "vk" #n)); if (!g_dd.n) { setErr(err, errlen, "the GPU driver has no vk" #n); return -1; }
    FUNCS(X)
#undef X
    VkCommandPoolCreateInfo pi { VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO };
    pi.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    pi.queueFamilyIndex = qfam;
    if (g_dd.CreateCommandPool(g_dev, &pi, nullptr, &g_pool) != VK_SUCCESS) { setErr(err, errlen, "command pool"); return -1; }
    auto props = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties>(get(inst, "vkGetPhysicalDeviceProperties"));
    if (props) {
        VkPhysicalDeviceProperties p {};
        props(pd, &p);
        if (p.limits.timestampComputeAndGraphics) g_nsPerTick = p.limits.timestampPeriod;
    }
    g_multiplier = las_fg_frames() + 1;
    const char *e = std::getenv("LAS_ZFG_BACKEND");
    g_info.vulkan.instance = inst;
    g_info.vulkan.physical_device = pd;
    g_info.vulkan.device = g_dev;
    g_info.vulkan.get_instance_proc_addr = get;
    g_info.backend = (e && std::atoi(e) == 1) ? zerofg::Backend::kCompat : zerofg::Backend::kAuto;
    g_info.frame_context_count = kSlots;
    g_info.capabilities = capabilities(get, inst, pd);
    g_ready = true;
    LOG("zerofg: engine ready (%dx, %s shaders, half precision %s, subgroup size %u)", g_multiplier,
        g_info.backend == zerofg::Backend::kCompat ? "compatibility" : "automatic",
        g_info.capabilities.shader_float16_enabled ? "yes" : "no", g_info.capabilities.subgroup_size);
    return 0;
}

// the images must be in GENERAL layout; returns the context id, or -1
EXPORT int las_lsfg_context(uint64_t in0, uint64_t in1, const uint64_t *outs, int nouts, uint32_t w, uint32_t h, int format,
                            char *err, int errlen) {
    if (!g_ready || nouts < 1) { setErr(err, errlen, "not started"); return -1; }
    Ctx *c = new Ctx();
    c->in[0] = reinterpret_cast<VkImage>(in0);
    c->in[1] = reinterpret_cast<VkImage>(in1);
    c->out = reinterpret_cast<VkImage>(outs[0]);
    c->ext = { w, h };
    c->fmt = static_cast<VkFormat>(format);
    auto fail = [&](const std::string &why) { setErr(err, errlen, why); destroyCtx(c); return -1; };
    if (!makeView(c->in[0], c->fmt, c->vin[0]) || !makeView(c->in[1], c->fmt, c->vin[1]) || !makeView(c->out, c->fmt, c->vout)) return fail("image views");
    VkCommandBufferAllocateInfo cai { VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO };
    cai.commandPool = g_pool; cai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY; cai.commandBufferCount = kSlots;
    if (g_dd.AllocateCommandBuffers(g_dev, &cai, c->cb) != VK_SUCCESS) return fail("command buffers");
    VkFenceCreateInfo fi { VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    for (int i = 0; i < kSlots; i++) if (g_dd.CreateFence(g_dev, &fi, nullptr, &c->fence[i]) != VK_SUCCESS) return fail("fence");
    if (g_nsPerTick > 0) {
        VkQueryPoolCreateInfo qi { VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO };
        qi.queryType = VK_QUERY_TYPE_TIMESTAMP; qi.queryCount = kSlots * 2;
        if (g_dd.CreateQueryPool(g_dev, &qi, nullptr, &c->queries) != VK_SUCCESS) c->queries = VK_NULL_HANDLE;
    }
    // Automatic shaders first; if the driver refuses them, the portable form (same picture).
    zerofg::CreateInfo info = g_info;
    zerofg::Status s = zerofg::Status::kUnsupported;
    for (;;) {
        c->fg = zerofg::Interpolator::Create(info, &s);
        if (c->fg) s = c->fg->Resize(w, h, c->fmt, c->fmt);
        if (c->fg && s == zerofg::Status::kSuccess) break;
        c->fg.reset();
        if (info.backend == zerofg::Backend::kCompat) return fail(std::string("ZeroFG: ") + statusName(s));
        LOG("zerofg: automatic shaders failed (%s), trying the compatibility ones", statusName(s));
        info.backend = zerofg::Backend::kCompat;
    }
    const int id = g_nextId++;
    g_ctx[id] = c;
    LOG("zerofg: context %d at %ux%u", id, w, h);
    return id;
}

// makes the index-th generated frame (1 .. las_fg_frames) between the last two game frames; returns 0 on success
EXPORT int las_fg_present_at(int id, int index, char *err, int errlen) { return present(id, index, err, errlen); }

EXPORT int las_lsfg_present(int id, char *err, int errlen) { return present(id, 1, err, errlen); }

EXPORT void las_lsfg_delete(int id) {
    auto it = g_ctx.find(id);
    if (it == g_ctx.end()) return;
    destroyCtx(it->second);
    g_ctx.erase(it);
}

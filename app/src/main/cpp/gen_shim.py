#!/usr/bin/env python3
"""Generates vkshim_gen.c: a library exporting every Vulkan command as a tiny
forwarding stub. The stubs jump through a table that vkshim_bind() fills in with
the functions of an already-opened Vulkan loader (the one using the custom driver)."""
import os
import re
import sys

inc, out = sys.argv[1], sys.argv[2]

names = []
seen = set()
protos = {}   # name -> (return type, [params])
for fn in ("vulkan_core.h", "vulkan_android.h"):
    path = os.path.join(inc, fn)
    if not os.path.exists(path):
        if fn == "vulkan_core.h":
            sys.exit("missing " + path)
        continue
    text = open(path, encoding="utf-8", errors="replace").read()
    for m in re.finditer(r"VKAPI_CALL\s+(vk[A-Za-z0-9_]+)\s*\(", text):
        n = m.group(1)
        if n not in seen:
            seen.add(n)
            names.append(n)
    for m in re.finditer(r"VKAPI_ATTR\s+(\w+)\s+VKAPI_CALL\s+(vk[A-Za-z0-9_]+)\s*\(([^;]*?)\)\s*;", text, re.S):
        ret, n, params = m.group(1), m.group(2), m.group(3).strip()
        plist = [] if params in ("", "void") else [p.strip() for p in params.split(",")]
        protos.setdefault(n, (ret, plist))

if len(names) < 100:
    sys.exit("only found %d Vulkan functions in %s" % (len(names), inc))

def wrappable(n):
    """VkResult commands with at most 8 register arguments (no floats, no struct by value) get a wrapper
    that logs error results. Anything else stays a plain tail-jump stub."""
    if n not in protos:
        return False
    ret, plist = protos[n]
    if ret != "VkResult" or len(plist) > 8:
        return False
    for p in plist:
        if "*" in p:
            continue
        if re.search(r"\b(float|double)\b", p):
            return False
    return True

COUNTED = {"vkQueuePresentKHR": 1, "vkQueueSubmit": 2, "vkQueueSubmit2": 2, "vkQueueSubmit2KHR": 2,
           "vkAcquireNextImageKHR": 3, "vkAcquireNextImage2KHR": 3}
PROC = ("vkGetInstanceProcAddr", "vkGetDeviceProcAddr")
# frame pacing presents from a thread of its own (pacer.c): while it is on, the game's submits take the queue lock, and the
# calls that idle the device wait for the pacer to finish first
PACE_LOCK = ("vkQueueSubmit", "vkQueueSubmit2", "vkQueueSubmit2KHR", "vkQueueBindSparse")
PACE_FLUSH = ("vkQueueWaitIdle", "vkDeviceWaitIdle", "vkDestroyDevice")
PACE = set(PACE_LOCK) | set(PACE_FLUSH)
# commands that cas.c needs to see (swapchain create/present/destroy, and the queue/device handles it has to know about)
CAS_HOOK = ("vkCreateSwapchainKHR", "vkQueuePresentKHR", "vkDestroySwapchainKHR", "vkGetDeviceQueue", "vkGetDeviceQueue2", "vkCreateDevice",
            "vkGetPhysicalDeviceSurfaceCapabilitiesKHR", "vkGetPhysicalDeviceSurfaceCapabilities2KHR", "vkGetSwapchainImagesKHR")
# void commands that return the GPU identity: rewritten from the LAS_GPU_* environment (set by the app)
# commands logged by diag.c (dynamic-resolution diagnostics); void ones get a tail wrapper
DIAGV = {"vkCmdSetViewport": (4, "vkshim_diag_viewport(a1, a2, a3); a3 = vkshim_taa_viewport(a0, a1, a2, a3)"),
         "vkCmdSetScissor": (4, "vkshim_diag_scissor(a1, a2, a3)"),
         "vkCmdSetViewportWithCount": (3, "vkshim_diag_viewport_cnt(a1, a2); a2 = vkshim_taa_viewport(a0, 0, a1, a2)"),
         "vkCmdSetViewportWithCountEXT": (3, "vkshim_diag_viewport_cnt(a1, a2); a2 = vkshim_taa_viewport(a0, 0, a1, a2)"),
         "vkCmdBeginRenderPass": (3, "vkshim_diag_renderpass(a1); vkshim_dd_begin(a1, a2); vkshim_taa_begin(a0)"),
         "vkCmdBeginRenderPass2": (3, "vkshim_diag_renderpass(a1); vkshim_dd_begin(a1, 0); vkshim_taa_begin(a0)"),
         "vkCmdBeginRenderPass2KHR": (3, "vkshim_diag_renderpass(a1); vkshim_dd_begin(a1, 0); vkshim_taa_begin(a0)"),
         "vkCmdBeginRendering": (2, "vkshim_diag_rendering(a1); a1 = vkshim_dd_begin_dyn(a1); vkshim_taa_begin(a0)"),
         "vkCmdBeginRenderingKHR": (2, "vkshim_diag_rendering(a1); a1 = vkshim_dd_begin_dyn(a1); vkshim_taa_begin(a0)"),
         "vkCmdEndRenderPass": (1, "vkshim_taa_end(a0); vkshim_dd_end()"),
         "vkCmdEndRenderPass2": (2, "vkshim_taa_end(a0); vkshim_dd_end()"),
         "vkCmdEndRenderPass2KHR": (2, "vkshim_taa_end(a0); vkshim_dd_end()"),
         "vkCmdEndRendering": (1, "vkshim_taa_end(a0); vkshim_dd_end()"),
         "vkCmdEndRenderingKHR": (1, "vkshim_taa_end(a0); vkshim_dd_end()"),
         "vkCmdWriteTimestamp": (4, "vkshim_diag_ts_write()"),
         "vkCmdWriteTimestamp2": (4, "vkshim_diag_ts_write()"),
         "vkCmdWriteTimestamp2KHR": (4, "vkshim_diag_ts_write()")}
DIAGR = {"vkCreateInstance": "a0 = vkshim_hdr_instance_pre(a0)", "vkCreateImage": "vkshim_diag_image(a1); a1 = vkshim_cap_image(a0, a1)",
         "vkCreateRenderPass": "a1 = vkshim_cap_rp(a1, 1)", "vkCreateRenderPass2": "a1 = vkshim_cap_rp(a1, 2)", "vkCreateRenderPass2KHR": "a1 = vkshim_cap_rp(a1, 2)", "vkCreateFramebuffer": "vkshim_diag_framebuffer(a1)",
         "vkGetQueryPoolResults": "vkshim_diag_ts_read()"}
# run after the real call: the depth capture copies the scene's depth right after its pass ends
DIAGPOST = {"vkCmdEndRenderPass": "vkshim_cap_after(a0)", "vkCmdEndRenderPass2": "vkshim_cap_after(a0)", "vkCmdEndRenderPass2KHR": "vkshim_cap_after(a0)",
            "vkCmdEndRendering": "vkshim_cap_after(a0)", "vkCmdEndRenderingKHR": "vkshim_cap_after(a0)"}
# draw commands (up to 7 register arguments): counted by the depth diagnostic, passed on untouched
DIAGV8 = {n: "vkshim_dd_draw()" for n in ("vkCmdDraw", "vkCmdDrawIndexed", "vkCmdDrawIndirect", "vkCmdDrawIndexedIndirect",
          "vkCmdDrawIndirectCount", "vkCmdDrawIndirectCountKHR", "vkCmdDrawIndirectCountAMD",
          "vkCmdDrawIndexedIndirectCount", "vkCmdDrawIndexedIndirectCountKHR", "vkCmdDrawIndexedIndirectCountAMD")}
HOOKV = set(DIAGV) | set(DIAGV8)
# hooks that only the depth diagnostic needs: handed out as the driver's own function unless LAS_DEPTHDIAG is on
DD_ONLY = set(DIAGV8) | {"vkCmdEndRenderPass", "vkCmdEndRenderPass2", "vkCmdEndRenderPass2KHR", "vkCmdEndRendering", "vkCmdEndRenderingKHR"}
DIAGP = {"vkCreateInstance": "vkshim_lsfg_instance(a2, r); vkshim_vrs_instance(a2, r)",
         "vkCreateImage": "vkshim_dd_image(a1, a3, r)", "vkCreateImageView": "vkshim_dd_view(a1, a3, r)",
         "vkCreateRenderPass": "vkshim_dd_rp(a1, a3, r, 1)", "vkCreateRenderPass2": "vkshim_dd_rp(a1, a3, r, 2)",
         "vkCreateRenderPass2KHR": "vkshim_dd_rp(a1, a3, r, 2)", "vkCreateFramebuffer": "vkshim_dd_fb(a1, a3, r)",
         "vkCreateQueryPool": "vkshim_diag_qpool(a1, a3, r)",
         "vkGetQueryPoolResults": "vkshim_diag_qresults(a1, a2, a3, a4, a5, a6, a7, r)"}
SPOOF = {"vkGetPhysicalDeviceProperties": 0, "vkGetPhysicalDeviceProperties2": 1, "vkGetPhysicalDeviceProperties2KHR": 1}
wrapped = [n for n in names if wrappable(n) and n not in PROC]
wrapped_set = set(wrapped)

lines = []
lines.append("/* generated by gen_shim.py - do not edit */")
lines.append("#include <stddef.h>")
lines.append("#include <stdlib.h>")
lines.append("#include <stdint.h>")
lines.append("#include <dlfcn.h>")
lines.append("#include <android/log.h>")
lines.append("#include <string.h>")
lines.append("#include <pthread.h>")
lines.append("#include <unistd.h>")
lines.append("")
lines.append("#define VKSHIM_COUNT %d" % len(names))
lines.append("")
lines.append('__attribute__((visibility("hidden"), used)) void *vkshim_table[VKSHIM_COUNT];')
lines.append("static void vkshim_missing(void);")
lines.append("static void *vkshim_fb[VKSHIM_COUNT];   /* the driver's own function, for a hooked name the loader does not export */")
lines.append("")
lines.append("static const char *const vkshim_names[VKSHIM_COUNT] = {")
for n in names:
    lines.append('    "%s",' % n)
lines.append("};")
lines.append("")
lines.append("#define VKSHIM_STUB(off, name) \\")
lines.append('    __attribute__((naked, visibility("default"))) void name(void) { \\')
lines.append("        __asm__ volatile( \\")
lines.append('            "adrp x16, vkshim_table + " #off "\\n\\t" \\')
lines.append('            "ldr x16, [x16, :lo12:vkshim_table + " #off "]\\n\\t" \\')
lines.append('            "br x16\\n\\t"); \\')
lines.append("    }")
lines.append("")
lines.append("static volatile unsigned vkshim_cnt[4];   /* present, submit, acquire */")
lines.append("static volatile int vkshim_errs;")
lines.append("static volatile int vkshim_logger_on;")
logger_c = r"""
static unsigned vkshim_kb(const char *file, const char *key) {   /* "Key:   1234 kB" -> 1234 */
    FILE *f = fopen(file, "r"); char l[256]; unsigned v = 0;
    if (!f) return 0;
    while (fgets(l, sizeof l, f)) if (!strncmp(l, key, strlen(key))) { v = (unsigned)strtoul(l + strlen(key), NULL, 10); break; }
    fclose(f); return v;
}
static void vkshim_kgsl(const char *why) {   /* GPU state from sysfs, when the app is allowed to read it */
    static const char *const nodes[] = { "reset_count", "gpuclk", "gpu_busy_percentage", "temp", "thermal_pwrlevel", "ft_policy", "ft_long_ib_detect", "ft_pagefault_policy", NULL };
    char out[500]; int k = 0;
    for (int i = 0; nodes[i] && k < 440; i++) {
        char path[120], v[48]; snprintf(path, sizeof path, "/sys/class/kgsl/kgsl-3d0/%s", nodes[i]);
        FILE *f = fopen(path, "r"); v[0] = 0;
        if (f) { if (!fgets(v, sizeof v, f)) v[0] = 0; fclose(f); }
        for (char *c = v; *c; c++) if (*c == '\n') *c = 0;
        k += snprintf(out + k, sizeof out - k, " %s=%s", nodes[i], f ? v : "unreadable");
    }
    __android_log_print(ANDROID_LOG_INFO, "GuestHost", "vkshim: kgsl (%s):%s", why, out);
}
static void *vkshim_logger(void *a) {
    unsigned lp = 0, ls = 0, la = 0, le = 0;
    for (unsigned tick = 1; ; tick++) {
        sleep(5);
        unsigned p = vkshim_cnt[1], s = vkshim_cnt[2], q = vkshim_cnt[3], e = (unsigned)vkshim_errs;
        /* quiet when healthy: every 5 s for the first minute, then every 30 s; always when frames stop or errors appear */
        int bad = (p == lp) || (e != le);
        if (bad || tick <= 12 || tick % 6 == 0)
            __android_log_print(ANDROID_LOG_INFO, "GuestHost", "vkshim: last 5 s: presents=%u submits=%u acquires=%u errors=%u (totals %u/%u/%u)%s",
                p - lp, s - ls, q - la, e - le, p, s, q, p == lp ? "  NO FRAMES" : "");
        if (bad || tick <= 12 || tick % 6 == 0)
            __android_log_print(ANDROID_LOG_INFO, "GuestHost", "vkshim: mem: process %u MB, phone available %u MB, swap free %u MB",
                vkshim_kb("/proc/self/status", "VmRSS:") / 1024, vkshim_kb("/proc/meminfo", "MemAvailable:") / 1024, vkshim_kb("/proc/meminfo", "SwapFree:") / 1024);
        if (tick == 3) vkshim_kgsl("healthy baseline");
        if (e != le && le == 0) vkshim_kgsl("first errors");
        lp = p; ls = s; la = q; le = e;
    }
    return NULL;
}
"""
lines.append("#include <stdio.h>")
lines.append(logger_c)
lines.append("static int vkshim_light = -1;")
lines.append("static void vkshim_after(int idx, int res, int kind) {")
lines.append("    if (vkshim_light < 0) { const char *l = getenv(\"LAS_LIGHT\"); vkshim_light = (l && *l == '1'); }")
lines.append("    if (vkshim_light) return;                 /* light mode: no counting, no logging */")
lines.append("    static int det = -1;")
lines.append("    if (det < 0) { const char *d = getenv(\"LAS_DETAIL\"); det = (d && *d == '1'); }")
lines.append("    if (kind && det) {                        /* call counting: Detailed only */")
lines.append("        unsigned c = __sync_add_and_fetch(&vkshim_cnt[kind], 1);")
lines.append("        if (c == 1 && !__sync_lock_test_and_set(&vkshim_logger_on, 1)) {")
lines.append("            pthread_t t; if (pthread_create(&t, NULL, vkshim_logger, NULL) == 0) pthread_detach(t);")
lines.append("        }")
lines.append("        if (c <= 3) __android_log_print(ANDROID_LOG_INFO, \"GuestHost\", \"vkshim: %s call #%u -> %d\", vkshim_names[idx], c, res);")
lines.append("    }")
lines.append("    if (res < 0) {")
lines.append("        unsigned n = __sync_add_and_fetch(&vkshim_errs, 1);")
lines.append('        if (n <= 60) __android_log_print(ANDROID_LOG_ERROR, "vkshim", "error #%u: %s returned %d", n, vkshim_names[idx], res);')
lines.append("    }")
lines.append("}")
spoof_c = r"""
static unsigned long vkshim_hex(const char *s, unsigned long dflt) { return (s && *s) ? strtoul(s, NULL, 16) : dflt; }
/* p points at a VkPhysicalDeviceProperties: apiVersion@0 driverVersion@4 vendorID@8 deviceID@12 deviceType@16 deviceName@20[256] */
static void vkshim_spoof_props(unsigned char *p) {
    static volatile int logged;
    if (!logged && !__sync_lock_test_and_set(&logged, 1))
        __android_log_print(ANDROID_LOG_INFO, "GuestHost", "vkshim: GPU as the driver reports it: name=\"%.100s\" vendor=0x%x device=0x%x api=0x%x driver=0x%x type=%u",
            (const char *)(p + 20), *(unsigned *)(p + 8), *(unsigned *)(p + 12), *(unsigned *)p, *(unsigned *)(p + 4), *(unsigned *)(p + 16));
    const char *nm = getenv("LAS_GPU_NAME");
    if (!nm || !*nm) return;
    strncpy((char *)p + 20, nm, 255); p[20 + 255] = 0;
    *(unsigned *)(p + 8) = (unsigned)vkshim_hex(getenv("LAS_GPU_VENDOR"), *(unsigned *)(p + 8));
    *(unsigned *)(p + 12) = (unsigned)vkshim_hex(getenv("LAS_GPU_DEVICE"), *(unsigned *)(p + 12));
    static volatile int logged2;
    if (!logged2 && !__sync_lock_test_and_set(&logged2, 1))
        __android_log_print(ANDROID_LOG_INFO, "GuestHost", "vkshim: GPU told to the game: name=\"%.100s\" vendor=0x%x device=0x%x",
            (const char *)(p + 20), *(unsigned *)(p + 8), *(unsigned *)(p + 12));
}
/* walk a pNext chain: log (and optionally spoof) the driver identity (DRIVER_PROPERTIES, or VULKAN_1_2_PROPERTIES) */
static void vkshim_spoof_chain(unsigned char *p2) {
    static volatile int logged;
    const char *drv = getenv("LAS_GPU_DRIVER");
    unsigned char *n = *(unsigned char **)(p2 + 8);
    for (int hops = 0; n && hops < 64; hops++, n = *(unsigned char **)(n + 8)) {
        int st = *(int *)n;
        if (st != 1000196000 && st != 52) continue;
        if (__sync_fetch_and_add(&logged, 1) < 2)
            __android_log_print(ANDROID_LOG_INFO, "GuestHost", "vkshim: driver as reported: id=%u name=\"%.80s\" info=\"%.80s\"",
                *(unsigned *)(n + 16), (const char *)(n + 20), (const char *)(n + 276));
        if (drv && *drv == '1') {
            *(unsigned *)(n + 16) = 8;   /* VK_DRIVER_ID_QUALCOMM_PROPRIETARY */
            strncpy((char *)n + 20, "Qualcomm Technologies Inc. Adreno Vulkan Driver", 255);
            ((char *)n)[20 + 255] = 0;
            ((char *)n)[276] = 0;
        }
    }
}
typedef void (*vkshim_f2v)(long, long);
"""
lines.append(spoof_c)
lines.append("typedef long (*vkshim_f8)(long, long, long, long, long, long, long, long);")
lines.append("typedef long (*vkshim_f2)(long, long);")
lines.append("typedef void (*vkshim_f4v)(long, long, long, long);")
lines.append("extern long vkshim_cas_create(long, long, long, long, vkshim_f8);")
lines.append("extern long vkshim_cas_present(long, long, vkshim_f2);")
lines.append("extern void vkshim_cas_destroy(long, long, long, vkshim_f4v);")
lines.append("extern void vkshim_cas_getqueue(long, long, long);")
lines.append("extern void vkshim_cas_getqueue2(long, long, long);")
lines.append("extern void vkshim_cas_device(long, long);")
lines.append("extern void vkshim_diag_viewport(long, long, long); extern void vkshim_diag_viewport_cnt(long, long);")
lines.append("extern void vkshim_diag_scissor(long, long, long); extern void vkshim_diag_renderpass(long); extern void vkshim_diag_rendering(long);")
lines.append("extern void vkshim_diag_image(long); extern void vkshim_diag_framebuffer(long); extern void vkshim_diag_ts_write(void); extern void vkshim_diag_ts_read(void);")
lines.append("extern void vkshim_diag_qpool(long, long, long); extern void vkshim_diag_qresults(long, long, long, long, long, long, long, long);")
lines.append("extern void vkshim_lsfg_instance(long, long); extern void vkshim_lsfg_predevice(long, long); extern long vkshim_hdr_instance_pre(long);")
lines.append("extern void vkshim_pc_device(long, long); extern long vkshim_pc_pipelines(long, long); extern void vkshim_pc_after(long, long);")
lines.append("extern long vkshim_pc_create_info(long, long); extern void vkshim_pc_created(long, long, long); extern void vkshim_pc_destroy(long, long);")
lines.append("extern void vkshim_perf_present(void);")
lines.append("extern void vkshim_vrs_instance(long, long); extern void vkshim_vrs_predevice(long, long); extern long vkshim_vrs_pre(long, long, long); extern void vkshim_vrs_post(void);")
lines.append("extern int vkshim_sgsr_enabled(void);")
lines.append("extern int vkshim_dd_on(void); extern int vkshim_dd_diag(void); extern void vkshim_dd_present(void); extern void vkshim_dd_draw(void); extern void vkshim_dd_end(void);")
lines.append("extern void vkshim_dd_image(long, long, long); extern void vkshim_dd_view(long, long, long); extern void vkshim_dd_rp(long, long, long, long);")
lines.append("extern void vkshim_dd_fb(long, long, long); extern void vkshim_dd_begin(long, long); extern long vkshim_dd_begin_dyn(long);")
lines.append("extern void vkshim_taa_begin(long); extern void vkshim_taa_end(long); extern long vkshim_taa_viewport(long, long, long, long);")
lines.append("extern long vkshim_cap_image(long, long); extern long vkshim_cap_rp(long, long); extern void vkshim_cap_after(long);")
lines.append("typedef void (*vkshim_f8v)(long, long, long, long, long, long, long, long);")
lines.append("typedef long (*vkshim_f3)(long, long, long);")
lines.append("extern int vkshim_pace_on(void); extern void vkshim_pace_lock(void); extern void vkshim_pace_unlock(void);")
lines.append("extern void vkshim_pace_flush(void); extern void vkshim_pace_device_gone(void *);")
lines.append("typedef long (*vkshim_f4)(long, long, long, long);")
lines.append("extern long vkshim_sgsr_images(long, long, long, long, vkshim_f4);")
lines.append("extern long vkshim_res_caps(long, long, long, vkshim_f3);")
lines.append("extern long vkshim_res_caps2(long, long, long, vkshim_f3);")
lines.append("typedef void *(*vkshim_gpa)(long, const char *);")
lines.append("")
idx = {n: i for i, n in enumerate(names)}
for i, n in enumerate(names):
    if n in CAS_HOOK:
        e = '__attribute__((visibility("default")))'
        if n == "vkCreateSwapchainKHR":
            lines.append("%s long %s(long a0, long a1, long a2, long a3, long a4, long a5, long a6, long a7) {" % (e, n))
            lines.append("    long r = vkshim_cas_create(a0, a1, a2, a3, (vkshim_f8)vkshim_table[%d]);" % i)
            lines.append("    vkshim_after(%d, (int)r, 0);" % i)
            lines.append("    return r;")
        elif n == "vkQueuePresentKHR":
            lines.append("%s long %s(long a0, long a1) {" % (e, n))
            lines.append("    vkshim_perf_present();")
            lines.append("    vkshim_dd_present();")
            lines.append("    long r = vkshim_cas_present(a0, a1, (vkshim_f2)vkshim_table[%d]);" % i)
            # The shim hides the screen's rotation from the game, so the system answers SUBOPTIMAL to every present. That is a success code,
            # but ANGLE treats it as "rebuild the swapchain" and does so on every frame. Report plain success.
            lines.append("    if (r == 1000001003 && vkshim_sgsr_enabled()) r = 0;")
            lines.append("    vkshim_after(%d, (int)r, 1);" % i)
            lines.append("    return r;")
        elif n == "vkDestroySwapchainKHR":
            lines.append("%s void %s(long a0, long a1, long a2) {" % (e, n))
            lines.append("    vkshim_cas_destroy(a0, a1, a2, (vkshim_f4v)vkshim_table[%d]);" % i)
        elif n == "vkGetDeviceQueue":
            lines.append("%s void %s(long a0, long a1, long a2, long a3) {" % (e, n))
            lines.append("    ((vkshim_f4v)vkshim_table[%d])(a0, a1, a2, a3);" % i)
            lines.append("    vkshim_cas_getqueue(a0, (long)(unsigned)a1, a3);")
        elif n == "vkGetDeviceQueue2":
            lines.append("%s void %s(long a0, long a1, long a2) {" % (e, n))
            lines.append("    ((vkshim_f4v)vkshim_table[%d])(a0, a1, a2, 0);" % i)
            lines.append("    vkshim_cas_getqueue2(a0, a1, a2);")
        elif n == "vkGetSwapchainImagesKHR":
            lines.append("%s long %s(long a0, long a1, long a2, long a3) {" % (e, n))
            lines.append("    return vkshim_sgsr_images(a0, a1, a2, a3, (vkshim_f4)vkshim_table[%d]);" % i)
        elif n in ("vkGetPhysicalDeviceSurfaceCapabilitiesKHR", "vkGetPhysicalDeviceSurfaceCapabilities2KHR"):
            lines.append("%s long %s(long a0, long a1, long a2) {" % (e, n))
            lines.append("    long r = %s(a0, a1, a2, (vkshim_f3)(vkshim_table[%d] == (void *)vkshim_missing ? vkshim_fb[%d] : vkshim_table[%d]));" % ("vkshim_res_caps" if n.endswith("KHR") and "2KHR" not in n else "vkshim_res_caps2", i, i, i))
            lines.append("    return r;")
        elif n == "vkCreateDevice":
            lines.append("%s long %s(long a0, long a1, long a2, long a3, long a4, long a5, long a6, long a7) {" % (e, n))
            lines.append("    vkshim_lsfg_predevice(a0, a1);")
            lines.append("    vkshim_vrs_predevice(a0, a1);")
            lines.append("    long r = ((vkshim_f8)vkshim_table[%d])(a0, a1, a2, a3, a4, a5, a6, a7);" % i)
            lines.append("    if (r == 0 && a3) vkshim_cas_device(a0, *(long *)a3);")
            lines.append("    if (r == 0 && a3) vkshim_pc_device(a0, *(long *)a3);")
            lines.append("    vkshim_after(%d, (int)r, 0);" % i)
            lines.append("    return r;")
        lines.append("}")
    elif n in ("vkCreateGraphicsPipelines", "vkCreateComputePipelines"):
        lines.append("__attribute__((visibility(\"default\"))) long %s(long a0, long a1, long a2, long a3, long a4, long a5, long a6, long a7) {" % n)
        lines.append("    a1 = vkshim_pc_pipelines(a0, a1);")
        if n == "vkCreateGraphicsPipelines":
            lines.append("    a3 = vkshim_vrs_pre(a0, a2, a3);")
        lines.append("    long r = ((vkshim_f8)vkshim_table[%d])(a0, a1, a2, a3, a4, a5, a6, a7);" % i)
        if n == "vkCreateGraphicsPipelines":
            lines.append("    vkshim_vrs_post();")
        lines.append("    vkshim_pc_after(a0, r);")
        lines.append("    vkshim_after(%d, (int)r, 0);" % i)
        lines.append("    return r;")
        lines.append("}")
    elif n == "vkCreatePipelineCache":
        lines.append("__attribute__((visibility(\"default\"))) long %s(long a0, long a1, long a2, long a3, long a4, long a5, long a6, long a7) {" % n)
        lines.append("    a1 = vkshim_pc_create_info(a0, a1);")
        lines.append("    long r = ((vkshim_f8)vkshim_table[%d])(a0, a1, a2, a3, a4, a5, a6, a7);" % i)
        lines.append("    if (a3) vkshim_pc_created(a0, *(long *)a3, r);")
        lines.append("    vkshim_after(%d, (int)r, 0);" % i)
        lines.append("    return r;")
        lines.append("}")
    elif n == "vkDestroyPipelineCache":
        lines.append("__attribute__((visibility(\"default\"))) void %s(long a0, long a1, long a2, long a3) {" % n)
        lines.append("    vkshim_pc_destroy(a0, a1);")
        lines.append("    ((vkshim_f4v)vkshim_table[%d])(a0, a1, a2, a3);" % i)
        lines.append("}")
    elif n in DIAGV8:
        lines.append("__attribute__((visibility(\"default\"))) void %s(long a0, long a1, long a2, long a3, long a4, long a5, long a6, long a7) {" % n)
        lines.append("    %s;" % DIAGV8[n])
        lines.append("    ((vkshim_f8v)vkshim_table[%d])(a0, a1, a2, a3, a4, a5, a6, a7);" % i)
        lines.append("}")
    elif n in DIAGV:
        lines.append("__attribute__((visibility(\"default\"))) void %s(long a0, long a1, long a2, long a3) {" % n)
        lines.append("    %s;" % DIAGV[n][1])
        lines.append("    ((vkshim_f4v)vkshim_table[%d])(a0, a1, a2, a3);" % i)
        if n in DIAGPOST:
            lines.append("    %s;" % DIAGPOST[n])
        lines.append("}")
    elif n == "vkDestroyDevice":
        lines.append("__attribute__((visibility(\"default\"))) void %s(long a0, long a1) {" % n)
        lines.append("    vkshim_pace_device_gone((void *)a0);")
        lines.append("    ((vkshim_f2v)(vkshim_table[%d] == (void *)vkshim_missing ? vkshim_fb[%d] : vkshim_table[%d]))(a0, a1);" % (i, i, i))
        lines.append("}")
    elif n in wrapped_set:
        lines.append("__attribute__((visibility(\"default\"))) long %s(long a0, long a1, long a2, long a3, long a4, long a5, long a6, long a7) {" % n)
        if n in DIAGR:
            lines.append("    %s;" % DIAGR[n])
        if n in PACE_LOCK:
            lines.append("    vkshim_pace_lock();")
        if n in PACE_FLUSH:
            lines.append("    vkshim_pace_flush();")
        call = "(vkshim_table[%d] == (void *)vkshim_missing && vkshim_fb[%d] ? vkshim_fb[%d] : vkshim_table[%d])" % (i, i, i, i) if n in PACE else "vkshim_table[%d]" % i
        lines.append("    long r = ((vkshim_f8)%s)(a0, a1, a2, a3, a4, a5, a6, a7);" % call)
        if n in PACE_LOCK:
            lines.append("    vkshim_pace_unlock();")
        if n in DIAGP:
            lines.append("    %s;" % DIAGP[n])
        lines.append("    vkshim_after(%d, (int)r, %d);" % (i, COUNTED.get(n, 0)))
        lines.append("    return r;")
        lines.append("}")
    elif n in SPOOF:
        lines.append("__attribute__((visibility(\"default\"))) void %s(long a0, long a1) {" % n)
        lines.append("    ((vkshim_f2v)vkshim_table[%d])(a0, a1);" % i)
        if SPOOF[n]:
            lines.append("    vkshim_spoof_props((unsigned char *)a1 + 16);")
            lines.append("    vkshim_spoof_chain((unsigned char *)a1);")
        else:
            lines.append("    vkshim_spoof_props((unsigned char *)a1);")
        lines.append("}")
    elif n in PROC:
        pass   # defined below, after the wrapper table exists
    else:
        lines.append("VKSHIM_STUB(%d, %s)" % (i * 8, n))
lines.append("")
# table of wrapper addresses, so vkGet*ProcAddr hands out the wrappers and not the driver's raw functions
lines.append("__attribute__((visibility(\"default\"))) void *vkGetInstanceProcAddr(long, const char *);")
lines.append("__attribute__((visibility(\"default\"))) void *vkGetDeviceProcAddr(long, const char *);")
lines.append("static void *const vkshim_wrap[VKSHIM_COUNT] = {")
for n in names:
    lines.append("    %s," % ("(void *)" + n if (n in wrapped_set or n in PROC or n in SPOOF or n in CAS_HOOK or n in HOOKV or n == "vkDestroyDevice") else "0"))
lines.append("};")
# In light mode the wrappers that only count, log or take diagnostics are not handed out at all: the game gets the
# driver's own function and calls it directly, with nothing of ours in between. 1 = always pass through in light
# mode, 2 = only while LAS_DRS (steady resolution) is off, 0 = we really need the wrapper.
KEEP = set(CAS_HOOK) | set(SPOOF) | set(PROC) | {"vkCreateGraphicsPipelines", "vkCreateComputePipelines", "vkCreatePipelineCache",
                                                 "vkDestroyPipelineCache", "vkCreateInstance"}
DRS_ONLY = {"vkCreateQueryPool", "vkGetQueryPoolResults"}
# the wrappers that depth capture itself needs (they feed vkshim_dd_* / vkshim_cap_*): kept in light mode while only the capture is on
def _hooktext(h):
    return h[1] if isinstance(h, tuple) else h
CAPNEED = {n for d in (DIAGV, DIAGR, DIAGP, DIAGPOST) for n, h in d.items() if any(k in _hooktext(h) for k in ("vkshim_dd_", "vkshim_cap_", "vkshim_taa_"))}
lines.append("static const unsigned char vkshim_pass[VKSHIM_COUNT] = {")
for n in names:
    if n in PACE:
        v = 5
    elif n in KEEP or not (n in wrapped_set or n in HOOKV):
        v = 0
    elif n in DD_ONLY:
        v = 3
    elif n in CAPNEED:
        v = 4
    elif n in DRS_ONLY:
        v = 2
    else:
        v = 1
    lines.append("    %d,   /* %s */" % (v, n))
lines.append("};")
lines.append("static int vkshim_is_light(void) {")
lines.append("    if (vkshim_light < 0) { const char *l = getenv(\"LAS_LIGHT\"); vkshim_light = (l && *l == '1'); }")
lines.append("    return vkshim_light;")
lines.append("}")
lines.append("static int vkshim_drs_on(void) { const char *e = getenv(\"LAS_DRS\"); return e && e[0] == '1'; }")
lines.append("static void vkshim_missing(void);")
lines.append("/* VK_GOOGLE_display_timing: the system loader answers these itself by reading its own swapchain record; on some phones")
lines.append(" * (PanVK on Android 16) that read hits a null pointer and the game dies. Answer from here instead: a fixed refresh and no history. */")
lines.append("static int vkshim_gt_refresh(long dev, long sc, uint64_t *out) { (void)dev; (void)sc; if (out) *out = 16666667ull; return 0; }")
lines.append("static int vkshim_gt_past(long dev, long sc, uint32_t *count, void *out) { (void)dev; (void)sc; (void)out; if (count) *count = 0; return 0; }")
lines.append("static void *vkshim_lookup(const char *n, void *real) {")
lines.append("    if (!real || !n) return real;")
lines.append("    if (!strcmp(n, \"vkGetRefreshCycleDurationGOOGLE\")) return (void *)vkshim_gt_refresh;")
lines.append("    if (!strcmp(n, \"vkGetPastPresentationTimingGOOGLE\")) return (void *)vkshim_gt_past;")
lines.append("    static int light = -1, drs = -1, dd = 0;")
lines.append("    if (light < 0) { dd = vkshim_dd_on(); light = vkshim_is_light() && !vkshim_dd_diag(); drs = vkshim_drs_on(); }")
lines.append("    for (int i = 0; i < VKSHIM_COUNT; i++)")
lines.append("        if (vkshim_wrap[i] && !strcmp(n, vkshim_names[i])) {")
lines.append("            const int pace = vkshim_pass[i] == 5 && vkshim_pace_on();")
lines.append("            if (light && vkshim_pass[i] && !(vkshim_pass[i] == 2 && drs) && !((vkshim_pass[i] == 3 || vkshim_pass[i] == 4) && dd) && !pace) return real;   /* light mode: no wrapper in between (depth capture and pacing keep only their own) */")
lines.append("            if (vkshim_pass[i] == 3 && !dd) return real;   /* only the depth diagnostic needs this one */")
lines.append("            /* the system loader does not export every function (extensions, newer core ones); our wrapper would jump to")
lines.append("             * nothing. Hand out the driver's own function for those. */")
lines.append("            if (vkshim_table[i] == (void *)vkshim_missing) {")
lines.append("                if (pace) { vkshim_fb[i] = real; return vkshim_wrap[i]; }   /* the queue lock must not be bypassed */")
lines.append("                static volatile int logged;")
lines.append("                if (logged < 12) { logged++; __android_log_print(ANDROID_LOG_INFO, \"GuestHost\", \"vkshim: %s is not exported by the loader, using the driver's own\", n); }")
lines.append("                if (!strcmp(n, \"vkGetPhysicalDeviceSurfaceCapabilities2KHR\")) { vkshim_fb[i] = real; return vkshim_wrap[i]; }   /* hooked: hide the surface rotation */")
lines.append("                return real;")
lines.append("            }")
lines.append("            return vkshim_wrap[i];")
lines.append("        }")
lines.append("    return real;")
lines.append("}")
for n in PROC:
    if n in idx:
        lines.append("__attribute__((visibility(\"default\"))) void *%s(long a0, const char *name) {" % n)
        lines.append("    void *r = ((vkshim_gpa)vkshim_table[%d])(a0, name);" % idx[n])
        lines.append("    return vkshim_lookup(name, r);")
        lines.append("}")
lines.append("")
lines.append("")
lines.append("static void vkshim_missing(void);")
lines.append('__attribute__((visibility("default"))) void *vkshim_real_proc(const char *n) {   /* a function of the opened loader, for cas.c */')
lines.append("    for (int i = 0; i < VKSHIM_COUNT; i++)")
lines.append("        if (!strcmp(n, vkshim_names[i])) return (vkshim_table[i] && vkshim_table[i] != (void *)vkshim_missing) ? vkshim_table[i] : 0;")
lines.append("    return 0;")
lines.append("}")
lines.append("static void vkshim_missing(void) {")
lines.append('    __android_log_print(ANDROID_LOG_ERROR, "vkshim", "call to a Vulkan function the driver does not provide");')
lines.append("    abort();")
lines.append("}")
lines.append("")
lines.append('__attribute__((visibility("default"))) int vkshim_total(void) { return VKSHIM_COUNT; }')
lines.append("")
lines.append('__attribute__((visibility("default"))) int vkshim_bind(void *handle) {')
lines.append("    int ok = 0;")
lines.append("    for (int i = 0; i < VKSHIM_COUNT; i++) {")
lines.append("        void *p = dlsym(handle, vkshim_names[i]);")
lines.append("        if (p) ok++;")
lines.append("        vkshim_table[i] = p ? p : (void *)vkshim_missing;")
lines.append("    }")
lines.append("    return ok;")
lines.append("}")

lines.append("")
lines.append("/* If the host published the custom-driver handle, bind as soon as this library loads.")
lines.append("   This lets a copy of the shim loaded in any linker namespace set itself up. */")
lines.append("__attribute__((constructor)) static void vkshim_autobind(void) {")
lines.append('    const char *s = getenv("VKSHIM_HANDLE");')
lines.append("    if (!s) return;")
lines.append("    void *h = (void *)(uintptr_t)strtoull(s, NULL, 16);")
lines.append("    if (h) vkshim_bind(h);")
lines.append("}")

with open(out, "w") as f:
    f.write("\n".join(lines) + "\n")
print("generated %d stubs, %d logging wrappers, %d spoof wrappers" % (len(names), len(wrapped), len([n for n in names if n in SPOOF])))

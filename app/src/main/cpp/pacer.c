/*
 * Frame pacing for frame generation (all engines). Without it the generated frames and the game's own are presented back to
 * back on the game's render thread: they reach the screen unevenly, and on some drivers the present holds the game up.
 *
 * Here a thread of its own presents them. The render thread submits everything, hands over the images with a fence and goes on;
 * the thread waits for the fence and then spreads the presents over the game's frame time: a new picture every T/N, T being
 * the game's recent frame time and N the multiplier. It uses no display timing extension (the system loader's crashes on some
 * phones), only the clock.
 *
 * The queue: Vulkan wants a VkQueue used by one thread at a time, so while pacing is on, every submit and present takes
 * vkshim_pace_lock (the game's own through the shim's wrappers, ours in sgsr.c and cas.c). vkshim_pace_flush waits until the
 * thread has nothing left, for the calls that idle the device or retire the swapchain. Acquiring is not locked: the thread
 * only presents images that were already acquired, and a lock around a blocking acquire could stop the presents it waits for.
 */
#include <android/log.h>
#include <errno.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <vulkan/vulkan.h>
#include "pacer.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "GuestHost", __VA_ARGS__)

extern int vkshim_lsfg_wanted(void);
extern void *vkshim_real_proc(const char *name);

#define RING 4            /* jobs that can be outstanding (the render thread allows one waiting besides the one in hand) */

static pthread_mutex_t q_mu;                          /* the queue */
static pthread_once_t q_once = PTHREAD_ONCE_INIT;
static pthread_mutex_t j_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t j_work = PTHREAD_COND_INITIALIZER, j_done = PTHREAD_COND_INITIALIZER;
static struct vkshim_pace_job jobs[RING];
static unsigned j_head, j_tail;                       /* pushed, finished */
static int started;
static int hurry;                                     /* the render thread is blocked until a group is done */
static int last_error;                                /* the newest failed present, for the render thread */

static VkDevice f_dev;
static VkFence fences[RING];
static unsigned fence_next;
static PFN_vkCreateFence CreateFence;
static PFN_vkDestroyFence DestroyFence;
static PFN_vkResetFences ResetFences;
static PFN_vkWaitForFences WaitForFences;
static PFN_vkQueueSubmit QueueSubmit;

static void q_init(void) {
    pthread_mutexattr_t a;
    pthread_mutexattr_init(&a);
    pthread_mutexattr_settype(&a, PTHREAD_MUTEX_RECURSIVE);
    pthread_mutex_init(&q_mu, &a);
}

int vkshim_pace_on(void) {
    static int on = -1;
    if (on < 0) {
        const char *e = getenv("LAS_FG_PACE");
        if (!e) return 0;                             /* not set yet: ask again next time */
        on = *e == '1' && vkshim_lsfg_wanted();
    }
    return on;
}

void vkshim_pace_lock(void) {
    if (!vkshim_pace_on()) return;
    pthread_once(&q_once, q_init);
    pthread_mutex_lock(&q_mu);
}

void vkshim_pace_unlock(void) {
    if (!vkshim_pace_on()) return;
    pthread_mutex_unlock(&q_mu);
}

static void wait_pending(unsigned most) {
    pthread_mutex_lock(&j_mu);
    while (j_head - j_tail > most) { hurry = 1; pthread_cond_wait(&j_done, &j_mu); }
    hurry = 0;
    pthread_mutex_unlock(&j_mu);
}

void vkshim_pace_wait(void) { if (started) wait_pending(1); }
void vkshim_pace_flush(void) { if (started) wait_pending(0); }

int vkshim_pace_error(void) { return __atomic_exchange_n(&last_error, 0, __ATOMIC_RELAXED); }

static int64_t now_ns(void) {
    struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000000000LL + t.tv_nsec;
}

static void sleep_until(int64_t at) {
    struct timespec t = { (time_t)(at / 1000000000LL), (long)(at % 1000000000LL) };
    while (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &t, NULL) == EINTR) { }
}

static void *present_thread(void *unused) {
    (void)unused;
    int64_t last_issue = 0, last_shown = 0, frame = 0;   /* frame: the game's frame time, smoothed */
    unsigned long n = 0; int64_t first = 0;
    for (;;) {
        pthread_mutex_lock(&j_mu);
        while (j_head == j_tail) pthread_cond_wait(&j_work, &j_mu);
        struct vkshim_pace_job j = jobs[j_tail % RING];
        pthread_mutex_unlock(&j_mu);

        if (j.fence) WaitForFences(f_dev, 1, &j.fence, VK_TRUE, 250000000ull);

        const int64_t gap = last_issue ? j.issue_ns - last_issue : 0;
        last_issue = j.issue_ns;
        if (gap <= 0 || gap > 250000000LL) { frame = 0; last_shown = 0; }      /* a start or a pause: nothing to go by */
        else frame = frame ? frame + (gap - frame) / 8 : gap;
        const int64_t step = (frame > 66000000LL ? 66000000LL : frame) / (int64_t)(j.count ? j.count : 1);

        /* the first picture of this group: now, but not closer than about one step to the last one shown */
        int64_t at = now_ns();
        if (last_shown && last_shown + step * 9 / 10 > at) {
            const int64_t due = last_shown + step * 9 / 10;
            at = due - at > step ? at + step : due;
        }
        for (uint32_t i = 0; i < j.count; i++) {
            pthread_mutex_lock(&j_mu);
            const int behind = hurry;                   /* we are holding the game up: show the rest at once */
            const int backlog = j_head - j_tail > 1;    /* the next frame is already waiting: catch up at half spacing */
            pthread_mutex_unlock(&j_mu);
            const int64_t due = at + (backlog ? step / 2 : step) * (int64_t)i;
            if (step && !behind && due > now_ns()) sleep_until(due);
            VkPresentInfoKHR p = { .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR, .waitSemaphoreCount = 1, .pWaitSemaphores = &j.wait[i],
                .swapchainCount = 1, .pSwapchains = &j.swapchain, .pImageIndices = &j.image[i] };
            const long r = j.present((long)j.queue, (long)&p);      /* takes the queue lock itself */
            if ((int)r < 0) __atomic_store_n(&last_error, (int)r, __ATOMIC_RELAXED);
            last_shown = now_ns();
            if (++n == 1) first = last_shown;
            if (n == 600) {
                LOGI("lsfg: pacing: a picture every %.2f ms on average over the last %lu", (double)(last_shown - first) / 1e6 / (double)(n - 1), n);
                n = 0;
            }
        }

        pthread_mutex_lock(&j_mu);
        j_tail++;
        pthread_cond_broadcast(&j_done);
        pthread_mutex_unlock(&j_mu);
    }
    return NULL;
}

/* Sets up the thread and this device's fences; 0 on success. Render thread, with nothing pending. */
static int start(VkDevice dev) {
    if (f_dev == dev && started) return 0;
    CreateFence = (PFN_vkCreateFence)vkshim_real_proc("vkCreateFence");
    DestroyFence = (PFN_vkDestroyFence)vkshim_real_proc("vkDestroyFence");
    ResetFences = (PFN_vkResetFences)vkshim_real_proc("vkResetFences");
    WaitForFences = (PFN_vkWaitForFences)vkshim_real_proc("vkWaitForFences");
    QueueSubmit = (PFN_vkQueueSubmit)vkshim_real_proc("vkQueueSubmit");
    if (!CreateFence || !DestroyFence || !ResetFences || !WaitForFences || !QueueSubmit) return -1;
    VkFenceCreateInfo fi = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    for (int i = 0; i < RING; i++) if (CreateFence(dev, &fi, NULL, &fences[i]) != VK_SUCCESS) return -1;
    f_dev = dev;
    if (!started) {
        pthread_t t;
        if (pthread_create(&t, NULL, present_thread, NULL) != 0) return -1;
        pthread_detach(t);
        started = 1;
        LOGI("lsfg: pacing on: frames are presented from their own thread");
    }
    return 0;
}

/* Called with the queue locked, after the job's last submit. Returns 0 when the job was taken. */
int vkshim_pace_push(VkDevice dev, struct vkshim_pace_job *j) {
    if (start(dev) != 0) return -1;
    const unsigned slot = fence_next++ % RING;
    /* an empty submit: its fence signals once everything submitted before it is done */
    if (ResetFences(dev, 1, &fences[slot]) != VK_SUCCESS || QueueSubmit(j->queue, 0, NULL, fences[slot]) != VK_SUCCESS) return -1;
    j->fence = fences[slot];
    j->issue_ns = now_ns();
    pthread_mutex_lock(&j_mu);
    jobs[j_head % RING] = *j;
    j_head++;
    pthread_cond_signal(&j_work);
    pthread_mutex_unlock(&j_mu);
    return 0;
}

/* The device is going away: its fences go first. */
void vkshim_pace_device_gone(VkDevice dev) {
    if (!started || dev != f_dev) return;
    wait_pending(0);
    for (int i = 0; i < RING; i++) if (fences[i]) { DestroyFence(dev, fences[i], NULL); fences[i] = VK_NULL_HANDLE; }
    f_dev = VK_NULL_HANDLE;
}

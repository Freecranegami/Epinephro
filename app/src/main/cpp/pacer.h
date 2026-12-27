/* Frame pacing for frame generation; see pacer.c. */
#pragma once
#include <stdint.h>
#include <vulkan/vulkan.h>

#define VKSHIM_PACE_MAX 4                       /* up to three generated frames and the game's own */

struct vkshim_pace_job {
    VkQueue queue;
    VkSwapchainKHR swapchain;
    long (*present)(long, long);                /* vkQueuePresentKHR (through the recorder's check) */
    uint32_t count;                             /* in display order, the game's own frame last */
    uint32_t image[VKSHIM_PACE_MAX];
    VkSemaphore wait[VKSHIM_PACE_MAX];
    VkFence fence;                              /* set by vkshim_pace_push */
    int64_t issue_ns;                           /* set by vkshim_pace_push */
};

int vkshim_pace_on(void);
void vkshim_pace_lock(void);
void vkshim_pace_unlock(void);
void vkshim_pace_wait(void);                    /* until at most one group is still waiting to be shown */
void vkshim_pace_flush(void);                   /* until everything handed over has been presented */
int vkshim_pace_push(VkDevice dev, struct vkshim_pace_job *job);
int vkshim_pace_error(void);                    /* a failed present's result, once; else 0 */
void vkshim_pace_device_gone(VkDevice dev);

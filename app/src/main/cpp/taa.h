/* Temporal anti-aliasing for any Vulkan game (LAS_TAA=1): a sub-pixel jitter on the scene's passes, block motion found from the
 * pictures themselves, and a temporal resolve written back into the game's image before anything else reads it. */
#include <vulkan/vulkan.h>
#include <stdint.h>

int vkshim_taa_wanted(void);

/* recording hooks (from the shim's wrappers) */
void vkshim_taa_begin(long cmd);                                        /* before a render pass / rendering begins */
void vkshim_taa_end(long cmd);                                          /* before it ends */
long vkshim_taa_viewport(long cmd, long first, long count, long p);     /* returns the viewports to pass on */

/* the resolve itself, for a swapchain of our own: images are left by the game in PRESENT_SRC and are left that way again */
typedef struct vkshim_taa vkshim_taa;
vkshim_taa *vkshim_taa_create(VkDevice dev, uint32_t family, VkFormat fmt, VkExtent2D size, uint32_t n, const VkImage *img, const VkImageView *view);
/* the command buffer that resolves image idx, to be submitted on q before anything reads it; NULL if TAA cannot run */
VkCommandBuffer vkshim_taa_frame(vkshim_taa *t, VkQueue q, uint32_t idx);
void vkshim_taa_destroy(vkshim_taa *t);

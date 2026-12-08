#pragma once

#include "VulkanRendererContext.h"
#include <cstdint>

/**
 * Two-pass Adreno 830 Vulkan Compute FSR1 (EASU + RCAS) upscaler.
 * Uses zero per-frame heap allocations; lazily allocates intermediate storage images
 * only when the destination resolution changes.
 */
class VulkanFsrCompute {
public:
    struct PushConstants {
        float srcW;
        float srcH;
        float invSrcW;
        float invSrcH;
        float dstW;
        float dstH;
        float invDstW;
        float invDstH;
        float sharpness;
        float pad;
    };

    VulkanFsrCompute() = default;
    ~VulkanFsrCompute();

    bool initialize(VkDevice device, VkPhysicalDevice physDevice, const VkTable& vk);
    void destroy();

    bool isReady() const { return easuPipeline_ != VK_NULL_HANDLE && rcasPipeline_ != VK_NULL_HANDLE; }

    /**
     * Records Pass 1 (EASU) + barrier + Pass 2 (RCAS) into the supplied command buffer.
     * Returns the VkImageView of the sharpened output image (in SHADER_READ_ONLY_OPTIMAL)
     * ready to blit/sample into the swapchain, or VK_NULL_HANDLE on failure.
     */
    VkImageView dispatch(
        VkCommandBuffer cb,
        VkImageView srcView,
        VkSampler srcSampler,
        uint32_t srcW,
        uint32_t srcH,
        uint32_t dstW,
        uint32_t dstH,
        float sharpness
    );

    VkImage outputImage() const { return rcasImage_; }

private:
    bool ensureTargets(uint32_t dstW, uint32_t dstH);
    void destroyTargets();
    uint32_t findMemoryType(uint32_t typeBits, VkMemoryPropertyFlags props) const;
    bool createStorageImage(uint32_t w, uint32_t h, VkImage& img, VkDeviceMemory& mem, VkImageView& view);

    VkDevice device_ = VK_NULL_HANDLE;
    VkPhysicalDevice physDevice_ = VK_NULL_HANDLE;
    VkTable vk_{};

    PFN_vkCreateComputePipelines pfnCreateComputePipelines_ = nullptr;
    PFN_vkCmdDispatch pfnCmdDispatch_ = nullptr;

    VkDescriptorSetLayout dsLayout_ = VK_NULL_HANDLE;
    VkPipelineLayout pipeLayout_ = VK_NULL_HANDLE;
    VkPipeline easuPipeline_ = VK_NULL_HANDLE;
    VkPipeline rcasPipeline_ = VK_NULL_HANDLE;
    VkDescriptorPool dsPool_ = VK_NULL_HANDLE;
    VkDescriptorSet easuDS_ = VK_NULL_HANDLE;
    VkDescriptorSet rcasDS_ = VK_NULL_HANDLE;
    VkSampler linearSampler_ = VK_NULL_HANDLE;

    uint32_t targetW_ = 0;
    uint32_t targetH_ = 0;
    VkImage easuImage_ = VK_NULL_HANDLE;
    VkDeviceMemory easuMem_ = VK_NULL_HANDLE;
    VkImageView easuView_ = VK_NULL_HANDLE;

    VkImage rcasImage_ = VK_NULL_HANDLE;
    VkDeviceMemory rcasMem_ = VK_NULL_HANDLE;
    VkImageView rcasView_ = VK_NULL_HANDLE;
};

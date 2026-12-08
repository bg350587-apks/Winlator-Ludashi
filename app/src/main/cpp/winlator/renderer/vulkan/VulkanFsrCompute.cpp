#include "VulkanFsrCompute.h"
#include "window_fsr_easu_comp.h"
#include "window_fsr_rcas_comp.h"

#include <android/log.h>
#include <algorithm>

#define FSR_TAG "Win11FsrCompute"

VulkanFsrCompute::~VulkanFsrCompute() {
    destroy();
}

bool VulkanFsrCompute::initialize(VkDevice device, VkPhysicalDevice physDevice, const VkTable& vk) {
    destroy();
    device_ = device;
    physDevice_ = physDevice;
    vk_ = vk;

    if (device_ == VK_NULL_HANDLE || vk_.GetDeviceProcAddr == nullptr) {
        return false;
    }

    pfnCreateComputePipelines_ = reinterpret_cast<PFN_vkCreateComputePipelines>(
        vk_.GetDeviceProcAddr(device_, "vkCreateComputePipelines"));
    pfnCmdDispatch_ = reinterpret_cast<PFN_vkCmdDispatch>(
        vk_.GetDeviceProcAddr(device_, "vkCmdDispatch"));
    if (!pfnCreateComputePipelines_ || !pfnCmdDispatch_) {
        __android_log_print(ANDROID_LOG_WARN, FSR_TAG, "Compute pipeline functions unavailable");
        return false;
    }

    // Binding 0: combined image sampler (input), Binding 1: storage image (output)
    VkDescriptorSetLayoutBinding bindings[2]{};
    bindings[0].binding = 0;
    bindings[0].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    bindings[0].descriptorCount = 1;
    bindings[0].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;

    bindings[1].binding = 1;
    bindings[1].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
    bindings[1].descriptorCount = 1;
    bindings[1].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;

    VkDescriptorSetLayoutCreateInfo dslInfo{};
    dslInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
    dslInfo.bindingCount = 2;
    dslInfo.pBindings = bindings;
    if (vk_.CreateDescriptorSetLayout(device_, &dslInfo, nullptr, &dsLayout_) != VK_SUCCESS) {
        destroy();
        return false;
    }

    VkPushConstantRange pcRange{};
    pcRange.stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
    pcRange.offset = 0;
    pcRange.size = sizeof(PushConstants);

    VkPipelineLayoutCreateInfo plInfo{};
    plInfo.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
    plInfo.setLayoutCount = 1;
    plInfo.pSetLayouts = &dsLayout_;
    plInfo.pushConstantRangeCount = 1;
    plInfo.pPushConstantRanges = &pcRange;
    if (vk_.CreatePipelineLayout(device_, &plInfo, nullptr, &pipeLayout_) != VK_SUCCESS) {
        destroy();
        return false;
    }

    auto makeComputePipeline = [&](const uint32_t* code, size_t codeBytes, VkPipeline& outPipe) -> bool {
        VkShaderModuleCreateInfo smInfo{};
        smInfo.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
        smInfo.codeSize = codeBytes;
        smInfo.pCode = code;
        VkShaderModule mod = VK_NULL_HANDLE;
        if (vk_.CreateShaderModule(device_, &smInfo, nullptr, &mod) != VK_SUCCESS) {
            return false;
        }
        VkComputePipelineCreateInfo cpInfo{};
        cpInfo.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
        cpInfo.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        cpInfo.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
        cpInfo.stage.module = mod;
        cpInfo.stage.pName = "main";
        cpInfo.layout = pipeLayout_;
        VkResult res = pfnCreateComputePipelines_(device_, VK_NULL_HANDLE, 1, &cpInfo, nullptr, &outPipe);
        vk_.DestroyShaderModule(device_, mod, nullptr);
        return res == VK_SUCCESS;
    };

    if (!makeComputePipeline(window_fsr_easu_comp_code, sizeof(window_fsr_easu_comp_code), easuPipeline_) ||
        !makeComputePipeline(window_fsr_rcas_comp_code, sizeof(window_fsr_rcas_comp_code), rcasPipeline_)) {
        __android_log_print(ANDROID_LOG_ERROR, FSR_TAG, "Failed to create FSR1 EASU/RCAS compute pipelines");
        destroy();
        return false;
    }

    VkDescriptorPoolSize poolSizes[2]{};
    poolSizes[0].type = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    poolSizes[0].descriptorCount = 2;
    poolSizes[1].type = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
    poolSizes[1].descriptorCount = 2;

    VkDescriptorPoolCreateInfo dpInfo{};
    dpInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    dpInfo.maxSets = 2;
    dpInfo.poolSizeCount = 2;
    dpInfo.pPoolSizes = poolSizes;
    if (vk_.CreateDescriptorPool(device_, &dpInfo, nullptr, &dsPool_) != VK_SUCCESS) {
        destroy();
        return false;
    }

    VkDescriptorSetLayout layouts[2] = {dsLayout_, dsLayout_};
    VkDescriptorSet sets[2]{};
    VkDescriptorSetAllocateInfo allocInfo{};
    allocInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
    allocInfo.descriptorPool = dsPool_;
    allocInfo.descriptorSetCount = 2;
    allocInfo.pSetLayouts = layouts;
    if (vk_.AllocateDescriptorSets(device_, &allocInfo, sets) != VK_SUCCESS) {
        destroy();
        return false;
    }
    easuDS_ = sets[0];
    rcasDS_ = sets[1];

    VkSamplerCreateInfo sampInfo{};
    sampInfo.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
    sampInfo.magFilter = VK_FILTER_LINEAR;
    sampInfo.minFilter = VK_FILTER_LINEAR;
    sampInfo.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
    sampInfo.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    sampInfo.addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    sampInfo.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    if (vk_.CreateSampler(device_, &sampInfo, nullptr, &linearSampler_) != VK_SUCCESS) {
        destroy();
        return false;
    }

    __android_log_print(ANDROID_LOG_INFO, FSR_TAG, "Initialized Adreno 830 Vulkan compute FSR1 (EASU+RCAS)");
    return true;
}

void VulkanFsrCompute::destroy() {
    destroyTargets();
    if (device_ != VK_NULL_HANDLE) {
        if (linearSampler_ != VK_NULL_HANDLE) vk_.DestroySampler(device_, linearSampler_, nullptr);
        if (dsPool_ != VK_NULL_HANDLE) vk_.DestroyDescriptorPool(device_, dsPool_, nullptr);
        if (easuPipeline_ != VK_NULL_HANDLE) vk_.DestroyPipeline(device_, easuPipeline_, nullptr);
        if (rcasPipeline_ != VK_NULL_HANDLE) vk_.DestroyPipeline(device_, rcasPipeline_, nullptr);
        if (pipeLayout_ != VK_NULL_HANDLE) vk_.DestroyPipelineLayout(device_, pipeLayout_, nullptr);
        if (dsLayout_ != VK_NULL_HANDLE) vk_.DestroyDescriptorSetLayout(device_, dsLayout_, nullptr);
    }
    linearSampler_ = VK_NULL_HANDLE;
    dsPool_ = VK_NULL_HANDLE;
    easuDS_ = VK_NULL_HANDLE;
    rcasDS_ = VK_NULL_HANDLE;
    easuPipeline_ = VK_NULL_HANDLE;
    rcasPipeline_ = VK_NULL_HANDLE;
    pipeLayout_ = VK_NULL_HANDLE;
    dsLayout_ = VK_NULL_HANDLE;
    device_ = VK_NULL_HANDLE;
}

void VulkanFsrCompute::destroyTargets() {
    if (device_ != VK_NULL_HANDLE) {
        if (easuView_ != VK_NULL_HANDLE) vk_.DestroyImageView(device_, easuView_, nullptr);
        if (easuImage_ != VK_NULL_HANDLE) vk_.DestroyImage(device_, easuImage_, nullptr);
        if (easuMem_ != VK_NULL_HANDLE) vk_.FreeMemory(device_, easuMem_, nullptr);
        if (rcasView_ != VK_NULL_HANDLE) vk_.DestroyImageView(device_, rcasView_, nullptr);
        if (rcasImage_ != VK_NULL_HANDLE) vk_.DestroyImage(device_, rcasImage_, nullptr);
        if (rcasMem_ != VK_NULL_HANDLE) vk_.FreeMemory(device_, rcasMem_, nullptr);
    }
    easuView_ = VK_NULL_HANDLE;
    easuImage_ = VK_NULL_HANDLE;
    easuMem_ = VK_NULL_HANDLE;
    rcasView_ = VK_NULL_HANDLE;
    rcasImage_ = VK_NULL_HANDLE;
    rcasMem_ = VK_NULL_HANDLE;
    targetW_ = 0;
    targetH_ = 0;
}

uint32_t VulkanFsrCompute::findMemoryType(uint32_t typeBits, VkMemoryPropertyFlags props) const {
    VkPhysicalDeviceMemoryProperties memProps{};
    vk_.GetPhysicalDeviceMemoryProperties(physDevice_, &memProps);
    for (uint32_t i = 0; i < memProps.memoryTypeCount; ++i) {
        if ((typeBits & (1u << i)) && (memProps.memoryTypes[i].propertyFlags & props) == props) {
            return i;
        }
    }
    return UINT32_MAX;
}

bool VulkanFsrCompute::createStorageImage(uint32_t w, uint32_t h, VkImage& img, VkDeviceMemory& mem, VkImageView& view) {
    VkImageCreateInfo imgInfo{};
    imgInfo.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    imgInfo.imageType = VK_IMAGE_TYPE_2D;
    imgInfo.format = VK_FORMAT_R8G8B8A8_UNORM;
    imgInfo.extent = {w, h, 1};
    imgInfo.mipLevels = 1;
    imgInfo.arrayLayers = 1;
    imgInfo.samples = VK_SAMPLE_COUNT_1_BIT;
    imgInfo.tiling = VK_IMAGE_TILING_OPTIMAL;
    imgInfo.usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
    imgInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    imgInfo.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

    if (vk_.CreateImage(device_, &imgInfo, nullptr, &img) != VK_SUCCESS) return false;

    VkMemoryRequirements req{};
    vk_.GetImageMemoryRequirements(device_, img, &req);
    uint32_t memType = findMemoryType(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (memType == UINT32_MAX) return false;

    VkMemoryAllocateInfo allocInfo{};
    allocInfo.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    allocInfo.allocationSize = req.size;
    allocInfo.memoryTypeIndex = memType;
    if (vk_.AllocateMemory(device_, &allocInfo, nullptr, &mem) != VK_SUCCESS) return false;
    if (vk_.BindImageMemory(device_, img, mem, 0) != VK_SUCCESS) return false;

    VkImageViewCreateInfo viewInfo{};
    viewInfo.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
    viewInfo.image = img;
    viewInfo.viewType = VK_IMAGE_VIEW_TYPE_2D;
    viewInfo.format = VK_FORMAT_R8G8B8A8_UNORM;
    viewInfo.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    return vk_.CreateImageView(device_, &viewInfo, nullptr, &view) == VK_SUCCESS;
}

bool VulkanFsrCompute::ensureTargets(uint32_t dstW, uint32_t dstH) {
    if (dstW == targetW_ && dstH == targetH_ && easuView_ != VK_NULL_HANDLE && rcasView_ != VK_NULL_HANDLE) {
        return true;
    }
    destroyTargets();
    if (!createStorageImage(dstW, dstH, easuImage_, easuMem_, easuView_) ||
        !createStorageImage(dstW, dstH, rcasImage_, rcasMem_, rcasView_)) {
        destroyTargets();
        return false;
    }
    targetW_ = dstW;
    targetH_ = dstH;
    return true;
}

VkImageView VulkanFsrCompute::dispatch(
    VkCommandBuffer cb,
    VkImageView srcView,
    VkSampler srcSampler,
    uint32_t srcW,
    uint32_t srcH,
    uint32_t dstW,
    uint32_t dstH,
    float sharpness
) {
    if (!isReady() || srcView == VK_NULL_HANDLE || srcW == 0 || srcH == 0 || dstW == 0 || dstH == 0) {
        return VK_NULL_HANDLE;
    }
    if (!ensureTargets(dstW, dstH)) {
        return VK_NULL_HANDLE;
    }

    VkSampler sampler = (srcSampler != VK_NULL_HANDLE) ? srcSampler : linearSampler_;

    // Update descriptors for Pass 1 (EASU) and Pass 2 (RCAS)
    VkDescriptorImageInfo easuSrcInfo{sampler, srcView, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
    VkDescriptorImageInfo easuDstInfo{VK_NULL_HANDLE, easuView_, VK_IMAGE_LAYOUT_GENERAL};
    VkDescriptorImageInfo rcasSrcInfo{linearSampler_, easuView_, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
    VkDescriptorImageInfo rcasDstInfo{VK_NULL_HANDLE, rcasView_, VK_IMAGE_LAYOUT_GENERAL};

    VkWriteDescriptorSet writes[4]{};
    writes[0].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    writes[0].dstSet = easuDS_;
    writes[0].dstBinding = 0;
    writes[0].descriptorCount = 1;
    writes[0].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    writes[0].pImageInfo = &easuSrcInfo;

    writes[1].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    writes[1].dstSet = easuDS_;
    writes[1].dstBinding = 1;
    writes[1].descriptorCount = 1;
    writes[1].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
    writes[1].pImageInfo = &easuDstInfo;

    writes[2].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    writes[2].dstSet = rcasDS_;
    writes[2].dstBinding = 0;
    writes[2].descriptorCount = 1;
    writes[2].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    writes[2].pImageInfo = &rcasSrcInfo;

    writes[3].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    writes[3].dstSet = rcasDS_;
    writes[3].dstBinding = 1;
    writes[3].descriptorCount = 1;
    writes[3].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
    writes[3].pImageInfo = &rcasDstInfo;

    vk_.UpdateDescriptorSets(device_, 4, writes, 0, nullptr);

    PushConstants pc{};
    pc.srcW = static_cast<float>(srcW);
    pc.srcH = static_cast<float>(srcH);
    pc.invSrcW = 1.0f / pc.srcW;
    pc.invSrcH = 1.0f / pc.srcH;
    pc.dstW = static_cast<float>(dstW);
    pc.dstH = static_cast<float>(dstH);
    pc.invDstW = 1.0f / pc.dstW;
    pc.invDstH = 1.0f / pc.dstH;
    pc.sharpness = std::clamp(sharpness, 0.0f, 1.0f);
    pc.pad = 0.0f;

    const uint32_t gx = (dstW + 7u) / 8u;
    const uint32_t gy = (dstH + 7u) / 8u;

    // Transition easuImage & rcasImage -> GENERAL
    VkImageMemoryBarrier preBarriers[2]{};
    for (int i = 0; i < 2; ++i) {
        preBarriers[i].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        preBarriers[i].oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        preBarriers[i].newLayout = VK_IMAGE_LAYOUT_GENERAL;
        preBarriers[i].srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        preBarriers[i].dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        preBarriers[i].image = (i == 0) ? easuImage_ : rcasImage_;
        preBarriers[i].subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        preBarriers[i].srcAccessMask = 0;
        preBarriers[i].dstAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    }
    vk_.CmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                           VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0,
                           0, nullptr, 0, nullptr, 2, preBarriers);

    // Pass 1: EASU
    vk_.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, easuPipeline_);
    vk_.CmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayout_, 0, 1, &easuDS_, 0, nullptr);
    vk_.CmdPushConstants(cb, pipeLayout_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
    pfnCmdDispatch_(cb, gx, gy, 1);

    // Barrier: easuImage GENERAL (write) -> SHADER_READ_ONLY_OPTIMAL (read)
    VkImageMemoryBarrier midBarrier{};
    midBarrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    midBarrier.oldLayout = VK_IMAGE_LAYOUT_GENERAL;
    midBarrier.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    midBarrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    midBarrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    midBarrier.image = easuImage_;
    midBarrier.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    midBarrier.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    midBarrier.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    vk_.CmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                           VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0,
                           0, nullptr, 0, nullptr, 1, &midBarrier);

    // Pass 2: RCAS
    vk_.CmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, rcasPipeline_);
    vk_.CmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayout_, 0, 1, &rcasDS_, 0, nullptr);
    vk_.CmdPushConstants(cb, pipeLayout_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(pc), &pc);
    pfnCmdDispatch_(cb, gx, gy, 1);

    // Barrier: rcasImage GENERAL (write) -> SHADER_READ_ONLY_OPTIMAL (fragment read / blit)
    VkImageMemoryBarrier postBarrier{};
    postBarrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    postBarrier.oldLayout = VK_IMAGE_LAYOUT_GENERAL;
    postBarrier.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    postBarrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    postBarrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    postBarrier.image = rcasImage_;
    postBarrier.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    postBarrier.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    postBarrier.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    vk_.CmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                           VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0,
                           0, nullptr, 0, nullptr, 1, &postBarrier);

    return rcasView_;
}

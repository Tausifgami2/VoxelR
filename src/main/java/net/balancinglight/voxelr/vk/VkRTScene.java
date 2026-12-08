package net.balancinglight.voxelr.vk;

import net.balancinglight.voxelr.VoxelRMod;
import net.balancinglight.voxelr.config.VoxelRConfig;
import net.balancinglight.voxelr.core.render.pipeline.LightDataStore;
import net.balancinglight.voxelr.core.world.ChunkNode;
import net.balancinglight.voxelr.core.world.LightSectionData;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.ARBDirectStateAccess;
import org.lwjgl.opengl.EXTMemoryObject;
import org.lwjgl.opengl.EXTMemoryObjectWin32;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.KHRAccelerationStructure;
import org.lwjgl.vulkan.KHRExternalMemoryWin32;
import org.lwjgl.vulkan.KHRRayTracingPipeline;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingPipelinePropertiesKHR;
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureBuildRangeInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureBuildSizesInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureCreateInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureDeviceAddressInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureGeometryAabbsDataKHR;
import org.lwjgl.vulkan.VkAccelerationStructureGeometryDataKHR;
import org.lwjgl.vulkan.VkAccelerationStructureGeometryInstancesDataKHR;
import org.lwjgl.vulkan.VkAccelerationStructureGeometryKHR;
import org.lwjgl.vulkan.VkAccelerationStructureGeometryTrianglesDataKHR;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkBufferDeviceAddressInfo;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDeviceOrHostAddressConstKHR;
import org.lwjgl.vulkan.VkDeviceOrHostAddressKHR;
import org.lwjgl.vulkan.VkExportMemoryAllocateInfo;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryDedicatedAllocateInfo;
import org.lwjgl.vulkan.VkMemoryGetWin32HandleInfoKHR;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructurePropertiesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkRayTracingPipelineCreateInfoKHR;
import org.lwjgl.vulkan.VkRayTracingShaderGroupCreateInfoKHR;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkStridedDeviceAddressRegionKHR;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.lwjgl.vulkan.VkWriteDescriptorSetAccelerationStructureKHR;

import java.nio.ByteOrder;
import java.nio.IntBuffer;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.lwjgl.opengl.GL11.GL_NO_ERROR;
import static org.lwjgl.opengl.GL30.GL_R32F;
import static org.lwjgl.opengl.GL31.GL_TEXTURE_BUFFER;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.system.MemoryUtil.memAlloc;
import static org.lwjgl.system.MemoryUtil.memAddress;
import static org.lwjgl.system.MemoryUtil.memByteBuffer;
import static org.lwjgl.system.MemoryUtil.memFree;
import static org.lwjgl.system.MemoryUtil.memSet;
import static org.lwjgl.system.MemoryUtil.memUTF8;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_GEOMETRY_TYPE_AABBS_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_GEOMETRY_TYPE_TRIANGLES_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_INDEX_TYPE_NONE_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_TRIANGLES_DATA_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_GEOMETRY_TYPE_INSTANCES_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_GEOMETRY_INSTANCE_FORCE_OPAQUE_BIT_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_SIZES_INFO_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_CREATE_INFO_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_DEVICE_ADDRESS_INFO_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_AABBS_DATA_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_INSTANCES_DATA_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_FEATURES_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_PROPERTIES_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET_ACCELERATION_STRUCTURE_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.vkCreateAccelerationStructureKHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.vkDestroyAccelerationStructureKHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.vkGetAccelerationStructureBuildSizesKHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.vkGetAccelerationStructureDeviceAddressKHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_PIPELINE_BIND_POINT_RAY_TRACING_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_BUFFER_USAGE_SHADER_BINDING_TABLE_BIT_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_RAY_TRACING_SHADER_GROUP_TYPE_GENERAL_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_RAY_TRACING_SHADER_GROUP_TYPE_PROCEDURAL_HIT_GROUP_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_SHADER_STAGE_CLOSEST_HIT_BIT_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_SHADER_STAGE_MISS_BIT_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_SHADER_UNUSED_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_TRACING_PIPELINE_PROPERTIES_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_STRUCTURE_TYPE_RAY_TRACING_PIPELINE_CREATE_INFO_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.VK_STRUCTURE_TYPE_RAY_TRACING_SHADER_GROUP_CREATE_INFO_KHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.vkCmdTraceRaysKHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.vkCreateRayTracingPipelinesKHR;
import static org.lwjgl.vulkan.KHRRayTracingPipeline.vkGetRayTracingShaderGroupHandlesKHR;
import static org.lwjgl.system.JNI.callPJJJJJJJJJJJV;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_TRANSFER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
import static org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT;
import static org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
import static org.lwjgl.vulkan.VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
import static org.lwjgl.vulkan.VK10.VK_COMPONENT_SWIZZLE_IDENTITY;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
import static org.lwjgl.vulkan.VK10.VK_FILTER_NEAREST;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R32G32B32_SFLOAT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_ASPECT_COLOR_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_UNDEFINED;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_TILING_OPTIMAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_TYPE_2D;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_VIEW_TYPE_2D;
import static org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
import static org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
import static org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT;
import static org.lwjgl.vulkan.VK10.VK_NULL_HANDLE;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_BIND_POINT_COMPUTE;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TRANSFER_BIT;
import static org.lwjgl.vulkan.VK10.VK_QUEUE_FAMILY_IGNORED;
import static org.lwjgl.vulkan.VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
import static org.lwjgl.vulkan.VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST;
import static org.lwjgl.vulkan.VK10.VK_SAMPLE_COUNT_1_BIT;
import static org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_COMPUTE_BIT;
import static org.lwjgl.vulkan.VK10.VK_SHARING_MODE_EXCLUSIVE;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
import static org.lwjgl.vulkan.VK10.VK_SUCCESS;
import static org.lwjgl.vulkan.VK10.VK_WHOLE_SIZE;
import static org.lwjgl.vulkan.VK10.vkAllocateDescriptorSets;
import static org.lwjgl.vulkan.VK10.vkAllocateMemory;
import static org.lwjgl.vulkan.VK10.vkBeginCommandBuffer;
import static org.lwjgl.vulkan.VK10.vkBindBufferMemory;
import static org.lwjgl.vulkan.VK10.vkCmdBindDescriptorSets;
import static org.lwjgl.vulkan.VK10.vkCmdBindPipeline;
import static org.lwjgl.vulkan.VK10.vkCmdCopyBuffer;
import static org.lwjgl.vulkan.VK10.vkCmdCopyBufferToImage;
import static org.lwjgl.vulkan.VK10.vkCmdDispatch;
import static org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier;
import static org.lwjgl.vulkan.VK10.vkCmdPushConstants;
import static org.lwjgl.vulkan.VK10.vkCreateBuffer;
import static org.lwjgl.vulkan.VK10.vkCreateComputePipelines;
import static org.lwjgl.vulkan.VK10.vkCreateDescriptorPool;
import static org.lwjgl.vulkan.VK10.vkCreateDescriptorSetLayout;
import static org.lwjgl.vulkan.VK10.vkCreateImage;
import static org.lwjgl.vulkan.VK10.vkCreateImageView;
import static org.lwjgl.vulkan.VK10.vkCreatePipelineLayout;
import static org.lwjgl.vulkan.VK10.vkCreateSampler;
import static org.lwjgl.vulkan.VK10.vkCreateShaderModule;
import static org.lwjgl.vulkan.VK10.vkDestroyBuffer;
import static org.lwjgl.vulkan.VK10.vkDestroyDescriptorPool;
import static org.lwjgl.vulkan.VK10.vkDestroyDescriptorSetLayout;
import static org.lwjgl.vulkan.VK10.vkDestroyImage;
import static org.lwjgl.vulkan.VK10.vkDestroyImageView;
import static org.lwjgl.vulkan.VK10.vkDestroyPipeline;
import static org.lwjgl.vulkan.VK10.vkDestroyPipelineLayout;
import static org.lwjgl.vulkan.VK10.vkDestroySampler;
import static org.lwjgl.vulkan.VK10.vkDestroyShaderModule;
import static org.lwjgl.vulkan.VK10.vkEndCommandBuffer;
import static org.lwjgl.vulkan.VK10.vkFreeMemory;
import static org.lwjgl.vulkan.VK10.vkGetBufferMemoryRequirements;
import static org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceMemoryProperties;
import static org.lwjgl.vulkan.VK10.vkMapMemory;
import static org.lwjgl.vulkan.VK10.vkUnmapMemory;
import static org.lwjgl.vulkan.VK10.vkUpdateDescriptorSets;
import static org.lwjgl.vulkan.VK11.VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT;
import static org.lwjgl.vulkan.VK11.VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO;
import static org.lwjgl.vulkan.VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT;
import static org.lwjgl.vulkan.VK12.VK_STRUCTURE_TYPE_BUFFER_DEVICE_ADDRESS_INFO;
import static org.lwjgl.vulkan.KHRExternalMemory.VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO_KHR;
import static org.lwjgl.vulkan.KHRExternalMemoryWin32.VK_STRUCTURE_TYPE_MEMORY_GET_WIN32_HANDLE_INFO_KHR;

/**
 * P1: Vulkan ray-tracing scene (BLAS per chunk section + one TLAS) traced from
 * the compute pass via VK_KHR_ray_query, writing the interop image that the GL
 * bridge draws as the corner overlay.
 *
 * Geometry: one AABB per solid voxel, baked in WORLD coordinates (identity
 * instance transform). The voxel-grid BVH follows the existing dirty-node
 * system: a section gets a BLAS built when the node loads, rebuilt when the
 * node is dirty, and freed when the node is removed. VK acceleration
 * structures are immutable, so a rebuild always means build-new-and-swap; the
 * old BLAS is destroyed after the new one is built (all work is synchronous).
 *
 * The TLAS is rebuilt whenever the BLAS set changes (instance list is the
 * cheap part; it is the standard "rebuild per change" pattern, not per frame
 * unless sections change).
 */
public final class VkRTScene implements VkInteropTest.FrameSource {

    private static final int SECTION = 16;
    private static final int AABB_BYTES = 24;      // 6 floats per VkAabbPositionsKHR

    // ==================================================================
    // BLOB-HUNT EXPERIMENT (temporary scaffolding — safe to remove).
    // When true, each section's BLAS is built from 12 axis-aligned
    // TRIANGLES per merged box instead of raw AABBs, and the query
    // shader accepts the driver's exact triangle hit (t + face decoded
    // from the triangle index) WITHOUT running the manual slab re-test.
    // Purpose: prove or disprove that the "blob" artifact originates in
    // the AABB intersection / manual re-test path. Flip to false to
    // restore the previous behavior byte-for-byte.
    // ==================================================================
    private static final boolean BLOB_HUNT_TRIANGLES = false;
    /** Bytes per box when BLOB_HUNT_TRIANGLES: 12 tris * 3 verts * vec3. */
    private static final int TRI_BYTES_PER_BOX = 12 * 3 * 12;
    private static final int INSTANCE_BYTES = 64;  // VkAccelerationStructureInstanceKHR
    // Default BLAS builds per frame; overridden by rtBuildBatch config (see
    // setCamera). 428k-section worlds need ~428k/batch frames to finish.
    private static final int MAX_BLAS_BUILDS_PER_FRAME = 256;
    private volatile int buildBatchPerFrame = MAX_BLAS_BUILDS_PER_FRAME;
    // Full-scale RT: every loaded section becomes part of the scene (no test
    // box, no radius gate). BLAS result memory comes from a grow-only pool so
    // the whole world is resident without hitting the driver's per-allocation
    // limit (maxMemoryAllocationCount). The cap only guards against truly
    // unbounded worlds; the test world (~428k sections) fits under it.
    private static final int RT_MAX_SECTIONS = 1_000_000;

    // AABB generation mode for each section's BLAS (spend:reward test):
    // 0 = per-section (one box, whole world fits ~50 MB, no exact block hits)
    // 1 = per-run    (one box per solid Y-run per column, exact hits, ~8-15 GB/world)
    // 2 = per-block + greedy merge (maximal solid boxes, exact hits, ~0.5-1 GB/world)
    // 3 = per-block, NO merge (one 1x1x1 AABB per solid cell; blob-isolation test)
    private static final int RT_AABB_MODE = 2;

    private final VulkanCore core;
    private final VkInteropTest bridge;
    private boolean failed;

    // BLAS per section, keyed by packed section coords (same pack as the grid).
    private static final class SectionGpu {
        long blas = VK_NULL_HANDLE;
        int chunkIdx = -1;   // BLAS result memory: index into blasChunks pool
        long blasOffset;     // byte offset of this BLAS inside its chunk
        long blasSize;       // actual measured BLAS size from vkGetAccelerationStructureBuildSizesKHR
        long deviceAddress;
        int aabbCount;
        int cy; // section column, for height-based shading in the trace
        int slot; // index into the block data + section meta buffers (0-based)
        long key; // packed section coords
    }
    private final Map<Long, SectionGpu> sections = new HashMap<>();
    private final List<ChunkNode> pending = new ArrayList<>();
    private final Set<Long> pendingKeys = new HashSet<>();
    // BLOB-HUNT: reverse maps for the center-probe CPU cross-check.
    private final Map<Long, Long> slotToKey = new HashMap<>();
    private final Map<Long, ChunkNode> keyToNode = new HashMap<>();
    private int totalPendingAabbs;
    private final Map<Long, Integer> pendingEstimate = new HashMap<>(); // key -> estimated AABBs (avoids re-reading live node buffers)

    // Transient AABB staging (host-visible): written host-side, consumed by
    // the batched BLAS builds, reused next batch.
    private long aabbBuffer = VK_NULL_HANDLE, aabbMemory = VK_NULL_HANDLE;
    private long aabbCapacityBytes;
    private long aabbMappedAddr;
    private long aabbDeviceBuffer = VK_NULL_HANDLE, aabbDeviceMemory = VK_NULL_HANDLE;
    private long aabbDeviceCapacityBytes;

    // One BLAS scratch buffer, reused across the sequential builds of a batch.
    private long blasScratchBuffer = VK_NULL_HANDLE, blasScratchMemory = VK_NULL_HANDLE;
    private long blasScratchBytes;

    // BLAS result memory pool: grow-only device buffers; every BLAS is a
    // slice of one chunk. Freeing a section just drops the slice; chunks are
    // released on world unload / destroy. This keeps the allocation count at
    // ~20 even for a whole-world scene (428k+ sections).
    private static final class BlasChunk {
        long buffer, memory, bytes, used;
    }
    private final List<BlasChunk> blasChunks = new ArrayList<>();

    /** Reserve a slot for a BLAS result of the given size; returns chunk index
     *  + byte offset via out, or false when a new chunk cannot be allocated. */
    private boolean allocBlasSlot(long size, long[] out) {
        size = (size + 255) & ~255L;
        for (int i = 0; i < blasChunks.size(); i++) {
            BlasChunk c = blasChunks.get(i);
            if (c.used + size <= c.bytes) { out[0] = i; out[1] = c.used; c.used += size; return true; }
        }
        long chunkBytes = Math.max(64L << 20, size);
        totalBlasChunkBytes += chunkBytes;
        long[] bm = createDeviceBuffer(chunkBytes,
            VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT);
        if (bm == null) { fail("create BLAS result chunk", -1); return false; }
        BlasChunk c = new BlasChunk();
        c.buffer = bm[0];
        c.memory = bm[1];
        c.bytes = chunkBytes;
        c.used = size;
        blasChunks.add(c);
        out[0] = blasChunks.size() - 1;
        out[1] = 0;
        return true;
    }

    private void freeBlasChunks() {
        for (BlasChunk c : blasChunks) destroyBufferAndMemory(c.buffer, c.memory);
        blasChunks.clear();
        totalBlasChunkBytes = 0;
    }

    // TLAS + instance list (host-visible instance buffer, rebuilt when dirty).
    private long tlas = VK_NULL_HANDLE;
    private long tlasBuffer = VK_NULL_HANDLE, tlasMemory = VK_NULL_HANDLE, tlasCapacityBytes;
    private long tlasScratchBuffer = VK_NULL_HANDLE, tlasScratchMemory = VK_NULL_HANDLE, tlasScratchBytes;
    private long instanceBuffer = VK_NULL_HANDLE, instanceMemory = VK_NULL_HANDLE;
    private long instanceMappedAddr;
    private int instanceCapacity;
    private boolean tlasDirty = true;
    private boolean tlasValid = false;
    private boolean firstBatchLogged;
    private boolean blasAddrLogged;
    private boolean scratchLogged;
    private long lastProgressNanos;
    private final long timeBaseNanos = System.nanoTime();

    // Camera position (world blocks), fed once per frame by the renderer.
    private double camX, camY, camZ;
    private boolean camSet;
    // Inverse view-projection (column-major, GL convention) matching the game
    // camera; the trace unprojects NDC through it so rays match the visible
    // frame. Identity until the renderer feeds a real camera.
    private final float[] invVp = new float[16];

    private boolean invVpSet;
    private volatile float traceMaxDist = 256f;
    // Resolution test override: >512 dispatches MORE rays than the fixed 512x512
    // output (stored region stays 512x512); measures whether RT cores or the
    // host pipeline cap fps. 0 disables the test (single 512x512 dispatch).
    private volatile int traceRes = 512;
    // Actual trace/output resolution = the interop image size (window-sized).
    private volatile int traceW = 512, traceH = 512;
    // When true the per-ray stats atomics are skipped (fps isolation test).
    private volatile boolean testNoStats = false;
    private volatile boolean testNoSample = false;
    // Per-section block payload (device-local, staged upload) + section meta
    // (grow-only host-visible):
    //  - blockData: 4096 shorts (raw block state ids) per slot, 8192 B/slot.
    //  - PALETTE: sections with <=16 distinct block states are stored packed
    //    (4-bit indices) in the block buffer at a fixed 2176 B/slot stride
    //    (blk*544u): [16xuint16 palette][4096x4bit indices (2048 B)]. Sections
    //    with >16 distinct states stay RAW (4096xuint16, 8192 B/slot) in a
    //    separate raw buffer at blk*2048u. meta vec4[1].z (offset 24) holds the
    //    palette count as a float (0 = raw, 1..16 = packed) so the shader
    //    selects the format without an extra dependent read.
    //  - sectionMeta: 2 x vec4 per slot. Vec4[0] = section origin xyz (world
    //    units) + cy in w; Vec4[1] = boxBase (x, as float) + boxCount (y).
    //    Slots are assigned at BLAS build time and never reused (test scale);
    //    the buffers only grow, so a section's payload never moves.
    private static final int BLOCK_BYTES_PER_SECTION = 4096 * 2;
    // PALETTE: packed slot = palette table (16 x uint16) + 4096 x 4-bit = 2080 B (520 uints).
    private static final int BLOCK_PACKED_PALETTE_BYTES = 16 * 2;
    private static final int BLOCK_PACKED_INDEX_BYTES = 4096 / 2; // 4 bits/cell
    private static final int BLOCK_PACKED_BYTES_PER_SECTION = BLOCK_PACKED_PALETTE_BYTES + BLOCK_PACKED_INDEX_BYTES; // 2080
    private static final int BLOCK_PACKED_STRIDE_BYTES = BLOCK_PACKED_BYTES_PER_SECTION; // 2080 = 520 uints
    private static final int BLOCK_RAW_STRIDE_BYTES = BLOCK_BYTES_PER_SECTION; // 8192
    private static final int PACKED_MAX_STATES = 4096;
    // This driver reads a storage buffer as zero EVERYWHERE once its byte size
    // reaches 2^32 (the prealloc test read slot 248 -> 0, an offset 2 MB in;
    // and the sample-on run died exactly at the 262144->524288 grow = 2^32 B).
    // Device-local did NOT fix it (this session died at the same grow). The
    // world only needs ~430k slots (428713 sections @ 120 chunks = 3.27 GiB),
    // so cap growth below the 4 GiB boundary instead of doubling into it.
    private static final long MAX_BLOCK_SLOTS = 500_000; // 3.81 GiB < 4 GiB
    private static final int META_BYTES_PER_SLOT = 32;

    // Block-id -> tint class (0=none, 1=grass, 2=foliage, 3=water), one uint
    // per 16-bit block state id. Per-slot biome tint: 3 x RGB565 uints per
    // slot (foliage, grass, water), same packing/order as the DDA's
    // chunkColors SSBO (chunkColors[slot*4], [+1], [+2], [+3]).
    private static final int TINT_BYTES = 65536 * 4;
    private static final int CHUNK_TINT_BYTES_PER_SLOT = 16;
    // A2 vanilla lighting (bindings 12-15). Light info = one uint per spatial
    // window cell (same layout/buildLightInfo bit packing as the GL path);
    // sky/block light = compact per-section 2048 B payloads in RT-OWNED slot
    // space (only sections that actually carry non-uniform data get a slot),
    // grown in allocBlockSlot alongside the block/meta buffers.
    private static final int LIGHT_BYTES_PER_SECTION = 2048;
    private static final int LIGHT_UINTS_PER_SECTION = LIGHT_BYTES_PER_SECTION / 4;
    private static final long LIGHT_UNIFORM_BYTES = 7 * 16; // vec4 uL[7] = 112 B
    private static final int LIGHT_START_SLOTS = 8192;
    private static final long LIGHT_REBUILD_INTERVAL_NANOS = 300_000_000L;
    // Block payload buffer, device-local (the host path on this driver
    // returns zero for mapped reads past the 4 GiB boundary). Payloads are
    // written to a host-visible staging buffer and copied into it in the
    // render cb before the trace dispatch.
    private long blockBuffer = VK_NULL_HANDLE, blockMemory = VK_NULL_HANDLE;
    // PALETTE raw spill: sections with >16 distinct states, 8192 B/slot. Grows
    // in lock-step (same slots) with blockBuffer; only ~13.5% of sections are raw.
    private long blockRawBuffer = VK_NULL_HANDLE, blockRawMemory = VK_NULL_HANDLE;
    private long blockStagingBuffer = VK_NULL_HANDLE, blockStagingMemory = VK_NULL_HANDLE;
    private long blockStagingMappedAddr;
    private long blockStagingCapacityBytes;
    private long blockStagingUsed;
    private long blockRawStagingBuffer = VK_NULL_HANDLE, blockRawStagingMemory = VK_NULL_HANDLE;
    private long blockRawStagingMappedAddr;
    private long blockRawStagingCapacityBytes;
    private long blockRawStagingUsed;
    private boolean blockRawHasPending;
    // Pending device uploads this frame: (srcOffsetInStaging, dstSlot).
    private final List<long[]> pendingBlockUploads = new ArrayList<>();
    // PALETTE raw spill: pending (srcOffsetInRawStaging, dstRawIndex).
    private final List<long[]> pendingRawUploads = new ArrayList<>();
    private long blockRawNextIndex; // compact sub-index of the next raw section;
    // Old device buffer awaiting a device-to-device grow copy; freed after
    // the frame's queue drain (postFrame).
    private long pendingGrowOldBuffer = VK_NULL_HANDLE, pendingGrowOldMemory = VK_NULL_HANDLE;
    private long pendingGrowBytes;
    private long pendingGrowOldRaw = VK_NULL_HANDLE, pendingGrowOldRawMemory = VK_NULL_HANDLE;
    private long pendingGrowRawBytes;
    private long blockRawCapacitySlots;
    private final List<long[]> retiredBuffers = new ArrayList<>();
    private long blockCapacitySlots;
    private long metaBuffer = VK_NULL_HANDLE, metaMemory = VK_NULL_HANDLE;
    private long metaMappedAddr;
    private long metaCapacitySlots;
    private long nextSlot;
    private boolean blockBuffersLogged;

    // Persistent per-section AABB bounds, grow-only host-visible: 2 x vec4 per
    // box (min.xyz, 0, max.xyz, 0), WORLD coordinates. The shader resolves an
    // AABB candidate (which has no valid T by spec) via the primitive index
    // into this pool and does its own ray-box test.
    private static final int BOX_BYTES = 32;
    private long boxPoolBuffer = VK_NULL_HANDLE, boxPoolMemory = VK_NULL_HANDLE;
    private long boxPoolMappedAddr;
    private long boxPoolCapacityBytes;
    private long boxPoolNext; // next free box index

    // Block id -> RGBA8 color LUT (65536 entries), uploaded once from the
    // game's atlas by the renderer; 0 = unknown block.
    private long lutBuffer = VK_NULL_HANDLE, lutMemory = VK_NULL_HANDLE;
    private long lutMappedAddr;
    private boolean lutUploaded;

    // Block-id -> tint class table (256 KB) + per-slot biome tint (3 RGB565
    // uints per slot), both host-visible; bindings 10/11.
    private long tintBuffer = VK_NULL_HANDLE, tintMemory = VK_NULL_HANDLE;
    private long tintMappedAddr;
    private long chunkTintBuffer = VK_NULL_HANDLE, chunkTintMemory = VK_NULL_HANDLE;
    private long chunkTintMappedAddr;
    private long chunkTintCapacitySlots;

    // Host-only transparency detector table (65536 bytes: 0 opaque, 1
    // cutout/cross, 2 water). NOT uploaded to the GPU and NOT used by the
    // geometry/shaders — feeds the transparent-block census only.
    private byte[] blockTransparency;

    // A2 vanilla lighting buffers (bindings 12-15), all host-visible:
    // 12 LightUniform (7 x vec4, rewritten every frame from the renderer),
    // 13 LightInfo words (window cells, rebuilt rate-limited),
    // 14/15 SkyLight/BlockLight (compact RT light-slot space).
    private long lightUniformBuffer = VK_NULL_HANDLE, lightUniformMemory = VK_NULL_HANDLE;
    private long lightUniformMappedAddr;
    private long lightInfoBuffer = VK_NULL_HANDLE, lightInfoMemory = VK_NULL_HANDLE;
    private long lightInfoMappedAddr;
    private long lightInfoBytes; // capacity in bytes
    private long skyLightBuffer = VK_NULL_HANDLE, skyLightMemory = VK_NULL_HANDLE;
    private long skyLightMappedAddr;
    private long blockLightBuffer = VK_NULL_HANDLE, blockLightMemory = VK_NULL_HANDLE;
    private long blockLightMappedAddr;
    private long lightCapacitySlots;
    // Compact light-slot allocator: RT sections that carry non-uniform light
    // data claim a slot here (independent of the GL slot space and of the
    // block-data slot). Freed slots recycle.
    private final Map<Long, Integer> lightSlotByKey = new HashMap<>();
    // Last copied data-revision per section, keyed by VkRTScene pack key.
    private final Map<Long, Integer> lightRevByKey = new HashMap<>();
    private long nextLightSlot;
    private final java.util.ArrayDeque<Integer> lightFreeSlots = new java.util.ArrayDeque<>(256);

    // Spatial light window state (mirrors the DDA's math exactly):
    // uL[4] = (originCx, originCz, originCy), uL[5] = (sizeX, sizeZ, sizeY).
    private int lightOriginCx, lightOriginCz, lightOriginCy;
    private int lightSizeX, lightSizeZ, lightSizeY;
    private int lightWordsPlayerCx = Integer.MIN_VALUE, lightWordsPlayerCz = Integer.MIN_VALUE;
    private long lastLightWordsNanos;
    private boolean lightWordsDirty;
    // Per-frame light uniforms pushed by VoxelRenderer (mirrors the DDA's
    // u_BlockFactor/u_SkyFactor/u_SkyLightColor/u_AmbientLight/u_DimAmbient/
    // u_BrightnessFactor/u_FogNear/u_FogFar/u_HideFog/u_SmoothLighting).
    private float lightBlockFactor, lightSkyFactor, lightDimAmbient, lightBrightness;
    private float lightSkyR, lightSkyG, lightSkyB, lightAmbient;
    private float lightFogNear, lightFogFar;
    private boolean lightHideFog, lightSmoothLighting;
    private LightDataStore lightDataStore;

    // Real-texture support: block-state x 6-face sprite UV rects in a
    // host-visible storage buffer + the block atlas itself as a device-local
    // sampled image. Written descriptors (bindings 8/9) guard against the
    // shader running before/without a texture upload (flat LUT fallback).
    private static final long UV_BUFFER_BYTES = 65536L * 6 * 16;
    private long uvBuffer = VK_NULL_HANDLE, uvMemory = VK_NULL_HANDLE;
    private long uvMappedAddr;
    private boolean uvUploaded;
    private long atlasImage = VK_NULL_HANDLE, atlasMemory = VK_NULL_HANDLE;
    private long atlasView = VK_NULL_HANDLE, atlasSampler = VK_NULL_HANDLE;
    private int atlasWidth = 1, atlasHeight = 1;
    private boolean atlasUploaded;
    /** True only when real atlas pixels made it to GPU; uUseTexture gates on
     *  this so a failed download falls back to flat colors, not garbage. */
    private boolean atlasUsable;
    private boolean textureBindingsReady;

    // RT prepass: per-pixel first-non-air distance (R32F, 512x512) written by
    // the trace and exported to GL so the DDA march can jump empty space.
    // The GL buffer + R32F buffer texture are imported from the same
    // device-local memory (win32 opaque handle, like the interop image).
    private long prepassBuffer = VK_NULL_HANDLE, prepassMemory = VK_NULL_HANDLE;
    private long prepassSizeBytes;
    private long prepassExportedHandle;
    private int prepassGlBuf = 0;
    private int prepassGlTex = 0;
    private int prepassGlMem = 0;
    private boolean prepassOk;

    // Metrics for the spend:reward test.
    private long totalBuiltAabbs;
    private long totalBlasUsedBytes;    // sum of actual BLAS sizes (live sections)
    private long totalBlasChunkBytes;   // total device memory allocated for BLAS chunks

    // Per-frame trace stats (64 B: rays, candidates, hits, centerDist,
    // downDist, camX/camY/camZ, pc time/X/Y/Z as received, downCands,
    // downT), host-visible; reset before each dispatch, read back in
    // postFrame().
    private long statsBuffer = VK_NULL_HANDLE, statsMemory = VK_NULL_HANDLE;
    private long statsMappedAddr;
    private int statsFrames;
    private long statRays, statCands, statHits;
    private long statCenterBits;
    private boolean traceRan;

    /** F12-gated RT pipeline profiler (see VkRTProfiler). */
    private final VkRTProfiler profiler = new VkRTProfiler();

    public VkRTProfiler getProfiler() { return profiler; }

    /**
     * Total device-local (VRAM) bytes currently committed by the Vulkan RT
     * path. Includes the persistent SSBOs (block data, meta, box pool, LUT,
     * tint, chunk tint, light), the transient staging buffers, the scratch
     * buffers, and the acceleration structures (BLAS + BLAS chunk slabs +
     * TLAS). All fields are grow-only capacities, updated under the render
     * thread, so this is read from the render thread (the debug overlay).
     */
    public long getDeviceMemoryBytes() {
        long total = 0L;
        if (blockBuffer != VK_NULL_HANDLE)
            total += blockCapacitySlots * (long) BLOCK_PACKED_STRIDE_BYTES;
        if (blockRawBuffer != VK_NULL_HANDLE)
            total += blockRawCapacitySlots * (long) BLOCK_RAW_STRIDE_BYTES;
        if (blockStagingBuffer != VK_NULL_HANDLE)
            total += blockStagingCapacityBytes;
        if (blockRawStagingBuffer != VK_NULL_HANDLE)
            total += blockRawStagingCapacityBytes;
        if (metaBuffer != VK_NULL_HANDLE)
            total += metaCapacitySlots * (long) META_BYTES_PER_SLOT;
        if (boxPoolBuffer != VK_NULL_HANDLE)
            total += boxPoolCapacityBytes;
        // LUT (65536 x RGBA8) + tint class table (256 KB).
        if (lutBuffer != VK_NULL_HANDLE) total += (1L << 16) * 4L;
        if (tintBuffer != VK_NULL_HANDLE) total += 256L * 1024L;
        if (chunkTintBuffer != VK_NULL_HANDLE)
            total += chunkTintCapacitySlots * (long) CHUNK_TINT_BYTES_PER_SLOT;
        if (lightUniformBuffer != VK_NULL_HANDLE) total += 7L * 4L * 4L;
        if (lightInfoBuffer != VK_NULL_HANDLE) total += lightInfoBytes;
        if (skyLightBuffer != VK_NULL_HANDLE)
            total += lightCapacitySlots * (long) LIGHT_BYTES_PER_SECTION;
        if (blockLightBuffer != VK_NULL_HANDLE)
            total += lightCapacitySlots * (long) LIGHT_BYTES_PER_SECTION;
        // Transient AABB geometry staging (host + device).
        if (aabbBuffer != VK_NULL_HANDLE) total += aabbCapacityBytes;
        if (aabbDeviceBuffer != VK_NULL_HANDLE) total += aabbDeviceCapacityBytes;
        if (instanceBuffer != VK_NULL_HANDLE) total += instanceCapacity * (long) INSTANCE_BYTES;
        // Acceleration structures + scratch.
        if (blasScratchBuffer != VK_NULL_HANDLE) total += blasScratchBytes;
        total += totalBlasChunkBytes;
        if (tlasBuffer != VK_NULL_HANDLE) total += tlasCapacityBytes;
        if (tlasScratchBuffer != VK_NULL_HANDLE) total += tlasScratchBytes;
        return total;
    }

    // ---- Temporary palette-entropy histogram (distinct block states per
    // section). Accumulated in allocBlockSlot, logged once in postFrame when
    // the initial load settles. Removed after the palette design is decided. ----
    private final int[] blockTypeHistogram = new int[4097];
    private long blockTypeHistogramSections;
    private boolean blockTypeHistogramLogged;
    private int paletteSelfCheck; // host-side encode round-trip checks before deploy
    // TEMP (cross-block RT geometry): tally of cross/triangle blocks across all
    // allocated sections, to size the future triangle vertex buffer + BLAS.
    private long crossBlockCount;
    private long crossBlockSectionCount;

    /** Transparent (cutout/water) cell census: total cells + sections that
     *  contain at least one, for sizing a triangle-based transparency build. */
    private long transparentBlockCount;
    private long transparentBlockSectionCount;

    // Ray-query compute pipeline
    private long descSetLayout = VK_NULL_HANDLE;
    private long descPool = VK_NULL_HANDLE;
    private long descSet = VK_NULL_HANDLE;
    private long pipelineLayout = VK_NULL_HANDLE;
    private long pipeline = VK_NULL_HANDLE;
    private long shaderModule = VK_NULL_HANDLE;
    private long imageViewCached = VK_NULL_HANDLE;
    // RT pipeline (VK_KHR_ray_tracing_pipeline): hardware nearest-hit path.
    // Shares the SAME descriptor set + push constants as the ray-query compute
    // path; the driver finds the closest confirmed hit and invokes the
    // closest-hit shader once per ray (no per-candidate shader loop).
    private long rtPipeline = VK_NULL_HANDLE;
    private long rtRaygenModule = VK_NULL_HANDLE, rtMissModule = VK_NULL_HANDLE, rtChitModule = VK_NULL_HANDLE;
    private long rtSbtBuffer = VK_NULL_HANDLE, rtSbtMemory = VK_NULL_HANDLE;
    private long rtSbtDeviceAddress;
    private long rtSbtHandleSize = 32;
    private int rtSbtStride = 64;
    private boolean rtTraceOk;
// uTime(4) + uCamPos(12) + uInvVp(64) + uMaxDist(4) + uRes(4) + uTestNoStats(4) + uTestNoSample(4) + uUseTexture(4) = 100 bytes.
    private final ByteBuffer pushConsts = memAlloc(108).order(ByteOrder.nativeOrder());

    private int minScratchAlignment = 256;

    private VkRTScene(VulkanCore core, VkInteropTest bridge) {
        this.core = core;
        this.bridge = bridge;
    }

    /** Create + init; returns null (and logs) on any failure. */
    public static VkRTScene tryCreate(VkInteropTest bridge) {
        VulkanCore core = VulkanCore.get();
        if (core == null) return null;
        if (!core.accelStructure || !core.rayQuery) {
            VoxelRMod.LOGGER.warn("[VoxelR][vk] RT scene disabled (accel={} rayQuery={})",
                core.accelStructure, core.rayQuery);
            return null;
        }
        VkRTScene s = new VkRTScene(core, bridge);
        try {
            if (!s.init()) return null;
        } catch (Throwable t) {
            s.failed = true;
            VoxelRMod.LOGGER.warn("[VoxelR][vk] RT scene init failed: {}", t.toString());
            s.destroy();
            return null;
        }
        VoxelRMod.LOGGER.info("[VoxelR][vk] RT scene up: BLAS-per-section + TLAS + ray query (full-scale, cap={} sections)", RT_MAX_SECTIONS);
        return s;
    }

    private boolean init() {
        queryScratchAlignment();
        if (!ensureInstanceBuffer(4096)) return false;
long[] s = createMappedBuffer(368,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        if (s == null) return false;
        statsBuffer = s[0];
        statsMemory = s[1];
        statsMappedAddr = s[2];
        traceW = bridge.getWidth();
        traceH = bridge.getHeight();
        createPrepass(traceW, traceH);
        initPipeline();
        return !failed;
    }

    /** R32F buffer texture over the exported prepass memory (0 = unavailable). */
    public int getPrepassGlTex() { return prepassGlTex; }

    /** Prepass dimensions (equals the trace/output resolution). */
    public int getPrepassWidth()  { return prepassOk ? traceW : 0; }
    public int getPrepassHeight() { return prepassOk ? traceH : 0; }

    /** Creates the w x h R32F prepass buffer (exportable device-local
     *  memory), exports a win32 handle, and imports it into GL as a buffer
     *  + R32F buffer texture for the DDA march. Best-effort: a GL import
     *  failure only disables the prepass, never the RT scene itself. */
    private void createPrepass(int w, int h) {
        try (MemoryStack stack = stackPush()) {
            prepassSizeBytes = (long) w * h * 4L;
            VkBufferCreateInfo bci = VkBufferCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                .size(prepassSizeBytes)
                .usage(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            LongBuffer pBuf = stack.mallocLong(1);
            int err = vkCreateBuffer(core.getDevice(), bci, null, pBuf);
            if (err != VK_SUCCESS) { fail("vkCreateBuffer(prepass)", err); return; }
            prepassBuffer = pBuf.get(0);

            VkMemoryRequirements reqs = VkMemoryRequirements.calloc(stack);
            vkGetBufferMemoryRequirements(core.getDevice(), prepassBuffer, reqs);
            // NVIDIA's GL import derives the memory object's size from the
            // underlying allocation; bind GL storage with the SAME size.
            prepassSizeBytes = reqs.size();
            VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.calloc(stack);
            vkGetPhysicalDeviceMemoryProperties(core.getPhysicalDevice(), memProps);
            int memType = -1;
            int typeBits = (int) reqs.memoryTypeBits();
            for (int i = 0; i < memProps.memoryTypeCount(); i++) {
                if ((typeBits & (1 << i)) != 0 &&
                    (memProps.memoryTypes().get(i).propertyFlags() & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0) {
                    memType = i;
                    break;
                }
            }
            if (memType < 0) { fail("no device-local memory type for prepass", -1); return; }

            VkExportMemoryAllocateInfo exportInfo = VkExportMemoryAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO_KHR)
                .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
            // NVIDIA's GL import rejects non-dedicated allocations (same as the
            // interop image path), so make this block dedicated to the buffer.
            VkMemoryDedicatedAllocateInfo dedicatedInfo = VkMemoryDedicatedAllocateInfo.calloc(stack)
                .sType(VK11.VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO)
                .buffer(prepassBuffer);
            dedicatedInfo.pNext(exportInfo.address());
            VkMemoryAllocateInfo mai = VkMemoryAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                .allocationSize(reqs.size())
                .memoryTypeIndex(memType);
            mai.pNext(dedicatedInfo.address());
            LongBuffer pMem = stack.mallocLong(1);
            err = vkAllocateMemory(core.getDevice(), mai, null, pMem);
            if (err != VK_SUCCESS) { fail("vkAllocateMemory(prepass)", err); return; }
            prepassMemory = pMem.get(0);
            err = vkBindBufferMemory(core.getDevice(), prepassBuffer, prepassMemory, 0);
            if (err != VK_SUCCESS) { fail("vkBindBufferMemory(prepass)", err); return; }

            VkMemoryGetWin32HandleInfoKHR getInfo = VkMemoryGetWin32HandleInfoKHR.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_MEMORY_GET_WIN32_HANDLE_INFO_KHR)
                .memory(prepassMemory)
                .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
            PointerBuffer pHandle = stack.callocPointer(1);
            err = KHRExternalMemoryWin32.vkGetMemoryWin32HandleKHR(core.getDevice(), getInfo, pHandle);
            if (err != VK_SUCCESS) { fail("vkGetMemoryWin32HandleKHR(prepass)", err); return; }
            prepassExportedHandle = pHandle.get(0);
        } catch (Throwable t) {
            failed = true;
            VoxelRMod.LOGGER.warn("[VoxelR][vk] prepass buffer create failed: {}", t.toString());
            return;
        }
        importPrepassToGl();
    }

    private void importPrepassToGl() {
        try {
            prepassGlMem = EXTMemoryObject.glCreateMemoryObjectsEXT();
            if (prepassGlMem == 0) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] glCreateMemoryObjectsEXT(prepass) failed; prepass disabled");
                return;
            }
            EXTMemoryObject.glMemoryObjectParameteriEXT(prepassGlMem,
                EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, GL11.GL_TRUE);
            EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(prepassGlMem, prepassSizeBytes,
                EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, prepassExportedHandle);
            int e = GL11.glGetError();
            if (e != GL_NO_ERROR) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] glImportMemoryWin32HandleEXT(prepass) error 0x{}; prepass disabled",
                    Integer.toHexString(e));
                return;
            }
            prepassGlBuf = ARBDirectStateAccess.glCreateBuffers();
            EXTMemoryObject.glNamedBufferStorageMemEXT(prepassGlBuf, prepassSizeBytes, prepassGlMem, 0);
            e = GL11.glGetError();
            if (e != GL_NO_ERROR) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] glNamedBufferStorageMemEXT(prepass) error 0x{}; prepass disabled",
                    Integer.toHexString(e));
                return;
            }
            prepassGlTex = ARBDirectStateAccess.glCreateTextures(GL_TEXTURE_BUFFER);
            ARBDirectStateAccess.glTextureBuffer(prepassGlTex, GL_R32F, prepassGlBuf);
            e = GL11.glGetError();
            if (e != GL_NO_ERROR) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] glTextureBuffer(prepass) error 0x{}; prepass disabled",
                    Integer.toHexString(e));
                return;
            }
            prepassOk = true;
            VoxelRMod.LOGGER.info("[VoxelR][vk] RT prepass up: VkBuffer {} B -> GL buffer {} tex {} (handle 0x{})",
                prepassSizeBytes, prepassGlBuf, prepassGlTex, Long.toHexString(prepassExportedHandle));
        } catch (Throwable t) {
            VoxelRMod.LOGGER.warn("[VoxelR][vk] prepass GL import failed; prepass disabled: {}", t.toString());
        }
    }

    /** Drop the GL prepass objects (buffer, texture, memory object). */
    private void destroyPrepassGl() {
        if (prepassGlTex > 0) { try { GL20.glDeleteTextures(prepassGlTex); } catch (Throwable ignored) {} prepassGlTex = 0; }
        if (prepassGlBuf > 0) { try { GL15.glDeleteBuffers(prepassGlBuf); } catch (Throwable ignored) {} prepassGlBuf = 0; }
        if (prepassGlMem > 0) { try { EXTMemoryObject.glDeleteMemoryObjectsEXT(prepassGlMem); } catch (Throwable ignored) {} prepassGlMem = 0; }
        prepassOk = false;
    }

    /** Drop the Vulkan prepass buffer + memory (GL side destroyed first). */
    private void destroyPrepass() {
        destroyPrepassGl();
        if (prepassBuffer != VK_NULL_HANDLE) { vkDestroyBuffer(core.getDevice(), prepassBuffer, null); prepassBuffer = VK_NULL_HANDLE; }
        if (prepassMemory != VK_NULL_HANDLE) { vkFreeMemory(core.getDevice(), prepassMemory, null); prepassMemory = VK_NULL_HANDLE; }
        prepassExportedHandle = 0;
    }

    /** Rebuild the prepass at a new size (used on window resize). */
    private void rebuildPrepass(int w, int h) {
        destroyPrepass();
        createPrepass(w, h);
    }

    /** Called by the renderer BEFORE the trace each frame, when the window
     *  size changed: resize the interop image (VkInteropTest.resize) and
     *  rebuild the prepass at the new resolution. The descriptor set binding
     *  for the output image is rewritten in render() when the view changes. */
    public void updateResolution(int w, int h) {
        w = Math.max(16, w);
        h = Math.max(16, h);
        if (w == traceW && h == traceH) return;
        if (!bridge.resize(w, h)) return;
        traceW = w;
        traceH = h;
        rebuildPrepass(w, h);
        // The rebuilt prepass has a NEW VkBuffer; re-point descSet binding 7
        // at it BEFORE any trace runs (the old handle is destroyed; writing
        // through the stale descriptor into freed memory would lose the
        // device).
        rewritePrepassBinding();
        VoxelRMod.LOGGER.info("[VoxelR][vk] RT resolution now {}x{}", traceW, traceH);
    }

    /** Re-point descSet binding 7 (prepass buffer) at the current prepass
     *  buffer; called when the prepass was rebuilt (resize) or recreated. */
    private void rewritePrepassBinding() {
        if (descSet == VK_NULL_HANDLE || prepassBuffer == VK_NULL_HANDLE) return;
        try (MemoryStack stack = stackPush()) {
            VkDescriptorBufferInfo.Buffer info = VkDescriptorBufferInfo.calloc(1, stack);
            info.get(0).buffer(prepassBuffer).offset(0).range(VK10.VK_WHOLE_SIZE);
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(1, stack)
                .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                .dstSet(descSet)
                .dstBinding(7)
                .dstArrayElement(0)
                .descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .pBufferInfo(info);
            vkUpdateDescriptorSets(core.getDevice(), writes, null);
        }
    }

    /** Re-point descSet binding 0 (output image) at the bridge's current
     *  image view; called when the interop image was recreated on resize. */
    private void rewriteOutputBinding() {
        if (descSet == VK_NULL_HANDLE || imageViewCached == VK_NULL_HANDLE) return;
        try (MemoryStack stack = stackPush()) {
            VkDescriptorImageInfo.Buffer dii = VkDescriptorImageInfo.calloc(1, stack)
                .sampler(0)
                .imageView(imageViewCached)
                .imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(1, stack)
                .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                .dstSet(descSet)
                .dstBinding(0)
                .dstArrayElement(0)
                .descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .pImageInfo(dii);
            vkUpdateDescriptorSets(core.getDevice(), writes, null);
        }
    }

    // ------------------------------------------------------------------
    // Public API (render-thread; all GPU work is synchronous)
    // ------------------------------------------------------------------

    /** A dirty (or newly loaded) non-air section: rebuild its BLAS. */
    public void onNodeChanged(ChunkNode node) {
        if (failed) return;
        if (node.isAir()) { onNodeRemoved(node); return; }
        if (!inRadius(node)) return; // outside RT coverage box: never queue it
        long key = pack(node.cx, node.cy, node.cz);
        if (!pendingKeys.add(key)) return; // already queued this frame
        pending.add(node);
        int est = estimateAabbs(node);
        pendingEstimate.put(key, est);
        totalPendingAabbs += est;
        tlasDirty = true;
    }

    /** Camera position in world blocks; the RT scene is kept around it. */
    public void setCamera(double x, double y, double z) {
        camX = x; camY = y; camZ = z;
        camSet = true;
    }

    /** Camera + inverse of (projection * viewRotation) — deliberately WITHOUT
     *  the camera translation, so the trace unprojects each pixel straight to a
     *  world direction (same convention as the DDA's u_InverseDirProjection).
     *  An inverse that includes the position would force the shader to subtract
     *  the ~1000-valued f32 camera from the unprojected point and corrupt the
     *  direction at far range. */
    public void setCamera(double x, double y, double z, float[] invVp16) {
        camX = x; camY = y; camZ = z;
        camSet = true;
        float md = net.balancinglight.voxelr.config.VoxelRConfig.get().rtMaxDist;
        if (md > 4f) traceMaxDist = md;
        int tr = net.balancinglight.voxelr.config.VoxelRConfig.get().rtTestRes;
        traceRes = (tr >= 16) ? tr : 512;
        testNoStats = net.balancinglight.voxelr.config.VoxelRConfig.get().rtNoStats;
        testNoSample = net.balancinglight.voxelr.config.VoxelRConfig.get().rtNoSample;
        int bb = net.balancinglight.voxelr.config.VoxelRConfig.get().rtBuildBatch;
        buildBatchPerFrame = (bb >= 1) ? bb : MAX_BLAS_BUILDS_PER_FRAME;
        if (invVp16 != null && invVp16.length == 16) {
            System.arraycopy(invVp16, 0, invVp, 0, 16);
            invVpSet = true;
        }
    }

    /** Per-frame light uniforms, pushed by VoxelRenderer as the exact same
     *  values it feeds the DDA's GL uniforms (so RT + DDA shade identically).
     *  spatialOrigin/size are derived RT-side from the camera, matching the
     *  DDA's window math. */
    public void setLightUniforms(float blockFactor, float skyFactor, float dimAmbient, float brightness,
                                 float skyR, float skyG, float skyB, float ambient,
                                 float fogNear, float fogFar, boolean hideFog, boolean smoothLighting) {
        lightBlockFactor = blockFactor;
        lightSkyFactor = skyFactor;
        lightDimAmbient = dimAmbient;
        lightBrightness = brightness;
        lightSkyR = skyR; lightSkyG = skyG; lightSkyB = skyB;
        lightAmbient = ambient;
        lightFogNear = fogNear; lightFogFar = fogFar;
        lightHideFog = hideFog;
        lightSmoothLighting = smoothLighting;
    }

    /** The GL light store is the SOURCE of sky/block light bytes + info words.
     *  The RT mirrors them into its own buffers (bindings 13-15); GL owns its
     *  flags, so RT watches LightSectionData.dataRevision instead. */
    public void setLightDataStore(LightDataStore store) {
        lightDataStore = store;
    }

    /** Upload the block-id -> RGBA8 color LUT (65536 x 4 bytes) built from the
     *  game's atlas. Called once after the atlas UV buffer is built. */
    public void uploadColorLut(ByteBuffer rgba) {
        if (failed) return;
        if (rgba == null || rgba.remaining() < 65536 * 4) {
            VoxelRMod.LOGGER.warn("[VoxelR][vk] color LUT upload skipped (rgba null={} remaining={}, need {}), colors will be wrong",
                rgba == null, rgba == null ? -1 : rgba.remaining(), 65536 * 4);
            return;
        }
        try {
            if (lutBuffer == VK_NULL_HANDLE) {
                long[] bm = createMappedBuffer(65536 * 4L, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
                if (bm == null) return;
                lutBuffer = bm[0];
                lutMemory = bm[1];
                lutMappedAddr = bm[2];
            }
            ByteBuffer dst = memByteBuffer(lutMappedAddr, 65536 * 4);
            ByteBuffer src = rgba.duplicate();
            src.rewind();
            src.limit(65536 * 4);
            dst.put(src);
            lutUploaded = true;
            VoxelRMod.LOGGER.info("[VoxelR][vk] RT color LUT uploaded (256 KB)");
        } catch (Throwable t) {
            VoxelRMod.LOGGER.warn("[VoxelR][vk] color LUT upload failed: {}", t.toString());
        }
    }

    /** Upload the block-state id -> tint class table (65536 x 4 bytes). Called
     *  once after the atlas UV buffer is built. The shader only reads it for
     *  the FINAL hit, so blob-safety is unaffected. */
    public void uploadTintData(ByteBuffer src) {
        if (failed) return;
        if (src == null || src.remaining() < TINT_BYTES) {
            VoxelRMod.LOGGER.warn("[VoxelR][vk] tint table upload skipped (src null={} remaining={}, need {}), biome tints off",
                src == null, src == null ? -1 : src.remaining(), TINT_BYTES);
            return;
        }
        try {
            if (tintBuffer == VK_NULL_HANDLE) {
                long[] bm = createMappedBuffer(TINT_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
                if (bm == null) return;
                tintBuffer = bm[0];
                tintMemory = bm[1];
                tintMappedAddr = bm[2];
            }
            ByteBuffer dst = memByteBuffer(tintMappedAddr, TINT_BYTES);
            ByteBuffer s = src.duplicate();
            s.rewind();
            s.limit(TINT_BYTES);
            dst.put(s);
            VoxelRMod.LOGGER.info("[VoxelR][vk] RT tint table uploaded ({} KB)", TINT_BYTES / 1024);
        } catch (Throwable t) {
            VoxelRMod.LOGGER.warn("[VoxelR][vk] tint table upload failed: {}", t.toString());
        }
    }

    /** Host-only transparency detector table (65536 bytes: 0 opaque, 1
     *  cutout/cross, 2 water). NOT used by the current opaque geometry or
     *  shaders — it feeds the transparent-block census so a future
     *  triangle-based transparency build can size its VRAM budget first. */
    public void uploadTransparencyData(byte[] table) {
        blockTransparency = table;
    }

    /** Transparency kind of a block state: 0 opaque, 1 cutout/cross, 2 water.
     *  Falls back to opaque until the detector table uploads. */
    private int transparencyKind(int b) {
        byte[] t = blockTransparency;
        return (t == null) ? 0 : (t[b & 0xFFFF] & 0xFF);
    }

    /** Upload the per-block-state face UV table and the block atlas image to
     *  GPU. Idempotent; called every frame by the renderer until both land.
     *  Bindings 8 (atlas sampler) + 9 (UV table) are written once here;
     *  a failed/missing upload falls back to a 1x1 black atlas + zero UVs,
     *  which keeps the shader on the flat color LUT path. */
    public void uploadTextureResources(ByteBuffer uv, ByteBuffer pixels, int w, int h) {
        if (failed) return;
        try {
            if (!uvUploaded) {
                long[] bm = createMappedBuffer(UV_BUFFER_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
                if (bm == null) return;
                uvBuffer = bm[0];
                uvMemory = bm[1];
                uvMappedAddr = bm[2];
                ByteBuffer dst = memByteBuffer(uvMappedAddr, (int) UV_BUFFER_BYTES);
                memSet(memAddress(dst), 0, UV_BUFFER_BYTES);
                if (uv != null && uv.remaining() >= UV_BUFFER_BYTES) {
                    ByteBuffer src = uv.duplicate();
                    src.rewind();
                    src.limit((int) UV_BUFFER_BYTES);
                    dst.put(src);
                    // Diagnostic: first face rect for ids 1..3 + rect count.
                    StringBuilder sb = new StringBuilder();
                    for (int bi = 1; bi <= 3; bi++) {
                        float u0 = uv.getFloat((bi * 6) * 16);
                        float u1 = uv.getFloat((bi * 6) * 16 + 4);
                        float v0 = uv.getFloat((bi * 6) * 16 + 8);
                        float v1 = uv.getFloat((bi * 6) * 16 + 12);
                        sb.append(String.format(" id%d=(%.4f,%.4f,%.4f,%.4f)", bi, u0, u1, v0, v1));
                    }
                    VoxelRMod.LOGGER.info("[VoxelR][vk] RT block UV table uploaded ({} KB){}", UV_BUFFER_BYTES / 1024, sb);
                } else {
                    VoxelRMod.LOGGER.warn("[VoxelR][vk] block UV data missing ({} B), RT stays flat-colored", uv == null ? -1 : uv.remaining());
                }
                uvUploaded = true;
            }
            if (!atlasUploaded) {
                int aw = w, ah = h;
                ByteBuffer apx = pixels;
                if (aw <= 0 || ah <= 0 || ((long) aw * ah * 4 > (1L << 30)) || apx == null || apx.remaining() < (long) aw * ah * 4) {
                    VoxelRMod.LOGGER.warn("[VoxelR][vk] atlas pixels missing ({}x{} rem={}), staying flat-colored", aw, ah, pixels == null ? -1 : pixels.remaining());
                    aw = 1;
                    ah = 1;
                    apx = null;
                } else {
                    atlasUsable = true;
                }
                if (uploadAtlasImage(apx, aw, ah)) {
                    atlasWidth = aw;
                    atlasHeight = ah;
                    atlasUploaded = true;
                    VoxelRMod.LOGGER.info("[VoxelR][vk] RT atlas texture uploaded ({}x{}){}", aw, ah, atlasUsable ? "" : " [fallback 1x1, flat colors]");
                }
            }
            if (!textureBindingsReady && uvUploaded && atlasUploaded) {
                writeTextureDescriptors();
            }
        } catch (Throwable t) {
            VoxelRMod.LOGGER.warn("[VoxelR][vk] texture resource upload failed: {}", t.toString());
        }
    }

    /** Stage-copy atlas pixels into a device-local sampled image (one-shot
     *  submit), then create its view + sampler. */
    private boolean uploadAtlasImage(ByteBuffer pixels, int w, int h) {
        long bytes = (long) w * h * 4;
        long stagingBuf = VK_NULL_HANDLE, stagingMem = VK_NULL_HANDLE;
        long img = VK_NULL_HANDLE, mem = VK_NULL_HANDLE, view = VK_NULL_HANDLE, sampler = VK_NULL_HANDLE;
        try (MemoryStack stack = stackPush()) {
            long[] sm = createMappedBuffer(bytes, VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            if (sm == null) return false;
            stagingBuf = sm[0];
            stagingMem = sm[1];
            ByteBuffer dst = memByteBuffer(sm[2], (int) bytes);
            memSet(memAddress(dst), 0, bytes);
            if (pixels != null) {
                ByteBuffer src = pixels.duplicate();
                src.rewind();
                src.limit((int) bytes);
                dst.put(src);
            }

            VkImageCreateInfo ici = VkImageCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .imageType(VK_IMAGE_TYPE_2D)
                .format(VK_FORMAT_R8G8B8A8_UNORM)
                .extent(it -> it.width(w).height(h).depth(1))
                .mipLevels(1)
                .arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            LongBuffer pImg = stack.mallocLong(1);
            int err = vkCreateImage(core.getDevice(), ici, null, pImg);
            if (err != VK_SUCCESS) { fail("vkCreateImage(atlas)", err); return false; }
            img = pImg.get(0);

            VkMemoryRequirements reqs = VkMemoryRequirements.calloc(stack);
            VK10.vkGetImageMemoryRequirements(core.getDevice(), img, reqs);
            int type = findMemType((int) reqs.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
            if (type < 0) { fail("no device-local memory (atlas)", -1); return false; }
            VkMemoryAllocateInfo mai = VkMemoryAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                .allocationSize(reqs.size())
                .memoryTypeIndex(type);
            LongBuffer pMem = stack.mallocLong(1);
            err = vkAllocateMemory(core.getDevice(), mai, null, pMem);
            if (err != VK_SUCCESS) { fail("vkAllocateMemory(atlas)", err); return false; }
            mem = pMem.get(0);
            err = VK10.vkBindImageMemory(core.getDevice(), img, mem, 0);
            if (err != VK_SUCCESS) { fail("vkBindImageMemory(atlas)", err); return false; }

            long cb = core.allocCommandBuffer();
            if (cb == VK_NULL_HANDLE) return false;
            VkCommandBuffer vkcb = new VkCommandBuffer(cb, core.getDevice());
            VkCommandBufferBeginInfo cbbi = VkCommandBufferBeginInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            err = vkBeginCommandBuffer(vkcb, cbbi);
            if (err != VK_SUCCESS) { core.freeCommandBuffer(cb); fail("vkBeginCommandBuffer(atlas upload)", err); return false; }

            VkImageMemoryBarrier.Buffer imb = VkImageMemoryBarrier.calloc(1, stack);
            imb.get(0)
                .sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                .newLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .image(img)
                .subresourceRange(it -> it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1));
            vkCmdPipelineBarrier(vkcb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, imb);

            VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
            region.get(0)
                .bufferOffset(0)
                .bufferRowLength(0)
                .bufferImageHeight(0)
                .imageSubresource(it -> it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1))
                .imageOffset(it -> it.x(0).y(0).z(0))
                .imageExtent(it -> it.width(w).height(h).depth(1));
            vkCmdCopyBufferToImage(vkcb, stagingBuf, img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);

            imb.get(0)
                .oldLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                .newLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(vkcb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, null, imb);

            err = vkEndCommandBuffer(vkcb);
            if (err != VK_SUCCESS) {
                core.freeCommandBuffer(cb);
                VoxelRMod.LOGGER.warn("[VoxelR][vk] atlas upload vkEndCommandBuffer failed: {}", err);
                return false;
            }
            core.submitAndWait(cb, "atlas upload");
            core.freeCommandBuffer(cb);
            destroyBufferAndMemory(stagingBuf, stagingMem);
            stagingBuf = stagingMem = VK_NULL_HANDLE;

            VkImageViewCreateInfo ivci = VkImageViewCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                .image(img)
                .viewType(VK_IMAGE_VIEW_TYPE_2D)
                .format(VK_FORMAT_R8G8B8A8_UNORM)
                .components(it -> it.r(VK_COMPONENT_SWIZZLE_IDENTITY).g(VK_COMPONENT_SWIZZLE_IDENTITY)
                    .b(VK_COMPONENT_SWIZZLE_IDENTITY).a(VK_COMPONENT_SWIZZLE_IDENTITY))
                .subresourceRange(it -> it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1));
            err = vkCreateImageView(core.getDevice(), ivci, null, pImg);
            if (err != VK_SUCCESS) { fail("vkCreateImageView(atlas)", err); return false; }
            view = pImg.get(0);

            VkSamplerCreateInfo sci = VkSamplerCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                // NEAREST like vanilla: LINEAR blurs the atlas texels.
                .magFilter(VK_FILTER_NEAREST)
                .minFilter(VK_FILTER_NEAREST)
                .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .minLod(0f)
                .maxLod(0f)
                .maxAnisotropy(1f);
            err = vkCreateSampler(core.getDevice(), sci, null, pImg);
            if (err != VK_SUCCESS) { fail("vkCreateSampler(atlas)", err); return false; }
            sampler = pImg.get(0);

            atlasImage = img;
            atlasMemory = mem;
            atlasView = view;
            atlasSampler = sampler;
            return true;
        } finally {
            if (atlasImage != img) {
                if (view != VK_NULL_HANDLE) vkDestroyImageView(core.getDevice(), view, null);
                if (img != VK_NULL_HANDLE) vkDestroyImage(core.getDevice(), img, null);
                if (mem != VK_NULL_HANDLE) vkFreeMemory(core.getDevice(), mem, null);
            }
            if (stagingBuf != VK_NULL_HANDLE) destroyBufferAndMemory(stagingBuf, stagingMem);
        }
    }

    /** Write the atlas sampler (binding 8) + UV table (binding 9) into the
     *  descriptor set. Both resources exist by the time this runs. */
    private void writeTextureDescriptors() {
        if (descSet == VK_NULL_HANDLE || atlasView == VK_NULL_HANDLE || atlasSampler == VK_NULL_HANDLE || uvBuffer == VK_NULL_HANDLE) return;
        try (MemoryStack stack = stackPush()) {
            VkDescriptorImageInfo.Buffer dii = VkDescriptorImageInfo.calloc(1, stack);
            dii.get(0).sampler(atlasSampler).imageView(atlasView).imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            VkDescriptorBufferInfo.Buffer dbi = VkDescriptorBufferInfo.calloc(1, stack);
            dbi.get(0).buffer(uvBuffer).offset(0).range(VK_WHOLE_SIZE);
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(2, stack);
            writes.get(0)
                .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                .dstSet(descSet)
                .dstBinding(8)
                .dstArrayElement(0)
                .descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .pImageInfo(dii);
            writes.get(1)
                .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                .dstSet(descSet)
                .dstBinding(9)
                .dstArrayElement(0)
                .descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .pBufferInfo(dbi);
            vkUpdateDescriptorSets(core.getDevice(), writes, null);
            textureBindingsReady = true;
        }
    }

    private boolean inRadius(ChunkNode node) {
        return true; // full scale: every loaded section joins the scene
    }

    /** Keep the scene bounded: when the cap is exceeded, evict the sections
     *  farthest from the camera until back under it (only kicks in for
     *  genuinely unbounded worlds; the test world stays under the cap). */
    private void evictOutOfRange() {
        if (!camSet) return;
        while (sections.size() > RT_MAX_SECTIONS) {
            long farthestKey = -1;
            long farthestDist = -1;
            for (Map.Entry<Long, SectionGpu> e : sections.entrySet()) {
                SectionGpu g = e.getValue();
                int scx = (int) ((g.key >> 42) & 0x3FFFFF); if ((scx & 0x200000) != 0) scx -= 0x400000;
                int scz = (int) (g.key & 0x3FFFFF); if ((scz & 0x200000) != 0) scz -= 0x400000;
                long dx = (long) scx * 16 + 8 - (long) camX;
                long dy = (long) g.cy * 16 + 8 - (long) camY;
                long dz = (long) scz * 16 + 8 - (long) camZ;
                long d = dx * dx + dy * dy + dz * dz;
                if (d > farthestDist) { farthestDist = d; farthestKey = e.getKey(); }
            }
            if (farthestKey < 0) break;
            SectionGpu g = sections.remove(farthestKey);
            if (g != null) { destroySectionGpu(g); tlasDirty = true; lightWordsDirty = true; }
        }
    }

    /** A section left the grid (unloaded or became air): free its BLAS. */
    public void onNodeRemoved(ChunkNode node) {
        if (failed) return;
        node.setBoxBase(-1L);
        long key = pack(node.cx, node.cy, node.cz);
        if (pendingKeys.remove(key)) {
            pending.removeIf(n -> n == node);
            Integer est = pendingEstimate.remove(key);
            if (est != null) totalPendingAabbs -= est;
        }
        SectionGpu g = sections.remove(key);
        if (g != null) {
            destroySectionGpu(g);
            tlasDirty = true;
            lightWordsDirty = true;
        }
    }

    /** World unloaded: drop everything; sections re-learn via onNodeChanged. */
    public void onWorldUnload() {
        pending.clear();
        pendingKeys.clear();
        pendingEstimate.clear();
        totalPendingAabbs = 0;
        totalBuiltAabbs = 0;
        totalBlasUsedBytes = 0;
        for (SectionGpu g : sections.values()) destroySectionGpu(g);
        sections.clear();
        lightSlotByKey.clear();
        lightRevByKey.clear();
        lightFreeSlots.clear();
        nextLightSlot = 0;
        lightWordsDirty = true;
        lightWordsPlayerCx = Integer.MIN_VALUE;
        lightWordsPlayerCz = Integer.MIN_VALUE;
        freeBlasChunks();
        destroyTlas();
        tlasValid = false;
        tlasDirty = true;
    }

    /** FrameSource: build pending BLAS + TLAS, then record the trace into cb. */
    @Override
    public void render(long cmd, VkCommandBuffer cb) {
        if (failed) return;
        try {
            boolean prof = profiler.beginFrame();
            evictOutOfRange();
            profiler.beginPhase(VkRTProfiler.PHASE_BLAS);
            buildDirtySections();
            profiler.endPhase();
            profiler.beginPhase(VkRTProfiler.PHASE_TLAS);
            rebuildTlas();
            profiler.endPhase();
            if (!tlasValid) return;
            if (!invVpSet || blockBuffer == VK_NULL_HANDLE) { profiler.endFrame(); return; } // no camera / no data yet
            if (bridge.getImageView() != imageViewCached) {
                imageViewCached = bridge.getImageView();
                rewriteOutputBinding();
            }
            syncLightData();
            updateDataDescriptors();
            flushBlockUploads(cb);
            if (statsMappedAddr != 0) {
                MemoryUtil.memSet(statsMappedAddr, 0, 368);
                traceRan = false;
            }
            try (MemoryStack stack = stackPush()) {
                // rtTrace=pipeline: hardware nearest-hit via vkCmdTraceRaysKHR
                // (same descriptors/push constants). Falls back to the ray-query
                // compute dispatch whenever the pipeline path is unavailable.
                boolean rtMode = rtTraceOk && VoxelRConfig.get().rtTrace.equalsIgnoreCase("pipeline");
                int bindPoint = rtMode ? VK_PIPELINE_BIND_POINT_RAY_TRACING_KHR : VK_PIPELINE_BIND_POINT_COMPUTE;
                vkCmdBindPipeline(cb, bindPoint, rtMode ? rtPipeline : pipeline);
                vkCmdBindDescriptorSets(cb, bindPoint, pipelineLayout, 0, stack.longs(descSet), null);
                long now = System.nanoTime();
                if (now - lastProgressNanos > 2_000_000_000L) {
                    lastProgressNanos = now;
                    VoxelRMod.LOGGER.warn("[VoxelR][vk] RT progress: sections={} pending={} aabbs={} in={}MB blasUsed={}MB blasChunks={}MB slots={} cam=({},{},{}){}",
                        sections.size(), pending.size(), totalBuiltAabbs,
                        totalBuiltAabbs * AABB_BYTES >> 20,
                        totalBlasUsedBytes >> 20,
                        totalBlasChunkBytes >> 20,
                        nextSlot, (int) camX, (int) camY, (int) camZ,
                        rtMode ? " [pipeline]" : " [query]");
                }
                pushConsts.clear();
                pushConsts.putFloat((float) ((now - timeBaseNanos) * 1e-9));
                pushConsts.putFloat((float) camX);
                pushConsts.putFloat((float) camY);
                pushConsts.putFloat((float) camZ);
                for (float f : invVp) pushConsts.putFloat(f);
                pushConsts.putFloat((float) traceMaxDist);
                pushConsts.putFloat((float) traceW);
                pushConsts.putFloat((float) traceH);
                pushConsts.putFloat((!prof && testNoStats) ? 1f : 0f);
                pushConsts.putFloat(testNoSample ? 1f : 0f);
                pushConsts.putFloat(VoxelRConfig.get().rtTextures && atlasUsable ? 1f : 0f);
                pushConsts.flip();
                vkCmdPushConstants(cb, pipelineLayout,
                    VK_SHADER_STAGE_COMPUTE_BIT | VK_SHADER_STAGE_RAYGEN_BIT_KHR
                        | VK_SHADER_STAGE_MISS_BIT_KHR | VK_SHADER_STAGE_CLOSEST_HIT_BIT_KHR,
                    0, pushConsts);
                profiler.beginPhase(VkRTProfiler.PHASE_REC);
                if (rtMode) {
                    // LWJGL 3.4.1 binding (verified in jar): 8 public args — the
                    // VkPipeline param is absent by design of the loader's
                    // device-level dispatch for command-buffer commands; the
                    // driver derives the pipeline/state from the command buffer.
                    // Empirical: this launches rays + runs miss/hit shaders.
                    VkStridedDeviceAddressRegionKHR pRaygen = VkStridedDeviceAddressRegionKHR.calloc(stack)
                        .deviceAddress(rtSbtDeviceAddress).stride(rtSbtStride).size(rtSbtStride);
                    VkStridedDeviceAddressRegionKHR pMiss = VkStridedDeviceAddressRegionKHR.calloc(stack)
                        .deviceAddress(rtSbtDeviceAddress + rtSbtStride).stride(rtSbtStride).size(rtSbtStride);
                    VkStridedDeviceAddressRegionKHR pHit = VkStridedDeviceAddressRegionKHR.calloc(stack)
                        .deviceAddress(rtSbtDeviceAddress + 2L * rtSbtStride).stride(rtSbtStride).size(rtSbtStride);
                    VkStridedDeviceAddressRegionKHR pCallable = VkStridedDeviceAddressRegionKHR.calloc(stack);
                    vkCmdTraceRaysKHR(cb, pRaygen, pMiss, pHit, pCallable, traceW, traceH, 1);
                } else {
                    vkCmdDispatch(cb, (traceW + 7) / 8, (traceH + 7) / 8, 1);
                }
                traceRan = true;
                profiler.endPhase();
            }
        } catch (Throwable t) {
            failed = true;
            VoxelRMod.LOGGER.warn("[VoxelR][vk] RT scene render failed, disabling: {}", t.toString(), t);
        }
    }

    /** Read the per-frame trace stats back (host-coherent, post-submit). */
    @Override
    public void postFrame() {
        // Queue is idle after submitAndWait: safe to free retired grow buffers.
        for (long[] r : retiredBuffers) destroyBufferAndMemory(r[0], r[1]);
        retiredBuffers.clear();
        // TEMP (palette design): log the distinct-block-state histogram once.
        if (!blockTypeHistogramLogged && blockTypeHistogramSections >= 1000 &&
            sections.size() > 0 && pending.size() == 0) {
            blockTypeHistogramLogged = true;
            long tot = blockTypeHistogramSections;
            long le1 = 0, le2 = 0, le3 = 0, le4 = 0, le8 = 0, le16 = 0, le32 = 0, le64 = 0, le128 = 0;
            int p1 = 0, p2 = 0, p3 = 0, p4 = 0, p8 = 0, p16 = 0, p32 = 0, p64 = 0, p128 = 0;
            for (int n = 0; n <= 4096; n++) {
                long c = blockTypeHistogram[n];
                if (n <= 1)  { le1 += c; p1 = Math.max(p1, c > 0 ? n : p1); }
                if (n <= 2)  { le2 += c; p2 = Math.max(p2, c > 0 ? n : p2); }
                if (n <= 3)  { le3 += c; p3 = Math.max(p3, c > 0 ? n : p3); }
                if (n <= 4)  { le4 += c; p4 = Math.max(p4, c > 0 ? n : p4); }
                if (n <= 8)  { le8 += c; p8 = Math.max(p8, c > 0 ? n : p8); }
                if (n <= 16) { le16 += c; p16 = Math.max(p16, c > 0 ? n : p16); }
                if (n <= 32) { le32 += c; p32 = Math.max(p32, c > 0 ? n : p32); }
                if (n <= 64) { le64 += c; p64 = Math.max(p64, c > 0 ? n : p64); }
                if (n <= 128) { le128 += c; p128 = Math.max(p128, c > 0 ? n : p128); }
            }
            VoxelRMod.LOGGER.warn("[VoxelR][palette] {} sections | <=1:{}%(m{}) <=2:{}%(m{}) <=3:{}%(m{}) <=4:{}%(m{}) <=8:{}%(m{}) | <=16:{}%(m{}) <=32:{}%(m{}) <=64:{}%(m{}) <=128:{}%(m{})",
                tot,
                String.format("%.2f", le1 * 100.0 / tot), p1,
                String.format("%.2f", le2 * 100.0 / tot), p2,
                String.format("%.2f", le3 * 100.0 / tot), p3,
                String.format("%.2f", le4 * 100.0 / tot), p4,
                String.format("%.2f", le8 * 100.0 / tot), p8,
                String.format("%.2f", le16 * 100.0 / tot), p16,
                String.format("%.2f", le32 * 100.0 / tot), p32,
                String.format("%.2f", le64 * 100.0 / tot), p64,
                String.format("%.2f", le128 * 100.0 / tot), p128);
            VoxelRMod.LOGGER.warn("[VoxelR][cross] {} cross/triangle blocks in {} of {} sections ({} MB vertex data @ 12B/vert, ~{} MB built @ ~2x)",
                crossBlockCount, crossBlockSectionCount, tot,
                crossBlockCount * 12L * 3L / (1024 * 1024),
                crossBlockCount * 12L * 3L * 2L / (1024 * 1024));
            // Triangle-transparency budget: if we replaced every transparent
            // (cutout/water) cell with real triangles in the same BLAS, each
            // cube cell needs 12 tris x 3 verts x 12 B = 432 B; cross-shaped
            // cells only 2 tris (72 B). Upper bound = all 12-tri boxes.
            long transpVerts = transparentBlockCount * 36L; // 12 tris x 3 verts per cube cell
            VoxelRMod.LOGGER.warn("[VoxelR][transpTri] {} cutout/water cells in {} of {} sections ({}%) — as 12-tri boxes: {} MB vertex data ({} B/cell @ 12B/vert), ~{} MB built (~2x), as 2-tri crosses only: {} MB",
                transparentBlockCount, transparentBlockSectionCount, tot,
                String.format("%.1f", tot > 0 ? transparentBlockSectionCount * 100.0 / tot : 0.0),
                transpVerts * 12L / (1024 * 1024),
                transparentBlockCount * 432L,
                transpVerts * 12L * 2L / (1024 * 1024),
                transparentBlockCount * 72L / (1024 * 1024));
        }
        // TEMP (cross-section merge design): log merge potential once, same
        // timing as the palette histogram above.
        logCrossSectionMergeStats();
        // Perf mode (rtNoStats): the stats block is never written (rays/cam stay
        // 0), so the whole readback is stale noise. Skip it entirely — UNLESS a
        // profiler capture is active (which forces uTestNoStats=0 for the frame).
        if (testNoStats && !profiler.capturePending()) { traceRan = false; return; }
        if (statsMappedAddr == 0 || !traceRan) return;
        traceRan = false;
        profiler.beginPhase(VkRTProfiler.PHASE_READ);
        statRays += MemoryUtil.memGetInt(statsMappedAddr) & 0xFFFFFFFFL;
        statCands += MemoryUtil.memGetInt(statsMappedAddr + 4) & 0xFFFFFFFFL;
        statHits += MemoryUtil.memGetInt(statsMappedAddr + 8) & 0xFFFFFFFFL;
        statCenterBits = MemoryUtil.memGetInt(statsMappedAddr + 12) & 0xFFFFFFFFL;
        statsFrames++;
        // ALWAYS-ON evidence capture: when the shader latched the one-shot mis
        // dump (uMisLatched==1) this frame, emit a standalone line immediately,
        // independent of the every-240-frame summary. Reads the same fields the
        // shader wrote under the latch gate (valid after submitAndWait), then
        // cross-checks them against the host's meta + box-pool rows.
        if ((MemoryUtil.memGetInt(statsMappedAddr + 272) & 0xFFFFFFFFL) == 1L) {
            long dSlot = MemoryUtil.memGetInt(statsMappedAddr + 64) & 0xFFFFFFFFL;
            long dPrim = MemoryUtil.memGetInt(statsMappedAddr + 228) & 0xFFFFFFFFL;
            float dDist = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 12) & 0xFFFFFFFFL));
            long dBlk = MemoryUtil.memGetInt(statsMappedAddr + 56) & 0xFFFFFFFFL;
            long dCell = MemoryUtil.memGetInt(statsMappedAddr + 76) & 0xFFFFFFFFL;
            float dHitY = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 72) & 0xFFFFFFFFL));
            long dFace = MemoryUtil.memGetInt(statsMappedAddr + 232) & 0xFFFFFFFFL;
            long rfFound = MemoryUtil.memGetInt(statsMappedAddr + 192) & 0xFFFFFFFFL;
            long rfCell = MemoryUtil.memGetInt(statsMappedAddr + 180) & 0xFFFFFFFFL;
            long rfFace = MemoryUtil.memGetInt(statsMappedAddr + 184) & 0xFFFFFFFFL;
            long rfBlk = MemoryUtil.memGetInt(statsMappedAddr + 188) & 0xFFFFFFFFL;
            float rfT = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 176) & 0xFFFFFFFFL));
            long rfRtBlk = MemoryUtil.memGetInt(statsMappedAddr + 196) & 0xFFFFFFFFL;
            long rfOnFace = MemoryUtil.memGetInt(statsMappedAddr + 200) & 0xFFFFFFFFL;
            float dBMinX = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 204) & 0xFFFFFFFFL));
            float dBMinY = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 208) & 0xFFFFFFFFL));
            float dBMinZ = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 212) & 0xFFFFFFFFL));
            float dBMaxX = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 216) & 0xFFFFFFFFL));
            float dBMaxY = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 220) & 0xFFFFFFFFL));
            float dBMaxZ = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 224) & 0xFFFFFFFFL));
            long dInSlot = MemoryUtil.memGetInt(statsMappedAddr + 236) & 0xFFFFFFFFL;
            long dPoolBase = MemoryUtil.memGetInt(statsMappedAddr + 240) & 0xFFFFFFFFL;
            long dPoolCnt = MemoryUtil.memGetInt(statsMappedAddr + 244) & 0xFFFFFFFFL;
            float dBoxT = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 256) & 0xFFFFFFFFL));
            long dBoxSt = MemoryUtil.memGetInt(statsMappedAddr + 260) & 0xFFFFFFFFL;
            long gridRays = MemoryUtil.memGetInt(statsMappedAddr + 264) & 0xFFFFFFFFL;
            long gridMis = MemoryUtil.memGetInt(statsMappedAddr + 268) & 0xFFFFFFFFL;
            // Accept-time row (what considerCandidate slab-tested when it committed),
            // stored in the dead down-probe fields under the latch.
            float accMinX = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 88) & 0xFFFFFFFFL));
            float accMinY = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 92) & 0xFFFFFFFFL));
            float accMinZ = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 96) & 0xFFFFFFFFL));
            float accMaxX = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 100) & 0xFFFFFFFFL));
            float accMaxY = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 104) & 0xFFFFFFFFL));
            float accMaxZ = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 108) & 0xFFFFFFFFL));
            // CPU-side cross-check: the meta row and box-pool row for the
            // latched (slot, prim) exactly as the host holds them.
            float cdBase = Float.NaN, cdCnt = Float.NaN;
            float cpMinX = Float.NaN, cpMinY = Float.NaN, cpMinZ = Float.NaN;
            float cpMaxX = Float.NaN, cpMaxY = Float.NaN, cpMaxZ = Float.NaN;
            if (metaMappedAddr != 0 && dSlot < metaCapacitySlots) {
                long mo = dSlot * META_BYTES_PER_SLOT;
                cdBase = MemoryUtil.memGetFloat(metaMappedAddr + mo + 16);
                cdCnt = MemoryUtil.memGetFloat(metaMappedAddr + mo + 20);
            }
            long po = (dPoolBase + dPrim) * BOX_BYTES;
            if (boxPoolMappedAddr != 0 && po >= 0 && po + BOX_BYTES <= boxPoolNext * BOX_BYTES) {
                cpMinX = MemoryUtil.memGetFloat(boxPoolMappedAddr + po);
                cpMinY = MemoryUtil.memGetFloat(boxPoolMappedAddr + po + 4);
                cpMinZ = MemoryUtil.memGetFloat(boxPoolMappedAddr + po + 8);
                cpMaxX = MemoryUtil.memGetFloat(boxPoolMappedAddr + po + 16);
                cpMaxY = MemoryUtil.memGetFloat(boxPoolMappedAddr + po + 20);
                cpMaxZ = MemoryUtil.memGetFloat(boxPoolMappedAddr + po + 24);
            }
            String boxSt = dBoxSt == 2L ? "HIT:t=bestT" : (dBoxSt == 1L ? "HIT:t!=bestT" : "noHit");
            // Verdicts: does the accept row, fresh row, or host row disagree?
            boolean af = accMinX == dBMinX && accMinY == dBMinY && accMinZ == dBMinZ
                      && accMaxX == dBMaxX && accMaxY == dBMaxY && accMaxZ == dBMaxZ;
            boolean ac = accMinX == cpMinX && accMinY == cpMinY && accMinZ == cpMinZ
                      && accMaxX == cpMaxX && accMaxY == cpMaxY && accMaxZ == cpMaxZ;
            boolean fc = dBMinX == cpMinX && dBMinY == cpMinY && dBMinZ == cpMinZ
                      && dBMaxX == cpMaxX && dBMaxY == cpMaxY && dBMaxZ == cpMaxZ;
            VoxelRMod.LOGGER.warn("[VoxelR][vk] RT BLOB-DUMP frame={} slot={} prim={} dist={} face={} cell={} block={} hitY={}" +
                " ref:found={} cell={} face={} blk={} t={} rtBlk={} onFace={}" +
                " box=[{},{},{},{},{},{}] frT={} inSlot={} pool={}/{} {}" +
                " cpuMeta:[base={} cnt={}] cpuBox=[{},{},{},{},{},{}] acc=[{},{},{},{},{},{}] match:accFresh={} accCpu={} freshCpu={} grid={}/{}",
                statsFrames, dSlot, dPrim, String.format("%.2f", dDist), dFace, dCell, dBlk, String.format("%.2f", dHitY),
                rfFound, rfCell, rfFace, rfBlk, String.format("%.2f", rfT), rfRtBlk, rfOnFace,
                String.format("%.1f", dBMinX), String.format("%.1f", dBMinY), String.format("%.1f", dBMinZ),
                String.format("%.1f", dBMaxX), String.format("%.1f", dBMaxY), String.format("%.1f", dBMaxZ),
                String.format("%.2f", dBoxT), dInSlot, dPoolBase, dPoolCnt, boxSt,
                String.format("%.1f", cdBase), String.format("%.1f", cdCnt),
                String.format("%.1f", cpMinX), String.format("%.1f", cpMinY), String.format("%.1f", cpMinZ),
                String.format("%.1f", cpMaxX), String.format("%.1f", cpMaxY), String.format("%.1f", cpMaxZ),
                String.format("%.1f", accMinX), String.format("%.1f", accMinY), String.format("%.1f", accMinZ),
                String.format("%.1f", accMaxX), String.format("%.1f", accMaxY), String.format("%.1f", accMaxZ),
                af ? "1" : "0", ac ? "1" : "0", fc ? "1" : "0",
                gridMis, gridRays);
        }
        if (statsFrames == 1 || statsFrames % 240 == 0) {
            String center = (statCenterBits == 0xFFFFFFFFL) ? "MISS"
                : String.format("%.1f", Float.intBitsToFloat((int) statCenterBits));
            long down = MemoryUtil.memGetInt(statsMappedAddr + 16) & 0xFFFFFFFFL;
            String downStr = (down == 0xFFFFFFFFL) ? "MISS" : String.format("%.1f", Float.intBitsToFloat((int) down));
            float gx = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 20) & 0xFFFFFFFFL));
            float gy = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 24) & 0xFFFFFFFFL));
            float gz = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 28) & 0xFFFFFFFFL));
            float dirX = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 36) & 0xFFFFFFFFL));
            float dirY = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 40) & 0xFFFFFFFFL));
            float dirZ = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 44) & 0xFFFFFFFFL));
            long downCands = MemoryUtil.memGetInt(statsMappedAddr + 48) & 0xFFFFFFFFL;
            long centerBlock = MemoryUtil.memGetInt(statsMappedAddr + 56) & 0xFFFFFFFFL;
            long downBlock = MemoryUtil.memGetInt(statsMappedAddr + 60) & 0xFFFFFFFFL;
            long centerSlot = MemoryUtil.memGetInt(statsMappedAddr + 64) & 0xFFFFFFFFL;
            long downSlot = MemoryUtil.memGetInt(statsMappedAddr + 68) & 0xFFFFFFFFL;
            float centerHitY = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 72) & 0xFFFFFFFFL));
            long centerCell = MemoryUtil.memGetInt(statsMappedAddr + 76) & 0xFFFFFFFFL;
            float downHitY = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 80) & 0xFFFFFFFFL));
            long downCell = MemoryUtil.memGetInt(statsMappedAddr + 84) & 0xFFFFFFFFL;
            long spare = MemoryUtil.memGetInt(statsMappedAddr + 88) & 0xFFFFFFFFL;
            long spare2 = MemoryUtil.memGetInt(statsMappedAddr + 92) & 0xFFFFFFFFL;
            long downTbits = MemoryUtil.memGetInt(statsMappedAddr + 52) & 0xFFFFFFFFL;
            long downBase = MemoryUtil.memGetInt(statsMappedAddr + 32) & 0xFFFFFFFFL;
            long downCount = MemoryUtil.memGetInt(statsMappedAddr + 36) & 0xFFFFFFFFL;
            String downTStr = (downTbits == 0xFFFFFFFFL) ? "none" : String.format("%.1f", Float.intBitsToFloat((int) downTbits));
            // REFERENCE DDA (center probe): rT, rCell, rFace, rBlk, rFound.
            float rfT = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 176) & 0xFFFFFFFFL));
            long rfCell = MemoryUtil.memGetInt(statsMappedAddr + 180) & 0xFFFFFFFFL;
            long rfFace = MemoryUtil.memGetInt(statsMappedAddr + 184) & 0xFFFFFFFFL;
            long rfBlk = MemoryUtil.memGetInt(statsMappedAddr + 188) & 0xFFFFFFFFL;
            long rfFound = MemoryUtil.memGetInt(statsMappedAddr + 192) & 0xFFFFFFFFL;
            long rfRtBlk = MemoryUtil.memGetInt(statsMappedAddr + 196) & 0xFFFFFFFFL;
            long rfOnFace = MemoryUtil.memGetInt(statsMappedAddr + 200) & 0xFFFFFFFFL;
            float boxMinX = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 204) & 0xFFFFFFFFL));
            float boxMinY = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 208) & 0xFFFFFFFFL));
            float boxMinZ = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 212) & 0xFFFFFFFFL));
            float boxMaxX = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 216) & 0xFFFFFFFFL));
            float boxMaxY = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 220) & 0xFFFFFFFFL));
            float boxMaxZ = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 224) & 0xFFFFFFFFL));
            long cpPrim = MemoryUtil.memGetInt(statsMappedAddr + 228) & 0xFFFFFFFFL;
            long cpFace = MemoryUtil.memGetInt(statsMappedAddr + 232) & 0xFFFFFFFFL;
            long rfInSlot = MemoryUtil.memGetInt(statsMappedAddr + 236) & 0xFFFFFFFFL;
            long rfPoolBase = MemoryUtil.memGetInt(statsMappedAddr + 240) & 0xFFFFFFFFL;
            long rfPoolCnt = MemoryUtil.memGetInt(statsMappedAddr + 244) & 0xFFFFFFFFL;
            StringBuilder refDiag = new StringBuilder();
            if (rfFound != 0) {
                refDiag.append(String.format(
                    " REF:cell=%d face=%d blk=%d t=%.2f",
                    rfCell, rfFace, rfBlk, rfT));
            } else {
                refDiag.append(" REF:nohit");
            }
            refDiag.append(String.format(" primBlk=%d", rfRtBlk));
            refDiag.append(String.format(" onFace=%d box=[%.1f,%.1f,%.1f]-[%.1f,%.1f,%.1f]",
                rfOnFace, boxMinX, boxMinY, boxMinZ, boxMaxX, boxMaxY, boxMaxZ));
            refDiag.append(String.format(" cPrim=%d cFace=%d inSlot=%d pool=%d/%d",
                cpPrim, cpFace, rfInSlot, rfPoolBase, rfPoolCnt));
            // CPU-side readback of the exact meta bytes the shader read for
            // the reported slot (same offset math: slot*32 + 16/+20).
            long cpuBase = -1, cpuCnt = -1;
            if (metaMappedAddr != 0 && spare < metaCapacitySlots) {
                long moff = spare * META_BYTES_PER_SLOT;
                cpuBase = (long) Float.floatToIntBits(MemoryUtil.memGetFloat(metaMappedAddr + moff + 16));
                cpuCnt = (long) Float.floatToIntBits(MemoryUtil.memGetFloat(metaMappedAddr + moff + 20));
            }
            // CPU-side readback of the CENTER slot's actual meta bytes: does the
            // reported center slot exist (boxCount>0) or is it unallocated/zero?
            long ccO0 = -1, ccBase = -1, ccCnt = -1, ccEnd = -1;
            if (metaMappedAddr != 0 && centerSlot < metaCapacitySlots) {
                long cs = centerSlot * META_BYTES_PER_SLOT;
                ccO0 = (long) Float.floatToIntBits(MemoryUtil.memGetFloat(metaMappedAddr + cs + 0));
                ccBase = (long) Float.floatToIntBits(MemoryUtil.memGetFloat(metaMappedAddr + cs + 16));
                ccCnt = (long) Float.floatToIntBits(MemoryUtil.memGetFloat(metaMappedAddr + cs + 20));
                ccEnd = (long) Float.floatToIntBits(MemoryUtil.memGetFloat(metaMappedAddr + cs + 24));
            }
            // RAW shader-side meta words for the center slot (offsets 248-260),
            // to compare exactly with the host cc* reads above.
            long raw0 = MemoryUtil.memGetInt(statsMappedAddr + 248) & 0xFFFFFFFFL;
            long raw1 = MemoryUtil.memGetInt(statsMappedAddr + 252) & 0xFFFFFFFFL;
            long raw2 = MemoryUtil.memGetInt(statsMappedAddr + 256) & 0xFFFFFFFFL;
            long raw3 = MemoryUtil.memGetInt(statsMappedAddr + 260) & 0xFFFFFFFFL;
            String rawHex = String.format("rawD[%08X,%08X] rawC[%08X,%08X]", raw0, raw1, raw2, raw3);
            // Probe pixel: host replicates the shader's sweep (uTime*60 % traceW,
            // row = 75% height) so each line says which on-screen row/col was probed.
            float utime = Float.intBitsToFloat((int) (MemoryUtil.memGetInt(statsMappedAddr + 32) & 0xFFFFFFFFL));
            int pcol = (int) Math.floor(utime * 60.0) % Math.max(traceW, 1);
            int prow = (int) (traceH * 0.75);
            String pixTag = String.format(" pix=(%d,%d)", pcol, prow);
            int gridRays = (int) (MemoryUtil.memGetLong(statsMappedAddr + 264) & 0xFFFFFFFFL);
            int gridMis = (int) (MemoryUtil.memGetLong(statsMappedAddr + 268) & 0xFFFFFFFFL);
            String gridTag = String.format(" grid=%d/%d", gridMis, gridRays);
            int seamCnt = (int) (MemoryUtil.memGetLong(statsMappedAddr + 276) & 0xFFFFFFFFL);
            int blobCnt = (int) (MemoryUtil.memGetLong(statsMappedAddr + 280) & 0xFFFFFFFFL);
            String repairTag = String.format(" repair:seam=%d blob=%d agree=%d dis=%d rfFail=%d",
                    seamCnt, blobCnt,
                    (int) (MemoryUtil.memGetLong(statsMappedAddr + 284) & 0xFFFFFFFFL),
                    (int) (MemoryUtil.memGetLong(statsMappedAddr + 288) & 0xFFFFFFFFL),
                    (int) (MemoryUtil.memGetLong(statsMappedAddr + 292) & 0xFFFFFFFFL));
            VoxelRMod.LOGGER.warn("[VoxelR][vk] RT stats: frames={} rays={} cands/ray={} hits/ray={} c:dist={} block={} slot={} hitY={} cell={} d:dist={} block={} slot={} hitY={} cell={} downCands={} cam=({},{},{}) dir=({},{},{}) diag:downSlot={} prim={} base={} cnt={} hitT={} cpu:base={} cnt={} cslot:o0={} base={} cnt={} end={} {}{} {}",
                statsFrames, statRays,
                String.format("%.3f", (double) statCands / Math.max(statRays, 1)),
                String.format("%.3f", (double) statHits / Math.max(statRays, 1)),
                center, centerBlock, centerSlot, String.format("%.1f", centerHitY), centerCell,
                downStr, downBlock, downSlot, String.format("%.1f", downHitY), downCell,
                downCands,
                (int) gx, (int) gy, (int) gz,
                String.format("%.2f", dirX), String.format("%.2f", dirY), String.format("%.2f", dirZ),
                spare, spare2, downBase, downCount, downTStr, cpuBase, cpuCnt, ccO0, ccBase, ccCnt, ccEnd,
                rawHex + pixTag, gridTag, repairTag, refDiag);
        }
        // Fold this frame into the profiler (read counters + close phases).
        profiler.endPhase();
        profiler.onReadback(statsMappedAddr, traceW, traceH);
        profiler.endFrame();
    }

    public void destroy() {
        pending.clear();
        pendingKeys.clear();
        for (SectionGpu g : sections.values()) destroySectionGpu(g);
        sections.clear();
        freeBlasChunks();
        destroyTlas();
        if (shaderModule != VK_NULL_HANDLE) { vkDestroyShaderModule(core.getDevice(), shaderModule, null); shaderModule = VK_NULL_HANDLE; }
        if (rtRaygenModule != VK_NULL_HANDLE) { vkDestroyShaderModule(core.getDevice(), rtRaygenModule, null); rtRaygenModule = VK_NULL_HANDLE; }
        if (rtMissModule != VK_NULL_HANDLE) { vkDestroyShaderModule(core.getDevice(), rtMissModule, null); rtMissModule = VK_NULL_HANDLE; }
        if (rtChitModule != VK_NULL_HANDLE) { vkDestroyShaderModule(core.getDevice(), rtChitModule, null); rtChitModule = VK_NULL_HANDLE; }
        if (rtPipeline != VK_NULL_HANDLE) { vkDestroyPipeline(core.getDevice(), rtPipeline, null); rtPipeline = VK_NULL_HANDLE; }
        destroyBufferAndMemory(rtSbtBuffer, rtSbtMemory); rtSbtBuffer = rtSbtMemory = VK_NULL_HANDLE; rtSbtDeviceAddress = 0;
        if (pipeline != VK_NULL_HANDLE) { vkDestroyPipeline(core.getDevice(), pipeline, null); pipeline = VK_NULL_HANDLE; }
        if (pipelineLayout != VK_NULL_HANDLE) { vkDestroyPipelineLayout(core.getDevice(), pipelineLayout, null); pipelineLayout = VK_NULL_HANDLE; }
        if (descPool != VK_NULL_HANDLE) { vkDestroyDescriptorPool(core.getDevice(), descPool, null); descPool = VK_NULL_HANDLE; }
        if (descSetLayout != VK_NULL_HANDLE) { vkDestroyDescriptorSetLayout(core.getDevice(), descSetLayout, null); descSetLayout = VK_NULL_HANDLE; }
        destroyBufferAndMemory(aabbBuffer, aabbMemory); aabbBuffer = aabbMemory = VK_NULL_HANDLE;
        destroyBufferAndMemory(aabbDeviceBuffer, aabbDeviceMemory); aabbDeviceBuffer = aabbDeviceMemory = VK_NULL_HANDLE;
        destroyBufferAndMemory(blasScratchBuffer, blasScratchMemory); blasScratchBuffer = blasScratchMemory = VK_NULL_HANDLE;
        destroyBufferAndMemory(instanceBuffer, instanceMemory); instanceBuffer = instanceMemory = VK_NULL_HANDLE;
        destroyBufferAndMemory(statsBuffer, statsMemory); statsBuffer = statsMemory = VK_NULL_HANDLE; statsMappedAddr = 0;
        freeBlockBuffers();
        destroyBufferAndMemory(lutBuffer, lutMemory); lutBuffer = lutMemory = VK_NULL_HANDLE; lutMappedAddr = 0;
        destroyBufferAndMemory(tintBuffer, tintMemory); tintBuffer = tintMemory = VK_NULL_HANDLE; tintMappedAddr = 0;
        destroyBufferAndMemory(chunkTintBuffer, chunkTintMemory); chunkTintBuffer = chunkTintMemory = VK_NULL_HANDLE; chunkTintMappedAddr = 0;
        destroyBufferAndMemory(lightUniformBuffer, lightUniformMemory); lightUniformBuffer = lightUniformMemory = VK_NULL_HANDLE; lightUniformMappedAddr = 0;
        destroyBufferAndMemory(lightInfoBuffer, lightInfoMemory); lightInfoBuffer = lightInfoMemory = VK_NULL_HANDLE; lightInfoMappedAddr = 0; lightInfoBytes = 0;
        destroyBufferAndMemory(skyLightBuffer, skyLightMemory); skyLightBuffer = skyLightMemory = VK_NULL_HANDLE; skyLightMappedAddr = 0;
        destroyBufferAndMemory(blockLightBuffer, blockLightMemory); blockLightBuffer = blockLightMemory = VK_NULL_HANDLE; blockLightMappedAddr = 0;
        lightCapacitySlots = 0;
        lightSlotByKey.clear();
        lightRevByKey.clear();
        destroyBufferAndMemory(uvBuffer, uvMemory); uvBuffer = uvMemory = VK_NULL_HANDLE; uvMappedAddr = 0;
        uvUploaded = false;
        if (atlasView != VK_NULL_HANDLE) { vkDestroyImageView(core.getDevice(), atlasView, null); atlasView = VK_NULL_HANDLE; }
        if (atlasSampler != VK_NULL_HANDLE) { vkDestroySampler(core.getDevice(), atlasSampler, null); atlasSampler = VK_NULL_HANDLE; }
        if (atlasImage != VK_NULL_HANDLE) { vkDestroyImage(core.getDevice(), atlasImage, null); atlasImage = VK_NULL_HANDLE; }
        if (atlasMemory != VK_NULL_HANDLE) { vkFreeMemory(core.getDevice(), atlasMemory, null); atlasMemory = VK_NULL_HANDLE; }
        atlasUploaded = false;
        atlasUsable = false;
        textureBindingsReady = false;
        if (prepassGlTex != 0) { GL20.glDeleteTextures(prepassGlTex); prepassGlTex = 0; }
        if (prepassGlBuf != 0) { GL15.glDeleteBuffers(prepassGlBuf); prepassGlBuf = 0; }
        if (prepassGlMem != 0) { EXTMemoryObject.glDeleteMemoryObjectsEXT(prepassGlMem); prepassGlMem = 0; }
        destroyBufferAndMemory(prepassBuffer, prepassMemory); prepassBuffer = prepassMemory = VK_NULL_HANDLE;
        memFree(pushConsts);
    }

    // ------------------------------------------------------------------
    // BLAS builds (dirty sections, batched, one command buffer)
    // ------------------------------------------------------------------

    /** Copy the node's block payload into a stable native snapshot so the
     *  build passes read one consistent state (the world-gen thread mutates
     *  the node's buffer concurrently during load). Caller memFree()s. */
    private ByteBuffer snapshotBlockData(ChunkNode node) {
        ByteBuffer snap = memAlloc(BLOCK_BYTES_PER_SECTION).order(ByteOrder.nativeOrder());
        node.materializeRaw(snap);
        return snap;
    }

    private void freeSnapshots(ByteBuffer[] snap) {
        for (ByteBuffer s : snap) {
            if (s != null) memFree(s);
        }
    }

    private long allocBlockSlot(ChunkNode node, long boxBase, int boxCount, ByteBuffer payload) {
        if (nextSlot >= blockCapacitySlots) {
            if (blockCapacitySlots >= MAX_BLOCK_SLOTS) {
                fail("block buffer cap reached (" + MAX_BLOCK_SLOTS + " slots); raise MAX_BLOCK_SLOTS for larger worlds", -1);
                return -1;
            }
            long slots = Math.min(Math.max(blockCapacitySlots * 2, 16384), MAX_BLOCK_SLOTS);
            // Grow the PALETTE-packed block payload buffer (device-local).
            // Data copied during the render cb via vkCmdCopyBuffer, old buffer
            // retired until then.
            long[] bm = createDeviceBuffer(slots * BLOCK_PACKED_STRIDE_BYTES,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT);
            if (bm == null) { fail("create block data buffer", -1); return -1; }
            if (blockBuffer != VK_NULL_HANDLE) {
                pendingGrowOldBuffer = blockBuffer;
                pendingGrowOldMemory = blockMemory;
                pendingGrowBytes = nextSlot * BLOCK_PACKED_STRIDE_BYTES;
            }
            blockBuffer = bm[0];
            blockMemory = bm[1];
            blockCapacitySlots = slots;
            // NOTE: the PALETTE raw-spill buffer (8192 B/slot) is grown
            // INDEPENDENTLY, only when a raw section is actually allocated
            // (see growRawSlots()), so sparse raw sections (~13.5% of world)
            // don't reserve ~3.5 GiB for a mostly-unused backing.
            long[] mm = createMappedBuffer(slots * META_BYTES_PER_SLOT,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            if (mm == null) { fail("create section meta buffer", -1); return -1; }
            if (metaMappedAddr != 0) {
                MemoryUtil.memCopy(metaMappedAddr, mm[2], nextSlot * META_BYTES_PER_SLOT);
            }
            destroyBufferAndMemory(metaBuffer, metaMemory);
            metaBuffer = mm[0];
            metaMemory = mm[1];
            metaMappedAddr = mm[2];
            metaCapacitySlots = slots;
            long[] ct = createMappedBuffer(slots * CHUNK_TINT_BYTES_PER_SLOT,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            if (ct == null) { fail("create chunk tint buffer", -1); return -1; }
            if (chunkTintMappedAddr != 0) {
                MemoryUtil.memCopy(chunkTintMappedAddr, ct[2], chunkTintCapacitySlots * CHUNK_TINT_BYTES_PER_SLOT);
            }
            destroyBufferAndMemory(chunkTintBuffer, chunkTintMemory);
            chunkTintBuffer = ct[0];
            chunkTintMemory = ct[1];
            chunkTintMappedAddr = ct[2];
            chunkTintCapacitySlots = slots;
            if (!blockBuffersLogged) {
                blockBuffersLogged = true;
                VoxelRMod.LOGGER.warn("[VoxelR][vk] RT block buffers grown to {} slots ({} MB packed + {} MB meta; raw spill grows separately)",
                    slots, (slots * BLOCK_PACKED_STRIDE_BYTES) >> 20, (slots * META_BYTES_PER_SLOT) >> 20);
            }
        }
        long slot = nextSlot++;
        lightWordsDirty = true; // a new RT section exists -> light window may change
        // PALETTE encode: measure the distinct block states per section. If
        // <=16, pack into the 4-bit block buffer (fixed 2080 B stride); else
        // keep the section raw in the spill buffer (8192 B/slot, compact index).
        long srcAddr = payload != null ? MemoryUtil.memAddress(payload) : 0;
        short[] cells = null;
        int distinct = 1;
        long crossInSection = 0;
        long transparentInSection = 0;
        if (srcAddr != 0) {
            cells = new short[4096];
            java.util.HashSet<Short> uniq = new java.util.HashSet<>(64);
            for (int i = 0; i < 4096; i++) {
                short sid = MemoryUtil.memGetShort(srcAddr + i * 2L);
                cells[i] = sid;
                uniq.add(sid);
                int b = sid & 0xFFFF;
                if (b != 0 && shapeKind(b) == VkShapeData.SHAPE_TRI) crossInSection++;
                if (b != 0 && transparencyKind(b) != 0) transparentInSection++;
            }
            distinct = uniq.size();
        } else {
            short fill = node.getUniformBlockId();
            int b = fill & 0xFFFF;
            if (b != 0 && shapeKind(b) == VkShapeData.SHAPE_TRI) crossInSection = 4096;
            if (b != 0 && transparencyKind(b) != 0) transparentInSection = 4096;
        }
        blockTypeHistogram[Math.min(distinct, 4096)]++;
        blockTypeHistogramSections++;
        crossBlockCount += crossInSection;
        if (crossInSection > 0) crossBlockSectionCount++;
        transparentBlockCount += transparentInSection;
        if (transparentInSection > 0) transparentBlockSectionCount++;

        long mdst = metaMappedAddr + slot * META_BYTES_PER_SLOT;
        int pc = 0;
        if (distinct <= 16) {
            // PACKED: 16xuint16 palette + 4096x4-bit indices, fixed stride.
            short[] palette = new short[16];
            if (cells != null) {
                for (int i = 0; i < 4096 && pc < 16; i++) {
                    short s = cells[i];
                    boolean found = false;
                    for (int k = 0; k < pc; k++) { if (palette[k] == s) { found = true; break; } }
                    if (!found) palette[pc++] = s;
                }
            } else {
                palette[0] = node.getUniformBlockId();
                pc = 1;
            }
            ensureBlockStaging();
            long dst = blockStagingMappedAddr + blockStagingUsed;
            for (int k = 0; k < pc; k++) MemoryUtil.memPutShort(dst + k * 2L, palette[k]);
            long indexBase = dst + BLOCK_PACKED_PALETTE_BYTES;
            for (int i = 0; i < 4096; i++) {
                short s = (cells != null) ? cells[i] : node.getUniformBlockId();
                int ix = 0;
                for (int k = 0; k < pc; k++) { if (palette[k] == s) { ix = k; break; } }
                if ((i & 1) == 0) {
                    MemoryUtil.memPutByte(indexBase + (i >> 1) * 1L, (byte) (ix & 0x0F));
                } else {
                    long pos = indexBase + (i >> 1) * 1L;
                    byte cur = MemoryUtil.memGetByte(pos);
                    MemoryUtil.memPutByte(pos, (byte) ((cur & 0x0F) | ((ix & 0x0F) << 4)));
                }
            }
            pendingBlockUploads.add(new long[]{ blockStagingUsed, slot });
            blockStagingUsed += BLOCK_PACKED_STRIDE_BYTES;
            MemoryUtil.memPutFloat(mdst + 24, (float) pc); // palette count -> packed
        } else {
            // RAW: keep 16-bit ids, 8192 B/slot, compact raw index in mdst+28.
            ensureRawStaging();
            long rdst = blockRawStagingMappedAddr + blockRawStagingUsed;
            if (srcAddr != 0) {
                MemoryUtil.memCopy(srcAddr, rdst, BLOCK_BYTES_PER_SECTION);
            } else {
                short fill = node.getUniformBlockId();
                for (int i = 0; i < 4096; i++) MemoryUtil.memPutShort(rdst + i * 2L, fill);
            }
            growRawSlots();
            long rawIdx = blockRawNextIndex++;
            pendingRawUploads.add(new long[]{ blockRawStagingUsed, rawIdx });
            blockRawStagingUsed += BLOCK_RAW_STRIDE_BYTES;
            MemoryUtil.memPutFloat(mdst + 24, 0.0f);     // 0 -> raw
            MemoryUtil.memPutFloat(mdst + 28, (float) rawIdx);
        }
        // Section origin (world units) + box base/count; the shader floors
        // (hitPos - origin) to find the cell and indexes the box pool by
        // primitive index for its manual ray-box test.
        MemoryUtil.memPutFloat(mdst, node.cx * 16f);
        MemoryUtil.memPutFloat(mdst + 4, node.cy * 16f);
        MemoryUtil.memPutFloat(mdst + 8, node.cz * 16f);
        MemoryUtil.memPutFloat(mdst + 12, node.cy);
        MemoryUtil.memPutFloat(mdst + 16, boxBase);
        MemoryUtil.memPutFloat(mdst + 20, boxCount);
        if (chunkTintMappedAddr != 0) {
            long cb = chunkTintMappedAddr + slot * CHUNK_TINT_BYTES_PER_SLOT;
            MemoryUtil.memPutInt(cb, packRgb565(node.getFoliageColor()));
            MemoryUtil.memPutInt(cb + 4, packRgb565(node.getGrassColor()));
            MemoryUtil.memPutInt(cb + 8, packRgb565(node.getWaterColor()));
            MemoryUtil.memPutInt(cb + 12, packRgb565(node.getDryFoliageColor()));
        }
        // PALETTE host self-check: decode the staged bytes exactly like the
        // shader's cellBlock() and compare against the source cells, for the
        // first few sections + the first raw section, to catch encode bugs
        // at startup instead of as corruption mid-session.
        if (paletteSelfCheck < 8 || (distinct > 16 && paletteSelfCheck < 16)) {
            int bad = -1;
if (distinct <= 16) {
                long pbase = blockStagingMappedAddr + blockStagingUsed - BLOCK_PACKED_STRIDE_BYTES;
                short[] pal = new short[16];
                for (int k = 0; k < pc; k++) pal[k] = MemoryUtil.memGetShort(pbase + k * 2L);
                for (int i = 0; i < 4096; i++) {
                    long idxByte = 32 + (i >> 1);
                    int nib = i & 1;
                    int w = MemoryUtil.memGetInt(pbase + ((idxByte >> 2) << 2));
                    int idx = (w >>> (int) (((idxByte & 3) * 8) + nib * 4)) & 0xF;
                    int pw = MemoryUtil.memGetInt(pbase + (idx >> 1) * 4L);
                    short decoded = (short) ((pw >>> ((idx & 1) * 16)) & 0xFFFF);
                    short expect = (cells != null) ? cells[i] : node.getUniformBlockId();
                    if (decoded != expect) { bad = i; break; }
                }
            } else {
                long rb = blockRawStagingMappedAddr + blockRawStagingUsed - BLOCK_RAW_STRIDE_BYTES;
                for (int i = 0; i < 4096; i++) {
                    short decoded = MemoryUtil.memGetShort(rb + i * 2L);
                    short expect = (cells != null) ? cells[i] : node.getUniformBlockId();
                    if (decoded != expect) { bad = i; break; }
                }
            }
            paletteSelfCheck++;
            if (bad >= 0) {
                throw new IllegalStateException("[VoxelR][palette] HOST ENCODE MISMATCH at cell " + bad + " (format " +
                    (distinct <= 16 ? "packed" : "raw") + ", distinct=" + distinct + ") - aborting");
            }
        }
        return slot;
    }

    private static int packRgb565(int argb) {
        int r = ((argb >> 16) & 0xFF) >> 3;
        int g = ((argb >> 8) & 0xFF) >> 2;
        int b = (argb & 0xFF) >> 3;
        return (r << 11) | (g << 5) | b;
    }

    private void ensureBlockStaging() {
        if (blockStagingBuffer != VK_NULL_HANDLE &&
            blockStagingUsed + BLOCK_PACKED_STRIDE_BYTES <= blockStagingCapacityBytes) return;
        long newBytes = blockStagingUsed + BLOCK_PACKED_STRIDE_BYTES;
        if (newBytes < 4L * 1024 * 1024) newBytes = 4L * 1024 * 1024;
        if (blockStagingBuffer != VK_NULL_HANDLE && newBytes <= blockStagingCapacityBytes * 2) {
            newBytes = blockStagingCapacityBytes * 2;
        }
        long[] bm = createMappedBuffer(newBytes, VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        if (bm == null) { fail("create block staging buffer", -1); return; }
        if (blockStagingBuffer != VK_NULL_HANDLE && blockStagingMappedAddr != 0) {
            MemoryUtil.memCopy(blockStagingMappedAddr, bm[2], blockStagingUsed);
        }
        destroyBufferAndMemory(blockStagingBuffer, blockStagingMemory);
        blockStagingBuffer = bm[0];
        blockStagingMemory = bm[1];
        blockStagingMappedAddr = bm[2];
        blockStagingCapacityBytes = newBytes;
    }

    private void ensureRawStaging() {
        if (blockRawStagingBuffer != VK_NULL_HANDLE &&
            blockRawStagingUsed + BLOCK_RAW_STRIDE_BYTES <= blockRawStagingCapacityBytes) return;
        long newBytes = blockRawStagingUsed + BLOCK_RAW_STRIDE_BYTES;
        if (newBytes < 2L * 1024 * 1024) newBytes = 2L * 1024 * 1024;
        if (blockRawStagingBuffer != VK_NULL_HANDLE && newBytes <= blockRawStagingCapacityBytes * 2) {
            newBytes = blockRawStagingCapacityBytes * 2;
        }
        long[] bm = createMappedBuffer(newBytes, VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        if (bm == null) { fail("create block raw staging buffer", -1); return; }
        if (blockRawStagingBuffer != VK_NULL_HANDLE && blockRawStagingMappedAddr != 0) {
            MemoryUtil.memCopy(blockRawStagingMappedAddr, bm[2], blockRawStagingUsed);
        }
        destroyBufferAndMemory(blockRawStagingBuffer, blockRawStagingMemory);
        blockRawStagingBuffer = bm[0];
        blockRawStagingMemory = bm[1];
        blockRawStagingMappedAddr = bm[2];
        blockRawStagingCapacityBytes = newBytes;
    }

    /** Grow the PALETTE raw-spill device buffer if a new raw section no longer
     *  fits. Grows independently of the packed buffer (raw is ~13.5% of world). */
    private void growRawSlots() {
        if (blockRawNextIndex < blockRawCapacitySlots) return;
        long slots = Math.min(Math.max(blockRawCapacitySlots * 2, 4096), MAX_BLOCK_SLOTS);
        long[] rbm = createDeviceBuffer(slots * BLOCK_RAW_STRIDE_BYTES,
            VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT);
        if (rbm == null) { fail("create block raw buffer", -1); return; }
        if (blockRawBuffer != VK_NULL_HANDLE) {
            pendingGrowOldRaw = blockRawBuffer;
            pendingGrowOldRawMemory = blockRawMemory;
            pendingGrowRawBytes = blockRawNextIndex * BLOCK_RAW_STRIDE_BYTES;
        }
        blockRawBuffer = rbm[0];
        blockRawMemory = rbm[1];
        blockRawCapacitySlots = slots;
    }

    /** Upload pending block payloads (staging -> device-local) and execute
     *  the pending grow copy (old device buffer -> new) into the trace cb
     *  before the dispatch; retire the old grow buffer for postFrame. */
    private void flushBlockUploads(VkCommandBuffer cb) {
        if (pendingBlockUploads.isEmpty() && pendingGrowBytes == 0 &&
            pendingRawUploads.isEmpty() && pendingGrowRawBytes == 0) return;
        try (MemoryStack stack = stackPush()) {
            if (pendingGrowBytes > 0) {
                VkBufferCopy.Buffer grow = VkBufferCopy.calloc(1, stack);
                grow.get(0).srcOffset(0).dstOffset(0).size(pendingGrowBytes);
                VK10.vkCmdCopyBuffer(cb, pendingGrowOldBuffer, blockBuffer, grow);
                retiredBuffers.add(new long[]{ pendingGrowOldBuffer, pendingGrowOldMemory });
                pendingGrowOldBuffer = pendingGrowOldMemory = VK_NULL_HANDLE;
                pendingGrowBytes = 0;
            }
            if (pendingGrowRawBytes > 0) {
                VkBufferCopy.Buffer grow = VkBufferCopy.calloc(1, stack);
                grow.get(0).srcOffset(0).dstOffset(0).size(pendingGrowRawBytes);
                VK10.vkCmdCopyBuffer(cb, pendingGrowOldRaw, blockRawBuffer, grow);
                retiredBuffers.add(new long[]{ pendingGrowOldRaw, pendingGrowOldRawMemory });
                pendingGrowOldRaw = pendingGrowOldRawMemory = VK_NULL_HANDLE;
                pendingGrowRawBytes = 0;
            }
            if (!pendingBlockUploads.isEmpty()) {
                VkBufferCopy.Buffer copies = VkBufferCopy.calloc(pendingBlockUploads.size(), stack);
                for (int i = 0; i < pendingBlockUploads.size(); i++) {
                    long[] u = pendingBlockUploads.get(i);
                    copies.get(i)
                        .srcOffset(u[0])
                        .dstOffset(u[1] * BLOCK_PACKED_STRIDE_BYTES)
                        .size(BLOCK_PACKED_STRIDE_BYTES);
                }
                VK10.vkCmdCopyBuffer(cb, blockStagingBuffer, blockBuffer, copies);
                pendingBlockUploads.clear();
                blockStagingUsed = 0;
            }
            if (!pendingRawUploads.isEmpty()) {
                VkBufferCopy.Buffer copies = VkBufferCopy.calloc(pendingRawUploads.size(), stack);
                for (int i = 0; i < pendingRawUploads.size(); i++) {
                    long[] u = pendingRawUploads.get(i);
                    copies.get(i)
                        .srcOffset(u[0])
                        .dstOffset(u[1] * BLOCK_RAW_STRIDE_BYTES)
                        .size(BLOCK_RAW_STRIDE_BYTES);
                }
                VK10.vkCmdCopyBuffer(cb, blockRawStagingBuffer, blockRawBuffer, copies);
                pendingRawUploads.clear();
                blockRawStagingUsed = 0;
            }
            // Make the copied payloads visible to the shader reads.
            int barCount = (blockBuffer != VK_NULL_HANDLE ? 1 : 0) + (blockRawBuffer != VK_NULL_HANDLE ? 1 : 0);
            VkBufferMemoryBarrier.Buffer bar = VkBufferMemoryBarrier.calloc(barCount > 0 ? barCount : 1, stack);
            int bi = 0;
            if (blockBuffer != VK_NULL_HANDLE) {
                bar.get(bi++)
                    .sType(VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
                    .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_SHADER_READ_BIT)
                    .buffer(blockBuffer)
                    .offset(0)
                    .size(VK10.VK_WHOLE_SIZE);
            }
            if (blockRawBuffer != VK_NULL_HANDLE) {
                bar.get(bi)
                    .sType(VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
                    .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_SHADER_READ_BIT)
                    .buffer(blockRawBuffer)
                    .offset(0)
                    .size(VK10.VK_WHOLE_SIZE);
            }
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                0, null, bar, null);
        }
    }

private void freeBlockBuffers() {
        destroyBufferAndMemory(blockBuffer, blockMemory);
        destroyBufferAndMemory(blockRawBuffer, blockRawMemory);
        destroyBufferAndMemory(metaBuffer, metaMemory);
        destroyBufferAndMemory(boxPoolBuffer, boxPoolMemory);
        destroyBufferAndMemory(blockStagingBuffer, blockStagingMemory);
        destroyBufferAndMemory(blockRawStagingBuffer, blockRawStagingMemory);
        destroyBufferAndMemory(pendingGrowOldBuffer, pendingGrowOldMemory);
        destroyBufferAndMemory(pendingGrowOldRaw, pendingGrowOldRawMemory);
        for (long[] r : retiredBuffers) destroyBufferAndMemory(r[0], r[1]);
        retiredBuffers.clear();
        blockBuffer = blockMemory = metaBuffer = metaMemory = VK_NULL_HANDLE;
        blockRawBuffer = blockRawMemory = VK_NULL_HANDLE;
        boxPoolBuffer = boxPoolMemory = VK_NULL_HANDLE;
        blockStagingBuffer = blockStagingMemory = VK_NULL_HANDLE;
        blockRawStagingBuffer = blockRawStagingMemory = VK_NULL_HANDLE;
        pendingGrowOldBuffer = pendingGrowOldMemory = VK_NULL_HANDLE;
        pendingGrowOldRaw = pendingGrowOldRawMemory = VK_NULL_HANDLE;
        blockStagingMappedAddr = 0;
        blockRawStagingMappedAddr = 0;
        metaMappedAddr = 0;
        boxPoolMappedAddr = 0;
        blockStagingCapacityBytes = blockStagingUsed = 0;
        blockRawStagingCapacityBytes = blockRawStagingUsed = 0;
        pendingBlockUploads.clear();
        pendingRawUploads.clear();
        pendingGrowBytes = 0;
        pendingGrowRawBytes = 0;
        blockCapacitySlots = 0;
        blockRawCapacitySlots = 0;
        blockRawNextIndex = 0;
        blockCapacitySlots = metaCapacitySlots = 0;
        boxPoolCapacityBytes = 0;
    }

    private void buildDirtySections() {
        if (pending.isEmpty()) return;
        int batchSize = Math.min(pending.size(), buildBatchPerFrame);

        // Pass 1: snapshot each section's block payload ONCE into a stable
        // native copy (the world-gen thread mutates the node's buffer while
        // we build, which previously tore the geometry/box/texture reads
        // apart) and derive AABB counts from that same snapshot.
        ByteBuffer[] snap = new ByteBuffer[batchSize];
        int[] counts = new int[batchSize];
        float[][] prebuilt = new float[batchSize][];
        long totalAabbs = 0;
        for (int i = 0; i < batchSize; i++) {
            ChunkNode node = pending.get(i);
            snap[i] = snapshotBlockData(node);
            if (node.isUniform() && isFullUniform(node)) {
                counts[i] = 1;
                prebuilt[i] = null; // writeAabbs/appends handle the uniform full path
            } else {
                prebuilt[i] = buildBoxes(snap[i].asShortBuffer());
                counts[i] = prebuilt[i].length / 6;
            }
            totalAabbs += counts[i];
        }
        if (totalAabbs == 0) {
            freeSnapshots(snap);
            return;
        }
        // BLOB-HUNT: triangle vertices are 18x bigger per box than AABBs.
        long geomBytesPerBox = BLOB_HUNT_TRIANGLES ? TRI_BYTES_PER_BOX : AABB_BYTES;
        ensureAabbStaging(totalAabbs * geomBytesPerBox);
        ensureAabbDevice(totalAabbs * geomBytesPerBox);
        if (aabbDeviceBuffer == VK_NULL_HANDLE) {
            freeSnapshots(snap);
            return;
        }
        if (!firstBatchLogged) {
            firstBatchLogged = true;
            VoxelRMod.LOGGER.warn("[VoxelR][vk] RT first BLAS batch: sections={} aabbs={} staging={}KB device={}KB{}",
                batchSize, totalAabbs, aabbCapacityBytes >> 10, aabbDeviceCapacityBytes >> 10,
                BLOB_HUNT_TRIANGLES ? " [TRI-BLOBHUNT]" : "");
        }

        // Pass 2: write AABBs (world space) into the staging buffer (for BLAS)
        // and into the persistent box pool (for the shader's manual ray-box
        // test), plus the per-section block payload (4096 shorts + section
        // origin meta) into the grow-only block buffers. Slot == customIndex
        // of the instance.
        long[] offsets = new long[batchSize]; // byte offset into staging
        long[] slots = new long[batchSize];   // block-data slot per section
        long[] boxBases = new long[batchSize];
        long writeOff = 0;
        for (int i = 0; i < batchSize; i++) {
            ChunkNode node = pending.get(i);
            ShortBuffer sb = snap[i].asShortBuffer();
            offsets[i] = writeOff;
            // BLOB-HUNT: staging holds 12 tris/box instead of AABB pairs.
            if (BLOB_HUNT_TRIANGLES) writeTriangles(node, aabbMappedAddr + writeOff, counts[i], sb);
            else writeAabbs(node, aabbMappedAddr + writeOff, counts[i], prebuilt[i]);
            writeOff += (long) counts[i] * geomBytesPerBox;
            boxBases[i] = appendBoxesToPool(node, counts[i], prebuilt[i]);
            slots[i] = allocBlockSlot(node, boxBases[i], counts[i], snap[i]);
            boxBases[i] = node.getBoxBase();
            slotToKey.put(slots[i], pack(node.cx, node.cy, node.cz));
            keyToNode.put(pack(node.cx, node.cy, node.cz), node);
        }
        freeSnapshots(snap);

        try (MemoryStack stack = stackPush()) {
            // Pass 3: query build sizes, allocate result buffers, create BLAS
            // objects (host-side only; GPU work happens in pass 4).
            long[] blasHandles = new long[batchSize];
            long[] blasChunkIdx = new long[batchSize];
            long[] blasOffsets = new long[batchSize];
            long[] blasSizes = new long[batchSize];
            int[] maxScratch = new int[]{ 0 };

            for (int i = 0; i < batchSize; i++) {
                // Per-section frame: the LWJGL MemoryStack has a fixed capacity
                // and cannot grow mid-frame, so the ~400 B of build structs per
                // section must not accumulate in one frame (they are all copied
                // out synchronously by the API calls).
                // N-geometry-per-BLAS needs ~350 B per box on the stack
                // (VkAccelerationStructureGeometryKHR + data union + aabbs +
                // addr + build-range). Generous 2 MB cap handles sections
                // with thousands of boxes.
                int boxCount = counts[i];
                try (MemoryStack st = stackPush()) {
                VkAccelerationStructureBuildSizesInfoKHR sizes =
                    VkAccelerationStructureBuildSizesInfoKHR.calloc(st)
                        .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_SIZES_INFO_KHR);
                if (BLOB_HUNT_TRIANGLES) {
                    // BLOB-HUNT EXPERIMENT: declare the geometry as triangles
                    // (12 per box, implicit indexing, identity transform).
                    VkDeviceOrHostAddressConstKHR dataAddr = VkDeviceOrHostAddressConstKHR.calloc(st)
                        .deviceAddress(getBufferDeviceAddress(aabbDeviceBuffer) + offsets[i]);
                    VkAccelerationStructureGeometryDataKHR gd = VkAccelerationStructureGeometryDataKHR.calloc(st);
                    VkAccelerationStructureGeometryTrianglesDataKHR tris =
                        VkAccelerationStructureGeometryTrianglesDataKHR.calloc(st)
                            .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_TRIANGLES_DATA_KHR)
                            .vertexFormat(VK_FORMAT_R32G32B32_SFLOAT)
                            .vertexData(dataAddr)
                            .vertexStride(12)
                            .maxVertex(boxCount * 12 * 3 - 1)
                            .indexType(VK_INDEX_TYPE_NONE_KHR);
                    gd.triangles(tris);
                    VkAccelerationStructureGeometryKHR.Buffer geom = VkAccelerationStructureGeometryKHR.calloc(1, st);
                    geom.get(0)
                        .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
                        .geometryType(VK_GEOMETRY_TYPE_TRIANGLES_KHR)
                        .geometry(gd)
                        .flags(0);
                    VkAccelerationStructureBuildGeometryInfoKHR.Buffer info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, st);
                    info.get(0)
                        .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
                        .type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                        .flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                        .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                        .geometryCount(1)
                        .pGeometries(geom);
                    vkGetAccelerationStructureBuildSizesKHR(core.getDevice(), VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
                        info.get(0), st.ints(boxCount * 12), sizes);
                } else {
                    // GEOMETRY-INDEX FIX: one geometry per AABB so that
                    // gl_GeometryIndexEXT == pGeometries array index (stable),
                    // replacing gl_PrimitiveID which is reordered by the driver's
                    // BVH builder and causes the prim-box mismatch ("blob").
                    //
                    // Heap-allocated: N * ~350 B per section can exceed the
                    // fixed-size MemoryStack (default 256 KB).
                    VkAccelerationStructureGeometryKHR.Buffer geom =
                        VkAccelerationStructureGeometryKHR.calloc(boxCount);
                    // We need a long-lived array for the aabbs sub-structs
                    // because gd.aabbs(aabbs) copies the union data.
                    VkAccelerationStructureGeometryAabbsDataKHR[] aabbsArr =
                        new VkAccelerationStructureGeometryAabbsDataKHR[boxCount];
                    for (int g = 0; g < boxCount; g++) {
                        VkDeviceOrHostAddressConstKHR aabbAddr =
                            VkDeviceOrHostAddressConstKHR.calloc()
                                .deviceAddress(getBufferDeviceAddress(aabbDeviceBuffer)
                                    + offsets[i] + (long) g * AABB_BYTES);
                        VkAccelerationStructureGeometryDataKHR gd =
                            VkAccelerationStructureGeometryDataKHR.calloc();
                        VkAccelerationStructureGeometryAabbsDataKHR aabbs =
                            VkAccelerationStructureGeometryAabbsDataKHR.calloc()
                                .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_AABBS_DATA_KHR)
                                .data(aabbAddr)
                                .stride(AABB_BYTES);
                        aabbsArr[g] = aabbs;
                        gd.aabbs(aabbs);
                        geom.get(g)
                            .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
                            .geometryType(VK_GEOMETRY_TYPE_AABBS_KHR)
                            .geometry(gd)
                            .flags(0);
                    }
                    VkAccelerationStructureBuildGeometryInfoKHR.Buffer info =
                        VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, st);
                    info.get(0)
                        .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
                        .type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                        .flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                        .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                        .geometryCount(boxCount)
                        .pGeometries(geom);
                    IntBuffer maxPrimCounts = st.mallocInt(boxCount);
                    for (int g = 0; g < boxCount; g++) maxPrimCounts.put(g, 1);
                    vkGetAccelerationStructureBuildSizesKHR(core.getDevice(),
                        VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
                        info.get(0), maxPrimCounts, sizes);
                    // Free heap-allocated geometry structs
                    geom.free();
                    for (int g = 0; g < boxCount; g++) {
                        aabbsArr[g].free();
                    }
                }
                maxScratch[0] = Math.max(maxScratch[0], (int) sizes.buildScratchSize());

                long blasSize = sizes.accelerationStructureSize();
                totalBlasUsedBytes += blasSize;
                blasSizes[i] = blasSize;
                long[] slot = new long[2];
                if (!allocBlasSlot(blasSize, slot)) { fail("alloc BLAS slot", -1); return; }
                blasChunkIdx[i] = slot[0];
                blasOffsets[i] = slot[1];

                VkAccelerationStructureCreateInfoKHR ci = VkAccelerationStructureCreateInfoKHR.calloc(st)
                    .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_CREATE_INFO_KHR)
                    .buffer(blasChunks.get((int) slot[0]).buffer)
                    .offset(slot[1])
                    .size(sizes.accelerationStructureSize())
                    .type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR);
                LongBuffer pAS = st.mallocLong(1);
                int err = vkCreateAccelerationStructureKHR(core.getDevice(), ci, null, pAS);
                if (err != VK_SUCCESS) { fail("vkCreateAccelerationStructureKHR(BLAS)", err); return; }
                blasHandles[i] = pAS.get(0);
                }
            }

            // Each build gets its own scratch region: some drivers fault when
            // multiple builds share one scratch region in a single command
            // buffer (Khronos samples use per-build offsets as well).
            int align = Math.max(1, minScratchAlignment);
            int scratchPerBuild = (maxScratch[0] + align - 1) / align * align;
            if (!scratchLogged) {
                scratchLogged = true;
                VoxelRMod.LOGGER.warn("[VoxelR][vk] RT BLAS scratch: {}KB per build x {} = {}KB (align {})",
                    scratchPerBuild >> 10, batchSize, ((long) scratchPerBuild * batchSize) >> 10, align);
            }
            ensureBlasScratch((long) scratchPerBuild * batchSize);

            // Pass 4: one command buffer, one build command per section, each
            // with its own scratch region.
            long cmd = core.allocCommandBuffer();
            if (cmd == VK_NULL_HANDLE) return;
            VkCommandBuffer cb = new VkCommandBuffer(cmd, core.getDevice());
            VkCommandBufferBeginInfo begin = VkCommandBufferBeginInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            int err = vkBeginCommandBuffer(cb, begin);
            if (err != VK_SUCCESS) { core.freeCommandBuffer(cmd); return; }

            // Copy the CPU-written AABBs into device-local memory first: some
            // drivers fault (device loss) when an AS build reads host-visible
            // input, and all reference samples stage the input device-locally.
            VkBufferCopy.Buffer copy = VkBufferCopy.calloc(1, stack);
            copy.get(0)
                .srcOffset(0)
                .dstOffset(0)
                .size(totalAabbs * (BLOB_HUNT_TRIANGLES ? TRI_BYTES_PER_BOX : AABB_BYTES));
            VK10.vkCmdCopyBuffer(cb, aabbBuffer, aabbDeviceBuffer, copy);

            // BLOB FIX: order the copy BEFORE the AS builds read the input.
            // Without this barrier the builds raced the DMA transfer and
            // ingested stale bytes from previous batches at these offsets —
            // geometry silently disagreed with the box pool/payload (the
            // "blob": stretched textures / air-colored patches, worst under
            // movement churn).
            try (MemoryStack st2 = stackPush()) {
                VkBufferMemoryBarrier.Buffer bb = VkBufferMemoryBarrier.calloc(1, st2);
                bb.get(0)
                    .sType(VK11.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
                    .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .buffer(aabbDeviceBuffer)
                    .offset(0)
                    .size(VK10.VK_WHOLE_SIZE);
                vkCmdPipelineBarrier(cb,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                    0, null, bb, null);
            }

            for (int i = 0; i < batchSize; i++) {
                int boxCount = counts[i];
                try (MemoryStack st = stackPush()) {
                if (BLOB_HUNT_TRIANGLES) {
                    // BLOB-HUNT EXPERIMENT: same triangles declaration as pass 3.
                    VkDeviceOrHostAddressConstKHR dataAddr = VkDeviceOrHostAddressConstKHR.calloc(st)
                        .deviceAddress(getBufferDeviceAddress(aabbDeviceBuffer) + offsets[i]);
                    VkAccelerationStructureGeometryDataKHR gd = VkAccelerationStructureGeometryDataKHR.calloc(st);
                    VkAccelerationStructureGeometryTrianglesDataKHR tris =
                        VkAccelerationStructureGeometryTrianglesDataKHR.calloc(st)
                            .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_TRIANGLES_DATA_KHR)
                            .vertexFormat(VK_FORMAT_R32G32B32_SFLOAT)
                            .vertexData(dataAddr)
                            .vertexStride(12)
                            .maxVertex(boxCount * 12 * 3 - 1)
                            .indexType(VK_INDEX_TYPE_NONE_KHR);
                    gd.triangles(tris);
                    VkAccelerationStructureGeometryKHR.Buffer geom = VkAccelerationStructureGeometryKHR.calloc(1, st);
                    geom.get(0)
                        .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
                        .geometryType(VK_GEOMETRY_TYPE_TRIANGLES_KHR)
                        .geometry(gd)
                        .flags(0);
                    VkAccelerationStructureBuildGeometryInfoKHR.Buffer info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, st);
                    info.get(0)
                        .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
                        .type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                        .flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                        .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                        .dstAccelerationStructure(blasHandles[i])
                        .geometryCount(1)
                        .pGeometries(geom)
                        .scratchData(VkDeviceOrHostAddressKHR.calloc(st).deviceAddress(
                            getBufferDeviceAddress(blasScratchBuffer) + (long) i * scratchPerBuild));
                    VkAccelerationStructureBuildRangeInfoKHR range = VkAccelerationStructureBuildRangeInfoKHR.calloc(st)
                        .primitiveCount(boxCount * 12)
                        .primitiveOffset(0)
                        .firstVertex(0)
                        .transformOffset(0);
                    vkCmdBuildAccelerationStructuresKHR(cb, info, st.pointers(range.address()));
                } else {
                    // GEOMETRY-INDEX FIX: one geometry per AABB (same layout as
                    // pass 3) so that gl_GeometryIndexEXT is the stable
                    // pGeometries array index instead of the driver-reordered
                    // gl_PrimitiveID.
                    //
                    // Heap-allocated (same reason as pass 3).
                    VkAccelerationStructureGeometryKHR.Buffer geom =
                        VkAccelerationStructureGeometryKHR.calloc(boxCount);
                    VkAccelerationStructureGeometryAabbsDataKHR[] aabbsArr =
                        new VkAccelerationStructureGeometryAabbsDataKHR[boxCount];
                    for (int g = 0; g < boxCount; g++) {
                        VkDeviceOrHostAddressConstKHR aabbAddr =
                            VkDeviceOrHostAddressConstKHR.calloc()
                                .deviceAddress(getBufferDeviceAddress(aabbDeviceBuffer)
                                    + offsets[i] + (long) g * AABB_BYTES);
                        VkAccelerationStructureGeometryDataKHR gd =
                            VkAccelerationStructureGeometryDataKHR.calloc();
                        VkAccelerationStructureGeometryAabbsDataKHR aabbs =
                            VkAccelerationStructureGeometryAabbsDataKHR.calloc()
                                .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_AABBS_DATA_KHR)
                                .data(aabbAddr)
                                .stride(AABB_BYTES);
                        aabbsArr[g] = aabbs;
                        gd.aabbs(aabbs);
                        geom.get(g)
                            .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
                            .geometryType(VK_GEOMETRY_TYPE_AABBS_KHR)
                            .geometry(gd)
                            .flags(0);
                    }
                    VkAccelerationStructureBuildGeometryInfoKHR.Buffer info =
                        VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, st);
                    info.get(0)
                        .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
                        .type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                        .flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                        .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                        .dstAccelerationStructure(blasHandles[i])
                        .geometryCount(boxCount)
                        .pGeometries(geom)
                        .scratchData(VkDeviceOrHostAddressKHR.calloc(st).deviceAddress(
                            getBufferDeviceAddress(blasScratchBuffer) + (long) i * scratchPerBuild));
                    VkAccelerationStructureBuildRangeInfoKHR.Buffer ranges =
                        VkAccelerationStructureBuildRangeInfoKHR.calloc(boxCount, st);
                    for (int g = 0; g < boxCount; g++) {
                        ranges.get(g)
                            .primitiveCount(1)
                            .primitiveOffset(0)
                            .firstVertex(0)
                            .transformOffset(0);
                    }
                    vkCmdBuildAccelerationStructuresKHR(cb, info, st.pointers(ranges.address()));
                    // Free heap-allocated geometry structs after build command recorded
                    geom.free();
                    for (int g = 0; g < boxCount; g++) {
                        aabbsArr[g].free();
                    }
                }
                }
            }
            err = vkEndCommandBuffer(cb);
            if (err != VK_SUCCESS) { core.freeCommandBuffer(cmd); return; }
            core.submitAndWait(cmd, "BLAS batch");
            core.freeCommandBuffer(cmd);

            // Pass 5: device addresses + swap in; destroy old BLAS of rebuilt
            // sections (safe: all builds done, nothing in flight).
            VkAccelerationStructureDeviceAddressInfoKHR ai = VkAccelerationStructureDeviceAddressInfoKHR.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_DEVICE_ADDRESS_INFO_KHR);
            for (int i = 0; i < batchSize; i++) {
                ChunkNode node = pending.get(i);
                SectionGpu g = new SectionGpu();
                g.blas = blasHandles[i];
                g.chunkIdx = (int) blasChunkIdx[i];
                g.blasOffset = blasOffsets[i];
                g.blasSize = blasSizes[i];
                g.aabbCount = counts[i];
                g.cy = node.cy;
                g.slot = (int) slots[i];
                ai.accelerationStructure(g.blas);
                g.deviceAddress = vkGetAccelerationStructureDeviceAddressKHR(core.getDevice(), ai);
                if (!blasAddrLogged && i == 0) {
                    blasAddrLogged = true;
                    VoxelRMod.LOGGER.warn("[VoxelR][vk] RT blas[0] addr=0x{} (aabbDev=0x{}, staging=0x{})",
                        Long.toHexString(g.deviceAddress),
                        Long.toHexString(getBufferDeviceAddress(aabbDeviceBuffer)),
                        Long.toHexString(getBufferDeviceAddress(aabbBuffer)));
                }

                long key = pack(node.cx, node.cy, node.cz);
                g.key = key;
                SectionGpu old = sections.put(key, g);
                if (old != null) destroySectionGpu(old);
            }
        }

        // Drop the batch from the pending queue.
        for (int i = 0; i < batchSize; i++) {
            ChunkNode node = pending.get(i);
            long pk = pack(node.cx, node.cy, node.cz);
            pendingKeys.remove(pk);
            Integer est = pendingEstimate.remove(pk);
            if (est != null) totalPendingAabbs -= est;
            totalBuiltAabbs += counts[i];
        }
        pending.subList(0, batchSize).clear();
        tlasDirty = true;
    }

    // ==================================================================
    // CROSS-SECTION MERGE ANALYSIS — one-time profiler pass.
    // Scans built sections, groups by (cx,cz) column, and counts how
    // many box pairs at vertical section boundaries have identical x/z
    // footprints and can be merged into one taller box (zero false
    // positives, zero correctness change).
    // ==================================================================
    private boolean mergeStatsLogged = false;

    private void logCrossSectionMergeStats() {
        if (mergeStatsLogged) return;
        if (!blockTypeHistogramLogged) return; // fire right after palette histogram
        mergeStatsLogged = true;

        // Group built sections by (cx, cz) column.
        java.util.Map<Long, java.util.ArrayList<SectionGpu>> columns = new java.util.HashMap<>();
        for (SectionGpu g : sections.values()) {
            ChunkNode node = keyToNode.get(g.key);
            if (node == null) continue;
            long colKey = pack(node.cx, 0, node.cz);
            columns.computeIfAbsent(colKey, k -> new java.util.ArrayList<>()).add(g);
        }

        int totalBoxes = 0;
        int mergeablePairs = 0;
        int boundaryLower = 0;  // lower-section boxes touching top boundary
        int boundaryUpper = 0;  // upper-section boxes touching bottom boundary
        int columnPairs = 0;    // adjacent section pairs analyzed

        for (java.util.ArrayList<SectionGpu> col : columns.values()) {
            col.sort(java.util.Comparator.comparingInt(g -> g.cy));
            for (SectionGpu g : col) totalBoxes += g.aabbCount;

            for (int i = 0; i < col.size() - 1; i++) {
                SectionGpu lower = col.get(i);
                SectionGpu upper = col.get(i + 1);
                if (upper.cy != lower.cy + 1) continue;
                columnPairs++;

                float boundaryY = (float)(lower.cy + 1) * 16f;

                // Read lower boxes from pool.
                long lMetaOff = (long) lower.slot * META_BYTES_PER_SLOT;
                long lBase = (long) MemoryUtil.memGetFloat(metaMappedAddr + lMetaOff + 16);
                int lCount = lower.aabbCount;

                // Read upper boxes from pool.
                long uMetaOff = (long) upper.slot * META_BYTES_PER_SLOT;
                long uBase = (long) MemoryUtil.memGetFloat(metaMappedAddr + uMetaOff + 16);
                int uCount = upper.aabbCount;

                // For each lower box touching the top boundary, find a matching
                // upper box with the same x/z footprint touching the bottom.
                boolean[] matched = new boolean[uCount];
                for (int li = 0; li < lCount; li++) {
                    long lo = boxPoolMappedAddr + (lBase + li) * BOX_BYTES;
                    float lMinX = MemoryUtil.memGetFloat(lo);
                    float lMinZ = MemoryUtil.memGetFloat(lo + 8);
                    float lMaxX = MemoryUtil.memGetFloat(lo + 16);
                    float lMaxY = MemoryUtil.memGetFloat(lo + 20);
                    float lMaxZ = MemoryUtil.memGetFloat(lo + 24);
                    if (Math.abs(lMaxY - boundaryY) > 0.01f) continue;
                    boundaryLower++;
                    for (int ui = 0; ui < uCount; ui++) {
                        if (matched[ui]) continue;
                        long uo = boxPoolMappedAddr + (uBase + ui) * BOX_BYTES;
                        float uMinX = MemoryUtil.memGetFloat(uo);
                        float uMinY = MemoryUtil.memGetFloat(uo + 4);
                        float uMinZ = MemoryUtil.memGetFloat(uo + 8);
                        float uMaxX = MemoryUtil.memGetFloat(uo + 16);
                        float uMaxZ = MemoryUtil.memGetFloat(uo + 24);
                        if (Math.abs(uMinY - boundaryY) > 0.01f) continue;
                        boundaryUpper++;
                        if (Math.abs(lMinX - uMinX) < 0.01f &&
                            Math.abs(lMaxX - uMaxX) < 0.01f &&
                            Math.abs(lMinZ - uMinZ) < 0.01f &&
                            Math.abs(lMaxZ - uMaxZ) < 0.01f) {
                            mergeablePairs++;
                            matched[ui] = true;
                            break;
                        }
                    }
                }
            }
        }

        VoxelRMod.LOGGER.warn("[VoxelR][vk] CROSS-SECTION MERGE ANALYSIS: " +
            "sections={}, totalBoxes={}, columnPairs={}, " +
            "boundaryLower={}, boundaryUpper={}, mergeablePairs={}, " +
            "boxesEliminated={}, reduction={}",
            sections.size(), totalBoxes, columnPairs,
            boundaryLower, boundaryUpper, mergeablePairs,
            mergeablePairs,
            totalBoxes > 0 ? String.format("%.1f%%", mergeablePairs * 100.0 / totalBoxes) : "0%");
    }

    private static int cellIdx(int x, int y, int z) {
        return x | (z << 4) | (y << 8);
    }

    private static int blockIdAt(ShortBuffer sb, int x, int y, int z) {
        return sb.get(cellIdx(x, y, z)) & 0xFFFF;
    }

    private int shapeKind(int b) {
        return (shapeData != null) ? shapeData.kind(b) : VkShapeData.SHAPE_FULL;
    }

    /** A section whose single block (or air) is a full cube keeps the one-box
     *  fast path; uniform non-full sections must emit per-cell shape boxes. */
    private boolean isFullUniform(ChunkNode node) {
        short b = node.getUniformBlockId();
        if (b == 0) return true;
        int k = (shapeData != null) ? shapeData.kind(b & 0xFFFF) : VkShapeData.SHAPE_FULL;
        return k == VkShapeData.SHAPE_FULL;
    }

    private static float[] ensureBoxCap(float[] a, int n, int need) {
        if (n + need <= a.length) return a;
        int cap = a.length;
        while (cap < n + need) cap *= 2;
        return Arrays.copyOf(a, cap);
    }

    /** Greedy-solid = a real block that is NOT an AABB-shaped non-full block
     *  (triangle/cross blocks stay opaque cubes until the triangle phase). */
    private boolean isGreedySolid(ShortBuffer sb, int x, int y, int z) {
        int b = blockIdAt(sb, x, y, z);
        return b != 0 && shapeKind(b) != VkShapeData.SHAPE_AABB;
    }

    /**
     * Builds the AABB list (6 floats per box, local 0-15 coords) for a section.
     * Must be the single source of truth for both estimateAabbs (count) and
     * writeAabbs (contents), so they can never disagree. Mode selected by
     * RT_AABB_MODE: 0=one box per section, 1=one box per solid Y-run per
     * column, 2=per-block greedy merge (maximal fully-solid boxes) + the GL
     * shape AABBs for non-full blocks (slabs/stairs/fences: each shape box
     * becomes its own AABB primitive, exactly like voxel.comp's shape path).
     */
    private float[] buildBoxes(ShortBuffer sb) {
        if (RT_AABB_MODE == 0) {
            return new float[]{ 0, 0, 0, 16, 16, 16 };
        }
        float[] boxes = new float[4096 * 6];
        int n = 0;
        if (RT_AABB_MODE == 3) {
            // BLOB-isolation: one 1x1x1 box per solid cell, NO merging.
            for (int lz = 0; lz < 16; lz++) {
                for (int ly = 0; ly < 16; ly++) {
                    for (int lx = 0; lx < 16; lx++) {
                        if (blockIdAt(sb, lx, ly, lz) == 0) continue;
                        boxes[n++] = lx; boxes[n++] = ly; boxes[n++] = lz;
                        boxes[n++] = lx + 1; boxes[n++] = ly + 1; boxes[n++] = lz + 1;
                    }
                }
            }
            return Arrays.copyOf(boxes, n);
        }
        if (RT_AABB_MODE == 1) {
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    int runStart = -1;
                    for (int ly = 0; ly < 16; ly++) {
                        boolean solid = blockIdAt(sb, lx, ly, lz) != 0;
                        if (solid && runStart < 0) runStart = ly;
                        else if (!solid && runStart >= 0) {
                            boxes[n++] = lx; boxes[n++] = runStart; boxes[n++] = lz;
                            boxes[n++] = lx + 1; boxes[n++] = ly; boxes[n++] = lz + 1;
                            runStart = -1;
                        }
                    }
                    if (runStart >= 0) {
                        boxes[n++] = lx; boxes[n++] = runStart; boxes[n++] = lz;
                        boxes[n++] = lx + 1; boxes[n++] = 16; boxes[n++] = lz + 1;
                    }
                }
            }
            return Arrays.copyOf(boxes, n);
        }
        // Mode 2: greedy merge over FULL-cube cells (a shaped cell can never be
        // swallowed by a merged box); triangle/cross cells stay greedy-solid.
        byte[] visited = new byte[4096];
        for (int lz = 0; lz < 16; lz++) {
            for (int ly = 0; ly < 16; ly++) {
                for (int lx = 0; lx < 16; lx++) {
                    if (visited[cellIdx(lx, ly, lz)] != 0) continue;
                    int b = blockIdAt(sb, lx, ly, lz);
                    if (b == 0 || shapeKind(b) == VkShapeData.SHAPE_AABB) continue;
                    int xMax = lx;
                    while (xMax + 1 < 16 && visited[cellIdx(xMax + 1, ly, lz)] == 0 && isGreedySolid(sb, xMax + 1, ly, lz)) xMax++;
                    int yMax = ly;
                    boolean growY = true;
                    while (growY && yMax + 1 < 16) {
                        for (int cx = lx; cx <= xMax; cx++) {
                            if (visited[cellIdx(cx, yMax + 1, lz)] != 0 || !isGreedySolid(sb, cx, yMax + 1, lz)) { growY = false; break; }
                        }
                        if (growY) yMax++;
                    }
                    int zMax = lz;
                    boolean growZ = true;
                    while (growZ && zMax + 1 < 16) {
                        for (int cy = ly; cy <= yMax; cy++) {
                            for (int cx = lx; cx <= xMax; cx++) {
                                if (visited[cellIdx(cx, cy, zMax + 1)] != 0 || !isGreedySolid(sb, cx, cy, zMax + 1)) { growZ = false; break; }
                            }
                            if (!growZ) break;
                        }
                        if (growZ) zMax++;
                    }
                    for (int cz = lz; cz <= zMax; cz++) {
                        for (int cy = ly; cy <= yMax; cy++) {
                            for (int cx = lx; cx <= xMax; cx++) {
                                visited[cellIdx(cx, cy, cz)] = 1;
                            }
                        }
                    }
                    boxes = ensureBoxCap(boxes, n, 6);
                    boxes[n++] = lx; boxes[n++] = ly; boxes[n++] = lz;
                    boxes[n++] = xMax + 1; boxes[n++] = yMax + 1; boxes[n++] = zMax + 1;
                }
            }
        }
        // Shape pass: GL AABB-shaped blocks (slabs/stairs/fences/...) emit their
        // actual boxes (block-local 0..1 floats from BlockShapeData; section
        // local coords = cell + shape box), like voxel.comp's shape intersect.
        float[] d = (shapeData != null) ? shapeData.data() : null;
        if (d != null) {
            for (int lz = 0; lz < 16; lz++) {
                for (int ly = 0; ly < 16; ly++) {
                    for (int lx = 0; lx < 16; lx++) {
                        int b = blockIdAt(sb, lx, ly, lz);
                        if (b == 0 || shapeKind(b) != VkShapeData.SHAPE_AABB) continue;
                        int nb = shapeData.aabbCount(b);
                        for (int j = 0; j < nb; j++) {
                            int off = shapeData.aabbDataOffset(b, j);
                            boxes = ensureBoxCap(boxes, n, 6);
                            boxes[n++] = lx + d[off];
                            boxes[n++] = ly + d[off + 1];
                            boxes[n++] = lz + d[off + 2];
                            boxes[n++] = lx + d[off + 3];
                            boxes[n++] = ly + d[off + 4];
                            boxes[n++] = lz + d[off + 5];
                        }
                    }
                }
            }
        }
        return Arrays.copyOf(boxes, n);
    }

    private int estimateAabbs(ChunkNode node) {
        // Cheap upper bound ONLY for the pending-progress display. The real
        // per-section count is computed from the batch's snapshot (buildDirty
        // Pass 1), which also sizes staging/device — so this must NOT run a
        // full buildBoxes here (that tripled the geometry work per section
        // and tanked FPS once shapes made buildBoxes heavier).
        if (node.isUniform() && isFullUniform(node)) return 1; // one box covering the whole section
        return node.isUniform() ? 64 : 1024;
    }

    private void writeAabbs(ChunkNode node, long addr, int count, float[] boxes) {
        ByteBuffer dst = memByteBuffer(addr, count * AABB_BYTES).order(ByteOrder.nativeOrder());
        float x0 = node.cx * 16f, y0 = node.cy * 16f, z0 = node.cz * 16f;
        if (node.isUniform() && isFullUniform(node)) {
            dst.putFloat(x0).putFloat(y0).putFloat(z0)
               .putFloat(x0 + 16f).putFloat(y0 + 16f).putFloat(z0 + 16f);
            return;
        }
        for (int i = 0; i < count; i++) {
            int b = i * 6;
            dst.putFloat(x0 + boxes[b]).putFloat(y0 + boxes[b + 1]).putFloat(z0 + boxes[b + 2])
               .putFloat(x0 + boxes[b + 3]).putFloat(y0 + boxes[b + 4]).putFloat(z0 + boxes[b + 5]);
        }
    }

    // ==================================================================
    // BLOB-HUNT EXPERIMENT helpers (temporary — remove with the flag).
    // ==================================================================

    /** Writes one triangle (3 x vec3 float) into the staging buffer. */
    private ByteBuffer putTri(ByteBuffer dst, float ax, float ay, float az,
                              float bx, float by, float bz,
                              float cx, float cy, float cz) {
        dst.putFloat(ax).putFloat(ay).putFloat(az);
        dst.putFloat(bx).putFloat(by).putFloat(bz);
        dst.putFloat(cx).putFloat(cy).putFloat(cz);
        return dst;
    }

    /** BLOB-HUNT: write `count` boxes as 12 axis-aligned triangles each
     *  (36 vec3 vertices, R32G32B32, tight packing, world coords).
     *  Emission order matches the shader's face codes so the query can
     *  decode face = (prim % 12) / 2 and boxIdx = prim / 12:
     *  tris 0-1:+X  2-3:-X  4-5:+Y  6-7:-Y  8-9:+Z  10-11:-Z. */
    private void writeTriangles(ChunkNode node, long addr, int count, ShortBuffer sb) {
        ByteBuffer dst = memByteBuffer(addr, count * TRI_BYTES_PER_BOX).order(ByteOrder.nativeOrder());
        float x0 = node.cx * 16f, y0 = node.cy * 16f, z0 = node.cz * 16f;
        float[] boxes;
        if (node.isUniform() && isFullUniform(node)) {
            boxes = new float[]{ 0, 0, 0, 16, 16, 16 };
        } else {
            boxes = buildBoxes(sb);
        }
        for (int i = 0; i < count; i++) {
            int b = i * 6;
            float bx = x0 + boxes[b],     by = y0 + boxes[b + 1], bz = z0 + boxes[b + 2];
            float ax = x0 + boxes[b + 3], ay = y0 + boxes[b + 4], az = z0 + boxes[b + 5];
            // +X (face 0)
            putTri(dst, ax,by,bz,  ax,by,az,  ax,ay,az);
            putTri(dst, ax,by,bz,  ax,ay,az,  ax,ay,bz);
            // -X (face 1)
            putTri(dst, bx,by,bz,  bx,ay,az,  bx,by,az);
            putTri(dst, bx,by,bz,  bx,ay,bz,  bx,ay,az);
            // +Y (face 2)
            putTri(dst, bx,ay,bz,  bx,ay,az,  ax,ay,az);
            putTri(dst, bx,ay,bz,  ax,ay,az,  ax,ay,bz);
            // -Y (face 3)
            putTri(dst, bx,by,bz,  ax,by,az,  bx,by,az);
            putTri(dst, bx,by,bz,  ax,by,bz,  ax,by,az);
            // +Z (face 4)
            putTri(dst, bx,by,az,  bx,ay,az,  ax,ay,az);
            putTri(dst, bx,by,az,  ax,ay,az,  ax,by,az);
            // -Z (face 5)
            putTri(dst, bx,by,bz,  ax,ay,bz,  bx,ay,bz);
            putTri(dst, bx,by,bz,  ax,by,bz,  ax,by,bz);
        }
    }

    /** Append the section's boxes (world coords, 2 x vec4 per box) to the
     *  persistent pool; returns the base box index for the slot's meta.
     *  Grows by copying: existing boxes must stay at their indexes.
     *  BLOB FIX: no early-return for already-known sections. A rebuild must
     *  publish FRESH boxes — otherwise BLAS prims (new layout) index into
     *  the stale range (old layout), shading reads wrong boxes/cells and
     *  produces the "blob" (stretched textures / sky-colored holes). */
    private long appendBoxesToPool(ChunkNode node, int count, float[] boxes) {
        long bytes = (boxPoolNext + count) * BOX_BYTES;
        if (boxPoolBuffer == VK_NULL_HANDLE || boxPoolCapacityBytes < bytes) {
            long newBytes = Math.max(boxPoolCapacityBytes * 2, Math.max(bytes, 4L * 1024 * 1024));
            long[] bm = createMappedBuffer(newBytes,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            if (bm == null) { fail("create box pool buffer", -1); return -1; }
            if (boxPoolBuffer != VK_NULL_HANDLE && boxPoolMappedAddr != 0) {
                MemoryUtil.memCopy(boxPoolMappedAddr, bm[2], boxPoolNext * BOX_BYTES);
            }
            destroyBufferAndMemory(boxPoolBuffer, boxPoolMemory);
            boxPoolBuffer = bm[0];
            boxPoolMemory = bm[1];
            boxPoolMappedAddr = bm[2];
            boxPoolCapacityBytes = newBytes;
            updateDataDescriptors();
        }
        long base = boxPoolNext;
        ByteBuffer dst = memByteBuffer(boxPoolMappedAddr + base * BOX_BYTES, count * BOX_BYTES).order(ByteOrder.nativeOrder());
        float x0 = node.cx * 16f, y0 = node.cy * 16f, z0 = node.cz * 16f;
        if (node.isUniform() && isFullUniform(node)) {
            dst.putFloat(x0).putFloat(y0).putFloat(z0).putFloat(0f)
               .putFloat(x0 + 16f).putFloat(y0 + 16f).putFloat(z0 + 16f).putFloat(0f);
            boxPoolNext += count;
            node.setBoxBase(base);
            return base;
        }
        for (int i = 0; i < count; i++) {
            int b = i * 6;
            dst.putFloat(x0 + boxes[b]).putFloat(y0 + boxes[b + 1]).putFloat(z0 + boxes[b + 2]).putFloat(0f)
               .putFloat(x0 + boxes[b + 3]).putFloat(y0 + boxes[b + 4]).putFloat(z0 + boxes[b + 5]).putFloat(0f);
        }
        boxPoolNext += count;
        node.setBoxBase(base);
        return base;
    }

    private void destroySectionGpu(SectionGpu g) {
        if (g.blas != VK_NULL_HANDLE) { vkDestroyAccelerationStructureKHR(core.getDevice(), g.blas, null); g.blas = VK_NULL_HANDLE; }
        totalBlasUsedBytes -= g.blasSize;
        g.chunkIdx = -1; // pool slice is reclaimed on world unload / destroy
    }

    // ------------------------------------------------------------------
    // TLAS (instance list + top-level build)
    // ------------------------------------------------------------------

    private void rebuildTlas() {
        if (!tlasDirty) return;
        tlasDirty = false;
        int count = sections.size();
        if (count == 0) {
            tlasValid = false;
            return;
        }
        try (MemoryStack stack = stackPush()) {
            // Instance list (host-visible), one 64 B VkAccelerationStructureInstanceKHR.
            if (!ensureInstanceBuffer(count)) return;
            int i = 0;
            for (SectionGpu g : sections.values()) {
                ByteBuffer slot = memByteBuffer(instanceMappedAddr + (long) i * INSTANCE_BYTES, INSTANCE_BYTES).order(ByteOrder.nativeOrder());
                slot.putFloat(1f).putFloat(0f).putFloat(0f).putFloat(0f); // row 0 (identity, world-space AABBs)
                slot.putFloat(0f).putFloat(1f).putFloat(0f).putFloat(0f); // row 1
                slot.putFloat(0f).putFloat(0f).putFloat(1f).putFloat(0f); // row 2
                slot.putInt((g.slot & 0xFFFFFF) | (0xFF << 24)); // customIndex=slot (block data), mask=0xFF
                slot.putInt(BLOB_HUNT_TRIANGLES ? (VK_GEOMETRY_INSTANCE_FORCE_OPAQUE_BIT_KHR << 24)
                                                : 0); // triangles NEED opaque (auto-commit readable after loop); AABBs need non-opaque so we can confirm with our slab T
                slot.putLong(g.deviceAddress); // accelerationStructureReference at offset 56
                i++;
            }

            // Sizes for the TLAS build.
            VkDeviceOrHostAddressConstKHR instAddr = VkDeviceOrHostAddressConstKHR.calloc(stack)
                .deviceAddress(getBufferDeviceAddress(instanceBuffer));
            VkAccelerationStructureGeometryInstancesDataKHR instances = VkAccelerationStructureGeometryInstancesDataKHR.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_INSTANCES_DATA_KHR)
                .arrayOfPointers(false)
                .data(instAddr);
            VkAccelerationStructureGeometryDataKHR gd = VkAccelerationStructureGeometryDataKHR.calloc(stack);
            gd.instances(instances);
            VkAccelerationStructureGeometryKHR.Buffer geom = VkAccelerationStructureGeometryKHR.calloc(1, stack);
            geom.get(0)
                .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
                .geometryType(VK_GEOMETRY_TYPE_INSTANCES_KHR)
                .geometry(gd)
                .flags(0);
            VkAccelerationStructureBuildGeometryInfoKHR.Buffer info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack);
            info.get(0)
                .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
                .type(VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
                .flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                .geometryCount(1)
                .pGeometries(geom);
            VkAccelerationStructureBuildSizesInfoKHR sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_SIZES_INFO_KHR);
            vkGetAccelerationStructureBuildSizesKHR(core.getDevice(), VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
                info.get(0), stack.ints(count), sizes);

            // Result buffer: reallocate only when it must grow.
            if (sizes.accelerationStructureSize() > tlasCapacityBytes) {
                if (tlas != VK_NULL_HANDLE) {
                    vkDestroyAccelerationStructureKHR(core.getDevice(), tlas, null);
                    tlas = VK_NULL_HANDLE;
                }
                destroyBufferAndMemory(tlasBuffer, tlasMemory);
                long[] bm = createDeviceBuffer(sizes.accelerationStructureSize(),
                    VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT);
                if (bm == null) { fail("create TLAS result buffer", -1); return; }
                tlasBuffer = bm[0];
                tlasMemory = bm[1];
                tlasCapacityBytes = sizes.accelerationStructureSize();
            }
            if (tlas == VK_NULL_HANDLE) {
                VkAccelerationStructureCreateInfoKHR ci = VkAccelerationStructureCreateInfoKHR.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_CREATE_INFO_KHR)
                    .buffer(tlasBuffer)
                    .offset(0)
                    .size(tlasCapacityBytes)
                    .type(VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR);
                LongBuffer pAS = stack.mallocLong(1);
                int err = vkCreateAccelerationStructureKHR(core.getDevice(), ci, null, pAS);
                if (err != VK_SUCCESS) { fail("vkCreateAccelerationStructureKHR(TLAS)", err); return; }
                tlas = pAS.get(0);
            }

            if (sizes.buildScratchSize() > tlasScratchBytes) {
                destroyBufferAndMemory(tlasScratchBuffer, tlasScratchMemory);
                long[] bm = createDeviceBuffer(sizes.buildScratchSize(), VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT);
                if (bm == null) { fail("create TLAS scratch", -1); return; }
                tlasScratchBuffer = bm[0];
                tlasScratchMemory = bm[1];
                tlasScratchBytes = sizes.buildScratchSize();
            }

            long cmd = core.allocCommandBuffer();
            if (cmd == VK_NULL_HANDLE) return;
            VkCommandBuffer cb = new VkCommandBuffer(cmd, core.getDevice());
            VkCommandBufferBeginInfo begin = VkCommandBufferBeginInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            int err = vkBeginCommandBuffer(cb, begin);
            if (err != VK_SUCCESS) { core.freeCommandBuffer(cmd); return; }

            info.get(0).dstAccelerationStructure(tlas);
            info.get(0).scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(getBufferDeviceAddress(tlasScratchBuffer)));
            VkAccelerationStructureBuildRangeInfoKHR range = VkAccelerationStructureBuildRangeInfoKHR.calloc(stack)
                .primitiveCount(count)
                .primitiveOffset(0)
                .firstVertex(0)
                .transformOffset(0);
            vkCmdBuildAccelerationStructuresKHR(cb, info, stack.pointers(range.address()));

            err = vkEndCommandBuffer(cb);
            if (err != VK_SUCCESS) { core.freeCommandBuffer(cmd); return; }
            core.submitAndWait(cmd, "TLAS");
            core.freeCommandBuffer(cmd);

            // Point the descriptor at the new TLAS before the trace runs.
            VkWriteDescriptorSetAccelerationStructureKHR asWrite = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET_ACCELERATION_STRUCTURE_KHR)
                .accelerationStructureCount(1)
                .pAccelerationStructures(stack.longs(tlas));
            VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(1, stack);
            write.get(0)
                .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                .dstSet(descSet)
                .dstBinding(1)
                .dstArrayElement(0)
                .descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR)
                .pNext(asWrite.address());
            vkUpdateDescriptorSets(core.getDevice(), write, null);

            tlasValid = true;
        }
    }

    private void destroyTlas() {
        if (tlas != VK_NULL_HANDLE) { vkDestroyAccelerationStructureKHR(core.getDevice(), tlas, null); tlas = VK_NULL_HANDLE; }
        destroyBufferAndMemory(tlasBuffer, tlasMemory); tlasBuffer = tlasMemory = VK_NULL_HANDLE; tlasCapacityBytes = 0;
        destroyBufferAndMemory(tlasScratchBuffer, tlasScratchMemory); tlasScratchBuffer = tlasScratchMemory = VK_NULL_HANDLE;
    }

    // ------------------------------------------------------------------
    // Buffers, memory, pipeline
    // ------------------------------------------------------------------

    private static int instanceUsage() {
        return VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT | VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
    }

    private static int aabbUsage() {
        return VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT | VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR
            | VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
    }

    private static int instanceMemFlags() {
        return VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    }

    private long[] createMappedBuffer(long size, int usage, int memFlags) {
        try (MemoryStack stack = stackPush()) {
            VkBufferCreateInfo bci = VkBufferCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                .size(size)
                .usage(usage)
                .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            LongBuffer pBuf = stack.mallocLong(1);
            int err = vkCreateBuffer(core.getDevice(), bci, null, pBuf);
            if (err != VK_SUCCESS) { fail("vkCreateBuffer(host)", err); return null; }
            long buf = pBuf.get(0);
            VkMemoryRequirements reqs = VkMemoryRequirements.calloc(stack);
            VK10.vkGetBufferMemoryRequirements(core.getDevice(), buf, reqs);
            int type = findMemType((int) reqs.memoryTypeBits(), memFlags);
            if (type < 0) { vkDestroyBuffer(core.getDevice(), buf, null); fail("no host-visible memory type", -1); return null; }
            VkMemoryAllocateInfo mai = VkMemoryAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                .allocationSize(reqs.size())
                .memoryTypeIndex(type);
            LongBuffer pMem = stack.mallocLong(1);
            err = vkAllocateMemory(core.getDevice(), mai, null, pMem);
            if (err != VK_SUCCESS) { vkDestroyBuffer(core.getDevice(), buf, null); fail("vkAllocateMemory(host)", err); return null; }
            long mem = pMem.get(0);
            err = vkBindBufferMemory(core.getDevice(), buf, mem, 0);
            if (err != VK_SUCCESS) {
                vkFreeMemory(core.getDevice(), mem, null);
                vkDestroyBuffer(core.getDevice(), buf, null);
                fail("vkBindBufferMemory(host)", err);
                return null;
            }
            PointerBuffer pData = stack.callocPointer(1);
            err = vkMapMemory(core.getDevice(), mem, 0, size, 0, pData);
            if (err != VK_SUCCESS) {
                vkFreeMemory(core.getDevice(), mem, null);
                vkDestroyBuffer(core.getDevice(), buf, null);
                fail("vkMapMemory(host)", err);
                return null;
            }
            return new long[]{ buf, mem, pData.get(0) };
        }
    }

    private long[] createDeviceBuffer(long size, int usage) {
        try (MemoryStack stack = stackPush()) {
            VkBufferCreateInfo bci = VkBufferCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                .size(size)
                .usage(usage)
                .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
            LongBuffer pBuf = stack.mallocLong(1);
            int err = vkCreateBuffer(core.getDevice(), bci, null, pBuf);
            if (err != VK_SUCCESS) { fail("vkCreateBuffer(device)", err); return null; }
            long buf = pBuf.get(0);
            VkMemoryRequirements reqs = VkMemoryRequirements.calloc(stack);
            VK10.vkGetBufferMemoryRequirements(core.getDevice(), buf, reqs);
            int type = findMemType((int) reqs.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
            if (type < 0) { vkDestroyBuffer(core.getDevice(), buf, null); fail("no device-local memory type", -1); return null; }
            VkMemoryAllocateInfo mai = VkMemoryAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                .allocationSize(reqs.size())
                .memoryTypeIndex(type);
            LongBuffer pMem = stack.mallocLong(1);
            err = vkAllocateMemory(core.getDevice(), mai, null, pMem);
            if (err != VK_SUCCESS) { vkDestroyBuffer(core.getDevice(), buf, null); fail("vkAllocateMemory(device)", err); return null; }
            long mem = pMem.get(0);
            err = vkBindBufferMemory(core.getDevice(), buf, mem, 0);
            if (err != VK_SUCCESS) {
                vkFreeMemory(core.getDevice(), mem, null);
                vkDestroyBuffer(core.getDevice(), buf, null);
                fail("vkBindBufferMemory(device)", err);
                return null;
            }
            return new long[]{ buf, mem };
        }
    }

    private void destroyBufferAndMemory(long buf, long mem) {
        if (buf != VK_NULL_HANDLE) { vkDestroyBuffer(core.getDevice(), buf, null); }
        if (mem != VK_NULL_HANDLE) { vkFreeMemory(core.getDevice(), mem, null); }
    }

    private int findMemType(int typeBits, int required) {
        try (MemoryStack stack = stackPush()) {
            VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.calloc(stack);
            vkGetPhysicalDeviceMemoryProperties(core.getPhysicalDevice(), memProps);
            for (int i = 0; i < memProps.memoryTypeCount(); i++) {
                if ((typeBits & (1 << i)) != 0 &&
                    (memProps.memoryTypes().get(i).propertyFlags() & required) == required) return i;
            }
        }
        return -1;
    }

    private long getBufferDeviceAddress(long buffer) {
        try (MemoryStack stack = stackPush()) {
            VkBufferDeviceAddressInfo bai = VkBufferDeviceAddressInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_BUFFER_DEVICE_ADDRESS_INFO)
                .buffer(buffer);
            return VK12.vkGetBufferDeviceAddress(core.getDevice(), bai);
        }
    }

    private void queryScratchAlignment() {
        try (MemoryStack stack = stackPush()) {
            VkPhysicalDeviceAccelerationStructurePropertiesKHR asp =
                VkPhysicalDeviceAccelerationStructurePropertiesKHR.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_PROPERTIES_KHR);
            VkPhysicalDeviceProperties2 p2 = VkPhysicalDeviceProperties2.calloc(stack)
                .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2);
            p2.pNext(asp.address());
            VK11.vkGetPhysicalDeviceProperties2(core.getPhysicalDevice(), p2);
            if (asp.minAccelerationStructureScratchOffsetAlignment() > 0) {
                minScratchAlignment = (int) asp.minAccelerationStructureScratchOffsetAlignment();
            }
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceProperties(core.getPhysicalDevice(), props);
            VoxelRMod.LOGGER.warn("[VoxelR][vk] RT device limits: maxMemoryAllocationCount={} maxPerStageDescriptorStorageBuffers={}",
                props.limits().maxMemoryAllocationCount(), props.limits().maxPerStageDescriptorStorageBuffers());
        }
    }

    private void ensureAabbStaging(long bytes) {
        if (aabbBuffer != VK_NULL_HANDLE && aabbCapacityBytes >= bytes) return;
        destroyBufferAndMemory(aabbBuffer, aabbMemory);
        long newBytes = Math.max(aabbCapacityBytes * 2, Math.max(bytes, 16L * 1024 * 1024));
        long[] r = createMappedBuffer(newBytes, aabbUsage(), instanceMemFlags());
        if (r == null) return;
        aabbBuffer = r[0];
        aabbMemory = r[1];
        aabbMappedAddr = r[2];
        aabbCapacityBytes = newBytes;
    }

    private void ensureAabbDevice(long bytes) {
        if (aabbDeviceBuffer != VK_NULL_HANDLE && aabbDeviceCapacityBytes >= bytes) return;
        destroyBufferAndMemory(aabbDeviceBuffer, aabbDeviceMemory);
        aabbDeviceBuffer = aabbDeviceMemory = VK_NULL_HANDLE;
        long newBytes = Math.max(aabbDeviceCapacityBytes * 2, Math.max(bytes, 16L * 1024 * 1024));
        long[] r = createDeviceBuffer(newBytes,
            VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT | VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR | VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT);
        if (r == null) { fail("create AABB device buffer", -1); return; }
        aabbDeviceBuffer = r[0];
        aabbDeviceMemory = r[1];
        aabbDeviceCapacityBytes = newBytes;
    }

    private boolean ensureInstanceBuffer(int count) {
        if (instanceBuffer != VK_NULL_HANDLE && instanceCapacity >= count) return true;
        destroyBufferAndMemory(instanceBuffer, instanceMemory);
        instanceBuffer = instanceMemory = VK_NULL_HANDLE;
        instanceCapacity = 0;
        long[] r = createMappedBuffer((long) count * INSTANCE_BYTES, instanceUsage(), instanceMemFlags());
        if (r == null) return false;
        instanceBuffer = r[0];
        instanceMemory = r[1];
        instanceMappedAddr = r[2];
        instanceCapacity = count;
        return true;
    }

    private void ensureBlasScratch(long bytes) {
        if (blasScratchBuffer != VK_NULL_HANDLE && blasScratchBytes >= bytes) return;
        destroyBufferAndMemory(blasScratchBuffer, blasScratchMemory);
        blasScratchBuffer = blasScratchMemory = VK_NULL_HANDLE;
        long[] bm = createDeviceBuffer(Math.max(bytes, 1L << 20), VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT);
        if (bm == null) { fail("create BLAS scratch", -1); return; }
        blasScratchBuffer = bm[0];
        blasScratchMemory = bm[1];
        blasScratchBytes = bytes;
    }

    // ------------------------------------------------------------------
    // Pipeline (ray-query compute) + descriptors
    // ------------------------------------------------------------------

    private void initPipeline() {
        try (MemoryStack stack = stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(17, stack);
            // Stage masks cover BOTH the ray-query compute path and the RT
            // pipeline path (rgen/rchit/rmiss), so one layout serves both:
            // 0 uOut: compute + rchit + rmiss write it
            // 1 uTLAS: compute + rgen
            // 2 stats: compute + rgen (uRays) + rchit (uHits)
            // 3-6, 8, 9: voxel data, read by compute + rchit
            // 7 prepass: compute + rchit + rmiss
            // 10 uTintType / 11 uChunkTint: voxel data, read by compute + rchit
            // 12-15 light uniform / light info / sky / block light: vanilla
            // lighting readback, read by compute + rchit
            int rtHit = VK_SHADER_STAGE_COMPUTE_BIT | VK_SHADER_STAGE_CLOSEST_HIT_BIT_KHR;
            bindings.get(0).binding(0)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .descriptorCount(1)
                .stageFlags(rtHit | VK_SHADER_STAGE_MISS_BIT_KHR);
            bindings.get(1).binding(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR)
                .descriptorCount(1)
                .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT | VK_SHADER_STAGE_RAYGEN_BIT_KHR);
            bindings.get(2).binding(2)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(1)
                .stageFlags(rtHit | VK_SHADER_STAGE_RAYGEN_BIT_KHR);
            bindings.get(3).binding(3)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(1)
                .stageFlags(rtHit);
            bindings.get(4).binding(4)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(1)
                .stageFlags(rtHit);
            bindings.get(5).binding(5)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(1)
                .stageFlags(rtHit);
            bindings.get(6).binding(6)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(1)
                .stageFlags(rtHit);
            bindings.get(7).binding(7)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(1)
                .stageFlags(rtHit | VK_SHADER_STAGE_MISS_BIT_KHR);
            bindings.get(8).binding(8)
                .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .descriptorCount(1)
                .stageFlags(rtHit);
            bindings.get(9).binding(9)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(1)
                .stageFlags(rtHit);
            bindings.get(10).binding(10)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(1)
                .stageFlags(rtHit);
            bindings.get(11).binding(11)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(1)
                .stageFlags(rtHit);
            bindings.get(12).binding(12)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(1)
                .stageFlags(rtHit);
            bindings.get(13).binding(13)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(1)
                .stageFlags(rtHit);
            bindings.get(14).binding(14)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(1)
                .stageFlags(rtHit);
            bindings.get(15).binding(15)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(1)
                .stageFlags(rtHit);
            // 16 raw block spill (palette: sections with >16 distinct states).
            bindings.get(16).binding(16)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(1)
                .stageFlags(rtHit);
            VkDescriptorSetLayoutCreateInfo dslci = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
                .pBindings(bindings);
            LongBuffer pLayout = stack.mallocLong(1);
            int err = vkCreateDescriptorSetLayout(core.getDevice(), dslci, null, pLayout);
            if (err != VK_SUCCESS) { fail("vkCreateDescriptorSetLayout(RT)", err); return; }
            descSetLayout = pLayout.get(0);

            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(16, stack);
            poolSizes.get(0).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1);
            poolSizes.get(1).type(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1);
            poolSizes.get(2).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
            poolSizes.get(3).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
            poolSizes.get(4).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
            poolSizes.get(5).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
            poolSizes.get(6).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
            poolSizes.get(7).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
            poolSizes.get(8).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1);
            poolSizes.get(9).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
            poolSizes.get(10).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
            poolSizes.get(11).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
            poolSizes.get(12).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
            poolSizes.get(13).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
            poolSizes.get(14).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
            poolSizes.get(15).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
            VkDescriptorPoolCreateInfo dpci = VkDescriptorPoolCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
                .maxSets(1)
                .pPoolSizes(poolSizes);
            LongBuffer pPool = stack.mallocLong(1);
            err = vkCreateDescriptorPool(core.getDevice(), dpci, null, pPool);
            if (err != VK_SUCCESS) { fail("vkCreateDescriptorPool(RT)", err); return; }
            descPool = pPool.get(0);

            VkDescriptorSetAllocateInfo dsai = VkDescriptorSetAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                .descriptorPool(descPool)
                .pSetLayouts(pLayout);
            err = vkAllocateDescriptorSets(core.getDevice(), dsai, pPool);
            if (err != VK_SUCCESS) { fail("vkAllocateDescriptorSets(RT)", err); return; }
            descSet = pPool.get(0);

            // Binding 0: the interop image (written by the trace), using the
            // bridge's own view. Binding 1 (TLAS) is written after the first
            // TLAS build, before first use. Bindings 3-5 (block data, section
            // meta, color LUT) are re-pointed whenever the grow-only buffers
            // are (re)allocated, via updateDataDescriptors().
            VkDescriptorImageInfo.Buffer dii = VkDescriptorImageInfo.calloc(1, stack)
                .sampler(0)
                .imageView(bridge.getImageView())
                .imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            VkDescriptorBufferInfo.Buffer dbi = VkDescriptorBufferInfo.calloc(1, stack)
                .buffer(statsBuffer)
                .offset(0)
                .range(VK10.VK_WHOLE_SIZE);
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(3, stack)
                .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                .dstSet(descSet)
                .dstBinding(0)
                .dstArrayElement(0)
                .descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .pImageInfo(dii);
            writes.get(1)
                .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                .dstSet(descSet)
                .dstBinding(2)
                .dstArrayElement(0)
                .descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .pBufferInfo(dbi);
            if (prepassBuffer != VK_NULL_HANDLE) {
                VkDescriptorBufferInfo.Buffer pre = VkDescriptorBufferInfo.calloc(1, stack)
                    .buffer(prepassBuffer)
                    .offset(0)
                    .range(VK10.VK_WHOLE_SIZE);
                writes.get(2)
                    .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(descSet)
                    .dstBinding(7)
                    .dstArrayElement(0)
                    .descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .pBufferInfo(pre);
            }
            vkUpdateDescriptorSets(core.getDevice(), writes, null);

            VkPushConstantRange.Buffer pcr = VkPushConstantRange.calloc(1, stack)
                .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT | VK_SHADER_STAGE_RAYGEN_BIT_KHR
                    | VK_SHADER_STAGE_MISS_BIT_KHR | VK_SHADER_STAGE_CLOSEST_HIT_BIT_KHR)
                .offset(0)
                .size(108);
            VkPipelineLayoutCreateInfo plci = VkPipelineLayoutCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                .pSetLayouts(pLayout)
                .pPushConstantRanges(pcr);
            LongBuffer pPl = stack.mallocLong(1);
            err = vkCreatePipelineLayout(core.getDevice(), plci, null, pPl);
            if (err != VK_SUCCESS) { fail("vkCreatePipelineLayout(RT)", err); return; }
            pipelineLayout = pPl.get(0);

            long module = compileRayQueryModule(stack);
            if (module == VK_NULL_HANDLE) {
                fail("compile RT shader", -1); // disable the scene: vkCmdBindPipeline with a null pipeline crashes the driver
                return;
            }
            shaderModule = module;

            VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                .stage(VK_SHADER_STAGE_COMPUTE_BIT)
                .module(module)
                .pName(stack.UTF8("main"));
            VkComputePipelineCreateInfo.Buffer cpci = VkComputePipelineCreateInfo.calloc(1, stack)
                .sType(VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO)
                .stage(stage)
                .layout(pipelineLayout);
            LongBuffer pPipe = stack.mallocLong(1);
            err = vkCreateComputePipelines(core.getDevice(), VK_NULL_HANDLE, cpci, null, pPipe);
            if (err != VK_SUCCESS) { fail("vkCreateComputePipelines(RT)", err); return; }
            pipeline = pPipe.get(0);

            // Second path: hardware nearest-hit via VK_KHR_ray_tracing_pipeline.
            // Best-effort: on any failure rtTraceOk stays false and render()
            // keeps using the (now correct) ray-query compute dispatch.
            initTracePipeline(stack);
        }
    }

    /** Re-point descriptors at the current grow-only buffers (bindings 3,4,5,6
     *  = block/meta/LUT/box-pool; 10/11 = tint/chunk-tint; 12-15 = light
     *  uniform/info/sky/block). Safe to call at any time: everything is
     *  synchronous. Bindings are skipped while their buffer is not yet
     *  created. */
    private void updateDataDescriptors() {
        if (descSet == VK_NULL_HANDLE || blockBuffer == VK_NULL_HANDLE) return;
        try (MemoryStack stack = stackPush()) {
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(11, stack);
            long[] bufs = { blockBuffer, blockRawBuffer, metaBuffer, lutBuffer, boxPoolBuffer, tintBuffer,
                chunkTintBuffer, lightUniformBuffer, lightInfoBuffer, skyLightBuffer, blockLightBuffer };
            int[] binds = { 3, 16, 4, 5, 6, 10, 11, 12, 13, 14, 15 };
            int n = 0;
            for (int i = 0; i < bufs.length; i++) {
                long buf = bufs[i];
                if (buf == VK_NULL_HANDLE) continue;
                VkDescriptorBufferInfo.Buffer info = VkDescriptorBufferInfo.calloc(1, stack);
                info.get(0).buffer(buf).offset(0).range(VK10.VK_WHOLE_SIZE);
                writes.get(n++)
                    .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(descSet)
                    .dstBinding(binds[i])
                    .dstArrayElement(0)
                    .descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .pBufferInfo(info);
            }
            if (n > 0) {
                // StructBuffer.get(int) does NOT move position, so the count the
                // driver reads is limit-position == capacity. Trim limit to the
                // number actually filled, or zeroed trailing writes crash the
                // driver (AV while it derefs dstSet=0).
                writes.limit(n);
                vkUpdateDescriptorSets(core.getDevice(), writes, null);
            }
        }
    }

    // ------------------------------------------------------------------
    // A2 vanilla lighting sync (bindings 12-15)
    // ------------------------------------------------------------------

    /**
     * Per-frame light update. Must run BEFORE updateDataDescriptors so the
     * descriptor writes always reference the current light buffers. Cheap
     * each frame: one 112 B uniform write; the word window + changed payload
     * bytes only on (camera/size/slot) triggers, rate-limited like the DDA's
     * INFO_REBUILD_INTERVAL_NANOS.
     */
    private void syncLightData() {
        if (!camSet) return;
        int playerCx = ((int) Math.floor(camX)) >> 4;
        int playerCz = ((int) Math.floor(camZ)) >> 4;
        int rd = VoxelRConfig.get().renderDistance;
        int sizeX = rd * 2 + 16;
        int sizeZ = rd * 2 + 16;
        if (sizeX < 64) sizeX = 64;
        if (sizeZ < 64) sizeZ = 64;
        int sizeY = 24;
        int originCx = playerCx - sizeX / 2;
        int originCz = playerCz - sizeZ / 2;
        int originCy = -4;

        ensureLightUniformBuffer();
        writeLightUniforms(originCx, originCz, originCy, sizeX, sizeZ, sizeY);

        boolean camMoved = playerCx != lightWordsPlayerCx || playerCz != lightWordsPlayerCz;
        boolean sizeChanged = sizeX != lightSizeX || sizeZ != lightSizeZ || sizeY != lightSizeY;
        long now = System.nanoTime();
        if (camMoved || sizeChanged || lightWordsDirty) {
            if (camMoved || sizeChanged || now - lastLightWordsNanos >= LIGHT_REBUILD_INTERVAL_NANOS) {
                rebuildLightInfo(originCx, originCz, originCy, sizeX, sizeZ, sizeY, sizeChanged);
                lastLightWordsNanos = now;
                lightWordsPlayerCx = playerCx;
                lightWordsPlayerCz = playerCz;
                lightWordsDirty = false;
                logLightDiagOnce(originCx, originCz, originCy, sizeX, sizeZ, sizeY, playerCx, playerCz);
            }
        }
    }

    /** One-shot debug print for the RT light path so it can be diagnosed from
     *  latest.log instead of by eye: prints at the first rebuild (frame 1),
     *  again on the first later rebuild that has store data, and then on the
     *  first few distinct sky-parameter states so day vs night are both
     *  captured. REMOVE for release. */
    private boolean lightDiagLogged = false;
    private boolean lightDiagLoggedWithStore = false;
    private final java.util.LinkedHashSet<String> lightDiagStates = new java.util.LinkedHashSet<>();

    private void logLightDiagOnce(int originCx, int originCz, int originCy,
                                  int sizeX, int sizeZ, int sizeY, int playerCx, int playerCz) {
        int storeCnt = lightDataStore == null ? -1 : lightDataStore.getSections().size();
        String stateKey = String.format("%.2f/%.2f/%.2f/%.2f",
            lightSkyFactor, lightSkyR, lightSkyG, lightSkyB);
        boolean newState = lightDiagStates.add(stateKey);
        if (lightDiagLogged && (storeCnt == 0 || lightDiagLoggedWithStore) && !newState) return;
        if (storeCnt > 0) lightDiagLoggedWithStore = true;
        lightDiagLogged = true;
        if (lightDiagStates.size() > 8) return;
        int total = sizeX * sizeZ * sizeY;
        int nonzero = 0;
        int wPlayer = 0;
        if (lightInfoMappedAddr != 0) {
            int size = total;
            long m = lightInfoMappedAddr;
            for (int i = 0; i < total; i++) {
                int w = MemoryUtil.memGetInt(m + (long) i * 4);
                if (w != 0) nonzero++;
            }
            int dx = playerCx - originCx;
            int dz = playerCz - originCz;
            int dy = (((int) Math.floor(camY)) >> 4) - originCy; // section under the player
            if (dx >= 0 && dx < sizeX && dz >= 0 && dz < sizeZ && dy >= 0 && dy < sizeY) {
                wPlayer = MemoryUtil.memGetInt(m + (long) ((dx * sizeZ + dz) * sizeY + dy) * 4);
            }
        }
        VoxelRMod.LOGGER.warn("[VoxelR][vk] LIGHT-DIAG{} store={} win=({},{},{})/({},{},{}) nonzero={}/{} playerWord=0x{} buf={} capSlots={} " +
                "uL0=({},{},{},{}) uL1=({},{},{},{}) uL4=({},{},{}) uL5=({},{},{}) uL6=({})",
            lightDiagLoggedWithStore ? "(FILLED)" : "", storeCnt, originCx, originCz, originCy, sizeX, sizeZ, sizeY,
            nonzero, total, Integer.toHexString(wPlayer),
            lightInfoMappedAddr != 0, lightCapacitySlots,
            lightBlockFactor, lightSkyFactor, lightDimAmbient, lightBrightness,
            lightSkyR, lightSkyG, lightSkyB, lightHideFog,
            lightOriginCx, lightOriginCz, lightOriginCy,
            lightSizeX, lightSizeZ, lightSizeY, lightAmbient);
    }

    private void ensureLightUniformBuffer() {
        if (lightUniformMappedAddr != 0) return;
        long[] bm = createMappedBuffer(LIGHT_UNIFORM_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        if (bm == null) { fail("create light uniform buffer", -1); return; }
        lightUniformBuffer = bm[0];
        lightUniformMemory = bm[1];
        lightUniformMappedAddr = bm[2];
    }

    /** Mirrors the DDA's u_* uniforms into the vec4[7] block (bindings 12):
     *  [0]=(blockFactor,skyFactor,dimAmbient,brightness)
     *  [1]=(skyR,skyG,skyB,hideFog)  [2]=(ambientColor, smoothLighting)
     *  [3]=(fogNear,fogFar)  [4]=(originCx,originCz,originCy)
     *  [5]=(sizeX,sizeZ,sizeY)  [6]=(ambientLight). */
    private void writeLightUniforms(int originCx, int originCz, int originCy, int sizeX, int sizeZ, int sizeY) {
        long m = lightUniformMappedAddr;
        if (m == 0) return;
        MemoryUtil.memPutFloat(m,       lightBlockFactor);
        MemoryUtil.memPutFloat(m + 4,   lightSkyFactor);
        MemoryUtil.memPutFloat(m + 8,   lightDimAmbient);
        MemoryUtil.memPutFloat(m + 12,  lightBrightness);
        MemoryUtil.memPutFloat(m + 16,  lightSkyR);
        MemoryUtil.memPutFloat(m + 20,  lightSkyG);
        MemoryUtil.memPutFloat(m + 24,  lightSkyB);
        MemoryUtil.memPutFloat(m + 28,  lightHideFog ? 1.0f : 0.0f);
        MemoryUtil.memPutFloat(m + 32,  1.0f);
        MemoryUtil.memPutFloat(m + 36,  1.0f);
        MemoryUtil.memPutFloat(m + 40,  1.0f);
        MemoryUtil.memPutFloat(m + 44,  lightSmoothLighting ? 1.0f : 0.0f);
        MemoryUtil.memPutFloat(m + 48,  lightFogNear);
        MemoryUtil.memPutFloat(m + 52,  lightFogFar);
        MemoryUtil.memPutFloat(m + 64,  originCx);
        MemoryUtil.memPutFloat(m + 68,  originCz);
        MemoryUtil.memPutFloat(m + 72,  originCy);
        MemoryUtil.memPutFloat(m + 80,  sizeX);
        MemoryUtil.memPutFloat(m + 84,  sizeZ);
        MemoryUtil.memPutFloat(m + 88,  sizeY);
        MemoryUtil.memPutFloat(m + 96,  lightAmbient);
    }

    private void ensureLightInfoBuffer(long bytes) {
        if (lightInfoBuffer != VK_NULL_HANDLE && lightInfoBytes >= bytes) return;
        long[] bm = createMappedBuffer(bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        if (bm == null) { fail("create light info buffer", -1); return; }
        if (lightInfoBuffer != VK_NULL_HANDLE && lightInfoMappedAddr != 0) {
            MemoryUtil.memCopy(lightInfoMappedAddr, bm[2], lightInfoBytes);
        }
        destroyBufferAndMemory(lightInfoBuffer, lightInfoMemory);
        lightInfoBuffer = bm[0];
        lightInfoMemory = bm[1];
        lightInfoMappedAddr = bm[2];
        lightInfoBytes = bytes;
    }

    /**
     * Rebuild the light-info words + mirror changed per-section payloads into
     * the RT buffers. Same word bit-packing and spatial window math as the
     * GL path's buildLightInfo; the slot field indexes the RT's own compact
     * light-slot space. Default word 0 (no data) = dark, matching the DDA.
     */
    private void rebuildLightInfo(int originCx, int originCz, int originCy,
                                  int sizeX, int sizeZ, int sizeY, boolean sizeChanged) {
        if (lightDataStore == null) return;
        if (sizeChanged || lightInfoMappedAddr == 0) {
            ensureLightInfoBuffer((long) sizeX * sizeZ * sizeY * 4);
            lightSizeX = sizeX; lightSizeZ = sizeZ; lightSizeY = sizeY;
            lightOriginCx = originCx; lightOriginCz = originCz; lightOriginCy = originCy;
            if (lightInfoMappedAddr == 0) return;
        }
        int total = sizeX * sizeZ * sizeY;
        ByteBuffer tmp = MemoryUtil.memAlloc(total * 4);
        MemoryUtil.memSet(tmp, 0);
        try {
            for (LightSectionData s : lightDataStore.getSections().values()) {
                int dx = s.cx - originCx;
                int dz = s.cz - originCz;
                int dy = s.cy - originCy;
                if (dx < 0 || dx >= sizeX || dz < 0 || dz >= sizeZ || dy < 0 || dy >= sizeY) continue;
                int idx = ((dx * sizeZ + dz) * sizeY + dy);
                int word = (s.getSkyUniform() & 0xF) | ((s.getBlockUniform() & 0xF) << 4);
                SectionGpu g = sections.get(pack(s.cx, s.cy, s.cz));
                if (g != null) {
                    int ls = lightSlotFor(s, g.key);
                    if (ls >= 0) {
                        word |= (ls & 0xFFFF) << 8;
                        word |= ((ls >>> 16) & 0x3F) << 24;
                        if (s.hasSkyData()) word |= 0x80000000;
                        if (s.hasBlockData()) word |= 0x40000000;
                        uploadLightDataIfChanged(s, g.key, ls);
                    }
                }
                tmp.putInt(idx * 4, word);
            }
        } finally {
            MemoryUtil.memCopy(MemoryUtil.memAddress(tmp), lightInfoMappedAddr, (long) total * 4);
            MemoryUtil.memFree(tmp);
        }
    }

    /** RT compact light slot for a data-carrying section; -1 when none. */
    private int lightSlotFor(LightSectionData s, long rtKey) {
        if (!s.hasSkyData() && !s.hasBlockData()) {
            Integer old = lightSlotByKey.remove(rtKey);
            if (old != null) lightFreeSlots.add(old);
            return -1;
        }
        Integer ls = lightSlotByKey.get(rtKey);
        if (ls != null) return ls;
        if (nextLightSlot >= lightCapacitySlots) ensureLightSlotGrow();
        if (nextLightSlot >= lightCapacitySlots) return -1; // grow failed / cap
        Integer recycled = lightFreeSlots.poll();
        int slot = (recycled != null) ? recycled : (int) nextLightSlot++;
        lightSlotByKey.put(rtKey, slot);
        return slot;
    }

    private void ensureLightSlotGrow() {
        long slots = Math.max(lightCapacitySlots * 2, LIGHT_START_SLOTS);
        long[] sl = createMappedBuffer(slots * LIGHT_BYTES_PER_SECTION, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        if (sl == null) { fail("grow sky light buffer", -1); return; }
        if (skyLightMappedAddr != 0) {
            MemoryUtil.memCopy(skyLightMappedAddr, sl[2], lightCapacitySlots * LIGHT_BYTES_PER_SECTION);
        }
        destroyBufferAndMemory(skyLightBuffer, skyLightMemory);
        skyLightBuffer = sl[0]; skyLightMemory = sl[1]; skyLightMappedAddr = sl[2];
        long[] bl = createMappedBuffer(slots * LIGHT_BYTES_PER_SECTION, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        if (bl == null) { fail("grow block light buffer", -1); return; }
        if (blockLightMappedAddr != 0) {
            MemoryUtil.memCopy(blockLightMappedAddr, bl[2], lightCapacitySlots * LIGHT_BYTES_PER_SECTION);
        }
        destroyBufferAndMemory(blockLightBuffer, blockLightMemory);
        blockLightBuffer = bl[0]; blockLightMemory = bl[1]; blockLightMappedAddr = bl[2];
        lightCapacitySlots = slots;
    }

    private void uploadLightDataIfChanged(LightSectionData s, long rtKey, int ls) {
        int rev = s.getDataRevision();
        Integer last = lightRevByKey.get(rtKey);
        if (last != null && last.intValue() == rev) return;
        if (skyLightMappedAddr != 0 && s.hasSkyData()) {
            ByteBuffer d = s.getSkyData();
            d.rewind();
            MemoryUtil.memCopy(MemoryUtil.memAddress(d), skyLightMappedAddr + (long) ls * LIGHT_BYTES_PER_SECTION,
                LIGHT_BYTES_PER_SECTION);
        }
        if (blockLightMappedAddr != 0 && s.hasBlockData()) {
            ByteBuffer d = s.getBlockData();
            d.rewind();
            MemoryUtil.memCopy(MemoryUtil.memAddress(d), blockLightMappedAddr + (long) ls * LIGHT_BYTES_PER_SECTION,
                LIGHT_BYTES_PER_SECTION);
        }
        lightRevByKey.put(rtKey, rev);
    }

    /** Compile the ray-query tracer to SPIR-V via shaderc; 0 on failure.
     *  Real-camera mode: rays are unprojected through the inverse of
     *  (projection * viewRotation), so each ray is born as a world-space
     *  direction from the f32 camera origin (push constant), and committed AABB
     *  hits fetch
     *  the actual block id from the per-section block buffer, shade it with
     *  the atlas-derived color LUT (no distance fog). */
    private long compileRayQueryModule(MemoryStack stack) {
        String src =
"#version 460\n" +
// BLOB-HUNT EXPERIMENT: switches all candidate handling below to the
// driver-trusted triangle path. Remove together with BLOB_HUNT_TRIANGLES.
(BLOB_HUNT_TRIANGLES ? "#define BLOB_HUNT_TRIANGLES 1\n" : "") +
            "#extension GL_EXT_ray_query : require\n" +
            "layout(local_size_x = 8, local_size_y = 8) in;\n" +
            "layout(set = 0, binding = 0, rgba8) uniform writeonly image2D uOut;\n" +
             "layout(set = 0, binding = 1) uniform accelerationStructureEXT uTLAS;\n" +
             "layout(set = 0, binding = 2, std430) buffer Stats { uint uRays; uint uCands; uint uHits; uint uCenterDist; uint uDownDist; uint uCamX; uint uCamY; uint uCamZ; uint uPcTime; uint uPcX; uint uPcY; uint uPcZ; uint uDownCands; uint uDownT; uint uCenterBlock; uint uDownBlock; uint uCenterSlot; uint uDownSlot; uint uCenterHitY; uint uCenterCell; uint uDownHitY; uint uDownCell; uint uSpare; uint uSpare2; uint uCAirCount; uint uCVio; uint uCBminY; uint uCBmaxY; uint uCPrimW; uint uCSlotW; uint uCCellW; uint uCHitXW; uint uCHitZW; uint uSbFace; uint uSbHitX; uint uSbHitY; uint uSbHitZ; uint uSbOrigX; uint uSbOrigY; uint uSbOrigZ; uint uSbCell; uint uSbBlk; uint uSbCnt; uint uSbSlot; uint uRfT; uint uRfCell; uint uRfFace; uint uRfBlk; uint uRfSlot; uint uRfRtBlk; uint uRfOnFace; uint uRfBMinX; uint uRfBMinY; uint uRfBMinZ; uint uRfBMaxX; uint uRfBMaxY; uint uRfBMaxZ; uint uCenterPrim; uint uCenterFace; uint uRfInSlot; uint uRfPoolBase; uint uRfPoolCnt; uint uRfRaw0; uint uRfRaw1; uint uRfRaw2; uint uRfRaw3; uint uGridRays; uint uGridMismatch; uint uMisLatched; uint uSeam; uint uBlobF; uint uAgree; uint uDis; uint uRfFail; } stats;\n" +
             "layout(set = 0, binding = 3, std430) readonly buffer BlockData { uint uBlockData[]; };\n" +
             "layout(set = 0, binding = 4, std430) readonly buffer SectionMeta { vec4 uSectionMeta[]; };\n" +
             "layout(set = 0, binding = 5, std430) readonly buffer ColorLut { uint uColorLut[]; };\n" +
             "layout(set = 0, binding = 6, std430) readonly buffer BoxPool { vec4 uBoxPool[]; };\n" +
             "layout(set = 0, binding = 7, std430) writeonly buffer Prepass { float uPrepass[]; };\n" +
             "layout(set = 0, binding = 8) uniform sampler2D uAtlas;\n" +
             "layout(set = 0, binding = 9, std430) readonly buffer BlockUV { vec4 uBlockUV[]; };\n" +
             "layout(set = 0, binding = 10, std430) readonly buffer TintType { uint uTintType[]; };\n" +
             "layout(set = 0, binding = 11, std430) readonly buffer ChunkTint { uint uChunkTint[]; };\n" +
             "layout(set = 0, binding = 12, std430) readonly buffer LightUniform { vec4 uL[7]; } lu;\n" +
             "layout(set = 0, binding = 13, std430) readonly buffer LightInfo { uint uLightInfo[]; };\n" +
             "layout(set = 0, binding = 14, std430) readonly buffer SkyLight { uint uSkyLight[]; };\n" +
 "layout(set = 0, binding = 15, std430) readonly buffer BlockLight { uint uBlockLight[]; };\n" +
             "layout(set = 0, binding = 16, std430) readonly buffer RawBlock { uint uBlockDataRaw[]; };\n" +
             "layout(push_constant) uniform PC { float uTime; float uCamX; float uCamY; float uCamZ; mat4 uInvVp; float uMaxDist; float uResX; float uResY; float uTestNoStats; float uTestNoSample; float uUseTexture; } pc;\n" +
             "\n" +
             RT_GLSL_LIGHT_FUNCS +
             "\n" +
             "vec3 skyColor(vec3 dir) {\n" +
             "  return mix(vec3(0.35, 0.55, 0.9), vec3(0.9, 0.85, 0.7), pow(clamp(dir.y, 0.0, 1.0), 0.4));\n" +
             "}\n" +
             "\n" +
 "// PALETTE decode: 16-bit block state id at (slot, cell). meta vec4[1].z\n" +
             "// (offset 24) = palette count as float (0 = raw, 1..16 = packed).\n" +
              "int cellBlock(uint slot, int cell) {\n" +
              "  vec4 meta = uSectionMeta[slot * 2u + 1u];\n" +
              "  int pcnt = int(meta.z);\n" +
              "  if (pcnt >= 1 && pcnt <= 16) {\n" +
              "    uint base = slot * 520u;\n" +
              "    uint idxByte = 32u + (uint(cell) >> 1u);\n" +
              "    uint nib = uint(cell) & 1u;\n" +
              "    uint w = uBlockData[base + (idxByte >> 2u)];\n" +
              "    uint idx = (w >> (((idxByte & 3u) * 8u) + nib * 4u)) & 0xFu;\n" +
              "    uint pw = uBlockData[base + (idx >> 1u)];\n" +
              "    return int((pw >> ((idx & 1u) * 16u)) & 0xFFFFu);\n" +
              "  } else {\n" +
              "    uint ri = uint(meta.w);\n" +
              "    uint w = uBlockDataRaw[ri * 2048u + (uint(cell) >> 1u)];\n" +
              "    return int((uint(cell & 1) == 0u) ? (w & 0xFFFFu) : (w >> 16));\n" +
              "  }\n" +
              "}\n" +
             "\n" +
             "void sampleBlock(uint slot, vec3 hitPos, vec3 dir, int face, vec3 bmin, vec3 bmax, out int block, out int cell, out int rawBlock, out int rawCell) {\n" +
               "  vec3 origin = uSectionMeta[slot * 2u].xyz;\n" +
             "  // THE MATHEMATICAL READ: boxes are built exactly over solid cells\n" +
               "  // (mode 2 greedy = maximal fully-solid, mode 1 = Y-runs), so a ray hit\n" +
               "  // on the box's face belongs to the box itself. The surface cell is\n" +
               "  // derived from the BOX, not from floor(hitPos):\n" +
               "  //  - FACE axis: the box's boundary cell (cIl[axis] on the min side,\n" +
               "  //    cIh[axis]-1 on the max side). Exact: cell-aligned bounds, zero\n" +
               "  //    floating-point floor, cannot be pushed to air. This replaces the\n" +
               "  //    inset + retry heuristics that produced the stretched-texture blobs\n" +
               "  //    (blob == wrong-cell read, and the stretch was its symptom).\n" +
               "  //  - TANGENTIAL axes: clamp(floor(hitPos-origin), box cell span). The\n" +
               "  //    clamped column is provably the true column (for a corner ray the\n" +
               "  //    last in-box column IS the surface column).\n" +
               "  // The committed (block, cell) then agrees with a ground-truth march by\n" +
               "  // construction, so no seam/retry/DDA is needed for correctness.\n" +
               "  vec3 cellP = hitPos - origin;\n" +
               "  int lx = clamp(int(floor(cellP.x)), 0, 15);\n" +
               "  int ly = clamp(int(floor(cellP.y)), 0, 15);\n" +
               "  int lz = clamp(int(floor(cellP.z)), 0, 15);\n" +
"  // RAW read: block at the RT's own cell BEFORE the box-derived fix. If\n" +
                "  // it differs from the final block the box-clamp corrected a corner/\n" +
                "  // boundary flip (the uSeam counter keeps measuring this; repair DISABLED).\n" +
                "  // Stats-ON only: in perf mode (rtNoStats) the raw read feeds only the\n" +
                "  // seam counter, which is gated off, so skip it to halve block traffic.\n" +
                 "  if (pc.uTestNoStats < 0.5) {\n" +
                 "    rawCell = lx | (lz << 4) | (ly << 8);\n" +
                 "    rawBlock = cellBlock(slot, rawCell);\n" +
                 "  } else {\n" +
                "    rawCell = 0; rawBlock = 0;\n" +
                "  }\n" +
               "  if (bmax.x > bmin.x) {\n" +
               "    vec3 lo = bmin - origin;\n" +
               "    vec3 hi = bmax - origin;\n" +
               "    ivec3 cIl = ivec3(int(floor(lo.x)), int(floor(lo.y)), int(floor(lo.z)));\n" +
               "    ivec3 cIh = ivec3(int(ceil(hi.x)), int(ceil(hi.y)), int(ceil(hi.z)));\n" +
               "    int axis = face >> 1; // 0=x 1=y 2=z (face pairs 0/1, 2/3, 4/5)\n" +
               "    int side = face & 1;  // 0=min face 1=max face\n" +
               "    if (axis == 0) {\n" +
               "      lx = (side == 0) ? cIl.x : (cIh.x - 1);\n" +
               "      ly = clamp(ly, cIl.y, cIh.y - 1);\n" +
               "      lz = clamp(lz, cIl.z, cIh.z - 1);\n" +
               "    } else if (axis == 1) {\n" +
               "      ly = (side == 0) ? cIl.y : (cIh.y - 1);\n" +
               "      lx = clamp(lx, cIl.x, cIh.x - 1);\n" +
               "      lz = clamp(lz, cIl.z, cIh.z - 1);\n" +
               "    } else {\n" +
               "      lz = (side == 0) ? cIl.z : (cIh.z - 1);\n" +
               "      lx = clamp(lx, cIl.x, cIh.x - 1);\n" +
               "      ly = clamp(ly, cIl.y, cIh.y - 1);\n" +
               "    }\n" +
               "  }\n" +
                "  cell = lx | (lz << 4) | (ly << 8);\n" +
                 "  block = cellBlock(slot, cell);\n" +
                "}\n" +
                "\n" +
               "vec3 blockColor(int b) {\n" +
              "  uint c = uColorLut[b & 0xFFFF];\n" +
              "  return vec3(float(c & 0xFFu), float((c >> 8) & 0xFFu), float((c >> 16) & 0xFFu)) / 255.0;\n" +
              "}\n" +
             "\n" +
             "// Sample the block atlas for (block, face, hitPos). The UV rect\n" +
             "// (u0,u1,v0,v1) lives in the same normalized atlas space as the\n" +
             "// uploaded pixels. fract(hitPos) repeats the sprite per 1x1x1\n" +
             "// cell, exactly like the DDA fragment shader (merged AABBs must\n" +
             "// not stretch the texture). An all-zero rect (block state\n" +
             "// without a sprite) falls back to the flat color LUT.\n" +
             "vec3 texturedColor(int b, int face, vec3 hitPos) {\n" +
             "  vec4 uvr = uBlockUV[uint(b & 0xFFFF) * 6u + uint(face)];\n" +
             "  if (uvr.x == 0.0 && uvr.y == 0.0 && uvr.z == 0.0 && uvr.w == 0.0) {\n" +
             "    return blockColor(b);\n" +
             "  }\n" +
             "  vec3 fp = fract(hitPos);\n" +
             "  vec2 lu;\n" +
             "  uint f = uint(face);\n" +
             "  if (f == 0u || f == 1u) lu = vec2(fp.z, fp.y);\n" +
             "  else if (f == 2u || f == 3u) lu = vec2(fp.x, fp.z);\n" +
             "  else lu = vec2(fp.x, fp.y);\n" +
             "  vec2 texel = 1.0 / vec2(textureSize(uAtlas, 0));\n" +
             "  vec2 atlasUv = vec2(\n" +
             "    mix(uvr.x, uvr.y, lu.x),\n" +
             "    (f == 0u || f == 1u || f == 4u || f == 5u)\n" +
             "      ? mix(uvr.w, uvr.z, lu.y)\n" +
             "      : mix(uvr.z, uvr.w, lu.y)\n" +
             "  );\n" +
             "  atlasUv = clamp(atlasUv, texel * 0.5, vec2(1.0) - texel * 0.5);\n" +
             "  return texture(uAtlas, atlasUv).rgb;\n" +
             "}\n" +
             "\n" +
"vec3 shadeBlock(int b, int face, vec3 hitPos, vec3 dir, float t, vec3 sky, uint slot) {\n" +
              "  vec3 base = (pc.uUseTexture >= 0.5)\n" +
              "      ? texturedColor(b, face, hitPos)\n" +
              "      : blockColor(b);\n" +
              "  // Vanilla light readback: cell = surface voxel (half-cell inset along\n" +
              "  // the ENTRY normal so exact-boundary floats floor inward), FACE_SHADE\n" +
              "  // matches the DDA, light read with the DDA's already-flipped face.\n" +
              "  ivec3 cell = ivec3(floor(hitPos\n" +
              "    + ((face == 0) ? vec3( 0.5, 0.0, 0.0)\n" +
              "      : (face == 1) ? vec3(-0.5, 0.0, 0.0)\n" +
              "      : (face == 2) ? vec3(0.0,  0.5, 0.0)\n" +
              "      : (face == 3) ? vec3(0.0, -0.5, 0.0)\n" +
              "      : (face == 4) ? vec3(0.0, 0.0,  0.5)\n" +
              "                    : vec3(0.0, 0.0, -0.5))));\n" +
              "  vec3 vLight = (lu.uL[2].w >= 0.5)\n" +
              "      ? readFaceLightSmooth(cell, uint(face), hitPos)\n" +
              "      : readFaceLight(cell, uint(face));\n" +
              "  vec3 col = sanitize(base * FACE_SHADE6[face] * vLight);\n" +
              "  // Biome tint (matches the DDA): 1=grass (sides blend up from dirt\n" +
              "  // to the grass strip), 2=foliage full, 3=water pale full, 4=dry foliage. Only the\n" +
              "  // winning hit runs this, so the extra reads cost nothing in the\n" +
              "  // candidate loop and cannot touch blob-safety.\n" +
              "  uint tt = uTintType[b & 0xFFFF] & 0xFFu;\n" +
              "  if (tt != 0u) {\n" +
              "    uint pk;\n" +
              "    if ((uTintType[b & 0xFFFF] & 0x200u) != 0u) pk = (uTintType[b & 0xFFFF] >> 16u) & 0xFFFFu; else if (tt == 1u)      pk = uChunkTint[slot * 4u + 1u];\n" +
              "    else if (tt == 2u) pk = uChunkTint[slot * 4u];\n" +
              "    else if (tt == 3u) pk = uChunkTint[slot * 4u + 2u];\n" +
              "    else               pk = uChunkTint[slot * 4u + 3u];\n" +
              "    vec3 tintCol = vec3(float((pk >> 11) & 0x1Fu) / 31.0,\n" +
              "                        float((pk >> 5)  & 0x3Fu) / 63.0,\n" +
              "                        float( pk        & 0x1Fu) / 31.0);\n" +
              "    if (tt == 1u && (face == 0 || face == 1 || face == 4 || face == 5)) {\n" +
              "      float tf = smoothstep(0.7, 0.95, fract(hitPos).y);\n" +
              "      col *= mix(vec3(1.0), max(tintCol, vec3(0.0)), tf);\n" +
              "    } else {\n" +
              "      col *= max(tintCol, vec3(0.0));\n" +
              "    }\n" +
              "  }\n" +
              "  // Distance fog (vanilla flat mix, same curve as the DDA).\n" +
              "  float dist = length(hitPos - vec3(pc.uCamX, pc.uCamY, pc.uCamZ));\n" +
              "  if (lu.uL[1].w < 0.5) {\n" +
              "    float fog = clamp((dist - lu.uL[3].x) / max(lu.uL[3].y - lu.uL[3].x, 1.0), 0.0, 1.0);\n" +
              "    col = mix(col, fogColorFor(normalize(hitPos - vec3(pc.uCamX, pc.uCamY, pc.uCamZ))), fog * fog);\n" +
              "  }\n" +
              "  return col;\n" +
              "}\n" +
              "\n" +
              "// Vulkan gives no valid T for AABB candidates (by spec the app must\n" +
             "// verify them itself). Fetch the box bounds from the pool via the\n" +
             "// primitive index and slab-test the ray ourselves. The slab that\n" +
             "// produced tNear decides the hit face (0=WEST 1=EAST 2=DOWN 3=UP\n" +
             "// 4=NORTH 5=SOUTH; entry plane normal is -dir for the entry axis,\n" +
             "// matching the AtlasUVBuffer face order).\n" +
             "bool boxHit(vec3 o, vec3 d, vec3 bmin, vec3 bmax, out float tHit, out int face) {\n" +
             "  vec3 t0 = (bmin - o) / d;\n" +
             "  vec3 t1 = (bmax - o) / d;\n" +
             "  vec3 tmn = min(t0, t1);\n" +
             "  vec3 tmx = max(t0, t1);\n" +
             "  if (any(isnan(tmn)) || any(isnan(tmx))) return false;\n" +
"  float tNear = max(max(tmn.x, tmn.y), tmn.z);\n" +
"  float tFar = min(min(tmx.x, tmx.y), tmx.z);\n" +
"  tHit = tNear;\n" +
"  // Face from the max slab: tNear IS the winning tmn component exactly\n" +
"  // (floats compare exact), so equality picks the true entry axis; corner\n" +
"  // rays tie and any adjacent face is a valid texture.\n" +
"  face = (tNear == tmn.y) ? ((d.y > 0.0) ? 2 : 3)\n" +
"       : ((tNear == tmn.z) ? ((d.z > 0.0) ? 4 : 5)\n" +
"                          : ((d.x > 0.0) ? 0 : 1));\n" +
"  return tFar >= tNear && tFar >= 0.0;\n" +
             "}\n" +
             "\n" +
                "// Resolve an AABB candidate: map slot+primitive to a box.\n" +
                "// Pure slab test: boxHit() against original bounds. The driver's BVH\n" +
                "// may expand AABBs, so driverT is unreliable—only our slab test T is\n" +
                "// trusted. After generating via rayQueryGenerateIntersectionEXT the driver\n" +
                "// narrows further candidates to our committed T automatically.\n" +
"bool considerCandidate(uint slot, uint prim, vec3 origin, vec3 dir,\n" +
                 "    float driverT, inout float bestT, inout uint bestSlot, out float tOut,\n" +
                 "    out uint bestPrim, out int bestFace, out vec3 accMin, out vec3 accMax) {\n" +
                "  vec4 bc = uSectionMeta[slot * 2u + 1u];\n" +
                "  uint boxBase = uint(bc.x);\n" +
                "  uint boxCount = uint(bc.y);\n" +
                "  tOut = -2.0;\n" +
                "  bestPrim = 0u;\n" +
                "  bestFace = 3;\n" +
                "  if (prim >= boxCount) return false;\n" +
                "  vec3 bmin = uBoxPool[(boxBase + prim) * 2u].xyz;\n" +
                "  vec3 bmax = uBoxPool[(boxBase + prim) * 2u + 1u].xyz;\n" +
                "  float tHit;\n" +
                "  int face;\n" +
                "  if (!boxHit(origin, dir, bmin, bmax, tHit, face)) return false;\n" +
                "  if (tHit < 0.001 || tHit >= bestT) return false;\n" +
                 "  tOut = tHit;\n" +
                 "  bestT = tHit;\n" +
                 "  bestSlot = slot;\n" +
                 "  bestPrim = prim;\n" +
                 "  bestFace = face;\n" +
"  // Winning box row -> out params so the SAME ray logs it under its\n" +
                  "  // latch (writing uRfBMin* here poisoned box= with later rays' accepts;\n" +
                  "  // the latch-owned fresh row is read in the dump block instead).\n" +
                  "  accMin = bmin;\n" +
                  "  accMax = bmax;\n" +
                  "  return true;\n" +
                 "}\n" +
             "\n" +
             "// REFERENCE: the proven voxel.comp DDA march ported into this shader as\n" +
             "// ground truth for the center probe. It walks cells with the exact\n" +
             "// tDelta/tMax/min-exit-t/+1e-4 convention and reports (t, cell, face)\n" +
             "// of the first solid block it finds inside the given section, so we can\n" +
             "// diff it against the RT's (bestT, cell, face) and name the wrong field.\n" +
             "bool ddaRef(vec3 ro, vec3 rd, uint slot, out float tr, out int cellr, out int facer, out int blkr) {\n" +
             "  vec3 origin = uSectionMeta[slot * 2u].xyz;\n" +
             "  vec3 pos = ro;\n" +
             "  ivec3 cell = ivec3(floor(pos));\n" +
             "  ivec3 step = ivec3(sign(rd));\n" +
             "  vec3 tDelta = abs(1.0 / max(rd, vec3(-1e10)));\n" +
             "  vec3 tMax;\n" +
             "  tMax.x = (step.x > 0 ? (float(cell.x) + 1.0 - pos.x) : (pos.x - float(cell.x))) * tDelta.x;\n" +
             "  tMax.y = (step.y > 0 ? (float(cell.y) + 1.0 - pos.y) : (pos.y - float(cell.y))) * tDelta.y;\n" +
             "  tMax.z = (step.z > 0 ? (float(cell.z) + 1.0 - pos.z) : (pos.z - float(cell.z))) * tDelta.z;\n" +
             "  float t = 0.0;\n" +
             "  int lastFace = 3;\n" +
             "  int lo = int(origin.x), bo = int(origin.y), zo = int(origin.z);\n" +
             "  for (int it = 0; it < 4096; it++) {\n" +
             "    bool insec = (cell.x >= lo && cell.x <= lo + 15 && cell.y >= bo && cell.y <= bo + 15 &&\n" +
             "                  cell.z >= zo && cell.z <= zo + 15);\n" +
             "    if (insec) {\n" +
             "      int lx = cell.x - lo, ly = cell.y - bo, lz = cell.z - zo;\n" +
             "      int idx = lx | (lz << 4) | (ly << 8);\n" +
             "      int b = cellBlock(slot, idx);\n" +
             "      if (b != 0) { tr = t; cellr = idx; facer = lastFace; blkr = b; return true; }\n" +
             "    }\n" +
             "    float tExitX = tMax.x, tExitY = tMax.y, tExitZ = tMax.z;\n" +
             "    float tExit = min(min(tExitX, tExitY), tExitZ);\n" +
             "    t = tExit + 1e-4;\n" +
             "    pos = ro + rd * t;\n" +
             "    cell = ivec3(floor(pos));\n" +
             "    tMax.x = (step.x > 0 ? (float(cell.x) + 1.0 - pos.x) : (pos.x - float(cell.x))) * tDelta.x + t;\n" +
             "    tMax.y = (step.y > 0 ? (float(cell.y) + 1.0 - pos.y) : (pos.y - float(cell.y))) * tDelta.y + t;\n" +
             "    tMax.z = (step.z > 0 ? (float(cell.z) + 1.0 - pos.z) : (pos.z - float(cell.z))) * tDelta.z + t;\n" +
             "    if (tExitX <= tExitY && tExitX <= tExitZ) lastFace = step.x > 0 ? 1 : 0;\n" +
             "    else if (tExitY <= tExitZ)               lastFace = step.y > 0 ? 3 : 2;\n" +
             "    else                                     lastFace = step.z > 0 ? 5 : 4;\n" +
             "  }\n" +
             "  tr = -1.0; cellr = -1; facer = -1; blkr = 0; return false;\n" +
             "}\n" +
             "\n" +
             "void main() {\n" +
             "  ivec2 p = ivec2(gl_GlobalInvocationID.xy);\n" +
             "  // Window-sized trace: the interop image IS the frame at the window\n" +
             "  // resolution, so every ray unprojects through the same full-window\n" +
             "  // NDC as the DDA path (image row 0 = frustum bottom).\n" +
             "  int psx = int(pc.uResX);\n" +
             "  int psy = int(pc.uResY);\n" +
             "  vec2 ndc = (vec2(p) + 0.5) / vec2(float(psx), float(psy)) * 2.0 - 1.0;\n" +
             "  // Image row 0 (p.y=0) is displayed at the bottom of the quad\n" +
             "  // (overlay vert maps uv.y=0 to NDC -1), and the DDA convention is\n" +
             "  // pixel row 0 = frustum bottom. Keep ndc.y as-is so row 0 aims at\n" +
             "  // NDC -1 -> the world is not rendered upside down.\n" +
              "  vec4 h = pc.uInvVp * vec4(ndc, 1.0, 1.0);\n" +
              "  vec3 camPos = vec3(pc.uCamX, pc.uCamY, pc.uCamZ);\n" +
              "  // uInvVp is the inverse of (projection * viewRotation) with the camera\n" +
              "  // at the ORIGIN (built like the DDA's u_InverseDirProjection), so the\n" +
              "  // unprojected point is already the direction; subtracting camPos here\n" +
              "  // would mix ~1000-valued f32 numbers into a ~1-valued vector and add\n" +
              "  // up to ~1 block of hit error at 2000-4000 blocks distance (blur,\n" +
              "  // shake and holes in the far scene).\n" +
              "  vec3 dir = normalize(h.xyz / h.w);\n" +
             "\n" +
              "  vec3 sky = skyColor(dir);\n" +
              "  vec3 col = sky;\n" +
              "  // BLOB HUNT (deterministic): the single-ray stats dump is driven ONLY by\n" +
              "  // the first mismatch ray of each frame (the magenta/blob population), so\n" +
              "  // there is exactly one writer per frame -> no field-level races. The old\n" +
              "  // time-sweep probe is disabled (it raced with the mismatch dump).\n" +
              "  bool probe = false;\n" +
             "  if (probe) {\n" +
             "    stats.uCamX = floatBitsToUint(camPos.x);\n" +
             "    stats.uCamY = floatBitsToUint(camPos.y);\n" +
             "    stats.uCamZ = floatBitsToUint(camPos.z);\n" +
             "    stats.uPcTime = floatBitsToUint(pc.uTime);\n" +
             "    stats.uPcX = floatBitsToUint(dir.x);\n" +
             "    stats.uPcY = floatBitsToUint(dir.y);\n" +
             "    stats.uPcZ = floatBitsToUint(dir.z);\n" +
             "    stats.uCenterDist = 0xFFFFFFFFu;\n" +
             "    rayQueryEXT rqDown;\n" +
             "    rayQueryInitializeEXT(rqDown, uTLAS, 0, 0xFF, camPos, 0.001, vec3(0.0, -1.0, 0.0), 2000.0);\n" +
             "    uint downCands = 0;\n" +
             "    float bestDownT = 2000.0;\n" +
             "    uint bestDownSlot = 0;\n" +
             "    uint downTypeFirst = 0;\n" +
             "    uint downSlotFirst = 0;\n" +
             "    uint downPrimFirst = 0;\n" +
             "    uint downBaseFirst = 0;\n" +
             "    uint downCountFirst = 0;\n" +
             "    float downHitTFirst = -1.0;\n" +
              "    while (rayQueryProceedEXT(rqDown)) {\n" +
              "      downCands++;\n" +
               "#ifdef BLOB_HUNT_TRIANGLES\n" +
               "#else\n" +
               "      uint itd = rayQueryGetIntersectionTypeEXT(rqDown, false);\n" +
               "      if (itd == gl_RayQueryCandidateIntersectionAABBEXT || itd == 2u) {\n" +
               "        uint slot = uint(rayQueryGetIntersectionInstanceCustomIndexEXT(rqDown, false));\n" +
               "        uint prim = uint(rayQueryGetIntersectionGeometryIndexEXT(rqDown, false));\n" +
               "        if (downCands == 1) {\n" +
               "          downTypeFirst = itd;\n" +
               "          downSlotFirst = slot;\n" +
               "          downPrimFirst = prim;\n" +
               "          vec4 bc = uSectionMeta[slot * 2u + 1u];\n" +
               "          downBaseFirst = uint(bc.x);\n" +
               "          downCountFirst = uint(bc.y);\n" +
               "        }\n" +
"                float tOut = 0.0;\n" +
                "                uint probePrim = 0u;\n" +
                "                int probeFace = 3;\n" +
                "                vec3 daMin = vec3(0.0), daMax = vec3(0.0);\n" +
                "                considerCandidate(slot, prim, camPos, vec3(0.0, -1.0, 0.0), rayQueryGetIntersectionTEXT(rqDown, false), bestDownT, bestDownSlot, tOut, probePrim, probeFace, daMin, daMax);\n" +
               "        if (downCands == 1) downHitTFirst = tOut;\n" +
               "      }\n" +
               "#endif\n" +
              "    }\n" +
              "#ifdef BLOB_HUNT_TRIANGLES\n" +
              "    // Opaque triangles auto-committed during traversal (loop is empty).\n" +
              "    // Read the committed intersection after traversal completes.\n" +
              "    downCands = 1u;\n" +
              "    if (rayQueryGetIntersectionTypeEXT(rqDown, true) == gl_RayQueryCommittedIntersectionTriangleEXT) {\n" +
              "      float tq = rayQueryGetIntersectionTEXT(rqDown, true);\n" +
              "      if (tq >= 0.001 && tq < bestDownT) {\n" +
              "        bestDownT = tq;\n" +
              "        bestDownSlot = uint(rayQueryGetIntersectionInstanceCustomIndexEXT(rqDown, true));\n" +
              "        downHitTFirst = tq;\n" +
              "        downSlotFirst = bestDownSlot;\n" +
              "        downPrimFirst = uint(rayQueryGetIntersectionGeometryIndexEXT(rqDown, true));\n" +
              "        vec4 bc = uSectionMeta[bestDownSlot * 2u + 1u];\n" +
              "        downBaseFirst = uint(bc.x);\n" +
              "        downCountFirst = uint(bc.y);\n" +
              "      }\n" +
              "    }\n" +
              "#endif\n" +
             "    stats.uDownCands = downCands;\n" +
             "    stats.uSpare = downSlotFirst;\n" +
             "    stats.uSpare2 = downPrimFirst;\n" +
             "    stats.uDownT = floatBitsToUint(downHitTFirst);\n" +
             "    stats.uPcTime = downBaseFirst;\n" +
             "    stats.uPcX = downCountFirst;\n" +
             "    if (bestDownT < 2000.0) {\n" +
             "      stats.uDownDist = floatBitsToUint(bestDownT);\n" +
             "      stats.uDownSlot = bestDownSlot;\n" +
             "      int dBlock = 0;\n" +
             "      int dCell = 0;\n" +
             "      int dRawB = 0;\n" +
             "      int dRawC = 0;\n" +
             "      vec3 dHit = camPos + vec3(0.0, -1.0, 0.0) * bestDownT;\n" +
               "      sampleBlock(bestDownSlot, dHit, vec3(0.0, -1.0, 0.0), 3, vec3(0.0), vec3(0.0), dBlock, dCell, dRawB, dRawC);\n" +
             "      stats.uDownBlock = uint(dBlock);\n" +
             "      stats.uDownHitY = floatBitsToUint(dHit.y);\n" +
             "      stats.uDownCell = uint(dCell);\n" +
             "    }\n" +
             "  }\n" +
"  rayQueryEXT rq;\n" +
              "  // Nearest-hit via bound + refine: opaque AABB candidates carry no\n" +
              "  // valid T and arrive in arbitrary order, but enumerating ALL of them\n" +
              "  // (~50/ray in dense terrain) is the fps cap. Instead: phase 1 finds a\n" +
              "  // valid hit as an upper bound (first verified candidate, break), then\n" +
              "  // phase 2 re-queries ONLY the range (0, bestT) - a pass that shrinks\n" +
              "  // after every improvement, so only the few candidates near the hit\n" +
              "  // are ever visited. The final pass exhaustively covers (0, bestT),\n" +
              "  // so the result is still the true nearest hit.\n" +
               "  rayQueryInitializeEXT(rq, uTLAS, 0, 0xFF, camPos, 0.001, dir, pc.uMaxDist);\n" +
"                float bestT = pc.uMaxDist;\n" +
                "                uint bestSlot = 0;\n" +
                "                uint bestPrim = 0u;\n" +
                "                int bestFace = 3;\n" +
                "                vec3 accMin = vec3(0.0);\n" +
                "                vec3 accMax = vec3(0.0);\n" +
                "                uint localCands = 0u;\n" +
               "#ifdef BLOB_HUNT_TRIANGLES\n" +
               "  // Opaque triangles are auto-committed during traversal.\n" +
               "  // rayQueryProceedEXT never returns true for them (no candidates).\n" +
               "  // Drain the traversal, then read the committed result.\n" +
               "  while (rayQueryProceedEXT(rq)) { localCands++; }\n" +
               "  if (rayQueryGetIntersectionTypeEXT(rq, true) == gl_RayQueryCommittedIntersectionTriangleEXT) {\n" +
               "    float tq = rayQueryGetIntersectionTEXT(rq, true);\n" +
               "    if (tq >= 0.001 && tq < bestT) {\n" +
               "      bestT = tq;\n" +
               "      bestSlot = uint(rayQueryGetIntersectionInstanceCustomIndexEXT(rq, true));\n" +
               "      uint pr = uint(rayQueryGetIntersectionGeometryIndexEXT(rq, true));\n" +
               "      bestPrim = pr;\n" +
               "      bestFace = int((pr % 12u) / 2u) ^ 1;\n" +
               "    }\n" +
               "  }\n" +
               "#else\n" +
                "  while (rayQueryProceedEXT(rq)) {\n" +
                "    localCands++;\n" +
                 "    uint it = rayQueryGetIntersectionTypeEXT(rq, false);\n" +
                  "    if (it == gl_RayQueryCandidateIntersectionAABBEXT || it == 2u) {\n" +
                  "      float tOut = 0.0;\n" +
"                    if (considerCandidate(uint(rayQueryGetIntersectionInstanceCustomIndexEXT(rq, false)),\n" +
                   "                            uint(rayQueryGetIntersectionGeometryIndexEXT(rq, false)),\n" +
                   "                            camPos, dir, rayQueryGetIntersectionTEXT(rq, false), bestT, bestSlot, tOut, bestPrim, bestFace, accMin, accMax)) {\n" +
                  "        rayQueryGenerateIntersectionEXT(rq, tOut);\n" +
                  "        break;\n" +
                  "      }\n" +
                 "    }\n" +
                "  }\n" +
                "  while (bestT < pc.uMaxDist) {\n" +
                "    float b2 = bestT;\n" +
                "    uint s2 = bestSlot, p2 = bestPrim;\n" +
                "    int f2 = bestFace;\n" +
                "    bool improved = false;\n" +
                "    rayQueryInitializeEXT(rq, uTLAS, 0, 0xFF, camPos, 0.001, dir, bestT);\n" +
                "    while (rayQueryProceedEXT(rq)) {\n" +
                "      localCands++;\n" +
                 "      uint it = rayQueryGetIntersectionTypeEXT(rq, false);\n" +
                 "      if (it == gl_RayQueryCandidateIntersectionAABBEXT || it == 2u) {\n" +
                 "        uint sl = uint(rayQueryGetIntersectionInstanceCustomIndexEXT(rq, false));\n" +
                 "        uint pr = uint(rayQueryGetIntersectionGeometryIndexEXT(rq, false));\n" +
                 "        float tOut = 0.0;\n" +
"                        if (considerCandidate(sl, pr, camPos, dir, rayQueryGetIntersectionTEXT(rq, false), b2, s2, tOut, p2, f2, accMin, accMax)) {\n" +
                  "          rayQueryGenerateIntersectionEXT(rq, tOut);\n" +
                  "          improved = true;\n" +
                  "        }\n" +
                 "      }\n" +
                "    }\n" +
                "    if (!improved) break;\n" +
                "    bestT = b2; bestSlot = s2; bestPrim = p2; bestFace = f2;\n" +
                "  }\n" +
               "#endif\n" +
             "  if (bestT < pc.uMaxDist) {\n" +
"    int block = 0;\n" +
             "    int cell = 0;\n" +
             "    int rawBlock = 0;\n" +
             "    int rawCell = 0;\n" +
"    vec3 hitPos = camPos + dir * bestT;\n" +
"      // BLOB FIX: fetch the winning box ONCE; it feeds both sampleBlock's\n" +
               "      // cell clamp and the anomaly onFace detector below, so blob repair\n" +
               "      // costs ZERO extra SSBO reads. Triangle mode has no pool box.\n" +
               "#ifndef BLOB_HUNT_TRIANGLES\n" +
               "      uint bb = uint(uSectionMeta[bestSlot * 2u + 1u].x);\n" +
               "      vec3 sbMin = uBoxPool[(bb + bestPrim) * 2u].xyz;\n" +
               "      vec3 sbMax = uBoxPool[(bb + bestPrim) * 2u + 1u].xyz;\n" +
               "      // BLOB REPAIR (pool-owner scan): the driver's primitive index\n" +
               "      // occasionally points at the WRONG pool row, but bestT is provably\n" +
               "      // the true first-solid t (the refinement preserves it and the ref\n" +
               "      // DDA agrees to the exact float). If the committed row's slab does\n" +
               "      // not hit at bestT, scan the slot's pool for the ONE row whose\n" +
               "      // slab-t equals bestT (greedy mode-2 boxes are disjoint, so the\n" +
               "      // owner is unique) and re-derive block/cell/face from THAT box.\n" +
               "      // Fires only when the committed row fails its own 1-slab check.\n" +
               "      float tCk; int fCk;\n" +
               "      bool okRow = boxHit(camPos, dir, sbMin, sbMax, tCk, fCk)\n" +
               "                 && abs(tCk - bestT) < 0.001;\n" +
               "      if (!okRow) {\n" +
               "        uint cnt = uint(uSectionMeta[bestSlot * 2u + 1u].y);\n" +
               "        for (uint i = 0u; i < cnt; i++) {\n" +
               "          vec3 a = uBoxPool[(bb + i) * 2u].xyz;\n" +
               "          vec3 b = uBoxPool[(bb + i) * 2u + 1u].xyz;\n" +
               "          float tt; int ff;\n" +
               "          if (boxHit(camPos, dir, a, b, tt, ff) && abs(tt - bestT) < 0.001) {\n" +
               "            sbMin = a; sbMax = b; bestPrim = i; bestFace = ff; break;\n" +
               "          }\n" +
               "        }\n" +
               "      }\n" +
               "#else\n" +
                "      uint bb = 0u;\n" +
                "      vec3 sbMin = vec3(0.0), sbMax = vec3(0.0);\n" +
                "#endif\n" +
              "    if (pc.uTestNoSample >= 0.5) {\n" +
              "      // Isolation test: skip the per-hit uBlockData payload read and paint\n" +
              "      // a flat per-section hue instead. If fps recovers when looking down,\n" +
              "      // the 3.5 GB host-visible block reads (not the RT cores) were the cap.\n" +
              "      block = 1 + int(bestSlot & 7u);\n" +
              "      rawBlock = block;\n" +
              "      rawCell = cell;\n" +
"    } else {\n" +
                "      sampleBlock(bestSlot, hitPos, dir, bestFace, sbMin, sbMax, block, cell, rawBlock, rawCell);\n" +
                "    }\n" +
              "    // Ground-truth diff (computed once, reused for the dump gate AND the\n" +
              "    // magenta paint). Compare BLOCK and T (the rendering-relevant values):\n" +
              "    // the packed cell index is too strict (a hit exactly on a cell boundary\n" +
              "    // makes sampleBlock and ddaRef pick adjacent-but-different cells even when\n" +
              "    // the ray is correct), so it is NOT used to gate a mismatch.\n" +
"      // SEAM TRIGGER (the one that matters): the RAW (pre-clamp, pre-retry)\n" +
               "      // read at the RT's own cell disagrees with the final rendered block.\n" +
               "      // Counter-verified to be EXACTLY the set of rays whose ddaRef repair\n" +
               "      // changes the pixel (dis == seam, within noise). The onFace detector\n" +
               "      // was retired: it fired on ~1.2% of rays but was a false positive\n" +
               "      // 99.2% of the time (agree), yet still cost a full ddaRef walk per\n" +
               "      // divergent warp for zero visible gain. Repair now runs only on the\n" +
               "      // ~0.008% seam rays -> warp divergence essentially gone.\n" +
               "#ifndef BLOB_HUNT_TRIANGLES\n" +
"    bool blobRay = false;\n" +
               "    bool notFixed = false;\n" +
"    bool seam = (rawBlock != 0 && rawBlock != block) || (rawBlock == 0 && block != 0);\n" +
                "    if (seam) {\n" +
                "      // DDA REPAIR DISABLED (kept dormant, not deleted): the raw RT\n" +
                "      // result renders unfixed so the residual the mathematical fix\n" +
                "      // must kill is measurable. uSeam counts raw-vs-final divergence.\n" +
                "      // Once the box-derived read landed, raw (bare floor) vs final\n" +
                "      // (boundary cell) diverge structurally on every boundary ray, so\n" +
                "      // the per-ray atomic here became a ~1M/frame contention storm;\n" +
                "      // the count now happens once per 1/256 grid sample below.\n" +
                "    }\n" +
"#else\n" +
                "    bool blobRay = false;\n" +
                "    bool notFixed = false;\n" +
                "    bool seam = false;\n" +
                "#endif\n" +
               "    // RED-AIR trigger: sampleBlock returned air (block==0 red paint) even\n" +
               "    // though the RT result otherwise looks consistent. Latch the same\n" +
               "    // one-shot dump on blob rays OR air reads; the REF fields are computed\n" +
               "    // lazily inside the gate (one ddaRef per frame, free).\n" +
               "    bool redAir = (block == 0);\n" +
               "    // GROUND-TRUTH CHECK (cheap, every 16th pixel): ddaRef only on the\n" +
               "    // sampled rays; a mismatch = a residual blob the onFace detector\n" +
               "    // MISSED (winning box verified fine but true nearest elsewhere).\n" +
               "    bool gridBad = false;\n" +
               "    if (pc.uTestNoStats < 0.5 && pc.uTestNoSample < 0.5 && (((p.x & 15) == 0) && ((p.y & 15) == 0))) {\n" +
               "      if (seam) atomicAdd(stats.uSeam, 1u);\n" +
               "      float rT; int rCell; int rFace; int rBlk;\n" +
               "      bool rHit = ddaRef(camPos, dir, bestSlot, rT, rCell, rFace, rBlk);\n" +
               "      atomicAdd(stats.uGridRays, 1u);\n" +
               "      gridBad = !rHit || abs(rT - bestT) > 0.5 || rBlk != block;\n" +
               "      if (gridBad) atomicAdd(stats.uGridMismatch, 1u);\n" +
               "    }\n" +
               "    // Perf mode (rtNoStats >= 0.5) must NOT emit the debug dump at all:\n" +
               "    // it costs a per-frame host box-pool cross-check (memGetFloat) that can\n" +
               "    // read a transient row and crash under heavy geometry growth.\n" +
               "    bool needDump = (pc.uTestNoStats < 0.5 && (gridBad || redAir)) || (pc.uTestNoStats >= 0.5 && false);\n" +
               "    // ATOMIC latch: exactly one ray per frame wins the snapshot so the 26\n" +
               "    // dump fields always come from a SINGLE ray (the old plain uMisLatched\n" +
               "    // compare-then-store let two rays mix their fields -> impossible-looking\n" +
               "    // box/cpuBox/ref combinations). atomicAdd returns the OLD value.\n" +
               "    if (probe || (needDump && atomicAdd(stats.uMisLatched, 1u) == 0u)) {\n" +
"      if (needDump) stats.uMisLatched = 1u;\n" +
                "      // Latch-owned camera context (values are identical for every ray;\n" +
                "      // written once per frame here instead of per-ray so the ~2M\n" +
                "      // same-address global stores in the hot path are removed).\n" +
                "      stats.uCamX = floatBitsToUint(camPos.x);\n" +
                "      stats.uCamY = floatBitsToUint(camPos.y);\n" +
                "      stats.uCamZ = floatBitsToUint(camPos.z);\n" +
                "      stats.uPcTime = floatBitsToUint(pc.uTime);\n" +
                "      stats.uPcX = floatBitsToUint(dir.x);\n" +
                "      stats.uPcY = floatBitsToUint(dir.y);\n" +
                "      stats.uPcZ = floatBitsToUint(dir.z);\n" +
                "      float rT; int rCell; int rFace; int rBlk;\n" +
                "      bool rHit = ddaRef(camPos, dir, bestSlot, rT, rCell, rFace, rBlk);\n" +
              "      stats.uCenterDist = floatBitsToUint(bestT);\n" +
              "      stats.uCenterBlock = uint(block);\n" +
              "      stats.uCenterSlot = bestSlot;\n" +
              "      stats.uCenterHitY = floatBitsToUint(hitPos.y);\n" +
              "      stats.uCenterCell = uint(cell);\n" +
              "      // REFERENCE: diff the proven voxel DDA against the RT result.\n" +
              "      // Walking the section the RT thinks it hit; if the RT slot is\n" +
              "      // wrong this shows up as tr<0 (leaves section) or a mismatch.\n" +
              "      // (rT/rCell/rFace/rBlk/rHit already computed above, reused here.)\n" +
              "      stats.uRfT = floatBitsToUint(rT);\n" +
              "      stats.uRfCell = uint(rCell);\n" +
              "      stats.uRfFace = uint(rFace);\n" +
              "      stats.uRfBlk = uint(rBlk);\n" +
              "      // PRIMARY read (pre-retry): the raw block at the RT's own cell,\n" +
              "      // computed exactly like sampleBlock before the axis-neighbor retry.\n" +
              "      {\n" +
              "        vec3 o0 = uSectionMeta[bestSlot * 2u].xyz;\n" +
              "        float ee = 0.5;\n" +
              "        vec3 nn = (bestFace == 0) ? vec3( ee, 0.0, 0.0)\n" +
              "              : (bestFace == 1) ? vec3(-ee, 0.0, 0.0)\n" +
              "              : (bestFace == 2) ? vec3(0.0,  ee, 0.0)\n" +
              "              : (bestFace == 3) ? vec3(0.0, -ee, 0.0)\n" +
              "              : (bestFace == 4) ? vec3(0.0, 0.0,  ee)\n" +
              "                            : vec3(0.0, 0.0, -ee);\n" +
              "        vec3 cp = hitPos + nn - o0;\n" +
              "        int plx = clamp(int(floor(cp.x)), 0, 15);\n" +
              "        int ply = clamp(int(floor(cp.y)), 0, 15);\n" +
              "        int plz = clamp(int(floor(cp.z)), 0, 15);\n" +
               "        int pc2 = plx | (plz << 4) | (ply << 8);\n" +
               "        int pb = cellBlock(bestSlot, pc2);\n" +
               "        stats.uRfRtBlk = uint(pb);\n" +
              "      }\n" +
              "      // BOX-SOURCE probe: the winning prim->box from the pool, and whether\n" +
              "      // our slab-test hitPos actually lies on that box's face. onFace==0\n" +
              "      // means the driver prim does NOT map to the box we slab-tested (reorder).\n" +
              "      {\n" +
"        uint bbase = uint(uSectionMeta[bestSlot * 2u + 1u].x);\n" +
               "        vec3 bmin = uBoxPool[(bbase + bestPrim) * 2u].xyz;\n" +
               "        vec3 bmax = uBoxPool[(bbase + bestPrim) * 2u + 1u].xyz;\n" +
               "        // Latch-owned pool reads: FRESH row goes to uRfBMin/Max (box=\n" +
               "        // is now THIS ray's pool row, comparable 1:1 to cpuBox), and the\n" +
               "        // ACCEPT-time row (what considerCandidate slab-tested when it\n" +
               "        // committed) goes to the spare fields. acc vs fresh vs cpuBox\n" +
               "        // decides: descriptor-vs-host mismatch, or row mutates mid-frame.\n" +
               "        stats.uRfBMinX = floatBitsToUint(bmin.x);\n" +
               "        stats.uRfBMinY = floatBitsToUint(bmin.y);\n" +
               "        stats.uRfBMinZ = floatBitsToUint(bmin.z);\n" +
               "        stats.uRfBMaxX = floatBitsToUint(bmax.x);\n" +
               "        stats.uRfBMaxY = floatBitsToUint(bmax.y);\n" +
               "        stats.uRfBMaxZ = floatBitsToUint(bmax.z);\n" +
               "        stats.uSpare     = floatBitsToUint(accMin.x);\n" +
               "        stats.uSpare2    = floatBitsToUint(accMin.y);\n" +
               "        stats.uCAirCount = floatBitsToUint(accMin.z);\n" +
               "        stats.uCVio      = floatBitsToUint(accMax.x);\n" +
               "        stats.uCBminY    = floatBitsToUint(accMax.y);\n" +
               "        stats.uCBmaxY    = floatBitsToUint(accMax.z);\n" +
               "        // DECISIVE: does the committed box actually hit THIS ray, and at what\n" +
               "        // t? If boxHit returns false (box far from ray) or a t != bestT, then\n" +
               "        // bestPrim/base/slot do NOT describe the box that produced bestT.\n" +
              "        float bt = -1.0; int bf = 3; bool bh = boxHit(camPos, dir, bmin, bmax, bt, bf);\n" +
              "        stats.uRfRaw2 = floatBitsToUint(bt);\n" +
              "        stats.uRfRaw3 = (bh && abs(bt - bestT) < 0.01) ? 2u : (bh ? 1u : 0u);\n" +
              "        bool on = false;\n" +
              "        if (bestFace == 0) on = abs(hitPos.x - bmax.x) < 0.5;\n" +
              "        else if (bestFace == 1) on = abs(hitPos.x - bmin.x) < 0.5;\n" +
              "        else if (bestFace == 2) on = abs(hitPos.y - bmax.y) < 0.5;\n" +
              "        else if (bestFace == 3) on = abs(hitPos.y - bmin.y) < 0.5;\n" +
              "        else if (bestFace == 4) on = abs(hitPos.z - bmax.z) < 0.5;\n" +
              "        else on = abs(hitPos.z - bmin.z) < 0.5;\n" +
              "        stats.uRfOnFace = on ? 1u : 0u;\n" +
              "      }\n" +
              "      // SLOT-CHECK: is the RT hit point inside bestSlot's world volume?\n" +
              "      // If hitPos escapes [origin, origin+16], the slot itself is wrong.\n" +
              "      stats.uCenterPrim = bestPrim;\n" +
              "      stats.uCenterFace = uint(bestFace);\n" +
              "      {\n" +
              "        vec3 oo = uSectionMeta[bestSlot * 2u].xyz;\n" +
              "        uint pb2 = uint(uSectionMeta[bestSlot * 2u + 1u].x);\n" +
              "        uint pc2b = uint(uSectionMeta[bestSlot * 2u + 1u].y);\n" +
              "        stats.uRfPoolBase = pb2;\n" +
              "        stats.uRfPoolCnt = pc2b;\n" +
              "        bool inslot = (hitPos.x >= oo.x && hitPos.x <= oo.x + 16.0 &&\n" +
              "                       hitPos.y >= oo.y && hitPos.y <= oo.y + 16.0 &&\n" +
              "                       hitPos.z >= oo.z && hitPos.z <= oo.z + 16.0);\n" +
                "        stats.uRfInSlot = inslot ? 1u : 0u;\n" +
                "        { stats.uRfRaw0 = stats.uDownSlot;\n" +
                "          stats.uRfRaw1 = stats.uCenterSlot; }\n" +
              "      }\n" +
              "      stats.uRfSlot = rHit ? 1u : 0u;\n" +
              "    }\n" +
              
               "    if (block != 0) {\n" +
                  "      col = shadeBlock(block, bestFace, hitPos, dir, bestT, sky, bestSlot);\n" +
                 "    } else {\n" +
                 "      // sampleBlock still read air after its axis-neighbor retry: the\n" +
                 "      // hit input itself points at empty space. Paint red (live signal).\n" +
                 "      col = vec3(1.0, 0.0, 0.0);\n" +
                 "    }\n" +
                 "    if (pc.uTestNoStats < 0.5 && pc.uTestNoSample < 0.5 && (notFixed || gridBad)) {\n" +
               "      // Live visual marker: the anomaly fired but the DDA fallback could\n" +
               "      // NOT repair this ray (missed/wrong slot). Painted magenta so the\n" +
               "      // residual problem rays stay visible on screen. Skipped when\n" +
               "      // rtNoSample is on so that test reads clean flat per-slot hues.\n" +
               "      col = vec3(1.0, 0.0, 1.0);\n" +
               "    }\n" +
               "  }\n" +
             "  // All dispatched rays write the output (the dispatch matches the image).\n" +
             "  if (p.x < psx && p.y < psy) {\n" +
             "    uPrepass[p.y * psx + p.x] = (bestT < pc.uMaxDist) ? bestT : -1.0;\n" +
             "    imageStore(uOut, p, vec4(col, 1.0));\n" +
             "  }\n" +
             "  // Test knob: skip the per-ray global atomics to tell whether the\n" +
             "  // host-visible stats accumulation (12M+ RMWs/frame at 2048^2) is the\n" +
             "  // real fps cap rather than the RT cores.\n" +
             "  if (pc.uTestNoStats < 0.5) {\n" +
             "    atomicAdd(stats.uCands, localCands);\n" +
             "    if (bestT < pc.uMaxDist) atomicAdd(stats.uHits, 1);\n" +
             "    atomicAdd(stats.uRays, 1);\n" +
             "  }\n" +
              "}\n";
        return compileModule(stack, src, Shaderc.shaderc_glsl_compute_shader, "voxelr_rtquery.comp");
    }

    /** Compile a GLSL stage to SPIR-V via shaderc (vulkan 1.2 env) and create
     *  the shader module; 0 on any failure (caller logs). */
    private long compileModule(MemoryStack stack, String src, int shadercKind, String name) {
        long compiler = 0, options = 0, result = 0;
        try {
            compiler = Shaderc.shaderc_compiler_initialize();
            if (compiler == 0) { VoxelRMod.LOGGER.warn("[VoxelR][vk] shaderc compiler init failed"); return VK_NULL_HANDLE; }
            options = Shaderc.shaderc_compile_options_initialize();
            if (options != 0) {
                Shaderc.shaderc_compile_options_set_target_env(options, Shaderc.shaderc_target_env_vulkan, Shaderc.shaderc_env_version_vulkan_1_2);
                Shaderc.shaderc_compile_options_set_optimization_level(options, Shaderc.shaderc_optimization_level_performance);
            }
            ByteBuffer srcBuf = memUTF8(src, false);
            result = Shaderc.shaderc_compile_into_spv(
                compiler, srcBuf, shadercKind,
                stack.UTF8(name), stack.UTF8("main"), options);
            memFree(srcBuf);
            if (result == 0) { VoxelRMod.LOGGER.warn("[VoxelR][vk] shaderc compile returned null result"); return VK_NULL_HANDLE; }
            int status = Shaderc.shaderc_result_get_compilation_status(result);
            if (status != Shaderc.shaderc_compilation_status_success) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] shaderc {} compile failed ({}): {}",
                    name, status, Shaderc.shaderc_result_get_error_message(result));
                return VK_NULL_HANDLE;
            }
            ByteBuffer spv = Shaderc.shaderc_result_get_bytes(result);

            VkShaderModuleCreateInfo smci = VkShaderModuleCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO)
                .pCode(spv);
            LongBuffer pMod = stack.mallocLong(1);
            int err = vkCreateShaderModule(core.getDevice(), smci, null, pMod);
            if (err != VK_SUCCESS) { VoxelRMod.LOGGER.warn("[VoxelR][vk] vkCreateShaderModule({}) failed: {}", name, err); return VK_NULL_HANDLE; }
            return pMod.get(0);
        } finally {
            if (result != 0) Shaderc.shaderc_result_release(result);
            if (options != 0) Shaderc.shaderc_compile_options_release(options);
            if (compiler != 0) Shaderc.shaderc_compiler_release(compiler);
        }
    }

    // ------------------------------------------------------------------
    // RT pipeline path (VK_KHR_ray_tracing_pipeline)
    // ------------------------------------------------------------------

    /** Vanilla light readback ported verbatim from voxel.comp (sanitize,
     *  lightCurve, readLight, readFaceLight, cornerLight,
     *  readFaceLightSmooth, fogColorFor + FACE_SHADE). SSBO texelFetch is
     *  replaced with direct uint indexing; uniforms come from the LightUniform
     *  block (lu) written every frame by VoxelRenderer, plus the camera from
     *  the push constants. The face passed in is the RT boxHit entry face,
     *  which already equals the DDA's lastFace^1, so no flip is applied here —
     *  this matches the DDA's readFaceLightSmooth(cell, lastFace^1). */
    private static final String RT_GLSL_LIGHT_FUNCS =
        "const float FACE_SHADE6[6] = float[6](0.8, 0.8, 1.0, 0.5, 0.6, 0.6);\n" +
        "float sanitize(float x) { if (isnan(x) || isinf(x)) return 0.0; return max(x, 0.0); }\n" +
        "vec3 sanitize(vec3 c) { if (any(isnan(c)) || any(isinf(c))) return vec3(0.0); return max(c, vec3(0.0)); }\n" +
        "float lightCurve(float v) { return v / (4.0 - 3.0 * v); }\n" +
        "vec3 readLight(ivec3 bp) {\n" +
        "  ivec3 chunkId = bp >> 4;\n" +
        "  int cx = chunkId.x; int cy = chunkId.y; int cz = chunkId.z;\n" +
        "  int dx = cx - int(lu.uL[4].x);\n" +
        "  int dz = cz - int(lu.uL[4].y);\n" +
        "  int dy = cy - int(lu.uL[4].z);\n" +
        "  ivec3 sp = ivec3(lu.uL[5].xyz);\n" +
        "  if (dx < 0 || dx >= sp.x || dz < 0 || dz >= sp.y || dy < 0 || dy >= sp.z) return vec3(1.0);\n" +
        "  uint idx = uint((dx * sp.y + dz) * sp.z + dy);\n" +
        "  uint word = uLightInfo[idx];\n" +
        "  uint vIdx = uint(((bp.y & 15) << 8) | ((bp.z & 15) << 4) | (bp.x & 15));\n" +
        "  uint slot = ((word >> 24u) & 0x3Fu) << 16u | ((word >> 8u) & 0xFFFFu);\n" +
        "  int sky = int(word & 0xFu);\n" +
        "  int block = int((word >> 4u) & 0xFu);\n" +
        "  if (slot != 0xFFFFFFu) {\n" +
        "    uint base = slot * 512u + (vIdx >> 3u);\n" +
        "    if ((word & 0x80000000u) != 0u) { uint sw = uSkyLight[base]; sky = int((sw >> ((vIdx & 7u) * 4u)) & 0xFu); }\n" +
        "    if ((word & 0x40000000u) != 0u) { uint bw = uBlockLight[base]; block = int((bw >> ((vIdx & 7u) * 4u)) & 0xFu); }\n" +
        "  }\n" +
        "  float blockB = lightCurve(float(block) / 15.0) * lu.uL[0].x;\n" +
        "  float skyB = lightCurve(float(sky) / 15.0) * lu.uL[0].y;\n" +
        "  vec3 col = vec3(blockB, blockB * ((blockB * 0.6 + 0.4) * 0.6 + 0.4), blockB * (blockB * blockB * 0.6 + 0.4));\n" +
        "  col = mix(col, lu.uL[2].xyz, lu.uL[0].z);\n" +
        "  col += lu.uL[1].xyz * skyB;\n" +
        "  col = mix(col, vec3(0.75), 0.04);\n" +
        "  col = clamp(col, 0.0, 1.0);\n" +
        "  float maxComp = max(max(col.r, col.g), col.b);\n" +
        "  if (maxComp > 0.0) {\n" +
        "    float notG = (1.0 - pow(1.0 - maxComp, 4.0)) / maxComp;\n" +
        "    col = mix(col, col * notG, lu.uL[0].w);\n" +
        "  }\n" +
        "  col = mix(col, vec3(0.75), 0.04);\n" +
        "  return sanitize(col);\n" +
        "}\n" +
        "vec3 readFaceLight(ivec3 cell, uint face) {\n" +
        "  if (face == 0u) return readLight(cell + ivec3(-1, 0, 0));\n" +
        "  if (face == 1u) return readLight(cell + ivec3( 1, 0, 0));\n" +
        "  if (face == 2u) return readLight(cell + ivec3( 0,-1, 0));\n" +
        "  if (face == 3u) return readLight(cell + ivec3( 0, 1, 0));\n" +
        "  if (face == 4u) return readLight(cell + ivec3( 0, 0,-1));\n" +
        "  return readLight(cell + ivec3( 0, 0, 1));\n" +
        "}\n" +
        "vec3 cornerLight(ivec3 cell, ivec3 n, ivec3 t1, ivec3 t2, int s1, int s2, vec3 flatLight) {\n" +
        "  ivec3 c1 = cell + n + t1 * s1;\n" +
        "  ivec3 c2 = cell + n + t2 * s2;\n" +
        "  return max(max(flatLight, readLight(c1)), max(readLight(c2), readLight(c1 + t2 * s2)));\n" +
        "}\n" +
        "vec3 readFaceLightSmooth(ivec3 cell, uint face, vec3 hitPos) {\n" +
        "  if (length(hitPos - vec3(pc.uCamX, pc.uCamY, pc.uCamZ)) > 24.0) return readFaceLight(cell, face);\n" +
        "  ivec3 n, t1, t2;\n" +
        "  if (face == 0u)      { n = ivec3(-1, 0, 0); t1 = ivec3(0, 1, 0); t2 = ivec3(0, 0, 1); }\n" +
        "  else if (face == 1u) { n = ivec3( 1, 0, 0); t1 = ivec3(0, 1, 0); t2 = ivec3(0, 0, 1); }\n" +
        "  else if (face == 2u) { n = ivec3(0, -1, 0); t1 = ivec3(1, 0, 0); t2 = ivec3(0, 0, 1); }\n" +
        "  else if (face == 3u) { n = ivec3(0,  1, 0); t1 = ivec3(1, 0, 0); t2 = ivec3(0, 0, 1); }\n" +
        "  else if (face == 4u) { n = ivec3(0, 0, -1); t1 = ivec3(1, 0, 0); t2 = ivec3(0, 1, 0); }\n" +
        "  else                 { n = ivec3(0, 0,  1); t1 = ivec3(1, 0, 0); t2 = ivec3(0, 1, 0); }\n" +
        "  vec3 flatLight = readFaceLight(cell, face);\n" +
        "  vec3 fp = fract(hitPos);\n" +
        "  vec2 uv = vec2(dot(fp, vec3(t1)), dot(fp, vec3(t2)));\n" +
        "  vec3 l00 = cornerLight(cell, n, t1, t2, -1, -1, flatLight);\n" +
        "  vec3 l10 = cornerLight(cell, n, t1, t2,  1, -1, flatLight);\n" +
        "  vec3 l01 = cornerLight(cell, n, t1, t2, -1,  1, flatLight);\n" +
        "  vec3 l11 = cornerLight(cell, n, t1, t2,  1,  1, flatLight);\n" +
        "  return sanitize(mix(mix(l00, l10, uv.x), mix(l01, l11, uv.x), uv.y));\n" +
        "}\n" +
        "vec3 fogColorFor(vec3 dir) {\n" +
        "  return mix(vec3(0.05, 0.05, 0.15), vec3(0.63, 0.73, 0.92), lu.uL[6].x);\n" +
        "}\n";

    /** Closest-hit declarations: the voxel data bindings (3-9) + stats (2) +
     *  push constants, stage-flagged for rchit in the shared set layout. */
    private static final String RT_GLSL_HIT_DECLS =
        "#version 460\n" +
        "#extension GL_EXT_ray_tracing : require\n" +
        "layout(set = 0, binding = 0, rgba8) uniform writeonly image2D uOut;\n" +
        "layout(set = 0, binding = 2, std430) buffer Stats { uint uRays; uint uCands; uint uHits; uint uCenterDist; uint uDownDist; uint uCamX; uint uCamY; uint uCamZ; uint uPcTime; uint uPcX; uint uPcY; uint uPcZ; uint uDownCands; uint uDownT; uint uCenterBlock; uint uDownBlock; uint uCenterSlot; uint uDownSlot; uint uCenterHitY; uint uCenterCell; uint uDownHitY; uint uDownCell; uint uSpare; uint uSpare2; uint uCAirCount; uint uCVio; uint uCBminY; uint uCBmaxY; uint uCPrimW; uint uCSlotW; uint uCCellW; uint uCHitXW; uint uCHitZW; uint uSbFace; uint uSbHitX; uint uSbHitY; uint uSbHitZ; uint uSbOrigX; uint uSbOrigY; uint uSbOrigZ; uint uSbCell; uint uSbBlk; uint uSbCnt; uint uSbSlot; uint uRfT; uint uRfCell; uint uRfFace; uint uRfBlk; uint uRfSlot; uint uRfRtBlk; uint uRfOnFace; uint uRfBMinX; uint uRfBMinY; uint uRfBMinZ; uint uRfBMaxX; uint uRfBMaxY; uint uRfBMaxZ; uint uCenterPrim; uint uCenterFace; uint uRfInSlot; uint uRfPoolBase; uint uRfPoolCnt; } stats;\n" +
        "layout(set = 0, binding = 3, std430) readonly buffer BlockData { uint uBlockData[]; };\n" +
        "layout(set = 0, binding = 4, std430) readonly buffer SectionMeta { vec4 uSectionMeta[]; };\n" +
        "layout(set = 0, binding = 5, std430) readonly buffer ColorLut { uint uColorLut[]; };\n" +
        "layout(set = 0, binding = 6, std430) readonly buffer BoxPool { vec4 uBoxPool[]; };\n" +
        "layout(set = 0, binding = 7, std430) writeonly buffer Prepass { float uPrepass[]; };\n" +
        "layout(set = 0, binding = 8) uniform sampler2D uAtlas;\n" +
        "layout(set = 0, binding = 9, std430) readonly buffer BlockUV { vec4 uBlockUV[]; };\n" +
        "layout(set = 0, binding = 10, std430) readonly buffer TintType { uint uTintType[]; };\n" +
        "layout(set = 0, binding = 11, std430) readonly buffer ChunkTint { uint uChunkTint[]; };\n" +
        "layout(set = 0, binding = 12, std430) readonly buffer LightUniform { vec4 uL[7]; } lu;\n" +
        "layout(set = 0, binding = 13, std430) readonly buffer LightInfo { uint uLightInfo[]; };\n" +
        "layout(set = 0, binding = 14, std430) readonly buffer SkyLight { uint uSkyLight[]; };\n" +
        "layout(set = 0, binding = 15, std430) readonly buffer BlockLight { uint uBlockLight[]; };\n" +
        "layout(set = 0, binding = 16, std430) readonly buffer RawBlock { uint uBlockDataRaw[]; };\n" +
        "layout(push_constant) uniform PC { float uTime; float uCamX; float uCamY; float uCamZ; mat4 uInvVp; float uMaxDist; float uResX; float uResY; float uTestNoStats; float uTestNoSample; float uUseTexture; } pc;\n" +
        "\n";

    /** Shared shading helpers, GLSL-identical to the ray-query compute path
     *  (sky color, block sample, LUT/atlas color, per-face shading, box slab
     *  test + face derivation). */
    private static final String RT_GLSL_HELPERS =
        RT_GLSL_LIGHT_FUNCS +
        "vec3 skyColor(vec3 dir) {\n" +
        "  return mix(vec3(0.35, 0.55, 0.9), vec3(0.9, 0.85, 0.7), pow(clamp(dir.y, 0.0, 1.0), 0.4));\n" +
        "}\n" +
        "\n" +
        "// PALETTE decode: 16-bit block state id at (slot, cell). meta vec4[1].z\n" +
        "// (offset 24) = palette count as float (0 = raw, 1..16 = packed).\n" +
        "int cellBlock(uint slot, int cell) {\n" +
        "  vec4 meta = uSectionMeta[slot * 2u + 1u];\n" +
        "  int pcnt = int(meta.z);\n" +
        "  if (pcnt >= 1 && pcnt <= 16) {\n" +
        "    uint base = slot * 520u;\n" +
        "    uint idxByte = 32u + (uint(cell) >> 1u);\n" +
        "    uint nib = uint(cell) & 1u;\n" +
        "    uint w = uBlockData[base + (idxByte >> 2u)];\n" +
        "    uint idx = (w >> (((idxByte & 3u) * 8u) + nib * 4u)) & 0xFu;\n" +
        "    uint pw = uBlockData[base + (idx >> 1u)];\n" +
        "    return int((pw >> ((idx & 1u) * 16u)) & 0xFFFFu);\n" +
        "  } else {\n" +
        "    uint ri = uint(meta.w);\n" +
        "    uint w = uBlockDataRaw[ri * 2048u + (uint(cell) >> 1u)];\n" +
        "    return int((uint(cell & 1) == 0u) ? (w & 0xFFFFu) : (w >> 16));\n" +
        "  }\n" +
        "}\n" +
        "\n" +
        "void sampleBlock(uint slot, vec3 hitPos, vec3 dir, int face, out int block, out int cell) {\n" +
        "  vec3 origin = uSectionMeta[slot * 2u].xyz;\n" +
        "  // BLOB FIX: offset INWARD along the entry-face normal instead of\n" +
        "  // stepping along the ray (grazing tangential drift -> wrong cell).\n" +
        "  float e = 0.5;\n" +
        "  vec3 nrm = (face == 0) ? vec3( e, 0.0, 0.0)\n" +
        "           : (face == 1) ? vec3(-e, 0.0, 0.0)\n" +
        "           : (face == 2) ? vec3(0.0,  e, 0.0)\n" +
        "           : (face == 3) ? vec3(0.0, -e, 0.0)\n" +
        "           : (face == 4) ? vec3(0.0, 0.0,  e)\n" +
        "                         : vec3(0.0, 0.0, -e);\n" +
        "  // Robust half-cell inset on the face axis only; tangential axes stay\n" +
        "  // at raw hit coords so floor() cannot be pushed across a cell boundary\n" +
        "  // (the old all-axis -0.001 flipped tangential cells at grid-aligned faces).\n" +
        "  vec3 cellP = hitPos + nrm - origin;\n" +
        "  int lx = clamp(int(floor(cellP.x)), 0, 15);\n" +
        "  int ly = clamp(int(floor(cellP.y)), 0, 15);\n" +
        "  int lz = clamp(int(floor(cellP.z)), 0, 15);\n" +
        "  cell = lx | (lz << 4) | (ly << 8);\n" +
        "  block = cellBlock(slot, cell);\n" +
        "  if (block == 0) {\n" +
        "    int nx = (face < 2) ? lx : lx - 1;\n" +
        "    int ny = (face >= 2 && face <= 3) ? ly : ly - 1;\n" +
        "    int nz = (face >= 4) ? lz : lz - 1;\n" +
        "    if (nx != lx && nx >= 0) {\n" +
        "      int c2 = nx | (lz << 4) | (ly << 8);\n" +
        "      int b2 = cellBlock(slot, c2);\n" +
        "      if (b2 != 0) { block = b2; cell = c2; }\n" +
        "    }\n" +
        "    if (block == 0 && ny != ly && ny >= 0) {\n" +
        "      int c2 = lx | (lz << 4) | (ny << 8);\n" +
        "      int b2 = cellBlock(slot, c2);\n" +
        "      if (b2 != 0) { block = b2; cell = c2; }\n" +
        "    }\n" +
        "    if (block == 0 && nz != lz && nz >= 0) {\n" +
        "      int c2 = lx | (nz << 4) | (ly << 8);\n" +
        "      int b2 = cellBlock(slot, c2);\n" +
        "      if (b2 != 0) { block = b2; cell = c2; }\n" +
        "    }\n" +
        "  }\n" +
        "}\n" +
        "\n" +
        "vec3 blockColor(int b) {\n" +
        "  uint c = uColorLut[b & 0xFFFF];\n" +
        "  return vec3(float(c & 0xFFu), float((c >> 8) & 0xFFu), float((c >> 16) & 0xFFu)) / 255.0;\n" +
        "}\n" +
        "\n" +
        "vec3 texturedColor(int b, int face, vec3 hitPos) {\n" +
        "  vec4 uvr = uBlockUV[uint(b & 0xFFFF) * 6u + uint(face)];\n" +
        "  if (uvr.x == 0.0 && uvr.y == 0.0 && uvr.z == 0.0 && uvr.w == 0.0) {\n" +
        "    return blockColor(b);\n" +
        "  }\n" +
        "  vec3 fp = fract(hitPos);\n" +
        "  vec2 lu;\n" +
        "  uint f = uint(face);\n" +
        "  if (f == 0u || f == 1u) lu = vec2(fp.z, fp.y);\n" +
        "  else if (f == 2u || f == 3u) lu = vec2(fp.x, fp.z);\n" +
        "  else lu = vec2(fp.x, fp.y);\n" +
        "  vec2 texel = 1.0 / vec2(textureSize(uAtlas, 0));\n" +
        "  vec2 atlasUv = vec2(\n" +
        "    mix(uvr.x, uvr.y, lu.x),\n" +
        "    (f == 0u || f == 1u || f == 4u || f == 5u)\n" +
        "      ? mix(uvr.w, uvr.z, lu.y)\n" +
        "      : mix(uvr.z, uvr.w, lu.y)\n" +
        "  );\n" +
        "  atlasUv = clamp(atlasUv, texel * 0.5, vec2(1.0) - texel * 0.5);\n" +
        "  return texture(uAtlas, atlasUv).rgb;\n" +
        "}\n" +
        "\n" +
        "vec3 shadeBlock(int b, int face, vec3 hitPos, vec3 dir, float t, vec3 sky, uint slot) {\n" +
        "  vec3 base = (pc.uUseTexture >= 0.5)\n" +
        "      ? texturedColor(b, face, hitPos)\n" +
        "      : blockColor(b);\n" +
        "  // Vanilla light readback (same as the compute path): cell = surface voxel\n" +
        "  // (half-cell inset along the ENTRY normal), FACE_SHADE matches the DDA,\n" +
        "  // light read with the DDA's already-flipped face.\n" +
        "  ivec3 cell = ivec3(floor(hitPos\n" +
        "    + ((face == 0) ? vec3( 0.5, 0.0, 0.0)\n" +
        "      : (face == 1) ? vec3(-0.5, 0.0, 0.0)\n" +
        "      : (face == 2) ? vec3(0.0,  0.5, 0.0)\n" +
        "      : (face == 3) ? vec3(0.0, -0.5, 0.0)\n" +
        "      : (face == 4) ? vec3(0.0, 0.0,  0.5)\n" +
        "                    : vec3(0.0, 0.0, -0.5))));\n" +
        "  vec3 vLight = (lu.uL[2].w >= 0.5)\n" +
        "      ? readFaceLightSmooth(cell, uint(face), hitPos)\n" +
        "      : readFaceLight(cell, uint(face));\n" +
        "  vec3 col = sanitize(base * FACE_SHADE6[face] * vLight);\n" +
        "  // Biome tint (matches the DDA): 1=grass (sides blend up from dirt\n" +
        "  // to the grass strip), 2=foliage full, 3=water pale full, 4=dry foliage. Only the\n" +
        "  // winning hit runs this, so the extra reads cost nothing in the\n" +
        "  // candidate loop and cannot touch blob-safety.\n" +
        "  uint tt = uTintType[b & 0xFFFF] & 0xFFu;\n" +
        "  if (tt != 0u) {\n" +
        "    uint pk;\n" +
        "    if ((uTintType[b & 0xFFFF] & 0x200u) != 0u) pk = (uTintType[b & 0xFFFF] >> 16u) & 0xFFFFu; else if (tt == 1u)      pk = uChunkTint[slot * 4u + 1u];\n" +
        "    else if (tt == 2u) pk = uChunkTint[slot * 4u];\n" +
        "    else if (tt == 3u) pk = uChunkTint[slot * 4u + 2u];\n" +
        "    else               pk = uChunkTint[slot * 4u + 3u];\n" +
        "    vec3 tintCol = vec3(float((pk >> 11) & 0x1Fu) / 31.0,\n" +
        "                        float((pk >> 5)  & 0x3Fu) / 63.0,\n" +
        "                        float( pk        & 0x1Fu) / 31.0);\n" +
        "    if (tt == 1u && (face == 0 || face == 1 || face == 4 || face == 5)) {\n" +
        "      float tf = smoothstep(0.7, 0.95, fract(hitPos).y);\n" +
        "      col *= mix(vec3(1.0), max(tintCol, vec3(0.0)), tf);\n" +
        "    } else {\n" +
        "      col *= max(tintCol, vec3(0.0));\n" +
        "    }\n" +
        "  }\n" +
        "  // Distance fog (vanilla flat mix, same curve as the DDA).\n" +
        "  float dist = length(hitPos - vec3(pc.uCamX, pc.uCamY, pc.uCamZ));\n" +
        "  if (lu.uL[1].w < 0.5) {\n" +
        "    float fog = clamp((dist - lu.uL[3].x) / max(lu.uL[3].y - lu.uL[3].x, 1.0), 0.0, 1.0);\n" +
        "    col = mix(col, fogColorFor(normalize(hitPos - vec3(pc.uCamX, pc.uCamY, pc.uCamZ))), fog * fog);\n" +
        "  }\n" +
        "  return col;\n" +
        "}\n" +
        "\n" +
        "// Vulkan gives no valid T for AABB candidates (by spec the app must\n" +
        "// verify them itself). Fetch the box bounds from the pool via the\n" +
        "// primitive index and slab-test the ray ourselves. The slab that\n" +
        "// produced tNear decides the hit face (0=WEST 1=EAST 2=DOWN 3=UP\n" +
        "// 4=NORTH 5=SOUTH; entry plane normal is -dir for the entry axis,\n" +
        "// matching the AtlasUVBuffer face order).\n" +
        "bool boxHit(vec3 o, vec3 d, vec3 bmin, vec3 bmax, out float tHit, out int face) {\n" +
        "  vec3 t0 = (bmin - o) / d;\n" +
        "  vec3 t1 = (bmax - o) / d;\n" +
        "  vec3 tmn = min(t0, t1);\n" +
        "  vec3 tmx = max(t0, t1);\n" +
        "  if (any(isnan(tmn)) || any(isnan(tmx))) return false;\n" +
        "  float tNear = max(max(tmn.x, tmn.y), tmn.z);\n" +
        "  float tFar = min(min(tmx.x, tmx.y), tmx.z);\n" +
        "  tHit = tNear;\n" +
        "  face = (tNear == tmn.y) ? ((d.y > 0.0) ? 2 : 3)\n" +
        "       : ((tNear == tmn.z) ? ((d.z > 0.0) ? 4 : 5)\n" +
        "                          : ((d.x > 0.0) ? 0 : 1));\n" +
        "  return tFar >= tNear && tFar >= 0.0;\n" +
        "}\n" +
        "\n";

    /** One ray per pixel: unproject NDC through the shared inverse
     *  view-projection (camera at origin convention, like the query path),
     *  then traceRayEXT. The payload is only the pixel; rchit/rmiss write the
     *  output image + prepass themselves. */
    private String rtRaygenSource() {
        return
            "#version 460\n" +
            "#extension GL_EXT_ray_tracing : require\n" +
            "layout(set = 0, binding = 1) uniform accelerationStructureEXT uTLAS;\n" +
            "layout(set = 0, binding = 2, std430) buffer Stats { uint uRays; uint uCands; uint uHits; uint uCenterDist; uint uDownDist; uint uCamX; uint uCamY; uint uCamZ; uint uPcTime; uint uPcX; uint uPcY; uint uPcZ; uint uDownCands; uint uDownT; uint uCenterBlock; uint uDownBlock; uint uCenterSlot; uint uDownSlot; uint uCenterHitY; uint uCenterCell; uint uDownHitY; uint uDownCell; uint uSpare; uint uSpare2; uint uCAirCount; uint uCVio; uint uCBminY; uint uCBmaxY; uint uCPrimW; uint uCSlotW; uint uCCellW; uint uCHitXW; uint uCHitZW; uint uSbFace; uint uSbHitX; uint uSbHitY; uint uSbHitZ; uint uSbOrigX; uint uSbOrigY; uint uSbOrigZ; uint uSbCell; uint uSbBlk; uint uSbCnt; uint uSbSlot; uint uRfT; uint uRfCell; uint uRfFace; uint uRfBlk; uint uRfSlot; uint uRfRtBlk; uint uRfOnFace; uint uRfBMinX; uint uRfBMinY; uint uRfBMinZ; uint uRfBMaxX; uint uRfBMaxY; uint uRfBMaxZ; uint uCenterPrim; uint uCenterFace; uint uRfInSlot; uint uRfPoolBase; uint uRfPoolCnt; } stats;\n" +
            "layout(push_constant) uniform PC { float uTime; float uCamX; float uCamY; float uCamZ; mat4 uInvVp; float uMaxDist; float uResX; float uResY; float uTestNoStats; float uTestNoSample; float uUseTexture; } pc;\n" +
            "layout(location = 0) rayPayloadEXT vec2 payload;\n" +
            "void main() {\n" +
            "  ivec2 p = ivec2(gl_LaunchIDEXT.xy);\n" +
            "  int psx = int(pc.uResX);\n" +
            "  int psy = int(pc.uResY);\n" +
            "  if (p.x >= psx || p.y >= psy) return;\n" +
            "  vec2 ndc = (vec2(p) + 0.5) / vec2(float(psx), float(psy)) * 2.0 - 1.0;\n" +
            "  vec4 h = pc.uInvVp * vec4(ndc, 1.0, 1.0);\n" +
            "  vec3 camPos = vec3(pc.uCamX, pc.uCamY, pc.uCamZ);\n" +
            "  vec3 dir = normalize(h.xyz / h.w);\n" +
            "  payload = vec2(p);\n" +
            "  if (pc.uTestNoStats < 0.5) atomicAdd(stats.uRays, 1);\n" +
            "  // Flag-free trace (no TerminateOnFirstHit): the driver tracks the\n" +
            "  // closest confirmed hit and runs the closest-hit stage once with\n" +
            "  // the nearest AABB. All instances are force-opaque, so no any-hit\n" +
            "  // shader and no per-candidate shader loop; the box test runs on\n" +
            "  // the RT core box units via the built-in AABB hit test.\n" +
            "  traceRayEXT(uTLAS, 0, 0xFF, 0, 0, 0, camPos, 0.001, dir, pc.uMaxDist, 0);\n" +
            "}\n";
    }

    /** Sky + prepass -1 for rays that hit nothing. */
    private String rtMissSource() {
        return
            "#version 460\n" +
            "#extension GL_EXT_ray_tracing : require\n" +
            "layout(set = 0, binding = 0, rgba8) uniform writeonly image2D uOut;\n" +
            "layout(set = 0, binding = 7, std430) writeonly buffer Prepass { float uPrepass[]; };\n" +
            "layout(push_constant) uniform PC { float uTime; float uCamX; float uCamY; float uCamZ; mat4 uInvVp; float uMaxDist; float uResX; float uResY; float uTestNoStats; float uTestNoSample; float uUseTexture; } pc;\n" +
            "layout(location = 0) rayPayloadInEXT vec2 payload;\n" +
            "void main() {\n" +
            "  ivec2 p = ivec2(payload);\n" +
            "  int psx = int(pc.uResX);\n" +
            "  int psy = int(pc.uResY);\n" +
            "  if (p.x >= psx || p.y >= psy) return;\n" +
            "  vec3 dir = gl_WorldRayDirectionEXT;\n" +
            "  vec3 sky = mix(vec3(0.35, 0.55, 0.9), vec3(0.9, 0.85, 0.7), pow(clamp(dir.y, 0.0, 1.0), 0.4));\n" +
            "  imageStore(uOut, p, vec4(sky, 1.0));\n" +
            "  uPrepass[p.y * psx + p.x] = -1.0;\n" +
            "}\n";
    }

    private VkShapeData shapeData;

    /** Provides the shared GL block-shape tables (AABB + triangle/cross lists)
     *  so per-section RT geometry can be built from the exact GL shapes. Null
     *  until VoxelRenderer has run BlockShapeData.initialize(). */
    public void setShapeData(VkShapeData d) {
        this.shapeData = d;
    }

    /** Runs ONCE per ray, on the hardware-confirmed NEAREST AABB hit. Reads
     *  the payload pixel, derives the entry face from the box pool, samples
     *  the block payload, and shades exactly like the query path. */
    private String rtChitSource() {
        return
            RT_GLSL_HIT_DECLS +
            RT_GLSL_HELPERS +
            "layout(location = 0) rayPayloadInEXT vec2 payload;\n" +
            "void main() {\n" +
            "  ivec2 p = ivec2(payload);\n" +
            "  int psx = int(pc.uResX);\n" +
            "  int psy = int(pc.uResY);\n" +
            "  uint slot = uint(gl_InstanceCustomIndexEXT);\n" +
            "  uint prim = uint(gl_GeometryIndexEXT);\n" +
            "  vec3 camPos = vec3(pc.uCamX, pc.uCamY, pc.uCamZ);\n" +
            "  vec3 dir = gl_WorldRayDirectionEXT;\n" +
            "  float t = gl_HitTEXT;\n" +
            "  vec3 hitPos = camPos + dir * t;\n" +
            "  int face = 3;\n" +
            "  vec4 bc = uSectionMeta[slot * 2u + 1u];\n" +
            "  uint boxBase = uint(bc.x);\n" +
            "  uint boxCount = uint(bc.y);\n" +
            "  if (prim < boxCount) {\n" +
            "    vec3 bmin = uBoxPool[(boxBase + prim) * 2u].xyz;\n" +
            "    vec3 bmax = uBoxPool[(boxBase + prim) * 2u + 1u].xyz;\n" +
            "    float tCheck = 0.0;\n" +
            "    // The hardware confirmed the hit; the slab test only derives the\n" +
            "    // entry FACE (no direct face info for AABBs). Same logic + face\n" +
            "    // numbering as the ray-query path.\n" +
            "    boxHit(camPos, dir, bmin, bmax, tCheck, face);\n" +
            "  }\n" +
            "  int block = 0;\n" +
            "  int cell = 0;\n" +
            "  if (pc.uTestNoSample >= 0.5) {\n" +
            "    // Isolation test: skip the per-hit uBlockData payload read.\n" +
            "    block = 1 + int(slot & 7u);\n" +
            "  } else {\n" +
            "    sampleBlock(slot, hitPos, dir, face, block, cell);\n" +
            "  }\n" +
            "  vec3 sky = skyColor(dir);\n" +
            "  vec3 col = sky;\n" +
            "  if (block != 0) col = shadeBlock(block, face, hitPos, dir, t, sky, slot);\n" +
            "  if (p.x < psx && p.y < psy) {\n" +
            "    imageStore(uOut, p, vec4(col, 1.0));\n" +
            "    uPrepass[p.y * psx + p.x] = t;\n" +
            "  }\n" +
            "  if (pc.uTestNoStats < 0.5) atomicAdd(stats.uHits, 1);\n" +
            "}\n";
    }

    /** Create the RT pipeline + SBT. Best-effort: on ANY failure rtTraceOk
     *  stays false and render() keeps using the ray-query compute dispatch
     *  (which is identical in output, just slower). */
    private void initTracePipeline(MemoryStack stack) {
        if (!core.rayTracingPipeline) {
            VoxelRMod.LOGGER.info("[VoxelR][vk] RT pipeline path unavailable (no VK_KHR_ray_tracing_pipeline); rtTrace=pipeline is ignored");
            return;
        }
        try {
            VkPhysicalDeviceRayTracingPipelinePropertiesKHR rtp =
                VkPhysicalDeviceRayTracingPipelinePropertiesKHR.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_TRACING_PIPELINE_PROPERTIES_KHR);
            VkPhysicalDeviceProperties2 p2 = VkPhysicalDeviceProperties2.calloc(stack)
                .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2);
            p2.pNext(rtp.address());
            VK11.vkGetPhysicalDeviceProperties2(core.getPhysicalDevice(), p2);
            long handleSize = rtp.shaderGroupHandleSize() > 0 ? rtp.shaderGroupHandleSize() : 32;
            long handleAlign = rtp.shaderGroupHandleAlignment() > 0 ? rtp.shaderGroupHandleAlignment() : 4;
            long baseAlign = rtp.shaderGroupBaseAlignment() > 0 ? rtp.shaderGroupBaseAlignment() : 64;
            // Each region's deviceAddress must be a multiple of baseAlign and
            // the stride a multiple of handleAlign: take the max, rounded up
            // to baseAlign (handles every vendor).
            long stride = Math.max(handleSize, baseAlign);
            stride = (stride + baseAlign - 1) / baseAlign * baseAlign;
            rtSbtHandleSize = handleSize;
            rtSbtStride = (int) stride;

            rtRaygenModule = compileModule(stack, rtRaygenSource(),
                Shaderc.shaderc_glsl_raygen_shader, "voxelr_rtgen.rgen");
            rtMissModule = compileModule(stack, rtMissSource(),
                Shaderc.shaderc_glsl_miss_shader, "voxelr_rmiss.rmiss");
            rtChitModule = compileModule(stack, rtChitSource(),
                Shaderc.shaderc_glsl_closesthit_shader, "voxelr_rchit.rchit");
            if (rtRaygenModule == VK_NULL_HANDLE || rtMissModule == VK_NULL_HANDLE || rtChitModule == VK_NULL_HANDLE) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] RT pipeline shader compile failed; staying on ray-query path");
                return;
            }

            VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(3, stack);
            stages.get(0)
                .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                .stage(VK_SHADER_STAGE_RAYGEN_BIT_KHR)
                .module(rtRaygenModule)
                .pName(stack.UTF8("main"));
            stages.get(1)
                .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                .stage(VK_SHADER_STAGE_MISS_BIT_KHR)
                .module(rtMissModule)
                .pName(stack.UTF8("main"));
            stages.get(2)
                .sType(VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                .stage(VK_SHADER_STAGE_CLOSEST_HIT_BIT_KHR)
                .module(rtChitModule)
                .pName(stack.UTF8("main"));

            VkRayTracingShaderGroupCreateInfoKHR.Buffer groups = VkRayTracingShaderGroupCreateInfoKHR.calloc(3, stack);
            groups.get(0)
                .sType(VK_STRUCTURE_TYPE_RAY_TRACING_SHADER_GROUP_CREATE_INFO_KHR)
                .type(VK_RAY_TRACING_SHADER_GROUP_TYPE_GENERAL_KHR)
                .generalShader(0)
                .closestHitShader(VK_SHADER_UNUSED_KHR)
                .anyHitShader(VK_SHADER_UNUSED_KHR)
                .intersectionShader(VK_SHADER_UNUSED_KHR);
            groups.get(1)
                .sType(VK_STRUCTURE_TYPE_RAY_TRACING_SHADER_GROUP_CREATE_INFO_KHR)
                .type(VK_RAY_TRACING_SHADER_GROUP_TYPE_GENERAL_KHR)
                .generalShader(1)
                .closestHitShader(VK_SHADER_UNUSED_KHR)
                .anyHitShader(VK_SHADER_UNUSED_KHR)
                .intersectionShader(VK_SHADER_UNUSED_KHR);
            // Procedural hit group for the AABB BLASes; no intersection shader
            // -> the hardware's built-in AABB test + nearest-hit tracking runs.
            groups.get(2)
                .sType(VK_STRUCTURE_TYPE_RAY_TRACING_SHADER_GROUP_CREATE_INFO_KHR)
                .type(VK_RAY_TRACING_SHADER_GROUP_TYPE_PROCEDURAL_HIT_GROUP_KHR)
                .generalShader(VK_SHADER_UNUSED_KHR)
                .closestHitShader(2)
                .anyHitShader(VK_SHADER_UNUSED_KHR)
                .intersectionShader(VK_SHADER_UNUSED_KHR);

            VkRayTracingPipelineCreateInfoKHR.Buffer rpci = VkRayTracingPipelineCreateInfoKHR.calloc(1, stack);
            // stageCount/groupCount are derived from pStages/pGroups in LWJGL.
            rpci.get(0)
                .sType(VK_STRUCTURE_TYPE_RAY_TRACING_PIPELINE_CREATE_INFO_KHR)
                .pStages(stages)
                .pGroups(groups)
                .maxPipelineRayRecursionDepth(1)
                .layout(pipelineLayout);
            LongBuffer pPipe = stack.mallocLong(1);
            int err = vkCreateRayTracingPipelinesKHR(core.getDevice(), VK_NULL_HANDLE, VK_NULL_HANDLE, rpci, null, pPipe);
            if (err != VK_SUCCESS) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] vkCreateRayTracingPipelinesKHR failed ({}); staying on ray-query path", err);
                return;
            }
            rtPipeline = pPipe.get(0);

            // Shader group handles into the SBT: raygen, miss, hit (in group
            // order), one per region, regionStride apart.
            ByteBuffer handles = memAlloc((int) (3 * rtSbtHandleSize));
            err = vkGetRayTracingShaderGroupHandlesKHR(core.getDevice(), rtPipeline, 0, 3, handles);
            if (err != VK_SUCCESS) {
                memFree(handles);
                VoxelRMod.LOGGER.warn("[VoxelR][vk] vkGetRayTracingShaderGroupHandlesKHR failed ({}); staying on ray-query path", err);
                return;
            }
            long sbtBytes = 3L * rtSbtStride;
            long[] bm = createMappedBuffer(sbtBytes,
                VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT | VK_BUFFER_USAGE_SHADER_BINDING_TABLE_BIT_KHR,
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            if (bm == null) {
                memFree(handles);
                VoxelRMod.LOGGER.warn("[VoxelR][vk] SBT buffer alloc failed; staying on ray-query path");
                return;
            }
            rtSbtBuffer = bm[0];
            rtSbtMemory = bm[1];
            MemoryUtil.memCopy(memAddress(handles), bm[2], rtSbtHandleSize);
            MemoryUtil.memCopy(memAddress(handles) + rtSbtHandleSize, bm[2] + rtSbtStride, rtSbtHandleSize);
            MemoryUtil.memCopy(memAddress(handles) + 2 * rtSbtHandleSize, bm[2] + 2L * rtSbtStride, rtSbtHandleSize);
            memFree(handles);
            rtSbtDeviceAddress = getBufferDeviceAddress(rtSbtBuffer);
            rtTraceOk = true;
            VoxelRMod.LOGGER.info("[VoxelR][vk] RT pipeline up: hardware nearest-hit, SBT handleSize={} stride={}",
                rtSbtHandleSize, rtSbtStride);
        } catch (Throwable t) {
            rtTraceOk = false;
            VoxelRMod.LOGGER.warn("[VoxelR][vk] RT pipeline init failed; staying on ray-query path: {}", t.toString());
        }
    }

    private static long pack(int cx, int cy, int cz) {
        return ((long) (cx & 0x3FFFFF) << 42) | ((long) (cy & 0xFFFFF) << 22) | (long) (cz & 0x3FFFFF);
    }

    private void fail(String what, int err) {
        VoxelRMod.LOGGER.warn("[VoxelR][vk] {} failed: {}", what, err);
        failed = true;
    }
}

package net.balancinglight.voxelr.vk;

import net.balancinglight.voxelr.VoxelRMod;
import net.balancinglight.voxelr.core.render.shader.ShaderProgram;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.ARBDirectStateAccess;
import org.lwjgl.opengl.EXTMemoryObject;
import org.lwjgl.opengl.EXTMemoryObjectWin32;
import org.lwjgl.opengl.GL11;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.KHRExternalMemory;
import org.lwjgl.vulkan.KHRExternalMemoryWin32;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkExportMemoryAllocateInfo;
import org.lwjgl.vulkan.VkExternalMemoryImageCreateInfo;
import org.lwjgl.vulkan.VkExtent3D;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryDedicatedAllocateInfo;
import org.lwjgl.vulkan.VkMemoryGetWin32HandleInfoKHR;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.opengl.GL11.GL_BACK;
import static org.lwjgl.opengl.GL11.GL_DEPTH_TEST;
import static org.lwjgl.opengl.GL11.GL_EXTENSIONS;
import static org.lwjgl.opengl.GL11.GL_NO_ERROR;
import static org.lwjgl.opengl.GL11.GL_RGBA;
import static org.lwjgl.opengl.GL11.GL_TEXTURE_WIDTH;
import static org.lwjgl.opengl.GL11.GL_UNSIGNED_BYTE;
import static org.lwjgl.opengl.GL11.glGetError;
import static org.lwjgl.opengl.GL11.glGetTexImage;
import static org.lwjgl.opengl.GL11.glGetTexLevelParameteriv;
import static org.lwjgl.opengl.GL11.glGetTexParameteriv;
import static org.lwjgl.opengl.GL15.glBindBuffer;
import static org.lwjgl.opengl.GL15.glDeleteBuffers;
import static org.lwjgl.opengl.GL15.glGenBuffers;
import static org.lwjgl.opengl.GL15.GL_BUFFER_SIZE;
import static org.lwjgl.opengl.GL15.glGetBufferParameteriv;
import static org.lwjgl.opengl.GL21.GL_PIXEL_UNPACK_BUFFER;
import static org.lwjgl.opengl.GL30.GL_MAP_READ_BIT;
import static org.lwjgl.opengl.GL30.glMapBufferRange;
import static org.lwjgl.opengl.GL30.glUnmapBuffer;
import static org.lwjgl.opengl.GL11.GL_LEQUAL;
import static org.lwjgl.opengl.GL11.GL_BLEND;
import static org.lwjgl.opengl.GL11.glIsEnabled;
import static org.lwjgl.opengl.GL11.GL_LINEAR;
import static org.lwjgl.opengl.GL11.GL_NEAREST;
import static org.lwjgl.opengl.GL11.GL_RGBA8;
import static org.lwjgl.opengl.GL11.GL_TEXTURE_2D;
import static org.lwjgl.opengl.GL11.GL_TEXTURE_MAG_FILTER;
import static org.lwjgl.opengl.GL11.GL_TEXTURE_MIN_FILTER;
import static org.lwjgl.opengl.GL11.GL_TEXTURE_WRAP_S;
import static org.lwjgl.opengl.GL11.GL_TEXTURE_WRAP_T;
import static org.lwjgl.opengl.GL11.GL_TRIANGLE_STRIP;
import static org.lwjgl.opengl.GL11.glBindTexture;
import static org.lwjgl.opengl.GL11.glDisable;
import static org.lwjgl.opengl.GL11.glDrawArrays;
import static org.lwjgl.opengl.GL11.glEnable;
import static org.lwjgl.opengl.GL11.glGenTextures;
import static org.lwjgl.opengl.GL11.glGetIntegerv;
import static org.lwjgl.opengl.GL11.glTexParameteri;
import static org.lwjgl.opengl.GL13.glActiveTexture;
import static org.lwjgl.opengl.GL13.GL_TEXTURE0;
import static org.lwjgl.opengl.GL30.glBindVertexArray;
import static org.lwjgl.opengl.GL30.glGenVertexArrays;
import static org.lwjgl.opengl.GL30.glDeleteVertexArrays;
import static org.lwjgl.opengl.GL30.glGetStringi;
import static org.lwjgl.opengl.GL30.GL_CLAMP_TO_EDGE;
import static org.lwjgl.opengl.GL30.GL_NUM_EXTENSIONS;
import static org.lwjgl.opengl.GL33.GL_ALWAYS;
import static org.lwjgl.opengl.GL33.glDepthFunc;
import static org.lwjgl.vulkan.KHRExternalMemory.VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO_KHR;
import static org.lwjgl.vulkan.KHRExternalMemory.VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO_KHR;
import static org.lwjgl.vulkan.KHRExternalMemoryWin32.VK_STRUCTURE_TYPE_MEMORY_GET_WIN32_HANDLE_INFO_KHR;
import static org.lwjgl.vulkan.VK11.VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT;
import static org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_ASPECT_COLOR_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_TILING_OPTIMAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_TYPE_2D;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_STORAGE_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_VIEW_TYPE_2D;
import static org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
import static org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
import static org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT;
import static org.lwjgl.vulkan.VK10.VK_NULL_HANDLE;
import static org.lwjgl.vulkan.VK10.VK_SAMPLE_COUNT_1_BIT;
import static org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_COMPUTE_BIT;
import static org.lwjgl.vulkan.VK10.VK_SHARING_MODE_EXCLUSIVE;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_SUCCESS;
import static org.lwjgl.vulkan.VK10.vkAllocateDescriptorSets;
import static org.lwjgl.vulkan.VK10.vkAllocateMemory;
import static org.lwjgl.vulkan.VK10.vkBeginCommandBuffer;
import static org.lwjgl.vulkan.VK10.vkBindBufferMemory;
import static org.lwjgl.vulkan.VK10.vkBindImageMemory;
import static org.lwjgl.vulkan.VK10.vkCmdBindDescriptorSets;
import static org.lwjgl.vulkan.VK10.vkCmdBindPipeline;
import static org.lwjgl.vulkan.VK10.vkCmdCopyImageToBuffer;
import static org.lwjgl.vulkan.VK10.vkCmdDispatch;
import static org.lwjgl.vulkan.VK10.vkCmdPushConstants;
import static org.lwjgl.vulkan.VK10.vkCreateBuffer;
import static org.lwjgl.vulkan.VK10.vkCreateComputePipelines;
import static org.lwjgl.vulkan.VK10.vkCreateDescriptorPool;
import static org.lwjgl.vulkan.VK10.vkCreateDescriptorSetLayout;
import static org.lwjgl.vulkan.VK10.vkCreateImage;
import static org.lwjgl.vulkan.VK10.vkCreateImageView;
import static org.lwjgl.vulkan.VK10.vkCreatePipelineLayout;
import static org.lwjgl.vulkan.VK10.vkCreateShaderModule;
import static org.lwjgl.vulkan.VK10.vkDestroyBuffer;
import static org.lwjgl.vulkan.VK10.vkDestroyDescriptorPool;
import static org.lwjgl.vulkan.VK10.vkDestroyDescriptorSetLayout;
import static org.lwjgl.vulkan.VK10.vkDestroyImage;
import static org.lwjgl.vulkan.VK10.vkDestroyImageView;
import static org.lwjgl.vulkan.VK10.vkDestroyPipeline;
import static org.lwjgl.vulkan.VK10.vkDestroyPipelineLayout;
import static org.lwjgl.vulkan.VK10.vkDestroyShaderModule;
import static org.lwjgl.vulkan.VK10.vkEndCommandBuffer;
import static org.lwjgl.vulkan.VK10.vkFreeMemory;
import static org.lwjgl.vulkan.VK10.vkGetBufferMemoryRequirements;
import static org.lwjgl.vulkan.VK10.vkGetImageMemoryRequirements;
import static org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceMemoryProperties;
import static org.lwjgl.vulkan.VK10.vkMapMemory;
import static org.lwjgl.vulkan.VK10.vkUnmapMemory;
import static org.lwjgl.vulkan.VK10.vkUpdateDescriptorSets;
import static org.lwjgl.vulkan.VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.system.MemoryUtil.memAlloc;
import static org.lwjgl.system.MemoryUtil.memFree;

/**
 * P0 interop proof: a VkImage written by a shaderc-compiled compute shader,
 * exported as an opaque Win32 handle, imported into GL via
 * GL_EXT_memory_object_win32 (glImportMemoryWin32HandleEXT) and drawn as a
 * corner overlay quad each frame. If the quad animates, Vulkan is writing
 * memory the GL pipeline reads — the bridge P1's RT renderer will use.
 *
 * Deliberately one-shot and self-contained: any failure logs and disables
 * itself (null instance); never throws into the render path.
 */
public final class VkInteropTest {

    private int imgW = 512, imgH = 512;

    public int getWidth()  { return imgW; }
    public int getHeight() { return imgH; }

    private final VulkanCore core;
    private boolean failed;

    // Vulkan objects
    private long image = VK_NULL_HANDLE;
    private long memory = VK_NULL_HANDLE;
    private long imageView = VK_NULL_HANDLE;
    private long descSetLayout = VK_NULL_HANDLE;
    private long descPool = VK_NULL_HANDLE;
    private long descSet = VK_NULL_HANDLE;
    private long pipelineLayout = VK_NULL_HANDLE;
    private long pipeline = VK_NULL_HANDLE;
    private long shaderModule = VK_NULL_HANDLE;
    private long exportedHandle; // HANDLE (opaque win32)
    private long allocSizeBytes;
    private final ByteBuffer pushConsts = memAlloc(8).order(ByteOrder.nativeOrder());

    // Readback probe: copies a corner of the image back to host memory so we
    // can log actual pixel values (tells Vulkan-wrote vs GL-reads-differ).
    private static final int READBACK_SIZE = 16;
    private long readbackBuffer = VK_NULL_HANDLE;
    private long readbackMemory = VK_NULL_HANDLE;
    private boolean readbackLogged = false;

    // GL objects
    private int glTexture = 0;
    private int glMemObject = 0;
    private int glPbo = 0;
    private int overlayVao = 0;
    private ShaderProgram overlayShader;

    // Per-frame cross-API timing (Vulkan->GL), read by the RT profiler.
    private long lastSubmitNanos;   // trace submitAndWait (in dispatchPattern)
    private long lastPresentNanos;  // GL overlay draw of the imported image

    public long getLastSubmitNanos() { return lastSubmitNanos; }
    public long getLastPresentNanos() { return lastPresentNanos; }

    private VkInteropTest(VulkanCore core) { this.core = core; }

    /** Plug-in that records work into the bridge's per-frame command buffer
     *  (called between vkBeginCommandBuffer and vkEndCommandBuffer). The RT
     *  scene uses this to trace into the interop image before the overlay
     *  quad draws it. */
    public interface FrameSource {
        void render(long cmd, VkCommandBuffer cb);
        /** Called after the frame's submit completes (host-visible readbacks). */
        default void postFrame() {}
    }

    private FrameSource frameSource;

    public void setFrameSource(FrameSource fs) { this.frameSource = fs; }

    /** Fullscreen overlay: the imported image covers the whole screen (RT
     *  cores become the renderer instead of a corner debug quad). */
    private boolean overlayFullscreen = false;

    public void setOverlayFullscreen(boolean b) { overlayFullscreen = b; }

    public long getImage()     { return image; }
    public long getImageView() { return imageView; }

    /** Create + init; returns null (and logs) on any failure. */
    public static VkInteropTest tryCreate(int w, int h) {
        VulkanCore core = VulkanCore.get();
        if (core == null) return null;
        VkInteropTest t = new VkInteropTest(core);
        t.imgW = Math.max(16, w);
        t.imgH = Math.max(16, h);
        try {
            if (!t.init()) return null;
        } catch (Throwable e) {
            t.failed = true;
            VoxelRMod.LOGGER.warn("[VoxelR][vk] Interop test failed to init: {}", e.toString());
            t.destroy();
            return null;
        }
        VoxelRMod.LOGGER.info("[VoxelR][vk] Interop bridge up: VkImage {}x{} RGBA8 -> GL texture {} (opaque win32 handle 0x{})",
            t.imgW, t.imgH, t.glTexture, Long.toHexString(t.exportedHandle));
        return t;
    }

    public static VkInteropTest tryCreate() { return tryCreate(512, 512); }

    private boolean init() {
        // ---- GL extension gate (core-profile safe: glGetStringi, not
        //      glGetString(GL_EXTENSIONS), which is null in a 3.2+ core ctx) ----
        if (!hasGlExtension("GL_EXT_memory_object") || !hasGlExtension("GL_EXT_memory_object_win32")) {
            VoxelRMod.LOGGER.warn("[VoxelR][vk] GL_EXT_memory_object(_win32) missing; interop test disabled");
            return false;
        }

        try (MemoryStack stack = stackPush()) {
            // ---- Window-sized VkImage + device-local memory + view ----
            VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.calloc(stack);
            vkGetPhysicalDeviceMemoryProperties(core.getPhysicalDevice(), memProps);
            if (!createGlImageNow(stack, memProps)) return false;

            // ---- Descriptor set: one storage image ----
            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(1, stack)
                .binding(0)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .descriptorCount(1)
                .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            VkDescriptorSetLayoutCreateInfo dslci = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
                .pBindings(bindings);
            LongBuffer pLayout = stack.mallocLong(1);
            int err = vkCreateDescriptorSetLayout(core.getDevice(), dslci, null, pLayout);
            if (err != VK_SUCCESS) return fail("vkCreateDescriptorSetLayout", err);
            descSetLayout = pLayout.get(0);

            VkDescriptorPoolSize.Buffer poolSize = VkDescriptorPoolSize.calloc(1, stack)
                .type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .descriptorCount(1);
            VkDescriptorPoolCreateInfo dpci = VkDescriptorPoolCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
                .maxSets(1)
                .pPoolSizes(poolSize);
            LongBuffer pPool = stack.mallocLong(1);
            err = vkCreateDescriptorPool(core.getDevice(), dpci, null, pPool);
            if (err != VK_SUCCESS) return fail("vkCreateDescriptorPool", err);
            descPool = pPool.get(0);

            VkDescriptorSetAllocateInfo dsai = VkDescriptorSetAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                .descriptorPool(descPool)
                .pSetLayouts(pLayout);
            err = vkAllocateDescriptorSets(core.getDevice(), dsai, pPool);
            if (err != VK_SUCCESS) return fail("vkAllocateDescriptorSets", err);
            descSet = pPool.get(0);

            VkDescriptorImageInfo.Buffer dii = VkDescriptorImageInfo.calloc(1, stack)
                .sampler(0)
                .imageView(imageView)
                .imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(1, stack)
                .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                .dstSet(descSet)
                .dstBinding(0)
                .dstArrayElement(0)
                .descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .pImageInfo(dii);
            vkUpdateDescriptorSets(core.getDevice(), writes, null);

            // ---- Pipeline layout + compute pipeline (shaderc-compiled) ----
            VkPushConstantRange.Buffer pcr = VkPushConstantRange.calloc(1, stack)
                .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
                .offset(0)
                .size(8);
            VkPipelineLayoutCreateInfo plci = VkPipelineLayoutCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                .pSetLayouts(pLayout)
                .pPushConstantRanges(pcr);
            LongBuffer pPl = stack.mallocLong(1);
            err = vkCreatePipelineLayout(core.getDevice(), plci, null, pPl);
            if (err != VK_SUCCESS) return fail("vkCreatePipelineLayout", err);
            pipelineLayout = pPl.get(0);

            long module = compileComputeModule(stack);
            if (module == VK_NULL_HANDLE) return false;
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
            if (err != VK_SUCCESS) return fail("vkCreateComputePipelines", err);
            pipeline = pPipe.get(0);

            // ---- Readback buffer (host-visible) ----
            VkBufferCreateInfo rbci = VkBufferCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                .size(READBACK_SIZE * READBACK_SIZE * 4L)
                .usage(VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            LongBuffer pBuf = stack.mallocLong(1);
            err = vkCreateBuffer(core.getDevice(), rbci, null, pBuf);
            if (err != VK_SUCCESS) return fail("vkCreateBuffer(readback)", err);
            readbackBuffer = pBuf.get(0);
            VkMemoryRequirements breqs = VkMemoryRequirements.calloc(stack);
            vkGetBufferMemoryRequirements(core.getDevice(), readbackBuffer, breqs);
            int hostType = -1;
            for (int i = 0; i < memProps.memoryTypeCount(); i++) {
                if ((breqs.memoryTypeBits() & (1 << i)) != 0 &&
                    (memProps.memoryTypes().get(i).propertyFlags() &
                     (VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)) ==
                    (VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)) {
                    hostType = i;
                    break;
                }
            }
            if (hostType < 0) return fail("no host-visible memory type for readback", -1);
            VkMemoryAllocateInfo rbai = VkMemoryAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                .allocationSize(breqs.size())
                .memoryTypeIndex(hostType);
            LongBuffer pMem2 = stack.mallocLong(1);
            err = vkAllocateMemory(core.getDevice(), rbai, null, pMem2);
            if (err != VK_SUCCESS) return fail("vkAllocateMemory(readback)", err);
            readbackMemory = pMem2.get(0);
            err = vkBindBufferMemory(core.getDevice(), readbackBuffer, readbackMemory, 0);
            if (err != VK_SUCCESS) return fail("vkBindBufferMemory(readback)", err);
        }

        // ---- GL import ----
        if (!importGlNow()) return false;

        // ---- Overlay quad ----
        try {
            overlayShader = new ShaderProgram("interop_overlay");
            overlayShader.link("voxelr:shaders/program/interop_overlay.vert", "voxelr:shaders/program/interop_overlay.frag");
            overlayShader.use();
            overlayShader.setUniform1i("u_Tex", 0);
            overlayShader.stop();
            overlayVao = glGenVertexArrays();
        } catch (Throwable t) {
            VoxelRMod.LOGGER.warn("[VoxelR][vk] Overlay shader failed: {}", t.toString());
            return false;
        }
        return true;
    }

    /** Re-create the exportable VkImage + device memory + view at the current
     *  imgW/imgH. Callers must rewrite the descriptor set afterwards
     *  (rewriteDescSet), since binding 0 references the image view. */
    private boolean createGlImageNow(MemoryStack stack, VkPhysicalDeviceMemoryProperties memProps) {
        // ---- VkImage ----
        VkExtent3D extent = VkExtent3D.calloc(stack).width(imgW).height(imgH).depth(1);
        VkExternalMemoryImageCreateInfo extImgInfo = VkExternalMemoryImageCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO_KHR)
            .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
        VkImageCreateInfo ici = VkImageCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
            // Required for GL alias: EXT_external_objects mandates the
            // mutable format bit for images that back GL textures.
            .flags(VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT)
            .imageType(VK_IMAGE_TYPE_2D)
            .format(VK_FORMAT_R8G8B8A8_UNORM)
            .extent(extent)
            .mipLevels(1)
            .arrayLayers(1)
            .samples(VK_SAMPLE_COUNT_1_BIT)
            .tiling(VK_IMAGE_TILING_OPTIMAL)
            .usage(VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
            .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
        ici.pNext(extImgInfo.address());
        LongBuffer pImage = stack.mallocLong(1);
        int err = vkCreateImage(core.getDevice(), ici, null, pImage);
        if (err != VK_SUCCESS) return fail("vkCreateImage", err);
        image = pImage.get(0);

        // ---- Device-local memory + export ----
        VkMemoryRequirements reqs = VkMemoryRequirements.calloc(stack);
        vkGetImageMemoryRequirements(core.getDevice(), image, reqs);
        // Exact requirement. NVIDIA's GL import derives the imported
        // memory object's size from the underlying allocation; binding
        // storage larger than that (we tried 8x headroom) fails with
        // GL_INVALID_VALUE at glBufferStorageMemEXT.
        long rawSize = reqs.size();
        allocSizeBytes = rawSize;
        VoxelRMod.LOGGER.info("[VoxelR][vk] image memory req {} B, allocating {} B", rawSize, allocSizeBytes);
        int memType = -1;
        int typeBits = (int) reqs.memoryTypeBits();
        for (int i = 0; i < memProps.memoryTypeCount(); i++) {
            if ((typeBits & (1 << i)) != 0 &&
                (memProps.memoryTypes().get(i).propertyFlags() & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0) {
                memType = i;
                break;
            }
        }
        if (memType < 0) return fail("no device-local memory type for image", -1);

        VkExportMemoryAllocateInfo exportInfo = VkExportMemoryAllocateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO_KHR)
            .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
        // NVIDIA's GL import path rejects non-dedicated allocations
        // (GL_INVALID_VALUE on first bind), so make the block a
        // dedicated allocation for the image.
        VkMemoryDedicatedAllocateInfo dedicatedInfo = VkMemoryDedicatedAllocateInfo.calloc(stack)
            .sType(VK11.VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO)
            .image(image);
        dedicatedInfo.pNext(exportInfo.address());
        VkMemoryAllocateInfo mai = VkMemoryAllocateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
            .allocationSize(allocSizeBytes)
            .memoryTypeIndex(memType);
        mai.pNext(dedicatedInfo.address());
        LongBuffer pMem = stack.mallocLong(1);
        err = vkAllocateMemory(core.getDevice(), mai, null, pMem);
        if (err != VK_SUCCESS) return fail("vkAllocateMemory", err);
        memory = pMem.get(0);
        err = vkBindImageMemory(core.getDevice(), image, memory, 0);
        if (err != VK_SUCCESS) return fail("vkBindImageMemory", err);

        // ---- Export the Win32 handle ----
        VkMemoryGetWin32HandleInfoKHR getInfo = VkMemoryGetWin32HandleInfoKHR.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_MEMORY_GET_WIN32_HANDLE_INFO_KHR)
            .memory(memory)
            .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
        PointerBuffer pHandle = stack.callocPointer(1);
        err = KHRExternalMemoryWin32.vkGetMemoryWin32HandleKHR(core.getDevice(), getInfo, pHandle);
        if (err != VK_SUCCESS) return fail("vkGetMemoryWin32HandleKHR", err);
        exportedHandle = pHandle.get(0);

        // ---- Image view ----
        VkImageViewCreateInfo ivci = VkImageViewCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
            .image(image)
            .viewType(VK_IMAGE_VIEW_TYPE_2D)
            .format(VK_FORMAT_R8G8B8A8_UNORM)
            .subresourceRange(it -> it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1));
        LongBuffer pView = stack.mallocLong(1);
        err = vkCreateImageView(core.getDevice(), ivci, null, pView);
        if (err != VK_SUCCESS) return fail("vkCreateImageView", err);
        imageView = pView.get(0);
        return true;
    }

    /** Import the exported memory into GL (memory object, texture, PBO). */
    private boolean importGlNow() {
        try (MemoryStack stack = stackPush()) {
            glMemObject = EXTMemoryObject.glCreateMemoryObjectsEXT();
            if (glMemObject == 0) return fail("glCreateMemoryObjectsEXT", -1);
            // The handle comes from a dedicated Vulkan allocation; the EXT
            // spec requires the flag to be set BEFORE import (it becomes
            // immutable at import time). NVIDIA rejects the object at bind
            // time if the flag doesn't match the allocation's actual type.
            EXTMemoryObject.glMemoryObjectParameteriEXT(
                glMemObject, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, GL11.GL_TRUE);
            int eFlag = GL11.glGetError();
            if (eFlag != GL_NO_ERROR) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] glMemoryObjectParameterivEXT(DEDICATED) error: 0x{}", Integer.toHexString(eFlag));
            }
            EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(
                glMemObject, allocSizeBytes,
                EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, exportedHandle);
            int eImport = GL11.glGetError();
            if (eImport != GL_NO_ERROR) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] glImportMemoryWin32HandleEXT error: 0x{}", Integer.toHexString(eImport));
                return false;
            }
            VoxelRMod.LOGGER.info("[VoxelR][vk] glIsMemoryObjectEXT: {} dedicated={}",
                EXTMemoryObject.glIsMemoryObjectEXT(glMemObject),
                EXTMemoryObject.glGetMemoryObjectParameteriEXT(glMemObject, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT));

            // ---- Texture: DSA path only. Empirically, this NVIDIA driver
            //      rejects the non-DSA glTexStorageMem2DEXT entry point with
            //      GL_INVALID_VALUE while the DSA variants bind fine; every
            //      working reference (nvpro gl_vk_simple_interop, SoftGLRender,
            //      Scatter) uses glTextureStorageMem2DEXT / glNamedBufferStorageMemEXT.
            glTexture = ARBDirectStateAccess.glCreateTextures(GL_TEXTURE_2D);
            ARBDirectStateAccess.glTextureParameteri(glTexture, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            ARBDirectStateAccess.glTextureParameteri(glTexture, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            ARBDirectStateAccess.glTextureParameteri(glTexture, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            ARBDirectStateAccess.glTextureParameteri(glTexture, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            ARBDirectStateAccess.glTextureParameteri(glTexture, EXTMemoryObject.GL_TEXTURE_TILING_EXT, EXTMemoryObject.GL_OPTIMAL_TILING_EXT);
            int eParam = GL11.glGetError();
            if (eParam != GL_NO_ERROR) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] DSA texture params error: 0x{}", Integer.toHexString(eParam));
                return false;
            }
            IntBuffer tilingBuf = stack.mallocInt(1);
            ARBDirectStateAccess.glGetTextureParameteriv(glTexture, EXTMemoryObject.GL_TEXTURE_TILING_EXT, tilingBuf);
            VoxelRMod.LOGGER.info("[VoxelR][vk] texture tiling = 0x{} (OPTIMAL=0x{}, LINEAR=0x{})",
                Integer.toHexString(tilingBuf.get(0)),
                Integer.toHexString(EXTMemoryObject.GL_OPTIMAL_TILING_EXT),
                Integer.toHexString(EXTMemoryObject.GL_LINEAR_TILING_EXT));

            EXTMemoryObject.glTextureStorageMem2DEXT(glTexture, 1, GL_RGBA8, imgW, imgH, glMemObject, 0);
            int eTex = GL11.glGetError();
            if (eTex != GL_NO_ERROR) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] DSA glTextureStorageMem2DEXT(OPTIMAL) error: 0x{}", Integer.toHexString(eTex));
                // Fallback: if the driver refuses OPTIMAL over imported
                // memory, try LINEAR (data layout may then mismatch the
                // OPTIMAL-tiled VkImage, but the bind proves the bridge).
                ARBDirectStateAccess.glTextureParameteri(glTexture, EXTMemoryObject.GL_TEXTURE_TILING_EXT, EXTMemoryObject.GL_LINEAR_TILING_EXT);
                GL11.glGetError();
                EXTMemoryObject.glTextureStorageMem2DEXT(glTexture, 1, GL_RGBA8, imgW, imgH, glMemObject, 0);
                int eTex2 = GL11.glGetError();
                if (eTex2 != GL_NO_ERROR) {
                    VoxelRMod.LOGGER.warn("[VoxelR][vk] DSA glTextureStorageMem2DEXT(LINEAR) also failed: 0x{}", Integer.toHexString(eTex2));
                    return false;
                }
                VoxelRMod.LOGGER.info("[VoxelR][vk] DSA glTextureStorageMem2DEXT succeeded with LINEAR tiling (layout may mismatch)");
            } else {
                VoxelRMod.LOGGER.info("[VoxelR][vk] DSA glTextureStorageMem2DEXT OK (OPTIMAL tiling)");
            }
            IntBuffer widthBuf = stack.mallocInt(1);
            ARBDirectStateAccess.glGetTextureLevelParameteriv(glTexture, 0, GL_TEXTURE_WIDTH, widthBuf);
            VoxelRMod.LOGGER.info("[VoxelR][vk] texture storage bound: level0 width={}", widthBuf.get(0));

            // ---- PBO over the same imported memory (DSA entry point) ----
            glPbo = ARBDirectStateAccess.glCreateBuffers();
            EXTMemoryObject.glNamedBufferStorageMemEXT(glPbo, allocSizeBytes, glMemObject, 0);
            int ePbo = GL11.glGetError();
            if (ePbo != GL_NO_ERROR) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] glNamedBufferStorageMemEXT error: 0x{}", Integer.toHexString(ePbo));
                return false;
            }
            VoxelRMod.LOGGER.info("[VoxelR][vk] PBO {} bound to imported memory ({} B)", glPbo, allocSizeBytes);
            return true;
        } catch (Throwable t) {
            VoxelRMod.LOGGER.warn("[VoxelR][vk] GL import of Vulkan memory failed: {}", t.toString());
            return false;
        }
    }

    /** Rewrite descSet binding 0 to the (possibly recreated) image view. */
    private void rewriteDescSet() {
        if (descSet == VK_NULL_HANDLE || imageView == VK_NULL_HANDLE) return;
        try (MemoryStack stack = stackPush()) {
            VkDescriptorImageInfo.Buffer dii = VkDescriptorImageInfo.calloc(1, stack)
                .sampler(0)
                .imageView(imageView)
                .imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(1, stack)
                .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                .dstSet(descSet)
                .dstBinding(0)
                .dstArrayElement(0)
                .descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .pImageInfo(dii);
            vkUpdateDescriptorSets(core.getDevice(), writes, null);
        }
    }

    /** Grow/shrink the interop target. Destroys and recreates the VkImage,
     *  its memory + view and the GL texture/PBO, then rewrites the pattern
     *  pipeline's descriptor set for the new view. */
    public synchronized boolean resize(int w, int h) {
        if (failed || w < 16 || h < 16) return false;
        if (w == imgW && h == imgH) return true;
        destroyImageResources();
        imgW = w;
        imgH = h;
        try (MemoryStack stack = stackPush()) {
            VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.calloc(stack);
            vkGetPhysicalDeviceMemoryProperties(core.getPhysicalDevice(), memProps);
            if (!createGlImageNow(stack, memProps)) { failed = true; return false; }
        }
        if (!importGlNow()) { failed = true; return false; }
        rewriteDescSet();
        VoxelRMod.LOGGER.info("[VoxelR][vk] interop resized: VkImage {}x{} -> GL texture {}", imgW, imgH, glTexture);
        return true;
    }

    /** Destroy the interop image resources only (keeps descriptor set/layout,
     *  pipeline and readback). */
    private void destroyImageResources() {
        if (glMemObject > 0) {
            try { EXTMemoryObject.glDeleteMemoryObjectsEXT(glMemObject); } catch (Throwable ignored) {}
            glMemObject = 0;
        }
        if (glTexture > 0) {
            try { GL11.glDeleteTextures(glTexture); } catch (Throwable ignored) {}
            glTexture = 0;
        }
        if (glPbo > 0) {
            try { glDeleteBuffers(glPbo); } catch (Throwable ignored) {}
            glPbo = 0;
        }
        if (imageView != VK_NULL_HANDLE) { vkDestroyImageView(core.getDevice(), imageView, null); imageView = VK_NULL_HANDLE; }
        if (image != VK_NULL_HANDLE) { vkDestroyImage(core.getDevice(), image, null); image = VK_NULL_HANDLE; }
        if (memory != VK_NULL_HANDLE) { vkFreeMemory(core.getDevice(), memory, null); memory = VK_NULL_HANDLE; }
        exportedHandle = 0;
    }

    /** Core-profile-safe extension probe (glGetStringi enumeration). */
    private static boolean hasGlExtension(String name) {        try (MemoryStack stack = stackPush()) {
            IntBuffer n = stack.mallocInt(1);
            glGetIntegerv(GL_NUM_EXTENSIONS, n);
            for (int i = 0; i < n.get(0); i++) {
                if (name.equals(glGetStringi(GL_EXTENSIONS, i))) return true;
            }
        }
        return false;
    }

    /** Compile the pattern compute shader to SPIR-V via shaderc; 0 on failure. */
    private long compileComputeModule(MemoryStack stack) {
        String src =
            "#version 460\n" +
            "layout(local_size_x = 16, local_size_y = 16) in;\n" +
            "layout(set = 0, binding = 0, rgba8) uniform writeonly image2D uOut;\n" +
            "layout(push_constant) uniform PC { float uTime; uint uFrame; } pc;\n" +
            "void main() {\n" +
            "  ivec2 p = ivec2(gl_GlobalInvocationID.xy);\n" +
            "  float t = pc.uTime;\n" +
            "  int cell = (p.x / 16 + p.y / 16 + int(t * 2.0)) % 2;\n" +
            "  vec3 c = cell == 0 ? vec3(0.05, 0.1, 0.3) : vec3(1.0, 0.4, 0.1);\n" +
            "  float sweep = (p.x + p.y) / 1024.0 * 8.0 - fract(t * 0.5) * 8.0;\n" +
            "  if (abs(sweep) < 0.3) c = vec3(1.0);\n" +
            "  if (p.x < 32 && p.y < 32) c = vec3(0.0, 1.0, 0.0);\n" +
            "  imageStore(uOut, p, vec4(c, 1.0));\n" +
            "}\n";

        long compiler = 0, options = 0, result = 0;
        try {
            compiler = Shaderc.shaderc_compiler_initialize();
            if (compiler == 0) { VoxelRMod.LOGGER.warn("[VoxelR][vk] shaderc compiler init failed"); return VK_NULL_HANDLE; }
            options = Shaderc.shaderc_compile_options_initialize();
            if (options != 0) {
                Shaderc.shaderc_compile_options_set_optimization_level(options, Shaderc.shaderc_optimization_level_performance);
            }
            ByteBuffer srcBuf = MemoryUtil.memUTF8(src, false);
            result = Shaderc.shaderc_compile_into_spv(
                compiler, srcBuf, Shaderc.shaderc_glsl_compute_shader,
                stack.UTF8("voxelr_interop.comp"), stack.UTF8("main"), options);
            MemoryUtil.memFree(srcBuf);
            if (result == 0) { VoxelRMod.LOGGER.warn("[VoxelR][vk] shaderc compile returned null result"); return VK_NULL_HANDLE; }
            int status = Shaderc.shaderc_result_get_compilation_status(result);
            if (status != Shaderc.shaderc_compilation_status_success) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] shaderc compile failed ({}): {}",
                    status, Shaderc.shaderc_result_get_error_message(result));
                return VK_NULL_HANDLE;
            }
            ByteBuffer spv = Shaderc.shaderc_result_get_bytes(result);

            VkShaderModuleCreateInfo smci = VkShaderModuleCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO)
                .pCode(spv);
            LongBuffer pMod = stack.mallocLong(1);
            int err = vkCreateShaderModule(core.getDevice(), smci, null, pMod);
            if (err != VK_SUCCESS) { VoxelRMod.LOGGER.warn("[VoxelR][vk] vkCreateShaderModule failed: {}", err); return VK_NULL_HANDLE; }
            return pMod.get(0);
        } finally {
            if (result != 0) Shaderc.shaderc_result_release(result);
            if (options != 0) Shaderc.shaderc_compile_options_release(options);
            if (compiler != 0) Shaderc.shaderc_compiler_release(compiler);
        }
    }

    /** Per-frame: dispatch the VK compute pass, wait, draw the GL overlay. */
    public void tickAndDraw() {
        if (failed || pipeline == VK_NULL_HANDLE || glTexture == 0 || overlayShader == null) return;
        try {
            dispatchPattern();
        } catch (Throwable t) {
            failed = true;
            VoxelRMod.LOGGER.warn("[VoxelR][vk] Interop dispatch failed, disabling: {}", t.toString());
            return;
        }
        drawOverlay();
    }

    /** Per-frame: dispatch the VK compute pass and WAIT, without drawing the
     *  overlay. Used when the DDA march consumes RT data (the prepass): the
     *  trace must complete before GL reads it, but the fullscreen overlay
     *  must not cover the march result. */
    public void tick() {
        if (failed || pipeline == VK_NULL_HANDLE || glTexture == 0 || overlayShader == null) return;
        try {
            dispatchPattern();
        } catch (Throwable t) {
            failed = true;
            VoxelRMod.LOGGER.warn("[VoxelR][vk] Interop dispatch failed, disabling: {}", t.toString());
        }
    }

    /** Draw the imported image as the overlay quad (after the frame is done). */
    public void drawOverlay() {
        if (failed || glTexture == 0 || overlayShader == null) return;
        try {
            drawOverlayQuad();
        } catch (Throwable t) {
            failed = true;
            VoxelRMod.LOGGER.warn("[VoxelR][vk] Overlay draw failed, disabling: {}", t.toString());
        }
    }

    private void dispatchPattern() {
        if (net.balancinglight.voxelr.config.VoxelRConfig.get().devtools) NvPerfProbe.onFrameStart(core);
        long cmd = core.allocCommandBuffer();
        if (cmd == VK_NULL_HANDLE) return;
        int err;
        try (MemoryStack stack = stackPush()) {
            VkCommandBuffer cb = new VkCommandBuffer(cmd, core.getDevice());
            VkCommandBufferBeginInfo begin = VkCommandBufferBeginInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            err = vkBeginCommandBuffer(cb, begin);
            if (err != VK_SUCCESS) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] vkBeginCommandBuffer failed: {}", err);
                core.freeCommandBuffer(cmd);
                return;
            }
            vkCmdBindPipeline(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            if (frameSource != null) {
                // RT scene renders into the same image; it does its own
                // BLAS/TLAS builds + submits before recording the trace here.
                frameSource.render(cmd, cb);
                err = vkEndCommandBuffer(cb);
                if (err != VK_SUCCESS) {
                    VoxelRMod.LOGGER.warn("[VoxelR][vk] vkEndCommandBuffer failed: {}", err);
                    core.freeCommandBuffer(cmd);
                    return;
                }
                long submitStart = System.nanoTime();
                core.submitAndWait(cmd);
                lastSubmitNanos = System.nanoTime() - submitStart;
                frameSource.postFrame();
                core.freeCommandBuffer(cmd);
                if (net.balancinglight.voxelr.config.VoxelRConfig.get().devtools) {
                    NvPerfProbe.recordFrameSubmitNanos(lastSubmitNanos);
                    NvPerfProbe.onFrameEnd(core);
                }
                return;
            }
            vkCmdBindDescriptorSets(cb, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, stack.longs(descSet), null);
            pushConsts.clear();
            pushConsts.putFloat((float) (System.nanoTime() / 1e9));
            pushConsts.putInt(0);
            pushConsts.flip();
            vkCmdPushConstants(cb, pipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, pushConsts);
            vkCmdDispatch(cb, (imgW + 15) / 16, (imgH + 15) / 16, 1);

            // Diagnostic: copy the image corner back to host memory.
            VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack)
                .bufferOffset(0)
                .bufferRowLength(0)
                .bufferImageHeight(0)
                .imageSubresource(it -> it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1))
                .imageOffset(it -> it.x(0).y(0).z(0))
                .imageExtent(it -> it.width(READBACK_SIZE).height(READBACK_SIZE).depth(1));
            vkCmdCopyImageToBuffer(cb, image, VK_IMAGE_LAYOUT_GENERAL, readbackBuffer, region);

            err = vkEndCommandBuffer(cb);
            if (err != VK_SUCCESS) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] vkEndCommandBuffer failed: {}", err);
                core.freeCommandBuffer(cmd);
                return;
            }
        }
        long submitStart = System.nanoTime();
        core.submitAndWait(cmd);
        lastSubmitNanos = System.nanoTime() - submitStart;
        core.freeCommandBuffer(cmd);
        if (net.balancinglight.voxelr.config.VoxelRConfig.get().devtools) {
            NvPerfProbe.recordFrameSubmitNanos(lastSubmitNanos);
            NvPerfProbe.onFrameEnd(core);
        }

        // Log actual pixels once, so we know whether Vulkan wrote the image.
        // Diagnostic only: a probe failure must never disable the pipeline.
        if (!readbackLogged) {
            readbackLogged = true;
            try {
                logReadbackPixels();
                logGlTexPixels();
                logGlBufferPixels();
            } catch (Throwable t) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] interop probe failed (non-fatal): {}", t.toString());
            }
        }
    }

    /** GL-side probe: map the imported PBO (bound via glNamedBufferStorageMemEXT
     *  in init) and read the same corner: green here means GL can access the
     *  Vulkan-written memory directly. NOTE: LWJGL 3.4 glMapBufferRange returns
     *  a ByteBuffer that is null when the driver rejects the map (imported
     *  image-dedicated memory usually cannot be mapped) - that is non-fatal. */
    private void logGlBufferPixels() {
        try (MemoryStack stack = stackPush()) {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, glPbo);
            IntBuffer sizeBuf = stack.mallocInt(1);
            glGetBufferParameteriv(GL_PIXEL_UNPACK_BUFFER, GL_BUFFER_SIZE, sizeBuf);
            VoxelRMod.LOGGER.info("[VoxelR][vk] PBO {} size={}", glPbo, sizeBuf.get(0));
            ByteBuffer px = glMapBufferRange(GL_PIXEL_UNPACK_BUFFER, 0, 64, GL_MAP_READ_BIT);
            if (px != null) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < 4; i++) {
                    sb.append(String.format("(%d,%d,%d,%d) ",
                        px.get(i * 4) & 0xFF, px.get(i * 4 + 1) & 0xFF,
                        px.get(i * 4 + 2) & 0xFF, px.get(i * 4 + 3) & 0xFF));
                }
                VoxelRMod.LOGGER.info("[VoxelR][vk] GL PBO readback of imported memory: {}", sb);
                glUnmapBuffer(GL_PIXEL_UNPACK_BUFFER);
            } else {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] glMapBufferRange returned null (mapping imported memory unsupported - non-fatal)");
            }
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
        }
    }

    /** GL-side probe: glGetTexImage from the imported texture (green here
     *  means GL aliases the same memory Vulkan wrote; black = layout/alias
     *  mismatch in the import). NOTE: glGetTexImage writes the FULL image
     *  (SIZE*SIZE*4 bytes), so the target buffer must be that large. */
    private void logGlTexPixels() {
        try (MemoryStack stack = stackPush()) {
            ByteBuffer glPx = memAlloc((int) (imgW * (long) imgH * 4L));
            try {
                glBindTexture(GL_TEXTURE_2D, glTexture);
                glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, glPx);
                int e = GL11.glGetError();
                if (e == GL_NO_ERROR && glPx.remaining() >= 16) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < 4; i++) {
                        sb.append(String.format("(%d,%d,%d,%d) ",
                            glPx.get(i * 4) & 0xFF, glPx.get(i * 4 + 1) & 0xFF,
                            glPx.get(i * 4 + 2) & 0xFF, glPx.get(i * 4 + 3) & 0xFF));
                    }
                    VoxelRMod.LOGGER.info("[VoxelR][vk] GL readback of imported texture: {}", sb);
                } else {
                    VoxelRMod.LOGGER.warn("[VoxelR][vk] glGetTexImage error: 0x{}", Integer.toHexString(e));
                }
                glBindTexture(GL_TEXTURE_2D, 0);
            } finally {
                memFree(glPx);
            }
        }
    }

    private void logReadbackPixels() {
        try (MemoryStack stack = stackPush()) {
            PointerBuffer pData = stack.mallocPointer(1);
            int err = vkMapMemory(core.getDevice(), readbackMemory, 0,
                READBACK_SIZE * READBACK_SIZE * 4L, 0, pData);
            if (err != VK_SUCCESS) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] vkMapMemory(readback) failed: {}", err);
                return;
            }
            ByteBuffer px = MemoryUtil.memByteBuffer(pData.get(0), READBACK_SIZE * READBACK_SIZE * 4);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 4; i++) {
                int b = px.get(i * 4) & 0xFF, g = px.get(i * 4 + 1) & 0xFF,
                    r = px.get(i * 4 + 2) & 0xFF, a = px.get(i * 4 + 3) & 0xFF;
                sb.append(String.format("(%d,%d,%d,%d) ", r, g, b, a));
            }
            VoxelRMod.LOGGER.info("[VoxelR][vk] readback corner pixels: {}", sb);
            vkUnmapMemory(core.getDevice(), readbackMemory);
        }
    }

    private void drawOverlayQuad() {
        long presentStart = System.nanoTime();
        overlayShader.use();
        overlayShader.setUniform1i("u_Tex", 0);
        if (overlayFullscreen) {
            overlayShader.setUniform2f("u_Offset", -1.0f, -1.0f);
            overlayShader.setUniform2f("u_Scale", 2.0f, 2.0f);
        } else {
            overlayShader.setUniform2f("u_Offset", -0.95f, -0.95f);
            overlayShader.setUniform2f("u_Scale", 0.3f, 0.3f);
        }

        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, glTexture);

        glDisable(GL_DEPTH_TEST);
        glDepthFunc(GL_ALWAYS);
        boolean blend = glIsEnabled(GL_BLEND);
        glDisable(GL_BLEND);
        glBindVertexArray(overlayVao);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        glBindVertexArray(0);
        if (blend) glEnable(GL_BLEND);

        glBindTexture(GL_TEXTURE_2D, 0);
        overlayShader.stop();

        // Restore the fragment-path conventions the next draw expects.
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(GL_LEQUAL);
        lastPresentNanos = System.nanoTime() - presentStart;
    }

    public void destroy() {
        destroyImageResources();
        if (overlayVao > 0) { glDeleteVertexArrays(overlayVao); overlayVao = 0; }
        if (overlayShader != null) { overlayShader.destroy(); overlayShader = null; }
        if (shaderModule != VK_NULL_HANDLE) { vkDestroyShaderModule(core.getDevice(), shaderModule, null); shaderModule = VK_NULL_HANDLE; }
        if (pipeline != VK_NULL_HANDLE) { vkDestroyPipeline(core.getDevice(), pipeline, null); pipeline = VK_NULL_HANDLE; }
        if (pipelineLayout != VK_NULL_HANDLE) { vkDestroyPipelineLayout(core.getDevice(), pipelineLayout, null); pipelineLayout = VK_NULL_HANDLE; }
        if (descPool != VK_NULL_HANDLE) { vkDestroyDescriptorPool(core.getDevice(), descPool, null); descPool = VK_NULL_HANDLE; }
        if (descSetLayout != VK_NULL_HANDLE) { vkDestroyDescriptorSetLayout(core.getDevice(), descSetLayout, null); descSetLayout = VK_NULL_HANDLE; }
        if (imageView != VK_NULL_HANDLE) { vkDestroyImageView(core.getDevice(), imageView, null); imageView = VK_NULL_HANDLE; }
        if (readbackBuffer != VK_NULL_HANDLE) { vkDestroyBuffer(core.getDevice(), readbackBuffer, null); readbackBuffer = VK_NULL_HANDLE; }
        if (image != VK_NULL_HANDLE) { vkDestroyImage(core.getDevice(), image, null); image = VK_NULL_HANDLE; }
        if (readbackMemory != VK_NULL_HANDLE) { vkFreeMemory(core.getDevice(), readbackMemory, null); readbackMemory = VK_NULL_HANDLE; }
        if (memory != VK_NULL_HANDLE) { vkFreeMemory(core.getDevice(), memory, null); memory = VK_NULL_HANDLE; }
        memFree(pushConsts);
    }

    private boolean fail(String what, int err) {
        VoxelRMod.LOGGER.warn("[VoxelR][vk] {} failed: {}", what, err);
        failed = true;
        return false;
    }
}

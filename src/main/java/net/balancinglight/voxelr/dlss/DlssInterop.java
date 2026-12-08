package net.balancinglight.voxelr.dlss;

import net.balancinglight.voxelr.VoxelRMod;
import net.balancinglight.voxelr.config.VoxelRConfig;
import net.balancinglight.voxelr.vk.VulkanCore;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.ARBDirectStateAccess;
import org.lwjgl.opengl.EXTMemoryObject;
import org.lwjgl.opengl.EXTMemoryObjectWin32;
import org.lwjgl.opengl.GL11;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRExternalMemory;
import org.lwjgl.vulkan.KHRExternalMemoryWin32;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkExportMemoryAllocateInfo;
import org.lwjgl.vulkan.VkExtent3D;
import org.lwjgl.vulkan.VkExternalMemoryImageCreateInfo;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryDedicatedAllocateInfo;
import org.lwjgl.vulkan.VkMemoryGetWin32HandleInfoKHR;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;

import java.nio.LongBuffer;

import static org.lwjgl.opengl.GL11.GL_NEAREST;
import static org.lwjgl.opengl.GL11.GL_RGBA8;
import static org.lwjgl.opengl.GL11.GL_TEXTURE_2D;
import static org.lwjgl.opengl.GL11.GL_TEXTURE_MAG_FILTER;
import static org.lwjgl.opengl.GL11.GL_TEXTURE_MIN_FILTER;
import static org.lwjgl.opengl.GL11.GL_TEXTURE_WRAP_S;
import static org.lwjgl.opengl.GL11.GL_TEXTURE_WRAP_T;
import static org.lwjgl.opengl.GL11.glDeleteTextures;
import static org.lwjgl.opengl.GL11.glGetError;
import static org.lwjgl.opengl.GL11.GL_NO_ERROR;
import static org.lwjgl.opengl.GL30.GL_CLAMP_TO_EDGE;
import static org.lwjgl.opengl.GL30.GL_R32F;
import static org.lwjgl.opengl.GL30.GL_RG16F;
import static org.lwjgl.vulkan.KHRExternalMemory.VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO_KHR;
import static org.lwjgl.vulkan.KHRExternalMemory.VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO_KHR;
import static org.lwjgl.vulkan.KHRExternalMemoryWin32.VK_STRUCTURE_TYPE_MEMORY_GET_WIN32_HANDLE_INFO_KHR;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_ASPECT_COLOR_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_TILING_OPTIMAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_TYPE_2D;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_STORAGE_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_VIEW_TYPE_2D;
import static org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
import static org.lwjgl.vulkan.VK10.VK_NULL_HANDLE;
import static org.lwjgl.vulkan.VK10.VK_SAMPLE_COUNT_1_BIT;
import static org.lwjgl.vulkan.VK10.VK_SHARING_MODE_EXCLUSIVE;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_SUCCESS;
import static org.lwjgl.vulkan.VK10.vkAllocateMemory;
import static org.lwjgl.vulkan.VK10.vkBindImageMemory;
import static org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier;
import static org.lwjgl.vulkan.VK10.vkCreateImage;
import static org.lwjgl.vulkan.VK10.vkCreateImageView;
import static org.lwjgl.vulkan.VK10.vkDestroyImage;
import static org.lwjgl.vulkan.VK10.vkDestroyImageView;
import static org.lwjgl.vulkan.VK10.vkFreeMemory;
import static org.lwjgl.vulkan.VK10.vkGetImageMemoryRequirements;
import static org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceMemoryProperties;
import static org.lwjgl.vulkan.VK11.VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT;
import static org.lwjgl.system.MemoryStack.stackPush;

/**
 * Cross-API image bridge between the GL compute march and NGX/DLSS.
 *
 * <p>Four Vulkan images are created with exportable, dedicated device memory,
 * imported into GL as {@code GL_OPTIMAL_TILING_EXT} textures, and used by both
 * APIs in {@code VK_IMAGE_LAYOUT_GENERAL}:
 * <ul>
 *   <li>{@code color} (RGBA8, internal size): marched color written by the GL
 *       compute shader, read by DLSS.</li>
 *   <li>{@code depth} (R32F, internal size): clip depth written by GL, read by
 *       DLSS.</li>
 *   <li>{@code motion} (RG16F, internal size): screen-space motion in pixels
 *       written by GL, read by DLSS.</li>
 *   <li>{@code output} (RGBA8, native size): DLSS writes, GL samples for
 *       presentation.</li>
 * </ul>
 *
 * <p>Owns the DLSS feature as well: {@link #ensure} (re)creates the images and
 * the feature whenever the internal/native size or quality changes, and
 * {@link #evaluate} records a barrier + the NGX evaluate into one command
 * buffer and submits it, blocking until the GPU is done.
 *
 * <p>Sync is deliberately coarse for the MVP: {@code glFinish()} on the GL side
 * before the Vulkan submit, and a full memory barrier inside it; the submit
 * blocks ({@code vkQueueWaitIdle}) before GL reads the output. External
 * semaphores are a later optimisation if artifacts appear.
 */
public final class DlssInterop {

    /** NGX {@code NVSDK_NGX_Result_Success}. */
    private static final int NGX_SUCCESS = 0x1;

    /** DLSS create flag: input color is HDR radiance, not display-referred LDR. */
    public static final int FLAG_IS_HDR = 1 << 0; // NVSDK_NGX_DLSS_Feature_Flags_IsHDR

    /**
     * DLSS create flag: motion vectors are at a resolution LOWER than the COLOR
     * buffer (e.g. half-res), so DLSS upsamples them. Do NOT set this for
     * full-resolution MVs — the name refers to the MV-vs-COLOR ratio, NOT to the
     * render-vs-native ratio. Setting it with full-res MVs makes DLSS sample the
     * MV field on a half-res grid and smears history.
     */
    public static final int FLAG_MV_LOW_RES = 1 << 1; // NVSDK_NGX_DLSS_Feature_Flags_MVLowRes

    /**
     * DLSS create flag: let DLSS estimate exposure internally
     * ({@code NVSDK_NGX_DLSS_Feature_Flags_AutoExposure}, bit 6).
     *
     * <p>This flag is <b>only valid together with {@link #FLAG_IS_HDR}</b>: it
     * tells DLSS to derive exposure from an HDR radiance buffer that has not
     * been pre-exposed. Our march outputs display-referred LDR (sRGB albedo ×
     * light, no tonemap), so setting this on the LDR path asks DLSS to estimate
     * and re-apply exposure to an image that is <em>already</em> tone-mapped —
     * a double exposure/tone pass that low-passes (mush) the image. Keep it off
     * unless {@link #FLAG_IS_HDR} is also set.
     */
    public static final int FLAG_AUTO_EXPOSURE = 1 << 6;

    private final VulkanCore core;
    private boolean failed;

    /** One shareable image: Vulkan image + view + memory, GL texture + mem object. */
    private static final class Slot {
        int vkFormat;
        int glInternalFormat;
        long image = VK_NULL_HANDLE;
        long view  = VK_NULL_HANDLE;
        long memory = VK_NULL_HANDLE;
        long exportedHandle;
        long allocSize;
        int glTexture;
        int glMemObject;
        int width, height;
    }

    private final Slot color  = new Slot();
    private final Slot depth  = new Slot();
    private final Slot motion = new Slot();
    private final Slot output = new Slot();
    // Ray Reconstruction G-buffer inputs (internal size). Only bound to the
    // compute shader when RR is active; harmless overhead otherwise.
    private final Slot diffuse       = new Slot(); // diffuse albedo, RGBA8
    private final Slot specular      = new Slot(); // specular albedo, RGBA8
    private final Slot normalRough   = new Slot(); // world normal.xyz + roughness.w, RGBA16F
    private final Slot linearDepth   = new Slot(); // view-space depth (>0), R32F
    private final Slot[] allSlots = new Slot[] {
        color, depth, motion, output, diffuse, specular, normalRough, linearDepth };

    private int internalW, internalH, nativeW, nativeH;
    private boolean imagesReady;
    private boolean featureReady;
    private int featInternalW, featInternalH, featNativeW, featNativeH, featQuality, featPreset;
    private int featFlags;
    private boolean featRr;
    private boolean resetRequested = true;

    // Per-evaluate CPU cost, accumulated since the last takeStats(). These are
    // the numbers that tell us whether the DLSS path is bottlenecked on the GL
    // finish stall, the Vulkan record (JNA) cost, the queue wait (GPU DLSS), or
    // the NGX dispatch itself.
    private long statFrames;
    private long statGlFinishNanos;
    private long statRecordNanos;
    private long statWaitNanos;

    /**
     * Read + reset the accumulated timing stats as
     * {@code [frames, glFinishNs, recordNs, submitWaitNs, evalTotalNs]}.
     */
    public synchronized long[] takeStats() {
        long[] r = { statFrames, statGlFinishNanos, statRecordNanos, statWaitNanos,
                     statGlFinishNanos + statRecordNanos + statWaitNanos };
        statFrames = 0; statGlFinishNanos = 0; statRecordNanos = 0; statWaitNanos = 0;
        return r;
    }

    public DlssInterop(VulkanCore core) {
        this.core = core;
        color.vkFormat = VK10.VK_FORMAT_R8G8B8A8_UNORM; color.glInternalFormat = GL_RGBA8;
        depth.vkFormat = VK10.VK_FORMAT_R32_SFLOAT;     depth.glInternalFormat = GL_R32F;
        motion.vkFormat = VK10.VK_FORMAT_R16G16_SFLOAT; motion.glInternalFormat = GL_RG16F;
        output.vkFormat = VK10.VK_FORMAT_R8G8B8A8_UNORM; output.glInternalFormat = GL_RGBA8;
        diffuse.vkFormat = VK10.VK_FORMAT_R8G8B8A8_UNORM;     diffuse.glInternalFormat = GL_RGBA8;
        specular.vkFormat = VK10.VK_FORMAT_R8G8B8A8_UNORM;    specular.glInternalFormat = GL_RGBA8;
        normalRough.vkFormat = VK10.VK_FORMAT_R16G16B16A16_SFLOAT; normalRough.glInternalFormat = org.lwjgl.opengl.GL30.GL_RGBA16F;
        linearDepth.vkFormat = VK10.VK_FORMAT_R32_SFLOAT;     linearDepth.glInternalFormat = GL_R32F;
    }

    public boolean failed() { return failed; }

    public int colorTexture()  { return color.glTexture; }
    public int depthTexture()  { return depth.glTexture; }
    public int motionTexture() { return motion.glTexture; }
    public int outputTexture() { return output.glTexture; }
    public int diffuseTexture()       { return diffuse.glTexture; }
    public int specularTexture()      { return specular.glTexture; }
    public int normalRoughTexture()   { return normalRough.glTexture; }
    public int linearDepthTexture()   { return linearDepth.glTexture; }

    public int internalWidth()  { return internalW; }
    public int internalHeight() { return internalH; }
    public int nativeWidth()    { return nativeW; }
    public int nativeHeight()   { return nativeH; }

    /** Ask for a history reset on the next evaluate (teleport / resize). */
    public void requestReset() { resetRequested = true; }

    /**
     * Ensure the interop images and the DLSS feature exist for the given sizes.
     * Returns true when both are ready. Idempotent; recreates only on change.
     */
    public synchronized boolean ensure(int internalWidth, int internalHeight,
                                       int nativeWidth, int nativeHeight,
                                       int perfQuality, int preset, int createFlags,
                                       boolean rr) {
        if (failed) return false;
        if (internalWidth <= 0 || internalHeight <= 0) return false;
        if (nativeWidth <= 0 || nativeHeight <= 0) return false;

        boolean sizeChanged = internalWidth != internalW || internalHeight != internalH
                || nativeWidth != nativeW || nativeHeight != nativeH;
        if (imagesReady && sizeChanged) destroyImages();

        if (!imagesReady) {
            if (!createImages(internalWidth, internalHeight, nativeWidth, nativeHeight)) {
                failed = true;
                return false;
            }
            resetRequested = true;
        }

        boolean featChanged = !featureReady
                || internalWidth != featInternalW || internalHeight != featInternalH
                || nativeWidth != featNativeW || nativeHeight != featNativeH
                || perfQuality != featQuality || preset != featPreset
                || createFlags != featFlags || rr != featRr;
        if (featChanged) {
            if (!createFeature(internalWidth, internalHeight, nativeWidth, nativeHeight,
                               perfQuality, preset, createFlags, rr)) {
                failed = true;
                return false;
            }
            resetRequested = true;
        }
        return true;
    }

    /** True once the images exist (regardless of finder feature state). */
    public boolean isImagesReady() { return imagesReady; }

    /**
     * Run one DLSS evaluate. The caller must have finished writing color/depth/
     * motion into the GL textures (we call {@code glFinish()} first). Returns
     * true on a successful NGX evaluation.
     */
    public synchronized boolean evaluate(float jitterX, float jitterY,
                                         float sharpness, float frameTimeMs) {
        return evaluate(jitterX, jitterY, sharpness, frameTimeMs, null, null);
    }

    /**
     * Run one DLSS evaluate (SR or RR, whichever feature is live). For RR the
     * caller must pass the world->view and view->clip matrices (16 floats each,
     * column-major). The caller must have finished writing the interop textures
     * (we call {@code glFinish()} first). Returns true on a successful NGX
     * evaluation.
     */
    public synchronized boolean evaluate(float jitterX, float jitterY,
                                         float sharpness, float frameTimeMs,
                                         float[] worldToView, float[] viewToClip) {
        if (failed || !imagesReady || !featureReady) return false;

        long tStart = System.nanoTime();

        // Make every GL write (the compute image stores) complete before Vulkan
        // touches the shared memory.
        GL11.glFinish();
        long tFinish = System.nanoTime();

        long cmd = core.allocCommandBuffer();
        if (cmd == VK_NULL_HANDLE) return false;
        int rc = -1;
        try (MemoryStack stack = stackPush()) {
            VkCommandBuffer cb = new VkCommandBuffer(cmd, core.getDevice());
            VkCommandBufferBeginInfo begin = VkCommandBufferBeginInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            if (VK10.vkBeginCommandBuffer(cb, begin) != VK_SUCCESS) {
                core.freeCommandBuffer(cmd);
                return false;
            }
            insertGlobalBarrier(cb, stack);

            // Probe mode: skip the NGX dispatch entirely so the measured cost is
            // the pure GL↔VK interop bubble (glFinish + barrier + submit + wait)
            // with zero DLSS compute. The output image stays stale while on.
            if (VoxelRConfig.get().dlssProbeMode) {
                rc = NGX_SUCCESS;
            } else {
                int reset = resetRequested ? 1 : 0;
                if (featRr) {
                    rc = NgxDlssNative.evaluateRr(cmd,
                        color.image, color.view, color.vkFormat,
                        linearDepth.image, linearDepth.view, linearDepth.vkFormat,
                        motion.image, motion.view, motion.vkFormat,
                        output.image, output.view, output.vkFormat,
                        diffuse.image, diffuse.view, diffuse.vkFormat,
                        specular.image, specular.view, specular.vkFormat,
                        normalRough.image, normalRough.view, normalRough.vkFormat,
                        // roughness is PACKED into normals.w: the same image is
                        // passed for both normals and roughness.
                        normalRough.image, normalRough.view, normalRough.vkFormat,
                        internalW, internalH, nativeW, nativeH,
                        jitterX, jitterY, reset,
                        1.0f, 1.0f, frameTimeMs,
                        worldToView, viewToClip);
                } else {
                    rc = NgxDlssNative.evaluate(cmd,
                        color.image, color.view, color.vkFormat,
                        depth.image, depth.view, depth.vkFormat,
                        motion.image, motion.view, motion.vkFormat,
                        output.image, output.view, output.vkFormat,
                        internalW, internalH, nativeW, nativeH,
                        jitterX, jitterY, reset,
                        1.0f, 1.0f,               // MV scale: pixels, native units
                        sharpness, frameTimeMs);
                }
            }

            if (VK10.vkEndCommandBuffer(cb) != VK_SUCCESS) {
                core.freeCommandBuffer(cmd);
                return false;
            }
        }
        long tRecord = System.nanoTime();
        core.submitAndWait(cmd, "dlss-eval");
        long tEnd = System.nanoTime();
        core.freeCommandBuffer(cmd);
        statFrames++;
        statGlFinishNanos += tFinish - tStart;
        statRecordNanos   += tRecord - tFinish;
        statWaitNanos     += tEnd - tRecord;
        if (rc == NGX_SUCCESS) {
            resetRequested = false;
            return true;
        }
        VoxelRMod.LOGGER.warn("[VoxelR][dlss] evaluate failed: 0x{} ({})",
            Integer.toHexString(rc), NgxDlssNative.status());
        return false;
    }

    /** True when the live feature is Ray Reconstruction. */
    public boolean isRr() { return featRr; }

    private void insertGlobalBarrier(VkCommandBuffer cb, MemoryStack stack) {
        // Make the (externally written) GL data available to the DLSS dispatch,
        // and transition every shared image to GENERAL (first use only, harmless
        // afterwards).
        VkImageMemoryBarrier.Buffer imb = VkImageMemoryBarrier.calloc(allSlots.length, stack);
        int i = 0;
        for (Slot s : allSlots) {
            imb.get(i++)
                .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                .oldLayout(VK_IMAGE_LAYOUT_GENERAL)
                .newLayout(VK_IMAGE_LAYOUT_GENERAL)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(s.image)
                .srcAccessMask(VK10.VK_ACCESS_MEMORY_WRITE_BIT)
                .dstAccessMask(VK10.VK_ACCESS_MEMORY_READ_BIT | VK10.VK_ACCESS_MEMORY_WRITE_BIT)
                .subresourceRange(it -> it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1));
        }
        vkCmdPipelineBarrier(cb,
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            0, null, null, imb);
    }

    // ---- Feature ---------------------------------------------------------

    private boolean createFeature(int internalWidth, int internalHeight,
                                  int nativeWidth, int nativeHeight,
                                  int perfQuality, int preset, int createFlags, boolean rr) {
        NgxDlssNative.releaseFeature();
        if (rr) {
            // RR presets and SR presets are separate parameter keys; the RR
            // preset (E by default) is what the Radiance/MCVR path ships.
            NgxDlssNative.setRrPreset(DlssSubsystem.get().effectiveRrPreset());
        } else {
            NgxDlssNative.setPreset(preset);
        }
        long cmd = core.allocCommandBuffer();
        if (cmd == VK_NULL_HANDLE) return false;
        int rc = -1;
        try (MemoryStack stack = stackPush()) {
            VkCommandBuffer cb = new VkCommandBuffer(cmd, core.getDevice());
            VkCommandBufferBeginInfo begin = VkCommandBufferBeginInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            if (VK10.vkBeginCommandBuffer(cb, begin) != VK_SUCCESS) {
                core.freeCommandBuffer(cmd);
                return false;
            }
            rc = rr
                ? NgxDlssNative.createRr(core.getDeviceHandle(), cmd,
                      internalWidth, internalHeight, nativeWidth, nativeHeight,
                      perfQuality, createFlags)
                : NgxDlssNative.create(core.getDeviceHandle(), cmd,
                      internalWidth, internalHeight, nativeWidth, nativeHeight,
                      perfQuality, createFlags);
            if (VK10.vkEndCommandBuffer(cb) != VK_SUCCESS) {
                core.freeCommandBuffer(cmd);
                return false;
            }
        }
        core.submitAndWait(cmd, "dlss-create");
        core.freeCommandBuffer(cmd);
        if (rc != 0) {
            VoxelRMod.LOGGER.warn("[VoxelR][dlss] create {} failed: 0x{} ({})",
                rr ? "RR" : "SR", Integer.toHexString(rc), NgxDlssNative.status());
            featureReady = false;
            return false;
        }
        featureReady = true;
        featInternalW = internalWidth; featInternalH = internalHeight;
        featNativeW = nativeWidth; featNativeH = nativeHeight;
        featQuality = perfQuality;
        featPreset = preset;
        featFlags = createFlags;
        featRr = rr;
        VoxelRMod.LOGGER.info("[VoxelR][dlss] {} feature created {}x{} -> {}x{} q={} preset={} flags=0x{}",
            rr ? "RR" : "SR",
            internalWidth, internalHeight, nativeWidth, nativeHeight, perfQuality, preset,
            Integer.toHexString(createFlags));
        return true;
    }

    // ---- Image creation / import ----------------------------------------

    private boolean createImages(int internalWidth, int internalHeight,
                                 int nativeWidth, int nativeHeight) {
        if (!hasGlExtension("GL_EXT_memory_object") || !hasGlExtension("GL_EXT_memory_object_win32")) {
            VoxelRMod.LOGGER.warn("[VoxelR][dlss] GL_EXT_memory_object(_win32) missing; DLSS interop disabled");
            return false;
        }
        try (MemoryStack stack = stackPush()) {
            VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.calloc(stack);
            vkGetPhysicalDeviceMemoryProperties(core.getPhysicalDevice(), memProps);
            if (!createSlot(color,  internalWidth,  internalHeight, memProps, stack)) return false;
            if (!createSlot(depth,  internalWidth,  internalHeight, memProps, stack)) return false;
            if (!createSlot(motion, internalWidth,  internalHeight, memProps, stack)) return false;
            if (!createSlot(output, nativeWidth,    nativeHeight,   memProps, stack)) return false;
            if (!createSlot(diffuse,     internalWidth, internalHeight, memProps, stack)) return false;
            if (!createSlot(specular,    internalWidth, internalHeight, memProps, stack)) return false;
            if (!createSlot(normalRough, internalWidth, internalHeight, memProps, stack)) return false;
            if (!createSlot(linearDepth, internalWidth, internalHeight, memProps, stack)) return false;

            // One-time transition to GENERAL so both APIs agree on the layout.
            transitionToGeneral(allSlots);
        }
        internalW = internalWidth; internalH = internalHeight;
        nativeW = nativeWidth; nativeH = nativeHeight;
        imagesReady = true;
        VoxelRMod.LOGGER.info("[VoxelR][dlss] interop images up: color/depth/mv/gbuf {}x{}, output {}x{} (GL tex {}/{}/{}/{})",
            internalWidth, internalHeight, nativeWidth, nativeHeight,
            color.glTexture, depth.glTexture, motion.glTexture, output.glTexture);
        return true;
    }

    private boolean createSlot(Slot s, int w, int h,
                               VkPhysicalDeviceMemoryProperties memProps, MemoryStack stack) {
        s.width = w; s.height = h;

        VkExtent3D extent = VkExtent3D.calloc(stack).width(w).height(h).depth(1);
        VkExternalMemoryImageCreateInfo extImg = VkExternalMemoryImageCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO_KHR)
            .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
        VkImageCreateInfo ici = VkImageCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
            .flags(VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT)
            .imageType(VK_IMAGE_TYPE_2D)
            .format(s.vkFormat)
            .extent(extent)
            .mipLevels(1)
            .arrayLayers(1)
            .samples(VK_SAMPLE_COUNT_1_BIT)
            .tiling(VK_IMAGE_TILING_OPTIMAL)
            .usage(VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT
                 | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT
                 | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT)
            .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
        ici.pNext(extImg.address());
        LongBuffer pImage = stack.mallocLong(1);
        int err = vkCreateImage(core.getDevice(), ici, null, pImage);
        if (err != VK_SUCCESS) return fail("vkCreateImage", err);
        s.image = pImage.get(0);

        VkMemoryRequirements reqs = VkMemoryRequirements.calloc(stack);
        vkGetImageMemoryRequirements(core.getDevice(), s.image, reqs);
        s.allocSize = reqs.size();
        int memType = -1;
        int typeBits = (int) reqs.memoryTypeBits();
        for (int i = 0; i < memProps.memoryTypeCount(); i++) {
            if ((typeBits & (1 << i)) != 0 &&
                (memProps.memoryTypes().get(i).propertyFlags() & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0) {
                memType = i;
                break;
            }
        }
        if (memType < 0) return fail("no device-local memory type", -1);

        VkExportMemoryAllocateInfo exportInfo = VkExportMemoryAllocateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO_KHR)
            .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
        VkMemoryDedicatedAllocateInfo dedicated = VkMemoryDedicatedAllocateInfo.calloc(stack)
            .sType(VK11.VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO)
            .image(s.image);
        dedicated.pNext(exportInfo.address());
        VkMemoryAllocateInfo mai = VkMemoryAllocateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
            .allocationSize(s.allocSize)
            .memoryTypeIndex(memType);
        mai.pNext(dedicated.address());
        LongBuffer pMem = stack.mallocLong(1);
        err = vkAllocateMemory(core.getDevice(), mai, null, pMem);
        if (err != VK_SUCCESS) return fail("vkAllocateMemory", err);
        s.memory = pMem.get(0);
        err = vkBindImageMemory(core.getDevice(), s.image, s.memory, 0);
        if (err != VK_SUCCESS) return fail("vkBindImageMemory", err);

        VkMemoryGetWin32HandleInfoKHR getInfo = VkMemoryGetWin32HandleInfoKHR.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_MEMORY_GET_WIN32_HANDLE_INFO_KHR)
            .memory(s.memory)
            .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
        PointerBuffer pHandle = stack.callocPointer(1);
        err = KHRExternalMemoryWin32.vkGetMemoryWin32HandleKHR(core.getDevice(), getInfo, pHandle);
        if (err != VK_SUCCESS) return fail("vkGetMemoryWin32HandleKHR", err);
        s.exportedHandle = pHandle.get(0);

        VkImageViewCreateInfo ivci = VkImageViewCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
            .image(s.image)
            .viewType(VK_IMAGE_VIEW_TYPE_2D)
            .format(s.vkFormat)
            .subresourceRange(it -> it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1));
        LongBuffer pView = stack.mallocLong(1);
        err = vkCreateImageView(core.getDevice(), ivci, null, pView);
        if (err != VK_SUCCESS) return fail("vkCreateImageView", err);
        s.view = pView.get(0);

        return importGl(s);
    }

    /** Import an exported slot into GL as an OPTIMAL-tiled texture. */
    private boolean importGl(Slot s) {
        s.glMemObject = EXTMemoryObject.glCreateMemoryObjectsEXT();
        if (s.glMemObject == 0) return fail("glCreateMemoryObjectsEXT", -1);
        EXTMemoryObject.glMemoryObjectParameteriEXT(
            s.glMemObject, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, GL11.GL_TRUE);

        EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(
            s.glMemObject, s.allocSize,
            EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, s.exportedHandle);
        int e = glGetError();
        if (e != GL_NO_ERROR) {
            VoxelRMod.LOGGER.warn("[VoxelR][dlss] glImportMemoryWin32HandleEXT failed: 0x{}", Integer.toHexString(e));
            return false;
        }

        s.glTexture = ARBDirectStateAccess.glCreateTextures(GL_TEXTURE_2D);
        ARBDirectStateAccess.glTextureParameteri(s.glTexture, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        ARBDirectStateAccess.glTextureParameteri(s.glTexture, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        ARBDirectStateAccess.glTextureParameteri(s.glTexture, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        ARBDirectStateAccess.glTextureParameteri(s.glTexture, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        ARBDirectStateAccess.glTextureParameteri(s.glTexture,
            EXTMemoryObject.GL_TEXTURE_TILING_EXT, EXTMemoryObject.GL_OPTIMAL_TILING_EXT);
        EXTMemoryObject.glTextureStorageMem2DEXT(s.glTexture, 1, s.glInternalFormat,
            s.width, s.height, s.glMemObject, 0);
        e = glGetError();
        if (e != GL_NO_ERROR) {
            VoxelRMod.LOGGER.warn("[VoxelR][dlss] glTextureStorageMem2DEXT failed: 0x{}", Integer.toHexString(e));
            return false;
        }
        return true;
    }

    /** Transition every slot to GENERAL with a one-time submit. */
    private void transitionToGeneral(Slot... slots) {
        long cmd = core.allocCommandBuffer();
        if (cmd == VK_NULL_HANDLE) return;
        try (MemoryStack stack = stackPush()) {
            VkCommandBuffer cb = new VkCommandBuffer(cmd, core.getDevice());
            VkCommandBufferBeginInfo begin = VkCommandBufferBeginInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            if (VK10.vkBeginCommandBuffer(cb, begin) != VK_SUCCESS) {
                core.freeCommandBuffer(cmd);
                return;
            }
            VkImageMemoryBarrier.Buffer imb = VkImageMemoryBarrier.calloc(slots.length, stack);
            for (int i = 0; i < slots.length; i++) {
                imb.get(i)
                    .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                    .newLayout(VK_IMAGE_LAYOUT_GENERAL)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(slots[i].image)
                    .srcAccessMask(0)
                    .dstAccessMask(VK10.VK_ACCESS_MEMORY_READ_BIT | VK10.VK_ACCESS_MEMORY_WRITE_BIT)
                    .subresourceRange(it -> it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1));
            }
            vkCmdPipelineBarrier(cb, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, null, imb);
            VK10.vkEndCommandBuffer(cb);
        }
        core.submitAndWait(cmd, "dlss-layout");
        core.freeCommandBuffer(cmd);
    }

    // ---- Teardown --------------------------------------------------------

    public synchronized void destroy() {
        NgxDlssNative.releaseFeature();
        featureReady = false;
        destroyImages();
        failed = false;
    }

    private void destroyImages() {
        destroySlot(color);
        destroySlot(depth);
        destroySlot(motion);
        destroySlot(output);
        destroySlot(diffuse);
        destroySlot(specular);
        destroySlot(normalRough);
        destroySlot(linearDepth);
        imagesReady = false;
        internalW = internalH = nativeW = nativeH = 0;
    }

    private void destroySlot(Slot s) {
        if (s.glTexture > 0) { glDeleteTextures(s.glTexture); s.glTexture = 0; }
        if (s.glMemObject > 0) {
            try { EXTMemoryObject.glDeleteMemoryObjectsEXT(s.glMemObject); } catch (Throwable ignored) {}
            s.glMemObject = 0;
        }
        if (s.view != VK_NULL_HANDLE) { vkDestroyImageView(core.getDevice(), s.view, null); s.view = VK_NULL_HANDLE; }
        if (s.image != VK_NULL_HANDLE) { vkDestroyImage(core.getDevice(), s.image, null); s.image = VK_NULL_HANDLE; }
        if (s.memory != VK_NULL_HANDLE) { vkFreeMemory(core.getDevice(), s.memory, null); s.memory = VK_NULL_HANDLE; }
        s.exportedHandle = 0;
    }

    private static boolean hasGlExtension(String name) {
        try (MemoryStack stack = stackPush()) {
            java.nio.IntBuffer n = stack.mallocInt(1);
            GL11.glGetIntegerv(org.lwjgl.opengl.GL30.GL_NUM_EXTENSIONS, n);
            for (int i = 0; i < n.get(0); i++) {
                if (name.equals(org.lwjgl.opengl.GL30.glGetStringi(GL11.GL_EXTENSIONS, i))) return true;
            }
        }
        return false;
    }

    private boolean fail(String what, int err) {
        VoxelRMod.LOGGER.warn("[VoxelR][dlss] {} failed: {}", what, err);
        return false;
    }
}

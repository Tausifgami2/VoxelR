package net.balancinglight.voxelr.vk;

import net.balancinglight.voxelr.VoxelRMod;
import net.balancinglight.voxelr.config.VoxelRConfig;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRAccelerationStructure;
import org.lwjgl.vulkan.KHRExternalMemoryWin32;
import org.lwjgl.vulkan.KHRRayQuery;
import org.lwjgl.vulkan.KHRRayTracingPipeline;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkApplicationInfo;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkInstanceCreateInfo;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingPipelineFeaturesKHR;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.lwjgl.vulkan.VkSubmitInfo;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.system.MemoryUtil.memAllocPointer;
import static org.lwjgl.vulkan.VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
import static org.lwjgl.vulkan.VK12.VK_API_VERSION_1_2;
import org.lwjgl.vulkan.VkQueue;
import static org.lwjgl.vulkan.VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY;
import static org.lwjgl.vulkan.VK10.VK_COMMAND_POOL_CREATE_TRANSIENT_BIT;
import static org.lwjgl.vulkan.VK10.VK_NULL_HANDLE;
import static org.lwjgl.vulkan.VK10.VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU;
import static org.lwjgl.vulkan.VK10.VK_QUEUE_COMPUTE_BIT;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_APPLICATION_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
import static org.lwjgl.vulkan.VK10.VK_SUCCESS;
import static org.lwjgl.vulkan.VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
import static org.lwjgl.vulkan.VK12.VK_API_VERSION_1_2;

/**
 * P0: Vulkan sub-device, running in parallel with the mod's OpenGL context.
 * Owns one compute-capable queue + command pool. Also probes the hardware RT
 * features (acceleration structures / ray tracing pipeline) and the Windows
 * external-memory export path used to hand images back to GL â€” the
 * GL_EXT_memory_object interop that lets Vulkan render INTO the GL world.
 *
 * Deliberately minimal: no swapchain, no present, no validation layers.
 */
public final class VulkanCore {

    private static VulkanCore instance;
    private static boolean loadFailed = false;

    private long instanceHandle;
    private VkInstance vkInstance;
    private long physicalDeviceHandle;
    private VkPhysicalDevice physicalDevice;
    private long deviceHandle;
    private VkDevice device;
    private int queueFamily = -1;
    private VkQueue queue;
    private long commandPool;

    // Feature probe results (logged once; P1 keys off these).
    public boolean accelStructure = false;
    public boolean rayTracingPipeline = false;
    public boolean rayQuery = false;
    public boolean externalMemWin32 = false;
    public String deviceName = "?";
    public boolean discreteGpu = false;
    public long deviceLocalMemBytes = 0;
    public List<String> missingExtensions = new ArrayList<>();

    // DLSS/NGX extension probe (vkDlss only): what we enabled vs. advertised-but-missing.
    public List<String> dlssExtensionsEnabled = new ArrayList<>();
    public List<String> dlssExtensionsMissing = new ArrayList<>();

    private VulkanCore() {}

    /** Bring up the Vulkan device. Safe to call repeatedly; null on any failure. */
    public static synchronized VulkanCore start() {
        if (instance != null) return instance;
        if (loadFailed) return null;
        try {
            VulkanCore c = new VulkanCore();
            if (!c.doInit()) {
                loadFailed = true;
                c.destroy();
                return null;
            }
            instance = c;
            VoxelRMod.LOGGER.info("[VoxelR][vk] Vulkan sub-device ready: {} ({}) RT={} RTP={} RQ={} extMemWin32={} VRAM={} MB",
                c.deviceName, c.discreteGpu ? "discrete" : "integrated",
                c.accelStructure, c.rayTracingPipeline, c.rayQuery, c.externalMemWin32,
                c.deviceLocalMemBytes / (1024 * 1024));
            return instance;
        } catch (Throwable t) {
            loadFailed = true;
            VoxelRMod.LOGGER.warn("[VoxelR][vk] Vulkan init failed: {}", t.toString());
            return null;
        }
    }

    public static VulkanCore get()             { return instance; }
    public static boolean isLoaded()           { return instance != null; }

    public VkInstance getInstance()          { return vkInstance; }
    public VkPhysicalDevice getPhysicalDevice(){ return physicalDevice; }
    public VkDevice getDevice()                { return device; }
    public long getDeviceHandle()              { return deviceHandle; }
    public VkQueue getQueue()               { return queue; }
    public long getCommandPool()               { return commandPool; }

    private boolean doInit() {
        // LWJGL 3.4.1 auto-loads vulkan-1.dll and creates the global function
        // provider in the VK class static initializer, so VK.create() must NOT
        // be called here (it would throw "Vulkan has already been created").
        // The first active use below triggers the auto-init; a missing DLL
        // surfaces as an ExceptionInInitializerError, caught by start().
        try (MemoryStack stack = stackPush()) {
            // ---- Instance (1.2: external memory + features2 in core) ----
            VkApplicationInfo appInfo = VkApplicationInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_APPLICATION_INFO)
                .pApplicationName(stack.UTF8("VoxelR"))
                .applicationVersion(1)
                .pEngineName(stack.UTF8("VoxelR"))
                .engineVersion(1)
                .apiVersion(VK_API_VERSION_1_2);

            VkInstanceCreateInfo ici = VkInstanceCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                .pApplicationInfo(appInfo);

            // DLSS/NGX needs the external memory/semaphore capability instance
            // extensions. Only request what the loader advertises.
            List<String> wantInstExt = new ArrayList<>();
            if (VoxelRConfig.get().vkDlss) {
                wantInstExt.add("VK_KHR_external_memory_capabilities");
                wantInstExt.add("VK_KHR_external_semaphore_capabilities");
                // NVSDK_NGX_VULKAN_RequiredExtensions reports this instance ext.
                wantInstExt.add("VK_KHR_get_physical_device_properties2");
            }
            if (!wantInstExt.isEmpty()) {
                wantInstExt.retainAll(supportedInstanceExtensions());
                if (!wantInstExt.isEmpty()) {
                    PointerBuffer ppInstExt = stack.mallocPointer(wantInstExt.size());
                    for (String e : wantInstExt) ppInstExt.put(stack.UTF8(e));
                    ppInstExt.flip();
                    ici.ppEnabledExtensionNames(ppInstExt);
                    VoxelRMod.LOGGER.info("[VoxelR][vk] instance extensions for DLSS: {}", wantInstExt);
                }
            }

            PointerBuffer pInstance = memAllocPointer(1);
            int err = VK10.vkCreateInstance(ici, null, pInstance);
            instanceHandle = pInstance.get(0);
            MemoryUtil.memFree(pInstance);
            if (err != VK_SUCCESS || instanceHandle == VK_NULL_HANDLE) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] vkCreateInstance failed: {}", err);
                return false;
            }
            vkInstance = new VkInstance(instanceHandle, ici);

            // ---- Physical device: prefer discrete GPUs with RT ----
            IntBuffer pCount = stack.mallocInt(1);
            err = VK10.vkEnumeratePhysicalDevices(vkInstance, pCount, null);
            if (err != VK_SUCCESS || pCount.get(0) <= 0) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] no physical devices");
                return false;
            }
            PointerBuffer pDevices = memAllocPointer(pCount.get(0));
            err = VK10.vkEnumeratePhysicalDevices(vkInstance, pCount, pDevices);
            if (err != VK_SUCCESS) {
                MemoryUtil.memFree(pDevices);
                return false;
            }

            long best = VK_NULL_HANDLE;
            long bestScore = -1;
            for (int i = 0; i < pCount.get(0); i++) {
                long ph = pDevices.get(i);
                long score = scoreDevice(ph);
                if (score > bestScore) { bestScore = score; best = ph; }
            }
            MemoryUtil.memFree(pDevices);
            if (best == VK_NULL_HANDLE) return false;
            physicalDeviceHandle = best;
            physicalDevice = new VkPhysicalDevice(physicalDeviceHandle, vkInstance);

            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceProperties(physicalDevice, props);
            deviceName = props.deviceNameString();
            discreteGpu = props.deviceType() == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU;
            VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceMemoryProperties(physicalDevice, memProps);
            long deviceLocal = 0;
            for (int i = 0; i < memProps.memoryHeapCount(); i++) {
                if ((memProps.memoryHeaps().get(i).flags() & VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0) {
                    deviceLocal += memProps.memoryHeaps().get(i).size();
                }
            }
            deviceLocalMemBytes = deviceLocal;
            memProps.free();
            VoxelRMod.LOGGER.info("[VoxelR][vk] selected GPU: {} (score {})", deviceName, bestScore);

            // ---- Feature probe: RT + external memory ----
            probeFeatures(stack);

            // ---- Queue family: graphics+compute (P0 uses compute; RT pipelines
            //      are compute-queue compatible). ----
            IntBuffer qCount = stack.mallocInt(1);
            VK10.vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, qCount, null);
            VkQueueFamilyProperties.Buffer qprops = VkQueueFamilyProperties.calloc(qCount.get(0));
            VK10.vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, qCount, qprops);
            queueFamily = -1;
            for (int i = 0; i < qCount.get(0); i++) {
                int flags = qprops.get(i).queueFlags();
                if ((flags & VK_QUEUE_COMPUTE_BIT) != 0) {
                    queueFamily = i;
                    break;
                }
            }
            qprops.free();
            if (queueFamily < 0) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] no compute queue found");
                return false;
            }

            // ---- Device ----
            VkDeviceQueueCreateInfo qci = VkDeviceQueueCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                .queueFamilyIndex(queueFamily)
                .pQueuePriorities(stack.floats(1.0f));
            VkDeviceQueueCreateInfo.Buffer qInfos =
                VkDeviceQueueCreateInfo.calloc(1, stack).put(qci).flip();

            List<String> wantExt = new ArrayList<>();
            wantExt.add(KHRExternalMemoryWin32.VK_KHR_EXTERNAL_MEMORY_WIN32_EXTENSION_NAME);
            if (accelStructure) wantExt.add(KHRAccelerationStructure.VK_KHR_ACCELERATION_STRUCTURE_EXTENSION_NAME);
            if (rayTracingPipeline) wantExt.add(KHRRayTracingPipeline.VK_KHR_RAY_TRACING_PIPELINE_EXTENSION_NAME);
            // Ray-query traces TLAS from a compute pass (P1 RT renderer): needs
            // the AS ext plus buffer device addresses + SPIR-V 1.4 deps. The
            // device rejects unknown extensions, so only request what we probed.
            if (accelStructure) {
                wantExt.add(KHRRayQuery.VK_KHR_RAY_QUERY_EXTENSION_NAME);
                wantExt.add("VK_KHR_buffer_device_address");
                wantExt.add("VK_KHR_spirv_1_4");
                wantExt.add("VK_KHR_shader_float_controls");
            }
            // RT pipeline deps (harmless to request; device rejects if absent,
            // and we only request them when the pipeline feature was offered):
            if (rayTracingPipeline) {
                wantExt.add("VK_KHR_buffer_device_address");
                wantExt.add("VK_KHR_deferred_host_operations");
                wantExt.add("VK_KHR_spirv_1_4");
                wantExt.add("VK_KHR_shader_float_controls");
            }
            wantExt.add("VK_KHR_timeline_semaphore"); // required by the NvPerf queue profiler

            // DLSS/NGX device extensions (interop-only path). Enable only what
            // the device advertises so vkCreateDevice can never fail on an
            // unsupported extension; record what is missing for diagnostics.
            if (VoxelRConfig.get().vkDlss) {
                List<String> have = supportedDeviceExtensions();
                for (String e : new String[] {
                        "VK_KHR_external_memory",
                        "VK_KHR_external_semaphore",
                        "VK_KHR_external_memory_win32",
                        "VK_KHR_external_semaphore_win32",
                        // Exactly what NVSDK_NGX_VULKAN_RequiredExtensions returns.
                        "VK_NVX_binary_import",
                        "VK_NVX_image_view_handle",
                        "VK_KHR_buffer_device_address",
                        "VK_KHR_push_descriptor" }) {
                    if (have.contains(e)) {
                        if (!wantExt.contains(e)) wantExt.add(e);
                        dlssExtensionsEnabled.add(e);
                    } else {
                        dlssExtensionsMissing.add(e);
                    }
                }
            }

            PointerBuffer ppDevExt = stack.mallocPointer(wantExt.size());
            for (String e : wantExt) ppDevExt.put(stack.UTF8(e));
            ppDevExt.flip();

            VkPhysicalDeviceFeatures features = VkPhysicalDeviceFeatures.calloc(stack);
            VkDeviceCreateInfo dci = VkDeviceCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                .pQueueCreateInfos(qInfos)
                .pEnabledFeatures(features)
                .ppEnabledExtensionNames(ppDevExt);

            VkPhysicalDeviceAccelerationStructureFeaturesKHR asf =
                VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(stack)
                    .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_FEATURES_KHR)
                    .accelerationStructure(true);
            VkPhysicalDeviceRayTracingPipelineFeaturesKHR rtpf =
                VkPhysicalDeviceRayTracingPipelineFeaturesKHR.calloc(stack)
                    .sType(KHRRayTracingPipeline.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_TRACING_PIPELINE_FEATURES_KHR)
                    .rayTracingPipeline(true);
            org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR rqf =
                org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR.calloc(stack)
                    .sType(KHRRayQuery.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_QUERY_FEATURES_KHR)
                    .rayQuery(true);
            org.lwjgl.vulkan.VkPhysicalDeviceBufferDeviceAddressFeatures bdaf =
                org.lwjgl.vulkan.VkPhysicalDeviceBufferDeviceAddressFeatures.calloc(stack)
                    .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_BUFFER_DEVICE_ADDRESS_FEATURES)
                    .bufferDeviceAddress(true);
            org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features v12 =
                org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features.calloc(stack)
                    .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES)
                    .timelineSemaphore(true);
            v12.pNext(0);
            bdaf.pNext(v12.address());
            rqf.pNext(bdaf.address());
            rtpf.pNext(rqf.address());
            asf.pNext(rtpf.address());
            dci.pNext(asf.address());

            PointerBuffer pDevice = memAllocPointer(1);
            err = VK10.vkCreateDevice(physicalDevice, dci, null, pDevice);
            deviceHandle = pDevice.get(0);
            MemoryUtil.memFree(pDevice);
            if (err != VK_SUCCESS || deviceHandle == VK_NULL_HANDLE) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] vkCreateDevice failed: {} (RT exts missing?)", err);
                return false;
            }
            device = new VkDevice(deviceHandle, physicalDevice, dci);

            if (VoxelRConfig.get().vkDlss) {
                VoxelRMod.LOGGER.info("[VoxelR][vk] DLSS device extensions enabled: {}", dlssExtensionsEnabled);
                if (!dlssExtensionsMissing.isEmpty()) {
                    VoxelRMod.LOGGER.warn("[VoxelR][vk] DLSS device extensions missing: {}", dlssExtensionsMissing);
                }
            }

            // Queue
            PointerBuffer pQueue = memAllocPointer(1);
            VK10.vkGetDeviceQueue(device, queueFamily, 0, pQueue);
            queue = new VkQueue(pQueue.get(0), device);
            MemoryUtil.memFree(pQueue);

            // Command pool (transient: our submits are short-lived)
VkCommandPoolCreateInfo cpci = VkCommandPoolCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                .flags(VK_COMMAND_POOL_CREATE_TRANSIENT_BIT | VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                .queueFamilyIndex(queueFamily);
            LongBuffer pPool = stack.mallocLong(1);
            err = VK10.vkCreateCommandPool(device, cpci, null, pPool);
            if (err != VK_SUCCESS) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] vkCreateCommandPool failed: {}", err);
                return false;
            }
            commandPool = pPool.get(0);
            return true;
        }
    }

    /** 100 = discrete + RT; higher for RT-capable. */
    private long scoreDevice(long ph) {
        long score = 0;
        try (MemoryStack stack = stackPush()) {
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceProperties(new VkPhysicalDevice(ph, vkInstance), props);
            if (props.deviceType() == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) score += 100;
            VkPhysicalDeviceFeatures2 f2 = VkPhysicalDeviceFeatures2.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2);
            VkPhysicalDeviceAccelerationStructureFeaturesKHR asf =
                VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(stack)
                    .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_FEATURES_KHR);
            VkPhysicalDeviceRayTracingPipelineFeaturesKHR rtpf =
                VkPhysicalDeviceRayTracingPipelineFeaturesKHR.calloc(stack)
                    .sType(KHRRayTracingPipeline.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_TRACING_PIPELINE_FEATURES_KHR);
            rtpf.pNext(0);
            asf.pNext(rtpf.address());
            f2.pNext(asf.address());
            VK11.vkGetPhysicalDeviceFeatures2(new VkPhysicalDevice(ph, vkInstance), f2);
            if (asf.accelerationStructure()) score += 10;
            if (rtpf.rayTracingPipeline()) score += 10;
        } catch (Throwable t) {
            // pre-1.1 device: features2 unsupported â€” score stays low
        }
        return score;
    }

    private void probeFeatures(MemoryStack stack) {
        VkPhysicalDeviceFeatures2 f2 = VkPhysicalDeviceFeatures2.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2);
        VkPhysicalDeviceAccelerationStructureFeaturesKHR asf =
            VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(stack)
                .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_FEATURES_KHR);
        VkPhysicalDeviceRayTracingPipelineFeaturesKHR rtpf =
            VkPhysicalDeviceRayTracingPipelineFeaturesKHR.calloc(stack)
                .sType(KHRRayTracingPipeline.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_TRACING_PIPELINE_FEATURES_KHR);
        rtpf.pNext(0);
        asf.pNext(rtpf.address());
        f2.pNext(asf.address());
        VK11.vkGetPhysicalDeviceFeatures2(physicalDevice, f2);
        accelStructure   = asf.accelerationStructure();
        rayTracingPipeline = rtpf.rayTracingPipeline();

        org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR rqf =
            org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR.calloc(stack)
                .sType(KHRRayQuery.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_QUERY_FEATURES_KHR);
        org.lwjgl.vulkan.VkPhysicalDeviceFeatures2 f2rq = org.lwjgl.vulkan.VkPhysicalDeviceFeatures2.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2);
        f2rq.pNext(rqf.address());
        VK11.vkGetPhysicalDeviceFeatures2(physicalDevice, f2rq);
        rayQuery = rqf.rayQuery();
        f2rq.free();
        rqf.free();

        IntBuffer c = stack.mallocInt(1);
        VK10.vkEnumerateDeviceExtensionProperties(physicalDevice, (String) null, c, null);
        VkExtensionProperties.Buffer ext = VkExtensionProperties.calloc(c.get(0));
        VK10.vkEnumerateDeviceExtensionProperties(physicalDevice, (String) null, c, ext);
        String want = KHRExternalMemoryWin32.VK_KHR_EXTERNAL_MEMORY_WIN32_EXTENSION_NAME;
        for (int i = 0; i < c.get(0); i++) {
            if (want.equals(ext.get(i).extensionNameString())) externalMemWin32 = true;
        }
        ext.free();
        if (!externalMemWin32) missingExtensions.add(want);
    }

    /** Names of all instance extensions the Vulkan loader advertises. */
    private static List<String> supportedInstanceExtensions() {
        try (MemoryStack stack = stackPush()) {
            IntBuffer c = stack.mallocInt(1);
            VK10.vkEnumerateInstanceExtensionProperties((String) null, c, null);
            if (c.get(0) <= 0) return new ArrayList<>();
            VkExtensionProperties.Buffer ext = VkExtensionProperties.calloc(c.get(0));
            VK10.vkEnumerateInstanceExtensionProperties((String) null, c, ext);
            List<String> names = new ArrayList<>(c.get(0));
            for (int i = 0; i < c.get(0); i++) names.add(ext.get(i).extensionNameString());
            ext.free();
            return names;
        }
    }

    /** Names of all device extensions the selected physical device advertises. */
    private List<String> supportedDeviceExtensions() {
        try (MemoryStack stack = stackPush()) {
            IntBuffer c = stack.mallocInt(1);
            VK10.vkEnumerateDeviceExtensionProperties(physicalDevice, (String) null, c, null);
            if (c.get(0) <= 0) return new ArrayList<>();
            VkExtensionProperties.Buffer ext = VkExtensionProperties.calloc(c.get(0));
            VK10.vkEnumerateDeviceExtensionProperties(physicalDevice, (String) null, c, ext);
            List<String> names = new ArrayList<>(c.get(0));
            for (int i = 0; i < c.get(0); i++) names.add(ext.get(i).extensionNameString());
            ext.free();
            return names;
        }
    }

    // ------------------------------------------------------------------
    // Helpers shared by the RT code
    // ------------------------------------------------------------------

    /** Allocate a transient command buffer on the core pool. */
    public long allocCommandBuffer() {
        try (MemoryStack stack = stackPush()) {
            VkCommandBufferAllocateInfo ai = VkCommandBufferAllocateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                .commandPool(commandPool)
                .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                .commandBufferCount(1);
            PointerBuffer p = stack.callocPointer(1);
            int err = VK10.vkAllocateCommandBuffers(device, ai, p);
            if (err != VK_SUCCESS) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] vkAllocateCommandBuffers failed: {}", err);
                return VK_NULL_HANDLE;
            }
            return p.get(0);
        }
    }

    public void freeCommandBuffer(long cmd) {
        if (cmd == VK_NULL_HANDLE) return;
        try (MemoryStack stack = stackPush()) {
            PointerBuffer p = stack.pointers(cmd);
            VK10.vkFreeCommandBuffers(device, commandPool, p);
        }
    }

    /** Submit a single completed command buffer and block until done (P0 sync;
     *  upgraded to external semaphores in P1 when the GL side must not stall). */
    public void submitAndWait(long cmd) {
        submitAndWait(cmd, null);
    }

    public void submitAndWait(long cmd, String label) {
        try (MemoryStack stack = stackPush()) {
            PointerBuffer pCmd = stack.pointers(cmd);
            VkSubmitInfo si = VkSubmitInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                .pCommandBuffers(pCmd);
            int err = VK10.vkQueueSubmit(queue, si, VK_NULL_HANDLE);
            if (err != VK_SUCCESS) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] vkQueueSubmit{} failed: {}", label != null ? "(" + label + ")" : "", err);
                return;
            }
            int werr = VK10.vkQueueWaitIdle(queue);
            if (werr != VK_SUCCESS) {
                VoxelRMod.LOGGER.warn("[VoxelR][vk] vkQueueWaitIdle{} failed: {}", label != null ? "(" + label + ")" : "", werr);
            }
        }
    }

    public synchronized void destroy() {
        if (deviceHandle != VK_NULL_HANDLE) {
            if (commandPool != VK_NULL_HANDLE) VK10.vkDestroyCommandPool(device, commandPool, null);
            VK10.vkDestroyDevice(device, null);
        }
        if (instanceHandle != VK_NULL_HANDLE) VK10.vkDestroyInstance(vkInstance, null);
        instanceHandle = deviceHandle = physicalDeviceHandle = commandPool = VK_NULL_HANDLE;
        instance = null;
        physicalDevice = null;
        device = null;
    }
}

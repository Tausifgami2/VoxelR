package net.balancinglight.voxelr.vk;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.platform.win32.BaseTSD.SIZE_T;
import net.balancinglight.voxelr.VoxelRMod;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkSubmitInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * Phase-0 NVPerf probe: loads NVIDIA's prebuilt nvperf_grfx_host.dll in-process via
 * JNA, verifies the SDK can profile our Vulkan sub-device, and reports the exact
 * instance/device extensions the Range Profiler requires. No C compiler needed.
 *
 * This only proves viability BEFORE we wire the full range-profiler session, so a
 * struct-layout or driver issue surfaces early and isolated instead of inside a
 * huge pipeline.
 */
public final class NvPerfProbe {

    // ---- NVPA_Status ----
    public static final int NVPA_STATUS_SUCCESS = 0;
    public static final int NVPA_STATUS_INSUFFICIENT_PRIVILEGE = 17;

// ---- NVPA_ActivityKind ----
    // The Vulkan host RawCounterConfig takes "one of NVPA_ActivityKind".
    // not needed for the probe.

    // ---------------------------------------------------------------------------
    // Persistent step-1 output, reused by NvPerfCapture (the GPU range-profiler
    // session). Filled at the end of a successful step1ConfigImage().
    // ---------------------------------------------------------------------------
    static NvPerfHost sNvHost;          // keep the JNA Library (DLL) reachable
    static Pointer sMetricsEval;        // MetricsEvaluator (name -> eval-request lookups)
    static Pointer sChipNameMem;        // chip name string (e.g. "GB205")
    static String sChipName;
    static long sDeviceIndex;
    static byte[] sConfigImage;
    static long sConfigImageSize;
    static int sNumPasses;
    static final java.util.List<String> sRawCounterNames = new java.util.ArrayList<>();
    static final java.util.List<String> sMetricNames = new java.util.ArrayList<>();
    static long[] sMetricMetricIndices; // evaluator metric index per accepted metric
    static int[] sMetricMetricTypes;    // evaluator metric type per accepted metric
    static int[] sMetricSubmetrics;     // evaluator submetric per accepted metric

    /** Result of resolving a readable metric name: its index/type in the evaluator
     *  plus the raw-counter dependency names that must be collected to evaluate it. */
    static final class MetricEvalInfo {
        final long metricIndex;
        final int metricType;
        final int submetric;
        final java.util.List<String> rawNames;
        MetricEvalInfo(long metricIndex, int metricType, int submetric, java.util.List<String> rawNames) {
            this.metricIndex = metricIndex;
            this.metricType = metricType;
            this.submetric = submetric;
            this.rawNames = rawNames;
        }
    }

    /** NVPW_InitializeHost / NVPW_InitializeTarget should happen once per process;
     *  the capture session reuses whatever init the probe/step1 already did. */
    private static boolean sHostTargetInitialized;

    private static void ensureHostTargetInit(NvPerfHost nv) {
        if (sHostTargetInitialized) return;
        NvPerfHost.NVPW_InitializeHost_Params ih = new NvPerfHost.NVPW_InitializeHost_Params();
        ih.structSize = new SIZE_T(ih.size());
        ih.pPriv = Pointer.NULL;
        nv.NVPW_InitializeHost(ih);
        NvPerfHost.NVPW_InitializeTarget_Params it = new NvPerfHost.NVPW_InitializeTarget_Params();
        it.structSize = new SIZE_T(it.size());
        it.pPriv = Pointer.NULL;
        nv.NVPW_InitializeTarget(it);
        sHostTargetInitialized = true;
        VoxelRMod.LOGGER.info("[VoxelR][nvperf] NVPW_InitializeHost/Target completed (once)");
    }

    /** Minimal JNA binding to the exported NVPW_* C API we need. */
    public interface NvPerfHost extends Library {

        @Structure.FieldOrder({"structSize", "pPriv"})
        class NVPW_InitializeHost_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
        }

        @Structure.FieldOrder({"structSize", "pPriv"})
        class NVPW_InitializeTarget_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "instance"})
        class NVPW_VK_LoadDriver_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public long instance; // VkInstance
        }

        @Structure.FieldOrder({"structSize", "pPriv", "physicalDevice", "sliIndex", "deviceIndex",
                "instance", "device", "pfnGetInstanceProcAddr", "pfnGetDeviceProcAddr"})
        class NVPW_VK_Device_GetDeviceIndex_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public long physicalDevice;
            public SIZE_T sliIndex;
            public SIZE_T deviceIndex;
            public long instance;
            public long device;
            public Pointer pfnGetInstanceProcAddr;
            public Pointer pfnGetDeviceProcAddr;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "deviceIndex", "isSupported",
                "gpuArchitectureSupportLevel", "sliSupportLevel", "cmpSupportLevel",
                "wslSupportLevel", "skuSupportLevel"})
        class NVPW_VK_Profiler_IsGpuSupported_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public SIZE_T deviceIndex;
            public byte isSupported;          // NVPA_Bool
            public int gpuArchitectureSupportLevel;
            public int sliSupportLevel;
            public int cmpSupportLevel;
            public int wslSupportLevel;
            public int skuSupportLevel;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "ppInstanceExtensionNames",
                "numInstanceExtensionNames", "apiVersion", "isOfficiallySupportedVersion"})
        class NVPW_VK_Profiler_GetRequiredInstanceExtensions_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer ppInstanceExtensionNames; // const char* const*
            public SIZE_T numInstanceExtensionNames;
            public int apiVersion;
            public byte isOfficiallySupportedVersion;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "ppDeviceExtensionNames",
                "numDeviceExtensionNames", "apiVersion", "isOfficiallySupportedVersion",
                "instance", "physicalDevice", "pfnGetInstanceProcAddr"})
        class NVPW_VK_Profiler_GetRequiredDeviceExtensions_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer ppDeviceExtensionNames;
            public SIZE_T numDeviceExtensionNames;
            public int apiVersion;
            public byte isOfficiallySupportedVersion;
            public long instance;
            public long physicalDevice;
            public Pointer pfnGetInstanceProcAddr;
        }

        // ---- Step 1: raw counter config + config image (host-only) ----

        @Structure.FieldOrder({"structSize", "pPriv", "deviceIndex", "pDeviceName", "pChipName"})
        class NVPW_Device_GetNames_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public SIZE_T deviceIndex;
            public Pointer pDeviceName; // const char*
            public Pointer pChipName;   // const char*
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pChipName", "activityKind", "pRawCounterConfig"})
        class NVPW_VK_RawCounterConfig_Create_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pChipName;        // const char*
            public int activityKind;         // NVPA_ActivityKind
            public Pointer pRawCounterConfig; // NVPW_RawCounterConfig* (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRawCounterConfig", "rawCounterRequestStructSize",
                "numRawCounterRequests", "pRawCounterRequests"})
        class NVPW_RawCounterConfig_AddRawCounters_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRawCounterConfig;
            public SIZE_T rawCounterRequestStructSize;
            public SIZE_T numRawCounterRequests;
            public Pointer pRawCounterRequests; // const NVPW_RawCounterRequest*
        }

        // NVPW_RawCounterRequest (strides inside the pRawCounterRequests array)
        // offsets: pPriv(0) pRawCounterName(8) domain(16) keepInstances(20) => struct size 24
        public static final long NVPW_RAW_COUNTER_REQUEST_STRUCT_SIZE = 24;

        // ---- MetricsEvaluator (host-, chip-name based; conversion of metric names) ----

        @Structure.FieldOrder({"structSize", "pPriv", "pChipName", "scratchBufferSize"})
        class NVPW_VK_MetricsEvaluator_CalculateScratchBufferSize_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pChipName;   // const char* (in)
            public SIZE_T scratchBufferSize; // size_t (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pScratchBuffer", "scratchBufferSize",
                "pChipName", "pCounterDataImage", "counterDataImageSize", "pMetricsEvaluator"})
        class NVPW_VK_MetricsEvaluator_Initialize_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pScratchBuffer;      // uint8_t* (in)
            public SIZE_T scratchBufferSize;    // size_t (in)
            public Pointer pChipName;           // const char* (in) or pCounterDataImage
            public Pointer pCounterDataImage;   // const uint8_t* (in, optional)
            public SIZE_T counterDataImageSize; // size_t (in)
            public Pointer pMetricsEvaluator;   // NVPW_MetricsEvaluator* (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pMetricsEvaluator"})
        class NVPW_MetricsEvaluator_Destroy_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pMetricsEvaluator;
        }

        // Enumerates the metric names the evaluator actually recognizes on this chip.
        // Call once; pMetricNames/pMetricNameBeginIndices are pointers INTO the evaluator's
        // own storage (valid until Destroy), pMetricNameBeginIndices[i] is the byte offset
        // into pMetricNames of metric i's NUL-terminated name.
        @Structure.FieldOrder({"structSize", "pPriv", "pMetricsEvaluator", "metricType",
                "pMetricNames", "pMetricNameBeginIndices", "numMetrics"})
        class NVPW_MetricsEvaluator_GetMetricNames_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pMetricsEvaluator;
            public byte metricType;            // NVPW_MetricType (uint8)
            public Pointer pMetricNames;       // const char* (out)
            public Pointer pMetricNameBeginIndices; // const size_t* (out)
            public SIZE_T numMetrics;          // size_t (out)
        }

        // NVPW_MetricType
        public static final int NVPW_METRIC_TYPE_COUNTER = 0;
        public static final int NVPW_METRIC_TYPE_RATIO = 1;
        public static final int NVPW_METRIC_TYPE_THROUGHPUT = 2;
        public static final int NVPW_SUBMETRIC_NONE = 0;
        public static final int NVPW_SUBMETRIC_PCT_OF_PEAK_SUSTAINED_ACTIVE = 15;
        public static final int NVPW_SUBMETRIC_PCT_OF_PEAK_SUSTAINED_ELAPSED = 16;
        public static final int NVPW_SUBMETRIC_PCT = 20;

        // NVPW_MetricEvalRequest struct size = 8 + 1 + 1 + 2 = 12 bytes.
        public static final long NVPW_METRIC_EVAL_REQUEST_STRUCT_SIZE = 12;
        // sizeof(NVPW_MetricEvalRequest) in C = 16 (padded to 8-byte alignment); the SDK
        // uses this as the stride when an array of them is passed.
        public static final long NVPW_METRIC_EVAL_REQUEST_STRIDE = 16;

        // Resolve a metric name -> its type + index (simpler than ConvertMetricName, and
        // returns clean scalar outs instead of a nested struct).
        @Structure.FieldOrder({"structSize", "pPriv", "pMetricsEvaluator", "pMetricName",
                "metricType", "metricIndex"})
        class NVPW_MetricsEvaluator_GetMetricTypeAndIndex_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pMetricsEvaluator;
            public Pointer pMetricName;  // const char* (in)
            public byte metricType;      // NVPW_MetricType (out, uint8)
            public SIZE_T metricIndex;   // size_t (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pMetricsEvaluator", "pMetricName",
                "pMetricEvalRequest", "metricEvalRequestStructSize"})
        class NVPW_MetricsEvaluator_ConvertMetricNameToMetricEvalRequest_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pMetricsEvaluator;
            public Pointer pMetricName;         // const char* (in)
            public Pointer pMetricEvalRequest;  // NVPW_MetricEvalRequest* (out)
            public SIZE_T metricEvalRequestStructSize;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pMetricsEvaluator", "pMetricEvalRequests",
                "numMetricEvalRequests", "metricEvalRequestStructSize", "metricEvalRequestStrideSize",
                "ppRawDependencies", "numRawDependencies", "ppOptionalRawDependencies",
                "numOptionalRawDependencies"})
        class NVPW_MetricsEvaluator_GetMetricRawDependencies_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pMetricsEvaluator;
            public Pointer pMetricEvalRequests;       // const NVPW_MetricEvalRequest* (in)
            public SIZE_T numMetricEvalRequests;      // size_t (in)
            public SIZE_T metricEvalRequestStructSize;
            public SIZE_T metricEvalRequestStrideSize;
            public Pointer ppRawDependencies;         // const char** (inout)
            public SIZE_T numRawDependencies;         // size_t (inout)
            public Pointer ppOptionalRawDependencies; // const char** (inout)
            public SIZE_T numOptionalRawDependencies; // size_t (inout)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRawCounterConfig"})
        class NVPW_RawCounterConfig_GenerateConfigImage_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRawCounterConfig;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRawCounterConfig", "bytesAllocated", "pBuffer", "bytesCopied"})
        class NVPW_RawCounterConfig_GetConfigImage_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRawCounterConfig;
            public SIZE_T bytesAllocated;
            public Pointer pBuffer;    // uint8_t*
            public SIZE_T bytesCopied; // size_t (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRawCounterConfig"})
        class NVPW_RawCounterConfig_Destroy_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRawCounterConfig;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pConfig", "numPasses"})
        class NVPW_Config_GetNumPasses_V2_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pConfig;    // const uint8_t*
            public SIZE_T numPasses;   // size_t (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRawCounterConfig", "numAvailableDomains", "pAvailableDomains"})
        class NVPW_RawCounterConfig_GetAllAvailableRawCounterDomains_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRawCounterConfig;
            public SIZE_T numAvailableDomains;
            public Pointer pAvailableDomains; // NVPW_RawCounterDomain* (int32*)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRawCounterConfig", "numAvailableDomains", "pAvailableDomains"})
        class NVPW_RawCounterConfig_GetAllAvailableCooperativeDomainGroups_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRawCounterConfig;
            public SIZE_T numAvailableDomains;
            public Pointer pAvailableDomains; // uint32_t*
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRawCounterConfig", "domain", "numRawCounters"})
        class NVPW_RawCounterConfig_GetNumRawCounters_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRawCounterConfig;
            public int domain;           // NVPW_RawCounterDomain (enum = int)
            public SIZE_T numRawCounters;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRawCounterConfig", "domain", "rawCounterIndex", "pRawCounterName"})
        class NVPW_RawCounterConfig_GetRawCounterName_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRawCounterConfig;
            public int domain;           // NVPW_RawCounterDomain (enum = int)
            public SIZE_T rawCounterIndex;
            public Pointer pRawCounterName; // const char* (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRawCounterConfig", "numDomains", "pDomains"})
        class NVPW_RawCounterConfig_BeginPassGroup_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRawCounterConfig;
            public SIZE_T numDomains;
            public Pointer pDomains; // const NVPW_RawCounterDomain* (const int32*)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRawCounterConfig", "numDomains", "pDomains"})
        class NVPW_RawCounterConfig_EndPassGroup_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRawCounterConfig;
            public SIZE_T numDomains;
            public Pointer pDomains; // const NVPW_RawCounterDomain* (const int32*)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRawCounterConfig", "domain", "numMemberDomains", "pMemberDomains"})
        class NVPW_RawCounterConfig_CooperativeDomainGroup_GetMemberDomains_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRawCounterConfig;
            public int domain;           // uint32_t
            public SIZE_T numMemberDomains;
            public Pointer pMemberDomains; // NVPW_RawCounterDomain* (int32*)
        }

        int NVPW_InitializeHost(NVPW_InitializeHost_Params pParams);
        int NVPW_InitializeTarget(NVPW_InitializeTarget_Params pParams);
        int NVPW_VK_LoadDriver(NVPW_VK_LoadDriver_Params pParams);
        int NVPW_VK_Device_GetDeviceIndex(NVPW_VK_Device_GetDeviceIndex_Params pParams);
        int NVPW_VK_Profiler_IsGpuSupported(NVPW_VK_Profiler_IsGpuSupported_Params pParams);
        int NVPW_VK_Profiler_GetRequiredInstanceExtensions(NVPW_VK_Profiler_GetRequiredInstanceExtensions_Params pParams);
        int NVPW_VK_Profiler_GetRequiredDeviceExtensions(NVPW_VK_Profiler_GetRequiredDeviceExtensions_Params pParams);
        int NVPW_Device_GetNames(NVPW_Device_GetNames_Params pParams);
        int NVPW_VK_RawCounterConfig_Create(NVPW_VK_RawCounterConfig_Create_Params pParams);
        int NVPW_RawCounterConfig_AddRawCounters(NVPW_RawCounterConfig_AddRawCounters_Params pParams);
        int NVPW_RawCounterConfig_GenerateConfigImage(NVPW_RawCounterConfig_GenerateConfigImage_Params pParams);
        int NVPW_VK_MetricsEvaluator_CalculateScratchBufferSize(NVPW_VK_MetricsEvaluator_CalculateScratchBufferSize_Params pParams);
        int NVPW_VK_MetricsEvaluator_Initialize(NVPW_VK_MetricsEvaluator_Initialize_Params pParams);
        int NVPW_MetricsEvaluator_Destroy(NVPW_MetricsEvaluator_Destroy_Params pParams);
        int NVPW_MetricsEvaluator_ConvertMetricNameToMetricEvalRequest(NVPW_MetricsEvaluator_ConvertMetricNameToMetricEvalRequest_Params pParams);
        int NVPW_MetricsEvaluator_GetMetricRawDependencies(NVPW_MetricsEvaluator_GetMetricRawDependencies_Params pParams);
        int NVPW_MetricsEvaluator_GetMetricNames(NVPW_MetricsEvaluator_GetMetricNames_Params pParams);
        int NVPW_MetricsEvaluator_GetMetricTypeAndIndex(NVPW_MetricsEvaluator_GetMetricTypeAndIndex_Params pParams);
        int NVPW_RawCounterConfig_GetConfigImage(NVPW_RawCounterConfig_GetConfigImage_Params pParams);
        int NVPW_RawCounterConfig_Destroy(NVPW_RawCounterConfig_Destroy_Params pParams);
        int NVPW_Config_GetNumPasses_V2(NVPW_Config_GetNumPasses_V2_Params pParams);
        int NVPW_RawCounterConfig_GetAllAvailableRawCounterDomains(NVPW_RawCounterConfig_GetAllAvailableRawCounterDomains_Params pParams);
        int NVPW_RawCounterConfig_GetAllAvailableCooperativeDomainGroups(NVPW_RawCounterConfig_GetAllAvailableCooperativeDomainGroups_Params pParams);
        int NVPW_RawCounterConfig_GetNumRawCounters(NVPW_RawCounterConfig_GetNumRawCounters_Params pParams);
        int NVPW_RawCounterConfig_GetRawCounterName(NVPW_RawCounterConfig_GetRawCounterName_Params pParams);
        int NVPW_RawCounterConfig_BeginPassGroup(NVPW_RawCounterConfig_BeginPassGroup_Params pParams);
        int NVPW_RawCounterConfig_EndPassGroup(NVPW_RawCounterConfig_EndPassGroup_Params pParams);
        int NVPW_RawCounterConfig_CooperativeDomainGroup_GetMemberDomains(NVPW_RawCounterConfig_CooperativeDomainGroup_GetMemberDomains_Params pParams);

        // ---- Metrics API (takes readable METRIC names, e.g. rtcore__throughput) ----
        @Structure.FieldOrder({"structSize", "pPriv", "activityKind", "pChipName", "pRawMetricsConfig"})
        class NVPW_VK_RawMetricsConfig_Create_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public int activityKind;         // NVPA_ActivityKind
            public Pointer pChipName;        // const char*
            public Pointer pRawMetricsConfig; // NVPA_RawMetricsConfig* (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRawMetricsConfig", "pRawMetricRequests", "numMetricRequests"})
        class NVPW_RawMetricsConfig_AddMetrics_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRawMetricsConfig;
            public Pointer pRawMetricRequests; // const NVPA_RawMetricRequest*
            public SIZE_T numMetricRequests;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRawMetricsConfig", "mergeAllPassGroups"})
        class NVPW_RawMetricsConfig_GenerateConfigImage_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRawMetricsConfig;
            public byte mergeAllPassGroups;    // NVPA_Bool
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRawMetricsConfig", "bytesAllocated", "pBuffer", "bytesCopied"})
        class NVPW_RawMetricsConfig_GetConfigImage_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRawMetricsConfig;
            public SIZE_T bytesAllocated;
            public Pointer pBuffer;    // uint8_t*
            public SIZE_T bytesCopied; // size_t (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRawMetricsConfig"})
        class NVPW_RawMetricsConfig_Destroy_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRawMetricsConfig;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRawMetricsConfig", "numMetrics"})
        class NVPW_RawMetricsConfig_GetNumMetrics_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRawMetricsConfig;
            public SIZE_T numMetrics; // size_t (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRawMetricsConfig", "metricIndex", "pMetricName"})
        class NVPW_RawMetricsConfig_GetMetricProperties_V2_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRawMetricsConfig;
            public SIZE_T metricIndex;
            public Pointer pMetricName; // const char* (out)
        }

        int NVPW_VK_RawMetricsConfig_Create(NVPW_VK_RawMetricsConfig_Create_Params pParams);
        int NVPW_RawMetricsConfig_AddMetrics(NVPW_RawMetricsConfig_AddMetrics_Params pParams);
        int NVPW_RawMetricsConfig_GenerateConfigImage(NVPW_RawMetricsConfig_GenerateConfigImage_Params pParams);
        int NVPW_RawMetricsConfig_GetConfigImage(NVPW_RawMetricsConfig_GetConfigImage_Params pParams);
        int NVPW_RawMetricsConfig_Destroy(NVPW_RawMetricsConfig_Destroy_Params pParams);
        int NVPW_RawMetricsConfig_GetNumMetrics(NVPW_RawMetricsConfig_GetNumMetrics_Params pParams);
        int NVPW_RawMetricsConfig_GetMetricProperties_V2(NVPW_RawMetricsConfig_GetMetricProperties_V2_Params pParams);

        // ==== Vulkan Queue Range-Profiler session (nvperf_vulkan_target.h) ====
        public static final long NVPW_VK_PROFILER_COUNTER_DATA_IMAGE_OPTIONS_STRUCT_SIZE = 36;
        public static final long NVPW_VK_PROFILER_SET_CONFIG_PARAMS_STRUCT_SIZE = 58;

        @Structure.FieldOrder({"structSize", "pCounterDataPrefix", "counterDataPrefixSize",
                "maxNumRanges", "maxNumRangeTreeNodes", "maxRangeNameLength"})
        class NVPW_VK_Profiler_CounterDataImageOptions extends Structure {
            public SIZE_T structSize;
            public Pointer pCounterDataPrefix;   // const uint8_t* (align 8)
            public SIZE_T counterDataPrefixSize;
            public int maxNumRanges;             // uint32_t
            public int maxNumRangeTreeNodes;     // uint32_t
            public int maxRangeNameLength;       // uint32_t
        }

        @Structure.FieldOrder({"structSize", "pPriv", "counterDataImageOptionsSize", "pOptions", "counterDataImageSize"})
        class NVPW_VK_Profiler_CounterDataImage_CalculateSize_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public SIZE_T counterDataImageOptionsSize;
            public Pointer pOptions;
            public SIZE_T counterDataImageSize; // size_t (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "counterDataImageOptionsSize", "pOptions", "counterDataImageSize", "pCounterDataImage"})
        class NVPW_VK_Profiler_CounterDataImage_Initialize_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public SIZE_T counterDataImageOptionsSize;
            public Pointer pOptions;
            public SIZE_T counterDataImageSize;
            public Pointer pCounterDataImage;   // uint8_t* (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "counterDataImageSize", "pCounterDataImage", "counterDataScratchBufferSize"})
        class NVPW_VK_Profiler_CounterDataImage_CalculateScratchBufferSize_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public SIZE_T counterDataImageSize;
            public Pointer pCounterDataImage;
            public SIZE_T counterDataScratchBufferSize; // size_t (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "counterDataImageSize", "pCounterDataImage", "counterDataScratchBufferSize", "pCounterDataScratchBuffer"})
        class NVPW_VK_Profiler_CounterDataImage_InitializeScratchBuffer_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public SIZE_T counterDataImageSize;
            public Pointer pCounterDataImage;
            public SIZE_T counterDataScratchBufferSize;
            public Pointer pCounterDataScratchBuffer; // uint8_t* (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "maxRangesPerPass", "avgRangeNameLength", "traceBufferSize"})
        class NVPW_VK_Profiler_CalcTraceBufferSize_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public SIZE_T maxRangesPerPass;
            public SIZE_T avgRangeNameLength;
            public SIZE_T traceBufferSize; // size_t (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "device", "queue", "numTraceBuffers", "traceBufferSize",
                "maxRangesPerPass", "maxLaunchesPerPass", "instance", "physicalDevice",
                "pfnGetInstanceProcAddr", "pfnGetDeviceProcAddr"})
        class NVPW_VK_Profiler_Queue_BeginSession_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public long device;
            public long queue;
            public SIZE_T numTraceBuffers;
            public SIZE_T traceBufferSize;
            public SIZE_T maxRangesPerPass;
            public SIZE_T maxLaunchesPerPass;
            public long instance;
            public long physicalDevice;
            public Pointer pfnGetInstanceProcAddr;
            public Pointer pfnGetDeviceProcAddr;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "queue", "timeout", "timeoutExpired"})
        class NVPW_VK_Profiler_Queue_EndSession_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public long queue;
            public int timeout;       // uint32_t
            public byte timeoutExpired; // NVPA_Bool (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "queue", "numOperations", "timeout", "timeoutExpired"})
        class NVPW_VK_Queue_ServicePendingGpuOperations_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public long queue;
            public int numOperations; // uint32_t; 0 = run until EndSession
            public int timeout;       // uint32_t
            public byte timeoutExpired; // NVPA_Bool (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "queue", "pConfig", "configSize",
                "minNestingLevel", "numNestingLevels", "passIndex", "targetNestingLevel"})
        class NVPW_VK_Profiler_Queue_SetConfig_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public long queue;
            public Pointer pConfig;    // const uint8_t* (config image, align 8)
            public SIZE_T configSize;
            public short minNestingLevel;  // uint16_t; >= 1
            public short numNestingLevels; // uint16_t; >= 1
            public SIZE_T passIndex;       // 0 for in-app replay
            public short targetNestingLevel; // uint16_t; = minNestingLevel for in-app replay
        }

        @Structure.FieldOrder({"structSize", "pPriv", "queue"})
        class NVPW_VK_Profiler_Queue_BeginPass_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public long queue;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "queue", "passIndex", "targetNestingLevel", "allPassesSubmitted"})
        class NVPW_VK_Profiler_Queue_EndPass_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public long queue;
            public SIZE_T passIndex;        // size_t (out)
            public short targetNestingLevel; // uint16_t (out)
            public byte allPassesSubmitted;  // NVPA_Bool (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "commandBuffer", "pRangeName", "rangeNameLength"})
        class NVPW_VK_Profiler_CommandBuffer_PushRange_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public long commandBuffer;
            public Pointer pRangeName; // const char*
            public SIZE_T rangeNameLength;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "commandBuffer"})
        class NVPW_VK_Profiler_CommandBuffer_PopRange_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public long commandBuffer;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "queue", "counterDataImageSize", "pCounterDataImage",
                "counterDataScratchBufferSize", "pCounterDataScratchBuffer", "numRangesDropped",
                "numTraceBytesDropped", "onePassCollected", "allPassesCollected", "pConfigDecoded", "passIndexDecoded"})
        class NVPW_VK_Profiler_Queue_DecodeCounters_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public long queue;
            public SIZE_T counterDataImageSize;
            public Pointer pCounterDataImage;      // uint8_t* (in/out)
            public SIZE_T counterDataScratchBufferSize;
            public Pointer pCounterDataScratchBuffer; // uint8_t* (in)
            public SIZE_T numRangesDropped;        // size_t (out)
            public SIZE_T numTraceBytesDropped;    // size_t (out)
            public byte onePassCollected;           // NVPA_Bool (out)
            public byte allPassesCollected;         // NVPA_Bool (out)
            public Pointer pConfigDecoded;         // const uint8_t* (out)
            public SIZE_T passIndexDecoded;        // size_t (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pCounterDataBuilder", "pChipName"})
        class NVPW_CounterDataBuilder_Create_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pCounterDataBuilder; // NVPA_CounterDataBuilder* (out)
            public Pointer pChipName;           // const char*
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pCounterDataBuilder"})
        class NVPW_CounterDataBuilder_Destroy_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pCounterDataBuilder;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pCounterDataBuilder", "rawCounterRequestStructSize",
                "numRawCounterRequests", "pRawCounterRequests"})
        class NVPW_CounterDataBuilder_AddRawCounters_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pCounterDataBuilder;
            public SIZE_T rawCounterRequestStructSize; // NVPW_RAW_COUNTER_REQUEST_STRUCT_SIZE
            public SIZE_T numRawCounterRequests;
            public Pointer pRawCounterRequests; // const NVPW_RawCounterRequest*
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pCounterDataBuilder", "bytesAllocated", "pBuffer", "bytesCopied"})
        class NVPW_CounterDataBuilder_GetCounterDataPrefix_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pCounterDataBuilder;
            public SIZE_T bytesAllocated;
            public Pointer pBuffer;  // uint8_t* (out)
            public SIZE_T bytesCopied; // size_t (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pMetricsEvaluator", "pCounterDataImage", "counterDataImageSize"})
        class NVPW_MetricsEvaluator_SetDeviceAttributes_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pMetricsEvaluator;
            public Pointer pCounterDataImage;   // const uint8_t*
            public SIZE_T counterDataImageSize;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pMetricsEvaluator", "pMetricEvalRequests", "numMetricEvalRequests",
                "metricEvalRequestStructSize", "metricEvalRequestStrideSize", "pCounterDataImage",
                "counterDataImageSize", "rangeIndex", "rsvd0050", "pMetricValues"})
        class NVPW_MetricsEvaluator_EvaluateToGpuValues_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pMetricsEvaluator;
            public Pointer pMetricEvalRequests; // const NVPW_MetricEvalRequest*
            public SIZE_T numMetricEvalRequests;
            public SIZE_T metricEvalRequestStructSize;  // NVPW_MetricEvalRequest_STRUCT_SIZE (12)
            public SIZE_T metricEvalRequestStrideSize;  // sizeof(NVPW_MetricEvalRequest) (16)
            public Pointer pCounterDataImage;   // const uint8_t*
            public SIZE_T counterDataImageSize;
            public SIZE_T rangeIndex;           // which range to evaluate
            public int rsvd0050;                // reserved
            public Pointer pMetricValues;       // double* (in: buffer, out: values)
        }

        int NVPW_VK_Profiler_CounterDataImage_CalculateSize(NVPW_VK_Profiler_CounterDataImage_CalculateSize_Params pParams);
        int NVPW_VK_Profiler_CounterDataImage_Initialize(NVPW_VK_Profiler_CounterDataImage_Initialize_Params pParams);
        int NVPW_VK_Profiler_CounterDataImage_CalculateScratchBufferSize(NVPW_VK_Profiler_CounterDataImage_CalculateScratchBufferSize_Params pParams);
        int NVPW_VK_Profiler_CounterDataImage_InitializeScratchBuffer(NVPW_VK_Profiler_CounterDataImage_InitializeScratchBuffer_Params pParams);
        int NVPW_VK_Profiler_CalcTraceBufferSize(NVPW_VK_Profiler_CalcTraceBufferSize_Params pParams);
        int NVPW_VK_Profiler_Queue_BeginSession(NVPW_VK_Profiler_Queue_BeginSession_Params pParams);
        int NVPW_VK_Profiler_Queue_EndSession(NVPW_VK_Profiler_Queue_EndSession_Params pParams);
        int NVPW_VK_Queue_ServicePendingGpuOperations(NVPW_VK_Queue_ServicePendingGpuOperations_Params pParams);
        int NVPW_VK_Profiler_Queue_SetConfig(NVPW_VK_Profiler_Queue_SetConfig_Params pParams);
        int NVPW_VK_Profiler_Queue_BeginPass(NVPW_VK_Profiler_Queue_BeginPass_Params pParams);
        int NVPW_VK_Profiler_Queue_EndPass(NVPW_VK_Profiler_Queue_EndPass_Params pParams);
        int NVPW_VK_Profiler_CommandBuffer_PushRange(NVPW_VK_Profiler_CommandBuffer_PushRange_Params pParams);
        int NVPW_VK_Profiler_CommandBuffer_PopRange(NVPW_VK_Profiler_CommandBuffer_PopRange_Params pParams);
        int NVPW_VK_Profiler_Queue_DecodeCounters(NVPW_VK_Profiler_Queue_DecodeCounters_Params pParams);
        int NVPW_CounterDataBuilder_Create(NVPW_CounterDataBuilder_Create_Params pParams);
        int NVPW_CounterDataBuilder_Destroy(NVPW_CounterDataBuilder_Destroy_Params pParams);
        int NVPW_CounterDataBuilder_AddRawCounters(NVPW_CounterDataBuilder_AddRawCounters_Params pParams);
        int NVPW_CounterDataBuilder_GetCounterDataPrefix(NVPW_CounterDataBuilder_GetCounterDataPrefix_Params pParams);
        int NVPW_MetricsEvaluator_SetDeviceAttributes(NVPW_MetricsEvaluator_SetDeviceAttributes_Params pParams);
        int NVPW_MetricsEvaluator_EvaluateToGpuValues(NVPW_MetricsEvaluator_EvaluateToGpuValues_Params pParams);

        // ==== OpenGL Range-Profiler (nvperf_opengl_target.h) ====
        // One profiling session per GPU: GL and VK sessions must NEVER overlap.
        // All NVPW_OpenGL_Profiler_GraphicsContext_* calls act on the CURRENT GL
        // context, so they must only be invoked from the GL render thread.
        // NVPA_STRUCT_SIZE for structs whose last field is NOT 8-aligned (JNA's
        // Structure.size() is the ALIGNED size, stricter than NVPA_STRUCT_SIZE).
        public static final long NVPW_OPENGL_PROFILER_COUNTER_DATA_IMAGE_OPTIONS_STRUCT_SIZE = 36;
        public static final long NVPW_OPENGL_PROFILER_SET_CONFIG_PARAMS_STRUCT_SIZE = 50;

        @Structure.FieldOrder({"structSize", "pPriv"})
        class NVPW_OpenGL_LoadDriver_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pGraphicsContext"})
        class NVPW_OpenGL_GetCurrentGraphicsContext_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pGraphicsContext; // NVPW_OpenGL_GraphicsContext* (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "sliIndex", "deviceIndex"})
        class NVPW_OpenGL_GraphicsContext_GetDeviceIndex_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public SIZE_T sliIndex;
            public SIZE_T deviceIndex; // size_t (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "deviceIndex", "isSupported",
                "gpuArchitectureSupportLevel", "sliSupportLevel", "cmpSupportLevel",
                "wslSupportLevel", "skuSupportLevel"})
        class NVPW_OpenGL_Profiler_IsGpuSupported_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public SIZE_T deviceIndex;
            public byte isSupported;                 // NVPA_Bool (out)
            public int gpuArchitectureSupportLevel;  // NVPW_GpuArchitectureSupportLevel (out)
            public int sliSupportLevel;              // NVPW_SliSupportLevel (out)
            public int cmpSupportLevel;              // NVPW_CmpSupportLevel (out)
            public int wslSupportLevel;              // NVPW_WslSupportLevel (out)
            public int skuSupportLevel;              // NVPW_SkuSupportLevel (out)
        }

        @Structure.FieldOrder({"structSize", "pCounterDataPrefix", "counterDataPrefixSize",
                "maxNumRanges", "maxNumRangeTreeNodes", "maxRangeNameLength"})
        class NVPW_OpenGL_Profiler_CounterDataImageOptions extends Structure {
            public SIZE_T structSize;
            public Pointer pCounterDataPrefix;   // const uint8_t* (align 8)
            public SIZE_T counterDataPrefixSize;
            public int maxNumRanges;             // uint32_t
            public int maxNumRangeTreeNodes;     // uint32_t
            public int maxRangeNameLength;       // uint32_t
        }

        @Structure.FieldOrder({"structSize", "pPriv", "counterDataImageOptionsSize", "pOptions", "counterDataImageSize"})
        class NVPW_OpenGL_Profiler_CounterDataImage_CalculateSize_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public SIZE_T counterDataImageOptionsSize;
            public Pointer pOptions;             // const NVPW_OpenGL_Profiler_CounterDataImageOptions*
            public SIZE_T counterDataImageSize;  // size_t (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "counterDataImageOptionsSize", "pOptions", "counterDataImageSize", "pCounterDataImage"})
        class NVPW_OpenGL_Profiler_CounterDataImage_Initialize_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public SIZE_T counterDataImageOptionsSize;
            public Pointer pOptions;
            public SIZE_T counterDataImageSize;
            public Pointer pCounterDataImage;    // uint8_t* (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "counterDataImageSize", "pCounterDataImage", "counterDataScratchBufferSize"})
        class NVPW_OpenGL_Profiler_CounterDataImage_CalculateScratchBufferSize_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public SIZE_T counterDataImageSize;
            public Pointer pCounterDataImage;
            public SIZE_T counterDataScratchBufferSize; // size_t (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "counterDataImageSize", "pCounterDataImage", "counterDataScratchBufferSize", "pCounterDataScratchBuffer"})
        class NVPW_OpenGL_Profiler_CounterDataImage_InitializeScratchBuffer_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public SIZE_T counterDataImageSize;
            public Pointer pCounterDataImage;
            public SIZE_T counterDataScratchBufferSize;
            public Pointer pCounterDataScratchBuffer; // uint8_t* (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "maxRangesPerPass", "avgRangeNameLength", "traceBufferSize"})
        class NVPW_OpenGL_Profiler_CalcTraceBufferSize_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public SIZE_T maxRangesPerPass;
            public SIZE_T avgRangeNameLength;
            public SIZE_T traceBufferSize; // size_t (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "numTraceBuffers", "traceBufferSize",
                "maxRangesPerPass", "maxLaunchesPerPass"})
        class NVPW_OpenGL_Profiler_GraphicsContext_BeginSession_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public SIZE_T numTraceBuffers;
            public SIZE_T traceBufferSize;
            public SIZE_T maxRangesPerPass;
            public SIZE_T maxLaunchesPerPass; // UNUSED
        }

        @Structure.FieldOrder({"structSize", "pPriv"})
        class NVPW_OpenGL_Profiler_GraphicsContext_EndSession_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pConfig", "configSize",
                "minNestingLevel", "numNestingLevels", "passIndex", "targetNestingLevel"})
        class NVPW_OpenGL_Profiler_GraphicsContext_SetConfig_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pConfig;    // const uint8_t* (config image, align 8)
            public SIZE_T configSize;
            public short minNestingLevel;  // uint16_t; >= 1
            public short numNestingLevels; // uint16_t; >= 1
            public SIZE_T passIndex;       // 0 for in-app replay
            public short targetNestingLevel; // uint16_t; = minNestingLevel for in-app replay
        }

        @Structure.FieldOrder({"structSize", "pPriv"})
        class NVPW_OpenGL_Profiler_GraphicsContext_BeginPass_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
        }

        @Structure.FieldOrder({"structSize", "pPriv"})
        class NVPW_OpenGL_Profiler_GraphicsContext_EndPass_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pRangeName", "rangeNameLength"})
        class NVPW_OpenGL_Profiler_GraphicsContext_PushRange_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pRangeName;   // const char*
            public SIZE_T rangeNameLength; // 0 => strlen()
        }

        @Structure.FieldOrder({"structSize", "pPriv"})
        class NVPW_OpenGL_Profiler_GraphicsContext_PopRange_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pGraphicsContext", "counterDataImageSize",
                "pCounterDataImage", "counterDataScratchBufferSize", "pCounterDataScratchBuffer",
                "numRangesDropped", "numTraceBytesDropped", "onePassCollected",
                "allPassesCollected", "pConfigDecoded", "passIndexDecoded"})
        class NVPW_OpenGL_Profiler_GraphicsContext_DecodeCounters_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pGraphicsContext;
            public SIZE_T counterDataImageSize;
            public Pointer pCounterDataImage;        // uint8_t* (in/out)
            public SIZE_T counterDataScratchBufferSize;
            public Pointer pCounterDataScratchBuffer; // uint8_t* (in)
            public SIZE_T numRangesDropped;          // size_t (out)
            public SIZE_T numTraceBytesDropped;      // size_t (out)
            public byte onePassCollected;            // NVPA_Bool (out)
            public byte allPassesCollected;          // NVPA_Bool (out)
            public Pointer pConfigDecoded;           // const uint8_t* (out)
            public SIZE_T passIndexDecoded;          // size_t (out)
        }

        // ---- OpenGL host config/evaluator (nvperf_opengl_host.h) ----
        @Structure.FieldOrder({"structSize", "pPriv", "pChipName", "activityKind", "pRawCounterConfig"})
        class NVPW_OpenGL_RawCounterConfig_Create_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pChipName;      // const char*
            public int activityKind;       // NVPA_ActivityKind
            public Pointer pRawCounterConfig; // NVPW_RawCounterConfig* (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pChipName", "scratchBufferSize"})
        class NVPW_OpenGL_MetricsEvaluator_CalculateScratchBufferSize_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pChipName;       // const char*
            public SIZE_T scratchBufferSize; // size_t (out)
        }

        @Structure.FieldOrder({"structSize", "pPriv", "pScratchBuffer", "scratchBufferSize",
                "pChipName", "pCounterDataImage", "counterDataImageSize", "pMetricsEvaluator"})
        class NVPW_OpenGL_MetricsEvaluator_Initialize_Params extends Structure {
            public SIZE_T structSize;
            public Pointer pPriv;
            public Pointer pScratchBuffer;    // uint8_t*
            public SIZE_T scratchBufferSize;
            public Pointer pChipName;         // const char*
            public Pointer pCounterDataImage; // const uint8_t*
            public SIZE_T counterDataImageSize;
            public Pointer pMetricsEvaluator; // NVPW_MetricsEvaluator* (out)
        }

        int NVPW_OpenGL_LoadDriver(NVPW_OpenGL_LoadDriver_Params pParams);
        int NVPW_OpenGL_GetCurrentGraphicsContext(NVPW_OpenGL_GetCurrentGraphicsContext_Params pParams);
        int NVPW_OpenGL_GraphicsContext_GetDeviceIndex(NVPW_OpenGL_GraphicsContext_GetDeviceIndex_Params pParams);
        int NVPW_OpenGL_Profiler_IsGpuSupported(NVPW_OpenGL_Profiler_IsGpuSupported_Params pParams);
        int NVPW_OpenGL_Profiler_CounterDataImage_CalculateSize(NVPW_OpenGL_Profiler_CounterDataImage_CalculateSize_Params pParams);
        int NVPW_OpenGL_Profiler_CounterDataImage_Initialize(NVPW_OpenGL_Profiler_CounterDataImage_Initialize_Params pParams);
        int NVPW_OpenGL_Profiler_CounterDataImage_CalculateScratchBufferSize(NVPW_OpenGL_Profiler_CounterDataImage_CalculateScratchBufferSize_Params pParams);
        int NVPW_OpenGL_Profiler_CounterDataImage_InitializeScratchBuffer(NVPW_OpenGL_Profiler_CounterDataImage_InitializeScratchBuffer_Params pParams);
        int NVPW_OpenGL_Profiler_CalcTraceBufferSize(NVPW_OpenGL_Profiler_CalcTraceBufferSize_Params pParams);
        int NVPW_OpenGL_Profiler_GraphicsContext_BeginSession(NVPW_OpenGL_Profiler_GraphicsContext_BeginSession_Params pParams);
        int NVPW_OpenGL_Profiler_GraphicsContext_EndSession(NVPW_OpenGL_Profiler_GraphicsContext_EndSession_Params pParams);
        int NVPW_OpenGL_Profiler_GraphicsContext_SetConfig(NVPW_OpenGL_Profiler_GraphicsContext_SetConfig_Params pParams);
        int NVPW_OpenGL_Profiler_GraphicsContext_BeginPass(NVPW_OpenGL_Profiler_GraphicsContext_BeginPass_Params pParams);
        int NVPW_OpenGL_Profiler_GraphicsContext_EndPass(NVPW_OpenGL_Profiler_GraphicsContext_EndPass_Params pParams);
        int NVPW_OpenGL_Profiler_GraphicsContext_PushRange(NVPW_OpenGL_Profiler_GraphicsContext_PushRange_Params pParams);
        int NVPW_OpenGL_Profiler_GraphicsContext_PopRange(NVPW_OpenGL_Profiler_GraphicsContext_PopRange_Params pParams);
        int NVPW_OpenGL_Profiler_GraphicsContext_DecodeCounters(NVPW_OpenGL_Profiler_GraphicsContext_DecodeCounters_Params pParams);
        int NVPW_OpenGL_RawCounterConfig_Create(NVPW_OpenGL_RawCounterConfig_Create_Params pParams);
        int NVPW_OpenGL_MetricsEvaluator_CalculateScratchBufferSize(NVPW_OpenGL_MetricsEvaluator_CalculateScratchBufferSize_Params pParams);
        int NVPW_OpenGL_MetricsEvaluator_Initialize(NVPW_OpenGL_MetricsEvaluator_Initialize_Params pParams);
    }

    private NvPerfProbe() {}

    /**
     * Load the NVPerf host DLL. Order: explicit path (VOXELR_NVPERF_DLL) -> jna.library.path
     * -> default name resolution. Returns null (not throwing) if unavailable.
     */
    private static NvPerfHost tryLoad() {
        String explicit = System.getenv("VOXELR_NVPERF_DLL");
        if (explicit != null && !explicit.isEmpty() && new java.io.File(explicit).exists()) {
            try {
                NativeLibrary.addSearchPath("nvperf_grfx_host", new java.io.File(explicit).getParent());
                return Native.load("nvperf_grfx_host", NvPerfHost.class);
            } catch (Throwable t) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf] load via VOXELR_NVPERF_DLL failed: {}", t.toString());
            }
        }
        // Bring-your-own-SDK folder: <game>/voxelr/nvperf_dll.
        try {
            java.nio.file.Path dir = net.balancinglight.voxelr.util.DllFolders.nvperfDir();
            if (java.nio.file.Files.exists(dir.resolve("nvperf_grfx_host.dll"))) {
                NativeLibrary.addSearchPath("nvperf_grfx_host", dir.toString());
            }
        } catch (Throwable ignored) {
        }
        // Fallback: the process working dir, in case a copy sits in the game dir.
        try {
            String wd = System.getProperty("user.dir");
            if (wd != null && new java.io.File(wd, "nvperf_grfx_host.dll").exists()) {
                NativeLibrary.addSearchPath("nvperf_grfx_host", wd);
            }
        } catch (Throwable ignored) {
        }
        return Native.load("nvperf_grfx_host", NvPerfHost.class);
    }


    /** @return true if the SDK loaded and supports this device. */
    public static boolean probe(VulkanCore core) {
        NvPerfHost nv;
        try {
            nv = tryLoad();
        } catch (UnsatisfiedLinkError e) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] failed to load nvperf_grfx_host.dll: {}",
                    e.getMessage());
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] set jna.library.path or VOXELR_NVPERF_DLL to the " +
                    "nvperf_grfx_host.dll location");
            return false;
        }

        // 1) Initialize the host library
        NvPerfHost.NVPW_InitializeHost_Params init = new NvPerfHost.NVPW_InitializeHost_Params();
        init.structSize = new SIZE_T(init.size());
        init.pPriv = Pointer.NULL;
        int st = nv.NVPW_InitializeHost(init);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] NVPW_InitializeHost failed status={}", st);
            return false;
        }
        VoxelRMod.LOGGER.info("[VoxelR][nvperf] NVPW_InitializeHost OK");

        // 1b) Initialize the target (graphics-driver) library. REQUIRED before any
        //     Vulkan driver/extension query; without it NVPW_VK_LoadDriver returns
        //     NVPA_STATUS_NOT_INITIALIZED and the extension queries return
        //     NVPA_STATUS_INVALID_ARGUMENT.
        NvPerfHost.NVPW_InitializeTarget_Params it = new NvPerfHost.NVPW_InitializeTarget_Params();
        it.structSize = new SIZE_T(it.size());
        it.pPriv = Pointer.NULL;
        st = nv.NVPW_InitializeTarget(it);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] NVPW_InitializeTarget failed status={}", st);
            return false;
        }
        VoxelRMod.LOGGER.info("[VoxelR][nvperf] NVPW_InitializeTarget OK");
        sHostTargetInitialized = true;

        long vkInstance = core.getInstance().address();
        long vkPhysicalDevice = core.getPhysicalDevice().address();
        long vkDevice = core.getDevice().address();
        int apiVersion = 0x00402000; // VK_API_VERSION_1_2 = (1<<22)|(2<<12)

        // 2) Load the Vulkan driver interface
        NvPerfHost.NVPW_VK_LoadDriver_Params ldp = new NvPerfHost.NVPW_VK_LoadDriver_Params();
        ldp.structSize = new SIZE_T(ldp.size());
        ldp.pPriv = Pointer.NULL;
        ldp.instance = vkInstance;
        st = nv.NVPW_VK_LoadDriver(ldp);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] NVPW_VK_LoadDriver failed status={}", st);
            return false;
        }
        VoxelRMod.LOGGER.info("[VoxelR][nvperf] NVPW_VK_LoadDriver OK");

        // 3) Map our physical device to a device index
        NvPerfHost.NVPW_VK_Device_GetDeviceIndex_Params gdi =
                new NvPerfHost.NVPW_VK_Device_GetDeviceIndex_Params();
        gdi.structSize = new SIZE_T(gdi.size());
        gdi.pPriv = Pointer.NULL;
        gdi.physicalDevice = vkPhysicalDevice;
        gdi.sliIndex = new SIZE_T(0);
        gdi.deviceIndex = new SIZE_T(0);
        gdi.instance = vkInstance;
        gdi.device = vkDevice;
        gdi.pfnGetInstanceProcAddr = getPfn("vkGetInstanceProcAddr");
        gdi.pfnGetDeviceProcAddr = getPfn("vkGetDeviceProcAddr");
        st = nv.NVPW_VK_Device_GetDeviceIndex(gdi);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] NVPW_VK_Device_GetDeviceIndex failed status={}", st);
            return false;
        }
        long deviceIndex = gdi.deviceIndex.longValue();
        VoxelRMod.LOGGER.info("[VoxelR][nvperf] deviceIndex={}", deviceIndex);

        // 4) Is this GPU supported for profiling?
        NvPerfHost.NVPW_VK_Profiler_IsGpuSupported_Params igs =
                new NvPerfHost.NVPW_VK_Profiler_IsGpuSupported_Params();
        igs.structSize = new SIZE_T(igs.size());
        igs.pPriv = Pointer.NULL;
        igs.deviceIndex = new SIZE_T(deviceIndex);
        igs.isSupported = 0;
        st = nv.NVPW_VK_Profiler_IsGpuSupported(igs);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] NVPW_VK_Profiler_IsGpuSupported failed status={} " +
                    "(profiling permissions? see NVIDIA ERR_NVGPUCTRPERM)", st);
            return false;
        }
        VoxelRMod.LOGGER.info("[VoxelR][nvperf] IsGpuSupported = {} (arch={} sku={})",
                igs.isSupported, igs.gpuArchitectureSupportLevel, igs.skuSupportLevel);
        if (igs.isSupported == 0) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] GPU reported NOT supported for profiling");
            return false;
        }

        // 5) Required instance extensions
        List<String> instExt = getInstanceExtensions(nv, apiVersion);
        VoxelRMod.LOGGER.info("[VoxelR][nvperf] required instance extensions: {}", instExt);

        // 6) Required device extensions (against our real device)
        List<String> devExt = getDeviceExtensions(nv, apiVersion, vkInstance, vkPhysicalDevice);
        VoxelRMod.LOGGER.info("[VoxelR][nvperf] required device extensions: {}", devExt);

        return true;
    }

    /** Resolve a global Vulkan entry-point address via LWJGL's loader function provider. */
    private static Pointer getPfn(String name) {
        try {
            long addr = org.lwjgl.vulkan.VK.getFunctionProvider().getFunctionAddress(name);
            return addr == 0 ? Pointer.NULL : new Pointer(addr);
        } catch (Throwable t) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] resolving {} failed: {}", name, t.toString());
            return Pointer.NULL;
        }
    }

    private static List<String> getInstanceExtensions(NvPerfHost nv, int apiVersion) {
        NvPerfHost.NVPW_VK_Profiler_GetRequiredInstanceExtensions_Params p =
                new NvPerfHost.NVPW_VK_Profiler_GetRequiredInstanceExtensions_Params();
        // NOTE: NVPerf validates structSize strictly. NVPA_STRUCT_SIZE for this struct is
        // offsetOfLastField + sizeof(last) = 36 + 1 = 37, which is LESS than the aligned
        // sizeof (40). Passing the full sizeof makes the target layer return
        // NVPA_STATUS_INVALID_ARGUMENT. Must pass the exact 37.
        p.structSize = new SIZE_T(37);
        p.pPriv = Pointer.NULL;
        p.ppInstanceExtensionNames = Pointer.NULL;
        p.numInstanceExtensionNames = new SIZE_T(0);
        p.apiVersion = apiVersion;
        p.isOfficiallySupportedVersion = 0;
        int st = nv.NVPW_VK_Profiler_GetRequiredInstanceExtensions(p);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] GetRequiredInstanceExtensions status={} (0=ok)", st);
            return List.of();
        }
        if (p.ppInstanceExtensionNames == null) {
            return List.of();
        }
        int count = (int) p.numInstanceExtensionNames.longValue();
        List<String> out = new ArrayList<>();
        Pointer ptr = p.ppInstanceExtensionNames;
        for (int i = 0; i < count; i++) {
            Pointer str = ptr.getPointer(i * Native.POINTER_SIZE);
            if (str != null) out.add(str.getString(0));
        }
        return out;
    }

    // ---- Step 1 (host-only config image) ----
    // NVPA_ActivityKind
    private static final int NVPA_ACTIVITY_KIND_PROFILER = 1;
    // NVPA_STRUCT_SIZE for NVPW_Config_GetNumPasses_V2_Params (last field numPasses at 24) = 32
    private static final long NVPW_CONFIG_GET_NUMPASSES_V2_STRUCT_SIZE = 32;

    /**
     * Step 1: host-only config-image generation. Proves the raw-counter-config
     * struct layouts / host calls work (surfaces a bad struct layout WITHOUT a
     * live GPU session). Logs configImageSize > 0 and numPasses.
     *
     * @param core the Vulkan core (only used to obtain the chip name via deviceIndex)
     * @return the generated config image bytes, or null on failure
     */
    public static byte[] step1ConfigImage(VulkanCore core) {
        NvPerfHost nv;
        try {
            nv = tryLoad();
        } catch (UnsatisfiedLinkError e) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] step1: failed to load nvperf_grfx_host.dll: {}", e.getMessage());
            return null;
        }

        // host + target init (same as probe)
        NvPerfHost.NVPW_InitializeHost_Params init = new NvPerfHost.NVPW_InitializeHost_Params();
        init.structSize = new SIZE_T(init.size());
        init.pPriv = Pointer.NULL;
        if (nv.NVPW_InitializeHost(init) != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] step1: NVPW_InitializeHost failed");
            return null;
        }
        NvPerfHost.NVPW_InitializeTarget_Params it = new NvPerfHost.NVPW_InitializeTarget_Params();
        it.structSize = new SIZE_T(it.size());
        it.pPriv = Pointer.NULL;
        if (nv.NVPW_InitializeTarget(it) != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] step1: NVPW_InitializeTarget failed");
            return null;
        }
        sHostTargetInitialized = true;

        long vkInstance = core.getInstance().address();
        long vkPhysicalDevice = core.getPhysicalDevice().address();
        long vkDevice = core.getDevice().address();

        NvPerfHost.NVPW_VK_LoadDriver_Params ldp = new NvPerfHost.NVPW_VK_LoadDriver_Params();
        ldp.structSize = new SIZE_T(ldp.size());
        ldp.pPriv = Pointer.NULL;
        ldp.instance = vkInstance;
        if (nv.NVPW_VK_LoadDriver(ldp) != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] step1: NVPW_VK_LoadDriver failed");
            return null;
        }

        NvPerfHost.NVPW_VK_Device_GetDeviceIndex_Params gdi = new NvPerfHost.NVPW_VK_Device_GetDeviceIndex_Params();
        gdi.structSize = new SIZE_T(gdi.size());
        gdi.pPriv = Pointer.NULL;
        gdi.physicalDevice = vkPhysicalDevice;
        gdi.sliIndex = new SIZE_T(0);
        gdi.deviceIndex = new SIZE_T(0);
        gdi.instance = vkInstance;
        gdi.device = vkDevice;
        gdi.pfnGetInstanceProcAddr = getPfn("vkGetInstanceProcAddr");
        gdi.pfnGetDeviceProcAddr = getPfn("vkGetDeviceProcAddr");
        if (nv.NVPW_VK_Device_GetDeviceIndex(gdi) != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] step1: NVPW_VK_Device_GetDeviceIndex failed");
            return null;
        }
        long deviceIndex = gdi.deviceIndex.longValue();

        // chip name
        NvPerfHost.NVPW_Device_GetNames_Params gn = new NvPerfHost.NVPW_Device_GetNames_Params();
        gn.structSize = new SIZE_T(gn.size());
        gn.pPriv = Pointer.NULL;
        gn.deviceIndex = new SIZE_T(deviceIndex);
        gn.pDeviceName = Pointer.NULL;
        gn.pChipName = Pointer.NULL;
        int st = nv.NVPW_Device_GetNames(gn);
        if (st != NVPA_STATUS_SUCCESS || gn.pChipName == null) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] step1: NVPW_Device_GetNames status={} (0=ok)", st);
            return null;
        }
        String chipName = gn.pChipName.getString(0);
        String deviceName = gn.pDeviceName != null ? gn.pDeviceName.getString(0) : "?";
        VoxelRMod.LOGGER.info("[VoxelR][nvperf] step1: device='{}' chipName='{}'", deviceName, chipName);

        com.sun.jna.Memory chipNameMem = new com.sun.jna.Memory((long) chipName.length() + 1);
        chipNameMem.setString(0, chipName);

        // 1) create the RawCounterConfig for the profiler activity kind on this chip
        //    (the OFFICIAL RawCounterConfig API, replacing the deprecated RawMetricsConfig).
        NvPerfHost.NVPW_VK_RawCounterConfig_Create_Params cc = new NvPerfHost.NVPW_VK_RawCounterConfig_Create_Params();
        cc.structSize = new SIZE_T(cc.size());
        cc.pPriv = Pointer.NULL;
        cc.pChipName = chipNameMem;
        cc.activityKind = NVPA_ACTIVITY_KIND_PROFILER;
        cc.pRawCounterConfig = Pointer.NULL;
        st = nv.NVPW_VK_RawCounterConfig_Create(cc);
        if (st != NVPA_STATUS_SUCCESS || cc.pRawCounterConfig == Pointer.NULL) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] step1: NVPW_VK_RawCounterConfig_Create status={} (0=ok)", st);
            return null;
        }
        Pointer rawCfg = cc.pRawCounterConfig;

        // 2) build the MetricsEvaluator (host-side, chip-name based). It owns the
        //    mapping from readable METRIC names -> opaque hex raw-counter names.
        NvPerfHost.NVPW_VK_MetricsEvaluator_CalculateScratchBufferSize_Params sbp =
                new NvPerfHost.NVPW_VK_MetricsEvaluator_CalculateScratchBufferSize_Params();
        sbp.structSize = new SIZE_T(sbp.size());
        sbp.pPriv = Pointer.NULL;
        sbp.pChipName = chipNameMem;
        sbp.scratchBufferSize = new SIZE_T(0);
        st = nv.NVPW_VK_MetricsEvaluator_CalculateScratchBufferSize(sbp);
        if (st != NVPA_STATUS_SUCCESS || sbp.scratchBufferSize.longValue() == 0) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] step1: MetricsEvaluator CalculateScratchBufferSize status={}", st);
            return null;
        }
        long scratchSize = sbp.scratchBufferSize.longValue();
        com.sun.jna.Memory scratch = new com.sun.jna.Memory(scratchSize);

        NvPerfHost.NVPW_VK_MetricsEvaluator_Initialize_Params ei = new NvPerfHost.NVPW_VK_MetricsEvaluator_Initialize_Params();
        ei.structSize = new SIZE_T(ei.size());
        ei.pPriv = Pointer.NULL;
        ei.pScratchBuffer = scratch;
        ei.scratchBufferSize = new SIZE_T(scratchSize);
        ei.pChipName = chipNameMem;
        ei.pCounterDataImage = Pointer.NULL;
        ei.counterDataImageSize = new SIZE_T(0);
        ei.pMetricsEvaluator = Pointer.NULL;
        st = nv.NVPW_VK_MetricsEvaluator_Initialize(ei);
        if (st != NVPA_STATUS_SUCCESS || ei.pMetricsEvaluator == Pointer.NULL) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] step1: MetricsEvaluator Initialize status={}", st);
            NvPerfHost.NVPW_RawCounterConfig_Destroy_Params cd0 = new NvPerfHost.NVPW_RawCounterConfig_Destroy_Params();
            cd0.structSize = new SIZE_T(cd0.size());
            cd0.pPriv = Pointer.NULL;
            cd0.pRawCounterConfig = rawCfg;
            nv.NVPW_RawCounterConfig_Destroy(cd0);
            return null;
        }
        Pointer metricsEval = ei.pMetricsEvaluator;

        boolean keepEvaluator = false;
        try {
            // 3) Begin a pass group spanning ALL available counter domains (the
            //    canonical RawCounterConfig configure step), so AddRawCounters accepts
            //    RAW counters scheduled into any domain.
            int[] domains = getAllAvailableDomains(nv, rawCfg);
            if (domains.length == 0) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf] step1: no available counter domains");
                return null;
            }
            com.sun.jna.Memory domainsMem = new com.sun.jna.Memory((long) Integer.BYTES * domains.length);
            domainsMem.write(0, domains, 0, domains.length);

            NvPerfHost.NVPW_RawCounterConfig_BeginPassGroup_Params bpg = new NvPerfHost.NVPW_RawCounterConfig_BeginPassGroup_Params();
            bpg.structSize = new SIZE_T(bpg.size());
            bpg.pPriv = Pointer.NULL;
            bpg.pRawCounterConfig = rawCfg;
            bpg.numDomains = new SIZE_T(domains.length);
            bpg.pDomains = domainsMem;
            st = nv.NVPW_RawCounterConfig_BeginPassGroup(bpg);
            VoxelRMod.LOGGER.info("[VoxelR][nvperf] step1: BeginPassGroup ({} domains) status={} (0=ok)", domains.length, st);
            if (st != NVPA_STATUS_SUCCESS) {
                return null;
            }

            // 3b) Dump EVERY metric name the evaluator recognizes on this chip (across all
            //     metric types) to a CSV + log. This is the ground truth for what
            //     ConvertMetricNameToMetricEvalRequest will accept, so we can pick the real
            //     usable names instead of guessing. Must run while the evaluator is alive.
            step1DumpMetricsNames(nv, metricsEval, chipName);

            // 4) Resolve the readable metric names into their underlying raw-counter
            //    dependency names via the MetricsEvaluator, then add those RAW counters
            //    to the config. This is the piece that was previously fed directly to
            //    AddRawCounters and failed (status=8): the DLL requires the hex names,
            //    which only the MetricsEvaluator can produce.
            String[] candidates = {
                "rtcore__throughput",
                "rtcore__throughput_realtime",
                "smsp__warps_issue_stalled_long_scoreboard",
                "smsp__average_warps_issue_stalled_long_scoreboard_per_issue_active",
                "smsp__warp_issue_stalled_long_scoreboard_per_warp_active",
                "smsp__average_warps_issue_stalled_lg_throttle_per_issue_active",
                "smsp__warp_issue_stalled_lg_throttle_per_warp_active",
                "smsp__average_warps_issue_stalled_mio_throttle_per_issue_active",
                "smsp__warp_issue_stalled_mio_throttle_per_warp_active",
                "smsp__warp_issue_stalled_mio_throttle_pipe_mio_per_warp_active",
                "smsp__average_warps_issue_stalled_math_pipe_throttle_per_issue_active",
                "smsp__warp_issue_stalled_math_pipe_throttle_per_warp_active",
                "smsp__average_warps_issue_stalled_no_instruction_per_issue_active",
                "smsp__warp_issue_stalled_no_instruction_per_warp_active",
                "smsp__average_warps_issue_stalled_barrier_per_issue_active",
                "smsp__warp_issue_stalled_barrier_per_warp_active",
                "smsp__average_warps_issue_stalled_wait_per_issue_active",
                "smsp__warp_issue_stalled_wait_per_warp_active",
                "smsp__average_warps_issue_stalled_short_scoreboard_per_issue_active",
                "smsp__warp_issue_stalled_short_scoreboard_per_warp_active",
                "smsp__average_warps_issue_stalled_not_selected_per_issue_active",
                "smsp__warp_issue_stalled_not_selected_per_warp_active",
                "smsp__average_warps_issue_stalled_tex_throttle_per_issue_active",
                "smsp__warp_issue_stalled_tex_throttle_per_warp_active",
                "smsp__average_warps_issue_stalled_drain_per_issue_active",
                "smsp__average_warps_issue_stalled_sleeping_per_issue_active",
                "smsp__average_warps_issue_stalled_membar_per_issue_active",
                "smsp__average_warps_issue_stalled_misc_per_issue_active",
                "smsp__average_warps_issue_stalled_branch_resolving_per_issue_active",
                "smsp__average_warps_issue_stalled_selected_per_issue_active",
                "smsp__average_warps_issue_stalled_dispatch_stall_per_issue_active",
                "smsp__average_warp_latency_per_inst_issued",
                "smsp__inst_issued_per_issue_active",
                "sm__mio_inst_issued",
                "smsp__average_warps_active_per_issue_active",
                "smsp__issue_active",
                "sm__warps_active",
                "lts__t_bytes",
                "dram__bytes",
                "dram__bytes_op_read",
                "dram__throughput",
                "gpu__dram_throughput",
                "sm__inst_executed_pipe_alu",
                "sm__inst_executed_pipe_fma",
                "sm__inst_executed_pipe_adu",
                "sm__inst_executed_pipe_aluheavy",
                "smsp__average_inst_executed_pipe_lsu_per_warp",
                "smsp__average_inst_executed_pipe_tex_per_warp",
                "tpc__ctas_active",
                "tpc__threads_launched_realtime",
                "sm__average_threads_launched_per_warp",
                "tpc__average_registers_per_thread_shader_cs",
                "tpc__average_sharedmem_bytes_per_cta",
                "smsp__average_warp_latency_issue_stalled_long_scoreboard",
                "smsp__average_warp_latency_issue_stalled_long_scoreboard_pipe_l1tex",
                "smsp__average_warp_latency_issue_stalled_short_scoreboard",
                "smsp__average_warp_latency_issue_stalled_lg_throttle",
                "smsp__average_warp_latency_issue_stalled_mio_throttle",
                "smsp__average_warp_latency_issue_stalled_math_pipe_throttle",
                "smsp__average_warp_latency_issue_stalled_no_instruction",
                "smsp__average_warp_latency_issue_stalled_tex_throttle",
                "l1tex__t_sector_hit_rate",
                "lts__t_sector_hit_rate",
                "smsp__average_inst_executed_per_warp",
                "sm__average_inst_latency_pipe_lsu_mem_lg_cmd_read",
                "sm__average_inst_latency_pipe_lsu_mem_shared_cmd_read",
                "sm__average_inst_latency_pipe_tex_cmd_read",
                "smsp__average_warps_active_per_inst_executed",
                "sm__average_thread_inst_executed_pred_on_per_inst_executed_realtime",
                "smsp__thread_inst_executed_pred_on_per_inst_executed",
                "sm__warps_launched",
                "smsp__average_inst_executed_pipe_uniform_per_warp",
                "smsp__average_inst_executed_pipe_cbu_per_warp",
                "smsp__average_inst_executed_pipe_ipa_per_warp"
            };
            java.util.List<String> addedRaw = new java.util.ArrayList<>();
            java.util.List<String> addedMetrics = new java.util.ArrayList<>();
            java.util.List<MetricEvalInfo> addedEvalInfo = new java.util.ArrayList<>();
            for (String metric : candidates) {
                MetricEvalInfo info = metricToRawDependencyNames(nv, metricsEval, metric);
                if (info == null) {
                    VoxelRMod.LOGGER.info("[VoxelR][nvperf] step1: metric '{}' -> no raw deps (skipped)", metric);
                    continue;
                }
                boolean allOk = true;
                for (String rawName : info.rawNames) {
                    NvPerfHost.NVPW_RawCounterConfig_AddRawCounters_Params add =
                            new NvPerfHost.NVPW_RawCounterConfig_AddRawCounters_Params();
                    add.structSize = new SIZE_T(add.size());
                    add.pPriv = Pointer.NULL;
                    add.pRawCounterConfig = rawCfg;
                    add.rawCounterRequestStructSize = new SIZE_T(NvPerfHost.NVPW_RAW_COUNTER_REQUEST_STRUCT_SIZE);
                    add.numRawCounterRequests = new SIZE_T(1);

                    com.sun.jna.Memory req = new com.sun.jna.Memory(NvPerfHost.NVPW_RAW_COUNTER_REQUEST_STRUCT_SIZE);
                    req.setPointer(0, Pointer.NULL);                  // pPriv
                    com.sun.jna.Memory rawNameMem = new com.sun.jna.Memory((long) rawName.length() + 1);
                    rawNameMem.setString(0, rawName);
                    req.setPointer(8, rawNameMem);                    // pRawCounterName
                    req.setInt(16, 0);                                // domain = NVPW_RAW_COUNTER_DOMAIN_INVALID (auto)
                    req.setByte(20, (byte) 0);                         // keepInstances = false
                    add.pRawCounterRequests = req;

                    int s = nv.NVPW_RawCounterConfig_AddRawCounters(add);
                    VoxelRMod.LOGGER.info("[VoxelR][nvperf] step1: AddRawCounter '{}' (via '{}') status={} (0=ok)", rawName, metric, s);
                    if (s != NVPA_STATUS_SUCCESS) {
                        allOk = false;
                    } else if (!addedRaw.contains(rawName)) {
                        addedRaw.add(rawName);
                    }
                }
                if (allOk) {
                    addedMetrics.add(metric);
                    addedEvalInfo.add(info);
                }
            }
            VoxelRMod.LOGGER.info("[VoxelR][nvperf] step1: {} raw counters added from {} metrics", addedRaw.size(), addedMetrics.size());
            if (addedRaw.isEmpty()) {
                return null;
            }

            // 5) End the pass group (required before generating the config image).
            NvPerfHost.NVPW_RawCounterConfig_EndPassGroup_Params epg = new NvPerfHost.NVPW_RawCounterConfig_EndPassGroup_Params();
            epg.structSize = new SIZE_T(epg.size());
            epg.pPriv = Pointer.NULL;
            epg.pRawCounterConfig = rawCfg;
            epg.numDomains = new SIZE_T(domains.length);
            epg.pDomains = domainsMem;
            st = nv.NVPW_RawCounterConfig_EndPassGroup(epg);
            VoxelRMod.LOGGER.info("[VoxelR][nvperf] step1: EndPassGroup status={} (0=ok)", st);

            // 6) generate the config image
            NvPerfHost.NVPW_RawCounterConfig_GenerateConfigImage_Params gen =
                    new NvPerfHost.NVPW_RawCounterConfig_GenerateConfigImage_Params();
            gen.structSize = new SIZE_T(gen.size());
            gen.pPriv = Pointer.NULL;
            gen.pRawCounterConfig = rawCfg;
            st = nv.NVPW_RawCounterConfig_GenerateConfigImage(gen);
            VoxelRMod.LOGGER.info("[VoxelR][nvperf] step1: GenerateConfigImage status={} (0=ok)", st);
            if (st != NVPA_STATUS_SUCCESS) {
                return null;
            }

            // 7) size query then copy
            NvPerfHost.NVPW_RawCounterConfig_GetConfigImage_Params gq =
                    new NvPerfHost.NVPW_RawCounterConfig_GetConfigImage_Params();
            gq.structSize = new SIZE_T(gq.size());
            gq.pPriv = Pointer.NULL;
            gq.pRawCounterConfig = rawCfg;
            gq.bytesAllocated = new SIZE_T(0);
            gq.pBuffer = Pointer.NULL;
            gq.bytesCopied = new SIZE_T(0);
            st = nv.NVPW_RawCounterConfig_GetConfigImage(gq);
            if (st != NVPA_STATUS_SUCCESS) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf] step1: GetConfigImage(size) status={}", st);
                return null;
            }
            long need = gq.bytesCopied.longValue();
            if (need <= 0) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf] step1: GetConfigImage reported size 0");
                return null;
            }
            VoxelRMod.LOGGER.info("[VoxelR][nvperf] step1: configImageSize={} bytes", need);

            com.sun.jna.Memory buf = new com.sun.jna.Memory(need);
            gq = new NvPerfHost.NVPW_RawCounterConfig_GetConfigImage_Params();
            gq.structSize = new SIZE_T(gq.size());
            gq.pPriv = Pointer.NULL;
            gq.pRawCounterConfig = rawCfg;
            gq.bytesAllocated = new SIZE_T(need);
            gq.pBuffer = buf;
            gq.bytesCopied = new SIZE_T(0);
            st = nv.NVPW_RawCounterConfig_GetConfigImage(gq);
            if (st != NVPA_STATUS_SUCCESS) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf] step1: GetConfigImage(copy) status={}", st);
                return null;
            }

            // 8) number of passes required to collect all requested counters
            byte[] image = buf.getByteArray(0, (int) need);
            VoxelRMod.LOGGER.info("[VoxelR][nvperf] step1: configImage generated ({} bytes) OK", image.length);

            NvPerfHost.NVPW_Config_GetNumPasses_V2_Params npp = new NvPerfHost.NVPW_Config_GetNumPasses_V2_Params();
            npp.structSize = new SIZE_T(NVPW_CONFIG_GET_NUMPASSES_V2_STRUCT_SIZE);
            npp.pPriv = Pointer.NULL;
            npp.pConfig = buf;
            npp.numPasses = new SIZE_T(0);
            st = nv.NVPW_Config_GetNumPasses_V2(npp);
            if (st == NVPA_STATUS_SUCCESS) {
                VoxelRMod.LOGGER.info("[VoxelR][nvperf] step1: NumPasses={} ({} raw counters, {} metrics)", npp.numPasses.longValue(), addedRaw.size(), addedMetrics.size());
            } else {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf] step1: GetNumPasses_V2 status={} (0=ok)", st);
            }

            // persist everything the range-profiler session needs later, so step2 does
            // not have to re-create the evaluator / config. The MetricsEvaluator and the
            // chip-name string must stay alive (native memory), so they are NOT destroyed.
            sNvHost = nv;
            sMetricsEval = metricsEval;
            sChipNameMem = chipNameMem;
            sChipName = chipName;
            sDeviceIndex = deviceIndex;
            sConfigImage = image;
            sConfigImageSize = need;
            sNumPasses = (st == NVPA_STATUS_SUCCESS) ? (int) npp.numPasses.longValue() : -1;
            sRawCounterNames.clear();
            sRawCounterNames.addAll(addedRaw);
            sMetricNames.clear();
            sMetricNames.addAll(addedMetrics);
            long[] idx = new long[addedEvalInfo.size()];
            int[] typ = new int[addedEvalInfo.size()];
            int[] sub = new int[addedEvalInfo.size()];
            for (int i = 0; i < addedEvalInfo.size(); i++) {
                idx[i] = addedEvalInfo.get(i).metricIndex;
                typ[i] = addedEvalInfo.get(i).metricType;
                sub[i] = addedEvalInfo.get(i).submetric;
            }
            sMetricMetricIndices = idx;
            sMetricMetricTypes = typ;
            sMetricSubmetrics = sub;
            keepEvaluator = true;

            VoxelRMod.LOGGER.info("[VoxelR][nvperf] step1: HOST-ONLY CONFIG-IMAGE GENERATION GREEN");
            return image;
        } finally {
            if (!keepEvaluator) {
                NvPerfHost.NVPW_MetricsEvaluator_Destroy_Params md = new NvPerfHost.NVPW_MetricsEvaluator_Destroy_Params();
                md.structSize = new SIZE_T(md.size());
                md.pPriv = Pointer.NULL;
                md.pMetricsEvaluator = metricsEval;
                nv.NVPW_MetricsEvaluator_Destroy(md);
            }

            NvPerfHost.NVPW_RawCounterConfig_Destroy_Params d = new NvPerfHost.NVPW_RawCounterConfig_Destroy_Params();
            d.structSize = new SIZE_T(d.size());
            d.pPriv = Pointer.NULL;
            d.pRawCounterConfig = rawCfg;
            nv.NVPW_RawCounterConfig_Destroy(d);
        }
    }

    /** All available counter domains (int32 NVPW_RawCounterDomain values) for this config. */
    private static int[] getAllAvailableDomains(NvPerfHost nv, Pointer rawCfg) {
        NvPerfHost.NVPW_RawCounterConfig_GetAllAvailableRawCounterDomains_Params q =
                new NvPerfHost.NVPW_RawCounterConfig_GetAllAvailableRawCounterDomains_Params();
        q.structSize = new SIZE_T(q.size());
        q.pPriv = Pointer.NULL;
        q.pRawCounterConfig = rawCfg;
        q.numAvailableDomains = new SIZE_T(0);
        q.pAvailableDomains = Pointer.NULL;
        int s = nv.NVPW_RawCounterConfig_GetAllAvailableRawCounterDomains(q);
        if (s != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] step1: GetAllAvailableRawCounterDomains(size) status={}", s);
            return new int[0];
        }
        long n = q.numAvailableDomains.longValue();
        if (n <= 0) {
            return new int[0];
        }
        com.sun.jna.Memory mem = new com.sun.jna.Memory((long) Integer.BYTES * n);
        NvPerfHost.NVPW_RawCounterConfig_GetAllAvailableRawCounterDomains_Params q2 =
                new NvPerfHost.NVPW_RawCounterConfig_GetAllAvailableRawCounterDomains_Params();
        q2.structSize = new SIZE_T(q2.size());
        q2.pPriv = Pointer.NULL;
        q2.pRawCounterConfig = rawCfg;
        q2.numAvailableDomains = new SIZE_T(n);
        q2.pAvailableDomains = mem;
        s = nv.NVPW_RawCounterConfig_GetAllAvailableRawCounterDomains(q2);
        if (s != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] step1: GetAllAvailableRawCounterDomains(copy) status={}", s);
            return new int[0];
        }
        int[] out = new int[(int) n];
        mem.read(0, out, 0, out.length);
        return out;
    }

    /**
     * Enumerate EVERY metric name the MetricsEvaluator recognizes on this chip, across all
     * three NVPW_MetricType categories (Counter / Ratio / Throughput). Writes the full list
     * to avail_&lt;chip&gt;_metrics.csv.csv and logs a sample, so we can see the REAL usable
     * names (readable or hex) that ConvertMetricNameToMetricEvalRequest will accept.
     * Must be called while the evaluator is alive (the returned pointers point into it).
     */
    private static void step1DumpMetricsNames(NvPerfHost nv, Pointer metricsEval, String chipName) {
        String[] typeNames = { "Counter", "Ratio", "Throughput" };
        java.util.List<String> rows = new java.util.ArrayList<>();
        rows.add("MetricType,MetricName");
        for (int type = NvPerfHost.NVPW_METRIC_TYPE_COUNTER; type <= NvPerfHost.NVPW_METRIC_TYPE_THROUGHPUT; type++) {
            NvPerfHost.NVPW_MetricsEvaluator_GetMetricNames_Params p =
                    new NvPerfHost.NVPW_MetricsEvaluator_GetMetricNames_Params();
            p.structSize = new SIZE_T(p.size());
            p.pPriv = Pointer.NULL;
            p.pMetricsEvaluator = metricsEval;
            p.metricType = (byte) type;
            p.pMetricNames = Pointer.NULL;
            p.pMetricNameBeginIndices = Pointer.NULL;
            p.numMetrics = new SIZE_T(0);
            int st = nv.NVPW_MetricsEvaluator_GetMetricNames(p);
            if (st != NVPA_STATUS_SUCCESS) {
                VoxelRMod.LOGGER.info("[VoxelR][nvperf] dumpNames: type={} GetMetricNames status={} (0=ok)", typeNames[type], st);
                continue;
            }
            long n = p.numMetrics.longValue();
            Pointer names = p.pMetricNames;
            Pointer indices = p.pMetricNameBeginIndices;
            if (n <= 0 || names == null || indices == null) {
                VoxelRMod.LOGGER.info("[VoxelR][nvperf] dumpNames: type={} has {} metrics", typeNames[type], n);
                continue;
            }

            java.util.List<String> namesOfType = new java.util.ArrayList<>();
            for (long i = 0; i < n; i++) {
                long offset = indices.getLong(i * Native.SIZE_T_SIZE);
                String name = names.getString(offset);
                if (name == null || name.isEmpty()) {
                    continue;
                }
                namesOfType.add(name);
                rows.add(typeNames[type] + "," + name);
            }
            VoxelRMod.LOGGER.info("[VoxelR][nvperf] dumpNames: type={} has {} metrics", typeNames[type], namesOfType.size());

            // log a sample so we can eyeball what the names actually look like
            StringBuilder sb = new StringBuilder();
            int show = Math.min(30, namesOfType.size());
            for (int i = 0; i < show; i++) {
                if (sb.length() > 0) sb.append(" | ");
                sb.append(namesOfType.get(i));
            }
            VoxelRMod.LOGGER.info("[VoxelR][nvperf] dumpNames:   sample[{}]: {}", typeNames[type], sb);
        }

        try {
            String path = "avail_" + chipName.toLowerCase() + "_metrics.csv.csv";
            java.io.File f = new java.io.File(path);
            java.io.PrintWriter pw = new java.io.PrintWriter(f, "UTF-8");
            for (String line : rows) pw.println(line);
            pw.close();
            VoxelRMod.LOGGER.info("[VoxelR][nvperf] dumpNames: wrote {} lines to {}", rows.size(), f.getAbsolutePath());
        } catch (Throwable t) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] dumpNames: CSV write failed: {}", t.toString());
        }
    }

    /**
     * A metric value is already rendered as a % when its type is RATIO/THROUGHPUT
     * (probe always requests the pct submetric for those) OR when we explicitly
     * requested a pct-of-peak submetric on a raw counter (e.g. the
     * "smsp__issue_active.avg.pct_of_peak_sustained_active" scheduler metric).
     */
    private static boolean isPctSubmetric(int metricType, int submetric) {
        if (metricType == NvPerfHost.NVPW_METRIC_TYPE_RATIO || metricType == NvPerfHost.NVPW_METRIC_TYPE_THROUGHPUT) {
            return true;
        }
        return submetric == NvPerfHost.NVPW_SUBMETRIC_PCT
                || submetric == NvPerfHost.NVPW_SUBMETRIC_PCT_OF_PEAK_SUSTAINED_ACTIVE
                || submetric == NvPerfHost.NVPW_SUBMETRIC_PCT_OF_PEAK_SUSTAINED_ELAPSED;
    }

    /**
     * Resolve a readable metric name (e.g. "dram__bytes") to the list of raw
     * counter dependency names (opaque strings) required to evaluate it, via the
     * MetricsEvaluator. Uses GetMetricTypeAndIndex to look up the name (returns clean
     * scalar outs, unlike ConvertMetricNameToMetricEvalRequest which returned
     * INVALID_ARGUMENT despite valid names), then builds the NVPW_MetricEvalRequest
     * manually. Returns an empty list if the name is invalid on this chip.
     */
    private static MetricEvalInfo metricToRawDependencyNames(NvPerfHost nv, Pointer metricsEval, String metricName) {
        // 1) name -> metricType + metricIndex
        NvPerfHost.NVPW_MetricsEvaluator_GetMetricTypeAndIndex_Params ti =
                new NvPerfHost.NVPW_MetricsEvaluator_GetMetricTypeAndIndex_Params();
        ti.structSize = new SIZE_T(ti.size());
        ti.pPriv = Pointer.NULL;
        ti.pMetricsEvaluator = metricsEval;
        com.sun.jna.Memory metricNameMem = new com.sun.jna.Memory((long) metricName.length() + 1);
        metricNameMem.setString(0, metricName);
        ti.pMetricName = metricNameMem;
        ti.metricType = 0;
        ti.metricIndex = new SIZE_T(0);
        int st = nv.NVPW_MetricsEvaluator_GetMetricTypeAndIndex(ti);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.info("[VoxelR][nvperf] step1: GetMetricTypeAndIndex '{}' failed status={}", metricName, st);
            return null;
        }
        int metricType = ti.metricType & 0xFF;
        long metricIndex = ti.metricIndex.longValue();

        // 2) For RATIO/THROUGHPUT metrics, evaluate directly as a percentage by asking
        //    for the pct submetric (value comes out already in %). Counters stay NONE.
        //    Suffixed counter names (e.g. "smsp__issue_active.avg.pct_of_peak_sustained_active")
        //    select an explicit submetric; parse the suffix so the request honors it.
        int submetric = NvPerfHost.NVPW_SUBMETRIC_NONE;
        String lower = metricName.toLowerCase();
        if (lower.endsWith(".pct_of_peak_sustained_active")) {
            submetric = NvPerfHost.NVPW_SUBMETRIC_PCT_OF_PEAK_SUSTAINED_ACTIVE;
        } else if (lower.endsWith(".pct_of_peak_sustained_elapsed")) {
            submetric = NvPerfHost.NVPW_SUBMETRIC_PCT_OF_PEAK_SUSTAINED_ELAPSED;
        } else if (metricType == NvPerfHost.NVPW_METRIC_TYPE_RATIO) {
            submetric = NvPerfHost.NVPW_SUBMETRIC_PCT;
        } else if (metricType == NvPerfHost.NVPW_METRIC_TYPE_THROUGHPUT) {
            submetric = NvPerfHost.NVPW_SUBMETRIC_PCT_OF_PEAK_SUSTAINED_ELAPSED;
        }
        VoxelRMod.LOGGER.info("[VoxelR][nvperf] step1: '{}' -> type={} (0=count 1=ratio 2=throughput) submetric={}",
                metricName, metricType, submetric);

        // 2b) build NVPW_MetricEvalRequest manually (no nested-struct conversion needed).
        //     rollupOp = AVG across units; submetric selects the suffix.
        com.sun.jna.Memory metricEval = new com.sun.jna.Memory(NvPerfHost.NVPW_METRIC_EVAL_REQUEST_STRIDE);
        metricEval.setLong(0, metricIndex);            // metricIndex (size_t)
        metricEval.setByte(8, (byte) metricType);      // metricType (NVPW_MetricType)
        metricEval.setByte(9, (byte) 0);               // rollupOp = NVPW_ROLLUP_OP_AVG
        metricEval.setShort(10, (short) submetric);    // submetric

        // 3) count query of raw dependencies
        NvPerfHost.NVPW_MetricsEvaluator_GetMetricRawDependencies_Params q =
                new NvPerfHost.NVPW_MetricsEvaluator_GetMetricRawDependencies_Params();
        q.structSize = new SIZE_T(q.size());
        q.pPriv = Pointer.NULL;
        q.pMetricsEvaluator = metricsEval;
        q.pMetricEvalRequests = metricEval;
        q.numMetricEvalRequests = new SIZE_T(1);
        q.metricEvalRequestStructSize = new SIZE_T(NvPerfHost.NVPW_METRIC_EVAL_REQUEST_STRUCT_SIZE);
        q.metricEvalRequestStrideSize = new SIZE_T(NvPerfHost.NVPW_METRIC_EVAL_REQUEST_STRIDE);
        q.ppRawDependencies = Pointer.NULL;
        q.numRawDependencies = new SIZE_T(0);
        q.ppOptionalRawDependencies = Pointer.NULL;
        q.numOptionalRawDependencies = new SIZE_T(0);
        st = nv.NVPW_MetricsEvaluator_GetMetricRawDependencies(q);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.info("[VoxelR][nvperf] step1: GetMetricRawDependencies(size) '{}' status={}", metricName, st);
            return null;
        }
        long nRaw = q.numRawDependencies.longValue();
        long nOpt = q.numOptionalRawDependencies.longValue();
        if (nRaw == 0 && nOpt == 0) {
            return null;
        }

        com.sun.jna.Memory rawPtrs = new com.sun.jna.Memory((long) Native.POINTER_SIZE * (nRaw + nOpt));
        NvPerfHost.NVPW_MetricsEvaluator_GetMetricRawDependencies_Params q2 =
                new NvPerfHost.NVPW_MetricsEvaluator_GetMetricRawDependencies_Params();
        q2.structSize = new SIZE_T(q2.size());
        q2.pPriv = Pointer.NULL;
        q2.pMetricsEvaluator = metricsEval;
        q2.pMetricEvalRequests = metricEval;
        q2.numMetricEvalRequests = new SIZE_T(1);
        q2.metricEvalRequestStructSize = new SIZE_T(NvPerfHost.NVPW_METRIC_EVAL_REQUEST_STRUCT_SIZE);
        q2.metricEvalRequestStrideSize = new SIZE_T(NvPerfHost.NVPW_METRIC_EVAL_REQUEST_STRIDE);
        q2.ppRawDependencies = rawPtrs;
        q2.numRawDependencies = new SIZE_T(nRaw);
        q2.ppOptionalRawDependencies = rawPtrs.share((long) Native.POINTER_SIZE * nRaw);
        q2.numOptionalRawDependencies = new SIZE_T(nOpt);
        st = nv.NVPW_MetricsEvaluator_GetMetricRawDependencies(q2);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.info("[VoxelR][nvperf] step1: GetMetricRawDependencies(copy) '{}' status={}", metricName, st);
            return null;
        }

        java.util.List<String> names = new java.util.ArrayList<>();
        for (long i = 0; i < nRaw; i++) {
            Pointer p = rawPtrs.getPointer(i * Native.POINTER_SIZE);
            if (p != null) names.add(p.getString(0));
        }
        for (long i = 0; i < nOpt; i++) {
            Pointer p = rawPtrs.getPointer((nRaw + i) * Native.POINTER_SIZE);
            if (p != null) names.add(p.getString(0));
        }
        return new MetricEvalInfo(metricIndex, metricType, submetric, names);
    }

    private static List<String> getDeviceExtensions(NvPerfHost nv, int apiVersion,
            long instance, long physicalDevice) {
        NvPerfHost.NVPW_VK_Profiler_GetRequiredDeviceExtensions_Params p =
                new NvPerfHost.NVPW_VK_Profiler_GetRequiredDeviceExtensions_Params();
        p.structSize = new SIZE_T(p.size());
        p.pPriv = Pointer.NULL;
        p.ppDeviceExtensionNames = Pointer.NULL;
        p.numDeviceExtensionNames = new SIZE_T(0);
        p.apiVersion = apiVersion;
        p.isOfficiallySupportedVersion = 0;
        p.instance = instance;
        p.physicalDevice = physicalDevice;
        p.pfnGetInstanceProcAddr = getPfn("vkGetInstanceProcAddr");
        int st = nv.NVPW_VK_Profiler_GetRequiredDeviceExtensions(p);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] GetRequiredDeviceExtensions status={} (0=ok)", st);
            return List.of();
        }
        if (p.ppDeviceExtensionNames == null) {
            return List.of();
        }
        int count = (int) p.numDeviceExtensionNames.longValue();
        List<String> out = new ArrayList<>();
        Pointer ptr = p.ppDeviceExtensionNames;
        for (int i = 0; i < count; i++) {
            Pointer str = ptr.getPointer(i * Native.POINTER_SIZE);
            if (str != null) out.add(str.getString(0));
        }
return out;
    }

    // ===========================================================================
    // NvPerfCapture: the run-time Vulkan range-profiler GPU session built on the
    // persistent step-1 state (config image, evaluator, raw counter names). Uses
    // queue-level range markers (tiny command buffers) so the WHOLE frame - including
    // the BVH builds frameSource submits on the same queue - lands inside one
    // profiler range per pass.
    // ===========================================================================
    private static final Object CAPTURE_LOCK = new Object();
    private static boolean sessionStarted;
    private static boolean pendingCapture;
    private static boolean sessionActive;
    private static boolean passOpen;
    private static int passIndexDone;
    private static int totalPasses = -1;
    private static boolean captureDone;
    private static Thread spgoThread;
    private static volatile boolean spgoRunning;
    private static Pointer counterDataBuilder;
    private static Pointer counterDataImageMem;
    private static long counterDataImageSize;
    private static Pointer counterDataScratchMem;
    private static long counterDataScratchSize;
    private static Memory configImageMem;
    private static com.sun.jna.Memory evalRequestsMem;
    private static long markerCbPush;
    private static long markerCbPop;
    private static double[] lastGpuValues = new double[0];
    private static double lastGpuFrameMs = Double.NaN;
    private static final java.util.List<Pointer> keepAlive = new java.util.ArrayList<>();
    private static long lastFinishMs; // cooldown guard against rapid re-capture

    // Live per-frame timing captured by the HUD hook (set every frame by callers,
    // read back by the HUD / result line). GPU submit ms = the profiled frame's cost.
    private static volatile double hudFrameMs = 0.0;
    private static volatile double hudGpuMs = 0.0;
    private static volatile int hudFps = 0;
    // Passive nanosecond snapshot written by the caller right before onFrameEnd.
    private static volatile long lastPassSubmitNanos;
    // Session-accumulated averages over the measured passes.
    private static double sumGpuMs = 0.0;
    private static int framesMeasured = 0;
    private static double[] frameTimes = new double[0];  // per-pass GPU frame ms
    private static int capInputFrames = 0;               // how many passes we place in frameTimes

    public static void updateHudTiming(double frameMs, double gpuMs, int fps) {
        hudFrameMs = frameMs;
        hudGpuMs = gpuMs;
        hudFps = fps;
    }
    public static double getHudFrameMs() { return hudFrameMs; }
    public static double getHudGpuMs() { return hudGpuMs; }
    public static int getHudFps() { return hudFps; }
    /** Called by the caller just before onFrameEnd to pass in the frame's submit duration in ns. */
    public static void recordFrameSubmitNanos(long nanos) { lastPassSubmitNanos = nanos; }

    /** F12: request a full GPU hardware capture of the next numPasses frames. */
    public static void requestCapture() {
        synchronized (CAPTURE_LOCK) {
            if (sessionStarted) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture already in progress (pass {}/{})", passIndexDone, totalPasses);
                return;
            }
            if (glPending || glSessionStarted) { // one profiling session per GPU
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf] cannot start VK capture: GL DDA capture active");
                return;
            }
            // Allow 500 ms after a previous finish so the profiler + queue settle fully.
            long now = System.currentTimeMillis();
            if (now - lastFinishMs < 2000) {
                VoxelRMod.LOGGER.info("[VoxelR][nvperf] capture cooling down ({} ms since last finish, need 2000)", now - lastFinishMs);
                return;
            }
            pendingCapture = true;
            captureDone = false;
            VoxelRMod.LOGGER.info("[VoxelR][nvperf] capture requested - will start at the next frame");
        }
    }

    public static boolean captureInProgress() {
        return sessionStarted && !captureDone;
    }

    public static int captureProgress() {
        if (totalPasses <= 0) return 0;
        return Math.min(100, passIndexDone * 100 / totalPasses);
    }

    public static double[] lastGpuValues() { return lastGpuValues; }
    public static double lastGpuFrameMs() { return lastGpuFrameMs; }

    /** Render thread, before the frame's submits. Starts the session on demand and
     *  opens one pass when a capture is pending. */
    public static void onFrameStart(VulkanCore core) {
        if (core == null) return;
        if (sessionStarted && passOpen) return;
        synchronized (CAPTURE_LOCK) {
            if (!sessionStarted && pendingCapture) {
                boolean ok = false;
                try {
                    ok = beginSession(core);
                } catch (Throwable t) {
                    VoxelRMod.LOGGER.warn("[VoxelR][nvperf] beginSession threw: {}", t.toString());
                }
                if (!ok) {
                    pendingCapture = false;
                    return;
                }
                sessionStarted = true;
                pendingCapture = false;
            }
            if (!sessionStarted || passOpen) return;
        }
        if (beginPassForFrame(core)) {
            passOpen = true;
            VoxelRMod.LOGGER.info("[VoxelR][nvperf] pass {}/{} collecting...", passIndexDone + 1, totalPasses);
        }
    }

    /** Render thread, after the frame's submits. PopRange + EndPass + Decode.
     *  Evaluating and closing the session happens once every pass is decoded. */
    public static void onFrameEnd(VulkanCore core) {
        if (core == null) return;
        if (!sessionStarted || !passOpen) return;
        synchronized (CAPTURE_LOCK) {
            // Record this pass's GPU frame time (submit protocol duration) so the
            // result line can report what frame cost the counters were measured over.
            if (frameTimes != null && framesMeasured < capInputFrames) {
                frameTimes[framesMeasured] = lastPassSubmitNanos / 1e6; // ns -> ms
                framesMeasured++;
            }
        }
        endPassForFrame(core);
        passOpen = false;
        synchronized (CAPTURE_LOCK) {
            if (sessionStarted && passIndexDone >= totalPasses) {
                try {
                    finishCapture(core);
                } catch (Throwable t) {
                    VoxelRMod.LOGGER.warn("[VoxelR][nvperf] finishCapture threw: {}", t.toString());
                    sessionStarted = false;
                }
            }
        }
    }

    private static boolean beginSession(VulkanCore core) {
        NvPerfHost nv = sNvHost;
        if (nv == null || sMetricsEval == null || sChipNameMem == null || sConfigImage == null) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: step1 state missing - run step1ConfigImage first");
            return false;
        }
        long vkInstance = core.getInstance().address();
        long vkPhysicalDevice = core.getPhysicalDevice().address();
        long vkDevice = core.getDevice().address();
        long vkQueue = core.getQueue().address();

        ensureHostTargetInit(nv);

        // ---- 1) CounterDataBuilder: prefix for the counter data image ----
        NvPerfHost.NVPW_CounterDataBuilder_Create_Params cdb = new NvPerfHost.NVPW_CounterDataBuilder_Create_Params();
        cdb.structSize = new SIZE_T(cdb.size());
        cdb.pPriv = Pointer.NULL;
        cdb.pChipName = sChipNameMem;
        cdb.pCounterDataBuilder = Pointer.NULL;
        int st = nv.NVPW_CounterDataBuilder_Create(cdb);
        if (st != NVPA_STATUS_SUCCESS || cdb.pCounterDataBuilder == Pointer.NULL) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: CounterDataBuilder_Create status={}", st);
            return false;
        }
        Pointer builder = cdb.pCounterDataBuilder;
        counterDataBuilder = builder;

        int nRaw = sRawCounterNames.size();
        Memory reqs = new Memory(NvPerfHost.NVPW_RAW_COUNTER_REQUEST_STRUCT_SIZE * (long) nRaw);
        for (int i = 0; i < nRaw; i++) {
            long base = i * NvPerfHost.NVPW_RAW_COUNTER_REQUEST_STRUCT_SIZE;
            Memory nameMem = new Memory((long) sRawCounterNames.get(i).length() + 1);
            nameMem.setString(0, sRawCounterNames.get(i));
            keepAlive.add(nameMem);
            reqs.setPointer(base, Pointer.NULL);                       // pPriv
            reqs.setPointer(base + 8, nameMem);                        // pRawCounterName
            reqs.setInt(base + 16, 0);                                 // domain = auto
            reqs.setByte(base + 20, (byte) 0);                         // keepInstances = false
        }
        NvPerfHost.NVPW_CounterDataBuilder_AddRawCounters_Params add = new NvPerfHost.NVPW_CounterDataBuilder_AddRawCounters_Params();
        add.structSize = new SIZE_T(add.size());
        add.pPriv = Pointer.NULL;
        add.pCounterDataBuilder = builder;
        add.rawCounterRequestStructSize = new SIZE_T(NvPerfHost.NVPW_RAW_COUNTER_REQUEST_STRUCT_SIZE);
        add.numRawCounterRequests = new SIZE_T(nRaw);
        add.pRawCounterRequests = reqs;
        st = nv.NVPW_CounterDataBuilder_AddRawCounters(add);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: CounterDataBuilder_AddRawCounters status={}", st);
            return false;
        }
        VoxelRMod.LOGGER.info("[VoxelR][nvperf] capture: {} raw counters added to CounterDataBuilder", nRaw);

        NvPerfHost.NVPW_CounterDataBuilder_GetCounterDataPrefix_Params gp = new NvPerfHost.NVPW_CounterDataBuilder_GetCounterDataPrefix_Params();
        gp.structSize = new SIZE_T(gp.size());
        gp.pPriv = Pointer.NULL;
        gp.pCounterDataBuilder = builder;
        gp.bytesAllocated = new SIZE_T(0);
        gp.pBuffer = Pointer.NULL;
        gp.bytesCopied = new SIZE_T(0);
        VoxelRMod.LOGGER.info("[VoxelR][nvperf] capture: calling GetCounterDataPrefix(size)");
        st = nv.NVPW_CounterDataBuilder_GetCounterDataPrefix(gp);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: GetCounterDataPrefix(size) status={}", st);
            return false;
        }
        long prefixSize = gp.bytesCopied.longValue();
        if (prefixSize <= 0) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: GetCounterDataPrefix size=0");
            return false;
        }
        Memory prefix = new Memory(prefixSize);
        gp = new NvPerfHost.NVPW_CounterDataBuilder_GetCounterDataPrefix_Params();
        gp.structSize = new SIZE_T(gp.size());
        gp.pPriv = Pointer.NULL;
        gp.pCounterDataBuilder = builder;
        gp.bytesAllocated = new SIZE_T(prefixSize);
        gp.pBuffer = prefix;
        gp.bytesCopied = new SIZE_T(0);
        st = nv.NVPW_CounterDataBuilder_GetCounterDataPrefix(gp);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: GetCounterDataPrefix(copy) status={}", st);
            return false;
        }
        keepAlive.add(prefix);

        // ---- 2) CounterDataImage + scratch buffers ----
        // Build NVPW_VK_Profiler_CounterDataImageOptions manually in a Memory:
        // JNA does NOT auto-write (autoWrite) a nested Structure whose pointer is
        // handed to native via another struct's "pOptions" field, so the native side
        // was seeing all-zero fields (NULL prefix) -> Invalid memory access. A raw
        // Memory avoids the auto-write pitfall entirely (same trick as the working
        // NVPW_MetricEvalRequest).
        int numPasses = sNumPasses > 0 ? sNumPasses : 9;
        Memory options = new Memory(NvPerfHost.NVPW_VK_PROFILER_COUNTER_DATA_IMAGE_OPTIONS_STRUCT_SIZE);
        options.setLong(0, NvPerfHost.NVPW_VK_PROFILER_COUNTER_DATA_IMAGE_OPTIONS_STRUCT_SIZE); // structSize
        options.setPointer(8, prefix);                                                        // pCounterDataPrefix
        options.setLong(16, prefixSize);                                                      // counterDataPrefixSize
        options.setInt(24, numPasses);                                                        // maxNumRanges
        options.setInt(28, numPasses);                                                        // maxNumRangeTreeNodes
        options.setInt(32, 64);                                                               // maxRangeNameLength
        keepAlive.add(options);

        NvPerfHost.NVPW_VK_Profiler_CounterDataImage_CalculateSize_Params cds = new NvPerfHost.NVPW_VK_Profiler_CounterDataImage_CalculateSize_Params();
        cds.structSize = new SIZE_T(cds.size());
        cds.pPriv = Pointer.NULL;
        cds.counterDataImageOptionsSize = new SIZE_T(NvPerfHost.NVPW_VK_PROFILER_COUNTER_DATA_IMAGE_OPTIONS_STRUCT_SIZE);
        cds.pOptions = options;
        cds.counterDataImageSize = new SIZE_T(0);
        VoxelRMod.LOGGER.info("[VoxelR][nvperf] capture: prefix={} B, calling CounterDataImage_CalculateSize", prefixSize);
        st = nv.NVPW_VK_Profiler_CounterDataImage_CalculateSize(cds);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: CounterDataImage_CalculateSize status={}", st);
            return false;
        }
        long imgSize = cds.counterDataImageSize.longValue();
        VoxelRMod.LOGGER.info("[VoxelR][nvperf] capture: counterDataImageSize={} B", imgSize);
        Memory img = new Memory(imgSize);

        NvPerfHost.NVPW_VK_Profiler_CounterDataImage_Initialize_Params cdi = new NvPerfHost.NVPW_VK_Profiler_CounterDataImage_Initialize_Params();
        cdi.structSize = new SIZE_T(cdi.size());
        cdi.pPriv = Pointer.NULL;
        cdi.counterDataImageOptionsSize = new SIZE_T(NvPerfHost.NVPW_VK_PROFILER_COUNTER_DATA_IMAGE_OPTIONS_STRUCT_SIZE);
        cdi.pOptions = options;
        cdi.counterDataImageSize = new SIZE_T(imgSize);
        cdi.pCounterDataImage = img;
        st = nv.NVPW_VK_Profiler_CounterDataImage_Initialize(cdi);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: CounterDataImage_Initialize status={}", st);
            return false;
        }

        NvPerfHost.NVPW_VK_Profiler_CounterDataImage_CalculateScratchBufferSize_Params cds2 = new NvPerfHost.NVPW_VK_Profiler_CounterDataImage_CalculateScratchBufferSize_Params();
        cds2.structSize = new SIZE_T(cds2.size());
        cds2.pPriv = Pointer.NULL;
        cds2.counterDataImageSize = new SIZE_T(imgSize);
        cds2.pCounterDataImage = img;
        cds2.counterDataScratchBufferSize = new SIZE_T(0);
        st = nv.NVPW_VK_Profiler_CounterDataImage_CalculateScratchBufferSize(cds2);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: CalculateScratchBufferSize status={}", st);
            return false;
        }
        long scratchSize = cds2.counterDataScratchBufferSize.longValue();
        Memory scratch = new Memory(scratchSize);
        NvPerfHost.NVPW_VK_Profiler_CounterDataImage_InitializeScratchBuffer_Params cdis = new NvPerfHost.NVPW_VK_Profiler_CounterDataImage_InitializeScratchBuffer_Params();
        cdis.structSize = new SIZE_T(cdis.size());
        cdis.pPriv = Pointer.NULL;
        cdis.counterDataImageSize = new SIZE_T(imgSize);
        cdis.pCounterDataImage = img;
        cdis.counterDataScratchBufferSize = new SIZE_T(scratchSize);
        cdis.pCounterDataScratchBuffer = scratch;
        st = nv.NVPW_VK_Profiler_CounterDataImage_InitializeScratchBuffer(cdis);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: InitializeScratchBuffer status={}", st);
            return false;
        }
        keepAlive.add(img);
        keepAlive.add(scratch);
        counterDataImageMem = img;
        counterDataImageSize = imgSize;
        counterDataScratchMem = scratch;
        counterDataScratchSize = scratchSize;

        // ---- 3) trace buffer size ----
        NvPerfHost.NVPW_VK_Profiler_CalcTraceBufferSize_Params tb = new NvPerfHost.NVPW_VK_Profiler_CalcTraceBufferSize_Params();
        tb.structSize = new SIZE_T(tb.size());
        tb.pPriv = Pointer.NULL;
        tb.maxRangesPerPass = new SIZE_T(1);
        tb.avgRangeNameLength = new SIZE_T(32);
        tb.traceBufferSize = new SIZE_T(0);
        st = nv.NVPW_VK_Profiler_CalcTraceBufferSize(tb);
        if (st != NVPA_STATUS_SUCCESS || tb.traceBufferSize.longValue() <= 0) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: CalcTraceBufferSize status={} size={}", st, tb.traceBufferSize.longValue());
            return false;
        }
        long traceSize = tb.traceBufferSize.longValue();

        // ---- 4) begin the queue session ----
        NvPerfHost.NVPW_VK_Profiler_Queue_BeginSession_Params bs = new NvPerfHost.NVPW_VK_Profiler_Queue_BeginSession_Params();
        bs.structSize = new SIZE_T(bs.size());
        bs.pPriv = Pointer.NULL;
        bs.device = vkDevice;
        bs.queue = vkQueue;
        bs.numTraceBuffers = new SIZE_T(numPasses); // one buffer per pass -> BeginPass can never starve for a free buffer
        bs.traceBufferSize = new SIZE_T(traceSize);
        bs.maxRangesPerPass = new SIZE_T(1);
        bs.maxLaunchesPerPass = new SIZE_T(1);
        bs.instance = vkInstance;
        bs.physicalDevice = vkPhysicalDevice;
        bs.pfnGetInstanceProcAddr = getPfn("vkGetInstanceProcAddr");
        bs.pfnGetDeviceProcAddr = getPfn("vkGetDeviceProcAddr");
        st = nv.NVPW_VK_Profiler_Queue_BeginSession(bs);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: Queue_BeginSession status={}", st);
            return false;
        }

        // ---- 5) set the config ----
        configImageMem = new Memory(sConfigImageSize);
        configImageMem.write(0, sConfigImage, 0, sConfigImage.length);
        keepAlive.add(configImageMem);
        NvPerfHost.NVPW_VK_Profiler_Queue_SetConfig_Params sc = new NvPerfHost.NVPW_VK_Profiler_Queue_SetConfig_Params();
        sc.structSize = new SIZE_T(NvPerfHost.NVPW_VK_PROFILER_SET_CONFIG_PARAMS_STRUCT_SIZE);
        sc.pPriv = Pointer.NULL;
        sc.queue = vkQueue;
        sc.pConfig = configImageMem;
        sc.configSize = new SIZE_T(sConfigImageSize);
        sc.minNestingLevel = 1;
        sc.numNestingLevels = 1;
        sc.passIndex = new SIZE_T(0);
        sc.targetNestingLevel = 1;
        st = nv.NVPW_VK_Profiler_Queue_SetConfig(sc);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: Queue_SetConfig status={}", st);
            return false;
        }

        // ---- 6) allocate the two range-marker command buffers ----
        markerCbPush = core.allocCommandBuffer();
        markerCbPop = core.allocCommandBuffer();
        if (markerCbPush == VK10.VK_NULL_HANDLE || markerCbPop == VK10.VK_NULL_HANDLE) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: marker command buffer alloc failed");
            return false;
        }
        passIndexDone = 0;
        totalPasses = numPasses;
        frameTimes = new double[numPasses];
        capInputFrames = numPasses;
        framesMeasured = 0;
        sumGpuMs = 0.0;

        // ---- 7) background GPU-operation service thread ----
        spgoRunning = true;
        spgoThread = new Thread(() -> spgoLoop(nv, vkQueue), "nvperf-spgo");
        spgoThread.setDaemon(true);
        spgoThread.start();

        VoxelRMod.LOGGER.info("[VoxelR][nvperf] capture: session started ({} passes, trace {} B)", numPasses, traceSize);
        return true;
    }

    private static void spgoLoop(NvPerfHost nv, long queue) {
        NvPerfHost.NVPW_VK_Queue_ServicePendingGpuOperations_Params p = new NvPerfHost.NVPW_VK_Queue_ServicePendingGpuOperations_Params();
        p.structSize = new SIZE_T(36);
        p.pPriv = Pointer.NULL;
        p.queue = queue;
        p.numOperations = 0; // block until EndSession; returns on session end
        p.timeout = 0;
        boolean loggedError = false;
        while (spgoRunning) {
            p.timeoutExpired = 0;
            int st = nv.NVPW_VK_Queue_ServicePendingGpuOperations(p);
            if (st != NVPA_STATUS_SUCCESS) {
                if (!loggedError) {
                    VoxelRMod.LOGGER.warn("[VoxelR][nvperf] spgo: ServicePendingGpuOperations status={}", st);
                    loggedError = true;
                }
                try { Thread.sleep(8); } catch (InterruptedException ignored) { }
            }
        }
        // The session that fed us ended. Run one final non-blocking drain so any
        // still-pending GPU ops from the just-ended session are flushed before the
        // render thread tears down and frees the session resources.
        try {
            p.numOperations = 1;
            p.timeout = 100;
            p.timeoutExpired = 0;
            nv.NVPW_VK_Queue_ServicePendingGpuOperations(p);
        } catch (Throwable ignored) { }
    }

    private static boolean beginPassForFrame(VulkanCore core) {
        NvPerfHost nv = sNvHost;
        NvPerfHost.NVPW_VK_Profiler_Queue_BeginPass_Params bp = new NvPerfHost.NVPW_VK_Profiler_Queue_BeginPass_Params();
        bp.structSize = new SIZE_T(bp.size());
        bp.pPriv = Pointer.NULL;
        bp.queue = core.getQueue().address();
        int st = nv.NVPW_VK_Profiler_Queue_BeginPass(bp);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] pass: Queue_BeginPass status={}", st);
            return false;
        }
        return submitMarker(core, true);
    }

    private static void endPassForFrame(VulkanCore core) {
        NvPerfHost nv = sNvHost;
        submitMarker(core, false);
        NvPerfHost.NVPW_VK_Profiler_Queue_EndPass_Params ep = new NvPerfHost.NVPW_VK_Profiler_Queue_EndPass_Params();
        ep.structSize = new SIZE_T(ep.size());
        ep.pPriv = Pointer.NULL;
        ep.queue = core.getQueue().address();
        int st = nv.NVPW_VK_Profiler_Queue_EndPass(ep);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] pass: Queue_EndPass status={}", st);
        }

        NvPerfHost.NVPW_VK_Profiler_Queue_DecodeCounters_Params dc = decodeCounters(core);
        VoxelRMod.LOGGER.info("[VoxelR][nvperf] pass {}/{} decoded: onePassCollected={} allPassesCollected={} droppedRanges={} droppedTraceBytes={} passIndexDecoded={}",
                passIndexDone + 1, totalPasses, dc.onePassCollected, dc.allPassesCollected,
                dc.numRangesDropped.longValue(), dc.numTraceBytesDropped.longValue(), dc.passIndexDecoded.longValue());
        passIndexDone++;
        // Trace buffers are double-buffered: the final pass's counters only show up on an
        // extra DecodeCounters call. Drain until the profiler reports all passes decoded.
        if (passIndexDone >= totalPasses && dc.allPassesCollected == 0) {
            int maxExtra = totalPasses + 2;
            for (int extra = 0; extra < maxExtra && dc.allPassesCollected == 0; extra++) {
                dc = decodeCounters(core);
                VoxelRMod.LOGGER.info("[VoxelR][nvperf] drain ({}): onePassCollected={} allPassesCollected={} passIndexDecoded={}",
                        extra + 1, dc.onePassCollected, dc.allPassesCollected, dc.passIndexDecoded.longValue());
            }
        }
    }

    private static NvPerfHost.NVPW_VK_Profiler_Queue_DecodeCounters_Params decodeCounters(VulkanCore core) {
        NvPerfHost.NVPW_VK_Profiler_Queue_DecodeCounters_Params dc = new NvPerfHost.NVPW_VK_Profiler_Queue_DecodeCounters_Params();
        dc.structSize = new SIZE_T(dc.size());
        dc.pPriv = Pointer.NULL;
        dc.queue = core.getQueue().address();
        dc.counterDataImageSize = new SIZE_T(counterDataImageSize);
        dc.pCounterDataImage = counterDataImageMem;
        dc.counterDataScratchBufferSize = new SIZE_T(counterDataScratchSize);
        dc.pCounterDataScratchBuffer = counterDataScratchMem;
        int st = sNvHost.NVPW_VK_Profiler_Queue_DecodeCounters(dc);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] pass: Queue_DecodeCounters status={}", st);
        }
        return dc;
    }

    private static void finishCapture(VulkanCore core) {
        NvPerfHost nv = sNvHost;
        int n = sMetricNames.size();
        double[] values = new double[n];
        Memory valMem = new Memory(8L * n);
        keepAlive.add(valMem);

        // rebuild the eval-request table from the persistent step-1 resolution.
        evalRequestsMem = new Memory(NvPerfHost.NVPW_METRIC_EVAL_REQUEST_STRIDE * (long) n);
        for (int i = 0; i < n; i++) {
            long base = i * NvPerfHost.NVPW_METRIC_EVAL_REQUEST_STRIDE;
            evalRequestsMem.setLong(base, sMetricMetricIndices[i]);
            evalRequestsMem.setByte(base + 8, (byte) sMetricMetricTypes[i]);
            evalRequestsMem.setByte(base + 9, (byte) 0);    // rollupOp = AVG
            evalRequestsMem.setShort(base + 10, (short) sMetricSubmetrics[i]);
        }
        keepAlive.add(evalRequestsMem);

        NvPerfHost.NVPW_MetricsEvaluator_SetDeviceAttributes_Params sd = new NvPerfHost.NVPW_MetricsEvaluator_SetDeviceAttributes_Params();
        sd.structSize = new SIZE_T(sd.size());
        sd.pPriv = Pointer.NULL;
        sd.pMetricsEvaluator = sMetricsEval;
        sd.pCounterDataImage = counterDataImageMem;
        sd.counterDataImageSize = new SIZE_T(counterDataImageSize);
        int st = nv.NVPW_MetricsEvaluator_SetDeviceAttributes(sd);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: SetDeviceAttributes status={}", st);
        }

        NvPerfHost.NVPW_MetricsEvaluator_EvaluateToGpuValues_Params ev = new NvPerfHost.NVPW_MetricsEvaluator_EvaluateToGpuValues_Params();
        ev.structSize = new SIZE_T(ev.size());
        ev.pPriv = Pointer.NULL;
        ev.pMetricsEvaluator = sMetricsEval;
        ev.pMetricEvalRequests = evalRequestsMem;
        ev.numMetricEvalRequests = new SIZE_T(n);
        ev.metricEvalRequestStructSize = new SIZE_T(NvPerfHost.NVPW_METRIC_EVAL_REQUEST_STRUCT_SIZE);
        ev.metricEvalRequestStrideSize = new SIZE_T(NvPerfHost.NVPW_METRIC_EVAL_REQUEST_STRIDE);
        ev.pCounterDataImage = counterDataImageMem;
        ev.counterDataImageSize = new SIZE_T(counterDataImageSize);
        ev.rangeIndex = new SIZE_T(0);
        ev.pMetricValues = valMem;
        st = nv.NVPW_MetricsEvaluator_EvaluateToGpuValues(ev);
        if (st == NVPA_STATUS_SUCCESS) {
            valMem.read(0, values, 0, n);
            lastGpuValues = values;

            // Average GPU frame time over the measured passes.
            double avgGpuMs = 0.0;
            int measured = Math.min(framesMeasured, capInputFrames);
            if (measured > 0) {
                for (int i = 0; i < measured; i++) avgGpuMs += frameTimes[i];
                avgGpuMs /= measured;
            } else {
                avgGpuMs = Double.NaN;
            }
            lastGpuFrameMs = avgGpuMs;

            StringBuilder sb = new StringBuilder();
            if (!Double.isNaN(avgGpuMs)) {
                sb.append("frame=GPU ").append(String.format("%.3f", avgGpuMs)).append(" ms");
            } else {
                sb.append("frame=GPU n/a");
            }
            for (int i = 0; i < n; i++) {
                sb.append(", ");
                int type = (sMetricMetricTypes[i] & 0xFF);
                sb.append(sMetricNames.get(i)).append('=');
                if (isPctSubmetric(type, sMetricSubmetrics[i])) {
                    // we requested the pct submetric -> evaluator returns the value ALREADY in %
                    double v = values[i];
                    if (Double.isNaN(v)) {
                        sb.append("n/a");
                    } else {
                        sb.append(String.format("%.2f%%", v));
                    }
                } else {
                    sb.append(String.format("%.4g", values[i]));
                }
            }
            VoxelRMod.LOGGER.info("[VoxelR][nvperf] capture RESULT: {}", sb);
        } else {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: EvaluateToGpuValues status={}", st);
        }

        if (counterDataBuilder != Pointer.NULL) {
            // Sanity check that the previous session's session state has not leaked.
            if (!sessionActive) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: counterDataBuilder alive but session was inactive");
            }
        }
        // Stop the SPGO service loop BEFORE EndSession. The loop only unblocks on
        // EndSession, and by flipping the flag first the thread exits immediately when
        // it wakes instead of re-entering ServicePendingGpuOperations against the
        // ended session (which previously produced a spurious status=19 and, more
        // importantly, left a window where the thread could touch session memory after
        // it was freed -> use-after-free on a *second* capture).
        spgoRunning = false;
        NvPerfHost.NVPW_VK_Profiler_Queue_EndSession_Params es = new NvPerfHost.NVPW_VK_Profiler_Queue_EndSession_Params();
        es.structSize = new SIZE_T(es.size());
        es.pPriv = Pointer.NULL;
        es.queue = core.getQueue().address();
        es.timeout = 3000;
        es.timeoutExpired = 0;
        st = nv.NVPW_VK_Profiler_Queue_EndSession(es);
        VoxelRMod.LOGGER.info("[VoxelR][nvperf] capture: EndSession status={} timeoutExpired={} (0=ok)", st, es.timeoutExpired);

        // Wait for the SPGO thread to ACTUALLY terminate (polling join) so we never
        // free session memory while it is still executing inside the NvPerf SDK.
        if (spgoThread != null) {
            long deadline = System.currentTimeMillis() + 8000;
            while (spgoThread.isAlive() && System.currentTimeMillis() < deadline) {
                try { spgoThread.join(50); } catch (InterruptedException ignored) { }
            }
            if (spgoThread.isAlive()) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: spgo thread still alive after 8s; proceeding (possible leak)");
            }
            spgoThread = null;
        }

        // Drain and fully re-sync the GPU so a brand new session can begin safely.
        int waitErr = VK10.vkDeviceWaitIdle(core.getDevice());
        if (waitErr != VK10.VK_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] capture: vkDeviceWaitIdle status={}", waitErr);
        }

        if (counterDataBuilder != Pointer.NULL) {
            NvPerfHost.NVPW_CounterDataBuilder_Destroy_Params d = new NvPerfHost.NVPW_CounterDataBuilder_Destroy_Params();
            d.structSize = new SIZE_T(d.size());
            d.pPriv = Pointer.NULL;
            d.pCounterDataBuilder = counterDataBuilder;
            nv.NVPW_CounterDataBuilder_Destroy(d);
            counterDataBuilder = Pointer.NULL;
        }
        if (markerCbPush != VK10.VK_NULL_HANDLE) { core.freeCommandBuffer(markerCbPush); markerCbPush = VK10.VK_NULL_HANDLE; }
        if (markerCbPop != VK10.VK_NULL_HANDLE) { core.freeCommandBuffer(markerCbPop); markerCbPop = VK10.VK_NULL_HANDLE; }
        // Free all native Memory. The range-name Memory created per-submit is freed here,
        // after EndSession/vkDeviceWaitIdle guarantee the profiler is done with it.
        for (Pointer p : keepAlive) {
            if (p instanceof com.sun.jna.Memory) {
                try { ((com.sun.jna.Memory) p).close(); } catch (Throwable ignored) { }
            }
        }
        keepAlive.clear();
        counterDataImageMem = null;
        counterDataScratchMem = null;
        configImageMem = null;
        evalRequestsMem = null;
        captureDone = true;
        sessionActive = false;
        sessionStarted = false; // allow a new capture later
        lastFinishMs = System.currentTimeMillis();
    }

    /** Record and submit a single "frame" range-marker command buffer. Push before the
     *  frame's submits, Pop (blocking) after so the profiler sees exactly one range
     *  spanning all queue work of the frame. */
    private static boolean submitMarker(VulkanCore core, boolean push) {
        long cmd = push ? markerCbPush : markerCbPop;
        if (cmd == VK10.VK_NULL_HANDLE) return false;
        NvPerfHost nv = sNvHost;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkCommandBuffer cb = new VkCommandBuffer(cmd, core.getDevice());
            VkCommandBufferBeginInfo bi = VkCommandBufferBeginInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            int err = VK10.vkBeginCommandBuffer(cb, bi);
            if (err != VK10.VK_SUCCESS) return false;
            if (push) {
                NvPerfHost.NVPW_VK_Profiler_CommandBuffer_PushRange_Params p = new NvPerfHost.NVPW_VK_Profiler_CommandBuffer_PushRange_Params();
                p.structSize = new SIZE_T(p.size());
                p.pPriv = Pointer.NULL;
                p.commandBuffer = cmd;
                com.sun.jna.Memory nameMem = new com.sun.jna.Memory(6);
                nameMem.setString(0, "frame");
                p.pRangeName = nameMem;
                p.rangeNameLength = new SIZE_T(5);
                int st = nv.NVPW_VK_Profiler_CommandBuffer_PushRange(p);
                nameMem.close();
                if (st != NVPA_STATUS_SUCCESS) {
                    VoxelRMod.LOGGER.warn("[VoxelR][nvperf] push: CommandBuffer_PushRange status={}", st);
                }
            } else {
                NvPerfHost.NVPW_VK_Profiler_CommandBuffer_PopRange_Params p = new NvPerfHost.NVPW_VK_Profiler_CommandBuffer_PopRange_Params();
                p.structSize = new SIZE_T(p.size());
                p.pPriv = Pointer.NULL;
                p.commandBuffer = cmd;
                int st = nv.NVPW_VK_Profiler_CommandBuffer_PopRange(p);
                if (st != NVPA_STATUS_SUCCESS) {
                    VoxelRMod.LOGGER.warn("[VoxelR][nvperf] pop: CommandBuffer_PopRange status={}", st);
                }
            }
            VK10.vkEndCommandBuffer(cb);

            PointerBuffer pCmd = stack.pointers(cmd);
            VkSubmitInfo si = VkSubmitInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                .pCommandBuffers(pCmd);
            err = VK10.vkQueueSubmit(core.getQueue(), si, VK10.VK_NULL_HANDLE);
            if (err != VK10.VK_SUCCESS) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf] vkQueueSubmit(marker) failed: {}", err);
                return false;
            }
            if (!push) {
                int werr = VK10.vkQueueWaitIdle(core.getQueue());
                if (werr != VK10.VK_SUCCESS) {
                    VoxelRMod.LOGGER.warn("[VoxelR][nvperf] vkQueueWaitIdle(marker) failed: {}", werr);
                }
            }
        } catch (Throwable t) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf] submitMarker threw: {}", t.toString());
            return false;
        }
        return true;
    }

    // ===========================================================================
    // OpenGL (DDA march) range-profiler session.
    //
    // Mirrors the VK session flow but on the GL render thread using the
    // NVPW_OpenGL_* variants. GL has no queue/SPGO plumbing: BeginPass/EndPass/
    // PushRange/PopRange/DecodeCounters act on the CURRENT GL context, so the
    // whole session lives in the VoxelRenderer frame hooks (render thread).
    //
    // Range model: ONE range per pass ("ray_march") spanning the whole frame's
    // GL work. The DDA march dominates the frame GPU time; a frame-wide range
    // mirrors the proven VK "frame" range pattern exactly (no nested-level risk).
    // EvaluateToGpuValues reads rangeIndex 0 = this single range.
    //
    // One profiling session per GPU -> must never overlap the VK session.
    // ===========================================================================
    // DDA metric set: NO rtcore counters (the march uses no RT hardware). Focus:
    // latency stalls (long/short scoreboard, wait), ALU/XU pipe util,
    // SSBO/L1TEX read stats, scheduler issue %, occupancy, DRAM bandwidth.
    // Removed vs 18:48 capture — NaN on GB205 (sm__warps_active, *_ctas_active,
    // pipe_adu), ~0 stall noise (lg/tex/barrier/sleeping/membar), unused/ill-scaled
    // warp_latency variants, dram__throughput dup of gpu__dram_throughput.
    private static final String[] DDA_CANDIDATES = {
        "smsp__average_warps_issue_stalled_long_scoreboard_per_issue_active",
        "smsp__average_warps_issue_stalled_short_scoreboard_per_issue_active",
        "smsp__average_warps_issue_stalled_mio_throttle_per_issue_active",
        "smsp__average_warps_issue_stalled_math_pipe_throttle_per_issue_active",
        "smsp__average_warps_issue_stalled_no_instruction_per_issue_active",
        "smsp__average_warps_issue_stalled_wait_per_issue_active",
        "smsp__average_warps_issue_stalled_not_selected_per_issue_active",
        "smsp__average_warps_issue_stalled_drain_per_issue_active",
        "smsp__average_warps_issue_stalled_branch_resolving_per_issue_active",
        "smsp__average_warp_latency_per_inst_issued",
        "smsp__inst_issued_per_issue_active",
        "smsp__average_warps_active_per_issue_active",
        "smsp__issue_active",
        "smsp__issue_active.avg.pct_of_peak_sustained_active",
        "smsp__average_inst_executed_per_warp",
        "smsp__average_inst_executed_pipe_lsu_per_warp",
        "smsp__average_inst_executed_pipe_tex_per_warp",
        "smsp__average_inst_executed_pipe_xu_per_warp",
        "smsp__average_warps_active_per_inst_executed",
        "sm__inst_executed_pipe_alu",
        "sm__inst_executed_pipe_fma",
        "sm__inst_executed_pipe_aluheavy",
        "sm__inst_executed_pipe_xu",
        "l1tex__t_sector_hit_rate",
        "lts__t_sector_hit_rate",
        "lts__t_bytes",
        "dram__bytes",
        "dram__bytes_op_read",
        "gpu__dram_throughput",
        "sm__average_inst_latency_pipe_lsu_mem_lg_cmd_read",
        "sm__average_inst_latency_pipe_lsu_mem_shared_cmd_read",
        "sm__average_inst_latency_pipe_tex_cmd_read",
        "smsp__thread_inst_executed_pred_on_per_inst_executed",
        "sm__warps_launched",
        "gpu__time_duration",
        "gpu__cycles_elapsed",
        "smsp__average_inst_executed_pipe_uniform_per_warp",
        "sm__average_threads_launched_per_warp",
        "l1tex__data_pipe_lsu_wavefronts",
        "smsp__warps_active.avg",
        "l1tex__lsu_writeback_active",
        "tpc__average_registers_per_thread_shader_cs",
        "sm__warps_active_shader_cs",

        // ---- GB205 metric-name rules (verified against avail_gb205_metrics.csv.csv,
        // 1633 names). NVPerf on this chip exposes RAW COUNTERS ONLY: there is not
        // a single ".sum", ".avg", ".pct_of_peak..." or ".per_cycle_active" derived
        // name in the list. Two consequences, both of which produced garbage in the
        // previous capture:
        //   - smsp__inst_executed.avg.per_cycle_active  -> returned 5.367e+06
        //   - smsp__warps_eligible.avg.per_cycle_active  -> returned 9.701e+06
        //   - sm__warps_active.avg.pct_of_peak...       -> returned 42.07% (ok-ish,
        //     but the true unit is unknown here; prefer the raw pair below)
        // Ratios must be computed host-side from raw counters.
        // There is NO launch__* family on this device (all 10 attempts failed with
        // status=8): launch descriptors are NCU-only, not raw-counter data.

        // ---- REGISTER LIMITER, the open question. launch__occupancy_limit_registers
        // does not exist here, but these are the raw equivalents:
        //   tpc__sm_rf_registers_allocated_shader_cs   = registers charged per warp
        //   tpc__warp_launch_cycles_stalled_shader_cs_reason_register_allocation
        //     = cycles warps spent BLOCKED on register allocation. If this is a
        //       large share of tpc__warp_launch_cycles_stalled_shader_cs, the
        //       march is register-limited and cutting regs/thread unlocks warps.
        // That stall reason is the decisive number - it is measured, not inferred.
        "tpc__sm_rf_registers_allocated_shader_cs",
        "tpc__sm_rf_registers_allocated",
        "tpc__average_registers_per_thread",
        // NOTE: there is no unsuffixed tpc__warp_launch_cycles_stalled_shader_cs
        // on GB205 (only the _reason_* variants below, plus the *_gs/_ps/_vs
        // totals). register_allocation is therefore read as an absolute cycle
        // count, not a fraction of a shader_cs total.
        "tpc__warp_launch_cycles_stalled_shader_cs_reason_register_allocation",
        "tpc__warp_launch_cycles_stalled_shader_cs_reason_warp_allocation",
        "tpc__warp_launch_cycles_stalled_shader_cs_reason_cta_allocation",
        "tpc__warp_launch_cycles_stalled_shader_cs_reason_shmem_allocation",
        "tpc__warp_launch_cycles_stalled_shader_cs_reason_barrier_allocation",

        // ---- Occupancy, raw. Compare sm__warps_active_shader_cs against the
        // CC 12.x hardware cap of 48 warps/SM to get achieved occupancy without
        // relying on a derived percentage whose unit we cannot verify.
        "sm__warps_active",
        "smsp__warps_active",
        "tpc__warps_active_shader_cs",
        "smsp__warps_eligible",
        "sm__warps_active_shader_cs_realtime",

        // ---- Issue efficiency, raw. Divide by smsp__cycles_active for the
        // real IPC. NCU triage: <0.5 inst/cycle/scheduler = issue-starved.
        // sm__issue_active is the denominator for occupancy-vs-issue comparison.
        "smsp__cycles_active",
        "smsp__cycles_elapsed",
        "sm__cycles_active",
        "sm__cycles_active_shader_cs",
        "sm__issue_active",
        "smsp__inst_executed",

        // ---- Per-pipe issue, raw (divide by cycles for utilisation %).
        "smsp__inst_executed_pipe_lsu",
        "smsp__inst_executed_pipe_tex",
        "smsp__inst_executed_pipe_alu",
        "smsp__inst_executed_pipe_aluheavy",
        "smsp__inst_executed_pipe_fma",
        "smsp__inst_executed_pipe_uniform",
        "smsp__inst_executed_pipe_cbu",
        "smsp__inst_executed_shader_cs",

        // ---- Divergence, raw. The measured 43.14% lane efficiency came from
        // smsp__thread_inst_executed_per_inst_executed.ratio, which DOES exist
        // on GB205 and is trustworthy. These are its raw inputs plus the
        // per-pipe pred_on breakdown, so divergence can be attributed to a
        // specific pipe (aluheavy = the 82% address path) instead of overall.
        // Warp size is 32, so pred_on / inst_executed = fraction of lanes live.
        "smsp__thread_inst_executed",
        "smsp__thread_inst_executed_pred_on",
        "smsp__thread_inst_executed_pred_off",
        "smsp__thread_inst_executed_per_inst_executed",
        "smsp__thread_inst_executed_pipe_alu_pred_on",
        "smsp__thread_inst_executed_pipe_aluheavy_pred_on",
        "smsp__thread_inst_executed_pipe_lsu_pred_on",
        "smsp__inst_executed_pipe_cbu_pred_off_all",
        "smsp__inst_executed_pipe_cbu_pred_on_any",
        // ---- Stall reasons, raw (the *_per_issue_active ratios are already
        // collected above; these are the underlying cycle counts, so the
        // percentages can be re-derived and checked for consistency).
        "smsp__warps_issue_stalled_selected",
        "smsp__warps_issue_stalled_not_selected",
        "smsp__warps_issue_stalled_branch_resolving",
        "smsp__warps_issue_stalled_no_instruction",
        "smsp__warps_issue_stalled_drain",
        "smsp__warps_issue_stalled_long_scoreboard",
        "smsp__warps_issue_stalled_long_scoreboard_pipe_l1tex",
        "smsp__warps_issue_stalled_short_scoreboard",
        "smsp__warps_issue_stalled_mio_throttle",
        "smsp__warps_issue_stalled_mio_throttle_pipe_mio",
        "smsp__warps_issue_stalled_lg_throttle",
        "smsp__warps_issue_stalled_tex_throttle",
        "smsp__warps_issue_stalled_wait",
        "smsp__warps_issue_stalled_misc",
        "smsp__warps_issue_stalled_dispatch_stall",

        // ---- Memory access shape, raw. NOTE: l1tex__t_requests does not exist
        // on GB205 (no match in avail_gb205_metrics.csv.csv), so sectors/REQUEST
        // coalescing cannot be derived; sectors and bytes alone still show total
        // traffic and l1tex__throughput gives utilisation.
        "l1tex__t_sectors",
        "lts__t_sectors",
        "l1tex__t_bytes",
        "lts__t_requests",
        "l1tex__throughput",
        "lts__throughput",
        "sm__throughput",
        "dram__throughput",
        "dram__read_throughput",

        // ---- Register spill detector (confirmed 0 in both captures, so
        // palette's extra live state is safe). Kept as a regression guard.
        "l1tex__t_sectors_pipe_lsu_mem_local_op_ld",
        "l1tex__t_sectors_pipe_lsu_mem_local_op_st"
    };

    private static final Object GL_LOCK = new Object();
    private static boolean glPending;
    private static boolean glSessionStarted;
    private static boolean glSessionActive;
    private static boolean glPassOpen;
    private static int glPassIndexDone;
    private static int glTotalPasses = -1;
    private static boolean glAllPassesCollected;
    private static long glLastFinishMs;
    private static Pointer glGraphicsContext;
    private static long glDeviceIndex;
    private static String glChipName;
    private static Pointer glChipNameMem;      // keep chip-name string alive (native)
    private static Pointer glMetricsEval;      // OpenGL family MetricsEvaluator (kept alive)
    private static byte[] glConfigImage;
    private static long glConfigImageSize;
    private static int glNumPasses;
    private static final java.util.List<String> glRawCounterNames = new java.util.ArrayList<>();
    private static final java.util.List<String> glMetricNames = new java.util.ArrayList<>();
    private static long[] glMetricMetricIndices;
    private static int[] glMetricMetricTypes;
    private static int[] glMetricSubmetrics;
    private static final java.util.List<Pointer> glKeepAlive = new java.util.ArrayList<>();
    private static Memory glCounterDataImageMem;
    private static long glCounterDataImageSize;
    private static Memory glCounterDataScratchMem;
    private static long glCounterDataScratchSize;
    private static Memory glConfigImageMem;
    private static Memory glEvalRequestsMem;
    private static Memory glRangeNameMem;

    /** F12 in DDA (GL march) mode: request a hardware capture of the next passes. */
    public static void glArmCapture() {
        synchronized (GL_LOCK) {
            if (glSessionStarted) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] capture already in progress (pass {}/{})", glPassIndexDone, glTotalPasses);
                return;
            }
            if (sessionActive) { // one session per GPU - the VK NVPerf session takes priority
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] refused: VK hardware capture session active");
                return;
            }
            long now = System.currentTimeMillis();
            if (now - glLastFinishMs < 2000) {
                VoxelRMod.LOGGER.info("[VoxelR][nvperf][gl] cooling down ({} ms since last finish, need 2000)", now - glLastFinishMs);
                return;
            }
            glPending = true;
            glSessionActive = false;
            VoxelRMod.LOGGER.info("[VoxelR][nvperf][gl] capture requested - will start at the next frame");
        }
    }

    /** Render thread (GL context current), start of the VoxelR frame. */
    public static void glOnFrameStart() {
        if (!glPending && !glSessionStarted) return;
        if (glSessionStarted && glPassOpen) return;
        synchronized (GL_LOCK) {
            if (!glSessionStarted && glPending) {
                boolean ok = false;
                try {
                    ok = glBeginSession();
                } catch (Throwable t) {
                    VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] beginSession threw: {}", t.toString());
                }
                if (!ok) {
                    glPending = false;
                    return;
                }
                glSessionStarted = true;
                glPending = false;
            }
            if (!glSessionStarted || glPassOpen) return;
            NvPerfHost nv = sNvHost;
            NvPerfHost.NVPW_OpenGL_Profiler_GraphicsContext_BeginPass_Params bp =
                    new NvPerfHost.NVPW_OpenGL_Profiler_GraphicsContext_BeginPass_Params();
            bp.structSize = new SIZE_T(bp.size());
            bp.pPriv = Pointer.NULL;
            int st = nv.NVPW_OpenGL_Profiler_GraphicsContext_BeginPass(bp);
            if (st != NVPA_STATUS_SUCCESS) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] pass: BeginPass status={}", st);
                return;
            }
            NvPerfHost.NVPW_OpenGL_Profiler_GraphicsContext_PushRange_Params pr =
                    new NvPerfHost.NVPW_OpenGL_Profiler_GraphicsContext_PushRange_Params();
            pr.structSize = new SIZE_T(pr.size());
            pr.pPriv = Pointer.NULL;
            pr.pRangeName = glRangeNameMem;
            pr.rangeNameLength = new SIZE_T(9); // "ray_march"
            st = nv.NVPW_OpenGL_Profiler_GraphicsContext_PushRange(pr);
            if (st != NVPA_STATUS_SUCCESS) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] pass: PushRange status={}", st);
            }
            glPassOpen = true;
            VoxelRMod.LOGGER.info("[VoxelR][nvperf][gl] pass {}/{} open", glPassIndexDone + 1, glTotalPasses);
        }
    }

    /** Render thread (GL context current), after all of the frame's GL work. */
    public static void glOnFrameEnd() {
        if (!glPassOpen) return;
        NvPerfHost nv = sNvHost;
        glPassOpen = false;
        NvPerfHost.NVPW_OpenGL_Profiler_GraphicsContext_PopRange_Params pr =
                new NvPerfHost.NVPW_OpenGL_Profiler_GraphicsContext_PopRange_Params();
        pr.structSize = new SIZE_T(pr.size());
        pr.pPriv = Pointer.NULL;
        int st = nv.NVPW_OpenGL_Profiler_GraphicsContext_PopRange(pr);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] pass: PopRange status={}", st);
        }
        NvPerfHost.NVPW_OpenGL_Profiler_GraphicsContext_EndPass_Params ep =
                new NvPerfHost.NVPW_OpenGL_Profiler_GraphicsContext_EndPass_Params();
        ep.structSize = new SIZE_T(ep.size());
        ep.pPriv = Pointer.NULL;
        st = nv.NVPW_OpenGL_Profiler_GraphicsContext_EndPass(ep);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] pass: EndPass status={}", st);
        }
        glPassIndexDone++;
        glDecodeOnePass(nv);
        if (glPassIndexDone >= glTotalPasses && !glAllPassesCollected) {
            // final-pass trace-buffer flush, CAPPED: GL per-pass decode is synchronous
            // and in-app-replay never sets allPassesCollected, so a few extra
            // DecodeCounters calls flush the double-buffered last pass (the VK-flow
            // drain of totalPasses+2 was spinning 45 empty decodes per capture).
            for (int extra = 0; extra < 4 && !glAllPassesCollected; extra++) {
                glDecodeOnePass(nv);
            }
        }
        if (glPassIndexDone >= glTotalPasses) {
            glFinishCapture();
        }
    }

    private static void glDecodeOnePass(NvPerfHost nv) {
        NvPerfHost.NVPW_OpenGL_Profiler_GraphicsContext_DecodeCounters_Params dc =
                new NvPerfHost.NVPW_OpenGL_Profiler_GraphicsContext_DecodeCounters_Params();
        dc.structSize = new SIZE_T(dc.size());
        dc.pPriv = Pointer.NULL;
        dc.pGraphicsContext = glGraphicsContext;
        dc.counterDataImageSize = new SIZE_T(glCounterDataImageSize);
        dc.pCounterDataImage = glCounterDataImageMem;
        dc.counterDataScratchBufferSize = new SIZE_T(glCounterDataScratchSize);
        dc.pCounterDataScratchBuffer = glCounterDataScratchMem;
        int st = nv.NVPW_OpenGL_Profiler_GraphicsContext_DecodeCounters(dc);
        glAllPassesCollected = dc.allPassesCollected != 0;
        VoxelRMod.LOGGER.info("[VoxelR][nvperf][gl] pass {}/{} decoded: onePass={} allPasses={} droppedRanges={} droppedBytes={} passIndexDecoded={}{}",
                glPassIndexDone, glTotalPasses, dc.onePassCollected, dc.allPassesCollected,
                dc.numRangesDropped.longValue(), dc.numTraceBytesDropped.longValue(),
                dc.passIndexDecoded.longValue(), st != NVPA_STATUS_SUCCESS ? " status=" + st : "");
    }

    /** Lazy, cached GL-side config-image generation (OpenGL-prefixed host calls,
     *  DDA metric set, no rtcore). Reuses the generic RawCounterConfig helpers. */
    private static boolean glEnsureConfig(NvPerfHost nv) {
        if (glMetricsEval != null) return true;
        String chipName = glChipName;
        com.sun.jna.Memory chipNameMem = new com.sun.jna.Memory((long) chipName.length() + 1);
        chipNameMem.setString(0, chipName);

        NvPerfHost.NVPW_OpenGL_RawCounterConfig_Create_Params cc = new NvPerfHost.NVPW_OpenGL_RawCounterConfig_Create_Params();
        cc.structSize = new SIZE_T(cc.size());
        cc.pPriv = Pointer.NULL;
        cc.pChipName = chipNameMem;
        cc.activityKind = NVPA_ACTIVITY_KIND_PROFILER;
        cc.pRawCounterConfig = Pointer.NULL;
        int st = nv.NVPW_OpenGL_RawCounterConfig_Create(cc);
        if (st != NVPA_STATUS_SUCCESS || cc.pRawCounterConfig == Pointer.NULL) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] RawCounterConfig_Create status={} (0=ok)", st);
            return false;
        }
        Pointer rawCfg = cc.pRawCounterConfig;

        NvPerfHost.NVPW_OpenGL_MetricsEvaluator_CalculateScratchBufferSize_Params sbp =
                new NvPerfHost.NVPW_OpenGL_MetricsEvaluator_CalculateScratchBufferSize_Params();
        sbp.structSize = new SIZE_T(sbp.size());
        sbp.pPriv = Pointer.NULL;
        sbp.pChipName = chipNameMem;
        sbp.scratchBufferSize = new SIZE_T(0);
        st = nv.NVPW_OpenGL_MetricsEvaluator_CalculateScratchBufferSize(sbp);
        if (st != NVPA_STATUS_SUCCESS || sbp.scratchBufferSize.longValue() == 0) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] MetricsEvaluator CalculateScratchBufferSize status={}", st);
            return false;
        }
        long scratchSize = sbp.scratchBufferSize.longValue();
        com.sun.jna.Memory scratch = new com.sun.jna.Memory(scratchSize);

        NvPerfHost.NVPW_OpenGL_MetricsEvaluator_Initialize_Params ei =
                new NvPerfHost.NVPW_OpenGL_MetricsEvaluator_Initialize_Params();
        ei.structSize = new SIZE_T(ei.size());
        ei.pPriv = Pointer.NULL;
        ei.pScratchBuffer = scratch;
        ei.scratchBufferSize = new SIZE_T(scratchSize);
        ei.pChipName = chipNameMem;
        ei.pCounterDataImage = Pointer.NULL;
        ei.counterDataImageSize = new SIZE_T(0);
        ei.pMetricsEvaluator = Pointer.NULL;
        st = nv.NVPW_OpenGL_MetricsEvaluator_Initialize(ei);
        if (st != NVPA_STATUS_SUCCESS || ei.pMetricsEvaluator == Pointer.NULL) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] MetricsEvaluator Initialize status={}", st);
            return false;
        }
        Pointer eval = ei.pMetricsEvaluator;

        boolean keep = false;
        try {
            int[] domains = getAllAvailableDomains(nv, rawCfg);
            if (domains.length == 0) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] no available counter domains");
                return false;
            }
            com.sun.jna.Memory domainsMem = new com.sun.jna.Memory((long) Integer.BYTES * domains.length);
            domainsMem.write(0, domains, 0, domains.length);
            NvPerfHost.NVPW_RawCounterConfig_BeginPassGroup_Params bpg =
                    new NvPerfHost.NVPW_RawCounterConfig_BeginPassGroup_Params();
            bpg.structSize = new SIZE_T(bpg.size());
            bpg.pPriv = Pointer.NULL;
            bpg.pRawCounterConfig = rawCfg;
            bpg.numDomains = new SIZE_T(domains.length);
            bpg.pDomains = domainsMem;
            st = nv.NVPW_RawCounterConfig_BeginPassGroup(bpg);
            if (st != NVPA_STATUS_SUCCESS) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] BeginPassGroup status={}", st);
                return false;
            }

            java.util.List<String> addedRaw = new java.util.ArrayList<>();
            java.util.List<String> addedMetrics = new java.util.ArrayList<>();
            java.util.List<MetricEvalInfo> addedEval = new java.util.ArrayList<>();
            for (String metric : DDA_CANDIDATES) {
                MetricEvalInfo info = metricToRawDependencyNames(nv, eval, metric);
                if (info == null) {
                    VoxelRMod.LOGGER.info("[VoxelR][nvperf][gl] metric '{}' -> no raw deps (skipped)", metric);
                    continue;
                }
                boolean allOk = true;
                for (String rawName : info.rawNames) {
                    NvPerfHost.NVPW_RawCounterConfig_AddRawCounters_Params add =
                            new NvPerfHost.NVPW_RawCounterConfig_AddRawCounters_Params();
                    add.structSize = new SIZE_T(add.size());
                    add.pPriv = Pointer.NULL;
                    add.pRawCounterConfig = rawCfg;
                    add.rawCounterRequestStructSize = new SIZE_T(NvPerfHost.NVPW_RAW_COUNTER_REQUEST_STRUCT_SIZE);
                    add.numRawCounterRequests = new SIZE_T(1);
                    com.sun.jna.Memory req = new com.sun.jna.Memory(NvPerfHost.NVPW_RAW_COUNTER_REQUEST_STRUCT_SIZE);
                    req.setPointer(0, Pointer.NULL);
                    com.sun.jna.Memory rawNameMem = new com.sun.jna.Memory((long) rawName.length() + 1);
                    rawNameMem.setString(0, rawName);
                    req.setPointer(8, rawNameMem);
                    req.setInt(16, 0);      // domain = INVALID (auto)
                    req.setByte(20, (byte) 0); // keepInstances = false
                    add.pRawCounterRequests = req;
                    int s = nv.NVPW_RawCounterConfig_AddRawCounters(add);
                    if (s != NVPA_STATUS_SUCCESS) {
                        allOk = false;
                    } else if (!addedRaw.contains(rawName)) {
                        addedRaw.add(rawName);
                    }
                }
                if (allOk) {
                    addedMetrics.add(metric);
                    addedEval.add(info);
                }
            }
            VoxelRMod.LOGGER.info("[VoxelR][nvperf][gl] config: {} raw counters added from {} metrics", addedRaw.size(), addedMetrics.size());
            if (addedRaw.isEmpty()) {
                return false;
            }

            NvPerfHost.NVPW_RawCounterConfig_EndPassGroup_Params epg =
                    new NvPerfHost.NVPW_RawCounterConfig_EndPassGroup_Params();
            epg.structSize = new SIZE_T(epg.size());
            epg.pPriv = Pointer.NULL;
            epg.pRawCounterConfig = rawCfg;
            epg.numDomains = new SIZE_T(domains.length);
            epg.pDomains = domainsMem;
            st = nv.NVPW_RawCounterConfig_EndPassGroup(epg);

            NvPerfHost.NVPW_RawCounterConfig_GenerateConfigImage_Params gen =
                    new NvPerfHost.NVPW_RawCounterConfig_GenerateConfigImage_Params();
            gen.structSize = new SIZE_T(gen.size());
            gen.pPriv = Pointer.NULL;
            gen.pRawCounterConfig = rawCfg;
            st = nv.NVPW_RawCounterConfig_GenerateConfigImage(gen);
            if (st != NVPA_STATUS_SUCCESS) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] GenerateConfigImage status={}", st);
                return false;
            }

            NvPerfHost.NVPW_RawCounterConfig_GetConfigImage_Params gq =
                    new NvPerfHost.NVPW_RawCounterConfig_GetConfigImage_Params();
            gq.structSize = new SIZE_T(gq.size());
            gq.pPriv = Pointer.NULL;
            gq.pRawCounterConfig = rawCfg;
            gq.bytesAllocated = new SIZE_T(0);
            gq.pBuffer = Pointer.NULL;
            gq.bytesCopied = new SIZE_T(0);
            st = nv.NVPW_RawCounterConfig_GetConfigImage(gq);
            if (st != NVPA_STATUS_SUCCESS || gq.bytesCopied.longValue() <= 0) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] GetConfigImage(size) status={}", st);
                return false;
            }
            long need = gq.bytesCopied.longValue();
            com.sun.jna.Memory buf = new com.sun.jna.Memory(need);
            gq = new NvPerfHost.NVPW_RawCounterConfig_GetConfigImage_Params();
            gq.structSize = new SIZE_T(gq.size());
            gq.pPriv = Pointer.NULL;
            gq.pRawCounterConfig = rawCfg;
            gq.bytesAllocated = new SIZE_T(need);
            gq.pBuffer = buf;
            gq.bytesCopied = new SIZE_T(0);
            st = nv.NVPW_RawCounterConfig_GetConfigImage(gq);
            if (st != NVPA_STATUS_SUCCESS) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] GetConfigImage(copy) status={}", st);
                return false;
            }
            byte[] image = buf.getByteArray(0, (int) need);

            int numPasses = -1;
            NvPerfHost.NVPW_Config_GetNumPasses_V2_Params npp =
                    new NvPerfHost.NVPW_Config_GetNumPasses_V2_Params();
            npp.structSize = new SIZE_T(NVPW_CONFIG_GET_NUMPASSES_V2_STRUCT_SIZE);
            npp.pPriv = Pointer.NULL;
            npp.pConfig = buf;
            npp.numPasses = new SIZE_T(0);
            st = nv.NVPW_Config_GetNumPasses_V2(npp);
            if (st == NVPA_STATUS_SUCCESS) {
                numPasses = (int) npp.numPasses.longValue();
            }

            // persist for the session (evaluator + chip-name stay alive forever)
            glMetricsEval = eval;
            glChipNameMem = chipNameMem;
            glConfigImage = image;
            glConfigImageSize = need;
            glNumPasses = numPasses > 0 ? numPasses : 9;
            glRawCounterNames.clear();
            glRawCounterNames.addAll(addedRaw);
            glMetricNames.clear();
            glMetricNames.addAll(addedMetrics);
            long[] idx = new long[addedEval.size()];
            int[] typ = new int[addedEval.size()];
            int[] sub = new int[addedEval.size()];
            for (int i = 0; i < addedEval.size(); i++) {
                idx[i] = addedEval.get(i).metricIndex;
                typ[i] = addedEval.get(i).metricType;
                sub[i] = addedEval.get(i).submetric;
            }
            glMetricMetricIndices = idx;
            glMetricMetricTypes = typ;
            glMetricSubmetrics = sub;
            keep = true;
            VoxelRMod.LOGGER.info("[VoxelR][nvperf][gl] DDA config image READY: {} B, {} passes, {} raw counters, {} metrics",
                    need, glNumPasses, addedRaw.size(), addedMetrics.size());
            return true;
        } finally {
            if (!keep) {
                NvPerfHost.NVPW_MetricsEvaluator_Destroy_Params md = new NvPerfHost.NVPW_MetricsEvaluator_Destroy_Params();
                md.structSize = new SIZE_T(md.size());
                md.pPriv = Pointer.NULL;
                md.pMetricsEvaluator = eval;
                nv.NVPW_MetricsEvaluator_Destroy(md);
            }
            NvPerfHost.NVPW_RawCounterConfig_Destroy_Params d = new NvPerfHost.NVPW_RawCounterConfig_Destroy_Params();
            d.structSize = new SIZE_T(d.size());
            d.pPriv = Pointer.NULL;
            d.pRawCounterConfig = rawCfg;
            nv.NVPW_RawCounterConfig_Destroy(d);
        }
    }

    private static boolean glBeginSession() {
        NvPerfHost nv;
        try {
            nv = tryLoad();
        } catch (UnsatisfiedLinkError e) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] failed to load nvperf_grfx_host.dll: {}", e.getMessage());
            return false;
        }
        ensureHostTargetInit(nv);
        sNvHost = nv;

        NvPerfHost.NVPW_OpenGL_LoadDriver_Params ld = new NvPerfHost.NVPW_OpenGL_LoadDriver_Params();
        ld.structSize = new SIZE_T(ld.size());
        ld.pPriv = Pointer.NULL;
        int st = nv.NVPW_OpenGL_LoadDriver(ld);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] LoadDriver status={} (0=ok)", st);
            return false;
        }
        NvPerfHost.NVPW_OpenGL_GetCurrentGraphicsContext_Params gc =
                new NvPerfHost.NVPW_OpenGL_GetCurrentGraphicsContext_Params();
        gc.structSize = new SIZE_T(gc.size());
        gc.pPriv = Pointer.NULL;
        gc.pGraphicsContext = Pointer.NULL;
        st = nv.NVPW_OpenGL_GetCurrentGraphicsContext(gc);
        if (st != NVPA_STATUS_SUCCESS || gc.pGraphicsContext == Pointer.NULL) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] GetCurrentGraphicsContext status={} (0=ok, GL context must be current)", st);
            return false;
        }
        Pointer ctx = gc.pGraphicsContext;
        NvPerfHost.NVPW_OpenGL_GraphicsContext_GetDeviceIndex_Params gi =
                new NvPerfHost.NVPW_OpenGL_GraphicsContext_GetDeviceIndex_Params();
        gi.structSize = new SIZE_T(gi.size());
        gi.pPriv = Pointer.NULL;
        gi.sliIndex = new SIZE_T(0);
        gi.deviceIndex = new SIZE_T(0);
        st = nv.NVPW_OpenGL_GraphicsContext_GetDeviceIndex(gi);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] GetDeviceIndex status={}", st);
            return false;
        }
        glGraphicsContext = ctx;
        glDeviceIndex = gi.deviceIndex.longValue();
        VoxelRMod.LOGGER.info("[VoxelR][nvperf][gl] graphicsContext={} deviceIndex={}", ctx, glDeviceIndex);

        NvPerfHost.NVPW_OpenGL_Profiler_IsGpuSupported_Params igs =
                new NvPerfHost.NVPW_OpenGL_Profiler_IsGpuSupported_Params();
        igs.structSize = new SIZE_T(igs.size());
        igs.pPriv = Pointer.NULL;
        igs.deviceIndex = new SIZE_T(glDeviceIndex);
        igs.isSupported = 0;
        st = nv.NVPW_OpenGL_Profiler_IsGpuSupported(igs);
        if (st != NVPA_STATUS_SUCCESS || igs.isSupported == 0) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] IsGpuSupported status={} supported={} (profiling permissions? see ERR_NVGPUCTRPERM)", st, igs.isSupported);
            return false;
        }
        VoxelRMod.LOGGER.info("[VoxelR][nvperf][gl] IsGpuSupported=1 arch={} sku={}",
                igs.gpuArchitectureSupportLevel, igs.skuSupportLevel);

        if (glChipName == null) {
            NvPerfHost.NVPW_Device_GetNames_Params gn = new NvPerfHost.NVPW_Device_GetNames_Params();
            gn.structSize = new SIZE_T(gn.size());
            gn.pPriv = Pointer.NULL;
            gn.deviceIndex = new SIZE_T(glDeviceIndex);
            gn.pDeviceName = Pointer.NULL;
            gn.pChipName = Pointer.NULL;
            st = nv.NVPW_Device_GetNames(gn);
            if (st != NVPA_STATUS_SUCCESS || gn.pChipName == null) {
                VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] Device_GetNames status={}", st);
                return false;
            }
            glChipName = gn.pChipName.getString(0);
            VoxelRMod.LOGGER.info("[VoxelR][nvperf][gl] chipName='{}'", glChipName);
        }
        if (!glEnsureConfig(nv)) {
            return false;
        }

        // ---- counter-data prefix (CounterDataBuilder is generic host API) ----
        NvPerfHost.NVPW_CounterDataBuilder_Create_Params bc = new NvPerfHost.NVPW_CounterDataBuilder_Create_Params();
        bc.structSize = new SIZE_T(bc.size());
        bc.pPriv = Pointer.NULL;
        bc.pCounterDataBuilder = Pointer.NULL;
        bc.pChipName = glChipNameMem;
        st = nv.NVPW_CounterDataBuilder_Create(bc);
        if (st != NVPA_STATUS_SUCCESS || bc.pCounterDataBuilder == Pointer.NULL) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] CounterDataBuilder_Create status={}", st);
            return false;
        }
        Pointer builder = bc.pCounterDataBuilder;
        int nRaw = 0;
        for (String rawName : glRawCounterNames) {
            NvPerfHost.NVPW_CounterDataBuilder_AddRawCounters_Params ar =
                    new NvPerfHost.NVPW_CounterDataBuilder_AddRawCounters_Params();
            ar.structSize = new SIZE_T(ar.size());
            ar.pPriv = Pointer.NULL;
            ar.pCounterDataBuilder = builder;
            ar.rawCounterRequestStructSize = new SIZE_T(NvPerfHost.NVPW_RAW_COUNTER_REQUEST_STRUCT_SIZE);
            ar.numRawCounterRequests = new SIZE_T(1);
            com.sun.jna.Memory req = new com.sun.jna.Memory(NvPerfHost.NVPW_RAW_COUNTER_REQUEST_STRUCT_SIZE);
            req.setPointer(0, Pointer.NULL);
            com.sun.jna.Memory rawNameMem = new com.sun.jna.Memory((long) rawName.length() + 1);
            rawNameMem.setString(0, rawName);
            req.setPointer(8, rawNameMem);
            req.setInt(16, 0);
            req.setByte(20, (byte) 0);
            ar.pRawCounterRequests = req;
            int s = nv.NVPW_CounterDataBuilder_AddRawCounters(ar);
            if (s == NVPA_STATUS_SUCCESS) nRaw++;
        }
        NvPerfHost.NVPW_CounterDataBuilder_GetCounterDataPrefix_Params gp =
                new NvPerfHost.NVPW_CounterDataBuilder_GetCounterDataPrefix_Params();
        gp.structSize = new SIZE_T(gp.size());
        gp.pPriv = Pointer.NULL;
        gp.pCounterDataBuilder = builder;
        gp.bytesAllocated = new SIZE_T(0);
        gp.pBuffer = Pointer.NULL;
        gp.bytesCopied = new SIZE_T(0);
        st = nv.NVPW_CounterDataBuilder_GetCounterDataPrefix(gp);
        long prefixSize = gp.bytesCopied.longValue();
        if (st != NVPA_STATUS_SUCCESS || prefixSize <= 0) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] GetCounterDataPrefix(size) status={} size={}", st, prefixSize);
            return false;
        }
        Memory prefix = new Memory(prefixSize);
        glKeepAlive.add(prefix);
        gp = new NvPerfHost.NVPW_CounterDataBuilder_GetCounterDataPrefix_Params();
        gp.structSize = new SIZE_T(gp.size());
        gp.pPriv = Pointer.NULL;
        gp.pCounterDataBuilder = builder;
        gp.bytesAllocated = new SIZE_T(prefixSize);
        gp.pBuffer = prefix;
        gp.bytesCopied = new SIZE_T(0);
        st = nv.NVPW_CounterDataBuilder_GetCounterDataPrefix(gp);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] GetCounterDataPrefix(copy) status={}", st);
            return false;
        }
        NvPerfHost.NVPW_CounterDataBuilder_Destroy_Params bd = new NvPerfHost.NVPW_CounterDataBuilder_Destroy_Params();
        bd.structSize = new SIZE_T(bd.size());
        bd.pPriv = Pointer.NULL;
        bd.pCounterDataBuilder = builder;
        nv.NVPW_CounterDataBuilder_Destroy(bd);

        // ---- counter data image + scratch (raw Memory options: avoids JNA auto-write trap) ----
        Memory options = new Memory(NvPerfHost.NVPW_OPENGL_PROFILER_COUNTER_DATA_IMAGE_OPTIONS_STRUCT_SIZE);
        options.setLong(0, NvPerfHost.NVPW_OPENGL_PROFILER_COUNTER_DATA_IMAGE_OPTIONS_STRUCT_SIZE); // structSize
        options.setPointer(8, prefix);
        options.setLong(16, prefixSize);
        options.setInt(24, glNumPasses); // maxNumRanges
        options.setInt(28, glNumPasses); // maxNumRangeTreeNodes
        options.setInt(32, 64);          // maxRangeNameLength (incl. NUL)
        glKeepAlive.add(options);

        NvPerfHost.NVPW_OpenGL_Profiler_CounterDataImage_CalculateSize_Params cds =
                new NvPerfHost.NVPW_OpenGL_Profiler_CounterDataImage_CalculateSize_Params();
        cds.structSize = new SIZE_T(cds.size());
        cds.pPriv = Pointer.NULL;
        cds.counterDataImageOptionsSize = new SIZE_T(NvPerfHost.NVPW_OPENGL_PROFILER_COUNTER_DATA_IMAGE_OPTIONS_STRUCT_SIZE);
        cds.pOptions = options;
        cds.counterDataImageSize = new SIZE_T(0);
        st = nv.NVPW_OpenGL_Profiler_CounterDataImage_CalculateSize(cds);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] CounterDataImage_CalculateSize status={}", st);
            return false;
        }
        long imgSize = cds.counterDataImageSize.longValue();
        Memory img = new Memory(imgSize);
        glKeepAlive.add(img);
        NvPerfHost.NVPW_OpenGL_Profiler_CounterDataImage_Initialize_Params cdi =
                new NvPerfHost.NVPW_OpenGL_Profiler_CounterDataImage_Initialize_Params();
        cdi.structSize = new SIZE_T(cdi.size());
        cdi.pPriv = Pointer.NULL;
        cdi.counterDataImageOptionsSize = new SIZE_T(NvPerfHost.NVPW_OPENGL_PROFILER_COUNTER_DATA_IMAGE_OPTIONS_STRUCT_SIZE);
        cdi.pOptions = options;
        cdi.counterDataImageSize = new SIZE_T(imgSize);
        cdi.pCounterDataImage = img;
        st = nv.NVPW_OpenGL_Profiler_CounterDataImage_Initialize(cdi);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] CounterDataImage_Initialize status={}", st);
            return false;
        }
        NvPerfHost.NVPW_OpenGL_Profiler_CounterDataImage_CalculateScratchBufferSize_Params csb =
                new NvPerfHost.NVPW_OpenGL_Profiler_CounterDataImage_CalculateScratchBufferSize_Params();
        csb.structSize = new SIZE_T(csb.size());
        csb.pPriv = Pointer.NULL;
        csb.counterDataImageSize = new SIZE_T(imgSize);
        csb.pCounterDataImage = img;
        csb.counterDataScratchBufferSize = new SIZE_T(0);
        st = nv.NVPW_OpenGL_Profiler_CounterDataImage_CalculateScratchBufferSize(csb);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] CalculateScratchBufferSize status={}", st);
            return false;
        }
        long scratchSize = csb.counterDataScratchBufferSize.longValue();
        Memory scratchMem = new Memory(scratchSize);
        glKeepAlive.add(scratchMem);
        NvPerfHost.NVPW_OpenGL_Profiler_CounterDataImage_InitializeScratchBuffer_Params csbi =
                new NvPerfHost.NVPW_OpenGL_Profiler_CounterDataImage_InitializeScratchBuffer_Params();
        csbi.structSize = new SIZE_T(csbi.size());
        csbi.pPriv = Pointer.NULL;
        csbi.counterDataImageSize = new SIZE_T(imgSize);
        csbi.pCounterDataImage = img;
        csbi.counterDataScratchBufferSize = new SIZE_T(scratchSize);
        csbi.pCounterDataScratchBuffer = scratchMem;
        st = nv.NVPW_OpenGL_Profiler_CounterDataImage_InitializeScratchBuffer(csbi);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] InitializeScratchBuffer status={}", st);
            return false;
        }
        glCounterDataImageMem = img;
        glCounterDataImageSize = imgSize;
        glCounterDataScratchMem = scratchMem;
        glCounterDataScratchSize = scratchSize;

        // ---- trace buffer size ----
        NvPerfHost.NVPW_OpenGL_Profiler_CalcTraceBufferSize_Params tb =
                new NvPerfHost.NVPW_OpenGL_Profiler_CalcTraceBufferSize_Params();
        tb.structSize = new SIZE_T(tb.size());
        tb.pPriv = Pointer.NULL;
        tb.maxRangesPerPass = new SIZE_T(1);
        tb.avgRangeNameLength = new SIZE_T(32);
        tb.traceBufferSize = new SIZE_T(0);
        st = nv.NVPW_OpenGL_Profiler_CalcTraceBufferSize(tb);
        long traceSize = tb.traceBufferSize.longValue();
        if (st != NVPA_STATUS_SUCCESS || traceSize <= 0) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] CalcTraceBufferSize status={} size={}", st, traceSize);
            return false;
        }

        // ---- begin session ----
        NvPerfHost.NVPW_OpenGL_Profiler_GraphicsContext_BeginSession_Params bs =
                new NvPerfHost.NVPW_OpenGL_Profiler_GraphicsContext_BeginSession_Params();
        bs.structSize = new SIZE_T(bs.size());
        bs.pPriv = Pointer.NULL;
        bs.numTraceBuffers = new SIZE_T(glNumPasses); // one buffer per pass -> never starve
        bs.traceBufferSize = new SIZE_T(traceSize);
        bs.maxRangesPerPass = new SIZE_T(1);
        bs.maxLaunchesPerPass = new SIZE_T(1);
        st = nv.NVPW_OpenGL_Profiler_GraphicsContext_BeginSession(bs);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] BeginSession status={}", st);
            return false;
        }

        // ---- set the config (in-app replay: passIndex=0, targetNestingLevel=1) ----
        glConfigImageMem = new Memory(glConfigImageSize);
        glConfigImageMem.write(0, glConfigImage, 0, glConfigImage.length);
        glKeepAlive.add(glConfigImageMem);
        NvPerfHost.NVPW_OpenGL_Profiler_GraphicsContext_SetConfig_Params sc =
                new NvPerfHost.NVPW_OpenGL_Profiler_GraphicsContext_SetConfig_Params();
        sc.structSize = new SIZE_T(NvPerfHost.NVPW_OPENGL_PROFILER_SET_CONFIG_PARAMS_STRUCT_SIZE);
        sc.pPriv = Pointer.NULL;
        sc.pConfig = glConfigImageMem;
        sc.configSize = new SIZE_T(glConfigImageSize);
        sc.minNestingLevel = 1;
        sc.numNestingLevels = 1;
        sc.passIndex = new SIZE_T(0);
        sc.targetNestingLevel = 1;
        st = nv.NVPW_OpenGL_Profiler_GraphicsContext_SetConfig(sc);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] SetConfig status={}", st);
            return false;
        }

        glRangeNameMem = new Memory(10);
        glRangeNameMem.setString(0, "ray_march");
        glKeepAlive.add(glRangeNameMem);
        glPassIndexDone = 0;
        glTotalPasses = glNumPasses;
        glAllPassesCollected = false;
        glSessionActive = true;
        VoxelRMod.LOGGER.info("[VoxelR][nvperf][gl] session started ({} passes, trace {} B, img {} B)",
                glNumPasses, traceSize, imgSize);
        return true;
    }

    private static void glFinishCapture() {
        NvPerfHost nv = sNvHost;
        int n = glMetricNames.size();
        double[] values = new double[n];
        Memory valMem = new Memory(8L * n);
        glKeepAlive.add(valMem);

        glEvalRequestsMem = new Memory(NvPerfHost.NVPW_METRIC_EVAL_REQUEST_STRIDE * (long) n);
        for (int i = 0; i < n; i++) {
            long base = i * NvPerfHost.NVPW_METRIC_EVAL_REQUEST_STRIDE;
            glEvalRequestsMem.setLong(base, glMetricMetricIndices[i]);
            glEvalRequestsMem.setByte(base + 8, (byte) glMetricMetricTypes[i]);
            glEvalRequestsMem.setByte(base + 9, (byte) 0);    // rollupOp = AVG
            glEvalRequestsMem.setShort(base + 10, (short) glMetricSubmetrics[i]);
        }
        glKeepAlive.add(glEvalRequestsMem);

        NvPerfHost.NVPW_MetricsEvaluator_SetDeviceAttributes_Params sd =
                new NvPerfHost.NVPW_MetricsEvaluator_SetDeviceAttributes_Params();
        sd.structSize = new SIZE_T(sd.size());
        sd.pPriv = Pointer.NULL;
        sd.pMetricsEvaluator = glMetricsEval;
        sd.pCounterDataImage = glCounterDataImageMem;
        sd.counterDataImageSize = new SIZE_T(glCounterDataImageSize);
        int st = nv.NVPW_MetricsEvaluator_SetDeviceAttributes(sd);
        if (st != NVPA_STATUS_SUCCESS) {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] SetDeviceAttributes status={}", st);
        }

        NvPerfHost.NVPW_MetricsEvaluator_EvaluateToGpuValues_Params ev =
                new NvPerfHost.NVPW_MetricsEvaluator_EvaluateToGpuValues_Params();
        ev.structSize = new SIZE_T(ev.size());
        ev.pPriv = Pointer.NULL;
        ev.pMetricsEvaluator = glMetricsEval;
        ev.pMetricEvalRequests = glEvalRequestsMem;
        ev.numMetricEvalRequests = new SIZE_T(n);
        ev.metricEvalRequestStructSize = new SIZE_T(NvPerfHost.NVPW_METRIC_EVAL_REQUEST_STRUCT_SIZE);
        ev.metricEvalRequestStrideSize = new SIZE_T(NvPerfHost.NVPW_METRIC_EVAL_REQUEST_STRIDE);
        ev.pCounterDataImage = glCounterDataImageMem;
        ev.counterDataImageSize = new SIZE_T(glCounterDataImageSize);
        ev.rangeIndex = new SIZE_T(0);
        ev.pMetricValues = valMem;
        st = nv.NVPW_MetricsEvaluator_EvaluateToGpuValues(ev);
        if (st == NVPA_STATUS_SUCCESS) {
            valMem.read(0, values, 0, n);
            StringBuilder sb = new StringBuilder();
            sb.append("DDA march (range 'ray_march', ").append(glPassIndexDone).append(" passes)");
            for (int i = 0; i < n; i++) {
                sb.append(", ");
                int type = (glMetricMetricTypes[i] & 0xFF);
                sb.append(glMetricNames.get(i)).append('=');
                if (isPctSubmetric(type, glMetricSubmetrics[i])) {
                    double v = values[i];
                    if (Double.isNaN(v)) {
                        sb.append("n/a");
                    } else {
                        sb.append(String.format("%.2f%%", v));
                    }
                } else {
                    sb.append(String.format("%.4g", values[i]));
                }
            }
            VoxelRMod.LOGGER.info("[VoxelR][nvperf][gl] capture RESULT: {}", sb);
        } else {
            VoxelRMod.LOGGER.warn("[VoxelR][nvperf][gl] EvaluateToGpuValues status={}", st);
        }

        NvPerfHost.NVPW_OpenGL_Profiler_GraphicsContext_EndSession_Params es =
                new NvPerfHost.NVPW_OpenGL_Profiler_GraphicsContext_EndSession_Params();
        es.structSize = new SIZE_T(es.size());
        es.pPriv = Pointer.NULL;
        st = nv.NVPW_OpenGL_Profiler_GraphicsContext_EndSession(es);
        VoxelRMod.LOGGER.info("[VoxelR][nvperf][gl] EndSession status={} (0=ok)", st);

        for (Pointer p : glKeepAlive) {
            if (p instanceof Memory) {
                try { ((Memory) p).close(); } catch (Throwable ignored) { }
            }
        }
        glKeepAlive.clear();
        glCounterDataImageMem = null;
        glCounterDataScratchMem = null;
        glConfigImageMem = null;
        glEvalRequestsMem = null;
        glRangeNameMem = null;
        glPassOpen = false;
        glSessionActive = false;
        glSessionStarted = false;
        glLastFinishMs = System.currentTimeMillis();
        VoxelRMod.LOGGER.info("[VoxelR][nvperf][gl] DDA capture finished");
    }
}


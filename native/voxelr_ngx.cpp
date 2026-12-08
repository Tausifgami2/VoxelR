// ===========================================================================
// voxelr_ngx.cpp — flat C shim over NVIDIA NGX (DLSS) for VoxelR.
//
// Why a shim:
//   * NVIDIA's loader library (nvsdk_ngx_d.lib) is MSVC-only and cannot be
//     linked by MinGW (it pulls MSVC CRT/C++ runtime symbols).
//   * nvngx_dlss.dll does not export the loader-layer helpers (parameter
//     allocation, the NVSDK_NGX_Parameter_Set*/Get* free functions) or
//     GetCapabilityParameters. The system dispatcher nvngx.dll does export
//     GetCapabilityParameters, so we prefer it and fall back to
//     PopulateParameters_Impl + our own parameter object.
//
// So this file:
//   1. Implements the loader-layer free functions as forwarders to the
//      NVSDK_NGX_Parameter virtual interface (so the NGX header inline helpers
//      link).
//   2. Loads the NGX DLL at runtime with LoadLibrary/GetProcAddress; nothing is
//      linked statically.
//   3. Exposes a tiny flat C surface (voxelr_ngx_*) that Java calls via JNA —
//      no JNI headers required.
//
// Build: native/build-native.ps1 (MinGW g++ + vendored NGX/Vulkan headers).
// ===========================================================================

#define WIN32_LEAN_AND_MEAN
#include <windows.h>

#include <vulkan/vulkan.h>   // MUST precede the NGX headers (they use Vk* types)

#include <cstdint>
#include <cstdio>
#include <string>
#include <vector>
#include <unordered_map>

#include "nvsdk_ngx.h"
#include "nvsdk_ngx_vk.h"
#include "nvsdk_ngx_helpers.h"
#include "nvsdk_ngx_helpers_vk.h"
// DLSS Ray Reconstruction (DLSS-D) — the denoiser+upscaler ("RR") feature. Its
// runtime is a SEPARATE feature DLL (nvngx_dlssd.dll) from the SR one
// (nvngx_dlss.dll); both must be discoverable by the NGX loader.
#include "nvsdk_ngx_defs_dlssd.h"
#include "nvsdk_ngx_params_dlssd.h"
#include "nvsdk_ngx_helpers_dlssd_vk.h"

// ---------------------------------------------------------------------------
// 1. Loader-layer free functions.
//
// IMPORTANT: this driver's Vulkan NGX runtime (_nvngx.dll) uses a DIFFERENT
// NVSDK_NGX_Parameter vtable layout than the vendored header:
//   0=Set(ULL)  1=Set(D3D11,no-op) 2=Set(D3D12,no-op) 3=Set(uint)
//   4=Set(int)  5=Set(double)      6=Set(float)       7=Set(void*)
//   8=Get(ULL)  11=Get(uint) 12=Get(int) 13=Get(double) 14=Get(float)
// The feature DLL stores/reads RESOURCES as ULL (Set slot 0 / Get slot 8) and
// FLOATS via slots 6 / 14. The vendored header's virtual overloads pick the
// wrong slots (e.g. Set(float) lands on the dead slot 1), so the stock helper
// paths silently produced no-op parameters. These forwarders therefore drive
// the runtime's real slots directly.
// ---------------------------------------------------------------------------
static inline void* voxelrParamVt(NVSDK_NGX_Parameter* p) { return p ? *(void***)p : nullptr; }

static inline void ngxSetULL(NVSDK_NGX_Parameter* p, const char* n, unsigned long long v) {
    void** vt = (void**)voxelrParamVt(p); if (!vt) return;
    ((void(*)(void*, const char*, unsigned long long))vt[0])((void*)p, n, v);
}
static inline void ngxSetF(NVSDK_NGX_Parameter* p, const char* n, float v) {
    void** vt = (void**)voxelrParamVt(p); if (!vt) return;
    ((void(*)(void*, const char*, float))vt[6])((void*)p, n, v);
}
static inline void ngxSetD(NVSDK_NGX_Parameter* p, const char* n, double v) {
    void** vt = (void**)voxelrParamVt(p); if (!vt) return;
    ((void(*)(void*, const char*, double))vt[5])((void*)p, n, v);
}
static inline void ngxSetUI(NVSDK_NGX_Parameter* p, const char* n, unsigned int v) {
    void** vt = (void**)voxelrParamVt(p); if (!vt) return;
    ((void(*)(void*, const char*, unsigned int))vt[3])((void*)p, n, v);
}
static inline void ngxSetI(NVSDK_NGX_Parameter* p, const char* n, int v) {
    void** vt = (void**)voxelrParamVt(p); if (!vt) return;
    ((void(*)(void*, const char*, int))vt[4])((void*)p, n, v);
}
// Resources are consumed through Get(ULL); store the pointer as a ULL.
static inline void ngxSetRes(NVSDK_NGX_Parameter* p, const char* n, void* v) {
    ngxSetULL(p, n, (unsigned long long)(uintptr_t)v);
}
// Plain void* parameter (e.g. the RR world->view / view->clip matrices, which
// the DLSS-D eval helper stores via SetVoidPointer). Slot 7 = Set(void*).
static inline void ngxSetPtr(NVSDK_NGX_Parameter* p, const char* n, void* v) {
    void** vt = (void**)voxelrParamVt(p); if (!vt) return;
    ((void(*)(void*, const char*, void*))vt[7])((void*)p, n, v);
}

static inline NVSDK_NGX_Result ngxGetULL(NVSDK_NGX_Parameter* p, const char* n, unsigned long long* v) {
    void** vt = (void**)voxelrParamVt(p); if (!vt) return NVSDK_NGX_Result_Fail;
    return ((NVSDK_NGX_Result(*)(void*, const char*, unsigned long long*))vt[8])((void*)p, n, v);
}
static inline NVSDK_NGX_Result ngxGetUI(NVSDK_NGX_Parameter* p, const char* n, unsigned int* v) {
    void** vt = (void**)voxelrParamVt(p); if (!vt) return NVSDK_NGX_Result_Fail;
    return ((NVSDK_NGX_Result(*)(void*, const char*, unsigned int*))vt[11])((void*)p, n, v);
}
static inline NVSDK_NGX_Result ngxGetI(NVSDK_NGX_Parameter* p, const char* n, int* v) {
    void** vt = (void**)voxelrParamVt(p); if (!vt) return NVSDK_NGX_Result_Fail;
    return ((NVSDK_NGX_Result(*)(void*, const char*, int*))vt[12])((void*)p, n, v);
}
static inline NVSDK_NGX_Result ngxGetD(NVSDK_NGX_Parameter* p, const char* n, double* v) {
    void** vt = (void**)voxelrParamVt(p); if (!vt) return NVSDK_NGX_Result_Fail;
    return ((NVSDK_NGX_Result(*)(void*, const char*, double*))vt[13])((void*)p, n, v);
}
static inline NVSDK_NGX_Result ngxGetF(NVSDK_NGX_Parameter* p, const char* n, float* v) {
    void** vt = (void**)voxelrParamVt(p); if (!vt) return NVSDK_NGX_Result_Fail;
    return ((NVSDK_NGX_Result(*)(void*, const char*, float*))vt[14])((void*)p, n, v);
}
static inline NVSDK_NGX_Result ngxGetRes(NVSDK_NGX_Parameter* p, const char* n, void** v) {
    unsigned long long u = 0;
    NVSDK_NGX_Result r = ngxGetULL(p, n, &u);
    if (v) *v = (void*)(uintptr_t)u;
    return r;
}

extern "C" {

void NVSDK_CONV NVSDK_NGX_Parameter_SetULL(NVSDK_NGX_Parameter* p, const char* n, unsigned long long v) { ngxSetULL(p, n, v); }
void NVSDK_CONV NVSDK_NGX_Parameter_SetF(NVSDK_NGX_Parameter* p, const char* n, float v)            { ngxSetF(p, n, v); }
void NVSDK_CONV NVSDK_NGX_Parameter_SetD(NVSDK_NGX_Parameter* p, const char* n, double v)           { ngxSetD(p, n, v); }
void NVSDK_CONV NVSDK_NGX_Parameter_SetUI(NVSDK_NGX_Parameter* p, const char* n, unsigned int v)    { ngxSetUI(p, n, v); }
void NVSDK_CONV NVSDK_NGX_Parameter_SetI(NVSDK_NGX_Parameter* p, const char* n, int v)              { ngxSetI(p, n, v); }
void NVSDK_CONV NVSDK_NGX_Parameter_SetD3d11Resource(NVSDK_NGX_Parameter* p, const char* n, ID3D11Resource* v) { (void)p; (void)n; (void)v; }
void NVSDK_CONV NVSDK_NGX_Parameter_SetD3d12Resource(NVSDK_NGX_Parameter* p, const char* n, ID3D12Resource* v) { (void)p; (void)n; (void)v; }
void NVSDK_CONV NVSDK_NGX_Parameter_SetVoidPointer(NVSDK_NGX_Parameter* p, const char* n, void* v)  { ngxSetRes(p, n, v); }

NVSDK_NGX_Result NVSDK_CONV NVSDK_NGX_Parameter_GetULL(NVSDK_NGX_Parameter* p, const char* n, unsigned long long* v) { return ngxGetULL(p, n, v); }
NVSDK_NGX_Result NVSDK_CONV NVSDK_NGX_Parameter_GetF(NVSDK_NGX_Parameter* p, const char* n, float* v)                { return ngxGetF(p, n, v); }
NVSDK_NGX_Result NVSDK_CONV NVSDK_NGX_Parameter_GetD(NVSDK_NGX_Parameter* p, const char* n, double* v)               { return ngxGetD(p, n, v); }
NVSDK_NGX_Result NVSDK_CONV NVSDK_NGX_Parameter_GetUI(NVSDK_NGX_Parameter* p, const char* n, unsigned int* v)        { return ngxGetUI(p, n, v); }
NVSDK_NGX_Result NVSDK_CONV NVSDK_NGX_Parameter_GetI(NVSDK_NGX_Parameter* p, const char* n, int* v)                  { return ngxGetI(p, n, v); }
NVSDK_NGX_Result NVSDK_CONV NVSDK_NGX_Parameter_GetD3d11Resource(NVSDK_NGX_Parameter* p, const char* n, ID3D11Resource** v) { return ngxGetRes(p, n, (void**)v); }
NVSDK_NGX_Result NVSDK_CONV NVSDK_NGX_Parameter_GetD3d12Resource(NVSDK_NGX_Parameter* p, const char* n, ID3D12Resource** v) { return ngxGetRes(p, n, (void**)v); }
NVSDK_NGX_Result NVSDK_CONV NVSDK_NGX_Parameter_GetVoidPointer(NVSDK_NGX_Parameter* p, const char* n, void** v)      { return ngxGetRes(p, n, v); }

} // extern "C"

namespace {

// ---------------------------------------------------------------------------
// 2. Minimal NVSDK_NGX_Parameter implementation for the PopulateParameters
//    fallback (only used when the loaded DLL lacks GetCapabilityParameters).
// ---------------------------------------------------------------------------
struct ParamVal {
    int type = 0;               // 0=ull 1=f 2=d 3=ui 4=i 5=ptr
    unsigned long long u = 0;
    float  f = 0.0f;
    double d = 0.0;
    void*  p = nullptr;
};

class OwnParameters : public NVSDK_NGX_Parameter {
public:
    std::unordered_map<std::string, ParamVal> m;

    void Set(const char* n, unsigned long long v) override { if (n) { ParamVal& e = m[n]; e.type = 0; e.u = v; } }
    void Set(const char* n, float v) override              { if (n) { ParamVal& e = m[n]; e.type = 1; e.f = v; } }
    void Set(const char* n, double v) override             { if (n) { ParamVal& e = m[n]; e.type = 2; e.d = v; } }
    void Set(const char* n, unsigned int v) override       { if (n) { ParamVal& e = m[n]; e.type = 3; e.u = v; } }
    void Set(const char* n, int v) override                { if (n) { ParamVal& e = m[n]; e.type = 4; e.u = (unsigned long long)(long long)v; } }
    void Set(const char* n, ID3D11Resource* v) override    { if (n) { ParamVal& e = m[n]; e.type = 5; e.p = v; } }
    void Set(const char* n, ID3D12Resource* v) override    { if (n) { ParamVal& e = m[n]; e.type = 5; e.p = v; } }
    void Set(const char* n, void* v) override              { if (n) { ParamVal& e = m[n]; e.type = 5; e.p = v; } }

    NVSDK_NGX_Result Get(const char* n, unsigned long long* o) const override { const ParamVal* e = find(n); if (!e || !o) return NVSDK_NGX_Result_Fail; *o = asU(e); return NVSDK_NGX_Result_Success; }
    NVSDK_NGX_Result Get(const char* n, float* o) const override              { const ParamVal* e = find(n); if (!e || !o) return NVSDK_NGX_Result_Fail; *o = asF(e); return NVSDK_NGX_Result_Success; }
    NVSDK_NGX_Result Get(const char* n, double* o) const override             { const ParamVal* e = find(n); if (!e || !o) return NVSDK_NGX_Result_Fail; *o = (double)asF(e); return NVSDK_NGX_Result_Success; }
    NVSDK_NGX_Result Get(const char* n, unsigned int* o) const override       { const ParamVal* e = find(n); if (!e || !o) return NVSDK_NGX_Result_Fail; *o = (unsigned int)asU(e); return NVSDK_NGX_Result_Success; }
    NVSDK_NGX_Result Get(const char* n, int* o) const override                { const ParamVal* e = find(n); if (!e || !o) return NVSDK_NGX_Result_Fail; *o = (int)asU(e); return NVSDK_NGX_Result_Success; }
    NVSDK_NGX_Result Get(const char* n, ID3D11Resource** o) const override    { const ParamVal* e = find(n); if (!e || !o) return NVSDK_NGX_Result_Fail; *o = (ID3D11Resource*)e->p; return NVSDK_NGX_Result_Success; }
    NVSDK_NGX_Result Get(const char* n, ID3D12Resource** o) const override    { const ParamVal* e = find(n); if (!e || !o) return NVSDK_NGX_Result_Fail; *o = (ID3D12Resource*)e->p; return NVSDK_NGX_Result_Success; }
    NVSDK_NGX_Result Get(const char* n, void** o) const override              { const ParamVal* e = find(n); if (!e || !o) return NVSDK_NGX_Result_Fail; *o = e->p; return NVSDK_NGX_Result_Success; }

    void Reset() override { m.clear(); }

private:
    const ParamVal* find(const char* n) const {
        if (!n) return nullptr;
        auto it = m.find(n);
        return it == m.end() ? nullptr : &it->second;
    }
    static unsigned long long asU(const ParamVal* e) {
        switch (e->type) {
            case 0: case 3: return e->u;
            case 1: return (unsigned long long)e->f;
            case 2: return (unsigned long long)e->d;
            case 4: return (unsigned long long)(int)(uint32_t)e->u;
            default: return (unsigned long long)(uintptr_t)e->p;
        }
    }
    static float asF(const ParamVal* e) {
        switch (e->type) {
            case 1: return e->f;
            case 2: return (float)e->d;
            case 0: case 3: case 4: return (float)asU(e);
            default: return 0.0f;
        }
    }
};

// ---------------------------------------------------------------------------
// 3. Dynamic entry points + state.
// ---------------------------------------------------------------------------
// NVSDK_NGX_VULKAN_Init has two ABIs in the headers: the "normal" build takes
// (appId, path, instance, pd, device, GIPA, GDPA, FeatureCommonInfo, version),
// while the "snippet" build takes only (appId, path, instance, pd, device,
// version). NVSDK_NGX_VULKAN_Init_Ext has a single 7-argument ABI in both
// builds, so we prefer it — that also guarantees the runtime receives the real
// SDK version (passing a non-null GIPA to a snippet-ABI Init is misread as the
// version, which is exactly why a real GIPA produced FAIL_OutOfDate).
typedef NVSDK_NGX_Result (NVSDK_CONV *PFN_Init)(
    unsigned long long, const wchar_t*, VkInstance, VkPhysicalDevice, VkDevice,
    PFN_vkGetInstanceProcAddr, PFN_vkGetDeviceProcAddr,
    const NVSDK_NGX_FeatureCommonInfo*, NVSDK_NGX_Version);
typedef NVSDK_NGX_Result (NVSDK_CONV *PFN_InitExt)(
    unsigned long long, const wchar_t*, VkInstance, VkPhysicalDevice, VkDevice,
    NVSDK_NGX_Version, const NVSDK_NGX_Parameter*);
// NVSDK_NGX_Init_with_ProjectID: the documented path for an app that has no
// NVIDIA-assigned application id. ProjectId must be GUID-like.
typedef NVSDK_NGX_Result (NVSDK_CONV *PFN_InitProjectId)(
    const char*, NVSDK_NGX_EngineType, const char*, const wchar_t*,
    VkInstance, VkPhysicalDevice, VkDevice,
    PFN_vkGetInstanceProcAddr, PFN_vkGetDeviceProcAddr,
    const NVSDK_NGX_FeatureCommonInfo*, NVSDK_NGX_Version);
typedef NVSDK_NGX_Result (NVSDK_CONV *PFN_GetCapabilityParameters)(NVSDK_NGX_Parameter**);
typedef NVSDK_NGX_Result (NVSDK_CONV *PFN_Populate)(NVSDK_NGX_Parameter*);
typedef NVSDK_NGX_Result (NVSDK_CONV *PFN_CreateFeature1)(VkDevice, VkCommandBuffer, NVSDK_NGX_Feature, const NVSDK_NGX_Parameter*, NVSDK_NGX_Handle**);
typedef NVSDK_NGX_Result (NVSDK_CONV *PFN_EvaluateFeature)(VkCommandBuffer, const NVSDK_NGX_Handle*, const NVSDK_NGX_Parameter*, PFN_NVSDK_NGX_ProgressCallback);
// The _C variant differs only in the progress-callback type; both are just
// function pointers and we always pass null, so a void* is ABI-identical.
typedef NVSDK_NGX_Result (NVSDK_CONV *PFN_EvaluateFeatureC)(VkCommandBuffer, const NVSDK_NGX_Handle*, const NVSDK_NGX_Parameter*, void*);
typedef NVSDK_NGX_Result (NVSDK_CONV *PFN_ReleaseFeature)(NVSDK_NGX_Handle*);
typedef NVSDK_NGX_Result (NVSDK_CONV *PFN_Shutdown)(void);
typedef NVSDK_NGX_Result (NVSDK_CONV *PFN_Shutdown1)(VkDevice);

struct NgxState {
    HMODULE   module     = nullptr;
    std::string modulePath;
    PFN_Init             init      = nullptr;
    PFN_InitExt          initExt   = nullptr;
    PFN_InitProjectId    initProjectId = nullptr;
    PFN_GetCapabilityParameters getCap = nullptr;
    PFN_Populate         populate  = nullptr;
    PFN_CreateFeature1   create    = nullptr;
    PFN_EvaluateFeature  evaluate  = nullptr;
    PFN_EvaluateFeatureC evaluateC = nullptr;
    PFN_ReleaseFeature   release   = nullptr;
    PFN_Shutdown         shutdown  = nullptr;
    PFN_Shutdown1        shutdown1 = nullptr;

    // Live DLSS feature (stage 2): created once per render size, released on
    // resize / shutdown.
    NVSDK_NGX_Handle*    featureHandle = nullptr;
    int                  featRenderW = 0, featRenderH = 0;
    int                  featTargetW = 0, featTargetH = 0;
    int                  featPerfQuality = -1;
    // True when the live feature is DLSS Ray Reconstruction (DLSS-D) rather than
    // SuperResolution. Only affects which evaluate entry point is legal.
    bool                 rrFeature = false;
    // DLSS render-preset hint (NVSDK_NGX_DLSS_Hint_Render_Preset). 0 = engine
    // default (preset K / transformer for Quality). Applied at feature create.
    int                  presetHint = 0;
    // Ray Reconstruction preset hint (NVSDK_NGX_RayReconstruction_Hint_Render_*
    // Preset_*). 5 = E (transformer), which is what the known-good Radiance/MCVR
    // path ships as its default. 0 leaves the engine default untouched.
    int                  rrPresetHint = 5;

    // DLSS feature DLL, preloaded by full path so the loader's base-name search
    // resolves to this exact module even when it is not beside the executable.
    HMODULE      featureModule   = nullptr;
    std::wstring featurePath;
    PFN_Populate featurePopulate = nullptr;
    OwnParameters* featureParams = nullptr;
    // Ray Reconstruction runtime (nvngx_dlssd.dll), preloaded the same way.
    HMODULE      featureModuleDlssd = nullptr;
    std::wstring featurePathDlssd;
    // Dispatcher's own parameters, captured so we can pre-check DLSS-D
    // (Ray Reconstruction) availability before calling CreateFeature.
    bool                 dlssdAvailable = false;
    // Index of the RR create-variant that actually succeeded (-1 = not found
    // yet, so the next create sweeps every variant once).
    int                  rrVariant = -1;

    NVSDK_NGX_Parameter* capParams = nullptr;
    OwnParameters*       ownParams = nullptr;
    bool                 initialized = false;
    bool                 available   = false;

    std::wstring         lastModulePathW;
    std::vector<std::wstring> featureDirs;
    std::string          status = "not initialized";
};

NgxState g;

// ---------------------------------------------------------------------------
// 4. Helpers.
// ---------------------------------------------------------------------------
std::wstring toWide(const char* s) {
    if (!s || !*s) return std::wstring();
    int n = MultiByteToWideChar(CP_UTF8, 0, s, -1, nullptr, 0);
    if (n <= 0) return std::wstring();
    std::wstring w((size_t)n - 1, L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s, -1, &w[0], n);
    return w;
}

std::string toNarrow(const std::wstring& w) {
    if (w.empty()) return std::string();
    int n = WideCharToMultiByte(CP_UTF8, 0, w.c_str(), (int)w.size(), nullptr, 0, nullptr, nullptr);
    if (n <= 0) return std::string();
    std::string s((size_t)n, '\0');
    WideCharToMultiByte(CP_UTF8, 0, w.c_str(), (int)w.size(), &s[0], n, nullptr, nullptr);
    return s;
}

std::wstring dirOf(const std::wstring& path) {
    size_t p = path.find_last_of(L"\\/");
    return (p == std::wstring::npos) ? std::wstring() : path.substr(0, p);
}

bool fileExists(const std::wstring& p) {
    DWORD a = GetFileAttributesW(p.c_str());
    return a != INVALID_FILE_ATTRIBUTES && !(a & FILE_ATTRIBUTE_DIRECTORY);
}

bool dirExists(const std::wstring& p) {
    DWORD a = GetFileAttributesW(p.c_str());
    return a != INVALID_FILE_ATTRIBUTES && (a & FILE_ATTRIBUTE_DIRECTORY);
}

std::wstring joinPath(const std::wstring& dir, const wchar_t* leaf) {
    if (dir.empty()) return std::wstring(leaf);
    wchar_t tail = dir.back();
    if (tail == L'\\' || tail == L'/') return dir + leaf;
    return dir + L"\\" + leaf;
}

std::wstring moduleDir() {
    HMODULE self = nullptr;
    if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                            (LPCWSTR)(const void*)&moduleDir, &self)) {
        return std::wstring();
    }
    wchar_t buf[MAX_PATH * 2];
    DWORD n = GetModuleFileNameW(self, buf, (DWORD)(sizeof(buf) / sizeof(buf[0])));
    if (n == 0) return std::wstring();
    return dirOf(std::wstring(buf, n));
}

std::wstring exeDir() {
    wchar_t buf[MAX_PATH * 2];
    DWORD n = GetModuleFileNameW(nullptr, buf, (DWORD)(sizeof(buf) / sizeof(buf[0])));
    if (n == 0) return std::wstring();
    return dirOf(std::wstring(buf, n));
}

// Scan C:\Windows\System32\DriverStore\FileRepository\nv*\ for a leaf file.
// (FindFirstFile only supports wildcards in the final component, so enumerate
// the repository directories first and test each for the leaf.)
void scanDriverStore(const wchar_t* leaf, std::vector<std::wstring>& out) {
    const std::wstring repo = L"C:\\Windows\\System32\\DriverStore\\FileRepository";
    WIN32_FIND_DATAW fd;
    std::wstring pat = repo + L"\\nv*";
    HANDLE h = FindFirstFileW(pat.c_str(), &fd);
    if (h == INVALID_HANDLE_VALUE) return;
    do {
        if ((fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) &&
            wcscmp(fd.cFileName, L".") != 0 && wcscmp(fd.cFileName, L"..") != 0) {
            std::wstring cand = repo + L"\\" + fd.cFileName + L"\\" + leaf;
            if (fileExists(cand)) out.push_back(cand);
        }
    } while (FindNextFileW(h, &fd));
    FindClose(h);
}

void addFeatureDir(std::vector<std::wstring>& dirs, const std::wstring& dir) {
    if (dir.empty()) return;
    for (const auto& d : dirs) if (_wcsicmp(d.c_str(), dir.c_str()) == 0) return;
    dirs.push_back(dir);
}

std::vector<std::wstring> candidateDispatchers(const std::wstring& overrideW) {
    std::vector<std::wstring> out;
    if (!overrideW.empty()) {
        if (dirExists(overrideW)) {
            out.push_back(joinPath(overrideW, L"nvngx.dll"));
        } else {
            out.push_back(overrideW);
        }
    }
    // Standard search path (System32 / app dir / PATH).
    out.push_back(L"nvngx.dll");
    // Next to the shim (build/runtime may drop a copy there).
    std::wstring mdir = moduleDir();
    if (!mdir.empty()) {
        out.push_back(joinPath(mdir, L"nvngx.dll"));
    }
    std::wstring edir = exeDir();
    if (!edir.empty()) out.push_back(joinPath(edir, L"nvngx.dll"));
    // Driver store (this is where the current NVIDIA driver installs nvngx.dll).
    scanDriverStore(L"nvngx.dll", out);
    return out;
}

std::vector<std::wstring> candidateFeatureDirs(const std::wstring& overrideW) {
    std::vector<std::wstring> dirs;
    std::wstring mdir = moduleDir();
    if (!mdir.empty()) addFeatureDir(dirs, mdir);
    std::wstring edir = exeDir();
    if (!edir.empty()) addFeatureDir(dirs, edir);
    if (!overrideW.empty()) {
        std::wstring d = dirExists(overrideW) ? overrideW : dirOf(overrideW);
        addFeatureDir(dirs, d);
    }
    // Driver store dirs that actually contain the DLSS feature DLL.
    std::vector<std::wstring> ds;
    scanDriverStore(L"nvngx_dlss.dll", ds);
    for (const auto& d : ds) addFeatureDir(dirs, dirOf(d));
    // Drop dirs that do not actually contain a feature DLL (keeps the list tight).
    std::vector<std::wstring> kept;
    for (const auto& d : dirs) {
        if (fileExists(joinPath(d, L"nvngx_dlss.dll")) ||
            fileExists(joinPath(d, L"nvngx_dlssd.dll"))) kept.push_back(d);
    }
    return kept;
}

void setStatus(const std::string& s) {
    g.status = s;
    OutputDebugStringA((("[VoxelR][dlss] " + s + "\n")).c_str());
}

// NGX log forwarding. Always writes to %TEMP%\voxelr-native\ngx.log so the
// dispatcher's own diagnostics for a rejected CreateFeature (e.g. the exact
// InvalidParameter cause) survive even when the game's stdout is not captured.
// VOXELR_NGX_VERBOSE=1 additionally raises the level to VERBOSE.
static void ngxAppendLogFile(const char* line) {
    static FILE* f = nullptr;
    static bool opened = false;
    if (!opened) {
        opened = true;
        wchar_t tmp[MAX_PATH];
        DWORD n = GetTempPathW(MAX_PATH, tmp);
        if (n > 0 && n < MAX_PATH) {
            std::wstring dir = std::wstring(tmp) + L"voxelr-native";
            CreateDirectoryW(dir.c_str(), nullptr);
            std::wstring p = dir + L"\\ngx.log";
            f = _wfopen(p.c_str(), L"w");
        }
    }
    if (f) { std::fprintf(f, "%s\n", line); std::fflush(f); }
}

void NVSDK_CONV ngxLogCallback(const char* msg, NVSDK_NGX_Logging_Level level, NVSDK_NGX_Feature src) {
    (void)level; (void)src;
    if (!msg) return;
    std::fprintf(stdout, "[ngx] %s\n", msg); std::fflush(stdout);
    ngxAppendLogFile(msg);
}

// Defined after loadDispatcher; declared here so it can be called from there.
bool preloadFeatureDll();
NVSDK_NGX_Parameter* ensureFeatureParams();

bool resolveExports() {
    g.init          = (PFN_Init)GetProcAddress(g.module, "NVSDK_NGX_VULKAN_Init");
    g.initExt       = (PFN_InitExt)GetProcAddress(g.module, "NVSDK_NGX_VULKAN_Init_Ext");
    g.initProjectId = (PFN_InitProjectId)GetProcAddress(g.module, "NVSDK_NGX_VULKAN_Init_with_ProjectID");
    g.getCap    = (PFN_GetCapabilityParameters)GetProcAddress(g.module, "NVSDK_NGX_VULKAN_GetCapabilityParameters");
    g.populate  = (PFN_Populate)GetProcAddress(g.module, "NVSDK_NGX_VULKAN_PopulateParameters_Impl");
    g.create    = (PFN_CreateFeature1)GetProcAddress(g.module, "NVSDK_NGX_VULKAN_CreateFeature1");
    g.evaluate  = (PFN_EvaluateFeature)GetProcAddress(g.module, "NVSDK_NGX_VULKAN_EvaluateFeature");
    g.evaluateC = (PFN_EvaluateFeatureC)GetProcAddress(g.module, "NVSDK_NGX_VULKAN_EvaluateFeature_C");
    g.release   = (PFN_ReleaseFeature)GetProcAddress(g.module, "NVSDK_NGX_VULKAN_ReleaseFeature");
    g.shutdown  = (PFN_Shutdown)GetProcAddress(g.module, "NVSDK_NGX_VULKAN_Shutdown");
    g.shutdown1 = (PFN_Shutdown1)GetProcAddress(g.module, "NVSDK_NGX_VULKAN_Shutdown1");
    return (g.init != nullptr || g.initExt != nullptr || g.initProjectId != nullptr)
        && (g.getCap != nullptr || g.populate != nullptr)
        && g.create != nullptr && g.evaluate != nullptr;
}

bool loadDispatcher(const std::wstring& overrideW) {
    if (g.module) return true;
    std::vector<std::wstring> cands = candidateDispatchers(overrideW);
    std::vector<std::wstring> featureDirs = candidateFeatureDirs(overrideW);

    for (const auto& c : cands) {
        HMODULE h = LoadLibraryExW(c.c_str(), nullptr, LOAD_WITH_ALTERED_SEARCH_PATH);
        if (!h) continue;
        g.module = h;
        g.modulePath = "<loaded>";
        g.lastModulePathW = c;
        if (resolveExports()) {
            setStatus("loaded NGX DLL: " + toNarrow(c));
            // Remember feature dirs discovered because we loaded this module.
            std::wstring d = dirExists(c) ? c : dirOf(c);
            addFeatureDir(featureDirs, d);
            g.featureDirs = featureDirs;
            // Make the DLSS feature DLL visible to the loader's capability probe.
            preloadFeatureDll();
            return true;
        }
        // Not an NGX DLL we can drive; unload and keep looking.
        FreeLibrary(h);
        g.module = nullptr;
        g.init = nullptr; g.initExt = nullptr; g.getCap = nullptr; g.populate = nullptr;
        g.create = nullptr; g.evaluate = nullptr; g.evaluateC = nullptr; g.release = nullptr;
        g.shutdown = nullptr; g.shutdown1 = nullptr;
    }
    setStatus("nvngx.dll not found (set dlssDll in VoxelR.json)");
    return false;
}

void releaseParams() {
    if (g.ownParams) { delete g.ownParams; g.ownParams = nullptr; }
    g.capParams = nullptr;
}

// Preload the DLSS feature DLL so the NGX loader's capability probe finds it.
//
// The driver loader scans the directory of the module that called
// NVSDK_NGX_VULKAN_Init (this shim), NOT the process cwd and NOT
// FeatureCommonInfo.PathListInfo. So we copy the feature DLL we discovered
// (Remix / override / driver store) next to ourselves once, then load it by
// full path. The copy is cached; later launches skip it.
//
// Two runtime DLLs exist: nvngx_dlss.dll (SuperResolution) and nvngx_dlssd.dll
// (Ray Reconstruction / denoiser). Ray Reconstruction needs the latter; both
// are preloaded when present so either feature can be created.
bool preloadOneFeatureDll(const wchar_t* leaf, HMODULE& outModule, std::wstring& outPath) {
    if (outModule) return true;

    std::wstring mdir = moduleDir();
    std::wstring local;
    if (!mdir.empty()) {
        local = joinPath(mdir, leaf);
        if (!fileExists(local)) {
            for (const auto& d : g.featureDirs) {
                std::wstring src = joinPath(d, leaf);
                if (!fileExists(src)) continue;
                if (_wcsicmp(src.c_str(), local.c_str()) == 0) continue;
                if (CopyFileW(src.c_str(), local.c_str(), FALSE)) {
                    setStatus(std::string("copied ") + toNarrow(leaf) + " beside shim: " + toNarrow(src));
                } else {
                    continue;
                }
                break;
            }
        }
    }
    if (local.empty() || !fileExists(local)) {
        // Last resort: any discovered dir (works when it is already the shim dir).
        for (const auto& d : g.featureDirs) {
            std::wstring f = joinPath(d, leaf);
            if (fileExists(f)) { local = f; break; }
        }
    }
    if (local.empty() || !fileExists(local)) {
        return false;
    }

    HMODULE h = LoadLibraryW(local.c_str());
    if (!h) {
        setStatus(std::string("failed to load ") + toNarrow(leaf) + " from " + toNarrow(local));
        return false;
    }
    outModule = h;
    outPath   = local;
    // Ensure the loader also sees this directory in its search list.
    addFeatureDir(g.featureDirs, dirOf(local));
    return true;
}

bool preloadFeatureDll() {
    bool ok = preloadOneFeatureDll(L"nvngx_dlss.dll", g.featureModule, g.featurePath);
    if (ok) {
        g.featurePopulate = (PFN_Populate)GetProcAddress(g.featureModule, "NVSDK_NGX_VULKAN_PopulateParameters_Impl");
        setStatus("preloaded DLSS feature: " + toNarrow(g.featurePath));
    } else {
        setStatus("nvngx_dlss.dll not found (set dlssDll to a directory containing it)");
    }
    // Ray Reconstruction runtime is optional (older feature sets may lack it).
    if (preloadOneFeatureDll(L"nvngx_dlssd.dll", g.featureModuleDlssd, g.featurePathDlssd)) {
        std::fprintf(stdout, "[shim] preloaded DLSS-D (RR) feature: %s\n", toNarrow(g.featurePathDlssd).c_str());
        std::fflush(stdout);
    }
    return ok;
}

// Parameters populated by the feature DLL itself; used for optimal-size queries
// when the dispatcher's capability params lack the settings callback.
NVSDK_NGX_Parameter* ensureFeatureParams() {
    if (g.featureParams) return g.featureParams;
    if (!g.featurePopulate) return nullptr;
    g.featureParams = new OwnParameters();
    NVSDK_NGX_Result r = g.featurePopulate(g.featureParams);
    if (r != NVSDK_NGX_Result_Success) {
        delete g.featureParams;
        g.featureParams = nullptr;
        return nullptr;
    }
    return g.featureParams;
}

// Release the live DLSS feature (resize / mode change / shutdown).
void releaseDlssFeature() {
    if (g.featureHandle && g.release) {
        g.release(g.featureHandle);
    }
    g.featureHandle = nullptr;
    g.featRenderW = g.featRenderH = 0;
    g.featTargetW = g.featTargetH = 0;
    g.featPerfQuality = -1;
    g.rrFeature = false;
}

} // namespace

// ---------------------------------------------------------------------------
// 5. Exported flat C surface (called from Java via JNA).
// ---------------------------------------------------------------------------
extern "C" {

__declspec(dllexport) int voxelr_ngx_load(const char* dllPathOrDirUtf8) {
    std::wstring overrideW = toWide(dllPathOrDirUtf8);
    if (!loadDispatcher(overrideW)) return -1;
    return 0;
}

__declspec(dllexport) int voxelr_ngx_init(unsigned long long appId, const char* logDirUtf8,
                                          unsigned long long vkInstance, unsigned long long vkPhysicalDevice,
                                          unsigned long long vkDevice) {
    if (!g.module) {
        setStatus("init called before a successful load");
        return (int)NVSDK_NGX_Result_FAIL_NotInitialized;
    }

    std::wstring logDir = toWide(logDirUtf8);
    const wchar_t* logDirPtr = logDir.empty() ? L"." : logDir.c_str();

    // The NGX runtime needs the app's Vulkan dispatch to record DLSS work into
    // the app's command buffers. Resolve vkGetInstanceProcAddr/vkGetDeviceProcAddr
    // from the live instance (never pass null — EvaluateFeature rejects it).
    PFN_vkGetInstanceProcAddr gipa = nullptr;
    PFN_vkGetDeviceProcAddr gdpa = nullptr;
    {
        HMODULE vk = LoadLibraryW(L"vulkan-1.dll");
        if (vk) {
            gipa = (PFN_vkGetInstanceProcAddr)GetProcAddress(vk, "vkGetInstanceProcAddr");
            if (gipa) {
                gdpa = (PFN_vkGetDeviceProcAddr)gipa((VkInstance)vkInstance, "vkGetDeviceProcAddr");
            }
        }
    }
    std::fprintf(stdout, "[shim] vulkan proc-addr gipa=%d gdpa=%d\n", gipa ? 1 : 0, gdpa ? 1 : 0);
    std::fflush(stdout);

    // Allow the caller to request a specific NGX API version (the runtime rejects
    // versions newer than it supports with FAIL_OutOfDate).
    NVSDK_NGX_Version ver = NVSDK_NGX_Version_API;
    {
        wchar_t vbuf[32];
        DWORD n = GetEnvironmentVariableW(L"VOXELR_NGX_VERSION", vbuf, 32);
        if (n > 0 && n < 32) {
            ver = (NVSDK_NGX_Version)wcstoul(vbuf, nullptr, 0);
        }
    }
    // Passing proc-addr pointers makes this runtime return FAIL_OutOfDate, so
    // they are opt-in pending a matching runtime. Default: null (the runtime
    // still resolves Vulkan itself and init succeeds).
    if (GetEnvironmentVariableW(L"VOXELR_NGX_NO_GIPA", nullptr, 0) > 0) {
        gipa = nullptr;
        gdpa = nullptr;
    }
    std::fprintf(stdout, "[shim] requesting NGX version 0x%08X\n", (unsigned)ver);
    std::fflush(stdout);

    // Build the feature-directory search list for the dispatcher.
    std::vector<const wchar_t*> pathPtrs;
    for (const auto& d : g.featureDirs) pathPtrs.push_back(d.c_str());

    NVSDK_NGX_FeatureCommonInfo info{};
    if (!pathPtrs.empty()) {
        info.PathListInfo.Path = pathPtrs.data();
        info.PathListInfo.Length = (unsigned int)pathPtrs.size();
    }
    // Always capture the dispatcher's own log to %TEMP%\voxelr-native\ngx.log.
    // Level ON captures warnings/errors (the rejected-parameter detail); set
    // VOXELR_NGX_VERBOSE=1 to raise it to VERBOSE.
    info.LoggingInfo.LoggingCallback = ngxLogCallback;
    info.LoggingInfo.MinimumLoggingLevel =
        GetEnvironmentVariableW(L"VOXELR_NGX_VERBOSE", nullptr, 0) > 0
            ? NVSDK_NGX_LOGGING_LEVEL_VERBOSE
            : NVSDK_NGX_LOGGING_LEVEL_ON;
    info.LoggingInfo.DisableOtherLoggingSinks = false;

    // Pick the init entry point. appId 0 means "no NVIDIA-assigned id", for
    // which NGX documents NVSDK_NGX_Init_with_ProjectID + a GUID-like ProjectId
    // (engine type CUSTOM for a non-listed engine).
    auto projectId = [&]() -> const char* {
        static char s_projectId[80];
        DWORD n = GetEnvironmentVariableA("VOXELR_NGX_PROJECT_ID", s_projectId, sizeof(s_projectId));
        if (n > 0 && n < sizeof(s_projectId)) return s_projectId;
        return "8f2d6c1a-4b3e-4a7d-9c5f-2e1b0a9d8c7b"; // VoxelR's own project id
    };

    NVSDK_NGX_Result r;
    if (appId == 0 && g.initProjectId != nullptr) {
        const char* pid = projectId();
        std::fprintf(stdout, "[shim] calling NVSDK_NGX_VULKAN_Init_with_ProjectID (project=%s)\n", pid);
        std::fflush(stdout);
        r = g.initProjectId(pid, NVSDK_NGX_ENGINE_TYPE_CUSTOM, "1.0", logDirPtr,
                            (VkInstance)vkInstance, (VkPhysicalDevice)vkPhysicalDevice, (VkDevice)vkDevice,
                            gipa, gdpa, &info, ver);
    } else {
        bool useExt = (g.initExt != nullptr);
        if (GetEnvironmentVariableW(L"VOXELR_NGX_INIT_NORMAL", nullptr, 0) > 0) useExt = false;
        if (useExt) {
            std::fprintf(stdout, "[shim] calling NVSDK_NGX_VULKAN_Init_Ext (7-arg, version=0x%08X)\n", (unsigned)ver);
            std::fflush(stdout);
            r = g.initExt(appId, logDirPtr,
                          (VkInstance)vkInstance, (VkPhysicalDevice)vkPhysicalDevice, (VkDevice)vkDevice,
                          ver, nullptr);
        } else {
            std::fprintf(stdout, "[shim] calling NVSDK_NGX_VULKAN_Init (9-arg, gipa=%d gdpa=%d version=0x%08X)\n",
                         gipa ? 1 : 0, gdpa ? 1 : 0, (unsigned)ver);
            std::fflush(stdout);
            r = g.init(appId, logDirPtr,
                       (VkInstance)vkInstance, (VkPhysicalDevice)vkPhysicalDevice, (VkDevice)vkDevice,
                       gipa, gdpa, &info, ver);
        }
    }
    if (r != NVSDK_NGX_Result_Success) {
        char buf[160];
        std::snprintf(buf, sizeof(buf), "NGX_VULKAN_Init failed: 0x%08X", (unsigned)r);
        setStatus(buf);
        return (int)r;
    }

    // Capability parameters.
    if (g.getCap) {
        NVSDK_NGX_Parameter* p = nullptr;
        r = g.getCap(&p);
        if (r != NVSDK_NGX_Result_Success || !p) {
            char buf[160];
            std::snprintf(buf, sizeof(buf), "GetCapabilityParameters failed: 0x%08X", (unsigned)r);
            setStatus(buf);
            return (int)r;
        }
        g.capParams = p;
    } else if (g.populate) {
        g.ownParams = new OwnParameters();
        r = g.populate(g.ownParams);
        if (r != NVSDK_NGX_Result_Success) {
            char buf[160];
            std::snprintf(buf, sizeof(buf), "PopulateParameters_Impl failed: 0x%08X", (unsigned)r);
            setStatus(buf);
            releaseParams();
            return (int)r;
        }
        g.capParams = g.ownParams;
    }

    g.initialized = true;

    int available = 0;
    if (g.capParams) {
        g.capParams->Get(NVSDK_NGX_Parameter_SuperSampling_Available, &available);
    }
    g.available = available != 0;

    // Ray Reconstruction (DLSS-D) availability bit. Read through the runtime's
    // real Get(int) slot — the header's virtual order does not match this
    // runtime, so the free-function forwarder is used instead.
    if (g.capParams) {
        int denoiseAvail = 0;
        if (ngxGetI(g.capParams, NVSDK_NGX_Parameter_SuperSamplingDenoising_Available, &denoiseAvail)
                == NVSDK_NGX_Result_Success) {
            g.dlssdAvailable = denoiseAvail != 0;
        }
        std::fprintf(stdout, "[shim] cap: superSamplingAvail=%d rayReconstructionAvail=%d\n",
                     available, g.dlssdAvailable ? 1 : 0);
        std::fflush(stdout);

        // RR product health: Available only says "the GPU/driver can do it". The
        // per-product FeatureInitResult says whether the dlssd runtime actually
        // initialised. A non-success here explains CreateFeature InvalidParameter
        // even when Available=1.
        int rrNeedsDriver = -1, rrInit = -1;
        unsigned int rrMaj = 0, rrMin = 0;
        ngxGetI(g.capParams, NVSDK_NGX_Parameter_SuperSamplingDenoising_NeedsUpdatedDriver, &rrNeedsDriver);
        ngxGetUI(g.capParams, NVSDK_NGX_Parameter_SuperSamplingDenoising_MinDriverVersionMajor, &rrMaj);
        ngxGetUI(g.capParams, NVSDK_NGX_Parameter_SuperSamplingDenoising_MinDriverVersionMinor, &rrMin);
        unsigned int rrInitU = 0;
        NVSDK_NGX_Result rrFir =
            ngxGetUI(g.capParams, NVSDK_NGX_Parameter_SuperSamplingDenoising_FeatureInitResult, &rrInitU);
        if (rrFir != NVSDK_NGX_Result_Success) {
            rrFir = ngxGetI(g.capParams, NVSDK_NGX_Parameter_SuperSamplingDenoising_FeatureInitResult, &rrInit);
            rrInitU = (unsigned int)rrInit;
        }
        char rrbuf[220];
        std::snprintf(rrbuf, sizeof(rrbuf),
                      "cap: RR needsDriver=%d minDriver=%u.%u featureInitResult=0x%08X (get=0x%08X)",
                      rrNeedsDriver, rrMaj, rrMin, rrInitU, (unsigned)rrFir);
        std::fprintf(stdout, "[shim] %s\n", rrbuf);
        std::fflush(stdout);
        ngxAppendLogFile(rrbuf);
    }

    if (g.capParams) {
        int needsDriver = 0, featureInit = 0;
        unsigned int maj = 0, min = 0;
        g.capParams->Get(NVSDK_NGX_Parameter_SuperSampling_NeedsUpdatedDriver, &needsDriver);
        g.capParams->Get(NVSDK_NGX_Parameter_SuperSampling_MinDriverVersionMajor, &maj);
        g.capParams->Get(NVSDK_NGX_Parameter_SuperSampling_MinDriverVersionMinor, &min);
        NVSDK_NGX_Result fir = g.capParams->Get(NVSDK_NGX_Parameter_SuperSampling_FeatureInitResult, &featureInit);
        std::fprintf(stdout, "[shim] cap: avail=%d needsDriver=%d minDriver=%u.%u featureInitResult=0x%08X (get=0x%08X)\n",
                     available, needsDriver, maj, min, (unsigned)featureInit, (unsigned)fir);
        std::fflush(stdout);
    }
    setStatus(std::string("NGX init ok, DLSS available=") + (g.available ? "1" : "0") +
              " gipa=" + (gipa ? "1" : "0") + " gdpa=" + (gdpa ? "1" : "0") +
              " ver=" + std::to_string((unsigned)ver));
    return 0;
}

__declspec(dllexport) int voxelr_ngx_query_available(void) {
    return g.available ? 1 : 0;
}

__declspec(dllexport) int voxelr_ngx_optimal_size(int outWidth, int outHeight, int perfQuality,
                                                  int* outRenderWidth, int* outRenderHeight) {
    if (!g.initialized || !outRenderWidth || !outRenderHeight) return -1;

    auto query = [&](NVSDK_NGX_Parameter* params) -> NVSDK_NGX_Result {
        if (!params) return NVSDK_NGX_Result_FAIL_NotInitialized;
        unsigned int w = 0, h = 0, maxW = 0, maxH = 0, minW = 0, minH = 0;
        float sharpness = 0.0f;
        NVSDK_NGX_Result r = NGX_DLSS_GET_OPTIMAL_SETTINGS(
            params,
            (unsigned int)outWidth, (unsigned int)outHeight,
            (NVSDK_NGX_PerfQuality_Value)perfQuality,
            &w, &h, &maxW, &maxH, &minW, &minH, &sharpness);
        if (r == NVSDK_NGX_Result_Success && w > 0 && h > 0) {
            *outRenderWidth = (int)w;
            *outRenderHeight = (int)h;
        }
        return r;
    };

    // Preferred: dispatcher-provided capability params.
    NVSDK_NGX_Result r = query(g.capParams);
    if (r == NVSDK_NGX_Result_Success) return 0;

    // Fallback: params populated by the feature DLL itself. Some dispatchers do
    // not install the optimal-settings callback on the capability params.
    NVSDK_NGX_Parameter* fp = ensureFeatureParams();
    if (fp) {
        NVSDK_NGX_Result r2 = query(fp);
        if (r2 == NVSDK_NGX_Result_Success) return 0;
        return (int)r2;
    }
    return (int)r;
}

// RR-specific optimal input size. Ray Reconstruction uses its own callback
// (NVSDK_NGX_Parameter_DLSSDOptimalSettingsCallback) and can return a different
// (usually larger) render size than SR for the same output + quality. Passing an
// SR-derived size to NGX_VULKAN_CREATE_DLSSD is a documented InvalidParameter
// (0xBAD00005), so RR create must use this. The D3D helper
// (NGX_DLSSD_GET_OPTIMAL_SETTINGS) cannot be included here (it needs the D3D
// resource types), so the callback handshake is mirrored inline.
__declspec(dllexport) int voxelr_ngx_rr_optimal_size(int outWidth, int outHeight, int perfQuality,
                                                     int* outRenderWidth, int* outRenderHeight) {
    if (!g.initialized || !outRenderWidth || !outRenderHeight) return -1;

    auto query = [&](NVSDK_NGX_Parameter* params) -> NVSDK_NGX_Result {
        if (!params) return NVSDK_NGX_Result_FAIL_NotInitialized;
        void* callback = nullptr;
        NVSDK_NGX_Result gr = ngxGetRes(params, NVSDK_NGX_Parameter_DLSSDOptimalSettingsCallback, &callback);
        if (gr != NVSDK_NGX_Result_Success || !callback) return NVSDK_NGX_Result_FAIL_OutOfDate;

        ngxSetUI(params, NVSDK_NGX_Parameter_Width,  (unsigned int)outWidth);
        ngxSetUI(params, NVSDK_NGX_Parameter_Height, (unsigned int)outHeight);
        ngxSetI (params, NVSDK_NGX_Parameter_PerfQualityValue, perfQuality);
        ngxSetI (params, NVSDK_NGX_Parameter_RTXValue, 0);

        auto cb = (NVSDK_NGX_Result(NVSDK_CONV*)(NVSDK_NGX_Parameter*))callback;
        NVSDK_NGX_Result r = cb(params);
        if (r != NVSDK_NGX_Result_Success) return r;

        unsigned int w = 0, h = 0;
        ngxGetUI(params, NVSDK_NGX_Parameter_OutWidth,  &w);
        ngxGetUI(params, NVSDK_NGX_Parameter_OutHeight, &h);
        if (w > 0 && h > 0) {
            *outRenderWidth  = (int)w;
            *outRenderHeight = (int)h;
            return NVSDK_NGX_Result_Success;
        }
        return NVSDK_NGX_Result_FAIL_InvalidParameter;
    };

    NVSDK_NGX_Result r = query(g.capParams);
    if (r == NVSDK_NGX_Result_Success) return 0;

    NVSDK_NGX_Parameter* fp = ensureFeatureParams();
    if (fp) {
        NVSDK_NGX_Result r2 = query(fp);
        if (r2 == NVSDK_NGX_Result_Success) return 0;
        return (int)r2;
    }
    return (int)r;
}

// ---------------------------------------------------------------------------
// Stage-2: DLSS feature create / evaluate / release.
//
// Layout: the caller (DlssInterop) creates the shared images in GENERAL and
// records any layout/memory barriers itself; these entry points only drive the
// NGX parameter map and the feature, using the runtime's real vtable slots.
// ---------------------------------------------------------------------------

// Select the DLSS render preset (per NVSDK_NGX_DLSS_Hint_Render_Preset: 0=default,
// 5=E, 6=F, 10=J, 11=K, 12=L, 13=M). Applied on the next create; takes effect
// because create always (re)sets the hint keys on the capability parameter map.
__declspec(dllexport) int voxelr_ngx_set_preset(int preset) {
    g.presetHint = preset;
    return 0;
}

__declspec(dllexport) int voxelr_ngx_create(unsigned long long vkDevice,
                                            unsigned long long vkCmd,
                                            int renderWidth, int renderHeight,
                                            int targetWidth, int targetHeight,
                                            int perfQuality, int createFlags) {
    if (!g.initialized || !g.create || !g.capParams) {
        setStatus("create called before init");
        return (int)NVSDK_NGX_Result_FAIL_NotInitialized;
    }
    if (renderWidth <= 0 || renderHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) {
        return (int)NVSDK_NGX_Result_FAIL_InvalidParameter;
    }

    NVSDK_NGX_Parameter* p = g.capParams;
    ngxSetUI(p, NVSDK_NGX_Parameter_CreationNodeMask, 1u);
    ngxSetUI(p, NVSDK_NGX_Parameter_VisibilityNodeMask, 1u);
    ngxSetUI(p, NVSDK_NGX_Parameter_Width,  (unsigned int)renderWidth);
    ngxSetUI(p, NVSDK_NGX_Parameter_Height, (unsigned int)renderHeight);
    ngxSetUI(p, NVSDK_NGX_Parameter_OutWidth,  (unsigned int)targetWidth);
    ngxSetUI(p, NVSDK_NGX_Parameter_OutHeight, (unsigned int)targetHeight);
    ngxSetI (p, NVSDK_NGX_Parameter_PerfQualityValue, perfQuality);
    ngxSetI (p, NVSDK_NGX_Parameter_DLSS_Feature_Create_Flags, createFlags);
    ngxSetI (p, NVSDK_NGX_Parameter_DLSS_Enable_Output_Subrects, 0);
    // Render-preset hint for every scaling mode (harmless extras). Preset K (the
    // default for Quality) is the transformer model and the most expensive; E/F
    // (deprecated CNN) are much cheaper. presetHint == 0 leaves the engine
    // default COMPLETELY untouched (keys not set at all), so the default path is
    // identical to a build without this lever.
    if (g.presetHint != 0) {
        ngxSetUI(p, NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Quality,          (unsigned int)g.presetHint);
        ngxSetUI(p, NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Balanced,         (unsigned int)g.presetHint);
        ngxSetUI(p, NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Performance,      (unsigned int)g.presetHint);
        ngxSetUI(p, NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_UltraPerformance, (unsigned int)g.presetHint);
    }

    releaseDlssFeature();

    std::fprintf(stdout, "[shim] CreateFeature1 dev=%p cmd=%p %dx%d -> %dx%d q=%d flags=0x%X preset=%d\n",
                 (void*)(uintptr_t)vkDevice, (void*)(uintptr_t)vkCmd,
                 renderWidth, renderHeight, targetWidth, targetHeight, perfQuality, createFlags,
                 g.presetHint);
    std::fflush(stdout);

    NVSDK_NGX_Handle* handle = nullptr;
    NVSDK_NGX_Result r = g.create((VkDevice)vkDevice, (VkCommandBuffer)vkCmd,
                                  NVSDK_NGX_Feature_SuperSampling, p, &handle);
    if (r != NVSDK_NGX_Result_Success || !handle) {
        char buf[160];
        std::snprintf(buf, sizeof(buf), "CreateFeature1 failed: 0x%08X", (unsigned)r);
        setStatus(buf);
        return (int)r;
    }
    g.featureHandle   = handle;
    g.featRenderW     = renderWidth;  g.featRenderH = renderHeight;
    g.featTargetW     = targetWidth;  g.featTargetH = targetHeight;
    g.featPerfQuality = perfQuality;

    char buf[200];
    std::snprintf(buf, sizeof(buf), "DLSS feature created: %dx%d -> %dx%d q=%d flags=0x%X",
                  renderWidth, renderHeight, targetWidth, targetHeight, perfQuality, createFlags);
    setStatus(buf);
    return 0;
}

__declspec(dllexport) int voxelr_ngx_evaluate(
        unsigned long long vkCmd,
        unsigned long long colorImg, unsigned long long colorView, int colorFormat,
        unsigned long long depthImg, unsigned long long depthView, int depthFormat,
        unsigned long long mvImg,    unsigned long long mvView,    int mvFormat,
        unsigned long long outImg,   unsigned long long outView,   int outFormat,
        int renderWidth, int renderHeight, int targetWidth, int targetHeight,
        float jitterX, float jitterY, int reset,
        float mvScaleX, float mvScaleY, float sharpness, float frameTimeMs) {
    if (!g.initialized || !g.featureHandle || !g.capParams) {
        return (int)NVSDK_NGX_Result_FAIL_NotInitialized;
    }

    NVSDK_NGX_Resource_VK colorRes = NVSDK_NGX_Create_ImageView_Resource_VK(
        (VkImageView)colorView, (VkImage)colorImg,
        { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 }, (VkFormat)colorFormat,
        (unsigned int)renderWidth, (unsigned int)renderHeight, false);
    // Depth may arrive as a true depth format (D32/D24/...) or as R32_SFLOAT
    // written by a compute shader (our path). Pick the matching aspect.
    VkImageAspectFlags depthAspect =
        (depthFormat == VK_FORMAT_D32_SFLOAT || depthFormat == VK_FORMAT_D16_UNORM ||
         depthFormat == VK_FORMAT_X8_D24_UNORM_PACK32 || depthFormat == VK_FORMAT_D32_SFLOAT_S8_UINT ||
         depthFormat == VK_FORMAT_D24_UNORM_S8_UINT)
            ? VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_COLOR_BIT;
    NVSDK_NGX_Resource_VK depthRes = NVSDK_NGX_Create_ImageView_Resource_VK(
        (VkImageView)depthView, (VkImage)depthImg,
        { depthAspect, 0, 1, 0, 1 }, (VkFormat)depthFormat,
        (unsigned int)renderWidth, (unsigned int)renderHeight, false);
    NVSDK_NGX_Resource_VK mvRes = NVSDK_NGX_Create_ImageView_Resource_VK(
        (VkImageView)mvView, (VkImage)mvImg,
        { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 }, (VkFormat)mvFormat,
        (unsigned int)renderWidth, (unsigned int)renderHeight, false);
    NVSDK_NGX_Resource_VK outRes = NVSDK_NGX_Create_ImageView_Resource_VK(
        (VkImageView)outView, (VkImage)outImg,
        { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 }, (VkFormat)outFormat,
        (unsigned int)targetWidth, (unsigned int)targetHeight, true);

    NVSDK_NGX_Parameter* p = g.capParams;
    ngxSetRes(p, NVSDK_NGX_Parameter_Color,          &colorRes);
    ngxSetRes(p, NVSDK_NGX_Parameter_Output,         &outRes);
    ngxSetRes(p, NVSDK_NGX_Parameter_Depth,          &depthRes);
    ngxSetRes(p, NVSDK_NGX_Parameter_MotionVectors,  &mvRes);
    ngxSetF  (p, NVSDK_NGX_Parameter_Jitter_Offset_X, jitterX);
    ngxSetF  (p, NVSDK_NGX_Parameter_Jitter_Offset_Y, jitterY);
    ngxSetF  (p, NVSDK_NGX_Parameter_Sharpness, sharpness);
    ngxSetI  (p, NVSDK_NGX_Parameter_Reset, reset);
    ngxSetF  (p, NVSDK_NGX_Parameter_MV_Scale_X, mvScaleX == 0.0f ? 1.0f : mvScaleX);
    ngxSetF  (p, NVSDK_NGX_Parameter_MV_Scale_Y, mvScaleY == 0.0f ? 1.0f : mvScaleY);
    ngxSetUI (p, NVSDK_NGX_Parameter_DLSS_Render_Subrect_Dimensions_Width,  (unsigned int)renderWidth);
    ngxSetUI (p, NVSDK_NGX_Parameter_DLSS_Render_Subrect_Dimensions_Height, (unsigned int)renderHeight);
    ngxSetF  (p, NVSDK_NGX_Parameter_DLSS_Pre_Exposure, 1.0f);
    ngxSetF  (p, NVSDK_NGX_Parameter_DLSS_Exposure_Scale, 1.0f);
    ngxSetF  (p, NVSDK_NGX_Parameter_FrameTimeDeltaInMsec, frameTimeMs);

    NVSDK_NGX_Result r = g.evaluateC
        ? g.evaluateC((VkCommandBuffer)vkCmd, g.featureHandle, p, nullptr)
        : g.evaluate((VkCommandBuffer)vkCmd, g.featureHandle, p,
                     (PFN_NVSDK_NGX_ProgressCallback)nullptr);
    if (r != NVSDK_NGX_Result_Success) {
        char buf[160];
        std::snprintf(buf, sizeof(buf), "EvaluateFeature failed: 0x%08X", (unsigned)r);
        setStatus(buf);
    }
    return (int)r;
}

// ---------------------------------------------------------------------------
// Ray Reconstruction (DLSS-D) — same image-interop contract as SR, plus a
// G-buffer (diffuse/specular albedo, world normals, roughness) and a LINEAR
// view-space depth buffer, and the world->view / view->clip matrices. The SR
// and RR paths share the parameter map and the feature handle; only the create
// feature type and the evaluate parameter set differ.
// ---------------------------------------------------------------------------

// True when the driver/feature-DLL reported Ray Reconstruction (DLSS-D) support
// at init. Java reads this to decide whether the RR toggle is legal.
__declspec(dllexport) int voxelr_ngx_rr_available(void) {
    return g.dlssdAvailable ? 1 : 0;
}

// 1 when the live feature is Ray Reconstruction, 0 for SuperResolution.
__declspec(dllexport) int voxelr_ngx_is_rr(void) {
    return g.rrFeature ? 1 : 0;
}

// RR render-preset hint (NVSDK_NGX_RayReconstruction_Hint_Render_Preset: 0=default,
// 4=D, 5=E, 6=F). E is the transformer default the Radiance/MCVR path ships.
__declspec(dllexport) int voxelr_ngx_set_rr_preset(int preset) {
    g.rrPresetHint = preset;
    return 0;
}

__declspec(dllexport) int voxelr_ngx_create_rr(unsigned long long vkDevice,
                                               unsigned long long vkCmd,
                                               int renderWidth, int renderHeight,
                                               int targetWidth, int targetHeight,
                                               int perfQuality, int createFlags) {
    if (!g.initialized || !g.create || !g.capParams) {
        setStatus("create_rr called before init");
        return (int)NVSDK_NGX_Result_FAIL_NotInitialized;
    }
    if (renderWidth <= 0 || renderHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) {
        return (int)NVSDK_NGX_Result_FAIL_InvalidParameter;
    }

    NVSDK_NGX_Parameter* p = g.capParams;
    ngxSetUI(p, NVSDK_NGX_Parameter_CreationNodeMask, 1u);
    ngxSetUI(p, NVSDK_NGX_Parameter_VisibilityNodeMask, 1u);
    ngxSetUI(p, NVSDK_NGX_Parameter_Width,  (unsigned int)renderWidth);
    ngxSetUI(p, NVSDK_NGX_Parameter_Height, (unsigned int)renderHeight);
    ngxSetUI(p, NVSDK_NGX_Parameter_OutWidth,  (unsigned int)targetWidth);
    ngxSetUI(p, NVSDK_NGX_Parameter_OutHeight, (unsigned int)targetHeight);
    ngxSetI (p, NVSDK_NGX_Parameter_PerfQualityValue, perfQuality);
    ngxSetI (p, NVSDK_NGX_Parameter_DLSS_Feature_Create_Flags, createFlags);
    ngxSetI (p, NVSDK_NGX_Parameter_DLSS_Enable_Output_Subrects, 0);
    // RR-specific create parameters (NVSDK_NGX_DLSSD_Create_Params mirror):
    // unified denoise, roughness packed into normals.w, linear (view-space) depth.
    ngxSetI (p, NVSDK_NGX_Parameter_DLSS_Denoise_Mode,   (int)NVSDK_NGX_DLSS_Denoise_Mode_DLUnified);
    ngxSetUI(p, NVSDK_NGX_Parameter_DLSS_Roughness_Mode, (unsigned int)NVSDK_NGX_DLSS_Roughness_Mode_Packed);
    ngxSetUI(p, NVSDK_NGX_Parameter_Use_HW_Depth,        (unsigned int)NVSDK_NGX_DLSS_Depth_Type_Linear);
    // Ray Reconstruction render-preset hint. 0 leaves the engine default intact.
    if (g.rrPresetHint != 0) {
        ngxSetUI(p, NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_DLAA,             (unsigned int)g.rrPresetHint);
        ngxSetUI(p, NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_Quality,          (unsigned int)g.rrPresetHint);
        ngxSetUI(p, NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_Balanced,         (unsigned int)g.rrPresetHint);
        ngxSetUI(p, NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_Performance,      (unsigned int)g.rrPresetHint);
        ngxSetUI(p, NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_UltraPerformance, (unsigned int)g.rrPresetHint);
        ngxSetUI(p, NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_UltraQuality,     (unsigned int)g.rrPresetHint);
    }

    releaseDlssFeature();

    // Readback: confirm every RR-specific key actually landed in the parameter
    // map (a wrong vtable slot in our raw forwarders would silently no-op).
    {
        unsigned int rw = 0, rh = 0, ow = 0, oh = 0, rm = 0, hw = 0;
        int pq = 0, dm = 0, fl = 0;
        ngxGetUI(p, NVSDK_NGX_Parameter_Width,  &rw);
        ngxGetUI(p, NVSDK_NGX_Parameter_Height, &rh);
        ngxGetUI(p, NVSDK_NGX_Parameter_OutWidth,  &ow);
        ngxGetUI(p, NVSDK_NGX_Parameter_OutHeight, &oh);
        ngxGetI (p, NVSDK_NGX_Parameter_PerfQualityValue, &pq);
        ngxGetI (p, NVSDK_NGX_Parameter_DLSS_Feature_Create_Flags, &fl);
        ngxGetI (p, NVSDK_NGX_Parameter_DLSS_Denoise_Mode, &dm);
        ngxGetUI(p, NVSDK_NGX_Parameter_DLSS_Roughness_Mode, &rm);
        ngxGetUI(p, NVSDK_NGX_Parameter_Use_HW_Depth, &hw);
        char rb[200];
        std::snprintf(rb, sizeof(rb),
            "RR param readback: W=%u H=%u OutW=%u OutH=%u pq=%d flags=0x%X denoise=%d rough=%d hwDepth=%d",
            rw, rh, ow, oh, pq, fl, dm, rm, hw);
        setStatus(rb);
        std::fprintf(stdout, "[shim] %s\n", rb);
        std::fflush(stdout);
        ngxAppendLogFile(rb);
    }

    std::fprintf(stdout, "[shim] CreateFeature1 RR dev=%p cmd=%p %dx%d -> %dx%d q=%d flags=0x%X preset=%d\n",
                 (void*)(uintptr_t)vkDevice, (void*)(uintptr_t)vkCmd,
                 renderWidth, renderHeight, targetWidth, targetHeight, perfQuality, createFlags,
                 g.rrPresetHint);
    std::fflush(stdout);

    // Create-time value sweep. The two known-good references disagree on
    // exactly these keys (MCVR: packed roughness + linear depth; Remix:
    // unpacked roughness + HW depth, plus MVLowRes), so instead of guessing we
    // try each combination once. CreateFeature is CPU-only and cheap, and no
    // resources are attached yet, so this is safe and needs one relaunch.
    struct RrVariant {
        const char*  name;
        int          flagsDelta; // OR'ed into the caller's createFlags
        unsigned int rough;      // 0 = unpacked, 1 = packed (normals.w)
        unsigned int hwDepth;    // 0 = linear view-space, 1 = hardware depth
        int          denoise;    // 0 = off, 1 = DL unified
        int          subrects;   // DLSS.Enable.Output.Subrects
    };
    // The RR (DLSS-D) runtime enforces two create-time requirements that the
    // SR runtime does not: "Error: Low resolution Motion Vectors required" and
    // "Error: HDR Color required". Both are flag checks, so flags must be
    // MVLowRes | IsHDR (0x3). Placed first so the sweep finds it immediately.
    static const RrVariant kVariants[] = {
        {"mvlowres+hdr",     3, 1, 0, 1, 0},
        {"hdr",              1, 1, 0, 1, 0},
        {"mvlowres+hdr+hw",  3, 1, 1, 1, 0},
        {"base",             0, 1, 0, 1, 0},
        {"mvlowres",         2, 1, 0, 1, 0},
        {"hwdepth",          0, 1, 1, 1, 0},
        {"mvlowres+hwdepth", 2, 1, 1, 1, 0},
        {"unpacked",         0, 0, 0, 1, 0},
        {"remix",            2, 0, 1, 1, 0},
        {"denoise-off",      0, 1, 0, 0, 0},
        {"subrects",         0, 1, 0, 1, 1},
    };
    const int variantCount = (int)(sizeof(kVariants) / sizeof(kVariants[0]));

    const bool sweep = (g.rrVariant < 0 || g.rrVariant >= variantCount);
    const int  firstVariant = sweep ? 0 : g.rrVariant;
    const int  lastVariant  = sweep ? variantCount - 1 : g.rrVariant;

    NVSDK_NGX_Handle* handle = nullptr;
    NVSDK_NGX_Result r = NVSDK_NGX_Result_Fail;
    int usedVariant = -1;

    for (int i = firstVariant; i <= lastVariant; ++i) {
        const RrVariant& v = kVariants[i];
        ngxSetI (p, NVSDK_NGX_Parameter_DLSS_Feature_Create_Flags, createFlags | v.flagsDelta);
        ngxSetUI(p, NVSDK_NGX_Parameter_DLSS_Roughness_Mode, v.rough);
        ngxSetUI(p, NVSDK_NGX_Parameter_Use_HW_Depth,        v.hwDepth);
        ngxSetI (p, NVSDK_NGX_Parameter_DLSS_Denoise_Mode,   v.denoise);
        ngxSetI (p, NVSDK_NGX_Parameter_DLSS_Enable_Output_Subrects, v.subrects);

        handle = nullptr;
        r = g.create((VkDevice)vkDevice, (VkCommandBuffer)vkCmd,
                     NVSDK_NGX_Feature_RayReconstruction, p, &handle);

        char line[240];
        std::snprintf(line, sizeof(line),
                      "RR create [%s] -> 0x%08X (flags=0x%X rough=%u hw=%u denoise=%d subrects=%d)",
                      v.name, (unsigned)r, (unsigned)(createFlags | v.flagsDelta),
                      v.rough, v.hwDepth, v.denoise, v.subrects);
        std::fprintf(stdout, "[shim] %s\n", line);
        std::fflush(stdout);
        ngxAppendLogFile(line);

        if (r == NVSDK_NGX_Result_Success && handle) { usedVariant = i; break; }
        if (handle) { g.release(handle); handle = nullptr; }
    }

    if (r != NVSDK_NGX_Result_Success || !handle) {
        char buf[200];
        std::snprintf(buf, sizeof(buf),
                      "CreateFeature1 RR failed for all %d variants: 0x%08X (dlssdAvail=%d)",
                      (sweep ? variantCount : 1), (unsigned)r, g.dlssdAvailable ? 1 : 0);
        setStatus(buf);
        return (int)r;
    }
    g.rrVariant       = usedVariant;
    g.featureHandle   = handle;
    g.featRenderW     = renderWidth;  g.featRenderH = renderHeight;
    g.featTargetW     = targetWidth;  g.featTargetH = targetHeight;
    g.featPerfQuality = perfQuality;
    g.rrFeature       = true;

    char buf[240];
    std::snprintf(buf, sizeof(buf),
                  "DLSS RR feature created (%s): %dx%d -> %dx%d q=%d flags=0x%X preset=%d",
                  kVariants[usedVariant].name,
                  renderWidth, renderHeight, targetWidth, targetHeight, perfQuality,
                  (unsigned)(createFlags | kVariants[usedVariant].flagsDelta), g.rrPresetHint);
    setStatus(buf);
    std::fprintf(stdout, "[shim] %s\n", buf);
    std::fflush(stdout);
    ngxAppendLogFile(buf);
    return 0;
}

__declspec(dllexport) int voxelr_ngx_evaluate_rr(
        unsigned long long vkCmd,
        unsigned long long colorImg, unsigned long long colorView, int colorFormat,
        unsigned long long depthImg, unsigned long long depthView, int depthFormat,
        unsigned long long mvImg,    unsigned long long mvView,    int mvFormat,
        unsigned long long outImg,   unsigned long long outView,   int outFormat,
        unsigned long long diffuseImg,  unsigned long long diffuseView,  int diffuseFormat,
        unsigned long long specularImg, unsigned long long specularView, int specularFormat,
        unsigned long long normalImg,   unsigned long long normalView,   int normalFormat,
        unsigned long long roughImg,    unsigned long long roughView,    int roughFormat,
        int renderWidth, int renderHeight, int targetWidth, int targetHeight,
        float jitterX, float jitterY, int reset,
        float mvScaleX, float mvScaleY, float frameTimeMs,
        const float* worldToView, const float* viewToClip) {
    if (!g.initialized || !g.featureHandle || !g.capParams) {
        return (int)NVSDK_NGX_Result_FAIL_NotInitialized;
    }

    auto imgRes = [](unsigned long long view, unsigned long long img, int fmt,
                     int w, int h, bool rw) -> NVSDK_NGX_Resource_VK {
        // Depth may be a true depth format or an R32F compute-written target.
        VkImageAspectFlags aspect =
            (fmt == VK_FORMAT_D32_SFLOAT || fmt == VK_FORMAT_D16_UNORM ||
             fmt == VK_FORMAT_X8_D24_UNORM_PACK32 || fmt == VK_FORMAT_D32_SFLOAT_S8_UINT ||
             fmt == VK_FORMAT_D24_UNORM_S8_UINT)
                ? VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_COLOR_BIT;
        return NVSDK_NGX_Create_ImageView_Resource_VK(
            (VkImageView)view, (VkImage)img,
            { aspect, 0, 1, 0, 1 }, (VkFormat)fmt,
            (unsigned int)w, (unsigned int)h, rw);
    };

    NVSDK_NGX_Resource_VK colorRes = imgRes(colorView, colorImg, colorFormat, renderWidth, renderHeight, false);
    NVSDK_NGX_Resource_VK depthRes = imgRes(depthView, depthImg, depthFormat, renderWidth, renderHeight, false);
    NVSDK_NGX_Resource_VK mvRes    = imgRes(mvView,    mvImg,    mvFormat,    renderWidth, renderHeight, false);
    NVSDK_NGX_Resource_VK outRes   = imgRes(outView,   outImg,   outFormat,   targetWidth, targetHeight, true);
    NVSDK_NGX_Resource_VK diffRes  = imgRes(diffuseView,  diffuseImg,  diffuseFormat,  renderWidth, renderHeight, false);
    NVSDK_NGX_Resource_VK specRes  = imgRes(specularView, specularImg, specularFormat, renderWidth, renderHeight, false);
    NVSDK_NGX_Resource_VK normRes  = imgRes(normalView,   normalImg,   normalFormat,   renderWidth, renderHeight, false);
    NVSDK_NGX_Resource_VK roughRes = imgRes(roughView,    roughImg,    roughFormat,    renderWidth, renderHeight, false);

    NVSDK_NGX_Parameter* p = g.capParams;
    ngxSetRes(p, NVSDK_NGX_Parameter_Color,         &colorRes);
    ngxSetRes(p, NVSDK_NGX_Parameter_Output,        &outRes);
    ngxSetRes(p, NVSDK_NGX_Parameter_Depth,         &depthRes);
    ngxSetRes(p, NVSDK_NGX_Parameter_MotionVectors, &mvRes);
    ngxSetRes(p, NVSDK_NGX_Parameter_DiffuseAlbedo,  &diffRes);
    ngxSetRes(p, NVSDK_NGX_Parameter_SpecularAlbedo, &specRes);
    ngxSetRes(p, NVSDK_NGX_Parameter_GBuffer_Normals,   &normRes);
    ngxSetRes(p, NVSDK_NGX_Parameter_GBuffer_Roughness, &roughRes);
    ngxSetF  (p, NVSDK_NGX_Parameter_Jitter_Offset_X, jitterX);
    ngxSetF  (p, NVSDK_NGX_Parameter_Jitter_Offset_Y, jitterY);
    ngxSetI  (p, NVSDK_NGX_Parameter_Reset, reset);
    ngxSetF  (p, NVSDK_NGX_Parameter_MV_Scale_X, mvScaleX == 0.0f ? 1.0f : mvScaleX);
    ngxSetF  (p, NVSDK_NGX_Parameter_MV_Scale_Y, mvScaleY == 0.0f ? 1.0f : mvScaleY);
    ngxSetUI (p, NVSDK_NGX_Parameter_DLSS_Render_Subrect_Dimensions_Width,  (unsigned int)renderWidth);
    ngxSetUI (p, NVSDK_NGX_Parameter_DLSS_Render_Subrect_Dimensions_Height, (unsigned int)renderHeight);
    ngxSetF  (p, NVSDK_NGX_Parameter_DLSS_Pre_Exposure, 1.0f);
    ngxSetF  (p, NVSDK_NGX_Parameter_DLSS_Exposure_Scale, 1.0f);
    ngxSetF  (p, NVSDK_NGX_Parameter_FrameTimeDeltaInMsec, frameTimeMs);
    // Camera matrices for reprojection. RR requires both; each is 16 floats.
    ngxSetPtr(p, NVSDK_NGX_Parameter_DLSS_WORLD_TO_VIEW_MATRIX, (void*)worldToView);
    ngxSetPtr(p, NVSDK_NGX_Parameter_DLSS_VIEW_TO_CLIP_MATRIX,   (void*)viewToClip);

    NVSDK_NGX_Result r = g.evaluateC
        ? g.evaluateC((VkCommandBuffer)vkCmd, g.featureHandle, p, nullptr)
        : g.evaluate((VkCommandBuffer)vkCmd, g.featureHandle, p,
                     (PFN_NVSDK_NGX_ProgressCallback)nullptr);
    if (r != NVSDK_NGX_Result_Success) {
        char buf[160];
        std::snprintf(buf, sizeof(buf), "EvaluateFeature RR failed: 0x%08X", (unsigned)r);
        setStatus(buf);
    }
    return (int)r;
}

__declspec(dllexport) void voxelr_ngx_release_feature(void) {
    releaseDlssFeature();
    setStatus("DLSS feature released");
}

__declspec(dllexport) void voxelr_ngx_shutdown(void) {
    releaseDlssFeature();
    if (g.initialized && g.shutdown) {
        g.shutdown();
    }
    releaseParams();
    if (g.featureParams) { delete g.featureParams; g.featureParams = nullptr; }
    if (g.featureModule) {
        FreeLibrary(g.featureModule);
        g.featureModule = nullptr;
        g.featurePopulate = nullptr;
        g.featurePath.clear();
    }
    if (g.featureModuleDlssd) {
        FreeLibrary(g.featureModuleDlssd);
        g.featureModuleDlssd = nullptr;
        g.featurePathDlssd.clear();
    }
    g.dlssdAvailable = false;
    g.rrFeature = false;
    g.initialized = false;
    g.available = false;
    if (g.module) {
        FreeLibrary(g.module);
        g.module = nullptr;
    }
    g.init = nullptr; g.initExt = nullptr; g.getCap = nullptr; g.populate = nullptr;
    g.create = nullptr; g.evaluate = nullptr; g.evaluateC = nullptr; g.release = nullptr;
    g.shutdown = nullptr; g.shutdown1 = nullptr;
    setStatus("shut down");
}

__declspec(dllexport) const char* voxelr_ngx_status(void) {
    return g.status.c_str();
}

} // extern "C"

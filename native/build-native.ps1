# ===========================================================================
# build-native.ps1 — build voxelr_ngx.dll (the NGX/DLSS C shim) with MinGW.
#
#   * Vendors the NVIDIA NGX headers (NVIDIA/DLSS) and the Khronos Vulkan
#     headers into native/.vendor on first run.
#   * Compiles native/voxelr_ngx.cpp into native/out/voxelr_ngx.dll.
#   * Copies the result into src/main/resources/native/windows-x64/ so Loom
#     packages it into the mod jar (NgxDlssNative extracts it at runtime).
#
# Requires: MinGW g++ on PATH (tested with WinLibs UCRT 16.2). No MSVC, no
# Vulkan SDK, and no NVIDIA loader lib are needed — everything is dynamic.
# ===========================================================================
$ErrorActionPreference = 'Stop'
$ProgressPreference    = 'SilentlyContinue'

$NativeDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$Root      = Split-Path -Parent $NativeDir
$Vendor    = Join-Path $NativeDir '.vendor'
$NgxInc    = Join-Path $Vendor 'ngx\include'
$VkInc     = Join-Path $Vendor 'vulkan'
$OutDir    = Join-Path $NativeDir 'out'
$ResDir    = Join-Path $Root 'src\main\resources\native\windows-x64'

New-Item -ItemType Directory -Force -Path $NgxInc, $OutDir, $ResDir | Out-Null

# ---- 1. NGX headers --------------------------------------------------------
$ngxHeaders = @(
  'nvsdk_ngx.h','nvsdk_ngx_vk.h','nvsdk_ngx_helpers_vk.h','nvsdk_ngx_defs.h',
  'nvsdk_ngx_helpers.h','nvsdk_ngx_params.h','nvsdk_ngx_defs_vk.h',
  'nvsdk_ngx_defs_dlssd.h','nvsdk_ngx_defs_dlssg.h',
  'nvsdk_ngx_helpers_dlssd.h','nvsdk_ngx_helpers_dlssd_vk.h',
  'nvsdk_ngx_helpers_dlssg.h','nvsdk_ngx_helpers_dlssg_vk.h',
  'nvsdk_ngx_helpers_d3d.h','nvsdk_ngx_params_dlssd.h','nvsdk_ngx_params_dlssg.h',
  'nvsdk_ngx_loader.h','nvsdk_ngx_helpers_cuda.h',
  'nvsdk_ngx_helpers_dlssd_d3d.h','nvsdk_ngx_helpers_dlssg_d3d.h'
)
foreach ($h in $ngxHeaders) {
  $dst = Join-Path $NgxInc $h
  if (Test-Path $dst) { continue }
  Write-Host "[voxelr-native] fetching NGX header $h"
  try {
    Invoke-WebRequest -Uri "https://raw.githubusercontent.com/NVIDIA/DLSS/main/include/$h" -OutFile $dst -UseBasicParsing -TimeoutSec 60
  } catch {
    Write-Warning "[voxelr-native] could not fetch $h ($($_.Exception.Message))"
  }
}

# ---- 2. Vulkan headers -----------------------------------------------------
$VkCore = Join-Path $VkInc 'vulkan\vulkan.h'
if (-not (Test-Path $VkCore)) {
  Write-Host "[voxelr-native] fetching Vulkan-Headers"
  $zip = Join-Path $Vendor 'vkheaders.zip'
  Invoke-WebRequest -Uri "https://github.com/KhronosGroup/Vulkan-Headers/archive/refs/heads/main.zip" -OutFile $zip -UseBasicParsing -TimeoutSec 180
  $tmp = Join-Path $Vendor 'vkextract'
  if (Test-Path $tmp) { Remove-Item -Recurse -Force $tmp }
  Expand-Archive -Path $zip -DestinationPath $tmp -Force
  $inc = Get-ChildItem $tmp -Recurse -Directory -Filter include | Select-Object -First 1
  if (-not $inc) { throw "vulkan include dir not found in downloaded archive" }
  New-Item -ItemType Directory -Force -Path $VkInc | Out-Null
  Copy-Item -Recurse -Force (Join-Path $inc.FullName '*') $VkInc
  Remove-Item -Recurse -Force $tmp
}

# ---- 3. Compiler -----------------------------------------------------------
$gxx = (Get-Command g++ -ErrorAction SilentlyContinue)
if (-not $gxx) { throw "g++ not found on PATH. Install MinGW (e.g. WinLibs) and retry." }

$src = Join-Path $NativeDir 'voxelr_ngx.cpp'
$dll = Join-Path $OutDir 'voxelr_ngx.dll'

Write-Host "[voxelr-native] compiling $src"
$compileArgs = @(
  '-shared','-O2','-std=c++17','-fno-exceptions','-fno-rtti',
  "-I$NgxInc","-I$VkInc",
  '-o', $dll, $src,
  # Fully static runtime: the mod must not depend on MinGW DLLs (e.g.
  # libwinpthread-1.dll) being on the game's PATH at load time.
  '-static','-static-libgcc','-static-libstdc++',
  '-Wl,--no-undefined'
)
& $gxx.Source @compileArgs
if ($LASTEXITCODE -ne 0) { throw "g++ failed with exit code $LASTEXITCODE" }

Copy-Item -Force $dll (Join-Path $ResDir 'voxelr_ngx.dll')
Write-Host "[voxelr-native] built $dll"
Write-Host "[voxelr-native] copied to $(Join-Path $ResDir 'voxelr_ngx.dll')"

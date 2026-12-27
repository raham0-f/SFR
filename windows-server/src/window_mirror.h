#pragma once

#include "protocol.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <atomic>
#include <cstdint>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace apexpad {

enum class MirrorGpuPreference : uint8_t {
    AutoActiveDisplay = 0, // Single ID3D11Device on target window's monitor adapter (avoids waking sleeping dGPU)
    DiscreteNvenc     = 1  // Prefer discrete GPU (e.g. NVIDIA RTX NVENC)
};

struct MirrorWindowInfo {
    uint32_t    hwndHash = 0;
    HWND        hwnd     = nullptr;
    std::string title;
    std::string exeName;
    int         width    = 0;
    int         height   = 0;
};

struct WindowMirrorSnapshot {
    bool                active          = false;
    uint8_t             clientId        = 0;
    uint32_t            hwndHash        = 0;
    std::string         windowTitle;
    uint16_t            encodedWidth    = 0;
    uint16_t            encodedHeight   = 0;
    uint8_t             targetFps       = 24;
    uint16_t            bitrateKbps     = 1800;
    bool                hardwareH264    = false;
    bool                zeroCopyGpu     = false;
    MirrorGpuPreference gpuPreference   = MirrorGpuPreference::AutoActiveDisplay;
    uint64_t            framesSent      = 0;
    std::string         capturePath     = "Idle";
    std::string         adapterName     = "-";
    std::string         encoderKind     = "-";
    std::string         encoderName;
    std::string         pipelineReadout = "Capture: Idle | Adapter: - | Encoder: - | Zero-Copy: NO";
    std::string         encoderStatus   = "Idle";
};

struct LiveGpuProbeResult {
    bool        success      = false;
    bool        zeroCopyGpu  = false;
    bool        hardwareH264 = false;
    bool        gotIdrFrame  = false;
    std::size_t annexBBytes  = 0;
    std::string capturePath;
    std::string adapterName;
    std::string encoderKind;
    std::string encoderName;
    std::string readout;
    std::string detail;
};

// ============================================================================
// Smart Window Mirror — True Zero-Copy GPU Pipeline (Single-Window H.264 + Touch)
//  - Single ID3D11Device on the target window's active display adapter (keeps sleeping
//    dGPU idle during light desktop use) or optional Discrete (NVENC) preference.
//  - GPU Capture: Windows.Graphics.Capture (WGC) primary -> DXGI Desktop Duplication
//    cropped on GPU to DWMWA_EXTENDED_FRAME_BOUNDS -> PrintWindow last-resort fallback.
//  - GPU Color Conversion & Scaling: ID3D11VideoProcessor (BGRA -> NV12 in VRAM).
//  - Zero-Copy Hardware H.264: Media Foundation IMFDXGIDeviceManager + MF_TRANSFORM_ASYNC_UNLOCK
//    + MFT_ENUM_FLAG_HARDWARE (QuickSync / NVENC), CODECAPI_AVLowLatencyMode = TRUE, 0 B-frames.
//  - Runs capture/encode thread ONLY while a client is actively subscribed (0% idle CPU).
// ============================================================================
class WindowMirrorSession {
public:
    using FrameChunkSender = std::function<void(uint8_t clientId, const uint8_t* raw, std::size_t len)>;
    using ControlSender    = std::function<void(uint8_t clientId, const WindowMirrorControlPacket& pkt)>;
    using UipiBlockedCb    = std::function<void()>;

    WindowMirrorSession();
    ~WindowMirrorSession();

    WindowMirrorSession(const WindowMirrorSession&) = delete;
    WindowMirrorSession& operator=(const WindowMirrorSession&) = delete;

    void setCallbacks(FrameChunkSender frameSender, ControlSender ctrlSender, UipiBlockedCb uipiCb);
    void setDryRun(bool dryRun) noexcept { dryRun_.store(dryRun, std::memory_order_release); }
    void setGpuPreference(MirrorGpuPreference pref) noexcept;
    MirrorGpuPreference gpuPreference() const noexcept;

    // Pure testable helpers
    static uint32_t hashHwnd(HWND hwnd) noexcept;
    static void computeEvenScaledSize(int srcW, int srcH, int maxWidth, uint16_t& outW, uint16_t& outH) noexcept;
    static void mapNormalizedTouchToRect(uint16_t normX, uint16_t normY,
                                         int left, int top, int right, int bottom,
                                         int& outScreenX, int& outScreenY) noexcept;
    static std::vector<std::vector<uint8_t>> chunkVideoFrame(uint32_t frameId,
                                                             uint16_t width,
                                                             uint16_t height,
                                                             uint8_t flags,
                                                             uint32_t timestampMs,
                                                             const uint8_t* payload,
                                                             std::size_t payloadLen);
    static uint8_t detectAnnexBFlags(const uint8_t* data, std::size_t len) noexcept;
    static std::string shortenAdapterName(const std::string& fullName);
    static std::string formatPipelineReadout(const std::string& capturePath,
                                             const std::string& adapterShort,
                                             const std::string& encoderKind,
                                             bool zeroCopy);

    // Live Windows window enumeration & GPU pipeline smoke verification
    static std::vector<MirrorWindowInfo> enumerateCapturableWindows();
    static bool findWindowByHash(uint32_t hwndHash, MirrorWindowInfo& outInfo);
    static LiveGpuProbeResult runLiveGpuPipelineProbe(
        MirrorGpuPreference pref = MirrorGpuPreference::AutoActiveDisplay);

    // Control entrypoints (callable from NetworkServer or Windows Desktop GUI)
    void handleControlPacket(uint8_t clientId, const WindowMirrorControlPacket& pkt);
    bool startMirrorForWindow(uint8_t clientId, uint32_t hwndHash,
                              uint8_t targetFps = 24, uint16_t maxWidth = 720, uint16_t bitrateKbps = 1800);
    void stopMirror(bool notifyClient = true);
    void requestKeyframe() noexcept { forceIdr_.store(true, std::memory_order_release); }
    void onClientDisconnected(uint8_t clientId);

    WindowMirrorSnapshot getSnapshot() const;

private:
    void captureThreadMain();
    void injectTouchEvent(uint16_t normX, uint16_t normY, uint8_t touchAction, int16_t scrollDelta);
    void sendWindowListToClient(uint8_t clientId);
    void sendMirrorStatusToClient(uint8_t clientId, bool active, uint32_t hwndHash,
                                  const std::string& title, uint8_t fps, uint16_t maxW, uint16_t kbps);

    mutable std::mutex  mtx_;
    FrameChunkSender    frameSender_;
    ControlSender       ctrlSender_;
    UipiBlockedCb       uipiCb_;

    std::atomic<bool>   dryRun_{false};
    std::atomic<bool>   running_{false};
    std::atomic<bool>   forceIdr_{false};
    std::atomic<uint8_t> gpuPref_{static_cast<uint8_t>(MirrorGpuPreference::AutoActiveDisplay)};
    std::thread         captureThread_;

    uint8_t             activeClientId_ = 0;
    HWND                targetHwnd_     = nullptr;
    uint32_t            targetHwndHash_ = 0;
    std::string         targetTitle_;
    uint8_t             targetFps_      = 24;
    uint16_t            maxWidth_       = 720;
    uint16_t            bitrateKbps_    = 1800;
    uint16_t            encodedW_       = 0;
    uint16_t            encodedH_       = 0;
    bool                hardwareH264_   = false;
    bool                zeroCopyGpu_    = false;
    std::string         capturePath_    = "Idle";
    std::string         adapterName_    = "-";
    std::string         encoderKind_    = "-";
    std::string         encoderName_;
    std::string         pipelineReadout_ = "Capture: Idle | Adapter: - | Encoder: - | Zero-Copy: NO";
    std::string         encoderStatus_  = "Idle";
    uint16_t            ctrlSeq_        = 0;
    std::atomic<uint64_t> framesSent_{0};
};

} // namespace apexpad

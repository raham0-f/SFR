#pragma once

#include <atomic>
#include <cstdint>
#include <mutex>
#include <thread>

namespace apexpad {

// ============================================================================
// Sleek Native Win32 Click-Through On-Screen HUD (SFR v2.8.1 Fix 4)
//  - WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_TOPMOST | WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW
//  - Strictly zero focus stealing (safe over fullscreen/borderless games!).
//  - Positioned cleanly at bottom-center (matching Windows 11 native flyout).
//  - Styled strictly in SFR's 4-color Dual-Accent theme (White/Black + Turquoise/Bright Red).
//  - Used for verified Microphone Mute/Live feedback AND UIPI Volume fallback.
//  - Sleeps at 0% CPU on GetMessageW when idle.
// ============================================================================
class SfrOsdOverlay {
public:
    enum class Kind : uint8_t {
        MicMute        = 0,
        VolumeFallback = 1
    };

    SfrOsdOverlay() = default;
    ~SfrOsdOverlay();

    SfrOsdOverlay(const SfrOsdOverlay&) = delete;
    SfrOsdOverlay& operator=(const SfrOsdOverlay&) = delete;

    void start(bool lightTheme = false);
    void stop();
    void setLightTheme(bool lightTheme) noexcept;

    // Thread-safe non-blocking trigger (callable from NetworkServer or UI thread)
    void showMicStatus(bool muted) noexcept;
    void showVolumeStatus(bool muted, uint8_t volumePct) noexcept;

private:
    void uiThreadMain();
    void renderAndUpdateWindow(uint8_t alphaByte);

    std::atomic<bool>    running_{false};
    std::atomic<bool>    lightTheme_{false};
    std::thread          thread_;

    mutable std::mutex   stateMtx_;
    void*                hwnd_         = nullptr; // HWND stored opaque to keep header lean
    Kind                 activeKind_   = Kind::MicMute;
    bool                 activeMuted_  = false;
    uint8_t              activeVolPct_ = 0;
    uint64_t             showStartMs_  = 0;
};

} // namespace apexpad

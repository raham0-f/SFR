#pragma once

#include "protocol.h"

#include <cstdint>
#include <functional>

namespace apexpad {

struct MouseConfig {
    float sensitivity   = 1.0f;  // Linear cursor gain (0.2 .. 5.0)
    float accelStrength = 0.0f;  // Optional velocity acceleration curve (0.0 = pure linear)
    float scrollGain    = 15.0f; // Scroll wheel units per protocol scroll tick (120 = 1 detent)
};

// Direct Win32 SendInput relative mouse backend with NaN/Inf-guarded sub-pixel
// fractional remainder accumulation, UIPI failure detection, and fail-safe button release.
class MouseHandler {
public:
    explicit MouseHandler(const MouseConfig& cfg = {}) noexcept;

    void setConfig(const MouseConfig& cfg) noexcept;
    const MouseConfig& config() const noexcept { return config_; }

    void setDryRun(bool dryRun) noexcept { dryRun_ = dryRun; }
    bool isDryRun() const noexcept { return dryRun_; }

    void setUipiBlockedCallback(std::function<void()> cb) { uipiBlockedCb_ = std::move(cb); }

    // Processes an incoming MouseTrackpadPacket (strictly relative deltas).
    void handlePacket(const MouseTrackpadPacket& pkt) noexcept;

    // Releases any currently held mouse buttons and clears fractional remainders.
    void releaseAllButtons() noexcept;

    // Diagnostics & unit test inspection
    float remX() const noexcept { return remX_; }
    float remY() const noexcept { return remY_; }
    uint64_t injectedEventsCount() const noexcept { return injectedCount_; }
    uint64_t uipiBlockedCount() const noexcept { return uipiBlockedCount_; }
    void injectTestRemainder(float rx, float ry) noexcept { remX_ = rx; remY_ = ry; }

private:
    void sanitizeRemainders() noexcept;

    MouseConfig           config_;
    bool                  dryRun_           = false;
    uint8_t               activeButtons_    = 0;
    float                 remX_             = 0.0f;
    float                 remY_             = 0.0f;
    uint64_t              injectedCount_    = 0;
    uint64_t              uipiBlockedCount_ = 0;
    std::function<void()> uipiBlockedCb_;
};

} // namespace apexpad

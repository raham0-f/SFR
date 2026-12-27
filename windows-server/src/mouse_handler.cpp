#include "mouse_handler.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <algorithm>
#include <cmath>

namespace apexpad {

MouseHandler::MouseHandler(const MouseConfig& cfg) noexcept {
    setConfig(cfg);
}

void MouseHandler::setConfig(const MouseConfig& cfg) noexcept {
    config_.sensitivity   = std::isfinite(cfg.sensitivity)   ? std::clamp(cfg.sensitivity, 0.05f, 20.0f)   : 1.0f;
    config_.accelStrength = std::isfinite(cfg.accelStrength) ? std::clamp(cfg.accelStrength, 0.0f, 10.0f)   : 0.0f;
    config_.scrollGain    = std::isfinite(cfg.scrollGain)    ? std::clamp(cfg.scrollGain, 1.0f, 240.0f)     : 15.0f;
    sanitizeRemainders();
}

void MouseHandler::sanitizeRemainders() noexcept {
    if (!std::isfinite(remX_) || std::fabs(remX_) > 16.0f) remX_ = 0.0f;
    if (!std::isfinite(remY_) || std::fabs(remY_) > 16.0f) remY_ = 0.0f;
}

void MouseHandler::handlePacket(const MouseTrackpadPacket& pkt) noexcept {
    INPUT inputs[6] = {};
    UINT count = 0;

    // 1. Relative cursor motion with optional smooth acceleration & NaN-safe fractional remainder
    if (pkt.dx != 0 || pkt.dy != 0) {
        sanitizeRemainders();
        const float fdx = static_cast<float>(pkt.dx);
        const float fdy = static_cast<float>(pkt.dy);

        float gain = config_.sensitivity;
        if (config_.accelStrength > 0.0f) {
            const float speed = std::sqrt(fdx * fdx + fdy * fdy);
            // Gentle logarithmic acceleration so micro-aim stays crisp while swipes cross monitors
            gain *= (1.0f + config_.accelStrength * std::log1p(speed * 0.25f));
        }

        const float scaledX = fdx * gain + remX_;
        const float scaledY = fdy * gain + remY_;
        if (!std::isfinite(scaledX) || !std::isfinite(scaledY)) {
            remX_ = 0.0f;
            remY_ = 0.0f;
        } else {
            const int32_t moveX = static_cast<int32_t>(std::trunc(std::clamp(scaledX, -32767.0f, 32767.0f)));
            const int32_t moveY = static_cast<int32_t>(std::trunc(std::clamp(scaledY, -32767.0f, 32767.0f)));

            remX_ = scaledX - static_cast<float>(moveX);
            remY_ = scaledY - static_cast<float>(moveY);
            sanitizeRemainders();

            if (moveX != 0 || moveY != 0) {
                INPUT& in = inputs[count++];
                in.type       = INPUT_MOUSE;
                in.mi.dx      = static_cast<LONG>(moveX);
                in.mi.dy      = static_cast<LONG>(moveY);
                in.mi.dwFlags = MOUSEEVENTF_MOVE;
            }
        }
    }

    // 2. Vertical two-finger scroll
    if (pkt.scroll_y != 0) {
        INPUT& in = inputs[count++];
        in.type         = INPUT_MOUSE;
        in.mi.mouseData = static_cast<DWORD>(static_cast<int32_t>(std::lround(pkt.scroll_y * config_.scrollGain)));
        in.mi.dwFlags   = MOUSEEVENTF_WHEEL;
    }

    // 3. Horizontal two-finger scroll
    if (pkt.scroll_x != 0) {
        INPUT& in = inputs[count++];
        in.type         = INPUT_MOUSE;
        in.mi.mouseData = static_cast<DWORD>(static_cast<int32_t>(std::lround(pkt.scroll_x * config_.scrollGain)));
        in.mi.dwFlags   = MOUSEEVENTF_HWHEEL;
    }

    // 4. Button edge transitions (Left / Right / Middle)
    const uint8_t newButtons = pkt.mouse_buttons & (kMouseBtnLeft | kMouseBtnRight | kMouseBtnMiddle);
    const uint8_t changed    = static_cast<uint8_t>(newButtons ^ activeButtons_);
    if (changed != 0) {
        DWORD btnFlags = 0;
        if (changed & kMouseBtnLeft) {
            btnFlags |= (newButtons & kMouseBtnLeft) ? MOUSEEVENTF_LEFTDOWN : MOUSEEVENTF_LEFTUP;
        }
        if (changed & kMouseBtnRight) {
            btnFlags |= (newButtons & kMouseBtnRight) ? MOUSEEVENTF_RIGHTDOWN : MOUSEEVENTF_RIGHTUP;
        }
        if (changed & kMouseBtnMiddle) {
            btnFlags |= (newButtons & kMouseBtnMiddle) ? MOUSEEVENTF_MIDDLEDOWN : MOUSEEVENTF_MIDDLEUP;
        }
        if (btnFlags != 0) {
            INPUT& in = inputs[count++];
            in.type       = INPUT_MOUSE;
            in.mi.dwFlags = btnFlags;
        }
        activeButtons_ = newButtons;
    }

    if (count > 0) {
        injectedCount_ += count;
        if (!dryRun_) {
            const UINT sent = SendInput(count, inputs, sizeof(INPUT));
            if (sent == 0) {
                ++uipiBlockedCount_;
                if (uipiBlockedCb_) uipiBlockedCb_();
            }
        }
    }
}

void MouseHandler::releaseAllButtons() noexcept {
    remX_ = 0.0f;
    remY_ = 0.0f;
    if (activeButtons_ == 0) return;

    DWORD flags = 0;
    if (activeButtons_ & kMouseBtnLeft)   flags |= MOUSEEVENTF_LEFTUP;
    if (activeButtons_ & kMouseBtnRight)  flags |= MOUSEEVENTF_RIGHTUP;
    if (activeButtons_ & kMouseBtnMiddle) flags |= MOUSEEVENTF_MIDDLEUP;
    activeButtons_ = 0;

    if (flags != 0) {
        INPUT in = {};
        in.type       = INPUT_MOUSE;
        in.mi.dwFlags = flags;
        injectedCount_ += 1;
        if (!dryRun_) {
            const UINT sent = SendInput(1, &in, sizeof(INPUT));
            if (sent == 0) {
                ++uipiBlockedCount_;
                if (uipiBlockedCb_) uipiBlockedCb_();
            }
        }
    }
}

} // namespace apexpad

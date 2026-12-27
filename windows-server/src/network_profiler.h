#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <mutex>
#include <string>

namespace apexpad {

// ============================================================================
// Zero-GC Network & RFC 3550 Jitter Profiler (v2.5 Part 3)
//  - Fixed 120-sample ring buffer (zero heap allocations during telemetry!)
//  - Computes Live / Min / Avg / P95 RTT (ms), RFC 3550 Smoothed Jitter:
//      J_i = J_{i-1} + (|D_i| - J_{i-1}) / 16
//  - Tracks actual TX/RX Hz, packet loss %, out-of-order count & actionable hints.
// ============================================================================
struct NetworkProfilerSnapshot {
    float    liveRttMs       = 0.0f;
    float    minRttMs        = 0.0f;
    float    avgRttMs        = 0.0f;
    float    p95RttMs        = 0.0f;
    float    jitterMs        = 0.0f;
    uint32_t rxHz            = 0;
    uint32_t txHz            = 0;
    float    packetLossPct   = 0.0f;
    uint64_t outOfOrderCount = 0;
    uint32_t sampleCount     = 0;
    std::array<float, 120> rttHistory    = {};
    std::array<float, 120> jitterHistory = {};
    std::string hint;
};

class NetworkProfiler {
public:
    static constexpr std::size_t kRingCap = 120;

    void reset() {
        std::lock_guard<std::mutex> lock(mtx_);
        count_          = 0;
        head_           = 0;
        hasLastRtt_     = false;
        lastRttMs_      = 0.0f;
        smoothedJitter_ = 0.0f;
        lossPct_        = 0.0f;
        outOfOrder_     = 0;
        rxWindowCount_  = 0;
        txWindowCount_  = 0;
        rxHz_           = 0;
        txHz_           = 0;
        rateWindowMs_   = 0;
        rttRing_.fill(0.0f);
        jitterRing_.fill(0.0f);
    }

    void recordRttSample(float rttMs, float lossPct) {
        if (!std::isfinite(rttMs) || rttMs < 0.0f) return;
        std::lock_guard<std::mutex> lock(mtx_);
        if (hasLastRtt_) {
            const float d = std::fabs(rttMs - lastRttMs_);
            smoothedJitter_ += (d - smoothedJitter_) / 16.0f;
        } else {
            hasLastRtt_     = true;
            smoothedJitter_ = 0.0f;
        }
        lastRttMs_ = rttMs;
        lossPct_   = std::clamp(lossPct, 0.0f, 100.0f);

        rttRing_[head_]    = rttMs;
        jitterRing_[head_] = smoothedJitter_;
        head_ = (head_ + 1) % kRingCap;
        if (count_ < kRingCap) ++count_;
    }

    void recordRxPacket(uint64_t nowMs) noexcept {
        std::lock_guard<std::mutex> lock(mtx_);
        ++rxWindowCount_;
        updateRateWindowLocked(nowMs);
    }

    void recordTxPacket(uint64_t nowMs) noexcept {
        std::lock_guard<std::mutex> lock(mtx_);
        ++txWindowCount_;
        updateRateWindowLocked(nowMs);
    }

    void recordOutOfOrder() noexcept {
        std::lock_guard<std::mutex> lock(mtx_);
        ++outOfOrder_;
    }

    NetworkProfilerSnapshot snapshot(bool isUsb, bool tunVpnActive) const {
        std::lock_guard<std::mutex> lock(mtx_);
        NetworkProfilerSnapshot out;
        out.liveRttMs       = lastRttMs_;
        out.jitterMs        = smoothedJitter_;
        out.rxHz            = rxHz_;
        out.txHz            = txHz_;
        out.packetLossPct   = lossPct_;
        out.outOfOrderCount = outOfOrder_;
        out.sampleCount     = static_cast<uint32_t>(count_);

        if (count_ > 0) {
            std::array<float, kRingCap> sorted = {};
            float sum = 0.0f;
            float mn  = 1e9f;
            const std::size_t oldest = (count_ == kRingCap) ? head_ : 0;
            for (std::size_t i = 0; i < count_; ++i) {
                const std::size_t idx = (oldest + i) % kRingCap;
                const float v = rttRing_[idx];
                out.rttHistory[i]    = v;
                out.jitterHistory[i] = jitterRing_[idx];
                sorted[i] = v;
                sum += v;
                if (v < mn) mn = v;
            }
            std::sort(sorted.begin(), sorted.begin() + static_cast<std::ptrdiff_t>(count_));
            const std::size_t p95Idx = std::min(count_ - 1, (count_ * 95) / 100);
            out.minRttMs = mn;
            out.avgRttMs = sum / static_cast<float>(count_);
            out.p95RttMs = sorted[p95Idx];
        }

        if (count_ == 0) {
            out.hint = "Waiting for active phone link to collect latency samples.";
        } else if (lossPct_ > 2.0f) {
            out.hint = "Elevated packet loss (>2%) — switch to 5GHz Wi-Fi or wired USB.";
        } else if (smoothedJitter_ > 4.0f && !isUsb) {
            out.hint = "High Wi-Fi jitter detected — try 5GHz Hotspot or USB for <2ms lock.";
        } else if (tunVpnActive && !isUsb) {
            out.hint = "VPN TUN active — physical-IF bypass running; use USB ADB if latency spikes.";
        } else if (isUsb && out.p95RttMs <= 3.0f) {
            out.hint = "Optimal wired USB link — tournament-grade latency & jitter.";
        } else {
            out.hint = "Link stable — low latency and clean packet delivery.";
        }
        return out;
    }

private:
    void updateRateWindowLocked(uint64_t nowMs) noexcept {
        if (rateWindowMs_ == 0) {
            rateWindowMs_ = nowMs;
            return;
        }
        const uint64_t dt = nowMs - rateWindowMs_;
        if (dt >= 1000ULL) {
            rxHz_ = static_cast<uint32_t>((rxWindowCount_ * 1000ULL) / dt);
            txHz_ = static_cast<uint32_t>((txWindowCount_ * 1000ULL) / dt);
            rxWindowCount_ = 0;
            txWindowCount_ = 0;
            rateWindowMs_  = nowMs;
        }
    }

    mutable std::mutex     mtx_;
    std::array<float, kRingCap> rttRing_    = {};
    std::array<float, kRingCap> jitterRing_ = {};
    std::size_t            head_           = 0;
    std::size_t            count_          = 0;
    bool                   hasLastRtt_     = false;
    float                  lastRttMs_      = 0.0f;
    float                  smoothedJitter_ = 0.0f;
    float                  lossPct_        = 0.0f;
    uint64_t               outOfOrder_     = 0;
    uint64_t               rxWindowCount_  = 0;
    uint64_t               txWindowCount_  = 0;
    uint32_t               rxHz_           = 0;
    uint32_t               txHz_           = 0;
    uint64_t               rateWindowMs_   = 0;
};

} // namespace apexpad

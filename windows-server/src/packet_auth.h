#pragma once

#include "protocol.h"

#include <array>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

namespace apexpad {

// ============================================================================
// Zero-Dependency SipHash-2-4 (64-bit MAC) + 64-Packet Anti-Replay Window +
// Trusted Device Store (trusted_devices.json) & One-Time Pairing Manager (v2.5)
// ============================================================================

// Standard SipHash-2-4 over arbitrary bytes using a 128-bit (16-byte) little-endian key.
uint64_t sipHash24(const uint8_t key[16], const uint8_t* data, std::size_t len) noexcept;

// Cryptographically secure random bytes via BCryptGenRandom (dynamic bcrypt.dll, zero extra link dep).
bool generateSecureRandomBytes(uint8_t* out, std::size_t len) noexcept;

std::string bytesToHexLower(const uint8_t* data, std::size_t len);
bool hexToBytes(const std::string& hex, uint8_t* out, std::size_t expectedBytes);

// Classic 64-packet sliding anti-replay bitmap (O(1), zero allocations).
class ReplayWindow64 {
public:
    void reset() noexcept {
        initialized_ = false;
        highest_     = 0;
        bitmap_      = 0;
    }

    // Returns true if counter is fresh (accept & record); false if replayed/too old/zero.
    bool checkAndAccept(uint32_t counter) noexcept {
        if (counter == 0) return false;
        if (!initialized_) {
            initialized_ = true;
            highest_     = counter;
            bitmap_      = 1ULL;
            return true;
        }
        if (counter > highest_) {
            const uint32_t shift = counter - highest_;
            if (shift >= 64u) {
                bitmap_ = 1ULL;
            } else {
                bitmap_ = (bitmap_ << shift) | 1ULL;
            }
            highest_ = counter;
            return true;
        }
        const uint32_t diff = highest_ - counter;
        if (diff >= 64u) return false;
        const uint64_t bit = 1ULL << diff;
        if ((bitmap_ & bit) != 0ULL) return false; // Duplicate / replay!
        bitmap_ |= bit;
        return true;
    }

private:
    bool     initialized_ = false;
    uint32_t highest_     = 0;
    uint64_t bitmap_      = 0;
};

struct TrustedDeviceEntry {
    std::array<uint8_t, 16> deviceId  = {};
    std::string             deviceIdHex;
    std::string             deviceName;
    std::array<uint8_t, 16> sharedKey = {};
    uint64_t                lastSeenEpochSec = 0;
};

struct PendingPairingInfo {
    bool                    active    = false;
    uint8_t                 clientId  = 0;
    uint16_t                seqNum    = 0;
    std::array<uint8_t, 16> deviceId  = {};
    std::string             deviceIdHex;
    std::string             deviceName;
    std::string             pinCode;       // 6-digit e.g. "482910"
    std::string             sourceIp;
    uint64_t                requestedAtMs = 0;
};

// Manages authenticated sessions, LAN pairing prompts, QR fast-trust tokens, and trusted_devices.json.
class PacketAuthManager {
public:
    PacketAuthManager();

    // Loads trusted_devices.json from storagePath (defaults next to executable if empty).
    void initialize(const std::string& storagePath = {});

    void setRequireAuthOnLan(bool require) noexcept { requireAuthOnLan_.store(require, std::memory_order_release); }
    bool requireAuthOnLan() const noexcept { return requireAuthOnLan_.load(std::memory_order_acquire); }

    void setStrictUsbAuth(bool strict) noexcept { strictUsbAuth_.store(strict, std::memory_order_release); }
    bool strictUsbAuth() const noexcept { return strictUsbAuth_.load(std::memory_order_acquire); }

    // 32-hex-char (128-bit) one-time rotating QR fast-trust secret embedded into Desktop QR code.
    std::string qrSecretHex() const;
    void rotateQrSecret();

    // Handles an incoming PairingHandshakePacket (0x0F). Returns true if `outReply` should be sent.
    bool handlePairingRequest(const PairingHandshakePacket& req,
                              const std::string& sourceIp,
                              uint64_t nowMs,
                              PairingHandshakePacket& outReply,
                              bool& outNewPendingPrompt);

    // GUI Allow / Deny resolution for the active pending LAN pairing request.
    bool resolvePendingPairing(bool allow,
                               uint8_t& outClientId,
                               PairingHandshakePacket& outReply);

    PendingPairingInfo pendingPairing() const;
    std::vector<TrustedDeviceEntry> listTrustedDevices() const;
    bool revokeTrustedDevice(const std::string& deviceIdHex);

    // Checks whether `clientId` currently holds an active authenticated session key.
    bool isClientAuthenticated(uint8_t clientId) const;

    // Verifies an incoming 0xAA AuthEnvelope packet against `clientId`'s active 128-bit session key
    // and sliding anti-replay window. On success, sets `outInner` & `outInnerLen`.
    bool unwrapAndVerify(const uint8_t* raw,
                         std::size_t rawLen,
                         const uint8_t*& outInner,
                         std::size_t& outInnerLen,
                         uint8_t& outClientId);

    // Wraps an outbound server -> client payload in 0xAA AuthEnvelope if `clientId` is authenticated.
    bool wrapOutboundForClient(uint8_t clientId,
                               const uint8_t* inner,
                               std::size_t innerLen,
                               std::vector<uint8_t>& outFrame);

    // Pure helper for wrapping/unwrapping with an explicit 128-bit key (used in --self-test & client parity).
    static bool wrapWithKey(const uint8_t key[16],
                            uint8_t clientId,
                            uint32_t counter,
                            const uint8_t* inner,
                            std::size_t innerLen,
                            uint8_t* outBuf,
                            std::size_t outCap,
                            std::size_t& outLen) noexcept;

    static bool verifyWithKey(const uint8_t key[16],
                              const uint8_t* raw,
                              std::size_t rawLen,
                              uint32_t& outCounter,
                              const uint8_t*& outInner,
                              std::size_t& outInnerLen) noexcept;

    // Computes 8-byte re-auth proof = SipHash-2-4(sharedKey, deviceId[16] || le16(seqNum)).
    static uint64_t computeReauthProof(const uint8_t key[16],
                                       const uint8_t deviceId[16],
                                       uint16_t seqNum) noexcept;

    // Records an unauthorized LAN attempt for Top-Right Alert Pill telemetry.
    void noteBlockedUntrustedAttempt(uint64_t nowMs) noexcept;
    uint64_t blockedUntrustedCount() const noexcept { return blockedCount_.load(std::memory_order_relaxed); }
    uint64_t lastBlockedAtMs() const noexcept { return lastBlockedMs_.load(std::memory_order_relaxed); }

    // Serialization helpers (exposed for --self-test).
    static std::string serializeTrustedDevicesJson(const std::vector<TrustedDeviceEntry>& devices);
    static bool parseTrustedDevicesJson(const std::string& json, std::vector<TrustedDeviceEntry>& out);

private:
    struct ActiveSession {
        bool                    active = false;
        uint8_t                 clientId = 0;
        std::array<uint8_t, 16> deviceId = {};
        std::array<uint8_t, 16> key      = {};
        ReplayWindow64          rxReplay = {};
        uint32_t                txCounter = 0;
    };

    void saveTrustedDevicesLocked() const;
    void bindSessionLocked(uint8_t clientId,
                           const std::array<uint8_t, 16>& deviceId,
                           const std::array<uint8_t, 16>& key);
    static uint64_t currentEpochSec() noexcept;
    static std::string defaultStoragePath();

    mutable std::mutex              mtx_;
    std::string                     storagePath_;
    std::array<uint8_t, 16>         qrSecret_ = {};
    std::vector<TrustedDeviceEntry> trusted_;
    PendingPairingInfo              pending_;
    std::array<ActiveSession, 8>    sessions_ = {};

    std::atomic<bool>     requireAuthOnLan_{true};
    std::atomic<bool>     strictUsbAuth_{false};
    std::atomic<uint64_t> blockedCount_{0};
    std::atomic<uint64_t> lastBlockedMs_{0};
};

} // namespace apexpad

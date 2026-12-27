#pragma once

#include "protocol.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <array>
#include <cstdint>
#include <functional>

namespace apexpad {

// ============================================================================
// Ultra-Low-Latency Dual-Path Win32 SendInput Keyboard Handler
//  - Hardware ScanCode path (KEY_DOWN / KEY_UP / KEY_TAP + temporary modifiers)
//  - Layout-independent UTF-16 Unicode path (KEYEVENTF_UNICODE for Persian/English/symbols)
//  - Zero heap allocations in hot path: fixed per-client 64-entry duplicate ring
//    and 512-bit held scan-code bitset + 16-slot VK fallback table.
//  - Fail-safe stuck-key prevention on RELEASE_ALL, disconnect, shutdown, or >1500ms silence.
// ============================================================================
class KeyboardHandler {
public:
    static constexpr uint64_t    kStuckKeyTimeoutMs = 1500;
    static constexpr uint64_t    kSeqResyncIdleMs   = 5000;
    static constexpr std::size_t kDedupRingSize     = 64;
    static constexpr std::size_t kMaxClients        = kMaxPlayerSlots;
    static constexpr std::size_t kMaxHeldVks        = 16;

    KeyboardHandler() = default;
    ~KeyboardHandler() { releaseAll(); }

    KeyboardHandler(const KeyboardHandler&) = delete;
    KeyboardHandler& operator=(const KeyboardHandler&) = delete;

    // Enable dry-run mode for automated --self-test (tracks all state without OS SendInput).
    void setDryRun(bool dryRun) noexcept { dryRun_ = dryRun; }
    bool isDryRun() const noexcept { return dryRun_; }
    void setUipiBlockedCallback(std::function<void()> cb) { uipiBlockedCb_ = std::move(cb); }

    // Deduplicate incoming 0x05 sequence number without injecting (used for REQUEST_ADMIN_ELEVATION too).
    // Returns true if this seq_num is a duplicate retransmission that must NOT be executed twice.
    bool recordAndCheckDuplicate(uint8_t clientId, uint16_t seqNum, uint64_t nowMs) noexcept;

    // Process a KeyboardEventPacket (0x05). Sets outWasDuplicate = true if dropped as UDP retransmit.
    void handlePacket(const KeyboardEventPacket& pkt, uint64_t nowMs, bool& outWasDuplicate) noexcept;

    // Keep client keyboard session alive during Heartbeats so held keys do not prematurely time out.
    void touchClientActivity(uint8_t clientId, uint64_t nowMs) noexcept;

    // Periodic fail-safe check: release all held keys for any client silent for >1500ms.
    void tickTimeout(uint64_t nowMs) noexcept;

    // Immediately emit KEYEVENTF_KEYUP for all keys/modifiers held by one client or all clients.
    void releaseClient(uint8_t clientId) noexcept;
    void releaseAll() noexcept;

    // Inspection helpers for diagnostics & automated --self-test.
    uint32_t heldKeyCount(uint8_t clientId) const noexcept;
    uint32_t totalHeldKeyCount() const noexcept;
    uint64_t injectedInputCount() const noexcept { return injectedCount_; }
    uint64_t duplicatesDroppedCount() const noexcept { return duplicatesDropped_; }
    uint64_t uipiBlockedCount() const noexcept { return uipiBlockedCount_; }

private:
    struct ClientKeyState {
        bool     active          = false;
        uint8_t  clientId        = 0;
        uint64_t lastActivityMs  = 0;
        uint64_t lastKeyPacketMs = 0;

        // 64-entry fixed duplicate suppression ring (zero heap allocations)
        bool     hasSeenSeq       = false;
        uint16_t maxSeq           = 0;
        uint8_t  seenHead         = 0;
        uint8_t  seenCount        = 0;
        uint8_t  consecutiveDrops = 0;
        std::array<uint16_t, kDedupRingSize> seenSeqs = {};

        // 512-bit held scan code bitset: [0..255] normal, [256..511] extended
        std::array<uint64_t, 8> heldScanBits = {};
        uint8_t                 heldModifiers = 0;

        // Fallback table for VK-only keys (scan_code == 0, e.g. Media/Volume keys)
        std::array<uint16_t, kMaxHeldVks> heldVk   = {};
        std::array<uint8_t,  kMaxHeldVks> heldVkEx = {};
        uint8_t                           heldVkCount = 0;
    };

    ClientKeyState* findClient(uint8_t clientId) noexcept;
    const ClientKeyState* findClientConst(uint8_t clientId) const noexcept;
    ClientKeyState* findOrAllocateClient(uint8_t clientId, uint64_t nowMs) noexcept;

    bool checkAndInsertSeq(ClientKeyState& st, uint16_t seqNum, uint64_t nowMs) noexcept;
    void releaseClientState(ClientKeyState& st) noexcept;

    void injectBatch(const INPUT* inputs, UINT count) noexcept;

    static INPUT makeHardwareInput(uint16_t vk, uint16_t scanCode, bool useScancode,
                                   bool extended, bool isKeyUp) noexcept;
    static INPUT makeModifierInput(uint8_t modBit, bool isKeyUp) noexcept;
    static uint8_t modifierBitForKey(uint16_t vk, uint16_t scanCode, bool extended) noexcept;
    static bool hasAnyHeldKeys(const ClientKeyState& st) noexcept;
    static void setHeldScan(ClientKeyState& st, uint16_t scanCode, bool extended, bool held) noexcept;
    static bool isHeldScan(const ClientKeyState& st, uint16_t scanCode, bool extended) noexcept;
    static void addHeldVk(ClientKeyState& st, uint16_t vk, bool extended) noexcept;
    static void removeHeldVk(ClientKeyState& st, uint16_t vk) noexcept;

    std::array<ClientKeyState, kMaxClients> clients_ = {};
    bool                  dryRun_            = false;
    uint64_t              injectedCount_     = 0;
    uint64_t              duplicatesDropped_ = 0;
    uint64_t              uipiBlockedCount_  = 0;
    std::function<void()> uipiBlockedCb_;
};

} // namespace apexpad

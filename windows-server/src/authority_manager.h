#pragma once

#include "protocol.h"

#include <array>
#include <cstdint>
#include <functional>
#include <mutex>
#include <string>
#include <vector>

namespace apexpad {

struct AuthorityPeerInfo {
    uint8_t     deviceId      = 0;
    uint8_t     deviceType    = kRosterDeviceAndroidPhone;
    uint8_t     transportKind = kRosterTransportWifi;
    uint8_t     batteryPct    = kBatteryUnknown;
    uint16_t    rttMsX10      = 0;
    bool        connected     = false;
    bool        audioAccepted = false;
    bool        isAudioSource = false;
    std::string name;
};

struct ActiveMiniGameSnapshot {
    bool                   active             = false;
    bool                   consentPending     = false;
    uint8_t                gameType           = kAuthGameNone;
    uint16_t               roundId            = 0;
    uint8_t                targetMask         = 0;
    uint8_t                consentRequesterId = 0xFF;
    uint8_t                consentAcceptedMask= 0;
    uint8_t                winnerId           = 0xFF;
    bool                   isTie              = false;
    std::array<uint8_t, 5> results            = {};
    uint64_t               deadlineMs         = 0;
    std::string            statusLabel;
    std::string            requesterName;
};

// ============================================================================
// Decoupled Network Host vs. Reference Authority & Graphical Mini-Game Engine
// (SFR v2.8 Part 4 + Addendum 1)
//
// Guarantees:
//  - `networkHostId` (0 = Windows PC) stays constant so transport never drops.
//  - `authorityDeviceId` (0..4) can transfer freely to any connected peer.
//  - Strict access control: ONLY `authorityDeviceId` may disconnect peers,
//    transfer authority directly, invite Dice/RPS challenges, or switch source.
//  - Uses Windows BCryptGenRandom (dynamically loaded, zero link dep) for fair
//    Dice rolls (1..6) and evaluates all 9 Rock-Paper-Scissors matchups with
//    automatic sudden-death tie rematches and immediate authority commit.
// ============================================================================
class AuthorityManager {
public:
    using RngFn = std::function<uint8_t(uint8_t minVal, uint8_t maxVal)>;

    AuthorityManager();

    void setHostDisplayName(const std::string& name);
    void setRoomModeFlags(uint8_t flags) noexcept;
    void setCustomRngForTest(RngFn fn);

    // Syncs connected peer slot state (slot 1..4) and resets authority cleanly back to
    // networkHostId if the current authority holder disconnects.
    bool syncConnectedPeers(const std::array<AuthorityPeerInfo, kMaxPlayerSlots>& slots,
                            uint8_t activeAudioSourceId);

    uint8_t networkHostId() const noexcept;
    uint8_t authorityDeviceId() const noexcept;
    bool    isAuthority(uint8_t deviceId) const noexcept;
    std::string deviceDisplayName(uint8_t deviceId) const;
    ActiveMiniGameSnapshot getActiveMiniGame() const;

    // Builds the 216-byte ConnectedRosterPacket (0x1B) reflecting current decoupled roles.
    ConnectedRosterPacket buildRosterPacket(uint32_t timestampMs);

    struct ActionOutcome {
        bool                              accepted          = false;
        bool                              rosterChanged     = false;
        uint8_t                           disconnectSlotId  = 0; // 1..4 if a peer should be kicked
        std::vector<AuthorityMiniGamePacket> broadcastPackets;
        AuthorityMiniGamePacket           directReply       = {};
        bool                              hasDirectReply    = false;
        std::string                       alertMessage;
    };

    // Strict access-controlled command processor for incoming `0x1C` (and local PC UI calls).
    ActionOutcome handleCommand(const AuthorityMiniGamePacket& pkt, uint64_t nowMs);

    // Convenience helpers for the Windows Desktop UI (sender_id = 0)
    ActionOutcome requestDirectTransferFromPc(uint8_t targetDeviceId, uint64_t nowMs);
    ActionOutcome requestDisconnectPeerFromPc(uint8_t targetDeviceId, uint64_t nowMs);
    ActionOutcome startMiniGameFromPc(uint8_t gameType, uint8_t targetMask, uint64_t nowMs);
    ActionOutcome acceptMiniGameFromPc(uint16_t roundId, uint64_t nowMs);
    ActionOutcome declineMiniGameFromPc(uint16_t roundId, uint64_t nowMs);
    ActionOutcome submitPcRpsMove(uint8_t rpsMove, uint64_t nowMs);

    // Checks 15-second consent timeout and 8-second RPS timeout.
    ActionOutcome tick(uint64_t nowMs);

    // Pure testable 1v1 Rock-Paper-Scissors evaluator: returns +1 if a beats b, -1 if b beats a, 0 if tie.
    static int evaluateRpsPair(uint8_t moveA, uint8_t moveB) noexcept;

private:
    uint8_t rollSecureDiceLocked() const;
    ActionOutcome resolveDiceRoundLocked(uint16_t roundId, uint8_t participantsMask, uint64_t nowMs);
    ActionOutcome tryResolveRpsRoundLocked(uint64_t nowMs, bool forceTimeout);
    AuthorityMiniGamePacket makeRejectedLocked(uint8_t senderId, uint16_t seqNum, const char* msg, uint64_t nowMs) const;
    bool isDeviceConnectedLocked(uint8_t deviceId) const noexcept;
    std::string nameLocked(uint8_t deviceId) const;

    mutable std::mutex mtx_;
    uint8_t     networkHostId_       = 0;
    uint8_t     authorityDeviceId_   = 0;
    uint8_t     activeAudioSourceId_ = 0xFF;
    uint8_t     roomModeFlags_       = kRoomModePcHub;
    uint16_t    rosterSeq_           = 0;
    uint16_t    gameSeq_             = 0;
    uint16_t    nextRoundId_         = 1;
    std::string hostDisplayName_     = "SFR Windows PC";
    std::array<AuthorityPeerInfo, kMaxPlayerSlots> peers_ = {};

    bool                   gameActive_          = false;
    bool                   consentPending_      = false;
    uint8_t                consentRequesterId_  = 0xFF;
    uint8_t                consentAcceptedMask_ = 0;
    uint64_t               consentDeadlineMs_   = 0;
    uint8_t                activeGameType_      = kAuthGameNone;
    uint16_t               activeRoundId_       = 0;
    uint8_t                activeMask_          = 0;
    uint8_t                lastWinnerId_        = 0xFF;
    bool                   lastRoundTie_        = false;
    uint64_t               rpsDeadlineMs_       = 0;
    std::array<uint8_t, 5> pendingMoves_        = {};
    std::array<uint8_t, 5> lastResults_         = {};
    std::string            lastStatusLabel_;

    RngFn customRng_;
};

} // namespace apexpad

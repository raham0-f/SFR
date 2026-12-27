#include "authority_manager.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <algorithm>
#include <cstring>
#include <random>

namespace apexpad {

namespace {

void copyTruncated(char* dst, std::size_t dstSize, const std::string& src) {
    if (!dst || dstSize == 0) return;
    const std::size_t n = std::min(src.size(), dstSize - 1);
    if (n > 0) std::memcpy(dst, src.data(), n);
    dst[n] = '\0';
}

uint32_t secureRandomU32() {
    using BCryptGenRandomFn = LONG(WINAPI*)(void*, uint8_t*, ULONG, ULONG);
    static BCryptGenRandomFn sFn = []() -> BCryptGenRandomFn {
        HMODULE hMod = LoadLibraryW(L"bcrypt.dll");
        if (!hMod) return nullptr;
        void* sym = reinterpret_cast<void*>(GetProcAddress(hMod, "BCryptGenRandom"));
        return reinterpret_cast<BCryptGenRandomFn>(sym);
    }();
    uint32_t val = 0;
    if (sFn && sFn(nullptr, reinterpret_cast<uint8_t*>(&val), sizeof(val), 0x00000002UL /* BCRYPT_USE_SYSTEM_PREFERRED_RNG */) == 0) {
        return val;
    }
    std::random_device rd;
    return rd();
}

} // namespace

AuthorityManager::AuthorityManager() = default;

void AuthorityManager::setHostDisplayName(const std::string& name) {
    std::lock_guard<std::mutex> lk(mtx_);
    if (!name.empty()) hostDisplayName_ = name.substr(0, 31);
}

void AuthorityManager::setRoomModeFlags(uint8_t flags) noexcept {
    std::lock_guard<std::mutex> lk(mtx_);
    roomModeFlags_ = flags;
}

void AuthorityManager::setCustomRngForTest(RngFn fn) {
    std::lock_guard<std::mutex> lk(mtx_);
    customRng_ = std::move(fn);
}

bool AuthorityManager::syncConnectedPeers(
    const std::array<AuthorityPeerInfo, kMaxPlayerSlots>& slots,
    uint8_t activeAudioSourceId) {
    std::lock_guard<std::mutex> lk(mtx_);
    bool changed = (activeAudioSourceId_ != activeAudioSourceId);
    activeAudioSourceId_ = activeAudioSourceId;

    for (std::size_t i = 0; i < kMaxPlayerSlots; ++i) {
        const auto& prev = peers_[i];
        const auto& next = slots[i];
        if (prev.connected != next.connected ||
            prev.name != next.name ||
            prev.transportKind != next.transportKind ||
            prev.audioAccepted != next.audioAccepted ||
            prev.isAudioSource != next.isAudioSource) {
            changed = true;
        }
        peers_[i] = next;
        peers_[i].deviceId = static_cast<uint8_t>(i + 1);
    }

    // Fail-safe: if current authority holder disconnected, reclaim cleanly on networkHostId (0)
    if (authorityDeviceId_ != networkHostId_ && !isDeviceConnectedLocked(authorityDeviceId_)) {
        authorityDeviceId_ = networkHostId_;
        changed = true;
    }
    return changed;
}

uint8_t AuthorityManager::networkHostId() const noexcept {
    std::lock_guard<std::mutex> lk(mtx_);
    return networkHostId_;
}

uint8_t AuthorityManager::authorityDeviceId() const noexcept {
    std::lock_guard<std::mutex> lk(mtx_);
    return authorityDeviceId_;
}

bool AuthorityManager::isAuthority(uint8_t deviceId) const noexcept {
    std::lock_guard<std::mutex> lk(mtx_);
    return authorityDeviceId_ == deviceId;
}

std::string AuthorityManager::deviceDisplayName(uint8_t deviceId) const {
    std::lock_guard<std::mutex> lk(mtx_);
    return nameLocked(deviceId);
}

ActiveMiniGameSnapshot AuthorityManager::getActiveMiniGame() const {
    std::lock_guard<std::mutex> lk(mtx_);
    ActiveMiniGameSnapshot snap;
    snap.active              = gameActive_;
    snap.consentPending      = consentPending_;
    snap.gameType            = activeGameType_;
    snap.roundId             = activeRoundId_;
    snap.targetMask          = activeMask_;
    snap.consentRequesterId  = consentRequesterId_;
    snap.consentAcceptedMask = consentAcceptedMask_;
    snap.winnerId            = lastWinnerId_;
    snap.isTie               = lastRoundTie_;
    snap.results             = lastResults_;
    snap.deadlineMs          = consentPending_ ? consentDeadlineMs_ : rpsDeadlineMs_;
    snap.statusLabel         = lastStatusLabel_;
    if (consentRequesterId_ < 5) {
        snap.requesterName = nameLocked(consentRequesterId_);
    }
    return snap;
}

bool AuthorityManager::isDeviceConnectedLocked(uint8_t deviceId) const noexcept {
    if (deviceId == 0) return true;
    if (deviceId >= 1 && deviceId <= kMaxPlayerSlots) {
        return peers_[deviceId - 1].connected;
    }
    return false;
}

std::string AuthorityManager::nameLocked(uint8_t deviceId) const {
    if (deviceId == 0) return hostDisplayName_;
    if (deviceId >= 1 && deviceId <= kMaxPlayerSlots) {
        if (!peers_[deviceId - 1].name.empty()) return peers_[deviceId - 1].name;
        return "Phone P" + std::to_string(deviceId);
    }
    return "Device";
}

ConnectedRosterPacket AuthorityManager::buildRosterPacket(uint32_t timestampMs) {
    std::lock_guard<std::mutex> lk(mtx_);
    ConnectedRosterPacket pkt = {};
    pkt.packet_type            = kPacketTypeConnectedRoster;
    pkt.sender_id              = networkHostId_;
    pkt.seq_num                = ++rosterSeq_;
    pkt.network_host_id        = networkHostId_;
    pkt.authority_device_id    = authorityDeviceId_;
    pkt.active_audio_source_id = activeAudioSourceId_;
    pkt.room_mode_flags        = roomModeFlags_;
    pkt.timestamp_ms           = timestampMs;

    uint8_t idx = 0;
    // Entry 0: Windows PC (Network Host)
    {
        auto& e = pkt.entries[idx++];
        e.device_id      = 0;
        e.device_type    = kRosterDeviceWindowsPc;
        e.transport_kind = kRosterTransportLocal;
        e.flags          = kRosterFlagConnected | kRosterFlagIsNetworkHost;
        if (authorityDeviceId_ == 0) e.flags |= kRosterFlagIsAuthority;
        if (activeAudioSourceId_ == 0) e.flags |= kRosterFlagIsAudioSource;
        e.battery_pct    = kBatteryUnknown;
        e.rtt_ms_x10     = 0;
        copyTruncated(e.name, sizeof(e.name), hostDisplayName_);
    }

    for (std::size_t i = 0; i < kMaxPlayerSlots && idx < kMaxRosterEntries; ++i) {
        const auto& p = peers_[i];
        if (!p.connected) continue;
        auto& e = pkt.entries[idx++];
        e.device_id      = static_cast<uint8_t>(i + 1);
        e.device_type    = p.deviceType;
        e.transport_kind = p.transportKind;
        e.flags          = kRosterFlagConnected;
        if (authorityDeviceId_ == e.device_id) e.flags |= kRosterFlagIsAuthority;
        if (networkHostId_ == e.device_id)     e.flags |= kRosterFlagIsNetworkHost;
        if (p.audioAccepted)                   e.flags |= kRosterFlagAudioAccepted;
        if (p.isAudioSource || activeAudioSourceId_ == e.device_id) e.flags |= kRosterFlagIsAudioSource;
        e.battery_pct    = p.batteryPct;
        e.rtt_ms_x10     = p.rttMsX10;
        copyTruncated(e.name, sizeof(e.name), nameLocked(e.device_id));
    }

    pkt.entry_count = idx;
    return pkt;
}

uint8_t AuthorityManager::rollSecureDiceLocked() const {
    if (customRng_) {
        return std::clamp<uint8_t>(customRng_(1, 6), 1, 6);
    }
    return static_cast<uint8_t>((secureRandomU32() % 6u) + 1u);
}

int AuthorityManager::evaluateRpsPair(uint8_t moveA, uint8_t moveB) noexcept {
    if (moveA == moveB) return 0;
    if ((moveA == kRpsMoveRock     && moveB == kRpsMoveScissors) ||
        (moveA == kRpsMovePaper    && moveB == kRpsMoveRock) ||
        (moveA == kRpsMoveScissors && moveB == kRpsMovePaper)) {
        return +1;
    }
    if ((moveB == kRpsMoveRock     && moveA == kRpsMoveScissors) ||
        (moveB == kRpsMovePaper    && moveA == kRpsMoveRock) ||
        (moveB == kRpsMoveScissors && moveA == kRpsMovePaper)) {
        return -1;
    }
    return 0;
}

AuthorityMiniGamePacket AuthorityManager::makeRejectedLocked(
    uint8_t senderId, uint16_t seqNum, const char* msg, uint64_t nowMs) const {
    AuthorityMiniGamePacket rep = {};
    rep.packet_type      = kPacketTypeAuthorityGame;
    rep.sender_id        = networkHostId_;
    rep.seq_num          = seqNum;
    rep.command          = kAuthCmdActionRejected;
    rep.target_device_id = senderId;
    rep.winner_device_id = 0xFF;
    rep.flags            = kAuthFlagRejectedNotAuthority;
    rep.new_authority_id = authorityDeviceId_;
    rep.timestamp_ms     = static_cast<uint32_t>(nowMs & 0xFFFFFFFFULL);
    copyTruncated(rep.label, sizeof(rep.label), msg ? msg : "Only Reference can perform this");
    return rep;
}

AuthorityManager::ActionOutcome AuthorityManager::resolveDiceRoundLocked(
    uint16_t roundId, uint8_t participantsMask, uint64_t nowMs) {
    ActionOutcome out;
    out.accepted = true;

    // Guarantee at least 2 connected participants
    uint8_t cleanMask = 0;
    int count = 0;
    for (uint8_t id = 0; id < 5; ++id) {
        if (((participantsMask & (1u << id)) != 0) && isDeviceConnectedLocked(id)) {
            cleanMask |= static_cast<uint8_t>(1u << id);
            ++count;
        }
    }
    if (count < 2) {
        out.accepted = false;
        return out;
    }

    // Roll fair dice for each participant; if highest roll ties, emit sudden-death reroll packets
    // (capped at 5 rounds max so it never loops indefinitely even with rigged test RNG).
    uint8_t activeRunMask = cleanMask;
    uint16_t curRound = roundId;
    for (int attempt = 0; attempt < 5; ++attempt) {
        std::array<uint8_t, 5> rolls = {};
        uint8_t maxRoll = 0;
        for (uint8_t id = 0; id < 5; ++id) {
            if ((activeRunMask & (1u << id)) != 0) {
                rolls[id] = rollSecureDiceLocked();
                if (rolls[id] > maxRoll) maxRoll = rolls[id];
            }
        }
        uint8_t tiedMask = 0;
        uint8_t winnerId = 0xFF;
        int winnersCount = 0;
        for (uint8_t id = 0; id < 5; ++id) {
            if ((activeRunMask & (1u << id)) != 0 && rolls[id] == maxRoll) {
                tiedMask |= static_cast<uint8_t>(1u << id);
                winnerId = id;
                ++winnersCount;
            }
        }

        AuthorityMiniGamePacket res = {};
        res.packet_type      = kPacketTypeAuthorityGame;
        res.sender_id        = networkHostId_;
        res.seq_num          = ++gameSeq_;
        res.command          = kAuthCmdRoundResult;
        res.game_type        = kAuthGameDice;
        res.target_device_id = 0xFF;
        res.target_mask      = activeRunMask;
        res.round_id         = curRound;
        res.timestamp_ms     = static_cast<uint32_t>(nowMs & 0xFFFFFFFFULL);
        for (int i = 0; i < 5; ++i) res.results[i] = rolls[i];

        if (winnersCount == 1) {
            res.winner_device_id = winnerId;
            res.new_authority_id = winnerId;
            res.flags            = 0;
            const std::string wName = nameLocked(winnerId);
            copyTruncated(res.label, sizeof(res.label), wName);
            out.broadcastPackets.push_back(res);

            // Commit automatic authority transfer!
            if (authorityDeviceId_ != winnerId) {
                authorityDeviceId_ = winnerId;
                out.rosterChanged  = true;
            }
            AuthorityMiniGamePacket commit = res;
            commit.seq_num = ++gameSeq_;
            commit.command = kAuthCmdAuthorityCommit;
            out.broadcastPackets.push_back(commit);

            gameActive_      = false;
            activeGameType_  = kAuthGameDice;
            activeRoundId_   = curRound;
            activeMask_      = activeRunMask;
            lastWinnerId_    = winnerId;
            lastRoundTie_    = false;
            lastResults_     = rolls;
            lastStatusLabel_ = wName + " is now Reference";
            out.alertMessage = lastStatusLabel_;
            return out;
        }

        // Tie! Broadcast tie round result & trigger sudden-death reroll among tied players.
        res.winner_device_id = 0xFF;
        res.new_authority_id = authorityDeviceId_;
        res.flags            = kAuthFlagIsTie | kAuthFlagAutoRematch;
        copyTruncated(res.label, sizeof(res.label), "Tie! Sudden-death reroll");
        out.broadcastPackets.push_back(res);

        activeRunMask    = tiedMask;
        curRound         = ++nextRoundId_;
        lastWinnerId_    = 0xFF;
        lastRoundTie_    = true;
        lastResults_     = rolls;
        lastStatusLabel_ = "Tie — Rerolling";
    }

    // Fallback after 5 consecutive ties: keep current authority cleanly
    gameActive_ = false;
    return out;
}

AuthorityManager::ActionOutcome AuthorityManager::tryResolveRpsRoundLocked(uint64_t nowMs, bool forceTimeout) {
    ActionOutcome out;
    if (!gameActive_ || activeGameType_ != kAuthGameRps) return out;

    // Check if every active participant has submitted a valid move (or assign random on timeout)
    for (uint8_t id = 0; id < 5; ++id) {
        if ((activeMask_ & (1u << id)) == 0) continue;
        if (!isDeviceConnectedLocked(id)) {
            activeMask_ &= static_cast<uint8_t>(~(1u << id));
            continue;
        }
        if (pendingMoves_[id] < kRpsMoveRock || pendingMoves_[id] > kRpsMoveScissors) {
            if (!forceTimeout) return out; // Still waiting for participant move
            pendingMoves_[id] = static_cast<uint8_t>((rollSecureDiceLocked() % 3u) + 1u);
        }
    }

    // Collect distinct moves submitted across all active participants
    bool hasRock = false, hasPaper = false, hasScissors = false;
    int participantCount = 0;
    for (uint8_t id = 0; id < 5; ++id) {
        if ((activeMask_ & (1u << id)) == 0) continue;
        ++participantCount;
        if (pendingMoves_[id] == kRpsMoveRock)     hasRock = true;
        if (pendingMoves_[id] == kRpsMovePaper)    hasPaper = true;
        if (pendingMoves_[id] == kRpsMoveScissors) hasScissors = true;
    }

    if (participantCount < 2) {
        gameActive_ = false;
        return out;
    }

    const int distinctTypes = (hasRock ? 1 : 0) + (hasPaper ? 1 : 0) + (hasScissors ? 1 : 0);
    uint8_t winningMove = kRpsMoveNone;
    if (distinctTypes == 2) {
        if (hasRock && hasScissors)      winningMove = kRpsMoveRock;
        else if (hasPaper && hasRock)    winningMove = kRpsMovePaper;
        else if (hasScissors && hasPaper)winningMove = kRpsMoveScissors;
    }

    uint8_t winnersMask = 0;
    uint8_t singleWinner = 0xFF;
    int winnerCount = 0;
    if (winningMove != kRpsMoveNone) {
        for (uint8_t id = 0; id < 5; ++id) {
            if ((activeMask_ & (1u << id)) != 0 && pendingMoves_[id] == winningMove) {
                winnersMask |= static_cast<uint8_t>(1u << id);
                singleWinner = id;
                ++winnerCount;
            }
        }
    }

    out.accepted = true;
    AuthorityMiniGamePacket res = {};
    res.packet_type      = kPacketTypeAuthorityGame;
    res.sender_id        = networkHostId_;
    res.seq_num          = ++gameSeq_;
    res.command          = kAuthCmdRoundResult;
    res.game_type        = kAuthGameRps;
    res.target_device_id = 0xFF;
    res.target_mask      = activeMask_;
    res.round_id         = activeRoundId_;
    res.timestamp_ms     = static_cast<uint32_t>(nowMs & 0xFFFFFFFFULL);
    for (int i = 0; i < 5; ++i) res.results[i] = pendingMoves_[i];

    lastResults_ = pendingMoves_;

    if (winnerCount == 1) {
        res.winner_device_id = singleWinner;
        res.new_authority_id = singleWinner;
        res.flags            = 0;
        const std::string wName = nameLocked(singleWinner);
        copyTruncated(res.label, sizeof(res.label), wName);
        out.broadcastPackets.push_back(res);

        if (authorityDeviceId_ != singleWinner) {
            authorityDeviceId_ = singleWinner;
            out.rosterChanged  = true;
        }
        AuthorityMiniGamePacket commit = res;
        commit.seq_num = ++gameSeq_;
        commit.command = kAuthCmdAuthorityCommit;
        out.broadcastPackets.push_back(commit);

        gameActive_      = false;
        lastWinnerId_    = singleWinner;
        lastRoundTie_    = false;
        lastStatusLabel_ = wName + " is now Reference";
        out.alertMessage = lastStatusLabel_;
        return out;
    }

    // Tie (all same, 3-way deadlock, or multiple winners tied with the winning move): auto-rematch!
    res.winner_device_id = 0xFF;
    res.new_authority_id = authorityDeviceId_;
    res.flags            = kAuthFlagIsTie | kAuthFlagAutoRematch;
    copyTruncated(res.label, sizeof(res.label), "Tie! Choose again");
    out.broadcastPackets.push_back(res);

    activeMask_    = (winnerCount >= 2) ? winnersMask : activeMask_;
    activeRoundId_ = ++nextRoundId_;
    pendingMoves_.fill(kRpsMoveNone);
    rpsDeadlineMs_ = nowMs + 8000ULL;
    lastWinnerId_  = 0xFF;
    lastRoundTie_  = true;
    lastStatusLabel_ = "Tie — Rematch active";

    // Broadcast fresh round invite for automatic rematch
    AuthorityMiniGamePacket rematch = {};
    rematch.packet_type      = kPacketTypeAuthorityGame;
    rematch.sender_id        = networkHostId_;
    rematch.seq_num          = ++gameSeq_;
    rematch.command          = kAuthCmdInviteGame;
    rematch.game_type        = kAuthGameRps;
    rematch.target_device_id = 0xFF;
    rematch.target_mask      = activeMask_;
    rematch.round_id         = activeRoundId_;
    rematch.winner_device_id = 0xFF;
    rematch.flags            = kAuthFlagAutoRematch;
    rematch.new_authority_id = authorityDeviceId_;
    rematch.timestamp_ms     = static_cast<uint32_t>(nowMs & 0xFFFFFFFFULL);
    copyTruncated(rematch.label, sizeof(rematch.label), "Rematch Round");
    out.broadcastPackets.push_back(rematch);
    return out;
}

AuthorityManager::ActionOutcome AuthorityManager::handleCommand(
    const AuthorityMiniGamePacket& pkt, uint64_t nowMs) {
    std::lock_guard<std::mutex> lk(mtx_);
    ActionOutcome out;

    const uint8_t sender = pkt.sender_id;

    switch (pkt.command) {
        case kAuthCmdDisconnectPeer: {
            if (sender != authorityDeviceId_) {
                out.directReply    = makeRejectedLocked(sender, pkt.seq_num, "Only Reference can disconnect peers", nowMs);
                out.hasDirectReply = true;
                return out;
            }
            const uint8_t target = pkt.target_device_id;
            // Cannot disconnect the physical Network Host (slot 0) or self
            if (target == networkHostId_ || target == sender || target < 1 || target > kMaxPlayerSlots) {
                out.directReply    = makeRejectedLocked(sender, pkt.seq_num, "Cannot disconnect this device", nowMs);
                out.hasDirectReply = true;
                return out;
            }
            if (!isDeviceConnectedLocked(target)) return out;
            out.accepted         = true;
            out.disconnectSlotId = target;
            out.rosterChanged    = true;
            const std::string targetName = nameLocked(target);
            peers_[target - 1].connected = false;

            AuthorityMiniGamePacket notify = {};
            notify.packet_type      = kPacketTypeAuthorityGame;
            notify.sender_id        = networkHostId_;
            notify.seq_num          = ++gameSeq_;
            notify.command          = kAuthCmdDisconnectPeer;
            notify.target_device_id = target;
            notify.winner_device_id = 0xFF;
            notify.flags            = kAuthFlagPeerDisconnected;
            notify.new_authority_id = authorityDeviceId_;
            notify.timestamp_ms     = static_cast<uint32_t>(nowMs & 0xFFFFFFFFULL);
            copyTruncated(notify.label, sizeof(notify.label), targetName);
            out.broadcastPackets.push_back(notify);
            out.alertMessage = "Disconnected " + targetName;
            return out;
        }

        case kAuthCmdTransferDirect: {
            if (sender != authorityDeviceId_) {
                out.directReply    = makeRejectedLocked(sender, pkt.seq_num, "Only Reference can transfer authority", nowMs);
                out.hasDirectReply = true;
                return out;
            }
            const uint8_t target = pkt.target_device_id;
            if (!isDeviceConnectedLocked(target)) {
                out.directReply    = makeRejectedLocked(sender, pkt.seq_num, "Target device is not connected", nowMs);
                out.hasDirectReply = true;
                return out;
            }
            out.accepted       = true;
            authorityDeviceId_ = target;
            out.rosterChanged  = true;
            gameActive_        = false;
            consentPending_    = false;
            const std::string newName = nameLocked(target);

            AuthorityMiniGamePacket commit = {};
            commit.packet_type      = kPacketTypeAuthorityGame;
            commit.sender_id        = networkHostId_;
            commit.seq_num          = ++gameSeq_;
            commit.command          = kAuthCmdAuthorityCommit;
            commit.game_type        = kAuthGameNone;
            commit.target_device_id = target;
            commit.winner_device_id = target;
            commit.new_authority_id = target;
            commit.timestamp_ms     = static_cast<uint32_t>(nowMs & 0xFFFFFFFFULL);
            copyTruncated(commit.label, sizeof(commit.label), newName);
            out.broadcastPackets.push_back(commit);
            out.alertMessage = newName + " is now Reference";
            return out;
        }

        case kAuthCmdInviteGame: {
            // SFR v2.8.1 Fix 5: Mandatory server-enforced AWAITING_CONSENT handshake!
            // Both the current Reference and connected peers may REQUEST a Dice/RPS challenge,
            // but NO roll or authority transfer EVER occurs until BOTH the current Reference
            // AND at least one participating peer send explicit ACCEPT_GAME!
            if (pkt.game_type != kAuthGameDice && pkt.game_type != kAuthGameRps) {
                return out;
            }
            if (sender >= 5 || !isDeviceConnectedLocked(sender)) {
                out.directReply    = makeRejectedLocked(sender, pkt.seq_num, "Unknown sender", nowMs);
                out.hasDirectReply = true;
                return out;
            }
            if (consentPending_ || gameActive_) {
                out.directReply    = makeRejectedLocked(sender, pkt.seq_num, "Another challenge is already active", nowMs);
                out.hasDirectReply = true;
                return out;
            }

            uint8_t mask = pkt.target_mask;
            // Always include requester AND current Reference (since Reference authority is at stake!)
            mask |= static_cast<uint8_t>(1u << sender);
            if (authorityDeviceId_ < 5) {
                mask |= static_cast<uint8_t>(1u << authorityDeviceId_);
            }
            if (pkt.target_device_id < 5) {
                mask |= static_cast<uint8_t>(1u << pkt.target_device_id);
            } else if (pkt.target_device_id == 0xFF && pkt.target_mask == 0) {
                for (uint8_t id = 0; id < 5; ++id) {
                    if (isDeviceConnectedLocked(id)) mask |= static_cast<uint8_t>(1u << id);
                }
            }

            uint8_t cleanMask = 0;
            int count = 0;
            for (uint8_t id = 0; id < 5; ++id) {
                if (((mask & (1u << id)) != 0) && isDeviceConnectedLocked(id)) {
                    cleanMask |= static_cast<uint8_t>(1u << id);
                    ++count;
                }
            }
            if (count < 2) {
                out.directReply    = makeRejectedLocked(sender, pkt.seq_num, "Need at least 2 connected devices", nowMs);
                out.hasDirectReply = true;
                return out;
            }

            const uint16_t roundId = ++nextRoundId_;
            activeGameType_      = pkt.game_type;
            activeRoundId_       = roundId;
            activeMask_          = cleanMask;
            consentPending_      = true;
            gameActive_          = false;
            consentRequesterId_  = sender;
            consentAcceptedMask_ = static_cast<uint8_t>(1u << sender);
            consentDeadlineMs_   = nowMs + 15000ULL; // Mandatory 15-second consent window
            lastWinnerId_        = 0xFF;
            lastRoundTie_        = false;
            pendingMoves_.fill(kRpsMoveNone);
            lastResults_.fill(0);

            const std::string reqName = nameLocked(sender);
            const char* gameTitle = (pkt.game_type == kAuthGameDice) ? "Dice Roll" : "Rock-Paper-Scissors";
            lastStatusLabel_ = reqName + " requested " + gameTitle + " (awaiting consent)";

            AuthorityMiniGamePacket inv = {};
            inv.packet_type      = kPacketTypeAuthorityGame;
            inv.sender_id        = networkHostId_;
            inv.seq_num          = ++gameSeq_;
            inv.command          = kAuthCmdInviteGame;
            inv.game_type        = pkt.game_type;
            inv.target_device_id = sender; // Identifies who requested the challenge
            inv.target_mask      = cleanMask;
            inv.round_id         = roundId;
            inv.winner_device_id = 0xFF;
            inv.flags            = kAuthFlagAwaitingConsent;
            inv.new_authority_id = authorityDeviceId_;
            inv.timestamp_ms     = static_cast<uint32_t>(nowMs & 0xFFFFFFFFULL);
            copyTruncated(inv.label, sizeof(inv.label), reqName);

            out.accepted = true;
            out.broadcastPackets.push_back(inv);
            out.alertMessage = reqName + " wants to play " + gameTitle + " for Reference";
            return out;
        }

        case kAuthCmdAcceptGame: {
            if (!consentPending_) return out;
            if (sender >= 5 || (activeMask_ & (1u << sender)) == 0) return out;
            if (pkt.round_id != 0 && pkt.round_id != activeRoundId_) return out;

            consentAcceptedMask_ |= static_cast<uint8_t>(1u << sender);
            out.accepted = true;

            const bool referenceApproved = (authorityDeviceId_ < 5) &&
                                           ((consentAcceptedMask_ & (1u << authorityDeviceId_)) != 0);
            int peerApprovals = 0;
            for (uint8_t id = 0; id < 5; ++id) {
                if (id != authorityDeviceId_ && ((consentAcceptedMask_ & (1u << id)) != 0)) {
                    ++peerApprovals;
                }
            }

            // Strictly hold in AWAITING_CONSENT until BOTH Reference AND >=1 peer explicitly approve!
            if (!referenceApproved || peerApprovals < 1) {
                lastStatusLabel_ = "Waiting for Reference & peer approval...";
                return out;
            }

            // Consent satisfied! Exit AWAITING_CONSENT and execute controlled game strictly on consenting peers.
            consentPending_ = false;
            activeMask_     = consentAcceptedMask_;

            if (activeGameType_ == kAuthGameDice) {
                return resolveDiceRoundLocked(activeRoundId_, activeMask_, nowMs);
            }

            // Rock-Paper-Scissors: now open the synchronized 8-second move selection round!
            gameActive_      = true;
            rpsDeadlineMs_   = nowMs + 8000ULL;
            lastStatusLabel_ = "Choose Rock, Paper, or Scissors";

            AuthorityMiniGamePacket startRps = {};
            startRps.packet_type      = kPacketTypeAuthorityGame;
            startRps.sender_id        = networkHostId_;
            startRps.seq_num          = ++gameSeq_;
            startRps.command          = kAuthCmdInviteGame; // Without kAuthFlagAwaitingConsent => active round!
            startRps.game_type        = kAuthGameRps;
            startRps.target_device_id = 0xFF;
            startRps.target_mask      = activeMask_;
            startRps.round_id         = activeRoundId_;
            startRps.winner_device_id = 0xFF;
            startRps.flags            = 0;
            startRps.new_authority_id = authorityDeviceId_;
            startRps.timestamp_ms     = static_cast<uint32_t>(nowMs & 0xFFFFFFFFULL);
            copyTruncated(startRps.label, sizeof(startRps.label), "Rock-Paper-Scissors");
            out.broadcastPackets.push_back(startRps);
            return out;
        }

        case kAuthCmdDeclineGame: {
            if (!consentPending_) return out;
            if (sender >= 5 || (activeMask_ & (1u << sender)) == 0) return out;
            if (pkt.round_id != 0 && pkt.round_id != activeRoundId_) return out;

            const std::string declinerName = nameLocked(sender);
            activeMask_ &= static_cast<uint8_t>(~(1u << sender));
            consentAcceptedMask_ &= static_cast<uint8_t>(~(1u << sender));

            int remaining = 0;
            for (uint8_t id = 0; id < 5; ++id) {
                if ((activeMask_ & (1u << id)) != 0) ++remaining;
            }

            const bool refDeclined = (sender == authorityDeviceId_);
            const bool reqCancelled = (sender == consentRequesterId_);
            if (refDeclined || reqCancelled || remaining < 2) {
                const uint8_t gt  = activeGameType_;
                const uint16_t rid = activeRoundId_;
                consentPending_      = false;
                gameActive_          = false;
                consentRequesterId_  = 0xFF;
                consentAcceptedMask_ = 0;
                const std::string msg = reqCancelled
                    ? (declinerName + " cancelled the challenge")
                    : (declinerName + " declined the challenge");
                lastStatusLabel_ = msg;

                AuthorityMiniGamePacket cancelPkt = {};
                cancelPkt.packet_type      = kPacketTypeAuthorityGame;
                cancelPkt.sender_id        = networkHostId_;
                cancelPkt.seq_num          = ++gameSeq_;
                cancelPkt.command          = kAuthCmdGameCancelled;
                cancelPkt.game_type        = gt;
                cancelPkt.target_device_id = sender;
                cancelPkt.target_mask      = 0;
                cancelPkt.round_id         = rid;
                cancelPkt.winner_device_id = 0xFF;
                cancelPkt.flags            = kAuthFlagConsentDeclined;
                cancelPkt.new_authority_id = authorityDeviceId_;
                cancelPkt.timestamp_ms     = static_cast<uint32_t>(nowMs & 0xFFFFFFFFULL);
                copyTruncated(cancelPkt.label, sizeof(cancelPkt.label), msg);

                out.accepted = true;
                out.broadcastPackets.push_back(cancelPkt);
                out.alertMessage = msg;
                return out;
            }

            out.accepted = true;
            return out;
        }

        case kAuthCmdSubmitMove: {
            if (consentPending_ || !gameActive_ || activeGameType_ != kAuthGameRps) return out;
            if (sender >= 5 || (activeMask_ & (1u << sender)) == 0) return out;
            if (pkt.round_id != 0 && pkt.round_id != activeRoundId_) return out;
            if (pkt.move_value < kRpsMoveRock || pkt.move_value > kRpsMoveScissors) return out;

            pendingMoves_[sender] = pkt.move_value;
            out = tryResolveRpsRoundLocked(nowMs, false);
            out.accepted = true;
            return out;
        }

        default:
            return out;
    }
}

AuthorityManager::ActionOutcome AuthorityManager::requestDirectTransferFromPc(uint8_t targetDeviceId, uint64_t nowMs) {
    AuthorityMiniGamePacket pkt = {};
    pkt.packet_type      = kPacketTypeAuthorityGame;
    pkt.sender_id        = 0;
    pkt.command          = kAuthCmdTransferDirect;
    pkt.target_device_id = targetDeviceId;
    return handleCommand(pkt, nowMs);
}

AuthorityManager::ActionOutcome AuthorityManager::requestDisconnectPeerFromPc(uint8_t targetDeviceId, uint64_t nowMs) {
    AuthorityMiniGamePacket pkt = {};
    pkt.packet_type      = kPacketTypeAuthorityGame;
    pkt.sender_id        = 0;
    pkt.command          = kAuthCmdDisconnectPeer;
    pkt.target_device_id = targetDeviceId;
    return handleCommand(pkt, nowMs);
}

AuthorityManager::ActionOutcome AuthorityManager::startMiniGameFromPc(uint8_t gameType, uint8_t targetMask, uint64_t nowMs) {
    AuthorityMiniGamePacket pkt = {};
    pkt.packet_type      = kPacketTypeAuthorityGame;
    pkt.sender_id        = 0;
    pkt.command          = kAuthCmdInviteGame;
    pkt.game_type        = gameType;
    pkt.target_device_id = (targetMask == 0) ? 0xFF : 0;
    pkt.target_mask      = targetMask;
    return handleCommand(pkt, nowMs);
}

AuthorityManager::ActionOutcome AuthorityManager::acceptMiniGameFromPc(uint16_t roundId, uint64_t nowMs) {
    AuthorityMiniGamePacket pkt = {};
    pkt.packet_type = kPacketTypeAuthorityGame;
    pkt.sender_id   = 0;
    pkt.command     = kAuthCmdAcceptGame;
    pkt.round_id    = roundId;
    return handleCommand(pkt, nowMs);
}

AuthorityManager::ActionOutcome AuthorityManager::declineMiniGameFromPc(uint16_t roundId, uint64_t nowMs) {
    AuthorityMiniGamePacket pkt = {};
    pkt.packet_type = kPacketTypeAuthorityGame;
    pkt.sender_id   = 0;
    pkt.command     = kAuthCmdDeclineGame;
    pkt.round_id    = roundId;
    return handleCommand(pkt, nowMs);
}

AuthorityManager::ActionOutcome AuthorityManager::submitPcRpsMove(uint8_t rpsMove, uint64_t nowMs) {
    AuthorityMiniGamePacket pkt = {};
    pkt.packet_type = kPacketTypeAuthorityGame;
    pkt.sender_id   = 0;
    pkt.command     = kAuthCmdSubmitMove;
    pkt.game_type   = kAuthGameRps;
    pkt.move_value  = rpsMove;
    return handleCommand(pkt, nowMs);
}

AuthorityManager::ActionOutcome AuthorityManager::tick(uint64_t nowMs) {
    std::lock_guard<std::mutex> lk(mtx_);
    if (consentPending_ && nowMs >= consentDeadlineMs_) {
        ActionOutcome out;
        const uint8_t gt   = activeGameType_;
        const uint16_t rid = activeRoundId_;
        consentPending_      = false;
        gameActive_          = false;
        consentRequesterId_  = 0xFF;
        consentAcceptedMask_ = 0;
        lastStatusLabel_     = "Challenge timed out";

        AuthorityMiniGamePacket timeoutPkt = {};
        timeoutPkt.packet_type      = kPacketTypeAuthorityGame;
        timeoutPkt.sender_id        = networkHostId_;
        timeoutPkt.seq_num          = ++gameSeq_;
        timeoutPkt.command          = kAuthCmdGameTimeout;
        timeoutPkt.game_type        = gt;
        timeoutPkt.target_device_id = 0xFF;
        timeoutPkt.target_mask      = 0;
        timeoutPkt.round_id         = rid;
        timeoutPkt.winner_device_id = 0xFF;
        timeoutPkt.flags            = kAuthFlagConsentTimeout;
        timeoutPkt.new_authority_id = authorityDeviceId_;
        timeoutPkt.timestamp_ms     = static_cast<uint32_t>(nowMs & 0xFFFFFFFFULL);
        copyTruncated(timeoutPkt.label, sizeof(timeoutPkt.label), "Challenge timed out");

        out.accepted = true;
        out.broadcastPackets.push_back(timeoutPkt);
        out.alertMessage = "Challenge timed out";
        return out;
    }
    if (gameActive_ && activeGameType_ == kAuthGameRps && nowMs >= rpsDeadlineMs_) {
        return tryResolveRpsRoundLocked(nowMs, true);
    }
    return {};
}

} // namespace apexpad

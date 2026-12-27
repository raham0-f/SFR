#include "controller_manager.h"

#include <ws2tcpip.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <iostream>

namespace apexpad {

uint8_t scaleAxis16ToDs4X(int16_t v) noexcept {
    return static_cast<uint8_t>((static_cast<int32_t>(v) + 32768) >> 8);
}

uint8_t scaleAxis16ToDs4Y(int16_t v) noexcept {
    int32_t inverted = (v == -32768) ? 32767 : -static_cast<int32_t>(v);
    return static_cast<uint8_t>((inverted + 32768) >> 8);
}

XUSB_REPORT buildXbox360Report(const ControllerStatePacket& pkt) noexcept {
    XUSB_REPORT rep;
    XUSB_REPORT_INIT(&rep);

    const uint16_t bm = pkt.buttons_bitmask;
    USHORT w = 0;

    if (bm & kBtnCross)     w |= XUSB_GAMEPAD_A;
    if (bm & kBtnCircle)    w |= XUSB_GAMEPAD_B;
    if (bm & kBtnSquare)    w |= XUSB_GAMEPAD_X;
    if (bm & kBtnTriangle)  w |= XUSB_GAMEPAD_Y;
    if (bm & kBtnDpadUp)    w |= XUSB_GAMEPAD_DPAD_UP;
    if (bm & kBtnDpadDown)  w |= XUSB_GAMEPAD_DPAD_DOWN;
    if (bm & kBtnDpadLeft)  w |= XUSB_GAMEPAD_DPAD_LEFT;
    if (bm & kBtnDpadRight) w |= XUSB_GAMEPAD_DPAD_RIGHT;
    if (bm & kBtnL1)        w |= XUSB_GAMEPAD_LEFT_SHOULDER;
    if (bm & kBtnR1)        w |= XUSB_GAMEPAD_RIGHT_SHOULDER;
    if (bm & kBtnL3)        w |= XUSB_GAMEPAD_LEFT_THUMB;
    if (bm & kBtnR3)        w |= XUSB_GAMEPAD_RIGHT_THUMB;
    if (bm & kBtnCreate)    w |= XUSB_GAMEPAD_BACK;
    if (bm & kBtnTouchpad)  w |= XUSB_GAMEPAD_BACK;
    if (bm & kBtnOptions)   w |= XUSB_GAMEPAD_START;
    if (bm & kBtnPs)        w |= XUSB_GAMEPAD_GUIDE;

    rep.wButtons      = w;
    rep.bLeftTrigger  = pkt.l2;
    rep.bRightTrigger = pkt.r2;
    rep.sThumbLX      = pkt.lx;
    rep.sThumbLY      = pkt.ly;
    rep.sThumbRX      = pkt.rx;
    rep.sThumbRY      = pkt.ry;
    return rep;
}

DS4_REPORT buildDualShock4Report(const ControllerStatePacket& pkt) noexcept {
    DS4_REPORT rep;
    DS4_REPORT_INIT(&rep);

    const uint16_t bm = pkt.buttons_bitmask;
    USHORT w = 0;

    if (bm & kBtnCross)    w |= DS4_BUTTON_CROSS;
    if (bm & kBtnCircle)   w |= DS4_BUTTON_CIRCLE;
    if (bm & kBtnSquare)   w |= DS4_BUTTON_SQUARE;
    if (bm & kBtnTriangle) w |= DS4_BUTTON_TRIANGLE;
    if (bm & kBtnL1)       w |= DS4_BUTTON_SHOULDER_LEFT;
    if (bm & kBtnR1)       w |= DS4_BUTTON_SHOULDER_RIGHT;
    if (bm & kBtnL3)       w |= DS4_BUTTON_THUMB_LEFT;
    if (bm & kBtnR3)       w |= DS4_BUTTON_THUMB_RIGHT;
    if (bm & kBtnCreate)   w |= DS4_BUTTON_SHARE;
    if (bm & kBtnOptions)  w |= DS4_BUTTON_OPTIONS;
    if (pkt.l2 >= 8)       w |= DS4_BUTTON_TRIGGER_LEFT;
    if (pkt.r2 >= 8)       w |= DS4_BUTTON_TRIGGER_RIGHT;

    rep.wButtons = w;

    bool up    = (bm & kBtnDpadUp) != 0;
    bool down  = (bm & kBtnDpadDown) != 0;
    bool left  = (bm & kBtnDpadLeft) != 0;
    bool right = (bm & kBtnDpadRight) != 0;
    if (up && down)     { up = false; down = false; }
    if (left && right)  { left = false; right = false; }

    DS4_DPAD_DIRECTIONS dpad = DS4_BUTTON_DPAD_NONE;
    if (up && right)        dpad = DS4_BUTTON_DPAD_NORTHEAST;
    else if (up && left)    dpad = DS4_BUTTON_DPAD_NORTHWEST;
    else if (down && right) dpad = DS4_BUTTON_DPAD_SOUTHEAST;
    else if (down && left)  dpad = DS4_BUTTON_DPAD_SOUTHWEST;
    else if (up)            dpad = DS4_BUTTON_DPAD_NORTH;
    else if (down)          dpad = DS4_BUTTON_DPAD_SOUTH;
    else if (left)          dpad = DS4_BUTTON_DPAD_WEST;
    else if (right)         dpad = DS4_BUTTON_DPAD_EAST;
    DS4_SET_DPAD(&rep, dpad);

    BYTE special = 0;
    if (bm & kBtnPs)       special |= DS4_SPECIAL_BUTTON_PS;
    if (bm & kBtnTouchpad) special |= DS4_SPECIAL_BUTTON_TOUCHPAD;
    rep.bSpecial = special;

    rep.bThumbLX  = scaleAxis16ToDs4X(pkt.lx);
    rep.bThumbLY  = scaleAxis16ToDs4Y(pkt.ly);
    rep.bThumbRX  = scaleAxis16ToDs4X(pkt.rx);
    rep.bThumbRY  = scaleAxis16ToDs4Y(pkt.ry);
    rep.bTriggerL = pkt.l2;
    rep.bTriggerR = pkt.r2;
    return rep;
}

void PacketLossTracker::reset() noexcept {
    ringLost_.fill(0);
    head_    = 0;
    count_   = 0;
    sumLost_ = 0;
}

void PacketLossTracker::record(uint16_t gapLost) noexcept {
    if (count_ == kWindowSize) {
        sumLost_ -= ringLost_[head_];
    } else {
        ++count_;
    }
    ringLost_[head_] = gapLost;
    sumLost_ += gapLost;
    head_ = (head_ + 1) & (kWindowSize - 1);
}

uint16_t PacketLossTracker::lossPerMille() const noexcept {
    const uint32_t total = count_ + sumLost_;
    if (total == 0) return 0;
    const uint32_t pm = (sumLost_ * 1000u) / total;
    return static_cast<uint16_t>(std::min<uint32_t>(pm, 1000u));
}

ControllerManager::~ControllerManager() {
    shutdown();
}

bool ControllerManager::initialize(EmulationMode defaultMode,
                                   bool dryRun,
                                   FeedbackSender feedbackSender,
                                   DsuServer* dsuServer,
                                   LogCallback logCallback) {
    shutdown();

    defaultMode_    = defaultMode;
    dryRun_         = dryRun;
    feedbackSender_ = std::move(feedbackSender);
    dsuServer_      = dsuServer;
    logCallback_    = std::move(logCallback);

    for (uint8_t i = 0; i < kMaxPlayerSlots; ++i) {
        auto& s = slots_[i];
        s.slotIndex         = i;
        s.owner             = this;
        s.occupied          = false;
        s.clientId          = 0;
        s.mode              = defaultMode;
        s.target            = nullptr;
        s.isNeutralized     = true;
        s.isNeutralizedSnap = true;
        s.rttMsX10          = 0;
        s.cachedLossPerMille = 0;
        s.batteryPercent    = kBatteryUnknown;
        s.batteryCharging   = false;
        s.isUsb             = false;
        s.monitorSubscribed = false;
        s.monitor2Hz        = false;
        s.racingSubscribed  = false;
        s.pendingGuiMode.store(0, std::memory_order_relaxed);
        defaultSlotLightbar(i, s.ledR, s.ledG, s.ledB);
    }

    if (!dryRun_) {
        vigemClient_ = vigem_alloc();
        if (!vigemClient_) {
            emitLog("[ViGEm] Failed to allocate PVIGEM_CLIENT.");
            return false;
        }
        const VIGEM_ERROR err = vigem_connect(vigemClient_);
        if (!VIGEM_SUCCESS(err)) {
            emitLog("[ViGEm] ViGEmBus driver not detected (install nefarius/ViGEmBus).");
            vigem_free(vigemClient_);
            vigemClient_ = nullptr;
            return false;
        }
    }

    initialized_ = true;
    return true;
}

void ControllerManager::shutdown() {
    if (!initialized_) return;

    for (auto& slot : slots_) {
        bool wasOccupied = false;
        {
            std::lock_guard<std::mutex> lock(slot.callbackMtx);
            wasOccupied = slot.occupied;
            slot.occupied = false;
        }
        if (wasOccupied) {
            submitNeutralReport(slot);
            unplugVirtualDevice(slot);
            if (dsuServer_) {
                dsuServer_->setSlotConnected(slot.slotIndex, false);
            }
        }
    }

    if (vigemClient_) {
        vigem_disconnect(vigemClient_);
        vigem_free(vigemClient_);
        vigemClient_ = nullptr;
    }

    initialized_ = false;
}

uint8_t ControllerManager::activeSlotCount() const noexcept {
    uint8_t count = 0;
    for (const auto& s : slots_) {
        std::lock_guard<std::mutex> lock(s.callbackMtx);
        if (s.occupied) ++count;
    }
    return count;
}

std::array<SlotSnapshot, kMaxPlayerSlots> ControllerManager::getSlotSnapshots() const {
    std::array<SlotSnapshot, kMaxPlayerSlots> out = {};
    for (uint8_t i = 0; i < kMaxPlayerSlots; ++i) {
        const auto& s = slots_[i];
        std::lock_guard<std::mutex> lock(s.callbackMtx);
        auto& snap = out[i];
        snap.slotNumber         = static_cast<uint8_t>(i + 1);
        snap.occupied           = s.occupied;
        snap.clientId           = s.clientId;
        snap.mode               = s.mode;
        snap.isUsb              = s.isUsb;
        snap.rttMsX10           = s.rttMsX10;
        snap.packetLossPerMille = s.cachedLossPerMille;
        snap.batteryPercent     = s.batteryPercent;
        snap.batteryCharging    = s.batteryCharging;
        snap.ledR               = s.ledR;
        snap.ledG               = s.ledG;
        snap.ledB               = s.ledB;
        snap.isNeutralized      = s.isNeutralizedSnap;
        snap.endpointLabel      = s.endpointText;
    }
    return out;
}

std::vector<ClientEndpoint> ControllerManager::getActiveEndpoints() const {
    std::vector<ClientEndpoint> out;
    out.reserve(kMaxPlayerSlots);
    for (const auto& s : slots_) {
        std::lock_guard<std::mutex> lock(s.callbackMtx);
        if (s.occupied) {
            out.push_back(s.endpoint);
        }
    }
    return out;
}

std::vector<MonitorSubscriber> ControllerManager::getMonitorSubscribers() const {
    std::vector<MonitorSubscriber> out;
    out.reserve(kMaxPlayerSlots);
    for (const auto& s : slots_) {
        std::lock_guard<std::mutex> lock(s.callbackMtx);
        if (s.occupied && s.monitorSubscribed) {
            out.push_back({s.clientId, s.endpoint, s.monitor2Hz});
        }
    }
    return out;
}

std::vector<MonitorSubscriber> ControllerManager::getAllTelemetryRecipients() const {
    std::vector<MonitorSubscriber> out;
    out.reserve(kMaxPlayerSlots);
    for (const auto& s : slots_) {
        std::lock_guard<std::mutex> lock(s.callbackMtx);
        if (s.occupied) {
            out.push_back({s.clientId, s.endpoint, s.monitorSubscribed && s.monitor2Hz});
        }
    }
    return out;
}

std::vector<RacingSubscriber> ControllerManager::getRacingSubscribers() const {
    std::vector<RacingSubscriber> out;
    out.reserve(kMaxPlayerSlots);
    for (const auto& s : slots_) {
        std::lock_guard<std::mutex> lock(s.callbackMtx);
        if (s.occupied && s.racingSubscribed) {
            out.push_back({s.clientId, s.endpoint});
        }
    }
    return out;
}

void ControllerManager::queueSlotModeSwitch(uint8_t slotIndex, EmulationMode newMode) {
    if (slotIndex >= kMaxPlayerSlots) return;
    slots_[slotIndex].pendingGuiMode.store(static_cast<uint8_t>(newMode), std::memory_order_release);
}

void ControllerManager::queueSlotDisconnect(uint8_t slotNumber) {
    if (slotNumber < 1 || slotNumber > kMaxPlayerSlots) return;
    slots_[slotNumber - 1].pendingGuiDisconnect.store(true, std::memory_order_release);
}

void ControllerManager::tickPendingGuiRequests() {
    for (auto& slot : slots_) {
        if (slot.pendingGuiDisconnect.exchange(false, std::memory_order_acq_rel)) {
            bool occupied = false;
            {
                std::lock_guard<std::mutex> lock(slot.callbackMtx);
                occupied = slot.occupied;
            }
            if (occupied) {
                releaseSlot(slot, "disconnected by Reference");
            }
            continue;
        }
        uint8_t req = slot.pendingGuiMode.exchange(0, std::memory_order_acq_rel);
        if (req != kEmuModeDs4 && req != kEmuModeXbox360) continue;

        bool occupied = false;
        EmulationMode currentMode = EmulationMode::Xbox360;
        {
            std::lock_guard<std::mutex> lock(slot.callbackMtx);
            occupied    = slot.occupied;
            currentMode = slot.mode;
        }
        EmulationMode targetMode = (req == kEmuModeDs4) ? EmulationMode::DualShock4 : EmulationMode::Xbox360;
        if (occupied && currentMode != targetMode) {
            switchSlotMode(slot, targetMode);
        }
    }
}

uint8_t ControllerManager::handleControllerPacket(const ControllerStatePacket& pkt,
                                                  const ClientEndpoint& endpoint,
                                                  uint64_t nowMs,
                                                  uint64_t nowUs) {
    if (pkt.client_id == 0) return 0;

    PlayerSlot* slot = findOrAllocateSlot(pkt.client_id, endpoint, defaultMode_, nowMs);
    if (!slot) return 0;

    if (slot->ctrlSeqInit) {
        const int16_t diff = seqDiff(pkt.seq_num, slot->lastCtrlSeq);
        const bool timeElapsedResync = (nowMs < slot->lastCtrlMs) || ((nowMs - slot->lastCtrlMs) > 500);
        const bool jumpResync        = std::abs(static_cast<int>(diff)) > 2000;
        const bool dropBurstResync   = (slot->consecutiveCtrlDrops >= 5);
        if (timeElapsedResync || jumpResync || dropBurstResync) {
            slot->lastCtrlSeq          = pkt.seq_num;
            slot->consecutiveCtrlDrops = 0;
            slot->lossTracker.reset();
        } else if (diff <= 0) {
            if (slot->consecutiveCtrlDrops < 255) ++slot->consecutiveCtrlDrops;
            if (diff < 0) outOfOrderCount_.fetch_add(1, std::memory_order_relaxed);
            slot->lastAnyMs = nowMs;
            return static_cast<uint8_t>(slot->slotIndex + 1);
        } else {
            const uint16_t lost = static_cast<uint16_t>(std::min<int>(diff - 1, 100));
            slot->lossTracker.record(lost);
            slot->lastCtrlSeq          = pkt.seq_num;
            slot->consecutiveCtrlDrops = 0;
        }
    } else {
        slot->ctrlSeqInit          = true;
        slot->lastCtrlSeq          = pkt.seq_num;
        slot->consecutiveCtrlDrops = 0;
        slot->lossTracker.reset();
        slot->lossTracker.record(0);
    }

    slot->lastAnyMs     = nowMs;
    slot->lastCtrlMs    = nowMs;
    slot->isNeutralized = false;

    const uint16_t lossPm = slot->lossTracker.lossPerMille();
    EmulationMode mode;
    {
        std::lock_guard<std::mutex> lock(slot->callbackMtx);
        mode = slot->mode;
        slot->cachedLossPerMille = lossPm;
        slot->isNeutralizedSnap  = false;
    }

    if (!dryRun_ && vigemClient_ && slot->target) {
        if (mode == EmulationMode::Xbox360) {
            vigem_target_x360_update(vigemClient_, slot->target, buildXbox360Report(pkt));
        } else {
            vigem_target_ds4_update(vigemClient_, slot->target, buildDualShock4Report(pkt));
        }
    }

    if (dsuServer_ && dsuServer_->isRunning()) {
        dsuServer_->publishSlotState(slot->slotIndex, pkt, nowUs);
    }

    return static_cast<uint8_t>(slot->slotIndex + 1);
}

void ControllerManager::handleHeartbeatPacket(const HeartbeatPacket& req,
                                              const ClientEndpoint& endpoint,
                                              uint64_t nowMs,
                                              HeartbeatPacket& outReply) {
    outReply = {};
    outReply.packet_type              = kPacketTypeHeartbeat;
    outReply.client_id                = req.client_id;
    outReply.seq_num                  = req.seq_num;
    outReply.requested_emulation_mode = static_cast<uint8_t>(defaultMode_);
    outReply.assigned_slot            = 0;
    outReply.packet_loss_per_mille    = 0;
    outReply.timestamp_ms             = req.timestamp_ms;
    outReply.client_rtt_ms_x10        = req.client_rtt_ms_x10;
    outReply.battery_info             = req.battery_info;
    outReply.transport_flags          = req.transport_flags;

    if (req.client_id == 0) return;

    EmulationMode desiredMode = defaultMode_;
    if (req.requested_emulation_mode == kEmuModeDs4) {
        desiredMode = EmulationMode::DualShock4;
    } else if (req.requested_emulation_mode == kEmuModeXbox360) {
        desiredMode = EmulationMode::Xbox360;
    }

    PlayerSlot* slot = findOrAllocateSlot(req.client_id, endpoint, desiredMode, nowMs);
    if (!slot) return;

    slot->lastAnyMs = nowMs;

    if (req.requested_emulation_mode == kEmuModeDs4 || req.requested_emulation_mode == kEmuModeXbox360) {
        EmulationMode currentMode;
        {
            std::lock_guard<std::mutex> lock(slot->callbackMtx);
            currentMode = slot->mode;
        }
        if (currentMode != desiredMode) {
            switchSlotMode(*slot, desiredMode);
        }
    }

    const uint16_t lossPm = slot->lossTracker.lossPerMille();
    EmulationMode activeMode;
    {
        std::lock_guard<std::mutex> lock(slot->callbackMtx);
        activeMode               = slot->mode;
        slot->rttMsX10           = req.client_rtt_ms_x10;
        slot->cachedLossPerMille = lossPm;
        slot->batteryPercent     = unpackBatteryPercent(req.battery_info);
        slot->batteryCharging    = unpackBatteryCharging(req.battery_info);
        slot->isUsb              = (endpoint.kind == TransportKind::Tcp) ||
                                   ((req.transport_flags & kTransportFlagUsb) != 0);
        slot->monitorSubscribed  = (req.transport_flags & kTransportFlagMonitorSub) != 0;
        slot->monitor2Hz         = (req.transport_flags & kTransportFlagMonitor2Hz) != 0;
        slot->racingSubscribed   = (req.transport_flags & kTransportFlagRacingSub) != 0;
    }

    outReply.assigned_slot            = static_cast<uint8_t>(slot->slotIndex + 1);
    outReply.requested_emulation_mode = static_cast<uint8_t>(activeMode);
    outReply.packet_loss_per_mille    = lossPm;
}

bool ControllerManager::validateMouseSequence(uint8_t clientId,
                                              uint16_t seqNum,
                                              const ClientEndpoint& endpoint,
                                              uint64_t nowMs) {
    if (clientId == 0) return true;

    for (auto& slot : slots_) {
        bool match = false;
        {
            std::lock_guard<std::mutex> lock(slot.callbackMtx);
            if (slot.occupied && slot.clientId == clientId) {
                // Dynamically update UDP source port / reply socket immediately on rebind
                slot.endpoint     = endpoint;
                slot.endpointText = endpointToString(endpoint);
                match             = true;
            }
        }
        if (match) {
            slot.lastAnyMs = nowMs;
            if (slot.mouseSeqInit) {
                const int16_t diff = seqDiff(seqNum, slot.lastMouseSeq);
                const bool timeElapsedResync = (nowMs < slot.lastMouseMs) || ((nowMs - slot.lastMouseMs) > 500);
                const bool jumpResync        = std::abs(static_cast<int>(diff)) > 2000;
                const bool dropBurstResync   = (slot.consecutiveMouseDrops >= 5);
                if (!timeElapsedResync && !jumpResync && !dropBurstResync && diff <= 0) {
                    if (slot.consecutiveMouseDrops < 255) ++slot.consecutiveMouseDrops;
                    if (diff < 0) outOfOrderCount_.fetch_add(1, std::memory_order_relaxed);
                    return false;
                }
            }
            slot.mouseSeqInit          = true;
            slot.lastMouseSeq          = seqNum;
            slot.lastMouseMs           = nowMs;
            slot.consecutiveMouseDrops = 0;
            return true;
        }
    }
    return true;
}

void ControllerManager::touchClientEndpoint(uint8_t clientId,
                                            const ClientEndpoint& endpoint,
                                            uint64_t nowMs) {
    if (clientId == 0) return;
    for (auto& slot : slots_) {
        bool match = false;
        {
            std::lock_guard<std::mutex> lock(slot.callbackMtx);
            if (slot.occupied && slot.clientId == clientId) {
                slot.endpoint     = endpoint;
                slot.endpointText = endpointToString(endpoint);
                match             = true;
            }
        }
        if (match) {
            slot.lastAnyMs = nowMs;
            return;
        }
    }
}

void ControllerManager::tickFailsafe(uint64_t nowMs) {
    tickPendingGuiRequests();

    for (auto& slot : slots_) {
        bool occupied = false;
        {
            std::lock_guard<std::mutex> lock(slot.callbackMtx);
            occupied = slot.occupied;
        }
        if (!occupied) continue;

        if (!slot.isNeutralized && (nowMs - slot.lastCtrlMs) >= kFailsafeTimeoutMs) {
            submitNeutralReport(slot);
            slot.isNeutralized = true;
            {
                std::lock_guard<std::mutex> lock(slot.callbackMtx);
                slot.isNeutralizedSnap = true;
            }
            emitLog("P" + std::to_string(slot.slotIndex + 1) + " neutralized (300ms silence fail-safe)");
        }

        if ((nowMs - slot.lastAnyMs) >= kSlotReleaseMs) {
            releaseSlot(slot, "timeout (10s)");
        }
    }
}

void ControllerManager::onTcpDisconnected(SOCKET tcpSock) {
    if (tcpSock == INVALID_SOCKET) return;
    for (auto& slot : slots_) {
        bool match = false;
        {
            std::lock_guard<std::mutex> lock(slot.callbackMtx);
            if (slot.occupied &&
                slot.endpoint.kind == TransportKind::Tcp &&
                slot.endpoint.tcpSocket == tcpSock) {
                // Seamless USB <-> Wi-Fi failover continuity (v2.3 Part 3):
                // Do NOT unplug ViGEmBus immediately on TCP drop! Clear the dead socket handle,
                // neutralize axes/buttons, and hold the slot for the idle grace window (kSlotReleaseMs)
                // so a rapid Wi-Fi failover with the same client_id seamlessly reuses P1..P4!
                slot.endpoint.tcpSocket = INVALID_SOCKET;
                slot.isNeutralizedSnap  = true;
                match = true;
            }
        }
        if (match) {
            submitNeutralReport(slot);
            slot.isNeutralized = true;
            emitLog("P" + std::to_string(slot.slotIndex + 1) +
                    " USB link closed — holding slot for seamless Wi-Fi failover");
        }
    }
}

void ControllerManager::invalidateUdpReplySockets() {
    // Called when physical UDP sockets are rebound after a VPN/adapter change;
    // keeps slots alive and clears stale socket handles until next incoming packet refreshes them.
    for (auto& slot : slots_) {
        std::lock_guard<std::mutex> lock(slot.callbackMtx);
        if (slot.occupied && slot.endpoint.kind == TransportKind::Udp) {
            slot.endpoint.udpReplySocket = INVALID_SOCKET;
        }
    }
}

void ControllerManager::neutralizeAllSlots() {
    for (auto& slot : slots_) {
        bool occupied = false;
        {
            std::lock_guard<std::mutex> lock(slot.callbackMtx);
            occupied = slot.occupied;
        }
        if (occupied && !slot.isNeutralized) {
            submitNeutralReport(slot);
            slot.isNeutralized = true;
            std::lock_guard<std::mutex> lock(slot.callbackMtx);
            slot.isNeutralizedSnap = true;
        }
    }
}

ControllerManager::PlayerSlot* ControllerManager::findOrAllocateSlot(
    uint8_t clientId,
    const ClientEndpoint& endpoint,
    EmulationMode requestedMode,
    uint64_t nowMs) {

    for (auto& slot : slots_) {
        bool transportHandover = false;
        std::string newEpStr;
        {
            std::lock_guard<std::mutex> lock(slot.callbackMtx);
            if (slot.occupied && slot.clientId == clientId) {
                const bool kindChanged = (slot.endpoint.kind != endpoint.kind) ||
                    (endpoint.kind == TransportKind::Tcp && slot.endpoint.tcpSocket != endpoint.tcpSocket) ||
                    (endpoint.kind == TransportKind::Udp &&
                     slot.endpoint.udpAddr.sin_addr.s_addr != endpoint.udpAddr.sin_addr.s_addr);
                slot.endpoint     = endpoint;
                newEpStr          = endpointToString(endpoint);
                slot.endpointText = newEpStr;
                if (endpoint.kind == TransportKind::Tcp) {
                    slot.isUsb = true;
                }
                transportHandover = kindChanged;
            } else {
                continue;
            }
        }
        if (transportHandover) {
            submitNeutralReport(slot);
            slot.isNeutralized = true;
            {
                std::lock_guard<std::mutex> lock(slot.callbackMtx);
                slot.isNeutralizedSnap = true;
            }
            emitLog("P" + std::to_string(slot.slotIndex + 1) + " seamless handover -> " + newEpStr);
        }
        return &slot;
    }

    PlayerSlot* freeSlot = nullptr;
    for (auto& slot : slots_) {
        std::lock_guard<std::mutex> lock(slot.callbackMtx);
        if (!slot.occupied) {
            freeSlot = &slot;
            break;
        }
    }
    if (!freeSlot) return nullptr;

    if (!plugVirtualDevice(*freeSlot, requestedMode)) {
        return nullptr;
    }

    uint8_t r = 0, g = 0, b = 0;
    defaultSlotLightbar(freeSlot->slotIndex, r, g, b);
    const std::string epStr = endpointToString(endpoint);
    {
        std::lock_guard<std::mutex> lock(freeSlot->callbackMtx);
        freeSlot->occupied           = true;
        freeSlot->clientId           = clientId;
        freeSlot->mode               = requestedMode;
        freeSlot->endpoint           = endpoint;
        freeSlot->endpointText       = epStr;
        freeSlot->ledR               = r;
        freeSlot->ledG               = g;
        freeSlot->ledB               = b;
        freeSlot->rttMsX10           = 0;
        freeSlot->cachedLossPerMille = 0;
        freeSlot->batteryPercent     = kBatteryUnknown;
        freeSlot->batteryCharging    = false;
        freeSlot->isUsb              = (endpoint.kind == TransportKind::Tcp);
        freeSlot->monitorSubscribed  = false;
        freeSlot->monitor2Hz         = false;
        freeSlot->isNeutralizedSnap  = true;
    }

    freeSlot->ctrlSeqInit           = false;
    freeSlot->consecutiveCtrlDrops  = 0;
    freeSlot->mouseSeqInit          = false;
    freeSlot->consecutiveMouseDrops = 0;
    freeSlot->lastAnyMs             = nowMs;
    freeSlot->lastCtrlMs    = nowMs;
    freeSlot->lastMouseMs   = nowMs;
    freeSlot->isNeutralized = true;
    freeSlot->lossTracker.reset();

    if (dsuServer_) {
        dsuServer_->setSlotConnected(freeSlot->slotIndex, true);
    }

    emitLog("P" + std::to_string(freeSlot->slotIndex + 1) + " connected (" + epStr + ") -> " +
            (requestedMode == EmulationMode::Xbox360 ? "Xbox 360" : "DualShock 4"));

    pushSlotFeedback(*freeSlot, 0, 0, r, g, b);
    return freeSlot;
}

bool ControllerManager::plugVirtualDevice(PlayerSlot& slot, EmulationMode mode) {
    if (dryRun_) {
        slot.target = nullptr;
        return true;
    }
    if (!vigemClient_) return false;

    PVIGEM_TARGET target = (mode == EmulationMode::Xbox360)
        ? vigem_target_x360_alloc()
        : vigem_target_ds4_alloc();
    if (!target) return false;

    const VIGEM_ERROR addErr = vigem_target_add(vigemClient_, target);
    if (!VIGEM_SUCCESS(addErr)) {
        vigem_target_free(target);
        return false;
    }

    if (mode == EmulationMode::Xbox360) {
        vigem_target_x360_register_notification(
            vigemClient_, target, &ControllerManager::onX360Notification, &slot);
    } else {
#if defined(_MSC_VER)
#pragma warning(push)
#pragma warning(disable : 4996)
#elif defined(__GNUC__)
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wdeprecated-declarations"
#endif
        vigem_target_ds4_register_notification(
            vigemClient_, target, &ControllerManager::onDs4Notification, &slot);
#if defined(_MSC_VER)
#pragma warning(pop)
#elif defined(__GNUC__)
#pragma GCC diagnostic pop
#endif
    }

    slot.target = target;
    return true;
}

void ControllerManager::unplugVirtualDevice(PlayerSlot& slot) {
    if (!slot.target) return;
    PVIGEM_TARGET t = slot.target;
    slot.target = nullptr;

    if (vigemClient_) {
        if (vigem_target_get_type(t) == Xbox360Wired) {
            vigem_target_x360_unregister_notification(t);
        } else {
#if defined(_MSC_VER)
#pragma warning(push)
#pragma warning(disable : 4996)
#elif defined(__GNUC__)
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wdeprecated-declarations"
#endif
            vigem_target_ds4_unregister_notification(t);
#if defined(_MSC_VER)
#pragma warning(pop)
#elif defined(__GNUC__)
#pragma GCC diagnostic pop
#endif
        }
        vigem_target_remove(vigemClient_, t);
    }
    vigem_target_free(t);
}

bool ControllerManager::switchSlotMode(PlayerSlot& slot, EmulationMode newMode) {
    submitNeutralReport(slot);
    unplugVirtualDevice(slot);

    if (!plugVirtualDevice(slot, newMode)) return false;

    uint8_t r = 0, g = 0, b = 0;
    {
        std::lock_guard<std::mutex> lock(slot.callbackMtx);
        slot.mode              = newMode;
        slot.isNeutralizedSnap = true;
        r = slot.ledR;
        g = slot.ledG;
        b = slot.ledB;
    }
    slot.isNeutralized = true;

    emitLog("P" + std::to_string(slot.slotIndex + 1) + " switched to " +
            (newMode == EmulationMode::Xbox360 ? "Xbox 360 (16-bit)" : "DualShock 4"));

    pushSlotFeedback(slot, 0, 0, r, g, b);
    return true;
}

void ControllerManager::submitNeutralReport(PlayerSlot& slot) {
    if (dryRun_ || !vigemClient_ || !slot.target) return;

    EmulationMode mode;
    {
        std::lock_guard<std::mutex> lock(slot.callbackMtx);
        mode = slot.mode;
    }

    if (mode == EmulationMode::Xbox360) {
        XUSB_REPORT neutral;
        XUSB_REPORT_INIT(&neutral);
        vigem_target_x360_update(vigemClient_, slot.target, neutral);
    } else {
        DS4_REPORT neutral;
        DS4_REPORT_INIT(&neutral);
        vigem_target_ds4_update(vigemClient_, slot.target, neutral);
    }
}

void ControllerManager::releaseSlot(PlayerSlot& slot, const char* reason) {
    {
        std::lock_guard<std::mutex> lock(slot.callbackMtx);
        if (!slot.occupied) return;
        slot.occupied        = false;
        slot.clientId        = 0;
        slot.batteryPercent    = kBatteryUnknown;
        slot.batteryCharging   = false;
        slot.rttMsX10          = 0;
        slot.monitorSubscribed = false;
        slot.monitor2Hz        = false;
        slot.endpointText.clear();
    }

    submitNeutralReport(slot);
    unplugVirtualDevice(slot);
    slot.isNeutralized = true;
    slot.lossTracker.reset();

    if (dsuServer_) {
        dsuServer_->setSlotConnected(slot.slotIndex, false);
    }

    emitLog("P" + std::to_string(slot.slotIndex + 1) + " disconnected (" + reason + ")");
}

void ControllerManager::pushSlotFeedback(const PlayerSlot& slot,
                                         uint8_t largeMotor,
                                         uint8_t smallMotor,
                                         uint8_t r, uint8_t g, uint8_t b) {
    if (!feedbackSender_) return;

    ClientEndpoint ep;
    EmulationMode mode;
    bool occupied = false;
    {
        std::lock_guard<std::mutex> lock(slot.callbackMtx);
        occupied = slot.occupied;
        ep       = slot.endpoint;
        mode     = slot.mode;
    }
    if (!occupied) return;

    HapticFeedbackPacket fb = {};
    fb.packet_type   = kPacketTypeHaptic;
    fb.assigned_slot = static_cast<uint8_t>(slot.slotIndex + 1);
    fb.large_motor   = largeMotor;
    fb.small_motor   = smallMotor;
    fb.led_r         = r;
    fb.led_g         = g;
    fb.led_b         = b;
    fb.flags         = (mode == EmulationMode::Xbox360) ? kHapticFlagModeXbox360 : 0;

    feedbackSender_(ep, fb);
}

void ControllerManager::emitLog(const std::string& msg) const {
    if (logCallback_) {
        logCallback_(msg);
    } else {
        std::cout << "[SFR] " << msg << "\n";
    }
}

void ControllerManager::defaultSlotLightbar(uint8_t slotIndex, uint8_t& r, uint8_t& g, uint8_t& b) noexcept {
    switch (slotIndex) {
        case 0:  r = 0;   g = 110; b = 255; break;
        case 1:  r = 255; g = 35;  b = 35;  break;
        case 2:  r = 35;  g = 225; b = 75;  break;
        default: r = 225; g = 45;  b = 225; break;
    }
}

std::string ControllerManager::endpointToString(const ClientEndpoint& ep) {
    if (ep.kind == TransportKind::Tcp) {
        return "USB ADB (127.0.0.1)";
    }
    char ip[INET_ADDRSTRLEN] = {};
    inet_ntop(AF_INET, &ep.udpAddr.sin_addr, ip, sizeof(ip));
    return std::string(ip);
}

VOID CALLBACK ControllerManager::onX360Notification(
    PVIGEM_CLIENT /*Client*/,
    PVIGEM_TARGET /*Target*/,
    UCHAR LargeMotor,
    UCHAR SmallMotor,
    UCHAR /*LedNumber*/,
    LPVOID UserData) {

    auto* slot = static_cast<PlayerSlot*>(UserData);
    if (!slot || !slot->owner) return;

    uint8_t r = 0, g = 0, b = 0;
    {
        std::lock_guard<std::mutex> lock(slot->callbackMtx);
        if (!slot->occupied) return;
        r = slot->ledR;
        g = slot->ledG;
        b = slot->ledB;
    }
    slot->owner->pushSlotFeedback(*slot, LargeMotor, SmallMotor, r, g, b);
}

VOID CALLBACK ControllerManager::onDs4Notification(
    PVIGEM_CLIENT /*Client*/,
    PVIGEM_TARGET /*Target*/,
    UCHAR LargeMotor,
    UCHAR SmallMotor,
    DS4_LIGHTBAR_COLOR LightbarColor,
    LPVOID UserData) {

    auto* slot = static_cast<PlayerSlot*>(UserData);
    if (!slot || !slot->owner) return;

    {
        std::lock_guard<std::mutex> lock(slot->callbackMtx);
        if (!slot->occupied) return;
        slot->ledR = LightbarColor.Red;
        slot->ledG = LightbarColor.Green;
        slot->ledB = LightbarColor.Blue;
    }
    slot->owner->pushSlotFeedback(
        *slot, LargeMotor, SmallMotor,
        LightbarColor.Red, LightbarColor.Green, LightbarColor.Blue);
}

bool ControllerManager::getEndpointByClientId(uint8_t clientId, ClientEndpoint& outEp) const {
    if (clientId == 0) return false;
    for (const auto& s : slots_) {
        std::lock_guard<std::mutex> lock(s.callbackMtx);
        if (s.occupied && s.clientId == clientId) {
            outEp = s.endpoint;
            return true;
        }
    }
    return false;
}

} // namespace apexpad

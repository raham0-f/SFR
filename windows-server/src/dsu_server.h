#pragma once

#include "protocol.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <winsock2.h>

#include <array>
#include <cstdint>

namespace apexpad {

// Lightweight Cemuhook / DualShock UDP (DSU) motion server (default port 26760).
// Streams 6-axis Gyro + Accelerometer + button/stick state for slots 0..3 to
// Steam, Cemu, Dolphin, Yuzu/Ryujinx, or any DSU-compatible PC client.
class DsuServer {
public:
    DsuServer() = default;
    ~DsuServer();

    DsuServer(const DsuServer&) = delete;
    DsuServer& operator=(const DsuServer&) = delete;

    // Binds the non-blocking DSU UDP socket. Set `bindLoopbackOnly = true` to listen
    // on 127.0.0.1 only (no firewall prompt needed for local games/emulators).
    bool start(uint16_t port = kDefaultDsuPort, bool bindLoopbackOnly = true);
    void stop();

    bool isRunning() const noexcept { return sock_ != INVALID_SOCKET; }
    uint16_t boundPort() const noexcept { return boundPort_; }
    uint32_t activeSubscriberCount() const noexcept;
    SOCKET socketHandle() const noexcept { return sock_; }

    // Drains incoming DSU client requests (version, info, subscribe) without blocking.
    void pollRequests(uint64_t nowMs);

    // Updates slot connectivity and pushes latest 6-axis motion/pad state to subscribed DSU clients.
    void setSlotConnected(uint8_t slotIndex, bool connected);
    void publishSlotState(uint8_t slotIndex, const ControllerStatePacket& pkt, uint64_t nowUs);

private:
    static constexpr std::size_t kMaxSubscribers = 8;
    static constexpr uint64_t kSubscriberTimeoutMs = 5000;

    struct Subscriber {
        bool active = false;
        sockaddr_in addr = {};
        uint8_t slotMask = 0x0F; // bitmask of subscribed slots (0..3)
        uint64_t lastSeenMs = 0;
    };

    struct SlotMotionState {
        bool connected = false;
        uint32_t packetCounter = 0;
        ControllerStatePacket lastPkt = {};
        uint64_t lastMotionUs = 0;
    };

    void handleIncomingDatagram(const uint8_t* data, int len, const sockaddr_in& from, uint64_t nowMs);
    void sendVersionReply(const sockaddr_in& to);
    void sendSlotInfoReply(const sockaddr_in& to, uint8_t slotIndex);
    void sendSlotDataPacket(const sockaddr_in& to, uint8_t slotIndex);
    void registerSubscriber(const sockaddr_in& from, uint8_t flags, uint8_t slotIndex, uint64_t nowMs);

    static uint32_t crc32(const uint8_t* data, std::size_t len) noexcept;
    static void fillSlotMac(uint8_t slotIndex, uint8_t outMac[6]) noexcept;

    SOCKET sock_ = INVALID_SOCKET;
    uint16_t boundPort_ = kDefaultDsuPort;
    uint32_t serverId_ = 0x41505850u; // "APXP"
    std::array<Subscriber, kMaxSubscribers> subscribers_ = {};
    std::array<SlotMotionState, kMaxPlayerSlots> slots_ = {};
};

} // namespace apexpad

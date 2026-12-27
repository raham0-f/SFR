#pragma once

#include "dsu_server.h"
#include "protocol.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <winsock2.h>
#include <windows.h>
#include <ViGEm/Client.h>

#include <array>
#include <atomic>
#include <cstdint>
#include <functional>
#include <mutex>
#include <string>
#include <vector>

namespace apexpad {

enum class TransportKind : uint8_t {
    Udp    = 0,
    Tcp    = 1,
    UsbAoa = 2
};

struct ClientEndpoint {
    TransportKind kind           = TransportKind::Udp;
    sockaddr_in   udpAddr        = {};
    SOCKET        udpReplySocket = INVALID_SOCKET; // Exact physical-interface UDP socket for VPN-safe reply
    SOCKET        tcpSocket      = INVALID_SOCKET;
};

enum class EmulationMode : uint8_t {
    DualShock4 = 1,
    Xbox360    = 2
};

// Thread-safe read-only snapshot of a player slot for the Desktop GUI Dashboard & System Tray
struct SlotSnapshot {
    uint8_t       slotNumber         = 1;     // 1..4
    bool          occupied           = false;
    uint8_t       clientId           = 0;
    EmulationMode mode               = EmulationMode::Xbox360;
    bool          isUsb              = false;
    uint16_t      rttMsX10           = 0;     // Tenths of a ms (e.g. 16 => 1.6 ms)
    uint16_t      packetLossPerMille = 0;     // 0..1000
    uint8_t       batteryPercent     = kBatteryUnknown; // 0..100 or 127=unknown
    bool          batteryCharging    = false;
    uint8_t       ledR               = 0;
    uint8_t       ledG               = 110;
    uint8_t       ledB               = 255;
    bool          isNeutralized      = true;
    std::string   endpointLabel;
};

struct MonitorSubscriber {
    uint8_t        clientId    = 0;
    ClientEndpoint endpoint    = {};
    bool           highRate2Hz = false;
};

struct RacingSubscriber {
    uint8_t        clientId = 0;
    ClientEndpoint endpoint = {};
};

using FeedbackSender = std::function<void(const ClientEndpoint&, const HapticFeedbackPacket&)>;
using LogCallback    = std::function<void(const std::string&)>;

// Pure conversion helpers (exposed for unit self-testing)
XUSB_REPORT buildXbox360Report(const ControllerStatePacket& pkt) noexcept;
DS4_REPORT  buildDualShock4Report(const ControllerStatePacket& pkt) noexcept;
uint8_t     scaleAxis16ToDs4X(int16_t v) noexcept;
uint8_t     scaleAxis16ToDs4Y(int16_t v) noexcept;

// Fixed-size O(1) sliding-window packet loss tracker (no heap allocations).
class PacketLossTracker {
public:
    void reset() noexcept;
    void record(uint16_t gapLost) noexcept;
    uint16_t lossPerMille() const noexcept;

private:
    static constexpr std::size_t kWindowSize = 256;
    std::array<uint16_t, kWindowSize> ringLost_ = {};
    std::size_t head_    = 0;
    uint32_t    count_   = 0;
    uint32_t    sumLost_ = 0;
};

// Manages up to 4 concurrent ViGEmBus virtual controllers (P1-P4) with dynamic slot
// allocation, live DS4/Xbox360 mode switching (from either phone or PC GUI),
// per-slot rumble feedback callbacks, phone battery/RTT telemetry, and 300ms fail-safe.
class ControllerManager {
public:
    ControllerManager() = default;
    ~ControllerManager();

    ControllerManager(const ControllerManager&) = delete;
    ControllerManager& operator=(const ControllerManager&) = delete;

    bool initialize(EmulationMode defaultMode,
                    bool dryRun,
                    FeedbackSender feedbackSender,
                    DsuServer* dsuServer = nullptr,
                    LogCallback logCallback = nullptr);

    void shutdown();

    EmulationMode defaultMode() const noexcept { return defaultMode_; }
    bool isDryRun() const noexcept { return dryRun_; }
    bool isVigemReady() const noexcept { return initialized_ && !dryRun_ && vigemClient_ != nullptr; }
    uint8_t activeSlotCount() const noexcept;

    // Thread-safe snapshot for Desktop GUI rendering & System Tray hover tooltip.
    std::array<SlotSnapshot, kMaxPlayerSlots> getSlotSnapshots() const;
    std::vector<ClientEndpoint> getActiveEndpoints() const;
    std::vector<MonitorSubscriber> getMonitorSubscribers() const;
    std::vector<MonitorSubscriber> getAllTelemetryRecipients() const;
    std::vector<RacingSubscriber>  getRacingSubscribers() const;
    bool getEndpointByClientId(uint8_t clientId, ClientEndpoint& outEp) const;
    uint64_t outOfOrderCount() const noexcept { return outOfOrderCount_.load(std::memory_order_relaxed); }

    // Thread-safe GUI request to switch a slot between Xbox 360 and DualShock 4.
    // Processed safely on the server event loop thread via tickPendingGuiRequests().
    void queueSlotModeSwitch(uint8_t slotIndex, EmulationMode newMode);
    void queueSlotDisconnect(uint8_t slotNumber);
    void tickPendingGuiRequests();

    uint8_t handleControllerPacket(const ControllerStatePacket& pkt,
                                   const ClientEndpoint& endpoint,
                                   uint64_t nowMs,
                                   uint64_t nowUs);

    void handleHeartbeatPacket(const HeartbeatPacket& req,
                               const ClientEndpoint& endpoint,
                               uint64_t nowMs,
                               HeartbeatPacket& outReply);

    bool validateMouseSequence(uint8_t clientId,
                               uint16_t seqNum,
                               const ClientEndpoint& endpoint,
                               uint64_t nowMs);

    void touchClientEndpoint(uint8_t clientId,
                             const ClientEndpoint& endpoint,
                             uint64_t nowMs);

    void tickFailsafe(uint64_t nowMs);
    void onTcpDisconnected(SOCKET tcpSock);
    void invalidateUdpReplySockets();
    void neutralizeAllSlots();

private:
    struct PlayerSlot {
        uint8_t slotIndex = 0;
        ControllerManager* owner = nullptr;

        mutable std::mutex callbackMtx;
        bool               occupied           = false;
        uint8_t            clientId           = 0;
        EmulationMode      mode               = EmulationMode::Xbox360;
        ClientEndpoint     endpoint           = {};
        uint8_t            ledR               = 0;
        uint8_t            ledG               = 110;
        uint8_t            ledB               = 255;
        uint16_t           rttMsX10           = 0;
        uint16_t           cachedLossPerMille = 0;
        uint8_t            batteryPercent     = kBatteryUnknown;
        bool               batteryCharging    = false;
        bool               isUsb              = false;
        bool               monitorSubscribed  = false;
        bool               monitor2Hz         = false;
        bool               racingSubscribed   = false;
        bool               isNeutralizedSnap  = true;
        std::string        endpointText;

        // Pending GUI mode switch (0 = none, 1 = DS4, 2 = Xbox360) & disconnect request
        std::atomic<uint8_t> pendingGuiMode{0};
        std::atomic<bool>    pendingGuiDisconnect{false};

        // Main network thread fields (STRICTLY independent seq trackers per packet type!)
        PVIGEM_TARGET      target               = nullptr;
        bool               ctrlSeqInit          = false;
        uint16_t           lastCtrlSeq          = 0;
        uint8_t            consecutiveCtrlDrops = 0;
        bool               mouseSeqInit         = false;
        uint16_t           lastMouseSeq         = 0;
        uint8_t            consecutiveMouseDrops = 0;
        uint64_t           lastAnyMs            = 0;
        uint64_t           lastCtrlMs           = 0;
        uint64_t           lastMouseMs          = 0;
        bool               isNeutralized        = true;
        PacketLossTracker  lossTracker          = {};
    };

    PlayerSlot* findOrAllocateSlot(uint8_t clientId,
                                   const ClientEndpoint& endpoint,
                                   EmulationMode requestedMode,
                                   uint64_t nowMs);
    bool plugVirtualDevice(PlayerSlot& slot, EmulationMode mode);
    void unplugVirtualDevice(PlayerSlot& slot);
    bool switchSlotMode(PlayerSlot& slot, EmulationMode newMode);
    void submitNeutralReport(PlayerSlot& slot);
    void releaseSlot(PlayerSlot& slot, const char* reason);
    void pushSlotFeedback(const PlayerSlot& slot,
                          uint8_t largeMotor,
                          uint8_t smallMotor,
                          uint8_t r, uint8_t g, uint8_t b);
    void emitLog(const std::string& msg) const;

    static void defaultSlotLightbar(uint8_t slotIndex, uint8_t& r, uint8_t& g, uint8_t& b) noexcept;
    static std::string endpointToString(const ClientEndpoint& ep);

    static VOID CALLBACK onX360Notification(
        PVIGEM_CLIENT Client,
        PVIGEM_TARGET Target,
        UCHAR LargeMotor,
        UCHAR SmallMotor,
        UCHAR LedNumber,
        LPVOID UserData);

    static VOID CALLBACK onDs4Notification(
        PVIGEM_CLIENT Client,
        PVIGEM_TARGET Target,
        UCHAR LargeMotor,
        UCHAR SmallMotor,
        DS4_LIGHTBAR_COLOR LightbarColor,
        LPVOID UserData);

    PVIGEM_CLIENT  vigemClient_ = nullptr;
    EmulationMode  defaultMode_ = EmulationMode::Xbox360;
    bool           dryRun_      = false;
    bool           initialized_ = false;
    FeedbackSender feedbackSender_;
    DsuServer*     dsuServer_   = nullptr;
    LogCallback    logCallback_;
    std::atomic<uint64_t> outOfOrderCount_{0};
    std::array<PlayerSlot, kMaxPlayerSlots> slots_ = {};
};

} // namespace apexpad

#pragma once

#include "active_window_watcher.h"
#include "audio_broadcast_engine.h"
#include "authority_manager.h"
#include "clipboard_sync.h"
#include "config_backup.h"
#include "controller_manager.h"
#include "diag_log.h"
#include "dsu_server.h"
#include "keyboard_handler.h"
#include "macro_executor.h"
#include "media_handler.h"
#include "mouse_handler.h"
#include "network_profiler.h"
#include "packet_auth.h"
#include "protocol.h"
#include "qr_console.h"
#include "racing_telemetry.h"
#include "system_monitor.h"
#include "system_state_monitor.h"
#include "usb_aoa_transport.h"
#include "usb_direct_transport.h"
#include "window_mirror.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <winsock2.h>
#include <ws2tcpip.h>
#include <iphlpapi.h>
#include <netioapi.h>

#include <array>
#include <atomic>
#include <cstdint>
#include <deque>
#include <functional>
#include <mutex>
#include <string>
#include <vector>

namespace apexpad {

struct ServerConfig {
    uint16_t      port            = kDefaultServerPort;
    bool          enableTcp       = true;   // ADB reverse TCP listener (127.0.0.1 + physical)
    bool          enableDsu       = true;   // Optional Cemuhook DSU motion server
    uint16_t      dsuPort         = kDefaultDsuPort;
    bool          dsuLoopbackOnly = true;
    EmulationMode defaultMode     = EmulationMode::Xbox360;
    bool          dryRunNoVigem   = false;
    bool          isElevated      = false;  // True when Windows server runs with Admin UAC privileges
    MouseConfig   mouseConfig     = {};
};

// High-performance, VPN/TUN-resilient WinSock2 WSAPoll server:
//  - Binds dedicated UDP sockets per physical IPv4 interface with IP_UNICAST_IF (htonl(ifIndex))
//    so Discovery replies, Heartbeats, and Rumble bypass Windows TUN VPN routes.
//  - Always binds 127.0.0.1 TCP_NODELAY listener for VPN-immune ADB USB connections.
//  - Watches live adapter/VPN changes via NotifyIpInterfaceChange (300ms debounce) and smoothly
//    refreshes physical sockets & QR endpoints without dropping surviving client slots.
class NetworkServer {
public:
    NetworkServer() = default;
    ~NetworkServer();

    NetworkServer(const NetworkServer&) = delete;
    NetworkServer& operator=(const NetworkServer&) = delete;

    bool start(const ServerConfig& cfg);
    void runLoop(std::atomic<bool>& keepRunning);
    void stop();

    // Thread-safe GUI / status queries
    bool isVigemReady() const noexcept { return controllerMgr_.isVigemReady(); }
    bool isUipiRecentlyBlocked() const noexcept;
    bool isDsuRunning() const noexcept { return dsuEnabledRuntime_.load(std::memory_order_acquire); }
    uint16_t dsuPort() const noexcept { return config_.dsuPort; }
    uint16_t port() const noexcept { return config_.port; }
    std::array<SlotSnapshot, kMaxPlayerSlots> getSlotSnapshots() const;
    NetworkEnvironmentReport getNetworkReport() const;
    std::vector<std::string> getRecentLogs() const;
    uint32_t networkGeneration() const noexcept { return networkGen_.load(std::memory_order_acquire); }

    // Thread-safe GUI actions
    void requestSlotModeSwitch(uint8_t slotIndex, EmulationMode newMode);
    void requestNetworkRebind(const char* reason = "Manual refresh");
    void requestDsuToggle(bool enable);
    void appendLog(const std::string& line);
    void setElevationCallback(std::function<void(ElevationTrigger trigger)> cb);
    void setClipboardReceivedCallback(std::function<void(const std::string& utf8)> cb);
    void setPairingPromptCallback(std::function<void(const PendingPairingInfo& info)> cb);
    void setConfigSyncReceivedCallback(std::function<void(const std::string& utf8Json, uint16_t flags)> cb);
    void setAudioAlertCallback(std::function<void(const std::string& key, int severity, const std::string& msg)> cb);
    int  sendClipboardTextToClients(const std::string& utf8, bool isAutoSync);
    int  sendConfigSyncToClients(const std::string& utf8Json, uint16_t flags);
    bool resolvePendingPairing(bool allow);
    void broadcastProfileHint(const ActiveProfileHintPacket& pkt);
    void releaseAllKeyboardKeys();

    // v2.3–v2.8 GUI subsystem accessors (internally thread-safe)
    ActiveWindowWatcher&     windowWatcher() noexcept { return windowWatcher_; }
    MacroExecutor&           macroExecutor() noexcept { return macroExecutor_; }
    SystemMonitor&           systemMonitor() noexcept { return sysMonitor_; }
    SystemStateMonitor&      systemStateMonitor() noexcept { return sysStateMonitor_; }
    WindowMirrorSession&     windowMirror() noexcept { return windowMirror_; }
    PacketAuthManager&       packetAuth() noexcept { return authMgr_; }
    RacingTelemetryListener& racingTelemetry() noexcept { return racingTel_; }
    AudioBroadcastEngine&    audioBroadcast() noexcept { return audioBroadcast_; }
    AuthorityManager&        authorityManager() noexcept { return authorityMgr_; }
    MediaHandler&            mediaHandler() noexcept { return mediaHandler_; }
    UsbAoaTransport&         usbAoaTransport() noexcept { return usbAoa_; }
    std::vector<UsbDirectAdapterInfo> detectUsbDirectAdapters() const { return UsbDirectTransport::detectUsbDirectAdapters(); }
    NetworkProfiler&         networkProfiler() noexcept { return profiler_; }
    NetworkProfilerSnapshot  getProfilerSnapshot() const;

    // v2.8 / v2.8.1 Desktop UI Authority & Mini-Game helpers (thread-safe!)
    bool requestAuthorityTransferFromPc(uint8_t targetDeviceId);
    bool requestDisconnectPeerFromPc(uint8_t targetDeviceId);
    bool requestStartMiniGameFromPc(uint8_t gameType, uint8_t targetMask = 0);
    bool requestAcceptMiniGameFromPc(uint16_t roundId = 0);
    bool requestDeclineMiniGameFromPc(uint16_t roundId = 0);
    bool requestSubmitPcRpsMove(uint8_t rpsMove);

    // Thread-safe feedback sender passed to ControllerManager (callable from ViGEm threads).
    void sendHapticFeedback(const ClientEndpoint& ep, const HapticFeedbackPacket& pkt);

    uint64_t totalPacketsReceived() const noexcept { return totalPackets_; }

private:
    static constexpr std::size_t kMaxPhysicalUdp = 8;
    static constexpr std::size_t kMaxTcpClients  = 4;
    static constexpr std::size_t kTcpRxBufSize   = 2560; // Fits 0xAA-wrapped 12+1024 B chunk frames with headroom
    static constexpr uint64_t    kRebindDebounceMs = 300;

    struct PendingOutClipChunk {
        ClientEndpoint       ep;
        uint8_t              packetType  = kPacketTypeClipboard; // 0x07 or 0x11
        uint16_t             transferId  = 0;
        uint16_t             chunkIndex  = 0;
        uint8_t              retriesLeft = 4;
        uint64_t             nextSendMs  = 0;
        std::vector<uint8_t> bytes;
    };

    struct PhysicalUdpBinding {
        SOCKET      sock    = INVALID_SOCKET;
        uint32_t    ifIndex = 0;
        std::string ip;
    };

    struct TcpClientConn {
        SOCKET      sock = INVALID_SOCKET;
        uint8_t     rxBuf[kTcpRxBufSize] = {};
        std::size_t rxLen = 0;
    };

    bool initTcpListener(uint16_t port);
    void bindPhysicalUdpSockets();
    void closeAllUdpSockets();
    SOCKET createBoundUdpSocket(uint32_t ipv4NetOrder, uint32_t ifIndex, bool setUnicastIf);

    void drainUdpSocket(SOCKET sock, uint64_t nowMs, uint64_t nowUs);
    void acceptTcpClient();
    void drainTcpClient(TcpClientConn& conn, uint64_t nowMs, uint64_t nowUs);
    void closeTcpClient(TcpClientConn& conn);

    void dispatchPacket(const uint8_t* data,
                        std::size_t len,
                        const ClientEndpoint& ep,
                        uint64_t nowMs,
                        uint64_t nowUs);

    void sendRawToEndpoint(const ClientEndpoint& ep, const void* data, int len);
    void tickOutboundClipboard(uint64_t nowMs);
    void tickSystemMonitor(uint64_t nowMs);
    void tickRacingTelemetry(uint64_t nowMs);
    void tickAudioSlotSync(uint64_t nowMs);
    void applyAuthorityOutcome(const AuthorityManager::ActionOutcome& out, const ClientEndpoint* replyEp);
    void broadcastRosterToAllClients(uint64_t nowMs);
    void onClipboardAckReceived(uint8_t packetType, uint16_t transferId, uint16_t chunkIndex);
    void onUipiInputBlocked() noexcept;
    static bool isEndpointLoopback(const ClientEndpoint& ep) noexcept;
    static std::string endpointIpString(const ClientEndpoint& ep);

    static VOID NETIOAPI_API_ onIpInterfaceChanged(
        PVOID CallerContext,
        PMIB_IPINTERFACE_ROW Row,
        MIB_NOTIFICATION_TYPE NotificationType);

    static uint64_t monotonicMs() noexcept;
    static uint64_t monotonicUs() noexcept;

    ServerConfig      config_      = {};
    bool              wsaInit_     = false;
    SOCKET            wildcardUdp_ = INVALID_SOCKET; // Receives LAN broadcast 255.255.255.255
    SOCKET            tcpListen_   = INVALID_SOCKET;
    std::string       hostName_    = "SFR-PC";
    HANDLE            ifNotifyHandle_ = nullptr;

    std::mutex        sendMtx_;
    std::vector<PhysicalUdpBinding> physicalUdp_;
    std::array<TcpClientConn, kMaxTcpClients> tcpClients_ = {};

    mutable std::mutex       netReportMtx_;
    NetworkEnvironmentReport netReport_ = {};
    std::atomic<uint32_t>    networkGen_{0};
    std::atomic<uint64_t>    pendingRebindAtMs_{0};
    std::atomic<uint64_t>    lastUipiBlockedMs_{0};
    uint64_t                 lastUipiLogMs_ = 0;

    mutable std::mutex      logMtx_;
    std::deque<std::string> recentLogs_;

    std::mutex                                  elevCbMtx_;
    std::function<void(ElevationTrigger trigger)> elevationCb_;
    std::mutex                                  clipCbMtx_;
    std::function<void(const std::string&)>     clipboardRxCb_;
    std::mutex                                  pairCbMtx_;
    std::function<void(const PendingPairingInfo&)> pairingPromptCb_;
    ClientEndpoint                              pendingPairingEp_ = {};
    std::mutex                                  cfgSyncCbMtx_;
    std::function<void(const std::string&, uint16_t)> configSyncRxCb_;
    std::mutex                                  audioAlertCbMtx_;
    std::function<void(const std::string&, int, const std::string&)> audioAlertCb_;

    std::mutex                                  outClipMtx_;
    std::deque<PendingOutClipChunk>             outClipQueue_;
    uint16_t                                    outClipTransferId_ = 0;

    std::atomic<bool>                           dsuEnabledRuntime_{false};
    std::atomic<int8_t>                         pendingDsuToggle_{0}; // 0=none, 1=enable, -1=disable

    ControllerManager       controllerMgr_;
    MouseHandler            mouseHandler_;
    KeyboardHandler         keyboardHandler_;
    MediaHandler            mediaHandler_;
    ClipboardReassembler    clipReassembler_;
    ConfigSyncReassembler   configSyncReasm_;
    DsuServer               dsuServer_;
    SystemMonitor           sysMonitor_;
    SystemStateMonitor      sysStateMonitor_;
    WindowMirrorSession     windowMirror_;
    ActiveWindowWatcher     windowWatcher_;
    MacroExecutor           macroExecutor_;
    PacketAuthManager       authMgr_;
    RacingTelemetryListener racingTel_;
    AudioBroadcastEngine    audioBroadcast_;
    AuthorityManager        authorityMgr_;
    UsbAoaTransport         usbAoa_;
    std::mutex              aoaRxMtx_;
    uint8_t                 aoaRxBuf_[kTcpRxBufSize] = {};
    std::size_t             aoaRxLen_ = 0;
    NetworkProfiler         profiler_;
    uint64_t                lastAudioSyncMs_ = 0;
    uint64_t                lastRosterBroadcastMs_ = 0;

    uint64_t          lastTelemetryEmitMs_ = 0;
    uint16_t          telemetryEmitSeq_    = 0;
    uint16_t          specsEmitSeq_        = 0;
    uint64_t          lastSpecsCheckMs_    = 0;
    std::string       lastSpecsActiveApp_;
    std::array<uint8_t, kMaxPlayerSlots> specsSentClientIds_ = {};
    uint64_t          totalPackets_        = 0;
};

} // namespace apexpad

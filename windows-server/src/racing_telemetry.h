#pragma once

#include "protocol.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <winsock2.h>
#include <ws2tcpip.h>

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <mutex>

namespace apexpad {

enum class RacingTelemetrySource : uint8_t {
    F1Udp       = 0, // EA / Codemasters F1 2021–2026+ (default port 20777)
    ForzaDataOut = 1 // Forza Motorsport / Horizon Sled+Dash (default port 5300)
};

struct RacingTelemetryConfig {
    bool                  enabled   = true;
    RacingTelemetrySource source    = RacingTelemetrySource::F1Udp;
    uint16_t              f1Port    = kDefaultF1UdpPort; // 20777
    uint16_t              forzaPort = kDefaultForzaPort; // 5300
};

// ============================================================================
// Lightweight Non-Blocking UDP Listener for F1 & Forza Racing Telemetry (v2.5 Part 2)
//  - Binds its UDP socket ONLY while >=1 phone is actively in F1 Steering Mode
//    and Racing Telemetry is enabled (0% CPU / 0 open ports when inactive!).
//  - Safe bounds-checked binary parsing for F1 2021–2026+ (IDs 6 & 7) and
//    Forza Motorsport / Horizon Data Out (Sled 232B & Dash 311+B).
//  - Rate-limits client emission to ~30 Hz (or immediate on gear / DRS / shift edge).
// ============================================================================
class RacingTelemetryListener {
public:
    RacingTelemetryListener() = default;
    ~RacingTelemetryListener();

    RacingTelemetryListener(const RacingTelemetryListener&) = delete;
    RacingTelemetryListener& operator=(const RacingTelemetryListener&) = delete;

    void setConfig(const RacingTelemetryConfig& cfg);
    RacingTelemetryConfig getConfig() const;

    // Called from NetworkServer loop: binds/unbinds socket lazily based on active F1 clients.
    void syncActiveState(bool hasRacingSubscribers);

    // Polls non-blocking UDP socket, updates internal telemetry state, and fills `outPkt`
    // whenever a ~30Hz or significant edge-change update should be sent to clients.
    bool pollAndBuildPacket(uint64_t nowMs, RacingTelemetryPacket& outPkt);

    bool isListening() const noexcept { return sock_ != INVALID_SOCKET; }
    bool isReceivingGameData(uint64_t nowMs) const noexcept;

    // Pure bounds-checked parsers exposed directly for --self-test verification!
    struct ParsedTelemetryState {
        bool     valid              = false;
        uint16_t speedKmh           = 0;
        int8_t   gear               = 0;
        uint8_t  revLightsPct       = 0;
        uint16_t rpm                = 0;
        uint16_t maxRpm             = 12000;
        uint8_t  kerbIntensity      = 0;
        uint8_t  wheelLockIntensity = 0;
        bool     drsActive          = false;
        bool     drsAvailable       = false;
        bool     pitLimiter         = false;
    };

    static bool parseF1UdpPacket(const uint8_t* data, std::size_t len, ParsedTelemetryState& state) noexcept;
    static bool parseForzaUdpPacket(const uint8_t* data, std::size_t len, ParsedTelemetryState& state) noexcept;

private:
    bool openSocket(uint16_t port);
    void closeSocket();

    mutable std::mutex    cfgMtx_;
    RacingTelemetryConfig config_ = {};
    bool                  configDirty_ = false;

    SOCKET                sock_        = INVALID_SOCKET;
    uint16_t              boundPort_   = 0;
    ParsedTelemetryState  state_       = {};
    uint64_t              lastRxMs_    = 0;
    uint64_t              lastEmitMs_  = 0;
    uint16_t              emitSeq_     = 0;
    int8_t                lastGear_    = -2;
    uint8_t               lastFlags_   = 0;
    bool                  sentInactive_= true;
};

} // namespace apexpad

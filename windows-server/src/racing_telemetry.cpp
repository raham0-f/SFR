#include "racing_telemetry.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace apexpad {

namespace {

inline uint16_t readU16Le(const uint8_t* p) noexcept {
    uint16_t v = 0;
    std::memcpy(&v, p, sizeof(v));
    return v;
}

inline int32_t readI32Le(const uint8_t* p) noexcept {
    int32_t v = 0;
    std::memcpy(&v, p, sizeof(v));
    return v;
}

inline float readF32Le(const uint8_t* p) noexcept {
    float v = 0.0f;
    std::memcpy(&v, p, sizeof(v));
    return std::isfinite(v) ? v : 0.0f;
}

inline uint8_t clampU8(float v) noexcept {
    if (!std::isfinite(v) || v <= 0.0f) return 0;
    if (v >= 255.0f) return 255;
    return static_cast<uint8_t>(v + 0.5f);
}

// Surface type kerb/rumble heuristic for Codemasters/EA F1 series:
// 1 = Rumble strip, 2 = Concrete/kerb edge, 3 = Rock/gravel, 4 = Gravel, 5 = Mud, 6 = Sand, 7 = Grass
inline uint8_t f1SurfaceToKerbIntensity(uint8_t surfaceType) noexcept {
    switch (surfaceType) {
        case 1:  return 210; // Rumble strip (primary kerb)
        case 2:  return 110; // Concrete edge
        case 3:
        case 4:
        case 5:
        case 6:  return 175; // Gravel / sand / rough off-track
        case 7:  return 135; // Grass
        default: return 0;   // Tarmac (0) or unknown
    }
}

} // namespace

RacingTelemetryListener::~RacingTelemetryListener() {
    closeSocket();
}

void RacingTelemetryListener::setConfig(const RacingTelemetryConfig& cfg) {
    std::lock_guard<std::mutex> lock(cfgMtx_);
    config_      = cfg;
    configDirty_ = true;
}

RacingTelemetryConfig RacingTelemetryListener::getConfig() const {
    std::lock_guard<std::mutex> lock(cfgMtx_);
    return config_;
}

bool RacingTelemetryListener::openSocket(uint16_t port) {
    closeSocket();
    if (port < 1024) return false;

    SOCKET s = WSASocketW(AF_INET, SOCK_DGRAM, IPPROTO_UDP, nullptr, 0,
                          WSA_FLAG_OVERLAPPED | WSA_FLAG_NO_HANDLE_INHERIT);
    if (s == INVALID_SOCKET) return false;
    SetHandleInformation(reinterpret_cast<HANDLE>(s), HANDLE_FLAG_INHERIT, 0);

    BOOL reuse = TRUE;
    setsockopt(s, SOL_SOCKET, SO_REUSEADDR, reinterpret_cast<const char*>(&reuse), sizeof(reuse));
    u_long nonBlocking = 1;
    ioctlsocket(s, FIONBIO, &nonBlocking);

    sockaddr_in addr = {};
    addr.sin_family      = AF_INET;
    addr.sin_port        = htons(port);
    addr.sin_addr.s_addr = htonl(INADDR_ANY);
    if (bind(s, reinterpret_cast<const sockaddr*>(&addr), sizeof(addr)) == SOCKET_ERROR) {
        closesocket(s);
        return false;
    }

    sock_      = s;
    boundPort_ = port;
    state_     = {};
    lastRxMs_  = 0;
    return true;
}

void RacingTelemetryListener::closeSocket() {
    if (sock_ != INVALID_SOCKET) {
        closesocket(sock_);
        sock_      = INVALID_SOCKET;
        boundPort_ = 0;
    }
    state_    = {};
    lastRxMs_ = 0;
}

void RacingTelemetryListener::syncActiveState(bool hasRacingSubscribers) {
    RacingTelemetryConfig cfg;
    bool dirty = false;
    {
        std::lock_guard<std::mutex> lock(cfgMtx_);
        cfg          = config_;
        dirty        = configDirty_;
        configDirty_ = false;
    }

    if (!hasRacingSubscribers || !cfg.enabled) {
        if (sock_ != INVALID_SOCKET) closeSocket();
        return;
    }

    const uint16_t targetPort = (cfg.source == RacingTelemetrySource::ForzaDataOut)
                                    ? cfg.forzaPort
                                    : cfg.f1Port;
    if (sock_ == INVALID_SOCKET || dirty || boundPort_ != targetPort) {
        (void)openSocket(targetPort);
    }
}

bool RacingTelemetryListener::isReceivingGameData(uint64_t nowMs) const noexcept {
    return lastRxMs_ != 0 && (nowMs - lastRxMs_) < 2000ULL;
}

bool RacingTelemetryListener::parseF1UdpPacket(const uint8_t* data,
                                               std::size_t len,
                                               ParsedTelemetryState& state) noexcept {
    // Minimum F1 2021 header is 24 bytes; F1 2023–2026+ header is 29 bytes.
    if (!data || len < 24) return false;

    const uint16_t format = readU16Le(data + 0);
    if (format < 2020 || format > 2035) return false;

    const bool isModernHeader = (format >= 2023);
    const std::size_t headerSize = isModernHeader ? 29 : 24;
    if (len < headerSize) return false;

    // Header layout:
    //  2020-2022 (24B): format(0..1), gameMajor(2), gameMinor(3), pktVer(4), packetId(5),
    //                   sessionUid(6..13), sessionTime(14..17), frameId(18..21), playerCarIdx(22), secIdx(23)
    //  2023-2026 (29B): format(0..1), gameYear(2), gameMajor(3), gameMinor(4), pktVer(5), packetId(6),
    //                   sessionUid(7..14), sessionTime(15..18), frameId(19..22), overallFrame(23..26),
    //                   playerCarIdx(27), secIdx(28)
    const uint8_t packetId     = isModernHeader ? data[6]  : data[5];
    const uint8_t playerCarIdx = isModernHeader ? data[27] : data[22];
    if (playerCarIdx >= 22) return false;

    if (packetId == 6) {
        // PacketCarTelemetryData: 22 cars * CarTelemetryData (60 bytes each across F1 2021-2026+)
        // Within CarTelemetryData:
        //  0: uint16 m_speed
        //  2: float  m_throttle
        //  6: float  m_steer
        // 10: float  m_brake
        // 14: uint8  m_clutch
        // 15: int8   m_gear (-1=R, 0=N, 1..8)
        // 16: uint16 m_engineRPM
        // 18: uint8  m_drs (0=off, 1=on)
        // 19: uint8  m_revLightsPercent (0..100)
        // 56..59: uint8 m_surfaceType[4] (RL, RR, FL, FR)
        constexpr std::size_t kCarTelStride = 60;
        const std::size_t base = headerSize + static_cast<std::size_t>(playerCarIdx) * kCarTelStride;
        if (base + kCarTelStride > len) return false;

        const uint16_t speed   = readU16Le(data + base + 0);
        const float    brake   = readF32Le(data + base + 10);
        const int8_t   gear    = static_cast<int8_t>(data[base + 15]);
        const uint16_t rpm     = readU16Le(data + base + 16);
        const uint8_t  drs     = data[base + 18];
        uint8_t revPct         = data[base + 19];
        if (revPct > 100) revPct = 100;

        // If game didn't populate revLightsPercent but rpm & maxRpm exist, derive smoothly
        if (revPct == 0 && rpm > 0 && state.maxRpm > 1000) {
            const float ratio = static_cast<float>(rpm) / static_cast<float>(state.maxRpm);
            revPct = static_cast<uint8_t>(std::clamp(ratio * 100.0f, 0.0f, 100.0f));
        }

        uint8_t maxKerb = 0;
        for (int w = 0; w < 4; ++w) {
            maxKerb = std::max(maxKerb, f1SurfaceToKerbIntensity(data[base + 56 + w]));
        }
        // Scale kerb vibration down at crawling speeds (<15 km/h) so parked car on kerb doesn't buzz
        if (speed < 15) {
            maxKerb = static_cast<uint8_t>((static_cast<uint32_t>(maxKerb) * speed) / 15u);
        }

        // Front wheel lockup heuristic during heavy threshold braking at speed
        uint8_t lockIntensity = 0;
        if (brake > 0.72f && speed > 45) {
            const float excess = (brake - 0.72f) / 0.28f;
            const float speedScale = std::min(1.0f, static_cast<float>(speed) / 140.0f);
            lockIntensity = clampU8(excess * speedScale * 235.0f);
        }

        state.valid              = true;
        state.speedKmh           = speed;
        state.gear               = std::clamp<int8_t>(gear, -1, 8);
        state.revLightsPct       = revPct;
        state.rpm                = rpm;
        state.drsActive          = (drs != 0);
        state.kerbIntensity      = maxKerb;
        state.wheelLockIntensity = lockIntensity;
        return true;
    }

    if (packetId == 7) {
        // PacketCarStatusData: stride varies across years (2021-2022 = 47B, 2023-2026 = 55B)
        const std::size_t avail = len - headerSize;
        const std::size_t stride = avail / 22;
        if (stride < 40) return false;
        const std::size_t base = headerSize + static_cast<std::size_t>(playerCarIdx) * stride;
        if (base + 24 > len) return false;

        // Stable offsets across F1 2021-2026 CarStatusData:
        //  4: uint8  m_pitLimiterStatus
        // 14: uint16 m_maxRPM
        // 18: uint8  m_drsAllowed (0=not allowed, 1=allowed)
        state.pitLimiter   = (data[base + 4] != 0);
        const uint16_t mRpm = readU16Le(data + base + 14);
        if (mRpm >= 4000 && mRpm <= 22000) state.maxRpm = mRpm;
        state.drsAvailable = (data[base + 18] == 1);
        return true;
    }

    return false;
}

bool RacingTelemetryListener::parseForzaUdpPacket(const uint8_t* data,
                                                  std::size_t len,
                                                  ParsedTelemetryState& state) noexcept {
    // Forza Data Out: Sled format = 232 bytes, Car Dash format = 311 bytes (Horizon = 323/324 bytes)
    if (!data || len < 232) return false;

    const int32_t isRaceOn = readI32Le(data + 0);
    if (isRaceOn == 0) {
        state.valid              = false;
        state.kerbIntensity      = 0;
        state.wheelLockIntensity = 0;
        return false;
    }

    const float maxRpmF = readF32Le(data + 8);
    const float curRpmF = readF32Le(data + 16);
    const uint16_t maxRpm = (maxRpmF >= 1000.0f && maxRpmF <= 25000.0f)
                                ? static_cast<uint16_t>(maxRpmF)
                                : 8000u;
    const uint16_t curRpm = (curRpmF >= 0.0f && curRpmF <= 25000.0f)
                                ? static_cast<uint16_t>(curRpmF)
                                : 0u;
    const uint8_t revPct = static_cast<uint8_t>(
        std::clamp((static_cast<float>(curRpm) / static_cast<float>(maxRpm)) * 100.0f, 0.0f, 100.0f));

    // Tire normalized slip ratios (FL, FR, RL, RR) at offsets 84, 88, 92, 96 (|slip| > 1.0 = sliding/locked)
    const float slipFL = std::fabs(readF32Le(data + 84));
    const float slipFR = std::fabs(readF32Le(data + 88));
    const float maxFrontSlip = std::max(slipFL, slipFR);

    // Surface rumble (FL, FR, RL, RR) at offsets 148, 152, 156, 160 (0.0..1.0+)
    float maxRumble = 0.0f;
    for (int i = 0; i < 4; ++i) {
        maxRumble = std::max(maxRumble, std::fabs(readF32Le(data + 148 + i * 4)));
    }

    uint16_t speedKmh = state.speedKmh;
    int8_t   gear     = state.gear;
    uint8_t  brakeU8  = 0;

    if (len >= 311) {
        // Car Dash section starts at offset 232 (FM7/FM8 = 311B) or 244 (FH4/FH5 has 12B pad -> 323B)
        const std::size_t dashBase = (len >= 323) ? 244 : 232;
        if (dashBase + 76 <= len) {
            const float speedMs = readF32Le(data + dashBase + 12); // Speed m/s
            speedKmh = static_cast<uint16_t>(std::clamp(speedMs * 3.6f, 0.0f, 600.0f));
            brakeU8  = data[dashBase + 72];                        // Brake 0..255
            const uint8_t rawGear = data[dashBase + 75];           // 0 = Reverse, 1..10 = Forward
            if (rawGear == 0) gear = -1;
            else gear = static_cast<int8_t>(std::min<uint8_t>(rawGear, 8));
        }
    } else {
        // Sled-only fallback: derive speed from velocity vector (offsets 32, 36, 40)
        const float vx = readF32Le(data + 32);
        const float vy = readF32Le(data + 36);
        const float vz = readF32Le(data + 40);
        const float speedMs = std::sqrt(vx * vx + vy * vy + vz * vz);
        speedKmh = static_cast<uint16_t>(std::clamp(speedMs * 3.6f, 0.0f, 600.0f));
        gear = (speedKmh > 2) ? 1 : 0;
    }

    uint8_t lockIntensity = 0;
    if (brakeU8 > 90 && maxFrontSlip > 0.85f && speedKmh > 25) {
        lockIntensity = clampU8((maxFrontSlip - 0.85f) * 240.0f);
    }

    state.valid              = true;
    state.speedKmh           = speedKmh;
    state.gear               = gear;
    state.revLightsPct       = revPct;
    state.rpm                = curRpm;
    state.maxRpm             = maxRpm;
    state.kerbIntensity      = clampU8(maxRumble * 255.0f);
    state.wheelLockIntensity = lockIntensity;
    state.drsActive          = false;
    state.drsAvailable       = false;
    state.pitLimiter         = false;
    return true;
}

bool RacingTelemetryListener::pollAndBuildPacket(uint64_t nowMs, RacingTelemetryPacket& outPkt) {
    if (sock_ == INVALID_SOCKET) return false;

    RacingTelemetrySource src;
    {
        std::lock_guard<std::mutex> lock(cfgMtx_);
        src = config_.source;
    }

    uint8_t buf[2048];
    bool updated = false;
    for (int i = 0; i < 32; ++i) {
        const int n = recvfrom(sock_, reinterpret_cast<char*>(buf), sizeof(buf), 0, nullptr, nullptr);
        if (n <= 0) break;
        const bool ok = (src == RacingTelemetrySource::ForzaDataOut)
                            ? parseForzaUdpPacket(buf, static_cast<std::size_t>(n), state_)
                            : parseF1UdpPacket(buf, static_cast<std::size_t>(n), state_);
        if (ok) {
            lastRxMs_     = nowMs;
            updated       = true;
            sentInactive_ = false;
        }
    }

    // If game telemetry stopped for >2s, emit ONE clean inactive packet so Android auto-hides the HUD!
    if (!isReceivingGameData(nowMs)) {
        if (!sentInactive_) {
            sentInactive_ = true;
            outPkt = {};
            outPkt.packet_type  = kPacketTypeRacingTel;
            outPkt.seq_num      = ++emitSeq_;
            outPkt.timestamp_ms = static_cast<uint32_t>(nowMs & 0xFFFFFFFFu);
            return true;
        }
        return false;
    }

    if (!state_.valid) return false;

    uint8_t flags = kRacingFlagTelemetryActive;
    if (state_.drsActive)    flags |= kRacingFlagDrsActive;
    if (state_.drsAvailable) flags |= kRacingFlagDrsAvailable;
    if (state_.revLightsPct >= 94) flags |= kRacingFlagShiftPoint;
    if (state_.pitLimiter)   flags |= kRacingFlagPitLimiter;

    const bool urgentEdge = (state_.gear != lastGear_) ||
                            ((flags & (kRacingFlagShiftPoint | kRacingFlagDrsActive)) !=
                             (lastFlags_ & (kRacingFlagShiftPoint | kRacingFlagDrsActive)));
    if (!urgentEdge && !updated) return false;
    if (!urgentEdge && (nowMs - lastEmitMs_) < 33ULL) return false; // ~30 Hz rate limit!

    lastEmitMs_ = nowMs;
    lastGear_   = state_.gear;
    lastFlags_  = flags;

    outPkt = {};
    outPkt.packet_type          = kPacketTypeRacingTel;
    outPkt.client_id            = 0;
    outPkt.seq_num              = ++emitSeq_;
    outPkt.speed_kmh            = state_.speedKmh;
    outPkt.gear                 = state_.gear;
    outPkt.rev_lights_pct       = state_.revLightsPct;
    outPkt.rpm                  = state_.rpm;
    outPkt.max_rpm              = state_.maxRpm;
    outPkt.kerb_intensity       = state_.kerbIntensity;
    outPkt.wheel_lock_intensity = state_.wheelLockIntensity;
    outPkt.flags                = flags;
    outPkt.timestamp_ms         = static_cast<uint32_t>(nowMs & 0xFFFFFFFFu);
    return true;
}

} // namespace apexpad

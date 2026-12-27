#include "dsu_server.h"

#include <ws2tcpip.h>
#include <algorithm>
#include <cstring>

namespace apexpad {

namespace {

constexpr uint16_t kDsuProtocolVersion = 1001;
constexpr uint32_t kDsuMsgVersion      = 0x00100000u;
constexpr uint32_t kDsuMsgListPorts    = 0x00100001u;
constexpr uint32_t kDsuMsgPadData      = 0x00100002u;

#pragma pack(push, 1)
struct DsuHeader {
    char     magic[4];      // "DSUS" (server) or "DSUC" (client)
    uint16_t version;       // 1001
    uint16_t payloadLength; // bytes following header (including msgType, excluding 16-byte header)
    uint32_t crc32;         // IEEE 802.3 CRC32 of entire packet with crc32 field zeroed
    uint32_t senderId;
    uint32_t msgType;
};

struct DsuSlotInfoHeader {
    uint8_t slot;
    uint8_t state;      // 0 = disconnected, 2 = connected
    uint8_t model;      // 2 = full gyro (DS4)
    uint8_t connection; // 1 = USB
    uint8_t mac[6];
    uint8_t battery;    // 0x05 = Full
};

struct DsuVersionReply {
    DsuHeader hdr;
    uint16_t  maxProtocolVersion;
};

struct DsuSlotInfoReply {
    DsuHeader         hdr;
    DsuSlotInfoHeader info;
    uint8_t           zeroTerminator;
};

struct DsuPadDataReply {
    DsuHeader         hdr;
    DsuSlotInfoHeader info;
    uint8_t           connected;
    uint32_t          packetNumber;
    uint8_t           buttons1; // Share, L3, R3, Options, Dpad U/R/D/L
    uint8_t           buttons2; // L2(dig), R2(dig), L1, R1, Triangle, Circle, Cross, Square
    uint8_t           psButton;
    uint8_t           touchButton;
    uint8_t           lx;       // 0..255 (128 center)
    uint8_t           ly;       // 0..255 (128 center, 255 = up in DSU)
    uint8_t           rx;       // 0..255
    uint8_t           ry;       // 0..255
    uint8_t           analogDpadLeft;
    uint8_t           analogDpadDown;
    uint8_t           analogDpadRight;
    uint8_t           analogDpadUp;
    uint8_t           analogSquare;
    uint8_t           analogCross;
    uint8_t           analogCircle;
    uint8_t           analogTriangle;
    uint8_t           analogR1;
    uint8_t           analogL1;
    uint8_t           analogR2;
    uint8_t           analogL2;
    uint8_t           touch1[6];
    uint8_t           touch2[6];
    uint64_t          motionTimestampUs;
    float             accelX;   // in g
    float             accelY;   // in g
    float             accelZ;   // in g
    float             gyroPitch; // deg/s
    float             gyroYaw;   // deg/s
    float             gyroRoll;  // deg/s
};
#pragma pack(pop)

static_assert(sizeof(DsuHeader) == 20, "DsuHeader must be 20 bytes");
static_assert(sizeof(DsuPadDataReply) == 100, "DsuPadDataReply must be 100 bytes");

uint8_t axis16ToU8(int16_t v) noexcept {
    return static_cast<uint8_t>((static_cast<int32_t>(v) + 32768) >> 8);
}

bool sameEndpoint(const sockaddr_in& a, const sockaddr_in& b) noexcept {
    return a.sin_addr.s_addr == b.sin_addr.s_addr && a.sin_port == b.sin_port;
}

} // namespace

DsuServer::~DsuServer() {
    stop();
}

bool DsuServer::start(uint16_t port, bool bindLoopbackOnly) {
    stop();

    sock_ = WSASocketW(AF_INET, SOCK_DGRAM, IPPROTO_UDP, nullptr, 0,
                       WSA_FLAG_OVERLAPPED | WSA_FLAG_NO_HANDLE_INHERIT);
    if (sock_ == INVALID_SOCKET) return false;
    SetHandleInformation(reinterpret_cast<HANDLE>(sock_), HANDLE_FLAG_INHERIT, 0);

    u_long nonBlocking = 1;
    ioctlsocket(sock_, FIONBIO, &nonBlocking);

    // Disable Windows UDP SIO_UDP_CONNRESET (10054) ICMP port-unreachable errors
    BOOL newBehavior = FALSE;
    DWORD bytesReturned = 0;
    WSAIoctl(sock_, _WSAIOW(IOC_VENDOR, 12), &newBehavior, sizeof(newBehavior),
             nullptr, 0, &bytesReturned, nullptr, nullptr);

    sockaddr_in addr = {};
    addr.sin_family      = AF_INET;
    addr.sin_port        = htons(port);
    addr.sin_addr.s_addr = bindLoopbackOnly ? htonl(INADDR_LOOPBACK) : htonl(INADDR_ANY);

    if (bind(sock_, reinterpret_cast<const sockaddr*>(&addr), sizeof(addr)) == SOCKET_ERROR) {
        closesocket(sock_);
        sock_ = INVALID_SOCKET;
        return false;
    }

    boundPort_ = port;
    return true;
}

uint32_t DsuServer::activeSubscriberCount() const noexcept {
    uint32_t c = 0;
    for (const auto& sub : subscribers_) {
        if (sub.active) ++c;
    }
    return c;
}

void DsuServer::stop() {
    if (sock_ != INVALID_SOCKET) {
        closesocket(sock_);
        sock_ = INVALID_SOCKET;
    }
    for (auto& sub : subscribers_) sub.active = false;
}

void DsuServer::pollRequests(uint64_t nowMs) {
    if (sock_ == INVALID_SOCKET) return;

    uint8_t buf[256];
    for (int i = 0; i < 32; ++i) {
        sockaddr_in from = {};
        int fromLen = sizeof(from);
        int n = recvfrom(sock_, reinterpret_cast<char*>(buf), sizeof(buf), 0,
                         reinterpret_cast<sockaddr*>(&from), &fromLen);
        if (n <= 0) break;
        handleIncomingDatagram(buf, n, from, nowMs);
    }

    // Expire silent subscribers
    for (auto& sub : subscribers_) {
        if (sub.active && (nowMs - sub.lastSeenMs) > kSubscriberTimeoutMs) {
            sub.active = false;
        }
    }
}

void DsuServer::setSlotConnected(uint8_t slotIndex, bool connected) {
    if (slotIndex >= kMaxPlayerSlots) return;
    slots_[slotIndex].connected = connected;
    if (!connected) {
        slots_[slotIndex].lastPkt = {};
    }
}

void DsuServer::publishSlotState(uint8_t slotIndex, const ControllerStatePacket& pkt, uint64_t nowUs) {
    if (slotIndex >= kMaxPlayerSlots) return;

    auto& st = slots_[slotIndex];
    st.connected     = true;
    st.lastPkt       = pkt;
    st.lastMotionUs  = nowUs;
    st.packetCounter++;

    if (sock_ == INVALID_SOCKET) return;

    const uint8_t maskBit = static_cast<uint8_t>(1u << slotIndex);
    for (const auto& sub : subscribers_) {
        if (sub.active && (sub.slotMask & maskBit) != 0) {
            sendSlotDataPacket(sub.addr, slotIndex);
        }
    }
}

void DsuServer::handleIncomingDatagram(const uint8_t* data, int len, const sockaddr_in& from, uint64_t nowMs) {
    if (len < static_cast<int>(sizeof(DsuHeader))) return;
    if (std::memcmp(data, "DSUC", 4) != 0) return;

    DsuHeader hdr = {};
    std::memcpy(&hdr, data, sizeof(DsuHeader));

    switch (hdr.msgType) {
        case kDsuMsgVersion: {
            sendVersionReply(from);
            break;
        }
        case kDsuMsgListPorts: {
            if (len < static_cast<int>(sizeof(DsuHeader) + 4)) return;
            uint32_t requestedCount = 0;
            std::memcpy(&requestedCount, data + sizeof(DsuHeader), sizeof(uint32_t));
            requestedCount = std::min<uint32_t>(requestedCount, kMaxPlayerSlots);
            for (uint32_t i = 0; i < requestedCount; ++i) {
                if (static_cast<int>(sizeof(DsuHeader) + 4 + i) >= len) break;
                uint8_t slotIdx = data[sizeof(DsuHeader) + 4 + i];
                if (slotIdx < kMaxPlayerSlots) {
                    sendSlotInfoReply(from, slotIdx);
                }
            }
            break;
        }
        case kDsuMsgPadData: {
            if (len < static_cast<int>(sizeof(DsuHeader) + 8)) return;
            uint8_t regFlags = data[sizeof(DsuHeader)];
            uint8_t slotIdx  = data[sizeof(DsuHeader) + 1];
            registerSubscriber(from, regFlags, slotIdx, nowMs);
            break;
        }
        default:
            break;
    }
}

void DsuServer::registerSubscriber(const sockaddr_in& from, uint8_t flags, uint8_t slotIndex, uint64_t nowMs) {
    uint8_t mask = 0x0F;
    if ((flags & 0x01u) != 0 && slotIndex < kMaxPlayerSlots) {
        mask = static_cast<uint8_t>(1u << slotIndex);
    }

    Subscriber* target = nullptr;
    for (auto& sub : subscribers_) {
        if (sub.active && sameEndpoint(sub.addr, from)) {
            target = &sub;
            break;
        }
    }
    if (!target) {
        for (auto& sub : subscribers_) {
            if (!sub.active) {
                target = &sub;
                break;
            }
        }
    }
    if (!target) {
        // Evict oldest subscriber
        target = &subscribers_[0];
        for (auto& sub : subscribers_) {
            if (sub.lastSeenMs < target->lastSeenMs) target = &sub;
        }
    }

    target->active     = true;
    target->addr       = from;
    target->slotMask   = (flags == 0) ? 0x0Fu : static_cast<uint8_t>(target->slotMask | mask);
    target->lastSeenMs = nowMs;
}

void DsuServer::sendVersionReply(const sockaddr_in& to) {
    DsuVersionReply pkt = {};
    std::memcpy(pkt.hdr.magic, "DSUS", 4);
    pkt.hdr.version            = kDsuProtocolVersion;
    pkt.hdr.payloadLength      = static_cast<uint16_t>(sizeof(DsuVersionReply) - 16);
    pkt.hdr.senderId           = serverId_;
    pkt.hdr.msgType            = kDsuMsgVersion;
    pkt.maxProtocolVersion     = kDsuProtocolVersion;
    pkt.hdr.crc32              = crc32(reinterpret_cast<const uint8_t*>(&pkt), sizeof(pkt));

    sendto(sock_, reinterpret_cast<const char*>(&pkt), sizeof(pkt), 0,
           reinterpret_cast<const sockaddr*>(&to), sizeof(to));
}

void DsuServer::sendSlotInfoReply(const sockaddr_in& to, uint8_t slotIndex) {
    if (slotIndex >= kMaxPlayerSlots) return;
    DsuSlotInfoReply pkt = {};
    std::memcpy(pkt.hdr.magic, "DSUS", 4);
    pkt.hdr.version       = kDsuProtocolVersion;
    pkt.hdr.payloadLength = static_cast<uint16_t>(sizeof(DsuSlotInfoReply) - 16);
    pkt.hdr.senderId      = serverId_;
    pkt.hdr.msgType       = kDsuMsgListPorts;

    pkt.info.slot         = slotIndex;
    pkt.info.state        = slots_[slotIndex].connected ? 2 : 0;
    pkt.info.model        = 2; // full gyro
    pkt.info.connection   = 1; // USB
    fillSlotMac(slotIndex, pkt.info.mac);
    pkt.info.battery      = 0x05; // Full

    pkt.hdr.crc32 = crc32(reinterpret_cast<const uint8_t*>(&pkt), sizeof(pkt));
    sendto(sock_, reinterpret_cast<const char*>(&pkt), sizeof(pkt), 0,
           reinterpret_cast<const sockaddr*>(&to), sizeof(to));
}

void DsuServer::sendSlotDataPacket(const sockaddr_in& to, uint8_t slotIndex) {
    const auto& st  = slots_[slotIndex];
    const auto& src = st.lastPkt;
    const uint16_t bm = src.buttons_bitmask;

    DsuPadDataReply pkt = {};
    std::memcpy(pkt.hdr.magic, "DSUS", 4);
    pkt.hdr.version       = kDsuProtocolVersion;
    pkt.hdr.payloadLength = static_cast<uint16_t>(sizeof(DsuPadDataReply) - 16);
    pkt.hdr.senderId      = serverId_;
    pkt.hdr.msgType       = kDsuMsgPadData;

    pkt.info.slot         = slotIndex;
    pkt.info.state        = st.connected ? 2 : 0;
    pkt.info.model        = 2;
    pkt.info.connection   = 1;
    fillSlotMac(slotIndex, pkt.info.mac);
    pkt.info.battery      = 0x05;

    pkt.connected         = st.connected ? 1 : 0;
    pkt.packetNumber      = st.packetCounter;

    // DSU buttons1: Share(0), L3(1), R3(2), Options(3), Up(4), Right(5), Down(6), Left(7)
    if (bm & kBtnCreate)    pkt.buttons1 |= (1u << 0);
    if (bm & kBtnL3)        pkt.buttons1 |= (1u << 1);
    if (bm & kBtnR3)        pkt.buttons1 |= (1u << 2);
    if (bm & kBtnOptions)   pkt.buttons1 |= (1u << 3);
    if (bm & kBtnDpadUp)    pkt.buttons1 |= (1u << 4);
    if (bm & kBtnDpadRight) pkt.buttons1 |= (1u << 5);
    if (bm & kBtnDpadDown)  pkt.buttons1 |= (1u << 6);
    if (bm & kBtnDpadLeft)  pkt.buttons1 |= (1u << 7);

    // DSU buttons2: L2(0), R2(1), L1(2), R1(3), Triangle(4), Circle(5), Cross(6), Square(7)
    if (src.l2 >= 16)       pkt.buttons2 |= (1u << 0);
    if (src.r2 >= 16)       pkt.buttons2 |= (1u << 1);
    if (bm & kBtnL1)        pkt.buttons2 |= (1u << 2);
    if (bm & kBtnR1)        pkt.buttons2 |= (1u << 3);
    if (bm & kBtnTriangle)  pkt.buttons2 |= (1u << 4);
    if (bm & kBtnCircle)    pkt.buttons2 |= (1u << 5);
    if (bm & kBtnCross)     pkt.buttons2 |= (1u << 6);
    if (bm & kBtnSquare)    pkt.buttons2 |= (1u << 7);

    pkt.psButton    = (bm & kBtnPs) ? 1 : 0;
    pkt.touchButton = (bm & kBtnTouchpad) ? 1 : 0;

    pkt.lx = axis16ToU8(src.lx);
    pkt.ly = axis16ToU8(src.ly);
    pkt.rx = axis16ToU8(src.rx);
    pkt.ry = axis16ToU8(src.ry);

    pkt.analogDpadLeft  = (bm & kBtnDpadLeft)  ? 255 : 0;
    pkt.analogDpadDown  = (bm & kBtnDpadDown)  ? 255 : 0;
    pkt.analogDpadRight = (bm & kBtnDpadRight) ? 255 : 0;
    pkt.analogDpadUp    = (bm & kBtnDpadUp)    ? 255 : 0;
    pkt.analogSquare    = (bm & kBtnSquare)    ? 255 : 0;
    pkt.analogCross     = (bm & kBtnCross)     ? 255 : 0;
    pkt.analogCircle    = (bm & kBtnCircle)    ? 255 : 0;
    pkt.analogTriangle  = (bm & kBtnTriangle)  ? 255 : 0;
    pkt.analogR1        = (bm & kBtnR1)        ? 255 : 0;
    pkt.analogL1        = (bm & kBtnL1)        ? 255 : 0;
    pkt.analogR2        = src.r2;
    pkt.analogL2        = src.l2;

    pkt.motionTimestampUs = st.lastMotionUs;
    pkt.accelX    = static_cast<float>(src.accel_x) / kAccelScaleLsbPerG;
    pkt.accelY    = static_cast<float>(src.accel_y) / kAccelScaleLsbPerG;
    pkt.accelZ    = static_cast<float>(src.accel_z) / kAccelScaleLsbPerG;
    pkt.gyroPitch = static_cast<float>(src.gyro_x)  / kGyroScaleLsbPerDps;
    pkt.gyroYaw   = static_cast<float>(src.gyro_y)  / kGyroScaleLsbPerDps;
    pkt.gyroRoll  = static_cast<float>(src.gyro_z)  / kGyroScaleLsbPerDps;

    pkt.hdr.crc32 = crc32(reinterpret_cast<const uint8_t*>(&pkt), sizeof(pkt));
    sendto(sock_, reinterpret_cast<const char*>(&pkt), sizeof(pkt), 0,
           reinterpret_cast<const sockaddr*>(&to), sizeof(to));
}

uint32_t DsuServer::crc32(const uint8_t* data, std::size_t len) noexcept {
    static const auto table = []() {
        std::array<uint32_t, 256> t = {};
        for (uint32_t i = 0; i < 256; ++i) {
            uint32_t c = i;
            for (int k = 0; k < 8; ++k) {
                c = (c & 1u) ? (0xEDB88320u ^ (c >> 1)) : (c >> 1);
            }
            t[i] = c;
        }
        return t;
    }();

    uint32_t crc = 0xFFFFFFFFu;
    for (std::size_t i = 0; i < len; ++i) {
        crc = table[(crc ^ data[i]) & 0xFFu] ^ (crc >> 8);
    }
    return crc ^ 0xFFFFFFFFu;
}

void DsuServer::fillSlotMac(uint8_t slotIndex, uint8_t outMac[6]) noexcept {
    outMac[0] = 0x02; // Locally administered unicast MAC
    outMac[1] = 0x41; // 'A'
    outMac[2] = 0x50; // 'P'
    outMac[3] = 0x58; // 'X'
    outMac[4] = 0x50; // 'P'
    outMac[5] = static_cast<uint8_t>(0x01 + slotIndex);
}

} // namespace apexpad

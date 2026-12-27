#include "packet_auth.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <sstream>

namespace apexpad {

namespace {

inline uint64_t rotl64(uint64_t x, int b) noexcept {
    return (x << b) | (x >> (64 - b));
}

inline uint64_t loadLe64(const uint8_t* p) noexcept {
    return static_cast<uint64_t>(p[0]) |
           (static_cast<uint64_t>(p[1]) << 8) |
           (static_cast<uint64_t>(p[2]) << 16) |
           (static_cast<uint64_t>(p[3]) << 24) |
           (static_cast<uint64_t>(p[4]) << 32) |
           (static_cast<uint64_t>(p[5]) << 40) |
           (static_cast<uint64_t>(p[6]) << 48) |
           (static_cast<uint64_t>(p[7]) << 56);
}

inline void sipRound(uint64_t& v0, uint64_t& v1, uint64_t& v2, uint64_t& v3) noexcept {
    v0 += v1; v1 = rotl64(v1, 13); v1 ^= v0; v0 = rotl64(v0, 32);
    v2 += v3; v3 = rotl64(v3, 16); v3 ^= v2;
    v0 += v3; v3 = rotl64(v3, 21); v3 ^= v0;
    v2 += v1; v1 = rotl64(v1, 17); v1 ^= v2; v2 = rotl64(v2, 32);
}

std::string jsonEscapeAuth(const std::string& in) {
    std::string out;
    out.reserve(in.size() + 8);
    for (char c : in) {
        if (c == '\\') out += "\\\\";
        else if (c == '"') out += "\\\"";
        else if (static_cast<unsigned char>(c) >= 0x20u) out += c;
    }
    return out;
}

bool extractJsonStrAuth(const std::string& obj, const std::string& key, std::string& out) {
    const std::string pat = "\"" + key + "\"";
    std::size_t pos = obj.find(pat);
    if (pos == std::string::npos) return false;
    pos = obj.find(':', pos + pat.size());
    if (pos == std::string::npos) return false;
    pos = obj.find('"', pos + 1);
    if (pos == std::string::npos) return false;
    ++pos;
    std::string res;
    while (pos < obj.size()) {
        char c = obj[pos++];
        if (c == '\\' && pos < obj.size()) {
            res.push_back(obj[pos++]);
        } else if (c == '"') {
            out = std::move(res);
            return true;
        } else {
            res.push_back(c);
        }
    }
    return false;
}

bool extractJsonU64Auth(const std::string& obj, const std::string& key, uint64_t& out) {
    const std::string pat = "\"" + key + "\"";
    std::size_t pos = obj.find(pat);
    if (pos == std::string::npos) return false;
    pos = obj.find(':', pos + pat.size());
    if (pos == std::string::npos) return false;
    ++pos;
    while (pos < obj.size() && (obj[pos] == ' ' || obj[pos] == '\t')) ++pos;
    if (pos >= obj.size() || obj[pos] < '0' || obj[pos] > '9') return false;
    uint64_t v = 0;
    while (pos < obj.size() && obj[pos] >= '0' && obj[pos] <= '9') {
        v = v * 10ULL + static_cast<uint64_t>(obj[pos] - '0');
        ++pos;
    }
    out = v;
    return true;
}

std::string sanitizeDeviceName(const char* raw, std::size_t cap) {
    std::string s;
    for (std::size_t i = 0; i < cap && raw[i] != '\0'; ++i) {
        const unsigned char c = static_cast<unsigned char>(raw[i]);
        if (c >= 0x20u && c != 0x7Fu) s.push_back(static_cast<char>(c));
    }
    while (!s.empty() && s.back() == ' ') s.pop_back();
    if (s.empty()) s = "Android Device";
    if (s.size() > 31) s.resize(31);
    return s;
}

} // namespace

// Exact Reference SipHash-2-4 implementation (Aumasson & Bernstein)
uint64_t sipHash24(const uint8_t key[16], const uint8_t* data, std::size_t len) noexcept {
    const uint64_t k0 = loadLe64(key);
    const uint64_t k1 = loadLe64(key + 8);

    uint64_t v0 = 0x736f6d6570736575ULL ^ k0;
    uint64_t v1 = 0x646f72616e646f6dULL ^ k1;
    uint64_t v2 = 0x6c7967656e657261ULL ^ k0;
    uint64_t v3 = 0x7465646279746573ULL ^ k1;

    const std::size_t blocks = len / 8;
    for (std::size_t i = 0; i < blocks; ++i) {
        const uint64_t m = loadLe64(data + i * 8);
        v3 ^= m;
        sipRound(v0, v1, v2, v3);
        sipRound(v0, v1, v2, v3);
        v0 ^= m;
    }

    uint64_t b = static_cast<uint64_t>(len & 0xFFu) << 56;
    const uint8_t* tail = data + blocks * 8;
    switch (len & 7u) {
        case 7: b |= static_cast<uint64_t>(tail[6]) << 48; [[fallthrough]];
        case 6: b |= static_cast<uint64_t>(tail[5]) << 40; [[fallthrough]];
        case 5: b |= static_cast<uint64_t>(tail[4]) << 32; [[fallthrough]];
        case 4: b |= static_cast<uint64_t>(tail[3]) << 24; [[fallthrough]];
        case 3: b |= static_cast<uint64_t>(tail[2]) << 16; [[fallthrough]];
        case 2: b |= static_cast<uint64_t>(tail[1]) << 8;  [[fallthrough]];
        case 1: b |= static_cast<uint64_t>(tail[0]);       [[fallthrough]];
        case 0: break;
    }

    v3 ^= b;
    sipRound(v0, v1, v2, v3);
    sipRound(v0, v1, v2, v3);
    v0 ^= b;

    v2 ^= 0xFFULL;
    sipRound(v0, v1, v2, v3);
    sipRound(v0, v1, v2, v3);
    sipRound(v0, v1, v2, v3);
    sipRound(v0, v1, v2, v3);

    return v0 ^ v1 ^ v2 ^ v3;
}

bool generateSecureRandomBytes(uint8_t* out, std::size_t len) noexcept {
    if (!out || len == 0) return false;
    // Dynamically resolve BCryptGenRandom from Windows bcrypt.dll (zero link-time dependency!)
    using BCryptGenRandomFn = LONG(WINAPI*)(void*, uint8_t*, ULONG, ULONG);
    static BCryptGenRandomFn sFn = []() -> BCryptGenRandomFn {
        HMODULE mod = LoadLibraryW(L"bcrypt.dll");
        if (!mod) return nullptr;
        return reinterpret_cast<BCryptGenRandomFn>(
            reinterpret_cast<void*>(GetProcAddress(mod, "BCryptGenRandom")));
    }();
    constexpr ULONG kBcryptUseSystemPreferredRng = 0x00000002u;
    if (sFn && sFn(nullptr, out, static_cast<ULONG>(len), kBcryptUseSystemPreferredRng) == 0) {
        return true;
    }

    // Fallback CSPRNG via advapi32 SystemFunction036 (RtlGenRandom)
    using RtlGenRandomFn = BOOLEAN(WINAPI*)(void*, ULONG);
    static RtlGenRandomFn sRtlFn = []() -> RtlGenRandomFn {
        HMODULE mod = LoadLibraryW(L"advapi32.dll");
        if (!mod) return nullptr;
        return reinterpret_cast<RtlGenRandomFn>(
            reinterpret_cast<void*>(GetProcAddress(mod, "SystemFunction036")));
    }();
    if (sRtlFn && sRtlFn(out, static_cast<ULONG>(len)) != FALSE) {
        return true;
    }

    // Last-resort mixed entropy (never leaves uninitialized memory)
    LARGE_INTEGER pc = {};
    QueryPerformanceCounter(&pc);
    uint64_t seed = static_cast<uint64_t>(pc.QuadPart) ^
                    (static_cast<uint64_t>(GetCurrentProcessId()) << 32) ^
                    static_cast<uint64_t>(GetTickCount64());
    for (std::size_t i = 0; i < len; ++i) {
        seed ^= seed << 13;
        seed ^= seed >> 7;
        seed ^= seed << 17;
        out[i] = static_cast<uint8_t>(seed & 0xFFu);
    }
    return true;
}

std::string bytesToHexLower(const uint8_t* data, std::size_t len) {
    static constexpr char kHex[] = "0123456789abcdef";
    std::string out(len * 2, '0');
    for (std::size_t i = 0; i < len; ++i) {
        out[i * 2]     = kHex[(data[i] >> 4) & 0x0Fu];
        out[i * 2 + 1] = kHex[data[i] & 0x0Fu];
    }
    return out;
}

bool hexToBytes(const std::string& hex, uint8_t* out, std::size_t expectedBytes) {
    if (hex.size() != expectedBytes * 2) return false;
    auto nibble = [](char c) -> int {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
        if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
        return -1;
    };
    for (std::size_t i = 0; i < expectedBytes; ++i) {
        const int hi = nibble(hex[i * 2]);
        const int lo = nibble(hex[i * 2 + 1]);
        if (hi < 0 || lo < 0) return false;
        out[i] = static_cast<uint8_t>((hi << 4) | lo);
    }
    return true;
}

PacketAuthManager::PacketAuthManager() {
    generateSecureRandomBytes(qrSecret_.data(), qrSecret_.size());
}

std::string PacketAuthManager::defaultStoragePath() {
    wchar_t exePath[MAX_PATH] = {};
    const DWORD n = GetModuleFileNameW(nullptr, exePath, MAX_PATH);
    std::wstring dir = (n > 0) ? std::wstring(exePath, n) : std::wstring(L".");
    const std::size_t slash = dir.find_last_of(L"\\/");
    dir = (slash != std::wstring::npos) ? dir.substr(0, slash) : std::wstring(L".");
    const std::wstring full = dir + L"\\trusted_devices.json";
    const int needed = WideCharToMultiByte(CP_UTF8, 0, full.c_str(), -1, nullptr, 0, nullptr, nullptr);
    if (needed <= 1) return "trusted_devices.json";
    std::string utf8(static_cast<std::size_t>(needed - 1), '\0');
    WideCharToMultiByte(CP_UTF8, 0, full.c_str(), -1, utf8.data(), needed, nullptr, nullptr);
    return utf8;
}

uint64_t PacketAuthManager::currentEpochSec() noexcept {
    using namespace std::chrono;
    return static_cast<uint64_t>(duration_cast<seconds>(system_clock::now().time_since_epoch()).count());
}

void PacketAuthManager::initialize(const std::string& storagePath) {
    std::lock_guard<std::mutex> lock(mtx_);
    storagePath_ = storagePath.empty() ? defaultStoragePath() : storagePath;
    trusted_.clear();
    std::ifstream ifs(storagePath_, std::ios::binary);
    if (ifs.is_open()) {
        std::ostringstream ss;
        ss << ifs.rdbuf();
        parseTrustedDevicesJson(ss.str(), trusted_);
    }
}

std::string PacketAuthManager::qrSecretHex() const {
    std::lock_guard<std::mutex> lock(mtx_);
    return bytesToHexLower(qrSecret_.data(), qrSecret_.size());
}

void PacketAuthManager::rotateQrSecret() {
    std::lock_guard<std::mutex> lock(mtx_);
    generateSecureRandomBytes(qrSecret_.data(), qrSecret_.size());
}

void PacketAuthManager::bindSessionLocked(uint8_t clientId,
                                          const std::array<uint8_t, 16>& deviceId,
                                          const std::array<uint8_t, 16>& key) {
    if (clientId == 0) return;
    ActiveSession* target = nullptr;
    for (auto& s : sessions_) {
        if (s.active && s.clientId == clientId) {
            target = &s;
            break;
        }
    }
    if (!target) {
        for (auto& s : sessions_) {
            if (!s.active) {
                target = &s;
                break;
            }
        }
    }
    if (!target) target = &sessions_[0];
    target->active    = true;
    target->clientId  = clientId;
    target->deviceId  = deviceId;
    target->key       = key;
    target->rxReplay.reset();
    target->txCounter = 0;
}

uint64_t PacketAuthManager::computeReauthProof(const uint8_t key[16],
                                               const uint8_t deviceId[16],
                                               uint16_t seqNum) noexcept {
    uint8_t msg[18] = {};
    std::memcpy(msg, deviceId, 16);
    msg[16] = static_cast<uint8_t>(seqNum & 0xFFu);
    msg[17] = static_cast<uint8_t>((seqNum >> 8) & 0xFFu);
    return sipHash24(key, msg, sizeof(msg));
}

bool PacketAuthManager::handlePairingRequest(const PairingHandshakePacket& req,
                                             const std::string& sourceIp,
                                             uint64_t nowMs,
                                             PairingHandshakePacket& outReply,
                                             bool& outNewPendingPrompt) {
    std::lock_guard<std::mutex> lock(mtx_);
    outNewPendingPrompt = false;
    outReply = {};
    outReply.packet_type = kPacketTypePairing;
    outReply.client_id   = req.client_id;
    outReply.seq_num     = req.seq_num;
    std::memcpy(outReply.device_id, req.device_id, 16);
    std::memcpy(outReply.device_name, req.device_name, sizeof(outReply.device_name));

    std::array<uint8_t, 16> devId = {};
    std::memcpy(devId.data(), req.device_id, 16);
    const std::string devIdHex = bytesToHexLower(devId.data(), 16);
    const std::string devName  = sanitizeDeviceName(req.device_name, sizeof(req.device_name));

    if (req.stage == kPairStageUnpair) {
        trusted_.erase(
            std::remove_if(trusted_.begin(), trusted_.end(),
                           [&](const TrustedDeviceEntry& e) { return e.deviceId == devId; }),
            trusted_.end());
        for (auto& s : sessions_) {
            if (s.active && (s.deviceId == devId || s.clientId == req.client_id)) {
                s.active = false;
            }
        }
        saveTrustedDevicesLocked();
        outReply.stage = kPairStageUnpair;
        return true;
    }

    if (req.stage != kPairStageRequest) {
        return false;
    }

    // 1. Check if device is ALREADY trusted & sent valid re-auth proof (zero popups on repeat sessions!)
    for (auto& entry : trusted_) {
        if (entry.deviceId == devId) {
            if ((req.flags & kPairFlagReauthProof) != 0) {
                const uint64_t expectedProof = computeReauthProof(entry.sharedKey.data(), devId.data(), req.seq_num);
                uint64_t receivedProof = 0;
                std::memcpy(&receivedProof, req.token_or_key, sizeof(uint64_t));
                if (receivedProof == expectedProof) {
                    entry.deviceName       = devName;
                    entry.lastSeenEpochSec = currentEpochSec();
                    bindSessionLocked(req.client_id, devId, entry.sharedKey);
                    saveTrustedDevicesLocked();

                    outReply.stage = kPairStageApproved;
                    outReply.flags = static_cast<uint8_t>(
                        kPairFlagReauthProof | (requireAuthOnLan() ? kPairFlagRequireAuth : 0u));
                    // Echo server-side proof (seq_num ^ 0xA55A) without re-sending raw key!
                    const uint64_t ackProof = computeReauthProof(
                        entry.sharedKey.data(), devId.data(), static_cast<uint16_t>(req.seq_num ^ 0xA55Au));
                    std::memcpy(outReply.token_or_key, &ackProof, sizeof(uint64_t));
                    return true;
                }
            }
            break;
        }
    }

    // 2. QR Code Fast-Trust: verify 128-bit QR secret token in token_or_key[0..15]!
    if ((req.flags & kPairFlagViaQrPreauth) != 0) {
        // Constant-time compare of 16-byte QR token
        uint8_t diff = 0;
        for (std::size_t i = 0; i < 16; ++i) {
            diff |= static_cast<uint8_t>(req.token_or_key[i] ^ qrSecret_[i]);
        }
        if (diff == 0) {
            std::array<uint8_t, 16> newKey = {};
            generateSecureRandomBytes(newKey.data(), 16);

            bool updated = false;
            for (auto& e : trusted_) {
                if (e.deviceId == devId) {
                    e.deviceName       = devName;
                    e.sharedKey        = newKey;
                    e.lastSeenEpochSec = currentEpochSec();
                    updated            = true;
                    break;
                }
            }
            if (!updated) {
                TrustedDeviceEntry e;
                e.deviceId         = devId;
                e.deviceIdHex      = devIdHex;
                e.deviceName       = devName;
                e.sharedKey        = newKey;
                e.lastSeenEpochSec = currentEpochSec();
                trusted_.push_back(std::move(e));
            }
            bindSessionLocked(req.client_id, devId, newKey);
            saveTrustedDevicesLocked();
            // Rotate one-time QR secret after fast-trust grant
            generateSecureRandomBytes(qrSecret_.data(), qrSecret_.size());

            outReply.stage = kPairStageApproved;
            outReply.flags = static_cast<uint8_t>(
                kPairFlagViaQrPreauth | (requireAuthOnLan() ? kPairFlagRequireAuth : 0u));
            std::memcpy(outReply.token_or_key, newKey.data(), 16);
            return true;
        }
    }

    // 3. First-time LAN pairing -> generate 6-digit PIN & display Desktop Allow/Deny prompt!
    const bool samePending = pending_.active && pending_.deviceId == devId &&
                             (nowMs - pending_.requestedAtMs) < 60000ULL;
    if (!samePending) {
        uint8_t rnd[4] = {};
        generateSecureRandomBytes(rnd, 4);
        uint32_t num = (static_cast<uint32_t>(rnd[0]) |
                        (static_cast<uint32_t>(rnd[1]) << 8) |
                        (static_cast<uint32_t>(rnd[2]) << 16) |
                        (static_cast<uint32_t>(rnd[3]) << 24)) % 900000u + 100000u;
        char pinBuf[8] = {};
        std::snprintf(pinBuf, sizeof(pinBuf), "%06u", num);

        pending_.active        = true;
        pending_.clientId      = req.client_id;
        pending_.seqNum        = req.seq_num;
        pending_.deviceId      = devId;
        pending_.deviceIdHex   = devIdHex;
        pending_.deviceName    = devName;
        pending_.pinCode       = pinBuf;
        pending_.sourceIp      = sourceIp;
        pending_.requestedAtMs = nowMs;
        outNewPendingPrompt    = true;
    } else {
        pending_.clientId = req.client_id;
        pending_.seqNum   = req.seq_num;
    }

    outReply.stage = kPairStageChallenge;
    outReply.flags = requireAuthOnLan() ? kPairFlagRequireAuth : 0u;
    std::memcpy(outReply.verification_code, pending_.pinCode.data(), 6);
    return true;
}

bool PacketAuthManager::resolvePendingPairing(bool allow,
                                              uint8_t& outClientId,
                                              PairingHandshakePacket& outReply) {
    std::lock_guard<std::mutex> lock(mtx_);
    if (!pending_.active) return false;

    outClientId = pending_.clientId;
    outReply = {};
    outReply.packet_type = kPacketTypePairing;
    outReply.client_id   = pending_.clientId;
    outReply.seq_num     = pending_.seqNum;
    std::memcpy(outReply.device_id, pending_.deviceId.data(), 16);
    std::strncpy(outReply.device_name, pending_.deviceName.c_str(), sizeof(outReply.device_name) - 1);
    std::memcpy(outReply.verification_code, pending_.pinCode.data(), 6);

    if (allow) {
        std::array<uint8_t, 16> newKey = {};
        generateSecureRandomBytes(newKey.data(), 16);

        bool updated = false;
        for (auto& e : trusted_) {
            if (e.deviceId == pending_.deviceId) {
                e.deviceName       = pending_.deviceName;
                e.sharedKey        = newKey;
                e.lastSeenEpochSec = currentEpochSec();
                updated            = true;
                break;
            }
        }
        if (!updated) {
            TrustedDeviceEntry e;
            e.deviceId         = pending_.deviceId;
            e.deviceIdHex      = pending_.deviceIdHex;
            e.deviceName       = pending_.deviceName;
            e.sharedKey        = newKey;
            e.lastSeenEpochSec = currentEpochSec();
            trusted_.push_back(std::move(e));
        }
        bindSessionLocked(pending_.clientId, pending_.deviceId, newKey);
        saveTrustedDevicesLocked();

        outReply.stage = kPairStageApproved;
        outReply.flags = requireAuthOnLan() ? kPairFlagRequireAuth : 0u;
        std::memcpy(outReply.token_or_key, newKey.data(), 16);
    } else {
        outReply.stage = kPairStageRejected;
    }

    pending_ = {};
    return true;
}

PendingPairingInfo PacketAuthManager::pendingPairing() const {
    std::lock_guard<std::mutex> lock(mtx_);
    return pending_;
}

std::vector<TrustedDeviceEntry> PacketAuthManager::listTrustedDevices() const {
    std::lock_guard<std::mutex> lock(mtx_);
    return trusted_;
}

bool PacketAuthManager::revokeTrustedDevice(const std::string& deviceIdHex) {
    std::lock_guard<std::mutex> lock(mtx_);
    const std::size_t before = trusted_.size();
    trusted_.erase(
        std::remove_if(trusted_.begin(), trusted_.end(),
                       [&](const TrustedDeviceEntry& e) { return e.deviceIdHex == deviceIdHex; }),
        trusted_.end());
    for (auto& s : sessions_) {
        if (s.active && bytesToHexLower(s.deviceId.data(), 16) == deviceIdHex) {
            s.active = false;
        }
    }
    if (trusted_.size() != before) {
        saveTrustedDevicesLocked();
        return true;
    }
    return false;
}

bool PacketAuthManager::isClientAuthenticated(uint8_t clientId) const {
    if (clientId == 0) return false;
    std::lock_guard<std::mutex> lock(mtx_);
    for (const auto& s : sessions_) {
        if (s.active && s.clientId == clientId) return true;
    }
    return false;
}

bool PacketAuthManager::wrapWithKey(const uint8_t key[16],
                                    uint8_t clientId,
                                    uint32_t counter,
                                    const uint8_t* inner,
                                    std::size_t innerLen,
                                    uint8_t* outBuf,
                                    std::size_t outCap,
                                    std::size_t& outLen) noexcept {
    if (!key || !inner || innerLen == 0 || innerLen > kAuthMaxInnerBytes) return false;
    const std::size_t total = sizeof(AuthEnvelopeHeader) + innerLen + kAuthTagBytes;
    if (!outBuf || outCap < total) return false;

    AuthEnvelopeHeader hdr = {};
    hdr.packet_type  = kPacketTypeAuthEnvelope;
    hdr.client_id    = clientId;
    hdr.inner_len    = static_cast<uint16_t>(innerLen);
    hdr.auth_counter = counter;

    std::memcpy(outBuf, &hdr, sizeof(hdr));
    std::memcpy(outBuf + sizeof(hdr), inner, innerLen);
    const uint64_t tag = sipHash24(key, outBuf, sizeof(hdr) + innerLen);
    std::memcpy(outBuf + sizeof(hdr) + innerLen, &tag, kAuthTagBytes);
    outLen = total;
    return true;
}

bool PacketAuthManager::verifyWithKey(const uint8_t key[16],
                                      const uint8_t* raw,
                                      std::size_t rawLen,
                                      uint32_t& outCounter,
                                      const uint8_t*& outInner,
                                      std::size_t& outInnerLen) noexcept {
    if (!key || !raw || rawLen < sizeof(AuthEnvelopeHeader) + kAuthTagBytes + 1) return false;
    AuthEnvelopeHeader hdr = {};
    std::memcpy(&hdr, raw, sizeof(hdr));
    if (hdr.packet_type != kPacketTypeAuthEnvelope) return false;
    if (hdr.inner_len == 0 || hdr.inner_len > kAuthMaxInnerBytes) return false;
    if (rawLen != sizeof(AuthEnvelopeHeader) + hdr.inner_len + kAuthTagBytes) return false;

    const uint64_t expectedTag = sipHash24(key, raw, sizeof(hdr) + hdr.inner_len);
    uint64_t receivedTag = 0;
    std::memcpy(&receivedTag, raw + sizeof(hdr) + hdr.inner_len, kAuthTagBytes);
    if (expectedTag != receivedTag) return false;

    outCounter  = hdr.auth_counter;
    outInner    = raw + sizeof(hdr);
    outInnerLen = hdr.inner_len;
    return true;
}

bool PacketAuthManager::unwrapAndVerify(const uint8_t* raw,
                                        std::size_t rawLen,
                                        const uint8_t*& outInner,
                                        std::size_t& outInnerLen,
                                        uint8_t& outClientId) {
    if (!raw || rawLen < sizeof(AuthEnvelopeHeader) + kAuthTagBytes + 1) return false;
    AuthEnvelopeHeader hdr = {};
    std::memcpy(&hdr, raw, sizeof(hdr));
    if (hdr.packet_type != kPacketTypeAuthEnvelope) return false;

    std::lock_guard<std::mutex> lock(mtx_);
    for (auto& s : sessions_) {
        if (!s.active || s.clientId != hdr.client_id) continue;
        uint32_t counter = 0;
        const uint8_t* innerPtr = nullptr;
        std::size_t innerLen = 0;
        if (!verifyWithKey(s.key.data(), raw, rawLen, counter, innerPtr, innerLen)) {
            return false;
        }
        if (!s.rxReplay.checkAndAccept(counter)) {
            return false;
        }
        outInner    = innerPtr;
        outInnerLen = innerLen;
        outClientId = s.clientId;
        return true;
    }
    return false;
}

bool PacketAuthManager::wrapOutboundForClient(uint8_t clientId,
                                              const uint8_t* inner,
                                              std::size_t innerLen,
                                              std::vector<uint8_t>& outFrame) {
    if (!inner || innerLen == 0 || innerLen > kAuthMaxInnerBytes) return false;
    std::lock_guard<std::mutex> lock(mtx_);
    for (auto& s : sessions_) {
        if (!s.active || s.clientId != clientId) continue;
        ++s.txCounter;
        if (s.txCounter == 0) s.txCounter = 1;
        outFrame.resize(sizeof(AuthEnvelopeHeader) + innerLen + kAuthTagBytes);
        std::size_t written = 0;
        if (wrapWithKey(s.key.data(), clientId, s.txCounter, inner, innerLen,
                        outFrame.data(), outFrame.size(), written)) {
            outFrame.resize(written);
            return true;
        }
        return false;
    }
    return false;
}

void PacketAuthManager::noteBlockedUntrustedAttempt(uint64_t nowMs) noexcept {
    blockedCount_.fetch_add(1, std::memory_order_relaxed);
    lastBlockedMs_.store(nowMs, std::memory_order_relaxed);
}

std::string PacketAuthManager::serializeTrustedDevicesJson(const std::vector<TrustedDeviceEntry>& devices) {
    std::ostringstream oss;
    oss << "{\n  \"schema_version\": 1,\n  \"devices\": [\n";
    for (std::size_t i = 0; i < devices.size(); ++i) {
        const auto& d = devices[i];
        oss << "    {\"device_id\": \"" << bytesToHexLower(d.deviceId.data(), 16)
            << "\", \"device_name\": \"" << jsonEscapeAuth(d.deviceName)
            << "\", \"shared_key_hex\": \"" << bytesToHexLower(d.sharedKey.data(), 16)
            << "\", \"last_seen\": " << d.lastSeenEpochSec << "}";
        if (i + 1 < devices.size()) oss << ",";
        oss << "\n";
    }
    oss << "  ]\n}\n";
    return oss.str();
}

bool PacketAuthManager::parseTrustedDevicesJson(const std::string& json, std::vector<TrustedDeviceEntry>& out) {
    out.clear();
    const std::size_t arrStart = json.find('[');
    const std::size_t arrEnd   = json.rfind(']');
    if (arrStart == std::string::npos || arrEnd == std::string::npos || arrEnd <= arrStart) return false;

    std::size_t pos = arrStart + 1;
    while (pos < arrEnd) {
        const std::size_t ob = json.find('{', pos);
        if (ob == std::string::npos || ob >= arrEnd) break;
        const std::size_t oe = json.find('}', ob);
        if (oe == std::string::npos || oe >= arrEnd) break;
        const std::string obj = json.substr(ob, oe - ob + 1);
        pos = oe + 1;

        std::string idHex, name, keyHex;
        uint64_t lastSeen = 0;
        if (!extractJsonStrAuth(obj, "device_id", idHex) ||
            !extractJsonStrAuth(obj, "shared_key_hex", keyHex)) {
            continue;
        }
        (void)extractJsonStrAuth(obj, "device_name", name);
        (void)extractJsonU64Auth(obj, "last_seen", lastSeen);

        TrustedDeviceEntry entry;
        if (!hexToBytes(idHex, entry.deviceId.data(), 16)) continue;
        if (!hexToBytes(keyHex, entry.sharedKey.data(), 16)) continue;
        entry.deviceIdHex      = bytesToHexLower(entry.deviceId.data(), 16);
        entry.deviceName       = name.empty() ? "Android Device" : name;
        entry.lastSeenEpochSec = lastSeen;
        out.push_back(std::move(entry));
    }
    return true;
}

void PacketAuthManager::saveTrustedDevicesLocked() const {
    if (storagePath_.empty()) return;
    std::ofstream ofs(storagePath_, std::ios::binary | std::ios::trunc);
    if (!ofs.is_open()) return;
    ofs << serializeTrustedDevicesJson(trusted_);
}

} // namespace apexpad

#include "qr_console.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <winsock2.h>
#include <ws2tcpip.h>
#include <iphlpapi.h>

#include <algorithm>
#include <array>
#include <cctype>
#include <cmath>
#include <cstring>
#include <limits>
#include <sstream>

namespace apexpad {

namespace {

std::string wideToUtf8(const wchar_t* wstr) {
    if (!wstr || !*wstr) return {};
    int needed = WideCharToMultiByte(CP_UTF8, 0, wstr, -1, nullptr, 0, nullptr, nullptr);
    if (needed <= 1) return {};
    std::string out(static_cast<std::size_t>(needed - 1), '\0');
    WideCharToMultiByte(CP_UTF8, 0, wstr, -1, out.data(), needed, nullptr, nullptr);
    return out;
}

std::string toLowerAscii(std::string s) {
    for (char& c : s) {
        c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    }
    return s;
}

bool containsAny(const std::string& haystackLower, std::initializer_list<const char*> needles) {
    for (const char* n : needles) {
        if (haystackLower.find(n) != std::string::npos) return true;
    }
    return false;
}

bool isTunOrVpnAdapter(const IP_ADAPTER_ADDRESSES* ad, const std::string& combinedLower) {
    if (ad->IfType == IF_TYPE_TUNNEL || ad->IfType == IF_TYPE_PPP) {
        return true;
    }
    return containsAny(combinedLower, {
        "wintun", "sing-box", "sing-tun", "wireguard", "openvpn", "clash",
        "mihomo", "v2ray", "xray", "vxray", "tailscale", "zerotier",
        "nordlynx", "mullvad", "protonvpn", "tap-windows", "vpn", "tunnel"
    });
}

bool isOtherVirtualAdapter(const std::string& combinedLower) {
    return containsAny(combinedLower, {
        "vethernet", "hyper-v", "wsl", "vmware", "virtualbox",
        "vbox", "loopback", "docker", "bluetooth", "teredo", "isatap"
    });
}

bool isFakeIpOrExcluded(uint8_t octet0, uint8_t octet1) noexcept {
    // Exclude loopback (127.0.0.0/8), APIPA (169.254.0.0/16), and TUN fake-IP range (198.18.0.0/15)
    if (octet0 == 127) return true;
    if (octet0 == 169 && octet1 == 254) return true;
    if (octet0 == 198 && (octet1 == 18 || octet1 == 19)) return true;
    return false;
}

// ============================================================================
// ISO/IEC 18004 QR Code Generator (Versions 1..4, ECC Level L, Byte Mode)
// ============================================================================

struct QrVersionSpec {
    int version;
    int size;
    int dataCodewords;
    int ecCodewords;
    int maxBytePayload;
    int alignPos;
};

constexpr std::array<QrVersionSpec, 4> kVersionSpecs = {{
    {1, 21, 19,  7, 17,  0},
    {2, 25, 34, 10, 32, 18},
    {3, 29, 55, 15, 53, 22},
    {4, 33, 80, 20, 78, 26},
}};

uint8_t gfMul(uint8_t a, uint8_t b) noexcept {
    uint8_t res = 0;
    for (int i = 0; i < 8; ++i) {
        if (b & 1u) res ^= a;
        bool hi = (a & 0x80u) != 0;
        a <<= 1;
        if (hi) a ^= 0x1Du;
        b >>= 1;
    }
    return res;
}

std::vector<uint8_t> rsGeneratorPoly(int degree) {
    std::vector<uint8_t> poly(static_cast<std::size_t>(degree), 0);
    poly[static_cast<std::size_t>(degree - 1)] = 1;
    uint8_t root = 1;
    for (int i = 0; i < degree; ++i) {
        for (int j = 0; j < degree; ++j) {
            poly[static_cast<std::size_t>(j)] = gfMul(poly[static_cast<std::size_t>(j)], root);
            if (j + 1 < degree) {
                poly[static_cast<std::size_t>(j)] ^= poly[static_cast<std::size_t>(j + 1)];
            }
        }
        root = gfMul(root, 0x02);
    }
    return poly;
}

std::vector<uint8_t> rsComputeRemainder(const std::vector<uint8_t>& data, int ecCount) {
    std::vector<uint8_t> gen = rsGeneratorPoly(ecCount);
    std::vector<uint8_t> rem(static_cast<std::size_t>(ecCount), 0);
    for (uint8_t b : data) {
        uint8_t factor = b ^ rem[0];
        std::memmove(rem.data(), rem.data() + 1, static_cast<std::size_t>(ecCount - 1));
        rem[static_cast<std::size_t>(ecCount - 1)] = 0;
        for (int i = 0; i < ecCount; ++i) {
            rem[static_cast<std::size_t>(i)] ^= gfMul(gen[static_cast<std::size_t>(i)], factor);
        }
    }
    return rem;
}

void appendBits(std::vector<uint8_t>& bits, uint32_t value, int count) {
    for (int i = count - 1; i >= 0; --i) {
        bits.push_back(static_cast<uint8_t>((value >> i) & 1u));
    }
}

void setFunctionModule(std::vector<uint8_t>& grid,
                       std::vector<uint8_t>& isFunc,
                       int size, int x, int y, bool dark) {
    if (x < 0 || y < 0 || x >= size || y >= size) return;
    std::size_t idx = static_cast<std::size_t>(y * size + x);
    grid[idx] = dark ? 1 : 0;
    isFunc[idx] = 1;
}

void drawFinderPattern(std::vector<uint8_t>& grid,
                       std::vector<uint8_t>& isFunc,
                       int size, int cx, int cy) {
    for (int dy = -4; dy <= 4; ++dy) {
        for (int dx = -4; dx <= 4; ++dx) {
            int x = cx + dx;
            int y = cy + dy;
            if (x < 0 || y < 0 || x >= size || y >= size) continue;
            int dist = std::max(std::abs(dx), std::abs(dy));
            bool dark = (dist != 2 && dist != 4);
            setFunctionModule(grid, isFunc, size, x, y, dark);
        }
    }
}

void drawAlignmentPattern(std::vector<uint8_t>& grid,
                          std::vector<uint8_t>& isFunc,
                          int size, int cx, int cy) {
    for (int dy = -2; dy <= 2; ++dy) {
        for (int dx = -2; dx <= 2; ++dx) {
            int dist = std::max(std::abs(dx), std::abs(dy));
            bool dark = (dist != 1);
            setFunctionModule(grid, isFunc, size, cx + dx, cy + dy, dark);
        }
    }
}

void drawFormatBits(std::vector<uint8_t>& grid,
                    std::vector<uint8_t>& isFunc,
                    int size, int maskIdx) {
    uint32_t data = (0x01u << 3) | static_cast<uint32_t>(maskIdx & 0x07);
    uint32_t rem = data;
    for (int i = 0; i < 10; ++i) {
        rem = (rem << 1) ^ (((rem >> 9) & 1u) * 0x537u);
    }
    uint32_t bits = ((data << 10) | rem) ^ 0x5412u;

    for (int i = 0; i <= 5; ++i) {
        setFunctionModule(grid, isFunc, size, 8, i, ((bits >> i) & 1u) != 0);
    }
    setFunctionModule(grid, isFunc, size, 8, 7, ((bits >> 6) & 1u) != 0);
    setFunctionModule(grid, isFunc, size, 8, 8, ((bits >> 7) & 1u) != 0);
    setFunctionModule(grid, isFunc, size, 7, 8, ((bits >> 8) & 1u) != 0);
    for (int i = 9; i < 15; ++i) {
        setFunctionModule(grid, isFunc, size, 14 - i, 8, ((bits >> i) & 1u) != 0);
    }

    for (int i = 0; i < 8; ++i) {
        setFunctionModule(grid, isFunc, size, size - 1 - i, 8, ((bits >> i) & 1u) != 0);
    }
    for (int i = 8; i < 15; ++i) {
        setFunctionModule(grid, isFunc, size, 8, size - 15 + i, ((bits >> i) & 1u) != 0);
    }
    setFunctionModule(grid, isFunc, size, 8, size - 8, true);
}

bool maskPredicate(int maskIdx, int x, int y) noexcept {
    switch (maskIdx) {
        case 0: return ((x + y) % 2) == 0;
        case 1: return (y % 2) == 0;
        case 2: return (x % 3) == 0;
        case 3: return ((x + y) % 3) == 0;
        case 4: return (((y / 2) + (x / 3)) % 2) == 0;
        case 5: return (((x * y) % 2) + ((x * y) % 3)) == 0;
        case 6: return ((((x * y) % 2) + ((x * y) % 3)) % 2) == 0;
        case 7: return ((((x + y) % 2) + ((x * y) % 3)) % 2) == 0;
        default: return false;
    }
}

int computePenaltyScore(const std::vector<uint8_t>& grid, int size) {
    auto at = [&](int x, int y) -> uint8_t {
        return grid[static_cast<std::size_t>(y * size + x)];
    };

    int penalty = 0;

    for (int y = 0; y < size; ++y) {
        int runLen = 1;
        uint8_t prev = at(0, y);
        for (int x = 1; x < size; ++x) {
            uint8_t cur = at(x, y);
            if (cur == prev) {
                ++runLen;
            } else {
                if (runLen >= 5) penalty += 3 + (runLen - 5);
                prev = cur;
                runLen = 1;
            }
        }
        if (runLen >= 5) penalty += 3 + (runLen - 5);
    }
    for (int x = 0; x < size; ++x) {
        int runLen = 1;
        uint8_t prev = at(x, 0);
        for (int y = 1; y < size; ++y) {
            uint8_t cur = at(x, y);
            if (cur == prev) {
                ++runLen;
            } else {
                if (runLen >= 5) penalty += 3 + (runLen - 5);
                prev = cur;
                runLen = 1;
            }
        }
        if (runLen >= 5) penalty += 3 + (runLen - 5);
    }

    for (int y = 0; y < size - 1; ++y) {
        for (int x = 0; x < size - 1; ++x) {
            uint8_t c = at(x, y);
            if (c == at(x + 1, y) && c == at(x, y + 1) && c == at(x + 1, y + 1)) {
                penalty += 3;
            }
        }
    }

    static constexpr uint8_t kPatA[11] = {1, 0, 1, 1, 1, 0, 1, 0, 0, 0, 0};
    static constexpr uint8_t kPatB[11] = {0, 0, 0, 0, 1, 0, 1, 1, 1, 0, 1};
    for (int y = 0; y < size; ++y) {
        for (int x = 0; x <= size - 11; ++x) {
            bool matchA = true, matchB = true;
            for (int k = 0; k < 11; ++k) {
                uint8_t v = at(x + k, y);
                if (v != kPatA[k]) matchA = false;
                if (v != kPatB[k]) matchB = false;
            }
            if (matchA || matchB) penalty += 40;
        }
    }
    for (int x = 0; x < size; ++x) {
        for (int y = 0; y <= size - 11; ++y) {
            bool matchA = true, matchB = true;
            for (int k = 0; k < 11; ++k) {
                uint8_t v = at(x, y + k);
                if (v != kPatA[k]) matchA = false;
                if (v != kPatB[k]) matchB = false;
            }
            if (matchA || matchB) penalty += 40;
        }
    }

    int darkCount = 0;
    for (uint8_t v : grid) darkCount += v;
    int total = size * size;
    int k = std::abs(darkCount * 20 - total * 10) / total;
    penalty += k * 10;

    return penalty;
}

} // namespace

NetworkEnvironmentReport inspectNetworkEnvironment() {
    NetworkEnvironmentReport report;

    ULONG bufLen = 24576;
    std::vector<uint8_t> buffer(bufLen);
    PIP_ADAPTER_ADDRESSES addresses = reinterpret_cast<PIP_ADAPTER_ADDRESSES>(buffer.data());

    ULONG flags = GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER;
    ULONG ret = GetAdaptersAddresses(AF_INET, flags, nullptr, addresses, &bufLen);
    if (ret == ERROR_BUFFER_OVERFLOW) {
        buffer.resize(bufLen);
        addresses = reinterpret_cast<PIP_ADAPTER_ADDRESSES>(buffer.data());
        ret = GetAdaptersAddresses(AF_INET, flags, nullptr, addresses, &bufLen);
    }
    if (ret != NO_ERROR) {
        return report;
    }

    for (PIP_ADAPTER_ADDRESSES ad = addresses; ad != nullptr; ad = ad->Next) {
        if (ad->OperStatus != IfOperStatusUp) continue;
        if (ad->IfType == IF_TYPE_SOFTWARE_LOOPBACK) continue;

        std::string friendly = wideToUtf8(ad->FriendlyName);
        std::string desc     = wideToUtf8(ad->Description);
        std::string combinedLower = toLowerAscii(friendly + " " + desc);

        // Strictly exclude TUN/VPN interfaces from QR & physical socket binding,
        // while flagging their presence for the Desktop VPN health badge.
        if (isTunOrVpnAdapter(ad, combinedLower)) {
            report.tunVpnDetected = true;
            if (report.tunAdapterName.empty()) {
                report.tunAdapterName = friendly.empty() ? desc : friendly;
            }
            continue;
        }
        if (isOtherVirtualAdapter(combinedLower)) {
            continue;
        }

        bool isUsb = containsAny(combinedLower, {
            "rndis", "remote ndis", "usb ethernet", "android", "tether", "ncm"
        });
        bool isWifi = (ad->IfType == IF_TYPE_IEEE80211) ||
                      containsAny(combinedLower, {"wi-fi", "wifi", "wireless", "802.11"});

        for (PIP_ADAPTER_UNICAST_ADDRESS ua = ad->FirstUnicastAddress; ua != nullptr; ua = ua->Next) {
            if (!ua->Address.lpSockaddr || ua->Address.lpSockaddr->sa_family != AF_INET) continue;
            auto* sin = reinterpret_cast<const sockaddr_in*>(ua->Address.lpSockaddr);

            char ipStr[INET_ADDRSTRLEN] = {};
            if (!inet_ntop(AF_INET, &sin->sin_addr, ipStr, sizeof(ipStr))) continue;

            uint32_t hostIp = ntohl(sin->sin_addr.s_addr);
            uint8_t octet0 = static_cast<uint8_t>((hostIp >> 24) & 0xFF);
            uint8_t octet1 = static_cast<uint8_t>((hostIp >> 16) & 0xFF);

            if (isFakeIpOrExcluded(octet0, octet1)) {
                if (octet0 == 198 && (octet1 == 18 || octet1 == 19)) {
                    report.tunVpnDetected = true;
                }
                continue;
            }

            NetworkEndpoint ep;
            ep.ip             = ipStr;
            ep.adapterName    = friendly;
            ep.description    = desc;
            ep.ifIndex        = ad->IfIndex;
            ep.ipv4NetOrder   = sin->sin_addr.s_addr;
            ep.isUsbTethering = isUsb;
            ep.isWifi         = isWifi;

            if (isUsb) {
                ep.priority = 100;
            } else if (isWifi) {
                ep.priority = 90;
            } else {
                ep.priority = 80;
            }

            if (octet0 == 192 && octet1 == 168) ep.priority += 5;
            else if (octet0 == 10) ep.priority += 4;
            else if (octet0 == 172 && octet1 >= 16 && octet1 <= 31) ep.priority += 3;

            report.physicalEndpoints.push_back(std::move(ep));
        }
    }

    std::sort(report.physicalEndpoints.begin(), report.physicalEndpoints.end(),
              [](const NetworkEndpoint& a, const NetworkEndpoint& b) {
                  return a.priority > b.priority;
              });

    // Probe route health for the primary physical LAN subnet (e.g., peer .1 or .254 on subnet)
    if (report.tunVpnDetected && !report.physicalEndpoints.empty()) {
        uint32_t hostIp = ntohl(report.physicalEndpoints.front().ipv4NetOrder);
        uint32_t peerHost = (hostIp & 0xFFFFFF00u) | (((hostIp & 0xFFu) == 1u) ? 2u : 1u);
        in_addr peerAddr = {};
        peerAddr.s_addr = htonl(peerHost);
        char peerStr[INET_ADDRSTRLEN] = {};
        if (inet_ntop(AF_INET, &peerAddr, peerStr, sizeof(peerStr))) {
            report.routeHijackedByTun = isRouteHijackedByTun(peerStr, report);
        }
    }

    return report;
}

std::vector<NetworkEndpoint> detectLocalIpv4Endpoints() {
    return inspectNetworkEnvironment().physicalEndpoints;
}

bool isRouteHijackedByTun(const std::string& targetIpv4,
                          const NetworkEnvironmentReport& env) {
    sockaddr_in dst = {};
    dst.sin_family = AF_INET;
    if (inet_pton(AF_INET, targetIpv4.c_str(), &dst.sin_addr) != 1) {
        return false;
    }

    DWORD bestIfIdx = 0;
    if (GetBestInterfaceEx(reinterpret_cast<sockaddr*>(&dst), &bestIfIdx) != NO_ERROR) {
        return false;
    }

    for (const auto& ep : env.physicalEndpoints) {
        if (ep.ifIndex == bestIfIdx) {
            return false; // Resolves cleanly to a real physical adapter!
        }
    }
    // Check loopback interface (127.0.0.1 is never hijacked)
    if (targetIpv4 == "127.0.0.1") return false;
    return env.tunVpnDetected;
}

bool generateQrCode(const std::string& payload, QrMatrix& outMatrix) {
    const QrVersionSpec* spec = nullptr;
    for (const auto& candidate : kVersionSpecs) {
        if (static_cast<int>(payload.size()) <= candidate.maxBytePayload) {
            spec = &candidate;
            break;
        }
    }
    if (!spec) {
        return false;
    }

    std::vector<uint8_t> bits;
    bits.reserve(static_cast<std::size_t>(spec->dataCodewords * 8));
    appendBits(bits, 0x04u, 4);
    appendBits(bits, static_cast<uint32_t>(payload.size()), 8);
    for (unsigned char ch : payload) {
        appendBits(bits, ch, 8);
    }

    const int dataBitCapacity = spec->dataCodewords * 8;
    const int terminatorBits = std::min(4, dataBitCapacity - static_cast<int>(bits.size()));
    appendBits(bits, 0u, terminatorBits);
    while ((bits.size() % 8) != 0) {
        bits.push_back(0);
    }

    std::vector<uint8_t> codewords;
    codewords.reserve(static_cast<std::size_t>(spec->dataCodewords + spec->ecCodewords));
    for (std::size_t i = 0; i < bits.size(); i += 8) {
        uint8_t byteVal = 0;
        for (int b = 0; b < 8; ++b) {
            byteVal = static_cast<uint8_t>((byteVal << 1) | bits[i + static_cast<std::size_t>(b)]);
        }
        codewords.push_back(byteVal);
    }
    static constexpr uint8_t kPadBytes[2] = {0xEC, 0x11};
    int padIdx = 0;
    while (static_cast<int>(codewords.size()) < spec->dataCodewords) {
        codewords.push_back(kPadBytes[padIdx]);
        padIdx ^= 1;
    }

    std::vector<uint8_t> ec = rsComputeRemainder(codewords, spec->ecCodewords);
    codewords.insert(codewords.end(), ec.begin(), ec.end());

    const int size = spec->size;
    std::vector<uint8_t> baseGrid(static_cast<std::size_t>(size * size), 0);
    std::vector<uint8_t> isFunc(static_cast<std::size_t>(size * size), 0);

    for (int i = 0; i < size; ++i) {
        bool dark = (i % 2) == 0;
        setFunctionModule(baseGrid, isFunc, size, 6, i, dark);
        setFunctionModule(baseGrid, isFunc, size, i, 6, dark);
    }

    drawFinderPattern(baseGrid, isFunc, size, 3, 3);
    drawFinderPattern(baseGrid, isFunc, size, size - 4, 3);
    drawFinderPattern(baseGrid, isFunc, size, 3, size - 4);

    if (spec->alignPos > 0) {
        drawAlignmentPattern(baseGrid, isFunc, size, spec->alignPos, spec->alignPos);
    }

    drawFormatBits(baseGrid, isFunc, size, 0);

    std::size_t bitIndex = 0;
    const std::size_t totalBits = codewords.size() * 8;
    for (int right = size - 1; right >= 1; right -= 2) {
        if (right == 6) right = 5;
        bool upward = (((right + 1) & 2) == 0);
        for (int vert = 0; vert < size; ++vert) {
            int y = upward ? (size - 1 - vert) : vert;
            for (int dx = 0; dx < 2; ++dx) {
                int x = right - dx;
                std::size_t idx = static_cast<std::size_t>(y * size + x);
                if (isFunc[idx]) continue;
                bool dark = false;
                if (bitIndex < totalBits) {
                    uint8_t cw = codewords[bitIndex >> 3];
                    dark = ((cw >> (7 - (bitIndex & 7))) & 1u) != 0;
                    ++bitIndex;
                }
                baseGrid[idx] = dark ? 1 : 0;
            }
        }
    }

    int bestPenalty = std::numeric_limits<int>::max();
    std::vector<uint8_t> bestGrid;

    for (int mask = 0; mask < 8; ++mask) {
        std::vector<uint8_t> candidate = baseGrid;
        for (int y = 0; y < size; ++y) {
            for (int x = 0; x < size; ++x) {
                std::size_t idx = static_cast<std::size_t>(y * size + x);
                if (!isFunc[idx] && maskPredicate(mask, x, y)) {
                    candidate[idx] ^= 1u;
                }
            }
        }
        drawFormatBits(candidate, isFunc, size, mask);
        int penalty = computePenaltyScore(candidate, size);
        if (penalty < bestPenalty) {
            bestPenalty = penalty;
            bestGrid = std::move(candidate);
        }
    }

    outMatrix.version = spec->version;
    outMatrix.size    = size;
    outMatrix.modules = std::move(bestGrid);
    return true;
}

std::string renderQrToUtf8Console(const QrMatrix& qr, bool darkTerminal, int quietZone) {
    if (qr.size <= 0) return {};

    auto fg = [&](int x, int y) -> bool {
        bool darkModule = qr.isDark(x, y);
        return darkTerminal ? !darkModule : darkModule;
    };

    const int minCoord = -quietZone;
    const int maxCoord = qr.size + quietZone;

    std::ostringstream oss;
    for (int y = minCoord; y < maxCoord; y += 2) {
        oss << "  ";
        for (int x = minCoord; x < maxCoord; ++x) {
            bool top    = fg(x, y);
            bool bottom = (y + 1 < maxCoord) ? fg(x, y + 1) : darkTerminal;
            if (top && bottom) {
                oss << "\xE2\x96\x88";
            } else if (top && !bottom) {
                oss << "\xE2\x96\x80";
            } else if (!top && bottom) {
                oss << "\xE2\x96\x84";
            } else {
                oss << ' ';
            }
        }
        oss << '\n';
    }
    return oss.str();
}

} // namespace apexpad

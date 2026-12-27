#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace apexpad {

struct NetworkEndpoint {
    std::string ip;
    std::string adapterName;
    std::string description;
    uint32_t    ifIndex = 0;           // Windows IPv4 interface index (for IP_UNICAST_IF)
    uint32_t    ipv4NetOrder = 0;      // sin_addr.s_addr (network byte order)
    bool        isUsbTethering = false;
    bool        isWifi = false;
    int         priority = 0;          // higher = better candidate for primary QR
};

struct NetworkEnvironmentReport {
    std::vector<NetworkEndpoint> physicalEndpoints; // Clean non-VPN physical LAN/Wi-Fi/USB adapters
    bool        tunVpnDetected = false;
    std::string tunAdapterName;
    bool        routeHijackedByTun = false;
};

// Enumerates active IPv4 adapters via GetAdaptersAddresses, strictly filtering out
// TUN/VPN/Virtual adapters (IF_TYPE_TUNNEL, MIB_IF_TYPE_PPP, 198.18.0.0/15 fake-IPs,
// Wintun, WireGuard, OpenVPN, sing-box, Clash, Mihomo, v2ray, Tailscale, ZeroTier, etc.).
NetworkEnvironmentReport inspectNetworkEnvironment();

// Convenience helper returning only the sorted physical endpoints.
std::vector<NetworkEndpoint> detectLocalIpv4Endpoints();

// Checks via GetBestInterfaceEx whether routing toward `targetIpv4` resolves to a
// physical adapter or is hijacked by a TUN/VPN adapter. Returns true if hijacked.
bool isRouteHijackedByTun(const std::string& targetIpv4,
                          const NetworkEnvironmentReport& env);

// Represents a generated ISO/IEC 18004 QR code matrix (Version 1..4, ECC Level L).
struct QrMatrix {
    int version = 0;  // 1..4
    int size    = 0;  // 21, 25, 29, or 33
    std::vector<uint8_t> modules; // 1 = dark module, 0 = light module

    bool isDark(int x, int y) const noexcept {
        if (x < 0 || y < 0 || x >= size || y >= size) return false;
        return modules[static_cast<std::size_t>(y * size + x)] != 0;
    }
};

// Encodes UTF-8/ASCII payload (up to 78 bytes, e.g. "192.168.1.42:27015")
// into an ISO/IEC 18004 compliant QR Code (Byte mode, ECC Level L).
bool generateQrCode(const std::string& payload, QrMatrix& outMatrix);

// Renders a QrMatrix to UTF-8 Unicode half-block characters for console fallback.
std::string renderQrToUtf8Console(const QrMatrix& qr, bool darkTerminal = true, int quietZone = 2);

} // namespace apexpad

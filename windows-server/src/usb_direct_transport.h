#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace apexpad {

struct UsbDirectAdapterInfo {
    std::string ipv4;
    uint32_t    ifIndex = 0;
    std::string friendlyName;
    std::string description;
};

// ============================================================================
// Tier A: Zero-Driver USB Direct Link (Android RNDIS / CDC-NCM Auto-Detect)
//  - Works out-of-the-box on Windows 10/11 with ZERO ADB & ZERO WinUSB drivers.
//  - Strictly excludes VPN/TUN/WireGuard (`tun*`, `wg*`, `198.18.*`) and Wi-Fi.
// ============================================================================
class UsbDirectTransport {
public:
    // Pure unit-testable adapter classifier (used by both runtime scan & --self-test)
    static bool classifyUsbDirectAdapter(const std::string& friendlyName,
                                         const std::string& description,
                                         const std::string& ipv4,
                                         uint32_t ifType) noexcept;

    // Scans active Windows IPv4 interfaces via GetAdaptersAddresses and returns wired USB RNDIS/NCM links.
    static std::vector<UsbDirectAdapterInfo> detectUsbDirectAdapters();
};

} // namespace apexpad

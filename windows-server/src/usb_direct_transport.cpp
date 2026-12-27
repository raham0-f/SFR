#include "usb_direct_transport.h"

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
#include <cctype>
#include <vector>

namespace apexpad {

namespace {

std::string toLowerCopy(std::string s) {
    for (char& c : s) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return s;
}

std::string wideToUtf8(const wchar_t* w) {
    if (!w || w[0] == L'\0') return {};
    const int n = WideCharToMultiByte(CP_UTF8, 0, w, -1, nullptr, 0, nullptr, nullptr);
    if (n <= 1) return {};
    std::string out(static_cast<std::size_t>(n - 1), '\0');
    WideCharToMultiByte(CP_UTF8, 0, w, -1, out.data(), n, nullptr, nullptr);
    return out;
}

bool containsAny(const std::string& hay, std::initializer_list<const char*> needles) {
    for (const char* n : needles) {
        if (hay.find(n) != std::string::npos) return true;
    }
    return false;
}

} // namespace

bool UsbDirectTransport::classifyUsbDirectAdapter(const std::string& friendlyName,
                                                  const std::string& description,
                                                  const std::string& ipv4,
                                                  uint32_t ifType) noexcept {
    if (ipv4.empty()) return false;
    // Reject loopback, APIPA, zero, and RFC 2544 VPN TUN subnets (198.18.0.0/15)
    if (ipv4.rfind("127.", 0) == 0 ||
        ipv4.rfind("169.254.", 0) == 0 ||
        ipv4.rfind("0.", 0) == 0 ||
        ipv4.rfind("198.18.", 0) == 0 ||
        ipv4.rfind("198.19.", 0) == 0) {
        return false;
    }

    // Strictly reject Wi-Fi (IF_TYPE_IEEE80211 = 71), Loopback (24), Tunnel (131), PPP (23)
    if (ifType == IF_TYPE_IEEE80211 ||
        ifType == IF_TYPE_SOFTWARE_LOOPBACK ||
        ifType == IF_TYPE_TUNNEL ||
        ifType == IF_TYPE_PPP) {
        return false;
    }

    const std::string f = toLowerCopy(friendlyName);
    const std::string d = toLowerCopy(description);
    const std::string combined = f + " " + d;

    // Strictly reject VPN, TUN/TAP, WireGuard, Hyper-V/VMware/VirtualBox, Bluetooth PAN, and Wi-Fi
    if (containsAny(combined, {
            "tun", "tap-", "wintun", "wireguard", "wg0", "wg-", "vpn", "tailscale",
            "zerotier", "nordlynx", "proton", "clash", "v2ray", "sing-box", "nekobox",
            "wi-fi", "wifi", "wireless", "wlan", "802.11",
            "bluetooth", "hyper-v", "vethernet", "vmware", "virtualbox", "loopback"
        })) {
        return false;
    }

    // Match explicit Android / Apple USB Tethering RNDIS / CDC-NCM / USB Ethernet adapters
    if (containsAny(combined, {
            "rndis", "remote ndis", "usb ncm", "cdc ncm", "ncm", "android",
            "usb ethernet", "usb-ethernet", "apple mobile device ethernet"
        })) {
        return true;
    }

    // Also match classic Android USB Tethering subnet (192.168.42.x) on non-Wi-Fi Ethernet adapters
    if (ipv4.rfind("192.168.42.", 0) == 0) {
        return true;
    }

    return false;
}

std::vector<UsbDirectAdapterInfo> UsbDirectTransport::detectUsbDirectAdapters() {
    std::vector<UsbDirectAdapterInfo> out;

    ULONG bufLen = 16384;
    std::vector<uint8_t> buf(bufLen);
    ULONG flags = GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER;
    ULONG ret = GetAdaptersAddresses(AF_INET, flags, nullptr,
                                     reinterpret_cast<PIP_ADAPTER_ADDRESSES>(buf.data()), &bufLen);
    if (ret == ERROR_BUFFER_OVERFLOW) {
        buf.resize(bufLen);
        ret = GetAdaptersAddresses(AF_INET, flags, nullptr,
                                   reinterpret_cast<PIP_ADAPTER_ADDRESSES>(buf.data()), &bufLen);
    }
    if (ret != NO_ERROR) return out;

    for (auto* a = reinterpret_cast<PIP_ADAPTER_ADDRESSES>(buf.data()); a != nullptr; a = a->Next) {
        if (a->OperStatus != IfOperStatusUp) continue;
        const std::string friendly = wideToUtf8(a->FriendlyName);
        const std::string desc     = wideToUtf8(a->Description);

        for (auto* ua = a->FirstUnicastAddress; ua != nullptr; ua = ua->Next) {
            if (!ua->Address.lpSockaddr || ua->Address.lpSockaddr->sa_family != AF_INET) continue;
            const auto* sin = reinterpret_cast<const sockaddr_in*>(ua->Address.lpSockaddr);
            char ipBuf[INET_ADDRSTRLEN] = {};
            if (!inet_ntop(AF_INET, &sin->sin_addr, ipBuf, sizeof(ipBuf))) continue;
            const std::string ip(ipBuf);

            if (classifyUsbDirectAdapter(friendly, desc, ip, a->IfType)) {
                UsbDirectAdapterInfo info;
                info.ipv4         = ip;
                info.ifIndex      = a->IfIndex;
                info.friendlyName = friendly;
                info.description  = desc;
                out.push_back(std::move(info));
                break;
            }
        }
    }
    return out;
}

} // namespace apexpad

#include "network_server.h"

#include <algorithm>
#include <chrono>
#include <cstring>
#include <iostream>

namespace apexpad {

NetworkServer::~NetworkServer() {
    stop();
}

uint64_t NetworkServer::monotonicMs() noexcept {
    using namespace std::chrono;
    return static_cast<uint64_t>(duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count());
}

uint64_t NetworkServer::monotonicUs() noexcept {
    using namespace std::chrono;
    return static_cast<uint64_t>(duration_cast<microseconds>(steady_clock::now().time_since_epoch()).count());
}

bool NetworkServer::start(const ServerConfig& cfg) {
    stop();
    config_ = cfg;

    WSADATA wsaData = {};
    if (WSAStartup(MAKEWORD(2, 2), &wsaData) != 0) {
        appendLog("WSAStartup failed.");
        return false;
    }
    wsaInit_ = true;

    char hostBuf[64] = {};
    if (gethostname(hostBuf, sizeof(hostBuf) - 1) == 0 && hostBuf[0] != '\0') {
        hostName_ = hostBuf;
    }

    // Bind dedicated per-physical-interface UDP sockets (with IP_UNICAST_IF) + broadcast listener
    bindPhysicalUdpSockets();
    if (physicalUdp_.empty() && wildcardUdp_ == INVALID_SOCKET) {
        appendLog("Failed to bind any UDP socket on port " + std::to_string(config_.port));
        stop();
        return false;
    }

    if (config_.enableTcp) {
        if (!initTcpListener(config_.port)) {
            appendLog("Warning: ADB TCP listener on port " + std::to_string(config_.port) + " failed.");
        }
    }

    if (config_.enableDsu) {
        if (!dsuServer_.start(config_.dsuPort, config_.dsuLoopbackOnly)) {
            appendLog("Warning: Cemuhook DSU port " + std::to_string(config_.dsuPort) + " unavailable.");
            dsuEnabledRuntime_.store(false, std::memory_order_release);
        } else {
            dsuEnabledRuntime_.store(true, std::memory_order_release);
        }
    } else {
        dsuEnabledRuntime_.store(false, std::memory_order_release);
    }

    mouseHandler_.setConfig(config_.mouseConfig);
    mouseHandler_.setUipiBlockedCallback([this]() { this->onUipiInputBlocked(); });
    keyboardHandler_.setUipiBlockedCallback([this]() { this->onUipiInputBlocked(); });
    mediaHandler_.setUipiBlockedCallback([this]() { this->onUipiInputBlocked(); });
    mediaHandler_.setStateChangedCallback([this]() { sysStateMonitor_.forceRefreshAndBroadcast(); });
    macroExecutor_.setUipiBlockedCallback([this]() { this->onUipiInputBlocked(); });
    clipReassembler_.reset();
    configSyncReasm_.reset();
    profiler_.reset();
    authMgr_.initialize();
    lastUipiBlockedMs_.store(0, std::memory_order_relaxed);
    lastUipiLogMs_ = 0;
    lastTelemetryEmitMs_ = 0;
    telemetryEmitSeq_ = 0;
    specsEmitSeq_ = 0;
    lastSpecsCheckMs_ = 0;
    lastSpecsActiveApp_.clear();
    specsSentClientIds_.fill(0);

    // v2.7: Event-driven Windows System State Monitor (0x17, Core Audio callbacks + Power Plan + Sleep Timer + WOL MAC)
    sysStateMonitor_.setDryRun(config_.dryRunNoVigem);
    sysStateMonitor_.start(
        [this](const SystemStatePacket& statePkt) {
            const auto endpoints = controllerMgr_.getActiveEndpoints();
            for (const auto& ep : endpoints) {
                sendRawToEndpoint(ep, &statePkt, static_cast<int>(sizeof(statePkt)));
            }
        },
        [this](const std::string& key, int severity, const std::string& msg) {
            appendLog("System: " + msg);
            std::function<void(const std::string&, int, const std::string&)> cbCopy;
            {
                std::lock_guard<std::mutex> lock(audioAlertCbMtx_);
                cbCopy = audioAlertCb_;
            }
            if (cbCopy) cbCopy(key, severity, msg);
        });
    // v2.9: Wire Per-App Audio Capture (0x1D, SipHash 0xAA authenticated!)
    audioBroadcast_.setProcessPacketSender(
        [this](uint8_t clientId, const AudioProcessControlPacket& pkt) {
            ClientEndpoint ep;
            if (!controllerMgr_.getEndpointByClientId(clientId, ep)) return;
            std::vector<uint8_t> wrapped;
            if (authMgr_.wrapOutboundForClient(clientId, reinterpret_cast<const uint8_t*>(&pkt), sizeof(pkt), wrapped)) {
                sendRawToEndpoint(ep, wrapped.data(), static_cast<int>(wrapped.size()));
            } else {
                sendRawToEndpoint(ep, &pkt, static_cast<int>(sizeof(pkt)));
            }
        });

    // v2.7: Smart Window Mirror (0x18 control / 0x19 H.264 chunked frames — 0% CPU when unsubscribed!)
    windowMirror_.setDryRun(config_.dryRunNoVigem);
    windowMirror_.setCallbacks(
        [this](uint8_t clientId, const uint8_t* raw, std::size_t len) {
            ClientEndpoint ep;
            if (!controllerMgr_.getEndpointByClientId(clientId, ep)) return;
            sendRawToEndpoint(ep, raw, static_cast<int>(len));
        },
        [this](uint8_t clientId, const WindowMirrorControlPacket& pkt) {
            ClientEndpoint ep;
            if (!controllerMgr_.getEndpointByClientId(clientId, ep)) return;
            sendRawToEndpoint(ep, &pkt, static_cast<int>(sizeof(pkt)));
        },
        [this]() { this->onUipiInputBlocked(); });

    // v2.3: Start dormant SystemMonitor (0% CPU until phone enters PC Monitor Mode),
    // MacroExecutor (with local allowlist security), and ActiveWindowWatcher (500ms poller).
    sysMonitor_.start();
    macroExecutor_.start({}, &mediaHandler_, [this](const std::string& msg) { this->appendLog(msg); });
    windowWatcher_.start({}, [this](const ActiveProfileHintPacket& hint, const std::string& exe) {
        this->broadcastProfileHint(hint);
        const std::string pName(hint.profile_name);
        this->appendLog("Auto-Profile: " + exe + " -> " + (pName.empty() ? "Mode " + std::to_string(hint.target_mode) : pName));
    });

    // v2.6: Wire AudioBroadcastEngine (0x13 authenticated via 0xAA, 0x14 direct real-time UDP!)
    audioBroadcast_.setDryRun(config_.dryRunNoVigem);
    audioBroadcast_.setCallbacks(
        [this](uint8_t clientId, const AudioControlPacket& pkt) {
            ClientEndpoint ep;
            if (!controllerMgr_.getEndpointByClientId(clientId, ep)) return;
            std::vector<uint8_t> wrapped;
            if (authMgr_.wrapOutboundForClient(clientId, reinterpret_cast<const uint8_t*>(&pkt), sizeof(pkt), wrapped)) {
                sendRawToEndpoint(ep, wrapped.data(), static_cast<int>(wrapped.size()));
            } else {
                sendRawToEndpoint(ep, &pkt, static_cast<int>(sizeof(pkt)));
            }
        },
        [this](uint8_t clientId, const uint8_t* raw, std::size_t len) {
            ClientEndpoint ep;
            if (!controllerMgr_.getEndpointByClientId(clientId, ep)) return;
            sendRawToEndpoint(ep, raw, static_cast<int>(len));
        },
        [this](const std::string& key, int severity, const std::string& msg) {
            appendLog("Audio: " + msg);
            std::function<void(const std::string&, int, const std::string&)> cbCopy;
            {
                std::lock_guard<std::mutex> lock(audioAlertCbMtx_);
                cbCopy = audioAlertCb_;
            }
            if (cbCopy) cbCopy(key, severity, msg);
        });
    // v2.9: Wire Per-App Audio Capture (0x1D, SipHash 0xAA authenticated!)
    audioBroadcast_.setProcessPacketSender(
        [this](uint8_t clientId, const AudioProcessControlPacket& pkt) {
            ClientEndpoint ep;
            if (!controllerMgr_.getEndpointByClientId(clientId, ep)) return;
            std::vector<uint8_t> wrapped;
            if (authMgr_.wrapOutboundForClient(clientId, reinterpret_cast<const uint8_t*>(&pkt), sizeof(pkt), wrapped)) {
                sendRawToEndpoint(ep, wrapped.data(), static_cast<int>(wrapped.size()));
            } else {
                sendRawToEndpoint(ep, &pkt, static_cast<int>(sizeof(pkt)));
            }
        });

    auto sender = [this](const ClientEndpoint& ep, const HapticFeedbackPacket& fb) {
        this->sendHapticFeedback(ep, fb);
    };
    auto logger = [this](const std::string& msg) {
        this->appendLog(msg);
    };

    if (!controllerMgr_.initialize(config_.defaultMode,
                                   config_.dryRunNoVigem,
                                   std::move(sender),
                                   &dsuServer_,
                                   std::move(logger))) {
        if (!config_.dryRunNoVigem) {
            // Allow Desktop GUI to still boot cleanly in fallback mode and show ViGEmBus warning pill!
            appendLog("Continuing in network-only mode until ViGEmBus driver is installed.");
            controllerMgr_.initialize(config_.defaultMode,
                                      true,
                                      [this](const ClientEndpoint& ep, const HapticFeedbackPacket& fb) {
                                          this->sendHapticFeedback(ep, fb);
                                      },
                                      &dsuServer_,
                                      [this](const std::string& msg) { this->appendLog(msg); });
        } else {
            stop();
            return false;
        }
    }

    // Register live Win32 IP Interface / VPN TUN change watcher
    if (NotifyIpInterfaceChange(AF_INET, &NetworkServer::onIpInterfaceChanged, this, FALSE, &ifNotifyHandle_) != NO_ERROR) {
        ifNotifyHandle_ = nullptr;
    }

    // v2.9: Start Native Windows AOA 2.0 Raw Bulk Transport (WinUSB dynamic load — zero libusb.dll!)
    if (!config_.dryRunNoVigem) {
        usbAoa_.start([this](const uint8_t* raw, std::size_t rawLen) {
            std::lock_guard<std::mutex> lk(aoaRxMtx_);
            if (rawLen > sizeof(aoaRxBuf_) - aoaRxLen_) {
                aoaRxLen_ = 0;
                if (rawLen > sizeof(aoaRxBuf_)) return;
            }
            std::memcpy(aoaRxBuf_ + aoaRxLen_, raw, rawLen);
            aoaRxLen_ += rawLen;

            ClientEndpoint aoaEp;
            aoaEp.kind = TransportKind::UsbAoa;
            const uint64_t nowMs = monotonicMs();
            const uint64_t nowUs = monotonicUs();

            std::size_t offset = 0;
            while (offset < aoaRxLen_) {
                const uint8_t pt = aoaRxBuf_[offset];
                const std::size_t avail = aoaRxLen_ - offset;
                std::size_t frameLen = expectedPacketSize(pt);
                if (pt == kPacketTypeAuthEnvelope) {
                    if (avail < sizeof(AuthEnvelopeHeader)) break;
                    AuthEnvelopeHeader eh = {};
                    std::memcpy(&eh, aoaRxBuf_ + offset, sizeof(eh));
                    if (eh.inner_len == 0 || eh.inner_len > kAuthMaxInnerBytes) { aoaRxLen_ = 0; return; }
                    frameLen = sizeof(AuthEnvelopeHeader) + eh.inner_len + kAuthTagBytes;
                } else if (pt == kPacketTypeClipboard || pt == kPacketTypeConfigSync) {
                    if (avail < sizeof(ClipboardChunkHeader)) break;
                    ClipboardChunkHeader ch = {};
                    std::memcpy(&ch, aoaRxBuf_ + offset, sizeof(ch));
                    if (ch.payload_len > kClipboardMaxChunkPayload) { aoaRxLen_ = 0; return; }
                    frameLen = sizeof(ClipboardChunkHeader) + ch.payload_len;
                } else if (pt == kPacketTypeActionMacro) {
                    if (avail < sizeof(ActionMacroHeader)) break;
                    ActionMacroHeader mh = {};
                    std::memcpy(&mh, aoaRxBuf_ + offset, sizeof(mh));
                    if (mh.payload_len > kMacroMaxPayloadBytes) { aoaRxLen_ = 0; return; }
                    frameLen = sizeof(ActionMacroHeader) + mh.payload_len;
                } else if (pt == kPacketTypeAudioFrame) {
                    if (avail < sizeof(AudioFramePacketHeader)) break;
                    AudioFramePacketHeader ah = {};
                    std::memcpy(&ah, aoaRxBuf_ + offset, sizeof(ah));
                    if (ah.payload_len > kAudioMaxFramePayload) { aoaRxLen_ = 0; return; }
                    frameLen = sizeof(AudioFramePacketHeader) + ah.payload_len;
                } else if (frameLen == 0) {
                    aoaRxLen_ = 0;
                    return;
                }
                if (avail < frameLen) break;
                dispatchPacket(aoaRxBuf_ + offset, frameLen, aoaEp, nowMs, nowUs);
                offset += frameLen;
            }
            if (offset > 0) {
                const std::size_t rem = aoaRxLen_ - offset;
                if (rem > 0) std::memmove(aoaRxBuf_, aoaRxBuf_ + offset, rem);
                aoaRxLen_ = rem;
            }
        });
    }

    appendLog("Server ready on UDP/TCP " + std::to_string(config_.port));
    return true;
}

SOCKET NetworkServer::createBoundUdpSocket(uint32_t ipv4NetOrder, uint32_t ifIndex, bool setUnicastIf) {
    // CRITICAL: WSA_FLAG_NO_HANDLE_INHERIT prevents child processes (like adb.exe daemon)
    // from inheriting this socket and holding port 27015 zombie-bound after app restart!
    SOCKET s = WSASocketW(AF_INET, SOCK_DGRAM, IPPROTO_UDP, nullptr, 0,
                          WSA_FLAG_OVERLAPPED | WSA_FLAG_NO_HANDLE_INHERIT);
    if (s == INVALID_SOCKET) return INVALID_SOCKET;
    SetHandleInformation(reinterpret_cast<HANDLE>(s), HANDLE_FLAG_INHERIT, 0);

    BOOL reuse = TRUE;
    setsockopt(s, SOL_SOCKET, SO_REUSEADDR, reinterpret_cast<const char*>(&reuse), sizeof(reuse));

    u_long nonBlocking = 1;
    ioctlsocket(s, FIONBIO, &nonBlocking);

    // Prevent Windows ICMP Port Unreachable (10054) from breaking multi-client UDP sockets
    BOOL newBehavior = FALSE;
    DWORD bytesReturned = 0;
    WSAIoctl(s, _WSAIOW(IOC_VENDOR, 12), &newBehavior, sizeof(newBehavior),
             nullptr, 0, &bytesReturned, nullptr, nullptr);

    int bufSize = 262144;
    setsockopt(s, SOL_SOCKET, SO_RCVBUF, reinterpret_cast<const char*>(&bufSize), sizeof(bufSize));
    setsockopt(s, SOL_SOCKET, SO_SNDBUF, reinterpret_cast<const char*>(&bufSize), sizeof(bufSize));

    BOOL broadcast = TRUE;
    setsockopt(s, SOL_SOCKET, SO_BROADCAST, reinterpret_cast<const char*>(&broadcast), sizeof(broadcast));

    if (setUnicastIf && ifIndex != 0) {
        // WinSock IP_UNICAST_IF strictly requires IPv4 interface index in NETWORK BYTE ORDER!
        ULONG ifIndexNetOrder = htonl(ifIndex);
        setsockopt(s, IPPROTO_IP, IP_UNICAST_IF,
                   reinterpret_cast<const char*>(&ifIndexNetOrder), sizeof(ifIndexNetOrder));
    }

    sockaddr_in addr = {};
    addr.sin_family      = AF_INET;
    addr.sin_port        = htons(config_.port);
    addr.sin_addr.s_addr = ipv4NetOrder;

    if (bind(s, reinterpret_cast<const sockaddr*>(&addr), sizeof(addr)) == SOCKET_ERROR) {
        closesocket(s);
        return INVALID_SOCKET;
    }
    return s;
}

void NetworkServer::closeAllUdpSockets() {
    std::lock_guard<std::mutex> lock(sendMtx_);
    for (auto& b : physicalUdp_) {
        if (b.sock != INVALID_SOCKET) {
            closesocket(b.sock);
            b.sock = INVALID_SOCKET;
        }
    }
    physicalUdp_.clear();

    if (wildcardUdp_ != INVALID_SOCKET) {
        closesocket(wildcardUdp_);
        wildcardUdp_ = INVALID_SOCKET;
    }
}

void NetworkServer::bindPhysicalUdpSockets() {
    NetworkEnvironmentReport env = inspectNetworkEnvironment();

    controllerMgr_.invalidateUdpReplySockets();
    closeAllUdpSockets();

    {
        std::lock_guard<std::mutex> lock(sendMtx_);
        // 1. Dedicated per-physical-interface UDP sockets with IP_UNICAST_IF (bypasses Windows TUN VPN!)
        for (const auto& ep : env.physicalEndpoints) {
            if (physicalUdp_.size() >= kMaxPhysicalUdp) break;
            SOCKET s = createBoundUdpSocket(ep.ipv4NetOrder, ep.ifIndex, true);
            if (s != INVALID_SOCKET) {
                physicalUdp_.push_back({s, ep.ifIndex, ep.ip});
            }
        }
        // 2. Always keep loopback 127.0.0.1 UDP bound for local self-tests / tools
        SOCKET lo = createBoundUdpSocket(htonl(INADDR_LOOPBACK), 0, false);
        if (lo != INVALID_SOCKET) {
            physicalUdp_.push_back({lo, 0, "127.0.0.1"});
        }
        // 3. Wildcard listener for LAN broadcast discovery (255.255.255.255)
        wildcardUdp_ = createBoundUdpSocket(htonl(INADDR_ANY), 0, false);
    }

    {
        std::lock_guard<std::mutex> lock(netReportMtx_);
        netReport_ = std::move(env);
    }
    networkGen_.fetch_add(1, std::memory_order_release);
}

bool NetworkServer::initTcpListener(uint16_t port) {
    tcpListen_ = WSASocketW(AF_INET, SOCK_STREAM, IPPROTO_TCP, nullptr, 0,
                            WSA_FLAG_OVERLAPPED | WSA_FLAG_NO_HANDLE_INHERIT);
    if (tcpListen_ == INVALID_SOCKET) return false;
    SetHandleInformation(reinterpret_cast<HANDLE>(tcpListen_), HANDLE_FLAG_INHERIT, 0);

    BOOL reuse = TRUE;
    setsockopt(tcpListen_, SOL_SOCKET, SO_REUSEADDR, reinterpret_cast<const char*>(&reuse), sizeof(reuse));

    u_long nonBlocking = 1;
    ioctlsocket(tcpListen_, FIONBIO, &nonBlocking);

    // Bind 0.0.0.0 so both 127.0.0.1 (ADB reverse, VPN-immune) and direct LAN TCP work cleanly
    sockaddr_in addr = {};
    addr.sin_family      = AF_INET;
    addr.sin_port        = htons(port);
    addr.sin_addr.s_addr = htonl(INADDR_ANY);

    if (bind(tcpListen_, reinterpret_cast<const sockaddr*>(&addr), sizeof(addr)) == SOCKET_ERROR ||
        listen(tcpListen_, static_cast<int>(kMaxTcpClients)) == SOCKET_ERROR) {
        closesocket(tcpListen_);
        tcpListen_ = INVALID_SOCKET;
        return false;
    }
    return true;
}

void NetworkServer::runLoop(std::atomic<bool>& keepRunning) {
    uint64_t lastFailsafeCheckMs = monotonicMs();

    // Fixed WSAPOLLFD array: physical UDP + wildcard UDP + TCP listen + DSU + TCP clients
    std::vector<WSAPOLLFD> pollFds;
    pollFds.reserve(kMaxPhysicalUdp + 4 + kMaxTcpClients);

    while (keepRunning.load(std::memory_order_relaxed)) {
        const uint64_t preNowMs = monotonicMs();

        // Check debounced live network / VPN change rebind (300ms debounce)
        uint64_t rebindTarget = pendingRebindAtMs_.load(std::memory_order_acquire);
        if (rebindTarget != 0 && preNowMs >= rebindTarget) {
            if (pendingRebindAtMs_.compare_exchange_strong(
                    rebindTarget, 0, std::memory_order_acq_rel)) {
                bindPhysicalUdpSockets();
                const auto env = getNetworkReport();
                appendLog("Network interfaces refreshed (" +
                          std::to_string(env.physicalEndpoints.size()) + " physical" +
                          (env.tunVpnDetected ? ", VPN TUN detected)" : ")"));
            }
        }

        pollFds.clear();

        struct UdpPollEntry { std::size_t pollIdx; SOCKET sock; };
        std::array<UdpPollEntry, kMaxPhysicalUdp + 2> udpMap = {};
        std::size_t udpMapCount = 0;

        {
            std::lock_guard<std::mutex> lock(sendMtx_);
            for (const auto& b : physicalUdp_) {
                if (b.sock != INVALID_SOCKET && udpMapCount < udpMap.size()) {
                    udpMap[udpMapCount++] = {pollFds.size(), b.sock};
                    pollFds.push_back({b.sock, POLLRDNORM, 0});
                }
            }
            if (wildcardUdp_ != INVALID_SOCKET && udpMapCount < udpMap.size()) {
                udpMap[udpMapCount++] = {pollFds.size(), wildcardUdp_};
                pollFds.push_back({wildcardUdp_, POLLRDNORM, 0});
            }
        }

        const int tcpListenIdx = (tcpListen_ != INVALID_SOCKET) ? static_cast<int>(pollFds.size()) : -1;
        if (tcpListenIdx >= 0) {
            pollFds.push_back({tcpListen_, POLLRDNORM, 0});
        }

        const int dsuIdx = dsuServer_.isRunning() ? static_cast<int>(pollFds.size()) : -1;
        if (dsuIdx >= 0) {
            pollFds.push_back({dsuServer_.socketHandle(), POLLRDNORM, 0});
        }

        std::array<int, kMaxTcpClients> tcpPollMap = {-1, -1, -1, -1};
        for (std::size_t i = 0; i < kMaxTcpClients; ++i) {
            if (tcpClients_[i].sock != INVALID_SOCKET) {
                tcpPollMap[i] = static_cast<int>(pollFds.size());
                pollFds.push_back({tcpClients_[i].sock, POLLRDNORM, 0});
            }
        }

        const int ready = pollFds.empty() ? 0 : WSAPoll(pollFds.data(), static_cast<ULONG>(pollFds.size()), 10);
        const uint64_t nowMs = monotonicMs();
        const uint64_t nowUs = monotonicUs();

        if (ready == SOCKET_ERROR) {
            Sleep(5);
            requestNetworkRebind("WSAPoll error recovery");
            continue;
        }

        if (ready > 0) {
            for (std::size_t i = 0; i < udpMapCount; ++i) {
                if (pollFds[udpMap[i].pollIdx].revents & POLLRDNORM) {
                    drainUdpSocket(udpMap[i].sock, nowMs, nowUs);
                }
            }
            if (tcpListenIdx >= 0 && (pollFds[tcpListenIdx].revents & POLLRDNORM)) {
                acceptTcpClient();
            }
            if (dsuIdx >= 0 && (pollFds[dsuIdx].revents & POLLRDNORM)) {
                dsuServer_.pollRequests(nowMs);
            }
            for (std::size_t i = 0; i < kMaxTcpClients; ++i) {
                const int idx = tcpPollMap[i];
                if (idx >= 0) {
                    const SHORT rev = pollFds[idx].revents;
                    if (rev & (POLLERR | POLLHUP | POLLNVAL)) {
                        closeTcpClient(tcpClients_[i]);
                    } else if (rev & POLLRDNORM) {
                        drainTcpClient(tcpClients_[i], nowMs, nowUs);
                    }
                }
            }
        }

        // Handle GUI runtime DSU server enable/disable toggle on server thread (thread-safe!)
        const int8_t dsuReq = pendingDsuToggle_.exchange(0, std::memory_order_acq_rel);
        if (dsuReq > 0 && !dsuServer_.isRunning()) {
            if (dsuServer_.start(config_.dsuPort, config_.dsuLoopbackOnly)) {
                dsuEnabledRuntime_.store(true, std::memory_order_release);
                appendLog("DSU Motion Server started on port " + std::to_string(config_.dsuPort));
            } else {
                dsuEnabledRuntime_.store(false, std::memory_order_release);
                appendLog("DSU Motion Server failed to bind port " + std::to_string(config_.dsuPort));
            }
        } else if (dsuReq < 0 && dsuServer_.isRunning()) {
            dsuServer_.stop();
            dsuEnabledRuntime_.store(false, std::memory_order_release);
            appendLog("DSU Motion Server paused.");
        }

        if ((nowMs - lastFailsafeCheckMs) >= 15) {
            lastFailsafeCheckMs = nowMs;
            controllerMgr_.tickFailsafe(nowMs);
            keyboardHandler_.tickTimeout(nowMs);
            tickOutboundClipboard(nowMs);
            tickSystemMonitor(nowMs);
            tickRacingTelemetry(nowMs);
            tickAudioSlotSync(nowMs);
            if (dsuServer_.isRunning()) {
                dsuServer_.pollRequests(nowMs);
            }
        }
    }

    audioBroadcast_.stopBroadcast();
    windowMirror_.stopMirror(false);
    racingTel_.syncActiveState(false);
    controllerMgr_.neutralizeAllSlots();
    mouseHandler_.releaseAllButtons();
    keyboardHandler_.releaseAll();
}

void NetworkServer::tickAudioSlotSync(uint64_t nowMs) {
    if (nowMs - lastAudioSyncMs_ < 150) return;
    lastAudioSyncMs_ = nowMs;
    const auto snaps = controllerMgr_.getSlotSnapshots();
    const auto audioSnap = audioBroadcast_.getSnapshot();
    bool mirrorClientStillAlive = false;
    const uint8_t mirrorCid = windowMirror_.getSnapshot().clientId;
    std::array<AuthorityPeerInfo, kMaxPlayerSlots> peerList = {};

    for (std::size_t i = 0; i < kMaxPlayerSlots; ++i) {
        const auto& s = snaps[i];
        if (s.occupied && s.clientId == mirrorCid && mirrorCid != 0) {
            mirrorClientStillAlive = true;
        }
        std::string label = s.endpointLabel.empty()
            ? ("Phone P" + std::to_string(s.slotNumber))
            : ("P" + std::to_string(s.slotNumber) + " (" + s.endpointLabel + ")");
        audioBroadcast_.syncConnectedSlot(s.slotNumber, s.clientId, label, s.occupied);

        peerList[i].deviceId      = s.slotNumber;
        peerList[i].deviceType    = kRosterDeviceAndroidPhone;
        peerList[i].transportKind = s.isUsb ? kRosterTransportUsb : kRosterTransportWifi;
        peerList[i].batteryPct    = s.batteryPercent;
        peerList[i].rttMsX10      = s.rttMsX10;
        peerList[i].connected     = s.occupied;
        peerList[i].name          = label;
        if (i + 1 < audioSnap.devices.size()) {
            peerList[i].audioAccepted = (audioSnap.devices[i + 1].state == kAudioStateAccepted);
            peerList[i].isAudioSource = (audioSnap.devices[i + 1].state == kAudioStateSourceActive);
        }
    }
    if (mirrorCid != 0 && !mirrorClientStillAlive) {
        windowMirror_.onClientDisconnected(mirrorCid);
    }

    authorityMgr_.setHostDisplayName(hostName_);
    const uint8_t activeSrc = audioSnap.broadcastActive ? audioSnap.referenceSourceId : 0xFF;
    const bool rosterChanged = authorityMgr_.syncConnectedPeers(peerList, activeSrc);
    const auto tickOut = authorityMgr_.tick(nowMs);
    if (tickOut.accepted || !tickOut.broadcastPackets.empty()) {
        applyAuthorityOutcome(tickOut, nullptr);
    }
    if (rosterChanged || (nowMs - lastRosterBroadcastMs_ >= 2500ULL)) {
        lastRosterBroadcastMs_ = nowMs;
        broadcastRosterToAllClients(nowMs);
    }
}

void NetworkServer::broadcastRosterToAllClients(uint64_t nowMs) {
    const auto eps = controllerMgr_.getActiveEndpoints();
    if (eps.empty()) return;
    const ConnectedRosterPacket roster = authorityMgr_.buildRosterPacket(static_cast<uint32_t>(nowMs & 0xFFFFFFFFULL));
    for (const auto& ep : eps) {
        sendRawToEndpoint(ep, &roster, sizeof(roster));
    }
}

void NetworkServer::applyAuthorityOutcome(const AuthorityManager::ActionOutcome& out, const ClientEndpoint* replyEp) {
    if (out.hasDirectReply && replyEp != nullptr) {
        sendRawToEndpoint(*replyEp, &out.directReply, sizeof(out.directReply));
    }
    if (out.disconnectSlotId >= 1 && out.disconnectSlotId <= kMaxPlayerSlots) {
        controllerMgr_.queueSlotDisconnect(out.disconnectSlotId);
    }
    if (!out.broadcastPackets.empty()) {
        const auto eps = controllerMgr_.getActiveEndpoints();
        for (const auto& gp : out.broadcastPackets) {
            for (const auto& ep : eps) {
                sendRawToEndpoint(ep, &gp, sizeof(gp));
            }
        }
    }
    if (!out.alertMessage.empty()) {
        std::function<void(const std::string&, int, const std::string&)> cbCopy;
        {
            std::lock_guard<std::mutex> lk(audioAlertCbMtx_);
            cbCopy = audioAlertCb_;
        }
        if (cbCopy) cbCopy("authority_v28", 1, out.alertMessage);
        appendLog("[Authority] " + out.alertMessage);
    }
    if (out.rosterChanged) {
        broadcastRosterToAllClients(monotonicMs());
    }
}

bool NetworkServer::requestAuthorityTransferFromPc(uint8_t targetDeviceId) {
    const auto out = authorityMgr_.requestDirectTransferFromPc(targetDeviceId, monotonicMs());
    applyAuthorityOutcome(out, nullptr);
    return out.accepted;
}

bool NetworkServer::requestDisconnectPeerFromPc(uint8_t targetDeviceId) {
    const auto out = authorityMgr_.requestDisconnectPeerFromPc(targetDeviceId, monotonicMs());
    applyAuthorityOutcome(out, nullptr);
    return out.accepted;
}

bool NetworkServer::requestStartMiniGameFromPc(uint8_t gameType, uint8_t targetMask) {
    const auto out = authorityMgr_.startMiniGameFromPc(gameType, targetMask, monotonicMs());
    applyAuthorityOutcome(out, nullptr);
    return out.accepted;
}

bool NetworkServer::requestAcceptMiniGameFromPc(uint16_t roundId) {
    const auto out = authorityMgr_.acceptMiniGameFromPc(roundId, monotonicMs());
    applyAuthorityOutcome(out, nullptr);
    return out.accepted;
}

bool NetworkServer::requestDeclineMiniGameFromPc(uint16_t roundId) {
    const auto out = authorityMgr_.declineMiniGameFromPc(roundId, monotonicMs());
    applyAuthorityOutcome(out, nullptr);
    return out.accepted;
}

bool NetworkServer::requestSubmitPcRpsMove(uint8_t rpsMove) {
    const auto out = authorityMgr_.submitPcRpsMove(rpsMove, monotonicMs());
    applyAuthorityOutcome(out, nullptr);
    return out.accepted;
}

void NetworkServer::drainUdpSocket(SOCKET sock, uint64_t nowMs, uint64_t nowUs) {
    uint8_t buf[1400]; // Fits 0xAA-wrapped 12 + 1024 B chunk packets with headroom
    for (int batch = 0; batch < 128; ++batch) {
        sockaddr_in from = {};
        int fromLen = sizeof(from);
        const int n = recvfrom(sock, reinterpret_cast<char*>(buf), sizeof(buf), 0,
                               reinterpret_cast<sockaddr*>(&from), &fromLen);
        if (n <= 0) {
            const int err = WSAGetLastError();
            if (err == WSAEWOULDBLOCK) break;
            if (err == WSAECONNRESET) continue;
            break;
        }

        // Choose best physical reply socket matching sender's /24 (or /16 fallback) if received on wildcard!
        SOCKET replySock = sock;
        if (sock == wildcardUdp_) {
            const uint32_t fromHost = ntohl(from.sin_addr.s_addr);
            SOCKET fallback16 = INVALID_SOCKET;
            std::lock_guard<std::mutex> lock(sendMtx_);
            for (const auto& b : physicalUdp_) {
                in_addr bAddr = {};
                if (inet_pton(AF_INET, b.ip.c_str(), &bAddr) == 1) {
                    const uint32_t bHost = ntohl(bAddr.s_addr);
                    if ((bHost & 0xFFFFFF00u) == (fromHost & 0xFFFFFF00u)) {
                        replySock = b.sock;
                        break;
                    }
                    if (fallback16 == INVALID_SOCKET && (bHost & 0xFFFF0000u) == (fromHost & 0xFFFF0000u)) {
                        fallback16 = b.sock;
                    }
                }
            }
            if (replySock == wildcardUdp_ && fallback16 != INVALID_SOCKET) {
                replySock = fallback16;
            }
        }

        ClientEndpoint ep;
        ep.kind           = TransportKind::Udp;
        ep.udpAddr        = from;
        ep.udpReplySocket = replySock;
        dispatchPacket(buf, static_cast<std::size_t>(n), ep, nowMs, nowUs);
    }
}

void NetworkServer::acceptTcpClient() {
    sockaddr_in from = {};
    int fromLen = sizeof(from);
    SOCKET client = accept(tcpListen_, reinterpret_cast<sockaddr*>(&from), &fromLen);
    if (client == INVALID_SOCKET) return;
    SetHandleInformation(reinterpret_cast<HANDLE>(client), HANDLE_FLAG_INHERIT, 0);

    BOOL nodelay = TRUE;
    setsockopt(client, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&nodelay), sizeof(nodelay));

    u_long nonBlocking = 1;
    ioctlsocket(client, FIONBIO, &nonBlocking);

    for (auto& slot : tcpClients_) {
        if (slot.sock == INVALID_SOCKET) {
            slot.sock  = client;
            slot.rxLen = 0;
            appendLog("USB ADB TCP client connected (TCP_NODELAY=1)");
            return;
        }
    }
    closesocket(client);
}

void NetworkServer::drainTcpClient(TcpClientConn& conn, uint64_t nowMs, uint64_t nowUs) {
    const std::size_t space = kTcpRxBufSize - conn.rxLen;
    if (space == 0) {
        closeTcpClient(conn);
        return;
    }

    const int n = recv(conn.sock,
                       reinterpret_cast<char*>(conn.rxBuf + conn.rxLen),
                       static_cast<int>(space), 0);
    if (n == 0) {
        closeTcpClient(conn);
        return;
    }
    if (n < 0) {
        if (WSAGetLastError() != WSAEWOULDBLOCK) closeTcpClient(conn);
        return;
    }

    conn.rxLen += static_cast<std::size_t>(n);

    ClientEndpoint ep;
    ep.kind      = TransportKind::Tcp;
    ep.tcpSocket = conn.sock;

    std::size_t offset = 0;
    while (offset < conn.rxLen) {
        const uint8_t pktType = conn.rxBuf[offset];
        std::size_t needed = 0;
        if (pktType == kPacketTypeAuthEnvelope) {
            if (conn.rxLen - offset < sizeof(AuthEnvelopeHeader)) break;
            uint16_t innerLen = 0;
            std::memcpy(&innerLen, conn.rxBuf + offset + 2, sizeof(uint16_t));
            if (innerLen == 0 || innerLen > kAuthMaxInnerBytes) {
                closeTcpClient(conn);
                return;
            }
            needed = sizeof(AuthEnvelopeHeader) + innerLen + kAuthTagBytes;
        } else if (pktType == kPacketTypeClipboard || pktType == kPacketTypeConfigSync) {
            if (conn.rxLen - offset < sizeof(ClipboardChunkHeader)) break;
            uint16_t payloadLen = 0;
            std::memcpy(&payloadLen, conn.rxBuf + offset + 8, sizeof(uint16_t));
            if (payloadLen > kClipboardMaxChunkPayload) {
                closeTcpClient(conn);
                return;
            }
            needed = sizeof(ClipboardChunkHeader) + payloadLen;
        } else if (pktType == kPacketTypeActionMacro) {
            if (conn.rxLen - offset < sizeof(ActionMacroHeader)) break;
            uint16_t payloadLen = 0;
            // ActionMacroHeader.payload_len is at byte offset 6!
            std::memcpy(&payloadLen, conn.rxBuf + offset + 6, sizeof(uint16_t));
            if (payloadLen > kMacroMaxPayloadBytes) {
                closeTcpClient(conn);
                return;
            }
            needed = sizeof(ActionMacroHeader) + payloadLen;
        } else if (pktType == kPacketTypeAudioFrame) {
            if (conn.rxLen - offset < sizeof(AudioFramePacketHeader)) break;
            uint16_t payloadLen = 0;
            // AudioFramePacketHeader.payload_len is at byte offset 12!
            std::memcpy(&payloadLen, conn.rxBuf + offset + 12, sizeof(uint16_t));
            if (payloadLen > kAudioMaxFramePayload) {
                closeTcpClient(conn);
                return;
            }
            needed = sizeof(AudioFramePacketHeader) + payloadLen;
        } else if (pktType == kPacketTypeMirrorFrame) {
            if (conn.rxLen - offset < sizeof(WindowMirrorFrameHeader)) break;
            uint16_t payloadLen = 0;
            // WindowMirrorFrameHeader.payload_len is at byte offset 2!
            std::memcpy(&payloadLen, conn.rxBuf + offset + 2, sizeof(uint16_t));
            if (payloadLen > kMirrorMaxChunkPayload) {
                closeTcpClient(conn);
                return;
            }
            needed = sizeof(WindowMirrorFrameHeader) + payloadLen;
        } else {
            needed = expectedPacketSize(pktType);
            if (needed == 0) {
                closeTcpClient(conn);
                return;
            }
        }
        if (conn.rxLen - offset < needed) break;
        dispatchPacket(conn.rxBuf + offset, needed, ep, nowMs, nowUs);
        offset += needed;
    }

    if (offset > 0) {
        const std::size_t remaining = conn.rxLen - offset;
        if (remaining > 0) std::memmove(conn.rxBuf, conn.rxBuf + offset, remaining);
        conn.rxLen = remaining;
    }
}

void NetworkServer::closeTcpClient(TcpClientConn& conn) {
    if (conn.sock == INVALID_SOCKET) return;
    SOCKET s = conn.sock;
    {
        std::lock_guard<std::mutex> lock(sendMtx_);
        conn.sock  = INVALID_SOCKET;
        conn.rxLen = 0;
        closesocket(s);
    }
    controllerMgr_.onTcpDisconnected(s);
    mouseHandler_.releaseAllButtons();
    keyboardHandler_.releaseAll();
}

bool NetworkServer::isEndpointLoopback(const ClientEndpoint& ep) noexcept {
    if (ep.kind == TransportKind::UsbAoa) return true; // Direct physical USB cable
    if (ep.kind == TransportKind::Tcp) {
        if (ep.tcpSocket == INVALID_SOCKET) return false;
        sockaddr_in peer = {};
        int len = sizeof(peer);
        if (getpeername(ep.tcpSocket, reinterpret_cast<sockaddr*>(&peer), &len) == 0) {
            return (ntohl(peer.sin_addr.s_addr) >> 24) == 127u;
        }
        return true; // Local ADB reverse TCP tunnel
    }
    return (ntohl(ep.udpAddr.sin_addr.s_addr) >> 24) == 127u;
}

std::string NetworkServer::endpointIpString(const ClientEndpoint& ep) {
    if (ep.kind == TransportKind::UsbAoa) return "USB-AOA";
    if (ep.kind == TransportKind::Tcp) {
        sockaddr_in peer = {};
        int len = sizeof(peer);
        if (ep.tcpSocket != INVALID_SOCKET &&
            getpeername(ep.tcpSocket, reinterpret_cast<sockaddr*>(&peer), &len) == 0) {
            char ipBuf[INET_ADDRSTRLEN] = {};
            if (inet_ntop(AF_INET, &peer.sin_addr, ipBuf, sizeof(ipBuf))) return ipBuf;
        }
        return "127.0.0.1";
    }
    char ipBuf[INET_ADDRSTRLEN] = {};
    if (inet_ntop(AF_INET, &ep.udpAddr.sin_addr, ipBuf, sizeof(ipBuf))) return ipBuf;
    return "0.0.0.0";
}

void NetworkServer::dispatchPacket(const uint8_t* data,
                                   std::size_t len,
                                   const ClientEndpoint& ep,
                                   uint64_t nowMs,
                                   uint64_t nowUs) {
    if (len == 0) return;
    ++totalPackets_;
    profiler_.recordRxPacket(nowMs);

    bool packetAuthVerified = false;
    if (data[0] == kPacketTypeAuthEnvelope) {
        const uint8_t* innerPtr = nullptr;
        std::size_t innerLen = 0;
        uint8_t authClientId = 0;
        if (!authMgr_.unwrapAndVerify(data, len, innerPtr, innerLen, authClientId)) {
            authMgr_.noteBlockedUntrustedAttempt(nowMs);
            return;
        }
        data = innerPtr;
        len  = innerLen;
        packetAuthVerified = true;
        if (len == 0 || data[0] == kPacketTypeAuthEnvelope) return;
    }

    const uint8_t pktType = data[0];
    const bool isSensitive = (pktType == kPacketTypeController ||
                              pktType == kPacketTypeMouse ||
                              pktType == kPacketTypeKeyboard ||
                              pktType == kPacketTypeClipboard ||
                              pktType == kPacketTypeRemoteAction ||
                              pktType == kPacketTypeActionMacro ||
                              pktType == kPacketTypeConfigSync ||
                              pktType == kPacketTypeAudioControl ||
                              pktType == kPacketTypeMirrorCtrl ||
                              pktType == kPacketTypePowerCtrl ||
                              pktType == kPacketTypeAuthorityGame ||
                              pktType == kPacketTypeAudioProcess);
    if (isSensitive && authMgr_.requireAuthOnLan()) {
        const bool usbBypass = isEndpointLoopback(ep) && !authMgr_.strictUsbAuth();
        if (!packetAuthVerified && !usbBypass) {
            authMgr_.noteBlockedUntrustedAttempt(nowMs);
            DiagLog::instance().warn("Auth", "Dropped unauthenticated LAN packet 0x" +
                                             std::to_string(pktType) + " from " + endpointIpString(ep));
            return;
        }
    }

    switch (pktType) {
        case kPacketTypeController: {
            if (len != sizeof(ControllerStatePacket)) return;
            ControllerStatePacket pkt;
            std::memcpy(&pkt, data, sizeof(pkt));
            controllerMgr_.handleControllerPacket(pkt, ep, nowMs, nowUs);
            break;
        }
        case kPacketTypeMouse: {
            if (len != sizeof(MouseTrackpadPacket)) return;
            MouseTrackpadPacket pkt;
            std::memcpy(&pkt, data, sizeof(pkt));
            if (controllerMgr_.validateMouseSequence(pkt.client_id, pkt.seq_num, ep, nowMs)) {
                mouseHandler_.handlePacket(pkt);
            }
            break;
        }
        case kPacketTypeHeartbeat: {
            if (len != sizeof(HeartbeatPacket)) return;
            HeartbeatPacket req;
            std::memcpy(&req, data, sizeof(req));
            keyboardHandler_.touchClientActivity(req.client_id, nowMs);
            HeartbeatPacket reply = {};
            controllerMgr_.handleHeartbeatPacket(req, ep, nowMs, reply);
            if (req.client_rtt_ms_x10 > 0) {
                profiler_.recordRttSample(static_cast<float>(req.client_rtt_ms_x10) / 10.0f,
                                          static_cast<float>(reply.packet_loss_per_mille) / 10.0f);
            }
            const bool authReq = authMgr_.requireAuthOnLan();
            const bool isAuthed = !authReq ||
                                  (isEndpointLoopback(ep) && !authMgr_.strictUsbAuth()) ||
                                  authMgr_.isClientAuthenticated(req.client_id);
            reply.transport_flags = static_cast<uint8_t>(
                (reply.transport_flags & ~(kTransportFlagElevated | kTransportFlagAuthRequired | kTransportFlagAuthenticated)) |
                (config_.isElevated ? kTransportFlagElevated : 0u) |
                (authReq ? kTransportFlagAuthRequired : 0u) |
                (isAuthed ? kTransportFlagAuthenticated : 0u));
            sendRawToEndpoint(ep, &reply, sizeof(reply));
            break;
        }
        case kPacketTypeKeyboard: {
            if (len != sizeof(KeyboardEventPacket)) return;
            KeyboardEventPacket pkt;
            std::memcpy(&pkt, data, sizeof(pkt));
            controllerMgr_.touchClientEndpoint(pkt.client_id, ep, nowMs);

            // Always echo KeyboardAckPacket (0x06) immediately, even for UDP retransmissions,
            // so the Android client clears its reliable retry slot on the very first RTT.
            KeyboardAckPacket ack = {};
            ack.packet_type  = kPacketTypeKeyboardAck;
            ack.client_id    = pkt.client_id;
            ack.ack_seq_num  = pkt.seq_num;
            ack.timestamp_ms = pkt.timestamp_ms;
            sendRawToEndpoint(ep, &ack, sizeof(ack));

            if (pkt.event_kind == kKeyEventRequestAdminElevation) {
                const bool wasDup = keyboardHandler_.recordAndCheckDuplicate(pkt.client_id, pkt.seq_num, nowMs);
                if (!wasDup && !config_.isElevated) {
                    std::function<void(ElevationTrigger)> cbCopy;
                    {
                        std::lock_guard<std::mutex> lock(elevCbMtx_);
                        cbCopy = elevationCb_;
                    }
                    if (cbCopy) {
                        cbCopy(pkt.key_code != 0 ? ElevationTrigger::Manual
                                                 : ElevationTrigger::PhoneRequest);
                    }
                }
                break;
            }

            bool wasDup = false;
            keyboardHandler_.handlePacket(pkt, nowMs, wasDup);
            if (!wasDup && !config_.isElevated && pkt.event_kind != kKeyEventReleaseAll) {
                std::function<void(ElevationTrigger)> cbCopy;
                {
                    std::lock_guard<std::mutex> lock(elevCbMtx_);
                    cbCopy = elevationCb_;
                }
                if (cbCopy) cbCopy(ElevationTrigger::TypingPassive);
            }
            break;
        }
        case kPacketTypeClipboard: {
            if (len < sizeof(ClipboardChunkHeader)) return;
            ClipboardChunkHeader hdr = {};
            std::memcpy(&hdr, data, sizeof(hdr));
            if (hdr.payload_len > kClipboardMaxChunkPayload ||
                len != sizeof(ClipboardChunkHeader) + hdr.payload_len) {
                return;
            }
            controllerMgr_.touchClientEndpoint(hdr.client_id, ep, nowMs);

            // Immediately echo ClipboardAckPacket (0x09) so sender clears UDP retry slot
            ClipboardAckPacket ack = {};
            ack.packet_type = kPacketTypeClipboardAck;
            ack.client_id   = hdr.client_id;
            ack.transfer_id = hdr.transfer_id;
            ack.chunk_index = hdr.chunk_index;
            ack.flags       = hdr.flags;
            sendRawToEndpoint(ep, &ack, sizeof(ack));

            std::string completedUtf8;
            uint16_t clipFlags = 0;
            bool wasDup = false;
            if (clipReassembler_.feedChunk(data, len, completedUtf8, clipFlags, wasDup)) {
                std::function<void(const std::string&)> cbCopy;
                {
                    std::lock_guard<std::mutex> lock(clipCbMtx_);
                    cbCopy = clipboardRxCb_;
                }
                if (cbCopy) cbCopy(completedUtf8);
            }
            break;
        }
        case kPacketTypeClipboardAck: {
            if (len != sizeof(ClipboardAckPacket)) return;
            ClipboardAckPacket ack = {};
            std::memcpy(&ack, data, sizeof(ack));
            onClipboardAckReceived(kPacketTypeClipboard, ack.transfer_id, ack.chunk_index);
            break;
        }
        case kPacketTypePairing: {
            if (len != sizeof(PairingHandshakePacket)) return;
            PairingHandshakePacket req = {};
            std::memcpy(&req, data, sizeof(req));
            PairingHandshakePacket reply = {};
            bool newPrompt = false;
            if (authMgr_.handlePairingRequest(req, endpointIpString(ep), nowMs, reply, newPrompt)) {
                sendRawToEndpoint(ep, &reply, sizeof(reply));
                if (newPrompt) {
                    std::function<void(const PendingPairingInfo&)> cbCopy;
                    {
                        std::lock_guard<std::mutex> lock(pairCbMtx_);
                        pendingPairingEp_ = ep;
                        cbCopy = pairingPromptCb_;
                    }
                    const auto info = authMgr_.pendingPairing();
                    appendLog("Pairing request from " + info.deviceName + " [Code: " + info.pinCode + "]");
                    if (cbCopy) cbCopy(info);
                } else if (reply.stage == kPairStageApproved) {
                    appendLog("Authenticated device connected: " + std::string(req.device_name));
                }
            }
            break;
        }
        case kPacketTypeConfigSync: {
            if (len < sizeof(ConfigSyncChunkHeader)) return;
            ConfigSyncChunkHeader hdr = {};
            std::memcpy(&hdr, data, sizeof(hdr));
            if (hdr.payload_len > kConfigSyncMaxChunkPayload ||
                len != sizeof(ConfigSyncChunkHeader) + hdr.payload_len) {
                return;
            }
            controllerMgr_.touchClientEndpoint(hdr.client_id, ep, nowMs);

            ConfigSyncAckPacket ack = {};
            ack.packet_type = kPacketTypeConfigSyncAck;
            ack.client_id   = hdr.client_id;
            ack.transfer_id = hdr.transfer_id;
            ack.chunk_index = hdr.chunk_index;
            ack.flags       = hdr.flags;
            sendRawToEndpoint(ep, &ack, sizeof(ack));

            std::string completedJson;
            uint16_t syncFlags = 0;
            bool wasDup = false;
            if (configSyncReasm_.feedChunk(data, len, completedJson, syncFlags, wasDup)) {
                std::function<void(const std::string&, uint16_t)> cbCopy;
                {
                    std::lock_guard<std::mutex> lock(cfgSyncCbMtx_);
                    cbCopy = configSyncRxCb_;
                }
                if (cbCopy) cbCopy(completedJson, syncFlags);
            }
            break;
        }
        case kPacketTypeConfigSyncAck: {
            if (len != sizeof(ConfigSyncAckPacket)) return;
            ConfigSyncAckPacket ack = {};
            std::memcpy(&ack, data, sizeof(ack));
            onClipboardAckReceived(kPacketTypeConfigSync, ack.transfer_id, ack.chunk_index);
            break;
        }
        case kPacketTypeAudioControl: {
            if (len != sizeof(AudioControlPacket)) return;
            AudioControlPacket pkt = {};
            std::memcpy(&pkt, data, sizeof(pkt));
            controllerMgr_.touchClientEndpoint(pkt.sender_id, ep, nowMs);
            audioBroadcast_.handleControlPacket(pkt.sender_id, pkt);
            break;
        }
        case kPacketTypeAudioFrame: {
            if (len < sizeof(AudioFramePacketHeader)) return;
            AudioFramePacketHeader hdr = {};
            std::memcpy(&hdr, data, sizeof(hdr));
            if (hdr.payload_len > kAudioMaxFramePayload ||
                len != sizeof(AudioFramePacketHeader) + hdr.payload_len) {
                return;
            }
            audioBroadcast_.handleIncomingAudioFrame(hdr.source_id, data, len);
            break;
        }
        case kPacketTypeAudioClock: {
            if (len != sizeof(AudioClockSyncPacket)) return;
            AudioClockSyncPacket req = {};
            std::memcpy(&req, data, sizeof(req));
            const uint64_t txUs = AudioBroadcastEngine::nowMonotonicUs();
            const AudioClockSyncPacket rsp = audioBroadcast_.buildClockSyncReply(req, nowUs, txUs);
            sendRawToEndpoint(ep, &rsp, sizeof(rsp));
            break;
        }
        case kPacketTypeCapability: {
            if (len != sizeof(CapabilityHandshakePacket)) return;
            CapabilityHandshakePacket req = {};
            std::memcpy(&req, data, sizeof(req));
            controllerMgr_.touchClientEndpoint(req.client_id, ep, nowMs);

            const CapabilityHandshakePacket rsp = sysStateMonitor_.buildCapabilityPacket(req.client_id, req.seq_num, true);
            sendRawToEndpoint(ep, &rsp, sizeof(rsp));

            // Immediately push authoritative 0x17 SystemState so Android Deck & Remote match real PC state!
            const SystemStatePacket st = sysStateMonitor_.buildSnapshotPacket(req.client_id);
            sendRawToEndpoint(ep, &st, sizeof(st));
            break;
        }
        case kPacketTypeMirrorCtrl: {
            if (len != sizeof(WindowMirrorControlPacket)) return;
            WindowMirrorControlPacket pkt = {};
            std::memcpy(&pkt, data, sizeof(pkt));
            controllerMgr_.touchClientEndpoint(pkt.client_id, ep, nowMs);
            windowMirror_.handleControlPacket(pkt.client_id, pkt);
            break;
        }
        case kPacketTypePowerCtrl: {
            if (len != sizeof(PowerControlPacket)) return;
            PowerControlPacket req = {};
            std::memcpy(&req, data, sizeof(req));
            controllerMgr_.touchClientEndpoint(req.client_id, ep, nowMs);
            const PowerControlPacket rsp = sysStateMonitor_.handlePowerControl(req, nowMs);
            sendRawToEndpoint(ep, &rsp, sizeof(rsp));
            break;
        }
        case kPacketTypeAuthorityGame: {
            if (len != sizeof(AuthorityMiniGamePacket)) return;
            AuthorityMiniGamePacket req = {};
            std::memcpy(&req, data, sizeof(req));
            const auto out = authorityMgr_.handleCommand(req, nowMs);
            applyAuthorityOutcome(out, &ep);
            break;
        }
        case kPacketTypeAudioProcess: {
            if (len != sizeof(AudioProcessControlPacket)) return;
            AudioProcessControlPacket req = {};
            std::memcpy(&req, data, sizeof(req));
            const auto slots = controllerMgr_.getSlotSnapshots();
            uint8_t slotId = 0;
            uint8_t cid = 0;
            for (const auto& s : slots) {
                if (s.occupied &&
                    ((req.sender_id >= 1 && req.sender_id <= kMaxPlayerSlots && s.slotNumber == req.sender_id) ||
                     s.clientId == req.sender_id)) {
                    slotId = s.slotNumber;
                    cid    = s.clientId;
                    break;
                }
            }
            if (cid == 0) {
                // Fallback match by source IP/port
                const std::string epIp = endpointIpString(ep);
                for (const auto& s : slots) {
                    if (s.occupied && s.endpointLabel.find(epIp) != std::string::npos) {
                        slotId = s.slotNumber;
                        cid    = s.clientId;
                        break;
                    }
                }
            }
            if (cid == 0) return;
            const bool isAuth = authorityMgr_.isAuthority(slotId);
            audioBroadcast_.handleProcessControlPacket(cid, slotId, isAuth, req);
            break;
        }
        case kPacketTypeRemoteAction: {
            if (len != sizeof(RemoteActionPacket)) return;
            RemoteActionPacket pkt = {};
            std::memcpy(&pkt, data, sizeof(pkt));
            controllerMgr_.touchClientEndpoint(pkt.client_id, ep, nowMs);

            uint8_t stateFlags = 0;
            bool wasDup = false;
            mediaHandler_.handlePacket(pkt, nowMs, stateFlags, wasDup);

            // Echo 0x08 reply with latest Core Audio Mic Mute state (doubles as reliable UDP ACK!)
            RemoteActionPacket reply = pkt;
            reply.state_flags = stateFlags;
            sendRawToEndpoint(ep, &reply, sizeof(reply));
            break;
        }
        case kPacketTypeActionMacro: {
            if (len < sizeof(ActionMacroHeader)) return;
            ActionMacroHeader hdr = {};
            std::memcpy(&hdr, data, sizeof(hdr));
            if (hdr.payload_len > kMacroMaxPayloadBytes ||
                len != sizeof(ActionMacroHeader) + hdr.payload_len) {
                return;
            }
            controllerMgr_.touchClientEndpoint(hdr.client_id, ep, nowMs);

            const char* payloadPtr = (hdr.payload_len > 0)
                ? reinterpret_cast<const char*>(data + sizeof(ActionMacroHeader))
                : nullptr;
            bool wasDup = false;
            const uint8_t statusFlags = macroExecutor_.handlePacket(hdr, payloadPtr, nowMs, wasDup);

            ActionMacroAckPacket ack = {};
            ack.packet_type  = kPacketTypeMacroAck;
            ack.client_id    = hdr.client_id;
            ack.ack_seq_num  = hdr.seq_num;
            ack.status_flags = statusFlags;
            sendRawToEndpoint(ep, &ack, sizeof(ack));
            break;
        }
        case kPacketTypeDiscoveryReq: {
            if (len != sizeof(DiscoveryRequestPacket)) return;
            DiscoveryRequestPacket req;
            std::memcpy(&req, data, sizeof(req));
            if (std::memcmp(req.magic, kDiscoveryMagic, 4) != 0) return;

            DiscoveryResponsePacket rsp = {};
            rsp.packet_type      = kPacketTypeDiscoveryRsp;
            std::memcpy(rsp.magic, kDiscoveryMagic, 4);
            rsp.version          = kProtocolVersion;
            rsp.tcp_enabled      = (tcpListen_ != INVALID_SOCKET) ? 1 : 0;
            rsp.active_slots     = controllerMgr_.activeSlotCount();
            rsp.udp_port         = config_.port;
            rsp.tcp_port         = config_.port;
            rsp.default_emu_mode = static_cast<uint8_t>(controllerMgr_.defaultMode());
            std::strncpy(rsp.host_name, hostName_.c_str(), sizeof(rsp.host_name) - 1);

            sendRawToEndpoint(ep, &rsp, sizeof(rsp));
            break;
        }
        default:
            break;
    }
}

void NetworkServer::sendHapticFeedback(const ClientEndpoint& ep, const HapticFeedbackPacket& pkt) {
    sendRawToEndpoint(ep, &pkt, sizeof(pkt));
}

void NetworkServer::sendRawToEndpoint(const ClientEndpoint& ep, const void* data, int len) {
    profiler_.recordTxPacket(monotonicMs());
    std::lock_guard<std::mutex> lock(sendMtx_);
    if (ep.kind == TransportKind::Udp) {
        SOCKET outSock = ep.udpReplySocket;
        if (outSock == INVALID_SOCKET) {
            outSock = (!physicalUdp_.empty()) ? physicalUdp_.front().sock : wildcardUdp_;
        }
        if (outSock != INVALID_SOCKET) {
            sendto(outSock, reinterpret_cast<const char*>(data), len, 0,
                   reinterpret_cast<const sockaddr*>(&ep.udpAddr), sizeof(ep.udpAddr));
        }
    } else if (ep.kind == TransportKind::Tcp) {
        for (const auto& c : tcpClients_) {
            if (c.sock == ep.tcpSocket && c.sock != INVALID_SOCKET) {
                send(c.sock, reinterpret_cast<const char*>(data), len, 0);
                break;
            }
        }
    } else if (ep.kind == TransportKind::UsbAoa) {
        usbAoa_.sendRawBytes(reinterpret_cast<const uint8_t*>(data), static_cast<std::size_t>(len));
    }
}

std::array<SlotSnapshot, kMaxPlayerSlots> NetworkServer::getSlotSnapshots() const {
    return controllerMgr_.getSlotSnapshots();
}

NetworkEnvironmentReport NetworkServer::getNetworkReport() const {
    std::lock_guard<std::mutex> lock(netReportMtx_);
    return netReport_;
}

std::vector<std::string> NetworkServer::getRecentLogs() const {
    std::lock_guard<std::mutex> lock(logMtx_);
    return std::vector<std::string>(recentLogs_.begin(), recentLogs_.end());
}

void NetworkServer::requestSlotModeSwitch(uint8_t slotIndex, EmulationMode newMode) {
    controllerMgr_.queueSlotModeSwitch(slotIndex, newMode);
}

void NetworkServer::requestNetworkRebind(const char* reason) {
    if (reason && *reason) {
        appendLog(std::string("Re-binding physical interfaces (") + reason + ")...");
    }
    pendingRebindAtMs_.store(monotonicMs() + 10, std::memory_order_release);
}

void NetworkServer::appendLog(const std::string& line) {
    DiagLog::instance().info("Server", line);
    std::lock_guard<std::mutex> lock(logMtx_);
    recentLogs_.push_back(line);
    if (recentLogs_.size() > 16) recentLogs_.pop_front();
}

void NetworkServer::requestDsuToggle(bool enable) {
    pendingDsuToggle_.store(enable ? 1 : -1, std::memory_order_release);
}

void NetworkServer::setElevationCallback(std::function<void(ElevationTrigger trigger)> cb) {
    std::lock_guard<std::mutex> lock(elevCbMtx_);
    elevationCb_ = std::move(cb);
}

void NetworkServer::setClipboardReceivedCallback(std::function<void(const std::string& utf8)> cb) {
    std::lock_guard<std::mutex> lock(clipCbMtx_);
    clipboardRxCb_ = std::move(cb);
}

void NetworkServer::setPairingPromptCallback(std::function<void(const PendingPairingInfo& info)> cb) {
    std::lock_guard<std::mutex> lock(pairCbMtx_);
    pairingPromptCb_ = std::move(cb);
}

void NetworkServer::setConfigSyncReceivedCallback(std::function<void(const std::string& utf8Json, uint16_t flags)> cb) {
    std::lock_guard<std::mutex> lock(cfgSyncCbMtx_);
    configSyncRxCb_ = std::move(cb);
}

void NetworkServer::setAudioAlertCallback(std::function<void(const std::string& key, int severity, const std::string& msg)> cb) {
    std::lock_guard<std::mutex> lock(audioAlertCbMtx_);
    audioAlertCb_ = std::move(cb);
}

bool NetworkServer::resolvePendingPairing(bool allow) {
    uint8_t clientId = 0;
    PairingHandshakePacket reply = {};
    if (!authMgr_.resolvePendingPairing(allow, clientId, reply)) return false;

    ClientEndpoint epCopy = {};
    {
        std::lock_guard<std::mutex> lock(pairCbMtx_);
        epCopy = pendingPairingEp_;
    }
    sendRawToEndpoint(epCopy, &reply, sizeof(reply));
    appendLog(allow ? "Paired & trusted device: " + std::string(reply.device_name)
                    : "Denied pairing request: " + std::string(reply.device_name));
    return true;
}

int NetworkServer::sendConfigSyncToClients(const std::string& utf8Json, uint16_t flags) {
    if (utf8Json.empty()) return 0;
    const auto slots = controllerMgr_.getSlotSnapshots();
    const auto endpoints = controllerMgr_.getActiveEndpoints();
    if (endpoints.empty()) return 0;

    std::lock_guard<std::mutex> lock(outClipMtx_);
    ++outClipTransferId_;
    if (outClipTransferId_ == 0) outClipTransferId_ = 1;

    int targetCount = 0;
    for (std::size_t sIdx = 0; sIdx < endpoints.size(); ++sIdx) {
        const auto& ep = endpoints[sIdx];
        uint8_t cid = 0;
        for (const auto& s : slots) {
            if (s.occupied) { cid = s.clientId; break; }
        }
        auto chunks = ConfigBackupManager::chunkConfigSyncUtf8(utf8Json, cid, outClipTransferId_, flags);
        for (uint16_t idx = 0; idx < static_cast<uint16_t>(chunks.size()); ++idx) {
            if (outClipQueue_.size() >= 256) outClipQueue_.pop_front();
            PendingOutClipChunk item;
            item.ep          = ep;
            item.packetType  = kPacketTypeConfigSync;
            item.transferId  = outClipTransferId_;
            item.chunkIndex  = idx;
            item.retriesLeft = (ep.kind == TransportKind::Tcp) ? 1 : 4;
            item.nextSendMs  = 0;
            std::vector<uint8_t> wrapped;
            if (cid != 0 && authMgr_.wrapOutboundForClient(cid, chunks[idx].data(), chunks[idx].size(), wrapped)) {
                item.bytes = std::move(wrapped);
            } else {
                item.bytes = chunks[idx];
            }
            outClipQueue_.push_back(std::move(item));
        }
        ++targetCount;
    }
    return targetCount;
}

NetworkProfilerSnapshot NetworkServer::getProfilerSnapshot() const {
    const auto slots = controllerMgr_.getSlotSnapshots();
    bool anyUsb = false;
    for (const auto& s : slots) {
        if (s.occupied && s.isUsb) { anyUsb = true; break; }
    }
    const auto env = getNetworkReport();
    auto snap = profiler_.snapshot(anyUsb, env.tunVpnDetected);
    snap.outOfOrderCount += controllerMgr_.outOfOrderCount();
    return snap;
}

int NetworkServer::sendClipboardTextToClients(const std::string& utf8, bool isAutoSync) {
    if (utf8.empty()) return 0;
    const auto endpoints = controllerMgr_.getActiveEndpoints();
    if (endpoints.empty()) return 0;

    std::lock_guard<std::mutex> lock(outClipMtx_);
    ++outClipTransferId_;
    if (outClipTransferId_ == 0) outClipTransferId_ = 1;
    const uint16_t flags = static_cast<uint16_t>(
        kClipboardFlagPcToPhone | (isAutoSync ? kClipboardFlagAutoSync : 0u));

    auto chunks = chunkClipboardUtf8(utf8, 0, outClipTransferId_, flags);
    for (const auto& ep : endpoints) {
        for (uint16_t idx = 0; idx < static_cast<uint16_t>(chunks.size()); ++idx) {
            if (outClipQueue_.size() >= 192) {
                outClipQueue_.pop_front();
            }
            PendingOutClipChunk item;
            item.ep          = ep;
            item.transferId  = outClipTransferId_;
            item.chunkIndex  = idx;
            item.retriesLeft = (ep.kind == TransportKind::Tcp) ? 1 : 4;
            item.nextSendMs  = 0;
            item.bytes       = chunks[idx];
            outClipQueue_.push_back(std::move(item));
        }
    }
    return static_cast<int>(endpoints.size());
}

void NetworkServer::tickOutboundClipboard(uint64_t nowMs) {
    std::vector<std::pair<ClientEndpoint, std::vector<uint8_t>>> toSend;
    {
        std::lock_guard<std::mutex> lock(outClipMtx_);
        if (outClipQueue_.empty()) return;
        toSend.reserve(4);
        int sentThisTick = 0;
        for (auto it = outClipQueue_.begin(); it != outClipQueue_.end() && sentThisTick < 4; ) {
            if (nowMs >= it->nextSendMs) {
                toSend.emplace_back(it->ep, it->bytes);
                ++sentThisTick;
                if (it->retriesLeft <= 1) {
                    it = outClipQueue_.erase(it);
                } else {
                    --it->retriesLeft;
                    it->nextSendMs = nowMs + 40;
                    ++it;
                }
            } else {
                ++it;
            }
        }
    }
    for (const auto& pair : toSend) {
        sendRawToEndpoint(pair.first, pair.second.data(), static_cast<int>(pair.second.size()));
    }
}

void NetworkServer::onClipboardAckReceived(uint8_t packetType, uint16_t transferId, uint16_t chunkIndex) {
    std::lock_guard<std::mutex> lock(outClipMtx_);
    for (auto it = outClipQueue_.begin(); it != outClipQueue_.end(); ) {
        if (it->packetType == packetType && it->transferId == transferId && it->chunkIndex == chunkIndex) {
            it = outClipQueue_.erase(it);
        } else {
            ++it;
        }
    }
}

void NetworkServer::tickRacingTelemetry(uint64_t nowMs) {
    const auto subs = controllerMgr_.getRacingSubscribers();
    racingTel_.syncActiveState(!subs.empty());
    if (subs.empty()) return;

    RacingTelemetryPacket pkt = {};
    if (racingTel_.pollAndBuildPacket(nowMs, pkt)) {
        // Tier 3 live FPS fallback: record real F1/Forza telemetry cadence inside FpsMonitor
        if ((pkt.flags & kRacingFlagTelemetryActive) != 0) {
            sysMonitor_.notifyRacingTelemetryFrame(0);
        }
        for (const auto& s : subs) {
            pkt.client_id = s.clientId;
            sendRawToEndpoint(s.endpoint, &pkt, sizeof(pkt));
        }
    }
}

void NetworkServer::releaseAllKeyboardKeys() {
    keyboardHandler_.releaseAll();
}

void NetworkServer::broadcastProfileHint(const ActiveProfileHintPacket& pkt) {
    const auto endpoints = controllerMgr_.getActiveEndpoints();
    for (const auto& ep : endpoints) {
        sendRawToEndpoint(ep, &pkt, sizeof(pkt));
    }
}

void NetworkServer::tickSystemMonitor(uint64_t nowMs) {
    // v2.8.1 Fix 2: Stream 0x0B SystemTelemetryPacket continuously at 1-2 Hz whenever ANY
    // Android client is connected (not only when full-screen PC Monitor is open) so Tab 2
    // Stand live curves scroll smoothly in real time!
    const auto recipients = controllerMgr_.getAllTelemetryRecipients();
    if (recipients.empty()) {
        sysMonitor_.setSubscription(false, false);
        specsSentClientIds_.fill(0);
        return;
    }

    bool any2Hz = false;
    for (const auto& s : recipients) {
        if (s.highRate2Hz) {
            any2Hz = true;
            break;
        }
    }
    sysMonitor_.setSubscription(true, any2Hz);

    // Send 256-byte SystemSpecsPacket (0x0E) once on initial connect AND whenever active foreground app changes!
    bool needSpecsBroadcast = false;
    const std::string curApp = windowWatcher_.lastForegroundExe();
    if (lastSpecsCheckMs_ == 0 || (nowMs - lastSpecsCheckMs_) >= 500ULL) {
        lastSpecsCheckMs_ = nowMs;
        if (curApp != lastSpecsActiveApp_) {
            lastSpecsActiveApp_ = curApp;
            needSpecsBroadcast = true;
        }
    }
    if (!needSpecsBroadcast) {
        for (const auto& s : recipients) {
            bool seen = false;
            for (uint8_t id : specsSentClientIds_) {
                if (id == s.clientId) { seen = true; break; }
            }
            if (!seen) { needSpecsBroadcast = true; break; }
        }
    }
    if (needSpecsBroadcast) {
        SystemSpecsPacket specs = sysMonitor_.collectSystemSpecs(++specsEmitSeq_, curApp);
        specsSentClientIds_.fill(0);
        std::size_t idx = 0;
        for (const auto& s : recipients) {
            specs.client_id = s.clientId;
            sendRawToEndpoint(s.endpoint, &specs, sizeof(specs));
            if (idx < specsSentClientIds_.size()) specsSentClientIds_[idx++] = s.clientId;
        }
    }

    const uint64_t emitIntervalMs = any2Hz ? 500ULL : 1000ULL;
    if (lastTelemetryEmitMs_ != 0 && (nowMs - lastTelemetryEmitMs_) < emitIntervalMs) {
        return;
    }
    lastTelemetryEmitMs_ = nowMs;

    SystemTelemetryPacket pkt = sysMonitor_.latestSnapshot();
    if (pkt.packet_type != kPacketTypeSysTelemetry) {
        pkt = sysMonitor_.collectSampleNow(++telemetryEmitSeq_, static_cast<uint32_t>(nowMs & 0xFFFFFFFFULL));
    } else {
        pkt.seq_num      = ++telemetryEmitSeq_;
        pkt.timestamp_ms = static_cast<uint32_t>(nowMs & 0xFFFFFFFFULL);
    }
    pkt.flags |= kTelemetryFlagSubscribed;

    for (const auto& s : recipients) {
        pkt.client_id = s.clientId;
        sendRawToEndpoint(s.endpoint, &pkt, sizeof(pkt));
    }
}

void NetworkServer::onUipiInputBlocked() noexcept {
    const uint64_t nowMs = monotonicMs();
    lastUipiBlockedMs_.store(nowMs, std::memory_order_release);
    if (!config_.isElevated && (lastUipiLogMs_ == 0 || (nowMs - lastUipiLogMs_) >= 5000)) {
        lastUipiLogMs_ = nowMs;
        appendLog("Input blocked by Windows UIPI (Admin window focused) — click Run as Admin.");
    }
}

bool NetworkServer::isUipiRecentlyBlocked() const noexcept {
    if (config_.isElevated) return false;
    const uint64_t lastMs = lastUipiBlockedMs_.load(std::memory_order_acquire);
    if (lastMs == 0) return false;
    const uint64_t nowMs = monotonicMs();
    return (nowMs >= lastMs) && ((nowMs - lastMs) < 8000);
}

VOID NETIOAPI_API_ NetworkServer::onIpInterfaceChanged(
    PVOID CallerContext,
    PMIB_IPINTERFACE_ROW /*Row*/,
    MIB_NOTIFICATION_TYPE /*NotificationType*/) {
    auto* self = static_cast<NetworkServer*>(CallerContext);
    if (!self) return;
    // Debounce rapid bursts of Windows adapter/VPN events (~300ms)
    self->pendingRebindAtMs_.store(monotonicMs() + kRebindDebounceMs, std::memory_order_release);
}

void NetworkServer::stop() {
    if (ifNotifyHandle_ != nullptr) {
        CancelMibChangeNotify2(ifNotifyHandle_);
        ifNotifyHandle_ = nullptr;
    }

    windowWatcher_.stop();
    macroExecutor_.stop();
    sysMonitor_.stop();
    windowMirror_.stopMirror(false);
    sysStateMonitor_.stop();
    audioBroadcast_.stopBroadcast();
    usbAoa_.stop();
    controllerMgr_.shutdown();
    mouseHandler_.releaseAllButtons();
    keyboardHandler_.releaseAll();
    dsuServer_.stop();
    dsuEnabledRuntime_.store(false, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lock(outClipMtx_);
        outClipQueue_.clear();
    }

    for (auto& c : tcpClients_) {
        if (c.sock != INVALID_SOCKET) {
            closesocket(c.sock);
            c.sock  = INVALID_SOCKET;
            c.rxLen = 0;
        }
    }
    if (tcpListen_ != INVALID_SOCKET) {
        closesocket(tcpListen_);
        tcpListen_ = INVALID_SOCKET;
    }
    closeAllUdpSockets();

    if (wsaInit_) {
        WSACleanup();
        wsaInit_ = false;
    }
}

} // namespace apexpad

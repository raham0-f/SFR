#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace apexpad {

struct UsbAoaStatus {
    bool        winUsbDllLoaded  = false;
    bool        connected        = false;
    bool        mtpLockDetected  = false;
    uint16_t    aoaProtocolVer   = 0;
    std::string statusText       = "Idle";
};

// ============================================================================
// Tier B: Native Windows Android Open Accessory (AOA 1.0 / 2.0) Raw Bulk Transport
//  - Dynamically loads native `winusb.dll` via LoadLibraryW + GetProcAddress
//    (ZERO external libusb.dll dependency!).
//  - Supports AOA EP0 requests (51 Get Protocol, 52 Send Strings, 53 Start Accessory)
//    and Google AOA bulk IN/OUT pipes (VID 0x18D1, PID 0x2D00/0x2D01).
//  - Honest MTP Lock Diagnostics: cleanly detects when Windows WUDFWpdMtp claims
//    the phone and logs actionable guidance without crashing or hanging.
// ============================================================================
class UsbAoaTransport {
public:
    static constexpr uint16_t kGoogleVid          = 0x18D1;
    static constexpr uint16_t kAoaPidAccessory    = 0x2D00;
    static constexpr uint16_t kAoaPidAccessoryAdb = 0x2D01;

    static constexpr uint8_t  kAoaReqGetProtocol  = 51;
    static constexpr uint8_t  kAoaReqSendString   = 52;
    static constexpr uint8_t  kAoaReqStart        = 53;

    static constexpr const char* kAoaManufacturer = "SFR";
    static constexpr const char* kAoaModel        = "SFR-Link";
    static constexpr const char* kAoaDescription  = "SFR Ultra-Low-Latency USB Link";
    static constexpr const char* kAoaVersion      = "2.9";
    static constexpr const char* kAoaUri          = "https://sfr.local";
    static constexpr const char* kAoaSerial       = "SFR-001";

    using FrameCallback = std::function<void(const uint8_t* data, std::size_t len)>;

    UsbAoaTransport() = default;
    ~UsbAoaTransport();

    UsbAoaTransport(const UsbAoaTransport&) = delete;
    UsbAoaTransport& operator=(const UsbAoaTransport&) = delete;

    void start(FrameCallback onFrameReceived);
    void stop();
    bool sendRawBytes(const uint8_t* data, std::size_t len);

    UsbAoaStatus getStatus() const;
    bool isConnected() const noexcept { return connected_.load(std::memory_order_acquire); }

    // Pure unit-testable AOA helpers
    static bool isGoogleAoaVidPid(uint16_t vid, uint16_t pid) noexcept;
    static std::vector<uint8_t> formatAoaStringPayload(const std::string& text);
    static bool detectWindowsMtpPhonePresent();

private:
    struct WinUsbApi;
    void workerLoop();
    bool tryOpenAndPumpAoaDevice(WinUsbApi& api);
    void closeActiveHandles(WinUsbApi& api);

    FrameCallback onFrame_;
    std::atomic<bool> running_{false};
    std::atomic<bool> connected_{false};
    std::thread workerThread_;

    mutable std::mutex statusMtx_;
    UsbAoaStatus status_;

    std::mutex txMtx_;
    void* activeFileHandle_   = nullptr;
    void* activeWinUsbHandle_ = nullptr;
    uint8_t bulkInPipeId_     = 0;
    uint8_t bulkOutPipeId_    = 0;
    bool    loggedMtpOnce_    = false;
};

} // namespace apexpad

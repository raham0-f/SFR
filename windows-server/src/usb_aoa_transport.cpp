#include "usb_aoa_transport.h"
#include "diag_log.h"
#include "protocol.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <setupapi.h>

#include <algorithm>
#include <cctype>
#include <cstring>

namespace apexpad {

namespace {

// Standard GUID_DEVINTERFACE_USB_DEVICE {A5DCBF10-6530-11D2-901F-00C04FB951ED}
constexpr GUID kGuidDevInterfaceUsbDevice = {
    0xA5DCBF10, 0x6530, 0x11D2, {0x90, 0x1F, 0x00, 0xC0, 0x4F, 0xB9, 0x51, 0xED}
};

// Standard GUID_DEVCLASS_WPD (Windows Portable Devices / MTP) {EEC5AD98-8080-425F-922A-DABF3DE3F69A}
constexpr GUID kGuidDevClassWpd = {
    0xEEC5AD98, 0x8080, 0x425F, {0x92, 0x2A, 0xDA, 0xBF, 0x3D, 0xE3, 0xF6, 0x9A}
};

#pragma pack(push, 1)
struct LocalWinUsbSetupPacket {
    uint8_t  RequestType;
    uint8_t  Request;
    uint16_t Value;
    uint16_t Index;
    uint16_t Length;
};

struct LocalUsbInterfaceDescriptor {
    uint8_t bLength;
    uint8_t bDescriptorType;
    uint8_t bInterfaceNumber;
    uint8_t bAlternateSetting;
    uint8_t bNumEndpoints;
    uint8_t bInterfaceClass;
    uint8_t bInterfaceSubClass;
    uint8_t bInterfaceProtocol;
    uint8_t iInterface;
};

struct LocalWinUsbPipeInfo {
    uint32_t PipeType; // 2 == UsbdPipeTypeBulk
    uint8_t  PipeId;
    uint16_t MaximumPacketSize;
    uint8_t  Interval;
};
#pragma pack(pop)

constexpr uint32_t kUsbdPipeTypeBulk = 2;

using WinUsbInitializeFn = BOOL(WINAPI*)(HANDLE, void**);
using WinUsbFreeFn = BOOL(WINAPI*)(void*);
using WinUsbControlTransferFn = BOOL(WINAPI*)(void*, LocalWinUsbSetupPacket, uint8_t*, ULONG, ULONG*, LPOVERLAPPED);
using WinUsbQueryInterfaceSettingsFn = BOOL(WINAPI*)(void*, uint8_t, LocalUsbInterfaceDescriptor*);
using WinUsbQueryPipeFn = BOOL(WINAPI*)(void*, uint8_t, uint8_t, LocalWinUsbPipeInfo*);
using WinUsbReadPipeFn = BOOL(WINAPI*)(void*, uint8_t, uint8_t*, ULONG, ULONG*, LPOVERLAPPED);
using WinUsbWritePipeFn = BOOL(WINAPI*)(void*, uint8_t, uint8_t*, ULONG, ULONG*, LPOVERLAPPED);
using WinUsbSetPipePolicyFn = BOOL(WINAPI*)(void*, uint8_t, ULONG, ULONG, void*);

std::string toLowerStr(std::string s) {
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

bool parseVidPidFromPath(const std::string& lowerPath, uint16_t& outVid, uint16_t& outPid) {
    const std::size_t vPos = lowerPath.find("vid_");
    const std::size_t pPos = lowerPath.find("pid_");
    if (vPos == std::string::npos || pPos == std::string::npos) return false;
    if (vPos + 8 > lowerPath.size() || pPos + 8 > lowerPath.size()) return false;
    try {
        outVid = static_cast<uint16_t>(std::stoul(lowerPath.substr(vPos + 4, 4), nullptr, 16));
        outPid = static_cast<uint16_t>(std::stoul(lowerPath.substr(pPos + 4, 4), nullptr, 16));
        return true;
    } catch (...) {
        return false;
    }
}

std::vector<std::wstring> enumerateUsbDevicePaths() {
    std::vector<std::wstring> paths;
    HDEVINFO hDevInfo = SetupDiGetClassDevsW(
        &kGuidDevInterfaceUsbDevice, nullptr, nullptr, DIGCF_PRESENT | DIGCF_DEVICEINTERFACE);
    if (hDevInfo == INVALID_HANDLE_VALUE) return paths;

    SP_DEVICE_INTERFACE_DATA ifData = {};
    ifData.cbSize = sizeof(ifData);
    for (DWORD idx = 0; SetupDiEnumDeviceInterfaces(hDevInfo, nullptr, &kGuidDevInterfaceUsbDevice, idx, &ifData); ++idx) {
        DWORD reqSize = 0;
        SetupDiGetDeviceInterfaceDetailW(hDevInfo, &ifData, nullptr, 0, &reqSize, nullptr);
        if (reqSize == 0 || reqSize > 4096) continue;
        std::vector<uint8_t> detailBuf(reqSize);
        auto* detail = reinterpret_cast<SP_DEVICE_INTERFACE_DETAIL_DATA_W*>(detailBuf.data());
        detail->cbSize = sizeof(SP_DEVICE_INTERFACE_DETAIL_DATA_W);
        if (SetupDiGetDeviceInterfaceDetailW(hDevInfo, &ifData, detail, reqSize, nullptr, nullptr)) {
            paths.emplace_back(detail->DevicePath);
        }
    }
    SetupDiDestroyDeviceInfoList(hDevInfo);
    return paths;
}

} // namespace

struct UsbAoaTransport::WinUsbApi {
    HMODULE                       hMod = nullptr;
    WinUsbInitializeFn            init = nullptr;
    WinUsbFreeFn                  free = nullptr;
    WinUsbControlTransferFn       ctrl = nullptr;
    WinUsbQueryInterfaceSettingsFn queryIf = nullptr;
    WinUsbQueryPipeFn             queryPipe = nullptr;
    WinUsbReadPipeFn              readPipe = nullptr;
    WinUsbWritePipeFn             writePipe = nullptr;
    WinUsbSetPipePolicyFn         setPipePolicy = nullptr;

    bool load() {
        hMod = LoadLibraryW(L"winusb.dll");
        if (!hMod) return false;
        init          = reinterpret_cast<WinUsbInitializeFn>(reinterpret_cast<void*>(GetProcAddress(hMod, "WinUsb_Initialize")));
        free          = reinterpret_cast<WinUsbFreeFn>(reinterpret_cast<void*>(GetProcAddress(hMod, "WinUsb_Free")));
        ctrl          = reinterpret_cast<WinUsbControlTransferFn>(reinterpret_cast<void*>(GetProcAddress(hMod, "WinUsb_ControlTransfer")));
        queryIf       = reinterpret_cast<WinUsbQueryInterfaceSettingsFn>(reinterpret_cast<void*>(GetProcAddress(hMod, "WinUsb_QueryInterfaceSettings")));
        queryPipe     = reinterpret_cast<WinUsbQueryPipeFn>(reinterpret_cast<void*>(GetProcAddress(hMod, "WinUsb_QueryPipe")));
        readPipe      = reinterpret_cast<WinUsbReadPipeFn>(reinterpret_cast<void*>(GetProcAddress(hMod, "WinUsb_ReadPipe")));
        writePipe     = reinterpret_cast<WinUsbWritePipeFn>(reinterpret_cast<void*>(GetProcAddress(hMod, "WinUsb_WritePipe")));
        setPipePolicy = reinterpret_cast<WinUsbSetPipePolicyFn>(reinterpret_cast<void*>(GetProcAddress(hMod, "WinUsb_SetPipePolicy")));
        return init && free && ctrl && queryIf && queryPipe && readPipe && writePipe;
    }

    ~WinUsbApi() {
        if (hMod) FreeLibrary(hMod);
    }
};

UsbAoaTransport::~UsbAoaTransport() {
    stop();
}

bool UsbAoaTransport::isGoogleAoaVidPid(uint16_t vid, uint16_t pid) noexcept {
    return vid == kGoogleVid && (pid == kAoaPidAccessory || pid == kAoaPidAccessoryAdb);
}

std::vector<uint8_t> UsbAoaTransport::formatAoaStringPayload(const std::string& text) {
    std::vector<uint8_t> out;
    out.reserve(text.size() + 1);
    out.insert(out.end(), text.begin(), text.end());
    out.push_back(0); // AOA requires null-terminated UTF-8 C-string!
    return out;
}

bool UsbAoaTransport::detectWindowsMtpPhonePresent() {
    HDEVINFO hDev = SetupDiGetClassDevsW(&kGuidDevClassWpd, nullptr, nullptr, DIGCF_PRESENT);
    if (hDev == INVALID_HANDLE_VALUE) return false;
    SP_DEVINFO_DATA devData = {};
    devData.cbSize = sizeof(devData);
    bool found = false;
    for (DWORD i = 0; SetupDiEnumDeviceInfo(hDev, i, &devData); ++i) {
        wchar_t svc[128] = {};
        if (SetupDiGetDeviceRegistryPropertyW(
                hDev, &devData, SPDRP_SERVICE, nullptr,
                reinterpret_cast<PBYTE>(svc), sizeof(svc), nullptr)) {
            const std::string low = toLowerStr(wideToUtf8(svc));
            if (low.find("wudfwpdmtp") != std::string::npos || low.find("wpdusb") != std::string::npos) {
                found = true;
                break;
            }
        }
    }
    SetupDiDestroyDeviceInfoList(hDev);
    return found;
}

void UsbAoaTransport::start(FrameCallback onFrameReceived) {
    if (running_.exchange(true, std::memory_order_acq_rel)) return;
    onFrame_ = std::move(onFrameReceived);
    workerThread_ = std::thread(&UsbAoaTransport::workerLoop, this);
}

void UsbAoaTransport::stop() {
    if (!running_.exchange(false, std::memory_order_acq_rel)) return;
    {
        std::lock_guard<std::mutex> lk(txMtx_);
        if (activeFileHandle_) {
            CancelIoEx(reinterpret_cast<HANDLE>(activeFileHandle_), nullptr);
        }
    }
    if (workerThread_.joinable()) {
        workerThread_.join();
    }
}

UsbAoaStatus UsbAoaTransport::getStatus() const {
    std::lock_guard<std::mutex> lk(statusMtx_);
    return status_;
}

bool UsbAoaTransport::sendRawBytes(const uint8_t* data, std::size_t len) {
    if (!data || len == 0 || !connected_.load(std::memory_order_acquire)) return false;
    std::lock_guard<std::mutex> lk(txMtx_);
    if (!activeWinUsbHandle_ || bulkOutPipeId_ == 0) return false;
    HMODULE hMod = GetModuleHandleW(L"winusb.dll");
    if (!hMod) return false;
    auto writeFn = reinterpret_cast<WinUsbWritePipeFn>(
        reinterpret_cast<void*>(GetProcAddress(hMod, "WinUsb_WritePipe")));
    if (!writeFn) return false;

    ULONG written = 0;
    const BOOL ok = writeFn(activeWinUsbHandle_, bulkOutPipeId_,
                            const_cast<uint8_t*>(data), static_cast<ULONG>(len), &written, nullptr);
    return ok && (written == len);
}

void UsbAoaTransport::closeActiveHandles(WinUsbApi& api) {
    std::lock_guard<std::mutex> lk(txMtx_);
    connected_.store(false, std::memory_order_release);
    if (activeWinUsbHandle_ && api.free) {
        api.free(activeWinUsbHandle_);
    }
    activeWinUsbHandle_ = nullptr;
    if (activeFileHandle_) {
        CloseHandle(reinterpret_cast<HANDLE>(activeFileHandle_));
        activeFileHandle_ = nullptr;
    }
    bulkInPipeId_  = 0;
    bulkOutPipeId_ = 0;
}

bool UsbAoaTransport::tryOpenAndPumpAoaDevice(WinUsbApi& api) {
    const auto paths = enumerateUsbDevicePaths();
    for (const auto& wp : paths) {
        if (!running_.load(std::memory_order_acquire)) return false;
        const std::string low = toLowerStr(wideToUtf8(wp.c_str()));
        uint16_t vid = 0, pid = 0;
        if (!parseVidPidFromPath(low, vid, pid)) continue;

        const bool alreadyAoa = isGoogleAoaVidPid(vid, pid);
        HANDLE hFile = CreateFileW(wp.c_str(), GENERIC_READ | GENERIC_WRITE,
                                   FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr,
                                   OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OVERLAPPED, nullptr);
        if (hFile == INVALID_HANDLE_VALUE) continue;

        void* hWinUsb = nullptr;
        if (!api.init(hFile, &hWinUsb) || !hWinUsb) {
            CloseHandle(hFile);
            continue;
        }

        if (!alreadyAoa) {
            // Probe AOA 2.0 EP0: Request 51 (Get Protocol)
            LocalWinUsbSetupPacket sp = {};
            sp.RequestType = 0xC0; // Vendor IN Device
            sp.Request     = kAoaReqGetProtocol;
            sp.Value       = 0;
            sp.Index       = 0;
            sp.Length      = 2;
            uint8_t verBuf[2] = {};
            ULONG xfer = 0;
            if (api.ctrl(hWinUsb, sp, verBuf, 2, &xfer, nullptr) && xfer == 2) {
                const uint16_t protoVer = static_cast<uint16_t>(verBuf[0] | (verBuf[1] << 8));
                if (protoVer >= 1) {
                    // Request 52: Send AOA identification strings
                    const char* strs[6] = {
                        kAoaManufacturer, kAoaModel, kAoaDescription,
                        kAoaVersion, kAoaUri, kAoaSerial
                    };
                    for (uint16_t idx = 0; idx < 6; ++idx) {
                        auto payload = formatAoaStringPayload(strs[idx]);
                        LocalWinUsbSetupPacket s2 = {};
                        s2.RequestType = 0x40; // Vendor OUT Device
                        s2.Request     = kAoaReqSendString;
                        s2.Value       = 0;
                        s2.Index       = idx;
                        s2.Length      = static_cast<uint16_t>(payload.size());
                        ULONG tx = 0;
                        api.ctrl(hWinUsb, s2, payload.data(), static_cast<ULONG>(payload.size()), &tx, nullptr);
                    }
                    // Request 53: Start Accessory Mode -> phone re-enumerates as VID_18D1 PID_2D00/2D01!
                    LocalWinUsbSetupPacket s3 = {};
                    s3.RequestType = 0x40;
                    s3.Request     = kAoaReqStart;
                    ULONG tx3 = 0;
                    api.ctrl(hWinUsb, s3, nullptr, 0, &tx3, nullptr);
                    DiagLog::instance().info("USB-AOA", "Sent AOA v" + std::to_string(protoVer) +
                                                            " switch command; waiting for accessory re-enumeration");
                    {
                        std::lock_guard<std::mutex> lk(statusMtx_);
                        status_.aoaProtocolVer = protoVer;
                        status_.statusText     = "Switching phone into AOA Accessory mode...";
                    }
                }
            }
            api.free(hWinUsb);
            CloseHandle(hFile);
            continue;
        }

        // Already in Google AOA mode (VID_18D1, PID_2D00/2D01): find Bulk IN and Bulk OUT pipes!
        LocalUsbInterfaceDescriptor ifDesc = {};
        if (!api.queryIf(hWinUsb, 0, &ifDesc)) {
            api.free(hWinUsb);
            CloseHandle(hFile);
            continue;
        }
        uint8_t inPipe = 0, outPipe = 0;
        for (uint8_t p = 0; p < ifDesc.bNumEndpoints; ++p) {
            LocalWinUsbPipeInfo pi = {};
            if (api.queryPipe(hWinUsb, 0, p, &pi) && pi.PipeType == kUsbdPipeTypeBulk) {
                if ((pi.PipeId & 0x80u) != 0) inPipe = pi.PipeId;
                else outPipe = pi.PipeId;
            }
        }
        if (inPipe == 0 || outPipe == 0) {
            api.free(hWinUsb);
            CloseHandle(hFile);
            continue;
        }

        // Configure 200 ms read timeout so stop() exits promptly
        if (api.setPipePolicy) {
            ULONG timeoutMs = 200;
            api.setPipePolicy(hWinUsb, inPipe, 0x03 /* PIPE_TRANSFER_TIMEOUT */, sizeof(timeoutMs), &timeoutMs);
        }

        {
            std::lock_guard<std::mutex> lk(txMtx_);
            activeFileHandle_   = hFile;
            activeWinUsbHandle_ = hWinUsb;
            bulkInPipeId_       = inPipe;
            bulkOutPipeId_      = outPipe;
            connected_.store(true, std::memory_order_release);
        }
        {
            std::lock_guard<std::mutex> lk(statusMtx_);
            status_.connected       = true;
            status_.mtpLockDetected = false;
            status_.statusText      = "USB AOA 2.0 Connected (No ADB)";
        }
        DiagLog::instance().info("USB-AOA", "Attached to Google AOA bulk pipes cleanly");

        std::vector<uint8_t> rxBuf(2048);
        while (running_.load(std::memory_order_acquire)) {
            ULONG got = 0;
            const BOOL ok = api.readPipe(hWinUsb, inPipe, rxBuf.data(), static_cast<ULONG>(rxBuf.size()), &got, nullptr);
            if (!ok) {
                const DWORD err = GetLastError();
                if (err == ERROR_SEM_TIMEOUT || err == ERROR_IO_PENDING) continue;
                break; // Device unplugged
            }
            if (got > 0 && onFrame_) {
                onFrame_(rxBuf.data(), got);
            }
        }

        closeActiveHandles(api);
        {
            std::lock_guard<std::mutex> lk(statusMtx_);
            status_.connected  = false;
            status_.statusText = "USB AOA disconnected";
        }
        return true;
    }
    return false;
}

void UsbAoaTransport::workerLoop() {
    WinUsbApi api;
    const bool loaded = api.load();
    {
        std::lock_guard<std::mutex> lk(statusMtx_);
        status_.winUsbDllLoaded = loaded;
        status_.statusText      = loaded ? "Watching for USB AOA / Direct" : "winusb.dll unavailable";
    }
    if (!loaded) {
        DiagLog::instance().warn("USB-AOA", "winusb.dll not available; AOA disabled (USB Direct RNDIS still active)");
        return;
    }

    while (running_.load(std::memory_order_acquire)) {
        if (!tryOpenAndPumpAoaDevice(api)) {
            const bool mtp = detectWindowsMtpPhonePresent();
            {
                std::lock_guard<std::mutex> lk(statusMtx_);
                status_.mtpLockDetected = mtp;
                status_.statusText = mtp
                    ? "Phone claimed by Windows MTP (Enable USB Tethering for Zero-Driver USB Direct, use ADB, or bind WinUSB via Zadig)"
                    : "Ready for USB Direct / AOA";
            }
            if (mtp && !loggedMtpOnce_) {
                loggedMtpOnce_ = true;
                DiagLog::instance().info(
                    "USB-AOA",
                    "Detected Android phone claimed by Windows WUDFWpdMtp (blocking raw AOA EP0). "
                    "User options: (1) Enable USB Tethering for instant Zero-Driver USB Direct, "
                    "(2) Use ADB USB, or (3) Bind WinUSB once via Zadig for raw AOA.");
            }
            for (int i = 0; i < 15 && running_.load(std::memory_order_acquire); ++i) {
                Sleep(100);
            }
        }
    }
    closeActiveHandles(api);
}

} // namespace apexpad

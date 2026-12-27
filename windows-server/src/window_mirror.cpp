#include "window_mirror.h"
#include "diag_log.h"

#include <codecapi.h>
#include <d3d11.h>
#include <d3d11_4.h>
#include <dwmapi.h>
#include <dxgi1_2.h>
#include <eventtoken.h>
#include <inspectable.h>
#include <mfapi.h>
#include <mferror.h>
#include <mfidl.h>
#include <mfobjects.h>
#include <mftransform.h>
#include <objbase.h>
#include <winstring.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <iomanip>
#include <mutex>
#include <sstream>

namespace apexpad {

// Pure WinRT ABI COM interface definitions for Windows.Graphics.Capture (WGC).
// CRITICAL: Must live in a named namespace with EXTERNAL linkage (NOT anonymous
// namespace!), otherwise GCC -O2 -fdevirtualize sees zero derived classes in this
// TU and treats calls through these COM interfaces as unreachable UB!
namespace wgc_abi {

struct WgcSizeInt32 {
    INT32 Width;
    INT32 Height;
};

struct IGraphicsCaptureItemInteropRaw : public IUnknown {
    virtual HRESULT STDMETHODCALLTYPE CreateForWindow(HWND window, REFIID riid, void** result) = 0;
    virtual HRESULT STDMETHODCALLTYPE CreateForMonitor(HMONITOR monitor, REFIID riid, void** result) = 0;
};

struct IGraphicsCaptureItemRaw : public IInspectable {
    virtual HRESULT STDMETHODCALLTYPE get_DisplayName(HSTRING* value) = 0;
    virtual HRESULT STDMETHODCALLTYPE get_Size(WgcSizeInt32* value) = 0;
    virtual HRESULT STDMETHODCALLTYPE add_Closed(IUnknown* handler, EventRegistrationToken* token) = 0;
    virtual HRESULT STDMETHODCALLTYPE remove_Closed(EventRegistrationToken token) = 0;
};

struct IDirect3D11CaptureFrameRaw : public IInspectable {
    virtual HRESULT STDMETHODCALLTYPE get_Surface(IInspectable** value) = 0;
    virtual HRESULT STDMETHODCALLTYPE get_SystemRelativeTime(INT64* value) = 0;
    virtual HRESULT STDMETHODCALLTYPE get_ContentSize(WgcSizeInt32* value) = 0;
};

struct IDirect3D11CaptureFramePoolRaw : public IInspectable {
    virtual HRESULT STDMETHODCALLTYPE Recreate(IInspectable* device, INT32 pixelFormat,
                                               INT32 numberOfBuffers, WgcSizeInt32 size) = 0;
    virtual HRESULT STDMETHODCALLTYPE TryGetNextFrame(IDirect3D11CaptureFrameRaw** result) = 0;
    virtual HRESULT STDMETHODCALLTYPE add_FrameArrived(IUnknown* handler, EventRegistrationToken* token) = 0;
    virtual HRESULT STDMETHODCALLTYPE remove_FrameArrived(EventRegistrationToken token) = 0;
    virtual HRESULT STDMETHODCALLTYPE CreateCaptureSession(IGraphicsCaptureItemRaw* item, IInspectable** result) = 0;
    virtual HRESULT STDMETHODCALLTYPE get_DispatcherQueue(IInspectable** value) = 0;
};

struct IDirect3D11CaptureFramePoolStatics2Raw : public IInspectable {
    virtual HRESULT STDMETHODCALLTYPE CreateFreeThreaded(IInspectable* device, INT32 pixelFormat,
                                                         INT32 numberOfBuffers, WgcSizeInt32 size,
                                                         IDirect3D11CaptureFramePoolRaw** result) = 0;
};

struct IGraphicsCaptureSessionRaw : public IInspectable {
    virtual HRESULT STDMETHODCALLTYPE StartCapture() = 0;
};

struct IGraphicsCaptureSession3Raw : public IInspectable {
    virtual HRESULT STDMETHODCALLTYPE get_IsBorderRequired(unsigned char* value) = 0;
    virtual HRESULT STDMETHODCALLTYPE put_IsBorderRequired(unsigned char value) = 0;
};

struct IDirect3DDxgiInterfaceAccessRaw : public IUnknown {
    virtual HRESULT STDMETHODCALLTYPE GetInterface(REFIID iid, void** p) = 0;
};

struct IClosableRaw : public IInspectable {
    virtual HRESULT STDMETHODCALLTYPE Close() = 0;
};

} // namespace wgc_abi

namespace {

using namespace wgc_abi;

// ============================================================================
// Canonical COM / D3D11 / DXGI / Media Foundation / WGC WinRT GUIDs
// (Inline constexpr avoids MinGW-w64 / MSVC link-library discrepancies.)
// ============================================================================
constexpr IID kIidIDXGIFactory1 = {
    0x770AAE78, 0xF26F, 0x4DBA, {0xA8, 0x29, 0x25, 0x3C, 0x83, 0xD1, 0xB3, 0x87}
};
constexpr IID kIidIDXGIDevice = {
    0x54EC77FA, 0x1377, 0x44E6, {0x8C, 0x32, 0x88, 0xFD, 0x5F, 0x44, 0xC8, 0x4C}
};
constexpr IID kIidIDXGIOutput1 = {
    0x00CDDEA8, 0x939B, 0x4B83, {0xA3, 0x40, 0xA6, 0x85, 0x22, 0x66, 0x66, 0xCC}
};
constexpr IID kIidID3D11Texture2D = {
    0x6F15AAF2, 0xD208, 0x4E89, {0x9A, 0xB4, 0x48, 0x95, 0x35, 0xD3, 0x4F, 0x9C}
};
constexpr IID kIidID3D11Multithread = {
    0x9B7E4E00, 0x342C, 0x4106, {0xA1, 0x9F, 0x4F, 0x27, 0x04, 0xF6, 0x89, 0xF0}
};
constexpr IID kIidID3D11VideoDevice = {
    0x10EC4D5B, 0x975A, 0x4689, {0xB9, 0xE4, 0xD0, 0xAA, 0xC3, 0x0F, 0xE3, 0x33}
};
constexpr IID kIidID3D11VideoContext = {
    0x61F21C45, 0x3C0E, 0x4A74, {0x9C, 0xEA, 0x67, 0x10, 0x0D, 0x9A, 0xD5, 0xE4}
};

constexpr CLSID kClsidMsH264EncoderMft = {
    0x6CA50344, 0x051A, 0x4DED, {0x97, 0x79, 0xA4, 0x33, 0x05, 0x16, 0x5E, 0x35}
};
constexpr IID kIidIMFTransform = {
    0xBF94C121, 0x5B05, 0x4E6F, {0x80, 0x00, 0xBA, 0x59, 0x89, 0x61, 0x41, 0x4D}
};
constexpr IID kIidICodecAPI = {
    0x901DB4C7, 0x31CE, 0x41A2, {0x85, 0xDC, 0x8F, 0xA0, 0xBF, 0x41, 0xB8, 0xDA}
};
constexpr IID kIidIMFMediaEventGenerator = {
    0x2CD0BD52, 0xBCD5, 0x4B89, {0xB6, 0x2C, 0xEA, 0xDC, 0x0C, 0x03, 0x1E, 0x7D}
};
constexpr IID kIidIMFAsyncCallback = {
    0xA27003CF, 0x2354, 0x4F2A, {0x8D, 0x6A, 0xAB, 0x7C, 0xFF, 0x15, 0x43, 0x7E}
};
constexpr IID kIidIMF2DBuffer = {
    0x7DC9D5F9, 0x9ED9, 0x44EC, {0x9B, 0xBF, 0x06, 0x00, 0xBB, 0x58, 0x9F, 0xBB}
};

constexpr GUID kMfMediaTypeVideo = {
    0x73646976, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71}
};
constexpr GUID kMfVideoFormatH264 = {
    0x34363248, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71}
};
constexpr GUID kMfVideoFormatNv12 = {
    0x3231564E, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71}
};
constexpr GUID kMfMtMajorType = {
    0x48EBA18E, 0xF8C9, 0x4687, {0xBF, 0x11, 0x0A, 0x74, 0xC9, 0xF9, 0x6A, 0x8F}
};
constexpr GUID kMfMtSubtype = {
    0xF7E34C9A, 0x42E8, 0x4714, {0xB7, 0x4B, 0xCB, 0x29, 0xD7, 0x2C, 0x35, 0xE5}
};
constexpr GUID kMfMtAvgBitrate = {
    0x20332624, 0xFB0D, 0x4D9E, {0xBD, 0x0D, 0xCB, 0xF6, 0x78, 0x6C, 0x10, 0x2E}
};
constexpr GUID kMfMtInterlaceMode = {
    0xE2724BB8, 0xE676, 0x4806, {0xB4, 0xB2, 0xA8, 0xD6, 0xEF, 0xB4, 0x4C, 0xCD}
};
constexpr GUID kMfMtFrameSize = {
    0x1652C33D, 0xD6B2, 0x4012, {0xB8, 0x34, 0x72, 0x03, 0x08, 0x49, 0xA3, 0x7D}
};
constexpr GUID kMfMtFrameRate = {
    0xC459A2E8, 0x3D2C, 0x4E44, {0xB1, 0x32, 0xFE, 0xE5, 0x15, 0x6C, 0x7B, 0xB0}
};
constexpr GUID kMfMtPixelAspectRatio = {
    0xC6376A1E, 0x8D0A, 0x4027, {0xBE, 0x45, 0x6D, 0x9A, 0x0A, 0xD3, 0x9B, 0xB6}
};
constexpr GUID kMfMtMpeg2Profile = {
    0xAD76A80B, 0x2D5C, 0x4E0B, {0xB3, 0x75, 0x64, 0xE5, 0x20, 0x13, 0x70, 0x36}
};
constexpr GUID kMfTransformAsync = {
    0xF81A699A, 0x649A, 0x497D, {0x8C, 0x73, 0x29, 0xF8, 0xFE, 0xD6, 0xAD, 0x7A}
};
constexpr GUID kMfTransformAsyncUnlock = {
    0xE5666D6B, 0x3422, 0x4EB6, {0xA4, 0x21, 0xDA, 0x7D, 0xB1, 0xF8, 0xE2, 0x07}
};
constexpr GUID kMfSaD3d11Aware = {
    0x206B4FC8, 0xFCF9, 0x4C51, {0xAF, 0xE3, 0x97, 0x64, 0x36, 0x9E, 0x33, 0xA0}
};
constexpr GUID kMftEnumAdapterLuid = {
    0x1D39518C, 0xE220, 0x4DA8, {0xA0, 0x7F, 0xBA, 0x17, 0x25, 0x52, 0xD6, 0xB1}
};
constexpr GUID kMftFriendlyNameAttr = {
    0x314FFBAE, 0x5B41, 0x4C95, {0x9C, 0x19, 0x4E, 0x7D, 0x58, 0x6F, 0xAC, 0xE3}
};
constexpr GUID kMftCategoryVideoEncoder = {
    0xF79EAC7D, 0xE545, 0x4387, {0xBD, 0xEE, 0xD6, 0x47, 0xD7, 0xBD, 0xE4, 0x2A}
};
constexpr GUID kCodecApiAvLowLatencyMode = {
    0x9C27891A, 0xED7A, 0x40E1, {0x88, 0xE8, 0xB2, 0x27, 0x27, 0xA0, 0x24, 0xEE}
};
constexpr GUID kCodecApiAvEncCommonRateControlMode = {
    0x1C0608E9, 0x370C, 0x4710, {0x8A, 0x58, 0xCB, 0x61, 0x81, 0xC4, 0x24, 0x23}
};
constexpr GUID kCodecApiAvEncCommonMeanBitRate = {
    0xF7222374, 0x2144, 0x4815, {0xB5, 0x50, 0xA3, 0x7F, 0x8E, 0x12, 0xEE, 0x52}
};
constexpr GUID kCodecApiAvEncMpvGopSize = {
    0x95F31B26, 0x95A4, 0x41AA, {0x93, 0x03, 0x24, 0x6A, 0x7F, 0xC6, 0xEE, 0xF1}
};
constexpr GUID kCodecApiAvEncMpvDefaultBPictureCount = {
    0x8D390AAC, 0xDC5C, 0x4200, {0xB5, 0x7F, 0x81, 0x4D, 0x04, 0xBA, 0xBA, 0xB2}
};
constexpr GUID kCodecApiAvEncVideoForceKeyFrame = {
    0x398C1B98, 0x8353, 0x475A, {0x9E, 0xF2, 0x8F, 0x26, 0x5D, 0x26, 0x03, 0x45}
};

// Windows.Graphics.Capture (WGC) pure WinRT COM ABI IIDs (zero external SDK/cppwinrt deps)
constexpr IID kIidIGraphicsCaptureItemInterop = {
    0x3628E81B, 0x3CAC, 0x4C60, {0xB7, 0xF4, 0x23, 0xCE, 0x0E, 0x0C, 0x33, 0x56}
};
constexpr IID kIidIGraphicsCaptureItem = {
    0x79C3F95B, 0x31F7, 0x4EC2, {0xA4, 0x64, 0x63, 0x2E, 0xF5, 0xD3, 0x07, 0x60}
};
constexpr IID kIidIDirect3D11CaptureFramePoolStatics2 = {
    0x589B103F, 0x6BBC, 0x5DF5, {0xA9, 0x91, 0x02, 0xE2, 0x8B, 0x3B, 0x66, 0xD5}
};
constexpr IID kIidIDirect3D11CaptureFramePool = {
    0x24EB6D22, 0x1975, 0x422E, {0x82, 0xE7, 0x78, 0x0D, 0xBD, 0x8D, 0xDF, 0x24}
};
constexpr IID kIidIDirect3D11CaptureFrame = {
    0xFA50C623, 0x38DA, 0x4B32, {0xAC, 0xF3, 0xFA, 0x97, 0x34, 0xAD, 0x80, 0x0E}
};
constexpr IID kIidIGraphicsCaptureSession = {
    0x814E42A9, 0xF70F, 0x4AD7, {0x93, 0x9B, 0xFD, 0xDC, 0xC6, 0xEB, 0x88, 0x0D}
};
constexpr IID kIidIGraphicsCaptureSession3 = {
    0xF2CDD966, 0x22AE, 0x5EA1, {0x95, 0x96, 0x3A, 0x28, 0x93, 0x44, 0xC3, 0xBE}
};
constexpr IID kIidIDirect3DDxgiInterfaceAccess = {
    0xA9B3D012, 0x3DF2, 0x4EE3, {0xB8, 0xD1, 0x86, 0x95, 0xF4, 0x57, 0xD3, 0xC1}
};
constexpr IID kIidIDirect3DDevice = {
    0xA37624AB, 0x8D5F, 0x4650, {0x9D, 0x3E, 0x9E, 0xAE, 0x3D, 0x9B, 0xC6, 0x70}
};
constexpr IID kIidIClosable = {
    0x30D5A829, 0x7FA4, 0x4026, {0x83, 0xBB, 0xD7, 0x5B, 0xAE, 0x4E, 0xA9, 0x9E}
};

#ifndef PW_RENDERFULLCONTENT
#define PW_RENDERFULLCONTENT 0x00000002
#endif

constexpr DWORD  kMftFlagHardware       = 0x00000004;
constexpr DWORD  kMftFlagSortAndFilter  = 0x00000040;
constexpr UINT32 kH264ProfileBase       = 66;
constexpr UINT32 kH264ProfileMain       = 77;
constexpr UINT32 kInterlaceProgressive  = 2;
constexpr INT32  kDxPixelFmtB8G8R8A8    = 87; // DirectXPixelFormat::B8G8R8A8UIntNormalized
constexpr DWORD  kMeTransformNeedInput  = METransformNeedInput;     // 601
constexpr DWORD  kMeTransformHaveOutput = METransformHaveOutput;    // 602
constexpr DWORD  kMeTransformDrainDone  = METransformDrainComplete; // 603
constexpr DWORD  kMeError               = MEError;                  // 111

template <typename T>
void safeRelease(T*& ptr) noexcept {
    if (ptr) {
        ptr->Release();
        ptr = nullptr;
    }
}

template <typename T>
void safeCloseAndRelease(T*& ptr) noexcept {
    if (!ptr) return;
    IClosableRaw* closable = nullptr;
    if (SUCCEEDED(ptr->QueryInterface(kIidIClosable, reinterpret_cast<void**>(&closable))) && closable) {
        closable->Close();
        closable->Release();
    }
    ptr->Release();
    ptr = nullptr;
}

// ============================================================================
// Runtime Dynamic Loader for DXGI, D3D11, Media Foundation & WinRT WGC
// ============================================================================
using FnCreateDxgiFactory1          = HRESULT(WINAPI*)(REFIID, void**);
using FnD3D11CreateDevice           = HRESULT(WINAPI*)(IDXGIAdapter*, D3D_DRIVER_TYPE, HMODULE, UINT,
                                                       const D3D_FEATURE_LEVEL*, UINT, UINT,
                                                       ID3D11Device**, D3D_FEATURE_LEVEL*, ID3D11DeviceContext**);
using FnCreateD3D11FromDxgi         = HRESULT(WINAPI*)(IDXGIDevice*, IInspectable**);
using FnMfStartup                   = HRESULT(WINAPI*)(ULONG, DWORD);
using FnMfShutdown                  = HRESULT(WINAPI*)();
using FnMfCreateMediaType           = HRESULT(WINAPI*)(IMFMediaType**);
using FnMfCreateSample              = HRESULT(WINAPI*)(IMFSample**);
using FnMfCreateMemoryBuffer        = HRESULT(WINAPI*)(DWORD, IMFMediaBuffer**);
using FnMfCreateAttributes          = HRESULT(WINAPI*)(IMFAttributes**, UINT32);
using FnMfCreateDxgiDeviceManager   = HRESULT(WINAPI*)(UINT*, IMFDXGIDeviceManager**);
using FnMfCreateDxgiSurfaceBuffer   = HRESULT(WINAPI*)(REFIID, IUnknown*, UINT, BOOL, IMFMediaBuffer**);
using FnMftEnumEx                   = HRESULT(WINAPI*)(GUID, UINT32, const MFT_REGISTER_TYPE_INFO*,
                                                       const MFT_REGISTER_TYPE_INFO*, IMFActivate***, UINT32*);
using FnMftEnum2                    = HRESULT(WINAPI*)(GUID, UINT32, const MFT_REGISTER_TYPE_INFO*,
                                                       const MFT_REGISTER_TYPE_INFO*, IMFAttributes*,
                                                       IMFActivate***, UINT32*);
using FnRoInitialize                = HRESULT(WINAPI*)(int);
using FnRoUninitialize              = void(WINAPI*)();
using FnRoGetActivationFactory      = HRESULT(WINAPI*)(HSTRING, REFIID, void**);
using FnWinCreateStringReference    = HRESULT(WINAPI*)(PCWSTR, UINT32, HSTRING_HEADER*, HSTRING*);

struct DynamicPipelineApi {
    HMODULE modDxgi    = nullptr;
    HMODULE modD3d11   = nullptr;
    HMODULE modMfplat  = nullptr;
    HMODULE modCombase = nullptr;

    FnCreateDxgiFactory1        createDxgiFactory1      = nullptr;
    FnD3D11CreateDevice         d3d11CreateDevice       = nullptr;
    FnCreateD3D11FromDxgi       createD3d11FromDxgi     = nullptr;
    FnMfStartup                 mfStartup               = nullptr;
    FnMfShutdown                mfShutdown              = nullptr;
    FnMfCreateMediaType         mfCreateType            = nullptr;
    FnMfCreateSample            mfCreateSample          = nullptr;
    FnMfCreateMemoryBuffer      mfCreateMemBuf          = nullptr;
    FnMfCreateAttributes        mfCreateAttributes      = nullptr;
    FnMfCreateDxgiDeviceManager mfCreateDxgiMgr         = nullptr;
    FnMfCreateDxgiSurfaceBuffer mfCreateDxgiSurfBuf     = nullptr;
    FnMftEnumEx                 mftEnumEx               = nullptr;
    FnMftEnum2                  mftEnum2                = nullptr;
    FnRoInitialize              roInitialize            = nullptr;
    FnRoUninitialize            roUninitialize          = nullptr;
    FnRoGetActivationFactory    roGetActivationFactory  = nullptr;
    FnWinCreateStringReference  winCreateStringRef      = nullptr;

    bool mfStarted   = false;
    bool roInited    = false;
    bool coInited    = false;

    bool load() {
        modCombase = LoadLibraryW(L"combase.dll");
        if (modCombase) {
            roInitialize           = reinterpret_cast<FnRoInitialize>(reinterpret_cast<void*>(GetProcAddress(modCombase, "RoInitialize")));
            roUninitialize         = reinterpret_cast<FnRoUninitialize>(reinterpret_cast<void*>(GetProcAddress(modCombase, "RoUninitialize")));
            roGetActivationFactory = reinterpret_cast<FnRoGetActivationFactory>(reinterpret_cast<void*>(GetProcAddress(modCombase, "RoGetActivationFactory")));
            winCreateStringRef     = reinterpret_cast<FnWinCreateStringReference>(reinterpret_cast<void*>(GetProcAddress(modCombase, "WindowsCreateStringReference")));
        }

        if (roInitialize) {
            const HRESULT rhr = roInitialize(1 /* RO_INIT_MULTITHREADED */);
            if (rhr == S_OK || rhr == S_FALSE) {
                roInited = true;
            }
        }
        if (!roInited) {
            const HRESULT chr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
            if (chr == S_OK || chr == S_FALSE) {
                coInited = true;
            }
        }

        modDxgi  = LoadLibraryW(L"dxgi.dll");
        modD3d11 = LoadLibraryW(L"d3d11.dll");
        if (modDxgi) {
            createDxgiFactory1 = reinterpret_cast<FnCreateDxgiFactory1>(
                reinterpret_cast<void*>(GetProcAddress(modDxgi, "CreateDXGIFactory1")));
        }
        if (modD3d11) {
            d3d11CreateDevice   = reinterpret_cast<FnD3D11CreateDevice>(
                reinterpret_cast<void*>(GetProcAddress(modD3d11, "D3D11CreateDevice")));
            createD3d11FromDxgi = reinterpret_cast<FnCreateD3D11FromDxgi>(
                reinterpret_cast<void*>(GetProcAddress(modD3d11, "CreateDirect3D11DeviceFromDXGIDevice")));
        }

        modMfplat = LoadLibraryW(L"mfplat.dll");
        if (!modMfplat) return false;
        mfStartup           = reinterpret_cast<FnMfStartup>(reinterpret_cast<void*>(GetProcAddress(modMfplat, "MFStartup")));
        mfShutdown          = reinterpret_cast<FnMfShutdown>(reinterpret_cast<void*>(GetProcAddress(modMfplat, "MFShutdown")));
        mfCreateType        = reinterpret_cast<FnMfCreateMediaType>(reinterpret_cast<void*>(GetProcAddress(modMfplat, "MFCreateMediaType")));
        mfCreateSample      = reinterpret_cast<FnMfCreateSample>(reinterpret_cast<void*>(GetProcAddress(modMfplat, "MFCreateSample")));
        mfCreateMemBuf      = reinterpret_cast<FnMfCreateMemoryBuffer>(reinterpret_cast<void*>(GetProcAddress(modMfplat, "MFCreateMemoryBuffer")));
        mfCreateAttributes  = reinterpret_cast<FnMfCreateAttributes>(reinterpret_cast<void*>(GetProcAddress(modMfplat, "MFCreateAttributes")));
        mfCreateDxgiMgr     = reinterpret_cast<FnMfCreateDxgiDeviceManager>(reinterpret_cast<void*>(GetProcAddress(modMfplat, "MFCreateDXGIDeviceManager")));
        mfCreateDxgiSurfBuf = reinterpret_cast<FnMfCreateDxgiSurfaceBuffer>(reinterpret_cast<void*>(GetProcAddress(modMfplat, "MFCreateDXGISurfaceBuffer")));
        mftEnumEx           = reinterpret_cast<FnMftEnumEx>(reinterpret_cast<void*>(GetProcAddress(modMfplat, "MFTEnumEx")));
        mftEnum2            = reinterpret_cast<FnMftEnum2>(reinterpret_cast<void*>(GetProcAddress(modMfplat, "MFTEnum2")));

        if (!mfStartup || !mfShutdown || !mfCreateType || !mfCreateSample || !mfCreateMemBuf) {
            return false;
        }
        const HRESULT hr = mfStartup(MF_VERSION, MFSTARTUP_LITE);
        if (FAILED(hr)) return false;
        mfStarted = true;
        return true;
    }

    bool hasD3d11AndDxgi() const noexcept {
        return createDxgiFactory1 != nullptr && d3d11CreateDevice != nullptr;
    }

    bool hasZeroCopyMf() const noexcept {
        return mfCreateDxgiMgr != nullptr && mfCreateDxgiSurfBuf != nullptr;
    }

    bool hasWgc() const noexcept {
        return createD3d11FromDxgi != nullptr && roGetActivationFactory != nullptr && winCreateStringRef != nullptr;
    }

    ~DynamicPipelineApi() {
        if (mfStarted && mfShutdown) mfShutdown();
        if (modMfplat) FreeLibrary(modMfplat);
        if (modD3d11)  FreeLibrary(modD3d11);
        if (modDxgi)   FreeLibrary(modDxgi);
        if (roInited && roUninitialize) roUninitialize();
        else if (coInited) CoUninitialize();
        if (modCombase) FreeLibrary(modCombase);
    }
};

uint64_t packU32Pair(uint32_t hi, uint32_t lo) noexcept {
    return (static_cast<uint64_t>(hi) << 32) | static_cast<uint64_t>(lo);
}

std::string hexHr(HRESULT hr) {
    std::ostringstream oss;
    oss << "0x" << std::hex << std::uppercase << std::setw(8) << std::setfill('0')
        << static_cast<uint32_t>(hr);
    return oss.str();
}

std::string wideToUtf8Local(const std::wstring& w) {
    if (w.empty()) return {};
    const int n = WideCharToMultiByte(CP_UTF8, 0, w.c_str(), static_cast<int>(w.size()),
                                      nullptr, 0, nullptr, nullptr);
    if (n <= 0) return {};
    std::string out(static_cast<std::size_t>(n), '\0');
    WideCharToMultiByte(CP_UTF8, 0, w.c_str(), static_cast<int>(w.size()), out.data(), n, nullptr, nullptr);
    return out;
}

bool getWindowExtendedRect(HWND hwnd, RECT& outRect) noexcept {
    if (!hwnd || !IsWindow(hwnd)) return false;
    if (SUCCEEDED(DwmGetWindowAttribute(hwnd, DWMWA_EXTENDED_FRAME_BOUNDS, &outRect, sizeof(outRect)))) {
        if (outRect.right > outRect.left && outRect.bottom > outRect.top) return true;
    }
    return GetWindowRect(hwnd, &outRect) == TRUE && outRect.right > outRect.left && outRect.bottom > outRect.top;
}

uint32_t nowMonotonicMs32() noexcept {
    using namespace std::chrono;
    return static_cast<uint32_t>(
        duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count() & 0xFFFFFFFFULL);
}

// Last-resort CPU fallback BGRA->NV12 (ONLY used if both D3D11 VideoProcessor & GPU path fail)
void convertBgraToNv12CpuFallback(const uint8_t* bgra, int w, int h, uint8_t* nv12Out) noexcept {
    uint8_t* yPlane  = nv12Out;
    uint8_t* uvPlane = nv12Out + static_cast<std::size_t>(w) * static_cast<std::size_t>(h);
    const int stride = w * 4;

    for (int y = 0; y < h; ++y) {
        const uint8_t* row = bgra + static_cast<std::size_t>(y) * static_cast<std::size_t>(stride);
        uint8_t* yDst      = yPlane + static_cast<std::size_t>(y) * static_cast<std::size_t>(w);
        for (int x = 0; x < w; ++x) {
            const int b = row[x * 4 + 0];
            const int g = row[x * 4 + 1];
            const int r = row[x * 4 + 2];
            int yVal = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
            if (yVal < 0) yVal = 0;
            else if (yVal > 255) yVal = 255;
            yDst[x] = static_cast<uint8_t>(yVal);
        }
    }

    for (int y = 0; y < h; y += 2) {
        const uint8_t* row0 = bgra + static_cast<std::size_t>(y) * static_cast<std::size_t>(stride);
        const uint8_t* row1 = bgra + static_cast<std::size_t>(y + 1) * static_cast<std::size_t>(stride);
        uint8_t* uvDst      = uvPlane + static_cast<std::size_t>(y / 2) * static_cast<std::size_t>(w);
        for (int x = 0; x < w; x += 2) {
            const int b = (row0[x * 4 + 0] + row0[(x + 1) * 4 + 0] + row1[x * 4 + 0] + row1[(x + 1) * 4 + 0]) >> 2;
            const int g = (row0[x * 4 + 1] + row0[(x + 1) * 4 + 1] + row1[x * 4 + 1] + row1[(x + 1) * 4 + 1]) >> 2;
            const int r = (row0[x * 4 + 2] + row0[(x + 1) * 4 + 2] + row1[x * 4 + 2] + row1[(x + 1) * 4 + 2]) >> 2;
            int uVal = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
            int vVal = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
            if (uVal < 0) uVal = 0; else if (uVal > 255) uVal = 255;
            if (vVal < 0) vVal = 0; else if (vVal > 255) vVal = 255;
            uvDst[x]     = static_cast<uint8_t>(uVal);
            uvDst[x + 1] = static_cast<uint8_t>(vVal);
        }
    }
}

// ============================================================================
// 1. Single-Adapter D3D11 + IMFDXGIDeviceManager Context (Avoids Waking dGPU!)
// ============================================================================
class GpuDeviceContext {
public:
    GpuDeviceContext() = default;
    ~GpuDeviceContext() { shutdown(); }

    bool initForWindow(DynamicPipelineApi& api, HWND targetHwnd,
                       MirrorGpuPreference pref, bool forceDisplayOwnerAdapter = false) {
        shutdown();
        if (!api.hasD3d11AndDxgi()) return false;

        IDXGIFactory1* factory = nullptr;
        HRESULT hr = api.createDxgiFactory1(kIidIDXGIFactory1, reinterpret_cast<void**>(&factory));
        if (FAILED(hr) || !factory) {
            DiagLog::instance().warn("Mirror", "CreateDXGIFactory1 failed: " + hexHr(hr));
            return false;
        }

        const HMONITOR targetMon = targetHwnd
            ? MonitorFromWindow(targetHwnd, MONITOR_DEFAULTTONEAREST)
            : MonitorFromPoint(POINT{0, 0}, MONITOR_DEFAULTTOPRIMARY);

        struct AdapterCandidate {
            UINT        index        = 0;
            UINT        outputIndex  = 0;
            bool        ownsMonitor  = false;
            bool        isSoftware   = false;
            UINT        vendorId     = 0;
            SIZE_T      vramBytes    = 0;
            LUID        luid         = {};
            RECT        monitorRect  = {};
            std::string fullName;
        };

        std::vector<AdapterCandidate> candidates;
        for (UINT i = 0; ; ++i) {
            IDXGIAdapter1* ad = nullptr;
            if (factory->EnumAdapters1(i, &ad) == DXGI_ERROR_NOT_FOUND) break;
            if (!ad) continue;

            DXGI_ADAPTER_DESC1 desc = {};
            if (SUCCEEDED(ad->GetDesc1(&desc))) {
                AdapterCandidate c;
                c.index      = i;
                c.isSoftware = ((desc.Flags & DXGI_ADAPTER_FLAG_SOFTWARE) != 0) || (desc.VendorId == 0x1414);
                c.vendorId   = desc.VendorId;
                c.vramBytes  = desc.DedicatedVideoMemory;
                c.luid       = desc.AdapterLuid;
                c.fullName   = wideToUtf8Local(std::wstring(desc.Description));

                for (UINT j = 0; ; ++j) {
                    IDXGIOutput* out = nullptr;
                    if (ad->EnumOutputs(j, &out) == DXGI_ERROR_NOT_FOUND) break;
                    if (!out) continue;
                    DXGI_OUTPUT_DESC od = {};
                    if (SUCCEEDED(out->GetDesc(&od))) {
                        if (od.Monitor == targetMon) {
                            c.ownsMonitor = true;
                            c.outputIndex = j;
                            c.monitorRect = od.DesktopCoordinates;
                        }
                    }
                    out->Release();
                    if (c.ownsMonitor) break;
                }
                if (!c.isSoftware) {
                    candidates.push_back(std::move(c));
                }
            }
            ad->Release();
        }

        if (candidates.empty()) {
            factory->Release();
            DiagLog::instance().warn("Mirror", "No hardware DXGI display adapters found");
            return false;
        }

        int displayIdx  = -1;
        int discreteIdx = -1;
        for (int idx = 0; idx < static_cast<int>(candidates.size()); ++idx) {
            if (candidates[idx].ownsMonitor) {
                displayIdx = idx;
            }
            // Prefer NVIDIA (0x10DE) as Discrete (NVENC), otherwise largest non-Intel dedicated VRAM
            if (candidates[idx].vendorId == 0x10DE) {
                if (discreteIdx < 0 || candidates[discreteIdx].vendorId != 0x10DE ||
                    candidates[idx].vramBytes > candidates[discreteIdx].vramBytes) {
                    discreteIdx = idx;
                }
            } else if (candidates[idx].vendorId != 0x8086 &&
                       (discreteIdx < 0 ||
                        (candidates[discreteIdx].vendorId != 0x10DE &&
                         candidates[idx].vramBytes > candidates[discreteIdx].vramBytes))) {
                discreteIdx = idx;
            }
        }

        int chosenIdx = (displayIdx >= 0) ? displayIdx : 0;
        if (!forceDisplayOwnerAdapter && pref == MirrorGpuPreference::DiscreteNvenc && discreteIdx >= 0) {
            chosenIdx = discreteIdx;
        }

        const auto& chosen = candidates[static_cast<std::size_t>(chosenIdx)];
        IDXGIAdapter1* chosenAdapter = nullptr;
        hr = factory->EnumAdapters1(chosen.index, &chosenAdapter);
        if (FAILED(hr) || !chosenAdapter) {
            factory->Release();
            return false;
        }

        if (chosen.ownsMonitor) {
            IDXGIOutput* out = nullptr;
            if (SUCCEEDED(chosenAdapter->EnumOutputs(chosen.outputIndex, &out)) && out) {
                out->QueryInterface(kIidIDXGIOutput1, reinterpret_cast<void**>(&displayOutput1_));
                out->Release();
            }
        }

        const D3D_FEATURE_LEVEL levels[] = {
            D3D_FEATURE_LEVEL_11_1,
            D3D_FEATURE_LEVEL_11_0,
            D3D_FEATURE_LEVEL_10_1,
            D3D_FEATURE_LEVEL_10_0
        };
        D3D_FEATURE_LEVEL createdLevel = D3D_FEATURE_LEVEL_11_0;
        UINT flags = D3D11_CREATE_DEVICE_BGRA_SUPPORT | D3D11_CREATE_DEVICE_VIDEO_SUPPORT;
        hr = api.d3d11CreateDevice(chosenAdapter, D3D_DRIVER_TYPE_UNKNOWN, nullptr, flags,
                                   levels, static_cast<UINT>(sizeof(levels) / sizeof(levels[0])),
                                   D3D11_SDK_VERSION, &device_, &createdLevel, &context_);
        if (FAILED(hr)) {
            // Retry without VIDEO_SUPPORT flag only if driver rejects it explicitly
            flags = D3D11_CREATE_DEVICE_BGRA_SUPPORT;
            hr = api.d3d11CreateDevice(chosenAdapter, D3D_DRIVER_TYPE_UNKNOWN, nullptr, flags,
                                       levels, static_cast<UINT>(sizeof(levels) / sizeof(levels[0])),
                                       D3D11_SDK_VERSION, &device_, &createdLevel, &context_);
        }
        chosenAdapter->Release();
        factory->Release();

        if (FAILED(hr) || !device_ || !context_) {
            DiagLog::instance().warn("Mirror", "D3D11CreateDevice failed on '" + chosen.fullName +
                                               "': " + hexHr(hr));
            shutdown();
            return false;
        }

        // Thread-safety is mandatory when sharing ID3D11Device with async Hardware MFT via IMFDXGIDeviceManager
        ID3D11Multithread* mt = nullptr;
        if (SUCCEEDED(device_->QueryInterface(kIidID3D11Multithread, reinterpret_cast<void**>(&mt))) && mt) {
            mt->SetMultithreadProtected(TRUE);
            mt->Release();
        }

        device_->QueryInterface(kIidID3D11VideoDevice, reinterpret_cast<void**>(&videoDevice_));
        context_->QueryInterface(kIidID3D11VideoContext, reinterpret_cast<void**>(&videoContext_));

        if (api.hasZeroCopyMf()) {
            UINT resetToken = 0;
            hr = api.mfCreateDxgiMgr(&resetToken, &dxgiManager_);
            if (SUCCEEDED(hr) && dxgiManager_) {
                hr = dxgiManager_->ResetDevice(device_, resetToken);
                if (FAILED(hr)) {
                    DiagLog::instance().warn("Mirror", "IMFDXGIDeviceManager::ResetDevice failed: " + hexHr(hr));
                    safeRelease(dxgiManager_);
                }
            }
        }

        adapterLuid_        = chosen.luid;
        adapterVendorId_    = chosen.vendorId;
        adapterFullName_    = chosen.fullName;
        adapterShortName_   = WindowMirrorSession::shortenAdapterName(chosen.fullName);
        ownsTargetMonitor_  = chosen.ownsMonitor;
        monitorRect_        = chosen.monitorRect;
        return true;
    }

    void shutdown() {
        safeRelease(dxgiManager_);
        safeRelease(displayOutput1_);
        safeRelease(videoContext_);
        safeRelease(videoDevice_);
        safeRelease(context_);
        safeRelease(device_);
        ownsTargetMonitor_ = false;
        adapterVendorId_   = 0;
        adapterLuid_       = {};
        adapterFullName_.clear();
        adapterShortName_.clear();
    }

    ID3D11Device*         device() const noexcept         { return device_; }
    ID3D11DeviceContext*  context() const noexcept        { return context_; }
    ID3D11VideoDevice*    videoDevice() const noexcept    { return videoDevice_; }
    ID3D11VideoContext*   videoContext() const noexcept   { return videoContext_; }
    IMFDXGIDeviceManager* dxgiManager() const noexcept    { return dxgiManager_; }
    IDXGIOutput1*         displayOutput1() const noexcept { return displayOutput1_; }
    bool                  ownsTargetMonitor() const noexcept { return ownsTargetMonitor_; }
    const RECT&           monitorRect() const noexcept    { return monitorRect_; }
    LUID                  adapterLuid() const noexcept    { return adapterLuid_; }
    UINT                  adapterVendorId() const noexcept { return adapterVendorId_; }
    const std::string&    adapterFullName() const noexcept { return adapterFullName_; }
    const std::string&    adapterShortName() const noexcept { return adapterShortName_; }

private:
    ID3D11Device*         device_            = nullptr;
    ID3D11DeviceContext*  context_           = nullptr;
    ID3D11VideoDevice*    videoDevice_       = nullptr;
    ID3D11VideoContext*   videoContext_      = nullptr;
    IMFDXGIDeviceManager* dxgiManager_       = nullptr;
    IDXGIOutput1*         displayOutput1_    = nullptr;
    bool                  ownsTargetMonitor_ = false;
    RECT                  monitorRect_       = {};
    LUID                  adapterLuid_       = {};
    UINT                  adapterVendorId_   = 0;
    std::string           adapterFullName_;
    std::string           adapterShortName_;
};

// ============================================================================
// 2. GPU VideoProcessor: Zero-Copy BGRA -> NV12 Scaling & Color Conversion
// ============================================================================
class GpuVideoProcessor {
public:
    static constexpr int kNv12RingSize = 4;

    GpuVideoProcessor() = default;
    ~GpuVideoProcessor() { shutdown(); }

    bool configure(GpuDeviceContext& gpu, int srcW, int srcH, uint16_t dstW, uint16_t dstH) {
        if (!gpu.device() || !gpu.videoDevice() || !gpu.videoContext()) {
            DiagLog::instance().warn("Mirror", "GpuVideoProcessor::configure missing D3D11 video interfaces (dev=" +
                                               std::string(gpu.device() ? "1" : "0") +
                                               ", vdev=" + std::string(gpu.videoDevice() ? "1" : "0") +
                                               ", vctx=" + std::string(gpu.videoContext() ? "1" : "0") + ")");
            return false;
        }
        if (srcW <= 0 || srcH <= 0 || dstW == 0 || dstH == 0) return false;
        if (ready_ && srcW == srcW_ && srcH == srcH_ && dstW == dstW_ && dstH == dstH_) {
            return true;
        }
        shutdown();

        // 1. Reusable GPU-only BGRA input texture (stays strictly in VRAM!)
        D3D11_TEXTURE2D_DESC srcDesc = {};
        srcDesc.Width              = static_cast<UINT>(srcW);
        srcDesc.Height             = static_cast<UINT>(srcH);
        srcDesc.MipLevels          = 1;
        srcDesc.ArraySize          = 1;
        srcDesc.Format             = DXGI_FORMAT_B8G8R8A8_UNORM;
        srcDesc.SampleDesc.Count   = 1;
        srcDesc.Usage              = D3D11_USAGE_DEFAULT;
        srcDesc.BindFlags          = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
        srcDesc.CPUAccessFlags     = 0;
        HRESULT hr = gpu.device()->CreateTexture2D(&srcDesc, nullptr, &srcBgraTex_);
        if (FAILED(hr) || !srcBgraTex_) {
            DiagLog::instance().warn("Mirror", "GPU BGRA input texture creation failed: " + hexHr(hr));
            shutdown();
            return false;
        }

        // 2. Reusable 4-slot GPU-only NV12 output texture ring (stays strictly in VRAM!)
        D3D11_TEXTURE2D_DESC nv12Desc = {};
        nv12Desc.Width              = dstW;
        nv12Desc.Height             = dstH;
        nv12Desc.MipLevels          = 1;
        nv12Desc.ArraySize          = 1;
        nv12Desc.Format             = DXGI_FORMAT_NV12;
        nv12Desc.SampleDesc.Count   = 1;
        nv12Desc.Usage              = D3D11_USAGE_DEFAULT;
        nv12Desc.BindFlags          = D3D11_BIND_RENDER_TARGET;
        nv12Desc.CPUAccessFlags     = 0;

        for (int i = 0; i < kNv12RingSize; ++i) {
            hr = gpu.device()->CreateTexture2D(&nv12Desc, nullptr, &nv12Pool_[i]);
            if (FAILED(hr) || !nv12Pool_[i]) {
                DiagLog::instance().warn("Mirror", "GPU NV12 output texture creation failed: " + hexHr(hr));
                shutdown();
                return false;
            }
        }

        // 3. Create D3D11 VideoProcessorEnumerator + VideoProcessor
        D3D11_VIDEO_PROCESSOR_CONTENT_DESC contentDesc = {};
        contentDesc.InputFrameFormat            = D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE;
        contentDesc.InputFrameRate.Numerator    = 30;
        contentDesc.InputFrameRate.Denominator  = 1;
        contentDesc.InputWidth                  = static_cast<UINT>(srcW);
        contentDesc.InputHeight                 = static_cast<UINT>(srcH);
        contentDesc.OutputFrameRate.Numerator   = 30;
        contentDesc.OutputFrameRate.Denominator = 1;
        contentDesc.OutputWidth                 = dstW;
        contentDesc.OutputHeight                = dstH;
        contentDesc.Usage                       = D3D11_VIDEO_USAGE_PLAYBACK_NORMAL;

        hr = gpu.videoDevice()->CreateVideoProcessorEnumerator(&contentDesc, &vpEnum_);
        if (FAILED(hr) || !vpEnum_) {
            DiagLog::instance().warn("Mirror", "CreateVideoProcessorEnumerator failed: " + hexHr(hr));
            shutdown();
            return false;
        }

        hr = gpu.videoDevice()->CreateVideoProcessor(vpEnum_, 0, &vp_);
        if (FAILED(hr) || !vp_) {
            DiagLog::instance().warn("Mirror", "CreateVideoProcessor failed: " + hexHr(hr));
            shutdown();
            return false;
        }

        // 4. Create persistent InputView & OutputViews
        D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC inViewDesc = {};
        inViewDesc.FourCC               = 0;
        inViewDesc.ViewDimension        = D3D11_VPIV_DIMENSION_TEXTURE2D;
        inViewDesc.Texture2D.MipSlice   = 0;
        inViewDesc.Texture2D.ArraySlice = 0;
        hr = gpu.videoDevice()->CreateVideoProcessorInputView(srcBgraTex_, vpEnum_, &inViewDesc, &inView_);
        if (FAILED(hr) || !inView_) {
            DiagLog::instance().warn("Mirror", "CreateVideoProcessorInputView failed: " + hexHr(hr));
            shutdown();
            return false;
        }

        D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC outViewDesc = {};
        outViewDesc.ViewDimension      = D3D11_VPOV_DIMENSION_TEXTURE2D;
        outViewDesc.Texture2D.MipSlice = 0;
        for (int i = 0; i < kNv12RingSize; ++i) {
            hr = gpu.videoDevice()->CreateVideoProcessorOutputView(nv12Pool_[i], vpEnum_, &outViewDesc, &outViews_[i]);
            if (FAILED(hr) || !outViews_[i]) {
                DiagLog::instance().warn("Mirror", "CreateVideoProcessorOutputView failed: " + hexHr(hr));
                shutdown();
                return false;
            }
        }

        // 5. Configure crisp scaling rects & BT.601 studio range color spaces
        RECT srcRect = {0, 0, srcW, srcH};
        RECT dstRect = {0, 0, static_cast<LONG>(dstW), static_cast<LONG>(dstH)};
        gpu.videoContext()->VideoProcessorSetStreamFrameFormat(vp_, 0, D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE);
        gpu.videoContext()->VideoProcessorSetStreamSourceRect(vp_, 0, TRUE, &srcRect);
        gpu.videoContext()->VideoProcessorSetStreamDestRect(vp_, 0, TRUE, &dstRect);
        gpu.videoContext()->VideoProcessorSetOutputTargetRect(vp_, TRUE, &dstRect);
        gpu.videoContext()->VideoProcessorSetStreamAutoProcessingMode(vp_, 0, FALSE);

        D3D11_VIDEO_PROCESSOR_COLOR_SPACE inCs = {};
        inCs.Usage         = 0;
        inCs.RGB_Range     = 0; // Full 0..255 BGRA
        inCs.YCbCr_Matrix  = 0; // BT.601
        inCs.YCbCr_xvYCC   = 0;
        inCs.Nominal_Range = D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_0_255;
        gpu.videoContext()->VideoProcessorSetStreamColorSpace(vp_, 0, &inCs);

        D3D11_VIDEO_PROCESSOR_COLOR_SPACE outCs = {};
        outCs.Usage         = 0;
        outCs.RGB_Range     = 0;
        outCs.YCbCr_Matrix  = 0; // BT.601 studio range for universal Android MediaCodec color accuracy
        outCs.YCbCr_xvYCC   = 0;
        outCs.Nominal_Range = D3D11_VIDEO_PROCESSOR_NOMINAL_RANGE_16_235;
        gpu.videoContext()->VideoProcessorSetOutputColorSpace(vp_, &outCs);

        srcW_       = srcW;
        srcH_       = srcH;
        dstW_       = dstW;
        dstH_       = dstH;
        ringCursor_ = 0;
        frameIdx_   = 0;
        ready_      = true;
        return true;
    }

    // Converts srcBgraTex_ -> nv12Pool_[slot] strictly on GPU (zero CPU readback!)
    ID3D11Texture2D* convertOnGpu(GpuDeviceContext& gpu) {
        if (!ready_ || !gpu.videoContext() || !gpu.context()) return nullptr;
        const int slot = ringCursor_;
        ringCursor_ = (ringCursor_ + 1) % kNv12RingSize;

        D3D11_VIDEO_PROCESSOR_STREAM stream = {};
        stream.Enable        = TRUE;
        stream.pInputSurface = inView_;

        const HRESULT hr = gpu.videoContext()->VideoProcessorBlt(vp_, outViews_[slot], frameIdx_++, 1, &stream);
        if (FAILED(hr)) {
            DiagLog::instance().warn("Mirror", "ID3D11VideoContext::VideoProcessorBlt failed: " + hexHr(hr));
            return nullptr;
        }
        gpu.context()->Flush();
        return nv12Pool_[slot];
    }

    // Explicit fallback ONLY when NO Hardware H.264 encoder exists on the system
    bool readbackNv12ForSwFallback(GpuDeviceContext& gpu, ID3D11Texture2D* nv12Tex, std::vector<uint8_t>& outNv12) {
        if (!ready_ || !gpu.device() || !gpu.context() || !nv12Tex) return false;
        if (!stagingNv12_) {
            D3D11_TEXTURE2D_DESC sd = {};
            sd.Width          = dstW_;
            sd.Height         = dstH_;
            sd.MipLevels      = 1;
            sd.ArraySize      = 1;
            sd.Format         = DXGI_FORMAT_NV12;
            sd.SampleDesc.Count = 1;
            sd.Usage          = D3D11_USAGE_STAGING;
            sd.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
            if (FAILED(gpu.device()->CreateTexture2D(&sd, nullptr, &stagingNv12_)) || !stagingNv12_) {
                return false;
            }
        }

        gpu.context()->CopyResource(stagingNv12_, nv12Tex);
        D3D11_MAPPED_SUBRESOURCE mapped = {};
        if (FAILED(gpu.context()->Map(stagingNv12_, 0, D3D11_MAP_READ, 0, &mapped)) || !mapped.pData) {
            return false;
        }

        const std::size_t ySize  = static_cast<std::size_t>(dstW_) * static_cast<std::size_t>(dstH_);
        const std::size_t uvSize = ySize / 2;
        outNv12.resize(ySize + uvSize);

        const uint8_t* srcBase = static_cast<const uint8_t*>(mapped.pData);
        for (UINT y = 0; y < dstH_; ++y) {
            std::memcpy(outNv12.data() + static_cast<std::size_t>(y) * dstW_,
                        srcBase + static_cast<std::size_t>(y) * mapped.RowPitch, dstW_);
        }
        const uint8_t* srcUv = srcBase + static_cast<std::size_t>(dstH_) * mapped.RowPitch;
        uint8_t* dstUv = outNv12.data() + ySize;
        for (UINT y = 0; y < dstH_ / 2; ++y) {
            std::memcpy(dstUv + static_cast<std::size_t>(y) * dstW_,
                        srcUv + static_cast<std::size_t>(y) * mapped.RowPitch, dstW_);
        }
        gpu.context()->Unmap(stagingNv12_, 0);
        return true;
    }

    void shutdown() {
        safeRelease(stagingNv12_);
        for (int i = 0; i < kNv12RingSize; ++i) {
            safeRelease(outViews_[i]);
            safeRelease(nv12Pool_[i]);
        }
        safeRelease(inView_);
        safeRelease(vp_);
        safeRelease(vpEnum_);
        safeRelease(srcBgraTex_);
        srcW_ = 0;
        srcH_ = 0;
        dstW_ = 0;
        dstH_ = 0;
        ready_ = false;
    }

    ID3D11Texture2D* srcBgraTexture() const noexcept { return srcBgraTex_; }
    bool             isReady() const noexcept        { return ready_; }

private:
    ID3D11Texture2D*                  srcBgraTex_  = nullptr;
    std::array<ID3D11Texture2D*, kNv12RingSize> nv12Pool_ = {};
    ID3D11VideoProcessorEnumerator*   vpEnum_      = nullptr;
    ID3D11VideoProcessor*             vp_          = nullptr;
    ID3D11VideoProcessorInputView*    inView_      = nullptr;
    std::array<ID3D11VideoProcessorOutputView*, kNv12RingSize> outViews_ = {};
    ID3D11Texture2D*                  stagingNv12_ = nullptr; // Allocated ONLY on SW encoder fallback
    int                               srcW_        = 0;
    int                               srcH_        = 0;
    uint16_t                          dstW_        = 0;
    uint16_t                          dstH_        = 0;
    int                               ringCursor_  = 0;
    UINT                              frameIdx_    = 0;
    bool                              ready_       = false;
};

// ============================================================================
// 3A. Primary GPU Capture #1: Windows.Graphics.Capture (WGC) — Single Window
//     (Isolates occluded windows completely in VRAM, zero desktop leak!)
// ============================================================================
enum class CaptureFrameStatus {
    NewFrame,
    NoChange,
    Error
};

class WgcWindowCapturer {
public:
    WgcWindowCapturer() = default;
    ~WgcWindowCapturer() { shutdown(); }

    bool init(DynamicPipelineApi& api, GpuDeviceContext& gpu, HWND targetHwnd, std::string& outErr) {
        shutdown();
        if (!api.hasWgc() || !gpu.device() || !targetHwnd) {
            outErr = "WGC WinRT APIs unavailable";
            return false;
        }

        // 1. Wrap ID3D11Device -> WinRT IDirect3DDevice (same GPU adapter!)
        IDXGIDevice* dxgiDev = nullptr;
        HRESULT hr = gpu.device()->QueryInterface(kIidIDXGIDevice, reinterpret_cast<void**>(&dxgiDev));
        if (FAILED(hr) || !dxgiDev) {
            outErr = "QI IDXGIDevice failed: " + hexHr(hr);
            return false;
        }
        IInspectable* devInsp = nullptr;
        hr = api.createD3d11FromDxgi(dxgiDev, &devInsp);
        dxgiDev->Release();
        if (FAILED(hr) || !devInsp) {
            outErr = "CreateDirect3D11DeviceFromDXGIDevice failed: " + hexHr(hr);
            return false;
        }
        hr = devInsp->QueryInterface(kIidIDirect3DDevice, reinterpret_cast<void**>(&winrtDevice_));
        devInsp->Release();
        if (FAILED(hr) || !winrtDevice_) {
            outErr = "QI IDirect3DDevice failed: " + hexHr(hr);
            shutdown();
            return false;
        }

        // 2. Create GraphicsCaptureItem strictly for targetHwnd via IGraphicsCaptureItemInterop
        const wchar_t kItemClass[] = L"Windows.Graphics.Capture.GraphicsCaptureItem";
        HSTRING_HEADER hHdrItem = {};
        HSTRING hItemClass = nullptr;
        hr = api.winCreateStringRef(kItemClass, static_cast<UINT32>(wcslen(kItemClass)), &hHdrItem, &hItemClass);
        if (FAILED(hr)) {
            outErr = "WindowsCreateStringReference(Item) failed: " + hexHr(hr);
            shutdown();
            return false;
        }
        IGraphicsCaptureItemInteropRaw* interop = nullptr;
        hr = api.roGetActivationFactory(hItemClass, kIidIGraphicsCaptureItemInterop,
                                        reinterpret_cast<void**>(&interop));
        if (FAILED(hr) || !interop) {
            outErr = "RoGetActivationFactory(GraphicsCaptureItemInterop) failed: " + hexHr(hr);
            shutdown();
            return false;
        }
        hr = interop->CreateForWindow(targetHwnd, kIidIGraphicsCaptureItem, reinterpret_cast<void**>(&item_));
        interop->Release();
        if (FAILED(hr) || !item_) {
            outErr = "CreateForWindow failed: " + hexHr(hr);
            shutdown();
            return false;
        }

        WgcSizeInt32 sz = {};
        hr = item_->get_Size(&sz);
        if (FAILED(hr) || sz.Width <= 0 || sz.Height <= 0) {
            outErr = "WGC item size invalid: " + hexHr(hr);
            shutdown();
            return false;
        }
        poolSize_ = sz;

        // 3. Create Free-Threaded Direct3D11CaptureFramePool (zero DispatcherQueue required!)
        const wchar_t kPoolClass[] = L"Windows.Graphics.Capture.Direct3D11CaptureFramePool";
        HSTRING_HEADER hHdrPool = {};
        HSTRING hPoolClass = nullptr;
        hr = api.winCreateStringRef(kPoolClass, static_cast<UINT32>(wcslen(kPoolClass)), &hHdrPool, &hPoolClass);
        if (FAILED(hr)) {
            outErr = "WindowsCreateStringReference(Pool) failed: " + hexHr(hr);
            shutdown();
            return false;
        }
        IDirect3D11CaptureFramePoolStatics2Raw* poolStatics = nullptr;
        hr = api.roGetActivationFactory(hPoolClass, kIidIDirect3D11CaptureFramePoolStatics2,
                                        reinterpret_cast<void**>(&poolStatics));
        if (FAILED(hr) || !poolStatics) {
            outErr = "RoGetActivationFactory(FramePoolStatics2) failed: " + hexHr(hr);
            shutdown();
            return false;
        }
        hr = poolStatics->CreateFreeThreaded(winrtDevice_, kDxPixelFmtB8G8R8A8, 2, poolSize_, &framePool_);
        poolStatics->Release();
        if (FAILED(hr) || !framePool_) {
            outErr = "CreateFreeThreaded failed: " + hexHr(hr);
            shutdown();
            return false;
        }

        // 4. Create and start CaptureSession (optionally hide yellow border on Windows 11 if permitted)
        IInspectable* sessInsp = nullptr;
        hr = framePool_->CreateCaptureSession(item_, &sessInsp);
        if (FAILED(hr) || !sessInsp) {
            outErr = "CreateCaptureSession failed: " + hexHr(hr);
            shutdown();
            return false;
        }
        hr = sessInsp->QueryInterface(kIidIGraphicsCaptureSession, reinterpret_cast<void**>(&session_));
        if (SUCCEEDED(hr) && session_) {
            IGraphicsCaptureSession3Raw* sess3 = nullptr;
            if (SUCCEEDED(sessInsp->QueryInterface(kIidIGraphicsCaptureSession3, reinterpret_cast<void**>(&sess3))) && sess3) {
                sess3->put_IsBorderRequired(0); // Best-effort on Win11; safely ignored if E_ACCESSDENIED
                sess3->Release();
            }
        }
        sessInsp->Release();
        if (FAILED(hr) || !session_) {
            outErr = "QI IGraphicsCaptureSession failed: " + hexHr(hr);
            shutdown();
            return false;
        }

        hr = session_->StartCapture();
        if (FAILED(hr)) {
            outErr = "StartCapture failed: " + hexHr(hr);
            shutdown();
            return false;
        }

        targetHwnd_ = targetHwnd;
        return true;
    }

    // Copies the freshest WGC window frame directly into dstGpuBgra strictly in VRAM!
    CaptureFrameStatus captureToGpuTexture(GpuDeviceContext& gpu, ID3D11Texture2D* dstGpuBgra,
                                           int dstW, int dstH, const RECT& extRect) {
        if (!framePool_ || !gpu.context() || !dstGpuBgra) return CaptureFrameStatus::Error;

        // Drain frame pool so we ALWAYS encode the newest frame (minimum latency!)
        IDirect3D11CaptureFrameRaw* latest = nullptr;
        for (int i = 0; i < 4; ++i) {
            IDirect3D11CaptureFrameRaw* next = nullptr;
            const HRESULT hr = framePool_->TryGetNextFrame(&next);
            if (FAILED(hr)) {
                safeCloseAndRelease(latest);
                return CaptureFrameStatus::Error;
            }
            if (!next) break;
            safeCloseAndRelease(latest);
            latest = next;
        }
        if (!latest) {
            return CaptureFrameStatus::NoChange;
        }

        WgcSizeInt32 contentSz = {};
        if (SUCCEEDED(latest->get_ContentSize(&contentSz)) &&
            contentSz.Width > 0 && contentSz.Height > 0 &&
            (contentSz.Width != poolSize_.Width || contentSz.Height != poolSize_.Height)) {
            poolSize_ = contentSz;
            framePool_->Recreate(winrtDevice_, kDxPixelFmtB8G8R8A8, 2, poolSize_);
        }

        CaptureFrameStatus status = CaptureFrameStatus::Error;
        IInspectable* surface = nullptr;
        if (SUCCEEDED(latest->get_Surface(&surface)) && surface) {
            IDirect3DDxgiInterfaceAccessRaw* access = nullptr;
            if (SUCCEEDED(surface->QueryInterface(kIidIDirect3DDxgiInterfaceAccess,
                                                  reinterpret_cast<void**>(&access))) && access) {
                ID3D11Texture2D* srcTex = nullptr;
                if (SUCCEEDED(access->GetInterface(kIidID3D11Texture2D,
                                                   reinterpret_cast<void**>(&srcTex))) && srcTex) {
                    D3D11_TEXTURE2D_DESC td = {};
                    srcTex->GetDesc(&td);

                    // Compute inner DWM extended-frame crop (strips invisible Win10/11 shadow border)
                    RECT winRect = {};
                    LONG cropLeft = 0;
                    LONG cropTop  = 0;
                    if (GetWindowRect(targetHwnd_, &winRect)) {
                        cropLeft = std::max<LONG>(0, extRect.left - winRect.left);
                        cropTop  = std::max<LONG>(0, extRect.top  - winRect.top);
                    }
                    const UINT maxW = td.Width;
                    const UINT maxH = td.Height;
                    const UINT x0   = std::min<UINT>(static_cast<UINT>(cropLeft), maxW > 0 ? maxW - 1 : 0);
                    const UINT y0   = std::min<UINT>(static_cast<UINT>(cropTop),  maxH > 0 ? maxH - 1 : 0);
                    const UINT copyW = std::min<UINT>(static_cast<UINT>(dstW), maxW - x0);
                    const UINT copyH = std::min<UINT>(static_cast<UINT>(dstH), maxH - y0);

                    if (copyW > 0 && copyH > 0) {
                        D3D11_BOX box = {};
                        box.left   = x0;
                        box.top    = y0;
                        box.front  = 0;
                        box.right  = x0 + copyW;
                        box.bottom = y0 + copyH;
                        box.back   = 1;
                        gpu.context()->CopySubresourceRegion(dstGpuBgra, 0, 0, 0, 0, srcTex, 0, &box);
                        status = CaptureFrameStatus::NewFrame;
                    }
                    srcTex->Release();
                }
                access->Release();
            }
            surface->Release();
        }

        safeCloseAndRelease(latest);
        return status;
    }

    void shutdown() {
        safeCloseAndRelease(session_);
        safeCloseAndRelease(framePool_);
        safeRelease(item_);
        safeRelease(winrtDevice_);
        targetHwnd_ = nullptr;
        poolSize_   = {};
    }

private:
    IInspectable*                    winrtDevice_ = nullptr;
    IGraphicsCaptureItemRaw*         item_        = nullptr;
    IDirect3D11CaptureFramePoolRaw*  framePool_   = nullptr;
    IGraphicsCaptureSessionRaw*      session_     = nullptr;
    HWND                             targetHwnd_  = nullptr;
    WgcSizeInt32                     poolSize_    = {};
};

// ============================================================================
// 3B. Primary GPU Capture #2: DXGI Desktop Duplication (IDXGIOutputDuplication)
//     (Cropped strictly on GPU to DWMWA_EXTENDED_FRAME_BOUNDS in VRAM!)
// ============================================================================
class DxgiMonitorCapturer {
public:
    DxgiMonitorCapturer() = default;
    ~DxgiMonitorCapturer() { shutdown(); }

    bool init(GpuDeviceContext& gpu, std::string& outErr) {
        shutdown();
        if (!gpu.device() || !gpu.displayOutput1()) {
            outErr = "Adapter does not own target monitor output";
            return false;
        }
        const HRESULT hr = gpu.displayOutput1()->DuplicateOutput(gpu.device(), &dupl_);
        if (FAILED(hr) || !dupl_) {
            outErr = "IDXGIOutput1::DuplicateOutput failed: " + hexHr(hr);
            return false;
        }
        return true;
    }

    CaptureFrameStatus captureToGpuTexture(GpuDeviceContext& gpu, ID3D11Texture2D* dstGpuBgra,
                                           int dstW, int dstH, const RECT& extRect) {
        if (!dupl_ || !gpu.context() || !dstGpuBgra) return CaptureFrameStatus::Error;

        DXGI_OUTDUPL_FRAME_INFO info = {};
        IDXGIResource* res = nullptr;
        const HRESULT hr = dupl_->AcquireNextFrame(16, &info, &res);
        if (hr == DXGI_ERROR_WAIT_TIMEOUT) {
            return CaptureFrameStatus::NoChange;
        }
        if (FAILED(hr) || !res) {
            if (hr == DXGI_ERROR_ACCESS_LOST) {
                std::string dummy;
                init(gpu, dummy);
            }
            return CaptureFrameStatus::Error;
        }

        CaptureFrameStatus status = CaptureFrameStatus::Error;
        ID3D11Texture2D* desktopTex = nullptr;
        if (SUCCEEDED(res->QueryInterface(kIidID3D11Texture2D, reinterpret_cast<void**>(&desktopTex))) && desktopTex) {
            D3D11_TEXTURE2D_DESC td = {};
            desktopTex->GetDesc(&td);

            const RECT& mon = gpu.monitorRect();
            const LONG relLeft = std::max<LONG>(0, extRect.left - mon.left);
            const LONG relTop  = std::max<LONG>(0, extRect.top  - mon.top);
            const UINT x0      = std::min<UINT>(static_cast<UINT>(relLeft), td.Width > 0 ? td.Width - 1 : 0);
            const UINT y0      = std::min<UINT>(static_cast<UINT>(relTop),  td.Height > 0 ? td.Height - 1 : 0);
            const UINT copyW   = std::min<UINT>(static_cast<UINT>(dstW), td.Width - x0);
            const UINT copyH   = std::min<UINT>(static_cast<UINT>(dstH), td.Height - y0);

            if (copyW > 0 && copyH > 0) {
                D3D11_BOX box = {};
                box.left   = x0;
                box.top    = y0;
                box.front  = 0;
                box.right  = x0 + copyW;
                box.bottom = y0 + copyH;
                box.back   = 1;
                gpu.context()->CopySubresourceRegion(dstGpuBgra, 0, 0, 0, 0, desktopTex, 0, &box);
                status = CaptureFrameStatus::NewFrame;
            }
            desktopTex->Release();
        }
        res->Release();
        dupl_->ReleaseFrame();
        return status;
    }

    void shutdown() {
        safeRelease(dupl_);
    }

private:
    IDXGIOutputDuplication* dupl_ = nullptr;
};

// ============================================================================
// 4. Async Event Pump for Hardware Media Foundation MFTs (QuickSync / NVENC)
// ============================================================================
class AsyncMftEventPump final : public IMFAsyncCallback {
public:
    AsyncMftEventPump() = default;

    void start(IMFMediaEventGenerator* evGen) {
        std::lock_guard<std::mutex> lk(mtx_);
        evGen_ = evGen;
        if (evGen_) evGen_->AddRef();
        stopped_     = false;
        needInputs_  = 0;
        haveOutputs_ = 0;
        hadError_    = false;
        if (evGen_) {
            evGen_->BeginGetEvent(this, nullptr);
        }
    }

    void stop() {
        IMFMediaEventGenerator* toRelease = nullptr;
        {
            std::lock_guard<std::mutex> lk(mtx_);
            stopped_ = true;
            toRelease = evGen_;
            evGen_ = nullptr;
        }
        cv_.notify_all();
        if (toRelease) toRelease->Release();
    }

    bool waitForNeedInputOrOutput(int timeoutMs, bool& outHasOutput, bool& outNeedInput) {
        std::unique_lock<std::mutex> lk(mtx_);
        cv_.wait_for(lk, std::chrono::milliseconds(timeoutMs), [&]() {
            return stopped_ || hadError_ || haveOutputs_ > 0 || needInputs_ > 0;
        });
        outHasOutput = (haveOutputs_ > 0);
        outNeedInput = (needInputs_ > 0);
        return !stopped_ && !hadError_ && (outHasOutput || outNeedInput);
    }

    bool consumeNeedInput() {
        std::lock_guard<std::mutex> lk(mtx_);
        if (needInputs_ <= 0) return false;
        --needInputs_;
        return true;
    }

    bool consumeHaveOutput() {
        std::lock_guard<std::mutex> lk(mtx_);
        if (haveOutputs_ <= 0) return false;
        --haveOutputs_;
        return true;
    }

    bool waitForOutput(int timeoutMs) {
        std::unique_lock<std::mutex> lk(mtx_);
        cv_.wait_for(lk, std::chrono::milliseconds(timeoutMs), [&]() {
            return stopped_ || hadError_ || haveOutputs_ > 0;
        });
        if (haveOutputs_ > 0) {
            --haveOutputs_;
            return true;
        }
        return false;
    }

    // IUnknown
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, kIidIMFAsyncCallback)) {
            *ppv = static_cast<IMFAsyncCallback*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }

    ULONG STDMETHODCALLTYPE AddRef() override {
        return static_cast<ULONG>(refCount_.fetch_add(1, std::memory_order_relaxed) + 1);
    }

    ULONG STDMETHODCALLTYPE Release() override {
        const long c = refCount_.fetch_sub(1, std::memory_order_acq_rel) - 1;
        if (c == 0) delete this;
        return static_cast<ULONG>(c);
    }

    // IMFAsyncCallback
    HRESULT STDMETHODCALLTYPE GetParameters(DWORD*, DWORD*) override {
        return E_NOTIMPL;
    }

    HRESULT STDMETHODCALLTYPE Invoke(IMFAsyncResult* pAsyncResult) override {
        IMFMediaEventGenerator* gen = nullptr;
        {
            std::lock_guard<std::mutex> lk(mtx_);
            if (stopped_ || !evGen_) return S_OK;
            gen = evGen_;
            gen->AddRef();
        }

        IMFMediaEvent* ev = nullptr;
        HRESULT hr = gen->EndGetEvent(pAsyncResult, &ev);
        if (SUCCEEDED(hr) && ev) {
            MediaEventType mt = MEUnknown;
            if (SUCCEEDED(ev->GetType(&mt))) {
                std::lock_guard<std::mutex> lk(mtx_);
                if (mt == kMeTransformNeedInput) {
                    ++needInputs_;
                } else if (mt == kMeTransformHaveOutput) {
                    ++haveOutputs_;
                } else if (mt == kMeError) {
                    hadError_ = true;
                }
            }
            ev->Release();
            cv_.notify_all();
        }

        {
            std::lock_guard<std::mutex> lk(mtx_);
            if (!stopped_ && evGen_ && !hadError_) {
                evGen_->BeginGetEvent(this, nullptr);
            }
        }
        gen->Release();
        return S_OK;
    }

private:
    ~AsyncMftEventPump() {
        if (evGen_) evGen_->Release();
    }

    std::atomic<long>       refCount_{1};
    std::mutex              mtx_;
    std::condition_variable cv_;
    IMFMediaEventGenerator* evGen_       = nullptr;
    bool                    stopped_     = true;
    bool                    hadError_    = false;
    int                     needInputs_  = 0;
    int                     haveOutputs_ = 0;
};

// ============================================================================
// 5. Hardware Zero-Copy H.264 MFT Encoder (IMFDXGIDeviceManager + Async MFT)
// ============================================================================
class MfZeroCopyH264Encoder {
public:
    MfZeroCopyH264Encoder() = default;
    ~MfZeroCopyH264Encoder() { shutdown(); }

    bool init(DynamicPipelineApi& api, GpuDeviceContext* gpu,
              uint16_t width, uint16_t height, uint8_t fps, uint16_t bitrateKbps,
              bool allowSwFallback = true) {
        shutdown();
        api_     = &api;
        width_   = width;
        height_  = height;
        fps_     = std::clamp<uint8_t>(fps, 10, 60);
        bitrate_ = static_cast<uint32_t>(std::clamp<uint16_t>(bitrateKbps, 400, 8000)) * 1000u;

        // Path 1: Strict Hardware H.264 MFT matched to the exact GPU adapter LUID (QuickSync / NVENC)
        if (gpu && gpu->dxgiManager() && api.hasZeroCopyMf()) {
            if (tryInitHardwareMft(api, *gpu)) {
                return true;
            }
        }

        if (!allowSwFallback) {
            return false;
        }

        // Path 2: Explicit (non-silent!) fallback to Microsoft Software H.264 MFT
        DiagLog::instance().warn("Mirror", "Hardware H.264 MFT unavailable on adapter '" +
                                           (gpu ? gpu->adapterShortName() : std::string("None")) +
                                           "' — falling back explicitly to Software H.264 MFT (Zero-Copy: NO)");
        return tryInitSoftwareMft(api);
    }

    // Zero-Copy GPU encode: feeds GPU NV12 ID3D11Texture2D directly via MFCreateDXGISurfaceBuffer!
    bool encodeGpuNv12Texture(ID3D11Texture2D* nv12Tex, bool forceIdr, std::vector<uint8_t>& outAnnexB) {
        outAnnexB.clear();
        if (!mft_ || !api_ || !nv12Tex || !isZeroCopy_ || !api_->mfCreateDxgiSurfBuf) return false;

        if (isAsync_ && eventPump_) {
            // Drain any already-ready output first so the HW encoder pipeline never backs up
            bool hasOut = false;
            bool needIn = false;
            for (int pre = 0; pre < 3; ++pre) {
                if (!eventPump_->waitForNeedInputOrOutput(150, hasOut, needIn)) {
                    return false;
                }
                if (hasOut && eventPump_->consumeHaveOutput()) {
                    drainSingleOutput(outAnnexB);
                }
                if (needIn) break;
            }
            if (!eventPump_->consumeNeedInput()) {
                return !outAnnexB.empty();
            }
        }

        applyForceKeyframeIfNeeded(forceIdr);

        IMFSample* inSample = nullptr;
        IMFMediaBuffer* dxgiBuf = nullptr;
        if (FAILED(api_->mfCreateSample(&inSample)) || !inSample) return false;

        HRESULT hr = api_->mfCreateDxgiSurfBuf(kIidID3D11Texture2D, nv12Tex, 0, FALSE, &dxgiBuf);
        if (FAILED(hr) || !dxgiBuf) {
            inSample->Release();
            DiagLog::instance().warn("Mirror", "MFCreateDXGISurfaceBuffer failed: " + hexHr(hr));
            return false;
        }

        // Set exact contiguous length via IMF2DBuffer (required by Intel QSV & NVIDIA NVENC MFTs)
        DWORD bufLen = static_cast<DWORD>(static_cast<std::size_t>(width_) * static_cast<std::size_t>(height_) * 3 / 2);
        IMF2DBuffer* buf2d = nullptr;
        if (SUCCEEDED(dxgiBuf->QueryInterface(kIidIMF2DBuffer, reinterpret_cast<void**>(&buf2d))) && buf2d) {
            DWORD contigLen = 0;
            if (SUCCEEDED(buf2d->GetContiguousLength(&contigLen)) && contigLen > 0) {
                bufLen = contigLen;
            }
            buf2d->Release();
        }
        dxgiBuf->SetCurrentLength(bufLen);

        inSample->AddBuffer(dxgiBuf);
        const LONGLONG dur100ns = 10'000'000LL / static_cast<LONGLONG>(fps_);
        inSample->SetSampleTime(static_cast<LONGLONG>(sampleIndex_) * dur100ns);
        inSample->SetSampleDuration(dur100ns);
        ++sampleIndex_;

        const HRESULT inHr = mft_->ProcessInput(0, inSample, 0);
        dxgiBuf->Release();
        inSample->Release();
        if (FAILED(inHr) && inHr != MF_E_NOTACCEPTING) {
            DiagLog::instance().warn("Mirror", "HW MFT ProcessInput failed: " + hexHr(inHr));
            return false;
        }

        if (isAsync_ && eventPump_) {
            if (eventPump_->waitForOutput(120)) {
                drainSingleOutput(outAnnexB);
                while (eventPump_->consumeHaveOutput()) {
                    drainSingleOutput(outAnnexB);
                }
            }
        } else {
            drainSyncOutputs(outAnnexB);
        }
        return !outAnnexB.empty();
    }

    // Explicit CPU-buffer encode (ONLY used when HW MFT failed and SW MFT fallback is active)
    bool encodeCpuNv12Buffer(const uint8_t* nv12Data, std::size_t nv12Bytes,
                             bool forceIdr, std::vector<uint8_t>& outAnnexB) {
        outAnnexB.clear();
        if (!mft_ || !api_ || !nv12Data || nv12Bytes == 0) return false;

        applyForceKeyframeIfNeeded(forceIdr);

        IMFSample* inSample = nullptr;
        IMFMediaBuffer* inBuf = nullptr;
        if (FAILED(api_->mfCreateSample(&inSample)) || !inSample) return false;
        if (FAILED(api_->mfCreateMemBuf(static_cast<DWORD>(nv12Bytes), &inBuf)) || !inBuf) {
            inSample->Release();
            return false;
        }
        BYTE* dst = nullptr;
        if (SUCCEEDED(inBuf->Lock(&dst, nullptr, nullptr)) && dst) {
            std::memcpy(dst, nv12Data, nv12Bytes);
            inBuf->Unlock();
            inBuf->SetCurrentLength(static_cast<DWORD>(nv12Bytes));
        }
        inSample->AddBuffer(inBuf);
        const LONGLONG dur100ns = 10'000'000LL / static_cast<LONGLONG>(fps_);
        inSample->SetSampleTime(static_cast<LONGLONG>(sampleIndex_) * dur100ns);
        inSample->SetSampleDuration(dur100ns);
        ++sampleIndex_;

        const HRESULT inHr = mft_->ProcessInput(0, inSample, 0);
        inBuf->Release();
        inSample->Release();
        if (FAILED(inHr) && inHr != MF_E_NOTACCEPTING) return false;

        drainSyncOutputs(outAnnexB);
        return !outAnnexB.empty();
    }

    void shutdown() {
        if (eventPump_) {
            eventPump_->stop();
            eventPump_->Release();
            eventPump_ = nullptr;
        }
        if (mft_) {
            mft_->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
            mft_->ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
        }
        safeRelease(codecApi_);
        safeRelease(mft_);
        api_          = nullptr;
        isHardware_   = false;
        isZeroCopy_   = false;
        isAsync_      = false;
        encoderName_.clear();
    }

    bool               isHardware() const noexcept { return isHardware_; }
    bool               isZeroCopy() const noexcept { return isZeroCopy_; }
    const std::string& encoderName() const noexcept { return encoderName_; }

private:
    bool tryInitHardwareMft(DynamicPipelineApi& api, GpuDeviceContext& gpu) {
        MFT_REGISTER_TYPE_INFO inInfo  = {kMfMediaTypeVideo, kMfVideoFormatNv12};
        MFT_REGISTER_TYPE_INFO outInfo = {kMfMediaTypeVideo, kMfVideoFormatH264};

        IMFActivate** acts = nullptr;
        UINT32 count = 0;

        // 1. Enumerate hardware H.264 MFTs pinned to the exact chosen adapter LUID (MFTEnum2)
        if (api.mftEnum2 && api.mfCreateAttributes) {
            IMFAttributes* enumAttrs = nullptr;
            if (SUCCEEDED(api.mfCreateAttributes(&enumAttrs, 1)) && enumAttrs) {
                const LUID luid = gpu.adapterLuid();
                enumAttrs->SetBlob(kMftEnumAdapterLuid, reinterpret_cast<const UINT8*>(&luid), sizeof(luid));
                const HRESULT hr = api.mftEnum2(
                    kMftCategoryVideoEncoder,
                    kMftFlagHardware | kMftFlagSortAndFilter,
                    &inInfo, &outInfo, enumAttrs, &acts, &count);
                enumAttrs->Release();
                if (FAILED(hr)) {
                    acts  = nullptr;
                    count = 0;
                }
            }
        }

        // 2. Fallback enumeration across hardware H.264 MFTs if MFTEnum2 returned 0
        if ((!acts || count == 0) && api.mftEnumEx) {
            const HRESULT hr = api.mftEnumEx(
                kMftCategoryVideoEncoder,
                kMftFlagHardware | kMftFlagSortAndFilter,
                &inInfo, &outInfo, &acts, &count);
            if (FAILED(hr)) {
                acts  = nullptr;
                count = 0;
            }
        }

        if (!acts || count == 0) {
            return false;
        }

        // Order candidates so the vendor matching our D3D11 adapter is tried first
        std::vector<UINT32> order;
        order.reserve(count);
        auto vendorMatches = [&](IMFActivate* act) -> bool {
            wchar_t* nameW = nullptr;
            UINT32 nameLen = 0;
            bool match = false;
            if (act && SUCCEEDED(act->GetAllocatedString(kMftFriendlyNameAttr, &nameW, &nameLen)) && nameW) {
                std::string s = wideToUtf8Local(std::wstring(nameW, nameLen));
                if (gpu.adapterVendorId() == 0x8086 &&
                    (s.find("Intel") != std::string::npos || s.find("Quick Sync") != std::string::npos)) {
                    match = true;
                } else if (gpu.adapterVendorId() == 0x10DE &&
                           (s.find("NVIDIA") != std::string::npos || s.find("NVENC") != std::string::npos)) {
                    match = true;
                } else if (gpu.adapterVendorId() == 0x1002 &&
                           (s.find("AMD") != std::string::npos || s.find("AMF") != std::string::npos)) {
                    match = true;
                }
                CoTaskMemFree(nameW);
            }
            return match;
        };
        for (UINT32 i = 0; i < count; ++i) {
            if (vendorMatches(acts[i])) order.push_back(i);
        }
        for (UINT32 i = 0; i < count; ++i) {
            if (!vendorMatches(acts[i])) order.push_back(i);
        }

        bool ok = false;
        for (UINT32 idx : order) {
            IMFActivate* act = acts[idx];
            if (!act) continue;

            std::string friendly = "HW H.264 MFT";
            wchar_t* nameW = nullptr;
            UINT32 nameLen = 0;
            if (SUCCEEDED(act->GetAllocatedString(kMftFriendlyNameAttr, &nameW, &nameLen)) && nameW) {
                friendly = wideToUtf8Local(std::wstring(nameW, nameLen));
                CoTaskMemFree(nameW);
            }

            IMFTransform* cand = nullptr;
            HRESULT hr = act->ActivateObject(kIidIMFTransform, reinterpret_cast<void**>(&cand));
            if (FAILED(hr) || !cand) {
                DiagLog::instance().warn("Mirror", "HW MFT '" + friendly +
                                                   "' ActivateObject failed: " + hexHr(hr));
                continue;
            }

            if (configureActivatedMft(api, cand, gpu.dxgiManager(), friendly, true)) {
                ok = true;
                break;
            }
            cand->Release();
            act->ShutdownObject();
        }

        for (UINT32 i = 0; i < count; ++i) {
            if (acts[i]) acts[i]->Release();
        }
        CoTaskMemFree(acts);
        return ok;
    }

    bool tryInitSoftwareMft(DynamicPipelineApi& api) {
        IMFTransform* cand = nullptr;
        const HRESULT hr = CoCreateInstance(kClsidMsH264EncoderMft, nullptr, CLSCTX_INPROC_SERVER,
                                            kIidIMFTransform, reinterpret_cast<void**>(&cand));
        if (FAILED(hr) || !cand) return false;
        if (!configureActivatedMft(api, cand, nullptr, "Microsoft H.264 Software MFT", false)) {
            cand->Release();
            return false;
        }
        return true;
    }

    bool configureActivatedMft(DynamicPipelineApi& api,
                               IMFTransform* cand,
                               IMFDXGIDeviceManager* dxgiMgr,
                               const std::string& friendlyName,
                               bool expectHardwareZeroCopy) {
        // 1. Unlock Async MFT when MF_TRANSFORM_ASYNC == TRUE (QuickSync / NVENC)
        bool isAsync = false;
        UINT32 d3d11Aware = 0;
        IMFAttributes* attrs = nullptr;
        if (SUCCEEDED(cand->GetAttributes(&attrs)) && attrs) {
            UINT32 asyncFlag = 0;
            if (SUCCEEDED(attrs->GetUINT32(kMfTransformAsync, &asyncFlag)) && asyncFlag != 0) {
                isAsync = true;
                attrs->SetUINT32(kMfTransformAsyncUnlock, 1);
            }
            attrs->GetUINT32(kMfSaD3d11Aware, &d3d11Aware);
            attrs->Release();
        }

        // 2. Bind IMFDXGIDeviceManager for true Zero-Copy VRAM input
        bool boundD3d = false;
        if (expectHardwareZeroCopy) {
            if (!dxgiMgr) return false;
            const HRESULT d3dHr = cand->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER,
                                                       reinterpret_cast<ULONG_PTR>(dxgiMgr));
            if (FAILED(d3dHr)) {
                DiagLog::instance().warn("Mirror", "MFT '" + friendlyName +
                                                   "' rejected MFT_MESSAGE_SET_D3D_MANAGER: " + hexHr(d3dHr));
                return false;
            }
            boundD3d = true;
        }

        // 3. Configure ICodecAPI low-latency settings before AND after setting types
        ICodecAPI* capi = nullptr;
        cand->QueryInterface(kIidICodecAPI, reinterpret_cast<void**>(&capi));
        auto configureLowLatency = [&]() {
            if (!capi) return;
            auto setBoolProp = [&](const GUID& g, bool v) {
                VARIANT var;
                VariantInit(&var);
                var.vt      = VT_BOOL;
                var.boolVal = v ? VARIANT_TRUE : VARIANT_FALSE;
                capi->SetValue(&g, &var);
            };
            auto setUi4Prop = [&](const GUID& g, ULONG v) {
                VARIANT var;
                VariantInit(&var);
                var.vt    = VT_UI4;
                var.ulVal = v;
                capi->SetValue(&g, &var);
            };
            setBoolProp(kCodecApiAvLowLatencyMode, true);
            setUi4Prop(kCodecApiAvEncMpvDefaultBPictureCount, 0);               // Strictly 0 B-frames!
            setUi4Prop(kCodecApiAvEncCommonRateControlMode, 0);                 // CBR
            setUi4Prop(kCodecApiAvEncCommonMeanBitRate, bitrate_);
            setUi4Prop(kCodecApiAvEncMpvGopSize, static_cast<ULONG>(fps_) * 2u); // 2s IDR interval
        };
        configureLowLatency();

        // 4. Configure Output Media Type (H.264) FIRST (trying Base -> Main -> default profile)
        auto trySetOutProfile = [&](UINT32 profile) -> HRESULT {
            IMFMediaType* outType = nullptr;
            if (FAILED(api.mfCreateType(&outType)) || !outType) return E_OUTOFMEMORY;
            outType->SetGUID(kMfMtMajorType, kMfMediaTypeVideo);
            outType->SetGUID(kMfMtSubtype, kMfVideoFormatH264);
            outType->SetUINT32(kMfMtAvgBitrate, bitrate_);
            outType->SetUINT32(kMfMtInterlaceMode, kInterlaceProgressive);
            outType->SetUINT64(kMfMtFrameSize, packU32Pair(width_, height_));
            outType->SetUINT64(kMfMtFrameRate, packU32Pair(fps_, 1));
            outType->SetUINT64(kMfMtPixelAspectRatio, packU32Pair(1, 1));
            if (profile != 0) {
                outType->SetUINT32(kMfMtMpeg2Profile, profile);
            }
            const HRESULT hr = cand->SetOutputType(0, outType, 0);
            outType->Release();
            return hr;
        };

        HRESULT hr = trySetOutProfile(kH264ProfileBase);
        if (FAILED(hr)) hr = trySetOutProfile(kH264ProfileMain);
        if (FAILED(hr)) hr = trySetOutProfile(0);
        if (FAILED(hr)) {
            DiagLog::instance().warn("Mirror", "MFT '" + friendlyName + "' SetOutputType failed: " + hexHr(hr));
            safeRelease(capi);
            return false;
        }

        // 5. Configure Input Media Type (NV12)
        IMFMediaType* inType = nullptr;
        if (FAILED(api.mfCreateType(&inType)) || !inType) {
            safeRelease(capi);
            return false;
        }
        inType->SetGUID(kMfMtMajorType, kMfMediaTypeVideo);
        inType->SetGUID(kMfMtSubtype, kMfVideoFormatNv12);
        inType->SetUINT32(kMfMtInterlaceMode, kInterlaceProgressive);
        inType->SetUINT64(kMfMtFrameSize, packU32Pair(width_, height_));
        inType->SetUINT64(kMfMtFrameRate, packU32Pair(fps_, 1));
        inType->SetUINT64(kMfMtPixelAspectRatio, packU32Pair(1, 1));
        hr = cand->SetInputType(0, inType, 0);
        inType->Release();
        if (FAILED(hr)) {
            DiagLog::instance().warn("Mirror", "MFT '" + friendlyName + "' SetInputType(NV12) failed: " + hexHr(hr));
            safeRelease(capi);
            return false;
        }

        configureLowLatency();

        MFT_OUTPUT_STREAM_INFO outStreamInfo = {};
        if (SUCCEEDED(cand->GetOutputStreamInfo(0, &outStreamInfo))) {
            mftProvidesOutputSamples_ = (outStreamInfo.dwFlags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES |
                                                                   MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES)) != 0;
            outBufBytes_ = std::max<DWORD>(outStreamInfo.cbSize, 256 * 1024);
        }

        // 6. Start streaming (attaching Async event pump for Async Hardware MFTs!)
        AsyncMftEventPump* pump = nullptr;
        if (isAsync) {
            IMFMediaEventGenerator* evGen = nullptr;
            hr = cand->QueryInterface(kIidIMFMediaEventGenerator, reinterpret_cast<void**>(&evGen));
            if (FAILED(hr) || !evGen) {
                DiagLog::instance().warn("Mirror", "Async MFT '" + friendlyName + "' missing IMFMediaEventGenerator");
                safeRelease(capi);
                return false;
            }
            pump = new AsyncMftEventPump();
            pump->start(evGen);
            evGen->Release();
        }

        cand->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
        cand->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);

        mft_         = cand;
        codecApi_    = capi;
        eventPump_   = pump;
        isAsync_     = isAsync;
        isHardware_  = expectHardwareZeroCopy;
        isZeroCopy_  = expectHardwareZeroCopy && boundD3d;
        encoderName_ = friendlyName;
        sampleIndex_ = 0;

        DiagLog::instance().info("Mirror", "Initialized H.264 MFT: '" + encoderName_ +
                                           "' (async=" + std::string(isAsync_ ? "1" : "0") +
                                           ", d3d11Aware=" + std::to_string(d3d11Aware) +
                                           ", zeroCopy=" + std::string(isZeroCopy_ ? "YES" : "NO") + ")");
        return true;
    }

    void applyForceKeyframeIfNeeded(bool forceIdr) {
        if (forceIdr && codecApi_) {
            VARIANT var;
            VariantInit(&var);
            var.vt    = VT_UI4;
            var.ulVal = 1;
            codecApi_->SetValue(&kCodecApiAvEncVideoForceKeyFrame, &var);
        }
    }

    void drainSingleOutput(std::vector<uint8_t>& outAnnexB) {
        MFT_OUTPUT_DATA_BUFFER outData = {};
        outData.dwStreamID = 0;
        IMFSample* allocSample = nullptr;
        IMFMediaBuffer* allocBuf = nullptr;

        if (!mftProvidesOutputSamples_) {
            if (FAILED(api_->mfCreateSample(&allocSample)) || !allocSample) return;
            if (FAILED(api_->mfCreateMemBuf(outBufBytes_, &allocBuf)) || !allocBuf) {
                allocSample->Release();
                return;
            }
            allocSample->AddBuffer(allocBuf);
            outData.pSample = allocSample;
        }

        DWORD status = 0;
        const HRESULT outHr = mft_->ProcessOutput(0, 1, &outData, &status);
        if (outHr == MF_E_TRANSFORM_STREAM_CHANGE) {
            IMFMediaType* newOut = nullptr;
            if (SUCCEEDED(mft_->GetOutputAvailableType(0, 0, &newOut)) && newOut) {
                mft_->SetOutputType(0, newOut, 0);
                newOut->Release();
            }
            MFT_OUTPUT_STREAM_INFO si = {};
            if (SUCCEEDED(mft_->GetOutputStreamInfo(0, &si))) {
                mftProvidesOutputSamples_ = (si.dwFlags & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES |
                                                           MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES)) != 0;
                outBufBytes_ = std::max<DWORD>(si.cbSize, 256 * 1024);
            }
            if (outData.pEvents) { outData.pEvents->Release(); outData.pEvents = nullptr; }
            if (allocBuf) { allocBuf->Release(); allocBuf = nullptr; }
            if (allocSample) { allocSample->Release(); allocSample = nullptr; }
            // Retry once immediately in case the MFT already has the post-change sample ready
            MFT_OUTPUT_DATA_BUFFER retryData = {};
            retryData.dwStreamID = 0;
            if (!mftProvidesOutputSamples_) {
                if (FAILED(api_->mfCreateSample(&allocSample)) || !allocSample) return;
                if (FAILED(api_->mfCreateMemBuf(outBufBytes_, &allocBuf)) || !allocBuf) {
                    allocSample->Release();
                    return;
                }
                allocSample->AddBuffer(allocBuf);
                retryData.pSample = allocSample;
            }
            DWORD retryStatus = 0;
            const HRESULT retryHr = mft_->ProcessOutput(0, 1, &retryData, &retryStatus);
            if (SUCCEEDED(retryHr) && retryData.pSample) {
                IMFMediaBuffer* contiguous = nullptr;
                if (SUCCEEDED(retryData.pSample->ConvertToContiguousBuffer(&contiguous)) && contiguous) {
                    BYTE* pBytes = nullptr;
                    DWORD curLen = 0;
                    if (SUCCEEDED(contiguous->Lock(&pBytes, nullptr, &curLen)) && pBytes && curLen > 0) {
                        const std::size_t oldSz = outAnnexB.size();
                        outAnnexB.resize(oldSz + curLen);
                        std::memcpy(outAnnexB.data() + oldSz, pBytes, curLen);
                        contiguous->Unlock();
                    }
                    contiguous->Release();
                }
                if (mftProvidesOutputSamples_) retryData.pSample->Release();
            }
            if (retryData.pEvents) retryData.pEvents->Release();
            if (allocBuf) allocBuf->Release();
            if (allocSample) allocSample->Release();
            return;
        } else if (SUCCEEDED(outHr) && outData.pSample) {
            IMFMediaBuffer* contiguous = nullptr;
            if (SUCCEEDED(outData.pSample->ConvertToContiguousBuffer(&contiguous)) && contiguous) {
                BYTE* pBytes = nullptr;
                DWORD curLen = 0;
                if (SUCCEEDED(contiguous->Lock(&pBytes, nullptr, &curLen)) && pBytes && curLen > 0) {
                    const std::size_t oldSz = outAnnexB.size();
                    outAnnexB.resize(oldSz + curLen);
                    std::memcpy(outAnnexB.data() + oldSz, pBytes, curLen);
                    contiguous->Unlock();
                }
                contiguous->Release();
            }
            if (mftProvidesOutputSamples_) {
                outData.pSample->Release();
            }
        }
        if (outData.pEvents) outData.pEvents->Release();
        if (allocBuf) allocBuf->Release();
        if (allocSample) allocSample->Release();
    }

    void drainSyncOutputs(std::vector<uint8_t>& outAnnexB) {
        for (int iter = 0; iter < 4; ++iter) {
            const std::size_t before = outAnnexB.size();
            MFT_OUTPUT_DATA_BUFFER outData = {};
            outData.dwStreamID = 0;
            IMFSample* allocSample = nullptr;
            IMFMediaBuffer* allocBuf = nullptr;

            if (!mftProvidesOutputSamples_) {
                if (FAILED(api_->mfCreateSample(&allocSample)) || !allocSample) break;
                if (FAILED(api_->mfCreateMemBuf(outBufBytes_, &allocBuf)) || !allocBuf) {
                    allocSample->Release();
                    break;
                }
                allocSample->AddBuffer(allocBuf);
                outData.pSample = allocSample;
            }

            DWORD status = 0;
            const HRESULT outHr = mft_->ProcessOutput(0, 1, &outData, &status);
            if (outHr == MF_E_TRANSFORM_NEED_MORE_INPUT) {
                if (allocBuf) allocBuf->Release();
                if (allocSample) allocSample->Release();
                break;
            }
            if (outHr == MF_E_TRANSFORM_STREAM_CHANGE) {
                if (allocBuf) allocBuf->Release();
                if (allocSample) allocSample->Release();
                IMFMediaType* newOut = nullptr;
                if (SUCCEEDED(mft_->GetOutputAvailableType(0, 0, &newOut)) && newOut) {
                    mft_->SetOutputType(0, newOut, 0);
                    newOut->Release();
                }
                continue;
            }
            if (SUCCEEDED(outHr) && outData.pSample) {
                IMFMediaBuffer* contiguous = nullptr;
                if (SUCCEEDED(outData.pSample->ConvertToContiguousBuffer(&contiguous)) && contiguous) {
                    BYTE* pBytes = nullptr;
                    DWORD curLen = 0;
                    if (SUCCEEDED(contiguous->Lock(&pBytes, nullptr, &curLen)) && pBytes && curLen > 0) {
                        const std::size_t oldSz = outAnnexB.size();
                        outAnnexB.resize(oldSz + curLen);
                        std::memcpy(outAnnexB.data() + oldSz, pBytes, curLen);
                        contiguous->Unlock();
                    }
                    contiguous->Release();
                }
                if (mftProvidesOutputSamples_) {
                    outData.pSample->Release();
                }
            }
            if (outData.pEvents) outData.pEvents->Release();
            if (allocBuf) allocBuf->Release();
            if (allocSample) allocSample->Release();
            if (FAILED(outHr) || outAnnexB.size() == before) break;
        }
    }

    DynamicPipelineApi* api_        = nullptr;
    IMFTransform*       mft_        = nullptr;
    ICodecAPI*          codecApi_   = nullptr;
    AsyncMftEventPump*  eventPump_  = nullptr;
    uint16_t            width_      = 0;
    uint16_t            height_     = 0;
    uint8_t             fps_        = 24;
    uint32_t            bitrate_    = 1800000;
    bool                isHardware_ = false;
    bool                isZeroCopy_ = false;
    bool                isAsync_    = false;
    bool                mftProvidesOutputSamples_ = false;
    DWORD               outBufBytes_ = 256 * 1024;
    uint64_t            sampleIndex_ = 0;
    std::string         encoderName_;
};

// ============================================================================
// 6. Last-Resort PrintWindow Fallback (ONLY if both WGC and DXGI fail!)
// ============================================================================
class PrintWindowFallback {
public:
    PrintWindowFallback() = default;
    ~PrintWindowFallback() { shutdown(); }

    bool captureBgraToGpuOrCpu(HWND hwnd, int srcW, int srcH,
                               uint16_t dstW, uint16_t dstH,
                               GpuDeviceContext* gpu, ID3D11Texture2D* dstGpuBgra,
                               std::vector<uint8_t>& outCpuNv12) {
        if (!memSrcDc_) memSrcDc_ = CreateCompatibleDC(nullptr);
        if (!memDstDc_) memDstDc_ = CreateCompatibleDC(nullptr);
        if (!memSrcDc_ || !memDstDc_) return false;

        const int targetW = (gpu && dstGpuBgra) ? srcW : static_cast<int>(dstW);
        const int targetH = (gpu && dstGpuBgra) ? srcH : static_cast<int>(dstH);

        if (srcW != allocSrcW_ || srcH != allocSrcH_ || targetW != allocDstW_ || targetH != allocDstH_) {
            releaseBitmaps();
            HDC screenDc = GetDC(nullptr);
            srcBmp_ = CreateCompatibleBitmap(screenDc, srcW, srcH);
            if (screenDc) ReleaseDC(nullptr, screenDc);

            BITMAPINFO bmi = {};
            bmi.bmiHeader.biSize        = sizeof(BITMAPINFOHEADER);
            bmi.bmiHeader.biWidth       = targetW;
            bmi.bmiHeader.biHeight      = -targetH; // Top-down BGRA
            bmi.bmiHeader.biPlanes      = 1;
            bmi.bmiHeader.biBitCount    = 32;
            bmi.bmiHeader.biCompression = BI_RGB;
            void* bits = nullptr;
            dstBmp_    = CreateDIBSection(memDstDc_, &bmi, DIB_RGB_COLORS, &bits, nullptr, 0);
            dstBgraPtr_ = static_cast<uint8_t*>(bits);
            allocSrcW_ = srcW;
            allocSrcH_ = srcH;
            allocDstW_ = targetW;
            allocDstH_ = targetH;
        }
        if (!srcBmp_ || !dstBmp_ || !dstBgraPtr_) return false;

        HGDIOBJ oldSrc = SelectObject(memSrcDc_, srcBmp_);
        BOOL captured = PrintWindow(hwnd, memSrcDc_, PW_RENDERFULLCONTENT);
        if (!captured) {
            HDC winDc = GetWindowDC(hwnd);
            if (winDc) {
                captured = BitBlt(memSrcDc_, 0, 0, srcW, srcH, winDc, 0, 0, SRCCOPY);
                ReleaseDC(hwnd, winDc);
            }
        }
        if (captured) {
            HGDIOBJ oldDst = SelectObject(memDstDc_, dstBmp_);
            SetStretchBltMode(memDstDc_, HALFTONE);
            SetBrushOrgEx(memDstDc_, 0, 0, nullptr);
            StretchBlt(memDstDc_, 0, 0, targetW, targetH, memSrcDc_, 0, 0, srcW, srcH, SRCCOPY);
            SelectObject(memDstDc_, oldDst);

            if (gpu && gpu->context() && dstGpuBgra) {
                // Upload BGRA once to GPU so ID3D11VideoProcessor + HW encoder still handle conversion & H.264
                gpu->context()->UpdateSubresource(dstGpuBgra, 0, nullptr, dstBgraPtr_,
                                                  static_cast<UINT>(targetW * 4), 0);
            } else {
                outCpuNv12.resize(static_cast<std::size_t>(dstW) * static_cast<std::size_t>(dstH) * 3 / 2);
                convertBgraToNv12CpuFallback(dstBgraPtr_, dstW, dstH, outCpuNv12.data());
            }
        }
        SelectObject(memSrcDc_, oldSrc);
        return captured == TRUE;
    }

    void shutdown() {
        releaseBitmaps();
        if (memSrcDc_) { DeleteDC(memSrcDc_); memSrcDc_ = nullptr; }
        if (memDstDc_) { DeleteDC(memDstDc_); memDstDc_ = nullptr; }
    }

private:
    void releaseBitmaps() {
        if (srcBmp_) { DeleteObject(srcBmp_); srcBmp_ = nullptr; }
        if (dstBmp_) { DeleteObject(dstBmp_); dstBmp_ = nullptr; dstBgraPtr_ = nullptr; }
        allocSrcW_ = allocSrcH_ = allocDstW_ = allocDstH_ = 0;
    }

    HDC      memSrcDc_   = nullptr;
    HDC      memDstDc_   = nullptr;
    HBITMAP  srcBmp_     = nullptr;
    HBITMAP  dstBmp_     = nullptr;
    uint8_t* dstBgraPtr_ = nullptr;
    int      allocSrcW_  = 0;
    int      allocSrcH_  = 0;
    int      allocDstW_  = 0;
    int      allocDstH_  = 0;
};

} // namespace

// ============================================================================
// Pure Testable Helpers
// ============================================================================

uint32_t WindowMirrorSession::hashHwnd(HWND hwnd) noexcept {
    const uint64_t val = static_cast<uint64_t>(reinterpret_cast<uintptr_t>(hwnd));
    uint32_t h = 2166136261u;
    for (int i = 0; i < 8; ++i) {
        h ^= static_cast<uint8_t>((val >> (i * 8)) & 0xFFu);
        h *= 16777619u;
    }
    return (h == 0) ? 1u : h;
}

void WindowMirrorSession::computeEvenScaledSize(int srcW, int srcH, int maxWidth,
                                                uint16_t& outW, uint16_t& outH) noexcept {
    if (srcW <= 0 || srcH <= 0) {
        outW = 640;
        outH = 360;
        return;
    }
    const int capW = std::clamp(maxWidth, 320, 1280);
    int w = std::min(srcW, capW);
    int h = static_cast<int>(std::llround(static_cast<double>(srcH) * static_cast<double>(w) / static_cast<double>(srcW)));
    if (h > 960) {
        h = 960;
        w = static_cast<int>(std::llround(static_cast<double>(srcW) * static_cast<double>(h) / static_cast<double>(srcH)));
    }
    w = std::max(160, (w / 16) * 16);
    h = std::max(128, (h / 16) * 16);
    outW = static_cast<uint16_t>(w);
    outH = static_cast<uint16_t>(h);
}

void WindowMirrorSession::mapNormalizedTouchToRect(uint16_t normX, uint16_t normY,
                                                   int left, int top, int right, int bottom,
                                                   int& outScreenX, int& outScreenY) noexcept {
    const int w = std::max(1, right - left);
    const int h = std::max(1, bottom - top);
    const double fx = static_cast<double>(normX) / 65535.0;
    const double fy = static_cast<double>(normY) / 65535.0;
    outScreenX = left + std::clamp(static_cast<int>(std::llround(fx * static_cast<double>(w - 1))), 0, w - 1);
    outScreenY = top  + std::clamp(static_cast<int>(std::llround(fy * static_cast<double>(h - 1))), 0, h - 1);
}

uint8_t WindowMirrorSession::detectAnnexBFlags(const uint8_t* data, std::size_t len) noexcept {
    if (!data || len < 4) return 0;
    uint8_t flags = 0;
    for (std::size_t i = 0; i + 3 < len; ++i) {
        std::size_t nalOffset = 0;
        if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
            nalOffset = i + 3;
        } else if (i + 4 < len && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1) {
            nalOffset = i + 4;
        }
        if (nalOffset != 0 && nalOffset < len) {
            const uint8_t nalType = data[nalOffset] & 0x1Fu;
            if (nalType == 5) flags |= kMirrorFrameFlagIdr;
            if (nalType == 7 || nalType == 8) flags |= kMirrorFrameFlagSpsPps;
            i = nalOffset;
        }
    }
    return flags;
}

std::string WindowMirrorSession::shortenAdapterName(const std::string& fullName) {
    if (fullName.empty()) return "Unknown";
    std::string s = fullName;
    auto eraseToken = [&](const char* tok) {
        const std::size_t len = std::strlen(tok);
        std::size_t pos = 0;
        while ((pos = s.find(tok, pos)) != std::string::npos) {
            s.erase(pos, len);
        }
    };
    eraseToken("(R)");
    eraseToken("(TM)");
    eraseToken("NVIDIA GeForce ");
    eraseToken(" Laptop GPU");
    eraseToken(" Graphics");
    // Collapse multiple spaces
    std::string clean;
    clean.reserve(s.size());
    bool prevSpace = false;
    for (char c : s) {
        if (c == ' ') {
            if (!prevSpace && !clean.empty()) clean.push_back(c);
            prevSpace = true;
        } else {
            clean.push_back(c);
            prevSpace = false;
        }
    }
    while (!clean.empty() && clean.back() == ' ') clean.pop_back();
    if (clean.size() > 24) clean.resize(24);
    return clean.empty() ? fullName : clean;
}

std::string WindowMirrorSession::formatPipelineReadout(const std::string& capturePath,
                                                       const std::string& adapterShort,
                                                       const std::string& encoderKind,
                                                       bool zeroCopy) {
    return "Capture: " + (capturePath.empty() ? std::string("-") : capturePath) +
           " | Adapter: " + (adapterShort.empty() ? std::string("-") : adapterShort) +
           " | Encoder: " + (encoderKind.empty() ? std::string("-") : encoderKind) +
           " | Zero-Copy: " + (zeroCopy ? "YES" : "NO");
}

std::vector<std::vector<uint8_t>> WindowMirrorSession::chunkVideoFrame(uint32_t frameId,
                                                                       uint16_t width,
                                                                       uint16_t height,
                                                                       uint8_t flags,
                                                                       uint32_t timestampMs,
                                                                       const uint8_t* payload,
                                                                       std::size_t payloadLen) {
    std::vector<std::vector<uint8_t>> chunks;
    if (!payload || payloadLen == 0) return chunks;

    const std::size_t maxChunk = kMirrorMaxChunkPayload;
    const uint16_t totalChunks = static_cast<uint16_t>((payloadLen + maxChunk - 1) / maxChunk);
    if (totalChunks == 0 || totalChunks > 256) return chunks;

    chunks.reserve(totalChunks);
    std::size_t offset = 0;
    for (uint16_t idx = 0; idx < totalChunks; ++idx) {
        const std::size_t take = std::min<std::size_t>(maxChunk, payloadLen - offset);
        std::vector<uint8_t> pkt(sizeof(WindowMirrorFrameHeader) + take);
        WindowMirrorFrameHeader hdr = {};
        hdr.packet_type  = kPacketTypeMirrorFrame;
        hdr.flags        = flags;
        hdr.payload_len  = static_cast<uint16_t>(take);
        hdr.frame_id     = frameId;
        hdr.chunk_index  = idx;
        hdr.total_chunks = totalChunks;
        hdr.width        = width;
        hdr.height       = height;
        hdr.timestamp_ms = timestampMs;
        std::memcpy(pkt.data(), &hdr, sizeof(hdr));
        std::memcpy(pkt.data() + sizeof(hdr), payload + offset, take);
        chunks.push_back(std::move(pkt));
        offset += take;
    }
    return chunks;
}

// ============================================================================
// Live Window Enumeration & Live GPU Pipeline Probe
// ============================================================================

std::vector<MirrorWindowInfo> WindowMirrorSession::enumerateCapturableWindows() {
    std::vector<MirrorWindowInfo> out;
    struct EnumCtx {
        std::vector<MirrorWindowInfo>* list;
        DWORD selfPid;
    } ctx{&out, GetCurrentProcessId()};

    EnumWindows(
        [](HWND hwnd, LPARAM lParam) -> BOOL {
            auto* c = reinterpret_cast<EnumCtx*>(lParam);
            if (!IsWindowVisible(hwnd) || IsIconic(hwnd)) return TRUE;

            const LONG_PTR exStyle = GetWindowLongPtrW(hwnd, GWL_EXSTYLE);
            if ((exStyle & WS_EX_TOOLWINDOW) != 0) return TRUE;

            BOOL cloaked = FALSE;
            if (SUCCEEDED(DwmGetWindowAttribute(hwnd, DWMWA_CLOAKED, &cloaked, sizeof(cloaked))) && cloaked) {
                return TRUE;
            }

            DWORD pid = 0;
            GetWindowThreadProcessId(hwnd, &pid);
            if (pid == 0 || pid == c->selfPid) return TRUE;

            wchar_t titleW[128] = {};
            const int titleLen = GetWindowTextW(hwnd, titleW, 127);
            if (titleLen <= 0) return TRUE;

            RECT rc = {};
            if (!getWindowExtendedRect(hwnd, rc)) return TRUE;
            const int w = rc.right - rc.left;
            const int h = rc.bottom - rc.top;
            if (w < 160 || h < 100) return TRUE;

            std::string exeName;
            HANDLE hProc = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
            if (hProc) {
                wchar_t pathW[MAX_PATH] = {};
                DWORD pathLen = MAX_PATH;
                if (QueryFullProcessImageNameW(hProc, 0, pathW, &pathLen) && pathLen > 0) {
                    std::wstring full(pathW, pathLen);
                    const std::size_t slash = full.find_last_of(L"\\/");
                    exeName = wideToUtf8Local((slash != std::wstring::npos) ? full.substr(slash + 1) : full);
                }
                CloseHandle(hProc);
            }

            MirrorWindowInfo info;
            info.hwndHash = hashHwnd(hwnd);
            info.hwnd     = hwnd;
            info.title    = wideToUtf8Local(std::wstring(titleW, static_cast<std::size_t>(titleLen)));
            info.exeName  = exeName;
            info.width    = w;
            info.height   = h;
            c->list->push_back(std::move(info));
            return (c->list->size() < 24) ? TRUE : FALSE;
        },
        reinterpret_cast<LPARAM>(&ctx));
    return out;
}

bool WindowMirrorSession::findWindowByHash(uint32_t hwndHash, MirrorWindowInfo& outInfo) {
    const auto list = enumerateCapturableWindows();
    for (const auto& w : list) {
        if (w.hwndHash == hwndHash) {
            outInfo = w;
            return true;
        }
    }
    return false;
}

LiveGpuProbeResult WindowMirrorSession::runLiveGpuPipelineProbe(MirrorGpuPreference pref) {
    LiveGpuProbeResult res;
    DynamicPipelineApi api;
    if (!api.load()) {
        res.detail = "Failed to load Media Foundation / DXGI / D3D11 DLLs";
        return res;
    }

    const auto wins = enumerateCapturableWindows();
    HWND hwnd = wins.empty() ? GetDesktopWindow() : wins.front().hwnd;
    RECT extRect = {};
    if (!getWindowExtendedRect(hwnd, extRect)) {
        extRect = {0, 0, 1280, 720};
    }
    const int srcW = std::max(160, static_cast<int>(extRect.right - extRect.left));
    const int srcH = std::max(128, static_cast<int>(extRect.bottom - extRect.top));
    uint16_t encW = 0, encH = 0;
    computeEvenScaledSize(srcW, srcH, 720, encW, encH);

    GpuDeviceContext gpu;
    if (!gpu.initForWindow(api, hwnd, pref, false)) {
        res.detail = "GpuDeviceContext::initForWindow failed";
        return res;
    }

    WgcWindowCapturer wgc;
    DxgiMonitorCapturer dxgi;
    std::string capErr;
    bool useWgc  = false;
    bool useDxgi = false;

    if (!wins.empty() && wgc.init(api, gpu, hwnd, capErr)) {
        useWgc = true;
        res.capturePath = "WGC";
    } else {
        std::string wgcReason = capErr;
        if (!gpu.ownsTargetMonitor()) {
            gpu.initForWindow(api, hwnd, MirrorGpuPreference::AutoActiveDisplay, true);
        }
        if (dxgi.init(gpu, capErr)) {
            useDxgi = true;
            res.capturePath = "DXGI";
        } else {
            res.capturePath = "PrintWindow";
            res.detail = "WGC failed (" + wgcReason + "); DXGI failed (" + capErr + ")";
        }
    }

    GpuVideoProcessor vp;
    if (!vp.configure(gpu, srcW, srcH, encW, encH)) {
        res.detail = "GpuVideoProcessor::configure failed";
        return res;
    }

    MfZeroCopyH264Encoder enc;
    bool encOk = enc.init(api, &gpu, encW, encH, 24, 1800, /*allowSwFallback=*/false);
    if (!encOk && !gpu.ownsTargetMonitor()) {
        // Hybrid/Optimus laptop: discrete GPU MFT refused activation while display is on iGPU;
        // cleanly switch to the active display GPU so we keep 100% Zero-Copy Hardware H.264!
        const std::string failedAdapter = gpu.adapterShortName();
        DiagLog::instance().warn("Mirror", "Discrete GPU HW MFT unavailable on '" + failedAdapter +
                                           "' — switching to Active Display GPU for Zero-Copy HW H.264");
        wgc.shutdown();
        dxgi.shutdown();
        vp.shutdown();
        useWgc  = false;
        useDxgi = false;
        if (gpu.initForWindow(api, hwnd, MirrorGpuPreference::AutoActiveDisplay, true)) {
            if (!wins.empty() && wgc.init(api, gpu, hwnd, capErr)) {
                useWgc = true;
                res.capturePath = "WGC";
            } else if (dxgi.init(gpu, capErr)) {
                useDxgi = true;
                res.capturePath = "DXGI";
            } else {
                res.capturePath = "PrintWindow";
            }
            if (vp.configure(gpu, srcW, srcH, encW, encH)) {
                encOk = enc.init(api, &gpu, encW, encH, 24, 1800, /*allowSwFallback=*/true);
            }
        }
        res.detail = "Discrete MFT unavailable on " + failedAdapter + "; recovered on " + gpu.adapterShortName();
    } else if (!encOk) {
        encOk = enc.init(api, nullptr, encW, encH, 24, 1800, /*allowSwFallback=*/true);
    }
    if (!encOk) {
        res.detail = "MfZeroCopyH264Encoder::init failed";
        return res;
    }

    res.adapterName  = gpu.adapterShortName();
    res.hardwareH264 = enc.isHardware();
    res.encoderKind  = enc.isHardware() ? "HW" : "SW";
    res.encoderName  = enc.encoderName();
    res.zeroCopyGpu  = (useWgc || useDxgi) && vp.isReady() && enc.isZeroCopy();
    res.readout      = formatPipelineReadout(res.capturePath, res.adapterName, res.encoderKind, res.zeroCopyGpu);

    // Wait briefly for up to 15 capture ticks to pull a real GPU frame and encode a real Annex-B H.264 IDR frame
    std::vector<uint8_t> annexB;
    std::vector<uint8_t> swNv12;
    bool gotGpuFrame = false;
    for (int attempt = 0; attempt < 25; ++attempt) {
        CaptureFrameStatus st = CaptureFrameStatus::NoChange;
        if (useWgc) {
            st = wgc.captureToGpuTexture(gpu, vp.srcBgraTexture(), srcW, srcH, extRect);
        } else if (useDxgi) {
            st = dxgi.captureToGpuTexture(gpu, vp.srcBgraTexture(), srcW, srcH, extRect);
        } else {
            PrintWindowFallback pw;
            if (pw.captureBgraToGpuOrCpu(hwnd, srcW, srcH, encW, encH, &gpu, vp.srcBgraTexture(), swNv12)) {
                st = CaptureFrameStatus::NewFrame;
            }
        }
        if (st == CaptureFrameStatus::NewFrame) {
            gotGpuFrame = true;
        }
        if (gotGpuFrame) {
            ID3D11Texture2D* nv12Tex = vp.convertOnGpu(gpu);
            if (nv12Tex) {
                bool encoded = false;
                if (enc.isZeroCopy()) {
                    encoded = enc.encodeGpuNv12Texture(nv12Tex, true, annexB);
                } else if (vp.readbackNv12ForSwFallback(gpu, nv12Tex, swNv12)) {
                    encoded = enc.encodeCpuNv12Buffer(swNv12.data(), swNv12.size(), true, annexB);
                }
                if (encoded && !annexB.empty()) {
                    res.annexBBytes = annexB.size();
                    const uint8_t f = detectAnnexBFlags(annexB.data(), annexB.size());
                    res.gotIdrFrame = ((f & kMirrorFrameFlagIdr) != 0);
                    res.success     = true;
                    break;
                }
            }
        }
        Sleep(25);
    }

    DiagLog::instance().info("Mirror", "Live GPU Probe: " + res.readout +
                                       " | FullAdapter='" + gpu.adapterFullName() +
                                       "' | MFT='" + res.encoderName +
                                       "' | bytes=" + std::to_string(res.annexBBytes) +
                                       " | idr=" + std::string(res.gotIdrFrame ? "YES" : "NO"));
    return res;
}

// ============================================================================
// Session Lifecycle & Control
// ============================================================================

WindowMirrorSession::WindowMirrorSession() = default;

WindowMirrorSession::~WindowMirrorSession() {
    stopMirror(false);
}

void WindowMirrorSession::setCallbacks(FrameChunkSender frameSender,
                                       ControlSender ctrlSender,
                                       UipiBlockedCb uipiCb) {
    std::lock_guard<std::mutex> lock(mtx_);
    frameSender_ = std::move(frameSender);
    ctrlSender_  = std::move(ctrlSender);
    uipiCb_      = std::move(uipiCb);
}

void WindowMirrorSession::setGpuPreference(MirrorGpuPreference pref) noexcept {
    gpuPref_.store(static_cast<uint8_t>(pref), std::memory_order_release);
}

MirrorGpuPreference WindowMirrorSession::gpuPreference() const noexcept {
    return static_cast<MirrorGpuPreference>(gpuPref_.load(std::memory_order_acquire));
}

void WindowMirrorSession::sendWindowListToClient(uint8_t clientId) {
    const auto windows = enumerateCapturableWindows();
    ControlSender sender;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        sender = ctrlSender_;
    }
    if (!sender) return;

    const std::size_t count = std::min<std::size_t>(windows.size(), 16);
    for (std::size_t i = 0; i < count; ++i) {
        const auto& w = windows[i];
        WindowMirrorControlPacket pkt = {};
        pkt.packet_type = kPacketTypeMirrorCtrl;
        pkt.client_id   = clientId;
        {
            std::lock_guard<std::mutex> lock(mtx_);
            pkt.seq_num = ++ctrlSeq_;
        }
        pkt.command       = kMirrorCmdWindowEntry;
        pkt.action_or_fps = static_cast<uint8_t>(i);
        pkt.param1        = static_cast<uint16_t>(count);
        pkt.param2        = static_cast<uint16_t>(std::min(w.width, 65535));
        pkt.hwnd_hash     = w.hwndHash;
        const std::string display = w.title.empty() ? w.exeName : w.title;
        const std::size_t n = std::min<std::size_t>(display.size(), sizeof(pkt.label) - 1);
        if (n > 0) std::memcpy(pkt.label, display.data(), n);
        pkt.label[n] = '\0';
        sender(clientId, pkt);
    }
}

void WindowMirrorSession::sendMirrorStatusToClient(uint8_t clientId, bool active, uint32_t hwndHash,
                                                   const std::string& title, uint8_t fps,
                                                   uint16_t maxW, uint16_t kbps) {
    ControlSender sender;
    uint16_t seq = 0;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        sender = ctrlSender_;
        seq = ++ctrlSeq_;
    }
    if (!sender || clientId == 0) return;

    WindowMirrorControlPacket pkt = {};
    pkt.packet_type   = kPacketTypeMirrorCtrl;
    pkt.client_id     = clientId;
    pkt.seq_num       = seq;
    pkt.command       = kMirrorCmdStatus;
    pkt.action_or_fps = active ? fps : 0;
    pkt.param1        = maxW;
    pkt.param2        = kbps;
    pkt.scroll_delta  = active ? 1 : 0;
    pkt.hwnd_hash     = hwndHash;
    const std::size_t n = std::min<std::size_t>(title.size(), sizeof(pkt.label) - 1);
    if (n > 0) std::memcpy(pkt.label, title.data(), n);
    pkt.label[n] = '\0';
    sender(clientId, pkt);
}

bool WindowMirrorSession::startMirrorForWindow(uint8_t clientId, uint32_t hwndHash,
                                               uint8_t targetFps, uint16_t maxWidth, uint16_t bitrateKbps) {
    stopMirror(false);

    MirrorWindowInfo info;
    if (!findWindowByHash(hwndHash, info)) {
        if (hwndHash == 0) {
            const auto list = enumerateCapturableWindows();
            if (!list.empty()) info = list.front();
        }
    }
    if (!info.hwnd || !IsWindow(info.hwnd)) {
        DiagLog::instance().warn("Mirror", "Start rejected: target window not found");
        return false;
    }

    {
        std::lock_guard<std::mutex> lock(mtx_);
        activeClientId_  = clientId;
        targetHwnd_      = info.hwnd;
        targetHwndHash_  = info.hwndHash;
        targetTitle_     = info.title;
        targetFps_       = std::clamp<uint8_t>(targetFps == 0 ? 24 : targetFps, 10, 60);
        maxWidth_        = std::clamp<uint16_t>(maxWidth == 0 ? 720 : maxWidth, 320, 1280);
        bitrateKbps_     = std::clamp<uint16_t>(bitrateKbps == 0 ? 1800 : bitrateKbps, 500, 6000);
        hardwareH264_    = false;
        zeroCopyGpu_     = false;
        capturePath_     = "Starting";
        adapterName_     = "...";
        encoderKind_     = "...";
        encoderName_.clear();
        pipelineReadout_ = formatPipelineReadout("Starting", "...", "...", false);
        encoderStatus_   = "Starting GPU H.264...";
        framesSent_.store(0, std::memory_order_relaxed);
    }

    forceIdr_.store(true, std::memory_order_release);
    if (!dryRun_.load(std::memory_order_acquire)) {
        running_.store(true, std::memory_order_release);
        captureThread_ = std::thread(&WindowMirrorSession::captureThreadMain, this);
    }

    DiagLog::instance().info("Mirror", "Started mirroring '" + info.title + "' (" +
                                       std::to_string(targetFps_) + "fps, maxW=" + std::to_string(maxWidth_) +
                                       ", gpuPref=" +
                                       std::string(gpuPreference() == MirrorGpuPreference::DiscreteNvenc
                                                       ? "Discrete(NVENC)" : "Auto(ActiveDisplay)") + ")");
    sendMirrorStatusToClient(clientId, true, info.hwndHash, info.title, targetFps_, maxWidth_, bitrateKbps_);
    return true;
}

void WindowMirrorSession::stopMirror(bool notifyClient) {
    running_.store(false, std::memory_order_release);
    if (captureThread_.joinable()) {
        captureThread_.join();
    }
    uint8_t prevCid = 0;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        prevCid          = activeClientId_;
        activeClientId_  = 0;
        targetHwnd_      = nullptr;
        targetHwndHash_  = 0;
        targetTitle_.clear();
        encodedW_        = 0;
        encodedH_        = 0;
        hardwareH264_    = false;
        zeroCopyGpu_     = false;
        capturePath_     = "Idle";
        adapterName_     = "-";
        encoderKind_     = "-";
        encoderName_.clear();
        pipelineReadout_ = formatPipelineReadout("Idle", "-", "-", false);
        encoderStatus_   = "Idle";
    }
    if (notifyClient && prevCid != 0) {
        sendMirrorStatusToClient(prevCid, false, 0, "", 0, 0, 0);
    }
}

void WindowMirrorSession::onClientDisconnected(uint8_t clientId) {
    bool matches = false;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        matches = (activeClientId_ != 0 && activeClientId_ == clientId);
    }
    if (matches) {
        stopMirror(false);
    }
}

void WindowMirrorSession::handleControlPacket(uint8_t clientId, const WindowMirrorControlPacket& pkt) {
    switch (pkt.command) {
        case kMirrorCmdListWindows:
            sendWindowListToClient(clientId);
            break;
        case kMirrorCmdStartMirror:
            startMirrorForWindow(clientId, pkt.hwnd_hash, pkt.action_or_fps, pkt.param1, pkt.param2);
            break;
        case kMirrorCmdStopMirror:
            stopMirror(true);
            break;
        case kMirrorCmdRequestKeyframe:
            requestKeyframe();
            break;
        case kMirrorCmdTouchEvent:
            injectTouchEvent(pkt.param1, pkt.param2, pkt.action_or_fps, pkt.scroll_delta);
            break;
        default:
            break;
    }
}

void WindowMirrorSession::injectTouchEvent(uint16_t normX, uint16_t normY,
                                           uint8_t touchAction, int16_t scrollDelta) {
    HWND hwnd = nullptr;
    UipiBlockedCb uipiCb;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        hwnd   = targetHwnd_;
        uipiCb = uipiCb_;
    }
    if (!hwnd || !IsWindow(hwnd)) return;

    RECT rc = {};
    if (!getWindowExtendedRect(hwnd, rc)) return;

    int sx = 0, sy = 0;
    mapNormalizedTouchToRect(normX, normY, rc.left, rc.top, rc.right, rc.bottom, sx, sy);

    if (dryRun_.load(std::memory_order_acquire)) return;

    if (touchAction == kMirrorTouchDown && GetForegroundWindow() != hwnd) {
        SetForegroundWindow(hwnd);
    }

    const int vx = GetSystemMetrics(SM_XVIRTUALSCREEN);
    const int vy = GetSystemMetrics(SM_YVIRTUALSCREEN);
    const int vw = std::max(1, GetSystemMetrics(SM_CXVIRTUALSCREEN));
    const int vh = std::max(1, GetSystemMetrics(SM_CYVIRTUALSCREEN));

    const LONG absX = std::clamp<LONG>(static_cast<LONG>(((sx - vx) * 65535LL) / std::max(1, vw - 1)), 0, 65535);
    const LONG absY = std::clamp<LONG>(static_cast<LONG>(((sy - vy) * 65535LL) / std::max(1, vh - 1)), 0, 65535);

    INPUT inputs[2] = {};
    UINT count = 0;

    inputs[count].type       = INPUT_MOUSE;
    inputs[count].mi.dx      = absX;
    inputs[count].mi.dy      = absY;
    inputs[count].mi.dwFlags = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK;
    if (touchAction == kMirrorTouchDown) {
        inputs[count].mi.dwFlags |= MOUSEEVENTF_LEFTDOWN;
    } else if (touchAction == kMirrorTouchUp) {
        inputs[count].mi.dwFlags |= MOUSEEVENTF_LEFTUP;
    } else if (touchAction == kMirrorTouchRightClick) {
        inputs[count].mi.dwFlags |= MOUSEEVENTF_RIGHTDOWN;
        ++count;
        inputs[count].type       = INPUT_MOUSE;
        inputs[count].mi.dx      = absX;
        inputs[count].mi.dy      = absY;
        inputs[count].mi.dwFlags = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK | MOUSEEVENTF_RIGHTUP;
    } else if (touchAction == kMirrorTouchScroll) {
        inputs[count].mi.dwFlags |= MOUSEEVENTF_WHEEL;
        inputs[count].mi.mouseData = static_cast<DWORD>(static_cast<int32_t>(scrollDelta) * WHEEL_DELTA / 4);
    }
    ++count;

    const UINT sent = SendInput(count, inputs, sizeof(INPUT));
    if (sent == 0 && uipiCb) {
        uipiCb();
        DiagLog::instance().warn("Mirror", "Window Mirror touch blocked by Windows UIPI (elevated target window)");
    }
}

void WindowMirrorSession::captureThreadMain() {
    DynamicPipelineApi api;
    if (!api.load()) {
        {
            std::lock_guard<std::mutex> lock(mtx_);
            encoderStatus_   = "Media Foundation unavailable";
            pipelineReadout_ = formatPipelineReadout("Failed", "-", "-", false);
        }
        DiagLog::instance().error("Mirror", "Failed to load mfplat.dll / dxgi.dll / d3d11.dll");
        running_.store(false, std::memory_order_release);
        return;
    }

    HWND initialHwnd = nullptr;
    {
        std::lock_guard<std::mutex> lock(mtx_);
        initialHwnd = targetHwnd_;
    }

    const MirrorGpuPreference pref = gpuPreference();
    GpuDeviceContext gpu;
    bool gpuReady = gpu.initForWindow(api, initialHwnd, pref, false);

    enum class CaptureBackend { Wgc, Dxgi, PrintWindow };
    CaptureBackend backend = CaptureBackend::PrintWindow;

    WgcWindowCapturer wgcCap;
    DxgiMonitorCapturer dxgiCap;
    PrintWindowFallback pwFallback;

    if (gpuReady) {
        std::string wgcErr;
        if (wgcCap.init(api, gpu, initialHwnd, wgcErr)) {
            backend = CaptureBackend::Wgc;
        } else {
            DiagLog::instance().warn("Mirror", "WGC unavailable (" + wgcErr + "); attempting DXGI Desktop Duplication");
            std::string dxgiErr;
            if (!gpu.ownsTargetMonitor()) {
                // IDXGIOutputDuplication requires the adapter owning the target monitor
                DiagLog::instance().info("Mirror", "Switching D3D11 device to monitor-owning adapter for DXGI Duplication");
                gpuReady = gpu.initForWindow(api, initialHwnd, MirrorGpuPreference::AutoActiveDisplay, true);
            }
            if (gpuReady && dxgiCap.init(gpu, dxgiErr)) {
                backend = CaptureBackend::Dxgi;
            } else {
                DiagLog::instance().warn("Mirror", "DXGI Desktop Duplication unavailable (" + dxgiErr +
                                                   "); falling back to PrintWindow (Zero-Copy: NO)");
                backend = CaptureBackend::PrintWindow;
            }
        }
    } else {
        DiagLog::instance().warn("Mirror", "D3D11 GPU device init failed; falling back to PrintWindow + CPU path");
        backend = CaptureBackend::PrintWindow;
    }

    GpuVideoProcessor videoProc;
    MfZeroCopyH264Encoder encoder;

    std::vector<uint8_t> swNv12Buf;
    std::vector<uint8_t> annexBBuf;
    annexBBuf.reserve(128 * 1024);

    int allocSrcW = 0, allocSrcH = 0;
    uint16_t curEncW = 0, curEncH = 0;
    uint32_t frameId = 0;
    bool hasValidGpuFrame = false;
    uint64_t lastSentMs = 0;

    while (running_.load(std::memory_order_acquire)) {
        const auto tickStart = std::chrono::steady_clock::now();

        HWND hwnd = nullptr;
        uint8_t cid = 0;
        uint8_t fps = 24;
        uint16_t maxW = 720;
        uint16_t kbps = 1800;
        FrameChunkSender sender;
        {
            std::lock_guard<std::mutex> lock(mtx_);
            hwnd   = targetHwnd_;
            cid    = activeClientId_;
            fps    = targetFps_;
            maxW   = maxWidth_;
            kbps   = bitrateKbps_;
            sender = frameSender_;
        }

        if (!hwnd || !IsWindow(hwnd)) {
            DiagLog::instance().info("Mirror", "Target window closed — stopping mirror cleanly");
            break;
        }
        if (IsIconic(hwnd)) {
            Sleep(120);
            continue;
        }

        RECT rc = {};
        if (!getWindowExtendedRect(hwnd, rc)) {
            Sleep(60);
            continue;
        }
        const int srcW = std::max(16, static_cast<int>(rc.right - rc.left));
        const int srcH = std::max(16, static_cast<int>(rc.bottom - rc.top));

        uint16_t wantW = 0, wantH = 0;
        computeEvenScaledSize(srcW, srcH, maxW, wantW, wantH);

        // Recreate GPU VideoProcessor surfaces & Hardware H.264 MFT ONLY when window dimensions change!
        if (srcW != allocSrcW || srcH != allocSrcH || wantW != curEncW || wantH != curEncH) {
            allocSrcW = srcW;
            allocSrcH = srcH;
            curEncW   = wantW;
            curEncH   = wantH;
            hasValidGpuFrame = false;

            bool vpOk = false;
            if (gpuReady) {
                vpOk = videoProc.configure(gpu, srcW, srcH, curEncW, curEncH);
                if (!vpOk) {
                    DiagLog::instance().warn("Mirror", "ID3D11VideoProcessor unavailable — falling back to PrintWindow CPU conversion (Zero-Copy: NO)");
                    backend = CaptureBackend::PrintWindow;
                }
            }

            bool encOk = false;
            if (gpuReady && vpOk) {
                encOk = encoder.init(api, &gpu, curEncW, curEncH, fps, kbps, /*allowSwFallback=*/false);
                if (!encOk && !gpu.ownsTargetMonitor()) {
                    // Optimus hybrid laptop: Discrete NVENC MFT refused activation while display is on iGPU.
                    // Switch cleanly to the Active Display GPU (e.g. Intel QuickSync) to stay 100% Zero-Copy HW!
                    DiagLog::instance().warn("Mirror", "Discrete GPU HW MFT unavailable on '" + gpu.adapterShortName() +
                                                       "' — switching to Active Display GPU for Zero-Copy HW H.264");
                    wgcCap.shutdown();
                    dxgiCap.shutdown();
                    videoProc.shutdown();
                    gpuReady = gpu.initForWindow(api, hwnd, MirrorGpuPreference::AutoActiveDisplay, true);
                    backend  = CaptureBackend::PrintWindow;
                    if (gpuReady) {
                        std::string err;
                        if (wgcCap.init(api, gpu, hwnd, err)) {
                            backend = CaptureBackend::Wgc;
                        } else if (dxgiCap.init(gpu, err)) {
                            backend = CaptureBackend::Dxgi;
                        }
                        vpOk = videoProc.configure(gpu, srcW, srcH, curEncW, curEncH);
                        if (!vpOk) backend = CaptureBackend::PrintWindow;
                    }
                    encOk = encoder.init(api, (gpuReady && vpOk) ? &gpu : nullptr, curEncW, curEncH, fps, kbps, /*allowSwFallback=*/true);
                } else if (!encOk) {
                    encOk = encoder.init(api, nullptr, curEncW, curEncH, fps, kbps, /*allowSwFallback=*/true);
                }
            } else {
                encOk = encoder.init(api, nullptr, curEncW, curEncH, fps, kbps, /*allowSwFallback=*/true);
            }

            if (!encOk) {
                {
                    std::lock_guard<std::mutex> lock(mtx_);
                    encoderStatus_   = "H.264 Encoder Init Failed";
                    pipelineReadout_ = formatPipelineReadout("Error",
                                                             gpuReady ? gpu.adapterShortName() : "-", "Failed", false);
                }
                DiagLog::instance().error("Mirror", "H.264 encoder init failed completely");
                break;
            }

            const std::string capLabel = (backend == CaptureBackend::Wgc)  ? "WGC"
                                       : (backend == CaptureBackend::Dxgi) ? "DXGI"
                                                                           : "PrintWindow";
            const std::string adapterShort = gpuReady ? gpu.adapterShortName() : "CPU";
            const std::string encKind      = encoder.isHardware() ? "HW" : "SW";
            const bool isZeroCopy = (backend == CaptureBackend::Wgc || backend == CaptureBackend::Dxgi) &&
                                    vpOk && encoder.isZeroCopy();
            const std::string readout = formatPipelineReadout(capLabel, adapterShort, encKind, isZeroCopy);

            {
                std::lock_guard<std::mutex> lock(mtx_);
                encodedW_        = curEncW;
                encodedH_        = curEncH;
                hardwareH264_    = encoder.isHardware();
                zeroCopyGpu_     = isZeroCopy;
                capturePath_     = capLabel;
                adapterName_     = adapterShort;
                encoderKind_     = encKind;
                encoderName_     = encoder.encoderName();
                pipelineReadout_ = readout;
                encoderStatus_   = encKind + " H.264 " + std::to_string(curEncW) + "x" + std::to_string(curEncH);
            }

            DiagLog::instance().info("Mirror", "Active Pipeline -> " + readout +
                                               " | FullAdapter='" + (gpuReady ? gpu.adapterFullName() : std::string("None")) +
                                               "' | MFT='" + encoder.encoderName() +
                                               "' | " + std::to_string(curEncW) + "x" + std::to_string(curEncH) +
                                               "@" + std::to_string(fps) + "fps");
            forceIdr_.store(true, std::memory_order_release);
        }

        // Capture frame strictly on GPU (WGC -> DXGI -> PrintWindow last-resort)
        CaptureFrameStatus capStatus = CaptureFrameStatus::NoChange;
        if (backend == CaptureBackend::Wgc && videoProc.isReady()) {
            capStatus = wgcCap.captureToGpuTexture(gpu, videoProc.srcBgraTexture(), srcW, srcH, rc);
            if (capStatus == CaptureFrameStatus::NewFrame) hasValidGpuFrame = true;
        } else if (backend == CaptureBackend::Dxgi && videoProc.isReady()) {
            capStatus = dxgiCap.captureToGpuTexture(gpu, videoProc.srcBgraTexture(), srcW, srcH, rc);
            if (capStatus == CaptureFrameStatus::NewFrame) hasValidGpuFrame = true;
        } else {
            if (pwFallback.captureBgraToGpuOrCpu(hwnd, srcW, srcH, curEncW, curEncH,
                                                 (gpuReady && videoProc.isReady()) ? &gpu : nullptr,
                                                 videoProc.srcBgraTexture(), swNv12Buf)) {
                capStatus        = CaptureFrameStatus::NewFrame;
                hasValidGpuFrame = true;
            }
        }

        const uint64_t nowMs = nowMonotonicMs32();
        const bool needIdr = forceIdr_.load(std::memory_order_acquire);
        const bool keepAliveDue = hasValidGpuFrame && (nowMs - lastSentMs >= 500);
        const bool shouldEncode = (capStatus == CaptureFrameStatus::NewFrame) ||
                                  (hasValidGpuFrame && (needIdr || keepAliveDue));

        if (shouldEncode) {
            bool encoded = false;
            const bool sendIdrNow = forceIdr_.exchange(false, std::memory_order_acq_rel);

            if (gpuReady && videoProc.isReady()) {
                // 100% GPU BGRA -> NV12 conversion via ID3D11VideoProcessor
                ID3D11Texture2D* nv12Tex = videoProc.convertOnGpu(gpu);
                if (nv12Tex) {
                    if (encoder.isZeroCopy()) {
                        // TRUE ZERO-COPY: GPU NV12 surface fed directly into HW H.264 MFT (QuickSync / NVENC)
                        encoded = encoder.encodeGpuNv12Texture(nv12Tex, sendIdrNow, annexBBuf);
                    } else if (videoProc.readbackNv12ForSwFallback(gpu, nv12Tex, swNv12Buf)) {
                        encoded = encoder.encodeCpuNv12Buffer(swNv12Buf.data(), swNv12Buf.size(), sendIdrNow, annexBBuf);
                    }
                }
            } else if (!swNv12Buf.empty()) {
                encoded = encoder.encodeCpuNv12Buffer(swNv12Buf.data(), swNv12Buf.size(), sendIdrNow, annexBBuf);
            }

            if (encoded && !annexBBuf.empty() && sender && cid != 0) {
                const uint8_t flags = detectAnnexBFlags(annexBBuf.data(), annexBBuf.size());
                const auto chunks = chunkVideoFrame(
                    ++frameId, curEncW, curEncH, flags, nowMonotonicMs32(),
                    annexBBuf.data(), annexBBuf.size());
                for (const auto& c : chunks) {
                    sender(cid, c.data(), c.size());
                }
                framesSent_.fetch_add(1, std::memory_order_relaxed);
                lastSentMs = nowMs;
            }
        }

        const int frameBudgetMs = std::max(16, 1000 / static_cast<int>(std::clamp<uint8_t>(fps, 10, 60)));
        const auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - tickStart).count();
        if (elapsedMs < frameBudgetMs) {
            Sleep(static_cast<DWORD>(frameBudgetMs - elapsedMs));
        }
    }

    encoder.shutdown();
    videoProc.shutdown();
    wgcCap.shutdown();
    dxgiCap.shutdown();
    pwFallback.shutdown();
    gpu.shutdown();

    running_.store(false, std::memory_order_release);
}

WindowMirrorSnapshot WindowMirrorSession::getSnapshot() const {
    std::lock_guard<std::mutex> lock(mtx_);
    WindowMirrorSnapshot s;
    s.active          = running_.load(std::memory_order_acquire);
    s.clientId        = activeClientId_;
    s.hwndHash        = targetHwndHash_;
    s.windowTitle     = targetTitle_;
    s.encodedWidth    = encodedW_;
    s.encodedHeight   = encodedH_;
    s.targetFps       = targetFps_;
    s.bitrateKbps     = bitrateKbps_;
    s.hardwareH264    = hardwareH264_;
    s.zeroCopyGpu     = zeroCopyGpu_;
    s.gpuPreference   = gpuPreference();
    s.framesSent      = framesSent_.load(std::memory_order_relaxed);
    s.capturePath     = capturePath_;
    s.adapterName     = adapterName_;
    s.encoderKind     = encoderKind_;
    s.encoderName     = encoderName_;
    s.pipelineReadout = pipelineReadout_;
    s.encoderStatus   = encoderStatus_;
    return s;
}

} // namespace apexpad

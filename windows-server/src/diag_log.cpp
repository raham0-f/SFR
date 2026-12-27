#include "diag_log.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <algorithm>
#include <csignal>
#include <cstdio>
#include <cstring>
#include <exception>

namespace apexpad {

namespace {

// Lock-free crash-safe wide path buffer written once during initializeFileBesideExe
wchar_t gCrashLogPath[MAX_PATH] = {};

void writeCrashLineUnbuffered(const char* category, const char* msg) noexcept {
    if (gCrashLogPath[0] == L'\0') return;
    SYSTEMTIME st = {};
    GetLocalTime(&st);
    char line[512] = {};
    const int n = std::snprintf(
        line, sizeof(line),
        "[%02u:%02u:%02u.%03u] [%s] %s\r\n",
        static_cast<unsigned>(st.wHour),
        static_cast<unsigned>(st.wMinute),
        static_cast<unsigned>(st.wSecond),
        static_cast<unsigned>(st.wMilliseconds),
        category ? category : "CRASH",
        msg ? msg : "fatal");
    if (n <= 0) return;
    HANDLE h = CreateFileW(gCrashLogPath, FILE_APPEND_DATA, FILE_SHARE_READ | FILE_SHARE_WRITE,
                           nullptr, OPEN_ALWAYS, FILE_ATTRIBUTE_NORMAL | FILE_FLAG_WRITE_THROUGH, nullptr);
    if (h == INVALID_HANDLE_VALUE) return;
    DWORD written = 0;
    WriteFile(h, line, static_cast<DWORD>(std::min<int>(n, static_cast<int>(sizeof(line) - 1))), &written, nullptr);
    FlushFileBuffers(h);
    CloseHandle(h);
}

[[noreturn]] void sfrTerminateHandler() noexcept {
    char msg[384] = "std::terminate() invoked (no active exception)";
    if (auto ep = std::current_exception()) {
        try {
            std::rethrow_exception(ep);
        } catch (const std::exception& e) {
            std::snprintf(msg, sizeof(msg), "std::terminate() uncaught std::exception: %s", e.what());
        } catch (...) {
            std::snprintf(msg, sizeof(msg), "std::terminate() uncaught non-std C++ exception");
        }
    }
    writeCrashLineUnbuffered("CRASH", msg);
    std::abort();
}

void sfrAbortSignalHandler(int sig) noexcept {
    char msg[128] = {};
    std::snprintf(msg, sizeof(msg), "FATAL SIGNAL SIGABRT (sig=%d, STATUS_FATAL_APP_EXIT 0x40000015)", sig);
    writeCrashLineUnbuffered("CRASH", msg);
    std::signal(SIGABRT, SIG_DFL);
    std::raise(SIGABRT);
}

std::wstring utf8ToWide(const char* s) {
    if (!s || !*s) return L"sfr_diag.log";
    const int n = MultiByteToWideChar(CP_UTF8, 0, s, -1, nullptr, 0);
    if (n <= 1) return L"sfr_diag.log";
    std::wstring out(static_cast<std::size_t>(n - 1), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s, -1, out.data(), n);
    return out;
}

std::string wideToUtf8(const std::wstring& w) {
    if (w.empty()) return {};
    const int n = WideCharToMultiByte(CP_UTF8, 0, w.data(), static_cast<int>(w.size()), nullptr, 0, nullptr, nullptr);
    if (n <= 0) return {};
    std::string out(static_cast<std::size_t>(n), '\0');
    WideCharToMultiByte(CP_UTF8, 0, w.data(), static_cast<int>(w.size()), out.data(), n, nullptr, nullptr);
    return out;
}

std::wstring defaultDiagLogPath(const char* fileNameUtf8) {
    wchar_t buf[MAX_PATH] = {};
    const DWORD n = GetModuleFileNameW(nullptr, buf, MAX_PATH);
    std::wstring exe(buf, n);
    const std::size_t slash = exe.find_last_of(L"\\/");
    std::wstring dir = (slash == std::wstring::npos) ? L"." : exe.substr(0, slash);
    return dir + L"\\" + utf8ToWide(fileNameUtf8);
}

LONG WINAPI sfrUnhandledExceptionFilter(EXCEPTION_POINTERS* ep) {
    char msg[256] = {};
    DWORD code = 0;
    uintptr_t addr = 0;
    uintptr_t modOff = 0;
    char modName[64] = "unknown";

    if (ep && ep->ExceptionRecord) {
        code = ep->ExceptionRecord->ExceptionCode;
        addr = reinterpret_cast<uintptr_t>(ep->ExceptionRecord->ExceptionAddress);
        HMODULE hMod = nullptr;
        if (GetModuleHandleExA(
                GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                reinterpret_cast<LPCSTR>(addr), &hMod) && hMod) {
            modOff = addr - reinterpret_cast<uintptr_t>(hMod);
            char full[MAX_PATH] = {};
            if (GetModuleFileNameA(hMod, full, MAX_PATH) > 0) {
                const char* base = std::strrchr(full, '\\');
                std::strncpy(modName, base ? (base + 1) : full, sizeof(modName) - 1);
                modName[sizeof(modName) - 1] = '\0';
            }
        }
    }

    std::snprintf(msg, sizeof(msg),
                  "FATAL EXCEPTION code=0x%08lX module=%s+0x%llX",
                  static_cast<unsigned long>(code),
                  modName,
                  static_cast<unsigned long long>(modOff));
    writeCrashLineUnbuffered("CRASH", msg);
    DiagLog::instance().log("CRASH", msg);
    return EXCEPTION_CONTINUE_SEARCH;
}

} // namespace

DiagLog::DiagLog() : ring_(kRingCapacityBytes, '\0') {}

DiagLog& DiagLog::instance() noexcept {
    static DiagLog inst;
    return inst;
}

void DiagLog::initializeFileBesideExe(const char* fileNameUtf8) {
    std::lock_guard<std::mutex> lk(mtx_);
    filePath_  = defaultDiagLogPath(fileNameUtf8);
    fileReady_ = !filePath_.empty();
    if (!filePath_.empty()) {
        const std::size_t n = std::min<std::size_t>(filePath_.size(), MAX_PATH - 1);
        std::wmemcpy(gCrashLogPath, filePath_.data(), n);
        gCrashLogPath[n] = L'\0';
    }
}

void DiagLog::installCrashHandler() {
    SetUnhandledExceptionFilter(sfrUnhandledExceptionFilter);
    std::set_terminate(sfrTerminateHandler);
    std::signal(SIGABRT, sfrAbortSignalHandler);
}

std::string DiagLog::formatTimestamp() {
    SYSTEMTIME st = {};
    GetLocalTime(&st);
    char buf[32] = {};
    std::snprintf(buf, sizeof(buf), "%02u:%02u:%02u.%03u",
                  static_cast<unsigned>(st.wHour),
                  static_cast<unsigned>(st.wMinute),
                  static_cast<unsigned>(st.wSecond),
                  static_cast<unsigned>(st.wMilliseconds));
    return buf;
}

void DiagLog::log(const char* category, const std::string& message) {
    const std::string line = "[" + formatTimestamp() + "] [" +
                             (category ? category : "INFO") + "] " + message + "\n";
    std::lock_guard<std::mutex> lk(mtx_);
    for (char c : line) {
        ring_[writePos_] = c;
        writePos_ = (writePos_ + 1) % kRingCapacityBytes;
        ++totalBytes_;
    }
    if (fileReady_) {
        writeLineToDiskLocked(line);
    }
}

void DiagLog::logHresult(const char* category, const char* op, long hr) {
    char buf[160] = {};
    std::snprintf(buf, sizeof(buf), "%s failed: hr=0x%08lX",
                  op ? op : "COM", static_cast<unsigned long>(hr));
    log(category, buf);
}

void DiagLog::appendRawToRing(const std::string& line) {
    std::lock_guard<std::mutex> lk(mtx_);
    for (char c : line) {
        ring_[writePos_] = c;
        writePos_ = (writePos_ + 1) % kRingCapacityBytes;
        ++totalBytes_;
    }
}

std::string DiagLog::dumpRingText() const {
    std::lock_guard<std::mutex> lk(mtx_);
    if (totalBytes_ == 0) return {};
    if (totalBytes_ < kRingCapacityBytes) {
        return std::string(ring_.data(), totalBytes_);
    }
    // Wrapped around: oldest bytes are [writePos_ .. end), newest are [0 .. writePos_)
    std::string out;
    out.reserve(kRingCapacityBytes);
    out.append(ring_.data() + writePos_, kRingCapacityBytes - writePos_);
    out.append(ring_.data(), writePos_);
    return out;
}

std::size_t DiagLog::ringUsedBytes() const noexcept {
    std::lock_guard<std::mutex> lk(mtx_);
    return std::min(totalBytes_, kRingCapacityBytes);
}

void DiagLog::clearRing() {
    std::lock_guard<std::mutex> lk(mtx_);
    writePos_   = 0;
    totalBytes_ = 0;
}

std::wstring DiagLog::logFilePath() const {
    std::lock_guard<std::mutex> lk(mtx_);
    return filePath_;
}

std::string DiagLog::logFilePathUtf8() const {
    return wideToUtf8(logFilePath());
}

bool DiagLog::exportToFile(const std::wstring& dstPath) const {
    if (dstPath.empty()) return false;
    const std::string text = dumpRingText();
    HANDLE h = CreateFileW(dstPath.c_str(), GENERIC_WRITE, FILE_SHARE_READ, nullptr,
                           CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (h == INVALID_HANDLE_VALUE) return false;
    DWORD written = 0;
    const BOOL ok = WriteFile(h, text.data(), static_cast<DWORD>(text.size()), &written, nullptr);
    CloseHandle(h);
    return ok != FALSE && written == text.size();
}

bool DiagLog::exportToFile(const std::string& dstPathUtf8) const {
    if (dstPathUtf8.empty()) return false;
    return exportToFile(utf8ToWide(dstPathUtf8.c_str()));
}

void DiagLog::writeLineToDiskLocked(const std::string& line) {
    if (filePath_.empty()) return;
    WIN32_FILE_ATTRIBUTE_DATA attr = {};
    if (GetFileAttributesExW(filePath_.c_str(), GetFileExInfoStandard, &attr)) {
        const uint64_t fsize = (static_cast<uint64_t>(attr.nFileSizeHigh) << 32) | attr.nFileSizeLow;
        if (fsize >= kMaxFileBytes) {
            std::wstring prevPath = filePath_ + L".prev";
            MoveFileExW(filePath_.c_str(), prevPath.c_str(), MOVEFILE_REPLACE_EXISTING);
        }
    }
    HANDLE h = CreateFileW(filePath_.c_str(), FILE_APPEND_DATA, FILE_SHARE_READ | FILE_SHARE_WRITE,
                           nullptr, OPEN_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (h == INVALID_HANDLE_VALUE) return;
    DWORD written = 0;
    WriteFile(h, line.data(), static_cast<DWORD>(line.size()), &written, nullptr);
    CloseHandle(h);
}

} // namespace apexpad

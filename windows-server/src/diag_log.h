#pragma once

#include <cstddef>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

namespace apexpad {

// ============================================================================
// Lightweight 64 KB In-Memory Ring-Buffer Diagnostic & Crash Logger (SFR v2.7)
//  - Fixed 64 KB circular memory buffer (zero unbounded RAM growth).
//  - Capped 256 KB rotating file (`sfr_diag.log` beside executable).
//  - Installs Windows `SetUnhandledExceptionFilter` recording exception code &
//    module-relative offset cleanly before process exit.
//  - Intended for key diagnostic events ONLY (COM HRESULTs, auth rejections,
//    UIPI blocks, WGC/MF init, failovers) — NEVER hot-loop spam!
// ============================================================================
class DiagLog {
public:
    static constexpr std::size_t kRingCapacityBytes = 64 * 1024;   // 64 KB RAM ring
    static constexpr std::size_t kMaxFileBytes      = 256 * 1024;  // 256 KB rotating file cap

    static DiagLog& instance() noexcept;

    void initializeFileBesideExe(const char* fileNameUtf8 = "sfr_diag.log");
    void installCrashHandler();

    void log(const char* category, const std::string& message);
    void info(const char* category, const std::string& message)  { log(category, message); }
    void warn(const char* category, const std::string& message)  { log(category, "[WARN] " + message); }
    void error(const char* category, const std::string& message) { log(category, "[ERR] " + message); }
    void logHresult(const char* category, const char* op, long hr);

    // Pure testable ring buffer helper (used directly by unit tests too)
    void appendRawToRing(const std::string& line);
    std::string dumpRingText() const;
    std::size_t ringUsedBytes() const noexcept;
    void clearRing();
    void clearRingForTest() { clearRing(); }

    std::wstring logFilePath() const;
    std::string  logFilePathUtf8() const;
    bool exportToFile(const std::wstring& dstPath) const;
    bool exportToFile(const std::string& dstPathUtf8) const;

private:
    DiagLog();

    void writeLineToDiskLocked(const std::string& line);
    static std::string formatTimestamp();

    mutable std::mutex mtx_;
    std::vector<char>  ring_;       // Exactly kRingCapacityBytes
    std::size_t        writePos_  = 0;
    std::size_t        totalBytes_= 0;
    std::wstring       filePath_;
    bool               fileReady_ = false;
};

} // namespace apexpad

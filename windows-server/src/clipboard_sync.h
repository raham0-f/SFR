#pragma once

#include "protocol.h"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <array>
#include <cstdint>
#include <string>
#include <vector>

namespace apexpad {

// Fast FNV-1a 64-bit hash used for clipboard anti-echo suppression.
uint64_t clipboardHash64(const std::string& utf8) noexcept;

// Truncates UTF-8 safely to <= maxBytes without slicing a multi-byte UTF-8 sequence.
std::string truncateUtf8Safe(const std::string& utf8, std::size_t maxBytes);

// Splits a UTF-8 string (capped at 64 KB) into exact wire-ready 0x07 ClipboardChunk packets.
std::vector<std::vector<uint8_t>> chunkClipboardUtf8(
    const std::string& utf8,
    uint8_t clientId,
    uint16_t transferId,
    uint16_t flags);

// Prevents infinite PC <-> Phone clipboard echo loops using FNV-1a hash + time window.
class ClipboardAntiEcho {
public:
    static constexpr uint64_t kAntiEchoWindowMs = 2500;

    void markInjectedFromRemote(const std::string& utf8, uint64_t nowMs) noexcept;
    bool shouldSuppressLocalUpdate(const std::string& utf8, uint64_t nowMs) noexcept;
    void reset() noexcept;

private:
    uint64_t lastInjectedHash_ = 0;
    uint64_t lastInjectedMs_   = 0;
    bool     hasInjected_      = false;
    uint64_t lastSentHash_     = 0;
    uint64_t lastSentMs_       = 0;
    bool     hasSent_          = false;
};

// Reassembles chunked 0x07 UTF-8 clipboard transfers with 64-chunk duplicate suppression
// and strict 64 KB total size limit (preserves multi-byte Persian/UTF-8 across chunk splits).
class ClipboardReassembler {
public:
    // Feeds one validated 0x07 packet (header + payload).
    // Returns true ONLY when the entire transfer has completed; writes reassembled UTF-8 into outUtf8.
    bool feedChunk(const uint8_t* data,
                   std::size_t len,
                   std::string& outUtf8,
                   uint16_t& outFlags,
                   bool& outWasDuplicate);

    void reset();

private:
    bool        active_          = false;
    uint16_t    transferId_      = 0;
    uint16_t    totalChunks_     = 0;
    uint16_t    flags_           = 0;
    uint64_t    receivedMask_    = 0;
    std::size_t accumulatedBytes_ = 0;
    bool        hasCompletedId_  = false;
    uint16_t    lastCompletedId_ = 0;
    std::array<std::vector<uint8_t>, kClipboardMaxChunks> chunks_;
};

// Safe Win32 CF_UNICODETEXT clipboard readers/writers (UTF-16 <-> UTF-8).
bool readWindowsClipboardUtf8(HWND ownerHwnd, std::string& outUtf8);
bool writeWindowsClipboardUtf8(HWND ownerHwnd, const std::string& utf8);

} // namespace apexpad

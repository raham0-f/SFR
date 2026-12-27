#include "clipboard_sync.h"

#include <algorithm>
#include <cstring>

namespace apexpad {

uint64_t clipboardHash64(const std::string& utf8) noexcept {
    uint64_t h = 14695981039346656037ULL;
    for (unsigned char c : utf8) {
        h ^= static_cast<uint64_t>(c);
        h *= 1099511628211ULL;
    }
    return h;
}

std::string truncateUtf8Safe(const std::string& utf8, std::size_t maxBytes) {
    if (utf8.size() <= maxBytes) return utf8;
    std::size_t cut = maxBytes;
    // Back up past any UTF-8 continuation bytes (10xxxxxx) so we never split a character
    while (cut > 0 && (static_cast<unsigned char>(utf8[cut]) & 0xC0u) == 0x80u) {
        --cut;
    }
    return utf8.substr(0, cut);
}

std::vector<std::vector<uint8_t>> chunkClipboardUtf8(
    const std::string& utf8,
    uint8_t clientId,
    uint16_t transferId,
    uint16_t flags) {

    const std::string safe = truncateUtf8Safe(utf8, kClipboardMaxTotalBytes);
    const std::size_t totalBytes = safe.size();
    const uint16_t totalChunks = (totalBytes == 0)
        ? 1u
        : static_cast<uint16_t>((totalBytes + kClipboardMaxChunkPayload - 1u) / kClipboardMaxChunkPayload);

    std::vector<std::vector<uint8_t>> packets;
    packets.reserve(totalChunks);

    for (uint16_t idx = 0; idx < totalChunks; ++idx) {
        const std::size_t offset = static_cast<std::size_t>(idx) * kClipboardMaxChunkPayload;
        const uint16_t chunkLen = (offset < totalBytes)
            ? static_cast<uint16_t>(std::min<std::size_t>(kClipboardMaxChunkPayload, totalBytes - offset))
            : 0u;

        ClipboardChunkHeader hdr = {};
        hdr.packet_type  = kPacketTypeClipboard;
        hdr.client_id    = clientId;
        hdr.transfer_id  = transferId;
        hdr.chunk_index  = idx;
        hdr.total_chunks = totalChunks;
        hdr.payload_len  = chunkLen;
        hdr.flags        = flags;

        std::vector<uint8_t> pkt(sizeof(ClipboardChunkHeader) + chunkLen);
        std::memcpy(pkt.data(), &hdr, sizeof(hdr));
        if (chunkLen > 0) {
            std::memcpy(pkt.data() + sizeof(hdr), safe.data() + offset, chunkLen);
        }
        packets.push_back(std::move(pkt));
    }
    return packets;
}

void ClipboardAntiEcho::markInjectedFromRemote(const std::string& utf8, uint64_t nowMs) noexcept {
    lastInjectedHash_ = clipboardHash64(utf8);
    lastInjectedMs_   = nowMs;
    hasInjected_      = true;
}

bool ClipboardAntiEcho::shouldSuppressLocalUpdate(const std::string& utf8, uint64_t nowMs) noexcept {
    if (utf8.empty()) return true;
    const uint64_t h = clipboardHash64(utf8);
    if (hasInjected_ && h == lastInjectedHash_) {
        if (nowMs >= lastInjectedMs_ && (nowMs - lastInjectedMs_) <= kAntiEchoWindowMs) {
            return true;
        }
    }
    if (hasSent_ && h == lastSentHash_) {
        if (nowMs >= lastSentMs_ && (nowMs - lastSentMs_) <= 600) {
            return true;
        }
    }
    lastSentHash_ = h;
    lastSentMs_   = nowMs;
    hasSent_      = true;
    return false;
}

void ClipboardAntiEcho::reset() noexcept {
    hasInjected_      = false;
    hasSent_          = false;
    lastInjectedHash_ = 0;
    lastSentHash_     = 0;
}

void ClipboardReassembler::reset() {
    active_           = false;
    transferId_       = 0;
    totalChunks_      = 0;
    flags_            = 0;
    receivedMask_     = 0;
    accumulatedBytes_ = 0;
    for (auto& c : chunks_) c.clear();
}

bool ClipboardReassembler::feedChunk(const uint8_t* data,
                                     std::size_t len,
                                     std::string& outUtf8,
                                     uint16_t& outFlags,
                                     bool& outWasDuplicate) {
    outWasDuplicate = false;
    if (data == nullptr || len < sizeof(ClipboardChunkHeader)) return false;

    ClipboardChunkHeader hdr = {};
    std::memcpy(&hdr, data, sizeof(hdr));
    if (hdr.packet_type != kPacketTypeClipboard) return false;
    if (hdr.payload_len > kClipboardMaxChunkPayload) return false;
    if (len != sizeof(ClipboardChunkHeader) + hdr.payload_len) return false;
    if (hdr.total_chunks == 0 || hdr.total_chunks > kClipboardMaxChunks) return false;
    if (hdr.chunk_index >= hdr.total_chunks) return false;

    // Suppress retransmitted chunks of the transfer we just completed
    if (hasCompletedId_ && hdr.transfer_id == lastCompletedId_) {
        outWasDuplicate = true;
        return false;
    }

    if (!active_ || hdr.transfer_id != transferId_ || hdr.total_chunks != totalChunks_) {
        reset();
        active_      = true;
        transferId_  = hdr.transfer_id;
        totalChunks_ = hdr.total_chunks;
        flags_       = hdr.flags;
    }

    const uint64_t bit = uint64_t{1} << hdr.chunk_index;
    if ((receivedMask_ & bit) != 0) {
        outWasDuplicate = true;
        return false;
    }

    if (accumulatedBytes_ + hdr.payload_len > kClipboardMaxTotalBytes) {
        reset();
        return false;
    }

    auto& dst = chunks_[hdr.chunk_index];
    dst.assign(data + sizeof(ClipboardChunkHeader), data + sizeof(ClipboardChunkHeader) + hdr.payload_len);
    receivedMask_     |= bit;
    accumulatedBytes_ += hdr.payload_len;

    const uint64_t fullMask = (totalChunks_ == 64)
        ? ~uint64_t{0}
        : ((uint64_t{1} << totalChunks_) - 1u);

    if (receivedMask_ != fullMask) {
        return false;
    }

    outUtf8.clear();
    outUtf8.reserve(accumulatedBytes_);
    for (uint16_t i = 0; i < totalChunks_; ++i) {
        if (!chunks_[i].empty()) {
            outUtf8.append(reinterpret_cast<const char*>(chunks_[i].data()), chunks_[i].size());
        }
    }
    outFlags         = flags_;
    hasCompletedId_  = true;
    lastCompletedId_ = transferId_;
    reset();
    return true;
}

bool readWindowsClipboardUtf8(HWND ownerHwnd, std::string& outUtf8) {
    outUtf8.clear();
    if (!IsClipboardFormatAvailable(CF_UNICODETEXT)) return false;

    bool opened = false;
    for (int attempt = 0; attempt < 3; ++attempt) {
        if (OpenClipboard(ownerHwnd)) {
            opened = true;
            break;
        }
        Sleep(10);
    }
    if (!opened) return false;

    bool ok = false;
    HANDLE hData = GetClipboardData(CF_UNICODETEXT);
    if (hData) {
        const auto* widePtr = static_cast<const wchar_t*>(GlobalLock(hData));
        if (widePtr) {
            const std::size_t maxWchars = kClipboardMaxTotalBytes; // generous cap before UTF-8 conversion
            const std::size_t wlen = wcsnlen(widePtr, maxWchars);
            if (wlen > 0) {
                int needed = WideCharToMultiByte(
                    CP_UTF8, 0, widePtr, static_cast<int>(wlen), nullptr, 0, nullptr, nullptr);
                if (needed > 0) {
                    std::string tmp(static_cast<std::size_t>(needed), '\0');
                    WideCharToMultiByte(
                        CP_UTF8, 0, widePtr, static_cast<int>(wlen), tmp.data(), needed, nullptr, nullptr);
                    outUtf8 = truncateUtf8Safe(tmp, kClipboardMaxTotalBytes);
                    ok = !outUtf8.empty();
                }
            }
            GlobalUnlock(hData);
        }
    }
    CloseClipboard();
    return ok;
}

bool writeWindowsClipboardUtf8(HWND ownerHwnd, const std::string& utf8) {
    const std::string safe = truncateUtf8Safe(utf8, kClipboardMaxTotalBytes);
    int wlen = 0;
    std::wstring wide;
    if (!safe.empty()) {
        wlen = MultiByteToWideChar(CP_UTF8, 0, safe.data(), static_cast<int>(safe.size()), nullptr, 0);
        if (wlen <= 0) return false;
        wide.resize(static_cast<std::size_t>(wlen));
        MultiByteToWideChar(CP_UTF8, 0, safe.data(), static_cast<int>(safe.size()), wide.data(), wlen);
    }

    bool opened = false;
    for (int attempt = 0; attempt < 3; ++attempt) {
        if (OpenClipboard(ownerHwnd)) {
            opened = true;
            break;
        }
        Sleep(10);
    }
    if (!opened) return false;

    EmptyClipboard();
    const std::size_t bytes = (wide.size() + 1) * sizeof(wchar_t);
    HGLOBAL mem = GlobalAlloc(GMEM_MOVEABLE, bytes);
    bool ok = false;
    if (mem) {
        void* dst = GlobalLock(mem);
        if (dst) {
            std::memcpy(dst, wide.c_str(), bytes);
            GlobalUnlock(mem);
            ok = (SetClipboardData(CF_UNICODETEXT, mem) != nullptr);
            if (!ok) GlobalFree(mem);
        } else {
            GlobalFree(mem);
        }
    }
    CloseClipboard();
    return ok;
}

} // namespace apexpad

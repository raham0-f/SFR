#include "keyboard_handler.h"

#include <cstdlib>
#include <cstring>

namespace apexpad {

namespace {

struct ModifierHwSpec {
    uint8_t  bit;
    uint16_t vk;
    uint16_t scanCode;
    bool     extended;
};

constexpr std::array<ModifierHwSpec, 8> kModifierSpecs = {{
    {kModLCtrl,  VK_LCONTROL, 0x1D, false},
    {kModLShift, VK_LSHIFT,   0x2A, false},
    {kModLAlt,   VK_LMENU,    0x38, false},
    {kModLWin,   VK_LWIN,     0x5B, true },
    {kModRCtrl,  VK_RCONTROL, 0x1D, true },
    {kModRShift, VK_RSHIFT,   0x36, false},
    {kModRAlt,   VK_RMENU,    0x38, true },
    {kModRWin,   VK_RWIN,     0x5C, true },
}};

uint32_t popcount64(uint64_t v) noexcept {
    uint32_t c = 0;
    while (v != 0) {
        v &= (v - 1);
        ++c;
    }
    return c;
}

} // namespace

KeyboardHandler::ClientKeyState* KeyboardHandler::findClient(uint8_t clientId) noexcept {
    if (clientId == 0) return nullptr;
    for (auto& c : clients_) {
        if (c.active && c.clientId == clientId) return &c;
    }
    return nullptr;
}

const KeyboardHandler::ClientKeyState* KeyboardHandler::findClientConst(uint8_t clientId) const noexcept {
    if (clientId == 0) return nullptr;
    for (const auto& c : clients_) {
        if (c.active && c.clientId == clientId) return &c;
    }
    return nullptr;
}

KeyboardHandler::ClientKeyState* KeyboardHandler::findOrAllocateClient(uint8_t clientId, uint64_t nowMs) noexcept {
    if (clientId == 0) return nullptr;
    if (auto* existing = findClient(clientId)) {
        return existing;
    }
    // Find free slot first
    for (auto& c : clients_) {
        if (!c.active) {
            c = ClientKeyState{};
            c.active         = true;
            c.clientId       = clientId;
            c.lastActivityMs = nowMs;
            return &c;
        }
    }
    // Recycle oldest inactive client slot cleanly (releasing any held keys first)
    ClientKeyState* oldest = &clients_[0];
    for (std::size_t i = 1; i < clients_.size(); ++i) {
        if (clients_[i].lastActivityMs < oldest->lastActivityMs) {
            oldest = &clients_[i];
        }
    }
    releaseClientState(*oldest);
    *oldest = ClientKeyState{};
    oldest->active         = true;
    oldest->clientId       = clientId;
    oldest->lastActivityMs = nowMs;
    return oldest;
}

bool KeyboardHandler::checkAndInsertSeq(ClientKeyState& st, uint16_t seqNum, uint64_t nowMs) noexcept {
    if (st.hasSeenSeq) {
        const int16_t diff = seqDiff(seqNum, st.maxSeq);
        const bool clockBackwards = (nowMs < st.lastKeyPacketMs);
        const uint64_t gapMs      = clockBackwards ? kSeqResyncIdleMs + 1 : (nowMs - st.lastKeyPacketMs);
        const bool idleReset      = (gapMs > kSeqResyncIdleMs);
        // If >500ms passed since last keystroke AND sequence jumped backwards (client reset),
        // OR >5 consecutive packets were dropped -> auto-resync cleanly instead of locking out!
        const bool softSeqReset   = (gapMs > 500) && (diff < 0);
        const bool jumpReset      = (std::abs(static_cast<int>(diff)) > 2000);
        const bool dropBurstReset = (st.consecutiveDrops >= 5);

        if (idleReset || softSeqReset || jumpReset || dropBurstReset) {
            st.hasSeenSeq       = false;
            st.seenHead         = 0;
            st.seenCount        = 0;
            st.consecutiveDrops = 0;
        } else {
            // Check 64-entry ring for exact duplicate (normal UDP retransmit arrives within ~60ms)
            for (uint8_t i = 0; i < st.seenCount; ++i) {
                if (st.seenSeqs[i] == seqNum) {
                    ++duplicatesDropped_;
                    if (st.consecutiveDrops < 255) ++st.consecutiveDrops;
                    return true;
                }
            }
            // Drop extremely stale out-of-window retransmissions
            if (diff <= -static_cast<int16_t>(kDedupRingSize)) {
                ++duplicatesDropped_;
                if (st.consecutiveDrops < 255) ++st.consecutiveDrops;
                return true;
            }
        }
    }

    st.seenSeqs[st.seenHead] = seqNum;
    st.seenHead = static_cast<uint8_t>((st.seenHead + 1u) % kDedupRingSize);
    if (st.seenCount < kDedupRingSize) {
        ++st.seenCount;
    }
    if (!st.hasSeenSeq || seqDiff(seqNum, st.maxSeq) > 0) {
        st.maxSeq = seqNum;
    }
    st.hasSeenSeq       = true;
    st.consecutiveDrops = 0;
    st.lastKeyPacketMs  = nowMs;
    st.lastActivityMs   = nowMs;
    return false;
}

bool KeyboardHandler::recordAndCheckDuplicate(uint8_t clientId, uint16_t seqNum, uint64_t nowMs) noexcept {
    auto* st = findOrAllocateClient(clientId, nowMs);
    if (!st) return false;
    return checkAndInsertSeq(*st, seqNum, nowMs);
}

INPUT KeyboardHandler::makeHardwareInput(uint16_t vk, uint16_t scanCode, bool useScancode,
                                         bool extended, bool isKeyUp) noexcept {
    INPUT in = {};
    in.type = INPUT_KEYBOARD;
    DWORD flags = 0;
    if (useScancode && scanCode != 0) {
        in.ki.wVk   = 0;
        in.ki.wScan = scanCode;
        flags |= KEYEVENTF_SCANCODE;
    } else {
        in.ki.wVk   = vk;
        in.ki.wScan = 0;
    }
    if (extended) flags |= KEYEVENTF_EXTENDEDKEY;
    if (isKeyUp)  flags |= KEYEVENTF_KEYUP;
    in.ki.dwFlags = flags;
    return in;
}

INPUT KeyboardHandler::makeModifierInput(uint8_t modBit, bool isKeyUp) noexcept {
    for (const auto& spec : kModifierSpecs) {
        if (spec.bit == modBit) {
            return makeHardwareInput(spec.vk, spec.scanCode, true, spec.extended, isKeyUp);
        }
    }
    INPUT empty = {};
    empty.type = INPUT_KEYBOARD;
    return empty;
}

uint8_t KeyboardHandler::modifierBitForKey(uint16_t vk, uint16_t scanCode, bool extended) noexcept {
    for (const auto& spec : kModifierSpecs) {
        if (scanCode != 0 && spec.scanCode == scanCode && spec.extended == extended) {
            return spec.bit;
        }
        if (vk != 0 && spec.vk == vk) {
            return spec.bit;
        }
    }
    return 0;
}

bool KeyboardHandler::hasAnyHeldKeys(const ClientKeyState& st) noexcept {
    if (st.heldModifiers != 0 || st.heldVkCount > 0) return true;
    for (uint64_t w : st.heldScanBits) {
        if (w != 0) return true;
    }
    return false;
}

void KeyboardHandler::setHeldScan(ClientKeyState& st, uint16_t scanCode, bool extended, bool held) noexcept {
    const uint32_t idx = (extended ? 256u : 0u) + static_cast<uint32_t>(scanCode & 0xFFu);
    const std::size_t word = idx >> 6;
    const uint64_t mask = uint64_t{1} << (idx & 63u);
    if (held) {
        st.heldScanBits[word] |= mask;
    } else {
        st.heldScanBits[word] &= ~mask;
    }
}

bool KeyboardHandler::isHeldScan(const ClientKeyState& st, uint16_t scanCode, bool extended) noexcept {
    const uint32_t idx = (extended ? 256u : 0u) + static_cast<uint32_t>(scanCode & 0xFFu);
    const std::size_t word = idx >> 6;
    const uint64_t mask = uint64_t{1} << (idx & 63u);
    return (st.heldScanBits[word] & mask) != 0;
}

void KeyboardHandler::addHeldVk(ClientKeyState& st, uint16_t vk, bool extended) noexcept {
    if (vk == 0) return;
    for (uint8_t i = 0; i < st.heldVkCount; ++i) {
        if (st.heldVk[i] == vk) return;
    }
    if (st.heldVkCount < kMaxHeldVks) {
        st.heldVk[st.heldVkCount]   = vk;
        st.heldVkEx[st.heldVkCount] = extended ? 1u : 0u;
        ++st.heldVkCount;
    }
}

void KeyboardHandler::removeHeldVk(ClientKeyState& st, uint16_t vk) noexcept {
    for (uint8_t i = 0; i < st.heldVkCount; ++i) {
        if (st.heldVk[i] == vk) {
            const uint8_t last = static_cast<uint8_t>(st.heldVkCount - 1u);
            st.heldVk[i]   = st.heldVk[last];
            st.heldVkEx[i] = st.heldVkEx[last];
            st.heldVk[last]   = 0;
            st.heldVkEx[last] = 0;
            --st.heldVkCount;
            return;
        }
    }
}

void KeyboardHandler::injectBatch(const INPUT* inputs, UINT count) noexcept {
    if (count == 0 || inputs == nullptr) return;
    injectedCount_ += count;
    if (!dryRun_) {
        const UINT sent = SendInput(count, const_cast<INPUT*>(inputs), sizeof(INPUT));
        if (sent == 0) {
            ++uipiBlockedCount_;
            if (uipiBlockedCb_) uipiBlockedCb_();
        }
    }
}

void KeyboardHandler::handlePacket(const KeyboardEventPacket& pkt, uint64_t nowMs, bool& outWasDuplicate) noexcept {
    outWasDuplicate = false;
    auto* st = findOrAllocateClient(pkt.client_id, nowMs);
    if (!st) return;

    if (checkAndInsertSeq(*st, pkt.seq_num, nowMs)) {
        outWasDuplicate = true;
        return;
    }

    const bool useScancode = ((pkt.flags & kKeyFlagUseScancode) != 0) && (pkt.scan_code != 0);
    const bool extended    = ((pkt.flags & kKeyFlagExtendedKey) != 0);

    switch (pkt.event_kind) {
        case kKeyEventDown: {
            if (!useScancode && pkt.key_code == 0) return;
            INPUT in = makeHardwareInput(pkt.key_code, pkt.scan_code, useScancode, extended, false);
            injectBatch(&in, 1);

            const uint8_t modBit = modifierBitForKey(pkt.key_code, pkt.scan_code, extended);
            if (modBit != 0) {
                st->heldModifiers |= modBit;
            }
            if (useScancode) {
                setHeldScan(*st, pkt.scan_code, extended, true);
            } else {
                addHeldVk(*st, pkt.key_code, extended);
            }
            break;
        }

        case kKeyEventUp: {
            if (!useScancode && pkt.key_code == 0) return;
            INPUT in = makeHardwareInput(pkt.key_code, pkt.scan_code, useScancode, extended, true);
            injectBatch(&in, 1);

            const uint8_t modBit = modifierBitForKey(pkt.key_code, pkt.scan_code, extended);
            if (modBit != 0) {
                st->heldModifiers &= static_cast<uint8_t>(~modBit);
            }
            if (useScancode) {
                setHeldScan(*st, pkt.scan_code, extended, false);
            } else {
                removeHeldVk(*st, pkt.key_code);
            }
            break;
        }

        case kKeyEventTap: {
            if (!useScancode && pkt.key_code == 0) return;
            // Atomic batch: press temporary modifiers not already held -> tap target -> release ONLY temp modifiers.
            const uint8_t tempMods = static_cast<uint8_t>(pkt.modifiers & ~st->heldModifiers);
            std::array<INPUT, 20> batch = {};
            UINT n = 0;

            for (const auto& spec : kModifierSpecs) {
                if ((tempMods & spec.bit) != 0) {
                    batch[n++] = makeHardwareInput(spec.vk, spec.scanCode, true, spec.extended, false);
                }
            }
            batch[n++] = makeHardwareInput(pkt.key_code, pkt.scan_code, useScancode, extended, false);
            batch[n++] = makeHardwareInput(pkt.key_code, pkt.scan_code, useScancode, extended, true);

            for (int i = static_cast<int>(kModifierSpecs.size()) - 1; i >= 0; --i) {
                const auto& spec = kModifierSpecs[static_cast<std::size_t>(i)];
                if ((tempMods & spec.bit) != 0) {
                    batch[n++] = makeHardwareInput(spec.vk, spec.scanCode, true, spec.extended, true);
                }
            }
            injectBatch(batch.data(), n);
            break;
        }

        case kKeyEventUnicodeChar: {
            if (pkt.key_code == 0) return;
            INPUT pair[2] = {};
            pair[0].type       = INPUT_KEYBOARD;
            pair[0].ki.wVk     = 0;
            pair[0].ki.wScan   = pkt.key_code;
            pair[0].ki.dwFlags = KEYEVENTF_UNICODE;

            pair[1].type       = INPUT_KEYBOARD;
            pair[1].ki.wVk     = 0;
            pair[1].ki.wScan   = pkt.key_code;
            pair[1].ki.dwFlags = KEYEVENTF_UNICODE | KEYEVENTF_KEYUP;

            injectBatch(pair, 2);
            break;
        }

        case kKeyEventReleaseAll: {
            releaseClientState(*st);
            break;
        }

        case kKeyEventRequestAdminElevation:
        default:
            break;
    }
}

void KeyboardHandler::touchClientActivity(uint8_t clientId, uint64_t nowMs) noexcept {
    if (auto* st = findClient(clientId)) {
        st->lastActivityMs = nowMs;
    }
}

void KeyboardHandler::tickTimeout(uint64_t nowMs) noexcept {
    for (auto& st : clients_) {
        if (!st.active) continue;
        if (!hasAnyHeldKeys(st)) continue;
        if (nowMs > st.lastActivityMs && (nowMs - st.lastActivityMs) > kStuckKeyTimeoutMs) {
            releaseClientState(st);
        }
    }
}

void KeyboardHandler::releaseClient(uint8_t clientId) noexcept {
    if (auto* st = findClient(clientId)) {
        releaseClientState(*st);
    }
}

void KeyboardHandler::releaseAll() noexcept {
    for (auto& st : clients_) {
        if (st.active) {
            releaseClientState(st);
        }
    }
}

void KeyboardHandler::releaseClientState(ClientKeyState& st) noexcept {
    if (!hasAnyHeldKeys(st)) return;

    std::array<INPUT, 64> batch = {};
    UINT n = 0;

    auto flush = [&]() {
        if (n > 0) {
            injectBatch(batch.data(), n);
            n = 0;
        }
    };

    // 1. Release all held scan codes (normal 0..255 and extended 256..511)
    for (std::size_t word = 0; word < st.heldScanBits.size(); ++word) {
        uint64_t bits = st.heldScanBits[word];
        st.heldScanBits[word] = 0;
        while (bits != 0) {
            unsigned long bitPos = 0;
            uint64_t lowest = bits & (~bits + 1);
            // Portable bit index (avoids MSVC-only _BitScanForward64 under MinGW)
            while ((lowest >> bitPos) > 1u) ++bitPos;
            const uint32_t idx = static_cast<uint32_t>(word * 64u + bitPos);
            const bool extended = (idx >= 256u);
            const uint16_t scan = static_cast<uint16_t>(idx & 0xFFu);

            const uint8_t modBit = modifierBitForKey(0, scan, extended);
            if (modBit != 0) {
                st.heldModifiers &= static_cast<uint8_t>(~modBit);
            }

            if (n >= batch.size()) flush();
            batch[n++] = makeHardwareInput(0, scan, true, extended, true);
            bits &= (bits - 1);
        }
    }

    // 2. Release any VK-only held keys (e.g. media/volume keys)
    for (uint8_t i = 0; i < st.heldVkCount; ++i) {
        if (n >= batch.size()) flush();
        batch[n++] = makeHardwareInput(st.heldVk[i], 0, false, st.heldVkEx[i] != 0, true);
        st.heldVk[i]   = 0;
        st.heldVkEx[i] = 0;
    }
    st.heldVkCount = 0;

    // 3. Release any remaining held modifier bits not already emitted via scan bits
    if (st.heldModifiers != 0) {
        const uint8_t rem = st.heldModifiers;
        st.heldModifiers = 0;
        for (const auto& spec : kModifierSpecs) {
            if ((rem & spec.bit) != 0) {
                if (n >= batch.size()) flush();
                batch[n++] = makeModifierInput(spec.bit, true);
            }
        }
    }

    flush();
}

uint32_t KeyboardHandler::heldKeyCount(uint8_t clientId) const noexcept {
    const auto* st = findClientConst(clientId);
    if (!st) return 0;
    uint32_t count = st->heldVkCount;
    for (uint64_t w : st->heldScanBits) {
        count += popcount64(w);
    }
    // Count any modifier bits that somehow weren't in heldScanBits
    for (const auto& spec : kModifierSpecs) {
        if ((st->heldModifiers & spec.bit) != 0 && !isHeldScan(*st, spec.scanCode, spec.extended)) {
            ++count;
        }
    }
    return count;
}

uint32_t KeyboardHandler::totalHeldKeyCount() const noexcept {
    uint32_t total = 0;
    for (const auto& st : clients_) {
        if (st.active) total += heldKeyCount(st.clientId);
    }
    return total;
}

} // namespace apexpad

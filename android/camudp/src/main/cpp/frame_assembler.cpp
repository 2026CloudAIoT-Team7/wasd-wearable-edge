#include "frame_assembler.h"

#include <algorithm>
#include <cstring>
#include <iterator>
#include <limits>

namespace camera {
namespace {
uint16_t read16(const uint8_t* p) {
    return static_cast<uint16_t>((static_cast<uint16_t>(p[0]) << 8) | p[1]);
}

uint32_t read32(const uint8_t* p) {
    return (static_cast<uint32_t>(p[0]) << 24) |
           (static_cast<uint32_t>(p[1]) << 16) |
           (static_cast<uint32_t>(p[2]) << 8) | p[3];
}
}  // namespace

void FrameAssembler::expire(uint64_t nowMs) {
    pending_.erase(std::remove_if(pending_.begin(), pending_.end(), [nowMs](const Pending& p) {
        return nowMs - p.createdMs >= kFrameTimeoutMs;
    }), pending_.end());
}

void FrameAssembler::beginSession(uint64_t peer, uint64_t captureUs, uint64_t nowMs) {
    pending_.clear();
    deliveredCaptureUs_.reset();
    peer_ = peer;
    newestCaptureUs_ = captureUs;
    lastProgressMs_ = nowMs;
    ++session_;
}

std::optional<Frame> FrameAssembler::receive(const uint8_t* packet, size_t length,
                                            uint64_t peer, uint64_t nowMs) {
    expire(nowMs);
    if (length <= kHeaderSize || length > kPacketSize ||
        std::memcmp(packet, "CAM2", 4) != 0) return std::nullopt;

    const uint32_t id = read32(packet + 4);
    const uint32_t size = read32(packet + 8);
    const uint64_t captureUs = (static_cast<uint64_t>(read32(packet + 12)) << 32) |
                               read32(packet + 16);
    const uint16_t index = read16(packet + 20);
    const uint16_t count = read16(packet + 22);
    if (size == 0 || size > kMaxFrameSize ||
        captureUs > static_cast<uint64_t>(std::numeric_limits<int64_t>::max()) ||
        count != (size + kChunkSize - 1) / kChunkSize || index >= count) {
        return std::nullopt;
    }
    const size_t offset = static_cast<size_t>(index) * kChunkSize;
    const size_t payloadSize = std::min(kChunkSize, static_cast<size_t>(size) - offset);
    if (length != kHeaderSize + payloadSize) return std::nullopt;

    // A duplicate of the last delivered frame must not manufacture a restart.
    if (session_ != 0 && peer == peer_ && deliveredCaptureUs_ &&
        captureUs == *deliveredCaptureUs_) return std::nullopt;

    // A reboot resets the ESP timestamp. After 2 seconds without a newer
    // capture, allow a new timestamp epoch or a different source endpoint.
    if (session_ == 0 || nowMs - lastProgressMs_ >= kReconnectMs) {
        beginSession(peer, captureUs, nowMs);
    } else if (peer != peer_) {
        return std::nullopt;
    }
    if (deliveredCaptureUs_ && captureUs <= *deliveredCaptureUs_) return std::nullopt;

    auto it = std::find_if(pending_.begin(), pending_.end(), [id, captureUs](const Pending& p) {
        return p.id == id || p.captureUs == captureUs;
    });
    if (it != pending_.end() &&
        (it->id != id || it->captureUs != captureUs ||
         it->jpeg.size() != size || it->received.size() != count)) {
        return std::nullopt;
    }
    if (captureUs > newestCaptureUs_) {
        newestCaptureUs_ = captureUs;
        lastProgressMs_ = nowMs;
    }
    if (it == pending_.end()) {
        if (pending_.size() == kMaxPendingFrames) {
            const auto oldest = std::min_element(pending_.begin(), pending_.end(),
                [](const Pending& a, const Pending& b) { return a.captureUs < b.captureUs; });
            if (captureUs <= oldest->captureUs) return std::nullopt;
            pending_.erase(oldest);
        }
        pending_.push_back(Pending{id, captureUs, nowMs,
                                   std::vector<uint8_t>(size), std::vector<bool>(count)});
        it = std::prev(pending_.end());
    }
    if (it->received[index]) return std::nullopt;
    std::memcpy(it->jpeg.data() + offset, packet + kHeaderSize, payloadSize);
    it->received[index] = true;
    if (++it->receivedCount != count) return std::nullopt;

    Frame frame{id, captureUs, session_, std::move(it->jpeg)};
    deliveredCaptureUs_ = captureUs;
    // A completed newer frame makes older partial frames irrelevant.
    pending_.erase(std::remove_if(pending_.begin(), pending_.end(), [captureUs](const Pending& p) {
        return p.captureUs <= captureUs;
    }), pending_.end());
    return frame;
}

}  // namespace camera

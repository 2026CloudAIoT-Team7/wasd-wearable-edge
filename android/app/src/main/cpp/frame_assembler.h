#pragma once

#include <cstddef>
#include <cstdint>
#include <optional>
#include <vector>

namespace camera {

constexpr size_t kHeaderSize = 24;
constexpr size_t kPacketSize = 1400;
constexpr size_t kChunkSize = kPacketSize - kHeaderSize;
constexpr size_t kMaxFrameSize = 1024 * 1024;
constexpr size_t kMaxPendingFrames = 4;
constexpr uint64_t kFrameTimeoutMs = 200;
constexpr uint64_t kReconnectMs = 2000;

struct Frame {
    uint32_t id;
    uint64_t captureUs;
    uint64_t session;
    std::vector<uint8_t> jpeg;
};

// Used only on the receive thread. peer is the source IPv4 address + UDP port.
class FrameAssembler {
public:
    std::optional<Frame> receive(const uint8_t* packet, size_t length,
                                 uint64_t peer, uint64_t nowMs);
    void expire(uint64_t nowMs);
    uint64_t session() const { return session_; }
    size_t pendingCount() const { return pending_.size(); }

private:
    struct Pending {
        uint32_t id;
        uint64_t captureUs;
        uint64_t createdMs;
        std::vector<uint8_t> jpeg;
        std::vector<bool> received;
        size_t receivedCount = 0;
    };
    void beginSession(uint64_t peer, uint64_t captureUs, uint64_t nowMs);

    std::vector<Pending> pending_;
    uint64_t session_ = 0;
    uint64_t peer_ = 0;
    uint64_t newestCaptureUs_ = 0;
    uint64_t lastProgressMs_ = 0;
    std::optional<uint64_t> deliveredCaptureUs_;
};

}  // namespace camera

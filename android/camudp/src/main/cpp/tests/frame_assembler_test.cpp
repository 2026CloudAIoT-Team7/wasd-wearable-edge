#include "frame_assembler.h"

#include <algorithm>
#include <cstdlib>
#include <iostream>
#include <limits>
#include <vector>

namespace {
void check(bool condition, const char* message) {
    if (!condition) {
        std::cerr << "FAIL: " << message << '\n';
        std::exit(1);
    }
}

void put(std::vector<uint8_t>& packet, size_t offset, uint64_t value, size_t bytes) {
    for (size_t n = 0; n < bytes; ++n) {
        packet[offset + bytes - 1 - n] = static_cast<uint8_t>(value >> (8 * n));
    }
}

std::vector<uint8_t> payload(size_t size) {
    std::vector<uint8_t> result(size);
    for (size_t n = 0; n < size; ++n) result[n] = static_cast<uint8_t>((n * 17) % 251);
    return result;
}

std::vector<std::vector<uint8_t>> packets(uint32_t id, uint64_t captureUs, size_t size) {
    const auto data = payload(size);
    const size_t count = (size + camera::kChunkSize - 1) / camera::kChunkSize;
    std::vector<std::vector<uint8_t>> result;
    for (size_t index = 0; index < count; ++index) {
        const size_t offset = index * camera::kChunkSize;
        const size_t length = std::min(camera::kChunkSize, size - offset);
        std::vector<uint8_t> packet(camera::kHeaderSize + length);
        std::copy_n("CAM2", 4, packet.begin());
        put(packet, 4, id, 4);
        put(packet, 8, size, 4);
        put(packet, 12, captureUs, 8);
        put(packet, 20, index, 2);
        put(packet, 22, count, 2);
        std::copy_n(data.begin() + static_cast<ptrdiff_t>(offset), length,
                    packet.begin() + camera::kHeaderSize);
        result.push_back(std::move(packet));
    }
    return result;
}

std::optional<camera::Frame> send(camera::FrameAssembler& assembler,
                                 const std::vector<uint8_t>& packet,
                                 uint64_t time = 0, uint64_t peer = 1) {
    return assembler.receive(packet.data(), packet.size(), peer, time);
}

void orderedAndDuplicatePackets() {
    camera::FrameAssembler assembler;
    const uint64_t timestamp = (uint64_t{1} << 40) + 12345;
    auto data = packets(0xfedcba98, timestamp, 3000);
    check(!send(assembler, data[2]), "last fragment cannot complete frame alone");
    check(!send(assembler, data[0], 1), "first fragment leaves middle missing");
    check(!send(assembler, data[0], 2), "duplicate does not increase fragment count");
    auto result = send(assembler, data[1], 3);
    check(result.has_value(), "out-of-order frame completes");
    check(result->id == 0xfedcba98 && result->captureUs == timestamp && result->session == 1,
          "big-endian ID and 64-bit timestamp decode");
    check(result->jpeg == payload(3000), "JPEG reassembles byte for byte");
    for (const auto& packet : data) check(!send(assembler, packet, 4), "completed frame never repeats");
    for (const auto& packet : data) check(!send(assembler, packet, 3000), "late duplicate cannot create a session");
    check(assembler.session() == 1, "duplicate leaves session unchanged");
}

void invalidHeaders() {
    const auto valid = packets(1, 100, 20)[0];
    std::vector<std::vector<uint8_t>> invalid;
    auto p = valid; p[0] = 'X'; invalid.push_back(p);
    p = valid; put(p, 8, 0, 4); invalid.push_back(p);
    p = valid; put(p, 8, camera::kMaxFrameSize + 1, 4); invalid.push_back(p);
    p = valid; put(p, 12, std::numeric_limits<uint64_t>::max(), 8); invalid.push_back(p);
    p = valid; put(p, 20, 1, 2); invalid.push_back(p);
    p = valid; put(p, 22, 0, 2); invalid.push_back(p);
    p = valid; put(p, 22, 2, 2); invalid.push_back(p);
    p = valid; p.pop_back(); invalid.push_back(p);
    p = valid; p.push_back(0); invalid.push_back(p);
    p = valid; p.resize(camera::kPacketSize + 1); invalid.push_back(p);
    invalid.emplace_back();
    invalid.emplace_back(23, 0);
    for (const auto& packet : invalid) {
        camera::FrameAssembler assembler;
        check(!send(assembler, packet), "malformed header rejected");
        check(assembler.pendingCount() == 0 && assembler.session() == 0,
              "malformed packet cannot lock a peer or allocate a frame");
    }

    camera::FrameAssembler assembler;
    auto multi = packets(5, 200, 3000);
    send(assembler, multi[0]);
    p = multi[1]; put(p, 4, 6, 4);
    check(!send(assembler, p, 1), "changed ID for same timestamp rejected");
    p = multi[1]; put(p, 12, 201, 8);
    check(!send(assembler, p, 2), "changed timestamp for same ID rejected");
    p = multi[1]; put(p, 8, 3001, 4);
    check(!send(assembler, p, 3), "changed frame size rejected");
    check(assembler.pendingCount() == 1, "conflicting metadata cannot create partial frames");
    send(assembler, multi[1], 4);
    check(send(assembler, multi[2], 5).has_value(), "metadata conflict preserves original frame");
}

void boundedAndExpiredFrames() {
    camera::FrameAssembler assembler;
    for (uint32_t n = 1; n <= 12; ++n) {
        auto data = packets(n, n * 100, 3000);
        send(assembler, data[0], n);
        check(assembler.pendingCount() <= camera::kMaxPendingFrames, "pending memory bounded");
    }
    check(assembler.pendingCount() == 4, "four newest partial frames retained");
    assembler.expire(212);
    check(assembler.pendingCount() == 0, "partial frames expire after 200ms");
    auto data = packets(13, 1300, 3000);
    send(assembler, data[0], 220);
    send(assembler, data[1], 421);
    check(!send(assembler, data[2], 422), "expired first fragment cannot complete frame");
    check(send(assembler, data[0], 423).has_value(), "fresh fragments can complete after expiry");
}

void newestCompleteFrameWins() {
    camera::FrameAssembler assembler;
    auto older = packets(20, 1000, 3000);
    auto newer = packets(21, 2000, 20);
    send(assembler, older[0]);
    check(send(assembler, newer[0], 1).has_value(), "newer frame completes first");
    check(assembler.pendingCount() == 0, "older partial frame discarded");
    check(!send(assembler, older[1], 2) && !send(assembler, older[2], 3),
          "late older frame cannot move playback backwards");
    auto wrapped = packets(0, 3000, 20);
    check(send(assembler, wrapped[0], 4).has_value(), "frame ID wrap does not discard new timestamp");
}

void sourceAndRestart() {
    camera::FrameAssembler assembler;
    auto old = packets(50, 10000000, 20)[0];
    auto restarted = packets(1, 1000, 20)[0];
    check(send(assembler, old, 0, 1).has_value(), "first sender selected");
    check(!send(assembler, restarted, 100, 2), "different peer cannot interrupt active sender");
    check(!send(assembler, restarted, 1000, 1), "old timestamp rejected before reconnect window");
    auto result = send(assembler, restarted, 2000, 1);
    check(result && result->session == 2 && result->captureUs == 1000,
          "same endpoint reboot becomes a new session after 2 seconds");
    check(!send(assembler, old, 2100, 2), "new peer remains locked out while active");
    result = send(assembler, old, 4000, 2);
    check(result && result->session == 3, "new endpoint accepted after idle window");
}

void maximumFrame() {
    camera::FrameAssembler assembler;
    auto data = packets(99, 99999, camera::kMaxFrameSize);
    std::optional<camera::Frame> frame;
    for (auto it = data.rbegin(); it != data.rend(); ++it) frame = send(assembler, *it, 10);
    check(frame && frame->jpeg == payload(camera::kMaxFrameSize), "maximum-size frame reassembles");
}
}  // namespace

int main() {
    orderedAndDuplicatePackets();
    invalidHeaders();
    boundedAndExpiredFrames();
    newestCompleteFrameWins();
    sourceAndRestart();
    maximumFrame();
    std::cout << "All CAM2 reassembly tests passed\n";
}

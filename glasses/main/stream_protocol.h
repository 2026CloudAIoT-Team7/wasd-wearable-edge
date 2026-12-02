#pragma once

#include <stdint.h>

#define STREAM_MAGIC "CAM2"
#define STREAM_PACKET_SIZE 1400
#define STREAM_HEADER_SIZE 24
#define STREAM_CHUNK_SIZE (STREAM_PACKET_SIZE - STREAM_HEADER_SIZE)
#define STREAM_MAX_FRAME_SIZE (1024 * 1024)

// 모든 정수는 네트워크 바이트 순서(big-endian)로 전송합니다.
// Python: struct.Struct("!4sIIQHH")
typedef struct __attribute__((packed)) {
    char magic[4];
    uint32_t frame_id;
    uint32_t frame_size;
    // 부팅 후 프레임 캡처 시작 시각(µs)을 상위/하위 32비트로 나눕니다.
    uint32_t capture_us_high;
    uint32_t capture_us_low;
    uint16_t index;
    uint16_t count;
} stream_header_t;

#ifdef __cplusplus
static_assert(sizeof(stream_header_t) == STREAM_HEADER_SIZE, "UDP header size");
#else
_Static_assert(sizeof(stream_header_t) == STREAM_HEADER_SIZE, "UDP header size");
#endif

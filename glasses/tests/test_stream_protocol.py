"""실행: python3 -m unittest discover -s tests -v"""

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from receiver import CHUNK_SIZE, HEADER, MAX_PENDING, Reassembler


def packets(data, frame_id=7, capture_us=0x0000010203040506):
    count = (len(data) + CHUNK_SIZE - 1) // CHUNK_SIZE
    return [
        HEADER.pack(b"CAM2", frame_id, len(data), capture_us, i, count)
        + data[i * CHUNK_SIZE:(i + 1) * CHUNK_SIZE]
        for i in range(count)
    ]


class StreamProtocolTest(unittest.TestCase):
    def setUp(self):
        self.data = bytes(range(256)) * 19
        self.packets = packets(self.data)
        self.receiver = Reassembler()

    def test_wire_format_and_64_bit_timestamp(self):
        # Android/C++에서도 동일하게 해석해야 하는 24바이트 예제입니다.
        raw = bytes.fromhex(
            "43414d32 01020304 00000560 0000010203040506 0000 0001"
        )
        self.assertEqual(HEADER.size, 24)
        self.assertEqual(CHUNK_SIZE, 1376)
        self.assertEqual(HEADER.unpack(raw),
                         (b"CAM2", 0x01020304, 1376, 0x0000010203040506, 0, 1))

    def test_reordered_duplicate_packets(self):
        for index in (2, 2, 3, 0):
            self.assertIsNone(self.receiver.feed(self.packets[index], 1.0))
        complete = self.receiver.feed(self.packets[1], 1.01)
        self.assertEqual(complete, (7, 0x0000010203040506, self.data))
        self.assertFalse(self.receiver.pending)

    def test_interleaved_frames(self):
        second = packets(b"JPEG", frame_id=8, capture_us=99)
        self.assertIsNone(self.receiver.feed(self.packets[0], 0))
        self.assertEqual(self.receiver.feed(second[0], 0.01), (8, 99, b"JPEG"))
        for packet in self.packets[1:-1]:
            self.assertIsNone(self.receiver.feed(packet, 0.02))
        self.assertEqual(self.receiver.feed(self.packets[-1], 0.03)[2], self.data)

    def test_missing_chunk_expires_without_partial_frame(self):
        self.receiver.feed(self.packets[0], 0)
        self.receiver.feed(self.packets[1], 0.21)
        for packet in self.packets[2:]:
            self.assertIsNone(self.receiver.feed(packet, 0.22))

    def test_invalid_header_or_truncated_payload(self):
        bad_packets = [
            b"short",
            b"CAM1" + self.packets[0][4:],
            self.packets[0][:-1],
            HEADER.pack(b"CAM2", 7, 0, 0, 0, 1),
            HEADER.pack(b"CAM2", 7, 2**31, 0, 0, 1),
            HEADER.pack(b"CAM2", 7, 1, 0, 1, 1) + b"x",
            HEADER.pack(b"CAM2", 7, 1, 0, 0, 2) + b"x",
        ]
        for packet in bad_packets:
            self.assertIsNone(self.receiver.feed(packet, 0))
        self.assertFalse(self.receiver.pending)

    def test_reject_mixed_frame_timestamps(self):
        self.receiver.feed(self.packets[0], 0)
        changed = packets(self.data, capture_us=99)
        self.assertIsNone(self.receiver.feed(changed[1], 0.01))
        for packet in self.packets[2:]:
            self.assertIsNone(self.receiver.feed(packet, 0.02))
        self.assertEqual(self.receiver.feed(self.packets[1], 0.03)[2], self.data)

    def test_bound_memory_when_many_frames_are_incomplete(self):
        for frame_id in range(20):
            self.receiver.feed(packets(self.data, frame_id)[0], 0)
        self.assertLessEqual(len(self.receiver.pending), MAX_PENDING)


if __name__ == "__main__":
    unittest.main()

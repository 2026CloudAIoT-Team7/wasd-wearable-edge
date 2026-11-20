import io
from pathlib import Path
import struct
import sys
import tempfile
import time
import unittest
import wave
import zlib

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools import record_wav


def packet(pcm, checksum=None):
    crc = zlib.crc32(pcm) if checksum is None else checksum
    header = f"MIC_PCM_BEGIN 1 16000 1 16 {len(pcm)} {crc:08x}\n".encode()
    return header + pcm + record_wav.TRAILER


class FragmentedPort:
    """REC 명령 후 로그·PCM을 임의 크기로 나눠 전달하는 포트입니다."""

    def __init__(self, response):
        self.response = response
        self.buffer = bytearray(b"I (2000) inmp441: rms=100 peak=200\n")
        self.requests = []

    def read(self, count):
        if not self.buffer:
            time.sleep(0.001)
            return b""
        count = min(count, 13)
        chunk = bytes(self.buffer[:count])
        del self.buffer[:count]
        return chunk

    def write(self, data):
        self.requests.append(data)
        if len(self.requests) == 1:
            self.buffer.extend(self.response)
        return len(data)

    def flush(self):
        pass


class RecordingTests(unittest.TestCase):
    def test_command_fragmented_binary_and_wav_round_trip(self):
        # PCM 중의 줄바꿈/프로토콜 문자열도 바이너리 데이터로 처리해야 합니다.
        pcm = (struct.pack("<hhhh", -32768, -1, 0, 32767) +
               b"\nMIC_PCM_BEGIN\n\x00") * 200
        if len(pcm) % 2:
            pcm += b"\x00"
        response = (b"I (3000) mic_recorder: MIC_RECORD_ACCEPT 3 5\r\n"
                    b"I (6000) mic_recorder: MIC_RECORD_START 5\r\n" + packet(pcm))
        port = FragmentedPort(response)
        rate, channels, bits, received = record_wav.capture(port, timeout=2, notify=lambda _: None)
        self.assertEqual(port.requests, [b"REC\n"])
        self.assertEqual(received, pcm)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "recordings" / "test.wav"
            record_wav.save_wav(path, rate, channels, bits, received)
            with wave.open(str(path), "rb") as wav:
                self.assertEqual((wav.getframerate(), wav.getnchannels(), wav.getsampwidth()), (16000, 1, 2))
                self.assertEqual(wav.getnframes(), len(pcm) // 2)
                self.assertEqual(wav.readframes(wav.getnframes()), pcm)
            with self.assertRaises(FileExistsError):
                record_wav.save_wav(path, rate, channels, bits, received)

    def test_corrupt_pcm_is_rejected(self):
        good = struct.pack("<hhhh", -32768, 32767, 0, -1)
        stream = packet(good, zlib.crc32(good) ^ 1)
        header, remaining = stream.split(b"\n", 1)
        with self.assertRaisesRegex(record_wav.RecordingError, "CRC"):
            record_wav.receive_pcm(io.BytesIO(remaining), header, time.monotonic() + 1)

    def test_truncated_payload_times_out(self):
        header = b"MIC_PCM_BEGIN 1 16000 1 16 160000 00000000"
        with self.assertRaisesRegex(record_wav.RecordingError, "시간 초과"):
            record_wav.receive_pcm(io.BytesIO(b"\x00\x01"), header, time.monotonic() + 0.02)

    def test_log_inserted_into_pcm_is_rejected(self):
        pcm = struct.pack("<hhhh", 1, -2, 3, -4)
        stream = packet(pcm)
        header, remaining = stream.split(b"\n", 1)
        damaged = remaining[:4] + b"unexpected log\n" + remaining[4:]
        with self.assertRaises(record_wav.RecordingError):
            record_wav.receive_pcm(io.BytesIO(damaged), header, time.monotonic() + 1)

    def test_capture_loss_report_is_rejected(self):
        port = FragmentedPort(b"\nMIC_PCM_ERROR capture overruns=1 read_errors=0\n")
        with self.assertRaisesRegex(record_wav.RecordingError, "보드가 녹음 오류"):
            record_wav.capture(port, timeout=2, notify=lambda _: None)

    def test_invalid_format_and_length_are_rejected(self):
        for header in (
            b"MIC_PCM_BEGIN 1 48000 1 16 160000 00000000",
            b"MIC_PCM_BEGIN 1 16000 2 16 160000 00000000",
            b"MIC_PCM_BEGIN 1 16000 1 16 159999 00000000",
            b"MIC_PCM_BEGIN 1 16000 1 16 999999999 00000000",
        ):
            with self.subTest(header=header), self.assertRaises(record_wav.RecordingError):
                record_wav.parse_header(header)


if __name__ == "__main__":
    unittest.main()

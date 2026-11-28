import json
from pathlib import Path
import struct
import sys
import tempfile
import time
import unittest
import wave
import zlib

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools.mqtt_audio import AudioAssembler, CHUNK_HEADER, MAGIC, ProtocolError


class MqttAudioTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.receiver = AudioAssembler(self.directory.name)
        self.base = "wasd/v1/c6-test/audio/"
        self.identifier = 0x1234567800000001
        self.audio_id = f"{self.identifier:016x}"
        self.pcm = struct.pack("<hhhh", -32768, -1, 0, 32767) * 12000
        self.meta = {"v": 1, "audio_id": self.audio_id, "format": "pcm_s16le",
                     "sample_rate": 16000, "channels": 1, "bits": 16, "samples": 48000,
                     "duration_ms": 3000, "bytes": 96000, "chunk_bytes": 4096,
                     "chunks": 24, "crc32": f"{zlib.crc32(self.pcm):08x}"}
        self.end = {key: self.meta[key] for key in ("v", "audio_id", "bytes", "chunks", "crc32")}

    def send_json(self, suffix, value):
        return self.receiver.handle(self.base + suffix, json.dumps(value).encode())

    def chunk(self, index, data=None):
        if data is None:
            data = self.pcm[index * 4096:(index + 1) * 4096]
        return self.receiver.handle(self.base + "chunk", CHUNK_HEADER.pack(MAGIC, self.identifier, index) + data)

    def transfer(self):
        self.send_json("meta", self.meta)
        for index in range(24):
            self.chunk(index)
        return self.send_json("end", self.end)

    def test_out_of_order_chunks_duplicates_and_wav(self):
        self.send_json("meta", self.meta)
        for index in reversed(range(24)):
            self.chunk(index)
        self.chunk(5)
        self.send_json("meta", self.meta)  # QoS 1 중복 메타가 진행 상황을 지우면 안 됩니다.
        result = self.send_json("end", self.end)
        self.assertFalse(result.duplicate)
        with wave.open(str(result.path), "rb") as wav:
            self.assertEqual(wav.getparams()[:4], (1, 2, 16000, 48000))
            self.assertEqual(wav.readframes(48000), self.pcm)
        self.assertTrue(self.send_json("end", self.end).duplicate)
        self.assertTrue(self.send_json("meta", self.meta).duplicate)

    def test_missing_chunk_can_be_completed_by_retry(self):
        self.send_json("meta", self.meta)
        for index in range(23):
            self.chunk(index)
        with self.assertRaisesRegex(ProtocolError, "missing_chunks"):
            self.send_json("end", self.end)
        self.send_json("meta", self.meta)
        self.chunk(23)
        self.assertTrue(self.send_json("end", self.end).path.is_file())

    def test_crc_corruption_does_not_create_wav(self):
        self.send_json("meta", self.meta)
        self.chunk(0, b"\x00" * 4096)
        for index in range(1, 24):
            self.chunk(index)
        with self.assertRaisesRegex(ProtocolError, "crc_mismatch"):
            self.send_json("end", self.end)
        self.assertEqual(list(Path(self.directory.name).rglob("*.wav")), [])

    def test_conflicting_duplicate_chunk_is_rejected(self):
        self.send_json("meta", self.meta)
        self.chunk(0)
        with self.assertRaisesRegex(ProtocolError, "동일 청크"):
            self.chunk(0, b"\x00" * 4096)

    def test_restart_recognizes_saved_audio_without_overwrite(self):
        saved = self.transfer()
        before = saved.path.read_bytes()
        self.receiver = AudioAssembler(self.directory.name)
        duplicate = self.send_json("meta", self.meta)
        self.assertTrue(duplicate.duplicate)
        self.assertEqual(duplicate.path.read_bytes(), before)

    def test_variable_length_partial_final_chunk_and_restart(self):
        pcm = self.pcm[:4098]
        meta = {**self.meta, "samples": 2049, "duration_ms": 129, "bytes": len(pcm),
                "chunks": 2, "crc32": f"{zlib.crc32(pcm):08x}"}
        end = {key: meta[key] for key in self.end}
        self.send_json("meta", meta)
        self.chunk(0, pcm[:4096])
        self.chunk(1, pcm[4096:])
        saved = self.send_json("end", end)
        self.assertEqual(saved.duration_ms, 129)
        with wave.open(str(saved.path), "rb") as wav:
            self.assertEqual(wav.getnframes(), 2049)
            self.assertEqual(wav.readframes(2049), pcm)
        self.receiver = AudioAssembler(self.directory.name)
        self.assertTrue(self.send_json("meta", meta).duplicate)

    def test_conflicting_audio_id_does_not_replace_file(self):
        saved = self.transfer()
        before = saved.path.read_bytes()
        changed = {**self.meta, "crc32": "00000000"}
        with self.assertRaises(ProtocolError):
            self.send_json("meta", changed)
        self.assertEqual(saved.path.read_bytes(), before)

    def test_metadata_limits_retained_and_unsafe_device(self):
        with self.assertRaises(ProtocolError):
            self.send_json("meta", {**self.meta, "bytes": 999999999})
        with self.assertRaises(ProtocolError):
            self.send_json("meta", {**self.meta, "samples": 80001, "duration_ms": 5001,
                                    "bytes": 160002, "chunks": 40})
        with self.assertRaises(ProtocolError):
            self.receiver.handle(self.base + "meta", json.dumps(self.meta).encode(), retained=True)
        with self.assertRaises(ProtocolError):
            self.receiver.handle("wasd/v1/../audio/meta", json.dumps(self.meta).encode())

    def test_incomplete_recording_expires(self):
        self.receiver.timeout = 0
        self.send_json("meta", self.meta)
        self.assertEqual(self.receiver.expire(), [("c6-test", self.audio_id)])
        self.assertFalse(self.receiver.pending)


if __name__ == "__main__":
    unittest.main()

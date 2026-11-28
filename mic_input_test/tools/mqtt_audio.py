"""WASD MQTT v1 PCM 분할 수신·중복 처리·CRC 검증입니다. 네트워크 의존성은 없습니다."""

from collections import OrderedDict
from dataclasses import dataclass, field, replace
import json
import os
from pathlib import Path
import re
import struct
import tempfile
import time
import wave
import zlib

ROOT = "wasd/v1"
CHUNK_HEADER = struct.Struct(">4sQI")
MAGIC = b"WAD1"
SAMPLE_RATE = 16000
PCM_BYTES_PER_SAMPLE = 2
MAX_SAMPLES = 80000
CHUNK_BYTES = 4096
DEVICE_PATTERN = re.compile(r"[A-Za-z0-9_-]{1,32}\Z")
ID_PATTERN = re.compile(r"[0-9a-f]{16}\Z")
CRC_PATTERN = re.compile(r"[0-9a-f]{8}\Z")
META_FIELDS = ("v", "audio_id", "format", "sample_rate", "channels", "bits", "samples",
               "duration_ms", "bytes", "chunk_bytes", "chunks", "crc32")


class ProtocolError(ValueError):
    def __init__(self, message, audio_id=None):
        super().__init__(message)
        self.audio_id = audio_id


def parse_topic(topic):
    parts = topic.split("/")
    if len(parts) < 4 or parts[:2] != ["wasd", "v1"] or not DEVICE_PATTERN.fullmatch(parts[2]):
        raise ProtocolError("잘못된 토픽입니다.")
    return parts[2], "/".join(parts[3:])


def parse_json(payload):
    if len(payload) > 4096:
        raise ProtocolError("JSON 메시지가 너무 큽니다.")
    try:
        value = json.loads(payload)
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise ProtocolError("잘못된 JSON입니다.") from error
    if not isinstance(value, dict) or type(value.get("v")) is not int or value["v"] != 1:
        raise ProtocolError("지원하지 않는 메시지 버전입니다.")
    return value


def audio_id_of(value):
    audio_id = value.get("audio_id")
    if not isinstance(audio_id, str) or not ID_PATTERN.fullmatch(audio_id):
        raise ProtocolError("audio_id는 소문자 16진수 16자리여야 합니다.")
    return audio_id


def validate_meta(value):
    audio_id = audio_id_of(value)
    samples = value.get("samples")
    if type(samples) is not int or not 1 <= samples <= MAX_SAMPLES:
        raise ProtocolError("잘못된 음성 메타데이터: samples", audio_id)
    length = samples * PCM_BYTES_PER_SAMPLE
    expected = {"v": 1, "sample_rate": SAMPLE_RATE, "channels": 1,
                "bits": PCM_BYTES_PER_SAMPLE * 8,
                "duration_ms": (samples * 1000 + SAMPLE_RATE - 1) // SAMPLE_RATE,
                "bytes": length, "chunk_bytes": CHUNK_BYTES,
                "chunks": (length + CHUNK_BYTES - 1) // CHUNK_BYTES}
    for key, number in expected.items():
        if type(value.get(key)) is not int or value[key] != number:
            raise ProtocolError(f"잘못된 음성 메타데이터: {key}", audio_id)
    if value.get("format") != "pcm_s16le" or not isinstance(value.get("crc32"), str) or not CRC_PATTERN.fullmatch(value["crc32"]):
        raise ProtocolError("잘못된 PCM 형식 또는 CRC입니다.", audio_id)
    return {key: value[key] for key in META_FIELDS}


@dataclass(frozen=True)
class Recording:
    device: str
    audio_id: str
    path: Path
    duration_ms: int
    duplicate: bool = False


@dataclass
class Pending:
    meta: dict
    pcm: bytearray
    received: bytearray
    updated: float = field(default_factory=time.monotonic)


class AudioAssembler:
    def __init__(self, output_dir, *, timeout=60, max_pending=4):
        self.output_dir = Path(output_dir).resolve()
        self.timeout = timeout
        self.max_pending = max_pending
        self.pending = {}
        self.completed = OrderedDict()

    def expire(self):
        now = time.monotonic()
        stale = [key for key, state in self.pending.items() if now - state.updated >= self.timeout]
        for key in stale:
            del self.pending[key]
        return stale

    def _path(self, device, audio_id):
        return self.output_dir / device / f"{audio_id}.wav"

    @staticmethod
    def _verify_existing(path, meta):
        try:
            with wave.open(str(path), "rb") as wav:
                actual = (wav.getnchannels(), wav.getsampwidth(), wav.getframerate(), wav.getnframes())
                expected = (1, PCM_BYTES_PER_SAMPLE, SAMPLE_RATE, meta["samples"])
                if actual != expected:
                    raise ValueError("WAV 형식 불일치")
                pcm = wav.readframes(meta["samples"])
            if len(pcm) != meta["bytes"] or f"{zlib.crc32(pcm):08x}" != meta["crc32"]:
                raise ValueError("CRC 불일치")
        except (OSError, EOFError, ValueError, wave.Error) as error:
            raise ProtocolError("동일 audio_id의 기존 WAV와 충돌합니다.", meta["audio_id"]) from error

    def _complete(self, device, audio_id, meta, duplicate):
        key = (device, audio_id)
        recording = Recording(device, audio_id, self._path(device, audio_id),
                              meta["duration_ms"], duplicate)
        self.pending.pop(key, None)
        self.completed[key] = (meta, recording)
        self.completed.move_to_end(key)
        while len(self.completed) > 128:
            self.completed.popitem(last=False)
        return recording

    def _save(self, device, state):
        path = self._path(device, state.meta["audio_id"])
        path.parent.mkdir(parents=True, exist_ok=True)
        temporary = None
        duplicate = False
        try:
            with tempfile.NamedTemporaryFile(dir=path.parent, prefix=".audio-", suffix=".part", delete=False) as output:
                temporary = Path(output.name)
                with wave.open(output, "wb") as wav:
                    wav.setparams((1, PCM_BYTES_PER_SAMPLE, SAMPLE_RATE, state.meta["samples"],
                                   "NONE", "not compressed"))
                    wav.writeframes(state.pcm)
                output.flush()
                os.fsync(output.fileno())
            # 완성된 파일만 공개하며, 기존 이름을 덮어쓰지 않습니다.
            try:
                os.link(temporary, path)
            except FileExistsError:
                self._verify_existing(path, state.meta)
                duplicate = True
        finally:
            if temporary is not None:
                temporary.unlink(missing_ok=True)
        return duplicate

    def handle(self, topic, payload, *, retained=False):
        device, suffix = parse_topic(topic)
        if retained:
            raise ProtocolError("음성 메시지는 retain=false여야 합니다.")
        if suffix == "audio/meta":
            meta = validate_meta(parse_json(payload))
            audio_id = meta["audio_id"]
            key = (device, audio_id)
            if key in self.completed:
                old, recording = self.completed[key]
                if old != meta:
                    raise ProtocolError("완료된 audio_id의 메타데이터가 다릅니다.", audio_id)
                return replace(recording, duplicate=True)
            if key in self.pending:
                if self.pending[key].meta != meta:
                    raise ProtocolError("audio_id 메타데이터 충돌입니다.", audio_id)
                self.pending[key].updated = time.monotonic()
                return None
            path = self._path(device, audio_id)
            if path.exists():
                self._verify_existing(path, meta)
                return self._complete(device, audio_id, meta, True)
            if len(self.pending) >= self.max_pending:
                raise ProtocolError("동시 수신 한도에 도달했습니다.", audio_id)
            self.pending[key] = Pending(meta, bytearray(meta["bytes"]), bytearray(meta["chunks"]))
            return None

        if suffix == "audio/chunk":
            if not CHUNK_HEADER.size <= len(payload) <= CHUNK_HEADER.size + CHUNK_BYTES:
                raise ProtocolError("잘못된 오디오 패킷 크기입니다.")
            magic, identifier, index = CHUNK_HEADER.unpack_from(payload)
            audio_id = f"{identifier:016x}"
            if magic != MAGIC:
                raise ProtocolError("오디오 패킷 magic이 다릅니다.", audio_id)
            key = (device, audio_id)
            if key in self.completed:
                return None
            state = self.pending.get(key)
            if state is None:
                return None  # 종료 메시지에서 missing_meta를 응답해 전체 재전송을 유도합니다.
            if index >= state.meta["chunks"]:
                raise ProtocolError("청크 번호가 범위를 벗어났습니다.", audio_id)
            offset = index * CHUNK_BYTES
            data = payload[CHUNK_HEADER.size:]
            expected = min(CHUNK_BYTES, state.meta["bytes"] - offset)
            if len(data) != expected:
                raise ProtocolError("청크 길이가 다릅니다.", audio_id)
            if state.received[index] and state.pcm[offset:offset + expected] != data:
                del self.pending[key]
                raise ProtocolError("동일 청크의 내용이 다릅니다.", audio_id)
            state.pcm[offset:offset + expected] = data
            state.received[index] = 1
            state.updated = time.monotonic()
            return None

        if suffix == "audio/end":
            end = parse_json(payload)
            audio_id = audio_id_of(end)
            key = (device, audio_id)
            if key in self.completed:
                meta, recording = self.completed[key]
                if any(end.get(field) != meta[field] for field in ("bytes", "chunks", "crc32")):
                    raise ProtocolError("종료 메타데이터가 다릅니다.", audio_id)
                return replace(recording, duplicate=True)
            state = self.pending.get(key)
            if state is None:
                raise ProtocolError("missing_meta", audio_id)
            if any(end.get(field) != state.meta[field] for field in ("bytes", "chunks", "crc32")):
                raise ProtocolError("종료 메타데이터가 다릅니다.", audio_id)
            if not all(state.received):
                raise ProtocolError("missing_chunks", audio_id)
            if f"{zlib.crc32(state.pcm):08x}" != state.meta["crc32"]:
                del self.pending[key]
                raise ProtocolError("crc_mismatch", audio_id)
            duplicate = self._save(device, state)
            return self._complete(device, audio_id, state.meta, duplicate)
        raise ProtocolError("지원하지 않는 음성 토픽입니다.")

#!/usr/bin/env python3
"""로컬 MQTT 브로커에서 BOOT 이벤트와 3초 음성을 수신하고 선택적으로 STT합니다."""

import argparse
from collections import OrderedDict
import json
import logging
from pathlib import Path
import queue
import threading
import time

if __package__:
    from .local_stt import DEFAULT_MODEL, DEFAULT_MODEL_CACHE, save_transcript, transcribe_audio
    from .mqtt_audio import AudioAssembler, ProtocolError, ROOT, parse_json, parse_topic
    from .mqtt_common import broker_arguments, new_client, publish_json
else:
    from local_stt import DEFAULT_MODEL, DEFAULT_MODEL_CACHE, save_transcript, transcribe_audio
    from mqtt_audio import AudioAssembler, ProtocolError, ROOT, parse_json, parse_topic
    from mqtt_common import broker_arguments, new_client, publish_json

LOG = logging.getLogger("wasd_server")


class LocalMqttServer:
    def __init__(self, args):
        self.args = args
        self.assembler = AudioAssembler(args.output_dir)
        self.assembler_lock = threading.Lock()
        self.events = OrderedDict()
        self.stt_requested = OrderedDict()
        self.jobs = queue.Queue(maxsize=4)
        self.stop = threading.Event()
        self.client = new_client(args, "wasd-server")
        self.client.on_connect = self.on_connect
        self.client.on_disconnect = self.on_disconnect
        self.client.on_message = self.on_message
        self.worker = threading.Thread(target=self.stt_worker, name="local-stt", daemon=True)

    def on_connect(self, client, userdata, flags, reason_code, properties):
        if reason_code.is_failure:
            LOG.error("브로커 연결 거부: %s", reason_code)
            return
        # ACK나 STT 결과를 다시 받지 않도록 수신 토픽을 명시합니다.
        topics = [(f"{ROOT}/+/status", 1), (f"{ROOT}/+/events/+", 1),
                  (f"{ROOT}/+/audio/meta", 1), (f"{ROOT}/+/audio/chunk", 1),
                  (f"{ROOT}/+/audio/end", 1)]
        client.subscribe(topics)
        LOG.info("MQTT 연결: %s:%d; 토픽 %s/+", self.args.host, self.args.port, ROOT)

    def on_disconnect(self, client, userdata, disconnect_flags, reason_code, properties):
        if not self.stop.is_set():
            LOG.warning("브로커 연결 끊김: %s; 자동 재접속합니다.", reason_code)

    def receipt(self, device, audio_id, *, ok, reason=None):
        message = {"v": 1, "audio_id": audio_id, "status": "ok" if ok else "error"}
        if reason:
            message["reason"] = str(reason)[:200]
        info = publish_json(self.client, f"{ROOT}/{device}/audio/ack", message)
        if info.rc != 0:
            LOG.warning("수신 ACK 발행 대기/실패: device=%s audio_id=%s rc=%s", device, audio_id, info.rc)

    def on_message(self, client, userdata, message):
        device = None
        try:
            device, suffix = parse_topic(message.topic)
            if suffix.startswith("audio/"):
                with self.assembler_lock:
                    recording = self.assembler.handle(message.topic, message.payload, retained=message.retain)
                if recording is not None:
                    # STT의 긴 CPU 작업과 별개로, 검증한 WAV 저장 직후 ACK합니다.
                    self.receipt(device, recording.audio_id, ok=True)
                    if recording.duplicate:
                        LOG.debug("중복 전송 ACK: %s/%s", device, recording.audio_id)
                    else:
                        LOG.info("WAV 저장: %s (3초, CRC 정상)", recording.path)
                    key = (recording.device, recording.audio_id)
                    if self.args.stt and key not in self.stt_requested and not recording.path.with_suffix(".txt").exists():
                        try:
                            self.jobs.put_nowait(recording)
                            self.stt_requested[key] = True
                            while len(self.stt_requested) > 256:
                                self.stt_requested.popitem(last=False)
                        except queue.Full:
                            self.stt_error(recording, "stt_queue_full")
                return

            data = parse_json(message.payload)
            if suffix == "events/button":
                event_id = data.get("event_id")
                if not isinstance(event_id, str) or len(event_id) != 16 or data.get("kind") not in ("short", "long"):
                    raise ProtocolError("잘못된 BOOT 이벤트입니다.")
                key = (device, event_id)
                if key in self.events:
                    return
                self.events[key] = True
                while len(self.events) > 256:
                    self.events.popitem(last=False)
                LOG.info("BOOT [%s] %s: ticks=%s accepted=%s audio_id=%s reason=%s", device,
                         data["kind"], data.get("duration_ticks"), data.get("accepted"),
                         data.get("audio_id"), data.get("reason"))
            elif suffix == "events/vibration":
                LOG.info("VIBRATION_DUMMY [%s] %s", device, json.dumps(data, ensure_ascii=False))
            else:
                LOG.info("%s [%s] %s", suffix, device, json.dumps(data, ensure_ascii=False))
        except ProtocolError as error:
            LOG.warning("메시지 거부 [%s]: %s", message.topic, error)
            if device and error.audio_id:
                self.receipt(device, error.audio_id, ok=False, reason=error)
        except (OSError, ValueError) as error:
            LOG.exception("메시지 처리 실패 [%s]: %s", message.topic, error)

    def stt_error(self, recording, error):
        LOG.error("STT 실패 [%s/%s]: %s; WAV는 유지합니다.", recording.device, recording.audio_id, error)
        publish_json(self.client, f"{ROOT}/{recording.device}/stt/error",
                     {"v": 1, "audio_id": recording.audio_id, "reason": str(error)[:300]})

    def stt_worker(self):
        recognizer = None
        while not self.stop.is_set():
            try:
                recording = self.jobs.get(timeout=0.5)
            except queue.Empty:
                continue
            try:
                if recognizer is None:
                    from faster_whisper import WhisperModel
                    LOG.info("로컬 STT 모델 로딩: %s / cpu / int8", self.args.model)
                    self.args.model_cache.mkdir(parents=True, exist_ok=True)
                    recognizer = WhisperModel(self.args.model, device="cpu", compute_type="int8",
                                              download_root=str(self.args.model_cache),
                                              local_files_only=self.args.offline)
                result = transcribe_audio(
                    recording.path, model=self.args.model, device="cpu", compute_type="int8",
                    language=self.args.language, model_cache=self.args.model_cache,
                    offline=self.args.offline, recognizer=recognizer,
                    notify=lambda line: LOG.info("%s", line),
                )
                text_path = recording.path.with_suffix(".txt")
                save_transcript(text_path, result)
                LOG.info("STT [%s/%s]: %s", recording.device, recording.audio_id,
                         result.text or "(인식된 음성이 없습니다.)")
                LOG.info("TXT 저장: %s", text_path)
                publish_json(self.client, f"{ROOT}/{recording.device}/stt/result",
                             {"v": 1, "audio_id": recording.audio_id, "text": result.text,
                              "language": result.language, "model": self.args.model,
                              "elapsed_ms": round(result.elapsed_seconds * 1000)})
            except Exception as error:
                self.stt_error(recording, error)
            finally:
                self.jobs.task_done()

    def run(self):
        if self.args.stt:
            self.worker.start()
        self.client.connect_async(self.args.host, self.args.port, keepalive=20)
        self.client.loop_start()
        LOG.info("로컬 수신 서버 시작; Ctrl+C로 종료합니다. STT=%s", self.args.stt)
        try:
            while not self.stop.wait(1):
                with self.assembler_lock:
                    expired = self.assembler.expire()
                for device, audio_id in expired:
                    LOG.warning("미완료 음성 수신 시간 초과: %s/%s", device, audio_id)
                    self.receipt(device, audio_id, ok=False, reason="receive_timeout")
        except KeyboardInterrupt:
            LOG.info("서버를 종료합니다.")
        finally:
            self.stop.set()
            self.client.disconnect()
            self.client.loop_stop()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    broker_arguments(parser)
    parser.add_argument("--output-dir", type=Path, default=Path("recordings"))
    parser.add_argument("--stt", action="store_true", help="WAV 저장 후 로컬 faster-whisper를 실행합니다.")
    parser.add_argument("--model", default=DEFAULT_MODEL)
    parser.add_argument("--language", default="ko")
    parser.add_argument("--model-cache", type=Path, default=DEFAULT_MODEL_CACHE)
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    if not 1 <= args.port <= 65535:
        parser.error("포트 범위는 1..65535입니다.")
    args.model_cache = args.model_cache.expanduser().resolve()
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    try:
        LocalMqttServer(args).run()
    except (RuntimeError, OSError) as error:
        LOG.error("서버 시작 실패: %s", error)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

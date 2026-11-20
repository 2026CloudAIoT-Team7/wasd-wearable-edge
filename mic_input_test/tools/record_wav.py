#!/usr/bin/env python3
"""기존 음성 파일 STT 및 이전 시리얼 펌웨어용 수신 도구입니다. MQTT 수신은 mqtt_server.py를 사용합니다."""

import argparse
from array import array
from datetime import datetime
import math
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import wave
import zlib

if __package__:
    from .local_stt import DEFAULT_MODEL, DEFAULT_MODEL_CACHE, TranscriptionError, save_transcript, transcribe_audio
else:
    from local_stt import DEFAULT_MODEL, DEFAULT_MODEL_CACHE, TranscriptionError, save_transcript, transcribe_audio


HEADER = re.compile(rb"MIC_PCM_BEGIN 1 (\d+) (\d+) (\d+) (\d+) ([0-9a-fA-F]{8})")
TRAILER = b"\nMIC_PCM_END\n"
MAX_PCM_BYTES = 2_000_000


class RecordingError(Exception):
    """수신이 불완전하거나 녹음 데이터가 잘못된 경우입니다."""


def parse_header(line):
    match = HEADER.fullmatch(line.strip())
    if match is None:
        raise RecordingError("녹음 헤더 형식이 맞지 않습니다. 펌웨어를 다시 확인해 주세요.")
    rate, channels, bits, length = map(int, match.groups()[:4])
    checksum = int(match.group(5), 16)
    if rate != 16000 or channels != 1 or bits != 16:
        raise RecordingError("지원하는 녹음 형식은 16kHz·모노·16비트 PCM입니다.")
    if not 0 < length <= MAX_PCM_BYTES or length % 2:
        raise RecordingError("녹음 데이터 길이가 올바르지 않습니다.")
    return rate, channels, bits, length, checksum


def read_exact(port, length, deadline):
    data = bytearray()
    while len(data) < length:
        if time.monotonic() >= deadline:
            raise RecordingError(f"수신 시간 초과: {len(data):,}/{length:,}바이트입니다.")
        chunk = port.read(min(4096, length - len(data)))
        if chunk:
            data.extend(chunk)
    return bytes(data)


def receive_pcm(port, header, deadline):
    rate, channels, bits, length, checksum = parse_header(header)
    pcm = read_exact(port, length, deadline)
    trailer = read_exact(port, len(TRAILER), deadline)
    if trailer != TRAILER:
        raise RecordingError("녹음 종료 표시가 일치하지 않습니다. 로그 혼입이나 전송 손실을 확인해 주세요.")
    if zlib.crc32(pcm) != checksum:
        raise RecordingError("CRC가 일치하지 않습니다. 손상된 녹음은 저장하지 않습니다.")
    return rate, channels, bits, pcm


def capture(port, timeout=60.0, notify=print):
    deadline = time.monotonic() + timeout
    next_request = time.monotonic() + 0.5
    accepted = False
    line = bytearray()
    notify("보드에 녹음을 요청합니다. 준비 3초 후 5초 동안 말씀해 주세요.")
    while time.monotonic() < deadline:
        now = time.monotonic()
        if not accepted and now >= next_request:
            port.write(b"REC\n")
            port.flush()
            next_request = now + 1.0
        # 헤더 뒤의 바이너리를 미리 읽지 않도록 줄 끝까지만 읽습니다.
        byte = port.read(1)
        if not byte:
            continue
        if byte != b"\n":
            line.extend(byte)
            if len(line) > 1024:
                line.clear()
            continue

        message = bytes(line).strip()
        line.clear()
        if b"MIC_PCM_ERROR" in message:
            detail = message.decode("utf-8", errors="replace")
            raise RecordingError(f"보드가 녹음 오류를 보고했습니다: {detail}")
        if b"MIC_RECORD_ACCEPT" in message:
            accepted = True
            notify("요청을 받았습니다. 3초 뒤 녹음을 시작합니다.")
        elif b"MIC_RECORD_START" in message:
            accepted = True
            notify("녹음 중입니다. 평소 목소리로 말씀해 주세요. (5초)")
        elif b"MIC_RECORD_SENDING" in message:
            accepted = True
            notify("녹음이 끝났습니다. PC로 전송 중입니다. UART는 약 14초가 걸립니다.")
        elif message.startswith(b"MIC_PCM_BEGIN"):
            return receive_pcm(port, message, deadline)

    raise RecordingError(
        "보드 응답 시간 초과입니다. 새 펌웨어 플래시 여부, 포트, USB 케이블과 "
        "다른 시리얼 모니터의 종료 여부를 확인해 주세요."
    )


def save_wav(path, rate, channels, bits, pcm):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    # 기존 녹음은 덮어쓰지 않습니다. 데이터 검증은 이 함수 호출 전에 끝납니다.
    with path.open("xb") as output:
        with wave.open(output, "wb") as wav:
            wav.setnchannels(channels)
            wav.setsampwidth(bits // 8)
            wav.setframerate(rate)
            wav.writeframes(pcm)


def describe_pcm(pcm):
    samples = array("h")
    samples.frombytes(pcm)
    if sys.byteorder != "little":
        samples.byteswap()
    mean = sum(samples) / len(samples)
    rms = math.sqrt(sum((value - mean) ** 2 for value in samples) / len(samples))
    peak = max(abs(value) for value in samples)
    dbfs = 20 * math.log10(rms / 32768) if rms else -120.0
    near_rail = sum(abs(value) >= 32768 * 0.99 for value in samples)
    return f"RMS={rms:.1f}, dBFS={dbfs:.1f}, peak={peak}, DC={mean:.1f}, 최대 진폭 99% 이상={near_rail}개"


def play_wav(path):
    if sys.platform == "win32":
        import winsound
        winsound.PlaySound(str(path), winsound.SND_FILENAME)
        return
    for player in ("afplay", "aplay", "paplay", "ffplay"):
        executable = shutil.which(player)
        if executable:
            command = [executable, str(path)]
            if player == "ffplay":
                command = [executable, "-nodisp", "-autoexit", "-loglevel", "error", str(path)]
            subprocess.run(command, check=True)
            return
    print("재생 프로그램을 찾지 못했습니다. 저장된 WAV를 오디오 플레이어로 열어 주세요.")


def record_from_serial(args):
    try:
        import serial
        from serial.tools import list_ports
    except ImportError as error:
        raise RecordingError(
            "pyserial이 필요합니다. python -m pip install -r tools/requirements.txt 명령을 실행해 주세요."
        ) from error

    try:
        port_name = args.port
        if port_name is None:
            ports = list(list_ports.comports())
            if len(ports) != 1:
                names = ", ".join(item.device for item in ports) or "없음"
                raise RecordingError(f"포트를 --port로 지정해 주세요. 감지된 포트: {names}")
            port_name = ports[0].device
        path = (args.output or Path("recordings") / datetime.now().strftime("inmp441_%Y%m%d_%H%M%S_%f.wav")).resolve()
        if path.exists():
            raise RecordingError(f"이미 존재하는 파일입니다. 다른 --output 경로를 지정해 주세요: {path}")

        # 보드를 의도적으로 리셋하지 않습니다. 부팅 중이면 명령을 재시도합니다.
        with serial.Serial(port=None, baudrate=args.baud, timeout=0.2, write_timeout=2) as port:
            port.dtr = False
            port.rts = False
            port.port = port_name
            port.open()
            print(f"연결: {port_name} ({args.baud} baud)")
            rate, channels, bits, pcm = capture(port, timeout=args.timeout)
        save_wav(path, rate, channels, bits, pcm)
        seconds = len(pcm) / (rate * channels * bits / 8)
        print(f"저장 완료: {path}\n{rate}Hz / 모노 / {bits}비트 / {seconds:.2f}초 / CRC 정상")
        print(describe_pcm(pcm))
        return path
    except serial.SerialException as error:
        raise RecordingError(f"시리얼 통신에 실패했습니다: {error}") from error


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", help="이전 시리얼 펌웨어 전용입니다. 현재 MQTT 펌웨어는 mqtt_server.py를 사용해 주세요.")
    parser.add_argument("--baud", type=int, default=115200, help="UART 속도입니다. 기본값은 115200입니다.")
    parser.add_argument("--output", type=Path, help="새 WAV 저장 경로입니다. 기본값은 recordings/<시각>.wav입니다.")
    parser.add_argument("--input", type=Path, help="기존 음성 파일을 STT합니다. 보드와 시리얼 연결이 필요하지 않습니다.")
    parser.add_argument("--play", action="store_true", help="PC에서 음성을 재생합니다.")
    parser.add_argument("--timeout", type=float, default=60, help="녹음·시리얼 수신 제한 시간(초)입니다. STT에는 적용하지 않습니다.")
    parser.add_argument("--stt", action="store_true", help="녹음 후 faster-whisper로 텍스트를 출력하고 TXT로 저장합니다.")
    parser.add_argument("--model", default=DEFAULT_MODEL, help=f"Whisper 모델 크기 또는 로컬 모델 경로입니다. 기본값은 {DEFAULT_MODEL}입니다.")
    parser.add_argument("--device", choices=("cpu", "cuda", "auto"), default="cpu", help="STT 실행 장치입니다. 기본값은 cpu입니다.")
    parser.add_argument("--compute-type", help="예: int8, float32, float16, int8_float16입니다. CPU 기본값은 int8입니다.")
    parser.add_argument("--language", default="ko", help="음성 언어입니다. 기본값은 ko, 자동 감지는 auto입니다.")
    parser.add_argument("--text-output", type=Path, help="TXT 경로입니다. 기본값은 음성 파일과 같은 위치·이름입니다.")
    parser.add_argument("--initial-prompt", help="제품명·전문 용어 등 음성에 대한 힌트입니다.")
    parser.add_argument("--no-vad", action="store_true", help="음성 구간 필터를 끕니다. 기본값은 VAD 사용입니다.")
    parser.add_argument("--model-cache", type=Path, default=DEFAULT_MODEL_CACHE, help="모델 저장 폴더입니다. 기본값은 프로젝트의 .cache/faster-whisper입니다.")
    parser.add_argument("--offline", action="store_true", help="캐시된 모델만 사용하며 모델 다운로드를 시도하지 않습니다.")
    args = parser.parse_args()
    if args.timeout <= 0 or args.baud <= 0:
        parser.error("--timeout과 --baud는 0보다 커야 합니다.")
    if args.input and (args.port or args.output):
        parser.error("--input 모드에서는 --port와 --output을 사용하지 않습니다. TXT 경로는 --text-output으로 지정해 주세요.")
    if args.text_output and not (args.stt or args.input):
        parser.error("--text-output은 --stt 또는 --input과 함께 사용해 주세요.")

    path = None
    try:
        if args.input:
            path = args.input.expanduser().resolve()
            if not path.is_file():
                raise RecordingError(f"음성 파일을 찾을 수 없습니다: {path}")
        else:
            path = record_from_serial(args)

        if args.stt or args.input:
            text_path = (args.text_output or path.with_suffix(".txt")).expanduser().resolve()
            if text_path.exists():
                raise TranscriptionError(f"TXT 파일이 이미 존재합니다. --text-output으로 다른 이름을 지정해 주세요: {text_path}")
            transcript = transcribe_audio(
                path, model=args.model, device=args.device, compute_type=args.compute_type,
                language=args.language, vad_filter=not args.no_vad,
                initial_prompt=args.initial_prompt, model_cache=args.model_cache, offline=args.offline,
            )
            save_transcript(text_path, transcript)
            print(f"\n인식 결과 ({transcript.language}):\n{transcript.text or '(인식된 음성이 없습니다.)'}")
            print(f"TXT 저장 완료: {text_path}\n모델 로딩·STT 소요 시간: {transcript.elapsed_seconds:.2f}초")

        if args.play:
            try:
                play_wav(path)
            except (OSError, subprocess.SubprocessError, RuntimeError) as error:
                print(f"음성 파일은 저장되어 있지만 재생하지 못했습니다: {error}", file=sys.stderr)
        return 0
    except (RecordingError, TranscriptionError, OSError) as error:
        print(f"오류: {error}", file=sys.stderr)
        if path is not None and path.is_file():
            print(f"음성 파일은 유지됩니다: {path}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("\n녹음 또는 STT를 취소했습니다.", file=sys.stderr)
        return 130


if __name__ == "__main__":
    raise SystemExit(main())

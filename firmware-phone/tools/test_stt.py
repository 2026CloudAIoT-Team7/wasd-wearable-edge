#!/usr/bin/env python3
"""기존 WAV를 gpt-transcribe로 테스트합니다. 입력을 생략하면 최신 녹음을 선택합니다."""

import argparse
from datetime import datetime
import math
from pathlib import Path
import wave

if __package__:
    from .openai_stt import (
        DEFAULT_MODEL, DEFAULT_TIMEOUT, TranscriptionError,
        create_client, save_transcript, transcribe_audio,
    )
else:
    from openai_stt import (
        DEFAULT_MODEL, DEFAULT_TIMEOUT, TranscriptionError,
        create_client, save_transcript, transcribe_audio,
    )


RECORDINGS_DIR = Path(__file__).resolve().parents[1] / "recordings"


def latest_recording():
    files = (path for path in RECORDINGS_DIR.rglob("*")
             if path.is_file() and path.suffix.lower() == ".wav")
    path = max(files, key=lambda item: (item.stat().st_mtime_ns, str(item)), default=None)
    if path is None:
        raise TranscriptionError(
            f"녹음된 WAV가 없습니다: {RECORDINGS_DIR}. --input으로 파일을 지정해 주세요."
        )
    return path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", type=Path, help="기존 WAV 경로입니다. 생략하면 recordings의 최신 WAV를 사용합니다.")
    parser.add_argument("--text-output", type=Path, help="결과 TXT 경로입니다. 기존 파일은 덮어쓰지 않습니다.")
    parser.add_argument("--language", default="ko", help="언어 힌트입니다. 자동 감지는 auto입니다.")
    parser.add_argument("--prompt", help="제품명이나 전문 용어 등의 전사 힌트입니다.")
    parser.add_argument("--api-timeout", type=float, default=DEFAULT_TIMEOUT, help="API 응답 제한 시간(초)입니다.")
    args = parser.parse_args()
    if not math.isfinite(args.api_timeout) or args.api_timeout <= 0:
        parser.error("--api-timeout은 0보다 큰 유한한 값이어야 합니다.")

    try:
        path = args.input.expanduser().resolve() if args.input else latest_recording()
        if not path.is_file():
            raise TranscriptionError(f"음성 파일을 찾을 수 없습니다: {path}")
        with wave.open(str(path), "rb") as audio:
            frames, rate = audio.getnframes(), audio.getframerate()
            if not frames or not rate:
                raise TranscriptionError("비어 있는 WAV는 전사할 수 없습니다.")
            description = f"{rate}Hz / {audio.getnchannels()}채널 / {frames / rate:.2f}초"

        stamp = datetime.now().strftime("%Y%m%d_%H%M%S_%f")
        output = (args.text_output.expanduser().resolve() if args.text_output else
                  RECORDINGS_DIR / "stt_tests" / f"{path.stem}_{stamp}.txt")
        if output.exists():
            raise TranscriptionError("결과 TXT가 이미 있습니다. --text-output으로 다른 경로를 지정해 주세요.")
        output.parent.mkdir(parents=True, exist_ok=True)

        print(f"테스트 파일: {path}", flush=True)
        print(f"{description}\nOpenAI STT 요청: {DEFAULT_MODEL}", flush=True)
        with create_client(timeout=args.api_timeout) as client:
            result = transcribe_audio(path, client=client, language=args.language, prompt=args.prompt)
        save_transcript(output, result)
        print(f"인식 결과: {result.text or '(인식된 음성이 없습니다.)'}")
        print(f"감지 언어: {result.language or '미확인'} / 소요 시간: {result.elapsed_seconds:.2f}초")
        print(f"TXT 저장: {output}")
    except (TranscriptionError, OSError, wave.Error, EOFError) as error:
        print(f"STT 테스트 실패: {error}")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

#!/usr/bin/env python3
"""OpenAI gpt-transcribe로 저장된 음성을 전사합니다. 키는 PC 환경 변수로 받습니다."""

import argparse
import math
import os
from pathlib import Path
import time

if __package__:
    from .local_stt import Transcript, TranscriptionError, save_transcript
else:
    from local_stt import Transcript, TranscriptionError, save_transcript


DEFAULT_MODEL = "gpt-transcribe"
DEFAULT_TIMEOUT = 30.0
ENV_PATH = Path(__file__).resolve().parents[1] / ".env"


def create_client(*, timeout=DEFAULT_TIMEOUT):
    if not math.isfinite(timeout) or timeout <= 0:
        raise TranscriptionError("API 제한 시간은 0보다 큰 유한한 값이어야 합니다.")
    try:
        from dotenv import load_dotenv
        from openai import OpenAI
    except ImportError as error:
        raise TranscriptionError(
            "OpenAI SDK와 python-dotenv가 필요합니다. "
            "python -m pip install -r tools/requirements-openai.txt를 실행해 주세요."
        ) from error
    # 실행 위치에 상관없이 이 프로젝트의 .env만 읽고, 이미 설정한 환경 변수를 우선합니다.
    load_dotenv(ENV_PATH, override=False, interpolate=False)
    api_key = os.environ.get("OPENAI_API_KEY", "").strip()
    if not api_key:
        raise TranscriptionError("PC 환경 변수 또는 프로젝트 .env에 OPENAI_API_KEY를 설정해 주세요.")
    # 네트워크 오류 후 자동으로 같은 유료 요청을 반복하지 않습니다.
    return OpenAI(api_key=api_key, base_url="https://api.openai.com/v1",
                  timeout=timeout, max_retries=0)


def transcribe_audio(path, *, client, model=DEFAULT_MODEL, language="ko", prompt=None):
    """완성된 WAV를 업로드합니다. language=auto이면 언어 힌트를 생략합니다."""
    path = Path(path).expanduser().resolve()
    if not path.is_file():
        raise TranscriptionError(f"음성 파일을 찾을 수 없습니다: {path}")
    from openai import APIConnectionError, APIStatusError, APITimeoutError

    request = {"model": model}
    if language != "auto":
        # gpt-transcribe에는 단수 language 대신 복수 languages를 사용합니다.
        request["extra_body"] = {"languages": [language]}
    if prompt:
        request["prompt"] = prompt
    start = time.monotonic()
    try:
        with path.open("rb") as audio:
            response = client.audio.transcriptions.create(file=audio, **request)
    except APITimeoutError as error:
        raise TranscriptionError("OpenAI STT 응답 시간이 초과되었습니다. WAV를 다시 처리해 주세요.") from error
    except APIConnectionError as error:
        raise TranscriptionError("OpenAI STT에 연결하지 못했습니다. PC의 인터넷 연결을 확인해 주세요.") from error
    except APIStatusError as error:
        hints = {
            400: "요청 형식과 언어 힌트를 확인해 주세요.",
            401: "OPENAI_API_KEY를 확인해 주세요.",
            403: "API 프로젝트의 모델 접근 권한을 확인해 주세요.",
            404: "모델 이름과 프로젝트의 모델 접근 권한을 확인해 주세요.",
            429: "API 사용 한도와 결제 잔액을 확인한 뒤 다시 시도해 주세요.",
        }
        hint = hints.get(error.status_code, "잠시 후 저장된 WAV로 다시 시도해 주세요.")
        # SDK의 원문 오류 응답을 MQTT나 로그에 노출하지 않습니다.
        raise TranscriptionError(f"OpenAI STT HTTP {error.status_code}: {hint}") from error

    data = response.model_dump()
    text = data.get("text")
    if not isinstance(text, str):
        raise TranscriptionError("OpenAI STT 응답에 text 문자열이 없습니다.")
    languages = data.get("languages") or []
    detected = next((item["code"] for item in languages
                     if isinstance(item, dict) and isinstance(item.get("code"), str)), "")
    return Transcript(text=text.strip(), language=detected,
                      elapsed_seconds=time.monotonic() - start)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", type=Path, required=True, help="전사할 음성 파일입니다.")
    parser.add_argument("--text-output", type=Path, help="TXT 경로입니다. 기본값은 음성과 같은 이름입니다.")
    parser.add_argument("--model", default=DEFAULT_MODEL, help="gpt-transcribe 모델 또는 해당 스냅샷 ID입니다.")
    parser.add_argument("--language", default="ko", help="언어 힌트입니다. 자동 감지는 auto입니다.")
    parser.add_argument("--prompt", help="음성에 등장하는 용어 등의 전사 힌트입니다.")
    parser.add_argument("--api-timeout", type=float, default=DEFAULT_TIMEOUT, help="API 응답 제한 시간(초)입니다.")
    args = parser.parse_args()
    path = args.input.expanduser().resolve()
    output = args.text_output.expanduser().resolve() if args.text_output else path.with_suffix(".txt")
    if not path.is_file():
        parser.error(f"음성 파일을 찾을 수 없습니다: {path}")
    if output.exists():
        parser.error("TXT가 이미 있습니다. --text-output으로 다른 경로를 지정해 주세요.")
    try:
        with create_client(timeout=args.api_timeout) as client:
            result = transcribe_audio(path, client=client, model=args.model,
                                      language=args.language, prompt=args.prompt)
        save_transcript(output, result)
        print(result.text or "(인식된 음성이 없습니다.)")
        print(f"TXT 저장: {output}")
    except (TranscriptionError, OSError) as error:
        print(f"STT 실패: {error}")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

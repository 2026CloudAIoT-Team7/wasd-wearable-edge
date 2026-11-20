"""faster-whisper를 사용하는 PC용 로컬 음성 인식입니다."""

from dataclasses import dataclass
from pathlib import Path
import time


DEFAULT_MODEL = "large-v3"
DEFAULT_MODEL_CACHE = Path(__file__).resolve().parents[1] / ".cache" / "faster-whisper"


class TranscriptionError(Exception):
    """모델 로딩이나 음성 인식이 실패한 경우입니다."""


@dataclass(frozen=True)
class Transcript:
    text: str
    language: str
    elapsed_seconds: float


def transcribe_audio(path, *, model=DEFAULT_MODEL, device="cpu", compute_type=None,
                     language="ko", vad_filter=True, initial_prompt=None,
                     model_cache=DEFAULT_MODEL_CACHE, offline=False, notify=print,
                     recognizer=None):
    """로컬에서 전사합니다. 모델이 없으면 최초 실행 시 가중치를 다운로드합니다."""
    path = Path(path).resolve()
    if not path.is_file():
        raise TranscriptionError(f"음성 파일을 찾을 수 없습니다: {path}")
    if model.endswith(".en") and language not in ("en", "auto"):
        raise TranscriptionError("한국어 인식에는 .en이 붙지 않은 다국어 모델을 사용해 주세요.")
    try:
        from faster_whisper import WhisperModel
    except ImportError as error:
        raise TranscriptionError(
            "faster-whisper 또는 필수 라이브러리가 없습니다. STT 환경에서 "
            "python -m pip install -r tools/requirements-stt.txt 명령을 실행해 주세요."
        ) from error

    compute_type = compute_type or ("float16" if device == "cuda" else "int8")
    cache = Path(model_cache).expanduser().resolve()
    notify(f"STT {'모델 로딩' if recognizer is None else '실행'}: {model} / {device} / {compute_type}")
    if recognizer is None and not offline:
        notify("최초 실행 시 모델을 다운로드합니다. 음성 인식은 PC에서 실행합니다.")
    start = time.monotonic()
    try:
        cache.mkdir(parents=True, exist_ok=True)
        if recognizer is None:
            recognizer = WhisperModel(
                model, device=device, compute_type=compute_type,
                download_root=str(cache), local_files_only=offline,
            )
        segments, info = recognizer.transcribe(
            str(path), language=None if language == "auto" else language,
            task="transcribe", beam_size=5, vad_filter=vad_filter,
            condition_on_previous_text=False, initial_prompt=initial_prompt,
        )
        # segments는 generator이므로 끝까지 순회해야 실제 추론이 완료됩니다.
        text = " ".join(segment.text.strip() for segment in segments if segment.text.strip())
        return Transcript(text=text, language=info.language,
                          elapsed_seconds=time.monotonic() - start)
    except Exception as error:
        hint = ""
        if offline:
            hint = " 캐시에 모델이 없으면 --offline을 빼고 한 번 다운로드해 주세요."
        elif device in ("cuda", "auto"):
            hint = " CUDA 라이브러리를 확인하시거나 --device cpu --compute-type int8로 실행해 주세요."
        raise TranscriptionError(f"로컬 STT 실행에 실패했습니다: {error}.{hint}") from error


def save_transcript(path, transcript):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("x", encoding="utf-8") as output:
        output.write(transcript.text + "\n" if transcript.text else "")

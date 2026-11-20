from contextlib import redirect_stderr, redirect_stdout
import io
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools import local_stt, record_wav


class LocalSttTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.audio = Path(self.directory.name) / "voice.wav"
        self.audio.write_bytes(b"audio fixture")
        self.cache = Path(self.directory.name) / "models"

    def transcribe_with(self, factory, **options):
        with patch.dict(sys.modules, {"faster_whisper": SimpleNamespace(WhisperModel=factory)}):
            return local_stt.transcribe_audio(
                self.audio, model_cache=self.cache, notify=lambda _: None, **options)

    def test_korean_defaults_and_lazy_segments_are_consumed(self):
        visited = []
        def segments():
            for text in (" 안녕하세요. ", " ", " 마이크 테스트입니다. "):
                visited.append(text)
                yield SimpleNamespace(text=text)
        recognizer = Mock()
        recognizer.transcribe.return_value = (segments(), SimpleNamespace(language="ko"))
        factory = Mock(return_value=recognizer)
        transcript = self.transcribe_with(factory)
        self.assertEqual(len(visited), 3)
        self.assertEqual(transcript.text, "안녕하세요. 마이크 테스트입니다.")
        self.assertEqual(transcript.language, "ko")
        # factory.assert_called_once_with("large-v3", device="cpu", compute_type="int8", download_root=str(self.cache), local_files_only=False)
        factory.assert_called_once_with("turbo", device="cpu", compute_type="int8", download_root=str(self.cache), local_files_only=False)
        self.assertEqual(recognizer.transcribe.call_args.kwargs["language"], "ko")
        self.assertTrue(recognizer.transcribe.call_args.kwargs["vad_filter"])
        target = self.audio.with_suffix(".txt")
        local_stt.save_transcript(target, transcript)
        self.assertEqual(target.read_text(encoding="utf-8"), transcript.text + "\n")
        with self.assertRaises(FileExistsError):
            local_stt.save_transcript(target, transcript)

    def test_device_language_offline_and_vad_options(self):
        recognizer = Mock()
        recognizer.transcribe.return_value = (iter([]), SimpleNamespace(language="en"))
        factory = Mock(return_value=recognizer)
        self.transcribe_with(factory, device="cuda", language="auto", offline=True,
                             vad_filter=False, initial_prompt="ESP32")
        self.assertEqual(factory.call_args.kwargs["compute_type"], "float16")
        self.assertTrue(factory.call_args.kwargs["local_files_only"])
        kwargs = recognizer.transcribe.call_args.kwargs
        self.assertIsNone(kwargs["language"])
        self.assertFalse(kwargs["vad_filter"])
        self.assertEqual(kwargs["initial_prompt"], "ESP32")

    def test_silence_produces_empty_transcript(self):
        recognizer = Mock()
        recognizer.transcribe.return_value = (iter([]), SimpleNamespace(language="ko"))
        transcript = self.transcribe_with(Mock(return_value=recognizer))
        target = self.audio.with_suffix(".txt")
        local_stt.save_transcript(target, transcript)
        self.assertEqual(target.read_bytes(), b"")

    def test_error_during_generator_iteration_is_reported(self):
        def broken_segments():
            yield SimpleNamespace(text="일부 결과")
            raise RuntimeError("decoder failed")
        recognizer = Mock()
        recognizer.transcribe.return_value = (broken_segments(), SimpleNamespace(language="ko"))
        with self.assertRaisesRegex(local_stt.TranscriptionError, "decoder failed"):
            self.transcribe_with(Mock(return_value=recognizer))
        self.assertFalse(self.audio.with_suffix(".txt").exists())

    def test_korean_rejects_english_only_model_before_download(self):
        factory = Mock()
        with self.assertRaisesRegex(local_stt.TranscriptionError, "다국어"):
            self.transcribe_with(factory, model="small.en")
        factory.assert_not_called()

    def test_existing_file_cli_does_not_open_serial(self):
        transcript = local_stt.Transcript("테스트 결과입니다.", "ko", 0.1)
        arguments = ["record_wav.py", "--input", str(self.audio), "--offline"]
        with patch.object(sys, "argv", arguments), \
                patch.object(record_wav, "record_from_serial") as recording, \
                patch.object(record_wav, "transcribe_audio", return_value=transcript) as transcribe, \
                patch.dict(sys.modules, {"serial": None}), redirect_stdout(io.StringIO()):
            self.assertEqual(record_wav.main(), 0)
        recording.assert_not_called()
        self.assertTrue(transcribe.call_args.kwargs["offline"])
        self.assertEqual(self.audio.with_suffix(".txt").read_text(encoding="utf-8"), "테스트 결과입니다.\n")

    def test_stt_failure_preserves_recorded_wav(self):
        original = self.audio.read_bytes()
        errors = io.StringIO()
        with patch.object(sys, "argv", ["record_wav.py", "--stt"]), \
                patch.object(record_wav, "record_from_serial", return_value=self.audio), \
                patch.object(record_wav, "transcribe_audio", side_effect=local_stt.TranscriptionError("model unavailable")), \
                redirect_stderr(errors):
            self.assertEqual(record_wav.main(), 1)
        self.assertEqual(self.audio.read_bytes(), original)
        self.assertFalse(self.audio.with_suffix(".txt").exists())
        self.assertIn("음성 파일은 유지됩니다", errors.getvalue())

    def test_existing_txt_is_not_replaced_or_retranscribed(self):
        target = self.audio.with_suffix(".txt")
        target.write_text("기존 결과", encoding="utf-8")
        with patch.object(sys, "argv", ["record_wav.py", "--input", str(self.audio)]), \
                patch.object(record_wav, "transcribe_audio") as transcribe, redirect_stderr(io.StringIO()):
            self.assertEqual(record_wav.main(), 1)
        transcribe.assert_not_called()
        self.assertEqual(target.read_text(encoding="utf-8"), "기존 결과")


if __name__ == "__main__":
    unittest.main()

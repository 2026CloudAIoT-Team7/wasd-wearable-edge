import asyncio
import os
import tempfile
import edge_tts

# 1. 미리 지정할 텍스트 목록
PRESET_TEXTS = [
    "안녕하세요. 클라우드AIot 수업의 wasd 팀입니다.",
    "아샷추 맛있네요.",
    "집에 가겠습니다.",
    "안녕히계세요.",
]

# 여성 성우 지정 (한국어: 선희)
VOICE = "ko-KR-SunHiNeural"


async def speak_text(text: str):
    """텍스트를 음성으로 변환해 macOS 내장 afplay로 재생 후 임시 파일을 즉시 삭제합니다."""
    communicate = edge_tts.Communicate(text, VOICE)

    with tempfile.NamedTemporaryFile(delete=False, suffix=".mp3") as tmp_file:
        temp_path = tmp_file.name

    try:
        await communicate.save(temp_path)

        # macOS 기본 오디오 재생기(afplay) 비동기 실행
        # 리눅스/라즈베리파이 등에서 실행하는 경우, afplay 부분을 mpg123/ffplay로 변경
        # process = await asyncio.create_subprocess_exec("afplay", temp_path)
        # process = await asyncio.create_subprocess_exec("mpg123", temp_path)
        process = await asyncio.create_subprocess_exec("play-audio", temp_path)
        await process.wait()

    finally:
        # 재생 완료 후 임시 파일 즉시 삭제
        if os.path.exists(temp_path):
            os.remove(temp_path)


async def main():
    while True:
        print("\n=== 출력할 텍스트를 선택하세요 ===")
        for idx, text in enumerate(PRESET_TEXTS, start=1):
            print(f"{idx}. {text}")
        print("0. 종료")

        # choice = input("\n번호 입력: ").strip()
        choice = "1".strip()

        if choice == "0":
            print("프로그램을 종료합니다.")
            # break

        if choice.isdigit() and 1 <= int(choice) <= len(PRESET_TEXTS):
            selected_text = PRESET_TEXTS[int(choice) - 1]
            print(f"▶ 재생 중: {selected_text}")
            await speak_text(selected_text)
        else:
            print("❌ 잘못된 번호입니다. 다시 입력해 주세요.")
        break


# if name == "main":
asyncio.run(main())
# WASD Android 앱

Android Studio에서 이 폴더를 열고 목적에 맞는 실행 구성을 선택하세요.

| 실행 구성 | 휴대폰 앱 | 용도 |
|---|---|---|
| `app` | WASD 분석 | [예제·사진·ESP32 영상으로 객체 검출 및 추적 테스트](app/README.md) |
| `record` | WASD Record | ESP32 영상 미리보기와 MP4 녹화 |
| `sensors` | WASD 센서 | 휴대폰 GPS와 나침반 확인 |

## WASD Record · 영상 녹화

Freenove ESP32-S3 + OV2640에서 보내는 VGA 640×480 JPEG 영상을 Wi-Fi UDP로 수신합니다.
C++ 수신 → Kotlin 미리보기 → H.264 MP4 녹화 순서로 동작합니다. Android 10(API 29) 이상을 지원합니다.

## 실행

1. Android Studio에서 이 `android` 폴더를 열고 Gradle Sync를 완료하세요.
2. 휴대폰의 개발자 옵션에서 USB 디버깅을 켜고 USB로 연결하세요. 휴대폰의 디버깅 허용 창을 승인하세요.
3. Android Studio 상단에서 실행 구성 `record`와 휴대폰을 선택하고 Run(▶)을 누르세요.
4. 휴대폰과 ESP32를 같은 공유기에 연결하세요. ESP32는 2.4GHz Wi-Fi를 사용합니다.
5. ESP-IDF 터미널의 `glasses` 폴더에서 `idf.py menuconfig`를 실행하고
   **WASD Camera Configuration** 메뉴를 여세요. `Wi-Fi SSID`, `Wi-Fi password`를 설정하고,
   `Receiver IPv4 address`에 앱 상단의 휴대폰 IPv4 주소를 입력하세요.
   `Receiver UDP port`는 앱에 맞게 `5000`으로 두고 저장한 뒤 ESP32를 다시 빌드·플래시하세요.
6. 앱에서 **수신 시작**을 누르세요. 로컬 네트워크 권한 창이 나오면 허용하세요.
7. 영상이 표시되면 **녹화 시작 → 녹화 중지**를 누르세요. 파일은 **Movies/WasdViewer**에 저장됩니다.
   갤러리 또는 앱의 **영상 열기**로 확인하실 수 있습니다.

공유기의 게스트 네트워크/클라이언트 격리 기능이 켜져 있으면 기기 간 UDP가 차단될 수 있습니다.
휴대폰 IP가 바뀌면 위 `menuconfig`의 수신 주소를 갱신하고 다시 빌드·플래시해야 합니다.
Wi-Fi 접속 정보는 Git에서 제외되는 `glasses/sdkconfig`에 저장됩니다.
공유기 DHCP 주소 예약을 사용하면 편리합니다.
플레이스토어 등록은 필요하지 않습니다. USB는 설치·디버깅에만 사용하며 영상은 Wi-Fi로 받습니다.

## 동작 범위

- 포트: UDP 5000, 프로토콜: `glasses/main/stream_protocol.h`의 CAM2입니다.
- 화면을 켜 둔 상태에서 사용합니다. 앱을 벗어나거나 화면을 끄면 수신을 중지하고 녹화를 마무리합니다.
- 음성 없이 640×480 H.264 MP4, 비트레이트 2Mbps로 저장합니다.
- 30FPS는 인코더 설정값입니다. 실제 FPS는 ESP32·Wi-Fi·휴대폰 성능에 따라 달라집니다.
  화면에는 디코딩 FPS가 표시됩니다. UDP 누락 프레임을 복원하지 않습니다.
- 촬영 시각을 MP4 타임스탬프로 사용하므로 중간 프레임이 빠져도 영상 시간이 압축되지 않습니다.
- 2초간 새 촬영 시각의 패킷이 없다가 다시 수신되면 새 세션으로 처리하고 기존 녹화를 끝냅니다.
  카메라 재부팅/재연결 뒤에는 녹화 버튼을 다시 눌러 주세요.
- 수신 조각은 최대 4개 프레임·200ms까지만 보관합니다. 미리보기·분석 대기열은 최신 프레임만 유지합니다.
- Android 17 이상에서는 로컬 네트워크 런타임 권한을 요청합니다.
  앱이 직접 만든 영상만 저장하므로 전체 갤러리 접근이나 휴대폰 카메라·마이크 권한은 요청하지 않습니다.
  [로컬 네트워크 권한](https://developer.android.com/privacy-and-security/local-network-permission),
  [MediaStore 저장](https://developer.android.com/training/data-storage/shared/media) 문서를 따릅니다.

## 나중에 Python 분석 연결

`FrameAnalyzer.analyze(frame)`에 완성된 JPEG(`frame.jpeg`), 프레임 번호, ESP32 촬영 시각, 세션이 전달됩니다.
`StreamController(applicationContext, this, analyzer = ...)`로 구현체를 주입하세요.
별도 작업 스레드에서 처리하며 분석이 느리면 대기 중인 이전 프레임을 최신 프레임으로 교체합니다.
JPEG 배열은 읽기 전용으로 취급하세요. 분석 함수는 제한된 시간 내에 반환해야 합니다.

현재 Python 런타임이나 AI 모델은 포함하지 않았습니다. 사용할 모델이 정해지면 Chaquopy 등의
Android Python 런타임을 추가하고 이 인터페이스에서 호출하실 수 있습니다.

## 빌드·검증

Android Studio SDK Manager에서 SDK 37, NDK 28.2.13676358, CMake 3.22.1을 설치하세요.
Gradle JVM은 Android Studio에 포함된 JBR 25를 사용합니다.

```bash
./gradlew :record:assembleDebug :record:testDebugUnitTest :record:lintDebug
```

APK는 `record/build/outputs/apk/debug/record-debug.apk`에 생성됩니다.
실제 기기가 연결되면 `./gradlew :record:connectedDebugAndroidTest`로 인코딩·저장 검증을 실행할 수 있습니다.

C++ 재조립 코드는 Android 기기 없이도 검사할 수 있습니다.

```bash
cmake -S camudp/src/main/cpp -B /tmp/wasd-receiver-test
cmake --build /tmp/wasd-receiver-test
ctest --test-dir /tmp/wasd-receiver-test --output-on-failure
```

2026-11-19 검증: Debug APK 빌드, lint 오류 0개, 분석 대기열 단위 테스트,
C++ 재조립/실제 JNI UDP 루프백 테스트를 통과했습니다. Android 17 에뮬레이터에서
MP4 저장·촬영 간격·영상 상하 방향·빈 녹화 삭제·잘못된 시각 처리도 통과했습니다.
합성 VGA JPEG를 UDP로 보내 앱 미리보기와 녹화 버튼을 통한 파일 생성까지 확인했습니다.
실제 ESP32와 휴대폰 사이의 Wi-Fi 연결 및 FPS는 아직 측정하지 않았습니다.

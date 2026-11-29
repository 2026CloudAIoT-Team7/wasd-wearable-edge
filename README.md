# WASD 웨어러블 보행 보조

ESP32-S3 안경 카메라와 Android 휴대폰을 연결해 보행 중 객체를 추적하고 위험도 경고를 전달합니다. WASD 분석 앱은 실시간 영상과 저장된 MP4를 분석하며, 음성으로 목적지를 검색하고 보행 경로를 안내하는 기능도 제공합니다.

## 저장소 구성

| 경로 | 역할 |
| --- | --- |
| [`android/app`](android/app/README.md) | WASD 분석. YOLO26n 객체 검출·추적, 위험도 TTS와 진동, 음성 목적지 선택 및 경로 안내 |
| [`android/record`](android/record/) | WASD Record. 안경 카메라 영상 미리보기와 H.264 MP4 녹화 |
| [`android/sensors`](android/sensors/) | WASD 센서. 휴대폰 GPS와 방위 표시, 위치 전송 시험 |
| [`android/camudp`](android/camudp/) | Android 앱에서 사용하는 CAM2 UDP 프레임 재조립 모듈 |
| [`glasses`](glasses/README.md) | Freenove ESP32-S3 한 대에서 OV2640 영상 송신, BOOT 버튼 녹음, PWM 진동 출력 |
| [`firmware-phone`](firmware-phone/) | ESP32-C6 BOOT 버튼·INMP441 마이크·PWM 진동 시험 펌웨어와 PC MQTT 도구 |

통합 안경은 S3의 카메라 영상과 버튼 녹음을 같은 휴대폰으로 보내고, 휴대폰 내장 브로커로 진동 명령을 받습니다. 앱의 **C6 연결 키**, **C6 온라인** 표시는 이 구성에서 S3를 가리킵니다. `firmware-phone`에는 별도 ESP32-C6를 PC MQTT v1에 연결하는 시험 코드가 있습니다. [C6 시험 프로토콜](firmware-phone/PROTOCOL.md)

## Android 앱 빌드

Android 10(API 29) 이상을 대상으로 합니다. Android Studio의 JBR 25, SDK 37, NDK `28.2.13676358`, CMake `3.22.1`을 사용합니다. 분석 앱 빌드에는 Python 3.12와 `object-detected-info` 저장소가 필요합니다.

```bash
git clone -b develop https://github.com/TEMP-CLOUDAIOT/wasd.EM_Device.git
git clone https://github.com/TEMP-CLOUDAIOT/object-detected-info.git
git -C object-detected-info checkout --detach 122f83a
cd wasd.EM_Device/android
./gradlew :app:testDebugUnitTest :app:assembleDebug :record:assembleDebug :sensors:assembleDebug
```

`android/`를 Android Studio로 열면 `app`, `record`, `sensors` 실행 구성을 선택할 수 있습니다. 분석 앱 APK는 `android/app/build/outputs/apk/debug/app-debug.apk`에 생성됩니다. Python 저장소를 다른 위치에 두었다면 `-PobjectDetectedInfoDir=/절대경로/object-detected-info`를 사용하세요. [Android 실행 안내](android/README.md)

## 영상 수신 및 분석

- **녹화 영상**을 먼저 확인하려면 WASD 분석 앱의 **영상 테스트**에서 MP4를 여세요. 검출 결과와 위험도 경고를 확인할 수 있습니다. WASD Record에서 촬영한 영상은 `Movies/WasdViewer`에 저장됩니다.
- **실시간 영상**을 받으려면 ESP32-S3와 휴대폰을 같은 Wi-Fi에 연결하세요. ESP-IDF 5.5 환경에서 `glasses/`의 `main/Kconfig.projbuild.example`을 `main/Kconfig.projbuild`로 복사하고, `idf.py menuconfig`에서 2.4 GHz Wi-Fi와 휴대폰 IPv4를 설정하세요. 수신 포트는 UDP `5000`입니다.
- 카메라 펌웨어를 플래시한 뒤 WASD 분석의 **UDP 수신** 또는 WASD Record의 **수신 시작**을 선택하세요. Android에서 로컬 네트워크 권한을 요청하면 허용해 주세요. [카메라 빌드·패킷 규격](glasses/README.md)

## 음성 목적지와 경고

WASD 분석의 **음성 목적지 → 연결 설정**에서 S3와 동일한 C6 연결 키, OpenAI API 키, 목적지 API 기본 주소를 입력하세요. **진동 MQTT 설정 → 휴대폰 브로커**의 장치 ID도 S3 설정과 맞추세요. 녹음과 진동은 하나의 TLS-PSK MQTT `8883` 연결로 주고받습니다. [S3 배선·빌드·시험](glasses/README.md)

1. S3의 BOOT를 누른 채 목적지를 말하고 놓으세요. 휴대폰이 녹음을 전사하고 `GET /destination/search`에서 최대 3개 후보를 받아 읽습니다.
2. BOOT를 다시 누른 채 **“2번”**처럼 후보 번호를 말하세요. **“다시”**라고 말하면 목적지를 새로 입력할 수 있고, **“다시 읽어 주세요”**라고 말하면 후보를 다시 들을 수 있습니다.
3. 후보를 확정하면 현재 위치와 목적지 좌표를 `POST /route`로 보내 경로를 생성합니다. RabbitMQ STOMP를 설정하면 앱 화면을 열어 둔 동안 `/queue/location`으로 위치를 보내고 `/topic/location`에서 다음 안내를 받습니다. 도착하거나 **안내 종료**를 누르면 위치 전송을 멈춥니다. [STOMP 연결 설정](android/app/README.md#rabbitmq-stomp-위치-갱신)

위험도 경고는 휴대폰 TTS와 진동으로 전달되며, 연결된 S3에도 진동 명령을 보냅니다. 갤럭시에서는 **TTS 설정 → 삼성 TTS**에서 안내 음성을 바꿀 수 있습니다. Wi-Fi 정보와 연결 키는 각 장치의 로컬 설정에 보관하세요. [분석 앱 설정](android/app/README.md)

## 시험 도구

[`camera_udp_test`](camera_udp_test/README.md)는 PC 카메라 수신 시험에 사용합니다. [`firmware-phone/tools`](firmware-phone/tools/)에는 PC MQTT 녹음 수신, 진동 제어, 저장된 녹음 전사 도구가 있습니다. [`tts_test.py`](tts_test.py)는 PC용 TTS 시험 스크립트입니다.

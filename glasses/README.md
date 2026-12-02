# ESP32-S3 안경 펌웨어

Freenove ESP32-S3 WROOM(N8R8/N16R8) 한 대에서 OV2640 영상 송신, 버튼 음성 입력, 진동 출력을 처리합니다. Android의 WASD 분석 앱은 장치 설정과 상태에 기존 이름인 **C6**를 표시합니다.

| 기능 | 같은 Wi-Fi에서 사용하는 연결 |
| --- | --- |
| 640×480 JPEG 영상 | S3 → 휴대폰, CAM2/UDP 5000 |
| 버튼을 누르는 동안 녹음한 음성 | S3 → 휴대폰, MQTT over TLS 8883 |
| 진동 명령과 적용 응답 | 휴대폰 내장 MQTT 브로커 ↔ S3, TLS-PSK/TCP 8883 |

## 배선

전원을 끄고 아래와 같이 연결하세요. OV2640은 Freenove 카메라 커넥터에 장착합니다.

| S3 보드 | 연결 대상 |
| --- | --- |
| 3V3 | INMP441 VDD |
| GND | INMP441 GND와 L/R(왼쪽 채널), 진동 드라이버 GND |
| GPIO3 | INMP441 SCK/BCLK 입력 |
| GPIO42 | INMP441 WS 입력 |
| GPIO47 | INMP441 SD 출력 |
| GPIO1 | 진동 모터 드라이버의 PWM 입력 |
| GPIO0 | 보드 내장 버튼 |

모터는 드라이버의 출력과 모터 정격에 맞는 전원에 연결하세요. GPIO1은 제어 신호만 공급합니다. S3가 클럭을 출력하는 GPIO3은 부팅 스트랩 핀이므로 리셋 중 외부 회로가 이 핀의 전압을 강제하지 않도록 하세요. GPIO42는 외부 JTAG와 핀을 공유합니다. 이 배선으로 시험할 때는 외부 JTAG 프로브를 분리하고 USB로 플래시·모니터링하세요. 버튼은 일반 부팅이 끝난 뒤 눌러 녹음합니다.

## 빌드와 휴대폰 연결

VS Code에서 `glasses` 폴더를 열고 ESP-IDF 5.5 터미널을 사용하세요. 새 체크아웃이면 먼저 `main/Kconfig.projbuild.example`을 `main/Kconfig.projbuild`로 복사하세요.
프로젝트를 처음 설정하는 경우에만 아래 명령으로 칩을 선택하세요.
이미 ESP32-S3용 `sdkconfig`가 있으면 다음 `menuconfig` 단계로 진행하세요.

```bash
idf.py set-target esp32s3
```

아래 명령으로 설정을 열고 저장하세요.

```bash
idf.py menuconfig
```

| 메뉴 | 설정 값 |
|---|---|
| **WASD Camera Configuration** | 휴대폰 핫스팟에서는 **Use hotspot gateway as phone address**를 켜고 UDP 포트를 `5000`으로 두세요. 휴대폰과 S3가 별도 공유기에 연결되면 이 옵션을 끄고 **Receiver IPv4 address**에 휴대폰 주소를 입력하세요. |
| **WASD phone link** | 앱의 **음성 목적지 → 연결 설정 → C6 연결 키**와 동일한 64자리 16진수 키를 `CONFIG_WASD_AUDIO_KEY`에 넣으세요. |
| **WASD MQTT vibration** | **Enable MQTT recordings and vibration**과 **Use the Android app's embedded TLS broker**를 켜고, 장치 ID를 앱의 **진동 MQTT 설정 → 휴대폰 브로커**와 맞추세요. 같은 휴대폰 IPv4와 연결 키로 TLS-PSK 브로커의 `8883`에 접속합니다. |

기본 휴대폰 브로커 모드에서 연결 키를 비워 두면 카메라만 동작합니다. 기존 C6의 장치 ID를 재사용한다면 S3를 시험하는 동안 C6의 전원을 꺼 두세요.

로컬 빌드 환경은 `main/Kconfig.projbuild`에서 관리합니다. 이 파일과 `sdkconfig`, `sdkconfig.old`, `build/`는 Git에서 제외합니다. 핫스팟 이름과 비밀번호는 BLE로 받아 연결에 성공했을 때 S3의 NVS에 저장합니다.

새 프로젝트의 보드 설정은 `sdkconfig.defaults`에서 적용됩니다. 기존 `sdkconfig`를 재사용하시는 경우
PSRAM Octal·80MHz, `Single factory app (large), no OTA` 파티션, **Bluetooth → NimBLE**, **Protocol Communication → Security Version 2** 설정을 확인하세요.

```bash
idf.py build
idf.py -p /dev/ttyACM0 flash monitor
```

`/dev/ttyACM0`은 실제 보드의 USB 직렬 포트로 바꾸세요.

### 최초 Wi-Fi 등록

1. 휴대폰에서 2.4 GHz 모바일 핫스팟을 켜세요. 저장된 접속 정보가 없는 S3는 `PROV_WASD_…`로 BLE 광고를 시작합니다.
2. USB 시리얼 모니터의 `setup code`를 확인하세요. WASD 분석 앱의 **안경 연결**에서 BLE 장치를 선택하고 핫스팟 이름과 비밀번호, 보드에 표시된 코드를 입력하세요. [WASD 분석 연결 화면](../android/app/README.md#안경-최초-연결)
3. S3에 IPv4가 할당되면 접속 정보를 저장하고, 앱에 설정 결과를 전달한 뒤 BLE 스택을 종료합니다. 앱에서 **Wi-Fi 연결 완료**를 확인하세요.
4. 핫스팟을 끄면 S3가 BLE 광고를 다시 시작하면서 마지막으로 연결에 성공한 Wi-Fi를 계속 재시도합니다. 핫스팟을 다시 켜면 Wi-Fi로 복귀하고 BLE가 꺼집니다. 비밀번호가 바뀌었다면 끊긴 동안 BLE로 새 정보를 보내세요.

휴대폰 핫스팟 모드에서는 DHCP 게이트웨이 주소를 영상과 휴대폰 MQTT의 목적지로 사용합니다. 휴대폰 주소가 바뀌면 다음 연결에서 새 값을 적용합니다. SSID와 Wi-Fi 비밀번호는 S3의 연결 설정이며, WASD 분석 앱과 맞추는 녹음·진동 연결 키는 **WASD phone link**에서 별도로 관리합니다.

## 녹음 MQTT 메시지

S3는 녹음과 진동에 같은 MQTT 연결을 사용합니다. 녹음 토픽은 `wasd/v2/<장치 ID>/audio/recording`이며, 메시지는 8바이트 녹음 ID(big-endian)와 최대 160,000바이트의 16kHz 모노 PCM16(little-endian)으로 구성됩니다. 휴대폰은 녹음을 저장한 뒤 `wasd/v2/<장치 ID>/audio/ack`로 같은 ID 8바이트와 저장 상태 1바이트(`1` 성공, `0` 거절)를 보냅니다. 두 토픽 모두 QoS 1이며 retain을 사용하지 않습니다. S3는 저장 성공 응답을 받지 못하면 같은 녹음 ID로 재시도합니다.

외부 MQTT 브로커를 사용하는 경우 S3 계정과 앱 계정에 해당 장치의 녹음 발행·구독 및 저장 응답 권한을 설정하세요.

## 실기기 시험

1. WASD 분석 앱을 열고 **UDP 수신**을 시작하세요. 미리보기에서 영상이 갱신되고 프레임 수가 증가하는지 확인하세요.
2. 앱의 **연결 설정**에 연결 키와 전사·목적지 검색 설정을 저장하고 **진동 MQTT 설정 → 휴대폰 브로커**를 켜세요. 앱을 열어 둔 채 **C6 온라인** 표시를 확인하세요.
3. S3의 버튼을 누른 채 목적지를 말하고 놓으세요. 앱이 녹음을 수신하고 전사한 목적지를 표시하는지, 이 과정에서도 카메라 영상이 갱신되는지 확인하세요.
4. **영상 테스트**에서 위험도 등급이 바뀌는 MP4를 재생하세요. 앱에 **C6 진동 적용 확인**이 표시되는지, 표시 강도에 따라 모터가 반응하는지 확인하세요. 재생을 중지한 뒤 모터가 멈추는지도 확인하세요.

## PC 영상 시험과 CAM2 패킷

PC에서 먼저 확인하려면 같은 메뉴의 `Receiver IPv4 address`를 PC 주소로 설정하고
UDP 5000 수신을 허용하세요.
`glasses` 폴더의 별도 터미널에서 아래 수신기를 실행하세요.

```bash
python3 -m venv .venv
source .venv/bin/activate
python -m pip install opencv-python numpy
python receiver.py
```

`q` 또는 Ctrl+C로 종료합니다. `--no-display`는 표시 없이 수신·디코딩 FPS를 측정합니다.
카메라를 재부팅하면 PC 수신기도 다시 시작하세요.

UDP 데이터그램은 **24바이트 헤더 + 최대 1376바이트 JPEG 조각**으로 구성됩니다.
모든 정수는 big-endian이며 Python 형식은 `!4sIIQHH`입니다.
C/C++용 헤더 선언은 `main/stream_protocol.h`에 있습니다.

| 바이트 위치 | 크기 | 값 |
|---|---|---|
| 0 | 4 | magic `CAM2` |
| 4 | 4 | 프레임 번호 (uint32) |
| 8 | 4 | JPEG 전체 길이 (uint32) |
| 12 | 8 | 캡처 시각 µs (uint64, ESP32 부팅 이후) |
| 20 | 2 | 조각 번호 (uint16, 0부터) |
| 22 | 2 | 전체 조각 수 (uint16) |
| 24 | 가변 | JPEG 데이터 |

캡처 시각은 드라이버가 기록한 프레임의 첫 DMA 버퍼 시각입니다.
같은 프레임의 모든 조각에는 같은 시각이 들어갑니다. 녹화 시 첫 프레임의 시각을 빼서
상대 재생 시각으로 사용하면 누락 프레임이 있어도 시간 간격을 보존할 수 있습니다.
ESP32 재부팅 시 프레임 번호와 시각도 다시 시작하므로 수신 세션을 초기화하세요.
수신기는 뒤섞인 조각을 재조립하고 200ms가 지난 불완전 프레임을 버립니다.
무선에서 손실된 패킷의 재전송은 하지 않습니다. 송신기 내부 버퍼가 가득 찼을 때만
프레임당 최대 2번, 각 1틱을 양보하고 실패한 조각의 송신을 다시 시도합니다.
이전 `CAM1` 수신기는 호환되지 않으므로 이 폴더의 최신 `receiver.py`를 사용하세요.

`JPEG quality=10`, 프레임 버퍼 2개, 최신 프레임 우선, Wi-Fi 절전 해제로 시작합니다.
FPS 상한을 위한 별도 지연은 넣지 않았습니다. 손실이 많으면 `menuconfig`의 `JPEG quality`를
20~25로 올려 전송량을 줄여 보세요(OV 계열 기준, 화질은 낮아집니다).
보드의 TX FPS는 소켓에 전달한 프레임 수이며, 실제 성능은 수신기의 RX/Decode FPS로 확인하세요.
`Wi-Fi SSID`를 입력하지 않으면 안내 로그 후 종료합니다. 값을 채운 뒤 반드시 다시 빌드하세요.

패킷 재조립 검증은 `python3 -m unittest discover -s tests -v`로 실행할 수 있습니다.

핀맵 출처: [Freenove 공식 카메라 예제](https://github.com/Freenove/Freenove_ESP32_S3_WROOM_Board/blob/main/C/Sketches/Sketch_07.3_Camera_SDcard/camera_pins.h)

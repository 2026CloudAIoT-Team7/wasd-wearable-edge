# ESP32-S3 VGA JPEG UDP

Freenove ESP32-S3 WROOM(N8R8/N16R8) + OV2640용
ESP-IDF 5.5 기반 640×480 JPEG UDP 송신 펌웨어입니다.
휴대폰 앱이 같은 규격으로 수신할 수 있도록 패킷 형식을 아래에 정리했습니다.
앱 개발 전 확인용으로 Python PC 수신기도 포함합니다.
공식 예제의 ESP32S3_EYE 카메라 핀맵과 Octal PSRAM 80MHz 설정을 적용했습니다.

VS Code에서 `glasses` 폴더를 열고 ESP-IDF 터미널을 사용하세요.
프로젝트를 처음 설정하는 경우에만 아래 명령으로 칩을 선택하세요.
이미 ESP32-S3용 `sdkconfig`가 있으면 다음 `menuconfig` 단계로 진행하세요.

```bash
idf.py set-target esp32s3
```

Wi-Fi와 전송 환경은 아래 명령의 **WASD Camera Configuration** 메뉴에서 설정하고 저장하세요.

```bash
idf.py menuconfig
```

| 항목 | 설정 값 |
|---|---|
| Wi-Fi SSID | 사용할 2.4GHz Wi-Fi 이름 |
| Wi-Fi password | Wi-Fi 암호 |
| Receiver IPv4 address | 수신할 휴대폰 또는 PC의 IPv4 주소 |
| Receiver UDP port | Android 앱과 연결할 때는 `5000` |
| JPEG quality | 기본 `10`, 범위 `0~63`; 낮을수록 고화질 |

설정 항목은 `main/Kconfig.projbuild`에 정의되어 있으며 실제 값은 로컬 `sdkconfig`에 저장됩니다.
Wi-Fi 정보가 포함되는 `sdkconfig`, `sdkconfig.old`, `build/`는 Git에서 제외합니다.
공유하는 `sdkconfig.defaults`에는 PSRAM·CPU 등 보드 기본 설정만 두고 실제 Wi-Fi 암호는 넣지 마세요.
`main/config.h`에는 Kconfig 값 연결과 Freenove 보드의 카메라 GPIO 핀맵이 들어 있습니다.

새 프로젝트의 보드 설정은 `sdkconfig.defaults`에서 적용됩니다. 기존 `sdkconfig`를 재사용하시는 경우
`Component config → ESP PSRAM`에서 Octal 모드와 80MHz를 확인하세요.
이 값들은 빌드 시 적용되므로 변경한 뒤에는 다시 빌드·플래시하세요.

```bash
idf.py build
idf.py -p /dev/ttyACM0 flash monitor
```

ESP32와 수신 장치는 같은 공유기에 연결하세요. ESP32는 2.4GHz Wi-Fi를 사용합니다.
휴대폰 IP가 바뀌면 `menuconfig → WASD Camera Configuration → Receiver IPv4 address`를
수정하고 다시 빌드·플래시해야 합니다.
시작 시 ESP32 IP, PSRAM 용량, VGA 카메라 설정, 송신 목적지가 출력됩니다.
이후 1초마다 송신 FPS, JPEG 전송량, 로컬 송신 실패 프레임 수가 출력됩니다.
Wi-Fi 연결이 끊기면 자동으로 재연결합니다.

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

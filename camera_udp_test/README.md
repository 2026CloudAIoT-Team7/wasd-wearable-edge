# ESP32-S3 VGA JPEG UDP

Freenove ESP32-S3 WROOM(N8R8/N16R8) + OV2640용
ESP-IDF 5.5 기반 640×480 JPEG 송신기와 Python PC 수신기입니다.
공식 예제의 ESP32S3_EYE 카메라 핀맵과 Octal PSRAM 80MHz 설정을 적용했습니다.

1. `main/config.h`에서 Wi-Fi 이름·암호, PC IPv4 주소를 입력하세요.
   Freenove 보드의 카메라 핀은 이미 설정되어 있습니다.
2. ESP-IDF 터미널에서 아래 명령을 실행하세요.

```bash
idf.py set-target esp32s3
```

새 설정은 `sdkconfig.defaults`에서 적용됩니다. 기존 `sdkconfig`를 재사용하시는 경우
`idf.py menuconfig`의 `Component config → ESP PSRAM`에서 Octal 모드와 80MHz를 확인하세요.

```bash
idf.py build
idf.py -p /dev/ttyACM0 flash monitor
```

PC와 ESP32는 같은 공유기에 연결하세요. PC 방화벽은 UDP 5000 수신을 허용해야 합니다.
PC 수신기는 별도 터미널에서 실행하세요.

```bash
python3 -m venv .venv
source .venv/bin/activate
python -m pip install opencv-python numpy
python receiver.py
```

`q` 또는 Ctrl+C로 종료합니다. `--no-display`는 표시 없이 수신·디코딩 FPS를 측정합니다.
카메라를 재부팅하면 PC 수신기도 다시 시작하세요.

UDP 데이터그램은 16바이트 헤더 + 최대 1384바이트 JPEG 조각으로 구성됩니다.
헤더는 네트워크 바이트 순서 `!4sIIHH`이며 magic `CAM1`, 프레임 번호, JPEG 전체 길이,
조각 번호(0부터), 전체 조각 수입니다. 수신기는 뒤섞인 조각을 재조립하고,
200ms가 지난 불완전 프레임을 버립니다. 재전송은 하지 않습니다.

`JPEG_QUALITY=15`, 프레임 버퍼 2개, 최신 프레임 우선, Wi-Fi 절전 해제로 시작합니다.
FPS 상한을 위한 별도 지연은 넣지 않았습니다. 손실이 많으면 `JPEG_QUALITY`를
20~25로 올려 전송량을 줄여 보세요(OV 계열 기준, 화질은 낮아집니다).
보드의 TX FPS는 소켓에 전달한 프레임 수이며, 실제 성능은 PC의 RX/Decode FPS로 확인하세요.

핀맵 출처: [Freenove 공식 카메라 예제](https://github.com/Freenove/Freenove_ESP32_S3_WROOM_Board/blob/main/C/Sketches/Sketch_07.3_Camera_SDcard/camera_pins.h)

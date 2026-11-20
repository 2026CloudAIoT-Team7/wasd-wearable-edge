# WASD ESP32-C6 MQTT 장치

ESP32-C6와 로컬 PC를 같은 Wi-Fi 핫스팟에 연결하고 MQTT로 BOOT 버튼·마이크·진동 명령을 처리합니다.

- BOOT를 눌렀다 놓을 때 `duration_ticks < 60`이면 `short`, `>= 60`이면 `long`을 발행합니다.
- 기본 FreeRTOS tick rate는 100Hz입니다. 60틱은 약 600ms이며, 판정은 밀리초 변환 없이 실제 tick 차이로 수행합니다.
- `short`가 수락되면 **3초 음성**을 수집해 MQTT로 전송합니다. 기존의 3초 준비 카운트다운은 사용하지 않습니다.
- `long`은 버튼 이벤트만 발행합니다.
- 진동 명령을 받으면 실제 GPIO를 구동하지 않고 **VIBRATION_DUMMY** 로그와 응답 이벤트를 발행합니다.
- PC는 PCM 청크를 재조립하고 CRC32를 확인해 WAV를 저장합니다. `--stt`를 지정하면 기존 faster-whisper `large-v3 / CPU / INT8 / ko`로 TXT도 저장합니다.

흐름은 `INMP441 → I2S → C6 → 핫스팟 Wi-Fi → Mosquitto → Python 수신 서버 → WAV / STT / TXT`입니다.
토픽과 메시지 규격은 [PROTOCOL.md](PROTOCOL.md)에 정리했습니다.

## 배선

GPIO 번호를 보고 전원을 분리한 상태에서 연결해 주세요. 사용 모듈은 ESP32-C6-WROOM-1입니다.

| 장치 | C6 연결 |
| --- | --- |
| INMP441 VCC | 3.3V |
| INMP441 GND | GND |
| INMP441 SCK / BCLK | GPIO 6 |
| INMP441 WS | GPIO 7 |
| INMP441 SD | GPIO 3 |
| INMP441 L/R | GND, 왼쪽 채널 |
| BOOT 버튼 | 보드 내장 GPIO 9, 누르면 LOW |
| 진동 모듈 | 미연결, 터미널 더미 처리 |

핀은 `idf.py menuconfig → WASD MQTT device`에서 바꾸실 수 있습니다. C6의 GPIO 6·7은 외부 JTAG와 겹치므로 현재처럼 USB Serial/JTAG를 사용해 주세요. BOOT 판정은 부팅이 끝난 후 버튼을 눌렀다 놓는 동작을 기준으로 합니다. 전원을 켤 때 BOOT를 누르고 있으면 다운로드 모드로 진입할 수 있습니다.

## 1. 핫스팟과 로컬 PC 준비

PC와 C6를 같은 핫스팟에 연결해 주세요. C6가 사용할 수 있는 **2.4GHz Wi-Fi**를 켜 주세요.
핫스팟에 연결된 PC의 IPv4 주소를 확인합니다.

```sh
ip -4 addr
```

예를 들어 PC 주소가 `192.168.43.100`이면 C6의 브로커 URI는 `mqtt://192.168.43.100:1883`입니다.
C6 설정에는 `localhost`나 `127.0.0.1`을 넣으시면 안 됩니다. PC의 해당 네트워크 주소를 사용해 주세요.
핫스팟의 장치 간 통신과 PC의 TCP 1883 포트 접근이 가능해야 합니다.

## 2. PC에서 MQTT 브로커 실행

로컬 MQTT 브로커와 Python 수신 서버는 별도 프로세스입니다. 브로커 예제는 같은 핫스팟에서 사용하는 로컬 개발용 익명 접속 구성입니다.

```sh
cd /home/wonyj/Desktop/Soongsil/6th_semester/CloudAIoT/wasd.EM_Device/mic_input_test
docker compose -f server/compose.yaml up -d
```

Docker 대신 Mosquitto가 설치되어 있으면 다음 명령으로 같은 설정을 사용하실 수 있습니다. 둘 중 하나만 실행해 주세요.

```sh
mosquitto -c server/mosquitto.conf -v
```

브로커는 PC의 모든 인터페이스에서 1883 포트를 받습니다. 이미 1883 브로커가 실행 중이면 기존 브로커를 사용하셔도 됩니다.

## 3. Python 수신 서버 실행

기존 STT 가상환경에 MQTT 패키지를 추가합니다.

```sh
.venv/bin/python -m pip install -r tools/requirements-mqtt.txt
.venv/bin/python tools/mqtt_server.py --host 127.0.0.1 --stt
```

가상환경이 없는 PC에서는 먼저 `python3 -m venv .venv`를 실행해 주세요.
`--stt`를 생략하면 BOOT/진동 이벤트 출력과 WAV 저장만 수행합니다.

- 서버는 `wasd/v1/+/...`를 구독하므로 장치 ID를 미리 지정하지 않으셔도 됩니다.
- WAV는 `recordings/<device_id>/<audio_id>.wav`, TXT는 같은 위치의 `<audio_id>.txt`에 저장됩니다.
- 모델은 첫 STT 작업에서 로딩하고 이후 녹음에도 재사용합니다.
- STT는 별도 작업 스레드에서 실행해 MQTT 수신을 막지 않습니다. 대기 작업 한도는 4개입니다.
- 장치에 보내는 수신 확인은 **WAV 검증·저장 완료**를 의미합니다. STT 완료는 별도 `stt/result` 메시지입니다.
- STT 오류가 발생해도 WAV는 유지됩니다.

다른 PC에 있는 브로커를 이용하면 `--host <브로커_IP>`를 지정해 주세요.
브로커에 인증을 설정하셨다면 `--username`과 `--password` 또는 `MQTT_USERNAME`/`MQTT_PASSWORD` 환경변수를 사용하실 수 있습니다.
`MQTT_HOST`와 `MQTT_PORT` 환경변수도 지원합니다.

## 4. C6 핫스팟·브로커 설정 및 플래시

```sh
source /home/wonyj/.espressif/v5.5.4/esp-idf/export.sh
cd /home/wonyj/Desktop/Soongsil/6th_semester/CloudAIoT/wasd.EM_Device/mic_input_test
idf.py reconfigure
idf.py menuconfig
```

`WASD MQTT device`에서 다음 항목을 입력해 주세요.

| 설정 | 입력값 |
| --- | --- |
| Hotspot Wi-Fi SSID | 핫스팟 이름 |
| Hotspot Wi-Fi password | 핫스팟 비밀번호 |
| Local MQTT broker URI | `mqtt://<핫스팟에 연결된 PC_IP>:1883` |
| MQTT username/password | 기본 로컬 브로커에서는 빈 값 |
| Device ID | 빈 값이면 MAC 기반 `c6-aabbccddeeff`로 자동 생성 |
| BOOT / 마이크 GPIO | 위 배선 기준으로 기본값 사용 |

SSID나 브로커 URI를 설정하지 않으면 안내 로그를 출력하고 시작을 중단합니다.
SSID·비밀번호는 Git에서 제외하는 `sdkconfig`에 저장되며 README나 소스에 직접 넣지 않습니다.

```sh
idf.py build
idf.py -p /dev/ttyACM0 flash monitor
```

실제 연결 포트로 바꿔 주세요. USB는 플래시·전원·로그 확인용이며, 음성 데이터와 명령은 Wi-Fi MQTT로 전달합니다.
부팅 로그에서 `Hotspot connected`와 `MQTT connected; root=wasd/v1/...`를 확인해 주세요.

## 5. 버튼 동작

버튼을 놓은 뒤 판정하며, 30ms 디바운스를 적용합니다. 누름/해제 시점은 FreeRTOS tick으로 측정합니다.

| 입력 | 전송 및 동작 |
| --- | --- |
| 60틱 미만 | `events/button`의 `kind=short`, 3초 녹음 요청 |
| 정확히 60틱 또는 그 이상 | `kind=long`, 녹음 없음 |
| 녹음·업로드 중 short | 버튼 이벤트는 전송, `accepted=false, reason=recorder_busy` |
| MQTT 연결이 없는 상태 | 터미널에 연결 끊김을 알리고 해당 입력은 전송·녹음하지 않음 |

마이크는 16kHz, 32비트 좌우 I2S 슬롯으로 계속 읽고, 선택한 채널의 상위 16비트 48,000개를 녹음합니다.
3초 PCM은 96,000바이트입니다. 부팅 직후 및 업로드 후에는 클록 안정화를 위해 첫 0.5초를 버리므로 해당 시점의 요청은 잠깐 대기할 수 있습니다.
버튼 판정 태스크는 음성 수집·업로드와 분리되어 있어 녹음 중에도 long 판정을 계속합니다.

## 6. 진동 더미 명령

장치 ID는 C6 또는 수신 서버의 연결 로그에서 확인하실 수 있습니다.

```sh
.venv/bin/python tools/mqtt_control.py --device c6-aabbccddeeff --duration-ms 300 --intensity 60
```

장치에서는 다음 형태로 출력합니다.

```text
VIBRATION_DUMMY: request=... duration_ms=300 intensity=60
```

Python 서버와 명령 도구에서도 `events/vibration` 응답을 확인하실 수 있습니다. 실제 진동 지속 시간만큼 대기하거나 모터를 구동하지 않습니다.

## STT 및 기존 녹음 재처리

기본 모델은 `large-v3`, CPU INT8이며 모델이 없으면 최초 사용 시 다운로드합니다. GPU는 필요하지 않습니다.
속도 비교가 필요하면 서버에 `--model medium` 또는 `--model small`을 지정해 주세요.
모델 캐시는 프로젝트의 `.cache/faster-whisper`이며 `--offline`으로 캐시만 사용하실 수 있습니다.

이미 받은 WAV는 다음처럼 다시 처리하실 수 있습니다.

```sh
.venv/bin/python tools/record_wav.py --input recordings/c6-aabbccddeeff/0123456700000001.wav
```

TXT가 이미 있으면 `--text-output <다른_파일.txt>`를 지정해 주세요.
`record_wav.py --port ...`는 이전 시리얼 펌웨어용 도구이며, 현재 MQTT 펌웨어의 수신에는 `mqtt_server.py`를 사용합니다.

## 규격과 검증 상태

QoS 1 청크 전송, 서버 WAV 저장 ACK, CRC32, 동일 ID/청크의 중복 처리를 구현했습니다.
한 번에 한 녹음만 장치 RAM에 보관하며, 업로드 실패 시 같은 ID로 최대 3회 전송을 시도합니다. 장치 재부팅 시 미전송 RAM 녹음은 사라집니다.
서버는 미완료 녹음을 60초 뒤 정리합니다. 장치 상태만 retained이며 버튼·음성·명령은 retained로 보내지 않습니다.

사용자 요청에 따라 이번 MQTT 전환 후 **빌드·테스트·브로커 실행·STT 실행은 수행하지 않았습니다.**
검증용 테스트 코드는 준비했으며 직접 실행하실 수 있습니다.

```sh
.venv/bin/python -m unittest discover -s tests -v
```

구현 시 ESP-IDF 5.5.4의 로컬 MQTT/Wi-Fi API와 [ESP-MQTT 문서](https://docs.espressif.com/projects/esp-idf/en/v5.5.4/esp32c6/api-reference/protocols/mqtt.html), [Paho MQTT Python 문서](https://eclipse.dev/paho/files/paho.mqtt.python/html/client.html)를 참고했습니다.

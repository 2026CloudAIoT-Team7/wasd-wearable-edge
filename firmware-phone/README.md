# WASD ESP32-C6 MQTT 장치

ESP32-C6와 로컬 PC를 같은 Wi-Fi 핫스팟에 연결하고 MQTT로 BOOT 버튼·마이크·진동 명령을 처리합니다.

- BOOT를 눌렀다 놓을 때 `duration_ticks < 60`이면 `short`, `>= 60`이면 `long`을 발행합니다.
- 기본 FreeRTOS tick rate는 100Hz입니다. 60틱은 약 600ms이며, 판정은 밀리초 변환 없이 실제 tick 차이로 수행합니다.
- BOOT를 누르면 녹음과 70ms 진동이 시작됩니다. 버튼을 놓으면 녹음을 끝내고 130ms 진동과 함께 MQTT로 전송합니다.
- 처음 5초까지 녹음합니다. 그보다 오래 눌러도 버튼을 놓을 때까지 전송을 기다립니다.
- 진동 모듈의 PWM 신호는 기본 GPIO10이며 MQTT로도 세기와 지속 시간을 지정하실 수 있습니다.
- PC는 PCM 청크를 재조립하고 CRC32를 확인해 WAV를 저장합니다. `--stt`를 지정하면 OpenAI `gpt-transcribe` API로 전사하고 TXT도 저장합니다.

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
| 진동 모듈 `S` / `SIG` / `IN` | GPIO 10 (PWM 신호, 3.3V) |
| 진동 모듈 `VCC` / `+` | 5V (ELB060416으로 확인된 경우) |
| 진동 모듈 `GND` / `-` | 공통 GND |

위 진동 배선은 MOSFET 드라이버가 달린 **3핀 YwRobot ELB060416** 기준입니다. 실제 제품의 모델과 핀 인쇄를 확인한 뒤 배선해 주세요.
ELB060416의 5V는 모듈 전원입니다. GPIO10은 3.3V 출력이며, 모듈이 3.3V 신호 입력을 지원하는지 확인해 주세요. 5V 입력이 필요한 경우 GPIO10과 신호 핀 사이에 3.3→5V 로직 버퍼를 쓰고 GND를 공유해 주세요.
2선 모터라면 정격 전원과 별도의 MOSFET 드라이버 및 역기전력 보호 다이오드가 필요합니다.
[ELB060416 제품 사양](https://kuriosity.sg/products/ywrobot-vibration-motor-module) · [ESP32-C6-DevKitC-1 헤더](https://docs.espressif.com/projects/esp-dev-kits/en/latest/esp32c6/esp32-c6-devkitc-1/user_guide.html#header-block)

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

가상환경에 MQTT·OpenAI SDK·환경 변수 로더를 설치합니다. 이 구성은 faster-whisper와 GPU가 필요하지 않습니다.

```sh
.venv/bin/python -m pip install -r tools/requirements-mqtt.txt
cp -n .env.example .env
chmod 600 .env
```

프로젝트 루트의 `.env`를 에디터로 열고 다음 항목에 실제 키를 입력해 주세요.
키는 PC의 `.env`에만 넣습니다. `.env.example`, Python/C 소스, `sdkconfig`, MQTT payload에는 넣지 않습니다.

```dotenv
OPENAI_API_KEY=여기에_API_키를_입력해_주세요
```

`.env`와 `.env.*`는 Git에서 제외하며, 빈 설정을 담은 `.env.example`만 공유합니다.
OS 환경 변수 `OPENAI_API_KEY`가 있으면 `.env`보다 우선합니다. 실행 폴더와 관계없이 이 프로젝트 루트의 `.env`만 읽습니다.
키를 로그로 출력하지 않으며, STT 오류 메시지에도 API의 원문 응답을 넣지 않습니다.

```sh
.venv/bin/python tools/mqtt_server.py --host 127.0.0.1 --stt
```

가상환경이 없는 PC에서는 먼저 `python3 -m venv .venv`를 실행해 주세요.
`--stt`를 생략하면 BOOT/진동 이벤트 출력과 WAV 저장만 수행합니다.

- 서버는 `wasd/v1/+/...`를 구독하므로 장치 ID를 미리 지정하지 않으셔도 됩니다.
- WAV는 `recordings/<device_id>/<audio_id>.wav`, TXT는 같은 위치의 `<audio_id>.txt`에 저장됩니다.
- STT 기본 모델은 `gpt-transcribe`, 언어 힌트는 `ko`입니다. PC는 OpenAI API에 접속할 인터넷 연결이 필요합니다.
- 저장된 WAV는 OpenAI 전사 API로 전송됩니다. API 키는 PC의 HTTPS 요청에만 사용하며 ESP32나 MQTT 브로커로 보내지 않습니다.
- `--stt` 사용 시 키가 없으면 서버 시작 단계에서 안내합니다. `--stt`가 없으면 키 없이 WAV 수신만 수행합니다.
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
| Vibration PWM GPIO | 기본 GPIO10 |

SSID나 브로커 URI를 설정하지 않으면 안내 로그를 출력하고 시작을 중단합니다.
SSID·비밀번호는 Git에서 제외하는 `sdkconfig`에 저장되며 README나 소스에 직접 넣지 않습니다.

```sh
idf.py build
idf.py -p /dev/ttyACM0 flash monitor
```

실제 연결 포트로 바꿔 주세요. USB는 플래시·전원·로그 확인용이며, 음성 데이터와 명령은 Wi-Fi MQTT로 전달합니다.
부팅 로그에서 `Hotspot connected`와 `MQTT connected; root=wasd/v1/...`를 확인해 주세요.

## 5. 버튼 동작

누름과 해제에 30ms 디바운스를 적용합니다. 녹음 시작과 종료는 두 입력으로 처리하며, `short`와 `long`은 버튼을 놓을 때 FreeRTOS tick 차이로 분류합니다.

| 입력 | 전송 및 동작 |
| --- | --- |
| 누름 | 녹음 시작 및 70ms 진동 |
| 해제 | 녹음 종료 후 130ms 진동, MQTT 전송, 60틱 기준 `short` 또는 `long` 발행 |
| 5초 초과 누름 | 처음 5초 보관, 해제 후 전송 |
| 업로드 중 새 누름 | `accepted=false, reason=recorder_busy` |
| 마이크 안정화 중 누름 | `accepted=false, reason=recorder_warming_up` |

마이크는 16kHz, 32비트 좌우 I2S 슬롯에서 선택한 채널의 상위 16비트를 최대 80,000샘플(160,000바이트)까지 녹음합니다. 부팅 직후 및 업로드 후 약 0.5초간 마이크를 안정화합니다.
MQTT가 끊겨도 녹음과 버튼 피드백은 동작하며, 해제 후 연결을 기다려 전송을 시도합니다.
누름 진동은 녹음 시작과 겹치므로 모터가 마이크 가까이에 있으면 WAV 앞부분에 진동 소리가 들어갈 수 있습니다.

## 6. 진동 테스트 명령

장치 ID는 C6 또는 수신 서버의 연결 로그에서 확인하실 수 있습니다.

```sh
.venv/bin/python tools/mqtt_control.py --device c6-aabbccddeeff --duration-ms 300 --intensity 60
```

모터에 60% PWM을 300ms 적용하는 예시입니다. `--intensity 0`은 즉시 정지합니다.
응답 `status=applied`는 펌웨어가 PWM 명령을 적용했음을 의미합니다. 버튼 진동과 MQTT 명령은 같은 모터를 사용하므로 나중에 적용된 동작이 이전 동작을 대체합니다.

## STT 및 기존 녹음 재처리

기본 모델은 `gpt-transcribe`입니다. 로컬 모델 다운로드 없이 API를 호출합니다.
`--language auto`는 언어 힌트를 생략하며, `--prompt "제품명이나 전문 용어에 대한 설명"`으로 전사 힌트를 지정하실 수 있습니다.
요청 제한 시간은 기본 30초이며 `--api-timeout 60`처럼 변경하실 수 있습니다.
타임아웃이나 HTTP 오류는 자동 재요청하지 않으며, 저장된 WAV로 수동 재시도하실 수 있습니다.

보드나 MQTT 서버 없이 기존 녹음으로 API 전사를 테스트하려면 다음 파일을 실행해 주세요.
`--input`을 생략하면 프로젝트 `recordings/` 하위에서 수정 시각이 가장 최근인 WAV를 자동 선택합니다.
프로젝트 `.env`의 `OPENAI_API_KEY`를 사용하며, 실제로 실행하면 선택한 WAV를 OpenAI API로 전송합니다.

```sh
.venv/bin/python tools/test_stt.py
.venv/bin/python tools/test_stt.py --input recordings/테스트할_파일.wav
```

텍스트는 터미널과 `recordings/stt_tests/<녹음이름>_<실행시각>.txt`에 출력합니다.
반복 실행해도 기존 전사 TXT를 덮어쓰지 않습니다. 필요한 패키지는 `tools/requirements-openai.txt`로 설치하실 수 있습니다.

이미 받은 WAV는 다음처럼 다시 처리하실 수 있습니다.

```sh
.venv/bin/python tools/openai_stt.py --input recordings/c6-aabbccddeeff/0123456700000001.wav
```

TXT가 이미 있으면 `--text-output <다른_파일.txt>`를 지정해 주세요.
`record_wav.py --port ...`는 이전 시리얼 펌웨어용 도구이며, 현재 MQTT 펌웨어의 수신에는 `mqtt_server.py`를 사용합니다.
기존 `record_wav.py --input ...`은 faster-whisper 로컬 전사용으로 남겨 두었습니다. 해당 도구를 쓰실 때만 `tools/requirements-stt.txt`를 별도로 설치해 주세요.

OpenAI 연동은 [공식 파일 전사 문서](https://developers.openai.com/api/docs/guides/speech-to-text)를 기준으로 `client.audio.transcriptions.create(model="gpt-transcribe", file=...)`를 사용합니다.
한국어 힌트는 기존 단수 `language` 대신 `extra_body={"languages": ["ko"]}`로 전달합니다.

## 규격과 검증 상태

QoS 1 청크 전송, 서버 WAV 저장 ACK, CRC32, 동일 ID/청크의 중복 처리를 구현했습니다.
한 번에 한 녹음만 장치 RAM에 보관하며, 업로드 실패 시 같은 ID로 최대 3회 전송을 시도합니다. 장치 재부팅 시 미전송 RAM 녹음은 사라집니다.
서버는 미완료 녹음을 60초 뒤 정리합니다. 장치 상태만 retained이며 버튼·음성·명령은 retained로 보내지 않습니다.

사용자 요청에 따라 MQTT 전환 및 OpenAI STT 연동 후 **빌드·테스트·브로커 실행·실제 API 호출은 수행하지 않았습니다.**
검증용 테스트 코드는 준비했으며 직접 실행하실 수 있습니다.

```sh
.venv/bin/python -m unittest discover -s tests -v
```

구현 시 ESP-IDF 5.5.4의 로컬 MQTT/Wi-Fi API와 [ESP-MQTT 문서](https://docs.espressif.com/projects/esp-idf/en/v5.5.4/esp32c6/api-reference/protocols/mqtt.html), [Paho MQTT Python 문서](https://eclipse.dev/paho/files/paho.mqtt.python/html/client.html)를 참고했습니다.

# WASD MQTT 통신 규격 v1

## 연결과 공통 규칙

- MQTT 3.1.1 over TCP, 로컬 브로커 기본 포트는 1883입니다.
- C6는 Wi-Fi station으로 핫스팟에 접속합니다. PC에서 접근 가능한 Mosquitto 브로커와 Python 수신 서버를 실행합니다.
- 기본 토픽은 `wasd/v1/<device_id>`입니다. ID는 ASCII 영문·숫자·`_`·`-`, 1~32자입니다.
- 모든 메시지는 QoS 1입니다. QoS 1은 중복될 수 있으므로 이벤트·녹음·진동 요청에 ID를 사용합니다.
- JSON은 UTF-8이며 `v: 1`을 포함합니다. 장치 시간 `uptime_ms`가 있으면 부팅 이후 경과 시간으로 해석합니다.
- `status`만 retained입니다. 다른 이벤트·음성·ACK·명령·STT 메시지는 retain=false입니다.
- 브로커 PUBACK은 브로커 수신 확인이며, `audio/ack`는 PC의 검증된 WAV 저장 확인입니다.

## 토픽

접두사 `D = wasd/v1/<device_id>`를 사용합니다.

| 토픽 | 발행 → 구독 | 내용 |
| --- | --- | --- |
| `D/status` | C6 → 서버 | online 상태, retained 및 offline Last Will |
| `D/events/button` | C6 → 서버 | short/long 및 tick 지속 시간 |
| `D/events/recording` | C6 → 서버 | recording/sending/complete/error |
| `D/audio/meta` | C6 → 서버 | 음성 형식·길이·청크 수·CRC |
| `D/audio/chunk` | C6 → 서버 | 16바이트 헤더 + PCM 바이너리 |
| `D/audio/end` | C6 → 서버 | 음성 전송 종료 |
| `D/audio/ack` | 서버 → C6 | WAV 저장 성공 또는 오류 |
| `D/commands/vibration` | 서버/명령 도구 → C6 | 모터 세기·지속 시간 |
| `D/events/vibration` | C6 → 서버/명령 도구 | PWM 적용 또는 거절 결과 |
| `D/stt/result` | 서버 → 결과 소비자 | 텍스트·언어·모델 |
| `D/stt/error` | 서버 → 결과 소비자 | WAV 저장 이후 STT 실패 |

현재 C6는 `audio/ack`와 `commands/vibration`만 구독합니다. `stt/result`는 PC 터미널과 TXT에서 확인하며, 다른 결과 소비자도 구독하실 수 있습니다.

## BOOT 버튼

누름과 해제에 30ms 디바운스를 적용하며, 버튼을 놓았을 때 실제 FreeRTOS tick 차이를 판정합니다.

- `duration_ticks < 60`: `short`
- `duration_ticks >= 60`: `long`
- 기본 `tick_hz=100`에서 60틱은 약 600ms입니다. tick rate를 바꾸어도 기준은 60틱입니다.
- 누르는 동안 녹음하며 처음 5초까지 담습니다. 버튼을 놓으면 실제 샘플 수로 전송합니다.
- 녹음 시작에는 70ms, 해제 후에는 수집을 끝내고 130ms 동안 진동합니다.

```json
{
  "v": 1,
  "uptime_ms": 12345,
  "event_id": "0123456700000001",
  "kind": "short",
  "duration_ticks": 20,
  "threshold_ticks": 60,
  "tick_hz": 100,
  "accepted": true,
  "audio_id": "0123456700000001"
}
```

`event_id`는 32비트 부팅 nonce + 32비트 증가 번호의 소문자 16진수 16자리입니다.
수락한 누름의 `audio_id`는 `event_id`와 같습니다. 거절된 입력은 `audio_id: null`입니다.
전송 중 새로 누르면 `accepted:false, reason:"recorder_busy"`로 발행합니다. 마이크 안정화 중에는 `reason:"recorder_warming_up"`을 사용합니다.
MQTT 연결이 없을 때도 녹음은 가능하며 해제 후 음성 전송 재시도를 합니다. 버튼과 녹음 상태 이벤트는 오프라인 적재하지 않습니다.

## 음성 전송

최대 5초, 16kHz, 모노, signed PCM16 little endian입니다. 1~80,000샘플(최대 160,000바이트)이며 이득·정규화·필터를 적용하지 않습니다.
JSON 메타 → 바이너리 청크 → JSON 종료 → 서버 ACK 순서입니다.

### audio/meta

```json
{
  "v": 1,
  "audio_id": "0123456700000001",
  "format": "pcm_s16le",
  "sample_rate": 16000,
  "channels": 1,
  "bits": 16,
  "samples": 48000,
  "duration_ms": 3000,
  "bytes": 96000,
  "chunk_bytes": 4096,
  "chunks": 24,
  "crc32": "12345678"
}
```

위 예시는 3초 녹음입니다. 길이는 `bytes = samples × 2`, `duration_ms = ceil(samples / 16)`, `chunks = ceil(bytes / 4096)`을 따릅니다.
예시 CRC는 자리 표시자입니다. 실제 CRC는 전체 PCM을 대상으로 계산합니다.
알고리즘은 `esp_crc32_le(0, pcm, length)`와 Python `zlib.crc32(pcm)`에 해당하며, 8자리 소문자 16진수로 표현합니다.

### audio/chunk 바이너리 헤더

| 오프셋 | 크기 | 형식 | 의미 |
| --- | --- | --- | --- |
| 0 | 4 | ASCII | `WAD1` |
| 4 | 8 | unsigned uint64, big endian | audio_id의 정수 표현 |
| 12 | 4 | unsigned uint32, big endian | 0부터 시작하는 청크 번호 |
| 16 | 가변 | signed PCM16, little endian | PCM 데이터 |

Python 헤더 형식은 `struct.Struct(">4sQI")`입니다.
마지막 청크에는 남은 PCM만 담습니다. 위 3초 예시에서 청크 0~22는 4,096바이트씩, 청크 23은 1,792바이트입니다.
MQTT payload의 최대 크기는 16 + 4,096 = 4,112바이트입니다. PCM 오프셋은 `index * chunk_bytes`입니다.
헤더는 big endian, PCM은 little endian인 점에 유의해 주세요.

### audio/end

```json
{"v":1,"audio_id":"0123456700000001","bytes":96000,"chunks":24,"crc32":"12345678"}
```

### audio/ack

```json
{"v":1,"audio_id":"0123456700000001","status":"ok"}
```

오류인 경우는 다음과 같습니다.

```json
{"v":1,"audio_id":"0123456700000001","status":"error","reason":"missing_chunks"}
```

- C6는 청크별 브로커 PUBACK을 기다리므로 전체 음성을 MQTT outbox에 중복 적재하지 않습니다.
- 모든 청크와 길이·CRC를 확인하고 WAV 저장을 마친 뒤 서버 ACK를 보냅니다. STT 완료까지 기다리지 않습니다.
- 서버 ACK 대기는 10초, 브로커 PUBACK 대기는 메시지별 5초이며, 전체 음성 재전송은 최대 3회 시도합니다.
- 재시도에서는 같은 audio_id를 사용합니다. 중복 메타는 기존 수신 데이터를 초기화하지 않고, 같은 번호·내용의 청크는 한 번만 반영합니다.
- 이미 저장한 음성의 중복 전송은 기존 WAV의 길이·형식·CRC를 확인한 뒤 ACK합니다. 다른 내용을 같은 ID로 덮어쓰지 않습니다.
- 서버의 미완료 수신은 최대 4개이며 마지막 수신 후 60초가 지나면 정리합니다.
- C6는 업로드가 끝날 때까지 다른 녹음을 받지 않습니다. 버튼 판정은 별도로 계속 처리합니다.
- 단절 복구는 Wi-Fi/MQTT 자동 재접속과 제한된 음성 재시도로 처리합니다. 재부팅까지 보존하는 플래시 적재는 사용하지 않습니다.

## 녹음 진행 상태

```json
{"v":1,"audio_id":"0123456700000001","state":"recording","uptime_ms":10000}
```

`state`는 `recording`, `sending`, `complete`, `error` 중 하나입니다.
오류에서는 `reason`을 추가합니다. `complete`는 WAV 저장 ACK까지 확인한 상태이며 STT 완료와 구분합니다.

## 진동 명령과 응답

```json
{"v":1,"request_id":"aabbccddeeff0011","duration_ms":300,"intensity":60}
```

- `request_id`: ASCII 영문·숫자·`_`·`-`, 1~48자입니다.
- `duration_ms`: 정수 1~10,000입니다.
- `intensity`: 정수 0~100의 PWM 듀티 비율입니다. 0은 즉시 정지합니다.
- C6는 1kHz PWM을 지정된 시간 동안 적용한 뒤 출력을 끕니다. 새 명령이나 버튼 진동은 이전 동작을 대체합니다.
- 재접속 시 재생되는 retained 명령은 처리하지 않습니다. 최근 8개 요청은 QoS 1 중복을 재실행하지 않도록 기억합니다. 이 기록은 재부팅 시 초기화됩니다.

```json
{"v":1,"request_id":"aabbccddeeff0011","status":"applied","duplicate":false,"duration_ms":300,"intensity":60,"uptime_ms":15000}
```

중복 요청에는 이전 결과를 `duplicate:true`로 응답합니다. 거절 응답은 `status:"rejected"`와 `reason`을 포함합니다. 사유는 `invalid_command`, `id_conflict`, `driver_error` 중 하나입니다.

## STT 결과

```json
{"v":1,"audio_id":"0123456700000001","text":"마이크 테스트입니다.","language":"ko","model":"gpt-transcribe","elapsed_ms":1500}
```

소요 시간은 예시입니다. 서버가 `--stt`로 실행될 때만 결과를 발행합니다.
STT는 별도 스레드에서 저장된 WAV를 OpenAI `gpt-transcribe` API로 전송합니다. `language`는 API 응답의 `languages` 중 첫 언어 코드이며 감지 결과가 없으면 빈 문자열입니다.
API 키는 PC 환경 변수 또는 Git에서 제외한 프로젝트 `.env`의 `OPENAI_API_KEY`에서만 읽으며 MQTT 메시지에는 포함하지 않습니다.
대기열이 가득 차거나 API 호출에 실패하면 WAV를 유지하고 `stt/error`로 알립니다. HTTP 오류·타임아웃에는 자동 API 재시도를 하지 않습니다.

```json
{"v":1,"audio_id":"0123456700000001","reason":"stt_queue_full"}
```

실패한 STT는 저장된 WAV를 `openai_stt.py --input ...`으로 다시 처리하실 수 있습니다.

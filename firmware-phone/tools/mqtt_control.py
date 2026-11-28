#!/usr/bin/env python3
"""장치에 MQTT 진동 명령을 보내고 모터 적용 결과를 확인합니다."""

import argparse
import json
import threading
import uuid

if __package__:
    from .mqtt_audio import DEVICE_PATTERN, ROOT
    from .mqtt_common import broker_arguments, new_client, publish_json
else:
    from mqtt_audio import DEVICE_PATTERN, ROOT
    from mqtt_common import broker_arguments, new_client, publish_json


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    broker_arguments(parser)
    parser.add_argument("--device", required=True, help="장치 로그에 출력된 ID입니다. 예: c6-aabbccddeeff")
    parser.add_argument("--duration-ms", type=int, default=300)
    parser.add_argument("--intensity", type=int, default=60)
    parser.add_argument("--timeout", type=float, default=10)
    args = parser.parse_args()
    if not DEVICE_PATTERN.fullmatch(args.device):
        parser.error("잘못된 device ID입니다.")
    if not 1 <= args.duration_ms <= 10000 or not 0 <= args.intensity <= 100:
        parser.error("duration-ms는 1..10000, intensity는 0..100입니다.")
    if not 1 <= args.port <= 65535 or args.timeout <= 0:
        parser.error("포트와 timeout을 확인해 주세요.")
    request_id = uuid.uuid4().hex
    base = f"{ROOT}/{args.device}"
    done = threading.Event()
    subscribed = threading.Event()
    response = []
    try:
        client = new_client(args, "wasd-control")
    except RuntimeError as error:
        print(f"오류: {error}")
        return 1

    def on_connect(client, userdata, flags, reason_code, properties):
        if not reason_code.is_failure:
            client.subscribe(base + "/events/vibration", qos=1)

    def on_subscribe(client, userdata, mid, reason_codes, properties):
        if not any(code.is_failure for code in reason_codes):
            subscribed.set()

    def on_message(client, userdata, message):
        try:
            value = json.loads(message.payload)
            if value.get("v") == 1 and value.get("request_id") == request_id:
                response.append(value)
                done.set()
        except (ValueError, UnicodeDecodeError, AttributeError):
            pass

    client.on_connect = on_connect
    client.on_subscribe = on_subscribe
    client.on_message = on_message
    try:
        client.connect_async(args.host, args.port, keepalive=20)
        client.loop_start()
        if not subscribed.wait(args.timeout):
            print("브로커 연결/구독 시간 초과입니다.")
            return 1
        command = {"v": 1, "request_id": request_id,
                   "duration_ms": args.duration_ms, "intensity": args.intensity}
        publish_json(client, base + "/commands/vibration", command)
        print("진동 명령 전송:", json.dumps(command, ensure_ascii=False))
        if not done.wait(args.timeout):
            print("장치 응답 시간 초과입니다. 장치 ID와 MQTT 연결 상태를 확인해 주세요.")
            return 1
        print("진동 응답:", json.dumps(response[0], ensure_ascii=False))
        return 0 if response[0].get("status") == "applied" else 1
    except (OSError, KeyboardInterrupt) as error:
        print(f"종료: {error}")
        return 1
    finally:
        client.disconnect()
        client.loop_stop()


if __name__ == "__main__":
    raise SystemExit(main())

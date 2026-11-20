"""로컬 MQTT 도구의 공통 연결 설정입니다."""

import json
import os
import uuid


def load_mqtt():
    try:
        import paho.mqtt.client as mqtt
    except ImportError as error:
        raise RuntimeError(".venv/bin/python -m pip install -r tools/requirements-mqtt.txt 명령으로 설치해 주세요.") from error
    return mqtt


def broker_arguments(parser):
    parser.add_argument("--host", default=os.getenv("MQTT_HOST", "127.0.0.1"), help="PC에서 접속할 MQTT 브로커 주소입니다.")
    parser.add_argument("--port", type=int, default=int(os.getenv("MQTT_PORT", "1883")))
    parser.add_argument("--username", default=os.getenv("MQTT_USERNAME"))
    parser.add_argument("--password", default=os.getenv("MQTT_PASSWORD"))


def new_client(args, prefix):
    mqtt = load_mqtt()
    client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2,
                         client_id=f"{prefix}-{uuid.uuid4().hex[:12]}",
                         protocol=mqtt.MQTTv311, clean_session=True)
    if args.username:
        client.username_pw_set(args.username, args.password)
    client.reconnect_delay_set(min_delay=1, max_delay=10)
    client.max_queued_messages_set(128)
    return client


def publish_json(client, topic, message):
    return client.publish(topic, json.dumps(message, ensure_ascii=False, separators=(",", ":")), qos=1, retain=False)

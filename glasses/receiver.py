"""VGA JPEG UDP 수신기. 실행: python receiver.py [--port 5000] [--no-display]"""

import argparse
import socket
import struct
import time

HEADER = struct.Struct("!4sIIQHH")
CHUNK_SIZE = 1400 - HEADER.size
MAX_FRAME_SIZE = 1024 * 1024
FRAME_TIMEOUT = 0.20
MAX_PENDING = 4


class Reassembler:
    def __init__(self):
        self.pending = {}

    def feed(self, packet, now):
        for key, value in list(self.pending.items()):
            if now - value[0] > FRAME_TIMEOUT:
                del self.pending[key]

        if len(packet) < HEADER.size:
            return None
        magic, frame_id, size, capture_us, index, count = HEADER.unpack_from(packet)
        if magic != b"CAM2" or not 0 < size <= MAX_FRAME_SIZE:
            return None
        if count != (size + CHUNK_SIZE - 1) // CHUNK_SIZE or index >= count:
            return None
        data = packet[HEADER.size:]
        expected = min(CHUNK_SIZE, size - index * CHUNK_SIZE)
        if len(data) != expected:
            return None

        if frame_id not in self.pending:
            if len(self.pending) >= MAX_PENDING:
                oldest = min(self.pending, key=lambda key: self.pending[key][0])
                del self.pending[oldest]
            self.pending[frame_id] = (now, size, count, capture_us, {})
        _, saved_size, saved_count, saved_capture_us, chunks = self.pending[frame_id]
        if (saved_size, saved_count, saved_capture_us) != (size, count, capture_us):
            return None
        chunks[index] = data
        if len(chunks) == count:
            del self.pending[frame_id]
            return frame_id, capture_us, b"".join(chunks[i] for i in range(count))
        return None


def main():
    import cv2
    import numpy as np

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bind", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=5000)
    parser.add_argument("--no-display", action="store_true",
                        help="디코딩 FPS만 측정합니다.")
    args = parser.parse_args()
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4 * 1024 * 1024)
    sock.bind((args.bind, args.port))
    sock.settimeout(0.01)
    reassembler = Reassembler()
    sender = None
    last_id = None
    latest = None
    frames = 0
    displayed_fps = 0.0
    last_report = time.monotonic()
    last_display = last_report
    print(f"UDP {args.bind}:{args.port} 수신 중 (종료: q 또는 Ctrl+C)")

    try:
        while True:
            try:
                packet, address = sock.recvfrom(2048)
            except socket.timeout:
                pass
            else:
                # 여러 카메라의 조각이 섞이지 않게 첫 송신기 하나만 받습니다.
                if sender is None:
                    sender = address
                if address == sender:
                    complete = reassembler.feed(packet, time.monotonic())
                    if complete is not None:
                        frame_id, capture_us, jpeg = complete
                        # 순서가 뒤집힌 이전 프레임은 표시하지 않습니다.
                        delta = 1 if last_id is None else (frame_id - last_id) & 0xFFFFFFFF
                        if 0 < delta < 0x80000000:
                            image = cv2.imdecode(np.frombuffer(jpeg, np.uint8), cv2.IMREAD_COLOR)
                            if image is not None:
                                last_id = frame_id
                                latest = image
                                frames += 1

            now = time.monotonic()
            if now - last_report >= 1:
                displayed_fps = frames / (now - last_report)
                print(f"RX/Decode: {displayed_fps:.1f} FPS")
                frames = 0
                last_report = now
            # 패킷마다 GUI를 호출하지 않고 표시 주기만 따로 제한합니다.
            if not args.no_display and now - last_display >= 1 / 60:
                if latest is not None:
                    preview = latest.copy()
                    cv2.putText(preview, f"RX {displayed_fps:.1f} FPS", (10, 25),
                                cv2.FONT_HERSHEY_SIMPLEX, 0.7, (0, 255, 0), 2)
                    cv2.imshow("ESP32-S3 VGA UDP", preview)
                if cv2.waitKey(1) & 0xFF == ord("q"):
                    break
                last_display = now
    except KeyboardInterrupt:
        pass
    finally:
        sock.close()
        if not args.no_display:
            cv2.destroyAllWindows()


if __name__ == "__main__":
    main()

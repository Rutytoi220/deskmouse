# Test script for cam_mouse_host.py protocol parsing (sends synthetic UDP packets)
import socket
import struct
import sys
import time

MAGIC = 0x434D
VERSION = 1
FMT = "<HBBIffffQ"


def send_test(host: str = "127.0.0.1", port: int = 9000) -> None:
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    seq = 1
    # 4 sub-pixel micro-movements of +0.4 should accumulate into +1 after 3 packets
    for i in range(4):
        pkt = struct.pack(FMT, MAGIC, VERSION, 0, seq, 0.4, -0.35, 0.0, 0.82, time.monotonic_ns())
        sock.sendto(pkt, (host, port))
        seq += 1
        time.sleep(0.01)
    # Simulated dropped seq (skip seq 5) + LMB down
    seq = 6
    pkt = struct.pack(FMT, MAGIC, VERSION, 1, seq, 0.0, 0.0, 0.0, 0.90, time.monotonic_ns())
    sock.sendto(pkt, (host, port))
    # LMB up + wheel tick
    seq = 7
    pkt = struct.pack(FMT, MAGIC, VERSION, 0, seq, 0.0, 0.0, 1.0, 0.90, time.monotonic_ns())
    sock.sendto(pkt, (host, port))
    sock.close()
    print("Sent 6 synthetic packets (including 1 simulated drop, sub-pixel deltas, LMB press/release, wheel).")


if __name__ == "__main__":
    target_port = int(sys.argv[1]) if len(sys.argv) > 1 else 9000
    send_test(port=target_port)

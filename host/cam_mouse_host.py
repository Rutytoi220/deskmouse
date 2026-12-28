#!/usr/bin/env python3
"""cam-mouse Linux virtual relative mouse receiver via /dev/uinput.

Listens on UDP (default 0.0.0.0:9000) for compact 32-byte little-endian packets:
  struct Packet {
      u16 magic;         // 0x434D
      u8  version;       // 1
      u8  buttons;       // bit0=LMB, bit1=RMB, bit2=MMB
      u32 seq;
      f32 dx;
      f32 dy;
      f32 wheel;
      f32 confidence;
      u64 timestamp_ns;
  }
"""

from __future__ import annotations

import argparse
import os
import signal
import socket
import struct
import sys
import time
from typing import Optional

MAGIC = 0x434D
VERSION = 1
PACKET_FMT = "<HBBIffffQ"
PACKET_SIZE = struct.calcsize(PACKET_FMT)  # 32 bytes

BTN_MASK_LMB = 1 << 0
BTN_MASK_RMB = 1 << 1
BTN_MASK_MMB = 1 << 2

UINPUT_PATH = "/dev/uinput"


def check_uinput_access() -> None:
    """Validate /dev/uinput exists and is writable, printing an exact fix if not."""
    if not os.path.exists(UINPUT_PATH):
        print(
            f"error: {UINPUT_PATH} does not exist.\n"
            "Fix (load uinput kernel module):\n"
            "  sudo modprobe uinput",
            file=sys.stderr,
        )
        sys.exit(1)
    if not os.access(UINPUT_PATH, os.R_OK | os.W_OK):
        print(
            f"error: missing write permission on {UINPUT_PATH}.\n"
            "One-line fix (udev rule + input group, then log out/in or run `newgrp input`):\n"
            "  echo 'KERNEL==\"uinput\", GROUP=\"input\", MODE=\"0660\", OPTIONS+=\"static_node=uinput\"' "
            "| sudo tee /etc/udev/rules.d/99-uinput.rules "
            "&& sudo usermod -aG input \"$USER\" "
            "&& sudo udevadm control --reload-rules && sudo udevadm trigger",
            file=sys.stderr,
        )
        sys.exit(1)


def create_virtual_mouse():
    """Create a virtual relative mouse device using python-evdev."""
    check_uinput_access()
    try:
        from evdev import UInput, ecodes as e
    except ImportError:
        print(
            "error: python-evdev is not installed.\n"
            "Install it with: sudo pacman -S python-evdev  (or: pip install evdev)",
            file=sys.stderr,
        )
        sys.exit(1)

    capabilities = {
        e.EV_REL: [e.REL_X, e.REL_Y, e.REL_WHEEL],
        e.EV_KEY: [e.BTN_LEFT, e.BTN_RIGHT, e.BTN_MIDDLE],
    }
    try:
        ui = UInput(capabilities, name="cam-mouse-virtual-pointer", version=0x0001)
    except PermissionError:
        check_uinput_access()
        raise
    return ui, e


def parse_packet(data: bytes) -> Optional[tuple[int, int, int, float, float, float, float, int]]:
    if len(data) != PACKET_SIZE:
        return None
    magic, version, buttons, seq, dx, dy, wheel, confidence, ts_ns = struct.unpack(PACKET_FMT, data)
    if magic != MAGIC or version != VERSION:
        return None
    return version, buttons, seq, dx, dy, wheel, confidence, ts_ns


def run(args: argparse.Namespace) -> int:
    ui = None
    e = None
    if not args.dry_run:
        ui, e = create_virtual_mouse()
        print(f"Created virtual mouse device: {ui.device.path if ui.device else ui.name}")
    else:
        print("Running in --dry-run mode (no /dev/uinput events will be emitted)")

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind((args.bind, args.port))
    sock.settimeout(0.25)
    print(f"Listening on UDP {args.bind}:{args.port} (packet size={PACKET_SIZE} bytes)")

    stop = False

    def handle_sig(_signum, _frame):
        nonlocal stop
        stop = True

    signal.signal(signal.SIGINT, handle_sig)
    signal.signal(signal.SIGTERM, handle_sig)

    # Fractional sub-pixel remainders so slow micro-movements are not truncated.
    rem_x = 0.0
    rem_y = 0.0
    rem_wheel = 0.0

    prev_buttons = 0
    last_seq: Optional[int] = None
    dropped = 0
    invalid = 0

    packets_window = 0
    last_conf = 0.0
    last_stats_time = time.monotonic()

    try:
        while not stop:
            try:
                data, addr = sock.recvfrom(2048)
            except socket.timeout:
                data = None
                addr = None

            now = time.monotonic()
            if data is not None:
                parsed = parse_packet(data)
                if parsed is None:
                    invalid += 1
                    if args.verbose:
                        print(f"[drop] invalid packet len={len(data)} from {addr}")
                else:
                    _ver, buttons, seq, dx, dy, wheel, confidence, ts_ns = parsed
                    if last_seq is not None:
                        delta_seq = (seq - last_seq) & 0xFFFFFFFF
                        if delta_seq == 0 or delta_seq > 0x80000000:
                            # Duplicate or out-of-order older packet; ignore for motion/seq stats
                            pass
                        elif delta_seq > 1:
                            dropped += delta_seq - 1
                    last_seq = seq
                    last_conf = confidence
                    packets_window += 1

                    # Accumulate float deltas and extract integer steps
                    rem_x += dx
                    rem_y += dy
                    rem_wheel += wheel

                    ix = int(rem_x)
                    iy = int(rem_y)
                    iw = int(rem_wheel)

                    rem_x -= ix
                    rem_y -= iy
                    rem_wheel -= iw

                    btn_changed = buttons ^ prev_buttons

                    if args.dry_run:
                        if args.verbose or btn_changed or ix or iy or iw:
                            print(
                                f"seq={seq} btn=0x{buttons:02x} "
                                f"raw=({dx:+.3f},{dy:+.3f}) int=({ix:+d},{iy:+d}) "
                                f"rem=({rem_x:+.3f},{rem_y:+.3f}) "
                                f"wheel={wheel:+.3f}({iw:+d}) conf={confidence:.3f} ts={ts_ns}"
                            )
                    else:
                        assert ui is not None and e is not None
                        dirty = False
                        if ix != 0:
                            ui.write(e.EV_REL, e.REL_X, ix)
                            dirty = True
                        if iy != 0:
                            ui.write(e.EV_REL, e.REL_Y, iy)
                            dirty = True
                        if iw != 0:
                            ui.write(e.EV_REL, e.REL_WHEEL, iw)
                            dirty = True

                        if btn_changed & BTN_MASK_LMB:
                            ui.write(e.EV_KEY, e.BTN_LEFT, 1 if (buttons & BTN_MASK_LMB) else 0)
                            dirty = True
                        if btn_changed & BTN_MASK_RMB:
                            ui.write(e.EV_KEY, e.BTN_RIGHT, 1 if (buttons & BTN_MASK_RMB) else 0)
                            dirty = True
                        if btn_changed & BTN_MASK_MMB:
                            ui.write(e.EV_KEY, e.BTN_MIDDLE, 1 if (buttons & BTN_MASK_MMB) else 0)
                            dirty = True

                        if dirty:
                            ui.syn()

                    prev_buttons = buttons

            elapsed = now - last_stats_time
            if args.verbose and elapsed >= 1.0:
                pps = packets_window / elapsed if elapsed > 0 else 0.0
                print(
                    f"[stats] {pps:6.1f} pkt/s | dropped={dropped} | invalid={invalid} "
                    f"| last_conf={last_conf:.3f} | rem=({rem_x:+.2f},{rem_y:+.2f})"
                )
                packets_window = 0
                last_stats_time = now
    finally:
        # Release any stuck mouse buttons on shutdown.
        if ui is not None and e is not None and prev_buttons:
            if prev_buttons & BTN_MASK_LMB:
                ui.write(e.EV_KEY, e.BTN_LEFT, 0)
            if prev_buttons & BTN_MASK_RMB:
                ui.write(e.EV_KEY, e.BTN_RIGHT, 0)
            if prev_buttons & BTN_MASK_MMB:
                ui.write(e.EV_KEY, e.BTN_MIDDLE, 0)
            ui.syn()
        if ui is not None:
            ui.close()
        sock.close()
    return 0


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="cam-mouse Linux /dev/uinput UDP receiver")
    p.add_argument("--bind", default="0.0.0.0", help="UDP bind address (default: 0.0.0.0)")
    p.add_argument("--port", type=int, default=9000, help="UDP port (default: 9000)")
    p.add_argument(
        "--dry-run",
        action="store_true",
        help="Parse and log deltas without opening /dev/uinput or moving the cursor",
    )
    p.add_argument(
        "--verbose",
        action="store_true",
        help="Print periodic packets/s, dropped seq count, and last confidence",
    )
    return p


if __name__ == "__main__":
    raise SystemExit(run(build_parser().parse_args()))

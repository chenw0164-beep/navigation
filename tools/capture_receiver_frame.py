"""Capture without reset; optionally issue the existing navigation redraw command."""
import argparse
from pathlib import Path
import time
import serial
from PIL import Image


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("output", type=Path)
    parser.add_argument("--port", default="COM18")
    parser.add_argument("--refresh-nav", action="store_true")
    args = parser.parse_args()
    link = serial.Serial(port=None, baudrate=115200, timeout=0.2)
    link.dtr = False
    link.rts = False
    link.port = args.port
    data = bytearray()
    needed = 360 * 360 * 2
    try:
        link.open()
        link.reset_input_buffer()
        if args.refresh_nav:
            link.write(b"nav\r")
            time.sleep(0.3)
        link.write(b"dump\r")
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            data.extend(link.read(link.in_waiting or 8192))
            start = data.find(b"FB565")
            if start >= 0 and len(data) >= start + 5 + needed:
                raw = data[start + 5:start + 5 + needed]
                image = Image.new("RGB", (360, 360))
                pixels = []
                for offset in range(0, needed, 2):
                    value = raw[offset] | (raw[offset + 1] << 8)
                    pixels.append((((value >> 11) & 31) * 255 // 31,
                                   ((value >> 5) & 63) * 255 // 63,
                                   (value & 31) * 255 // 31))
                image.putdata(pixels)
                args.output.parent.mkdir(parents=True, exist_ok=True)
                image.save(args.output)
                print(f"Read-only framebuffer capture: {args.output}, {len(raw)} bytes")
                return
        raise RuntimeError("Framebuffer response incomplete; no page/reset command was sent")
    finally:
        if link.is_open:
            link.close()


if __name__ == "__main__":
    main()

"""Observe the user's active navigation; never injects a navigation or GPS frame."""
from pathlib import Path
import json
import re
import subprocess
import sys
from flash_traffic_pilot_receiver import capture

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "release/navigation-clock-fix-20261127"


def main():
    OUT.mkdir(exist_ok=True)
    log = capture(12)
    (OUT / "navigation-live.log").write_text(log, encoding="utf-8")
    stats = []
    for line in log.splitlines():
        if "[LCD]" not in line:
            continue
        values = dict(re.findall(r"(\w+)=(-?\d+)", line))
        stats.append({key: int(value) for key, value in values.items()})
    report = dict(user_started_navigation=True, injected_navigation_or_gps=False,
                  live_stats=stats, nav_frames=len(re.findall(r"nav=1 arrived=", log)),
                  navigation_page_confirmed=any(s.get("valid") == 1 and s.get("nav") == 1
                      and s.get("data") == 1 and s.get("hold") == 1 and s.get("page") == 1
                      and s.get("freeze") == 0 for s in stats),
                  lcd_timeouts=max((s.get("timeouts", 0) for s in stats), default=0),
                  panic=any(p in log for p in ("Guru Meditation", "panic'ed", "abort() was called")))
    (OUT / "navigation-live-check.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    for line in log.splitlines():
        if "[LCD]" in line or "[BLE]" in line:
            print(line)
    print(json.dumps(report, ensure_ascii=False, indent=2))
    subprocess.run([sys.executable, str(ROOT / "tools/capture_receiver_frame.py"),
                    str(OUT / "navigation-framebuffer-after.png")], check=True)


if __name__ == "__main__":
    main()

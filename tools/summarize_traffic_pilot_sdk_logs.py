"""Read only retained SDK diagnostics; emit counts and redacted evidence, not IDs or positions."""
from collections import Counter
from datetime import datetime, timezone, timedelta
from pathlib import Path
import json
import re

ROOT = Path(__file__).resolve().parents[1]
LOGS = ROOT / "research/traffic-pilot-status2-20261127"
ZONE = timezone(timedelta(hours=8))


def timestamp(value):
    try:
        return datetime.fromtimestamp(float(value), ZONE).isoformat()
    except (ValueError, OverflowError, OSError):
        return None


def inspect(path):
    counts = Counter()
    categories = Counter()
    first = {}
    last = {}
    req_nonzero = 0
    distinct_reqs = set()
    total = 0
    for line in path.open(encoding="utf-8", errors="replace"):
        total += 1
        match = re.search(r"GetLightInfo: ret=(\d+), cur_tm=([\d.]+), lastreq=([\d.]+)", line)
        if match:
            code, when, req = match.groups()
            counts[code] += 1
            first.setdefault(code, timestamp(when))
            last[code] = timestamp(when)
            if float(req) > 0:
                req_nonzero += 1
                distinct_reqs.add(req)
            continue
        low = line.lower()
        for name, pattern in {
            "geo_position": r"geopos|updatepos|location|gps",
            "login": r"login",
            "init_ok": r"init.*ok",
            "authorization_failure": r"unauthorized|signature.*fail|auth.*fail|permission denied",
            "request_response": r"request|response|send|recv|http",
            "phase_data": r"phase|curstate|lightstate|lampstatus|countdown|tlis"
        }.items():
            if re.search(pattern, low):
                categories[name] += 1
    return dict(file=path.name, lines=total, result_codes=dict(counts),
                first_observed_time=first, last_observed_time=last,
                nonzero_request_time_observations=req_nonzero,
                distinct_positive_request_times=len(distinct_reqs),
                keyword_line_counts=dict(categories),
                scope="Counts from retained vendor logs; code 0 does not by itself prove a covered intersection or correct lamp data.")


def main():
    result = dict(date="2026-11-27", current=inspect(LOGS / "sdk-current.log"),
                  history=inspect(LOGS / "sdk-history.log"))
    (LOGS / "sdk-log-summary.json").write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()

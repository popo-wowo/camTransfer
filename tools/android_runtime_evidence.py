"""Read-only Android diagnostic evidence. Counts observed facts, never drives the app."""
import argparse
import json
import os
import re
import shutil
import subprocess
from pathlib import Path

BARRIERS = (
    "PAIRED_OR_RECONNECTED", "TRANSFER_AUTHORIZED", "CAMERA_ACCESS_POINT_READY",
    "WIFI_BOUND", "PTP_TRANSPORT_CONNECTED", "PTP_INIT_ACKNOWLEDGED", "PTP_SESSION_OPENED",
    "FUNCTION_NEGOTIATED", "GALLERY_SESSION_PREPARED", "PREPARED_CAMERA_SESSION",
)
ITEM = (
    ("DOWNLOAD_TRANSFER_VERIFIED", "DOWNLOAD_RUNTIME"),
    ("MEDIA_STORE_PUBLISHED", "MEDIA_STORE"),
    ("MEDIA_STORE_READBACK_VERIFIED", "MEDIA_STORE"),
    ("DOWNLOAD_ITEM_COMPLETED", "DOWNLOAD_RUNTIME"),
)
ENTRY = re.compile(r"^(?:\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d{3} )?\[CameraRuntime\] (event=\S+ .+)$")
IDENTIFIER = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")


def count(value):
    return int(value) if re.fullmatch(r"[0-9]{1,19}", value or "") else None


def identifier(fields, name):
    value = fields.get(name, "")
    if value != "none" and IDENTIFIER.fullmatch(value):
        return value


def report(rows):
    barrier = 0
    query = resolved = installed = None
    ready, transfers = {}, {}
    failures = []
    stopped = False
    for line, f in rows:
        event, owner = f["event"], f["owner"]
        success = f.get("outcome") == "SUCCESS"
        if ((event == "CONNECTION_BARRIER_FAILED" and owner == "CONNECTION_ORCHESTRATOR")
                or (owner == "RUNTIME" and event in ("TRANSPORT_LOST", "SYSTEM_STOPPED"))
                or (event == "SERVICE_DESTROYED" and owner == "SERVICE")):
            stopped = True
            failures.append([line, event])
        if stopped or f["executionState"] == "RECOVERING":
            continue
        if owner == "CONNECTION_ORCHESTRATOR" and event == "CONNECTION_BARRIER_COMPLETED":
            step = f.get("commandType")
            if step in BARRIERS:
                if barrier == len(BARRIERS) or step != BARRIERS[barrier] or not success:
                    stopped = True
                    failures.append([line, "INCOMPLETE_OR_UNORDERED_BARRIERS"])
                else:
                    barrier += 1
            continue
        if barrier != len(BARRIERS):
            continue
        q, c = identifier(f, "queryID"), identifier(f, "catalogID")
        n = count(f.get("acceptedCount"))
        if owner == "CATALOG_RUNTIME":
            if event == "CATALOG_QUERY_STARTED":
                query, resolved, installed = q, None, None
            elif event == "CATALOG_RESOLVED" and q and q == query:
                resolved = n if success else None
            elif event == "CATALOG_INSTALLED":
                installed = c if success and q and q == query and n is not None and n == resolved else None
        if (event == "RUNTIME_EXECUTION_TRANSITION" and owner == "RUNTIME" and success
                and f["executionState"] == "GALLERY_READY" and c and c == installed):
            ready.setdefault(c, {"line": line, "objects": resolved})
        key = identifier(f, "batchID"), identifier(f, "transferID")
        if None in key or f["executionState"] != "DOWNLOADING":
            continue
        if event == "MEDIA_STORE_FAILED" and owner == "MEDIA_STORE":
            transfers.pop(key, None)
            failures.append([line, event])
        if (event, owner) not in ITEM:
            continue
        size = count(f.get("bytes"))
        index = ITEM.index((event, owner))
        seen, expected, _ = transfers.get(key, (0, size, None))
        if success and size and size == expected and index == seen:
            transfers[key] = (seen + 1, size, line)
        else:
            transfers[key] = (-1, None, line)
    return {
        "first_line": rows[0][0],
        "last_confirmed_barrier": BARRIERS[barrier - 1] if barrier else None,
        "last_resolution_count": resolved,
        "last_install_confirmed": bool(installed),
        "gallery_ready_observations": list(ready.values()),
        "completed_items": [{"line": line, "bytes": size} for stage, size, line in transfers.values()
                            if stage == len(ITEM)],
        "interruptions": failures,
    }


def analyze(raw):
    sessions = {}
    for number, line in enumerate(raw.splitlines(), 1):
        match = ENTRY.fullmatch(line)
        if not match:
            continue
        parts = match.group(1).split()
        f = dict(p.split("=", 1) for p in parts if "=" in p)
        if len(f) != len(parts) or not f.get("owner") or not f.get("executionState"):
            continue
        key = identifier(f, "sessionID"), count(f.get("generation"))
        if None not in key:
            sessions.setdefault(key, []).append((number, f))
    return [report(rows) for rows in sessions.values()]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--log", type=Path, help="local diagnostic export, otherwise use adb")
    source.add_argument("--serial", help="select one authorized debug device")
    args = parser.parse_args()
    try:
        if args.log:
            data = args.log.read_bytes()
        else:
            sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT", "")
            adb = shutil.which("adb") or (str(Path(sdk) / "platform-tools/adb") if sdk else "adb")
            cmd = [adb] + (["-s", args.serial] if args.serial else [])
            data = subprocess.run(cmd + ["exec-out", "run-as", "com.camtransfer", "cat",
                                         "cache/diagnostics/camtransfer-diagnostic-log.txt"],
                                  check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=15).stdout
    except (OSError, subprocess.SubprocessError):
        parser.error("Cannot read the log. Check the file, authorized device and debug package.")
    observations = analyze(data.decode("utf-8", "replace"))
    if not observations:
        parser.error("No session-scoped CameraRuntime observations found.")
    print(json.dumps(observations, indent=2))


if __name__ == "__main__":
    main()

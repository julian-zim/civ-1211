"""Run a bounded CPU fine-tune against an accelerated Fabric GameTest on an isolated world."""

import argparse
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import time

from .monitor import read_history, report_live


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--checkpoint", type=Path)
    parser.add_argument("--decisions", type=int, default=128)
    parser.add_argument("--offline", action="store_true", help="Use cached Gradle dependencies only")
    args = parser.parse_args()
    if not 32 <= args.decisions <= 4096:
        parser.error("Choose between 32 and 4096 decisions")
    root = Path(__file__).resolve().parents[2]
    out = args.out.resolve()
    out.mkdir(exist_ok=False, parents=True)
    stop = out / "stop"
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = str(sock.getsockname()[1])

    env = {k: v for k, v in os.environ.items() if not k.startswith("CIV_")}
    env["PYTHONPATH"] = str(root / "python")
    live = [sys.executable, "-m", "civ.live", "--train", "--batch-size", "16",
            "--port", port, "--run-dir", str(out), "--stop-file", str(stop)]
    if args.checkpoint:
        live += ["--checkpoint", str(args.checkpoint.resolve())]
    game = [str(root / ("gradlew.bat" if os.name == "nt" else "gradlew")), "runGameTest",
            "--rerun", "--no-configuration-cache"]
    if args.offline:
        game.append("--offline")
    if "JAVA_HOME_21_X64" in env:
        game.append("-Porg.gradle.java.installations.fromEnv=JAVA_HOME_21_X64")
    env.update(CIV_ENABLED="true", CIV_GAMECHECK="true", CIV_PORT=port,
               CIV_EDITS="true", CIV_CHECK_DECISIONS=str(args.decisions), CIV_INTERVAL="10")
    with (out / "policy.log").open("w") as log:
        policy = subprocess.Popen(live, cwd=root, env=env, stdout=log, stderr=subprocess.STDOUT)
        try:
            deadline = time.monotonic() + 120
            while "CIV_READY" not in (out / "policy.log").read_text(errors="replace"):
                if policy.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError(f"Trainer did not start. See {out / 'policy.log'}")
                time.sleep(0.25)
            subprocess.run(game, cwd=root, env=env, check=True)
        finally:
            stop.touch()
            try:
                policy.wait(timeout=30)
            except subprocess.TimeoutExpired:
                policy.kill()
                policy.wait()
                raise
    logs = read_history(out / "metrics.jsonl")
    updates = [row for row in logs if row["type"] == "update"]
    if policy.returncode or not updates or not (out / "latest.pt").is_file():
        raise RuntimeError(f"Missing live update or clean exit. Inspect {out}")
    report_live(logs, len(logs))
    print(json.dumps({"updates": len(updates), "acknowledged": updates[-1]["samples"],
                      "checkpoint": str(out / "latest.pt")}))


if __name__ == "__main__":
    main()

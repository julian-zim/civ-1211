"""Inspect Civ metrics without importing PyTorch on the login node."""

import argparse
from collections import Counter
import csv
import json
import math
from pathlib import Path
import time


def read_history(path):
    rows = []
    with path.open(encoding="utf-8") as log:
        for line in log:
            if not line.endswith("\n"):
                break  # concurrent append
            row = json.loads(line)
            for name, value in row.items():
                if isinstance(value, float) and not math.isfinite(value):
                    raise ValueError(f"Non-finite {name} at step {row['step']}")
            # A resumed run can replay history after the last durable checkpoint.
            if "type" not in row:
                while rows and rows[-1]["step"] >= row["step"]:
                    rows.pop()
            rows.append(row)
    return rows


def report_live(rows, window):
    batches = [r for r in rows if r["type"] == "batch"][-window:]
    updates = [r for r in rows if r["type"] == "update"][-window:]
    if updates:
        report(updates, window)
    if not batches:
        print("Waiting for Minecraft", flush=True)
        return
    actions, successes = Counter(), Counter()
    for row in batches:
        actions.update(row["actions"])
        successes.update(row["successes"])
    applied = sum(row["applied"] for row in batches)
    weighted = sum(row["reward"] * row["applied"] for row in batches)
    latency = sorted(row["latency_ms"] for row in batches)
    p95 = latency[math.ceil(0.95 * len(latency)) - 1]
    deaths = sum(row["deaths"] for row in batches)
    print(f"Live over {len(batches)} batches  applied={applied}  deaths={deaths}"
          f"  reward={weighted / max(1, applied):.5g}  p95={p95:.2f}ms", flush=True)
    if batches[-1].get("mean"):
        print("Current villagers", " ".join(
            f"{k}={v:.2f}" for k, v in batches[-1]["mean"].items()
        ), flush=True)
    if actions:
        print("Successful / applied", " ".join(
            f"{k}={successes[k]}/{n}" for k, n in actions.most_common(5)
        ), flush=True)


def report(rows, window):
    recent = rows[-window:]
    last = recent[-1]
    metrics = [f"Update {last['step']}"]
    if "samples" in last:
        metrics.append(f"{last['samples']:,} samples")
    for key in ("sps", "reward", "entropy", "value_loss", "kl", "clip_fraction", "grad_norm", "gpu_peak_mib"):
        values = [row[key] for row in recent if key in row]
        if values:
            metrics.append(f"{key}={sum(values) / len(values):.5g}")
    print("  ".join(metrics), flush=True)
    checks = [row for row in rows if "eval_reward" in row]
    if checks:
        score = checks[-1]
        best = max(checks, key=lambda row: row["eval_reward"])
        print(f"Validation {score['step']}  reward={score['eval_reward']:.5g}"
              f"  random={score['eval_random']:.5g}  best={best['eval_reward']:.5g} at {best['step']}",
              flush=True)
    for prefix in ("action_", "eval_action_"):
        source = checks[-1] if checks and prefix.startswith("eval_") else last
        top = sorted(((value, key[len(prefix):]) for key, value in source.items()
                      if key.startswith(prefix)), reverse=True)[:5]
        if top:
            label = "Validation actions" if prefix.startswith("eval_") else "Training actions"
            print(label, " ".join(f"{name}={value:.1%}" for value, name in top), flush=True)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("run", type=Path)
    p.add_argument("--window", type=int, default=10, help="Average the last N logged updates")
    p.add_argument("--follow", action="store_true", help="Refresh as the log grows, until Ctrl+C")
    p.add_argument("--csv", type=Path, help="Export all metrics to this CSV file")
    args = p.parse_args()
    if args.window < 1:
        p.error("--window must be positive")
    if args.csv and args.csv.suffix.lower() != ".csv":
        p.error("--csv must name a .csv file")
    path = args.run / "metrics.jsonl"
    previous = None
    while True:
        if path.exists():
            stamp = path.stat().st_mtime_ns
            if stamp != previous:
                rows = read_history(path)
                if rows:
                    if "type" in rows[-1]:
                        report_live(rows, args.window)
                    else:
                        report(rows, args.window)
                    if args.csv:
                        flat = []
                        for row in rows:
                            record = {}
                            for name, value in row.items():
                                if isinstance(value, dict):
                                    record.update({f"{name}_{k}": v for k, v in value.items()})
                                else:
                                    record[name] = value
                            flat.append(record)
                        names = dict.fromkeys(k for row in flat for k in row)
                        with args.csv.open("w", newline="", encoding="utf-8") as f:
                            writer = csv.DictWriter(f, fieldnames=list(names))
                            writer.writeheader()
                            writer.writerows(flat)
                previous = stamp
        elif not args.follow:
            p.error(f"No metrics yet in {path}")
        if not args.follow:
            return
        time.sleep(5)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass

"""Serve one Minecraft JVM on loopback. Train only on actions acknowledged by the server."""

import argparse
from collections import Counter
import json
from pathlib import Path
import signal
import socket
import time

import torch
from torch.nn.utils.rnn import pad_sequence

from .learner import Learner, Policy, Rollout
from .spec import ACTIONS, FEATURES, VERSION


def validate(req):
    if (not isinstance(req, dict) or type(req.get("version")) is not int or req.get("version") != VERSION
            or req.get("features") != list(FEATURES) or req.get("actions") != list(ACTIONS)):
        raise ValueError("Incompatible Civ protocol")
    if (not isinstance(req.get("session"), str) or not 1 <= len(req["session"]) <= 64
            or type(req.get("seq")) is not int or req["seq"] <= 0):
        raise ValueError("Invalid session or sequence")
    rows = req.get("rows")
    if not isinstance(rows, list) or not 1 <= len(rows) <= 512:
        raise ValueError("Invalid batch size")
    seen = set()
    for row in rows:
        if not isinstance(row, dict) or type(row.get("id")) is not int or row["id"] in seen:
            raise ValueError("Invalid or duplicate agent")
        seen.add(row["id"])
        if (type(row.get("ack")) is not int or not 0 <= row["ack"] < req["seq"]
                or type(row.get("done")) is not bool or type(row.get("success")) is not bool
                or type(row.get("reward")) not in (int, float) or not -5 <= row["reward"] <= 5):
            raise ValueError("Bad outcome")
        if row["done"]:
            continue
        obs, mask = row.get("obs"), row.get("mask")
        if (not isinstance(obs, list) or len(obs) != len(FEATURES)
                or not all(type(v) in (float, int) and 0 <= v <= 1 for v in obs)
                or not isinstance(mask, list) or len(mask) != len(ACTIONS)
                or not all(type(v) is bool for v in mask) or not any(mask)):
            raise ValueError("Bad features or action mask")


class Service:
    def __init__(self, policy, output, train=False, batch_size=1024, resume=False, seed=42, sample=False):
        self.policy = policy
        self.device = next(policy.parameters()).device
        self.output = output
        self.batch_size = batch_size
        self.learner = Learner(policy, lr=1e-4) if train else None
        self.session = None
        self.seq = self.step = self.samples = self.count = 0
        self.pending = {}
        self.fragments = []
        self.seed = seed
        self.greedy = not (sample or train)
        if resume:
            extra = {}
            self.step = self.learner.load(output / "latest.pt", extra=extra)
            if extra.get("mode") != "live":
                raise ValueError("Expected live checkpoint, use --checkpoint to initialize from simulator")
            self.samples = extra["samples"]

    def log(self, **fields):
        record = dict(time=time.time(), step=self.step, samples=self.samples, **fields)
        with (self.output / "metrics.jsonl").open("a", encoding="utf-8") as f:
            print(json.dumps(record, allow_nan=False), file=f)

    def update(self):
        if not self.learner or not self.count:
            return
        obs, mask, action, logp, value, reward, done, valid = [], [], [], [], [], [], [], []
        initial, bootstrap = [], []
        for fragment in self.fragments:
            initial.append(fragment[0][2])
            bootstrap.append(fragment[-1][-1])
            for buffer, column in zip((obs, mask, action, logp, value, reward, done, valid),
                                      (0, 1, 3, 4, 5, 6, 7, 8)):
                buffer.append(torch.stack([x[column] for x in fragment]))
        batch = Rollout(pad_sequence(obs), pad_sequence(mask), torch.stack(initial),
                        pad_sequence(action), pad_sequence(logp), pad_sequence(value),
                        pad_sequence(reward), pad_sequence(done), torch.stack(bootstrap),
                        pad_sequence(valid))
        metrics = self.learner.update(batch, epochs=3)
        self.step += 1
        self.learner.save(self.output / "latest.pt", self.step, mode="live", samples=self.samples,
                          seed=self.seed)
        self.log(type="update", transitions=self.count, **metrics)
        print(f"update={self.step} samples={self.samples} reward={metrics['reward']:.4f}", flush=True)
        self.fragments.clear()
        self.count = 0

    def decide(self, req):
        validate(req)
        if self.session != req["session"]:
            self.pending.clear()
            self.seq = 0
            self.session = req["session"]
        if req["seq"] <= self.seq:
            raise ValueError("Out-of-order batch")
        start = time.perf_counter()
        self.seq = req["seq"]
        rows = req["rows"]
        # There is at most one outstanding proposal per entity. A missing row,
        # fallback, timeout or skipped action cuts that agent's sequence.
        prev = {r["id"]: self.pending[r["id"]] for r in rows if r["id"] in self.pending
                and self.pending[r["id"]][0] == r["ack"]}
        self.pending.clear()
        active = [r for r in rows if not r["done"]]
        index = {r["id"]: i for i, r in enumerate(active)}
        zero = self.policy.initial(1)[0]
        if active:
            obs = torch.tensor([r["obs"] for r in active], device=self.device, dtype=torch.float32)
            mask = torch.tensor([r["mask"] for r in active], device=self.device)
            state = torch.stack([prev[i][1] if i in prev else zero for i in index])
        if self.learner and active and prev:
            _, _, bootstrap, _ = self.policy.act(obs, mask, state, greedy=True)
        counts = Counter()
        outcomes = Counter()
        continuing = {}
        total = 0.0
        for row in rows:
            key = row["id"]
            if key not in prev:
                continue
            _, _, transition, fragment, name = prev[key]
            counts[name] += 1
            outcomes[name] += int(row["success"])
            total += row["reward"]
            self.samples += 1
            if self.learner:
                if not fragment:
                    self.fragments.append(fragment)
                end_value = zero[0] if row["done"] else bootstrap[index[key]]
                fragment.append((*transition, torch.tensor(float(row["reward"]), device=self.device),
                                 torch.tensor(row["done"], device=self.device),
                                 torch.tensor(True, device=self.device), end_value))
                self.count += 1
                if len(fragment) < 64:
                    continuing[key] = fragment
        if self.count >= self.batch_size:
            self.update()
            continuing.clear()
        choices = []
        if active:
            actions, logp, values, next_state = self.policy.act(obs, mask, state, greedy=self.greedy)
            for (key, j), selected in zip(index.items(), actions.tolist()):
                name = ACTIONS[selected]
                token = obs[j], mask[j], state[j], actions[j], logp[j], values[j]
                self.pending[key] = (self.seq, next_state[j], token, continuing.get(key, []), name)
                choices.append(dict(id=key, action=name))
        averages = {}
        if active:
            for name in ("health", "hunger", "food", "materials", "gear", "shelter",
                         "trust", "knowledge", "alarm", "unread", "peer", "threat"):
                column = FEATURES.index(name)
                averages[name] = sum(r["obs"][column] for r in active) / len(active)
        self.log(type="batch", seq=self.seq, requests=len(active), applied=len(prev), mean=averages,
                 deaths=sum(r["done"] for r in rows), actions=counts, successes=outcomes,
                 reward=total / max(1, len(prev)), latency_ms=1000 * (time.perf_counter() - start))
        return dict(version=VERSION, seq=self.seq, choices=choices)


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--device", default="cpu", choices=("cpu", "cuda"))
    p.add_argument("--port", type=int, default=8765)
    p.add_argument("--run-dir", required=True, type=Path)
    p.add_argument("--train", action="store_true", help="Sample actions and fine-tune using real rewards")
    p.add_argument("--sample", action="store_true", help="Sample during inference for more varied behavior")
    p.add_argument("--batch-size", type=int, default=1024)
    p.add_argument("--idle-timeout", type=int, default=0,
                   help="Save and exit after this many seconds without a valid batch (0 disables)")
    p.add_argument("--stop-file", type=Path, help="Flush the last rollout and exit when this file appears")
    p.add_argument("--seed", type=int, default=42)
    start = p.add_mutually_exclusive_group()
    start.add_argument("--resume", action="store_true")
    start.add_argument("--checkpoint", type=Path)
    args = p.parse_args(argv)
    if not args.train and not args.checkpoint:
        p.error("Inference requires --checkpoint")
    if args.batch_size < 1 or not 1 <= args.port <= 65535:
        p.error("Expected positive batch size and valid port")
    args.run_dir.mkdir(parents=True, exist_ok=True)
    latest = args.run_dir / "latest.pt"
    if not args.resume and (latest.exists() or (args.run_dir / "metrics.jsonl").exists()):
        p.error("Use a new run directory or --train --resume")
    if args.resume and not latest.is_file():
        p.error("No live latest.pt found")
    torch.manual_seed(args.seed)
    torch.set_num_threads(1)
    init = latest if args.resume else args.checkpoint
    policy = Policy.load(init, args.device) if init else Policy().to(args.device)
    service = Service(policy, args.run_dir, args.train, args.batch_size, args.resume, args.seed, args.sample)
    stop = False

    def shutdown(*_):
        nonlocal stop
        stop = True

    for sig in (signal.SIGINT, signal.SIGTERM):
        signal.signal(sig, shutdown)
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", args.port))
        listener.listen(4)
        listener.settimeout(0.5)
        service.log(type="startup", torch=str(torch.__version__), config=vars(args) | {
            "checkpoint": str(init), "run_dir": str(args.run_dir), "stop_file": str(args.stop_file)})
        print("CIV_READY", flush=True)
        last_batch = time.monotonic()
        while not stop:
            if args.stop_file and args.stop_file.exists():
                break
            if args.idle_timeout > 0 and time.monotonic() - last_batch > args.idle_timeout:
                break
            try:
                conn, _ = listener.accept()
            except TimeoutError:
                continue
            with conn:
                conn.settimeout(2)
                try:
                    with conn.makefile("rb") as stream:
                        line = stream.readline(524289)
                    if len(line) > 524288 or not line.endswith(b"\n"):
                        raise ValueError("Incomplete or oversized request")
                    req = json.loads(line)
                    validate(req)
                    if service.session == req["session"] and req["seq"] <= service.seq:
                        raise ValueError("Repeated sequence")
                except (ValueError, RecursionError, OSError) as exc:
                    print(f"Rejected request: {exc}", flush=True)
                    continue
                reply = service.decide(req)
                last_batch = time.monotonic()
                try:
                    conn.sendall((json.dumps(reply) + "\n").encode())
                except OSError:
                    pass  # The next ack determines whether the action reached the JVM.
        service.update()


if __name__ == "__main__":
    main()

"""Recurrent PPO from parallel synthetic villages. Run directly or with torchrun."""

import argparse
import json
import os
from pathlib import Path
import signal
import time

import torch
import torch.distributed as dist

from .evaluate import evaluate
from .learner import Learner, Policy, Rollout
from .sim import VillageEnv
from .spec import ACTIONS, FEATURES, VERSION


def parse_args(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.ArgumentDefaultsHelpFormatter)
    p.add_argument("--out", required=True, help="Run directory")
    start = p.add_mutually_exclusive_group()
    start.add_argument("--resume", help="Continue from latest.pt with matching training settings")
    start.add_argument("--init", help="Initialize a new run with just the weights of this checkpoint")
    p.add_argument("--device", default="cpu", choices=("cpu", "cuda"))
    p.add_argument("--amp", action="store_true", help="CUDA bfloat16 for model computation")
    p.add_argument("--seed", type=int, default=42)
    p.add_argument("--envs", type=int, default=256, help="Total agents per process")
    p.add_argument("--agents", type=int, default=8, help="Agents in each village")
    p.add_argument("--episode", type=int, default=512, help="Simulator episode length")
    p.add_argument("--difficulty", type=int, default=2)
    p.add_argument("--horizon", type=int, default=64, help="Steps per rollout and recurrent unroll")
    p.add_argument("--hidden", type=int, default=128)
    p.add_argument("--updates", type=int, default=1000, help="Target update number, including resumed steps")
    p.add_argument("--minibatch", type=int, default=64, help="Entire agent sequences per process")
    p.add_argument("--epochs", type=int, default=4)
    p.add_argument("--lr", type=float, default=3e-4)
    p.add_argument("--gamma", type=float, default=0.99)
    p.add_argument("--lam", type=float, default=0.95)
    p.add_argument("--clip", type=float, default=0.2)
    p.add_argument("--entropy", type=float, default=0.01)
    p.add_argument("--save-every", type=int, default=25)
    p.add_argument("--log-every", type=int, default=1)
    p.add_argument("--eval-every", type=int, default=25)
    p.add_argument("--eval-worlds", type=int, default=32, help="Villages in the fixed validation set")
    p.add_argument("--tensorboard", action="store_true")
    args = p.parse_args(argv)
    if min(args.envs, args.agents, args.episode, args.horizon, args.hidden, args.updates,
           args.minibatch, args.epochs, args.save_every, args.log_every, args.eval_every,
           args.eval_worlds) < 1:
        p.error("Counts and intervals must be positive")
    if args.envs % args.agents:
        p.error("--envs must be divisible by --agents")
    return args


@torch.no_grad()
def collect(policy, env, state, horizon, amp=False):
    obs, mask = env.observe()
    start = state
    transitions = []
    for _ in range(horizon):
        with torch.autocast(obs.device.type, dtype=torch.bfloat16, enabled=amp):
            action, logp, value, state = policy.act(obs, mask, state, check=False)
        next_obs, next_mask, reward, done = env.step(action)
        transitions.append((obs, mask, action, logp, value, reward, done))
        state = state.masked_fill(done[:, None], 0)
        obs, mask = next_obs, next_mask
    with torch.autocast(obs.device.type, dtype=torch.bfloat16, enabled=amp):
        _, _, bootstrap, _ = policy.act(obs, mask, state, greedy=True, check=False)
    obs, mask, action, logp, value, reward, done = map(torch.stack, zip(*transitions))
    return Rollout(obs, mask, start, action, logp, value, reward, done, bootstrap), state


def checkpoint(learner, path, step, args, rank, size, env, state, best):
    # Only at checkpoints, gather CPU snapshots from this job's trusted peers.
    local = dict(env={k: v.cpu() for k, v in env.state_dict().items()}, state=state.cpu(),
                 cpu_rng=torch.get_rng_state())
    if state.is_cuda:
        local["cuda_rng"] = torch.cuda.get_rng_state()
    workers = [local]
    if size > 1:
        workers = [None] * size if rank == 0 else None
        dist.gather_object(local, workers)
    if rank == 0:
        learner.save(path, step, workers=workers, args=vars(args), best=best)
    if size > 1:
        dist.barrier()


def restore(learner, args, rank, size, env):
    meta = {}
    step = learner.load(args.resume, extra=meta)
    if "workers" not in meta or len(meta["workers"]) != size:
        raise ValueError("Resume requires a simulator checkpoint with the same worker count")
    for name in ("envs", "agents", "seed", "episode", "difficulty", "horizon", "device",
                 "amp", "minibatch", "epochs", "lr", "gamma", "lam", "clip", "entropy", "eval_worlds"):
        if meta["args"][name] != getattr(args, name):
            raise ValueError(f"Resume requires matching {name}, or use --init for a new run")
    local = meta["workers"][rank]
    env.load_state_dict(local["env"])
    torch.set_rng_state(local["cpu_rng"])
    if "cuda_rng" in local:
        torch.cuda.set_rng_state(local["cuda_rng"])
    return step, local["state"].to(learner.device), meta["best"]


def setup_output(args, device, size, start):
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    if not args.resume and any((out / f).exists() for f in
                               ("config.json", "metrics.jsonl", "latest.pt", "best.pt")):
        raise FileExistsError(f"Existing run at {out}. Choose a new --out or --resume")
    if args.resume and Path(args.resume).resolve() != (out / "latest.pt").resolve():
        raise ValueError("Use --resume with this run's latest.pt or --init for a new run")
    info = dict(vars(args), world_size=size, torch=str(torch.__version__), cuda=torch.version.cuda,
                gpu=torch.cuda.get_device_name(device) if device.type == "cuda" else None,
                version=VERSION, actions=ACTIONS, features=FEATURES, start_step=start)
    file = out / (f"resume-{start}.json" if args.resume else "config.json")
    file.write_text(json.dumps(info, indent=2, allow_nan=False) + "\n", encoding="utf-8")
    if args.tensorboard:
        from torch.utils.tensorboard import SummaryWriter
        return SummaryWriter(str(out / "events"), purge_step=start + 1)
    return None


def action_rates(rollout, size):
    counts = torch.zeros(len(ACTIONS), device=rollout.action.device)
    counts.scatter_add_(0, rollout.action.flatten(), torch.ones_like(rollout.reward.flatten()))
    if size > 1:
        dist.all_reduce(counts)
    return {f"action_{k}": v for k, v in zip(ACTIONS, (counts / counts.sum()).tolist())}


def train(args, device, rank, size, stop_requested):
    torch.manual_seed(args.seed + rank)
    env = VillageEnv(args.envs // args.agents, args.agents, device, args.seed + rank,
                     horizon=args.episode, difficulty=args.difficulty)
    env.reset()
    policy = Policy.load(args.init, device) if args.init else Policy(args.hidden).to(device)
    if policy.hidden != args.hidden:
        raise ValueError(f"Use --hidden {policy.hidden} with this checkpoint")
    learner = Learner(policy, args.lr, amp=args.amp, gamma=args.gamma, lam=args.lam,
                      clip=args.clip, entropy=args.entropy)
    start, state, best = 0, policy.initial(args.envs), float("-inf")
    if args.resume:
        start, state, best = restore(learner, args, rank, size, env)
    if start >= args.updates:
        if rank == 0:
            print(f"Checkpoint at {start} already meets --updates {args.updates}")
        return
    writer = setup_output(args, device, size, start) if rank == 0 else None
    out = Path(args.out)
    batch = size * args.envs * args.horizon
    try:
        for step in range(start + 1, args.updates + 1):
            begin = time.perf_counter()
            rollout, state = collect(policy, env, state, args.horizon, args.amp)
            metrics = learner.update(rollout, args.epochs, args.minibatch)
            metrics.update(step=step, samples=step * batch, sps=batch / (time.perf_counter() - begin))
            stop = stop_requested()
            if size > 1:
                flag = torch.tensor(int(stop), device=device)
                dist.all_reduce(flag, op=dist.ReduceOp.MAX)
                stop = bool(flag)
            final = step == args.updates or stop
            validate = not stop and (step % args.eval_every == 0 or final)
            if step % args.log_every == 0 or validate or final:
                metrics.update(action_rates(rollout, size))
                if rank == 0:
                    if device.type == "cuda":
                        metrics["gpu_peak_mib"] = torch.cuda.max_memory_allocated(device) / 2**20
                    if validate:
                        metrics.update(evaluate(policy, args.eval_worlds, args.agents, args.episode,
                                                args.difficulty, args.seed + 1_000_000))
                        if metrics["eval_reward"] > best:
                            best = metrics["eval_reward"]
                            policy.save(out / "best.pt", step)
                    line = json.dumps(metrics, allow_nan=False)
                    with (out / "metrics.jsonl").open("a", encoding="utf-8") as log:
                        log.write(line + "\n")
                    print(line, flush=True)
                    if writer:
                        for k, v in metrics.items():
                            writer.add_scalar(k, v, step)
            if step % args.save_every == 0 or final or validate:
                checkpoint(learner, out / "latest.pt", step, args, rank, size, env, state, best)
            if stop:
                break
    finally:
        if writer:
            writer.close()


def main():
    args = parse_args()
    rank, size = int(os.getenv("RANK", "0")), int(os.getenv("WORLD_SIZE", "1"))
    torch.set_num_threads(1)
    device = torch.device(args.device)
    if args.device == "cuda":
        device = torch.device("cuda", int(os.getenv("LOCAL_RANK", "0")))
        torch.cuda.set_device(device)
    stop_file = os.environ.get("CIV_STOP_FILE") if rank == 0 else None
    stopping = False

    def request_stop(*_):
        nonlocal stopping
        stopping = True

    def stop_requested():
        return stopping or (stop_file is not None and Path(stop_file).exists())

    signal.signal(signal.SIGTERM, request_stop)
    if hasattr(signal, "SIGUSR1"):
        signal.signal(signal.SIGUSR1, request_stop)
    if size > 1:
        dist.init_process_group("nccl" if device.type == "cuda" else "gloo")
    try:
        train(args, device, rank, size, stop_requested)
    finally:
        if size > 1:
            dist.destroy_process_group()


if __name__ == "__main__":
    main()

"""Paired validation against a uniform legal-action policy on fresh villages."""

import argparse
import json

import torch

from .learner import Policy
from .sim import VillageEnv
from .spec import ACTIONS, FEATURES


@torch.no_grad()
def evaluate(policy, worlds, agents, episode, difficulty, seed, sample=False):
    """Reward per agent-step. Estimate uncertainty across villages, not villagers."""
    device = next(policy.parameters()).device
    random = torch.Generator(device=device).manual_seed(seed)
    sampler = torch.Generator(device=device).manual_seed(seed + 1)
    rewards = []
    metrics = {}
    counts = torch.zeros(len(ACTIONS), device=device)
    feature_sum = torch.zeros(len(FEATURES), device=device)
    for baseline in (False, True):
        # Inspect the final world before its automatic reset. done now only marks deaths.
        env = VillageEnv(worlds, agents, device, seed, horizon=episode + 1, difficulty=difficulty)
        obs, mask = env.reset()
        state = policy.initial(len(obs))
        total = torch.zeros(len(obs), device=device)
        deaths = torch.zeros((), device=device)
        for _ in range(episode):
            if baseline:
                # Largest of iid uniform scores among the legal actions.
                noise = torch.rand(mask.shape, device=device, generator=random)
                action = noise.masked_fill(~mask, -1).argmax(-1)
            else:
                action, _, _, state = policy.act(obs, mask, state, greedy=not sample,
                                                  check=False, generator=sampler)
                counts.scatter_add_(0, action, torch.ones_like(total))
                feature_sum += obs.sum(0)
            obs, mask, reward, done = env.step(action)
            total += reward
            deaths += done.sum()
            state = state.masked_fill(done[:, None], 0)
        rewards.append(total.view(worlds, agents).mean(1) / episode)
        prefix = "random" if baseline else "eval"
        metrics[f"{prefix}_deaths_per_village"] = deaths.item() / worlds
        metrics[f"{prefix}_children_per_village"] = env.children.mean().item()
        metrics[f"{prefix}_herd_per_village"] = env.herd.mean().item()
    paired = rewards[0] - rewards[1]
    metrics.update({
        "eval_reward": rewards[0].mean().item(),
        "eval_random": rewards[1].mean().item(),
        "eval_uplift": paired.mean().item(),
    })
    if worlds > 1:
        metrics["eval_uplift_se"] = (paired.std() / worlds**0.5).item()
    for name, rate in zip(ACTIONS, (counts / counts.sum()).tolist()):
        metrics[f"eval_action_{name}"] = rate
    for name, avg in zip(FEATURES, (feature_sum / (episode * worlds * agents)).tolist()):
        if name in {"health", "hunger", "food", "shelter", "gear", "trust", "knowledge"}:
            metrics[f"eval_{name}"] = avg
    return metrics


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("checkpoint")
    p.add_argument("--envs", type=int, default=256, help="Total number of agents")
    p.add_argument("--agents", type=int, default=8, help="Agents per village")
    p.add_argument("--episode", type=int, default=512)
    p.add_argument("--difficulty", type=int, default=2)
    p.add_argument("--device", choices=["cpu", "cuda"], default="cpu")
    p.add_argument("--seed", type=int, default=12345)
    p.add_argument("--sample", action="store_true", help="Sample policy probabilities instead of argmax")
    args = p.parse_args()
    if min(args.agents, args.envs, args.episode) < 1 or args.envs % args.agents:
        p.error("Use positive sizes with --envs divisible by --agents")
    torch.set_num_threads(1)
    policy = Policy.load(args.checkpoint, args.device)
    stats = evaluate(policy, args.envs // args.agents, args.agents, args.episode,
                     args.difficulty, args.seed, sample=args.sample)
    print(json.dumps({**vars(args), **stats}, indent=2, allow_nan=False))


if __name__ == "__main__":
    main()

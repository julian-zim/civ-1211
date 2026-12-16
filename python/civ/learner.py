"""Shared recurrent actor-critic and on-policy updates for both Civ environments."""

from dataclasses import dataclass
import math
import os
from pathlib import Path
import tempfile

import torch
import torch.distributed as dist
from torch import Tensor, nn
from torch.nn.parallel import DistributedDataParallel

from .spec import ACTIONS, FEATURES, VERSION


_SCHEMA = (1, VERSION, tuple(FEATURES), tuple(ACTIONS))


def _read(path):
    checkpoint = torch.load(path, map_location="cpu", weights_only=True)
    if checkpoint.get("schema") != _SCHEMA:
        raise ValueError("Incompatible checkpoint format, feature order or action vocabulary")
    return checkpoint


def _write(path, checkpoint):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    # Keep the previous checkpoint intact until a complete replacement exists.
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        pending = Path(tmp.name)
    try:
        torch.save(checkpoint, pending)
        os.replace(pending, path)
    finally:
        pending.unlink(missing_ok=True)


class Policy(nn.Module):
    """Time-major inputs. Each column has its own persistent recurrent state."""

    def __init__(self, hidden=128):
        super().__init__()
        self.hidden = hidden
        self.encoder = nn.Sequential(
            nn.Linear(len(FEATURES) + len(ACTIONS), hidden), nn.LayerNorm(hidden), nn.SiLU()
        )
        self.memory = nn.GRUCell(hidden, hidden)
        self.actor = nn.Linear(hidden, len(ACTIONS))
        self.critic = nn.Linear(hidden, 1)
        nn.init.orthogonal_(self.actor.weight, gain=0.01)
        nn.init.zeros_(self.actor.bias)

    def initial(self, n):
        return self.actor.weight.new_zeros(n, self.hidden)

    def forward(self, obs, mask, state, done=None):
        encoded = self.encoder(torch.cat((obs, mask.float()), dim=-1))
        states = []
        for t, frame in enumerate(encoded.unbind()):
            if t and done is not None:
                # done[t] describes the transition *from* obs[t].
                state = state.masked_fill(done[t - 1, :, None], 0)
            state = self.memory(frame, state)
            states.append(state)
        states = torch.stack(states)
        logits = self.actor(states).float().masked_fill(~mask, -1e9)
        values = self.critic(states).squeeze(-1).float()
        return logits.log_softmax(-1), values, state

    @torch.no_grad()
    def act(self, obs, mask, state, greedy=False, *, check=True, generator=None):
        if check and (not mask.any(-1).all() or not obs.isfinite().all()):
            raise ValueError("Each observation must be finite and allow at least one action")
        logps, value, state = self(obs[None], mask[None], state)
        scores = logps[0]
        if not greedy:
            # Gumbel-max samples the masked categorical without GPU-to-host reads.
            scores = scores - torch.empty_like(scores).exponential_(generator=generator).log()
        action = scores.argmax(-1)
        logp = logps[0].gather(-1, action[:, None]).squeeze(-1)
        return action, logp, value[0], state

    def save(self, path, step=0, **extra):
        _write(path, dict(schema=_SCHEMA, hidden=self.hidden, policy=self.state_dict(),
                          step=step, **extra))

    @classmethod
    def load(cls, path, device="cpu"):
        checkpoint = _read(path)
        model = cls(checkpoint["hidden"])
        model.load_state_dict(checkpoint["policy"])
        return model.to(device).eval()


@dataclass
class Rollout:
    """One column per agent fragment, right-padded if necessary.

    Fields are [time, batch, ...] except state [batch, hidden] (before step 0)
    and bootstrap [batch] (value immediately after each last real transition).
    """

    obs: Tensor
    mask: Tensor
    state: Tensor
    action: Tensor
    logp: Tensor
    value: Tensor
    reward: Tensor
    done: Tensor
    bootstrap: Tensor
    valid: Tensor | None = None

    def validate(self, hidden):
        t, n = self.reward.shape
        if not t or not n or self.state.shape != (n, hidden) or self.bootstrap.shape != (n,):
            raise ValueError("Invalid batch, recurrent state or bootstrap dimensions")
        if self.obs.shape != (t, n, len(FEATURES)) or self.mask.shape != (t, n, len(ACTIONS)):
            raise ValueError("Observation or action dimension does not match the Civ protocol")
        valid = torch.ones_like(self.done) if self.valid is None else self.valid
        if any(x.shape != (t, n) for x in (valid, self.done, self.action, self.logp, self.value)):
            raise ValueError("Transition tensors must all have shape [time, batch]")
        if any(x.dtype != torch.bool for x in (self.mask, self.done, valid)):
            raise ValueError("Masks, done and valid must have boolean dtype")
        if self.action.dtype != torch.long:
            raise ValueError("Actions must be long indices")
        if self.valid is not None and (not valid[0].all() or (valid[1:] & ~valid[:-1]).any()):
            raise ValueError("Each column must have one or more valid steps followed by padding")
        action = self.action.masked_fill(~valid, 0)
        if ((action < 0) | (action >= len(ACTIONS))).any():
            raise ValueError("Action index out of bounds")
        allowed = self.mask.gather(-1, action.unsqueeze(-1)).squeeze(-1)
        finite = torch.stack([x.isfinite().all() for x in
                              (self.obs, self.state, self.logp, self.value, self.reward, self.bootstrap)])
        if (valid & ~allowed).any() or not finite.all():
            raise ValueError("Rollout contains a masked action or non-finite data")
        return valid, action

    def advantages(self, gamma=0.99, lam=0.95):
        """GAE, bootstrapping from the actual boundary even in short columns."""
        adv = torch.zeros_like(self.value)
        carry = torch.zeros_like(self.bootstrap)
        next_v = self.bootstrap
        for t in reversed(range(len(adv))):
            discount = (~self.done[t]).float() * gamma
            delta = self.reward[t] + discount * next_v - self.value[t]
            carry = delta + discount * lam * carry
            next_v = self.value[t]
            if self.valid is not None:
                carry = carry.masked_fill(~self.valid[t], 0)
                next_v = torch.where(self.valid[t], next_v, self.bootstrap)
            adv[t] = carry
        return adv


class Learner:
    def __init__(self, policy, lr=3e-4, *, amp=False, gamma=0.99, lam=0.95,
                 clip=0.2, entropy=0.01, value_coef=0.5, max_norm=0.5):
        self.policy = policy.train()
        self.device = next(policy.parameters()).device
        if amp and (self.device.type != "cuda" or not torch.cuda.is_bf16_supported()):
            raise ValueError("--amp requires a CUDA device with bfloat16 support")
        self.amp = amp
        self.gamma, self.lam = gamma, lam
        self.clip, self.entropy = clip, entropy
        self.value_coef, self.max_norm = value_coef, max_norm
        if not (0 <= gamma <= 1 and 0 <= lam <= 1 and 0 < clip < 1 and 0 < lr < math.inf
                and 0 < max_norm < math.inf and 0 <= entropy < math.inf and 0 <= value_coef < math.inf):
            raise ValueError("Invalid PPO hyperparameters")
        self.model = policy
        self.distributed = dist.is_initialized() and dist.get_world_size() > 1
        if self.distributed:
            ids = [self.device.index] if self.device.type == "cuda" else None
            self.model = DistributedDataParallel(policy, device_ids=ids)
        self.optimizer = torch.optim.Adam(policy.parameters(), lr=lr, eps=1e-5)

    def save(self, path, step=0, **extra):
        self.policy.save(path, step, optimizer=self.optimizer.state_dict(), **extra)

    def load(self, path, *, extra=None):
        checkpoint = _read(path)
        if checkpoint["hidden"] != self.policy.hidden or "optimizer" not in checkpoint:
            raise ValueError("Resume requires matching hidden size and optimizer state")
        self.policy.load_state_dict(checkpoint.pop("policy"))
        self.optimizer.load_state_dict(checkpoint.pop("optimizer"))
        if extra is not None:
            extra.update(checkpoint)
        return checkpoint["step"]

    def _normalize(self, adv, valid):
        moments = torch.stack((adv.sum(), adv.square().sum(), valid.sum().float()))
        if self.distributed:
            dist.all_reduce(moments)
        total, squares, count = moments.unbind()
        mean = total / count
        variance = (squares / count - mean.square()).clamp_min(0)
        # A singleton or constant batch still carries a policy gradient.
        return torch.where(variance > 1e-8, (adv - mean) / (variance + 1e-8).sqrt(), adv)

    def update(self, rollout, epochs=4, minibatch=32):
        """Shuffle columns, preserving recurrent history and masks inside each."""
        if min(epochs, minibatch) < 1:
            raise ValueError("epochs and minibatch must be positive")
        b = rollout
        valid, actions = b.validate(self.policy.hidden)
        if self.distributed and b.valid is not None:
            raise ValueError("Distributed updates require equal dense batches on all ranks")
        adv = b.advantages(self.gamma, self.lam)
        returns = adv + b.value
        norm_adv = self._normalize(adv, valid)
        n = b.reward.shape[1]
        stats = torch.zeros(7, device=self.device)
        for _ in range(epochs):
            for idx in torch.randperm(n, device=self.device).split(minibatch):
                include = valid[:, idx]
                count = include.sum()
                with torch.autocast(self.device.type, dtype=torch.bfloat16, enabled=self.amp):
                    dist_logp, pred, _ = self.model(
                        b.obs[:, idx], b.mask[:, idx], b.state[idx], b.done[:, idx]
                    )
                logp = dist_logp.gather(-1, actions[:, idx, None]).squeeze(-1)
                log_ratio = (logp - b.logp[:, idx]).masked_fill(~include, 0)
                ratio = log_ratio.exp()
                clipped = ratio.clamp(1 - self.clip, 1 + self.clip)
                a = norm_adv[:, idx]
                policy_loss = -torch.minimum(a * ratio, a * clipped)
                value_loss = 0.5 * (pred - returns[:, idx]).square()
                entropy = -(dist_logp.exp() * dist_logp).sum(-1)
                approx_kl = ratio - 1 - log_ratio
                clip_frac = (ratio != clipped).float()
                columns = torch.stack((policy_loss, value_loss, entropy, approx_kl, clip_frac))
                means = columns.masked_fill(~include, 0).sum((1, 2)) / count
                loss = means[0] + self.value_coef * means[1] - self.entropy * means[2]
                self.optimizer.zero_grad(set_to_none=True)
                loss.backward()
                norm = nn.utils.clip_grad_norm_(self.policy.parameters(), self.max_norm,
                                                error_if_nonfinite=True)
                self.optimizer.step()
                stats[:5] += means.detach() * count
                stats[5] += norm * count
                stats[6] += count
        stats = torch.cat((stats[:6] / stats[6], ((b.reward * valid).sum() / valid.sum())[None]))
        if self.distributed:
            dist.all_reduce(stats)
            stats /= dist.get_world_size()
        if not stats.isfinite().all():
            raise FloatingPointError("Non-finite PPO metrics")
        names = ("policy_loss", "value_loss", "entropy", "kl", "clip_fraction", "grad_norm", "reward")
        return dict(zip(names, stats.tolist()))

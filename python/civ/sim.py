"""Batched resource-and-social curriculum. All state and RNG stay on the selected device."""

import torch

from .spec import ACTIONS


class VillageEnv:
    """Independent villages with simultaneous actions, shared stocks and local views.

    Every tensor has a world dimension followed by either one shared column or
    one column per villager. Slots respawn on death. World clocks reset together.
    """

    def __init__(self, worlds, agents, device, seed, horizon=512, difficulty=2):
        if min(worlds, agents, horizon) < 1 or difficulty not in (0, 1, 2):
            raise ValueError("Positive dimensions and difficulty in {0,1,2} required")
        self.worlds, self.agents = worlds, agents
        self.device = torch.device(device)
        self.rng = torch.Generator(device=self.device).manual_seed(seed)
        self.horizon, self.difficulty = horizon, difficulty
        self.time = 0

    def _rand(self, width=None, *tail):
        return torch.rand(self.worlds, width or self.agents, *tail,
                          device=self.device, generator=self.rng)

    def state_dict(self):
        return {**{k: v.clone() for k, v in vars(self).items() if isinstance(v, torch.Tensor)},
                "time": torch.tensor(self.time), "rng": self.rng.get_state()}

    def load_state_dict(self, state):
        self.reset()
        if state.keys() != self.state_dict().keys():
            raise ValueError("Village state schema mismatch")
        for key, value in state.items():
            if key not in {"time", "rng"}:
                if value.shape != getattr(self, key).shape or value.dtype != getattr(self, key).dtype:
                    raise ValueError(f"Incompatible village tensor {key}")
                setattr(self, key, value.to(self.device).clone())
        self.time = int(state["time"])
        self.rng.set_state(state["rng"].cpu())

    def reset(self):
        self.time = 0
        self.food = (self._rand() * (4 - self.difficulty)).floor()
        self.wood = (self._rand() * 3).floor()
        self.hunger = self._rand() * 0.6
        self.hp = torch.ones_like(self.food)
        self.gear = torch.zeros_like(self.food)
        self.role = (self._rand() * 3).long()
        self.near = (self._rand() < 0.7) & (self.agents > 1)
        self.visitor = self._rand() < 0.08
        self.threat = self._rand(1) < 0.04 * self.difficulty
        self.phase = (self._rand(1) * 64).long()
        self.roofs = (self._rand(1) * self.agents).floor()
        self.stores = self.roofs * 0 + self.agents * (5 - self.difficulty)
        self.ore = self.stores.clone()
        self.herd = self.roofs * 0
        self.children = self.herd.clone()
        self.crops = self.stores * 0.4
        self.trust = self.food * 0 + 0.5
        self.said = self.food.bool() & False
        self.seen = self._rand(None, 10) < 0.34
        self.known = self.seen.clone()
        self.board = self.known[:, :1] & False
        return self.observe()

    def observe(self):
        night = (self.phase >= 42).expand_as(self.near)
        danger = self.threat.expand_as(self.near)
        roof = (self.roofs / self.agents).expand_as(self.food)
        peer, heard = self.near, self.said | danger | self.visitor
        unread = (self.board & ~self.known).any(-1)
        visible = self.seen.unbind(-1)
        obs = torch.stack((
            self.hp, self.hunger, self.food / 8, self.wood / 12, self.gear, roof,
            night, danger, peer, self.visitor, self.trust, heard, danger, self.said,
            unread, self.known.float().mean(-1), *visible, self.known[..., 0],
            self.known[..., 3], self.known[..., 5], self.role == 0, self.role == 1,
            self.role == 2,
        ), -1).flatten(0, 1)
        always = torch.ones_like(peer)
        legal = {
            "idle": always, "explore": always,
            "forage": visible[9] & (self.stores >= 1) & (self.food < 8),
            "mine": (visible[2] | ((visible[0] | visible[7]) & (self.gear == 1)))
                    & (self.ore >= 1) & (self.wood < 12),
            "craft": (self.wood >= 2) & (self.gear == 0),
            "build": (self.wood >= 4) & (roof < 1),
            "farm": visible[5] & (self.crops >= 1) & (self.food <= 6),
            "feed": visible[8] & (self.food >= 2) & (self.herd < self.agents),
            "defend": danger, "eat": (self.hunger > 0.2) & (self.food >= 1),
            "rest": night & (roof > 0), "barter": peer & (self.wood > 0) & (self.food < 8)
                      & (self.food.roll(-1, 1) >= 2) & (self.wood.roll(-1, 1) < 12),
            "equip": self.gear == 0.5,
            "breed": peer & (self.food >= 4) & (roof >= 0.5) & (self.children < self.agents),
            "talk": peer | self.visitor, "write": (self.known & ~self.board).any(-1),
            "read": unread, "travel": (self.known & ~self.seen).any(-1),
        }
        mask = torch.stack([legal[a] for a in ACTIONS], -1).flatten(0, 1)
        return obs, mask

    @staticmethod
    def _claim(requests, stock):
        # A rotating priority avoids permanently favoring the first slot.
        return requests & (requests.cumsum(1) <= stock)

    def step(self, actions):
        a = actions.reshape(self.worlds, self.agents)
        (idle, explore, forage, mine, craft, build, farm, feed, defend, eat,
         rest, barter, equip, breed, talk, write, read, travel) = (a[..., None] ==
            torch.arange(len(ACTIONS), device=self.device)).unbind(-1)

        def claim(requests, stock):
            turn = self.time % self.agents
            return self._claim(requests.roll(turn, 1), stock).roll(-turn, 1)

        # A seller is committed to at most one buyer, and must be free this turn.
        barter = barter & (idle | rest | talk | read).roll(-1, 1)
        seller = barter.roll(1, 1)
        farm = claim(farm, self.crops)
        mine = claim(mine, self.ore)
        forage = claim(forage, self.stores)
        build = claim(build, self.agents - self.roofs)
        feed = claim(feed, self.agents - self.herd)
        breed = claim(breed, self.agents - self.children)
        self.food += (forage.float() + 2 * farm + barter - seller.float() - eat.float()
                      - feed.float() - 3 * breed)
        self.wood += mine.float() + seller - barter.float() - 2 * craft - 4 * build
        self.gear += 0.5 * (craft | equip)
        self.herd += feed.sum(1, keepdim=True)
        self.children += breed.sum(1, keepdim=True)
        self.roofs += build.sum(1, keepdim=True)
        self.stores += 0.025 * self.agents + 0.04 * self.herd - forage.sum(1, keepdim=True)
        self.ore += 0.06 * self.agents - mine.sum(1, keepdim=True)
        self.crops += 0.07 * self.agents - farm.sum(1, keepdim=True)
        night = self.phase >= 42
        exposed = night * (1 - self.roofs / self.agents)
        self.hunger = (self.hunger + 0.012 + 0.006 * self.difficulty + 0.01 * exposed
                       - 0.48 * eat).clamp(0, 1)
        guard = (defend * (0.25 + 0.75 * self.gear)).sum(1, keepdim=True)
        repelled = self.threat & (self._rand(1) < guard)
        hurt = 0.12 * (self.threat & ~repelled) + 0.06 * (self.hunger >= 1) + 0.01 * exposed
        self.hp = (self.hp + 0.06 * rest + 0.03 * eat - hurt).clamp(0, 1)
        self.threat = (self.threat & ~repelled) | (self._rand(1) < 0.02 * self.difficulty)

        previous = self.known
        self.said = (talk & self.near).roll(1, 1)
        self.trust = (self.trust + 0.05 * (self.said | seller | barter) - 0.002).clamp(0, 1)
        spoken = self.known.roll(1, 1) & self.said[..., None]
        written = self.board & read[..., None]
        information = spoken | written
        self.board |= (self.known & write[..., None]).any(1, keepdim=True)
        told = (written & ~previous).any(-1)
        useful = (spoken & ~previous).any(-1).roll(-1, 1)
        self.seen = torch.where(explore[..., None], self._rand(None, 10) < 0.34,
                                self.seen | (travel[..., None] & previous))
        self.known = (previous | self.seen | information) & (
            self.seen | (self._rand(None, 10) > 0.01))
        self.near = (self._rand() < 0.72) & (self.agents > 1)
        self.visitor = self._rand() < 0.08

        dead = self.hp <= 0
        success = (0.06 * forage + 0.06 * mine + 0.14 * craft + 0.45 * build
                   + 0.12 * farm + 0.10 * feed + 0.20 * (defend & repelled)
                   + 0.25 * eat + 0.08 * barter + 0.15 * equip + 0.5 * breed
                   + 0.08 * useful + 0.04 * (read & told))
        purpose = ((build | craft | mine) & (self.role == 0)) | (
            (farm | feed | forage) & (self.role == 1)) | ((useful | barter) & (self.role == 2))
        welfare = (build.float() + breed + feed + repelled).mean(1, keepdim=True)
        reward = (success + 0.025 * purpose + 0.1 * welfare - hurt * 2
                  - 0.04 * self.hunger - dead.float())
        self.hp.masked_fill_(dead, 1)
        self.hunger.masked_fill_(dead, 0.2)
        for t in (self.wood, self.food, self.gear):
            t.masked_fill_(dead, 0)
        self.known = torch.where(dead[..., None], self.seen, self.known)
        self.trust.masked_fill_(dead, 0.5)
        self.phase = (self.phase + 1) % 64
        self.time += 1
        if self.time >= self.horizon:
            dead = torch.ones_like(dead)
            obs, mask = self.reset()
        else:
            obs, mask = self.observe()
        return obs, mask, reward.flatten(), dead.flatten()

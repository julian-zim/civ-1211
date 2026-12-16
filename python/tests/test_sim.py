import unittest

import torch

from civ.sim import VillageEnv
from civ.spec import ACTIONS, FEATURES


class VillageTests(unittest.TestCase):
    def setUp(self):
        torch.set_num_threads(1)
        self.env = VillageEnv(1, 4, "cpu", seed=9, difficulty=0)
        self.env.reset()

    def act(self, *names):
        indices = torch.tensor([ACTIONS.index(name) for name in names])
        _, mask = self.env.observe()
        self.assertTrue(mask.gather(1, indices[:, None]).all())
        return self.env.step(indices)

    def test_scarce_stock_rotates(self):
        env = self.env
        env.food.zero_()
        env.seen.fill_(True)
        env.stores.fill_(1)
        self.act(*(["forage"] * 4))
        self.assertEqual(env.food.tolist(), [[1, 0, 0, 0]])
        self.assertFalse(env.observe()[1][:, ACTIONS.index("forage")].any())
        for _ in range(3):
            env.stores.fill_(1)
            self.act(*(["forage"] * 4))
        self.assertEqual(env.food.tolist(), [[1, 1, 1, 1]])

    def test_barter_conserves_both_goods(self):
        env = self.env
        env.near.fill_(True)
        env.food[:] = torch.tensor([0., 3., 0., 0.])
        env.wood[:] = torch.tensor([1., 0., 0., 0.])
        self.act("barter", "idle", "idle", "idle")
        self.assertEqual(env.food.tolist(), [[1, 2, 0, 0]])
        self.assertEqual(env.wood.tolist(), [[0, 1, 0, 0]])

    def test_rock_requires_ready_tool(self):
        env = self.env
        env.seen.zero_()
        env.seen[:, :, 7] = True
        env.wood.fill_(2)
        _, mask, *_ = self.act(*(["craft"] * 4))
        self.assertFalse(mask[:, ACTIONS.index("mine")].any())
        _, mask, *_ = self.act(*(["equip"] * 4))
        self.assertTrue(mask[:, ACTIONS.index("mine")].all())

    def test_dead_slot_resets(self):
        env = self.env
        env.hp[0, 1] = 0.01
        env.hunger[0, 1] = 1
        obs, _, reward, done = self.act(*(["idle"] * 4))
        self.assertEqual(done.tolist(), [False, True, False, False])
        self.assertLess(float(reward[1]), -1)
        self.assertEqual(float(obs[1, FEATURES.index("health")]), 1)
        self.assertEqual(float(obs[1, FEATURES.index("food")]), 0)

    def test_observation_bounds_and_masks(self):
        for difficulty in range(3):
            env = VillageEnv(3, 5, "cpu", seed=7, horizon=64, difficulty=difficulty)
            _, mask = env.reset()
            torch.manual_seed(7)
            for i in range(130):
                self.assertEqual(mask.shape, (15, len(ACTIONS)))
                self.assertTrue(mask.any(1).all())
                obs, mask, reward, done = env.step(torch.multinomial(mask.float(), 1))
                self.assertEqual(obs.shape, (15, len(FEATURES)))
                self.assertTrue(((obs >= 0) & (obs <= 1)).all())
                self.assertTrue(reward.isfinite().all())
                if (i + 1) % 64 == 0:
                    self.assertTrue(done.all())

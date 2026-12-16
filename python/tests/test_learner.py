import contextlib
from dataclasses import replace
import csv
import io
import json
import math
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import torch

from civ.evaluate import evaluate
from civ.learner import Learner, Policy
from civ.monitor import main as monitor, read_history
from civ.sim import VillageEnv
from civ.spec import ACTIONS, FEATURES
from civ.train import collect, parse_args, train


class LearnerTests(unittest.TestCase):
    def setUp(self):
        torch.manual_seed(7)
        torch.set_num_threads(1)
        self.policy = Policy(16)
        self.env = VillageEnv(2, 4, "cpu", 3, horizon=3)
        self.env.reset()
        self.batch, _ = collect(self.policy, self.env, self.policy.initial(8), 5)

    def test_strict_mask(self):
        obs = torch.rand(12, len(FEATURES))
        mask = torch.zeros(12, len(ACTIONS), dtype=torch.bool)
        mask[:, 4] = True
        action, logp, _, _ = self.policy.act(obs, mask, self.policy.initial(12))
        self.assertTrue((action == 4).all())
        self.assertTrue((logp == 0).all())
        mask[0] = False
        with self.assertRaises(ValueError):
            self.policy.act(obs, mask, self.policy.initial(12))
        with self.assertRaises(ValueError):
            replace(self.batch, mask=self.batch.mask & False).validate(16)

    def test_replay_matches_collection_across_reset(self):
        b = self.batch
        self.assertTrue(b.done[2].all())
        logps, value, _ = self.policy(b.obs, b.mask, b.state, b.done)
        torch.testing.assert_close(logps.gather(-1, b.action.unsqueeze(-1)).squeeze(-1), b.logp)
        torch.testing.assert_close(value, b.value)
        reset = self.policy.act(b.obs[3], b.mask[3], self.policy.initial(8))[2]
        torch.testing.assert_close(reset, b.value[3])

    def test_gae_terminal_bootstrap_and_padding(self):
        reward = torch.tensor([[1., 1.], [2., 2.], [3., 90.]])
        done = torch.tensor([[False, False], [True, False], [False, False]])
        valid = torch.tensor([[True, True], [True, True], [True, False]])
        bootstrap = torch.tensor([5., 4.])
        b = replace(self.batch, value=reward * 0, reward=reward, done=done,
                    valid=valid, bootstrap=bootstrap)
        expected = torch.tensor([[3., 7.], [2., 6.], [8., 0.]])
        torch.testing.assert_close(b.advantages(gamma=1, lam=1), expected)

    def test_ragged_update_ignores_padding(self):
        b = self.batch
        valid = torch.ones_like(b.done)
        valid[1:, 0] = False
        valid[3:, 1] = False
        b = replace(b, valid=valid)
        before = self.policy.actor.weight.detach().clone()
        other = Policy(16)
        other.load_state_dict(self.policy.state_dict())
        stats = Learner(self.policy).update(b, epochs=1, minibatch=8)
        padded = replace(b, reward=b.reward.masked_fill(~valid, 100),
                         action=b.action.masked_fill(~valid, -1), mask=b.mask & valid[..., None])
        Learner(other).update(padded, epochs=1, minibatch=8)
        self.assertFalse(torch.equal(before, self.policy.actor.weight))
        self.assertTrue(all(math.isfinite(v) for v in stats.values()))
        for a, b_param in zip(self.policy.parameters(), other.parameters()):
            torch.testing.assert_close(a, b_param)

    def test_validation_isolated_from_training_rng(self):
        rng = torch.get_rng_state()
        results = evaluate(self.policy, 2, 4, 8, 2, seed=13)
        self.assertEqual(results, evaluate(self.policy, 2, 4, 8, 2, seed=13))
        sampled = evaluate(self.policy, 2, 4, 8, 2, seed=13, sample=True)
        self.assertEqual(results["eval_random"], sampled["eval_random"])
        torch.testing.assert_close(torch.get_rng_state(), rng)
        self.assertAlmostEqual(results["eval_uplift"], results["eval_reward"] - results["eval_random"])
        self.assertAlmostEqual(sum(v for k, v in results.items() if k.startswith("eval_action_")), 1)

    def test_monitor_live_batch_and_update(self):
        batch = dict(type="batch", step=1, actions={"farm": 2}, applied=2, deaths=0,
                     successes={"farm": 1}, latency_ms=3, reward=0.25)
        with tempfile.TemporaryDirectory(dir=Path.cwd()) as temp:
            path = Path(temp)
            rows = [dict(type="startup", step=0), batch, batch, dict(type="update", step=1, reward=0.25)]
            (path / "metrics.jsonl").write_text("".join(json.dumps(r) + "\n" for r in rows),
                                                encoding="utf-8")
            output = path / "out.csv"
            argv = ["monitor", temp, "--csv", str(output)]
            with patch("sys.argv", argv), contextlib.redirect_stdout(io.StringIO()) as stream:
                monitor()
            self.assertIn("farm=2/4", stream.getvalue())
            with output.open(encoding="utf-8") as f:
                exported = list(csv.DictReader(f))
            self.assertEqual([x["type"] for x in exported], ["startup", "batch", "batch", "update"])
            self.assertEqual(exported[1]["successes_farm"], "1")

    def test_checkpoint_roundtrip_and_schema(self):
        with tempfile.TemporaryDirectory(dir=Path.cwd()) as temp:
            path = Path(temp) / "policy.pt"
            learner = Learner(self.policy)
            learner.update(self.batch, epochs=1)
            learner.save(path, step=42)
            self.assertEqual(Learner(Policy(16)).load(path), 42)
            loaded = Policy.load(path)
            torch.testing.assert_close(loaded.state_dict(), self.policy.state_dict())
            snapshot = torch.load(path, weights_only=True)
            snapshot["schema"] = None
            torch.save(snapshot, path)
            with self.assertRaisesRegex(ValueError, "Incompatible"):
                Policy.load(path)

    def test_stop_resume_matches_uninterrupted_run(self):
        with tempfile.TemporaryDirectory(dir=Path.cwd()) as temp, contextlib.redirect_stdout(io.StringIO()):
            def run(name, stop=False, resume=False):
                out = Path(temp) / name
                argv = ["--out", str(out), "--envs", "8", "--hidden", "16", "--agents", "4",
                        "--horizon", "5", "--minibatch", "4", "--epochs", "2", "--episode", "8",
                        "--updates", "2", "--eval-worlds", "2"]
                if resume:
                    argv += ["--resume", str(out / "latest.pt")]
                train(parse_args(argv), torch.device("cpu"), 0, 1, lambda: stop)
                return torch.load(out / "latest.pt", weights_only=True)

            full = run("full")
            self.assertEqual(run("split", stop=True)["step"], 1)
            resumed = run("split", resume=True)
            for key in ("policy", "optimizer", "workers", "best"):
                torch.testing.assert_close(full[key], resumed[key], atol=0, rtol=0)
            metrics = Path(temp) / "split" / "metrics.jsonl"
            self.assertEqual([row["step"] for row in read_history(metrics)], [1, 2])
            with metrics.open("a", encoding="utf-8") as f:
                f.write(json.dumps({"step": 2, "reward": 123}) + "\n{")
            self.assertEqual(read_history(metrics)[-1]["reward"], 123)


if __name__ == "__main__":
    unittest.main()

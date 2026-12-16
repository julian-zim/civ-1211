import contextlib
from concurrent.futures import ThreadPoolExecutor
import io
import json
from pathlib import Path
import re
import socket
import tempfile
import threading
import unittest
from unittest.mock import patch

import torch

from civ import live
from civ.learner import Policy
from civ.spec import ACTIONS, FEATURES, VERSION


ROOT = Path(__file__).resolve().parents[2]


def row(agent, ack=0, reward=0, action="idle", *, done=False, success=False):
    data = dict(id=agent, ack=ack, reward=reward, done=done, success=success)
    if not done:
        data.update(obs=[0.25] * len(FEATURES), mask=[name == action for name in ACTIONS])
    return data


def request(seq, *rows, session="world"):
    return dict(version=VERSION, session=session, seq=seq, actions=list(ACTIONS),
                features=list(FEATURES), rows=list(rows))


class LiveTests(unittest.TestCase):
    def setUp(self):
        torch.manual_seed(7)
        torch.set_num_threads(1)
        root = ROOT / "runs"
        root.mkdir(exist_ok=True)
        scratch = tempfile.TemporaryDirectory(dir=root)
        self.addCleanup(scratch.cleanup)
        self.out = Path(scratch.name)

    def logs(self):
        text = (self.out / "metrics.jsonl").read_text(encoding="utf-8")
        return [json.loads(line) for line in text.splitlines()]

    def test_java_wire_order(self):
        source = (ROOT / "src/main/java/dev/virtopia/civ/Bridge.java").read_text(encoding="utf-8")
        for field, names in (("ACTIONS", ACTIONS), ("FEATURES", FEATURES)):
            body = re.search(rf"\b{field}\s*=\s*List\.of\((.*?)\);", source, re.S)
            self.assertIsNotNone(body, field)
            self.assertEqual(tuple(re.findall(r'"([^"]+)"', body[1])), tuple(names))
        self.assertRegex(source, rf"new Request\({VERSION},")

    def test_validate(self):
        valid = request(2, row(1))
        live.validate(valid)
        live.validate(request(2, row(1, ack=1, done=True)))
        for invalid in ({"version": VERSION + 1}, {"version": True}, {"session": ""},
                        {"seq": False}, {"features": list(reversed(FEATURES))},
                        {"actions": list(reversed(ACTIONS))}, {"rows": []},
                        {"rows": [row(1), row(1)]}):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                live.validate(valid | invalid)
        for invalid in ({"reward": float("nan")}, {"reward": -6}, {"ack": 2}, {"ack": -1},
                        {"done": 0}, {"success": 1}, {"obs": [1.01] * len(FEATURES)},
                        {"obs": []}, {"mask": [False] * len(ACTIONS)}, {"mask": [1] * len(ACTIONS)}):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                live.validate(request(2, row(1) | invalid))

    def test_skipped_proposals_do_not_receive_credit(self):
        service = live.Service(Policy(16), self.out, train=True)
        service.decide(request(1, row(1), row(2)))
        with self.assertRaisesRegex(ValueError, "Out-of-order"):
            service.decide(request(1, row(1)))
        service.decide(request(2, row(1, 0, 5)))  # fallback for 1, missing 2
        service.decide(request(3, row(1, 1, 5), row(2, 1, 5)))  # stale acknowledgments
        service.decide(request(4, row(1, 3, 5, "farm"), session="other"))
        self.assertEqual((service.samples, service.count, service.fragments), (0, 0, []))
        # A skill that actually ran but failed still teaches the policy.
        service.decide(request(5, row(1, 4, -1, done=True), session="other"))
        self.assertEqual((service.samples, service.count), (1, 1))
        records = self.logs()
        self.assertEqual([r["applied"] for r in records], [0, 0, 0, 0, 1])
        self.assertEqual(records[-1]["actions"], {"farm": 1})
        self.assertEqual(records[-1]["successes"], {"farm": 0})
        self.assertEqual(records[-1]["reward"], -1)

    def test_inference_logs_outcomes_without_training(self):
        service = live.Service(Policy(16), self.out, train=False, batch_size=1)
        rng = torch.get_rng_state()
        service.decide(request(1, row(42, action="barter")))
        service.decide(request(2, row(42, 1, 0.5, success=True)))
        service.update()
        torch.testing.assert_close(torch.get_rng_state(), rng)
        self.assertEqual(self.logs()[-1]["successes"], {"barter": 1})
        self.assertEqual((service.step, service.samples), (0, 1))
        self.assertFalse((self.out / "latest.pt").exists())

    def test_irregular_fragments_update_and_resume(self):
        service = live.Service(Policy(16), self.out, train=True, batch_size=4)
        before = service.policy.critic.weight.detach().clone()
        service.decide(request(1, row(1, action="forage"), row(2, action="mine")))
        next_rows = [row(2, 1, 2, done=True), row(1, 1, 1, "eat"), row(3, action="talk")]
        reply = service.decide(request(2, *next_rows))
        self.assertEqual(reply["choices"], [{"id": 1, "action": "eat"}, {"id": 3, "action": "talk"}])
        with patch.object(service.learner, "update", wraps=service.learner.update) as update, \
                contextlib.redirect_stdout(io.StringIO()):
            service.decide(request(3, row(1, 2, -1, done=True), row(3, 2, 0.25)))
        batch = update.call_args.args[0]
        self.assertEqual(batch.valid.tolist(), [[True, True, True], [False, True, False]])
        self.assertEqual(batch.reward.tolist(), [[2, 1, 0.25], [0, -1, 0]])
        self.assertEqual(batch.done.tolist(), [[True, False, False], [False, True, False]])
        self.assertEqual(batch.bootstrap[:2].tolist(), [0, 0])
        self.assertFalse(torch.equal(before, service.policy.critic.weight))
        self.assertEqual((service.step, service.samples, service.count), (1, 4, 0))
        restored = live.Service(Policy(16), self.out, train=True, resume=True)
        self.assertEqual((restored.step, restored.samples, restored.count), (1, 4, 0))
        torch.testing.assert_close(restored.policy.state_dict(), service.policy.state_dict())
        torch.testing.assert_close(restored.learner.optimizer.state_dict(),
                                   service.learner.optimizer.state_dict())
        restored.decide(request(4, row(3, 3, 5)))
        self.assertEqual(restored.samples, 4)  # old proposals never cross restarts

    def test_loopback_rejection_recovery_and_shutdown_flush(self):
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            address = sock.getsockname()

        def send(req):
            with socket.create_connection(address, timeout=5) as conn, conn.makefile("rb") as stream:
                conn.sendall((json.dumps(req) + "\n").encode())
                return stream.readline()

        ready = threading.Event()
        closing = threading.Event()

        def capture(text, **kwargs):
            if "file" in kwargs:
                print(text, **kwargs)
            elif text == "CIV_READY":
                ready.set()
                if closing.is_set():  # a slow startup can finish after the test deadline
                    signals.signal.call_args.args[1]()

        args = ["--train", "--run-dir", str(self.out), "--port", str(address[1])]
        # Capture the actual shutdown handler without installing process-wide handlers in a thread.
        with patch.object(live, "signal") as signals, patch("civ.live.print", capture, create=True), \
                ThreadPoolExecutor(max_workers=1) as pool:
            future = pool.submit(live.main, args)
            try:
                self.assertTrue(ready.wait(15))
                self.assertEqual(send(request(1, row(1, action="missing"))), b"")
                first = request(1, row(1, action="write"))
                self.assertEqual(json.loads(send(first)), dict(
                    version=VERSION, seq=1, choices=[dict(id=1, action="write")]))
                self.assertEqual(send(first), b"")
                self.assertEqual(json.loads(send(request(2, row(1, 1, 1, done=True))))["choices"], [])
            finally:
                closing.set()
                if signals.signal.called:
                    signals.signal.call_args.args[1]()
                future.result(timeout=15)
        saved = torch.load(self.out / "latest.pt", weights_only=True)
        self.assertEqual((saved["step"], saved["samples"]), (1, 1))
        self.assertEqual([r["type"] for r in self.logs()], ["startup", "batch", "batch", "update"])

"""Offline tests of the live job supervisor. No game, CUDA or scheduler needed."""

import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

import live_job


class LiveJobTest(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory(dir=Path(__file__).parent)
        self.addCleanup(scratch.cleanup)
        self.root = Path(scratch.name)
        self.source = self.root / "source"
        self.source.mkdir()
        (self.source / "fabric-server-launch.jar").touch()
        (self.source / "server.properties").write_text("server-ip=0.0.0.0\n")
        self.stop = self.root / "stop"
        self.metrics = self.root / "metrics.jsonl"

    def test_requires_existing_eula(self):
        (self.source / "eula.txt").write_text("eula=false\n")
        with self.assertRaises(ValueError):
            live_job.stage(self.source, self.root / "scratch", "8765")
        self.assertFalse((self.root / "scratch").exists())

    def test_episode(self):
        (self.source / "eula.txt").write_text("eula=true\n")
        commands = []
        policy = Mock(stdin=None, returncode=0)
        policy.poll.return_value = None
        game = Mock(stdin=io.BytesIO(), returncode=0)
        game.poll.return_value = None
        game.wait.side_effect = lambda **_: commands.append(game.stdin.getvalue())

        def launch(args, stdout, **kwargs):
            if "civ.live" in args:
                self.assertIn("--train", args)
                self.assertIn("--checkpoint", args)
                stdout.write(b"CIV_READY\n")
                stdout.flush()
                return policy
            props = (kwargs["cwd"] / "server.properties").read_text()
            self.assertIn("server-ip=127.0.0.1", props)
            self.assertEqual(kwargs["env"]["CIV_EDITS"], "true")
            stdout.write(b"Done (4s)!\n")
            stdout.flush()
            self.metrics.write_text('{"type":"batch","applied":1}\n')
            return game

        with (
            patch.dict(os.environ, dict(CIV_JOB=str(self.root), CIV_STOP_FILE=str(self.stop),
                                        CIV_SERVER=str(self.source), CIV_OUT=str(self.root),
                                        CIV_INIT="test.pt"), clear=True),
            patch("live_job.subprocess.Popen", side_effect=launch),
            patch("live_job.signal.signal"),
            patch("live_job.time.sleep", side_effect=lambda _: self.stop.touch()),
            patch("live_job.os.access", return_value=False),
            patch("tempfile.tempdir", str(self.root)),
        ):
            live_job.main()
        policy.terminate.assert_called_once()
        self.assertEqual(commands, [b"civ spawn 16\nciv status\nstop\n"])
        self.assertEqual((self.source / "server.properties").read_text(), "server-ip=0.0.0.0\n")
        recorded = json.loads((self.root / "episode.json").read_text())
        self.assertIn("fabric-server-launch.jar", recorded["sha256"])
        self.assertEqual(recorded["settings"]["CIV_SPAWN"], 16)

    def test_resume_ignores_historical_actions(self):
        self.metrics.write_text('{"type":"batch","applied":1}\n')
        with patch("live_job.time.sleep", side_effect=lambda _: self.stop.touch()):
            with self.assertRaisesRegex(RuntimeError, "without any applied actions"):
                live_job.monitor(self.metrics, self.metrics.stat().st_size, self.stop, [])


if __name__ == "__main__":
    unittest.main()

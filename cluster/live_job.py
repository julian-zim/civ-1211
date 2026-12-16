"""Supervise one real Fabric episode and a local trainer inside a Slurm step."""

import hashlib
import json
import os
from pathlib import Path
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time


def available_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return str(sock.getsockname()[1])


def stage(source, dest, policy_port):
    """Only modify an independent disposable copy of a trusted server."""
    if source.resolve() in dest.resolve().parents:
        raise ValueError("The server snapshot must be separate from job scratch")
    if any(p.is_symlink() for p in source.rglob("*")):
        raise ValueError("Server snapshots must not contain symlinks")
    if "eula=true" not in (source / "eula.txt").read_text().splitlines():
        raise ValueError("Provide a server you have already configured and accepted the EULA for")
    if not (source / "fabric-server-launch.jar").is_file():
        raise ValueError("Missing fabric-server-launch.jar")
    shutil.copytree(source, dest, copy_function=shutil.copyfile)
    game_port = available_port()
    while game_port == policy_port:
        game_port = available_port()
    with (dest / "server.properties").open("a", encoding="ascii") as props:
        props.write("\n\nserver-ip=127.0.0.1\nenable-query=false\nenable-rcon=false\n")
        props.write(f"server-port={game_port}\nlevel-name=world\n")


def record_inputs(job, world, settings):
    """Keep provenance without copying game assets or potentially sensitive settings."""
    manifest = {}
    for path in sorted([*world.glob("*.jar"), *world.glob("mods/*.jar"),
                        *world.glob("config/**/*"), world / "world/level.dat"]):
        if path.is_file():
            with path.open("rb") as stream:
                manifest[path.relative_to(world).as_posix()] = hashlib.file_digest(stream, "sha256").hexdigest()
    data = {"sha256": manifest, "settings": settings, "trainer_options": sys.argv[1:]}
    (job / "episode.json").write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")


def ensure_running(process, log):
    if process.poll() is not None:
        raise RuntimeError(f"Child exited early ({process.returncode}). See {log}")


def await_marker(process, log, marker, stop, timeout):
    deadline = time.monotonic() + timeout
    with log.open(encoding="utf-8", errors="replace") as stream:
        tail = ""
        while time.monotonic() < deadline and not stop.exists():
            ensure_running(process, log)
            tail += stream.read()
            if marker in tail:
                return
            tail = tail[-len(marker):]
            time.sleep(1)
    raise TimeoutError(f"Startup interrupted or timed out waiting for {marker} in {log}")


def shutdown(process):
    if process.poll() is None:
        if process.stdin:
            try:
                process.stdin.write(b"stop\n")
                process.stdin.flush()
            except BrokenPipeError:
                pass
        else:
            process.terminate()
        try:
            process.wait(timeout=60)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
            raise


def monitor(metrics, offset, stop, processes):
    """Detect a running JVM with a disconnected or stalled bridge."""
    last_applied = time.monotonic()
    idle = int(os.getenv("CIV_IDLE_SECONDS", "300"))
    applied = 0
    while not stop.exists():
        for process, log in processes:
            ensure_running(process, log)
        if metrics.is_file():
            with metrics.open("rb") as stream:
                stream.seek(offset)
                for line in stream:
                    if not line.endswith(b"\n"):
                        break
                    offset += len(line)
                    record = json.loads(line)
                    if record.get("type") == "batch" and record.get("applied", 0) > 0:
                        last_applied = time.monotonic()
                        applied += record["applied"]
        if time.monotonic() - last_applied > idle:
            raise RuntimeError(f"No applied actions reported for {idle}s. Inspect server and policy logs.")
        time.sleep(2)
    if not applied:
        raise RuntimeError("The job ended without any applied actions")
    print(f"Observed {applied} applied actions before shutdown")


def main():
    job = Path(os.environ["CIV_JOB"])
    out = Path(os.environ["CIV_OUT"])
    stop = Path(os.environ["CIV_STOP_FILE"])
    source = Path(os.environ["CIV_SERVER"])
    signal.signal(signal.SIGTERM, lambda *_: stop.touch())
    spawn = int(os.getenv("CIV_SPAWN", "16"))
    if not 0 <= spawn <= int(os.getenv("CIV_MAX_AGENTS", "32")):
        raise ValueError("Spawn count must be between zero and CIV_MAX_AGENTS")
    scratch = "/local" if os.access("/local", os.W_OK) else None
    service_log, game_log = job / "policy.log", job / "fabric.log"
    metrics = out / "metrics.jsonl"
    offset = metrics.stat().st_size if metrics.exists() else 0
    with tempfile.TemporaryDirectory(prefix="civ-", dir=scratch) as root:
        world = Path(root) / "server"
        port = available_port()
        stage(source, world, port)
        policy_cmd = [sys.executable, "-m", "civ.live", "--train", "--device", "cuda",
                      "--port", port, "--run-dir", str(out), *sys.argv[1:]]
        if os.getenv("CIV_RESUME") == "1":
            policy_cmd.append("--resume")
        elif os.getenv("CIV_INIT"):
            policy_cmd.extend(("--checkpoint", os.environ["CIV_INIT"]))
        game_cmd = [os.getenv("CIV_JAVA", "java"), "-Xms1G", "-Xmx" + os.getenv("CIV_HEAP", "10G"),
                    "-XX:ActiveProcessorCount=6", "-jar", "fabric-server-launch.jar", "nogui"]
        settings = dict(CIV_ANCHOR=os.getenv("CIV_ANCHOR", "0,0"),
                        CIV_CROPS=os.getenv("CIV_CROPS", "true"),
                        CIV_RADIUS=os.getenv("CIV_RADIUS", "2"),
                        CIV_INTERVAL=os.getenv("CIV_INTERVAL", "20"),
                        CIV_MAX_AGENTS=os.getenv("CIV_MAX_AGENTS", "32"))
        record_inputs(job, world, dict(settings, CIV_SPAWN=spawn))
        game_env = dict(os.environ, **settings, CIV_ENABLED="true", CIV_EDITS="true", CIV_PORT=port)

        with service_log.open("wb") as s, game_log.open("wb") as g:
            policy = subprocess.Popen(policy_cmd, stdout=s, stderr=subprocess.STDOUT)
            try:
                await_marker(policy, service_log, "CIV_READY", stop, 120)
                game = subprocess.Popen(game_cmd, cwd=world, env=game_env, stdin=subprocess.PIPE,
                                        stdout=g, stderr=subprocess.STDOUT)
                try:
                    await_marker(game, game_log, "Done (", stop, 600)
                    if spawn:
                        game.stdin.write(f"civ spawn {spawn}\n".encode())
                    game.stdin.write(b"civ status\n")
                    game.stdin.flush()
                    monitor(metrics, offset, stop, [(policy, service_log), (game, game_log)])
                finally:
                    shutdown(game)
                    game.stdin.close()
            finally:
                shutdown(policy)
        if game.returncode or policy.returncode:
            raise RuntimeError(f"Shutdown failed with codes {game.returncode}, {policy.returncode}")
        if os.getenv("CIV_SAVE_WORLD") == "1":
            shutil.copytree(world / "world", job / "world")


if __name__ == "__main__":
    main()

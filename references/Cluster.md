# Training on VSC-5

Use the simulator for high-throughput learning and controlled comparisons. Then test and adapt the policy in a **copy** of a real Fabric world. The simulator never loads a mod. One JVM produces real observations at server tick speed and will often leave a GPU idle. Measure both workloads before requesting long runs.

These are submission recipes. No allocation, CUDA benchmark, multi-node run or cluster world has been verified here. Use your own project account and confirm that it covers the simulation, software, storage and node-local networking involved. The job starts no public service.

## 1. Prepare the environment once

Use a shared, clean Git checkout at the intended commit. Run the following from its root in Bash. Keep that checkout unchanged until jobs finish, including queued jobs. Slurm copies the batch file, while the other files are read at runtime. Verify partitions and your allocation with `sinfo -o %P`, `sqos` and your project manager.

| Argument | Partition and normal QoS | Cards per node | Memory per card |
|---|---|---|---|
| `a40` | `zen2_0256_a40x2` | 2 | 48 GB |
| `a100` | `zen3_0512_a100x2` | 2 | 40 GB |

The [ASC queue table](https://docs.vsc.ac.at/running_jobs/vsc5_queues.html) and the [GPU job example](https://docs.vsc.ac.at/running_jobs/gpus.html) agree on the A40 spelling used here. That page also contains a conflicting spelling in the prose. One GPU is the default. VSC-5 requires both GPUs per node for multi-node jobs. Check the [hardware](https://docs.vsc.ac.at/systems/vsc5.html) and queue documentation again before scaling.

Follow [ASC's Conda setup](https://docs.vsc.ac.at/software/python/conda.html). These example commands create a Linux environment. If the name already exists, first check its Python version and packages. Use an approved installation host with package access. Avoid any compute-heavy work on login nodes.

```bash
module load miniforge3
eval "$(conda shell.bash hook)"
conda create -n mc_civ -c conda-forge python=3.12 pip openjdk=21
conda activate mc_civ
python -m pip install torch==2.8.0 --index-url https://download.pytorch.org/whl/cu126
python -m pip install -r python/requirements.txt
python -m pip check
java -version
export CIV_PYTHON="$(command -v python)"
export CIV_JAVA="$(command -v java)"
export PYTHONPATH="$PWD/python"
bash cluster/test_submit.sh
python cluster/test_live_job.py
```

The [PyTorch wheel index](https://pytorch.org/get-started/previous-versions/) offers several CUDA builds for the pinned PyTorch version. The cu126 example assumes compatible NVIDIA drivers. Check the actual driver in the smoke log. The job runs a tiny CUDA operation on **each** requested device. A CPU wheel, an allocation exposing the wrong number of devices or a driver mismatch stops the job before training. Loading a toolkit alone does not replace a CPU wheel. For new shells, reload the module and hook, activate this environment and restore the exports.

By default the launcher uses the current Slurm account and stores outputs under `$DATA/Civ-1211`. Set `CIV_ACCOUNT` if you need a specific authorized account and `CIV_ROOT` to change the absolute shared data directory. Keep temporary game data off shared storage during simulation. [ASC's storage guide](https://docs.vsc.ac.at/storage/where_store_data.html) explains project quotas, local storage and retention. The scripts use private permissions for newly created paths. Check the permissions of pre-existing project folders.

## 2. Verify a small job

```bash
CIV_DRY_RUN=1 bash cluster/submit.sh a100 smoke
CIV_TEST_ONLY=1 bash cluster/submit.sh a100 smoke
CIV_RUN=check01 bash cluster/submit.sh a100 smoke --seed 42
```

The first command prints the request locally. The second uses Slurm's scheduling estimate without submitting. Only the third queues work. The smoke configuration requests 10 minutes for three small updates. If eligible, use `CIV_QOS=zen3_0512_a100x2_devel` for the 10-minute A100 development queue. Test two GPUs with another fresh run name and `CIV_GPUS=2` before using both in production.

Use the job ID printed by sbatch for inspection. Replace `12345` with that ID.

```bash
root=${CIV_ROOT:-$DATA/Civ-1211}
id=12345
squeue -j "$id"
tail -f "$root/jobs/$id.log"
sacct -j "$id" --format=JobID,State,ExitCode,Elapsed,AllocTRES,MaxRSS
python -m civ.monitor "$root/runs/check01"
```

Look for finite losses and a usable `latest.pt`. The job folder `jobs/<id>/` contains the Git revision and installed package versions. The trainer writes `metrics.jsonl` in the run folder. On an allocated node or locally, evaluate the smoke checkpoint with `python -m civ.evaluate "$root/runs/check01/latest.pt" --device cpu --seed 12345`. A three-update run only checks the execution path. It gives little evidence of learned behavior.

## 3. Scale and recover

```bash
# Example independent runs. Submit one at a time while measuring throughput.
CIV_RUN=base42 bash cluster/submit.sh a40 train --seed 42 --tensorboard
CIV_RUN=dual42 CIV_GPUS=2 bash cluster/submit.sh a100 train --seed 42 --tensorboard
CIV_RUN=quad42 CIV_GPUS=2 CIV_NODES=2 CIV_TIME=08:00:00 \
    bash cluster/submit.sh a100 train --seed 42 --updates 20000
```

The launcher uses one Slurm task per node. Each task launches [torchrun](https://docs.pytorch.org/docs/2.8/elastic/run.html) with one worker per GPU. Single-node jobs use a standalone rendezvous. Multiple nodes use c10d on the first allocated host and a job-specific port. Slurm terminates the step if a task fails. For a distributed startup failure, verify the host list, CUDA device counts and connectivity. Set `NCCL_DEBUG=INFO` on a short reproduction.

The `train` profile requests four hours and runs up to 10,000 updates with mixed precision, 256 hidden units, 4,096 agents per rank, 64 decision steps per rollout and minibatches of 256 trajectories. It logs every 10 updates, evaluates and saves every 100. Additional training arguments override these settings. At this scale one update collects 262,144 decisions per GPU. A four-GPU job sees 1,048,576 decisions per update. Compare runs at equal **sample** counts. To hold global rollout size fixed across four ranks set `--envs 1024` and consider `--minibatch 64` to preserve the global minibatch size.

Track decisions per second, policy entropy, KL divergence, clipping, validation return and per-action frequencies. The `gpu_peak_mib` metric is the rank-zero process's peak tensor allocation. Check total GPU memory and utilization in an allocated step with `nvidia-smi`. Increase agent count or minibatch size only after measuring. For memory pressure, reduce minibatch size first and then agent count. Preserve divisibility by village size. Recheck validation after each change. See [the learner guide](Learning.md) for the objective and evaluation design.

The [Slurm time warning](https://slurm.schedmd.com/sbatch.html) goes to the batch shell 180 seconds before the limit, possibly earlier. It writes a per-job stop file, which the trainer checks at update boundaries. Request the same stop manually with `touch "$root/jobs/$id/stop"` once the job directory exists. A crash, long update or forced cancellation can lose intervening work. Jobs do not requeue automatically. Check that the old job has exited before resubmitting.

```bash
# Continue the same run with the same rank layout, arguments and total update target.
CIV_RUN=dual42 CIV_GPUS=2 CIV_RESUME=1 bash cluster/submit.sh a100 train --seed 42 --tensorboard
# Alternatively, initialize a separate run from weights alone.
CIV_RUN=transfer42 CIV_INIT="$root/runs/dual42/latest.pt" bash cluster/submit.sh a40 train --seed 42
```

Use a unique `CIV_RUN` for each new run. Omitting it generates a name from mode and job ID. An existing output directory requires explicit resume with a valid checkpoint. A lock blocks simultaneous writers to the same run. Only use trusted checkpoints.

## 4. Train on real Minecraft observations

Prepare a **dedicated server snapshot** on an appropriate machine before booking GPU time. Keep this directory private and outside Git.

1. Obtain the [Fabric server launcher](https://fabricmc.net/use/server/) for Minecraft 1.21.1 and the Loader pinned in [the design](DesignDocument.md). Name the launcher `fabric-server-launch.jar`. Use Java 21. Read and accept the Minecraft EULA yourself if you agree. The launcher script requires an existing `eula=true` entry.
2. Run `./gradlew build` on a development machine and copy the remapped distribution JAR from `build/libs` into `mods/` along with the pinned Fabric API. Exclude source JARs. Start with just these. Add a server-compatible subset of Virtopia and its required configuration only after this works. Avoid client-only rendering mods, launcher profiles, credentials and unrelated saves. Check each mod's distribution and hosting terms.
3. Use a disposable, populated test world under `world/`, or configure a seed in `server.properties`. Select a dry, accessible surface near the anchor with useful resources. Prelaunch the server, let it populate dependencies, stop it cleanly and verify it starts without package downloads. Keep all required libraries and hidden files. Use a self-contained snapshot without symlinks. Record mod hashes, configuration, world seed and anchor for comparisons. Transfer only this stopped snapshot to the authorized project workspace.
4. Confirm the live integration locally before allocating a GPU. The batch supervisor expects the vanilla English server readiness line containing `Done (`. It binds the game to loopback and disables query and RCON in the staged copy. Check that additional mods do not open their own ports. Loopback can be reached by other processes on the same host. Use a trusted environment.

```bash
export CIV_SERVER="$root/fabric-snapshot"
CIV_RUN=live42 CIV_INIT="$root/runs/base42/latest.pt" CIV_ANCHOR=0,0 CIV_SPAWN=16 \
    CIV_SAVE_WORLD=1 bash cluster/submit.sh a40 live --seed 42 --batch-size 1024
```

Live mode allocates one GPU on one node for one hour by default. It starts the policy in training mode, waits for `CIV_READY`, then starts Java on a copy of the snapshot in a private temporary directory on `/local` or the system temporary volume. The mod is enabled with **world edits on**. The supervisor sends `civ spawn 16` and `civ status` after server startup. Set `CIV_SPAWN=0` for an already populated snapshot. `CIV_ANCHOR` uses overworld chunk coordinates. Defaults are radius 2 chunks, 20 ticks per decision and 32 agents. Adjust `CIV_RADIUS`, `CIV_INTERVAL`, `CIV_MAX_AGENTS` and `CIV_HEAP` (default `10G`) after profiling.

Check `jobs/<id>/fabric.log`, `jobs/<id>/policy.log` and `runs/<name>/metrics.jsonl`. The job's `episode.json` records spawn and simulation settings, extra trainer options and SHA-256 hashes of top-level JARs, mod JARs, config files and the initial `world/level.dat` when present. Keep the original snapshot to reproduce the world. Verify actions actually apply, updates complete and a fresh checkpoint appears. The supervisor fails if either process exits early or five minutes pass without reported applied actions (`CIV_IDLE_SECONDS`). Inspect server tick rate, enabled settings, anchor, villagers and the bridge before increasing this timeout.

The time warning requests server shutdown and policy termination. `CIV_SAVE_WORLD=1` copies the stopped world to `jobs/<id>/world` after successful shutdown. Otherwise the game copy is temporary. For large worlds signal early to allow the copy to finish. A resume reloads the learner checkpoint and **stages a new episode** from `CIV_SERVER`. To continue a saved settlement, prepare a separate snapshot with that saved world and set `CIV_SPAWN=0`. Treat policy and game state as separate artifacts. No synchronized rollback across a crash is provided.

# Virtopia Civ

Train a population of Minecraft 1.21.1 villagers to choose among 18 skills. This repository contains a Fabric mod, a GPU-ready village simulator, a recurrent PyTorch policy and a bridge for learning directly from Minecraft. You can try the complete loop on CPU without loading a personal world.

**Current scope.** The model chooses actions such as gathering, crafting, farming, trading or sharing a remembered location. Minecraft executes them through bounded skills. Villagers use symbolic observations, structured dialogue and local notes. Long-term self-sufficiency, unrestricted construction, general conversation and compatibility with every Virtopia mod remain research goals.

## First run on Windows

Use JDK 25 for Gradle, JDK 21 for Minecraft, and Python 3.12. Start in the repository root in a Conda-enabled PowerShell. Create `mc_civ` with `conda create -n mc_civ python=3.12 pip` only if it does not exist. The local workspace already has the CPU dependencies.

```powershell
conda activate mc_civ
$env:PYTHONPATH = "$PWD/python"
# Install once on a new CPU workstation
python -m pip install torch==2.8.0 --index-url https://download.pytorch.org/whl/cpu
python -m pip install -r python/requirements.txt
python -m pip check

.\gradlew.bat build
python -m unittest discover -s python/tests -v
python -m civ.train --out runs/first --envs 64 --hidden 64 --episode 64 --horizon 16 --updates 8
python -m civ.evaluate runs/first/best.pt --envs 256 --episode 64 --seed 12345
python -m civ.gamecheck --out runs/first-game --checkpoint runs/first/best.pt --decisions 256
python -m civ.monitor runs/first-game --window 1000
```

Use new run names on repeat. The final two commands run a miniature headless Fabric world, train on actual villager outcomes, save `runs/first-game/latest.pt` and report actions and rewards. The world is an accelerated test fixture with supplied resources. See [running villagers](references/Runtime.md) for experiments in a normal world and [the learning guide](references/Learning.md) for a longer benchmark and evaluation protocol.

## Play or train

Everything in the controller is **off by default**. Use a disposable world. Even with terrain edits disabled, an enabled villager can spend items, exchange goods and remember players. Settings apply to every world opened in that process.

```powershell
$env:CIV_ENABLED = "true"
$env:CIV_EDITS = "false"
$env:CIV_PORT = "0"
.\gradlew.bat runModpack
```

This uses local goals without Python. Stand near an adult villager, try `/civ say What are you doing?` or sneak and right-click with an empty main hand. Ordinary right-click retains normal trading. Use `/civ status` to inspect activity. To use a network, run `python -m civ.live --checkpoint runs/first/best.pt --sample --run-dir runs/play` in a second activated terminal, then launch the game with `$env:CIV_PORT = "8765"`. Add `--train` to fine-tune in a fresh run directory. Close the game and stop the service with Ctrl+C.

`runModpack` launches the external instance at `%USERPROFILE%\Files\Data\Minecraft\Civ-1211\run`, adding the remapped project JAR and pinned Fabric API. Keep other active JARs directly under `mods` and archives under `mods/!inactive`. The heap defaults to 12 GiB. Override with `-Pmodpack_max_heap=8G`. Use `runClient` for the separate development client and `runServer` for the standalone development server. Linux uses `./gradlew` and `HOME`.

## Project map

| For this task | Read |
| --- | --- |
| Understand code boundaries, launchers and version pins | [Design](references/DesignDocument.md) |
| Configure dialogue, inference, training, empty worlds and recovery | [Runtime](references/Runtime.md) |
| Check perception, recipes, actions and world-edit limits | [Skills](references/Skills.md) |
| Study the simulator, PPO implementation, metrics and results | [Learning](references/Learning.md) |
| Fingerprint a client or server mod set | [Pack](references/Pack.md) |
| Run A40 or A100 jobs, including multi-node training and live Fabric | [VSC-5](references/Cluster.md) |
| Review verification and open issues | [Session notes](references/logs/) |

For VSC-5, prepare the CUDA environment and shared project storage first. Then use `bash cluster/submit.sh a100 smoke` or `bash cluster/submit.sh a40 smoke`. The GPU profile and the dedicated server snapshot need checking on your allocation. A local client mods folder can contain client-only code and is unsuitable as a drop-in dedicated server.

The repository uses [CC0](LICENSE). Minecraft, external mods and resource packs have their own terms and are excluded from Git.

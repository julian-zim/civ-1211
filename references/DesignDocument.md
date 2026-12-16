# Civ-1211 design

## Purpose

This repository develops and trains villagers for Virtopia on Minecraft 1.21.1. The Fabric mod `virtopia-civ` uses package `dev.virtopia.civ`. The registered entrypoint is `Civ`. Common code and resources live in `src/main`. Loom retains a separate `src/client` source set for future client-only features. The controller runs on integrated and dedicated servers. Existing villager entities retain vanilla rendering, resource-pack appearance, brains, professions, trading and reproduction. No new entity type, player account or renderer is required.

## Toolchain and versions

| Component | Version | Source of truth |
| --- | --- | --- |
| Minecraft | 1.21.1 | `gradle.properties` |
| Fabric Loader | 0.19.5 | `gradle.properties` |
| Fabric API | 0.116.17+1.21.1 | `gradle.properties` |
| Fabric Loom | 1.20.2 | `gradle.properties` |
| Gradle | 9.9.4 | `gradle/wrapper/gradle-wrapper.properties` |
| Gradle daemon | JDK 25 | `gradle/gradle-daemon-jvm.properties` |
| Compilation and game runtime | Java 21 | `build.gradle` |
| Python environment | Python 3.12, PyTorch 2.8.0, NumPy 2.2.6, TensorBoard 2.20.0 | `python/requirements.txt` and the selected CPU or CUDA wheel |

Gradle expands the pinned Loader version into the mod metadata. The development source uses Mojang mappings. Loom remaps the distribution JAR to Intermediary.

## What makes a decision

1. Fabric lifecycle events register loaded villagers with a server-local `Session`. The controller is opt-in. The server thread selects adult villagers that can act and pauses for vanilla trade, sleep and other ineligible states. Each decision starts with a new `Survey` and inventory snapshot.
2. The `HearingMixin` observes selected server game events. The `TradeMixin` observes completed villager trades. Neither injection cancels vanilla processing. `Community` stores per-dimension minds by UUID and a bounded collection of local notes using Minecraft SavedData. In-memory sound buffers and live connections end with the server.
3. `Decision` merges sensor readings and social knowledge into a 32-value observation and an 18-action mask. Without Python, a local selector prioritizes danger, appetite, rest, unfinished work and a stable role. With a policy, `Bridge` sends batches to a loopback service on one background thread. Only primitive snapshots cross the boundary. The server rechecks eligibility and recreates the decision against the current world before execution.
4. `Skills` proposes bounded interactions and uses the villager inventory. `Workshop` queries installed crafting recipes. Java handles dialogue, news, movement and the precise targets of all actions. The model never supplies commands or arbitrary coordinates. Vanilla pathfinding can override a movement request. A successful request to walk earns no task reward.
5. Applied decisions receive an outcome in the next observation. Death can end a trajectory. A missed acknowledgment cuts recurrent history. The service trains on acknowledged decisions, including unsuccessful attempts. The world and model have separate save lifecycles.

The [runtime guide](Runtime.md) covers configuration and failure handling. The [skill reference](Skills.md) defines world effects and limitations.

## Learning system

The shared interface is ordered in `python/civ/spec.py` and `Bridge.java`. Tests check parity. Update both sides, the simulator, checkpoints and tests together when changing a feature or skill. Change the protocol version for incompatible semantics.

- `sim.py` batches synthetic villages as device-resident tensors. It approximates scarcity, survival, communication and cooperation without running a JVM per village.
- `learner.py` defines the recurrent actor and critic, trajectory validation, generalized advantage estimation, PPO updates and atomic checkpoint writes. All villagers share weights and keep separate GRU states. This design follows the cooperative PPO baseline studied by [Yu and colleagues](https://arxiv.org/abs/2103.01955). The critic uses local features.
- `train.py` handles synthetic training, distributed workers and recovery. `evaluate.py` compares learned and uniform legal actions in paired villages. `live.py` serves and fine-tunes one real JVM per process. Short irregular trajectories use right padding and per-column bootstrap values. `monitor.py` reads either log format without PyTorch.
- `cluster/submit.sh`, `vsc5.sbatch` and `node.sh` launch distributed simulation or one supervised live job on VSC-5. `live_job.py` stages a copy of a prepared server. GPU training uses one process per device. The [learning](Learning.md) and [cluster](Cluster.md) guides explain validation, deployment and recovery.

## Launch configurations

- `runModpack` and IntelliJ's **Virtopia Client** launch the full pack from `%USERPROFILE%\Files\Data\Minecraft\Civ-1211\run` on Windows. The launcher falls back to `HOME` where `USERPROFILE` is unavailable. Gradle adds the freshly remapped project JAR and the pinned Fabric API. Fabric discovers the original pack JARs and nested libraries from that game directory. Using Intermediary matches MultiMC and avoids the method-name collision in Tom's Simple Storage with Mojang mappings.
- `runClient` runs the project mod in the repository-local `run/dev-client` for debugging with Mojang mappings. `runServer` uses the repository-local `run/server` for standalone server development.
- The full client uses Java 21 with ZGC, a 1 GiB initial heap, and a 12 GiB default maximum. The Gradle property `modpack_max_heap` overrides the maximum.
- Loom builds `src/gametest` as a separate test mod. `runGameTest` executes server mechanics tests in a generated world. `python -m civ.gamecheck` also enables a real policy round trip and trains on the fixture. The production mod excludes test classes. The [Loom test DSL](https://docs.fabricmc.net/develop/loom/fabric-api) describes this separation.

## Local game data and Git

The external `run` directory holds active mod JARs in `mods`, configuration in `config`, saves, resource packs, shader packs, and installed launcher profiles in `versions`. The profiles describe local installations. Gradle's pinned versions determine what the build and launch tasks resolve.

Source, build scripts, the Gradle wrapper, tests and references live in Git. Keep runtime data, launcher profiles, IDE state and generated outputs local. Use ignored `runs/` for local checkpoints, metrics, [pack inventories](Pack.md) and experiments. The GitHub Actions workflow builds with JDK 21 and 25, runs CPU tests, exercises a two-process trainer and starts the live GameTest. Only mod build artifacts are uploaded.

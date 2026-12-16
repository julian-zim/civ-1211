# Running villagers

## Choose an experiment

| Mode | Java settings | Python process | What it shows |
| --- | --- | --- | --- |
| Local controller | `CIV_ENABLED=true`, `CIV_PORT=0` | None | A role-based baseline and fallback |
| Frozen policy | Enable Civ and set `CIV_PORT=8765` | `civ.live --checkpoint ...` | How the saved weights behave without updating |
| Online learning | Same as frozen policy | Add `--train` | Recurrent PPO on outcomes observed in Minecraft |
| Bounded integration check | Set automatically for the test JVM | `civ.gamecheck` | The model, game and training code exchange real decisions and produce a checkpoint |
| Pretraining | No game process | `civ.train` | High-throughput learning in the [simulator](Learning.md) |

Use the [README](../README.md) to install tools. Run commands from the repository root with `mc_civ` activated and `PYTHONPATH` set to `python`. Choose a new output directory per run. Start with a backup or a fresh generated world. Enabling the controller changes villager state. Turning it off later cannot undo saved changes.

## Check the connection without a personal world

```powershell
$env:PYTHONPATH = "$PWD/python"
python -m civ.gamecheck --out runs/connection --decisions 128
python -m civ.monitor runs/connection --window 1000 --csv runs/connection/summary.csv
```

The controller starts a local CPU training service on an available port and runs Loom's server GameTests. Four adults share an enclosed area with initial resources. An explosion game event checks hearing without destroying anything. The test stops when enough policy actions have executed. `--decisions` accepts 32 through 4096. Use `--checkpoint runs/first/best.pt` to start from a trained network and `--offline` once Gradle dependencies are cached. Without a checkpoint the initial weights are random. Reserve this test for a single process per checkout because Loom uses one test directory.

A pass requires the JVM tests to succeed, an optimizer update and a saved checkpoint. Look at `policy.log`, `metrics.jsonl`, `latest.pt` and `build/run/gameTest/logs/latest.log`. The last proposals may lack a following observation, so learned sample count can be below the executed decision target. GameTest advances faster than a normal server. Its timeouts and tiny batches can produce a high fallback fraction. This test measures integration. A longer experiment needs normal terrain and resource constraints.

## Start a real world

In the first PowerShell terminal, run one of these. Wait for `CIV_READY`. The service listens on IPv4 loopback. A stopped service can be restarted while the game stays open.

```powershell
$env:PYTHONPATH = "$PWD/python"
# Observe a frozen policy, sampling from its distribution
python -m civ.live --run-dir runs/visit --checkpoint runs/first/best.pt --sample

# Or start an independent fine-tune
python -m civ.live --run-dir runs/settlement --checkpoint runs/first/best.pt --train --batch-size 512

# Or resume the optimizer in that same live run after it has saved
python -m civ.live --run-dir runs/settlement --train --batch-size 512 --resume
```

The default port is 8765. If occupied, choose a different number for both `--port` and `CIV_PORT`. Without `--sample`, inference picks the highest legal score, which can settle on a repeated action. Training always samples. Live training can start from scratch without `--checkpoint`. Live updates use a learning rate of 0.0001, three epochs, minibatches of up to 32 sequences and unrolls of at most 64 decisions. Live restart loads weights, optimizer state and counters. It starts fresh recurrent histories and a newly seeded sampler. It does not resume a partially collected rollout.

For a second terminal, start the integrated Virtopia client with

```powershell
$env:CIV_ENABLED = "true"
$env:CIV_EDITS = "false"
$env:CIV_PORT = "8765"
$env:CIV_MAX_AGENTS = "16"
.\gradlew.bat runModpack
```

Create a **new world**. Find a village, or use `/civ spawn 8` on dry terrain if you have permission. Look for an increasing `policy` count in `/civ status` and `applied` in the Python monitor. Reopen a copy with `CIV_EDITS=true` to let villagers alter terrain, gather drops, handle animals and defend against hostile mobs. These skills also check game rules. See the [skill table and warnings](Skills.md) before enabling edits. Use only a trusted instance and trusted local processes. The connection is unauthenticated. Do not expose it through port forwarding.

Use Ctrl+C for a graceful policy stop or pass `--stop-file runs/settlement/stop` at launch and create that file to request shutdown. An existing stop file triggers immediate exit. `--idle-timeout N` exits after N seconds without a valid batch. By default the service keeps listening. The service flushes acknowledged transitions before a normal exit. Crash recovery starts at the last atomic checkpoint. Stop the game cleanly to save world state and copy its entire directory before changing the modpack.

## Interact with a villager

Approach an adult within six blocks and keep a clear line of sight. Sneak and right-click with an empty main hand to greet the selected villager. On a server without the matching client interaction callback, use the commands. Ordinary right-click retains vanilla behavior. A jobless villager, nitwit or child may have no offers. An active trade suspends policy control. The mod observes completed offers to update trust.

| Example | Meaning |
| --- | --- |
| `/civ say hello` | Greet the nearest available adult. The reply acknowledges a previous encounter. |
| `/civ say What are you doing?` | Ask about a current action or need. |
| `/civ say Where is ore?` | Ask for a recent sighting or correction. Other keys include `cave`, `tree`, `bed`, `bell`, `table`, `farm`, `harvest`, `farmland`, `water`, `stone` and `food`. |
| `/civ say news` | Request the latest fact. Bell sightings can indicate settlements. |
| `/civ say Do you trust me?` | Ask how the villager feels about you. Harm reduces trust, conversation and trades can restore it. Distrust limits disclosures. |
| `/civ say What did you hear?` | Ask for the last recorded kind of noise. |
| `/civ say write` | Ask the villager to leave a local note. |
| `/civ mark` | Look at a recognized block within six blocks to post a verified observation at your feet. |
| `/civ notes` | Read up to six recent notes within six blocks. |
| `/civ status` | Inspect the loaded count, edit switch, port, policy and fallback counters, overdue requests and anchor. |
| `/civ spawn 16` | Operator level 2 or console only. Try up to 256 villagers on dry surface blocks near the anchor or command source. Check the actual number created. |

Dialogue is an English keyword handler with authored replies. Ordinary chat is left alone. No language model reads or generates messages. A villager can tell a visible neighbor a new fact or a correction. Nearby players see the words. Notes are saved records at a location, accessible through the commands. They do not create book or sign items. Ordinary villagers keep their resource-pack appearance and names.

## Unattended operation

For a lasting no-player simulation, use a dedicated Fabric server with Java 21. Prepare a stopped, private server instance as described in the [cluster guide](Cluster.md), with the remapped `build/libs/virtopia-civ-1.0.0.jar`, Fabric API and server-compatible mods. The `runServer` development launcher uses its own `run/server` instance. Follow Minecraft's server setup and review the EULA before accepting it yourself. A paused or closed single-player game cannot continue training.

For a disposable local development server with a preselected simulation site, set these in the Java terminal. Use `/civ spawn` only when the snapshot does not already contain enough villagers.

```powershell
$env:CIV_ENABLED = "true"
$env:CIV_EDITS = "true"
$env:CIV_PORT = "8765"
$env:CIV_ANCHOR = "0,0"
$env:CIV_RADIUS = "2"
$env:CIV_CROPS = "true"
.\gradlew.bat runServer
```

The server reads configuration at launch. Close that terminal or clear the variables before playing unrelated worlds.

| Variable | Default | Effect |
| --- | --- | --- |
| `CIV_ENABLED` | false | Register controller events and commands. |
| `CIV_EDITS` | false | Enable the additional world-changing skills when rules permit. |
| `CIV_PORT` | 0 | Zero uses local goals. Otherwise connect to the policy at this port on 127.0.0.1. |
| `CIV_INTERVAL` | 20 | Decision interval of 5 to 1200 server ticks. |
| `CIV_MAX_AGENTS` | 32 | Process up to 1–256 adults per interval. Oversubscribed groups rotate every 64 decisions. |
| `CIV_ANCHOR` | unset | Overworld chunk pair `x,z`. For a block coordinate take floor(coordinate / 16), including for negative numbers. |
| `CIV_RADIUS` | 2 | From 0 to 8 chunks in each direction around the anchor. Radius 2 targets a five-by-five square for entity ticking. |
| `CIV_CROPS` | false locally | Allow empty-world crop ticks within the anchor. The live Slurm launcher sets this to true unless overridden. |

The anchor uses a transient chunk ticket and resets the empty-world timer. It does not persist a `/forceload` list. Terrain outside this area may unload. The anchor keeps a site active, without restricting other loaded villagers to the site. Select an anchor inside existing farm or village terrain. Start small and check server tick time. Test with and without a player before long runs.

In 1.21.1 loading a chunk alone does not give crops normal random ticks away from players. [Minecraft's later simulation-distance change](https://www.minecraft.net/fi-fi/article/minecraft-java-edition-1-21-5) describes the earlier player restriction. `FieldTicks` samples positions in loaded ticking sections inside the anchor when the overworld has no players. It requires both edit switches and `mobGriefing`. It respects `randomTickSpeed` up to 16. Only wheat, carrots, beetroot, potatoes and sweet berry bushes receive their usual growth checks. Light, water and soil still matter. This does not model player-dependent mob spawning, general random ticks, all modded crops or a complete ecology. Disable this option if another mod already supplies equivalent ticks.

## Memory and wire protocol

Each dimension saves `virtopia_civ.dat` in its data directory. Each mind retains appetite, current intention, recent sounds, up to 64 UUID contacts and up to 48 location facts. Contacts track encounter count, last observation time and trust. A stable UUID-derived role favors building, growing food or social activity. Roles are independent of vanilla professions. A local intention may persist for up to 120 ticks while approaching a target. Hunger rises by one unit per 18,000 active decision ticks and affects reward and food choices. It does not directly kill villagers. Health remains under Minecraft's control.

A newly visible change can invalidate a previously seen resource. A corrected fact retains its position and observation time. An obsolete message cannot override newer evidence. A maximum of 256 local notes is saved per dimension. Facts and notes age out after seven Minecraft days, inactive minds after 30, and known deaths remove their entries. A villager can use `travel` to approach a remembered position within 48 blocks in loaded terrain. Local sight and sounds cannot reveal a distant village map. The hearing hook buffers up to 256 recent events per level and uses eight blocks for ordinary sounds, sixteen for danger, and an 80-tick window. It operates on game events, without audio capture.

Each TCP connection carries one newline-terminated JSON request and reply. The JVM sends version, a random session identifier, a rising sequence, ordered action and feature lists and rows keyed by ephemeral numeric entity ID. Active rows contain normalized observations, a legal-action mask and the previous action's acknowledgment, reward and success flag. A death row can carry a terminal outcome instead. The service returns a matching sequence and one named choice per active entity. Neither player names, UUIDs, raw messages, inventory data nor world coordinates are sent to Python.

Only one batch can be in flight. Late responses expire by the next decision interval. Lost proposals, world changes, chunk unloading, missed acknowledgments and restarts can interrupt trajectories. A disconnected service or invalid choice invokes local goals. The worker limits connect time to 200 ms, socket reads to two seconds and replies to 32 KiB. Requests are capped at 512 KiB. If `local` or `overdue` counters keep growing with a running service, inspect logs, reduce agent count or increase the decision interval. Fast GameTests can outrun inference even on a healthy machine.

## Evaluating transfer

Compare a local baseline, a frozen greedy policy, a frozen sampled policy and a live fine-tune on separate copies of the same snapshot. Record version pins, JAR hashes, seed, anchor, decision rate, initial supplies, number of villagers, elapsed game ticks and wall time. Hold the evaluation world out of training. Use several seeds. Track inventory depletion, accessible shelter, offspring reaching adulthood, meaningful exchanges, damaged structures and player trade availability alongside the monitor's health, hunger, knowledge, success counts, deaths and latency. A high action count can be repeated travel to an unreachable target. A food-sharing action does not guarantee a birth. Check actual world changes before promoting a model.

For an additional modded resource, extend `Survey.kind` and the relevant skill's eligibility, cost and effect. Add a fixture for missing resources, occlusion, blocked edits, inventory limits and a successful outcome. If the policy needs a new feature or action, version the schema, extend the simulator and retrain. Check the [project design](DesignDocument.md) before changing contracts.

# Training and evaluating villagers

The policy takes a local observation, a list of possible actions and a compact memory for one villager. It chooses one high-level action. Java owns perception, movement, inventories, dialogue content, persistent relationships, world changes and success checks. The network learns **when to request each skill**. It has no access to an operator console or to raw world data. It cannot invent new skills, recipes, speech or goals outside this interface.

Use the simulator to test learning cheaply. Then measure transfer on disposable Fabric worlds. A simulator checkpoint can initialize live fine-tuning, but it does not establish that the policy can sustain a settlement in Minecraft. See [the design](DesignDocument.md) for the game side and [the cluster guide](Cluster.md) for VSC-5 installation, scheduling, release checks and recovery.

## Run a first experiment

From the repository root in an activated Python 3.12 environment, set `PYTHONPATH` to the project's `python` directory. For PowerShell on CPU, use the commands below. In Bash use `export PYTHONPATH="$PWD/python"` for the first line. Install the matching CUDA wheel from the cluster guide instead when preparing VSC-5.

```powershell
$env:PYTHONPATH = "$PWD/python"
python -m pip install torch==2.8.0 --index-url https://download.pytorch.org/whl/cpu
python -m pip install -r python/requirements.txt
python -m pip check
python -m unittest discover -s python/tests -v
python -m civ.train --out runs/smoke --envs 32 --hidden 32 --episode 16 --horizon 8 --minibatch 16 --updates 2 --eval-every 2
python -m civ.monitor runs/smoke
python -m civ.evaluate runs/smoke/best.pt --envs 128 --episode 16 --seed 12345
```

Use a fresh output directory for each experiment. Verify a nonempty `metrics.jsonl`, finite metrics and reloadable checkpoints. Two updates check the pipeline. For a longer local run, the following commands reproduce the settings used for the CPU benchmark below.

```text
python -m civ.train --out runs/trial42 --envs 256 --agents 8 --horizon 64 --minibatch 64 --hidden 64 --updates 75 --save-every 25 --eval-every 25 --episode 256 --log-every 5 --seed 42
python -m civ.monitor runs/trial42 --csv runs/trial42/summary.csv
python -m civ.evaluate runs/trial42/best.pt --envs 1024 --agents 8 --episode 256 --seed 12345
python -m civ.evaluate runs/trial42/best.pt --envs 1024 --agents 8 --episode 256 --seed 12345 --sample
```

Keep the `--episode`, `--difficulty` and `--agents` settings identical for directly comparable scores. Use `python -m civ.train --help` for the full list of controls. Run with `--tensorboard` to record scalar events and use `tensorboard --logdir runs` on your workstation. The JSON log and the standard-library monitor work without a running dashboard.

## What goes through the model

The ordered schema lives in [spec.py](../python/civ/spec.py) and [Bridge.java](../src/main/java/dev/virtopia/civ/Bridge.java). A test compares the exact order. The service validates the protocol, dimensions, bounded inputs, legal actions, agent identifiers and sequence numbers. Checkpoints include the protocol version and ordered names. Bump the protocol when meanings change incompatibly, even if shapes stay identical.

| Input | Meaning |
|---|---|
| health, hunger, food, materials, gear, shelter | Normalized personal and resource estimates. Hunger increases with need. |
| night, threat, peer, player, trust | Local time, danger and nearby people. Trust is an aggregate in simulation and specific to the nearest contact in the game. |
| heard, alarm, message, unread, knowledge | Recent hearing and memory indicators. The model sees a summary of knowledge, without the text of messages or coordinates of every fact. |
| ore, cave, tree, bed, bell, farm, water, stone, animal, food_source | Visible categories. The game uses a bounded block and entity survey with visibility checks. |
| knows_ore, knows_bed, knows_farm | Availability of remembered points of interest. |
| builder, grower, social | Three mutually exclusive role indicators. Roles bias rewards and leave all available actions accessible. |
| 18 boolean action flags | Affordances computed from current conditions. A mask permits an attempt, including an attempt that begins with movement. |

[Policy](../python/civ/learner.py) concatenates 32 features and the 18 legal-action flags, then applies a linear layer, layer normalization and SiLU. A gated recurrent unit (GRU) maintains one state vector per villager. Two linear heads predict action scores and the expected discounted return. Illegal scores are masked before log-softmax. Sampled actions use Gumbel-max. Greedy evaluation takes the highest legal score. Storing and reusing each decision's exact mask is essential when the environment changes between collection and optimization. See [Huang and Ontañón on invalid action masking](https://arxiv.org/abs/2006.14171).

All villagers share parameters. Each actor and its value estimate use local observations. No centralized critic sees other villagers' hidden state. An agent's GRU can carry short history between consecutive observations. Java's persistent knowledge serves a different purpose and can outlast the Python process. The model has no pixel or audio encoder and never trains on player chat logs.

## What the simulator teaches

[VillageEnv](../python/civ/sim.py) represents many independent villages as device-resident tensors. `--envs` is the **total number of villager slots per worker**. Divide it by `--agents` to obtain the number of villages. Each village has a day phase, shared threats, renewable resources, crops, a herd, shelter capacity, a child count and a noticeboard. Each agent has inventory quantities, health, hunger, equipment, a role, visibility, trust and knowledge. Simultaneous claims on scarce stock use rotating priority. One agent's decision can affect the food, safety and information available to several others.

Deaths terminate the current trajectory and respawn that slot. Every `--episode` steps all villages reset. Episode length is a finite-horizon task setting. `--horizon` only controls the length of one rollout and of backpropagation through time. A nonterminal rollout boundary bootstraps the next value. The three difficulty levels 0, 1 and 2 increase pressure from hunger, threats and scarce initial resources. To build a curriculum, train easy scenarios, initialize a separate run at the next difficulty with `--init path/to/best.pt` and retest earlier difficulties for regressions. Use the same `--hidden` size as the source checkpoint.

The simulator gives individual credit for successful work. It also adds a 0.025 role bonus for matching productive actions, adds 0.1 times the village mean of building, child, animal and repelled-threat events, and deducts twice the damage estimate, 0.04 times hunger and 1 on death. Bonuses can overlap. An action count by itself does not indicate success.

| Action | Simulator consequence | Base reward on success |
|---|---|---:|
| idle, explore, travel | Wait, sample new surroundings or revisit known categories | 0 |
| forage, mine | Claim food or a unit of material, with equipment needed for rock | 0.06 |
| craft, equip | Spend two materials on gear, then ready it | 0.14, 0.15 |
| build | Spend four materials to increase village shelter | 0.45 |
| farm, feed | Take two food from crops or spend food to increase the herd | 0.12, 0.10 |
| defend | Contribute to repelling the shared threat | 0.20 |
| eat, rest | Reduce hunger or recover health | 0.25, 0 |
| barter | Exchange one material for food from an available neighbor | 0.08 |
| breed | Pay food and add to the village child count when shelter permits | 0.50 |
| talk, write, read | Transfer novel categories to a neighbor, post to the board or learn from it | 0.08, 0, 0.04 |

These are proxies. A simulator slot sees a randomized collection of resource categories and can revisit them instantly. Villagers exchange knowledge with ring neighbors and a shared board. There is no map, actual pathfinding, item identity, recipe graph, durable family tree, language comprehension or extra actor created at birth. A simulated shelter is a shared coverage fraction. In Minecraft it matters which blocks cover the individual's location. In the game the `breed` action shares food and vanilla mechanics govern births. Inventories, modded terrain, day length, seed selection and approach distance change the action distribution. Keep [Decision.java](../src/main/java/dev/virtopia/civ/Decision.java) as the authoritative live reward definition. Java uses observed outcomes and health changes, hunger and nighttime exposure, with smaller credit for defense and sharing food. It does not award points for merely requesting navigation.

## Learning and replay

The trainer uses parameter-sharing [PPO](https://arxiv.org/abs/1707.06347) with [generalized advantage estimation](https://arxiv.org/abs/1506.02438). For each transition, the temporal difference is `reward + gamma * (1 - done) * next_value - value`. The advantage adds `gamma * lambda * (1 - done)` times the next advantage. Defaults are 0.99 for gamma and 0.95 for lambda. The target return is the original value plus that advantage.

1. Collect a rollout with fixed parameters and retain the recurrent state at its start, the sampled actions, old log probabilities, values, transitions, masks and final bootstrap values.
2. Compute returns before updating. Normalize advantages across real samples, including all distributed ranks, and preserve the raw advantage for constant batches.
3. Shuffle **whole columns**. `--minibatch` counts agent sequences, each up to `--horizon` decisions. Unroll the GRU from each saved start state, zeroing it after each terminal transition. Gradients stop at the rollout boundary. The state carried forward after optimization still reflects the preceding policy.
4. Take the smaller of the ordinary and clipped probability-ratio objectives. The default clip range is 0.8 to 1.2. Minimize its negative plus 0.5 times the half-squared value error, minus 0.01 times categorical entropy. Use Adam at 0.0003 for four epochs, clipping the gradient norm to 0.5. The live trainer uses a smaller learning rate and three epochs.
5. In CUDA mixed precision, eligible model operations use bfloat16. Probability, loss and advantage calculations use float32. The GPU mode checks bfloat16 support. See [PyTorch AMP](https://docs.pytorch.org/docs/2.10/amp.html).

Live batches contain different fragment lengths. [live.py](../python/civ/live.py) records the transition only after the JVM acknowledges that specific proposal. Missing or stale acknowledgements cannot train the learner on a fallback action. A completed fragment bootstraps from its last acknowledged next observation unless terminal. A right-padding mask excludes nonexistent decisions from statistics, advantages and losses. The simulator's distributed path expects equally sized dense batches on all workers.

## Scale, checkpoint and restart

One update collects `world_size * envs * horizon` decisions. Each optimization epoch takes `ceil(envs / minibatch)` synchronized optimizer steps. [DistributedDataParallel](https://docs.pytorch.org/docs/2.10/generated/torch.nn.parallel.DistributedDataParallel.html) averages gradients across workers. Each rank uses a different seed and each GPU owns a distinct set of villages. Evaluate on rank zero using a separate fixed seed, the training seed plus one million. Other workers wait during validation. Expensive validation, large checkpoints or very small recurrent minibatches can dominate accelerator time.

- `config.json` records arguments, schema, hardware and PyTorch version. `resume-<step>.json` records restart settings. Keep the Git revision and environment package list alongside results. VSC-5 jobs do this in their job folder.
- `latest.pt` contains model and optimizer, step, best score and one snapshot per worker with village state, current GRU states and random generators. At save points, trusted peers gather CPU snapshots on rank zero. This can consume significant memory for many workers. Saving uses replacement after a complete write. Keep a separate copy before changing versions.
- `best.pt` stores the inference weights with the best greedy validation reward. It is written on improvement. The simulator also saves the latest full state on validation, normal completion and graceful stop. A graceful stop before the first validation can leave only `latest.pt`.
- Resume with the same `--out` and `--resume <out>/latest.pt` plus the original model, environment, seed, device, world size, batch and optimizer arguments. `--updates` is the total target. Increasing it extends a completed run. To change workers or settings, start a new directory with `--init`, which loads only model weights. Seeds help reproduce experiments, but different drivers, devices or library versions can yield different trajectories.
- A live checkpoint preserves learned parameters, optimizer, update and sample counters. It cannot restore Minecraft state or in-flight proposals. Keep the saved game separately. Only load trusted checkpoints. The reader explicitly uses [restricted PyTorch loading](https://docs.pytorch.org/docs/2.10/notes/serialization.html).

Use the [cluster smoke job](Cluster.md) before scaling. On Linux, a quick two-process test is `python -m torch.distributed.run --standalone --nproc-per-node=2 -m civ.train --out runs/ddp --envs 8 --episode 8 --horizon 4 --hidden 16 --updates 2 --eval-worlds 2 --epochs 1`. Local Windows testing used single-process CPU training. The installed Windows PyTorch 2.8 CPU wheel failed to initialize Gloo with `unsupported gloo device`, consistent with [PyTorch issue 150381](https://github.com/pytorch/pytorch/issues/150381). The GPU path on VSC uses NCCL.

## Diagnose progress and compare policies

Run `python -m civ.monitor runs/trial42 --follow --window 10` for a terminal view. It prints a moving average over logged updates, the latest action mix and the most recent validation. On live logs it also shows acknowledged attempts, deaths, weighted reward, p95 service latency and successful attempts by action. A navigation request can register as an unsuccessful attempt even while the villager approaches the target. Export to a fresh CSV path with `--csv` for further analysis.

| Metric | Interpretation and diagnostic |
|---|---|
| samples, sps, gpu_peak_mib | Cumulative decisions, global decisions per second in the current collection and optimization cycle, and peak CUDA tensor allocation on rank zero. Timing excludes validation and saving. Compare actual end-to-end job time too. |
| reward, eval_reward, eval_random | Per-decision means. Training samples the policy. Validation defaults to greedy selection and compares with a uniform legal-action policy starting from matching seeds. |
| eval_uplift, eval_uplift_se | Mean paired difference and standard error calculated across villages. Agents in one village interact, so they cannot be counted as independent replicates. |
| entropy, action_*, eval_action_* | Exploration and attempt frequencies. Check which actions were legal before concluding an omitted action was rejected. |
| policy_loss, value_loss, grad_norm | Optimization diagnostics. A low policy loss alone does not establish improvement. Inspect large or unstable value errors and the gradient norm before clipping. |
| kl, clip_fraction | Approximate KL divergence from the rollout policy and the fraction of ratios outside the clip interval. If both surge and validation deteriorates, try a lower learning rate or fewer epochs. |
| eval_health, eval_hunger, eval_food, eval_gear, eval_shelter, eval_trust, eval_knowledge | Mean pre-action feature values. Watch for policies that optimize a bonus at the expense of survival. |
| eval_deaths_per_village, eval_children_per_village, eval_herd_per_village | Episode totals averaged over villages. Compare to the corresponding `random_` metrics. Check whether a cap has already saturated. |

### Local reference result

One CPU run with PyTorch 2.8.0 used the longer example above, training seed 42, difficulty 2 and 1,228,800 synthetic decisions. Validation selected update 75. A separate seed of 12345 tested 128 villages of eight agents for 256 decisions each. These measurements describe the abstract simulator and a single training run.

| Policy | Mean reward per decision | Deaths per village |
|---|---:|---:|
| Uniform legal actions | 0.029583 | 0.8672 |
| Learned, greedy | 0.057462 | 0.1094 |
| Learned, sampled | 0.056878 | 0.0234 |

The greedy reward advantage over random was 0.027879 with paired standard error 0.000509. The standard error captures variation among these test villages only. Both learned and random policies reached the caps for herd and children. Greedy selection spent 30.36% of decisions talking and 21.75% bartering. It never chose writing, reading or travel. Sampling restored some diversity, but writing remained rare at 0.053%. This is evidence for learning within one shaping scheme. It leaves broad skill coverage, meaningful dialogue, robust social behavior and transfer to the modpack open.

Before spending a large allocation, repeat runs with multiple training seeds and reserve additional test seeds. Compare differences at equal decision budgets. Test both greedy and sampled behavior. Vary resource scarcity, village size, hazards and the episode length. For transfer, reset a disposable Fabric snapshot between trials, fix the mod list and anchor, compare against the local goal selector and record actual survival, food distribution, useful structures, player trade availability, blocked actions and tick performance. Inspect before-and-after world changes manually. A high simulator reward can coexist with poor pathfinding, resource depletion, repetitive speech or destructive edits.

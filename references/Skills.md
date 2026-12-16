# Villager skills on the Minecraft server

The controller selects one named action for an existing adult villager. Minecraft still owns its inventory, trade offers, pathfinding, profession, breeding rules, collision, health and saves. The server resolves the target and checks the preconditions. A policy cannot supply coordinates, item IDs, block states, damage values or commands through these actions.

## Where the boundary lies

- [Survey](../src/main/java/dev/virtopia/civ/Survey.java) reads nearby blocks and entities. [Community](../src/main/java/dev/virtopia/civ/Community.java) retains selected observations across decisions.
- [Skills](../src/main/java/dev/virtopia/civ/Skills.java) builds a short-lived map of actions and their proposed effects. [Decision](../src/main/java/dev/virtopia/civ/Decision.java) combines it with social actions, memory and the local fallback policy.
- [Workshop](../src/main/java/dev/virtopia/civ/Workshop.java) selects crafting grids and resolves them against the active server recipe manager.
- Every action attempt uses the current world on the server thread. Never queue a closure or a `Skills` object across ticks. An inference reply can arrive after a target moved or another villager harvested it. Construct a fresh decision for execution and use it immediately. Each `perform` consumes the available choices even on failure.

**Use a disposable test world with backups.** The mod is opt-in. With `CIV_ENABLED=true` and `CIV_EDITS=false`, villagers can still walk, exchange inventory, eat, heal, craft, equip, communicate and follow vanilla behavior. Enabling `CIV_EDITS=true` and the `mobGriefing` game rule permits the terrain, pickup, animal and defensive actions below. Gathering and farming also require `doTileDrops`. These gates apply to the added skills. Vanilla villagers and third-party mods retain their own behavior.

Neither vanilla block state nor the AI knows who built a structure. A stone foundation can qualify as stone, a planted tree can qualify as timber, and an unreserved drop can be valuable to a player. Server-side block changes do not emulate player clicks or guarantee integration with claim mods. Do not rely on these checks to protect valuable builds, farms or multiplayer claims. Starting with edits disabled lets you observe interactions before enabling permanent terrain changes.

## Perception and memory

A survey considers 11 × 7 × 11 block positions centered on the villager's feet, in increasing Manhattan distance. The scan inspects at most four currently available chunks. A ray runs from the eyes to the center of each shortlisted block. A collider at the target is acceptable. A collider before the target hides it. Water and collision-free plants permit sight through them. This is omnidirectional and symbolic. It does not use a client, framebuffer or light-dependent field of view.

The scan keeps one location per kind and tests at most 12 candidates per kind to bound occlusion work. Blocks include trees, ores, stone, beds, bells, tables, crops, ripe berries, farmland and water. A dark stone floor with two air blocks above can count as a cave. Cover from the sky while out of water counts as shelter, including underground. Both are approximations. A loaded site is checked again at its original coordinates when visible. Absence of the old type then changes the fact. A wall blocking the view leaves the prior fact intact.

The same decision examines at most 48 mobs in a box inflated by eight blocks, filtering by line of sight. A visible non-allied enemy targeting a villager or player counts as a threat. The server handles player visibility and hearing separately. Up to 16 nearby drops are considered when looking for supplies. Entity snapshots never become permanent block facts.

The inventory features use the following scales. All are capped at one.

| Observation | Meaning |
| --- | --- |
| Food | Total villager food points divided by 12, with one point per sweet berry |
| Materials | Four units per log and one per plank, cobblestone, cobbled deepslate, coal, raw copper or raw iron, divided by 16 |
| Gear | 0.5 for a pickaxe in the offhand plus up to 0.5 from the armor value divided by 10 |
| Shelter | One under cover outside water |
| Hunger | Separate appetite stored in the mind. Eating reduces it by 0.15 per food point. Vanilla reproduction still counts actual food |

## What an action does

An available action is a plausible attempt. When a target is farther than 2.5 blocks from the eyes, the villager requests a walking and looking target from the vanilla brain. The attempt reports no completed effect. It must choose the action again in range. Paths can fail, change or be interrupted by vanilla behavior. The policy cannot infer success from the mask alone.

| Action | Server behavior |
| --- | --- |
| `explore` | Request a nearby random land position through the vanilla brain. Navigation alone earns no interaction reward. |
| `eat` | Consume a food item from the villager inventory when hunger reaches 0.15. Bread, carrots, beetroot, potatoes and sweet berries qualify. |
| `rest` | Under cover, heal one point when injured, unthreatened and below 0.6 hunger. Outside at night, approach an assigned nearby bed. Vanilla controls sleep. |
| `craft` | Try a known grid. The repertoire covers logs to planks, sticks, a crafting table, bread, wooden and stone pickaxes, a wooden hoe, shears, leather boots and beds. A grid wider or taller than two requires approaching a visible table. |
| `equip` | Transfer armor to an empty slot or a pickaxe to the offhand. An upgrade from wooden to stone returns the old tool to the inventory. The main hand stays free for trade animations. |
| `barter` | Exchange one surplus food, wheat, plank, coal or cobblestone for one different surplus good with a nearby adult villager. Each side must have at least three units to offer, lack the other's good and have space to receive it. Player trading still uses the vanilla interface. |
| `breed` | Give a unit of vanilla breeding food to an adult peer short of food when the donor has excess. This records a transfer. Vanilla controls pairing, free beds, cooldowns and whether a child appears. |

The following actions require the edit gates.

| Action | Server behavior |
| --- | --- |
| `forage` | Harvest a ripe sweet berry bush and leave it at age one. Other options include collecting unreserved, unthrown food, wool, leather or iron ingots after the pickup delay, and shearing a ready sheep with real shears. Wool drops appear in the world and can be collected later. |
| `mine` | Prefer visible coal, iron or copper ore, then stone or deepslate, using a correct equipped pickaxe with durability cost. Otherwise gather one common trunk log below a natural leaf crown. Reject nearby block entities, adjacent fluids and blocks directly supporting an entity. Loot uses server tables. |
| `farm` | Harvest mature wheat, potatoes, carrots or beetroot, reserving a seed or produce item to replant. Plant empty farmland. With a seed and wooden hoe, till an exposed dirt or grass bank adjacent to visible water. Without seeds, break short grass near a possible field and use the actual loot roll. |
| `build` | Place a carried crafting table, a bed in a dimension where beds work, or a small open canopy. The canopy uses ten matching plain planks, four in posts and six in the roof. Both posts need solid support. Placement requires vacant space without entities. |
| `feed` | Give a suitable food item to a receptive adult animal to enter love mode. A compatible nearby partner and vanilla breeding conditions are still needed. |
| `defend` | A nearby hostile targeting a player or villager can receive two points of base melee damage, subject to Minecraft damage handling. Players and neutral bystanders are excluded. |

Crafting uses a copy of the eight-slot inventory. It commits only after the actual recipe matches and all output and remaining items fit. The recipe list describes candidate inputs, so a data pack can change or disable the result. Loot that cannot fit after mining or harvesting drops in the world. Building consumes a block per successful placement. If another mod interrupts construction, an incomplete structure may remain.

## Exercising the progression

Run the Gradle game tests with `gradlew.bat runGameTest` on Windows or `./gradlew runGameTest` on Linux. [VillageTests](../src/gametest/java/dev/virtopia/civ/VillageTests.java) supplies controlled inventories and terrain. It checks sight through a changing wall, recipe costs, tool wear, edit masks, planting and replanting, eating, a log with and without leaves, exchange accounting, sheep handling, bed and canopy construction, and hostile defense. These are server mechanics tests. They do not measure policy competence.

For a manual experiment, use a small village in a test world with unobstructed paths and an accessible crafting table. Give the village nearby trees with leaf crowns, water, crops, sheep and spare beds. A possible sequence starts with two oak logs, a table and an ore exposed behind stone. A villager can turn the logs into planks, make sticks, craft and equip a pickaxe, remove the stone, then notice the exposed ore. The policy may choose other steps. Compare how often it completes these sequences against both random actions and the local controller, and record actual inventory changes, remaining beds and births separately from shaped reward.

The server currently has no general recipe planner, furnace automation, construction zoning, long-distance route planner, territory ownership or resource storage beyond villager inventories. For example, raw iron does not automatically produce shears. Supply loose unreserved ingots or pre-stock a test inventory for that part of the progression. Six-slot crafting recipes for beds need three matching wool and three matching planks. The eight inventory slots and server recipe changes can block progress. Test each new pack-specific recipe or block interaction in a copied world before scaling up.

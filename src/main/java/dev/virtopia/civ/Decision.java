package dev.virtopia.civ;

import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.behavior.BehaviorUtils;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.player.Player;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static dev.virtopia.civ.Bridge.ACTIONS;
import static dev.virtopia.civ.Community.Fact;
import static dev.virtopia.civ.Community.Mind;

/** Short-lived snapshot and execution guard, only on the Minecraft server thread. */
final class Decision {
    record Outcome(long seq, float reward, float health, boolean success) {}

    private final ServerLevel level;
    private final Villager villager;
    private final Villager peer;
    private final Player player;
    private final Community community;
    private final Mind mind;
    private final Skills skills;
    private final int role;
    private final long now;
    private final Community.Note note;
    private final Fact destination;

    Decision(Villager v, boolean edits, int elapsed) {
        villager = v;
        level = (ServerLevel) v.level();
        now = level.getGameTime();
        community = Community.get(level);
        mind = community.mind(v);
        role = Math.floorMod(v.getUUID().hashCode(), 3);
        mind.hunger = Math.min(1, mind.hunger + elapsed / 18000f);
        skills = new Skills(level, v, mind.hunger, edits);
        peer = level.getEntitiesOfClass(Villager.class, v.getBoundingBox().inflate(8),
                other -> other != v && eligible(other) && v.distanceToSqr(other) <= 64 && v.hasLineOfSight(other))
                .stream().min(Comparator.comparingDouble(v::distanceToSqr)).orElse(null);
        player = level.getNearestPlayer(v, 8);
        if (elapsed > 0) {
            mind.observe(skills, now);
            if (peer != null) mind.meet(peer, now, 0);
            if (seesPlayer()) mind.meet(player, now, 0);
        }
        note = community.unread(v, mind, now);
        destination = mind.facts.values().stream().filter(f -> f.present()
                && !f.pos().closerThan(v.blockPosition(), 4) && f.pos().closerThan(v.blockPosition(), 48)
                && level.getChunkSource().getChunkNow(f.pos().getX() >> 4, f.pos().getZ() >> 4) != null)
                .min(Comparator.comparingDouble(f -> f.pos().distSqr(v.blockPosition()) + preference(f.kind())))
                .orElse(null);
    }

    private double preference(String kind) {
        if (level.isNight() && kind.equals("bed")) return -3000;
        if (mind.hunger > 0.5 && List.of("food", "harvest").contains(kind)) return -2500;
        if (role == 0 && List.of("ore", "tree", "table").contains(kind)) return -100;
        if (role == 1 && List.of("farm", "harvest", "farmland").contains(kind)) return -100;
        return 0;
    }

    static boolean eligible(Villager v) {
        return v.isAlive() && !v.isBaby() && !v.isSleeping() && !v.isTrading()
                && !v.isNoAi() && !v.isPassenger() && !v.isRemoved();
    }

    private boolean seesPlayer() {
        return player != null && !player.isSpectator() && villager.hasLineOfSight(player);
    }

    boolean available(String action) {
        return switch (action) {
            case "idle" -> true;
            case "talk" -> now >= mind.speakAfter && (peer != null || seesPlayer());
            case "write" -> now >= mind.writeAfter && !mind.facts.isEmpty();
            case "read" -> note != null;
            case "travel" -> destination != null;
            default -> skills.available(action);
        };
    }

    private static float flag(boolean value) { return value ? 1f : 0f; }

    private float[] features() {
        var seen = skills.sightings();
        return new float[]{
                Math.clamp(villager.getHealth() / villager.getMaxHealth(), 0, 1),
                skills.hunger(), skills.food(), skills.materials(), skills.gear(), skills.shelter(),
                flag(level.isNight()), flag(skills.threatened()), flag(peer != null), flag(seesPlayer()),
                mind.trust(peer == null && seesPlayer() ? player : peer), flag(mind.heardUntil > now),
                flag(mind.alarmUntil > now), flag(mind.messageUntil > now), flag(note != null),
                mind.facts.size() / 48f, flag(seen.containsKey("ore")), flag(seen.containsKey("cave")),
                flag(seen.containsKey("tree")), flag(seen.containsKey("bed")), flag(seen.containsKey("bell")),
                flag(seen.containsKey("farm") || seen.containsKey("harvest") || seen.containsKey("farmland")),
                flag(seen.containsKey("water")), flag(seen.containsKey("stone")), flag(seen.containsKey("animal")),
                flag(seen.containsKey("food") || seen.containsKey("harvest")), flag(mind.knows("ore")),
                flag(mind.knows("bed")), flag(mind.knows("farm") || mind.knows("harvest")),
                flag(role == 0), flag(role == 1), flag(role == 2)};
    }

    Bridge.Row snapshot(Outcome previous) {
        boolean[] mask = new boolean[ACTIONS.size()];
        for (int i = 0; i < mask.length; i++) mask[i] = available(ACTIONS.get(i));
        float[] obs = features();
        float reward = previous == null ? 0 : previous.reward + 2 * (obs[0] - previous.health)
                - 0.04f * mind.hunger - (level.isNight() && skills.shelter() == 0 ? 0.02f : 0);
        return new Bridge.Row(villager.getId(), obs, mask, previous == null ? 0 : previous.seq,
                reward, false, previous != null && previous.success);
    }

    private boolean talk() {
        mind.speakAfter = now + 240;
        Mind listener = peer == null ? null : community.mind(peer);
        Fact fact = mind.tell(listener);
        if (peer != null) {
            listener.messageUntil = listener.heardUntil = now + 100;
            listener.sound = "conversation";
            mind.meet(peer, now, 0.02f);
            listener.meet(villager, now, fact == null ? 0 : 0.04f);
            if (fact != null) listener.learn(fact);
        }
        String text = fact == null ? "I'm working on " + mind.goal + "." : fact.words();
        for (var p : level.players()) {
            if (p.distanceToSqr(villager) <= 64)
                p.sendSystemMessage(Component.literal("<" + villager.getName().getString() + "> " + text));
        }
        return listener != null && fact != null;
    }

    private boolean act(String action) {
        return switch (action) {
            case "idle" -> false;
            case "talk" -> talk();
            case "read" -> {
                mind.learn(note.fact());
                mind.messageUntil = now + 100;
                yield true;
            }
            case "write" -> {
                mind.writeAfter = now + 600;
                yield mind.facts.values().stream().sorted(Comparator.comparingLong(Fact::observed).reversed())
                        .anyMatch(f -> community.write(villager.getUUID(), villager.blockPosition(), f));
            }
            case "travel" -> {
                BehaviorUtils.setWalkAndLookTargetMemories(villager, destination.pos(), 0.6f, 2);
                yield false;
            }
            default -> skills.perform(action);
        };
    }

    private static final Map<String, Float> REWARD = Map.ofEntries(
            Map.entry("forage", 0.06f), Map.entry("mine", 0.06f), Map.entry("craft", 0.14f),
            Map.entry("build", 0.45f), Map.entry("farm", 0.12f), Map.entry("feed", 0.10f),
            Map.entry("defend", 0.10f), Map.entry("eat", 0.25f), Map.entry("barter", 0.08f),
            Map.entry("equip", 0.15f), Map.entry("breed", 0.08f), Map.entry("talk", 0.08f),
            Map.entry("read", 0.04f));

    Outcome execute(String action, long seq) {
        if (!available(action)) return null;
        float health = Math.clamp(villager.getHealth() / villager.getMaxHealth(), 0, 1);
        boolean success = act(action);
        mind.hunger = skills.hunger();
        if (!mind.goal.equals(action) || now >= mind.goalUntil) mind.goalUntil = now + 120;
        mind.goal = action;
        if (success) mind.goalUntil = now;
        float reward = success ? REWARD.getOrDefault(action, 0f) : 0;
        if (success && preferred().contains(action)) reward += 0.025f;
        return new Outcome(seq, reward, health, success);
    }

    private List<String> preferred() {
        return switch (role) {
            case 0 -> List.of("build", "craft", "mine");
            case 1 -> List.of("farm", "feed", "forage");
            default -> List.of("talk", "barter");
        };
    }

    String localGoal() {
        if (available("defend")) return "defend";
        if (mind.hunger >= 0.45f && available("eat")) return "eat";
        if (available("rest")) return "rest";
        if (mind.goalUntil > now && available(mind.goal)) return mind.goal;
        if (available("read")) return "read";
        for (var key : preferred()) if (available(key)) return key;
        for (var key : List.of("equip", "build", "craft", "farm", "breed", "barter",
                "forage", "feed", "mine", "talk", "write", "travel", "explore"))
            if (available(key)) return key;
        return "idle";
    }
}

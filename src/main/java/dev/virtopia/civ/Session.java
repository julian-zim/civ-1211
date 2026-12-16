package dev.virtopia.civ;

import net.minecraft.core.Holder;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class Session {
    private static final TicketType<ChunkPos> TICKET =
            TicketType.create("virtopia_civ", Comparator.comparingLong(ChunkPos::toLong));
    private record Sound(Vec3 pos, int source, String kind, boolean danger, long tick) {}
    private record Pending(long tick, Map<Integer, Villager> targets,
                           CompletableFuture<List<Bridge.Choice>> result) {}

    final Config config;
    final MinecraftServer server;
    private final String id = UUID.randomUUID().toString();
    private final Bridge bridge;
    private final Map<Integer, Villager> loaded = new LinkedHashMap<>();
    private final Map<ServerLevel, ArrayDeque<Sound>> sounds = new HashMap<>();
    private final Map<Integer, Decision.Outcome> outcomes = new HashMap<>();
    private final List<Bridge.Row> deaths = new ArrayList<>();
    private Pending pending;
    private long sequence, applied, local, expired;
    private int cursor;

    Session(MinecraftServer server, Config config) {
        this.server = server;
        this.config = config;
        bridge = config.port() == 0 ? null : new Bridge(config.port());
    }

    void start() {
        if (config.anchor() != null) {
            var p = config.anchor();
            server.overworld().getChunkSource().addRegionTicket(TICKET, p, 2 + config.radius(), p);
        }
        for (var level : server.getAllLevels())
            for (var entity : level.getAllEntities()) load(entity);
    }

    void close() {
        if (bridge != null) bridge.close();
        var p = config.anchor();
        if (p != null)
            server.overworld().getChunkSource().removeRegionTicket(TICKET, p, 2 + config.radius(), p);
    }

    void load(Entity e) {
        if (e instanceof Villager v) loaded.put(v.getId(), v);
    }

    void unload(Entity e) {
        if (loaded.remove(e.getId(), e)) outcomes.remove(e.getId());
    }

    void death(Villager v) {
        var old = outcomes.remove(v.getId());
        if (old != null)
            deaths.add(new Bridge.Row(v.getId(), null, null, old.seq(), -1, true, old.success()));
        var community = Community.get((ServerLevel) v.level());
        community.minds.remove(v.getUUID());
        community.setDirty();
    }

    void hear(ServerLevel level, Holder<GameEvent> event, Vec3 pos, Entity source) {
        boolean danger = event.equals(GameEvent.EXPLODE) || event.equals(GameEvent.ENTITY_DAMAGE)
                || event.equals(GameEvent.ENTITY_DIE) || event.equals(GameEvent.PROJECTILE_SHOOT);
        if (!danger && !event.equals(GameEvent.STEP) && !event.equals(GameEvent.BLOCK_DESTROY)
                && !event.equals(GameEvent.BLOCK_PLACE) && !event.equals(GameEvent.INSTRUMENT_PLAY)) return;
        var queue = sounds.computeIfAbsent(level, key -> new ArrayDeque<>());
        if (queue.size() >= 256) queue.removeFirst();
        queue.addLast(new Sound(pos, source == null ? -1 : source.getId(),
                event.unwrapKey().map(k -> k.location().getPath()).orElse("noise"), danger, level.getGameTime()));
    }

    private void listen(Villager v) {
        var queue = sounds.get(v.level());
        if (queue == null) return;
        var level = (ServerLevel) v.level();
        long now = level.getGameTime();
        while (!queue.isEmpty() && queue.getFirst().tick < now - 80) queue.removeFirst();
        var mind = Community.get(level).mind(v);
        for (var sound : queue) {
            if (sound.source == v.getId() || v.distanceToSqr(sound.pos) > (sound.danger ? 256 : 64)) continue;
            mind.heardUntil = sound.tick + 80;
            if (sound.danger) mind.alarmUntil = sound.tick + 80;
            if (sound.danger || mind.alarmUntil <= now) mind.sound = sound.kind;
        }
    }

    private boolean ready(Villager v) {
        return Decision.eligible(v) && loaded.get(v.getId()) == v
                && ((ServerLevel) v.level()).isPositionEntityTicking(v.blockPosition());
    }

    void tick() {
        int tick = server.getTickCount();
        if (!server.tickRateManager().runsNormally()) return;
        if (config.anchor() != null) {
            server.overworld().resetEmptyTime();
            FieldTicks.tick(server.overworld(), config);
        }
        if (tick % 1200 == 0)
            for (var level : server.getAllLevels()) Community.get(level).prune(level.getGameTime());
        if (pending != null && pending.result.isDone()) {
            if (tick - pending.tick < config.interval()) {
                var response = new HashMap<Integer, String>();
                for (var item : pending.result.getNow(List.of())) {
                    if (item != null && item.action() != null && Bridge.ACTIONS.contains(item.action()))
                        response.putIfAbsent(item.id(), item.action());
                }
                for (var entry : pending.targets.entrySet()) {
                    if (!ready(entry.getValue())) continue;
                    var decision = new Decision(entry.getValue(), config.edits(), 0);
                    var action = response.get(entry.getKey());
                    if (action == null || !decision.available(action)) {
                        fallback(decision);
                    } else {
                        outcomes.put(entry.getKey(), decision.execute(action, sequence));
                        applied++;
                    }
                }
            }
            pending = null;
        }
        if (tick % config.interval() != 0) return;
        boolean request = bridge != null && pending == null;
        if (pending != null) expired++;
        List<Villager> candidates = loaded.values().stream().filter(this::ready).toList();
        var targets = new LinkedHashMap<Integer, Villager>();
        var rows = new ArrayList<>(deaths);
        deaths.clear();
        // Keep stable cohorts for recurrent learning, rotate when more villagers are loaded.
        if (tick % (config.interval() * 64) == 0) cursor += config.limit();
        for (int i = 0; i < Math.min(candidates.size(), config.limit()); i++) {
            var v = candidates.get(Math.floorMod(cursor + i, candidates.size()));
            listen(v);
            var d = new Decision(v, config.edits(), config.interval());
            if (request) {
                rows.add(d.snapshot(outcomes.remove(v.getId())));
                targets.put(v.getId(), v);
            } else {
                fallback(d);
            }
        }
        outcomes.clear();
        if (request && !rows.isEmpty())
            pending = new Pending(tick, targets, bridge.decide(id, ++sequence, rows));
    }

    private void fallback(Decision d) {
        d.execute(d.localGoal(), 0);
        local++;
    }

    long applied() { return applied; }

    String status() {
        return "Civ loaded=" + loaded.size() + " edits=" + config.edits() + " port=" + config.port()
                + " policy=" + applied + " local=" + local + " overdue=" + expired
                + " anchor=" + config.anchor();
    }
}

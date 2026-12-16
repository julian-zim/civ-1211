package dev.virtopia.civ;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.Comparator;
import java.util.Locale;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

public final class Civ implements ModInitializer {
    private static Session session;

    static long applied() { return session == null ? 0 : session.applied(); }

    public static void traded(Villager v) {
        if (session != null && v.level() instanceof ServerLevel level && v.getTradingPlayer() != null) {
            Community.get(level).mind(v).meet(v.getTradingPlayer(), level.getGameTime(), 0.06f);
        }
    }

    public static void hear(ServerLevel level, Holder<GameEvent> event, Vec3 pos, Entity source) {
        if (session != null && level.getServer() == session.server && level.getServer().isSameThread())
            session.hear(level, event, pos, source);
    }

    @Override public void onInitialize() {
        var config = Config.read();
        if (!config.enabled()) return;
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            session = new Session(server, config);
            session.start();
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            if (session != null) session.close();
            session = null;
        });
        ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
            if (session != null) session.load(entity);
        });
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> {
            if (session != null) session.unload(entity);
        });
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, cause) -> {
            if (session != null && entity instanceof Villager v) session.death(v);
        });
        ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, base, taken, blocked) -> {
            if (session != null && entity instanceof Villager v && source.getEntity() != null && taken > 0) {
                var level = (ServerLevel) v.level();
                Community.get(level).mind(v).meet(source.getEntity(), level.getGameTime(), -0.3f);
            }
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (session != null) session.tick();
        });
        UseEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (entity instanceof Villager v && player.isShiftKeyDown() && !player.isSpectator()
                    && hand == InteractionHand.MAIN_HAND && player.getMainHandItem().isEmpty()
                    && !v.isBaby() && !v.isTrading() && player.distanceToSqr(v) <= 36 && player.hasLineOfSight(v)) {
                if (player instanceof ServerPlayer p) converse(p, v, "hello");
                return InteractionResult.sidedSuccess(world.isClientSide);
            }
            return InteractionResult.PASS;
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, environment) ->
                dispatcher.register(literal("civ")
                    .then(literal("status").executes(c -> reply(c.getSource(), session.status())))
                    .then(literal("say").then(argument("message", StringArgumentType.greedyString())
                            .executes(c -> say(c.getSource(), StringArgumentType.getString(c, "message")))))
                    .then(literal("notes").executes(c -> notes(c.getSource())))
                    .then(literal("mark").executes(c -> mark(c.getSource())))
                    .then(literal("spawn").requires(s -> s.hasPermission(2))
                            .then(argument("count", IntegerArgumentType.integer(1, 256))
                            .executes(c -> spawn(c.getSource(), IntegerArgumentType.getInteger(c, "count")))))));
    }

    private static int reply(CommandSourceStack source, String text) {
        source.sendSuccess(() -> Component.literal(text), false);
        return 1;
    }

    private static int notes(CommandSourceStack source) throws CommandSyntaxException {
        var p = source.getPlayerOrException();
        var board = Community.get(p.serverLevel());
        var notes = board.notes.reversed().stream().filter(n -> p.blockPosition()
                .closerThan(BlockPos.of(n.location()), 6)
                && p.level().getGameTime() - n.fact().observed() <= Community.EXPIRY).limit(6).toList();
        if (notes.isEmpty()) return reply(source, "There are no notes here.");
        for (var n : notes) reply(source, n.fact().words());
        return notes.size();
    }

    private static int mark(CommandSourceStack source) throws CommandSyntaxException {
        var p = source.getPlayerOrException();
        if (p.isSpectator()) return 0;
        if (p.pick(6, 1, true) instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK) {
            var pos = hit.getBlockPos();
            var level = p.serverLevel();
            String kind = Survey.kind(level.getBlockState(pos));
            if (kind != null) {
                var fact = new Community.Fact(kind, pos.asLong(), level.getGameTime(), true);
                boolean written = Community.get(level).write(p.getUUID(), p.blockPosition(), fact);
                return reply(source, written ? "You left a note. " + fact.words() : "This is already recorded here.");
            }
        }
        return reply(source, "Look directly at a resource, bed, bell or workbench within six blocks.");
    }

    private static int say(CommandSourceStack source, String text) throws CommandSyntaxException {
        var p = source.getPlayerOrException();
        if (p.isSpectator()) return 0;
        var target = p.serverLevel().getEntitiesOfClass(Villager.class, p.getBoundingBox().inflate(6),
                v -> Decision.eligible(v) && p.distanceToSqr(v) <= 36 && p.hasLineOfSight(v))
                .stream().min(Comparator.comparingDouble(p::distanceToSqr)).orElse(null);
        if (target == null) return reply(source, "Come within six blocks of an available adult villager.");
        converse(p, target, text);
        return 1;
    }

    static void converse(ServerPlayer player, Villager v, String text) {
        var world = player.serverLevel();
        var data = Community.get(world);
        var mind = data.mind(v);
        long now = world.getGameTime();
        boolean met = mind.contacts.containsKey(player.getUUID());
        mind.meet(player, now, mind.messageUntil > now ? 0 : 0.02f);
        mind.messageUntil = mind.heardUntil = now + 100;
        String query = text.toLowerCase(Locale.ROOT);
        String response;
        if (query.contains("trade")) {
            response = "Use an ordinary right-click to see my offers if I have a profession.";
        } else if (query.contains("goal") || query.contains("doing") || query.contains("need")) {
            response = mind.hunger >= 0.5 ? "I'm hungry. Have you seen any ripe crops?"
                    : "My current plan is to " + mind.goal + ".";
        } else if (query.contains("sound") || query.contains("hear")) {
            response = mind.sound.isEmpty() ? "It has been quiet." : "The last sound I remember was "
                    + mind.sound.replace('_', ' ') + ".";
        } else if (query.contains("friend") || query.contains("trust")) {
            response = mind.trust(player) < 0.4f ? "You hurt me. Give me some space."
                    : mind.trust(player) > 0.65f ? "I trust you, friend." : "We're still getting acquainted.";
        } else if (mind.trust(player) < 0.4f && (query.contains("write") || query.contains("where")
                || query.contains("news"))) {
            response = "I'm keeping my discoveries to myself until I can trust you again.";
        } else if (query.contains("write")) {
            var fact = mind.tell(null);
            response = data.write(v.getUUID(), v.blockPosition(), fact)
                    ? "I left a note here. " + fact.words() : "I've nothing new to write here.";
        } else if (query.contains("where") || query.contains("news")) {
            var fact = mind.facts.values().stream().filter(f -> query.contains(f.kind()) || query.contains("news"))
                    .max(Comparator.comparingLong(Community.Fact::observed)).orElse(null);
            response = fact == null ? "I haven't seen that recently." : fact.words();
        } else {
            response = (met ? "Good to see you again, " : "Hello, ") + player.getName().getString()
                    + ". Ask about my goals, news, trust, trade or what I hear. I can write a note, too.";
        }
        player.sendSystemMessage(Component.literal("<" + v.getName().getString() + "> " + response));
    }

    private static int spawn(CommandSourceStack source, int count) {
        var anchor = session.config.anchor();
        var level = anchor == null ? source.getLevel() : source.getServer().overworld();
        var center = anchor == null ? BlockPos.containing(source.getPosition()) : anchor.getMiddleBlockPosition(0);
        int made = 0;
        for (int i = 0; i < 1024 && made < count; i++) {
            // Visit each surface column once, scattering arrivals across the area.
            int index = i * 137 % 1024;
            int x = center.getX() + (index & 31) - 16;
            int z = center.getZ() + (index >> 5) - 16;
            if (anchor != null && session.config.radius() == 0 && (x >> 4 != anchor.x || z >> 4 != anchor.z))
                continue;
            var pos = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, new BlockPos(x, 0, z));
            if (!level.getWorldBorder().isWithinBounds(pos) || !level.isEmptyBlock(pos)
                    || !level.isEmptyBlock(pos.above()) || !level.getBlockState(pos.below())
                    .isFaceSturdy(level, pos.below(), net.minecraft.core.Direction.UP)) continue;
            var villager = EntityType.VILLAGER.create(level);
            if (villager == null) break;
            villager.moveTo(Vec3.atBottomCenterOf(pos));
            if (level.noCollision(villager) && level.addFreshEntity(villager)) made++;
        }
        reply(source, "Spawned " + made + " of " + count + " villagers.");
        return made;
    }
}

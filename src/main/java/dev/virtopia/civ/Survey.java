package dev.virtopia.civ;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A single server-thread observation. Never retain a Survey or its entity references across ticks. */
final class Survey {
    private static final int RANGE = 5;
    static final Set<Block> ORES = Set.of(Blocks.COAL_ORE, Blocks.IRON_ORE, Blocks.COPPER_ORE,
            Blocks.DEEPSLATE_COAL_ORE, Blocks.DEEPSLATE_IRON_ORE, Blocks.DEEPSLATE_COPPER_ORE);
    static final Set<Block> LOGS = Set.of(Blocks.OAK_LOG, Blocks.SPRUCE_LOG, Blocks.BIRCH_LOG,
            Blocks.JUNGLE_LOG, Blocks.ACACIA_LOG, Blocks.DARK_OAK_LOG, Blocks.CHERRY_LOG, Blocks.MANGROVE_LOG);

    private final ServerLevel level;
    private final Villager villager;
    final Map<String, BlockPos> points = new LinkedHashMap<>();
    final List<Mob> mobs = new ArrayList<>();
    Mob threat;
    BlockPos grass;
    BlockPos emptyPlot;

    Survey(ServerLevel level, Villager villager) {
        this.level = level;
        this.villager = villager;
        BlockPos feet = villager.blockPosition();
        if (covered(feet)) points.put("shelter", feet);

        // An 11x11 footprint overlaps at most four chunks. Check their availability once.
        int x0 = SectionPos.blockToSectionCoord(feet.getX() - RANGE);
        int z0 = SectionPos.blockToSectionCoord(feet.getZ() - RANGE);
        LevelChunk[] chunks = new LevelChunk[4];
        for (int i = 0; i < chunks.length; i++) {
            chunks[i] = level.getChunkSource().getChunkNow(x0 + i % 2, z0 + i / 2);
        }
        // A cave wall can hide hundreds of ores. Bound the number of rays even on a miss.
        Map<String, Integer> attempts = new LinkedHashMap<>();
        for (BlockPos pos : BlockPos.withinManhattan(feet, RANGE, 3, RANGE)) {
            int x = SectionPos.blockToSectionCoord(pos.getX()) - x0;
            int z = SectionPos.blockToSectionCoord(pos.getZ()) - z0;
            LevelChunk chunk = chunks[x + z * 2];
            if (chunk == null) continue;
            BlockState state = chunk.getBlockState(pos);
            if (state.isAir()) continue;
            if (state.is(Blocks.SHORT_GRASS) && grass == null
                    && attempts.merge("grass", 1, Integer::sum) <= 12 && visible(pos)) {
                grass = pos.immutable();
            }
            if (state.is(Blocks.FARMLAND) && emptyPlot == null && chunk.getBlockState(pos.above()).isAir()
                    && attempts.merge("empty", 1, Integer::sum) <= 12 && visible(pos)) {
                emptyPlot = pos.immutable();
            }
            String kind = kind(state);
            if (kind == null || points.containsKey(kind) || attempts.merge(kind, 1, Integer::sum) > 12) continue;
            if (!visible(pos)) continue;
            points.put(kind, pos.immutable());
            if (kind.equals("stone") && cave(pos)) points.put("cave", pos.immutable());
        }

        level.getEntities(EntityTypeTest.forClass(Mob.class), villager.getBoundingBox().inflate(8),
                mob -> mob != villager && mob.isAlive(), mobs, 48);
        mobs.removeIf(mob -> !villager.hasLineOfSight(mob));
        mobs.sort(Comparator.comparingDouble(villager::distanceToSqr));
        for (Mob mob : mobs) {
            if (mob instanceof Animal) points.putIfAbsent("animal", mob.blockPosition());
            if (mob instanceof Villager) points.putIfAbsent("villager", mob.blockPosition());
            if (threat == null && mob instanceof Enemy && !mob.isAlliedTo(villager)
                    && (mob.getTarget() instanceof Villager || mob.getTarget() instanceof Player)) {
                threat = mob;
                points.put("threat", mob.blockPosition());
            }
        }
    }

    boolean loaded(BlockPos pos) {
        return level.isInWorldBounds(pos) && level.getWorldBorder().isWithinBounds(pos)
                && level.getChunkSource().getChunkNow(SectionPos.blockToSectionCoord(pos.getX()),
                SectionPos.blockToSectionCoord(pos.getZ())) != null;
    }

    boolean visible(BlockPos pos) {
        BlockPos feet = villager.blockPosition();
        if (Math.abs(feet.getX() - pos.getX()) > RANGE || Math.abs(feet.getZ() - pos.getZ()) > RANGE
                || Math.abs(feet.getY() - pos.getY()) > 3 || !loaded(pos)) return false;
        // For diagonal rays check both intervening chunks before calling the world's ray caster.
        if (!loaded(new BlockPos(feet.getX(), pos.getY(), pos.getZ()))
                || !loaded(new BlockPos(pos.getX(), pos.getY(), feet.getZ()))) return false;
        var hit = level.clip(new ClipContext(villager.getEyePosition(), Vec3.atCenterOf(pos),
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, villager));
        return hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(pos);
    }

    boolean stillValid(String kind, BlockPos pos) {
        if (!visible(pos)) return true; // No new evidence.
        return switch (kind) {
            case "shelter" -> covered(pos);
            case "cave" -> cave(pos);
            case "animal" -> mobs.stream().anyMatch(m -> m instanceof Animal && m.blockPosition().equals(pos));
            case "villager" -> mobs.stream().anyMatch(m -> m instanceof Villager && m.blockPosition().equals(pos));
            case "threat" -> threat != null && threat.blockPosition().equals(pos);
            default -> kind.equals(kind(level.getBlockState(pos)));
        };
    }

    private boolean covered(BlockPos pos) {
        return !level.canSeeSky(pos) && !level.isWaterAt(pos);
    }

    private boolean cave(BlockPos pos) {
        return "stone".equals(kind(level.getBlockState(pos))) && level.isEmptyBlock(pos.above())
                && level.isEmptyBlock(pos.above(2)) && level.getBrightness(LightLayer.SKY, pos.above()) < 4;
    }

    static String kind(BlockState state) {
        Block block = state.getBlock();
        if (block == Blocks.STONE || block == Blocks.DEEPSLATE) return "stone";
        if (ORES.contains(block) || state.is(BlockTags.GOLD_ORES) || state.is(BlockTags.DIAMOND_ORES)
                || state.is(BlockTags.REDSTONE_ORES) || state.is(BlockTags.LAPIS_ORES)
                || state.is(BlockTags.EMERALD_ORES)) return "ore";
        if (LOGS.contains(block)) return "tree";
        if (block == Blocks.BELL) return "bell";
        if (state.is(BlockTags.BEDS)) return "bed";
        if (block == Blocks.CRAFTING_TABLE) return "table";
        if (block == Blocks.WATER) return "water";
        if (block == Blocks.SWEET_BERRY_BUSH && state.getValue(SweetBerryBushBlock.AGE) >= 2) return "food";
        if (block instanceof CropBlock crop) return crop.isMaxAge(state) ? "harvest" : "farm";
        if (block == Blocks.FARMLAND) return "farmland";
        return null;
    }
}

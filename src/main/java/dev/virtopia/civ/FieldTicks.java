package dev.virtopia.civ;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

/** 1.21.1 skips ordinary random block ticks away from players. Only sample known food crops. */
final class FieldTicks {
    private FieldTicks() {}

    static void tick(ServerLevel level, Config config) {
        if (!config.crops() || !config.edits() || config.anchor() == null || !level.players().isEmpty()
                || !level.getGameRules().getBoolean(GameRules.RULE_MOBGRIEFING)) return;
        int speed = Math.min(16, level.getGameRules().getInt(GameRules.RULE_RANDOMTICKING));
        if (speed <= 0) return;
        int r = config.radius();
        for (int x = -r; x <= r; x++) {
            for (int z = -r; z <= r; z++) {
                LevelChunk chunk = level.getChunkSource().getChunkNow(config.anchor().x + x, config.anchor().z + z);
                if (chunk == null) continue;
                LevelChunkSection[] sections = chunk.getSections();
                for (int i = 0; i < sections.length; i++) {
                    if (!sections[i].isRandomlyTickingBlocks()) continue;
                    for (int n = 0; n < speed; n++) {
                        int offset = level.random.nextInt(4096);
                        int dx = offset & 15, dy = offset >> 4 & 15, dz = offset >> 8;
                        var state = sections[i].getBlockState(dx, dy, dz);
                        if (!state.isRandomlyTicking() || !(state.is(Blocks.WHEAT) || state.is(Blocks.POTATOES)
                                || state.is(Blocks.BEETROOTS) || state.is(Blocks.CARROTS)
                                || state.is(Blocks.SWEET_BERRY_BUSH))) continue;
                        BlockPos pos = chunk.getPos().getBlockAt(dx, level.getMinBuildHeight() + i * 16 + dy, dz);
                        if (level.getWorldBorder().isWithinBounds(pos)) state.randomTick(level, pos, level.random);
                    }
                }
            }
        }
    }
}

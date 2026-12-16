package dev.virtopia.civ;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.phys.Vec3;

public final class CommunityTests implements FabricGameTest {
    private static final BlockPos CENTER = new BlockPos(3, 2, 3);

    @GameTest(template = EMPTY_STRUCTURE)
    public void customerHasPriority(GameTestHelper test) {
        var villager = test.spawn(EntityType.VILLAGER, Vec3.atBottomCenterOf(CENTER));
        var buyer = test.makeMockPlayer(net.minecraft.world.level.GameType.SURVIVAL);
        villager.setTradingPlayer(buyer);
        var offer = new net.minecraft.world.item.trading.MerchantOffer(
                new net.minecraft.world.item.trading.ItemCost(Items.EMERALD), new ItemStack(Items.BREAD), 3, 1, 0);
        test.assertFalse(Decision.eligible(villager), "Policy should pause during trading");
        villager.notifyTrade(offer);
        test.assertTrue(offer.getUses() == 1, "Vanilla trade accounting");
        if (Boolean.parseBoolean(System.getenv("CIV_ENABLED"))) {
            test.assertTrue(Community.get(test.getLevel()).mind(villager).trust(buyer) > 0.5,
                    "Expected the completed trade to earn trust");
        }
        villager.setTradingPlayer(null);
        test.assertTrue(Decision.eligible(villager), "Policy should resume after trading");
        test.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void unattendedField(GameTestHelper test) {
        var level = test.getLevel();
        var center = new net.minecraft.world.level.ChunkPos(test.absolutePos(CENTER));
        var disabled = new Config(true, false, 0, 20, 1, center, 1, true);
        var enabled = new Config(true, true, 0, 20, 1, center, 1, true);
        for (int x = 1; x <= 6; x++) {
            for (int z = 1; z <= 6; z++) {
                test.setBlock(x, 1, z, Blocks.FARMLAND);
                test.setBlock(x, 2, z, Blocks.WHEAT);
                test.setBlock(x, 4, z, Blocks.GLOWSTONE);
            }
        }
        test.runAfterDelay(20, () -> {
            var rate = level.getGameRules().getRule(net.minecraft.world.level.GameRules.RULE_RANDOMTICKING);
            int previous = rate.get();
            try {
                rate.set(3, level.getServer());
                for (int i = 0; i < 100; i++) FieldTicks.tick(level, disabled);
                test.assertBlockProperty(CENTER, net.minecraft.world.level.block.CropBlock.AGE, 0);
                for (int i = 0; i < 8192; i++) FieldTicks.tick(level, enabled);
            } finally {
                rate.set(previous, level.getServer());
            }
            boolean grew = false;
            for (int x = 1; x <= 6; x++) {
                for (int z = 1; z <= 6; z++) {
                    if (test.getBlockState(new BlockPos(x, 2, z))
                            .getValue(net.minecraft.world.level.block.CropBlock.AGE) > 0) grew = true;
                }
            }
            test.assertTrue(grew, "No growth, light=" + level.getRawBrightness(test.absolutePos(CENTER), 0)
                    + " players=" + level.players().size() + " initial tick speed=" + previous);
            test.succeed();
        });
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void communityMemory(GameTestHelper test) {
        var world = test.getLevel();
        var state = Community.get(world);
        var a = test.spawn(EntityType.VILLAGER, Vec3.atBottomCenterOf(CENTER));
        var b = test.spawn(EntityType.VILLAGER, Vec3.atBottomCenterOf(CENTER.east()));
        var am = state.mind(a);
        var bm = state.mind(b);
        long now = world.getGameTime();
        var pos = test.absolutePos(CENTER.west());
        test.setBlock(CENTER.west(), Blocks.IRON_ORE);
        var frame = new Decision(a, false, 20);
        test.assertTrue(am.knows("ore"), "Didn't learn from vision");
        var obs = frame.snapshot(null);
        test.assertTrue(obs.obs().length == Bridge.FEATURES.size() && obs.obs()[16] == 1, "Feature order");
        test.assertTrue(frame.execute("talk", 1).success(), "Expected an exchange");
        test.assertTrue(bm.knows("ore") && bm.trust(a) > 0.5, "Listener did not learn or remember speaker");
        test.assertTrue(state.write(a.getUUID(), pos, am.tell(null)), "Missing local note");
        var c = test.spawn(EntityType.VILLAGER, Vec3.atBottomCenterOf(CENTER.south()));
        test.assertTrue(new Decision(c, false, 0).execute("read", 2).success()
                && state.mind(c).knows("ore"), "Reader didn't learn");
        test.setBlock(CENTER.west(), Blocks.AIR);
        am.observe(new Skills(world, a, 0.2f, false), now + 1);
        test.assertFalse(am.knows("ore"), "Stale observation");
        var correction = am.tell(bm);
        test.assertTrue(correction != null && !correction.present(), "Missing correction");
        bm.learn(correction);
        bm.learn(new Community.Fact("ore", pos.asLong(), now, true));
        test.assertFalse(bm.knows("ore"), "Hearsay overwrote newer evidence");
        var copy = Community.load(state.save(new CompoundTag(), world.registryAccess()), world.registryAccess());
        test.assertTrue(copy.mind(b).trust(a) == bm.trust(a) && !copy.mind(b).knows("ore")
                && !copy.notes.isEmpty() && copy.mind(c).knows("ore"), "Broken save/load");
        test.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 30000)
    public void policyLoop(GameTestHelper test) {
        if (!Boolean.parseBoolean(System.getenv("CIV_GAMECHECK"))) {
            test.succeed();
            return;
        }
        var level = test.getLevel();
        int decisions = Integer.parseInt(System.getenv().getOrDefault("CIV_CHECK_DECISIONS", "12"));
        for (int x = 0; x <= 7; x++) {
            for (int z = 0; z <= 7; z++) {
                test.setBlock(x, 1, z, Blocks.DIRT);
                if (x == 0 || z == 0 || x == 7 || z == 7) test.setBlock(x, 2, z, Blocks.OAK_FENCE);
            }
        }
        test.setBlock(1, 2, 1, Blocks.CRAFTING_TABLE);
        test.setBlock(5, 1, 2, Blocks.FARMLAND);
        test.setBlock(5, 2, 2, Blocks.WHEAT.defaultBlockState()
                .setValue(net.minecraft.world.level.block.CropBlock.AGE, 7));
        test.setBlock(5, 2, 5, Blocks.STONE);
        test.setBlock(6, 2, 5, Blocks.COAL_ORE);
        var v = test.spawn(EntityType.VILLAGER, Vec3.atBottomCenterOf(CENTER));
        v.getInventory().addItem(new ItemStack(Items.OAK_LOG, 3));
        for (var pos : java.util.List.of(CENTER.east(), CENTER.south(), CENTER.west())) {
            var other = test.spawn(EntityType.VILLAGER, Vec3.atBottomCenterOf(pos));
            other.getInventory().addItem(new ItemStack(Items.BREAD, 9));
            other.getInventory().addItem(new ItemStack(Items.OAK_PLANKS, 12));
        }
        level.gameEvent(null, GameEvent.EXPLODE, v.blockPosition());
        test.succeedWhen(() -> {
            test.assertTrue(Community.get(level).mind(v).alarmUntil > 0, "No danger event");
            test.assertTrue(Civ.applied() >= decisions, "No complete policy loop");
        });
    }
}

package dev.virtopia.civ;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.phys.Vec3;

public final class VillageTests implements FabricGameTest {
    private static final BlockPos CENTER = new BlockPos(3, 2, 3);

    private Villager spawn(GameTestHelper test) {
        for (int x = 1; x <= 5; x++) {
            for (int z = 1; z <= 5; z++) test.setBlock(x, 1, z, Blocks.DIRT);
        }
        return test.spawn(EntityType.VILLAGER, Vec3.atBottomCenterOf(CENTER));
    }

    private Skills inspect(GameTestHelper test, Villager villager) {
        return new Skills(test.getLevel(), villager, 0.75f, true);
    }

    private void act(GameTestHelper test, Villager villager, String action) {
        var skills = inspect(test, villager);
        test.assertTrue(skills.available(action), "Missing action " + action);
        test.assertTrue(skills.perform(action), "Failed action " + action);
        test.assertFalse(skills.perform(action), "Repeated a consumed decision");
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void workshopAndMining(GameTestHelper test) {
        var villager = spawn(test);
        var bag = villager.getInventory();
        var stone = CENTER.west().above();
        var ore = stone.west();
        test.setBlock(CENTER.south(), Blocks.CRAFTING_TABLE);
        test.setBlock(stone, Blocks.STONE);
        test.setBlock(ore, Blocks.COAL_ORE);
        var before = inspect(test, villager);
        test.assertFalse(before.available("mine"), "No tool");
        test.assertFalse(before.visible(test.absolutePos(ore)), "Saw through stone");
        bag.addItem(new ItemStack(Items.OAK_LOG, 2));
        for (int i = 0; i < 4; i++) act(test, villager, "craft");
        test.assertTrue(bag.countItem(Items.WOODEN_PICKAXE) == 1 && bag.countItem(Items.OAK_LOG) == 0,
                "Expected log, plank, stick and tool recipes");
        act(test, villager, "equip");
        test.assertFalse(new Skills(test.getLevel(), villager, 0, false).available("mine"), "Edit gate");
        act(test, villager, "mine");
        test.assertBlockPresent(Blocks.AIR, stone);
        test.assertTrue(bag.countItem(Items.COBBLESTONE) == 1, "Missing loot");
        test.assertTrue(villager.getOffhandItem().getDamageValue() == 1, "Missing wear");
        var after = inspect(test, villager);
        test.assertFalse(after.stillValid("stone", test.absolutePos(stone)), "Stale block memory");
        test.assertTrue(test.absolutePos(ore).equals(after.sightings().get("ore")), "Uncovered ore");
        test.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void harvestAndEat(GameTestHelper test) {
        var villager = spawn(test);
        var crop = CENTER.east();
        test.setBlock(crop.below(), Blocks.FARMLAND);
        test.setBlock(crop, Blocks.WHEAT.defaultBlockState().setValue(CropBlock.AGE, 7));
        test.assertFalse(new Skills(test.getLevel(), villager, 0, false).available("farm"), "Edit gate");
        act(test, villager, "farm");
        test.assertBlockProperty(crop, CropBlock.AGE, 0);
        var bag = villager.getInventory();
        test.assertTrue(bag.countItem(Items.WHEAT) == 1, "Harvested wheat");
        bag.addItem(new ItemStack(Items.BREAD));
        var meal = inspect(test, villager);
        test.assertTrue(meal.perform("eat") && meal.hunger() < 0.75f && bag.countItem(Items.BREAD) == 0,
                "Food should be consumed");
        test.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void startAnIrrigatedField(GameTestHelper test) {
        var villager = spawn(test);
        var bag = villager.getInventory();
        var bank = CENTER.east().below();
        test.setBlock(bank.east(), Blocks.WATER);
        test.setBlock(CENTER.west(), Blocks.CRAFTING_TABLE);
        bag.addItem(new ItemStack(Items.WHEAT_SEEDS));
        bag.addItem(new ItemStack(Items.OAK_PLANKS, 2));
        bag.addItem(new ItemStack(Items.STICK, 2));
        act(test, villager, "craft");
        test.assertTrue(bag.countItem(Items.WOODEN_HOE) == 1, "Missing hoe");
        act(test, villager, "farm");
        test.assertBlockPresent(Blocks.FARMLAND, bank);
        act(test, villager, "farm");
        test.assertBlockPresent(Blocks.WHEAT, bank.above());
        test.assertTrue(bag.countItem(Items.WHEAT_SEEDS) == 0, "Sowing must cost a seed");
        test.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void timberRequiresLeaves(GameTestHelper test) {
        var villager = spawn(test);
        // Keep the leaves above the eye ray to the trunk.
        var trunk = CENTER.south().above();
        test.setBlock(trunk, Blocks.OAK_LOG);
        test.assertFalse(inspect(test, villager).available("mine"), "Uncrowned log");
        test.setBlock(trunk.above(), Blocks.OAK_LEAVES);
        act(test, villager, "mine");
        test.assertBlockPresent(Blocks.AIR, trunk);
        test.assertTrue(villager.getInventory().countItem(Items.OAK_LOG) == 1, "Missing timber");
        test.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void failedCraftKeepsInventory(GameTestHelper test) {
        var villager = spawn(test);
        var bag = villager.getInventory();
        bag.setItem(0, new ItemStack(Items.OAK_LOG, 2));
        for (int i = 1; i < bag.getContainerSize(); i++) bag.setItem(i, new ItemStack(Items.DIRT, 64));
        var skills = inspect(test, villager);
        test.assertTrue(skills.available("craft"), "Missing recipe candidate");
        test.assertFalse(skills.perform("craft"), "Output did not fit");
        test.assertTrue(bag.countItem(Items.OAK_LOG) == 2 && bag.countItem(Items.OAK_PLANKS) == 0,
                "Failed recipe spent ingredients");
        test.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void fairExchange(GameTestHelper test) {
        var villager = spawn(test);
        var neighbor = test.spawn(EntityType.VILLAGER, Vec3.atBottomCenterOf(CENTER.east()));
        var ours = villager.getInventory();
        var theirs = neighbor.getInventory();
        ours.addItem(new ItemStack(Items.BREAD, 12));
        theirs.addItem(new ItemStack(Items.OAK_PLANKS, 4));
        act(test, villager, "barter");
        test.assertTrue(ours.countItem(Items.OAK_PLANKS) == 1 && theirs.countItem(Items.OAK_PLANKS) == 3,
                "Unbalanced plank exchange");
        act(test, villager, "breed");
        test.assertTrue(ours.countItem(Items.BREAD) == 10 && theirs.countItem(Items.BREAD) == 2,
                "Missing bread after barter and food sharing");
        test.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void flockAndBedding(GameTestHelper test) {
        var villager = spawn(test);
        var bag = villager.getInventory();
        var sheep = test.spawn(EntityType.SHEEP, Vec3.atBottomCenterOf(CENTER.east()));
        bag.addItem(new ItemStack(Items.IRON_INGOT, 2));
        bag.addItem(new ItemStack(Items.WHEAT));
        act(test, villager, "craft");
        act(test, villager, "feed");
        test.assertTrue(sheep.isInLove() && bag.countItem(Items.WHEAT) == 0, "Feeding");
        act(test, villager, "forage");
        test.assertTrue(sheep.isSheared(), "Shearing");
        // Shearing gives a random yield. Supply a fixed unreserved stack for the pickup and bed checks.
        var wool = test.spawnItem(Items.WHITE_WOOL, CENTER);
        wool.setItem(new ItemStack(Items.WHITE_WOOL, 3));
        wool.setNoPickUpDelay();
        act(test, villager, "forage");
        test.assertTrue(wool.isRemoved() && bag.countItem(Items.WHITE_WOOL) == 3, "Pickup");
        bag.addItem(new ItemStack(Items.OAK_PLANKS, 3));
        test.setBlock(CENTER.west(), Blocks.CRAFTING_TABLE);
        act(test, villager, "craft");
        test.assertTrue(bag.countItem(Items.WHITE_BED) == 1, "Bed crafting");
        act(test, villager, "build");
        test.assertTrue(bag.countItem(Items.WHITE_BED) == 0 && inspect(test, villager).sightings().containsKey("bed"),
                "Bed placement");
        test.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void canopy(GameTestHelper test) {
        var villager = spawn(test);
        var bag = villager.getInventory();
        bag.addItem(new ItemStack(Items.OAK_PLANKS, 10));
        test.assertFalse(new Skills(test.getLevel(), villager, 0, false).available("build"), "Edit gate");
        act(test, villager, "build");
        test.assertTrue(bag.isEmpty(), "Consume ten planks");
        test.assertBlockPresent(Blocks.OAK_PLANKS, CENTER.above(2));
        test.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void defendAgainstHostile(GameTestHelper test) {
        var villager = spawn(test);
        var zombie = test.spawn(EntityType.ZOMBIE, Vec3.atBottomCenterOf(CENTER.west()));
        zombie.setTarget(villager);
        test.assertFalse(new Skills(test.getLevel(), villager, 0, false).available("defend"), "Edit gate");
        float before = zombie.getHealth();
        act(test, villager, "defend");
        test.assertTrue(zombie.getHealth() < before, "Hostile unharmed");
        test.succeed();
    }
}

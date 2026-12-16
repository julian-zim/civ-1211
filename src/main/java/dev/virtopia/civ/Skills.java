package dev.virtopia.civ;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.behavior.BehaviorUtils;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.ai.util.LandRandomPos;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.Sheep;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** One decision, built and executed synchronously on the server thread. */
final class Skills {
    private static final Map<Block, Item> CROPS = Map.of(Blocks.WHEAT, Items.WHEAT_SEEDS,
            Blocks.CARROTS, Items.CARROT, Blocks.POTATOES, Items.POTATO, Blocks.BEETROOTS, Items.BEETROOT_SEEDS);
    private final ServerLevel level;
    private final Villager villager;
    private final SimpleContainer bag;
    private final Survey survey;
    private final Map<String, BooleanSupplier> choices = new HashMap<>();
    private float hunger;

    Skills(ServerLevel level, Villager villager, float hunger, boolean allowEdits) {
        this.level = level;
        this.villager = villager;
        this.hunger = hunger;
        bag = villager.getInventory();
        survey = new Survey(level, villager);
        if (!Decision.eligible(villager)) return;

        choices.put("explore", this::explore);
        planPersonal();
        planExchange();
        if (allowEdits && level.getGameRules().getBoolean(GameRules.RULE_MOBGRIEFING)) {
            if (level.getGameRules().getBoolean(GameRules.RULE_DOBLOCKDROPS)) planGathering();
            planConstruction();
            planAnimals();
            if (threatened()) {
                offerAt("defend", survey.threat.blockPosition(), () -> villager.distanceToSqr(survey.threat) <= 6.25
                        && survey.threat.hurt(level.damageSources().mobAttack(villager), 2f));
            }
        }
    }

    boolean available(String action) { return choices.containsKey(action); }
    boolean threatened() { return survey.threat != null; }
    Map<String, BlockPos> sightings() { return survey.points; }
    boolean visible(BlockPos pos) { return survey.visible(pos); }
    boolean stillValid(String kind, BlockPos pos) { return survey.stillValid(kind, pos); }
    float hunger() { return hunger; }
    float shelter() { return survey.points.containsKey("shelter") ? 1f : 0f; }

    float food() {
        int points = 0;
        for (var stack : bag.getItems()) points += stack.getCount() * foodPoints(stack);
        return Math.min(1f, points / 12f);
    }

    float materials() {
        int units = 0;
        for (var stack : bag.getItems()) {
            if (stack.is(ItemTags.LOGS_THAT_BURN)) units += 4 * stack.getCount();
            else if (stack.is(ItemTags.PLANKS) || stack.is(Items.COBBLESTONE) || stack.is(Items.COBBLED_DEEPSLATE)
                    || stack.is(Items.RAW_IRON) || stack.is(Items.RAW_COPPER) || stack.is(Items.COAL)) {
                units += stack.getCount();
            }
        }
        return Math.min(1f, units / 16f);
    }

    float gear() {
        float tool = villager.getOffhandItem().is(ItemTags.PICKAXES) ? 0.5f : 0;
        return tool + Math.min(0.5f, villager.getArmorValue() / 10f);
    }

    boolean perform(String action) {
        var effect = choices.get(action);
        choices.clear(); // Captured slots and destinations are valid for one immediate attempt.
        if (effect == null || !Decision.eligible(villager) || !effect.getAsBoolean()) return false;
        villager.swing(InteractionHand.MAIN_HAND);
        return true;
    }

    private void offerAt(String action, BlockPos target, BooleanSupplier effect) {
        choices.putIfAbsent(action, () -> {
            if (villager.getEyePosition().distanceToSqr(Vec3.atCenterOf(target)) > 6.25) {
                BehaviorUtils.setWalkAndLookTargetMemories(villager, target, 0.65f, 1);
                return false;
            }
            return effect.getAsBoolean();
        });
    }

    private boolean explore() {
        Vec3 goal = LandRandomPos.getPos(villager, 8, 3);
        if (goal != null && survey.loaded(BlockPos.containing(goal))) {
            villager.getBrain().setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(goal, 0.6f, 1));
        }
        return false; // Navigation alone is not a completed interaction.
    }

    private static int foodPoints(ItemStack stack) {
        return stack.is(Items.SWEET_BERRIES) ? 1 : Villager.FOOD_POINTS.getOrDefault(stack.getItem(), 0);
    }

    private void planPersonal() {
        for (int i = 0; i < bag.getContainerSize(); i++) {
            int slot = i;
            ItemStack stack = bag.getItem(i);
            int points = foodPoints(stack);
            if (points > 0 && hunger >= 0.15f) {
                choices.putIfAbsent("eat", () -> {
                    bag.removeItem(slot, 1);
                    hunger = Math.max(0, hunger - 0.15f * points);
                    villager.gameEvent(GameEvent.EAT);
                    return true;
                });
            }

            EquipmentSlot target = null;
            if (stack.getItem() instanceof ArmorItem armor && villager.getItemBySlot(armor.getEquipmentSlot()).isEmpty()) {
                target = armor.getEquipmentSlot();
            } else if (stack.is(ItemTags.PICKAXES) && (villager.getOffhandItem().isEmpty()
                    || stack.is(Items.STONE_PICKAXE) && villager.getOffhandItem().is(Items.WOODEN_PICKAXE))) {
                // Vanilla trades temporarily replace the main hand.
                target = EquipmentSlot.OFFHAND;
            }
            if (target != null) {
                EquipmentSlot part = target;
                choices.putIfAbsent("equip", () -> {
                    ItemStack old = villager.getItemBySlot(part);
                    villager.setItemSlot(part, bag.removeItem(slot, 1));
                    if (!old.isEmpty()) bag.setItem(slot, old);
                    return true;
                });
            }
        }

        BlockPos table = survey.points.get("table");
        var plan = Workshop.choose(villager, table != null, survey.points.containsKey("water"));
        if (plan != null) {
            if (plan.needsTable()) offerAt("craft", table, () -> plan.craft(level, bag));
            else choices.put("craft", () -> plan.craft(level, bag));
        }
        if (threatened()) return;
        if (shelter() > 0 && hunger < 0.6f && villager.getHealth() < villager.getMaxHealth()) {
            choices.put("rest", () -> {
                float before = villager.getHealth();
                villager.heal(1);
                return villager.getHealth() > before;
            });
        } else if (level.isNight() && shelter() == 0) {
            villager.getBrain().getMemory(MemoryModuleType.HOME)
                    .filter(home -> home.dimension().equals(level.dimension()) && home.pos().closerThan(villager.blockPosition(), 32)
                            && survey.loaded(home.pos()))
                    .ifPresent(home -> choices.put("rest", () -> {
                        BehaviorUtils.setWalkAndLookTargetMemories(villager, home.pos(), 0.6f, 1);
                        return false; // Vanilla decides when to sleep and whether the bed is usable.
                    }));
        }
    }

    private void planGathering() {
        BlockPos bush = survey.points.get("food");
        if (bush != null) {
            BlockState state = level.getBlockState(bush);
            offerAt("forage", bush, () -> harvest(bush, state, state.setValue(SweetBerryBushBlock.AGE, 1), Items.AIR));
        }
        if (bush == null) planSupplies();
        for (String kind : List.of("ore", "stone")) {
            BlockPos pos = survey.points.get(kind);
            if (pos == null || !safeToRemove(pos)) continue;
            BlockState state = level.getBlockState(pos);
            if (kind.equals("ore") && !Survey.ORES.contains(state.getBlock())) continue;
            var tool = villager.getOffhandItem();
            if (tool.is(ItemTags.PICKAXES) && tool.isCorrectToolForDrops(state)) {
                offerAt("mine", pos, () -> breakBlock(pos, tool));
            }
        }
        BlockPos tree = survey.points.get("tree");
        if (!available("mine") && tree != null && hasCrown(tree) && safeToRemove(tree)) {
            offerAt("mine", tree, () -> breakBlock(tree, ItemStack.EMPTY));
        }
        planFarming();
    }

    private void planFarming() {
        BlockPos crop = survey.points.get("harvest");
        if (crop != null) {
            BlockState state = level.getBlockState(crop);
            Item seed = CROPS.get(state.getBlock());
            if (seed != null) offerAt("farm", crop, () -> harvest(crop, state,
                    ((CropBlock) state.getBlock()).getStateForAge(0), seed));
        }
        if (available("farm")) return;
        var water = survey.points.get("water");
        var soil = survey.emptyPlot;
        ItemStack seed = ItemStack.EMPTY;
        ItemStack hoe = ItemStack.EMPTY;
        for (var stack : bag.getItems()) {
            if (stack.getItem() instanceof BlockItem item && CROPS.get(item.getBlock()) == item) seed = stack;
            if (stack.is(Items.WOODEN_HOE)) hoe = stack;
        }
        if (seed.isEmpty()) {
            if ((water != null || soil != null) && survey.grass != null) {
                offerAt("farm", survey.grass, () -> breakBlock(survey.grass, ItemStack.EMPTY));
            }
        } else if (soil != null && survey.visible(soil.above())) {
            ItemStack planting = seed;
            offerAt("farm", soil.above(), () -> {
                var plant = ((BlockItem) planting.getItem()).getBlock().defaultBlockState();
                if (!plant.canSurvive(level, soil.above()) || !level.setBlockAndUpdate(soil.above(), plant)) return false;
                planting.shrink(1);
                bag.setChanged();
                level.gameEvent(villager, GameEvent.BLOCK_PLACE, soil.above());
                return true;
            });
        } else if (water != null && !hoe.isEmpty()) {
            ItemStack tiller = hoe;
            BlockPos nearest = null;
            for (Direction side : Direction.Plane.HORIZONTAL) {
                BlockPos bank = water.relative(side);
                if (!survey.visible(bank) || !free(bank.above())) continue;
                var state = level.getBlockState(bank);
                if (!state.is(Blocks.DIRT) && !state.is(Blocks.GRASS_BLOCK)) continue;
                if (nearest == null || bank.distToCenterSqr(villager.position()) < nearest.distToCenterSqr(villager.position())) {
                    nearest = bank;
                }
            }
            if (nearest == null) return;
            BlockPos bank = nearest;
            offerAt("farm", bank, () -> {
                if (!level.setBlockAndUpdate(bank, Blocks.FARMLAND.defaultBlockState())) return false;
                tiller.hurtAndBreak(1, level, null, item -> {});
                bag.setChanged();
                level.gameEvent(villager, GameEvent.BLOCK_CHANGE, bank);
                return true;
            });
        }
    }

    private void planSupplies() {
        List<ItemEntity> nearby = new ArrayList<>();
        level.getEntities(EntityTypeTest.forClass(ItemEntity.class), villager.getBoundingBox().inflate(4),
                drop -> drop.isAlive() && !drop.hasPickUpDelay(), nearby, 16);
        for (var drop : nearby) {
            var stack = drop.getItem();
            if (!(foodPoints(stack) > 0 || stack.is(ItemTags.WOOL) || stack.is(Items.LEATHER)
                    || stack.is(Items.IRON_INGOT))) continue;
            if (!bag.canAddItem(stack) || !villager.hasLineOfSight(drop)) continue;
            // getOwner() only resolves the thrower. Respect the separate reserved pickup UUID as well.
            CompoundTag tag = drop.saveWithoutId(new CompoundTag());
            if (tag.hasUUID("Owner") || tag.hasUUID("Thrower")) continue;
            offerAt("forage", drop.blockPosition(), () -> {
                var extra = bag.addItem(stack);
                int taken = stack.getCount() - extra.getCount();
                if (taken <= 0) return false;
                villager.take(drop, taken);
                if (extra.isEmpty()) drop.discard();
                else drop.setItem(extra);
                return true;
            });
            return;
        }
        for (var stack : bag.getItems()) {
            if (!stack.is(Items.SHEARS)) continue;
            for (var mob : survey.mobs) {
                if (mob instanceof Sheep sheep && sheep.readyForShearing()) {
                    offerAt("forage", sheep.blockPosition(), () -> {
                        sheep.shear(SoundSource.NEUTRAL);
                        sheep.gameEvent(GameEvent.SHEAR, villager);
                        stack.hurtAndBreak(1, level, null, item -> {});
                        bag.setChanged();
                        return true;
                    });
                    return;
                }
            }
        }
    }

    private boolean hasCrown(BlockPos pos) {
        for (int i = 1; i <= 8; i++) {
            BlockState next = level.getBlockState(pos.above(i));
            if (!Survey.LOGS.contains(next.getBlock())) {
                return next.getBlock() instanceof LeavesBlock && !next.getValue(LeavesBlock.PERSISTENT);
            }
        }
        return false;
    }

    private boolean safeToRemove(BlockPos pos) {
        if (level.getBlockState(pos).hasBlockEntity() || !level.getEntities(null, new AABB(pos.above())).isEmpty()) {
            return false;
        }
        for (Direction side : Direction.values()) {
            BlockPos adjacent = pos.relative(side);
            if (!survey.loaded(adjacent)) return false;
            BlockState state = level.getBlockState(adjacent);
            if (!state.getFluidState().isEmpty() || state.hasBlockEntity()) return false;
            if (side == Direction.UP && state.getBlock() instanceof FallingBlock) return false;
        }
        return true;
    }

    private boolean breakBlock(BlockPos pos, ItemStack tool) {
        BlockState state = level.getBlockState(pos);
        var loot = Block.getDrops(state, level, pos, null, villager, tool);
        if (!level.destroyBlock(pos, false, villager)) return false;
        if (!tool.isEmpty()) tool.hurtAndBreak(1, villager, EquipmentSlot.OFFHAND);
        collect(loot);
        return true;
    }

    private boolean harvest(BlockPos pos, BlockState before, BlockState after, Item seed) {
        var loot = Block.getDrops(before, level, pos, null, villager, ItemStack.EMPTY);
        if (seed != Items.AIR) {
            ItemStack sow = loot.stream().filter(s -> s.is(seed)).findFirst().orElse(ItemStack.EMPTY);
            if (sow.isEmpty()) return false;
            sow.shrink(1);
        }
        if (!level.setBlockAndUpdate(pos, after)) return false;
        level.gameEvent(villager, GameEvent.BLOCK_CHANGE, pos);
        collect(loot);
        return true;
    }

    private void collect(List<ItemStack> loot) {
        for (var stack : loot) {
            if (stack.isEmpty()) continue;
            var extra = bag.addItem(stack);
            if (!extra.isEmpty()) Block.popResource(level, villager.blockPosition(), extra);
        }
    }

    private void planConstruction() {
        BlockPos feet = villager.blockPosition();
        for (var stack : bag.getItems()) {
            if (level.dimensionType().bedWorks() && stack.getItem() instanceof BlockItem item
                    && item.getBlock() instanceof BedBlock bed && bed.getClass() == BedBlock.class) {
                for (Direction dir : Direction.Plane.HORIZONTAL) {
                    BlockPos foot = feet.relative(dir);
                    BlockPos head = foot.relative(dir);
                    if (grounded(foot) && grounded(head) && free(foot) && free(head)
                            && survey.visible(foot) && survey.visible(head)) {
                        choices.put("build", () -> placeBed(stack, bed, foot, dir));
                        return;
                    }
                }
            }
            if (stack.is(Items.CRAFTING_TABLE) && !survey.points.containsKey("table")) {
                for (Direction dir : Direction.Plane.HORIZONTAL) {
                    BlockPos base = feet.relative(dir);
                    if (grounded(base) && free(base) && survey.visible(base)) {
                        choices.put("build", () -> place(stack, List.of(base)));
                        return;
                    }
                }
            }
            if (shelter() == 0 && stack.getCount() >= 10 && stack.is(ItemTags.PLANKS)
                    && stack.getItem() instanceof BlockItem material && material.getBlock().getClass() == Block.class) {
                // Two posts and a six-block roof over the builder, open on three sides.
                for (Direction back : Direction.Plane.HORIZONTAL) {
                    List<BlockPos> frame = new ArrayList<>();
                    for (int x : new int[]{-1, 1}) {
                        BlockPos post = feet.relative(back).relative(back.getClockWise(), x);
                        frame.add(post);
                        frame.add(post.above());
                    }
                    if (!grounded(frame.get(0)) || !grounded(frame.get(2))) continue;
                    for (int x = -1; x <= 1; x++) {
                        BlockPos roof = feet.above(2).relative(back.getClockWise(), x);
                        frame.add(roof);
                        frame.add(roof.relative(back));
                    }
                    if (frame.stream().allMatch(cell -> free(cell) && survey.visible(cell))) {
                        choices.putIfAbsent("build", () -> place(stack, frame));
                        break;
                    }
                }
            }
        }
    }

    private boolean placeBed(ItemStack stack, BedBlock bed, BlockPos foot, Direction dir) {
        var state = bed.defaultBlockState().setValue(BedBlock.FACING, dir).setValue(BedBlock.PART, BedPart.FOOT);
        // BedItem delays neighbor updates until setPlacedBy has added the head and its home POI.
        if (!level.setBlock(foot, state, Block.UPDATE_CLIENTS | Block.UPDATE_IMMEDIATE | Block.UPDATE_KNOWN_SHAPE)) {
            return false;
        }
        bed.setPlacedBy(level, foot, state, villager, stack);
        stack.shrink(1);
        bag.setChanged();
        level.gameEvent(villager, GameEvent.BLOCK_PLACE, foot);
        return level.getBlockState(foot.relative(dir)).is(bed);
    }

    private boolean grounded(BlockPos pos) {
        BlockPos base = pos.below();
        return survey.loaded(base) && level.getBlockState(base).isFaceSturdy(level, base, Direction.UP);
    }

    private boolean free(BlockPos pos) {
        return survey.loaded(pos) && level.isEmptyBlock(pos) && level.getEntities(null, new AABB(pos)).isEmpty();
    }

    private boolean place(ItemStack stack, List<BlockPos> plan) {
        var state = ((BlockItem) stack.getItem()).getBlock().defaultBlockState();
        for (BlockPos pos : plan) {
            if (stack.isEmpty() || !free(pos) || !level.setBlockAndUpdate(pos, state)) return false;
            stack.shrink(1);
            bag.setChanged();
            level.gameEvent(villager, GameEvent.BLOCK_PLACE, pos);
        }
        return true;
    }

    private void planAnimals() {
        for (var mob : survey.mobs) {
            if (!(mob instanceof Animal animal) || animal.getAge() != 0 || !animal.canFallInLove()) continue;
            for (var stack : bag.getItems()) {
                if (!stack.isEmpty() && animal.isFood(stack)) {
                    offerAt("feed", animal.blockPosition(), () -> {
                        stack.shrink(1);
                        bag.setChanged();
                        animal.setInLove(null);
                        return true;
                    });
                    return;
                }
            }
        }
    }

    private void planExchange() {
        for (var mob : survey.mobs) {
            if (!(mob instanceof Villager other) || !Decision.eligible(other)) continue;
            SimpleContainer theirs = other.getInventory();
            if (villager.hasExcessFood() && other.wantsMoreFood()) {
                for (var gift : bag.getItems()) {
                    if (Villager.FOOD_POINTS.containsKey(gift.getItem()) && theirs.canAddItem(gift)) {
                        offerAt("breed", other.blockPosition(), () -> {
                            if (!theirs.addItem(gift.copyWithCount(1)).isEmpty()) return false;
                            gift.shrink(1);
                            bag.setChanged();
                            return true;
                        });
                        break;
                    }
                }
            }
            // Each participant offers a surplus unit that the recipient currently lacks.
            for (var ours : bag.getItems()) {
                if (!commodity(ours) || theirs.countItem(ours.getItem()) != 0 || !theirs.canAddItem(ours)) continue;
                for (var payment : theirs.getItems()) {
                    if (!commodity(payment) || bag.countItem(payment.getItem()) != 0 || !bag.canAddItem(payment)) continue;
                    offerAt("barter", other.blockPosition(), () -> {
                        bag.addItem(payment.copyWithCount(1));
                        theirs.addItem(ours.copyWithCount(1));
                        payment.shrink(1);
                        ours.shrink(1);
                        bag.setChanged();
                        theirs.setChanged();
                        return true;
                    });
                    break;
                }
            }
            if (available("breed") && available("barter")) break;
        }
    }

    private boolean commodity(ItemStack stack) {
        return stack.getCount() >= 3 && (foodPoints(stack) > 0 || stack.is(ItemTags.PLANKS)
                || stack.is(Items.WHEAT) || stack.is(Items.COBBLESTONE) || stack.is(Items.COAL));
    }
}

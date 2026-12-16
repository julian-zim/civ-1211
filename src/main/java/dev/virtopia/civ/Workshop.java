package dev.virtopia.civ;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.RecipeType;

import java.util.ArrayList;
import java.util.List;

/** Propose small grids. The server's recipes, including data-pack overrides, decide the actual output. */
final class Workshop {
    private Workshop() {}

    record Plan(int width, List<Item> grid) {
        boolean needsTable() {
            return width > 2 || grid.size() / width > 2;
        }

        boolean craft(ServerLevel level, SimpleContainer inventory) {
            SimpleContainer copy = new SimpleContainer(inventory.getContainerSize());
            for (int i = 0; i < copy.getContainerSize(); i++) copy.setItem(i, inventory.getItem(i).copy());

            List<ItemStack> slots = new ArrayList<>();
            for (Item item : grid) {
                if (item == Items.AIR) {
                    slots.add(ItemStack.EMPTY);
                } else {
                    ItemStack unit = copy.getItems().stream().filter(stack -> stack.is(item))
                            .findFirst().orElse(ItemStack.EMPTY).split(1);
                    if (unit.isEmpty()) return false;
                    slots.add(unit);
                }
            }
            var input = CraftingInput.of(width, grid.size() / width, slots);
            var match = level.getRecipeManager().getRecipeFor(RecipeType.CRAFTING, input, level);
            if (match.isEmpty()) return false;
            var recipe = match.get().value();
            ItemStack output = recipe.assemble(input, level.registryAccess());
            if (output.isEmpty() || !output.isItemEnabled(level.enabledFeatures()) || !copy.addItem(output).isEmpty()) {
                return false;
            }
            for (ItemStack remainder : recipe.getRemainingItems(input)) {
                if (!remainder.isEmpty() && !copy.addItem(remainder).isEmpty()) return false;
            }

            // Commit only if every ingredient, result and remainder fits.
            for (int i = 0; i < copy.getContainerSize(); i++) inventory.setItem(i, copy.getItem(i));
            return true;
        }
    }

    static Plan choose(Villager villager, boolean table, boolean irrigated) {
        var inv = villager.getInventory();
        if (table && inv.countItem(Items.WHEAT) >= 3) {
            return new Plan(3, List.of(Items.WHEAT, Items.WHEAT, Items.WHEAT));
        }
        if (inv.countItem(Items.IRON_INGOT) >= 2 && inv.countItem(Items.SHEARS) == 0) {
            return new Plan(2, List.of(Items.AIR, Items.IRON_INGOT, Items.IRON_INGOT, Items.AIR));
        }
        if (table && inv.countItem(Items.LEATHER) >= 4 && inv.countItem(Items.LEATHER_BOOTS) == 0
                && villager.getItemBySlot(EquipmentSlot.FEET).isEmpty()) {
            return new Plan(3, List.of(Items.LEATHER, Items.AIR, Items.LEATHER, Items.LEATHER, Items.AIR, Items.LEATHER));
        }
        Item wood = Items.AIR;
        Item log = Items.AIR;
        Item wool = Items.AIR;
        int planks = 0;
        for (var stack : inv.getItems()) {
            if (stack.is(ItemTags.PLANKS) && stack.getCount() > planks) {
                wood = stack.getItem();
                planks = stack.getCount();
            }
            if (stack.is(ItemTags.LOGS_THAT_BURN)) log = stack.getItem();
            if (stack.is(ItemTags.WOOL) && stack.getCount() >= 3) wool = stack.getItem();
        }
        if (table && wool != Items.AIR && planks >= 3) {
            return new Plan(3, List.of(wool, wool, wool, wood, wood, wood));
        }
        if (!table && inv.countItem(Items.CRAFTING_TABLE) == 0 && planks >= 4) {
            return new Plan(2, List.of(wood, wood, wood, wood));
        }

        boolean stone = inv.countItem(Items.COBBLESTONE) >= 3;
        boolean needTool = inv.countItem(Items.STONE_PICKAXE) == 0 && !villager.getOffhandItem().is(Items.STONE_PICKAXE)
                && (stone || inv.countItem(Items.WOODEN_PICKAXE) == 0 && !villager.getOffhandItem().is(ItemTags.PICKAXES));
        boolean needHoe = irrigated && inv.countItem(Items.WOODEN_HOE) == 0
                && (inv.countItem(Items.WHEAT_SEEDS) > 0 || inv.countItem(Items.BEETROOT_SEEDS) > 0
                || inv.countItem(Items.CARROT) > 0 || inv.countItem(Items.POTATO) > 0);
        if ((needTool || needHoe) && inv.countItem(Items.STICK) < 2 && planks >= 2) {
            return new Plan(1, List.of(wood, wood));
        }
        if (needHoe && table && inv.countItem(Items.STICK) >= 2 && planks >= 2) {
            return new Plan(2, List.of(wood, wood, Items.AIR, Items.STICK, Items.AIR, Items.STICK));
        }
        if (needTool && table && inv.countItem(Items.STICK) >= 2 && (stone || planks >= 3)) {
            Item head = stone ? Items.COBBLESTONE : wood;
            return new Plan(3, List.of(head, head, head, Items.AIR, Items.STICK, Items.AIR, Items.AIR, Items.STICK, Items.AIR));
        }
        if (log != Items.AIR) return new Plan(1, List.of(log));
        return null;
    }
}

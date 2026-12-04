package luowei.fortress_besieged.siege.goal;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Mob;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Vanilla-like per-tick mining progress for siege block breaks (no haste / water / airborne).
 */
public final class SiegeMining {
	private SiegeMining() {
	}

	public static float tickProgress(Mob mob, BlockState state, Level level, BlockPos pos) {
		return tickProgress(mob, state, level, pos, 30);
	}

	public static float tickProgress(
			Mob mob,
			BlockState state,
			Level level,
			BlockPos pos,
			int correctToolBaseTicks
	) {
		float hardness = state.getDestroySpeed(level, pos);
		if (hardness < 0.0F) {
			return 0.0F;
		}
		if (hardness == 0.0F) {
			return 1.0F;
		}
		ItemStack stack = mob.getMainHandItem();
		ItemStack effectiveTool = effectiveTool(stack, state);
		float speed = effectiveTool.getDestroySpeed(state);
		if (speed > 1.0F) {
			int n = EnchantmentHelper.getEnchantmentLevel(
					mob.registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.EFFICIENCY),
					mob);
			if (n > 0) {
				speed += n * n + 1;
			}
		}
		int correctBase = Math.max(1, correctToolBaseTicks);
		int denominator = effectiveTool.isCorrectToolForDrops(state)
				? correctBase
				: Math.max(100, correctBase);
		return speed / hardness / denominator;
	}

	private static ItemStack effectiveTool(ItemStack stack, BlockState state) {
		if (!stack.is(ItemTags.PICKAXES)) {
			return stack;
		}
		Item replacement = null;
		if (state.is(BlockTags.MINEABLE_WITH_AXE)) {
			replacement = matchingAxe(stack.getItem());
		} else if (state.is(BlockTags.MINEABLE_WITH_SHOVEL)) {
			replacement = matchingShovel(stack.getItem());
		}
		return replacement == null ? stack : new ItemStack(replacement);
	}

	private static Item matchingAxe(Item pickaxe) {
		if (pickaxe == Items.WOODEN_PICKAXE) {
			return Items.WOODEN_AXE;
		}
		if (pickaxe == Items.STONE_PICKAXE) {
			return Items.STONE_AXE;
		}
		if (pickaxe == Items.IRON_PICKAXE) {
			return Items.IRON_AXE;
		}
		if (pickaxe == Items.GOLDEN_PICKAXE) {
			return Items.GOLDEN_AXE;
		}
		if (pickaxe == Items.DIAMOND_PICKAXE) {
			return Items.DIAMOND_AXE;
		}
		if (pickaxe == Items.NETHERITE_PICKAXE) {
			return Items.NETHERITE_AXE;
		}
		return null;
	}

	private static Item matchingShovel(Item pickaxe) {
		if (pickaxe == Items.WOODEN_PICKAXE) {
			return Items.WOODEN_SHOVEL;
		}
		if (pickaxe == Items.STONE_PICKAXE) {
			return Items.STONE_SHOVEL;
		}
		if (pickaxe == Items.IRON_PICKAXE) {
			return Items.IRON_SHOVEL;
		}
		if (pickaxe == Items.GOLDEN_PICKAXE) {
			return Items.GOLDEN_SHOVEL;
		}
		if (pickaxe == Items.DIAMOND_PICKAXE) {
			return Items.DIAMOND_SHOVEL;
		}
		if (pickaxe == Items.NETHERITE_PICKAXE) {
			return Items.NETHERITE_SHOVEL;
		}
		return null;
	}

	public static int crackStage(float accumulated) {
		return Mth.clamp((int) (accumulated * 10.0F), 0, 9);
	}
}

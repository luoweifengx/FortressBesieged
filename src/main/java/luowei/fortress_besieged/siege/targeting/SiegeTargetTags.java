package luowei.fortress_besieged.siege.targeting;

import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.Block;

import luowei.fortress_besieged.FortressBesieged;

/** Data-pack extension points for target classes that cannot be inferred from vanilla types. */
public final class SiegeTargetTags {
	public static final TagKey<EntityType<?>> DEFENDERS = TagKey.create(
			Registries.ENTITY_TYPE, FortressBesieged.id("defenders"));
	public static final TagKey<Block> HIGH_VALUE_BLOCKS = TagKey.create(
			Registries.BLOCK, FortressBesieged.id("high_value_targets"));

	private SiegeTargetTags() {
	}
}
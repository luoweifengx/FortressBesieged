package luowei.fortress_besieged.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;

import luowei.fortress_besieged.siege.SiegeClusterManager;
import luowei.fortress_besieged.siege.goal.SiegeAiHelper;

@Mixin(LivingEntity.class)
public class SiegeFallDamageMixin {
	@ModifyVariable(method = "causeFallDamage", at = @At("HEAD"), argsOnly = true, ordinal = 0)
	private float fortressBesieged$reduceFallDistance(float fallDistance) {
		LivingEntity entity = (LivingEntity) (Object) this;
		if (!(entity instanceof Mob mob) || SiegeClusterManager.getClusterForMob(mob) == null) {
			return fallDistance;
		}
		float resistance = SiegeAiHelper.prefersConstruction(mob) ? 0.25F : 0.5F;
		return fallDistance * resistance;
	}
}

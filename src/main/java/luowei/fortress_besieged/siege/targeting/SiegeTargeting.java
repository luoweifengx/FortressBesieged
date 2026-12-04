package luowei.fortress_besieged.siege.targeting;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.animal.IronGolem;
import net.minecraft.world.entity.animal.SnowGolem;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.tags.ItemTags;

/**
 * 围城「敌对/可攻击」判定：对玩家友善的单位。
 *
 * <p>选用显式白名单 + 玩家归属宠物，避免把中立动物全部算进去：
 * Player、IronGolem、SnowGolem、Villager、已驯服且主人是玩家的 {@link OwnableEntity}
 *（含 Wolf）。{@link MobCategory#MONSTER} 永不视为友善目标。
 */
public final class SiegeTargeting {
	public static final int PRIORITY_DEFENDER = 0;
	public static final int PRIORITY_PLAYER = 1;
	public static final int PRIORITY_CIVILIAN = 2;

	private SiegeTargeting() {
	}

	public static boolean isPlayerFriendly(LivingEntity entity) {
		if (entity == null || !entity.isAlive()) {
			return false;
		}
		if (entity instanceof Player) {
			return true;
		}
		if (entity.getType().getCategory() == MobCategory.MONSTER) {
			return false;
		}
		if (entity instanceof IronGolem || entity instanceof SnowGolem || entity instanceof Villager) {
			return true;
		}
		if (entity instanceof Wolf wolf) {
			return wolf.isTame() && wolf.getOwner() instanceof Player;
		}
		if (entity instanceof OwnableEntity ownable) {
			return ownable.getOwner() instanceof Player;
		}
		return false;
	}

	/**
	 * 可作为围城/野外攻击目标：玩家阵营，且跳过创造、旁观。
	 */
	public static boolean isValidAttackTarget(LivingEntity entity) {
		if (!isPlayerFriendly(entity)) {
			return false;
		}
		if (entity instanceof Player player) {
			return !player.isSpectator() && !player.isCreative();
		}
		return true;
	}

	/** Lower values represent targets the siege should prefer before considering distance. */
	public static int priorityOf(LivingEntity entity) {
		if (!isValidAttackTarget(entity)) {
			return Integer.MAX_VALUE;
		}
		if (entity.getType().is(SiegeTargetTags.DEFENDERS)
				|| entity instanceof IronGolem || entity instanceof SnowGolem) {
			return PRIORITY_DEFENDER;
		}
		if (entity instanceof Wolf wolf && wolf.isTame() && wolf.getOwner() instanceof Player) {
			return PRIORITY_DEFENDER;
		}
		if (entity instanceof Player) {
			return PRIORITY_PLAYER;
		}
		return PRIORITY_CIVILIAN;
	}

	/**
	 * 围城「守卫」：铁傀儡，或手持剑/斧的村民（“职业为战士”）。不再依赖
	 * {@code defenders} 标签 / 雪傀儡 / 驯服狼（实际地图里几乎不会出现，会让大多数单位永远找不到守卫而改去挖块）。
	 */
	public static boolean isGuard(LivingEntity entity) {
		if (!isValidAttackTarget(entity)) {
			return false;
		}
		if (entity instanceof IronGolem) {
			return true;
		}
		if (entity instanceof Villager villager) {
			ItemStack mainHand = villager.getMainHandItem();
			return mainHand.is(ItemTags.SWORDS) || mainHand.is(ItemTags.AXES);
		}
		return false;
	}
}

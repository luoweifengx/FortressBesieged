package luowei.fortress_besieged.siege.goal;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.FloatGoal;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.GoalSelector;
import net.minecraft.world.entity.ai.goal.MeleeAttackGoal;
import net.minecraft.world.entity.ai.goal.RandomStrollGoal;
import net.minecraft.world.entity.ai.goal.WaterAvoidingRandomStrollGoal;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import net.minecraft.world.entity.monster.AbstractSkeleton;
import net.minecraft.world.entity.monster.Ghast;
import net.minecraft.world.entity.monster.Pillager;
import net.minecraft.world.entity.monster.Witch;
import net.minecraft.world.entity.monster.WitherSkeleton;
import net.minecraft.world.entity.monster.ZombifiedPiglin;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import luowei.fortress_besieged.FortressBesieged;
import luowei.fortress_besieged.mixin.MobGoalSelectorAccessor;
import luowei.fortress_besieged.siege.SiegeCluster;
import luowei.fortress_besieged.siege.SiegeClusterManager;
import luowei.fortress_besieged.siege.targeting.SiegeTargeting;

/**
 * 为集群怪物安装专用 Goal：卸掉原版索敌/近战，保留围城 Goal + 游荡。
 */
public final class SiegeAiHelper {
	/** 发光时长：尽可能长（近似无限）；解散时清除。 */
	private static final int GLOWING_DURATION_TICKS = MobEffectInstance.INFINITE_DURATION;
	private static final ResourceLocation WATER_SPEED_MODIFIER_ID =
			FortressBesieged.id("water_speed");
	private static final double WATER_SPEED_BONUS = 0.5D;

	private static final Map<UUID, List<SavedVanillaGoal>> VANILLA_BACKUPS = new HashMap<>();

	private record SavedVanillaGoal(boolean fromTargetSelector, int priority, Goal goal) {
	}

	private SiegeAiHelper() {
	}

	public static boolean prefersConstruction(Mob mob) {
		return mob != null && mob.getMainHandItem().is(ItemTags.PICKAXES);
	}

	public static boolean promoteToConstructionGuide(Mob mob) {
		if (mob == null || prefersConstruction(mob)) {
			return false;
		}
		ItemStack previous = mob.getMainHandItem();
		mob.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(matchingPickaxe(previous.getItem())));
		AttributeInstance maxHealth = mob.getAttribute(Attributes.MAX_HEALTH);
		if (maxHealth != null) {
			maxHealth.setBaseValue(maxHealth.getBaseValue() * 2.0D);
			mob.setHealth(mob.getMaxHealth());
		}
		return true;
	}

	private static Item matchingPickaxe(Item item) {
		if (item == Items.WOODEN_AXE || item == Items.WOODEN_SHOVEL) {
			return Items.WOODEN_PICKAXE;
		}
		if (item == Items.STONE_AXE || item == Items.STONE_SHOVEL) {
			return Items.STONE_PICKAXE;
		}
		if (item == Items.IRON_AXE || item == Items.IRON_SHOVEL) {
			return Items.IRON_PICKAXE;
		}
		if (item == Items.GOLDEN_AXE || item == Items.GOLDEN_SHOVEL) {
			return Items.GOLDEN_PICKAXE;
		}
		if (item == Items.DIAMOND_AXE || item == Items.DIAMOND_SHOVEL) {
			return Items.DIAMOND_PICKAXE;
		}
		if (item == Items.NETHERITE_AXE || item == Items.NETHERITE_SHOVEL) {
			return Items.NETHERITE_PICKAXE;
		}
		return Items.IRON_PICKAXE;
	}

	public static boolean hasSiegeGoals(Mob mob) {
		if (mob == null) {
			return false;
		}
		for (WrappedGoal wrapped : goals(mob).getAvailableGoals()) {
			if (isSiegeGoalInstance(wrapped.getGoal())) {
				return true;
			}
		}
		return false;
	}

	public static SiegeTravelGoal findTravelGoal(Mob mob) {
		if (mob == null) {
			return null;
		}
		for (WrappedGoal wrapped : goals(mob).getAvailableGoals()) {
			if (wrapped.getGoal() instanceof SiegeTravelGoal travelGoal) {
				return travelGoal;
			}
		}
		return null;
	}

	public static SiegeDestroyBlockGoal findDestroyGoal(Mob mob) {
		if (mob == null) {
			return null;
		}
		for (WrappedGoal wrapped : goals(mob).getAvailableGoals()) {
			if (wrapped.getGoal() instanceof SiegeDestroyBlockGoal destroyGoal) {
				return destroyGoal;
			}
		}
		return null;
	}

	public static SiegeAttackGoal findAttackGoal(Mob mob) {
		if (mob == null) {
			return null;
		}
		for (WrappedGoal wrapped : goals(mob).getAvailableGoals()) {
			if (wrapped.getGoal() instanceof SiegeAttackGoal attackGoal) {
				return attackGoal;
			}
		}
		return null;
	}

	public static SiegeGhastBombardGoal findGhastBombardGoal(Mob mob) {
		if (mob == null) {
			return null;
		}
		for (WrappedGoal wrapped : goals(mob).getAvailableGoals()) {
			if (wrapped.getGoal() instanceof SiegeGhastBombardGoal bombardGoal) {
				return bombardGoal;
			}
		}
		return null;
	}

	public static List<String> describeRunningGoals(Mob mob) {
		List<String> result = new ArrayList<>();
		if (mob == null) {
			return result;
		}
		for (WrappedGoal wrapped : goals(mob).getAvailableGoals()) {
			if (wrapped.isRunning()) {
				result.add(wrapped.getPriority() + ":" + wrapped.getGoal().getClass().getSimpleName());
			}
		}
		return result;
	}

	public static void install(Mob mob, SiegeCluster cluster) {
		ensureWaterFloat(mob);
		if (hasSiegeGoals(mob)) {
			if (mob instanceof Ghast ghast && !hasGhastBombard(mob)) {
				goals(mob).addGoal(1, new SiegeGhastBombardGoal(ghast, cluster));
			}
			applyGlowing(mob);
			SiegeClusterManager.bindMob(mob, cluster);
			angerZombifiedPiglin(mob);
			return;
		}
		GoalSelector goals = goals(mob);
		GoalSelector targets = targets(mob);
		backupAndStripVanillaCombat(mob, goals, targets);
		// 卸掉原有游荡后按固定优先级加回，避免与围城 Goal 抢优先级
		removeWanderGoals(goals);
		boolean ghast = isGhast(mob);
		goals.addGoal(1, new SiegeSquadFollowGoal(mob, cluster));
		if (ghast) {
			goals.addGoal(1, new SiegeGhastBombardGoal((Ghast) mob, cluster));
		} else {
			goals.addGoal(1, new SiegeDestroyBlockGoal(mob, cluster));
			goals.addGoal(3, new SiegeTravelGoal(mob, cluster));
		}
		goals.addGoal(2, new SiegeAttackGoal(mob, cluster));
		if (!ghast) {
			goals.addGoal(4, new SiegeIdleReturnGoal(mob, cluster));
		}
		goals.addGoal(5, new SiegeIdleDecideGoal(mob, cluster));
		if (mob instanceof PathfinderMob pathfinder) {
			goals.addGoal(7, new WaterAvoidingRandomStrollGoal(pathfinder, 1.0D));
		}
		mob.setTarget(null);
		applyGlowing(mob);
		SiegeClusterManager.bindMob(mob, cluster);
		angerZombifiedPiglin(mob);
		FortressBesieged.LOGGER.debug(
				"[siege] install goals+glowing on {} uuid={} cluster={}",
				mob.getType().getDescriptionId(),
				mob.getUUID(),
				cluster.getId());
	}

	/**
	 * Wilderness packs: chase player-side targets or wander. No DESTROY / ASSAULT /
	 * idle-dice-to-mine, no glowing, no cluster bind.
	 */
	public static void installWilderness(Mob mob) {
		if (mob == null) {
			return;
		}
		ensureWaterFloat(mob);
		if (hasWildernessGoals(mob) || hasSiegeGoals(mob)) {
			return;
		}
		GoalSelector goals = goals(mob);
		GoalSelector targets = targets(mob);
		backupAndStripVanillaCombat(mob, goals, targets);
		removeWanderGoals(goals);
		goals.addGoal(2, new WildernessChaseGoal(mob));
		if (mob instanceof PathfinderMob pathfinder) {
			goals.addGoal(7, new WaterAvoidingRandomStrollGoal(pathfinder, 1.0D));
		}
		mob.setTarget(null);
		angerZombifiedPiglin(mob);
	}

	private static boolean hasGhastBombard(Mob mob) {
		for (WrappedGoal wrapped : goals(mob).getAvailableGoals()) {
			if (wrapped.getGoal() instanceof SiegeGhastBombardGoal) {
				return true;
			}
		}
		return false;
	}

	public static boolean hasWildernessGoals(Mob mob) {
		if (mob == null) {
			return false;
		}
		for (WrappedGoal wrapped : goals(mob).getAvailableGoals()) {
			if (wrapped.getGoal() instanceof WildernessChaseGoal) {
				return true;
			}
		}
		return false;
	}

	public static void uninstall(Mob mob) {
		if (mob == null) {
			return;
		}
		goals(mob).removeAllGoals(SiegeAiHelper::isSiegeGoalInstance);
		restoreVanillaCombat(mob);
		clearGlowing(mob);
		SiegeClusterManager.unbindMob(mob);
	}

	/** 单位已死、无需恢复 Goal 时丢掉备份。 */
	public static void discardVanillaBackup(UUID mobId) {
		if (mobId != null) {
			VANILLA_BACKUPS.remove(mobId);
		}
	}

	public static void applyGlowing(Mob mob) {
		if (mob == null) {
			return;
		}
		mob.addEffect(new MobEffectInstance(MobEffects.GLOWING, GLOWING_DURATION_TICKS, 0, false, false));
	}

	public static void clearGlowing(Mob mob) {
		if (mob == null) {
			return;
		}
		mob.removeEffect(MobEffects.GLOWING);
	}

	private static GoalSelector goals(Mob mob) {
		return ((MobGoalSelectorAccessor) mob).fortressBesieged$getGoalSelector();
	}

	private static GoalSelector targets(Mob mob) {
		return ((MobGoalSelectorAccessor) mob).fortressBesieged$getTargetSelector();
	}

	private static void backupAndStripVanillaCombat(Mob mob, GoalSelector goals, GoalSelector targets) {
		List<SavedVanillaGoal> saved = new ArrayList<>();
		saved.addAll(takeGoals(targets, goal -> true, true));
		saved.addAll(takeGoals(goals, goal -> goal instanceof MeleeAttackGoal, false));
		VANILLA_BACKUPS.put(mob.getUUID(), saved);
	}

	private static void restoreVanillaCombat(Mob mob) {
		List<SavedVanillaGoal> saved = VANILLA_BACKUPS.remove(mob.getUUID());
		if (saved == null || saved.isEmpty()) {
			return;
		}
		GoalSelector goals = goals(mob);
		GoalSelector targets = targets(mob);
		for (SavedVanillaGoal entry : saved) {
			(entry.fromTargetSelector() ? targets : goals).addGoal(entry.priority(), entry.goal());
		}
	}

	private static List<SavedVanillaGoal> takeGoals(
			GoalSelector selector, Predicate<Goal> predicate, boolean fromTargetSelector) {
		List<SavedVanillaGoal> saved = new ArrayList<>();
		for (WrappedGoal wrapped : List.copyOf(selector.getAvailableGoals())) {
			Goal goal = wrapped.getGoal();
			if (predicate.test(goal)) {
				saved.add(new SavedVanillaGoal(fromTargetSelector, wrapped.getPriority(), goal));
			}
		}
		selector.removeAllGoals(predicate);
		return saved;
	}

	private static void removeWanderGoals(GoalSelector goals) {
		goals.removeAllGoals(goal -> goal instanceof RandomStrollGoal);
	}

	static boolean isGhast(Mob mob) {
		return mob instanceof Ghast;
	}

	/**
	 * 水里上浮：保留/补上原版 {@link FloatGoal}，并打开导航 {@code canFloat}。
	 * 恶魂走飞行，不加。
	 */
	static void ensureWaterFloat(Mob mob) {
		if (mob == null || isGhast(mob)) {
			return;
		}
		mob.getNavigation().setCanFloat(true);
		GoalSelector goals = goals(mob);
		for (WrappedGoal wrapped : goals.getAvailableGoals()) {
			if (wrapped.getGoal() instanceof FloatGoal) {
				return;
			}
		}
		goals.addGoal(0, new FloatGoal(mob));
	}

	/** 给水中单位临时提速；离水后移除，避免改变陆地速度。 */
	public static void tickWaterMovement(Mob mob) {
		if (mob == null || isGhast(mob)) {
			return;
		}
		AttributeInstance movementSpeed = mob.getAttribute(Attributes.MOVEMENT_SPEED);
		if (movementSpeed == null) {
			return;
		}
		if (mob.isInWater()) {
			movementSpeed.addOrUpdateTransientModifier(new AttributeModifier(
					WATER_SPEED_MODIFIER_ID,
					WATER_SPEED_BONUS,
					AttributeModifier.Operation.ADD_MULTIPLIED_BASE));
		} else {
			movementSpeed.removeModifier(WATER_SPEED_MODIFIER_ID);
		}
	}

	/** DESTROY 跟格时 MoveControl 会把怪往水底拽，需主动跳以浮到水面。 */
	static void tickWaterFloat(Mob mob) {
		if (mob == null || isGhast(mob) || !mob.isInWater()) {
			return;
		}
		if (mob.getFluidHeight(FluidTags.WATER) <= mob.getFluidJumpThreshold()) {
			return;
		}
		mob.getJumpControl().jump();
	}

	/**
	 * 持弓骷髅（含流浪者/沼骸，不含凋灵骷髅）：不抢 MOVE/LOOK，保留原版 {@code RangedBowAttackGoal}。
	 */
	static boolean isBowSkeleton(Mob mob) {
		return mob instanceof AbstractSkeleton
				&& !(mob instanceof WitherSkeleton)
				&& mob.isHolding(Items.BOW);
	}

	/** 持弩掠夺者：不抢 MOVE/LOOK，保留原版 {@code RangedCrossbowAttackGoal}。 */
	static boolean isCrossbowPillager(Mob mob) {
		return mob instanceof Pillager && mob.isHolding(Items.CROSSBOW);
	}

	/**
	 * 打人时不抢 MOVE/LOOK，射击交给原版 Goal：恶魂火球、持弓骷髅、持弩掠夺者、女巫投药。
	 * 恶魂打方块由 {@link SiegeGhastBombardGoal} 自己飞过去开火。凋灵骷髅继续近战。
	 */
	static boolean leaveVanillaRanged(Mob mob) {
		return isGhast(mob) || isBowSkeleton(mob) || isCrossbowPillager(mob) || mob instanceof Witch;
	}

	/**
	 * 本模组刷出的僵尸猪灵立刻进入持久仇恨，不必先挨打。
	 */
	public static void angerZombifiedPiglin(Mob mob) {
		if (!(mob instanceof ZombifiedPiglin piglin)) {
			return;
		}
		piglin.startPersistentAngerTimer();
		piglin.setRemainingPersistentAngerTime(Integer.MAX_VALUE);
	}

	private static boolean isSiegeGoalInstance(Goal goal) {
		return goal instanceof SiegeSquadFollowGoal
				|| goal instanceof SiegeDestroyBlockGoal
				|| goal instanceof SiegeGhastBombardGoal
				|| goal instanceof SiegeTravelGoal
				|| goal instanceof SiegeAttackGoal
				|| goal instanceof SiegeIdleReturnGoal
				|| goal instanceof SiegeIdleDecideGoal;
	}

	static EnumSet<Goal.Flag> moveLookFlags() {
		return EnumSet.of(Goal.Flag.MOVE, Goal.Flag.LOOK);
	}

	/** 通知该怪 DESTROY 执行队列：路上 BREAK pos 改成 WALK。 */
	public static boolean rewriteDestroyRouteBreakToWalk(Mob mob, BlockPos pos) {
		if (mob == null || pos == null) {
			return false;
		}
		for (WrappedGoal wrapped : goals(mob).getAvailableGoals()) {
			if (wrapped.getGoal() instanceof SiegeDestroyBlockGoal destroyGoal) {
				return destroyGoal.rewriteBreakToWalk(pos);
			}
		}
		return false;
	}
}

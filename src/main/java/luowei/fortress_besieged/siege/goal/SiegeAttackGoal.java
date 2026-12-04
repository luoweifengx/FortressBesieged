package luowei.fortress_besieged.siege.goal;

import java.util.UUID;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import luowei.fortress_besieged.FortressBesieged;
import luowei.fortress_besieged.siege.SiegeCluster;
import luowei.fortress_besieged.siege.SiegeClusterState;
import luowei.fortress_besieged.siege.SiegeClusterManager;
import luowei.fortress_besieged.siege.SiegeUnitMode;
import luowei.fortress_besieged.siege.SiegeUnitRecord;
import luowei.fortress_besieged.siege.path.SiegeCostPathfinder;
import luowei.fortress_besieged.siege.path.SiegePathCostConfig;
import luowei.fortress_besieged.siege.pbs.PbsTerritoryAdapter;

/**
 * ATTACK：近战用原版 navigation {@code moveTo} 追打；持弓骷髅、持弩掠夺者、女巫、恶魂只 {@code setTarget}，射击走原版 Goal。
 * 恶魂打方块不走这里，由 {@link SiegeGhastBombardGoal} 发射火焰弹。
 * 锁定仇恨（受击打断 / 地狱预警）不受 7×7 限制，直到绳长丢失后再接回原工作。
 *
 * <p>近战追击若被一面墙挡住（原版寻路找不到绕路、长时间贴墙不前）会就地挖穿挡路的那一格，
 * 而不是永远贴墙看着目标。
 */
public class SiegeAttackGoal extends Goal {
	/** 隔墙时比一般卡路更快进入破墙评估。 */
	private static final int BLOCKED_STUCK_TIMEOUT_TICKS = 8;
	private static final int STUCK_TIMEOUT_TICKS = 20;
	/** 只在近距离触发破墙评估，远距离优先绕行。 */
	private static final double BREACH_TRIGGER_RANGE = 12.0D;
	private static final double BREACH_TRIGGER_RANGE_SQ = BREACH_TRIGGER_RANGE * BREACH_TRIGGER_RANGE;
	private static final double MIN_PROGRESS_SQ = 0.0625D;
	private static final int NEAR_TARGET_EXPLORATION_TIMEOUT_TICKS = 20 * 10;
	private static final int ATTACK_LOCAL_ROUTE_SEARCH_MARGIN = 8;
	private static final double ATTACK_LOCAL_ROUTE_COST_LIMIT = 384.0D;
	private static final int ATTACK_LOCAL_ROUTE_RETRY_TICKS = 20;
	private static final int MISSING_TARGET_GRACE_TICKS = 20 * 30;
	private static final int LOST_TARGET_RETRY_TICKS = 20 * 15;
	private static final int GUIDE_RETALIATION_COOLDOWN_TICKS = 20 * 5;
	private static final int GUIDE_RETREAT_TICKS = 20 * 3;
	private static final double GUIDE_RETREAT_DISTANCE_SQ = 8.0D * 8.0D;

	private final Mob mob;
	private final SiegeCluster cluster;
	private final SiegeBreachExecutor attackRouteExecutor = new SiegeBreachExecutor();
	private LivingEntity target;
	private int attackCooldown;

	private BlockPos breachTarget;
	private float breachProgress;
	private int breachLastStage = -1;
	private int stuckTicks;
	private double lastDistanceSq = -1.0D;
	private int targetCostReviewCooldown;
	private BlockPos attackRouteTarget;
	private int attackRouteCooldown;
	private int navigationRepathCooldown;
	private long missingTargetSince = -1L;

	public SiegeAttackGoal(Mob mob, SiegeCluster cluster) {
		this.mob = mob;
		this.cluster = cluster;
		if (!SiegeAiHelper.leaveVanillaRanged(mob)) {
			this.setFlags(SiegeAiHelper.moveLookFlags());
		}
	}

	public BlockPos getDebugBreachTarget() {
		return breachTarget;
	}

	public BlockPos getDebugAttackRouteTarget() {
		return attackRouteTarget;
	}

	public int getDebugStuckTicks() {
		return stuckTicks;
	}

	@Override
	public boolean canUse() {
		if (cluster.isDisbanded()
				|| cluster.isPlacementYielding(mob)
				|| !(mob.level() instanceof ServerLevel serverLevel)) {
			return false;
		}
		SiegeUnitRecord record = cluster.getUnit(mob);
		if (record == null || record.getMode() != SiegeUnitMode.ATTACK) {
			return false;
		}
		long gameTime = serverLevel.getGameTime();
		boolean guideResponse = record.hasGuideRetaliationPending() || record.isGuideRetreating();
		if (!cluster.isSquadLeader(mob) && !guideResponse) {
			return false;
		}
		if (record.isGuideRetreating()) {
			Entity retreatTarget = serverLevel.getEntity(record.getGuideRetaliationTargetId());
			target = retreatTarget instanceof LivingEntity living ? living : target;
			missingTargetSince = -1L;
			return true;
		}
		SiegeCluster.ChaseTargetStatus targetStatus = cluster.getChaseTargetStatus(serverLevel, record);
		LivingEntity chase = cluster.resolveChaseTarget(serverLevel, record);
		if (chase == null) {
			if (targetStatus == SiegeCluster.ChaseTargetStatus.UNLOADED
					&& record.getCurrentChaseId() != null
					&& record.getLastChaseTargetPos() != null
					) {
				if (missingTargetSince < 0L) {
					missingTargetSince = gameTime;
				}
				if (gameTime - missingTargetSince <= MISSING_TARGET_GRACE_TICKS) {
					target = null;
					mob.setTarget(null);
					return true;
				}
			}
			if (record.hasLockedAggro()) {
				cluster.onLockedAggroLost(mob);
			} else {
				rememberLostTarget(record, targetStatus, serverLevel.getGameTime());
				returnToIdleAfterAssault(record);
			}
			return false;
		}
		missingTargetSince = -1L;
		target = chase;
		return true;
	}

	@Override
	public boolean canContinueToUse() {
		if (cluster.isPlacementYielding(mob)) {
			return false;
		}
		SiegeUnitRecord record = cluster.getUnit(mob);
		if (record != null && record.isGuideRetreating()) {
			return true;
		}
		if (target == null && missingTargetSince >= 0L && mob.level() instanceof ServerLevel serverLevel) {
			return serverLevel.getGameTime() - missingTargetSince <= MISSING_TARGET_GRACE_TICKS;
		}
		return canUse() && target != null && target.isAlive();
	}

	@Override
	public void start() {
		attackCooldown = 0;
		stuckTicks = 0;
		lastDistanceSq = -1.0D;
		targetCostReviewCooldown = 0;
		breachTarget = null;
		clearAttackRoute();
		attackRouteCooldown = 0;
		navigationRepathCooldown = 0;
		SiegeUnitRecord record = cluster.getUnit(mob);
		if (record != null && record.isGuideRetreating()) {
			mob.setTarget(null);
			return;
		}
		if (target != null) {
			mob.setTarget(target);
			if (!SiegeAiHelper.leaveVanillaRanged(mob)) {
				navigateToTarget();
			}
		}
	}

	@Override
	public void stop() {
		SiegeUnitRecord record = cluster.getUnit(mob);
		if (record != null && record.isGuideRetreating()) {
			record.finishGuideRetreat();
			record.returnToIdle();
		}
		mob.setTarget(null);
		if (!SiegeAiHelper.leaveVanillaRanged(mob)) {
			mob.getNavigation().stop();
			if (mob.level() instanceof ServerLevel serverLevel) {
				clearBreach(serverLevel);
				clearAttackRoute(serverLevel);
			} else {
				breachTarget = null;
				attackRouteExecutor.clear();
				attackRouteTarget = null;
			}
		}
		target = null;
	}

	@Override
	public void tick() {
		SiegeUnitRecord record = cluster.getUnit(mob);
		long gameTime = mob.level().getGameTime();
		if (record != null && record.isGuideRetreating()) {
			tickGuideRetreat(record, gameTime);
			return;
		}
		if (target == null) {
			if (mob.level() instanceof ServerLevel serverLevel) {
				LivingEntity resolved = cluster.resolveChaseTarget(
						serverLevel,
						cluster.getUnit(mob));
				if (resolved != null) {
					target = resolved;
					missingTargetSince = -1L;
					mob.setTarget(target);
					return;
				}
			}
			mob.setTarget(null);
			mob.getNavigation().stop();
			return;
		}
		if (navigationRepathCooldown > 0) {
			navigationRepathCooldown--;
		}
		if (targetCostReviewCooldown-- <= 0) {
			targetCostReviewCooldown = 40;
			if (record != null && SiegeTargetDecision.tryReplaceWithLowerCostTarget(mob, cluster, record)) {
				target = null;
				mob.setTarget(null);
				return;
			}
		}
		boolean locked = record != null && record.hasLockedAggro();
		if (!locked && !cluster.isInChaseZone(target)) {
			if (record != null) {
				rememberLostTarget(
						record,
						SiegeCluster.ChaseTargetStatus.OUTSIDE_CHASE_ZONE,
						mob.level().getGameTime());
				returnToIdleAfterAssault(record);
			}
			return;
		}
		if (locked && !cluster.isWithinAggroLeash(mob, target)) {
			cluster.onLockedAggroLost(mob);
			return;
		}
		mob.setTarget(target);
		if (SiegeAiHelper.leaveVanillaRanged(mob)) {
			return;
		}
		mob.getLookControl().setLookAt(target, 30.0F, 30.0F);
		if (attackRouteTarget != null) {
			if (!attackRouteTarget.equals(target.blockPosition())) {
				clearAttackRoute();
			} else {
				SiegeBreachExecutor.Status routeStatus = attackRouteExecutor.tick(
						mob, cluster, attackRouteTarget);
				if (routeStatus == SiegeBreachExecutor.Status.RUNNING) {
					return;
				}
				clearAttackRoute();
				if (routeStatus == SiegeBreachExecutor.Status.FINISHED) {
					stuckTicks = 0;
					lastDistanceSq = -1.0D;
					return;
				}
				if (routeStatus == SiegeBreachExecutor.Status.STUCK
						&& mob.level() instanceof ServerLevel serverLevel
						&& attackRouteExecutor.replaceCurrentWalkWithBreak(serverLevel, mob) != null) {
					return;
				}
				stuckTicks = Math.max(stuckTicks, BLOCKED_STUCK_TIMEOUT_TICKS);
			}
		}
		if (breachTarget != null) {
			tickBreach();
			return;
		}
		double reach = mob.getBbWidth() * 2.0F * mob.getBbWidth() * 2.0F + target.getBbWidth();
		if (!mob.hasLineOfSight(target)) {
			double blockedDistanceSq = mob.distanceToSqr(target);
			updateStuckTracking(blockedDistanceSq);
			boolean closeEnoughToBreach = blockedDistanceSq <= reach + 1.0D;
			boolean blockedNavigation = mob.getNavigation().isDone();
			if (blockedDistanceSq <= BREACH_TRIGGER_RANGE_SQ
					&& stuckTicks >= BLOCKED_STUCK_TIMEOUT_TICKS
					&& tryStartLocalAttackRoute()) {
				return;
			}
			if (blockedDistanceSq <= BREACH_TRIGGER_RANGE_SQ
					&& (closeEnoughToBreach || blockedNavigation || stuckTicks >= BLOCKED_STUCK_TIMEOUT_TICKS)
					&& tryStartBreach()) {
				return;
			}
			if (blockedDistanceSq <= BREACH_TRIGGER_RANGE_SQ
					&& stuckTicks >= NEAR_TARGET_EXPLORATION_TIMEOUT_TICKS
					&& cluster.requestRecoveryWander(mob)) {
				return;
			}
			if (blockedDistanceSq > BREACH_TRIGGER_RANGE_SQ
					&& stuckTicks >= BLOCKED_STUCK_TIMEOUT_TICKS) {
				replanAttackRoute();
				return;
			}
			navigateToTarget();
			return;
		}
		double distSq = mob.distanceToSqr(target);
		if (distSq > reach) {
			updateStuckTracking(distSq);
			if (stuckTicks >= STUCK_TIMEOUT_TICKS && distSq <= BREACH_TRIGGER_RANGE_SQ && tryStartBreach()) {
				return;
			}
			if (distSq <= BREACH_TRIGGER_RANGE_SQ
					&& stuckTicks >= NEAR_TARGET_EXPLORATION_TIMEOUT_TICKS
					&& cluster.requestRecoveryWander(mob)) {
				return;
			}
			navigateToTarget();
		} else {
			stuckTicks = 0;
			lastDistanceSq = -1.0D;
			mob.getNavigation().stop();
			if (--attackCooldown <= 0) {
				attackCooldown = 20;
				mob.doHurtTarget(getServerLevel(), target);
				if (isGuideRetaliation(record, target)) {
					finishGuideRetaliation(record, target);
				} else if (SiegeAiHelper.prefersConstruction(mob)) {
					finishConstructionAttack(record, target, gameTime);
				}
			}
		}
	}

	private boolean isGuideRetaliation(SiegeUnitRecord record, LivingEntity target) {
		return record != null
				&& record.hasGuideRetaliationPending()
				&& target != null
				&& target.getUUID().equals(record.getGuideRetaliationTargetId());
	}

	private void finishGuideRetaliation(SiegeUnitRecord record, LivingEntity retaliatedTarget) {
		record.consumeGuideRetaliation();
		record.suppressChaseTarget(
				retaliatedTarget.getUUID(),
				mob.level().getGameTime() + GUIDE_RETALIATION_COOLDOWN_TICKS);
		record.beginGuideRetreat(
				retaliatedTarget,
				mob.level().getGameTime() + GUIDE_RETREAT_TICKS);
		SiegeClusterManager.clearPlayerAggro(mob);
		mob.setTarget(null);
		clearAttackRoute();
		breachTarget = null;
		target = retaliatedTarget;
	}

	private void finishConstructionAttack(
			SiegeUnitRecord record,
			LivingEntity attackedTarget,
			long gameTime
	) {
		if (record == null || attackedTarget == null) {
			return;
		}
		record.suppressChaseTarget(
				attackedTarget.getUUID(),
				gameTime + GUIDE_RETALIATION_COOLDOWN_TICKS);
		record.returnToIdle();
		SiegeClusterManager.clearPlayerAggro(mob);
		mob.setTarget(null);
		clearAttackRoute();
		breachTarget = null;
		target = null;
	}

	private void tickGuideRetreat(SiegeUnitRecord record, long gameTime) {
		LivingEntity threat = target;
		if (!(threat != null && threat.isAlive()) && mob.level() instanceof ServerLevel serverLevel) {
			Entity resolved = serverLevel.getEntity(record.getGuideRetaliationTargetId());
			threat = resolved instanceof LivingEntity living ? living : null;
		}
		Vec3 threatPosition = threat == null ? mob.position() : threat.position();
		if (gameTime >= record.getGuideRetreatUntilTick()
				|| (threat != null && mob.distanceToSqr(threat) >= GUIDE_RETREAT_DISTANCE_SQ)) {
			record.finishGuideRetreat();
			record.returnToIdle();
			target = null;
			mob.setTarget(null);
			clearAttackRoute();
			if (mob.level() instanceof ServerLevel serverLevel) {
				clearBreach(serverLevel);
			}
			return;
		}
		mob.setTarget(null);
		mob.getNavigation().stop();
		Vec3 away = mob.position().subtract(threatPosition);
		away = new Vec3(away.x, 0.0D, away.z);
		if (away.lengthSqr() < 1.0E-6D) {
			away = mob.getLookAngle().multiply(-1.0D, 0.0D, -1.0D);
		}
		if (away.lengthSqr() > 1.0E-6D) {
			away = away.normalize().scale(6.0D);
			mob.getMoveControl().setWantedPosition(
					mob.getX() + away.x,
					mob.getY(),
					mob.getZ() + away.z,
					1.25D);
		}
		if (mob.isInWater()) {
			SiegeAiHelper.tickWaterFloat(mob);
		}
	}

	private void replanAttackRoute() {
		missingTargetSince = -1L;
		SiegeUnitRecord record = cluster.getUnit(mob);
		if (record == null || record.getMode() != SiegeUnitMode.ATTACK) {
			return;
		}
		record.assignTravelToAttack(target);
		mob.setTarget(null);
		mob.getNavigation().stop();
	}

	private void navigateToTarget() {
		if (target == null || (navigationRepathCooldown > 0 && !mob.getNavigation().isDone())) {
			return;
		}
		Vec3 destination = cluster.separateMovementTarget(mob, target.position());
		mob.getNavigation().moveTo(destination.x, destination.y, destination.z, 1.1D);
		navigationRepathCooldown = 10;
	}

	private void returnToIdleAfterAssault(SiegeUnitRecord record) {
		record.returnToIdle();
		if (cluster.getState() == SiegeClusterState.ASSAULT) {
			record.startExploring(mob.level().getGameTime(), SiegeUnitRecord.EXPLORATION_LEASE_TICKS);
		}
	}

	private void rememberLostTarget(
			SiegeUnitRecord record,
			SiegeCluster.ChaseTargetStatus status,
			long gameTime
	) {
		UUID targetId = record.getCurrentChaseId();
		if (targetId == null) {
			return;
		}
		long retryAfter = gameTime + LOST_TARGET_RETRY_TICKS;
		record.suppressChaseTarget(targetId, retryAfter);
		FortressBesieged.LOGGER.debug(
				"[siege target] lost mob={} target={} reason={} retryAfter={}",
				mob.getUUID(),
				targetId,
				status,
				retryAfter);
	}

	private void updateStuckTracking(double distSq) {
		if (lastDistanceSq >= 0.0D && distSq >= lastDistanceSq - MIN_PROGRESS_SQ) {
			stuckTicks++;
		} else {
			stuckTicks = 0;
		}
		lastDistanceSq = distSq;
	}

	/** 当前位置到目标之间视线被挡（隔墙）时，开挖挡路的那一格。 */
	private boolean tryStartBreach() {
		if (!(mob.level() instanceof ServerLevel serverLevel)) {
			return false;
		}
		BlockPos wall = findBreachBlock(serverLevel);
		if (wall == null) {
			return false;
		}
		breachTarget = wall;
		breachProgress = 0.0F;
		breachLastStage = -1;
		mob.getNavigation().stop();
		return true;
	}

	private boolean tryStartLocalAttackRoute() {
		if (attackRouteCooldown > 0) {
			attackRouteCooldown--;
			return false;
		}
		attackRouteCooldown = ATTACK_LOCAL_ROUTE_RETRY_TICKS;
		if (target == null) {
			return false;
		}
		BlockPos targetPosition = target.blockPosition().immutable();
		SiegeCostPathfinder.Result route = SiegeCostPathfinder.findNearbyWalkOnly(
				mob, targetPosition, ATTACK_LOCAL_ROUTE_SEARCH_MARGIN);
		if (route == null || route.actions.isEmpty() || route.cost > ATTACK_LOCAL_ROUTE_COST_LIMIT) {
			route = SiegeCostPathfinder.findNearby(
					mob,
					targetPosition,
					ATTACK_LOCAL_ROUTE_SEARCH_MARGIN,
					SiegeAiHelper.prefersConstruction(mob));
		}
		if (route == null || route.actions.isEmpty() || route.cost > ATTACK_LOCAL_ROUTE_COST_LIMIT) {
			return false;
		}
		attackRouteExecutor.setActions(route.actions);
		attackRouteTarget = targetPosition;
		mob.getNavigation().stop();
		return true;
	}

	private BlockPos findBreachBlock(ServerLevel level) {
		Vec3 from = mob.getEyePosition();
		Vec3 to = target.getEyePosition();
		BlockHitResult hit = level.clip(new ClipContext(
				from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mob));
		if (hit.getType() != HitResult.Type.BLOCK) {
			return null;
		}
		BlockPos pos = hit.getBlockPos();
		BlockState state = level.getBlockState(pos);
		if (state.isAir() || state.getDestroySpeed(level, pos) < 0.0F) {
			return null;
		}
		return pos.immutable();
	}

	private void tickBreach() {
		if (!(mob.level() instanceof ServerLevel serverLevel)) {
			return;
		}
		BlockState state = serverLevel.getBlockState(breachTarget);
		if (state.isAir() || state.getDestroySpeed(serverLevel, breachTarget) < 0.0F) {
			clearBreach(serverLevel);
			return;
		}
		mob.getLookControl().setLookAt(Vec3.atCenterOf(breachTarget));
		breachProgress += SiegeMining.tickProgress(
				mob, state, serverLevel, breachTarget, SiegePathCostConfig.get().breakTickBase);
		int stage = SiegeMining.crackStage(breachProgress);
		if (stage != breachLastStage) {
			breachLastStage = stage;
			serverLevel.destroyBlockProgress(mob.getId(), breachTarget, stage);
		}
		if (breachProgress < 1.0F) {
			return;
		}
		BlockPos broken = breachTarget;
		boolean playerPlaced = PbsTerritoryAdapter.isPlayerPlacedBlock(serverLevel, broken);
		boolean destroyed = serverLevel.destroyBlock(broken, false, mob);
		boolean gone = serverLevel.getBlockState(broken).isAir();
		serverLevel.destroyBlockProgress(mob.getId(), broken, -1);
		if ((destroyed || gone) && playerPlaced) {
			PbsTerritoryAdapter.notifyBlockRemoved(serverLevel, broken);
		}
		clearBreach(serverLevel);
	}

	private void clearBreach(ServerLevel level) {
		if (breachTarget != null) {
			level.destroyBlockProgress(mob.getId(), breachTarget, -1);
		}
		breachTarget = null;
		breachProgress = 0.0F;
		breachLastStage = -1;
		stuckTicks = 0;
		lastDistanceSq = -1.0D;
	}

	private void clearAttackRoute() {
		attackRouteExecutor.clear();
		attackRouteTarget = null;
	}

	private void clearAttackRoute(ServerLevel level) {
		attackRouteExecutor.clearCrack(level, mob);
		clearAttackRoute();
	}

	private ServerLevel getServerLevel() {
		return (ServerLevel) mob.level();
	}
}


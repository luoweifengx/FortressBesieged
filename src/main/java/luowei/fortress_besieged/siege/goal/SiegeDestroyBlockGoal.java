package luowei.fortress_besieged.siege.goal;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import luowei.fortress_besieged.FortressBesieged;
import luowei.fortress_besieged.siege.SiegeCluster;
import luowei.fortress_besieged.siege.SiegeUnitMode;
import luowei.fortress_besieged.siege.SiegeUnitRecord;
import luowei.fortress_besieged.siege.path.SiegeCostPathfinder;
import luowei.fortress_besieged.siege.path.SiegePathCostConfig;
import luowei.fortress_besieged.siege.path.SiegeRouteCache;
import luowei.fortress_besieged.siege.pbs.PbsTerritoryAdapter;

/**
 * DESTROY：一次规划产出完整接近队列（盒外贪心 + 盒内 A*），MoveControl 跟格执行；够近后敲击。
 * 规划失败 / WALK 超时先短暂重试；连续失败后释放目标，避免单位长期卡在同一方块。
 */
public class SiegeDestroyBlockGoal extends Goal {
	private static final int ROUTE_PLAN_SPREAD_TICKS = 4;
	private static final int PATH_CACHE_TICKS = 20;
	private static final int PATH_FAILURES_TO_REASSIGN = 2;
	private static final int PATH_FAILURES_TO_EXPLORE = PATH_FAILURES_TO_REASSIGN;
	private static final double NEAR_TARGET_EXPLORATION_RANGE = 32.0D;
	private static final double NEAR_TARGET_EXPLORATION_RANGE_SQ =
			NEAR_TARGET_EXPLORATION_RANGE * NEAR_TARGET_EXPLORATION_RANGE;
	private final Mob mob;
	private final SiegeCluster cluster;
	private final SiegeBreachExecutor executor = new SiegeBreachExecutor();

	private BlockPos targetPos;
	private BlockPos plannedAssigned;
	private float breakProgress;
	private int lastProgress = -1;
	private int replanCooldown;
	private int consecutiveFailureCount;
	private String debugAlgorithm = "NONE";

	public SiegeDestroyBlockGoal(Mob mob, SiegeCluster cluster) {
		this.mob = mob;
		this.cluster = cluster;
		this.setFlags(SiegeAiHelper.moveLookFlags());
	}

	public String getDebugAlgorithm() {
		return debugAlgorithm;
	}

	public String getDebugAction() {
		BreachAction action = executor.getCurrentAction();
		return action == null ? "NONE" : action.type().name();
	}

	public float getDebugBreakProgress() {
		return executor.getBreakProgress();
	}

	public BlockPos getDebugMiningBlock() {
		return executor.getNextActionTarget(BreachAction.Type.BREAK);
	}

	public BlockPos getDebugPlaceBlock() {
		return executor.getNextActionTarget(BreachAction.Type.PLACE);
	}

	public BlockPos getDebugWalkBlock() {
		return executor.getNextActionTarget(BreachAction.Type.WALK);
	}

	public BlockPos getDebugAssignedBlock() {
		return targetPos;
	}

	/**
	 * 路上某格已被挖掉：队列里对应 BREAK 改成 WALK，不重搜整段。
	 *
	 * @return 是否改写了至少一步
	 */
	boolean rewriteBreakToWalk(BlockPos pos) {
		if (pos == null) {
			return false;
		}
		ServerLevel serverLevel = mob.level() instanceof ServerLevel sl ? sl : null;
		boolean changed = executor.rewriteBreakToWalk(serverLevel, mob, pos);
		if (changed) {
			FortressBesieged.LOGGER.debug(
					"[siege destroy] rewrite BREAK->WALK pos={} mob={} uuid={}",
					pos,
					mob.getType().getDescriptionId(),
					mob.getUUID());
		}
		return changed;
	}

	@Override
	public boolean requiresUpdateEveryTick() {
		return true;
	}

	@Override
	public boolean canUse() {
		if (cluster.isDisbanded()
				|| cluster.isPlacementYielding(mob)
				|| !(mob.level() instanceof ServerLevel serverLevel)) {
			return false;
		}
		SiegeUnitRecord record = cluster.getUnit(mob);
		if (record == null || !cluster.isSquadLeader(mob) || record.getMode() != SiegeUnitMode.DESTROY) {
			return false;
		}
		long gameTime = serverLevel.getGameTime();
		long deadline = record.getMiningDeadlineTick();
		if (deadline <= 0L) {
			deadline = gameTime + SiegeTargetDecision.MINE_SESSION_TICKS;
			record.setMiningDeadlineTick(deadline);
		}
		if (gameTime >= deadline) {
			// 限时挖掘到点：回 IDLE，但本次袭击不再立即接下一块。
			record.endTimedMiningSession();
			return false;
		}
		BlockPos pos = record.getTrackedBlock();
		if (pos == null || !PbsTerritoryAdapter.isPlayerPlacedBlock((ServerLevel) mob.level(), pos)) {
			record.returnToIdle();
			return false;
		}
		BlockState state = mob.level().getBlockState(pos);
		if (state.isAir()) {
			record.returnToIdle();
			return false;
		}
		mob.setTarget(null);
		targetPos = pos;
		return true;
	}

	@Override
	public boolean canContinueToUse() {
		if (cluster.isPlacementYielding(mob)) {
			return false;
		}
		return canUse();
	}

	@Override
	public void start() {
		debugAlgorithm = "PLANNING";
		mob.setTarget(null);
		resetBreakProgress();
		replanCooldown = 0;
		consecutiveFailureCount = 0;
		FortressBesieged.LOGGER.debug(
				"[siege destroy] start mob={} uuid={} target={} state={}",
				mob.getType().getDescriptionId(),
				mob.getUUID(),
				targetPos,
				targetPos == null ? null : mob.level().getBlockState(targetPos));
		tryPlan(false);
	}

	@Override
	public void stop() {
		if (mob.level() instanceof ServerLevel serverLevel) {
			if (targetPos != null) {
				serverLevel.destroyBlockProgress(mob.getId(), targetPos, -1);
			}
			executor.clearCrack(serverLevel, mob);
		}
		executor.clear();
		mob.getNavigation().stop();
		resetBreakProgress();
		targetPos = null;
		plannedAssigned = null;
		replanCooldown = 0;
		consecutiveFailureCount = 0;
		debugAlgorithm = "NONE";
	}

	@Override
	public void tick() {
		if (targetPos == null || !(mob.level() instanceof ServerLevel serverLevel)) {
			return;
		}
		mob.setTarget(null);
		SiegePathCostConfig cfg = SiegePathCostConfig.get();

		if (plannedAssigned == null || !plannedAssigned.equals(targetPos)) {
			consecutiveFailureCount = 0;
			resetBreakProgress();
			executor.clearCrack(serverLevel, mob);
			executor.clear();
			replanCooldown = 0;
			if (!tryPlan(false)) {
				return;
			}
		}

		mob.getLookControl().setLookAt(Vec3.atCenterOf(targetPos));
		// 先进入挖掘盒（脚格 / blockPosition 任一），再敲 assigned
		if (isInReach(cfg)) {
			tickBreakAssigned(serverLevel);
			return;
		}

		if (replanCooldown > 0) {
			replanCooldown--;
			if (executor.isFinished() && replanCooldown == 0) {
				tryPlan(false);
			}
			return;
		}

		SiegeBreachExecutor.Status status = executor.tick(mob, cluster, targetPos);
		switch (status) {
			case RUNNING -> {
			}
			case FINISHED -> {
				if (isInReach(cfg)) {
					tickBreakAssigned(serverLevel);
					return;
				}
				// 完整队列走完仍够不着：立即再规划（理想一次规划已到挖掘盒；无 replanInterval 惩罚）
				executor.clear();
				tryPlan(false);
			}
			case STUCK -> {
				if (executor.replaceCurrentWalkWithBreak(serverLevel, mob) == null) {
					onPlanOrExecFailure(serverLevel, "WALK_TIMEOUT");
				}
			}
			case FAILED -> onPlanOrExecFailure(serverLevel, status.name());
		}
	}

	private void tickBreakAssigned(ServerLevel serverLevel) {
		executor.clearCrack(serverLevel, mob);
		executor.clear();
		mob.getNavigation().stop();
		BlockState state = serverLevel.getBlockState(targetPos);
		if (state.getDestroySpeed(serverLevel, targetPos) < 0.0F) {
			serverLevel.destroyBlockProgress(mob.getId(), targetPos, -1);
			resetBreakProgress();
			onPlanOrExecFailure(serverLevel, "FAILED");
			return;
		}
		breakProgress += SiegeMining.tickProgress(
				mob, state, serverLevel, targetPos, SiegePathCostConfig.get().assignedBreakTicks);
		int progress = SiegeMining.crackStage(breakProgress);
		if (progress != lastProgress) {
			lastProgress = progress;
			serverLevel.destroyBlockProgress(mob.getId(), targetPos, progress);
		}
		if (breakProgress < 1.0F) {
			return;
		}
		BlockPos broken = targetPos;
		BlockState before = serverLevel.getBlockState(broken);
		boolean destroyed = serverLevel.destroyBlock(broken, false, mob);
		BlockState after = serverLevel.getBlockState(broken);
		boolean gone = after.isAir();
		FortressBesieged.LOGGER.debug(
				"[siege destroy] destroyBlock mob={} uuid={} pos={} before={} destroyBlockReturned={} after={} gone={}",
				mob.getType().getDescriptionId(),
				mob.getUUID(),
				broken,
				before,
				destroyed,
				after,
				gone);
		if (destroyed || gone) {
			PbsTerritoryAdapter.notifyBlockRemoved(serverLevel, broken);
			cluster.onTrackedBlockDestroyed(broken, mob);
			cluster.onRouteBlockRemoved(broken);
		} else {
			FortressBesieged.LOGGER.warn(
					"[siege destroy] destroy failed / block still present at {} after destroyBlock",
					broken);
		}
		serverLevel.destroyBlockProgress(mob.getId(), broken, -1);
		resetBreakProgress();
	}

	/**
	 * @param afterFailure 若为失败重试，使用更长冷却；成功规划则清冷却并装载队列
	 */
	private boolean tryPlan(boolean afterFailure) {
		plannedAssigned = targetPos;
		if (targetPos == null) {
			return false;
		}
		SiegePathCostConfig cfg = SiegePathCostConfig.get();
		if (isInReach(cfg)) {
			debugAlgorithm = "IN_REACH";
			executor.clear();
			replanCooldown = 0;
			return true;
		}
		if (!cluster.tryClaimRoutePlan(mob.getUUID(), mob.level().getGameTime(), ROUTE_PLAN_SPREAD_TICKS)) {
			replanCooldown = Math.max(replanCooldown, 1);
			return true;
		}
		boolean inBox = SiegeCostPathfinder.inLocalBox(mob.blockPosition(), targetPos, cfg);
		SiegeCostPathfinder.Result result = findCachedRoute(targetPos, inBox);
		SiegeUnitRecord record = cluster.getUnit(mob);
		if (result != null
				&& result.cost > SiegeTargetDecision.TARGET_LOCAL_COST_THRESHOLD
				&& record != null
				&& SiegeTargetDecision.tryReplaceWithLowerCostTarget(mob, cluster, record)) {
			targetPos = null;
			plannedAssigned = null;
			return false;
		}
		if (result == null) {
			if (record != null && SiegeTargetDecision.tryReplaceWithLowerCostTarget(mob, cluster, record)) {
				targetPos = null;
				plannedAssigned = null;
				return false;
			}
			onPlanOrExecFailure(
					mob.level() instanceof ServerLevel sl ? sl : null,
					afterFailure ? "RETRY_FAIL" : "PLAN_FAIL");
			return false;
		}
		if (mob.level() instanceof ServerLevel serverLevel) {
			executor.clearCrack(serverLevel, mob);
		}
		executor.setActions(result.actions);
		debugAlgorithm = "DESTROY_" + result.mode;
		replanCooldown = 0;
		logPlanOk(result.mode, result);
		return true;
	}

	private SiegeCostPathfinder.Result findCachedRoute(BlockPos target, boolean inBox) {
		long gameTime = mob.level().getGameTime();
		SiegeRouteCache cache = cluster.getRouteCache();
		boolean preferConstruction = SiegeAiHelper.prefersConstruction(mob);
		if (!preferConstruction) {
			SiegeRouteCache.Lookup cached = cache.get(mob.blockPosition(), target, gameTime, PATH_CACHE_TICKS);
			if (cached.present()) {
				return cached.result();
			}
		}
		SiegeCostPathfinder.Result result = inBox
				? SiegeCostPathfinder.findAstar(mob, target, preferConstruction)
				: SiegeCostPathfinder.findGreedyThenAstar(mob, target, preferConstruction);
		if (!preferConstruction) {
			cache.put(mob.blockPosition(), target, gameTime, result);
		}
		return result;
	}

	private void logPlanOk(String mode, SiegeCostPathfinder.Result result) {
		FortressBesieged.LOGGER.debug(
				"[siege destroy] plan ok mode={} mob={} uuid={} target={} actions={} cost={} expanded={}",
				mode,
				mob.getType().getDescriptionId(),
				mob.getUUID(),
				targetPos,
				result.actions.size(),
				result.cost,
				result.expanded);
	}

	private void onPlanOrExecFailure(ServerLevel serverLevel, String reason) {
		SiegePathCostConfig cfg = SiegePathCostConfig.get();
		BlockPos failedStart = mob.blockPosition();
		BlockPos failedTarget = targetPos;
		if (serverLevel != null) {
			if (failedTarget != null) {
				serverLevel.destroyBlockProgress(mob.getId(), failedTarget, -1);
			}
			executor.clearCrack(serverLevel, mob);
		}
		cluster.getRouteCache().invalidate(failedStart, failedTarget);
		executor.clear();
		mob.getNavigation().stop();
		resetBreakProgress();
		consecutiveFailureCount++;
		if (targetPos != null
				&& mob.distanceToSqr(Vec3.atCenterOf(targetPos)) <= NEAR_TARGET_EXPLORATION_RANGE_SQ
				&& consecutiveFailureCount >= PATH_FAILURES_TO_EXPLORE
				&& cluster.requestRecoveryWander(mob)) {
			debugAlgorithm = "LONG_RANGE_EXPLORE_" + reason;
			FortressBesieged.LOGGER.debug(
					"[siege destroy] switching to long-range exploration mob={} uuid={} target={} failures={}",
					mob.getType().getDescriptionId(),
					mob.getUUID(),
					targetPos,
					consecutiveFailureCount);
			return;
		}
		if (consecutiveFailureCount >= PATH_FAILURES_TO_REASSIGN
				&& cluster.getUnit(mob) != null
				&& !cluster.getUnit(mob).hasLockedAggro()) {
			cluster.requestDestroyReassign(mob);
			debugAlgorithm = "REASSIGN_" + reason;
			FortressBesieged.LOGGER.debug(
					"[siege destroy] releasing failed target mob={} uuid={} target={} failures={} reason={}",
					mob.getType().getDescriptionId(),
					mob.getUUID(),
					failedTarget,
					consecutiveFailureCount,
					reason);
			return;
		}
		// 单次失败保留目标，给动态地形一个短暂恢复机会。
		replanCooldown = cfg.failCooldownTicks;
		debugAlgorithm = "WAIT_RETRY_" + reason;
		FortressBesieged.LOGGER.debug(
				"[siege destroy] path fail ({}) mob={} uuid={} target={} cooldown={} (retry before release)",
				reason,
				mob.getType().getDescriptionId(),
				mob.getUUID(),
				targetPos,
				replanCooldown);
	}

	/**
	 * 脚格或实体 {@code blockPosition()} 任一进入挖掘盒即视为能敲 assigned（切比雪夫，默认 2）。
	 */
	private boolean isInReach(SiegePathCostConfig cfg) {
		return SiegeCostPathfinder.inReach(mob.position(), targetPos, cfg)
				|| SiegeCostPathfinder.inReach(mob.blockPosition(), targetPos, cfg);
	}

	private void resetBreakProgress() {
		breakProgress = 0.0F;
		lastProgress = -1;
	}
}

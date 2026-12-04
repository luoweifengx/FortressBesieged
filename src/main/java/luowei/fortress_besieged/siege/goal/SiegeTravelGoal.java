package luowei.fortress_besieged.siege.goal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

import luowei.fortress_besieged.FortressBesieged;
import luowei.fortress_besieged.siege.SiegeCluster;
import luowei.fortress_besieged.siege.SiegeClusterState;
import luowei.fortress_besieged.siege.SiegeUnitMode;
import luowei.fortress_besieged.siege.SiegeUnitRecord;
import luowei.fortress_besieged.siege.path.SiegeChunkConnectivityMap;
import luowei.fortress_besieged.siege.path.SiegeCostPathfinder;
import luowei.fortress_besieged.siege.path.SiegePathCostConfig;
import luowei.fortress_besieged.siege.path.SiegeRouteCache;
import luowei.fortress_besieged.siege.pbs.PbsTerritoryAdapter;
import luowei.fortress_besieged.siege.targeting.SiegeTargeting;

/**
 * Hierarchical travel for ground siege units. The shared chunk graph chooses a direction;
 * the existing block-cost planner then finds an executable route to a sampled point in it.
 */
public final class SiegeTravelGoal extends Goal {
	private static final int ROUTE_REPLAN_TICKS = 200;
	private static final int EDGE_EXPIRY_TICKS = 12000;
	private static final int ROUTE_SEARCH_MARGIN = 48;
	private static final int ROUTE_MAX_HOPS = 320;
	private static final int CROSSING_COST_THRESHOLD = 64;
	private static final int RESEARCH_CROSSING_COST_THRESHOLD = 256;
	private static final int CONSTRUCTION_CROSSING_COST_THRESHOLD = 256;
	private static final int CONSTRUCTION_RESEARCH_CROSSING_COST_THRESHOLD = 1024;
	private static final double ROUTE_TEMPERATURE = 35.0D;
	private static final double LOCAL_ROUTE_TEMPERATURE = 16.0D;
	private static final double CROSSING_ROUTE_TEMPERATURE = 64.0D;
	private static final int CROSSING_SAMPLES = 8;
	private static final int CROSSING_BOUNDARY_SAMPLES = 8;
	private static final int CROSSING_RESEARCH_ATTEMPTS = 4;
	private static final int UNKNOWN_CROSSING_SAMPLES = 4;
	private static final int UNKNOWN_CROSSING_RESEARCH_ATTEMPTS = 1;
	private static final int EXPLORATION_CROSSING_ATTEMPTS = 3;
	private static final int CROSSING_RESEARCH_CYCLES = 8;
	private static final int CONSTRUCTION_CROSSING_SAMPLES = 12;
	private static final int CONSTRUCTION_CROSSING_BOUNDARY_SAMPLES = 12;
	private static final int CONSTRUCTION_CROSSING_RESEARCH_ATTEMPTS = 6;
	private static final int CONSTRUCTION_UNKNOWN_CROSSING_SAMPLES = 8;
	private static final int CONSTRUCTION_UNKNOWN_CROSSING_RESEARCH_ATTEMPTS = 2;
	private static final int CONSTRUCTION_EXPLORATION_CROSSING_ATTEMPTS = 5;
	private static final int DIRECT_ROUTE_PERCENT = 75;
	private static final int POSITION_EXPLORER_PERCENT = 95;
	private static final int DIRECT_FRONTIER_PROBE_PERCENT = 8;
	private static final int RESEARCH_HIGH_COST_PROBE_PERCENT = 25;
	private static final double SMALL_ROUTE_DISTANCE = 32.0D;
	private static final double SMALL_ROUTE_DISTANCE_SQ = SMALL_ROUTE_DISTANCE * SMALL_ROUTE_DISTANCE;
	private static final double SMALL_ROUTE_COST_THRESHOLD = 256.0D;
	private static final double CONSTRUCTION_SMALL_ROUTE_COST_THRESHOLD = 1024.0D;
	private static final int SMALL_ROUTE_SEARCH_MARGIN = 8;
	private static final int SMALL_ROUTE_SAMPLES = 3;
	private static final int CONSTRUCTION_SMALL_ROUTE_SAMPLES = 8;
	private static final int ROUTE_PLAN_SPREAD_TICKS = 4;
	private static final int PATH_CACHE_TICKS = 20;
	private static final int REUSE_LOCAL_ROUTE_TICKS = 20;
	private static final int REUSE_CHUNK_ROUTE_TICKS = 20 * 30;
	private static final double REUSE_ROUTE_POSITION_EPSILON = 4.0D;
	private static final int STALLED_TRAVEL_TICKS = 20 * 20;
	private static final int STALLED_TRAVEL_RADIUS = 2;
	private static final int RECOVERY_WANDER_TICKS = 20 * 20;
	private static final int RECOVERY_WANDER_STEP_TICKS = 10;
	private static final int RECOVERY_WANDER_MIN_RADIUS = 16;
	private static final int RECOVERY_WANDER_RADIUS = 40;
	private static final int RECOVERY_WANDER_TARGET_TIMEOUT_TICKS = 120;
	private static final int RECOVERY_WANDER_REPATH_TICKS = 10;
	private static final int SIMPLE_NAVIGATION_TIMEOUT_TICKS = 120;
	private static final int SIMPLE_CONSTRUCTION_TIMEOUT_TICKS = 240;
	private static final int SIMPLE_NAVIGATION_REPATH_TICKS = 10;
	private static final int SIMPLE_CONSTRUCTION_RETRY_TICKS = 20;
	private static final double SIMPLE_NAVIGATION_PROGRESS_EPSILON_SQ = 0.0625D;
	private static final double SIMPLE_NAVIGATION_REACHED_DISTANCE_SQ = 4.0D;
	private static final int SIMPLE_CONSTRUCTION_MAX_NODES = 192;
	private static final int SIMPLE_CONSTRUCTION_MAX_ACTIONS = 4;
	private static final double SIMPLE_CONSTRUCTION_MAX_COST = 64.0D;
	private static final int MAX_ROUTE_FAILURES_BEFORE_EXPLORE = 2;
	private static final float RECOVERY_TERRITORY_BIAS = 0.7F;

	private final Mob mob;
	private final SiegeCluster cluster;
	private final RoutePreference routePreference;
	private final Map<CrossingKey, Integer> crossingResearchCycles = new HashMap<>();
	private final SiegeBreachExecutor executor = new SiegeBreachExecutor();
	private BlockPos waypoint;
	private ChunkPos waypointChunk;
	private long lastCachedRouteTick;
	private ChunkPos lastRouteTargetChunk;
	private BlockPos lastRouteTargetPos;
	private ChunkPos lastRouteStartChunk;
	private BlockPos lastRouteStartPos;
	private BlockPos cachedLocalWaypoint;
	private List<ChunkPos> cachedChunkRoute = List.of();
	private boolean cachedChunkRouteIsRecorded;
	private SiegeCostPathfinder.Result cachedLocalRoute;
	private boolean replannedBlockedWaypoint;
	private BlockPos forcedBreachBlock;
	private BlockPos stalledTravelAnchor;
	private long stalledTravelSinceTick;
	private BlockPos stalledBreakTarget;
	private float stalledBreakProgress;
	private long recoveryWanderUntil;
	private long nextRecoveryWanderStep;
	private BlockPos recoveryWanderTarget;
	private LivingEntity recoveryWanderEntity;
	private boolean recoveryWanderPlayerFallback;
	private boolean recoveryWanderUsingNavigation;
	private long recoveryWanderTargetSince;
	private long recoveryWanderLastRepathTick;
	private ChunkPos recoveryBiasChunk;
	private BlockPos simpleNavigationTarget;
	private ChunkPos simpleNavigationTargetChunk;
	private long simpleNavigationSince;
	private long simpleNavigationLastRepathTick;
	private long simpleNavigationLastProgressTick;
	private BlockPos simpleNavigationProgressPosition;
	private boolean simpleNavigationForDirectTarget;
	private BlockPos simpleNavigationFailedTarget;
	private long simpleNavigationRetryAfterTick;
	private boolean simpleNavigationUsingConstruction;
	private BlockPos simpleConstructionProbeTarget;
	private long simpleConstructionProbeRetryAfterTick;
	private boolean verticalFallbackAttempted;
	private ChunkPos verticalFallbackTargetChunk;
	private BlockPos verticalFallbackTargetPos;
	private int travelFailureStreak;
	private long nextTargetCostReviewTick;
	private String debugAlgorithm = "NONE";

	public SiegeTravelGoal(Mob mob, SiegeCluster cluster) {
		this.mob = mob;
		this.cluster = cluster;
		this.routePreference = chooseRoutePreference(mob);
		this.setFlags(SiegeAiHelper.moveLookFlags());
	}

	public BlockPos getDebugWaypoint() {
		return waypoint;
	}

	public ChunkPos getDebugWaypointChunk() {
		return waypointChunk;
	}

	public ChunkPos getDebugTargetChunk() {
		SiegeUnitRecord record = getRecord();
		return record == null ? null : targetChunk(record);
	}

	public Integer getDebugNextChunkCost() {
		SiegeUnitRecord record = getRecord();
		if (record == null) {
			return null;
		}
		ChunkPos current = mob.chunkPosition();
		ChunkPos next = record.getNextTravelChunk(current);
		return next == null ? null
				: cluster.getChunkConnectivity().getDebugScore(
						current, next, mob.level().getGameTime(), EDGE_EXPIRY_TICKS);
	}

	public String getDebugAlgorithm() {
		return recoveryWanderUntil > mob.level().getGameTime() ? "RECOVERY_WANDER" : debugAlgorithm;
	}

	public String getDebugAction() {
		BreachAction action = executor.getCurrentAction();
		return action == null ? "NONE" : action.type().name();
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

	@Override
	public boolean requiresUpdateEveryTick() {
		return true;
	}

	@Override
	public boolean canUse() {
		SiegeUnitRecord record = getRecord();
		if (record == null || cluster.isPlacementYielding(mob)) {
			return false;
		}
		if (record.isRecoveryWanderRequested()) {
			return true;
		}
		if (targetChunk(record) != null) {
			return true;
		}
		record.enterRecoveryWander();
		mob.setTarget(null);
		return true;
	}

	@Override
	public boolean canContinueToUse() {
		return !cluster.isPlacementYielding(mob) && canUse();
	}

	@Override
	public void start() {
		debugAlgorithm = "PLANNING";
		travelFailureStreak = 0;
		nextTargetCostReviewTick = 0L;
		resetStalledTravel(mob.level().getGameTime());
		SiegeUnitRecord record = getRecord();
		if (record != null && record.isRecoveryWanderRequested()) {
			beginRecoveryWander(mob.level().getGameTime());
			return;
		}
		replan();
	}

	@Override
	public void stop() {
		if (mob.level() instanceof ServerLevel level) {
			executor.clearCrack(level, mob);
		}
		executor.clear();
		mob.getNavigation().stop();
		clearSimpleNavigation();
		cluster.clearPendingCrossing(mob.getUUID());
		replannedBlockedWaypoint = false;
		forcedBreachBlock = null;
		crossingResearchCycles.clear();
		clearRecoveryWander();
		simpleConstructionProbeTarget = null;
		simpleConstructionProbeRetryAfterTick = 0L;
		stalledTravelAnchor = null;
		stalledBreakTarget = null;
		travelFailureStreak = 0;
		nextTargetCostReviewTick = 0L;
		debugAlgorithm = "NONE";
		waypoint = null;
		waypointChunk = null;
		simpleNavigationFailedTarget = null;
		simpleNavigationRetryAfterTick = 0L;
		verticalFallbackAttempted = false;
		verticalFallbackTargetChunk = null;
		verticalFallbackTargetPos = null;
	}

	@Override
	public void tick() {
		SiegeUnitRecord record = getRecord();
		long gameTime = mob.level().getGameTime();
		if (record != null && record.isRecoveryWanderRequested()) {
			if (recoveryWanderUntil == 0L) {
				beginRecoveryWander(gameTime);
			}
			if (recoveryWanderUntil > gameTime) {
				tickRecoveryWander(gameTime);
			} else {
				finishRecoveryWander(gameTime);
			}
			return;
		}
		ChunkPos targetChunk = record == null ? null : targetChunk(record);
		if (record == null || targetChunk == null) {
			if (record != null) {
				record.enterRecoveryWander();
			}
			return;
		}
		if (recoveryWanderUntil > gameTime) {
			tickRecoveryWander(gameTime);
			return;
		}
		if (recoveryWanderUntil != 0L) {
			finishRecoveryWander(gameTime);
			replan();
			return;
		}
		ChunkPos current = mob.chunkPosition();
		ChunkPos next = record.getNextTravelChunk(current);
		if (next != null && !current.equals(next) && !areAdjacent(current, next)) {
			record.clearChunkRoute();
			forgetFailedRoute();
			executor.clear();
			replan();
			return;
		}
		if (simpleNavigationTarget != null && tickSimpleNavigation(record, targetChunk, gameTime)) {
			return;
		}
		if (isTravelStalled(gameTime)) {
			beginRecoveryWander(gameTime);
			return;
		}
		if (!record.canPlanTravelTo(targetChunk, gameTime)) {
			return;
		}
		if (waypointChunk == null
				|| (executor.isFinished()
						&& record.needsRoutePlan(targetChunk, gameTime, ROUTE_REPLAN_TICKS))) {
			replan();
			return;
		}

		SiegeBreachExecutor.Status status = executor.tick(mob, cluster, waypoint);
		switch (status) {
			case RUNNING -> {
			}
			case FINISHED -> {
				if (forcedBreachBlock != null) {
					forcedBreachBlock = null;
					resetVerticalFallbackState();
					resetStalledTravel(gameTime);
					replan();
					return;
				}
				if (waypointChunk != null && !mob.chunkPosition().equals(waypointChunk)) {
					failTravelCrossing(record, targetChunk, gameTime);
					return;
				}
				resetVerticalFallbackState();
				travelFailureStreak = 0;
				record.advanceTravelChunk(mob.chunkPosition());
				if (mob.chunkPosition().equals(targetChunk)) {
					record.finishTravel(mob.level().getGameTime());
				} else {
					replan();
				}
			}
			case STUCK -> {
				if (shouldPreferConstruction() && tryReplaceStuckTarget(record, gameTime)) {
					return;
				}
				if (shouldPreferConstruction() && tryStartConstructionFallback(gameTime)) {
					return;
				}
				if (shouldPreferConstruction() && tryBreakBlockedWalk()) {
					return;
				}
				if (shouldPreferConstruction() && tryReplanBlockedWaypoint(gameTime)) {
					return;
				}
				failTravelCrossing(record, targetChunk, gameTime);
			}
			case FAILED -> {
				failTravelCrossing(record, targetChunk, gameTime);
			}
		}
	}

	private boolean tryReplaceStuckTarget(SiegeUnitRecord record, long gameTime) {
		if (!SiegeTargetDecision.tryReplaceWithCloserLowerCostTarget(mob, cluster, record)) {
			return false;
		}
		executor.clear();
		mob.getNavigation().stop();
		clearSimpleNavigation();
		resetVerticalFallbackState();
		forgetFailedRoute();
		resetStalledTravel(gameTime);
		return true;
	}

	private boolean tryBreakBlockedWalk() {
		if (!(mob.level() instanceof ServerLevel level)) {
			return false;
		}
		BlockPos blocker = executor.replaceCurrentWalkWithBreak(level, mob);
		if (blocker == null) {
			return false;
		}
		forcedBreachBlock = blocker;
		return true;
	}

	private boolean isTravelStalled(long gameTime) {
		BlockPos current = mob.blockPosition();
		if (executor.isBreaking()) {
			BlockPos breakTarget = executor.getCurrentBreakTarget();
			float breakProgress = executor.getBreakProgress();
			if (!breakTarget.equals(stalledBreakTarget)
					|| breakProgress > stalledBreakProgress + 0.0001F) {
				stalledBreakTarget = breakTarget;
				stalledBreakProgress = breakProgress;
				stalledTravelSinceTick = gameTime;
			}
			return gameTime - stalledTravelSinceTick >= STALLED_TRAVEL_TICKS;
		}
		stalledBreakTarget = null;
		stalledBreakProgress = 0.0F;
		if (stalledTravelAnchor == null || hasLeftStallRange(current, stalledTravelAnchor)) {
			stalledTravelAnchor = current;
			stalledTravelSinceTick = gameTime;
			return false;
		}
		return gameTime - stalledTravelSinceTick >= STALLED_TRAVEL_TICKS;
	}

	private static boolean hasLeftStallRange(BlockPos current, BlockPos anchor) {
		return Math.max(Math.abs(current.getX() - anchor.getX()), Math.abs(current.getZ() - anchor.getZ()))
				> STALLED_TRAVEL_RADIUS
				|| Math.abs(current.getY() - anchor.getY()) > STALLED_TRAVEL_RADIUS;
	}

	private void resetStalledTravel(long gameTime) {
		stalledTravelAnchor = mob.blockPosition();
		stalledTravelSinceTick = gameTime;
		stalledBreakTarget = executor.getCurrentBreakTarget();
		stalledBreakProgress = executor.getBreakProgress();
	}

	private boolean tickSimpleNavigation(
			SiegeUnitRecord record,
			ChunkPos targetChunk,
			long gameTime
	) {
		if (simpleNavigationTarget == null) {
			return false;
		}
		if (simpleNavigationForDirectTarget) {
			BlockPos directTarget = resolveDirectTarget(record);
			if (directTarget == null) {
				abandonSimpleNavigation(gameTime);
				return false;
			}
			if (!directTarget.equals(simpleNavigationTarget)
					&& gameTime - simpleNavigationSince >= 10L) {
				if (simpleNavigationUsingConstruction) {
					abandonSimpleNavigation(gameTime);
					return false;
				}
				simpleNavigationTarget = directTarget.immutable();
				if (!startNavigation(simpleNavigationTarget)) {
					abandonSimpleNavigation(gameTime);
					return false;
				}
				simpleNavigationSince = gameTime;
			}
			if (mob.distanceToSqr(Vec3.atCenterOf(simpleNavigationTarget))
					<= SIMPLE_NAVIGATION_REACHED_DISTANCE_SQ) {
				finishSimpleLocalNavigation(record, gameTime);
				return true;
			}
		}
		if (simpleNavigationUsingConstruction) {
			if (gameTime - simpleNavigationSince >= SIMPLE_CONSTRUCTION_TIMEOUT_TICKS) {
				FortressBesieged.LOGGER.debug(
						"[siege travel] SIMPLE_CONSTRUCTION_TIMEOUT mob={} uuid={} target={} action={} ticks={}",
						mob.getType().getDescriptionId(),
						mob.getUUID(),
						simpleNavigationTarget,
						executor.getCurrentAction(),
						gameTime - simpleNavigationSince);
				if (mob.level() instanceof ServerLevel serverLevel) {
					executor.clearCrack(serverLevel, mob);
				}
				return escalateSimpleNavigationFailure(record, targetChunk, gameTime);
			}
			SiegeBreachExecutor.Status status = executor.tick(mob, cluster, simpleNavigationTarget);
			if (status == SiegeBreachExecutor.Status.RUNNING) {
				return true;
			}
			if (status == SiegeBreachExecutor.Status.FINISHED) {
				if (simpleNavigationForDirectTarget) {
					finishSimpleLocalNavigation(record, gameTime);
				} else {
					finishSimpleCrossing(record, targetChunk, gameTime);
				}
				return true;
			}
			return escalateSimpleNavigationFailure(record, targetChunk, gameTime);
		} else if (mob.chunkPosition().equals(simpleNavigationTargetChunk)
				|| mob.distanceToSqr(Vec3.atCenterOf(simpleNavigationTarget))
						<= SIMPLE_NAVIGATION_REACHED_DISTANCE_SQ) {
			finishSimpleCrossing(record, targetChunk, gameTime);
			return true;
		}
		if (simpleNavigationProgressPosition == null
				|| mob.blockPosition().distSqr(simpleNavigationProgressPosition)
						> SIMPLE_NAVIGATION_PROGRESS_EPSILON_SQ) {
			simpleNavigationProgressPosition = mob.blockPosition();
			simpleNavigationLastProgressTick = gameTime;
		}
		if (mob.getNavigation().isDone()
				|| gameTime - simpleNavigationLastRepathTick >= SIMPLE_NAVIGATION_REPATH_TICKS) {
			if (startNavigation(simpleNavigationTarget)) {
				simpleNavigationLastRepathTick = gameTime;
			} else if (tryStartBoundedConstruction(simpleNavigationTarget, gameTime)) {
				return true;
			} else {
				return escalateSimpleNavigationFailure(record, targetChunk, gameTime);
			}
		}
		if (gameTime - simpleNavigationLastProgressTick >= SIMPLE_NAVIGATION_TIMEOUT_TICKS) {
			if (tryStartBoundedConstruction(simpleNavigationTarget, gameTime)) {
				return true;
			}
			return escalateSimpleNavigationFailure(record, targetChunk, gameTime);
		}
		return true;
	}

	private boolean escalateSimpleNavigationFailure(
			SiegeUnitRecord record,
			ChunkPos targetChunk,
			long gameTime
	) {
		boolean crossing = !simpleNavigationForDirectTarget
				&& areAdjacent(mob.chunkPosition(), simpleNavigationTargetChunk);
		ChunkPos failedChunk = simpleNavigationTargetChunk;
		abandonSimpleNavigation(gameTime);
		if (crossing) {
			failTravelCrossing(record, targetChunk, gameTime, failedChunk);
		} else {
			replan();
		}
		return true;
	}

	private boolean tryStartSimpleNavigation(
			BlockPos target,
			ChunkPos targetChunk,
			boolean directTarget,
			long gameTime
	) {
		if (target == null || targetChunk == null
				|| (target.equals(simpleNavigationFailedTarget)
						&& gameTime < simpleNavigationRetryAfterTick)) {
			return false;
		}
		BlockPos navigationTarget = target.immutable();
		simpleNavigationForDirectTarget = directTarget;
		boolean startedWaterConstruction = shouldStartWaterConstruction(navigationTarget)
				&& tryStartBoundedConstruction(navigationTarget, gameTime);
		if (!startedWaterConstruction && !startNavigation(navigationTarget)) {
			if (!tryStartBoundedConstruction(navigationTarget, gameTime)) {
				markSimpleNavigationFailure(navigationTarget, gameTime);
				return false;
			}
		} else if (!startedWaterConstruction) {
			simpleNavigationUsingConstruction = false;
		}
		if (!simpleNavigationUsingConstruction) {
			executor.clear();
		}
		replannedBlockedWaypoint = false;
		forcedBreachBlock = null;
		simpleNavigationTarget = navigationTarget;
		simpleNavigationTargetChunk = targetChunk;
		simpleNavigationSince = gameTime;
		simpleNavigationLastRepathTick = gameTime;
		simpleNavigationLastProgressTick = gameTime;
		simpleNavigationProgressPosition = mob.blockPosition();
		simpleNavigationFailedTarget = null;
		simpleNavigationRetryAfterTick = 0L;
		waypoint = navigationTarget;
		waypointChunk = targetChunk;
		debugAlgorithm = simpleNavigationUsingConstruction
				? (directTarget ? "NAVIGATION_CONSTRUCTION_LOCAL" : "NAVIGATION_CONSTRUCTION_CROSSING")
				: (directTarget ? "NAVIGATION_SIMPLE_LOCAL" : "NAVIGATION_SIMPLE_CROSSING");
		if (!directTarget) {
			armPendingCrossing(
					mob.chunkPosition(),
					targetChunk,
					Math.max(1.0D, Math.sqrt(mob.distanceToSqr(Vec3.atCenterOf(navigationTarget)))));
		}
		return true;
	}

	private boolean shouldStartWaterConstruction(BlockPos target) {
		if (!shouldPreferConstruction() || target == null) {
			return false;
		}
		if (mob.isInWater() || SiegeApproachPlanner.isWater(mob.level(), target)) {
			return true;
		}
		BlockPos start = mob.blockPosition();
		int steps = Math.max(Math.abs(target.getX() - start.getX()), Math.abs(target.getZ() - start.getZ()));
		if (steps <= 0) {
			return false;
		}
		int samples = Math.min(24, steps);
		for (int sample = 1; sample <= samples; sample++) {
			int x = start.getX() + (target.getX() - start.getX()) * sample / steps;
			int z = start.getZ() + (target.getZ() - start.getZ()) * sample / steps;
			int y = start.getY() + (target.getY() - start.getY()) * sample / steps;
			for (int offset = -1; offset <= 1; offset++) {
				if (SiegeApproachPlanner.isWater(mob.level(), new BlockPos(x, y + offset, z))) {
					return true;
				}
			}
		}
		return false;
	}

	private boolean tryStartBoundedConstruction(BlockPos target, long gameTime) {
		SiegeCostPathfinder.Result construction = findBoundedConstruction(target, gameTime);
		if (construction == null) {
			return false;
		}
		mob.getNavigation().stop();
		executor.setActions(construction.actions);
		simpleNavigationUsingConstruction = true;
		simpleNavigationSince = gameTime;
		simpleNavigationFailedTarget = null;
		debugAlgorithm = simpleNavigationForDirectTarget
				? "NAVIGATION_CONSTRUCTION_LOCAL"
				: "NAVIGATION_CONSTRUCTION_CROSSING";
		return true;
	}

	private boolean tryStartConstructionFallback(long gameTime) {
		if (!shouldPreferConstruction()) {
			return false;
		}
		BlockPos target = executor.getCurrentWalkTarget();
		SiegeCostPathfinder.Result construction = findBoundedConstruction(target, gameTime);
		if (construction == null) {
			return false;
		}
		mob.getNavigation().stop();
		executor.setActions(construction.actions);
		debugAlgorithm = "CONSTRUCTION_FALLBACK";
		resetStalledTravel(gameTime);
		return true;
	}

	private SiegeCostPathfinder.Result findBoundedConstruction(BlockPos target, long gameTime) {
		if (target == null
				|| (target.equals(simpleConstructionProbeTarget)
						&& gameTime < simpleConstructionProbeRetryAfterTick)) {
			return null;
		}
		simpleConstructionProbeTarget = target.immutable();
		simpleConstructionProbeRetryAfterTick = gameTime + SIMPLE_CONSTRUCTION_RETRY_TICKS;
		SiegeCostPathfinder.Result construction = SiegeCostPathfinder.findNearbyBounded(
				mob,
				target,
				SMALL_ROUTE_SEARCH_MARGIN,
				shouldPreferConstruction(),
				true,
				SIMPLE_CONSTRUCTION_MAX_NODES);
		if (construction == null
				|| construction.actions.isEmpty()
				|| construction.cost > SIMPLE_CONSTRUCTION_MAX_COST
				|| countConstructionActions(construction) > SIMPLE_CONSTRUCTION_MAX_ACTIONS) {
			return null;
		}
		simpleConstructionProbeTarget = null;
		simpleConstructionProbeRetryAfterTick = 0L;
		return construction;
	}

	private boolean startNavigation(BlockPos target) {
		Vec3 destination = cluster.separateMovementTarget(mob, Vec3.atBottomCenterOf(target));
		return mob.getNavigation().moveTo(
				destination.x,
				destination.y,
				destination.z,
				1.0D);
	}

	private void finishSimpleLocalNavigation(SiegeUnitRecord record, long gameTime) {
		mob.getNavigation().stop();
		executor.clear();
		clearSimpleNavigation();
		resetVerticalFallbackState();
		waypoint = null;
		waypointChunk = null;
		travelFailureStreak = 0;
		resetStalledTravel(gameTime);
		record.finishTravel(gameTime);
	}

	private void finishSimpleCrossing(
			SiegeUnitRecord record,
			ChunkPos targetChunk,
			long gameTime
	) {
		mob.getNavigation().stop();
		executor.clear();
		clearSimpleNavigation();
		resetVerticalFallbackState();
		waypoint = null;
		waypointChunk = null;
		travelFailureStreak = 0;
		record.advanceTravelChunk(mob.chunkPosition());
		resetStalledTravel(gameTime);
		if (mob.chunkPosition().equals(targetChunk)) {
			record.finishTravel(gameTime);
		} else {
			replan();
		}
	}

	private void abandonSimpleNavigation(long gameTime) {
		markSimpleNavigationFailure(simpleNavigationTarget, gameTime);
		invalidateSimpleNavigationRoute();
		mob.getNavigation().stop();
		executor.clear();
		clearSimpleNavigation();
		waypoint = null;
		waypointChunk = null;
		debugAlgorithm = "PLANNING";
		resetStalledTravel(gameTime);
	}

	private void markSimpleNavigationFailure(BlockPos target, long gameTime) {
		simpleNavigationFailedTarget = target == null ? null : target.immutable();
		simpleNavigationRetryAfterTick = gameTime + 40L;
	}

	private void invalidateSimpleNavigationRoute() {
		SiegeRouteCache cache = cluster.getRouteCache();
		cache.invalidateFrom(mob.blockPosition());
		cache.invalidateFrom(lastRouteStartPos);
		cachedLocalWaypoint = null;
		cachedLocalRoute = null;
		cachedChunkRoute = List.of();
		cachedChunkRouteIsRecorded = false;
		lastCachedRouteTick = 0L;
		lastRouteTargetChunk = null;
		lastRouteTargetPos = null;
		lastRouteStartChunk = null;
		lastRouteStartPos = null;
	}

	private void clearSimpleNavigation() {
		simpleNavigationTarget = null;
		simpleNavigationTargetChunk = null;
		simpleNavigationSince = 0L;
		simpleNavigationLastRepathTick = 0L;
		simpleNavigationLastProgressTick = 0L;
		simpleNavigationProgressPosition = null;
		simpleNavigationForDirectTarget = false;
		simpleNavigationUsingConstruction = false;
	}

	private static int countConstructionActions(SiegeCostPathfinder.Result route) {
		int count = 0;
		for (BreachAction action : route.actions) {
			if (action.type() == BreachAction.Type.BREAK || action.type() == BreachAction.Type.PLACE) {
				count++;
			}
		}
		return count;
	}

	private void beginRecoveryWander(long gameTime) {
		debugAlgorithm = "RECOVERY_WANDER";
		SiegeUnitRecord record = getRecord();
		if (record != null) {
			record.clearChunkRoute();
		}
		forgetFailedRoute();
		executor.clear();
		mob.getNavigation().stop();
		clearSimpleNavigation();
		recoveryWanderUntil = gameTime + RECOVERY_WANDER_TICKS;
		nextRecoveryWanderStep = gameTime;
		recoveryWanderTarget = null;
		recoveryWanderEntity = findRecoveryTarget();
		recoveryWanderPlayerFallback = recoveryWanderEntity instanceof Player;
		if (recoveryWanderPlayerFallback) {
			mob.addEffect(new MobEffectInstance(
					MobEffects.SPEED,
					RECOVERY_WANDER_TICKS + RECOVERY_WANDER_TARGET_TIMEOUT_TICKS,
					0,
					false,
					false));
		}
		if (recoveryWanderEntity == null && mob.level() instanceof ServerLevel level) {
			Player player = SiegeTargetDecision.findNearestPlayerTarget(mob, level);
			recoveryWanderEntity = player;
			recoveryWanderPlayerFallback = player != null;
			if (player != null) {
				mob.addEffect(new MobEffectInstance(
						MobEffects.SPEED,
						RECOVERY_WANDER_TICKS + RECOVERY_WANDER_TARGET_TIMEOUT_TICKS,
						0,
						false,
						false));
			}
		}
		recoveryWanderUsingNavigation = false;
		recoveryWanderTargetSince = 0L;
		recoveryBiasChunk = resolveRecoveryBiasChunk();
		if (recoveryWanderEntity != null) {
			mob.setTarget(recoveryWanderEntity);
			mob.getNavigation().moveTo(recoveryWanderEntity, 1.1D);
			recoveryWanderUsingNavigation = true;
			recoveryWanderTargetSince = gameTime;
		}
	}

	private void tickRecoveryWander(long gameTime) {
		if (recoveryWanderEntity != null) {
			if (!SiegeTargeting.isValidAttackTarget(recoveryWanderEntity)
					|| (!recoveryWanderPlayerFallback && !cluster.isInWarningZone(recoveryWanderEntity))) {
				finishRecoveryWanderTarget(gameTime, false);
				return;
			}
			mob.setTarget(recoveryWanderEntity);
			double reach = mob.getBbWidth() * 2.0F * mob.getBbWidth() * 2.0F
					+ recoveryWanderEntity.getBbWidth();
			if (mob.distanceToSqr(recoveryWanderEntity) <= reach) {
				finishRecoveryWanderTarget(gameTime, true);
				return;
			}
			if (gameTime - recoveryWanderTargetSince >= RECOVERY_WANDER_TARGET_TIMEOUT_TICKS
					|| mob.getNavigation().isDone()) {
				finishRecoveryWanderTarget(gameTime, false);
				return;
			}
			if (gameTime - recoveryWanderLastRepathTick >= RECOVERY_WANDER_REPATH_TICKS) {
				mob.getNavigation().moveTo(recoveryWanderEntity, 1.1D);
				recoveryWanderLastRepathTick = gameTime;
			}
			return;
		}
		if (recoveryWanderTarget != null
				&& mob.distanceToSqr(Vec3.atCenterOf(recoveryWanderTarget)) <= 4.0D) {
			finishRecoveryWanderTarget(gameTime, true);
		}
		if (recoveryWanderTarget != null) {
			if (recoveryWanderUsingNavigation) {
				if (!mob.getNavigation().isDone()
						&& gameTime - recoveryWanderTargetSince < RECOVERY_WANDER_TARGET_TIMEOUT_TICKS) {
					return;
				}
				finishRecoveryWanderTarget(gameTime, false);
			} else {
				SiegeBreachExecutor.Status status = executor.tick(mob, cluster, recoveryWanderTarget);
				if (status == SiegeBreachExecutor.Status.RUNNING) {
					return;
				}
				finishRecoveryWanderTarget(gameTime, status == SiegeBreachExecutor.Status.FINISHED);
			}
		}
		if (gameTime < nextRecoveryWanderStep) {
			return;
		}
		BlockPos candidate = nextRecoveryWanderTarget();
		if (mob.getNavigation().moveTo(
				candidate.getX() + 0.5D,
				candidate.getY(),
				candidate.getZ() + 0.5D,
				1.15D)) {
			recoveryWanderTarget = candidate;
			recoveryWanderUsingNavigation = true;
			recoveryWanderTargetSince = gameTime;
				recoveryWanderLastRepathTick = gameTime;
			return;
		}
		nextRecoveryWanderStep = gameTime + RECOVERY_WANDER_STEP_TICKS;
	}

	private void finishRecoveryWanderTarget(long gameTime, boolean reached) {
		LivingEntity target = recoveryWanderEntity;
		if (target != null) {
			if (reached && SiegeTargeting.isValidAttackTarget(target)) {
				SiegeUnitRecord record = cluster.getUnit(mob);
				if (record != null) {
					record.clearRecoveryWanderRequest();
					record.beginLockedAggro(target);
				}
				mob.setTarget(target);
			} else {
				mob.setTarget(null);
			}
			recoveryWanderEntity = null;
			recoveryWanderPlayerFallback = false;
			recoveryWanderUsingNavigation = false;
			recoveryWanderTargetSince = 0L;
			recoveryWanderLastRepathTick = 0L;
			nextRecoveryWanderStep = gameTime + (reached ? RECOVERY_WANDER_STEP_TICKS : 1);
			return;
		}
		if (mob.level() instanceof ServerLevel level) {
			executor.clearCrack(level, mob);
		}
		executor.clear();
		mob.getNavigation().stop();
		recoveryWanderTarget = null;
		recoveryWanderUsingNavigation = false;
		recoveryWanderTargetSince = 0L;
		recoveryWanderLastRepathTick = 0L;
		nextRecoveryWanderStep = gameTime + (reached ? RECOVERY_WANDER_STEP_TICKS : 1);
	}

	private BlockPos nextRecoveryWanderTarget() {
		int offsetX;
		int offsetZ;
		do {
			offsetX = mob.getRandom().nextInt(RECOVERY_WANDER_RADIUS * 2 + 1) - RECOVERY_WANDER_RADIUS;
			offsetZ = mob.getRandom().nextInt(RECOVERY_WANDER_RADIUS * 2 + 1) - RECOVERY_WANDER_RADIUS;
		} while (Math.max(Math.abs(offsetX), Math.abs(offsetZ)) < RECOVERY_WANDER_MIN_RADIUS);
		if (recoveryBiasChunk != null && mob.getRandom().nextFloat() < RECOVERY_TERRITORY_BIAS) {
			offsetX += Integer.compare(recoveryBiasChunk.getMiddleBlockX(), mob.blockPosition().getX()) * 8;
			offsetZ += Integer.compare(recoveryBiasChunk.getMiddleBlockZ(), mob.blockPosition().getZ()) * 8;
		}
		if (offsetX == 0 && offsetZ == 0) {
			offsetX = 1;
		}
		int x = mob.blockPosition().getX() + offsetX;
		int z = mob.blockPosition().getZ() + offsetZ;
		ServerLevel level = (ServerLevel) mob.level();
		int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
		return new BlockPos(x, clampCrossingY(level, y), z);
	}

	private LivingEntity findRecoveryTarget() {
		if (!(mob.level() instanceof ServerLevel level)) {
			return null;
		}
		return SiegeTargetDecision.findNearestAttackTarget(mob, level, cluster);
	}

	private ChunkPos resolveRecoveryBiasChunk() {
		if (!(mob.level() instanceof ServerLevel level) || cluster.getSiegeTargetId() == null) {
			return cluster.getChaseCenter();
		}
		return PbsTerritoryAdapter.getTerritoryCenter(level, cluster.getSiegeTargetId())
				.orElse(cluster.getChaseCenter());
	}

	private void finishRecoveryWander(long gameTime) {
		mob.getNavigation().stop();
		mob.setTarget(null);
		SiegeUnitRecord record = cluster.getUnit(mob);
		if (record != null) {
			record.clearRecoveryWanderRequest();
		}
		clearRecoveryWander();
		debugAlgorithm = "PLANNING";
		resetStalledTravel(gameTime);
	}

	private void clearRecoveryWander() {
		SiegeUnitRecord record = cluster.getUnit(mob);
		if (record != null) {
			record.clearRecoveryWanderRequest();
		}
		recoveryWanderUntil = 0L;
		nextRecoveryWanderStep = 0L;
		recoveryWanderTarget = null;
		recoveryWanderEntity = null;
		recoveryWanderPlayerFallback = false;
		recoveryWanderUsingNavigation = false;
		recoveryWanderTargetSince = 0L;
		recoveryWanderLastRepathTick = 0L;
		recoveryBiasChunk = null;
	}

	/**
	 * A crossing route can be valid up to a two-block-high opening yet become blocked just
	 * inside the next chunk. Replan once from the actual feet position so the local A* can
	 * insert BREAK actions for that newly encountered wall.
	 */
	private boolean tryReplanBlockedWaypoint(long gameTime) {
		if (replannedBlockedWaypoint || waypoint == null) {
			return false;
		}
		BlockPos start = mob.blockPosition();
		SiegeRouteCache cache = cluster.getRouteCache();
		cache.invalidateFrom(start);
		boolean localWaypoint = waypointChunk != null && waypointChunk.equals(mob.chunkPosition());
		SiegeCostPathfinder.Result route = localWaypoint
				? findCachedLocalRoute(waypoint, gameTime, shouldPreferConstruction())
				: findCachedRoute(waypoint, gameTime);
		if (route == null || (route.actions.isEmpty() && !mob.chunkPosition().equals(waypointChunk))) {
			return false;
		}
		executor.setActions(route.actions);
		replannedBlockedWaypoint = true;
		return true;
	}

	private void failTravelCrossing(SiegeUnitRecord record, ChunkPos targetChunk, long gameTime) {
		failTravelCrossing(record, targetChunk, gameTime, waypointChunk);
	}

	private void failTravelCrossing(
			SiegeUnitRecord record,
			ChunkPos targetChunk,
			long gameTime,
			ChunkPos failedChunk
	) {
		ChunkPos current = mob.chunkPosition();
		cluster.clearPendingCrossing(mob.getUUID());
		if (failedChunk != null && areAdjacent(current, failedChunk)) {
			advanceCrossingResearchCycle(current, failedChunk);
			cluster.getChunkConnectivity().recordCrossingFailure(current, failedChunk, gameTime);
		}
		executor.clear();
		if (shouldProbeUnknownFrontier()
				&& tryExploreUnknownCrossing(record, targetChunk, failedChunk, gameTime)) {
			return;
		}
		travelFailureStreak++;
		if (travelFailureStreak >= MAX_ROUTE_FAILURES_BEFORE_EXPLORE
				&& !shouldPreferConstruction()
				&& tryStartVerticalFallback(record, targetChunk, failedChunk, gameTime)) {
			travelFailureStreak = 0;
			return;
		}
		if (travelFailureStreak >= MAX_ROUTE_FAILURES_BEFORE_EXPLORE
				&& requestNewLongRangeExploration(record, gameTime)) {
			travelFailureStreak = 0;
			return;
		}
		if (routePreference == RoutePreference.POSITION_EXPLORER
				&& tryExploreUnknownCrossing(record, targetChunk, failedChunk, gameTime)) {
			return;
		}
		if (routePreference == RoutePreference.POSITION_EXPLORER) {
			releaseToAssaultExploration(record, gameTime);
			return;
		}
		forgetFailedRoute();
		deferFailedTravel(record, targetChunk, gameTime);
	}

	private void replan() {
		SiegeUnitRecord record = getRecord();
		ChunkPos targetChunk = record == null ? null : targetChunk(record);
		if (record == null || targetChunk == null) {
			return;
		}
		ChunkPos current = mob.chunkPosition();
		long gameTime = mob.level().getGameTime();
		if (gameTime >= nextTargetCostReviewTick
				&& SiegeTargetDecision.tryReplaceWithLowerCostTarget(mob, cluster, record)) {
			nextTargetCostReviewTick = gameTime + 40L;
			executor.clear();
			mob.getNavigation().stop();
			forgetFailedRoute();
			return;
		}
		BlockPos directTarget = resolveDirectTarget(record);
		boolean closeDirectTarget = directTarget != null
				&& mob.distanceToSqr(Vec3.atCenterOf(directTarget)) <= SMALL_ROUTE_DISTANCE_SQ;
		if (current.equals(targetChunk) && !closeDirectTarget) {
			record.finishTravel(mob.level().getGameTime());
			return;
		}
		if (!record.canPlanTravelTo(targetChunk, gameTime)) {
			return;
		}
		if (!cluster.tryClaimRoutePlan(mob.getUUID(), gameTime, ROUTE_PLAN_SPREAD_TICKS)) {
			return;
		}
		if (closeDirectTarget
				&& tryStartSimpleNavigation(directTarget, targetChunk, true, gameTime)) {
			record.setChunkRoute(List.of(), targetChunk, gameTime);
			return;
		}
		if (closeDirectTarget
				&& shouldPreferConstruction()
				&& tryPlanLocalRoute(record, targetChunk, directTarget, gameTime)) {
			return;
		}
		if (current.equals(targetChunk)) {
			record.finishTravel(mob.level().getGameTime());
			return;
		}
		if (routePreference != RoutePreference.POSITION_EXPLORER
				&& shouldReuseChunkRoute(current, targetChunk, gameTime)) {
			if (!cachedChunkRoute.isEmpty()) {
				record.setChunkRoute(cachedChunkRoute, targetChunk, gameTime);
				ChunkPos next = record.getNextTravelChunk(current);
				if (next != null && planCrossing(current, next, gameTime)) {
					return;
				}
				if (shouldProbeUnknownFrontier()
						&& tryExploreUnknownCrossing(record, targetChunk, next, gameTime)) {
					return;
				}
				if (next != null) {
					executor.clear();
					if (cachedChunkRouteIsRecorded) {
						deferFailedTravel(record, targetChunk, gameTime);
						return;
					}
					forgetFailedRoute();
				}
			}
		}
		List<ChunkPos> route = planChunkRoute(
				current,
				targetChunk,
				gameTime,
				record.getExplorationTargetChunk() != null);
		if (route.isEmpty()) {
				if (shouldProbeUnknownFrontier()
						&& tryExploreUnknownCrossing(record, targetChunk, null, gameTime)) {
					return;
				}
			travelFailureStreak++;
			if (!shouldPreferConstruction()
					&& tryStartVerticalFallback(record, targetChunk, null, gameTime)) {
				travelFailureStreak = 0;
				return;
			}
			if (travelFailureStreak < MAX_ROUTE_FAILURES_BEFORE_EXPLORE
					&& requestNewLongRangeExploration(record, gameTime)) {
				return;
			}
		beginRecoveryWander(gameTime);
			return;
		}
		debugAlgorithm = "CHUNK_GRAPH_" + routePreference.name();
		cachedChunkRoute = route;
		lastCachedRouteTick = gameTime;
		lastRouteTargetChunk = targetChunk;
		lastRouteStartChunk = current;
		lastRouteStartPos = mob.blockPosition();
		cachedChunkRouteIsRecorded = isRecordedRoute(current, route, gameTime);
		record.setChunkRoute(route, targetChunk, gameTime);
		ChunkPos next = record.getNextTravelChunk(current);
		if (next == null || !areAdjacent(current, next) || !planCrossing(current, next, gameTime)) {
			travelFailureStreak++;
			if (shouldProbeUnknownFrontier()
					&& tryExploreUnknownCrossing(record, targetChunk, next, gameTime)) {
				return;
			}
			if (!shouldPreferConstruction()
					&& tryStartVerticalFallback(record, targetChunk, next, gameTime)) {
				travelFailureStreak = 0;
				return;
			}
			if (travelFailureStreak >= MAX_ROUTE_FAILURES_BEFORE_EXPLORE
					&& requestNewLongRangeExploration(record, gameTime)) {
				travelFailureStreak = 0;
				return;
			}
			if (routePreference == RoutePreference.POSITION_EXPLORER
					&& tryExploreUnknownCrossing(record, targetChunk, next, gameTime)) {
				return;
			}
			executor.clear();
			forgetFailedRoute();
			deferFailedTravel(record, targetChunk, gameTime);
		}
	}

	private boolean tryStartVerticalFallback(
			SiegeUnitRecord record,
			ChunkPos targetChunk,
			ChunkPos failedChunk,
			long gameTime
	) {
		if (shouldPreferConstruction() || record == null || targetChunk == null) {
			return false;
		}
		ChunkPos current = mob.chunkPosition();
		BlockPos directTarget = resolveDirectTarget(record);
		BlockPos assigned;
		if (directTarget != null && new ChunkPos(directTarget).equals(current)) {
			assigned = directTarget.immutable();
		} else if (failedChunk != null && areAdjacent(current, failedChunk)) {
			assigned = nearestCrossingPoint(current, failedChunk);
		} else {
			return false;
		}
		ChunkPos assignedChunk = new ChunkPos(assigned);
		if (!assignedChunk.equals(current) && !areAdjacent(current, assignedChunk)) {
			return false;
		}
		if (!assignedChunk.equals(verticalFallbackTargetChunk)
				|| !assigned.equals(verticalFallbackTargetPos)) {
			verticalFallbackAttempted = false;
			verticalFallbackTargetChunk = assignedChunk;
			verticalFallbackTargetPos = assigned;
		}
		if (verticalFallbackAttempted) {
			return false;
		}
		verticalFallbackAttempted = true;
		SiegeCostPathfinder.Result route = SiegeCostPathfinder.findVerticalFallback(mob, assigned);
		if (route == null || route.actions.isEmpty()) {
			return false;
		}
		if (mob.level() instanceof ServerLevel serverLevel) {
			executor.clearCrack(serverLevel, mob);
		}
		executor.setActions(route.actions);
		mob.getNavigation().stop();
		clearSimpleNavigation();
		waypoint = assigned;
		waypointChunk = assignedChunk;
		replannedBlockedWaypoint = false;
		forcedBreachBlock = null;
		debugAlgorithm = "VERTICAL_FALLBACK_" + route.mode.toUpperCase(java.util.Locale.ROOT);
		if (assignedChunk.equals(current)) {
			record.setChunkRoute(List.of(), targetChunk, gameTime);
		} else {
			record.setChunkRoute(List.of(assignedChunk), targetChunk, gameTime);
			armPendingCrossing(current, assignedChunk, route.cost);
		}
		resetStalledTravel(gameTime);
		return true;
	}

	private void resetVerticalFallbackState() {
		verticalFallbackAttempted = false;
		verticalFallbackTargetChunk = null;
		verticalFallbackTargetPos = null;
	}

	private List<ChunkPos> planChunkRoute(
			ChunkPos current,
			ChunkPos targetChunk,
			long gameTime,
			boolean exploration
	) {
		SiegeChunkConnectivityMap map = cluster.getChunkConnectivity();
		if (exploration || routePreference == RoutePreference.POSITION_EXPLORER) {
			List<ChunkPos> frontier = map.planExplorationRoute(
					mob.getRandom(), current, targetChunk, gameTime, EDGE_EXPIRY_TICKS,
					ROUTE_SEARCH_MARGIN);
			if (!frontier.isEmpty()) {
				return frontier;
			}
		}
		List<ChunkPos> recorded = map.planKnownRoute(
				mob.getRandom(), current, targetChunk, gameTime, EDGE_EXPIRY_TICKS,
				ROUTE_SEARCH_MARGIN, ROUTE_MAX_HOPS, ROUTE_TEMPERATURE);
		if (recorded.isEmpty()) {
			List<ChunkPos> frontier = map.planExplorationRoute(
					mob.getRandom(), current, targetChunk, gameTime, EDGE_EXPIRY_TICKS,
					ROUTE_SEARCH_MARGIN);
			if (!frontier.isEmpty()) {
				return frontier;
			}
		} else if (shouldPreferStraightChunkRoute(current, targetChunk, recorded, gameTime)) {
			return recorded;
		} else if (routePreference == RoutePreference.DIRECT && shouldProbeUnknownFrontier()) {
			List<ChunkPos> frontier = map.planExplorationRoute(
					mob.getRandom(), current, targetChunk, gameTime, EDGE_EXPIRY_TICKS,
					ROUTE_SEARCH_MARGIN);
			if (!frontier.isEmpty()) {
				return frontier;
			}
		} else if (routePreference != RoutePreference.BLOCKED_RESEARCH) {
			return recorded;
		}
		if (routePreference == RoutePreference.BLOCKED_RESEARCH
				&& mob.getRandom().nextInt(100) < RESEARCH_HIGH_COST_PROBE_PERCENT) {
			List<ChunkPos> probe = map.planHighCostResearchRoute(
					mob.getRandom(), current, targetChunk, gameTime, EDGE_EXPIRY_TICKS,
					ROUTE_SEARCH_MARGIN);
			if (!probe.isEmpty()) {
				return probe;
			}
		}
		if (!recorded.isEmpty()) {
			return recorded;
		}
		List<ChunkPos> route = map.planRoute(
				mob.getRandom(), current, targetChunk, gameTime, EDGE_EXPIRY_TICKS,
				ROUTE_SEARCH_MARGIN, ROUTE_MAX_HOPS, ROUTE_TEMPERATURE);
		if (route.isEmpty() && routePreference == RoutePreference.BLOCKED_RESEARCH) {
			return map.planRouteIncludingBlocked(
					mob.getRandom(), current, targetChunk, gameTime, EDGE_EXPIRY_TICKS,
					ROUTE_SEARCH_MARGIN, ROUTE_MAX_HOPS, ROUTE_TEMPERATURE);
		}
		return route;
	}

	private boolean shouldProbeUnknownFrontier() {
		return routePreference == RoutePreference.POSITION_EXPLORER
				|| routePreference == RoutePreference.DIRECT
						&& mob.getRandom().nextInt(100) < DIRECT_FRONTIER_PROBE_PERCENT;
	}

	private boolean isRecordedRoute(ChunkPos start, List<ChunkPos> route, long gameTime) {
		ChunkPos previous = start;
		for (ChunkPos next : route) {
			if (!cluster.getChunkConnectivity().isRecordedEdge(previous, next, gameTime, EDGE_EXPIRY_TICKS)) {
				return false;
			}
			previous = next;
		}
		return !route.isEmpty();
	}

	private boolean shouldPreferStraightChunkRoute(
			ChunkPos start,
			ChunkPos target,
			List<ChunkPos> route,
			long gameTime
	) {
		if (routePreference != RoutePreference.DIRECT || route.isEmpty()) {
			return false;
		}
		SiegePathCostConfig cfg = SiegePathCostConfig.get();
		SiegeChunkConnectivityMap map = cluster.getChunkConnectivity();
		ChunkPos previous = start;
		double cost = 0.0D;
		double maxDeviation = 0.0D;
		for (ChunkPos next : route) {
			int edgeScore = map.getScore(previous, next, gameTime, EDGE_EXPIRY_TICKS);
			if (edgeScore >= SiegeChunkConnectivityMap.BLOCKED_SCORE) {
				return false;
			}
			cost += edgeScore;
			maxDeviation = Math.max(
					maxDeviation,
					horizontalDistanceToSegment(next.x, next.z, start.x, start.z, target.x, target.z));
			previous = next;
		}
		return cost <= cfg.chunkStraightCostThreshold
				&& maxDeviation <= cfg.chunkStraightMaxDeviation
				&& mob.getRandom().nextDouble() < cfg.chunkStraightChoiceProbability;
	}

	private boolean tryExploreUnknownCrossing(
			SiegeUnitRecord record,
			ChunkPos targetChunk,
			ChunkPos excludedChunk,
			long gameTime
	) {
		ChunkPos current = mob.chunkPosition();
		SiegeChunkConnectivityMap map = cluster.getChunkConnectivity();
		List<ChunkPos> candidates = new ArrayList<>();
		for (ChunkPos candidate : adjacentChunks(current)) {
			if (candidate.equals(excludedChunk)) {
				continue;
			}
			SiegeChunkConnectivityMap.DebugStatus status = map
					.getDebugEdge(current, candidate, gameTime, EDGE_EXPIRY_TICKS).status();
			if (status == SiegeChunkConnectivityMap.DebugStatus.UNKNOWN
					|| status == SiegeChunkConnectivityMap.DebugStatus.EXPIRED
					|| status == SiegeChunkConnectivityMap.DebugStatus.PRIORITY_UNKNOWN) {
				if (map.isFailureCoolingDown(current, candidate, gameTime)) {
					continue;
				}
				candidates.add(candidate);
			}
		}
		candidates.sort(Comparator
				.comparingInt((ChunkPos candidate) -> map.getDebugEdge(
						current, candidate, gameTime, EDGE_EXPIRY_TICKS).status()
						== SiegeChunkConnectivityMap.DebugStatus.PRIORITY_UNKNOWN ? 0 : 1)
				.thenComparingInt(candidate -> chunkDistance(candidate, targetChunk)));
		forgetFailedRoute();
		for (int attempt = 0; attempt < Math.min(explorationCrossingAttempts(), candidates.size()); attempt++) {
			ChunkPos candidate = candidates.get(attempt);
			record.setChunkRoute(List.of(candidate), targetChunk, gameTime);
			if (planCrossing(current, candidate, gameTime)) {
				return true;
			}
		}
		return false;
	}

	private void deferFailedTravel(SiegeUnitRecord record, ChunkPos targetChunk, long gameTime) {
		debugAlgorithm = "WAIT_RETRY";
		record.deferTravelPlanning(targetChunk, gameTime, SiegePathCostConfig.get().failCooldownTicks);
		waypoint = null;
		waypointChunk = null;
	}

	private void releaseToAssaultExploration(SiegeUnitRecord record, long gameTime) {
		record.enterRecoveryWander();
		forgetFailedRoute();
	}

	private boolean requestNewLongRangeExploration(SiegeUnitRecord record, long gameTime) {
		executor.clear();
		mob.getNavigation().stop();
		boolean reassigned = cluster.requestRecoveryWander(mob);
		if (reassigned) {
			debugAlgorithm = "LONG_RANGE_EXPLORE_REPLAN";
			forgetFailedRoute();
			resetStalledTravel(gameTime);
		}
		return reassigned;
	}

	private static boolean areAdjacent(ChunkPos first, ChunkPos second) {
		return first != null
				&& second != null
				&& Math.abs(first.x - second.x) + Math.abs(first.z - second.z) == 1;
	}

	private static List<ChunkPos> adjacentChunks(ChunkPos chunk) {
		return List.of(
				new ChunkPos(chunk.x + 1, chunk.z),
				new ChunkPos(chunk.x - 1, chunk.z),
				new ChunkPos(chunk.x, chunk.z + 1),
				new ChunkPos(chunk.x, chunk.z - 1));
	}

	private static int chunkDistance(ChunkPos first, ChunkPos second) {
		return Math.abs(first.x - second.x) + Math.abs(first.z - second.z);
	}

	private boolean shouldReuseLocalRoute(BlockPos directTarget, ChunkPos current, ChunkPos targetChunk, long gameTime) {
		if (cachedLocalRoute == null || !directTarget.equals(lastRouteTargetPos)) {
			return false;
		}
		if (cachedLocalWaypoint == null || lastRouteStartPos == null
				|| mob.blockPosition().distSqr(lastRouteStartPos)
						> REUSE_ROUTE_POSITION_EPSILON * REUSE_ROUTE_POSITION_EPSILON) {
			return false;
		}
		if (!targetChunk.equals(lastRouteTargetChunk) || !current.equals(lastRouteStartChunk)) {
			return false;
		}
		return gameTime - lastCachedRouteTick <= REUSE_LOCAL_ROUTE_TICKS;
	}

	private boolean shouldReuseChunkRoute(ChunkPos current, ChunkPos targetChunk, long gameTime) {
		if (cachedChunkRoute.isEmpty()) {
			return false;
		}
		if (!targetChunk.equals(lastRouteTargetChunk) || !current.equals(lastRouteStartChunk)) {
			return false;
		}
		return gameTime - lastCachedRouteTick <= REUSE_CHUNK_ROUTE_TICKS;
	}

	private BlockPos resolveDirectTarget(SiegeUnitRecord record) {
		if (record == null) {
			return null;
		}
		if (record.getTravelMode() == SiegeUnitMode.ATTACK && record.getCurrentChaseId() != null) {
			Entity entity = ((ServerLevel) mob.level()).getEntity(record.getCurrentChaseId());
			if (entity instanceof LivingEntity living
					&& (record.hasLockedAggro()
							? SiegeTargeting.isValidAttackTarget(living)
							: cluster.getState() == SiegeClusterState.FREE
									? SiegeTargeting.isValidAttackTarget(living)
									: SiegeTargeting.isGuard(living))) {
				return living.blockPosition();
			}
		}
		if (record.getTravelMode() == SiegeUnitMode.DESTROY && record.getTrackedBlock() != null) {
			return record.getTrackedBlock();
		}
		return null;
	}

	private boolean tryPlanLocalRoute(
			SiegeUnitRecord record,
			ChunkPos targetChunk,
			BlockPos directTarget,
			long gameTime
	) {
		RouteCandidate candidate;
		if (shouldReuseLocalRoute(directTarget, mob.chunkPosition(), targetChunk, gameTime)) {
			candidate = new RouteCandidate(cachedLocalWaypoint, cachedLocalRoute);
		} else {
			boolean preferConstruction = shouldPreferConstruction();
			candidate = tryLocalRoute(
					targetChunk,
					directTarget,
					gameTime,
					preferConstruction
							? CONSTRUCTION_SMALL_ROUTE_COST_THRESHOLD
							: SMALL_ROUTE_COST_THRESHOLD,
					preferConstruction);
			if (candidate == null) {
				return false;
			}
			cachedLocalRoute = candidate.result;
			cachedLocalWaypoint = candidate.target.immutable();
			lastCachedRouteTick = gameTime;
			lastRouteTargetChunk = targetChunk;
			lastRouteStartChunk = mob.chunkPosition();
			lastRouteStartPos = mob.blockPosition();
			lastRouteTargetPos = directTarget.immutable();
		}

		if (candidate.result.actions.isEmpty()) {
			debugAlgorithm = "LOCAL_IN_REACH";
			record.finishTravel(gameTime);
			return true;
		}
		debugAlgorithm = "LOCAL_" + candidate.result.mode;
		cachedChunkRoute = List.of(new ChunkPos(candidate.target));
		cachedChunkRouteIsRecorded = false;
		replannedBlockedWaypoint = false;
		forcedBreachBlock = null;
		record.setChunkRoute(cachedChunkRoute, targetChunk, gameTime);
		executor.setActions(candidate.result.actions);
		waypoint = candidate.target;
		waypointChunk = new ChunkPos(candidate.target);
		if (areAdjacent(mob.chunkPosition(), waypointChunk)) {
			armPendingCrossing(mob.chunkPosition(), waypointChunk, candidate.result.cost);
		}
		return true;
	}

	private RouteCandidate tryLocalRoute(
			ChunkPos targetChunk,
			BlockPos targetPos,
			long gameTime,
			double maxCost,
			boolean preferConstruction
	) {
		if (targetPos == null || !(mob.level() instanceof ServerLevel)) {
			return null;
		}
		List<RouteCandidate> candidates = new ArrayList<>();
		for (int i = 0; i < localRouteSamples(); i++) {
			BlockPos sample = samplePointAroundTarget(targetPos, i);
			if (!new ChunkPos(sample).equals(targetChunk)) {
				continue;
			}
			SiegeCostPathfinder.Result result = findCachedLocalRoute(sample, gameTime, preferConstruction);
			if (result == null) {
				continue;
			}
			if (result.cost <= maxCost) {
				candidates.add(new RouteCandidate(sample, result));
			}
		}
		SiegeCostPathfinder.Result direct = findCachedLocalRoute(targetPos, gameTime, preferConstruction);
		if (direct != null && direct.cost <= maxCost) {
			candidates.add(new RouteCandidate(targetPos, direct));
		}
		if (!candidates.isEmpty()) {
			return chooseRoute(candidates, LOCAL_ROUTE_TEMPERATURE, true);
		}
		return null;
	}

	private SiegeCostPathfinder.Result findCachedRoute(BlockPos targetPos, long gameTime) {
		return findCachedRoute(targetPos, gameTime, false);
	}

	private SiegeCostPathfinder.Result findCachedRoute(
			BlockPos targetPos,
			long gameTime,
			boolean preferConstruction
	) {
		SiegeRouteCache cache = cluster.getRouteCache();
		if (!preferConstruction) {
			SiegeRouteCache.Lookup cached = cache.get(
					mob.blockPosition(), targetPos, gameTime, PATH_CACHE_TICKS);
			if (cached.present()) {
				return cached.result();
			}
		}
		SiegeCostPathfinder.Result result = SiegeCostPathfinder.findGreedyThenAstar(
				mob, targetPos, preferConstruction);
		if (!preferConstruction) {
			cache.put(mob.blockPosition(), targetPos, gameTime, result);
		}
		return result;
	}

	private SiegeCostPathfinder.Result findCachedLocalRoute(
			BlockPos targetPos,
			long gameTime,
			boolean preferConstruction
	) {
		SiegeRouteCache cache = cluster.getRouteCache();
		if (!preferConstruction) {
			SiegeRouteCache.Lookup cached = cache.get(
					mob.blockPosition(), targetPos, gameTime, PATH_CACHE_TICKS);
			if (cached.present()) {
				return cached.result();
			}
		}
		SiegeCostPathfinder.Result result = SiegeCostPathfinder.findNearby(
				mob, targetPos, SMALL_ROUTE_SEARCH_MARGIN, preferConstruction);
		if (!preferConstruction) {
			cache.put(mob.blockPosition(), targetPos, gameTime, result);
		}
		return result;
	}

	private BlockPos samplePointAroundTarget(BlockPos targetPos, int index) {
		int spread = 2 + index;
		int offsetX = (index % 2 == 0 ? 1 : -1) * ((index / 2) + 1);
		int offsetZ = (index % 2 == 0 ? -1 : 1) * ((index / 2) + 1);
		int x = targetPos.getX() + offsetX * spread;
		int z = targetPos.getZ() + offsetZ * spread;
		int y = mob.level().getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
		return new BlockPos(x, y, z);
	}

	private boolean planCrossing(ChunkPos from, ChunkPos to, long gameTime) {
		boolean preferConstruction = shouldPreferConstruction();
		SiegeChunkConnectivityMap map = cluster.getChunkConnectivity();
		int researchCycle = crossingResearchCycle(from, to);
		SiegeChunkConnectivityMap.DebugStatus edgeStatus = map
				.getDebugEdge(from, to, gameTime, EDGE_EXPIRY_TICKS)
				.status();
		boolean unknownFrontier = edgeStatus == SiegeChunkConnectivityMap.DebugStatus.UNKNOWN
				|| edgeStatus == SiegeChunkConnectivityMap.DebugStatus.EXPIRED
				|| edgeStatus == SiegeChunkConnectivityMap.DebugStatus.PRIORITY_UNKNOWN;
		if (tryStartSimpleNavigation(nearestCrossingPoint(from, to), to, false, gameTime)) {
			return true;
		}
		BlockPos knownEntry = map.getCrossingEntry(
				from, to, gameTime, EDGE_EXPIRY_TICKS);
		if (knownEntry != null && routePreference != RoutePreference.POSITION_EXPLORER) {
			SiegeCostPathfinder.Result knownRoute = findCachedRoute(knownEntry, gameTime, preferConstruction);
			if (knownRoute != null && knownRoute.cost <= crossingCostThreshold()
					&& setCrossingRoute(from, to, new RouteCandidate(knownEntry, knownRoute))) {
				return true;
			}
		}
		if (researchCycle == 0) {
			RouteCandidate nearest = findNearestCrossing(from, to, gameTime, preferConstruction);
			if (nearest != null && setCrossingRoute(from, to, nearest)) {
				return true;
			}
		}
		int researchAttempts = unknownFrontier && routePreference != RoutePreference.BLOCKED_RESEARCH
				? unknownCrossingResearchAttempts()
				: crossingResearchAttempts();
		int samples = unknownFrontier && routePreference != RoutePreference.BLOCKED_RESEARCH
				? unknownCrossingSamples()
				: crossingSamples();
		for (int attempt = 0; attempt < researchAttempts; attempt++) {
			List<RouteCandidate> candidates = new ArrayList<>();
			for (int sample = 0; sample < samples; sample++) {
				BlockPos point = sampleCrossingPoint(from, to, sample, attempt, researchCycle);
				SiegeCostPathfinder.Result result = findCachedRoute(point, gameTime, preferConstruction);
				if (result != null && result.cost <= crossingCostThreshold()) {
					candidates.add(new RouteCandidate(point, result));
				}
			}
			if (candidates.isEmpty()) {
				continue;
			}
			RouteCandidate selected = chooseRoute(candidates, CROSSING_ROUTE_TEMPERATURE, false);
			if (setCrossingRoute(from, to, selected)) {
				return true;
			}
		}
		advanceCrossingResearchCycle(from, to);
		return false;
	}

	private RouteCandidate findNearestCrossing(
			ChunkPos from,
			ChunkPos to,
			long gameTime,
			boolean preferConstruction
	) {
		BlockPos point = nearestCrossingPoint(from, to);
		SiegeCostPathfinder.Result result = findCachedRoute(point, gameTime, preferConstruction);
		return result != null && result.cost <= crossingCostThreshold()
				? new RouteCandidate(point, result)
				: null;
	}

	private int crossingCostThreshold() {
		if (shouldPreferConstruction()) {
			return routePreference == RoutePreference.BLOCKED_RESEARCH
					? CONSTRUCTION_RESEARCH_CROSSING_COST_THRESHOLD
					: CONSTRUCTION_CROSSING_COST_THRESHOLD;
		}
		return routePreference == RoutePreference.BLOCKED_RESEARCH
				? RESEARCH_CROSSING_COST_THRESHOLD
				: CROSSING_COST_THRESHOLD;
	}

	private boolean setCrossingRoute(ChunkPos from, ChunkPos to, RouteCandidate candidate) {
		if (candidate.result.actions.isEmpty() && !mob.chunkPosition().equals(to)) {
			return false;
		}
		replannedBlockedWaypoint = false;
		forcedBreachBlock = null;
		executor.setActions(candidate.result.actions);
		debugAlgorithm = "CROSSING_" + candidate.result.mode;
		waypoint = candidate.target;
		waypointChunk = to;
		armPendingCrossing(from, to, candidate.result.cost);
		return true;
	}

	private BlockPos nearestCrossingPoint(ChunkPos from, ChunkPos to) {
		int entryDepth = SiegePathCostConfig.get().mineReachXz + 1;
		int x = mob.blockPosition().getX();
		int z = mob.blockPosition().getZ();
		if (to.x < from.x) {
			x = to.getMaxBlockX() - entryDepth;
		} else if (to.x > from.x) {
			x = to.getMinBlockX() + entryDepth;
		} else if (to.z < from.z) {
			z = to.getMaxBlockZ() - entryDepth;
		} else {
			z = to.getMinBlockZ() + entryDepth;
		}
		x = Math.max(to.getMinBlockX() + 1, Math.min(to.getMaxBlockX() - 1, x));
		z = Math.max(to.getMinBlockZ() + 1, Math.min(to.getMaxBlockZ() - 1, z));
		return new BlockPos(x, clampCrossingY((ServerLevel) mob.level(), mob.blockPosition().getY()), z);
	}

	private void recordLocalCrossing(ChunkPos from, ChunkPos to, double cost, long gameTime) {
		if (from != null && to != null && !from.equals(to)) {
			armPendingCrossing(from, to, cost);
		}
	}

	private void armPendingCrossing(ChunkPos from, ChunkPos to, double cost) {
		cluster.armPendingCrossing(
				mob.getUUID(),
				from,
				to,
				cost,
				CROSSING_COST_THRESHOLD,
				waypoint);
	}

	private BlockPos sampleCrossingPoint(
			ChunkPos from,
			ChunkPos to,
			int sample,
			int attempt,
			int researchCycle
	) {
		if (sample >= crossingBoundarySamples()) {
			return samplePoint(to, attempt);
		}
		int lane = 1 + Math.floorMod(sample + attempt * 5 + researchCycle * 3, 14);
		ServerLevel level = (ServerLevel) mob.level();
		int entryDepth = SiegePathCostConfig.get().mineReachXz + 1;
		int x = to.getMinBlockX() + entryDepth;
		int z = to.getMinBlockZ() + lane;
		if (to.x < from.x) {
			x = to.getMaxBlockX() - entryDepth;
		} else if (to.x > from.x) {
			x = to.getMinBlockX() + entryDepth;
		} else if (to.z < from.z) {
			z = to.getMaxBlockZ() - entryDepth;
			x = to.getMinBlockX() + lane;
		}
		if (to.z > from.z) {
			z = to.getMinBlockZ() + entryDepth;
			x = to.getMinBlockX() + lane;
		}

		int y;
		if (sample < CROSSING_BOUNDARY_SAMPLES) {
			int[] lowOffsets = { 0, -1, 1, -2, 2 };
			int offset = lowOffsets[Math.floorMod(sample + attempt * 2 + researchCycle, lowOffsets.length)];
			y = mob.blockPosition().getY() + offset;
		} else {
			int surface = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
			int currentY = mob.blockPosition().getY();
			y = sample % 2 == 0 ? surface : currentY;
		}
		return new BlockPos(x, clampCrossingY(level, y), z);
	}

	private static int clampCrossingY(ServerLevel level, int y) {
		return Math.max(level.getMinY() + 1, Math.min(level.getMaxY() - 2, y));
	}

	private BlockPos samplePoint(ChunkPos chunk, int attempt) {
		ServerLevel level = (ServerLevel) mob.level();
		int x = chunk.getMinBlockX() + 1 + mob.getRandom().nextInt(14);
		int z = chunk.getMinBlockZ() + 1 + mob.getRandom().nextInt(14);
		int surface = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
		int currentY = mob.blockPosition().getY();
		int y = attempt % 2 == 0 ? surface : currentY + (attempt % 3 - 1) * 2;
		return new BlockPos(x, y, z);
	}

	private RouteCandidate chooseRoute(
			List<RouteCandidate> candidates,
			double temperature,
			boolean preferStraight
	) {
		if (candidates.size() == 1) {
			return candidates.get(0);
		}
		if (preferStraight
				&& mob.getRandom().nextDouble() < SiegePathCostConfig.get().localStraightChoiceProbability) {
			RouteCandidate straight = candidates.stream()
					.filter(this::isLowCostNearlyStraightLocalRoute)
					.min(Comparator.comparingDouble(candidate -> candidate.result.cost))
					.orElse(null);
			if (straight != null) {
				return straight;
			}
		}
		double bestCost = candidates.stream()
				.mapToDouble(candidate -> candidate.result.cost)
				.min()
				.orElse(0.0D);
		double safeTemperature = Math.max(1.0D, temperature);
		double totalWeight = 0.0D;
		for (RouteCandidate candidate : candidates) {
			totalWeight += Math.exp(-(candidate.result.cost - bestCost) / safeTemperature);
		}
		double roll = mob.getRandom().nextDouble() * totalWeight;
		for (RouteCandidate candidate : candidates) {
			roll -= Math.exp(-(candidate.result.cost - bestCost) / safeTemperature);
			if (roll <= 0.0D) {
				return candidate;
			}
		}
		return candidates.get(candidates.size() - 1);
	}

	private boolean isLowCostNearlyStraightLocalRoute(RouteCandidate candidate) {
		SiegePathCostConfig cfg = SiegePathCostConfig.get();
		if (candidate.result.cost > cfg.localStraightCostThreshold) {
			return false;
		}
		if (!candidate.result.actions.isEmpty()
				&& candidate.result.actions.stream().noneMatch(action -> action.type() == BreachAction.Type.WALK)) {
			return false;
		}
		BlockPos start = mob.blockPosition();
		double maxDeviation = 0.0D;
		for (BreachAction action : candidate.result.actions) {
			if (action.type() == BreachAction.Type.WALK) {
				BlockPos point = action.pos();
				maxDeviation = Math.max(
						maxDeviation,
						horizontalDistanceToSegment(
								point.getX(), point.getZ(),
								start.getX(), start.getZ(),
								candidate.target.getX(), candidate.target.getZ()));
			}
		}
		return maxDeviation <= cfg.localStraightMaxDeviation;
	}

	private static double horizontalDistanceToSegment(
			double pointX,
			double pointZ,
			double startX,
			double startZ,
			double endX,
			double endZ
	) {
		double deltaX = endX - startX;
		double deltaZ = endZ - startZ;
		double lengthSq = deltaX * deltaX + deltaZ * deltaZ;
		if (lengthSq <= 1.0E-6D) {
			return Math.hypot(pointX - startX, pointZ - startZ);
		}
		double projection = ((pointX - startX) * deltaX + (pointZ - startZ) * deltaZ) / lengthSq;
		double clamped = Math.max(0.0D, Math.min(1.0D, projection));
		double closestX = startX + clamped * deltaX;
		double closestZ = startZ + clamped * deltaZ;
		return Math.hypot(pointX - closestX, pointZ - closestZ);
	}

	private boolean shouldPreferConstruction() {
		return SiegeAiHelper.prefersConstruction(mob);
	}

	private int localRouteSamples() {
		return shouldPreferConstruction() ? CONSTRUCTION_SMALL_ROUTE_SAMPLES : SMALL_ROUTE_SAMPLES;
	}

	private int crossingSamples() {
		return shouldPreferConstruction() ? CONSTRUCTION_CROSSING_SAMPLES : CROSSING_SAMPLES;
	}

	private int crossingBoundarySamples() {
		return shouldPreferConstruction()
				? CONSTRUCTION_CROSSING_BOUNDARY_SAMPLES
				: CROSSING_BOUNDARY_SAMPLES;
	}

	private int crossingResearchAttempts() {
		return shouldPreferConstruction()
				? CONSTRUCTION_CROSSING_RESEARCH_ATTEMPTS
				: CROSSING_RESEARCH_ATTEMPTS;
	}

	private int unknownCrossingSamples() {
		return shouldPreferConstruction()
				? CONSTRUCTION_UNKNOWN_CROSSING_SAMPLES
				: UNKNOWN_CROSSING_SAMPLES;
	}

	private int unknownCrossingResearchAttempts() {
		return shouldPreferConstruction()
				? CONSTRUCTION_UNKNOWN_CROSSING_RESEARCH_ATTEMPTS
				: UNKNOWN_CROSSING_RESEARCH_ATTEMPTS;
	}

	private int explorationCrossingAttempts() {
		return shouldPreferConstruction()
				? CONSTRUCTION_EXPLORATION_CROSSING_ATTEMPTS
				: EXPLORATION_CROSSING_ATTEMPTS;
	}

	private void forgetFailedRoute() {
		SiegeRouteCache cache = cluster.getRouteCache();
		cache.invalidateFrom(mob.blockPosition());
		cache.invalidateFrom(lastRouteStartPos);
		cachedChunkRoute = List.of();
		cachedLocalWaypoint = null;
		cachedLocalRoute = null;
		replannedBlockedWaypoint = false;
		forcedBreachBlock = null;
		cluster.clearPendingCrossing(mob.getUUID());
		lastCachedRouteTick = 0L;
		lastRouteTargetChunk = null;
		lastRouteTargetPos = null;
		lastRouteStartChunk = null;
		lastRouteStartPos = null;
		waypoint = null;
		waypointChunk = null;
		cachedChunkRouteIsRecorded = false;
		simpleNavigationFailedTarget = null;
		simpleNavigationRetryAfterTick = 0L;
	}

	private int crossingResearchCycle(ChunkPos from, ChunkPos to) {
		return crossingResearchCycles.computeIfAbsent(
				new CrossingKey(from, to), ignored -> initialCrossingResearchCycle(from, to));
	}

	private void advanceCrossingResearchCycle(ChunkPos from, ChunkPos to) {
		if (!areAdjacent(from, to)) {
			return;
		}
		CrossingKey key = new CrossingKey(from, to);
		crossingResearchCycles.put(key, Math.floorMod(crossingResearchCycle(from, to) + 1, CROSSING_RESEARCH_CYCLES));
	}

	private int initialCrossingResearchCycle(ChunkPos from, ChunkPos to) {
		long mixed = mob.getUUID().getMostSignificantBits()
				^ mob.getUUID().getLeastSignificantBits()
				^ ((long) from.x * 0x9E3779B97F4A7C15L)
				^ ((long) from.z * 0xC2B2AE3D27D4EB4FL)
				^ ((long) to.x * 0x165667B19E3779F9L)
				^ ((long) to.z * 0x85EBCA77C2B2AE63L);
		return Math.floorMod((int) (mixed ^ (mixed >>> 32)), CROSSING_RESEARCH_CYCLES);
	}

	private record RouteCandidate(BlockPos target, SiegeCostPathfinder.Result result) {
	}

	private enum RoutePreference {
		DIRECT,
		POSITION_EXPLORER,
		BLOCKED_RESEARCH
	}

	private static RoutePreference chooseRoutePreference(Mob mob) {
		long mixedUuid = mob.getUUID().getMostSignificantBits() ^ mob.getUUID().getLeastSignificantBits();
		int bucket = Math.floorMod((int) (mixedUuid ^ (mixedUuid >>> 32)), 100);
		if (bucket < DIRECT_ROUTE_PERCENT) {
			return RoutePreference.DIRECT;
		}
		return bucket < POSITION_EXPLORER_PERCENT
				? RoutePreference.POSITION_EXPLORER
				: RoutePreference.BLOCKED_RESEARCH;
	}

	private record CrossingKey(ChunkPos from, ChunkPos to) {
	}

	private SiegeUnitRecord getRecord() {
		if (cluster.isDisbanded() || !(mob.level() instanceof ServerLevel)) {
			return null;
		}
		SiegeUnitRecord record = cluster.getUnit(mob);
		return record != null
				&& cluster.isSquadLeader(mob)
				&& (record.getMode() == SiegeUnitMode.TRAVEL || record.isRecoveryWanderRequested())
				? record
				: null;
	}

	private ChunkPos targetChunk(SiegeUnitRecord record) {
		if (record.getExplorationTargetChunk() != null) {
			return record.getExplorationTargetChunk();
		}
		if (record.getTravelMode() == SiegeUnitMode.ATTACK) {
			Entity entity = ((ServerLevel) mob.level()).getEntity(record.getCurrentChaseId());
			if (entity instanceof LivingEntity living
					&& (cluster.getState() == SiegeClusterState.FREE
							? SiegeTargeting.isValidAttackTarget(living)
							: SiegeTargeting.isGuard(living))) {
				record.rememberChaseTarget(living);
				return living.chunkPosition();
			}
			if (entity == null && record.getLastChaseTargetPos() != null) {
				return new ChunkPos(record.getLastChaseTargetPos());
			}
			return null;
		}
		if (record.getTravelMode() == SiegeUnitMode.DESTROY && record.getTrackedBlock() != null) {
			return new ChunkPos(record.getTrackedBlock());
		}
		return null;
	}
}
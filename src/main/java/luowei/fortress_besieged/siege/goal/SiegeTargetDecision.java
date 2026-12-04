package luowei.fortress_besieged.siege.goal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import luowei.fortress_besieged.FortressBesieged;
import luowei.fortress_besieged.siege.SiegeCluster;
import luowei.fortress_besieged.siege.SiegeClusterState;
import luowei.fortress_besieged.siege.SiegeUnitMode;
import luowei.fortress_besieged.siege.SiegeUnitRecord;
import luowei.fortress_besieged.siege.path.SiegeChunkConnectivityMap;
import luowei.fortress_besieged.siege.path.SiegeCostPathfinder;
import luowei.fortress_besieged.siege.pbs.PbsTerritoryAdapter;
import luowei.fortress_besieged.siege.targeting.SiegeTargeting;

/**
 * IDLE 态目标决策（统一规则，详见 docs/siege-cluster.md）：
 * <ol>
 *   <li>自身附近 3×3（9 区块）内有守卫（铁傀儡/雪傀儡/驯服狼/{@code defenders} 标签）：总是优先打最近那个。</li>
 *   <li>附近没有守卫：只要追击中心范围内有更远处的守卫，就按距离衰减抽样一个并追击。</li>
 *   <li>长时间找不到目标时请求 RECOVERY_WANDER；没有可追击守卫时不会因为附近有可破块而进入 DESTROY。</li>
 * </ol>
 */
public final class SiegeTargetDecision {
	/** IDLE 重新搜敌间隔（tick）。 */
	public static final int DECISION_INTERVAL_TICKS = 1;
	/** AABB 搜敌半径下限 */
	public static final double MIN_SCAN_RANGE = 16.0D;
	/** AABB 搜敌半径上限 */
	public static final double MAX_SCAN_RANGE = 40.0D;
	/** 选块 / FREE 判定：中心区块 Chebyshev 半径 1（3×3，含对角） */
	public static final int BREAKABLE_CHUNK_RADIUS = 1;
	/** 自身附近守卫搜索：Chebyshev 半径 1（3×3 = 9 区块） */
	public static final int GUARD_NEAR_CHUNK_RADIUS = 1;
	/** 远处守卫按距离衰减抽样的尺度（格）：距离越过这个尺度，被选中概率越低 */
	private static final double FAR_GUARD_DISTANCE_SCALE = 16.0D;
	/** 连续 30 秒找不到目标后才进入恢复漫游，期间持续保持 IDLE 搜敌。 */
	private static final int TARGET_SEARCH_RECOVERY_TICKS = 20 * 30;
	/** 限时挖掘时长：15 秒 */
	public static final int MINE_SESSION_TICKS = 15 * 20;
	/** 高于此值的区块路线会触发附近替代目标评估。 */
	public static final int TARGET_CHUNK_COST_THRESHOLD = 1800;
	/** 高于此值的 32 格内路线会触发附近替代目标评估。 */
	public static final double TARGET_LOCAL_COST_THRESHOLD = 256.0D;
	private static final int TARGET_REVIEW_RADIUS = 32;
	private static final double TARGET_REVIEW_RADIUS_SQ = TARGET_REVIEW_RADIUS * TARGET_REVIEW_RADIUS;
	private static final int TARGET_ROUTE_EXPIRY_TICKS = 12000;
	private static final int TARGET_ROUTE_SEARCH_MARGIN = 32;
	private static final int TARGET_LOCAL_SEARCH_MARGIN = 8;
	private static final int MAX_ALTERNATIVE_TARGETS = 16;

	private SiegeTargetDecision() {
	}

	/**
	 * 在 ASSAULT 下从 IDLE 尝试转换到 ATTACK，见类注释的统一规则。
	 *
	 * @return 是否已离开 IDLE
	 */
	public static boolean tryDecideFromIdle(Mob mob, SiegeCluster cluster) {
		if (mob == null || cluster == null || cluster.isDisbanded()) {
			return false;
		}
		if (cluster.getState() != SiegeClusterState.ASSAULT
				&& cluster.getState() != SiegeClusterState.FREE) {
			return false;
		}
		if (!(mob.level() instanceof ServerLevel serverLevel)) {
			return false;
		}
		SiegeUnitRecord record = cluster.getUnit(mob);
		if (record == null || record.getMode() != SiegeUnitMode.IDLE) {
			return false;
		}

		long gameTime = serverLevel.getGameTime();
		if (cluster.getState() == SiegeClusterState.FREE) {
			List<LivingEntity> targets = cluster.findFriendlyInChunkRadius(
					cluster.getChaseCenter(), SiegeCluster.FREE_CHASE_RADIUS);
			int rawTargets = targets.size();
			targets.removeIf(target -> record.isChaseTargetSuppressed(target.getUUID(), gameTime));
			int suppressedTargets = rawTargets - targets.size();
			LivingEntity target = nearestByDistance(mob, targets);
			if (target != null) {
				assignAttackObjective(record, mob, target);
				logIdleDecision(
						mob,
						cluster,
						"ATTACK_FREE_TARGET",
						null,
						"FREE_ZONE_SCAN",
						rawTargets,
						suppressedTargets,
						0,
						0);
				return true;
			}
			mob.setTarget(null);
			if (record.noteTargetSearchFailure(gameTime, TARGET_SEARCH_RECOVERY_TICKS)) {
				record.requestRecoveryWander();
				logIdleDecision(
						mob,
						cluster,
						"RECOVERY_WANDER",
						null,
						rawTargets == 0 ? "NO_TARGET_IN_FREE_ZONE" : "ALL_FREE_TARGETS_SUPPRESSED",
						rawTargets,
						suppressedTargets,
						0,
						0);
			} else {
				logIdleDecision(
						mob,
						cluster,
						"IDLE",
						null,
						rawTargets == 0 ? "NO_TARGET_IN_FREE_ZONE" : "ALL_FREE_TARGETS_SUPPRESSED",
						rawTargets,
						suppressedTargets,
						0,
						0);
			}
			return false;
		}
		List<LivingEntity> nearGuards = cluster.findGuardsInChunkRadius(
				mob.chunkPosition(), GUARD_NEAR_CHUNK_RADIUS);
		int rawNearGuards = nearGuards.size();
		nearGuards.removeIf(guard -> record.isChaseTargetSuppressed(guard.getUUID(), gameTime));
		int suppressedNearGuards = rawNearGuards - nearGuards.size();
		LivingEntity nearGuard = nearestByDistance(mob, nearGuards);
		if (nearGuard != null) {
			assignAttackObjective(record, mob, nearGuard);
			logIdleDecision(
					mob,
					cluster,
					"ATTACK_NEAR_GUARD",
					null,
					"NEAR_GUARD_SCAN",
					rawNearGuards,
					suppressedNearGuards,
					0,
					0);
			return true;
		}

		List<LivingEntity> farGuards = cluster.findGuardsInChunkRadius(
				cluster.getChaseCenter(), SiegeCluster.FREE_CHASE_RADIUS);
		int rawFarGuards = farGuards.size();
		farGuards.removeIf(guard -> record.isChaseTargetSuppressed(guard.getUUID(), gameTime));
		int suppressedFarGuards = rawFarGuards - farGuards.size();
		if (!farGuards.isEmpty()) {
			LivingEntity farGuard = sampleByDistanceDecay(mob, farGuards);
			if (farGuard != null) {
				assignAttackObjective(record, mob, farGuard);
				logIdleDecision(
						mob,
						cluster,
						"ATTACK_FAR_GUARD",
						null,
						"FAR_GUARD_SCAN",
						rawNearGuards,
						suppressedNearGuards,
						rawFarGuards,
						suppressedFarGuards);
				return true;
			}
		}
		mob.setTarget(null);
		String searchReason = rawNearGuards == 0 && rawFarGuards == 0
				? "NO_GUARD_IN_SCAN_ZONES"
				: "ALL_GUARDS_SUPPRESSED_OR_FILTERED";
		if (record.noteTargetSearchFailure(gameTime, TARGET_SEARCH_RECOVERY_TICKS)) {
			record.requestRecoveryWander();
			logIdleDecision(
					mob,
					cluster,
					"RECOVERY_WANDER",
					null,
					searchReason,
					rawNearGuards,
					suppressedNearGuards,
					rawFarGuards,
					suppressedFarGuards);
		} else {
			logIdleDecision(
					mob,
					cluster,
					"IDLE",
					null,
					searchReason,
					rawNearGuards,
					suppressedNearGuards,
					rawFarGuards,
					suppressedFarGuards);
		}
		return false;
	}

	/**
	 * 高代价目标附近存在更容易到达的同类目标时，替换当前 ATTACK/DESTROY 目标。
	 */
	public static boolean tryReplaceWithLowerCostTarget(
			Mob mob,
			SiegeCluster cluster,
			SiegeUnitRecord record
	) {
		return tryReplaceWithLowerCostTarget(mob, cluster, record, false);
	}

	/** 卡住恢复时只接受更近且到达代价更低的替代目标。 */
	public static boolean tryReplaceWithCloserLowerCostTarget(
			Mob mob,
			SiegeCluster cluster,
			SiegeUnitRecord record
	) {
		return tryReplaceWithLowerCostTarget(mob, cluster, record, true);
	}

	private static boolean tryReplaceWithLowerCostTarget(
			Mob mob,
			SiegeCluster cluster,
			SiegeUnitRecord record,
			boolean requireCloser
	) {
		if (mob == null || cluster == null || record == null
				|| !(mob.level() instanceof ServerLevel level)
				|| !isAttackOrDestroyObjective(record)) {
			return false;
		}
		if (record.hasLockedAggro()) {
			return false;
		}
		SiegeUnitMode objectiveMode = objectiveMode(record);
		if (objectiveMode == SiegeUnitMode.ATTACK) {
			LivingEntity current = resolveCurrentAttackTarget(level, cluster, record);
			if (current == null) {
				return false;
			}
			ObjectiveCost currentCost = measureCost(mob, cluster, current.blockPosition());
			if (!currentCost.isExpensive()) {
				return false;
			}
			List<LivingEntity> candidates = level.getEntitiesOfClass(
					LivingEntity.class,
					mob.getBoundingBox().inflate(TARGET_REVIEW_RADIUS, TARGET_REVIEW_RADIUS * 0.5D, TARGET_REVIEW_RADIUS),
					entity -> entity != current
							&& SiegeTargeting.isValidAttackTarget(entity)
							&& (cluster.getState() != SiegeClusterState.ASSAULT
									|| SiegeTargeting.isGuard(entity))
							&& cluster.isInWarningZone(entity)
							&& mob.distanceToSqr(entity) <= TARGET_REVIEW_RADIUS_SQ);
			candidates.sort(Comparator.comparingDouble(mob::distanceToSqr));
			for (LivingEntity candidate : candidates.subList(0, Math.min(MAX_ALTERNATIVE_TARGETS, candidates.size()))) {
				if (requireCloser && mob.distanceToSqr(candidate) >= mob.distanceToSqr(current)) {
					continue;
				}
				ObjectiveCost candidateCost = measureCost(mob, cluster, candidate.blockPosition());
				if (isLowerCost(currentCost, candidateCost)) {
					assignAttackObjective(record, mob, candidate);
					logIdleDecision(mob, cluster, "REPLACE_HIGH_COST_ATTACK", null);
					return true;
				}
			}
			return false;
		}

		BlockPos current = record.getTrackedBlock();
		if (current == null || !PbsTerritoryAdapter.isPlayerPlacedBlock(level, current)) {
			return false;
		}
		ObjectiveCost currentCost = measureCost(mob, cluster, current);
		if (!currentCost.isExpensive()) {
			return false;
		}
		List<BlockPos> candidates = collectBreakables(level, mob.chunkPosition(), 2).stream()
				.filter(candidate -> !candidate.equals(current))
				.filter(candidate -> mob.distanceToSqr(
						candidate.getX() + 0.5D,
						candidate.getY() + 0.5D,
						candidate.getZ() + 0.5D) <= TARGET_REVIEW_RADIUS_SQ)
				.filter(candidate -> !requireCloser || mob.distanceToSqr(
						candidate.getX() + 0.5D,
						candidate.getY() + 0.5D,
						candidate.getZ() + 0.5D) < mob.distanceToSqr(
							current.getX() + 0.5D,
							current.getY() + 0.5D,
							current.getZ() + 0.5D))
				.filter(candidate -> cluster == null || !cluster.isTrackedBlockByOther(candidate, mob.getUUID()))
				.sorted(Comparator.comparingDouble(candidate -> mob.distanceToSqr(
						candidate.getX() + 0.5D,
						candidate.getY() + 0.5D,
						candidate.getZ() + 0.5D)))
				.limit(MAX_ALTERNATIVE_TARGETS)
				.toList();
		for (BlockPos candidate : candidates) {
			ObjectiveCost candidateCost = measureCost(mob, cluster, candidate);
			if (isLowerCost(currentCost, candidateCost)) {
				assignMiningObjective(record, mob, candidate, level.getGameTime());
				logIdleDecision(mob, cluster, "REPLACE_HIGH_COST_DESTROY", candidate);
				return true;
			}
		}
		return false;
	}

	private static boolean isAttackOrDestroyObjective(SiegeUnitRecord record) {
		SiegeUnitMode mode = objectiveMode(record);
		return mode == SiegeUnitMode.ATTACK || mode == SiegeUnitMode.DESTROY;
	}

	private static SiegeUnitMode objectiveMode(SiegeUnitRecord record) {
		return record.getMode() == SiegeUnitMode.TRAVEL ? record.getTravelMode() : record.getMode();
	}

	private static void assignAttackObjective(SiegeUnitRecord record, Mob mob, LivingEntity target) {
		record.clearChaseTargetSuppression(target.getUUID());
		if (mob.chunkPosition().equals(target.chunkPosition())) {
			record.assignAttack(target);
			mob.setTarget(target);
			return;
		}
		record.assignTravelToAttack(target);
		mob.setTarget(null);
	}

	/** 限时挖掘：同区块直接开挖，否则先 TRAVEL，到达后由 {@link SiegeUnitRecord#finishTravel} 补上到点时间。 */
	private static void assignMiningObjective(SiegeUnitRecord record, Mob mob, BlockPos block, long gameTime) {
		if (mob.chunkPosition().equals(new ChunkPos(block))) {
			record.assignTimedMining(block, gameTime + MINE_SESSION_TICKS);
		} else {
			record.assignTravelToDestroy(block, MINE_SESSION_TICKS);
		}
		mob.setTarget(null);
	}

	private static LivingEntity resolveCurrentAttackTarget(
			ServerLevel level,
			SiegeCluster cluster,
			SiegeUnitRecord record
	) {
		if (record.getCurrentChaseId() == null) {
			return null;
		}
		var entity = level.getEntity(record.getCurrentChaseId());
		return entity instanceof LivingEntity living
				&& SiegeTargeting.isValidAttackTarget(living)
				&& (cluster.getState() != SiegeClusterState.ASSAULT || SiegeTargeting.isGuard(living))
				? living
				: null;
	}

	private static ObjectiveCost measureCost(Mob mob, SiegeCluster cluster, BlockPos target) {
		ChunkPos currentChunk = mob.chunkPosition();
		ChunkPos targetChunk = new ChunkPos(target);
		int chunkCost = cluster.getChunkConnectivity().estimateRouteCost(
				currentChunk,
				targetChunk,
				mob.level().getGameTime(),
				TARGET_ROUTE_EXPIRY_TICKS,
				TARGET_ROUTE_SEARCH_MARGIN);
		double localCost = Double.POSITIVE_INFINITY;
		if (mob.distanceToSqr(
				target.getX() + 0.5D,
				target.getY() + 0.5D,
				target.getZ() + 0.5D) <= TARGET_REVIEW_RADIUS_SQ) {
			SiegeCostPathfinder.Result result = SiegeCostPathfinder.findNearby(
					mob, target, TARGET_LOCAL_SEARCH_MARGIN, false);
			if (result != null) {
				localCost = result.cost;
			}
		}
		return new ObjectiveCost(chunkCost, localCost);
	}

	private static boolean isLowerCost(ObjectiveCost current, ObjectiveCost candidate) {
		boolean chunkExpensive = current.chunkCost > TARGET_CHUNK_COST_THRESHOLD;
		boolean localExpensive = current.localCost > TARGET_LOCAL_COST_THRESHOLD;
		if (chunkExpensive && localExpensive) {
			double currentScore = Math.max(
					current.chunkCost / (double) TARGET_CHUNK_COST_THRESHOLD,
					current.localCost / TARGET_LOCAL_COST_THRESHOLD);
			double candidateScore = Math.max(
					candidate.chunkCost / (double) TARGET_CHUNK_COST_THRESHOLD,
					candidate.localCost / TARGET_LOCAL_COST_THRESHOLD);
			return candidateScore < currentScore - 0.1D;
		}
		if (chunkExpensive) {
			return candidate.chunkCost < current.chunkCost
					&& candidate.chunkCost < SiegeChunkConnectivityMap.BLOCKED_SCORE;
		}
		return localExpensive
				&& candidate.localCost < current.localCost
				&& Double.isFinite(candidate.localCost);
	}

	/** 候选里直线距离最近的一个；候选为空返回 {@code null}。 */
	private static LivingEntity nearestByDistance(Mob mob, List<LivingEntity> candidates) {
		LivingEntity best = null;
		double bestDist = Double.MAX_VALUE;
		for (LivingEntity entity : candidates) {
			double dist = mob.distanceToSqr(entity);
			if (dist < bestDist) {
				bestDist = dist;
				best = entity;
			}
		}
		return best;
	}

	/**
	 * 按距离衰减抽样一个候选：{@code weight = 1 / (1 + (dist / FAR_GUARD_DISTANCE_SCALE)^2)}，
	 * 越远权重越低，不做硬截断。
	 */
	private static LivingEntity sampleByDistanceDecay(Mob mob, List<LivingEntity> candidates) {
		if (candidates == null || candidates.isEmpty()) {
			return null;
		}
		double[] weights = new double[candidates.size()];
		double totalWeight = 0.0D;
		for (int i = 0; i < candidates.size(); i++) {
			double dist = Math.sqrt(mob.distanceToSqr(candidates.get(i)));
			double scaled = dist / FAR_GUARD_DISTANCE_SCALE;
			double weight = 1.0D / (1.0D + scaled * scaled);
			weights[i] = weight;
			totalWeight += weight;
		}
		if (totalWeight <= 0.0D) {
			return candidates.get(0);
		}
		double roll = mob.getRandom().nextDouble() * totalWeight;
		for (int i = 0; i < candidates.size(); i++) {
			roll -= weights[i];
			if (roll <= 0.0D) {
				return candidates.get(i);
			}
		}
		return candidates.get(candidates.size() - 1);
	}

	public static LivingEntity findNearestAttackTarget(Mob mob, ServerLevel level) {
		return findNearestAttackTarget(mob, level, null);
	}

	/** 无普通攻击目标时，恢复阶段使用的最近在线玩家兜底目标。 */
	public static Player findNearestPlayerTarget(Mob mob, ServerLevel level) {
		if (mob == null || level == null) {
			return null;
		}
		Player nearest = null;
		double nearestDistance = Double.MAX_VALUE;
		for (Player player : level.players()) {
			if (!SiegeTargeting.isValidAttackTarget(player)) {
				continue;
			}
			double distance = mob.distanceToSqr(player);
			if (distance < nearestDistance) {
				nearest = player;
				nearestDistance = distance;
			}
		}
		return nearest;
	}

	/**
	 * 最近可攻击目标。{@code cluster} 非空时还要求目标在该集群中心 7×7 内。
	 */
	public static LivingEntity findNearestAttackTarget(Mob mob, ServerLevel level, SiegeCluster cluster) {
		double range = scanRange(mob);
		AABB box = mob.getBoundingBox().inflate(range, range * 0.5D, range);
		List<LivingEntity> found = level.getEntitiesOfClass(
				LivingEntity.class,
				box,
				SiegeTargeting::isValidAttackTarget);
		LivingEntity best = null;
		double bestDist = Double.MAX_VALUE;
		for (LivingEntity entity : found) {
			if (cluster != null && !cluster.isInWarningZone(entity)) {
				continue;
			}
			double dist = mob.distanceToSqr(entity);
			if (dist < bestDist) {
				bestDist = dist;
				best = entity;
			}
		}
		return best;
	}

	/**
	 * 以怪当前所在 chunk 为中心（3×3，含对角）收集 PBS 可破放置块，选距该怪最近的一块。
	 * 优先跳过已被其他单位占用的格；若全部占用则暂不分配，避免所有单位锁定同一块。
	 */
	public static BlockPos findNearestBreakableNear(ServerLevel level, SiegeCluster cluster, Mob mob) {
		if (level == null || mob == null) {
			return null;
		}
		List<BlockPos> candidates = collectBreakables(level, mob.chunkPosition());
		UUID selfId = mob.getUUID();
		Vec3 from = mob.position();
		BlockPos bestFree = null;
		double bestFreeDist = Double.MAX_VALUE;
		for (BlockPos pos : candidates) {
			double dist = from.distanceToSqr(pos.getX() + 0.5D, pos.getY() + 0.5D, pos.getZ() + 0.5D);
			if (cluster != null && cluster.isTrackedBlockByOther(pos, selfId)) {
				continue;
			}
			if (dist < bestFreeDist) {
				bestFreeDist = dist;
				bestFree = pos;
			}
		}
		return bestFree;
	}

	/** {@code centerChunk} 的 3×3（含对角）内是否还有可破 PBS 放置块。 */
	public static boolean hasAnyBreakable(ServerLevel level, ChunkPos centerChunk) {
		return !collectBreakables(level, centerChunk).isEmpty();
	}

	private static List<BlockPos> collectBreakables(ServerLevel level, ChunkPos centerChunk) {
		return collectBreakables(level, centerChunk, BREAKABLE_CHUNK_RADIUS);
	}

	private static List<BlockPos> collectBreakables(ServerLevel level, ChunkPos centerChunk, int radius) {
		List<BlockPos> all = new ArrayList<>();
		if (level == null || centerChunk == null) {
			return all;
		}
		for (int dx = -radius; dx <= radius; dx++) {
			for (int dz = -radius; dz <= radius; dz++) {
				all.addAll(PbsTerritoryAdapter.getBreakablePlacedBlocks(
						level, new ChunkPos(centerChunk.x + dx, centerChunk.z + dz)));
			}
		}
		return all;
	}

	private record ObjectiveCost(int chunkCost, double localCost) {
		private boolean isExpensive() {
			return chunkCost > TARGET_CHUNK_COST_THRESHOLD
					|| localCost > TARGET_LOCAL_COST_THRESHOLD;
		}
	}

	private static void logIdleDecision(Mob mob, SiegeCluster cluster, String choice, BlockPos destroyPos) {
		logIdleDecision(mob, cluster, choice, destroyPos, "UNSPECIFIED", -1, -1, -1, -1);
	}

	private static void logIdleDecision(
			Mob mob,
			SiegeCluster cluster,
			String choice,
			BlockPos destroyPos,
			String searchReason,
			int candidates,
			int suppressed,
			int secondaryCandidates,
			int secondarySuppressed
	) {
		SiegeUnitRecord record = cluster.getUnit(mob);
		FortressBesieged.LOGGER.debug(
				"[siege idle] decide uuid={} cluster={} state={} leader={} mode={} recovery={} choice={} reason={} candidates={} suppressed={} secondaryCandidates={} secondarySuppressed={} destroyPos={}",
				mob.getUUID(),
				cluster.getId(),
				cluster.getState(),
				cluster.isSquadLeader(mob),
				record == null ? null : record.getMode(),
				record != null && record.isRecoveryWanderRequested(),
				choice,
				searchReason,
				candidates,
				suppressed,
				secondaryCandidates,
				secondarySuppressed,
				destroyPos);
		cluster.recordDecision(mob, choice, destroyPos);
	}

	private static double scanRange(Mob mob) {
		double follow = mob.getAttribute(Attributes.FOLLOW_RANGE) != null
				? mob.getAttributeValue(Attributes.FOLLOW_RANGE)
				: MIN_SCAN_RANGE;
		return Math.max(MIN_SCAN_RANGE, Math.min(MAX_SCAN_RANGE, follow));
	}
}

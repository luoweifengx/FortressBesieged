package luowei.fortress_besieged.siege;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import luowei.fortress_besieged.FortressBesieged;
import luowei.fortress_besieged.siege.SiegeClusterSavedData.ClusterSnapshot;
import luowei.fortress_besieged.siege.SiegeClusterSavedData.UnitSnapshot;
import luowei.fortress_besieged.siege.goal.SiegeAiHelper;
import luowei.fortress_besieged.siege.goal.SiegeTargetDecision;
import luowei.fortress_besieged.siege.path.SiegeChunkConnectivityMap;
import luowei.fortress_besieged.siege.path.SiegeCostPathfinder;
import luowei.fortress_besieged.siege.path.SiegeRouteCache;
import luowei.fortress_besieged.siege.path.SiegeTerritoryConnectivityPrecomputer;
import luowei.fortress_besieged.siege.pbs.PbsTerritoryAdapter;
import luowei.fortress_besieged.siege.spawn.HellSpawnConfig;
import luowei.fortress_besieged.siege.spawn.SiegeProgression;
import luowei.fortress_besieged.siege.spawn.SiegeSpawnMonitor;
import luowei.fortress_besieged.siege.targeting.SiegeTargeting;
import luowei.player_block_status.lib.chunk.ChunkState;

/**
 * 单个围城集群：确定进攻区块、存活 tick、解散；ASSAULT 下任务由单位自行决策。
 */
public final class SiegeCluster {
	/** 追击/预警半径：以前是 3（7×7），打完外围后就找不到更深处的守卫/目标，改成 6（13×13）让单位能推进得更深。 */
	public static final int FREE_CHASE_RADIUS = 6; // 13×13 Chebyshev
	public static final int FREE_SCAN_RADIUS = 1;  // 3×3 Chebyshev
	/** FREE→ASSEMBLE：锚点周围切比雪夫搜索最近 OCCUPIED/BORDER 的半径。跟着 {@link #FREE_CHASE_RADIUS} 一起放宽。 */
	public static final int ASSEMBLE_SEARCH_RADIUS = 16;
	/** 读档后：未进世界的单位 UUID 不按死亡 prune；超时仍未出现则视为离线期间已死。 */
	private static final int LOAD_GRACE_TICKS = 400;
	private static final int CONSTRUCTION_GUIDE_CHECK_TICKS = 20 * 10;
		private static final int PLACEMENT_YIELD_TICKS = 20;
	private static final double CROWD_AVOIDANCE_RADIUS = 2.25D;
	private static final double CROWD_AVOIDANCE_MAX_OFFSET = 0.85D;
	private static final int LONG_RANGE_EXPLORATION_MIN_DISTANCE = 4;
	private static final int LONG_RANGE_EXPLORATION_MAX_DISTANCE = 8;

	private final UUID id;
	private final ServerLevel level;
	private final Random random = new Random();
	private final SiegeChunkConnectivityMap chunkConnectivity;
	private final SiegeRouteCache routeCache = new SiegeRouteCache();
	private SiegeTerritoryConnectivityPrecomputer.Task territoryConnectivityPrecompute;
	private SiegeAssaultLog assaultLog;

	private SiegeClusterState state = SiegeClusterState.ASSEMBLE;
	private ChunkPos anchorChunk;
	private ChunkPos targetChunk;
	private boolean disbanded;
	private ChunkPos ticketCenter;
	private int loadGraceTicks;
	/** 本会话里曾经 resolve 到过活实体的单位；用于区分「从未加载」与「走出加载区」。 */
	private final Set<UUID> seenInWorld = new HashSet<>();

	/** 怪物 UUID → 单位记录 */
	private final Map<UUID, SiegeUnitRecord> units = new HashMap<>();
	/** 上一轮观察到的实体区块，用于确认真实发生的跨区块移动。 */
	private final Map<UUID, ChunkPos> observedUnitChunks = new HashMap<>();
	/** 单位进入当前区块时的位置，用于无规划记录时补算实际 crossing cost。 */
	private final Map<UUID, BlockPos> observedChunkStartPositions = new HashMap<>();
	/** 由队长规划、等待任意队员实际通过的有向区块边。 */
	private final Map<UUID, PendingCrossing> pendingCrossings = new HashMap<>();
	/** 被施工放置点挡住的集群单位，短时暂停原有 Goal 让出位置。 */
	private final Map<UUID, Long> placementYieldUntil = new HashMap<>();

	/** FREE 阶段：攻击目标列表 + 目标→单位（ASSAULT 不再用配额分配表） */
	private final List<UUID> attackTrackList = new ArrayList<>();
	private final Map<UUID, List<UUID>> attackToUnits = new HashMap<>();

	/**
	 * 集群内「全局玩家映射」：目标 → 单位列表（FREE 预分配/追击用）。
	 */
	private final Map<UUID, List<UUID>> globalPlayerMap = new HashMap<>();

	private int tickCounter;
	private long routePlanBudgetTick = Long.MIN_VALUE;
	private int routePlansThisTick;

	private String templateId;
	private String templateName;
	private String race;
	private String tier;
	/** Poll target (org or solo player) this cluster was spawned against. Not in SavedData yet. */
	private UUID siegeTargetId;

	public SiegeCluster(
			ServerLevel level,
			ChunkPos anchorChunk,
			List<Mob> mobs,
			SiegeChunkConnectivityMap sharedConnectivity
	) {
		this.id = UUID.randomUUID();
		this.level = level;
		this.chunkConnectivity = sharedConnectivity;
		this.anchorChunk = anchorChunk;
		List<Mob> eligible = new ArrayList<>();
		for (Mob mob : mobs) {
			if (mob == null || !mob.isAlive()) {
				continue;
			}
			units.put(mob.getUUID(), new SiegeUnitRecord(mob.getUUID()));
			seenInWorld.add(mob.getUUID());
			eligible.add(mob);
		}
		assignInitialSquads(eligible);
		for (Mob mob : eligible) {
			SiegeAiHelper.install(mob, this);
		}
		updateTickets();
	}

	/** 从世界存档恢复；Goal 等实体进世界后再 {@link #onUnitEntityLoaded}。 */
	SiegeCluster(
			ServerLevel level,
			ClusterSnapshot snapshot,
			SiegeChunkConnectivityMap sharedConnectivity
	) {
		this.id = snapshot.id();
		this.level = level;
		this.chunkConnectivity = sharedConnectivity;
		this.state = snapshot.state();
		this.anchorChunk = snapshot.anchorChunk();
		this.targetChunk = snapshot.targetChunk().orElse(null);
		this.loadGraceTicks = LOAD_GRACE_TICKS;
		snapshot.templateId().ifPresent(v -> this.templateId = v);
		snapshot.templateName().ifPresent(v -> this.templateName = v);
		snapshot.race().ifPresent(v -> this.race = v);
		snapshot.tier().ifPresent(v -> this.tier = v);
		for (UnitSnapshot unit : snapshot.units()) {
			units.put(unit.mobId(), unit.toRecord());
		}
		assignConfiguredSquads();
		attackTrackList.addAll(snapshot.attackTrackList());
		putUuidListMap(attackToUnits, snapshot.attackToUnits());
		putUuidListMap(globalPlayerMap, snapshot.globalPlayerMap());
		if (state == SiegeClusterState.ASSAULT && SiegeClusterBehaviorConfig.get().assaultLogEnabled) {
			assaultLog = SiegeAssaultLog.open(this, "load_resume");
		}
		updateTickets();
	}

	public UUID getId() {
		return id;
	}

	public ServerLevel getLevel() {
		return level;
	}

	public SiegeClusterState getState() {
		return state;
	}

	public ChunkPos getTargetChunk() {
		return targetChunk;
	}

	public ChunkPos getAnchorChunk() {
		return anchorChunk;
	}

	public SiegeChunkConnectivityMap getChunkConnectivity() {
		return chunkConnectivity;
	}

	public SiegeRouteCache getRouteCache() {
		return routeCache;
	}

	/** Drops route plans that were derived from the old shared chunk map. */
	public void clearConnectivityRouteCache() {
		routeCache.clear();
		pendingCrossings.clear();
		for (SiegeUnitRecord record : units.values()) {
			if (record.getMode() == SiegeUnitMode.TRAVEL) {
				record.clearChunkRoute();
			}
		}
	}

	public boolean shouldPlanRouteNow(UUID unitId, long gameTime, int spreadTicks) {
		if (unitId == null || spreadTicks <= 1) {
			return true;
		}
		long slot = unitId.getMostSignificantBits()
				^ Long.rotateLeft(unitId.getLeastSignificantBits(), 17);
		return Math.floorMod(gameTime + slot, (long) spreadTicks) == 0L;
	}

	public boolean tryClaimRoutePlan(UUID unitId, long gameTime, int spreadTicks) {
		if (!shouldPlanRouteNow(unitId, gameTime, spreadTicks)) {
			return false;
		}
		if (routePlanBudgetTick != gameTime) {
			routePlanBudgetTick = gameTime;
			routePlansThisTick = 0;
		}
		if (routePlansThisTick >= 1) {
			return false;
		}
		routePlansThisTick++;
		return true;
	}

	public boolean isDisbanded() {
		return disbanded;
	}

	public String getTemplateId() {
		return templateId;
	}

	public String getTemplateName() {
		return templateName;
	}

	public String getRace() {
		return race;
	}

	public String getTier() {
		return tier;
	}

	public void setTemplateInfo(String templateId, String templateName, String race, String tier) {
		this.templateId = templateId;
		this.templateName = templateName;
		this.race = race;
		this.tier = tier;
	}

	public UUID getSiegeTargetId() {
		return siegeTargetId;
	}

	public void setSiegeTargetId(UUID siegeTargetId) {
		this.siegeTargetId = siegeTargetId;
	}

	public boolean isHell() {
		return SiegeProgression.TIER_HELL.equals(tier);
	}

	/** 闲时回家的区块：地狱档是刷出时的恶魔格，其余是进攻格。 */
	public ChunkPos getHomeChunk() {
		if (isHell() && anchorChunk != null) {
			return anchorChunk;
		}
		return targetChunk != null ? targetChunk : anchorChunk;
	}

	public String describeTemplate() {
		if (templateId == null) {
			return "unspecified";
		}
		StringBuilder sb = new StringBuilder(templateId);
		if (templateName != null) {
			sb.append('/').append(templateName);
		}
		if (race != null) {
			sb.append(" race=").append(race);
		}
		if (tier != null) {
			sb.append(" tier=").append(tier);
		}
		return sb.toString();
	}

	public SiegeUnitRecord getUnit(Mob mob) {
		return mob == null ? null : units.get(mob.getUUID());
	}

	public SiegeUnitRecord getUnit(UUID mobId) {
		return units.get(mobId);
	}

	public boolean isSquadLeader(Mob mob) {
		SiegeUnitRecord record = getUnit(mob);
		return record != null && mob.getUUID().equals(record.getSquadLeaderId());
	}

	public Mob getSquadLeader(Mob mob) {
		SiegeUnitRecord record = getUnit(mob);
		if (record == null || record.getSquadLeaderId() == null) {
			return null;
		}
		return resolveMob(record.getSquadLeaderId());
	}

	/** Applies a small horizontal offset when a unit is too close to another cluster unit. */
	public Vec3 separateMovementTarget(Mob mob, Vec3 desired) {
		if (mob == null || desired == null) {
			return desired;
		}
		double pushX = 0.0D;
		double pushZ = 0.0D;
		double radiusSquared = CROWD_AVOIDANCE_RADIUS * CROWD_AVOIDANCE_RADIUS;
		for (UUID mobId : units.keySet()) {
			Mob other = resolveMob(mobId);
			if (other == null || other == mob || !other.isAlive()
					|| Math.abs(other.getY() - mob.getY()) > 1.5D) {
				continue;
			}
			double deltaX = mob.getX() - other.getX();
			double deltaZ = mob.getZ() - other.getZ();
			double distanceSquared = deltaX * deltaX + deltaZ * deltaZ;
			if (distanceSquared >= radiusSquared) {
				continue;
			}
			double distance = Math.sqrt(distanceSquared);
			if (distance < 0.01D) {
				long hash = mob.getUUID().getMostSignificantBits()
						^ mob.getUUID().getLeastSignificantBits();
				double angle = Math.floorMod(hash, 3600L) * (Math.PI * 2.0D / 3600.0D);
				deltaX = Math.cos(angle);
				deltaZ = Math.sin(angle);
				distance = 1.0D;
			}
			double weight = (CROWD_AVOIDANCE_RADIUS - Math.sqrt(distanceSquared))
					/ CROWD_AVOIDANCE_RADIUS;
			pushX += deltaX / distance * weight;
			pushZ += deltaZ / distance * weight;
		}
		double pushLength = Math.sqrt(pushX * pushX + pushZ * pushZ);
		if (pushLength < 0.01D) {
			return desired;
		}
		double offset = Math.min(CROWD_AVOIDANCE_MAX_OFFSET, pushLength * 0.55D);
		return new Vec3(
				desired.x + pushX / pushLength * offset,
				desired.y,
				desired.z + pushZ / pushLength * offset);
	}

	public SiegeUnitRecord getSquadLeaderRecord(SiegeUnitRecord record) {
		return record == null || record.getSquadLeaderId() == null
				? null
				: units.get(record.getSquadLeaderId());
	}

	private void assignInitialSquads(List<Mob> mobs) {
		int squadSize = SiegeClusterBehaviorConfig.get().squadSize;
		for (int start = 0; start < mobs.size(); start += squadSize) {
			int end = Math.min(mobs.size(), start + squadSize);
			int leaderIndex = start + random.nextInt(end - start);
			UUID leaderId = mobs.get(leaderIndex).getUUID();
			int nextSlot = 1;
			for (int index = start; index < end; index++) {
				SiegeUnitRecord record = units.get(mobs.get(index).getUUID());
				record.setSquadLeaderId(leaderId);
				record.setSquadSlot(index == leaderIndex ? 0 : nextSlot++);
			}
		}
	}

	public void reassignSquadsFromConfig() {
		List<SiegeUnitRecord> records = new ArrayList<>(units.values());
		if (records.isEmpty()) {
			return;
		}
		int squadSize = SiegeClusterBehaviorConfig.get().squadSize;
		if (squadSize <= 1) {
			for (SiegeUnitRecord record : records) {
				record.returnToIdle();
				record.setSquadLeaderId(record.getMobId());
				record.setSquadSlot(0);
			}
			return;
		}
		for (int start = 0; start < records.size(); start += squadSize) {
			int end = Math.min(records.size(), start + squadSize);
			int leaderIndex = start + random.nextInt(end - start);
			UUID leaderId = records.get(leaderIndex).getMobId();
			int nextSlot = 1;
			for (int index = start; index < end; index++) {
				SiegeUnitRecord record = records.get(index);
				record.returnToIdle();
				record.setSquadLeaderId(leaderId);
				record.setSquadSlot(index == leaderIndex ? 0 : nextSlot++);
			}
		}
	}

	private void assignConfiguredSquads() {
		reassignSquadsFromConfig();
	}

	private void repairDeadSquadLeaders() {
		Map<UUID, List<SiegeUnitRecord>> orphanedSquads = new HashMap<>();
		for (SiegeUnitRecord record : units.values()) {
			UUID leaderId = record.getSquadLeaderId();
			if (leaderId == null || !units.containsKey(leaderId)) {
				orphanedSquads.computeIfAbsent(leaderId, ignored -> new ArrayList<>()).add(record);
			}
		}
		for (List<SiegeUnitRecord> squad : orphanedSquads.values()) {
			if (squad.isEmpty()) {
				continue;
			}
			SiegeUnitRecord newLeader = squad.get(random.nextInt(squad.size()));
			int nextSlot = 1;
			for (int slot = 0; slot < squad.size(); slot++) {
				SiegeUnitRecord member = squad.get(slot);
				member.setSquadLeaderId(newLeader.getMobId());
				member.setSquadSlot(member == newLeader ? 0 : nextSlot++);
				if (member != newLeader) {
					member.returnToIdle();
					Mob mob = resolveMob(member.getMobId());
					if (mob != null) {
						mob.setTarget(null);
					}
				}
			}
			newLeader.returnToIdle();
			Mob leader = resolveMob(newLeader.getMobId());
			if (leader != null) {
				leader.setTarget(null);
			}
			FortressBesieged.LOGGER.info("[siege squad] reassigned leader={} members={}",
					newLeader.getMobId(), squad.size());
		}
	}

	/** 是否有单位正在追踪该方块（单位自选 DESTROY 目标）。 */
	public boolean isTrackedBlock(BlockPos pos) {
		return isTrackedBlockByOther(pos, null);
	}

	/** 是否有<strong>其他</strong>单位正在追踪该方块（{@code selfId} 自己占用的格不算）。 */
	public boolean isTrackedBlockByOther(BlockPos pos, UUID selfId) {
		if (pos == null) {
			return false;
		}
		for (SiegeUnitRecord record : units.values()) {
			if (!pos.equals(record.getTrackedBlock())) {
				continue;
			}
			if (selfId == null || !selfId.equals(record.getMobId())) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 当前单位走不到自己的追踪块：清掉后回 IDLE，由单位自行再决策。
	 */
	public void requestDestroyReassign(Mob mob) {
		if (disbanded || mob == null) {
			return;
		}
		SiegeUnitRecord record = units.get(mob.getUUID());
		if (record == null || record.hasLockedAggro() || record.isReturningHome()) {
			return;
		}
		record.returnToIdle();
	}

	/**
	 * Drops a repeatedly failing close target and sends the leader to a distant chunk
	 * through the shared graph so unknown crossings can be measured from a new direction.
	 */
	public boolean requestRecoveryWander(Mob mob) {
		if (disbanded || mob == null || state != SiegeClusterState.ASSAULT) {
			return false;
		}
		SiegeUnitRecord record = units.get(mob.getUUID());
		if (record == null || !isSquadLeader(mob)
				|| record.hasLockedAggro() || record.isReturningHome()) {
			return false;
		}
		record.enterRecoveryWander();
		mob.setTarget(null);
		mob.getNavigation().stop();
		FortressBesieged.LOGGER.debug(
				"[siege recovery] requested mob={} uuid={} reason=stuck",
				mob.getType().getDescriptionId(),
				mob.getUUID());
		return true;
	}

	private static int chunkDistance(ChunkPos first, ChunkPos second) {
		return Math.abs(first.x - second.x) + Math.abs(first.z - second.z);
	}

	public Map<UUID, List<UUID>> getGlobalPlayerMap() {
		return globalPlayerMap;
	}

	public enum ChaseTargetStatus {
		NONE,
		UNLOADED,
		INVALID,
		NOT_GUARD,
		OUTSIDE_AGGRO_LEASH,
		OUTSIDE_CHASE_ZONE,
		VALID
	}

	public ChaseTargetStatus getChaseTargetStatus(ServerLevel serverLevel, SiegeUnitRecord record) {
		if (record == null || record.getCurrentChaseId() == null) {
			return ChaseTargetStatus.NONE;
		}
		Entity entity = serverLevel.getEntity(record.getCurrentChaseId());
		if (entity == null) {
			return ChaseTargetStatus.UNLOADED;
		}
		if (!(entity instanceof LivingEntity living) || !SiegeTargeting.isValidAttackTarget(living)) {
			return ChaseTargetStatus.INVALID;
		}
		if (record.hasLockedAggro()) {
			Mob mob = resolveMob(record.getMobId());
			return isWithinAggroLeash(mob, living)
					? ChaseTargetStatus.VALID
					: ChaseTargetStatus.OUTSIDE_AGGRO_LEASH;
		}
		if (state != SiegeClusterState.FREE && !SiegeTargeting.isGuard(living)) {
			return ChaseTargetStatus.NOT_GUARD;
		}
		return isInChaseZone(living)
				? ChaseTargetStatus.VALID
				: ChaseTargetStatus.OUTSIDE_CHASE_ZONE;
	}

	public LivingEntity resolveChaseTarget(ServerLevel serverLevel, SiegeUnitRecord record) {
		if (getChaseTargetStatus(serverLevel, record) != ChaseTargetStatus.VALID) {
			return null;
		}
		Entity entity = serverLevel.getEntity(record.getCurrentChaseId());
		if (entity instanceof LivingEntity living) {
			record.rememberChaseTarget(living);
			return living;
		}
		return null;
	}

	/** 锁定仇恨绳长：地狱档相对恶魔格水平距离，其余相对追击者。 */
	public boolean isWithinAggroLeash(Mob mob, LivingEntity target) {
		if (target == null) {
			return false;
		}
		if (target instanceof net.minecraft.world.entity.player.Player) {
			return mob != null
					&& mob.distanceToSqr(target) <= SiegeClusterManager.PLAYER_AGGRO_MAX_DISTANCE
							* SiegeClusterManager.PLAYER_AGGRO_MAX_DISTANCE;
		}
		double max = HellSpawnConfig.AGGRO_LEASH_BLOCKS;
		double maxSq = max * max;
		if (isHell()) {
			ChunkPos home = anchorChunk;
			if (home == null) {
				return false;
			}
			double dx = target.getX() - (home.getMiddleBlockX() + 0.5D);
			double dz = target.getZ() - (home.getMiddleBlockZ() + 0.5D);
			return dx * dx + dz * dz <= maxSq;
		}
		return mob != null && mob.distanceToSqr(target) <= maxSq;
	}

	public void onPlayerAggroExpired(Mob mob) {
		if (mob == null) {
			return;
		}
		SiegeUnitRecord record = units.get(mob.getUUID());
		if (record != null && record.hasLockedAggro()) {
			onLockedAggroLost(mob);
		}
		SiegeUnitRecord leaderRecord = getSquadLeaderRecord(record);
		Mob leader = getSquadLeader(mob);
		if (leaderRecord != null && leader != null && leaderRecord.hasLockedAggro()) {
			onLockedAggroLost(leader);
		}
	}

	/** 追击中心：有进攻区块用 {@code targetChunk}，否则锚点。 */
	public ChunkPos getChaseCenter() {
		return targetChunk != null ? targetChunk : anchorChunk;
	}

	/**
	 * 目标是否在追击中心的 13×13（切比雪夫 ≤ {@link #FREE_CHASE_RADIUS}）内。
	 * 区外不追、不还手（锁定仇恨除外）。
	 */
	public boolean isInChaseZone(Entity entity) {
		return isInChunkRing(entity, getChaseCenter(), FREE_CHASE_RADIUS);
	}

	/** 预警圈：地狱档以恶魔格为中心，其余与追击圈相同。 */
	public boolean isInWarningZone(Entity entity) {
		ChunkPos center = isHell() ? anchorChunk : getChaseCenter();
		return isInChunkRing(entity, center, FREE_CHASE_RADIUS);
	}

	private boolean isInChunkRing(Entity entity, ChunkPos center, int radius) {
		if (entity == null || center == null || entity.level() != level) {
			return false;
		}
		return chebyshevChunkDistance(center, entity.chunkPosition()) <= radius;
	}

	public void tick() {
		if (disbanded) {
			return;
		}
		try {
			tickCounter++;
			updateTickets();
			tryBindLoadedUnits();
			pruneDeadUnits();
			maintainConstructionGuideRatio();
			repairDeadSquadLeaders();
			repairInvalidAttackAssignments();
			reconcileIdleLeaderTargets();
			tickIdleTargetWatchdog();
			tickWaterMovement();
			observeUnitCrossings();
			tickTerritoryConnectivityPrecompute();
			if (tickCounter % 10 == 0) {
				updateDebugNames();
			}
			int living = countLiving();
			if (living == 0) {
				disband("no_living");
				return;
			}
			if (!isHell() && state != SiegeClusterState.ASSEMBLE && living <= 2) {
				disband("living_le_2");
				return;
			}

			switch (state) {
				case ASSEMBLE -> tickAssemble();
				case ASSAULT -> tickAssault(living);
				case FREE -> tickFree(living);
			}
		} finally {
			if (assaultLog != null && !disbanded) {
				assaultLog.recordTick(this);
			}
		}
	}

	private void tickWaterMovement() {
		for (UUID mobId : units.keySet()) {
			Mob mob = resolveMob(mobId);
			if (mob != null) {
				SiegeAiHelper.tickWaterMovement(mob);
			}
		}
	}

	private void maintainConstructionGuideRatio() {
		if (tickCounter % CONSTRUCTION_GUIDE_CHECK_TICKS != 0) {
			return;
		}
		int total = countLiving();
		int required = total * 20 / 100;
		if (required <= 0) {
			return;
		}
		int pickaxeCount = 0;
		List<Mob> shovels = new ArrayList<>();
		List<Mob> axes = new ArrayList<>();
		List<Mob> other = new ArrayList<>();
		for (UUID mobId : units.keySet()) {
			Mob mob = resolveMob(mobId);
			if (mob == null || !mob.isAlive()) {
				continue;
			}
			if (SiegeAiHelper.prefersConstruction(mob)) {
				pickaxeCount++;
			} else if (mob.getMainHandItem().is(ItemTags.SHOVELS)) {
				shovels.add(mob);
			} else if (mob.getMainHandItem().is(ItemTags.AXES)) {
				axes.add(mob);
			} else {
				other.add(mob);
			}
		}
		int needed = required - pickaxeCount;
		if (needed <= 0) {
			return;
		}
		int converted = promoteRandomGuides(shovels, needed);
		converted += promoteRandomGuides(axes, needed - converted);
		converted += promoteRandomGuides(other, needed - converted);
		if (converted > 0) {
			FortressBesieged.LOGGER.debug(
					"[siege guides] cluster={} total={} pickaxes={} required={} converted={}",
					id,
					total,
					pickaxeCount,
					required,
					converted);
		}
	}

	private int promoteRandomGuides(List<Mob> candidates, int needed) {
		if (needed <= 0 || candidates.isEmpty()) {
			return 0;
		}
		Collections.shuffle(candidates, random);
		int converted = 0;
		for (Mob mob : candidates) {
			if (converted >= needed) {
				break;
			}
			if (SiegeAiHelper.promoteToConstructionGuide(mob)) {
				converted++;
			}
		}
		return converted;
	}

	private void repairInvalidAttackAssignments() {
		if (tickCounter % 10 != 0) {
			return;
		}
		for (SiegeUnitRecord record : units.values()) {
			boolean attackAssignment = record.getMode() == SiegeUnitMode.ATTACK
					|| (record.getMode() == SiegeUnitMode.TRAVEL
							&& record.getTravelMode() == SiegeUnitMode.ATTACK);
			if (!attackAssignment || record.hasLockedAggro()) {
				continue;
			}
			ChaseTargetStatus status = getChaseTargetStatus(level, record);
			if (status != ChaseTargetStatus.NOT_GUARD
					&& status != ChaseTargetStatus.INVALID
					&& status != ChaseTargetStatus.OUTSIDE_CHASE_ZONE) {
				continue;
			}
			Mob mob = resolveMob(record.getMobId());
			record.returnToIdle();
			if (mob != null) {
				mob.setTarget(null);
			}
			FortressBesieged.LOGGER.debug(
					"[siege target] repaired stale attack mob={} reason={}",
					record.getMobId(),
					status);
		}
	}

	private void tickIdleTargetWatchdog() {
		if (tickCounter % 20 != 0
				|| (state != SiegeClusterState.ASSAULT && state != SiegeClusterState.FREE)) {
			return;
		}
		for (SiegeUnitRecord record : units.values()) {
			if (record.getMode() != SiegeUnitMode.IDLE
					|| record.isReturningHome()
					|| record.hasLockedAggro()) {
				continue;
			}
			Mob mob = resolveMob(record.getMobId());
			if (mob == null || !isSquadLeader(mob)) {
				continue;
			}
			SiegeTargetDecision.tryDecideFromIdle(mob, this);
		}
	}

	private void reconcileIdleLeaderTargets() {
		for (SiegeUnitRecord record : units.values()) {
			if (record.getMode() != SiegeUnitMode.IDLE
					|| record.hasLockedAggro()
					|| record.isReturningHome()
					|| record.isRecoveryWanderRequested()) {
				continue;
			}
			Mob mob = resolveMob(record.getMobId());
			if (mob == null || !isSquadLeader(mob)) {
				continue;
			}
			LivingEntity target = mob.getTarget();
			if (target == null || !SiegeTargeting.isValidAttackTarget(target)
					|| !isInChaseZone(target)
					|| state != SiegeClusterState.FREE && !SiegeTargeting.isGuard(target)) {
				continue;
			}
			if (mob.chunkPosition().equals(target.chunkPosition())) {
				record.assignAttack(target);
				mob.setTarget(target);
			} else {
				record.assignTravelToAttack(target);
				mob.setTarget(null);
			}
			FortressBesieged.LOGGER.debug(
					"[siege target] reconciled idle mob={} target={} mode={}",
					record.getMobId(),
					target.getUUID(),
					record.getMode());
		}
	}

	private void tickAssemble() {
		if (isHell()) {
			return;
		}
		List<ChunkPos> candidates = PbsTerritoryAdapter.findNearestAssaultChunks(
				level, anchorChunk, ASSEMBLE_SEARCH_RADIUS);
		if (candidates.isEmpty()) {
			return;
		}
		targetChunk = candidates.get(random.nextInt(candidates.size()));
		updateTickets();
		enterAssault("assemble_nearest");
	}

	/**
	 * Spawn-time entry: set assault target to the nearest OCCUPIED/BORDER chunk
	 * and enter ASSAULT immediately (skips the ASSEMBLE nearest-chunk search).
	 */
	public void startAssaultOn(ChunkPos assaultTarget) {
		if (disbanded || assaultTarget == null) {
			return;
		}
		this.targetChunk = assaultTarget;
		updateTickets();
		enterAssault("spawn_nearest_owned");
	}

	private void enterAssault(String reason) {
		SiegeClusterState from = state;
		state = SiegeClusterState.ASSAULT;
		if (assaultLog == null && SiegeClusterBehaviorConfig.get().assaultLogEnabled) {
			assaultLog = SiegeAssaultLog.open(this, reason);
		}
		logState(from, "ASSAULT", reason);
		startTerritoryConnectivityPrecompute();
		int living = countLiving();
		if (!isHell() && living <= 2) {
			disband("living_le_2");
			return;
		}
		clearAttackContainers();
		for (SiegeUnitRecord record : units.values()) {
			record.returnToIdle();
		}
	}

	private void startTerritoryConnectivityPrecompute() {
		if (isHell() || siegeTargetId == null || targetChunk == null) {
			territoryConnectivityPrecompute = null;
			return;
		}
		territoryConnectivityPrecompute = SiegeTerritoryConnectivityPrecomputer.create(
				level,
				PbsTerritoryAdapter.getOwnedChunks(level, siegeTargetId),
				PbsTerritoryAdapter.getTerritoryCenter(level, siegeTargetId).orElse(targetChunk));
	}

	private void tickTerritoryConnectivityPrecompute() {
		if (state != SiegeClusterState.ASSAULT || territoryConnectivityPrecompute == null) {
			return;
		}
		if (territoryConnectivityPrecompute.isFinished()) {
			territoryConnectivityPrecompute = null;
			return;
		}
		territoryConnectivityPrecompute.tick(chunkConnectivity, level.getGameTime());
	}

	private void tickAssault(int living) {
		if (isHell()) {
			tickHellAssault();
			return;
		}
		if (living <= 2) {
			disband("living_le_2");
			return;
		}

		ChunkState chunkState = PbsTerritoryAdapter.getState(level, targetChunk);
		if (!PbsTerritoryAdapter.isAssaultable(chunkState)) {
			enterFree("chunk_not_assaultable");
			return;
		}

		if (tickCounter % 20 == 0) {
			maybeTransitionToFreeWhenNoBlocks();
		}
	}

	private void tickHellAssault() {
		completeHellHomeReturns();
		if (tickCounter % 10 == 0) {
			acquireHellWarning();
		}
	}

	/** 7×7 预警（恶魔格为中心）：进圈则全队锁定追击。 */
	private void acquireHellWarning() {
		List<LivingEntity> found = findFriendlyInChunkRadius(anchorChunk, FREE_CHASE_RADIUS);
		if (found.isEmpty()) {
			return;
		}
		LivingEntity pick = pickNearestToHome(found);
		if (pick == null) {
			return;
		}
		for (UUID mobId : units.keySet()) {
			SiegeUnitRecord record = units.get(mobId);
			if (record == null || !mobId.equals(record.getSquadLeaderId()) || record.hasLockedAggro()) {
				continue;
			}
			record.beginLockedAggro(pick);
		}
	}

	private LivingEntity pickNearestToHome(List<LivingEntity> found) {
		ChunkPos home = anchorChunk;
		if (home == null || found == null || found.isEmpty()) {
			return found == null || found.isEmpty() ? null : found.get(0);
		}
		double hx = home.getMiddleBlockX() + 0.5D;
		double hz = home.getMiddleBlockZ() + 0.5D;
		LivingEntity best = null;
		double bestDist = Double.MAX_VALUE;
		for (LivingEntity entity : found) {
			double dx = entity.getX() - hx;
			double dz = entity.getZ() - hz;
			double dist = dx * dx + dz * dz;
			if (dist < bestDist) {
				bestDist = dist;
				best = entity;
			}
		}
		return best;
	}

	private void completeHellHomeReturns() {
		for (UUID mobId : units.keySet()) {
			SiegeUnitRecord record = units.get(mobId);
			if (record == null || !record.isReturningHome()) {
				continue;
			}
			Mob mob = resolveMob(mobId);
			if (mob == null) {
				continue;
			}
			if (anchorChunk != null && mob.chunkPosition().equals(anchorChunk)) {
				mob.setHealth(mob.getMaxHealth());
				record.finishReturningHome();
			}
		}
	}

	/** 锁定仇恨丢失：非地狱立刻接回原工作；地狱档先回家回血再接回。 */
	public void onLockedAggroLost(Mob mob) {
		if (disbanded || mob == null) {
			return;
		}
		SiegeUnitRecord record = units.get(mob.getUUID());
		if (record == null) {
			return;
		}
		mob.setTarget(null);
		if (!record.hasLockedAggro()) {
			if (!record.isReturningHome()) {
				record.returnToIdle();
			}
			return;
		}
		if (isHell()) {
			record.startReturningHome();
			return;
		}
		record.releaseLockedAggroAndResume();
	}

	/**
	 * 目标区块 3×3（含对角）无可破 PBS 块，且追击圈 7×7 内也没有可攻击单位 → FREE。
	 * 圈内还有玩家、村民、傀儡或玩家宠物时留在 ASSAULT，由单位闲置决策转 ATTACK。
	 */
	private void maybeTransitionToFreeWhenNoBlocks() {
		if (SiegeTargetDecision.hasAnyBreakable(level, targetChunk)) {
			return;
		}
		if (!findFriendlyInChunkRadius(targetChunk, FREE_CHASE_RADIUS).isEmpty()) {
			return;
		}
		enterFree("no_breakable_blocks");
	}

	private void enterFree(String reason) {
		SiegeClusterState from = state;
		state = SiegeClusterState.FREE;
		territoryConnectivityPrecompute = null;
		logState(from, "FREE", reason);
		for (UUID mobId : units.keySet()) {
			Mob mob = resolveMob(mobId);
			if (mob != null) {
				mob.setTarget(null);
			}
			SiegeUnitRecord record = units.get(mobId);
			if (record != null) {
				record.returnToIdle();
			}
		}
		preassignFreeTargets();
		closeAssaultLog(reason);
	}

	private void tickFree(int living) {
		if (living <= 2) {
			if (isHell()) {
				return;
			}
			disband("living_le_2");
			return;
		}

		handleTargetsLeavingFreeZone();

		if (tickCounter % 40 != 0) {
			return;
		}
		if (isHell()) {
			return;
		}

		List<LivingEntity> nearby = findFriendlyInChunkRadius(targetChunk, FREE_SCAN_RADIUS);
		if (!nearby.isEmpty()) {
			return;
		}

		boolean allInside = true;
		for (UUID mobId : units.keySet()) {
			Mob mob = resolveMob(mobId);
			if (mob == null) {
				continue;
			}
			SiegeUnitRecord record = units.get(mobId);
			if (record != null) {
				record.setMode(SiegeUnitMode.IDLE);
			}
			if (!mob.chunkPosition().equals(targetChunk)) {
				allInside = false;
			}
		}
		if (!allInside) {
			return;
		}

		anchorChunk = targetChunk;
		updateTickets();
		clearAttackContainers();
		for (SiegeUnitRecord record : units.values()) {
			record.clearAssignments();
			record.setMode(SiegeUnitMode.IDLE);
		}
		globalPlayerMap.clear();
		SiegeClusterState from = state;
		state = SiegeClusterState.ASSEMBLE;
		logState(from, "ASSEMBLE", "free_scan_clear");
	}

	private void handleTargetsLeavingFreeZone() {
		if (targetChunk == null) {
			return;
		}
		List<UUID> leftTargets = new ArrayList<>();
		for (UUID targetId : new ArrayList<>(globalPlayerMap.keySet())) {
			Entity entity = level.getEntity(targetId);
			if (!(entity instanceof LivingEntity living) || !living.isAlive()) {
				leftTargets.add(targetId);
				continue;
			}
			if (chebyshevChunkDistance(targetChunk, living.chunkPosition()) > FREE_CHASE_RADIUS) {
				leftTargets.add(targetId);
			}
		}
		for (UUID leftId : leftTargets) {
			onFreeTargetLeftZone(leftId);
		}
	}

	private void onFreeTargetLeftZone(UUID leftTargetId) {
		List<UUID> affected = new ArrayList<>(globalPlayerMap.getOrDefault(leftTargetId, List.of()));
		for (Map.Entry<UUID, SiegeUnitRecord> entry : units.entrySet()) {
			SiegeUnitRecord record = entry.getValue();
			if (record.hasLockedAggro() || record.isReturningHome()) {
				continue;
			}
			if (leftTargetId.equals(record.getInitialChaseId()) || leftTargetId.equals(record.getCurrentChaseId())) {
				if (!affected.contains(entry.getKey())) {
					affected.add(entry.getKey());
				}
			}
		}

		List<UUID> reassignPool = new ArrayList<>();
		for (UUID mobId : affected) {
			Mob mob = resolveMob(mobId);
			SiegeUnitRecord record = units.get(mobId);
			if (mob == null || record == null) {
				continue;
			}
			if (SiegeClusterBehaviorConfig.get().healOnTargetLeaveZone) {
				mob.setHealth(mob.getMaxHealth());
			}

			boolean initialWas = leftTargetId.equals(record.getInitialChaseId());
			boolean currentWas = leftTargetId.equals(record.getCurrentChaseId());

			if (currentWas) {
				record.setCurrentChaseId(record.getInitialChaseId());
				if (leftTargetId.equals(record.getCurrentChaseId())) {
					reassignPool.add(mobId);
				}
			}
			if (initialWas && !reassignPool.contains(mobId)) {
				reassignPool.add(mobId);
			}
		}

		globalPlayerMap.remove(leftTargetId);
		for (List<UUID> list : globalPlayerMap.values()) {
			list.removeIf(affected::contains);
		}
		attackTrackList.remove(leftTargetId);
		attackToUnits.remove(leftTargetId);

		fillFreeTargets();
		if (!reassignPool.isEmpty() && !globalPlayerMap.isEmpty()) {
			List<UUID> targetIds = new ArrayList<>(globalPlayerMap.keySet());
			for (UUID mobId : reassignPool) {
				SiegeUnitRecord record = units.get(mobId);
				if (record == null) {
					continue;
				}
				UUID newTarget = targetIds.get(random.nextInt(targetIds.size()));
				record.setInitialChaseId(newTarget);
				if (record.getCurrentChaseId() == null || leftTargetId.equals(record.getCurrentChaseId())) {
					record.setCurrentChaseId(newTarget);
				}
				record.setMode(SiegeUnitMode.ATTACK);
				globalPlayerMap.computeIfAbsent(newTarget, k -> new ArrayList<>()).add(mobId);
			}
		} else if (!reassignPool.isEmpty()) {
			for (UUID mobId : reassignPool) {
				SiegeUnitRecord record = units.get(mobId);
				if (record != null) {
					record.clearAssignments();
					record.setMode(SiegeUnitMode.IDLE);
				}
			}
		}
	}

	public void onMobDamaged(Mob mob, Entity attacker) {
		if (disbanded || mob == null) {
			return;
		}
		if (!(attacker instanceof LivingEntity living) || !SiegeTargeting.isValidAttackTarget(living)) {
			return;
		}
		if (living.level() != level) {
			return;
		}
		SiegeUnitRecord memberRecord = units.get(mob.getUUID());
		SiegeUnitRecord record = getSquadLeaderRecord(memberRecord);
		if (record == null) {
			return;
		}
		record.beginLockedAggro(living);
		if (state == SiegeClusterState.FREE) {
			globalPlayerMap.computeIfAbsent(living.getUUID(), k -> new ArrayList<>());
			List<UUID> list = globalPlayerMap.get(living.getUUID());
			if (!list.contains(record.getMobId())) {
				list.add(record.getMobId());
			}
		}
	}

	/**
	 * 路上某格已被挖掉：通知各 DESTROY 单位把队列里该格 BREAK 改成 WALK。
	 */
	public void onRouteBlockRemoved(BlockPos pos) {
		if (disbanded || pos == null) {
			return;
		}
		BlockPos key = pos.immutable();
		routeCache.clear();
		chunkConnectivity.invalidateAround(new ChunkPos(key));
		int rewritten = 0;
		for (Map.Entry<UUID, SiegeUnitRecord> entry : units.entrySet()) {
			if (entry.getValue().getMode() != SiegeUnitMode.DESTROY) {
				continue;
			}
			Mob mob = resolveMob(entry.getKey());
			if (mob != null && SiegeAiHelper.rewriteDestroyRouteBreakToWalk(mob, key)) {
				rewritten++;
			}
		}
		if (rewritten > 0) {
			FortressBesieged.LOGGER.debug(
					"[siege destroy] onRouteBlockRemoved pos={} rewrittenUnits={}",
					key,
					rewritten);
		}
	}

	/** A placed traversal block can change the cheapest adjacent-chunk crossing. */
	public void onRouteBlockPlaced(BlockPos pos) {
		if (!disbanded && pos != null) {
			routeCache.clear();
			chunkConnectivity.invalidateAround(new ChunkPos(pos));
		}
	}

	/**
	 * 追踪块被挖掉：相关单位回 IDLE，由单位自行再掷骰（之后 1/30）。
	 */
	public void onTrackedBlockDestroyed(BlockPos broken, Mob breaker) {
		if (disbanded || broken == null) {
			return;
		}
		BlockPos key = broken.immutable();
		for (Map.Entry<UUID, SiegeUnitRecord> entry : units.entrySet()) {
			SiegeUnitRecord record = entry.getValue();
			if (key.equals(record.getTrackedBlock())) {
				record.returnToIdle();
				if (state == SiegeClusterState.ASSAULT) {
					record.startExploring(level.getGameTime(), SiegeUnitRecord.EXPLORATION_LEASE_TICKS);
				}
			}
		}
		if (breaker != null) {
			SiegeUnitRecord breakerRecord = units.get(breaker.getUUID());
			if (breakerRecord != null && breakerRecord.getMode() == SiegeUnitMode.DESTROY
					&& (breakerRecord.getTrackedBlock() == null || key.equals(breakerRecord.getTrackedBlock()))) {
				breakerRecord.returnToIdle();
				if (state == SiegeClusterState.ASSAULT) {
					breakerRecord.startExploring(level.getGameTime(), SiegeUnitRecord.EXPLORATION_LEASE_TICKS);
				}
			}
		}
	}

	private void preassignFreeTargets() {
		globalPlayerMap.clear();
		attackTrackList.clear();
		attackToUnits.clear();

		List<LivingEntity> hostiles = findFriendlyInChunkRadius(targetChunk, FREE_CHASE_RADIUS);
		Collections.shuffle(hostiles, random);
		int m = countLiving();
		if (m <= 2) {
			if (isHell()) {
				return;
			}
			disband("living_le_2");
			return;
		}
		int x = floorLog2(m);
		int size = Math.max(1, m / (2 * x));
		for (int i = 0; i < size && i < hostiles.size(); i++) {
			UUID tid = hostiles.get(i).getUUID();
			attackTrackList.add(tid);
			globalPlayerMap.put(tid, new ArrayList<>());
		}

		// 进 FREE 只登记附近友善目标，单位一律 IDLE；禁止无掷骰全员 assignAttack。
		for (UUID mobId : livingUnitIds()) {
			SiegeUnitRecord record = units.get(mobId);
			if (record != null) {
				record.clearAssignments();
				record.setMode(SiegeUnitMode.IDLE);
			}
		}
	}

	private void fillFreeTargets() {
		int m = countLiving();
		if (m <= 2) {
			return;
		}
		int x = Math.max(1, floorLog2(m));
		int size = Math.max(1, m / (2 * x));
		if (globalPlayerMap.size() >= size) {
			return;
		}
		List<LivingEntity> hostiles = findFriendlyInChunkRadius(targetChunk, FREE_CHASE_RADIUS);
		Collections.shuffle(hostiles, random);
		for (LivingEntity entity : hostiles) {
			if (globalPlayerMap.size() >= size) {
				break;
			}
			UUID tid = entity.getUUID();
			if (!globalPlayerMap.containsKey(tid)) {
				globalPlayerMap.put(tid, new ArrayList<>());
				if (!attackTrackList.contains(tid)) {
					attackTrackList.add(tid);
				}
			}
		}
	}

	public void forceDisband() {
		if (!disbanded) {
			disband("force");
		}
	}

	private void disband(String reason) {
		SiegeClusterState from = state;
		closeAssaultLog(reason);
		SiegeSpawnMonitor.disbanded(this, from, reason, tickCounter, countLiving());
		disbanded = true;
		if ("no_living".equals(reason) || "living_le_2".equals(reason)) {
			SiegeSounds.playVictory(this);
		}
		dropTickets();
		List<UUID> leftover = new ArrayList<>(units.keySet());
		for (UUID mobId : leftover) {
			Mob mob = resolveMob(mobId);
			forgetUnit(mobId);
			if (mob != null) {
				SiegeAiHelper.clearGlowing(mob);
				mob.discard();
			} else {
				SiegeClusterManager.markPendingDiscard(level, mobId);
			}
		}
		units.clear();
		clearAttackContainers();
		globalPlayerMap.clear();
	}

	private void clearAttackContainers() {
		attackTrackList.clear();
		attackToUnits.clear();
	}

	private void removeUnitFromAttackMaps(UUID mobId) {
		for (List<UUID> list : attackToUnits.values()) {
			list.remove(mobId);
		}
		for (List<UUID> list : globalPlayerMap.values()) {
			list.remove(mobId);
		}
	}

	/** Debug-only：把每个单位当前的 mode/目标画成头顶名字，见 {@link SiegeDebugOverlay}。 */
	private void updateDebugNames() {
		for (Map.Entry<UUID, SiegeUnitRecord> entry : units.entrySet()) {
			Mob mob = resolveMob(entry.getKey());
			if (mob != null) {
				SiegeDebugOverlay.update(mob, entry.getValue(), this);
			}
		}
	}

	public void armPendingCrossing(
			UUID plannerId,
			ChunkPos from,
			ChunkPos to,
			double cost,
			int threshold,
			BlockPos entryPoint
	) {
		if (plannerId == null || from == null || to == null || !Double.isFinite(cost)) {
			return;
		}
		pendingCrossings.put(plannerId, new PendingCrossing(from, to, cost, threshold, entryPoint));
	}

	public void clearPendingCrossing(UUID plannerId) {
		if (plannerId != null) {
			pendingCrossings.remove(plannerId);
		}
	}

	private void observeUnitCrossings() {
		observedUnitChunks.keySet().removeIf(mobId -> !units.containsKey(mobId));
		for (UUID mobId : units.keySet()) {
			Mob mob = resolveMob(mobId);
			if (mob == null || !mob.isAlive() || mob.isRemoved()) {
				observedUnitChunks.remove(mobId);
				continue;
			}
			ChunkPos current = mob.chunkPosition();
			BlockPos currentPosition = mob.blockPosition();
			ChunkPos previous = observedUnitChunks.put(mobId, current);
			BlockPos previousStart = observedChunkStartPositions.get(mobId);
			if (previous == null) {
				observedChunkStartPositions.put(mobId, currentPosition);
				continue;
			}
			if (previous.equals(current)) {
				continue;
			}
			if (Math.abs(previous.x - current.x) + Math.abs(previous.z - current.z) != 1) {
				observedChunkStartPositions.put(mobId, currentPosition);
				continue;
			}
			Map.Entry<UUID, PendingCrossing> confirmed = pendingCrossings.entrySet().stream()
				.filter(entry -> entry.getValue().from().equals(previous)
						&& entry.getValue().to().equals(current))
				.findFirst()
				.orElse(null);
			PendingCrossing crossing = confirmed == null
					? calculateObservedCrossing(previousStart, currentPosition)
					: confirmed.getValue();
			if (crossing == null) {
				observedChunkStartPositions.put(mobId, currentPosition);
				continue;
			}
			chunkConnectivity.recordCrossing(
					previous,
					current,
					crossing.cost(),
					level.getGameTime(),
					crossing.threshold(),
					crossing.entryPoint() == null ? currentPosition : crossing.entryPoint());
			if (assaultLog != null) {
				assaultLog.recordCrossing(
						this,
						mobId,
						previous,
						current,
						crossing.cost(),
						crossing.threshold(),
						crossing.entryPoint() == null ? currentPosition : crossing.entryPoint(),
						confirmed != null);
			}
			if (confirmed != null) {
				pendingCrossings.remove(confirmed.getKey());
			}
			observedChunkStartPositions.put(mobId, currentPosition);
			SiegeSpawnMonitor.debug(
					"confirmed chunk crossing cluster={} planner={} from={} to={} cost={} planned={}",
					id,
					confirmed == null ? "observed" : confirmed.getKey(),
					previous,
					current,
					crossing.cost(),
					confirmed != null);
		}
	}

	private PendingCrossing calculateObservedCrossing(BlockPos from, BlockPos to) {
		if (from == null || to == null) {
			return null;
		}
		SiegeCostPathfinder.Result result = SiegeCostPathfinder.findBetween(level, from, to);
		return result == null || !Double.isFinite(result.cost)
				? null
				: new PendingCrossing(
						from == null ? null : new ChunkPos(from), new ChunkPos(to), result.cost, 64, to);
	}

	private void pruneDeadUnits() {
		if (loadGraceTicks > 0) {
			loadGraceTicks--;
		}
		Iterator<Map.Entry<UUID, SiegeUnitRecord>> it = units.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<UUID, SiegeUnitRecord> entry = it.next();
			UUID mobId = entry.getKey();
			Entity entity = level.getEntity(mobId);
			if (entity instanceof Mob mob) {
				if (!mob.isAlive() || mob.isRemoved()) {
					forgetUnit(mobId);
					it.remove();
					continue;
				}
				seenInWorld.add(mobId);
				continue;
			}
			// getEntity==null：读档宽限内、或从未出现过且仍在宽限 → 不当死亡
			if (loadGraceTicks > 0) {
				continue;
			}
			if (!seenInWorld.contains(mobId)) {
				// 宽限结束仍未进世界：视为离线期间已死
				forgetUnit(mobId);
				it.remove();
			}
			// 曾经在世界里、现在 null：走出加载区，保留 UUID 等重绑
		}
	}

	void onUnitEntityLoaded(Mob mob) {
		if (disbanded || mob == null) {
			return;
		}
		UUID mobId = mob.getUUID();
		if (!units.containsKey(mobId) || !mob.isAlive()) {
			return;
		}
		seenInWorld.add(mobId);
		if (!SiegeAiHelper.hasSiegeGoals(mob)) {
			SiegeAiHelper.install(mob, this);
		} else {
			SiegeClusterManager.bindMob(mob, this);
			SiegeAiHelper.applyGlowing(mob);
		}
	}

	void tryBindLoadedUnits() {
		if (disbanded) {
			return;
		}
		for (UUID mobId : units.keySet()) {
			Mob mob = resolveMob(mobId);
			if (mob != null) {
				onUnitEntityLoaded(mob);
			}
		}
	}

	void removeDeadUnit(UUID mobId) {
		if (mobId == null || !units.containsKey(mobId)) {
			return;
		}
		if (assaultLog != null) {
			assaultLog.recordUnitRemoved(this, mobId, "death");
		}
		forgetUnit(mobId);
		units.remove(mobId);
	}

	Set<UUID> unitIds() {
		return units.keySet();
	}

	ClusterSnapshot toSnapshot() {
		List<UnitSnapshot> unitSnaps = new ArrayList<>();
		for (SiegeUnitRecord record : units.values()) {
			unitSnaps.add(UnitSnapshot.from(record));
		}
		return new ClusterSnapshot(
				id,
				level.dimension().location(),
				state,
				anchorChunk,
				Optional.ofNullable(targetChunk),
				Optional.ofNullable(templateId),
				Optional.ofNullable(templateName),
				Optional.ofNullable(race),
				Optional.ofNullable(tier),
				unitSnaps,
				List.copyOf(attackTrackList),
				ClusterSnapshot.copyUuidListMap(attackToUnits),
				ClusterSnapshot.copyUuidListMap(globalPlayerMap),
				List.of());
	}

	void updateTickets() {
		if (disbanded) {
			dropTickets();
			return;
		}
		ChunkPos next = isHell()
				? (anchorChunk != null ? anchorChunk : targetChunk)
				: (targetChunk != null ? targetChunk : anchorChunk);
		if (next == null) {
			dropTickets();
			return;
		}
		if (next.equals(ticketCenter)) {
			return;
		}
		dropTickets();
		ticketCenter = next;
		SiegeChunkTickets.retain(level, ticketCenter);
	}

	void dropTickets() {
		if (ticketCenter != null) {
			SiegeChunkTickets.release(level, ticketCenter);
			ticketCenter = null;
		}
	}

	private void forgetUnit(UUID mobId) {
		removeUnitFromAttackMaps(mobId);
		SiegeAiHelper.discardVanillaBackup(mobId);
		SiegeClusterManager.unbindMobId(mobId);
		seenInWorld.remove(mobId);
		observedUnitChunks.remove(mobId);
		observedChunkStartPositions.remove(mobId);
		pendingCrossings.remove(mobId);
	}

	private static void putUuidListMap(Map<UUID, List<UUID>> dest, Map<UUID, List<UUID>> src) {
		dest.clear();
		if (src == null) {
			return;
		}
		for (Map.Entry<UUID, List<UUID>> entry : src.entrySet()) {
			dest.put(entry.getKey(), new ArrayList<>(entry.getValue()));
		}
	}

	private void logState(SiegeClusterState from, String to, String reason) {
		SiegeSpawnMonitor.state(
				id, from, to, reason, level, tickCounter, anchorChunk, targetChunk, countLiving());
		if (assaultLog != null) {
			assaultLog.recordState(this, from, to, reason);
		}
	}

	void closeAssaultLog(String reason) {
		if (assaultLog != null) {
			assaultLog.finish(this, reason);
			assaultLog = null;
		}
	}

	void applyAssaultLogSetting(boolean enabled) {
		if (!enabled) {
			closeAssaultLog("disabled");
			return;
		}
		if (state == SiegeClusterState.ASSAULT && assaultLog == null && !disbanded) {
			assaultLog = SiegeAssaultLog.open(this, "enabled");
		}
	}

	public void recordDecision(Mob mob, String choice, BlockPos destroyPos) {
		if (assaultLog != null && mob != null) {
			assaultLog.recordDecision(this, mob.getUUID(), choice, destroyPos);
		}
	}

	int getTickCounterForDiagnostics() {
		return tickCounter;
	}

	Mob resolveMobForDiagnostics(UUID mobId) {
		return resolveMob(mobId);
	}

	private record PendingCrossing(ChunkPos from, ChunkPos to, double cost, int threshold, BlockPos entryPoint) {
	}

	private int countLiving() {
		return units.size();
	}

	public int getLivingCount() {
		return countLiving();
	}

	private List<UUID> livingUnitIds() {
		return new ArrayList<>(units.keySet());
	}

	private Mob resolveMob(UUID id) {
		Entity entity = level.getEntity(id);
		if (entity instanceof Mob mob && mob.isAlive()) {
			return mob;
		}
		return null;
	}

	private LivingEntity resolveLiving(UUID id) {
		Entity entity = level.getEntity(id);
		if (entity instanceof LivingEntity living && living.isAlive()) {
			return living;
		}
		return null;
	}

	/** floor(log2(m))，调用方保证 m &gt;= 3。 */
	static int floorLog2(int m) {
		return 31 - Integer.numberOfLeadingZeros(m);
	}

	public static int chebyshevChunkDistance(ChunkPos a, ChunkPos b) {
		return Math.max(Math.abs(a.x - b.x), Math.abs(a.z - b.z));
	}

	public List<LivingEntity> findFriendlyInChunkRadius(ChunkPos center, int radius) {
		if (center == null) {
			return List.of();
		}
		int minX = (center.x - radius) << 4;
		int maxX = ((center.x + radius) << 4) + 16;
		int minZ = (center.z - radius) << 4;
		int maxZ = ((center.z + radius) << 4) + 16;
		AABB box = new AABB(minX, level.getMinY(), minZ, maxX, level.getMaxY() + 1, maxZ);
		List<LivingEntity> found = level.getEntitiesOfClass(
				LivingEntity.class,
				box,
				SiegeTargeting::isValidAttackTarget);
		found.removeIf(e -> chebyshevChunkDistance(center, e.chunkPosition()) > radius);
		return found;
	}

	/** {@code center} 周围切比雪夫 {@code radius} 内的守卫（铁傀儡/雪傀儡/驯服狼/{@code defenders} 标签）。 */
	public List<LivingEntity> findGuardsInChunkRadius(ChunkPos center, int radius) {
		List<LivingEntity> found = findFriendlyInChunkRadius(center, radius);
		found.removeIf(entity -> !SiegeTargeting.isGuard(entity));
		return found;
	}

	public void markPlacementYield(Mob mob) {
		if (disbanded || mob == null || !units.containsKey(mob.getUUID())) {
			return;
		}
		placementYieldUntil.put(mob.getUUID(), level.getGameTime() + PLACEMENT_YIELD_TICKS);
	}
    
	public boolean isPlacementYielding(Mob mob) {
		if (mob == null) {
			return false;
		}
		Long until = placementYieldUntil.get(mob.getUUID());
		if (until == null) {
			return false;
		}
		if (level.getGameTime() >= until) {
			placementYieldUntil.remove(mob.getUUID());
			return false;
		}
		return true;
	}

	public void clearPlacementYield(UUID mobId) {
		if (mobId != null) {
			placementYieldUntil.remove(mobId);
		}
	}
}

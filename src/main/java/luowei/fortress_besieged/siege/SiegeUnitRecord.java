package luowei.fortress_besieged.siege;

import java.util.List;
import java.util.UUID;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.ChunkPos;

/**
 * 单只集群单位的运行时记录：模式 + 追踪方块 + 追击目标 + 首次目标掷骰标记。
 * 锁定仇恨会打断挖块/闲置，丢失后再接回打断前的工作。
 */
public final class SiegeUnitRecord {
	public static final int EXPLORATION_LEASE_TICKS = 20 * 60;

	private final UUID mobId;
	private UUID squadLeaderId;
	private int squadSlot;
	private SiegeUnitMode mode = SiegeUnitMode.IDLE;
	private BlockPos trackedBlock;
	private UUID initialChaseId;
	private UUID currentChaseId;
	private BlockPos lastChaseTargetPos;
	private UUID suppressedChaseTargetId;
	private long chaseTargetRetryAfterTick;
	private long targetSearchFailedSinceTick = -1L;
	private boolean recoveryWanderRequested;
	/** 是否已做过「生成后首次」IDLE→目标 掷骰（此后用 1/30）。 */
	private boolean firstTargetRollDone;
	/** TRAVEL 结束后要切换到 ATTACK 或 DESTROY。 */
	private SiegeUnitMode travelMode;
	/** TRAVEL 结束后若进 DESTROY，要带上的限时挖掘时长（0 = 不限时）。 */
	private long pendingMiningDurationTicks;
	/** 限时挖掘到期的游戏 tick（0 = 不限时，挖到块没了才算完）。 */
	private long miningDeadlineTick;
	/** 本次袭击中是否已经耗尽一次限时挖掘会话，避免到期后立即接着挖下一块。 */
	private boolean miningSessionExhausted;
	private List<ChunkPos> chunkRoute = List.of();
	private int chunkRouteIndex;
	private ChunkPos plannedTargetChunk;
	private long lastRoutePlanTick;
	private ChunkPos deferredTravelTargetChunk;
	private long travelRetryAfterTick;
	private long exploreUntilTick;
	private ChunkPos explorationTargetChunk;

	/** 受击或预警拉起的强制追击，直到目标失效或超过绳长。 */
	private boolean lockedAggro;
	/** 持镐带路单位：被直接命中后只允许对该目标反击一次。 */
	private UUID guideRetaliationTargetId;
	private UUID guideRetaliationConsumedTargetId;
	private long guideRetreatUntilTick;
	/** 地狱档：丢仇后先回家，到家再恢复 {@link #resumeMode}。 */
	private boolean returningHome;
	private SiegeUnitMode resumeMode;
	private BlockPos resumeTrackedBlock;
	private long resumeMiningDeadlineTick;

	public SiegeUnitRecord(UUID mobId) {
		this.mobId = mobId;
	}

	public UUID getMobId() {
		return mobId;
	}

	public UUID getSquadLeaderId() {
		return squadLeaderId;
	}

	public void setSquadLeaderId(UUID squadLeaderId) {
		this.squadLeaderId = squadLeaderId;
	}

	public int getSquadSlot() {
		return squadSlot;
	}

	public void setSquadSlot(int squadSlot) {
		this.squadSlot = Math.max(0, squadSlot);
	}

	public SiegeUnitMode getMode() {
		return mode;
	}

	public void setMode(SiegeUnitMode mode) {
		this.mode = mode == null ? SiegeUnitMode.IDLE : mode;
	}

	public BlockPos getTrackedBlock() {
		return trackedBlock;
	}

	public void setTrackedBlock(BlockPos trackedBlock) {
		this.trackedBlock = trackedBlock == null ? null : trackedBlock.immutable();
	}

	public UUID getInitialChaseId() {
		return initialChaseId;
	}

	public void setInitialChaseId(UUID initialChaseId) {
		this.initialChaseId = initialChaseId;
	}

	public UUID getCurrentChaseId() {
		return currentChaseId;
	}

	public void setCurrentChaseId(UUID currentChaseId) {
		if (this.currentChaseId == null ? currentChaseId != null : !this.currentChaseId.equals(currentChaseId)) {
			lastChaseTargetPos = null;
		}
		this.currentChaseId = currentChaseId;
	}

	public BlockPos getLastChaseTargetPos() {
		return lastChaseTargetPos;
	}

	public void rememberChaseTarget(LivingEntity target) {
		if (target != null) {
			lastChaseTargetPos = target.blockPosition().immutable();
		}
	}

	public boolean isChaseTargetSuppressed(UUID targetId, long gameTime) {
		return targetId != null
				&& targetId.equals(suppressedChaseTargetId)
				&& gameTime < chaseTargetRetryAfterTick;
	}

	public void suppressChaseTarget(UUID targetId, long retryAfterTick) {
		if (targetId == null) {
			return;
		}
		suppressedChaseTargetId = targetId;
		chaseTargetRetryAfterTick = Math.max(chaseTargetRetryAfterTick, retryAfterTick);
	}

	public void clearChaseTargetSuppression(UUID targetId) {
		if (targetId != null && targetId.equals(suppressedChaseTargetId)) {
			suppressedChaseTargetId = null;
			chaseTargetRetryAfterTick = 0L;
		}
	}

	public boolean noteTargetSearchFailure(long gameTime, long recoveryAfterTicks) {
		if (targetSearchFailedSinceTick < 0L) {
			targetSearchFailedSinceTick = gameTime;
		}
		return gameTime - targetSearchFailedSinceTick >= Math.max(1L, recoveryAfterTicks);
	}

	public void clearTargetSearchFailure() {
		targetSearchFailedSinceTick = -1L;
	}

	public boolean isRecoveryWanderRequested() {
		return recoveryWanderRequested;
	}

	public void requestRecoveryWander() {
		recoveryWanderRequested = true;
	}

	/** 丢弃当前失败任务，保留恢复请求供 TravelGoal 进入原版导航恢复。 */
	public void enterRecoveryWander() {
		clearExploring();
		explorationTargetChunk = null;
		mode = SiegeUnitMode.IDLE;
		trackedBlock = null;
		initialChaseId = null;
		currentChaseId = null;
		lastChaseTargetPos = null;
		lockedAggro = false;
		returningHome = false;
		travelMode = null;
		pendingMiningDurationTicks = 0L;
		clearTravelRoute();
		clearTargetSearchFailure();
		recoveryWanderRequested = true;
	}

	public void clearRecoveryWanderRequest() {
		recoveryWanderRequested = false;
	}

	public boolean isFirstTargetRollDone() {
		return firstTargetRollDone;
	}

	public void setFirstTargetRollDone(boolean firstTargetRollDone) {
		this.firstTargetRollDone = firstTargetRollDone;
	}

	/** 标记已用过首次找人概率（1/3）；之后 IDLE 决策用 1/30。 */
	public void markFirstTargetRollDone() {
		firstTargetRollDone = true;
	}

	public SiegeUnitMode getTravelMode() {
		return travelMode;
	}

	public long getMiningDeadlineTick() {
		return miningDeadlineTick;
	}

	public void setMiningDeadlineTick(long miningDeadlineTick) {
		this.miningDeadlineTick = miningDeadlineTick;
	}

	public boolean isMiningSessionExhausted() {
		return miningSessionExhausted;
	}

	/** 到时结束挖掘并回到普通 IDLE；本次袭击不再自动重新接挖掘目标。 */
	public void endTimedMiningSession() {
		miningSessionExhausted = true;
		returnToIdle();
	}

	public ChunkPos getPlannedTargetChunk() {
		return plannedTargetChunk;
	}

	public long getLastRoutePlanTick() {
		return lastRoutePlanTick;
	}

	public void startExploring(long gameTime, int durationTicks) {
		exploreUntilTick = Math.max(exploreUntilTick, gameTime + Math.max(1, durationTicks));
	}

	public boolean isExploring(long gameTime) {
		return gameTime < exploreUntilTick;
	}

	public void clearExploring() {
		exploreUntilTick = 0L;
	}

	public boolean needsRoutePlan(ChunkPos targetChunk, long gameTime, int intervalTicks) {
		return plannedTargetChunk == null
				|| !plannedTargetChunk.equals(targetChunk)
				|| gameTime - lastRoutePlanTick >= Math.max(1, intervalTicks)
				|| chunkRouteIndex >= chunkRoute.size();
	}

	public void setChunkRoute(List<ChunkPos> route, ChunkPos targetChunk, long gameTime) {
		chunkRoute = route == null ? List.of() : List.copyOf(route);
		chunkRouteIndex = 0;
		plannedTargetChunk = targetChunk;
		lastRoutePlanTick = gameTime;
		deferredTravelTargetChunk = null;
		travelRetryAfterTick = 0L;
	}

	public boolean canPlanTravelTo(ChunkPos targetChunk, long gameTime) {
		return deferredTravelTargetChunk == null
				|| !deferredTravelTargetChunk.equals(targetChunk)
				|| gameTime >= travelRetryAfterTick;
	}

	public void deferTravelPlanning(ChunkPos targetChunk, long gameTime, int cooldownTicks) {
		chunkRoute = List.of();
		chunkRouteIndex = 0;
		plannedTargetChunk = targetChunk;
		lastRoutePlanTick = gameTime;
		deferredTravelTargetChunk = targetChunk;
		travelRetryAfterTick = gameTime + Math.max(1, cooldownTicks);
	}

	public ChunkPos getNextTravelChunk(ChunkPos currentChunk) {
		int nextIndex = nextTravelChunkIndex(currentChunk);
		return nextIndex < chunkRoute.size() ? chunkRoute.get(nextIndex) : null;
	}

	public void clearChunkRoute() {
		chunkRoute = List.of();
		chunkRouteIndex = 0;
		plannedTargetChunk = null;
		lastRoutePlanTick = 0L;
		deferredTravelTargetChunk = null;
		travelRetryAfterTick = 0L;
	}

	public void advanceTravelChunk(ChunkPos currentChunk) {
		if (currentChunk == null) {
			return;
		}
		int currentIndex = nextTravelChunkIndex(currentChunk);
		if (currentIndex > chunkRouteIndex && currentIndex <= chunkRoute.size()
				&& currentIndex - 1 < chunkRoute.size()
				&& chunkRoute.get(currentIndex - 1).equals(currentChunk)) {
			chunkRouteIndex = currentIndex;
		}
	}

	private int nextTravelChunkIndex(ChunkPos currentChunk) {
		int nextIndex = chunkRouteIndex;
		if (currentChunk == null) {
			return nextIndex;
		}
		int currentIndex = chunkRoute.indexOf(currentChunk);
		if (currentIndex >= nextIndex) {
			nextIndex = currentIndex + 1;
		}
		while (nextIndex < chunkRoute.size() && chunkRoute.get(nextIndex).equals(currentChunk)) {
			nextIndex++;
		}
		return nextIndex;
	}

	public void assignTravelToAttack(LivingEntity target) {
		clearTargetSearchFailure();
		clearRecoveryWanderRequest();
		clearTravelRoute();
		clearExploring();
		explorationTargetChunk = null;
		mode = SiegeUnitMode.TRAVEL;
		travelMode = SiegeUnitMode.ATTACK;
		trackedBlock = null;
		UUID id = target == null ? null : target.getUUID();
		clearChaseTargetSuppression(id);
		initialChaseId = id;
		currentChaseId = id;
		lastChaseTargetPos = target == null ? null : target.blockPosition().immutable();
	}

	public void assignTravelToDestroy(BlockPos block) {
		assignTravelToDestroy(block, 0L);
	}

	/** @param miningDurationTicks 到达后转 DESTROY 时要带上的限时挖掘时长（0 = 不限时） */
	public void assignTravelToDestroy(BlockPos block, long miningDurationTicks) {
		clearTravelRoute();
		clearExploring();
		explorationTargetChunk = null;
		mode = SiegeUnitMode.TRAVEL;
		travelMode = SiegeUnitMode.DESTROY;
		trackedBlock = block == null ? null : block.immutable();
		initialChaseId = null;
		currentChaseId = null;
		lastChaseTargetPos = null;
		pendingMiningDurationTicks = Math.max(0L, miningDurationTicks);
		miningSessionExhausted = false;
	}

	/** 放弃当前近距离目标，先沿共享区块图向远处探索未知路线。 */
	public void assignTravelToExplore(ChunkPos targetChunk) {
		clearTravelRoute();
		clearExploring();
		mode = SiegeUnitMode.TRAVEL;
		travelMode = null;
		explorationTargetChunk = targetChunk;
		trackedBlock = null;
		initialChaseId = null;
		currentChaseId = null;
		lastChaseTargetPos = null;
		pendingMiningDurationTicks = 0L;
	}

	public ChunkPos getExplorationTargetChunk() {
		return explorationTargetChunk;
	}

	public void finishTravel(long gameTime) {
		SiegeUnitMode next = travelMode;
		long miningDuration = pendingMiningDurationTicks;
		boolean exploration = explorationTargetChunk != null;
		travelMode = null;
		pendingMiningDurationTicks = 0L;
		explorationTargetChunk = null;
		clearTravelRoute();
		if (exploration) {
			returnToIdle();
			startExploring(gameTime, EXPLORATION_LEASE_TICKS);
			return;
		}
		if (next == SiegeUnitMode.ATTACK && currentChaseId != null) {
			mode = SiegeUnitMode.ATTACK;
			return;
		}
		if (next == SiegeUnitMode.DESTROY && trackedBlock != null) {
			mode = SiegeUnitMode.DESTROY;
			miningDeadlineTick = miningDuration > 0L ? gameTime + miningDuration : 0L;
			return;
		}
		returnToIdle();
	}

	public boolean hasLockedAggro() {
		return lockedAggro;
	}

	public boolean hasGuideRetaliationPending() {
		return guideRetaliationTargetId != null
				&& !guideRetaliationTargetId.equals(guideRetaliationConsumedTargetId);
	}

	public UUID getGuideRetaliationTargetId() {
		return guideRetaliationTargetId;
	}

	public void armGuideRetaliation(LivingEntity target) {
		if (target == null) {
			return;
		}
		guideRetaliationConsumedTargetId = null;
		guideRetaliationTargetId = target.getUUID();
	}

	public void consumeGuideRetaliation() {
		if (guideRetaliationTargetId != null) {
			guideRetaliationConsumedTargetId = guideRetaliationTargetId;
		}
	}

	private void clearGuideRetaliation() {
		guideRetaliationTargetId = null;
		guideRetreatUntilTick = 0L;
	}

	public void beginGuideRetreat(LivingEntity target, long untilTick) {
		if (target != null) {
			guideRetaliationTargetId = target.getUUID();
		}
		guideRetreatUntilTick = Math.max(0L, untilTick);
	}

	public boolean isGuideRetreating() {
		return guideRetreatUntilTick > 0L && guideRetaliationTargetId != null;
	}

	public boolean isGuideRetreating(long gameTime) {
		return isGuideRetreating() && gameTime < guideRetreatUntilTick;
	}

	public long getGuideRetreatUntilTick() {
		return guideRetreatUntilTick;
	}

	public void finishGuideRetreat() {
		guideRetreatUntilTick = 0L;
	}

	public boolean isReturningHome() {
		return returningHome;
	}

	/**
	 * 强打断当前工作并锁定追击 {@code target}。已在锁定仇恨中则只换目标，不覆盖恢复快照。
	 */
	public void beginLockedAggro(LivingEntity target) {
		if (!lockedAggro && !returningHome) {
			resumeMode = mode;
			resumeTrackedBlock = trackedBlock;
			resumeMiningDeadlineTick = miningDeadlineTick;
		}
		returningHome = false;
		lockedAggro = true;
		assignAttack(target);
	}

	/** 地狱档丢仇：先 IDLE 回家，保留恢复快照。 */
	public void startReturningHome() {
		clearExploring();
		lockedAggro = false;
		returningHome = true;
		mode = SiegeUnitMode.IDLE;
		trackedBlock = null;
		initialChaseId = null;
		currentChaseId = null;
		lastChaseTargetPos = null;
	}

	/** 到家后接回打断前的 DESTROY / IDLE。 */
	public void finishReturningHome() {
		returningHome = false;
		restoreResumeWork();
	}

	/** 非地狱：丢仇后立刻接回挖块或闲置。 */
	public void releaseLockedAggroAndResume() {
		lockedAggro = false;
		returningHome = false;
		restoreResumeWork();
	}

	private void restoreResumeWork() {
		SiegeUnitMode saved = resumeMode;
		BlockPos savedBlock = resumeTrackedBlock;
		long savedMiningDeadlineTick = resumeMiningDeadlineTick;
		resumeMode = null;
		resumeTrackedBlock = null;
		resumeMiningDeadlineTick = 0L;
		if (saved == SiegeUnitMode.DESTROY && savedBlock != null) {
			assignDestroy(savedBlock, savedMiningDeadlineTick);
			return;
		}
		returnToIdle();
	}

	public void clearAssignments() {
		clearExploring();
		explorationTargetChunk = null;
		trackedBlock = null;
		initialChaseId = null;
		currentChaseId = null;
		lastChaseTargetPos = null;
		clearTravelRoute();
	}

	public void assignDestroy(BlockPos block) {
		assignDestroy(block, 0L);
	}

	private void assignDestroy(BlockPos block, long deadlineTick) {
		clearExploring();
		explorationTargetChunk = null;
		mode = SiegeUnitMode.DESTROY;
		trackedBlock = block == null ? null : block.immutable();
		initialChaseId = null;
		currentChaseId = null;
		lastChaseTargetPos = null;
		lockedAggro = false;
		returningHome = false;
		miningDeadlineTick = Math.max(0L, deadlineTick);
		miningSessionExhausted = false;
		clearTravelRoute();
	}

	/** 限时挖掘：到 {@code deadlineTick} 后由 IDLE 决策重新评估，而非挖穿当前块才算完。 */
	public void assignTimedMining(BlockPos block, long deadlineTick) {
		assignDestroy(block);
		miningDeadlineTick = deadlineTick;
	}

	public void assignAttack(LivingEntity target) {
		clearTargetSearchFailure();
		clearRecoveryWanderRequest();
		clearExploring();
		explorationTargetChunk = null;
		mode = SiegeUnitMode.ATTACK;
		trackedBlock = null;
		UUID id = target == null ? null : target.getUUID();
		clearChaseTargetSuppression(id);
		initialChaseId = id;
		currentChaseId = id;
		lastChaseTargetPos = target == null ? null : target.blockPosition().immutable();
		clearTravelRoute();
	}

	public void assignIdle() {
		mode = SiegeUnitMode.IDLE;
		trackedBlock = null;
		// 保留追击 UUID 供 FREE 阶段映射；ASSAULT 下 IDLE 不追击
	}

	/** 目标失效：清追踪并回到 IDLE，供下一次掷骰。 */
	public void returnToIdle() {
		mode = SiegeUnitMode.IDLE;
		explorationTargetChunk = null;
		trackedBlock = null;
		initialChaseId = null;
		currentChaseId = null;
		lastChaseTargetPos = null;
		lockedAggro = false;
		clearGuideRetaliation();
		returningHome = false;
		recoveryWanderRequested = false;
		targetSearchFailedSinceTick = -1L;
		resumeMode = null;
		resumeTrackedBlock = null;
		long savedMiningDeadlineTick = resumeMiningDeadlineTick;
		resumeMiningDeadlineTick = 0L;
		miningDeadlineTick = 0L;
		clearTravelRoute();
	}

	private void clearTravelRoute() {
		travelMode = null;
		pendingMiningDurationTicks = 0L;
		chunkRoute = List.of();
		chunkRouteIndex = 0;
		plannedTargetChunk = null;
		lastRoutePlanTick = 0L;
		deferredTravelTargetChunk = null;
		travelRetryAfterTick = 0L;
	}

	public boolean matches(Mob mob) {
		return mob != null && mobId.equals(mob.getUUID());
	}
}

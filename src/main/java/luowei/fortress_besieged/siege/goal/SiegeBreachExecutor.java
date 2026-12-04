package luowei.fortress_besieged.siege.goal;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import luowei.fortress_besieged.FortressBesieged;
import luowei.fortress_besieged.siege.SiegeCluster;
import luowei.fortress_besieged.siege.path.SiegePathCostConfig;
import luowei.fortress_besieged.siege.pbs.PbsTerritoryAdapter;

/**
 * 按队列执行 WALK / PLACE / BREAK。走路用 MoveControl 跟格，不用原版 PathNavigation。
 * WALK 超时返回 STUCK；路上 BREAK 被挖掉时改成 WALK，不整段重规划。
 */
public final class SiegeBreachExecutor {
	private static final double WALK_SPEED = 1.0D;
	private static final double WATER_WALK_SPEED = 1.4D;
	private static final int PLACE_TIMEOUT_TICKS = 40;

	enum Status {
		RUNNING,
		FINISHED,
		/** WALK（或执行层判定卡住的一步）超时。 */
		STUCK,
		FAILED
	}

	private final List<BreachAction> actions = new ArrayList<>();
	private int index;
	private int ticksOnAction;
	private float breakProgress;
	private int lastProgress = -1;

	void setActions(List<BreachAction> actions) {
		this.actions.clear();
		if (actions != null && !actions.isEmpty()) {
			this.actions.addAll(actions);
		}
		this.index = 0;
		this.ticksOnAction = 0;
		this.breakProgress = 0.0F;
		this.lastProgress = -1;
	}

	void clearCrack(ServerLevel level, Mob mob) {
		if (level == null || mob == null || index >= actions.size()) {
			return;
		}
		BreachAction current = actions.get(index);
		if (current.type() == BreachAction.Type.BREAK) {
			level.destroyBlockProgress(mob.getId(), current.pos(), -1);
		}
	}

	void clear() {
		actions.clear();
		index = 0;
		ticksOnAction = 0;
		breakProgress = 0.0F;
		lastProgress = -1;
	}

	boolean isFinished() {
		return index >= actions.size();
	}

	boolean isBreaking() {
		return index < actions.size() && actions.get(index).type() == BreachAction.Type.BREAK;
	}

	BlockPos getCurrentBreakTarget() {
		if (!isBreaking()) {
			return null;
		}
		return actions.get(index).pos();
	}

	float getBreakProgress() {
		return isBreaking() ? breakProgress : 0.0F;
	}

	BlockPos getCurrentWalkTarget() {
		if (index >= actions.size()) {
			return null;
		}
		BreachAction current = actions.get(index);
		return current.type() == BreachAction.Type.WALK ? current.pos() : null;
	}

	BreachAction getCurrentAction() {
		return index < actions.size() ? actions.get(index) : null;
	}

	BlockPos getNextActionTarget(BreachAction.Type type) {
		if (type == null) {
			return null;
		}
		for (int i = index; i < actions.size(); i++) {
			BreachAction action = actions.get(i);
			if (action.type() == type) {
				return action.pos();
			}
		}
		return null;
	}

	/**
	 * Turns a timed-out WALK into a direct break of its collision channel. This catches
	 * routes that appear jumpable or droppable to the block planner but are not traversable
	 * by the mob's actual MoveControl.
	 *
	 * @return the queued BREAK position, or {@code null} when no breakable blocker exists
	 */
	BlockPos replaceCurrentWalkWithBreak(ServerLevel level, Mob mob) {
		BlockPos walkTarget = getCurrentWalkTarget();
		if (level == null || mob == null || walkTarget == null) {
			return null;
		}
		BlockPos feet = mob.blockPosition();
		List<BlockPos> candidates = new ArrayList<>(4);
		Direction direction = horizontalDirectionToward(feet, walkTarget);
		if (direction != null) {
			BlockPos forward = feet.relative(direction);
			candidates.add(forward);
			candidates.add(forward.above());
		}
		candidates.add(walkTarget);
		candidates.add(walkTarget.above());
		if (walkTarget.getY() < feet.getY()) {
			// A low doorway may require opening the floor before MoveControl can descend.
			candidates.add(feet.below());
			candidates.add(walkTarget.below());
		}
		SiegePathCostConfig config = SiegePathCostConfig.get();
		for (BlockPos candidate : candidates) {
			if (SiegeApproachPlanner.isSolid(level, candidate)
					&& blocksWalkCorridor(level, mob, candidate, walkTarget)
					&& !config.isImpassable(level, candidate)
					&& config.breakCost(level, candidate).isPresent()) {
				setActions(List.of(new BreachAction(BreachAction.Type.BREAK, candidate)));
				return candidate;
			}
		}
		return null;
	}

	private static boolean blocksWalkCorridor(
			ServerLevel level,
			Mob mob,
			BlockPos candidate,
			BlockPos walkTarget
	) {
		var shape = level.getBlockState(candidate).getCollisionShape(level, candidate);
		if (shape.isEmpty()) {
			return false;
		}
		AABB body = mob.getBoundingBox();
		Vec3 delta = Vec3.atBottomCenterOf(walkTarget).subtract(mob.position());
		AABB corridor = new AABB(
				Math.min(body.minX, body.minX + delta.x),
				Math.min(body.minY, body.minY + delta.y),
				Math.min(body.minZ, body.minZ + delta.z),
				Math.max(body.maxX, body.maxX + delta.x),
				Math.max(body.maxY, body.maxY + delta.y),
				Math.max(body.maxZ, body.maxZ + delta.z)).inflate(0.01D);
		AABB collision = shape.bounds().move(candidate.getX(), candidate.getY(), candidate.getZ());
		return collision.intersects(corridor);
	}

	private static Direction horizontalDirectionToward(BlockPos from, BlockPos to) {
		int dx = to.getX() - from.getX();
		int dz = to.getZ() - from.getZ();
		if (Math.abs(dx) >= Math.abs(dz) && dx != 0) {
			return dx > 0 ? Direction.EAST : Direction.WEST;
		}
		if (dz != 0) {
			return dz > 0 ? Direction.SOUTH : Direction.NORTH;
		}
		return null;
	}

	/**
	 * 队列中尚未执行完的 {@code BREAK pos} 改成 {@code WALK pos}（块已不在，走路即可）。
	 * 不重搜整条路。
	 *
	 * @return 是否改写了至少一步
	 */
	boolean rewriteBreakToWalk(ServerLevel level, Mob mob, BlockPos pos) {
		if (pos == null || index >= actions.size()) {
			return false;
		}
		boolean changed = false;
		for (int i = index; i < actions.size(); i++) {
			BreachAction action = actions.get(i);
			if (action.type() != BreachAction.Type.BREAK || !pos.equals(action.pos())) {
				continue;
			}
			if (i == index && level != null && mob != null) {
				level.destroyBlockProgress(mob.getId(), pos, -1);
			}
			actions.set(i, new BreachAction(BreachAction.Type.WALK, action.pos()));
			changed = true;
			if (i == index) {
				ticksOnAction = 0;
				breakProgress = 0.0F;
				lastProgress = -1;
			}
		}
		return changed;
	}

	Status tick(Mob mob, SiegeCluster cluster, BlockPos assigned) {
		if (!(mob.level() instanceof ServerLevel serverLevel) || assigned == null) {
			return Status.FAILED;
		}
		if (index >= actions.size()) {
			return Status.FINISHED;
		}
		BreachAction action = actions.get(index);
		ticksOnAction++;
		return switch (action.type()) {
			case WALK -> tickWalk(serverLevel, mob, cluster, action.pos(), assigned);
			case PLACE -> tickPlace(serverLevel, mob, cluster, action.pos(), assigned);
			case BREAK -> tickBreak(serverLevel, mob, cluster, action.pos(), assigned);
		};
	}

	private Status tickWalk(
			ServerLevel level,
			Mob mob,
			SiegeCluster cluster,
			BlockPos pos,
			BlockPos assigned
	) {
		if (!SiegeApproachPlanner.isBodyClear(level, pos)) {
			if (!SiegeAiHelper.prefersConstruction(mob)
					|| !queueWalkClearanceBreaks(level, mob, pos, assigned)) {
				return Status.STUCK;
			}
			return Status.RUNNING;
		}
		BlockPos feet = mob.blockPosition();
		if (feet.equals(pos)) {
			advance();
			return index >= actions.size() ? Status.FINISHED : Status.RUNNING;
		}
		int timeout = SiegePathCostConfig.get().walkTimeoutTicks;
		if (ticksOnAction >= timeout) {
			FortressBesieged.LOGGER.debug(
					"[siege destroy] WALK_TIMEOUT mob={} uuid={} walkTo={} ticks={} timeout={}",
					mob.getType().getDescriptionId(),
					mob.getUUID(),
					pos,
					ticksOnAction,
					timeout);
			return Status.STUCK;
		}
		if (ticksOnAction == 1) {
			// 清残留 path，避免 navigation.tick 覆盖 MoveControl；不用原版导航走路
			mob.getNavigation().stop();
			FortressBesieged.LOGGER.debug(
					"[siege destroy] walkTo={} mob={} uuid={}",
					pos,
					mob.getType().getDescriptionId(),
					mob.getUUID());
		}
		mob.getLookControl().setLookAt(Vec3.atBottomCenterOf(pos));
		double speed = mob.isInWater() || mob.level().getFluidState(pos).is(FluidTags.WATER)
				? WATER_WALK_SPEED
				: WALK_SPEED;
		Vec3 destination = cluster.separateMovementTarget(mob, Vec3.atBottomCenterOf(pos));
		mob.getMoveControl().setWantedPosition(destination.x, destination.y, destination.z, speed);
		if (pos.getY() > feet.getY() && mob.onGround()) {
			mob.getJumpControl().jump();
		} else {
			SiegeAiHelper.tickWaterFloat(mob);
		}
		return Status.RUNNING;
	}

	private boolean queueWalkClearanceBreaks(
			ServerLevel level,
			Mob mob,
			BlockPos walkTarget,
			BlockPos assigned
	) {
		List<BlockPos> blocked = new ArrayList<>(2);
		for (BlockPos cell : List.of(walkTarget, walkTarget.above())) {
			if (SiegeApproachPlanner.isPassable(level, cell)) {
				continue;
			}
			if (cell.equals(assigned)
					|| !SiegeApproachPlanner.isSolid(level, cell)
					|| SiegeApproachPlanner.isUnbreakable(level, cell)) {
				return false;
			}
			blocked.add(cell);
		}
		if (blocked.isEmpty()) {
			return false;
		}
		for (int offset = 0; offset < blocked.size(); offset++) {
			actions.add(index + offset, new BreachAction(BreachAction.Type.BREAK, blocked.get(offset)));
		}
		ticksOnAction = 0;
		breakProgress = 0.0F;
		lastProgress = -1;
		FortressBesieged.LOGGER.debug(
				"[siege breach] CLEAR_WALK_HEAD mob={} walkTo={} blocks={}",
				mob.getUUID(),
				walkTarget,
				blocked);
		return true;
	}

	private Status tickPlace(ServerLevel level, Mob mob, SiegeCluster cluster, BlockPos pos, BlockPos assigned) {
		if (pos.equals(assigned)) {
			return Status.FAILED;
		}
		if (SiegeApproachPlanner.isSturdySupport(level, pos) && SiegeApproachPlanner.isSolid(level, pos)) {
			advance();
			return index >= actions.size() ? Status.FINISHED : Status.RUNNING;
		}
		if (!SiegeApproachPlanner.canPlaceCobble(level, pos, assigned)) {
			return Status.FAILED;
		}
		AABB box = new AABB(pos);
		if (box.intersects(mob.getBoundingBox())) {
			mob.getNavigation().stop();
			mob.getLookControl().setLookAt(Vec3.atBottomCenterOf(pos.above()));
			moveAwayFromPlacement(level, mob, pos, assigned);
			if (mob.isInWater()) {
				SiegeAiHelper.tickWaterFloat(mob);
				if (mob.onGround()) {
					mob.getJumpControl().jump();
				}
			}
			if (ticksOnAction >= PLACE_TIMEOUT_TICKS) {
				FortressBesieged.LOGGER.debug(
						"[siege breach] PLACE_SELF_BLOCKED mob={} pos={} ticks={}",
						mob.getUUID(),
						pos,
						ticksOnAction);
				return Status.STUCK;
			}
			return Status.RUNNING;
		}
		boolean occupied = !level.getEntities(mob, box, SiegeBreachExecutor::blocksPlacement).isEmpty();
		if (occupied) {
			AABB placementBox = new AABB(pos);
			List<Mob> blockers = level.getEntitiesOfClass(
					Mob.class,
					placementBox.inflate(0.05D),
					candidate -> candidate != mob
							&& blocksPlacement(candidate)
							&& candidate.getBoundingBox().intersects(placementBox));
			for (Mob blocker : blockers) {
				cluster.markPlacementYield(blocker);
				blocker.getNavigation().stop();
				moveAwayFromPlacement(level, blocker, pos, assigned);
			}
			mob.getNavigation().stop();
			mob.getLookControl().setLookAt(Vec3.atBottomCenterOf(pos));
			moveAwayFromPlacement(level, mob, pos, assigned);
			if (mob.isInWater()) {
				SiegeAiHelper.tickWaterFloat(mob);
				if (mob.onGround()) {
					mob.getJumpControl().jump();
				}
			}
			if (ticksOnAction >= PLACE_TIMEOUT_TICKS) {
				FortressBesieged.LOGGER.debug(
						"[siege breach] PLACE_ENTITY_BLOCKED mob={} pos={} ticks={}",
						mob.getUUID(),
						pos,
						ticksOnAction);
				return Status.STUCK;
			}
			return Status.RUNNING;
		}
		int placeTicks = SiegeAiHelper.prefersConstruction(mob)
				? Math.max(1, SiegePathCostConfig.get().placeTickBase / 3)
				: SiegePathCostConfig.get().placeTickBase;
		if (ticksOnAction < placeTicks) {
			return Status.RUNNING;
		}
		if (!level.setBlock(pos, Blocks.COBBLESTONE.defaultBlockState(), 3)) {
			return Status.FAILED;
		}
		PbsTerritoryAdapter.notifyErosionBlockPlaced(level, pos);
		cluster.onRouteBlockPlaced(pos);
		advance();
		return index >= actions.size() ? Status.FINISHED : Status.RUNNING;
	}

	private static boolean moveAwayFromPlacement(
			ServerLevel level, Mob mob, BlockPos placement, BlockPos assigned) {
		for (int radius = 1; radius <= 2; radius++) {
			for (Direction direction : Direction.Plane.HORIZONTAL) {
				BlockPos candidate = placement.relative(direction, radius);
				if (candidate.equals(assigned)
						|| !SiegeApproachPlanner.isBodyClear(level, candidate)
						|| !SiegeApproachPlanner.isSturdySupport(level, candidate.below())) {
					continue;
				}
				Vec3 delta = Vec3.atBottomCenterOf(candidate).subtract(mob.position());
				AABB candidateBox = mob.getBoundingBox().move(delta.x, delta.y, delta.z);
				if (!level.getEntities(mob, candidateBox, SiegeBreachExecutor::blocksPlacement).isEmpty()) {
					continue;
				}
				mob.getLookControl().setLookAt(Vec3.atBottomCenterOf(candidate));
				mob.getMoveControl().setWantedPosition(
						candidate.getX() + 0.5D,
						candidate.getY(),
						candidate.getZ() + 0.5D,
						WALK_SPEED);
				return true;
			}
		}
		return false;
	}

	private Status tickBreak(
			ServerLevel level,
			Mob mob,
			SiegeCluster cluster,
			BlockPos pos,
			BlockPos assigned
	) {
		if (pos.equals(assigned)) {
			// 不跳过 assigned BREAK：交给 Goal 按挖掘盒 tickBreakAssigned，避免空过后再因旧 reach 不敲
			return Status.FINISHED;
		}
		BlockState state = level.getBlockState(pos);
		if (state.isAir() || (!SiegeApproachPlanner.isSolid(level, pos) && !SiegeApproachPlanner.isFluid(level, pos))) {
			level.destroyBlockProgress(mob.getId(), pos, -1);
			advance();
			return index >= actions.size() ? Status.FINISHED : Status.RUNNING;
		}
		if (state.getDestroySpeed(level, pos) < 0.0F) {
			level.destroyBlockProgress(mob.getId(), pos, -1);
			return Status.FAILED;
		}
		mob.getLookControl().setLookAt(Vec3.atCenterOf(pos));
		mob.getNavigation().stop();
		breakProgress += SiegeMining.tickProgress(
				mob, state, level, pos, SiegePathCostConfig.get().breakTickBase);
		int progress = SiegeMining.crackStage(breakProgress);
		if (progress != lastProgress) {
			lastProgress = progress;
			level.destroyBlockProgress(mob.getId(), pos, progress);
		}
		if (breakProgress < 1.0F) {
			return Status.RUNNING;
		}
		boolean playerPlaced = PbsTerritoryAdapter.isPlayerPlacedBlock(level, pos);
		boolean tracked = cluster.isTrackedBlock(pos);
		boolean destroyed = level.destroyBlock(pos, false, mob);
		boolean gone = level.getBlockState(pos).isAir();
		level.destroyBlockProgress(mob.getId(), pos, -1);
		if (!(destroyed || gone)) {
			return Status.FAILED;
		}
		if (playerPlaced) {
			PbsTerritoryAdapter.notifyBlockRemoved(level, pos);
		}
		if (tracked) {
			cluster.onTrackedBlockDestroyed(pos, mob);
		}
		cluster.onRouteBlockRemoved(pos);
		advance();
		return index >= actions.size() ? Status.FINISHED : Status.RUNNING;
	}

	private void advance() {
		index++;
		ticksOnAction = 0;
		breakProgress = 0.0F;
		lastProgress = -1;
	}

	private static boolean blocksPlacement(Entity entity) {
		return entity.isAlive() && entity.isPickable() && !(entity instanceof ItemEntity);
	}
}

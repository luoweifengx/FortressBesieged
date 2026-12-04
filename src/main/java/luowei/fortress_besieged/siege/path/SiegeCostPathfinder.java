package luowei.fortress_besieged.siege.path;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.PriorityQueue;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import luowei.fortress_besieged.siege.goal.BreachAction;
import luowei.fortress_besieged.siege.goal.SiegeApproachPlanner;

/**
 * DESTROY 两段寻路：以 assigned 为中心的切比雪夫立方盒内代价 A*；
 * 盒外为有界 x 前沿贪心（默认 x=2），一次规划产出完整 WALK/BREAK/PLACE 队列。
 * 终点为挖掘盒内（切比雪夫 mineReach）且非 assigned 本身的立足格。
 */
public final class SiegeCostPathfinder {
	private static final int HIGH_TARGET_RISE = 3;
	private static final int UPWARD_PILLAR_PENALTY = 32;
	private static final int UPWARD_DIG_PENALTY = 32;
	private static final int CONSTRUCTION_VERTICAL_FALLBACK_PENALTY = 128;
	private static final int VERTICAL_FALLBACK_LEVELS = 8;
	private static final int PICKAXE_HORIZONTAL_SEARCH_RADIUS = 32;
	private static final int PICKAXE_VERTICAL_SEARCH_RADIUS = 48;
	private static final int PICKAXE_ENDPOINT_VERTICAL_MARGIN = 48;
	private static final int PICKAXE_NODE_BUDGET_MULTIPLIER = 4;
	private static final Direction[] VERTICAL_STAIR_DIRECTIONS = {
			Direction.EAST,
			Direction.SOUTH,
			Direction.WEST,
			Direction.NORTH
	};

	private SiegeCostPathfinder() {
	}

	public static final class Result {
		public static final String MODE_NONE = "none";
		public static final String MODE_ASTAR = "astar";
		public static final String MODE_GREEDY = "greedy";
		public static final String MODE_GREEDY_ASTAR = "greedy_astar";
		/** @deprecated 旧盒外 realtime；保留常量以免日志/外部引用崩溃 */
		@Deprecated
		public static final String MODE_REALTIME = "realtime";

		public final List<BreachAction> actions;
		public final double cost;
		public final int expanded;
		public final String mode;

		private Result(List<BreachAction> actions, double cost, int expanded, String mode) {
			this.actions = List.copyOf(actions);
			this.cost = cost;
			this.expanded = expanded;
			this.mode = mode;
		}

		public static Result empty() {
			return new Result(List.of(), 0.0D, 0, MODE_NONE);
		}
	}

	/**
	 * 按是否在局部立方盒内分发。盒外一次贪心到盒入口，再拼盒内 A* 成完整队列。
	 */
	public static Result find(Mob mob, BlockPos assigned) {
		if (mob == null || assigned == null || !(mob.level() instanceof Level)) {
			return null;
		}
		SiegePathCostConfig cfg = SiegePathCostConfig.get();
		if (inReach(mob.blockPosition(), assigned, cfg)) {
			return Result.empty();
		}
		if (inLocalBox(mob.blockPosition(), assigned, cfg)) {
			return findAstar(mob, assigned);
		}
		return findGreedyThenAstar(mob, assigned);
	}

	/**
	 * 怪与 assigned 同时落在切比雪夫立方盒内：
	 * {@code max(|dx|,|dz|) <= localBoxXz} 且 {@code |dy| <= localBoxY}（默认均为 16 → 约 33³）。
	 */
	public static boolean inLocalBox(BlockPos foot, BlockPos assigned, SiegePathCostConfig cfg) {
		if (foot == null || assigned == null || cfg == null) {
			return false;
		}
		int dx = Math.abs(foot.getX() - assigned.getX());
		int dy = Math.abs(foot.getY() - assigned.getY());
		int dz = Math.abs(foot.getZ() - assigned.getZ());
		return Math.max(dx, dz) <= cfg.localBoxXz && dy <= cfg.localBoxY;
	}

	/**
	 * 盒内代价 A*：搜索范围钳在 assigned 的局部盒内。
	 */
	public static Result findAstar(Mob mob, BlockPos assigned) {
		return findAstar(mob, assigned, false);
	}

	public static Result findAstar(Mob mob, BlockPos assigned, boolean preferConstruction) {
		if (mob == null || assigned == null || !(mob.level() instanceof Level level)) {
			return null;
		}
		return findAstarFrom(level, mob.blockPosition(), assigned, 0, preferConstruction);
	}

	/**
	 * 近距离移动使用覆盖起点和终点的完整 A*，避免起点刚好落在普通局部盒外时退化为窄前沿贪心。
	 */
	public static Result findNearby(Mob mob, BlockPos assigned, int margin) {
		return findNearby(mob, assigned, margin, false);
	}

	/**
	 * 近距离路线的可选施工偏好。施工偏好不会禁用涉水，只会让本次规划更愿意
	 * 为受限地形支付 PLACE/BREAK 代价。
	 */
	public static Result findNearby(Mob mob, BlockPos assigned, int margin, boolean preferConstruction) {
		if (mob == null || assigned == null || !(mob.level() instanceof Level level)) {
			return null;
		}
		int searchMargin = preferConstruction
				? Math.max(PICKAXE_ENDPOINT_VERTICAL_MARGIN, margin)
				: Math.max(4, margin);
		return findAstarFrom(level, mob.blockPosition(), assigned, searchMargin, preferConstruction);
	}

	/**
	 * 近距离纯步行路线。不会生成 BREAK 或 PLACE，用来确认绕路确实不可行后再考虑破墙。
	 */
	public static Result findNearbyWalkOnly(Mob mob, BlockPos assigned, int margin) {
		if (mob == null || assigned == null || !(mob.level() instanceof Level level)) {
			return null;
		}
		return findAstarFrom(
				level,
				mob.blockPosition(),
				assigned,
				Math.max(4, margin),
				false,
				false);
	}

	/**
	 * Last-resort route for non-guide units after ordinary navigation and chunk routing fail.
	 * The vertical segment is allowed to build upward stairs or dig downward; the remaining
	 * segment is deliberately walk-only so ordinary units do not enter normal construction
	 * pathfinding on every route attempt.
	 */
	public static Result findVerticalFallback(Mob mob, BlockPos assigned) {
		if (mob == null || assigned == null || !(mob.level() instanceof Level level)) {
			return null;
		}
		BlockPos start = mob.blockPosition();
		if (start.equals(assigned)) {
			return null;
		}
		SiegePathCostConfig cfg = SiegePathCostConfig.get();
		Result best = null;
		for (int delta = -VERTICAL_FALLBACK_LEVELS; delta <= VERTICAL_FALLBACK_LEVELS; delta++) {
			if (delta == 0) {
				continue;
			}
			VerticalSegment vertical = buildVerticalSegment(level, start, assigned, delta, cfg);
			if (vertical == null) {
				continue;
			}
			Result horizontal = findGreedyThenAstar(level, vertical.end, assigned, false);
			if (horizontal == null) {
				continue;
			}
			List<BreachAction> actions = new ArrayList<>(
					vertical.actions.size() + horizontal.actions.size());
			actions.addAll(vertical.actions);
			actions.addAll(horizontal.actions);
			String mode = delta > 0 ? "vertical_up" : "vertical_down";
			Result candidate = new Result(
					actions,
					vertical.cost + horizontal.cost,
					vertical.actions.size() + horizontal.expanded,
					mode);
			if (best == null || candidate.cost < best.cost) {
				best = candidate;
			}
		}
		return best;
	}

	private static VerticalSegment buildVerticalSegment(
			Level level,
			BlockPos start,
			BlockPos assigned,
			int delta,
			SiegePathCostConfig cfg
	) {
		List<BreachAction> actions = new ArrayList<>(Math.abs(delta) * 3);
		BlockPos current = start;
		int cost = 0;
		for (int stepIndex = 0; stepIndex < Math.abs(delta); stepIndex++) {
			if (delta > 0) {
				BlockPos overhead = current.above();
				int overheadCost = appendBreak(level, overhead, assigned, cfg, actions);
				if (overheadCost < 0) {
					return null;
				}
				cost += overheadCost;
				Direction direction = VERTICAL_STAIR_DIRECTIONS[stepIndex % VERTICAL_STAIR_DIRECTIONS.length];
				BlockPos next = current.relative(direction).above();
				if (!withinVerticalWorld(level, next) || next.equals(assigned)) {
					return null;
				}
				Step stair = buildStep(
						level,
						assigned,
						cfg,
						current,
						next,
						false,
						null,
						false,
						true);
				if (stair == null) {
					return null;
				}
				actions.addAll(stair.actions);
				cost += stair.cost;
				current = next;
			} else {
				BlockPos next = current.below();
				if (!withinVerticalWorld(level, next) || next.equals(assigned)) {
					return null;
				}
				Step dig = buildVerticalDownStep(level, assigned, next, cfg);
				if (dig == null) {
					return null;
				}
				actions.addAll(dig.actions);
				cost += dig.cost;
				current = next;
			}
		}
		return new VerticalSegment(current, actions, cost);
	}

	private static Step buildVerticalDownStep(
			Level level,
			BlockPos assigned,
			BlockPos next,
			SiegePathCostConfig cfg
	) {
		List<BreachAction> actions = new ArrayList<>(2);
		int cost = 0;
		if (!SiegeApproachPlanner.isPassable(level, next)
				&& !SiegeApproachPlanner.isFluid(level, next)) {
			int breakCost = appendBreak(level, next, assigned, cfg, actions);
			if (breakCost < 0) {
				return null;
			}
			cost += breakCost;
		}
		if (!SiegeApproachPlanner.isFluid(level, next)
				&& !SiegeApproachPlanner.isPassable(level, next)
				&& !SiegeApproachPlanner.isSolid(level, next)) {
			return null;
		}
		actions.add(new BreachAction(BreachAction.Type.WALK, next));
		return new Step(actions, cost + cfg.airCost);
	}

	private static int appendBreak(
			Level level,
			BlockPos pos,
			BlockPos assigned,
			SiegePathCostConfig cfg,
			List<BreachAction> actions
	) {
		if (SiegeApproachPlanner.isPassable(level, pos)
				|| SiegeApproachPlanner.isFluid(level, pos)) {
			return 0;
		}
		if (pos.equals(assigned) || !SiegeApproachPlanner.isSolid(level, pos)) {
			return -1;
		}
		OptionalInt breakCost = cfg.breakCost(level, pos);
		if (breakCost.isEmpty()) {
			return -1;
		}
		actions.add(new BreachAction(BreachAction.Type.BREAK, pos));
		return breakCost.getAsInt();
	}

	private static boolean withinVerticalWorld(Level level, BlockPos pos) {
		return pos.getY() >= level.getMinY() + 1
				&& pos.getY() <= level.getMaxY() - 2;
	}

	/**
	 * Bounded construction probe for the vanilla-navigation fast path. This intentionally
	 * limits node expansion; the caller can fall back to the complete nearby search when
	 * a short BREAK/PLACE detour is not found.
	 */
	public static Result findNearbyBounded(
			Mob mob,
			BlockPos assigned,
			int margin,
			boolean preferConstruction,
			int maxNodes
	) {
		return findNearbyBounded(mob, assigned, margin, preferConstruction, preferConstruction, maxNodes);
	}

	public static Result findNearbyBounded(
			Mob mob,
			BlockPos assigned,
			int margin,
			boolean preferConstruction,
			boolean allowConstruction,
			int maxNodes
	) {
		if (mob == null || assigned == null || !(mob.level() instanceof Level level)) {
			return null;
		}
		return findAstarFrom(
				level,
				mob.blockPosition(),
				assigned,
				Math.max(4, margin),
				preferConstruction,
				Math.max(32, maxNodes),
				allowConstruction);
	}

	/**
	 * 盒外 x 前沿贪心到局部盒入口，再接盒内 A*，返回完整动作队列。
	 */
	public static Result findGreedyThenAstar(Mob mob, BlockPos assigned) {
		return findGreedyThenAstar(mob, assigned, false);
	}

	/** See {@link #findNearby(Mob, BlockPos, int, boolean)}. */
	public static Result findGreedyThenAstar(Mob mob, BlockPos assigned, boolean preferConstruction) {
		if (mob == null || assigned == null || !(mob.level() instanceof Level level)) {
			return null;
		}
		return findGreedyThenAstar(level, mob.blockPosition(), assigned, preferConstruction);
	}

	public static Result findBetween(Level level, BlockPos start, BlockPos assigned) {
		return findGreedyThenAstar(level, start, assigned);
	}

	private static Result findGreedyThenAstar(Level level, BlockPos start, BlockPos assigned) {
		return findGreedyThenAstar(level, start, assigned, false);
	}

	private static Result findGreedyThenAstar(
			Level level,
			BlockPos start,
			BlockPos assigned,
			boolean preferConstruction
	) {
		if (level == null || start == null || assigned == null) {
			return null;
		}
		SiegePathCostConfig cfg = SiegePathCostConfig.get();
		if (inReach(start, assigned, cfg)) {
			return Result.empty();
		}
		if (inLocalBox(start, assigned, cfg)) {
			return findAstarFrom(level, start, assigned, 0, preferConstruction);
		}

		GreedyOutcome greedy = runGreedyToBox(level, start, assigned, cfg, preferConstruction);
		if (greedy == null) {
			return null;
		}
		List<BreachAction> actions = reconstruct(start, greedy.entry, greedy.came);
		if (actions.isEmpty() && !greedy.entry.equals(start)) {
			return null;
		}
		if (inReach(greedy.entry, assigned, cfg)) {
			return new Result(actions, greedy.g, greedy.expanded, Result.MODE_GREEDY);
		}

		Result inside = findAstarFrom(level, greedy.entry, assigned, 0, preferConstruction);
		if (inside == null) {
			// 至少送到盒内立足格，Goal 可立即再规划盒内 A*
			return new Result(actions, greedy.g, greedy.expanded, Result.MODE_GREEDY);
		}
		if (inside.actions.isEmpty()) {
			return new Result(actions, greedy.g, greedy.expanded, Result.MODE_GREEDY);
		}
		List<BreachAction> combined = new ArrayList<>(actions.size() + inside.actions.size());
		combined.addAll(actions);
		combined.addAll(inside.actions);
		return new Result(combined, greedy.g + inside.cost, greedy.expanded + inside.expanded, Result.MODE_GREEDY_ASTAR);
	}

	/**
	 * @deprecated 使用 {@link #findGreedyThenAstar}；保留以免旧调用方编译失败。
	 */
	@Deprecated
	public static Result findRealtime(Mob mob, BlockPos assigned) {
		return findGreedyThenAstar(mob, assigned);
	}

	static Result findAstarFrom(Level level, BlockPos start, BlockPos assigned) {
		return findAstarFrom(level, start, assigned, 0, false);
	}

	private static Result findAstarFrom(
			Level level,
			BlockPos start,
			BlockPos assigned,
			int endpointMargin,
			boolean preferConstruction
	) {
		return findAstarFrom(
				level,
				start,
				assigned,
				endpointMargin,
				preferConstruction,
				searchNodeBudget(SiegePathCostConfig.get(), preferConstruction),
				preferConstruction);
	}

	private static Result findAstarFrom(
			Level level,
			BlockPos start,
			BlockPos assigned,
			int endpointMargin,
			boolean preferConstruction,
			int maxNodes
	) {
		return findAstarFrom(
				level,
				start,
				assigned,
				endpointMargin,
				preferConstruction,
				maxNodes,
				preferConstruction);
	}

	private static Result findAstarFrom(
			Level level,
			BlockPos start,
			BlockPos assigned,
			int endpointMargin,
			boolean preferConstruction,
			boolean allowConstruction
	) {
		return findAstarFrom(
				level,
				start,
				assigned,
				endpointMargin,
				preferConstruction,
			searchNodeBudget(SiegePathCostConfig.get(), preferConstruction),
				allowConstruction);
	}

	private static Result findAstarFrom(
			Level level,
			BlockPos start,
			BlockPos assigned,
			int endpointMargin,
			boolean preferConstruction,
			int maxNodes,
			boolean allowConstruction
	) {
		if (level == null || start == null || assigned == null) {
			return null;
		}
		SiegePathCostConfig cfg = SiegePathCostConfig.get();
		if (inReach(start, assigned, cfg)) {
			return Result.empty();
		}

		int minX;
		int maxX;
		int minY;
		int maxY;
		int minZ;
		int maxZ;
		int horizontalRadius = horizontalSearchRadius(cfg, preferConstruction);
		if (endpointMargin > 0) {
			int margin = Math.max(4, endpointMargin);
			int horizontalMargin = preferConstruction
					? Math.max(PICKAXE_HORIZONTAL_SEARCH_RADIUS, margin)
					: margin;
			int verticalMargin = preferConstruction
					? Math.max(PICKAXE_ENDPOINT_VERTICAL_MARGIN, margin)
					: margin;
			minX = Math.min(start.getX(), assigned.getX()) - horizontalMargin;
			maxX = Math.max(start.getX(), assigned.getX()) + horizontalMargin;
			minY = Math.max(Math.min(start.getY(), assigned.getY()) - verticalMargin, level.getMinY());
			maxY = Math.min(Math.max(start.getY(), assigned.getY()) + verticalMargin + 1, level.getMaxY() - 2);
			minZ = Math.min(start.getZ(), assigned.getZ()) - horizontalMargin;
			maxZ = Math.max(start.getZ(), assigned.getZ()) + horizontalMargin;
		} else {
			int verticalRadius = verticalSearchRadius(cfg, preferConstruction);
			minX = assigned.getX() - horizontalRadius;
			maxX = assigned.getX() + horizontalRadius;
			minY = Math.max(assigned.getY() - verticalRadius, level.getMinY());
			maxY = Math.min(assigned.getY() + verticalRadius + 1, level.getMaxY() - 2);
			minZ = assigned.getZ() - horizontalRadius;
			maxZ = assigned.getZ() + horizontalRadius;
		}

		SearchCtx ctx = new SearchCtx(
				level,
				assigned,
				cfg,
				minX,
				maxX,
				minY,
				maxY,
				minZ,
				maxZ,
				preferConstruction,
				allowConstruction,
				assigned.getY() - start.getY() >= HIGH_TARGET_RISE);
		ctx.seed(start);

		int expanded = 0;
		BlockPos found = null;
		double foundG = 0.0D;
		while (!ctx.open.isEmpty() && expanded < Math.max(1, maxNodes)) {
			Frontier cur = ctx.open.poll();
			if (ctx.stale(cur)) {
				continue;
			}
			expanded++;
			if (inReach(cur.pos, assigned, cfg) && !cur.pos.equals(assigned)) {
				found = cur.pos;
				foundG = cur.g;
				break;
			}
			expandNeighbors(ctx, cur.pos, cur.g);
		}
		if (found == null) {
			return null;
		}
		List<BreachAction> actions = reconstruct(start, found, ctx.came);
		if (actions.isEmpty() && !inReach(start, assigned, cfg)) {
			return null;
		}
		return new Result(actions, foundG, expanded, Result.MODE_ASTAR);
	}

	private static int searchNodeBudget(SiegePathCostConfig cfg, boolean preferConstruction) {
		long budget = preferConstruction
				? (long) cfg.maxNodes * PICKAXE_NODE_BUDGET_MULTIPLIER
				: cfg.maxNodes;
		return (int) Math.min(Integer.MAX_VALUE, budget);
	}

	private static int horizontalSearchRadius(SiegePathCostConfig cfg, boolean preferConstruction) {
		return preferConstruction
				? Math.max(PICKAXE_HORIZONTAL_SEARCH_RADIUS, cfg.localBoxXz)
				: cfg.localBoxXz;
	}

	private static int verticalSearchRadius(SiegePathCostConfig cfg, boolean preferConstruction) {
		return preferConstruction
				? Math.max(PICKAXE_VERTICAL_SEARCH_RADIUS, cfg.localBoxY)
				: cfg.localBoxY;
	}

	/**
	 * x 前沿贪心：维护约 {@code greedyFrontierX} 个前沿节点及其邻边 f；
	 * 每次取全局最小 f 邻边扩展，并丢掉最旧前沿的邻边数据；父指针树倒查路线。
	 * 目标：抵达局部盒内立足格（交给 A*）或直接挖掘盒。
	 */
	private static GreedyOutcome runGreedyToBox(
			Level level,
			BlockPos start,
			BlockPos assigned,
			SiegePathCostConfig cfg,
			boolean preferConstruction
	) {
		int margin = Math.max(cfg.searchExpand, 8);
		int horizontalRadius = horizontalSearchRadius(cfg, preferConstruction);
		int minX = Math.min(start.getX(), assigned.getX() - horizontalRadius) - margin;
		int maxX = Math.max(start.getX(), assigned.getX() + horizontalRadius) + margin;
		int verticalRadius = verticalSearchRadius(cfg, preferConstruction);
		int minY = Math.max(Math.min(start.getY(), assigned.getY() - verticalRadius) - margin, level.getMinY());
		int maxY = Math.min(Math.max(start.getY(), assigned.getY() + verticalRadius) + margin + 1, level.getMaxY() - 2);
		int minZ = Math.min(start.getZ(), assigned.getZ() - horizontalRadius) - margin;
		int maxZ = Math.max(start.getZ(), assigned.getZ() + horizontalRadius) + margin;

		SearchCtx ctx = new SearchCtx(
				level,
				assigned,
				cfg,
				minX,
				maxX,
				minY,
				maxY,
				minZ,
				maxZ,
				preferConstruction,
				preferConstruction,
				assigned.getY() - start.getY() >= HIGH_TARGET_RISE);
		ctx.bestG.put(start.asLong(), 0.0D);

		int frontierX = cfg.greedyFrontierX;
		ArrayDeque<FrontierSlot> frontier = new ArrayDeque<>(frontierX + 1);
		List<EdgeCand> startEdges = collectEdges(ctx, start, 0.0D);
		if (startEdges.isEmpty()) {
			return null;
		}

		EdgeCand first = minEdge(startEdges);
		if (first == null || !acceptEdge(ctx, first)) {
			return null;
		}
		if (isGreedyGoal(first.dest, assigned, cfg)) {
			return new GreedyOutcome(first.dest, first.g, 1, ctx.came);
		}

		frontier.addLast(new FrontierSlot(remainingEdges(startEdges, first.dest)));
		List<EdgeCand> secondEdges = collectEdges(ctx, first.dest, first.g);
		frontier.addLast(new FrontierSlot(secondEdges));
		trimFrontier(frontier, frontierX);

		int expanded = 1;
		int greedyBudget = Math.max(64, searchNodeBudget(cfg, preferConstruction) / 2);
		while (expanded < greedyBudget) {
			EdgePick pick = pickMinEdge(frontier);
			if (pick == null) {
				return null;
			}
			pick.slot.edges.remove(pick.index);
			EdgeCand edge = pick.edge;
			if (!acceptEdge(ctx, edge)) {
				continue;
			}
			expanded++;
			if (isGreedyGoal(edge.dest, assigned, cfg)) {
				return new GreedyOutcome(edge.dest, edge.g, expanded, ctx.came);
			}
			if (frontier.size() >= frontierX) {
				frontier.removeFirst();
			}
			frontier.addLast(new FrontierSlot(collectEdges(ctx, edge.dest, edge.g)));
			trimFrontier(frontier, frontierX);
		}
		return null;
	}

	private static boolean isGreedyGoal(BlockPos pos, BlockPos assigned, SiegePathCostConfig cfg) {
		return inReach(pos, assigned, cfg) || inLocalBox(pos, assigned, cfg);
	}

	private static boolean acceptEdge(SearchCtx ctx, EdgeCand edge) {
		long key = edge.dest.asLong();
		Double prev = ctx.bestG.get(key);
		if (prev != null && edge.g >= prev - 1.0E-6D) {
			return false;
		}
		ctx.bestG.put(key, edge.g);
		ctx.came.put(key, new CameFrom(edge.from.immutable(), edge.step.actions, edge.g));
		return true;
	}

	private static EdgeCand minEdge(List<EdgeCand> edges) {
		EdgeCand best = null;
		for (EdgeCand e : edges) {
			if (best == null || e.compareTo(best) < 0) {
				best = e;
			}
		}
		return best;
	}

	private static List<EdgeCand> remainingEdges(List<EdgeCand> edges, BlockPos excludeDest) {
		List<EdgeCand> out = new ArrayList<>(Math.max(0, edges.size() - 1));
		for (EdgeCand e : edges) {
			if (!e.dest.equals(excludeDest)) {
				out.add(e);
			}
		}
		return out;
	}

	private static void trimFrontier(ArrayDeque<FrontierSlot> frontier, int frontierX) {
		while (frontier.size() > Math.max(1, frontierX)) {
			frontier.removeFirst();
		}
	}

	private static EdgePick pickMinEdge(ArrayDeque<FrontierSlot> frontier) {
		EdgePick best = null;
		for (FrontierSlot slot : frontier) {
			for (int i = 0; i < slot.edges.size(); i++) {
				EdgeCand e = slot.edges.get(i);
				if (best == null || e.compareTo(best.edge) < 0) {
					best = new EdgePick(slot, i, e);
				}
			}
		}
		return best;
	}

	private static List<EdgeCand> collectEdges(SearchCtx ctx, BlockPos pos, double g) {
		List<EdgeCand> edges = new ArrayList<>(16);
		expandNeighbors(ctx, pos, g, (from, dest, fromG, step) -> {
			double ng = fromG + step.cost;
			double f = ng + heuristic(dest, ctx.assigned, ctx.cfg);
			edges.add(new EdgeCand(from.immutable(), dest.immutable(), f, ng, step));
		});
		return edges;
	}

	private static void expandNeighbors(SearchCtx ctx, BlockPos pos, double g) {
		expandNeighbors(ctx, pos, g, (from, dest, fromG, step) -> offer(ctx, from, dest, fromG, step));
	}

	private static void expandNeighbors(SearchCtx ctx, BlockPos pos, double g, NeighborSink sink) {
		Level level = ctx.level;
		BlockPos assigned = ctx.assigned;
		SiegePathCostConfig cfg = ctx.cfg;
		for (Direction dir : Direction.Plane.HORIZONTAL) {
			for (int dy = -1; dy <= 1; dy++) {
					BlockPos dest = pos.relative(dir).offset(0, dy, 0);
				offerMove(ctx, pos, dest, g, sink);
			}
		}

		BlockPos up = pos.above();
		boolean hasUpwardStair = ctx.preferConstruction
				&& ctx.allowConstruction
				&& hasConstructionStairNeighbor(ctx, pos, 1);
		if (ctx.inSearchBox(up)
				&& !up.equals(assigned)
				&& !hasUpwardStair) {
			Step pillar = buildPillarUp(
					level,
					assigned,
					cfg,
					pos,
					up,
					ctx.preferConstruction,
					ctx.allowConstruction);
			if (pillar != null) {
				int verticalPenalty = ctx.preferStairs ? UPWARD_PILLAR_PENALTY : 0;
				if (hasUpwardStair) {
					verticalPenalty += CONSTRUCTION_VERTICAL_FALLBACK_PENALTY;
				}
				if (verticalPenalty > 0) {
					pillar = new Step(pillar.actions, pillar.cost + verticalPenalty);
				}
				sink.accept(pos, up, g, pillar);
			}
		}

		BlockPos down = pos.below();
		boolean hasDownwardStair = ctx.preferConstruction
				&& ctx.allowConstruction
				&& hasConstructionStairNeighbor(ctx, pos, -1);
		if (ctx.inSearchBox(down)
				&& !down.equals(assigned)
				&& !hasDownwardStair) {
			offerMove(
					ctx,
					pos,
					down,
					g,
					sink,
					hasDownwardStair ? CONSTRUCTION_VERTICAL_FALLBACK_PENALTY : 0);
		}
	}

	private static boolean hasConstructionStairNeighbor(SearchCtx ctx, BlockPos from, int verticalOffset) {
		for (Direction direction : Direction.Plane.HORIZONTAL) {
			BlockPos dest = from.relative(direction).offset(0, verticalOffset, 0);
			if (!ctx.inSearchBox(dest)
					|| !ctx.inSearchBox(dest.above())
					|| dest.equals(ctx.assigned)) {
				continue;
			}
			if (buildStep(
					ctx.level,
					ctx.assigned,
					ctx.cfg,
					from,
					dest,
					false,
					null,
					ctx.preferConstruction,
					ctx.allowConstruction) != null) {
				return true;
			}
		}
		return false;
	}

	private static void offerMove(SearchCtx ctx, BlockPos from, BlockPos dest, double fromG, NeighborSink sink) {
		offerMove(ctx, from, dest, fromG, sink, 0);
	}

	private static void offerMove(
			SearchCtx ctx,
			BlockPos from,
			BlockPos dest,
			double fromG,
			NeighborSink sink,
			int extraCost
	) {
		BlockPos movementDest = resolveWaterBridgeDestination(ctx, from, dest);
		if (movementDest == null
				|| !ctx.inSearchBox(movementDest)
				|| !ctx.inSearchBox(movementDest.above())
				|| movementDest.equals(ctx.assigned)) {
			return;
		}
				Step step = buildStep(
					ctx.level,
					ctx.assigned,
					ctx.cfg,
					from,
					movementDest,
					false,
					null,
					ctx.preferConstruction,
					ctx.allowConstruction);
		if (step == null) {
			return;
		}
		if (ctx.preferStairs && movementDest.getY() > from.getY()
				&& containsBreak(step.actions)
				&& !containsPlace(step.actions)) {
			step = new Step(step.actions, step.cost + UPWARD_DIG_PENALTY);
		}
		if (extraCost > 0) {
			step = new Step(step.actions, step.cost + extraCost);
		}
		sink.accept(from, movementDest, fromG, step);
	}

	private static BlockPos resolveWaterBridgeDestination(SearchCtx ctx, BlockPos from, BlockPos dest) {
		if (!ctx.allowConstruction
				|| dest.getY() != from.getY()
				|| dest.getX() == from.getX() && dest.getZ() == from.getZ()
				|| !SiegeApproachPlanner.isWater(ctx.level, dest)) {
			return dest;
		}
		BlockPos landing = dest.above();
		if (!ctx.inSearchBox(landing)
				|| !ctx.inSearchBox(landing.above())
				|| landing.equals(ctx.assigned)
				|| SiegeApproachPlanner.isWater(ctx.level, landing)
				|| SiegeApproachPlanner.isWater(ctx.level, landing.above())) {
			return null;
		}
		return landing;
	}

	private static boolean containsBreak(List<BreachAction> actions) {
		return actions.stream().anyMatch(action -> action.type() == BreachAction.Type.BREAK);
	}

	private static boolean containsPlace(List<BreachAction> actions) {
		return actions.stream().anyMatch(action -> action.type() == BreachAction.Type.PLACE);
	}

	/**
	 * 构造走到 dest 所需的 BREAK/PLACE，再加上 WALK。不走进 assigned。
	 */
	private static Step buildStep(
			Level level,
			BlockPos assigned,
			SiegePathCostConfig cfg,
			BlockPos from,
			BlockPos dest,
			boolean forcePlaceSupport,
			BlockPos forcedPlacePos,
			boolean preferConstruction,
			boolean allowConstruction
	) {
		BlockPos head = dest.above();
		BlockPos support = dest.below();
		List<BreachAction> prep = new ArrayList<>(4);
		int cost = 0;

		ClearResult footClear = clearBodyCell(
				level, assigned, cfg, dest, prep, preferConstruction, allowConstruction);
		if (footClear == ClearResult.BLOCKED) {
			return null;
		}
		cost += footClear.cost;

		ClearResult headClear = clearBodyCell(
				level, assigned, cfg, head, prep, preferConstruction, allowConstruction);
		if (headClear == ClearResult.BLOCKED) {
			return null;
		}
		cost += headClear.cost;

		if (forcePlaceSupport && forcedPlacePos != null) {
			if (forcedPlacePos.equals(assigned) || !canPlace(level, forcedPlacePos, assigned, cfg)) {
				return null;
			}
			prep.add(new BreachAction(BreachAction.Type.PLACE, forcedPlacePos));
			cost += placeCost(level, forcedPlacePos, cfg, preferConstruction);
		} else {
			SupportResult supportResult = ensureSupport(
					level, assigned, cfg, support, prep, preferConstruction, allowConstruction);
			if (supportResult == SupportResult.BLOCKED) {
				return null;
			}
			cost += supportResult.cost;
		}
		if (preferConstruction && allowConstruction && from != null
				&& (from.getX() != dest.getX() || from.getZ() != dest.getZ())
				&& (from.getY() == dest.getY()
						|| dest.getY() == from.getY() + 1
								&& SiegeApproachPlanner.isWater(level, dest.below()))) {
			cost += addRoadShoulder(level, assigned, cfg, from, dest, prep, preferConstruction);
		}

		cost += cfg.airCost;
		prep.add(new BreachAction(BreachAction.Type.WALK, dest));
		return new Step(prep, cost);
	}

	private static Step buildPillarUp(
			Level level,
			BlockPos assigned,
			SiegePathCostConfig cfg,
			BlockPos from,
			BlockPos up,
			boolean preferConstruction,
			boolean allowConstruction
	) {
		BlockPos upHead = up.above();
		if (up.equals(assigned) || upHead.equals(assigned)) {
			return null;
		}
		List<BreachAction> prep = new ArrayList<>(4);
		int cost = 0;

		ClearResult upClear = clearBodyCell(
				level, assigned, cfg, up, prep, preferConstruction, allowConstruction);
		if (upClear == ClearResult.BLOCKED) {
			return null;
		}
		cost += upClear.cost;
		ClearResult headClear = clearBodyCell(
				level, assigned, cfg, upHead, prep, preferConstruction, allowConstruction);
		if (headClear == ClearResult.BLOCKED) {
			return null;
		}
		cost += headClear.cost;

		if (!allowConstruction) {
			if (!SiegeApproachPlanner.isSturdySupport(level, from)) {
				return null;
			}
			cost += cfg.airCost;
			prep.add(new BreachAction(BreachAction.Type.WALK, up));
			return new Step(prep, cost);
		}
		if (SiegeApproachPlanner.isSturdySupport(level, from)
				&& SiegeApproachPlanner.isSolid(level, from)) {
			cost += cfg.airCost;
			prep.add(new BreachAction(BreachAction.Type.WALK, up));
			return new Step(prep, cost);
		}
		if (from.equals(assigned) || !canPlace(level, from, assigned, cfg, from)) {
			return null;
		}
		for (Direction direction : VERTICAL_STAIR_DIRECTIONS) {
			BlockPos staging = from.relative(direction);
			if (!staging.equals(assigned)) {
				Step stagingStep = buildStep(
						level,
						assigned,
						cfg,
						from,
						staging,
						false,
						null,
						preferConstruction,
						allowConstruction);
				if (stagingStep == null) {
					continue;
				}
				prep.addAll(stagingStep.actions);
				cost += stagingStep.cost;
				prep.add(new BreachAction(BreachAction.Type.PLACE, from));
				cost += placeCost(level, from, cfg, preferConstruction);
				cost += cfg.airCost;
				prep.add(new BreachAction(BreachAction.Type.WALK, up));
				return new Step(prep, cost);
			}
		}
		return null;
	}

	private static ClearResult clearBodyCell(
			Level level,
			BlockPos assigned,
			SiegePathCostConfig cfg,
			BlockPos cell,
			List<BreachAction> prep,
			boolean preferConstruction,
			boolean allowConstruction
	) {
		if (cell.equals(assigned)) {
			return ClearResult.BLOCKED;
		}
		if (SiegeApproachPlanner.isWater(level, cell)) {
			return ClearResult.ok(waterCost(cfg, preferConstruction));
		}
		if (SiegeApproachPlanner.isPassable(level, cell)) {
			return ClearResult.ok(0);
		}
		if (cfg.isImpassable(level, cell)) {
			return ClearResult.BLOCKED;
		}
		if (!allowConstruction) {
			return ClearResult.BLOCKED;
		}
		OptionalInt breakCost = cfg.breakCost(level, cell);
		if (breakCost.isEmpty()) {
			if (canPlace(level, cell, assigned, cfg) && !SiegeApproachPlanner.isSolid(level, cell)) {
				float hardness = level.getBlockState(cell).getDestroySpeed(level, cell);
				int c = hardness < 0.0F ? -1
						: hardness < cfg.softHardnessMax ? cfg.softCost : cfg.hardCost;
				if (c < 0) {
					return ClearResult.BLOCKED;
				}
				prep.add(new BreachAction(BreachAction.Type.BREAK, cell));
				return ClearResult.ok(breakCost(c, preferConstruction));
			}
			return ClearResult.BLOCKED;
		}
		prep.add(new BreachAction(BreachAction.Type.BREAK, cell));
		return ClearResult.ok(breakCost(breakCost.getAsInt(), preferConstruction));
	}

	private static SupportResult ensureSupport(
			Level level,
			BlockPos assigned,
			SiegePathCostConfig cfg,
			BlockPos support,
			List<BreachAction> prep,
			boolean preferConstruction,
			boolean allowConstruction
	) {
		if (SiegeApproachPlanner.isSturdySupport(level, support)) {
			return SupportResult.ok(0);
		}
		if (support.equals(assigned)) {
			return SupportResult.BLOCKED;
		}
		if (!allowConstruction) {
			return SupportResult.BLOCKED;
		}
		if (canPlace(level, support, assigned, cfg)) {
			prep.add(new BreachAction(BreachAction.Type.PLACE, support));
			return SupportResult.ok(placeCost(level, support, cfg, preferConstruction));
		}
		if (cfg.isImpassable(level, support)) {
			return SupportResult.BLOCKED;
		}
		if (SiegeApproachPlanner.isSolid(level, support)) {
			OptionalInt breakCost = cfg.breakCost(level, support);
			if (breakCost.isEmpty()) {
				return SupportResult.BLOCKED;
			}
			prep.add(new BreachAction(BreachAction.Type.BREAK, support));
			if (!canPlaceAfterBreak(level, support, assigned)
					|| !SiegeApproachPlanner.isPlacementCellClear(level, support)) {
				return SupportResult.BLOCKED;
			}
			prep.add(new BreachAction(BreachAction.Type.PLACE, support));
			return SupportResult.ok(
					breakCost(breakCost.getAsInt(), preferConstruction)
							+ placeCost(level, support, cfg, preferConstruction));
		}
		return SupportResult.BLOCKED;
	}

	private static boolean canPlace(Level level, BlockPos pos, BlockPos assigned, SiegePathCostConfig cfg) {
		return canPlace(level, pos, assigned, cfg, null);
	}

	private static boolean canPlace(
			Level level,
			BlockPos pos,
			BlockPos assigned,
			SiegePathCostConfig cfg,
			BlockPos occupiedCellAllowed
	) {
		if (pos.equals(assigned) || cfg.isImpassable(level, pos)) {
			return false;
		}
		return SiegeApproachPlanner.canPlaceCobble(level, pos, assigned)
				&& (pos.equals(occupiedCellAllowed)
						|| SiegeApproachPlanner.isPlacementCellClear(level, pos));
	}

	private static int placeCost(
			Level level,
			BlockPos pos,
			SiegePathCostConfig cfg,
			boolean preferConstruction
	) {
		int baseCost = SiegeApproachPlanner.isWater(level, pos)
				? cfg.placeCost
				: cfg.nonWaterPlaceCost;
		return preferConstruction ? Math.max(1, baseCost / 6) : baseCost;
	}

	private static int addRoadShoulder(
			Level level,
			BlockPos assigned,
			SiegePathCostConfig cfg,
			BlockPos from,
			BlockPos dest,
			List<BreachAction> prep,
			boolean preferConstruction
	) {
		Direction travel = from.getX() != dest.getX()
				? (dest.getX() > from.getX() ? Direction.EAST : Direction.WEST)
				: (dest.getZ() > from.getZ() ? Direction.SOUTH : Direction.NORTH);
		Direction side = travel.getAxis() == Direction.Axis.X ? Direction.NORTH : Direction.EAST;
		BlockPos shoulder = dest.relative(side);
		BlockPos shoulderHead = shoulder.above();
		BlockPos shoulderFloor = shoulder.below();
		boolean waterShoulder = SiegeApproachPlanner.isWater(level, shoulderFloor);
		if (shoulder.equals(assigned)
				|| shoulderHead.equals(assigned)
				|| !SiegeApproachPlanner.isPassable(level, shoulder)
				|| !SiegeApproachPlanner.isPassable(level, shoulderHead)
				|| !waterShoulder && !SiegeApproachPlanner.isSturdySupport(level, shoulderFloor.below())
				|| SiegeApproachPlanner.isSturdySupport(level, shoulderFloor)) {
			return 0;
		}
		if (!canPlace(level, shoulderFloor, assigned, cfg)) {
			return 0;
		}
		prep.add(new BreachAction(BreachAction.Type.PLACE, shoulderFloor));
		return placeCost(level, shoulderFloor, cfg, preferConstruction);
	}

	private static int breakCost(int baseCost, boolean preferConstruction) {
		return preferConstruction ? Math.max(1, baseCost / 4) : baseCost;
	}

	private static int waterCost(SiegePathCostConfig cfg, boolean preferConstruction) {
		if (!preferConstruction) {
			return cfg.waterCost;
		}
		return Math.max(2, cfg.airCost + Math.max(1, cfg.placeCost));
	}

	private static boolean canPlaceAfterBreak(Level level, BlockPos pos, BlockPos assigned) {
		return !pos.equals(assigned);
	}

	private static void offer(SearchCtx ctx, BlockPos from, BlockPos dest, double fromG, Step step) {
		double g = fromG + step.cost;
		long key = dest.asLong();
		Double prev = ctx.bestG.get(key);
		if (prev != null && g >= prev - 1.0E-6D) {
			return;
		}
		ctx.bestG.put(key, g);
		ctx.came.put(key, new CameFrom(from.immutable(), step.actions, g));
		ctx.open.add(new Frontier(g + heuristic(dest, ctx.assigned, ctx.cfg), g, dest.immutable(), ctx.gen++));
	}

	private static List<BreachAction> reconstruct(BlockPos start, BlockPos goal, Map<Long, CameFrom> came) {
		List<BreachAction> reversed = new ArrayList<>();
		BlockPos cur = goal;
		while (!cur.equals(start)) {
			CameFrom cf = came.get(cur.asLong());
			if (cf == null) {
				return List.of();
			}
			for (int i = cf.actions.size() - 1; i >= 0; i--) {
				reversed.add(cf.actions.get(i));
			}
			cur = cf.prev;
		}
		Collections.reverse(reversed);
		return reversed;
	}

	/**
	 * 挖掘盒（切比雪夫，非寻路局部盒 localBox）：脚格 ≠ assigned，且
	 * {@code max(|dx|, |dz|) <= mineReachXz}、{@code |dy| <= mineReachY}。
	 */
	public static boolean inReach(BlockPos foot, BlockPos assigned, SiegePathCostConfig cfg) {
		if (foot == null || assigned == null || cfg == null || foot.equals(assigned)) {
			return false;
		}
		int dx = Math.abs(foot.getX() - assigned.getX());
		int dy = Math.abs(foot.getY() - assigned.getY());
		int dz = Math.abs(foot.getZ() - assigned.getZ());
		return Math.max(dx, dz) <= cfg.mineReachXz && dy <= cfg.mineReachY;
	}

	public static boolean inReach(Vec3 feet, BlockPos assigned, SiegePathCostConfig cfg) {
		if (feet == null) {
			return false;
		}
		return inReach(BlockPos.containing(feet), assigned, cfg);
	}

	/** 与四向走法一致：XZ+Y 曼哈顿，避免欧氏低估铺矩形。 */
	private static double heuristic(BlockPos foot, BlockPos assigned, SiegePathCostConfig cfg) {
		int dx = Math.abs(foot.getX() - assigned.getX());
		int dy = Math.abs(foot.getY() - assigned.getY());
		int dz = Math.abs(foot.getZ() - assigned.getZ());
		return Math.max(0.0D, dx + dy + dz - cfg.reach) * cfg.airCost;
	}

	@FunctionalInterface
	private interface NeighborSink {
		void accept(BlockPos from, BlockPos dest, double fromG, Step step);
	}

	private record Step(List<BreachAction> actions, int cost) {
	}

	private record VerticalSegment(BlockPos end, List<BreachAction> actions, int cost) {
	}

	private record ClearResult(int cost, boolean blocked) {
		static final ClearResult BLOCKED = new ClearResult(0, true);

		static ClearResult ok(int cost) {
			return new ClearResult(cost, false);
		}
	}

	private record SupportResult(int cost, boolean blocked) {
		static final SupportResult BLOCKED = new SupportResult(0, true);

		static SupportResult ok(int cost) {
			return new SupportResult(cost, false);
		}
	}

	private record Frontier(double f, double g, BlockPos pos, int gen) implements Comparable<Frontier> {
		@Override
		public int compareTo(Frontier other) {
			int cmp = Double.compare(f, other.f);
			if (cmp != 0) {
				return cmp;
			}
			int gCmp = Double.compare(other.g, g);
			if (gCmp != 0) {
				return gCmp;
			}
			return Integer.compare(other.gen, gen);
		}
	}

	private record CameFrom(BlockPos prev, List<BreachAction> actions, double g) {
		private CameFrom {
			actions = List.copyOf(actions);
		}
	}

	private record EdgeCand(BlockPos from, BlockPos dest, double f, double g, Step step) implements Comparable<EdgeCand> {
		@Override
		public int compareTo(EdgeCand other) {
			int cmp = Double.compare(f, other.f);
			if (cmp != 0) {
				return cmp;
			}
			return Double.compare(other.g, g);
		}
	}

	private static final class FrontierSlot {
		final List<EdgeCand> edges;

		FrontierSlot(List<EdgeCand> edges) {
			this.edges = edges;
		}
	}

	private record EdgePick(FrontierSlot slot, int index, EdgeCand edge) {
	}

	private record GreedyOutcome(BlockPos entry, double g, int expanded, Map<Long, CameFrom> came) {
	}

	private static final class SearchCtx {
		final Level level;
		final BlockPos assigned;
		final SiegePathCostConfig cfg;
		final boolean preferConstruction;
		final boolean allowConstruction;
		final boolean preferStairs;
		final int minX;
		final int maxX;
		final int minY;
		final int maxY;
		final int minZ;
		final int maxZ;
		final PriorityQueue<Frontier> open = new PriorityQueue<>();
		final Map<Long, Double> bestG = new HashMap<>();
		final Map<Long, CameFrom> came = new HashMap<>();
		int gen;

		SearchCtx(
				Level level,
				BlockPos assigned,
				SiegePathCostConfig cfg,
				int minX,
				int maxX,
				int minY,
				int maxY,
				int minZ,
				int maxZ,
				boolean preferConstruction,
				boolean allowConstruction,
				boolean preferStairs
		) {
			this.level = level;
			this.assigned = assigned;
			this.cfg = cfg;
			this.preferConstruction = preferConstruction;
			this.allowConstruction = allowConstruction;
			this.preferStairs = preferStairs;
			this.minX = minX;
			this.maxX = maxX;
			this.minY = minY;
			this.maxY = maxY;
			this.minZ = minZ;
			this.maxZ = maxZ;
		}

		void seed(BlockPos start) {
			bestG.put(start.asLong(), 0.0D);
			open.add(new Frontier(heuristic(start, assigned, cfg), 0.0D, start, gen++));
		}

		boolean inSearchBox(BlockPos pos) {
			return pos.getX() >= minX && pos.getX() <= maxX
					&& pos.getY() >= minY && pos.getY() <= maxY
					&& pos.getZ() >= minZ && pos.getZ() <= maxZ;
		}

		boolean stale(Frontier cur) {
			Double known = bestG.get(cur.pos.asLong());
			return known == null || cur.g > known + 1.0E-6D;
		}
	}
}

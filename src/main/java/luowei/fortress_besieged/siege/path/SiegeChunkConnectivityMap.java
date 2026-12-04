package luowei.fortress_besieged.siege.path;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;

/**
 * Shared, bounded knowledge of the cost to cross from one chunk to an adjacent chunk.
 * Unknown edges deliberately remain usable so a new siege can explore a route immediately.
 */
public final class SiegeChunkConnectivityMap {
	/** Unknown edges remain explorable, but cost far more than a proven corridor. */
	public static final int UNKNOWN_SCORE = 600;
	/** Prechecked edges remain unverified, but should be preferred for the first probe. */
	public static final int PRIORITY_UNKNOWN_SCORE = 200;
	/** Repeatedly failed edges are excluded from graph search. */
	public static final int BLOCKED_SCORE = 10000;
	private static final int MAX_SAVED_EDGES = 2048;
	private static final int ROUTE_COST_CACHE_TICKS = 20;
	private static final int MAX_ROUTE_COST_CACHE = 128;
	private static final int MIN_EDGE_SCORE = 10;
	private static final int FAILURES_TO_BLOCK = 4;
	private static final int FAILURE_WINDOW_TICKS = 1200;
	private static final int MIN_FAILURE_INTERVAL_TICKS = 40;
	private static final int FAILURE_RETRY_COOLDOWN_TICKS = 20 * 10;
	private static final int RECENT_FAILURE_PENALTY = 400;
	private static final int EXPLORATION_FRONTIER_CHOICES = 3;
	/** Small geometric bias for confirmed routes; blocked and expensive edges still win when necessary. */
	private static final int STRAIGHT_DEVIATION_PENALTY = 64;
	/** A confirmed crossing stays usable for 30 seconds before failures may block it. */
	private static final int CONFIRMED_CROSSING_PROTECTION_TICKS = 20 * 30;

	private final Map<Edge, Entry> edges = new HashMap<>();
	private final Map<Edge, FailureEntry> failures = new HashMap<>();
	private final Map<RouteCostKey, TailCostEntry> routeCostCache = new LinkedHashMap<>(16, 0.75F, true);

	public SiegeChunkConnectivityMap() {
	}

	public SiegeChunkConnectivityMap(List<Snapshot> snapshots) {
		if (snapshots == null) {
			return;
		}
		for (Snapshot snapshot : snapshots) {
			if (snapshot != null && areAdjacent(snapshot.from, snapshot.to)) {
				edges.put(new Edge(snapshot.from, snapshot.to), new Entry(
						Math.max(10, Math.min(BLOCKED_SCORE, snapshot.score)),
						Double.NaN,
						snapshot.updatedAt,
						null,
						snapshot.priorityUnknown));
			}
		}
		trimToLimit();
	}

	/** Clears all measured edges, failure windows, and cached route-cost estimates. */
	public int clear() {
		int clearedEdges = edges.size();
		edges.clear();
		failures.clear();
		routeCostCache.clear();
		return clearedEdges;
	}

	public int getScore(ChunkPos from, ChunkPos to, long gameTime, int expiryTicks) {
		if (!areAdjacent(from, to)) {
			return BLOCKED_SCORE;
		}
		Edge edge = new Edge(from, to);
		Entry entry = edges.get(edge);
		if (entry != null && entry.score >= BLOCKED_SCORE) {
			return BLOCKED_SCORE;
		}
		if (entry == null || gameTime - entry.updatedAt > expiryTicks) {
			return recentFailurePenalty(edge, gameTime);
		}
		return Math.max(entry.score, recentFailurePenalty(edge, gameTime));
	}

	public Integer getDebugScore(ChunkPos from, ChunkPos to, long gameTime, int expiryTicks) {
		if (!areAdjacent(from, to)) {
			return BLOCKED_SCORE;
		}
		Entry entry = edges.get(new Edge(from, to));
		if (entry != null && entry.score >= BLOCKED_SCORE) {
			return BLOCKED_SCORE;
		}
		if (entry == null || gameTime - entry.updatedAt > expiryTicks) {
			return null;
		}
		return entry.score;
	}

	/** Returns the number of recent failed attempts for a directed edge. */
	public int getRecentFailureCount(ChunkPos from, ChunkPos to, long gameTime) {
		if (!areAdjacent(from, to)) {
			return 0;
		}
		FailureEntry failure = failures.get(new Edge(from, to));
		if (failure == null || gameTime - failure.lastFailureAt > FAILURE_WINDOW_TICKS) {
			return 0;
		}
		return failure.count;
	}

	public boolean isFailureCoolingDown(ChunkPos from, ChunkPos to, long gameTime) {
		if (!areAdjacent(from, to)) {
			return false;
		}
		FailureEntry failure = failures.get(new Edge(from, to));
		return failure != null
				&& gameTime - failure.lastFailureAt >= 0L
				&& gameTime - failure.lastFailureAt < FAILURE_RETRY_COOLDOWN_TICKS;
	}

	public DebugEdge getDebugEdge(ChunkPos from, ChunkPos to, long gameTime, int expiryTicks) {
		if (!areAdjacent(from, to)) {
			return new DebugEdge(DebugStatus.NON_ADJACENT, BLOCKED_SCORE, Double.NaN, 0L);
		}
		Entry entry = edges.get(new Edge(from, to));
		if (entry == null) {
			return new DebugEdge(
					DebugStatus.UNKNOWN,
					UNKNOWN_SCORE,
					Double.NaN,
					0L);
		}
		return debugEdge(entry, gameTime, expiryTicks);
	}

	private static DebugEdge debugEdge(Entry entry, long gameTime, int expiryTicks) {
		if (entry.score >= BLOCKED_SCORE) {
			return new DebugEdge(
					DebugStatus.BLOCKED,
					BLOCKED_SCORE,
					entry.measuredCost,
					entry.updatedAt);
		}
		if (gameTime - entry.updatedAt > expiryTicks) {
			return new DebugEdge(
					DebugStatus.EXPIRED,
					entry.score,
					entry.measuredCost,
					entry.updatedAt);
		}
		DebugStatus status = entry.priorityUnknown ? DebugStatus.PRIORITY_UNKNOWN : DebugStatus.RECORDED;
		return new DebugEdge(status, entry.score, entry.measuredCost, entry.updatedAt);
	}

	public void recordCrossing(ChunkPos from, ChunkPos to, double cost, long gameTime, int threshold) {
		recordCrossing(from, to, cost, gameTime, threshold, null);
	}

	/** Records both the shared edge cost and the proven entry point inside {@code to}. */
	public void recordCrossing(
			ChunkPos from,
			ChunkPos to,
			double cost,
			long gameTime,
			int threshold,
			BlockPos entryPoint
	) {
		if (!areAdjacent(from, to) || !Double.isFinite(cost) || cost < 0.0D) {
			return;
		}
		Edge edge = new Edge(from, to);
		BlockPos safeEntry = entryPoint != null && new ChunkPos(entryPoint).equals(to)
				? entryPoint.immutable()
				: null;
		edges.put(edge, new Entry(scoreForCost(cost, threshold), cost, gameTime, safeEntry, false));
		failures.remove(edge);
		invalidateRouteCosts(from, to);
		trimToLimit();
	}

	/** Records a sampled but not yet traversed edge with a route-search priority. */
	public boolean recordPriorityUnknown(
			ChunkPos from,
			ChunkPos to,
			double sampledCost,
			long gameTime
	) {
		if (!areAdjacent(from, to) || !Double.isFinite(sampledCost) || sampledCost < 0.0D) {
			return false;
		}
		Edge edge = new Edge(from, to);
		Entry previous = edges.get(edge);
		if (previous != null && (!previous.priorityUnknown || previous.score >= BLOCKED_SCORE)) {
			return false;
		}
		int score = priorityScore(sampledCost);
		if (previous != null && previous.score <= score) {
			return false;
		}
		edges.put(edge, new Entry(score, sampledCost, gameTime, null, true));
		invalidateRouteCosts(from, to);
		trimToLimit();
		return true;
	}

	/** Returns a recent proven point in {@code to} for this directed chunk crossing. */
	public BlockPos getCrossingEntry(ChunkPos from, ChunkPos to, long gameTime, int expiryTicks) {
		if (!areAdjacent(from, to)) {
			return null;
		}
		Entry entry = edges.get(new Edge(from, to));
		if (entry == null || entry.priorityUnknown
				|| gameTime - entry.updatedAt > expiryTicks || entry.entryPoint == null) {
			return null;
		}
		return entry.entryPoint;
	}

	/**
	 * Records one failed attempt to traverse an adjacent edge. A single unit can
	 * fail because of collisions or a narrow sampled route, so only repeated,
	 * spaced failures may replace a successful record with BLOCKED.
	 */
	public void recordCrossingFailure(ChunkPos from, ChunkPos to, long gameTime) {
		if (!areAdjacent(from, to)) {
			return;
		}
		Edge edge = new Edge(from, to);
		if (isConfirmedCrossingProtected(edge, gameTime)) {
			return;
		}
		FailureEntry previous = failures.get(edge);
		if (previous != null && gameTime - previous.lastFailureAt < MIN_FAILURE_INTERVAL_TICKS) {
			return;
		}
		int count = previous == null || gameTime - previous.lastFailureAt > FAILURE_WINDOW_TICKS
				? 1
				: previous.count + 1;
		failures.put(edge, new FailureEntry(count, gameTime));
		trimToLimit();
		if (count < FAILURES_TO_BLOCK) {
			return;
		}
		edges.put(edge, new Entry(BLOCKED_SCORE, Double.POSITIVE_INFINITY, gameTime, null, false));
		failures.remove(edge);
		invalidateRouteCosts(from, to);
		trimToLimit();
	}

	public void recordBlocked(ChunkPos from, ChunkPos to, long gameTime) {
		if (areAdjacent(from, to)) {
			Edge edge = new Edge(from, to);
			if (isConfirmedCrossingProtected(edge, gameTime)) {
				return;
			}
			edges.put(edge, new Entry(BLOCKED_SCORE, Double.POSITIVE_INFINITY, gameTime, null, false));
			failures.remove(edge);
			invalidateRouteCosts(from, to);
			trimToLimit();
		}
	}

	public List<Snapshot> snapshots() {
		return edges.entrySet().stream()
				.map(entry -> new Snapshot(
						entry.getKey().from,
						entry.getKey().to,
						entry.getValue().score,
						entry.getValue().updatedAt,
						entry.getValue().priorityUnknown))
				.toList();
	}

	public DebugView captureDebugView(long gameTime, int expiryTicks) {
		List<Snapshot> snapshots = new ArrayList<>(edges.size());
		Map<EdgeKey, DebugEdge> debugEdges = new HashMap<>(edges.size());
		for (Map.Entry<Edge, Entry> entry : edges.entrySet()) {
			Edge edge = entry.getKey();
			Entry value = entry.getValue();
			snapshots.add(new Snapshot(edge.from, edge.to, value.score, value.updatedAt, value.priorityUnknown));
			debugEdges.put(
					new EdgeKey(edge.from, edge.to),
					debugEdge(value, gameTime, expiryTicks));
		}
		return new DebugView(gameTime, expiryTicks, List.copyOf(snapshots), Map.copyOf(debugEdges));
	}

	public int estimateRouteCost(
			ChunkPos start,
			ChunkPos target,
			long gameTime,
			int expiryTicks,
			int searchMargin
	) {
		if (start == null || target == null) {
			return BLOCKED_SCORE;
		}
		return shortestCost(start, target, gameTime, expiryTicks, Bounds.of(start, target, searchMargin));
	}

	public void invalidateAround(ChunkPos chunk) {
		if (chunk == null) {
			return;
		}
		// Keep successful crossings as historical evidence. A future crossing
		// recalculates the live cost and overwrites this entry; only old failures
		// must be released immediately when terrain changes.
		edges.entrySet().removeIf(entry ->
				(entry.getKey().from.equals(chunk) || entry.getKey().to.equals(chunk))
						&& entry.getValue().score >= BLOCKED_SCORE);
		failures.keySet().removeIf(edge -> edge.from.equals(chunk) || edge.to.equals(chunk));
		invalidateRouteCosts(chunk);
	}

	/**
	 * Plans one route through the chunk graph with an admissible A* heuristic. This avoids
	 * evaluating the full search rectangle once a low-cost route has been found.
	 */
	public List<ChunkPos> planRoute(
			RandomSource random,
			ChunkPos start,
			ChunkPos target,
			long gameTime,
			int expiryTicks,
			int searchMargin,
			int maxHops,
			double temperature
	) {
		return planRouteInternal(random, start, target, gameTime, expiryTicks, searchMargin, maxHops, temperature, false, false, false, true);
	}

	/** Plans only through currently recorded, non-blocked directed edges. */
	public List<ChunkPos> planRecordedRoute(
			RandomSource random,
			ChunkPos start,
			ChunkPos target,
			long gameTime,
			int expiryTicks,
			int searchMargin,
			int maxHops,
			double temperature
	) {
		return planRouteInternal(random, start, target, gameTime, expiryTicks, searchMargin, maxHops, temperature, false, true, false, true);
	}

	/** Plans through confirmed edges and priority-unknown precheck edges, excluding ordinary unknown edges. */
	public List<ChunkPos> planKnownRoute(
			RandomSource random,
			ChunkPos start,
			ChunkPos target,
			long gameTime,
			int expiryTicks,
			int searchMargin,
			int maxHops,
			double temperature
	) {
		return planRouteInternal(
				random, start, target, gameTime, expiryTicks, searchMargin, maxHops,
			temperature, false, false, true, true);
	}

	/** Plans through normal edges and permits blocked edges only for rare recovery research. */
	public List<ChunkPos> planRouteIncludingBlocked(
			RandomSource random,
			ChunkPos start,
			ChunkPos target,
			long gameTime,
			int expiryTicks,
			int searchMargin,
			int maxHops,
			double temperature
	) {
		return planRouteInternal(random, start, target, gameTime, expiryTicks, searchMargin, maxHops, temperature, true, false, false, false);
	}

	/**
	 * Plans the first step of a deliberate frontier probe. Explorers must measure a
	 * fresh adjacent edge before falling back to the cheapest route to their remote
	 * target; otherwise a cheap recorded corridor can keep them inside the same maze.
	 */
	public List<ChunkPos> planExplorationRoute(
			RandomSource random,
			ChunkPos start,
			ChunkPos target,
			long gameTime,
			int expiryTicks,
			int searchMargin
	) {
		if (random == null || start == null || target == null || start.equals(target)) {
			return List.of();
		}
		Bounds bounds = Bounds.of(start, target, searchMargin);
		List<ChunkPos> frontiers = new ArrayList<>();
		for (ChunkPos next : neighbors(start)) {
			if (!bounds.contains(next)) {
				continue;
			}
			DebugStatus status = getDebugEdge(start, next, gameTime, expiryTicks).status();
			if ((status == DebugStatus.UNKNOWN
					|| status == DebugStatus.EXPIRED
					|| status == DebugStatus.PRIORITY_UNKNOWN)
					&& !isFailureCoolingDown(start, next, gameTime)) {
				frontiers.add(next);
			}
		}
		if (frontiers.isEmpty()) {
			return List.of();
		}
		frontiers.sort(Comparator
				.comparingInt((ChunkPos candidate) -> getDebugEdge(start, candidate, gameTime, expiryTicks).status()
						== DebugStatus.PRIORITY_UNKNOWN ? 0 : 1)
				.thenComparingInt(candidate ->
						Math.abs(candidate.x - target.x) + Math.abs(candidate.z - target.z)));
		int choiceCount = Math.min(EXPLORATION_FRONTIER_CHOICES, frontiers.size());
		return List.of(frontiers.get(random.nextInt(choiceCount)));
	}

	/** Returns one target-directed high-cost edge for the rare research route role. */
	public List<ChunkPos> planHighCostResearchRoute(
			RandomSource random,
			ChunkPos start,
			ChunkPos target,
			long gameTime,
			int expiryTicks,
			int searchMargin
	) {
		if (random == null || start == null || target == null || start.equals(target)) {
			return List.of();
		}
		Bounds bounds = Bounds.of(start, target, searchMargin);
		List<ChunkPos> candidates = new ArrayList<>();
		for (ChunkPos next : neighbors(start)) {
			if (!bounds.contains(next) || isFailureCoolingDown(start, next, gameTime)) {
				continue;
			}
			DebugEdge edge = getDebugEdge(start, next, gameTime, expiryTicks);
			if (edge.status() == DebugStatus.BLOCKED
					|| edge.status() == DebugStatus.RECORDED && edge.score() >= UNKNOWN_SCORE) {
				candidates.add(next);
			}
		}
		if (candidates.isEmpty()) {
			return List.of();
		}
		candidates.sort(Comparator.comparingInt(candidate ->
				Math.abs(candidate.x - target.x) + Math.abs(candidate.z - target.z)));
		return List.of(candidates.get(random.nextInt(Math.min(EXPLORATION_FRONTIER_CHOICES, candidates.size()))));
	}

	private List<ChunkPos> planRouteInternal(
			RandomSource random,
			ChunkPos start,
			ChunkPos target,
			long gameTime,
			int expiryTicks,
			int searchMargin,
			int maxHops,
			double temperature,
			boolean allowBlocked,
			boolean recordedOnly,
			boolean knownOnly,
			boolean preferStraight
	) {
		if (random == null || start == null || target == null || start.equals(target)) {
			return List.of();
		}
		Bounds bounds = Bounds.of(start, target, searchMargin);
		Map<ChunkPos, Integer> best = new HashMap<>();
		Map<ChunkPos, ChunkPos> cameFrom = new HashMap<>();
		PriorityQueue<RouteNode> open = new PriorityQueue<>(Comparator
				.comparingInt(RouteNode::estimatedTotal)
				.thenComparingInt(RouteNode::tieBreaker));
		best.put(start, 0);
		open.add(new RouteNode(start, 0, heuristic(start, target), 0, random.nextInt()));
		while (!open.isEmpty()) {
			RouteNode node = open.poll();
			if (node.cost != best.getOrDefault(node.pos, Integer.MAX_VALUE)) {
				continue;
			}
			if (node.pos.equals(target)) {
				return reconstructChunkRoute(start, target, cameFrom);
			}
			if (node.hops >= maxHops) {
				continue;
			}
			for (ChunkPos next : neighbors(node.pos)) {
				if (!bounds.contains(next)) {
					continue;
				}
				if (isFailureCoolingDown(node.pos, next, gameTime)) {
					continue;
				}
				int edgeScore = getScore(node.pos, next, gameTime, expiryTicks);
				if ((recordedOnly && !isRecordedEdge(node.pos, next, gameTime, expiryTicks))
						|| (knownOnly && !isKnownEdge(node.pos, next, gameTime, expiryTicks))
						|| (!allowBlocked && edgeScore >= BLOCKED_SCORE)) {
					continue;
				}
				int nextCost = node.cost + edgeScore
						+ (preferStraight ? straightDeviationCost(next, start, target) : 0);
				if (nextCost >= best.getOrDefault(next, Integer.MAX_VALUE)) {
					continue;
				}
				best.put(next, nextCost);
				cameFrom.put(next, node.pos);
				open.add(new RouteNode(
						next,
						nextCost,
						nextCost + heuristic(next, target),
						node.hops + 1,
						random.nextInt()));
			}
		}
		return List.of();
	}

	private static int straightDeviationCost(ChunkPos point, ChunkPos start, ChunkPos target) {
		double deltaX = target.x - start.x;
		double deltaZ = target.z - start.z;
		double lengthSquared = deltaX * deltaX + deltaZ * deltaZ;
		if (lengthSquared <= 1.0E-6D) {
			return 0;
		}
		double projection = ((point.x - start.x) * deltaX + (point.z - start.z) * deltaZ)
				/ lengthSquared;
		double clamped = Math.max(0.0D, Math.min(1.0D, projection));
		double closestX = start.x + clamped * deltaX;
		double closestZ = start.z + clamped * deltaZ;
		return (int) Math.round(Math.hypot(point.x - closestX, point.z - closestZ)
				* STRAIGHT_DEVIATION_PENALTY);
	}

	public boolean isRecordedEdge(ChunkPos from, ChunkPos to, long gameTime, int expiryTicks) {
		if (!areAdjacent(from, to)) {
			return false;
		}
		Entry entry = edges.get(new Edge(from, to));
		return entry != null
				&& !entry.priorityUnknown
				&& gameTime - entry.updatedAt <= expiryTicks
				&& entry.score < BLOCKED_SCORE;
	}

	private boolean isKnownEdge(ChunkPos from, ChunkPos to, long gameTime, int expiryTicks) {
		if (!areAdjacent(from, to)) {
			return false;
		}
		Entry entry = edges.get(new Edge(from, to));
		return entry != null
				&& gameTime - entry.updatedAt <= expiryTicks
				&& entry.score < BLOCKED_SCORE;
	}

	/** Returns whether an edge may still be filled by the assault-start precheck. */
	public boolean needsPriorityPrecheck(ChunkPos from, ChunkPos to) {
		if (!areAdjacent(from, to)) {
			return false;
		}
		Entry entry = edges.get(new Edge(from, to));
		return entry == null || entry.priorityUnknown;
	}

	private static int heuristic(ChunkPos from, ChunkPos target) {
		return (Math.abs(from.x - target.x) + Math.abs(from.z - target.z)) * MIN_EDGE_SCORE;
	}

	private static List<ChunkPos> reconstructChunkRoute(
			ChunkPos start,
			ChunkPos target,
			Map<ChunkPos, ChunkPos> cameFrom
	) {
		List<ChunkPos> reversed = new ArrayList<>();
		ChunkPos current = target;
		while (!current.equals(start)) {
			reversed.add(current);
			current = cameFrom.get(current);
			if (current == null) {
				return List.of();
			}
		}
		Collections.reverse(reversed);
		return List.copyOf(reversed);
	}

	private Map<ChunkPos, Integer> tailCostsToTarget(
			ChunkPos target,
			long gameTime,
			int expiryTicks,
			Bounds bounds
	) {
		RouteCostKey key = new RouteCostKey(target, bounds, expiryTicks);
		TailCostEntry cached = routeCostCache.get(key);
		if (cached != null) {
			long age = gameTime - cached.computedAt;
			if (age >= 0L && age <= ROUTE_COST_CACHE_TICKS) {
				return cached.costs;
			}
			routeCostCache.remove(key);
		}

		Map<ChunkPos, Integer> costs = new HashMap<>();
		PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingInt(Node::cost));
		open.add(new Node(target, 0));
		costs.put(target, 0);
		while (!open.isEmpty()) {
			Node node = open.poll();
			if (node.cost != costs.getOrDefault(node.pos, Integer.MAX_VALUE)) {
				continue;
			}
			for (ChunkPos previous : neighbors(node.pos)) {
				if (!bounds.contains(previous)) {
					continue;
				}
				int edgeScore = getScore(previous, node.pos, gameTime, expiryTicks);
				if (edgeScore >= BLOCKED_SCORE) {
					continue;
				}
				int nextCost = node.cost + edgeScore;
				if (nextCost >= costs.getOrDefault(previous, Integer.MAX_VALUE)) {
					continue;
				}
				costs.put(previous, nextCost);
				open.add(new Node(previous, nextCost));
			}
		}
		Map<ChunkPos, Integer> immutableCosts = Map.copyOf(costs);
		routeCostCache.put(key, new TailCostEntry(gameTime, immutableCosts));
		trimRouteCostCache();
		return immutableCosts;
	}

	private int shortestCost(ChunkPos start, ChunkPos target, long gameTime, int expiryTicks, Bounds bounds) {
		PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingInt(Node::cost));
		Map<ChunkPos, Integer> best = new HashMap<>();
		open.add(new Node(start, 0));
		best.put(start, 0);
		while (!open.isEmpty()) {
			Node node = open.poll();
			if (node.cost != best.getOrDefault(node.pos, Integer.MAX_VALUE)) {
				continue;
			}
			if (node.pos.equals(target)) {
				return node.cost;
			}
			for (ChunkPos next : neighbors(node.pos)) {
				if (!bounds.contains(next)) {
					continue;
				}
				int edgeScore = getScore(node.pos, next, gameTime, expiryTicks);
				if (edgeScore >= BLOCKED_SCORE) {
					continue;
				}
				int nextCost = node.cost + edgeScore;
				if (nextCost >= best.getOrDefault(next, Integer.MAX_VALUE)) {
					continue;
				}
				best.put(next, nextCost);
				open.add(new Node(next, nextCost));
			}
		}
		return BLOCKED_SCORE;
	}

	private static ChunkPos sample(RandomSource random, List<Candidate> candidates, double temperature) {
		int best = candidates.stream().mapToInt(Candidate::totalCost).min().orElse(0);
		double safeTemperature = Math.max(1.0D, temperature);
		double totalWeight = 0.0D;
		for (Candidate candidate : candidates) {
			totalWeight += Math.exp(-(candidate.totalCost - best) / safeTemperature);
		}
		double roll = random.nextDouble() * totalWeight;
		for (Candidate candidate : candidates) {
			roll -= Math.exp(-(candidate.totalCost - best) / safeTemperature);
			if (roll <= 0.0D) {
				return candidate.pos;
			}
		}
		return candidates.get(candidates.size() - 1).pos;
	}

	private static int scoreForCost(double cost, int threshold) {
		double safeThreshold = Math.max(1, threshold);
		if (cost <= safeThreshold) {
			return Math.max(10, (int) Math.round(10.0D + 90.0D * cost / safeThreshold));
		}
		return Math.min(BLOCKED_SCORE - 1, (int) Math.round(100.0D + 200.0D * (cost / safeThreshold - 1.0D)));
	}

	private static int priorityScore(double sampledCost) {
		return Math.max(
				PRIORITY_UNKNOWN_SCORE,
				Math.min(BLOCKED_SCORE - 1, (int) Math.ceil(sampledCost)));
	}

	private int recentFailurePenalty(Edge edge, long gameTime) {
		FailureEntry failure = failures.get(edge);
		if (failure == null || gameTime - failure.lastFailureAt > FAILURE_WINDOW_TICKS) {
			return UNKNOWN_SCORE;
		}
		if (failure.count >= FAILURES_TO_BLOCK) {
			return BLOCKED_SCORE;
		}
		return Math.min(
				BLOCKED_SCORE - 1,
				UNKNOWN_SCORE + failure.count * RECENT_FAILURE_PENALTY);
	}

	private void trimToLimit() {
		while (edges.size() > MAX_SAVED_EDGES) {
			Edge oldest = edges.entrySet().stream()
					.min(Comparator.comparingLong(entry -> entry.getValue().updatedAt))
					.map(Map.Entry::getKey)
					.orElse(null);
			if (oldest == null) {
				return;
			}
			edges.remove(oldest);
			invalidateRouteCosts(oldest.from, oldest.to);
		}
		while (failures.size() > MAX_SAVED_EDGES) {
			Edge oldest = failures.entrySet().stream()
					.min(Comparator.comparingLong(entry -> entry.getValue().lastFailureAt))
					.map(Map.Entry::getKey)
					.orElse(null);
			if (oldest == null) {
				return;
			}
			failures.remove(oldest);
		}
	}

	private void trimRouteCostCache() {
		while (routeCostCache.size() > MAX_ROUTE_COST_CACHE) {
			var iterator = routeCostCache.keySet().iterator();
			if (!iterator.hasNext()) {
				return;
			}
			iterator.next();
			iterator.remove();
		}
	}

	private void invalidateRouteCosts(ChunkPos... chunks) {
		if (routeCostCache.isEmpty()) {
			return;
		}
		routeCostCache.entrySet().removeIf(entry -> {
			for (ChunkPos chunk : chunks) {
				if (entry.getKey().bounds.contains(chunk)) {
					return true;
				}
			}
			return false;
		});
	}

	private static boolean areAdjacent(ChunkPos first, ChunkPos second) {
		return first != null
				&& second != null
				&& Math.abs(first.x - second.x) + Math.abs(first.z - second.z) == 1;
	}

	private boolean isConfirmedCrossingProtected(Edge edge, long gameTime) {
		Entry entry = edges.get(edge);
		return entry != null
				&& !entry.priorityUnknown
				&& entry.score < BLOCKED_SCORE
				&& gameTime - entry.updatedAt >= 0L
				&& gameTime - entry.updatedAt < CONFIRMED_CROSSING_PROTECTION_TICKS;
	}

	private static List<ChunkPos> neighbors(ChunkPos chunk) {
		return List.of(
				new ChunkPos(chunk.x + 1, chunk.z),
				new ChunkPos(chunk.x - 1, chunk.z),
				new ChunkPos(chunk.x, chunk.z + 1),
				new ChunkPos(chunk.x, chunk.z - 1));
	}

	private record Edge(ChunkPos from, ChunkPos to) {
	}

	private record Entry(
			int score,
			double measuredCost,
			long updatedAt,
			BlockPos entryPoint,
			boolean priorityUnknown
	) {
	}

	private record FailureEntry(int count, long lastFailureAt) {
	}

	private record Node(ChunkPos pos, int cost) {
	}

	private record RouteNode(ChunkPos pos, int cost, int estimatedTotal, int hops, int tieBreaker) {
	}

	private record Candidate(ChunkPos pos, int totalCost) {
	}

	private record RouteCostKey(ChunkPos target, Bounds bounds, int expiryTicks) {
	}

	private record TailCostEntry(long computedAt, Map<ChunkPos, Integer> costs) {
	}

	public record Snapshot(
			ChunkPos from,
			ChunkPos to,
			int score,
			long updatedAt,
			boolean priorityUnknown
	) {
		public Snapshot(ChunkPos from, ChunkPos to, int score, long updatedAt) {
			this(from, to, score, updatedAt, false);
		}
	}

	public enum DebugStatus {
		UNKNOWN,
		PRIORITY_UNKNOWN,
		EXPIRED,
		RECORDED,
		BLOCKED,
		NON_ADJACENT
	}

	public record DebugEdge(DebugStatus status, int score, double measuredCost, long updatedAt) {
	}

	public record EdgeKey(ChunkPos from, ChunkPos to) {
	}

	public record DebugView(
			long gameTime,
			int expiryTicks,
			List<Snapshot> snapshots,
			Map<EdgeKey, DebugEdge> edges
	) {
		public DebugEdge getDebugEdge(ChunkPos from, ChunkPos to) {
			if (!areAdjacent(from, to)) {
				return new DebugEdge(DebugStatus.NON_ADJACENT, BLOCKED_SCORE, Double.NaN, 0L);
			}
			DebugEdge edge = edges.get(new EdgeKey(from, to));
			return edge == null
					? new DebugEdge(DebugStatus.UNKNOWN, UNKNOWN_SCORE, Double.NaN, 0L)
					: edge;
		}
	}

	private record Bounds(int minX, int maxX, int minZ, int maxZ) {
		static Bounds of(ChunkPos first, ChunkPos second, int margin) {
			int safeMargin = Math.max(0, margin);
			return new Bounds(
					Math.min(first.x, second.x) - safeMargin,
					Math.max(first.x, second.x) + safeMargin,
					Math.min(first.z, second.z) - safeMargin,
					Math.max(first.z, second.z) + safeMargin);
		}

		boolean contains(ChunkPos chunk) {
			return chunk.x >= minX && chunk.x <= maxX && chunk.z >= minZ && chunk.z <= maxZ;
		}
	}
}
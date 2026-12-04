package luowei.fortress_besieged.siege.path;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.Heightmap;

/** Incrementally samples internal territory crossings when an assault begins. */
public final class SiegeTerritoryConnectivityPrecomputer {
	private static final int SAMPLES_PER_SIDE = 3;
	private static final int EDGES_PER_TICK = 1;
	private static final int EDGE_INSET = 2;
	private static final int EXPANSION_CHUNKS = 2;
	private static final int[] LANES = { 2, 7, 12 };

	private SiegeTerritoryConnectivityPrecomputer() {
	}

	public static Task create(ServerLevel level, List<ChunkPos> owned, ChunkPos focus) {
		if (level == null || owned == null || owned.isEmpty()) {
			return Task.empty();
		}
		Set<Long> precheckKeys = new HashSet<>();
		List<ChunkPos> precheckChunks = new ArrayList<>();
		for (ChunkPos chunk : owned) {
			if (chunk == null) {
				continue;
			}
			for (int dx = -EXPANSION_CHUNKS; dx <= EXPANSION_CHUNKS; dx++) {
				for (int dz = -EXPANSION_CHUNKS; dz <= EXPANSION_CHUNKS; dz++) {
					ChunkPos expanded = new ChunkPos(chunk.x + dx, chunk.z + dz);
					if (precheckKeys.add(expanded.toLong())) {
						precheckChunks.add(expanded);
					}
				}
			}
		}
		List<Edge> edges = new ArrayList<>();
		for (ChunkPos from : precheckChunks) {
			for (ChunkPos to : neighbors(from)) {
				if (precheckKeys.contains(to.toLong())) {
					edges.add(new Edge(from, to));
				}
			}
		}
		ChunkPos orderingFocus = focus == null ? owned.get(0) : focus;
		edges.sort(Comparator
			.comparingInt((Edge edge) -> distance(edge.from, orderingFocus) + distance(edge.to, orderingFocus))
			.thenComparingInt(edge -> edge.from.x)
			.thenComparingInt(edge -> edge.from.z)
			.thenComparingInt(edge -> edge.to.x)
			.thenComparingInt(edge -> edge.to.z));
		return new Task(level, List.copyOf(edges));
	}

	public static final class Task {
		private final ServerLevel level;
		private final List<Edge> edges;
		private int nextEdge;

		private Task(ServerLevel level, List<Edge> edges) {
			this.level = level;
			this.edges = edges;
		}

		private static Task empty() {
			return new Task(null, List.of());
		}

		public boolean isFinished() {
			return nextEdge >= edges.size();
		}

		public int tick(SiegeChunkConnectivityMap map, long gameTime) {
			if (map == null || isFinished()) {
				return 0;
			}
			int processed = 0;
			while (processed < EDGES_PER_TICK && nextEdge < edges.size()) {
				Edge edge = edges.get(nextEdge++);
				if (!map.needsPriorityPrecheck(edge.from, edge.to)) {
					continue;
				}
				double minimum = minimumSampleCost(edge);
				if (Double.isFinite(minimum)) {
					map.recordPriorityUnknown(edge.from, edge.to, minimum, gameTime);
				}
				processed++;
			}
			return processed;
		}

		private double minimumSampleCost(Edge edge) {
			double minimum = Double.POSITIVE_INFINITY;
			List<BlockPos> starts = samplePoints(edge.from, edge.to);
			List<BlockPos> targets = samplePoints(edge.to, edge.from);
			for (BlockPos start : starts) {
				for (BlockPos target : targets) {
					SiegeCostPathfinder.Result result = SiegeCostPathfinder.findBetween(level, start, target);
					if (result != null && Double.isFinite(result.cost)) {
						minimum = Math.min(minimum, result.cost);
					}
				}
			}
			return minimum;
		}

		private List<BlockPos> samplePoints(ChunkPos chunk, ChunkPos toward) {
			List<BlockPos> points = new ArrayList<>(SAMPLES_PER_SIDE);
			boolean horizontal = chunk.z == toward.z;
			boolean positive = horizontal ? toward.x > chunk.x : toward.z > chunk.z;
			for (int lane : LANES) {
				int x = horizontal
						? (positive ? chunk.getMaxBlockX() - EDGE_INSET : chunk.getMinBlockX() + EDGE_INSET)
						: chunk.getMinBlockX() + lane;
				int z = horizontal
						? chunk.getMinBlockZ() + lane
						: (positive ? chunk.getMaxBlockZ() - EDGE_INSET : chunk.getMinBlockZ() + EDGE_INSET);
				int surface = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
				int y = Math.max(level.getMinY() + 1, Math.min(level.getMaxY() - 2, surface));
				points.add(new BlockPos(x, y, z));
			}
			return points;
		}
	}

	private static List<ChunkPos> neighbors(ChunkPos chunk) {
		return List.of(
				new ChunkPos(chunk.x + 1, chunk.z),
				new ChunkPos(chunk.x - 1, chunk.z),
				new ChunkPos(chunk.x, chunk.z + 1),
				new ChunkPos(chunk.x, chunk.z - 1));
	}

	private static int distance(ChunkPos first, ChunkPos second) {
		return Math.abs(first.x - second.x) + Math.abs(first.z - second.z);
	}

	private record Edge(ChunkPos from, ChunkPos to) {
	}
}

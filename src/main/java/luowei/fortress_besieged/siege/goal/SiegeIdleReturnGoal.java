package luowei.fortress_besieged.siege.goal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.Heightmap;

import luowei.fortress_besieged.siege.SiegeCluster;
import luowei.fortress_besieged.siege.SiegeClusterState;
import luowei.fortress_besieged.siege.SiegeUnitMode;
import luowei.fortress_besieged.siege.SiegeUnitRecord;
import luowei.fortress_besieged.siege.path.SiegeChunkConnectivityMap;

/**
 * IDLE 且不在 {@code targetChunk} 时：导航回进攻区块中心。
 * 已在目标区块内则不抢 MOVE，交给游荡 / {@link SiegeIdleDecideGoal}。
 */
public class SiegeIdleReturnGoal extends Goal {
	private static final int EDGE_EXPIRY_TICKS = 12000;
	private static final int EXPLORATION_TARGET_RANGE = 2;
	private final Mob mob;
	private final SiegeCluster cluster;
	private BlockPos explorationTarget;
	private ChunkPos explorationTargetChunk;

	public SiegeIdleReturnGoal(Mob mob, SiegeCluster cluster) {
		this.mob = mob;
		this.cluster = cluster;
		this.setFlags(SiegeAiHelper.moveLookFlags());
	}

	@Override
	public boolean canUse() {
		if (cluster.isDisbanded()) {
			return false;
		}
		if (cluster.getState() == SiegeClusterState.ASSAULT
				|| cluster.getState() == SiegeClusterState.FREE) {
			return false;
		}
		SiegeUnitRecord record = cluster.getUnit(mob);
		if (record == null || !cluster.isSquadLeader(mob) || record.getMode() != SiegeUnitMode.IDLE) {
			return false;
		}
		if (record.isExploring(mob.level().getGameTime())) {
			return true;
		}
		ChunkPos home = cluster.getHomeChunk();
		return home != null && !mob.chunkPosition().equals(home);
	}

	@Override
	public boolean canContinueToUse() {
		return canUse();
	}

	@Override
	public void start() {
		mob.setTarget(null);
		if (isExploring()) {
			moveExplore();
		} else {
			moveHome();
		}
	}

	@Override
	public void tick() {
		mob.setTarget(null);
		if (isExploring()) {
			if (explorationTarget == null || mob.getNavigation().isDone()) {
				moveExplore();
			}
			return;
		}
		ChunkPos home = cluster.getHomeChunk();
		if (home == null) {
			return;
		}
		if (mob.chunkPosition().equals(home)) {
			mob.getNavigation().stop();
			return;
		}
		if (mob.getNavigation().isDone()) {
			moveHome();
		}
	}

	@Override
	public void stop() {
		mob.getNavigation().stop();
		explorationTarget = null;
		explorationTargetChunk = null;
	}

	private boolean isExploring() {
		SiegeUnitRecord record = cluster.getUnit(mob);
		return record != null && record.isExploring(mob.level().getGameTime());
	}

	private void moveExplore() {
		if (!(mob.level() instanceof ServerLevel serverLevel)) {
			return;
		}
		ChunkPos current = mob.chunkPosition();
		ChunkPos home = cluster.getHomeChunk();
		List<ChunkPos> candidates = new ArrayList<>();
		for (ChunkPos candidate : adjacentChunks(current)) {
			if (home == null || !candidate.equals(home)) {
				candidates.add(candidate);
			}
		}
		if (candidates.isEmpty()) {
			return;
		}
		int currentHomeDistance = home == null ? 0 : chunkDistance(current, home);
		candidates.sort(Comparator.comparingInt(candidate -> -explorationScore(
				current, candidate, home, currentHomeDistance, serverLevel.getGameTime())));
		int choices = Math.min(EXPLORATION_TARGET_RANGE, candidates.size());
		ChunkPos destination = candidates.get(mob.getRandom().nextInt(choices));
		int x = destination.getMinBlockX() + 3 + mob.getRandom().nextInt(10);
		int z = destination.getMinBlockZ() + 3 + mob.getRandom().nextInt(10);
		int y = serverLevel.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
		explorationTarget = new BlockPos(x, y, z);
		explorationTargetChunk = destination;
		mob.getNavigation().moveTo(x + 0.5D, y, z + 0.5D, 1.0D);
	}

	private int explorationScore(
			ChunkPos current,
			ChunkPos candidate,
			ChunkPos home,
			int currentHomeDistance,
			long gameTime
	) {
		SiegeChunkConnectivityMap.DebugStatus status = cluster.getChunkConnectivity()
				.getDebugEdge(current, candidate, gameTime, EDGE_EXPIRY_TICKS).status();
		int score = switch (status) {
			case UNKNOWN, EXPIRED -> 80;
			case PRIORITY_UNKNOWN -> 120;
			case RECORDED -> 20;
			case BLOCKED -> -200;
			case NON_ADJACENT -> -1000;
		};
		if (home != null && chunkDistance(candidate, home) > currentHomeDistance) {
			score += 100;
		}
		if (candidate.equals(explorationTargetChunk)) {
			score -= 50;
		}
		return score;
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

	private void moveHome() {
		ChunkPos home = cluster.getHomeChunk();
		if (home == null || !(mob.level() instanceof ServerLevel serverLevel)) {
			return;
		}
		BlockPos center = new BlockPos(home.getMiddleBlockX(), mob.blockPosition().getY(), home.getMiddleBlockZ());
		int y = serverLevel.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, center.getX(), center.getZ());
		mob.getNavigation().moveTo(center.getX() + 0.5D, y, center.getZ() + 0.5D, 1.0D);
	}
}

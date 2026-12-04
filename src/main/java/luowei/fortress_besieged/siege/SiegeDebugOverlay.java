package luowei.fortress_besieged.siege;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.ChunkPos;

import luowei.fortress_besieged.siege.goal.SiegeAiHelper;
import luowei.fortress_besieged.siege.goal.SiegeTravelGoal;

/**
 * Debug-only：把围城单位当前的决策（ATTACK/DESTROY/TRAVEL/IDLE 及目标）画成头顶自定义名字，
 * 方便玩家肉眼核对「为什么这只怪不打/不挖」。默认关闭，{@code /siege debug names on|off} 切换。
 */
public final class SiegeDebugOverlay {
	private static volatile boolean namesEnabled;
	private static volatile boolean routeEnabled;
	private static volatile boolean pathEnabled;

	private SiegeDebugOverlay() {
	}

	public static boolean isEnabled() {
		return namesEnabled;
	}

	public static void setEnabled(boolean value) {
		namesEnabled = value;
	}

	public static boolean isRouteEnabled() {
		return routeEnabled;
	}

	public static void setRouteEnabled(boolean value) {
		routeEnabled = value;
	}

	public static boolean isPathEnabled() {
		return pathEnabled;
	}

	public static void setPathEnabled(boolean value) {
		pathEnabled = value;
	}

	/** 每个存活单位每 10 tick 调一次；关闭时清掉之前挂的名字。 */
	public static void update(Mob mob, SiegeUnitRecord record, SiegeCluster cluster) {
		if (mob == null || record == null) {
			return;
		}
		if (!namesEnabled && !routeEnabled && !pathEnabled) {
			if (mob.hasCustomName()) {
				mob.setCustomName(null);
				mob.setCustomNameVisible(false);
			}
			return;
		}
		SiegeUnitRecord leaderRecord = cluster.getSquadLeaderRecord(record);
		if (leaderRecord == null && namesEnabled) {
			mob.setCustomName(Component.literal("SQUAD LOST"));
			mob.setCustomNameVisible(true);
			return;
		}
		boolean follower = leaderRecord != null && !record.getMobId().equals(leaderRecord.getMobId());
		String nameLabel = namesEnabled && leaderRecord != null
				? (follower ? "FOLLOW " : "") + describe(mob, leaderRecord, cluster)
				: null;
		String routeLabel = routeEnabled ? describeRoute(mob, record, cluster) : null;
		if (routeLabel != null && follower) {
			routeLabel = "FOLLOW " + routeLabel;
		}
		String pathLabel = pathEnabled ? describePath(mob, record, cluster) : null;
		String debugLabel = routeLabel == null ? pathLabel
				: pathLabel == null ? routeLabel : routeLabel + " | " + pathLabel;
		String label = nameLabel == null ? debugLabel
				: debugLabel == null ? nameLabel : nameLabel + " | " + debugLabel;
		if (label == null) {
			if (mob.hasCustomName()) {
				mob.setCustomName(null);
				mob.setCustomNameVisible(false);
			}
			return;
		}
		mob.setCustomName(Component.literal(label));
		mob.setCustomNameVisible(true);
	}

	private static String describeRoute(Mob mob, SiegeUnitRecord record, SiegeCluster cluster) {
		Mob leader = cluster.getSquadLeader(mob);
		SiegeUnitRecord leaderRecord = cluster.getSquadLeaderRecord(record);
		if (leader == null || leaderRecord == null || leaderRecord.getMode() != SiegeUnitMode.TRAVEL) {
			return null;
		}
		SiegeTravelGoal goal = SiegeAiHelper.findTravelGoal(leader);
		if (goal == null) {
			return null;
		}
		BlockPos waypoint = goal.getDebugWaypoint();
		ChunkPos nextChunk = leaderRecord.getNextTravelChunk(leader.chunkPosition());
		ChunkPos waypointChunk = goal.getDebugWaypointChunk();
		Integer nextChunkCost = goal.getDebugNextChunkCost();
		if (waypoint == null && nextChunk == null) {
			return null;
		}
		StringBuilder label = new StringBuilder("PATH ")
				.append(formatBlock(waypoint))
				.append(" NEXT_CHUNK ").append(formatChunk(nextChunk));
		if (nextChunk != null) {
			label.append(" COST ").append(formatCost(nextChunkCost));
		}
		if (waypointChunk != null && !waypointChunk.equals(nextChunk)) {
			label.append(" VIA ").append(formatChunk(waypointChunk));
		}
		return label.toString();
	}

	private static String describePath(Mob mob, SiegeUnitRecord record, SiegeCluster cluster) {
		Mob leader = cluster.getSquadLeader(mob);
		SiegeUnitRecord leaderRecord = cluster.getSquadLeaderRecord(record);
		if (leader == null || leaderRecord == null) {
			return null;
		}
		String prefix = leaderRecord.getMobId().equals(record.getMobId()) ? "PATH" : "FOLLOW_PATH";
		if (leaderRecord.getMode() == SiegeUnitMode.TRAVEL) {
			SiegeTravelGoal goal = SiegeAiHelper.findTravelGoal(leader);
			if (goal == null) {
				return null;
			}
			return formatPathDetails(
					prefix,
					goal.getDebugAlgorithm(),
					goal.getDebugAction(),
					goal.getDebugMiningBlock(),
					goal.getDebugPlaceBlock(),
					goal.getDebugWalkBlock(),
					null);
		}
		if (leaderRecord.getMode() == SiegeUnitMode.DESTROY) {
			var goal = SiegeAiHelper.findDestroyGoal(leader);
			if (goal == null) {
				return null;
			}
			return formatPathDetails(
					prefix,
					goal.getDebugAlgorithm(),
					goal.getDebugAction(),
					goal.getDebugMiningBlock(),
					goal.getDebugPlaceBlock(),
					goal.getDebugWalkBlock(),
					goal.getDebugAssignedBlock());
		}
		return null;
	}

	private static String formatPathDetails(
			String prefix,
			String algorithm,
			String action,
			BlockPos mining,
			BlockPos place,
			BlockPos walk,
			BlockPos assigned
	) {
		StringBuilder label = new StringBuilder(prefix)
				.append(" ALG=").append(algorithm)
				.append(" ACT=").append(action)
				.append(" MINE=").append(formatBlock(mining))
				.append(" PLACE=").append(formatBlock(place))
				.append(" WALK=").append(formatBlock(walk));
		if (assigned != null) {
			label.append(" TARGET=").append(formatBlock(assigned));
		}
		return label.toString();
	}

	private static String describe(Mob mob, SiegeUnitRecord record, SiegeCluster cluster) {
		return switch (record.getMode()) {
			case IDLE -> "IDLE";
			case TRAVEL -> "->" + describeTravelMode(record) + " " + describeTravelGoal(mob, record, cluster);
			case ATTACK -> "ATK " + resolveChaseName(mob, record, cluster);
			case DESTROY -> "DIG " + formatBlock(record.getTrackedBlock());
		};
	}

	private static String describeTravelMode(SiegeUnitRecord record) {
		if (record.getExplorationTargetChunk() != null) {
			return "EXPLORE";
		}
		SiegeUnitMode travelMode = record.getTravelMode();
		return travelMode == null ? "UNKNOWN" : travelMode.name();
	}

	private static String describeTravelGoal(Mob mob, SiegeUnitRecord record, SiegeCluster cluster) {
		if (record.getExplorationTargetChunk() != null) {
			return "CHUNK " + formatChunk(record.getExplorationTargetChunk());
		}
		if (record.getTravelMode() == SiegeUnitMode.DESTROY) {
			return formatBlock(record.getTrackedBlock());
		}
		return resolveChaseName(mob, record, cluster);
	}

	private static String resolveChaseName(Mob mob, SiegeUnitRecord record, SiegeCluster cluster) {
		SiegeCluster.ChaseTargetStatus status = cluster.getChaseTargetStatus(cluster.getLevel(), record);
		if (status != SiegeCluster.ChaseTargetStatus.VALID) {
			return status.name();
		}
		var target = cluster.resolveChaseTarget(cluster.getLevel(), record);
		return target == null ? SiegeCluster.ChaseTargetStatus.INVALID.name() : target.getName().getString();
	}

	private static String formatBlock(BlockPos pos) {
		return pos == null ? "?" : pos.getX() + "," + pos.getY() + "," + pos.getZ();
	}

	private static String formatChunk(ChunkPos pos) {
		return pos == null ? "?" : pos.x + "," + pos.z;
	}

	private static String formatCost(Integer cost) {
		return cost == null ? "?" : cost.toString();
	}
}

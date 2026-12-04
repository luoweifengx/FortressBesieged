package luowei.fortress_besieged.siege;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.storage.LevelResource;

import luowei.fortress_besieged.FortressBesieged;
import luowei.fortress_besieged.siege.goal.SiegeAiHelper;
import luowei.fortress_besieged.siege.goal.SiegeAttackGoal;
import luowei.fortress_besieged.siege.goal.SiegeDestroyBlockGoal;
import luowei.fortress_besieged.siege.goal.SiegeGhastBombardGoal;
import luowei.fortress_besieged.siege.goal.SiegeTravelGoal;
import luowei.fortress_besieged.siege.path.SiegeChunkConnectivityMap;

/**
 * Per-assault JSONL diagnostic archive. Every tick records every known unit;
 * full connectivity edges are written at assault start and whenever the map changes.
 */
final class SiegeAssaultLog {
	private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
	private static final int EDGE_EXPIRY_TICKS = 12000;

	private final ServerLevel level;
	private final UUID clusterId;
	private final String sessionId;
	private final Path file;
	private final BufferedWriter writer;
	private final Map<UUID, String> lastDecision = new HashMap<>();
	private String lastMapSignature;
	private boolean closed;

	private SiegeAssaultLog(
			ServerLevel level,
			UUID clusterId,
			String sessionId,
			Path file,
			BufferedWriter writer
	) {
		this.level = level;
		this.clusterId = clusterId;
		this.sessionId = sessionId;
		this.file = file;
		this.writer = writer;
	}

	static SiegeAssaultLog open(SiegeCluster cluster, String reason) {
		if (cluster == null || cluster.getLevel() == null || cluster.getLevel().getServer() == null) {
			return null;
		}
		ServerLevel level = cluster.getLevel();
		Path dir = level.getServer().getWorldPath(LevelResource.ROOT)
				.resolve("fortress-besieged-debug")
				.resolve("assault-logs");
		String sessionId = UUID.randomUUID().toString();
		Path file = dir.resolve("assault-" + cluster.getId() + "-" + level.getGameTime() + "-" + sessionId + ".jsonl");
		try {
			Files.createDirectories(dir);
			BufferedWriter writer = Files.newBufferedWriter(
					file,
					StandardOpenOption.CREATE,
					StandardOpenOption.APPEND);
			SiegeAssaultLog log = new SiegeAssaultLog(level, cluster.getId(), sessionId, file, writer);
			log.writeEvent(log.baseEvent("assault_start", cluster), object -> {
				object.addProperty("reason", reason == null ? "unknown" : reason);
				object.addProperty("sessionId", log.sessionId);
			});
			log.writeMap(cluster, "assault_start", true);
			return log;
		} catch (IOException e) {
			FortressBesieged.LOGGER.warn(
					"[siege assault-log] failed to open {}: {}",
					file,
					e.toString());
			return null;
		}
	}

	void recordTick(SiegeCluster cluster) {
		if (closed || cluster == null) {
			return;
		}
		writeMap(cluster, "changed", false);
		JsonObject tick = baseEvent("tick", cluster);
		tick.addProperty("sessionId", sessionId);
		tick.addProperty("living", cluster.getLivingCount());
		write(tick);
		for (UUID mobId : new ArrayList<>(cluster.unitIds())) {
			SiegeUnitRecord record = cluster.getUnit(mobId);
			if (record == null) {
				continue;
			}
			Mob mob = cluster.resolveMobForDiagnostics(mobId);
			JsonObject unit = unitSnapshot(cluster, record, mob);
			String decision = GSON.toJson(unit);
			String previous = lastDecision.put(mobId, decision);
			if (!decision.equals(previous)) {
				JsonObject decisionEvent = baseEvent("unit_decision", cluster);
				decisionEvent.addProperty("sessionId", sessionId);
				decisionEvent.add("unit", unit);
				if (previous != null) {
					decisionEvent.addProperty("previousFingerprint", Integer.toHexString(previous.hashCode()));
				}
				write(decisionEvent);
			}
			JsonObject unitEvent = baseEvent("unit_tick", cluster);
			unitEvent.addProperty("sessionId", sessionId);
			unitEvent.add("unit", unit);
			write(unitEvent);
		}
	}

	void recordState(SiegeCluster cluster, SiegeClusterState from, String to, String reason) {
		if (closed || cluster == null) {
			return;
		}
		JsonObject event = baseEvent("state", cluster);
		event.addProperty("sessionId", sessionId);
		event.addProperty("from", from == null ? "null" : from.name());
		event.addProperty("to", to);
		event.addProperty("reason", reason);
		write(event);
	}

	void recordUnitRemoved(SiegeCluster cluster, UUID mobId, String reason) {
		if (closed || cluster == null || mobId == null) {
			return;
		}
		JsonObject event = baseEvent("unit_removed", cluster);
		event.addProperty("sessionId", sessionId);
		event.addProperty("mobId", mobId.toString());
		event.addProperty("reason", reason == null ? "unknown" : reason);
		write(event);
	}

	void recordDecision(SiegeCluster cluster, UUID mobId, String choice, BlockPos destroyPos) {
		if (closed || cluster == null || mobId == null) {
			return;
		}
		JsonObject event = baseEvent("decision", cluster);
		event.addProperty("sessionId", sessionId);
		event.addProperty("mobId", mobId.toString());
		event.addProperty("choice", choice == null ? "unknown" : choice);
		addBlock(event, "destroyPos", destroyPos);
		write(event);
	}

	void recordCrossing(
			SiegeCluster cluster,
			UUID mobId,
			ChunkPos from,
			ChunkPos to,
			double cost,
			int threshold,
			BlockPos entryPoint,
			boolean planned
	) {
		if (closed || cluster == null) {
			return;
		}
		JsonObject event = baseEvent("crossing", cluster);
		event.addProperty("sessionId", sessionId);
		event.addProperty("mobId", mobId == null ? null : mobId.toString());
		addChunk(event, "from", from);
		addChunk(event, "to", to);
		event.addProperty("measuredCost", cost);
		event.addProperty("threshold", threshold);
		event.addProperty("planned", planned);
		addBlock(event, "entryPoint", entryPoint);
		write(event);
	}

	void finish(SiegeCluster cluster, String reason) {
		if (closed) {
			return;
		}
		if (cluster != null) {
			writeMap(cluster, "assault_end", true);
			JsonObject event = baseEvent("assault_end", cluster);
			event.addProperty("sessionId", sessionId);
			event.addProperty("reason", reason == null ? "unknown" : reason);
			write(event);
		}
		close();
	}

	void close() {
		if (closed) {
			return;
		}
		closed = true;
		try {
			writer.flush();
			writer.close();
		} catch (IOException e) {
			FortressBesieged.LOGGER.warn(
					"[siege assault-log] failed to close {}: {}",
					file,
					e.toString());
		}
	}

	private void writeMap(SiegeCluster cluster, String reason, boolean force) {
		SiegeChunkConnectivityMap.DebugView view = cluster.getChunkConnectivity()
				.captureDebugView(level.getGameTime(), EDGE_EXPIRY_TICKS);
		List<SiegeChunkConnectivityMap.Snapshot> snapshots = new ArrayList<>(view.snapshots());
		snapshots.sort(Comparator
				.comparingInt((SiegeChunkConnectivityMap.Snapshot snapshot) -> snapshot.from().x)
				.thenComparingInt(snapshot -> snapshot.from().z)
				.thenComparingInt(snapshot -> snapshot.to().x)
				.thenComparingInt(snapshot -> snapshot.to().z));
		String signature = mapSignature(snapshots, view);
		if (!force && signature.equals(lastMapSignature)) {
			return;
		}
		lastMapSignature = signature;
		JsonObject event = baseEvent("connectivity_map", cluster);
		event.addProperty("sessionId", sessionId);
		event.addProperty("reason", reason);
		event.addProperty("expiryTicks", EDGE_EXPIRY_TICKS);
		event.addProperty("signature", signature);
		JsonArray edges = new JsonArray();
		for (SiegeChunkConnectivityMap.Snapshot snapshot : snapshots) {
			JsonObject edge = new JsonObject();
			addChunk(edge, "from", snapshot.from());
			addChunk(edge, "to", snapshot.to());
			edge.addProperty("score", snapshot.score());
			edge.addProperty("updatedAt", snapshot.updatedAt());
			edge.addProperty("priorityUnknown", snapshot.priorityUnknown());
			SiegeChunkConnectivityMap.DebugEdge debug = view.getDebugEdge(snapshot.from(), snapshot.to());
			edge.addProperty("status", debug.status().name());
			edge.addProperty("measuredCost", debug.measuredCost());
			edge.addProperty("recentFailures", cluster.getChunkConnectivity().getRecentFailureCount(
					snapshot.from(), snapshot.to(), level.getGameTime()));
			edges.add(edge);
		}
		event.add("edges", edges);
		write(event);
	}

	private static String mapSignature(
			List<SiegeChunkConnectivityMap.Snapshot> snapshots,
			SiegeChunkConnectivityMap.DebugView view
	) {
		StringBuilder value = new StringBuilder();
		for (SiegeChunkConnectivityMap.Snapshot snapshot : snapshots) {
			value.append(snapshot.from().x).append(',').append(snapshot.from().z)
					.append('>').append(snapshot.to().x).append(',').append(snapshot.to().z)
					.append(':').append(snapshot.score()).append(':').append(snapshot.updatedAt())
					.append(':').append(snapshot.priorityUnknown())
					.append(':').append(view.getDebugEdge(snapshot.from(), snapshot.to()).status())
					.append(';');
		}
		return Integer.toHexString(value.toString().hashCode());
	}

	private JsonObject unitSnapshot(SiegeCluster cluster, SiegeUnitRecord record, Mob mob) {
		JsonObject unit = new JsonObject();
		unit.addProperty("mobId", record.getMobId().toString());
		unit.addProperty("mode", record.getMode().name());
		unit.addProperty("travelMode", record.getTravelMode() == null ? null : record.getTravelMode().name());
		unit.addProperty("firstTargetRollDone", record.isFirstTargetRollDone());
		unit.addProperty("miningDeadlineTick", record.getMiningDeadlineTick());
		unit.addProperty("miningSessionExhausted", record.isMiningSessionExhausted());
		unit.addProperty("squadLeaderId", record.getSquadLeaderId() == null ? null : record.getSquadLeaderId().toString());
		unit.addProperty("squadSlot", record.getSquadSlot());
		addBlock(unit, "trackedBlock", record.getTrackedBlock());
		addChunk(unit, "explorationTargetChunk", record.getExplorationTargetChunk());
		unit.addProperty("initialChaseId", string(record.getInitialChaseId()));
		unit.addProperty("currentChaseId", string(record.getCurrentChaseId()));
		unit.addProperty("lockedAggro", record.hasLockedAggro());
		unit.addProperty("returningHome", record.isReturningHome());
		if (mob == null) {
			unit.addProperty("loaded", false);
			unit.add("activeGoals", new JsonArray());
			return unit;
		}
		unit.addProperty("loaded", true);
		unit.addProperty("entityType", mob.getType().getDescriptionId());
		unit.addProperty("health", mob.getHealth());
		unit.addProperty("maxHealth", mob.getMaxHealth());
		unit.addProperty("onGround", mob.onGround());
		unit.addProperty("inWater", mob.isInWater());
		unit.addProperty("navigationDone", mob.getNavigation().isDone());
		addBlock(unit, "position", mob.blockPosition());
		addChunk(unit, "chunk", mob.chunkPosition());
		Entity target = mob.getTarget();
		unit.addProperty("mobTargetId", target == null ? null : target.getUUID().toString());
		if (target != null) {
			addBlock(unit, "mobTargetPosition", target.blockPosition());
			unit.addProperty("mobTargetType", target.getType().toString());
		}
		LivingEntity chase = cluster.resolveChaseTarget(level, record);
		if (chase != null) {
			unit.addProperty("resolvedChaseId", chase.getUUID().toString());
			addBlock(unit, "resolvedChasePosition", chase.blockPosition());
		}
		JsonArray activeGoals = new JsonArray();
		for (String goal : SiegeAiHelper.describeRunningGoals(mob)) {
			activeGoals.add(goal);
		}
		unit.add("activeGoals", activeGoals);
		addGoalDetails(unit, mob);
		return unit;
	}

	private static void addGoalDetails(JsonObject unit, Mob mob) {
		SiegeTravelGoal travel = SiegeAiHelper.findTravelGoal(mob);
		if (travel != null) {
			JsonObject details = new JsonObject();
			details.addProperty("algorithm", travel.getDebugAlgorithm());
			details.addProperty("action", travel.getDebugAction());
			addBlock(details, "waypoint", travel.getDebugWaypoint());
			addChunk(details, "waypointChunk", travel.getDebugWaypointChunk());
			addChunk(details, "targetChunk", travel.getDebugTargetChunk());
			addBlock(details, "miningBlock", travel.getDebugMiningBlock());
			addBlock(details, "placeBlock", travel.getDebugPlaceBlock());
			addBlock(details, "walkBlock", travel.getDebugWalkBlock());
			Integer nextCost = travel.getDebugNextChunkCost();
			if (nextCost != null) {
				details.addProperty("nextChunkCost", nextCost);
			}
			unit.add("travelGoal", details);
		}
		SiegeDestroyBlockGoal destroy = SiegeAiHelper.findDestroyGoal(mob);
		if (destroy != null) {
			JsonObject details = new JsonObject();
			details.addProperty("algorithm", destroy.getDebugAlgorithm());
			details.addProperty("action", destroy.getDebugAction());
			details.addProperty("breakProgress", destroy.getDebugBreakProgress());
			addBlock(details, "assignedBlock", destroy.getDebugAssignedBlock());
			addBlock(details, "miningBlock", destroy.getDebugMiningBlock());
			addBlock(details, "placeBlock", destroy.getDebugPlaceBlock());
			addBlock(details, "walkBlock", destroy.getDebugWalkBlock());
			unit.add("destroyGoal", details);
		}
		SiegeAttackGoal attack = SiegeAiHelper.findAttackGoal(mob);
		if (attack != null) {
			JsonObject details = new JsonObject();
			addBlock(details, "breachTarget", attack.getDebugBreachTarget());
			addBlock(details, "attackRouteTarget", attack.getDebugAttackRouteTarget());
			details.addProperty("stuckTicks", attack.getDebugStuckTicks());
			unit.add("attackGoal", details);
		}
		SiegeGhastBombardGoal bombard = SiegeAiHelper.findGhastBombardGoal(mob);
		if (bombard != null) {
			JsonObject details = new JsonObject();
			addBlock(details, "target", bombard.getDebugTarget());
			details.addProperty("chargeTime", bombard.getDebugChargeTime());
			details.addProperty("lostSightTicks", bombard.getDebugLostSightTicks());
			unit.add("ghastBombardGoal", details);
		}
	}

	private JsonObject baseEvent(String type, SiegeCluster cluster) {
		JsonObject event = new JsonObject();
		event.addProperty("event", type);
		event.addProperty("clusterId", clusterId.toString());
		event.addProperty("sessionId", sessionId);
		event.addProperty("gameTime", level.getGameTime());
		event.addProperty("dayTime", level.getDayTime());
		event.addProperty("tick", cluster.getTickCounterForDiagnostics());
		event.addProperty("state", cluster.getState().name());
		event.addProperty("dimension", level.dimension().location().toString());
		addChunk(event, "anchorChunk", cluster.getAnchorChunk());
		addChunk(event, "targetChunk", cluster.getTargetChunk());
		return event;
	}

	private void writeEvent(JsonObject event, java.util.function.Consumer<JsonObject> additions) {
		additions.accept(event);
		write(event);
	}

	private void write(JsonObject event) {
		if (closed) {
			return;
		}
		try {
			writer.write(GSON.toJson(event));
			writer.newLine();
			writer.flush();
		} catch (IOException e) {
			closed = true;
			FortressBesieged.LOGGER.warn(
					"[siege assault-log] disabled after write failure {}: {}",
					file,
					e.toString());
			try {
				writer.close();
			} catch (IOException ignored) {
			}
		}
	}

	private static String string(UUID value) {
		return value == null ? null : value.toString();
	}

	private static void addChunk(JsonObject object, String name, ChunkPos pos) {
		if (pos == null) {
			return;
		}
		JsonObject value = new JsonObject();
		value.addProperty("x", pos.x);
		value.addProperty("z", pos.z);
		object.add(name, value);
	}

	private static void addBlock(JsonObject object, String name, BlockPos pos) {
		if (pos == null) {
			return;
		}
		JsonObject value = new JsonObject();
		value.addProperty("x", pos.getX());
		value.addProperty("y", pos.getY());
		value.addProperty("z", pos.getZ());
		object.add(name, value);
	}
}
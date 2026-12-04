package luowei.fortress_besieged.siege;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

import luowei.fortress_besieged.siege.path.SiegeChunkConnectivityMap;

/**
 * 维度级集群存档。文件：{@code <dimension>/data/fortress_besieged_clusters.dat}
 *（主世界在 {@code saves/<world>/data/}）。
 */
public final class SiegeClusterSavedData extends SavedData {
	public static final String ID = "fortress_besieged_clusters";

	private static final Codec<SiegeClusterState> STATE_CODEC = Codec.STRING.xmap(
			s -> {
				try {
					return SiegeClusterState.valueOf(s);
				} catch (IllegalArgumentException e) {
					return SiegeClusterState.ASSEMBLE;
				}
			},
			Enum::name);

	private static final Codec<SiegeUnitMode> MODE_CODEC = Codec.STRING.xmap(
			s -> {
				try {
					return SiegeUnitMode.valueOf(s);
				} catch (IllegalArgumentException e) {
					return SiegeUnitMode.IDLE;
				}
			},
			Enum::name);

	private static final Codec<Map<UUID, List<UUID>>> UUID_LIST_MAP_CODEC =
			Codec.unboundedMap(UUIDUtil.STRING_CODEC, UUIDUtil.CODEC.listOf());
	private static final Codec<SiegeChunkConnectivityMap.Snapshot> CHUNK_EDGE_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			ChunkPos.CODEC.fieldOf("from").forGetter(SiegeChunkConnectivityMap.Snapshot::from),
			ChunkPos.CODEC.fieldOf("to").forGetter(SiegeChunkConnectivityMap.Snapshot::to),
			Codec.INT.fieldOf("score").forGetter(SiegeChunkConnectivityMap.Snapshot::score),
			Codec.LONG.fieldOf("updatedAt").forGetter(SiegeChunkConnectivityMap.Snapshot::updatedAt),
			Codec.BOOL.optionalFieldOf("priorityUnknown", false)
					.forGetter(SiegeChunkConnectivityMap.Snapshot::priorityUnknown)
	).apply(instance, SiegeChunkConnectivityMap.Snapshot::new));

	public static final Codec<UnitSnapshot> UNIT_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			UUIDUtil.CODEC.fieldOf("mobId").forGetter(UnitSnapshot::mobId),
			MODE_CODEC.fieldOf("mode").forGetter(UnitSnapshot::mode),
			BlockPos.CODEC.optionalFieldOf("trackedBlock").forGetter(UnitSnapshot::trackedBlock),
			UUIDUtil.CODEC.optionalFieldOf("initialChaseId").forGetter(UnitSnapshot::initialChaseId),
			UUIDUtil.CODEC.optionalFieldOf("currentChaseId").forGetter(UnitSnapshot::currentChaseId),
			Codec.BOOL.optionalFieldOf("firstTargetRollDone", false).forGetter(UnitSnapshot::firstTargetRollDone),
			Codec.LONG.optionalFieldOf("miningDeadlineTick", 0L).forGetter(UnitSnapshot::miningDeadlineTick),
			UUIDUtil.CODEC.optionalFieldOf("squadLeaderId").forGetter(UnitSnapshot::squadLeaderId),
			Codec.INT.optionalFieldOf("squadSlot", 0).forGetter(UnitSnapshot::squadSlot)
	).apply(instance, UnitSnapshot::new));

	public static final Codec<ClusterSnapshot> CLUSTER_CODEC = RecordCodecBuilder.create(instance -> instance.group(
			UUIDUtil.CODEC.fieldOf("id").forGetter(ClusterSnapshot::id),
			ResourceLocation.CODEC.fieldOf("dimension").forGetter(ClusterSnapshot::dimension),
			STATE_CODEC.fieldOf("state").forGetter(ClusterSnapshot::state),
			ChunkPos.CODEC.fieldOf("anchorChunk").forGetter(ClusterSnapshot::anchorChunk),
			ChunkPos.CODEC.optionalFieldOf("targetChunk").forGetter(ClusterSnapshot::targetChunk),
			Codec.STRING.optionalFieldOf("templateId").forGetter(ClusterSnapshot::templateId),
			Codec.STRING.optionalFieldOf("templateName").forGetter(ClusterSnapshot::templateName),
			Codec.STRING.optionalFieldOf("race").forGetter(ClusterSnapshot::race),
			Codec.STRING.optionalFieldOf("tier").forGetter(ClusterSnapshot::tier),
			UNIT_CODEC.listOf().fieldOf("units").forGetter(ClusterSnapshot::units),
			UUIDUtil.CODEC.listOf().optionalFieldOf("attackTrackList", List.of())
					.forGetter(ClusterSnapshot::attackTrackList),
			UUID_LIST_MAP_CODEC.optionalFieldOf("attackToUnits", Map.of())
					.forGetter(ClusterSnapshot::attackToUnits),
			UUID_LIST_MAP_CODEC.optionalFieldOf("globalPlayerMap", Map.of())
					.forGetter(ClusterSnapshot::globalPlayerMap),
			CHUNK_EDGE_CODEC.listOf().optionalFieldOf("chunkConnectivity", List.of())
					.forGetter(ClusterSnapshot::chunkConnectivity)
	).apply(instance, ClusterSnapshot::new));

	private static final Codec<SiegeClusterSavedData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
			CLUSTER_CODEC.listOf().fieldOf("clusters").forGetter(SiegeClusterSavedData::clusters),
			UUIDUtil.CODEC.listOf().optionalFieldOf("pendingDiscard", List.of())
					.forGetter(SiegeClusterSavedData::pendingDiscard),
			CHUNK_EDGE_CODEC.listOf().optionalFieldOf("chunkConnectivity", List.of())
					.forGetter(SiegeClusterSavedData::chunkConnectivity)
	).apply(instance, SiegeClusterSavedData::new));

	public static final SavedDataType<SiegeClusterSavedData> TYPE = new SavedDataType<>(
			ID,
			ctx -> new SiegeClusterSavedData(List.of(), List.of(), List.of()),
			ctx -> CODEC,
			DataFixTypes.SAVED_DATA_COMMAND_STORAGE);

	private List<ClusterSnapshot> clusters;
	private List<UUID> pendingDiscard;
	private List<SiegeChunkConnectivityMap.Snapshot> chunkConnectivity;

	private SiegeClusterSavedData(
			List<ClusterSnapshot> clusters,
			List<UUID> pendingDiscard,
			List<SiegeChunkConnectivityMap.Snapshot> chunkConnectivity
	) {
		this.clusters = clusters == null ? List.of() : List.copyOf(clusters);
		this.pendingDiscard = pendingDiscard == null ? List.of() : List.copyOf(pendingDiscard);
		this.chunkConnectivity = chunkConnectivity == null ? List.of() : List.copyOf(chunkConnectivity);
	}

	public static SiegeClusterSavedData get(ServerLevel level) {
		return level.getDataStorage().computeIfAbsent(TYPE);
	}

	public List<ClusterSnapshot> clusters() {
		return clusters;
	}

	public List<UUID> pendingDiscard() {
		return pendingDiscard;
	}

	public List<SiegeChunkConnectivityMap.Snapshot> chunkConnectivity() {
		return chunkConnectivity;
	}

	public void replace(
			List<ClusterSnapshot> next,
			List<UUID> pending,
			List<SiegeChunkConnectivityMap.Snapshot> connectivity
	) {
		this.clusters = next == null ? List.of() : List.copyOf(next);
		this.pendingDiscard = pending == null ? List.of() : List.copyOf(pending);
		this.chunkConnectivity = connectivity == null ? List.of() : List.copyOf(connectivity);
		setDirty();
	}

	public record UnitSnapshot(
			UUID mobId,
			SiegeUnitMode mode,
			Optional<BlockPos> trackedBlock,
			Optional<UUID> initialChaseId,
			Optional<UUID> currentChaseId,
			boolean firstTargetRollDone,
			long miningDeadlineTick,
			Optional<UUID> squadLeaderId,
			int squadSlot
	) {
		public static UnitSnapshot from(SiegeUnitRecord record) {
			return new UnitSnapshot(
					record.getMobId(),
					record.getMode(),
					Optional.ofNullable(record.getTrackedBlock()),
					Optional.ofNullable(record.getInitialChaseId()),
					Optional.ofNullable(record.getCurrentChaseId()),
					record.isFirstTargetRollDone(),
					record.getMiningDeadlineTick(),
					Optional.ofNullable(record.getSquadLeaderId()),
					record.getSquadSlot());
		}

		public SiegeUnitRecord toRecord() {
			SiegeUnitRecord record = new SiegeUnitRecord(mobId);
			// A travel route contains runtime-only waypoint actions, so it must be replanned after loading.
			record.setMode(mode == SiegeUnitMode.TRAVEL ? SiegeUnitMode.IDLE : mode);
			trackedBlock.ifPresent(record::setTrackedBlock);
			initialChaseId.ifPresent(record::setInitialChaseId);
			currentChaseId.ifPresent(record::setCurrentChaseId);
			record.setFirstTargetRollDone(firstTargetRollDone);
			record.setMiningDeadlineTick(miningDeadlineTick);
			squadLeaderId.ifPresent(record::setSquadLeaderId);
			record.setSquadSlot(squadSlot);
			return record;
		}
	}

	public record ClusterSnapshot(
			UUID id,
			ResourceLocation dimension,
			SiegeClusterState state,
			ChunkPos anchorChunk,
			Optional<ChunkPos> targetChunk,
			Optional<String> templateId,
			Optional<String> templateName,
			Optional<String> race,
			Optional<String> tier,
			List<UnitSnapshot> units,
			List<UUID> attackTrackList,
			Map<UUID, List<UUID>> attackToUnits,
			Map<UUID, List<UUID>> globalPlayerMap,
			List<SiegeChunkConnectivityMap.Snapshot> chunkConnectivity
	) {
		public ClusterSnapshot {
			units = units == null ? List.of() : List.copyOf(units);
			attackTrackList = attackTrackList == null ? List.of() : List.copyOf(attackTrackList);
			attackToUnits = copyUuidListMap(attackToUnits);
			globalPlayerMap = copyUuidListMap(globalPlayerMap);
			chunkConnectivity = chunkConnectivity == null ? List.of() : List.copyOf(chunkConnectivity);
			targetChunk = targetChunk == null ? Optional.empty() : targetChunk;
			templateId = templateId == null ? Optional.empty() : templateId;
			templateName = templateName == null ? Optional.empty() : templateName;
			race = race == null ? Optional.empty() : race;
			tier = tier == null ? Optional.empty() : tier;
		}

		static Map<UUID, List<UUID>> copyUuidListMap(Map<UUID, List<UUID>> src) {
			if (src == null || src.isEmpty()) {
				return Map.of();
			}
			Map<UUID, List<UUID>> out = new HashMap<>();
			for (Map.Entry<UUID, List<UUID>> entry : src.entrySet()) {
				out.put(entry.getKey(), new ArrayList<>(entry.getValue()));
			}
			return out;
		}
	}
}

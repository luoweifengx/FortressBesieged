package luowei.fortress_besieged.siege;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;

import net.fabricmc.loader.api.FabricLoader;

import luowei.fortress_besieged.FortressBesieged;

/**
 * 集群运行时行为开关。启动时从 {@code config/fortress-besieged-behavior.json} 加载，缺失则写默认。
 */
public final class SiegeClusterBehaviorConfig {
	public static final String FILE_NAME = "fortress-besieged-behavior.json";

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
	private static SiegeClusterBehaviorConfig INSTANCE = defaults();

	/**
	 * FREE：追击目标离开中心 7×7 时，是否把受影响单位回满血。默认 {@code false}。
	 */
	public final boolean healOnTargetLeaveZone;
	/** 每个目标小队人数；1 表示所有怪物各自行动，不组成小队。 */
	public final int squadSize;
	/** 是否写入每次围城的 JSONL 诊断日志。默认 {@code false}。 */
	public final boolean assaultLogEnabled;

	private SiegeClusterBehaviorConfig(boolean healOnTargetLeaveZone, int squadSize, boolean assaultLogEnabled) {
		this.healOnTargetLeaveZone = healOnTargetLeaveZone;
		this.squadSize = Math.max(1, Math.min(32, squadSize));
		this.assaultLogEnabled = assaultLogEnabled;
	}

	public static SiegeClusterBehaviorConfig get() {
		return INSTANCE;
	}

	public static void setSquadSize(int squadSize) {
		int clamped = Math.max(1, Math.min(32, squadSize));
		INSTANCE = new SiegeClusterBehaviorConfig(INSTANCE.healOnTargetLeaveZone, clamped, INSTANCE.assaultLogEnabled);
		saveCurrent();
	}

	public static void setAssaultLogEnabled(boolean enabled) {
		INSTANCE = new SiegeClusterBehaviorConfig(INSTANCE.healOnTargetLeaveZone, INSTANCE.squadSize, enabled);
		saveCurrent();
	}

	private static void saveCurrent() {
		Path path = FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME);
		try {
			save(path, INSTANCE);
		} catch (IOException e) {
			FortressBesieged.LOGGER.warn("[siege behavior] failed to save {}: {}", path, e.toString());
		}
	}

	public static void load() {
		Path path = FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME);
		try {
			if (!Files.exists(path)) {
				INSTANCE = defaults();
				save(path, INSTANCE);
				FortressBesieged.LOGGER.info("[siege behavior] wrote default config {}", path);
				return;
			}
			try (BufferedReader reader = Files.newBufferedReader(path)) {
				JsonObject json = GSON.fromJson(reader, JsonObject.class);
				INSTANCE = json == null ? defaults() : fromJson(json);
			}
			FortressBesieged.LOGGER.info(
					"[siege behavior] loaded {} healOnTargetLeaveZone={} squadSize={} assaultLogEnabled={}",
					path,
					INSTANCE.healOnTargetLeaveZone,
					INSTANCE.squadSize,
					INSTANCE.assaultLogEnabled);
		} catch (Exception e) {
			INSTANCE = defaults();
			FortressBesieged.LOGGER.warn("[siege behavior] failed to load {}, using defaults: {}", path, e.toString());
		}
	}

	public static SiegeClusterBehaviorConfig defaults() {
		return new SiegeClusterBehaviorConfig(false, 1, false);
	}

	private static void save(Path path, SiegeClusterBehaviorConfig config) throws IOException {
		Files.createDirectories(path.getParent());
		try (BufferedWriter writer = Files.newBufferedWriter(path)) {
			GSON.toJson(config.toJson(), writer);
		}
	}

	private JsonObject toJson() {
		JsonObject json = new JsonObject();
		json.addProperty("healOnTargetLeaveZone", healOnTargetLeaveZone);
		json.addProperty("squadSize", squadSize);
		json.addProperty("assaultLogEnabled", assaultLogEnabled);
		json.addProperty("_comment",
				"healOnTargetLeaveZone: FREE 阶段目标离开中心 13x13 时是否将受影响单位回满血。默认 false。\n"
						+ "squadSize: 每个目标小队人数，范围 1-32；1 表示没有小队，怪物各自行动。默认 1。\n"
						+ "assaultLogEnabled: 是否写入围城 JSONL 诊断日志。默认 false。");
		return json;
	}

	private static SiegeClusterBehaviorConfig fromJson(JsonObject json) {
		boolean heal = json.has("healOnTargetLeaveZone")
				&& json.get("healOnTargetLeaveZone").isJsonPrimitive()
				&& json.get("healOnTargetLeaveZone").getAsBoolean();
		int squadSize = getInt(json, "squadSize", 1);
		boolean assaultLog = getBoolean(json, "assaultLogEnabled", false);
		return new SiegeClusterBehaviorConfig(heal, squadSize, assaultLog);
	}

	private static boolean getBoolean(JsonObject json, String key, boolean fallback) {
		if (!json.has(key) || !json.get(key).isJsonPrimitive()) {
			return fallback;
		}
		try {
			return json.get(key).getAsBoolean();
		} catch (UnsupportedOperationException | IllegalStateException e) {
			return fallback;
		}
	}

	private static int getInt(JsonObject json, String key, int fallback) {
		if (!json.has(key) || !json.get(key).isJsonPrimitive()) {
			return fallback;
		}
		try {
			return json.get(key).getAsInt();
		} catch (NumberFormatException e) {
			return fallback;
		}
	}
}

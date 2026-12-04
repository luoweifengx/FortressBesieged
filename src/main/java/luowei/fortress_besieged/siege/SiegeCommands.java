package luowei.fortress_besieged.siege;

import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.UUID;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.suggestion.SuggestionProvider;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.ChunkPos;

import luowei.fortress_besieged.siege.pbs.PbsTerritoryAdapter;
import luowei.fortress_besieged.siege.path.SiegeChunkConnectivityMap;
import luowei.fortress_besieged.siege.path.SiegeCostPathfinder;
import luowei.fortress_besieged.siege.structure.MedievalCastleBuilder;
import luowei.fortress_besieged.siege.path.SiegeConnectivityDebugExporter;
import luowei.fortress_besieged.siege.spawn.BloodMoon;
import luowei.fortress_besieged.siege.spawn.UndeadInvasion;
import luowei.fortress_besieged.siege.spawn.SiegeClusterConfig;
import luowei.fortress_besieged.siege.spawn.SiegeClusterSpawner;
import luowei.fortress_besieged.siege.spawn.SiegeClusterTemplate;
import luowei.fortress_besieged.siege.spawn.SiegeSpawnConfig;
import luowei.fortress_besieged.siege.spawn.SiegeSpawnMonitor;
import luowei.fortress_besieged.siege.spawn.SiegeSpawnSiteSelector;
import luowei.fortress_besieged.siege.spawn.SiegeTargetSampler;
import luowei.fortress_besieged.siege.spawn.SiegeTemplateSelector;
import luowei.player_block_status.lib.api.PlayerBlockStatusLib;

/**
 * Debug commands.
 *
 * <pre>
 * /siege surface                  — one undead_host on the surface near the executor, no chunk gate
 * /siege spawn [recipe]           — sample a proportion of poll targets, Bernoulli sites, spawn
 * /siege spawn entity &lt;uuid&gt; [recipe] — one org / solo-player UUID
 * /siege spawn self [recipe]      — executor player UUID
 * /siege sites [uuid]             — preview candidates + Bernoulli roll (E = n×p)
 * /siege poll                     — list siege target UUIDs
 * /siege recipes                  — list siege and wilderness templates (and legacy aliases)
 * /siege create [chunkRadius]     — legacy: absorb nearby natural monsters
 * /siege castle                   — place the blueprint courtyard castle in front of the player
 * /siege unprotect                 — lift new-player protection for the executor
 * /siege unprotect &lt;player&gt;      — online player
 * /siege unprotect entity &lt;uuid&gt; — player or org UUID (org → owner)
 * /siege bloodmoon                 — status
 * /siege bloodmoon start|stop      — start this duty window, or end now
 * /siege undead                    — nether undead-invasion status
 * /siege undead start|stop         — start at the player's nether chunk, or stop
 * /siege status
 * /siege connectivity [radius]     — debug: export nearest cluster's chunk connectivity map to a file
 * /siege connectivity reset        — clear the shared chunk connectivity map in this dimension
 * /siege debug names [on|off]      — debug: show each unit's current mode/target as a head label
 * /siege debug route [on|off]      — debug: show each unit's block waypoint and target chunk as a head label
 * /siege debug path [on|off]       — debug: show path algorithm and current BREAK/PLACE/WALK blocks
 * /siege debug chunkcost <fromX> <fromZ> <toX> <toZ> — query a directed chunk-edge cost
 * /siege debug pointcost <fromX> <fromY> <fromZ> <toX> <toY> <toZ> — calculate block-path cost
 * /siege disband
 * </pre>
 * {@code recipe} 可为模板 id，或旧配方 {@code default}/{@code light}/{@code heavy}
 *（default=按阶段抽取，light=路边野尸，heavy=一群亡灵）。
 */
public final class SiegeCommands {
	private static final SuggestionProvider<CommandSourceStack> RECIPE_SUGGESTIONS = (ctx, builder) ->
			SharedSuggestionProvider.suggest(SiegeTemplateSelector.suggestionIds(), builder);
	private static final int DEFAULT_CONNECTIVITY_RADIUS = 8;

	private SiegeCommands() {
	}

	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal("siege")
				.requires(source -> source.hasPermission(2))
				.then(Commands.literal("surface")
						.executes(ctx -> spawnSurface(ctx.getSource())))
				.then(spawnCommand())
				.then(Commands.literal("sites")
						.executes(ctx -> previewSites(ctx.getSource(), null))
						.then(Commands.argument("target", UuidArgument.uuid())
								.executes(ctx -> previewSites(
										ctx.getSource(),
										UuidArgument.getUuid(ctx, "target")))))
				.then(Commands.literal("poll")
						.executes(ctx -> listPoll(ctx.getSource())))
				.then(Commands.literal("recipes")
						.executes(ctx -> listRecipes(ctx.getSource())))
				.then(Commands.literal("create")
						.executes(ctx -> createFromNearby(ctx.getSource(), 1))
						.then(Commands.argument("chunkRadius", IntegerArgumentType.integer(0, 8))
								.executes(ctx -> createFromNearby(
										ctx.getSource(),
										IntegerArgumentType.getInteger(ctx, "chunkRadius")))))
				.then(Commands.literal("castle")
						.executes(ctx -> placeCastle(ctx.getSource())))
				.then(Commands.literal("unprotect")
						.executes(ctx -> unprotectSelf(ctx.getSource()))
						.then(Commands.literal("entity")
								.then(Commands.argument("target", UuidArgument.uuid())
										.executes(ctx -> unprotect(
												ctx.getSource(),
												UuidArgument.getUuid(ctx, "target")))))
						.then(Commands.argument("player", EntityArgument.player())
								.executes(ctx -> unprotect(
										ctx.getSource(),
										EntityArgument.getPlayer(ctx, "player").getUUID()))))
				.then(Commands.literal("bloodmoon")
						.executes(ctx -> bloodMoonStatus(ctx.getSource()))
						.then(Commands.literal("start")
								.executes(ctx -> bloodMoonStart(ctx.getSource())))
						.then(Commands.literal("stop")
								.executes(ctx -> bloodMoonStop(ctx.getSource())))
						.then(Commands.literal("status")
								.executes(ctx -> bloodMoonStatus(ctx.getSource()))))
				.then(Commands.literal("undead")
						.executes(ctx -> undeadStatus(ctx.getSource()))
						.then(Commands.literal("start")
								.executes(ctx -> undeadStart(ctx.getSource())))
						.then(Commands.literal("stop")
								.executes(ctx -> undeadStop(ctx.getSource())))
						.then(Commands.literal("status")
								.executes(ctx -> undeadStatus(ctx.getSource()))))
				.then(Commands.literal("status")
						.executes(ctx -> listStatus(ctx.getSource())))
				.then(Commands.literal("connectivity")
						.executes(ctx -> exportConnectivity(ctx.getSource(), DEFAULT_CONNECTIVITY_RADIUS))
						.then(Commands.literal("reset")
								.executes(ctx -> resetConnectivity(ctx.getSource())))
						.then(Commands.argument("radius", IntegerArgumentType.integer(1, 32))
								.executes(ctx -> exportConnectivity(
										ctx.getSource(),
										IntegerArgumentType.getInteger(ctx, "radius")))))
				.then(Commands.literal("squad")
						.executes(ctx -> squadStatus(ctx.getSource()))
						.then(Commands.literal("size")
								.executes(ctx -> squadStatus(ctx.getSource()))
								.then(Commands.argument("value", IntegerArgumentType.integer(1, 32))
										.executes(ctx -> setSquadSize(
												ctx.getSource(),
												IntegerArgumentType.getInteger(ctx, "value"))))))
				.then(Commands.literal("debug")
						.then(Commands.literal("assault-log")
								.executes(ctx -> assaultLogStatus(ctx.getSource()))
								.then(Commands.literal("on")
										.executes(ctx -> assaultLogSet(ctx.getSource(), true)))
								.then(Commands.literal("off")
										.executes(ctx -> assaultLogSet(ctx.getSource(), false))))
						.then(Commands.literal("names")
								.executes(ctx -> debugNamesStatus(ctx.getSource()))
								.then(Commands.literal("on").executes(ctx -> debugNamesSet(ctx.getSource(), true)))
								.then(Commands.literal("off").executes(ctx -> debugNamesSet(ctx.getSource(), false))))
						.then(Commands.literal("route")
								.executes(ctx -> debugRouteStatus(ctx.getSource()))
								.then(Commands.literal("on").executes(ctx -> debugRouteSet(ctx.getSource(), true)))
								.then(Commands.literal("off").executes(ctx -> debugRouteSet(ctx.getSource(), false))))
						.then(Commands.literal("path")
								.executes(ctx -> debugPathStatus(ctx.getSource()))
								.then(Commands.literal("on").executes(ctx -> debugPathSet(ctx.getSource(), true)))
								.then(Commands.literal("off").executes(ctx -> debugPathSet(ctx.getSource(), false))))
						.then(debugChunkCostCommand())
						.then(debugPointCostCommand())
				)
				.then(Commands.literal("disband")
						.executes(ctx -> disbandAll(ctx.getSource()))));
	}

	private static int placeCastle(CommandSourceStack source) {
		ServerPlayer player = source.getPlayer();
		if (player == null) {
			source.sendFailure(Component.literal("Player required"));
			return 0;
		}
		Direction facing = player.getDirection();
		BlockPos gate = player.blockPosition().relative(facing, 4);
		int placed = MedievalCastleBuilder.place(source.getLevel(), gate, facing);
		source.sendSuccess(() -> Component.literal(
				"Placed courtyard castle (" + placed + " blocks) facing " + facing.getName()), true);
		return placed;
	}

	private static int spawnSurface(CommandSourceStack source) {
		ServerPlayer player = source.getPlayer();
		if (player == null) {
			source.sendFailure(Component.literal("Player required"));
			return 0;
		}
		ServerLevel level = source.getLevel();
		int mobs = SiegeClusterSpawner.spawnSurfaceGroup(
				level,
				player.blockPosition(),
				new Random(level.random.nextLong()));
		if (mobs <= 0) {
			source.sendFailure(Component.literal("Surface group failed (peaceful, or no standable ground)"));
			return 0;
		}
		source.sendSuccess(() -> Component.literal("Spawned undead_host on the nearby surface (" + mobs + ")"), true);
		return mobs;
	}

	private static LiteralArgumentBuilder<CommandSourceStack> spawnCommand() {
		var command = Commands.literal("spawn")
				.executes(ctx -> spawnWave(ctx.getSource(), null));
		var recipe = Commands.argument("recipe", StringArgumentType.word())
				.suggests(RECIPE_SUGGESTIONS)
				.executes(ctx -> spawnWave(
						ctx.getSource(),
						StringArgumentType.getString(ctx, "recipe")));
		var self = Commands.literal("self")
				.executes(ctx -> spawnSelf(ctx.getSource(), null));
		var selfRecipe = Commands.argument("recipe", StringArgumentType.word())
				.suggests(RECIPE_SUGGESTIONS)
				.executes(ctx -> spawnSelf(
						ctx.getSource(),
						StringArgumentType.getString(ctx, "recipe")));
		self.then(selfRecipe);

		var entity = Commands.literal("entity");
		var target = Commands.argument("target", UuidArgument.uuid())
				.executes(ctx -> spawnFor(
						ctx.getSource(),
						UuidArgument.getUuid(ctx, "target"),
						null));
		var entityRecipe = Commands.argument("recipe", StringArgumentType.word())
				.suggests(RECIPE_SUGGESTIONS)
				.executes(ctx -> spawnFor(
						ctx.getSource(),
						UuidArgument.getUuid(ctx, "target"),
						StringArgumentType.getString(ctx, "recipe")));
		target.then(entityRecipe);
		entity.then(target);

		command.then(recipe).then(self).then(entity);
		return command;
	}

	/** Sample a proportional subset of the poll list (command waves only). */
	private static int spawnWave(CommandSourceStack source, String recipeId) {
		ServerLevel level = source.getLevel();
		Random random = new Random(level.random.nextLong());
		List<UUID> poll = PbsTerritoryAdapter.listSiegeTargets(source.getServer());
		List<UUID> targets = SiegeTargetSampler.sampleWaveTargets(source.getServer(), level, random);
		if (targets.isEmpty()) {
			if (poll.isEmpty()) {
				source.sendFailure(Component.literal("Siege target poll is empty (no orgs / solo players)"));
			} else {
				source.sendFailure(Component.literal(
						"No siegeable targets (all still in new-player protection, days<"
								+ SiegeSpawnConfig.NEW_PLAYER_PROTECTION_DAYS + ")"));
			}
			return 0;
		}
		source.sendSuccess(() -> Component.literal(
				"Wave sample " + targets.size() + "/" + poll.size()
						+ " (ratio=" + SiegeSpawnConfig.TARGET_SAMPLE_RATIO + ")"), false);
		int total = 0;
		for (UUID target : targets) {
			total += spawnFor(source, target, recipeId, random);
		}
		return total;
	}

	private static int spawnSelf(CommandSourceStack source, String recipeId) {
		ServerPlayer player = source.getPlayer();
		if (player == null) {
			source.sendFailure(Component.literal("Player required"));
			return 0;
		}
		return spawnFor(source, player.getUUID(), recipeId);
	}

	private static int spawnFor(CommandSourceStack source, UUID targetId, String recipeId) {
		ServerLevel level = source.getLevel();
		Random random = new Random(level.random.nextLong());
		return spawnFor(source, targetId, recipeId, random);
	}

	private static int spawnFor(CommandSourceStack source, UUID targetId, String recipeId, Random random) {
		SiegeSpawnMonitor.info(
				"picked player={} dim={} gameTime={} source=command recipe={}",
				SiegeSpawnMonitor.target(source.getServer(), targetId),
				SiegeSpawnMonitor.dim(source.getLevel()),
				source.getLevel().getGameTime(),
				recipeId);
		SiegeClusterSpawner.SpawnResult result;
		try {
			result = SiegeClusterSpawner.spawnById(source.getLevel(), targetId, recipeId, random);
		} catch (IllegalArgumentException e) {
			source.sendFailure(Component.literal(e.getMessage()));
			return 0;
		}
		reportSpawn(source, result);
		return result.clusters().size();
	}

	private static void reportSpawn(CommandSourceStack source, SiegeClusterSpawner.SpawnResult result) {
		SiegeSpawnSiteSelector.SiteSelection sites = result.sites();
		source.sendSuccess(() -> Component.literal(result.message()
				+ " target=" + sites.targetId()
				+ " center=" + formatChunk(sites.territoryCenter())
				+ " candidates=" + sites.nearestHostileBorders().size()
				+ " E≈" + String.format("%.2f", sites.expectedSites())
				+ " chosen=" + sites.chosenSites().size()
				+ " (p=" + SiegeSpawnConfig.SITE_ACCEPT_PROBABILITY + ")"), true);
		for (ChunkPos site : sites.chosenSites()) {
			source.sendSuccess(() -> Component.literal("  site " + formatChunk(site)
					+ " ~" + blockCenterHint(site)), false);
		}
		for (SiegeCluster cluster : result.clusters()) {
			source.sendSuccess(() -> Component.literal("  cluster " + cluster.getId()
					+ " " + cluster.describeTemplate()
					+ " state=" + cluster.getState()
					+ " anchor=" + formatChunk(cluster.getAnchorChunk())
					+ " target=" + formatChunk(cluster.getTargetChunk())), false);
		}
	}

	private static int previewSites(CommandSourceStack source, UUID targetOrNull) {
		UUID target = targetOrNull;
		if (target == null) {
			ServerPlayer player = source.getPlayer();
			if (player == null) {
				source.sendFailure(Component.literal("Provide target UUID or run as player"));
				return 0;
			}
			target = player.getUUID();
		}
		ServerLevel level = source.getLevel();
		SiegeSpawnSiteSelector.SiteSelection sites = SiegeSpawnSiteSelector.select(
				level, target, new Random(level.random.nextLong()));
		if (sites.territoryCenter() == null) {
			source.sendFailure(Component.literal("No territory for " + target));
			return 0;
		}
		UUID finalTarget = target;
		List<ChunkPos> owned = PbsTerritoryAdapter.getOwnedChunks(level, finalTarget);
		source.sendSuccess(() -> Component.literal("target=" + finalTarget
				+ " center=" + formatChunk(sites.territoryCenter())
				+ " nearestHB=" + sites.nearestHostileBorders().size()
				+ " p=" + SiegeSpawnConfig.SITE_ACCEPT_PROBABILITY
				+ " E≈" + String.format("%.2f", sites.expectedSites())
				+ " wouldChoose=" + sites.chosenSites().size()
				+ " (Bernoulli, may be 0)"), false);
		for (ChunkPos c : sites.nearestHostileBorders()) {
			ChunkPos nearestOwned = PbsTerritoryAdapter.findNearestOwnedChunk(owned, c);
			source.sendSuccess(() -> Component.literal("  candidate " + formatChunk(c)
					+ " → nearestOwned=" + formatChunk(nearestOwned)), false);
		}
		for (ChunkPos c : sites.chosenSites()) {
			source.sendSuccess(() -> Component.literal("  chosen " + formatChunk(c)
					+ " ~" + blockCenterHint(c)), false);
		}
		return sites.chosenSites().size();
	}

	private static int listPoll(CommandSourceStack source) {
		var server = source.getServer();
		List<UUID> targets = PbsTerritoryAdapter.listSiegeTargets(server);
		int eligibleCount = 0;
		for (UUID id : targets) {
			if (SiegePlayerProtection.isTimeToBesiege(server, id)) {
				eligibleCount++;
			}
		}
		int eligible = eligibleCount;
		int sample = SiegeTargetSampler.sampleCount(eligible);
		source.sendSuccess(
				() -> Component.literal("EntityPollList order (" + targets.size() + ") [solo player | organization]"
						+ " siegeable=" + eligible
						+ " waveSample≈" + sample
						+ " (ratio=" + SiegeSpawnConfig.TARGET_SAMPLE_RATIO
						+ ", protection=" + SiegeSpawnConfig.NEW_PLAYER_PROTECTION_DAYS + "d):"),
				false);
		int i = 0;
		for (UUID id : targets) {
			int index = i++;
			String kind = describePollEntry(server, id);
			source.sendSuccess(() -> Component.literal("  [" + index + "] " + id + " " + kind), false);
		}
		return targets.size();
	}

	private static String describePollEntry(MinecraftServer server, UUID id) {
		boolean ready = SiegePlayerProtection.isTimeToBesiege(server, id);
		int days = SiegePlayerProtection.daysInGame(server, id);
		String protection = ready
				? "siegeable days=" + days
				: "protected days=" + days + "/" + SiegeSpawnConfig.NEW_PLAYER_PROTECTION_DAYS;
		var org = PlayerBlockStatusLib.queryOrganization(server, id);
		if (org.isPresent()) {
			return "(org name=" + org.get().name() + " owner=" + org.get().owner() + " " + protection + ")";
		}
		var memberOf = PlayerBlockStatusLib.queryPlayerOrganization(server, id);
		if (memberOf.isPresent()) {
			return "(player in org " + memberOf.get() + " — unexpected in poll, " + protection + ")";
		}
		return "(solo player, " + protection + ")";
	}

	private static int listRecipes(CommandSourceStack source) {
		source.sendSuccess(() -> Component.literal("Aliases: default=stage roll, light=undead_roadkill, heavy=undead_host"), false);
		source.sendSuccess(() -> Component.literal("Siege (" + SiegeClusterConfig.FILE_NAME + "):"), false);
		int n = listTemplates(source, SiegeClusterConfig.siege());
		source.sendSuccess(() -> Component.literal("Wilderness (" + SiegeClusterConfig.FILE_NAME_WILDERNESS + "):"), false);
		n += listTemplates(source, SiegeClusterConfig.wilderness());
		return n;
	}

	private static int listTemplates(CommandSourceStack source, SiegeClusterConfig config) {
		int n = 0;
		for (SiegeClusterTemplate template : config.templates()) {
			n++;
			SiegeClusterTemplate row = template;
			source.sendSuccess(() -> Component.literal(
					"  " + row.id() + " " + row.name()
							+ " race=" + row.race()
							+ " tier=" + row.tier()
							+ " count=" + row.count().min() + "-" + row.count().max()
							+ " species=" + row.species().size()), false);
		}
		return n;
	}

	private static int bloodMoonStatus(CommandSourceStack source) {
		source.sendSuccess(() -> Component.literal(BloodMoon.describe(source.getServer())), false);
		return BloodMoon.isActive(source.getServer()) ? 1 : 0;
	}

	private static int bloodMoonStart(CommandSourceStack source) {
		boolean started = BloodMoon.start(source.getServer());
		source.sendSuccess(() -> Component.literal(
				started ? "Blood moon started" : "Blood moon already active"), true);
		return 1;
	}

	private static int bloodMoonStop(CommandSourceStack source) {
		boolean stopped = BloodMoon.stop(source.getServer());
		source.sendSuccess(() -> Component.literal(
				stopped ? "Blood moon stopped" : "Blood moon already inactive"), true);
		return 1;
	}

	private static int undeadStatus(CommandSourceStack source) {
		source.sendSuccess(() -> Component.literal(UndeadInvasion.describe(source.getServer())), false);
		return UndeadInvasion.isActive(source.getServer()) ? 1 : 0;
	}

	private static int undeadStart(CommandSourceStack source) {
		ServerPlayer player = source.getPlayer();
		if (player == null) {
			source.sendFailure(Component.literal("Player required"));
			return 0;
		}
		UndeadInvasion.StartResult result = UndeadInvasion.start(player);
		if (!result.started()) {
			source.sendFailure(Component.literal(result.message()));
			return 0;
		}
		source.sendSuccess(() -> Component.literal(result.message()), true);
		return 1;
	}

	private static int undeadStop(CommandSourceStack source) {
		boolean stopped = UndeadInvasion.stop(source.getServer());
		source.sendSuccess(() -> Component.literal(
				stopped ? "Undead invasion stopped" : "Undead invasion already inactive"), true);
		return 1;
	}

	private static int listStatus(CommandSourceStack source) {
		source.sendSuccess(() -> Component.literal(BloodMoon.describe(source.getServer())), false);
		int count = SiegeClusterManager.clusterCount();
		source.sendSuccess(() -> Component.literal("Active siege clusters: " + count), false);
		for (SiegeCluster cluster : SiegeClusterManager.clusters()) {
			if (cluster.getLevel() != source.getLevel()) {
				continue;
			}
			source.sendSuccess(() -> Component.literal("  " + cluster.getId()
					+ " " + cluster.describeTemplate()
					+ " state=" + cluster.getState()
					+ " m=" + cluster.getLivingCount()
					+ " anchor=" + formatChunk(cluster.getAnchorChunk())
					+ " target=" + formatChunk(cluster.getTargetChunk())), false);
		}
		return count;
	}

	private static int createFromNearby(CommandSourceStack source, int radius) {
		ServerPlayer player = source.getPlayer();
		if (player == null) {
			source.sendFailure(Component.literal("Player required"));
			return 0;
		}
		ServerLevel level = player.serverLevel();
		ChunkPos anchor = player.chunkPosition();
		SiegeCluster cluster = SiegeClusterManager.createClusterFromNearbyMonsters(level, anchor, radius);
		if (cluster == null) {
			source.sendFailure(Component.literal("No eligible monsters nearby (or already in a cluster)"));
			return 0;
		}
		source.sendSuccess(
				() -> Component.literal("Created siege cluster " + cluster.getId()
						+ " state=" + cluster.getState()
						+ " anchor=" + formatChunk(anchor)
						+ " (legacy: collected nearby monsters)"),
				true);
		return 1;
	}

	private static int unprotectSelf(CommandSourceStack source) {
		ServerPlayer player = source.getPlayer();
		if (player == null) {
			source.sendFailure(Component.literal("Player required (or use /siege unprotect entity <uuid>)"));
			return 0;
		}
		return unprotect(source, player.getUUID());
	}

	private static int unprotect(CommandSourceStack source, UUID targetId) {
		MinecraftServer server = source.getServer();
		UUID playerId = SiegePlayerProtection.liftProtection(server, targetId);
		if (playerId == null) {
			source.sendFailure(Component.literal("No player id for " + targetId));
			return 0;
		}
		int days = SiegePlayerProtection.daysInGame(server, playerId);
		source.sendSuccess(() -> Component.literal(
				"Lifted siege protection for " + SiegeSpawnMonitor.target(server, playerId)
						+ " daysInGame=" + days
						+ " isTimeToBesiege=true"),
				true);
		return 1;
	}

	private static int disbandAll(CommandSourceStack source) {
		int before = SiegeClusterManager.clusterCount();
		SiegeClusterManager.clearLevel(source.getLevel());
		source.sendSuccess(() -> Component.literal("Cleared clusters in this dimension (was " + before + ")"), true);
		return before;
	}

	private static int resetConnectivity(CommandSourceStack source) {
		int clearedEdges = SiegeClusterManager.resetConnectivity(source.getLevel());
		source.sendSuccess(
			() -> Component.literal(
					"Reset chunk connectivity map in this dimension (cleared " + clearedEdges + " edges)"),
			true);
		return 1;
	}

	/** Debug：把离玩家最近的活跃集群的区块连通性地图导出到存档目录下的文本文件。 */
	private static int squadStatus(CommandSourceStack source) {
		int squdSize = SiegeClusterBehaviorConfig.get().squadSize;
		source.sendSuccess(() -> Component.literal("Siege squad size: " + squdSize + " (1 = no squads)"), false);
		return squdSize;
	}

	private static int setSquadSize(CommandSourceStack source, int value) {
		if (value < 1 || value > 32) {
			source.sendFailure(Component.literal("squad size must be in [1, 32]"));
			return 0;
		}
		SiegeClusterBehaviorConfig.setSquadSize(value);
		for (SiegeCluster cluster : SiegeClusterManager.clusters()) {
			cluster.reassignSquadsFromConfig();
		}
		source.sendSuccess(() -> Component.literal("Siege squad size set to " + value + " and saved."), true);
		return 1;
	}

	private static int exportConnectivity(CommandSourceStack source, int radius) {
		ServerPlayer player = source.getPlayer();
		if (player == null) {
			source.sendFailure(Component.literal("Player required"));
			return 0;
		}
		ServerLevel level = source.getLevel();
		ChunkPos center = player.chunkPosition();
		SiegeCluster nearest = nearestCluster(level, center);
		if (nearest == null) {
			source.sendFailure(Component.literal("No active siege cluster in this dimension"));
			return 0;
		}
		SiegeCluster cluster = nearest;
		var export = SiegeConnectivityDebugExporter.export(source.getServer(), level, cluster, center, radius);
		if (export == null) {
			source.sendFailure(Component.literal("Failed to write connectivity map (see server log)"));
			return 0;
		}
		source.sendSuccess(() -> Component.literal(
				"Connectivity map for cluster " + cluster.getId()
						+ " center=" + formatChunk(center)
						+ " radius=" + radius
						+ " text=" + export.textFile()
						+ " image=" + export.imageFile()), true);
		return 1;
	}

	private static String formatChunk(ChunkPos chunk) {
		return chunk == null ? "null" : (chunk.x + "," + chunk.z);
	}

	private static int debugNamesStatus(CommandSourceStack source) {
		boolean on = SiegeDebugOverlay.isEnabled();
		source.sendSuccess(() -> Component.literal("Siege debug names: " + (on ? "ON" : "OFF")), false);
		return on ? 1 : 0;
	}

	private static int assaultLogStatus(CommandSourceStack source) {
		boolean enabled = SiegeClusterBehaviorConfig.get().assaultLogEnabled;
		source.sendSuccess(() -> Component.literal(
				"Siege assault JSONL log: " + (enabled ? "ON" : "OFF")), false);
		return enabled ? 1 : 0;
	}

	private static int assaultLogSet(CommandSourceStack source, boolean enabled) {
		SiegeClusterBehaviorConfig.setAssaultLogEnabled(enabled);
		for (SiegeCluster cluster : SiegeClusterManager.clusters()) {
			cluster.applyAssaultLogSetting(enabled);
		}
		source.sendSuccess(() -> Component.literal(
				"Siege assault JSONL log: " + (enabled ? "ON" : "OFF") + " (saved)"), true);
		return 1;
	}

	private static int debugNamesSet(CommandSourceStack source, boolean enabled) {
		SiegeDebugOverlay.setEnabled(enabled);
		source.sendSuccess(() -> Component.literal("Siege debug names: " + (enabled ? "ON" : "OFF")), true);
		return 1;
	}

	private static int debugRouteStatus(CommandSourceStack source) {
		boolean enabled = SiegeDebugOverlay.isRouteEnabled();
		source.sendSuccess(() -> Component.literal("Siege debug route: " + (enabled ? "ON" : "OFF")), false);
		return enabled ? 1 : 0;
	}

	private static int debugRouteSet(CommandSourceStack source, boolean enabled) {
		SiegeDebugOverlay.setRouteEnabled(enabled);
		source.sendSuccess(() -> Component.literal("Siege debug route: " + (enabled ? "ON" : "OFF")), true);
		return 1;
	}

	private static int debugPathStatus(CommandSourceStack source) {
		boolean enabled = SiegeDebugOverlay.isPathEnabled();
		source.sendSuccess(() -> Component.literal("Siege debug path: " + (enabled ? "ON" : "OFF")), false);
		return enabled ? 1 : 0;
	}

	private static int debugPathSet(CommandSourceStack source, boolean enabled) {
		SiegeDebugOverlay.setPathEnabled(enabled);
		source.sendSuccess(() -> Component.literal("Siege debug path: " + (enabled ? "ON" : "OFF")), true);
		return 1;
	}

	private static LiteralArgumentBuilder<CommandSourceStack> debugChunkCostCommand() {
		var command = Commands.literal("chunkcost");
		var fromX = Commands.argument("fromX", IntegerArgumentType.integer());
		var fromZ = Commands.argument("fromZ", IntegerArgumentType.integer());
		var toX = Commands.argument("toX", IntegerArgumentType.integer());
		var toZ = Commands.argument("toZ", IntegerArgumentType.integer());
		toZ.executes(ctx -> debugChunkCost(
				ctx.getSource(),
				IntegerArgumentType.getInteger(ctx, "fromX"),
				IntegerArgumentType.getInteger(ctx, "fromZ"),
				IntegerArgumentType.getInteger(ctx, "toX"),
				IntegerArgumentType.getInteger(ctx, "toZ")));
		toX.then(toZ);
		fromZ.then(toX);
		fromX.then(fromZ);
		return command.then(fromX);
	}

	private static LiteralArgumentBuilder<CommandSourceStack> debugPointCostCommand() {
		var command = Commands.literal("pointcost");
		var fromX = Commands.argument("fromX", IntegerArgumentType.integer());
		var fromY = Commands.argument("fromY", IntegerArgumentType.integer());
		var fromZ = Commands.argument("fromZ", IntegerArgumentType.integer());
		var toX = Commands.argument("toX", IntegerArgumentType.integer());
		var toY = Commands.argument("toY", IntegerArgumentType.integer());
		var toZ = Commands.argument("toZ", IntegerArgumentType.integer());
		toZ.executes(ctx -> debugPointCost(
				ctx.getSource(),
				IntegerArgumentType.getInteger(ctx, "fromX"),
				IntegerArgumentType.getInteger(ctx, "fromY"),
				IntegerArgumentType.getInteger(ctx, "fromZ"),
				IntegerArgumentType.getInteger(ctx, "toX"),
				IntegerArgumentType.getInteger(ctx, "toY"),
				IntegerArgumentType.getInteger(ctx, "toZ")));
		toY.then(toZ);
		toX.then(toY);
		fromZ.then(toX);
		fromY.then(fromZ);
		fromX.then(fromY);
		return command.then(fromX);
	}

	private static int debugChunkCost(
			CommandSourceStack source,
			int fromX,
			int fromZ,
			int toX,
			int toZ
	) {
		ServerPlayer player = source.getPlayer();
		if (player == null) {
			source.sendFailure(Component.literal("Player required"));
			return 0;
		}
		ServerLevel level = source.getLevel();
		ChunkPos from = new ChunkPos(fromX, fromZ);
		ChunkPos to = new ChunkPos(toX, toZ);
		ChunkPos observer = player.chunkPosition();
		SiegeCluster nearest = nearestCluster(level, observer);
		if (nearest == null) {
			source.sendFailure(Component.literal("No active siege cluster in this dimension"));
			return 0;
		}
		SiegeChunkConnectivityMap.DebugEdge edge = nearest.getChunkConnectivity()
				.captureDebugView(level.getGameTime(), 12000)
				.getDebugEdge(from, to);
		if (edge.status() == SiegeChunkConnectivityMap.DebugStatus.NON_ADJACENT) {
			source.sendFailure(Component.literal("Chunks must be adjacent: " + formatChunk(from) + " -> " + formatChunk(to)));
			return 0;
		}
		source.sendSuccess(() -> Component.literal(
				"Chunk edge " + formatChunk(from) + " -> " + formatChunk(to)
						+ " status=" + edge.status()
						+ " score=" + edge.score()
						+ " measuredCost=" + formatDebugDouble(edge.measuredCost())
						+ " age=" + Math.max(0L, level.getGameTime() - edge.updatedAt())
						+ " cluster=" + nearest.getId()), false);
		return 1;
	}

	private static int debugPointCost(
			CommandSourceStack source,
			int fromX,
			int fromY,
			int fromZ,
			int toX,
			int toY,
			int toZ
	) {
		ServerLevel level = source.getLevel();
		BlockPos from = new BlockPos(fromX, fromY, fromZ);
		BlockPos to = new BlockPos(toX, toY, toZ);
		SiegeCostPathfinder.Result result = SiegeCostPathfinder.findBetween(level, from, to);
		if (result == null) {
			source.sendFailure(Component.literal("No block path from " + from.toShortString()
					+ " to " + to.toShortString()));
			return 0;
		}
		source.sendSuccess(() -> Component.literal(
				"Point path " + from.toShortString() + " -> " + to.toShortString()
						+ " cost=" + result.cost
						+ " mode=" + result.mode
						+ " expanded=" + result.expanded
						+ " actions=" + result.actions.size()), false);
		return 1;
	}

	private static SiegeCluster nearestCluster(ServerLevel level, ChunkPos center) {
		SiegeCluster nearest = null;
		int nearestDist = Integer.MAX_VALUE;
		for (SiegeCluster candidate : SiegeClusterManager.clusters()) {
			if (candidate.getLevel() != level) {
				continue;
			}
			int dist = SiegeCluster.chebyshevChunkDistance(center, candidate.getChaseCenter());
			if (dist < nearestDist) {
				nearestDist = dist;
				nearest = candidate;
			}
		}
		return nearest;
	}

	private static String formatDebugDouble(double value) {
		return Double.isFinite(value) ? String.format(Locale.ROOT, "%.2f", value) : "?";
	}

	private static String blockCenterHint(ChunkPos chunk) {
		if (chunk == null) {
			return "null";
		}
		return ((chunk.x << 4) + 8) + ",?," + ((chunk.z << 4) + 8);
	}
}

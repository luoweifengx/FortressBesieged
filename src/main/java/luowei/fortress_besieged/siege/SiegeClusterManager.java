package luowei.fortress_besieged.siege;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.EnchantmentTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.EnchantmentInstance;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;

import luowei.fortress_besieged.FortressBesieged;
import luowei.fortress_besieged.siege.SiegeClusterSavedData.ClusterSnapshot;
import luowei.fortress_besieged.siege.goal.SiegeAiHelper;
import luowei.fortress_besieged.siege.path.SiegeChunkConnectivityMap;
import luowei.fortress_besieged.siege.spawn.SiegeClusterConfig;
import luowei.fortress_besieged.siege.spawn.SiegeClusterTemplate;
import luowei.fortress_besieged.siege.spawn.SiegeClusterTemplate.LootSpec;
import luowei.fortress_besieged.siege.spawn.WildernessPackTracker;
import luowei.fortress_besieged.siege.targeting.SiegeTargeting;

/**
 * 集群管理器：创建、tick、受击路由、维度存档读写。
 */
public final class SiegeClusterManager {
	private static final double DAMAGE_AGGRO_RADIUS = 8.0D;
	private static final double DAMAGE_AGGRO_RADIUS_SQ = DAMAGE_AGGRO_RADIUS * DAMAGE_AGGRO_RADIUS;
	public static final double PLAYER_AGGRO_MAX_DISTANCE = 48.0D;
	private static final double PLAYER_AGGRO_MAX_DISTANCE_SQ = PLAYER_AGGRO_MAX_DISTANCE * PLAYER_AGGRO_MAX_DISTANCE;
	private static final long PLAYER_AGGRO_TIMEOUT_TICKS = 20L * 10L;
	private static final Map<UUID, SiegeCluster> CLUSTERS = new HashMap<>();
	private static final Map<UUID, UUID> MOB_TO_CLUSTER = new HashMap<>();
	private static final Map<UUID, PlayerAggro> PLAYER_AGGRO = new HashMap<>();
	private static final Map<ResourceKey<Level>, Set<UUID>> PENDING_DISCARD = new HashMap<>();
	private static final Map<ResourceKey<Level>, SiegeChunkConnectivityMap> SHARED_CONNECTIVITY = new HashMap<>();
	private static final Set<ResourceKey<Level>> LOADED_LEVELS = new HashSet<>();

	private record PlayerAggro(UUID playerId, ResourceKey<Level> dimension, long lastAttackTick) {
	}

	private SiegeClusterManager() {
	}

	/**
	 * 用给定怪物列表在指定锚点区块创建集群（起始 ASSEMBLE）。
	 *
	 * @return 新建集群，若 mobs 为空则返回 null
	 */
	public static SiegeCluster createCluster(ServerLevel level, ChunkPos anchorChunk, List<Mob> mobs) {
		ensureLoaded(level);
		List<Mob> eligible = new ArrayList<>();
		for (Mob mob : mobs) {
			if (mob == null || !mob.isAlive() || MOB_TO_CLUSTER.containsKey(mob.getUUID())) {
				continue;
			}
			eligible.add(mob);
		}
		if (eligible.isEmpty()) {
			return null;
		}
		SiegeCluster cluster = new SiegeCluster(level, anchorChunk, eligible, sharedConnectivity(level));
		CLUSTERS.put(cluster.getId(), cluster);
		syncSave(level);
		return cluster;
	}

	/**
	 * 收集锚点区块内（可选半径）的敌对怪物并创建测试集群。
	 */
	public static SiegeCluster createClusterFromNearbyMonsters(ServerLevel level, ChunkPos anchorChunk, int chunkRadius) {
		int minX = (anchorChunk.x - chunkRadius) << 4;
		int maxX = ((anchorChunk.x + chunkRadius) << 4) + 16;
		int minZ = (anchorChunk.z - chunkRadius) << 4;
		int maxZ = ((anchorChunk.z + chunkRadius) << 4) + 16;
		AABB box = new AABB(minX, level.getMinY(), minZ, maxX, level.getMaxY() + 1, maxZ);
		List<Mob> mobs = level.getEntitiesOfClass(Mob.class, box, mob ->
				mob.isAlive()
						&& mob.getType().getCategory() == net.minecraft.world.entity.MobCategory.MONSTER
						&& !MOB_TO_CLUSTER.containsKey(mob.getUUID()));
		return createCluster(level, anchorChunk, mobs);
	}

	public static void bindMob(Mob mob, SiegeCluster cluster) {
		MOB_TO_CLUSTER.put(mob.getUUID(), cluster.getId());
	}

	public static void unbindMob(Mob mob) {
		if (mob != null) {
			MOB_TO_CLUSTER.remove(mob.getUUID());
		}
	}

	public static void unbindMobId(UUID mobId) {
		MOB_TO_CLUSTER.remove(mobId);
	}

	public static void clearPlayerAggro(Mob mob) {
		if (mob != null) {
			PLAYER_AGGRO.remove(mob.getUUID());
		}
	}

	public static SiegeCluster getClusterForMob(Mob mob) {
		UUID clusterId = MOB_TO_CLUSTER.get(mob.getUUID());
		return clusterId == null ? null : CLUSTERS.get(clusterId);
	}

	public static void onMobDamaged(Mob mob, Entity attacker) {
		if (mob == null || !(attacker instanceof LivingEntity living)
				|| !living.isAlive() || living.level() != mob.level()
				|| !(mob.level() instanceof ServerLevel level)
				|| !SiegeTargeting.isValidAttackTarget(living)) {
			return;
		}
		if (!(living instanceof Player player)) {
			if (!SiegeAiHelper.prefersConstruction(mob)) {
				return;
			}
			SiegeCluster cluster = getClusterForMob(mob);
			SiegeUnitRecord candidateRecord = cluster == null ? null : cluster.getUnit(mob);
			if (cluster == null || candidateRecord == null
					|| candidateRecord.isChaseTargetSuppressed(living.getUUID(), level.getGameTime())) {
				return;
			}
			cluster.onMobDamaged(mob, living);
			candidateRecord.beginLockedAggro(living);
			candidateRecord.armGuideRetaliation(living);
			mob.setTarget(living);
			return;
		}
		AABB searchBox = mob.getBoundingBox().inflate(DAMAGE_AGGRO_RADIUS);
		List<Mob> nearbyMonsters = level.getEntitiesOfClass(
				Mob.class,
				searchBox,
				candidate -> candidate.isAlive()
						&& candidate.getType().getCategory() == MobCategory.MONSTER
						&& candidate.distanceToSqr(mob) <= DAMAGE_AGGRO_RADIUS_SQ);
		for (Mob candidate : nearbyMonsters) {
			SiegeCluster cluster = getClusterForMob(candidate);
			SiegeUnitRecord candidateRecord = cluster == null ? null : cluster.getUnit(candidate);
			if (candidate == mob
					&& SiegeAiHelper.prefersConstruction(candidate)
					&& candidateRecord != null
					&& candidateRecord.isChaseTargetSuppressed(player.getUUID(), level.getGameTime())) {
				clearPlayerAggro(candidate);
				continue;
			}
			rememberPlayerAggro(candidate, player, level.getGameTime());
			if (cluster != null) {
				cluster.onMobDamaged(candidate, player);
				if (candidateRecord != null) {
					candidateRecord.beginLockedAggro(player);
					if (candidate == mob && SiegeAiHelper.prefersConstruction(candidate)) {
						candidateRecord.armGuideRetaliation(player);
					}
					candidate.setTarget(player);
				}
			} else {
				WildernessPackTracker.onMobDamaged(candidate, player);
				candidate.setTarget(player);
			}
		}
	}

	/** Marks a successful player attack so the ten-second no-attack timer is refreshed. */
	public static void onMobAttack(Mob mob, Entity target) {
		if (mob == null || !(target instanceof Player player) || !player.isAlive()
				|| player.level() != mob.level() || !(mob.level() instanceof ServerLevel level)) {
			return;
		}
		PlayerAggro aggro = PLAYER_AGGRO.get(mob.getUUID());
		if (aggro == null || !aggro.playerId().equals(player.getUUID())) {
			return;
		}
		PLAYER_AGGRO.put(
				mob.getUUID(),
				new PlayerAggro(player.getUUID(), level.dimension(), level.getGameTime()));
	}

	private static void rememberPlayerAggro(Mob mob, Player player, long gameTime) {
		PLAYER_AGGRO.put(
				mob.getUUID(),
				new PlayerAggro(player.getUUID(), player.level().dimension(), gameTime));
	}

	private static void expirePlayerAggro(ServerLevel level) {
		long gameTime = level.getGameTime();
		Iterator<Map.Entry<UUID, PlayerAggro>> it = PLAYER_AGGRO.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<UUID, PlayerAggro> entry = it.next();
			PlayerAggro aggro = entry.getValue();
			if (aggro.dimension() != level.dimension()) {
				continue;
			}
			Mob mob = level.getEntity(entry.getKey()) instanceof Mob loaded ? loaded : null;
			if (mob == null || !mob.isAlive()) {
				it.remove();
				continue;
			}
			Player player = level.getPlayerByUUID(aggro.playerId());
			boolean tooFar = player == null
					|| mob.distanceToSqr(player) > PLAYER_AGGRO_MAX_DISTANCE_SQ;
			boolean inactive = gameTime - aggro.lastAttackTick() >= PLAYER_AGGRO_TIMEOUT_TICKS;
			if (!tooFar && !inactive) {
				continue;
			}
			SiegeCluster cluster = getClusterForMob(mob);
			if (cluster != null) {
				cluster.onPlayerAggroExpired(mob);
			}
			WildernessPackTracker.clearForcedTarget(mob.getUUID());
			mob.setTarget(null);
			it.remove();
			FortressBesieged.LOGGER.debug(
					"[siege target] player aggro expired mob={} player={} reason={}",
					mob.getUUID(),
					aggro.playerId(),
					tooFar ? "TOO_FAR" : "NO_ATTACK");
		}
	}

	public static void onMobLoaded(Mob mob) {
		if (mob == null) {
			return;
		}
		if (mob.level() instanceof ServerLevel serverLevel && consumePendingDiscard(serverLevel, mob.getUUID())) {
			discardLeftoverMob(mob);
			syncSave(serverLevel);
			return;
		}
		UUID clusterId = MOB_TO_CLUSTER.get(mob.getUUID());
		SiegeCluster cluster = clusterId == null ? null : CLUSTERS.get(clusterId);
		if (cluster == null) {
			for (SiegeCluster candidate : CLUSTERS.values()) {
				if (candidate.getLevel() == mob.level() && candidate.getUnit(mob.getUUID()) != null) {
					cluster = candidate;
					break;
				}
			}
		}
		if (cluster != null) {
			cluster.onUnitEntityLoaded(mob);
		}
	}

	/** 解散时单位未加载：记下 UUID，区块再进世界时 discard。 */
	public static void markPendingDiscard(ServerLevel level, UUID mobId) {
		if (level == null || mobId == null) {
			return;
		}
		PENDING_DISCARD.computeIfAbsent(level.dimension(), key -> new HashSet<>()).add(mobId);
	}

	private static boolean consumePendingDiscard(ServerLevel level, UUID mobId) {
		if (level == null || mobId == null) {
			return false;
		}
		Set<UUID> pending = PENDING_DISCARD.get(level.dimension());
		if (pending == null || !pending.remove(mobId)) {
			return false;
		}
		if (pending.isEmpty()) {
			PENDING_DISCARD.remove(level.dimension());
		}
		return true;
	}

	private static void discardLeftoverMob(Mob mob) {
		if (mob == null) {
			return;
		}
		SiegeAiHelper.clearGlowing(mob);
		SiegeAiHelper.discardVanillaBackup(mob.getUUID());
		unbindMob(mob);
		if (!mob.isRemoved()) {
			mob.discard();
		}
	}

	public static void onMobDeath(Mob mob) {
		if (mob == null) {
			return;
		}
		SiegeCluster cluster = getClusterForMob(mob);
		if (cluster == null) {
			return;
		}
		dropClusterLoot(mob, cluster);
		cluster.removeDeadUnit(mob.getUUID());
		syncSave(cluster.getLevel());
	}

	private static void dropClusterLoot(Mob mob, SiegeCluster cluster) {
		String templateId = cluster.getTemplateId();
		if (templateId == null || templateId.isBlank()) {
			return;
		}
		SiegeClusterTemplate template = SiegeClusterConfig.siege().getTemplate(templateId).orElse(null);
		if (template == null) {
			return;
		}
		LootSpec loot = template.loot();
		if (loot == null || !loot.enabled()) {
			return;
		}
		if (!(mob.level() instanceof ServerLevel level)) {
			return;
		}
		dropRolledItem(mob, level, loot);
		dropEnchantedBooks(mob, level, loot);
	}

	/** 数量与绿宝石相同，出现概率为绿宝石的 1/20，单独再掷一次。 */
	private static void dropEnchantedBooks(Mob mob, ServerLevel level, LootSpec loot) {
		int count = rollLootCount(mob, loot, loot.chance() / 20.0D);
		if (count <= 0) {
			return;
		}
		RandomSource random = RandomSource.create(mob.getRandom().nextLong());
		for (int i = 0; i < count; i++) {
			ItemStack book = rollEnchantedBook(level, random);
			if (!book.isEmpty()) {
				mob.spawnAtLocation(level, book);
			}
		}
	}

	/** 原版附魔台：书架 0–15、三个槽位都均匀随机，再从附魔台附魔表里抽。 */
	private static ItemStack rollEnchantedBook(ServerLevel level, RandomSource random) {
		ItemStack input = new ItemStack(Items.BOOK);
		int bookshelves = random.nextInt(16);
		int slot = random.nextInt(3);
		int cost = EnchantmentHelper.getEnchantmentCost(random, slot, bookshelves, input);
		if (cost <= 0) {
			return ItemStack.EMPTY;
		}
		Stream<Holder<Enchantment>> pool = level.registryAccess()
				.lookupOrThrow(Registries.ENCHANTMENT)
				.get(EnchantmentTags.IN_ENCHANTING_TABLE)
				.map(holders -> holders.stream())
				.orElseGet(Stream::empty);
		List<EnchantmentInstance> rolled = EnchantmentHelper.selectEnchantment(random, input, cost, pool);
		if (rolled.isEmpty()) {
			return ItemStack.EMPTY;
		}
		ItemStack book = new ItemStack(Items.ENCHANTED_BOOK);
		for (EnchantmentInstance instance : rolled) {
			book.enchant(instance.enchantment(), instance.level());
		}
		return book;
	}

	private static void dropRolledItem(Mob mob, ServerLevel level, LootSpec loot) {
		int count = rollLootCount(mob, loot, loot.chance());
		if (count <= 0) {
			return;
		}
		Item item = resolveLootItem(loot.item());
		if (item == Items.AIR) {
			return;
		}
		int remaining = count;
		int maxStack = Math.max(1, new ItemStack(item).getMaxStackSize());
		while (remaining > 0) {
			int n = Math.min(remaining, maxStack);
			mob.spawnAtLocation(level, new ItemStack(item, n));
			remaining -= n;
		}
	}

	private static int rollLootCount(Mob mob, LootSpec loot, double chance) {
		if (mob.getRandom().nextDouble() >= chance) {
			return 0;
		}
		int min = loot.min();
		int max = loot.max();
		return min + mob.getRandom().nextInt(max - min + 1);
	}

	private static Item resolveLootItem(String raw) {
		if (raw == null || raw.isBlank()) {
			return Items.AIR;
		}
		String id = raw.contains(":") ? raw : "minecraft:" + raw;
		ResourceLocation loc = ResourceLocation.tryParse(id);
		if (loc == null) {
			return Items.AIR;
		}
		var holder = BuiltInRegistries.ITEM.get(loc);
		return holder.isEmpty() ? Items.AIR : holder.get().value();
	}

	public static void tickLevel(ServerLevel level) {
		ensureLoaded(level);
		expirePlayerAggro(level);
		Iterator<Map.Entry<UUID, SiegeCluster>> it = CLUSTERS.entrySet().iterator();
		boolean changed = false;
		while (it.hasNext()) {
			SiegeCluster cluster = it.next().getValue();
			if (cluster.isDisbanded()) {
				it.remove();
				changed = true;
				continue;
			}
			if (cluster.getLevel() != level) {
				continue;
			}
			cluster.tick();
			if (cluster.isDisbanded()) {
				it.remove();
				changed = true;
			}
		}
		if (changed || hasClusterIn(level) || hasPendingDiscard(level)) {
			syncSave(level);
		}
	}

	public static int clusterCount() {
		return CLUSTERS.size();
	}

	/** Resets only the shared chunk connectivity knowledge in the given dimension. */
	public static int resetConnectivity(ServerLevel level) {
		if (level == null) {
			return 0;
		}
		SiegeChunkConnectivityMap connectivity = sharedConnectivity(level);
		int clearedEdges = connectivity.clear();
		for (SiegeCluster cluster : CLUSTERS.values()) {
			if (cluster.getLevel() == level && !cluster.isDisbanded()) {
				cluster.clearConnectivityRouteCache();
			}
		}
		syncSave(level);
		return clearedEdges;
	}

	public static Collection<SiegeCluster> clusters() {
		return List.copyOf(CLUSTERS.values());
	}

	/** 命令解散：清剩余单位、摘票、从存档删除。 */
	public static void clearLevel(ServerLevel level) {
		Iterator<Map.Entry<UUID, SiegeCluster>> it = CLUSTERS.entrySet().iterator();
		while (it.hasNext()) {
			SiegeCluster cluster = it.next().getValue();
			if (cluster.getLevel() != level) {
				continue;
			}
			cluster.forceDisband();
			UUID clusterId = cluster.getId();
			MOB_TO_CLUSTER.entrySet().removeIf(e -> clusterId.equals(e.getValue()));
			it.remove();
		}
		syncSave(level);
	}

	/** 维度/服务器就绪后读档，恢复集群并重新上 7×7 票。 */
	public static void loadLevel(ServerLevel level) {
		if (!LOADED_LEVELS.add(level.dimension())) {
			return;
		}
		SiegeClusterSavedData data = SiegeClusterSavedData.get(level);
		List<SiegeChunkConnectivityMap.Snapshot> connectivitySnapshots = new ArrayList<>(data.chunkConnectivity());
		if (connectivitySnapshots.isEmpty()) {
			for (ClusterSnapshot snapshot : data.clusters()) {
				connectivitySnapshots.addAll(snapshot.chunkConnectivity());
			}
		}
		SHARED_CONNECTIVITY.put(level.dimension(), new SiegeChunkConnectivityMap(connectivitySnapshots));
		restorePendingDiscard(level, data.pendingDiscard());
		tryDiscardLoadedPending(level);
		int restored = 0;
		for (ClusterSnapshot snapshot : data.clusters()) {
			if (CLUSTERS.containsKey(snapshot.id())) {
				continue;
			}
			if (snapshot.dimension() != null && !snapshot.dimension().equals(level.dimension().location())) {
				FortressBesieged.LOGGER.warn(
						"[siege] skip saved cluster {} dimension mismatch saved={} level={}",
						snapshot.id(),
						snapshot.dimension(),
						level.dimension().location());
				continue;
			}
			SiegeCluster cluster = new SiegeCluster(level, snapshot, sharedConnectivity(level));
			CLUSTERS.put(cluster.getId(), cluster);
			for (UUID mobId : cluster.unitIds()) {
				MOB_TO_CLUSTER.put(mobId, cluster.getId());
			}
			cluster.tryBindLoadedUnits();
			restored++;
		}
		if (restored > 0) {
			FortressBesieged.LOGGER.info(
					"[siege] restored {} cluster(s) in {}",
					restored,
					level.dimension().location());
		}
	}

	/**
	 * 维度卸载 / 停服：先把当前状态写入 SavedData，再摘会话票并清内存。
	 * 不 {@link SiegeCluster#forceDisband}，以免把存档抹空。
	 */
	public static void unloadLevel(ServerLevel level) {
		// 内存里还有集群或待清理 UUID 才写档；二次 unload 不得用空表覆盖已保存快照。
		if (hasClusterIn(level) || hasPendingDiscard(level) || SHARED_CONNECTIVITY.containsKey(level.dimension())) {
			syncSave(level);
		}
		Iterator<Map.Entry<UUID, SiegeCluster>> it = CLUSTERS.entrySet().iterator();
		while (it.hasNext()) {
			SiegeCluster cluster = it.next().getValue();
			if (cluster.getLevel() != level) {
				continue;
			}
			cluster.closeAssaultLog("level_unload");
			cluster.dropTickets();
			UUID clusterId = cluster.getId();
			MOB_TO_CLUSTER.entrySet().removeIf(e -> clusterId.equals(e.getValue()));
			it.remove();
		}
		PENDING_DISCARD.remove(level.dimension());
		SHARED_CONNECTIVITY.remove(level.dimension());
		SiegeChunkTickets.releaseAll(level);
		LOADED_LEVELS.remove(level.dimension());
	}

	public static void syncSave(ServerLevel level) {
		if (level == null) {
			return;
		}
		List<ClusterSnapshot> snaps = new ArrayList<>();
		for (SiegeCluster cluster : CLUSTERS.values()) {
			if (cluster.getLevel() != level || cluster.isDisbanded()) {
				continue;
			}
			snaps.add(cluster.toSnapshot());
		}
		Set<UUID> pending = PENDING_DISCARD.get(level.dimension());
		List<UUID> pendingList = pending == null || pending.isEmpty() ? List.of() : List.copyOf(pending);
		SiegeChunkConnectivityMap connectivity = SHARED_CONNECTIVITY.get(level.dimension());
		List<SiegeChunkConnectivityMap.Snapshot> connectivitySnapshots = connectivity == null
				? List.of()
				: connectivity.snapshots();
		SiegeClusterSavedData.get(level).replace(snaps, pendingList, connectivitySnapshots);
	}

	public static void clearAll() {
		SiegeChunkTickets.releaseAllLevels();
		CLUSTERS.clear();
		MOB_TO_CLUSTER.clear();
		PENDING_DISCARD.clear();
		SHARED_CONNECTIVITY.clear();
		LOADED_LEVELS.clear();
	}

	private static void ensureLoaded(ServerLevel level) {
		if (!LOADED_LEVELS.contains(level.dimension())) {
			loadLevel(level);
		}
	}

	private static SiegeChunkConnectivityMap sharedConnectivity(ServerLevel level) {
		return SHARED_CONNECTIVITY.computeIfAbsent(level.dimension(), key -> new SiegeChunkConnectivityMap());
	}

	private static boolean hasClusterIn(ServerLevel level) {
		for (SiegeCluster cluster : CLUSTERS.values()) {
			if (cluster.getLevel() == level && !cluster.isDisbanded()) {
				return true;
			}
		}
		return false;
	}

	private static boolean hasPendingDiscard(ServerLevel level) {
		Set<UUID> pending = PENDING_DISCARD.get(level.dimension());
		return pending != null && !pending.isEmpty();
	}

	private static void restorePendingDiscard(ServerLevel level, List<UUID> ids) {
		if (level == null || ids == null || ids.isEmpty()) {
			return;
		}
		PENDING_DISCARD.computeIfAbsent(level.dimension(), key -> new HashSet<>()).addAll(ids);
	}

	private static void tryDiscardLoadedPending(ServerLevel level) {
		Set<UUID> pending = PENDING_DISCARD.get(level.dimension());
		if (pending == null || pending.isEmpty()) {
			return;
		}
		boolean changed = false;
		for (UUID mobId : List.copyOf(pending)) {
			Entity entity = level.getEntity(mobId);
			if (entity instanceof Mob mob) {
				consumePendingDiscard(level, mobId);
				discardLeftoverMob(mob);
				changed = true;
			}
		}
		if (changed) {
			syncSave(level);
		}
	}
}

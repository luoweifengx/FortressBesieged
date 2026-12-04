package luowei.fortress_besieged.siege.path;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

import net.minecraft.core.BlockPos;

public final class SiegeRouteCache {
	private static final int MAX_ENTRIES = 1024;

	private final Map<Key, Entry> entries = new LinkedHashMap<>(32, 0.75F, true);

	public Lookup get(BlockPos start, BlockPos target, long gameTime, int ttlTicks) {
		if (start == null || target == null) {
			return Lookup.miss();
		}
		Key key = new Key(start.asLong(), target.asLong());
		Entry entry = entries.get(key);
		if (entry == null) {
			return Lookup.miss();
		}
		long age = gameTime - entry.createdAt;
		if (age < 0L || age > Math.max(1, ttlTicks)) {
			entries.remove(key);
			return Lookup.miss();
		}
		return new Lookup(true, entry.result);
	}

	public void put(BlockPos start, BlockPos target, long gameTime, SiegeCostPathfinder.Result result) {
		if (start == null || target == null) {
			return;
		}
		entries.put(new Key(start.asLong(), target.asLong()), new Entry(gameTime, result));
		trimToLimit();
	}

	public void clear() {
		entries.clear();
	}

	public void invalidateFrom(BlockPos start) {
		if (start == null) {
			return;
		}
		long startKey = start.asLong();
		entries.keySet().removeIf(key -> key.start == startKey);
	}

	public void invalidate(BlockPos start, BlockPos target) {
		if (start == null || target == null) {
			return;
		}
		entries.remove(new Key(start.asLong(), target.asLong()));
	}

	private void trimToLimit() {
		while (entries.size() > MAX_ENTRIES) {
			Iterator<Key> iterator = entries.keySet().iterator();
			if (!iterator.hasNext()) {
				return;
			}
			iterator.next();
			iterator.remove();
		}
	}

	public record Lookup(boolean present, SiegeCostPathfinder.Result result) {
		private static Lookup miss() {
			return new Lookup(false, null);
		}
	}

	private record Key(long start, long target) {
	}

	private record Entry(long createdAt, SiegeCostPathfinder.Result result) {
	}
}
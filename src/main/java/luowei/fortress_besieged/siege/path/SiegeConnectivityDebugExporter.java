package luowei.fortress_besieged.siege.path;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import javax.imageio.ImageIO;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.storage.LevelResource;

import luowei.fortress_besieged.FortressBesieged;
import luowei.fortress_besieged.siege.SiegeCluster;

/**
 * Debug-only：把某个集群的 {@link SiegeChunkConnectivityMap} 快照渲染成文本文件，供玩家排查
 * 「大领地里怪物丢目标、原地站着不动」一类问题（通常是某片区块之间的代价一直是 BLOCKED/UNKNOWN）。
 */
public final class SiegeConnectivityDebugExporter {
	private static final int EDGE_EXPIRY_TICKS = 12000;
	private static final int IMAGE_CELL_SIZE = 28;
	private static final int IMAGE_PADDING = 24;
	private static final int IMAGE_LEGEND_HEIGHT = 160;
	private static final Color IMAGE_BACKGROUND = new Color(17, 23, 31);
	private static final Color IMAGE_GRID = new Color(42, 52, 64);
	private static final Color IMAGE_RECORDED = new Color(70, 205, 133);
	private static final Color IMAGE_BLOCKED = new Color(232, 82, 91);
	private static final Color IMAGE_UNKNOWN = new Color(109, 122, 139);
	private static final Color IMAGE_PRIORITY_UNKNOWN = new Color(78, 171, 224);
	private static final Color IMAGE_EXPIRED = new Color(156, 112, 220);
	private static final Color IMAGE_MIXED = new Color(244, 183, 67);
	private static final Color IMAGE_REACHABLE_NODE = new Color(39, 137, 91);
	private static final Color IMAGE_DISCONNECTED_NODE = new Color(70, 91, 117);
	private static final Color IMAGE_CENTER_NODE = new Color(239, 190, 74);

	private SiegeConnectivityDebugExporter() {
	}

	/**
	 * @return 写出的文本和 PNG 文件路径；失败返回 {@code null}（已记日志）
	 */
	public static ExportResult export(
			MinecraftServer server,
			ServerLevel level,
			SiegeCluster cluster,
			ChunkPos center,
			int radius
	) {
		long gameTime = level.getGameTime();
		SiegeChunkConnectivityMap.DebugView view = cluster.getChunkConnectivity()
				.captureDebugView(gameTime, EDGE_EXPIRY_TICKS);
		List<SiegeChunkConnectivityMap.Snapshot> snapshots = view.snapshots();
		int minX = center.x - radius;
		int maxX = center.x + radius;
		int minZ = center.z - radius;
		int maxZ = center.z + radius;
		int width = maxX - minX + 1;
		int height = maxZ - minZ + 1;
		Set<ChunkPos> knownReachable = findKnownReachable(
				view, center, minX, maxX, minZ, maxZ);
		int kept = countEdgesInBounds(snapshots, minX, maxX, minZ, maxZ);

		StringBuilder sb = new StringBuilder();
		sb.append("# Fortress Besieged chunk connectivity debug map\n");
		sb.append("# cluster=").append(cluster.getId()).append('\n');
		sb.append("# center=").append(center.x).append(',').append(center.z)
				.append(" radius=").append(radius).append('\n');
		sb.append("# generated=").append(Instant.now())
				.append(" gameTime=").append(gameTime).append('\n');
		sb.append("# edges touching box=").append(kept)
				.append(" total known edges=").append(snapshots.size()).append('\n');
		sb.append("# nodes: X=center o=reachable via recorded directed edges b=known but disconnected .=no known edge\n");
		sb.append("# horizontal edges: >=east <=west ==both directions ?=unknown/expired ~=priority-unknown +=mixed #=blocked !=recorded+blocked\n");
		sb.append("# vertical edges: v=south ^=north |=both directions (same ? + # ! meanings)\n");
		sb.append("# reachable recorded nodes=").append(knownReachable.size()).append("\n\n");

		for (int iz = 0; iz < height; iz++) {
			int z = minZ + iz;
			StringBuilder line = new StringBuilder(width);
			for (int ix = 0; ix < width; ix++) {
				int x = minX + ix;
				ChunkPos chunk = new ChunkPos(x, z);
				line.append(nodeMark(view, chunk, center, knownReachable,
						minX, maxX, minZ, maxZ));
				if (x < maxX) {
					ChunkPos east = new ChunkPos(x + 1, z);
					line.append(edgeMark(
							view.getDebugEdge(chunk, east),
							view.getDebugEdge(east, chunk),
							true));
				}
			}
			sb.append(line).append("  # z=").append(z).append('\n');
			if (z < maxZ) {
				StringBuilder vertical = new StringBuilder(width * 2 - 1);
				for (int x = minX; x <= maxX; x++) {
					ChunkPos north = new ChunkPos(x, z);
					ChunkPos south = new ChunkPos(x, z + 1);
					vertical.append(edgeMark(
							view.getDebugEdge(north, south),
							view.getDebugEdge(south, north),
							false));
					if (x < maxX) {
						vertical.append(' ');
					}
				}
				sb.append(vertical).append('\n');
			}
		}

		sb.append("\n# raw edges within box:\n");
		for (SiegeChunkConnectivityMap.Snapshot snapshot : snapshots) {
			if (!inBounds(snapshot.from(), minX, maxX, minZ, maxZ)
					&& !inBounds(snapshot.to(), minX, maxX, minZ, maxZ)) {
				continue;
			}
			long age = view.gameTime() - snapshot.updatedAt();
			sb.append(snapshot.from().x).append(',').append(snapshot.from().z)
					.append(" -> ").append(snapshot.to().x).append(',').append(snapshot.to().z)
					.append(" : score=").append(snapshot.score())
					.append(" age=").append(age).append('\n');
		}

		Path dir = server.getWorldPath(LevelResource.ROOT).resolve("fortress-besieged-debug");
		String fileName = "connectivity-" + level.dimension().location().getPath()
				+ "-" + center.x + "_" + center.z + "-r" + radius + ".txt";
		Path file = dir.resolve(fileName);
		Path imageFile = dir.resolve(fileName.substring(0, fileName.length() - 4) + ".png");
		try {
			Files.createDirectories(dir);
			try (BufferedWriter writer = Files.newBufferedWriter(file)) {
				writer.write(sb.toString());
			}
			writeImage(imageFile, view, center, radius, knownReachable);
			return new ExportResult(file, imageFile);
		} catch (IOException e) {
			FortressBesieged.LOGGER.warn(
					"[siege connectivity] failed to write debug map {} / {}: {}",
					file,
					imageFile,
					e.toString());
			return null;
		}
	}

	private static void writeImage(
			Path imageFile,
			SiegeChunkConnectivityMap.DebugView view,
			ChunkPos center,
			int radius,
			Set<ChunkPos> reachable
	) throws IOException {
		int diameter = radius * 2 + 1;
		int mapSize = diameter * IMAGE_CELL_SIZE;
		int imageWidth = IMAGE_PADDING * 2 + mapSize;
		int imageHeight = IMAGE_PADDING * 2 + mapSize + IMAGE_LEGEND_HEIGHT;
		BufferedImage image = new BufferedImage(imageWidth, imageHeight, BufferedImage.TYPE_INT_ARGB);
		Graphics2D graphics = image.createGraphics();
		int originX = center.x - radius;
		int originZ = center.z - radius;
		try {
			graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
			graphics.setColor(IMAGE_BACKGROUND);
			graphics.fillRect(0, 0, imageWidth, imageHeight);
			drawImageEdges(graphics, view, center, radius, originX, originZ);
			drawImageNodes(graphics, view, center, radius, originX, originZ, reachable);
			drawImageLegend(graphics, imageWidth, imageHeight, center, radius, reachable.size());
		} finally {
			graphics.dispose();
		}
		if (!ImageIO.write(image, "png", imageFile.toFile())) {
			throw new IOException("PNG writer unavailable");
		}
	}

	private static void drawImageEdges(
			Graphics2D graphics,
			SiegeChunkConnectivityMap.DebugView view,
			ChunkPos center,
			int radius,
			int originX,
			int originZ
	) {
		for (int z = center.z - radius; z <= center.z + radius; z++) {
			for (int x = center.x - radius; x <= center.x + radius; x++) {
				ChunkPos current = new ChunkPos(x, z);
				if (x < center.x + radius) {
					drawImageEdge(graphics, view, current, new ChunkPos(x + 1, z), originX, originZ);
				}
				if (z < center.z + radius) {
					drawImageEdge(graphics, view, current, new ChunkPos(x, z + 1), originX, originZ);
				}
			}
		}
	}

	private static void drawImageEdge(
			Graphics2D graphics,
			SiegeChunkConnectivityMap.DebugView view,
			ChunkPos from,
			ChunkPos to,
			int originX,
			int originZ
	) {
		SiegeChunkConnectivityMap.DebugEdge forward = view.getDebugEdge(from, to);
		SiegeChunkConnectivityMap.DebugEdge reverse = view.getDebugEdge(to, from);
		EdgeVisual visual = edgeVisual(forward, reverse);
		int x1 = imageCenterX(from, originX);
		int y1 = imageCenterY(from, originZ);
		int x2 = imageCenterX(to, originX);
		int y2 = imageCenterY(to, originZ);
		graphics.setColor(visual.color);
		graphics.setStroke(new BasicStroke(
				visual.dashed ? 1.5F : 3.0F,
				BasicStroke.CAP_ROUND,
				BasicStroke.JOIN_ROUND,
				1.0F,
				visual.dashed ? new float[] {4.0F, 4.0F} : null,
				0.0F));
		graphics.drawLine(x1, y1, x2, y2);
		if (visual.forwardArrow) {
			drawArrow(graphics, x1, y1, x2, y2, visual.color);
		}
		if (visual.reverseArrow) {
			drawArrow(graphics, x2, y2, x1, y1, visual.color);
		}
	}

	private static void drawArrow(Graphics2D graphics, int fromX, int fromY, int toX, int toY, Color color) {
		double angle = Math.atan2(toY - fromY, toX - fromX);
		int tipX = (int) Math.round(toX - Math.cos(angle) * 5.0D);
		int tipY = (int) Math.round(toY - Math.sin(angle) * 5.0D);
		int leftX = (int) Math.round(tipX - Math.cos(angle - Math.PI / 6.0D) * 7.0D);
		int leftY = (int) Math.round(tipY - Math.sin(angle - Math.PI / 6.0D) * 7.0D);
		int rightX = (int) Math.round(tipX - Math.cos(angle + Math.PI / 6.0D) * 7.0D);
		int rightY = (int) Math.round(tipY - Math.sin(angle + Math.PI / 6.0D) * 7.0D);
		graphics.setColor(color);
		graphics.fillPolygon(new int[] {tipX, leftX, rightX}, new int[] {tipY, leftY, rightY}, 3);
	}

	private static void drawImageNodes(
			Graphics2D graphics,
			SiegeChunkConnectivityMap.DebugView view,
			ChunkPos center,
			int radius,
			int originX,
			int originZ,
			Set<ChunkPos> reachable
	) {
		int nodeRadius = 8;
		for (int z = center.z - radius; z <= center.z + radius; z++) {
			for (int x = center.x - radius; x <= center.x + radius; x++) {
				ChunkPos chunk = new ChunkPos(x, z);
				Color color = chunk.equals(center)
						? IMAGE_CENTER_NODE
						: reachable.contains(chunk)
							? IMAGE_REACHABLE_NODE
							: hasKnownEdge(view, chunk, center, radius)
								? IMAGE_DISCONNECTED_NODE
								: IMAGE_GRID;
				graphics.setColor(color);
				int centerX = imageCenterX(chunk, originX);
				int centerY = imageCenterY(chunk, originZ);
				graphics.fillOval(centerX - nodeRadius, centerY - nodeRadius, nodeRadius * 2, nodeRadius * 2);
				graphics.setColor(IMAGE_BACKGROUND);
				graphics.setStroke(new BasicStroke(1.0F));
				graphics.drawOval(centerX - nodeRadius, centerY - nodeRadius, nodeRadius * 2, nodeRadius * 2);
			}
		}
	}

	private static void drawImageLegend(
			Graphics2D graphics,
			int imageWidth,
			int imageHeight,
			ChunkPos center,
			int radius,
			int reachableCount
	) {
		int top = imageHeight - IMAGE_LEGEND_HEIGHT;
		graphics.setColor(IMAGE_GRID);
		graphics.fillRect(IMAGE_PADDING, top, imageWidth - IMAGE_PADDING * 2, 1);
		graphics.setFont(new Font("SansSerif", Font.BOLD, 14));
		graphics.setColor(Color.WHITE);
		graphics.drawString(
				"Chunk connectivity  center=" + center.x + "," + center.z
						+ "  radius=" + radius + "  reachable=" + reachableCount,
				IMAGE_PADDING,
				top + 24);
		graphics.setFont(new Font("SansSerif", Font.PLAIN, 12));
		int y = top + 48;
		drawLegendItem(graphics, IMAGE_REACHABLE_NODE, "reachable recorded region", IMAGE_PADDING, y);
		drawLegendItem(graphics, IMAGE_DISCONNECTED_NODE, "known but disconnected", IMAGE_PADDING + 190, y);
		drawLegendItem(graphics, IMAGE_CENTER_NODE, "center", IMAGE_PADDING + 390, y);
		drawLegendItem(graphics, IMAGE_RECORDED, "recorded edge / arrow", IMAGE_PADDING, y + 28);
		drawLegendItem(graphics, IMAGE_UNKNOWN, "unknown or expired edge", IMAGE_PADDING + 190, y + 28);
		drawLegendItem(graphics, IMAGE_BLOCKED, "blocked edge", IMAGE_PADDING + 390, y + 28);
		drawLegendItem(graphics, IMAGE_MIXED, "recorded + blocked", IMAGE_PADDING, y + 56);
		drawLegendItem(graphics, IMAGE_PRIORITY_UNKNOWN, "priority unknown", IMAGE_PADDING + 190, y + 56);
	}

	private static void drawLegendItem(Graphics2D graphics, Color color, String label, int x, int y) {
		graphics.setColor(color);
		graphics.fillOval(x, y - 10, 12, 12);
		graphics.setColor(Color.LIGHT_GRAY);
		graphics.drawString(label, x + 19, y);
	}

	private static boolean hasKnownEdge(
			SiegeChunkConnectivityMap.DebugView view,
			ChunkPos chunk,
			ChunkPos center,
			int radius
	) {
		for (ChunkPos next : neighbors(chunk)) {
			if (Math.abs(next.x - center.x) > radius || Math.abs(next.z - center.z) > radius) {
				continue;
			}
			SiegeChunkConnectivityMap.DebugStatus forward = view.getDebugEdge(chunk, next).status();
			SiegeChunkConnectivityMap.DebugStatus reverse = view.getDebugEdge(next, chunk).status();
			if (forward != SiegeChunkConnectivityMap.DebugStatus.UNKNOWN
					|| reverse != SiegeChunkConnectivityMap.DebugStatus.UNKNOWN) {
				return true;
			}
		}
		return false;
	}

	private static int imageCenterX(ChunkPos chunk, int originX) {
		return IMAGE_PADDING + (chunk.x - originX) * IMAGE_CELL_SIZE + IMAGE_CELL_SIZE / 2;
	}

	private static int imageCenterY(ChunkPos chunk, int originZ) {
		return IMAGE_PADDING + (chunk.z - originZ) * IMAGE_CELL_SIZE + IMAGE_CELL_SIZE / 2;
	}

	private static EdgeVisual edgeVisual(
			SiegeChunkConnectivityMap.DebugEdge forward,
			SiegeChunkConnectivityMap.DebugEdge reverse
	) {
		boolean forwardRecorded = forward.status() == SiegeChunkConnectivityMap.DebugStatus.RECORDED;
		boolean reverseRecorded = reverse.status() == SiegeChunkConnectivityMap.DebugStatus.RECORDED;
		boolean forwardBlocked = forward.status() == SiegeChunkConnectivityMap.DebugStatus.BLOCKED;
		boolean reverseBlocked = reverse.status() == SiegeChunkConnectivityMap.DebugStatus.BLOCKED;
		if (forwardRecorded || reverseRecorded) {
			return new EdgeVisual(
					forwardBlocked || reverseBlocked ? IMAGE_MIXED : IMAGE_RECORDED,
					false,
					forwardRecorded,
					reverseRecorded);
		}
		if (forwardBlocked || reverseBlocked) {
			return new EdgeVisual(IMAGE_BLOCKED, false, false, false);
		}
		if (forward.status() == SiegeChunkConnectivityMap.DebugStatus.EXPIRED
				|| reverse.status() == SiegeChunkConnectivityMap.DebugStatus.EXPIRED) {
			return new EdgeVisual(IMAGE_EXPIRED, true, false, false);
		}
		if (forward.status() == SiegeChunkConnectivityMap.DebugStatus.PRIORITY_UNKNOWN
				|| reverse.status() == SiegeChunkConnectivityMap.DebugStatus.PRIORITY_UNKNOWN) {
			return new EdgeVisual(IMAGE_PRIORITY_UNKNOWN, true, false, false);
		}
		return new EdgeVisual(IMAGE_UNKNOWN, true, false, false);
	}

	private record EdgeVisual(Color color, boolean dashed, boolean forwardArrow, boolean reverseArrow) {
	}

	public record ExportResult(Path textFile, Path imageFile) {
	}

	private static int countEdgesInBounds(
			List<SiegeChunkConnectivityMap.Snapshot> snapshots,
			int minX,
			int maxX,
			int minZ,
			int maxZ
	) {
		int count = 0;
		for (SiegeChunkConnectivityMap.Snapshot snapshot : snapshots) {
			if (inBounds(snapshot.from(), minX, maxX, minZ, maxZ)
					|| inBounds(snapshot.to(), minX, maxX, minZ, maxZ)) {
				count++;
			}
		}
		return count;
	}

	private static Set<ChunkPos> findKnownReachable(
			SiegeChunkConnectivityMap.DebugView view,
			ChunkPos center,
			int minX,
			int maxX,
			int minZ,
			int maxZ
	) {
		Set<ChunkPos> reachable = new HashSet<>();
		if (!inBounds(center, minX, maxX, minZ, maxZ)) {
			return reachable;
		}
		ArrayDeque<ChunkPos> open = new ArrayDeque<>();
		reachable.add(center);
		open.add(center);
		while (!open.isEmpty()) {
			ChunkPos current = open.removeFirst();
			for (ChunkPos next : neighbors(current)) {
				if (!inBounds(next, minX, maxX, minZ, maxZ)
						|| reachable.contains(next)
						|| view.getDebugEdge(current, next).status()
							!= SiegeChunkConnectivityMap.DebugStatus.RECORDED) {
					continue;
				}
				reachable.add(next);
				open.addLast(next);
			}
		}
		return reachable;
	}

	private static List<ChunkPos> neighbors(ChunkPos chunk) {
		return List.of(
				new ChunkPos(chunk.x + 1, chunk.z),
				new ChunkPos(chunk.x - 1, chunk.z),
				new ChunkPos(chunk.x, chunk.z + 1),
				new ChunkPos(chunk.x, chunk.z - 1));
	}

	private static char nodeMark(
			SiegeChunkConnectivityMap.DebugView view,
			ChunkPos chunk,
			ChunkPos center,
			Set<ChunkPos> reachable,
			int minX,
			int maxX,
			int minZ,
			int maxZ
	) {
		if (chunk.equals(center)) {
			return 'X';
		}
		if (reachable.contains(chunk)) {
			return 'o';
		}
		for (ChunkPos next : neighbors(chunk)) {
			if (!inBounds(next, minX, maxX, minZ, maxZ)) {
				continue;
			}
			SiegeChunkConnectivityMap.DebugStatus forward = view.getDebugEdge(chunk, next).status();
			SiegeChunkConnectivityMap.DebugStatus reverse = view.getDebugEdge(next, chunk).status();
			if (forward == SiegeChunkConnectivityMap.DebugStatus.RECORDED
					|| forward == SiegeChunkConnectivityMap.DebugStatus.BLOCKED
					|| forward == SiegeChunkConnectivityMap.DebugStatus.PRIORITY_UNKNOWN
					|| reverse == SiegeChunkConnectivityMap.DebugStatus.RECORDED
					|| reverse == SiegeChunkConnectivityMap.DebugStatus.BLOCKED
					|| reverse == SiegeChunkConnectivityMap.DebugStatus.PRIORITY_UNKNOWN) {
				return 'b';
			}
		}
		return '.';
	}

	private static char edgeMark(
			SiegeChunkConnectivityMap.DebugEdge forward,
			SiegeChunkConnectivityMap.DebugEdge reverse,
			boolean horizontal
	) {
		boolean forwardRecorded = forward.status() == SiegeChunkConnectivityMap.DebugStatus.RECORDED;
		boolean reverseRecorded = reverse.status() == SiegeChunkConnectivityMap.DebugStatus.RECORDED;
		boolean forwardBlocked = forward.status() == SiegeChunkConnectivityMap.DebugStatus.BLOCKED;
		boolean reverseBlocked = reverse.status() == SiegeChunkConnectivityMap.DebugStatus.BLOCKED;
		if (forwardRecorded && reverseRecorded) {
			return horizontal ? '=' : '|';
		}
		if (forwardRecorded) {
			return horizontal ? '>' : 'v';
		}
		if (reverseRecorded) {
			return horizontal ? '<' : '^';
		}
		if (forwardBlocked && reverseBlocked) {
			return '#';
		}
		if (forwardBlocked || reverseBlocked) {
			return '!';
		}
		boolean forwardPriority = forward.status() == SiegeChunkConnectivityMap.DebugStatus.PRIORITY_UNKNOWN;
		boolean reversePriority = reverse.status() == SiegeChunkConnectivityMap.DebugStatus.PRIORITY_UNKNOWN;
		if (forwardPriority || reversePriority) {
			return '~';
		}
		if (forward.status() == SiegeChunkConnectivityMap.DebugStatus.UNKNOWN
				&& reverse.status() == SiegeChunkConnectivityMap.DebugStatus.UNKNOWN) {
			return '?';
		}
		return '+';
	}

	private static boolean inBounds(ChunkPos pos, int minX, int maxX, int minZ, int maxZ) {
		return pos.x >= minX && pos.x <= maxX && pos.z >= minZ && pos.z <= maxZ;
	}
}

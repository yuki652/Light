package com.markline;

/** Pure geometry: the order in which floor cells and edge lights are visited. No Minecraft classes. */
public final class MarkPlan {
	public enum Dir { NORTH, SOUTH, EAST, WEST }

	public record Cell(int x, int z) { }

	/** One light, then four empty cells, then the next light. */
	public static final int LIGHT_STEP = 5;

	public final int minX, minZ, maxX, maxZ;
	public final long width, depth;
	private final Dir dir;
	private final long lineLength;
	private final long perimeterStart;
	private final boolean reverseLine;

	public MarkPlan(int x1, int z1, int x2, int z2, Dir dir) {
		this.minX = Math.min(x1, x2);
		this.maxX = Math.max(x1, x2);
		this.minZ = Math.min(z1, z2);
		this.maxZ = Math.max(z1, z2);
		this.width = (long) maxX - minX + 1;
		this.depth = (long) maxZ - minZ + 1;
		this.dir = dir;
		this.lineLength = dir == Dir.NORTH || dir == Dir.SOUTH ? depth : width;

		// Begin lighting at the corner where the floor finished, so the player does not jump across the area.
		Cell last = floorCell(floorCount() - 1);
		long start = 0;

		for (long corner : new long[] {0, width - 1, width + depth - 2, 2 * width + depth - 3}) {
			if (corner >= 0 && corner < edgeCount() && rawEdgeCell(corner).equals(last)) {
				start = corner;
				break;
			}
		}

		this.reverseLine = isSingleLine() && start > 0;
		this.perimeterStart = isSingleLine() ? 0 : start;
	}

	private boolean isSingleLine() {
		return width == 1 || depth == 1;
	}

	public long floorCount() {
		return width * depth;
	}

	/** First line runs in the chosen direction; every following line runs back the other way. */
	public Cell floorCell(long i) {
		int row = (int) (i / lineLength);
		int col = (int) (i % lineLength);

		if ((row & 1) == 1) {
			col = (int) lineLength - 1 - col;
		}

		return switch (dir) {
			case NORTH -> new Cell(minX + row, maxZ - col);
			case SOUTH -> new Cell(minX + row, minZ + col);
			case EAST -> new Cell(minX + col, minZ + row);
			case WEST -> new Cell(maxX - col, minZ + row);
		};
	}

	public long edgeCount() {
		return isSingleLine() ? width * depth : 2 * (width + depth) - 4;
	}

	public Cell edgeCell(long i) {
		long n = edgeCount();
		return rawEdgeCell(reverseLine ? n - 1 - i : (perimeterStart + i) % n);
	}

	private Cell rawEdgeCell(long i) {
		if (depth == 1) return new Cell(minX + (int) i, minZ);
		if (width == 1) return new Cell(minX, minZ + (int) i);

		if (i < width) return new Cell(minX + (int) i, minZ);
		i -= width;
		if (i < depth - 1) return new Cell(maxX, minZ + 1 + (int) i);
		i -= depth - 1;
		if (i < width - 1) return new Cell(maxX - 1 - (int) i, maxZ);
		i -= width - 1;
		return new Cell(minX, maxZ - 1 - (int) i);
	}

	public long lightCount() {
		return (edgeCount() + LIGHT_STEP - 1) / LIGHT_STEP;
	}
}

package com.markline;

/** Pure geometry: parallel lines in the chosen direction, four empty cells apart. No Minecraft classes. */
public final class MarkPlan {
	public enum Dir { NORTH, SOUTH, EAST, WEST }

	public record Cell(int x, int z) { }

	/** One line, then four empty cells, then the next line. */
	public static final int STEP = 5;

	public final long width, depth;
	public final long lineCount, lineLength;
	private final int minX, minZ, maxX, maxZ;
	private final Dir dir;
	private final boolean fromMax;

	/** The first line sits on the edge of point 1. */
	public MarkPlan(int x1, int z1, int x2, int z2, Dir dir) {
		this.minX = Math.min(x1, x2);
		this.maxX = Math.max(x1, x2);
		this.minZ = Math.min(z1, z2);
		this.maxZ = Math.max(z1, z2);
		this.width = (long) maxX - minX + 1;
		this.depth = (long) maxZ - minZ + 1;
		this.dir = dir;

		boolean alongZ = dir == Dir.NORTH || dir == Dir.SOUTH;
		this.lineLength = alongZ ? depth : width;
		this.lineCount = ((alongZ ? width : depth) + STEP - 1) / STEP;
		this.fromMax = alongZ ? x1 > x2 : z1 > z2;
	}

	public long blockCount() {
		return lineCount * lineLength;
	}

	/** Distance from the edge where the first line starts. Every other line is flown backwards. */
	private int along(long i) {
		int col = (int) (i % lineLength);
		return (i / lineLength & 1) == 1 ? (int) lineLength - 1 - col : col;
	}

	public Cell blockCell(long i) {
		int side = (int) (i / lineLength) * STEP;
		int along = along(i);

		return switch (dir) {
			case NORTH -> new Cell(fromMax ? maxX - side : minX + side, maxZ - along);
			case SOUTH -> new Cell(fromMax ? maxX - side : minX + side, minZ + along);
			case EAST -> new Cell(minX + along, fromMax ? maxZ - side : minZ + side);
			case WEST -> new Cell(maxX - along, fromMax ? maxZ - side : minZ + side);
		};
	}

	/** The inverse of blockCell, or -1 when the cell is not on a line. */
	public long indexOf(int x, int z) {
		if (x < minX || x > maxX || z < minZ || z > maxZ) {
			return -1;
		}

		boolean alongZ = dir == Dir.NORTH || dir == Dir.SOUTH;
		int side = alongZ ? (fromMax ? maxX - x : x - minX) : (fromMax ? maxZ - z : z - minZ);

		if (side % STEP != 0) {
			return -1;
		}

		long along = switch (dir) {
			case NORTH -> maxZ - z;
			case SOUTH -> z - minZ;
			case EAST -> x - minX;
			case WEST -> maxX - x;
		};
		long line = side / STEP;
		return line * lineLength + ((line & 1) == 1 ? lineLength - 1 - along : along);
	}
}

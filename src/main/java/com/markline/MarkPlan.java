package com.markline;

/** Pure geometry: parallel lines in the chosen direction, four empty cells apart. No Minecraft classes. */
public final class MarkPlan {
	public enum Dir { NORTH, SOUTH, EAST, WEST }

	public record Cell(int x, int z) { }

	/** One used cell, then four empty ones. Applies between lines and between lights on a line. */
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

	public long lightCount() {
		return lineCount * ((lineLength + STEP - 1) / STEP);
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

	/** Lights start at the edge of every line. */
	public boolean isLight(long i) {
		return along(i) % STEP == 0;
	}
}

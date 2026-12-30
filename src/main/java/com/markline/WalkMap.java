package com.markline;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Every place the player can walk to from where they stand, and the way there. Positions are the block the feet are in. */
final class WalkMap {
	static final int RADIUS = 20;
	private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
	/** Prefer level ground, then one step up, then drops that do not hurt. */
	private static final int[] STEPS = {0, 1, -1, -2, -3};

	private final ClientLevel level;
	private final Map<BlockPos, BlockPos> cameFrom = new HashMap<>();
	private BlockPos origin;

	WalkMap(ClientLevel level) {
		this.level = level;
	}

	void explore(BlockPos start) {
		cameFrom.clear();
		origin = start;
		cameFrom.put(start, start);
		ArrayDeque<BlockPos> open = new ArrayDeque<>();
		open.add(start);

		while (!open.isEmpty()) {
			BlockPos from = open.poll();

			for (int[] side : SIDES) {
				int x = from.getX() + side[0];
				int z = from.getZ() + side[1];

				if (Math.abs(x - start.getX()) > RADIUS || Math.abs(z - start.getZ()) > RADIUS) continue;

				BlockPos to = step(from, x, z);

				if (to != null && !cameFrom.containsKey(to)) {
					cameFrom.put(to, from);
					open.add(to);
				}
			}
		}
	}

	private BlockPos step(BlockPos from, int x, int z) {
		for (int up : STEPS) {
			BlockPos to = new BlockPos(x, from.getY() + up, z);

			if (!canStand(to)) continue;
			// Room to jump.
			if (up > 0 && !isClear(from.getX(), from.getY() + 2, from.getZ())) continue;

			boolean clear = true;

			for (int y = to.getY() + 2; y <= from.getY() + 1; y++) {
				clear &= isClear(x, y, z);
			}

			if (clear) return to;
		}

		return null;
	}

	boolean isReachable(BlockPos feet) {
		return cameFrom.containsKey(feet);
	}

	/** The reachable place closest to a far away target, or null when there is nothing clearly closer than here. */
	BlockPos closestTo(BlockPos target) {
		BlockPos best = null;
		double bestSoFar = flatDistance(origin, target) - 1.5;

		for (BlockPos pos : cameFrom.keySet()) {
			double away = flatDistance(pos, target);

			if (away < bestSoFar) {
				best = pos;
				bestSoFar = away;
			}
		}

		return best;
	}

	private static double flatDistance(BlockPos a, BlockPos b) {
		return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
	}

	/** Where to head next: straight on as far as the floor stays level, otherwise one block along the path. */
	BlockPos nextTowards(BlockPos goal, Vec3 feet) {
		List<BlockPos> path = new ArrayList<>();

		for (BlockPos pos = goal; pos != null && !pos.equals(origin); pos = cameFrom.get(pos)) {
			path.add(pos);
		}

		for (BlockPos pos : path) {
			if (pos.getY() == origin.getY() && isStraight(feet, pos)) return pos;
		}

		return path.isEmpty() ? goal : path.get(path.size() - 1);
	}

	private boolean isStraight(Vec3 feet, BlockPos to) {
		double dx = to.getX() + 0.5 - feet.x;
		double dz = to.getZ() + 0.5 - feet.z;
		int samples = (int) Math.ceil(Math.hypot(dx, dz) * 4);

		for (int i = 1; i <= samples; i++) {
			double x = feet.x + dx * i / samples;
			double z = feet.z + dz * i / samples;

			for (int corner = 0; corner < 4; corner++) {
				BlockPos pos = new BlockPos((int) Math.floor(x + (corner < 2 ? 0.32 : -0.32)), to.getY(), (int) Math.floor(z + (corner % 2 == 0 ? 0.32 : -0.32)));

				if (!canStand(pos)) return false;
			}
		}

		return true;
	}

	/** Also accepts low blocks such as slabs and carpets, where the feet are inside the same block space. */
	boolean canStand(BlockPos feet) {
		double here = height(feet);

		if (here > 0.6 || !isDry(feet) || !isClear(feet.getX(), feet.getY() + 1, feet.getZ())) {
			return false;
		}

		if (here > 0) return true;

		double below = height(new BlockPos(feet.getX(), feet.getY() - 1, feet.getZ()));
		return below > 0.6 && below <= 1;
	}

	private boolean isClear(int x, int y, int z) {
		BlockPos pos = new BlockPos(x, y, z);
		return height(pos) == 0 && isDry(pos);
	}

	private boolean isDry(BlockPos pos) {
		return level.getBlockState(pos).getFluidState().isEmpty();
	}

	/** Height of the solid part of a block: 0 for air, 1 for a full block, 1.5 for a fence. */
	private double height(BlockPos pos) {
		BlockState state = level.getBlockState(pos);
		VoxelShape shape = state.getCollisionShape(level, pos);
		return shape.isEmpty() ? 0 : shape.max(Direction.Axis.Y);
	}
}

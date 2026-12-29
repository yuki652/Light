package com.markline;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

/** A running build: lays the lines first, then flies back along them placing lights. */
final class BuildJob {
	private enum Result { DONE, NO_ITEM }

	private static final int RETRY_TICKS = 20;

	final ServerLevel level;
	private final MarkPlan plan;
	private final int y;
	private final BlockItem lineItem;
	private final BlockItem lightItem;
	private final boolean couldFly;

	private boolean lighting;
	private long index;
	private long placedBlocks;
	private long placedLights;
	private boolean waiting;
	private int retryIn;

	BuildJob(ServerPlayer player, ServerLevel level, MarkPlan plan, int y, BlockItem lineItem, BlockItem lightItem) {
		this.level = level;
		this.plan = plan;
		this.y = y;
		this.lineItem = lineItem;
		this.lightItem = lightItem;
		this.couldFly = player.getAbilities().mayfly;
	}

	/** @return true when the whole job is finished */
	boolean tick(ServerPlayer player, int speed) {
		if (waiting && --retryIn > 0) {
			return false;
		}

		MarkPlan.Cell cell = null;

		for (int n = 0; n < speed; n++) {
			if (!lighting && index >= plan.blockCount()) {
				lighting = true;
				index = 0;
				Chat.send(player, "วางบล็อกเสร็จแล้ว กำลังบินวางไฟ", Chat.YELLOW);
			}

			if (lighting && index >= plan.blockCount()) {
				Chat.send(player, "เสร็จแล้ว! วางบล็อก " + placedBlocks + " ก้อน, ไฟ " + placedLights + " ดวง", Chat.GREEN);
				return true;
			}

			// Lights are placed on the way back, from the last block to the first.
			long cellIndex = lighting ? plan.blockCount() - 1 - index : index;
			MarkPlan.Cell next = plan.blockCell(cellIndex);

			if (placeAt(player, next, cellIndex) == Result.NO_ITEM) {
				if (!waiting) {
					waiting = true;
					BlockItem missing = lighting ? lightItem : lineItem;
					Chat.send(player, "ของหมด: " + Chat.nameOf(missing) + " เติมเข้ากระเป๋าแล้วจะทำต่อเอง หรือพิมพ์ /mark stop", Chat.RED);
				}

				retryIn = RETRY_TICKS;
				break;
			}

			waiting = false;
			cell = next;
			index++;
		}

		if (cell != null) {
			flyAbove(player, cell);
		}

		return false;
	}

	private Result placeAt(ServerPlayer player, MarkPlan.Cell cell, long cellIndex) {
		if (lighting) {
			if (!plan.isLight(cellIndex)) {
				return Result.DONE;
			}

			return place(player, new BlockPos(cell.x(), y + 1, cell.z()), lightItem);
		}

		return place(player, new BlockPos(cell.x(), y, cell.z()), lineItem);
	}

	private Result place(ServerPlayer player, BlockPos pos, BlockItem item) {
		BlockState state = item.getBlock().defaultBlockState();

		// Never overwrite something that is already built; only air, water, grass and the like.
		if (!level.isInsideBuildHeight(pos)
				|| !level.getWorldBorder().isWithinBounds(pos)
				|| !level.getBlockState(pos).canBeReplaced()
				|| !state.canSurvive(level, pos)) {
			return Result.DONE;
		}

		ItemStack stack = null;

		if (!player.hasInfiniteMaterials()) {
			stack = find(player, item);

			if (stack == null) {
				return Result.NO_ITEM;
			}
		}

		if (level.setBlock(pos, state, 3)) {
			if (stack != null) {
				stack.shrink(1);
			}

			if (lighting) placedLights++;
			else placedBlocks++;
		}

		return Result.DONE;
	}

	private static ItemStack find(ServerPlayer player, BlockItem item) {
		Inventory inventory = player.getInventory();

		for (int i = 0; i < inventory.getContainerSize(); i++) {
			ItemStack stack = inventory.getItem(i);

			if (!stack.isEmpty() && stack.getItem() == item) {
				return stack;
			}
		}

		return null;
	}

	private void flyAbove(ServerPlayer player, MarkPlan.Cell cell) {
		if (!player.getAbilities().mayfly || !player.getAbilities().flying) {
			player.getAbilities().mayfly = true;
			player.getAbilities().flying = true;
			player.onUpdateAbilities();
		}

		// Go higher when terrain is in the way, so the player does not suffocate.
		int flyY = y + 2;

		for (int up = 0; up < 64 && !(isOpen(cell, flyY) && isOpen(cell, flyY + 1)); up++) {
			flyY++;
		}

		player.teleportTo(cell.x() + 0.5, flyY, cell.z() + 0.5);
	}

	private boolean isOpen(MarkPlan.Cell cell, int blockY) {
		BlockPos pos = new BlockPos(cell.x(), blockY, cell.z());
		return level.getBlockState(pos).getCollisionShape(level, pos).isEmpty();
	}

	/** Give the player back the flight ability they had before the job. */
	void restoreFlight(ServerPlayer player) {
		if (couldFly || player.isCreative() || player.isSpectator()) {
			return;
		}

		player.getAbilities().mayfly = false;
		player.getAbilities().flying = false;
		player.onUpdateAbilities();
		player.addEffect(new MobEffectInstance(MobEffects.SLOW_FALLING, 20 * 15));
	}
}

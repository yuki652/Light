package com.markline;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** A running build. Moves and places like a normal player, so the server applies its usual rules. */
final class BuildJob {
	/** AUTO walks where the block can be reached on foot and flies otherwise. */
	enum Mode { FLY, WALK, AUTO }

	private static final double WALK_SPEED = 0.28;
	private static final double LANDING_SPEED = 0.3;
	private static final int BACK_OFF = 2;
	private static final float TURN_SPEED = 30;
	private static final int GIVE_UP_BACKWARDS_TICKS = 15;
	private static final int UNREACHABLE_TICKS = 15;
	private static final int EXPLORE_TICKS = 10;
	private static final int WALK_AGAIN_TICKS = 200;
	private static final int MIN_ELYTRA_DURABILITY = 10;
	private static final double SEE_DISTANCE = 24;
	private static final int CONFIRM_TICKS = 30;
	private static final int STUCK_TICKS = 40;
	private static final int MAX_REFUSED_IN_A_ROW = 20;
	private static final int MAX_WALK_REJECTS = 15;
	private static final int WALK_REACH = 6;
	private static final int WALK_SCAN = 24;

	private record Pending(long index, BlockPos pos, long tick) { }

	final ClientLevel level;
	private final MarkPlan plan;
	private final int y;
	private final BlockItem item;
	private final ArrayDeque<Pending> pending = new ArrayDeque<>();

	private Mode mode = Mode.AUTO;
	private double flySpeed;
	private long flyUntil;
	private boolean walking;
	private final WalkMap walkMap;
	private BlockPos exploredFrom;
	private long exploredAt;
	private BlockPos waypoint;
	private int unreachableTicks;
	/** Unit step in the direction the current line is being laid. */
	private int forwardX;
	private int forwardZ;
	private long ticks;
	private long index;
	private long placed;
	private int rejects;
	private double budget;
	private boolean outOfItems;
	private boolean toldToWalk;
	private final BitSet done = new BitSet();
	private final List<Long> missed = new ArrayList<>();
	/** The missed cells while going over them a second time, otherwise null. */
	private List<Long> secondPass;
	private final Map<BlockPos, Long> tried = new HashMap<>();
	private double bestDistance = Double.MAX_VALUE;
	private int stuckTicks;

	BuildJob(ClientLevel level, MarkPlan plan, int y, BlockItem item) {
		this.level = level;
		this.walkMap = new WalkMap(level);
		this.plan = plan;
		this.y = y;
		this.item = item;
	}

	/** @return true when the job is over */
	boolean tick(Minecraft client, LocalPlayer player, int blocksPerSecond, double flySpeed, Mode mode) {
		this.mode = mode;
		ticks++;
		this.flySpeed = flySpeed;
		budget = Math.min(budget + blocksPerSecond / 20.0, 1);

		if (!confirmPlaced(player)) {
			Chat.send("หยุดแล้ว: เซิร์ฟเวอร์ไม่ยอมให้วางตรงนี้ (อาจเป็นเขตที่ล็อกไว้ หรือวางกลางอากาศไม่ได้)", Chat.RED);
			return true;
		}

		skipFilled(player);

		if (index >= total()) {
			hover(player);

			if (!pending.isEmpty()) {
				return false;
			}

			if (secondPass == null && !missed.isEmpty()) {
				secondPass = new ArrayList<>(missed);
				missed.clear();
				index = 0;
				return false;
			}

			finish();
			return true;
		}

		BlockPos pos = cell(currentCell());
		findForward(currentCell());
		face(player, pos);

		// Lay blocks backwards: the block goes in front of the player, who retreats along the line.
		boolean canPlace = inReach(player, pos) && !insidePlayer(player, pos)
				&& (isBehind(player, pos) || stuckTicks > GIVE_UP_BACKWARDS_TICKS);
		boolean stayUp = canFly(player) && (mode == Mode.FLY || ticks < flyUntil);
		exploreOnFoot(player);
		BlockPos spot = stayUp ? null : standingSpot(player, pos);
		walking = spot != null;

		if (walking) {
			unreachableTicks = 0;
		}

		if (walking) {
			walkTo(player, spot);
		} else if (canFly(player)) {
			if (!player.getAbilities().mayfly && elytraNearlyBroken(player)) {
				Chat.send("หยุดแล้ว: Elytra ใกล้พัง ซ่อมก่อนแล้วสั่ง /mark y " + y + " ใหม่ จะทำต่อจากเดิม", Chat.RED);
				return true;
			}

			if (canSteer(player)) {
				moveTowards(player, pos);
			} else {
				takeOff(player);
			}
		} else if (!canPlace && mode == Mode.WALK) {
			if (isAirborne(player)) {
				return !land(player);
			}

			// Give the world a moment to load and the player to touch the ground before leaving anything out.
			if (player.onGround() && ++unreachableTicks > UNREACHABLE_TICKS) {
				skipUnreachable(player);

				if (placed == 0 && missed.size() >= plan.lineLength && (y > player.position().y + 5 || y < player.position().y - 4)) {
					Chat.send("หยุดแล้ว: เส้นที่ y=" + y + " สูงหรือต่ำเกินเอื้อมจากพื้นที่ยืน ให้เลือก /mark fly แทน", Chat.RED);
					return true;
				}
			}

			return false;
		} else if (!canPlace) {
			return walkTick(client, player);
		}

		// Not close enough yet, or standing in the way of the block.
		if (!canPlace) {
			skipWhenStuck(player, pos);
			return false;
		}

		bestDistance = Double.MAX_VALUE;
		stuckTicks = 0;

		if (budget < 1 || !selectItem(player)) {
			return false;
		}

		budget = 0;
		client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit(pos));

		// The client predicts the result; confirmPlaced checks later that the server agreed.
		pending.add(new Pending(currentCell(), pos, ticks));
		placed++;
		index++;
		return false;
	}

	private void finish() {
		if (placed == 0 && missed.isEmpty()) {
			Chat.send("ไม่ได้วางเลย เพราะที่ y=" + y + " มีบล็อกอยู่แล้วทุกช่อง ลอง /mark y " + (y + 1), Chat.RED);
			return;
		}

		Chat.send("เสร็จแล้ว! วางบล็อก " + placed + " ก้อน"
				+ (!missed.isEmpty() ? ", ข้ามเพราะวางไม่ได้ " + missed.size() + " ช่อง" + (mode == Mode.WALK ? " (เดินไม่ถึงให้ลอง /mark fly)" : "") : ""), Chat.GREEN);
	}

	/** Without flight the player walks, and any cell of any line that comes into reach is placed, nearest first. */
	private boolean walkTick(Minecraft client, LocalPlayer player) {
		if (!toldToWalk) {
			toldToWalk = true;
			Chat.send("ช่องต่อไปเดินไม่ถึง ใส่ Elytra แล้วม็อดจะบินไปเอง หรือเดินไปเองก็ได้ จะวางช่องที่เอื้อมถึงให้", Chat.YELLOW);
		}

		for (Iterator<Map.Entry<BlockPos, Long>> it = tried.entrySet().iterator(); it.hasNext();) {
			Map.Entry<BlockPos, Long> entry = it.next();

			if (ticks - entry.getValue() < CONFIRM_TICKS) continue;

			it.remove();

			if (distance(player, entry.getKey()) > SEE_DISTANCE) continue;

			if (level.getBlockState(entry.getKey()).canBeReplaced()) {
				placed--;
				rejects++;
			} else {
				rejects = 0;
			}
		}

		if (rejects >= MAX_WALK_REJECTS) {
			Chat.send("หยุดแล้ว: เซิร์ฟเวอร์ไม่ยอมให้วางตรงนี้ (อาจเป็นเขตที่ล็อกไว้ หรือวางกลางอากาศไม่ได้)", Chat.RED);
			return true;
		}

		if (ticks % 10 == 1) {
			scan(player);

			if (done.cardinality() >= plan.blockCount()) {
				finish();
				return true;
			}

			BlockPos next = cell(done.nextClearBit(0));
			player.sendOverlayMessage(Chat.text("เหลือ " + (plan.blockCount() - done.cardinality()) + " ช่อง | ไปที่ "
					+ next.getX() + " " + next.getY() + " " + next.getZ(), Chat.YELLOW));
		}

		if (budget < 1 || player.isUsingItem()) {
			return false;
		}

		BlockPos target = nearestInReach(player);

		if (target == null || !selectItem(player)) {
			return false;
		}

		budget = 0;
		client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit(target));
		tried.put(target, ticks);
		placed++;
		return false;
	}

	/** Remembers which nearby cells hold a block; cells still waiting for the server do not count yet. */
	private void scan(LocalPlayer player) {
		BlockPos center = player.blockPosition();

		if (Math.abs(center.getY() - y) > WALK_SCAN) return;

		for (int x = center.getX() - WALK_SCAN; x <= center.getX() + WALK_SCAN; x++) {
			for (int z = center.getZ() - WALK_SCAN; z <= center.getZ() + WALK_SCAN; z++) {
				long cellIndex = plan.indexOf(x, z);

				if (cellIndex < 0) continue;

				BlockPos pos = new BlockPos(x, y, z);
				done.set((int) cellIndex, !level.getBlockState(pos).canBeReplaced() && !tried.containsKey(pos));
			}
		}
	}

	private BlockPos nearestInReach(LocalPlayer player) {
		BlockPos center = player.blockPosition();
		BlockPos best = null;
		double bestSoFar = Double.MAX_VALUE;

		for (int x = center.getX() - WALK_REACH; x <= center.getX() + WALK_REACH; x++) {
			for (int z = center.getZ() - WALK_REACH; z <= center.getZ() + WALK_REACH; z++) {
				if (plan.indexOf(x, z) < 0) continue;

				BlockPos pos = new BlockPos(x, y, z);
				double away = distance(player, pos);

				if (away < bestSoFar && inReach(player, pos) && !tried.containsKey(pos)
						&& !insidePlayer(player, pos) && level.getBlockState(pos).canBeReplaced()) {
					best = pos;
					bestSoFar = away;
				}
			}
		}

		return best;
	}

	/** The game refuses to place a block where the player is standing. */
	private static boolean insidePlayer(LocalPlayer player, BlockPos pos) {
		Vec3 feet = player.position();
		return Math.abs(feet.x - pos.getX() - 0.5) < 0.81 && Math.abs(feet.z - pos.getZ() - 0.5) < 0.81
				&& feet.y < pos.getY() + 1 && feet.y + height(player) > pos.getY();
	}

	/** Notes blocks the server did not accept and carries on. Returns false when nothing is accepted. */
	private boolean confirmPlaced(LocalPlayer player) {
		while (!pending.isEmpty() && ticks - pending.peek().tick() >= CONFIRM_TICKS) {
			Pending oldest = pending.poll();

			if (distance(player, oldest.pos()) > SEE_DISTANCE || !level.getBlockState(oldest.pos()).canBeReplaced()) {
				rejects = 0;
				continue;
			}

			placed--;
			missed.add(oldest.index());

			if (++rejects >= MAX_REFUSED_IN_A_ROW) {
				return false;
			}
		}

		return true;
	}

	/** Never overwrites existing blocks. Only looks nearby, where chunks are certainly loaded. */
	private void skipFilled(LocalPlayer player) {
		while (index < total()) {
			BlockPos pos = cell(currentCell());

			if (distance(player, pos) > SEE_DISTANCE || level.getBlockState(pos).canBeReplaced()) {
				return;
			}

			index++;
		}
	}

	private long total() {
		return secondPass == null ? plan.blockCount() : secondPass.size();
	}

	private long currentCell() {
		return secondPass == null ? index : secondPass.get((int) index);
	}

	private BlockPos cell(long i) {
		MarkPlan.Cell cell = plan.blockCell(i);
		return new BlockPos(cell.x(), y, cell.z());
	}

	private static double distance(LocalPlayer player, BlockPos pos) {
		return player.position().distanceTo(new Vec3(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5));
	}

	/**
	 * Clicks a neighbouring block when there is one, otherwise the empty cell itself.
	 * Below and above come first so logs stand upright on a floor or under a ceiling, then the previous block of the line.
	 */
	private BlockHitResult hit(BlockPos pos) {
		findForward(plan.indexOf(pos.getX(), pos.getZ()));
		Direction along = forwardX > 0 ? Direction.EAST : forwardX < 0 ? Direction.WEST
				: forwardZ > 0 ? Direction.SOUTH : forwardZ < 0 ? Direction.NORTH : Direction.UP;

		// Each face points from the neighbour to the new block.
		Direction[] faces = {Direction.UP, Direction.DOWN, along, along.getOpposite(),
				Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST};

		for (Direction face : faces) {
			BlockPos neighbour = new BlockPos(pos.getX() - face.getStepX(), pos.getY() - face.getStepY(), pos.getZ() - face.getStepZ());
			BlockState state = level.getBlockState(neighbour);

			if (state.isCollisionShapeFullBlock(level, neighbour) && !state.hasBlockEntity()) {
				return new BlockHitResult(facePoint(pos, face), face, neighbour, false);
			}
		}

		// Nothing to attach to: place in the air, turned the same way as the blocks that will follow.
		return new BlockHitResult(facePoint(pos, along), along, pos, false);
	}

	/** The point where the neighbour touches the new block; low on the sides, so slabs become bottom slabs. */
	private static Vec3 facePoint(BlockPos pos, Direction face) {
		double height = face.getStepY() == 0 ? 0.3 : 0.5 - face.getStepY() * 0.5;
		return new Vec3(pos.getX() + 0.5 - face.getStepX() * 0.5, pos.getY() + height, pos.getZ() + 0.5 - face.getStepZ() * 0.5);
	}

	private boolean inReach(LocalPlayer player, BlockPos pos) {
		Vec3 target = new Vec3(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
		return player.getEyePosition().distanceTo(target) <= player.blockInteractionRange() - 0.2;
	}

	private boolean selectItem(LocalPlayer player) {
		Inventory inventory = player.getInventory();

		if (matches(player.getMainHandItem())) {
			outOfItems = false;
			return true;
		}

		for (int slot = 0; slot < 9; slot++) {
			if (matches(inventory.getItem(slot))) {
				inventory.setSelectedSlot(slot);
				outOfItems = false;
				return true;
			}
		}

		if (!outOfItems) {
			outOfItems = true;
			Chat.send("ไม่มี " + Chat.nameOf(item) + " ในแถบ 1-9 ใส่เพิ่มแล้วจะทำต่อเอง หรือพิมพ์ /mark stop", Chat.RED);
		}

		return false;
	}

	private boolean matches(ItemStack stack) {
		return !stack.isEmpty() && stack.getItem() == item;
	}

	/** Creative-style flight granted by the server, or an open elytra. */
	private static boolean canSteer(LocalPlayer player) {
		return player.getAbilities().mayfly || player.isFallFlying();
	}

	private void findForward(long cellIndex) {
		forwardX = 0;
		forwardZ = 0;

		if (plan.lineLength > 1) {
			long lineStart = cellIndex / plan.lineLength * plan.lineLength;
			MarkPlan.Cell first = plan.blockCell(lineStart);
			MarkPlan.Cell second = plan.blockCell(lineStart + 1);
			forwardX = second.x() - first.x();
			forwardZ = second.z() - first.z();
		}
	}

	/** True when the player has already moved past the cell, so the block is in front of their face. */
	private boolean isBehind(LocalPlayer player, BlockPos pos) {
		Vec3 feet = player.position();
		double past = (feet.x - pos.getX() - 0.5) * forwardX + (feet.z - pos.getZ() - 0.5) * forwardZ;
		return past > 0.4 || forwardX == 0 && forwardZ == 0;
	}

	/** Turns smoothly to look back along the line and at the height of the block. */
	private void face(LocalPlayer player, BlockPos pos) {
		if (forwardX == 0 && forwardZ == 0) {
			return;
		}

		float yaw = (float) Math.toDegrees(Math.atan2(forwardX, -forwardZ));
		float turn = ((yaw - player.getYRot()) % 360 + 540) % 360 - 180;
		player.setYRot(player.getYRot() + Math.max(-TURN_SPEED, Math.min(TURN_SPEED, turn)));

		Vec3 eye = player.getEyePosition();
		double flat = Math.max(1, Math.abs((eye.x - pos.getX() - 0.5) * forwardX + (eye.z - pos.getZ() - 0.5) * forwardZ));
		float pitch = (float) Math.toDegrees(Math.atan2(eye.y - pos.getY() - 0.5, flat));
		float tilt = Math.max(-60, Math.min(60, pitch)) - player.getXRot();
		player.setXRot(player.getXRot() + Math.max(-TURN_SPEED, Math.min(TURN_SPEED, tilt)));
	}

	private boolean canFly(LocalPlayer player) {
		return mode != Mode.WALK && hasWings(player);
	}

	static boolean hasWings(LocalPlayer player) {
		return canSteer(player) || player.getItemBySlot(EquipmentSlot.CHEST).getItem() == Items.ELYTRA;
	}

	/** Jumps, then opens the elytra in the air, like pressing jump twice. */
	private static void takeOff(LocalPlayer player) {
		if (player.onGround()) {
			player.jumpFromGround();
		} else if (player.tryToStartFallFlying()) {
			player.connection.send(new ServerboundPlayerCommandPacket(player, ServerboundPlayerCommandPacket.Action.START_FALL_FLYING));
		}
	}

	/** The nearest place on solid ground, beside the lines or on the part still to be laid, from which the block can be reached. */
	private BlockPos standingSpot(LocalPlayer player, BlockPos target) {
		boolean airborne = isAirborne(player);

		if (!airborne && exploredFrom == null) {
			return null;
		}

		if (distance(player, target) > (airborne ? SEE_DISTANCE : WalkMap.RADIUS - 4)) {
			// Too far to pick a place yet. Fly if possible, otherwise walk as close as the ground allows.
			return airborne || canFly(player) ? null : walkMap.closestTo(target);
		}

		Vec3 aim = new Vec3(target.getX() + 0.5, target.getY(), target.getZ() + 0.5);
		double reach = player.blockInteractionRange() - 0.6;
		Vec3 ideal = new Vec3(target.getX() + 0.5 + forwardX * BACK_OFF, player.position().y, target.getZ() + 0.5 + forwardZ * BACK_OFF);
		BlockPos best = null;
		double bestSoFar = Double.MAX_VALUE;

		for (int x = target.getX() - 3; x <= target.getX() + 3; x++) {
			for (int z = target.getZ() - 3; z <= target.getZ() + 3; z++) {
				if (plan.indexOf(x, z) >= 0 && !isAheadOnLine(x, z, target)) continue;

				for (int feetY = target.getY() - 5; feetY <= target.getY() + 1; feetY++) {
					Vec3 feet = new Vec3(x + 0.5, feetY, z + 0.5);

					if (new Vec3(x + 0.5, feetY + 1.62, z + 0.5).distanceTo(aim) > reach) continue;

					double away = ideal.distanceTo(feet);
					BlockPos pos = new BlockPos(x, feetY, z);

					if (away < bestSoFar && (airborne ? walkMap.canStand(pos) : walkMap.isReachable(pos)) && openUpTo(pos, target.getY()) && noWallBetween(pos, target)) {
						best = pos;
						bestSoFar = away;
					}
				}
			}
		}

		return best;
	}

	private boolean isAheadOnLine(int x, int z, BlockPos target) {
		int aheadX = x - target.getX();
		int aheadZ = z - target.getZ();
		int ahead = aheadX * forwardX + aheadZ * forwardZ;
		return ahead >= BACK_OFF && aheadX == ahead * forwardX && aheadZ == ahead * forwardZ;
	}

	private static boolean isAirborne(LocalPlayer player) {
		return player.isFallFlying() || player.getAbilities().flying;
	}

	private void exploreOnFoot(LocalPlayer player) {
		if (isAirborne(player) || !player.onGround()) {
			return;
		}

		Vec3 feet = player.position();
		// Slightly raised, so feet on farmland or a path count as standing above it.
		BlockPos here = new BlockPos((int) Math.floor(feet.x), (int) Math.floor(feet.y + 0.2), (int) Math.floor(feet.z));

		if (!here.equals(exploredFrom) || ticks - exploredAt >= EXPLORE_TICKS) {
			walkMap.explore(here);
			exploredFrom = here;
			exploredAt = ticks;
		}
	}

	/** Comes straight down to start walking. Returns false when there is no floor to land on. */
	private boolean land(LocalPlayer player) {
		Vec3 feet = player.position();

		for (int down = 0; down <= 64; down++) {
			BlockPos below = new BlockPos((int) Math.floor(feet.x), (int) Math.floor(feet.y) - down, (int) Math.floor(feet.z));

			if (!isOpen(below, 0)) {
				if (player.getAbilities().flying && down <= 1) {
					player.getAbilities().flying = false;
					player.onUpdateAbilities();
				} else {
					player.setDeltaMovement(new Vec3(0, -LANDING_SPEED, 0));
				}

				return true;
			}

			if (!isSafe(below, 0)) break;
		}

		Chat.send("หยุดแล้ว: ข้างล่างไม่มีพื้นให้ลง ไปยืนบนพื้นก่อนแล้วสั่ง /mark y " + y + " ใหม่", Chat.RED);
		return false;
	}

	/** No floor or roof between the player's head and the height of the line. */
	private boolean openUpTo(BlockPos feet, int lineY) {
		for (int blockY = feet.getY() + 2; blockY <= lineY; blockY++) {
			if (!isOpen(feet, blockY - feet.getY())) return false;
		}

		return true;
	}

	private boolean noWallBetween(BlockPos feet, BlockPos target) {
		double dx = target.getX() - feet.getX();
		double dz = target.getZ() - feet.getZ();
		int steps = (int) Math.max(Math.abs(dx), Math.abs(dz));

		for (int i = 1; i < steps; i++) {
			BlockPos between = new BlockPos(feet.getX() + (int) Math.round(dx * i / steps), feet.getY(), feet.getZ() + (int) Math.round(dz * i / steps));

			if (!isOpen(between, 1)) return false;
		}

		return true;
	}

	private boolean isSafe(BlockPos pos, int up) {
		BlockPos other = new BlockPos(pos.getX(), pos.getY() + up, pos.getZ());
		return isOpen(pos, up) && level.getBlockState(other).getFluidState().isEmpty();
	}

	private void walkTo(LocalPlayer player, BlockPos spot) {
		if (!isAirborne(player)) {
			if (player.onGround() || waypoint == null) {
				waypoint = walkMap.nextTowards(spot, player.position());
			}

			spot = waypoint;
		}

		Vec3 delta = new Vec3(spot.getX() + 0.5, spot.getY(), spot.getZ() + 0.5).subtract(player.position());
		double flat = Math.sqrt(delta.x * delta.x + delta.z * delta.z);

		if (player.isFallFlying() || player.getAbilities().flying) {
			// Come down gently next to the line; touching the ground closes the elytra.
			if (player.getAbilities().flying && flat < 0.5 && delta.y > -0.6) {
				player.getAbilities().flying = false;
				player.onUpdateAbilities();
				return;
			}

			double length = delta.length();
			Vec3 step = length > LANDING_SPEED ? delta.scale(LANDING_SPEED / length) : delta;

			if (flat > 0.5 && (player.horizontalCollision || wallAhead(player, delta, flat))) {
				step = new Vec3(0, LANDING_SPEED, 0);
			} else if (flat <= 0.5) {
				step = new Vec3(delta.x * 0.5, -LANDING_SPEED, delta.z * 0.5);
			}

			player.setDeltaMovement(step);
			return;
		}

		if (flat < 0.1) {
			return;
		}

		if (!groundAhead(player, delta, flat)) {
			// Stop dead at the edge instead of sliding over it.
			player.setDeltaMovement(new Vec3(0, player.getDeltaMovement().y, 0));

			// A hole, water or lava in the way.
			if (canFly(player)) {
				flyUntil = ticks + WALK_AGAIN_TICKS;
			}

			return;
		}

		double speed = Math.min(WALK_SPEED, flat);
		player.setDeltaMovement(new Vec3(delta.x / flat * speed, player.getDeltaMovement().y, delta.z / flat * speed));

		if (player.horizontalCollision && player.onGround() && delta.y > 0.6) {
			player.jumpFromGround();
		}
	}

	/** Looks a little over one block ahead for a floor close below; deep holes, water and lava do not count. */
	private boolean groundAhead(LocalPlayer player, Vec3 delta, double flat) {
		Vec3 feet = player.position();
		double dirX = delta.x / flat;
		double dirZ = delta.z / flat;

		for (double ahead = 0.3; ahead <= 1.2; ahead += 0.3) {
			if (!hasFloor(feet.x + dirX * ahead, feet.y, feet.z + dirZ * ahead)) return false;
		}

		return true;
	}

	private boolean hasFloor(double x, double feetY, double z) {
		BlockPos at = new BlockPos((int) Math.floor(x), (int) Math.floor(feetY + 0.01), (int) Math.floor(z));

		for (int down = 0; down <= 4; down++) {
			if (!isOpen(at, -down)) return true;
			if (!isSafe(at, -down)) return false;
		}

		return false;
	}

	private static boolean elytraNearlyBroken(LocalPlayer player) {
		ItemStack chest = player.getItemBySlot(EquipmentSlot.CHEST);
		return chest.isDamageableItem() && chest.getMaxDamage() - chest.getDamageValue() <= MIN_ELYTRA_DURABILITY;
	}

	private void hover(LocalPlayer player) {
		if (canSteer(player)) {
			player.setDeltaMovement(new Vec3(0, 0, 0));
		}
	}

	private void moveTowards(LocalPlayer player, BlockPos pos) {
		if (player.getAbilities().mayfly && !player.getAbilities().flying) {
			player.getAbilities().flying = true;
			player.onUpdateAbilities();
		}

		// Hover past the block, over the part of the line that is still empty.
		BlockPos block = pos;

		for (int past = 1; past <= BACK_OFF; past++) {
			BlockPos hoverAt = new BlockPos(block.getX() + forwardX * past, block.getY(), block.getZ() + forwardZ * past);

			// Do not back into or behind a wall.
			if (!roomBeside(player, hoverAt, true) && !roomBeside(player, hoverAt, false)) {
				break;
			}

			pos = hoverAt;
		}

		boolean below = flyBelow(player, pos);
		Vec3 goal = new Vec3(pos.getX() + 0.5, below ? pos.getY() - height(player) - 0.5 : pos.getY() + 2, pos.getZ() + 0.5);
		Vec3 delta = goal.subtract(player.position());
		double flat = Math.sqrt(delta.x * delta.x + delta.z * delta.z);

		// Keep clear of the line until nearly at the target, then close in on it.
		boolean closingIn = below ? delta.y > 0 : delta.y < 0;
		Vec3 wanted = flat > 0.5 && closingIn ? new Vec3(delta.x, 0, delta.z) : delta;
		double distance = wanted.length();
		Vec3 step = distance > flySpeed ? wanted.scale(flySpeed / distance) : wanted;

		// Go around terrain before reaching it: hitting a wall with an elytra hurts.
		if (player.horizontalCollision || wallAhead(player, delta, flat)) {
			// Over the top, or underneath when flying below the line.
			step = new Vec3(0, below && delta.y < 0.3 ? -0.4 : 0.4, 0);
		}

		// The glide keeps some speed of its own, so slow down early when something solid is close ahead.
		if (player.isFallFlying() && step.length() > LANDING_SPEED && wallAhead(player, step, Math.max(0.01, Math.sqrt(step.x * step.x + step.z * step.z)))) {
			step = step.scale(LANDING_SPEED / step.length());
		}

		player.setDeltaMovement(step);
	}

	/** Under a ceiling there is no room above the line, so fly underneath it. */
	private boolean flyBelow(LocalPlayer player, BlockPos pos) {
		boolean roomAbove = roomBeside(player, pos, true);
		boolean roomBelow = roomBeside(player, pos, false);
		return roomBelow && (!roomAbove || player.position().y < pos.getY() - 0.5);
	}

	private boolean roomBeside(LocalPlayer player, BlockPos pos, boolean above) {
		int side = above ? 1 : -1;
		int tall = player.isFallFlying() ? 1 : 2;
		return isOpen(pos, side) && isOpen(pos, side * 2) && isOpen(pos, side * (1 + tall));
	}

	private boolean isOpen(BlockPos pos, int up) {
		BlockPos other = new BlockPos(pos.getX(), pos.getY() + up, pos.getZ());
		return level.getBlockState(other).getCollisionShape(level, other).isEmpty();
	}

	private static double height(LocalPlayer player) {
		return player.isFallFlying() ? 0.6 : 1.8;
	}

	/** Walking only: leaves out cells that cannot be reached from any solid ground. */
	private void skipUnreachable(LocalPlayer player) {
		for (int n = 0; n < 64 && index < total(); n++) {
			BlockPos pos = cell(currentCell());

			if (level.getBlockState(pos).canBeReplaced()) {
				findForward(currentCell());

				if (standingSpot(player, pos) != null) return;

				missed.add(currentCell());
			}

			index++;
		}
	}

	private void skipWhenStuck(LocalPlayer player, BlockPos pos) {
		double length = distance(player, pos);

		if (length < bestDistance - 0.1) {
			bestDistance = length;
			stuckTicks = 0;
		} else if (++stuckTicks > STUCK_TICKS && walking && canFly(player)) {
			// Something blocks the way on foot, so fly for a while.
			flyUntil = ticks + WALK_AGAIN_TICKS;
			bestDistance = Double.MAX_VALUE;
			stuckTicks = 0;
		} else if (stuckTicks > STUCK_TICKS) {
			missed.add(currentCell());
			index++;

			bestDistance = Double.MAX_VALUE;
			stuckTicks = 0;
		}
	}

	private boolean wallAhead(LocalPlayer player, Vec3 delta, double flat) {
		if (flat < 0.3) {
			return false;
		}

		Vec3 feet = player.position();
		double reach = Math.min(flat, flySpeed * 3 + 1);

		for (double d = 0.5; d <= reach; d += 0.5) {
			int x = (int) Math.floor(feet.x + delta.x / flat * d);
			int z = (int) Math.floor(feet.z + delta.z / flat * d);

			for (int blockY = (int) Math.floor(feet.y); blockY < feet.y + height(player); blockY++) {
				BlockPos pos = new BlockPos(x, blockY, z);

				if (!level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()) {
					return true;
				}
			}
		}

		return false;
	}
}

package com.markline;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;

import java.util.Locale;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/** Client-only: works on any server without installing anything there. */
public final class MarkLineMod implements ClientModInitializer {
	private static final long MAX_BLOCKS = 1_000_000;

	private static final BlockPos[] POINTS = new BlockPos[2];
	private static final ClientLevel[] LEVELS = new ClientLevel[2];
	private static MarkPlan.Dir direction;
	private static BuildJob.Mode mode;
	private static int blocksPerSecond = 20;
	private static double flySpeed = 0.977;
	private static BuildJob job;

	@Override
	public void onInitializeClient() {
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, buildContext) -> register(dispatcher));
		ClientTickEvents.END_CLIENT_TICK.register(MarkLineMod::tick);
	}

	private static void register(CommandDispatcher<FabricClientCommandSource> dispatcher) {
		LiteralArgumentBuilder<FabricClientCommandSource> mark = literal("mark");
		mark.then(literal("1").executes(c -> setPoint(c.getSource().getPlayer(), c.getSource().getLevel(), 0)));
		mark.then(literal("2").executes(c -> setPoint(c.getSource().getPlayer(), c.getSource().getLevel(), 1)));

		for (MarkPlan.Dir dir : MarkPlan.Dir.values()) {
			mark.then(literal(dir.name().toLowerCase(Locale.ROOT)).executes(c -> setDirection(dir)));
		}

		mark.then(literal("y").then(argument("y", IntegerArgumentType.integer())
				.executes(c -> start(c.getSource().getPlayer(), c.getSource().getLevel(), IntegerArgumentType.getInteger(c, "y")))));
		mark.then(literal("speed").then(argument("blocks", IntegerArgumentType.integer(1, 20))
				.executes(c -> setSpeed(IntegerArgumentType.getInteger(c, "blocks")))));
		mark.then(literal("walk").executes(c -> setMode(BuildJob.Mode.WALK)));
		mark.then(literal("auto").executes(c -> setMode(BuildJob.Mode.AUTO)));
		mark.then(literal("fly").executes(c -> setMode(BuildJob.Mode.FLY)).then(argument("speed", DoubleArgumentType.doubleArg(0.1, 2))
				.executes(c -> setFlySpeed(DoubleArgumentType.getDouble(c, "speed")))));
		mark.then(literal("stop").executes(c -> stop()));
		dispatcher.register(mark);
	}

	private static int fail(String message) {
		Chat.send(message, Chat.RED);
		return 0;
	}

	private static int setPoint(LocalPlayer player, ClientLevel level, int which) {
		BlockPos pos = player.blockPosition();
		POINTS[which] = pos;
		LEVELS[which] = level;
		direction = null;
		Chat.send("จุด " + (which + 1) + " = " + pos.getX() + " " + pos.getY() + " " + pos.getZ(), Chat.GREEN);

		if (!ready()) {
			Chat.send("ไปอีกมุมแล้วพิมพ์ /mark " + (which == 0 ? 2 : 1), Chat.YELLOW);
			return 1;
		}

		Chat.show(Chat.text("[Mark] เลือกทิศ:", Chat.YELLOW)
				.append(Chat.button("North", "/mark north"))
				.append(Chat.button("South", "/mark south"))
				.append(Chat.button("East", "/mark east"))
				.append(Chat.button("West", "/mark west")));
		return 1;
	}

	private static boolean ready() {
		return POINTS[0] != null && POINTS[1] != null && LEVELS[0] == LEVELS[1];
	}

	private static int setDirection(MarkPlan.Dir dir) {
		if (!ready()) {
			return fail("เลือก /mark 1 และ /mark 2 ในมิติเดียวกันก่อน");
		}

		if (job != null) return fail("กำลังวางอยู่ พิมพ์ /mark stop ก่อน");

		direction = dir;
		mode = null;
		Chat.send("ทิศ " + dir + " แล้ว", Chat.GREEN);
		askMode();
		return 1;
	}

	private static void askMode() {
		Chat.show(Chat.text("[Mark] จะวางแบบไหน:", Chat.YELLOW)
				.append(Chat.button("บินวาง", "/mark fly"))
				.append(Chat.button("เดินวาง", "/mark walk"))
				.append(Chat.button("อัตโนมัติ", "/mark auto")));
	}

	private static int setMode(BuildJob.Mode chosen) {
		String name = switch (chosen) {
			case FLY -> "บินวาง";
			case WALK -> "เดินวาง";
			case AUTO -> "อัตโนมัติ (เดินถึงให้เดิน ไม่ถึงให้บิน)";
		};

		if (job != null) {
			mode = chosen;
			Chat.send("เปลี่ยนเป็น " + name, Chat.GREEN);
			return 1;
		}

		if (!ready() || direction == null) {
			return fail("เลือก /mark 1, /mark 2 และทิศก่อน");
		}

		mode = chosen;
		int feet = POINTS[0].getY();
		Chat.send("เลือก " + name + " แล้ว ถือบล็อกที่จะวางไว้มือหลัก", Chat.GREEN);
		Chat.show(Chat.text("[Mark] วางที่ y เท่าไหร่:", Chat.YELLOW)
				.append(Chat.button("y=" + feet + " วางบนพื้น", "/mark y " + feet))
				.append(Chat.button("y=" + (feet - 1) + " ระดับเดียวกับพื้น", "/mark y " + (feet - 1)))
				.append(Chat.input("พิมพ์เอง", "/mark y ")));
		return 1;
	}

	private static int start(LocalPlayer player, ClientLevel level, int y) {
		if (job != null) return fail("กำลังวางอยู่ พิมพ์ /mark stop ก่อน");
		if (!ready()) return fail("เลือก /mark 1 และ /mark 2 ในมิติเดียวกันก่อน");
		if (direction == null) return fail("เลือกทิศก่อน เช่น /mark north");
		if (mode == null) {
			askMode();
			return fail("เลือกก่อนว่าจะบินหรือเดิน");
		}

		if (mode == BuildJob.Mode.FLY && !BuildJob.hasWings(player)) {
			return fail("บินไม่ได้ ใส่ Elytra ก่อน หรือเลือก /mark walk");
		}

		if (LEVELS[0] != level) return fail("คุณเปลี่ยนมิติหรือเข้าเกมใหม่แล้ว เลือกจุดใหม่อีกครั้ง");
		if (player.isSpectator()) return fail("ใช้ในโหมด Spectator ไม่ได้");

		BlockPos a = POINTS[0];
		BlockPos b = POINTS[1];

		if (!level.isInsideBuildHeight(new BlockPos(a.getX(), y, a.getZ()))) {
			return fail("y=" + y + " อยู่นอกความสูงของโลก");
		}

		BlockItem item = placeable(player.getMainHandItem());

		if (item == null) return fail("ถือบล็อกที่จะวางไว้มือหลักก่อน (ใช้ประตูหรือบล็อกที่เก็บของไม่ได้)");

		MarkPlan plan = new MarkPlan(a.getX(), a.getZ(), b.getX(), b.getZ(), direction);

		if (plan.blockCount() > MAX_BLOCKS) {
			return fail("พื้นที่ใหญ่เกินไป: " + plan.blockCount() + " บล็อก (สูงสุด " + MAX_BLOCKS + ")");
		}

		job = new BuildJob(level, plan, y, item);
		Chat.send("เริ่ม! " + plan.lineCount + " เส้น ยาวเส้นละ " + plan.lineLength + " ที่ y=" + y
				+ " ใช้ " + Chat.nameOf(item) + " ไม่เกิน " + plan.blockCount()
				+ " (อย่างน้อย " + (plan.blockCount() / blocksPerSecond + 1) + " วินาที)", Chat.GREEN);
		Chat.show(Chat.text("[Mark]", Chat.YELLOW).append(Chat.button("หยุด", "/mark stop")));
		return 1;
	}

	/** Multi-part blocks and containers cannot be laid safely one cell at a time. */
	private static BlockItem placeable(ItemStack stack) {
		if (!(stack.getItem() instanceof BlockItem item)) {
			return null;
		}

		BlockState state = item.getBlock().defaultBlockState();

		if (state.hasBlockEntity()
				|| state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
				|| state.hasProperty(BlockStateProperties.BED_PART)) {
			return null;
		}

		return item;
	}

	private static int setSpeed(int speed) {
		blocksPerSecond = speed;
		Chat.send("ความเร็ว " + speed + " บล็อก/วินาที", Chat.GREEN);
		return 1;
	}

	private static int setFlySpeed(double speed) {
		flySpeed = speed;
		Chat.send("ความเร็วบิน " + speed + " (" + Math.round(speed * 20) + " บล็อก/วินาที)", Chat.GREEN);
		return 1;
	}

	private static int stop() {
		if (job == null) return fail("ไม่มีงานที่กำลังทำอยู่");

		job = null;
		Chat.send("หยุดแล้ว", Chat.YELLOW);
		return 1;
	}

	private static void tick(Minecraft client) {
		if (client.level == null || client.player == null) {
			// Left the world: forget everything so the old level can be freed.
			POINTS[0] = POINTS[1] = null;
			LEVELS[0] = LEVELS[1] = null;
			direction = null;
			mode = null;
			job = null;
			return;
		}

		if (job == null || client.isPaused()) return;

		if (!client.player.isAlive() || client.player.isSpectator() || client.level != job.level) {
			job = null;
			Chat.send("หยุดงาน เพราะตาย เปลี่ยนมิติ หรือเปลี่ยนโหมด", Chat.RED);
		} else if (job.tick(client, client.player, blocksPerSecond, flySpeed, mode)) {
			job = null;
		}
	}
}

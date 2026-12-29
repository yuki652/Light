package com.markline;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

public final class MarkLineMod implements ModInitializer {
	private static final long MAX_BLOCKS = 1_000_000;
	private static final int DEFAULT_SPEED = 1;
	private static final int MAX_SPEED = 20;

	private static final class Session {
		final BlockPos[] points = new BlockPos[2];
		final ServerLevel[] levels = new ServerLevel[2];
		MarkPlan.Dir dir;
		int speed = DEFAULT_SPEED;
		BuildJob job;
	}

	private static final Map<UUID, Session> SESSIONS = new HashMap<>();

	@Override
	public void onInitialize() {
		CommandRegistrationCallback.EVENT.register((dispatcher, buildContext, selection) -> register(dispatcher));
		ServerTickEvents.END_SERVER_TICK.register(MarkLineMod::tick);
		ServerPlayConnectionEvents.DISCONNECT.register((listener, server) -> {
			Session session = SESSIONS.remove(listener.player.getUUID());

			if (session != null && session.job != null) {
				session.job.restoreFlight(listener.player);
			}
		});
	}

	private static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		// Free to use in singleplayer; on a dedicated server only operators may use it.
		// The game also tests this with a dummy source that has no server while a player joins.
		Predicate<CommandSourceStack> operator = Commands.hasPermission(Commands.LEVEL_GAMEMASTERS);

		LiteralArgumentBuilder<CommandSourceStack> mark = literal("mark")
				.requires(source -> source.getServer() == null || source.getServer().isSingleplayer() || operator.test(source));

		mark.then(literal("1").executes(c -> setPoint(c.getSource().getPlayerOrException(), c.getSource().getLevel(), 0)));
		mark.then(literal("2").executes(c -> setPoint(c.getSource().getPlayerOrException(), c.getSource().getLevel(), 1)));

		for (MarkPlan.Dir dir : MarkPlan.Dir.values()) {
			mark.then(literal(dir.name().toLowerCase(Locale.ROOT))
					.executes(c -> setDirection(c.getSource().getPlayerOrException(), dir)));
		}

		mark.then(literal("y").then(argument("y", IntegerArgumentType.integer())
				.executes(c -> start(c.getSource().getPlayerOrException(), c.getSource().getLevel(), IntegerArgumentType.getInteger(c, "y")))));
		mark.then(literal("speed").then(argument("blocks", IntegerArgumentType.integer(1, MAX_SPEED))
				.executes(c -> setSpeed(c.getSource().getPlayerOrException(), IntegerArgumentType.getInteger(c, "blocks")))));
		mark.then(literal("stop").executes(c -> stop(c.getSource().getPlayerOrException())));

		dispatcher.register(mark);
	}

	private static Session session(ServerPlayer player) {
		return SESSIONS.computeIfAbsent(player.getUUID(), id -> new Session());
	}

	private static int fail(ServerPlayer player, String message) {
		Chat.send(player, message, Chat.RED);
		return 0;
	}

	private static int setPoint(ServerPlayer player, ServerLevel level, int which) {
		Session session = session(player);
		BlockPos pos = player.blockPosition();
		session.points[which] = pos;
		session.levels[which] = level;
		session.dir = null;
		Chat.send(player, "จุด " + (which + 1) + " = " + pos.getX() + " " + pos.getY() + " " + pos.getZ(), Chat.GREEN);

		if (session.points[0] == null || session.points[1] == null) {
			Chat.send(player, "ไปอีกมุมแล้วพิมพ์ /mark " + (which == 0 ? 2 : 1), Chat.YELLOW);
			return 1;
		}

		if (session.levels[0] != session.levels[1]) {
			return fail(player, "สองจุดอยู่คนละมิติกัน เลือกใหม่ให้อยู่มิติเดียวกัน");
		}

		player.sendSystemMessage(Chat.text("[Mark] เลือกทิศ:", Chat.YELLOW)
				.append(Chat.button("North", "/mark north"))
				.append(Chat.button("South", "/mark south"))
				.append(Chat.button("East", "/mark east"))
				.append(Chat.button("West", "/mark west")));
		return 1;
	}

	private static boolean ready(Session session) {
		return session.points[0] != null && session.points[1] != null && session.levels[0] == session.levels[1];
	}

	private static int setDirection(ServerPlayer player, MarkPlan.Dir dir) {
		Session session = session(player);

		if (!ready(session)) {
			return fail(player, "เลือก /mark 1 และ /mark 2 ในมิติเดียวกันก่อน");
		}

		session.dir = dir;
		int feet = session.points[0].getY();
		Chat.send(player, "ทิศ " + dir + " แล้ว ถือบล็อกที่จะปูไว้มือหลัก (ไฟไว้มือรอง ถ้าไม่ถือจะใช้ Torch)", Chat.GREEN);
		player.sendSystemMessage(Chat.text("[Mark] วางที่ y เท่าไหร่:", Chat.YELLOW)
				.append(Chat.button("y=" + (feet - 1) + " ใต้เท้าจุด 1", "/mark y " + (feet - 1)))
				.append(Chat.button("y=" + feet, "/mark y " + feet))
				.append(Chat.input("พิมพ์เอง", "/mark y ")));
		return 1;
	}

	private static int start(ServerPlayer player, ServerLevel level, int y) {
		Session session = session(player);

		if (session.job != null) return fail(player, "กำลังวางอยู่ พิมพ์ /mark stop ก่อน");
		if (!ready(session)) return fail(player, "เลือก /mark 1 และ /mark 2 ในมิติเดียวกันก่อน");
		if (session.dir == null) return fail(player, "เลือกทิศก่อน เช่น /mark north");
		if (session.levels[0] != level) return fail(player, "คุณอยู่คนละมิติกับจุดที่เลือกไว้");
		if (player.isSpectator()) return fail(player, "ใช้ในโหมด Spectator ไม่ได้");

		BlockPos a = session.points[0];
		BlockPos b = session.points[1];

		if (!level.isInsideBuildHeight(new BlockPos(a.getX(), y, a.getZ()))) {
			return fail(player, "y=" + y + " อยู่นอกความสูงของโลก");
		}

		BlockItem floor = placeable(player.getMainHandItem());

		if (floor == null) return fail(player, "ถือบล็อกที่จะปูไว้มือหลักก่อน (ใช้ประตูหรือบล็อกที่เก็บของไม่ได้)");

		BlockItem light = placeable(player.getOffhandItem());

		if (light == null) light = (BlockItem) Items.TORCH;

		MarkPlan plan = new MarkPlan(a.getX(), a.getZ(), b.getX(), b.getZ(), session.dir);

		if (plan.blockCount() > MAX_BLOCKS) {
			return fail(player, "พื้นที่ใหญ่เกินไป: " + plan.blockCount() + " บล็อก (สูงสุด " + MAX_BLOCKS + ")");
		}

		session.job = new BuildJob(player, level, plan, y, floor, light);
		long seconds = (plan.blockCount() * 2) / (session.speed * 20L) + 1;
		Chat.send(player, "เริ่ม! " + plan.lineCount + " เส้น ยาวเส้นละ " + plan.lineLength + " ที่ y=" + y
				+ " ใช้ " + Chat.nameOf(floor) + " ไม่เกิน " + plan.blockCount()
				+ ", " + Chat.nameOf(light) + " ไม่เกิน " + plan.lightCount()
				+ " (ประมาณ " + seconds + " วินาที)", Chat.GREEN);
		player.sendSystemMessage(Chat.text("[Mark]", Chat.YELLOW).append(Chat.button("หยุด", "/mark stop")));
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

	private static int setSpeed(ServerPlayer player, int speed) {
		session(player).speed = speed;
		Chat.send(player, "ความเร็ว " + (speed * 20) + " บล็อก/วินาที", Chat.GREEN);
		return 1;
	}

	private static int stop(ServerPlayer player) {
		Session session = session(player);

		if (session.job == null) return fail(player, "ไม่มีงานที่กำลังทำอยู่");

		session.job.restoreFlight(player);
		session.job = null;
		Chat.send(player, "หยุดแล้ว", Chat.YELLOW);
		return 1;
	}

	private static void tick(MinecraftServer server) {
		for (Iterator<Map.Entry<UUID, Session>> it = SESSIONS.entrySet().iterator(); it.hasNext();) {
			Map.Entry<UUID, Session> entry = it.next();
			Session session = entry.getValue();

			if (session.job == null) continue;

			ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());

			if (player == null) {
				it.remove();
				continue;
			}

			boolean interrupted = !player.isAlive() || player.isSpectator() || player.level() != session.job.level;

			if (interrupted) {
				Chat.send(player, "หยุดงาน เพราะตาย เปลี่ยนมิติ หรือเปลี่ยนโหมด", Chat.RED);
			}

			if (interrupted || session.job.tick(player, session.speed)) {
				session.job.restoreFlight(player);
				session.job = null;
			}
		}
	}
}

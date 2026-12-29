package com.markline;

import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.BlockItem;

final class Chat {
	static final int GREEN = 0x55FF55;
	static final int YELLOW = 0xFFFF55;
	static final int RED = 0xFF5555;
	static final int AQUA = 0x55FFFF;

	private Chat() { }

	static MutableComponent text(String message, int color) {
		return Component.literal(message).withStyle(style -> style.withColor(color));
	}

	static void send(ServerPlayer player, String message, int color) {
		player.sendSystemMessage(text("[Mark] " + message, color));
	}

	/** Runs the command when clicked. */
	static Component button(String label, String command) {
		return text(" [" + label + "]", AQUA).withStyle(style -> style
				.withClickEvent(new ClickEvent.RunCommand(command))
				.withHoverEvent(new HoverEvent.ShowText(Component.literal(command))));
	}

	/** Puts the command in the chat box so the player can finish typing it. */
	static Component input(String label, String command) {
		return text(" [" + label + "]", AQUA).withStyle(style -> style
				.withClickEvent(new ClickEvent.SuggestCommand(command))
				.withHoverEvent(new HoverEvent.ShowText(Component.literal(command))));
	}

	static String nameOf(BlockItem item) {
		return item.getBlock().getName().getString();
	}
}

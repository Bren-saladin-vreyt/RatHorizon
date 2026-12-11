package com.svreg.horizon;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.network.chat.Component;

/**
 * /horizon                 opens the menu
 * /horizon info            the map's state in chat (where its data comes from, how far the generator got, how fast)
 * /horizon jarak <blok>    how far the world generator fills the map (256 .. 2048 blocks)
 * /horizon generator on|off
 * /horizon log on|off      the mod's lines in the game log (off: quiet)
 */
public final class HorizonCommands {
	private HorizonCommands() {
	}

	private static void say(FabricClientCommandSource src, String msg) {
		src.sendFeedback(Component.literal("§b[Nerub-D-Land]§r " + msg));
	}

	public static void register() {
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> dispatcher.register(
				ClientCommandManager.literal("horizon")
						.executes(c -> {
							HorizonScreen.openSoon(); // the menu
							return 1;
						})
						.then(ClientCommandManager.literal("info").executes(c -> {
							for (String line : HorizonWorker.status()) {
								say(c.getSource(), line);
							}
							return 1;
						}))
						.then(ClientCommandManager.literal("jarak")
								.executes(c -> {
									say(c.getSource(), "jarak generator sekarang " + HorizonConfig.radius + " blok (ubah: /horizon jarak <" + HorizonConfig.MIN_RADIUS + "-" + HorizonConfig.MAX_RADIUS + ">)");
									return 1;
								})
								.then(ClientCommandManager.argument("blok", IntegerArgumentType.integer(HorizonConfig.MIN_RADIUS, HorizonConfig.MAX_RADIUS))
										.executes(c -> {
											HorizonConfig.radius = HorizonConfig.clamp(IntegerArgumentType.getInteger(c, "blok"));
											HorizonConfig.save();
											HorizonWorker.settingsChanged();
											say(c.getSource(), "jarak generator: " + HorizonConfig.radius + " blok");
											return 1;
										})))
						.then(ClientCommandManager.literal("generator")
								.then(ClientCommandManager.literal("on").executes(c -> {
									HorizonConfig.generator = true;
									HorizonConfig.save();
									HorizonWorker.settingsChanged();
									say(c.getSource(), "generator dunia: ON");
									return 1;
								}))
								.then(ClientCommandManager.literal("off").executes(c -> {
									HorizonConfig.generator = false;
									HorizonConfig.save();
									say(c.getSource(), "generator dunia: OFF (peta cuma dari chunk yang kamu datangi)");
									return 1;
								})))
						.then(ClientCommandManager.literal("log")
								.executes(c -> {
									say(c.getSource(), "log: " + (HorizonConfig.log ? "ON" : "OFF") + " (ubah: /horizon log on|off)");
									return 1;
								})
								.then(ClientCommandManager.literal("on").executes(c -> {
									HorizonConfig.log = true;
									HorizonConfig.save();
									say(c.getSource(), "log: ON (catatan mod di log game + pesan progres di chat)");
									return 1;
								}))
								.then(ClientCommandManager.literal("off").executes(c -> {
									HorizonConfig.log = false;
									HorizonConfig.save();
									say(c.getSource(), "log: OFF (log & chat sepi; error cuma muncul sekali)");
									return 1;
								})))));
	}
}

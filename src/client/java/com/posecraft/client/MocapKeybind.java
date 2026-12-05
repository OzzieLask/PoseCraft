package com.posecraft.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.posecraft.PoseCraft;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/**
 * PoseCraft key bindings: "Toggle Mocap" (default M), "Toggle Camera Preview" (default N)
 * "Recalibrate" (default K)
 * and "Record Tracking Clip" (default J, a debugging aid).
 */
public final class MocapKeybind {
	private static final KeyMapping.Category CATEGORY =
			KeyMapping.Category.register(Identifier.fromNamespaceAndPath(PoseCraft.MOD_ID, "main"));
	/** Ignore presses closer together than this; one physical press was sometimes counted twice. */
	private static final long DEBOUNCE_NANOS = 300_000_000L;

	private static KeyMapping toggleKey;
	private static KeyMapping previewKey;
	private static KeyMapping calibrateKey;
	private static KeyMapping recordKey;
	private static long lastToggleNanos;

	private MocapKeybind() {}

	/** The recalibrate key's current name (follows the player's rebinding). Render thread only. */
	public static Component calibrateKeyName() {
		return calibrateKey == null ? Component.literal("K") : calibrateKey.getTranslatedKeyMessage();
	}

	public static void register() {
		toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.posecraft.toggle", InputConstants.Type.KEYBOARD, InputConstants.KEY_M, CATEGORY));
		previewKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.posecraft.preview", InputConstants.Type.KEYBOARD, InputConstants.KEY_N, CATEGORY));
		calibrateKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.posecraft.calibrate", InputConstants.Type.KEYBOARD, InputConstants.KEY_K, CATEGORY));

		recordKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.posecraft.record", InputConstants.Type.KEYBOARD, InputConstants.KEY_J, CATEGORY));

		ClientTickEvents.END_CLIENT_TICK.register(MocapKeybind::onTick);
	}

	private static void onTick(Minecraft client) {
		boolean pressed = false;
		while (toggleKey.consumeClick()) pressed = true; // collapse multiple clicks in one tick
		if (pressed) {
			long now = System.nanoTime();
			if (now - lastToggleNanos >= DEBOUNCE_NANOS) {
				lastToggleNanos = now;
				if (MocapController.isRunning()) {
					MocapController.stop();
					PoseCraft.LOGGER.info("Mocap disabled");
				} else {
					MocapController.start();
					PoseCraft.LOGGER.info("Mocap enable requested");
				}
			}
		}

		boolean calibratePressed = false;
		while (calibrateKey.consumeClick()) calibratePressed = true;
		if (calibratePressed) {
			MocapController.recalibrate();
			PoseCraft.LOGGER.info("Recalibration requested");
		}

		boolean recordPressed = false;
		while (recordKey.consumeClick()) recordPressed = true;
		if (recordPressed) MocapController.toggleRecording();

		boolean previewPressed = false;
		while (previewKey.consumeClick()) previewPressed = true;
		if (previewPressed) {
			boolean on = MocapState.togglePreview();
			if (client.player != null) {
				client.player.sendOverlayMessage(Component.translatable(on ? "posecraft.preview.on" : "posecraft.preview.off"));
			}
		}
	}
}

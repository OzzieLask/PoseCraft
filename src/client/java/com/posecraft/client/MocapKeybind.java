package com.posecraft.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.posecraft.PoseCraft;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/**
 * PoseCraft key bindings: "Toggle Mocap" (default M), "Toggle Camera Preview" (default N)
 * "Recalibrate" (default K)
 * "Record Tracking Clip" (default J, a debugging aid), "Perform" (hold or tap, default G) and
 * "Open Settings" (unbound). Also registers the {@code /posecraft} command.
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
	private static KeyMapping performKey;
	private static KeyMapping settingsKey;
	private static volatile boolean openSettingsNextTick;
	/** After the perform key is let go, keep the camera warm this long so the next press is instant. */
	private static final long STANDBY_NANOS = 90_000_000_000L;
	private static long lastPerformNanos;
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

		performKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.posecraft.perform", InputConstants.Type.KEYBOARD, InputConstants.KEY_G, CATEGORY));
		recordKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.posecraft.record", InputConstants.Type.KEYBOARD, InputConstants.KEY_J, CATEGORY));

		settingsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.posecraft.settings", InputConstants.Type.KEYBOARD, InputConstants.UNKNOWN.getValue(), CATEGORY));

		ClientTickEvents.END_CLIENT_TICK.register(MocapKeybind::onTick);

		// "/posecraft" opens the settings. The chat screen closes after the command runs, so the
		// settings screen opens on the next tick instead of being closed straight away.
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, context) ->
				dispatcher.register(ClientCommands.literal("posecraft").executes(ctx -> {
					openSettingsNextTick = true;
					return 1;
				})));
	}

	private static void onTick(Minecraft client) {
		boolean pressed = false;
		while (toggleKey.consumeClick()) pressed = true; // collapse multiple clicks in one tick
		if (pressed) {
			long now = System.nanoTime();
			if (now - lastToggleNanos >= DEBOUNCE_NANOS) {
				lastToggleNanos = now;
				if (MocapState.isAlwaysOn()) {
					MocapController.stop(false);
					PoseCraft.LOGGER.info("Mocap disabled");
				} else {
					MocapController.start(true); // also upgrades a standby camera to always-on
					PoseCraft.LOGGER.info("Mocap enable requested");
				}
			}
		}

		// Perform: the pose shows only while the key is held (or, in toggle mode, between two taps).
		// The first press turns the camera on (it takes a moment); it then stays warm on standby so
		// later presses are instant.
		boolean performTapped = false;
		while (performKey.consumeClick()) performTapped = true;
		boolean perform;
		if (PoseCraftConfig.get().performMode == PoseCraftConfig.PerformMode.TOGGLE) {
			perform = MocapState.isPerforming() ^ performTapped;
		} else {
			perform = performKey.isDown(); // released automatically while a menu is open
		}
		long now = System.nanoTime();
		if (perform) {
			if (!MocapController.isRunning()) MocapController.start(false);
			lastPerformNanos = now;
		} else if (MocapController.isRunning() && !MocapState.isAlwaysOn() && now - lastPerformNanos > STANDBY_NANOS
				&& !MocapController.isBusy()) {
			MocapController.stop(true);
			PoseCraft.LOGGER.info("Camera standby timed out");
		}
		// A toggled-on performance ends if the camera stops (M turned off, camera error).
		MocapState.setPerforming(perform && MocapController.isRunning());

		boolean settingsPressed = false;
		while (settingsKey.consumeClick()) settingsPressed = true;
		if (settingsPressed || openSettingsNextTick) {
			openSettingsNextTick = false;
			client.setScreenAndShow(new PoseCraftSettingsScreen(client.gui.screen()));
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

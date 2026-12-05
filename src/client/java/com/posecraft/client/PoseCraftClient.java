package com.posecraft.client;

import com.posecraft.PoseCraft;
import com.posecraft.client.anim.MocapAnimations;
import com.posecraft.client.preview.CameraPreviewHud;
import net.fabricmc.api.ClientModInitializer;

public class PoseCraftClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		MocapKeybind.register();
		MocapAnimations.register();
		CameraPreviewHud.register();
		PoseCraft.LOGGER.info("PoseCraft loaded");
	}
}

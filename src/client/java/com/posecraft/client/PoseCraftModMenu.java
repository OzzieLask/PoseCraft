package com.posecraft.client;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;

/** Mod Menu's "Config" button for PoseCraft. Only loaded when Mod Menu is installed. */
public final class PoseCraftModMenu implements ModMenuApi {
	@Override
	public ConfigScreenFactory<?> getModConfigScreenFactory() {
		return PoseCraftSettingsScreen::new;
	}
}

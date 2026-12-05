package com.posecraft.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.posecraft.PoseCraft;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Player settings, saved to {@code config/posecraft.json}. Read from any thread (fields are
 * volatile); changed only from the settings screen on the render thread.
 */
public final class PoseCraftConfig {
	public enum PerformMode { HOLD, TOGGLE }
	/** What the corner preview shows when it's on: the webcam picture with the skeleton, or the skeleton alone. */
	public enum PreviewStyle { CAMERA, SKELETON }

	/**
	 * The relay everyone uses unless they pick another. PoseCraft is in demo: the relay runs on the
	 * developer's PC, shared through a playit.gg tunnel (no port: like a Minecraft server address,
	 * the real port comes from the address's DNS record), so it is not always online.
	 */
	public static final String DEFAULT_RELAY = "mcgraw-political.tun.ply.gg";

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static PoseCraftConfig instance;

	/** Webcam to use, by name; null or missing = the first one found. */
	public volatile String camera;
	/** How the perform key works: hold it while performing, or tap to start/stop. */
	public volatile PerformMode performMode = PerformMode.HOLD;
	/** Mirror mode: your right arm moves the character's left arm, like a mirror. */
	public volatile boolean mirror = false;
	/** 0 = snappy, 0.5 = default, 1 = smooth and floaty. */
	public volatile float smoothness = 0.5f;
	/** Multiplies the default exaggeration: 0 = faithful, 1 = default, 2 = cartoony. */
	public volatile float exaggeration = 1f;
	/** What the camera preview (N key) shows. */
	public volatile PreviewStyle previewStyle = PreviewStyle.CAMERA;
	/** Share your pose with (and see poses from) other PoseCraft players through the relay. */
	public volatile boolean sharePoses = true;
	/** Relay address ("host" or "host:port", like a server address); null or blank = {@link #DEFAULT_RELAY}. */
	public volatile String relayAddress;
	/** Show "can't see you" / "out of frame" tips during play. */
	public volatile boolean framingHints = true;

	private PoseCraftConfig() {}

	public static synchronized PoseCraftConfig get() {
		if (instance == null) instance = load();
		return instance;
	}

	public boolean usesDefaultRelay() {
		String a = relayAddress;
		return a == null || a.isBlank();
	}

	/**
	 * The relay to connect to, written like a Minecraft server address ("host" or "host:port"),
	 * or null if the address can't be understood.
	 */
	public net.minecraft.client.multiplayer.resolver.ServerAddress relayTarget() {
		String a = usesDefaultRelay() ? DEFAULT_RELAY : relayAddress.trim();
		a = a.replaceFirst("^[a-zA-Z]+://", "").replaceFirst("/+$", ""); // forgive pasted URLs
		if (!net.minecraft.client.multiplayer.resolver.ServerAddress.isValidAddress(a)) return null;
		return net.minecraft.client.multiplayer.resolver.ServerAddress.parseString(a);
	}

	/** Spring speed multiplier for the animation: 2x when snappy, 1x default, 0.5x when smooth. */
	public float springScale() {
		return (float) Math.pow(2.0, (0.5 - clamp(smoothness, 0f, 1f)) * 2.0);
	}

	private static Path file() {
		return FabricLoader.getInstance().getConfigDir().resolve("posecraft.json");
	}

	private static PoseCraftConfig load() {
		Path f = file();
		try {
			if (Files.exists(f)) {
				PoseCraftConfig c = GSON.fromJson(Files.readString(f), PoseCraftConfig.class);
				if (c != null) {
					if (c.performMode == null) c.performMode = PerformMode.HOLD;
					if (c.previewStyle == null) c.previewStyle = PreviewStyle.CAMERA;
					c.smoothness = clamp(c.smoothness, 0f, 1f);
					c.exaggeration = clamp(c.exaggeration, 0f, 2f);
					return c;
				}
			}
		} catch (Exception e) {
			PoseCraft.LOGGER.warn("Ignoring unreadable settings file {}", f, e);
		}
		return new PoseCraftConfig();
	}

	public synchronized void save() {
		try {
			Files.createDirectories(file().getParent());
			Files.writeString(file(), GSON.toJson(this));
		} catch (IOException e) {
			PoseCraft.LOGGER.warn("Could not save settings", e);
		}
	}

	private static float clamp(float v, float lo, float hi) { return Math.max(lo, Math.min(hi, v)); }
}

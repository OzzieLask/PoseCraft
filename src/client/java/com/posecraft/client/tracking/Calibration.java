package com.posecraft.client.tracking;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.posecraft.PoseCraft;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Per-user body measurements from the T-pose calibration: real bone lengths (metres, as BlazePose
 * measures them) and the head angles that mean "looking straight ahead". Saved to the config folder.
 *
 * <p>A length of 0 means "not measured" (e.g. legs out of view); the solver then falls back to
 * estimating that bone's length on the fly.
 */
public final class Calibration {
	public enum Segment {
		RIGHT_UPPER_ARM, RIGHT_FOREARM, LEFT_UPPER_ARM, LEFT_FOREARM,
		RIGHT_THIGH, RIGHT_SHIN, LEFT_THIGH, LEFT_SHIN
	}

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	public float[] lengths = new float[Segment.values().length];
	public float headPitch, headYaw, headRoll;
	/**
	 * Torso angles measured in the T-pose, when the user stands upright facing the camera: they
	 * describe how the camera is tilted/turned relative to the user, and get removed from every pose.
	 * Zero in calibration files from before this existed.
	 */
	public float torsoPitch, torsoYaw, torsoRoll;

	public float length(Segment s) { return lengths[s.ordinal()]; }

	public boolean hasArms() {
		return length(Segment.RIGHT_UPPER_ARM) > 0 && length(Segment.LEFT_UPPER_ARM) > 0;
	}

	public static Calibration load(Path file) {
		try {
			if (!Files.exists(file)) return null;
			Calibration c = GSON.fromJson(Files.readString(file), Calibration.class);
			if (c == null || c.lengths == null || c.lengths.length != Segment.values().length) return null;
			return c;
		} catch (Exception e) {
			PoseCraft.LOGGER.warn("Ignoring unreadable calibration file {}", file, e);
			return null;
		}
	}

	public void save(Path file) {
		try {
			Files.createDirectories(file.getParent());
			Files.writeString(file, GSON.toJson(this));
		} catch (IOException e) {
			PoseCraft.LOGGER.warn("Could not save calibration to {}", file, e);
		}
	}

	@Override
	public String toString() {
		return "Calibration{lengths=" + Arrays.toString(lengths)
				+ String.format(java.util.Locale.ROOT, ", head p%.1f y%.1f r%.1f deg, torso p%.1f y%.1f r%.1f deg}",
				Math.toDegrees(headPitch), Math.toDegrees(headYaw), Math.toDegrees(headRoll),
				Math.toDegrees(torsoPitch), Math.toDegrees(torsoYaw), Math.toDegrees(torsoRoll));
	}
}

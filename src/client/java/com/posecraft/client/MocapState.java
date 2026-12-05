package com.posecraft.client;

import com.posecraft.client.preview.PreviewFrame;
import com.posecraft.pose.PoseFrame;

/**
 * Client-side mocap state shared between threads: whether capture is on, the latest pose, and the
 * latest camera-preview snapshot. The tracker thread writes; the render thread reads.
 */
public final class MocapState {
	private static volatile boolean enabled = false;
	private static volatile boolean previewEnabled = false;
	private static volatile PoseFrame latest = PoseFrame.empty();
	private static volatile PreviewFrame preview;

	private MocapState() {}

	public static boolean isEnabled() { return enabled; }

	/** M mode: the pose shows all the time. Otherwise the camera may run on standby for the perform key. */
	private static volatile boolean alwaysOn = false;
	/** The perform key is held. */
	private static volatile boolean performing = false;

	public static boolean isAlwaysOn() { return alwaysOn; }

	static void setAlwaysOn(boolean value) { alwaysOn = value; }

	public static boolean isPerforming() { return performing; }

	static void setPerforming(boolean value) { performing = value; }

	/** Whether the player model should follow the webcam right now. */
	public static boolean isShowing() { return enabled && (alwaysOn || performing); }

	static void setEnabled(boolean value) {
		enabled = value;
		if (!value) {
			latest = PoseFrame.empty();
			preview = null;
			calibrationStatus = null;
			trackingHint = null;
			alwaysOn = false;
		}
	}

	public static PoseFrame latest() { return latest; }

	public static void publish(PoseFrame frame) { latest = frame; }

	public static boolean isPreviewEnabled() { return previewEnabled; }

	/** Flips the camera preview on/off and returns the new state. */
	static boolean togglePreview() { return previewEnabled = !previewEnabled; }

	public static void setPreviewEnabled(boolean value) { previewEnabled = value; }

	public static PreviewFrame preview() { return preview; }

	public static void publishPreview(PreviewFrame frame) { preview = frame; }

	private static volatile String calibrationStatus;

	/**
	 * Translation key of the instruction shown while calibrating, or null when not calibrating.
	 * It is a key, not text, so the render thread can fill in the current key binding name.
	 */
	public static String calibrationStatus() { return calibrationStatus; }

	public static void setCalibrationStatus(String status) { calibrationStatus = status; }

	private static volatile String trackingHint;

	/** Translation key of a framing tip shown during normal use ("can't see you", ...), or null. */
	public static String trackingHint() { return trackingHint; }

	public static void setTrackingHint(String key) { trackingHint = key; }
}

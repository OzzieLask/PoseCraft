package com.posecraft.pose;

import java.util.EnumMap;
import java.util.Map;

/**
 * One frame of captured pose: a rotation per body part, plus whether that part was
 * visible to the webcam. Self-contained and immutable so it can later be serialized
 * and sent to other players without restructuring the mod.
 */
public record PoseFrame(long timestampNanos, Map<BodyPart, PartPose> parts, Root root) {

	public enum BodyPart { HEAD, TORSO, RIGHT_ARM, LEFT_ARM, RIGHT_LEG, LEFT_LEG }

	/**
	 * Rotation in radians (pitch, yaw, roll), the bend angle of the limb's middle joint
	 * (elbow / knee), and whether the tracker could see this part.
	 */
	public record PartPose(float pitch, float yaw, float roll, float bend, boolean visible) {
		public static final PartPose HIDDEN = new PartPose(0, 0, 0, 0, false);
	}

	/**
	 * The whole body's motion: turning (yaw, radians, same direction as the torso's yaw) and how far
	 * it has jumped up (metres). Applied to the whole model; the player's real position never moves.
	 */
	public record Root(float yaw, float lift, boolean visible) {
		public static final Root HIDDEN = new Root(0, 0, false);
	}

	public PoseFrame {
		parts = Map.copyOf(parts);
		if (root == null) root = Root.HIDDEN;
	}

	public PoseFrame(long timestampNanos, Map<BodyPart, PartPose> parts) {
		this(timestampNanos, parts, Root.HIDDEN);
	}

	public PartPose get(BodyPart part) {
		return parts.getOrDefault(part, PartPose.HIDDEN);
	}

	public static PoseFrame empty() {
		return new PoseFrame(System.nanoTime(), new EnumMap<>(BodyPart.class));
	}
}

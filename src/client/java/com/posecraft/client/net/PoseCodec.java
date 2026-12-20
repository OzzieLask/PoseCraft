package com.posecraft.client.net;

import com.posecraft.pose.PoseFrame;
import com.posecraft.pose.PoseFrame.BodyPart;
import com.posecraft.pose.PoseFrame.PartPose;
import java.nio.ByteBuffer;
import java.util.EnumMap;

/**
 * Packs a {@link PoseFrame} into a few dozen bytes for the relay:
 * {@code [format][exaggeration %][visible-parts mask]} then, per visible part, pitch, yaw, roll
 * and bend as 16-bit fractions of a half turn (about 0.005° resolution). When the whole body is
 * tracked, its turn (same angle format) and lift (millimetres) follow. Older versions stop reading
 * after the parts, so they simply ignore those. Last comes a byte saying which hands are turned at the
 * wrist, then three angles for each; it is always preceded by the body's turn and lift, zero if unknown.
 */
public final class PoseCodec {
	private static final byte FORMAT = 1;
	private static final BodyPart[] PARTS = BodyPart.values();
	private static final BodyPart[] ARMS = {BodyPart.RIGHT_ARM, BodyPart.LEFT_ARM};
	/** Flag in the wrist byte: the turn and lift before it are only filler. */
	private static final int NO_ROOT = 4;
	private static final float SCALE = 32767f / (float) Math.PI;

	private PoseCodec() {}

	/** A pose received from another player, with the exaggeration they chose. */
	public record Decoded(PoseFrame frame, float exaggeration) {}

	public static void encode(PoseFrame frame, float exaggeration, ByteBuffer out) {
		out.put(FORMAT);
		out.put((byte) Math.round(Math.max(0f, Math.min(2f, exaggeration)) * 100f));
		int mask = 0;
		for (int i = 0; i < PARTS.length; i++) if (frame.get(PARTS[i]).visible()) mask |= 1 << i;
		out.put((byte) mask);
		for (int i = 0; i < PARTS.length; i++) {
			PartPose p = frame.get(PARTS[i]);
			if (!p.visible()) continue;
			out.putShort(angle(p.pitch())).putShort(angle(p.yaw())).putShort(angle(p.roll())).putShort(angle(p.bend()));
		}
		PoseFrame.Root root = frame.root();
		int wrists = 0;
		for (int i = 0; i < ARMS.length; i++) {
			PartPose arm = frame.get(ARMS[i]);
			if (arm.visible() && !arm.wrist().equals(PoseFrame.Wrist.STRAIGHT)) wrists |= 1 << i;
		}
		if (root.visible() || wrists != 0) {
			out.putShort(angle(root.yaw()));
			out.putShort((short) Math.round(Math.max(0f, Math.min(5f, root.lift())) * 1000f));
		}
		if (wrists == 0) return;
		out.put((byte) (wrists | (root.visible() ? 0 : NO_ROOT)));
		for (int i = 0; i < ARMS.length; i++) {
			if ((wrists & (1 << i)) == 0) continue;
			PoseFrame.Wrist w = frame.get(ARMS[i]).wrist();
			out.putShort(angle(w.x())).putShort(angle(w.y())).putShort(angle(w.z()));
		}
	}

	/** Reads a pose; null if the data is malformed or from an unknown format. */
	public static Decoded decode(ByteBuffer in) {
		try {
			if (in.get() != FORMAT) return null;
			float exaggeration = Math.min(2f, (in.get() & 0xFF) / 100f);
			int mask = in.get() & 0xFF;
			EnumMap<BodyPart, PartPose> parts = new EnumMap<>(BodyPart.class);
			for (int i = 0; i < PARTS.length; i++) {
				if ((mask & (1 << i)) == 0) continue;
				float pitch = in.getShort() / SCALE, yaw = in.getShort() / SCALE, roll = in.getShort() / SCALE;
				float bend = Math.max(0f, in.getShort() / SCALE);
				parts.put(PARTS[i], new PartPose(pitch, yaw, roll, bend, true));
			}
			PoseFrame.Root root = PoseFrame.Root.HIDDEN;
			if (in.remaining() >= 4) {
				float yaw = in.getShort() / SCALE;
				float lift = Math.max(0f, Math.min(5f, in.getShort() / 1000f));
				root = new PoseFrame.Root(yaw, lift, true);
			}
			if (in.hasRemaining()) {
				int wrists = in.get();
				if ((wrists & NO_ROOT) != 0) root = PoseFrame.Root.HIDDEN;
				for (int i = 0; i < ARMS.length; i++) {
					if ((wrists & (1 << i)) == 0) continue;
					PoseFrame.Wrist w = new PoseFrame.Wrist(in.getShort() / SCALE, in.getShort() / SCALE, in.getShort() / SCALE);
					parts.computeIfPresent(ARMS[i], (part, arm) -> arm.withWrist(w));
				}
			}
			return new Decoded(new PoseFrame(System.nanoTime(), parts, root), exaggeration);
		} catch (RuntimeException e) { // BufferUnderflowException etc.
			return null;
		}
	}

	private static short angle(float radians) {
		double a = Math.IEEEremainder(radians, 2 * Math.PI); // wrap to [-pi, pi]
		return (short) Math.round(Math.max(-32767, Math.min(32767, a * SCALE)));
	}
}

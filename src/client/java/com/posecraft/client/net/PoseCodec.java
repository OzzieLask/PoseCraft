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
 * after the parts, so they simply ignore those.
 */
public final class PoseCodec {
	private static final byte FORMAT = 1;
	private static final BodyPart[] PARTS = BodyPart.values();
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
		if (root.visible()) {
			out.putShort(angle(root.yaw()));
			out.putShort((short) Math.round(Math.max(0f, Math.min(5f, root.lift())) * 1000f));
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

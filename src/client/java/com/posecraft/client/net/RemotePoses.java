package com.posecraft.client.net;

import com.posecraft.pose.PoseFrame;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** The latest pose received for each other player. Written by the relay connection, read when rendering. */
public final class RemotePoses {
	/** A player counts as performing until this long after their last pose (covers network hiccups). */
	private static final long STALE_NANOS = 1_000_000_000L;

	private record Entry(PoseFrame frame, float exaggeration, long receivedNanos) {}

	private static final Map<UUID, Entry> POSES = new ConcurrentHashMap<>();

	private RemotePoses() {}

	static void put(UUID player, PoseCodec.Decoded pose) {
		if (POSES.put(player, new Entry(pose.frame(), pose.exaggeration(), System.nanoTime())) == null) {
			com.posecraft.PoseCraft.LOGGER.info("Receiving poses from {}", player);
		}
	}

	static void stop(UUID player) { POSES.remove(player); }

	static void clear() { POSES.clear(); }

	public static boolean isShowing(UUID player) {
		Entry e = POSES.get(player);
		return e != null && System.nanoTime() - e.receivedNanos < STALE_NANOS;
	}

	public static PoseFrame latest(UUID player) {
		Entry e = POSES.get(player);
		return e == null ? PoseFrame.empty() : e.frame;
	}

	public static float exaggeration(UUID player) {
		Entry e = POSES.get(player);
		return e == null ? 1f : e.exaggeration;
	}
}

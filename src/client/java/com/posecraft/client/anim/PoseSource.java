package com.posecraft.client.anim;

import com.posecraft.client.MocapState;
import com.posecraft.client.PoseCraftConfig;
import com.posecraft.client.net.RemotePoses;
import com.posecraft.pose.PoseFrame;
import java.util.UUID;
import java.util.function.Supplier;

/** Where a player model's pose comes from: your own webcam, or another player's through the relay. */
public interface PoseSource {
	/** Whether the model should follow the pose right now. */
	boolean showing();

	PoseFrame latest();

	/** Exaggeration multiplier chosen by the person performing (0..2). */
	float exaggeration();

	PoseSource LOCAL = new PoseSource() {
		@Override public boolean showing() { return MocapState.isShowing(); }
		@Override public PoseFrame latest() { return MocapState.latest(); }
		@Override public float exaggeration() { return PoseCraftConfig.get().exaggeration; }
	};

	/**
	 * Another player's shared pose. The id is looked up each time: the model is set up while the
	 * player entity is still being built, before Minecraft gives it its real UUID.
	 */
	static PoseSource remote(Supplier<UUID> player) {
		return new PoseSource() {
			@Override public boolean showing() { return RemotePoses.isShowing(player.get()); }
			@Override public PoseFrame latest() { return RemotePoses.latest(player.get()); }
			@Override public float exaggeration() { return RemotePoses.exaggeration(player.get()); }
		};
	}
}

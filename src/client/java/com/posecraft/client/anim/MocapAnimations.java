package com.posecraft.client.anim;

import com.posecraft.PoseCraft;
import com.zigythebird.playeranim.api.PlayerAnimationFactory;
import com.zigythebird.playeranimcore.animation.layered.IAnimation;
import com.zigythebird.playeranimcore.bones.PlayerAnimBone;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.resources.Identifier;

/** Hooks {@link MocapAnimation} into Player Animation Library for the local player only. */
public final class MocapAnimations {
	public static final Identifier LAYER_ID = Identifier.fromNamespaceAndPath(PoseCraft.MOD_ID, "mocap");
	/** High priority so live mocap sits on top of other mods' emotes while it is active. */
	private static final int PRIORITY = 1000;

	/** Stand-in for every other player: v1 is client-only, so they never get mocap. */
	private static final IAnimation NONE = new IAnimation() {
		@Override public boolean isActive() { return false; }
		@Override public void get3DTransform(PlayerAnimBone bone) {}
	};

	private MocapAnimations() {}

	public static void register() {
		PlayerAnimationFactory.ANIMATION_DATA_FACTORY.registerFactory(LAYER_ID, PRIORITY,
				avatar -> avatar instanceof LocalPlayer ? new MocapAnimation() : NONE);
	}
}

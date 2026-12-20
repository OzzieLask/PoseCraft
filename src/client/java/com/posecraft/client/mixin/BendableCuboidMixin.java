package com.posecraft.client.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.posecraft.client.anim.Wrists;
import com.zigythebird.bendable_cuboids.impl.BendableCuboid;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Draws an arm with its forearm turned like the hand. */
@Mixin(value = BendableCuboid.class, remap = false)
abstract class BendableCuboidMixin implements Wrists.Turnable {
	@Unique private Quaternionf posecraft$wrist;

	@Override
	public void posecraft$setWrist(Quaternionf wrist) { posecraft$wrist = wrist; }

	@Inject(method = "compile", at = @At("HEAD"), cancellable = true)
	private void posecraft$turnHand(PoseStack.Pose pose, VertexConsumer out, int light, int overlay, int color, CallbackInfo ci) {
		if (posecraft$wrist == null) return;
		Wrists.draw((BendableCuboid) (Object) this, posecraft$wrist, pose, out, light, overlay, color);
		ci.cancel();
	}
}

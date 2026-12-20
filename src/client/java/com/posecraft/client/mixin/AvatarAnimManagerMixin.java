package com.posecraft.client.mixin;

import com.posecraft.client.anim.Wrists;
import com.zigythebird.playeranim.animation.AvatarAnimManager;
import com.zigythebird.playeranimcore.bones.PlayerAnimBone;
import net.minecraft.client.model.geom.ModelPart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Posing a model part also sets its wrist: MocapAnimation is asked for the pose in between. */
@Mixin(value = AvatarAnimManager.class, remap = false)
abstract class AvatarAnimManagerMixin {
	@Inject(method = "updatePart", at = @At("HEAD"))
	private void posecraft$beforePose(ModelPart part, PlayerAnimBone bone, CallbackInfo ci) { Wrists.forget(); }

	@Inject(method = "updatePart", at = @At("RETURN"))
	private void posecraft$afterPose(ModelPart part, PlayerAnimBone bone, CallbackInfo ci) { Wrists.applyTo(part); }
}

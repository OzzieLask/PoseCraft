package com.posecraft.client.mixin;

import com.posecraft.client.anim.Wrists;
import net.minecraft.client.model.player.PlayerModel;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Player models are shared: start each player with straight wrists. */
@Mixin(PlayerModel.class)
abstract class PlayerModelMixin {
	@Inject(method = "setupAnim(Lnet/minecraft/client/renderer/entity/state/AvatarRenderState;)V", at = @At("HEAD"))
	private void posecraft$straighten(AvatarRenderState state, CallbackInfo ci) {
		PlayerModel model = (PlayerModel) (Object) this;
		Wrists.clear(model.leftArm);
		Wrists.clear(model.rightArm);
		Wrists.clear(model.leftSleeve);
		Wrists.clear(model.rightSleeve);
	}
}

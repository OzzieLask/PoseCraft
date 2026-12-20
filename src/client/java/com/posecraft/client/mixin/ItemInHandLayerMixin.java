package com.posecraft.client.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.posecraft.client.anim.Wrists;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.layers.ItemInHandLayer;
import net.minecraft.client.renderer.entity.state.ArmedEntityRenderState;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Held items turn with the hand. Runs after Bendable Cuboids has moved the item along with the forearm. */
@Mixin(value = ItemInHandLayer.class, priority = 1500)
abstract class ItemInHandLayerMixin {
	@Inject(method = "submitArmWithItem", at = @At("HEAD"))
	private void posecraft$forgetWrist(ArmedEntityRenderState state, ItemStackRenderState item, ItemStack stack, HumanoidArm arm, PoseStack pose,
			SubmitNodeCollector collector, int light, CallbackInfo ci) {
		Wrists.forget();
	}

	@Inject(method = "submitArmWithItem", at = @At(value = "INVOKE",
			target = "Lcom/mojang/blaze3d/vertex/PoseStack;rotateDegrees(Lcom/mojang/math/Axis;F)V", ordinal = 0))
	private void posecraft$turnItem(ArmedEntityRenderState state, ItemStackRenderState item, ItemStack stack, HumanoidArm arm, PoseStack pose,
			SubmitNodeCollector collector, int light, CallbackInfo ci) {
		Wrists.turnItem(pose, arm == HumanoidArm.LEFT);
	}
}

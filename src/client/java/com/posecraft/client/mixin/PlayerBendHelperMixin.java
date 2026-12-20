package com.posecraft.client.mixin;

import com.posecraft.client.anim.Wrists;
import com.zigythebird.bendable_cuboids.impl.compatibility.PlayerBendHelper;
import net.minecraft.client.model.geom.ModelPart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Whatever straightens an elbow (such as the first-person arm) straightens the wrist too. */
@Mixin(value = PlayerBendHelper.class, remap = false)
abstract class PlayerBendHelperMixin {
	@Inject(method = "resetBend", at = @At("HEAD"))
	private static void posecraft$resetWrist(ModelPart part, CallbackInfo ci) { Wrists.clear(part); }
}

package dev.extrude.mixin;

import dev.extrude.DestructHooks;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Minecraft.class)
abstract class MinecraftMixin {
	@Shadow private int rightClickDelay;

	@Inject(method = "startAttack", at = @At("HEAD"), cancellable = true)
	private void extrude$attack(CallbackInfoReturnable<Boolean> cir) {
		if (DestructHooks.attack((Minecraft) (Object) this)) cir.setReturnValue(false);
	}

	@Inject(method = "continueAttack", at = @At("HEAD"), cancellable = true)
	private void extrude$hold(boolean down, CallbackInfo ci) {
		if (DestructHooks.holding((Minecraft) (Object) this)) ci.cancel();
	}

	@Inject(method = "startUseItem", at = @At("HEAD"), cancellable = true)
	private void extrude$use(CallbackInfo ci) {
		if (DestructHooks.use((Minecraft) (Object) this)) {
			rightClickDelay = 10;
			ci.cancel();
		}
	}
}

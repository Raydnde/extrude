package dev.extrude.mixin;

import dev.extrude.DestructHooks;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.EntityRenderers;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(EntityRenderers.class)
abstract class EntityRenderersMixin {
	@Inject(method = "createEntityRenderers", at = @At("HEAD"))
	private static void extrude$create(EntityRendererProvider.Context ctx, CallbackInfoReturnable<?> cir) {
		DestructHooks.createRenderer(ctx);
	}
}

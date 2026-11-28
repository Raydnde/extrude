package dev.extrude.mixin;

import dev.extrude.DestructHooks;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(EntityRenderDispatcher.class)
abstract class EntityRenderDispatcherMixin {
	@SuppressWarnings({"rawtypes", "unchecked"})
	@Inject(method = "getRenderer(Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/client/renderer/entity/EntityRenderer;", at = @At("HEAD"), cancellable = true)
	private void extrude$entity(Entity e, CallbackInfoReturnable cir) {
		EntityRenderer<?, ?> r = DestructHooks.renderer(e);
		if (r != null) cir.setReturnValue(r);
	}

	@SuppressWarnings({"rawtypes", "unchecked"})
	@Inject(method = "getRenderer(Lnet/minecraft/client/renderer/entity/state/EntityRenderState;)Lnet/minecraft/client/renderer/entity/EntityRenderer;", at = @At("HEAD"), cancellable = true)
	private void extrude$state(EntityRenderState s, CallbackInfoReturnable cir) {
		EntityRenderer<?, ?> r = DestructHooks.renderer(s);
		if (r != null) cir.setReturnValue(r);
	}
}

package dev.extrude;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.model.loading.v1.ModelLoadingPlugin;

public class Extrude implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		Config.load();
		ModelLoadingPlugin.register(ctx -> {
			Config.load();
			FaceMesher.clear();
			Carve.clearCache();
			ctx.modifyBlockModelAfterBake().register((model, c) -> new ExtrudedModel(model));
		});
		ClientTickEvents.END_CLIENT_TICK.register(Lod::tick);
		ClientTickEvents.END_CLIENT_TICK.register(mc -> {
			Physics.step(mc);
			Rubble.step(mc);
		});
		net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents.DISCONNECT.register((h, mc) -> Destruct.clear());
		net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents.JOIN.register((h, s, mc) -> Destruct.clear());
		net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents.END_EXTRACTION.register(c -> {
			Lod.frame();
		});
	}
}

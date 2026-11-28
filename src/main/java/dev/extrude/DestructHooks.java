package dev.extrude;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.shapes.VoxelShape;

public final class DestructHooks {
	private DestructHooks() {}

	public static VoxelShape shape(Object state, BlockPos pos) {
		if (Destruct.CARVES.isEmpty()) return null;
		Carve c = Destruct.CARVES.get(pos.asLong());
		return c != null && c.state() == state ? c.shape() : null;
	}

	public static boolean attack(Minecraft mc) {
		return Destruct.attack(mc);
	}

	public static boolean use(Minecraft mc) {
		return Destruct.use(mc);
	}

	public static boolean holding(Minecraft mc) {
		return Destruct.holding(mc);
	}

	public static EntityRenderer<?, ?> renderer(Entity e) {
		return e instanceof Rubble.Host ? Rubble.renderer : null;
	}

	public static EntityRenderer<?, ?> renderer(EntityRenderState s) {
		return s instanceof Rubble.State ? Rubble.renderer : null;
	}

	public static void createRenderer(EntityRendererProvider.Context ctx) {
		Rubble.renderer = new Rubble.Renderer(ctx);
	}
}

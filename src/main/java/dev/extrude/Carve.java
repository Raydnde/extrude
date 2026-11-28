package dev.extrude;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.BlockModelPart;
import net.minecraft.client.renderer.block.model.BlockStateModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.BitSetDiscreteVoxelShape;
import net.minecraft.world.phys.shapes.CubeVoxelShape;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

record Carve(BlockState state, BitSet solid, int count, VoxelShape shape, float scorch) {
	static Carve of(BlockState state, BitSet solid) {
		return of(state, solid, 0f);
	}

	static Carve of(BlockState state, BitSet solid, float scorch) {
		int n = solid.cardinality();
		VoxelShape shape;
		if (n == 0) {
			shape = Shapes.empty();
		} else {
			BitSetDiscreteVoxelShape d = new BitSetDiscreteVoxelShape(Vox.N, Vox.N, Vox.N);
			for (int i = solid.nextSetBit(0); i >= 0; i = solid.nextSetBit(i + 1)) d.fill(Vox.x(i), Vox.y(i), Vox.z(i));
			shape = new CubeVoxelShape(d);
		}
		return new Carve(state, solid, n, shape, Math.clamp(scorch, 0f, 1f));
	}

	static void clearCache() {
		Skin.BY_STATE.clear();
		Skin.AVERAGE.clear();
	}

	record Skin(TextureAtlasSprite[] sprite, int[] tintIndex, BakedQuad[] quad, BakedQuad[] overlay, int[] average, float[] faceRelief) {
		private static final Map<BlockState, Skin> BY_STATE = new ConcurrentHashMap<>();
		private static final Map<TextureAtlasSprite, Integer> AVERAGE = new ConcurrentHashMap<>();

		static Skin of(BlockState state) {
			Skin s = BY_STATE.get(state);
			return s != null ? s : BY_STATE.computeIfAbsent(state, st -> of(Minecraft.getInstance().getBlockRenderer().getBlockModel(st)));
		}

		static Skin of(BlockStateModel model) {
			List<BlockModelPart> parts = new ArrayList<>();
			model.collectParts(RandomSource.create(42), parts);
			TextureAtlasSprite[] sp = new TextureAtlasSprite[6];
			int[] tint = new int[6];
			BakedQuad[] qs = new BakedQuad[6];
			BakedQuad[] ov = new BakedQuad[6];
			int fallbackTint = -1;
			for (Direction d : Direction.values()) {
				BakedQuad pick = null;
				for (BlockModelPart p : parts) {
					for (BakedQuad q : p.getQuads(d)) if (pick == null) pick = q;
					if (pick == null) for (BakedQuad q : p.getQuads(null)) if (pick == null && q.direction() == d) pick = q;
				}
				qs[d.ordinal()] = pick;
				if (pick != null) {
					for (BlockModelPart p : parts) {
						for (BakedQuad q : p.getQuads(d)) if (ov[d.ordinal()] == null && q != pick && ExtrudedModel.samePlace(pick, q)) ov[d.ordinal()] = q;
					}
				}
				sp[d.ordinal()] = pick != null ? pick.sprite() : model.particleIcon();
				tint[d.ordinal()] = pick != null ? pick.tintIndex() : -1;
				if (fallbackTint < 0 && pick != null && pick.tintIndex() >= 0) fallbackTint = pick.tintIndex();
			}

			if (fallbackTint >= 0) {
				for (int d = 0; d < 6; d++) if (qs[d] == null) tint[d] = fallbackTint;
			}
			int[] avg = new int[6];
			float[] relief = new float[6];
			for (int d = 0; d < 6; d++) {
				avg[d] = average(sp[d]);
				relief[d] = computeFaceRelief(qs[d]);
			}
			return new Skin(sp, tint, qs, ov, avg, relief);
		}

		private static float computeFaceRelief(BakedQuad q) {
			if (q == null) return 0f;
			FaceMesher.Relief r = FaceMesher.relief(q, false, 15, null);
			if (r == null || r.lv() == null || r.lv().length == 0) return 0f;
			int[] lv = r.lv();
			int max = 0;
			int[] hist = new int[32];
			for (int v : lv) {
				int c = Math.clamp(v, 0, hist.length - 1);
				hist[c]++;
				if (c > max) max = c;
			}
			if (max == 0) return 0f;

			int target = (int) (lv.length * 0.72);
			int acc = 0;
			int picked = max;
			for (int l = 0; l <= max; l++) {
				acc += hist[l];
				if (acc >= target) {
					picked = l;
					break;
				}
			}
			return picked * r.step();
		}

		static Skin uniform(TextureAtlasSprite s, int tintIdx) {
			TextureAtlasSprite[] sp = {s, s, s, s, s, s};
			int[] ti = {tintIdx, tintIdx, tintIdx, tintIdx, tintIdx, tintIdx};
			BakedQuad[] qs = new BakedQuad[6];
			int a = average(s);
			int[] avg = {a, a, a, a, a, a};
			return new Skin(sp, ti, qs, new BakedQuad[6], avg, new float[6]);
		}

		float topRelief() {
			return faceRelief[Direction.UP.ordinal()];
		}

		static int average(TextureAtlasSprite s) {
			return AVERAGE.computeIfAbsent(s, k -> {
				var c = k.contents();
				var img = c.byMipLevel == null || c.byMipLevel.length == 0 ? null : c.byMipLevel[0];
				if (img == null) return 0x808080;
				long r = 0, g = 0, b = 0, n = 0;
				for (int y = 0; y < c.height(); y++) for (int x = 0; x < c.width(); x++) {
					int p = img.getPixel(x, y);
					if ((p >>> 24) < 128) continue;
					r += p >> 16 & 255;
					g += p >> 8 & 255;
					b += p & 255;
					n++;
				}
				return n == 0 ? 0x808080 : (int) (r / n) << 16 | (int) (g / n) << 8 | (int) (b / n);
			});
		}

		int[] colors(BlockState state, BlockAndTintGetter level, BlockPos pos) {
			int[] c = new int[6];
			for (int d = 0; d < 6; d++)
				c[d] = tintIndex[d] < 0 ? -1 : 0xFF000000 | Minecraft.getInstance().getBlockColors().getColor(state, level, pos, tintIndex[d]);
			return c;
		}
	}
}

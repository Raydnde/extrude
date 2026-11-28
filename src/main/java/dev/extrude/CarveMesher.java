package dev.extrude;

import net.fabricmc.fabric.api.renderer.v1.mesh.Mesh;
import net.fabricmc.fabric.api.renderer.v1.mesh.QuadEmitter;
import net.fabricmc.fabric.api.renderer.v1.model.ModelHelper;
import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.BlockModelPart;
import net.minecraft.client.renderer.block.model.BlockStateModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.function.Predicate;

final class CarveMesher {
	private static final float[] AO = {0.46f, 0.66f, 0.84f, 1f};

	static int openFaces(BlockAndTintGetter level, BlockPos pos) {
		if (Destruct.CARVES.isEmpty()) return 0;
		int open = 0;
		for (Direction d : Direction.values()) {
			BlockPos n = pos.relative(d);
			if (Destruct.at(level, n, level.getBlockState(n)) != null) open |= 1 << d.ordinal();
		}
		return open;
	}

	private record OuterFace(BakedQuad quad, BakedQuad overlay, int edges, float factor) {}

	static void carved(BlockStateModel model, QuadEmitter e, BlockAndTintGetter level, BlockPos pos, BlockState state, RandomSource random, Carve c, Predicate<Direction> cullTest) {
		Carve.Skin skin = Carve.Skin.of(state);
		BitSet solid = c.solid();
		boolean invert = Config.sunkenLights && state.getLightEmission() > 0;
		float fade = Lod.fade(pos);
		long seed = pos.asLong() * 0x9E3779B97F4A7C15L;

		int relief = 0;
		if (fade > 0) {
			List<BlockModelPart> parts = new ArrayList<>();
			model.collectParts(random, parts);
			List<OuterFace> faces = new ArrayList<>(6);
			for (BlockModelPart part : parts) {
				for (int i = 0; i <= ModelHelper.NULL_FACE_ID; i++) {
					Direction cull = ModelHelper.faceFromIndex(i);
					if (cullTest.test(cull)) continue;
					List<BakedQuad> quads = part.getQuads(cull);
					int n = quads.size();
					if (n == 0) continue;
					int[] edges = new int[n];
					int[] owner = new int[n];
					byte[] kind = new byte[n];
					for (int j = 0; j < n; j++) {
						BakedQuad q = quads.get(j);
						Direction[] bd = FaceMesher.borderDirections(q);
						int ed = 0;
						for (int b = 0; b < 4; b++) if (!cullTest.test(bd[b])) ed |= 1 << b;
						edges[j] = ed;
						BakedQuad over = null;
						for (int k = j + 1; k < n && over == null; k++) if (ExtrudedModel.samePlace(q, quads.get(k))) over = quads.get(k);
						owner[j] = j;
						kind[j] = 0;
						int baseIdx = -1;
						for (int k = 0; k < j; k++) {
							if (kind[k] == 0 && ExtrudedModel.samePlace(quads.get(k), q)) { baseIdx = k; break; }
						}
						if (baseIdx >= 0) {
							owner[j] = baseIdx;
							kind[j] = 1;
						}
						float factor = fade * (1 + (((seed >>> 40) + i * 3L + owner[j] * 5L) & 7) * 0.012f + 0.012f);
						BakedQuad base = quads.get(owner[j]);
						Direction d = base.direction();
						e.pushTransform(ExtrudedModel.stretch(d.getAxis().ordinal(), base.position0().get(d.getAxis().ordinal()), factor, -1, 0, 1));
						boolean ok = kind[j] == 0
								? FaceMesher.maskedRelief(q, invert, ed, over, solid, e)
								: FaceMesher.maskedOverlay(q, base, invert, edges[owner[j]], solid, e);
						e.popTransform();
						if (ok) {
							if (kind[j] == 0) {
								relief |= 1 << d.ordinal();
								faces.add(new OuterFace(base, null, ed, factor));
							} else {
								for (int f = 0; f < faces.size(); f++) {
									if (faces.get(f).quad == base) faces.set(f, new OuterFace(base, q, faces.get(f).edges, faces.get(f).factor));
								}
							}
						}
					}
				}
			}

			for (int x = 0; x < faces.size(); x++) {
				for (int y = x + 1; y < faces.size(); y++) {
					OuterFace fa = faces.get(x), fb = faces.get(y);
					Direction da = fa.quad.direction(), db = fb.quad.direction();
					if (da.getAxis() == db.getAxis() || !edgeIntact(solid, da, db)) continue;
					if (fb.overlay != null && fa.overlay == null || fa.overlay == null && fb.overlay == null && da == Direction.UP) {
						OuterFace t = fa; fa = fb; fb = t;
					}
					Mesh m = FaceMesher.corner(fa.quad, fa.overlay, fa.edges, fb.quad, fb.overlay, fb.edges, invert);
					if (m == null) continue;
					int axA = fa.quad.direction().getAxis().ordinal(), axB = fb.quad.direction().getAxis().ordinal();
					e.pushTransform(ExtrudedModel.stretch(axA, fa.quad.position0().get(axA), fa.factor, axB, fb.quad.position0().get(axB), fb.factor));
					m.outputTo(e);
					e.popTransform();
				}
			}
		}
		int rel = relief;
		Vox.mesh(solid, (d, p, uv, boundary) -> {
			if (!boundary || (rel >> d.ordinal() & 1) != 0) return;
			TextureAtlasSprite sp = skin.sprite()[d.ordinal()];
			for (int k = 0; k < 4; k++) e.pos(k, p[k * 3], p[k * 3 + 1], p[k * 3 + 2]).uv(k, sp.getU(uv[k * 2]), sp.getV(uv[k * 2 + 1])).color(k, -1);
			e.nominalFace(d);
			e.cullFace(d);
			e.tintIndex(skin.tintIndex()[d.ordinal()]);
			e.emit();
		});

		int light = Destruct.sampleLight(level, pos);
		Around around = new Around(level, pos, solid);
		int[] aoKey = new int[Vox.N * Vox.N];
		int[] base = new int[3], n = new int[3], v = new int[3];
		float[] uv = new float[2];
		float[][] pts = new float[4][3];
		int[][] corner = {{0, 0}, {1, 0}, {1, 1}, {0, 1}};

		for (Direction d : Direction.values()) {
			int a = d.getAxis().ordinal(), b = (a + 1) % 3, cc = (a + 2) % 3;
			int sgn = d.getAxisDirection().getStep();
			boolean posDir = sgn > 0;
			int[] order = posDir ? new int[]{0, 1, 2, 3} : new int[]{0, 3, 2, 1};
			TextureAtlasSprite sp = skin.sprite()[d.ordinal()];
			int tintIdx = skin.tintIndex()[d.ordinal()];
			int layerStart = posDir ? 0 : 1;
			int layerEnd = posDir ? Vox.N - 1 : Vox.N;

			for (int layer = layerStart; layer < layerEnd; layer++) {
				boolean any = false;
				for (int j = 0; j < Vox.N; j++) {
					for (int i = 0; i < Vox.N; i++) {
						base[a] = layer; base[b] = i; base[cc] = j;
						int idx = Vox.idx(base[0], base[1], base[2]);
						if (!solid.get(idx)) { aoKey[j * Vox.N + i] = 0; continue; }
						n[0] = base[0] + d.getStepX(); n[1] = base[1] + d.getStepY(); n[2] = base[2] + d.getStepZ();
						if (solid.get(Vox.idx(n[0], n[1], n[2]))) { aoKey[j * Vox.N + i] = 0; continue; }
						int key = 1 << 9;
						for (int k = 0; k < 4; k++) {
							int[] cr = corner[order[k]];
							int sb = cr[0] == 0 ? -1 : 1, sc = cr[1] == 0 ? -1 : 1;
							v[0] = n[0]; v[1] = n[1]; v[2] = n[2];
							v[b] += sb;
							boolean s1 = around.solid(v[0], v[1], v[2]);
							v[0] = n[0]; v[1] = n[1]; v[2] = n[2];
							v[cc] += sc;
							boolean s2 = around.solid(v[0], v[1], v[2]);
							v[b] += sb;
							boolean s3 = around.solid(v[0], v[1], v[2]);
							int ao = s1 && s2 ? 0 : 3 - ((s1 ? 1 : 0) + (s2 ? 1 : 0) + (s3 ? 1 : 0));
							key |= ao << (k * 2);
						}
						aoKey[j * Vox.N + i] = key;
						any = true;
					}
				}
				if (!any) continue;
				float plane = (layer + (posDir ? 1 : 0)) / (float) Vox.N;
				for (int j = 0; j < Vox.N; j++) {
					for (int i = 0; i < Vox.N; ) {
						int key = aoKey[j * Vox.N + i];
						if (key == 0) { i++; continue; }

						int a0 = key & 3, a1 = key >> 2 & 3, a2 = key >> 4 & 3, a3 = key >> 6 & 3;
						int i1 = i + 1, j1 = j + 1;
						if (a0 == a1 && a1 == a2 && a2 == a3) {
							while (i1 < Vox.N && aoKey[j * Vox.N + i1] == key) i1++;
							grow:
							while (j1 < Vox.N) {
								for (int x = i; x < i1; x++) if (aoKey[j1 * Vox.N + x] != key) break grow;
								j1++;
							}
						}
						for (int yy = j; yy < j1; yy++) for (int xx = i; xx < i1; xx++) aoKey[yy * Vox.N + xx] = 0;

						float b0 = i / (float) Vox.N, b1 = i1 / (float) Vox.N;
						float c0 = j / (float) Vox.N, c1 = j1 / (float) Vox.N;
						float[][] rect = {{b0, c0}, {b1, c0}, {b1, c1}, {b0, c1}};
						int[] aoArr = {a0, a1, a2, a3};
						for (int k = 0; k < 4; k++) {
							float[] rc = rect[order[k]];
							pts[k][a] = plane;
							pts[k][b] = rc[0];
							pts[k][cc] = rc[1];
						}
						int shift = a0 + a2 < a1 + a3 ? 1 : 0;
						float scorchMul = 1f - c.scorch() * 0.68f;
						for (int k = 0; k < 4; k++) {
							int o = (k + shift) & 3;
							Vox.texUv(d, pts[o][0], pts[o][1], pts[o][2], uv, 0);
							int g = Math.clamp((int) (AO[aoArr[o]] * scorchMul * 255), 18, 255);
							e.pos(k, pts[o][0], pts[o][1], pts[o][2]).uv(k, sp.getU(uv[0]), sp.getV(uv[1]))
								.color(k, 0xFF000000 | g << 16 | g << 8 | g).lightmap(k, light);
						}
						e.nominalFace(d);
						e.cullFace(null);
						e.tintIndex(tintIdx);
						e.ambientOcclusion(TriState.FALSE);
						e.emit();
						i = i1;
					}
				}
			}
		}
	}

	private static boolean edgeIntact(BitSet solid, Direction a, Direction b) {
		int axA = a.getAxis().ordinal(), axB = b.getAxis().ordinal(), axC = 3 - axA - axB;
		int cA = a.getAxisDirection().getStep() > 0 ? Vox.N - 1 : 0;
		int cB = b.getAxisDirection().getStep() > 0 ? Vox.N - 1 : 0;
		int[] p = new int[3];
		p[axA] = cA;
		p[axB] = cB;
		for (int i = 0; i < Vox.N; i++) {
			p[axC] = i;
			if (!solid.get(Vox.idx(p[0], p[1], p[2]))) return false;
		}
		return true;
	}

	private static final class Around {
		private final BitSet self;
		private final BitSet[] side = new BitSet[6];
		private final boolean[] full = new boolean[6];

		Around(BlockAndTintGetter level, BlockPos pos, BitSet self) {
			this.self = self;
			for (Direction d : Direction.values()) {
				BlockPos n = pos.relative(d);
				BlockState ns = level.getBlockState(n);
				Carve nc = Destruct.at(level, n, ns);
				if (nc != null) side[d.ordinal()] = nc.solid();
				else full[d.ordinal()] = ns.isSolidRender();
			}
		}

		boolean solid(int x, int y, int z) {
			int out = (x < 0 || x >= Vox.N ? 1 : 0) + (y < 0 || y >= Vox.N ? 1 : 0) + (z < 0 || z >= Vox.N ? 1 : 0);
			if (out == 0) return self.get(Vox.idx(x, y, z));
			if (out > 1) return false;
			Direction d = x < 0 ? Direction.WEST : x >= Vox.N ? Direction.EAST : y < 0 ? Direction.DOWN : y >= Vox.N ? Direction.UP : z < 0 ? Direction.NORTH : Direction.SOUTH;
			if (full[d.ordinal()]) return true;
			BitSet s = side[d.ordinal()];
			return s != null && s.get(Vox.idx(Math.floorMod(x, Vox.N), Math.floorMod(y, Vox.N), Math.floorMod(z, Vox.N)));
		}
	}
}

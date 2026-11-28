package dev.extrude;

import net.fabricmc.fabric.api.client.model.loading.v1.wrapper.WrapperBlockStateModel;
import net.fabricmc.fabric.api.renderer.v1.mesh.Mesh;
import net.fabricmc.fabric.api.renderer.v1.mesh.QuadEmitter;
import net.fabricmc.fabric.api.renderer.v1.mesh.QuadTransform;
import net.fabricmc.fabric.api.renderer.v1.mesh.ShadeMode;
import net.fabricmc.fabric.api.renderer.v1.model.ModelHelper;
import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.BlockModelPart;
import net.minecraft.client.renderer.block.model.BlockStateModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.MultifaceBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

final class ExtrudedModel extends WrapperBlockStateModel {
	ExtrudedModel(BlockStateModel wrapped) {
		super(wrapped);
	}

	private static final Mesh EMPTY = net.fabricmc.fabric.api.renderer.v1.Renderer.get().mutableMesh().immutableCopy();

	private record Face(BakedQuad quad, BakedQuad overlay, int edges, float factor) {}

	private static final class Scratch {
		final List<BlockModelPart> parts = new ArrayList<>(4);
		final List<Face> faces = new ArrayList<>(6);
		Mesh[] meshes = new Mesh[8];
		int[] owner = new int[8];
		byte[] kind = new byte[8];
		int[] edges = new int[8];

		void ensure(int n) {
			if (meshes.length < n) {
				meshes = new Mesh[n];
				owner = new int[n];
				kind = new byte[n];
			}
			if (edges.length < n) edges = new int[n];
		}
	}

	private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

	@Override
	public void emitQuads(QuadEmitter emitter, BlockAndTintGetter level, BlockPos pos, BlockState state, RandomSource random, Predicate<Direction> cullTest) {
		if (!Destruct.CARVES.isEmpty()) {
			Carve carve = Destruct.at(level, pos, state);
			if (carve != null) {
				CarveMesher.carved(wrapped, emitter, level, pos, state, random, carve, cullTest);
				return;
			}
			int open = CarveMesher.openFaces(level, pos);
			if (open != 0) {
				int[] openLight = new int[6];
				for (Direction d : Direction.values()) {
					if ((open >> d.ordinal() & 1) != 0) openLight[d.ordinal()] = Destruct.sampleLight(level, pos.relative(d));
				}
				emitter.pushTransform(q -> {
					Direction cf = q.cullFace();
					if (cf != null && (open >> cf.ordinal() & 1) != 0) {
						q.cullFace(null);
						int l = openLight[cf.ordinal()];
						for (int k = 0; k < 4; k++) q.lightmap(k, l);
						q.ambientOcclusion(TriState.FALSE);
					}
					return true;
				});
				emitBody(emitter, level, pos, state, random, d -> d != null && (open >> d.ordinal() & 1) == 0 && cullTest.test(d));
				emitter.popTransform();
				return;
			}
		}
		emitBody(emitter, level, pos, state, random, cullTest);
	}

	private void emitBody(QuadEmitter emitter, BlockAndTintGetter level, BlockPos pos, BlockState state, RandomSource random, Predicate<Direction> cullTest) {
		float fade = Lod.fade(pos);
		if (fade <= 0) {
			wrapped.emitQuads(emitter, level, pos, state, random, cullTest);
			return;
		}
		emitExtruded(emitter, level, pos, state, random, cullTest, fade);
	}

	private void emitExtruded(QuadEmitter emitter, BlockAndTintGetter level, BlockPos pos, BlockState state, RandomSource random, Predicate<Direction> cullTest, float fade) {
		Scratch sc = SCRATCH.get();
		List<BlockModelPart> parts = sc.parts;
		parts.clear();
		wrapped.collectParts(random, parts);
		boolean invert = Config.sunkenLights && state.getLightEmission() > 0;
		long seed = pos.asLong() * 0x9E3779B97F4A7C15L;
		List<Face> faces = sc.faces;
		faces.clear();
		for (int pi = 0, pn = parts.size(); pi < pn; pi++) {
			BlockModelPart part = parts.get(pi);
			TriState ao = part.useAmbientOcclusion() ? TriState.DEFAULT : TriState.FALSE;
			for (int i = 0; i <= ModelHelper.NULL_FACE_ID; i++) {
				Direction cull = ModelHelper.faceFromIndex(i);
				if (cullTest.test(cull)) continue;
				List<BakedQuad> quads = part.getQuads(cull);
				int n = quads.size();
				if (n == 0) continue;

				byte coveredCut = -1;
				sc.ensure(n);
				Mesh[] meshes = sc.meshes;
				int[] owner = sc.owner;
				byte[] kind = sc.kind;
				int[] edges = sc.edges;
				for (int j = 0; j < n; j++) {
					BakedQuad q = quads.get(j);

					Direction[] bd = FaceMesher.borderDirections(q);
					int e = 0;
					for (int b = 0; b < 4; b++) if (!cullTest.test(bd[b])) e |= 1 << b;
					edges[j] = e;

					BakedQuad over = null;
					for (int k = j + 1; k < n && over == null; k++) if (samePlace(q, quads.get(k))) over = quads.get(k);
					FaceMesher.Relief r = FaceMesher.relief(q, invert, e, over);
					meshes[j] = r == null ? null : r.mesh();
					owner[j] = j;
					kind[j] = 0;

					for (int k = 0; k < j && meshes[j] == null; k++) {
						if (kind[k] != 0 || !samePlace(quads.get(k), q)) continue;
						meshes[j] = FaceMesher.overlay(q, quads.get(k), invert, edges[k]);
						owner[j] = k;
						kind[j] = 1;
					}
					if (meshes[j] == null && Config.plants) {
						if (coveredCut < 0) coveredCut = (byte) (cull != null && covered(level, pos, cull) ? 1 : 0);
						if (coveredCut == 0) {
							int twin = -1;
							for (int k = 0; k < n && twin < 0; k++) if (k != j && FaceMesher.twins(q, quads.get(k))) twin = k;

							meshes[j] = twin >= 0 && twin < j ? (FaceMesher.cutout(quads.get(twin), true) != null ? EMPTY : null) : FaceMesher.cutout(q, twin >= 0);
							owner[j] = j;
							kind[j] = (byte) (twin >= 0 ? 2 : 3);
						}
					}
				}

				for (int j = 0; j < n; j++) {
					if (meshes[j] != null) continue;
					for (int k = 0; k < n; k++) if (k != j && samePlace(quads.get(j), quads.get(k))) meshes[k] = null;
				}
				for (int j = 0; j < n; j++) {
					if (meshes[j] != null) {
						BakedQuad base = quads.get(owner[j]);
						if (kind[j] == 2) {
							float lift = wallReliefOffset(level, pos, state, base, fade);
							Direction outDir = lift > 0.002f ? wallOutwardDir(base) : null;
							float dx = outDir != null ? outDir.getStepX() * lift : 0f;
							float dy = outDir != null ? outDir.getStepY() * lift : 0f;
							float dz = outDir != null ? outDir.getStepZ() * lift : 0f;

							float shrink = 0.996f - (j & 3) * 0.0006f;
							float yOff = (((seed >>> 32) + j * 7L) & 7) * 0.0004f;
							emitter.pushTransform(q -> {
								for (int v = 0; v < 4; v++) {
									float x = 0.5f + (q.x(v) - 0.5f) * shrink + dx;
									float y = q.y(v) + yOff + dy;
									float z = 0.5f + (q.z(v) - 0.5f) * shrink + dz;
									q.pos(v, x, y, z);
								}
								return true;
							});
							meshes[j].outputTo(emitter);
							emitter.popTransform();
							continue;
						}
						if (kind[j] == 3) {
							Direction d = base.direction();
							float factor = fade * (1 + (((seed >>> 40) + i * 3L + owner[j] * 5L) & 7) * 0.012f + 0.012f);
							emitter.pushTransform(stretch(d.getAxis().ordinal(), base.position0().get(d.getAxis().ordinal()), factor, -1, 0, 1));
							meshes[j].outputTo(emitter);
							emitter.popTransform();
							continue;
						}
						float factor = fade * (1 + (((seed >>> 40) + i * 3L + owner[j] * 5L) & 7) * 0.012f + 0.012f);
						Direction d = base.direction();
						emitter.pushTransform(stretch(d.getAxis().ordinal(), base.position0().get(d.getAxis().ordinal()), factor, -1, 0, 1));
						meshes[j].outputTo(emitter);
						emitter.popTransform();
						if (kind[j] == 0) {
							faces.add(new Face(base, null, edges[owner[j]], factor));
						} else {
							for (int f = 0; f < faces.size(); f++) {
								if (faces.get(f).quad == base) faces.set(f, new Face(base, quads.get(j), faces.get(f).edges, faces.get(f).factor));
							}
						}
					} else {
						emitter.cullFace(cull);
						emitter.fromBakedQuad(quads.get(j));
						emitter.ambientOcclusion(ao);
						emitter.shadeMode(ShadeMode.VANILLA);
						emitter.emit();
					}
				}
			}
		}

		for (int x = 0; x < faces.size(); x++) {
			for (int y = x + 1; y < faces.size(); y++) {
				Face fa = faces.get(x), fb = faces.get(y);
				if (fa.quad.direction().getAxis() == fb.quad.direction().getAxis()) continue;
				if (fb.overlay != null && fa.overlay == null || fa.overlay == null && fb.overlay == null && fa.quad.direction() == Direction.UP) {
					Face t = fa;
					fa = fb;
					fb = t;
				}
				Mesh m = FaceMesher.corner(fa.quad, fa.overlay, fa.edges, fb.quad, fb.overlay, fb.edges, invert);
				if (m == null) continue;
				int axA = fa.quad.direction().getAxis().ordinal(), axB = fb.quad.direction().getAxis().ordinal();
				emitter.pushTransform(stretch(axA, fa.quad.position0().get(axA), fa.factor, axB, fb.quad.position0().get(axB), fb.factor));
				m.outputTo(emitter);
				emitter.popTransform();
			}
		}
	}

	private static Direction wallOutwardDir(BakedQuad q) {
		int ax = q.direction().getAxis().ordinal();
		float coord = q.position0().get(ax);
		return switch (ax) {
			case 0 -> coord < 0.5f ? Direction.EAST : Direction.WEST;
			case 1 -> coord < 0.5f ? Direction.UP : Direction.DOWN;
			default -> coord < 0.5f ? Direction.SOUTH : Direction.NORTH;
		};
	}

	private static float wallReliefOffset(BlockAndTintGetter level, BlockPos pos, BlockState state, BakedQuad q, float fade) {
		var blk = state.getBlock();
		if (!(blk instanceof VineBlock || blk instanceof MultifaceBlock)) return 0f;
		Direction outDir = wallOutwardDir(q);
		Direction wallDir = outDir.getOpposite();
		BlockPos np = pos.relative(wallDir);
		BlockState ns = level.getBlockState(np);
		if (!ns.isSolidRender()) return 0f;
		float rel = Carve.Skin.of(ns).faceRelief()[outDir.ordinal()] * fade;
		int ax = outDir.getAxis().ordinal();
		float baseGap = outDir.getAxisDirection().getStep() > 0 ? q.position0().get(ax) : 1f - q.position0().get(ax);
		return Math.clamp(rel - baseGap + 0.025f, 0f, 0.14f);
	}

	private static boolean covered(BlockAndTintGetter level, BlockPos pos, Direction d) {
		BlockState n = level.getBlockState(pos.relative(d));
		return n.getBlock() instanceof LeavesBlock || n.isSolidRender();
	}

	static boolean samePlace(BakedQuad a, BakedQuad b) {
		return a.direction() == b.direction() && a.position0().equals(b.position0()) && a.position1().equals(b.position1())
				&& a.position2().equals(b.position2()) && a.position3().equals(b.position3());
	}

	static QuadTransform stretch(int axA, float planeA, float fA, int axB, float planeB, float fB) {
		return q -> {
			for (int v = 0; v < 4; v++) {
				float x = q.x(v), y = q.y(v), z = q.z(v);
				switch (axA) {
					case 0 -> x = planeA + (x - planeA) * fA;
					case 1 -> y = planeA + (y - planeA) * fA;
					default -> z = planeA + (z - planeA) * fA;
				}
				switch (axB) {
					case -1 -> {}
					case 0 -> x = planeB + (x - planeB) * fB;
					case 1 -> y = planeB + (y - planeB) * fB;
					default -> z = planeB + (z - planeB) * fB;
				}
				q.pos(v, x, y, z);
			}
			return true;
		};
	}
}

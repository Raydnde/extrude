package dev.extrude;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.fabricmc.fabric.api.renderer.v1.Renderer;
import net.fabricmc.fabric.api.renderer.v1.mesh.MutableMesh;
import net.fabricmc.fabric.api.renderer.v1.mesh.QuadEmitter;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix3d;
import org.joml.Quaterniond;
import org.joml.Vector3d;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

final class Fragment {
	private static final float[] AO = {0.48f, 0.68f, 0.85f, 1.0f};
	static final int STRIDE = 27;

	record Cell(int ox, int oy, int oz, BlockState block, Carve.Skin skin, int[] colors, BitSet vox, int exposed) {}

	final ClientLevel level;
	final List<Cell> cells;
	private final BitSet singleVox;
	private final Long2ObjectOpenHashMap<Cell> cellMap;
	final int minGx, minGy, minGz, maxGx, maxGy, maxGz;
	final int count;
	final double cx, cy, cz;
	final float[] contactPts;
	final int contactCount;
	final double rad;
	final double mass, radius;
	final Matrix3d invInertia = new Matrix3d();
	final Vector3d pos = new Vector3d(), prevPos = new Vector3d(), v = new Vector3d(), w = new Vector3d();
	final Quaterniond q = new Quaterniond(), qPrev = new Quaterniond();
	int still;
	boolean asleep;
	boolean removed;
	int impactCooldown;
	final long born = System.nanoTime();
	double projPx, projNx, projPy, projNy, projPz, projNz;
	boolean projGrounded;
	int cachedLight;
	int lightBx = Integer.MIN_VALUE, lightBy, lightBz;
	final float[] mesh;
	float[] sleepMesh;

	Fragment(ClientLevel level, List<Cell> cells) {
		this.level = level;
		this.cells = cells;
		if (cells.size() == 1 && cells.get(0).ox == 0 && cells.get(0).oy == 0 && cells.get(0).oz == 0) {
			this.singleVox = cells.get(0).vox;
			this.cellMap = null;
		} else {
			this.singleVox = null;
			this.cellMap = new Long2ObjectOpenHashMap<>(cells.size() * 2);
			for (Cell c : cells) cellMap.put(BlockPos.asLong(c.ox, c.oy, c.oz), c);
		}

		int n = 0;
		double sx = 0, sy = 0, sz = 0;
		int mnx = Integer.MAX_VALUE, mny = Integer.MAX_VALUE, mnz = Integer.MAX_VALUE;
		int mxx = Integer.MIN_VALUE, mxy = Integer.MIN_VALUE, mxz = Integer.MIN_VALUE;
		for (Cell c : cells) {
			int gox = c.ox * Vox.N, goy = c.oy * Vox.N, goz = c.oz * Vox.N;
			for (int i = c.vox.nextSetBit(0); i >= 0; i = c.vox.nextSetBit(i + 1)) {
				int gx = gox + Vox.x(i), gy = goy + Vox.y(i), gz = goz + Vox.z(i);
				n++;
				sx += gx + 0.5;
				sy += gy + 0.5;
				sz += gz + 0.5;
				if (gx < mnx) mnx = gx; if (gx > mxx) mxx = gx;
				if (gy < mny) mny = gy; if (gy > mxy) mxy = gy;
				if (gz < mnz) mnz = gz; if (gz > mxz) mxz = gz;
			}
		}
		count = n;
		minGx = mnx; minGy = mny; minGz = mnz;
		maxGx = mxx; maxGy = mxy; maxGz = mxz;
		cx = sx / n;
		cy = sy / n;
		cz = sz / n;
		mass = n / (double) Vox.ALL;

		double m = 1.0 / Vox.ALL, s = 1.0 / Vox.N, self = m * s * s / 6.0;
		double ixx = 0, iyy = 0, izz = 0, ixy = 0, ixz = 0, iyz = 0, r2max = 0;

		int sampleStep = n <= 90 ? 2 : n <= 500 ? 3 : n <= 4096 ? 4 : 6;
		rad = 0.48 / Vox.N;
		List<Float> pts = new ArrayList<>();

		for (Cell c : cells) {
			int gox = c.ox * Vox.N, goy = c.oy * Vox.N, goz = c.oz * Vox.N;
			float[] fr = c.skin.faceRelief();
			for (int i = c.vox.nextSetBit(0); i >= 0; i = c.vox.nextSetBit(i + 1)) {
				int X = Vox.x(i), Y = Vox.y(i), Z = Vox.z(i);
				int gx = gox + X, gy = goy + Y, gz = goz + Z;
				double lx = (gx + 0.5 - cx) * s;
				double ly = (gy + 0.5 - cy) * s;
				double lz = (gz + 0.5 - cz) * s;
				ixx += m * (ly * ly + lz * lz) + self;
				iyy += m * (lx * lx + lz * lz) + self;
				izz += m * (lx * lx + ly * ly) + self;
				ixy -= m * lx * ly;
				ixz -= m * lx * lz;
				iyz -= m * ly * lz;

				boolean onOuterEdge = X == 0 || X == Vox.N - 1 || Y == 0 || Y == Vox.N - 1 || Z == 0 || Z == Vox.N - 1;
				boolean surface = !hasLocalVoxel(gx + 1, gy, gz) || !hasLocalVoxel(gx - 1, gy, gz)
						|| !hasLocalVoxel(gx, gy + 1, gz) || !hasLocalVoxel(gx, gy - 1, gz)
						|| !hasLocalVoxel(gx, gy, gz + 1) || !hasLocalVoxel(gx, gy, gz - 1);
				if (!surface) continue;

				double px = lx, py = ly, pz = lz;
				if (onOuterEdge && c.exposed != 0) {
					if (X == Vox.N - 1 && (c.exposed >> Direction.EAST.ordinal() & 1) != 0) px += fr[Direction.EAST.ordinal()] * 0.55;
					if (X == 0 && (c.exposed >> Direction.WEST.ordinal() & 1) != 0) px -= fr[Direction.WEST.ordinal()] * 0.55;
					if (Y == Vox.N - 1 && (c.exposed >> Direction.UP.ordinal() & 1) != 0) py += fr[Direction.UP.ordinal()] * 0.55;
					if (Y == 0 && (c.exposed >> Direction.DOWN.ordinal() & 1) != 0) py -= fr[Direction.DOWN.ordinal()] * 0.55;
					if (Z == Vox.N - 1 && (c.exposed >> Direction.SOUTH.ordinal() & 1) != 0) pz += fr[Direction.SOUTH.ordinal()] * 0.55;
					if (Z == 0 && (c.exposed >> Direction.NORTH.ordinal() & 1) != 0) pz -= fr[Direction.NORTH.ordinal()] * 0.55;
				}
				r2max = Math.max(r2max, px * px + py * py + pz * pz);

				boolean extremal = gx == mnx || gx == mxx || gy == mny || gy == mxy || gz == mnz || gz == mxz;
				boolean cornerVoxel = ((gx == mnx || gx == mxx ? 1 : 0) + (gy == mny || gy == mxy ? 1 : 0) + (gz == mnz || gz == mxz ? 1 : 0)) >= 2;
				boolean gridPick = (Math.floorMod(gx, sampleStep) == 0 || gx == mxx)
						&& (Math.floorMod(gy, sampleStep) == 0 || gy == mxy)
						&& (Math.floorMod(gz, sampleStep) == 0 || gz == mxz);

				boolean faceSupport = extremal && (
					(gx == mnx || gx == mxx) && (Math.floorMod(gy, sampleStep) == 0 || gy == mxy) && (Math.floorMod(gz, sampleStep) == 0 || gz == mxz) ||
					(gy == mny || gy == mxy) && (Math.floorMod(gx, sampleStep) == 0 || gx == mxx) && (Math.floorMod(gz, sampleStep) == 0 || gz == mxz) ||
					(gz == mnz || gz == mxz) && (Math.floorMod(gx, sampleStep) == 0 || gx == mxx) && (Math.floorMod(gy, sampleStep) == 0 || gy == mxy)
				);
				if (cornerVoxel || gridPick || faceSupport) {
					pts.add((float) px);
					pts.add((float) py);
					pts.add((float) pz);
				}
			}
		}

		if (pts.isEmpty()) {
			pts.add(0f); pts.add(0f); pts.add(0f);
		}

		int rawCount = pts.size() / 3;
		int maxPts = n <= 500 ? 36 : 72;
		if (rawCount > maxPts) {
			float[] thinned = new float[maxPts * 3];
			for (int k = 0; k < maxPts; k++) {
				int src = (int) ((long) k * rawCount / maxPts) * 3;
				thinned[k * 3] = pts.get(src);
				thinned[k * 3 + 1] = pts.get(src + 1);
				thinned[k * 3 + 2] = pts.get(src + 2);
			}
			this.contactPts = thinned;
			this.contactCount = maxPts;
		} else {
			float[] arr = new float[pts.size()];
			for (int k = 0; k < pts.size(); k++) arr[k] = pts.get(k);
			this.contactPts = arr;
			this.contactCount = rawCount;
		}

		radius = Math.sqrt(r2max) + rad;
		invInertia.set(ixx, ixy, ixz, ixy, iyy, iyz, ixz, iyz, izz).invert();
		mesh = buildMesh();
	}

	Fragment(ClientLevel level, BlockState block, Carve.Skin skin, int[] colors, BitSet vox, int exposed) {
		this(level, List.of(new Cell(0, 0, 0, block, skin, colors, vox, exposed)));
	}

	boolean hasLocalVoxel(int gx, int gy, int gz) {
		if (singleVox != null) {
			return gx >= 0 && gy >= 0 && gz >= 0 && gx < Vox.N && gy < Vox.N && gz < Vox.N && singleVox.get(Vox.idx(gx, gy, gz));
		}
		Cell c = cellMap.get(BlockPos.asLong(Math.floorDiv(gx, Vox.N), Math.floorDiv(gy, Vox.N), Math.floorDiv(gz, Vox.N)));
		return c != null && c.vox.get(Vox.idx(Math.floorMod(gx, Vox.N), Math.floorMod(gy, Vox.N), Math.floorMod(gz, Vox.N)));
	}

	Cell cell(int gi) {
		return cells.get(gi >>> 12);
	}

	Vector3d local(int gi, Vector3d dest) {
		Cell c = cells.get(gi >>> 12);
		int i = gi & 0xFFF;
		return dest.set((c.ox * Vox.N + Vox.x(i) + 0.5 - cx) / Vox.N, (c.oy * Vox.N + Vox.y(i) + 0.5 - cy) / Vox.N, (c.oz * Vox.N + Vox.z(i) + 0.5 - cz) / Vox.N);
	}

	Vector3d voxelWorld(int gi, Matrix3d R, Vector3d dest) {
		local(gi, dest);
		R.transform(dest);
		return dest.add(pos);
	}

	int closestVoxel(Vector3d worldPt, Matrix3d R) {
		Matrix3d Rt = new Matrix3d(R).transpose();
		Vector3d lp = Rt.transform(new Vector3d(worldPt).sub(pos)).mul(Vox.N).add(cx, cy, cz);
		int best = 0;
		double bestD2 = Double.MAX_VALUE;
		for (int ci = 0; ci < cells.size(); ci++) {
			Cell c = cells.get(ci);
			int gox = c.ox * Vox.N, goy = c.oy * Vox.N, goz = c.oz * Vox.N;
			for (int i = c.vox.nextSetBit(0); i >= 0; i = c.vox.nextSetBit(i + 1)) {
				double dx = gox + Vox.x(i) + 0.5 - lp.x;
				double dy = goy + Vox.y(i) + 0.5 - lp.y;
				double dz = goz + Vox.z(i) + 0.5 - lp.z;
				double d2 = dx * dx + dy * dy + dz * dz;
				if (d2 < bestD2) {
					bestD2 = d2;
					best = ci << 12 | i;
				}
			}
		}
		return best;
	}

	Matrix3d invInertiaWorld(Matrix3d R, Matrix3d dest) {
		return dest.set(R).mul(invInertia).mul(new Matrix3d(R).transpose());
	}

	void wake() {
		asleep = false;
		still = 0;
		sleepMesh = null;
	}

	float[] sleepMesh() {
		float[] sm = sleepMesh;
		if (sm != null) return sm;
		sm = new float[mesh.length];
		org.joml.Matrix3f m = new org.joml.Matrix3f().set(new org.joml.Quaternionf((float) q.x, (float) q.y, (float) q.z, (float) q.w));
		float m00 = m.m00, m10 = m.m10, m20 = m.m20;
		float m01 = m.m01, m11 = m.m11, m21 = m.m21;
		float m02 = m.m02, m12 = m.m12, m22 = m.m22;
		for (int o = 0; o + STRIDE <= mesh.length; o += STRIDE) {
			for (int k = 0; k < 4; k++) {
				int b = o + k * 6;
				float lx = mesh[b], ly = mesh[b + 1], lz = mesh[b + 2];
				sm[b] = m00 * lx + m10 * ly + m20 * lz;
				sm[b + 1] = m01 * lx + m11 * ly + m21 * lz;
				sm[b + 2] = m02 * lx + m12 * ly + m22 * lz;
				sm[b + 3] = mesh[b + 3];
				sm[b + 4] = mesh[b + 4];
				sm[b + 5] = mesh[b + 5];
			}
			float lnx = mesh[o + 24], lny = mesh[o + 25], lnz = mesh[o + 26];
			sm[o + 24] = m00 * lnx + m10 * lny + m20 * lnz;
			sm[o + 25] = m01 * lnx + m11 * lny + m21 * lnz;
			sm[o + 26] = m02 * lnx + m12 * lny + m22 * lnz;
		}
		sleepMesh = sm;
		return sm;
	}

	void invalidateLight() {
		lightBx = Integer.MIN_VALUE;
	}

	int light() {
		int bx = (int) Math.floor(pos.x), by = (int) Math.floor(pos.y), bz = (int) Math.floor(pos.z);
		if (bx != lightBx || by != lightBy || bz != lightBz) {
			lightBx = bx; lightBy = by; lightBz = bz;
			cachedLight = Destruct.sampleLight(level, new BlockPos(bx, by, bz));
		}
		return cachedLight;
	}

	private static int mulColor(int argb, float factor) {
		if (argb == -1) {
			int g = (int) (factor * 255);
			return 0xFF000000 | g << 16 | g << 8 | g;
		}
		int r = (int) ((argb >> 16 & 255) * factor);
		int g = (int) ((argb >> 8 & 255) * factor);
		int b = (int) ((argb & 255) * factor);
		return 0xFF000000 | r << 16 | g << 8 | b;
	}

	private static boolean touchesFace(BitSet vox, Direction d) {
		int a = d.getAxis().ordinal(), b = (a + 1) % 3, cc = (a + 2) % 3;
		int layer = d.getAxisDirection().getStep() > 0 ? Vox.N - 1 : 0;
		int[] q = new int[3];
		q[a] = layer;
		for (int j = 0; j < Vox.N; j++) {
			q[cc] = j;
			for (int i = 0; i < Vox.N; i++) {
				q[b] = i;
				if (vox.get(Vox.idx(q[0], q[1], q[2]))) return true;
			}
		}
		return false;
	}

	private float[] buildMesh() {
		List<float[]> quads = new ArrayList<>();
		float ox = (float) (cx / Vox.N), oy = (float) (cy / Vox.N), oz = (float) (cz / Vox.N);
		boolean perVoxelAo = count <= 3000;
		float[] uv = new float[2];
		int[] aoKey = new int[Vox.N * Vox.N];
		int[] base = new int[3], gn = new int[3], v = new int[3];
		float[][] pts = new float[4][3];
		int[][] corner = {{0, 0}, {1, 0}, {1, 1}, {0, 1}};

		for (Cell c : cells) {
			float bx = c.ox - ox, by = c.oy - oy, bz = c.oz - oz;
			int relief = 0;

			if (c.exposed != 0 && count >= 75) {
				MutableMesh mm = null;
				QuadEmitter e = null;
				for (Direction d : Direction.values()) {
					if ((c.exposed >> d.ordinal() & 1) == 0) continue;
					if (!touchesFace(c.vox, d)) continue;
					BakedQuad q = c.skin.quad()[d.ordinal()];
					if (q == null) continue;
					if (mm == null) {
						mm = Renderer.get().mutableMesh();
						e = mm.emitter();
					}
					BakedQuad ov = c.skin.overlay()[d.ordinal()];
					if (FaceMesher.maskedRelief(q, false, 15, ov, c.vox, e)) {
						relief |= 1 << d.ordinal();
						if (ov != null) FaceMesher.maskedOverlay(ov, q, false, 15, c.vox, e);
					}
				}
				if (mm != null) {
					mm.forEach(qv -> {
						float[] o = new float[STRIDE];
						int ti = qv.tintIndex();
						float colBits = Float.intBitsToFloat(ti < 0 ? -1 : tint(c, ti));
						for (int k = 0; k < 4; k++) {
							o[k * 6] = qv.x(k) + bx;
							o[k * 6 + 1] = qv.y(k) + by;
							o[k * 6 + 2] = qv.z(k) + bz;
							o[k * 6 + 3] = qv.u(k);
							o[k * 6 + 4] = qv.v(k);
							o[k * 6 + 5] = colBits;
						}
						var nrm = qv.faceNormal();
						o[24] = nrm.x();
						o[25] = nrm.y();
						o[26] = nrm.z();
						quads.add(o);
					});
				}
			}

			int rel = relief;
			if (!perVoxelAo) {
				Vox.mesh(c.vox, (d, p, uvs, boundary) -> {
					if (boundary && (rel >> d.ordinal() & 1) != 0) return;
					if (boundary && cellMap != null) {
						Cell nb = cellMap.get(BlockPos.asLong(c.ox + d.getStepX(), c.oy + d.getStepY(), c.oz + d.getStepZ()));
						if (nb != null && nb.vox.cardinality() == Vox.ALL) return;
					}
					TextureAtlasSprite sp = c.skin.sprite()[d.ordinal()];
					float[] o = new float[STRIDE];
					float colBits = Float.intBitsToFloat(c.colors[d.ordinal()]);
					for (int k = 0; k < 4; k++) {
						o[k * 6] = p[k * 3] + bx;
						o[k * 6 + 1] = p[k * 3 + 1] + by;
						o[k * 6 + 2] = p[k * 3 + 2] + bz;
						o[k * 6 + 3] = sp.getU(uvs[k * 2]);
						o[k * 6 + 4] = sp.getV(uvs[k * 2 + 1]);
						o[k * 6 + 5] = colBits;
					}
					o[24] = d.getStepX();
					o[25] = d.getStepY();
					o[26] = d.getStepZ();
					quads.add(o);
				});
				continue;
			}

			int gox = c.ox * Vox.N, goy = c.oy * Vox.N, goz = c.oz * Vox.N;
			for (Direction d : Direction.values()) {
				int a = d.getAxis().ordinal(), b = (a + 1) % 3, cc = (a + 2) % 3;
				int sgn = d.getAxisDirection().getStep();
				boolean posDir = sgn > 0;
				int[] order = posDir ? new int[]{0, 1, 2, 3} : new int[]{0, 3, 2, 1};
				TextureAtlasSprite sp = c.skin.sprite()[d.ordinal()];
				int baseCol = c.colors[d.ordinal()];
				boolean skipBoundary = (rel >> d.ordinal() & 1) != 0;

				for (int layer = 0; layer < Vox.N; layer++) {
					boolean boundary = posDir ? layer == Vox.N - 1 : layer == 0;
					if (boundary && skipBoundary) continue;
					boolean any = false;
					for (int j = 0; j < Vox.N; j++) {
						for (int i = 0; i < Vox.N; i++) {
							base[a] = layer; base[b] = i; base[cc] = j;
							if (!c.vox.get(Vox.idx(base[0], base[1], base[2]))) { aoKey[j * Vox.N + i] = 0; continue; }
							gn[0] = gox + base[0] + d.getStepX();
							gn[1] = goy + base[1] + d.getStepY();
							gn[2] = goz + base[2] + d.getStepZ();
							if (hasLocalVoxel(gn[0], gn[1], gn[2])) { aoKey[j * Vox.N + i] = 0; continue; }
							int key = 1 << 9;
							for (int k = 0; k < 4; k++) {
								int[] cr = corner[order[k]];
								int sb = cr[0] == 0 ? -1 : 1, sc = cr[1] == 0 ? -1 : 1;
								v[0] = gn[0]; v[1] = gn[1]; v[2] = gn[2];
								v[b] += sb;
								boolean s1 = hasLocalVoxel(v[0], v[1], v[2]);
								v[0] = gn[0]; v[1] = gn[1]; v[2] = gn[2];
								v[cc] += sc;
								boolean s2 = hasLocalVoxel(v[0], v[1], v[2]);
								v[b] += sb;
								boolean s3 = hasLocalVoxel(v[0], v[1], v[2]);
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
							} else if ((posDir && a0 == a1 && a3 == a2) || (!posDir && a0 == a3 && a1 == a2)) {
								while (i1 < Vox.N && aoKey[j * Vox.N + i1] == key) i1++;
							} else if ((posDir && a0 == a3 && a1 == a2) || (!posDir && a0 == a1 && a3 == a2)) {
								while (j1 < Vox.N && aoKey[j1 * Vox.N + i] == key) j1++;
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
							float[] o = new float[STRIDE];
							for (int k = 0; k < 4; k++) {
								int idx = (k + shift) & 3;
								Vox.texUv(d, pts[idx][0], pts[idx][1], pts[idx][2], uv, 0);
								o[k * 6] = pts[idx][0] + bx;
								o[k * 6 + 1] = pts[idx][1] + by;
								o[k * 6 + 2] = pts[idx][2] + bz;
								o[k * 6 + 3] = sp.getU(uv[0]);
								o[k * 6 + 4] = sp.getV(uv[1]);
								o[k * 6 + 5] = Float.intBitsToFloat(mulColor(baseCol, AO[aoArr[idx]]));
							}
							o[24] = d.getStepX();
							o[25] = d.getStepY();
							o[26] = d.getStepZ();
							quads.add(o);
							i = i1;
						}
					}
				}
			}
		}
		float[] out = new float[quads.size() * STRIDE];
		for (int k = 0; k < quads.size(); k++) System.arraycopy(quads.get(k), 0, out, k * STRIDE, STRIDE);
		return out;
	}

	private static int tint(Cell c, int tintIndex) {
		for (int d = 0; d < 6; d++) if (c.skin.tintIndex()[d] == tintIndex) return c.colors[d];
		return -1;
	}
}

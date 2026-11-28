package dev.extrude;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3d;
import org.joml.Matrix3f;
import org.joml.Quaterniond;
import org.joml.Vector3d;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class Physics {
	static final int SUB = 4, ITER = 8;
	static final double G = 9.8, MU = 0.62, MAX_V = 26, MAX_W = 28;
	private static final int MAX_WORLD_CONTACTS = 48, MAX_PAIR_CONTACTS = 16;
	private static final double IMPACT_MIN_SPEED = 4.0;
	static final List<Fragment> all = new ArrayList<>();

	private static final class Contact {
		Fragment a, b;
		final Vector3d ra = new Vector3d(), rb = new Vector3d(), n = new Vector3d();
		double depth, jn, jf, jt;
		final Matrix3d ia = new Matrix3d(), ib = new Matrix3d();
	}

	private record Impact(Vector3d point, double speed) {}

	private static final Long2ByteOpenHashMap blockKind = new Long2ByteOpenHashMap();
	private static final Long2ObjectOpenHashMap<Carve> blockCarve = new Long2ObjectOpenHashMap<>();
	private static final Long2FloatOpenHashMap blockTopRelief = new Long2FloatOpenHashMap();
	private static final Long2ObjectOpenHashMap<List<AABB>> nonFullShapes = new Long2ObjectOpenHashMap<>();
	private static int cacheAge;

	static void invalidateWorldCache() {
		clearWorldCache();
		cacheAge = 0;
	}

	private static final Long2ObjectOpenHashMap<List<Fragment>> broadphase = new Long2ObjectOpenHashMap<>();
	private static final LongOpenHashSet testedPairs = new LongOpenHashSet();
	private static final Map<Fragment, Impact> tickImpacts = new HashMap<>();
	private static final List<Contact> pool = new ArrayList<>(512);
	private static int poolIdx = 0;

	private static Contact allocContact() {
		if (poolIdx < pool.size()) {
			Contact c = pool.get(poolIdx++);
			c.a = c.b = null;
			c.jn = c.jf = c.jt = 0;
			return c;
		}
		Contact c = new Contact();
		pool.add(c);
		poolIdx++;
		return c;
	}

	static void add(Fragment f) {
		all.add(f);
		f.prevPos.set(f.pos);
		f.qPrev.set(f.q);
	}

	static void remove(Fragment f) {
		f.removed = true;
		all.remove(f);
	}

	static void clear() {
		for (Fragment f : all) f.removed = true;
		all.clear();
		clearWorldCache();
		tickImpacts.clear();
	}

	private static void clearWorldCache() {
		blockKind.clear();
		blockCarve.clear();
		blockTopRelief.clear();
		nonFullShapes.clear();
	}

	static void wakeNear(double x, double y, double z, double r) {
		for (Fragment f : all) {
			double rr = r + f.radius;
			if (f.pos.distanceSquared(x, y, z) < rr * rr) f.wake();
		}
	}

	static void invalidateLightNear(double x, double y, double z, double r) {
		for (Fragment f : all) {
			double rr = r + f.radius;
			if (f.pos.distanceSquared(x, y, z) < rr * rr) f.invalidateLight();
		}
	}

	static void push(Fragment f, Vector3d p, Vector3d impulse) {
		Matrix3d R = new Matrix3d().set(f.q);
		Vector3d r = new Vector3d(p).sub(f.pos);
		f.v.fma(1 / f.mass, impulse);
		f.w.add(f.invInertiaWorld(R, new Matrix3d()).transform(r.cross(impulse, new Vector3d())));
		f.wake();
	}

	private static final BlockPos.MutableBlockPos queryPos = new BlockPos.MutableBlockPos();

	private static byte kind(ClientLevel level, int bx, int by, int bz) {
		long key = BlockPos.asLong(bx, by, bz);
		byte k = blockKind.getOrDefault(key, (byte) -1);
		if (k >= 0) return k;
		queryPos.set(bx, by, bz);
		BlockState st = level.getBlockState(queryPos);
		if (st.isAir()) {
			blockKind.put(key, (byte) 0);
			return 0;
		}
		Carve c = Destruct.at(level, queryPos, st);
		if (c != null) {
			blockCarve.put(key, c);
			blockKind.put(key, (byte) 2);
			return 2;
		}
		if (st.isCollisionShapeFullBlock(level, queryPos)) {
			float topR = 0f;
			BlockPos above = queryPos.above();
			BlockState as = level.getBlockState(above);
			if (as.isAir() || (!as.isCollisionShapeFullBlock(level, above) && Destruct.at(level, above, as) == null)) {
				float fade = Lod.fade(queryPos);
				if (fade > 0.05f) topR = Carve.Skin.of(st).topRelief() * fade;
			}
			blockTopRelief.put(key, topR);
			blockKind.put(key, (byte) 1);
			return 1;
		}
		var shape = st.getCollisionShape(level, queryPos);
		if (shape.isEmpty()) {
			blockKind.put(key, (byte) 0);
			return 0;
		}
		nonFullShapes.put(key, shape.toAabbs().stream().map(b -> b.move(bx, by, bz)).toList());
		blockKind.put(key, (byte) 3);
		return 3;
	}

	private static boolean worldVoxelSolid(ClientLevel level, int gvx, int gvy, int gvz) {
		int bx = Math.floorDiv(gvx, Vox.N), by = Math.floorDiv(gvy, Vox.N), bz = Math.floorDiv(gvz, Vox.N);
		byte k = kind(level, bx, by, bz);
		if (k == 1) return true;
		if (k == 2) {
			Carve c = blockCarve.get(BlockPos.asLong(bx, by, bz));
			return c != null && c.solid().get(Vox.idx(Math.floorMod(gvx, Vox.N), Math.floorMod(gvy, Vox.N), Math.floorMod(gvz, Vox.N)));
		}
		return false;
	}

	static boolean collideWorldBox(ClientLevel level, double px, double py, double pz,
	                               double radX, double radY, double radZ,
	                               Vector3d outNormal, double[] outDepth) {
		double maxR = Math.max(radX, Math.max(radY, radZ));

		int bx0 = (int) Math.floor(px - maxR), bx1 = (int) Math.floor(px + maxR);
		int by0 = (int) Math.floor(py - maxR - 0.12), by1 = (int) Math.floor(py + maxR);
		int bz0 = (int) Math.floor(pz - maxR), bz1 = (int) Math.floor(pz + maxR);

		double bestDepth = 0;
		double bnx = 0, bny = 0, bnz = 0;

		for (int bx = bx0; bx <= bx1; bx++) {
			for (int by = by0; by <= by1; by++) {
				for (int bz = bz0; bz <= bz1; bz++) {
					byte k = kind(level, bx, by, bz);
					if (k == 0) continue;
					long key = BlockPos.asLong(bx, by, bz);

					if (k == 1) {
						double minX = bx, maxX = bx + 1.0;
						double minY = by, maxY = by + 1.0 + blockTopRelief.get(key);
						double minZ = bz, maxZ = bz + 1.0;
						if (px < minX - radX || px > maxX + radX || py < minY - radY || py > maxY + radY || pz < minZ - radZ || pz > maxZ + radZ)
							continue;

						double penNegX = (px + radX) - minX;
						double penPosX = maxX - (px - radX);
						double penNegY = (py + radY) - minY;
						double penPosY = maxY - (py - radY);
						double penNegZ = (pz + radZ) - minZ;
						double penPosZ = maxZ - (pz - radZ);

						double minPen = Double.MAX_VALUE;
						double nx = 0, ny = 0, nz = 0;
						if (penPosY > 0 && penPosY < minPen && kind(level, bx, by + 1, bz) != 1) { minPen = penPosY; nx = 0; ny = 1; nz = 0; }
						if (penNegY > 0 && penNegY < minPen && kind(level, bx, by - 1, bz) != 1) { minPen = penNegY; nx = 0; ny = -1; nz = 0; }
						if (penPosX > 0 && penPosX < minPen && kind(level, bx + 1, by, bz) != 1) { minPen = penPosX; nx = 1; ny = 0; nz = 0; }
						if (penNegX > 0 && penNegX < minPen && kind(level, bx - 1, by, bz) != 1) { minPen = penNegX; nx = -1; ny = 0; nz = 0; }
						if (penPosZ > 0 && penPosZ < minPen && kind(level, bx, by, bz + 1) != 1) { minPen = penPosZ; nx = 0; ny = 0; nz = 1; }
						if (penNegZ > 0 && penNegZ < minPen && kind(level, bx, by, bz - 1) != 1) { minPen = penNegZ; nx = 0; ny = 0; nz = -1; }

						if (minPen < Double.MAX_VALUE && minPen > bestDepth) {
							bestDepth = minPen;
							bnx = nx; bny = ny; bnz = nz;
						}
					} else if (k == 2) {
						Carve c = blockCarve.get(key);
						if (c == null) continue;
						BitSet solid = c.solid();
						double s = 1.0 / Vox.N;
						int vx0 = Math.max(0, (int) Math.floor((px - radX - bx) * Vox.N));
						int vx1 = Math.min(Vox.N - 1, (int) Math.floor((px + radX - bx) * Vox.N));
						int vy0 = Math.max(0, (int) Math.floor((py - radY - by) * Vox.N));
						int vy1 = Math.min(Vox.N - 1, (int) Math.floor((py + radY - by) * Vox.N));
						int vz0 = Math.max(0, (int) Math.floor((pz - radZ - bz) * Vox.N));
						int vz1 = Math.min(Vox.N - 1, (int) Math.floor((pz + radZ - bz) * Vox.N));
						int gox = bx * Vox.N, goy = by * Vox.N, goz = bz * Vox.N;

						for (int vx = vx0; vx <= vx1; vx++) {
							for (int vy = vy0; vy <= vy1; vy++) {
								for (int vz = vz0; vz <= vz1; vz++) {
									if (!solid.get(Vox.idx(vx, vy, vz))) continue;
									double vMinX = bx + vx * s, vMaxX = vMinX + s;
									double vMinY = by + vy * s, vMaxY = vMinY + s;
									double vMinZ = bz + vz * s, vMaxZ = vMinZ + s;
									double penPosY = vMaxY - (py - radY);
									double penNegY = (py + radY) - vMinY;
									double penPosX = vMaxX - (px - radX);
									double penNegX = (px + radX) - vMinX;
									double penPosZ = vMaxZ - (pz - radZ);
									double penNegZ = (pz + radZ) - vMinZ;
									if (penPosY <= 0 || penNegY <= 0 || penPosX <= 0 || penNegX <= 0 || penPosZ <= 0 || penNegZ <= 0)
										continue;

									double minPen = Double.MAX_VALUE;
									double nx = 0, ny = 0, nz = 0;
									int gx = gox + vx, gy = goy + vy, gz = goz + vz;
									if (penPosY < minPen && !worldVoxelSolid(level, gx, gy + 1, gz)) { minPen = penPosY; nx = 0; ny = 1; nz = 0; }
									if (penNegY < minPen && !worldVoxelSolid(level, gx, gy - 1, gz)) { minPen = penNegY; nx = 0; ny = -1; nz = 0; }
									if (penPosX < minPen && !worldVoxelSolid(level, gx + 1, gy, gz)) { minPen = penPosX; nx = 1; ny = 0; nz = 0; }
									if (penNegX < minPen && !worldVoxelSolid(level, gx - 1, gy, gz)) { minPen = penNegX; nx = -1; ny = 0; nz = 0; }
									if (penPosZ < minPen && !worldVoxelSolid(level, gx, gy, gz + 1)) { minPen = penPosZ; nx = 0; ny = 0; nz = 1; }
									if (penNegZ < minPen && !worldVoxelSolid(level, gx, gy, gz - 1)) { minPen = penNegZ; nx = 0; ny = 0; nz = -1; }
									if (minPen < Double.MAX_VALUE && minPen > bestDepth) {
										bestDepth = minPen;
										bnx = nx; bny = ny; bnz = nz;
									}
								}
							}
						}
					} else {
						List<AABB> boxes = nonFullShapes.get(key);
						if (boxes == null) continue;
						for (AABB b : boxes) {
							if (px < b.minX - radX || px > b.maxX + radX || py < b.minY - radY || py > b.maxY + radY || pz < b.minZ - radZ || pz > b.maxZ + radZ)
								continue;
							double penPosY = b.maxY - (py - radY), penNegY = (py + radY) - b.minY;
							double penPosX = b.maxX - (px - radX), penNegX = (px + radX) - b.minX;
							double penPosZ = b.maxZ - (pz - radZ), penNegZ = (pz + radZ) - b.minZ;
							double minPen = penPosY;
							double nx = 0, ny = 1, nz = 0;
							if (penNegY < minPen) { minPen = penNegY; nx = 0; ny = -1; nz = 0; }
							if (penPosX < minPen) { minPen = penPosX; nx = 1; ny = 0; nz = 0; }
							if (penNegX < minPen) { minPen = penNegX; nx = -1; ny = 0; nz = 0; }
							if (penPosZ < minPen) { minPen = penPosZ; nx = 0; ny = 0; nz = 1; }
							if (penNegZ < minPen) { minPen = penNegZ; nx = 0; ny = 0; nz = -1; }
							if (minPen > bestDepth) {
								bestDepth = minPen;
								bnx = nx; bny = ny; bnz = nz;
							}
						}
					}
				}
			}
		}
		if (bestDepth <= 0) return false;
		outNormal.set(bnx, bny, bnz);
		outDepth[0] = bestDepth;
		return true;
	}

	static boolean collideWorldObb(ClientLevel level, double px, double py, double pz,
	                               float hx, float hy, float hz, Matrix3f rot,
	                               Vector3d outNormal, double[] outDepth) {
		double rx = Math.abs(rot.m00) * hx + Math.abs(rot.m10) * hy + Math.abs(rot.m20) * hz;
		double ry = Math.abs(rot.m01) * hx + Math.abs(rot.m11) * hy + Math.abs(rot.m21) * hz;
		double rz = Math.abs(rot.m02) * hx + Math.abs(rot.m12) * hy + Math.abs(rot.m22) * hz;
		return collideWorldBox(level, px, py, pz, rx, ry, rz, outNormal, outDepth);
	}

	static void step(Minecraft mc) {
		ClientLevel level = mc.level;
		if (level == null || mc.isPaused()) return;
		if (++cacheAge >= 20 || blockKind.size() > 4096) {
			clearWorldCache();
			cacheAge = 0;
		}
		if (all.isEmpty()) return;
		tickImpacts.clear();

		if (mc.player != null) {
			Vec3 pPos = mc.player.position();
			Vec3 pVel = mc.player.getDeltaMovement();
			double pSpd = Math.hypot(pVel.x, pVel.z);
			if (pSpd > 0.04) {
				double pr = 0.42;
				for (Fragment f : all) {
					if (f.mass > 1.2) continue;
					double dx = f.pos.x - pPos.x, dz = f.pos.z - pPos.z;
					double dy = f.pos.y - (pPos.y + 0.5);
					double dist = Math.hypot(dx, dz);
					if (Math.abs(dy) < 0.85 && dist < pr + f.radius && dist > 1e-4) {
						double strength = Math.min(3.8, pSpd * 16.0) * Math.clamp(0.18 / Math.max(0.01, f.mass), 0.3, 1.35);
						Vector3d imp = new Vector3d(dx / dist * 0.6 + pVel.x * 6.5, 0.45, dz / dist * 0.6 + pVel.z * 6.5).normalize(f.mass * strength);
						push(f, new Vector3d(pPos.x, f.pos.y - f.radius * 0.3, pPos.z), imp);
					}
				}
			}
		}

		boolean anyAwake = false;
		double maxV2 = 0, maxW2 = 0;
		for (int i = 0, n = all.size(); i < n; i++) {
			Fragment f = all.get(i);
			f.prevPos.set(f.pos);
			f.qPrev.set(f.q);
			if (f.impactCooldown > 0) f.impactCooldown--;
			if (!f.asleep) {
				anyAwake = true;
				double v2 = f.v.lengthSquared(), w2 = f.w.lengthSquared();
				if (v2 > maxV2) maxV2 = v2;
				if (w2 > maxW2) maxW2 = w2;
			}
		}
		if (!anyAwake) return;

		boolean fast = maxV2 > 9.0 || maxW2 > 16.0;
		int sub = fast ? SUB : 2;
		int iter = fast ? ITER : 5;
		double dt = 1.0 / 20.0 / sub;
		List<Contact> cs = new ArrayList<>(256);
		for (int s = 0; s < sub; s++) {
			cs.clear();
			poolIdx = 0;
			for (int i = 0, n = all.size(); i < n; i++) {
				Fragment f = all.get(i);
				if (f.asleep) continue;
				f.v.y -= G * dt;
				f.projPx = f.projNx = f.projPy = f.projNy = f.projPz = f.projNz = 0;
				f.projGrounded = false;
				worldContacts(level, f, cs);
			}
			pairContacts(cs);
			for (int it = 0; it < iter; it++) {
				for (int i = 0, cn = cs.size(); i < cn; i++) solve(cs.get(i), dt, it == 0);
			}

			for (int i = 0, cn = cs.size(); i < cn; i++) {
				Contact c = cs.get(i);
				if (c.b != null) continue;
				Fragment f = c.a;
				if (c.n.y > 0.5) f.projGrounded = true;
				double d = c.depth - 0.002;
				if (d <= 0) continue;
				double cx = c.n.x * d, cy = c.n.y * d, cz = c.n.z * d;
				if (cx > f.projPx) f.projPx = cx; else if (-cx > f.projNx) f.projNx = -cx;
				if (cy > f.projPy) f.projPy = cy; else if (-cy > f.projNy) f.projNy = -cy;
				if (cz > f.projPz) f.projPz = cz; else if (-cz > f.projNz) f.projNz = -cz;
			}
			for (int i = 0, n = all.size(); i < n; i++) {
				Fragment f = all.get(i);
				if (f.asleep) continue;
				double dx = Math.clamp((f.projPx - f.projNx) * 0.35, -0.025, 0.025);
				double dy = Math.clamp((f.projPy - f.projNy) * 0.45, -0.025, 0.030);
				double dz = Math.clamp((f.projPz - f.projNz) * 0.35, -0.025, 0.025);
				f.pos.add(dx, dy, dz);
				if (f.projGrounded) f.w.mul(0.965);
				if (f.v.lengthSquared() > MAX_V * MAX_V) f.v.normalize(MAX_V);
				if (f.w.lengthSquared() > MAX_W * MAX_W) f.w.normalize(MAX_W);
				f.pos.fma(dt, f.v);
				double wl = f.w.length();
				if (wl > 1e-9) f.q.premul(new Quaterniond().fromAxisAngleRad(f.w.x / wl, f.w.y / wl, f.w.z / wl, wl * dt)).normalize();
			}
		}

		int minY = level.getMinY() - 32;
		for (int i = all.size() - 1; i >= 0; i--) {
			Fragment f = all.get(i);
			if (f.pos.y < minY || f.removed) {
				remove(f);
				continue;
			}
			if (!f.asleep) {
				if (f.v.lengthSquared() < 0.03 && f.w.lengthSquared() < 0.12) {
					if (++f.still > 8) {
						f.asleep = true;
						f.v.zero();
						f.w.zero();
					}
				} else {
					f.still = 0;
				}
				f.v.mul(0.992);
				f.w.mul(0.97);
			}
		}

		if (!tickImpacts.isEmpty()) {
			for (var en : new ArrayList<>(tickImpacts.entrySet())) {
				Fragment f = en.getKey();
				if (f.removed || f.impactCooldown > 0) continue;
				f.impactCooldown = 10;
				Destruct.onImpact(mc, f, en.getValue().point(), en.getValue().speed());
			}
			tickImpacts.clear();
		}
	}

	private static final Matrix3d tmpR = new Matrix3d(), tmpIw = new Matrix3d();
	private static final Matrix3d tmpRa = new Matrix3d(), tmpRb = new Matrix3d(), tmpRbt = new Matrix3d(), tmpRat = new Matrix3d();
	private static final Matrix3d tmpIa = new Matrix3d(), tmpIb = new Matrix3d();
	private static final Vector3d tmpP = new Vector3d(), tmpN = new Vector3d(), tmpLoc = new Vector3d();
	private static final double[] tmpDepth = new double[1];

	private static void worldContacts(ClientLevel level, Fragment f, List<Contact> out) {
		int x0 = (int) Math.floor(f.pos.x - f.radius), x1 = (int) Math.floor(f.pos.x + f.radius);
		int y0 = (int) Math.floor(f.pos.y - f.radius - 0.12), y1 = (int) Math.floor(f.pos.y + f.radius);
		int z0 = (int) Math.floor(f.pos.z - f.radius), z1 = (int) Math.floor(f.pos.z + f.radius);
		boolean anySolid = false;
		for (int x = x0; x <= x1 && !anySolid; x++)
			for (int y = y0; y <= y1 && !anySolid; y++)
				for (int z = z0; z <= z1 && !anySolid; z++)
					anySolid = kind(level, x, y, z) != 0;
		if (!anySolid) return;

		tmpR.set(f.q);
		f.invInertiaWorld(tmpR, tmpIw);
		float[] pts = f.contactPts;
		double rad = f.rad;
		int added = 0;

		for (int i = 0; i < f.contactCount; i++) {
			int b = i * 3;
			tmpP.set(pts[b], pts[b + 1], pts[b + 2]);
			tmpR.transform(tmpP).add(f.pos);
			if (!collideWorldBox(level, tmpP.x, tmpP.y, tmpP.z, rad, rad, rad, tmpN, tmpDepth)) continue;
			Contact c = allocContact();
			c.a = f;
			c.b = null;
			c.n.set(tmpN);
			c.depth = tmpDepth[0];
			c.ra.set(tmpP).sub(f.pos).fma(-rad, c.n);
			c.ia.set(tmpIw);
			out.add(c);
			if (++added >= MAX_WORLD_CONTACTS) break;
		}
	}

	private static void pairContacts(List<Contact> out) {
		int n = all.size();
		if (n < 2) return;
		broadphase.clear();
		testedPairs.clear();

		for (int i = 0; i < n; i++) {
			Fragment f = all.get(i);
			double r = f.radius;
			int gx0 = (int) Math.floor(f.pos.x - r), gx1 = (int) Math.floor(f.pos.x + r);
			int gy0 = (int) Math.floor(f.pos.y - r), gy1 = (int) Math.floor(f.pos.y + r);
			int gz0 = (int) Math.floor(f.pos.z - r), gz1 = (int) Math.floor(f.pos.z + r);
			for (int gx = gx0; gx <= gx1; gx++)
				for (int gy = gy0; gy <= gy1; gy++)
					for (int gz = gz0; gz <= gz1; gz++) {
						long ck = BlockPos.asLong(gx, gy, gz);
						List<Fragment> cell = broadphase.get(ck);
						if (cell == null) {
							cell = new ArrayList<>(4);
							broadphase.put(ck, cell);
						}
						cell.add(f);
					}
		}

		for (List<Fragment> cell : broadphase.values()) {
			int sz = cell.size();
			if (sz < 2) continue;
			for (int i = 0; i < sz; i++) {
				Fragment a = cell.get(i);
				for (int j = i + 1; j < sz; j++) {
					Fragment b = cell.get(j);
					if (a.asleep && b.asleep) continue;
					double r = a.radius + b.radius;
					if (a.pos.distanceSquared(b.pos) > r * r) continue;
					int iaId = System.identityHashCode(a), ibId = System.identityHashCode(b);
					long pairKey = iaId < ibId ? ((long) iaId << 32) | (ibId & 0xFFFFFFFFL) : ((long) ibId << 32) | (iaId & 0xFFFFFFFFL);
					if (!testedPairs.add(pairKey)) continue;

					collidePair(a, b, out);
				}
			}
		}
	}

	private static void collidePair(Fragment a, Fragment b, List<Contact> out) {
		tmpRa.set(a.q);
		tmpRb.set(b.q);
		tmpRat.set(tmpRa).transpose();
		tmpRbt.set(tmpRb).transpose();
		a.invInertiaWorld(tmpRa, tmpIa);
		b.invInertiaWorld(tmpRb, tmpIb);

		int before = out.size();
		testPointsAgainstBody(a, b, tmpRa, tmpRb, tmpRbt, tmpIa, tmpIb, out, MAX_PAIR_CONTACTS / 2);
		testPointsAgainstBody(b, a, tmpRb, tmpRa, tmpRat, tmpIb, tmpIa, out, MAX_PAIR_CONTACTS / 2);

		int added = out.size() - before;
		if (added == 0) return;

		if (a.asleep && (b.v.lengthSquared() > 0.16 || b.w.lengthSquared() > 0.5)) a.wake();
		if (b.asleep && (a.v.lengthSquared() > 0.16 || a.w.lengthSquared() > 0.5)) b.wake();
	}

	private static void testPointsAgainstBody(Fragment src, Fragment dst,
	                                          Matrix3d Rsrc, Matrix3d Rdst, Matrix3d RdstT,
	                                          Matrix3d Isrc, Matrix3d Idst,
	                                          List<Contact> out, int limit) {
		float[] pts = src.contactPts;
		double radVox = src.rad * Vox.N;
		int added = 0;

		for (int i = 0; i < src.contactCount; i++) {
			int off = i * 3;
			tmpP.set(pts[off], pts[off + 1], pts[off + 2]);
			Rsrc.transform(tmpP).add(src.pos);

			tmpLoc.set(tmpP).sub(dst.pos);
			RdstT.transform(tmpLoc).mul(Vox.N).add(dst.cx, dst.cy, dst.cz);
			if (tmpLoc.x < dst.minGx - radVox || tmpLoc.x > dst.maxGx + 1 + radVox
					|| tmpLoc.y < dst.minGy - radVox || tmpLoc.y > dst.maxGy + 1 + radVox
					|| tmpLoc.z < dst.minGz - radVox || tmpLoc.z > dst.maxGz + 1 + radVox) continue;

			int vx = (int) Math.floor(tmpLoc.x), vy = (int) Math.floor(tmpLoc.y), vz = (int) Math.floor(tmpLoc.z);

			int hitX = vx, hitY = vy, hitZ = vz;
			boolean hit = dst.hasLocalVoxel(vx, vy, vz);
			if (!hit) {
				double fx = tmpLoc.x - vx, fy = tmpLoc.y - vy, fz = tmpLoc.z - vz;
				if (fx < radVox && dst.hasLocalVoxel(vx - 1, vy, vz)) { hitX = vx - 1; hit = true; }
				else if (1 - fx < radVox && dst.hasLocalVoxel(vx + 1, vy, vz)) { hitX = vx + 1; hit = true; }
				else if (fy < radVox && dst.hasLocalVoxel(vx, vy - 1, vz)) { hitY = vy - 1; hit = true; }
				else if (1 - fy < radVox && dst.hasLocalVoxel(vx, vy + 1, vz)) { hitY = vy + 1; hit = true; }
				else if (fz < radVox && dst.hasLocalVoxel(vx, vy, vz - 1)) { hitZ = vz - 1; hit = true; }
				else if (1 - fz < radVox && dst.hasLocalVoxel(vx, vy, vz + 1)) { hitZ = vz + 1; hit = true; }
			}
			if (!hit) continue;

			double penPosX = (hitX + 1.0) - (tmpLoc.x - radVox), penNegX = (tmpLoc.x + radVox) - hitX;
			double penPosY = (hitY + 1.0) - (tmpLoc.y - radVox), penNegY = (tmpLoc.y + radVox) - hitY;
			double penPosZ = (hitZ + 1.0) - (tmpLoc.z - radVox), penNegZ = (tmpLoc.z + radVox) - hitZ;
			double minPen = Double.MAX_VALUE;
			double lnx = 0, lny = 0, lnz = 0;
			if (penPosY > 0 && penPosY < minPen && !dst.hasLocalVoxel(hitX, hitY + 1, hitZ)) { minPen = penPosY; lnx = 0; lny = 1; lnz = 0; }
			if (penNegY > 0 && penNegY < minPen && !dst.hasLocalVoxel(hitX, hitY - 1, hitZ)) { minPen = penNegY; lnx = 0; lny = -1; lnz = 0; }
			if (penPosX > 0 && penPosX < minPen && !dst.hasLocalVoxel(hitX + 1, hitY, hitZ)) { minPen = penPosX; lnx = 1; lny = 0; lnz = 0; }
			if (penNegX > 0 && penNegX < minPen && !dst.hasLocalVoxel(hitX - 1, hitY, hitZ)) { minPen = penNegX; lnx = -1; lny = 0; lnz = 0; }
			if (penPosZ > 0 && penPosZ < minPen && !dst.hasLocalVoxel(hitX, hitY, hitZ + 1)) { minPen = penPosZ; lnx = 0; lny = 0; lnz = 1; }
			if (penNegZ > 0 && penNegZ < minPen && !dst.hasLocalVoxel(hitX, hitY, hitZ - 1)) { minPen = penNegZ; lnx = 0; lny = 0; lnz = -1; }
			if (minPen >= Double.MAX_VALUE) {
				tmpN.set(src.pos).sub(dst.pos);
				if (tmpN.lengthSquared() < 1e-8) tmpN.set(0, 1, 0);
				else tmpN.normalize();
				minPen = radVox;
			} else {
				tmpN.set(lnx, lny, lnz);
				Rdst.transform(tmpN);
			}

			Contact c = allocContact();
			c.a = src;
			c.b = dst;
			c.n.set(tmpN);
			c.depth = minPen / Vox.N;
			c.ra.set(tmpP).sub(src.pos);
			c.rb.set(tmpP).sub(dst.pos);
			c.ia.set(Isrc);
			c.ib.set(Idst);
			out.add(c);
			if (++added >= limit) break;
		}
	}

	private static final Vector3d tmp1 = new Vector3d(), tmp2 = new Vector3d(), tmp3 = new Vector3d(), vrel = new Vector3d(), vrelB = new Vector3d(), t = new Vector3d(), imp = new Vector3d();

	private static Vector3d pointVel(Fragment f, Vector3d r, Vector3d dest) {
		return f.w.cross(r, dest).add(f.v);
	}

	private static double k(Fragment f, Matrix3d ii, Vector3d r, Vector3d n) {
		r.cross(n, tmp1);
		ii.transform(tmp1);
		tmp1.cross(r, tmp2);
		return 1 / f.mass + tmp2.dot(n);
	}

	private static void apply(Fragment f, Matrix3d ii, Vector3d r, Vector3d impulse, double sign) {
		f.v.fma(sign / f.mass, impulse);
		r.cross(impulse, tmp3);
		ii.transform(tmp3);
		f.w.fma(sign, tmp3);
	}

	private static void solve(Contact c, double dt, boolean firstIter) {
		Fragment a = c.a, b = c.b;
		pointVel(a, c.ra, vrel);
		if (b != null) vrel.sub(pointVel(b, c.rb, vrelB));
		double vn = vrel.dot(c.n);
		if (firstIter && b == null && a.count >= 100 && a.impactCooldown == 0 && -vn > IMPACT_MIN_SPEED) {
			Impact prev = tickImpacts.get(a);
			if (prev == null || -vn > prev.speed) {
				tickImpacts.put(a, new Impact(new Vector3d(a.pos).add(c.ra), -vn));
			}
		}
		double kn = (a.asleep ? 0 : k(a, c.ia, c.ra, c.n)) + (b != null && !b.asleep ? k(b, c.ib, c.rb, c.n) : 0);
		if (kn < 1e-12) return;

		double bias = b == null
				? Math.min(0.45, 0.08 / dt * Math.max(0, c.depth - 0.004))
				: Math.min(0.65, 0.12 / dt * Math.max(0, c.depth - 0.005));

		double e = vn < -1.8 ? 0.14 : 0;
		double j = (-(1 + e) * vn + bias) / kn;
		double old = c.jn;
		c.jn = Math.max(0, old + j);
		j = c.jn - old;
		c.jf = Math.max(0, c.jf - (1 + e) * vn / kn);
		imp.set(c.n).mul(j);
		if (!a.asleep) apply(a, c.ia, c.ra, imp, 1);
		if (b != null && !b.asleep) apply(b, c.ib, c.rb, imp, -1);

		pointVel(a, c.ra, vrel);
		if (b != null) vrel.sub(pointVel(b, c.rb, vrelB));
		t.set(vrel).fma(-vrel.dot(c.n), c.n);
		double vt = t.length();
		if (vt < 1e-6) return;
		t.div(vt);
		double kt = (a.asleep ? 0 : k(a, c.ia, c.ra, t)) + (b != null && !b.asleep ? k(b, c.ib, c.rb, t) : 0);
		if (kt < 1e-12) return;
		double jt = Math.min(vt / kt, Math.max(0, MU * Math.min(c.jf, c.jn) - c.jt));
		if (jt <= 0) return;
		c.jt += jt;
		imp.set(t).mul(-jt);
		if (!a.asleep) apply(a, c.ia, c.ra, imp, 1);
		if (b != null && !b.asleep) apply(b, c.ib, c.rb, imp, -1);
	}
}

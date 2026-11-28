package dev.extrude;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.CameraRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3f;
import org.joml.Quaterniond;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;

final class Rubble {
	private static final int MAX_CUBES = 1200;
	private static final int MAX_GRAINS = 600;
	private static final int MAX_FX = 900;
	private static final int FULL_BRIGHT = 0x00F000F0;
	private static final Identifier FIRE_TEX = Identifier.fromNamespaceAndPath("extrude", "textures/entity/explosion_fire.png");
	private static final Identifier SMOKE_HAZE_TEX = Identifier.fromNamespaceAndPath("extrude", "textures/entity/smoke_haze.png");
	private static final int SUB = 2;
	private static final double G = 9.8;
	private static final RandomSource RNG = RandomSource.create();
	static volatile Renderer renderer;
	private static final List<Cube> cubes = new ArrayList<>();
	private static final List<Grain> grains = new ArrayList<>();
	private static final List<Fx> fx = new ArrayList<>();
	private static final List<Bomb> bombs = new ArrayList<>();
	private static final List<BlastPlume> plumes = new ArrayList<>();
	private static Host host;

	static final class Cube {
		double x, y, z, px, py, pz;
		double vx, vy, vz;
		final Quaternionf q = new Quaternionf(), qPrev = new Quaternionf();
		float wx, wy, wz;
		final float hx, hy, hz;
		final float u0, v0, u1, v1;
		final int tint;
		int age, life, still;
		boolean asleep;
		int cachedLight;
		int lightBx = Integer.MIN_VALUE, lightBy, lightBz;

		Cube(double x, double y, double z, double vx, double vy, double vz,
		     float hx, float hy, float hz, TextureAtlasSprite sprite, int tx, int ty, int tint) {
			this.x = this.px = x;
			this.y = this.py = y;
			this.z = this.pz = z;
			this.vx = vx;
			this.vy = vy;
			this.vz = vz;
			this.hx = hx;
			this.hy = hy;
			this.hz = hz;
			this.tint = tint;
			this.life = 280 + RNG.nextInt(180);
			int span = Math.max(1, Math.min(2, Math.round(Math.max(hx, Math.max(hy, hz)) * 2 * Vox.N)));
			int tx0 = Math.clamp(tx, 0, Vox.N - span);
			int ty0 = Math.clamp(ty, 0, Vox.N - span);
			this.u0 = sprite.getU(tx0 / (float) Vox.N);
			this.u1 = sprite.getU((tx0 + span) / (float) Vox.N);
			this.v0 = sprite.getV(ty0 / (float) Vox.N);
			this.v1 = sprite.getV((ty0 + span) / (float) Vox.N);
			this.q.rotationXYZ(RNG.nextFloat() * 6.283f, RNG.nextFloat() * 6.283f, RNG.nextFloat() * 6.283f);
			this.qPrev.set(this.q);
			this.wx = (float) (RNG.nextGaussian() * 5.5);
			this.wy = (float) (RNG.nextGaussian() * 5.5);
			this.wz = (float) (RNG.nextGaussian() * 5.5);
		}

		int light(ClientLevel level, BlockPos.MutableBlockPos mp) {
			int bx = (int) Math.floor(x), by = (int) Math.floor(y), bz = (int) Math.floor(z);
			if (bx != lightBx || by != lightBy || bz != lightBz) {
				lightBx = bx; lightBy = by; lightBz = bz;
				mp.set(bx, by, bz);
				cachedLight = Destruct.sampleLight(level, mp);
			}
			return cachedLight;
		}
	}

	static final class Grain {
		double x, y, z, px, py, pz;
		double vx, vy, vz;
		final Quaternionf q = new Quaternionf(), qPrev = new Quaternionf();
		final float wx, wy, wz;
		final float h;
		final float u0, v0, u1, v1;
		final int tint;
		int age, life;
		int cachedLight;

		Grain(ClientLevel level, double x, double y, double z, double vx, double vy, double vz,
		      float halfSize, TextureAtlasSprite sprite, int tx, int ty, int rgb, int life) {
			this.x = this.px = x;
			this.y = this.py = y;
			this.z = this.pz = z;
			this.vx = vx;
			this.vy = vy;
			this.vz = vz;
			this.h = halfSize;
			this.life = life;
			int tx0 = Math.clamp(tx, 0, Vox.N - 1);
			int ty0 = Math.clamp(ty, 0, Vox.N - 1);
			this.u0 = sprite.getU(tx0 / (float) Vox.N);
			this.u1 = sprite.getU((tx0 + 1) / (float) Vox.N);
			this.v0 = sprite.getV(ty0 / (float) Vox.N);
			this.v1 = sprite.getV((ty0 + 1) / (float) Vox.N);
			int r = Math.min(255, ((rgb >> 16 & 255) * 65 + 235 * 35) / 100);
			int g = Math.min(255, ((rgb >> 8 & 255) * 65 + 232 * 35) / 100);
			int b = Math.min(255, ((rgb & 255) * 65 + 226 * 35) / 100);
			this.tint = 0xFF000000 | r << 16 | g << 8 | b;
			this.q.rotationXYZ(RNG.nextFloat() * 6.283f, RNG.nextFloat() * 6.283f, RNG.nextFloat() * 6.283f);
			this.qPrev.set(this.q);
			this.wx = (float) (RNG.nextGaussian() * 5.0);
			this.wy = (float) (RNG.nextGaussian() * 5.0);
			this.wz = (float) (RNG.nextGaussian() * 5.0);
			this.cachedLight = Destruct.sampleLight(level, BlockPos.containing(x, y, z));
		}
	}

	static final class Fx {
		final byte kind;
		final byte variant;
		double x, y, z, px, py, pz;
		double vx, vy, vz;
		float roll, prevRoll, spin;
		final float h0, h1;
		final float heat;
		final float nxBias, nyBias, nzBias;
		int age, life;
		int light;

		Fx(byte kind, byte variant, double x, double y, double z, double vx, double vy, double vz,
		   float h0, float h1, float heat, float nxBias, float nyBias, float nzBias, int life, int light) {
			this.kind = kind;
			this.variant = variant;
			this.x = this.px = x;
			this.y = this.py = y;
			this.z = this.pz = z;
			this.vx = vx;
			this.vy = vy;
			this.vz = vz;
			this.h0 = h0;
			this.h1 = h1;
			this.heat = heat;
			this.nxBias = nxBias;
			this.nyBias = nyBias;
			this.nzBias = nzBias;
			this.life = life;
			this.light = light;
			this.roll = this.prevRoll = RNG.nextFloat() * 6.283185f;
			float spn = kind == 0 ? 1.8f : kind == 2 ? 0.6f : 0.9f;
			this.spin = (float) (RNG.nextGaussian() * spn);
		}
	}

	static final class Bomb {
		double x, y, z, px, py, pz;
		final Direction face;
		final Quaternionf rot = new Quaternionf(), rotPrev = new Quaternionf();
		final Fragment stuckFrag;
		final Vector3d localPos;
		final Quaterniond localRot;
		final BlockPos stuckBlock;
		int age, fuse;
		int nextBeep;
		boolean ledOn = true;

		Bomb(double x, double y, double z, Direction face, BlockPos stuckBlock, Fragment stuckFrag) {
			this.x = this.px = x;
			this.y = this.py = y;
			this.z = this.pz = z;
			this.face = face;
			this.stuckBlock = stuckBlock;
			this.stuckFrag = stuckFrag;
			this.fuse = 60;
			this.nextBeep = 0;

			Vector3f n = new Vector3f(face.getStepX(), face.getStepY(), face.getStepZ());
			this.rot.rotationTo(new Vector3f(0, 1, 0), n);
			this.rotPrev.set(this.rot);
			if (stuckFrag != null) {
				Matrix3f rInv = new Matrix3f().set(new Quaternionf((float) stuckFrag.q.x, (float) stuckFrag.q.y, (float) stuckFrag.q.z, (float) stuckFrag.q.w)).transpose();
				Vector3f lp = new Vector3f((float) (x - stuckFrag.pos.x), (float) (y - stuckFrag.pos.y), (float) (z - stuckFrag.pos.z));
				rInv.transform(lp);
				this.localPos = new Vector3d(lp.x, lp.y, lp.z);
				this.localRot = new Quaterniond(stuckFrag.q).conjugate().mul(new Quaterniond(rot.x, rot.y, rot.z, rot.w));
			} else {
				this.localPos = null;
				this.localRot = null;
			}
		}
	}

	static void plantBomb(ClientLevel level, double x, double y, double z, Direction face, BlockPos stuckBlock, Fragment stuckFrag) {
		ensureHost(level);
		bombs.add(new Bomb(x, y, z, face, stuckBlock, stuckFrag));
	}

	static void triggerBombsNear(double cx, double cy, double cz, double r) {
		double r2 = r * r;
		for (Bomb b : bombs) {
			double dx = b.x - cx, dy = b.y - cy, dz = b.z - cz;
			if (dx * dx + dy * dy + dz * dz <= r2) {
				b.fuse = Math.min(b.fuse, b.age + 3 + RNG.nextInt(5));
			}
		}
	}

	static final class BlastPlume {
		final double x, y, z, scale;
		int age;
		final int life = 38;

		BlastPlume(double x, double y, double z, double scale) {
			this.x = x; this.y = y; this.z = z; this.scale = scale;
		}
	}

	static void spawnExplosionFx(ClientLevel level, double cx, double cy, double cz, double scale) {
		ensureHost(level);
		int baseLight = Destruct.sampleLight(level, BlockPos.containing(cx, cy, cz));

		addFx(new Fx((byte) 2, (byte) 2, cx, cy, cz, 0, 0.01, 0,
				(float) (0.90 * scale), (float) (4.6 * scale), 1f, 0, 1, 0, 7, FULL_BRIGHT));
		addFx(new Fx((byte) 2, (byte) 2, cx, cy, cz, 0, 0.02, 0,
				(float) (0.55 * scale), (float) (3.0 * scale), 1f, 0, 1, 0, 11, FULL_BRIGHT));

		int fireCount = (int) Math.round(56 * scale);
		for (int k = 0; k < fireCount; k++) {
			double ux = RNG.nextGaussian(), uy = RNG.nextGaussian() * 0.85 + 0.18, uz = RNG.nextGaussian();
			double ul = Math.sqrt(ux * ux + uy * uy + uz * uz);
			if (ul < 1e-4) { ux = 0; uy = 1; uz = 0; } else { ux /= ul; uy /= ul; uz /= ul; }
			boolean outer = k >= fireCount * 0.40;
			double spd = (outer ? 0.16 + RNG.nextDouble() * 0.28 : 0.05 + RNG.nextDouble() * 0.14) * scale;
			double off = (outer ? 0.28 + RNG.nextDouble() * 0.55 : RNG.nextDouble() * 0.30) * scale;
			float h0 = (float) ((outer ? 0.45 + RNG.nextDouble() * 0.35 : 0.65 + RNG.nextDouble() * 0.45) * scale);
			float h1 = (float) ((outer ? 1.25 + RNG.nextDouble() * 0.75 : 1.75 + RNG.nextDouble() * 0.90) * scale);
			int life = outer ? 12 + RNG.nextInt(10) : 16 + RNG.nextInt(12);
			byte q = (byte) (k % 3 == 0 ? 0 : 1);
			addFx(new Fx((byte) 0, q,
				cx + ux * off, cy + uy * off, cz + uz * off,
				ux * spd, uy * spd + 0.045, uz * spd,
				h0, h1, 1f, (float) ux, (float) uy, (float) uz, life, FULL_BRIGHT));
		}

		int sparkCount = (int) Math.round(75 * scale);
		for (int k = 0; k < sparkCount; k++) {
			double ux = RNG.nextGaussian(), uy = Math.abs(RNG.nextGaussian()) * 0.8 + 0.15, uz = RNG.nextGaussian();
			double ul = Math.sqrt(ux * ux + uy * uy + uz * uz);
			if (ul < 1e-4) { ux = 0; uy = 1; uz = 0; } else { ux /= ul; uy /= ul; uz /= ul; }
			double spd = (7.5 + RNG.nextDouble() * 14.5) * scale;
			float hw = (float) ((0.052 + RNG.nextDouble() * 0.042) * scale);
			int life = 20 + RNG.nextInt(28);
			addFx(new Fx((byte) 1, (byte) 3,
				cx + ux * 0.35, cy + uy * 0.35, cz + uz * 0.35,
				ux * spd, uy * spd + 2.8, uz * spd,
				hw, hw * 0.25f, 1f, 0, 1, 0, life, FULL_BRIGHT));
		}

		int smokeCount = (int) Math.round(36 * scale);
		for (int k = 0; k < smokeCount; k++) {
			double ux = RNG.nextGaussian(), uy = Math.abs(RNG.nextGaussian()) * 0.72 + 0.25, uz = RNG.nextGaussian();
			double ul = Math.sqrt(ux * ux + uy * uy + uz * uz);
			if (ul < 1e-4) { ux = 0; uy = 1; uz = 0; } else { ux /= ul; uy /= ul; uz /= ul; }
			double spd = (0.10 + RNG.nextDouble() * 0.20) * scale;
			double off = (0.25 + RNG.nextDouble() * 0.65) * scale;
			float h0 = (float) ((0.45 + RNG.nextDouble() * 0.35) * scale);
			float h1 = (float) ((1.65 + RNG.nextDouble() * 1.15) * scale);
			float heat = k < smokeCount * 0.55 ? (0.85f + RNG.nextFloat() * 0.15f) : (0.30f + RNG.nextFloat() * 0.35f);
			int life = 40 + RNG.nextInt(32);
			addFx(new Fx((byte) 3, (byte) (k & 3),
				cx + ux * off, cy + uy * off + 0.15, cz + uz * off,
				ux * spd, uy * spd + 0.04, uz * spd,
				h0, h1, heat, (float) ux, (float) Math.max(0.35, uy + 0.45), (float) uz, life, baseLight));
		}
		for (int k = 0; k < 22; k++) {
			double ux = RNG.nextGaussian(), uy = Math.abs(RNG.nextGaussian()) * 0.65 + 0.25, uz = RNG.nextGaussian();
			double ul = Math.sqrt(ux * ux + uy * uy + uz * uz);
			if (ul < 1e-4) { ux = 0; uy = 1; uz = 0; } else { ux /= ul; uy /= ul; uz /= ul; }
			double spd = (0.06 + RNG.nextDouble() * 0.14) * scale;
			level.addParticle(ParticleTypes.SMOKE, true, true,
					cx + ux * 0.45, cy + uy * 0.40, cz + uz * 0.45,
					ux * spd, uy * spd + 0.04, uz * spd);
		}

		plumes.add(new BlastPlume(cx, cy, cz, scale));
	}

	private static void addFx(Fx f) {
		if (fx.size() >= MAX_FX) fx.remove(0);
		fx.add(f);
	}

	static void ensureHost(ClientLevel level) {
		if (host != null && !host.isRemoved() && host.level() == level) return;
		host = new Host(level);
		Minecraft mc = Minecraft.getInstance();
		if (mc.player != null) host.moveToPlayer(mc.player.getX(), mc.player.getY(), mc.player.getZ());
		level.addEntity(host);
	}

	static void spawn(ClientLevel level, double x, double y, double z, double vx, double vy, double vz,
	                  float sxVox, float syVox, float szVox, TextureAtlasSprite sprite, int tx, int ty, int tint) {
		ensureHost(level);
		if (cubes.size() >= MAX_CUBES) {
			Cube oldest = null;
			for (Cube c : cubes) {
				if (c.life - c.age <= 20) continue;
				if (c.asleep) { oldest = c; break; }
				if (oldest == null) oldest = c;
			}
			if (oldest != null) oldest.life = oldest.age + 15;
		}
		float s = 0.5f / Vox.N;
		cubes.add(new Cube(x, y, z, vx, vy, vz, sxVox * s, syVox * s, szVox * s, sprite, tx, ty, tint));
	}

	static void spawnGrain(ClientLevel level, double x, double y, double z, double vx, double vy, double vz,
	                       float sizeVox, TextureAtlasSprite sprite, int tx, int ty, int rgb, int life) {
		ensureHost(level);
		if (grains.size() >= MAX_GRAINS) grains.remove(0);
		grains.add(new Grain(level, x, y, z, vx, vy, vz, sizeVox * 0.5f / Vox.N, sprite, tx, ty, rgb, life));
	}

	static void clear() {
		cubes.clear();
		grains.clear();
		fx.clear();
		bombs.clear();
		plumes.clear();
		if (host != null) {
			host.discard();
			host = null;
		}
	}

	static void wakeNear(double cx, double cy, double cz, double r) {
		double r2 = r * r;
		for (Cube c : cubes) {
			double dx = c.x - cx, dy = c.y - cy, dz = c.z - cz;
			if (dx * dx + dy * dy + dz * dz <= r2) {
				c.asleep = false;
				c.still = 0;
				c.lightBx = Integer.MIN_VALUE;
			}
		}
	}

	static void blast(double cx, double cy, double cz, double r, double dirX, double dirY, double dirZ, double strength) {
		double r2 = r * r;
		for (Cube c : cubes) {
			double dx = c.x - cx, dy = c.y - cy, dz = c.z - cz;
			double d2 = dx * dx + dy * dy + dz * dz;
			if (d2 > r2) continue;
			double d = Math.sqrt(d2);
			double f = (1.0 - d / r) * strength;
			double nx = d > 1e-4 ? dx / d : dirX;
			double ny = d > 1e-4 ? dy / d : dirY;
			double nz = d > 1e-4 ? dz / d : dirZ;
			c.vx += (nx * 0.65 + dirX * 0.35) * f + RNG.nextGaussian() * 0.5;
			c.vy += Math.abs(ny) * 0.45 * f + 0.8 + RNG.nextDouble() * 1.2;
			c.vz += (nz * 0.65 + dirZ * 0.35) * f + RNG.nextGaussian() * 0.5;
			c.wx += (float) (RNG.nextGaussian() * 8.0);
			c.wy += (float) (RNG.nextGaussian() * 8.0);
			c.wz += (float) (RNG.nextGaussian() * 8.0);
			c.asleep = false;
			c.still = 0;
		}
	}

	private static final Matrix3f tmpRot = new Matrix3f();
	private static final Vector3d tmpN = new Vector3d();
	private static final double[] tmpDepth = new double[1];

	static void step(Minecraft mc) {
		ClientLevel level = mc.level;
		if (level == null || mc.isPaused()) return;
		if (cubes.isEmpty() && grains.isEmpty() && fx.isEmpty() && bombs.isEmpty() && plumes.isEmpty() && Physics.all.isEmpty()) return;
		ensureHost(level);
		if (mc.player != null) host.moveToPlayer(mc.player.getX(), mc.player.getY(), mc.player.getZ());

		for (int i = plumes.size() - 1; i >= 0; i--) {
			BlastPlume pl = plumes.get(i);
			pl.age++;
			if (pl.age >= pl.life) {
				plumes.remove(i);
				continue;
			}

			if (pl.age <= 8) {
				int flames = pl.age <= 4 ? 5 : 3;
				for (int k = 0; k < flames; k++) {
					double ox = RNG.nextGaussian() * 0.65 * pl.scale;
					double oy = RNG.nextGaussian() * 0.40 * pl.scale + 0.15;
					double oz = RNG.nextGaussian() * 0.65 * pl.scale;
					addFx(new Fx((byte) 0, (byte) (k & 1),
						pl.x + ox, pl.y + oy, pl.z + oz,
						RNG.nextGaussian() * 0.04, 0.06 + RNG.nextDouble() * 0.08, RNG.nextGaussian() * 0.04,
						(float) ((0.35 + RNG.nextDouble() * 0.28) * pl.scale),
						(float) ((0.95 + RNG.nextDouble() * 0.65) * pl.scale),
						1f, 0, 1, 0, 10 + RNG.nextInt(8), FULL_BRIGHT));
				}
			}

			if (pl.age >= 3 && pl.age % 2 == 0) {
				int puffs = pl.age < 18 ? 2 : 1;
				for (int k = 0; k < puffs; k++) {
					double ox = RNG.nextGaussian() * 0.60 * pl.scale;
					double oy = Math.abs(RNG.nextGaussian()) * 0.35 * pl.scale + 0.15;
					double oz = RNG.nextGaussian() * 0.60 * pl.scale;
					float heat = pl.age < 12 ? (0.50f * (1f - pl.age / 12f)) : 0f;
					addFx(new Fx((byte) 3, (byte) RNG.nextInt(4),
						pl.x + ox, pl.y + oy, pl.z + oz,
						RNG.nextGaussian() * 0.035, 0.070 + RNG.nextDouble() * 0.065, RNG.nextGaussian() * 0.035,
						(float) ((0.45 + RNG.nextDouble() * 0.30) * pl.scale),
						(float) ((1.60 + RNG.nextDouble() * 0.95) * pl.scale),
						heat, (float) ox, 0.85f, (float) oz, 36 + RNG.nextInt(28), FULL_BRIGHT));
				}
				for (int k = 0; k < (pl.age < 18 ? 3 : 1); k++) {
					level.addParticle(ParticleTypes.SMOKE, true, true,
							pl.x + RNG.nextGaussian() * 0.60 * pl.scale,
							pl.y + (pl.age * 0.04) + RNG.nextGaussian() * 0.30,
							pl.z + RNG.nextGaussian() * 0.60 * pl.scale,
							RNG.nextGaussian() * 0.03, 0.055 + RNG.nextDouble() * 0.075, RNG.nextGaussian() * 0.03);
				}
			}
		}

		List<Bomb> toDetonate = null;
		for (int i = bombs.size() - 1; i >= 0; i--) {
			Bomb b = bombs.get(i);
			b.px = b.x; b.py = b.y; b.pz = b.z;
			b.rotPrev.set(b.rot);
			if (b.stuckFrag != null && !b.stuckFrag.removed) {
				Matrix3f r = new Matrix3f().set(new Quaternionf((float) b.stuckFrag.q.x, (float) b.stuckFrag.q.y, (float) b.stuckFrag.q.z, (float) b.stuckFrag.q.w));
				Vector3f wp = new Vector3f((float) b.localPos.x, (float) b.localPos.y, (float) b.localPos.z);
				r.transform(wp);
				b.x = b.stuckFrag.pos.x + wp.x;
				b.y = b.stuckFrag.pos.y + wp.y;
				b.z = b.stuckFrag.pos.z + wp.z;
				Quaterniond wr = new Quaterniond(b.stuckFrag.q).mul(b.localRot);
				b.rot.set((float) wr.x, (float) wr.y, (float) wr.z, (float) wr.w);
			}
			b.age++;
			int rem = b.fuse - b.age;
			if (rem <= 0) {
				bombs.remove(i);
				if (toDetonate == null) toDetonate = new ArrayList<>(2);
				toDetonate.add(b);
				continue;
			}
			int period = rem > 30 ? 10 : rem > 14 ? 5 : 2;
			b.ledOn = (b.age % period) < Math.max(1, period / 2);
			if (b.age >= b.nextBeep) {
				float progress = b.age / (float) Math.max(1, b.fuse);
				float pitch = 1.20f + progress * 0.80f;
				level.playLocalSound(b.x, b.y, b.z, SoundEvents.NOTE_BLOCK_BIT.value(), SoundSource.BLOCKS, 0.9f, pitch, false);
				b.nextBeep = b.age + period;
			}
		}
		if (toDetonate != null) {
			for (Bomb b : toDetonate) {
				Destruct.explode(mc, new Vec3(b.x, b.y, b.z), b.face);
			}
		}

		float fxDt = 1f / 20f;
		for (int i = fx.size() - 1; i >= 0; i--) {
			Fx f = fx.get(i);
			f.age++;
			if (f.age >= f.life) {
				fx.remove(i);
				continue;
			}
			f.px = f.x; f.py = f.y; f.pz = f.z;
			f.prevRoll = f.roll;
			f.roll += f.spin * fxDt;
			if (f.kind == 1) {
				f.vy -= G * fxDt;
				f.x += f.vx * fxDt;
				f.y += f.vy * fxDt;
				f.z += f.vz * fxDt;
				if (Physics.collideWorldBox(level, f.x, f.y, f.z, 0.03, 0.03, 0.03, tmpN, tmpDepth)) {
					f.x += tmpN.x * tmpDepth[0];
					f.y += tmpN.y * tmpDepth[0];
					f.z += tmpN.z * tmpDepth[0];
					double vn = f.vx * tmpN.x + f.vy * tmpN.y + f.vz * tmpN.z;
					if (vn < 0) {
						f.vx -= 1.48 * vn * tmpN.x;
						f.vy -= 1.48 * vn * tmpN.y;
						f.vz -= 1.48 * vn * tmpN.z;
						f.vx *= 0.74; f.vz *= 0.74;
					}
				}
				f.vx *= 0.96; f.vz *= 0.96;
			} else if (f.kind == 0) {
				f.x += f.vx;
				f.y += f.vy;
				f.z += f.vz;
				f.vx *= 0.77;
				f.vy = f.vy * 0.79 + 0.020;
				f.vz *= 0.77;
			} else if (f.kind == 2) {
				f.y += f.vy;
			} else {
				f.x += f.vx;
				f.y += f.vy;
				f.z += f.vz;
				if (Physics.collideWorldBox(level, f.x, f.y, f.z, 0.45, 0.45, 0.45, tmpN, tmpDepth)) {
					f.x += tmpN.x * tmpDepth[0];
					f.y += tmpN.y * tmpDepth[0];
					f.z += tmpN.z * tmpDepth[0];
					if (tmpN.y > 0.5 && f.vy < 0.02) f.vy = 0.025;
				}
				f.vx = f.vx * 0.85 + RNG.nextGaussian() * 0.006;
				f.vy = f.vy * 0.91 + 0.0095;
				f.vz = f.vz * 0.85 + RNG.nextGaussian() * 0.006;
				f.spin *= 0.985f;
				if (f.age % 8 == 0) f.light = Destruct.sampleLight(level, BlockPos.containing(f.x, f.y, f.z));
			}
		}

		float gDt = 1f / 20f;
		for (int i = grains.size() - 1; i >= 0; i--) {
			Grain g = grains.get(i);
			g.age++;
			if (g.age >= g.life) {
				grains.remove(i);
				continue;
			}
			g.px = g.x; g.py = g.y; g.pz = g.z;
			g.qPrev.set(g.q);
			g.x += g.vx;
			g.y += g.vy;
			g.z += g.vz;
			g.vx *= 0.82;
			g.vy = g.vy * 0.82 - 0.004;
			g.vz *= 0.82;
			float wl = (float) Math.sqrt(g.wx * g.wx + g.wy * g.wy + g.wz * g.wz);
			if (wl > 1e-4f) {
				g.q.premul(new Quaternionf().fromAxisAngleRad(g.wx / wl, g.wy / wl, g.wz / wl, wl * gDt)).normalize();
			}
		}

		if (cubes.isEmpty()) return;
		double dt = 1.0 / 20.0 / SUB;
		int minY = level.getMinY() - 32;
		Vec3 playerPos = mc.player != null ? mc.player.position() : null;
		Vec3 playerVel = mc.player != null ? mc.player.getDeltaMovement() : null;
		double pSpeed2 = playerVel != null ? playerVel.x * playerVel.x + playerVel.z * playerVel.z : 0;

		for (int i = cubes.size() - 1; i >= 0; i--) {
			Cube c = cubes.get(i);
			c.age++;
			if (c.age >= c.life || c.y < minY) {
				cubes.remove(i);
				continue;
			}
			c.px = c.x;
			c.py = c.y;
			c.pz = c.z;
			c.qPrev.set(c.q);

			if (playerPos != null && pSpeed2 > 0.002) {
				double dx = c.x - playerPos.x, dy = c.y - (playerPos.y + 0.15), dz = c.z - playerPos.z;
				if (dy > -0.25 && dy < 0.65 && dx * dx + dz * dz < 0.30) {
					double d = Math.max(0.05, Math.hypot(dx, dz));
					double kick = 1.8 + Math.sqrt(pSpeed2) * 10.0;
					c.vx += (dx / d) * kick * 0.55 + playerVel.x * 12.0;
					c.vy += 0.9 + RNG.nextDouble() * 0.8;
					c.vz += (dz / d) * kick * 0.55 + playerVel.z * 12.0;
					c.wx += (float) (RNG.nextGaussian() * 7.0);
					c.wz += (float) (RNG.nextGaussian() * 7.0);
					c.asleep = false;
					c.still = 0;
				}
			}

			if (c.asleep) continue;

			boolean hitGround = false;
			for (int s = 0; s < SUB; s++) {
				c.vy -= G * dt;
				c.x += c.vx * dt;
				c.y += c.vy * dt;
				c.z += c.vz * dt;

				tmpRot.set(c.q);
				if (Physics.collideWorldObb(level, c.x, c.y, c.z, c.hx, c.hy, c.hz, tmpRot, tmpN, tmpDepth)) {
					double nx = tmpN.x, ny = tmpN.y, nz = tmpN.z, depth = tmpDepth[0];
					c.x += nx * depth;
					c.y += ny * depth;
					c.z += nz * depth;
					double vn = c.vx * nx + c.vy * ny + c.vz * nz;
					if (vn < 0) {
						double rest = vn < -1.2 ? 0.22 : 0.0;
						c.vx -= (1.0 + rest) * vn * nx;
						c.vy -= (1.0 + rest) * vn * ny;
						c.vz -= (1.0 + rest) * vn * nz;
						double vnn = c.vx * nx + c.vy * ny + c.vz * nz;
						double tvx = c.vx - vnn * nx;
						double tvy = c.vy - vnn * ny;
						double tvz = c.vz - vnn * nz;
						double fric = 0.62;
						c.vx -= tvx * (1.0 - fric);
						c.vy -= tvy * (1.0 - fric);
						c.vz -= tvz * (1.0 - fric);
						if (ny > 0.5) {
							hitGround = true;
							c.wx = (float) (c.wx * 0.65 + tvz * 6.0);
							c.wz = (float) (c.wz * 0.65 - tvx * 6.0);
							c.wy *= 0.68f;
						}
					}
				}

				float wl = (float) Math.sqrt(c.wx * c.wx + c.wy * c.wy + c.wz * c.wz);
				if (wl > 1e-4f) {
					c.q.premul(new Quaternionf().fromAxisAngleRad(c.wx / wl, c.wy / wl, c.wz / wl, wl * (float) dt)).normalize();
				}
			}

			c.vx *= 0.992;
			c.vy *= 0.992;
			c.vz *= 0.992;
			c.wx *= hitGround ? 0.84f : 0.985f;
			c.wy *= hitGround ? 0.84f : 0.985f;
			c.wz *= hitGround ? 0.84f : 0.985f;

			if (hitGround && c.vx * c.vx + c.vy * c.vy + c.vz * c.vz < 0.025 && c.wx * c.wx + c.wy * c.wy + c.wz * c.wz < 0.20f) {
				if (++c.still > 8) {
					c.asleep = true;
					c.vx = c.vy = c.vz = 0;
					c.wx = c.wy = c.wz = 0;
				}
			} else {
				c.still = 0;
			}
		}
	}

	static final class Host extends Entity {
		Host(ClientLevel level) {
			super(EntityType.MARKER, level);
			setId(-999_999);
			noPhysics = true;
		}

		void moveToPlayer(double x, double y, double z) {
			if (distanceToSqr(x, y, z) < 16.0 * 16.0 && getBoundingBox().getXsize() > 100.0) return;
			setPos(x, y, z);
			xOld = xo = x;
			yOld = yo = y;
			zOld = zo = z;
			setBoundingBox(new AABB(x - 160, y - 160, z - 160, x + 160, y + 160, z + 160));
		}

		@Override protected void defineSynchedData(SynchedEntityData.Builder builder) {}
		@Override public boolean hurtServer(ServerLevel level, DamageSource source, float amount) { return false; }
		@Override protected void readAdditionalSaveData(ValueInput in) {}
		@Override protected void addAdditionalSaveData(ValueOutput out) {}
		@Override public void tick() {}
		@Override public boolean shouldRenderAtSqrDistance(double d) { return true; }
		@Override public boolean isPickable() { return false; }
	}

	static final class State extends EntityRenderState {
		final List<DrawFrag> frags = new ArrayList<>();
		final List<DrawCube> cubes = new ArrayList<>();
		final List<DrawFire> fires = new ArrayList<>();
		final List<DrawSmoke> smokes = new ArrayList<>();
	}

	private record DrawFrag(float rx, float ry, float rz, float radius, Quaternionf rot, float[] mesh, int light) {}

	private record DrawCube(float rx, float ry, float rz, float hx, float hy, float hz,
	                        Quaternionf rot, float u0, float v0, float u1, float v1, int tint, int light) {}

	private record DrawFire(byte kind, float rx, float ry, float rz, float size, float roll,
	                        float vx, float vy, float vz, float u0, float v0, float u1, float v1, int argb) {}

	private record DrawSmoke(float rx, float ry, float rz, float size, float roll,
	                         float nx, float ny, float nz, float u0, float v0, float u1, float v1, int argb, int light) {}

	static final class Renderer extends EntityRenderer<Host, State> {
		private static final float[][] FACE_N = {
			{0, 1, 0}, {0, -1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}
		};
		private static final float[][][] FACE_C = {
			{{-1, 1, -1}, {-1, 1, 1}, {1, 1, 1}, {1, 1, -1}},
			{{-1, -1, 1}, {-1, -1, -1}, {1, -1, -1}, {1, -1, 1}},
			{{1, 1, -1}, {1, -1, -1}, {-1, -1, -1}, {-1, 1, -1}},
			{{-1, 1, 1}, {-1, -1, 1}, {1, -1, 1}, {1, 1, 1}},
			{{-1, 1, -1}, {-1, -1, -1}, {-1, -1, 1}, {-1, 1, 1}},
			{{1, 1, 1}, {1, -1, 1}, {1, -1, -1}, {1, 1, -1}}
		};
		private static final float[] FACE_SHADE = {1.0f, 0.80f, 0.92f, 0.92f, 0.88f, 0.88f};

		Renderer(EntityRendererProvider.Context ctx) {
			super(ctx);
			shadowRadius = 0;
		}

		@Override
		public State createRenderState() {
			return new State();
		}

		@Override
		public void extractRenderState(Host e, State s, float partial) {
			super.extractRenderState(e, s, partial);
			s.frags.clear();
			s.cubes.clear();
			s.fires.clear();
			s.smokes.clear();

			double ex = s.x, ey = s.y, ez = s.z;
			ClientLevel level = (ClientLevel) e.level();
			BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
			Quaterniond qd = new Quaterniond();

			for (int i = 0, n = Physics.all.size(); i < n; i++) {
				Fragment f = Physics.all.get(i);
				if (f.mesh == null || f.mesh.length == 0) continue;
				double fx = f.asleep ? f.pos.x : f.prevPos.x + (f.pos.x - f.prevPos.x) * partial;
				double fy = f.asleep ? f.pos.y : f.prevPos.y + (f.pos.y - f.prevPos.y) * partial;
				double fz = f.asleep ? f.pos.z : f.prevPos.z + (f.pos.z - f.prevPos.z) * partial;
				float rx = (float) (fx - ex), ry = (float) (fy - ey), rz = (float) (fz - ez);
				if (rx * rx + ry * ry + rz * rz > 140f * 140f) continue;
				if (f.asleep) {
					s.frags.add(new DrawFrag(rx, ry, rz, (float) f.radius, null, f.sleepMesh(), f.light()));
				} else {
					qd.set(f.qPrev).slerp(f.q, partial);
					Quaternionf rot = new Quaternionf((float) qd.x, (float) qd.y, (float) qd.z, (float) qd.w);
					s.frags.add(new DrawFrag(rx, ry, rz, (float) f.radius, rot, f.mesh, f.light()));
				}
			}

			for (int i = 0, n = cubes.size(); i < n; i++) {
				Cube c = cubes.get(i);
				int rem = c.life - c.age;
				float scale = rem < 20 ? Math.max(0.01f, (rem - partial) / 20f) : 1.0f;
				double cx = c.asleep ? c.x : c.px + (c.x - c.px) * partial;
				double cy = c.asleep ? c.y : c.py + (c.y - c.py) * partial;
				double cz = c.asleep ? c.z : c.pz + (c.z - c.pz) * partial;
				float rx = (float) (cx - ex), ry = (float) (cy - ey), rz = (float) (cz - ez);
				if (rx * rx + ry * ry + rz * rz > 44f * 44f) continue;
				Quaternionf rot = c.asleep ? new Quaternionf(c.q) : new Quaternionf(c.qPrev).slerp(c.q, partial);
				s.cubes.add(new DrawCube(
					rx, ry, rz, c.hx * scale, c.hy * scale, c.hz * scale,
					rot, c.u0, c.v0, c.u1, c.v1, c.tint, c.light(level, mp)
				));
			}

			for (int i = 0; i < grains.size(); i++) {
				Grain g = grains.get(i);
				float t = Math.clamp((g.age + partial) / (float) g.life, 0f, 1f);
				float scale = (1f - t) * (1f - t);
				if (scale < 0.05f) continue;
				double cx = g.px + (g.x - g.px) * partial;
				double cy = g.py + (g.y - g.py) * partial;
				double cz = g.pz + (g.z - g.pz) * partial;
				Quaternionf rot = new Quaternionf(g.qPrev).slerp(g.q, partial);
				float hs = g.h * scale;
				s.cubes.add(new DrawCube(
					(float) (cx - ex), (float) (cy - ey), (float) (cz - ez),
					hs, hs, hs, rot, g.u0, g.v0, g.u1, g.v1, g.tint, g.cachedLight
				));
			}

			for (int i = 0; i < fx.size(); i++) {
				Fx f = fx.get(i);
				float t = Math.clamp((f.age + partial) / (float) f.life, 0f, 1f);
				double cx = f.px + (f.x - f.px) * partial;
				double cy = f.py + (f.y - f.py) * partial;
				double cz = f.pz + (f.z - f.pz) * partial;
				float rx = (float) (cx - ex), ry = (float) (cy - ey), rz = (float) (cz - ez);
				if (rx * rx + ry * ry + rz * rz > 128f * 128f) continue;
				float roll = f.prevRoll + (f.roll - f.prevRoll) * partial;

				if (f.kind == 0) {
					float grow = 1f - (1f - t) * (1f - t);
					float size = f.h0 + (f.h1 - f.h0) * grow;
					float fade = t < 0.14f ? (t / 0.14f) : (float) Math.pow(1f - (t - 0.14f) / 0.86f, 1.35);
					int col = fireColor(t, fade * 0.78f);
					if ((col >>> 24) < 3) continue;
					float u0 = (f.variant & 1) * 0.5f + 0.004f, u1 = u0 + 0.492f;
					float v0 = 0.004f, v1 = 0.496f;
					s.fires.add(new DrawFire((byte) 0, rx, ry, rz, size, roll, 0, 0, 0, u0, v0, u1, v1, col));
				} else if (f.kind == 2) {
					float grow = 1f - (1f - t) * (1f - t) * (1f - t);
					float size = f.h0 + (f.h1 - f.h0) * grow;
					float fade = (1f - t) * (1f - t);
					int col = fireColor(t * 0.35f, fade * 0.92f);
					if ((col >>> 24) < 3) continue;
					s.fires.add(new DrawFire((byte) 2, rx, ry, rz, size, roll, 0, 0, 0, 0.004f, 0.504f, 0.496f, 0.996f, col));
				} else if (f.kind == 1) {
					float hw = f.h0 + (f.h1 - f.h0) * t;
					float fade = 1f - t * t;
					int col = fireColor(0.10f + t * 0.65f, fade * 0.95f);
					if ((col >>> 24) < 3) continue;
					s.fires.add(new DrawFire((byte) 1, rx, ry, rz, hw, 0, (float) f.vx, (float) f.vy, (float) f.vz, 0.504f, 0.504f, 0.996f, 0.996f, col));
				} else {
					float grow = 1f - (1f - t) * (1f - t);
					float size = f.h0 + (f.h1 - f.h0) * grow;
					float fade = t < 0.16f ? (t / 0.16f) : (float) Math.pow(1f - (t - 0.16f) / 0.84f, 1.55);

					float glow = f.heat * Math.max(0f, 1f - t * 3.5f);
					glow = glow * glow;
					int sr = Math.clamp((int) (46 + glow * 110), 0, 255);
					int sg = Math.clamp((int) (43 + glow * 52), 0, 255);
					int sb = Math.clamp((int) (44 + glow * 12), 0, 255);
					int a = Math.clamp((int) (fade * (52 + glow * 36)), 0, 255);
					if (a < 2) continue;
					int qx = f.variant & 1, qy = (f.variant >> 1) & 1;
					float u0 = qx * 0.5f + 0.006f, u1 = u0 + 0.488f;
					float v0 = qy * 0.5f + 0.006f, v1 = v0 + 0.488f;
					s.smokes.add(new DrawSmoke(rx, ry, rz, size, roll, 0, 1, 0, u0, v0, u1, v1, a << 24 | sr << 16 | sg << 8 | sb, FULL_BRIGHT));
				}
			}

			if (!bombs.isEmpty()) {
				var br = Minecraft.getInstance().getBlockRenderer();
				TextureAtlasSprite bodySp = br.getBlockModel(Blocks.POLISHED_DEEPSLATE.defaultBlockState()).particleIcon();
				TextureAtlasSprite capSp = br.getBlockModel(Blocks.IRON_BLOCK.defaultBlockState()).particleIcon();
				TextureAtlasSprite ledSp = br.getBlockModel(Blocks.REDSTONE_BLOCK.defaultBlockState()).particleIcon();
				Vector3f off = new Vector3f();
				for (int i = 0; i < bombs.size(); i++) {
					Bomb b = bombs.get(i);
					double bx = b.px + (b.x - b.px) * partial;
					double by = b.py + (b.y - b.py) * partial;
					double bz = b.pz + (b.z - b.pz) * partial;
					Quaternionf rot = new Quaternionf(b.rotPrev).slerp(b.rot, partial);
					int light = Destruct.sampleLight(level, BlockPos.containing(bx, by, bz));

					off.set(0, 0.06f, 0).rotate(rot);
					s.cubes.add(new DrawCube((float) (bx + off.x - ex), (float) (by + off.y - ey), (float) (bz + off.z - ez),
							0.17f, 0.06f, 0.11f, rot, bodySp.getU0(), bodySp.getV0(), bodySp.getU1(), bodySp.getV1(), 0xFF444A46, light));

					off.set(0, 0.125f, 0).rotate(rot);
					s.cubes.add(new DrawCube((float) (bx + off.x - ex), (float) (by + off.y - ey), (float) (bz + off.z - ez),
							0.08f, 0.018f, 0.075f, rot, capSp.getU0(), capSp.getV0(), capSp.getU1(), capSp.getV1(), 0xFF9EA4AA, light));

					off.set(0.03f, 0.148f, 0).rotate(rot);
					int ledCol = b.ledOn ? 0xFFFF2414 : 0xFF3A0C08;
					int ledLight = b.ledOn ? FULL_BRIGHT : light;
					s.cubes.add(new DrawCube((float) (bx + off.x - ex), (float) (by + off.y - ey), (float) (bz + off.z - ez),
							0.032f, 0.018f, 0.032f, rot, ledSp.getU0(), ledSp.getV0(), ledSp.getU1(), ledSp.getV1(), ledCol, ledLight));
				}
			}
		}

		private static int fireColor(float t, float alpha) {
			int r, g, b;
			if (t < 0.20f) {
				float u = t / 0.20f;
				r = 255; g = (int) (245 - u * 45); b = (int) (195 - u * 145);
			} else if (t < 0.52f) {
				float u = (t - 0.20f) / 0.32f;
				r = 255; g = (int) (200 - u * 125); b = (int) (50 - u * 40);
			} else {
				float u = Math.min(1f, (t - 0.52f) / 0.48f);
				r = (int) (255 - u * 120); g = (int) (75 - u * 58); b = 8;
			}
			int a = Math.clamp((int) (alpha * 255f), 0, 255);
			return a << 24 | Math.clamp(r, 0, 255) << 16 | Math.clamp(g, 0, 255) << 8 | Math.clamp(b, 0, 255);
		}

		@Override
		public void submit(State s, PoseStack pose, SubmitNodeCollector out, CameraRenderState camera) {
			if (s.frags.isEmpty() && s.cubes.isEmpty() && s.fires.isEmpty() && s.smokes.isEmpty()) return;

			Vector3f camRight = new Vector3f(1, 0, 0).rotate(camera.orientation);
			Vector3f camUp = new Vector3f(0, 1, 0).rotate(camera.orientation);
			Vector3f camBack = new Vector3f(0, 0, 1).rotate(camera.orientation);
			float camRelX = (float) (camera.pos.x - s.x), camRelY = (float) (camera.pos.y - s.y), camRelZ = (float) (camera.pos.z - s.z);

			float fwdX = -camBack.x, fwdY = -camBack.y, fwdZ = -camBack.z;

			if (!s.frags.isEmpty() || !s.cubes.isEmpty()) {
				List<DrawFrag> fragSnap = new ArrayList<>(s.frags);
				List<DrawCube> cubeSnap = new ArrayList<>(s.cubes);
				out.submitCustomGeometry(pose, Sheets.solidBlockSheet(), (p, vc) -> {
					org.joml.Matrix4f pm = p.pose();
					Matrix3f pn = p.normal();
					boolean pureTrans = pm.m00() == 1f && pm.m11() == 1f && pm.m22() == 1f
							&& pm.m01() == 0f && pm.m02() == 0f && pm.m10() == 0f
							&& pm.m12() == 0f && pm.m20() == 0f && pm.m21() == 0f;
					Matrix3f m = new Matrix3f(), mv = new Matrix3f(), mn = new Matrix3f();

					for (int i = 0, fn = fragSnap.size(); i < fn; i++) {
						DrawFrag df = fragSnap.get(i);
						float dx = df.rx - camRelX, dy = df.ry - camRelY, dz = df.rz - camRelZ;

						if (dx * fwdX + dy * fwdY + dz * fwdZ < -(df.radius + 6.0f)) continue;
						float[] mesh = df.mesh;
						int light = df.light;
						float rx = df.rx, ry = df.ry, rz = df.rz;
						if (df.rot == null && pureTrans) {
							float tx = pm.m30() + rx, ty = pm.m31() + ry, tz = pm.m32() + rz;
							for (int o = 0; o + Fragment.STRIDE <= mesh.length; o += Fragment.STRIDE) {
								float nx = mesh[o + 24], ny = mesh[o + 25], nz = mesh[o + 26];
								for (int k = 0; k < 4; k++) {
									int b = o + k * 6;
									vc.addVertex(tx + mesh[b], ty + mesh[b + 1], tz + mesh[b + 2])
										.setColor(Float.floatToRawIntBits(mesh[b + 5]))
										.setUv(mesh[b + 3], mesh[b + 4])
										.setOverlay(OverlayTexture.NO_OVERLAY)
										.setLight(light)
										.setNormal(nx, ny, nz);
								}
							}
						} else if (df.rot == null) {
							float tx = pm.m00() * rx + pm.m10() * ry + pm.m20() * rz + pm.m30();
							float ty = pm.m01() * rx + pm.m11() * ry + pm.m21() * rz + pm.m31();
							float tz = pm.m02() * rx + pm.m12() * ry + pm.m22() * rz + pm.m32();
							float p00 = pm.m00(), p10 = pm.m10(), p20 = pm.m20();
							float p01 = pm.m01(), p11 = pm.m11(), p21 = pm.m21();
							float p02 = pm.m02(), p12 = pm.m12(), p22 = pm.m22();
							float n00 = pn.m00, n10 = pn.m10, n20 = pn.m20;
							float n01 = pn.m01, n11 = pn.m11, n21 = pn.m21;
							float n02 = pn.m02, n12 = pn.m12, n22 = pn.m22;
							for (int o = 0; o + Fragment.STRIDE <= mesh.length; o += Fragment.STRIDE) {
								float lnx = mesh[o + 24], lny = mesh[o + 25], lnz = mesh[o + 26];
								float nx = n00 * lnx + n10 * lny + n20 * lnz;
								float ny = n01 * lnx + n11 * lny + n21 * lnz;
								float nz = n02 * lnx + n12 * lny + n22 * lnz;
								for (int k = 0; k < 4; k++) {
									int b = o + k * 6;
									float lx = mesh[b], ly = mesh[b + 1], lz = mesh[b + 2];
									vc.addVertex(
										tx + p00 * lx + p10 * ly + p20 * lz,
										ty + p01 * lx + p11 * ly + p21 * lz,
										tz + p02 * lx + p12 * ly + p22 * lz)
										.setColor(Float.floatToRawIntBits(mesh[b + 5]))
										.setUv(mesh[b + 3], mesh[b + 4])
										.setOverlay(OverlayTexture.NO_OVERLAY)
										.setLight(light)
										.setNormal(nx, ny, nz);
								}
							}
						} else {
							m.set(df.rot);
							float tx, ty, tz;
							if (pureTrans) {
								mv.set(m);
								mn.set(m);
								tx = pm.m30() + rx; ty = pm.m31() + ry; tz = pm.m32() + rz;
							} else {
								pm.get3x3(mv).mul(m);
								mn.set(pn).mul(m);
								tx = pm.m00() * rx + pm.m10() * ry + pm.m20() * rz + pm.m30();
								ty = pm.m01() * rx + pm.m11() * ry + pm.m21() * rz + pm.m31();
								tz = pm.m02() * rx + pm.m12() * ry + pm.m22() * rz + pm.m32();
							}
							float v00 = mv.m00, v10 = mv.m10, v20 = mv.m20;
							float v01 = mv.m01, v11 = mv.m11, v21 = mv.m21;
							float v02 = mv.m02, v12 = mv.m12, v22 = mv.m22;
							float n00 = mn.m00, n10 = mn.m10, n20 = mn.m20;
							float n01 = mn.m01, n11 = mn.m11, n21 = mn.m21;
							float n02 = mn.m02, n12 = mn.m12, n22 = mn.m22;
							for (int o = 0; o + Fragment.STRIDE <= mesh.length; o += Fragment.STRIDE) {
								float lnx = mesh[o + 24], lny = mesh[o + 25], lnz = mesh[o + 26];
								float nx = n00 * lnx + n10 * lny + n20 * lnz;
								float ny = n01 * lnx + n11 * lny + n21 * lnz;
								float nz = n02 * lnx + n12 * lny + n22 * lnz;
								for (int k = 0; k < 4; k++) {
									int b = o + k * 6;
									float lx = mesh[b], ly = mesh[b + 1], lz = mesh[b + 2];
									vc.addVertex(
										tx + v00 * lx + v10 * ly + v20 * lz,
										ty + v01 * lx + v11 * ly + v21 * lz,
										tz + v02 * lx + v12 * ly + v22 * lz)
										.setColor(Float.floatToRawIntBits(mesh[b + 5]))
										.setUv(mesh[b + 3], mesh[b + 4])
										.setOverlay(OverlayTexture.NO_OVERLAY)
										.setLight(light)
										.setNormal(nx, ny, nz);
								}
							}
						}
					}

					for (int i = 0, cn = cubeSnap.size(); i < cn; i++) {
						DrawCube d = cubeSnap.get(i);
						float dx = d.rx - camRelX, dy = d.ry - camRelY, dz = d.rz - camRelZ;
						if (dx * fwdX + dy * fwdY + dz * fwdZ < -2.0f) continue;
						m.set(d.rot);
						float tx, ty, tz;
						if (pureTrans) {
							mv.set(m);
							mn.set(m);
							tx = pm.m30() + d.rx; ty = pm.m31() + d.ry; tz = pm.m32() + d.rz;
						} else {
							pm.get3x3(mv).mul(m);
							mn.set(pn).mul(m);
							tx = pm.m00() * d.rx + pm.m10() * d.ry + pm.m20() * d.rz + pm.m30();
							ty = pm.m01() * d.rx + pm.m11() * d.ry + pm.m21() * d.rz + pm.m31();
							tz = pm.m02() * d.rx + pm.m12() * d.ry + pm.m22() * d.rz + pm.m32();
						}
						float v00 = mv.m00 * d.hx, v10 = mv.m10 * d.hy, v20 = mv.m20 * d.hz;
						float v01 = mv.m01 * d.hx, v11 = mv.m11 * d.hy, v21 = mv.m21 * d.hz;
						float v02 = mv.m02 * d.hx, v12 = mv.m12 * d.hy, v22 = mv.m22 * d.hz;
						int baseTint = d.tint == -1 ? 0xFFFFFFFF : d.tint;
						int br = baseTint >> 16 & 255, bg = baseTint >> 8 & 255, bb = baseTint & 255;
						for (int f = 0; f < 6; f++) {
							float[] fn = FACE_N[f];
							float nx = mn.m00 * fn[0] + mn.m10 * fn[1] + mn.m20 * fn[2];
							float ny = mn.m01 * fn[0] + mn.m11 * fn[1] + mn.m21 * fn[2];
							float nz = mn.m02 * fn[0] + mn.m12 * fn[1] + mn.m22 * fn[2];
							float sh = FACE_SHADE[f];
							int col = 0xFF000000 | ((int) (br * sh)) << 16 | ((int) (bg * sh)) << 8 | ((int) (bb * sh));
							float[][] corners = FACE_C[f];
							for (int k = 0; k < 4; k++) {
								float cx = corners[k][0], cy = corners[k][1], cz = corners[k][2];
								float u = (k == 0 || k == 1) ? d.u0 : d.u1;
								float v = (k == 0 || k == 3) ? d.v0 : d.v1;
								vc.addVertex(
									tx + v00 * cx + v10 * cy + v20 * cz,
									ty + v01 * cx + v11 * cy + v21 * cz,
									tz + v02 * cx + v12 * cy + v22 * cz)
									.setColor(col)
									.setUv(u, v)
									.setOverlay(OverlayTexture.NO_OVERLAY)
									.setLight(d.light)
									.setNormal(nx, ny, nz);
							}
						}
					}
				});
			}

			if (!s.fires.isEmpty()) {
				List<DrawFire> fireSnap = new ArrayList<>(s.fires);
				out.submitCustomGeometry(pose, RenderTypes.eyes(FIRE_TEX), (p, vc) -> {
					Vector3f ax = new Vector3f(), ay = new Vector3f(), vel = new Vector3f();
					for (int i = 0; i < fireSnap.size(); i++) {
						DrawFire df = fireSnap.get(i);
						if (df.kind == 1) {
							vel.set(df.vx, df.vy, df.vz);
							float dot = vel.dot(camBack);
							vel.fma(-dot, camBack);
							float len = vel.length();
							if (len < 1e-4f) {
								ax.set(camRight).mul(df.size * 2.2f);
								ay.set(camUp).mul(df.size);
							} else {
								vel.div(len);
								float halfLen = Math.clamp(len * 0.042f, df.size * 2.4f, 0.72f);
								ax.set(vel).mul(halfLen);
								ay.set(camBack).cross(vel);
								float pl = ay.length();
								if (pl > 1e-4f) ay.div(pl).mul(df.size);
								else ay.set(camUp).mul(df.size);
							}
						} else {
							float c = (float) Math.cos(df.roll), sn = (float) Math.sin(df.roll);
							ax.set(camRight.x * c + camUp.x * sn, camRight.y * c + camUp.y * sn, camRight.z * c + camUp.z * sn).mul(df.size);
							ay.set(camUp.x * c - camRight.x * sn, camUp.y * c - camRight.y * sn, camUp.z * c - camRight.z * sn).mul(df.size);
						}
						emitBillboard(p, vc, df.rx, df.ry, df.rz, ax, ay, camBack.x, camBack.y, camBack.z,
								df.u0, df.v0, df.u1, df.v1, df.argb, FULL_BRIGHT, true);
					}
				});
			}

			if (!s.smokes.isEmpty()) {
				List<DrawSmoke> smokeSnap = new ArrayList<>(s.smokes);
				out.submitCustomGeometry(pose, RenderTypes.eyes(SMOKE_HAZE_TEX), (p, vc) -> {
					Vector3f ax = new Vector3f(), ay = new Vector3f();
					for (int i = 0; i < smokeSnap.size(); i++) {
						DrawSmoke sm = smokeSnap.get(i);
						float c = (float) Math.cos(sm.roll), sn = (float) Math.sin(sm.roll);
						ax.set(camRight.x * c + camUp.x * sn, camRight.y * c + camUp.y * sn, camRight.z * c + camUp.z * sn).mul(sm.size);
						ay.set(camUp.x * c - camRight.x * sn, camUp.y * c - camRight.y * sn, camUp.z * c - camRight.z * sn).mul(sm.size);
						emitBillboard(p, vc, sm.rx, sm.ry, sm.rz, ax, ay, camBack.x, camBack.y, camBack.z,
								sm.u0, sm.v0, sm.u1, sm.v1, sm.argb, FULL_BRIGHT, true);
					}
				});
			}
		}

		private static void emitBillboard(PoseStack.Pose p, com.mojang.blaze3d.vertex.VertexConsumer vc,
		                                  float rx, float ry, float rz, Vector3f ax, Vector3f ay,
		                                  float nx, float ny, float nz,
		                                  float u0, float v0, float u1, float v1, int argb, int light, boolean withOverlay) {
			float[] sx = {-1, -1, 1, 1};
			float[] sy = {1, -1, -1, 1};
			float[] us = {u0, u0, u1, u1};
			float[] vs = {v0, v1, v1, v0};
			for (int k = 0; k < 4; k++) {
				var v = vc.addVertex(p,
					rx + sx[k] * ax.x + sy[k] * ay.x,
					ry + sx[k] * ax.y + sy[k] * ay.y,
					rz + sx[k] * ax.z + sy[k] * ay.z)
					.setColor(argb)
					.setUv(us[k], vs[k]);
				if (withOverlay) v.setOverlay(OverlayTexture.NO_OVERLAY);
				v.setLight(light).setNormal(p, nx, ny, nz);
			}
		}
	}
}

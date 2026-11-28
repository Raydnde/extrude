package dev.extrude;

import com.mojang.blaze3d.platform.NativeImage;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.BlockModelPart;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AzaleaBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CaveVines;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.FlowerBedBlock;
import net.minecraft.world.level.block.HangingMossBlock;
import net.minecraft.world.level.block.LeafLitterBlock;
import net.minecraft.world.level.block.VegetationBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.WeepingVinesBlock;
import net.minecraft.world.level.block.WeepingVinesPlantBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3d;
import org.joml.Vector3d;
import org.joml.Vector3f;
import org.joml.Vector3fc;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

final class Destruct {
	static final ConcurrentHashMap<Long, Carve> CARVES = new ConcurrentHashMap<>();
	private static final double REACH = 6;
	private static final double HOLE_NOISE = 1.85, SMASH = 4.6;
	private static final int ISLAND_MAX = 48;
	private static final int HOLD = 64;
	private static final int PIECE_DEPTH = 8;
	private static final int MAX_FRAGMENTS = 600;
	private static final int MAX_SHATTER_PER_HIT = 3;
	private static final int MAX_RUBBLE_PER_HIT = 18;
	private static final RandomSource RNG = RandomSource.create();

	static Carve at(BlockGetter level, BlockPos pos, BlockState state) {
		if (CARVES.isEmpty()) return null;
		Carve c = CARVES.get(pos.asLong());
		return c != null && c.state() == state ? c : null;
	}

	static void clear() {
		CARVES.clear();
		Physics.clear();
		Rubble.clear();
	}

	static boolean holding(Minecraft mc) {
		return mc.player != null && mc.getSingleplayerServer() != null && mc.player.getMainHandItem().is(Items.MACE);
	}

	static int sampleLight(BlockAndTintGetter level, BlockPos pos) {
		int block = 0, sky = 0;
		int l0 = LevelRenderer.getLightColor(level, pos);
		block = Math.max(block, l0 & 0xFFFF);
		sky = Math.max(sky, l0 >>> 16);
		for (Direction d : Direction.values()) {
			BlockPos n = pos.relative(d);
			int l = LevelRenderer.getLightColor(level, n);
			block = Math.max(block, l & 0xFFFF);
			sky = Math.max(sky, l >>> 16);
			if (!CARVES.isEmpty() && CARVES.containsKey(n.asLong())) {
				for (Direction d2 : Direction.values()) {
					int l2 = LevelRenderer.getLightColor(level, n.relative(d2));
					block = Math.max(block, l2 & 0xFFFF);
					sky = Math.max(sky, l2 >>> 16);
				}
			}
		}
		if (block == 0 && sky == 0) {
			for (Direction d : Direction.values()) {
				int l2 = LevelRenderer.getLightColor(level, pos.relative(d, 2));
				block = Math.max(block, l2 & 0xFFFF);
				sky = Math.max(sky, l2 >>> 16);
			}
		}
		return block | sky << 16;
	}

	static boolean attack(Minecraft mc) {
		if (!holding(mc) || mc.level == null) return false;
		Vec3 eye = mc.player.getEyePosition();
		Vec3 look = mc.player.getViewVector(1);
		double blockDist = REACH;
		BlockHitResult bh = null;
		if (mc.hitResult instanceof BlockHitResult b && b.getType() == HitResult.Type.BLOCK) {
			bh = b;
			blockDist = b.getLocation().distanceTo(eye);
		}
		long now = System.nanoTime();
		FragHit fh = null;
		for (Fragment f : Physics.all) {
			if (now - f.born < 380_000_000L && f.count < 250) continue;
			if (f.pos.distanceSquared(eye.x, eye.y, eye.z) > (REACH + f.radius) * (REACH + f.radius)) continue;
			FragHit h = ray(f, eye, look, Math.min(blockDist, REACH));
			if (h != null && (fh == null || h.t < fh.t)) fh = h;
		}
		mc.player.swing(InteractionHand.MAIN_HAND);
		if (fh != null) {
			smash(mc, fh, look);
		} else if (bh != null && blockDist <= REACH) {
			carve(mc, bh, look);
		}
		return true;
	}

	static boolean use(Minecraft mc) {
		if (!holding(mc) || mc.level == null) return false;
		ClientLevel level = mc.level;
		Vec3 eye = mc.player.getEyePosition();
		Vec3 look = mc.player.getViewVector(1);
		double blockDist = REACH;
		BlockHitResult bh = null;
		if (mc.hitResult instanceof BlockHitResult b && b.getType() == HitResult.Type.BLOCK) {
			bh = b;
			blockDist = b.getLocation().distanceTo(eye);
		}
		FragHit fh = null;
		for (Fragment f : Physics.all) {
			if (f.pos.distanceSquared(eye.x, eye.y, eye.z) > (REACH + f.radius) * (REACH + f.radius)) continue;
			FragHit h = ray(f, eye, look, Math.min(blockDist, REACH));
			if (h != null && (fh == null || h.t < fh.t)) fh = h;
		}
		if (fh != null) {
			Vec3 at = eye.add(look.scale(fh.t));
			Direction face = Direction.getApproximateNearest(-look.x, -look.y, -look.z);
			Rubble.plantBomb(level, at.x, at.y, at.z, face, null, fh.f);
			level.playLocalSound(at.x, at.y, at.z, SoundEvents.HEAVY_CORE_PLACE, SoundSource.BLOCKS, 0.75f, 1.35f, false);
			level.playLocalSound(at.x, at.y, at.z, SoundEvents.STONE_BUTTON_CLICK_ON, SoundSource.BLOCKS, 0.9f, 1.5f, false);
			mc.player.swing(InteractionHand.MAIN_HAND);
			return true;
		}
		if (bh != null && blockDist <= REACH) {
			Vec3 at = bh.getLocation();
			Direction face = bh.getDirection();
			BlockPos bp = bh.getBlockPos();

			BlockState st = level.getBlockState(bp);
			float rel = st.isCollisionShapeFullBlock(level, bp) && at(level, bp, st) == null
					? Carve.Skin.of(st).faceRelief()[face.ordinal()] * Lod.fade(bp) : 0f;
			double bx = at.x + face.getStepX() * rel;
			double by = at.y + face.getStepY() * rel;
			double bz = at.z + face.getStepZ() * rel;
			Rubble.plantBomb(level, bx, by, bz, face, bp, null);
			level.playLocalSound(bx, by, bz, SoundEvents.HEAVY_CORE_PLACE, SoundSource.BLOCKS, 0.75f, 1.35f, false);
			level.playLocalSound(bx, by, bz, SoundEvents.STONE_BUTTON_CLICK_ON, SoundSource.BLOCKS, 0.9f, 1.5f, false);
			mc.player.swing(InteractionHand.MAIN_HAND);
			return true;
		}
		return false;
	}

	static void explode(Minecraft mc, Vec3 center, Direction face) {
		ClientLevel level = mc.level;
		if (level == null) return;
		List<Fragment> preExisting = new ArrayList<>(Physics.all);
		double baseRad = 32.0;
		double maxReach = (baseRad * 1.30 + HOLE_NOISE * 2.5 + 2) / Vox.N;
		List<BlockPos> touched = new ArrayList<>();
		List<RemovedBlock> removedBlocks = new ArrayList<>();
		List<Bit> bits = new ArrayList<>();
		List<BlockPos> nonFullToSmash = new ArrayList<>();

		it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockPos> dirtySections = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
		for (BlockPos bp : BlockPos.betweenClosed(
				BlockPos.containing(center.x - maxReach, center.y - maxReach, center.z - maxReach),
				BlockPos.containing(center.x + maxReach, center.y + maxReach, center.z + maxReach))) {
			BlockPos p = bp.immutable();
			BlockState st = level.getBlockState(p);
			if (st.isAir() || st.getDestroySpeed(level, p) < 0) continue;
			double distBlocks = Vec3.atCenterOf(p).distanceTo(center);
			if (!breakable(level, p, st)) {
				if (!st.hasBlockEntity() && distBlocks <= maxReach * 0.95) nonFullToSmash.add(p);
				continue;
			}
			float hard = st.getDestroySpeed(level, p);
			double rVox = hard <= 0.55f ? baseRad * 1.25 : hard <= 1.65f ? baseRad * 1.12 : baseRad * 0.94;
			Carve old = at(level, p, st);
			BitSet s = old == null ? Vox.full() : (BitSet) old.solid().clone();
			double hx = (center.x - p.getX()) * Vox.N, hy = (center.y - p.getY()) * Vox.N, hz = (center.z - p.getZ()) * Vox.N;
			BitSet removed = new BitSet(Vox.ALL);
			for (int i = s.nextSetBit(0); i >= 0; i = s.nextSetBit(i + 1)) {
				int wx = p.getX() * Vox.N + Vox.x(i), wy = p.getY() * Vox.N + Vox.y(i), wz = p.getZ() * Vox.N + Vox.z(i);
				double n = noise(wx, wy, wz, 3.5) * 0.65 + noise(wx, wy, wz, 7.0) * 0.35;
				double dx = Vox.x(i) + 0.5 - hx, dy = Vox.y(i) + 0.5 - hy, dz = Vox.z(i) + 0.5 - hz;
				if (Math.sqrt(dx * dx + dy * dy + dz * dz) <= rVox + n * 4.0) removed.set(i);
			}
			if (removed.isEmpty()) continue;
			s.andNot(removed);
			pruneTinySpecs(s, removed);
			int exp = exposed(level, p);
			Carve.Skin skin = Carve.Skin.of(st);
			int[] colors = skin.colors(st, level, p);
			if (s.isEmpty()) {
				CARVES.remove(p.asLong());
				setBlock(mc, p, Blocks.AIR.defaultBlockState());
			} else {
				float scorch = (float) Math.clamp(1.15 - distBlocks / (maxReach * 1.15), 0.35, 0.90);
				CARVES.put(p.asLong(), Carve.of(st, s, old != null ? Math.max(old.scorch(), scorch) : scorch));

				int bx = (p.getX() & 15) == 0 ? 1 : (p.getX() & 15) == 15 ? 2 : 0;
				int by = (p.getY() & 15) == 0 ? 1 : (p.getY() & 15) == 15 ? 2 : 0;
				int bz = (p.getZ() & 15) == 0 ? 1 : (p.getZ() & 15) == 15 ? 2 : 0;
				long sec = net.minecraft.core.SectionPos.asLong(p.getX() >> 4, p.getY() >> 4, p.getZ() >> 4);
				dirtySections.putIfAbsent(sec * 27 + bx * 9 + by * 3 + bz, p);
			}
			touched.add(p);
			removedBlocks.add(new RemovedBlock(p, st, skin, colors, removed, (BitSet) s.clone(), exp, 0));
		}

		for (BlockPos rep : dirtySections.values()) {
			BlockState st = level.getBlockState(rep);
			mc.levelRenderer.blockChanged(level, rep, st, st, 8);
		}
		if (!touched.isEmpty()) {
			Physics.invalidateWorldCache();
			Physics.wakeNear(center.x, center.y, center.z, maxReach + 2.0);
			Physics.invalidateLightNear(center.x, center.y, center.z, maxReach + 3.0);
			Rubble.wakeNear(center.x, center.y, center.z, maxReach + 2.0);
		}

		Vector3d hitV = new Vector3d(center.x - face.getStepX() * 0.35, center.y - face.getStepY() * 0.35, center.z - face.getStepZ() * 0.35);
		int spawned = 0;
		int maxBlastChunks = 85;

		removedBlocks.sort((a, b) -> Double.compare(
				Vec3.atCenterOf(b.pos).distanceToSqr(center),
				Vec3.atCenterOf(a.pos).distanceToSqr(center)));
		for (RemovedBlock rb : removedBlocks) {
			int card = rb.removed.cardinality();
			for (int i = rb.removed.nextSetBit(0); i >= 0; i = rb.removed.nextSetBit(i + 1)) {
				if (RNG.nextInt(8) == 0) bits.add(bit(rb.pos, i, rb.skin, rb.colors, face));
			}
			if (spawned >= maxBlastChunks || card < 40) continue;
			BitSet core = erodeFromWall(level, rb.pos, rb.removed, rb.remaining);
			if (core.cardinality() < 20) continue;

			int budget = card > 2600 ? 6 : card > 1500 ? 4 : card > 600 ? 3 : card > 180 ? 2 : 1;
			List<BitSet> pieces = cleavePlanes(core, budget);
			for (BitSet cl : pieces) {
				if (cl.cardinality() < 16 || spawned >= maxBlastChunks) continue;
				Fragment f = new Fragment(level, rb.state, rb.skin, rb.colors, cl, rb.exposed);
				f.pos.set(rb.pos.getX() + f.cx / Vox.N, rb.pos.getY() + f.cy / Vox.N, rb.pos.getZ() + f.cz / Vox.N);
				Vector3d dir = new Vector3d(f.pos).sub(hitV);
				double dist = Math.max(0.25, dir.length());
				dir.div(dist);

				double normalDot = dir.x * face.getStepX() + dir.y * face.getStepY() + dir.z * face.getStepZ();
				double pushFace = normalDot >= -0.15 ? 0.92 : -0.92;
				dir.add(face.getStepX() * pushFace, 0.30, face.getStepZ() * pushFace).normalize();
				double spd = (8.5 + RNG.nextDouble() * 9.5) * Math.clamp(1.35 - dist * 0.14, 0.55, 1.35)
						* Math.clamp(Math.pow(0.08 / Math.max(0.01, f.mass), 0.22), 0.65, 1.50);
				f.v.set(dir.x * spd + RNG.nextGaussian() * 1.6,
						Math.max(1.8, dir.y * spd + 2.8) + RNG.nextDouble() * 2.4,
						dir.z * spd + RNG.nextGaussian() * 1.6);
				double spin = 3.2 + RNG.nextDouble() * 5.2;
				f.w.set(RNG.nextGaussian() * spin, RNG.nextGaussian() * spin, RNG.nextGaussian() * spin);
				spawn(f);
				spawned++;
			}
		}

		for (BlockPos np : nonFullToSmash) {
			BlockState ns = level.getBlockState(np);
			if (ns.isAir()) continue;
			Vec3 out = Vec3.atCenterOf(np).subtract(center);
			Vec3 dir = out.lengthSqr() > 1e-4 ? out.normalize() : Vec3.atLowerCornerOf(face.getUnitVec3i());
			smashNonFull(mc, np, ns, Vec3.atCenterOf(np), face, dir);
		}

		Vec3 blastLook = new Vec3(-face.getStepX(), -face.getStepY(), -face.getStepZ());
		islands(mc, touched, center, blastLook);
		detachUnsupported(mc, touched, center, face, blastLook);

		double blastR = 5.5;
		for (Fragment f : preExisting) {
			if (f.removed) continue;
			double d = f.pos.distance(hitV) - f.radius;
			if (d > blastR) continue;
			double falloff = 1.0 - Math.max(0, d) / blastR;
			double spd = 11.5 * falloff * Math.clamp(Math.pow(0.10 / Math.max(0.01, f.mass), 0.28), 0.35, 1.4);
			Vector3d dir = new Vector3d(f.pos).sub(hitV);
			if (dir.lengthSquared() > 1e-6) dir.normalize();
			else dir.set(0, 1, 0);
			dir.y = Math.max(0.25, dir.y + 0.35);
			dir.normalize();
			Physics.push(f, hitV, dir.mul(spd * f.mass));
		}
		Rubble.blast(center.x, center.y, center.z, blastR, face.getStepX() * 0.4, 0.55, face.getStepZ() * 0.4, 9.5);
		Rubble.triggerBombsNear(center.x, center.y, center.z, 3.6);

		Rubble.spawnExplosionFx(level, center.x, center.y, center.z, 1.0);
		spawnRubble(level, bits, center, face, blastLook, false, Math.min(180, Math.max(75, bits.size())));
		Rubble.blast(center.x, center.y, center.z, 3.4, face.getStepX() * 0.65, 0.45, face.getStepZ() * 0.65, 8.2);

		level.playLocalSound(center.x, center.y, center.z, SoundEvents.GENERIC_EXPLODE.value(), SoundSource.BLOCKS, 2.2f, 0.76f + RNG.nextFloat() * 0.14f, false);
		level.playLocalSound(center.x, center.y, center.z, SoundEvents.DRAGON_FIREBALL_EXPLODE, SoundSource.BLOCKS, 1.35f, 0.60f + RNG.nextFloat() * 0.12f, false);
		level.playLocalSound(center.x, center.y, center.z, SoundEvents.FIREWORK_ROCKET_LARGE_BLAST, SoundSource.BLOCKS, 1.1f, 0.55f + RNG.nextFloat() * 0.12f, false);
		level.playLocalSound(center.x, center.y, center.z, SoundEvents.HEAVY_CORE_BREAK, SoundSource.BLOCKS, 1.15f, 0.52f, false);
	}

	private static boolean solid(ClientLevel level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		return at(level, p, s) != null || !s.isAir() && s.isCollisionShapeFullBlock(level, p);
	}

	private static boolean breakable(ClientLevel level, BlockPos p, BlockState s) {
		return !s.isAir() && s.getDestroySpeed(level, p) >= 0 && !s.hasBlockEntity() && (at(level, p, s) != null || s.isCollisionShapeFullBlock(level, p));
	}

	private static int exposed(ClientLevel level, BlockPos p) {
		int m = 0;
		for (Direction d : Direction.values()) if (!solid(level, p.relative(d))) m |= 1 << d.ordinal();
		return m;
	}

	private record Bit(double x, double y, double z, TextureAtlasSprite sprite, int tx, int ty, int tint) {}

	private record RemovedBlock(BlockPos pos, BlockState state, Carve.Skin skin, int[] colors, BitSet removed, BitSet remaining, int exposed, int structuralCount) {}

	private static void carve(Minecraft mc, BlockHitResult hit, Vec3 look) {
		ClientLevel level = mc.level;
		BlockPos hp = hit.getBlockPos();
		BlockState hs = level.getBlockState(hp);
		if (hs.isAir() || hs.getDestroySpeed(level, hp) < 0) return;
		if (!breakable(level, hp, hs)) {
			smashNonFull(mc, hp, hs, hit.getLocation(), hit.getDirection(), look);
			return;
		}
		Direction face = hit.getDirection();
		Vec3 c = hit.getLocation().subtract(face.getStepX() * 0.5 / Vox.N, face.getStepY() * 0.5 / Vox.N, face.getStepZ() * 0.5 / Vox.N);

		List<Fragment> preExisting = new ArrayList<>(Physics.all);

		float hard = hs.getDestroySpeed(level, hp);
		double matRadius = hard <= 0.55f ? 8.6 : hard <= 1.65f ? 7.8 : 7.2;
		double depthStretch = hard <= 0.55f ? 1.45 : hard <= 1.65f ? 1.35 : 1.05;
		double radius = matRadius * (0.92 + RNG.nextDouble() * 0.18);
		double reach = (radius * depthStretch * 1.12 + HOLE_NOISE + 1) / Vox.N;
		List<Bit> bits = new ArrayList<>();
		List<BlockPos> touched = new ArrayList<>();
		List<RemovedBlock> removedBlocks = new ArrayList<>();
		for (BlockPos bp : BlockPos.betweenClosed(BlockPos.containing(c.x - reach, c.y - reach, c.z - reach), BlockPos.containing(c.x + reach, c.y + reach, c.z + reach))) {
			BlockPos p = bp.immutable();
			RemovedBlock rb = carveBlock(mc, p, c, radius, depthStretch, face, look, bits);
			if (rb != null) {
				touched.add(p);
				removedBlocks.add(rb);
			}
		}
		if (touched.isEmpty()) return;

		boolean anyPierced = false;
		for (RemovedBlock rb : removedBlocks) {
			if (!solid(level, rb.pos.relative(face.getOpposite())) && reachedFace(rb.removed, face.getOpposite())) {
				anyPierced = true;
				break;
			}
		}
		shatterRemoved(level, removedBlocks, c, face, look, bits);

		islands(mc, touched, c, look);

		detachUnsupported(mc, touched, c, face, look);

		Vector3d at = new Vector3d(c.x, c.y, c.z);
		for (Fragment f : preExisting) {
			if (f.removed) continue;
			double d = f.pos.distance(at) - f.radius;
			if (d > 1.15) continue;
			double speed = 2.4 * (1 - Math.max(0, d) / 1.15) * Math.clamp(Math.pow(0.05 / f.mass, 0.3), 0.3, 1.3);
			Vector3d dir = new Vector3d(f.pos).sub(at);
			if (dir.lengthSquared() > 1e-6) dir.normalize();
			dir.mul(0.55).add(look.x * 0.65, look.y * 0.3 + 0.12, look.z * 0.65);
			if (dir.lengthSquared() > 1e-6) dir.normalize();
			Physics.push(f, at, dir.mul(speed * f.mass));
		}
		Rubble.blast(c.x, c.y, c.z, 1.2, look.x * 0.5 + face.getStepX() * 0.3, 0.25, look.z * 0.5 + face.getStepZ() * 0.3, 2.4);

		Carve.Skin skin = Carve.Skin.of(hs);
		int tint = skin.colors(hs, level, hp)[face.ordinal()];
		int totalRemoved = 0;
		for (RemovedBlock rb : removedBlocks) totalRemoved += rb.removed.cardinality();
		dust(level, c, face, look, skin.sprite()[face.ordinal()], tintRgb(skin.average()[face.ordinal()], tint), radius / Vox.N, totalRemoved);
		spawnRubble(level, bits, c, face, look, anyPierced, Math.min(MAX_RUBBLE_PER_HIT, Math.max(10, totalRemoved / 48)));
		sound(level, hs, c, totalRemoved > 250);
	}

	private static int tintRgb(int rgb, int tint) {
		if (tint == -1) return rgb;
		int r = (rgb >> 16 & 255) * (tint >> 16 & 255) / 255, g = (rgb >> 8 & 255) * (tint >> 8 & 255) / 255, b = (rgb & 255) * (tint & 255) / 255;
		return r << 16 | g << 8 | b;
	}

	private static RemovedBlock carveBlock(Minecraft mc, BlockPos bp, Vec3 center, double radius, double depthStretch, Direction face, Vec3 look, List<Bit> bits) {
		ClientLevel level = mc.level;
		BlockState st = level.getBlockState(bp);
		if (!breakable(level, bp, st)) return null;
		Carve old = at(level, bp, st);
		BitSet s = old == null ? Vox.full() : (BitSet) old.solid().clone();
		double hx = (center.x - bp.getX()) * Vox.N, hy = (center.y - bp.getY()) * Vox.N, hz = (center.z - bp.getZ()) * Vox.N;
		Carve.Skin skin = Carve.Skin.of(st);
		int[] colors = skin.colors(st, level, bp);
		boolean floorHit = face.getAxis() == Direction.Axis.Y;

		BitSet removed = new BitSet(Vox.ALL);
		double invDepth = 1.0 / depthStretch;
		for (int i = s.nextSetBit(0); i >= 0; i = s.nextSetBit(i + 1)) {
			int wx = bp.getX() * Vox.N + Vox.x(i), wy = bp.getY() * Vox.N + Vox.y(i), wz = bp.getZ() * Vox.N + Vox.z(i);

			double n = noise(wx, wy, wz, 2.5) * 0.65 + noise(wx, wy, wz, 5.0) * 0.35;
			double dx = Vox.x(i) + 0.5 - hx, dy = Vox.y(i) + 0.5 - hy, dz = Vox.z(i) + 0.5 - hz;
			if (floorHit) {
				dx *= 0.90;
				dz *= 0.90;
				dy *= 1.15;
			} else if (depthStretch > 1.01) {
				double along = dx * (-face.getStepX()) + dy * (-face.getStepY()) + dz * (-face.getStepZ());
				if (along > 0) {
					double shift = along * (1.0 - invDepth);
					dx -= (-face.getStepX()) * shift;
					dy -= (-face.getStepY()) * shift;
					dz -= (-face.getStepZ()) * shift;
				}
			}
			double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
			if (d <= radius + n * HOLE_NOISE) removed.set(i);
		}
		if (removed.isEmpty()) return null;
		s.andNot(removed);

		pruneTinySpecs(s, removed);

		int exposed = exposed(level, bp);
		List<BitSet> loose = new ArrayList<>(pieces(level, bp, s, removed, skin, face));
		loose.addAll(detach(level, bp, s));

		boolean piercedThrough = !solid(level, bp.relative(face.getOpposite())) && reachedFace(removed, face.getOpposite());
		Vector3d hit = new Vector3d(center.x, center.y, center.z);
		int structuralCount = 0;
		for (BitSet part : loose) {
			if (part.cardinality() <= 8) {
				for (int i = part.nextSetBit(0); i >= 0; i = part.nextSetBit(i + 1)) bits.add(bit(bp, i, skin, colors, face));
				continue;
			}
			Fragment f = new Fragment(level, st, skin, colors, part, exposed);
			double nudge = piercedThrough ? -0.02 : 0.025;
			f.pos.set(bp.getX() + f.cx / Vox.N + face.getStepX() * nudge,
					bp.getY() + f.cy / Vox.N + face.getStepY() * nudge,
					bp.getZ() + f.cz / Vox.N + face.getStepZ() * nudge);
			launchChunk(f, hit, face, look, piercedThrough, 0.8);
			spawn(f);
			structuralCount++;
		}
		if (s.isEmpty()) {
			CARVES.remove(bp.asLong());
			setBlock(mc, bp, Blocks.AIR.defaultBlockState());
		} else {
			CARVES.put(bp.asLong(), Carve.of(st, s));

			mc.levelRenderer.blockChanged(level, bp, st, st, 8);
		}
		Physics.invalidateWorldCache();
		Physics.wakeNear(bp.getX() + 0.5, bp.getY() + 0.5, bp.getZ() + 0.5, 1.5);
		Physics.invalidateLightNear(bp.getX() + 0.5, bp.getY() + 0.5, bp.getZ() + 0.5, 2.5);
		Rubble.wakeNear(bp.getX() + 0.5, bp.getY() + 0.5, bp.getZ() + 0.5, 1.5);
		return new RemovedBlock(bp, st, skin, colors, removed, (BitSet) s.clone(), exposed, structuralCount);
	}

	private static void pruneTinySpecs(BitSet s, BitSet removed) {
		BitSet toDrop = new BitSet(Vox.ALL);
		for (int i = s.nextSetBit(0); i >= 0; i = s.nextSetBit(i + 1)) {
			int x = Vox.x(i), y = Vox.y(i), z = Vox.z(i);

			if (x == 0 || x == Vox.N - 1 || y == 0 || y == Vox.N - 1 || z == 0 || z == Vox.N - 1) continue;
			int nb = (s.get(Vox.idx(x + 1, y, z)) ? 1 : 0) + (s.get(Vox.idx(x - 1, y, z)) ? 1 : 0)
					+ (s.get(Vox.idx(x, y + 1, z)) ? 1 : 0) + (s.get(Vox.idx(x, y - 1, z)) ? 1 : 0)
					+ (s.get(Vox.idx(x, y, z + 1)) ? 1 : 0) + (s.get(Vox.idx(x, y, z - 1)) ? 1 : 0);
			if (nb <= 1) toDrop.set(i);
		}
		if (!toDrop.isEmpty()) {
			s.andNot(toDrop);
			removed.or(toDrop);
		}
	}

	private static boolean reachedFace(BitSet vox, Direction d) {
		int a = d.getAxis().ordinal(), layer = d.getAxisDirection().getStep() > 0 ? Vox.N - 1 : 0;
		for (int i = vox.nextSetBit(0); i >= 0; i = vox.nextSetBit(i + 1)) {
			int c = a == 0 ? Vox.x(i) : a == 1 ? Vox.y(i) : Vox.z(i);
			if (c == layer) return true;
		}
		return false;
	}

	private static void shatterRemoved(ClientLevel level, List<RemovedBlock> blocks, Vec3 center, Direction face, Vec3 look, List<Bit> bits) {
		int totalVox = 0, existingStructural = 0;
		for (RemovedBlock rb : blocks) {
			totalVox += rb.removed.cardinality();
			existingStructural += rb.structuralCount;
		}
		if (totalVox == 0) return;

		int maxExtra = Math.max(1, MAX_SHATTER_PER_HIT - Math.min(2, existingStructural));
		int targetChunks = Math.clamp(2 + totalVox / 500, 1, maxExtra);
		Vector3d hit = new Vector3d(center.x, center.y, center.z);
		int spawned = 0;

		for (RemovedBlock rb : blocks) {
			int count = rb.removed.cardinality();
			if (count == 0) continue;
			for (int i = rb.removed.nextSetBit(0); i >= 0; i = rb.removed.nextSetBit(i + 1)) {
				bits.add(bit(rb.pos, i, rb.skin, rb.colors, face));
			}
			if (count < 24 || spawned >= targetChunks) continue;

			BitSet cleanCore = erodeFromWall(level, rb.pos, rb.removed, rb.remaining);
			if (cleanCore.cardinality() < 16) continue;

			int budget = Math.max(1, Math.min(targetChunks - spawned, (int) Math.round(targetChunks * (count / (double) totalVox))));
			List<BitSet> pieces = cleavePlanes(cleanCore, budget);
			boolean pierced = !solid(level, rb.pos.relative(face.getOpposite())) && reachedFace(rb.removed, face.getOpposite());
			for (BitSet cluster : pieces) {
				if (cluster.cardinality() < 14) continue;
				Fragment f = new Fragment(level, rb.state, rb.skin, rb.colors, cluster, rb.exposed);
				f.pos.set(rb.pos.getX() + f.cx / Vox.N, rb.pos.getY() + f.cy / Vox.N, rb.pos.getZ() + f.cz / Vox.N);
				launchChunk(f, hit, face, look, pierced, 1.0);
				spawn(f);
				spawned++;
			}
		}
	}

	private static BitSet erodeFromWall(ClientLevel level, BlockPos bp, BitSet removed, BitSet wall) {
		BitSet core = erodeFromWall(removed, wall);
		if (level == null || bp == null || core.isEmpty()) return core;
		boolean[] nFull = new boolean[6];
		Carve[] nCarve = new Carve[6];
		for (Direction d : Direction.values()) {
			BlockPos np = bp.relative(d);
			BlockState ns = level.getBlockState(np);
			Carve nc = at(level, np, ns);
			nCarve[d.ordinal()] = nc;
			nFull[d.ordinal()] = nc == null && !ns.isAir() && ns.isCollisionShapeFullBlock(level, np);
		}
		for (int i = core.nextSetBit(0); i >= 0; i = core.nextSetBit(i + 1)) {
			int x = Vox.x(i), y = Vox.y(i), z = Vox.z(i);
			if (x == 0 && touchesNeighbor(nFull, nCarve, Direction.WEST, Vox.N - 1, y, z)
					|| x == Vox.N - 1 && touchesNeighbor(nFull, nCarve, Direction.EAST, 0, y, z)
					|| y == 0 && touchesNeighbor(nFull, nCarve, Direction.DOWN, x, Vox.N - 1, z)
					|| y == Vox.N - 1 && touchesNeighbor(nFull, nCarve, Direction.UP, x, 0, z)
					|| z == 0 && touchesNeighbor(nFull, nCarve, Direction.NORTH, x, y, Vox.N - 1)
					|| z == Vox.N - 1 && touchesNeighbor(nFull, nCarve, Direction.SOUTH, x, y, 0)) {
				core.clear(i);
			}
		}
		return core;
	}

	private static boolean touchesNeighbor(boolean[] nFull, Carve[] nCarve, Direction d, int nx, int ny, int nz) {
		int o = d.ordinal();
		if (nFull[o]) return true;
		Carve nc = nCarve[o];
		return nc != null && nc.solid().get(Vox.idx(nx, ny, nz));
	}

	private static BitSet erodeFromWall(BitSet removed, BitSet wall) {
		BitSet core = (BitSet) removed.clone();
		if (wall == null || wall.isEmpty()) return core;
		for (int i = removed.nextSetBit(0); i >= 0; i = removed.nextSetBit(i + 1)) {
			int x = Vox.x(i), y = Vox.y(i), z = Vox.z(i);
			if (Vox.has(wall, x + 1, y, z) || Vox.has(wall, x - 1, y, z)
					|| Vox.has(wall, x, y + 1, z) || Vox.has(wall, x, y - 1, z)
					|| Vox.has(wall, x, y, z + 1) || Vox.has(wall, x, y, z - 1)) {
				core.clear(i);
			}
		}
		return core;
	}

	private static List<BitSet> cleavePlanes(BitSet pool, int maxPieces) {
		List<BitSet> current = new ArrayList<>();
		current.add((BitSet) pool.clone());
		int cuts = Math.max(0, maxPieces - 1);
		for (int step = 0; step < cuts && current.size() < maxPieces; step++) {
			int bigIdx = -1, bigN = 36;
			for (int i = 0; i < current.size(); i++) {
				int n = current.get(i).cardinality();
				if (n > bigN) { bigN = n; bigIdx = i; }
			}
			if (bigIdx < 0) break;
			BitSet target = current.remove(bigIdx);
			double cx = 0, cy = 0, cz = 0;
			for (int i = target.nextSetBit(0); i >= 0; i = target.nextSetBit(i + 1)) {
				cx += Vox.x(i) + 0.5; cy += Vox.y(i) + 0.5; cz += Vox.z(i) + 0.5;
			}
			cx /= bigN; cy /= bigN; cz /= bigN;
			double nx = RNG.nextGaussian(), ny = RNG.nextGaussian(), nz = RNG.nextGaussian();
			double nl = Math.sqrt(nx * nx + ny * ny + nz * nz);
			if (nl < 1e-4) { nx = 1; ny = 0; nz = 0; } else { nx /= nl; ny /= nl; nz /= nl; }

			double bias = (RNG.nextDouble() - 0.5) * 2.8;
			int ox = RNG.nextInt(4096), oy = RNG.nextInt(4096), oz = RNG.nextInt(4096);
			BitSet posSide = new BitSet(Vox.ALL), negSide = new BitSet(Vox.ALL);
			double halfGap = 0.56;
			for (int i = target.nextSetBit(0); i >= 0; i = target.nextSetBit(i + 1)) {
				int vx = Vox.x(i), vy = Vox.y(i), vz = Vox.z(i);
				double warp = noise(vx + ox, vy + oy, vz + oz, 3.4) * 2.25
						+ noise(vx + ox, vy + oy, vz + oz, 1.7) * 0.90;
				double d = (vx + 0.5 - cx) * nx + (vy + 0.5 - cy) * ny + (vz + 0.5 - cz) * nz - bias + warp;
				if (d > halfGap) posSide.set(i);
				else if (d < -halfGap) negSide.set(i);
			}
			if (posSide.cardinality() >= 14 && negSide.cardinality() >= 14) {
				current.add(posSide);
				current.add(negSide);
			} else {
				current.add(target);
				break;
			}
		}
		List<BitSet> out = new ArrayList<>();
		for (BitSet bs : current) {
			cleanChunk(bs);
			if (bs.cardinality() < 14) continue;
			List<BitSet> parts = components(bs, new BitSet(Vox.ALL), new ArrayDeque<>());
			for (BitSet p : parts) {
				if (p.cardinality() >= 14) out.add(p);
			}
		}
		return out;
	}

	private static void cleanChunk(BitSet bs) {
		BitSet drop = new BitSet(Vox.ALL);
		for (int i = bs.nextSetBit(0); i >= 0; i = bs.nextSetBit(i + 1)) {
			int x = Vox.x(i), y = Vox.y(i), z = Vox.z(i);
			int nb = (Vox.has(bs, x + 1, y, z) ? 1 : 0) + (Vox.has(bs, x - 1, y, z) ? 1 : 0)
					+ (Vox.has(bs, x, y + 1, z) ? 1 : 0) + (Vox.has(bs, x, y - 1, z) ? 1 : 0)
					+ (Vox.has(bs, x, y, z + 1) ? 1 : 0) + (Vox.has(bs, x, y, z - 1) ? 1 : 0);
			if (nb <= 1) drop.set(i);
		}
		bs.andNot(drop);
	}

	private static void launchChunk(Fragment f, Vector3d hit, Direction face, Vec3 look, boolean piercedThrough, double scale) {
		Vector3d out = new Vector3d(f.pos).sub(hit);
		if (out.lengthSquared() > 1e-6) out.normalize();
		else out.set(face.getStepX(), face.getStepY(), face.getStepZ());

		double massBoost = Math.clamp(Math.pow(0.03 / Math.max(0.005, f.mass), 0.22), 0.65, 1.35) * scale;
		double spinScale;
		if (face == Direction.UP) {
			double radial = (0.9 + RNG.nextDouble() * 0.9) * massBoost;
			double up = (2.0 + RNG.nextDouble() * 1.1) * massBoost;
			double rx = out.x, rz = out.z;
			double rl = Math.hypot(rx, rz);
			if (rl > 1e-4) { rx /= rl; rz /= rl; } else {
				double a = RNG.nextDouble() * Math.PI * 2;
				rx = Math.cos(a); rz = Math.sin(a);
			}
			f.v.set(rx * radial + look.x * 0.35 + RNG.nextGaussian() * 0.18, up, rz * radial + look.z * 0.35 + RNG.nextGaussian() * 0.18);
			spinScale = 1.5 + RNG.nextDouble() * 1.7;
		} else if (face == Direction.DOWN) {
			double radial = (0.5 + RNG.nextDouble() * 0.7) * massBoost;
			f.v.set(out.x * radial + RNG.nextGaussian() * 0.18, -0.25 - RNG.nextDouble() * 0.5, out.z * radial + RNG.nextGaussian() * 0.18);
			spinScale = 0.8 + RNG.nextDouble() * 1.2;
		} else if (piercedThrough) {
			double forward = (1.6 + RNG.nextDouble() * 1.4) * massBoost;
			double spread = (0.35 + RNG.nextDouble() * 0.45) * massBoost;
			f.v.set(
				look.x * forward + out.x * spread + RNG.nextGaussian() * 0.18,
				look.y * forward + out.y * spread + 0.15 + RNG.nextDouble() * 0.30,
				look.z * forward + out.z * spread + RNG.nextGaussian() * 0.18
			);
			spinScale = 1.0 + RNG.nextDouble() * 1.4;
		} else {
			double rebound = (0.55 + RNG.nextDouble() * 0.60) * massBoost;
			double tangential = (0.25 + RNG.nextDouble() * 0.40) * massBoost;
			double dotN = out.x * face.getStepX() + out.y * face.getStepY() + out.z * face.getStepZ();
			double tx = out.x - face.getStepX() * dotN;
			double ty = out.y - face.getStepY() * dotN;
			double tz = out.z - face.getStepZ() * dotN;
			f.v.set(
				face.getStepX() * rebound + tx * tangential + RNG.nextGaussian() * 0.15,
				face.getStepY() * rebound + ty * tangential + 0.05 + RNG.nextDouble() * 0.30,
				face.getStepZ() * rebound + tz * tangential + RNG.nextGaussian() * 0.15
			);
			spinScale = 0.7 + RNG.nextDouble() * 1.2;
		}
		double spin = spinScale * Math.clamp(massBoost, 0.6, 1.25);
		f.w.set(RNG.nextGaussian() * spin, RNG.nextGaussian() * spin, RNG.nextGaussian() * spin);
	}

	private static Bit bit(BlockPos bp, int i, Carve.Skin skin, int[] colors, Direction face) {
		float[] uv = new float[2];
		Vox.texUv(face, (Vox.x(i) + 0.5f) / Vox.N, (Vox.y(i) + 0.5f) / Vox.N, (Vox.z(i) + 0.5f) / Vox.N, uv, 0);
		return new Bit(bp.getX() + (Vox.x(i) + 0.5) / Vox.N, bp.getY() + (Vox.y(i) + 0.5) / Vox.N, bp.getZ() + (Vox.z(i) + 0.5) / Vox.N,
				skin.sprite()[face.ordinal()], Math.min(15, (int) (uv[0] * Vox.N)), Math.min(15, (int) (uv[1] * Vox.N)), colors[face.ordinal()]);
	}

	private static List<BitSet> pieces(ClientLevel level, BlockPos bp, BitSet s, BitSet removed, Carve.Skin skin, Direction face) {
		var q = skin.quad()[face.ordinal()];
		FaceMesher.Pieces pc = q == null ? null : FaceMesher.pieces(q);
		if (pc == null) return List.of();
		int a = face.getAxis().ordinal();
		boolean pos = face.getAxisDirection().getStep() > 0;
		int[] key = new int[Vox.ALL];
		for (int i = 0; i < Vox.ALL; i++) {
			int[] c = {Vox.x(i), Vox.y(i), Vox.z(i)};
			int id = pc.at((c[0] + 0.5f) / Vox.N, (c[1] + 0.5f) / Vox.N, (c[2] + 0.5f) / Vox.N);
			int depth = pos ? Vox.N - 1 - c[a] : c[a];
			key[i] = id < 0 ? -1 : id * 4 + depth / PIECE_DEPTH;
		}
		java.util.Set<Integer> hit = new java.util.HashSet<>();
		for (int i = removed.nextSetBit(0); i >= 0; i = removed.nextSetBit(i + 1)) if (key[i] >= 0) hit.add(key[i]);
		if (hit.isEmpty()) return List.of();
		boolean[] nSolid = new boolean[6];
		Carve[] nCarve = new Carve[6];
		for (Direction d : Direction.values()) {
			BlockPos np = bp.relative(d);
			nCarve[d.ordinal()] = at(level, np, level.getBlockState(np));
			nSolid[d.ordinal()] = solid(level, np);
		}
		List<BitSet> out = new ArrayList<>();
		for (int k : hit) {
			BitSet piece = new BitSet(Vox.ALL);
			int hitCount = 0;
			for (int i = s.nextSetBit(0); i >= 0; i = s.nextSetBit(i + 1)) if (key[i] == k) piece.set(i);
			for (int i = removed.nextSetBit(0); i >= 0; i = removed.nextSetBit(i + 1)) if (key[i] == k) hitCount++;
			if (piece.isEmpty()) continue;
			int origCount = piece.cardinality() + hitCount;

			boolean frontLayer = (k % 4) == 0;
			if (frontLayer && hitCount >= origCount * 0.30 && piece.cardinality() <= 220) {
				s.andNot(piece);
				out.add(piece);
				continue;
			}
			BitSet held = new BitSet(Vox.ALL);
			ArrayDeque<Integer> queue = new ArrayDeque<>();
			for (int i = piece.nextSetBit(0); i >= 0; i = piece.nextSetBit(i + 1)) {
				if (anchoredAt(i, nSolid, nCarve, face)) {
					held.set(i);
					queue.add(i);
				}
			}
			for (BitSet part : components(piece, held, queue)) {
				s.andNot(part);
				out.add(part);
			}
		}
		return out;
	}

	private static boolean anchoredAt(int i, boolean[] nSolid, Carve[] nCarve, Direction skip) {
		int[] c = {Vox.x(i), Vox.y(i), Vox.z(i)};
		for (Direction d : Direction.values()) {
			if (d.getAxis() == skip.getAxis() || !nSolid[d.ordinal()]) continue;
			int a = d.getAxis().ordinal(), layer = d.getAxisDirection().getStep() > 0 ? Vox.N - 1 : 0;
			if (c[a] != layer) continue;
			Carve nc = nCarve[d.ordinal()];
			if (nc != null) {
				int[] o = c.clone();
				o[a] = Vox.N - 1 - layer;
				if (!nc.solid().get(Vox.idx(o[0], o[1], o[2]))) continue;
			}
			return true;
		}
		return false;
	}

	private static List<BitSet> detach(ClientLevel level, BlockPos bp, BitSet s) {
		BitSet anchored = new BitSet(Vox.ALL);
		ArrayDeque<Integer> queue = new ArrayDeque<>();
		for (Direction d : Direction.values()) {
			BlockPos np = bp.relative(d);
			BlockState ns = level.getBlockState(np);
			Carve nc = at(level, np, ns);
			if (nc == null && !ns.isCollisionShapeFullBlock(level, np)) continue;
			int a = d.getAxis().ordinal();
			int layer = d.getAxisDirection().getStep() > 0 ? Vox.N - 1 : 0;
			for (int i = s.nextSetBit(0); i >= 0; i = s.nextSetBit(i + 1)) {
				int[] c = {Vox.x(i), Vox.y(i), Vox.z(i)};
				if (c[a] != layer) continue;
				if (nc != null) {
					c[a] = Vox.N - 1 - layer;
					if (!nc.solid().get(Vox.idx(c[0], c[1], c[2]))) continue;
				}
				if (!anchored.get(i)) {
					anchored.set(i);
					queue.add(i);
				}
			}
		}
		List<BitSet> parts = components(s, anchored, queue);
		if (anchored.isEmpty() && !parts.isEmpty()) {
			BitSet big = parts.get(0);
			for (BitSet p : parts) if (p.cardinality() > big.cardinality()) big = p;
			parts.remove(big);
		}
		for (BitSet p : parts) s.andNot(p);
		return parts;
	}

	private static void islands(Minecraft mc, List<BlockPos> touched, Vec3 hit, Vec3 look) {
		ClientLevel level = mc.level;
		LongOpenHashSet seen = new LongOpenHashSet();
		List<BlockPos> starts = new ArrayList<>();
		for (BlockPos p : touched) {
			starts.add(p);
			for (Direction d : Direction.values()) starts.add(p.relative(d));
		}
		for (BlockPos start : starts) {
			if (seen.contains(start.asLong()) || !solid(level, start)) continue;
			List<BlockPos> group = new ArrayList<>();
			ArrayDeque<BlockPos> queue = new ArrayDeque<>();
			queue.add(start);
			seen.add(start.asLong());
			boolean anchored = false;
			while (!queue.isEmpty() && !anchored) {
				BlockPos p = queue.poll();
				BlockState ps = level.getBlockState(p);
				if (!breakable(level, p, ps) || group.size() >= ISLAND_MAX || p.getY() <= level.getMinY()) {
					anchored = true;
					break;
				}
				group.add(p);
				for (Direction d : Direction.values()) {
					BlockPos n = p.relative(d);
					if (!solid(level, n) || !touching(level, p, n, d)) {
						BlockState ns = level.getBlockState(n);
						if (!ns.isAir() && !ns.getCollisionShape(level, n).isEmpty() && !solid(level, n)) anchored = true;
						continue;
					}
					if (seen.add(n.asLong())) queue.add(n);
				}
			}
			if (anchored || group.isEmpty()) continue;
			dropGroup(mc, group, hit, look);
		}
	}

	private static boolean touching(ClientLevel level, BlockPos p, BlockPos n, Direction d) {
		Carve cp = at(level, p, level.getBlockState(p)), cn = at(level, n, level.getBlockState(n));
		if (cp == null && cn == null) return true;
		int a = d.getAxis().ordinal(), lp = d.getAxisDirection().getStep() > 0 ? Vox.N - 1 : 0, ln = Vox.N - 1 - lp;
		int b = (a + 1) % 3, c = (a + 2) % 3;
		int[] v = new int[3];
		int pairs = 0;
		for (int i = 0; i < Vox.N; i++) for (int j = 0; j < Vox.N; j++) {
			v[b] = i;
			v[c] = j;
			v[a] = lp;
			if (cp != null && !cp.solid().get(Vox.idx(v[0], v[1], v[2]))) continue;
			v[a] = ln;
			if (cn != null && !cn.solid().get(Vox.idx(v[0], v[1], v[2]))) continue;
			if (++pairs >= HOLD) return true;
		}
		return false;
	}

	private static void dropGroup(Minecraft mc, List<BlockPos> group, Vec3 hit, Vec3 look) {
		ClientLevel level = mc.level;
		int mx = Integer.MAX_VALUE, my = Integer.MAX_VALUE, mz = Integer.MAX_VALUE;
		for (BlockPos p : group) {
			mx = Math.min(mx, p.getX());
			my = Math.min(my, p.getY());
			mz = Math.min(mz, p.getZ());
		}
		LongOpenHashSet in = new LongOpenHashSet();
		for (BlockPos p : group) in.add(p.asLong());
		List<Fragment.Cell> cells = new ArrayList<>();
		for (BlockPos p : group) {
			BlockState st = level.getBlockState(p);
			Carve c = at(level, p, st);
			int exposed = 0;
			for (Direction d : Direction.values()) {
				BlockPos n = p.relative(d);
				if (!in.contains(n.asLong()) && !solid(level, n)) exposed |= 1 << d.ordinal();
			}
			Carve.Skin skin = Carve.Skin.of(st);
			cells.add(new Fragment.Cell(p.getX() - mx, p.getY() - my, p.getZ() - mz, st, skin, skin.colors(st, level, p),
					c != null ? (BitSet) c.solid().clone() : Vox.full(), exposed));
		}
		Fragment f = new Fragment(level, cells);
		f.pos.set(mx + f.cx / Vox.N, my + f.cy / Vox.N, mz + f.cz / Vox.N);
		for (BlockPos p : group) {
			CARVES.remove(p.asLong());
			setBlock(mc, p, Blocks.AIR.defaultBlockState());
		}
		spawn(f);

		double kickSpeed = Math.clamp(4.2 * Math.pow(1.0 / Math.max(0.25, f.mass), 0.35), 2.0, 6.8);
		Vector3d impDir = new Vector3d(look.x, Math.max(-0.15, look.y) + 0.16, look.z);
		if (impDir.lengthSquared() > 1e-6) impDir.normalize();
		Physics.push(f, new Vector3d(hit.x, hit.y, hit.z), impDir.mul(f.mass * kickSpeed));
		detachUnsupported(mc, group, hit, Direction.getApproximateNearest(-look.x, -look.y, -look.z), look);
	}

	private static boolean isHangingPlant(BlockState st) {
		var b = st.getBlock();
		return b instanceof VineBlock || b instanceof CaveVines || b instanceof WeepingVinesBlock
				|| b instanceof WeepingVinesPlantBlock || b instanceof HangingMossBlock;
	}

	private static void detachUnsupported(Minecraft mc, List<BlockPos> emptied, Vec3 hit, Direction face, Vec3 look) {
		ClientLevel level = mc.level;
		if (level == null || emptied.isEmpty()) return;
		LongOpenHashSet checked = new LongOpenHashSet();
		for (BlockPos bp : emptied) {
			if (!level.getBlockState(bp).isAir()) continue;
			for (Direction d : Direction.values()) {
				BlockPos np = bp.relative(d);
				if (!checked.add(np.asLong())) continue;
				BlockState ns = level.getBlockState(np);
				if (ns.isAir() || ns.getDestroySpeed(level, np) < 0 || ns.hasBlockEntity() || breakable(level, np, ns)) continue;
				if ((d == Direction.DOWN && isHangingPlant(ns)) || !ns.canSurvive(level, np)) {
					smashNonFull(mc, np, ns, Vec3.atCenterOf(np), face, look);
				}
			}
		}
	}

	private static void smashNonFull(Minecraft mc, BlockPos hp, BlockState hs, Vec3 hitLoc, Direction face, Vec3 look) {
		ClientLevel level = mc.level;
		if (level == null || hs.isAir() || hs.getDestroySpeed(level, hp) < 0) return;
		var block = hs.getBlock();
		Vector3d hitV = new Vector3d(hitLoc.x, hitLoc.y, hitLoc.z);

		if (block instanceof DoorBlock) {
			List<BlockPos> halves = new ArrayList<>(2);
			halves.add(hp);
			BlockPos other = hs.getValue(DoorBlock.HALF) == DoubleBlockHalf.LOWER ? hp.above() : hp.below();
			if (level.getBlockState(other).getBlock() instanceof DoorBlock) halves.add(other);
			for (BlockPos bp : halves) {
				BlockState st = level.getBlockState(bp);
				Carve.Skin skin = Carve.Skin.of(st);
				int[] colors = skin.colors(st, level, bp);
				BitSet vox = voxelizeShape(level, bp, st, true);
				if (vox.cardinality() >= 24) {
					for (BitSet cl : cleavePlanes(vox, 2)) {
						if (cl.cardinality() < 12) continue;
						Fragment f = new Fragment(level, st, skin, colors, cl, 63);
						f.pos.set(bp.getX() + f.cx / Vox.N, bp.getY() + f.cy / Vox.N, bp.getZ() + f.cz / Vox.N);
						launchChunk(f, hitV, face, look, true, 1.05);
						spawn(f);
					}
				}
				List<Bit> bits = new ArrayList<>();
				collectModelBits(level, bp, st, bits, 16);
				spawnRubble(level, bits, Vec3.atCenterOf(bp), face, look, true, Math.min(12, Math.max(6, bits.size())));
				dust(level, Vec3.atCenterOf(bp), face, look, skin.sprite()[face.ordinal()],
						tintRgb(skin.average()[face.ordinal()], colors[face.ordinal()]), 0.42, 220);
				setBlock(mc, bp, Blocks.AIR.defaultBlockState());
			}
			sound(level, hs, hitLoc, true);
			return;
		}

		if (isHangingPlant(hs)) {
			List<BlockPos> strand = new ArrayList<>();
			BlockPos cur = hp;
			for (int k = 0; k < 12; k++) {
				BlockState st = level.getBlockState(cur);
				if (!isHangingPlant(st)) break;
				strand.add(cur);
				cur = cur.below();
			}
			boolean cross45 = !(hs.getBlock() instanceof VineBlock);

			int groupLen = cross45 ? 2 : 3;
			for (int start = 0; start < strand.size(); start += groupLen) {
				int end = Math.min(strand.size(), start + groupLen);
				BlockPos bottomPos = strand.get(end - 1);
				List<Fragment.Cell> cells = new ArrayList<>();
				for (int idx = start; idx < end; idx++) {
					BlockPos bp = strand.get(idx);
					BlockState st = level.getBlockState(bp);
					Carve.Skin skin = Carve.Skin.of(st);
					int[] colors = skin.colors(st, level, bp);
					BitSet vox = cross45 ? voxelizeCrossLocal(st) : voxelizeModelQuads(level, bp, st);
					if (vox.cardinality() >= 8) {
						cells.add(new Fragment.Cell(0, bp.getY() - bottomPos.getY(), 0, st, skin, colors, vox, 0));
					}
					List<Bit> bits = new ArrayList<>();
					collectModelBits(level, bp, st, bits, 10);
					spawnRubble(level, bits, Vec3.atCenterOf(bp), face, look, true, Math.min(idx == 0 ? 7 : 4, bits.size()));
					if (idx < 3) {
						dust(level, Vec3.atCenterOf(bp), face, look, skin.sprite()[0],
								tintRgb(skin.average()[0], colors[0]), 0.30, 80);
					}
				}
				if (!cells.isEmpty()) {
					Fragment f = new Fragment(level, cells);
					if (cross45) {
						double dx = (f.cx - 8.0) / Vox.N, dz = (f.cz - 8.0) / Vox.N;
						double cs = Math.cos(Math.PI / 4.0), sn = Math.sin(Math.PI / 4.0);
						f.pos.set(bottomPos.getX() + 0.5 + dx * cs + dz * sn,
								bottomPos.getY() + f.cy / Vox.N,
								bottomPos.getZ() + 0.5 - dx * sn + dz * cs);
						f.q.rotationY(Math.PI / 4.0);
						f.qPrev.set(f.q);
					} else {
						f.pos.set(bottomPos.getX() + f.cx / Vox.N, bottomPos.getY() + f.cy / Vox.N, bottomPos.getZ() + f.cz / Vox.N);
					}
					double push = start == 0 ? 1.1 : 0.4;
					f.v.set(
						look.x * push + RNG.nextGaussian() * 0.25,
						-0.20 + RNG.nextGaussian() * 0.20,
						look.z * push + RNG.nextGaussian() * 0.25
					);
					f.w.set(RNG.nextGaussian() * 1.6, RNG.nextGaussian() * 1.4, RNG.nextGaussian() * 1.6);
					spawn(f);
				}
			}
			for (BlockPos bp : strand) setBlock(mc, bp, Blocks.AIR.defaultBlockState());
			sound(level, hs, hitLoc, false);
			return;
		}

		if (block instanceof AzaleaBlock) {
			Carve.Skin skin = Carve.Skin.of(hs);
			int[] colors = skin.colors(hs, level, hp);
			BitSet vox = new BitSet(Vox.ALL);

			for (int y = 5; y < Vox.N; y++) for (int z = 0; z < Vox.N; z++) for (int x = 0; x < Vox.N; x++) vox.set(Vox.idx(x, y, z));
			for (int y = 0; y < 5; y++) for (int z = 6; z <= 9; z++) for (int x = 6; x <= 9; x++) vox.set(Vox.idx(x, y, z));
			for (BitSet cl : cleavePlanes(vox, 3)) {
				if (cl.cardinality() < 16) continue;
				Fragment f = new Fragment(level, hs, skin, colors, cl, 63);
				f.pos.set(hp.getX() + f.cx / Vox.N, hp.getY() + f.cy / Vox.N, hp.getZ() + f.cz / Vox.N);
				launchChunk(f, hitV, face, look, true, 0.85);
				spawn(f);
			}
			List<Bit> bits = new ArrayList<>();
			collectModelBits(level, hp, hs, bits, 20);
			spawnRubble(level, bits, Vec3.atCenterOf(hp), face, look, true, Math.min(16, Math.max(10, bits.size())));
			dust(level, Vec3.atCenterOf(hp), face, look, skin.sprite()[Direction.UP.ordinal()],
					tintRgb(skin.average()[Direction.UP.ordinal()], colors[Direction.UP.ordinal()]), 0.48, 280);
			setBlock(mc, hp, Blocks.AIR.defaultBlockState());
			sound(level, hs, hitLoc, true);
			return;
		}

		if (block instanceof DoublePlantBlock) {
			List<BlockPos> halves = new ArrayList<>(2);
			halves.add(hp);
			BlockPos other = hs.getValue(DoublePlantBlock.HALF) == DoubleBlockHalf.LOWER ? hp.above() : hp.below();
			if (level.getBlockState(other).getBlock() instanceof DoublePlantBlock) halves.add(other);
			for (BlockPos bp : halves) {
				BlockState st = level.getBlockState(bp);
				spawnCrossFragments(level, bp, st, hitV, face, look, 2);
				setBlock(mc, bp, Blocks.AIR.defaultBlockState());
			}
			sound(level, hs, hitLoc, false);
			return;
		}

		if (block instanceof FlowerBedBlock || block instanceof LeafLitterBlock) {
			spawnFlowerBedFragments(level, hp, hs, hitV, look);
			setBlock(mc, hp, Blocks.AIR.defaultBlockState());
			sound(level, hs, hitLoc, false);
			return;
		}

		if (block instanceof VegetationBlock) {
			spawnCrossFragments(level, hp, hs, hitV, face, look, 2);
			setBlock(mc, hp, Blocks.AIR.defaultBlockState());
			sound(level, hs, hitLoc, false);
			return;
		}

		Carve.Skin skin = Carve.Skin.of(hs);
		int[] colors = skin.colors(hs, level, hp);
		BitSet vox = voxelizeShape(level, hp, hs, false);
		if (vox.cardinality() >= 36) {
			for (BitSet cl : cleavePlanes(vox, vox.cardinality() > 500 ? 3 : 2)) {
				if (cl.cardinality() < 12) continue;
				Fragment f = new Fragment(level, hs, skin, colors, cl, 63);
				f.pos.set(hp.getX() + f.cx / Vox.N, hp.getY() + f.cy / Vox.N, hp.getZ() + f.cz / Vox.N);
				launchChunk(f, hitV, face, look, true, 0.9);
				spawn(f);
			}
		}
		List<Bit> bits = new ArrayList<>();
		collectModelBits(level, hp, hs, bits, 18);
		spawnRubble(level, bits, Vec3.atCenterOf(hp), face, look, true, Math.min(16, Math.max(8, bits.size())));
		dust(level, Vec3.atCenterOf(hp), face, look, skin.sprite()[face.ordinal()],
				tintRgb(skin.average()[face.ordinal()], colors[face.ordinal()]), 0.38, Math.max(100, vox.cardinality() / 2));
		setBlock(mc, hp, Blocks.AIR.defaultBlockState());
		sound(level, hs, hitLoc, vox.cardinality() > 300);
	}

	private static BitSet voxelizeShape(ClientLevel level, BlockPos bp, BlockState st, boolean maskCutout) {
		BitSet vox = new BitSet(Vox.ALL);
		var shape = st.getCollisionShape(level, bp);
		if (shape.isEmpty()) return vox;
		for (AABB b : shape.toAabbs()) {
			int x0 = Math.clamp((int) Math.floor(b.minX * Vox.N + 0.01), 0, Vox.N - 1);
			int x1 = Math.clamp((int) Math.ceil(b.maxX * Vox.N - 0.01) - 1, 0, Vox.N - 1);
			int y0 = Math.clamp((int) Math.floor(b.minY * Vox.N + 0.01), 0, Vox.N - 1);
			int y1 = Math.clamp((int) Math.ceil(b.maxY * Vox.N - 0.01) - 1, 0, Vox.N - 1);
			int z0 = Math.clamp((int) Math.floor(b.minZ * Vox.N + 0.01), 0, Vox.N - 1);
			int z1 = Math.clamp((int) Math.ceil(b.maxZ * Vox.N - 0.01) - 1, 0, Vox.N - 1);
			for (int x = x0; x <= x1; x++) for (int y = y0; y <= y1; y++) for (int z = z0; z <= z1; z++) {
				vox.set(Vox.idx(x, y, z));
			}
		}
		if (maskCutout && !vox.isEmpty()) {
			Carve.Skin skin = Carve.Skin.of(st);
			for (Direction d : new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
				BakedQuad q = skin.quad()[d.ordinal()];
				if (q == null) continue;
				Vector3f ea = new Vector3f(q.position1()).sub(q.position0());
				Vector3f eb = new Vector3f(q.position3()).sub(q.position0());
				if (ea.length() < 0.7f || eb.length() < 0.7f) continue;
				SpriteContents sc = q.sprite().contents();
				NativeImage img = sc.byMipLevel != null && sc.byMipLevel.length > 0 ? sc.byMipLevel[0] : null;
				if (img == null) continue;
				int w = sc.width(), h = sc.height();
				float u0 = BakedQuadUv.u(q, 0), v0 = BakedQuadUv.v(q, 0);
				float dua = BakedQuadUv.u(q, 1) - u0, dva = BakedQuadUv.v(q, 1) - v0;
				float dub = BakedQuadUv.u(q, 3) - u0, dvb = BakedQuadUv.v(q, 3) - v0;
				float su = q.sprite().getU1() - q.sprite().getU0(), sv = q.sprite().getV1() - q.sprite().getV0();
				int axis = d.getAxis().ordinal();
				Vector3f pt = new Vector3f();
				for (int j = 0; j < Vox.N; j++) {
					for (int i = 0; i < Vox.N; i++) {
						float fa = (i + 0.5f) / Vox.N, fb = (j + 0.5f) / Vox.N;
						float u = u0 + fa * dua + fb * dub, v = v0 + fa * dva + fb * dvb;
						int tx = Math.clamp((int) Math.floor((u - q.sprite().getU0()) / su * w), 0, w - 1);
						int ty = Math.clamp((int) Math.floor((v - q.sprite().getV0()) / sv * h), 0, h - 1);
						if ((img.getPixel(tx, ty) >>> 24) >= 128) continue;
						pt.set(q.position0()).fma(fa, ea).fma(fb, eb);
						int px = Math.clamp((int) Math.floor(pt.x * Vox.N), 0, Vox.N - 1);
						int py = Math.clamp((int) Math.floor(pt.y * Vox.N), 0, Vox.N - 1);
						int pz = Math.clamp((int) Math.floor(pt.z * Vox.N), 0, Vox.N - 1);
						for (int t = 0; t < Vox.N; t++) {
							int vx = axis == 0 ? t : px, vy = axis == 1 ? t : py, vz = axis == 2 ? t : pz;
							vox.clear(Vox.idx(vx, vy, vz));
						}
					}
				}
				break;
			}
		}
		return vox;
	}

	private static void spawnCrossFragments(ClientLevel level, BlockPos bp, BlockState st, Vector3d hitV, Direction face, Vec3 look, int maxPieces) {
		Carve.Skin skin = Carve.Skin.of(st);
		int[] colors = skin.colors(st, level, bp);
		BitSet vox = voxelizeCrossLocal(st);
		if (vox.cardinality() >= 6) {
			List<BitSet> parts = splitThinCross(vox, maxPieces);
			double cs = Math.cos(Math.PI / 4.0), sn = Math.sin(Math.PI / 4.0);
			for (BitSet part : parts) {
				if (part.cardinality() < 4) continue;
				Fragment f = new Fragment(level, st, skin, colors, part, 0);
				double dx = (f.cx - 8.0) / Vox.N, dz = (f.cz - 8.0) / Vox.N;
				f.pos.set(bp.getX() + 0.5 + dx * cs + dz * sn,
						bp.getY() + f.cy / Vox.N + 0.02,
						bp.getZ() + 0.5 - dx * sn + dz * cs);
				f.q.rotationY(Math.PI / 4.0);
				f.qPrev.set(f.q);
				f.v.set(look.x * (0.9 + RNG.nextDouble() * 0.9) + RNG.nextGaussian() * 0.45,
						1.0 + RNG.nextDouble() * 0.95,
						look.z * (0.9 + RNG.nextDouble() * 0.9) + RNG.nextGaussian() * 0.45);
				f.w.set(RNG.nextGaussian() * 2.8, RNG.nextGaussian() * 2.6, RNG.nextGaussian() * 2.8);
				spawn(f);
			}
		}
		List<Bit> bits = new ArrayList<>();
		collectModelBits(level, bp, st, bits, 10);
		spawnRubble(level, bits, Vec3.atCenterOf(bp), face, look, true, Math.min(7, bits.size()));
		dust(level, Vec3.atCenterOf(bp), Direction.UP, look, skin.sprite()[0],
				tintRgb(skin.average()[0], colors[0]), 0.32, 70);
	}

	private static List<BitSet> splitThinCross(BitSet vox, int maxPieces) {
		if (maxPieces <= 1 || vox.cardinality() < 30) return List.of(vox);
		double cy = 0;
		int n = 0;
		for (int i = vox.nextSetBit(0); i >= 0; i = vox.nextSetBit(i + 1)) {
			cy += Vox.y(i) + 0.5;
			n++;
		}
		int splitY = Math.clamp((int) Math.round(cy / Math.max(1, n)), 3, Vox.N - 4);
		BitSet lower = new BitSet(Vox.ALL), upper = new BitSet(Vox.ALL);
		for (int i = vox.nextSetBit(0); i >= 0; i = vox.nextSetBit(i + 1)) {
			if (Vox.y(i) < splitY) lower.set(i);
			else if (Vox.y(i) > splitY) upper.set(i);
		}
		List<BitSet> out = new ArrayList<>(2);
		if (lower.cardinality() >= 6) out.add(lower);
		if (upper.cardinality() >= 6) out.add(upper);
		return out.isEmpty() ? List.of(vox) : out;
	}

	private static void spawnFlowerBedFragments(ClientLevel level, BlockPos bp, BlockState st, Vector3d hitV, Vec3 look) {
		var model = Minecraft.getInstance().getBlockRenderer().getBlockModel(st);
		List<BlockModelPart> parts = new ArrayList<>();
		model.collectParts(RandomSource.create(st.getSeed(bp)), parts);
		BitSet vox = new BitSet(Vox.ALL);
		TextureAtlasSprite petalSp = null;
		int petalTint = -1;
		int vy = st.getBlock() instanceof LeafLitterBlock ? 0 : 2;
		for (BlockModelPart part : parts) {
			for (int fi = 0; fi <= 6; fi++) {
				Direction cull = fi < 6 ? Direction.values()[fi] : null;
				for (BakedQuad q : part.getQuads(cull)) {
					if (q.direction() != Direction.UP) continue;
					TextureAtlasSprite sp = q.sprite();
					SpriteContents sc = sp.contents();
					NativeImage img = sc.byMipLevel != null && sc.byMipLevel.length > 0 ? sc.byMipLevel[0] : null;
					if (img == null) continue;
					if (petalSp == null) {
						petalSp = sp;
						petalTint = q.tintIndex();
					}
					int w = sc.width(), h = sc.height();
					float u0 = BakedQuadUv.u(q, 0), v0 = BakedQuadUv.v(q, 0);
					float dua = BakedQuadUv.u(q, 1) - u0, dva = BakedQuadUv.v(q, 1) - v0;
					float dub = BakedQuadUv.u(q, 3) - u0, dvb = BakedQuadUv.v(q, 3) - v0;
					float su = sp.getU1() - sp.getU0(), sv = sp.getV1() - sp.getV0();
					if (Math.abs(su) < 1e-6f || Math.abs(sv) < 1e-6f) continue;
					for (int j = 0; j < 8; j++) {
						for (int i = 0; i < 8; i++) {
							float fa = (i + 0.5f) / 8f, fb = (j + 0.5f) / 8f;
							float u = u0 + fa * dua + fb * dub, v = v0 + fa * dva + fb * dvb;
							int tx = Math.clamp((int) Math.floor((u - sp.getU0()) / su * w), 0, w - 1);
							int ty = Math.clamp((int) Math.floor((v - sp.getV0()) / sv * h), 0, h - 1);
							if ((img.getPixel(tx, ty) >>> 24) < 128) continue;
							int gx = Math.clamp(tx * Vox.N / Math.max(1, w), 0, Vox.N - 1);
							int gz = Math.clamp(ty * Vox.N / Math.max(1, h), 0, Vox.N - 1);
							vox.set(Vox.idx(gx, vy, gz));
						}
					}
				}
			}
		}
		if (petalSp == null) petalSp = model.particleIcon();
		Carve.Skin skin = Carve.Skin.uniform(petalSp, petalTint);
		int[] colors = skin.colors(st, level, bp);
		double yaw = 0;
		if (st.hasProperty(FlowerBedBlock.FACING)) {
			Direction fd = st.getValue(FlowerBedBlock.FACING);
			yaw = switch (fd) {
				case EAST -> -Math.PI / 2.0;
				case SOUTH -> Math.PI;
				case WEST -> Math.PI / 2.0;
				default -> 0.0;
			};
		} else if (st.hasProperty(LeafLitterBlock.FACING)) {
			Direction fd = st.getValue(LeafLitterBlock.FACING);
			yaw = switch (fd) {
				case EAST -> -Math.PI / 2.0;
				case SOUTH -> Math.PI;
				case WEST -> Math.PI / 2.0;
				default -> 0.0;
			};
		}
		double cs = Math.cos(yaw), sn = Math.sin(yaw);

		List<BitSet> flowers = components(vox, new BitSet(Vox.ALL), new ArrayDeque<>());
		for (BitSet fl : flowers) {
			if (fl.cardinality() < 2) continue;
			Fragment f = new Fragment(level, st, skin, colors, fl, 0);
			double dx = (f.cx - 8.0) / Vox.N, dz = (f.cz - 8.0) / Vox.N;
			f.pos.set(bp.getX() + 0.5 + dx * cs + dz * sn,
					bp.getY() + f.cy / Vox.N + 0.03,
					bp.getZ() + 0.5 - dx * sn + dz * cs);
			f.q.rotationY(yaw);
			f.qPrev.set(f.q);
			f.v.set(look.x * (0.65 + RNG.nextDouble() * 0.75) + RNG.nextGaussian() * 0.45,
					1.15 + RNG.nextDouble() * 0.95,
					look.z * (0.65 + RNG.nextDouble() * 0.75) + RNG.nextGaussian() * 0.45);
			f.w.set(RNG.nextGaussian() * 3.2, RNG.nextGaussian() * 3.2, RNG.nextGaussian() * 3.2);
			spawn(f);
		}
		dust(level, Vec3.atCenterOf(bp), Direction.UP, look, petalSp, tintRgb(skin.average()[0], colors[0]), 0.35, 70);
	}

	private static BitSet voxelizeCrossLocal(BlockState st) {
		BitSet vox = new BitSet(Vox.ALL);
		TextureAtlasSprite sp = Minecraft.getInstance().getBlockRenderer().getBlockModel(st).particleIcon();
		SpriteContents sc = sp.contents();
		NativeImage img = sc.byMipLevel != null && sc.byMipLevel.length > 0 ? sc.byMipLevel[0] : null;
		if (img == null) return vox;
		int w = sc.width(), h = sc.height();
		for (int vy = 0; vy < Vox.N; vy++) {
			int ty = Math.clamp((Vox.N - 1 - vy) * h / Vox.N, 0, h - 1);
			for (int u = 0; u < Vox.N; u++) {
				int tx = Math.clamp(u * w / Vox.N, 0, w - 1);
				if ((img.getPixel(tx, ty) >>> 24) < 128) continue;
				vox.set(Vox.idx(u, vy, 7));
				vox.set(Vox.idx(7, vy, u));
			}
		}
		return vox;
	}

	private static BitSet voxelizeModelQuads(ClientLevel level, BlockPos bp, BlockState st) {
		BitSet vox = new BitSet(Vox.ALL);
		var model = Minecraft.getInstance().getBlockRenderer().getBlockModel(st);
		List<BlockModelPart> parts = new ArrayList<>();
		model.collectParts(RandomSource.create(st.getSeed(bp)), parts);
		Vector3f ea = new Vector3f(), eb = new Vector3f(), pt = new Vector3f();
		for (BlockModelPart part : parts) {
			for (int fi = 0; fi <= 6; fi++) {
				Direction cull = fi < 6 ? Direction.values()[fi] : null;
				for (BakedQuad q : part.getQuads(cull)) {
					SpriteContents sc = q.sprite().contents();
					NativeImage img = sc.byMipLevel != null && sc.byMipLevel.length > 0 ? sc.byMipLevel[0] : null;
					if (img == null) continue;
					int w = sc.width(), h = sc.height();
					Vector3fc p0 = q.position0();
					ea.set(q.position1()).sub(p0);
					eb.set(q.position3()).sub(p0);
					float u0 = BakedQuadUv.u(q, 0), v0 = BakedQuadUv.v(q, 0);
					float dua = BakedQuadUv.u(q, 1) - u0, dva = BakedQuadUv.v(q, 1) - v0;
					float dub = BakedQuadUv.u(q, 3) - u0, dvb = BakedQuadUv.v(q, 3) - v0;
					float su = q.sprite().getU1() - q.sprite().getU0(), sv = q.sprite().getV1() - q.sprite().getV0();
					if (Math.abs(su) < 1e-6f || Math.abs(sv) < 1e-6f) continue;
					for (int j = 0; j < Vox.N; j++) {
						for (int i = 0; i < Vox.N; i++) {
							float fa = (i + 0.5f) / Vox.N, fb = (j + 0.5f) / Vox.N;
							float u = u0 + fa * dua + fb * dub, v = v0 + fa * dva + fb * dvb;
							int tx = Math.clamp((int) Math.floor((u - q.sprite().getU0()) / su * w), 0, w - 1);
							int ty = Math.clamp((int) Math.floor((v - q.sprite().getV0()) / sv * h), 0, h - 1);
							if ((img.getPixel(tx, ty) >>> 24) < 128) continue;
							pt.set(p0).fma(fa, ea).fma(fb, eb);
							int vx = Math.clamp((int) Math.floor(pt.x * Vox.N), 0, Vox.N - 1);
							int vy = Math.clamp((int) Math.floor(pt.y * Vox.N), 0, Vox.N - 1);
							int vz = Math.clamp((int) Math.floor(pt.z * Vox.N), 0, Vox.N - 1);
							vox.set(Vox.idx(vx, vy, vz));
						}
					}
				}
			}
		}
		return vox;
	}

	private static void collectModelBits(ClientLevel level, BlockPos bp, BlockState st, List<Bit> out, int limit) {
		var model = Minecraft.getInstance().getBlockRenderer().getBlockModel(st);
		List<BlockModelPart> parts = new ArrayList<>();
		model.collectParts(RandomSource.create(st.getSeed(bp)), parts);
		List<Bit> pool = new ArrayList<>();
		Vector3f ea = new Vector3f(), eb = new Vector3f(), pt = new Vector3f();
		for (BlockModelPart part : parts) {
			for (int fi = 0; fi <= 6; fi++) {
				Direction cull = fi < 6 ? Direction.values()[fi] : null;
				for (BakedQuad q : part.getQuads(cull)) {
					TextureAtlasSprite sp = q.sprite();
					SpriteContents sc = sp.contents();
					NativeImage img = sc.byMipLevel != null && sc.byMipLevel.length > 0 ? sc.byMipLevel[0] : null;
					if (img == null) continue;
					int w = sc.width(), h = sc.height();
					int tint = q.tintIndex() < 0 ? -1 : 0xFF000000 | Minecraft.getInstance().getBlockColors().getColor(st, level, bp, q.tintIndex());
					Vector3fc p0 = q.position0();
					ea.set(q.position1()).sub(p0);
					eb.set(q.position3()).sub(p0);
					float u0 = BakedQuadUv.u(q, 0), v0 = BakedQuadUv.v(q, 0);
					float dua = BakedQuadUv.u(q, 1) - u0, dva = BakedQuadUv.v(q, 1) - v0;
					float dub = BakedQuadUv.u(q, 3) - u0, dvb = BakedQuadUv.v(q, 3) - v0;
					float su = sp.getU1() - sp.getU0(), sv = sp.getV1() - sp.getV0();
					if (Math.abs(su) < 1e-6f || Math.abs(sv) < 1e-6f) continue;
					for (int j = 0; j < 8; j++) {
						for (int i = 0; i < 8; i++) {
							float fa = (i + 0.5f) / 8f, fb = (j + 0.5f) / 8f;
							float u = u0 + fa * dua + fb * dub, v = v0 + fa * dva + fb * dvb;
							int tx = Math.clamp((int) Math.floor((u - sp.getU0()) / su * w), 0, w - 1);
							int ty = Math.clamp((int) Math.floor((v - sp.getV0()) / sv * h), 0, h - 1);
							if ((img.getPixel(tx, ty) >>> 24) < 128) continue;
							pt.set(p0).fma(fa, ea).fma(fb, eb);
							pool.add(new Bit(bp.getX() + pt.x, bp.getY() + pt.y, bp.getZ() + pt.z,
									sp, tx * Vox.N / Math.max(1, w), ty * Vox.N / Math.max(1, h), tint));
						}
					}
				}
			}
		}
		if (pool.isEmpty()) return;
		for (int k = 0; k < limit; k++) out.add(pool.get(RNG.nextInt(pool.size())));
	}

	private static List<BitSet> components(BitSet s, BitSet reached, ArrayDeque<Integer> queue) {
		flood(s, reached, queue);
		List<BitSet> parts = new ArrayList<>();
		for (int i = s.nextSetBit(0); i >= 0; i = s.nextSetBit(i + 1)) {
			if (reached.get(i)) continue;
			BitSet part = new BitSet(Vox.ALL);
			part.set(i);
			queue.add(i);
			flood(s, part, queue);
			reached.or(part);
			parts.add(part);
		}
		return parts;
	}

	private static void flood(BitSet s, BitSet reached, ArrayDeque<Integer> queue) {
		while (!queue.isEmpty()) {
			int i = queue.poll();
			int x = Vox.x(i), y = Vox.y(i), z = Vox.z(i);
			int[][] nb = {{x + 1, y, z}, {x - 1, y, z}, {x, y + 1, z}, {x, y - 1, z}, {x, y, z + 1}, {x, y, z - 1}};
			for (int[] n : nb) {
				if (!Vox.has(s, n[0], n[1], n[2])) continue;
				int j = Vox.idx(n[0], n[1], n[2]);
				if (reached.get(j)) continue;
				reached.set(j);
				queue.add(j);
			}
		}
	}

	private record FragHit(Fragment f, double t, int voxel) {}

	private static FragHit ray(Fragment f, Vec3 eye, Vec3 dir, double maxT) {
		Matrix3d Rt = new Matrix3d().set(f.q).transpose();
		Vector3d o = Rt.transform(new Vector3d(eye.x - f.pos.x, eye.y - f.pos.y, eye.z - f.pos.z)).mul(Vox.N).add(f.cx, f.cy, f.cz);
		Vector3d d = Rt.transform(new Vector3d(dir.x, dir.y, dir.z)).mul(Vox.N);
		FragHit best = null;
		for (int ci = 0; ci < f.cells.size(); ci++) {
			Fragment.Cell c = f.cells.get(ci);
			double[] oo = {o.x - c.ox() * Vox.N, o.y - c.oy() * Vox.N, o.z - c.oz() * Vox.N};
			double[] r = ddaCell(c.vox(), oo, new double[]{d.x, d.y, d.z}, best != null ? best.t : maxT);
			if (r != null) best = new FragHit(f, r[0], ci << 12 | (int) r[1]);
		}
		return best;
	}

	private static double[] ddaCell(BitSet vox, double[] oo, double[] dd, double maxT) {
		double t0 = 0, t1 = maxT;
		for (int a = 0; a < 3; a++) {
			if (Math.abs(dd[a]) < 1e-12) {
				if (oo[a] < 0 || oo[a] > Vox.N) return null;
				continue;
			}
			double ta = (0 - oo[a]) / dd[a], tb = (Vox.N - oo[a]) / dd[a];
			t0 = Math.max(t0, Math.min(ta, tb));
			t1 = Math.min(t1, Math.max(ta, tb));
		}
		if (t0 > t1) return null;
		double[] p = {oo[0] + dd[0] * (t0 + 1e-6), oo[1] + dd[1] * (t0 + 1e-6), oo[2] + dd[2] * (t0 + 1e-6)};
		int[] c = new int[3], step = new int[3];
		double[] tMax = new double[3], tDelta = new double[3];
		for (int a = 0; a < 3; a++) {
			c[a] = Math.clamp((int) Math.floor(p[a]), 0, Vox.N - 1);
			step[a] = dd[a] > 0 ? 1 : -1;
			if (Math.abs(dd[a]) < 1e-12) {
				tMax[a] = tDelta[a] = Double.MAX_VALUE;
			} else {
				double next = dd[a] > 0 ? c[a] + 1 : c[a];
				tMax[a] = t0 + (next - p[a]) / dd[a];
				tDelta[a] = Math.abs(1 / dd[a]);
			}
		}
		double t = t0;
		while (t <= t1) {
			if (c[0] < 0 || c[1] < 0 || c[2] < 0 || c[0] >= Vox.N || c[1] >= Vox.N || c[2] >= Vox.N) return null;
			int i = Vox.idx(c[0], c[1], c[2]);
			if (vox.get(i)) return new double[]{t, i};
			int a = tMax[0] < tMax[1] ? (tMax[0] < tMax[2] ? 0 : 2) : (tMax[1] < tMax[2] ? 1 : 2);
			t = tMax[a];
			tMax[a] += tDelta[a];
			c[a] += step[a];
		}
		return null;
	}

	private static int[] bodyCoord(Fragment f, int gi) {
		Fragment.Cell c = f.cell(gi);
		int i = gi & 0xFFF;
		return new int[]{c.ox() * Vox.N + Vox.x(i), c.oy() * Vox.N + Vox.y(i), c.oz() * Vox.N + Vox.z(i)};
	}

	private static void smash(Minecraft mc, FragHit h, Vec3 look) {
		Fragment f = h.f;
		ClientLevel level = mc.level;
		Matrix3d R = new Matrix3d().set(f.q);
		Vector3d hitP = f.voxelWorld(h.voxel, R, new Vector3d());
		int[] hc = bodyCoord(f, h.voxel);
		Direction lookFace = Direction.getApproximateNearest(-look.x, -look.y, -look.z);
		Fragment.Cell hcCell = f.cell(h.voxel);
		List<Bit> bits = new ArrayList<>();
		Vector3d tmp = new Vector3d();
		List<List<Fragment.Cell>> newBodies = new ArrayList<>();

		if (f.count <= 14) {
			for (int ci = 0; ci < f.cells.size(); ci++) {
				Fragment.Cell c = f.cells.get(ci);
				for (int i = c.vox().nextSetBit(0); i >= 0; i = c.vox().nextSetBit(i + 1)) {
					f.voxelWorld(ci << 12 | i, R, tmp);
					bits.add(fragBit(tmp, c, i, lookFace));
				}
			}
		} else if (f.count <= 95 && f.cells.size() == 1) {
			Fragment.Cell c = f.cells.get(0);
			for (int i = c.vox().nextSetBit(0); i >= 0; i = c.vox().nextSetBit(i + 1)) {
				f.voxelWorld(i, R, tmp);
				bits.add(fragBit(tmp, c, i, lookFace));
			}
			List<BitSet> sub = cleavePlanes(c.vox(), f.count > 50 ? 3 : 2);
			for (BitSet bs : sub) {
				if (bs.cardinality() >= 10) {
					newBodies.add(List.of(new Fragment.Cell(c.ox(), c.oy(), c.oz(), c.block(), c.skin(), c.colors(), bs, c.exposed())));
				}
			}
		} else {
			double radius = SMASH * (0.85 + RNG.nextDouble() * 0.3);
			List<BitSet> left = new ArrayList<>();
			for (int ci = 0; ci < f.cells.size(); ci++) {
				Fragment.Cell c = f.cells.get(ci);
				BitSet s = (BitSet) c.vox().clone();
				BitSet rem = new BitSet(Vox.ALL);
				for (int i = s.nextSetBit(0); i >= 0; i = s.nextSetBit(i + 1)) {
					int bx = c.ox() * Vox.N + Vox.x(i), by = c.oy() * Vox.N + Vox.y(i), bz = c.oz() * Vox.N + Vox.z(i);
					double dx = bx - hc[0], dy = by - hc[1], dz = bz - hc[2];
					if (Math.sqrt(dx * dx + dy * dy + dz * dz) > radius + noise(bx, by, bz, 2.5) * 1.4) continue;
					s.clear(i);
					rem.set(i);
					f.voxelWorld(ci << 12 | i, R, tmp);
					bits.add(fragBit(tmp, c, i, lookFace));
				}
				left.add(s);
				BitSet core = erodeFromWall(rem, s);
				if (core.cardinality() >= 22) {
					for (BitSet cl : cleavePlanes(core, 2)) {
						if (cl.cardinality() >= 12) {
							newBodies.add(List.of(new Fragment.Cell(c.ox(), c.oy(), c.oz(), c.block(), c.skin(), c.colors(), cl, c.exposed())));
						}
					}
				}
			}
			newBodies.addAll(split(f, left));
		}

		Physics.remove(f);
		List<Fragment> preExisting = new ArrayList<>(Physics.all);
		double speed = Math.clamp(4.8 * Math.pow(0.03 / f.mass, 0.30), 1.8, 7.5);
		for (List<Fragment.Cell> cells : newBodies) {
			int n = 0;
			for (Fragment.Cell c : cells) n += c.vox().cardinality();
			if (n < 8) {
				for (Fragment.Cell c : cells) for (int i = c.vox().nextSetBit(0); i >= 0; i = c.vox().nextSetBit(i + 1)) {
					Vector3d p = new Vector3d((c.ox() * Vox.N + Vox.x(i) + 0.5 - f.cx) / Vox.N, (c.oy() * Vox.N + Vox.y(i) + 0.5 - f.cy) / Vox.N, (c.oz() * Vox.N + Vox.z(i) + 0.5 - f.cz) / Vox.N);
					R.transform(p).add(f.pos);
					bits.add(fragBit(p, c, i, lookFace));
				}
				continue;
			}
			Fragment b = new Fragment(level, cells);
			Vector3d off = new Vector3d((b.cx - f.cx) / Vox.N, (b.cy - f.cy) / Vox.N, (b.cz - f.cz) / Vox.N);
			R.transform(off);
			b.pos.set(f.pos).add(off);
			b.q.set(f.q);
			b.v.set(f.w.cross(off, new Vector3d())).add(f.v);
			b.w.set(f.w);
			spawn(b);
			double sp = Math.clamp(4.8 * Math.pow(0.03 / b.mass, 0.30), 1.8, 7.5);
			Vector3d spread = new Vector3d(b.pos).sub(hitP);
			if (spread.lengthSquared() > 1e-6) spread.normalize(0.24);
			Vector3d dir = new Vector3d(look.x, look.y + 0.16, look.z).add(spread).normalize();
			Physics.push(b, hitP, dir.mul(b.mass * Math.min(sp, speed * 1.3)));
			b.w.add(RNG.nextGaussian() * 2.5, RNG.nextGaussian() * 2.5, RNG.nextGaussian() * 2.5);
		}

		for (Fragment other : preExisting) {
			if (other.removed) continue;
			double d = other.pos.distance(hitP) - other.radius;
			if (d > 1.15) continue;
			double sp = 2.8 * (1 - Math.max(0, d) / 1.15) * Math.clamp(Math.pow(0.04 / other.mass, 0.3), 0.3, 1.3);
			Vector3d dir = new Vector3d(other.pos).sub(hitP);
			if (dir.lengthSquared() > 1e-6) dir.normalize();
			dir.mul(0.5).add(look.x * 0.7, look.y * 0.3 + 0.15, look.z * 0.7).normalize();
			Physics.push(other, hitP, dir.mul(sp * other.mass));
		}
		Rubble.blast(hitP.x, hitP.y, hitP.z, 1.1, look.x, Math.max(0.15, look.y + 0.2), look.z, 2.8);

		Vec3 hitVec = new Vec3(hitP.x, hitP.y, hitP.z);
		dust(level, hitVec, lookFace, look, hcCell.skin().sprite()[lookFace.ordinal()], tintRgb(hcCell.skin().average()[lookFace.ordinal()], hcCell.colors()[lookFace.ordinal()]), SMASH / Vox.N, bits.size());
		spawnRubble(level, bits, hitVec, lookFace, look, true, Math.min(20, Math.max(8, bits.size() / 6)));
		sound(level, hcCell.block(), hitVec, false);
	}

	static void onImpact(Minecraft mc, Fragment f, Vector3d hitP, double speed) {
		ClientLevel level = mc.level;
		if (level == null || f.removed) return;
		Matrix3d R = new Matrix3d().set(f.q);
		int bestGi = f.closestVoxel(hitP, R);
		Vector3d tmp = new Vector3d();
		Fragment.Cell hcCell = f.cell(bestGi);
		Vec3 hitVec = new Vec3(hitP.x, hitP.y, hitP.z);

		List<Bit> bits = new ArrayList<>();
		int[] hc = bodyCoord(f, bestGi);
		boolean bigCrack = f.count >= 450 && speed > 5.2;
		double crackRadius = bigCrack ? Math.min(4.2, 2.2 + (speed - 5.0) * 0.45) : 0;

		if (bigCrack) {
			List<BitSet> left = new ArrayList<>();
			List<List<Fragment.Cell>> cracked = new ArrayList<>();
			for (int ci = 0; ci < f.cells.size(); ci++) {
				Fragment.Cell c = f.cells.get(ci);
				BitSet s = (BitSet) c.vox().clone();
				BitSet rem = new BitSet(Vox.ALL);
				for (int i = s.nextSetBit(0); i >= 0; i = s.nextSetBit(i + 1)) {
					int bx = c.ox() * Vox.N + Vox.x(i), by = c.oy() * Vox.N + Vox.y(i), bz = c.oz() * Vox.N + Vox.z(i);
					double dx = bx - hc[0], dy = by - hc[1], dz = bz - hc[2];
					if (Math.sqrt(dx * dx + dy * dy + dz * dz) > crackRadius + noise(bx, by, bz, 2.5)) continue;
					s.clear(i);
					rem.set(i);
					f.voxelWorld(ci << 12 | i, R, tmp);
					bits.add(fragBit(tmp, c, i, Direction.UP));
				}
				left.add(s);
				BitSet core = erodeFromWall(rem, s);
				if (core.cardinality() >= 20) {
					for (BitSet cl : cleavePlanes(core, 2)) {
						if (cl.cardinality() >= 12) {
							cracked.add(List.of(new Fragment.Cell(c.ox(), c.oy(), c.oz(), c.block(), c.skin(), c.colors(), cl, c.exposed())));
						}
					}
				}
			}
			if (!bits.isEmpty()) {
				cracked.addAll(split(f, left));
				Physics.remove(f);
				for (List<Fragment.Cell> cells : cracked) {
					int n = 0;
					for (Fragment.Cell c : cells) n += c.vox().cardinality();
					if (n < 6) continue;
					Fragment b = new Fragment(level, cells);
					Vector3d off = new Vector3d((b.cx - f.cx) / Vox.N, (b.cy - f.cy) / Vox.N, (b.cz - f.cz) / Vox.N);
					R.transform(off);
					b.pos.set(f.pos).add(off);
					b.q.set(f.q);
					b.v.set(f.w.cross(off, new Vector3d())).add(f.v);
					b.w.set(f.w);
					b.impactCooldown = 14;
					if (b.count < 160) {
						Vector3d out = new Vector3d(b.pos).sub(hitP);
						if (out.lengthSquared() > 1e-6) out.normalize();
						b.v.add(out.x * 1.8 + RNG.nextGaussian() * 0.5, 1.0 + RNG.nextDouble() * 1.5, out.z * 1.8 + RNG.nextGaussian() * 0.5);
						b.w.add(RNG.nextGaussian() * 5.0, RNG.nextGaussian() * 5.0, RNG.nextGaussian() * 5.0);
					}
					spawn(b);
				}
			}
		} else {
			Fragment.Cell c = hcCell;
			for (int i = c.vox().nextSetBit(0); i >= 0 && bits.size() < 16; i = c.vox().nextSetBit(i + 1)) {
				if (RNG.nextInt(Math.max(1, c.vox().cardinality() / 16)) != 0) continue;
				f.voxelWorld((bestGi & ~0xFFF) | i, R, tmp);
				if (tmp.distanceSquared(hitP) > 0.85 * 0.85) continue;
				bits.add(fragBit(tmp, c, i, Direction.UP));
			}
		}

		int rubbleCount = Math.clamp((int) (speed * 2.8), 8, 22);
		if (!bits.isEmpty()) {
			spawnRubble(level, bits, hitVec, Direction.UP, new Vec3(0, -1, 0), false, rubbleCount);
		}
		dust(level, hitVec, Direction.UP, new Vec3(0, -1, 0), hcCell.skin().sprite()[Direction.UP.ordinal()], tintRgb(hcCell.skin().average()[Direction.UP.ordinal()], hcCell.colors()[Direction.UP.ordinal()]), 0.35, 180);
		sound(level, hcCell.block(), hitVec, speed > 6.0);
	}

	private static Bit fragBit(Vector3d worldPos, Fragment.Cell c, int voxelIdx, Direction face) {
		float[] uv = new float[2];
		Vox.texUv(face, (Vox.x(voxelIdx) + 0.5f) / Vox.N, (Vox.y(voxelIdx) + 0.5f) / Vox.N, (Vox.z(voxelIdx) + 0.5f) / Vox.N, uv, 0);
		return new Bit(worldPos.x, worldPos.y, worldPos.z, c.skin().sprite()[face.ordinal()],
				Math.min(15, (int) (uv[0] * Vox.N)), Math.min(15, (int) (uv[1] * Vox.N)), c.colors()[face.ordinal()]);
	}

	private static List<List<Fragment.Cell>> split(Fragment f, List<BitSet> left) {
		Long2IntOpenHashMap cellAt = new Long2IntOpenHashMap();
		cellAt.defaultReturnValue(-1);
		for (int ci = 0; ci < f.cells.size(); ci++) {
			Fragment.Cell c = f.cells.get(ci);
			cellAt.put(BlockPos.asLong(c.ox(), c.oy(), c.oz()), ci);
		}
		List<BitSet> reached = new ArrayList<>();
		for (int ci = 0; ci < f.cells.size(); ci++) reached.add(new BitSet(Vox.ALL));
		List<List<Fragment.Cell>> out = new ArrayList<>();
		ArrayDeque<int[]> queue = new ArrayDeque<>();
		for (int ci = 0; ci < f.cells.size(); ci++) {
			BitSet s = left.get(ci);
			for (int i = s.nextSetBit(0); i >= 0; i = s.nextSetBit(i + 1)) {
				if (reached.get(ci).get(i)) continue;
				Map<Integer, BitSet> part = new HashMap<>();
				reached.get(ci).set(i);
				queue.add(new int[]{ci, i});
				while (!queue.isEmpty()) {
					int[] e = queue.poll();
					part.computeIfAbsent(e[0], k -> new BitSet(Vox.ALL)).set(e[1]);
					Fragment.Cell c = f.cells.get(e[0]);
					int x = c.ox() * Vox.N + Vox.x(e[1]), y = c.oy() * Vox.N + Vox.y(e[1]), z = c.oz() * Vox.N + Vox.z(e[1]);
					int[][] nb = {{x + 1, y, z}, {x - 1, y, z}, {x, y + 1, z}, {x, y - 1, z}, {x, y, z + 1}, {x, y, z - 1}};
					for (int[] n : nb) {
						int nc = cellAt.get(BlockPos.asLong(Math.floorDiv(n[0], Vox.N), Math.floorDiv(n[1], Vox.N), Math.floorDiv(n[2], Vox.N)));
						if (nc < 0) continue;
						int j = Vox.idx(Math.floorMod(n[0], Vox.N), Math.floorMod(n[1], Vox.N), Math.floorMod(n[2], Vox.N));
						if (!left.get(nc).get(j) || reached.get(nc).get(j)) continue;
						reached.get(nc).set(j);
						queue.add(new int[]{nc, j});
					}
				}
				List<Fragment.Cell> cells = new ArrayList<>();
				for (var en : part.entrySet()) {
					Fragment.Cell c = f.cells.get(en.getKey());
					cells.add(new Fragment.Cell(c.ox(), c.oy(), c.oz(), c.block(), c.skin(), c.colors(), en.getValue(), c.exposed()));
				}
				out.add(cells);
			}
		}
		return out;
	}

	private static void spawn(Fragment f) {
		Rubble.ensureHost(f.level);
		if (Physics.all.size() >= MAX_FRAGMENTS) {
			Fragment oldest = null;
			for (Fragment o : Physics.all) if (o.asleep && (oldest == null || o.born < oldest.born)) oldest = o;
			if (oldest == null) oldest = Physics.all.get(0);
			Physics.remove(oldest);
		}
		Physics.add(f);
	}

	private static void dust(ClientLevel level, Vec3 at, Direction face, Vec3 look, TextureAtlasSprite sprite, int rgb, double holeRadius, int voxels) {
		int grains = Math.clamp(24 + voxels / 32, 24, 44);
		for (int k = 0; k < grains; k++) {
			Vector3d r = new Vector3d(RNG.nextGaussian(), RNG.nextGaussian(), RNG.nextGaussian()).mul(holeRadius * 0.48);
			double out = 0.022 + RNG.nextDouble() * 0.048;
			double vx = face.getStepX() * out - look.x * 0.008 + RNG.nextGaussian() * 0.026;
			double vy = face.getStepY() * out - look.y * 0.008 + RNG.nextGaussian() * 0.022 + 0.006;
			double vz = face.getStepZ() * out - look.z * 0.008 + RNG.nextGaussian() * 0.026;
			float sizeVox = 0.20f + RNG.nextFloat() * 0.20f;
			int life = 11 + RNG.nextInt(11);
			Rubble.spawnGrain(level,
				at.x + r.x + face.getStepX() * 0.04,
				at.y + r.y + face.getStepY() * 0.04,
				at.z + r.z + face.getStepZ() * 0.04,
				vx, vy, vz, sizeVox, sprite, RNG.nextInt(16), RNG.nextInt(16), rgb, life);
		}
	}

	private static void spawnRubble(ClientLevel level, List<Bit> bits, Vec3 center, Direction face, Vec3 look, boolean piercedThrough, int count) {
		if (bits.isEmpty() || count <= 0) return;
		for (int k = 0; k < count; k++) {
			Bit b = bits.get(RNG.nextInt(bits.size()));
			double dx = b.x - center.x, dy = b.y - center.y, dz = b.z - center.z;
			double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
			if (len > 1e-4) { dx /= len; dy /= len; dz /= len; }
			else { dx = face.getStepX(); dy = face.getStepY(); dz = face.getStepZ(); }

			double vx, vy, vz;
			if (face == Direction.UP) {
				double spd = 0.9 + RNG.nextDouble() * 1.3;
				vx = dx * spd + RNG.nextGaussian() * 0.35;
				vy = 1.8 + RNG.nextDouble() * 1.5;
				vz = dz * spd + RNG.nextGaussian() * 0.35;
			} else if (piercedThrough && k % 3 != 0) {
				double fwd = 1.6 + RNG.nextDouble() * 1.6;
				double spread = 0.45 + RNG.nextDouble() * 0.75;
				vx = look.x * fwd + dx * spread + RNG.nextGaussian() * 0.3;
				vy = look.y * fwd + dy * spread + 0.15 + RNG.nextDouble() * 0.5;
				vz = look.z * fwd + dz * spread + RNG.nextGaussian() * 0.3;
			} else {
				double out = 0.8 + RNG.nextDouble() * 1.2;
				double spread = 0.45 + RNG.nextDouble() * 0.75;
				vx = face.getStepX() * out + dx * spread + RNG.nextGaussian() * 0.3;
				vy = face.getStepY() * out + dy * spread + 0.1 + RNG.nextDouble() * 0.55;
				vz = face.getStepZ() * out + dz * spread + RNG.nextGaussian() * 0.3;
			}

			float s = 0.85f + RNG.nextFloat() * 0.40f;
			float sx = s, sy = s, sz = s;
			if (RNG.nextInt(3) == 0) sx *= 1.35f;
			Rubble.spawn(level,
				b.x + (piercedThrough ? look.x * 0.025 : face.getStepX() * 0.02),
				b.y + (piercedThrough ? look.y * 0.025 : face.getStepY() * 0.02),
				b.z + (piercedThrough ? look.z * 0.025 : face.getStepZ() * 0.02),
				vx, vy, vz, sx, sy, sz, b.sprite, b.tx, b.ty, b.tint);
		}
	}

	private static void sound(ClientLevel level, BlockState st, Vec3 at, boolean big) {
		var type = st.getSoundType();
		level.playLocalSound(at.x, at.y, at.z, type.getBreakSound(), SoundSource.BLOCKS, type.getVolume() + 0.35f, type.getPitch() * (0.72f + RNG.nextFloat() * 0.22f), false);
		level.playLocalSound(at.x, at.y, at.z, type.getHitSound(), SoundSource.BLOCKS, type.getVolume() + 0.45f, type.getPitch() * 0.62f, false);
		level.playLocalSound(at.x, at.y, at.z, SoundEvents.HEAVY_CORE_HIT, SoundSource.BLOCKS, 0.38f, 0.72f + RNG.nextFloat() * 0.16f, false);
		if (big) {
			level.playLocalSound(at.x, at.y, at.z, type.getFallSound(), SoundSource.BLOCKS, 1.15f, type.getPitch() * 0.52f, false);
			level.playLocalSound(at.x, at.y, at.z, SoundEvents.MACE_SMASH_AIR, SoundSource.BLOCKS, 0.22f, 0.85f + RNG.nextFloat() * 0.18f, false);
		}
	}

	private static void setBlock(Minecraft mc, BlockPos bp, BlockState to) {
		IntegratedServer srv = mc.getSingleplayerServer();
		if (srv == null || mc.level == null) return;

		mc.level.setBlock(bp, to, 11);
		ResourceKey<Level> dim = mc.level.dimension();
		srv.execute(() -> {
			ServerLevel sl = srv.getLevel(dim);
			if (sl != null) sl.setBlock(bp, to, 3);
		});
	}

	private static double noise(int x, int y, int z, double scale) {
		double fx = x / scale, fy = y / scale, fz = z / scale;
		int x0 = (int) Math.floor(fx), y0 = (int) Math.floor(fy), z0 = (int) Math.floor(fz);
		double tx = fx - x0, ty = fy - y0, tz = fz - z0;
		double v = 0;
		for (int dx = 0; dx < 2; dx++) for (int dy = 0; dy < 2; dy++) for (int dz = 0; dz < 2; dz++) {
			double w = (dx == 0 ? 1 - tx : tx) * (dy == 0 ? 1 - ty : ty) * (dz == 0 ? 1 - tz : tz);
			v += w * hash(x0 + dx, y0 + dy, z0 + dz);
		}
		return v;
	}

	private static double hash(int x, int y, int z) {
		long h = x * 0x9E3779B97F4A7C15L ^ y * 0xC2B2AE3D27D4EB4FL ^ z * 0x165667B19E3779F9L;
		h ^= h >>> 29;
		h *= 0xBF58476D1CE4E5B9L;
		h ^= h >>> 32;
		return (h & 0xFFFFFF) / (double) 0x7FFFFF - 1;
	}
}

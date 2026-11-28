package dev.extrude;

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

final class Lod {
	private static final double STEP = 6;
	private static final double LEAD_SECONDS = 0.8, MAX_LEAD = 4;
	private static final double URGENT_RATE = 80, LAZY_RATE = 20;
	private static final int MAX_PER_FRAME = 1;
	private static double urgentTokens, lazyTokens;
	private static long lastFrame;

	private record Anchor(int x, int y, int z) {}

	private static volatile Anchor anchor;
	private static int lastRadius = -1;
	private static net.minecraft.world.phys.Vec3 lastPos;
	private static final LongLinkedOpenHashSet urgent = new LongLinkedOpenHashSet(), lazy = new LongLinkedOpenHashSet();

	static float fadeWidth() {
		return Math.min(3f, Config.radius / 3f);
	}

	static float fade(BlockPos pos) {
		int r = Config.radius;
		if (r <= 0) return 1;
		Anchor a = anchor;
		if (a == null) return 0;
		return fade(pos.getX() - a.x, pos.getY() - a.y, pos.getZ() - a.z, r);
	}

	private static float fade(double dx, double dy, double dz, int r) {
		double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
		float f = (float) Math.min(1, (r - d) / fadeWidth());
		return f < 0.2f ? 0 : f;
	}

	static void tick(Minecraft mc) {
		if (mc.player == null || mc.levelRenderer == null) {
			anchor = null;
			lastPos = null;
			urgent.clear();
			lazy.clear();
			return;
		}
		int r = Config.radius;
		if (r != lastRadius) {
			Anchor a = anchor;
			if (a != null && lastRadius > 0) enqueue(null, a, Math.max(lastRadius, r));
			lastRadius = r;
		}
		if (r > 0) {
			net.minecraft.world.phys.Vec3 pos = mc.player.position();
			net.minecraft.world.phys.Vec3 d = lastPos == null ? net.minecraft.world.phys.Vec3.ZERO : pos.subtract(lastPos);
			lastPos = pos;
			if (d.lengthSqr() > 16) d = net.minecraft.world.phys.Vec3.ZERO;
			net.minecraft.world.phys.Vec3 v = d.scale(20 * LEAD_SECONDS);
			if (v.lengthSqr() > MAX_LEAD * MAX_LEAD) v = v.normalize().scale(MAX_LEAD);
			BlockPos p = BlockPos.containing(pos.add(v));
			Anchor old = anchor;
			if (old == null || p.distToCenterSqr(old.x + 0.5, old.y + 0.5, old.z + 0.5) >= STEP * STEP) {
				Anchor now = new Anchor(p.getX(), p.getY(), p.getZ());
				anchor = now;
				enqueue(old, now, r);
			}
		}
	}

	private static void enqueue(Anchor old, Anchor now, int r) {
		int x0 = now.x - r, x1 = now.x + r, y0 = now.y - r, y1 = now.y + r, z0 = now.z - r, z1 = now.z + r;
		if (old != null) {
			x0 = Math.min(x0, old.x - r); x1 = Math.max(x1, old.x + r);
			y0 = Math.min(y0, old.y - r); y1 = Math.max(y1, old.y + r);
			z0 = Math.min(z0, old.z - r); z1 = Math.max(z1, old.z + r);
		}
		for (int sx = SectionPos.blockToSectionCoord(x0); sx <= SectionPos.blockToSectionCoord(x1); sx++)
			for (int sy = SectionPos.blockToSectionCoord(y0); sy <= SectionPos.blockToSectionCoord(y1); sy++)
				for (int sz = SectionPos.blockToSectionCoord(z0); sz <= SectionPos.blockToSectionCoord(z1); sz++) {
					boolean nearNew = boxDist2(sx, sy, sz, now) <= (double) r * r;
					boolean nearOld = old != null && boxDist2(sx, sy, sz, old) <= (double) r * r;
					if (!nearNew && !nearOld) continue;
					long s = SectionPos.asLong(sx, sy, sz);
					if (old == null) {
						lazy.remove(s);
						urgent.add(s);
						continue;
					}
					int c = change(sx, sy, sz, old, now, r);
					if (c == 2) {
						lazy.remove(s);
						urgent.add(s);
					} else if (c == 1 && !urgent.contains(s)) {
						lazy.add(s);
					}
				}
	}

	private static int change(int sx, int sy, int sz, Anchor old, Anchor now, int r) {
		double fw = fadeWidth();
		double rInner = Math.max(0, r - fw);
		double rOuter = Math.max(0, r - 0.2 * fw);
		double rInner2 = rInner * rInner, rOuter2 = rOuter * rOuter;

		if (maxBoxDist2(sx, sy, sz, old) <= rInner2 && maxBoxDist2(sx, sy, sz, now) <= rInner2) return 0;

		boolean oldOut = boxDist2(sx, sy, sz, old) >= rOuter2;
		boolean nowOut = boxDist2(sx, sy, sz, now) >= rOuter2;
		if (oldOut && nowOut) return 0;
		if (oldOut) return 2;

		int result = 0;
		for (int x = sx * 16; x < sx * 16 + 16; x++) {
			double ox = x - old.x, nx = x - now.x;
			double ox2 = ox * ox, nx2 = nx * nx;
			for (int y = sy * 16; y < sy * 16 + 16; y++) {
				double oy = y - old.y, ny = y - now.y;
				double oxy2 = ox2 + oy * oy, nxy2 = nx2 + ny * ny;
				for (int z = sz * 16; z < sz * 16 + 16; z++) {
					double oz = z - old.z, nz = z - now.z;
					double do2 = oxy2 + oz * oz, dn2 = nxy2 + nz * nz;
					if (do2 <= rInner2 && dn2 <= rInner2) continue;
					if (do2 >= rOuter2 && dn2 >= rOuter2) continue;
					if (do2 >= rOuter2) return 2;
					if (dn2 >= rOuter2) { result = 1; continue; }
					float fo = (float) Math.min(1, (r - Math.sqrt(do2)) / fw);
					float fn = (float) Math.min(1, (r - Math.sqrt(dn2)) / fw);
					if (fo < 0.2f) fo = 0;
					if (fn < 0.2f) fn = 0;
					if (fo == fn) continue;
					if (fo == 0) return 2;
					result = 1;
				}
			}
		}
		return result;
	}

	private static double maxBoxDist2(int x, int y, int z, Anchor a) {
		double dx = Math.max(Math.abs(x * 16 - a.x), Math.abs(x * 16 + 15 - a.x));
		double dy = Math.max(Math.abs(y * 16 - a.y), Math.abs(y * 16 + 15 - a.y));
		double dz = Math.max(Math.abs(z * 16 - a.z), Math.abs(z * 16 + 15 - a.z));
		return dx * dx + dy * dy + dz * dz;
	}

	private static double boxDist2(int x, int y, int z, Anchor a) {
		double dx = Math.max(0, Math.max(x * 16 - a.x, a.x - (x * 16 + 15)));
		double dy = Math.max(0, Math.max(y * 16 - a.y, a.y - (y * 16 + 15)));
		double dz = Math.max(0, Math.max(z * 16 - a.z, a.z - (z * 16 + 15)));
		return dx * dx + dy * dy + dz * dz;
	}

	static void frame() {
		Minecraft mc = Minecraft.getInstance();
		long now = System.nanoTime();
		double dt = lastFrame == 0 ? 0 : Math.min(0.1, (now - lastFrame) / 1e9);
		lastFrame = now;
		if (mc.player == null || mc.levelRenderer == null) return;
		urgentTokens = urgent.isEmpty() ? 0 : Math.min(MAX_PER_FRAME, urgentTokens + dt * URGENT_RATE);
		lazyTokens = lazy.isEmpty() ? 0 : Math.min(MAX_PER_FRAME, lazyTokens + dt * (urgent.isEmpty() ? URGENT_RATE : LAZY_RATE));
		BlockPos p = mc.player.blockPosition();
		int sx = SectionPos.blockToSectionCoord(p.getX()), sy = SectionPos.blockToSectionCoord(p.getY()), sz = SectionPos.blockToSectionCoord(p.getZ());
		while (urgentTokens >= 1 && !urgent.isEmpty()) {
			urgentTokens--;
			dirty(mc, nearest(urgent, sx, sy, sz));
		}
		while (lazyTokens >= 1 && !lazy.isEmpty()) {
			lazyTokens--;
			dirty(mc, nearest(lazy, sx, sy, sz));
		}
	}

	private static long nearest(LongLinkedOpenHashSet queue, int sx, int sy, int sz) {
		long best = 0;
		int bd = Integer.MAX_VALUE;
		for (it.unimi.dsi.fastutil.longs.LongIterator it = queue.iterator(); it.hasNext(); ) {
			long s = it.nextLong();
			int d = dist(s, sx, sy, sz);
			if (d < bd) {
				bd = d;
				best = s;
			}
		}
		queue.remove(best);
		return best;
	}

	private static void dirty(Minecraft mc, long s) {
		mc.levelRenderer.setSectionDirty(SectionPos.x(s), SectionPos.y(s), SectionPos.z(s));
	}

	private static int dist(long s, int x, int y, int z) {
		int dx = SectionPos.x(s) - x, dy = SectionPos.y(s) - y, dz = SectionPos.z(s) - z;
		return dx * dx + dy * dy + dz * dz;
	}
}

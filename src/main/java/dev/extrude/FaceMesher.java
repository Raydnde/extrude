package dev.extrude;

import com.mojang.blaze3d.platform.NativeImage;
import net.fabricmc.fabric.api.renderer.v1.Renderer;
import net.fabricmc.fabric.api.renderer.v1.mesh.Mesh;
import net.fabricmc.fabric.api.renderer.v1.mesh.MutableMesh;
import net.fabricmc.fabric.api.renderer.v1.mesh.QuadEmitter;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.Direction;
import org.joml.Vector3f;
import org.joml.Vector3fc;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

final class FaceMesher {
	record Relief(Mesh mesh, int[] lv, int na, int nb, float step) {}

	private record Key(BakedQuad q, boolean invert, int edges, BakedQuad overlay) {}

	private record OverlayKey(BakedQuad overlay, BakedQuad base, boolean invert, int edges) {}

	private static final Map<Key, Optional<Relief>> CACHE = new ConcurrentHashMap<>();
	private static final Map<OverlayKey, Optional<Mesh>> OVERLAYS = new ConcurrentHashMap<>();
	private record CutKey(BakedQuad q, boolean both) {}
	private static final Map<CutKey, Optional<Mesh>> CUTOUTS = new ConcurrentHashMap<>();
	private record CornerKey(BakedQuad a, BakedQuad overlayA, int edgesA, BakedQuad b, BakedQuad overlayB, int edgesB, boolean invert) {}
	private static final Map<CornerKey, Optional<Mesh>> CORNERS = new ConcurrentHashMap<>();
	private static final AtomicLong faces = new AtomicLong(), quads = new AtomicLong();

	record Pieces(int[] id, int na, int nb, Vector3fc p0, Vector3f ea, Vector3f eb, Vector3f n) {
		int at(float x, float y, float z) {
			float px = x - p0.x(), py = y - p0.y(), pz = z - p0.z();
			float a = (px * ea.x + py * ea.y + pz * ea.z) / ea.lengthSquared(), b = (px * eb.x + py * eb.y + pz * eb.z) / eb.lengthSquared();
			return id[clamp((int) Math.floor(b * nb), nb) * na + clamp((int) Math.floor(a * na), na)];
		}
	}

	private static final Map<BakedQuad, Pieces> PIECES = new ConcurrentHashMap<>();

	static Pieces pieces(BakedQuad q) {
		Pieces p = PIECES.get(q);
		if (p == null && !CACHE.containsKey(new Key(q, false, 0, null))) {
			relief(q, false, 0, null);
			p = PIECES.get(q);
		}
		return p;
	}
	private static final float SPREAD = 0.4f;

	static void clear() {
		CACHE.clear();
		OVERLAYS.clear();
		CUTOUTS.clear();
		CORNERS.clear();
		PIECES.clear();
		PbrHeights.clear();
		faces.set(0);
		quads.set(0);
	}

	static Relief relief(BakedQuad quad, boolean invert, int edges, BakedQuad overlay) {
		Key k = new Key(quad, invert, edges, overlay);
		Optional<Relief> r = CACHE.get(k);
		return (r != null ? r : CACHE.computeIfAbsent(k, FaceMesher::build)).orElse(null);
	}

	static Mesh overlay(BakedQuad overlay, BakedQuad base, boolean invert, int edges) {
		OverlayKey k = new OverlayKey(overlay, base, invert, edges);
		Optional<Mesh> m = OVERLAYS.get(k);
		return (m != null ? m : OVERLAYS.computeIfAbsent(k, FaceMesher::buildOverlay)).orElse(null);
	}

	static Direction[] borderDirections(BakedQuad q) {
		Vector3f ea = new Vector3f(q.position1()).sub(q.position0()), eb = new Vector3f(q.position3()).sub(q.position0());
		Direction a = Direction.getApproximateNearest(ea.x, ea.y, ea.z), b = Direction.getApproximateNearest(eb.x, eb.y, eb.z);
		return new Direction[]{a.getOpposite(), a, b.getOpposite(), b};
	}

	static Mesh cutout(BakedQuad q, boolean both) {
		CutKey key = new CutKey(q, both);
		Optional<Mesh> hit = CUTOUTS.get(key);
		if (hit != null) return hit.orElse(null);
		return CUTOUTS.computeIfAbsent(key, k -> {
			try {
				return buildCutout(k.q, k.both);
			} catch (RuntimeException e) {
				Config.LOG.warn("Extrude: skipping a cut-out face of {}", k.q.sprite().contents().name(), e);
				return Optional.empty();
			}
		}).orElse(null);
	}

	static boolean twins(BakedQuad a, BakedQuad b) {
		if (a.direction() != b.direction().getOpposite() && new Vector3f(a.position1()).sub(a.position0()).cross(new Vector3f(a.position3()).sub(a.position0()))
				.dot(new Vector3f(b.position1()).sub(b.position0()).cross(new Vector3f(b.position3()).sub(b.position0()))) >= 0) return false;
		Vector3fc[] pa = {a.position0(), a.position1(), a.position2(), a.position3()}, pb = {b.position0(), b.position1(), b.position2(), b.position3()};
		for (Vector3fc x : pa) {
			boolean found = false;
			for (Vector3fc y : pb) found |= x.distance(y) < 1e-4;
			if (!found) return false;
		}
		return true;
	}

	static Mesh corner(BakedQuad a, BakedQuad overlayA, int edgesA, BakedQuad b, BakedQuad overlayB, int edgesB, boolean invert) {
		CornerKey key = new CornerKey(a, overlayA, edgesA, b, overlayB, edgesB, invert);
		Optional<Mesh> hit = CORNERS.get(key);
		if (hit != null) return hit.orElse(null);
		return CORNERS.computeIfAbsent(key, k -> {
			try {
				return buildCorner(k);
			} catch (RuntimeException e) {
				Config.LOG.warn("Extrude: skipping a corner of {}", k.a.sprite().contents().name(), e);
				return Optional.empty();
			}
		}).orElse(null);
	}

	private static Optional<Relief> build(Key k) {
		try {
			return buildUnsafe(k.q, k.invert, k.edges, k.overlay);
		} catch (RuntimeException e) {
			Config.LOG.warn("Extrude: skipping a face of {}", k.q.sprite().contents().name(), e);
			return Optional.empty();
		}
	}

	private static Optional<Mesh> buildOverlay(OverlayKey k) {
		try {
			Relief base = relief(k.base, k.invert, k.edges, k.overlay);
			return base == null ? Optional.empty() : buildOverlayUnsafe(k.overlay, k.base, base);
		} catch (RuntimeException e) {
			Config.LOG.warn("Extrude: skipping an overlay of {}", k.overlay.sprite().contents().name(), e);
			return Optional.empty();
		}
	}

	private record Frame(BakedQuad q, Vector3fc p0, Vector3f ea, Vector3f eb, Vector3f n, float u0, float v0, float dua, float dva,
			float dub, float dvb, int na, int nb, Direction face, NativeImage img, int w, int h, int framesX, int frames) {
		static Frame of(BakedQuad q) {
			return of(q, false);
		}

		static Frame of(BakedQuad q, boolean oblique) {
			TextureAtlasSprite sprite = q.sprite();
			SpriteContents contents = sprite.contents();
			NativeImage img = contents.byMipLevel == null || contents.byMipLevel.length == 0 ? null : contents.byMipLevel[0];
			if (img == null) return null;
			int w = contents.width(), h = contents.height();
			int framesX = Math.max(1, img.getWidth() / w), frames = Math.max(1, framesX * (img.getHeight() / h));

			Vector3fc p0 = q.position0();
			Vector3f ea = new Vector3f(q.position1()).sub(p0), eb = new Vector3f(q.position3()).sub(p0);
			if (new Vector3f(p0).add(ea).add(eb).distance(q.position2()) > 1e-4) return null;
			if (oblique ? Math.abs(ea.dot(eb)) > 1e-4 : !axisAligned(ea) || !axisAligned(eb)) return null;
			float u0 = BakedQuadUv.u(q, 0), v0 = BakedQuadUv.v(q, 0);
			float dua = BakedQuadUv.u(q, 1) - u0, dva = BakedQuadUv.v(q, 1) - v0;
			float dub = BakedQuadUv.u(q, 3) - u0, dvb = BakedQuadUv.v(q, 3) - v0;
			float su = sprite.getU1() - sprite.getU0(), sv = sprite.getV1() - sprite.getV0();

			float ta = (float) Math.hypot(dua / su * w, dva / sv * h), tb = (float) Math.hypot(dub / su * w, dvb / sv * h);
			int na = Math.round(ta), nb = Math.round(tb);
			if (na < 1 || nb < 1 || Math.abs(ta - na) > 0.05f || Math.abs(tb - nb) > 0.05f || na > 64 || nb > 64) return null;

			Vector3f n = new Vector3f(ea).cross(eb).normalize();
			Direction face = q.direction();
			if (!oblique && n.dot(face.getStepX(), face.getStepY(), face.getStepZ()) < 0.99f) return null;
			return new Frame(q, p0, ea, eb, n, u0, v0, dua, dva, dub, dvb, na, nb, face, img, w, h, framesX, frames);
		}

		int pixel(int i, int j, int f) {
			TextureAtlasSprite sprite = q.sprite();
			float su = sprite.getU1() - sprite.getU0(), sv = sprite.getV1() - sprite.getV0();
			float a = (i + 0.5f) / na, b = (j + 0.5f) / nb;
			float u = u0 + a * dua + b * dub, v = v0 + a * dva + b * dvb;
			int tx = clamp((int) Math.floor((u - sprite.getU0()) / su * w), w);
			int ty = clamp((int) Math.floor((v - sprite.getV0()) / sv * h), h);
			return img.getPixel((f % framesX) * w + tx, (f / framesX) * h + ty);
		}

		float[] spriteXY(int i, int j) {
			TextureAtlasSprite sprite = q.sprite();
			float a = (i + 0.5f) / na, b = (j + 0.5f) / nb;
			float u = u0 + a * dua + b * dub, v = v0 + a * dva + b * dvb;
			return new float[]{(u - sprite.getU0()) / (sprite.getU1() - sprite.getU0()), (v - sprite.getV0()) / (sprite.getV1() - sprite.getV0())};
		}

		boolean sameGeometry(Frame o) {
			return na == o.na && nb == o.nb && p0.distance(o.p0) < 1e-4 && ea.distance(o.ea) < 1e-4 && eb.distance(o.eb) < 1e-4;
		}
	}

	private static Optional<Relief> buildUnsafe(BakedQuad q, boolean invert, int edges, BakedQuad overlay) {
		Frame fr = Frame.of(q);
		if (fr == null) return Optional.empty();
		int Na = fr.na, Nb = fr.nb;
		float[] lum = new float[Na * Nb];
		float min = Float.MAX_VALUE, max = -Float.MAX_VALUE;
		for (int j = 0; j < Nb; j++) {
			for (int i = 0; i < Na; i++) {
				float sum = 0;
				for (int f = 0; f < fr.frames; f++) {
					int abgr = fr.pixel(i, j, f);
					if ((abgr >>> 24) < 250) return Optional.empty();
					sum += 0.2126f * (abgr & 0xFF) + 0.7152f * (abgr >> 8 & 0xFF) + 0.0722f * (abgr >> 16 & 0xFF);
				}
				float l = sum / (255f * fr.frames);
				lum[j * Na + i] = l;
				min = Math.min(min, l);
				max = Math.max(max, l);
			}
		}

		if (!PbrHeights.packEnabled()) return Optional.empty();
		PbrHeights.Map2 pbr = PbrHeights.get(q.sprite().contents().name());
		float[] bright = lum.clone();
		float brightMin = min, brightMax = max;
		if (pbr != null) {
			min = Float.MAX_VALUE;
			max = -Float.MAX_VALUE;
			for (int j = 0; j < Nb; j++) {
				for (int i = 0; i < Na; i++) {
					float[] st = fr.spriteXY(i, j);
					float l = pbr.at(st[0], st[1]);
					lum[j * Na + i] = l;
					min = Math.min(min, l);
					max = Math.max(max, l);
				}
			}
		}

		float[] structured = overlay == null ? structure(fr, pbr != null ? lum : null, bright, brightMin, brightMax) : null;
		if (structured != null) {
			recordPieces(fr, structured);
			System.arraycopy(structured, 0, lum, 0, lum.length);
			min = 0;
			max = 1;
		} else if (pbr != null) {
			grassBand(q, fr, lum, max);
			flatLines(fr, lum, bright, brightMin, brightMax);
			min = Float.MAX_VALUE;
			max = -Float.MAX_VALUE;
			for (float v : lum) {
				min = Math.min(min, v);
				max = Math.max(max, v);
			}
		}
		float range = max - min;

		float[] ov = overlay == null ? null : overlayHeights(overlay, fr);
		if (range < 0.006f && ov == null) return Optional.empty();
		if (range < 0.006f) range = 1;

		int levels = range < 0.03f ? Math.min(2, Config.levels) : Config.levels;
		int[] lv = new int[Na * Nb];
		int in = Config.intrude;
		for (int j = 0; j < Nb; j++) {
			for (int i = 0; i < Na; i++) {
				int k = j * Na + i;
				float t = (lum[k] - min) / range;
				if (ov != null && ov[k] >= 0) t = 0.55f + 0.45f * ov[k];
				if (invert) t = 1 - t;
				int l = Math.round(t * levels);

				boolean edge = i == 0 && (edges & 1) != 0 || i == Na - 1 && (edges & 2) != 0
						|| j == 0 && (edges & 4) != 0 || j == Nb - 1 && (edges & 8) != 0;
				if (in > 0 && !edge && t < 0.12f) l = -in;
				lv[k] = l;
			}
		}

		MutableMesh mesh = Renderer.get().mutableMesh();
		Ctx c = new Ctx(mesh.emitter(), fr, Config.step, 0);
		int count = caps(c, lv, null) + walls(c, lv, null);
		long f = faces.incrementAndGet(), t = quads.addAndGet(count);
		if (Long.bitCount(f) == 1 && f >= 64) Config.LOG.info("Extrude: {} faces meshed, {} quads each on average", f, t / f);
		return Optional.of(new Relief(mesh.immutableCopy(), lv, Na, Nb, Config.step));
	}

	private static float[] structure(Frame fr, float[] pbr, float[] bright, float bMin, float bMax) {
		int Na = fr.na, Nb = fr.nb, n = Na * Nb;
		if (Na < 8 || Nb < 8) return null;
		boolean[] cand = new boolean[n];
		float pMin = Float.MAX_VALUE, pMax = -Float.MAX_VALUE;
		if (pbr != null) for (float v : pbr) { pMin = Math.min(pMin, v); pMax = Math.max(pMax, v); }
		boolean usePbr = pbr != null && pMax - pMin > 0.01f;
		for (int k = 0; k < n; k++)
			cand[k] = usePbr ? pbr[k] < pMin + 0.5f * (pMax - pMin) : bright[k] < bMin + 0.3f * (bMax - bMin);
		boolean[] seam = new boolean[n];
		int lines = 0, candidates = 0;
		for (boolean b : cand) if (b) candidates++;
		for (int j = 0; j < Nb; j++) {
			for (int i = 0; i < Na; ) {
				if (!cand[j * Na + i]) { i++; continue; }
				int s = i;
				while (i < Na && cand[j * Na + i]) i++;
				if (i - s >= 4) for (int x = s; x < i; x++) seam[j * Na + x] = true;
				if (i - s >= Na * 3 / 4) lines++;
			}
		}
		for (int i = 0; i < Na; i++) {
			for (int j = 0; j < Nb; ) {
				if (!cand[j * Na + i]) { j++; continue; }
				int s = j;
				while (j < Nb && cand[j * Na + i]) j++;
				if (j - s >= 4) for (int y = s; y < j; y++) seam[y * Na + i] = true;
				if (j - s >= Nb * 3 / 4) lines++;
			}
		}

		if (lines < 2 || candidates >= n * 0.4f) return null;

		float[] src = usePbr ? pbr : bright;
		float base = usePbr ? 0.6f : 0.75f;
		float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
		for (int k = 0; k < n; k++) if (!seam[k]) { lo = Math.min(lo, src[k]); hi = Math.max(hi, src[k]); }
		if (lo > hi) return null;
		float[] out = new float[n];
		for (int k = 0; k < n; k++) out[k] = seam[k] ? 0 : base + (1 - base) * (hi - lo < 1e-4f ? 1 : (src[k] - lo) / (hi - lo));
		return out;
	}

	private static void flatLines(Frame fr, float[] h, float[] bright, float bMin, float bMax) {
		if (bMax - bMin < 0.01f) return;
		int Na = fr.na, Nb = fr.nb, n = Na * Nb;
		int[] sx = new int[n], sy = new int[n];
		int w = 0, hgt = 0;
		for (int j = 0; j < Nb; j++) for (int i = 0; i < Na; i++) {
			float[] st = fr.spriteXY(i, j);
			int k = j * Na + i;
			sx[k] = (int) (st[0] * Math.max(Na, Nb));
			sy[k] = (int) (st[1] * Math.max(Na, Nb));
			w = Math.max(w, sx[k] + 1);
			hgt = Math.max(hgt, sy[k] + 1);
		}
		float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
		for (float v : h) {
			lo = Math.min(lo, v);
			hi = Math.max(hi, v);
		}
		if (hi - lo < 0.006f) return;
		boolean[] flat = new boolean[n];
		for (int pass = 0; pass < 2; pass++) {
			int lines = pass == 0 ? hgt : w;
			for (int r = 0; r < lines; r++) {
				float first = Float.NaN;
				int count = 0;
				boolean uniform = true;
				for (int k = 0; k < n && uniform; k++) {
					if ((pass == 0 ? sy[k] : sx[k]) != r) continue;
					if (Float.isNaN(first)) first = h[k];
					uniform = Math.abs(h[k] - first) < 0.004f;
					count++;
				}

				if (!uniform || count < 4 || first < hi - 0.004f) continue;
				for (int k = 0; k < n; k++) if ((pass == 0 ? sy[k] : sx[k]) == r) flat[k] = true;
			}
		}
		for (int k = 0; k < n; k++) if (flat[k]) h[k] = lo + (hi - lo) * (bright[k] - bMin) / (bMax - bMin);
	}

	private static void grassBand(BakedQuad q, Frame fr, float[] h, float max) {
		String name = q.sprite().contents().name().getPath();
		if (!(name.endsWith("_side") || name.endsWith("_snow")) || q.direction().getAxis().isVertical()) return;
		int Na = fr.na, Nb = fr.nb;

		int[] row = new int[Na * Nb];
		int rows = 0;
		for (int j = 0; j < Nb; j++) for (int i = 0; i < Na; i++) {
			row[j * Na + i] = (int) (fr.spriteXY(i, j)[1] * Nb);
			rows = Math.max(rows, row[j * Na + i] + 1);
		}
		int band = 0;
		for (int r = 0; r < rows / 2; r++) {
			int at = 0, all = 0;
			for (int k = 0; k < row.length; k++) if (row[k] == r) {
				all++;
				if (h[k] >= max - 0.004f) at++;
			}
			if (all == 0 || at < all * 0.85f) break;
			band = r + 1;
		}
		if (band == 0) return;
		float lmin = 1, lmax = 0;
		float[] lum = new float[h.length];
		for (int j = 0; j < Nb; j++) for (int i = 0; i < Na; i++) {
			int k = j * Na + i;
			if (row[k] >= band) continue;
			float sum = 0;
			for (int f = 0; f < fr.frames; f++) {
				int abgr = fr.pixel(i, j, f);
				sum += 0.2126f * (abgr & 0xFF) + 0.7152f * (abgr >> 8 & 0xFF) + 0.0722f * (abgr >> 16 & 0xFF);
			}
			lum[k] = sum / (255f * fr.frames);
			lmin = Math.min(lmin, lum[k]);
			lmax = Math.max(lmax, lum[k]);
		}

		float[] sorted = new float[h.length];
		int cnt = 0;
		for (int k = 0; k < h.length; k++) if (row[k] < band) sorted[cnt++] = lum[k];
		java.util.Arrays.sort(sorted, 0, cnt);
		lmin = sorted[cnt / 10];
		lmax = sorted[Math.max(cnt / 10, cnt * 9 / 10 - 1)];
		if (lmax - lmin < 0.01f) return;
		for (int k = 0; k < h.length; k++) if (row[k] < band) lum[k] = Math.max(lmin, Math.min(lmax, lum[k]));

		float lo = Float.MAX_VALUE;
		for (float v : h) lo = Math.min(lo, v);
		float span = max - lo;
		for (int k = 0; k < h.length; k++) if (row[k] < band) h[k] = lo + span * (0.55f + 0.45f * (lum[k] - lmin) / (lmax - lmin));
	}

	private static float[] overlayHeights(BakedQuad overlay, Frame base) {
		Frame fo = Frame.of(overlay);
		if (fo == null || !fo.sameGeometry(base)) return null;
		int n = fo.na * fo.nb;
		float[] out = new float[n];
		float min = 1, max = 0;
		int opaque = 0;
		for (int j = 0; j < fo.nb; j++) {
			for (int i = 0; i < fo.na; i++) {
				int a = 0;
				float sum = 0;
				for (int f = 0; f < fo.frames; f++) {
					int abgr = fo.pixel(i, j, f);
					a = Math.max(a, abgr >>> 24);
					sum += 0.2126f * (abgr & 0xFF) + 0.7152f * (abgr >> 8 & 0xFF) + 0.0722f * (abgr >> 16 & 0xFF);
				}
				int k = j * fo.na + i;
				if (a < 128) {
					out[k] = -1;
					continue;
				}
				out[k] = sum / (255f * fo.frames);
				min = Math.min(min, out[k]);
				max = Math.max(max, out[k]);
				opaque++;
			}
		}
		if (opaque == 0 || opaque == n) return null;
		for (int k = 0; k < n; k++) if (out[k] >= 0) out[k] = max - min < 0.01f ? 0.6f : (out[k] - min) / (max - min);
		return out;
	}

	private static Optional<Mesh> buildOverlayUnsafe(BakedQuad q, BakedQuad baseQuad, Relief base) {
		Frame fo = Frame.of(q), bf = Frame.of(baseQuad);
		if (fo == null || bf == null || !fo.sameGeometry(bf)) return Optional.empty();
		Frame hybrid = new Frame(q, bf.p0, bf.ea, bf.eb, bf.n, fo.u0, fo.v0, fo.dua, fo.dva, fo.dub, fo.dvb, bf.na, bf.nb, bf.face,
				fo.img, fo.w, fo.h, fo.framesX, fo.frames);
		MutableMesh mesh = Renderer.get().mutableMesh();
		Ctx c = new Ctx(mesh.emitter(), hybrid, Config.step, 0);
		caps(c, base.lv, null);
		walls(c, base.lv, null);
		return Optional.of(mesh.immutableCopy());
	}

	private static Optional<Mesh> buildCutout(BakedQuad q, boolean both) {
		Frame fr = Frame.of(q, true);
		if (fr == null) return Optional.empty();
		int Na = fr.na, Nb = fr.nb;
		int n = Na * Nb;
		int[] lv = new int[n];
		float[] lum = new float[n];
		boolean[] tinted = new boolean[n];
		int opaque = 0;
		boolean anyTinted = false;
		float min = Float.MAX_VALUE, max = -Float.MAX_VALUE;
		for (int j = 0; j < Nb; j++) {
			for (int i = 0; i < Na; i++) {
				int a = 0;
				float sum = 0;
				for (int f = 0; f < fr.frames; f++) {
					int abgr = fr.pixel(i, j, f);
					a = Math.max(a, abgr >>> 24);
					sum += 0.2126f * (abgr & 0xFF) + 0.7152f * (abgr >> 8 & 0xFF) + 0.0722f * (abgr >> 16 & 0xFF);
				}
				int k = j * Na + i;
				if (a >= 128) {
					lv[k] = 1;
					float l = sum / (255f * fr.frames);
					lum[k] = l;
					min = Math.min(min, l);
					max = Math.max(max, l);
					opaque++;
				} else if (a > 8) {
					tinted[k] = true;
					anyTinted = true;
				}
			}
		}

		if (opaque == 0 || (!both && opaque == n)) return Optional.empty();

		boolean[] mask = new boolean[n];
		for (int k = 0; k < n; k++) mask[k] = lv[k] > 0;

		PbrHeights.Map2 pbr = PbrHeights.get(q.sprite().contents().name());
		if (pbr != null) {
			float pMin = Float.MAX_VALUE, pMax = -Float.MAX_VALUE;
			float[] pLum = new float[n];
			for (int j = 0; j < Nb; j++) {
				for (int i = 0; i < Na; i++) {
					int k = j * Na + i;
					if (!mask[k]) continue;
					float[] st = fr.spriteXY(i, j);
					float l = pbr.at(st[0], st[1]);
					pLum[k] = l;
					pMin = Math.min(pMin, l);
					pMax = Math.max(pMax, l);
				}
			}
			if (pMax - pMin >= 0.02f) {
				lum = pLum;
				min = pMin;
				max = pMax;
			}
		}

		float range = PbrHeights.packEnabled() ? max - min : 0;
		boolean axisAlignedBox = !both && axisAligned(fr.ea) && axisAligned(fr.eb);
		float step;
		if (axisAlignedBox) {
			int maxLvl = Math.max(1, Math.min(Config.levels, range < 0.04f ? 1 : Config.levels));
			if (maxLvl > 1 && range >= 0.02f) {
				for (int k = 0; k < n; k++) {
					if (!mask[k]) continue;
					float t = (lum[k] - min) / range;
					lv[k] = 1 + Math.round(t * (maxLvl - 1));
				}
			}
			step = Config.step;
		} else {
			float texel = new Vector3f(fr.ea).length() / Na;
			if (both && opaque < n && range >= 0.08f) {
				for (int k = 0; k < n; k++) {
					if (!mask[k]) continue;
					float t = (lum[k] - min) / range;
					lv[k] = t >= 0.52f ? 2 : 1;
				}
				step = 0.40f * texel;
			} else {
				step = 0.5f * texel;
			}
		}

		MutableMesh mesh = Renderer.get().mutableMesh();

		Ctx c = new Ctx(mesh.emitter(), fr, step, 0, axisAlignedBox ? SPREAD : 0.25f, !axisAlignedBox);
		caps(c, lv, mask);
		if (anyTinted) {
			int[] zero = new int[n];
			caps(c, zero, tinted, false);
			if (both) caps(c, zero, tinted, true);
		}
		if (both) {
			int[] back = new int[n];
			for (int k = 0; k < n; k++) back[k] = mask[k] ? -lv[k] : 0;
			caps(c, back, mask);
			walls(c, lv, mask, 0, true);
		} else {
			walls(c, lv, mask, 0, false);
		}
		return Optional.of(mesh.immutableCopy());
	}

	private record EdgeCell(float lo, float hi, int level, float u, float v) {}

	private static int axisOf(Vector3f v) {
		float x = Math.abs(v.x), y = Math.abs(v.y), z = Math.abs(v.z);
		return x >= y && x >= z ? 0 : (y >= z ? 1 : 2);
	}

	private static java.util.List<EdgeCell> edgeCells(Frame f, int[] lv, int ax, float coord, int ex) {
		java.util.List<EdgeCell> out = new java.util.ArrayList<>();
		for (int j = 0; j < f.nb; j++) {
			for (int i = 0; i < f.na; i++) {
				Vector3f c0 = new Vector3f(f.p0).fma((float) i / f.na, f.ea).fma((float) j / f.nb, f.eb);
				Vector3f c1 = new Vector3f(f.p0).fma((float) (i + 1) / f.na, f.ea).fma((float) (j + 1) / f.nb, f.eb);
				float lo = Math.min(c0.get(ex), c1.get(ex)), hi = Math.max(c0.get(ex), c1.get(ex));
				float near = Math.max(c0.get(ax), c1.get(ax)) - coord, far = Math.min(c0.get(ax), c1.get(ax)) - coord;
				if (Math.abs(near) > 1e-4 && Math.abs(far) > 1e-4) continue;
				if (Math.abs(near) > 1e-4 ? far < -1e-4 && near > 1e-4 : false) continue;
				float a = (i + 0.5f) / f.na, b = (j + 0.5f) / f.nb;
				out.add(new EdgeCell(lo, hi, lv == null ? 0 : lv[j * f.na + i], f.u0 + a * f.dua + b * f.dub, f.v0 + a * f.dva + b * f.dvb));
			}
		}
		return out;
	}

	private static Optional<Mesh> buildCorner(CornerKey k) {
		Relief ra = relief(k.a, k.invert, k.edgesA, k.overlayA), rb = relief(k.b, k.invert, k.edgesB, k.overlayB);
		if (ra == null || rb == null) return Optional.empty();
		Frame fa = Frame.of(k.a), fb = Frame.of(k.b);
		if (fa == null || fb == null) return Optional.empty();
		int axA = axisOf(fa.n), axB = axisOf(fb.n);
		if (axA == axB) return Optional.empty();
		int ex = 3 - axA - axB;
		float sA = Math.signum(fa.n.get(axA)), sB = Math.signum(fb.n.get(axB));
		float pA = fa.p0.get(axA), pB = fb.p0.get(axB);

		float aMax = sB > 0 ? Math.max(fa.p0.get(axB), fa.p0.get(axB) + fa.ea.get(axB) + fa.eb.get(axB)) : Math.min(fa.p0.get(axB), fa.p0.get(axB) + fa.ea.get(axB) + fa.eb.get(axB));
		float bMax = sA > 0 ? Math.max(fb.p0.get(axA), fb.p0.get(axA) + fb.ea.get(axA) + fb.eb.get(axA)) : Math.min(fb.p0.get(axA), fb.p0.get(axA) + fb.ea.get(axA) + fb.eb.get(axA));
		if (Math.abs(aMax - pB) > 1e-4 || Math.abs(bMax - pA) > 1e-4) return Optional.empty();

		java.util.List<EdgeCell> ea = edgeCells(fa, ra.lv, axB, pB, ex), eb = edgeCells(fb, rb.lv, axA, pA, ex);
		java.util.List<EdgeCell> oa = overlayEdge(k.overlayA, fa, axB, pB, ex), ob = overlayEdge(k.overlayB, fb, axA, pA, ex);
		ea.sort((x, y) -> Float.compare(x.lo, y.lo));
		MutableMesh mesh = Renderer.get().mutableMesh();
		QuadEmitter e = mesh.emitter();

		int n = ea.size();
		float[] hA = new float[n], hB = new float[n], lo = new float[n], hi = new float[n];
		EdgeCell[] cb = new EdgeCell[n];
		for (int i = 0; i < n; i++) {
			EdgeCell a = ea.get(i);
			lo[i] = a.lo;
			hi[i] = a.hi;
			for (EdgeCell b : eb) if (Math.abs(b.lo - a.lo) < 1e-4 && Math.abs(b.hi - a.hi) < 1e-4) cb[i] = b;
			if (cb[i] == null) continue;
			hA[i] = a.level * ra.step();
			hB[i] = cb[i].level * rb.step();
			if (hA[i] <= 0 || hB[i] <= 0) hA[i] = hB[i] = 0;
		}
		int count = 0;
		for (int i = 0; i < n; i++) {
			if (hA[i] <= 0) continue;
			EdgeCell a = ea.get(i), b = cb[i];

			box(e, fb.q, axA, sA, pA + sA * hA[i], axB, sB, pB, pB + sB * hB[i], ex, lo[i], hi[i], b.u, b.v, 0);
			box(e, fa.q, axB, sB, pB + sB * hB[i], axA, sA, pA, pA + sA * hA[i], ex, lo[i], hi[i], a.u, a.v, 0);

			EdgeCell o = find(oa, a.lo);
			if (o != null) box(e, k.overlayA, axB, sB, pB + sB * hB[i], axA, sA, pA, pA + sA * hA[i], ex, lo[i], hi[i], o.u, o.v, 0);
			o = find(ob, a.lo);
			if (o != null) box(e, k.overlayB, axA, sA, pA + sA * hA[i], axB, sB, pB, pB + sB * hB[i], ex, lo[i], hi[i], o.u, o.v, 0);

			for (int side = -1; side <= 1; side += 2) {
				int j = i + side;
				float nA = j >= 0 && j < n && Math.abs((side < 0 ? hi[j] : lo[j]) - (side < 0 ? lo[i] : hi[i])) < 1e-4 ? hA[j] : 0;
				float nB = j >= 0 && j < n && Math.abs((side < 0 ? hi[j] : lo[j]) - (side < 0 ? lo[i] : hi[i])) < 1e-4 ? hB[j] : 0;
				float at = side < 0 ? lo[i] : hi[i];
				if (nA < hA[i]) end(e, fb.q, axA, sA, pA, Math.max(nA, 0), hA[i], axB, sB, pB, 0, hB[i], ex, at, side, b.u, b.v);
				if (nB < hB[i]) end(e, fb.q, axA, sA, pA, 0, Math.min(nA, hA[i]), axB, sB, pB, nB, hB[i], ex, at, side, b.u, b.v);

				EdgeCell ov = find(ob, a.lo);
				BakedQuad oq = k.overlayB;
				if (ov == null) {
					ov = find(oa, a.lo);
					oq = k.overlayA;
				}
				if (ov != null) {
					float lifted = at;
					if (nA < hA[i]) end(e, oq, axA, sA, pA, Math.max(nA, 0), hA[i], axB, sB, pB, 0, hB[i], ex, lifted, side, ov.u, ov.v);
					if (nB < hB[i]) end(e, oq, axA, sA, pA, 0, Math.min(nA, hA[i]), axB, sB, pB, nB, hB[i], ex, lifted, side, ov.u, ov.v);
				}
				count += 2;
			}
			count += 2;
		}
		if (count == 0) return Optional.empty();
		return Optional.of(mesh.immutableCopy());
	}

	private static java.util.List<EdgeCell> overlayEdge(BakedQuad overlay, Frame base, int ax, float coord, int ex) {
		if (overlay == null) return null;
		Frame fo = Frame.of(overlay);
		if (fo == null || !fo.sameGeometry(base)) return null;
		java.util.List<EdgeCell> cells = edgeCells(fo, null, ax, coord, ex), out = new java.util.ArrayList<>();
		for (EdgeCell c : cells) {
			int alpha = 0;
			for (int j = 0; j < fo.nb; j++) for (int i = 0; i < fo.na; i++) {
				float a = (i + 0.5f) / fo.na, b = (j + 0.5f) / fo.nb;
				if (Math.abs(fo.u0 + a * fo.dua + b * fo.dub - c.u) < 1e-6 && Math.abs(fo.v0 + a * fo.dva + b * fo.dvb - c.v) < 1e-6)
					for (int f = 0; f < fo.frames; f++) alpha = Math.max(alpha, fo.pixel(i, j, f) >>> 24);
			}
			if (alpha >= 128) out.add(c);
		}
		return out;
	}

	private static EdgeCell find(java.util.List<EdgeCell> cells, float lo) {
		if (cells != null) for (EdgeCell c : cells) if (Math.abs(c.lo - lo) < 1e-4) return c;
		return null;
	}

	private static void box(QuadEmitter e, BakedQuad src, int ax, float s, float outer, int ox, float so, float o0, float o1, int ex, float lo, float hi, float u, float v, float lift) {
		float[][] p = new float[4][3];
		float[][] spans = {{o0, lo}, {o1, lo}, {o1, hi}, {o0, hi}};
		for (int k = 0; k < 4; k++) {
			p[k][ax] = outer + s * lift;
			p[k][ox] = spans[k][0];
			p[k][ex] = spans[k][1];
		}
		Vector3f normal = new Vector3f();
		normal.setComponent(ax, s);
		flat(e, src, p, normal, u, v);
	}

	private static void end(QuadEmitter e, BakedQuad src, int axA, float sA, float pA, float a0, float a1, int axB, float sB, float pB, float b0, float b1, int ex, float at, int side, float u, float v) {
		if (a1 - a0 <= 1e-6 || b1 - b0 <= 1e-6) return;
		float[][] p = new float[4][3];
		float[][] o = {{a0, b0}, {a1, b0}, {a1, b1}, {a0, b1}};
		for (int k = 0; k < 4; k++) {
			p[k][axA] = pA + sA * o[k][0];
			p[k][axB] = pB + sB * o[k][1];
			p[k][ex] = at;
		}
		Vector3f normal = new Vector3f();
		normal.setComponent(ex, side);
		flat(e, src, p, normal, u, v);
	}

	private static void flat(QuadEmitter e, BakedQuad src, float[][] p, Vector3f normal, float u, float v) {
		Vector3f p0 = new Vector3f(p[0][0], p[0][1], p[0][2]);
		Vector3f cross = new Vector3f(p[1][0], p[1][1], p[1][2]).sub(p0).cross(new Vector3f(p[2][0], p[2][1], p[2][2]).sub(p0));
		int[] order = cross.dot(normal) >= 0 ? new int[]{0, 1, 2, 3} : new int[]{0, 3, 2, 1};
		var sp = src.sprite();
		float du = (sp.getU1() - sp.getU0()) / sp.contents().width() * SPREAD, dv = (sp.getV1() - sp.getV0()) / sp.contents().height() * SPREAD;
		float[][] off = {{-du, -dv}, {du, -dv}, {du, dv}, {-du, dv}};
		for (int k = 0; k < 4; k++) e.pos(k, p[order[k]][0], p[order[k]][1], p[order[k]][2]).uv(k, u + off[order[k]][0], v + off[order[k]][1]).color(k, -1);
		e.nominalFace(Direction.getApproximateNearest(normal.x, normal.y, normal.z));
		e.tintIndex(src.tintIndex());
		e.diffuseShade(src.shade());
		e.emit();
	}

	private static void recordPieces(Frame fr, float[] structured) {
		int Na = fr.na, Nb = fr.nb;
		int[] id = new int[Na * Nb];
		java.util.Arrays.fill(id, -2);
		int next = 0;
		int[] stack = new int[Na * Nb];
		for (int k = 0; k < id.length; k++) {
			if (structured[k] <= 0) id[k] = -1;
			if (id[k] != -2) continue;
			int sp = 0;
			stack[sp++] = k;
			id[k] = next;
			while (sp > 0) {
				int c = stack[--sp], i = c % Na, j = c / Na;
				int[] nb = {i > 0 ? c - 1 : -1, i < Na - 1 ? c + 1 : -1, j > 0 ? c - Na : -1, j < Nb - 1 ? c + Na : -1};
				for (int m : nb) {
					if (m < 0 || id[m] != -2 || structured[m] <= 0) continue;
					id[m] = next;
					stack[sp++] = m;
				}
			}
			next++;
		}
		PIECES.put(fr.q, new Pieces(id, Na, Nb, new Vector3f(fr.p0), fr.ea, fr.eb, fr.n));
	}

	static boolean maskedRelief(BakedQuad q, boolean invert, int edges, java.util.BitSet solid, QuadEmitter e) {
		return maskedRelief(q, invert, edges, null, solid, e);
	}

	static boolean maskedRelief(BakedQuad q, boolean invert, int edges, BakedQuad overlay, java.util.BitSet solid, QuadEmitter e) {
		Relief r = relief(q, invert, edges, overlay);
		if (r == null) return false;
		Frame fr = Frame.of(q);
		if (fr == null || fr.na != r.na() || fr.nb != r.nb()) return false;
		int Na = r.na(), Nb = r.nb();
		boolean[] mask = new boolean[Na * Nb];
		boolean any = false;
		for (int j = 0; j < Nb; j++) {
			for (int i = 0; i < Na; i++) {
				Vector3f p = new Vector3f(fr.p0).fma((i + 0.5f) / Na, fr.ea).fma((j + 0.5f) / Nb, fr.eb).fma(-0.5f / Vox.N, fr.n);
				int x = clamp((int) Math.floor(p.x * Vox.N), Vox.N), y = clamp((int) Math.floor(p.y * Vox.N), Vox.N), z = clamp((int) Math.floor(p.z * Vox.N), Vox.N);
				int k = j * Na + i;
				mask[k] = solid.get(Vox.idx(x, y, z));
				any |= mask[k];
			}
		}
		if (!any) return true;
		int[] lv = maskedLevels(r.lv(), mask, Na, Nb);
		Ctx c = new Ctx(e, fr, r.step(), 0);
		caps(c, lv, mask);
		walls(c, lv, mask);
		return true;
	}

	static boolean maskedOverlay(BakedQuad overlay, BakedQuad baseQuad, boolean invert, int edges, java.util.BitSet solid, QuadEmitter e) {
		Relief r = relief(baseQuad, invert, edges, overlay);
		if (r == null) return false;
		Frame fo = Frame.of(overlay), bf = Frame.of(baseQuad);
		if (fo == null || bf == null || !fo.sameGeometry(bf) || bf.na != r.na() || bf.nb != r.nb()) return false;
		int Na = r.na(), Nb = r.nb();
		boolean[] mask = new boolean[Na * Nb];
		boolean any = false;
		for (int j = 0; j < Nb; j++) {
			for (int i = 0; i < Na; i++) {
				Vector3f p = new Vector3f(bf.p0).fma((i + 0.5f) / Na, bf.ea).fma((j + 0.5f) / Nb, bf.eb).fma(-0.5f / Vox.N, bf.n);
				int x = clamp((int) Math.floor(p.x * Vox.N), Vox.N), y = clamp((int) Math.floor(p.y * Vox.N), Vox.N), z = clamp((int) Math.floor(p.z * Vox.N), Vox.N);
				int k = j * Na + i;
				mask[k] = solid.get(Vox.idx(x, y, z));
				any |= mask[k];
			}
		}
		if (!any) return true;
		int[] lv = maskedLevels(r.lv(), mask, Na, Nb);
		Frame hybrid = new Frame(overlay, bf.p0, bf.ea, bf.eb, bf.n, fo.u0, fo.v0, fo.dua, fo.dva, fo.dub, fo.dvb, bf.na, bf.nb, bf.face,
				fo.img, fo.w, fo.h, fo.framesX, fo.frames);
		Ctx c = new Ctx(e, hybrid, Config.step, 0);
		caps(c, lv, mask);
		walls(c, lv, mask);
		return true;
	}

	private static int[] maskedLevels(int[] src, boolean[] mask, int Na, int Nb) {
		int[] lv = new int[Na * Nb];
		for (int j = 0; j < Nb; j++) {
			for (int i = 0; i < Na; i++) {
				int k = j * Na + i;
				if (!mask[k]) continue;
				int v = src[k];
				if (v < 0) {
					boolean bordersHole = (i > 0 && !mask[k - 1]) || (i + 1 < Na && !mask[k + 1])
							|| (j > 0 && !mask[k - Na]) || (j + 1 < Nb && !mask[k + Na]);
					lv[k] = bordersHole ? 0 : v;
				} else {
					lv[k] = v;
				}
			}
		}
		return lv;
	}

	private static int caps(Ctx c, int[] lv, boolean[] mask) {
		return caps(c, lv, mask, false);
	}

	private static int caps(Ctx c, int[] lv, boolean[] mask, boolean flip) {
		int Na = c.f.na, Nb = c.f.nb, count = 0;
		boolean[] done = new boolean[Na * Nb];
		if (mask != null) for (int k = 0; k < done.length; k++) done[k] = !mask[k];
		for (int j = 0; j < Nb; j++) {
			for (int i = 0; i < Na; i++) {
				if (done[j * Na + i]) continue;
				int l = lv[j * Na + i];
				int i1 = i;
				while (i1 + 1 < Na && !done[j * Na + i1 + 1] && lv[j * Na + i1 + 1] == l) i1++;
				int j1 = j;
				grow:
				while (j1 + 1 < Nb) {
					for (int x = i; x <= i1; x++) if (done[(j1 + 1) * Na + x] || lv[(j1 + 1) * Na + x] != l) break grow;
					j1++;
				}
				for (int y = j; y <= j1; y++) for (int x = i; x <= i1; x++) done[y * Na + x] = true;
				c.cap(i, i1 + 1, j, j1 + 1, l, flip);
				count++;
			}
		}
		return count;
	}

	private static int walls(Ctx c, int[] lv, boolean[] mask) {
		return walls(c, lv, mask, 0);
	}

	private static int walls(Ctx c, int[] lv, boolean[] mask, int out) {
		return walls(c, lv, mask, out, false);
	}

	private static int walls(Ctx c, int[] lv, boolean[] mask, int out, boolean mirror) {
		int Na = c.f.na, Nb = c.f.nb, count = 0;
		for (int i = 0; i <= Na; i++) {
			int j = 0;
			while (j < Nb) {
				int l0 = i > 0 ? lv[j * Na + i - 1] : out, r0 = i < Na ? lv[j * Na + i] : out;
				int col = i == 0 ? 0 : i == Na ? Na - 1 : (l0 > r0 ? i - 1 : i);
				if (l0 == r0 || mask != null && !mask[j * Na + col]) { j++; continue; }
				int s = j;
				while (j < Nb && (i > 0 ? lv[j * Na + i - 1] : out) == l0 && (i < Na ? lv[j * Na + i] : out) == r0
						&& (mask == null || mask[j * Na + col])) j++;
				int lo = Math.min(l0, r0), hi = Math.max(l0, r0);
				if (mirror && lo == 0) {
					c.wallA(i, s, j, -hi, hi, l0 > r0);
					count++;
				} else {
					c.wallA(i, s, j, lo, hi, l0 > r0);
					count++;
					if (mirror) {
						c.wallA(i, s, j, -hi, -lo, l0 > r0);
						count++;
					}
				}
			}
		}
		for (int j = 0; j <= Nb; j++) {
			int i = 0;
			while (i < Na) {
				int d0 = j > 0 ? lv[(j - 1) * Na + i] : out, u0 = j < Nb ? lv[j * Na + i] : out;
				int row = j == 0 ? 0 : j == Nb ? Nb - 1 : (d0 > u0 ? j - 1 : j);
				if (d0 == u0 || mask != null && !mask[row * Na + i]) { i++; continue; }
				int s = i;
				while (i < Na && (j > 0 ? lv[(j - 1) * Na + i] : out) == d0 && (j < Nb ? lv[j * Na + i] : out) == u0
						&& (mask == null || mask[row * Na + i])) i++;
				int lo = Math.min(d0, u0), hi = Math.max(d0, u0);
				if (mirror && lo == 0) {
					c.wallB(j, s, i, -hi, hi, d0 > u0);
					count++;
				} else {
					c.wallB(j, s, i, lo, hi, d0 > u0);
					count++;
					if (mirror) {
						c.wallB(j, s, i, -hi, -lo, d0 > u0);
						count++;
					}
				}
			}
		}
		return count;
	}

	private static boolean axisAligned(Vector3f v) {
		int nz = (Math.abs(v.x) > 1e-5 ? 1 : 0) + (Math.abs(v.y) > 1e-5 ? 1 : 0) + (Math.abs(v.z) > 1e-5 ? 1 : 0);
		return nz == 1;
	}

	private static int clamp(int x, int n) {
		return x < 0 ? 0 : (x >= n ? n - 1 : x);
	}

	private record Ctx(QuadEmitter e, Frame f, float step, float lift, float spread, boolean plant) {
		Ctx(QuadEmitter e, Frame f, float step, float lift) {
			this(e, f, step, lift, SPREAD, false);
		}

		Vector3f at(float a, float b, int level) {
			return new Vector3f(f.p0).fma(a, f.ea).fma(b, f.eb).fma(level * step, f.n);
		}

		void cap(int i0, int i1, int j0, int j1, int level, boolean flip) {
			float a0 = (float) i0 / f.na, a1 = (float) i1 / f.na, b0 = (float) j0 / f.nb, b1 = (float) j1 / f.nb;
			boolean back = flip || plant && level < 0;
			quad(new float[][]{{a0, b0, level, a0, b0}, {a1, b0, level, a1, b0}, {a1, b1, level, a1, b1}, {a0, b1, level, a0, b1}},
					back ? new Vector3f(f.n).negate() : f.n, back ? f.face.getOpposite() : f.face);
		}

		void wallA(int i, int j0, int j1, int lo, int hi, boolean leftHigher) {
			float a = (float) i / f.na, b0 = (float) j0 / f.nb, b1 = (float) j1 / f.nb;
			float tc = (leftHigher ? i - 0.5f : i + 0.5f), t0 = (tc - spread) / f.na, t1 = (tc + spread) / f.na;
			Vector3f wn = new Vector3f(f.ea).normalize().mul(leftHigher ? 1 : -1);
			quad(new float[][]{{a, b0, lo, t0, b0}, {a, b1, lo, t0, b1}, {a, b1, hi, t1, b1}, {a, b0, hi, t1, b0}}, wn, null);
		}

		void wallB(int j, int i0, int i1, int lo, int hi, boolean belowHigher) {
			float b = (float) j / f.nb, a0 = (float) i0 / f.na, a1 = (float) i1 / f.na;
			float tc = (belowHigher ? j - 0.5f : j + 0.5f), t0 = (tc - spread) / f.nb, t1 = (tc + spread) / f.nb;
			Vector3f wn = new Vector3f(f.eb).normalize().mul(belowHigher ? 1 : -1);
			quad(new float[][]{{a0, b, lo, a0, t0}, {a1, b, lo, a1, t0}, {a1, b, hi, a1, t1}, {a0, b, hi, a0, t1}}, wn, null);
		}

		private void quad(float[][] vs, Vector3f normal, Direction nominal) {
			Vector3f[] p = new Vector3f[4];
			for (int k = 0; k < 4; k++) {
				p[k] = at(vs[k][0], vs[k][1], (int) vs[k][2]);
				if (lift != 0) p[k].fma(lift, normal);
			}
			Vector3f cross = new Vector3f(p[1]).sub(p[0]).cross(new Vector3f(p[2]).sub(p[0]));
			int[] order = cross.dot(normal) >= 0 ? new int[]{0, 1, 2, 3} : new int[]{0, 3, 2, 1};
			for (int k = 0; k < 4; k++) {
				int o = order[k];
				float ta = vs[o][3], tb = vs[o][4];
				float u = f.u0 + ta * f.dua + tb * f.dub, v = f.v0 + ta * f.dva + tb * f.dvb;
				e.pos(k, p[o].x, p[o].y, p[o].z).uv(k, u, v).color(k, -1);
			}
			e.nominalFace(nominal != null ? nominal : Direction.getApproximateNearest(normal.x, normal.y, normal.z));
			e.tintIndex(f.q.tintIndex());
			if (plant) {
				e.ambientOcclusion(net.fabricmc.fabric.api.util.TriState.FALSE);
				e.diffuseShade(true);
			} else {
				e.diffuseShade(f.q.shade());
			}
			e.emit();
		}
	}
}

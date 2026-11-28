package dev.extrude;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;

import java.io.InputStream;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

final class PbrHeights {
	record Map2(float[] h, int w, int hgt) {
		float at(float x, float y) {
			int px = Math.min(w - 1, Math.max(0, (int) (x * w))), py = Math.min(hgt - 1, Math.max(0, (int) (y * hgt)));
			return h[py * w + px];
		}
	}

	private static final Map<Identifier, Optional<Map2>> CACHE = new ConcurrentHashMap<>();

	private static volatile Boolean packEnabled;

	static void clear() {
		CACHE.clear();
		packEnabled = null;
	}

	static boolean packEnabled() {
		Boolean b = packEnabled;
		if (b == null) {
			b = !Minecraft.getInstance().getResourceManager()
					.listResources("textures/block", id -> id.getPath().endsWith("_n.png")).isEmpty();
			packEnabled = b;
			Config.LOG.info("Extrude: LabPBR height maps {}", b ? "found" : "not found, relief disabled");
		}
		return b;
	}

	static Map2 get(Identifier sprite) {
		return CACHE.computeIfAbsent(sprite, PbrHeights::load).orElse(null);
	}

	private static Optional<Map2> load(Identifier sprite) {
		Identifier id = sprite.withPath(p -> "textures/" + p + "_n.png");
		Optional<Resource> res = Minecraft.getInstance().getResourceManager().getResource(id);
		if (res.isEmpty()) return Optional.empty();
		try (InputStream in = res.get().open(); NativeImage img = NativeImage.read(in)) {
			int w = img.getWidth(), h = Math.min(img.getHeight(), w);
			float[] out = new float[w * h];
			float min = 1, max = 0;
			for (int y = 0; y < h; y++) {
				for (int x = 0; x < w; x++) {
					float a = (img.getPixel(x, y) >>> 24) / 255f;
					out[y * w + x] = a;
					min = Math.min(min, a);
					max = Math.max(max, a);
				}
			}
			if (max - min < 0.01f) return Optional.empty();
			return Optional.of(new Map2(out, w, h));
		} catch (Exception e) {
			Config.LOG.warn("Extrude: could not read height map {}", id, e);
			return Optional.empty();
		}
	}
}

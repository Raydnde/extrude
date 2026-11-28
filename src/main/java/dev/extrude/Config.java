package dev.extrude;

import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

final class Config {
	static final Logger LOG = LoggerFactory.getLogger("extrude");
	static volatile int levels = 4;
	static volatile float step = 0.025f;
	static volatile int radius = 20;
	static volatile boolean plants = true;
	static volatile boolean sunkenLights = false;
	static volatile int intrude = 1;

	static void load() {
		Path p = FabricLoader.getInstance().getConfigDir().resolve("extrude.properties");
		Properties props = new Properties();
		if (Files.exists(p)) {
			try (Reader r = Files.newBufferedReader(p)) {
				props.load(r);
			} catch (IOException e) {
				LOG.warn("Could not read {}", p, e);
			}
		}
		levels = Math.max(1, Math.min(16, Integer.parseInt(props.getProperty("levels", "4").trim())));
		step = Float.parseFloat(props.getProperty("step", "0.025").trim());
		radius = Math.max(0, Integer.parseInt(props.getProperty("radius_blocks", "20").trim()));
		plants = Boolean.parseBoolean(props.getProperty("plants", "true").trim());
		sunkenLights = Boolean.parseBoolean(props.getProperty("sunken_lights", "false").trim());
		intrude = Math.max(0, Math.min(4, Integer.parseInt(props.getProperty("intrude", "1").trim())));
		{
			try (Writer w = Files.newBufferedWriter(p)) {
				w.write("""
						# Extrude settings, re-read on F3+T.
						# levels: height steps above the face (more = more variety, more triangles)
						levels=%d
						# step: height of one step in blocks (0.0625 = one texel of a 16x texture)
						step=%s
						# radius_blocks: relief only within this many blocks of the player, fading out at the edge (0 = everywhere, very heavy)
						radius_blocks=%d
						# plants: give plants, leaves and other cut-out textures item-like thickness
						plants=%s
						# sunken_lights: on light sources, sink the glowing pixels and raise the dark frame
						sunken_lights=%s
						# intrude: steps the deepest pixels (mortar, cracks) sink into the block, never at block edges (0 = off)
						intrude=%d
						""".formatted(levels, step, radius, plants, sunkenLights, intrude));
			} catch (IOException e) {
				LOG.warn("Could not write {}", p, e);
			}
		}
		LOG.info("Extrude: levels={} step={} radius_blocks={} plants={}", levels, step, radius, plants);
	}
}

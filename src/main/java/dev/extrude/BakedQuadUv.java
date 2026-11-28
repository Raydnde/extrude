package dev.extrude;

import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.model.BakedQuad;

final class BakedQuadUv {
	static float u(BakedQuad q, int i) { return UVPair.unpackU(q.packedUV(i)); }
	static float v(BakedQuad q, int i) { return UVPair.unpackV(q.packedUV(i)); }
}

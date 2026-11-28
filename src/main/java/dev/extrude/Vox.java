package dev.extrude;

import net.minecraft.core.Direction;

import java.util.BitSet;

final class Vox {
	static final int N = 16, ALL = N * N * N;

	static int idx(int x, int y, int z) {
		return x | y << 4 | z << 8;
	}

	static int x(int i) {
		return i & 15;
	}

	static int y(int i) {
		return i >> 4 & 15;
	}

	static int z(int i) {
		return i >> 8 & 15;
	}

	static boolean has(BitSet s, int x, int y, int z) {
		return x >= 0 && y >= 0 && z >= 0 && x < N && y < N && z < N && s.get(idx(x, y, z));
	}

	static BitSet full() {
		BitSet b = new BitSet(ALL);
		b.set(0, ALL);
		return b;
	}

	interface Sink {
		void quad(Direction d, float[] p, float[] uv, boolean boundary);
	}

	static void mesh(BitSet s, Sink sink) {
		boolean[] mask = new boolean[N * N];
		float[] p = new float[12], uv = new float[8];
		for (Direction d : Direction.values()) {
			int a = d.getAxis().ordinal(), b = (a + 1) % 3, c = (a + 2) % 3;
			int sgn = d.getAxisDirection().getStep();
			int[] q = new int[3];
			for (int layer = 0; layer < N; layer++) {
				boolean any = false;
				for (int j = 0; j < N; j++) for (int i = 0; i < N; i++) {
					q[a] = layer;
					q[b] = i;
					q[c] = j;
					boolean m = s.get(idx(q[0], q[1], q[2]));
					if (m) {
						q[a] = layer + sgn;
						m = !has(s, q[0], q[1], q[2]);
					}
					mask[j * N + i] = m;
					any |= m;
				}
				if (!any) continue;
				float plane = (layer + (sgn > 0 ? 1 : 0)) / (float) N;
				boolean boundary = sgn > 0 ? layer == N - 1 : layer == 0;
				for (int j = 0; j < N; j++) {
					for (int i = 0; i < N; ) {
						if (!mask[j * N + i]) {
							i++;
							continue;
						}
						int i1 = i;
						while (i1 < N && mask[j * N + i1]) i1++;
						int j1 = j + 1;
						grow:
						while (j1 < N) {
							for (int k = i; k < i1; k++) if (!mask[j1 * N + k]) break grow;
							j1++;
						}
						for (int jj = j; jj < j1; jj++) for (int k = i; k < i1; k++) mask[jj * N + k] = false;
						emit(d, a, b, c, plane, i / (float) N, i1 / (float) N, j / (float) N, j1 / (float) N, p, uv);
						sink.quad(d, p, uv, boundary);
						i = i1;
					}
				}
			}
		}
	}

	private static void emit(Direction d, int a, int b, int c, float plane, float b0, float b1, float c0, float c1, float[] p, float[] uv) {
		float[][] corners = {{b0, c0}, {b1, c0}, {b1, c1}, {b0, c1}};
		float[][] pts = new float[4][3];
		for (int k = 0; k < 4; k++) {
			pts[k][a] = plane;
			pts[k][b] = corners[k][0];
			pts[k][c] = corners[k][1];
		}

		int[] order = d.getAxisDirection().getStep() > 0 ? new int[]{0, 1, 2, 3} : new int[]{0, 3, 2, 1};
		for (int k = 0; k < 4; k++) {
			float[] v = pts[order[k]];
			p[k * 3] = v[0];
			p[k * 3 + 1] = v[1];
			p[k * 3 + 2] = v[2];
			texUv(d, v[0], v[1], v[2], uv, k);
		}
	}

	static void texUv(Direction d, float x, float y, float z, float[] uv, int k) {
		float u, v;
		switch (d) {
			case UP -> { u = x; v = z; }
			case DOWN -> { u = x; v = 1 - z; }
			case NORTH -> { u = 1 - x; v = 1 - y; }
			case SOUTH -> { u = x; v = 1 - y; }
			case WEST -> { u = z; v = 1 - y; }
			default -> { u = 1 - z; v = 1 - y; }
		}
		uv[k * 2] = u;
		uv[k * 2 + 1] = v;
	}
}

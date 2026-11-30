package com.svreg.horizon;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * The chunks this world already has on disk (single player): their real ground, read from the heightmaps the game
 * saves with every finished chunk. Places you have been to long ago, or a world made before a terrain mod was added,
 * then show what is really there instead of the world generator's guess (which follows today's terrain settings).
 * Only a few small arrays per chunk are read, never its blocks.
 */
final class SavedChunks {
	private SavedChunks() {
	}

	/**
	 * the 4 samples (8 x 8 blocks each) of saved chunk (x, z): for each, {height of the first air above the ground,
	 * water 0/1}; null if the chunk is not saved or not finished
	 */
	static int[][] read(ServerLevel level, int x, int z, int minY) throws Exception {
		Optional<CompoundTag> o = level.getChunkSource().chunkMap.read(new ChunkPos(x, z)).get(2, TimeUnit.SECONDS);
		if (o == null || o.isEmpty()) {
			return null;
		}
		CompoundTag tag = o.get();
		String status = tag.getStringOr("Status", "");
		if (!status.endsWith("full")) {
			return null; // not finished: its heightmaps are the generator's own, not the chunk's
		}
		CompoundTag hm = tag.getCompoundOrEmpty("Heightmaps");
		long[] ground = hm.getLongArray("MOTION_BLOCKING_NO_LEAVES").orElse(null);
		long[] floor = hm.getLongArray("OCEAN_FLOOR").orElse(null);
		if (ground == null || ground.length == 0) {
			return null;
		}
		// (chunks saved before 1.18 count their heights from y 0 and were never brought up to date while unvisited)
		int base = tag.getIntOr("DataVersion", 9999) < 2860 ? 0 : minY;
		int[] g = unpack(ground), f = floor != null && floor.length > 0 ? unpack(floor) : null;
		if (g == null) {
			return null;
		}
		int[][] out = new int[4][];
		int[] hs = new int[64];
		for (int j = 0; j < 2; j++) {
			for (int i = 0; i < 2; i++) {
				// the same kind of ground as a loaded chunk gives (ChunkSampler): the lower quarter of the 64 columns
				int n = 0;
				for (int lz = j * 8; lz < j * 8 + 8; lz++) {
					for (int lx = i * 8; lx < i * 8 + 8; lx++) {
						int v = g[lx + lz * 16];
						if (v > 0) {
							hs[n++] = v;
						}
					}
				}
				if (n < 32) {
					continue;
				}
				Arrays.sort(hs, 0, n);
				int h = hs[n / 4] + base; // (heightmaps hold the first free y, counted from the bottom)
				int mid = (i * 8 + 4) + (j * 8 + 4) * 16;
				boolean water = f != null && g[mid] > f[mid] && g[mid] + base <= h + 1;
				out[i + j * 2] = new int[]{h, water ? 1 : 0};
			}
		}
		return out;
	}

	/** a heightmap's 256 values; the bits per value follow from the array's length (no value spans two longs) */
	private static int[] unpack(long[] a) {
		int bits = 0;
		for (int b = 1; b <= 16; b++) {
			int per = 64 / b;
			if ((256 + per - 1) / per == a.length) {
				bits = b;
				break;
			}
		}
		if (bits == 0) {
			return null;
		}
		int per = 64 / bits;
		long mask = (1L << bits) - 1L;
		int[] v = new int[256];
		for (int k = 0; k < 256; k++) {
			v[k] = (int) ((a[k / per] >>> ((k % per) * bits)) & mask);
		}
		return v;
	}
}

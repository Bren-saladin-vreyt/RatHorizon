package com.svreg.horizon;

import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * The background thread: owns the map data (tiles of 64 x 64 samples, kept on disk per world and dimension),
 * takes in the chunk samples, asks the world generator (single player) for every sample not known yet, from the
 * player outward, and builds the texture's picture about twice a second when something changed.
 * It works in short slices with pauses, so the game never waits for it.
 */
public final class HorizonWorker {
	public record Session(String world, String dim, ServerLevel level, int minY) {
	}

	private static final int N = HorizonMap.N, HALF = N / 2, TILE = 64;
	private static final long SLICE_NS = 5_000_000L;      // work at most 5 ms ...
	private static final long PAUSE_MS = 8L;              // ... then rest 8 ms (the generator uses about a third of a core)

	private static volatile Session pending = null;
	private static volatile boolean newSession = false;
	private static volatile int centerX = 0, centerZ = 0;
	private static final ConcurrentLinkedQueue<long[]> offers = new ConcurrentLinkedQueue<>();
	private static final AtomicReference<int[]> picture = new AtomicReference<>();
	private static Thread thread;

	// owned by the worker thread
	private static final class Tile {
		final int[] v = new int[TILE * TILE];
		boolean dirty;
		long used;
	}

	private static Session session;
	private static final Map<Long, Tile> tiles = new HashMap<>();
	private static Path dir;
	private static int changes = 0, builtX = Integer.MIN_VALUE, builtZ = Integer.MIN_VALUE;
	private static long lastBuild = 0, lastSave = 0;
	// the generator's walk outward: ring r around (scanX, scanZ), step k along it. It walks three times: first only
	// every 4th sample (every 32 blocks, a sixteenth of the work, so the whole distance has its shape soon; the
	// picture fills the gaps between them), then every 2nd, then all (known samples are skipped quickly)
	private static int scanX, scanZ, ring, step, pass;
	private static final int[] STRIDE = {4, 2, 1};
	private static boolean scanDone;
	private static int reported = 0;
	private static final int[] REPORT_AT = {100, 250, 500, 1000, 2000};
	private static long genCount = 0, genStart = 0;
	private static boolean speedTold = false;
	private static boolean genError = false;
	private static volatile String genErrorText = null;
	private static volatile boolean settings = false;
	// the saved chunks (single player): read once per world, from the player outward, before the generator guesses
	private static int svX, svZ, svRing, svStep;
	private static boolean svDone;
	private static long svFound = 0, svChecked = 0;
	private static boolean svError = false;
	// the generator's check of the real terrain at sea level (land or sea), off if the world's terrain can't do it
	private static boolean densityOk = true;
	private static volatile long known = 0;

	private HorizonWorker() {
	}

	// ---------------------------------------------------------------- called from the render thread
	public static synchronized void startThread() {
		if (thread != null) {
			return;
		}
		thread = new Thread(HorizonWorker::run, "SvregHorizon worker");
		thread.setDaemon(true);
		thread.setPriority(Thread.MIN_PRIORITY);
		thread.start();
	}

	public static void begin(Session s) {
		pending = s;
		newSession = true;
	}

	public static void setCenter(int tx, int tz) {
		centerX = tx;
		centerZ = tz;
	}

	public static void offer(int tx, int tz, int cell) {
		offers.add(new long[]{tx, tz, cell});
	}

	public static void settingsChanged() {
		settings = true;
	}

	/** for /horizon: what the map is doing */
	public static String[] status() {
		Session s = session;
		if (s == null) {
			return new String[]{"peta belum aktif (masuk ke dunia dulu)"};
		}
		long secs = Math.max(1L, (System.currentTimeMillis() - genStart) / 1000L);
		String gen;
		if (s.level() == null) {
			gen = "generator: nggak jalan (bukan singleplayer, peta cuma dari chunk yang kamu datangi)";
		} else if (!HorizonConfig.generator) {
			gen = "generator: OFF (/horizon generator on)";
		} else if (genErrorText != null) {
			gen = "generator: GAGAL - " + genErrorText;
		} else {
			gen = "chunk tersimpan: " + (svDone ? "selesai" : "dibaca") + ", " + svFound + " chunk asli dari " + svChecked + " dicek" + (svError ? " (error)" : "") + " | cek terrain " + (densityOk ? "aktif" : "mati") + " | generator: " + (scanDone ? "selesai" : "jalan, tahap " + (pass + 1) + "/3") + ", sudah " + (pass > 0 || scanDone ? HorizonConfig.radius : Math.max(0, ring - 1) * 8 * STRIDE[0]) + " / " + HorizonConfig.radius + " blok, "
					+ genCount / secs + " titik/detik";
		}
		return new String[]{
				"dunia " + s.world() + " / " + s.dim() + ", pusat peta " + centerX * 8 + ", " + centerZ * 8,
				gen,
				"titik yang udah dikenal di sekitar kamu: " + known + " dari " + (long) N * N
		};
	}

	public static int[] takePicture() {
		return picture.getAndSet(null);
	}

	// ---------------------------------------------------------------- the worker thread
	private static void run() {
		while (true) {
			try {
				loop();
				Thread.sleep(PAUSE_MS);
			} catch (InterruptedException e) {
				return;
			} catch (Throwable t) {
				SvregHorizon.LOG.error("SvregHorizon: worker error", t);
				try {
					Thread.sleep(1000L);
				} catch (InterruptedException e) {
					return;
				}
			}
		}
	}

	private static void loop() {
		if (newSession) {
			newSession = false;
			saveAll();
			tiles.clear();
			session = pending;
			reported = 0;
			genCount = 0;
			genStart = System.currentTimeMillis();
			speedTold = false;
			genError = false;
			genErrorText = null;
			dir = session == null ? null : FabricLoader.getInstance().getGameDir().resolve("svreghorizon").resolve(session.world()).resolve(session.dim() + "_v3"); // (v3: the generator's old guesses, made without the land/sea check, are left behind)
			changes = 1;
			builtX = builtZ = Integer.MIN_VALUE;
			restartScan(centerX, centerZ);
			svX = centerX >> 1;
			svZ = centerZ >> 1;
			svRing = 0;
			svStep = 0;
			svDone = false;
			svFound = 0;
			svChecked = 0;
			svError = false;
			densityOk = true;
			if (session != null) {
				SvregHorizon.LOG.info("SvregHorizon: map for {} {} ({})", session.world(), session.dim(), session.level() != null ? "chunks + world generator" : "chunks only");
				HorizonMap.chat("peta aktif (" + (session.level() != null ? "chunk + generator dunia" : "chunk saja, generator cuma jalan di singleplayer") + "), posisi peta " + centerX * 8 + ", " + centerZ * 8);
			}
		}
		if (session == null) {
			// (chunk samples that came in before the session is known wait for it; a long stay in a menu caps them)
			while (offers.size() > 20000) {
				offers.poll();
			}
			return;
		}
		long t0 = System.nanoTime();
		long[] o;
		while ((o = offers.poll()) != null) {
			set((int) o[0], (int) o[1], (int) o[2], true);
		}
		int cx = centerX, cz = centerZ;
		// the generator: walk outward from the player, filling what is still unknown
		if (settings) {
			settings = false;
			restartScan(cx, cz);
			genError = false;
			genErrorText = null;
		}
		int stride = STRIDE[Math.min(pass, 2)];
		int rings = Math.min(HALF, HorizonConfig.radius / 8) / stride + 1;
		// first the chunks the world already has: their real ground (the generator then skips them)
		if (session.level() != null && !svDone) {
			int svRings = Math.min(HALF, HorizonConfig.radius / 8) / 2 + 1;
			while (!svDone && System.nanoTime() - t0 < SLICE_NS) {
				int x, z;
				if (svRing == 0) {
					x = svX;
					z = svZ;
				} else {
					int side = svStep / (2 * svRing), o2 = svStep % (2 * svRing);
					switch (side) {
						case 0 -> { x = svX - svRing + o2; z = svZ - svRing; }
						case 1 -> { x = svX + svRing; z = svZ - svRing + o2; }
						case 2 -> { x = svX + svRing - o2; z = svZ + svRing; }
						default -> { x = svX - svRing; z = svZ + svRing - o2; }
					}
				}
				if (++svStep >= Math.max(1, 8 * svRing)) {
					svStep = 0;
					if (++svRing >= svRings) {
						svDone = true;
						HorizonMap.chat("chunk tersimpan: " + svFound + " chunk asli kebaca (tempat yang pernah dibuat), sisanya dari generator");
					}
				}
				int tx = x * 2, tz = z * 2;
				if ((get(tx, tz) & Cell.CHUNK) != 0 && (get(tx + 1, tz) & Cell.CHUNK) != 0 && (get(tx, tz + 1) & Cell.CHUNK) != 0 && (get(tx + 1, tz + 1) & Cell.CHUNK) != 0) {
					continue; // known from the chunk itself already
				}
				svChecked++;
				try {
					int[][] got = SavedChunks.read(session.level(), x, z, session.minY());
					if (got != null) {
						svFound++;
						ChunkGenerator g2 = session.level().getChunkSource().getGenerator();
						RandomState rs2 = session.level().getChunkSource().randomState();
						for (int k = 0; k < 4; k++) {
							if (got[k] == null) {
								continue;
							}
							int sx = tx + (k & 1), sz = tz + (k >> 1);
							int old = get(sx, sz);
							if ((old & Cell.CHUNK) != 0) {
								continue; // a loaded chunk's sample (with what covers the ground) stays
							}
							// the kind of biome: the one already known, else the generator's (no blocks are read)
							int kind = (old & Cell.KNOWN) != 0 ? (old >> 16) & 15
									: Biomes.kind(g2.getBiomeSource().getNoiseBiome(QuartPos.fromBlock(sx * 8 + 4), QuartPos.fromBlock(got[k][0]), QuartPos.fromBlock(sz * 8 + 4), rs2.sampler()));
							set(sx, sz, Cell.pack(got[k][0], kind, got[k][1] != 0, true), true);
						}
					}
				} catch (Throwable t) {
					if (!svError) {
						svError = true;
						SvregHorizon.LOG.warn("SvregHorizon: could not read saved chunks", t);
						HorizonMap.chat("chunk tersimpan nggak bisa dibaca: " + t);
					}
					svDone = true;
				}
			}
		}
		if (session.level() != null && HorizonConfig.generator && svDone) {
			if (Math.abs(cx - scanX) > 16 || Math.abs(cz - scanZ) > 16) {
				restartScan(cx, cz); // moved on: start again from the player (known samples are skipped quickly)
			}
			ChunkGenerator gen = session.level().getChunkSource().getGenerator();
			RandomState rs = session.level().getChunkSource().randomState();
			int sea = gen.getSeaLevel();
			while (!scanDone && System.nanoTime() - t0 < SLICE_NS) {
				int tx, tz;
				// (on this pass's grid: the centre rounded to a multiple of the stride, ring r = r strides out)
				int gx = Math.floorDiv(scanX, stride), gz = Math.floorDiv(scanZ, stride);
				if (ring == 0) {
					tx = gx;
					tz = gz;
				} else {
					// ring r: 8r samples, walked side by side
					int side = step / (2 * ring), o2 = step % (2 * ring);
					switch (side) {
						case 0 -> { tx = gx - ring + o2; tz = gz - ring; }
						case 1 -> { tx = gx + ring; tz = gz - ring + o2; }
						case 2 -> { tx = gx + ring - o2; tz = gz + ring; }
						default -> { tx = gx - ring; tz = gz + ring - o2; }
					}
				}
				tx *= stride;
				tz *= stride;
				if (++step >= Math.max(1, 8 * ring)) {
					step = 0;
					if (++ring >= rings) {
						ring = 0;
						if (++pass >= STRIDE.length) {
							scanDone = true;
						} else {
							stride = STRIDE[pass];
							rings = Math.min(HALF, HorizonConfig.radius / 8) / stride + 1;
						}
					}
				}
				if (get(tx, tz) == 0) {
					try {
						set(tx, tz, generate(gen, rs, sea, tx, tz), false);
						genCount++;
					} catch (Throwable t) {
						if (!genError) {
							genError = true;
							genErrorText = t.toString();
							SvregHorizon.LOG.error("SvregHorizon: world generator failed", t);
							HorizonMap.chat("generator dunia gagal: " + t);
						}
						scanDone = true;
						break;
					}
				}
				// progress, for testing: 100 .. 2000 blocks around you done
				int doneBlocks = pass > 0 || scanDone ? HorizonConfig.radius : Math.max(0, ring - 1) * 8 * stride;
				while (reported < REPORT_AT.length && doneBlocks >= REPORT_AT[reported]) {
					HorizonMap.chat("generator: sampai " + REPORT_AT[reported] + " blok di sekitar kamu udah keisi");
					reported++;
				}
			}
		}
		long now = System.currentTimeMillis();
		// once, 15 s in: how fast the generator runs on this device (to tell slow from stuck)
		if (!speedTold && session.level() != null && HorizonConfig.generator && now - genStart > 15_000L) {
			speedTold = true;
			HorizonMap.chat("generator: " + genCount * 1000L / Math.max(1L, now - genStart) + " titik/detik, tahap " + (pass + 1) + "/3, sudah " + (pass > 0 ? HorizonConfig.radius : Math.max(0, ring - 1) * 8 * STRIDE[0]) + " blok"
					+ (genError ? " (berhenti karena error)" : ""));
		}
		if (now - lastBuild > 500L && (changes > 0 || cx != builtX || cz != builtZ)) {
			build(cx, cz);
			lastBuild = now;
		}
		if (now - lastSave > 60_000L) {
			lastSave = now;
			saveAll();
			evict(cx, cz);
		}
	}

	private static void restartScan(int cx, int cz) {
		scanX = cx;
		scanZ = cz;
		ring = 0;
		step = 0;
		pass = 0;
		scanDone = false;
	}

	/** the ground at one sample, from the world generator (no chunk is made) */
	private static int generate(ChunkGenerator gen, RandomState rs, int sea, int tx, int tz) {
		int bx = tx * 8 + 4, bz = tz * 8 + 4;
		// the world's own quick estimate of where its ground is (one look at the terrain's noise, the same the game
		// uses before it builds a chunk), instead of building the whole column of blocks: many times cheaper,
		// above all with heavy terrain mods (Tectonic), and close enough for land seen from far away
		int ground = Mth.floor(rs.router().preliminarySurfaceLevel().compute(new DensityFunction.SinglePointContext(bx, 0, bz)));
		ground = Mth.clamp(ground, session.minY(), session.minY() + 2000);
		// the quick estimate can be wrong about land and sea (with Tectonic it often is near coasts): one look at the
		// real terrain just below sea level tells which it is
		if (densityOk) {
			try {
				DensityFunction fd = rs.router().finalDensity();
				boolean solid = fd.compute(new DensityFunction.SinglePointContext(bx, sea - 1, bz)) > 0.0;
				if (!solid && ground >= sea) {
					ground = sea - 4; // sea where the estimate saw land
				} else if (solid && ground < sea) {
					// land where the estimate saw sea: climb to its top (a few looks, 4 blocks apart)
					int y = sea;
					for (int k = 0; k < 8 && fd.compute(new DensityFunction.SinglePointContext(bx, y, bz)) > 0.0; k++) {
						y += 4;
					}
					ground = y - 2;
				}
			} catch (Throwable t) {
				densityOk = false;
				SvregHorizon.LOG.warn("SvregHorizon: terrain check off", t);
				HorizonMap.chat("cek terrain dimatiin (terrain dunia ini nggak bisa dicek satu titik), pakai biome laut/sungai aja");
			}
		}
		// the biome at sea level settles sea or land as well: the world puts its oceans and rivers exactly where its
		// terrain dips under the sea (both come from the same noise), and asking for a biome is cheap
		int seaKind = Biomes.kind(gen.getBiomeSource().getNoiseBiome(QuartPos.fromBlock(bx), QuartPos.fromBlock(sea), QuartPos.fromBlock(bz), rs.sampler()));
		if (seaKind == Biomes.OCEAN) {
			ground = Math.min(ground, sea - 6);
		} else if (seaKind == Biomes.RIVER) {
			ground = Math.min(ground, sea - 2);
		}
		boolean water = ground < sea;
		int h = Math.max(ground, sea) + 1; // y of the first air above (the water's surface over the sea)
		int kind = Biomes.kind(gen.getBiomeSource().getNoiseBiome(QuartPos.fromBlock(bx), QuartPos.fromBlock(Math.max(ground, session.minY())), QuartPos.fromBlock(bz), rs.sampler()));
		return Cell.pack(h, kind, water, false);
	}

	/** the texture's picture for the 512 x 512 samples around the player */
	private static void build(int cx, int cz) {
		int[] pic = new int[N * N];
		long k = 0;
		for (int sy = 0; sy < N; sy++) {
			int tz = cz + Math.floorMod(sy - cz + HALF, N) - HALF;
			for (int sx = 0; sx < N; sx++) {
				int tx = cx + Math.floorMod(sx - cx + HALF, N) - HALF;
				int v = get(tx, tz);
				if (v == 0) {
					v = between(tx, tz);
				}
				if (v != 0) {
					k++;
				}
				pic[sx + sy * N] = Cell.pixelABGR(v, tx, tz);
			}
		}
		picture.set(pic);
		known = k;
		changes = 0;
		builtX = cx;
		builtZ = cz;
	}

	/**
	 * a sample not known yet, guessed from the generator's first pass around it (every 4th sample): the heights of
	 * the known ones of the 4 around it, blended by how near they are; water and kind from the nearest. 0 if none.
	 */
	private static int between(int tx, int tz) {
		int x0 = Math.floorDiv(tx, 4) * 4, z0 = Math.floorDiv(tz, 4) * 4;
		float fx = (tx - x0) / 4f, fz = (tz - z0) / 4f;
		float hs = 0f, ws = 0f, best = -1f;
		int near = 0;
		for (int j = 0; j < 2; j++) {
			for (int i = 0; i < 2; i++) {
				int c = get(x0 + i * 4, z0 + j * 4);
				if (c == 0) {
					continue;
				}
				float w = (i == 0 ? 1f - fx : fx) * (j == 0 ? 1f - fz : fz);
				hs += w * ((c & 0xFFFF) - 128);
				ws += w;
				if (w > best) {
					best = w;
					near = c;
				}
			}
		}
		if (ws < 0.05f) {
			return 0;
		}
		return Cell.pack(Math.round(hs / ws), (near >> 16) & 255, (near & Cell.WATER) != 0, false);
	}

	// ---------------------------------------------------------------- tiles
	private static long key(int x, int z) {
		return ((long) x << 32) ^ (z & 0xFFFFFFFFL);
	}

	private static Tile tile(int tx, int tz) {
		int x = Math.floorDiv(tx, TILE), z = Math.floorDiv(tz, TILE);
		long k = key(x, z);
		Tile t = tiles.get(k);
		if (t == null) {
			t = new Tile();
			load(t, x, z);
			tiles.put(k, t);
		}
		t.used = System.currentTimeMillis();
		return t;
	}

	private static int get(int tx, int tz) {
		return tile(tx, tz).v[Math.floorMod(tx, TILE) + Math.floorMod(tz, TILE) * TILE];
	}

	private static void set(int tx, int tz, int cell, boolean fromChunk) {
		Tile t = tile(tx, tz);
		int i = Math.floorMod(tx, TILE) + Math.floorMod(tz, TILE) * TILE;
		int old = t.v[i];
		if (!fromChunk && (old & Cell.CHUNK) != 0) {
			return; // a real chunk's sample is never replaced by the generator's guess
		}
		if (old != cell) {
			t.v[i] = cell;
			t.dirty = true;
			changes++;
		}
	}

	private static Path file(int x, int z) {
		return dir.resolve("t_" + x + "_" + z + ".bin");
	}

	private static void load(Tile t, int x, int z) {
		if (dir == null) {
			return;
		}
		Path f = file(x, z);
		if (!Files.exists(f)) {
			return;
		}
		try (InputStream in = Files.newInputStream(f); DataInputStream d = new DataInputStream(new GZIPInputStream(in))) {
			for (int i = 0; i < t.v.length; i++) {
				t.v[i] = d.readInt();
			}
		} catch (IOException e) {
			SvregHorizon.LOG.warn("SvregHorizon: could not read {}", f);
		}
	}

	private static void saveAll() {
		if (dir == null) {
			return;
		}
		for (Map.Entry<Long, Tile> e : tiles.entrySet()) {
			Tile t = e.getValue();
			if (!t.dirty) {
				continue;
			}
			int x = (int) (e.getKey() >> 32), z = (int) (long) e.getKey();
			try {
				Files.createDirectories(dir);
				try (OutputStream out = Files.newOutputStream(file(x, z)); DataOutputStream d = new DataOutputStream(new GZIPOutputStream(out))) {
					for (int v : t.v) {
						d.writeInt(v);
					}
				}
				t.dirty = false;
			} catch (IOException ex) {
				SvregHorizon.LOG.warn("SvregHorizon: could not save a map tile", ex);
			}
		}
	}

	/** drops tiles far from the player that were not used for a while (they are on disk) */
	private static void evict(int cx, int cz) {
		long now = System.currentTimeMillis();
		Iterator<Map.Entry<Long, Tile>> it = tiles.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<Long, Tile> e = it.next();
			int x = (int) (e.getKey() >> 32), z = (int) (long) e.getKey();
			boolean far = Math.abs(x * TILE + TILE / 2 - cx) > N || Math.abs(z * TILE + TILE / 2 - cz) > N;
			if (far && !e.getValue().dirty && now - e.getValue().used > 30_000L) {
				it.remove();
			}
		}
	}
}

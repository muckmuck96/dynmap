package org.dynmap.bukkit.helper.paper;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.ChunkSnapshot;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.dynmap.DynmapChunk;
import org.dynmap.Log;
import org.dynmap.bukkit.helper.BukkitWorld;
import org.dynmap.common.BiomeMap;
import org.dynmap.common.chunk.GenericChunk;
import org.dynmap.common.chunk.GenericChunkCache;
import org.dynmap.common.chunk.GenericChunkSection;
import org.dynmap.common.chunk.GenericMapChunkCache;
import org.dynmap.renderer.DynmapBlockState;

/**
 * Container for managing chunks - dependent upon using chunk snapshots, since rendering is off server thread.
 * Implemented purely with the Paper API (chunk snapshots), no server internals.
 */
public class MapChunkCachePaper extends GenericMapChunkCache {
	private static final long TIMEOUT_SECONDS = 60;
	private World w;

	/**
	 * Construct empty cache
	 */
	public MapChunkCachePaper(GenericChunkCache cc) {
		super(cc);
	}

	public void setChunks(BukkitWorld dw, List<DynmapChunk> chunks) {
		this.w = dw.getWorld();
		super.setChunks(dw, chunks);
	}

	private static Plugin getPlugin() {
		return Bukkit.getPluginManager().getPlugin("dynmap");
	}

	// Snapshot with additional inhabited time information
	private static final class SnapshotWithInhabited {
		final ChunkSnapshot ss;
		final long inhabited;
		SnapshotWithInhabited(ChunkSnapshot ss, long inhabited) {
			this.ss = ss;
			this.inhabited = inhabited;
		}
	}

	/** Run task on server thread, returning a future for the result (completed with null if it cannot be scheduled) */
	private static <T> CompletableFuture<T> onServerThread(Supplier<T> task) {
		CompletableFuture<T> f = new CompletableFuture<T>();
		if (Bukkit.isPrimaryThread()) {
			try {
				f.complete(task.get());
			} catch (Throwable t) {
				f.completeExceptionally(t);
			}
			return f;
		}
		Plugin p = getPlugin();
		if ((p == null) || (!p.isEnabled())) {
			f.complete(null);
			return f;
		}
		try {
			Bukkit.getScheduler().runTask(p, () -> {
				try {
					f.complete(task.get());
				} catch (Throwable t) {
					f.completeExceptionally(t);
				}
			});
		} catch (Exception x) {	// Plugin disabled, etc
			f.complete(null);
		}
		return f;
	}

	private static SnapshotWithInhabited waitFor(CompletableFuture<SnapshotWithInhabited> f) {
		try {
			return f.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
		} catch (Exception x) {
			Log.warning("Error fetching chunk snapshot: " + x);
			return null;
		}
	}

	private SnapshotWithInhabited loadedSnapshot(DynmapChunk chunk) {
		if (!w.isChunkLoaded(chunk.x, chunk.z)) {
			return null;
		}
		Chunk c = w.getChunkAt(chunk.x, chunk.z);
		return new SnapshotWithInhabited(c.getChunkSnapshot(false, true, false), c.getInhabitedTime());
	}

	@Override
	protected GenericChunk getLoadedChunk(DynmapChunk chunk) {
		SnapshotWithInhabited ss = waitFor(onServerThread(() -> loadedSnapshot(chunk)));
		return convert(chunk, ss);
	}

	@Override
	protected Supplier<GenericChunk> getLoadedChunkAsync(DynmapChunk chunk) {
		CompletableFuture<SnapshotWithInhabited> f = onServerThread(() -> loadedSnapshot(chunk));
		return () -> convert(chunk, waitFor(f));
	}

	/** Start loading an (unloaded) chunk without generating it; result is completed on the server thread */
	private CompletableFuture<SnapshotWithInhabited> startLoad(DynmapChunk chunk) {
		CompletableFuture<SnapshotWithInhabited> result = new CompletableFuture<SnapshotWithInhabited>();
		CompletableFuture<Boolean> start = onServerThread(() -> {
			if (!w.isChunkGenerated(chunk.x, chunk.z)) {
				result.complete(null);
				return Boolean.TRUE;
			}
			w.getChunkAtAsync(chunk.x, chunk.z, false).whenComplete((c, ex) -> {
				if ((ex != null) || (c == null)) {
					result.complete(null);
					return;
				}
				Runnable r = () -> {
					try {
						result.complete(new SnapshotWithInhabited(c.getChunkSnapshot(false, true, false), c.getInhabitedTime()));
					} catch (Throwable t) {
						result.completeExceptionally(t);
					}
				};
				if (Bukkit.isPrimaryThread()) {
					r.run();
				}
				else {
					Plugin p = getPlugin();
					if ((p == null) || (!p.isEnabled())) {
						result.complete(null);
					}
					else {
						try {
							Bukkit.getScheduler().runTask(p, r);
						} catch (Exception x) {
							result.complete(null);
						}
					}
				}
			});
			return Boolean.TRUE;
		});
		// If the task failed or could not be scheduled (plugin disabled), there is no result
		start.whenComplete((v, ex) -> {
			if ((ex != null) || (v == null)) result.complete(null);
		});
		return result;
	}

	@Override
	protected GenericChunk loadChunk(DynmapChunk chunk) {
		if (Bukkit.isPrimaryThread()) {	// Cannot wait for async load on server thread: only use loaded chunks
			return convert(chunk, loadedSnapshot(chunk));
		}
		return convert(chunk, waitFor(startLoad(chunk)));
	}

	@Override
	protected Supplier<GenericChunk> loadChunkAsync(DynmapChunk chunk) {
		CompletableFuture<SnapshotWithInhabited> f = startLoad(chunk);
		return () -> convert(chunk, waitFor(f));
	}

	/**
	 * Convert Bukkit chunk snapshot to generic chunk (thread safe, can run off server thread)
	 */
	private GenericChunk convert(DynmapChunk chunk, SnapshotWithInhabited sw) {
		if (sw == null || sw.ss == null) {
			return null;
		}
		ChunkSnapshot ss = sw.ss;
		int ymin = w.getMinHeight();
		int ymax = w.getMaxHeight();
		GenericChunk.Builder bld = new GenericChunk.Builder(ymin, ymax);
		GenericChunkSection.Builder sbld = new GenericChunkSection.Builder();
		for (int sy = (ymin >> 4); (sy << 4) < ymax; sy++) {
			sbld.reset();
			int ybase = sy << 4;
			byte[] sky = new byte[2048];
			byte[] emit = new byte[2048];
			boolean allSkyFull = true, allSkyZero = true, allEmitZero = true;
			for (int y = 0; y < 16; y++) {
				int wy = ybase + y;
				for (int z = 0; z < 16; z++) {
					for (int x = 0; x < 16; x++) {
						DynmapBlockState bs = BukkitVersionHelperPaper.getState(ss.getBlockData(x, wy, z));
						if (bs != DynmapBlockState.AIR) {
							sbld.xyzBlockState(x, y, z, bs);
						}
						int sl = ss.getBlockSkyLight(x, wy, z) & 0xF;
						int el = ss.getBlockEmittedLight(x, wy, z) & 0xF;
						if (sl != 15) allSkyFull = false;
						if (sl != 0) allSkyZero = false;
						if (el != 0) allEmitZero = false;
						int idx = (y << 7) | (z << 3) | (x >> 1);
						if ((x & 1) == 0) {
							sky[idx] |= (byte) sl;
							emit[idx] |= (byte) el;
						}
						else {
							sky[idx] |= (byte) (sl << 4);
							emit[idx] |= (byte) (el << 4);
						}
					}
				}
			}
			if (allSkyFull) sbld.singleSkyLight(15);
			else if (allSkyZero) sbld.singleSkyLight(0);
			else sbld.skyLight(sky);
			if (allEmitZero) sbld.singleEmittedLight(0);
			else sbld.emittedLight(emit);
			// Biomes (4x4x4 resolution)
			for (int y = 0; y < 4; y++) {
				for (int z = 0; z < 4; z++) {
					for (int x = 0; x < 4; x++) {
						BiomeMap bm = BukkitVersionHelperPaper.getBiome(ss.getBiome(x << 2, ybase + (y << 2), z << 2));
						sbld.xyzBiome(x, y, z, bm);
					}
				}
			}
			bld.addSection(sy, sbld.build());
		}
		return bld.coords(chunk.x, chunk.z).inhabitedTicks(sw.inhabited).chunkStatus("minecraft:full").build();
	}
}

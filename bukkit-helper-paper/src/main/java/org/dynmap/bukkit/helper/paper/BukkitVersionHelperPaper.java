package org.dynmap.bukkit.helper.paper;

import java.net.URL;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.ChunkSnapshot;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Registry;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Biome;
import org.bukkit.block.BlockType;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.entity.Player;
import org.bukkit.profile.PlayerTextures;
import org.dynmap.DynmapChunk;
import org.dynmap.Log;
import org.dynmap.bukkit.helper.BukkitMaterial;
import org.dynmap.bukkit.helper.BukkitVersionHelper;
import org.dynmap.bukkit.helper.BukkitWorld;
import org.dynmap.common.BiomeMap;
import org.dynmap.renderer.DynmapBlockState;
import org.dynmap.utils.MapChunkCache;
import org.dynmap.utils.Polygon;

import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.title.Title;

/**
 * Version helper for Paper (26.x), implemented purely on top of the Paper API
 * (no NMS / CraftBukkit internals).
 */
public class BukkitVersionHelperPaper extends BukkitVersionHelper {

	// Blocks that always contain water without having a "waterlogged" property
	private static final Set<String> ALWAYS_WATERLOGGED = new HashSet<String>(Arrays.asList(
			"minecraft:seagrass", "minecraft:tall_seagrass", "minecraft:kelp", "minecraft:kelp_plant",
			"minecraft:bubble_column"));

	/** Lookup by full block data string (e.g. "minecraft:oak_log[axis=y]") */
	static Map<String, DynmapBlockState> stringToState = new HashMap<String, DynmapBlockState>();
	/** Lookup cache by BlockData (filled lazily, thread-safe) */
	static final ConcurrentHashMap<BlockData, DynmapBlockState> dataToState = new ConcurrentHashMap<BlockData, DynmapBlockState>();
	private static int stateCount = 0;
	/** Lookup cache for biomes */
	static final ConcurrentHashMap<Biome, BiomeMap> biomeToMap = new ConcurrentHashMap<Biome, BiomeMap>();

	public BukkitVersionHelperPaper() {
	}

	@Override
	public boolean isUnsafeAsync() {
		return false;
	}

	private static Registry<Biome> getBiomeReg() {
		return RegistryAccess.registryAccess().getRegistry(RegistryKey.BIOME);
	}

	private static Registry<BlockType> getBlockReg() {
		return RegistryAccess.registryAccess().getRegistry(RegistryKey.BLOCK);
	}

	/**
	 * Get block name list
	 */
	@Override
	public String[] getBlockNames() {
		ArrayList<String> names = new ArrayList<String>();
		for (BlockType bt : getBlockReg()) {
			names.add(bt.getKey().toString());
		}
		return names.toArray(new String[0]);
	}

	private Object[] biomelist;
	private Map<Biome, Integer> biomeIndex;

	private void buildBiomeList() {
		if (biomelist == null) {
			ArrayList<Biome> list = new ArrayList<Biome>();
			HashMap<Biome, Integer> idx = new HashMap<Biome, Integer>();
			for (Biome b : getBiomeReg()) {
				idx.put(b, list.size());
				list.add(b);
			}
			biomeIndex = idx;
			biomelist = list.toArray(new Object[0]);
		}
	}

	/**
	 * Get list of defined biomebase objects
	 */
	@Override
	public Object[] getBiomeBaseList() {
		buildBiomeList();
		return biomelist;
	}

	/** Get ID from biomebase */
	@Override
	public int getBiomeBaseID(Object bb) {
		buildBiomeList();
		Integer v = biomeIndex.get((Biome) bb);
		return (v != null) ? v : -1;
	}

	/**
	 * Initialize block states (org.dynmap.blockstate.DynmapBlockState)
	 */
	@Override
	public void initializeBlockStates() {
		HashMap<String, DynmapBlockState> strmap = new HashMap<String, DynmapBlockState>();
		HashMap<String, DynmapBlockState> lastBlockState = new HashMap<String, DynmapBlockState>();
		dataToState.clear();
		DynmapBlockState.Builder bld = new DynmapBlockState.Builder();
		int cnt = 0;
		for (BlockType bt : getBlockReg()) {
			String bname = bt.getKey().toString();
			Material mat = bt.asMaterial();
			boolean isLog = (mat != null) && Tag.OVERWORLD_NATURAL_LOGS.isTagged(mat);
			boolean isLeaves = (mat != null) && Tag.LEAVES.isTagged(mat);
			boolean isSolid = bt.isSolid();
			boolean isAir = bt.isAir();
			for (BlockData bd : bt.createBlockDataStates()) {
				DynmapBlockState lastbs = lastBlockState.get(bname);
				int idx = 0;
				if (lastbs != null) {
					idx = lastbs.getStateCount();
				}
				// Build state name
				String sb = "";
				String fname = bd.getAsString();
				int off1 = fname.indexOf('[');
				if (off1 >= 0) {
					int off2 = fname.lastIndexOf(']');
					sb = fname.substring(off1 + 1, off2);
				}
				boolean waterlogged = ALWAYS_WATERLOGGED.contains(bname) ||
						((bd instanceof Waterlogged) && ((Waterlogged) bd).isWaterlogged());
				int lightAtten;
				if (bd.isOccluding()) {
					lightAtten = 15;
				}
				else if (waterlogged || isLeaves || bname.equals("minecraft:water") || bname.equals("minecraft:ice")) {
					lightAtten = 1;
				}
				else {
					lightAtten = 0;
				}
				bld.setBaseState(lastbs).setStateIndex(idx).setBlockName(bname).setStateName(sb).setAttenuatesLight(lightAtten);
				if (isSolid) { bld.setSolid(); }
				if (isAir) { bld.setAir(); }
				if (isLog) { bld.setLog(); }
				if (isLeaves) { bld.setLeaves(); }
				if (waterlogged) { bld.setWaterlogged(); }
				DynmapBlockState dbs = bld.build();

				strmap.put(fname, dbs);
				dataToState.put(bd, dbs);
				lastBlockState.put(bname, (lastbs == null) ? dbs : lastbs);
				cnt++;
				Log.verboseinfo("blk=" + bname + ", idx=" + idx + ", state=" + sb + ", waterlogged=" + dbs.isWaterlogged());
			}
		}
		stringToState = strmap;
		stateCount = cnt;
	}

	/**
	 * Map Bukkit block data to dynmap block state
	 */
	static DynmapBlockState getState(BlockData bd) {
		DynmapBlockState bs = dataToState.get(bd);
		if (bs == null) {
			bs = stringToState.get(bd.getAsString());
			if (bs == null) {
				bs = DynmapBlockState.AIR;
			}
			else if (dataToState.size() < (2 * stateCount + 1024)) {	// Bounded cache
				dataToState.put(bd, bs);
			}
		}
		return bs;
	}

	/**
	 * Map Bukkit biome to dynmap biome
	 */
	static BiomeMap getBiome(Biome b) {
		BiomeMap bm = biomeToMap.get(b);
		if (bm == null) {
			bm = BiomeMap.byBiomeResourceLocation(b.getKey().toString());
			if (bm == null) bm = BiomeMap.NULL;
			biomeToMap.put(b, bm);
		}
		return bm;
	}

	/**
	 * Create chunk cache for given chunks of given world
	 * @param dw - world
	 * @param chunks - chunk list
	 * @return cache
	 */
	@Override
	public MapChunkCache getChunkCache(BukkitWorld dw, List<DynmapChunk> chunks) {
		MapChunkCachePaper c = new MapChunkCachePaper(gencache);
		c.setChunks(dw, chunks);
		return c;
	}

	/** Get temperature from biomebase (not exposed by the API: keep well-known values) */
	@Override
	public float getBiomeBaseTemperature(Object bb) {
		BiomeMap bm = BiomeMap.byBiomeResourceLocation(((Biome) bb).getKey().toString());
		if ((bm != null) && (bm != BiomeMap.NULL)) {
			return (float) bm.getTemperature();
		}
		return 0.5F;
	}

	/** Get humidity from biomebase (not exposed by the API: keep well-known values) */
	@Override
	public float getBiomeBaseHumidity(Object bb) {
		BiomeMap bm = BiomeMap.byBiomeResourceLocation(((Biome) bb).getKey().toString());
		if ((bm != null) && (bm != BiomeMap.NULL)) {
			return (float) bm.getRainfall();
		}
		return 0.5F;
	}

	@Override
	public Polygon getWorldBorder(World world) {
		Polygon p = null;
		WorldBorder wb = world.getWorldBorder();
		if (wb != null) {
			Location c = wb.getCenter();
			double size = wb.getSize();
			if ((size > 1) && (size < 1E7)) {
				size = size / 2;
				p = new Polygon();
				p.addVertex(c.getX()-size, c.getZ()-size);
				p.addVertex(c.getX()+size, c.getZ()-size);
				p.addVertex(c.getX()+size, c.getZ()+size);
				p.addVertex(c.getX()-size, c.getZ()+size);
			}
		}
		return p;
	}

	// Send title/subtitle to user
	@Override
	public void sendTitleText(Player p, String title, String subtitle, int fadeInTicks, int stayTicks, int fadeOutTIcks) {
		if (p != null) {
			LegacyComponentSerializer ser = LegacyComponentSerializer.legacySection();
			Component t = (title != null) ? ser.deserialize(title) : Component.empty();
			Component st = (subtitle != null) ? ser.deserialize(subtitle) : Component.empty();
			Title.Times times = Title.Times.times(Duration.ofMillis(fadeInTicks * 50L),
					Duration.ofMillis(stayTicks * 50L), Duration.ofMillis(fadeOutTIcks * 50L));
			p.showTitle(Title.title(t, st, times));
		}
	}

	/**
	 * Get material map by block ID
	 */
	@Override
	public BukkitMaterial[] getMaterialList() {
		return new BukkitMaterial[4096]; // Not used
	}

	@Override
	public void unloadChunkNoSave(World w, Chunk c, int cx, int cz) {
		Log.severe("unloadChunkNoSave not implemented");
	}

	private String[] biomenames;
	@Override
	public String[] getBiomeNames() {
		if (biomenames == null) {
			buildBiomeList();
			biomenames = new String[biomelist.length];
			for (int i = 0; i < biomelist.length; i++) {
				biomenames[i] = ((Biome) biomelist[i]).getKey().toString();
			}
		}
		return biomenames;
	}

	@Override
	public String getStateStringByCombinedId(int blkid, int meta) {
		Log.severe("getStateStringByCombinedId not implemented");
		return null;
	}

	/** Get ID string from biomebase */
	@Override
	public String getBiomeBaseIDString(Object bb) {
		return ((Biome) bb).getKey().getKey();
	}

	@Override
	public String getBiomeBaseResourceLocsation(Object bb) {
		return ((Biome) bb).getKey().toString();
	}

	@Override
	public Object getUnloadQueue(World world) {
		return null;
	}

	@Override
	public boolean isInUnloadQueue(Object unloadqueue, int x, int z) {
		return false;
	}

	@Override
	public Object[] getBiomeBaseFromSnapshot(ChunkSnapshot css) {
		return new Object[256];
	}

	@Override
	public long getInhabitedTicks(Chunk c) {
		return c.getInhabitedTime();
	}

	@Override
	public Map<?, ?> getTileEntitiesForChunk(Chunk c) {
		return Collections.emptyMap();	// Not used with generic chunk cache
	}

	@Override
	public int getTileEntityX(Object te) {
		return 0;
	}

	@Override
	public int getTileEntityY(Object te) {
		return 0;
	}

	@Override
	public int getTileEntityZ(Object te) {
		return 0;
	}

	@Override
	public Object readTileEntityNBT(Object te, World w) {
		return null;
	}

	@Override
	public Object getFieldValue(Object nbt, String field) {
		return null;
	}

	@Override
	public Player[] getOnlinePlayers() {
		Collection<? extends Player> p = Bukkit.getServer().getOnlinePlayers();
		return p.toArray(new Player[0]);
	}

	@Override
	public double getHealth(Player p) {
		return p.getHealth();
	}

	/**
	 * Get skin URL for player
	 * @param player
	 */
	@Override
	public String getSkinURL(Player player) {
		try {
			PlayerTextures txt = player.getPlayerProfile().getTextures();
			if (txt != null) {
				URL url = txt.getSkin();
				if (url != null) {
					return url.toString();
				}
			}
		} catch (Exception x) {
			Log.warning("Error reading skin URL for " + player.getName() + ": " + x.getMessage());
		}
		return null;
	}

	// Get minY for world
	@Override
	public int getWorldMinY(World w) {
		return w.getMinHeight();
	}

	@Override
	public boolean useGenericCache() {
		return true;
	}
}

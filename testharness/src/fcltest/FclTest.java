package fcltest;

import dev.tggamesyt.client.CushionTravelManager;
import dev.tggamesyt.client.FastCushionLineClient;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.decoration.Cushion;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Headless end-to-end test harness for FastCushionLine. Creates a flat test world,
 * builds each scenario's terrain with server commands, runs a real /fcl target via
 * the mod's travel manager, measures what happened (cushions placed, whether it
 * arrived, why it stopped, pile-ups, tree/suffocation violations) and writes the
 * results to {@code fcltest-results.txt} in the game directory, then quits.
 *
 * Only scenarios named in the {@code fcltest.only} system property run, if set.
 */
public class FclTest implements ClientModInitializer {

	// Arena: floor surface at y=100 (grass at y=99), x -40..183, z -64..63.
	static final int SURF = 100;
	static final int AX0 = -40, AX1 = 183, AZ0 = -64, AZ1 = 63;

	enum Phase { WAIT_TITLE, WAIT_WORLD, SETUP, SETTLE, TRAVEL, SNAP, DONE }

	/**
	 * One trip. Arena scenarios run in the flat arena at y=SURF; "real" scenarios run in
	 * a normally generated world, start on the real ground and count cushions inside
	 * their own box (x0,z0)-(x1,z1).
	 */
	record Scenario(String name, boolean reset, List<String> build, double sx, double sz, int tx, int tz,
			boolean autoPlace, boolean blocks, int timeout, boolean real, int x0, int z0, int x1, int z1) {
		Scenario(String name, boolean reset, List<String> build, double sx, double sz, int tx, int tz,
				boolean autoPlace, boolean blocks, int timeout) {
			this(name, reset, build, sx, sz, tx, tz, autoPlace, blocks, timeout, false, AX0, AZ0, AX1, AZ1);
		}
	}

	/** FCLTEST_WORLD=real: run trips through real biomes of a normally generated world instead. */
	static final boolean REAL = "real".equals(System.getenv("FCLTEST_WORLD"));
	static final long SEED = parseSeed(System.getenv("FCLTEST_SEED"));
	/** Straight-line length of each real-world trip. */
	static final int TRIP = 140;

	private static long parseSeed(String s) {
		try {
			return s == null || s.isBlank() ? 20261208L : Long.parseLong(s.trim());
		} catch (NumberFormatException e) {
			return s.hashCode();
		}
	}

	private final List<Scenario> scenarios = new ArrayList<>();
	private final StringBuilder out = new StringBuilder();
	private Phase phase = Phase.WAIT_TITLE;
	private int idx = 0;
	private int wait = 0;
	private int travelTicks = 0;
	private Set<UUID> before = new HashSet<>();
	private double minY, maxY;
	private int globalTicks = 0;
	private int startY = SURF;
	private float minHealth = 20;
	private int minAir = 300;
	private String onlyFilter;
	/** Where the last trip ended (the cushion the player sat on, else the player). */
	private Vec3 lastEnd;

	@Override
	public void onInitializeClient() {
		onlyFilter = System.getenv("FCLTEST_ONLY");
		if (!REAL) {
			defineScenarios();
			applyFilter();
		}
		ClientTickEvents.END_CLIENT_TICK.register(this::tick);
	}

	// ------------------------------------------------------------------ scenarios

	private void defineScenarios() {
		// 1. Open flat ground: lays a fresh line (and leaves it for the next tests).
		add(new Scenario("flat", true, List.of(), 0.5, 0.5, 90, 0, true, false, 2400));
		// 2. Same trip again: the line from #1 is there -> should place ~nothing.
		add(new Scenario("rerun_same_line", false, List.of(), 0.5, 0.5, 90, 0, true, false, 2400));
		// 3. Back the other way with autoplace on -> should ride the line back.
		add(new Scenario("return_trip_autoplace", false, List.of(), 90.5, 0.5, 0, 0, true, false, 2400));
		// 4. Back again with autoplace off (ride-only).
		add(new Scenario("return_trip_rideonly", false, List.of(), 0.5, 0.5, 90, 0, false, false, 2400));

		// 5. A bent existing track (V shape) toward the target, autoplace on: riding it
		//    costs more distance than a straight new line but far fewer cushions.
		add(new Scenario("bent_track_autoplace", true, track(new int[][] {{2, 0}, {45, 14}, {90, 0}}),
				0.5, 0.5, 90, 0, true, false, 2400));
		// 6. A U-shaped track that first heads AWAY from the target, ride-only.
		add(new Scenario("u_track_rideonly", true, track(new int[][] {{1, 0}, {-15, 0}, {-15, -24}, {90, -24}, {90, 0}}),
				0.5, 0.5, 90, 0, false, false, 3600));

		// 7. A forest band (with vines) across the straight route.
		add(new Scenario("forest", true, forest(), 0.5, 0.5, 90, 0, true, false, 3600));

		// 8. Ocean with an ice peninsula pointing at the target that dead-ends 15 blocks
		//    short; the real way is around the south shore. No building blocks.
		add(new Scenario("iceberg_peninsula", true, iceberg(), 0.5, 0.5, 90, 0, true, false, 4800));

		// 9. A wide hill across the route: should go over, not around.
		add(new Scenario("mountain", true, mountain(), 0.5, 0.5, 90, 0, true, false, 3600));

		// 10. A deep trench with an existing 1-wide block bridge: use the bridge.
		add(new Scenario("trench_bridge", true, trench(), 0.5, 0.5, 90, 0, true, false, 3600));

		// 11. A low ceiling over the direct route: must not put the player's head in it.
		add(new Scenario("low_ceiling", true, List.of("fill 25 101 -3 60 101 3 minecraft:stone"),
				0.5, 0.5, 90, 0, true, false, 3600));

		// 12. Ride-only with nothing to ride: should stop promptly, not hang.
		add(new Scenario("rideonly_nothing", true, List.of(), 0.5, 0.5, 90, 0, false, false, 600));

		// 13. The hard iceberg: a long ice peninsula points straight at a target that is
		//     beyond render distance; the ocean reaches the north edge of the map, so
		//     the only way is back and along the far south shore. No building blocks.
		add(new Scenario("iceberg_far", true, icebergFar(), 0.5, 0.5, 175, 0, true, false, 9600));

		// 14. Dense jungle (mega jungle trees and jungle trees, full of vines).
		add(new Scenario("jungle", true, jungle(), 0.5, 0.5, 90, 0, true, false, 6000));

		// 15. A wall of trees across the whole map: there is no way around, only
		//     under the canopy between the trunks.
		add(new Scenario("tree_wall", true, treeWall(), 0.5, 0.5, 90, 0, true, false, 6000));

		// 16. A deep chasm across the map. A rock spur juts straight toward the target
		//     and dead-ends short of the far side; the only crossing is a land bridge
		//     25 blocks off to the side (i.e. back and around). No building blocks.
		add(new Scenario("chasm_spur", true, chasm(true), 0.5, 0.5, 90, 0, true, false, 6000));

		// 17. Same chasm with no bridge at all: the target is unreachable. It should
		//     stop at the near edge, not wander about laying cushions.
		add(new Scenario("unreachable", true, chasm(false), 0.5, 0.5, 90, 0, true, false, 3000));
	}

	private void applyFilter() {
		if (onlyFilter != null && !onlyFilter.isBlank()) {
			List<String> keep = List.of(onlyFilter.split(","));
			// A real-world filter like "jungle" keeps jungle_out, jungle_back, jungle_rideonly.
			scenarios.removeIf(s -> keep.stream().noneMatch(k -> s.name.equals(k) || s.name.startsWith(k + "_")));
		}
	}

	// ------------------------------------------------------------ real-world trips

	record BiomeGroup(String name, List<ResourceKey<Biome>> biomes) {
	}

	static final List<BiomeGroup> GROUPS = List.of(
			new BiomeGroup("plains", List.of(Biomes.PLAINS, Biomes.SUNFLOWER_PLAINS)),
			new BiomeGroup("forest", List.of(Biomes.FOREST, Biomes.FLOWER_FOREST, Biomes.BIRCH_FOREST)),
			new BiomeGroup("dark_forest", List.of(Biomes.DARK_FOREST)),
			new BiomeGroup("jungle", List.of(Biomes.JUNGLE, Biomes.BAMBOO_JUNGLE)),
			new BiomeGroup("taiga", List.of(Biomes.TAIGA, Biomes.OLD_GROWTH_SPRUCE_TAIGA, Biomes.OLD_GROWTH_PINE_TAIGA)),
			new BiomeGroup("swamp", List.of(Biomes.SWAMP, Biomes.MANGROVE_SWAMP)),
			new BiomeGroup("river", List.of(Biomes.RIVER)),
			new BiomeGroup("frozen_ocean", List.of(Biomes.FROZEN_OCEAN, Biomes.DEEP_FROZEN_OCEAN)),
			new BiomeGroup("mountains", List.of(Biomes.WINDSWEPT_HILLS, Biomes.STONY_PEAKS, Biomes.JAGGED_PEAKS,
					Biomes.FROZEN_PEAKS, Biomes.SNOWY_SLOPES, Biomes.GROVE)));

	static final Set<String> WATER_GROUPS = Set.of("taiga", "swamp", "river", "frozen_ocean");

	/**
	 * Locates each biome group in the real world (nearest to spawn that isn't on top of
	 * an earlier one) and makes three trips across it: out with auto-place, straight back
	 * with auto-place (should ride the line it just laid), and out again ride-only.
	 */
	private void defineRealScenarios(Minecraft mc) {
		MinecraftServer srv = mc.getSingleplayerServer();
		ServerLevel lvl = srv.overworld();
		BlockPos spawn = srv.submit(() -> lvl.getRespawnData().pos()).join();
		List<BlockPos> used = new ArrayList<>();
		double[][] dirs = {{1, 0}, {0, 1}, {0.7071, 0.7071}, {1, -0.5}, {-0.5, 1}, {-1, 0}, {0, -1}, {0.7071, -0.7071}, {-0.7071, 0.7071}};
		int g = 0;
		for (BiomeGroup group : GROUPS) {
			BlockPos found = null;
			for (int attempt = 0; attempt < 6 && found == null; attempt++) {
				BlockPos origin = spawn.offset((attempt % 3) * 1500 * (attempt < 3 ? 1 : -1), 0, (attempt / 3) * 1500);
				var r = srv.submit(() -> lvl.findClosestBiome3d(h -> group.biomes.stream().anyMatch(h::is),
						origin.atY(64), 3000, 32, 64)).join();
				if (r == null) {
					continue;
				}
				BlockPos p = r.getFirst();
				if (used.stream().noneMatch(u -> u.distSqr(p.atY(u.getY())) < 400 * 400)) {
					found = p;
				}
			}
			if (found == null) {
				log("biome group " + group.name + ": not found, skipped");
				continue;
			}
			used.add(found);
			double dx = dirs[g % dirs.length][0], dz = dirs[g % dirs.length][1];
			double len = Math.hypot(dx, dz);
			dx /= len;
			dz /= len;
			g++;
			// The located point is the middle of the trip so the route crosses the biome.
			int ax = (int) Math.round(found.getX() - dx * TRIP / 2), az = (int) Math.round(found.getZ() - dz * TRIP / 2);
			int bx = (int) Math.round(found.getX() + dx * TRIP / 2), bz = (int) Math.round(found.getZ() + dz * TRIP / 2);
			int m = 48;
			int x0 = Math.min(ax, bx) - m, x1 = Math.max(ax, bx) + m, z0 = Math.min(az, bz) - m, z1 = Math.max(az, bz) + m;
			log(String.format(Locale.ROOT, "biome group %s at (%d,%d): trip (%d,%d) -> (%d,%d)", group.name,
					found.getX(), found.getZ(), ax, az, bx, bz));
			scenarios.add(new Scenario(group.name + "_out", true, List.of(), ax + 0.5, az + 0.5, bx, bz, true, false,
					8000, true, x0, z0, x1, z1));
			scenarios.add(new Scenario(group.name + "_back", false, List.of(), bx + 0.5, bz + 0.5, ax, az, true, false,
					8000, true, x0, z0, x1, z1));
			scenarios.add(new Scenario(group.name + "_rideonly", false, List.of(), ax + 0.5, az + 0.5, bx, bz, false,
					false, 8000, true, x0, z0, x1, z1));
			if (WATER_GROUPS.contains(group.name)) {
				// Crossing water needs building blocks (cushions can't sit on open water):
				// a parallel trip 48 blocks to the side, with 64 cobblestone to bridge.
				int ox = (int) Math.round(-dz * 48), oz = (int) Math.round(dx * 48);
				scenarios.add(new Scenario(group.name + "_bridge", true, List.of(), ax + ox + 0.5, az + oz + 0.5, bx + ox,
						bz + oz, true, true, 8000, true, x0 + Math.min(0, ox), z0 + Math.min(0, oz), x1 + Math.max(0, ox),
						z1 + Math.max(0, oz)));
			}
		}
	}

	/**
	 * A standable start spot near (x,z) on the real ground: prefers dry land that isn't
	 * a tree, returns {x, y, z} with y the first air block above the ground.
	 */
	private static int[] realStart(Minecraft mc, int x, int z) {
		MinecraftServer srv = mc.getSingleplayerServer();
		ServerLevel lvl = srv.overworld();
		return srv.submit(() -> {
			int[] fallback = null;
			for (int r = 0; r <= 24; r += 2) {
				for (int ox = -r; ox <= r; ox += 2) {
					for (int oz = -r; oz <= r; oz += 2) {
						if (Math.max(Math.abs(ox), Math.abs(oz)) != r) {
							continue;
						}
						int cx = x + ox, cz = z + oz;
						lvl.getChunk(cx >> 4, cz >> 4);
						int y = lvl.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, cx, cz);
						BlockState ground = lvl.getBlockState(new BlockPos(cx, y - 1, cz));
						if (fallback == null) {
							fallback = new int[] {cx, y, cz};
						}
						if (ground.getFluidState().isEmpty() && !ground.is(BlockTags.LOGS) && !ground.is(BlockTags.LEAVES)
								&& lvl.getBlockState(new BlockPos(cx, y + 1, cz)).isAir()) {
							return new int[] {cx, y, cz};
						}
					}
				}
			}
			return fallback;
		}).join();
	}

	private static List<String> chasm(boolean withWay) {
		List<String> c = new ArrayList<>();
		fillSplit(c, 20, 60, AZ0, 60, 99, AZ1, "minecraft:air");
		if (withWay) {
			fillSplit(c, 20, 60, -1, 52, 99, 1, "minecraft:stone");   // dead-end spur toward the target
			c.add("fill 20 99 -26 60 99 -24 minecraft:stone");          // the real crossing
		}
		return c;
	}

	/** fill split into vanilla-sized chunks (the per-command block limit is 32768). */
	private static void fillSplit(List<String> c, int x0, int y0, int z0, int x1, int y1, int z1, String block) {
		int ys = y1 - y0 + 1;
		int step = Math.max(1, (int) Math.floor(Math.sqrt(32768.0 / ys)));
		for (int x = x0; x <= x1; x += step) {
			for (int z = z0; z <= z1; z += step) {
				c.add("fill " + x + " " + y0 + " " + z + " " + Math.min(x1, x + step - 1) + " " + y1 + " "
						+ Math.min(z1, z + step - 1) + " " + block);
			}
		}
	}

	private static List<String> icebergFar() {
		List<String> c = new ArrayList<>();
		fillSplit(c, 12, 94, -48, 152, 94, AZ1, "minecraft:stone");
		fillSplit(c, 12, 95, -48, 152, 99, AZ1, "minecraft:water");
		fillSplit(c, 12, 99, -1, 125, 99, 1, "minecraft:packed_ice");
		return c;
	}

	private static List<String> jungle() {
		List<String> c = new ArrayList<>();
		for (int x = 28; x <= 64; x += 9) {
			for (int z = -54; z <= 54; z += 9) {
				c.add("place feature minecraft:mega_jungle_tree " + x + " " + SURF + " " + z);
			}
		}
		for (int x = 32; x <= 60; x += 9) {
			for (int z = -50; z <= 50; z += 9) {
				c.add("place feature minecraft:jungle_tree " + x + " " + SURF + " " + z);
			}
		}
		return c;
	}

	private static List<String> treeWall() {
		List<String> c = new ArrayList<>();
		for (int z = AZ0 + 1; z <= AZ1 - 1; z += 3) {
			c.add("place feature minecraft:oak " + 45 + " " + SURF + " " + z);
			c.add("place feature minecraft:swamp_oak " + 49 + " " + SURF + " " + (z + 1));
		}
		return c;
	}

	private void add(Scenario s) {
		scenarios.add(s);
	}

	/** Summons cushions every ~3 blocks along the given polyline (x,z) at surface height. */
	private static List<String> track(int[][] pts) {
		List<String> cmds = new ArrayList<>();
		Set<Long> seen = new HashSet<>();
		for (int i = 0; i + 1 < pts.length; i++) {
			double x0 = pts[i][0], z0 = pts[i][1], x1 = pts[i + 1][0], z1 = pts[i + 1][1];
			double len = Math.hypot(x1 - x0, z1 - z0);
			int n = Math.max(1, (int) Math.ceil(len / 3.0));
			for (int k = 0; k <= n; k++) {
				int x = (int) Math.round(x0 + (x1 - x0) * k / n);
				int z = (int) Math.round(z0 + (z1 - z0) * k / n);
				if (seen.add(BlockPos.asLong(x, 0, z))) {
					cmds.add(String.format(Locale.ROOT, "summon minecraft:cushion %.1f %d %.1f", x + 0.5, SURF, z + 0.5));
				}
			}
		}
		return cmds;
	}

	private static List<String> forest() {
		List<String> c = new ArrayList<>();
		String[] feats = {"minecraft:oak", "minecraft:swamp_oak", "minecraft:fancy_oak", "minecraft:birch",
				"minecraft:swamp_oak", "minecraft:oak"};
		int f = 0;
		for (int x = 30; x <= 60; x += 6) {
			for (int z = -18; z <= 18; z += 6) {
				int jz = z + ((x / 6) % 2 == 0 ? 0 : 3);
				c.add("place feature " + feats[f++ % feats.length] + " " + x + " " + SURF + " " + jz);
			}
		}
		return c;
	}

	private static List<String> iceberg() {
		List<String> c = new ArrayList<>();
		// basin x 15..75, z -12..45, water y95..99 on a stone bed at y94
		c.add("fill 15 94 -12 75 94 45 minecraft:stone");
		c.add("fill 15 95 -12 75 99 45 minecraft:water");
		// ice peninsula from the start shore toward the target, ending at x=60
		c.add("fill 15 99 -1 60 99 1 minecraft:packed_ice");
		return c;
	}

	private static List<String> mountain() {
		List<String> c = new ArrayList<>();
		// stepped hill 12 high spanning x 25..65 and the whole arena width (no way around)
		for (int h = 0; h < 12; h++) {
			int x0 = 25 + h * 2, x1 = 65 - h * 2;
			if (x0 > x1) {
				break;
			}
			c.add("fill " + x0 + " " + (SURF + h) + " " + AZ0 + " " + x1 + " " + (SURF + h) + " " + (AZ0 + 31) + " minecraft:grass_block");
			c.add("fill " + x0 + " " + (SURF + h) + " " + (AZ0 + 32) + " " + x1 + " " + (SURF + h) + " " + AZ1 + " minecraft:grass_block");
		}
		return c;
	}

	private static List<String> trench() {
		List<String> c = new ArrayList<>();
		// trench x 35..55 across the whole arena, 10 deep
		for (int z = AZ0; z <= AZ1; z += 32) {
			c.add("fill 35 90 " + z + " 55 99 " + Math.min(AZ1, z + 31) + " minecraft:air");
		}
		c.add("fill 35 99 0 55 99 0 minecraft:stone"); // existing 1-wide bridge at surface level
		return c;
	}

	// ----------------------------------------------------------------------- tick

	private void tick(Minecraft mc) {
		globalTicks++;
		try {
			switch (phase) {
				case WAIT_TITLE -> {
					if (mc.gui.screen() instanceof TitleScreen) {
						log("creating test world");
						LevelSettings ls = new LevelSettings("fcltest", GameType.SURVIVAL,
								new LevelSettings.DifficultySettings(Difficulty.PEACEFUL, false, false), true,
								WorldDataConfiguration.DEFAULT);
						if (REAL) {
							log("creating real world, seed " + SEED);
							mc.createWorldOpenFlows().createFreshLevel("fcltest-real" + System.currentTimeMillis(), ls,
									new WorldOptions(SEED, true, false), WorldPresets::createNormalWorldDimensions, mc.gui.screen());
						} else {
							mc.createWorldOpenFlows().createFreshLevel("fcltest" + System.currentTimeMillis(), ls,
									WorldOptions.testWorldWithRandomSeed(), WorldPresets::createTestWorldDimensions, mc.gui.screen());
						}
						phase = Phase.WAIT_WORLD;
						wait = 0;
					}
				}
				case WAIT_WORLD -> {
					if (mc.player != null && mc.level != null && mc.getSingleplayerServer() != null && mc.gui.screen() == null) {
						if (++wait > 60) {
							server(mc, "time set noon");
							server(mc, "weather clear");
							server(mc, "gamerule doDaylightCycle false");
							if (REAL) {
								defineRealScenarios(mc);
								applyFilter();
							} else {
								// Keep the whole arena loaded: /fill silently fails in unloaded chunks.
								server(mc, "forceload add " + (AX0 - 16) + " " + (AZ0 - 16) + " " + (AX1 + 16) + " " + (AZ1 + 16));
							}
							startScenario(mc);
						}
					}
				}
				case SETTLE -> {
					if (--wait <= 0) {
						beginTravel(mc);
					}
				}
				case TRAVEL -> travelTick(mc);
				case SNAP -> {
					if (--wait == 0) {
						net.minecraft.client.Screenshot.grab(mc, false);
						log("  screenshot taken for " + scenarios.get(idx).name);
					} else if (wait < -10) {
						idx++;
						startScenario(mc);
					}
				}
				default -> {
				}
			}
		} catch (Throwable t) {
			log("HARNESS ERROR: " + t);
			t.printStackTrace();
			finish(mc);
		}
		if (globalTicks > 20 * 60 * 240) {
			log("HARNESS GLOBAL TIMEOUT");
			finish(mc);
		}
	}

	private void startScenario(Minecraft mc) {
		if (idx >= scenarios.size()) {
			finish(mc);
			return;
		}
		Scenario s = scenarios.get(idx);
		log("=== scenario " + s.name + " ===");
		String p = mc.player.getName().getString();
		server(mc, "ride " + p + " dismount");
		if (s.real) {
			if (s.reset) {
				// New location: keep its whole box loaded so every cushion placed on the
				// trip can be counted on the server, wherever the player is by then.
				server(mc, "forceload remove all");
				server(mc, "forceload add " + s.x0 + " " + s.z0 + " " + s.x1 + " " + s.z1);
			}
		} else if (s.reset) {
			resetArena(mc);
		}
		for (String cmd : s.build) {
			server(mc, cmd);
		}
		server(mc, "gamemode survival " + p);
		server(mc, "clear " + p);
		server(mc, "give " + p + " minecraft:white_cushion 640");
		if (s.blocks) {
			server(mc, "give " + p + " minecraft:cobblestone 64");
		}
		server(mc, "effect give " + p + " minecraft:resistance infinite 255 true");
		server(mc, "effect give " + p + " minecraft:saturation infinite 255 true");
		double sx = s.sx, sz = s.sz;
		if (s.real && s.name.endsWith("_back") && lastEnd != null) {
			// The way back starts exactly where the trip out ended, like a player turning round.
			// (Water breathing while chunks settle; cleared when travel starts.)
			server(mc, "effect give " + p + " minecraft:water_breathing infinite 0 true");
			sx = lastEnd.x;
			sz = lastEnd.z;
			startY = (int) Math.ceil(lastEnd.y - 0.01);
			log(String.format(Locale.ROOT, "  start where the trip out ended (%.1f,%.1f,%.1f)", lastEnd.x, lastEnd.y, lastEnd.z));
		} else if (s.real) {
			server(mc, "effect give " + p + " minecraft:water_breathing infinite 0 true");
			int[] st = realStart(mc, (int) Math.floor(s.sx), (int) Math.floor(s.sz));
			sx = st[0] + 0.5;
			sz = st[2] + 0.5;
			startY = st[1];
			log(String.format(Locale.ROOT, "  start (%d,%d,%d) ground=%s", st[0], st[1], st[2],
					block(mc, new BlockPos(st[0], st[1] - 1, st[2])).getBlock()));
		} else {
			server(mc, "effect give " + p + " minecraft:water_breathing infinite 0 true");
			startY = SURF;
		}
		server(mc, String.format(Locale.ROOT, "tp %s %.2f %d %.2f 0 0", p, sx, startY, sz));
		server(mc, "effect give " + p + " minecraft:instant_health 1 10 true"); // full health for each trip
		phase = Phase.SETTLE;
		wait = s.real ? 300 : 80;
	}

	private void resetArena(Minecraft mc) {
		// /kill can be refused by cushions (Cushion.isBreakingDeniedFor), so also
		// send them below the world, which removes them unconditionally.
		server(mc, "kill @e[type=minecraft:cushion]");
		server(mc, "tp @e[type=minecraft:cushion] 0 -500 0");
		server(mc, "kill @e[type=minecraft:item]");
		for (int x = AX0; x <= AX1; x += 32) {
			for (int z = AZ0; z <= AZ1; z += 32) {
				int x1 = Math.min(AX1, x + 31), z1 = Math.min(AZ1, z + 31);
				server(mc, "fill " + x + " 100 " + z + " " + x1 + " 130 " + z1 + " minecraft:air");
				server(mc, "fill " + x + " 85 " + z + " " + x1 + " 98 " + z1 + " minecraft:stone");
				server(mc, "fill " + x + " 99 " + z + " " + x1 + " 99 " + z1 + " minecraft:grass_block");
			}
		}
	}

	static final boolean PROBE = System.getenv("FCLTEST_PROBE") != null;

	/** Probe mode: just time one plan from the start (normal budget, then a huge one). */
	private void probe(Minecraft mc, Scenario s) {
		var pl = mc.player;
		net.minecraft.world.phys.Vec3 start = pl.position();
		for (long budget : new long[] {-1, 20_000_000_000L}) {
			dev.tggamesyt.client.CushionPathfinder.budgetOverrideNanos = budget;
			dev.tggamesyt.client.CushionPathfinder.budgetFactor = dev.tggamesyt.client.CushionPathfinder.MAX_BUDGET_FACTOR;
			long t0 = System.nanoTime();
			List<net.minecraft.world.phys.Vec3> path = dev.tggamesyt.client.CushionPathfinder.plan(mc.level, start,
					dev.tggamesyt.client.CushionNav.DEFAULT_SEATED_EYE, s.tx + 0.5, s.tz + 0.5, pl.entityInteractionRange(),
					pl.blockInteractionRange(), false, s.autoPlace, new HashSet<>(), new ArrayList<>());
			double ms = (System.nanoTime() - t0) / 1e6;
			var end = path == null ? null : path.get(path.size() - 1);
			log(String.format(Locale.ROOT,
					"PROBE %-20s budget=%s %.0f ms expanded=%d nodes=%d checks=%d truncated=%s path=%s end=%s dEnd=%.0f",
					s.name, budget < 0 ? "normal" : "20s", ms, dev.tggamesyt.client.CushionPathfinder.lastExpansions,
					dev.tggamesyt.client.CushionPathfinder.lastNodes, dev.tggamesyt.client.CushionPathfinder.lastChecks,
					dev.tggamesyt.client.CushionPathfinder.lastTruncated, path == null ? "null" : path.size(), end,
					end == null ? -1 : Math.hypot(end.x - s.tx - 0.5, end.z - s.tz - 0.5)));
		}
		dev.tggamesyt.client.CushionPathfinder.budgetOverrideNanos = -1;
		if (System.getenv("FCLTEST_MAP") != null) {
			log("  map around start (target is " + (s.tx - (int) Math.floor(start.x)) + "," + (s.tz - (int) Math.floor(start.z))
					+ " away):" + dev.tggamesyt.client.CushionPathfinder.map(mc.level, start, 40,
							dev.tggamesyt.client.CushionNav.DEFAULT_SEATED_EYE));
		}
	}

	private void beginTravel(Minecraft mc) {
		Scenario s = scenarios.get(idx);
		if (PROBE) {
			probe(mc, s);
			idx++;
			startScenario(mc);
			return;
		}
		CushionTravelManager m = FastCushionLineClient.manager;
		m.config().setAutoPlace(s.autoPlace);
		m.config().setBreakBehind(false);
		m.config().setShowPath(true);
		before = cushionIds(mc, s);
		int expected = (int) s.build.stream().filter(c -> c.startsWith("summon minecraft:cushion")).count();
		if (s.reset && before.size() != expected) {
			StringBuilder sb = new StringBuilder();
			for (Cushion c : allCushions(mc, s)) {
				sb.append(String.format(Locale.ROOT, " (%.1f,%.1f,%.1f)", c.position().x, c.position().y, c.position().z));
			}
			log("  WARNING: " + before.size() + " cushions present before travel, expected " + expected + ":" + sb);
		}
		if (s.real) {
			// Real world: no water breathing while travelling, so the drowning safeguard
			// (and keeping the head out of water) is exercised too.
			server(mc, "effect clear " + mc.player.getName().getString() + " minecraft:water_breathing");
			server(mc, "effect give " + mc.player.getName().getString() + " minecraft:instant_health 1 10 true");
		}
		minY = maxY = mc.player.getY();
		minHealth = mc.player.getHealth();
		minAir = mc.player.getAirSupply();
		travelTicks = 0;
		m.setTarget(s.tx, s.tz);
		phase = Phase.TRAVEL;
	}

	private void travelTick(Minecraft mc) {
		Scenario s = scenarios.get(idx);
		CushionTravelManager m = FastCushionLineClient.manager;
		travelTicks++;
		minY = Math.min(minY, mc.player.getY());
		maxY = Math.max(maxY, mc.player.getY());
		minHealth = Math.min(minHealth, mc.player.getHealth());
		minAir = Math.min(minAir, mc.player.getAirSupply());
		boolean done = !m.isTraveling() && travelTicks > 2;
		if (travelTicks > s.timeout) {
			m.cancel();
			done = true;
		}
		if (done) {
			record(mc, s, travelTicks > s.timeout);
			// Top-down view of the route: spectator high above its midpoint, HUD hidden.
			String p = mc.player.getName().getString();
			double mx = (s.sx + s.tx) / 2.0, mz = (s.sz + s.tz) / 2.0;
			server(mc, "ride " + p + " dismount");
			server(mc, "gamemode spectator " + p);
			int camY = s.real ? (int) maxY + 110 : SURF + 70;
			server(mc, String.format(Locale.ROOT, "tp %s %.1f %d %.1f 0 90", p, mx, camY, mz));
			if (!mc.gui.hud.isHidden()) {
				mc.gui.hud.toggle();
			}
			phase = Phase.SNAP;
			wait = 70;
		}
	}

	// ---------------------------------------------------------------- measurement

	private void record(Minecraft mc, Scenario s, boolean timedOut) {
		Vec3 p = mc.player.position();
		lastEnd = mc.player.getVehicle() != null ? mc.player.getVehicle().position() : p;
		double dist = Math.hypot(p.x - (s.tx + 0.5), p.z - (s.tz + 0.5));
		List<Cushion> placed = new ArrayList<>();
		for (Cushion c : allCushions(mc, s)) {
			if (!before.contains(c.getUUID())) {
				placed.add(c);
			}
		}
		int onTree = 0, headBlocked = 0, maxCluster = 0;
		StringBuilder bad = new StringBuilder();
		for (Cushion c : placed) {
			BlockPos cell = BlockPos.containing(c.position());
			BlockState below = block(mc, BlockPos.containing(c.position().x, c.position().y - 0.05, c.position().z));
			BlockState in = block(mc, cell);
			if (below.is(BlockTags.LEAVES) || below.is(BlockTags.LOGS) || in.is(BlockTags.CLIMBABLE)
					|| below.is(BlockTags.CLIMBABLE)) {
				onTree++;
				bad.append(String.format(Locale.ROOT, " TREE@(%.1f,%.1f,%.1f) on=%s in=%s", c.position().x,
						c.position().y, c.position().z, below.getBlock(), in.getBlock()));
			}
			if (suffocates(mc, cell.above())) {
				headBlocked++;
				bad.append(String.format(Locale.ROOT, " HEAD@(%.1f,%.1f,%.1f)", c.position().x, c.position().y, c.position().z));
			}
			int cluster = 0;
			for (Cushion o : placed) {
				Vec3 a = c.position(), b = o.position();
				if (Math.abs(a.x - b.x) <= 2.01 && Math.abs(a.z - b.z) <= 2.01 && Math.abs(a.y - b.y) <= 1.01) {
					cluster++;
				}
			}
			maxCluster = Math.max(maxCluster, cluster);
		}
		String reason = timedOut ? "TIMEOUT" : FastCushionLineClient.manager.lastStopReason();
		double straight = Math.hypot(s.sx - (s.tx + 0.5), s.sz - (s.tz + 0.5));
		String line = String.format(Locale.ROOT,
				"RESULT %-22s arrived=%-5s placed=%3d dist=%6.1f/%.0f ticks=%5d pileUp=%2d onTree=%d headBlocked=%d y=[%.0f..%.0f] minHp=%.0f minAir=%d reason=%s",
				s.name, dist <= 2.5 || reason.startsWith("arrived"), placed.size(), dist, straight, travelTicks, maxCluster, onTree, headBlocked, minY, maxY,
				minHealth, minAir, reason);
		log(line);
		if (bad.length() > 0) {
			log("  VIOLATIONS:" + bad);
		}
		StringBuilder pts = new StringBuilder("  placed:");
		placed.sort((a, b) -> Double.compare(a.position().x, b.position().x));
		for (Cushion c : placed) {
			pts.append(String.format(Locale.ROOT, " (%.0f,%.1f,%.0f)", c.position().x - 0.5, c.position().y, c.position().z - 0.5));
		}
		log(pts.toString());
	}

	private Set<UUID> cushionIds(Minecraft mc, Scenario sc) {
		Set<UUID> ids = new HashSet<>();
		for (Cushion c : allCushions(mc, sc)) {
			ids.add(c.getUUID());
		}
		return ids;
	}

	/**
	 * Every cushion in the arena, read on the integrated SERVER: the client only
	 * tracks entities near the player, so counting client-side misses cushions far
	 * behind the end of a long trip.
	 */
	private List<Cushion> allCushions(Minecraft mc, Scenario sc) {
		MinecraftServer s = mc.getSingleplayerServer();
		return s.submit(() -> new ArrayList<>(s.overworld().getEntitiesOfClass(Cushion.class,
				new AABB(sc.x0 - 16, -64, sc.z0 - 16, sc.x1 + 16, 320, sc.z1 + 16)))).join();
	}

	/** Block state read on the server too (the client may not have far chunks). */
	private static BlockState block(Minecraft mc, BlockPos pos) {
		MinecraftServer s = mc.getSingleplayerServer();
		return s.submit(() -> s.overworld().getBlockState(pos)).join();
	}

	private static boolean suffocates(Minecraft mc, BlockPos pos) {
		MinecraftServer s = mc.getSingleplayerServer();
		return s.submit(() -> s.overworld().getBlockState(pos).isSuffocating(s.overworld(), pos)).join();
	}

	// ------------------------------------------------------------------- helpers

	private static void server(Minecraft mc, String cmd) {
		MinecraftServer s = mc.getSingleplayerServer();
		s.execute(() -> s.getCommands().performPrefixedCommand(s.createCommandSourceStack().withSuppressedOutput(), cmd));
	}

	private void log(String line) {
		System.out.println("[FCLTEST] " + line);
		out.append(line).append('\n');
		try {
			Files.writeString(Path.of("fcltest-results.txt"), out.toString());
		} catch (IOException ignored) {
		}
	}

	private void finish(Minecraft mc) {
		if (phase == Phase.DONE) {
			return;
		}
		phase = Phase.DONE;
		log("DONE");
		mc.stop();
	}
}

package fcltest;

import dev.tggamesyt.client.CushionTravelManager;
import dev.tggamesyt.client.FastCushionLineClient;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.decoration.Cushion;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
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

	record Scenario(String name, boolean reset, List<String> build, double sx, double sz, int tx, int tz,
			boolean autoPlace, boolean blocks, int timeout) {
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

	@Override
	public void onInitializeClient() {
		defineScenarios();
		String only = System.getenv("FCLTEST_ONLY");
		if (only != null && !only.isBlank()) {
			Set<String> keep = Set.of(only.split(","));
			scenarios.removeIf(s -> !keep.contains(s.name));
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
						mc.createWorldOpenFlows().createFreshLevel("fcltest" + System.currentTimeMillis(),
								new LevelSettings("fcltest", GameType.SURVIVAL,
										new LevelSettings.DifficultySettings(Difficulty.PEACEFUL, false, false), true,
										WorldDataConfiguration.DEFAULT),
								WorldOptions.testWorldWithRandomSeed(), WorldPresets::createTestWorldDimensions, mc.gui.screen());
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
							// Keep the whole arena loaded: /fill silently fails in unloaded chunks.
							server(mc, "forceload add " + (AX0 - 16) + " " + (AZ0 - 16) + " " + (AX1 + 16) + " " + (AZ1 + 16));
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
		if (globalTicks > 20 * 60 * 90) {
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
		if (s.reset) {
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
		server(mc, "effect give " + p + " minecraft:water_breathing infinite 0 true");
		server(mc, String.format(Locale.ROOT, "tp %s %.2f %d %.2f 0 0", p, s.sx, SURF, s.sz));
		phase = Phase.SETTLE;
		wait = 80;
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

	private void beginTravel(Minecraft mc) {
		Scenario s = scenarios.get(idx);
		CushionTravelManager m = FastCushionLineClient.manager;
		m.config().setAutoPlace(s.autoPlace);
		m.config().setBreakBehind(false);
		m.config().setShowPath(true);
		before = cushionIds(mc);
		int expected = (int) s.build.stream().filter(c -> c.startsWith("summon minecraft:cushion")).count();
		if (s.reset && before.size() != expected) {
			StringBuilder sb = new StringBuilder();
			for (Cushion c : allCushions(mc)) {
				sb.append(String.format(Locale.ROOT, " (%.1f,%.1f,%.1f)", c.position().x, c.position().y, c.position().z));
			}
			log("  WARNING: " + before.size() + " cushions present before travel, expected " + expected + ":" + sb);
		}
		minY = maxY = mc.player.getY();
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
			server(mc, String.format(Locale.ROOT, "tp %s %.1f %d %.1f 0 90", p, mx, SURF + 70, mz));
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
		double dist = Math.hypot(p.x - (s.tx + 0.5), p.z - (s.tz + 0.5));
		List<Cushion> placed = new ArrayList<>();
		for (Cushion c : allCushions(mc)) {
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
				if (Math.abs(a.x - b.x) <= 2.01 && Math.abs(a.z - b.z) <= 2.01 && Math.abs(a.y - b.y) <= 3.01) {
					cluster++;
				}
			}
			maxCluster = Math.max(maxCluster, cluster);
		}
		String reason = timedOut ? "TIMEOUT" : FastCushionLineClient.manager.lastStopReason();
		String line = String.format(Locale.ROOT,
				"RESULT %-22s arrived=%-5s placed=%3d dist=%6.1f ticks=%5d maxIn5x5=%2d onTree=%d headBlocked=%d y=[%.0f..%.0f] reason=%s",
				s.name, dist <= 2.5, placed.size(), dist, travelTicks, maxCluster, onTree, headBlocked, minY, maxY, reason);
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

	private Set<UUID> cushionIds(Minecraft mc) {
		Set<UUID> ids = new HashSet<>();
		for (Cushion c : allCushions(mc)) {
			ids.add(c.getUUID());
		}
		return ids;
	}

	/**
	 * Every cushion in the arena, read on the integrated SERVER: the client only
	 * tracks entities near the player, so counting client-side misses cushions far
	 * behind the end of a long trip.
	 */
	private List<Cushion> allCushions(Minecraft mc) {
		MinecraftServer s = mc.getSingleplayerServer();
		return s.submit(() -> new ArrayList<>(s.overworld().getEntitiesOfClass(Cushion.class,
				new AABB(AX0 - 16, 60, AZ0 - 16, AX1 + 16, 160, AZ1 + 16)))).join();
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

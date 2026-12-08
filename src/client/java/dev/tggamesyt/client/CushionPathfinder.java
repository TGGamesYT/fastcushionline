package dev.tggamesyt.client;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.decoration.Cushion;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * A* search over cushion spots toward a {@code /fcl target}. Every legal spot is a
 * node and every hop within reach is an edge, so it can go up, down, sideways or
 * backwards to get around anything.
 *
 * <p><b>What counts as "done".</b> The search stops at the first node it pops
 * that is either at the target, or at the edge of the loaded world (next to chunks
 * the client hasn't loaded) — the only place a route can genuinely continue from.
 * Everything visible is searched, so a closed pocket — a spur, ledge or island
 * that points at the target but leads nowhere — is searched out and abandoned in
 * favour of the way that actually gets there, even when that way starts by
 * heading back. (Picking "the spot closest to the target" instead is what used to
 * walk it out onto those dead ends.) If nothing reachable gets to the target or
 * the edge, it falls back to the closest approach: a real end of the road, where
 * travel stops instead of wandering.</p>
 *
 * <p><b>Costs are cushions spent.</b> Placing a cushion costs 1; riding one that is
 * already there costs {@link #EXISTING_COST}, so an existing track is used even
 * when it's a good deal longer than a fresh straight line, and is only left where
 * continuing along it would genuinely cost more than placing a shortcut.</p>
 */
public final class CushionPathfinder {

	private static final int MAX_EXPANSIONS = 250000;
	// Wall-clock cap per search, so even a huge enclosed region can't stall a frame.
	private static final long MAX_NANOS = 120_000_000L;
	private static final int VERT_WINDOW = 5;
	private static final double ARRIVE_DIST = 1.0;
	private static final double PLACE_COST = 1.0;
	// Riding an existing cushion: no cushion spent, just a mount.
	private static final double EXISTING_COST = 0.25;
	// Bridging also spends a block and a second placement.
	private static final double BRIDGE_PENALTY = 0.5;
	// Surcharge per block dropped on a placed hop, so it prefers to bridge across a
	// small dip rather than dive in and climb back out. Charged once per drop (not
	// for every hop spent down there), so going down to the sea or a river and
	// across it is not punished. Climbing is free: hills and mountains are crossed,
	// not skirted. Trees are kept out by block type (CushionNav.isRoutable).
	private static final double DESCENT_PENALTY = 0.15;
	// A placed hop that can't be mounted the other way round (a big step up is in
	// reach, the same step down isn't: the seated eye is 1.4 above the cushion)
	// makes a line you can't ride back. Allowed, so cliffs are still climbed, but
	// a reversible way is preferred.
	private static final double ONE_WAY_PENALTY = 0.6;
	// Greedy weighting of the heuristic: open terrain is searched almost straight
	// to the goal instead of flooding the whole loaded area, while pockets that
	// lead nowhere are still searched out before being abandoned.
	private static final double H_WEIGHT = 1.4;
	// Existing cushions (in distinct columns) from which a search turns line-aware.
	private static final int LINE_AWARE_MIN = 4;

	// Estimated cost per hop still needed from the edge of the loaded world to the
	// target (unknown ground: priced as placements, a touch above the optimistic
	// heuristic so a known route of the same length is preferred).
	private static final double UNKNOWN_HOP_COST = 1.1;
	// An edge of the loaded area only counts as a way on if it's no more than this
	// much farther from the target than the start: heading far off the other way on
	// the off-chance the land wraps round isn't what you want. Without one, travel
	// goes to the closest reachable approach (e.g. the shore) and stops there.
	private static final double MAX_EDGE_DETOUR = 48.0;
	// Extra cost (in cushions) of an edge that only leads back into chunks seen
	// earlier this trip: still possible (a dead end longer than render distance has
	// to be backed out of), but not preferred over unexplored ground.
	private static final double SEEN_EDGE_PENALTY = 15.0;
	// Commitment: an edge near the one the current route was already heading for is
	// this much cheaper, so two ways on of about equal cost don't make it flip-flop
	// between them as the view changes; it only switches for a clearly better way.
	private static final double COMMIT_BONUS = 20.0;
	private static final double COMMIT_RADIUS = 32.0;
	// How far below a column's surface a new cushion may go (overhangs, dips); deeper
	// is a cave or tunnel, which routes never build into.
	private static final int MAX_UNDER_SURFACE = 4;

	/** Whether the last {@link #plan} ran out of time/expansions before finishing. */
	public static boolean lastTruncated = false;
	/** Nodes expanded by the last {@link #plan} (for the debug trace). */
	public static int lastExpansions = 0;
	/** Debug/test: nodes created and block-level checks done by the last plan. */
	public static int lastNodes = 0, lastChecks = 0;
	/** Test hook: overrides the per-search time budget when positive. */
	public static long budgetOverrideNanos = -1;
	/** Multiplies the time budget (the caller raises it after a search ran out of time). */
	public static int budgetFactor = 1;
	public static final int MAX_BUDGET_FACTOR = 4;
	/** Test hook: when non-null, every 500th expanded node is described here. */
	public static StringBuilder searchSamples = null;
	/** At most this many cushions placed per trip within a 5x5 area on one level. */
	public static final int DENSITY_MAX = 3;
	// Existing cushions anywhere in the loaded area count (render distance <= ~16 chunks).
	private static final double EXISTING_RADIUS = 256.0;
	private static final int MAX_REL = 256;

	private CushionPathfinder() {
	}

	/**
	 * One-shot search (runs to completion or the time budget). Travel itself uses
	 * {@link Search} directly so a big search can be spread over several ticks.
	 *
	 * @param deadEnds cells to avoid this trip (packed {@link BlockPos#asLong}); may be null
	 * @return positions from {@code start} (index 0) to the chosen goal, or null if
	 *         no reachable spot gets any closer to the target than {@code start}.
	 */
	public static List<Vec3> plan(Level level, Vec3 start, Vec3 eyeOffset, double targetX, double targetZ,
			double entityRange, double blockRange, boolean allowBridge, boolean placementAllowed,
			Set<Long> deadEnds, List<Vec3> placedThisTrip) {
		Search s = new Search(level, start, eyeOffset, targetX, targetZ, entityRange, blockRange, allowBridge,
				placementAllowed, deadEnds, placedThisTrip, null);
		s.run(budgetOverrideNanos > 0 ? budgetOverrideNanos : MAX_NANOS * Math.max(1, budgetFactor));
		lastTruncated = !s.finished();
		lastExpansions = s.expansions();
		lastNodes = s.nodes.size();
		lastChecks = s.routableMemo.size();
		return s.result(budgetFactor >= MAX_BUDGET_FACTOR);
	}

	/**
	 * A resumable A* search: {@link #run} continues where the last call stopped, so
	 * the caller can give it a slice of time each tick instead of one long stall.
	 * The level is read live on every slice (chunks that load meanwhile are used).
	 */
	public static final class Search {
		private final Level level;
		private final Vec3 start;
		private final Vec3 eyeOffset;
		private final double targetX, targetZ;
		private final double entityRange, placeRange, hop;
		private final int reach;
		private final int startBx, startBy, startBz;
		private final double startDist;
		private final boolean allowBridge, placementAllowed;
		private final Set<Long> deadEnds;
		private final List<Vec3> placedThisTrip;
		private final Set<Long> seenChunks;
		private Vec3 committedGoal;
		private double maxEdgeDist;

		private final Map<Long, List<Double>> existingCol = new HashMap<>();
		private final Map<Long, Node> nodes = new HashMap<>();
		// Ties (common: along a straight run f barely changes) go to the deeper node.
		private final PriorityQueue<Node> open = new PriorityQueue<>(
				(a, b) -> Double.compare(a.f - 1e-3 * a.g, b.f - 1e-3 * b.g));
		private double hw = H_WEIGHT;
		private final Map<Long, Cell> columnMemo = new HashMap<>();
		private final Map<Long, Boolean> routableMemo = new HashMap<>();
		private final Map<Long, Boolean> chunkMemo = new HashMap<>();
		private final Node startNode;
		private Node goal;
		private Node closestClosed;
		private int expansions;
		private long nanosUsed;
		private boolean done;

		/**
		 * @param seenChunks chunks (packed x,z) seen earlier this trip; an edge that
		 *                   only leads back into them is priced as going back. May be null.
		 */
		public Search(Level level, Vec3 start, Vec3 eyeOffset, double targetX, double targetZ, double entityRange,
				double blockRange, boolean allowBridge, boolean placementAllowed, Set<Long> deadEnds,
				List<Vec3> placedThisTrip, Set<Long> seenChunks) {
			this.level = level;
			this.start = start;
			this.eyeOffset = eyeOffset;
			this.targetX = targetX;
			this.targetZ = targetZ;
			this.entityRange = entityRange;
			// Mounting an existing cushion only needs entity-interaction range; placing
			// also needs to reach the support block, so it uses the smaller of the two.
			this.placeRange = Math.min(entityRange, blockRange);
			this.hop = Math.max(1.0, entityRange);
			this.reach = Math.max(1, (int) Math.ceil(entityRange));
			this.startBx = Mth.floor(start.x);
			this.startBy = Mth.floor(start.y);
			this.startBz = Mth.floor(start.z);
			this.startDist = horiz(start, targetX, targetZ);
			this.maxEdgeDist = startDist + MAX_EDGE_DETOUR;
			this.allowBridge = allowBridge;
			this.placementAllowed = placementAllowed;
			this.deadEnds = deadEnds;
			this.placedThisTrip = placedThisTrip;
			this.seenChunks = seenChunks;

			// Existing cushions by column, at their actual height (slabs, paths, ...).
			for (Cushion c : CushionNav.cushionsWithin(level, start, EXISTING_RADIUS)) {
				if (!c.isAlive()) {
					continue;
				}
				int cx = Mth.floor(c.position().x);
				int cz = Mth.floor(c.position().z);
				existingCol.computeIfAbsent(col(cx, cz), k -> new ArrayList<>()).add(c.position().y);
			}
			// With existing cushions around, search without the greedy weighting: a
			// winding line (short or sideways hops at a quarter of the cost) then beats
			// a straight run of new placements whenever it really is cheaper, instead of
			// the greedy search finding the straight run first and stopping there.
			if (existingCol.size() >= LINE_AWARE_MIN) {
				hw = 1.0;
			}
			startNode = new Node(start);
			startNode.g = 0;
			startNode.f = h(start);
			nodes.put(key(startBx, startBy, startBz), startNode);
			open.add(startNode);
		}

		public Vec3 start() {
			return start;
		}

		/** The edge the previous route was heading for (see {@link #COMMIT_BONUS}); may be null. */
		public Search commitTo(Vec3 goal) {
			this.committedGoal = goal;
			return this;
		}

		/**
		 * Caps how far from the target an edge may be, measured from where the whole
		 * trip started (so successive re-plans can't drift ever further away).
		 */
		public Search limitEdgeDistance(double tripStartDist) {
			this.maxEdgeDist = Math.min(maxEdgeDist, tripStartDist + MAX_EDGE_DETOUR);
			return this;
		}

		/** Whether the found route ends at the edge of the loaded area (not the target). */
		public boolean endsAtEdge() {
			return goal != null && horiz(goal.pos, targetX, targetZ) > ARRIVE_DIST;
		}

		public boolean finished() {
			return done;
		}

		public int expansions() {
			return expansions;
		}

		public long nanosUsed() {
			return nanosUsed;
		}

		/** Searches for up to {@code budgetNanos} more; returns whether it has finished. */
		public boolean run(long budgetNanos) {
			if (done) {
				return true;
			}
			long t0 = System.nanoTime();
			long deadline = t0 + budgetNanos;
			int slice = 0;
			while (true) {
				if (open.isEmpty() || expansions >= MAX_EXPANSIONS) {
					done = true; // everything reachable searched: no goal
					break;
				}
				if ((++slice & 127) == 0 && System.nanoTime() >= deadline) {
					break; // out of time for now
				}
				Node cur = open.poll();
				if (cur.terminal) {
					// The cheapest way on, all told, leaves the loaded area from here.
					goal = cur.parent;
					done = true;
					break;
				}
				if (cur.closed) {
					continue;
				}
				cur.closed = true;
				expansions++;
				if (searchSamples != null && (expansions % 500 == 1 || expansions < 30)) {
					searchSamples.append(String.format(java.util.Locale.ROOT, "\n  #%d (%.1f,%.1f,%.1f) g=%.2f f=%.2f d=%.1f",
							expansions, cur.pos.x, cur.pos.y, cur.pos.z, cur.g, cur.f, horiz(cur.pos, targetX, targetZ)));
				}
				if (cur != startNode) {
					double d = horiz(cur.pos, targetX, targetZ);
					if (d <= ARRIVE_DIST) {
						goal = cur;
						done = true;
						break;
					}
					if (d <= maxEdgeDist) {
						int edge = edgeKind(level, cur.pos, chunkMemo, seenChunks);
						if (edge != EDGE_NONE) {
							// At the edge of what's loaded: the route can go on from here,
							// at an estimated cost for the rest of the way (same weighting as
							// the heuristic, so it's compared fairly with known ground). An
							// edge that only leads back where we've already been this trip
							// costs extra, so it doesn't flip-flop as chunks behind unload.
							Node term = new Node(cur.pos);
							term.terminal = true;
							term.parent = cur;
							term.g = cur.g + hw * UNKNOWN_HOP_COST * d / hop
									+ (edge == EDGE_SEEN ? SEEN_EDGE_PENALTY : 0.0);
							if (committedGoal != null && horiz(cur.pos, committedGoal.x, committedGoal.z) <= COMMIT_RADIUS) {
								term.g = Math.max(cur.g, term.g - COMMIT_BONUS);
							}
							term.f = term.g;
							open.add(term);
						}
					}
					if (closestClosed == null
							|| cur.g + d / hop < closestClosed.g + horiz(closestClosed.pos, targetX, targetZ) / hop) {
						closestClosed = cur; // best estimated total so far (used if out of time)
					}
				}
				expand(cur);
			}
			nanosUsed += System.nanoTime() - t0;
			return done;
		}

		private void expand(Node cur) {
			Vec3 eye = cur.pos.add(eyeOffset);
			int cbx = Mth.floor(cur.pos.x);
			int cbz = Mth.floor(cur.pos.z);
			int curY = Mth.floor(cur.pos.y);
			for (int dx = -reach; dx <= reach; dx++) {
				for (int dz = -reach; dz <= reach; dz++) {
					if (dx == 0 && dz == 0) {
						continue;
					}
					int nbx = cbx + dx;
					int nbz = cbz + dz;
					if (Math.abs(nbx - startBx) > MAX_REL || Math.abs(nbz - startBz) > MAX_REL) {
						continue;
					}
					// Prefer an existing rideable cushion in this column; otherwise a
					// spot we could place on, if placing is allowed at all.
					Vec3 q;
					boolean existing;
					boolean bridged = false;
					Vec3 ex = nearestExistingInColumn(existingCol, nbx, nbz, cur.pos.y);
					if (ex != null && CushionNav.mountReachable(eye, ex, entityRange)
							&& CushionNav.isRideable(level, ex, eyeOffset)) {
						q = ex;
						existing = true;
					} else if (placementAllowed) {
						long memoKey = key(nbx, curY, nbz);
						Cell cell = columnMemo.get(memoKey);
						if (cell == null) {
							cell = computeCell(level, nbx, nbz, cur.pos.y, allowBridge, eyeOffset, routableMemo);
							columnMemo.put(memoKey, cell);
						}
						if (cell.pos == null || !CushionNav.mountReachable(eye, cell.pos, placeRange)) {
							continue;
						}
						if (crowded(placedThisTrip, cell.pos)) {
							continue; // the per-area limit: don't pile cushions up here
						}
						q = cell.pos;
						existing = false;
						bridged = cell.bridged;
					} else {
						continue;
					}
					int qy = Mth.floor(q.y);
					if (Math.abs(qy - startBy) > MAX_REL) {
						continue;
					}
					if (deadEnds != null && deadEnds.contains(BlockPos.asLong(nbx, qy, nbz))) {
						continue;
					}
					double step;
					if (existing) {
						step = EXISTING_COST;
					} else {
						step = PLACE_COST + (bridged ? BRIDGE_PENALTY : 0.0)
								+ DESCENT_PENALTY * Math.max(0.0, cur.pos.y - q.y);
						if (!CushionNav.mountReachable(q.add(eyeOffset), cur.pos, entityRange)) {
							step += ONE_WAY_PENALTY;
						}
					}
					long k = key(nbx, qy, nbz);
					double ng = cur.g + step;
					Node nb = nodes.get(k);
					if (nb == null) {
						nb = new Node(q);
						nodes.put(k, nb);
					} else if (nb.closed || ng >= nb.g) {
						continue;
					}
					nb.g = ng;
					nb.parent = cur;
					nb.f = ng + h(q);
					open.add(nb);
				}
			}
		}

		/**
		 * The route found, from the start. If the search hasn't finished, a partial
		 * route to the most promising spot so far when {@code allowPartial}, else null.
		 * If it finished without reaching the target or a way on, the route to the
		 * reachable spot closest to the target (or null if that's where we are).
		 */
		public List<Vec3> result(boolean allowPartial) {
			Node end = goal;
			if (end == null && !done) {
				if (allowPartial && closestClosed != null
						&& horiz(closestClosed.pos, targetX, targetZ) < startDist - 0.5) {
					end = closestClosed;
				} else {
					return null;
				}
			}
			if (end == null) {
				double bestD = startDist - 0.5;
				for (Node n : nodes.values()) {
					if (n == startNode || n.parent == null) {
						continue;
					}
					double d = horiz(n.pos, targetX, targetZ);
					if (d < bestD) {
						bestD = d;
						end = n;
					}
				}
				if (end == null) {
					return null;
				}
			}
			List<Vec3> path = new ArrayList<>();
			for (Node n = end; n != null; n = n.parent) {
				path.add(n.pos);
			}
			Collections.reverse(path);
			return path;
		}

		/** Estimated remaining cost: hops still needed at full reach, priced as placements. */
		private double h(Vec3 p) {
			return hw * horiz(p, targetX, targetZ) / hop * PLACE_COST;
		}

		private long key(int bx, int by, int bz) {
			long rx = bx - startBx + MAX_REL;
			long ry = by - startBy + MAX_REL;
			long rz = bz - startBz + MAX_REL;
			return rx | (ry << 20) | (rz << 40);
		}
	}

	/**
	 * Debug: a top-down map around {@code c} (north up, one char per block): '#' a
	 * spot found at about c's height, '~' over water, 'T' column topped by a tree,
	 * '.' nothing usable, '?' chunk not known, 'S' the centre.
	 */
	public static String map(Level level, Vec3 c, int radius, Vec3 eyeOffset) {
		StringBuilder sb = new StringBuilder();
		int cx = Mth.floor(c.x), cz = Mth.floor(c.z);
		Map<Long, Boolean> memo = new HashMap<>();
		for (int z = cz - radius; z <= cz + radius; z++) {
			sb.append("\n   ");
			for (int x = cx - radius; x <= cx + radius; x++) {
				if (x == cx && z == cz) {
					sb.append('S');
					continue;
				}
				if (!chunkKnown(level, x >> 4, z >> 4, memo)) {
					sb.append('?');
					continue;
				}
				Cell cell = computeCell(level, x, z, c.y, false, eyeOffset);
				int top = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, x, z) - 1;
				var topState = level.getBlockState(new BlockPos(x, top, z));
				if (cell.pos != null) {
					sb.append(level.getFluidState(BlockPos.containing(cell.pos).below()).isEmpty() ? '#' : '~');
				} else if (CushionNav.isTreeBlock(topState)) {
					sb.append('T');
				} else if (!topState.getFluidState().isEmpty()) {
					sb.append('w');
				} else {
					sb.append('.');
				}
			}
		}
		return sb.toString();
	}

	/** Debug: why each neighbouring column of {@code start} is or isn't a usable next spot. */
	public static String explain(Level level, Vec3 start, Vec3 eyeOffset, double entityRange, double blockRange,
			boolean allowBridge, Set<Long> deadEnds) {
		double placeRange = Math.min(entityRange, blockRange);
		int reach = Math.max(1, (int) Math.ceil(entityRange));
		Vec3 eye = start.add(eyeOffset);
		StringBuilder sb = new StringBuilder();
		sb.append(String.format(java.util.Locale.ROOT, "eyeOff=(%.2f,%.2f,%.2f) range=%.2f/%.2f", eyeOffset.x,
				eyeOffset.y, eyeOffset.z, entityRange, blockRange));
		int sx = Mth.floor(start.x), sz = Mth.floor(start.z);
		for (int dx = -reach; dx <= reach; dx++) {
			for (int dz = -reach; dz <= reach; dz++) {
				if (dx == 0 && dz == 0) {
					continue;
				}
				int bx = sx + dx, bz = sz + dz;
				Cell c = computeCell(level, bx, bz, start.y, allowBridge, eyeOffset);
				sb.append(String.format(java.util.Locale.ROOT, "\n   [%d,%d] ", dx, dz));
				if (c.pos == null) {
					int base = Mth.floor(start.y + 0.5);
					sb.append("none:");
					for (int y = base - 2; y <= base + 2; y++) {
						Vec3 q = new Vec3(bx + 0.5, y, bz + 0.5);
						sb.append(String.format(java.util.Locale.ROOT, " y%d{%s sup=%s clr=%s tree=%s head=%s}", y,
								level.getBlockState(BlockPos.containing(q)).getBlock().getName().getString(),
								CushionNav.hasSupport(level, q), CushionNav.cellClear(level, q, false),
								CushionNav.onTree(level, q), CushionNav.headClear(level, q, eyeOffset)));
					}
				} else {
					boolean dead = deadEnds != null && deadEnds.contains(BlockPos.asLong(bx, Mth.floor(c.pos.y), bz));
					sb.append(String.format(java.util.Locale.ROOT, "y=%.2f bridged=%s reach=%s dead=%s", c.pos.y, c.bridged,
							CushionNav.mountReachable(eye, c.pos, placeRange), dead));
				}
			}
		}
		return sb.toString();
	}

	private static final int EDGE_NONE = 0, EDGE_NEW = 1, EDGE_SEEN = 2;

	/**
	 * Whether {@code p} is next to the edge of what the client actually knows: any
	 * column within a hop (plus a margin) lies in a chunk it hasn't received. Beyond
	 * render distance the client keeps a ring of placeholder chunks that report as
	 * present but hold only void air, so "has chunk" alone is not enough.
	 *
	 * @return EDGE_NONE; EDGE_NEW if some unknown chunk next to it was never seen this
	 *         trip; EDGE_SEEN if all of them were (they were loaded earlier and have
	 *         since unloaded behind us).
	 */
	private static int edgeKind(Level level, Vec3 p, Map<Long, Boolean> memo, Set<Long> seenChunks) {
		int x = Mth.floor(p.x);
		int z = Mth.floor(p.z);
		int r = 5;
		int[][] probes = {{x - r, z}, {x + r, z}, {x, z - r}, {x, z + r}, {x - r, z - r}, {x + r, z - r},
				{x - r, z + r}, {x + r, z + r}};
		int kind = EDGE_NONE;
		for (int[] pr : probes) {
			int cx = pr[0] >> 4, cz = pr[1] >> 4;
			if (!chunkKnown(level, cx, cz, memo)) {
				if (seenChunks == null || !seenChunks.contains(col(cx, cz))) {
					return EDGE_NEW;
				}
				kind = EDGE_SEEN;
			}
		}
		return kind;
	}

	/** Packs chunk (or column) coordinates the way {@code seenChunks} expects. */
	public static long chunkKey(int cx, int cz) {
		return col(cx, cz);
	}

	/** Whether the client has real data for chunk (cx, cz) (not missing, not a void placeholder). */
	static boolean chunkKnown(Level level, int cx, int cz, Map<Long, Boolean> memo) {
		long k = col(cx, cz);
		Boolean known = memo == null ? null : memo.get(k);
		if (known == null) {
			known = level.hasChunk(cx, cz) && !level.getChunk(cx, cz).isEmpty();
			if (memo != null) {
				memo.put(k, known);
			}
		}
		return known;
	}

	/** The best cushion spot in a column at a given height band, and whether it needs a bridge block. */
	private record Cell(Vec3 pos, boolean bridged) {
	}

	private static long col(int bx, int bz) {
		return (((long) bx & 0xFFFFFFFFL) << 32) | ((long) bz & 0xFFFFFFFFL);
	}

	private static Vec3 nearestExistingInColumn(Map<Long, List<Double>> cols, int bx, int bz, double preferredY) {
		List<Double> ys = cols.get(col(bx, bz));
		if (ys == null) {
			return null;
		}
		double bestDist = VERT_WINDOW + 0.5;
		Double bestY = null;
		for (double y : ys) {
			double d = Math.abs(y - preferredY);
			if (d < bestDist) {
				bestDist = d;
				bestY = y;
			}
		}
		return bestY == null ? null : new Vec3(bx + 0.5, bestY, bz + 0.5);
	}

	/**
	 * Whether placing at {@code pos} would be one too many this trip: {@link #DENSITY_MAX}
	 * already placed within a 5x5 area at about the same level. Stepping up or down a
	 * slope or cliff puts each cushion on a new level, so climbing isn't limited.
	 */
	public static boolean crowded(List<Vec3> placed, Vec3 pos) {
		if (placed == null) {
			return false;
		}
		int n = 0;
		for (Vec3 p : placed) {
			if (Math.abs(p.x - pos.x) <= 2.01 && Math.abs(p.z - pos.z) <= 2.01 && Math.abs(p.y - pos.y) <= 1.01) {
				if (++n >= DENSITY_MAX) {
					return true;
				}
			}
		}
		return false;
	}

	private static Cell computeCell(Level level, int bx, int bz, double preferredY, boolean allowBridge,
			Vec3 eyeOffset) {
		return computeCell(level, bx, bz, preferredY, allowBridge, eyeOffset, new HashMap<>());
	}

	private static Cell computeCell(Level level, int bx, int bz, double preferredY, boolean allowBridge,
			Vec3 eyeOffset, Map<Long, Boolean> routableMemo) {
		// Routable spots only: never a tree, never where the seated player would
		// suffocate. A column topped by a tree keeps looking for the ground under it.
		// Same order as CushionNav.findSurfaceInColumn (closest height first, lower on
		// ties), but each block-level check is done once per search.
		int base = Mth.floor(preferredY + 0.5);
		// Stay on the surface: never build down into caves or tunnels (a spot more than
		// a few blocks under the column's top solid/water block — leaves don't count,
		// so the ground under trees is fine, as are overhangs and shallow dips).
		int minY = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, bx, bz)
				- MAX_UNDER_SURFACE;
		for (int radius = 0; radius <= VERT_WINDOW; radius++) {
			for (int sign = -1; sign <= 1; sign += 2) {
				if (radius == 0 && sign == 1) {
					continue;
				}
				int y = base + sign * radius;
				if (y < minY) {
					continue;
				}
				long k = BlockPos.asLong(bx, y, bz);
				Boolean ok = routableMemo.get(k);
				if (ok == null) {
					ok = CushionNav.isRoutable(level, new Vec3(bx + 0.5, y, bz + 0.5), false, eyeOffset);
					routableMemo.put(k, ok);
				}
				if (ok) {
					return new Cell(new Vec3(bx + 0.5, y, bz + 0.5), false);
				}
			}
		}
		if (allowBridge) {
			Vec3 bridge = CushionNav.findBridgeCellInColumn(level, bx, bz, preferredY, VERT_WINDOW, false, eyeOffset);
			if (bridge != null && bridge.y >= minY) {
				return new Cell(bridge, true);
			}
		}
		return new Cell(null, false);
	}

	private static double horiz(Vec3 p, double x, double z) {
		double dx = p.x - x;
		double dz = p.z - z;
		return Math.sqrt(dx * dx + dz * dz);
	}


	private static final class Node {
		final Vec3 pos;
		double g = Double.MAX_VALUE;
		double f;
		Node parent;
		boolean closed;
		boolean terminal;

		Node(Vec3 pos) {
			this.pos = pos;
		}
	}
}

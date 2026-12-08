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
	// Surcharge per hop for every block a placed spot sits below the start height,
	// so it bridges across a dip rather than diving into it and climbing back out.
	// Climbing is free: hills and mountains are crossed, not skirted. Trees are kept
	// out by block type (see CushionNav.isRoutable), not by height.
	private static final double DESCENT_PENALTY = 0.4;
	// Existing cushions anywhere in the loaded area count (render distance <= ~16 chunks).
	private static final double EXISTING_RADIUS = 256.0;
	private static final int MAX_REL = 256;

	private CushionPathfinder() {
	}

	/**
	 * @param deadEnds cells to avoid this trip (packed {@link BlockPos#asLong}); may be null
	 * @return positions from {@code start} (index 0) to the chosen goal, or null if
	 *         no reachable spot gets any closer to the target than {@code start}.
	 */
	public static List<Vec3> plan(Level level, Vec3 start, Vec3 eyeOffset, double targetX, double targetZ,
			double entityRange, double blockRange, boolean allowBridge, boolean placementAllowed,
			Set<Long> deadEnds) {
		// Mounting an existing cushion only needs entity-interaction range; placing
		// also needs to reach the support block, so it uses the smaller of the two.
		double placeRange = Math.min(entityRange, blockRange);
		double hop = Math.max(1.0, entityRange);
		int reach = Math.max(1, (int) Math.ceil(entityRange));
		int startBx = Mth.floor(start.x);
		int startBy = Mth.floor(start.y);
		int startBz = Mth.floor(start.z);
		double startDist = horiz(start, targetX, targetZ);
		long deadline = System.nanoTime() + MAX_NANOS;

		// Existing cushions by column, at their actual height (slabs, paths, ...).
		Map<Long, List<Double>> existingCol = new HashMap<>();
		for (Cushion c : CushionNav.cushionsWithin(level, start, EXISTING_RADIUS)) {
			if (!c.isAlive()) {
				continue;
			}
			int cx = Mth.floor(c.position().x);
			int cz = Mth.floor(c.position().z);
			existingCol.computeIfAbsent(col(cx, cz), k -> new ArrayList<>()).add(c.position().y);
		}

		Map<Long, Node> nodes = new HashMap<>();
		PriorityQueue<Node> open = new PriorityQueue<>((a, b) -> Double.compare(a.f, b.f));
		Map<Long, Cell> columnMemo = new HashMap<>();
		Map<Long, Boolean> chunkMemo = new HashMap<>();

		Node startNode = new Node(start);
		startNode.g = 0;
		startNode.f = h(start, targetX, targetZ, hop);
		nodes.put(key(startBx, startBy, startBz, startBx, startBy, startBz), startNode);
		open.add(startNode);

		Node goal = null;
		int expansions = 0;
		while (!open.isEmpty() && expansions < MAX_EXPANSIONS
				&& ((expansions & 255) != 0 || System.nanoTime() < deadline)) {
			Node cur = open.poll();
			if (cur.closed) {
				continue;
			}
			cur.closed = true;
			expansions++;

			if (cur != startNode) {
				double d = horiz(cur.pos, targetX, targetZ);
				if (d <= ARRIVE_DIST) {
					goal = cur;
					break;
				}
				if (nearUnloaded(level, cur.pos, chunkMemo)) {
					goal = cur; // at the edge of what's loaded: the route continues from here
					break;
				}
			}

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
						long memoKey = key(nbx, curY, nbz, startBx, startBy, startBz);
						Cell cell = columnMemo.get(memoKey);
						if (cell == null) {
							cell = computeCell(level, nbx, nbz, cur.pos.y, allowBridge, eyeOffset);
							columnMemo.put(memoKey, cell);
						}
						if (cell.pos == null || !CushionNav.mountReachable(eye, cell.pos, placeRange)) {
							continue;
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
					double step = existing ? EXISTING_COST
							: PLACE_COST + (bridged ? BRIDGE_PENALTY : 0.0) + DESCENT_PENALTY * Math.max(0, startBy - qy);
					long k = key(nbx, qy, nbz, startBx, startBy, startBz);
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
					nb.f = ng + h(q, targetX, targetZ, hop);
					open.add(nb);
				}
			}
		}

		if (goal == null) {
			// Nothing reachable leaves the area (or the budget ran out): the best we
			// can do is the reachable spot closest to the target. If that's where we
			// already are, there's nowhere better to go.
			double bestD = startDist - 0.5;
			for (Node n : nodes.values()) {
				if (n == startNode || n.parent == null) {
					continue;
				}
				double d = horiz(n.pos, targetX, targetZ);
				if (d < bestD) {
					bestD = d;
					goal = n;
				}
			}
			if (goal == null) {
				return null;
			}
		}
		List<Vec3> path = new ArrayList<>();
		for (Node n = goal; n != null; n = n.parent) {
			path.add(n.pos);
		}
		Collections.reverse(path);
		return path;
	}

	/** Whether {@code p} is within a few blocks of a chunk the client hasn't loaded. */
	private static boolean nearUnloaded(Level level, Vec3 p, Map<Long, Boolean> memo) {
		int x = Mth.floor(p.x);
		int z = Mth.floor(p.z);
		int[][] probes = {{x - 4, z}, {x + 4, z}, {x, z - 4}, {x, z + 4}};
		for (int[] pr : probes) {
			int cx = pr[0] >> 4;
			int cz = pr[1] >> 4;
			long k = col(cx, cz);
			Boolean loaded = memo.get(k);
			if (loaded == null) {
				loaded = level.hasChunk(cx, cz);
				memo.put(k, loaded);
			}
			if (!loaded) {
				return true;
			}
		}
		return false;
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

	private static Cell computeCell(Level level, int bx, int bz, double preferredY, boolean allowBridge,
			Vec3 eyeOffset) {
		// Routable spots only: never a tree, never where the seated player would
		// suffocate. A column topped by a tree keeps looking for the ground under it.
		Vec3 q = CushionNav.findSurfaceInColumn(level, bx, bz, preferredY, VERT_WINDOW, false, eyeOffset);
		if (q != null) {
			return new Cell(q, false);
		}
		if (allowBridge) {
			Vec3 bridge = CushionNav.findBridgeCellInColumn(level, bx, bz, preferredY, VERT_WINDOW, false, eyeOffset);
			if (bridge != null) {
				return new Cell(bridge, true);
			}
		}
		return new Cell(null, false);
	}

	/** Estimated remaining cost: hops still needed at full reach, priced as placements. */
	private static double h(Vec3 p, double tx, double tz, double hop) {
		return horiz(p, tx, tz) / hop * PLACE_COST;
	}

	private static double horiz(Vec3 p, double x, double z) {
		double dx = p.x - x;
		double dz = p.z - z;
		return Math.sqrt(dx * dx + dz * dz);
	}

	private static long key(int bx, int by, int bz, int sbx, int sby, int sbz) {
		long rx = bx - sbx + MAX_REL;
		long ry = by - sby + MAX_REL;
		long rz = bz - sbz + MAX_REL;
		return rx | (ry << 20) | (rz << 40);
	}

	private static final class Node {
		final Vec3 pos;
		double g = Double.MAX_VALUE;
		double f;
		Node parent;
		boolean closed;

		Node(Vec3 pos) {
			this.pos = pos;
		}
	}
}

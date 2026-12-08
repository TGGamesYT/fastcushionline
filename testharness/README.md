# FastCushionLine test harness

End-to-end tests that run the real Minecraft 26.3 client, headless, with the mod
loaded. A small companion mod (`fcltest`, not shipped) creates a flat test world,
builds each scenario with server commands, runs `/fcl target` through the mod's
travel manager, measures the outcome on the integrated server and writes it to
`run/fcltest-results.txt`, plus a top-down screenshot per scenario in
`run/screenshots/`.

```
testharness/run-tests.sh                  # all scenarios
testharness/run-tests.sh flat,chasm_spur  # only these
FCL_DEBUG=1 testharness/run-tests.sh ...  # also trace every place/mount/plan to run/fcltest-game.log
```

Needs a GA JDK 25, Xvfb and Mesa (software OpenGL). The script starts Xvfb if no
`DISPLAY` is set.

Each result line reports whether it arrived, how many cushions it placed, why it
stopped, the most placed cushions in any 5×5 area (should never exceed 3), and any
cushion placed on a tree/vine or with the seated player's head in a block (both
should be 0).

| Scenario | What it checks |
| --- | --- |
| `flat` | Open ground: lays a straight line (and leaves it for the next three). |
| `rerun_same_line`, `return_trip_autoplace`, `return_trip_rideonly` | Reuses that line both ways, with and without auto-place — should place 0. |
| `bent_track_autoplace` | Stays on an existing bent track that still leads to the target instead of laying its own line. |
| `u_track_rideonly` | Without cushions, rides a track that first heads away from the target. |
| `forest`, `jungle`, `tree_wall` | Never uses trees/vines; goes around or under them (the wall can only be passed under the canopy). |
| `iceberg_peninsula`, `iceberg_far` | Ice spurs over water (cushions can sit on water in 26.3). |
| `chasm_spur` | A dead-end spur points at the target across a chasm; the real crossing is back and to the side. Should waste nothing on the spur. |
| `unreachable` | No way across: should stop at the edge, not wander. |
| `mountain` | Goes over a hill rather than around. |
| `trench_bridge` | Uses an existing bridge instead of diving into a trench. |
| `low_ceiling` | Never seats the player with their head in a block. |
| `rideonly_nothing` | Nothing to ride and nothing to place: stops at once. |

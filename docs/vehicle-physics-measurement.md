# Vehicle-count physics experiment

Run from Spark-Core with JDK 21:

```powershell
.\gradlew.bat --offline physicsMeasurementTest
.\gradlew.bat --offline physicsMeasurementTest '-PphysicsMeasurementNative=D:/Files/Project_MinecraftMods/Spark-Core-native-backups/bulletjme-dpmt-before-quickprof-2026-11-30.dll'
```

The first command directly loads the Windows x86-64 DpMt DLL in Spark-Core's resource tree. The second uses the local pre-Quickprof backup; the property also accepts other compatible native file paths. The experiments are not part of `test` or `check`; they check fixture sanity, not timing. With Quickprof enabled they print native breakdowns for the 32-vehicle M1A2 cases. Gradle captures the Java timing output, while the native profiler can appear out of order on stdout.

## Workload

The first-party Machine-Max AE86 template supplies 9 physical subparts and 8 connectors. The M1A2 SEP template supplies 33 subparts, with 6 external connections and 26 internal connector pairs from the part definitions. The two fully built, intact tracks add up to 16 gear constraints (8 coupled members per side, excluding the sprocket). The experiment therefore uses 9/8 and 33/48 dynamic bodies/constraints per vehicle.

Both baseline fixtures are synthetic: awake bodies, a level static ground, separated vehicles, wheel contacts, simplified shapes and New6Dof springs, and gear coupling on the M1A2. The test times only calls to bare PhysicsSpace.update at 100 Hz. It excludes Minecraft terrain, vehicle controls and contact events, as well as game-side work outside the physics step. The baseline does not model actual spawned vehicles; use the separate matching tree fixtures below to compare with MultiBody.

## Local baseline, 2026-11-30

AMD Ryzen 9 7940HX, Libbulletjme 23.1.2 Release DpMt, 2 solvers. Each cell is p50 / p95 in ms per step, taking the median of three independently warmed runs (300 warmup steps, then 600 measured steps each).

| Vehicles | AE86 original | AE86 Quickprof | M1A2 original | M1A2 Quickprof |
| ---: | ---: | ---: | ---: | ---: |
| 1 | 0.020 / 0.029 | 0.022 / 0.026 | 0.091 / 0.122 | 0.092 / 0.116 |
| 4 | 0.082 / 0.110 | 0.082 / 0.092 | 0.345 / 0.391 | 0.281 / 0.373 |
| 8 | 0.151 / 0.165 | 0.112 / 0.134 | 0.592 / 0.748 | 0.529 / 0.582 |
| 16 | 0.247 / 0.309 | 0.227 / 0.259 | 1.063 / 1.472 | 1.047 / 1.186 |
| 32 | 0.441 / 0.638 | 0.435 / 0.464 | 2.144 / 2.566 | 2.114 / 2.188 |

Ground alone: 0.0010 / 0.0012 ms original; 0.0019 / 0.0022 ms Quickprof. Run-to-run variation is substantial (e.g. original 32 M1A2 p50 ranged from 2.11 to 2.97 ms), so these numbers do not establish the instrumentation overhead.

At 32 M1A2s, 1,056 dynamic bodies and 1,536 constraints were present. Quickprof reported 1.062 ms/step for discrete collision detection (51.2% of the internal step, including 0.975 ms dispatching collision pairs), and 0.904 ms/step for constraint solving (43.6%). These are wall-time scopes on the profiling thread, not a CPU-time sum across workers.

## Matched MultiBody comparison, 2026-11-30

```powershell
.\gradlew.bat --offline physicsMeasurementTest --tests '*MultiBodyVehicleMeasurementTest'
.\gradlew.bat --offline physicsMeasurementTest --tests '*MultiBodyVehicleMeasurementTest' '-PphysicsMeasurementNative=D:/Files/Project_MinecraftMods/Spark-Core-native-backups/bulletjme-dpmt-before-quickprof-2026-11-30.dll'
```

This fixture keeps 9 colliders and 8 tree edges for AE86, 33 and 32 for M1A2. It compares ordinary rigid bodies in the two-solver PhysicsSpace, the same rigid bodies in a one-solver MultiBodySpace, and one floating-base MultiBody per vehicle in the same one-solver space. The JNI implementation creates a serial btMultiBodyDynamicsWorld and btMultiBodyConstraintSolver even in the DpMt build. Positions, shapes, masses, initial inertia, collision filtering for adjacent parts, gravity, iteration count, and the flat-ground setup are matched in intent. Both fixture types retain rotating wheels and ground contacts, but omit springs, track gearing and controls; the full baseline above is not an apples-to-apples comparison. Holding the collision geometry constant also does not guarantee equivalent contact manifolds or trajectories.

Pre-Quickprof DpMt DLL, same machine and warmup/sample counts as above. Timing is p50 / p95 in ms per step, using the median across three rounds for each statistic. The three paths rotate order across rounds.

| Rig | Vehicles | Rigid, 2 solvers | Rigid in MultiBodySpace, 1 solver | MultiBody, 1 solver |
| --- | ---: | ---: | ---: | ---: |
| AE86 | 1 | 0.020 / 0.022 | 0.019 / 0.021 | 0.013 / 0.013 |
| AE86 | 4 | 0.082 / 0.088 | 0.080 / 0.086 | 0.050 / 0.054 |
| AE86 | 8 | 0.111 / 0.129 | 0.157 / 0.170 | 0.094 / 0.101 |
| AE86 | 16 | 0.228 / 0.261 | 0.326 / 0.343 | 0.193 / 0.199 |
| AE86 | 32 | 0.449 / 0.489 | 0.659 / 0.689 | 0.389 / 0.406 |
| M1A2 | 1 | 0.081 / 0.113 | 0.080 / 0.089 | 0.087 / 0.094 |
| M1A2 | 4 | 0.246 / 0.269 | 0.337 / 0.372 | 0.352 / 0.369 |
| M1A2 | 8 | 0.492 / 0.541 | 0.673 / 0.753 | 0.754 / 0.814 |
| M1A2 | 16 | 0.977 / 1.086 | 1.364 / 1.480 | 1.436 / 1.544 |
| M1A2 | 32 | 1.950 / 2.278 | 2.817 / 3.089 | 3.070 / 3.219 |

In the 32-vehicle cases, MultiBody reduced the AE86 median step by 13% versus two-solver rigid and 41% versus same-world rigid, but increased the M1A2 median by 57% and 9%, respectively. The final contact-point medians (two-solver rigid / same-world rigid / MultiBody) were 476 / 485 / 128 for AE86 and 1,495 / 2,085 / 621 for M1A2. They are snapshots, not per-step averages. The improvement for AE86 cannot be attributed to the articulation algorithm alone.

The Quickprof DLL reproduced the ordering of p50 in the 32-vehicle cases: 0.453 / 0.664 / 0.408 ms for AE86 and 2.034 / 2.800 / 3.169 ms for M1A2 (same path order). The two-solver p95 was noisier in this rerun; use the pre-Quickprof results as the primary comparison. In the profiled 32-M1A2 MultiBody run, the native internal step averaged 3.126 ms: island processing was 1.682 ms (54%), including 1.229 ms in solver setup for contacts and friction, and discrete collision detection was 1.117 ms (36%). The scope named `solveConstraints` is only around part of `solveExternalForces` in this world; its 0.174 ms excludes island contact solving and cannot be compared directly with the same-named scope in the rigid baseline.

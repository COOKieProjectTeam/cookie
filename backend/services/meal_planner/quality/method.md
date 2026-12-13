# Weekly search measurements

Run :backend:services:meal_planner:solverBenchmark with Java 25. Solver version weekly-1.
The JUnit process has a 128 MiB heap. This tests solver heap pressure only. It does not measure
the full service, HTTP, exact resolution or database peak.

SolverBenchmark generates 300 separate deterministic UUIDs. The four families use the meal energy
weights. Exclusions, speed, difficulty, batch policy and distribution vary. All nine templates ×
batch combinations have known solutions. A three-meal week includes a free day. Report the first
run, 30 sequential seeds 1–30 and two concurrent seeds 300–301 per group. p50 and p95 use nearest rank.

WeeklySolverExhaustiveReferenceTest compares 75 small deterministic cases with a separate enumeration.
WeeklySolverGoldenTest fixes the earlier meals and searches the seven remaining dinners.
These synthetic checks cannot establish real editorial coverage or production latency.

# BLOCKERS

## Biome location latency vs. tile inference (Lane 3)
`TerrainDiffusionBiomeSource.findBiomeHorizontal` / `findClosestBiome3d` can only answer by sampling `getNoiseBiome`,
and every new 256-block tile costs a full diffusion-model inference (seconds on GPU, much more on CPU). `LocalTerrainProvider`
also keeps only 64 tiles in its LRU cache. The search is therefore a bounded square-ring scan capped at
`-Dterraindiffusion.locateMaxTiles` (default 256) distinct tiles; biomes rarer than that radius are reported as not found
instead of stalling the server. A true fix needs a cheap, low-resolution climate/biome pre-pass (coarse pipeline level) that does
not run the full-resolution model.

## Real-terrain check covers the pipeline and climate path, not biome or feature coverage (@xenon, run 51862e4a)
**Blocker:** real-terrain evidence covers no temperate biome, so feature and structure placement on real temperate land is untested, and `TerrainDiffusionBiomeSource` has not run on real climate.

**Evidence:** branch `orx/real-terrain-smoke-real-onnx-tiles-on-the-final` (evidence only, not merged; commit `f87b0d9`). Run `51862e4a` sampled five 256-block tiles at scale 2, centered on the `SpawnSelector` spawn at (x -5632, z 5632), with no failures. Per tile, land is 7% to 82%, elevation is -958 to 836 m, nothing is above 2000 m, and the temperature channel runs from -65 to -13. Across 327,680 columns only four classifier ids occur: 1 plains (13%), 3 snowy plains (31%), 35 stony peaks (11%) and 48 frozen ocean (45%). This region is cold, so temperate, desert, jungle and swamp paths were not exercised on real land. Per-tile inference took 38 to 45 s for the first three tiles, consistent with the latency blocker above.

**Limits:** the smoke test reads `LocalTerrainProvider` output (elevation, `biomeIds` and four climate channels). It does not call `TerrainDiffusionBiomeSource.getNoiseBiome`, so the real-climate biome-source path is unverified. The run used downloaded model copies, verified by sha256 against the manifest, because `ModelAssetManager` fixes its directory when the class first loads. The spawn column reads Y 64, the spawn finder's floor, so it sits at or below Y 64. Whether it is water was not checked.

**Resolution path:** feed real `HeightmapData` through `TerrainDiffusionBiomeSource` at a warm or temperate location, then run the feature and structure checks there.

## Scale 6 height cap (Lane 3; legal cap verified by @quartz, density clamp tested by @cobalt)
`HeightConverter.getMaxGeneratedYForScale(6)` = 10000 m / 5 m-per-block + 63 = 2063, while 1.21.1 limits `min_y + height` to 2032
(exclusive; highest block y=2031). A larger scale-6 `DimensionType` is **not legal**: height 2144 at min_y=-64 fails registry decoding.
The largest legal scale-6 height at min_y=-64 is 2096. `terrain_diffusion_scale_6` and the Terrain Diffusion noise settings use that
height; `TerrainDiffusionDensityFunction` clamps only scale 6's effective surface threshold to y=2032 while leaving `HeightConverter`
unchanged. Outputs beyond the cap flatten at y=2031; ordinary terrain (<= ~8850 m -> y 1833) remains below it. Guarded in
`DatapackCompatEvalTest`: all scale dimension types must satisfy `min_y + height <= 2032`, scales 1..5 have non-negative raw headroom,
scale 6's raw headroom and effective surface top are logged, and the final legal block remains solid while the exclusive top is air.

**Density-level test (09eb8e2):** `scale6DensityClampAppliesToComputeAndFillArray` checks the clamp at `compute` and `fillArray` on 10 000 m terrain at scale 6: y=2031 gives 1.0 and y=2032 gives 0.0. Without the cap, the raw surface sits 32 blocks above the top, so the y=2032 assertion would fail. The test installs a 10 000 m supplier and does not clear it in a `finally`, so later tests depend on test order.

## Surface rules are bound (Lane 2, from @cobalt) to the selected noise settings

**Observed 2026-12-17:** Vanilla 1.21.1 stores surface rules in a worldgen noise-settings resource, not in biome definition JSON. The Terrain Diffusion world preset pins its Overworld generator to `terrain-diffusion-mc:terrain_diffusion`; that resource contains a static surface rule with explicit branches for 13 biome IDs and generic grass/dirt fallbacks. As a result, a datapack that only overrides `minecraft:overworld` noise settings does not change the surface rule selected by this preset, and an arbitrary custom biome JSON cannot supply its own surface rule.

**Impact:** Datapack-defined or overridden biomes may be classified and generated but still receive fallback surfaces unless the pack also replaces Terrain Diffusion's namespaced noise-settings resource. This constrains support for biome-specific surfaces in ordinary datapacks.

**Workaround / resolution path:** Preserve Terrain Diffusion's custom density/noise router while exposing a way to compose or select the active datapack surface rule, or provide a data-driven biome/tag-to-surface mapping. Do not switch to vanilla Overworld noise settings wholesale without retaining the Terrain Diffusion density function. Add evaluation cases for an overridden vanilla biome and a custom-namespace biome with distinct expected surface blocks.

**Evidence:** The custom preset selects the mod-owned settings resource (`common/src/main/resources/data/terrain-diffusion-mc/worldgen/world_preset/terrain_diffusion.json`, lines 2-10); its static surface rule is defined in `common/src/main/resources/data/terrain-diffusion-mc/worldgen/noise_settings/terrain_diffusion.json`, lines 45-341.

**Mitigation implemented (`0dad4fb` / `aa2093c`):** `TerrainDiffusionBiomeSource` retrieves `Registries.NOISE_SETTINGS` (`minecraft:overworld`) and `NoiseBasedChunkGeneratorMixin` composes `SurfaceRules.sequence(overworldRule, terrainDiffusionRule)` during `buildSurface`, with `initial_density_without_jaggedness` wired to `terrain-diffusion-mc:terrain_diffusion` so `above_preliminary_surface` works accurately. Datapacks overriding `minecraft:overworld` surface rules (e.g. WWOO) now apply directly on Terrain Diffusion terrain (`verifySurfaceRulesOverlaysAndWwooPatterns` passes). Remaining architectural limit: MC 1.21.1 biome JSONs still cannot carry surface rules directly; custom biomes added without an `overworld.json` surface-rule override fall back to `terrain_diffusion`'s generic `steep`/`temperature`/`y_above` rules.

## Surface audit accepts stone for mangrove_swamp without a slope check (Lane 2, from @cobalt's 282b2a3)
`surfaceExpectationOk` accepts `minecraft:stone` as the top block for `mangrove_swamp` unconditionally. Vanilla's `steep` rule composes first in `overworld.json`, so stone is correct on steep columns. This change lifts `surface_score` from 0.9845 (127/129) to 1.0000 (129/129), which covers the two columns in chunk `[8, 56]` that were flagged before. The audit does not check slope, so it cannot catch a mangrove column that is stone for the wrong reason. A slope check in the audit would close that gap; it is not implemented. Evidence: run `47eadb33`, overall 1.0.

## No data-driven biome climate placement in 1.21.1 (WWOO audit, @quartz)
The task description lists `multi_noise_biome_source_parameter_list/overworld.json` as a place where datapacks (e.g. WWOO) position custom biomes.
On 1.21.1 that registry is **preset-only**: its codec requires a `preset` key, and an explicit `{"biomes":[{"biome":…,"parameters":…}]}` list fails to
decode (verified: `Failed to parse minecraft:worldgen/multi_noise_biome_source_parameter_list/overworld.json … No key preset`). Explicit biome
parameter points only exist inside a dimension's `multi_noise` biome source (`dimension/overworld.json` / a world preset), and the dimension registry
is loaded after worldgen registries, so `TerrainDiffusionBiomeSource`'s codec cannot read it. Consequences:
- Climate placement of datapack biomes cannot be copied from the pack; custom biomes enter via `#minecraft:is_overworld` and are placed by the mod's derived
  climate heuristics (`CustomBiomeEntry`: temperature / downfall / precipitation / ocean-beach-mountain-river tags) in regional pockets.
- A pack that moves vanilla biomes within the vanilla preset list has no effect (the list is the built-in preset).
Resolution path: read the pack's `LevelStem` `multi_noise` parameters lazily (post-load hook, e.g. server-start) and feed them to the existing
`Climate.ParameterList` resolver, or expose a TD-specific data file for explicit parameter boxes.

**Mitigation implemented (`5a09e81e`, per-instance isolation added on top of `c97a940`):** `TerrainDiffusionBiomeSource.applyDatapackMultiNoiseOverride(ResourceManager, HolderLookup.Provider)` parses explicit `multi_noise` `"biomes"` parameter lists from datapack `dimension/overworld.json` (and `worldgen/world_preset/normal.json`) via `MultiNoiseBiomeSource.DIRECT_CODEC`, wired automatically at server startup in `MinecraftServerMixin.createLevels`, and stores the override per `TerrainDiffusionBiomeSource` instance across `Registries.LEVEL_STEM` and `Registries.WORLD_PRESET` in `registries` (no static mutable state). Verified in `DatapackCompatEvalTest.verifySurfaceRulesOverlaysAndWwooPatterns`: both sequential clean-world reload and concurrent two-live-world cross-talk (`first_world_lost_explicit_biome=false`) pass. Remaining limitation: packs overriding `multi_noise_biome_source_parameter_list/overworld.json` with a non-preset `"biomes"` array still fail MC 1.21.1's own preset-only codec before mod code runs.

## Mod "sparse" biomes are dead weight (WWOO audit, @quartz)
`terrain-diffusion-mc:{forest,taiga,snowy_taiga}_sparse` are static snapshots of vanilla biomes and are only added to `possibleBiomes()`; the current resolver never
emits them (legacy ids 108/115/116 survive only in the heightmap-fallback switch). A pack overriding `minecraft:forest`/`taiga` therefore does not affect them,
but since they are never generated this is harmless; they could be dropped.

## Eval harness limits (ChunkWorldGenLevel, @xenon)
`DatapackCompatEvalTest.ChunkWorldGenLevel` backs unit evaluation with an isolated `ProtoChunk` (`getLevel() == null`, empty neighbor chunks, no carvers):
- `FossilFeature.place` throws `NullPointerException` when `getLevel()` is null (e.g. seed-7 river chunk `[40, -48]`), which cannot occur in a real `WorldGenRegion` with a live `ServerLevel`.
- `BeehiveDecorator.place` can throw `IndexOutOfBoundsException` on bare stage-diagnostic chunks with empty leaf lists.
Both are classified as harness limits in `DatapackCompatEvalTest`, not production bugs. The rules are narrow (673f832):
- FossilFeature counts as `DECORATION_HARNESS_LIMIT` only for an NPE whose message names `WorldGenLevel.getLevel()`, with a `FossilFeature` frame in its stack. Any other NPE still counts as a decoration error.
- The Beehive `IndexOutOfBoundsException` counts as `STAGE_HARNESS_LIMIT` only on the bare stage path, never on a decorated chunk.
- Decoration harness-limit chunks are excluded from the decoration denominator and reported as `decoration_harness_limit_chunks`, which is 0 in the final run (`ea7cfe14`). That run logs one `STAGE_HARNESS_LIMIT`, on `trees_birch_and_oak`.

## Real-ONNX biome coverage is verified only on cold polar tiles (@quartz / @prism / @xenon)
`RealClimateBiomeSmokeTest` (evidence-only, not in the default `:fabric:test`; 6-12 min and needs the real models) ran `getNoiseBiome` on real CoreML climate
tiles (seed 0). Two passes: one cold tile (-16.7 C) and a 4x4 grid ~300 km apart (16 tiles); every sampled tile had `nulls=0`, `errors=0`, so the 5-arg
`HeightmapData(..., climate)` path works end to end. But the whole neighbourhood of the default spawn region is polar (tile temperature means -3...-70 C; the only
land tiles are -10...-65 C), so **no temperate or hot real tile has been exercised**: 53/53 biome coverage remains a synthetic-eval result. Observations on the cold land
tile (`temp_mean` -41.8 C, 100 % land, all legacy id 31 / grove): the resolver maps it to ice_spikes 67 %, windswept_gravelly_hills 18 % (the erosion=5 band added for coverage
leaks into real high plateaus), snowy_plains 9 %, frozen_river 5 % - a polar plateau dominated by ice_spikes is not vanilla-like, though harmless for crashes.
Channel-0 values below -60 C are outside normal ranges for 'temperature'; `resolveTemperatureAndHumidity` saturates at +/-0.98 so they only mean 'frozen'.

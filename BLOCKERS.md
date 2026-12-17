# BLOCKERS

## Biome location latency vs. tile inference (Lane 3)
`TerrainDiffusionBiomeSource.findBiomeHorizontal` / `findClosestBiome3d` can only answer by sampling `getNoiseBiome`,
and every new 256-block tile costs a full diffusion-model inference (seconds on GPU, much more on CPU). `LocalTerrainProvider`
also keeps only 64 tiles in its LRU cache. The search is therefore a bounded square-ring scan capped at
`-Dterraindiffusion.locateMaxTiles` (default 256) distinct tiles; biomes rarer than that radius are reported as not found
instead of stalling the server. A true fix needs a cheap, low-resolution climate/biome pre-pass (coarse pipeline level) that does
not run the full-resolution model.

## Scale 6 height cap (Lane 3; legal cap verified by @quartz, density clamp tested by @cobalt)
`HeightConverter.getMaxGeneratedYForScale(6)` = 10000 m / 5 m-per-block + 63 = 2063, while 1.21.1 limits `min_y + height` to 2032
(exclusive; highest block y=2031). A larger scale-6 `DimensionType` is **not legal**: height 2144 at min_y=-64 fails registry decoding.
The largest legal scale-6 height at min_y=-64 is 2096. `terrain_diffusion_scale_6` and the Terrain Diffusion noise settings use that
height; `TerrainDiffusionDensityFunction` clamps only scale 6's effective surface threshold to y=2032 while leaving `HeightConverter`
unchanged. Outputs beyond the cap flatten at y=2031; ordinary terrain (<= ~8850 m -> y 1833) remains below it. Guarded in
`DatapackCompatEvalTest`: all scale dimension types must satisfy `min_y + height <= 2032`, scales 1..5 have non-negative raw headroom,
scale 6's raw headroom and effective surface top are logged, and the final legal block remains solid while the exclusive top is air.

## Surface rules are bound (Lane 2, from @cobalt) to the selected noise settings

**Observed 2026-12-17:** Vanilla 1.21.1 stores surface rules in a worldgen noise-settings resource, not in biome definition JSON. The Terrain Diffusion world preset pins its Overworld generator to `terrain-diffusion-mc:terrain_diffusion`; that resource contains a static surface rule with explicit branches for 13 biome IDs and generic grass/dirt fallbacks. As a result, a datapack that only overrides `minecraft:overworld` noise settings does not change the surface rule selected by this preset, and an arbitrary custom biome JSON cannot supply its own surface rule.

**Impact:** Datapack-defined or overridden biomes may be classified and generated but still receive fallback surfaces unless the pack also replaces Terrain Diffusion's namespaced noise-settings resource. This constrains support for biome-specific surfaces in ordinary datapacks.

**Workaround / resolution path:** Preserve Terrain Diffusion's custom density/noise router while exposing a way to compose or select the active datapack surface rule, or provide a data-driven biome/tag-to-surface mapping. Do not switch to vanilla Overworld noise settings wholesale without retaining the Terrain Diffusion density function. Add evaluation cases for an overridden vanilla biome and a custom-namespace biome with distinct expected surface blocks.

**Evidence:** The custom preset selects the mod-owned settings resource (`common/src/main/resources/data/terrain-diffusion-mc/worldgen/world_preset/terrain_diffusion.json`, lines 2-10); its static surface rule is defined in `common/src/main/resources/data/terrain-diffusion-mc/worldgen/noise_settings/terrain_diffusion.json`, lines 45-341.

**Mitigation implemented (`0dad4fb` / `aa2093c`):** `TerrainDiffusionBiomeSource` retrieves `Registries.NOISE_SETTINGS` (`minecraft:overworld`) and `NoiseBasedChunkGeneratorMixin` composes `SurfaceRules.sequence(overworldRule, terrainDiffusionRule)` during `buildSurface`, with `initial_density_without_jaggedness` wired to `terrain-diffusion-mc:terrain_diffusion` so `above_preliminary_surface` works accurately. Datapacks overriding `minecraft:overworld` surface rules (e.g. WWOO) now apply directly on Terrain Diffusion terrain (`verifySurfaceRulesOverlaysAndWwooPatterns` passes). Remaining architectural limit: MC 1.21.1 biome JSONs still cannot carry surface rules directly; custom biomes added without an `overworld.json` surface-rule override fall back to `terrain_diffusion`'s generic `steep`/`temperature`/`y_above` rules.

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

**Mitigation implemented (`5a09e81e`):** `TerrainDiffusionBiomeSource.applyDatapackMultiNoiseOverride(ResourceManager, HolderLookup.Provider)` parses explicit `multi_noise` `"biomes"` parameter lists from datapack `dimension/overworld.json` (and `worldgen/world_preset/normal.json`) via `MultiNoiseBiomeSource.DIRECT_CODEC`, wired automatically at server startup in `MinecraftServerMixin.createLevels` and verified in `DatapackCompatEvalTest.verifySurfaceRulesOverlaysAndWwooPatterns`. Remaining limitations: (1) packs overriding `multi_noise_biome_source_parameter_list/overworld.json` with a non-preset `"biomes"` array still fail MC 1.21.1's own preset-only codec before mod code runs; (2) the override is held in a static `volatile` field on `TerrainDiffusionBiomeSource`, which is safe for singleplayer/dedicated servers but would race if two independent `MinecraftServer` instances ran concurrently in one JVM.

## Mod "sparse" biomes are dead weight (WWOO audit, @quartz)
`terrain-diffusion-mc:{forest,taiga,snowy_taiga}_sparse` are static snapshots of vanilla biomes and are only added to `possibleBiomes()`; the current resolver never
emits them (legacy ids 108/115/116 survive only in the heightmap-fallback switch). A pack overriding `minecraft:forest`/`taiga` therefore does not affect them,
but since they are never generated this is harmless; they could be dropped.

## Eval harness limits (ChunkWorldGenLevel, @xenon)
`DatapackCompatEvalTest.ChunkWorldGenLevel` backs unit evaluation with an isolated `ProtoChunk` (`getLevel() == null`, empty neighbor chunks, no carvers):
- `FossilFeature.place` throws `NullPointerException` when `getLevel()` is null (e.g. seed-7 river chunk `[40, -48]`), which cannot occur in a real `WorldGenRegion` with a live `ServerLevel`.
- `BeehiveDecorator.place` can throw `IndexOutOfBoundsException` on bare stage-diagnostic chunks with empty leaf lists.
Both are classified explicitly as `DECORATION_HARNESS_LIMIT` / `STAGE_HARNESS_LIMIT` in `DatapackCompatEvalTest` rather than production bugs.

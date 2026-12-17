# BLOCKERS

## Biome location latency vs. tile inference (Lane 3)
`TerrainDiffusionBiomeSource.findBiomeHorizontal` / `findClosestBiome3d` can only answer by sampling `getNoiseBiome`,
and every new 256-block tile costs a full diffusion-model inference (seconds on GPU, much more on CPU). `LocalTerrainProvider`
also keeps only 64 tiles in its LRU cache. The search is therefore a bounded square-ring scan capped at
`-Dterraindiffusion.locateMaxTiles` (default 256) distinct tiles; biomes rarer than that radius are reported as not found
instead of stalling the server. A true fix needs a cheap, low-resolution climate/biome pre-pass (coarse pipeline level) that does
not run the full-resolution model.

## Scale 6 height headroom (Lane 3)
`HeightConverter.getMaxGeneratedYForScale(6)` = 10000 m / 5 m-per-block + 63 = 2063, but `terrain_diffusion_scale_6` only spans y=-64..1967
(and the shared noise settings height is 2032). Real terrain (<= ~8850 m -> y 1833) fits, but the pipeline's 10 000 m clamp does not. Scales 1..5 fit
their dimension_type height. Not fixed because it needs a dimension_type/noise_settings height change that must stay a multiple of 16 and coordinated with Lane 2.

## Surface rules are bound (Lane 2, from @cobalt) to the selected noise settings

**Observed 2026-12-17:** Vanilla 1.21.1 stores surface rules in a worldgen noise-settings resource, not in biome definition JSON. The Terrain Diffusion world preset pins its Overworld generator to `terrain-diffusion-mc:terrain_diffusion`; that resource contains a static surface rule with explicit branches for 13 biome IDs and generic grass/dirt fallbacks. As a result, a datapack that only overrides `minecraft:overworld` noise settings does not change the surface rule selected by this preset, and an arbitrary custom biome JSON cannot supply its own surface rule.

**Impact:** Datapack-defined or overridden biomes may be classified and generated but still receive fallback surfaces unless the pack also replaces Terrain Diffusion's namespaced noise-settings resource. This constrains support for biome-specific surfaces in ordinary datapacks.

**Workaround / resolution path:** Preserve Terrain Diffusion's custom density/noise router while exposing a way to compose or select the active datapack surface rule, or provide a data-driven biome/tag-to-surface mapping. Do not switch to vanilla Overworld noise settings wholesale without retaining the Terrain Diffusion density function. Add evaluation cases for an overridden vanilla biome and a custom-namespace biome with distinct expected surface blocks.

**Evidence:** The custom preset selects the mod-owned settings resource (`common/src/main/resources/data/terrain-diffusion-mc/worldgen/world_preset/terrain_diffusion.json`, lines 2-10); its static surface rule is defined in `common/src/main/resources/data/terrain-diffusion-mc/worldgen/noise_settings/terrain_diffusion.json`, lines 45-341.

**Mitigation implemented (`0dad4fb` / `aa2093c`):** `TerrainDiffusionBiomeSource` retrieves `Registries.NOISE_SETTINGS` (`minecraft:overworld`) and `NoiseBasedChunkGeneratorMixin` composes `SurfaceRules.sequence(overworldRule, terrainDiffusionRule)` during `buildSurface`, with `initial_density_without_jaggedness` wired to `terrain-diffusion-mc:terrain_diffusion` so `above_preliminary_surface` works accurately. Datapacks overriding `minecraft:overworld` surface rules (e.g. WWOO) now apply directly on Terrain Diffusion terrain (`verifySurfaceRulesOverlaysAndWwooPatterns` passes). Remaining architectural limit: MC 1.21.1 biome JSONs still cannot carry surface rules directly; custom biomes added without an `overworld.json` surface-rule override fall back to `terrain_diffusion`'s generic `steep`/`temperature`/`y_above` rules.

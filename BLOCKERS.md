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

package com.github.xandergos.terraindiffusionmc.world;

import com.github.xandergos.terraindiffusionmc.pipeline.FastNoiseLite;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;

/**
 * Underground biome layer. The diffusion model only produces surface climate, so subsurface biomes
 * (lush_caves, dripstone_caves, deep_dark) are chosen from 3D noise below the terrain surface.
 */
public final class CaveBiomeLayer {
    public static final java.util.List<ResourceKey<Biome>> BIOMES =
            java.util.List.of(Biomes.LUSH_CAVES, Biomes.DRIPSTONE_CAVES, Biomes.DEEP_DARK);

    private static final int MIN_DEPTH_BELOW_SURFACE = 24;
    private static final int DEEP_DARK_MAX_Y = -16;

    private static final FastNoiseLite DEEP_NOISE = make(7001, 1f / 96f);
    private static final FastNoiseLite CAVE_NOISE = make(7002, 1f / 72f);

    private CaveBiomeLayer() {}

    private static FastNoiseLite make(int seed, float freq) {
        FastNoiseLite fnl = new FastNoiseLite(seed);
        fnl.SetNoiseType(FastNoiseLite.NoiseType.Perlin);
        fnl.SetFrequency(freq);
        fnl.SetFractalType(FastNoiseLite.FractalType.FBm);
        fnl.SetFractalOctaves(2);
        return fnl;
    }

    /** @return the cave biome key at this position or null when the surface biome applies. */
    public static ResourceKey<Biome> resolve(int blockX, int blockY, int blockZ, int surfaceY) {
        if (surfaceY - blockY < MIN_DEPTH_BELOW_SURFACE) return null;
        if (blockY <= DEEP_DARK_MAX_Y && DEEP_NOISE.GetNoise(blockX, blockY, blockZ) > 0.12f) {
            return Biomes.DEEP_DARK;
        }
        float n = CAVE_NOISE.GetNoise(blockX, blockY, blockZ);
        if (n > 0.18f) return Biomes.LUSH_CAVES;
        if (n < -0.18f) return Biomes.DRIPSTONE_CAVES;
        return null;
    }
}

package com.github.xandergos.terraindiffusionmc.world;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.HeightmapData;
import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;

import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static java.util.Map.entry;

public class TerrainDiffusionBiomeSource extends BiomeSource {
    private static final ResourceKey<Biome> FOREST_SPARSE = ResourceKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc", "forest_sparse"));
    private static final ResourceKey<Biome> TAIGA_SPARSE = ResourceKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc", "taiga_sparse"));
    private static final ResourceKey<Biome> SNOWY_TAIGA_SPARSE = ResourceKey.create(Registries.BIOME, ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc", "snowy_taiga_sparse"));

    public static final MapCodec<TerrainDiffusionBiomeSource> CODEC = RecordCodecBuilder.mapCodec((instance) ->
            instance.group(
                    RegistryOps.retrieveGetter(Registries.BIOME)
            ).apply(instance, instance.stable(TerrainDiffusionBiomeSource::new)));


    private HolderGetter<Biome> biomeLookup;
    private Map<Short, Holder<Biome>> biomeIdMap = null;

    public TerrainDiffusionBiomeSource(HolderGetter<Biome> biomeLookup) {
        this.biomeLookup = biomeLookup;
    }

    @Override
    protected MapCodec<? extends BiomeSource> codec() {
        return CODEC;
    }

    private void requireBiomeIdMap() {
        if (biomeIdMap == null) {
            biomeIdMap = Map.ofEntries(
                    entry((short) 1, this.biomeLookup.getOrThrow(Biomes.PLAINS)),
                    entry((short) 3, this.biomeLookup.getOrThrow(Biomes.SNOWY_PLAINS)),
                    entry((short) 5, this.biomeLookup.getOrThrow(Biomes.DESERT)),
                    entry((short) 6, this.biomeLookup.getOrThrow(Biomes.SWAMP)),
                    entry((short) 8, this.biomeLookup.getOrThrow(Biomes.FOREST)),
                    entry((short) 15, this.biomeLookup.getOrThrow(Biomes.TAIGA)),
                    entry((short) 16, this.biomeLookup.getOrThrow(Biomes.SNOWY_TAIGA)),
                    entry((short) 17, this.biomeLookup.getOrThrow(Biomes.SAVANNA)),
                    entry((short) 19, this.biomeLookup.getOrThrow(Biomes.WINDSWEPT_HILLS)),
                    entry((short) 23, this.biomeLookup.getOrThrow(Biomes.JUNGLE)),
                    entry((short) 26, this.biomeLookup.getOrThrow(Biomes.BADLANDS)),
                    entry((short) 29, this.biomeLookup.getOrThrow(Biomes.MEADOW)),
                    entry((short) 31, this.biomeLookup.getOrThrow(Biomes.GROVE)),
                    entry((short) 32, this.biomeLookup.getOrThrow(Biomes.SNOWY_SLOPES)),
                    entry((short) 33, this.biomeLookup.getOrThrow(Biomes.FROZEN_PEAKS)),
                    entry((short) 35, this.biomeLookup.getOrThrow(Biomes.STONY_PEAKS)),
                    entry((short) 41, this.biomeLookup.getOrThrow(Biomes.WARM_OCEAN)),
                    entry((short) 44, this.biomeLookup.getOrThrow(Biomes.OCEAN)),
                    entry((short) 46, this.biomeLookup.getOrThrow(Biomes.COLD_OCEAN)),
                    entry((short) 48, this.biomeLookup.getOrThrow(Biomes.FROZEN_OCEAN)),
                    entry((short) 108, this.biomeLookup.getOrThrow(FOREST_SPARSE)),
                    entry((short) 115, this.biomeLookup.getOrThrow(TAIGA_SPARSE)),
                    entry((short) 116, this.biomeLookup.getOrThrow(SNOWY_TAIGA_SPARSE))
            );
        }
    }

    @Override
    protected Stream<Holder<Biome>> collectPossibleBiomes() {
        requireBiomeIdMap();
        return Stream.concat(biomeIdMap.values().stream(),
                CaveBiomeLayer.BIOMES.stream().map(biomeLookup::getOrThrow));
    }

    @Override
    public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler noise) {
        requireBiomeIdMap();
        Holder<Biome> defaultEntry = biomeIdMap.get((short) 1);

        // x, y, z are in quart coordinates (block / 4)
        int blockX = QuartPos.toBlock(x);
        int blockZ = QuartPos.toBlock(z);

        int tileSize = TerrainDiffusionConfig.tileSize();
        int tileShift = Integer.numberOfTrailingZeros(tileSize);

        int tileX = blockX >> tileShift;
        int tileZ = blockZ >> tileShift;

        int blockStartX = tileX << tileShift;
        int blockStartZ = tileZ << tileShift;
        int blockEndX = blockStartX + tileSize;
        int blockEndZ = blockStartZ + tileSize;

        HeightmapData data = LocalTerrainProvider.getInstance().fetchHeightmap(blockStartZ, blockStartX, blockEndZ, blockEndX);
        if (data != null && data.biomeIds != null) {
            int localX = Math.max(0, Math.min(data.width  - 1, blockX - blockStartX));
            int localZ = Math.max(0, Math.min(data.height - 1, blockZ - blockStartZ));
            int surfaceY = HeightConverter.convertToMinecraftHeight(data.heightmap[localZ][localX]);
            ResourceKey<Biome> cave = CaveBiomeLayer.resolve(blockX, QuartPos.toBlock(y), blockZ, surfaceY);
            if (cave != null) return biomeLookup.getOrThrow(cave);
            Holder<Biome> entry = biomeIdMap.get(data.biomeIds[localZ][localX]);
            if (entry != null) return entry;
        }

        return defaultEntry;
    }

    private static final int LOCATE_MAX_TILES = Integer.getInteger("terraindiffusion.locateMaxTiles", 256);
    private static final int LOCATE_MIN_Y = -64;
    private static final int LOCATE_MAX_Y = 320;

    @Override
    public Pair<BlockPos, Holder<Biome>> findClosestBiome3d(BlockPos origin, int radius, int horizontalBlockCheckInterval, int verticalBlockCheckInterval, Predicate<Holder<Biome>> predicate, Climate.Sampler noiseSampler, LevelReader world) {
        int minY = world != null ? world.getMinBuildHeight() : LOCATE_MIN_Y;
        int maxY = world != null ? world.getMaxBuildHeight() - 1 : LOCATE_MAX_Y;
        int vStep = Math.max(4, verticalBlockCheckInterval);
        int[] ys = verticalOffsets(origin.getY(), minY, maxY, vStep);
        return locate(origin.getX(), origin.getZ(), ys, radius, horizontalBlockCheckInterval, predicate, noiseSampler);
    }

    @Override
    public Pair<BlockPos, Holder<Biome>> findBiomeHorizontal(int x, int y, int z, int radius, int blockCheckInterval, Predicate<Holder<Biome>> predicate, RandomSource random, boolean bl, Climate.Sampler noiseSampler) {
        return locate(x, z, new int[]{y}, radius, blockCheckInterval, predicate, noiseSampler);
    }

    private static int[] verticalOffsets(int originY, int minY, int maxY, int step) {
        java.util.List<Integer> out = new java.util.ArrayList<>();
        int start = Math.max(minY, Math.min(maxY, originY));
        out.add(start);
        for (int d = step; start - d >= minY || start + d <= maxY; d += step) {
            if (start - d >= minY) out.add(start - d);
            if (start + d <= maxY) out.add(start + d);
        }
        return out.stream().mapToInt(Integer::intValue).toArray();
    }

    /**
     * Bounded square-ring search over getNoiseBiome. Rings are expanded outward and the closest hit
     * (Euclidean) inside the first ring containing a hit is returned. The number of distinct terrain
     * tiles touched is capped so a search can never trigger unbounded model inference.
     */
    private Pair<BlockPos, Holder<Biome>> locate(int cx, int cz, int[] ys, int radius, int interval, Predicate<Holder<Biome>> predicate, Climate.Sampler sampler) {
        requireBiomeIdMap();
        int step = Math.max(4, interval);
        int tileShift = Integer.numberOfTrailingZeros(TerrainDiffusionConfig.tileSize());
        java.util.Set<Long> tiles = new java.util.HashSet<>();

        for (int r = 0; r <= radius; r += step) {
            long bestDist = Long.MAX_VALUE;
            BlockPos bestPos = null;
            Holder<Biome> bestBiome = null;
            int points = r == 0 ? 1 : (8 * r) / step;
            for (int k = 0; k < points; k++) {
                int dx, dz;
                if (r == 0) {
                    dx = 0; dz = 0;
                } else {
                    int side = 2 * r / step;
                    int s = k / side;
                    int o = (k % side) * step - r;
                    switch (s) {
                        case 0 -> { dx = o; dz = -r; }
                        case 1 -> { dx = r; dz = o; }
                        case 2 -> { dx = -o; dz = r; }
                        default -> { dx = -r; dz = -o; }
                    }
                }
                int bx = cx + dx, bz = cz + dz;
                long tileKey = (((long) (bx >> tileShift)) << 32) ^ ((bz >> tileShift) & 0xffffffffL);
                if (!tiles.contains(tileKey)) {
                    if (tiles.size() >= LOCATE_MAX_TILES) continue;
                    tiles.add(tileKey);
                }
                for (int y : ys) {
                    Holder<Biome> b = getNoiseBiome(QuartPos.fromBlock(bx), QuartPos.fromBlock(y), QuartPos.fromBlock(bz), sampler);
                    if (b != null && predicate.test(b)) {
                        long d = (long) dx * dx + (long) dz * dz + (long) (y - ys[0]) * (y - ys[0]);
                        if (d < bestDist) {
                            bestDist = d;
                            bestPos = new BlockPos(bx, y, bz);
                            bestBiome = b;
                        }
                        break;
                    }
                }
            }
            if (bestPos != null) return Pair.of(bestPos, bestBiome);
        }
        return null;
    }
}

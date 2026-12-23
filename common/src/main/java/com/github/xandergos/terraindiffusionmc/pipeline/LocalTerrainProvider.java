package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.infinitetensor.FloatTensor;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Random;
import java.util.Comparator;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Provides terrain heightmap and biome data from the local WorldPipeline.
 *
 * <p>
 * When scale=1 the pipeline is sampled at native model resolution directly.
 * When scale>1 the pipeline is sampled at native resolution and the result is
 * bilinearly upsampled, giving 1 block = nativeResolution/scale.
 */
public final class LocalTerrainProvider {
    private static final Logger LOG = LoggerFactory.getLogger(LocalTerrainProvider.class);

    private static final float NATIVE_RESOLUTION = WorldPipelineModelConfig.nativeResolution();

    private static final FastNoiseLite ELEV_NOISE_COARSE = makeFnl(99999, 1f / 24f, 3, 2f, 0.5f);
    private static final FastNoiseLite ELEV_NOISE_FINE = makeFnl(88888, 1f / 6f, 2, 2f, 0.6f);

    private static FastNoiseLite makeFnl(int seed, float freq, int oct, float lac, float gain) {
        FastNoiseLite fnl = new FastNoiseLite(seed);
        fnl.SetNoiseType(FastNoiseLite.NoiseType.Perlin);
        fnl.SetFrequency(freq);
        fnl.SetFractalType(FastNoiseLite.FractalType.FBm);
        fnl.SetFractalOctaves(oct);
        fnl.SetFractalLacunarity(lac);
        fnl.SetFractalGain(gain);
        return fnl;
    }

    // Covers the 12-block coast search plus the 16-block land-enclosure search.
    public static final int BIOME_ELEV_PAD = 28;

    public static final class HeightmapData {
        public final short[][] heightmap;
        public final short[][] biomeIds;
        public final int width;
        public final int height;
        public final float[] climate;
        public final short[] elevPadded;
        public final int elevPad;
        public final boolean[] macroOceanIsolated;
        private final byte[] nearOceanCache;
        private final byte[] riverEnclosedCache;

        public HeightmapData(short[][] heightmap, short[][] biomeIds, int width, int height) {
            this(heightmap, biomeIds, width, height, null, null, 0);
        }

        public HeightmapData(short[][] heightmap, short[][] biomeIds, int width, int height, float[] climate) {
            this(heightmap, biomeIds, width, height, climate, null, 0);
        }

        public HeightmapData(short[][] heightmap, short[][] biomeIds, int width, int height,
                float[] climate, short[] elevPadded, int elevPad) {
            this(heightmap, biomeIds, width, height, climate, elevPadded, elevPad, null);
        }

        public HeightmapData(short[][] heightmap, short[][] biomeIds, int width, int height,
                float[] climate, short[] elevPadded, int elevPad, boolean[] macroOceanIsolated) {
            this.heightmap = heightmap;
            this.biomeIds = biomeIds;
            this.width = width;
            this.height = height;
            this.climate = climate;
            this.elevPadded = elevPadded;
            this.elevPad = elevPad;
            this.macroOceanIsolated = macroOceanIsolated;
            this.nearOceanCache = new byte[width * height];
            this.riverEnclosedCache = new byte[width * height];
        }

        /**
         * Reads floored elevation (in meters) at {@code (localX + dx, localZ + dz)},
         * using the padded elevation border when available and clamping cleanly otherwise.
         */
        public short elevAtOffset(int localX, int localZ, int dx, int dz) {
            int x = localX + dx;
            int z = localZ + dz;
            if (elevPadded != null && elevPad > 0) {
                int pW = width + 2 * elevPad;
                int pH = height + 2 * elevPad;
                int px = Math.max(0, Math.min(pW - 1, x + elevPad));
                int pz = Math.max(0, Math.min(pH - 1, z + elevPad));
                return elevPadded[pz * pW + px];
            }
            int cx = Math.max(0, Math.min(width - 1, x));
            int cz = Math.max(0, Math.min(height - 1, z));
            return heightmap[cz][cx];
        }

        public boolean isMacroOceanIsolated(int localX, int localZ) {
            if (macroOceanIsolated == null) {
                return true;
            }
            int x = Math.max(0, Math.min(width - 1, localX));
            int z = Math.max(0, Math.min(height - 1, localZ));
            return macroOceanIsolated[z * width + x];
        }

        public boolean isNearOcean(int localX, int localZ) {
            int x = Math.max(0, Math.min(width - 1, localX));
            int z = Math.max(0, Math.min(height - 1, localZ));
            int idx = z * width + x;
            byte cached = nearOceanCache[idx];
            if (cached != 0) {
                return cached == 2;
            }
            short elevation = heightmap[z][x];
            boolean value = elevation >= 0
                    && elevation <= TerrainDiffusionBiomeSource.COAST_MAX_ELEV_METERS
                    && hasOceanWithin(x, z, TerrainDiffusionBiomeSource.COAST_RADIUS_BLOCKS);
            nearOceanCache[idx] = (byte) (value ? 2 : 1);
            return value;
        }

        public boolean isRiverEnclosed(int localX, int localZ) {
            int x = Math.max(0, Math.min(width - 1, localX));
            int z = Math.max(0, Math.min(height - 1, localZ));
            int idx = z * width + x;
            byte cached = riverEnclosedCache[idx];
            if (cached != 0) {
                return cached == 2;
            }
            short elevation = heightmap[z][x];
            boolean value = elevation < 0
                    && elevation >= -TerrainDiffusionBiomeSource.RIVER_MAX_DEPTH_METERS
                    && isEnclosedByLand(x, z, TerrainDiffusionBiomeSource.RIVER_LAND_RADIUS_BLOCKS);
            riverEnclosedCache[idx] = (byte) (value ? 2 : 1);
            return value;
        }

        private boolean hasOceanWithin(int localX, int localZ, int radius) {
            int r2 = radius * radius;
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    if ((dx == 0 && dz == 0) || dx * dx + dz * dz > r2) {
                        continue;
                    }
                    int waterX = localX + dx;
                    int waterZ = localZ + dz;
                    if (elevAtOffset(localX, localZ, dx, dz) < 0
                            && !isEnclosedByLand(
                                    waterX, waterZ, TerrainDiffusionBiomeSource.RIVER_LAND_RADIUS_BLOCKS)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private boolean isEnclosedByLand(int localX, int localZ, int radius) {
            int[][] axes = { { 1, 0 }, { 0, 1 }, { 1, 1 }, { 1, -1 } };
            int diagRadius = Math.max(1, (int) Math.round(radius / Math.sqrt(2.0)));
            for (int[] axis : axes) {
                int maxStep = axis[0] != 0 && axis[1] != 0 ? diagRadius : radius;
                if (hasLandAlongRay(localX, localZ, axis[0], axis[1], maxStep)
                        && hasLandAlongRay(localX, localZ, -axis[0], -axis[1], maxStep)) {
                    return true;
                }
            }
            return false;
        }

        private boolean hasLandAlongRay(int localX, int localZ, int stepX, int stepZ, int maxStep) {
            for (int d = 1; d <= maxStep; d++) {
                if (elevAtOffset(localX, localZ, stepX * d, stepZ * d) >= 0) {
                    return true;
                }
            }
            return false;
        }
    }

    private static record CacheKey(int i1, int j1, int i2, int j2) {
    }

    private static record CacheEntry(HeightmapData data, AtomicLong lastAccessed) {
    }

    private static final int MAX_CACHE_SIZE = 64;
    private static final int MAX_CACHE_SIZE_HEADROOM = 8;
    private static final Map<CacheKey, CacheEntry> CACHE = new ConcurrentHashMap<>();
    private static final AtomicLong CACHE_CLOCK = new AtomicLong();
    private static final Map<CacheKey, Future<HeightmapData>> PENDING = new ConcurrentHashMap<>();
    /**
     * Single thread for pipeline.get() so MemoryTileStore is not accessed
     * concurrently.
     */
    private static final ExecutorService INFERENCE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "terrain-diffusion-inference");
        t.setDaemon(true);
        return t;
    });

    public static final class CoarseSample {
        public final short elevMeters;
        public final float tempC;
        public final float precip;

        public CoarseSample(short elevMeters, float tempC, float precip) {
            this.elevMeters = elevMeters;
            this.tempC = tempC;
            this.precip = precip;
        }
    }

    public interface TestHeightmapSupplier {
        HeightmapData fetchHeightmap(int i1, int j1, int i2, int j2);
    }

    public interface TestCoarseSupplier {
        CoarseSample sampleCoarse(int ci, int cj, boolean allowCompute);
    }

    private static final int MAX_COARSE_CACHE_SIZE = 16384;
    private static final Map<Long, CoarseSample> COARSE_CACHE = new ConcurrentHashMap<>();

    private static final class MacroOceanIsolationSnapshot {
        private final Map<Long, Short> elevations;
        private final int blocksPerCoarsePixel;

        private MacroOceanIsolationSnapshot(Map<Long, Short> elevations, int blocksPerCoarsePixel) {
            this.elevations = elevations;
            this.blocksPerCoarsePixel = blocksPerCoarsePixel;
        }

        private Boolean evaluate(int blockX, int blockZ) {
            int centerCi = Math.floorDiv(blockZ, blocksPerCoarsePixel);
            int centerCj = Math.floorDiv(blockX, blocksPerCoarsePixel);
            int available = 0;
            int ocean = 0;
            for (int dr = -1; dr <= 1; dr++) {
                for (int dc = -1; dc <= 1; dc++) {
                    if (dr == 0 && dc == 0) {
                        continue;
                    }
                    Short elevation = elevations.get(coarseCacheKey(centerCi + dr, centerCj + dc));
                    if (elevation != null) {
                        available++;
                        if (elevation < 0) {
                            ocean++;
                        }
                    }
                }
            }
            return available == 8
                    ? ocean >= TerrainDiffusionBiomeSource.MUSHROOM_MIN_OCEAN_NEIGHBORS
                    : null;
        }
    }

    private static volatile TestHeightmapSupplier TEST_HEIGHTMAP_SUPPLIER;
    private static volatile TestCoarseSupplier TEST_COARSE_SUPPLIER;
    private static volatile LocalTerrainProvider INSTANCE;
    private static long instanceSeed;

    private final WorldPipeline pipeline;

    private static final Object INIT_LOCK = new Object();

    private LocalTerrainProvider(long seed, PipelineModels models) {
        this.pipeline = models != null ? new WorldPipeline(seed, models) : null;
    }

    private LocalTerrainProvider(long seed, WorldPipeline pipeline) {
        this.pipeline = pipeline;
    }

    public static void setTestHeightmapSupplier(TestHeightmapSupplier supplier) {
        TEST_HEIGHTMAP_SUPPLIER = supplier;
        CACHE.clear();
        PENDING.clear();
        COARSE_CACHE.clear();
    }

    public static void clearTestHeightmapSupplier() {
        TEST_HEIGHTMAP_SUPPLIER = null;
        synchronized (INIT_LOCK) {
            if (INSTANCE != null && INSTANCE.pipeline == null) {
                INSTANCE = null;
            }
        }
        CACHE.clear();
        PENDING.clear();
        COARSE_CACHE.clear();
    }

    public static void setTestCoarseSupplier(TestCoarseSupplier supplier) {
        TEST_COARSE_SUPPLIER = supplier;
        COARSE_CACHE.clear();
    }

    public static void clearTestCoarseSupplier() {
        TEST_COARSE_SUPPLIER = null;
        COARSE_CACHE.clear();
    }

    public static boolean hasTestSupplier() {
        return TEST_HEIGHTMAP_SUPPLIER != null;
    }

    public static boolean hasTestCoarseSupplier() {
        return TEST_COARSE_SUPPLIER != null;
    }

    /**
     * Seed is 64-bit world seed. Creates provider once; later worlds only update
     * seed and clear caches (lightweight).
     */
    public static synchronized void init(long seed) {
        if (TEST_HEIGHTMAP_SUPPLIER != null) {
            instanceSeed = seed;
            CACHE.clear();
            PENDING.clear();
            COARSE_CACHE.clear();
            return;
        }
        PipelineModels.awaitLoad();
        PipelineModels models = PipelineModels.getInstance();
        if (models == null)
            throw new IllegalStateException("PipelineModels failed to load");
        if (INSTANCE == null) {
            INSTANCE = new LocalTerrainProvider(seed, models);
            instanceSeed = seed;
        } else if (instanceSeed != seed) {
            INSTANCE.pipeline.setSeed(seed);
            instanceSeed = seed;
            CACHE.clear();
            PENDING.clear();
            COARSE_CACHE.clear();
        }
    }

    public static LocalTerrainProvider getInstance() {
        if (TEST_HEIGHTMAP_SUPPLIER != null) {
            if (INSTANCE == null) {
                synchronized (INIT_LOCK) {
                    if (INSTANCE == null) {
                        INSTANCE = new LocalTerrainProvider(0L, (PipelineModels) null);
                    }
                }
            }
            return INSTANCE;
        }
        if (INSTANCE != null)
            return INSTANCE;

        synchronized (INIT_LOCK) {
            if (INSTANCE != null)
                return INSTANCE;
            PipelineModels.awaitLoad();
            PipelineModels models = PipelineModels.getInstance();
            if (models == null)
                throw new IllegalStateException("PipelineModels failed to load");
            INSTANCE = new LocalTerrainProvider(0L, models);
            instanceSeed = 0L;
        }

        return INSTANCE;
    }

    public static void clearCache() {
        CACHE.clear();
        PENDING.clear();
        COARSE_CACHE.clear();
    }

    // =========================================================================
    // Explorer API — all pipeline calls routed through INFERENCE_EXECUTOR
    // =========================================================================

    /**
     * Initializes a coarse-only pipeline (loads only coarse_model.onnx) for standalone
     * visualization and elevation histogram tools.
     */
    public static synchronized void initCoarseOnly(long seed) {
        ModelAssetManager.ensureCoarseAssetsReady();
        if (INSTANCE != null && INSTANCE.pipeline != null) {
            if (!INSTANCE.pipeline.isCoarseOnly()) {
                throw new IllegalStateException("LocalTerrainProvider is already initialized with the full pipeline");
            }
            if (instanceSeed != seed) {
                INSTANCE.pipeline.setSeed(seed);
                instanceSeed = seed;
                CACHE.clear();
                PENDING.clear();
                COARSE_CACHE.clear();
            }
            return;
        }
        OnnxModel coarseModel = new OnnxModel(ModelAssetManager.resolveAssetPath("coarse_model.onnx"), "coarse");
        WorldPipeline coarsePipeline = WorldPipeline.coarseOnly(seed, coarseModel, true);
        INSTANCE = new LocalTerrainProvider(seed, coarsePipeline);
        instanceSeed = seed;
    }

    /** Returns true if the active pipeline only has the coarse stage loaded. */
    public static boolean isCoarseOnly() {
        LocalTerrainProvider provider = INSTANCE;
        return provider != null && provider.pipeline != null && provider.pipeline.isCoarseOnly();
    }

    /** Closes any owned pipeline models and resets the provider (used by standalone CLIs on shutdown). */
    public static synchronized void shutdown() {
        CACHE.clear();
        PENDING.clear();
        COARSE_CACHE.clear();
        LocalTerrainProvider provider = INSTANCE;
        INSTANCE = null;
        if (provider != null && provider.pipeline != null) {
            provider.pipeline.close();
        }
    }

    /** Returns the current world seed used by the pipeline. */
    public static long getSeed() {
        return instanceSeed;
    }

    /**
     * Combined raw native model output (for TD explorer layers) alongside the exact
     * worldgen-prepared block-space inputs sampled at {@code ((nativeI0+r)*scale, (nativeJ0+c)*scale)}
     * (for Minecraft climate and biome explorer layers).
     */
    public static final class PreparedDetailData {
        public final float[] rawElev;
        public final float[] rawClimate; // 5 * H * W or null
        public final boolean hasMcInputs;
        public final short[] mcElevMeters;
        public final short[] mcBaseBiomeIds;
        public final float[] mcSlope;
        public final float[] mcTempC;
        public final float[] mcPrecip;
        public final boolean[] mcNearOcean;
        public final boolean[] mcRiverEnclosed;
        public final boolean[] mcMacroOceanIsolated;

        public PreparedDetailData(float[] rawElev, float[] rawClimate, boolean hasMcInputs,
                                  short[] mcElevMeters, short[] mcBaseBiomeIds, float[] mcSlope,
                                  float[] mcTempC, float[] mcPrecip) {
            this(rawElev, rawClimate, hasMcInputs, mcElevMeters, mcBaseBiomeIds, mcSlope, mcTempC, mcPrecip,
                    null, null);
        }

        public PreparedDetailData(float[] rawElev, float[] rawClimate, boolean hasMcInputs,
                                  short[] mcElevMeters, short[] mcBaseBiomeIds, float[] mcSlope,
                                  float[] mcTempC, float[] mcPrecip,
                                  boolean[] mcNearOcean, boolean[] mcRiverEnclosed) {
            this(rawElev, rawClimate, hasMcInputs, mcElevMeters, mcBaseBiomeIds, mcSlope, mcTempC, mcPrecip,
                    mcNearOcean, mcRiverEnclosed, null);
        }

        public PreparedDetailData(float[] rawElev, float[] rawClimate, boolean hasMcInputs,
                                  short[] mcElevMeters, short[] mcBaseBiomeIds, float[] mcSlope,
                                  float[] mcTempC, float[] mcPrecip,
                                  boolean[] mcNearOcean, boolean[] mcRiverEnclosed,
                                  boolean[] mcMacroOceanIsolated) {
            this.rawElev = rawElev;
            this.rawClimate = rawClimate;
            this.hasMcInputs = hasMcInputs;
            this.mcElevMeters = mcElevMeters;
            this.mcBaseBiomeIds = mcBaseBiomeIds;
            this.mcSlope = mcSlope;
            this.mcTempC = mcTempC;
            this.mcPrecip = mcPrecip;
            this.mcNearOcean = mcNearOcean;
            this.mcRiverEnclosed = mcRiverEnclosed;
            this.mcMacroOceanIsolated = mcMacroOceanIsolated;
        }
    }

    /**
     * Fetches raw native terrain/climate data for {@code [nativeI0, nativeI0+nativeH) x [nativeJ0, nativeJ0+nativeW)}
     * and, when {@code withClimate} is true, also prepares the exact worldgen block-space inputs
     * (upsampling, elevation noise, {@link BiomeClassifier} base biome IDs, block-space slope,
     * shoreline proximity, and river-enclosure flags) at the corresponding world block coordinates
     * for the given {@code scale}.
     */
    public static PreparedDetailData getPreparedDetailData(
            int nativeI0, int nativeJ0, int nativeH, int nativeW, boolean withClimate, int scale) throws Exception {
        int clampedScale = Math.max(1, scale);
        int pad = withClimate
                ? (clampedScale <= 1 ? BIOME_ELEV_PAD : -Math.floorDiv(-BIOME_ELEV_PAD, clampedScale) + 3)
                : 0;
        return submitToInferenceThread(() -> {
            LocalTerrainProvider provider = getInstance();
            WorldPipeline pipeline = provider.pipeline;
            float[][] out = pipeline.get(
                    nativeI0 - pad, nativeJ0 - pad,
                    nativeI0 + nativeH + pad, nativeJ0 + nativeW + pad,
                    withClimate);
            if (withClimate) {
                MacroOceanIsolationSnapshot isolationSnapshot = provider.captureMacroOceanIsolationSnapshot(
                        nativeI0, nativeJ0, nativeI0 + nativeH, nativeJ0 + nativeW, clampedScale);
                return prepareDetailDataFromNative(
                        nativeI0, nativeJ0, nativeH, nativeW, clampedScale, pad,
                        out[0], out[1], withClimate, true, isolationSnapshot);
            }
            return prepareDetailDataFromNative(
                    nativeI0, nativeJ0, nativeH, nativeW, clampedScale, pad,
                    out[0], out[1], false, false, null);
        });
    }

    /**
     * Pure preparation step shared by {@link #getPreparedDetailData} and unit tests.
     * Reuses the exact same {@link #prepare1x} / {@link #prepareUpsampled} helpers as worldgen.
     */
    public static PreparedDetailData prepareDetailDataFromNative(
            int nativeI0, int nativeJ0, int nativeH, int nativeW, int scale, int pad,
            float[] paddedElev, float[] paddedClimate, boolean withMcInputs) {
        return prepareDetailDataFromNative(
                nativeI0, nativeJ0, nativeH, nativeW, scale, pad,
                paddedElev, paddedClimate, withMcInputs, false, null);
    }

    private static PreparedDetailData prepareDetailDataFromNative(
            int nativeI0, int nativeJ0, int nativeH, int nativeW, int scale, int pad,
            float[] paddedElev, float[] paddedClimate, boolean withMcInputs,
            boolean captureMacroOceanIsolation, MacroOceanIsolationSnapshot isolationSnapshot) {
        int pH = nativeH + 2 * pad;
        int pW = nativeW + 2 * pad;
        int nPlane = nativeH * nativeW;
        int pPlane = pH * pW;

        float[] rawElev = new float[nPlane];
        for (int r = 0; r < nativeH; r++) {
            System.arraycopy(paddedElev, (r + pad) * pW + pad, rawElev, r * nativeW, nativeW);
        }

        float[] rawClimate = null;
        int rawClimCh = 0;
        if (paddedClimate != null && pPlane > 0) {
            rawClimCh = paddedClimate.length / pPlane;
            if (rawClimCh >= 4) {
                rawClimate = new float[rawClimCh * nPlane];
                for (int ch = 0; ch < rawClimCh; ch++) {
                    for (int r = 0; r < nativeH; r++) {
                        System.arraycopy(
                                paddedClimate, ch * pPlane + (r + pad) * pW + pad,
                                rawClimate, ch * nPlane + r * nativeW, nativeW);
                    }
                }
            }
        }

        if (!withMcInputs || rawClimate == null) {
            return new PreparedDetailData(
                    rawElev, rawClimate, false, null, null, null, null, null, null, null, null);
        }

        short[] mcElevMeters = new short[nPlane];
        short[] mcBaseBiomeIds = new short[nPlane];
        float[] mcSlope = new float[nPlane];
        float[] mcTempC = new float[nPlane];
        float[] mcPrecip = new float[nPlane];
        boolean[] mcNearOcean = new boolean[nPlane];
        boolean[] mcRiverEnclosed = new boolean[nPlane];
        boolean[] mcMacroOceanIsolated = new boolean[nPlane];

        if (scale <= 1) {
            if (pad < 1) {
                throw new IllegalArgumentException("scale<=1 preparation requires pad>=1");
            }
            float[] elevPadded1 = cropFlatFromFlat(paddedElev, pW, pad - 1, pad - 1, nativeH + 2, nativeW + 2);
            HeightmapData data = prepare1x(
                    nativeI0, nativeJ0, nativeH, nativeW, rawElev, elevPadded1, rawClimate,
                    toFloorShorts(paddedElev), pad, captureMacroOceanIsolation, isolationSnapshot);
            short[][] hmPadded = new short[nativeH + 2][nativeW + 2];
            for (int r = 0; r < nativeH + 2; r++) {
                for (int c = 0; c < nativeW + 2; c++) {
                    float e = elevPadded1[r * (nativeW + 2) + c];
                    hmPadded[r][c] = (short) Math.max(-32768, Math.min(32767, (int) Math.floor(e)));
                }
            }
            for (int r = 0; r < nativeH; r++) {
                for (int c = 0; c < nativeW; c++) {
                    int idx = r * nativeW + c;
                    short elev = data.heightmap[r][c];
                    mcElevMeters[idx] = elev;
                    mcBaseBiomeIds[idx] = data.biomeIds[r][c];
                    mcSlope[idx] = TerrainDiffusionBiomeSource.computeLocalSlope(
                            hmPadded, nativeW + 2, nativeH + 2, c + 1, r + 1, NATIVE_RESOLUTION);
                    mcTempC[idx] = rawClimate[idx];
                    mcPrecip[idx] = Math.max(0f, rawClimate[2 * nPlane + idx]);
                    mcNearOcean[idx] = data.isNearOcean(c, r);
                    mcRiverEnclosed[idx] = data.isRiverEnclosed(c, r);
                    mcMacroOceanIsolated[idx] = data.isMacroOceanIsolated(c, r);
                }
            }
        } else {
            if (pad < 3) {
                throw new IllegalArgumentException("scale>1 preparation requires pad>=3");
            }
            float pixelSizeM = NATIVE_RESOLUTION / scale;
            int stripNativeH = Math.max(4, Math.min(nativeH, 128 / scale));
            int climChToCopy = Math.min(4, rawClimCh);
            int nBaseI = nativeI0 - pad;
            int nBaseJ = nativeJ0 - pad;
            int availNativePad = Math.max(2, pad - 1);
            int blockBiomePad = Math.min(BIOME_ELEV_PAD, Math.max(0, (availNativePad - 2) * scale));

            for (int r0 = 0; r0 < nativeH; r0 += stripNativeH) {
                int r1 = Math.min(nativeH, r0 + stripNativeH);
                int bi1 = (nativeI0 + r0) * scale - 1;
                int bi2 = (nativeI0 + r1) * scale + 1;
                int bj1 = nativeJ0 * scale - 1;
                int bj2 = (nativeJ0 + nativeW) * scale + 1;

                int i1n = Math.floorDiv(bi1, scale);
                int j1n = Math.floorDiv(bj1, scale);
                int i2n = -Math.floorDiv(-bi2, scale);
                int j2n = -Math.floorDiv(-bj2, scale);
                int i1p = i1n - availNativePad, j1p = j1n - availNativePad;
                int i2p = i2n + availNativePad, j2p = j2n + availNativePad;
                int sNH = i2p - i1p, sNW = j2p - j1p;
                int srcR0 = i1p - nBaseI;
                int srcC0 = j1p - nBaseJ;

                float[] subElev = cropFlatFromFlat(paddedElev, pW, srcR0, srcC0, sNH, sNW);
                float[] subClim = new float[climChToCopy * sNH * sNW];
                for (int ch = 0; ch < climChToCopy; ch++) {
                    for (int sr = 0; sr < sNH; sr++) {
                        System.arraycopy(
                                paddedClimate, ch * pPlane + (srcR0 + sr) * pW + srcC0,
                                subClim, ch * sNH * sNW + sr * sNW, sNW);
                    }
                }

                HeightmapData strip = prepareUpsampled(
                        bi1, bj1, bi2, bj2, scale, i1n, j1n, sNH, sNW, availNativePad, blockBiomePad,
                        subElev, subClim, captureMacroOceanIsolation, isolationSnapshot);
                int stripPlane = strip.width * strip.height;
                for (int r = r0; r < r1; r++) {
                    int localZ = 1 + (r - r0) * scale;
                    for (int c = 0; c < nativeW; c++) {
                        int localX = 1 + c * scale;
                        int idx = r * nativeW + c;
                        int sIdx = localZ * strip.width + localX;
                        short elev = strip.heightmap[localZ][localX];
                        mcElevMeters[idx] = elev;
                        mcBaseBiomeIds[idx] = strip.biomeIds[localZ][localX];
                        mcSlope[idx] = TerrainDiffusionBiomeSource.computeLocalSlope(
                                strip.heightmap, strip.width, strip.height, localX, localZ, pixelSizeM);
                        mcTempC[idx] = strip.climate[sIdx];
                        mcPrecip[idx] = Math.max(0f, strip.climate[2 * stripPlane + sIdx]);
                        mcNearOcean[idx] = strip.isNearOcean(localX, localZ);
                        mcRiverEnclosed[idx] = strip.isRiverEnclosed(localX, localZ);
                        mcMacroOceanIsolated[idx] = strip.isMacroOceanIsolated(localX, localZ);
                    }
                }
            }
        }

        return new PreparedDetailData(rawElev, rawClimate, true,
                mcElevMeters, mcBaseBiomeIds, mcSlope, mcTempC, mcPrecip,
                mcNearOcean, mcRiverEnclosed, mcMacroOceanIsolated);
    }

    /**
     * Run elevation and climate inference on the inference thread.
     *
     * @return float[2]: [0] = elev (H*W), [1] = climate (5*H*W, or null)
     */
    public static float[][] getPipelineData(int i1, int j1, int i2, int j2, boolean withClimate) throws Exception {
        return submitToInferenceThread(() -> getInstance().pipeline.get(i1, j1, i2, j2, withClimate));
    }

    /**
     * Fetch a coarse tensor slice on the inference thread.
     * Coordinates are in coarse index units (1 unit = 256 native pixels).
     *
     * @return FloatTensor with shape [7, ci1-ci0, cj1-cj0]
     */
    public static FloatTensor getPipelineCoarse(int ci0, int cj0, int ci1, int cj1) throws Exception {
        return submitToInferenceThread(() -> {
            WorldPipeline pipeline = getInstance().pipeline;
            FloatTensor slice = pipeline.getCoarseSlice(ci0, cj0, ci1, cj1);
            populateCoarseCache(slice, ci0, cj0, ci1, cj1);
            if (!COARSE_CACHE.containsKey(coarseCacheKey(-32, -32))
                    && pipeline.isCoarseRangeCached(-32, -32, 48, 48)) {
                FloatTensor interior = pipeline.getCoarseSlice(-32, -32, 48, 48);
                populateCoarseCache(interior, -32, -32, 48, 48);
            }
            return slice;
        });
    }

    /**
     * Change the world seed used by the pipeline and clear all caches.
     * Note: this also affects terrain generation for new Minecraft chunks.
     */
    public static void changeSeedFromExplorer(long newSeed) throws Exception {
        submitToInferenceThread(() -> {
            LocalTerrainProvider provider = getInstance();
            provider.pipeline.setSeed(newSeed);
            instanceSeed = newSeed;
            CACHE.clear();
            PENDING.clear();
            COARSE_CACHE.clear();
            return null;
        });
    }

    /** Change to a random new seed; returns the new seed value. */
    public static long generateRandomSeedFromExplorer() throws Exception {
        long newSeed = new Random().nextLong();
        changeSeedFromExplorer(newSeed);
        return newSeed;
    }

    private static <T> T submitToInferenceThread(Callable<T> task) throws Exception {
        return INFERENCE_EXECUTOR.submit(task).get();
    }

    /**
     * Returns a cached full-resolution heightmap tile if already present, without
     * triggering diffusion inference or model loading.
     */
    public static HeightmapData getCachedHeightmap(int i1, int j1, int i2, int j2) {
        CacheEntry cached = CACHE.get(new CacheKey(i1, j1, i2, j2));
        if (cached != null) {
            cached.lastAccessed.set(CACHE_CLOCK.incrementAndGet());
            return cached.data;
        }
        return null;
    }

    /**
     * Lock-free lookup of an already-cached coarse sample without triggering
     * inference or submitting tasks to {@code INFERENCE_EXECUTOR}.
     */
    public static CoarseSample getCachedCoarseSample(int blockX, int blockZ) {
        int[] coarseCoords = blockToCoarseCoords(blockX, blockZ);
        int ci = coarseCoords[0];
        int cj = coarseCoords[1];
        long key = coarseCacheKey(ci, cj);
        CoarseSample cached = COARSE_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        TestCoarseSupplier testCoarse = TEST_COARSE_SUPPLIER;
        if (testCoarse != null) {
            CoarseSample sample = testCoarse.sampleCoarse(ci, cj, false);
            if (sample != null) {
                putCoarseCache(key, sample);
            }
            return sample;
        }
        return null;
    }

    /**
     * Returns the physical block width of one coarse pixel at the current world scale.
     */
    public static int blocksPerCoarsePixel() {
        return 32 * WorldPipelineModelConfig.latentCompression() * WorldScaleManager.getCurrentScale();
    }

    /**
     * Populates {@code COARSE_CACHE} for the tile's surrounding coarse ring on the
     * inference thread (already resident in {@code MemoryTileStore} after
     * {@code pipeline.get(..., true)}).
     */
    private MacroOceanIsolationSnapshot captureMacroOceanIsolationSnapshot(
            int i1, int j1, int i2, int j2, int scale) {
        if (pipeline == null) {
            return null;
        }
        int s = 32 * WorldPipelineModelConfig.latentCompression();
        int ci0 = Math.floorDiv(i1, s) - 1;
        int cj0 = Math.floorDiv(j1, s) - 1;
        int ci1 = -Math.floorDiv(-i2, s) + 1;
        int cj1 = -Math.floorDiv(-j2, s) + 1;
        if (pipeline.isCoarseRangeCached(ci0, cj0, ci1, cj1)) {
            FloatTensor slice = pipeline.getCoarseSlice(ci0, cj0, ci1, cj1);
            populateCoarseCache(slice, ci0, cj0, ci1, cj1);
            Map<Long, Short> elevations = new java.util.HashMap<>();
            int h = ci1 - ci0;
            int w = cj1 - cj0;
            int plane = h * w;
            if (slice != null && slice.data.length >= 7 * plane) {
                for (int r = 0; r < h; r++) {
                    for (int c = 0; c < w; c++) {
                        CoarseSample sample = coarseSampleFromSlice(slice, r * w + c, plane);
                        if (sample != null) {
                            elevations.put(
                                    coarseCacheKey(ci0 + r, cj0 + c), sample.elevMeters);
                        }
                    }
                }
            }
            return new MacroOceanIsolationSnapshot(elevations, s * scale);
        }
        return null;
    }

    /**
     * Converts block coordinates to coarse pixel indices {@code [ci, cj]}.
     */
    public static int[] blockToCoarseCoords(int blockX, int blockZ) {
        int blocksPerCoarse = blocksPerCoarsePixel();
        return new int[] {
                Math.floorDiv(blockZ, blocksPerCoarse),
                Math.floorDiv(blockX, blocksPerCoarse)
        };
    }

    /**
     * Samples coarse elevation and climate for {@code (blockX, blockZ)} without
     * running the base or decoder diffusion models.
     *
     * <p>
     * When {@code allowCompute} is false, only already-cached coarse data is
     * read (never triggering ONNX inference or blocking on
     * {@code INFERENCE_EXECUTOR}).
     */
    public static CoarseSample sampleCoarseAtBlock(int blockX, int blockZ, boolean allowCompute) {
        int[] coarseCoords = blockToCoarseCoords(blockX, blockZ);
        int ci = coarseCoords[0];
        int cj = coarseCoords[1];
        long key = coarseCacheKey(ci, cj);

        CoarseSample cached = COARSE_CACHE.get(key);
        if (cached != null) {
            return cached;
        }

        TestCoarseSupplier testCoarse = TEST_COARSE_SUPPLIER;
        if (testCoarse != null) {
            CoarseSample sample = testCoarse.sampleCoarse(ci, cj, allowCompute);
            if (sample != null) {
                putCoarseCache(key, sample);
            }
            return sample;
        }

        LocalTerrainProvider provider = INSTANCE;
        if (provider == null || provider.pipeline == null) {
            return null;
        }

        if (!allowCompute && !provider.pipeline.isCoarseRangeCached(ci, cj, ci + 1, cj + 1)) {
            return null;
        }

        try {
            return submitToInferenceThread(() -> {
                CoarseSample existing = COARSE_CACHE.get(key);
                if (existing != null) {
                    return existing;
                }

                if (!allowCompute) {
                    return null;
                }

                FloatTensor slice = provider.pipeline.getCoarseSlice(ci, cj, ci + 1, cj + 1);
                populateCoarseCache(slice, ci, cj, ci + 1, cj + 1);
                return COARSE_CACHE.get(key);
            });
        } catch (Exception e) {
            LOG.warn("Coarse biome sample failed at coarse ({}, {}): {}", ci, cj, e.getMessage());
            return null;
        }
    }

    /**
     * @return A hash of a row-column index pair as a single long; last 32 bits of
     *         row followed by last 32 bits of column.
     */
    private static long coarseCacheKey(int ci, int cj) {
        return (((long) ci) << 32) ^ (cj & 0xffffffffL);
    }

    private static void putCoarseCache(long key, CoarseSample sample) {
        // if coarse cache full, evict MAX_CACHE_SIZE_HEADROOM entries
        if (COARSE_CACHE.size() >= MAX_COARSE_CACHE_SIZE) {
            COARSE_CACHE.entrySet().stream().limit(MAX_CACHE_SIZE_HEADROOM).map(Map.Entry::getKey)
                    .forEach(COARSE_CACHE::remove);
        }
        COARSE_CACHE.put(key, sample);
    }

    private static void populateCoarseCache(FloatTensor slice, int ci0, int cj0, int ci1, int cj1) {
        int h = ci1 - ci0;
        int w = cj1 - cj0;
        int plane = h * w;
        if (slice == null || slice.data.length < 7 * plane) {
            return;
        }
        for (int r = 0; r < h; r++) {
            for (int c = 0; c < w; c++) {
                int px = r * w + c;
                CoarseSample sample = coarseSampleFromSlice(slice, px, plane);
                if (sample != null) {
                    putCoarseCache(coarseCacheKey(ci0 + r, cj0 + c), sample);
                }
            }
        }
    }

    private static CoarseSample coarseSampleFromSlice(FloatTensor slice, int pixel, int plane) {
        float weight = slice.data[6 * plane + pixel];
        if (weight <= 1e-6f) {
            return null;
        }
        float elevSqrt = slice.data[pixel] / weight;
        float elevRaw = Math.signum(elevSqrt) * elevSqrt * elevSqrt;
        short elevMeters = (short) Math.max(
                Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(elevRaw)));
        float tempC = slice.data[2 * plane + pixel] / weight;
        float precip = Math.max(0f, slice.data[4 * plane + pixel] / weight);
        return new CoarseSample(elevMeters, tempC, precip);
    }

    /**
     * Fetch heightmap for a block-coordinate region (i=Z, j=X).
     * Coordinates are in block space; scale from config determines blocks per
     * native pixel.
     * Blocks the calling thread until the tile is ready (one tile can take 10–30+
     * seconds).
     * If the caller is the server or a chunk worker, the game will stall until this
     * returns.
     */
    public HeightmapData fetchHeightmap(int i1, int j1, int i2, int j2) {
        CacheKey key = new CacheKey(i1, j1, i2, j2);
        CacheEntry cached = CACHE.get(key);
        if (cached != null) {
            cached.lastAccessed.set(CACHE_CLOCK.incrementAndGet());
            return cached.data;
        }

        TestHeightmapSupplier testSupplier = TEST_HEIGHTMAP_SUPPLIER;
        if (testSupplier != null) {
            HeightmapData data = testSupplier.fetchHeightmap(i1, j1, i2, j2);
            CACHE.put(key, new CacheEntry(data, new AtomicLong(CACHE_CLOCK.incrementAndGet())));
            evictLruTo(MAX_CACHE_SIZE);
            return data;
        }

        return this.genHeightmap(key, i1, j1, i2, j2);
    }

    private HeightmapData genHeightmap(CacheKey key, int i1, int j1, int i2, int j2) {
        int scale = WorldScaleManager.getCurrentScale();
        FutureTask<HeightmapData> task = new FutureTask<>(() -> {
            long computedWindowCountBefore = pipeline.getTotalComputedWindowCount();
            HeightmapData data = scale <= 1
                    ? handle1x(i1, j1, i2, j2)
                    : handleUpsampled(i1, j1, i2, j2, scale);
            long computedWindowCountAfter = pipeline.getTotalComputedWindowCount();

            long newlyComputedWindowCount = computedWindowCountAfter - computedWindowCountBefore;
            int regionWidth = j2 - j1;
            int regionHeight = i2 - i1;
            LOG.info(
                    "Terrain Diffusion ({}) finished generating region {}x{} ({} newly computed windows)",
                    OnnxModel.getResolvedInferenceProvider(), regionWidth, regionHeight, newlyComputedWindowCount);
            CACHE.put(key, new CacheEntry(data, new AtomicLong(CACHE_CLOCK.incrementAndGet())));
            evictLruTo(MAX_CACHE_SIZE);
            PENDING.remove(key);
            return data;
        });
        Future<HeightmapData> existing = PENDING.putIfAbsent(key, task);
        FutureTask<HeightmapData> toRun = (existing == null) ? task : (FutureTask<HeightmapData>) existing;
        if (existing == null) {
            int regionWidth = j2 - j1;
            int regionHeight = i2 - i1;
            LOG.info(
                    "Terrain Diffusion ({}) uncached region requested: ({}, {})-({}, {}) size {}x{}",
                    OnnxModel.getResolvedInferenceProvider(), j1, i1, j2, i2, regionWidth, regionHeight);
            INFERENCE_EXECUTOR.submit(toRun);
        }
        try {
            return toRun.get();
        } catch (Exception e) {
            PENDING.remove(key);
            throw new RuntimeException("Terrain tile failed: " + key, e);
        }
    }

    private static void evictLruTo(int maxSize) {
        int headroomHalf = MAX_CACHE_SIZE_HEADROOM / 2;
        if (CACHE.size() > maxSize + headroomHalf) {
            CACHE.entrySet().stream()
                    .sorted(Comparator.comparingLong(e -> e.getValue().lastAccessed.get()))
                    .limit(MAX_CACHE_SIZE_HEADROOM)
                    .map(Map.Entry::getKey)
                    .forEach(CACHE::remove);
        }
    }

    // =========================================================================
    // Scale == 1: block coords == native pixel coords
    // =========================================================================

    private HeightmapData handle1x(int i1, int j1, int i2, int j2) {
        int H = i2 - i1, W = j2 - j1;
        int pad = BIOME_ELEV_PAD;

        float[] elevBiomePaddedFlat = pipeline.get(i1 - pad, j1 - pad, i2 + pad, j2 + pad, false)[0];
        float[] elevPadded = cropFlatFromFlat(elevBiomePaddedFlat, W + 2 * pad, pad - 1, pad - 1, H + 2, W + 2);
        float[][] out = pipeline.get(i1, j1, i2, j2, true);
        MacroOceanIsolationSnapshot isolationSnapshot = captureMacroOceanIsolationSnapshot(
                i1, j1, i2, j2, 1);
        return prepare1x(i1, j1, H, W, out[0], elevPadded, out[1],
                toFloorShorts(elevBiomePaddedFlat), pad, true, isolationSnapshot);
    }

    static HeightmapData prepare1x(int i1, int j1, int H, int W,
                                   float[] elevFlat, float[] elevPadded, float[] climate) {
        return prepare1x(i1, j1, H, W, elevFlat, elevPadded, climate, null, 0);
    }

    static HeightmapData prepare1x(int i1, int j1, int H, int W,
                                   float[] elevFlat, float[] elevPadded, float[] climate,
                                   short[] elevBiomePadded, int elevBiomePad) {
        return prepare1x(i1, j1, H, W, elevFlat, elevPadded, climate,
                elevBiomePadded, elevBiomePad, false, null);
    }

    static HeightmapData prepare1x(int i1, int j1, int H, int W,
                                   float[] elevFlat, float[] elevPadded, float[] climate,
                                   short[] elevBiomePadded, int elevBiomePad,
                                   boolean captureMacroOceanIsolation,
                                   MacroOceanIsolationSnapshot isolationSnapshot) {
        short[] biomeFlat = BiomeClassifier.classify(elevFlat, climate, i1, j1, elevPadded, H, W, NATIVE_RESOLUTION);
        return buildHeightmapData(i1, j1, elevFlat, biomeFlat, climate,
                elevBiomePadded, elevBiomePad, H, W, captureMacroOceanIsolation, isolationSnapshot);
    }

    // =========================================================================
    // Scale > 1: pipeline at native res → bilinear upsample to block res
    // =========================================================================

    private HeightmapData handleUpsampled(int i1, int j1, int i2, int j2, int scale) {
        int pad = BIOME_ELEV_PAD;
        // Convert block coords to native pixel coords
        int i1n = Math.floorDiv(i1, scale);
        int j1n = Math.floorDiv(j1, scale);
        int i2n = -Math.floorDiv(-i2, scale);
        int j2n = -Math.floorDiv(-j2, scale);

        // Enough native padding for BIOME_ELEV_PAD upsampled block neighbors + bilinear margin
        int nativePad = Math.max(2, -Math.floorDiv(-pad, scale) + 2);
        int i1p = i1n - nativePad, j1p = j1n - nativePad;
        int i2p = i2n + nativePad, j2p = j2n + nativePad;
        int nH = i2p - i1p, nW = j2p - j1p;

        float[][] out = pipeline.get(i1p, j1p, i2p, j2p, true);
        MacroOceanIsolationSnapshot isolationSnapshot = captureMacroOceanIsolationSnapshot(
                i1n, j1n, i2n, j2n, scale);
        return prepareUpsampled(i1, j1, i2, j2, scale, i1n, j1n, nH, nW,
                nativePad, pad, out[0], out[1], true, isolationSnapshot);
    }

    static HeightmapData prepareUpsampled(int i1, int j1, int i2, int j2, int scale,
                                          int i1n, int j1n, int nH, int nW,
                                          float[] elevNativeFlat, float[] climateNativeFlat) {
        return prepareUpsampled(i1, j1, i2, j2, scale, i1n, j1n, nH, nW, 2, 0, elevNativeFlat, climateNativeFlat);
    }

    static HeightmapData prepareUpsampled(int i1, int j1, int i2, int j2, int scale,
                                          int i1n, int j1n, int nH, int nW,
                                          int nativePad, int blockBiomePad,
                                          float[] elevNativeFlat, float[] climateNativeFlat) {
        return prepareUpsampled(i1, j1, i2, j2, scale, i1n, j1n, nH, nW,
                nativePad, blockBiomePad, elevNativeFlat, climateNativeFlat, false, null);
    }

    static HeightmapData prepareUpsampled(int i1, int j1, int i2, int j2, int scale,
                                          int i1n, int j1n, int nH, int nW,
                                          int nativePad, int blockBiomePad,
                                          float[] elevNativeFlat, float[] climateNativeFlat,
                                          boolean captureMacroOceanIsolation,
                                          MacroOceanIsolationSnapshot isolationSnapshot) {
        int H = i2 - i1, W = j2 - j1;
        float pixelSizeM = NATIVE_RESOLUTION / scale;

        // Bilinear upsample elevation: (nH, nW) → (nH*scale, nW*scale)
        float[][] elevNative2D = to2D(elevNativeFlat, nH, nW);
        float[][] elevUp = LaplacianUtils.bilinearResize(elevNative2D, nH * scale, nW * scale);

        // Crop offsets in the upsampled array
        int padUp = nativePad * scale;
        int offsetI = i1 - i1n * scale;
        int offsetJ = j1 - j1n * scale;
        int cropI1 = padUp + offsetI;
        int cropJ1 = padUp + offsetJ;

        float[] elevSmooth = cropFlat(elevUp, cropI1, cropJ1, H, W, nH * scale, nW * scale);
        float[] elevPadded = cropFlat(elevUp, cropI1 - 1, cropJ1 - 1, H + 2, W + 2, nH * scale, nW * scale);
        short[] elevBiomePadded = null;

        // Upsample climate (4, nH, nW) → (4, H, W)
        float[] climate = upsampleClimate(climateNativeFlat, nH, nW, cropI1, cropJ1, H, W, scale, nH * scale,
                nW * scale);

        float[] elevOut;
        if (blockBiomePad > 0) {
            int paddedH = H + 2 * blockBiomePad;
            int paddedW = W + 2 * blockBiomePad;
            float[] biomeElevSmooth = cropFlat(
                    elevUp, cropI1 - blockBiomePad, cropJ1 - blockBiomePad,
                    paddedH, paddedW, nH * scale, nW * scale);
            float[] biomeElevHalo = cropFlat(
                    elevUp, cropI1 - blockBiomePad - 1, cropJ1 - blockBiomePad - 1,
                    paddedH + 2, paddedW + 2, nH * scale, nW * scale);
            float[] biomeElevNoisy = addElevationNoise(
                    biomeElevSmooth, biomeElevHalo,
                    i1 - blockBiomePad, j1 - blockBiomePad,
                    paddedH, paddedW, pixelSizeM);
            elevBiomePadded = toFloorShorts(biomeElevNoisy);
            elevOut = cropFlatFromFlat(
                    biomeElevNoisy, paddedW, blockBiomePad, blockBiomePad, H, W);
        } else {
            elevOut = addElevationNoise(elevSmooth, elevPadded, i1, j1, H, W, pixelSizeM);
        }

        short[] biomeFlat = BiomeClassifier.classify(elevSmooth, climate, i1, j1, elevPadded, H, W, pixelSizeM);
        return buildHeightmapData(i1, j1, elevOut, biomeFlat, climate,
                elevBiomePadded, blockBiomePad, H, W, captureMacroOceanIsolation, isolationSnapshot);
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private static float[] addElevationNoise(float[] elevSmooth, float[] elevPadded,
            int i1, int j1, int H, int W, float pixelSizeM) {
        float[] slopeGradient = sobelGradient(elevPadded, H + 2, W + 2, H, W);
        float[] elevOut = elevSmooth.clone();
        float normFactor = 40f * pixelSizeM / NATIVE_RESOLUTION;
        float ampC = 100f * pixelSizeM / NATIVE_RESOLUTION;
        float ampF = 70f * pixelSizeM / NATIVE_RESOLUTION;

        for (int r = 0; r < H; r++) {
            for (int c = 0; c < W; c++) {
                int idx = r * W + c;
                float e = elevSmooth[idx];
                if (e < 0f)
                    continue;

                float grad = slopeGradient[idx];
                float sf = Math.min(1f, grad / normFactor);
                sf = sf * sf * (float) Math.sqrt(sf);

                float nx = j1 + c, ny = i1 + r;
                elevOut[idx] = e
                        + ELEV_NOISE_COARSE.GetNoise(nx, ny) * ampC * sf
                        + ELEV_NOISE_FINE.GetNoise(nx, ny) * ampF * sf;
            }
        }
        return elevOut;
    }

    private static float[] sobelGradient(float[] padded, int pH, int pW, int H, int W) {
        final float[] SOBEL_X = { -1, 0, 1, -2, 0, 2, -1, 0, 1 };
        final float[] SOBEL_Y = { -1, -2, -1, 0, 0, 0, 1, 2, 1 };
        float[] result = new float[H * W];
        for (int r = 0; r < H; r++) {
            for (int c = 0; c < W; c++) {
                float dx = 0, dy = 0;
                for (int k = 0; k < 9; k++) {
                    float v = padded[(r + k / 3) * pW + (c + k % 3)];
                    dx += v * SOBEL_X[k];
                    dy += v * SOBEL_Y[k];
                }
                dx /= 8f;
                dy /= 8f;
                result[r * W + c] = (float) Math.sqrt(dx * dx + dy * dy);
            }
        }
        return result;
    }

    private static float[] upsampleClimate(float[] climNative, int nH, int nW,
            int cropI1, int cropJ1, int H, int W,
            int scale, int upH, int upW) {
        if (climNative == null)
            return null;
        float[] result = new float[4 * H * W];
        for (int ch = 0; ch < 4; ch++) {
            float[][] chNative = new float[nH][nW];
            for (int r = 0; r < nH; r++)
                System.arraycopy(climNative, ch * nH * nW + r * nW, chNative[r], 0, nW);
            float[][] chUp = LaplacianUtils.bilinearResize(chNative, upH, upW);
            for (int r = 0; r < H; r++)
                for (int c = 0; c < W; c++)
                    result[ch * H * W + r * W + c] = chUp[cropI1 + r][cropJ1 + c];
        }
        return result;
    }

    private static float[] cropFlatFromFlat(float[] src, int srcW, int r0, int c0, int H, int W) {
        float[] out = new float[H * W];
        for (int r = 0; r < H; r++) {
            System.arraycopy(src, (r0 + r) * srcW + c0, out, r * W, W);
        }
        return out;
    }

    private static float[] cropFlat(float[][] src, int r0, int c0, int H, int W, int srcH, int srcW) {
        float[] out = new float[H * W];
        for (int r = 0; r < H; r++) {
            int sr = Math.max(0, Math.min(srcH - 1, r0 + r));
            for (int c = 0; c < W; c++)
                out[r * W + c] = src[sr][Math.max(0, Math.min(srcW - 1, c0 + c))];
        }
        return out;
    }

    private static float[][] to2D(float[] flat, int H, int W) {
        float[][] a = new float[H][W];
        for (int r = 0; r < H; r++)
            System.arraycopy(flat, r * W, a[r], 0, W);
        return a;
    }

    private static short[] toFloorShorts(float[] elevFlat) {
        short[] out = new short[elevFlat.length];
        for (int i = 0; i < elevFlat.length; i++) {
            out[i] = (short) Math.max(-32768, Math.min(32767, (int) Math.floor(elevFlat[i])));
        }
        return out;
    }

    private static HeightmapData buildHeightmapData(int i1, int j1,
            float[] elevFlat, short[] biomeFlat, float[] climate,
            short[] elevPadded, int elevPad, int H, int W,
            boolean captureMacroOceanIsolation, MacroOceanIsolationSnapshot isolationSnapshot) {
        short[][] heightmap = new short[H][W];
        short[][] biomeIds = new short[H][W];
        for (int r = 0; r < H; r++)
            for (int c = 0; c < W; c++) {
                float e = elevFlat[r * W + c];
                heightmap[r][c] = (short) Math.max(-32768, Math.min(32767, (int) Math.floor(e)));
                biomeIds[r][c] = biomeFlat[r * W + c];
            }
        boolean[] macroOceanIsolated = null;
        if (captureMacroOceanIsolation) {
            int coarseStride = blocksPerCoarsePixel();
            Map<Long, Boolean> isolationByCell = new java.util.HashMap<>();
            macroOceanIsolated = new boolean[H * W];
            for (int r = 0; r < H; r++) {
                for (int c = 0; c < W; c++) {
                    int blockX = j1 + c;
                    int blockZ = i1 + r;
                    long cellKey = coarseCacheKey(
                            Math.floorDiv(blockZ, coarseStride), Math.floorDiv(blockX, coarseStride));
                    macroOceanIsolated[r * W + c] = isolationByCell.computeIfAbsent(cellKey,
                            key -> isolationSnapshot != null
                                    && Boolean.TRUE.equals(isolationSnapshot.evaluate(blockX, blockZ)));
                }
            }
        }
        return new HeightmapData(
                heightmap, biomeIds, W, H, climate, elevPadded, elevPad, macroOceanIsolated);
    }
}

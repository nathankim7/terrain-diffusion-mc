package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.pipeline.BiomeNeighborhood.MacroOceanIsolationSnapshot;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BiomeNeighborhoodTest {

    @Test
    void biomeElevationPaddingCoversCoastAndRiverRadii() {
        assertEquals(
                BiomeNeighborhood.COAST_RADIUS_BLOCKS + BiomeNeighborhood.RIVER_LAND_RADIUS_BLOCKS,
                BiomeNeighborhood.BIOME_ELEV_PAD);
        assertEquals(BiomeNeighborhood.BIOME_ELEV_PAD, LocalTerrainProvider.BIOME_ELEV_PAD);
    }

    @Test
    void isNearOceanRespectsRadiusElevationBandAndExcludesEnclosedChannels() {
        // Open ocean at x < 0, low dry land at x >= 0.
        BiomeNeighborhood.ElevationGrid openCoast = (lx, lz, dx, dz) -> (lx + dx < 0) ? (short) -10 : (short) 10;
        assertTrue(BiomeNeighborhood.isNearOcean(openCoast, (short) 10, BiomeNeighborhood.COAST_RADIUS_BLOCKS - 1, 0));
        assertFalse(BiomeNeighborhood.isNearOcean(openCoast, (short) 10, BiomeNeighborhood.COAST_RADIUS_BLOCKS, 0));
        assertFalse(BiomeNeighborhood.isNearOcean(
                openCoast, (short) (BiomeNeighborhood.COAST_MAX_ELEV_METERS + 1), 1, 0));

        // Narrow 16-block inland channel flanked by dry land must not mark its banks as coastal ocean.
        BiomeNeighborhood.ElevationGrid enclosedChannel = (lx, lz, dx, dz) -> {
            int mod = Math.floorMod(lx + dx, 64);
            return (mod < 16) ? (short) -20 : (short) 10;
        };
        assertFalse(BiomeNeighborhood.isNearOcean(enclosedChannel, (short) 10, 16, 0));
        assertFalse(BiomeNeighborhood.isNearOcean(enclosedChannel, (short) 10, 63, 0));
    }

    @Test
    void isRiverEnclosedRequiresShallowSubmergedColumnWithOpposingBanks() {
        BiomeNeighborhood.ElevationGrid channel = (lx, lz, dx, dz) -> {
            int x = lx + dx;
            return (x >= 0 && x < 16) ? (short) -20 : (short) 10;
        };
        assertTrue(BiomeNeighborhood.isRiverEnclosed(channel, (short) -20, 8, 0));
        assertFalse(BiomeNeighborhood.isRiverEnclosed(channel, (short) 10, 20, 0));
        assertFalse(BiomeNeighborhood.isRiverEnclosed(
                channel, (short) -(BiomeNeighborhood.RIVER_MAX_DEPTH_METERS + 1), 8, 0));

        BiomeNeighborhood.ElevationGrid openOcean = (lx, lz, dx, dz) -> (short) -20;
        assertFalse(BiomeNeighborhood.isRiverEnclosed(openOcean, (short) -20, 0, 0));
    }

    @Test
    void isMacroOceanIsolatedRequiresFullRingAndMinimumOceanNeighbors() {
        // Missing one neighbor -> null.
        assertNull(BiomeNeighborhood.isMacroOceanIsolated(0, 0, (ci, cj) -> (ci == 1 && cj == 1) ? null : (short) -100));

        // Exactly 4 ocean neighbors -> false (requires >= 5).
        assertEquals(Boolean.FALSE, BiomeNeighborhood.isMacroOceanIsolated(
                0, 0, (ci, cj) -> (ci < 0 || (ci == 0 && cj == -1)) ? (short) -100 : (short) 50));

        // Exactly 5 ocean neighbors -> true.
        assertEquals(Boolean.TRUE, BiomeNeighborhood.isMacroOceanIsolated(
                0, 0, (ci, cj) -> (ci <= 0) ? (short) -100 : (short) 50));

        Map<Long, Short> snapshotMap = new HashMap<>();
        for (int dr = -1; dr <= 1; dr++) {
            for (int dc = -1; dc <= 1; dc++) {
                snapshotMap.put(BiomeNeighborhood.coarseCellKey(dr, dc), dr <= 0 ? (short) -100 : (short) 50);
            }
        }
        MacroOceanIsolationSnapshot snapshot = new MacroOceanIsolationSnapshot(snapshotMap, 128);
        assertEquals(Boolean.TRUE, snapshot.evaluate(0, 0));
        assertNull(snapshot.evaluate(1024, 1024));
    }

    @Test
    void computeLocalSlopeMatchesBetweenPaddedGridAndHeightmapInterior() {
        short[][] heightmap = {
                { 10, 20, 30 },
                { 10, 25, 40 },
                { 10, 30, 50 }
        };
        BiomeNeighborhood.ElevationGrid grid = (lx, lz, dx, dz) -> heightmap[lz + dz][lx + dx];
        float fromMap = BiomeNeighborhood.computeLocalSlope(heightmap, 3, 3, 1, 1, 2.0f);
        float fromGrid = BiomeNeighborhood.computeLocalSlope(grid, 1, 1, 2.0f);
        assertEquals(fromMap, fromGrid, 1e-6f);
        assertEquals((float) Math.hypot(15.0, 5.0) / 2.0f, fromGrid, 1e-6f);
    }
}

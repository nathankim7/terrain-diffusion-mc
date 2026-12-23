package com.github.xandergos.terraindiffusionmc.explorer;

import com.github.xandergos.terraindiffusionmc.infinitetensor.FloatTensor;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoarseElevationHistogramTest {

    @Test
    void alignedAutomaticBinsIncludeBothExtremesAndPutZeroWithLand() {
        assertAlignedExtremes(new float[] { -0.125f, 0.0f, 9.625f }, 80);
        assertAlignedExtremes(new float[] { -12.1f, 0.0f, 21.2f }, 100);
    }

    private static void assertAlignedExtremes(float[] elevations, int binCount) {
        int plane = elevations.length;
        FloatTensor slice = new FloatTensor(new int[] { 7, 1, plane });
        System.arraycopy(elevations, 0, slice.data, 0, plane);
        for (int i = 0; i < plane; i++) {
            slice.data[6 * plane + i] = 1.0f;
        }

        CoarseElevationHistogram.Result result = CoarseElevationHistogram.compute(
                slice, "test", 0, 1, 0, plane,
                new CoarseElevationHistogram.Options(0, binCount, null, null, true, false, false));

        int counted = 0;
        for (CoarseElevationHistogram.Bin bin : result.bins()) {
            counted += bin.count();
        }
        assertEquals(plane, counted, "Every sample must fit inside the outward-rounded bounds");
        assertTrue(result.bins().getFirst().left() <= elevations[0]);
        assertTrue(result.bins().getLast().right() >= elevations[plane - 1]);

        int zeroBin = 0;
        while (zeroBin < result.bins().size() - 1 && result.bins().get(zeroBin + 1).left() <= 0.0) {
            zeroBin++;
        }
        assertEquals(0.0, result.bins().get(zeroBin).left());
        assertTrue(result.bins().get(zeroBin).right() > 0.0);
        assertEquals(1, result.bins().get(zeroBin).count());
    }
}

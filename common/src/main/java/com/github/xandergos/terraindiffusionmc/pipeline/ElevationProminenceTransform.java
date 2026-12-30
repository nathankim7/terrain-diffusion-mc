package com.github.xandergos.terraindiffusionmc.pipeline;

/**
 * Stateless meter-space elevation transform that lowers broad regional foothill aprons
 * while preserving local positive peak relief above the regional coarse baseline.
 *
 * <p>Uses an asymmetric C1 positive-relief formula on land ({@code m > 0}):
 * {@code m' = alpha * m + (1 - alpha) * smoothPos(m - max(0, m_coarse))}, where
 * {@code smoothPos(d) = d > 0 ? d * d / (d + SMOOTH_KNEE_METERS) : 0}.
 * This guarantees ocean invariance ({@code m <= 0}), coastline continuity ({@code m -> 0+}),
 * strictly positive inland valley drainage ({@code m' >= alpha * m > 0}), and no ceiling
 * inflation ({@code m' <= m}).
 */
public final class ElevationProminenceTransform {

    public static final float MIN_BASE_ELEVATION_SCALE = 0.1f;
    public static final float MAX_BASE_ELEVATION_SCALE = 1.0f;
    public static final float IDENTITY_SCALE = 1.0f;
    public static final float SMOOTH_KNEE_METERS = 50.0f;

    private ElevationProminenceTransform() {
    }

    /**
     * Sanitizes a double scale parameter into {@code [0.1f, 1.0f]}, mapping non-finite
     * values to {@link #IDENTITY_SCALE} and clamping in double precision before narrowing.
     */
    public static float sanitizeScale(double value) {
        if (!Double.isFinite(value)) {
            return IDENTITY_SCALE;
        }
        double clamped = Math.max(MIN_BASE_ELEVATION_SCALE, Math.min(MAX_BASE_ELEVATION_SCALE, value));
        return (float) clamped;
    }

    /**
     * Sanitizes a float scale parameter into {@code [0.1f, 1.0f]}, mapping non-finite
     * values to {@link #IDENTITY_SCALE}.
     */
    public static float sanitizeScale(float value) {
        if (!Float.isFinite(value)) {
            return IDENTITY_SCALE;
        }
        return Math.max(MIN_BASE_ELEVATION_SCALE, Math.min(MAX_BASE_ELEVATION_SCALE, value));
    }

    /**
     * Returns true when {@code baseElevationScale} reduces to the exact identity transform.
     */
    public static boolean isIdentity(float baseElevationScale) {
        return sanitizeScale(baseElevationScale) >= MAX_BASE_ELEVATION_SCALE;
    }

    /**
     * Returns canonical IEEE 754 float bits for cache-key comparison after sanitization.
     */
    public static int scaleBits(float baseElevationScale) {
        return Float.floatToIntBits(sanitizeScale(baseElevationScale));
    }

    /**
     * C1 smooth positive part {@code d * d / (d + k)} for {@code d > 0}, else {@code 0}.
     */
    public static float smoothPos(float d) {
        return d > 0f ? (d * d) / (d + SMOOTH_KNEE_METERS) : 0f;
    }

    /**
     * Applies the meter-space prominence transform to a single native pixel.
     *
     * @param rawMeters          raw decoded elevation in meters
     * @param coarseMeters       bilinearly sampled nonnegative coarse regional elevation in meters
     * @param baseElevationScale regional baseline damping factor in {@code [0.1, 1.0]}
     * @return transformed elevation in meters
     */
    public static float apply(float rawMeters, float coarseMeters, float baseElevationScale) {
        float alpha = sanitizeScale(baseElevationScale);
        if (alpha >= MAX_BASE_ELEVATION_SCALE || rawMeters <= 0f) {
            return rawMeters;
        }
        float mCoarsePos = Math.max(0f, coarseMeters);
        float relief = smoothPos(rawMeters - mCoarsePos);
        return alpha * rawMeters + (1.0f - alpha) * relief;
    }
}

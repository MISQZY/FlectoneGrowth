package org.misqzy.flectonegrowth.common.service;

import org.junit.jupiter.api.Test;

import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.*;

class ScaleMathTest {

    @Test
    void clampToRangeRejectsNonFiniteAndInvertedRanges() {
        assertEquals(OptionalDouble.empty(), ScaleMath.clampToRange(Double.NaN, 0.3, 1.0));
        assertEquals(OptionalDouble.empty(), ScaleMath.clampToRange(Double.POSITIVE_INFINITY, 0.3, 1.0));
        assertEquals(OptionalDouble.empty(), ScaleMath.clampToRange(Double.NEGATIVE_INFINITY, 0.3, 1.0));
        assertEquals(OptionalDouble.empty(), ScaleMath.clampToRange(0.5, Double.NaN, 1.0));
        assertEquals(OptionalDouble.empty(), ScaleMath.clampToRange(0.5, 0.3, Double.NaN));
        assertEquals(OptionalDouble.empty(), ScaleMath.clampToRange(0.5, 1.0, 0.3));
    }

    @Test
    void clampToRangeHonorsDisplayRoundingTolerance() {
        double min = 0.3;
        double max = 1.0;
        double roundedMin = ScaleMath.fromMeters(Double.parseDouble(ScaleMath.formatValue(min)));
        double roundedMax = ScaleMath.fromMeters(Double.parseDouble(ScaleMath.formatValue(max)));
        assertEquals(min, ScaleMath.clampToRange(roundedMin, min, max).orElseThrow(), 1e-9);
        assertEquals(max, ScaleMath.clampToRange(roundedMax, min, max).orElseThrow(), 1e-9);
        assertTrue(ScaleMath.clampToRange(min - 0.05, min, max).isEmpty());
        assertTrue(ScaleMath.clampToRange(max + 0.05, min, max).isEmpty());
    }

    @Test
    void scaleAtProgressHitsExactEndpointsWithoutIeeeDrift() {
        // Previously min + (max - min) * 1.0 evaluated to 0.40999999999999992 < 0.41
        assertEquals(0.41, ScaleMath.scaleAtProgress(1.0, 0.1, 0.41));
        assertEquals(1.14, ScaleMath.scaleAtProgress(1.0, 0.13, 1.14));
        assertEquals(0.1, ScaleMath.scaleAtProgress(0.0, 0.1, 0.41));
        assertEquals(0.1, ScaleMath.scaleAtProgress(Double.NaN, 0.1, 0.41));
    }

    @Test
    void secondsRemainingAndFormatPercentageHandleEdgeCases() {
        assertEquals(0L, ScaleMath.secondsRemaining(-10L, 0L));
        assertEquals(0L, ScaleMath.secondsRemaining(500L, 100L));
        assertEquals(100L, ScaleMath.secondsRemaining(-50L, 100L));
        assertEquals("0%", ScaleMath.formatPercentage(Double.NaN));
        assertEquals("0%", ScaleMath.formatPercentage(-0.5));
        assertEquals("100%", ScaleMath.formatPercentage(1.5));
    }
}

package io.jvmscope.core;

import org.junit.Test;
import static org.junit.Assert.*;

public class AdaptiveSamplingTest {
    private static void window(AdaptiveSampling sampling, long overhead) {
        for (int i = 0; i < 16; i++) sampling.completed(1000, overhead);
        sampling.adjust();
    }

    @Test public void reducesNormalSamplingAndRestoresItGraduallyWithoutChangingConfig() {
        AdaptiveSampling sampling = new AdaptiveSampling(5);
        for (int i = 0; i < 8; i++) window(sampling, 51);
        assertEquals(.5 / 16, sampling.rate(.5), 0);
        for (int i = 0; i < 2; i++) window(sampling, 21);
        window(sampling, 30); // above the recovery threshold resets the streak
        for (int i = 0; i < 2; i++) window(sampling, 21);
        assertEquals(.5 / 16, sampling.rate(.5), 0);
        window(sampling, 21);
        assertEquals(.5 / 8, sampling.rate(.5), 0);
        for (int i = 0; i < 15; i++) window(sampling, 0);
        assertEquals(.8, sampling.rate(.8), 0);
        assertEquals(0, sampling.rate(0), 0);
    }

    @Test public void ignoresInsufficientTrafficAndHonorsAnExplicitZeroBudget() {
        AdaptiveSampling sampling = new AdaptiveSampling(5);
        sampling.completed(1000, 1000);
        sampling.adjust();
        assertEquals(1, sampling.rate(1), 0);
        AdaptiveSampling disabled = new AdaptiveSampling(0);
        window(disabled, 1000);
        assertEquals(1, disabled.rate(1), 0);
        assertThrows(IllegalArgumentException.class, () -> new AdaptiveSampling(Double.NaN));
    }
}

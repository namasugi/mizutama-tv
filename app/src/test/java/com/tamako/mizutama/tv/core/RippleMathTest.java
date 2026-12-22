package com.tamako.mizutama.tv.core;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class RippleMathTest {

    @Test
    public void followsSpecPeriodOffsetRadiusAndOpacity() {
        RippleMath.RingState r0 = RippleMath.computeRing(0.0, 0);
        assertEquals(0.0, r0.progress, 1e-9);
        assertEquals(100.0, r0.radius, 1e-9);
        assertEquals(0.0, r0.alpha, 1e-9);

        RippleMath.RingState r1 = RippleMath.computeRing(0.0, 1);
        assertEquals(1.0 / 3.0, r1.progress, 1e-9);
        assertEquals(100.0 + (190.0 / 3.0), r1.radius, 1e-6);
        assertEquals(1.0 - (1.0 / 9.0), r1.alpha, 1e-6);

        RippleMath.RingState r2 = RippleMath.computeRing(0.0, 2);
        assertEquals(2.0 / 3.0, r2.progress, 1e-9);

        // Full period wraps back to start
        RippleMath.RingState wrapped = RippleMath.computeRing(2.4, 0);
        assertEquals(0.0, wrapped.progress, 1e-9);
        assertTrue(wrapped.radius >= 100.0 && wrapped.radius <= 290.0);

        // Mid fade-in at p=0.06
        RippleMath.RingState fadeIn = RippleMath.computeRing(2.4 * 0.06, 0);
        assertEquals(0.5 * (1.0 - 0.06 * 0.06), fadeIn.alpha, 1e-6);
    }
}

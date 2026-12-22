package com.tamako.mizutama.tv.core;

/**
 * Pure math for the 3-ring ripple animation matching the approved TV setup spec:
 * period 2.4s, offsets i/3, p=(t/2.4+offset)%1,
 * alpha=min(1,p/0.12)*(1-p*p), radius 100..290.
 */
public final class RippleMath {
    public static final double PERIOD_SECONDS = 2.4;
    public static final int RING_COUNT = 3;
    public static final double MIN_RADIUS = 100.0;
    public static final double MAX_RADIUS = 290.0;

    private RippleMath() {
    }

    public static final class RingState {
        public final double progress;
        public final double radius;
        public final double alpha;

        public RingState(double progress, double radius, double alpha) {
            this.progress = progress;
            this.radius = radius;
            this.alpha = alpha;
        }
    }

    public static RingState computeRing(double elapsedSeconds, int ringIndex) {
        double offset = ((double) ringIndex) / ((double) RING_COUNT);
        double raw = (elapsedSeconds / PERIOD_SECONDS) + offset;
        double p = raw - Math.floor(raw);
        double fadeIn = Math.min(1.0, p / 0.12);
        double alpha = Math.max(0.0, Math.min(1.0, fadeIn * (1.0 - p * p)));
        double radius = MIN_RADIUS + (MAX_RADIUS - MIN_RADIUS) * p;
        return new RingState(p, radius, alpha);
    }
}

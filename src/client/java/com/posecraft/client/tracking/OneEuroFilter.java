package com.posecraft.client.tracking;

/**
 * One Euro filter (Casiez et al. 2012): a low-pass filter whose cutoff rises with speed.
 * Slow movement → heavy smoothing (kills jitter); fast movement → light smoothing (little lag).
 */
final class OneEuroFilter {
	private final float minCutoff; // Hz: smoothing when still. Lower = smoother.
	private final float beta;      // how quickly the cutoff opens up with speed
	private final float dCutoff;   // Hz: smoothing of the speed estimate

	private boolean initialized;
	private float x;
	private float dx;

	OneEuroFilter(float minCutoff, float beta, float dCutoff) {
		this.minCutoff = minCutoff;
		this.beta = beta;
		this.dCutoff = dCutoff;
	}

	float filter(float value, float dtSeconds) {
		if (!initialized || dtSeconds <= 0f) {
			initialized = true;
			x = value;
			dx = 0f;
			return value;
		}
		float rawDx = (value - x) / dtSeconds;
		dx += alpha(dCutoff, dtSeconds) * (rawDx - dx);
		float cutoff = minCutoff + beta * Math.abs(dx);
		x += alpha(cutoff, dtSeconds) * (value - x);
		return x;
	}

	void reset() { initialized = false; }

	private static float alpha(float cutoffHz, float dt) {
		float tau = 1f / (2f * (float) Math.PI * cutoffHz);
		return 1f / (1f + tau / dt);
	}
}

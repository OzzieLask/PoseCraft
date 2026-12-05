package com.posecraft.client.tracking;

/**
 * Smooths BlazePose landmarks over time with per-axis One Euro filters: the image points (which
 * now drive limb direction) and the world points (which supply depth and scale). Depth (z) is the
 * noisiest axis for a single webcam, so it gets heavier smoothing.
 *
 * <p>One Euro filters smooth hard when you hold still (killing jitter) and loosen up as you move
 * fast (keeping lag low).
 */
public final class LandmarkSmoother {
	private static final float XY_MIN_CUTOFF = 1.2f, XY_BETA = 3.0f;
	private static final float Z_MIN_CUTOFF = 0.6f, Z_BETA = 1.5f;
	private static final float D_CUTOFF = 1.0f;
	/** Image points are in pixels, so beta is per pixel/second. */
	private static final float IMG_MIN_CUTOFF = 1.2f, IMG_BETA = 0.006f;

	private final OneEuroFilter[] filters = new OneEuroFilter[PoseResult.COUNT * 3];
	private final OneEuroFilter[] imageFilters = new OneEuroFilter[PoseResult.COUNT * 2];
	private long lastNanos = -1;

	public LandmarkSmoother() {
		for (int i = 0; i < imageFilters.length; i++) imageFilters[i] = new OneEuroFilter(IMG_MIN_CUTOFF, IMG_BETA, D_CUTOFF);
		for (int i = 0; i < PoseResult.COUNT; i++) {
			filters[i * 3] = new OneEuroFilter(XY_MIN_CUTOFF, XY_BETA, D_CUTOFF);
			filters[i * 3 + 1] = new OneEuroFilter(XY_MIN_CUTOFF, XY_BETA, D_CUTOFF);
			filters[i * 3 + 2] = new OneEuroFilter(Z_MIN_CUTOFF, Z_BETA, D_CUTOFF);
		}
	}

	/** Returns a copy of {@code raw} with smoothed image and world landmarks. */
	public PoseResult smooth(PoseResult raw, long nowNanos) {
		float dt = lastNanos < 0 ? 0f : (nowNanos - lastNanos) / 1e9f;
		lastNanos = nowNanos;
		if (dt > 0.5f) { // long gap (person was lost): don't drag old values in
			reset();
			dt = 0f;
			lastNanos = nowNanos;
		}
		float[] world = new float[raw.world().length];
		for (int i = 0; i < world.length; i++) {
			world[i] = filters[i].filter(raw.world()[i], dt);
		}
		float[] ix = new float[PoseResult.COUNT], iy = new float[PoseResult.COUNT];
		for (int i = 0; i < PoseResult.COUNT; i++) {
			ix[i] = imageFilters[i * 2].filter(raw.imageX()[i], dt);
			iy[i] = imageFilters[i * 2 + 1].filter(raw.imageY()[i], dt);
		}
		return new PoseResult(ix, iy, world, raw.visibility(), raw.score());
	}

	public void reset() {
		for (OneEuroFilter f : filters) f.reset();
		for (OneEuroFilter f : imageFilters) f.reset();
		lastNanos = -1;
	}
}

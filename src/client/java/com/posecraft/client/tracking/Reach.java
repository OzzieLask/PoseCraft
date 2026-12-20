package com.posecraft.client.tracking;

/**
 * Decides how far an arm is being thrown at the camera: 0 = not, 1 = fully stretched out.
 *
 * <p>An arm pointing into the lens hardly moves in the picture and the pose model misses it almost
 * completely: pointing at the camera looked the same as holding the hand up. Two things do change:
 * <ul>
 *   <li><b>The hand looks big.</b> Measured on recordings, the hand is 0.2-0.35 m nearer than the body in
 *       a wave, 0.4-0.5 m with the fists up, and 0.6-0.8 m in a punch.</li>
 *   <li><b>The forearm looks short.</b> Used when the hand itself can't be recognised, which is common for
 *       a finger pointing straight at the lens.</li>
 * </ul>
 * When in doubt it commits: a hand that vanishes in the middle of a reach is taken to be at the lens.
 */
final class Reach {
	/** How much nearer than the body (metres) the hand is when a reach starts, and when it is complete. */
	private static final float NEAR_START = 0.4f, NEAR_FULL = 0.62f;
	/** Visible share of the forearm's length when a reach starts, and when it is complete. */
	private static final float SHORT_START = 0.95f, SHORT_FULL = 0.7f;
	/** Hands this far below the shoulder (metres) are resting in the lap, which also shortens the forearm. */
	private static final float LAP_START = 0.15f, LAP_FULL = 0.24f;
	/** Out fast, back a little slower (seconds). */
	private static final float OUT_TAU = 0.03f, BACK_TAU = 0.1f;
	/** A reach at least this far along is kept up for this long (seconds) after the hand vanishes. */
	private static final float COMMIT_FROM = 0.4f, COMMIT_SECONDS = 0.3f;

	private float amount, lost;

	void reset() {
		amount = 0f;
		lost = 0f;
	}

	/** Whether the arm is in the middle of a reach, so losing sight of it means it is at the lens. */
	boolean committed() { return amount >= COMMIT_FROM && lost < COMMIT_SECONDS; }

	/**
	 * @param nearer   how much nearer to the camera than the body the hand is, judged by its size (metres), or NaN
	 * @param forearm  visible share of the forearm's length, or NaN when the hand isn't seen
	 * @param below    how far the hand is below the shoulder (metres)
	 * @param touching 0..1: how much the hand is resting on the body or face
	 */
	float update(float nearer, float forearm, float below, float touching, float dt) {
		float target;
		if (!Float.isNaN(nearer)) {
			target = ramp(nearer, NEAR_START, NEAR_FULL);
			lost = 0f;
		} else {
			target = Float.isNaN(forearm) ? 0f : ramp(forearm, SHORT_START, SHORT_FULL) * (1f - ramp(below, LAP_START, LAP_FULL));
			lost += dt;
			if (committed()) target = 1f;
		}
		target *= 1f - touching;
		amount += (target - amount) * (1f - (float) Math.exp(-dt / (target > amount ? OUT_TAU : BACK_TAU)));
		return amount;
	}

	/** 0 at {@code from}, 1 at {@code to} (which may be the smaller one), smooth in between. */
	static float ramp(float v, float from, float to) {
		float t = Math.max(0f, Math.min(1f, (v - from) / (to - from)));
		return t * t * (3 - 2 * t);
	}

	/** Distance of a hand from the camera (metres) judged by how big it looks. */
	static float distance(HandResult h, float focal) {
		float mx = 0, my = 0, wx = 0, wy = 0;
		for (int i = 0; i < HandResult.COUNT; i++) {
			mx += h.imageX()[i] / HandResult.COUNT;
			my += h.imageY()[i] / HandResult.COUNT;
			wx += h.world()[i * 3] / HandResult.COUNT;
			wy += h.world()[i * 3 + 1] / HandResult.COUNT;
		}
		float both = 0, world = 0;
		for (int i = 0; i < HandResult.COUNT; i++) {
			float x = h.world()[i * 3] - wx, y = h.world()[i * 3 + 1] - wy;
			both += x * (h.imageX()[i] - mx) + y * (h.imageY()[i] - my);
			world += x * x + y * y;
		}
		return both <= 1e-4f ? Float.NaN : focal * world / both;
	}
}

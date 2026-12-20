package com.posecraft.client.tracking;

/**
 * Finds how far an elbow and wrist are in front of or behind the shoulder, for one arm.
 *
 * <p>A webcam pixel only says which <i>ray</i> a joint lies on, not how far along it. This tries many
 * depths for the elbow and wrist, scores each pair against everything known, and averages them by how
 * likely they are. When two poses explain the picture equally well (an arm straight out to the side and
 * one angled forwards can look identical), the answer lands between them instead of flipping. Clues:
 * <ul>
 *   <li><b>Perspective and bone length:</b> sliding a joint along its ray changes the bone's length,
 *       and it should match the calibrated one. Things nearer the camera look bigger, so a fist
 *       reaching at the camera is not mistaken for an arm that is flat to it.</li>
 *   <li><b>The pose model's own depth</b>, which is roughly right but squashed and sometimes flipped.</li>
 *   <li><b>Anatomy:</b> arms rarely go far behind the back, forearms fold forwards.</li>
 *   <li><b>Hand size:</b> a hand that looks big must be near. The reverse proves nothing (a fist or a
 *       hand seen edge-on also looks small), so it only ever pulls the wrist closer.</li>
 *   <li><b>The previous frame</b>, so near-ties don't flicker.</li>
 * </ul>
 * Every clue is a soft cost, so one bad measurement bends the answer instead of breaking it.
 *
 * <p>Coordinates are the solver's: metres, x right and y down in the image, z away from the camera.
 * Stateful (remembers the last answer): one instance per arm.
 */
final class ArmDepth {
	/** Depths tried per joint on each side of "level with the previous joint". */
	private static final int STEPS = 20;
	/** Pairs this much worse than the best possible cost are too unlikely to matter. */
	private static final float IGNORE_COST = 40f;
	/**
	 * How far a bone's length may be off, as a fraction. Looking too long is more forgivable: the tracked
	 * shoulder slides along the body as the arm moves, so a hanging upper arm measures ~15% longer than
	 * in the T-pose. Treating that as depth would tip relaxed and outstretched arms forwards.
	 */
	private static final float SHORT_SIGMA = 0.10f, LONG_SIGMA = 0.16f;
	/**
	 * The pose model squashes depth, and always sees forearms ~11 cm too far forward: measured on
	 * recordings, it says so even for a T-pose or hanging arms. Undone as (model - bias) / gain.
	 */
	private static final float UPPER_GAIN = 0.75f, LOWER_GAIN = 0.5f, LOWER_BIAS = -0.11f;
	/** Typical error (metres) of the pose model's depth for one bone, after undoing the above. */
	private static final float MODEL_SIGMA = 0.12f;
	/** Most a wrong model depth can cost, so a confidently flipped guess can be outvoted. */
	private static final float MODEL_MAX = 5f;
	/**
	 * Tie-breaker towards arms flat to the camera (metres): without it, small measuring errors in a
	 * T-pose or relaxed arms read as a slight reach. A real reach looks clearly foreshortened and wins.
	 */
	private static final float FLAT_SIGMA = 0.15f;
	/** Typical change (metres) of a bone's depth between frames, and the most disagreeing can cost. */
	private static final float MOTION_SIGMA = 0.12f, MOTION_MAX = 2f;
	/** Hand size: ignore this much disagreement (metres); beyond it, cost per metre, and the most it can cost. */
	private static final float HAND_SLACK = 0.12f, HAND_SLOPE = 25f, HAND_MAX = 9f;

	private float lastUpper = Float.NaN, lastLower = Float.NaN;

	void reset() {
		lastUpper = Float.NaN;
		lastLower = Float.NaN;
	}

	/**
	 * Returns the {upper arm, forearm} vectors in metres (forearm null when {@code wristRay} is null).
	 *
	 * @param shoulder   shoulder position relative to the camera (z = distance)
	 * @param elbowRay   elbow's viewing ray as {x/z, y/z}; same for {@code wristRay}
	 * @param modelUpper the pose model's depth change from shoulder to elbow; {@code modelLower}: elbow to wrist
	 * @param handDepth  distance of the hand judged from its size, or NaN if unknown
	 * @param torsoBack  unit vector pointing out of the subject's back
	 */
	float[][] solve(float[] shoulder, float[] elbowRay, float[] wristRay, float upperLen, float lowerLen,
			float modelUpper, float modelLower, float handDepth, float[] torsoBack) {
		modelUpper /= UPPER_GAIN;
		modelLower = (modelLower - LOWER_BIAS) / LOWER_GAIN;
		float stepU = upperLen * 1.1f / STEPS, stepL = lowerLen * 1.1f / STEPS;
		double total = 0, sumU = 0, sumL = 0;
		for (int i = -STEPS; i <= STEPS; i++) {
			float du = i * stepU;
			float ze = shoulder[2] + du;
			float ex = elbowRay[0] * ze - shoulder[0], ey = elbowRay[1] * ze - shoulder[1];
			float uBack = dot(ex, ey, du, torsoBack);
			float costU = boneCost(ex, ey, du, upperLen, modelUpper, lastUpper)
					+ 8f * Math.max(0f, uBack - 0.64f) + 2.5f * Math.max(0f, uBack);
			if (costU > IGNORE_COST && total > 0) continue;
			if (wristRay == null) {
				double w = Math.exp(-0.5 * costU);
				total += w;
				sumU += w * du;
				continue;
			}
			for (int j = -STEPS; j <= STEPS; j++) {
				float dl = j * stepL;
				float zw = ze + dl;
				float lx = wristRay[0] * zw - elbowRay[0] * ze, ly = wristRay[1] * zw - elbowRay[1] * ze;
				float lBack = dot(lx, ly, dl, torsoBack);
				float cost = costU + boneCost(lx, ly, dl, lowerLen, modelLower, lastLower)
						+ 5f * Math.max(0f, lBack - 0.3f) + Math.max(0f, lBack);
				if (!Float.isNaN(handDepth)) {
					cost += Math.min(HAND_MAX, HAND_SLOPE * Math.max(0f, zw - handDepth - HAND_SLACK));
				}
				double w = Math.exp(-0.5 * cost);
				total += w;
				sumU += w * du;
				sumL += w * dl;
			}
		}
		// Nothing fits at all (a tracking glitch): trust the model's own depth.
		float bestU = total > 1e-30 ? (float) (sumU / total) : modelUpper;
		float bestL = total > 1e-30 ? (float) (sumL / total) : modelLower;
		lastUpper = bestU;
		float ze = shoulder[2] + bestU;
		float[] upper = {elbowRay[0] * ze - shoulder[0], elbowRay[1] * ze - shoulder[1], bestU};
		if (wristRay == null) {
			lastLower = Float.NaN;
			return new float[][] {upper, null};
		}
		lastLower = bestL;
		float zw = ze + bestL;
		float[] lower = {wristRay[0] * zw - elbowRay[0] * ze, wristRay[1] * zw - elbowRay[1] * ze, bestL};
		return new float[][] {upper, lower};
	}

	/** How implausible one bone is: wrong length, unlike the model's depth, unlike the last frame. */
	private static float boneCost(float x, float y, float z, float length, float model, float last) {
		float off = (float) Math.sqrt(x * x + y * y + z * z) / length - 1f;
		off /= off > 0f ? LONG_SIGMA : SHORT_SIGMA;
		float guess = (z - model) / MODEL_SIGMA;
		float flat = z / FLAT_SIGMA;
		float cost = off * off + Math.min(MODEL_MAX, guess * guess) + flat * flat;
		if (!Float.isNaN(last)) {
			float change = (z - last) / MOTION_SIGMA;
			cost += Math.min(MOTION_MAX, change * change);
		}
		return cost;
	}

	/** Component of the vector's direction along a unit axis. */
	private static float dot(float x, float y, float z, float[] axis) {
		float len = (float) Math.sqrt(x * x + y * y + z * z);
		return len < 1e-4f ? 0f : (x * axis[0] + y * axis[1] + z * axis[2]) / len;
	}

	/**
	 * Where a straight bone of the given length from {@code shoulder} meets a viewing ray, on the near
	 * or far side; if it can't reach the ray, the closest it gets.
	 */
	static float[] onRay(float[] shoulder, float[] ray, float length, boolean near) {
		float a = ray[0] * ray[0] + ray[1] * ray[1] + 1f;
		float b = ray[0] * shoulder[0] + ray[1] * shoulder[1] + shoulder[2];
		float c = shoulder[0] * shoulder[0] + shoulder[1] * shoulder[1] + shoulder[2] * shoulder[2] - length * length;
		float root = (float) Math.sqrt(Math.max(0f, b * b - a * c));
		float z = (b + (near ? -root : root)) / a;
		return new float[] {ray[0] * z - shoulder[0], ray[1] * z - shoulder[1], z - shoulder[2]};
	}
}

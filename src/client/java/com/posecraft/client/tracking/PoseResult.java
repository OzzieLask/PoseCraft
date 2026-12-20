package com.posecraft.client.tracking;

/**
 * BlazePose output for one frame: 33 landmarks.
 * <ul>
 *   <li>{@code imageX/imageY}: position in webcam pixels.</li>
 *   <li>{@code world}: 3D position in metres, origin between the hips, x→image right,
 *       y→down, z→away from the camera (negative = towards the camera). Index {@code i*3}.</li>
 *   <li>{@code visibility}: 0..1 likelihood the point is visible (not occluded / off-screen).</li>
 * </ul>
 */
public record PoseResult(float[] imageX, float[] imageY, float[] world, float[] visibility, float score) {
	public static final int COUNT = 33;

	// MediaPipe landmark indices used by PoseCraft
	public static final int NOSE = 0, LEFT_EYE = 2, RIGHT_EYE = 5, LEFT_EAR = 7, RIGHT_EAR = 8, MOUTH_LEFT = 9, MOUTH_RIGHT = 10;
	public static final int LEFT_SHOULDER = 11, RIGHT_SHOULDER = 12, LEFT_ELBOW = 13, RIGHT_ELBOW = 14;
	public static final int LEFT_WRIST = 15, RIGHT_WRIST = 16, LEFT_HIP = 23, RIGHT_HIP = 24;
	public static final int LEFT_PINKY = 17, RIGHT_PINKY = 18, LEFT_INDEX = 19, RIGHT_INDEX = 20;
	public static final int LEFT_KNEE = 25, RIGHT_KNEE = 26, LEFT_ANKLE = 27, RIGHT_ANKLE = 28;

	/**
	 * This pose seen in a mirror: left and right landmarks swap and x flips, so the player's right
	 * arm drives the character's left arm. {@code width}: image width in pixels.
	 */
	public PoseResult mirrored(int width) {
		float[] ix = new float[COUNT], iy = new float[COUNT], w = new float[world.length], vis = new float[COUNT];
		for (int i = 0; i < COUNT; i++) {
			int j = mirrorOf(i);
			ix[i] = width - imageX[j];
			iy[i] = imageY[j];
			w[i * 3] = -world[j * 3];
			w[i * 3 + 1] = world[j * 3 + 1];
			w[i * 3 + 2] = world[j * 3 + 2];
			vis[i] = visibility[j];
		}
		return new PoseResult(ix, iy, w, vis, score);
	}

	/** The landmark on the other side of the body (itself for the nose). */
	static int mirrorOf(int i) {
		if (i == NOSE) return i;
		if (i <= 6) return i <= 3 ? i + 3 : i - 3; // eyes: 1-3 left, 4-6 right
		if (i <= 10) return (i % 2 == 1) ? i + 1 : i - 1; // ears 7/8, mouth 9/10
		return (i % 2 == 1) ? i + 1 : i - 1; // 11..32: odd = left, even = right
	}

	public float wx(int i) { return world[i * 3]; }
	public float wy(int i) { return world[i * 3 + 1]; }
	public float wz(int i) { return world[i * 3 + 2]; }
}

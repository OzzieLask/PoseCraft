package com.posecraft.client.tracking;

/**
 * One tracked hand: 21 MediaPipe hand landmarks.
 * <ul>
 *   <li>{@code imageX/imageY}: position in webcam pixels.</li>
 *   <li>{@code world}: 3D position in metres relative to the hand's centre, x→image right, y→down,
 *       z→away from the camera. Index {@code i*3}.</li>
 *   <li>{@code score}: 0..1 confidence that this is a hand.</li>
 *   <li>{@code rightness}: 0..1, how much it looks like a right hand rather than a left one.</li>
 * </ul>
 */
public record HandResult(float[] imageX, float[] imageY, float[] world, float score, float rightness) {
	public static final int COUNT = 21;
	public static final int WRIST = 0, INDEX_KNUCKLE = 5, MIDDLE_KNUCKLE = 9, RING_KNUCKLE = 13, PINKY_KNUCKLE = 17;

	/** This hand seen in a mirror. {@code width}: image width in pixels. */
	public HandResult mirrored(int width) {
		float[] ix = new float[COUNT], w = world.clone();
		for (int i = 0; i < COUNT; i++) {
			ix[i] = width - imageX[i];
			w[i * 3] = -world[i * 3];
		}
		return new HandResult(ix, imageY, w, score, 1f - rightness);
	}

	/** The two hands of one frame by body side; either may be null. */
	public record Pair(HandResult left, HandResult right) {
		public static final Pair NONE = new Pair(null, null);

		/**
		 * The body pose with its wrist and knuckle positions in the picture replaced by these sharper
		 * ones. The body tracker often misplaces a hand that is close to the camera.
		 */
		public PoseResult refine(PoseResult p) {
			if (left == null && right == null) return p;
			float[] x = p.imageX().clone(), y = p.imageY().clone(), v = p.visibility().clone();
			for (int side = 0; side < 2; side++) {
				HandResult h = side == 0 ? left : right;
				if (h == null) continue;
				int[][] same = {{PoseResult.LEFT_WRIST, WRIST}, {PoseResult.LEFT_INDEX, INDEX_KNUCKLE}, {PoseResult.LEFT_PINKY, PINKY_KNUCKLE}};
				for (int[] s : same) {
					x[s[0] + side] = h.imageX[s[1]];
					y[s[0] + side] = h.imageY[s[1]];
					v[s[0] + side] = 1f;
				}
			}
			return new PoseResult(x, y, p.world(), v, p.score());
		}

		public Pair mirrored(int width) {
			return new Pair(right == null ? null : right.mirrored(width), left == null ? null : left.mirrored(width));
		}
	}
}

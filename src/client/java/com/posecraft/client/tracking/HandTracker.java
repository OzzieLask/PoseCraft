package com.posecraft.client.tracking;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.posecraft.client.capture.Frame;
import java.io.IOException;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * MediaPipe Hands landmark model on ONNX Runtime. The body tracker says roughly where each hand is;
 * this looks closely at that spot and returns 21 landmarks per hand. Once found, a hand's own
 * landmarks say where to look in the next frame, as the body tracker's wrists are often wrong when
 * a hand is close to the camera.
 *
 * <p>Not thread-safe: use from one worker thread.
 */
public final class HandTracker implements AutoCloseable {
	private static final int SIZE = 224;
	private static final float MIN_SCORE = 0.5f;
	/** Finding a hand afresh needs more certainty than following one. */
	private static final float MIN_FIND_SCORE = 0.7f;
	/** Places and sizes to try when a hand isn't tracked yet, a few per frame to keep each frame quick. */
	private static final int GUESSES = 5, TRIES_PER_FRAME = 2;
	/** Body-tracker wrists less visible than this aren't worth searching around. */
	private static final float MIN_WRIST_VISIBILITY = 0.2f;
	/** Knuckles and lower finger joints: steadier than fingertips for placing the next crop. */
	private static final int[] CROP_POINTS = {0, 1, 2, 3, 5, 6, 9, 10, 13, 14, 17, 18};

	private final OrtEnvironment env;
	private final OrtSession session;
	private final String inputName;
	private final List<String> outputNames;
	private final FloatBuffer input = BlazePoseTracker.directFloats(SIZE * SIZE * 3);
	private final Roi[] tracked = new Roi[2]; // left, right
	private final int[] attempt = new int[2];

	public HandTracker() throws OrtException, IOException {
		env = OrtEnvironment.getEnvironment();
		OrtSession.SessionOptions options = new OrtSession.SessionOptions();
		options.setIntraOpNumThreads(2);
		options.setInterOpNumThreads(1);
		session = env.createSession(BlazePoseTracker.readResource("hand_landmarks_detector.onnx"), options);
		inputName = session.getInputNames().iterator().next();
		outputNames = new ArrayList<>(session.getOutputNames());
	}

	public void reset() {
		tracked[0] = null;
		tracked[1] = null;
	}

	/** Finds both hands of the person in {@code pose} (null when nobody is tracked). */
	public HandResult.Pair process(Frame frame, PoseResult pose) throws OrtException {
		if (pose == null) {
			reset();
			return HandResult.Pair.NONE;
		}
		HandResult left = find(frame, pose, 0), right = find(frame, pose, 1);
		// Both searches can land on the same hand: the side it looks like keeps it.
		if (left != null && right != null && sameHand(left, right)) {
			if ((left.rightness() + right.rightness()) / 2 > 0.5f) {
				left = null;
				tracked[0] = null;
			} else {
				right = null;
				tracked[1] = null;
			}
		}
		return new HandResult.Pair(left, right);
	}

	private HandResult find(Frame frame, PoseResult pose, int side) throws OrtException {
		if (tracked[side] != null) {
			HandResult hand = landmarks(frame, tracked[side]);
			if (hand != null) {
				tracked[side] = nextCrop(hand);
				return hand;
			}
			tracked[side] = null;
		}
		for (int n = 0; n < TRIES_PER_FRAME; n++) {
			Roi roi = cropFromBody(frame, pose, side, attempt[side]++ % GUESSES);
			HandResult hand = roi == null ? null : landmarks(frame, roi);
			if (hand == null || hand.score() < MIN_FIND_SCORE) continue;
			if (side == 0 ? hand.rightness() > 0.6f : hand.rightness() < 0.4f) continue; // the other hand
			attempt[side] = 0;
			tracked[side] = nextCrop(hand);
			return hand;
		}
		return null;
	}

	private static boolean sameHand(HandResult a, HandResult b) {
		float off = 0f, size = 0f;
		for (int i : CROP_POINTS) off += Math.hypot(a.imageX()[i] - b.imageX()[i], a.imageY()[i] - b.imageY()[i]);
		size = (float) Math.hypot(a.imageX()[0] - a.imageX()[9], a.imageY()[0] - a.imageY()[9]);
		return off / CROP_POINTS.length < size * 0.5f;
	}

	/**
	 * A guess at where to look, from the body tracker's wrist, index and pinky points. Those are too
	 * close together to size a fist or a hand pointing at the camera, so some guesses take the size
	 * from the shoulders and the direction from the forearm.
	 */
	private static Roi cropFromBody(Frame frame, PoseResult pose, int side, int guess) {
		int wrist = PoseResult.LEFT_WRIST + side, pinky = PoseResult.LEFT_PINKY + side, index = PoseResult.LEFT_INDEX + side;
		if (pose.visibility()[wrist] < MIN_WRIST_VISIBILITY) return null;
		float[] px = pose.imageX(), py = pose.imageY();
		float mx = (2 * px[index] + px[pinky]) / 3, my = (2 * py[index] + py[pinky]) / 3;
		if (mx < 0 || my < 0 || mx > frame.width() || my > frame.height()) return null;
		float dx = mx - px[wrist], dy = my - py[wrist];
		float size = (float) Math.hypot(dx, dy) * 5.4f;
		float shoulders = (float) Math.hypot(px[PoseResult.LEFT_SHOULDER] - px[PoseResult.RIGHT_SHOULDER], py[PoseResult.LEFT_SHOULDER] - py[PoseResult.RIGHT_SHOULDER]);
		if (guess > 0) {
			size = shoulders * (guess == 2 ? 1.5f : guess == 3 ? 0.8f : 1.1f);
			if (guess != 1) {
				dx = px[wrist] - px[PoseResult.LEFT_ELBOW + side];
				dy = py[wrist] - py[PoseResult.LEFT_ELBOW + side];
			}
		}
		if (size < 20f) return null;
		return shifted(mx, my, size, (float) Math.atan2(dx, -dy), size * 0.04f);
	}

	/** Next frame's crop around a tracked hand: its knuckles upright, with room for the fingers. */
	private static Roi nextCrop(HandResult h) {
		float[] x = h.imageX(), y = h.imageY();
		float kx = ((x[HandResult.INDEX_KNUCKLE] + x[HandResult.RING_KNUCKLE]) / 2 + x[HandResult.MIDDLE_KNUCKLE]) / 2;
		float ky = ((y[HandResult.INDEX_KNUCKLE] + y[HandResult.RING_KNUCKLE]) / 2 + y[HandResult.MIDDLE_KNUCKLE]) / 2;
		float rotation = (float) Math.atan2(kx - x[0], -(ky - y[0]));
		float cos = (float) Math.cos(rotation), sin = (float) Math.sin(rotation);
		float minU = Float.MAX_VALUE, maxU = -Float.MAX_VALUE, minV = Float.MAX_VALUE, maxV = -Float.MAX_VALUE;
		for (int i : CROP_POINTS) {
			float u = x[i] * cos + y[i] * sin, v = -x[i] * sin + y[i] * cos;
			minU = Math.min(minU, u);
			maxU = Math.max(maxU, u);
			minV = Math.min(minV, v);
			maxV = Math.max(maxV, v);
		}
		float u = (minU + maxU) / 2, v = (minV + maxV) / 2;
		return shifted(u * cos - v * sin, u * sin + v * cos, Math.max(maxU - minU, maxV - minV) * 2f, rotation, (maxV - minV) * 0.1f);
	}

	/** A crop moved {@code up} pixels towards the fingertips. */
	private static Roi shifted(float cx, float cy, float size, float rotation, float up) {
		return new Roi(cx + up * (float) Math.sin(rotation), cy - up * (float) Math.cos(rotation), size, rotation);
	}

	private HandResult landmarks(Frame frame, Roi roi) throws OrtException {
		if (!(roi.size() > 8f) || roi.size() > 4f * frame.width()) return null;
		BlazePoseTracker.crop(frame, roi, SIZE, input);
		float[][] out = new float[4][];
		try (OnnxTensor tensor = OnnxTensor.createTensor(env, input, new long[] {1, SIZE, SIZE, 3});
				OrtSession.Result result = session.run(Map.of(inputName, tensor))) {
			for (int i = 0; i < 4; i++) out[i] = BlazePoseTracker.readFloats(result, outputNames.get(i));
		}
		float[] lm = out[0], worldRaw = out[3];
		float score = out[1][0], rightness = out[2][0];
		if (score < MIN_SCORE) return null;

		int n = HandResult.COUNT;
		float[] ix = new float[n], iy = new float[n], world = new float[n * 3];
		float cos = (float) Math.cos(roi.rotation()), sin = (float) Math.sin(roi.rotation());
		for (int i = 0; i < n; i++) {
			float u = lm[i * 3] / SIZE, v = lm[i * 3 + 1] / SIZE;
			ix[i] = roi.toImageX(u, v);
			iy[i] = roi.toImageY(u, v);
			float x = worldRaw[i * 3], y = worldRaw[i * 3 + 1]; // upright in the crop: turn back
			world[i * 3] = x * cos - y * sin;
			world[i * 3 + 1] = x * sin + y * cos;
			world[i * 3 + 2] = worldRaw[i * 3 + 2];
		}
		return new HandResult(ix, iy, world, score, rightness);
	}

	@Override
	public void close() throws OrtException { session.close(); }
}

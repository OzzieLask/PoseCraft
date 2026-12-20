package com.posecraft.client.tracking;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.posecraft.client.capture.Frame;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * MediaPipe BlazePose (full) running on ONNX Runtime, as a two-stage tracker:
 * <ol>
 *   <li>The person detector finds the body in the whole frame (only when not already tracking).</li>
 *   <li>The landmark model reads a rotated crop around the body and returns 33 landmarks.
 *       Its own output predicts the next frame's crop, so the detector is skipped while tracking.</li>
 * </ol>
 * Not thread-safe: use from one worker thread.
 */
public final class BlazePoseTracker implements AutoCloseable {
	private static final String MODEL_DIR = "/assets/posecraft/models/";
	private static final int DET_SIZE = 224;
	private static final int LM_SIZE = 256;
	private static final int NUM_ANCHORS = 2254;
	private static final float DET_MIN_SCORE = 0.5f;
	private static final float LM_MIN_SCORE = 0.5f;

	private final OrtEnvironment env;
	private final OrtSession detector;
	private final OrtSession landmarker;
	private final float[] anchors; // x, y per anchor (w = h = 1)
	private final FloatBuffer detInput = directFloats(DET_SIZE * DET_SIZE * 3);
	private final FloatBuffer lmInput = directFloats(LM_SIZE * LM_SIZE * 3);

	private Roi trackedRoi; // null = need detection
	private float lastDetectionScore;

	/** Highest person-detector confidence from the last detector run (0..1); for diagnostics. */
	public float lastDetectionScore() { return lastDetectionScore; }

	/** The mod only bundles the 64-bit Windows build of ONNX Runtime, to keep the download small. */
	public static boolean isSupported() {
		return System.getProperty("os.name", "").startsWith("Windows")
				&& System.getProperty("os.arch", "").equals("amd64");
	}

	public BlazePoseTracker() throws OrtException, IOException {
		env = OrtEnvironment.getEnvironment();
		OrtSession.SessionOptions options = new OrtSession.SessionOptions();
		// Keep inference from starving the game of CPU.
		options.setIntraOpNumThreads(2);
		options.setInterOpNumThreads(1);
		detector = env.createSession(readResource("pose_detection.onnx"), options);
		landmarker = env.createSession(readResource("pose_landmarks_detector_full.onnx"), options);
		anchors = loadAnchors();
	}

	/** Runs the pipeline on one frame. Returns null if no person is found. */
	public PoseResult process(Frame frame) throws OrtException {
		if (trackedRoi == null) {
			trackedRoi = detect(frame);
			if (trackedRoi == null) return null;
		}
		PoseResult result = landmarks(frame, trackedRoi);
		if (result == null) {
			trackedRoi = null; // lost the person; run the detector on the next frame
		}
		return result;
	}

	public void reset() { trackedRoi = null; }

	// ---------------------------------------------------------------- detector

	private Roi detect(Frame frame) throws OrtException {
		int w = frame.width(), h = frame.height();
		float scale = (float) DET_SIZE / Math.max(w, h);
		float padX = (DET_SIZE - w * scale) / 2f;
		float padY = (DET_SIZE - h * scale) / 2f;

		// Letterbox the full frame into 224x224, values in [0, 1] (this ONNX export normalizes internally).
		detInput.clear();
		byte[] rgb = frame.rgb();
		for (int v = 0; v < DET_SIZE; v++) {
			float sy = (v + 0.5f - padY) / scale - 0.5f;
			for (int u = 0; u < DET_SIZE; u++) {
				float sx = (u + 0.5f - padX) / scale - 0.5f;
				sampleInto(detInput, rgb, w, h, sx, sy, 1f / 255f, 0f);
			}
		}
		detInput.flip();

		float[] boxes;
		float[] scores;
		try (OnnxTensor input = OnnxTensor.createTensor(env, detInput, new long[] {1, DET_SIZE, DET_SIZE, 3});
				OrtSession.Result out = detector.run(Map.of("input_1", input), Set.of("Identity", "Identity_1"))) {
			boxes = readFloats(out, "Identity");
			scores = readFloats(out, "Identity_1");
		}

		int best = -1;
		float bestScore = 0f;
		for (int i = 0; i < NUM_ANCHORS; i++) {
			float s = sigmoid(Math.max(-100f, Math.min(100f, scores[i])));
			if (s > bestScore) { bestScore = s; best = i; }
		}
		lastDetectionScore = bestScore;
		if (best < 0 || bestScore < DET_MIN_SCORE) return null;

		// Keypoint 0 = hip centre, keypoint 1 = point on the full-body circle.
		int o = best * 12;
		float ax = anchors[best * 2], ay = anchors[best * 2 + 1];
		float k0x = boxes[o + 4] / DET_SIZE + ax, k0y = boxes[o + 5] / DET_SIZE + ay;
		float k1x = boxes[o + 6] / DET_SIZE + ax, k1y = boxes[o + 7] / DET_SIZE + ay;
		// Undo the letterbox: detector-normalized -> image pixels.
		return Roi.fromAlignment(
				(k0x * DET_SIZE - padX) / scale, (k0y * DET_SIZE - padY) / scale,
				(k1x * DET_SIZE - padX) / scale, (k1y * DET_SIZE - padY) / scale);
	}

	// ---------------------------------------------------------------- landmarks

	private PoseResult landmarks(Frame frame, Roi roi) throws OrtException {
		float cos = (float) Math.cos(roi.rotation()), sin = (float) Math.sin(roi.rotation());
		crop(frame, roi, LM_SIZE, lmInput);

		float[] lm;
		float flag;
		float[] worldRaw;
		try (OnnxTensor input = OnnxTensor.createTensor(env, lmInput, new long[] {1, LM_SIZE, LM_SIZE, 3});
				OrtSession.Result out = landmarker.run(Map.of("input_1", input), Set.of("Identity", "Identity_1", "Identity_4"))) {
			lm = readFloats(out, "Identity");
			flag = readFloats(out, "Identity_1")[0];
			worldRaw = readFloats(out, "Identity_4");
		}
		if (flag < 0f || flag > 1f) flag = sigmoid(flag); // some exports return a logit
		if (flag < LM_MIN_SCORE) return null;

		int n = PoseResult.COUNT;
		float[] ix = new float[n], iy = new float[n], vis = new float[n], world = new float[n * 3];
		for (int i = 0; i < n; i++) {
			float u = lm[i * 5] / LM_SIZE, v = lm[i * 5 + 1] / LM_SIZE;
			ix[i] = roi.toImageX(u, v);
			iy[i] = roi.toImageY(u, v);
			vis[i] = sigmoid(lm[i * 5 + 3]);
			// World landmarks are in the crop's rotated frame; rotate back upright.
			float x = worldRaw[i * 3], y = worldRaw[i * 3 + 1];
			world[i * 3] = x * cos - y * sin;
			world[i * 3 + 1] = x * sin + y * cos;
			world[i * 3 + 2] = worldRaw[i * 3 + 2];
		}

		// Auxiliary landmarks 33 (hip centre) and 34 (body circle) give next frame's crop.
		float a0u = lm[33 * 5] / LM_SIZE, a0v = lm[33 * 5 + 1] / LM_SIZE;
		float a1u = lm[34 * 5] / LM_SIZE, a1v = lm[34 * 5 + 1] / LM_SIZE;
		trackedRoi = Roi.fromAlignment(
				roi.toImageX(a0u, a0v), roi.toImageY(a0u, a0v),
				roi.toImageX(a1u, a1v), roi.toImageY(a1u, a1v));

		return new PoseResult(ix, iy, world, vis, flag);
	}

	// ---------------------------------------------------------------- helpers

	/** Fills {@code out} with a rotated square crop of the image, scaled to size x size, values in [0, 1]. */
	static void crop(Frame frame, Roi roi, int size, FloatBuffer out) {
		int w = frame.width(), h = frame.height();
		byte[] rgb = frame.rgb();
		float cos = (float) Math.cos(roi.rotation()), sin = (float) Math.sin(roi.rotation());
		out.clear();
		for (int v = 0; v < size; v++) {
			float ny = ((v + 0.5f) / size - 0.5f) * roi.size();
			for (int u = 0; u < size; u++) {
				float nx = ((u + 0.5f) / size - 0.5f) * roi.size();
				float sx = roi.cx() + nx * cos - ny * sin - 0.5f;
				float sy = roi.cy() + nx * sin + ny * cos - 0.5f;
				sampleInto(out, rgb, w, h, sx, sy, 1f / 255f, 0f);
			}
		}
		out.flip();
	}

	/** Bilinear sample of an RGB24 image at (x, y) pixel coords; writes 3 normalized floats. */
	private static void sampleInto(FloatBuffer out, byte[] rgb, int w, int h, float x, float y, float mul, float add) {
		if (x < -0.5f || y < -0.5f || x > w - 0.5f || y > h - 0.5f) {
			out.put(add).put(add).put(add); // black padding
			return;
		}
		int x0 = (int) Math.floor(x), y0 = (int) Math.floor(y);
		float fx = x - x0, fy = y - y0;
		int xa = clamp(x0, w), xb = clamp(x0 + 1, w), ya = clamp(y0, h), yb = clamp(y0 + 1, h);
		int i00 = (ya * w + xa) * 3, i10 = (ya * w + xb) * 3, i01 = (yb * w + xa) * 3, i11 = (yb * w + xb) * 3;
		for (int c = 0; c < 3; c++) {
			float top = (rgb[i00 + c] & 0xFF) * (1 - fx) + (rgb[i10 + c] & 0xFF) * fx;
			float bottom = (rgb[i01 + c] & 0xFF) * (1 - fx) + (rgb[i11 + c] & 0xFF) * fx;
			out.put((top * (1 - fy) + bottom * fy) * mul + add);
		}
	}

	private static int clamp(int v, int size) { return v < 0 ? 0 : (v >= size ? size - 1 : v); }

	private static float sigmoid(float x) { return 1f / (1f + (float) Math.exp(-x)); }

	static float[] readFloats(OrtSession.Result result, String name) throws OrtException {
		OnnxTensor t = (OnnxTensor) result.get(name).orElseThrow(() -> new OrtException("missing output " + name));
		FloatBuffer fb = t.getFloatBuffer();
		float[] arr = new float[fb.remaining()];
		fb.get(arr);
		return arr;
	}

	static FloatBuffer directFloats(int n) {
		return ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
	}

	static byte[] readResource(String name) throws IOException {
		try (InputStream in = BlazePoseTracker.class.getResourceAsStream(MODEL_DIR + name)) {
			if (in == null) throw new IOException("Missing model resource " + name);
			return in.readAllBytes();
		}
	}

	private static float[] loadAnchors() throws IOException {
		try (InputStream in = BlazePoseTracker.class.getResourceAsStream(MODEL_DIR + "anchors.csv")) {
			if (in == null) throw new IOException("Missing anchors.csv");
			BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
			List<float[]> rows = new ArrayList<>();
			String line;
			while ((line = reader.readLine()) != null) {
				line = line.trim();
				if (line.isEmpty()) continue;
				String[] p = line.split(",");
				rows.add(new float[] {Float.parseFloat(p[0]), Float.parseFloat(p[1])});
			}
			if (rows.size() != NUM_ANCHORS) throw new IOException("Expected " + NUM_ANCHORS + " anchors, got " + rows.size());
			float[] out = new float[NUM_ANCHORS * 2];
			for (int i = 0; i < NUM_ANCHORS; i++) {
				out[i * 2] = rows.get(i)[0];
				out[i * 2 + 1] = rows.get(i)[1];
			}
			return out;
		}
	}

	@Override
	public void close() throws OrtException {
		detector.close();
		landmarker.close();
	}
}

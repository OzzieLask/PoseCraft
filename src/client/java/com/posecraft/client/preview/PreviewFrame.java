package com.posecraft.client.preview;

import com.posecraft.client.capture.Frame;
import com.posecraft.client.tracking.PoseResult;

/**
 * A small snapshot for the on-screen camera preview: a downscaled webcam image plus the
 * landmarks (normalized 0..1 image coordinates) and whether each one counts as seen.
 * Built on the tracker thread, drawn on the render thread.
 */
public record PreviewFrame(int width, int height, int[] argb, float[] lmX, float[] lmY, boolean[] seen,
		boolean person, float fps, long sequence) {

	public static final int WIDTH = 160;
	public static final int HEIGHT = 120;

	private static long counter;

	/** Downscales {@code frame} (nearest-neighbour; it's only a preview) and copies the landmarks. */
	public static PreviewFrame of(Frame frame, PoseResult pose, boolean[] seen, float fps) {
		int w = WIDTH, h = HEIGHT;
		int[] argb = new int[w * h];
		byte[] rgb = frame.rgb();
		int fw = frame.width(), fh = frame.height();
		for (int y = 0; y < h; y++) {
			int sy = y * fh / h;
			for (int x = 0; x < w; x++) {
				int i = (sy * fw + x * fw / w) * 3;
				argb[y * w + x] = 0xFF000000 | (rgb[i] & 0xFF) << 16 | (rgb[i + 1] & 0xFF) << 8 | (rgb[i + 2] & 0xFF);
			}
		}
		float[] lx = null, ly = null;
		if (pose != null) {
			lx = new float[PoseResult.COUNT];
			ly = new float[PoseResult.COUNT];
			for (int i = 0; i < PoseResult.COUNT; i++) {
				lx[i] = pose.imageX()[i] / fw;
				ly[i] = pose.imageY()[i] / fh;
			}
		}
		return new PreviewFrame(w, h, argb, lx, ly, seen == null ? null : seen.clone(), pose != null, fps, ++counter);
	}
}

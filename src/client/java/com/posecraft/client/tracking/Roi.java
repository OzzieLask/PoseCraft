package com.posecraft.client.tracking;

/**
 * A rotated square region of the webcam image, in pixels, that the landmark model looks at.
 * Follows MediaPipe's pose ROI convention: centred on the hips, sized from the hip→head-circle
 * distance, rotated so the body is upright inside the crop.
 */
record Roi(float cx, float cy, float size, float rotation) {

	/** MediaPipe's "alignment points" ROI: centre point + a point on the body's bounding circle. */
	static Roi fromAlignment(float x0, float y0, float x1, float y1) {
		float dx = x1 - x0;
		float dy = y1 - y0;
		float rotation = normalize((float) (Math.PI / 2 - Math.atan2(-dy, dx)));
		float size = (float) Math.sqrt(dx * dx + dy * dy) * 2f * 1.25f;
		return new Roi(x0, y0, size, rotation);
	}

	/** Maps a point given in ROI-normalized coordinates (0..1) back to image pixels. */
	float toImageX(float u, float v) {
		float x = (u - 0.5f) * size;
		float y = (v - 0.5f) * size;
		return cx + x * (float) Math.cos(rotation) - y * (float) Math.sin(rotation);
	}

	float toImageY(float u, float v) {
		float x = (u - 0.5f) * size;
		float y = (v - 0.5f) * size;
		return cy + x * (float) Math.sin(rotation) + y * (float) Math.cos(rotation);
	}

	private static float normalize(float a) {
		double twoPi = 2 * Math.PI;
		return (float) (a - twoPi * Math.floor((a + Math.PI) / twoPi));
	}
}

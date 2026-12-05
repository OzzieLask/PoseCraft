package com.posecraft.client.capture;

/** One webcam image: tightly packed RGB bytes, row-major, top row first. */
public final class Frame {
	private final int width;
	private final int height;
	private final byte[] rgb;
	long timestampNs;

	public Frame(int width, int height, byte[] rgb) {
		this.width = width;
		this.height = height;
		this.rgb = rgb;
	}

	public int width() { return width; }
	public int height() { return height; }
	public byte[] rgb() { return rgb; }
	public long timestampNs() { return timestampNs; }
}

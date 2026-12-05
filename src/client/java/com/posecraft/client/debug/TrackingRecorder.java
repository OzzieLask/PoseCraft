package com.posecraft.client.debug;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.posecraft.PoseCraft;
import com.posecraft.client.capture.Frame;
import com.posecraft.client.tracking.Calibration;
import com.posecraft.client.tracking.PoseResult;
import com.posecraft.pose.PoseFrame;
import com.posecraft.pose.PoseFrame.BodyPart;
import com.posecraft.pose.PoseFrame.PartPose;
import java.awt.image.BufferedImage;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import javax.imageio.ImageIO;

/**
 * Debug recorder: saves what the tracker saw so tuning can be done offline on real movement.
 *
 * <p>Each clip is a folder under {@code posecraft-recordings/} in the game directory holding
 * {@code poses.jsonl} (one line per camera frame: raw landmarks before any smoothing, plus the
 * pose the mod produced) and {@code frames/NNNN.jpg} (a small copy of the webcam image, so the
 * real pose can be checked by eye). Used only from the tracker thread.
 */
public final class TrackingRecorder {
	public static final long MAX_NANOS = 30_000_000_000L;
	private static final int IMAGE_WIDTH = 320;
	private static final Gson GSON = new Gson();

	private final Path dir;
	private final BufferedWriter out;
	private final long startNanos;
	private int index;
	private boolean imagesFailed;

	private TrackingRecorder(Path dir, long startNanos) throws IOException {
		this.dir = dir;
		this.startNanos = startNanos;
		Files.createDirectories(dir.resolve("frames"));
		this.out = Files.newBufferedWriter(dir.resolve("poses.jsonl"), StandardCharsets.UTF_8);
	}

	/** Creates a new clip folder named after the current time. */
	public static TrackingRecorder start(Path root, Calibration calibration, int width, int height, long nowNanos)
			throws IOException {
		String name = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"));
		TrackingRecorder r = new TrackingRecorder(root.resolve(name), nowNanos);
		JsonObject header = new JsonObject();
		header.addProperty("type", "header");
		header.addProperty("width", width);
		header.addProperty("height", height);
		header.add("calibration", calibration == null ? null : GSON.toJsonTree(calibration));
		r.out.write(GSON.toJson(header));
		r.out.newLine();
		return r;
	}

	public Path dir() { return dir; }

	public int frames() { return index; }

	public boolean expired(long nowNanos) { return nowNanos - startNanos >= MAX_NANOS; }

	/** Records one camera frame. {@code raw} is null when nobody was detected. */
	public void write(Frame frame, PoseResult raw, PoseFrame solved, long nowNanos) throws IOException {
		JsonObject line = new JsonObject();
		line.addProperty("type", "frame");
		line.addProperty("i", index);
		line.addProperty("t", (nowNanos - startNanos) / 1e9);
		if (raw != null) {
			line.add("imageX", GSON.toJsonTree(raw.imageX()));
			line.add("imageY", GSON.toJsonTree(raw.imageY()));
			line.add("world", GSON.toJsonTree(raw.world()));
			line.add("visibility", GSON.toJsonTree(raw.visibility()));
			line.addProperty("score", raw.score());
		}
		if (solved != null) {
			JsonObject parts = new JsonObject();
			for (BodyPart part : BodyPart.values()) {
				PartPose p = solved.get(part);
				if (!p.visible()) continue;
				parts.add(part.name(), GSON.toJsonTree(new float[] {p.pitch(), p.yaw(), p.roll(), p.bend()}));
			}
			line.add("solved", parts);
		}
		out.write(GSON.toJson(line));
		out.newLine();
		writeImage(frame);
		index++;
	}

	private void writeImage(Frame frame) {
		if (imagesFailed) return;
		try {
			int fw = frame.width(), fh = frame.height();
			int w = Math.min(IMAGE_WIDTH, fw), h = fh * w / fw;
			BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
			byte[] rgb = frame.rgb();
			for (int y = 0; y < h; y++) {
				int sy = y * fh / h;
				for (int x = 0; x < w; x++) {
					int i = (sy * fw + x * fw / w) * 3;
					img.setRGB(x, y, (rgb[i] & 0xFF) << 16 | (rgb[i + 1] & 0xFF) << 8 | (rgb[i + 2] & 0xFF));
				}
			}
			ImageIO.write(img, "jpg", dir.resolve("frames").resolve(String.format("%04d.jpg", index)).toFile());
		} catch (Throwable t) { // e.g. a Java runtime without java.desktop: keep the landmark data anyway
			imagesFailed = true;
			PoseCraft.LOGGER.warn("PoseCraft recorder: can't save webcam images ({}); saving landmarks only", t.toString());
		}
	}

	public void close() {
		try {
			out.close();
		} catch (IOException e) {
			PoseCraft.LOGGER.warn("PoseCraft recorder: couldn't close {}", dir, e);
		}
	}
}

package com.posecraft.client.preview;

import com.mojang.blaze3d.platform.NativeImage;
import com.posecraft.PoseCraft;
import com.posecraft.client.MocapKeybind;
import com.posecraft.client.MocapState;
import com.posecraft.client.PoseCraftConfig;
import com.posecraft.client.tracking.PoseResult;
import java.util.Locale;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/**
 * Debug overlay in the top-right corner: the webcam image (mirrored, like a selfie view) with the
 * tracked skeleton drawn on top, or (skeleton-only style) the skeleton on a dark panel without the
 * picture. Green = landmark counted as visible, red = not visible.
 */
public final class CameraPreviewHud implements HudElement {
	private static final Identifier ELEMENT_ID = Identifier.fromNamespaceAndPath(PoseCraft.MOD_ID, "camera_preview");
	private static final Identifier TEXTURE_ID = Identifier.fromNamespaceAndPath(PoseCraft.MOD_ID, "camera_preview");
	private static final int DISPLAY_WIDTH = 128;
	private static final int DISPLAY_HEIGHT = DISPLAY_WIDTH * PreviewFrame.HEIGHT / PreviewFrame.WIDTH;
	private static final int MARGIN = 4;

	private static final int SEEN = 0xFF3CFF6E;
	private static final int UNSEEN = 0xFFFF4A4A;

	/** Bones drawn between MediaPipe landmarks. */
	private static final int[][] BONES = {
			{PoseResult.LEFT_SHOULDER, PoseResult.RIGHT_SHOULDER},
			{PoseResult.LEFT_SHOULDER, PoseResult.LEFT_ELBOW}, {PoseResult.LEFT_ELBOW, PoseResult.LEFT_WRIST},
			{PoseResult.RIGHT_SHOULDER, PoseResult.RIGHT_ELBOW}, {PoseResult.RIGHT_ELBOW, PoseResult.RIGHT_WRIST},
			{PoseResult.LEFT_SHOULDER, PoseResult.LEFT_HIP}, {PoseResult.RIGHT_SHOULDER, PoseResult.RIGHT_HIP},
			{PoseResult.LEFT_HIP, PoseResult.RIGHT_HIP},
			{PoseResult.LEFT_HIP, PoseResult.LEFT_KNEE}, {PoseResult.LEFT_KNEE, PoseResult.LEFT_ANKLE},
			{PoseResult.RIGHT_HIP, PoseResult.RIGHT_KNEE}, {PoseResult.RIGHT_KNEE, PoseResult.RIGHT_ANKLE},
			{PoseResult.LEFT_EAR, PoseResult.LEFT_EYE}, {PoseResult.LEFT_EYE, PoseResult.NOSE},
			{PoseResult.NOSE, PoseResult.RIGHT_EYE}, {PoseResult.RIGHT_EYE, PoseResult.RIGHT_EAR},
	};
	private static final int[] JOINTS = {
			PoseResult.NOSE, PoseResult.LEFT_EAR, PoseResult.RIGHT_EAR,
			PoseResult.LEFT_SHOULDER, PoseResult.RIGHT_SHOULDER, PoseResult.LEFT_ELBOW, PoseResult.RIGHT_ELBOW,
			PoseResult.LEFT_WRIST, PoseResult.RIGHT_WRIST, PoseResult.LEFT_HIP, PoseResult.RIGHT_HIP,
			PoseResult.LEFT_KNEE, PoseResult.RIGHT_KNEE, PoseResult.LEFT_ANKLE, PoseResult.RIGHT_ANKLE,
	};

	private DynamicTexture texture;
	private long uploadedSequence = -1;

	public static void register() {
		HudElementRegistry.addLast(ELEMENT_ID, new CameraPreviewHud());
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, DeltaTracker delta) {
		if (!MocapState.isEnabled()) return;
		Minecraft mc = Minecraft.getInstance();

		// Calibration instructions stay on screen (centred, near the top) until calibration ends.
		String calibration = MocapState.calibrationStatus();
		if (calibration != null) {
			Component[] lines = {
					Component.translatable("posecraft.calibrate.title"),
					Component.translatable(calibration),
					Component.translatable("posecraft.calibrate.footer", MocapKeybind.calibrateKeyName()),
			};
			int[] colors = {0xFFFFFFFF, 0xFFFFE066, 0xFFAAAAAA};
			int width = 0;
			for (Component c : lines) width = Math.max(width, mc.font.width(c));
			int left = (g.guiWidth() - width) / 2, top = 26;
			g.fill(left - 4, top - 3, left + width + 4, top + lines.length * 11, 0xA0000000);
			for (int i = 0; i < lines.length; i++) {
				int x = (g.guiWidth() - mc.font.width(lines[i])) / 2;
				g.text(mc.font, lines[i], x, top + i * 11, colors[i]);
			}
		}

		// Framing tip during normal use (small, near the top of the screen).
		String tip = calibration == null && MocapState.isShowing() ? MocapState.trackingHint() : null;
		if (tip != null) {
			Component text = Component.translatable(tip);
			int w = mc.font.width(text);
			int cx = (g.guiWidth() - w) / 2;
			g.fill(cx - 3, 26, cx + w + 3, 38, 0x80000000);
			g.text(mc.font, text, cx, 28, 0xFFFFB0B0);
		}

		if (!MocapState.isPreviewEnabled()) return;
		PreviewFrame frame = MocapState.preview();
		int x0 = g.guiWidth() - DISPLAY_WIDTH - MARGIN;
		int y0 = MARGIN;

		g.fill(x0 - 1, y0 - 1, x0 + DISPLAY_WIDTH + 1, y0 + DISPLAY_HEIGHT + 1, 0xC0000000);
		if (frame == null) {
			g.text(mc.font, "Starting camera...", x0 + 4, y0 + 4, 0xFFFFFFFF);
			return;
		}

		if (PoseCraftConfig.get().previewStyle == PoseCraftConfig.PreviewStyle.CAMERA) {
			upload(frame);
			g.blit(RenderPipelines.GUI_TEXTURED, TEXTURE_ID, x0, y0, 0f, 0f, DISPLAY_WIDTH, DISPLAY_HEIGHT,
					PreviewFrame.WIDTH, PreviewFrame.HEIGHT, PreviewFrame.WIDTH, PreviewFrame.HEIGHT);
		}

		if (frame.person() && frame.lmX() != null) {
			for (int[] bone : BONES) {
				boolean ok = frame.seen()[bone[0]] && frame.seen()[bone[1]];
				line(g, frame, bone[0], bone[1], x0, y0, ok ? SEEN : UNSEEN);
			}
			for (int j : JOINTS) {
				int px = sx(frame, j, x0), py = sy(frame, j, y0);
				if (inside(px, py, x0, y0)) g.fill(px - 1, py - 1, px + 2, py + 2, frame.seen()[j] ? SEEN : UNSEEN);
			}
		}
		String status = frame.person()
				? String.format(Locale.ROOT, "%.0f fps", frame.fps())
				: String.format(Locale.ROOT, "%.0f fps - no person", frame.fps());
		g.text(mc.font, status, x0 + 3, y0 + DISPLAY_HEIGHT - 10, 0xFFFFFFFF);
	}

	private void upload(PreviewFrame frame) {
		if (texture == null) {
			texture = new DynamicTexture(() -> "posecraft camera preview", PreviewFrame.WIDTH, PreviewFrame.HEIGHT, false);
			Minecraft.getInstance().getTextureManager().register(TEXTURE_ID, texture);
		}
		if (frame.sequence() == uploadedSequence) return;
		NativeImage pixels = texture.getPixels();
		if (pixels == null) return;
		int w = PreviewFrame.WIDTH;
		for (int y = 0; y < PreviewFrame.HEIGHT; y++) {
			for (int x = 0; x < w; x++) {
				pixels.setPixel(w - 1 - x, y, frame.argb()[y * w + x]); // mirror horizontally
			}
		}
		texture.upload();
		uploadedSequence = frame.sequence();
	}

	/** Draws a line as a row of small squares (the GUI has no thin-line primitive). */
	private static void line(GuiGraphicsExtractor g, PreviewFrame f, int a, int b, int x0, int y0, int color) {
		float ax = sx(f, a, x0), ay = sy(f, a, y0), bx = sx(f, b, x0), by = sy(f, b, y0);
		int steps = (int) Math.max(1, Math.max(Math.abs(bx - ax), Math.abs(by - ay)));
		for (int i = 0; i <= steps; i++) {
			int x = Math.round(ax + (bx - ax) * i / steps);
			int y = Math.round(ay + (by - ay) * i / steps);
			if (inside(x, y, x0, y0)) g.fill(x, y, x + 1, y + 1, color);
		}
	}

	private static int sx(PreviewFrame f, int i, int x0) { return x0 + Math.round((1f - f.lmX()[i]) * DISPLAY_WIDTH); }

	private static int sy(PreviewFrame f, int i, int y0) { return y0 + Math.round(f.lmY()[i] * DISPLAY_HEIGHT); }

	private static boolean inside(int x, int y, int x0, int y0) {
		return x >= x0 && y >= y0 && x < x0 + DISPLAY_WIDTH && y < y0 + DISPLAY_HEIGHT;
	}
}

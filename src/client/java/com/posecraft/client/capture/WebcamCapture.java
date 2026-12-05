package com.posecraft.client.capture;

import static org.lwjgl.sdl.SDLCamera.*;
import static org.lwjgl.sdl.SDLError.SDL_GetError;
import static org.lwjgl.sdl.SDLInit.*;
import static org.lwjgl.sdl.SDLPixels.SDL_PIXELFORMAT_RGB24;
import static org.lwjgl.sdl.SDLStdinc.SDL_free;
import static org.lwjgl.sdl.SDLSurface.SDL_ConvertSurface;
import static org.lwjgl.sdl.SDLSurface.SDL_DestroySurface;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;
import org.lwjgl.PointerBuffer;
import org.lwjgl.sdl.SDL_CameraSpec;
import org.lwjgl.sdl.SDL_Surface;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/**
 * Webcam access through SDL3's camera API. Minecraft 26.x already ships SDL3 via LWJGL,
 * so this needs no extra native libraries.
 *
 * <p>{@link #initSubsystem()} must run on the main (render) thread. After that, a camera can be
 * opened, read and closed from a worker thread.
 */
public final class WebcamCapture implements AutoCloseable {

	public record CameraInfo(int id, String name) {}

	public enum Permission { APPROVED, PENDING, DENIED }

	private final long camera;
	private final CameraInfo info;
	private Frame reusable;

	private WebcamCapture(long camera, CameraInfo info) {
		this.camera = camera;
		this.info = info;
	}

	/** Starts SDL's camera subsystem. Call on the render thread. Returns false on failure. */
	public static boolean initSubsystem() {
		if ((SDL_WasInit(SDL_INIT_CAMERA) & SDL_INIT_CAMERA) != 0) return true;
		return SDL_InitSubSystem(SDL_INIT_CAMERA);
	}

	public static List<CameraInfo> listCameras() {
		List<CameraInfo> cameras = new ArrayList<>();
		IntBuffer ids = SDL_GetCameras();
		if (ids == null) return cameras;
		try {
			for (int i = 0; i < ids.remaining(); i++) {
				int id = ids.get(ids.position() + i);
				String name = SDL_GetCameraName(id);
				cameras.add(new CameraInfo(id, name == null ? "Camera " + id : name));
			}
		} finally {
			SDL_free(ids);
		}
		return cameras;
	}

	/** Target capture width: plenty for the 256px pose model, and far cheaper to convert than 1080p. */
	private static final int PREFERRED_WIDTH = 640;

	public static WebcamCapture open(CameraInfo info) {
		long handle;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			SDL_CameraSpec spec = pickSpec(info.id(), SDL_CameraSpec.malloc(stack));
			handle = SDL_OpenCamera(info.id(), spec);
		}
		if (handle == 0L) {
			throw new IllegalStateException("Could not open camera '" + info.name() + "': " + SDL_GetError());
		}
		return new WebcamCapture(handle, info);
	}

	/**
	 * Picks the camera's native mode closest to {@link #PREFERRED_WIDTH} (smallest width at or above it,
	 * preferring the highest frame rate), and asks SDL to deliver it as RGB24.
	 * Returns null (= camera default) if the camera reports no formats.
	 */
	private static SDL_CameraSpec pickSpec(int cameraId, SDL_CameraSpec out) {
		PointerBuffer specs = SDL_GetCameraSupportedFormats(cameraId);
		if (specs == null) return null;
		try {
			SDL_CameraSpec best = null;
			for (int i = 0; i < specs.remaining(); i++) {
				SDL_CameraSpec s = SDL_CameraSpec.create(specs.get(specs.position() + i));
				if (best == null || better(s, best)) best = s;
			}
			if (best == null) return null;
			out.set(best);
			out.format(SDL_PIXELFORMAT_RGB24);
			return out;
		} finally {
			SDL_free(specs);
		}
	}

	private static boolean better(SDL_CameraSpec a, SDL_CameraSpec b) {
		boolean aBig = a.width() >= PREFERRED_WIDTH, bBig = b.width() >= PREFERRED_WIDTH;
		if (aBig != bBig) return aBig;
		if (a.width() != b.width()) return aBig ? a.width() < b.width() : a.width() > b.width();
		return fps(a) > fps(b);
	}

	private static float fps(SDL_CameraSpec s) {
		return s.framerate_denominator() == 0 ? 0 : (float) s.framerate_numerator() / s.framerate_denominator();
	}

	public CameraInfo info() { return info; }

	public Permission permission() {
		int state = SDL_GetCameraPermissionState(camera);
		if (state == SDL_CAMERA_PERMISSION_STATE_APPROVED) return Permission.APPROVED;
		if (state == SDL_CAMERA_PERMISSION_STATE_DENIED) return Permission.DENIED;
		return Permission.PENDING;
	}

	/**
	 * Grabs the newest frame if one is ready, converted to tightly packed RGB24.
	 * Returns null when no new frame is available yet. The returned frame object is reused
	 * on the next call, so consume it before calling again.
	 */
	public Frame acquire() {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer timestamp = stack.mallocLong(1);
			SDL_Surface raw = SDL_AcquireCameraFrame(camera, timestamp);
			if (raw == null) return null;
			try {
				SDL_Surface rgb = raw.format() == SDL_PIXELFORMAT_RGB24 ? raw : SDL_ConvertSurface(raw, SDL_PIXELFORMAT_RGB24);
				if (rgb == null) return null;
				try {
					return copy(rgb, timestamp.get(0));
				} finally {
					if (rgb != raw) SDL_DestroySurface(rgb);
				}
			} finally {
				SDL_ReleaseCameraFrame(camera, raw);
			}
		}
	}

	private Frame copy(SDL_Surface surface, long timestampNs) {
		int w = surface.w();
		int h = surface.h();
		int pitch = surface.pitch();
		long pixels = MemoryUtil.memGetAddress(surface.address() + SDL_Surface.PIXELS);
		if (pixels == 0L || w <= 0 || h <= 0) return null;

		if (reusable == null || reusable.width() != w || reusable.height() != h) {
			reusable = new Frame(w, h, new byte[w * h * 3]);
		}
		ByteBuffer src = MemoryUtil.memByteBuffer(pixels, pitch * h);
		byte[] dst = reusable.rgb();
		int rowBytes = w * 3;
		for (int y = 0; y < h; y++) {
			src.get(y * pitch, dst, y * rowBytes, rowBytes);
		}
		reusable.timestampNs = timestampNs;
		return reusable;
	}

	@Override
	public void close() {
		SDL_CloseCamera(camera);
	}
}

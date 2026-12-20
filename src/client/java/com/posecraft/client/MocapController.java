package com.posecraft.client;

import com.posecraft.PoseCraft;
import com.posecraft.client.capture.Frame;
import com.posecraft.client.capture.WebcamCapture;
import com.posecraft.client.debug.TrackingRecorder;
import com.posecraft.client.preview.PreviewFrame;
import com.posecraft.client.tracking.BlazePoseTracker;
import com.posecraft.client.tracking.HandResult;
import com.posecraft.client.tracking.HandTracker;
import com.posecraft.client.tracking.Calibration;
import com.posecraft.client.tracking.Calibrator;
import java.nio.file.Path;
import net.fabricmc.loader.api.FabricLoader;
import com.posecraft.client.tracking.LandmarkSmoother;
import com.posecraft.client.tracking.PoseResult;
import com.posecraft.client.tracking.PoseSolver;
import com.posecraft.pose.PoseFrame;
import com.posecraft.pose.PoseFrame.BodyPart;
import com.posecraft.pose.PoseFrame.PartPose;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/**
 * Starts and stops webcam tracking. The camera subsystem is initialised on the render thread;
 * capture + inference run on a background "PoseCraft-Tracker" thread that publishes
 * {@link PoseFrame}s to {@link MocapState}.
 */
public final class MocapController {
	private static final long LOG_INTERVAL_NS = 1_000_000_000L;

	private static volatile Worker worker;
	private static BlazePoseTracker tracker; // created once on first use, reused across toggles
	private static HandTracker handTracker;
	private static Calibration calibration;
	private static boolean calibrationLoaded;

	private MocapController() {}

	public static boolean isRunning() {
		Worker w = worker;
		return w != null && w.running;
	}

	/**
	 * Turns the webcam on. {@code alwaysOn}: the pose shows all the time (M key); otherwise the
	 * camera runs on standby and the pose shows only while the perform key is held. Render thread.
	 */
	public static void start(boolean alwaysOn) {
		if (isRunning()) {
			if (alwaysOn && !MocapState.isAlwaysOn()) {
				MocapState.setAlwaysOn(true);
				notifyPlayer("posecraft.mocap.on");
			}
			return;
		}
		if (!BlazePoseTracker.isSupported()) {
			notifyPlayer("posecraft.error.unsupported_os");
			return;
		}
		if (!WebcamCapture.initSubsystem()) {
			notifyPlayer("posecraft.error.camera_init");
			return;
		}
		List<WebcamCapture.CameraInfo> cameras = WebcamCapture.listCameras();
		if (cameras.isEmpty()) {
			notifyPlayer("posecraft.error.no_camera");
			return;
		}
		String wanted = PoseCraftConfig.get().camera;
		WebcamCapture.CameraInfo camera = cameras.stream()
				.filter(c -> c.name().equals(wanted)).findFirst().orElse(cameras.getFirst());
		PoseCraft.LOGGER.info("Cameras found: {}. Using '{}'", cameras, camera.name());

		Worker w = new Worker(camera);
		worker = w;
		MocapState.setEnabled(true);
		MocapState.setAlwaysOn(alwaysOn);
		if (alwaysOn) notifyPlayer("posecraft.mocap.on");
		Thread thread = new Thread(w, "PoseCraft-Tracker");
		thread.setDaemon(true);
		thread.start();
	}

	/** Turns the webcam off. {@code quiet}: no message (standby timing out). Render thread. */
	public static void stop(boolean quiet) {
		Worker w = worker;
		if (w != null) w.running = false;
		worker = null;
		boolean wasShowing = MocapState.isAlwaysOn();
		MocapState.setEnabled(false);
		if (!quiet && wasShowing) notifyPlayer("posecraft.mocap.off");
	}

	/** Reopens the webcam after the camera setting changed, keeping the current mode. Render thread. */
	public static void restartCamera() {
		if (!isRunning()) return;
		boolean alwaysOn = MocapState.isAlwaysOn();
		stop(true);
		start(alwaysOn);
	}

	private static void notifyPlayer(String key, Object... args) {
		Minecraft mc = Minecraft.getInstance();
		mc.execute(() -> {
			if (mc.player != null) mc.player.sendOverlayMessage(Component.translatable(key, args));
		});
	}

	/** True while calibrating or recording, when the camera must not be put away. */
	public static boolean isBusy() {
		Worker w = worker;
		return w != null && (w.calibrator != null || w.recorder != null || w.calibrationRequested || w.recordToggleRequested);
	}

	/** Starts a T-pose calibration (turning mocap on first if needed). Call on the render thread. */
	public static void recalibrate() {
		start(true);
		Worker w = worker;
		if (w != null) w.calibrationRequested = true;
	}

	/** Starts or stops recording a tracking clip (turning mocap on first if needed). Render thread. */
	public static void toggleRecording() {
		if (!isRunning()) start(false); // record without changing what the player sees
		Worker w = worker;
		if (w != null) w.recordToggleRequested = true;
	}

	private static Path calibrationFile() {
		return FabricLoader.getInstance().getConfigDir().resolve("posecraft-calibration.json");
	}

	private static synchronized Calibration calibration() {
		if (!calibrationLoaded) {
			calibration = Calibration.load(calibrationFile());
			calibrationLoaded = true;
			PoseCraft.LOGGER.info("Calibration: {}", calibration == null ? "none yet" : calibration);
		}
		return calibration;
	}

	private static synchronized void saveCalibration(Calibration c) {
		calibration = c;
		calibrationLoaded = true;
		c.save(calibrationFile());
	}

	private static synchronized HandTracker handTracker() throws Exception {
		if (handTracker == null) handTracker = new HandTracker();
		return handTracker;
	}

	private static synchronized BlazePoseTracker tracker() throws Exception {
		if (tracker == null) {
			long t0 = System.nanoTime();
			tracker = new BlazePoseTracker();
			PoseCraft.LOGGER.info("Pose models loaded in {} ms", (System.nanoTime() - t0) / 1_000_000);
		}
		return tracker;
	}

	private static final class Worker implements Runnable {
		private final WebcamCapture.CameraInfo cameraInfo;
		volatile boolean running = true;
		volatile boolean calibrationRequested;
		volatile boolean recordToggleRequested;
		private volatile TrackingRecorder recorder;
		private volatile Calibrator calibrator;
		private PoseSolver solver;

		Worker(WebcamCapture.CameraInfo cameraInfo) {
			this.cameraInfo = cameraInfo;
		}

		/** How long a new hint must persist before it replaces the one on screen (stops flicker). */
		private static final long HINT_SETTLE_NANOS = 350_000_000L;
		private String shownHint;
		private String pendingHint;
		private long pendingSince;

		private void runCalibrator(Calibrator c, PoseResult pose, PoseSolver solver, int w, int h, long now) {
			Calibrator.State state = c.update(pose, solver, w, h, now);
			switch (state) {
				case WAITING_FOR_POSE, HOLDING -> {
					String hint = state == Calibrator.State.HOLDING
							? "posecraft.calibrate.holding." + Math.min(3, Math.max(1, c.secondsLeft(now)))
							: c.hint().key;
					// The countdown and the first hint show at once; other changes must settle first.
					if (shownHint == null || state == Calibrator.State.HOLDING) {
						shownHint = hint;
						pendingHint = null;
					} else if (!hint.equals(shownHint)) {
						if (!hint.equals(pendingHint)) {
							pendingHint = hint;
							pendingSince = now;
						} else if (now - pendingSince >= HINT_SETTLE_NANOS) {
							shownHint = hint;
							pendingHint = null;
						}
					} else {
						pendingHint = null;
					}
					MocapState.setCalibrationStatus(shownHint);
				}
				case DONE -> {
					Calibration result = c.result();
					saveCalibration(result);
					solver.setCalibration(result);
					PoseCraft.LOGGER.info("Calibrated: {}", result);
					finishCalibration(result.hasArms() ? "posecraft.calibrate.done" : "posecraft.calibrate.partial");
				}
				default -> finishCalibration("posecraft.calibrate.timeout");
			}
		}

		private void finishCalibration(String key) {
			MocapState.setCalibrationStatus(null);
			shownHint = null;
			pendingHint = null;
			Minecraft mc = Minecraft.getInstance();
			mc.execute(() -> {
				if (mc.player != null) mc.player.sendOverlayMessage(Component.translatable(key, MocapKeybind.calibrateKeyName()));
			});
		}

		/** Framing tips during normal use. A tip must persist this long to show (or to clear). */
		private static final long TIP_SETTLE_NANOS = 700_000_000L;
		private String tipCandidate;
		private long tipSince;

		private void updateTrackingHint(PoseResult raw, Frame frame, long now) {
			String tip = null;
			if (raw == null) {
				tip = "posecraft.hint.lost";
			} else {
				float h = frame.height(), w = frame.width();
				float noseY = raw.imageY()[PoseResult.NOSE] / h;
				if (noseY < 0.04f) tip = "posecraft.hint.head_cut";
				else {
					for (int i : new int[] {PoseResult.LEFT_WRIST, PoseResult.RIGHT_WRIST}) {
						float x = raw.imageX()[i] / w, y = raw.imageY()[i] / h;
						if (raw.visibility()[i] > 0.3f && (x < 0.02f || x > 0.98f || y < 0.02f)) tip = "posecraft.hint.hands_cut";
					}
				}
			}
			if (!java.util.Objects.equals(tip, tipCandidate)) {
				tipCandidate = tip;
				tipSince = now;
			} else if (now - tipSince >= TIP_SETTLE_NANOS) {
				MocapState.setTrackingHint(calibrator != null || !PoseCraftConfig.get().framingHints ? null : tip);
			}
		}

		private void stopRecording() {
			recorder.close();
			PoseCraft.LOGGER.info("Saved {} frames to {}", recorder.frames(), recorder.dir());
			notifyPlayer("posecraft.record.stop", recorder.frames(), recorder.dir().getFileName().toString());
			recorder = null;
		}

		@Override
		public void run() {
			WebcamCapture camera = null;
			try {
				camera = WebcamCapture.open(cameraInfo);
				BlazePoseTracker tracker = tracker();
				tracker.reset();
				HandTracker handTracker = handTracker();
				handTracker.reset();
				PoseSolver solver = new PoseSolver();
				LandmarkSmoother smoother = new LandmarkSmoother();
				Calibration saved = calibration();
				solver.setCalibration(saved);
				if (saved == null) calibrationRequested = true; // first use: calibrate automatically
				this.solver = solver;
				boolean[] seen = new boolean[PoseResult.COUNT];
				float displayFps = 0f;
				long lastFrameNanos = 0L;

				long windowStart = System.nanoTime();
				int frames = 0, poses = 0;
				long inferNs = 0;
				PoseFrame lastPose = null;
				boolean warnedPending = false;
				boolean wasMirrored = false;

				while (running) {
					WebcamCapture.Permission permission = camera.permission();
					if (permission == WebcamCapture.Permission.DENIED) {
						notifyPlayer("posecraft.error.permission");
						break;
					}
					if (permission == WebcamCapture.Permission.PENDING && !warnedPending) {
						PoseCraft.LOGGER.info("Waiting for camera permission...");
						warnedPending = true;
					}

					Frame frame = camera.acquire();
					if (frame == null) {
						Thread.sleep(3);
						continue;
					}

					long t0 = System.nanoTime();
					PoseResult result = tracker.process(frame);
					HandResult.Pair hands = handTracker.process(frame, result);
					inferNs += System.nanoTime() - t0;
					frames++;

					long now = System.nanoTime();
					if (lastFrameNanos != 0L) {
						float instFps = 1e9f / Math.max(1L, now - lastFrameNanos);
						displayFps += (instFps - displayFps) * 0.1f;
					}
					lastFrameNanos = now;

					PoseResult smoothed = null;
					if (result != null) {
						poses++;
						boolean mirror = PoseCraftConfig.get().mirror;
						if (mirror != wasMirrored) {
							smoother.reset(); // the sides swapped: don't blend across the switch
							wasMirrored = mirror;
						}
						PoseResult body = hands.refine(result);
						smoothed = smoother.smooth(mirror ? body.mirrored(frame.width()) : body, now);
						if (mirror) hands = hands.mirrored(frame.width());
						solver.setFrameSize(frame.width(), frame.height());
						lastPose = solver.solve(smoothed, hands, now);
						MocapState.publish(lastPose);
						for (int i = 0; i < seen.length; i++) seen[i] = solver.seen(i);
					} else {
						smoother.reset();
						MocapState.publish(PoseFrame.empty());
					}

					// T-pose calibration: automatic the first time, or when the recalibrate key is pressed.
					if (calibrationRequested) {
						calibrationRequested = false;
						calibrator = new Calibrator(now);
						shownHint = null;
						pendingHint = null;
					}
					if (calibrator != null) {
						runCalibrator(calibrator, smoothed, solver, frame.width(), frame.height(), now);
						if (calibrator.state() == Calibrator.State.DONE || calibrator.state() == Calibrator.State.TIMED_OUT) {
							calibrator = null;
						}
					}
					updateTrackingHint(result, frame, now);

					// Debug recording of raw tracking data (recording key).
					if (recordToggleRequested) {
						recordToggleRequested = false;
						if (recorder == null) {
							recorder = TrackingRecorder.start(FabricLoader.getInstance().getGameDir().resolve("posecraft-recordings"),
									calibration(), frame.width(), frame.height(), now);
							PoseCraft.LOGGER.info("Recording tracking clip to {}", recorder.dir());
							notifyPlayer("posecraft.record.start");
						} else {
							stopRecording();
						}
					}
					if (recorder != null) {
						recorder.write(frame, result, result != null ? lastPose : null, now);
						if (recorder.expired(now)) stopRecording();
					}

					if (MocapState.isPreviewEnabled()) {
						// The preview shows the raw (unsmoothed) landmarks: useful for spotting tracking errors.
						MocapState.publishPreview(PreviewFrame.of(frame, result, seen, displayFps));
					}

					if (now - windowStart >= LOG_INTERVAL_NS) {
						double seconds = (now - windowStart) / 1e9;
						PoseCraft.LOGGER.info(String.format(Locale.ROOT,
								"[%dx%d] %.1f fps | infer %.1f ms | person in %d/%d frames%s",
								frame.width(), frame.height(), frames / seconds, inferNs / 1e6 / Math.max(1, frames),
								poses, frames, poses > 0 && lastPose != null ? " | " + describe(lastPose) : ""));
						windowStart = now;
						frames = 0;
						poses = 0;
						inferNs = 0;
					}
				}
			} catch (Throwable t) {
				PoseCraft.LOGGER.error("PoseCraft tracking stopped with an error", t);
				notifyPlayer("posecraft.error.generic", String.valueOf(t.getMessage()));
			} finally {
				if (camera != null) camera.close();
				if (recorder != null) stopRecording();
				MocapState.publish(PoseFrame.empty());
				if (running) {
					// Ended on its own (error / permission denied): flip the toggle back off.
					running = false;
					Minecraft.getInstance().execute(() -> {
						if (worker == this) {
							worker = null;
							MocapState.setEnabled(false);
						}
					});
				}
			}
		}
	}

	/** Compact one-line summary of a pose, in degrees, for the log. */
	static String describe(PoseFrame frame) {
		StringBuilder sb = new StringBuilder();
		for (BodyPart part : BodyPart.values()) {
			PartPose p = frame.get(part);
			if (sb.length() > 0) sb.append(" | ");
			sb.append(part.name()).append(' ');
			if (!p.visible()) {
				sb.append('-');
				continue;
			}
			sb.append(String.format(Locale.ROOT, "p%+.0f y%+.0f r%+.0f", deg(p.pitch()), deg(p.yaw()), deg(p.roll())));
			if (part != BodyPart.HEAD && part != BodyPart.TORSO) {
				sb.append(String.format(Locale.ROOT, " bend%.0f", deg(p.bend())));
			}
		}
		return sb.toString();
	}

	private static double deg(float rad) { return Math.toDegrees(rad); }
}

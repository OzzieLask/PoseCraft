package com.posecraft.client.tracking;

import static com.posecraft.client.tracking.PoseResult.*;

import com.posecraft.client.tracking.Calibration.Segment;
import com.posecraft.pose.PoseFrame.PartPose;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;

/**
 * T-pose calibration, run on the tracker thread. While the user holds both arms straight out to
 * the sides, the arms lie flat in the camera's view, so their on-screen length is their real
 * length. After a steady 2-second hold it measures every visible bone plus the resting angles of the
 * head and torso (the torso's tell the mod how the camera is tilted).
 *
 * <p>Each frame it also reports a {@link Hint} saying what is stopping the T-pose from counting,
 * so the player gets specific instructions instead of a silent wait.
 */
public final class Calibrator {
	public enum State { WAITING_FOR_POSE, HOLDING, DONE, TIMED_OUT }

	/** What the player should fix. The name maps to a translation key. */
	public enum Hint {
		NO_PERSON("cant_see_you"),
		SHOULDERS_HIDDEN("shoulders_hidden"),
		STEP_BACK("step_back"),
		RAISE_ARMS("raise_arms"),
		LOWER_ARMS("lower_arms"),
		STRAIGHTEN_ARMS("straighten_arms"),
		POINT_SIDEWAYS("point_sideways"),
		HOLD_STILL("holding"),
		NONE("waiting");

		public final String key;

		Hint(String key) { this.key = "posecraft.calibrate." + key; }
	}

	private static final long HOLD_NANOS = 2_000_000_000L;
	private static final long TIMEOUT_NANOS = 40_000_000_000L;
	/** Arm segments must be within ~25° of horizontal... */
	private static final float MAX_TILT = 0.45f;
	/** ...and look at least this fraction of their 3D length (i.e. not pointing at the camera). */
	private static final float MIN_FLATNESS = 0.75f;
	/** Elbow bent more than ~25° doesn't count as straight. */
	private static final float MIN_STRAIGHTNESS = 0.9f;
	/** Hands this close to the frame edge (fraction of width/height) count as cut off. */
	private static final float EDGE = 0.03f;

	private final long startNanos;
	private State state = State.WAITING_FOR_POSE;
	private Hint hint = Hint.NONE;
	private long holdStart;
	private final EnumMap<Segment, List<Float>> samples = new EnumMap<>(Segment.class);
	private final List<PartPose> headSamples = new ArrayList<>();
	private final List<PartPose> torsoSamples = new ArrayList<>();
	private Calibration result;

	public Calibrator(long nowNanos) {
		this.startNanos = nowNanos;
		for (Segment s : Segment.values()) samples.put(s, new ArrayList<>());
	}

	public State state() { return state; }

	public Hint hint() { return hint; }

	public Calibration result() { return result; }

	/** Seconds left in the hold (for a countdown), or -1 when not holding. */
	public int secondsLeft(long nowNanos) {
		if (state != State.HOLDING) return -1;
		return (int) Math.ceil((HOLD_NANOS - (nowNanos - holdStart)) / 1e9);
	}

	/**
	 * Feed one frame (smoothed landmarks, or null if nobody was found) plus the solver, which knows
	 * landmark visibility, the image-to-metres scale and the raw head angles.
	 */
	public State update(PoseResult p, PoseSolver solver, int frameWidth, int frameHeight, long nowNanos) {
		if (state == State.DONE || state == State.TIMED_OUT) return state;
		if (nowNanos - startNanos > TIMEOUT_NANOS) return state = State.TIMED_OUT;

		hint = p == null ? Hint.NO_PERSON : check(p, solver, frameWidth, frameHeight);
		if (hint != Hint.HOLD_STILL) {
			if (state == State.HOLDING) clearSamples();
			return state = State.WAITING_FOR_POSE;
		}
		if (state == State.WAITING_FOR_POSE) {
			state = State.HOLDING;
			holdStart = nowNanos;
		}
		collect(p, solver);
		if (nowNanos - holdStart >= HOLD_NANOS) {
			result = finish();
			state = State.DONE;
		}
		return state;
	}

	/** Returns the first problem with the pose, or HOLD_STILL if it is a good T-pose. */
	private static Hint check(PoseResult p, PoseSolver s, int w, int h) {
		if (!s.seen(LEFT_SHOULDER) || !s.seen(RIGHT_SHOULDER)) return Hint.SHOULDERS_HIDDEN;
		int[] arms = {LEFT_ELBOW, RIGHT_ELBOW, LEFT_WRIST, RIGHT_WRIST};
		for (int i : arms) {
			if (!s.seen(i) || nearEdge(p, i, w, h)) return Hint.STEP_BACK;
		}
		float[][] bones = {
				s.bone(p, RIGHT_SHOULDER, RIGHT_ELBOW), s.bone(p, RIGHT_ELBOW, RIGHT_WRIST),
				s.bone(p, LEFT_SHOULDER, LEFT_ELBOW), s.bone(p, LEFT_ELBOW, LEFT_WRIST)};

		// Each arm: upper arm and forearm should point the same way (elbow straight).
		if (straightness(bones[0], bones[1]) < MIN_STRAIGHTNESS || straightness(bones[2], bones[3]) < MIN_STRAIGHTNESS) {
			return Hint.STRAIGHTEN_ARMS;
		}
		for (float[] b : bones) {
			float screen = (float) Math.sqrt(b[0] * b[0] + b[1] * b[1]);
			if (screen < 1e-4f) return Hint.POINT_SIDEWAYS;
			if (b[1] > MAX_TILT * screen) return Hint.RAISE_ARMS;   // pointing too far down
			if (-b[1] > MAX_TILT * screen) return Hint.LOWER_ARMS;  // pointing too far up
		}
		for (float[] b : bones) {
			float screen = (float) Math.sqrt(b[0] * b[0] + b[1] * b[1]);
			float full = (float) Math.sqrt(b[0] * b[0] + b[1] * b[1] + b[2] * b[2]);
			if (screen < MIN_FLATNESS * full) return Hint.POINT_SIDEWAYS; // reaching towards/away from camera
		}
		return Hint.HOLD_STILL;
	}

	private static boolean nearEdge(PoseResult p, int i, int w, int h) {
		float x = p.imageX()[i] / w, y = p.imageY()[i] / h;
		return x < EDGE || x > 1 - EDGE || y < EDGE || y > 1 - EDGE;
	}

	private static float straightness(float[] a, float[] b) {
		float la = (float) Math.sqrt(a[0] * a[0] + a[1] * a[1]);
		float lb = (float) Math.sqrt(b[0] * b[0] + b[1] * b[1]);
		if (la < 1e-4f || lb < 1e-4f) return 0f;
		return (a[0] * b[0] + a[1] * b[1]) / (la * lb); // cosine of the on-screen elbow angle
	}

	private void collect(PoseResult p, PoseSolver s) {
		add(Segment.RIGHT_UPPER_ARM, p, RIGHT_SHOULDER, RIGHT_ELBOW, s);
		add(Segment.RIGHT_FOREARM, p, RIGHT_ELBOW, RIGHT_WRIST, s);
		add(Segment.LEFT_UPPER_ARM, p, LEFT_SHOULDER, LEFT_ELBOW, s);
		add(Segment.LEFT_FOREARM, p, LEFT_ELBOW, LEFT_WRIST, s);
		// Legs only count when standing straight (bone near vertical and flat on screen).
		addLeg(Segment.RIGHT_THIGH, p, RIGHT_HIP, RIGHT_KNEE, s);
		addLeg(Segment.RIGHT_SHIN, p, RIGHT_KNEE, RIGHT_ANKLE, s);
		addLeg(Segment.LEFT_THIGH, p, LEFT_HIP, LEFT_KNEE, s);
		addLeg(Segment.LEFT_SHIN, p, LEFT_KNEE, LEFT_ANKLE, s);
		PartPose head = s.rawHead();
		if (head.visible()) headSamples.add(head);
		PartPose torso = s.rawTorso();
		if (torso.visible()) torsoSamples.add(torso);
	}

	private void add(Segment seg, PoseResult p, int a, int b, PoseSolver s) {
		if (!s.seen(a) || !s.seen(b)) return;
		float[] v = s.bone(p, a, b);
		samples.get(seg).add((float) Math.sqrt(v[0] * v[0] + v[1] * v[1]));
	}

	private void addLeg(Segment seg, PoseResult p, int a, int b, PoseSolver s) {
		if (!s.seen(a) || !s.seen(b)) return;
		float[] v = s.bone(p, a, b);
		float screen = (float) Math.sqrt(v[0] * v[0] + v[1] * v[1]);
		float full = (float) Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
		if (v[1] > 0.85f * screen && screen >= MIN_FLATNESS * full) samples.get(seg).add(screen);
	}

	private void clearSamples() {
		for (List<Float> l : samples.values()) l.clear();
		headSamples.clear();
		torsoSamples.clear();
	}

	private Calibration finish() {
		Calibration c = new Calibration();
		for (Segment s : Segment.values()) {
			List<Float> l = samples.get(s);
			if (l.size() < 5) continue; // too few frames to trust
			l.sort(Float::compare);
			c.lengths[s.ordinal()] = l.get(l.size() / 2); // median
		}
		if (!headSamples.isEmpty()) {
			PartPose h = average(headSamples);
			c.headPitch = h.pitch();
			c.headYaw = h.yaw();
			c.headRoll = h.roll();
		}
		if (!torsoSamples.isEmpty()) {
			PartPose t = average(torsoSamples);
			c.torsoPitch = t.pitch();
			c.torsoYaw = t.yaw();
			c.torsoRoll = t.roll();
		}
		return c;
	}

	private static PartPose average(List<PartPose> poses) {
		float pitch = 0, yaw = 0, roll = 0;
		for (PartPose p : poses) {
			pitch += p.pitch();
			yaw += p.yaw();
			roll += p.roll();
		}
		int n = poses.size();
		return new PartPose(pitch / n, yaw / n, roll / n, 0f, true);
	}
}

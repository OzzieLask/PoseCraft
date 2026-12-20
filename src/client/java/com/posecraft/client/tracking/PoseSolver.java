package com.posecraft.client.tracking;

import static com.posecraft.client.tracking.PoseResult.*;

import com.posecraft.client.tracking.Calibration.Segment;
import com.posecraft.pose.PoseFrame;
import com.posecraft.pose.PoseFrame.BodyPart;
import com.posecraft.pose.PoseFrame.PartPose;
import java.util.EnumMap;
import org.joml.Matrix3f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Turns BlazePose world landmarks into Minecraft model-part rotations. Stateful (visibility
 * hysteresis, limb-length estimates, last front/back choice), so use one instance per session.
 *
 * <p><b>Coordinates.</b> Minecraft's player model space has y down, -z in front of the player and
 * the player's right side at -x. MediaPipe world space (subject facing the camera) has y down,
 * -z towards the camera (= in front of the subject) and the subject's right at -x. They line up.
 * Minecraft applies a part's rotations as Rz · Ry · Rx; a limb hanging down is (0, 1, 0) and after
 * xRot = a, zRot = c points to (-cos a·sin c, cos a·cos c, sin a), inverted below.
 *
 * <p><b>Depth.</b> A webcam measures left/right/up/down well but forward/back poorly. For each bone
 * we keep the on-screen (x, y) direction and rebuild the depth amount from foreshortening: a bone of
 * length L that looks s long on screen sticks out by √(L² − s²). That leaves only "towards or away
 * from the camera?" per bone, which is chosen by {@link #chooseSigns} using anatomy rules
 * (arms can't reach far behind the back, forearms rarely point backwards, knees only bend one way),
 * a bias towards "in front", agreement with the model's own depth guess, and a preference for
 * keeping the previous choice.
 *
 * <p>Arms go further ({@link ArmDepth}): they reach far enough towards the camera for perspective to
 * matter, so they are solved along real viewing rays. Legs keep the simpler flat version above.
 */
public final class PoseSolver {
	/** A hidden forearm relaxes to this much forward bend over RELAX seconds; a returning one eases in over RETURN. */
	private static final float RELAXED_BEND = 0.5f, FORE_RELAX_TAU = 0.8f, FORE_RETURN_TAU = 0.07f;
	/** Arm movement in one webcam frame (in arm lengths) that needs a second frame to confirm it. */
	private static final float ARM_LEAP = 0.45f;
	private static final float VIS_ON = 0.6f;
	/** How far a folded upper arm swings towards the forearm, and how folded (-cos of the bend) gets all of it. */
	private static final float UNFOLD = 0.75f, UNFOLD_FULL = 0.7f;
	private static final float VIS_OFF = 0.35f;

	private final boolean[] seen = new boolean[PoseResult.COUNT];
	private final EnumMap<BodyPart, Limb> limbs = new EnumMap<>(BodyPart.class);
	private Calibration calibration;
	private PartPose rawHead = PartPose.HIDDEN;
	private PartPose rawTorso = PartPose.HIDDEN;
	/** Metres per image pixel, so 2D image directions can be mixed with BlazePose's metric depth. */
	private float metresPerPixel = -1f;
	/**
	 * Focal length as a fraction of image height, for a typical webcam (~75° diagonal field of view).
	 * Real webcams vary by some 10-20%, which the arm solver tolerates.
	 */
	private static final float FOCAL_PER_HEIGHT = 1.3f;
	private float focal = FOCAL_PER_HEIGHT * 480;
	/** Upper arm's on-screen length, as a part of its real length, from which its elbow counts as in plain view. */
	private static final float ELBOW_PLAIN_LOW = 0.6f, ELBOW_PLAIN_HIGH = 0.8f;
	/** Upper arm on-screen length / real length: below LOW the elbow is ignored, above HIGH fully trusted. */
	private static final float ELBOW_TRUST_LOW = 0.4f, ELBOW_TRUST_HIGH = 0.7f;
	/** Torso limits (radians): lean back / forward bow, twist, side lean. Positive pitch = bowing forwards. */
	private static final float TORSO_PITCH_BACK = -0.35f, TORSO_PITCH_FORWARD = 1.2f;
	private static final float TORSO_YAW = 1.0f, TORSO_ROLL = 0.6f;
	/** Torso leans smaller than this (radians, ~4°) count as upright. */
	private static final float TORSO_DEAD_ZONE = 0.07f;
	/** Elbow bend (radians) below which the bend direction is ignored, and the extra bend to fully trust it. */
	private static final float TWIST_MIN_BEND = 0.2f, TWIST_FULL_BEND = 0.4f;
	/** Whole-body turn limit (radians, ~95°): past side-on the tracker mixes up left and right. */
	private static final float BODY_YAW = 1.65f;
	/** Hip turns smaller than this (radians, ~6°) count as facing forwards. */
	private static final float BODY_YAW_DEAD_ZONE = 0.1f;
	/**
	 * Hips out of view (sitting at a desk): shoulder turns up to this much (radians, ~29°) stay a twist
	 * of the torso; anything beyond turns the whole body, as when swivelling a chair.
	 */
	private static final float SEATED_TWIST = 0.5f;
	/**
	 * Jumping. Each of hips and ankles tracks its "ground" height on screen: it follows quickly when
	 * the point drops and slowly (RISE_TAU seconds) when it rises, so a jump stands out while
	 * stepping back or the camera drifting fades away. The body only lifts when hips and both ankles
	 * all rise (standing up from a chair or lifting one foot doesn't count).
	 */
	private static final float GROUND_FALL_TAU = 0.15f, GROUND_RISE_TAU = 2.0f;
	/** Rises smaller than this (metres) are tracking noise; lifts are capped at JUMP_MAX. */
	private static final float JUMP_DEAD_ZONE = 0.03f, JUMP_MAX = 0.8f;
	/** Ground heights (image y, pixels) of the hip midpoint and the left and right ankles; null = not tracking. */
	private float[] ground;
	private long lastNanos;
	/** Seconds since the previous {@link #solve}; 0 on the first. */
	private float frameDt;
	private long lastSolveNanos;

	/**
	 * Bones used to estimate {@link #metresPerPixel}: pairs of landmarks. Torso and head only: an arm
	 * reaching at the camera looks short on screen while the model's 3D length stays long, which
	 * would inflate the scale and make every limb look less foreshortened (arms droop when reaching).
	 */
	private static final int[][] SCALE_BONES = {
			{LEFT_SHOULDER, RIGHT_SHOULDER}, {LEFT_HIP, RIGHT_HIP}, {LEFT_EAR, RIGHT_EAR},
			{LEFT_SHOULDER, LEFT_HIP}, {RIGHT_SHOULDER, RIGHT_HIP},
	};

	public PoseSolver() {
		limbs.put(BodyPart.RIGHT_ARM, new Limb(true, Segment.RIGHT_UPPER_ARM, Segment.RIGHT_FOREARM));
		limbs.put(BodyPart.LEFT_ARM, new Limb(true, Segment.LEFT_UPPER_ARM, Segment.LEFT_FOREARM));
		limbs.put(BodyPart.RIGHT_LEG, new Limb(false, Segment.RIGHT_THIGH, Segment.RIGHT_SHIN));
		limbs.put(BodyPart.LEFT_LEG, new Limb(false, Segment.LEFT_THIGH, Segment.LEFT_SHIN));
	}

	/** Webcam image size in pixels, which sets how strong perspective is. */
	private int frameWidth = 640, frameHeight = 480;

	public void setFrameSize(int width, int height) {
		focal = FOCAL_PER_HEIGHT * Math.min(width, height);
		frameWidth = width;
		frameHeight = height;
	}

	public void setCalibration(Calibration calibration) { this.calibration = calibration; }

	/** Head angles from the last {@link #solve} before the calibration offset (for calibrating). */
	public PartPose rawHead() { return rawHead; }

	/** Torso angles from the last {@link #solve} before camera correction, or HIDDEN (for calibrating). */
	public PartPose rawTorso() { return rawTorso; }

	public PoseFrame solve(PoseResult p, long timestampNanos) { return solve(p, HandResult.Pair.NONE, timestampNanos); }

	/** @param hands close-up hand tracking for the same frame: turns the wrists (see {@link #wrist}) */
	public PoseFrame solve(PoseResult p, HandResult.Pair hands, long timestampNanos) {
		frameDt = lastSolveNanos == 0L ? 0f : Math.max(0f, Math.min(0.5f, (timestampNanos - lastSolveNanos) / 1e9f));
		lastSolveNanos = timestampNanos;
		updateSeen(p);
		updateScale(p);
		EnumMap<BodyPart, PartPose> parts = new EnumMap<>(BodyPart.class);

		boolean shouldersVisible = seen(LEFT_SHOULDER, RIGHT_SHOULDER);
		boolean hipsVisible = seen(LEFT_HIP, RIGHT_HIP);
		float hipWeight = hipsVisible ? 1f : hipWeight(p);
		float[][] camera = cameraCorrection();
		rawTorso = PartPose.HIDDEN;
		Basis torso = Basis.WORLD;
		if (shouldersVisible) {
			Basis raw = torsoBasis(p, hipWeight, camera);
			rawTorso = eulerOf(raw.x, raw.y, raw.z, hipsVisible); // calibrate pitch only with hips in view
			torso = raw;
		}

		parts.put(BodyPart.HEAD, head(p, torso));
		if (!shouldersVisible) {
			ground = null;
			return new PoseFrame(timestampNanos, parts);
		}

		PoseFrame.Root root = root(p, torso, hipsVisible, timestampNanos);
		parts.put(BodyPart.TORSO, torsoPose(torso, hipWeight > 0f, root.yaw()));
		limbs.get(BodyPart.RIGHT_ARM).hand = hands.right();
		limbs.get(BodyPart.LEFT_ARM).hand = hands.left();
		parts.put(BodyPart.RIGHT_ARM, limb(p, torso, BodyPart.RIGHT_ARM, RIGHT_SHOULDER, RIGHT_ELBOW, RIGHT_WRIST));
		parts.put(BodyPart.LEFT_ARM, limb(p, torso, BodyPart.LEFT_ARM, LEFT_SHOULDER, LEFT_ELBOW, LEFT_WRIST));
		if (RETARGET) retargetHands(p, torso, parts);
		parts.put(BodyPart.RIGHT_ARM, wrist(limbs.get(BodyPart.RIGHT_ARM), torso, parts.get(BodyPart.RIGHT_ARM), hands.right()));
		parts.put(BodyPart.LEFT_ARM, wrist(limbs.get(BodyPart.LEFT_ARM), torso, parts.get(BodyPart.LEFT_ARM), hands.left()));
		leanIn(p, torso, hipWeight, parts);
		parts.put(BodyPart.RIGHT_LEG, limb(p, torso, BodyPart.RIGHT_LEG, RIGHT_HIP, RIGHT_KNEE, RIGHT_ANKLE));
		parts.put(BodyPart.LEFT_LEG, limb(p, torso, BodyPart.LEFT_LEG, LEFT_HIP, LEFT_KNEE, LEFT_ANKLE));
		return new PoseFrame(timestampNanos, parts, root);
	}

	public boolean seen(int i) { return seen[i]; }

	private void updateSeen(PoseResult p) {
		for (int i = 0; i < PoseResult.COUNT; i++) {
			float v = p.visibility()[i];
			if (v >= VIS_ON) seen[i] = true;
			else if (v < VIS_OFF) seen[i] = false;
		}
	}

	private boolean seen(int... ids) {
		for (int i : ids) if (!seen[i]) return false;
		return true;
	}

	// ---------------------------------------------------------------- limbs

	/** How long an arm has to be out of the picture, or back in it, before that counts (seconds). */
	private static final float SETTLE_SECONDS = 0.2f;

	/**
	 * Whether an arm is only being guessed at. Sitting at a desk, a resting arm is below the picture; the
	 * model still makes up an elbow and a hand for it, differently every frame.
	 */
	private boolean offCamera(PoseResult p, Limb limb, int elbow, int wrist) {
		if (limb.hand != null) { // a recognised hand is proof
			limb.changing = 0f;
			return limb.away = false;
		}
		boolean elbowIn = inPicture(p, elbow), wristIn = inPicture(p, wrist);
		if (limb.away) { // coming back takes a clear view, not a guess that wandered into the picture
			elbowIn &= p.visibility()[elbow] >= VIS_ON;
			wristIn &= p.visibility()[wrist] >= VIS_ON;
		}
		// Time spent disagreeing with the current answer; short blips (a fast punch) don't change it.
		limb.changing = (elbowIn || wristIn) == limb.away ? limb.changing + frameDt : 0f;
		if (limb.changing >= SETTLE_SECONDS) {
			limb.away = !limb.away;
			limb.changing = 0f;
		}
		return limb.away;
	}

	private boolean inPicture(PoseResult p, int i) { return inPicture(p, i, 0f); }

	/** @param margin how far from the picture's edge it has to be, as a share of the picture's height */
	private boolean inPicture(PoseResult p, int i, float margin) {
		float x = p.imageX()[i], y = p.imageY()[i], m = margin * frameHeight;
		return x > m && y > m && x < frameWidth - m && y < frameHeight - m;
	}

	private PartPose limb(PoseResult p, Basis torso, BodyPart part, int root, int mid, int end) {
		Limb limb = limbs.get(part);
		boolean known = seen(root) && (seen(mid) || limb.hand != null);
		boolean away = known && limb.arm && offCamera(p, limb, mid, end);
		if (limb.arm && limb.straight != null && limb.reach.committed() && (!known || away)) {
			// A fist at the lens hides its own arm: keep punching until it comes back.
			limb.reaching = limb.reach.update(Float.NaN, Float.NaN, 0f, 0f, frameDt);
			return limbPose(limb, torso, limb.straight, limb.straight);
		}
		if (!known || away) {
			limb.depth.reset(); // don't compare with a stale pose when it comes back
			limb.fore = null;
			limb.foreTrust = 1f;
			limb.leaping = false;
			limb.upperDz.reset();
			limb.lowerDz.reset();
			limb.reach.reset();
			limb.reaching = 0f;
			limb.straight = null;
			return PartPose.HIDDEN;
		}
		float[] upperRaw = bone(p, root, mid);
		float[] lowerRaw = seen(end) ? bone(p, mid, end) : null;

		if (limb.arm && metresPerPixel > 0f) return arm(p, torso, limb, upperRaw, lowerRaw, root, mid, end);

		float upperLen = limb.upper.length(upperRaw, calibratedLength(limb.upperSeg));
		float lowerLen = lowerRaw == null ? 0f : limb.lower.length(lowerRaw, calibratedLength(limb.lowerSeg));
		chooseSigns(limb, torso, upperRaw, upperLen, lowerRaw, lowerLen);

		float[] upper = normalize(withDepth(upperRaw, upperLen, limb.upperSign));
		float[] lower = lowerRaw == null ? null : normalize(withDepth(lowerRaw, lowerLen, limb.lowerSign));
		return limbPose(limb, torso, upper, lower);
	}

	/** An arm, solved in true perspective: see {@link ArmDepth}. */
	private PartPose arm(PoseResult p, Basis torso, Limb limb, float[] upperRaw, float[] lowerRaw, int root, int mid, int end) {
		float upperCal = armLength(Segment.LEFT_UPPER_ARM, Segment.RIGHT_UPPER_ARM);
		float lowerCal = armLength(Segment.LEFT_FOREARM, Segment.RIGHT_FOREARM);
		float upperLen = upperCal > 0f ? upperCal : limb.upper.length(upperRaw, 0f);
		float lowerLen = lowerRaw == null ? 0f : lowerCal > 0f ? lowerCal : limb.lower.length(lowerRaw, 0f);

		// Distance from the camera: how small a metre looks at the torso. Rays are measured from the
		// middle of the shoulders, matching the pose model, which also looks straight at the person.
		float distance = focal * metresPerPixel;
		float shoulderDepth = p.wz(root) - (p.wz(LEFT_SHOULDER) + p.wz(RIGHT_SHOULDER)) / 2;
		float z = distance + 0.5f * shoulderDepth; // damped like torsoBasis
		float[] rootRay = ray(p, root);
		float[] shoulder = {rootRay[0] * z, rootRay[1] * z, z};
		float[] elbowRay = ray(p, mid);
		float[] wristRay = lowerRaw == null ? null : ray(p, end);

		float[][] bones = limb.depth.solve(shoulder, elbowRay, wristRay, upperLen, lowerLen,
				upperRaw[2], lowerRaw == null ? 0f : lowerRaw[2],
				lowerRaw == null ? Float.NaN : handDepth(p, limb, end), torso.z);
		float[] upper = asSeen(limb.upperDz, bones[0], upperRaw);
		float[] lower = bones[1] == null ? null : asSeen(limb.lowerDz, bones[1], lowerRaw);
		if (lower != null) {
			float[][] fixed = trustWrist(limb, shoulder, wristRay, upperLen + lowerLen, bones[0], bones[1], upper, lower,
					(float) Math.hypot(upperRaw[0], upperRaw[1]) / Math.max(0.05f, upperLen));
			upper = fixed[0];
			lower = fixed[1];
		}
		float[][] steady = steady(limb, torso.toLocal(upper), lower == null ? null : torso.toLocal(lower));
		upper = torso.toWorld(steady[0]);
		lower = torso.toWorld(steady[1]);
		upper = unfold(upper, lower);

		// Thrown at the camera: straighten the arm out towards where the hand is in the picture.
		float nearer = limb.hand == null ? Float.NaN : distance - Reach.distance(limb.hand, focal);
		float fore = lowerRaw == null || !inPicture(p, end, REACH_MARGIN) ? Float.NaN : (float) Math.hypot(p.imageX()[end] - p.imageX()[mid], p.imageY()[end] - p.imageY()[mid])
				* metresPerPixel / Math.max(0.05f, lowerLen);
		float below = (p.imageY()[end] - p.imageY()[root]) * metresPerPixel;
		limb.reaching = limb.reach.update(nearer, fore, below, limb.contact, frameDt);
		// A hand lost at the lens leaves a made-up wrist behind, so then the last good direction is kept.
		if (wristRay != null && (limb.hand != null || limb.straight == null || (inPicture(p, end, REACH_MARGIN) && p.visibility()[end] >= VIS_ON))) {
			limb.straight = normalize(ArmDepth.onRay(shoulder, wristRay, upperLen + lowerLen, true));
		}
		if (limb.straight != null && limb.reaching > 0.01f) {
			upper = blend(upper, limb.straight, limb.reaching);
			lower = blend(lower, limb.straight, limb.reaching);
		}
		return limbPose(limb, torso, upper, lower);
	}

	/**
	 * Bone direction that looks like the webcam picture: how far it points towards the camera comes from
	 * the depth solve (smoothed), its direction on screen straight from the image. Without this, small
	 * depth errors leak into sideways movement through perspective and shrink a wave to half its swing.
	 * Bones pointing nearly at the camera do need the perspective-corrected direction: their
	 * on-screen part is mostly perspective.
	 */
	private float[] asSeen(OneEuroFilter depthFilter, float[] solved, float[] raw) {
		float[] s = normalize(solved);
		float z = clamp(depthFilter.filter(s[2], frameDt));
		float t = clamp01((Math.abs(z) - 0.6f) / 0.3f);
		float seen = (float) Math.hypot(raw[0], raw[1]), solvedXy = (float) Math.hypot(s[0], s[1]);
		if (seen < 1e-4f || solvedXy < 1e-4f) return s;
		float x = raw[0] / seen * (1 - t) + s[0] / solvedXy * t, y = raw[1] / seen * (1 - t) + s[1] / solvedXy * t;
		float len = Math.max(1e-4f, (float) Math.hypot(x, y));
		float flat = (float) Math.sqrt(Math.max(0f, 1f - z * z));
		return normalize(new float[] {x / len * flat, y / len * flat, z});
	}

	/**
	 * Takes out tracking glitches (torso-space bone directions in and out).
	 *
	 * <p>A hand that blurs or leaves the picture used to snap the elbow straight for a frame or two,
	 * which was most of the visible twitching. Now the forearm stays where it was, slowly relaxes if
	 * the hand stays away, and eases back when it returns. A sudden leap of the whole arm has to be
	 * confirmed by a second webcam frame before it is believed.
	 */
	private float[][] steady(Limb limb, float[] upper, float[] lower) {
		if (lower == null) {
			limb.foreTrust = 0f;
			float[] relaxed = normalize(new float[] {upper[0], upper[1], upper[2] - RELAXED_BEND});
			float ease = 1f - (float) Math.exp(-frameDt / FORE_RELAX_TAU);
			lower = limb.fore == null ? relaxed : blend(limb.fore, relaxed, ease);
		} else if (limb.fore != null && limb.foreTrust < 0.99f) {
			limb.foreTrust += (1f - limb.foreTrust) * (1f - (float) Math.exp(-frameDt / FORE_RETURN_TAU));
			lower = blend(limb.fore, lower, limb.foreTrust);
		}
		if (limb.fore != null) {
			float leap = 0f;
			for (int i = 0; i < 3; i++) {
				float d = 0.4f * (upper[i] - limb.up[i]) + 0.6f * (lower[i] - limb.fore[i]);
				leap += d * d;
			}
			if (leap > ARM_LEAP * ARM_LEAP && !limb.leaping) {
				limb.leaping = true;
				return new float[][] {limb.up, limb.fore};
			}
		}
		limb.leaping = false;
		limb.up = upper;
		limb.fore = lower;
		return new float[][] {upper, lower};
	}

	/**
	 * Lifts the elbow of a tightly folded arm. Copying a real fold onto Minecraft's short, thick arm
	 * crumples it into a stub at the shoulder: hands held up beside the face ended up below the chin.
	 * The forearm keeps its exact direction (it carries the gesture); the upper arm swings towards it,
	 * so the hand rises to where the real one is. Arms bent less than a right angle don't change.
	 */
	private static float[] unfold(float[] upper, float[] lower) {
		float t = clamp01(-dot(upper, lower) / UNFOLD_FULL);
		float k = UNFOLD * t * t * (3 - 2 * t);
		return normalize(new float[] {upper[0] + lower[0] * k, upper[1] + lower[1] * k, upper[2] + lower[2] * k});
	}

	/** Viewing ray of a landmark as {x/z, y/z}, relative to looking straight at the shoulders. */
	private float[] ray(PoseResult p, int i) {
		float cx = (p.imageX()[LEFT_SHOULDER] + p.imageX()[RIGHT_SHOULDER]) / 2;
		float cy = (p.imageY()[LEFT_SHOULDER] + p.imageY()[RIGHT_SHOULDER]) / 2;
		return new float[] {(p.imageX()[i] - cx) / focal, (p.imageY()[i] - cy) / focal};
	}

	/**
	 * Distance of the hand from the camera judged by its size: the model knows how big the palm is in
	 * metres, the image shows how big it looks. NaN when the hand isn't clearly seen.
	 */
	private float handDepth(PoseResult p, Limb limb, int wrist) {
		int pinky = wrist + 2, index = wrist + 4;
		if (!seen(wrist, pinky, index)) return limb.handDepth = Float.NaN;
		int[][] palm = {{wrist, index}, {wrist, pinky}, {index, pinky}};
		float image = 0f, world = 0f;
		for (int[] e : palm) {
			image += Math.hypot(p.imageX()[e[0]] - p.imageX()[e[1]], p.imageY()[e[0]] - p.imageY()[e[1]]);
			world += Math.hypot(p.wx(e[0]) - p.wx(e[1]), p.wy(e[0]) - p.wy(e[1]));
		}
		if (image < 12f || world < 0.05f) return limb.handDepth = Float.NaN;
		float d = focal * world / image;
		limb.handDepth = Float.isNaN(limb.handDepth) ? d : limb.handDepth + (d - limb.handDepth) * 0.3f;
		return limb.handDepth;
	}

	private static PartPose limbPose(Limb limb, Basis torso, float[] upper, float[] lower) {
		float[] upperLocal = torso.toLocal(upper);
		float pitch = (float) Math.asin(clamp(upperLocal[2]));
		float roll = (float) Math.atan2(-upperLocal[0], upperLocal[1]);
		float bend = lower == null ? 0f : (float) Math.acos(clamp(dot(upper, lower)));
		if (!limb.arm || lower == null) return new PartPose(pitch, 0f, roll, bend, true);
		return twistedArm(limb, upperLocal, torso.toLocal(lower), bend);
	}

	/**
	 * Full upper-arm rotation including twist, so the elbow bends in the same plane as the real one.
	 *
	 * <p>Bendable Cuboids always folds the forearm towards one fixed face of the upper-arm cube. Without
	 * twist that meant every bend went forwards: a forearm swinging sideways (a wave) or across the
	 * body showed up as one tipping forwards and back. Here the upper arm is rotated about its own
	 * axis until its front points at the forearm, then the rotation is converted to Minecraft's angles
	 * (applied as Z, then Y, then X: R = Rz(roll) * Ry(yaw) * Rx(pitch)).
	 */
	private static PartPose twistedArm(Limb limb, float[] u, float[] l, float bend) {
		float pitch0 = (float) Math.asin(clamp(u[2]));
		float roll0 = (float) Math.atan2(-u[0], u[1]);
		// Default bend direction (no twist): where the cube's front (-Z) face points for pitch0/roll0.
		float[] noTwist = {
				(float) (-Math.sin(roll0) * Math.sin(pitch0)),
				(float) (Math.cos(roll0) * Math.sin(pitch0)),
				(float) -Math.cos(pitch0)};
		float[] fallback = limb.bendDir != null ? perpendicular(limb.bendDir, u) : null;
		if (fallback == null) fallback = noTwist;

		// Measured bend direction: the forearm's component perpendicular to the upper arm. A nearly
		// straight elbow has no reliable direction, so it fades to the previous one.
		float[] measured = perpendicular(l, u);
		float w = measured == null ? 0f : clamp01((bend - TWIST_MIN_BEND) / TWIST_FULL_BEND);
		float[] n = fallback;
		if (w > 0f) {
			float[] mix = {
					fallback[0] + (measured[0] - fallback[0]) * w,
					fallback[1] + (measured[1] - fallback[1]) * w,
					fallback[2] + (measured[2] - fallback[2]) * w};
			float[] p = perpendicular(mix, u);
			if (p != null) n = p;
		}
		limb.bendDir = n;

		// Rotation matrix columns: X, Y = bone axis, Z = back of the cube (the elbow folds towards -Z,
		// the front; MocapAnimation sends arm bends to Bendable Cuboids as negative values for that).
		float[] z = {-n[0], -n[1], -n[2]};
		float[] x = cross(u, z);
		float yaw = (float) Math.asin(clamp(-x[2]));
		float pitch = (float) Math.atan2(u[2], z[2]);
		float roll = (float) Math.atan2(x[1], x[0]);
		return new PartPose(pitch, yaw, roll, bend, true);
	}

	/** {@code v} with its component along unit vector {@code axis} removed, normalized; null if ~parallel. */
	private static float[] perpendicular(float[] v, float[] axis) {
		float d = dot(v, axis);
		float[] p = {v[0] - axis[0] * d, v[1] - axis[1] * d, v[2] - axis[2] * d};
		float len = (float) Math.sqrt(dot(p, p));
		return len < 1e-3f ? null : new float[] {p[0] / len, p[1] / len, p[2] / len};
	}

	/**
	 * When an upper arm points at the camera it is a short blob on screen and the model's elbow
	 * guess becomes unreliable: in recordings it lands well below the real elbow, which made
	 * straight forward reaches look bent with the forearm pointing up. Wrists are tracked much
	 * better, so in that case the arm is rebuilt as a straight line from shoulder to wrist.
	 *
	 * <p>The elbow is trusted when the upper arm is long on screen (not foreshortened) and lies
	 * on the same side as the wrist. In between, the two answers are blended.
	 */
	private static float[][] trustWrist(Limb limb, float[] shoulder, float[] wristRay, float total,
			float[] upperBone, float[] lowerBone, float[] upper, float[] lower, float elbowSeen) {
		float wx = upperBone[0] + lowerBone[0], wy = upperBone[1] + lowerBone[1], wz = upperBone[2] + lowerBone[2];
		float upScreen = (float) Math.hypot(upper[0], upper[1]); // 1 = flat to the camera, 0 = pointing at it
		float wScreen = (float) Math.hypot(wx, wy);

		float trust = clamp01((upScreen - ELBOW_TRUST_LOW) / (ELBOW_TRUST_HIGH - ELBOW_TRUST_LOW));
		if (upScreen > 1e-4f && wScreen > 1e-4f) {
			// An elbow on the opposite side of the shoulder from the wrist is a tracking error.
			float cos = (upper[0] * wx + upper[1] * wy) / (upScreen * wScreen);
			// Unless the upper arm shows at nearly full length: then the elbow is in plain view, and the
			// arm really is folded (fists up in a guard, with the elbows hanging and the hands above).
			trust *= Math.max(clamp01(cos / 0.3f), clamp01((elbowSeen - ELBOW_PLAIN_LOW) / (ELBOW_PLAIN_HIGH - ELBOW_PLAIN_LOW)));
		}
		limb.elbowTrust += (trust - limb.elbowTrust) * 0.6f; // smooth so the arm doesn't flicker, but quick enough for a punch
		float t = limb.elbowTrust;
		if (t > 0.99f) return new float[][] {upper, lower};

		// Straight arm reaching the wrist, in front unless the hand was clearly placed behind.
		float[] straight = normalize(ArmDepth.onRay(shoulder, wristRay, total, wz <= 0.25f * total));
		return new float[][] {blend(straight, upper, t), blend(straight, lower, t)};
	}

	private static float[] blend(float[] a, float[] b, float t) {
		return normalize(new float[] {a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t, a[2] + (b[2] - a[2]) * t});
	}

	private static float clamp01(float v) { return Math.max(0f, Math.min(1f, v)); }

	// ---------------------------------------------------------------- wrists

	/** Furthest the hand tilts away from the forearm, and turns around it (radians): about as far as a real one. */
	private static final float WRIST_MAX_TILT = (float) Math.toRadians(55), WRIST_MAX_TURN = (float) Math.toRadians(95);
	/** Smoothing of the hand's angle; when the hand is lost, hold it this long, then straighten (seconds). */
	private static final float WRIST_TAU = 0.08f, WRIST_LEAP = 0.8f, WRIST_HOLD = 0.5f, WRIST_RELAX_TAU = 0.5f;

	/** Unit vector between two hand landmarks in torso space. */
	private static float[] handBone(Basis torso, HandResult h, int from, int to) {
		float[] w = h.world();
		return torso.toLocal(normalize(new float[] {w[to * 3] - w[from * 3], w[to * 3 + 1] - w[from * 3 + 1], w[to * 3 + 2] - w[from * 3 + 2]}));
	}

	/**
	 * 0..1: how far a hand's angle can be believed. With the fingers towards the camera the model mixes
	 * up palm and back, and then also takes a left hand for a right one. Hands cut off by the edge of
	 * the picture are guesswork too.
	 */
	private float handTrust(HandResult h, boolean right) {
		int outside = 0;
		for (int i = 0; i < HandResult.COUNT; i++) {
			if (h.imageX()[i] < 0 || h.imageY()[i] < 0 || h.imageX()[i] > frameWidth || h.imageY()[i] > frameHeight) outside++;
		}
		if (outside > HandResult.COUNT / 4) return 0f;
		return clamp01(((right ? h.rightness() : 1f - h.rightness()) - 0.5f) / 0.3f) * clamp01((h.score() - 0.5f) / 0.3f);
	}

	/**
	 * Turns the hand as the real one is turned, whatever the Minecraft forearm ended up doing: the
	 * hand's direction in space is measured and expressed relative to the final forearm.
	 */
	private PartPose wrist(Limb limb, Basis torso, PartPose arm, HandResult hand) {
		if (!arm.visible()) {
			limb.wrist.identity();
			return arm;
		}
		float trust = hand == null ? 0f : handTrust(hand, limb == limbs.get(BodyPart.RIGHT_ARM));
		float[] y = trust > 0f ? handBone(torso, hand, HandResult.WRIST, HandResult.MIDDLE_KNUCKLE) : null;
		float[] z = y == null ? null : perpendicular(handBone(torso, hand, HandResult.INDEX_KNUCKLE, HandResult.PINKY_KNUCKLE), y);
		if (z != null) {
			float[] x = cross(y, z);
			Quaternionf inSpace = new Quaternionf().setFromNormalized(new Matrix3f(x[0], x[1], x[2], y[0], y[1], y[2], z[0], z[1], z[2]));
			Quaternionf target = new Quaternionf().rotationZYX(arm.roll(), arm.yaw(), arm.pitch()).rotateX(-arm.bend()).conjugate().mul(inSpace);
			limit(target);
			boolean sudden = between(target, limb.wristSeen) > WRIST_LEAP;
			limb.wristSeen.set(target);
			if (!sudden) { // a leap has to show up twice in a row to be believed
				limb.handLost = 0f;
				limb.wrist.slerp(target, 1f - (float) Math.exp(-frameDt * trust / WRIST_TAU));
			}
		} else {
			limb.handLost += frameDt;
			if (limb.handLost > WRIST_HOLD) limb.wrist.slerp(new Quaternionf(), 1f - (float) Math.exp(-frameDt / WRIST_RELAX_TAU));
		}
		return arm.withWrist(wristOf(limb));
	}

	/** Angle between two rotations (radians). */
	private static float between(Quaternionf a, Quaternionf b) { return 2f * (float) Math.acos(clamp(Math.abs(a.dot(b)))); }

	/** Keeps a wrist rotation within what a wrist can do: some turning around the forearm, then some tilt. */
	private static void limit(Quaternionf q) {
		if (q.w < 0) q.set(-q.x, -q.y, -q.z, -q.w);
		float turn = 2f * (float) Math.atan2(q.y, q.w);
		Quaternionf turned = new Quaternionf().rotationY(turn);
		Quaternionf tilt = new Quaternionf(q).mul(turned.conjugate(new Quaternionf())).normalize();
		float angle = 2f * (float) Math.acos(clamp(Math.abs(tilt.w)));
		if (angle > WRIST_MAX_TILT) tilt.set(new Quaternionf().slerp(tilt, WRIST_MAX_TILT / angle));
		q.set(tilt.mul(turned.rotationY(clampRange(turn, -WRIST_MAX_TURN, WRIST_MAX_TURN))));
	}

	private static PoseFrame.Wrist wristOf(Limb limb) {
		Quaternionf q = limb.wrist;
		float sign = q.w < 0 ? -1f : 1f;
		float sin = (float) Math.sqrt(q.x * q.x + q.y * q.y + q.z * q.z);
		if (sin < 1e-4f) return PoseFrame.Wrist.STRAIGHT;
		float k = sign * 2f * (float) Math.atan2(sin, Math.abs(q.w)) / sin;
		return new PoseFrame.Wrist(q.x * k, q.y * k, q.z * k);
	}

	// ---------------------------------------------------------------- contact-aware hands

	/*
	 * Minecraft body geometry in torso space: model pixels, origin at the neck pivot, y down, -z front.
	 * Arms pivot 2 px below the top of the shoulder; Bendable Cuboids bends the 12 px arm at its
	 * middle, 4 px below the pivot, and the hand ends 10 px below it. The arm's centre line runs 1 px
	 * outside the pivot, so that line (not the pivot) is used for hand positions.
	 */
	private static final float MC_UPPER = 4f, MC_LOWER = 6f;
	/** Offline tuning hook (replay tool); always null in the game. */
	static java.util.function.Consumer<String> DEBUG;
	static boolean RETARGET = true;
	private static final float[] MC_RIGHT_SHOULDER = {-6, 2, 0}, MC_LEFT_SHOULDER = {6, 2, 0};
	/** Human shoulder midpoint maps here; human metres are scaled by shoulder width to MC pixels. */
	private static final float[] MC_SHOULDER_MID = {0, 2, 0};
	private static final float MC_SHOULDER_WIDTH = 10f;
	/**
	 * Hand-to-body-spot distances (metres): within FULL the MC hand goes onto the matching MC spot;
	 * beyond RADIUS it follows the arm pose. Measured on recordings: a facepalm is 7-11 cm from the
	 * nose, hand over mouth ~15 cm, hands on hips 12-26 cm from the hip joint (closer to the waist).
	 */
	private static final float CONTACT_FULL = 0.10f, CONTACT_RADIUS = 0.22f;
	/** Hand speeds (metres/second): below SETTLED it may be touching the body, above MOVING it is passing by. */
	private static final float HAND_SETTLED = 0.25f, HAND_MOVING = 0.6f;
	/** Seconds over which a burst of hand speed is forgotten, and over which contacts ease in and out. */
	private static final float HAND_SPEED_TAU = 0.35f, CONTACT_TAU = 0.1f;
	/** Hands closer together than this (metres) are treated as touching each other (clap, hold hands). */
	private static final float CLAP_RADIUS = 0.12f;
	/** Half the arm's thickness: how far outside the head/body a hand is kept. */
	private static final float HAND_CLEARANCE = 1.5f;

	/**
	 * Copying joint angles onto Minecraft's blocky proportions loses contacts: a facepalm stops short
	 * of the big head, a clap misses, hands-on-hips float. So when a hand is near a body landmark
	 * (face, ears, chest, hips, the other hand), its target is moved to the same spot on the MC body
	 * and the arm is re-solved to reach it (two-bone IK, keeping the elbow on the same side). Hands
	 * are also pushed out of the head and body boxes so they never clip inside.
	 */
	private void retargetHands(PoseResult p, Basis torso, EnumMap<BodyPart, PartPose> parts) {
		float[] origin = mid(p, LEFT_SHOULDER, RIGHT_SHOULDER);
		float width = (float) Math.sqrt(dot(sub(p, LEFT_SHOULDER, RIGHT_SHOULDER), sub(p, LEFT_SHOULDER, RIGHT_SHOULDER)));
		if (width < 0.1f) return;
		float scale = MC_SHOULDER_WIDTH / width;

		float[] handR = handPoint(p, RIGHT_WRIST, RIGHT_INDEX, RIGHT_PINKY);
		float[] handL = handPoint(p, LEFT_WRIST, LEFT_INDEX, LEFT_PINKY);
		PartPose armR = parts.get(BodyPart.RIGHT_ARM), armL = parts.get(BodyPart.LEFT_ARM);
		float[] targetR = armR.visible() && handR != null ? handTarget(p, torso, origin, scale, handR, armR, MC_RIGHT_SHOULDER, limbs.get(BodyPart.RIGHT_ARM)) : null;
		float[] targetL = armL.visible() && handL != null ? handTarget(p, torso, origin, scale, handL, armL, MC_LEFT_SHOULDER, limbs.get(BodyPart.LEFT_ARM)) : null;

		// Hands touching each other: keep the MC hands as close as the real ones, around their midpoint.
		if (targetR != null && targetL != null) {
			float[] gap = {handL[0] - handR[0], handL[1] - handR[1], handL[2] - handR[2]};
			float d = (float) Math.sqrt(dot(gap, gap));
			float w = (float) Math.exp(-(d / CLAP_RADIUS) * (d / CLAP_RADIUS));
			if (w > 0.05f) {
				float[] g = torso.toLocal(gap);
				float[] m = {(targetR[0] + targetL[0]) / 2, (targetR[1] + targetL[1]) / 2, (targetR[2] + targetL[2]) / 2};
				for (int i = 0; i < 3; i++) {
					// At least one arm-thickness apart so the blocks touch rather than overlap.
					float half = g[i] * scale / 2;
					if (i == 0) half = Math.copySign(Math.max(Math.abs(half), HAND_CLEARANCE), half == 0 ? 1 : half);
					targetR[i] += (m[i] - half - targetR[i]) * w;
					targetL[i] += (m[i] + half - targetL[i]) * w;
				}
			}
		}
		if (DEBUG != null) DEBUG.accept(String.format(java.util.Locale.ROOT, "R fk %s tgt %s | L fk %s tgt %s",
				armR.visible() ? java.util.Arrays.toString(forwardHand(armR, MC_RIGHT_SHOULDER)) : "-", java.util.Arrays.toString(targetR),
				armL.visible() ? java.util.Arrays.toString(forwardHand(armL, MC_LEFT_SHOULDER)) : "-", java.util.Arrays.toString(targetL)));
		if (targetR != null) parts.put(BodyPart.RIGHT_ARM, reach(limbs.get(BodyPart.RIGHT_ARM), armR, MC_RIGHT_SHOULDER, targetR));
		if (targetL != null) parts.put(BodyPart.LEFT_ARM, reach(limbs.get(BodyPart.LEFT_ARM), armL, MC_LEFT_SHOULDER, targetL));
	}

	/** Middle of the hand (wrist, index and pinky knuckles) in world space, or null if unseen. */
	private float[] handPoint(PoseResult p, int wrist, int index, int pinky) {
		if (!seen[wrist]) return null;
		float[] h = {p.wx(wrist), p.wy(wrist), p.wz(wrist)};
		if (seen[index] && seen[pinky]) {
			for (int i = 0; i < 3; i++) h[i] = (h[i] + p.world()[index * 3 + i] + p.world()[pinky * 3 + i]) / 3;
		}
		return h;
	}

	/** Where the MC hand should go (torso-space pixels): the arm's own pose, pulled onto nearby contacts. */
	private float[] handTarget(PoseResult p, Basis torso, float[] origin, float scale, float[] hand, PartPose arm, float[] shoulder, Limb limb) {
		float[] target = forwardHand(arm, shoulder);

		// Body spots: human landmark (world) -> matching spot on the MC body (torso-space pixels),
		// placed just outside the MC surface (hand half-thickness) so a contact touches, not clips.
		float[][] human = new float[5][];
		float[][] mc = new float[5][];
		int n = 0;
		if (seen[NOSE]) { human[n] = point(p, NOSE); mc[n++] = new float[] {0, -3, -4 - HAND_CLEARANCE}; }
		if (seen[LEFT_EAR]) { human[n] = point(p, LEFT_EAR); mc[n++] = new float[] {4 + HAND_CLEARANCE, -4, 0}; }
		if (seen[RIGHT_EAR]) { human[n] = point(p, RIGHT_EAR); mc[n++] = new float[] {-4 - HAND_CLEARANCE, -4, 0}; }
		// Hands "on the hips" rest on the waist, a quarter of the way from hip joint to shoulder.
		if (seen[LEFT_SHOULDER] && hipWeight(p) > 0.3f) { human[n] = waist(p, LEFT_HIP, LEFT_SHOULDER); mc[n++] = new float[] {4 + HAND_CLEARANCE, 9, 0}; }
		if (seen[RIGHT_SHOULDER] && hipWeight(p) > 0.3f) { human[n] = waist(p, RIGHT_HIP, RIGHT_SHOULDER); mc[n++] = new float[] {-4 - HAND_CLEARANCE, 9, 0}; }

		float total = 0f, best = 0f;
		float[] contact = new float[3];
		for (int i = 0; i < n; i++) {
			float[] off = {hand[0] - human[i][0], hand[1] - human[i][1], hand[2] - human[i][2]};
			float w = contactWeight((float) Math.sqrt(dot(off, off)));
			if (w < 0.01f) continue;
			float[] o = torso.toLocal(off);
			// In contact, the offset shrinks (the hand lands on the spot) and depth goes first: it is
			// the least reliable axis, and an error there leaves the hand hovering in front of the face.
			float keep = 1f - 0.6f * w, keepDepth = 1f - w;
			contact[0] += (mc[i][0] + o[0] * scale * keep) * w;
			contact[1] += (mc[i][1] + o[1] * scale * keep) * w;
			contact[2] += (mc[i][2] + o[2] * scale * keepDepth) * w;
			total += w;
			best = Math.max(best, w);
		}
		// A hand passing the head in a wave isn't touching it: only snap once it has settled, and ease in.
		float[] rel = {hand[0] - origin[0], hand[1] - origin[1], hand[2] - origin[2]};
		if (limb.lastHand != null && frameDt > 0f) {
			float speed = (float) Math.hypot(rel[0] - limb.lastHand[0], rel[1] - limb.lastHand[1]) / frameDt;
			limb.handSpeed = Math.max(speed, limb.handSpeed * (float) Math.exp(-frameDt / HAND_SPEED_TAU));
		}
		limb.lastHand = rel;
		best *= 1f - clamp01((limb.handSpeed - HAND_SETTLED) / (HAND_MOVING - HAND_SETTLED));
		limb.contact += (best - limb.contact) * (frameDt <= 0f ? 1f : 1f - (float) Math.exp(-frameDt / CONTACT_TAU));
		if (total > 0f) {
			for (int k = 0; k < 3; k++) target[k] += (contact[k] / total - target[k]) * limb.contact;
		}
		pushOutOfBody(target);
		return target;
	}

	private static float[] point(PoseResult p, int i) { return new float[] {p.wx(i), p.wy(i), p.wz(i)}; }

	private static float[] waist(PoseResult p, int hip, int shoulder) {
		return new float[] {
				p.wx(hip) + (p.wx(shoulder) - p.wx(hip)) * 0.25f,
				p.wy(hip) + (p.wy(shoulder) - p.wy(hip)) * 0.25f,
				p.wz(hip) + (p.wz(shoulder) - p.wz(hip)) * 0.25f};
	}

	/** 1 when the hand is within CONTACT_FULL of a spot, fading smoothly to 0 at CONTACT_RADIUS. */
	private static float contactWeight(float d) {
		float t = clamp01((CONTACT_RADIUS - d) / (CONTACT_RADIUS - CONTACT_FULL));
		return t * t * (3 - 2 * t);
	}

	/** MC hand position for an arm pose (torso-space pixels). Forearm folds towards the cube front (-z). */
	private static float[] forwardHand(PartPose arm, float[] shoulder) {
		float[][] r = rotationZYX(arm.roll(), arm.yaw(), arm.pitch());
		float[] upper = mul(r, new float[] {0, MC_UPPER, 0});
		float[] lower = mul(r, new float[] {0, MC_LOWER * (float) Math.cos(arm.bend()), -MC_LOWER * (float) Math.sin(arm.bend())});
		return new float[] {shoulder[0] + upper[0] + lower[0], shoulder[1] + upper[1] + lower[1], shoulder[2] + upper[2] + lower[2]};
	}

	/** Keeps a hand point outside the MC head (8x8x8 above the neck) and body (8x12x4 below it). */
	private static void pushOutOfBody(float[] t) {
		pushOutOfBox(t, -4, 4, -8, 0, -4, 4);
		pushOutOfBox(t, -4, 4, 0, 12, -2, 2);
	}

	private static void pushOutOfBox(float[] t, float x0, float x1, float y0, float y1, float z0, float z1) {
		float c = HAND_CLEARANCE;
		x0 -= c; x1 += c; y0 -= c; y1 += c; z0 -= c; z1 += c;
		if (t[0] <= x0 || t[0] >= x1 || t[1] <= y0 || t[1] >= y1 || t[2] <= z0 || t[2] >= z1) return;
		// Inside: leave by the nearest face (never upwards into the head from the body, or the reverse,
		// which would look odd; only sideways or to the front/back).
		float[] dist = {t[0] - x0, x1 - t[0], t[2] - z0, z1 - t[2]};
		int best = 0;
		for (int i = 1; i < 4; i++) if (dist[i] < dist[best]) best = i;
		switch (best) {
			case 0 -> t[0] = x0;
			case 1 -> t[0] = x1;
			case 2 -> t[2] = z0;
			default -> t[2] = z1;
		}
	}

	/**
	 * Two-bone IK: the arm pose that puts the MC hand at {@code target}, bending the elbow towards
	 * the same side as the tracked pose. Returns the tracked pose unchanged if it already gets there.
	 */
	private static PartPose reach(Limb limb, PartPose arm, float[] shoulder, float[] target) {
		float[] current = forwardHand(arm, shoulder);
		float[] miss = {target[0] - current[0], target[1] - current[1], target[2] - current[2]};
		if (dot(miss, miss) < 0.25f) return arm; // within half a pixel

		float[] t = {target[0] - shoulder[0], target[1] - shoulder[1], target[2] - shoulder[2]};
		float d = (float) Math.sqrt(dot(t, t));
		d = Math.max(MC_LOWER - MC_UPPER + 0.1f, Math.min(MC_UPPER + MC_LOWER - 0.01f, d));
		float[] dir = normalize(t);
		// Keep the elbow on the same side as the tracked one: of the many elbow positions that reach
		// the target, pick the one in the plane of the tracked elbow.
		float[][] r = rotationZYX(arm.roll(), arm.yaw(), arm.pitch());
		float[] pole = perpendicular(mul(r, new float[] {0, 1, 0}), dir);
		float side = 1f; // elbow towards the pole
		if (pole == null) { // tracked upper arm points straight at the target: use the bend side instead
			pole = perpendicular(mul(r, new float[] {0, 0, -1}), dir);
			side = -1f;
		}
		if (pole == null) return arm;
		float cosB = (MC_UPPER * MC_UPPER + d * d - MC_LOWER * MC_LOWER) / (2 * MC_UPPER * d);
		float b = (float) Math.acos(clamp(cosB));
		float cb = (float) Math.cos(b), sb = side * (float) Math.sin(b);
		float[] u = normalize(new float[] {dir[0] * cb + pole[0] * sb, dir[1] * cb + pole[1] * sb, dir[2] * cb + pole[2] * sb});
		float[] elbow = {u[0] * MC_UPPER, u[1] * MC_UPPER, u[2] * MC_UPPER};
		float[] l = normalize(new float[] {dir[0] * d - elbow[0], dir[1] * d - elbow[1], dir[2] * d - elbow[2]});
		float bend = (float) Math.acos(clamp(dot(u, l)));
		return twistedArm(limb, u, l, bend);
	}

	/**
	 * Picks towards(-1) / away(+1) for the upper and lower bone by scoring all four combinations.
	 * Lower cost wins. Scores are in rough "how implausible" units.
	 */
	private static void chooseSigns(Limb limb, Basis torso, float[] upperRaw, float upperLen, float[] lowerRaw, float lowerLen) {
		float bestCost = Float.MAX_VALUE;
		int bestUpper = limb.upperSign, bestLower = limb.lowerSign;
		int[] signs = {-1, 1};
		for (int su : signs) {
			for (int sl : lowerRaw == null ? new int[] {limb.lowerSign} : signs) {
				float[] u = torso.toLocal(normalize(withDepth(upperRaw, upperLen, su)));
				float cost = 0f;

				// Anatomy: upper arms can't reach far behind the back (~40°); thighs (~30°).
				float backLimit = limb.arm ? 0.64f : 0.5f;
				cost += 4f * Math.max(0f, u[2] - backLimit);
				// Front bias: when unsure, assume in front of the body. Strong for arms (reaching behind
				// the back is rare when emoting, and a confidently wrong model depth is common).
				cost += (limb.arm ? 1.5f : 0.6f) * Math.max(0f, u[2]);
				cost += disagreement(upperRaw, upperLen, su);

				if (lowerRaw != null) {
					float[] l = torso.toLocal(normalize(withDepth(lowerRaw, lowerLen, sl)));
					if (limb.arm) {
						// Forearms rarely point backwards; the elbow folds the hand towards the front.
						cost += 2.5f * Math.max(0f, l[2] - 0.3f);
						cost += 0.5f * Math.max(0f, l[2]);
					} else {
						// Knees only fold backwards: the shin must swing behind the thigh, never in front.
						float[] c = cross(u, l);
						cost += 3f * Math.max(0f, -c[0] - 0.15f);
					}
					cost += disagreement(lowerRaw, lowerLen, sl);
				}
				// Hysteresis: switching interpretation needs a clear reason.
				if (su != limb.upperSign) cost += 0.35f;
				if (lowerRaw != null && sl != limb.lowerSign) cost += 0.35f;

				if (cost < bestCost) {
					bestCost = cost;
					bestUpper = su;
					bestLower = sl;
				}
			}
		}
		limb.upperSign = bestUpper;
		limb.lowerSign = bestLower;
	}

	/** Cost of choosing {@code sign} when the model's own depth says otherwise, scaled by its confidence. */
	private static float disagreement(float[] raw, float length, int sign) {
		if (length <= 1e-4f) return 0f;
		float modelSign = Math.signum(raw[2]);
		float confidence = Math.min(1f, Math.abs(raw[2]) / (0.6f * length));
		return modelSign != 0 && modelSign != sign ? 0.8f * confidence : 0f;
	}

	/** Keeps the on-screen (x, y) and rebuilds z from the bone length: |z| = √(L² − s²). */
	private static float[] withDepth(float[] raw, float length, int sign) {
		float screen2 = raw[0] * raw[0] + raw[1] * raw[1];
		float z = (float) Math.sqrt(Math.max(0f, length * length - screen2));
		return new float[] {raw[0], raw[1], sign * z};
	}

	/** Calibrated length averaged over both arms: people are symmetrical, elbow tracking isn't quite. */
	private float armLength(Segment left, Segment right) {
		float l = calibratedLength(left), r = calibratedLength(right);
		return l > 0f && r > 0f ? (l + r) / 2 : Math.max(l, r);
	}

	private float calibratedLength(Segment s) {
		return calibration == null ? 0f : calibration.length(s);
	}

	private static final class Limb {
		final boolean arm;
		final Segment upperSeg, lowerSeg;
		final LengthEstimate upper = new LengthEstimate();
		final LengthEstimate lower = new LengthEstimate();
		/** Last elbow bend direction (torso space), kept while the arm is straight. */
		float[] bendDir;
		/** 0..1: how much the detected elbow is believed (see trustWrist). */
		float elbowTrust = 1f;
		/** Hand relative to the forearm, the last measurement of it, and seconds since the hand was last seen. */
		final Quaternionf wrist = new Quaternionf(), wristSeen = new Quaternionf();
		float handLost;
		/** Whether the arm counts as out of the picture, and for how many seconds it has looked otherwise. */
		boolean away = true;
		float changing;
		final ArmDepth depth = new ArmDepth();
		/** This frame's close-up hand (may be null), how much the arm is thrown at the camera (0..1), and which way. */
		HandResult hand;
		final Reach reach = new Reach();
		float reaching;
		float[] straight;
		/** Last steady upper arm and forearm (torso space), 0..1 trust in a forearm that just came back,
		 *  and whether the last frame was an unconfirmed leap. */
		float[] up, fore;
		float foreTrust = 1f;
		boolean leaping;
		/** Depth is the noisiest axis: steady when still, but opens up quickly for a punch. */
		final OneEuroFilter upperDz = new OneEuroFilter(0.8f, 0.8f, 1f), lowerDz = new OneEuroFilter(0.8f, 0.8f, 1f);
		/** Recent top speed of the hand relative to the shoulders (metres/second), and where it was. */
		float handSpeed;
		float[] lastHand;
		/** 0..1: how much the hand is snapped onto the body right now (eased, so it never yanks). */
		float contact;
		/** Smoothed distance of the hand from the camera judged by its size; NaN = unknown. */
		float handDepth = Float.NaN;
		int upperSign = -1; // start "in front"
		int lowerSign = -1;

		Limb(boolean arm, Segment upperSeg, Segment lowerSeg) {
			this.arm = arm;
			this.upperSeg = upperSeg;
			this.lowerSeg = lowerSeg;
		}
	}

	/**
	 * Bone length: the calibrated value if there is one, else the larger of a slow average of the
	 * model's 3D length and a slowly decaying maximum of the on-screen length.
	 */
	private static final class LengthEstimate {
		private static final float EMA = 0.02f;
		private static final float MAX_DECAY = 0.998f;
		float avg = -1f;
		float maxScreen = 0f;

		float length(float[] raw, float calibrated) {
			float screen = (float) Math.sqrt(raw[0] * raw[0] + raw[1] * raw[1]);
			if (calibrated > 0f) return Math.max(calibrated, screen);
			float full = (float) Math.sqrt(dot(raw, raw));
			avg = avg < 0 ? full : avg + (full - avg) * EMA;
			maxScreen = Math.max(screen, maxScreen * MAX_DECAY);
			return Math.max(avg, maxScreen);
		}
	}

	// ---------------------------------------------------------------- image-space bones

	/**
	 * Bone vector from landmark a to b: the on-screen part (x, y) comes from the 2D image landmarks,
	 * which are what the camera actually observed, converted to metres; depth (z) comes from the
	 * model's 3D estimate. The model's 3D x/y tend to "explain away" a limb pointing at the camera,
	 * whereas in the image such a limb is visibly short, which is exactly what the depth rebuild needs.
	 */
	public float[] bone(PoseResult p, int a, int b) {
		if (metresPerPixel <= 0f) return sub(p, b, a);
		return new float[] {
				(p.imageX()[b] - p.imageX()[a]) * metresPerPixel,
				(p.imageY()[b] - p.imageY()[a]) * metresPerPixel,
				p.wz(b) - p.wz(a)};
	}

	private void updateScale(PoseResult p) {
		float[] ratios = new float[SCALE_BONES.length];
		int n = 0;
		for (int[] bone : SCALE_BONES) {
			if (!seen[bone[0]] || !seen[bone[1]]) continue;
			float dx = p.imageX()[bone[1]] - p.imageX()[bone[0]];
			float dy = p.imageY()[bone[1]] - p.imageY()[bone[0]];
			float image = (float) Math.sqrt(dx * dx + dy * dy);
			float[] w = sub(p, bone[1], bone[0]);
			float world = (float) Math.sqrt(w[0] * w[0] + w[1] * w[1]);
			if (image > 8f && world > 0.02f) ratios[n++] = world / image;
		}
		if (n == 0) return;
		java.util.Arrays.sort(ratios, 0, n);
		float median = ratios[n / 2];
		metresPerPixel = metresPerPixel <= 0f ? median : metresPerPixel + (median - metresPerPixel) * 0.05f;
	}

	// ---------------------------------------------------------------- head & torso

	private PartPose head(PoseResult p, Basis torso) {
		if (!seen(NOSE, LEFT_EAR, RIGHT_EAR)) {
			rawHead = PartPose.HIDDEN;
			return PartPose.HIDDEN;
		}
		float[] ears = torso.toLocal(normalize(sub(p, LEFT_EAR, RIGHT_EAR)));
		float[] earMid = mid(p, LEFT_EAR, RIGHT_EAR);
		float[] forward = torso.toLocal(normalize(new float[] {
				p.wx(NOSE) - earMid[0], p.wy(NOSE) - earMid[1], p.wz(NOSE) - earMid[2]}));
		float yaw = (float) Math.atan2(-ears[2], ears[0]);
		float roll = (float) Math.atan2(ears[1], ears[0]);
		float pitch = (float) Math.atan2(forward[1], -forward[2]);
		rawHead = new PartPose(pitch, yaw, roll, 0f, true);
		if (calibration != null) {
			pitch -= calibration.headPitch;
			yaw -= calibration.headYaw;
			roll -= calibration.headRoll;
		}
		return new PartPose(pitch, yaw, roll, 0f, true);
	}

	/**
	 * Torso rotation relative to the hips, as Minecraft angles. The body frame's axes are the
	 * columns of the rotation matrix, decomposed in Minecraft's Z-Y-X order. Limited to what a spine
	 * can do, so a tracking glitch can't fold the body in half.
	 */
	/** Hands cut off by the picture's edge look short too: a short forearm only counts this far inside it. */
	private static final float REACH_MARGIN = 0.08f;
	/** How far the chest follows a reaching arm: shoulder turned forward, and tipped forward (radians). */
	private static final float REACH_TURN = 0.3f, REACH_TIP = 0.12f;
	/** Leaning in: ignored below this (metres nearer than usual), typical shoulder width, waist-to-shoulder length,
	 *  exaggeration, and the most it tips (radians). */
	private static final float LEAN_DEAD_ZONE = 0.05f, SHOULDER_WIDTH = 0.36f, LEAN_TORSO = 0.45f, LEAN_GAIN = 1.6f, LEAN_MAX = 0.6f;
	/** Seconds to notice a lean, and over which the usual sitting distance is averaged. */
	private static final float LEAN_TAU = 0.1f, SEAT_TAU = 20f;
	/** The animation boosts torso rotation by this much at the default setting (see MocapAnimation). */
	private static final float TORSO_SHOWN = 1.4f;

	/** Usual size (pixels) of the shoulders and face, how long that was averaged, and the lean now (metres). */
	private float usualShoulders, usualFace, seatedFor, lean;

	/**
	 * Brings the chest into forward motion. A reaching arm pulls its shoulder along, and sitting closer to
	 * the camera than usual is a lean: with the hips out of view that is the only sign of one. Head and arms
	 * are measured relative to the chest, so they are turned back to keep pointing where they did.
	 */
	private void leanIn(PoseResult p, Basis torso, float hipWeight, EnumMap<BodyPart, PartPose> parts) {
		// Raised hands make the shoulders look narrower and a hand on the face confuses the face, so a lean
		// only counts as far as both agree.
		float facing = Math.max(0.5f, Math.abs(torso.x[0])); // turned shoulders look narrower too
		float shoulders = apart(p, LEFT_SHOULDER, RIGHT_SHOULDER) / facing;
		float face = apart(p, LEFT_EYE, RIGHT_EYE) + apart(p, LEFT_EYE, MOUTH_LEFT) + apart(p, RIGHT_EYE, MOUTH_RIGHT);
		if (shoulders > 20f && face > 10f) {
			seatedFor = Math.min(SEAT_TAU, seatedFor + frameDt);
			float learn = frameDt / Math.max(frameDt, seatedFor);
			if (usualFace <= 0f) learn = 1f;
			if (lean > LEAN_DEAD_ZONE) learn = Math.min(learn, frameDt / SEAT_TAU); // a lean isn't a new seat, unless it lasts
			usualShoulders += (shoulders - usualShoulders) * learn;
			usualFace += (face - usualFace) * learn;
			float closer = 1f - Math.max(usualShoulders / shoulders, usualFace / face); // share of the distance
			lean += (closer * focal * SHOULDER_WIDTH / usualShoulders - lean) * (1f - (float) Math.exp(-frameDt / LEAN_TAU));
		}
		float right = limbs.get(BodyPart.RIGHT_ARM).reaching, left = limbs.get(BodyPart.LEFT_ARM).reaching;
		float tip = Math.min(LEAN_MAX, (float) Math.asin(clamp01((lean - LEAN_DEAD_ZONE) * LEAN_GAIN / LEAN_TORSO))) * (1f - hipWeight)
				+ REACH_TIP * Math.max(left, right);
		float turn = REACH_TURN * (left - right);
		if (tip < 1e-3f && Math.abs(turn) < 1e-3f) return;

		PartPose t = parts.get(BodyPart.TORSO);
		PartPose moved = new PartPose(Math.min(TORSO_PITCH_FORWARD, t.pitch() + tip), clampRange(t.yaw() + turn, -TORSO_YAW, TORSO_YAW), t.roll(), 0f, true);
		parts.put(BodyPart.TORSO, moved);
		Quaternionf back = shown(moved).conjugate().mul(shown(t));
		for (BodyPart part : new BodyPart[] {BodyPart.HEAD, BodyPart.RIGHT_ARM, BodyPart.LEFT_ARM}) {
			PartPose a = parts.get(part);
			if (!a.visible()) continue;
			Vector3f e = new Quaternionf(back).mul(new Quaternionf().rotationZYX(a.roll(), a.yaw(), a.pitch())).getEulerAnglesZYX(new Vector3f());
			parts.put(part, new PartPose(e.x, e.y, e.z, a.bend(), true, a.wrist()));
		}
	}

	/** Distance between two landmarks in the picture (pixels). */
	private static float apart(PoseResult p, int a, int b) {
		return (float) Math.hypot(p.imageX()[a] - p.imageX()[b], p.imageY()[a] - p.imageY()[b]);
	}

	/** Torso rotation as the animation will show it. */
	private static Quaternionf shown(PartPose t) {
		return new Quaternionf().slerp(new Quaternionf().rotationZYX(t.roll(), t.yaw(), t.pitch()), TORSO_SHOWN);
	}

	private PartPose torsoPose(Basis b, boolean hipsVisible, float bodyYaw) {
		// Express the torso in the game's upright frame: undo the camera's tilt measured in calibration,
		// then the whole body's turn, so what is left is the twist above the hips.
		float[][] c = cameraCorrection();
		float[] x = b.x, y = b.y, z = b.z;
		if (c != null) {
			x = mul(c, x);
			y = mul(c, y);
			z = mul(c, z);
		}
		if (bodyYaw != 0f) {
			float[][] unturn = rotationZYX(0f, -bodyYaw, 0f);
			x = mul(unturn, x);
			y = mul(unturn, y);
			z = mul(unturn, z);
		}
		PartPose e = eulerOf(x, y, z, hipsVisible);
		return new PartPose(
				deadZone(clampRange(e.pitch(), TORSO_PITCH_BACK, TORSO_PITCH_FORWARD)),
				deadZone(clampRange(e.yaw(), -TORSO_YAW, TORSO_YAW)),
				deadZone(clampRange(e.roll(), -TORSO_ROLL, TORSO_ROLL)),
				0f, true);
	}

	/**
	 * Whole-body motion. Turning comes from the hip line when the hips are in view; otherwise from the
	 * shoulders' turn beyond what a seated twist explains. Jumping comes from hips and ankles rising
	 * on screen together (see {@link #GROUND_RISE_TAU}).
	 */
	private PoseFrame.Root root(PoseResult p, Basis torso, boolean hipsVisible, long nanos) {
		float dt = lastNanos == 0L ? 0f : Math.max(0f, Math.min(0.5f, (nanos - lastNanos) / 1e9f));
		lastNanos = nanos;
		float[][] c = cameraCorrection();
		float yaw;
		if (hipsVisible) {
			float[] hips = sub(p, LEFT_HIP, RIGHT_HIP);
			if (c != null) hips = mul(c, hips);
			yaw = (float) Math.atan2(-hips[2], hips[0]);
			yaw = Math.abs(yaw) <= BODY_YAW_DEAD_ZONE ? 0f : yaw - Math.signum(yaw) * BODY_YAW_DEAD_ZONE;
		} else {
			float[] shoulders = c == null ? torso.x : mul(c, torso.x);
			float turn = (float) Math.atan2(-shoulders[2], shoulders[0]);
			yaw = Math.signum(turn) * Math.max(0f, Math.abs(turn) - SEATED_TWIST);
		}
		return new PoseFrame.Root(clampRange(yaw, -BODY_YAW, BODY_YAW), jump(p, dt), true);
	}

	/** How far (metres) the body has jumped off its ground height, or 0. */
	private float jump(PoseResult p, float dt) {
		if (metresPerPixel <= 0f || !seen(LEFT_HIP, RIGHT_HIP, LEFT_ANKLE, RIGHT_ANKLE)) {
			ground = null;
			return 0f;
		}
		float[] y = {(p.imageY()[LEFT_HIP] + p.imageY()[RIGHT_HIP]) / 2, p.imageY()[LEFT_ANKLE], p.imageY()[RIGHT_ANKLE]};
		if (ground == null) ground = y.clone();
		float rise = Float.MAX_VALUE;
		for (int i = 0; i < y.length; i++) {
			float up = ground[i] - y[i]; // image y grows downwards
			rise = Math.min(rise, up);
			float tau = up > 0f ? GROUND_RISE_TAU : GROUND_FALL_TAU;
			ground[i] += (y[i] - ground[i]) * (1f - (float) Math.exp(-dt / tau));
		}
		float metres = rise * metresPerPixel - JUMP_DEAD_ZONE;
		return clampRange(metres, 0f, JUMP_MAX);
	}

	/** Minecraft Z-Y-X angles of the rotation whose matrix columns are x, y, z. */
	private static PartPose eulerOf(float[] x, float[] y, float[] z, boolean withPitch) {
		float yaw = (float) Math.asin(clamp(-x[2]));
		float pitch = withPitch ? (float) Math.atan2(y[2], z[2]) : 0f;
		float roll = (float) Math.atan2(x[1], x[0]);
		return new PartPose(pitch, yaw, roll, 0f, true);
	}

	/** Small leans count as upright, so standing still doesn't look slouched. */
	private static float deadZone(float a) {
		if (Math.abs(a) <= TORSO_DEAD_ZONE) return 0f;
		return a - Math.signum(a) * TORSO_DEAD_ZONE;
	}

	/**
	 * Rotation that undoes the camera's tilt/turn (inverse of the calibrated upright torso), as
	 * rows of a 3x3 matrix; null without a calibration.
	 */
	private float[][] cameraCorrection() {
		if (calibration == null) return null;
		float[][] r = rotationZYX(calibration.torsoRoll, calibration.torsoYaw, calibration.torsoPitch);
		// Inverse of a rotation = transpose.
		return new float[][] {
				{r[0][0], r[1][0], r[2][0]},
				{r[0][1], r[1][1], r[2][1]},
				{r[0][2], r[1][2], r[2][2]}};
	}

	/** Rows of Rz(roll) * Ry(yaw) * Rx(pitch). */
	private static float[][] rotationZYX(float roll, float yaw, float pitch) {
		float cz = (float) Math.cos(roll), sz = (float) Math.sin(roll);
		float cy = (float) Math.cos(yaw), sy = (float) Math.sin(yaw);
		float cx = (float) Math.cos(pitch), sx = (float) Math.sin(pitch);
		return new float[][] {
				{cz * cy, cz * sy * sx - sz * cx, cz * sy * cx + sz * sx},
				{sz * cy, sz * sy * sx + cz * cx, sz * sy * cx - cz * sx},
				{-sy, cy * sx, cy * cx}};
	}

	private static float[] mul(float[][] m, float[] v) {
		return new float[] {dot(m[0], v), dot(m[1], v), dot(m[2], v)};
	}

	private static float clampRange(float v, float lo, float hi) { return Math.max(lo, Math.min(hi, v)); }

	/** Orthonormal body frame: x → subject's left, y → down (shoulders → hips), z → behind. */
	private record Basis(float[] x, float[] y, float[] z) {
		static final Basis WORLD = new Basis(new float[] {1, 0, 0}, new float[] {0, 1, 0}, new float[] {0, 0, 1});

		float[] toWorld(float[] v) {
			return new float[] {
					x[0] * v[0] + y[0] * v[1] + z[0] * v[2],
					x[1] * v[0] + y[1] * v[1] + z[1] * v[2],
					x[2] * v[0] + y[2] * v[1] + z[2] * v[2]};
		}

		float[] toLocal(float[] v) {
			return new float[] {dot(v, x), dot(v, y), dot(v, z)};
		}
	}

	/**
	 * How much to trust the hips for the spine's lean: 1 when seen, and when out of frame still
	 * partly, as the model's guess of the hidden hips is decent (a bow with the hips at the frame
	 * edge measured 46°; sitting upright with them under the desk, 0-8°).
	 */
	private float hipWeight(PoseResult p) {
		if (seen(LEFT_HIP, RIGHT_HIP)) return 1f;
		float v = Math.max(p.visibility()[LEFT_HIP], p.visibility()[RIGHT_HIP]);
		return clamp01((v - 0.05f) / 0.3f);
	}

	private static Basis torsoBasis(PoseResult p, float hipWeight, float[][] camera) {
		float[] x = sub(p, LEFT_SHOULDER, RIGHT_SHOULDER);
		x[2] *= 0.5f; // shoulder depth is noisy too: damp it so the body frame doesn't swing around
		x = normalize(x);
		// Without hips, assume an upright spine (upright in the game, so tilted like the camera).
		float[] upright = camera == null ? new float[] {0, 1, 0} : new float[] {camera[1][0], camera[1][1], camera[1][2]};
		float[] down = upright;
		if (hipWeight > 0f) {
			float[] sh = mid(p, LEFT_SHOULDER, RIGHT_SHOULDER);
			float[] hp = mid(p, LEFT_HIP, RIGHT_HIP);
			float[] spine = normalize(new float[] {hp[0] - sh[0], hp[1] - sh[1], hp[2] - sh[2]});
			down = new float[] {
					upright[0] + (spine[0] - upright[0]) * hipWeight,
					upright[1] + (spine[1] - upright[1]) * hipWeight,
					upright[2] + (spine[2] - upright[2]) * hipWeight};
		}
		float d = dot(down, x);
		float[] y = normalize(new float[] {down[0] - d * x[0], down[1] - d * x[1], down[2] - d * x[2]});
		float[] z = cross(x, y);
		return new Basis(x, y, z);
	}

	// ---------------------------------------------------------------- math

	static float[] sub(PoseResult p, int a, int b) {
		return new float[] {p.wx(a) - p.wx(b), p.wy(a) - p.wy(b), p.wz(a) - p.wz(b)};
	}

	private static float[] mid(PoseResult p, int a, int b) {
		return new float[] {(p.wx(a) + p.wx(b)) / 2, (p.wy(a) + p.wy(b)) / 2, (p.wz(a) + p.wz(b)) / 2};
	}

	private static float dot(float[] a, float[] b) { return a[0] * b[0] + a[1] * b[1] + a[2] * b[2]; }

	private static float[] cross(float[] a, float[] b) {
		return new float[] {a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
	}

	private static float[] normalize(float[] v) {
		float len = (float) Math.sqrt(dot(v, v));
		if (len < 1e-6f) return new float[] {0, 1, 0};
		return new float[] {v[0] / len, v[1] / len, v[2] / len};
	}

	private static float clamp(float v) { return Math.max(-1f, Math.min(1f, v)); }
}

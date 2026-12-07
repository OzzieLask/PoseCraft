package com.posecraft.client.tracking;

import static com.posecraft.client.tracking.PoseResult.*;

import com.posecraft.client.tracking.Calibration.Segment;
import com.posecraft.pose.PoseFrame;
import com.posecraft.pose.PoseFrame.BodyPart;
import com.posecraft.pose.PoseFrame.PartPose;
import java.util.EnumMap;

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
 */
public final class PoseSolver {
	private static final float VIS_ON = 0.6f;
	private static final float VIS_OFF = 0.35f;

	private final boolean[] seen = new boolean[PoseResult.COUNT];
	private final EnumMap<BodyPart, Limb> limbs = new EnumMap<>(BodyPart.class);
	private Calibration calibration;
	private PartPose rawHead = PartPose.HIDDEN;
	private PartPose rawTorso = PartPose.HIDDEN;
	/** Metres per image pixel, so 2D image directions can be mixed with BlazePose's metric depth. */
	private float metresPerPixel = -1f;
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

	public void setCalibration(Calibration calibration) { this.calibration = calibration; }

	/** Head angles from the last {@link #solve} before the calibration offset (for calibrating). */
	public PartPose rawHead() { return rawHead; }

	/** Torso angles from the last {@link #solve} before camera correction, or HIDDEN (for calibrating). */
	public PartPose rawTorso() { return rawTorso; }

	public PoseFrame solve(PoseResult p, long timestampNanos) {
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
		parts.put(BodyPart.RIGHT_ARM, limb(p, torso, BodyPart.RIGHT_ARM, RIGHT_SHOULDER, RIGHT_ELBOW, RIGHT_WRIST));
		parts.put(BodyPart.LEFT_ARM, limb(p, torso, BodyPart.LEFT_ARM, LEFT_SHOULDER, LEFT_ELBOW, LEFT_WRIST));
		if (RETARGET) retargetHands(p, torso, parts);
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

	private PartPose limb(PoseResult p, Basis torso, BodyPart part, int root, int mid, int end) {
		if (!seen(root, mid)) return PartPose.HIDDEN;
		Limb limb = limbs.get(part);
		float[] upperRaw = bone(p, root, mid);
		float[] lowerRaw = seen(end) ? bone(p, mid, end) : null;

		float upperLen = limb.upper.length(upperRaw, calibratedLength(limb.upperSeg));
		float lowerLen = lowerRaw == null ? 0f : limb.lower.length(lowerRaw, calibratedLength(limb.lowerSeg));
		chooseSigns(limb, torso, upperRaw, upperLen, lowerRaw, lowerLen);

		float[] upper = normalize(withDepth(upperRaw, upperLen, limb.upperSign));
		float[] lower = lowerRaw == null ? null : normalize(withDepth(lowerRaw, lowerLen, limb.lowerSign));
		if (limb.arm && lower != null) {
			float[][] fixed = trustWrist(limb, upperRaw, upperLen, lowerRaw, lowerLen, upper, lower);
			upper = fixed[0];
			lower = fixed[1];
		}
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
	private static float[][] trustWrist(Limb limb, float[] upperRaw, float upperLen, float[] lowerRaw, float lowerLen,
			float[] upper, float[] lower) {
		float ux = upperRaw[0], uy = upperRaw[1];
		float wx = upperRaw[0] + lowerRaw[0], wy = upperRaw[1] + lowerRaw[1];
		float upScreen = (float) Math.sqrt(ux * ux + uy * uy);
		float wScreen = (float) Math.sqrt(wx * wx + wy * wy);

		float trust = clamp01((upScreen / Math.max(upperLen, 1e-4f) - ELBOW_TRUST_LOW) / (ELBOW_TRUST_HIGH - ELBOW_TRUST_LOW));
		if (upScreen > 1e-4f && wScreen > 1e-4f) {
			// An elbow on the opposite side of the shoulder from the wrist is a tracking error.
			float cos = (ux * wx + uy * wy) / (upScreen * wScreen);
			trust *= clamp01(cos / 0.3f);
		}
		limb.elbowTrust += (trust - limb.elbowTrust) * 0.3f; // smooth so the arm doesn't flicker
		float t = limb.elbowTrust;
		if (t > 0.99f) return new float[][] {upper, lower};

		// Straight arm reaching the wrist: depth from the full arm length (in front unless the
		// model is clearly sure the hand is behind the shoulder).
		float total = upperLen + lowerLen;
		float depth = (float) Math.sqrt(Math.max(0f, total * total - wScreen * wScreen));
		float modelDz = upperRaw[2] + lowerRaw[2];
		float sign = modelDz > 0.25f * total ? 1f : -1f;
		float[] straight = normalize(new float[] {wx, wy, sign * depth});
		return new float[][] {blend(straight, upper, t), blend(straight, lower, t)};
	}

	private static float[] blend(float[] a, float[] b, float t) {
		return normalize(new float[] {a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t, a[2] + (b[2] - a[2]) * t});
	}

	private static float clamp01(float v) { return Math.max(0f, Math.min(1f, v)); }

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
		float[] targetR = armR.visible() && handR != null ? handTarget(p, torso, origin, scale, handR, armR, MC_RIGHT_SHOULDER) : null;
		float[] targetL = armL.visible() && handL != null ? handTarget(p, torso, origin, scale, handL, armL, MC_LEFT_SHOULDER) : null;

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
	private float[] handTarget(PoseResult p, Basis torso, float[] origin, float scale, float[] hand, PartPose arm, float[] shoulder) {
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
		if (total > 0f) {
			for (int k = 0; k < 3; k++) target[k] += (contact[k] / total - target[k]) * best;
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

package com.posecraft.client.anim;

import com.posecraft.client.PoseCraftConfig;
import com.posecraft.pose.PoseFrame;
import com.posecraft.pose.PoseFrame.BodyPart;
import com.posecraft.pose.PoseFrame.PartPose;
import com.zigythebird.playeranimcore.animation.AnimationData;
import com.zigythebird.playeranimcore.animation.layered.IAnimation;
import com.zigythebird.playeranimcore.bones.PlayerAnimBone;
import java.util.EnumMap;
import java.util.Map;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Player Animation Library layer that poses a player's model from mocap: your own model from your
 * webcam, or another player's from the poses they share through the relay (see {@link PoseSource}).
 *
 * <p>PAL fills each bone with the vanilla pose before asking this layer, so a part we leave alone
 * keeps its normal animation. Each part has a blend weight that fades in while the webcam can see
 * it and fades out when it can't, so parts ease between mocap and vanilla instead of snapping.
 * Poses are also smoothed per render frame, which hides the gap between ~20 Hz tracking and the
 * game's frame rate.
 *
 * <p><b>Torso.</b> Minecraft's player parts aren't parented: the body, head and arms each pivot on
 * their own, and the body pivots at the neck. So turning only the body bone swung the hips and left
 * the arms floating. Here the upper body is rotated as one rigid piece around the waist: the body,
 * head and arm pivots are moved to where that rotation carries them, and the head and arm rotations
 * (which the solver measures relative to the torso) are composed on top of the torso's rotation.
 * The legs stay put, as if bending at the hips.
 *
 * <p><b>Turning and jumping.</b> PAL's "body" bone moves the whole model. Turning rotates it around
 * the waist and jumping lifts it; the player's real position and facing never change, so this is
 * purely visual and works on any server.
 */
public final class MocapAnimation implements IAnimation {
	/**
	 * Springs that follow the tracked pose: natural frequency (Hz; higher = snappier) and damping
	 * ratio (below 1 overshoots a little and settles, which gives motion some weight and life).
	 * The torso is heavier and slower than the limbs; the head is quickest.
	 */
	private static final float LIMB_HZ = 3.5f, LIMB_DAMPING = 0.6f;
	/**
	 * Arms run about one webcam frame behind, so the path between two tracked poses is known and the arm
	 * glides along it instead of chasing 20 separate steps a second. (Predicting ahead from the hand's
	 * speed was quicker but three times as harsh: it read as twitching.) A soft spring on top gives
	 * the arm weight. The delay adapts to the camera's speed, within these limits (seconds).
	 */
	private static final float ARM_HZ = 3.5f, ARM_DAMPING = 0.7f;
	/** Arms thrown out in front speed up by this much, so punches and points snap. */
	private static final float REACH_SNAP = 0.7f;
	private static final float GLIDE_MARGIN = 0.015f, GLIDE_MIN = 0.04f, GLIDE_MAX = 0.11f;
	/** Wrists move with the same weight as the arm they are on. The whole forearm shows them, so no boost. */
	private static final float WRIST_BOOST = 0f, WRIST_MAX = (float) Math.toRadians(110);
	private static final float TORSO_HZ = 2.5f, TORSO_DAMPING = 0.7f;
	private static final float HEAD_HZ = 4.0f, HEAD_DAMPING = 0.65f;
	/**
	 * Exaggeration: how much each part's rotation away from rest is amplified, so body language
	 * reads from a distance. Small leans and nods are boosted most; arms only a little, and never
	 * past straight up.
	 */
	private static final float TORSO_BOOST = 0.4f, HEAD_BOOST = 0.25f, ARM_BOOST = 0.12f;
	private static final float TORSO_MAX = (float) Math.toRadians(75), HEAD_MAX = (float) Math.toRadians(85);
	/** Time constant (seconds) for fading a part between vanilla and mocap. */
	private static final float FADE_TAU = 0.2f;
	/** Keep holding a part's last pose this long after the webcam loses it, before fading out. */
	private static final long HOLD_NANOS = 400_000_000L;
	/**
	 * Legs must stay in view this long before they join in. Sitting at a desk, hips and knees sit at
	 * the bottom edge of the frame and flicker in and out; without this the legs would twitch
	 * between the game's pose and a half-tracked one. Standing back from the camera, they join
	 * after a moment and stay.
	 */
	private static final long LEG_SETTLE_NANOS = 500_000_000L;
	/** Whole-body turn: as heavy as the torso, boosted a little, never past ~100°. */
	private static final float TURN_HZ = 2.5f, TURN_DAMPING = 0.7f, TURN_BOOST = 0.3f, TURN_MAX = 1.75f;
	/** Jumps: a quick, slightly bouncy spring so landings have some give. */
	private static final float JUMP_HZ = 6f, JUMP_DAMPING = 0.5f, JUMP_BOOST = 0.3f;
	/** Model pixels per real metre (a 1.8 m person is a 32 px tall model), and the highest jump. */
	private static final float PX_PER_METRE = 17f, JUMP_MAX_PX = 16f;

	/** Model-space pivot points (pixels, y down) of the vanilla player parts. */
	private static final Vector3f WAIST = new Vector3f(0, 12, 0);
	private static final Map<String, Vector3f> PIVOTS = Map.of(
			"torso", new Vector3f(0, 0, 0),
			"head", new Vector3f(0, 0, 0),
			"right_arm", new Vector3f(-5, 2, 0),
			"left_arm", new Vector3f(5, 2, 0));

	private static final Map<String, BodyPart> BONES = Map.of(
			"torso", BodyPart.TORSO,
			"head", BodyPart.HEAD,
			"right_arm", BodyPart.RIGHT_ARM,
			"left_arm", BodyPart.LEFT_ARM,
			"right_leg", BodyPart.RIGHT_LEG,
			"left_leg", BodyPart.LEFT_LEG);

	private final PoseSource source;
	private final EnumMap<BodyPart, Smoothed> state = new EnumMap<>(BodyPart.class);
	/** The hands' rotation relative to their forearms. */
	private final Map<BodyPart, Smoothed> wrists = new EnumMap<>(Map.of(
			BodyPart.RIGHT_ARM, new Smoothed(ARM_HZ, ARM_DAMPING, WRIST_BOOST, WRIST_MAX, false, true),
			BodyPart.LEFT_ARM, new Smoothed(ARM_HZ, ARM_DAMPING, WRIST_BOOST, WRIST_MAX, false, true)));
	private long lastNanos = System.nanoTime();
	/** This frame's upper-body rotation around the waist (identity when the torso isn't tracked). */
	private final Quaternionf torso = new Quaternionf();
	/** Whole-body turn (radians) and lift (model pixels), with their own mocap/vanilla weight. */
	private final Spring turn = new Spring(TURN_HZ, TURN_DAMPING), lift = new Spring(JUMP_HZ, JUMP_DAMPING);
	private float rootWeight;
	private long rootSeen;
	private PoseFrame.Root heldRoot;

	// Scratch objects (render thread only).
	private final Quaternionf q = new Quaternionf();
	private final Vector3f v = new Vector3f();
	private final Vector3f euler = new Vector3f();

	public MocapAnimation(PoseSource source) {
		this.source = source;
		for (BodyPart part : BodyPart.values()) {
			Smoothed sm = switch (part) {
				case TORSO -> new Smoothed(TORSO_HZ, TORSO_DAMPING, TORSO_BOOST, TORSO_MAX, false);
				case HEAD -> new Smoothed(HEAD_HZ, HEAD_DAMPING, HEAD_BOOST, HEAD_MAX, false);
				case RIGHT_ARM, LEFT_ARM -> new Smoothed(ARM_HZ, ARM_DAMPING, ARM_BOOST, (float) Math.PI, true, true);
				default -> new Smoothed(LIMB_HZ, LIMB_DAMPING, 0f, (float) Math.PI, true);
			};
			state.put(part, sm);
		}
	}

	@Override
	public boolean isActive() {
		if (source.showing()) return true;
		// Keep running briefly after mocap turns off so parts fade back to vanilla.
		for (Smoothed s : state.values()) if (s.weight > 0.01f) return true;
		return rootWeight > 0.01f;
	}

	/** Called once per rendered frame: advance smoothing towards the latest tracked pose. */
	@Override
	public void setupAnim(AnimationData data) {
		long now = System.nanoTime();
		float dt = Math.min(0.1f, (now - lastNanos) / 1e9f);
		lastNanos = now;
		float fade = 1f - (float) Math.exp(-dt / FADE_TAU);

		boolean enabled = source.showing();
		PoseFrame frame = source.latest();
		float exaggeration = source.exaggeration();
		for (Map.Entry<BodyPart, Smoothed> e : state.entrySet()) {
			PartPose target = frame.get(e.getKey());
			Smoothed s = e.getValue();
			s.exaggeration = exaggeration;
			boolean leg = e.getKey() == BodyPart.RIGHT_LEG || e.getKey() == BodyPart.LEFT_LEG;
			if (enabled && target.visible()) {
				if (s.visibleSince == 0L) s.visibleSince = now;
				if (!leg || now - s.visibleSince >= LEG_SETTLE_NANOS || s.weight > 0.5f) {
					s.lastSeen = now;
					s.held = target;
				}
			} else {
				s.visibleSince = 0L;
			}
			// Briefly hold the last seen pose through short tracking dropouts instead of fading.
			boolean drive = enabled && s.held != null && now - s.lastSeen < HOLD_NANOS;
			Smoothed wrist = wrists.get(e.getKey());
			if (drive && wrist != null) {
				PartPose hand = wristPose(s.held.wrist());
				wrist.exaggeration = exaggeration;
				if (s.weight < 0.01f) wrist.snapTo(hand);
				else {
					wrist.track(hand, frame.timestampNanos());
					wrist.follow(hand, dt, now);
				}
			}
			if (drive) {
				if (s.weight < 0.01f) s.snapTo(s.held); // first sight: start from the real pose
				else {
					if (s.glide) s.track(s.held, frame.timestampNanos());
					s.follow(s.held, dt, now);
				}
			}
			s.weight += ((drive ? 1f : 0f) - s.weight) * fade;
		}
		Smoothed t = state.get(BodyPart.TORSO);
		torso.identity().slerp(t.rotation, t.weight);

		PoseFrame.Root root = frame.root();
		if (enabled && root.visible()) {
			rootSeen = now;
			heldRoot = root;
		}
		boolean driveRoot = enabled && heldRoot != null && now - rootSeen < HOLD_NANOS;
		if (driveRoot) {
			float yaw = Math.max(-TURN_MAX, Math.min(TURN_MAX, heldRoot.yaw() * (1f + TURN_BOOST * exaggeration)));
			float up = Math.min(JUMP_MAX_PX, heldRoot.lift() * PX_PER_METRE * (1f + JUMP_BOOST * exaggeration));
			if (rootWeight < 0.01f) {
				turn.snapTo(yaw);
				lift.snapTo(up);
			} else {
				turn.follow(yaw, dt);
				lift.follow(up, dt);
			}
		}
		rootWeight += ((driveRoot ? 1f : 0f) - rootWeight) * fade;
	}

	// PlayerAnimBone.bend is deprecated in PAL, but it is exactly what Bendable Cuboids reads to bend
	// elbows/knees, so it stays the supported way to drive bending for now.
	@SuppressWarnings("removal")
	@Override
	public void get3DTransform(PlayerAnimBone bone) {
		String name = bone.getName();
		if (name.equals("body")) {
			// PAL flips this bone's yaw on the way to the model, which cancels its flipped axes: the
			// yaw goes in with the same sign as the torso's. Positions are y-up model pixels.
			if (rootWeight < 0.001f) return;
			bone.rotation.y += turn.value * rootWeight;
			bone.position.y += Math.max(0f, lift.value) * rootWeight; // a bouncy landing mustn't sink
			return;
		}
		BodyPart part = BONES.get(name);
		if (part == null) return;
		Smoothed s = state.get(part);
		Vector3f pivot = PIVOTS.get(name); // null for legs: they don't ride on the torso
		boolean carried = pivot != null && part != BodyPart.TORSO;
		if (s.weight < 0.001f && (pivot == null || state.get(BodyPart.TORSO).weight < 0.001f)) return;

		// Own rotation: blend the vanilla pose (already in the bone) towards the tracked one.
		q.rotationZYX(bone.rotation.z, bone.rotation.y, bone.rotation.x);
		if (s.weight >= 0.001f) q.slerp(s.rotation, s.weight);
		// Head and arms are measured relative to the torso, so they turn with it.
		if (carried) q.premul(torso);
		q.getEulerAnglesZYX(euler);
		bone.rotation.set(euler.x, euler.y, euler.z);

		if (pivot != null) {
			// Move the pivot to where rotating the upper body around the waist takes it.
			v.set(pivot).sub(WAIST);
			torso.transform(v);
			v.add(WAIST).sub(pivot);
			bone.position.x += v.x;
			bone.position.y -= v.y; // PAL positions are y-up; model space is y-down
			bone.position.z += v.z;
		}

		// Bendable Cuboids folds a positive bend towards the back of the cube: right for knees, but
		// elbows fold forwards, so arm bends go in negative (confirmed in-game).
		float bend = part == BodyPart.RIGHT_ARM || part == BodyPart.LEFT_ARM ? -s.bend : s.bend;
		bone.bend += (bend - bone.bend) * s.weight;
		Smoothed wrist = wrists.get(part);
		if (wrist != null) Wrists.turn(new Quaternionf().slerp(wrist.rotation, s.weight));
	}

	/** A wrist rotation as plain angles, so it can be smoothed like any other part. */
	private PartPose wristPose(PoseFrame.Wrist w) {
		float angle = (float) Math.sqrt(w.x() * w.x() + w.y() * w.y() + w.z() * w.z());
		if (angle < 1e-4f) return new PartPose(0, 0, 0, 0, true);
		q.fromAxisAngleRad(w.x() / angle, w.y() / angle, w.z() / angle, angle).getEulerAnglesZYX(euler);
		return new PartPose(euler.x, euler.y, euler.z, 0, true);
	}

	/** A damped spring on one number (whole-body turn or lift), sped up by the smoothness setting. */
	private static final class Spring {
		private final float stiffness, damping;
		float value;
		private float velocity;

		Spring(float hz, float dampingRatio) {
			float w = (float) (2 * Math.PI * hz);
			this.stiffness = w * w;
			this.damping = 2 * dampingRatio * w;
		}

		void snapTo(float target) {
			value = target;
			velocity = 0f;
		}

		void follow(float target, float dt) {
			float s = PoseCraftConfig.get().springScale();
			float k = stiffness * s * s, c = damping * s;
			int steps = Math.max(1, (int) Math.ceil(dt * s / (1f / 120f)));
			float h = dt / steps;
			for (int i = 0; i < steps; i++) {
				velocity += (k * (target - value) - c * velocity) * h;
				value += velocity * h;
			}
		}
	}

	/**
	 * Per-part smoothed pose plus a 0..1 weight for mocap vs vanilla.
	 *
	 * <p>Each part follows its target with a damped spring on the whole rotation (a quaternion:
	 * direction plus twist), not on separate angles: angle sets describing nearly the same pose can
	 * be far apart (an arm overhead flips roll by 180°), and the spring always takes the short way.
	 * The spring also smooths the 20 Hz tracking steps and adds a hint of overshoot and settle.
	 */
	private static final class Smoothed {
		private final float stiffness, damping, boost, maxAngle;
		/** Limbs: exaggeration fades out towards 180° so an arm overhead isn't pushed past it. */
		private final boolean limb;
		float bend, weight;
		/** The performer's exaggeration setting (multiplies {@link #boost}). */
		float exaggeration = 1f;
		private float bendVelocity;
		/** Minecraft order: Rz(roll) * Ry(yaw) * Rx(pitch). */
		final Quaternionf rotation = new Quaternionf();
		/** Angular velocity (rad/s, axis * speed). */
		private final Vector3f velocity = new Vector3f();
		private final Quaternionf target = new Quaternionf();
		private final Quaternionf step = new Quaternionf();
		private final Vector3f e = new Vector3f();
		long lastSeen;
		/** When the part last came into view (0 while hidden). */
		long visibleSince;
		PartPose held;
		/** Whether to glide between tracked poses (arms) or follow the newest one. */
		final boolean glide;
		/** The last few tracked poses, oldest first, and when each was captured. */
		private final PartPose[] samples = new PartPose[4];
		private final long[] times = new long[4];
		private int count;
		/** Smoothed time between webcam frames (seconds). */
		private float frameGap = 0.05f;
		private final Quaternionf next = new Quaternionf();
		private final Quaternionf between = new Quaternionf();

		Smoothed(float hz, float dampingRatio, float boost, float maxAngle, boolean limb) {
			this(hz, dampingRatio, boost, maxAngle, limb, false);
		}

		Smoothed(float hz, float dampingRatio, float boost, float maxAngle, boolean limb, boolean glide) {
			this.glide = glide;
			float w = (float) (2 * Math.PI * hz);
			this.stiffness = w * w;
			this.damping = 2 * dampingRatio * w;
			this.boost = boost;
			this.maxAngle = maxAngle;
			this.limb = limb;
		}

		void snapTo(PartPose p) {
			bend = p.bend();
			bendVelocity = 0f;
			setTarget(p);
			rotation.set(target);
			velocity.zero();
			count = 0;
		}

		/** Remembers each new tracked pose. */
		void track(PartPose p, long capturedNanos) {
			if (count > 0 && (p == samples[count - 1] || capturedNanos <= times[count - 1])) return;
			if (count > 0) {
				float gap = (capturedNanos - times[count - 1]) / 1e9f;
				if (gap < 0.2f) frameGap += (gap - frameGap) * 0.1f;
			}
			if (count == samples.length) {
				System.arraycopy(samples, 1, samples, 0, count - 1);
				System.arraycopy(times, 1, times, 0, count - 1);
				count--;
			}
			samples[count] = p;
			times[count++] = capturedNanos;
		}

		/** Sets the target to where the tracked path was a moment ago; returns the bend there. */
		private float glideTarget(long now) {
			long at = now - (long) (Math.max(GLIDE_MIN, Math.min(GLIDE_MAX, frameGap + GLIDE_MARGIN)) * 1e9f);
			int i = count - 1;
			while (i > 0 && times[i] > at) i--;
			setTarget(samples[i]);
			if (i == count - 1 || at <= times[i]) return samples[i].bend();
			float u = (float) ((double) (at - times[i]) / (times[i + 1] - times[i]));
			next.set(target);
			setTarget(samples[i + 1]);
			next.slerp(target, u, target);
			return samples[i].bend() + (samples[i + 1].bend() - samples[i].bend()) * u;
		}

		/** Rotation from one orientation to another as axis * angle, the short way round. */
		private void rotationBetween(Quaternionf from, Quaternionf to, Vector3f out) {
			to.mul(from.conjugate(between), between);
			if (between.w < 0) between.set(-between.x, -between.y, -between.z, -between.w);
			float angle = 2f * (float) Math.acos(Math.min(1f, between.w));
			float sin = (float) Math.sqrt(Math.max(0f, 1f - between.w * between.w));
			if (sin > 1e-5f) out.set(between.x, between.y, between.z).mul(angle / sin);
			else out.zero();
		}

		void follow(PartPose p, float dt, long now) {
			float targetBend;
			if (glide && count > 0) {
				targetBend = glideTarget(now);
			} else {
				setTarget(p);
				targetBend = p.bend();
			}
			// The smoothness setting scales the spring's speed: stiffness by s², damping by s, so the
			// amount of overshoot stays the same.
			float s = PoseCraftConfig.get().springScale() * (glide ? 1f + REACH_SNAP * forward(p) : 1f);
			float stiffness = this.stiffness * s * s, damping = this.damping * s;
			// Small fixed steps keep the spring stable at low frame rates.
			int steps = Math.max(1, (int) Math.ceil(dt * s / (1f / 120f)));
			float h = dt / steps;
			for (int i = 0; i < steps; i++) {
				// Rotation still to go, as axis * angle (short way round).
				rotationBetween(rotation, target, e);
				velocity.mul(1f - damping * h).fma(stiffness * h, e);
				float speed = velocity.length();
				if (speed > 1e-6f) {
					rotation.premul(step.fromAxisAngleRad(velocity.x / speed, velocity.y / speed, velocity.z / speed, speed * h));
					rotation.normalize();
				}
				bendVelocity += (stiffness * (targetBend - bend) - damping * bendVelocity) * h;
				bend += bendVelocity * h;
			}
			bend = Math.max(0f, bend); // an overshooting elbow mustn't fold backwards
		}

		/** 0..1: how straight out in front an arm pose is. */
		private float forward(PartPose p) {
			e.set(0, 0.4f + 0.6f * (float) Math.cos(p.bend()), -0.6f * (float) Math.sin(p.bend()));
			next.rotationZYX(p.roll(), p.yaw(), p.pitch()).transform(e);
			return Math.max(0f, Math.min(1f, (-e.z - 0.7f) / 0.25f));
		}

		/** Target rotation for a tracked pose, with exaggeration applied. */
		private void setTarget(PartPose p) {
			target.rotationZYX(p.roll(), p.yaw(), p.pitch());
			float boost = this.boost * exaggeration;
			if (boost <= 0f) return;
			if (target.w < 0) target.set(-target.x, -target.y, -target.z, -target.w);
			float angle = 2f * (float) Math.acos(Math.min(1f, target.w));
			float sin = (float) Math.sqrt(Math.max(0f, 1f - target.w * target.w));
			if (sin < 1e-5f) return;
			float scaled = limb
					? angle * (1f + boost * (1f - angle / (float) Math.PI))
					: Math.min(maxAngle, angle * (1f + boost));
			target.fromAxisAngleRad(target.x / sin, target.y / sin, target.z / sin, Math.max(angle, scaled));
		}
	}
}

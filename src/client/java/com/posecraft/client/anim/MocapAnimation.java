package com.posecraft.client.anim;

import com.posecraft.client.MocapState;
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
 * Player Animation Library layer that poses the local player's model from the webcam.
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
 */
public final class MocapAnimation implements IAnimation {
	/** Time constant (seconds) for following the tracked pose. Lower = snappier, higher = smoother. */
	private static final float FOLLOW_TAU = 0.06f;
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

	private final EnumMap<BodyPart, Smoothed> state = new EnumMap<>(BodyPart.class);
	private long lastNanos = System.nanoTime();
	/** This frame's upper-body rotation around the waist (identity when the torso isn't tracked). */
	private final Quaternionf torso = new Quaternionf();

	// Scratch objects (render thread only).
	private final Quaternionf q = new Quaternionf();
	private final Vector3f v = new Vector3f();
	private final Vector3f euler = new Vector3f();

	public MocapAnimation() {
		for (BodyPart part : BodyPart.values()) state.put(part, new Smoothed());
	}

	@Override
	public boolean isActive() {
		if (MocapState.isEnabled()) return true;
		// Keep running briefly after mocap turns off so parts fade back to vanilla.
		for (Smoothed s : state.values()) if (s.weight > 0.01f) return true;
		return false;
	}

	/** Called once per rendered frame: advance smoothing towards the latest tracked pose. */
	@Override
	public void setupAnim(AnimationData data) {
		long now = System.nanoTime();
		float dt = Math.min(0.1f, (now - lastNanos) / 1e9f);
		lastNanos = now;
		float follow = 1f - (float) Math.exp(-dt / FOLLOW_TAU);
		float fade = 1f - (float) Math.exp(-dt / FADE_TAU);

		boolean enabled = MocapState.isEnabled();
		PoseFrame frame = MocapState.latest();
		for (Map.Entry<BodyPart, Smoothed> e : state.entrySet()) {
			PartPose target = frame.get(e.getKey());
			Smoothed s = e.getValue();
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
			if (drive) {
				if (s.weight < 0.01f) s.snapTo(s.held); // first sight: start from the real pose
				else s.follow(s.held, follow);
			}
			s.weight += ((drive ? 1f : 0f) - s.weight) * fade;
		}
		Smoothed t = state.get(BodyPart.TORSO);
		torso.identity().slerp(t.rotation, t.weight);
	}

	// PlayerAnimBone.bend is deprecated in PAL, but it is exactly what Bendable Cuboids reads to bend
	// elbows/knees, so it stays the supported way to drive bending for now.
	@SuppressWarnings("removal")
	@Override
	public void get3DTransform(PlayerAnimBone bone) {
		String name = bone.getName();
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
	}

	/**
	 * Per-part smoothed pose plus a 0..1 weight for mocap vs vanilla.
	 *
	 * <p>Rotations are smoothed whole (a quaternion: direction plus twist), not as separate angles.
	 * Two angle sets describing nearly the same pose can be far apart (e.g. an arm raised overhead,
	 * where roll flips by 180°), and smoothing them one by one swings the part the long way round.
	 * Quaternion slerp always takes the short path.
	 */
	private static final class Smoothed {
		float bend, weight;
		/** Minecraft order: Rz(roll) * Ry(yaw) * Rx(pitch). */
		final Quaternionf rotation = new Quaternionf();
		private final Quaternionf target = new Quaternionf();
		long lastSeen;
		/** When the part last came into view (0 while hidden). */
		long visibleSince;
		PartPose held;

		void snapTo(PartPose p) {
			bend = p.bend();
			rotation.rotationZYX(p.roll(), p.yaw(), p.pitch());
		}

		void follow(PartPose p, float a) {
			bend += (p.bend() - bend) * a;
			target.rotationZYX(p.roll(), p.yaw(), p.pitch());
			rotation.slerp(target, a).normalize();
		}
	}
}

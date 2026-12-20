package com.posecraft.client.anim;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.zigythebird.bendable_cuboids.api.BendableModelPart;
import com.zigythebird.bendable_cuboids.impl.BendableCuboid;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.model.geom.ModelPart;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Shows the hand's rotation in the arm itself. A player's arm is one box that Bendable Cuboids folds at
 * the elbow. Twisting that box wrings it like a towel, and bending its last few pixels looks broken, so
 * the forearm and hand are drawn as one solid block that rolls with the hand and leans a little towards
 * where it points. The upper arm joins in the roll as the elbow straightens. The skin's own texture is
 * kept. Render thread only.
 *
 * <p>Arm parts are shared between players, so every player's animation sets or clears them afresh.
 */
public final class Wrists {
	/** Set on an arm's cuboid (see BendableCuboidMixin). Null: not turned. */
	public interface Turnable {
		void posecraft$setWrist(Quaternionf wrist);
	}

	/** Where the elbow is, measured along the arm part (pixels; the arm runs from -2 to 10). */
	private static final float ELBOW_Y = 4f;
	/** Share of the wrist's tilt that the forearm leans by: about how far it moves the line from elbow to fingers. */
	private static final float LEAN = 0.4f;
	/** Elbow bend (radians) up to which the upper arm rolls fully with the hand, and from which it doesn't at all. */
	private static final float ROLL_FULL = 0.1f, ROLL_NONE = 0.8f;
	private static final float PX = 16f;

	/** The wrist of the arm that was posed last, or null. */
	private static Quaternionf posed;

	private Wrists() {}

	static void turn(Quaternionf wrist) { posed = Math.abs(wrist.w) > 0.99999f ? null : wrist; }

	public static void forget() { posed = null; }

	/** Gives the arm (and the sleeve over it) the wrist that was just posed, or straightens it. */
	public static void applyTo(ModelPart part) {
		set(part, posed);
		for (String sleeve : new String[] {"left_sleeve", "right_sleeve"}) if (part.hasChild(sleeve)) set(part.getChild(sleeve), posed);
	}

	public static void clear(ModelPart part) { set(part, null); }

	private static void set(ModelPart part, Quaternionf wrist) {
		if (part.isEmpty()) return;
		if (((BendableModelPart) (Object) part).bc$getCuboid(0) instanceof Turnable t) t.posecraft$setWrist(wrist);
	}

	/** Moves a held item with the forearm. {@code stack} is in the forearm's space. */
	public static void turnItem(PoseStack stack, boolean left) {
		if (posed == null) return;
		float x = (left ? 1f : -1f) / PX, y = ELBOW_Y / PX;
		stack.translate(x, y, 0f);
		stack.mulPose(new Matrix4f().rotation(lean(posed).rotateY(roll(posed))));
		stack.translate(-x, -y, 0f);
	}

	/** The hand's turn around the forearm (radians, -pi to pi). */
	private static float roll(Quaternionf wrist) {
		float roll = 2f * (float) Math.atan2(wrist.y, wrist.w);
		if (roll > Math.PI) roll -= (float) (2 * Math.PI);
		if (roll < -Math.PI) roll += (float) (2 * Math.PI);
		return roll;
	}

	private static Quaternionf lean(Quaternionf wrist) {
		return new Quaternionf().slerp(new Quaternionf(wrist).rotateY(-roll(wrist)), LEAN);
	}

	/** One corner of a face: position (pixels, arm space) and texture position. */
	private record Corner(float x, float y, float z, float u, float v) {
		Corner towards(Corner o, float t) {
			return new Corner(x + (o.x - x) * t, y + (o.y - y) * t, z + (o.z - z) * t, u + (o.u - u) * t, v + (o.v - v) * t);
		}
	}

	/** Where to draw to. */
	private record Target(PoseStack.Pose pose, VertexConsumer out, int light, int overlay, int color) {}

	/** Draws an arm as two blocks that meet at the elbow, with the lower one turned by {@code wrist}. */
	public static void draw(BendableCuboid cube, Quaternionf wrist, PoseStack.Pose pose, VertexConsumer out, int light, int overlay, int color) {
		Target target = new Target(pose, out, light, overlay, color);
		float bend = Math.abs(cube.getBend()), half = Math.abs(cube.maxZ - cube.minZ) / 2;
		// Far enough past the elbow for the outer edges of the two blocks to meet, up to a right angle.
		float reach = Math.max(0.1f, half * Math.min(1f, (float) Math.tan(Math.min(bend, 1.6f) / 2)));
		float bent = Math.max(0f, Math.min(1f, (bend - ROLL_FULL) / (ROLL_NONE - ROLL_FULL)));
		bent = bent * bent * (3f - 2f * bent);
		float roll = roll(wrist), upperRoll = roll * (1f - bent), apart = roll - upperRoll;
		// The forearm stays a whole box and the upper arm ends inside it. Turned against each other, the
		// upper arm's corners would stick out of the far side, so then it stops at the elbow. The same goes
		// for an elbow folded past a right angle.
		float square = (1f - Math.abs((float) Math.sin(2 * apart))) * Math.max(0f, Math.min(1f, (1.9f - bend) / 0.3f));

		float cx = (cube.minX + cube.maxX) / 2, cz = (cube.minZ + cube.maxZ) / 2;
		Matrix4f upper = new Matrix4f().translate(cx, ELBOW_Y, cz).rotateY(upperRoll).translate(-cx, -ELBOW_Y, -cz);
		Matrix4f lower = new Matrix4f().translate(cube.getBendX(), cube.getBendY(), cube.getBendZ()).rotateX(cube.getBend())
				.translate(-cube.getBendX(), -cube.getBendY(), -cube.getBendZ())
				.translate(cx, ELBOW_Y, cz).rotate(lean(wrist)).rotateY(roll).translate(-cx, -ELBOW_Y, -cz);

		float start = ELBOW_Y - reach, end = ELBOW_Y + reach * square;
		for (ModelPart.Polygon p : cube.polygons) {
			List<Corner> face = new ArrayList<>(6);
			for (ModelPart.Vertex c : p.vertices()) face.add(new Corner(c.x(), c.y(), c.z(), c.u(), c.v()));
			Vector3f normal = new Vector3f(p.normal());
			List<Corner> above = clip(face, end, -1f), below = clip(face, start, 1f);
			emit(above, normal, upper, target);
			emit(below, normal, lower, target);
			if (Math.abs(normal.y) < 0.5f) {
				closeEnd(above, normal, cx, end, cz, 1f, upper, target);
				closeEnd(below, normal, cx, start, cz, -1f, lower, target);
			}
		}
	}

	/** One side's share of the flat end of a block at the elbow, in the colours of the skin next to it. */
	private static void closeEnd(List<Corner> side, Vector3f outward, float cx, float y, float cz, float faces, Matrix4f place, Target target) {
		Corner a = null, b = null;
		for (Corner c : side) {
			if (Math.abs(c.y - y) > 1e-3f) continue;
			if (a == null) a = c;
			else b = c;
		}
		if (b == null) return;
		Corner middle = new Corner(cx, y, cz, (a.u + b.u) / 2, (a.v + b.v) / 2);
		// Wind it the same way round as the model's own faces.
		Vector3f n = new Vector3f(b.x - a.x, 0, b.z - a.z).cross(cx - a.x, 0, cz - a.z);
		Corner s0 = side.get(0), s1 = side.get(1), s2 = side.get(2);
		float winding = new Vector3f(s1.x - s0.x, s1.y - s0.y, s1.z - s0.z).cross(s2.x - s0.x, s2.y - s0.y, s2.z - s0.z).dot(outward);
		emit(n.y * winding * faces > 0 ? List.of(a, b, middle) : List.of(b, a, middle), new Vector3f(0, faces, 0), place, target);
	}

	/** The part of a face on one side of a line across the arm. */
	private static List<Corner> clip(List<Corner> face, float line, float sign) {
		List<Corner> kept = new ArrayList<>(6);
		for (int i = 0; i < face.size(); i++) {
			Corner a = face.get(i), b = face.get((i + 1) % face.size());
			float da = (a.y - line) * sign, db = (b.y - line) * sign;
			if (da >= 0) kept.add(a);
			if ((da > 1e-4f && db < -1e-4f) || (da < -1e-4f && db > 1e-4f)) kept.add(a.towards(b, da / (da - db)));
		}
		return kept;
	}

	private static void emit(List<Corner> face, Vector3f normal, Matrix4f place, Target t) {
		if (face.size() < 3) return;
		Vector3f n = t.pose.transformNormal(place.transformDirection(new Vector3f(normal)), new Vector3f());
		Vector3f p = new Vector3f();
		// Faces are drawn four corners at a time; a triangle repeats its last corner.
		for (int i = 1; i + 1 < face.size(); i += 2) {
			for (int k : new int[] {0, i, i + 1, Math.min(i + 2, face.size() - 1)}) {
				Corner c = face.get(k);
				t.pose.pose().transformPosition(place.transformPosition(p.set(c.x, c.y, c.z)).div(PX));
				t.out.addVertex(p.x, p.y, p.z, t.color, c.u, c.v, t.overlay, t.light, n.x, n.y, n.z);
			}
		}
	}
}

package com.vbuser.genshin.tool.movement;

/**
 * Constants and pure math for the RPG third-person camera.
 *
 * <p>The mod uses a new third-person id ({@value #VIEW_ID}). Vanilla only
 * special-cases ids 0, 1 and 2 in {@code EntityRenderer#orientCamera}, so an id
 * of 3 is already rendered as the normal rear third-person camera, while the
 * first-person, rear and front views keep their vanilla behaviour. F5 is
 * extended to cycle 0 -&gt; 1 -&gt; 2 -&gt; 3 -&gt; 0 by
 * {@code MixinMinecraftRpgView}.</p>
 *
 * <p>The camera keeps using the player's {@code rotationYaw}; that is what
 * makes mouse movement change the movement direction as well. For a player
 * pressing only W, vanilla stores {@code moveForward = 0.98} and
 * {@code moveStrafing = 0}, so the camera always looks along the "W vector".
 * The only thing that has to be decoupled is the rendered body yaw: pressing
 * S must turn the rendered body towards the camera (180 degrees), pressing A
 * must turn it 90 degrees to the left, and so on.</p>
 *
 * <p>Camera collision is RPG-view specific too, see {@link RpgViewCamera}: the
 * camera ignores every block the player can walk through (grass, flowers,
 * leaves, ...), so foliage no longer pushes it onto the player's back. Solid
 * blocks still shorten the distance.</p>
 *
 * <p>Leaves on (or close to) the line between the camera and the player are
 * rendered much more transparently in this view only, see
 * {@link RpgViewFoliage}. Every leaf outside that area, and every other view,
 * keeps the vanilla rendering and its vanilla graphics setting.</p>
 */
public final class RpgView {

    /** Third-person view id owned by this mod. Vanilla ids 0..2 are untouched. */
    public static final int VIEW_ID = 3;

    /**
     * Fraction of the remaining angle the body turns per tick while changing
     * to a new movement direction. This is the transition speed of the
     * reference implementation ({@code FakePlayer.setRenderer}), which feels
     * like a short but clearly visible swing (~5 ticks) instead of a snap.
     */
    public static final float TRANSITION_STEP = 0.4F;

    private RpgView() {
    }

    /**
     * Moves {@code current} towards {@code target} by {@code step} of the
     * shortest remaining arc, so 350 -> 10 goes 20 degrees forward instead of
     * 340 degrees backwards.
     */
    public static float approachAngle(float current, float target, float step) {
        return wrapDegrees(current + wrapDegrees(target - current) * step);
    }

    /** Shortest-arc interpolation, used for the per-frame render value. */
    public static float interpolateAngle(float previous, float current, float partialTicks) {
        return wrapDegrees(previous + wrapDegrees(current - previous) * partialTicks);
    }

    /**
     * @return whether the player currently supplies a movement direction
     */
    public static boolean hasMovementInput(float moveForward, float moveStrafing) {
        return moveForward != 0.0F || moveStrafing != 0.0F;
    }

    /**
     * Body yaw that corresponds to the current camera yaw and movement input.
     *
     * <p>Vanilla world movement for an input {@code (strafe, forward)} is
     * {@code cameraYaw - atan2(strafe, forward)} (yaw grows clockwise in
     * Minecraft, and positive {@code moveStrafing} means "left"). Applying the
     * same offset to the rendered body makes the model face exactly where it
     * walks: W -&gt; same as the camera, S -&gt; faces the camera, A/D -&gt;
     * 90 degrees to the side, diagonals -&gt; 45 degrees, etc.</p>
     *
     * <p>For the idle case the caller must keep the last value instead of
     * calling this method: that is what makes the entity stay frozen while the
     * mouse only rotates the camera.</p>
     */
    public static float computeBodyYaw(float cameraYaw, float moveForward, float moveStrafing) {
        double inputAngle = Math.toDegrees(Math.atan2(moveStrafing, moveForward));
        return wrapDegrees(cameraYaw - (float) inputAngle);
    }

    /** Small, dependency-free version of {@code MathHelper#wrapDegrees}. */
    public static float wrapDegrees(float value) {
        float wrapped = value % 360.0F;

        if (wrapped >= 180.0F) {
            wrapped -= 360.0F;
        }

        if (wrapped < -180.0F) {
            wrapped += 360.0F;
        }

        return wrapped;
    }
}

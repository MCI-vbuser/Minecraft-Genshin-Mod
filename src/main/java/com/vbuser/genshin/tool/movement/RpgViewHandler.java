package com.vbuser.genshin.tool.movement;

import com.vbuser.genshin.tool.forcesprint.KeyInputHandler;
import com.vbuser.genshin.tool.network.NetworkManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.entity.Entity;
import net.minecraft.entity.SharedMonsterAttributes;
import net.minecraft.init.MobEffects;
import net.minecraftforge.client.event.EntityViewRenderEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * Client-side driver for {@link RpgView}.
 *
 * <p>Two things happen here:</p>
 * <ul>
 *   <li>The rendered body yaw is decoupled from the camera yaw. While there is
 *       movement input it follows the movement vector; without input it is
 *       frozen. The camera itself keeps using {@code player.rotationYaw}, so
 *       mouse movement never snaps.</li>
 *   <li>Sprint is allowed in every direction. Vanilla only lets
 *       {@code moveForward >= 0.8} keep the sprint state, which is why
 *       strafing/backpedalling would otherwise fall back to walk speed.</li>
 * </ul>
 *
 * <p>The transition between the frozen idle angle and the movement angle is
 * smoothed over several ticks with {@link RpgView#TRANSITION_STEP}, the same
 * speed as the reference implementation. Only the angle <em>relative to the
 * camera</em> is smoothed: the camera yaw itself is applied every frame, so
 * turning the mouse during the swing does not lag and the body/camera angle
 * stays exact once the transition is over.</p>
 *
 * <p>Everything is client-side on purpose: {@code EntityPlayerSP.moveForward}
 * and {@code EntityPlayerSP.moveStrafing} are only valid on the client; the
 * server sees the default values. The resulting body yaw is synced to the
 * server by {@link PacketBodyYaw} so other players see it too.</p>
 */
@SideOnly(Side.CLIENT)
public final class RpgViewHandler {

    /** Body yaw in world space. Kept while idle so the body stays frozen. */
    private static float bodyYaw;

    /** {@code bodyYaw - cameraYaw} while moving; only this offset is smoothed. */
    private static float bodyOffset;

    /** Offset at the start of the current tick, for per-frame interpolation. */
    private static float prevBodyOffset;

    /** Whether the current tick has movement input. */
    private static boolean moving;

    /** Whether the previous tick had movement input. */
    private static boolean wasMoving;

    private static boolean active;

    /** Player instance the state above belongs to. */
    private static EntityPlayerSP trackedPlayer;

    /** Last body yaw sent to the server, {@code NaN} when nothing was sent. */
    private static float lastSentYaw = Float.NaN;

    /** Ticks since the last sync packet, used for the idle keep-alive. */
    private static int sendTimer;

    /** Whether the server currently knows this player as active. */
    private static boolean sentActive;

    /**
     * Advances the body-yaw state at the end of every tick. Rendering itself is
     * done in {@link #onCameraSetup}, which runs once per frame after the mouse
     * has updated {@code rotationYaw}.
     */
    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }

        Minecraft mc = Minecraft.getMinecraft();
        EntityPlayerSP player = mc.player;

        if (!isRpgView(player)) {
            deactivate();
            return;
        }

        if (!active || trackedPlayer != player) {
            active = true;
            trackedPlayer = player;
            // Entering the mode freezes whatever the body was showing.
            bodyYaw = player.renderYawOffset;
            bodyOffset = 0.0F;
            prevBodyOffset = 0.0F;
            moving = false;
            wasMoving = false;
        }

        boolean nowMoving = RpgView.hasMovementInput(player.moveForward, player.moveStrafing);

        if (nowMoving) {
            if (!wasMoving) {
                // Start the swing from the currently frozen world-space angle.
                bodyOffset = RpgView.wrapDegrees(bodyYaw - player.rotationYaw);
            }
            prevBodyOffset = bodyOffset;
            float target = RpgView.wrapDegrees(
                    RpgView.computeBodyYaw(player.rotationYaw, player.moveForward, player.moveStrafing)
                            - player.rotationYaw);
            bodyOffset = RpgView.approachAngle(bodyOffset, target, RpgView.TRANSITION_STEP);
            bodyYaw = RpgView.wrapDegrees(player.rotationYaw + bodyOffset);
        } else {
            if (wasMoving) {
                // Freeze at the angle that was on screen when movement stopped.
                bodyYaw = RpgView.wrapDegrees(player.rotationYaw + bodyOffset);
            }
            prevBodyOffset = bodyOffset;
        }

        moving = nowMoving;
        wasMoving = nowMoving;

        syncToServer();
    }

    /**
     * Applies the body yaw right before the world entities are rendered.
     *
     * <p>{@code EntityViewRenderEvent.CameraSetup} is used rather than a tick
     * event because Minecraft updates {@code rotationYaw} from the mouse in
     * {@code EntityRenderer#updateCameraAndRender}, i.e. after the tick and
     * once per frame. Doing this per frame keeps the body/camera angle exact
     * while the mouse is being moved.</p>
     *
     * <p>All four interpolation fields are pinned to the value computed for
     * this frame, so vanilla's {@code RenderLivingBase#interpolateRotation}
     * adds no extra lag on top of the {@link RpgView#TRANSITION_STEP}
     * smoothing.</p>
     */
    @SubscribeEvent
    public void onCameraSetup(EntityViewRenderEvent.CameraSetup event) {
        Minecraft mc = Minecraft.getMinecraft();
        EntityPlayerSP player = mc.player;
        Entity viewEntity = event.getEntity();

        if (!isRpgView(player) || viewEntity != player || !active || trackedPlayer != player) {
            return;
        }

        float yaw;
        if (moving) {
            float partial = (float) event.getRenderPartialTicks();
            yaw = player.rotationYaw
                    + RpgView.interpolateAngle(prevBodyOffset, bodyOffset, partial);
        } else {
            yaw = bodyYaw;
        }

        yaw = RpgView.wrapDegrees(yaw);

        // The head follows the body: pressing S must make the whole player face
        // the camera, not just the torso.
        player.renderYawOffset = yaw;
        player.prevRenderYawOffset = yaw;
        player.rotationYawHead = yaw;
        player.prevRotationYawHead = yaw;
    }

    /**
     * Called from the {@code EntityLivingBase#travel} mixin, right before the
     * actual movement is integrated. At this point {@code EntityPlayerSP} has
     * already reset sprint for non-forward input, so this is the last chance to
     * keep the sprint speed boost for strafing/backpedalling.
     */
    public static void beforePlayerTravel(EntityPlayerSP player) {
        Minecraft mc = Minecraft.getMinecraft();

        if (mc.player != player || mc.gameSettings.thirdPersonView != RpgView.VIEW_ID) {
            return;
        }

        if (!RpgView.hasMovementInput(player.moveForward, player.moveStrafing)) {
            return;
        }

        if (player.isRiding() || player.capabilities.isFlying || player.isElytraFlying()) {
            return;
        }

        if (player.isInWater() || player.isInLava() || player.isOnLadder()) {
            return;
        }

        if (player.collidedHorizontally) {
            // Same rule as vanilla: colliding with a wall stops sprinting.
            return;
        }

        if (player.isSneaking() || player.isHandActive() || player.isPotionActive(MobEffects.BLINDNESS)) {
            return;
        }

        boolean canSprint = player.getFoodStats().getFoodLevel() > 6 || player.capabilities.allowFlying;

        if (!canSprint) {
            return;
        }

        // KeyInputHandler is the existing "force sprint" toggle of the mod. If
        // it is enabled every movement direction uses sprint speed; otherwise
        // the normal sprint key is required.
        boolean sprintRequested = player.isSprinting()
                || mc.gameSettings.keyBindSprint.isKeyDown()
                || KeyInputHandler.isEnabled();

        if (!sprintRequested) {
            return;
        }

        if (!player.isSprinting()) {
            player.setSprinting(true);
            // EntityPlayer#onLivingUpdate refreshes this only after travel(),
            // i.e. one tick later. Refresh it now so the very first sprinting
            // tick already moves at sprint speed instead of walk speed.
            player.setAIMoveSpeed((float) player.getEntityAttribute(SharedMonsterAttributes.MOVEMENT_SPEED).getAttributeValue());
        }
    }

    private static boolean isRpgView(EntityPlayerSP player) {
        Minecraft mc = Minecraft.getMinecraft();
        return player != null
                && mc.gameSettings.thirdPersonView == RpgView.VIEW_ID
                && !player.isRiding()
                && !player.isPlayerSleeping()
                && !player.isElytraFlying();
    }

    /**
     * Pushes the rendered body yaw to the server while it is changing, plus a
     * slow keep-alive so a player who starts tracking us later converges
     * instead of keeping the vanilla angle until we move again.
     */
    private static void syncToServer() {
        if (!NetworkManager.isInitialized()) {
            return;
        }

        sendTimer++;
        boolean changed = Float.isNaN(lastSentYaw)
                || Math.abs(RpgView.wrapDegrees(bodyYaw - lastSentYaw)) >= 0.5F;

        if (!sentActive || changed || sendTimer >= 20) {
            sentActive = true;
            lastSentYaw = bodyYaw;
            sendTimer = 0;
            NetworkManager.sendToServer(new PacketBodyYaw(true, trackedPlayer.getUniqueID(), bodyYaw));
        }
    }

    private static void deactivate() {
        if (sentActive && trackedPlayer != null && NetworkManager.isInitialized()) {
            NetworkManager.sendToServer(new PacketBodyYaw(false, trackedPlayer.getUniqueID(), 0.0F));
        }

        active = false;
        trackedPlayer = null;
        moving = false;
        wasMoving = false;
        lastSentYaw = Float.NaN;
        sendTimer = 0;
        sentActive = false;
    }
}

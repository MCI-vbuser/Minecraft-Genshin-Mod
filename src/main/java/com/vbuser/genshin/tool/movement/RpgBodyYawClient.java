package com.vbuser.genshin.tool.movement;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraftforge.client.event.RenderPlayerEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.common.network.FMLNetworkEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Client half of the body-yaw sync: stores the last two yaw samples of every
 * remote player and applies them right before that player is rendered.
 *
 * <p>It has to be applied in {@link RenderPlayerEvent.Pre} rather than in a
 * tick: {@code EntityLivingBase.updateDistance} rewrites {@code
 * renderYawOffset} from {@code rotationYaw} on every tick, so a tick-time
 * assignment would be gone by the time the model is drawn. Overriding all four
 * interpolation fields at render time also makes the result independent of the
 * vanilla head-look stream, which keeps writing {@code rotationYawHead}.</p>
 */
@SideOnly(Side.CLIENT)
public final class RpgBodyYawClient {

    /** Latest received yaw per player. */
    private static final Map<UUID, Float> CURRENT = new HashMap<>();

    /** Value before {@link #CURRENT}, used to interpolate between updates. */
    private static final Map<UUID, Float> PREVIOUS = new HashMap<>();

    /** Players that received a packet since the last tick ended. */
    private static final Set<UUID> UPDATED = new HashSet<>();

    public static void onMessage(PacketBodyYaw message) {
        UUID id = message.getPlayerId();
        if (id == null) {
            return;
        }

        if (!message.isActive()) {
            boolean known = CURRENT.remove(id) != null;
            PREVIOUS.remove(id);
            UPDATED.remove(id);
            if (known) {
                restoreVanillaHead(id);
            }
            return;
        }

        float yaw = RpgView.wrapDegrees(message.getYaw());
        Float previous = CURRENT.put(id, yaw);
        PREVIOUS.put(id, previous == null ? yaw : previous);
        UPDATED.add(id);
    }

    /**
     * A player that did not send a new yaw this tick must not keep oscillating
     * between the last two samples: collapse the interpolation pair so the
     * rendered angle stays at the newest value until the next packet arrives.
     */
    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }

        if (!CURRENT.isEmpty()) {
            for (UUID id : CURRENT.keySet()) {
                if (!UPDATED.contains(id)) {
                    PREVIOUS.put(id, CURRENT.get(id));
                }
            }
        }
        UPDATED.clear();
    }

    @SubscribeEvent
    public void onRenderPlayer(RenderPlayerEvent.Pre event) {
        EntityPlayer player = event.getEntityPlayer();
        Minecraft mc = Minecraft.getMinecraft();
        if (player == null || player == mc.player) {
            return;
        }

        Float current = CURRENT.get(player.getUniqueID());
        if (current == null) {
            return;
        }

        Float previous = PREVIOUS.get(player.getUniqueID());
        if (previous == null) {
            previous = current;
        }

        float yaw = RpgView.interpolateAngle(previous, current, event.getPartialRenderTick());

        // prev == current so vanilla's own interpolation adds nothing on top.
        player.renderYawOffset = yaw;
        player.prevRenderYawOffset = yaw;
        player.rotationYawHead = yaw;
        player.prevRotationYawHead = yaw;
    }

    @SubscribeEvent
    public void onDisconnect(FMLNetworkEvent.ClientDisconnectionFromServerEvent event) {
        CURRENT.clear();
        PREVIOUS.clear();
        UPDATED.clear();
    }

    /**
     * Drops our render-time override so the remote player falls back to the
     * vanilla body/head relationship immediately, instead of keeping the last
     * body angle until the next head-look packet arrives.
     */
    private static void restoreVanillaHead(UUID id) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.world == null) {
            return;
        }

        EntityPlayer player = mc.world.getPlayerEntityByUUID(id);
        if (player == null) {
            return;
        }

        player.rotationYawHead = player.rotationYaw;
        player.prevRotationYawHead = player.prevRotationYaw;
    }

    public RpgBodyYawClient() {
    }
}

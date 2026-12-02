package com.vbuser.genshin.tool.movement;

import com.vbuser.genshin.tool.network.NetworkManager;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.world.WorldServer;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.PlayerEvent;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Server half of the body-yaw sync.
 *
 * <p>The client is the only side that knows {@code moveForward}/{@code
 * moveStrafing}, so it computes the rendered body yaw and sends it here. The
 * server keeps the latest value so server-side logic can query it via
 * {@link #getBodyYaw(EntityPlayer)}, and relays it to every player that can
 * currently see the sender. No per-tick state is invented on the server: the
 * value is whatever the owning client reported.</p>
 */
public final class RpgBodyYawServer {

    /** Latest body yaw per player, only present while that player is in RPG view. */
    private static final Map<UUID, Float> BODY_YAWS = new ConcurrentHashMap<>();

    public RpgBodyYawServer() {
    }

    /**
     * Server-side body yaw of a player, or the vanilla yaw when that player is
     * not currently using the RPG view.
     */
    public static float getBodyYaw(EntityPlayer player) {
        Float yaw = BODY_YAWS.get(player.getUniqueID());
        return yaw == null ? player.rotationYaw : yaw;
    }

    public static void onMessage(MessageContext ctx, PacketBodyYaw message) {
        EntityPlayerMP sender = ctx.getServerHandler().player;
        if (sender == null) {
            return;
        }

        WorldServer world = sender.getServerWorld();
        if (world == null) {
            return;
        }

        if (!message.isActive()) {
            BODY_YAWS.remove(sender.getUniqueID());
            PacketBodyYaw reset = new PacketBodyYaw(false, sender.getUniqueID(), 0.0F);
            for (EntityPlayer tracking : world.getEntityTracker().getTrackingPlayers(sender)) {
                if (tracking != sender && tracking instanceof EntityPlayerMP) {
                    NetworkManager.sendToPlayer(reset, (EntityPlayerMP) tracking);
                }
            }
            return;
        }

        float yaw = message.getYaw();
        if (!Float.isFinite(yaw)) {
            return;
        }
        yaw = RpgView.wrapDegrees(yaw);
        BODY_YAWS.put(sender.getUniqueID(), yaw);

        for (EntityPlayer tracking : world.getEntityTracker().getTrackingPlayers(sender)) {
            if (tracking != sender && tracking instanceof EntityPlayerMP) {
                NetworkManager.sendToPlayer(
                        new PacketBodyYaw(true, sender.getUniqueID(), yaw),
                        (EntityPlayerMP) tracking);
            }
        }
    }

    /**
     * A player who starts tracking someone later has no data yet; replay every
     * stored value when a player joins so the bodies are correct immediately.
     */
    @SubscribeEvent
    public void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.player instanceof EntityPlayerMP) || !(event.player.world instanceof WorldServer)) {
            return;
        }

        EntityPlayerMP newcomer = (EntityPlayerMP) event.player;

        for (Map.Entry<UUID, Float> entry : BODY_YAWS.entrySet()) {
            EntityPlayerMP source = newcomer.getServer().getPlayerList().getPlayerByUUID(entry.getKey());
            if (source == null || source == newcomer || source.world != newcomer.world) {
                continue;
            }
            NetworkManager.sendToPlayer(
                    new PacketBodyYaw(true, entry.getKey(), entry.getValue()),
                    newcomer);
        }
    }

    @SubscribeEvent
    public void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        BODY_YAWS.remove(event.player.getUniqueID());
    }
}

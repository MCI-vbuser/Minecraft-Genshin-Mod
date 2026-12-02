package com.vbuser.genshin.tool.movement;

import com.vbuser.genshin.tool.network.ModPacket;
import io.netty.buffer.ByteBuf;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

import java.util.UUID;

/**
 * Carries the rendered body yaw of one player.
 *
 * <p>Client -&gt; server: "my body is currently at this yaw". The server never
 * trusts the UUID of that direction and always uses the connection's player.
 * Server -&gt; client: the relayed state of some other player, keyed by UUID so
 * it survives entity recreation.</p>
 *
 * <p>The packet is deliberately tiny: it is sent once per tick while the body
 * is actually turning, which is the same order of magnitude as the vanilla
 * position/head-look stream.</p>
 */
public class PacketBodyYaw extends ModPacket {

    private UUID playerId;
    private boolean active;
    private float yaw;

    @SuppressWarnings("unused")
    public PacketBodyYaw() {
    }

    public PacketBodyYaw(boolean active, UUID playerId, float yaw) {
        this.active = active;
        this.playerId = playerId;
        this.yaw = yaw;
    }

    public UUID getPlayerId() {
        return playerId;
    }

    public boolean isActive() {
        return active;
    }

    public float getYaw() {
        return yaw;
    }

    @Override
    public void encode(ByteBuf buf) {
        buf.writeBoolean(active);
        buf.writeLong(playerId == null ? 0L : playerId.getMostSignificantBits());
        buf.writeLong(playerId == null ? 0L : playerId.getLeastSignificantBits());
        buf.writeFloat(yaw);
    }

    @Override
    public void decode(ByteBuf buf) {
        active = buf.readBoolean();
        long most = buf.readLong();
        long least = buf.readLong();
        playerId = new UUID(most, least);
        yaw = buf.readFloat();
    }

    @Override
    public void handle(MessageContext ctx) {
        if (ctx.side.isServer()) {
            RpgBodyYawServer.onMessage(ctx, this);
        } else {
            RpgBodyYawClient.onMessage(this);
        }
    }
}

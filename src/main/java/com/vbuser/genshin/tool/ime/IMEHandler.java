package com.vbuser.genshin.tool.ime;

import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * Client-side glue: keeps the input method out of the way while the player controls the
 * character, and gives it back as soon as a screen (chat, sign, search, ...) is open.
 */
@SideOnly(Side.CLIENT)
public final class IMEHandler {

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }

        Minecraft mc = Minecraft.getMinecraft();
        if (mc.player != null && mc.currentScreen == null) {
            ImeController.suppress();
        } else {
            ImeController.restore();
        }
    }
}

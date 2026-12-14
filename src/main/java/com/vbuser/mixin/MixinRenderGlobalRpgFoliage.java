package com.vbuser.mixin;

import com.vbuser.genshin.tool.movement.RpgViewFoliage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Drives {@link RpgViewFoliage} once per frame.
 *
 * <p>{@code RenderGlobal#setupTerrain} runs after the camera has been placed
 * and {@code ActiveRenderInfo} has recorded its final position, but before
 * vanilla collects this frame's dirty chunk sections and starts rebuilding
 * them. That makes it the right place to recompute the faded leaves and mark
 * the chunks that gained or lost one.</p>
 */
@Mixin(RenderGlobal.class)
public class MixinRenderGlobalRpgFoliage {

    @Inject(method = "setupTerrain", at = @At("HEAD"))
    private void genshin$rpgFoliageUpdate(Entity viewEntity, double partialTicks, ICamera camera,
                                          int frameCount, boolean playerSpectator, CallbackInfo ci) {
        RpgViewFoliage.update(Minecraft.getMinecraft(), (float) partialTicks);
    }
}

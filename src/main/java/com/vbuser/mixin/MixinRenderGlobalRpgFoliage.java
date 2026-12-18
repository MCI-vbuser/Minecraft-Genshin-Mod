package com.vbuser.mixin;

import com.vbuser.genshin.tool.movement.RpgViewFoliage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.entity.Entity;
import net.minecraft.util.BlockRenderLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Drives {@link RpgViewFoliage} once per frame.
 *
 * <p>{@code RenderGlobal#setupTerrain} runs after the camera has been placed
 * and {@code ActiveRenderInfo} has recorded its final position, but before
 * vanilla collects this frame's dirty chunk sections. It advances per-leaf
 * alpha; with the fancy VBO path it then re-uploads only the affected
 * existing leaf layers, so no chunk tessellation is needed for alpha.</p>
 *
 * <p>The second hook draws every tracked leaf immediately after the vanilla
 * translucent chunk layer. With fancy graphics + VBO it copies the vertices
 * that were cached when the cutout layer was built (the cutout copy itself is
 * masked to alpha 0 while tracked), so no leaf is tessellated by the block
 * renderer per frame. The older direct BlockRendererDispatcher path remains
 * as the fallback for other graphics configurations.</p>
 */
@Mixin(RenderGlobal.class)
public class MixinRenderGlobalRpgFoliage {

    @Inject(method = "setupTerrain", at = @At("HEAD"))
    private void genshin$rpgFoliageUpdate(Entity viewEntity, double partialTicks, ICamera camera,
                                          int frameCount, boolean playerSpectator, CallbackInfo ci) {
        RpgViewFoliage.update(Minecraft.getMinecraft(), (float) partialTicks);
    }

    @Inject(
            method = "renderBlockLayer(Lnet/minecraft/util/BlockRenderLayer;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/ChunkRenderContainer;"
                            + "renderChunkLayer(Lnet/minecraft/util/BlockRenderLayer;)V",
                    shift = At.Shift.AFTER
            )
    )
    private void genshin$rpgFoliageAfterLayer(BlockRenderLayer layer, CallbackInfo ci) {
        if (layer == BlockRenderLayer.TRANSLUCENT) {
            RpgViewFoliage.renderTransitions(Minecraft.getMinecraft());
        }
    }
}

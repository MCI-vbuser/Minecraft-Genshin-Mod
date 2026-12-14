package com.vbuser.mixin;

import com.vbuser.genshin.tool.movement.RpgViewCamera;
import com.vbuser.inf.client.ExtendedSky;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.EntityRenderer;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.RayTraceResult;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.WorldProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Vanilla fades the fog to black as the camera approaches {@code y = 0}
 * ({@code voidFadeMagnitude = 0.03125}: the fog factor is
 * {@code eyeY * 0.03125}, clamped to 0, which darkens both the fog and the
 * clear colour). In the extended dimension there is no void at all, so that
 * fade has to disappear for every Y - not only below 0 and not only below the
 * world type's horizon.
 *
 * <p>{@code updateFogColor} computes {@code d1 = feetY * factor}; returning
 * {@code 1 / feetY} makes {@code d1 == 1}, which is exactly the "no fade"
 * boundary. The non-extended dimensions still use the vanilla factor.</p>
 *
 * <p>The second redirect belongs to the RPG view: {@code orientCamera} traces
 * the ray from the eye to the wanted camera position and shortens the distance
 * on the first hit. {@link RpgViewCamera} replaces that single trace with one
 * that skips every block the player can walk through, and is a no-op for the
 * vanilla third-person views.</p>
 */
@Mixin(EntityRenderer.class)
public class MixinEntityRenderer {

    @Redirect(
            method = "updateFogColor(F)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/WorldProvider;getVoidFogYFactor()D"
            )
    )
    private double inf$noVoidFogIfExtended(WorldProvider provider) {
        Entity view = Minecraft.getMinecraft().getRenderViewEntity();
        if (ExtendedSky.suppressVoid(view)) {
            float partial = Minecraft.getMinecraft().getRenderPartialTicks();
            double feetY = view.lastTickPosY
                    + (view.posY - view.lastTickPosY) * (double) partial;
            // d1 = 0 * anything is 0, so feetY == 0 needs a factor that turns
            // the product into NaN (which fails the "d1 < 1" test). Otherwise
            // 2 / feetY makes d1 == 2, safely above the fade threshold.
            return feetY == 0.0D ? Double.POSITIVE_INFINITY : 2.0D / feetY;
        }
        return provider.getVoidFogYFactor();
    }

    /**
     * Only the RPG view's {@code orientCamera} ray trace changes; the vanilla
     * rear/front views call straight through to {@code WorldClient} again.
     */
    @Redirect(
            method = "orientCamera(F)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/WorldClient;rayTraceBlocks"
                            + "(Lnet/minecraft/util/math/Vec3d;Lnet/minecraft/util/math/Vec3d;)"
                            + "Lnet/minecraft/util/math/RayTraceResult;"
            )
    )
    private RayTraceResult genshin$rpgCameraOcclusion(WorldClient world, Vec3d start, Vec3d end) {
        if (!RpgViewCamera.isActive()) {
            return world.rayTraceBlocks(start, end);
        }
        return RpgViewCamera.rayTrace(world, start, end);
    }
}

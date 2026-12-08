package com.vbuser.mixin;

import com.vbuser.inf.HeightConstants;
import com.vbuser.inf.client.ExtendedSky;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.entity.Entity;
import net.minecraft.tileentity.TileEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(RenderGlobal.class)
public class MixinRenderGlobal {

    @Redirect(
            method = "renderEntities",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/tileentity/TileEntityRendererDispatcher;render(Lnet/minecraft/tileentity/TileEntity;FI)V"
            )
    )
    private void inf$skipExtendedTERender(TileEntityRendererDispatcher dispatcher,
                                          TileEntity te,
                                          float partialTicks,
                                          int destroyStage) {
        if (te != null && HeightConstants.isExtendedY(te.getPos().getY())
                && HeightConstants.isExtendedWorld(te.getWorld())) {
            return;
        }
        assert te != null;
        dispatcher.render(te, partialTicks, destroyStage);
    }

    /**
     * {@code RenderGlobal#renderSky} draws a black "void fog" box around the
     * camera once the eye is below the world horizon:
     *
     * <pre>
     * double d3 = player.getPositionEyes(partialTicks).y - world.getHorizon();
     * if (d3 &lt; 0) { ... sky bottom plane ... black box ... }
     * </pre>
     *
     * <p>That box is taller the deeper the player is; below {@code y = 0} it
     * becomes a huge black shell above the camera and hides the sky. Report the
     * eye height as the horizon instead, so the branch is skipped for extended
     * Y. The second redirect below compensates the sky-bottom-plane offset that
     * vanilla derives from the same {@code d3}.</p>
     */
    @Redirect(
            method = "renderSky(FI)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/WorldClient;getHorizon()D"
            )
    )
    private double inf$skyHorizon(WorldClient world) {
        Entity view = Minecraft.getMinecraft().player;
        if (ExtendedSky.suppressVoid(view)) {
            // Make d3 = eyeY - horizon exactly 1 so the void branch is skipped
            // even while the camera is being interpolated.
            return view.getPositionEyes(Minecraft.getMinecraft().getRenderPartialTicks()).y - 1.0D;
        }
        return world.getHorizon();
    }

    /**
     * Vanilla always draws the lower sky plane at the world horizon with
     * {@code translate(0, -(d3 - 16), 0)}. {@link #inf$skyHorizon} made
     * {@code d3} non-negative, so put the real horizon offset back here and keep
     * the sky bottom at world {@code Y = horizon} instead of at eye level.
     */
    @Redirect(
            method = "renderSky(FI)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GlStateManager;translate(FFF)V",
                    ordinal = 1
            )
    )
    private void inf$skyBottomPlane(float x, float y, float z) {
        Entity view = Minecraft.getMinecraft().player;
        if (ExtendedSky.suppressVoid(view)) {
            // Recompute the translate from the real horizon instead of the
            // faked d3, so the lower sky plane stays at world Y = horizon.
            double eye = view.getPositionEyes(Minecraft.getMinecraft().getRenderPartialTicks()).y;
            GlStateManager.translate(x, (float) (-(eye - view.world.getHorizon() - 16.0D)), z);
        } else {
            GlStateManager.translate(x, y, z);
        }
    }
}
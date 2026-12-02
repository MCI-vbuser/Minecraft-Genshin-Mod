package com.vbuser.mixin;

import com.vbuser.genshin.tool.movement.RpgViewHandler;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.entity.EntityLivingBase;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Applies the RPG view sprint rule on the client, immediately before
 * {@link EntityLivingBase#travel} integrates movement.
 *
 * <p>Injecting at {@code travel} instead of at the end of
 * {@code EntityPlayerSP#onLivingUpdate} matters: vanilla clears the sprint
 * state for {@code moveForward < 0.8} earlier in the tick, so an injection at
 * the end of the tick would only affect the next tick and would be cleared
 * again before that tick's travel.</p>
 */
@Mixin(EntityLivingBase.class)
public class MixinRpgViewMovement {

    @Inject(method = "travel", at = @At("HEAD"))
    private void genshin$rpgViewSprint(float strafe, float vertical, float forward, CallbackInfo ci) {
        Object self = this;

        if (self instanceof EntityPlayerSP) {
            RpgViewHandler.beforePlayerTravel((EntityPlayerSP) self);
        }
    }
}

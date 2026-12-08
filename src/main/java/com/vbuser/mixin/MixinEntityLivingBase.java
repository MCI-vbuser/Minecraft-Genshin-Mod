package com.vbuser.mixin;

import com.vbuser.inf.HeightConstants;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.util.math.MathHelper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * {@code EntityLivingBase#outOfWorld} applies {@code OUT_OF_WORLD} damage every
 * tick. Like {@link MixinEntity}, this is vanilla's "below y = 0 means void"
 * rule and not valid in the extended dimension.
 */
@Mixin(EntityLivingBase.class)
public abstract class MixinEntityLivingBase {

    @Inject(method = "outOfWorld()V", at = @At("HEAD"), cancellable = true)
    private void inf$ignoreExtendedOutOfWorld(CallbackInfo ci) {
        EntityLivingBase self = (EntityLivingBase) (Object) this;
        if (HeightConstants.isExtendedWorld(self.world)
                && HeightConstants.isExtendedY(MathHelper.floor(self.posY))) {
            ci.cancel();
        }
    }
}

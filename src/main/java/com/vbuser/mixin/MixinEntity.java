package com.vbuser.mixin;

import com.vbuser.inf.HeightConstants;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.MathHelper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Vanilla kills anything that falls below {@code y = -64} by calling
 * {@code outOfWorld()} from {@code Entity#onEntityUpdate}. That height is only
 * "outside the world" because the vanilla world ends at {@code y = 0}; in the
 * extended dimension the region below it is real, so the entity must survive.
 */
@Mixin(Entity.class)
public abstract class MixinEntity {

    @Inject(method = "outOfWorld()V", at = @At("HEAD"), cancellable = true)
    private void inf$ignoreExtendedOutOfWorld(CallbackInfo ci) {
        Entity self = (Entity) (Object) this;
        if (HeightConstants.isExtendedWorld(self.world)
                && HeightConstants.isExtendedY(MathHelper.floor(self.posY))) {
            ci.cancel();
        }
    }
}

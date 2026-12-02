package com.vbuser.mixin;

import com.vbuser.genshin.tool.movement.RpgView;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

/**
 * Extends the vanilla F5 cycle from 0 -&gt; 1 -&gt; 2 -&gt; 0 to
 * 0 -&gt; 1 -&gt; 2 -&gt; 3 -&gt; 0 so the RPG view ({@link RpgView#VIEW_ID})
 * can be selected with F5.
 *
 * <p>{@code processKeyBinds} contains a single int constant 2 in
 * {@code if (thirdPersonView > 2) thirdPersonView = 0;}. Changing it to 3
 * leaves ids 0..2 untouched and makes id 3 the last stop before wrapping
 * around. Vanilla's renderer already treats every id &gt; 0 (except 2) as the
 * normal rear third-person camera.</p>
 */
@Mixin(Minecraft.class)
public class MixinMinecraftRpgView {

    @ModifyConstant(method = "processKeyBinds", constant = @Constant(intValue = 2))
    private int genshin$extendPerspectiveCycle(int original) {
        return RpgView.VIEW_ID;
    }
}

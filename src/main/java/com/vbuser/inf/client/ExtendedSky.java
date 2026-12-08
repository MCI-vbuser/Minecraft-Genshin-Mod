package com.vbuser.inf.client;

import com.vbuser.inf.HeightConstants;
import net.minecraft.entity.Entity;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * Whether the vanilla "void sky" (void fog, black sky box) has to be
 * suppressed for the current camera.
 *
 * <p>In the extended dimension there is no void below the world, so the whole
 * vanilla void-fade rule is meaningless. It is disabled for the complete
 * height range, not only for negative Y: a superflat world reports
 * {@code getHorizon() == 0}, and with the old {@code y < 0} / horizon heuristic
 * the open void at {@code y = 1} (for example under a small stone platform)
 * still turned black. Only non-extended dimensions keep vanilla behaviour.</p>
 */
@SideOnly(Side.CLIENT)
public final class ExtendedSky {

    public static boolean suppressVoid(Entity view) {
        return view != null && HeightConstants.isExtendedWorld(view.world);
    }

    private ExtendedSky() {}
}

package com.vbuser.mixin;

import com.vbuser.genshin.tool.movement.RpgViewFoliage;
import net.minecraft.block.BlockLeaves;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * With vanilla fast graphics {@code BlockLeaves#shouldSideBeRendered} hides all
 * faces between neighbouring leaf blocks because they are treated as one solid
 * cube. A faded leaf is translucent instead, so its faces are culled the way
 * the fancy leaf model does it (see
 * {@link RpgViewFoliage#shouldRenderFadedFace}).
 */
@Mixin(BlockLeaves.class)
public class MixinBlockLeavesRpgFoliage {

    @Inject(method = "shouldSideBeRendered", at = @At("HEAD"), cancellable = true)
    private void genshin$rpgFoliageAllFaces(IBlockState state, IBlockAccess world, BlockPos pos,
                                             EnumFacing side, CallbackInfoReturnable<Boolean> cir) {
        if (RpgViewFoliage.isFadedLeaf(state, pos)) {
            cir.setReturnValue(RpgViewFoliage.shouldRenderFadedFace(world, pos, side));
        }
    }
}

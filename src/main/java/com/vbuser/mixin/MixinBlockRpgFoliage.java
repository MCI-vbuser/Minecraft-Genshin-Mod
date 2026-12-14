package com.vbuser.mixin;

import com.vbuser.genshin.tool.movement.RpgViewFoliage;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Neighbour blocks hide the face towards an opaque cube. With vanilla fast
 * graphics a leaf reports itself as opaque, so the face of e.g. a stone block
 * behind a faded (now translucent) leaf would be missing and the leaf would
 * show a hole. Faded leaves therefore do not block their neighbours' faces.
 */
@Mixin(Block.class)
public class MixinBlockRpgFoliage {

    @Inject(method = "doesSideBlockRendering", at = @At("HEAD"), cancellable = true, remap = false)
    private void genshin$rpgFoliageNotSolid(IBlockState state, IBlockAccess world, BlockPos pos,
                                             EnumFacing face, CallbackInfoReturnable<Boolean> cir) {
        if (RpgViewFoliage.isFadedLeaf(state, pos)) {
            cir.setReturnValue(false);
        }
    }
}

package com.vbuser.mixin;

import net.minecraft.block.Block;
import net.minecraft.block.BlockLeaves;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Makes leaves walk-through, like vanilla already treats grass, flowers and
 * vines.
 *
 * <p>That is the whole point of the RPG view's camera rule: the camera only
 * ignores blocks the player can pass through (see
 * {@link com.vbuser.genshin.tool.movement.RpgViewCamera}), so once leaves have
 * no collision box they stop squeezing the camera without the camera code
 * knowing anything about leaves.</p>
 *
 * <p>Vanilla expresses "the player can walk through it" purely through the
 * collision box ({@code BlockBush} and {@code BlockVine} return
 * {@code NULL_AABB}); the selection box used by the crosshair and by the camera
 * ray trace is a different one and stays untouched.</p>
 */
@Mixin(Block.class)
public class MixinBlockLeavesCollision {

    @Inject(
            method = "getCollisionBoundingBox"
                    + "(Lnet/minecraft/block/state/IBlockState;"
                    + "Lnet/minecraft/world/IBlockAccess;"
                    + "Lnet/minecraft/util/math/BlockPos;)"
                    + "Lnet/minecraft/util/math/AxisAlignedBB;",
            at = @At("HEAD"),
            cancellable = true
    )
    private void genshin$leavesAreWalkThrough(IBlockState state,
                                              IBlockAccess world,
                                              BlockPos pos,
                                              CallbackInfoReturnable<AxisAlignedBB> cir) {
        if (state.getBlock() instanceof BlockLeaves || state.getMaterial() == Material.LEAVES) {
            cir.setReturnValue(Block.NULL_AABB);
        }
    }
}

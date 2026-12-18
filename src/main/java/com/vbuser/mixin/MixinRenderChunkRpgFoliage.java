package com.vbuser.mixin;

import com.vbuser.genshin.tool.movement.RpgViewFoliage;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.renderer.BlockRendererDispatcher;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.util.BlockRenderLayer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks the per-block render layer / tessellation decisions of
 * {@code RenderChunk#rebuildChunk} for {@link RpgViewFoliage}.
 *
 * <p>Only the leaves that {@link RpgViewFoliage} currently considers on (or
 * near) the RPG camera-player segment are affected: they are moved to the
 * translucent layer and drawn with a low vertex alpha. Everything else keeps
 * the exact vanilla path through the original methods, which this mixin is the
 * only caller of.</p>
 */
@Mixin(RenderChunk.class)
public class MixinRenderChunkRpgFoliage {

    @Shadow
    @Final
    private BlockPos.MutableBlockPos position;

    /**
     * Forge's chunk rebuild loop asks the block for every render layer. Leaves
     * are additional candidates for the translucent layer; the render redirect
     * below then draws only the faded ones there and skips them elsewhere.
     */
    @Redirect(
            method = "rebuildChunk",
            at = @At(
                    value = "INVOKE",
                    // Forge-added method: it has no SRG mapping, so leave the
                    // target name alone while the method name still remaps.
                    remap = false,
                    target = "Lnet/minecraft/block/Block;canRenderInLayer"
                            + "(Lnet/minecraft/block/state/IBlockState;"
                            + "Lnet/minecraft/util/BlockRenderLayer;)Z"
            )
    )
    private boolean genshin$rpgFoliageLayer(Block block, IBlockState state, BlockRenderLayer layer) {
        return RpgViewFoliage.canRenderInLayer(block, state, layer);
    }

    /**
     * Per-block tessellation: faded leaves go to the translucent buffer with
     * alpha applied; leaves outside the radius use vanilla rendering.
     */
    @Redirect(
            method = "rebuildChunk",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/BlockRendererDispatcher;renderBlock"
                            + "(Lnet/minecraft/block/state/IBlockState;"
                            + "Lnet/minecraft/util/math/BlockPos;"
                            + "Lnet/minecraft/world/IBlockAccess;"
                            + "Lnet/minecraft/client/renderer/BufferBuilder;)Z"
            )
    )
    private boolean genshin$rpgFoliageRender(BlockRendererDispatcher dispatcher, IBlockState state,
                                             BlockPos pos, IBlockAccess world, BufferBuilder buffer) {
        return RpgViewFoliage.renderChunkBlock(dispatcher, state, pos, world, buffer);
    }

    /**
     * A faded leaf is translucent, so it must not act as an opaque cube for the
     * chunk visibility graph (only relevant for vanilla fast graphics, where
     * leaves normally are opaque cubes).
     */
    @Redirect(
            method = "rebuildChunk",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/block/state/IBlockState;isOpaqueCube()Z"
            )
    )
    private boolean genshin$rpgFoliageVisibility(IBlockState state) {
        return RpgViewFoliage.isOpaqueForVisibility(state);
    }

    /**
     * The fancy in-place path keeps leaves in their original cutout-mipped
     * layer. At the end of the per-layer loop, before RenderChunk uploads the
     * buffer, copy the layer and publish the vertex ranges of its leaves.
     * From then on alpha changes only rewrite that copy and re-upload the
     * existing VertexBuffer; no chunk section is tessellated again.
     */
    @Inject(method = "postRenderBlocks", at = @At("HEAD"))
    private void genshin$rpgFoliageCaptureLeafLayer(BlockRenderLayer layer, float x, float y, float z,
                                                     BufferBuilder buffer, CompiledChunk compiledChunk,
                                                     CallbackInfo ci) {
        RenderChunk self = (RenderChunk) (Object) this;
        RpgViewFoliage.onLeafLayerBuilt(position.getX(), position.getY(), position.getZ(), layer,
                buffer, self.getVertexBufferByLayer(layer.ordinal()));
    }
}

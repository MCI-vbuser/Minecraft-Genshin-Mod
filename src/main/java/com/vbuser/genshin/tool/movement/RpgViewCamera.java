package com.vbuser.genshin.tool.movement;

import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.RayTraceResult;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * Camera occlusion rules for the RPG third-person view only
 * ({@link RpgView#VIEW_ID}). The vanilla first-person, rear and front views are
 * left completely untouched.
 *
 * <p>{@code EntityRenderer#orientCamera} pulls the camera in until the ray from
 * the eye to the wanted camera position no longer hits a block, so a single
 * flower or tall grass block squeezes the camera onto the player's back. The
 * RPG view instead skips every block the player himself can walk through: a
 * block without a collision box cannot stop the player, so it must not stop the
 * camera either. Barriers are the one addition - they are solid on purpose but
 * completely invisible, so pushing the camera inside a wall for them is never
 * useful.</p>
 *
 * <p>Nothing here enumerates plants, flowers or leaves: leaves are simply made
 * walk-through (see {@code MixinBlockLeavesCollision}), and everything vanilla
 * already marks as walk-through - grass, tall grass, flowers, crops, saplings,
 * vines, cobwebs, reeds, torches, redstone... - is treated the same way.</p>
 *
 * <p>Solid blocks still shorten the camera distance the vanilla way, so the
 * resulting distance is not fixed at the configured third-person distance.</p>
 */
@SideOnly(Side.CLIENT)
public final class RpgViewCamera {

    /**
     * How many walk-through hits one camera ray may skip before it gives up. A
     * four block ray can only cross a handful of such blocks, so this is just a
     * safety net against a collision box that is entered exactly on its
     * surface.
     */
    private static final int MAX_SKIPPED_BLOCKS = 32;

    /** Offset used to leave a skipped block before the ray is traced again. */
    private static final double SURFACE_EPSILON = 0.01D;

    private RpgViewCamera() {
    }

    /** @return whether the RPG third-person camera is the active view right now */
    public static boolean isActive() {
        Minecraft mc = Minecraft.getMinecraft();
        return mc.world != null
                && mc.player != null
                && mc.gameSettings.thirdPersonView == RpgView.VIEW_ID;
    }

    /**
     * @return whether the camera ray has to pass through this block: either the
     *         player can walk through it (no collision box), or it is an
     *         invisible barrier that nobody can see to begin with
     */
    public static boolean isWalkThrough(World world, BlockPos pos, IBlockState state) {
        if (state.getBlock() == Blocks.BARRIER) {
            return true;
        }

        AxisAlignedBB box = state.getCollisionBoundingBox(world, pos);
        return box == null || box == Block.NULL_AABB
                || box.maxX <= box.minX || box.maxY <= box.minY || box.maxZ <= box.minZ;
    }

    /**
     * Vanilla {@code World#rayTraceBlocks(Vec3d, Vec3d)} for one of the eight
     * camera rays, but walk-through blocks are skipped: after such a hit the ray
     * simply continues from the hit surface.
     */
    public static RayTraceResult rayTrace(World world, Vec3d start, Vec3d end) {
        Vec3d direction = end.subtract(start);
        double length = direction.lengthVector();

        if (length < 1.0E-4D) {
            return world.rayTraceBlocks(start, end);
        }

        Vec3d forward = direction.scale(1.0D / length);
        Vec3d from = start;

        for (int skipped = 0; skipped <= MAX_SKIPPED_BLOCKS; skipped++) {
            RayTraceResult hit = world.rayTraceBlocks(from, end);

            if (hit == null || hit.typeOfHit != RayTraceResult.Type.BLOCK || hit.getBlockPos() == null) {
                return hit;
            }

            if (!isWalkThrough(world, hit.getBlockPos(), world.getBlockState(hit.getBlockPos()))) {
                return hit;
            }

            from = hit.hitVec.add(forward.scale(SURFACE_EPSILON));

            if (from.subtract(start).dotProduct(forward) >= length) {
                return null;
            }
        }

        return null;
    }
}

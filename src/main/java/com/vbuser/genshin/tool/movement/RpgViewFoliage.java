package com.vbuser.genshin.tool.movement;

import net.minecraft.block.BlockLeaves;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ActiveRenderInfo;
import net.minecraft.client.renderer.BlockRendererDispatcher;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.BlockRenderLayer;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.World;
import net.minecraftforge.client.MinecraftForgeClient;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Leaf fading for the RPG third-person view ({@link RpgView#VIEW_ID}).
 *
 * <p>While the RPG camera is active, every leaf block whose bounding box is
 * close to the segment between the camera and the player is moved out of the
 * chunk's regular leaf layer and into the translucent layer, with a much lower
 * vertex alpha. The affected blocks are chosen per frame from the actual camera
 * position, so the effect follows the line of sight and nothing else is touched:
 * leaves away from the line and every non-RPG view keep the vanilla rendering.
 * No graphics setting, option or configuration is introduced; the vanilla
 * fancy/fast leaf models are both handled.</p>
 *
 * <p>The visible state is baked into the chunk meshes by vanilla's chunk
 * renderer. {@code MixinRenderChunkRpgFoliage} redirects the two calls that
 * pick the render layer and draw the block ({@code canRenderInLayer} and
 * {@code renderBlock}), and a chunk is marked dirty again whenever the set of
 * affected leaf blocks changes. The translucent layer is already alpha blended
 * and sorted by vanilla, and the alpha is written into the vertex colours right
 * after the block was tessellated.</p>
 */
@SideOnly(Side.CLIENT)
public final class RpgViewFoliage {

    /**
     * Vertex alpha (0..255) used for faded leaves: 20% opaque, i.e. four fifths
     * fainter than a normal leaf. It has to stay above vanilla's alpha test
     * threshold (0.1) or the cutout pixels would be discarded by GL.
     */
    public static final int FADE_ALPHA = 51;

    /**
     * A leaf block is faded when its bounding box is within this many blocks of
     * the camera-player segment. The block the line passes through is always
     * inside it, and full adjacent rows of leaves are included as well.
     */
    public static final double FADE_DISTANCE = 1.5D;

    /**
     * Already faded blocks are kept until they are this far away, so a block
     * sitting exactly on the boundary does not flip between opaque and faded
     * (and rebuild its chunk section) every frame.
     */
    public static final double RELEASE_DISTANCE = 1.75D;

    private static final double EPSILON = 1.0E-9D;

    /** Immutable set of leaf positions that are faded right now. */
    private static volatile Snapshot snapshot = Snapshot.EMPTY;

    /**
     * World the snapshot belongs to. A weak reference keeps an unloaded world
     * from being retained until the next {@link #update} call.
     */
    private static WeakReference<World> lastWorld;

    private RpgViewFoliage() {
    }

    // ------------------------------------------------------------------
    // Per-frame state
    // ------------------------------------------------------------------

    /**
     * Recomputes the affected leaf blocks for the current camera and marks the
     * chunk sections whose leaf membership changed as dirty. Called once per
     * frame at the start of {@code RenderGlobal#setupTerrain}, i.e. after
     * {@code orientCamera} has positioned the camera and after
     * {@code ActiveRenderInfo#updateRenderInfo} has recorded its position, but
     * before vanilla schedules this frame's chunk rebuilds.
     */
    public static void update(Minecraft mc, float partialTicks) {
        World world = mc.world;
        EntityPlayer player = mc.player;

        World previousWorld = lastWorld == null ? null : lastWorld.get();
        if (previousWorld != world) {
            // Positions of another world (or of an unloaded one) are
            // meaningless here. The new world builds its chunks from scratch,
            // so there is nothing to restore.
            snapshot = Snapshot.EMPTY;
            lastWorld = new WeakReference<World>(world);
        }

        boolean active = world != null && player != null
                && mc.gameSettings.thirdPersonView == RpgView.VIEW_ID;

        if (!active) {
            if (!snapshot.isEmpty()) {
                Snapshot old = snapshot;
                snapshot = Snapshot.EMPTY;
                markChanged(mc, old, Snapshot.EMPTY);
            }
            return;
        }

        // Camera origin as used by this frame's rendering (includes the third
        // person offset, collision shortening and view bobbing). Forge's
        // getCameraPosition() is only the view-space offset from the render
        // view entity, so add that entity's interpolated position through
        // projectViewFromEntity to get the camera position in world space.
        Entity viewEntity = mc.getRenderViewEntity();
        if (viewEntity == null) {
            viewEntity = player;
        }
        Vec3d camera = ActiveRenderInfo.projectViewFromEntity(viewEntity, partialTicks);
        Vec3d playerEye = player.getPositionEyes(partialTicks);

        Snapshot old = snapshot;
        Snapshot next = compute(world, old, camera, playerEye);

        if (next != old) {
            snapshot = next;
            markChanged(mc, old, next);
        }
    }

    /**
     * Builds the new affected set. Blocks already in {@code old} get the
     * hysteresis margin of {@link #RELEASE_DISTANCE}; new blocks must be within
     * {@link #FADE_DISTANCE}.
     *
     * @return {@code old} itself when nothing changed
     */
    private static Snapshot compute(World world, Snapshot old, Vec3d from, Vec3d to) {
        double minX = Math.min(from.x, to.x) - RELEASE_DISTANCE;
        double minY = Math.min(from.y, to.y) - RELEASE_DISTANCE;
        double minZ = Math.min(from.z, to.z) - RELEASE_DISTANCE;
        double maxX = Math.max(from.x, to.x) + RELEASE_DISTANCE;
        double maxY = Math.max(from.y, to.y) + RELEASE_DISTANCE;
        double maxZ = Math.max(from.z, to.z) + RELEASE_DISTANCE;

        // A block at integer x spreads over [x, x + 1], hence the extra block
        // on the low side. The upper side needs no extra block: floor(max)
        // already includes the block whose box starts before max.
        int x0 = MathHelper.floor(minX) - 1;
        int y0 = MathHelper.floor(minY) - 1;
        int z0 = MathHelper.floor(minZ) - 1;
        int x1 = MathHelper.floor(maxX);
        int y1 = MathHelper.floor(maxY);
        int z1 = MathHelper.floor(maxZ);

        Set<BlockPos> next = new HashSet<BlockPos>();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        for (int y = y0; y <= y1; ++y) {
            for (int z = z0; z <= z1; ++z) {
                for (int x = x0; x <= x1; ++x) {
                    cursor.setPos(x, y, z);
                    IBlockState state = world.getBlockState(cursor);

                    if (!isLeafState(state)) {
                        continue;
                    }

                    boolean wasFaded = old.members.contains(cursor);
                    double distance = wasFaded ? RELEASE_DISTANCE : FADE_DISTANCE;

                    if (squaredDistanceToBox(from, to, x, y, z) <= distance * distance + EPSILON) {
                        next.add(cursor.toImmutable());
                    }
                }
            }
        }

        if (next.equals(old.members)) {
            return old;
        }

        return new Snapshot(next);
    }

    /**
     * Marks the chunk sections containing blocks whose faded state changed. The
     * vanilla method expands the box by one block, which conveniently also
     * notices the neighbour-dependent face culling of the blocks next to a
     * changed leaf.
     */
    private static void markChanged(Minecraft mc, Snapshot old, Snapshot next) {
        if (mc.world == null || mc.renderGlobal == null) {
            return;
        }

        for (BlockPos pos : old.members) {
            if (!next.members.contains(pos)) {
                markBlock(mc, pos);
            }
        }

        for (BlockPos pos : next.members) {
            if (!old.members.contains(pos)) {
                markBlock(mc, pos);
            }
        }
    }

    private static void markBlock(Minecraft mc, BlockPos pos) {
        mc.renderGlobal.markBlockRangeForRenderUpdate(
                pos.getX(), pos.getY(), pos.getZ(),
                pos.getX(), pos.getY(), pos.getZ());
    }

    // ------------------------------------------------------------------
    // Queries used by the chunk renderer mixins
    // ------------------------------------------------------------------

    /** @return whether this block state is a leaves block (vanilla or modded) */
    public static boolean isLeafState(IBlockState state) {
        return state != null
                && (state.getBlock() instanceof BlockLeaves || state.getMaterial() == Material.LEAVES);
    }

    /** @return whether this position is in the current set of faded leaves */
    public static boolean isFaded(BlockPos pos) {
        return snapshot.members.contains(pos);
    }

    /** @return whether this position is a faded leaves block */
    public static boolean isFadedLeaf(IBlockState state, BlockPos pos) {
        return isLeafState(state) && isFaded(pos);
    }

    /**
     * Replaces the vanilla {@code Block#canRenderInLayer} call in
     * {@code RenderChunk#rebuildChunk}. Leaves additionally become candidates
     * for the translucent layer; whether they are actually drawn there (and
     * removed from their normal layer) is decided per block in
     * {@link #renderChunkBlock}.
     */
    public static boolean canRenderInLayer(net.minecraft.block.Block block, IBlockState state,
                                           BlockRenderLayer layer) {
        if (layer == BlockRenderLayer.TRANSLUCENT && !snapshot.isEmpty() && isLeafState(state)) {
            return true;
        }

        return block.canRenderInLayer(state, layer);
    }

    /**
     * Replaces the vanilla {@code BlockRendererDispatcher#renderBlock} call in
     * {@code RenderChunk#rebuildChunk}.
     *
     * <p>Faded leaves are skipped in their normal render layer and drawn in
     * the translucent layer with {@link #FADE_ALPHA}. Every other block - and
     * every leaf while the RPG view is inactive - is tessellated exactly as
     * vanilla does.</p>
     */
    public static boolean renderChunkBlock(BlockRendererDispatcher dispatcher, IBlockState state,
                                           BlockPos pos, IBlockAccess world, BufferBuilder buffer) {
        if (isLeafState(state)) {
            BlockRenderLayer layer = MinecraftForgeClient.getRenderLayer();

            if (layer == BlockRenderLayer.TRANSLUCENT) {
                if (!isFaded(pos)) {
                    // This translucent pass is only offered to leaves by
                    // canRenderInLayer above. Keep the original render for a
                    // modded leaf that really is translucent on its own.
                    if (state.getBlock().canRenderInLayer(state, BlockRenderLayer.TRANSLUCENT)) {
                        return dispatcher.renderBlock(state, pos, world, buffer);
                    }
                    return false;
                }

                int firstVertex = buffer.getVertexCount();
                boolean rendered = dispatcher.renderBlock(state, pos, world, buffer);

                if (rendered) {
                    applyAlpha(buffer, firstVertex, buffer.getVertexCount(), FADE_ALPHA);
                }

                return rendered;
            }

            if (isFaded(pos)) {
                // The faded copy lives in the translucent layer now.
                return false;
            }
        }

        return dispatcher.renderBlock(state, pos, world, buffer);
    }

    /**
     * Replaces {@code IBlockState#isOpaqueCube} inside
     * {@code RenderChunk#rebuildChunk} (the visibility graph update only).
     *
     * <p>With vanilla's fast graphics the leaf block would be an opaque cube
     * and would hide whole chunk sections behind the now translucent leaves.
     * Inside the RPG view leaves therefore never count as opaque for the
     * visibility graph; the fancy leaf model already reports false here.</p>
     */
    public static boolean isOpaqueForVisibility(IBlockState state) {
        if (isLeafState(state) && !snapshot.isEmpty() && RpgViewCamera.isActive()) {
            return false;
        }

        return state.isOpaqueCube();
    }

    /**
     * Face culling for a faded leaf (used from the
     * {@code BlockLeaves#shouldSideBeRendered} mixin).
     *
     * <p>Vanilla's fast graphics hide faces between neighbouring leaves because
     * they are opaque cubes. Faded leaves are translucent and the camera can
     * be inside a canopy, so their faces are culled like the fancy model does:
     * only faces towards a block that hides its own side are skipped.</p>
     */
    public static boolean shouldRenderFadedFace(IBlockAccess world, BlockPos pos, EnumFacing side) {
        BlockPos neighbour = pos.offset(side);

        return !world.getBlockState(neighbour).doesSideBlockRendering(world, neighbour, side.getOpposite());
    }

    // ------------------------------------------------------------------
    // Vertex alpha
    // ------------------------------------------------------------------

    /**
     * Overwrites the alpha byte of the vertices that were just appended to
     * {@code buffer}, leaving the position, tint, lightmap and normal data
     * untouched. {@code BufferBuilder#putColorRGBA(int, int, int, int)} is
     * Forge's alpha-preserving variant of the vanilla colour setter.
     */
    private static void applyAlpha(BufferBuilder buffer, int firstVertex, int endVertex, int alpha) {
        VertexFormat format = buffer.getVertexFormat();
        int colorOffset = format.getColorOffset();

        if (colorOffset < 0 || endVertex <= firstVertex) {
            return;
        }

        int stride = format.getNextOffset();
        ByteBuffer bytes = buffer.getByteBuffer();
        boolean littleEndian = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
        int vertexCount = buffer.getVertexCount();

        for (int vertex = firstVertex; vertex < endVertex; ++vertex) {
            int packed = bytes.getInt(vertex * stride + colorOffset);
            int red;
            int green;
            int blue;

            if (littleEndian) {
                red = packed & 255;
                green = packed >>> 8 & 255;
                blue = packed >>> 16 & 255;
            } else {
                red = packed >>> 24 & 255;
                green = packed >>> 16 & 255;
                blue = packed >>> 8 & 255;
            }

            int colorIndex = buffer.getColorIndex(vertexCount - vertex);
            buffer.putColorRGBA(colorIndex, red, green, blue, alpha);
        }
    }

    // ------------------------------------------------------------------
    // Geometry: squared distance between a segment and an axis aligned cube
    // ------------------------------------------------------------------

    /**
     * Exact squared distance between the segment {@code a}-{@code b} and the
     * unit cube {@code [x, x+1] x [y, y+1] x [z, z+1]}.
     *
     * <p>For a point moving along the segment, the squared distance to the box
     * is a convex, piecewise quadratic function of the segment parameter. Its
     * breakpoints are where a coordinate crosses one of the six box planes.
     * Between two such breakpoints the active terms are fixed, so the minimum
     * of that quadratic (clamped to the interval) and the breakpoint values
     * give the global minimum.</p>
     */
    public static double squaredDistanceToBox(Vec3d a, Vec3d b, int x, int y, int z) {
        double[] origin = {a.x, a.y, a.z};
        double[] direction = {b.x - a.x, b.y - a.y, b.z - a.z};
        double[] low = {x, y, z};
        double[] high = {x + 1.0D, y + 1.0D, z + 1.0D};

        double[] breaks = new double[8];
        int breakCount = 0;
        breaks[breakCount++] = 0.0D;
        breaks[breakCount++] = 1.0D;

        for (int axis = 0; axis < 3; ++axis) {
            if (direction[axis] == 0.0D) {
                continue;
            }

            double tLow = (low[axis] - origin[axis]) / direction[axis];
            double tHigh = (high[axis] - origin[axis]) / direction[axis];

            if (tLow > 0.0D && tLow < 1.0D) {
                breaks[breakCount++] = tLow;
            }

            if (tHigh > 0.0D && tHigh < 1.0D) {
                breaks[breakCount++] = tHigh;
            }
        }

        java.util.Arrays.sort(breaks, 0, breakCount);

        double best = Double.POSITIVE_INFINITY;

        for (int i = 0; i < breakCount; ++i) {
            double t = breaks[i];
            double distance = 0.0D;

            for (int axis = 0; axis < 3; ++axis) {
                double point = origin[axis] + direction[axis] * t;
                double outside = point < low[axis] ? low[axis] - point
                        : point > high[axis] ? point - high[axis] : 0.0D;
                distance += outside * outside;
            }

            best = Math.min(best, distance);
        }

        // Quadratic on every open interval between consecutive breakpoints.
        for (int i = 0; i + 1 < breakCount; ++i) {
            double left = breaks[i];
            double right = breaks[i + 1];

            if (right - left <= EPSILON) {
                continue;
            }

            double middle = (left + right) * 0.5D;
            double quadratic = 0.0D;
            double linear = 0.0D;
            double constant = 0.0D;

            for (int axis = 0; axis < 3; ++axis) {
                double point = origin[axis] + direction[axis] * middle;
                double bound;

                if (point < low[axis]) {
                    bound = low[axis];
                } else if (point > high[axis]) {
                    bound = high[axis];
                } else {
                    continue;
                }

                double coefficient = direction[axis];
                double offset = origin[axis] - bound;
                quadratic += coefficient * coefficient;
                linear += 2.0D * coefficient * offset;
                constant += offset * offset;
            }

            if (quadratic > EPSILON) {
                double t = -linear / (2.0D * quadratic);
                t = Math.max(left, Math.min(right, t));
                best = Math.min(best, quadratic * t * t + linear * t + constant);
            }
        }

        return Math.max(0.0D, best);
    }

    /** Immutable set of affected leaf positions. */
    private static final class Snapshot {

        static final Snapshot EMPTY = new Snapshot(Collections.<BlockPos>emptySet());

        final Set<BlockPos> members;

        Snapshot(Set<BlockPos> members) {
            this.members = members;
        }

        boolean isEmpty() {
            return members.isEmpty();
        }
    }
}

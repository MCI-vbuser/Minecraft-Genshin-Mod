package com.vbuser.genshin.tool.movement;

import net.minecraft.block.BlockLeaves;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ActiveRenderInfo;
import net.minecraft.client.renderer.BlockRendererDispatcher;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.renderer.vertex.VertexBuffer;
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
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.client.MinecraftForgeClient;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.lwjgl.opengl.GL11;

/**
 * Leaf fading for the RPG third-person view ({@link RpgView#VIEW_ID}).
 *
 * <p>While the RPG camera is active, every leaf block whose bounding box is
 * close to the segment between the camera and the player is in the fade
 * region. A leaf in this region targets {@link #FADE_ALPHA}; a leaf that leaves
 * the region targets {@link #OPAQUE_ALPHA} again. Each leaf owns its own
 * opacity and moves towards its target over time, instead of being switched
 * between opaque and transparent in one frame.</p>
 *
 * <p>The opacity change is time based ({@link #ALPHA_UNITS_PER_SECOND}), so at
 * a normal frame rate the complete transition takes about one second
 * regardless of FPS, and it is capped at
 * {@link #MAX_ALPHA_STEP_PER_FRAME} alpha units per rendered frame. The clamp
 * is what prevents a long frame, a lag spike or an alt-tab pause from turning
 * the whole transition into an abrupt jump. The alpha byte still lives in the
 * same 51..255 range as before: 51 (20% opaque) at the faded end and 255
 * (fully opaque) at the normal end.</p>
 *
 * <p>The affected blocks are chosen from the actual camera position, so the
 * effect follows the line of sight and nothing else is touched: leaves away
 * from the line keep the vanilla rendering. No graphics setting, option or
 * configuration is introduced; the vanilla fancy/fast leaf models are both
 * handled. Fading out also keeps running for the short remainder of the
 * transition after the player leaves the RPG view, so switching out of the
 * view does not cause an alpha pop either; when the last leaf reaches 255 it
 * returns to the exact vanilla path.</p>
 *
 * <p>The primary path is for vanilla fancy graphics with VBOs. Leaves stay in
 * their original CUTOUT_MIPPED chunk layer and no section is rebuilt for a
 * fade. When a chunk layer is built, {@code MixinRenderChunkRpgFoliage}
 * records every leaf's vertex range and copies the layer's CPU data once.
 * Entering/leaving the tracked set writes only an alpha mask (0 or 255) in
 * that copy; a tracked leaf is then drawn with its real alpha in one cached
 * vertex pass right after the vanilla translucent terrain layer. That pass
 * reuses the block renderer's original vertices/lighting/tint (no per-leaf
 * model tessellation per frame), sorts leaves far-to-near and skips faces
 * shared by two tracked leaves. The fallback for other graphics settings is
 * the older direct {@link #renderDynamic(Minecraft)} BlockRendererDispatcher
 * path.</p>
 */
@SideOnly(Side.CLIENT)
public final class RpgViewFoliage {

    /**
     * Vertex alpha (0..255) used at the faded end: 20% opaque, i.e. four
     * fifths fainter than a normal leaf. It has to stay above vanilla's alpha
     * test threshold (0.1) or the cutout pixels would be discarded by GL.
     */
    public static final int FADE_ALPHA = 51;

    /** Vertex alpha (0..255) of a normal, fully opaque leaf. */
    public static final int OPAQUE_ALPHA = 255;

    /**
     * A leaf block enters the fade region when its bounding box is within this
     * many blocks of the camera-player segment. The block the line passes
     * through is always inside it, and full adjacent rows of leaves are
     * included as well.
     */
    public static final double FADE_DISTANCE = 1.5D;

    /**
     * A leaf that is already in the fade region is kept there until it is this
     * far away. Hysteresis stops a block sitting exactly on the boundary from
     * flipping its target (fade down, fade up, fade down, ...) every frame.
     */
    public static final double RELEASE_DISTANCE = 1.75D;

    /**
     * Speed of the per-leaf opacity transition. The full opaque-to-faded
     * range (204 alpha units) takes one second when the frame rate is high
     * enough for the per-frame cap below. A slower machine simply takes
     * longer; it never takes a larger visual step.
     */
    public static final float ALPHA_UNITS_PER_SECOND = 204.0F;

    /**
     * Hard upper bound for how many alpha units (out of 255) one leaf may
     * change in a single rendered frame. 4/255 is a small, barely noticeable
     * step, and it also bounds the change after a lag spike, pause or window
     * minimisation because the time-based step is clamped to this value.
     */
    public static final float MAX_ALPHA_STEP_PER_FRAME = 4.0F;

    private static final double EPSILON = 1.0E-9D;

    /** Immutable per-leaf state of the current frame. */
    private static volatile Snapshot snapshot = Snapshot.EMPTY;

    /**
     * World the snapshot belongs to. A weak reference keeps an unloaded world
     * from being retained until the next {@link #update} call.
     */
    private static WeakReference<World> lastWorld;

    /** Wall-clock time of the previous update, used to get a frame-rate independent speed. */
    private static long lastUpdateNanos;

    /**
     * Interpolated position of the render view entity for this frame. Chunk
     * rendering uses this same origin (see ChunkRenderContainer), so the
     * immediately drawn transition vertices are translated by it as well.
     */
    private static double frameViewX;
    private static double frameViewY;
    private static double frameViewZ;

    /** World-space camera position for this frame, used only for sorting. */
    private static double frameCameraX;
    private static double frameCameraY;
    private static double frameCameraZ;

    /** Reused scratch list for far-to-near ordering of directly drawn leaves. Main thread only. */
    private static final List<DynamicLeaf> dynamicLeaves = new ArrayList<DynamicLeaf>();

    private static final Comparator<DynamicLeaf> FAR_TO_NEAR = new Comparator<DynamicLeaf>() {
        @Override
        public int compare(DynamicLeaf first, DynamicLeaf second) {
            return Double.compare(second.distanceSq, first.distanceSq);
        }
    };

    /**
     * In-place alpha path (vanilla fancy graphics + VBO). Leaves stay in
     * their original cutout-mipped chunk layer; we remember, for every leaf,
     * the exact vertex range it produced in that layer's VBO. Changing a
     * leaf's alpha then only rewrites colour words in a CPU copy of that
     * layer and re-uploads the section. No block section is rebuilt.
     */
    private static final ConcurrentMap<MeshKey, LayerMesh> leafLayerMeshes =
            new ConcurrentHashMap<MeshKey, LayerMesh>();
    private static final ConcurrentMap<BlockPos, LeafRange> leafRanges =
            new ConcurrentHashMap<BlockPos, LeafRange>();

    /** Per-worker-thread vertex ranges being collected during one section rebuild. */
    private static final ThreadLocal<Map<MeshKey, MeshBuilder>> MESH_BUILDERS =
            new ThreadLocal<Map<MeshKey, MeshBuilder>>() {
                @Override
                protected Map<MeshKey, MeshBuilder> initialValue() {
                    return new HashMap<MeshKey, MeshBuilder>();
                }
            };

    /** Main-thread scratch set of uploads to do at the end of update(). */
    private static final Set<LayerMesh> dirtyMeshes = new LinkedHashSet<LayerMesh>();

    /** Reusable immediate buffer for the cached-geometry transition pass. */
    private static ByteBuffer cachedVertexBytes =
            ByteBuffer.allocateDirect(1 << 20).order(ByteOrder.nativeOrder());
    private static IntBuffer cachedVertexInts = cachedVertexBytes.asIntBuffer();

    private RpgViewFoliage() {
    }

    // ------------------------------------------------------------------
    // Per-frame state
    // ------------------------------------------------------------------

    /**
     * Advances every leaf's own opacity for this frame. On the fancy/VBO path
     * the cached cutout layers only receive a visibility-mask edit when a leaf
     * enters or leaves the tracked set; alpha changes themselves never dirty a
     * chunk. (The fallback only marks a section at its representation
     * boundaries.) Called once per frame at the start of
     * {@code RenderGlobal#setupTerrain}, i.e. after {@code orientCamera} has
     * positioned the camera and after {@code ActiveRenderInfo#updateRenderInfo}
     * has recorded its position, but before vanilla rebuilds dirty chunk
     * sections for this frame.
     */
    public static void update(Minecraft mc, float partialTicks) {
        long now = System.nanoTime();
        World world = mc.world;
        EntityPlayer player = mc.player;

        World previousWorld = lastWorld == null ? null : lastWorld.get();
        if (previousWorld != world) {
            // Positions of another world (or of an unloaded one) are
            // meaningless here. The new world builds its chunks from scratch,
            // so there is nothing to restore.
            snapshot = Snapshot.EMPTY;
            clearInPlaceMeshes();
            lastWorld = world == null ? null : new WeakReference<World>(world);
            lastUpdateNanos = now;
        }

        float elapsedSeconds = lastUpdateNanos == 0L
                ? 0.0F : (now - lastUpdateNanos) / 1.0E9F;
        lastUpdateNanos = now;

        if (world == null) {
            if (!snapshot.isEmpty()) {
                snapshot = Snapshot.EMPTY;
            }
            clearInPlaceMeshes();
            return;
        }

        float maxStep = Math.max(0.0F, elapsedSeconds) * ALPHA_UNITS_PER_SECOND;
        if (maxStep > MAX_ALPHA_STEP_PER_FRAME) {
            maxStep = MAX_ALPHA_STEP_PER_FRAME;
        }

        // Positions used by this frame's rendering. Chunk rendering translates
        // each chunk by chunkPosition - interpolatedViewEntity; vertices drawn
        // immediately are therefore translated by -frameView too. The camera
        // origin includes the third person offset, collision shortening and
        // view bobbing. Forge's getCameraPosition() is only the view-space
        // offset from the render view entity, so add that entity's interpolated
        // position through projectViewFromEntity to get world space.
        Entity viewEntity = mc.getRenderViewEntity();
        if (viewEntity == null) {
            viewEntity = player;
        }

        Vec3d camera = null;
        if (viewEntity != null) {
            frameViewX = viewEntity.lastTickPosX + (viewEntity.posX - viewEntity.lastTickPosX) * partialTicks;
            frameViewY = viewEntity.lastTickPosY + (viewEntity.posY - viewEntity.lastTickPosY) * partialTicks;
            frameViewZ = viewEntity.lastTickPosZ + (viewEntity.posZ - viewEntity.lastTickPosZ) * partialTicks;
            camera = ActiveRenderInfo.projectViewFromEntity(viewEntity, partialTicks);
            frameCameraX = camera.x;
            frameCameraY = camera.y;
            frameCameraZ = camera.z;
        }

        boolean active = player != null
                && mc.gameSettings.thirdPersonView == RpgView.VIEW_ID;
        boolean inPlace = isInPlaceSupported();

        Snapshot old = snapshot;

        if (!active) {
            // Do not discard the current opacity when the view is left.
            // Existing leaves simply get the opaque end as their target and
            // keep fading smoothly until the last one is back at 255.
            if (old.isEmpty()) {
                return;
            }

            Snapshot next = releaseAll(world, old, maxStep);
            if (next != old) {
                snapshot = next;
                if (inPlace) {
                    applyInPlaceAlphas(mc, old, next);
                } else {
                    markChanged(mc, old, next);
                }
            } else if (inPlace) {
                // A chunk rebuilt for another reason has fresh alpha=255
                // vertices; reapply our current alpha even when the snapshot
                // itself did not change this frame.
                applyInPlaceAlphas(mc, old, next);
            }
            return;
        }

        if (camera == null) {
            return;
        }

        Vec3d playerEye = player.getPositionEyes(partialTicks);

        Snapshot next = computeActive(world, old, camera, playerEye, maxStep);

        if (next != old) {
            snapshot = next;
        }

        if (inPlace) {
            applyInPlaceAlphas(mc, old, next);
        } else if (next != old) {
            markChanged(mc, old, next);
        }
    }

    /**
     * Updates the per-leaf opacities while the RPG camera is active. Existing
     * tracked leaves keep the hysteresis margin of {@link #RELEASE_DISTANCE}
     * (or are target-selected again when they come back), newly discovered
     * leaves need to be within {@link #FADE_DISTANCE}. Every leaf then moves
     * its own alpha towards the corresponding target by at most
     * {@code maxStep}.
     */
    private static Snapshot computeActive(World world, Snapshot old, Vec3d from, Vec3d to,
                                          float maxStep) {
        Map<BlockPos, LeafState> next = new HashMap<BlockPos, LeafState>();

        // Leaves that were already tracked: continue their transition and
        // decide, using hysteresis, whether their target is still the faded
        // end. This also carries along blocks that are currently fading back
        // to opaque after leaving the region.
        for (Map.Entry<BlockPos, LeafState> entry : old.leaves.entrySet()) {
            BlockPos pos = entry.getKey();

            if (!world.isBlockLoaded(pos, false)) {
                continue;
            }

            if (!isLeafState(world.getBlockState(pos))) {
                continue;
            }

            LeafState previous = entry.getValue();
            double limit = previous.selected ? RELEASE_DISTANCE : FADE_DISTANCE;
            double squared = squaredDistanceToBox(from, to,
                    pos.getX(), pos.getY(), pos.getZ());
            boolean selected = squared <= limit * limit + EPSILON;

            LeafState advanced = advance(previous, selected, maxStep);
            if (keep(advanced)) {
                next.put(pos, advanced);
            }
        }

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

        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        for (int y = y0; y <= y1; ++y) {
            for (int z = z0; z <= z1; ++z) {
                for (int x = x0; x <= x1; ++x) {
                    cursor.setPos(x, y, z);

                    // Already handled above (including its transition state).
                    if (old.leaves.containsKey(cursor)) {
                        continue;
                    }

                    if (!world.isBlockLoaded(cursor, false)) {
                        continue;
                    }

                    IBlockState state = world.getBlockState(cursor);
                    if (!isLeafState(state)) {
                        continue;
                    }

                    if (squaredDistanceToBox(from, to, x, y, z)
                            <= FADE_DISTANCE * FADE_DISTANCE + EPSILON) {
                        // A newly affected leaf starts at full opacity and
                        // takes its first small step towards the faded end on
                        // this very frame.
                        next.put(cursor.toImmutable(), advance(null, true, maxStep));
                    }
                }
            }
        }

        return publish(old, next);
    }

    /**
     * No RPG view is active: every tracked leaf now targets opaque, at the
     * same bounded speed as a normal fade-in. Invalid or unloaded leaves are
     * dropped because there is no mesh left to restore.
     */
    private static Snapshot releaseAll(World world, Snapshot old, float maxStep) {
        Map<BlockPos, LeafState> next = new HashMap<BlockPos, LeafState>();

        for (Map.Entry<BlockPos, LeafState> entry : old.leaves.entrySet()) {
            BlockPos pos = entry.getKey();

            if (!world.isBlockLoaded(pos, false)) {
                continue;
            }

            if (!isLeafState(world.getBlockState(pos))) {
                continue;
            }

            LeafState advanced = advance(entry.getValue(), false, maxStep);
            if (keep(advanced)) {
                next.put(pos, advanced);
            }
        }

        return publish(old, next);
    }

    /**
     * Moves one leaf's own opacity towards its target by at most
     * {@code maxStep}.
     *
     * <p>Opaque-to-faded starts at 255 and ends at 51; the reverse direction
     * starts where the leaf currently is (not at a fixed endpoint), so
     * re-entering the fade region mid-transition continues from the current
     * opacity without a jump. A newly selected leaf is kept strictly below
     * 255 so it is unambiguously in the translucent copy, never at a
     * boundary value where the opaque and translucent copies could be
     * confused.</p>
     */
    private static LeafState advance(LeafState previous, boolean selected, float maxStep) {
        float alpha = previous == null ? (float) OPAQUE_ALPHA : previous.alpha;
        float target = selected ? (float) FADE_ALPHA : (float) OPAQUE_ALPHA;

        if (alpha > target) {
            alpha = Math.max(target, alpha - maxStep);
        } else if (alpha < target) {
            alpha = Math.min(target, alpha + maxStep);
        }

        if (selected && alpha > OPAQUE_ALPHA - 1.0F) {
            // At extremely high frame rates one time-based step can be less
            // than half an alpha unit. Starting at 254 is a single one-unit
            // step and keeps the tracked leaf out of the opaque endpoint.
            alpha = OPAQUE_ALPHA - 1.0F;
        }

        int shown = Math.round(alpha);
        // Snap to the faded endpoint only while fading down. When fading
        // back up from 51 at a very high frame rate a step can be less than
        // half an alpha unit and still round to 51; resetting the float to
        // exactly 51 there would make those small steps accumulate to
        // nothing. While releasing, the fractional value has to survive so
        // that the next frames can carry it past the rounding boundary.
        if (selected && shown <= FADE_ALPHA) {
            alpha = FADE_ALPHA;
        }
        if (alpha > OPAQUE_ALPHA) {
            alpha = OPAQUE_ALPHA;
        }

        return new LeafState(alpha, selected);
    }

    /** @return whether the leaf still needs to be tracked after this step */
    private static boolean keep(LeafState leaf) {
        return leaf.selected || leaf.shownAlpha() < OPAQUE_ALPHA;
    }

    private static Snapshot publish(Snapshot old, Map<BlockPos, LeafState> next) {
        if (next.isEmpty()) {
            return old.isEmpty() ? old : Snapshot.EMPTY;
        }

        if (next.equals(old.leaves)) {
            return old;
        }

        return new Snapshot(Collections.unmodifiableMap(next));
    }

    /**
     * Fallback-only chunk dirtying. Marks sections whose fallback chunk-mesh
     * representation of a leaf changed (opaque -&gt; direct -&gt; baked faded
     * -&gt; direct -&gt; opaque). The primary fancy/VBO path does not use this.
     */
    private static void markChanged(Minecraft mc, Snapshot old, Snapshot next) {
        if (mc.world == null || mc.renderGlobal == null) {
            return;
        }

        Set<BlockPos> changed = new HashSet<BlockPos>();

        for (Map.Entry<BlockPos, LeafState> entry : old.leaves.entrySet()) {
            if (chunkState(next.leaves.get(entry.getKey())) != chunkState(entry.getValue())) {
                changed.add(entry.getKey());
            }
        }

        for (BlockPos pos : next.leaves.keySet()) {
            if (!old.leaves.containsKey(pos)) {
                changed.add(pos);
            }
        }

        for (BlockPos pos : changed) {
            markBlock(mc, pos);
        }
    }

    /** Fallback only: how one leaf is represented in its chunk mesh. */
    private static int chunkState(LeafState leaf) {
        if (leaf == null) {
            return 0;
        }
        return leaf.shownAlpha() == FADE_ALPHA ? 1 : 2;
    }

    private static void markBlock(Minecraft mc, BlockPos pos) {
        if (mc.world == null || mc.renderGlobal == null
                || !mc.world.isBlockLoaded(pos, false)) {
            return;
        }

        mc.renderGlobal.markBlockRangeForRenderUpdate(
                pos.getX(), pos.getY(), pos.getZ(),
                pos.getX(), pos.getY(), pos.getZ());
    }

    // ------------------------------------------------------------------
    // In-place alpha path: vanilla fancy leaves stay in their original
    // cutout-mipped chunk layer. We change the alpha byte of their already
    // baked vertices (and re-upload that layer) instead of rebuilding chunks.
    // ------------------------------------------------------------------

    /**
     * @return whether the fast cached/in-place path is available. It requires
     *         vanilla fancy leaf models and the VBO backend so every leaf's
     *         original cutout-mipped vertices can be cached and reused.
     *         Other configurations keep the direct-transition fallback.
     */
    public static boolean isInPlaceSupported() {
        Minecraft mc = Minecraft.getMinecraft();
        return mc != null && mc.gameSettings != null
                && mc.gameSettings.fancyGraphics
                && OpenGlHelper.useVbo();
    }

    /**
     * Called by the {@code RenderChunk#rebuildChunk} mixin right after one
     * leaf block was tessellated into {@code buffer}. We remember the vertex
     * range in a thread-local builder; {@link #onLeafLayerBuilt} turns all
     * ranges and the complete layer buffer into one immutable {@link LayerMesh}.
     */
    private static void recordLeafRange(BlockPos pos, BlockRenderLayer layer,
                                        int firstVertex, int endVertex) {
        if (layer == null || endVertex <= firstVertex) {
            return;
        }

        MeshKey key = new MeshKey(pos.getX() & ~15, pos.getY() & ~15, pos.getZ() & ~15,
                layer.ordinal());
        Map<MeshKey, MeshBuilder> builders = MESH_BUILDERS.get();
        MeshBuilder builder = builders.get(key);

        if (builder == null) {
            builder = new MeshBuilder();
            builders.put(key, builder);
        }

        builder.add(pos.toImmutable(), firstVertex, endVertex);
    }

    /**
     * Called from {@code RenderChunk#postRenderBlocks} before the freshly
     * built layer is uploaded. Copies the layer's CPU buffer (only for
     * sections that contain leaves) and publishes the leaf-to-vertex ranges.
     * The copy is owned by the main thread afterwards; the worker only reads
     * during construction.
     */
    public static void onLeafLayerBuilt(int sectionX, int sectionY, int sectionZ,
                                        BlockRenderLayer layer, BufferBuilder buffer,
                                        VertexBuffer vertexBuffer) {
        MeshKey key = new MeshKey(sectionX, sectionY, sectionZ, layer.ordinal());
        Map<MeshKey, MeshBuilder> builders = MESH_BUILDERS.get();
        MeshBuilder builder = builders.remove(key);

        if (!isInPlaceSupported() || builder == null || vertexBuffer == null) {
            LayerMesh stale = leafLayerMeshes.remove(key);
            if (stale != null) {
                unregisterRanges(stale);
            }
            return;
        }

        VertexFormat format = buffer.getVertexFormat();
        int intsPerVertex = format.getNextOffset() / 4;
        int colorIntOffset = format.getColorOffset() / 4;
        int vertexCount = buffer.getVertexCount();

        if (vertexCount <= 0 || intsPerVertex <= 0 || colorIntOffset < 0) {
            LayerMesh stale = leafLayerMeshes.remove(key);
            if (stale != null) {
                unregisterRanges(stale);
            }
            return;
        }

        int[] raw = new int[vertexCount * intsPerVertex];
        IntBuffer source = buffer.getByteBuffer().asIntBuffer();
        source.position(0);
        source.get(raw, 0, raw.length);

        LayerMesh mesh = new LayerMesh(key, vertexBuffer, raw, intsPerVertex, colorIntOffset);

        LayerMesh previous = leafLayerMeshes.put(key, mesh);
        if (previous != null) {
            unregisterRanges(previous);
        }

        for (Map.Entry<BlockPos, int[]> entry : builder.ranges.entrySet()) {
            int[] range = entry.getValue();
            LeafRange leafRange = new LeafRange(entry.getKey(), mesh, range[0], range[1]);
            mesh.ranges.put(entry.getKey(), leafRange);
            leafRanges.put(entry.getKey(), leafRange);
        }
    }

    private static void unregisterRanges(LayerMesh mesh) {
        for (LeafRange range : mesh.ranges.values()) {
            leafRanges.remove(range.pos, range);
        }
        mesh.ranges.clear();
    }

    private static void clearInPlaceMeshes() {
        if (leafLayerMeshes.isEmpty() && leafRanges.isEmpty()) {
            return;
        }
        for (LayerMesh mesh : leafLayerMeshes.values()) {
            unregisterRanges(mesh);
        }
        leafLayerMeshes.clear();
        leafRanges.clear();
        dirtyMeshes.clear();
        MESH_BUILDERS.get().clear();
    }

    /**
     * Pushes the current snapshot alpha into the CPU copies of the affected
     * leaf layers and re-uploads exactly those sections. This is the whole
     * per-frame cost of a fade: no chunk tessellation happens here.
     */
    private static void applyInPlaceAlphas(Minecraft mc, Snapshot old, Snapshot next) {
        if (!isInPlaceSupported()) {
            return;
        }

        // The cutout-layer copy is only a visibility mask now: alpha 255 keeps
        // a normal leaf exactly as vanilla, alpha 0 makes the alpha test
        // discard it. A tracked leaf is then drawn with its real alpha by the
        // cached-vertex pass in renderCachedTransitions(). The mask only
        // changes when a leaf enters/leaves the tracked set, not while its
        // shown alpha is changing from frame to frame.
        for (BlockPos pos : old.leaves.keySet()) {
            if (next.leaves.containsKey(pos)) {
                continue;
            }
            LeafRange range = leafRanges.get(pos);
            if (range != null) {
                setRangeAlpha(range, OPAQUE_ALPHA);
            }
        }

        for (BlockPos pos : next.leaves.keySet()) {
            LeafRange range = leafRanges.get(pos);

            if (range == null) {
                // The section has no captured leaf mesh yet (for example the
                // first time the RPG view is used on pre-built chunks). One
                // rebuild captures every leaf in that section; all later
                // alpha changes are handled in place.
                markBlock(mc, pos);
            } else if (range.appliedAlpha != 0) {
                setRangeAlpha(range, 0);
            }
        }

        if (!dirtyMeshes.isEmpty()) {
            for (LayerMesh mesh : dirtyMeshes) {
                mesh.uploadIntBuffer.clear();
                mesh.uploadIntBuffer.put(mesh.raw);
                mesh.uploadBuffer.position(0);
                mesh.uploadBuffer.limit(mesh.raw.length * 4);
                mesh.vertexBuffer.bufferData(mesh.uploadBuffer);
            }
            dirtyMeshes.clear();
        }
    }

    private static void setRangeAlpha(LeafRange range, int alpha) {
        LayerMesh mesh = range.mesh;
        boolean littleEndian = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

        for (int vertex = range.firstVertex; vertex < range.endVertex; ++vertex) {
            int index = vertex * mesh.intsPerVertex + mesh.colorIntOffset;
            int packed = mesh.raw[index];

            if (littleEndian) {
                mesh.raw[index] = (packed & 0x00FFFFFF) | (alpha << 24);
            } else {
                mesh.raw[index] = (packed & 0xFFFFFF00) | (alpha & 255);
            }
        }

        range.appliedAlpha = alpha;
        dirtyMeshes.add(mesh);
    }

    // ------------------------------------------------------------------
    // Queries used by the chunk renderer mixins
    // ------------------------------------------------------------------

    /** @return whether this block state is a leaves block (vanilla or modded) */
    public static boolean isLeafState(IBlockState state) {
        return state != null
                && (state.getBlock() instanceof BlockLeaves || state.getMaterial() == Material.LEAVES);
    }

    /** @return whether this position is tracked (fading or fully faded) right now */
    public static boolean isFaded(BlockPos pos) {
        return snapshot.leaves.containsKey(pos);
    }

    /** @return whether this position is a tracked leaves block */
    public static boolean isFadedLeaf(IBlockState state, BlockPos pos) {
        return isLeafState(state) && isFaded(pos);
    }

    /**
     * @return the vertex alpha currently displayed for this leaf, in
     *         {@code [FADE_ALPHA, OPAQUE_ALPHA]}; 255 for an untracked leaf
     */
    public static int shownAlpha(BlockPos pos) {
        LeafState leaf = snapshot.leaves.get(pos);
        return leaf == null ? OPAQUE_ALPHA : leaf.shownAlpha();
    }

    /** @return how many leaves are currently tracked (fading or fully faded); for diagnostics/tests */
    public static int trackedLeafCount() {
        return snapshot.leaves.size();
    }

    /** @return how many tracked leaves are currently in the per-frame transition (alpha &gt; 51) */
    public static int dynamicLeafCount() {
        return snapshot.dynamicCount;
    }

    /**
     * Replaces the vanilla {@code Block#canRenderInLayer} call in
     * {@code RenderChunk#rebuildChunk}.
     *
     * <p>With fancy graphics + VBO the vanilla layer choice is preserved:
     * leaves stay in CUTOUT_MIPPED and are modified in place. The extra
     * translucent-layer candidate and the direct-draw pass are only the
     * fallback for configurations without the in-place path.</p>
     */
    public static boolean canRenderInLayer(net.minecraft.block.Block block, IBlockState state,
                                           BlockRenderLayer layer) {
        if (isInPlaceSupported()) {
            return block.canRenderInLayer(state, layer);
        }

        if (layer == BlockRenderLayer.TRANSLUCENT && !snapshot.isEmpty() && isLeafState(state)) {
            return true;
        }

        return block.canRenderInLayer(state, layer);
    }

    /**
     * Replaces the vanilla {@code BlockRendererDispatcher#renderBlock} call in
     * {@code RenderChunk#rebuildChunk}.
     *
     * <p>A leaf that has reached the fully faded end is baked into the chunk's
     * translucent layer at {@link #FADE_ALPHA}, so the steady state still
     * costs exactly one normal chunk draw. A leaf whose alpha is still
     * changing (shownAlpha &gt; FADE_ALPHA) is deliberately omitted from all
     * chunk layers and drawn directly with its current alpha every frame by
     * {@link #renderDynamic(Minecraft)}. That is why changing alpha during the
     * transition never rebuilds a chunk mesh. Untracked leaves use the
     * original vanilla render path.</p>
     */
    public static boolean renderChunkBlock(BlockRendererDispatcher dispatcher, IBlockState state,
                                           BlockPos pos, IBlockAccess world, BufferBuilder buffer) {
        if (isInPlaceSupported()) {
            if (!isLeafState(state)) {
                return dispatcher.renderBlock(state, pos, world, buffer);
            }

            int firstVertex = buffer.getVertexCount();
            boolean rendered = dispatcher.renderBlock(state, pos, world, buffer);

            if (rendered) {
                // Keep the exact same vertex data as the vanilla fancy leaf
                // layer. Only remember where this leaf's vertices live; its
                // alpha byte is changed later in place, never in this mesh
                // rebuild.
                recordLeafRange(pos, MinecraftForgeClient.getRenderLayer(),
                        firstVertex, buffer.getVertexCount());
            }

            return rendered;
        }

        if (isLeafState(state)) {
            BlockRenderLayer layer = MinecraftForgeClient.getRenderLayer();
            LeafState leaf = snapshot.leaves.get(pos);

            if (layer == BlockRenderLayer.TRANSLUCENT) {
                if (leaf == null) {
                    // This translucent pass is only offered to leaves by
                    // canRenderInLayer above. Keep the original render for a
                    // modded leaf that really is translucent on its own.
                    if (state.getBlock().canRenderInLayer(state, BlockRenderLayer.TRANSLUCENT)) {
                        return dispatcher.renderBlock(state, pos, world, buffer);
                    }
                    return false;
                }

                if (leaf.shownAlpha() != FADE_ALPHA) {
                    // Mid-transition: the direct pass draws this leaf instead.
                    return false;
                }

                int firstVertex = buffer.getVertexCount();
                boolean rendered = dispatcher.renderBlock(state, pos, world, buffer);

                if (rendered) {
                    applyAlpha(buffer, firstVertex, buffer.getVertexCount(), FADE_ALPHA);
                }

                return rendered;
            }

            if (leaf != null) {
                // Tracked leaves are either baked in the translucent layer or
                // drawn by the direct transition pass; never draw the original
                // opaque copy while one of those copies is in use.
                return false;
            }
        }

        return dispatcher.renderBlock(state, pos, world, buffer);
    }

    /**
     * Draws the leaves that are in the middle of their alpha transition, each
     * with its own current alpha. This is called on the client render thread
     * immediately after the vanilla translucent chunk layer (see
     * {@code MixinRenderGlobalRpgFoliage}), while the block texture, alpha
     * test, blending, depth mask and lightmap state are exactly those used
     * for translucent terrain.
     *
     * <p>Only the transitioning leaves are drawn here. Leaves that have
     * reached {@link #FADE_ALPHA} stay baked in the chunk mesh, so the
     * steady-state path is unchanged and the per-frame work during a
     * transition is a small immediate-mode pass instead of rebuilding the
     * containing chunk sections every frame. The dynamic leaves are sorted
     * far-to-near around the camera and submitted in one draw call.</p>
     */
    public static void renderDynamic(Minecraft mc) {
        Snapshot state = snapshot;

        if (state.dynamicCount == 0 || mc.world == null) {
            return;
        }

        World world = mc.world;
        List<DynamicLeaf> leaves = dynamicLeaves;
        leaves.clear();

        for (Map.Entry<BlockPos, LeafState> entry : state.leaves.entrySet()) {
            LeafState leaf = entry.getValue();
            int alpha = leaf.shownAlpha();

            if (alpha == FADE_ALPHA) {
                // Fully faded leaves are baked in the chunk translucent layer.
                continue;
            }

            BlockPos pos = entry.getKey();
            double dx = pos.getX() + 0.5D - frameCameraX;
            double dy = pos.getY() + 0.5D - frameCameraY;
            double dz = pos.getZ() + 0.5D - frameCameraZ;
            leaves.add(new DynamicLeaf(pos, alpha, dx * dx + dy * dy + dz * dz));
        }

        if (leaves.isEmpty()) {
            return;
        }

        Collections.sort(leaves, FAR_TO_NEAR);

        Tessellator tessellator = Tessellator.getInstance();
        BufferBuilder buffer = tessellator.getBuffer();
        BlockRendererDispatcher dispatcher = mc.getBlockRendererDispatcher();
        BlockRenderLayer previousLayer = MinecraftForgeClient.getRenderLayer();

        buffer.begin(GL11.GL_QUADS, DefaultVertexFormats.BLOCK);
        buffer.setTranslation(-frameViewX, -frameViewY, -frameViewZ);

        try {
            ForgeHooksClient.setRenderLayer(BlockRenderLayer.TRANSLUCENT);

            for (DynamicLeaf leaf : leaves) {
                IBlockState blockState = world.getBlockState(leaf.pos);

                if (!isLeafState(blockState)) {
                    continue;
                }

                int firstVertex = buffer.getVertexCount();
                boolean rendered = dispatcher.renderBlock(blockState, leaf.pos, world, buffer);

                if (rendered) {
                    applyAlpha(buffer, firstVertex, buffer.getVertexCount(), leaf.alpha);
                }
            }
        } finally {
            ForgeHooksClient.setRenderLayer(previousLayer);
            buffer.setTranslation(0.0D, 0.0D, 0.0D);
            leaves.clear();
        }

        tessellator.draw();
    }

    /** Entry point called once per frame after the vanilla translucent terrain layer. */
    public static void renderTransitions(Minecraft mc) {
        if (isInPlaceSupported()) {
            renderCachedTransitions(mc);
        } else {
            renderDynamic(mc);
        }
    }

    /**
     * Fancy/VBO in-place path's transition pass. The tracked leaves' cutout
     * copies have already been masked out (alpha 0). Their vertices, normals,
     * texture coordinates, tint and lightmap are still in the copied original
     * layer, so this method only copies those words into one immediate buffer,
     * patches the three position floats with the view-relative translation and
     * writes each leaf's own alpha. That removes the per-leaf
     * BlockRendererDispatcher work of the fallback pass and, together with the
     * masked cutout copy, removes all chunk rebuilds caused by fading.
     */
    private static void renderCachedTransitions(Minecraft mc) {
        Snapshot state = snapshot;

        if (state.isEmpty() || mc.world == null) {
            return;
        }

        List<DynamicLeaf> leaves = dynamicLeaves;
        leaves.clear();
        long neededInts = 0L;

        for (Map.Entry<BlockPos, LeafState> entry : state.leaves.entrySet()) {
            BlockPos pos = entry.getKey();
            double dx = pos.getX() + 0.5D - frameCameraX;
            double dy = pos.getY() + 0.5D - frameCameraY;
            double dz = pos.getZ() + 0.5D - frameCameraZ;
            DynamicLeaf leaf = new DynamicLeaf(pos, entry.getValue().shownAlpha(),
                    dx * dx + dy * dy + dz * dz);
            leaves.add(leaf);

            LeafRange range = leafRanges.get(pos);
            if (range != null) {
                neededInts += (long) (range.endVertex - range.firstVertex) * range.mesh.intsPerVertex;
            }
        }

        if (leaves.isEmpty() || neededInts <= 0L || neededInts > Integer.MAX_VALUE) {
            leaves.clear();
            return;
        }

        ensureCachedCapacity((int) neededInts);
        Collections.sort(leaves, FAR_TO_NEAR);

        IntBuffer out = cachedVertexInts;
        out.clear();
        boolean littleEndian = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

        for (DynamicLeaf leaf : leaves) {
            LeafRange range = leafRanges.get(leaf.pos);
            if (range == null) {
                // Section has not been captured yet: the opaque cutout copy
                // is still untouched, so do not draw this leaf twice.
                continue;
            }

            LayerMesh mesh = range.mesh;
            double offsetX = (double) mesh.key.x - frameViewX;
            double offsetY = (double) mesh.key.y - frameViewY;
            double offsetZ = (double) mesh.key.z - frameViewZ;
            int intsPerVertex = mesh.intsPerVertex;
            int colorOffset = mesh.colorIntOffset;

            int fullQuadsEnd = range.firstVertex + ((range.endVertex - range.firstVertex) / 4) * 4;

            for (int vertex = range.firstVertex; vertex < fullQuadsEnd; vertex += 4) {
                // Faces between two tracked translucent leaves are interior
                // to the merged translucent volume. Drawing both sides of
                // every such boundary would only add hidden overdraw; an
                // opaque or air neighbour keeps the face.
                if (cullTrackedInteriorFace(mesh, vertex, leaf.pos, state)) {
                    continue;
                }

                for (int v = vertex; v < vertex + 4; ++v) {
                    copyLeafVertex(mesh, v, leaf.alpha, offsetX, offsetY, offsetZ,
                            colorOffset, intsPerVertex, littleEndian, out);
                }
            }

            // Non-quad models (if a modded leaf ever produces them) keep all
            // their vertices; vanilla leaves always fill the quad branch.
            for (int vertex = fullQuadsEnd; vertex < range.endVertex; ++vertex) {
                copyLeafVertex(mesh, vertex, leaf.alpha, offsetX, offsetY, offsetZ,
                        colorOffset, intsPerVertex, littleEndian, out);
            }
        }
        leaves.clear();

        int writtenInts = out.position();
        if (writtenInts == 0) {
            return;
        }

        out.flip();
        cachedVertexBytes.position(0);
        cachedVertexBytes.limit(writtenInts * 4);

        Tessellator tessellator = Tessellator.getInstance();
        BufferBuilder buffer = tessellator.getBuffer();
        buffer.begin(GL11.GL_QUADS, DefaultVertexFormats.BLOCK);
        buffer.putBulkData(cachedVertexBytes);
        tessellator.draw();
    }

    private static void copyLeafVertex(LayerMesh mesh, int vertex, int alpha,
                                       double offsetX, double offsetY, double offsetZ,
                                       int colorOffset, int intsPerVertex, boolean littleEndian,
                                       IntBuffer out) {
        int base = vertex * intsPerVertex;

        for (int k = 0; k < intsPerVertex; ++k) {
            int word = mesh.raw[base + k];

            if (k == 0) {
                word = Float.floatToRawIntBits(
                        (float) (Float.intBitsToFloat(word) + offsetX));
            } else if (k == 1) {
                word = Float.floatToRawIntBits(
                        (float) (Float.intBitsToFloat(word) + offsetY));
            } else if (k == 2) {
                word = Float.floatToRawIntBits(
                        (float) (Float.intBitsToFloat(word) + offsetZ));
            } else if (k == colorOffset) {
                if (littleEndian) {
                    word = (word & 0x00FFFFFF) | (alpha << 24);
                } else {
                    word = (word & 0xFFFFFF00) | (alpha & 255);
                }
            }

            out.put(word);
        }
    }

    /**
     * Vanilla's fancy leaf model draws every side of every leaf block. With
     * transparency, the faces shared by two tracked leaves are internal to
     * the translucent volume; keeping them just re-blends hidden layers.
     * Geometric classification (four vertices on the same block boundary)
     * avoids relying on a model-specific vertex order. Unknown quad shapes
     * are never culled.
     */
    private static boolean cullTrackedInteriorFace(LayerMesh mesh, int quadVertex, BlockPos pos,
                                                    Snapshot state) {
        int intsPerVertex = mesh.intsPerVertex;
        int base = quadVertex * intsPerVertex;
        float x0 = Float.intBitsToFloat(mesh.raw[base]);
        float y0 = Float.intBitsToFloat(mesh.raw[base + 1]);
        float z0 = Float.intBitsToFloat(mesh.raw[base + 2]);

        boolean sameX = true;
        boolean sameY = true;
        boolean sameZ = true;

        for (int v = 1; v < 4; ++v) {
            int off = (quadVertex + v) * intsPerVertex;
            sameX &= Math.abs(Float.intBitsToFloat(mesh.raw[off]) - x0) <= 1.0E-4F;
            sameY &= Math.abs(Float.intBitsToFloat(mesh.raw[off + 1]) - y0) <= 1.0E-4F;
            sameZ &= Math.abs(Float.intBitsToFloat(mesh.raw[off + 2]) - z0) <= 1.0E-4F;
        }

        float localX = pos.getX() - mesh.key.x;
        float localY = pos.getY() - mesh.key.y;
        float localZ = pos.getZ() - mesh.key.z;
        EnumFacing face = null;

        if (sameX) {
            if (Math.abs(x0 - localX) <= 1.0E-4F) {
                face = EnumFacing.WEST;
            } else if (Math.abs(x0 - (localX + 1.0F)) <= 1.0E-4F) {
                face = EnumFacing.EAST;
            }
        } else if (sameY) {
            if (Math.abs(y0 - localY) <= 1.0E-4F) {
                face = EnumFacing.DOWN;
            } else if (Math.abs(y0 - (localY + 1.0F)) <= 1.0E-4F) {
                face = EnumFacing.UP;
            }
        } else if (sameZ) {
            if (Math.abs(z0 - localZ) <= 1.0E-4F) {
                face = EnumFacing.NORTH;
            } else if (Math.abs(z0 - (localZ + 1.0F)) <= 1.0E-4F) {
                face = EnumFacing.SOUTH;
            }
        }

        return face != null && state.leaves.containsKey(pos.offset(face));
    }

    private static void ensureCachedCapacity(int neededInts) {
        if (cachedVertexInts.capacity() >= neededInts) {
            return;
        }

        int capacity = cachedVertexInts.capacity();
        while (capacity < neededInts) {
            capacity = capacity > (Integer.MAX_VALUE / 2) ? neededInts : capacity * 2;
        }

        cachedVertexBytes = ByteBuffer.allocateDirect(capacity * 4).order(ByteOrder.nativeOrder());
        cachedVertexInts = cachedVertexBytes.asIntBuffer();
    }

    /**
     * Replaces {@code IBlockState#isOpaqueCube} inside
     * {@code RenderChunk#rebuildChunk} (the visibility graph update only).
     *
     * <p>With vanilla's fast graphics the leaf block would be an opaque cube
     * and would hide whole chunk sections behind the translucent leaves.
     * Tracked leaves therefore never count as opaque for the visibility
     * graph; the fancy leaf model already reports false here. This includes
     * the short fade-back after leaving the RPG view, while a leaf is still
     * translucent.</p>
     */
    public static boolean isOpaqueForVisibility(IBlockState state) {
        if (isInPlaceSupported()) {
            // Fancy leaves already report false here, so their chunk
            // visibility graph stays valid without rebuilding on alpha change.
            return state.isOpaqueCube();
        }

        if (isLeafState(state) && !snapshot.isEmpty()) {
            return false;
        }

        return state.isOpaqueCube();
    }

    /**
     * Face culling for a tracked leaf (used from the
     * {@code BlockLeaves#shouldSideBeRendered} mixin).
     *
     * <p>Vanilla's fast graphics hide faces between neighbouring leaves because
     * they are opaque cubes. Tracked leaves are translucent and the camera can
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

    /** Immutable state of one tracked leaf. */
    private static final class LeafState {

        /** Current opacity in [51,255], cached in the frame's immutable snapshot. */
        final float alpha;

        /** Whether this leaf currently targets the faded end (hysteresis memory). */
        final boolean selected;

        LeafState(float alpha, boolean selected) {
            this.alpha = alpha;
            this.selected = selected;
        }

        /** The alpha byte actually written into this leaf's vertices. */
        int shownAlpha() {
            int rounded = Math.round(alpha);
            return rounded < FADE_ALPHA ? FADE_ALPHA
                    : rounded > OPAQUE_ALPHA ? OPAQUE_ALPHA : rounded;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof LeafState)) {
                return false;
            }
            LeafState that = (LeafState) other;
            return selected == that.selected
                    && Float.floatToIntBits(alpha) == Float.floatToIntBits(that.alpha);
        }

        @Override
        public int hashCode() {
            return 31 * Float.floatToIntBits(alpha) + (selected ? 1 : 0);
        }
    }

    // ------------------------------------------------------------------
    // In-place alpha data holders
    // ------------------------------------------------------------------

    /** Identifies one render layer of one 16x16x16 chunk section. */
    private static final class MeshKey {
        final int x;
        final int y;
        final int z;
        final int layer;

        MeshKey(int x, int y, int z, int layer) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.layer = layer;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof MeshKey)) {
                return false;
            }
            MeshKey that = (MeshKey) other;
            return x == that.x && y == that.y && z == that.z && layer == that.layer;
        }

        @Override
        public int hashCode() {
            int result = x;
            result = 31 * result + y;
            result = 31 * result + z;
            return 31 * result + layer;
        }
    }

    /** Vertex ranges collected while one chunk section is being rebuilt on a worker thread. */
    private static final class MeshBuilder {
        final Map<BlockPos, int[]> ranges = new HashMap<BlockPos, int[]>();

        void add(BlockPos pos, int firstVertex, int endVertex) {
            int[] range = ranges.get(pos);
            if (range == null) {
                ranges.put(pos, new int[]{firstVertex, endVertex});
            } else {
                range[0] = Math.min(range[0], firstVertex);
                range[1] = Math.max(range[1], endVertex);
            }
        }
    }

    /** One leaf's vertex range inside a layer mesh, plus the alpha currently stored there. */
    private static final class LeafRange {
        final BlockPos pos;
        final LayerMesh mesh;
        final int firstVertex;
        final int endVertex;
        int appliedAlpha = OPAQUE_ALPHA;

        LeafRange(BlockPos pos, LayerMesh mesh, int firstVertex, int endVertex) {
            this.pos = pos;
            this.mesh = mesh;
            this.firstVertex = firstVertex;
            this.endVertex = endVertex;
        }
    }

    /**
     * CPU copy of one freshly built leaf-containing layer. The main thread
     * changes colour words in {@link #raw} and uploads through the original
     * RenderChunk VertexBuffer; geometry and all other data stay untouched.
     */
    private static final class LayerMesh {
        final MeshKey key;
        final VertexBuffer vertexBuffer;
        final int[] raw;
        final int intsPerVertex;
        final int colorIntOffset;
        final ByteBuffer uploadBuffer;
        final IntBuffer uploadIntBuffer;
        final Map<BlockPos, LeafRange> ranges = new HashMap<BlockPos, LeafRange>();

        LayerMesh(MeshKey key, VertexBuffer vertexBuffer, int[] raw,
                  int intsPerVertex, int colorIntOffset) {
            this.key = key;
            this.vertexBuffer = vertexBuffer;
            this.raw = raw;
            this.intsPerVertex = intsPerVertex;
            this.colorIntOffset = colorIntOffset;
            this.uploadBuffer = ByteBuffer.allocateDirect(raw.length * 4).order(ByteOrder.nativeOrder());
            this.uploadIntBuffer = this.uploadBuffer.asIntBuffer();
        }
    }

    /** One leaf to be drawn directly during its alpha transition. */
    private static final class DynamicLeaf {

        final BlockPos pos;
        final int alpha;
        final double distanceSq;

        DynamicLeaf(BlockPos pos, int alpha, double distanceSq) {
            this.pos = pos;
            this.alpha = alpha;
            this.distanceSq = distanceSq;
        }
    }

    /** Immutable map of per-leaf state for one frame. */
    private static final class Snapshot {

        static final Snapshot EMPTY = new Snapshot(Collections.<BlockPos, LeafState>emptyMap());

        final Map<BlockPos, LeafState> leaves;

        /** Number of leaves currently drawn by {@link #renderDynamic(Minecraft)}. */
        final int dynamicCount;

        Snapshot(Map<BlockPos, LeafState> leaves) {
            this.leaves = leaves;
            int count = 0;
            for (LeafState leaf : leaves.values()) {
                if (leaf.shownAlpha() != FADE_ALPHA) {
                    count++;
                }
            }
            this.dynamicCount = count;
        }

        boolean isEmpty() {
            return leaves.isEmpty();
        }
    }
}

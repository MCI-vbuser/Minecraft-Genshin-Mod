package com.vbuser.genshin.tool.movement.benchmark;

import com.vbuser.genshin.tool.movement.RpgView;
import com.vbuser.genshin.tool.movement.RpgViewFoliage;
import net.minecraft.block.BlockLeaves;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.init.Blocks;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.GameRules;
import net.minecraft.world.GameType;
import net.minecraft.world.WorldSettings;
import net.minecraft.world.WorldType;
import net.minecraft.world.WorldServer;
import net.minecraftforge.client.event.GuiOpenEvent;
import net.minecraftforge.client.event.InputUpdateEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import net.minecraftforge.common.MinecraftForge;
import org.lwjgl.opengl.Display;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.BasicStroke;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Reproducible, unattended performance benchmark for the RPG foliage fade.
 *
 * <p>This is a test-only class. It is compiled from {@code src/test} and is
 * registered by {@code Main} only when the client JVM is started with
 * {@code -Dgenshin.foliage.benchmark=true}. The Gradle shortcut is:</p>
 *
 * <pre>
 * gradlew runClient -PrpgFoliageBenchmark
 * </pre>
 *
 * <p>The class creates a fresh void superflat world containing exactly one
 * 20x20x20 cube of non-decaying oak leaves centered at (0, 80, 0). It switches
 * the game to native fullscreen, puts the player in creative flight in RPG
 * view ({@code thirdPersonView == 3}), and then performs one warm-up cycle plus
 * ten measured cycles:</p>
 *
 * <ol>
 *   <li>stay at z=20 (10 blocks outside the cube) for 2 seconds;</li>
 *   <li>fly straight along the cube's center line to z=0 and stop there;</li>
 *   <li>wait until every tracked leaf has reached alpha 51;</li>
 *   <li>hold still for 5 seconds;</li>
 *   <li>turn 180 degrees and fly back to z=20;</li>
 *   <li>wait until every leaf is opaque again and its chunk is restored.</li>
 * </ol>
 *
 * <p>{@link TickEvent.RenderTickEvent} END is recorded for every rendered
 * frame using {@link System#nanoTime()}, so the raw data has frame-duration
 * resolution rather than the one-second F3 counter. Results are written to
 * {@code run/foliage-benchmark/}: {@code raw.csv}, {@code phase_summary.csv},
 * {@code phase_aggregate.csv}, {@code curve.csv}, {@code curve.png},
 * {@code z_curve.csv} and {@code summary.txt}.</p>
 */
@SideOnly(Side.CLIENT)
public final class RpgFoliageBenchmark {

    public static final String ENABLE_PROPERTY = "genshin.foliage.benchmark";

    private static final int MEASURED_REPEATS = 10;
    private static final int WARMUP_CYCLES = 1;

    private static final int LEAF_MIN = -10;
    private static final int LEAF_MAX = 9;          // inclusive, 20 blocks
    private static final int LEAF_MIN_Y = 70;
    private static final int LEAF_MAX_Y = 89;       // 20 blocks, center 80
    private static final double CENTER_EYE_Y = 80.0D;

    private static final double AXIS_X = 0.0D;
    private static final double START_Z = 20.0D;
    private static final double CENTER_Z = 0.0D;
    private static final float FLY_SPEED = 0.05F;

    private static final long BASELINE_NANOS = 2_000_000_000L;
    private static final long HOLD_NANOS = 5_000_000_000L;
    private static final int INITIAL_SETTLE_TICKS = 20;
    private static final int SETTLE_STABLE_TICKS = 3;
    private static final int RECOVER_STABLE_TICKS = 10;

    private static final String BENCHMARK_FOLDER = "foliage-benchmark-void";
    private static final String BENCHMARK_WORLD_NAME = "Foliage Benchmark Void";
    private static final String VOID_PRESET = "3;1*minecraft:air;1;";

    private static final Phase[] MEASURED_PHASES = {
            Phase.BASELINE, Phase.APPROACH, Phase.SETTLE, Phase.HOLD, Phase.RETURN, Phase.RECOVER
    };

    private static final int CURVE_BINS = 12;
    private static final int Z_BINS = 20;

    private enum Phase {
        NONE, BASELINE, APPROACH, SETTLE, HOLD, RETURN, RECOVER
    }

    private enum Stage {
        WAIT_MENU, SETTLE_DISPLAY, WAIT_WORLD, WAIT_PREPARE, WAIT_TELEPORT,
        INITIAL_SETTLE, RUNNING, FINISHED, FAILED
    }

    private final List<FrameSample> samples = new ArrayList<FrameSample>();
    private final List<PhaseSpan> spans = new ArrayList<PhaseSpan>();
    private final StringBuilder report = new StringBuilder();

    private Stage stage = Stage.WAIT_MENU;
    private int stageTicks;
    private int repeatIndex = -1;
    private Phase phase = Phase.NONE;
    private long phaseStartNanos;
    private long benchmarkStartNanos;
    private int phaseStableTicks;
    private long lastFrameNanos;
    private boolean movingForward;
    private boolean serverPrepared;
    private boolean preparationScheduled;

    private boolean originalFullScreen;
    private boolean originalPauseOnLostFocus;
    private boolean originalShowDebugInfo;
    private int originalThirdPersonView;
    private int renderWidth;
    private int renderHeight;

    private boolean finished;
    private boolean shutdownRequested;

    // ------------------------------------------------------------------
    // Forge events
    // ------------------------------------------------------------------

    @net.minecraftforge.fml.common.eventhandler.SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || finished) {
            return;
        }

        try {
            tick();
        } catch (Throwable error) {
            fail(error);
        }
    }

    @net.minecraftforge.fml.common.eventhandler.SubscribeEvent
    public void onRenderTick(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.END || finished) {
            return;
        }

        try {
            sampleFrame();
        } catch (Throwable error) {
            fail(error);
        }
    }

    @net.minecraftforge.fml.common.eventhandler.SubscribeEvent
    public void onGuiOpen(GuiOpenEvent event) {
        // Keep the unattended run from being paused or quit by an accidental
        // Esc / inventory / chat key while the player is being moved. Only
        // benchmark-owned stages are locked down; setup screens (menu, world
        // loading, download terrain, death/other errors) remain untouched.
        if (!finished && event.getGui() != null
                && (stage == Stage.INITIAL_SETTLE || stage == Stage.RUNNING)) {
            event.setCanceled(true);
        }
    }

    @net.minecraftforge.fml.common.eventhandler.SubscribeEvent
    public void onInputUpdate(InputUpdateEvent event) {
        if (finished || stage != Stage.RUNNING && stage != Stage.INITIAL_SETTLE) {
            return;
        }

        // Replace only the movement input. Mouse look / chat and all other
        // controls are untouched; the benchmark window is not meant to be
        // operated while it runs.
        event.getMovementInput().moveForward = movingForward ? 1.0F : 0.0F;
        event.getMovementInput().moveStrafe = 0.0F;
        event.getMovementInput().jump = false;
        event.getMovementInput().sneak = false;
    }

    // ------------------------------------------------------------------
    // State machine (client thread, one client tick)
    // ------------------------------------------------------------------

    private void tick() {
        Minecraft mc = Minecraft.getMinecraft();
        long now = System.nanoTime();

        switch (stage) {
            case WAIT_MENU:
                if (mc.world == null && mc.currentScreen instanceof GuiMainMenu) {
                    beginDisplaySetup(mc);
                    stage = Stage.SETTLE_DISPLAY;
                    stageTicks = 0;
                } else if (++stageTicks > 1200) {
                    throw new IllegalStateException("Main menu was not reached");
                }
                return;

            case SETTLE_DISPLAY:
                if (++stageTicks < 15) {
                    return;
                }
                if (!mc.isFullScreen()) {
                    throw new IllegalStateException("Could not enter fullscreen");
                }
                if (!(mc.currentScreen instanceof GuiMainMenu)) {
                    throw new IllegalStateException("Unexpected screen after fullscreen setup: " + mc.currentScreen);
                }
                launchBenchmarkWorld(mc);
                stage = Stage.WAIT_WORLD;
                stageTicks = 0;
                return;

            case WAIT_WORLD:
                if (mc.world != null && mc.player != null && mc.getIntegratedServer() != null
                        && mc.currentScreen == null) {
                    prepareServer(mc);
                    stage = Stage.WAIT_PREPARE;
                    stageTicks = 0;
                } else if (++stageTicks > 1200) {
                    throw new IllegalStateException("Benchmark world did not load");
                }
                return;

            case WAIT_PREPARE:
                if (serverPrepared) {
                    stage = Stage.WAIT_TELEPORT;
                    stageTicks = 0;
                } else if (++stageTicks > 400) {
                    throw new IllegalStateException("Server preparation task did not finish");
                }
                return;

            case WAIT_TELEPORT:
                if (mc.currentScreen != null || mc.player == null) {
                    return;
                }
                if (isAtStart(mc)) {
                    configureClientPlayer(mc);
                    stage = Stage.INITIAL_SETTLE;
                    stageTicks = 0;
                    log("world ready; void preset layers=" + VOID_PRESET
                            + " cube=" + (LEAF_MAX - LEAF_MIN + 1) + "x" + (LEAF_MAX_Y - LEAF_MIN_Y + 1) + "x"
                            + (LEAF_MAX - LEAF_MIN + 1) + " blocks=" + cubeBlockCount());
                } else if (++stageTicks > 400) {
                    throw new IllegalStateException("Teleport to benchmark start did not arrive");
                }
                return;

            case INITIAL_SETTLE:
                configureClientPlayer(mc);
                if (++stageTicks >= INITIAL_SETTLE_TICKS) {
                    stage = Stage.RUNNING;
                    startRepeat(mc, -1); // warm-up cycle, not measured
                }
                return;

            case RUNNING:
                tickRunning(mc, now);
                return;

            case FINISHED:
            case FAILED:
                if (shutdownRequested) {
                    shutdownRequested = false;
                    mc.shutdown();
                }
                return;

            default:
                throw new IllegalStateException("Unknown benchmark stage " + stage);
        }
    }

    private void beginDisplaySetup(Minecraft mc) {
        GameSettings settings = mc.gameSettings;
        originalFullScreen = mc.isFullScreen();
        originalPauseOnLostFocus = settings.pauseOnLostFocus;
        originalShowDebugInfo = settings.showDebugInfo;
        originalThirdPersonView = settings.thirdPersonView;

        settings.pauseOnLostFocus = false;
        settings.showDebugInfo = false;
        // Enter RPG view before world creation so the first chunk meshes are
        // built in the real benchmark view (and with the foliage renderer
        // active from their very first build).
        settings.thirdPersonView = RpgView.VIEW_ID;
        if (!mc.isFullScreen()) {
            mc.toggleFullscreen();
        }
    }

    private void launchBenchmarkWorld(Minecraft mc) {
        // Only this benchmark-owned save folder is removed, and only while no
        // world is loaded, so every run starts from a genuinely empty world.
        File save = new File(new File(mc.mcDataDir, "saves"), BENCHMARK_FOLDER);
        deleteRecursively(save);

        WorldSettings worldSettings = new WorldSettings(0x5EED1234L, GameType.CREATIVE,
                false, false, WorldType.FLAT)
                .setGeneratorOptions(VOID_PRESET)
                .enableCommands();
        mc.launchIntegratedServer(BENCHMARK_FOLDER, BENCHMARK_WORLD_NAME, worldSettings);

        renderWidth = mc.displayWidth;
        renderHeight = mc.displayHeight;
        log(String.format(Locale.ROOT,
                "config display=%dx%d fullscreen=%s framebuffer=%dx%d renderDistance=%d fancy=%s "
                        + "maxFps=%d ao=%d mipmaps=%d clouds=%d vsync=%s vbo=%s",
                mc.displayWidth, mc.displayHeight, mc.isFullScreen(),
                mc.getFramebuffer().framebufferWidth, mc.getFramebuffer().framebufferHeight,
                mc.gameSettings.renderDistanceChunks, mc.gameSettings.fancyGraphics,
                mc.gameSettings.limitFramerate, mc.gameSettings.ambientOcclusion,
                mc.gameSettings.mipmapLevels, mc.gameSettings.clouds, mc.gameSettings.enableVsync,
                mc.gameSettings.useVbo));
    }

    private void prepareServer(final Minecraft mc) {
        if (preparationScheduled) {
            return;
        }
        preparationScheduled = true;
        final IntegratedServer server = mc.getIntegratedServer();
        if (server == null) {
            throw new IllegalStateException("Integrated server disappeared");
        }

        server.addScheduledTask(new Runnable() {
            @Override
            public void run() {
                try {
                    prepareServerThread(server);
                } finally {
                    serverPrepared = true;
                }
            }
        });
    }

    /** Runs on the integrated server thread. */
    private void prepareServerThread(IntegratedServer server) {
        WorldServer world = server.getWorld(0);
        if (world == null) {
            throw new IllegalStateException("Overworld missing");
        }

        GameRules rules = world.getGameRules();
        rules.setOrCreateGameRule("doDaylightCycle", "false");
        rules.setOrCreateGameRule("doWeatherCycle", "false");
        rules.setOrCreateGameRule("doMobSpawning", "false");
        rules.setOrCreateGameRule("randomTickSpeed", "0");
        world.setWorldTime(6000L);
        world.getWorldInfo().setRaining(false);

        // A FlatGeneratorInfo made from a non-empty layers string containing
        // only a single air layer produces no terrain at all: only the leaves
        // placed here exist in the world.
        IBlockState leaves = Blocks.LEAVES.getDefaultState()
                .withProperty(BlockLeaves.DECAYABLE, Boolean.FALSE);
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        for (int y = LEAF_MIN_Y; y <= LEAF_MAX_Y; ++y) {
            for (int z = LEAF_MIN; z <= LEAF_MAX; ++z) {
                for (int x = LEAF_MIN; x <= LEAF_MAX; ++x) {
                    cursor.setPos(x, y, z);
                    world.setBlockState(cursor, leaves, 3);
                }
            }
        }

        List<EntityPlayerMP> players = server.getPlayerList().getPlayers();
        if (players.isEmpty()) {
            throw new IllegalStateException("Server player not present");
        }

        EntityPlayerMP player = players.get(0);
        player.setGameType(GameType.CREATIVE);
        player.capabilities.isCreativeMode = true;
        player.capabilities.allowFlying = true;
        player.capabilities.isFlying = true;
        player.capabilities.setFlySpeed(FLY_SPEED);
        player.sendPlayerAbilities();
        player.setSprinting(false);
        player.motionX = 0.0D;
        player.motionY = 0.0D;
        player.motionZ = 0.0D;
        player.fallDistance = 0.0F;
        player.onGround = false;
        player.connection.setPlayerLocation(AXIS_X, startFeetY(player.getEyeHeight()), START_Z, 180.0F, 0.0F);
    }

    private static double startFeetY(float eyeHeight) {
        return CENTER_EYE_Y - (double) eyeHeight;
    }

    private boolean isAtStart(Minecraft mc) {
        EntityPlayerSP player = mc.player;
        return player != null
                && Math.abs(player.posX - AXIS_X) < 0.05D
                && Math.abs(player.posZ - START_Z) < 0.25D
                && Math.abs(player.posY - startFeetY(player.getEyeHeight())) < 0.25D;
    }

    private void configureClientPlayer(Minecraft mc) {
        EntityPlayerSP player = mc.player;
        if (player == null) {
            return;
        }

        mc.gameSettings.thirdPersonView = RpgView.VIEW_ID;
        mc.gameSettings.showDebugInfo = false; // keep F3 overlay from polluting frame rate
        player.capabilities.isCreativeMode = true;
        player.capabilities.allowFlying = true;
        player.capabilities.isFlying = true;
        player.capabilities.allowEdit = true;
        player.capabilities.disableDamage = true;
        player.capabilities.setFlySpeed(FLY_SPEED);
        if (player.isSprinting()) {
            player.setSprinting(false);
        }
    }

    private void tickRunning(Minecraft mc, long now) {
        configureClientPlayer(mc);
        EntityPlayerSP player = mc.player;
        if (player == null) {
            throw new IllegalStateException("Client player disappeared during benchmark");
        }

        switch (phase) {
            case BASELINE:
                movingForward = false;
                if (now - phaseStartNanos >= BASELINE_NANOS) {
                    beginApproach(now);
                }
                return;

            case APPROACH:
                if (player.posZ <= CENTER_Z) {
                    stopAt(player, CENTER_Z);
                    enterPhase(Phase.SETTLE, now);
                } else if (now - phaseStartNanos > 20_000_000_000L) {
                    throw new IllegalStateException("Approach timed out at z=" + player.posZ);
                }
                return;

            case SETTLE:
                // All tracked leaves count includes baked (alpha 51) and
                // direct-drawn ones; dynamic == 0 means every one is at 51.
                if (RpgViewFoliage.dynamicLeafCount() == 0 && RpgViewFoliage.trackedLeafCount() > 0) {
                    phaseStableTicks++;
                } else {
                    phaseStableTicks = 0;
                }
                if (phaseStableTicks >= SETTLE_STABLE_TICKS) {
                    enterPhase(Phase.HOLD, now);
                } else if (now - phaseStartNanos > 10_000_000_000L) {
                    throw new IllegalStateException("Leaves did not reach minimum alpha: tracked="
                            + RpgViewFoliage.trackedLeafCount()
                            + " dynamic=" + RpgViewFoliage.dynamicLeafCount());
                }
                return;

            case HOLD:
                if (now - phaseStartNanos >= HOLD_NANOS) {
                    beginReturn(player, now);
                }
                return;

            case RETURN:
                if (player.posZ >= START_Z) {
                    stopAt(player, START_Z);
                    enterPhase(Phase.RECOVER, now);
                } else if (now - phaseStartNanos > 20_000_000_000L) {
                    throw new IllegalStateException("Return flight timed out at z=" + player.posZ);
                }
                return;

            case RECOVER:
                if (RpgViewFoliage.trackedLeafCount() == 0 && RpgViewFoliage.dynamicLeafCount() == 0) {
                    phaseStableTicks++;
                } else {
                    phaseStableTicks = 0;
                }
                if (phaseStableTicks >= RECOVER_STABLE_TICKS) {
                    finishRepeat(mc, now);
                } else if (now - phaseStartNanos > 10_000_000_000L) {
                    throw new IllegalStateException("Leaves did not return to opaque: tracked="
                            + RpgViewFoliage.trackedLeafCount()
                            + " dynamic=" + RpgViewFoliage.dynamicLeafCount());
                }
                return;

            default:
                throw new IllegalStateException("Unexpected phase " + phase);
        }
    }

    private void startRepeat(Minecraft mc, int index) {
        repeatIndex = index;
        phase = Phase.NONE;
        movingForward = false;
        phaseStableTicks = 0;
        if (index < 0 || benchmarkStartNanos == 0L) {
            benchmarkStartNanos = System.nanoTime();
        }

        EntityPlayerSP player = mc.player;
        if (player == null || mc.world == null) {
            throw new IllegalStateException("Player left the benchmark world; run was interrupted (stage=" + stage + ")");
        }
        double y = startFeetY(player.getEyeHeight());
        player.setPosition(AXIS_X, y, START_Z);
        player.lastTickPosX = player.prevPosX = AXIS_X;
        player.lastTickPosY = player.prevPosY = y;
        player.lastTickPosZ = player.prevPosZ = START_Z;
        player.rotationYaw = player.prevRotationYaw = 180.0F;
        player.rotationPitch = player.prevRotationPitch = 0.0F;
        player.motionX = player.motionY = player.motionZ = 0.0D;
        player.moveForward = 0.0F;
        player.moveStrafing = 0.0F;
        player.fallDistance = 0.0F;
        player.onGround = false;
        configureClientPlayer(mc);

        enterPhase(Phase.BASELINE, System.nanoTime());
        if (index >= 0) {
            log("start measured repeat " + (index + 1) + "/" + MEASURED_REPEATS);
        }
    }

    private void beginApproach(long now) {
        Minecraft mc = Minecraft.getMinecraft();
        EntityPlayerSP player = mc.player;
        player.rotationYaw = player.prevRotationYaw = 180.0F;
        player.rotationPitch = player.prevRotationPitch = 0.0F;
        movingForward = true;
        // EntityPlayerSP#travel runs in onLivingUpdate before the walking
        // update copies movementInput.moveForward into this field. Setting
        // the field here avoids a one-tick input delay (and its residual
        // momentum when stopping).
        player.moveForward = 1.0F;
        player.moveStrafing = 0.0F;
        enterPhase(Phase.APPROACH, now);
    }

    private void beginReturn(EntityPlayerSP player, long now) {
        // A clean 180-degree turn at the stopped center point, then fly the
        // same center line back to the starting point.
        player.rotationYaw = player.prevRotationYaw = 0.0F;
        player.rotationPitch = player.prevRotationPitch = 0.0F;
        player.motionX = player.motionY = player.motionZ = 0.0D;
        movingForward = true;
        player.moveForward = 1.0F;
        player.moveStrafing = 0.0F;
        enterPhase(Phase.RETURN, now);
    }

    private void stopAt(EntityPlayerSP player, double z) {
        movingForward = false;
        player.posZ = z;
        player.motionX = 0.0D;
        player.motionY = 0.0D;
        player.motionZ = 0.0D;
        // Clear the immediately used field as well as the input; otherwise
        // travel would accelerate once more on the next tick before the
        // vanilla onUpdateWalkingPlayer copy catches up with our input=0.
        player.moveForward = 0.0F;
        player.moveStrafing = 0.0F;
        if (player.movementInput != null) {
            player.movementInput.moveForward = 0.0F;
            player.movementInput.moveStrafe = 0.0F;
        }
    }

    private void enterPhase(Phase next, long now) {
        if (repeatIndex >= 0 && phase != Phase.NONE) {
            spans.add(new PhaseSpan(repeatIndex, phase, phaseStartNanos, now));
        }
        phase = next;
        phaseStartNanos = now;
        phaseStableTicks = 0;
        // The frame in which a phase changes is intentionally not sampled;
        // every recorded interval is wholly inside one phase.
        lastFrameNanos = 0L;
        if (repeatIndex < 0 && next != Phase.NONE) {
            log("warm-up phase " + next);
        }
    }

    private void finishRepeat(Minecraft mc, long now) {
        if (repeatIndex >= 0) {
            enterPhase(Phase.NONE, now);
            log(String.format(Locale.ROOT, "finished repeat %d/%d (at z=%.3f, tracked=%d)",
                    repeatIndex + 1, MEASURED_REPEATS, mc.player.posZ, RpgViewFoliage.trackedLeafCount()));
        } else {
            phase = Phase.NONE;
        }

        if (repeatIndex >= MEASURED_REPEATS - 1) {
            finishBenchmark(mc, now);
        } else {
            startRepeat(mc, repeatIndex + 1);
        }
    }

    // ------------------------------------------------------------------
    // Fine-grained frame sampling
    // ------------------------------------------------------------------

    private void sampleFrame() {
        if (stage != Stage.RUNNING || repeatIndex < 0 || phase == Phase.NONE) {
            lastFrameNanos = 0L;
            return;
        }

        long now = System.nanoTime();
        long previous = lastFrameNanos;
        lastFrameNanos = now;

        if (previous == 0L) {
            return; // first frame after a phase boundary
        }

        long dt = now - previous;
        if (dt <= 0L) {
            return;
        }

        Minecraft mc = Minecraft.getMinecraft();
        EntityPlayerSP player = mc.player;
        if (player == null) {
            return;
        }

        samples.add(new FrameSample(repeatIndex, phase, now, phaseStartNanos, dt, player.posZ, player.posY,
                player.rotationYaw, RpgViewFoliage.trackedLeafCount(), RpgViewFoliage.dynamicLeafCount()));
    }

    // ------------------------------------------------------------------
    // Completion, statistics, console output and files
    // ------------------------------------------------------------------

    private void finishBenchmark(Minecraft mc, long now) {
        finished = true;
        stage = Stage.FINISHED;
        lastFrameNanos = 0L;

        try {
            File outputDir = new File(mc.mcDataDir, "foliage-benchmark");
            if (!outputDir.isDirectory() && !outputDir.mkdirs()) {
                throw new IllegalStateException("Cannot create " + outputDir);
            }

            log("BENCHMARK COMPLETE: samples=" + samples.size() + " measuredRepeats=" + MEASURED_REPEATS
                    + " warmupCycles=" + WARMUP_CYCLES + " duration="
                    + String.format(Locale.ROOT, "%.2fs", (now - benchmarkStartNanos) / 1.0E9D));

            PhaseStats[][] stats = computePhaseStats();
            writeRawCsv(new File(outputDir, "raw.csv"));
            writePhaseSummaryCsv(new File(outputDir, "phase_summary.csv"), stats);
            writeAggregateAndCurve(outputDir, stats);
            log("output: " + outputDir.getAbsolutePath());
        } catch (Throwable error) {
            error.printStackTrace(System.err);
            log("ERROR while analysing results: " + error);
        } finally {
            restoreSettings(mc);
            appendStoredReport(mc, "summary.txt");
            System.out.flush();
            System.err.flush();
            mc.shutdown();
        }
    }

    private void fail(Throwable error) {
        if (finished) {
            return;
        }
        finished = true;
        stage = Stage.FAILED;
        System.out.println("[FOLIAGE-BENCH] FAILED: " + error);
        error.printStackTrace(System.out);
        try {
            Minecraft mc = Minecraft.getMinecraft();
            restoreSettings(mc);
            if (mc != null && mc.mcDataDir != null) {
                new File(mc.mcDataDir, "foliage-benchmark").mkdirs();
                appendStoredReport(mc, "summary.txt");
            }
        } catch (Throwable ignored) {
            // The original error is the important one.
        }
        System.out.flush();
        System.err.flush();
        try {
            Minecraft.getMinecraft().shutdown();
        } catch (Throwable ignored) {
        }
    }

    private void restoreSettings(Minecraft mc) {
        if (mc == null) {
            return;
        }
        try {
            mc.gameSettings.thirdPersonView = originalThirdPersonView;
            mc.gameSettings.showDebugInfo = originalShowDebugInfo;
            mc.gameSettings.pauseOnLostFocus = originalPauseOnLostFocus;
            if (mc.isFullScreen() != originalFullScreen) {
                mc.toggleFullscreen();
            }
        } catch (Throwable error) {
            System.out.println("[FOLIAGE-BENCH] warning: could not restore video settings: " + error);
        }
    }

    private PhaseStats[][] computePhaseStats() {
        PhaseStats[][] stats = new PhaseStats[MEASURED_REPEATS][Phase.values().length];
        Map<Integer, FrameSample> unused = null; // keep source Java 8 / plain collections readable

        for (PhaseSpan span : spans) {
            if (span.repeat < 0 || span.repeat >= MEASURED_REPEATS) {
                continue;
            }
            List<Long> frameTimes = new ArrayList<Long>();
            for (FrameSample sample : samples) {
                if (sample.repeat == span.repeat && sample.phase == span.phase
                        && sample.timeNanos >= span.startNanos && sample.timeNanos <= span.endNanos) {
                    frameTimes.add(Long.valueOf(sample.frameTimeNanos));
                }
            }
            stats[span.repeat][span.phase.ordinal()] = PhaseStats.from(
                    span, frameTimes);
        }
        return stats;
    }

    private void writeRawCsv(File file) throws Exception {
        PrintWriter out = new PrintWriter(new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8));
        try {
            out.println("repeat,phase,phaseTimeMs,frameTimeMs,fps,z,y,yaw,trackedLeaves,dynamicLeaves");
            for (FrameSample sample : samples) {
                out.printf(Locale.ROOT, "%d,%s,%.4f,%.4f,%.3f,%.5f,%.5f,%.3f,%d,%d%n",
                        sample.repeat + 1, sample.phase, sample.phaseTimeNanos / 1.0E6D,
                        sample.frameTimeNanos / 1.0E6D, sample.instantFps(), sample.z, sample.y,
                        sample.yaw, sample.trackedLeaves, sample.dynamicLeaves);
            }
        } finally {
            out.close();
        }
    }

    private void writePhaseSummaryCsv(File file, PhaseStats[][] stats) throws Exception {
        PrintWriter out = new PrintWriter(new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8));
        try {
            out.println("repeat,phase,frames,durationSec,avgFps,minInstantFps,p50FrameMs,p95FrameMs,p99FrameMs,maxFrameMs");
            for (int r = 0; r < MEASURED_REPEATS; ++r) {
                for (Phase p : MEASURED_PHASES) {
                    PhaseStats s = stats[r][p.ordinal()];
                    if (s == null) {
                        continue;
                    }
                    out.printf(Locale.ROOT, "%d,%s,%d,%.5f,%.3f,%.3f,%.4f,%.4f,%.4f,%.4f%n",
                            r + 1, p, s.frames, s.durationSec, s.avgFps, s.minInstantFps,
                            s.p50FrameMs, s.p95FrameMs, s.p99FrameMs, s.maxFrameMs);
                }
            }
        } finally {
            out.close();
        }
    }

    private void writeAggregateAndCurve(File dir, PhaseStats[][] stats) throws Exception {
        StringBuilder csv = new StringBuilder();
        csv.append("phase,repeats,meanAvgFps,stdAvgFps,minAvgFps,maxAvgFps,meanDurationSec,meanP95FrameMs,meanP99FrameMs,totalFrames\n");
        StringBuilder text = new StringBuilder();

        log("");
        log("Per-repeat average FPS (frame-count / summed frame time)");
        text.append(String.format("%-9s %9s %9s %8s %8s %9s %8s%n",
                "repeat", "baseline", "approach", "settle", "hold", "return", "recover"));
        for (int r = 0; r < MEASURED_REPEATS; ++r) {
            text.append(String.format(Locale.ROOT, "%-9d", r + 1));
            for (Phase p : MEASURED_PHASES) {
                PhaseStats s = stats[r][p.ordinal()];
                text.append(String.format(Locale.ROOT, " %9.1f", s == null ? Double.NaN : s.avgFps));
            }
            text.append(System.lineSeparator());
        }

        text.append(System.lineSeparator());
        text.append(String.format("%-9s %8s %8s %8s %8s %9s %8s %8s%n",
                "phase", "meanFps", "std", "minFps", "maxFps", "avgDurSec", "P95ms", "P99ms"));
        log("Mean of " + MEASURED_REPEATS + " measured repeats");
        for (Phase p : MEASURED_PHASES) {
            double[] fps = new double[MEASURED_REPEATS];
            double duration = 0.0D;
            double p95 = 0.0D;
            double p99 = 0.0D;
            int totalFrames = 0;
            int present = 0;
            for (int r = 0; r < MEASURED_REPEATS; ++r) {
                PhaseStats s = stats[r][p.ordinal()];
                if (s != null) {
                    fps[present++] = s.avgFps;
                    duration += s.durationSec;
                    p95 += s.p95FrameMs;
                    p99 += s.p99FrameMs;
                    totalFrames += s.frames;
                }
            }
            double[] used = Arrays.copyOf(fps, present);
            double mean = mean(used);
            double std = populationStd(used, mean);
            double min = present == 0 ? Double.NaN : Arrays.stream(used).min().orElse(Double.NaN);
            double max = present == 0 ? Double.NaN : Arrays.stream(used).max().orElse(Double.NaN);
            double avgDur = present == 0 ? 0.0D : duration / present;
            double avgP95 = present == 0 ? 0.0D : p95 / present;
            double avgP99 = present == 0 ? 0.0D : p99 / present;

            csv.append(String.format(Locale.ROOT,
                    "%s,%d,%.4f,%.4f,%.4f,%.4f,%.5f,%.5f,%.5f,%d%n",
                    p, present, mean, std, min, max, avgDur, avgP95, avgP99, totalFrames));

            String line = String.format(Locale.ROOT, "%-9s %8.2f %8.2f %8.2f %8.2f %9.3f %8.3f %8.3f",
                    p, mean, std, min, max, avgDur, avgP95, avgP99);
            log(line);
            text.append(line).append(System.lineSeparator());
        }

        writeFile(new File(dir, "phase_aggregate.csv"), csv.toString());

        // ---- mean phase-progress curve, 12 equal-time bins per phase ----
        double[][] binMean = new double[Phase.values().length][CURVE_BINS];
        double[][] binStd = new double[Phase.values().length][CURVE_BINS];
        int[][] binSamples = new int[Phase.values().length][CURVE_BINS];
        Arrays.stream(binMean).forEach(a -> Arrays.fill(a, Double.NaN));
        Arrays.stream(binStd).forEach(a -> Arrays.fill(a, Double.NaN));

        Map<Phase, Double> meanDurations = new EnumMap<Phase, Double>(Phase.class);
        for (Phase p : MEASURED_PHASES) {
            double sum = 0.0D;
            for (int r = 0; r < MEASURED_REPEATS; ++r) {
                sum += stats[r][p.ordinal()] == null ? 0.0D : stats[r][p.ordinal()].durationSec;
            }
            meanDurations.put(p, sum / MEASURED_REPEATS);
        }

        StringBuilder curveCsv = new StringBuilder("phase,bin,progress,meanFps,stdFps,samples,meanFrameMs\n");
        log("");
        log("Mean FPS curve, " + CURVE_BINS + " equal-time bins per phase (10-repeat mean)");
        for (Phase p : MEASURED_PHASES) {
            double[][][] dtNs = new double[MEASURED_REPEATS][CURVE_BINS][1];
            int[][][] count = new int[MEASURED_REPEATS][CURVE_BINS][1];
            for (PhaseSpan span : spans) {
                if (span.repeat < 0 || span.repeat >= MEASURED_REPEATS || span.phase != p) {
                    continue;
                }
                double duration = (double) (span.endNanos - span.startNanos);
                if (duration <= 0.0D) {
                    continue;
                }
                for (FrameSample sample : samples) {
                    if (sample.repeat != span.repeat || sample.phase != p) {
                        continue;
                    }
                    if (sample.timeNanos < span.startNanos || sample.timeNanos > span.endNanos) {
                        continue;
                    }
                    double fraction = (sample.timeNanos - span.startNanos) / duration;
                    int bin = (int) Math.floor(fraction * CURVE_BINS);
                    if (bin < 0) {
                        bin = 0;
                    }
                    if (bin >= CURVE_BINS) {
                        bin = CURVE_BINS - 1;
                    }
                    dtNs[span.repeat][bin][0] += sample.frameTimeNanos;
                    count[span.repeat][bin][0]++;
                }
            }

            double[] means = new double[CURVE_BINS];
            for (int b = 0; b < CURVE_BINS; ++b) {
                double[] perRepeat = new double[MEASURED_REPEATS];
                int present = 0;
                int nSamples = 0;
                for (int r = 0; r < MEASURED_REPEATS; ++r) {
                    if (count[r][b][0] > 0 && dtNs[r][b][0] > 0.0D) {
                        perRepeat[present++] = count[r][b][0] * 1.0E9D / dtNs[r][b][0];
                        nSamples += count[r][b][0];
                    }
                }
                if (present == 0) {
                    means[b] = Double.NaN;
                    continue;
                }
                double[] used = Arrays.copyOf(perRepeat, present);
                means[b] = mean(used);
                double std = populationStd(used, means[b]);
                binMean[p.ordinal()][b] = means[b];
                binStd[p.ordinal()][b] = std;
                binSamples[p.ordinal()][b] = nSamples;
                double avgFrameMs = nSamples == 0 ? Double.NaN
                        : totalDtNs(dtNs, b) / nSamples / 1.0E6D;

                curveCsv.append(String.format(Locale.ROOT, "%s,%d,%.6f,%.4f,%.4f,%d,%.5f%n",
                        p, b, (b + 0.5D) / CURVE_BINS, means[b], std, nSamples, avgFrameMs));
            }

            StringBuilder line = new StringBuilder(String.format(Locale.ROOT, "%-9s", p));
            for (int b = 0; b < CURVE_BINS; ++b) {
                line.append(String.format(Locale.ROOT, " %6.1f", means[b]));
            }
            log(line.toString());
            text.append(line).append(System.lineSeparator());
        }
        writeFile(new File(dir, "curve.csv"), curveCsv.toString());

        // ---- spatial curve: average FPS by player z plane ----
        writeZCurveData(dir, text);

        // ---- report + chart ----
        drawCurve(new File(dir, "curve.png"), stats, binMean, binStd, meanDurations);
        writeFile(new File(dir, "summary.txt"), report.toString());
    }

    private static double totalDtNs(double[][][] dtNs, int bin) {
        double sum = 0.0D;
        for (double[][] row : dtNs) {
            sum += row[bin][0];
        }
        return sum;
    }

    private void writeZCurveData(File dir, StringBuilder text) throws Exception {
        double[][] sumDt = new double[2][Z_BINS + 1];
        int[][] count = new int[2][Z_BINS + 1];
        double[][][] perRepeat = new double[2][MEASURED_REPEATS][Z_BINS + 1];

        for (FrameSample sample : samples) {
            int direction;
            if (sample.phase == Phase.APPROACH) {
                direction = 0;
            } else if (sample.phase == Phase.RETURN) {
                direction = 1;
            } else {
                continue;
            }
            int bin = (int) Math.round(Math.abs(sample.z));
            if (bin < 0) {
                bin = 0;
            }
            if (bin > Z_BINS) {
                bin = Z_BINS;
            }
            perRepeat[direction][sample.repeat][bin] += sample.frameTimeNanos;
            sumDt[direction][bin] += sample.frameTimeNanos;
            count[direction][bin]++;
        }

        StringBuilder csv = new StringBuilder("direction,z,meanFps,stdFps,frames,meanFrameMs\n");
        log("");
        log("Mean FPS by player z position (approach: z 20 -> 0, return: z 0 -> 20)");
        for (int d = 0; d < 2; ++d) {
            String label = d == 0 ? "approach" : "return  ";
            StringBuilder line = new StringBuilder(String.format(Locale.ROOT, "%-9s", label));
            for (int z = 0; z <= Z_BINS; ++z) {
                double[] fps = new double[MEASURED_REPEATS];
                int present = 0;
                for (int r = 0; r < MEASURED_REPEATS; ++r) {
                    double[] counts = new double[1];
                    // perRepeat holds summed dt; a bin's frame count is not
                    // stored separately per repeat, so derive it from raw
                    // samples only for the aggregate FPS below.
                    if (perRepeat[d][r][z] > 0.0D) {
                        // count for a repeat is computed in the helper below
                    }
                }
                // count per repeat/bin from samples (simple; data set is small)
                for (int r = 0; r < MEASURED_REPEATS; ++r) {
                    int rc = 0;
                    double dt = 0.0D;
                    for (FrameSample sample : samples) {
                        if (sample.repeat != r || sample.phase == null) {
                            continue;
                        }
                        boolean dirMatch = (d == 0 && sample.phase == Phase.APPROACH)
                                || (d == 1 && sample.phase == Phase.RETURN);
                        if (!dirMatch) {
                            continue;
                        }
                        int b = (int) Math.round(Math.abs(sample.z));
                        if (b >= 0 && b <= Z_BINS && b == z) {
                            rc++;
                            dt += sample.frameTimeNanos;
                        }
                    }
                    if (rc > 0 && dt > 0.0D) {
                        fps[present++] = rc * 1.0E9D / dt;
                    }
                }
                double m = present == 0 ? Double.NaN : mean(Arrays.copyOf(fps, present));
                double sd = present == 0 ? Double.NaN : populationStd(Arrays.copyOf(fps, present), m);
                csv.append(String.format(Locale.ROOT, "%s,%d,%.4f,%.4f,%d,%.5f%n",
                        d == 0 ? "approach" : "return", z, m, sd, count[d][z],
                        count[d][z] == 0 ? Double.NaN : sumDt[d][z] / count[d][z] / 1.0E6D));
                if (z == 0 || z == Z_BINS || z % 5 == 0) {
                    line.append(String.format(Locale.ROOT, "  z=%d:%.0f", z, m));
                }
            }
            log(line.toString());
            text.append(line).append(System.lineSeparator());
        }
        writeFile(new File(dir, "z_curve.csv"), csv.toString());
    }

    // ------------------------------------------------------------------
    // PNG plot
    // ------------------------------------------------------------------

    private void drawCurve(File file, PhaseStats[][] stats, double[][] binMean, double[][] binStd,
                           Map<Phase, Double> meanDurations) throws Exception {
        int width = 1600;
        int height = 850;
        int left = 105;
        int right = 55;
        int top = 95;
        int bottom = 110;
        int plotW = width - left - right;
        int plotH = height - top - bottom;

        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        g.setColor(new Color(250, 250, 252));
        g.fillRect(0, 0, width, height);
        g.setColor(new Color(30, 35, 45));
        g.setFont(new Font("SansSerif", Font.BOLD, 26));
        g.drawString("RPG foliage fade - rendered frame rate (mean of 10 repeats)", left, 40);
        g.setFont(new Font("SansSerif", Font.PLAIN, 15));
        g.setColor(new Color(75, 82, 95));
        g.drawString(String.format(Locale.ROOT,
                "void world, 20x20x20 oak leaves, creative flight, RPG view 3, fullscreen %dx%d; "
                        + "frame-time sampling with System.nanoTime, no FPS polling",
                renderWidth, renderHeight), left, 66);

        double totalDuration = 0.0D;
        for (Phase p : MEASURED_PHASES) {
            totalDuration += meanDurations.get(p);
        }
        if (totalDuration <= 0.0D) {
            totalDuration = 1.0D;
        }

        double maxFps = 0.0D;
        for (Phase p : MEASURED_PHASES) {
            for (int b = 0; b < CURVE_BINS; ++b) {
                if (!Double.isNaN(binMean[p.ordinal()][b])) {
                    maxFps = Math.max(maxFps, binMean[p.ordinal()][b]);
                }
            }
        }
        if (maxFps <= 0.0D) {
            maxFps = 100.0D;
        }
        double yMax = Math.ceil(maxFps / 20.0D) * 20.0D + 20.0D;

        // Plot background and horizontal grid.
        g.setColor(Color.WHITE);
        g.fillRect(left, top, plotW, plotH);
        g.setFont(new Font("SansSerif", Font.PLAIN, 14));
        for (int i = 0; i <= 5; ++i) {
            double value = yMax * i / 5.0D;
            int y = top + plotH - (int) Math.round(value / yMax * plotH);
            g.setColor(new Color(225, 229, 235));
            g.drawLine(left, y, left + plotW, y);
            g.setColor(new Color(70, 75, 85));
            String label = String.format(Locale.ROOT, "%.0f", value);
            g.drawString(label, left - 12 - g.getFontMetrics().stringWidth(label), y + 5);
        }
        g.setColor(new Color(70, 75, 85));
        g.drawString("FPS", 22, top - 12);
        g.drawString("phase progress", left + plotW / 2 - 45, top + plotH + 82);

        // Alternating phase bands, boundary labels and the mean curve.
        double x = left;
        double[] centers = new double[MEASURED_PHASES.length];
        int[][] binX = new int[MEASURED_PHASES.length][CURVE_BINS];
        for (int pi = 0; pi < MEASURED_PHASES.length; ++pi) {
            Phase p = MEASURED_PHASES[pi];
            double fraction = meanDurations.get(p) / totalDuration;
            double segment = fraction * plotW;
            if (pi % 2 == 0) {
                g.setColor(new Color(242, 247, 252));
                g.fillRect((int) Math.round(x), top, (int) Math.round(segment), plotH);
            }
            centers[pi] = x + segment / 2.0D;
            for (int b = 0; b < CURVE_BINS; ++b) {
                binX[pi][b] = (int) Math.round(x + segment * (b + 0.5D) / CURVE_BINS);
            }
            x += segment;
        }

        // Error band (mean +/- 1 std) and the mean curve, segment by segment.
        for (int pi = 0; pi < MEASURED_PHASES.length; ++pi) {
            Phase p = MEASURED_PHASES[pi];
            Path2D line = new Path2D.Double();
            Path2D band = new Path2D.Double();
            boolean started = false;
            for (int b = 0; b < CURVE_BINS; ++b) {
                double m = binMean[p.ordinal()][b];
                if (Double.isNaN(m)) {
                    continue;
                }
                double sd = binStd[p.ordinal()][b];
                double ym = top + plotH - m / yMax * plotH;
                double up = top + plotH - Math.min(yMax, m + sd) / yMax * plotH;
                double lo = top + plotH - Math.max(0.0D, m - sd) / yMax * plotH;
                if (!started) {
                    line.moveTo(binX[pi][b], ym);
                    band.moveTo(binX[pi][b], up);
                    started = true;
                } else {
                    line.lineTo(binX[pi][b], ym);
                }
                if (started) {
                    // build band polygon separately below
                }
            }
            // Band: top edge forward, bottom edge backward.
            Path2D bandPoly = new Path2D.Double();
            boolean first = true;
            for (int b = 0; b < CURVE_BINS; ++b) {
                double m = binMean[p.ordinal()][b];
                if (Double.isNaN(m)) {
                    continue;
                }
                double up = top + plotH - Math.min(yMax, m + binStd[p.ordinal()][b]) / yMax * plotH;
                if (first) {
                    bandPoly.moveTo(binX[pi][b], up);
                    first = false;
                } else {
                    bandPoly.lineTo(binX[pi][b], up);
                }
            }
            for (int b = CURVE_BINS - 1; b >= 0; --b) {
                double m = binMean[p.ordinal()][b];
                if (Double.isNaN(m)) {
                    continue;
                }
                double lo = top + plotH - Math.max(0.0D, m - binStd[p.ordinal()][b]) / yMax * plotH;
                bandPoly.lineTo(binX[pi][b], lo);
            }
            if (first) {
                continue;
            }
            bandPoly.closePath();
            g.setColor(new Color(60, 130, 210, 38));
            g.fill(bandPoly);
            g.setColor(new Color(25, 105, 195));
            g.setStroke(new BasicStroke(3.2F, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.draw(line);
            g.setStroke(new BasicStroke(1.0F));
        }

        // Phase separators and labels.
        x = left;
        g.setFont(new Font("SansSerif", Font.BOLD, 15));
        for (int pi = 0; pi < MEASURED_PHASES.length; ++pi) {
            Phase p = MEASURED_PHASES[pi];
            double fraction = meanDurations.get(p) / totalDuration;
            double segment = fraction * plotW;
            if (pi > 0) {
                g.setColor(new Color(150, 160, 175));
                g.drawLine((int) Math.round(x), top, (int) Math.round(x), top + plotH);
            }
            g.setColor(new Color(35, 45, 60));
            String label = p + String.format(Locale.ROOT, " %.2fs", meanDurations.get(p));
            g.drawString(label, (int) Math.round(x + segment / 2.0D - g.getFontMetrics().stringWidth(label) / 2.0D),
                    top + plotH + 28);
            x += segment;
        }

        g.setColor(new Color(150, 160, 175));
        g.drawRect(left, top, plotW, plotH);

        // Mark the minimum bin and annotate it.
        double lowest = Double.POSITIVE_INFINITY;
        int lowPi = -1;
        int lowBin = -1;
        for (int pi = 0; pi < MEASURED_PHASES.length; ++pi) {
            for (int b = 0; b < CURVE_BINS; ++b) {
                double m = binMean[MEASURED_PHASES[pi].ordinal()][b];
                if (!Double.isNaN(m) && m < lowest) {
                    lowest = m;
                    lowPi = pi;
                    lowBin = b;
                }
            }
        }
        if (lowPi >= 0) {
            int px = binX[lowPi][lowBin];
            int py = top + plotH - (int) Math.round(lowest / yMax * plotH);
            g.setColor(new Color(205, 55, 45));
            g.fillOval(px - 5, py - 5, 10, 10);
            g.setFont(new Font("SansSerif", Font.BOLD, 14));
            String label = String.format(Locale.ROOT, "lowest bin %.1f FPS", lowest);
            int lx = Math.min(width - g.getFontMetrics().stringWidth(label) - 20, Math.max(left + 4, px - 70));
            int ly = Math.max(top + 20, py - 14);
            g.drawString(label, lx, ly);
        }

        g.setColor(new Color(90, 95, 108));
        g.setFont(new Font("SansSerif", Font.PLAIN, 12));
        g.drawString("Shaded band: +/-1 standard deviation across repeats. Raw per-frame data: raw.csv.",
                left, height - 18);

        g.dispose();
        ImageIO.write(image, "png", file);
    }

    private static void appendStoredReport(Minecraft mc, String name) {
        // report already written in the normal path; in failure cases just
        // make sure the printed lines survive in a file.
        if (mc == null || mc.mcDataDir == null) {
            return;
        }
        try {
            File dir = new File(mc.mcDataDir, "foliage-benchmark");
            dir.mkdirs();
            File file = new File(dir, name);
            if (!file.exists()) {
                PrintWriter out = new PrintWriter(new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8));
                try {
                    out.print(accumulatedReport);
                } finally {
                    out.close();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static volatile String accumulatedReport = "";

    private void log(String line) {
        System.out.println("[FOLIAGE-BENCH] " + line);
        report.append(line).append(System.lineSeparator());
        accumulatedReport = report.toString();
    }

    private static void writeFile(File file, String text) throws Exception {
        PrintWriter out = new PrintWriter(new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8));
        try {
            out.print(text);
        } finally {
            out.close();
        }
    }

    private static double mean(double[] values) {
        if (values.length == 0) {
            return Double.NaN;
        }
        double sum = 0.0D;
        for (double value : values) {
            sum += value;
        }
        return sum / values.length;
    }

    private static double populationStd(double[] values, double mean) {
        if (values.length <= 1) {
            return 0.0D;
        }
        double sum = 0.0D;
        for (double value : values) {
            double d = value - mean;
            sum += d * d;
        }
        return Math.sqrt(sum / values.length);
    }

    private static int cubeBlockCount() {
        return (LEAF_MAX - LEAF_MIN + 1) * (LEAF_MAX_Y - LEAF_MIN_Y + 1) * (LEAF_MAX - LEAF_MIN + 1);
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        if (!file.delete()) {
            throw new IllegalStateException("Could not delete benchmark save: " + file);
        }
    }

    // ------------------------------------------------------------------
    // Data holders
    // ------------------------------------------------------------------

    private static final class FrameSample {
        final int repeat;
        final Phase phase;
        final long timeNanos;
        final long phaseTimeNanos;
        final long frameTimeNanos;
        final double z;
        final double y;
        final float yaw;
        final int trackedLeaves;
        final int dynamicLeaves;

        FrameSample(int repeat, Phase phase, long timeNanos, long phaseStartNanos, long frameTimeNanos,
                    double z, double y, float yaw, int trackedLeaves, int dynamicLeaves) {
            this.repeat = repeat;
            this.phase = phase;
            this.timeNanos = timeNanos;
            this.phaseTimeNanos = timeNanos - phaseStartNanos;
            this.frameTimeNanos = frameTimeNanos;
            this.z = z;
            this.y = y;
            this.yaw = yaw;
            this.trackedLeaves = trackedLeaves;
            this.dynamicLeaves = dynamicLeaves;
        }

        double instantFps() {
            return frameTimeNanos <= 0L ? Double.NaN : 1.0E9D / frameTimeNanos;
        }
    }

    private static final class PhaseSpan {
        final int repeat;
        final Phase phase;
        final long startNanos;
        final long endNanos;

        PhaseSpan(int repeat, Phase phase, long startNanos, long endNanos) {
            this.repeat = repeat;
            this.phase = phase;
            this.startNanos = startNanos;
            this.endNanos = endNanos;
        }
    }

    private static final class PhaseStats {
        final int frames;
        final double durationSec;
        final double avgFps;
        final double minInstantFps;
        final double p50FrameMs;
        final double p95FrameMs;
        final double p99FrameMs;
        final double maxFrameMs;

        PhaseStats(int frames, double durationSec, double avgFps, double minInstantFps,
                   double p50FrameMs, double p95FrameMs, double p99FrameMs, double maxFrameMs) {
            this.frames = frames;
            this.durationSec = durationSec;
            this.avgFps = avgFps;
            this.minInstantFps = minInstantFps;
            this.p50FrameMs = p50FrameMs;
            this.p95FrameMs = p95FrameMs;
            this.p99FrameMs = p99FrameMs;
            this.maxFrameMs = maxFrameMs;
        }

        static PhaseStats from(PhaseSpan span, List<Long> frameTimesNs) {
            int n = frameTimesNs.size();
            double durationSec = (span.endNanos - span.startNanos) / 1.0E9D;
            if (n == 0) {
                return new PhaseStats(0, durationSec, Double.NaN, Double.NaN,
                        Double.NaN, Double.NaN, Double.NaN, Double.NaN);
            }
            long[] sorted = new long[n];
            long sum = 0L;
            for (int i = 0; i < n; ++i) {
                sorted[i] = frameTimesNs.get(i).longValue();
                sum += sorted[i];
            }
            Arrays.sort(sorted);
            double avgFps = n * 1.0E9D / sum;
            double minInstantFps = 1.0E9D / sorted[n - 1];
            return new PhaseStats(n, durationSec, avgFps, minInstantFps,
                    sorted[percentile(n, 0.50D)] / 1.0E6D,
                    sorted[percentile(n, 0.95D)] / 1.0E6D,
                    sorted[percentile(n, 0.99D)] / 1.0E6D,
                    sorted[n - 1] / 1.0E6D);
        }

        private static int percentile(int n, double p) {
            int index = (int) Math.ceil(p * n) - 1;
            return Math.max(0, Math.min(n - 1, index));
        }
    }
}

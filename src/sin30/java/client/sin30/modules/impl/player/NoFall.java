package client.sin30.modules.impl.player;

import com.mojang.blaze3d.platform.InputConstants;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerGamePacketListener;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import client.sin30.event.EventTarget;
import client.sin30.event.impl.KeyEvent;
import client.sin30.event.impl.MotionEvent;
import client.sin30.event.impl.PacketEvent;
import client.sin30.event.impl.StrafeEvent;
import client.sin30.event.impl.TickEvent;
import client.sin30.modules.Category;
import client.sin30.modules.Module;
import client.sin30.modules.impl.movement.Scaffold;
import client.sin30.settings.impl.BooleanSetting;
import client.sin30.settings.impl.ModeSetting;
import client.sin30.utils.misc.ChatUtil;
import client.sin30.utils.misc.PacketUtil;
import client.sin30.utils.game.ItemUtil;
import client.sin30.utils.misc.PlatformApi;

/** Sin30 6.9.5 inspired NoFall modes adapted to Minecraft 1.20.1 packets. */
public final class NoFall extends Module {
    public static NoFall INSTANCE;
    private static final int DEBUG_RESULT_WAIT_TICKS = 12;
    /*
     * Grim can emit a correction burst (teleport confirmation, grounding
     * correction, then one or more simulation corrections).  There is no
     * protocol-level "third correction" boundary, so the client must keep
     * the handshake alive until the stream goes quiet instead of dropping
     * packet four and later.
     */
    private static final int GRIM_AC_SETTLE_TICKS = 12;

    private final ModeSetting mode = new ModeSetting("Mode", "GrimAC").withDefault("GrimAC");
    private final BooleanSetting debugger = new BooleanSetting("Debugger", false);

    private boolean grimAcWaitingResponse;
    private boolean grimAcApplyOffset;
    private int grimAcPendingOffsets;
    private int grimAcTicks;
    private boolean grimAcSettling;
    private int grimAcCorrectionCount;
    private int grimAcSettleTicks;
    private boolean grimAcLandingComplete;
    private boolean grimAcJumpArmed;
    private boolean grimAcJumpWasDown;
    private boolean grimAcLandingSeen;
    private int grimAcJumpTicks;
    private final Object debugLogLock = new Object();
    private BufferedWriter debugLogWriter;
    private Path debugLogPath;
    private boolean debugLogFailureReported;
    private long debugFallSequence;
    private long debugFallId;
    private boolean debugFallActive;
    private boolean debugFallQualified;
    private float debugPeakFallDistance;
    private double debugFallStartY;
    private boolean debugWasEnabled;
    private float debugFallStartHealth;
    private boolean debugPendingLanding;
    private int debugLandingWaitTicks;
    private long debugPendingFallId;
    private float debugPendingPeak;
    private float debugPendingStartHealth;
    private String debugPendingMode;

    private float trackedFallDistance;
    private double lastY;
    private final String activeMode = "GrimAC";

    public NoFall() { super("NoFall", Category.PLAYER); INSTANCE = this; }
    public static boolean ownsPositionCorrection() {
        NoFall n = INSTANCE;
        return n != null && n.isEnabled() && (n.grimAcWaitingResponse || n.grimAcSettling
                || n.grimAcApplyOffset || n.grimAcPendingOffsets > 0);
    }
    @Override public void onEnable() { reset(); lastY = mc.player == null ? 0 : mc.player.getY(); }
    @Override public void onDisable() { reset(); closeDebugLog(); }
    private void reset() {
        restoreGrimAcJump();
        grimAcWaitingResponse = grimAcSettling = grimAcApplyOffset = grimAcLandingComplete = false;
        grimAcPendingOffsets = grimAcTicks = grimAcCorrectionCount = grimAcSettleTicks = 0;
        trackedFallDistance = 0;
        debugFallActive = debugPendingLanding = false;
    }
    @EventTarget public void onWorldChange(client.sin30.event.impl.WorldChangeEvent event) { reset(); closeDebugLog(); }
    @EventTarget public void onDisconnect(client.sin30.event.impl.DisconnectEvent event) { reset(); closeDebugLog(); }
    @EventTarget public void onTick(TickEvent event) {
        if (mc.player == null || mc.level == null) return;
        if (debugWasEnabled && !debugger.getValue()) { debugCloseFall("DEBUGGER_DISABLED"); closeDebugLog(); }
        debugWasEnabled = debugger.getValue();
        updateFallDistance(); debugObserveFall(); debugUpdateLandingResult();
        updateGrimAcTimeout(); updateGrimAcJump();
    }
    @EventTarget public void onMotion(MotionEvent event) {
        if (mc.player == null || mc.level == null || !canProtect()) return;
        debugMotion("BEFORE", event); handleGrimAc(event); debugMotion("AFTER", event);
    }
    @EventTarget(value = 0) public void onReceive(client.sin30.event.impl.ReceivePacketEvent event) {
        if (event.isCancelled() || mc.player == null) return;
        if (event.getPacket() instanceof ClientboundPlayerPositionPacket && (grimAcWaitingResponse || grimAcSettling)) {
            grimAcPendingOffsets++; grimAcApplyOffset = true; grimAcTicks = 0;
            grimAcSettling = true; grimAcSettleTicks = 0;
            debugLog("POSITION_CORRECTION_RECEIVED", "pending=" + grimAcPendingOffsets);
        }
    }
    @EventTarget public void onPacket(PacketEvent event) {
        if (event.isIncoming() || event.isCancelled() || mc.player == null) return;
        if ((grimAcApplyOffset || grimAcPendingOffsets > 0)
                && event.getPacket() instanceof ServerboundMovePlayerPacket movement) {
            event.setCancelled(true);
            if (grimAcPendingOffsets > 0) grimAcPendingOffsets--;
            grimAcApplyOffset = grimAcPendingOffsets > 0;
            grimAcWaitingResponse = false; grimAcSettling = true;
            grimAcSettleTicks = 0; grimAcCorrectionCount++;
            PacketUtil.sendQueued(new ServerboundMovePlayerPacket.PosRot(
                    movement.getX(mc.player.getX()), movement.getY(mc.player.getY()) + 1.0E-9,
                    movement.getZ(mc.player.getZ()), movement.getYRot(mc.player.getYRot()),
                    movement.getXRot(mc.player.getXRot()), movement.isOnGround()));
            debugLog("EPSILON_APPLIED", "path=packet offset=1.0E-9");
        }
    }
    private String debugSnapshot() {
        return "waiting=" + grimAcWaitingResponse + " settling=" + grimAcSettling
                + " pending=" + grimAcPendingOffsets + " fall=" + trackedFallDistance;
    }
    private void updateFallDistance() {
        double y = mc.player.getY();
        if (!canProtect() || mc.player.onGround() || mc.player.getDeltaMovement().y > 0.0) {
            trackedFallDistance = 0.0f;
        } else if (y < lastY) {
            trackedFallDistance += (float) (lastY - y);
        }
        lastY = y;
    }

    private void handleGrimAc(MotionEvent event) {
        if (!event.isPre()) {
            return;
        }

        // Apply the epsilon exactly once, on the first movement frame after
        // the server's position response.  It is deliberately not accumulated
        // in the player position, so the client does not visibly drift.
        if (grimAcApplyOffset || grimAcPendingOffsets > 0) {
            debugLog("EPSILON_APPLIED", "offset=1.0E-9 eventYBefore=" + event.getY());
            event.setY(event.getY() + 1.0E-9);
            if (grimAcPendingOffsets > 0) {
                grimAcPendingOffsets--;
            }
            grimAcApplyOffset = grimAcPendingOffsets > 0;
            grimAcWaitingResponse = false;
            grimAcTicks = 0;
            grimAcSettling = true;
            grimAcCorrectionCount++;
            grimAcSettleTicks = 0;
            clearFallDistance();
            return;
        }

        if (mc.isSingleplayer() || mc.player.onGround()
                || mc.player.getDeltaMovement().y >= 0.0 || !canProtect()) {
            return;
        }

        if (grimAcWaitingResponse || grimAcSettling || mc.player.fallDistance <= 3.0f
                && trackedFallDistance <= 3.0f) {
            return;
        }

        // Keep the request on the landing edge rather than sending it while
        // the player is still far above the ground.  This mirrors the
        // server-side fall transition that GrimAC observes.
        double predictedY = event.getY() + mc.player.getDeltaMovement().y;
        boolean predictedSolid = isSolidAt(event.getX(), predictedY, event.getZ());
        boolean nearGround = !predictedSolid && hasGroundBelow(2);
        if (!predictedSolid && !nearGround) {
            debugLog("GRIMAC_PREDICTION_MISS", "predictedY=" + predictedY
                    + " predictedBlock=" + debugBlock(BlockPos.containing(event.getX(), predictedY, event.getZ())));
            return;
        }

        grimAcWaitingResponse = true;
        grimAcTicks = 0;
        debugLog("FLY_PACKET_SENT", "predictedY=" + predictedY
                + " nearGround=" + nearGround
                + " predictedBlock=" + debugBlock(BlockPos.containing(event.getX(), predictedY, event.getZ())));
        PacketUtil.sendQueued(new ServerboundPlayerCommandPacket(
                mc.player, ServerboundPlayerCommandPacket.Action.START_FALL_FLYING));
        armGrimAcJump();
    }

    private void updateGrimAcTimeout() {
        if (grimAcWaitingResponse) {
            // Keep the initial handshake alive after the local landing jump.
            // The first correction may arrive during the upward part of that
            // same jump.
            if (++grimAcTicks > 12) {
                debugLog("TIMEOUT", "reason=grimAcResponse ticks=" + grimAcTicks);
                grimAcWaitingResponse = false;
                grimAcApplyOffset = false;
                grimAcPendingOffsets = 0;
                grimAcTicks = 0;
                grimAcSettling = false;
                grimAcCorrectionCount = 0;
                grimAcSettleTicks = 0;
                grimAcLandingComplete = false;
                restoreGrimAcJump();
            }
            return;
        }
        if (!grimAcSettling) return;
        if (grimAcApplyOffset || grimAcPendingOffsets > 0) {
            grimAcSettleTicks = 0;
            return;
        }
        if (++grimAcSettleTicks >= GRIM_AC_SETTLE_TICKS) {
            debugLog("SETTLE_COMPLETE", "corrections=" + grimAcCorrectionCount
                    + " settleTicks=" + grimAcSettleTicks);
            grimAcSettling = false;
            grimAcCorrectionCount = 0;
            grimAcPendingOffsets = 0;
            grimAcSettleTicks = 0;
            grimAcLandingComplete = false;
        }
    }

    private void armGrimAcJump() {
        if (mc.options == null || mc.getWindow() == null || grimAcJumpArmed) return;
        grimAcJumpWasDown = InputConstants.isKeyDown(
                mc.getWindow().getWindow(), PlatformApi.key(mc.options.keyJump).getValue());
        grimAcJumpArmed = true;
        grimAcJumpTicks = 0;
        debugLog("JUMP_ARMED", "wasDown=" + grimAcJumpWasDown);
        mc.options.keyJump.setDown(true);
    }

    private void updateGrimAcJump() {
        if (!grimAcJumpArmed || mc.options == null || mc.player == null) return;
        grimAcJumpTicks++;
        debugLog("JUMP_TICK", "jumpTicks=" + grimAcJumpTicks
                + " onGround=" + mc.player.onGround()
                + " motionY=" + mc.player.getDeltaMovement().y);
        if (mc.player.onGround()) {
            if (grimAcLandingSeen) {
                restoreGrimAcJump();
                return;
            }
            grimAcLandingSeen = true;
            grimAcLandingComplete = true;
            // Trigger exactly one vanilla jump on the first grounded tick.
            // This preserves the normal jump physics while making the landing
            // transition deterministic instead of relying on key timing.
            debugLog("AUTO_JUMP", "action=jumpFromGround");
            mc.player.jumpFromGround();
            restoreGrimAcJump();
            return;
        }
        if (grimAcLandingSeen || mc.player.getDeltaMovement().y > 0.1 || grimAcJumpTicks > 8) {
            restoreGrimAcJump();
        } else {
            mc.options.keyJump.setDown(true);
        }
    }

    private void restoreGrimAcJump() {
        if (!grimAcJumpArmed) return;
        grimAcJumpArmed = false;
        grimAcLandingSeen = false;
        grimAcJumpTicks = 0;
        if (mc.options != null && mc.getWindow() != null) {
            mc.options.keyJump.setDown(grimAcJumpWasDown);
        }
    }

    private void clearFallDistance() {
        trackedFallDistance = 0.0f;
        mc.player.fallDistance = 0.0f;
    }

    private boolean canProtect() {
        return !mc.player.getAbilities().flying && !mc.player.isFallFlying()
                && !mc.player.isInWaterRainOrBubble() && !mc.player.isInLava()
                && !mc.player.onClimbable() && !mc.player.isPassenger();
    }

    private boolean isSolidAt(double x, double y, double z) {
        BlockPos pos = BlockPos.containing(x, y, z);
        return !mc.level.getBlockState(pos).getCollisionShape(mc.level, pos).isEmpty();
    }

    private boolean hasGroundBelow(int maxDepth) {
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        int minY = mc.level.getMinBuildHeight();
        int startY = (int) Math.floor(mc.player.getY());
        int endY = Math.max(minY, startY - maxDepth);
        for (int y = startY - 1; y >= endY; y--) {
            cursor.set(mc.player.getX(), y, mc.player.getZ());
            if (!mc.level.getBlockState(cursor).getCollisionShape(mc.level, cursor).isEmpty()) return true;
        }
        return false;
    }

    private void debugObserveFall() {
        if (!debugger.getValue() || mc.player == null || mc.level == null) return;
        boolean descending = !mc.player.onGround()
                && mc.player.getDeltaMovement().y < 0.0
                && canProtect();
        float verticalDrop = debugFallActive
                ? (float) Math.max(0.0, debugFallStartY - mc.player.getY()) : 0.0f;
        float distance = Math.max(Math.max(mc.player.fallDistance, trackedFallDistance), verticalDrop);
        if (!debugFallActive && descending) {
            debugFallActive = true;
            debugFallQualified = false;
            debugFallId = ++debugFallSequence;
            debugPeakFallDistance = distance;
            debugFallStartY = mc.player.getY();
            debugFallStartHealth = mc.player.getHealth();
        }
        if (!debugFallActive) return;
        verticalDrop = (float) Math.max(0.0, debugFallStartY - mc.player.getY());
        distance = Math.max(Math.max(mc.player.fallDistance, trackedFallDistance), verticalDrop);
        debugPeakFallDistance = Math.max(debugPeakFallDistance, distance);
        if (!debugFallQualified && debugPeakFallDistance >= 4.0f) {
            debugFallQualified = true;
            debugLog("FALL_START", "distance=" + debugPeakFallDistance
                    + " startY=" + debugFallStartY + " " + debugSnapshot());
        }
        if (!debugFallQualified) {
            if (mc.player.onGround() || (!descending && mc.player.getDeltaMovement().y > 0.1)) {
                debugFallActive = false;
                debugPeakFallDistance = 0.0f;
            }
            return;
        }
        debugLog("TICK", "descending=" + descending + " distance=" + distance
                + " peak=" + debugPeakFallDistance + " " + debugSnapshot());
        if (mc.player.onGround()) {
            debugCloseFall("LANDING_DETECTED");
        } else if (!descending && mc.player.getDeltaMovement().y > 0.1) {
            debugCloseFall("ASCENDING");
        }
    }

    private void debugMotion(String phase, MotionEvent event) {
        if (!debugger.getValue() || !debugFallActive || mc.player == null) return;
        debugLog("MOTION_" + phase,
                "pre=" + event.isPre()
                        + " cancelled=" + event.isCancelled()
                        + " eventPos=(" + event.getX() + "," + event.getY() + "," + event.getZ() + ")"
                        + " eventRot=(" + event.getYaw() + "," + event.getPitch() + ")"
                        + " eventOnGround=" + event.isOnGround()
                        + " predictedSolid=" + (mc.level != null && isSolidAt(event.getX(),
                                event.getY() + mc.player.getDeltaMovement().y, event.getZ()))
                        + " " + debugSnapshot());
    }

    private void debugCloseFall(String reason) {
        if (!debugFallActive) return;
        if (!debugFallQualified) {
            debugFallActive = false;
            debugPeakFallDistance = 0.0f;
            return;
        }
        float endHealth = mc.player == null ? debugFallStartHealth : mc.player.getHealth();
        debugLog(reason, "peak=" + debugPeakFallDistance + " " + debugSnapshot());
        if ("LANDING_DETECTED".equals(reason)) {
            debugPendingLanding = true;
            debugLandingWaitTicks = 0;
            debugPendingFallId = debugFallId;
            debugPendingPeak = debugPeakFallDistance;
            debugPendingStartHealth = debugFallStartHealth;
            debugPendingMode = mode.getValue();
            debugLog("RESULT_PENDING", "landingHealth=" + endHealth
                    + " waitTicks=" + DEBUG_RESULT_WAIT_TICKS);
        }
        debugFallActive = false;
        debugFallQualified = false;
        debugPeakFallDistance = 0.0f;
    }

    private void debugUpdateLandingResult() {
        if (!debugPendingLanding || !debugger.getValue() || mc.player == null) return;
        float endHealth = mc.player.getHealth();
        boolean damaged = endHealth < debugPendingStartHealth - 0.001f;
        if (!damaged && ++debugLandingWaitTicks < DEBUG_RESULT_WAIT_TICKS) return;
        boolean eligible = debugPendingPeak >= 3.0f;
        boolean success = endHealth >= debugPendingStartHealth - 0.001f;
        String status = !eligible ? "§7未触发" : success ? "§a成功" : "§c失败";
        String health = String.format(java.util.Locale.ROOT, "%.1f❤→%.1f❤",
                debugPendingStartHealth, endHealth);
        ChatUtil.print(false, String.format(java.util.Locale.ROOT,
                "§b[NoFall] %s §7| §f%s §7| §f峰值 %.1f格 §7| §f%s",
                status, debugPendingMode, debugPendingPeak, health));
        debugLog("RESULT", "pendingFallId=" + debugPendingFallId
                + " eligible=" + eligible + " success=" + success
                + " endHealth=" + endHealth + " waitedTicks=" + debugLandingWaitTicks);
        debugPendingLanding = false;
        debugLandingWaitTicks = 0;
    }

    private String debugBlock(BlockPos pos) {
        if (mc.level == null) return pos + "{level=null}";
        var state = mc.level.getBlockState(pos);
        boolean collisionEmpty = state.getCollisionShape(mc.level, pos).isEmpty();
        return pos + "{collisionEmpty=" + collisionEmpty
                + ",state=" + debugTrim(String.valueOf(state), 180) + "}";
    }

    private String debugPacket(Packet<?> packet) {
        if (packet == null) return "packet=null";
        return "type=" + packet.getClass().getName()
                + " payload=" + debugTrim(String.valueOf(packet), 500);
    }

    private String debugTrim(String value, int maxLength) {
        if (value == null) return "null";
        String flattened = value.replace('\r', ' ').replace('\n', ' ');
        return flattened.length() <= maxLength ? flattened : flattened.substring(0, maxLength) + "...";
    }

    private void debugLog(String event, String details) {
        if (!debugger.getValue()) return;
        synchronized (debugLogLock) {
            try {
                if (debugLogWriter == null) {
                    debugLogPath = resolveDebugLogPath();
                    Files.createDirectories(debugLogPath.getParent());
                    debugLogWriter = Files.newBufferedWriter(debugLogPath, StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    debugLogFailureReported = false;
                }
                long tick = mc != null && mc.player != null ? mc.player.tickCount : -1L;
                String currentMode = mode.getValue() == null ? "null" : mode.getValue();
                debugLogWriter.write('[' + Instant.now().toString() + "] event=" + event
                        + " fallId=" + debugFallId + " tick=" + tick
                        + " mode=" + currentMode + " " + details);
                debugLogWriter.newLine();
                debugLogWriter.flush();
            } catch (IOException | RuntimeException exception) {
                if (!debugLogFailureReported) {
                    debugLogFailureReported = true;
                    logger.error("Failed to write NoFall debugger log", exception);
                }
                closeDebugLog();
            }
        }
    }

    public boolean resetDebuggerLog() {
        synchronized (debugLogLock) {
            closeDebugLog();
            try {
                Files.deleteIfExists(resolveDebugLogPath());
                debugFallSequence = 0L;
                debugFallId = 0L;
                debugFallActive = false;
                debugFallQualified = false;
                debugPeakFallDistance = 0.0f;
                debugPendingLanding = false;
                debugLandingWaitTicks = 0;
                debugPendingFallId = 0L;
                debugLogFailureReported = false;
                return true;
            } catch (IOException | RuntimeException exception) {
                logger.error("Failed to reset NoFall debugger log", exception);
                return false;
            }
        }
    }

    private Path resolveDebugLogPath() {
        Path gameDirectory = mc != null && mc.gameDirectory != null
                ? mc.gameDirectory.toPath() : Path.of(".");
        return gameDirectory.resolve("logs").resolve("nofall-debug.log");
    }

    private void closeDebugLog() {
        synchronized (debugLogLock) {
            if (debugLogWriter == null) return;
            try {
                debugLogWriter.close();
            } catch (IOException exception) {
                logger.error("Failed to close NoFall debugger log", exception);
            } finally {
                debugLogWriter = null;
            }
        }
    }
}

package client.sin30.modules.impl.movement;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerGamePacketListener;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.AirBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import client.sin30.ClientBase;
import client.sin30.event.impl.JumpEvent;
import client.sin30.event.impl.MotionEvent;
import client.sin30.event.impl.PacketEvent;
import client.sin30.event.impl.PreMotionEvent;
import client.sin30.event.impl.RenderEvent;
import client.sin30.event.impl.TickEvent;
import client.sin30.event.impl.UpdateHeldItemEvent;
import client.sin30.modules.Category;
import client.sin30.modules.Module;
import client.sin30.modules.impl.combat.KillAura;
import client.sin30.render.GlHelper;
import client.sin30.settings.impl.BooleanSetting;
import client.sin30.settings.impl.ModeSetting;
import client.sin30.settings.impl.NumberSetting;
import client.sin30.utils.game.BlockUtil;
import client.sin30.utils.game.MotionSimulator;
import client.sin30.utils.game.MovementUtil;
import client.sin30.utils.game.RayTraceUtil;
import client.sin30.utils.game.RotationUtil;
import client.sin30.utils.misc.PacketUtil;
import client.sin30.utils.render.RenderUtil;

import client.sin30.utils.rotation.Rotation;
import client.sin30.utils.rotation.RotationHandler;
import client.sin30.event.EventTarget;
import client.sin30.utils.misc.PlatformApi;

public class Scaffold extends Module {
    public static Scaffold INSTANCE;

    /** Cached so the per-tick placement probes stop cloning {@code Direction.values()}. */
    private static final Direction[] FACINGS = Direction.values();

    
    public final ModeSetting mode = new ModeSetting("Mode", "ACA", "Telly Bridge")
            .withDefault("ACA");
    /** Reused by {@link #isAbovePlaceable(Vec3, BlockPos)} so the neighbour probe allocates nothing. */
    private final BlockPos.MutableBlockPos probeOffset = new BlockPos.MutableBlockPos();
    /** Reused by the placement search: up to ~100 candidate cells per tick. */
    private final BlockPos.MutableBlockPos probePos = new BlockPos.MutableBlockPos();
    public final NumberSetting acaAirTicks = new NumberSetting("AirTicks", 1.0, 0.0, 20.0, 1.0,
            () -> this.isAcaMode());
    public final NumberSetting tellyPlaceDelay = new NumberSetting("PlaceDelay", 0.0, 0.0, 20.0, 1.0,
            () -> this.isAcaMode());
    private final BooleanSetting eagle = new BooleanSetting("Eagle", true,
            () -> this.isAcaMode());
    public final BooleanSetting clutch = new BooleanSetting("Clutch", true,
            () -> this.isTellyMode());
    public final BooleanSetting upTelly = new BooleanSetting("Up Telly", true,
            () -> this.isAcaMode());
    public final NumberSetting upTellyInterval = new NumberSetting("Up Telly Interval", 3.0, 1.0, 20.0, 1.0,
            () -> this.isAcaMode() && this.upTelly.getValue());
    public final BooleanSetting renderItemSpoof = new BooleanSetting("Render Item Spoof", true,
            () -> true);
    public final BooleanSetting blockCounter = new BooleanSetting("Block Counter", true);
    public final NumberSetting rotationSpeed = new NumberSetting("Rotation Speed", 180, 0, 360, 5,
            () -> this.isAcaMode() && !this.syncRotSpeed.getValue());
    public final BooleanSetting syncRotSpeed = new BooleanSetting("Sync RotSpeed", false, () -> this.isAcaMode());
    public final NumberSetting turnSpeed = new NumberSetting("Turn Speed", 180, 0, 360, 5,
            () -> this.isAcaMode() && this.syncRotSpeed.getValue());
    public final NumberSetting returnSpeed = new NumberSetting("Return Speed", 180, 0, 360, 5,
            () -> this.isAcaMode() && this.syncRotSpeed.getValue());
    public final BooleanSetting deathCheck = new BooleanSetting("Death Check", true, () -> this.isAcaMode());
    public final BooleanSetting smoothServerTurn = new BooleanSetting("Smooth Server Turn", true,
            () -> this.isAcaMode());
    public final NumberSetting serverTurnSpeed = new NumberSetting("Server Turn Speed", 180, 1, 180, 1,
            () -> this.isAcaMode() && this.smoothServerTurn.getValue());
    public final BooleanSetting rotationJitter = new BooleanSetting("Rotation Jitter", false,
            () -> this.isAcaMode());
    public final NumberSetting jitterAmount = new NumberSetting("Jitter Amount", 0.2, 0.0, 2.0, 0.05,
            () -> this.isAcaMode() && this.rotationJitter.getValue());
    public final BooleanSetting duplicateRotPlace = new BooleanSetting("Duplicate Rot Place", false,
            () -> this.isAcaMode());
    public final BooleanSetting arrow = new BooleanSetting("Arrow", true, () -> this.isAcaMode());
    public final BooleanSetting keepSprint = new BooleanSetting("KeepSprint", true, () -> this.isAcaMode());

    
    public final NumberSetting attackReduceAirTicks = new NumberSetting("Telly AirTicks", 1, 1, 20, 1,
            () -> this.isTellyMode());
    public final BooleanSetting attackReduceEagle = new BooleanSetting("Telly Eagle", true, this::isTellyMode);
    public final BooleanSetting attackReduceSwing = new BooleanSetting("Telly Swing", true, this::isTellyMode);
    public final BooleanSetting attackReduceMovementFix = new BooleanSetting("Telly Movement Fix", true, this::isTellyMode);
    public final NumberSetting attackReduceRotationSpeed = new NumberSetting("Telly Rotation Speed", 180, 1, 180, 1,
            this::isTellyMode);
    public final NumberSetting attackReduceTellyRotationSpeed = new NumberSetting("Telly Air Rotation Speed", 180, 1, 180, 1,
            this::isTellyMode);
    public final NumberSetting attackReducePlaceAirTicks = new NumberSetting("Telly Place AirTicks", 1, 0, 5, 1,
            this::isTellyMode);

    public Rotation correctRotation = new Rotation();
    public Rotation rots = new Rotation();
    public Rotation lastRots = new Rotation();
    public int targetYLevel = -1;
    public int velocityDelay = 0;

    private int oldSlot;
    private int altSlot = -1;
    private boolean slotActive;
    private int slotActiveTick;
    private int slotTicks;
    private PlacementTarget currentPlacement;
    private int airTicks = 0;
    private int rotationDelay = 0;
    private final CopyOnWriteArrayList<CopyOnWriteArrayList<Packet<?>>> packetBatches = new CopyOnWriteArrayList<>();
    private boolean canBuildNow;
    private BlockPos lastC05Position;
    private int tellyPlaceDelayTimer;
    private int upTellyTicks;
    private boolean kissJumpInjected;
    private int activationHotbarBlockCount;
    private boolean activationHotbarCaptured;

    @EventTarget public void onWorldChange(client.sin30.event.impl.WorldChangeEvent event) { clearSession(); }
    @EventTarget public void onDisconnect(client.sin30.event.impl.DisconnectEvent event) { clearSession(); }
    private void clearSession() {
        packetBatches.clear(); currentPlacement = null; slotActive = false;
        rots = null; lastRots = new Rotation();
        kissJumpInjected = false; upTellyTicks = 0;
        setEnabled(false);
    }

    public Scaffold() {
        super("Scaffold", Category.MOVEMENT);
        INSTANCE = this;
    }

    public boolean isAttackReduceClient() {
        return this.mode.is("Telly Bridge");
    }

    private boolean isTellyMode() {
        return this.mode.is("Telly Bridge");
    }

    private boolean isAcaMode() {
        return this.mode.is("ACA");
    }

    private int effectiveAirTicks() {
        return this.isTellyMode() ? this.attackReduceAirTicks.getValue().intValue()
                : this.acaAirTicks.getValue().intValue();
    }

    private int effectivePlaceDelay() {
        return this.isTellyMode() ? this.attackReducePlaceAirTicks.getValue().intValue()
                : this.tellyPlaceDelay.getValue().intValue();
    }

    private boolean effectiveClutch() {
        return this.clutch.getValue() && this.isTellyMode();
    }

    private boolean shouldClientSwing() {
        return !this.isAttackReduceClient() || this.attackReduceSwing.getValue();
    }

    @Override
    public void onEnable() {
        this.activationHotbarBlockCount = 0;
        this.activationHotbarCaptured = false;
        if (client.sin30.modules.impl.world.BlockIn.INSTANCE != null
                && client.sin30.modules.impl.world.BlockIn.INSTANCE.isEnabled()) client.sin30.modules.impl.world.BlockIn.INSTANCE.setEnabled(false);
        if (mc.player != null) {
            this.activationHotbarBlockCount = countHotbarBlockCount();
            this.activationHotbarCaptured = true;
            this.oldSlot = mc.player.getInventory().selected;
            this.altSlot = this.oldSlot;
            this.slotActive = false;
            this.slotActiveTick = 0;
            this.slotTicks = 0;
            if (this.rots == null) this.rots = new Rotation();
            this.rots.setYawPitch(mc.player.getYRot() - 180.0f, mc.player.getXRot());
            this.lastRots.setYawPitch(mc.player.yRotO - 180.0f, mc.player.xRotO);
            this.currentPlacement = null;
            this.targetYLevel = 10000;
            this.velocityDelay = 0;
            this.canBuildNow = true;
            this.lastC05Position = null;
            this.packetBatches.clear();
            this.packetBatches.add(new CopyOnWriteArrayList<>());
            this.upTellyTicks = 0;
            this.kissJumpInjected = false;
        }
        this.upTellyTicks = 0;
        this.kissJumpInjected = false;
        super.onEnable();
    }

    @Override
    public void onDisable() {
        if (mc != null && mc.player != null) {
            this.packetBatches.forEach(this::processBatchedPackets);
            this.packetBatches.clear();
            boolean jumpDown = InputConstants.isKeyDown(mc.getWindow().getWindow(), PlatformApi.key(mc.options.keyJump).getValue());
            boolean shiftDown = InputConstants.isKeyDown(mc.getWindow().getWindow(), PlatformApi.key(mc.options.keyShift).getValue());
            mc.options.keyJump.setDown(jumpDown);
            mc.options.keyShift.setDown(shiftDown);
            mc.options.keyUse.setDown(false);
            this.kissJumpInjected = false;
            this.upTellyTicks = 0;
            if (this.slotActive) {
                mc.player.getInventory().selected = this.altSlot;
                this.slotActive = false;
            }
            this.canBuildNow = true;
            this.lastC05Position = null;
            ClientBase.delayPackets.clear();
        }
        super.onDisable();
    }

    private void processBatchedPackets(List<Packet<?>> batch) {
        batch.forEach(packet -> {
            batch.remove(packet);
            PacketUtil.sendQueued((Packet<ServerGamePacketListener>) packet);
        });
    }

    @EventTarget
    public void onReceive(client.sin30.event.impl.ReceivePacketEvent event) {
        if (mc.player == null || mc.level == null) return;
        if (event.getPacket() instanceof ClientboundSetEntityMotionPacket motion
                && motion.getId() == mc.player.getId()) {
            double length = new Vec3(motion.getXa() / 8000.0, 0.0, motion.getZa() / 8000.0).length();
            if (length >= 1.5) {
                this.velocityDelay = 60;
            }
        }
    }

    @EventTarget
    public void onUpdateHeldItem(UpdateHeldItemEvent event) {
        if (event.getHand() == InteractionHand.MAIN_HAND && mc.player != null) {
            if (this.renderItemSpoof.getValue() && this.slotActive && this.altSlot >= 0) {
                event.setItemStack(mc.player.getInventory().getItem(this.altSlot));
            }
        }
    }

    @EventTarget
    public void onJump(JumpEvent event) {
        if (!this.canBuildNow && this.currentPlacement != null && this.rotationDelay > 0) {
            event.setCancelled(true);
        }
    }

    @EventTarget
    public void onMotion(MotionEvent event) {
        if (event.isPost() && mc.player != null) {
            if (mc.player.onGround()) {
                this.airTicks = 0;
            } else {
                this.airTicks++;
            }
        }
    }

    @EventTarget(value = 1)
    public void onTick(TickEvent event) {
        if (mc.player == null) return;
        if (this.kissJumpInjected && !InputConstants.isKeyDown(mc.getWindow().getWindow(),
                PlatformApi.key(mc.options.keyJump).getValue())) {
            mc.options.keyJump.setDown(false);
            this.kissJumpInjected = false;
        }
        if (this.isAcaMode() && this.deathCheck.getValue()
                && (mc.player.isDeadOrDying() || !mc.player.isAlive())) {
            this.currentPlacement = null;
            this.packetBatches.clear();
            return;
        }
        if (this.slotActive && this.slotActiveTick != this.slotTicks) {
            mc.player.getInventory().selected = this.altSlot;
            this.slotActive = false;
        }
        this.slotTicks++;

        this.packetBatches.add(new CopyOnWriteArrayList<>());
        if (this.velocityDelay > 0) this.velocityDelay--;
        if (mc.player.onGround() && this.velocityDelay <= 30) this.velocityDelay = 0;

        
        
        boolean offhandAvailable = this.isScaffoldPlaceableBlock(mc.player.getOffhandItem());
        int placeableSlot = offhandAvailable ? -1 : this.findPlacementSlot();
        boolean mainHandAvailable = this.isScaffoldPlaceableBlock(mc.player.getMainHandItem());
        InteractionHand placementHand = offhandAvailable
                ? InteractionHand.OFF_HAND
                : (mainHandAvailable || placeableSlot != -1 ? InteractionHand.MAIN_HAND : null);

        
        if (placeableSlot != -1 && placeableSlot != mc.player.getInventory().selected) {
            if (!this.slotActive) {
                this.altSlot = mc.player.getInventory().selected;
            }
            mc.player.getInventory().selected = placeableSlot;
            this.slotActive = true;
            this.slotActiveTick = this.slotTicks;
        }

        boolean jumpHeld = InputConstants.isKeyDown(mc.getWindow().getWindow(), PlatformApi.key(mc.options.keyJump).getValue());
        if (this.targetYLevel == -1
                || this.targetYLevel > (int) Math.floor(mc.player.getY()) - 1
                || mc.player.onGround()
                || !MovementUtil.isMoving()
                || jumpHeld
                || this.isAcaMode()) {
            this.targetYLevel = (int) Math.floor(mc.player.getY()) - 1;
        }

        this.applyRotations();
        this.updateEagleControl();
        if (this.currentPlacement == null) {
            this.tellyPlaceDelayTimer = 0;
        } else {
            this.tellyPlaceDelayTimer++;
        }
        // ACA's AirTicks is a placement gate for the ACA bridge path.
        // Keep searching/rotating while the player is airborne, but wait the
        // configured number of air ticks before issuing the place interaction.
        // Keep the ACA target/rotation search alive while the configured
        // airborne placement gate is active.
        this.canBuildNow = !(this.isAcaMode() && MovementUtil.isMoving()
                && this.airTicks < this.acaAirTicks.getValue().intValue());
        if (this.currentPlacement != null && placementHand != null) {
            if (this.effectiveClutch() && mc.player.getDeltaMovement().y < -0.1) {
                MotionSimulator sim = new MotionSimulator(mc.player);
                sim.simulateWithFriction(2);
                if (this.currentPlacement.position.getY() > sim.y) {
                    this.canBuildNow = false;
                }
            }
        }
        if (mc.player.onGround()) {
            this.canBuildNow = true;
        }
        if (this.currentPlacement == null) {
            ClientBase.delayPackets.clear();
        } else if (this.effectiveClutch() && (!this.canBuildNow || this.velocityDelay > 0) && this.rotationDelay <= 8) {
            boolean useC06 = !this.canBuildNow;
            if (useC06) {
                
                if (this.rots == null) this.rots = new Rotation();
            this.rots.setYawPitch(mc.player.getYRot(), mc.player.getXRot());
                RotationHandler.setTargetRotation(this.rots);
                this.rotationDelay++;
            } else {
                Vec3 targetVec = getFaceCenter(this.currentPlacement.position, this.currentPlacement.facing);
                Vec3 predictedEye = new Vec3(mc.player.getX() + mc.player.getDeltaMovement().x, mc.player.getY() + mc.player.getEyeHeight() + mc.player.getDeltaMovement().y, mc.player.getZ() + mc.player.getDeltaMovement().z);
                Rotation rotationToBlock = RotationUtil.rotationFromPoints(targetVec.x, targetVec.y, targetVec.z, predictedEye.x, predictedEye.y, predictedEye.z);
                Rotation previousTarget = RotationHandler.targetRotation == null
                        ? null : RotationHandler.targetRotation.clone();
                if (this.rots == null) this.rots = new Rotation();
            this.rots.setYawPitch(rotationToBlock.getYaw(), rotationToBlock.getPitch());
                RotationHandler.setTargetRotation(this.rots);
                this.rotationDelay++;
                ClientBase.delayPackets.add(() -> {});
                ClientBase.delayPackets.add(() -> {
                    RotationHandler.prevSentRotation.setYawPitch(rotationToBlock.getYaw(), rotationToBlock.getPitch());
                    float yaw = rotationToBlock.getYaw();
                    if (yaw > -360.0f && yaw < 360.0f) {
                        yaw += 720.0f;
                    }
                    if (previousTarget == null
                            || Math.abs(Mth.wrapDegrees(previousTarget.getYaw() - rotationToBlock.getYaw())) > 1.0E-4f
                            || Math.abs(previousTarget.getPitch() - rotationToBlock.getPitch()) > 1.0E-4f) {
                        PacketUtil.sendQueued(new ServerboundMovePlayerPacket.Rot(yaw, rotationToBlock.getPitch(), mc.player.onGround()));
                    }
                    this.doSnap();
                    this.onTick(event);
                });
            }
        } else {
            boolean wasInRescue = this.rotationDelay > 0;
            ClientBase.delayPackets.clear();
            this.rotationDelay = 0;

            
            if (wasInRescue) {
                mc.getConnection().send(new ServerboundMovePlayerPacket.PosRot(
                        mc.player.getX(), mc.player.getY(), mc.player.getZ(),
                        mc.player.getYRot() + rotationJitter(),
                        mc.player.getXRot() + rotationJitter(),
                        mc.player.onGround()
                ));
            }

            this.calculateTargetRotation();

            if (this.isTellyMode()) {
                mc.options.keyJump.setDown(MovementUtil.isMoving() || jumpHeld);
                if (this.airTicks < this.effectiveAirTicks() && MovementUtil.isMoving()) {
                    this.rots.setYaw(mc.player.getYRot());
                    this.lastRots.setYawPitch(this.rots.getYaw(), this.rots.getPitch());
                    return;
                }
            } else {
                if (this.upTelly.getValue() && MovementUtil.isMoving() && !jumpHeld
                        && mc.player.onGround() && this.upTellyInterval.getValue().doubleValue() > 0.0) {
                    this.upTellyTicks++;
                    int interval = Math.max(1, this.upTellyInterval.getValue().intValue());
                    if (this.upTellyTicks >= interval) {
                        // Inject one jump edge at the configured interval and
                        // release it on the next tick to preserve user input.
                        mc.options.keyJump.setDown(true);
                        this.kissJumpInjected = true;
                        this.upTellyTicks = 0;
                    }
                } else if (mc.player.onGround()) {
                    this.upTellyTicks = 0;
                }
                if (!this.keepSprint.getValue() && mc.player.isSprinting()) {
                    mc.player.setSprinting(false);
                }
            }
        }
        this.lastRots.setYawPitch(this.rots.getYaw(), this.rots.getPitch());
    }

    @EventTarget
    public void onPreMotion(PreMotionEvent event) {
        if (this.shouldYieldToKillAura()) return;
        event.setCancelled(true);
        if (mc.screen != null || mc.player == null || this.currentPlacement == null) return;

        if (!this.canBuildNow && this.rotationDelay > 0) {
            if (this.isTellyMode() && this.airTicks < this.effectiveAirTicks()) return;
            if (this.isAcaMode() && MovementUtil.isMoving()
                    && this.airTicks < this.acaAirTicks.getValue().intValue()) return;
            if (this.effectivePlaceDelay() > 0 && this.tellyPlaceDelayTimer < this.effectivePlaceDelay()) return;
            this.c06Place();
            return;
        }

        if (this.isTellyMode() && this.airTicks < this.effectiveAirTicks()) return;
        if (this.isAcaMode() && MovementUtil.isMoving()
                && this.airTicks < this.acaAirTicks.getValue().intValue()) return;
        if (this.effectivePlaceDelay() > 0 && this.tellyPlaceDelayTimer < this.effectivePlaceDelay()) return;
        Rotation placementRotation = RotationHandler.targetRotation != null
                ? RotationHandler.targetRotation : this.rots;
        boolean canRayTrace = placementRotation != null
                && RayTraceUtil.canRayTrace(placementRotation, this.currentPlacement.facing, this.currentPlacement.position, true);
        if (!this.canBuildNow && !this.isPlacementReachable(this.currentPlacement)) return;
        if (this.rotationDelay <= 0 && !this.isTellyMode() && !canRayTrace) return;

        this.doSnap();
    }

    public int getTotalBlockCount() {
        if (mc.player == null) return 0;
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (this.isScaffoldPlaceableBlock(stack)) {
                total += stack.getCount();
            }
        }
        ItemStack offhand = mc.player.getOffhandItem();
        if (this.isScaffoldPlaceableBlock(offhand)) {
            total += offhand.getCount();
        }
        return total;
    }

    private boolean isPlacementReachable(PlacementTarget target) {
        if (target == null || mc.player == null) return false;
        Vec3 blockCenter = new Vec3(target.position.getX() + 0.5, target.position.getY() + 0.5f, target.position.getZ() + 0.5);
        Vec3 hitPoint = blockCenter.add(new Vec3(
                target.facing.getNormal().getX() * 0.5,
                target.facing.getNormal().getY() * 0.5,
                target.facing.getNormal().getZ() * 0.5));
        Rotation currentTarget = RotationHandler.targetRotation;
        if (currentTarget == null) return false;
        Vec3 eye = mc.player.getEyePosition();
        Vec3 toBlock = hitPoint.subtract(eye);
        return toBlock.lengthSqr() <= 20.25
                && toBlock.normalize().dot(Vec3.atLowerCornerOf(target.facing.getNormal().multiply(-1)).normalize()) >= 0.0;
    }

    private void calculateTargetRotation() {
        if (this.currentPlacement == null || mc.player == null) return;

        if (this.isAttackReduceClient()) {
            this.calculateAttackReduceRotation();
            return;
        }

        // ACA resolves the exact placement face every tick.
        if (this.isAcaMode()) {
            Vec3 hit = getHitVec(this.currentPlacement.position, this.currentPlacement.facing);
            Rotation exact = RotationUtil.exactRotation(mc.player.getEyePosition(), hit);
            this.applyRotationWithSpeed(exact.getYaw(), exact.getPitch());
            return;
        }

        
        float realYaw = mc.player.getYRot();
        if (mc.options.keyDown.isDown()) {
            realYaw += 180.0f;
            if (mc.options.keyLeft.isDown()) realYaw += 45.0f;
            else if (mc.options.keyRight.isDown()) realYaw -= 45.0f;
        } else if (mc.options.keyUp.isDown()) {
            if (mc.options.keyLeft.isDown()) realYaw -= 45.0f;
            else if (mc.options.keyRight.isDown()) realYaw += 45.0f;
        } else if (mc.options.keyRight.isDown()) {
            realYaw += 90.0f;
        } else if (mc.options.keyLeft.isDown()) {
            realYaw -= 90.0f;
        }

        float yaw = realYaw - 180.0f;
        float pitch = 75.5f;

        // The legacy non-ACA path keeps its deterministic backwards-facing
        // target search for compatibility with the Telly bridge branch.
        Rotation testRot = new Rotation(yaw, pitch);
        if (isRotationValidForPlacement(testRot)) {
            applyRotationWithSpeed(yaw, pitch);
            return;
        }

        
        Float optimalPitch = findValidPitch(yaw);
        if (optimalPitch != null) {
            applyRotationWithSpeed(yaw, optimalPitch);
            return;
        }

        
        Rotation optimal = findOptimalRotation(yaw);
        if (optimal != null) {
            applyRotationWithSpeed(optimal.getYaw(), optimal.getPitch());
            return;
        }

        
        applyRotationWithSpeed(yaw, pitch);
    }

    private void calculateAttackReduceRotation() {
        float forward = mc.player.input.forwardImpulse;
        float strafe = mc.player.input.leftImpulse;
        float moveYaw = !this.attackReduceMovementFix.getValue()
                ? mc.player.getYRot()
                : forward == 0.0f && strafe == 0.0f
                ? mc.player.getYRot()
                : (float) Math.toDegrees(MovementUtil.getDirectionYaw(
                        mc.player.getYRot(), forward, strafe));
        float backwardsYaw = Mth.wrapDegrees(moveYaw - 180.0f);
        Rotation current = RotationHandler.targetRotation != null
                ? RotationHandler.targetRotation
                : new Rotation(mc.player.getYRot(), mc.player.getXRot());

        Rotation best = null;
        double bestCost = Double.POSITIVE_INFINITY;
        float[] yawOffsets = {0.0f, -45.0f, 45.0f, -90.0f, 90.0f};
        for (float yawOffset : yawOffsets) {
            float yaw = Mth.wrapDegrees(backwardsYaw + yawOffset);
            for (float pitch = 70.0f; pitch <= 89.5f; pitch += 0.25f) {
                Rotation candidate = new Rotation(yaw, pitch);
                if (!this.isRotationValidForPlacement(candidate)) continue;
                double cost = Math.abs(Mth.wrapDegrees(yaw - current.getYaw()))
                        + Math.abs(pitch - 75.5f) * 0.35;
                if (cost < bestCost) {
                    best = candidate;
                    bestCost = cost;
                }
            }
        }

        if (best == null) {
            Vec3 hit = getHitVec(this.currentPlacement.position, this.currentPlacement.facing);
            best = RotationUtil.exactRotation(mc.player.getEyePosition(), hit);
        }
        
        
        
        this.applyRotationWithSpeed(best.getYaw(), best.getPitch());
    }

    private boolean isRotationValidForPlacement(Rotation rotation) {
        if (this.currentPlacement == null) return false;
        return RayTraceUtil.canRayTrace(rotation, this.currentPlacement.facing, this.currentPlacement.position, true);
    }

    private Float findValidPitch(float yaw) {
        if (this.currentPlacement == null) return null;
        float lastPitch = this.rots.getPitch();

        for (float pitch = Math.max(lastPitch - 30.0f, -90.0f);
             pitch <= Math.min(lastPitch + 20.0f, 90.0f);
             pitch += 0.3f) {
            Rotation test = new Rotation(yaw, pitch);
            if (isRotationValidForPlacement(test)) {
                return pitch;
            }
        }
        return null;
    }

    private Rotation findOptimalRotation(float baseYaw) {
        if (this.currentPlacement == null) return null;

        for (float yawOffset = 0.0f; yawOffset < 180.0f; yawOffset++) {
            float currentPitch = this.rots.getPitch();
            for (float pitchOffset = 0.0f; pitchOffset < 25.0f; pitchOffset++) {
                for (int i = 0; i < 2; i++) {
                    float testPitch = currentPitch - pitchOffset * (i == 0 ? 1 : -1);
                    testPitch = Mth.clamp(testPitch, -90.0f, 90.0f);

                    Rotation test1 = new Rotation(baseYaw + yawOffset, testPitch);
                    if (isRotationValidForPlacement(test1)) return test1;

                    Rotation test2 = new Rotation(baseYaw - yawOffset, testPitch);
                    if (isRotationValidForPlacement(test2)) return test2;
                }
            }
        }
        return null;
    }

    private void applyRotationWithSpeed(float yaw, float pitch) {
        if (this.currentPlacement == null || mc.player == null) return;

        float speed;
        if (this.isAttackReduceClient()) {
            speed = (this.isTellyMode() && this.airTicks < this.effectiveAirTicks())
                    ? this.attackReduceTellyRotationSpeed.getValue().floatValue()
                    : this.attackReduceRotationSpeed.getValue().floatValue();
        } else if (this.syncRotSpeed.getValue()) {
            Rotation current = RotationHandler.targetRotation;
            if (current != null) {
                float realYaw = mc.player.getYRot();
                float currentDiffToReal = Math.abs(Mth.wrapDegrees(current.getYaw() - realYaw));
                float newDiffToReal = Math.abs(Mth.wrapDegrees(yaw - realYaw));
                if (newDiffToReal < currentDiffToReal) {
                    
                    speed = this.returnSpeed.getValue().floatValue();
                } else {
                    
                    speed = this.turnSpeed.getValue().floatValue();
                }
            } else {
                speed = this.turnSpeed.getValue().floatValue();
            }
        } else {
            speed = this.rotationSpeed.getValue().floatValue();
        }

        if (this.isAcaMode() && this.smoothServerTurn.getValue()) {
            // Match Kiss's server-turn limiter: rotation requests are still
            // generated every tick, but never jump farther than the configured
            // server turn speed in one update.
            speed = Math.min(speed, this.serverTurnSpeed.getValue().floatValue());
        }

        Rotation rotation = new Rotation(yaw, pitch);
        if (speed < 360f) {
            Rotation current = RotationHandler.targetRotation;
            if (current == null) {
                current = new Rotation(mc.player.getYRot(), mc.player.getXRot());
            }
            float yawDiff = Mth.wrapDegrees(rotation.getYaw() - current.getYaw());
            float pitchDiff = rotation.getPitch() - current.getPitch();
            float yawChange = Mth.clamp(yawDiff, -speed, speed);
            float pitchChange = Mth.clamp(pitchDiff, -speed, speed);
            rotation = new Rotation(current.getYaw() + yawChange, current.getPitch() + pitchChange);
        }

        if (this.rots == null) this.rots = new Rotation();
        this.rots.setYawPitch(rotation.getYaw(), rotation.getPitch());
        RotationHandler.setTargetRotation(this.rots);
    }

    private void updateEagleControl() {
        boolean enabled = this.isTellyMode() ? this.attackReduceEagle.getValue() : this.eagle.getValue();
        if (enabled) {
            mc.options.keyShift.setDown(mc.player.onGround() && isOnBlockEdge(0.3f));
        }
    }

    private void applyRotations() {
        if (mc.player == null || mc.level == null) return;
        Vec3 eye = mc.player.getEyePosition();
        if (!this.canBuildNow) {
            eye = mc.player.getEyePosition().add(mc.player.getDeltaMovement().multiply(2.0, 2.0, 2.0));
        }
        if (this.effectiveClutch() && mc.player.getDeltaMovement().y < 0.01) {
            MotionSimulator sim = new MotionSimulator(mc.player);
            sim.simulateWithFriction(2);
            eye = new Vec3(eye.x, Math.max(sim.y + mc.player.getEyeHeight(), eye.y), eye.z);
        }
        BlockPos belowFeet = BlockPos.containing(eye.x, this.targetYLevel + 0.1f, eye.z);
        int feetX = belowFeet.getX();
        int feetZ = belowFeet.getZ();
        if (mc.level.getBlockState(belowFeet).entityCanStandOn(mc.level, belowFeet, mc.player)) return;
        if (this.isAbovePlaceable(eye, belowFeet)) return;
        for (int radius = 1; radius <= 6; radius++) {
            probePos.set(feetX, this.targetYLevel - radius, feetZ);
            if (this.isAbovePlaceable(eye, probePos)) return;
            for (int x = 1; x <= radius; x++) {
                for (int z = 0; z <= radius - x; z++) {
                    int yOff = radius - x - z;
                    for (int signX = 0; signX <= 1; signX++) {
                        for (int signZ = 0; signZ <= 1; signZ++) {
                            probePos.set(
                                    feetX + (signX == 0 ? x : -x),
                                    this.targetYLevel - yOff,
                                    feetZ + (signZ == 0 ? z : -z));
                            if (this.isAbovePlaceable(eye, probePos)) return;
                        }
                    }
                }
            }
        }
    }

    private boolean isAbovePlaceable(Vec3 from, BlockPos pos) {
        if (mc.level == null || mc.player == null) return false;
        if (!(mc.level.getBlockState(pos).getBlock() instanceof AirBlock)) return false;
        double centerX = pos.getX() + 0.5;
        double centerY = pos.getY() + 0.5;
        double centerZ = pos.getZ() + 0.5;
        for (Direction direction : FACINGS) {
            double nx = direction.getStepX();
            double ny = direction.getStepY();
            double nz = direction.getStepZ();
            probeOffset.set(pos.getX() + direction.getStepX(), pos.getY() + direction.getStepY(), pos.getZ() + direction.getStepZ());
            if (!mc.level.getBlockState(probeOffset).entityCanStandOnFace(mc.level, probeOffset, mc.player, direction)) continue;
            // Same arithmetic as before, but on doubles: no Vec3 per direction per candidate.
            double dx = centerX + nx * 0.5 - from.x;
            double dy = centerY + ny * 0.5 - from.y;
            double dz = centerZ + nz * 0.5 - from.z;
            double lengthSqr = dx * dx + dy * dy + dz * dz;
            if (lengthSqr > 20.25) continue;
            // Vec3.normalize() collapses vectors shorter than 1e-4 to zero, whose dot is 0.0.
            double dot = 0.0;
            if (lengthSqr >= 1.0E-8) {
                dot = (dx * nx + dy * ny + dz * nz) / Math.sqrt(lengthSqr);
            }
            if (dot >= 0.0) {
                this.currentPlacement = new PlacementTarget(new BlockPos(probeOffset.getX(), probeOffset.getY(), probeOffset.getZ()), direction.getOpposite());
                return true;
            }
        }
        return false;
    }

    private boolean shouldBuild() {
        if (mc.player == null || mc.level == null) return false;
        BlockPos below = BlockPos.containing(mc.player.getX(), mc.player.getY() - 0.5, mc.player.getZ());
        return mc.level.isEmptyBlock(below) && this.getPlacementHand() != null;
    }

    private float rotationJitter() {
        if (!this.isAcaMode() || !this.rotationJitter.getValue()) return 0.0f;
        float offset = (float) (Math.random() * this.jitterAmount.getValue().doubleValue());
        return Math.random() > 0.5 ? offset : -offset;
    }

    private void c06Place() {
        if (this.currentPlacement == null || mc.player == null || mc.gameMode == null) return;

        Direction facing = this.currentPlacement.facing;
        if (facing == null) return;
        if (facing == Direction.UP && !mc.player.onGround() && MovementUtil.isMoving()
                && !mc.options.keyJump.isDown() && !this.isAcaMode()) return;

        InteractionHand placementHand = this.getPlacementHand();
        if (placementHand == null) return;

        
        Vec3 faceCenter = getFaceCenter(this.currentPlacement.position, facing);
        Rotation targetRot = RotationUtil.exactRotation(mc.player.getEyePosition(), faceCenter);

        
        if (!RayTraceUtil.canRayTrace(targetRot, facing, this.currentPlacement.position, true)) {
            return;
        }

        
        float origYaw = mc.player.getYRot();
        float origPitch = mc.player.getXRot();

        
        mc.getConnection().send(new ServerboundMovePlayerPacket.PosRot(
                mc.player.getX(), mc.player.getY(), mc.player.getZ(),
                targetRot.getYaw() + rotationJitter(),
                targetRot.getPitch() + rotationJitter(),
                mc.player.onGround()
        ));

        
        BlockHitResult hit = new BlockHitResult(
                getHitVec(this.currentPlacement.position, facing), facing,
                this.currentPlacement.position, false);
        InteractionResult result = mc.gameMode.useItemOn(mc.player, placementHand, hit);

        if (result == InteractionResult.SUCCESS && this.isAcaMode()
                && this.duplicateRotPlace.getValue()) {
            // Optional Kiss compatibility behavior.  The duplicate uses the
            // same hit vector and rotation, matching the original packet order
            // without changing the normal placement target.
            mc.gameMode.useItemOn(mc.player, placementHand, hit);
        }

        if (result == InteractionResult.SUCCESS) {
            if (this.shouldClientSwing()) {
                mc.player.swing(placementHand);
            }
        }

    }

    private void doSnap() {
        if (this.currentPlacement == null || mc.player == null || mc.gameMode == null) return;

        InteractionHand placementHand = this.getPlacementHand();
        if (placementHand == null) return;

        Direction facing = this.currentPlacement.facing;
        boolean jumpHeld = InputConstants.isKeyDown(mc.getWindow().getWindow(), PlatformApi.key(mc.options.keyJump).getValue());
        if (facing == null) return;
        if (facing == Direction.UP && !mc.player.onGround() && MovementUtil.isMoving() && !jumpHeld
                && !this.isAcaMode()) {
            return;
        }
        if (!this.shouldBuild()) return;
        if (!this.isAimingAtPlacementFace()) return;
        Vec3 hitVec = getHitVec(this.currentPlacement.position, facing);
        BlockHitResult hit = new BlockHitResult(hitVec, facing, this.currentPlacement.position, false);
        InteractionResult result = mc.gameMode.useItemOn(mc.player, placementHand, hit);
        if (result == InteractionResult.SUCCESS && this.isAcaMode()
                && this.duplicateRotPlace.getValue()) {
            mc.gameMode.useItemOn(mc.player, placementHand, hit);
        }
        if (result == InteractionResult.SUCCESS && this.shouldClientSwing()) {
            mc.player.swing(placementHand);
        }
    }

    @EventTarget
    public void onRender(RenderEvent event) {
        boolean renderPlacementMarker = this.isAcaMode() && this.arrow.getValue();
        if (!renderPlacementMarker || mc.player == null || mc.level == null
                || this.currentPlacement == null) {
            return;
        }

        PoseStack poseStack = event.poseStack();
        poseStack.pushPose();
        RenderSystem.disableDepthTest();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.setShader(GameRenderer::getPositionShader);

        Tesselator tesselator = RenderSystem.renderThreadTesselator();
        BufferBuilder bufferBuilder = tesselator.getBuilder();
        RenderSystem.setShaderColor(1.0f, 55.0f / 255.0f, 100.0f / 255.0f, 130.0f / 255.0f);
        RenderUtil.drawBoxVerts(
                bufferBuilder,
                poseStack.last().pose(),
                new AABB(this.currentPlacement.position.relative(this.currentPlacement.facing)));

        RenderSystem.disableBlend();
        RenderSystem.enableDepthTest();
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        poseStack.popPose();
    }

    public int getHotbarBlockCount() {
        return countHotbarBlockCount();
    }

    /** Number of placeable blocks present in the hotbar and offhand when this enable cycle began. */
    public int getActivationHotbarBlockCount() {
        if (mc.player == null) return activationHotbarBlockCount;
        if (!activationHotbarCaptured) {
            activationHotbarBlockCount = countHotbarBlockCount();
            activationHotbarCaptured = true;
        }
        return activationHotbarBlockCount;
    }

    private int countHotbarBlockCount() {
        if (mc.player == null) return 0;
        int total = 0;
        for (int i = 0; i < 9; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (this.isScaffoldPlaceableBlock(stack)) {
                total += stack.getCount();
            }
        }
        ItemStack offhand = mc.player.getOffhandItem();
        if (this.isScaffoldPlaceableBlock(offhand)) {
            total += offhand.getCount();
        }
        return total;
    }

    private boolean shouldYieldToKillAura() {
        return mc.player != null
                && KillAura.INSTANCE != null
                && KillAura.INSTANCE.shouldTakeScaffoldRotation();
    }

    /** Matches the slot chosen for placement even while the held-item renderer is spoofed. */
    public ItemStack getPlacementBlock() {
        if (mc.player == null) return ItemStack.EMPTY;
        ItemStack offhand = mc.player.getOffhandItem();
        if (this.isScaffoldPlaceableBlock(offhand)) return offhand.copyWithCount(1);
        int slot = this.findPlacementSlot();
        return slot < 0 ? ItemStack.EMPTY : mc.player.getInventory().getItem(slot).copyWithCount(1);
    }

    private int findPlacementSlot() {
        if (mc.player == null) return -1;
        for (int i = 0; i < 9; i++) {
            if (this.isScaffoldPlaceableBlock(mc.player.getInventory().getItem(i))) return i;
        }
        return -1;
    }

    private boolean isPlaceableBlock(ItemStack stack) {
        if (stack == null || stack.isEmpty()
                || !(stack.getItem() instanceof BlockItem blockItem)
                || stack.is(Items.TNT)
                || !BlockUtil.isPlaceable(stack)) {
            return false;
        }
        return blockItem.getBlock().defaultBlockState().isCollisionShapeFullBlock(
                EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
    }

    private boolean isScaffoldPlaceableBlock(ItemStack stack) {
        return this.isPlaceableBlock(stack);
    }

    private InteractionHand getPlacementHand() {
        if (mc.player == null) return null;
        if (this.isPlaceableBlock(mc.player.getOffhandItem())) return InteractionHand.OFF_HAND;
        if (this.isPlaceableBlock(mc.player.getMainHandItem())) return InteractionHand.MAIN_HAND;
        return null;
    }

    public static boolean isOnBlockEdge(float inflate) {
        if (mc.level == null || mc.player == null) return false;
        double halfWidth = mc.player.getBbWidth() / 2.0;
        if (inflate >= halfWidth) return true;
        double margin = Math.min(inflate, halfWidth * 0.99);
        Vec3 pos = mc.player.position();
        for (int sx = -1; sx <= 1; sx += 2) {
            for (int sz = -1; sz <= 1; sz += 2) {
                BlockPos corner = BlockPos.containing(
                    pos.x + sx * margin,
                    pos.y - 1.0,
                    pos.z + sz * margin
                );
                BlockState state = mc.level.getBlockState(corner);
                if (!state.entityCanStandOn(mc.level, corner, mc.player)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static Vec3 getFaceCenter(BlockPos pos, Direction direction) {
        return new Vec3(
                pos.getX() + 0.5 + direction.getNormal().getX() * 0.5,
                pos.getY() + 0.5 + direction.getNormal().getY() * 0.5,
                pos.getZ() + 0.5 + direction.getNormal().getZ() * 0.5);
    }

    public static Vec3 getHitVec(BlockPos pos, Direction direction) {
        return getFaceCenter(pos, direction);
    }

    private boolean isAimingAtPlacementFace() {
        if (this.currentPlacement == null || mc.player == null) return false;
        Rotation rotation = RotationHandler.targetRotation;
        if (rotation == null) {
            rotation = this.rots;
        }
        if (rotation == null) return false;
        return RayTraceUtil.canRayTrace(rotation, this.currentPlacement.facing, this.currentPlacement.position, true);
    }

    private record PlacementTarget(BlockPos position, Direction facing) {
    }
}



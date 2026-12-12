package client.sin30.modules.impl.combat;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import client.sin30.event.EventTarget;
import client.sin30.event.impl.AttackEntityEvent;
import client.sin30.event.impl.PacketEvent;
import client.sin30.event.impl.PositionPacketSentEvent;
import client.sin30.event.impl.TickEvent;
import client.sin30.ClientBase;
import client.sin30.modules.Category;
import client.sin30.modules.Module;
import client.sin30.utils.game.TeamUtil;
import client.sin30.settings.impl.BooleanSetting;
import client.sin30.settings.impl.ModeSetting;
import client.sin30.settings.impl.MultiSelectSetting;
import client.sin30.settings.impl.NumberSetting;
import client.sin30.utils.game.RayTraceUtil;
import client.sin30.utils.game.RotationUtil;
import client.sin30.utils.misc.ChatUtil;
import client.sin30.utils.misc.PacketUtil;
import client.sin30.utils.rotation.Rotation;
import client.sin30.utils.rotation.RotationHandler;
import client.sin30.utils.misc.PlatformApi;


public final class Displace extends Module {
    public static Displace INSTANCE;

    public final ModeSetting mode = new ModeSetting("Mode", "Legal", "Packet").withDefault("Legal");
    public final ModeSetting dynamicAngle = new ModeSetting("Dynamic Angle", "Static", "Dynamic").withDefault("Static");
    public final NumberSetting yawOffset = new NumberSetting("Yaw Offset", 90.0, 0.0, 180.0, 1.0,
            () -> this.dynamicAngle.is("Static"));
    
    public final NumberSetting delay = new NumberSetting("Delay", 0.0, 0.0, 10.0, 0.1);
    public final NumberSetting legalTurnSpeed = new NumberSetting("Legal Turn Speed", 45.0, 10.0, 90.0, 5.0,
            () -> this.mode.is("Legal"));
    public final ModeSetting direction = new ModeSetting("Direction", "Left", "Right", "Random").withDefault("Left");
    public final BooleanSetting findVoid = new BooleanSetting("Find Void", false, () -> this.dynamicAngle.is("Static"));
    public final BooleanSetting blink = new BooleanSetting("Blink", false);
    public final BooleanSetting ignoreTeammates = new BooleanSetting("Ignore Teammates", true);
    public final BooleanSetting hasKnockback = new BooleanSetting("Has Knockback", false);
    public final BooleanSetting attackInfo = new BooleanSetting("Attack Info", true);
    public final BooleanSetting players = new BooleanSetting("Players", true);
    public final BooleanSetting mobs = new BooleanSetting("Mobs", false);
    public final BooleanSetting peaceful = new BooleanSetting("Peaceful", false);
    public final BooleanSetting neutral = new BooleanSetting("Neutral", false);
    public final BooleanSetting ignoreInvisible = new BooleanSetting("Ignore Invisible", false);
    public final BooleanSetting ignoreBehindWalls = new BooleanSetting("Ignore Behind Walls", false);
    public final BooleanSetting limitToItems = new BooleanSetting("Limit To Items", false);
    public final MultiSelectSetting allowedItems = new MultiSelectSetting("Allowed Items", "Swords", "Axes").withDefaults("Swords");

    private static final int VOID_SCAN_DIRECTIONS = 32;
    private static final int VOID_SCAN_RINGS = 12;
    private static final int VOID_SCAN_DEPTH = 10;
    private static final double VOID_SCAN_STEP = 0.5;
    private static final int SEQUENCE_TIMEOUT_TICKS = 6;

    private final Queue<Packet<?>> heldPackets = new ConcurrentLinkedQueue<>();
    private State state = State.IDLE;
    private Entity currentTarget;
    private Rotation activeRotation;
    private int tickCounter;
    private boolean attackQueued;
    private boolean attacked;
    private boolean replayingAttack;
    private boolean displaceLeft;
    private float requestedDeflection;
    private AttackReport pendingReport;
    private Rotation legalReturnRotation;
    private Rotation displacedRotation;
    private int sequenceStartedTick;
    private long successCooldownUntilNanos;
    private AttackEntityEvent.Source attackSource = AttackEntityEvent.Source.MANUAL;

    public Displace() {
        super("Displace", Category.COMBAT);
        INSTANCE = this;
    }

    public boolean interceptVanillaAttack() {
        if (this.state != State.IDLE) return true;
        if (!(mc.hitResult instanceof EntityHitResult hit)) return false;
        return this.startDisplace(hit.getEntity());
    }

    @EventTarget(value = 0)
    public void onAttack(AttackEntityEvent event) {
        if (this.replayingAttack || event.source() == AttackEntityEvent.Source.ATTACK_REDUCE) return;
        if (this.state != State.IDLE) {
            event.setCancelled(true);
            return;
        }
        if (this.interceptAttack(event.entity(), event.source())) event.setCancelled(true);
    }

    public boolean interceptAttack(Entity target, AttackEntityEvent.Source source) {
        if (source == AttackEntityEvent.Source.ATTACK_REDUCE) return false;
        if (!this.startDisplace(target)) return false;
        this.attackSource = source;
        return true;
    }

    @EventTarget(value = 3)
    public void onTick(TickEvent event) {
        ++this.tickCounter;
        this.processAttackReport();
        if (this.state == State.IDLE) return;
        if (this.tickCounter - this.sequenceStartedTick > SEQUENCE_TIMEOUT_TICKS) {
            this.resetState();
            return;
        }
        if (mc.player == null || mc.level == null || mc.screen != null
                || !this.isValidTarget(this.currentTarget)) {
            this.resetState();
            return;
        }
        switch (this.state) {
            case DISPLACING -> {
                Rotation displaced = this.displacedRotation;
                if (displaced == null) {
                    this.resetState();
                    return;
                }
                if (this.mode.is("Legal")) {
                    this.applyLegalFrame(displaced);
                } else {
                    this.activeRotation = displaced;
                }
                
                
                
                this.state = State.OUTWARD_SENT_WAIT;
            }
            case RETURNING -> {
                
                
                Rotation target = this.firstHitboxRotation(this.currentTarget,
                        this.activeRotation != null ? this.activeRotation
                                : new Rotation(mc.player.getYRot(), mc.player.getXRot()));
                if (target == null) {
                    
                    
                    
                    this.restoreWithoutAttack();
                    return;
                }
                if (this.mode.is("Legal")) this.applyLegalFrame(target);
                else this.activeRotation = target;

                







                this.sendQueuedAttack();
                this.state = State.HIT_SENT_WAIT;
            }
            case RESTORING -> this.restoreWithoutAttack();
            case OUTWARD_SENT_WAIT, HIT_SENT_WAIT, RESTORE_SENT_WAIT -> { }
            default -> { }
        }
    }

    @EventTarget(value = 0)
    public void onPositionPacketSent(PositionPacketSentEvent event) {
        if (this.state == State.OUTWARD_SENT_WAIT) {
            this.state = State.RETURNING;
            return;
        }
        if (this.state == State.HIT_SENT_WAIT) {
            this.state = State.RESTORING;
            return;
        }
        if (this.state == State.RESTORE_SENT_WAIT) {
            this.resetState();
        }
    }

    @EventTarget(value = 0)
    public void onPacket(PacketEvent event) {
        if (event.isIncoming() || event.isCancelled() || !this.isClientToServerPacket(event.getPacket())) return;
        if (AttackEntityEvent.currentSource() == AttackEntityEvent.Source.ATTACK_REDUCE) return;

        






        if (this.state != State.IDLE && this.attackQueued && !this.replayingAttack
                && this.isAttackPacket(event.getPacket())) {
            event.setCancelled(true);
            return;
        }

        if (!this.blink.getValue() || this.state == State.IDLE || this.replayingAttack) return;
        event.setCancelled(true);
        this.heldPackets.offer(event.getPacket());
        if (this.isAttackPacket(event.getPacket())) this.flushHeldPackets();
    }

    public Rotation getActiveRotation() {
        return this.state == State.IDLE ? null : this.activeRotation;
    }

    public boolean isFlicking() {
        return this.state != State.IDLE;
    }

    @Override
    protected void onEnable() {
        this.resetState();
        this.tickCounter = 0;
        this.successCooldownUntilNanos = 0L;
        this.normalizeDelaySetting();
    }

    @Override
    protected void onDisable() {
        this.resetState();
        this.pendingReport = null;
        this.successCooldownUntilNanos = 0L;
    }

    @EventTarget
    public void onWorldChange(client.sin30.event.impl.WorldChangeEvent event) {
        this.heldPackets.clear();
        this.resetState();
        this.pendingReport = null;
        this.successCooldownUntilNanos = 0L;
    }

    @EventTarget
    public void onDisconnect(client.sin30.event.impl.DisconnectEvent event) { this.onWorldChange(null); }

    private boolean startDisplace(Entity candidate) {
        if (!this.isEnabled()) return false;
        if (this.state != State.IDLE || !this.canStart() || !this.isValidTarget(candidate)) return false;
        boolean kbEnchant = EnchantmentHelper.getItemEnchantmentLevel(Enchantments.KNOCKBACK,
                mc.player.getMainHandItem()) > 0;
        if (this.hasKnockback.getValue() && !kbEnchant) return false;
        this.currentTarget = candidate;
        this.attackQueued = true;
        this.attacked = false;
        this.replayingAttack = false;
        this.attackSource = AttackEntityEvent.Source.MANUAL;
        this.requestedDeflection = 0.0f;
        this.sequenceStartedTick = this.tickCounter;
        this.state = State.DISPLACING;
        this.displaceLeft = switch (this.direction.getValue()) {
            case "Right" -> false;
            case "Random" -> ThreadLocalRandom.current().nextBoolean();
            default -> true;
        };
        this.activeRotation = this.currentManagedRotation();
        this.legalReturnRotation = new Rotation(mc.player.getYRot(), mc.player.getXRot())
                .snapToSensitivity(mc.options.sensitivity().get().floatValue());
        this.displacedRotation = this.resolveDisplaceRotation(this.legalReturnRotation);
        this.requestedDeflection = this.displacedRotation == null ? 0.0f
                : Mth.wrapDegrees(this.displacedRotation.getYaw() - this.legalReturnRotation.getYaw());
        this.heldPackets.clear();
        return true;
    }

    private boolean applyLegalStep(Rotation target) {
        if (mc.player == null || target == null) return false;
        float configuredSpeed = this.legalTurnSpeed.getValue().floatValue();
        
        
        
        
        float maxYawStep = Mth.clamp(configuredSpeed * 2.6f, 72.0f, 180.0f);
        float maxPitchStep = Mth.clamp(configuredSpeed * 1.8f, 48.0f, 120.0f);
        float yaw = this.smoothMouseAxis(mc.player.getYRot(), target.getYaw(), maxYawStep, true);
        float pitch = this.smoothMouseAxis(mc.player.getXRot(), target.getPitch(), maxPitchStep, false);
        Rotation stepped = new Rotation(yaw, Mth.clamp(pitch, -90.0f, 90.0f))
                .snapToSensitivity(mc.options.sensitivity().get().floatValue());
        mc.player.setYRot(stepped.getYaw());
        mc.player.setXRot(stepped.getPitch());
        mc.player.yHeadRot = stepped.getYaw();
        return Math.abs(Mth.wrapDegrees(target.getYaw() - stepped.getYaw())) < 0.75f
                && Math.abs(target.getPitch() - stepped.getPitch()) < 0.75f;
    }

    private void applyLegalFrame(Rotation target) {
        if (mc.player == null || target == null) return;
        float yaw = this.unwrapYaw(mc.player.getYRot(), target.getYaw());
        Rotation frame = new Rotation(yaw, Mth.clamp(target.getPitch(), -90.0f, 90.0f))
                .snapToSensitivity(mc.options.sensitivity().get().floatValue());
        mc.player.setYRot(frame.getYaw());
        mc.player.setXRot(frame.getPitch());
        mc.player.yHeadRot = frame.getYaw();
        this.activeRotation = frame;
    }

    private float smoothMouseAxis(float current, float target, float maxStep, boolean wrap) {
        float delta = wrap ? Mth.wrapDegrees(target - current) : target - current;
        float distance = Math.abs(delta);
        
        
        if (distance < 0.75f) return current + delta;

        
        
        
        float step = Mth.clamp(distance * 0.78f, 4.0f, maxStep);
        if (step >= distance) return current + delta;
        return current + Math.copySign(step, delta);
    }

    private float rotationDistance(float yaw, float pitch, Rotation target) {
        float yawDelta = Mth.wrapDegrees(target.getYaw() - yaw);
        float pitchDelta = target.getPitch() - pitch;
        return (float) Math.sqrt(yawDelta * yawDelta + pitchDelta * pitchDelta);
    }

    private boolean canStart() {
        return this.isEnabled() && mc.player != null && mc.level != null && mc.gameMode != null
                && mc.screen == null && !this.isSuccessCooldownActive()
                && this.hasAllowedItem();
    }

    private boolean hasAllowedItem() {
        if (!this.limitToItems.getValue()) return true;
        Object item = mc.player.getMainHandItem().getItem();
        return this.allowedItems.isSelected("Swords") && item instanceof SwordItem
                || this.allowedItems.isSelected("Axes") && item instanceof AxeItem;
    }

    private boolean isValidTarget(Entity entity) {
        if (entity == null || entity == mc.player || !entity.isAlive() || entity.isSpectator()
                || !(entity instanceof LivingEntity) || mc.player.distanceTo(entity) > 9.0f) return false;
        if (this.ignoreInvisible.getValue() && entity.isInvisible()) return false;
        if (this.ignoreBehindWalls.getValue() && !mc.player.hasLineOfSight(entity)) return false;
        if (entity instanceof Player player) {
            if (!this.players.getValue()) return false;
            return !this.ignoreTeammates.getValue() || !TeamUtil.isSameTeam(player);
        }
        if (entity instanceof Monster) return this.mobs.getValue();
        if (entity instanceof Animal) return this.peaceful.getValue();
        if (entity instanceof Mob) return this.neutral.getValue();
        return false;
    }

    private Rotation resolveDisplaceRotation(Rotation baseRotation) {
        Float voidYaw = this.findVoid.getValue() || this.dynamicAngle.is("Dynamic")
                ? this.findVoidYaw(this.currentTarget) : null;
        float yaw;
        if (voidYaw != null) yaw = voidYaw;
        else {
            float offset = this.yawOffset.getValue().floatValue();
            yaw = baseRotation.getYaw() + (this.displaceLeft ? -offset : offset);
        }
        Rotation target = this.rotationToTarget(this.currentTarget);
        float pitch = target != null ? target.getPitch() : mc.player.getXRot();
        
        
        float verticalArc = Mth.clamp(Math.abs(Mth.wrapDegrees(yaw - baseRotation.getYaw())) / 90.0f,
                0.0f, 2.0f) * 1.75f;
        pitch += this.displaceLeft ? verticalArc : -verticalArc;
        yaw = this.unwrapYaw(baseRotation.getYaw(), yaw);
        return new Rotation(yaw, Mth.clamp(pitch, -90.0f, 90.0f))
                .snapToSensitivity(mc.options.sensitivity().get().floatValue());
    }

    private Rotation rotationToTarget(Entity entity) {
        if (mc.player == null || entity == null) return null;
        Vec3 eye = mc.player.getEyePosition();
        Rotation wrapped = RotationUtil.exactRotation(eye, RotationUtil.closestPoint(eye, entity.getBoundingBox()));
        wrapped.setYaw(this.unwrapYaw(mc.player.getYRot(), wrapped.getYaw()));
        return wrapped.snapToSensitivity(mc.options.sensitivity().get().floatValue());
    }

    private Rotation firstHitboxRotation(Entity entity, Rotation from) {
        if (mc.player == null || entity == null || from == null) return null;
        Rotation centre = this.rotationToTarget(entity);
        if (centre == null) return null;
        if (this.hitsTarget(from, entity)) return from;
        
        
        if (!this.hitsTarget(centre, entity)) return null;

        float yawDelta = Mth.wrapDegrees(centre.getYaw() - from.getYaw());
        float pitchDelta = centre.getPitch() - from.getPitch();
        Rotation hit = centre;
        
        
        float low = 0.0f, high = 1.0f;
        for (int i = 0; i < 12; ++i) {
            float t = (low + high) * 0.5f;
            Rotation probe = new Rotation(from.getYaw() + yawDelta * t, from.getPitch() + pitchDelta * t)
                    .snapToSensitivity(mc.options.sensitivity().get().floatValue());
            if (this.hitsTarget(probe, entity)) {
                hit = probe;
                high = t;
            } else low = t;
        }
        return hit;
    }

    private boolean hitsTarget(Rotation rotation, Entity target) {
        if (rotation == null || target == null || mc.player == null || mc.gameMode == null) return false;
        
        
        
        
        double range = PlatformApi.entityReach(mc.player);
        return RayTraceUtil.rayTraceForEntity(rotation, range, 0.0f, mc.player, target, false)
                instanceof EntityHitResult hit && hit.getEntity() == target;
    }

    private float unwrapYaw(float reference, float yaw) {
        return reference + Mth.wrapDegrees(yaw - reference);
    }

    private Rotation currentManagedRotation() {
        if (RotationHandler.sentRotation != null) return RotationHandler.sentRotation.clone();
        return new Rotation(mc.player.getYRot(), mc.player.getXRot());
    }

    private Float findVoidYaw(Entity entity) {
        if (entity == null || mc.level == null || mc.player == null) return null;
        double bestScore = Double.MAX_VALUE, bestX = 0.0, bestZ = 0.0;
        for (int ring = 1; ring <= VOID_SCAN_RINGS; ++ring) {
            double radius = ring * VOID_SCAN_STEP;
            boolean found = false;
            for (int i = 0; i < VOID_SCAN_DIRECTIONS; ++i) {
                double radians = Math.PI * 2.0 * i / VOID_SCAN_DIRECTIONS;
                double x = entity.getX() + Math.cos(radians) * radius;
                double z = entity.getZ() + Math.sin(radians) * radius;
                if (!this.isVoidColumn(x, entity.getY(), z)) continue;
                double dx = x - mc.player.getX(), dz = z - mc.player.getZ();
                double score = radius * radius * 1000.0 + dx * dx + dz * dz;
                if (score < bestScore) {
                    bestScore = score;
                    bestX = x;
                    bestZ = z;
                    found = true;
                }
            }
            if (found) break;
        }
        if (bestScore == Double.MAX_VALUE) return null;
        double targetDx = entity.getX() - mc.player.getX(), targetDz = entity.getZ() - mc.player.getZ();
        double voidDx = bestX - mc.player.getX(), voidDz = bestZ - mc.player.getZ();
        this.displaceLeft = targetDx * voidDz - targetDz * voidDx < 0.0;
        return (float) (Math.toDegrees(Math.atan2(bestZ - entity.getZ(), bestX - entity.getX())) - 90.0);
    }

    private boolean isVoidColumn(double x, double y, double z) {
        int bx = Mth.floor(x), bz = Mth.floor(z), startY = Mth.floor(y) - 1;
        int endY = Math.max(mc.level.getMinBuildHeight(), startY - VOID_SCAN_DEPTH);
        for (int by = startY; by >= endY; --by) {
            if (!mc.level.isEmptyBlock(new BlockPos(bx, by, bz))) return false;
        }
        return true;
    }

    private boolean sendQueuedAttack() {
        if (!this.attackQueued || this.attacked || !this.isValidTarget(this.currentTarget)
                || this.activeRotation == null || !this.hitsTarget(this.activeRotation, this.currentTarget)) {
            this.attackQueued = false;
            return false;
        }
        LivingEntity livingTarget = (LivingEntity) this.currentTarget;
        this.pendingReport = new AttackReport(
                this.currentTarget.getId(),
                this.currentTarget.getName().getString(),
                this.currentTarget.getX(),
                this.currentTarget.getZ(),
                (float) Math.toDegrees(Math.atan2(this.currentTarget.getZ() - mc.player.getZ(),
                        this.currentTarget.getX() - mc.player.getX())),
                livingTarget.hurtTime,
                livingTarget.getHealth(),
                this.requestedDeflection,
                this.displaceLeft ? "Left" : "Right",
                this.tickCounter);
        
        
        Rotation attackRotation = this.displacedRotation;
        if (attackRotation != null) {
            







            ClientBase.yaw = attackRotation.getYaw();
            RotationHandler.setTargetRotation(attackRotation);
            RotationHandler.sentRotation = attackRotation.clone();
        }
        this.replayingAttack = true;
        try {
            if (this.attackSource == AttackEntityEvent.Source.KILL_AURA) {
                KillAura aura = KillAura.INSTANCE;
                if (aura == null || !aura.isEnabled()) return false;
                AttackEntityEvent.runAs(this.attackSource, () -> mc.gameMode.attack(mc.player, this.currentTarget));
                aura.completeDisplaceAttack(this.currentTarget);
            } else {
                mc.gameMode.attack(mc.player, this.currentTarget);
                mc.player.swing(InteractionHand.MAIN_HAND);
            }
        } finally {
            this.replayingAttack = false;
        }
        this.attacked = true;
        this.attackQueued = false;
        return true;
    }

    private void processAttackReport() {
        AttackReport report = this.pendingReport;
        if (report == null || mc.level == null) return;
        int elapsed = this.tickCounter - report.startTick;
        Entity entity = mc.level.getEntity(report.targetId);
        boolean hitObserved = entity instanceof LivingEntity living
                && (living.hurtTime > report.initialHurtTime || living.getHealth() < report.initialHealth)
                || entity != null && !entity.isAlive();
        if (entity != null && hitObserved && elapsed >= 1) {
            double dx = entity.getX() - report.initialX;
            double dz = entity.getZ() - report.initialZ;
            if (dx * dx + dz * dz >= 0.001225) {
                float movementYaw = (float) Math.toDegrees(Math.atan2(dz, dx));
                float actual = Mth.wrapDegrees(movementYaw - report.normalKnockbackYaw);
                boolean sameSide = Math.signum(actual) == Math.signum(report.requestedDeflection)
                        || Math.abs(report.requestedDeflection) < 1.0f;
                boolean changed = sameSide && Math.abs(actual) >= 5.0f;
                this.pendingReport = null;
                if (changed) this.beginSuccessCooldown();
                if (this.attackInfo.getValue()) {
                    String status = changed ? "§aSuccess" : "§eNo shift";
                    ChatUtil.print(false, status + " | " + report.targetName + " | " + report.direction + " |");
                }
                return;
            }
        }
        if (elapsed >= 8) {
            if (this.attackInfo.getValue()) {
                String status = hitObserved ? "§eHit · no sample" : "§cMiss";
                ChatUtil.print(false, status + " | " + report.targetName + " | " + report.direction + " |");
            }
            this.pendingReport = null;
        }
    }

    private boolean isSuccessCooldownActive() {
        return this.successCooldownUntilNanos > System.nanoTime();
    }

    private void normalizeDelaySetting() {
        double value = this.delay.getValue().doubleValue();
        
        
        if (value > 10.0) value = Math.max(0.1, Math.round(value / 100.0) / 10.0);
        value = Math.max(0.0, Math.min(10.0, Math.round(value * 10.0) / 10.0));
        this.delay.setValue(value);
    }

    private void beginSuccessCooldown() {
        double seconds = this.delay.getValue().doubleValue();
        if (seconds <= 0.0) return;
        this.successCooldownUntilNanos = System.nanoTime() + (long) (seconds * 1_000_000_000.0);
        
        
        
        if (this.state != State.IDLE) this.resetState();
    }

    private void restoreWithoutAttack() {
        this.attackQueued = false;
        Rotation restore = this.legalReturnRotation;
        if (restore == null) {
            this.resetState();
            return;
        }
        if (this.mode.is("Legal")) this.applyLegalFrame(restore);
        else this.activeRotation = restore;
        this.state = State.RESTORE_SENT_WAIT;
    }

    private boolean isAttackPacket(Packet<?> packet) {
        return packet.getClass().getName().contains("ServerboundInteractPacket");
    }

    private boolean isClientToServerPacket(Packet<?> packet) {
        return packet != null && packet.getClass().getSimpleName().startsWith("Serverbound");
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void flushHeldPackets() {
        if (mc.getConnection() == null) {
            this.heldPackets.clear();
            return;
        }
        Packet<?> packet;
        while ((packet = this.heldPackets.poll()) != null) {
            Packet raw = packet;
            PacketUtil.queuedPackets.add(raw);
            mc.getConnection().send(raw);
        }
    }

    private void resetState() {
        if (!this.heldPackets.isEmpty()) this.flushHeldPackets();
        if (this.state != State.IDLE && this.mode.is("Legal") && mc.player != null && this.legalReturnRotation != null) {
            this.applyLegalFrame(this.legalReturnRotation);
        }
        this.state = State.IDLE;
        this.currentTarget = null;
        this.activeRotation = null;
        this.attackQueued = false;
        this.attacked = false;
        this.replayingAttack = false;
        this.attackSource = AttackEntityEvent.Source.MANUAL;
        this.legalReturnRotation = null;
        this.displacedRotation = null;
        this.sequenceStartedTick = 0;
    }

    private enum State { IDLE, DISPLACING, OUTWARD_SENT_WAIT, RETURNING, HIT_SENT_WAIT, RESTORING, RESTORE_SENT_WAIT }

    private record AttackReport(int targetId, String targetName, double initialX, double initialZ,
                                float normalKnockbackYaw, int initialHurtTime, float initialHealth,
                                float requestedDeflection, String direction, int startTick) { }
}

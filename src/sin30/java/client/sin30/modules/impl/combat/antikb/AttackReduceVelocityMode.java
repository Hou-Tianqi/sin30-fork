package client.sin30.modules.impl.combat.antikb;

import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundChunksBiomesPacket;
import net.minecraft.network.protocol.game.ClientboundContainerClosePacket;
import net.minecraft.network.protocol.game.ClientboundDamageEventPacket;
import net.minecraft.network.protocol.game.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerChatPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerCombatKillPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetChunkCacheCenterPacket;
import net.minecraft.network.protocol.game.ClientboundSetChunkCacheRadiusPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetHealthPacket;
import net.minecraft.network.protocol.game.ClientboundSetPlayerTeamPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import client.sin30.event.impl.DisconnectEvent;
import client.sin30.event.impl.EntityHurtEvent;
import client.sin30.event.impl.GameTickEvent;
import client.sin30.event.impl.MotionEvent;
import client.sin30.event.impl.PreMotionEvent;
import client.sin30.event.impl.ReceivePacketEvent;
import client.sin30.event.impl.RotationEvent;
import client.sin30.event.impl.SprintEvent;
import client.sin30.event.impl.StrafeEvent;
import client.sin30.event.impl.TickEvent;
import client.sin30.modules.impl.combat.AntiKB;
import client.sin30.modules.impl.combat.KillAura;
import client.sin30.utils.game.RotationUtil;
import client.sin30.utils.misc.ChatUtil;
import client.sin30.utils.rotation.Rotation;
import client.sin30.utils.rotation.RotationHandler;
import client.sin30.utils.misc.PlatformApi;

/** Exact behavioural port of AttackReduce 3.3's Velocity module. */
public final class AttackReduceVelocityMode extends AntiKBMode {
    public static AttackReduceVelocityMode INSTANCE;
    private final Queue<Packet<ClientGamePacketListener>> packetQueue = new ConcurrentLinkedQueue<>();
    private final Map<Entity, Vec3> predictedPositions = new ConcurrentHashMap<>();

    private boolean velocityApplied;
    private boolean buffering;
    private boolean receivedVelocity;
    private boolean positionCorrection;
    private int bufferTicks;
    private int velocityTicks;
    private int missingTargetTicks;
    private int attacksRemaining;
    private boolean directAttackPending;
    private boolean lastALink;
    private long releaseAt = -1L;
    private Entity auraTarget;

    public AttackReduceVelocityMode() {
        super("AttackReduce");
        INSTANCE = this;
    }

    @Override public String getName() { return "AttackReduce"; }
    @Override public boolean isActive() { return this.buffering; }
    public float bufferProgress() {
        return Math.min(1, (float) this.bufferTicks / Math.max(1, AntiKB.INSTANCE.attackReduceTimeout.getValue().intValue()));
    }
    @Override public void onEnable() {
        this.reset(true);
        this.lastALink = AntiKB.INSTANCE.isAttackReduceALink();
    }
    @Override public void onDisable() { this.reset(true); }
    @Override public void onDisconnect(DisconnectEvent event) { this.reset(false); }
    @Override public void onRotation(RotationEvent event) { }
    @Override public void onPreMotion(PreMotionEvent event) { }
    @Override public void onGameTick(GameTickEvent event) { }
    @Override public void onMotion(MotionEvent event) { }

    @Override
    public void onEntityHurt(EntityHurtEvent event) {
        if (mc.player == null || event.entity() != mc.player) return;

        Entity attacker = event.damageSource().getEntity();
        if (attacker == null) attacker = event.damageSource().getDirectEntity();
        if (attacker == null || attacker == mc.player || !attacker.isAlive()) return;

        // The damage event is the authoritative source for who caused this
        // knockback. Replace the previous cached target immediately so a new
        // attacker does not inherit the prior ALink target for one more hit.
        this.auraTarget = attacker;
        this.missingTargetTicks = 0;
        this.updateAttackReduceRotation();
    }

    @Override
    public void onReceivePacket(ReceivePacketEvent event) {
        if (mc.player == null || mc.level == null) return;
        if (client.sin30.network.PacketHandlerUtil.mustBypassCombatBuffer(event.getPacket())) {
            this.reset(false);
            return;
        }
        this.syncALinkState();
        Packet<ClientGamePacketListener> packet = event.getPacket();
        this.updateTargetFromDamagePacket(packet);
        this.auraTarget = this.resolveLinkTarget();

        // Without ALink, let the velocity packet pass through unchanged. The
        // follow-up attack is scheduled independently and waits for the live
        // target, crosshair and sprint conditions on a later client tick.
        if (!AntiKB.INSTANCE.isAttackReduceALink()) {
            if (packet instanceof ClientboundSetEntityMotionPacket velocity
                    && velocity.getId() == mc.player.getId()) {
                this.directAttackPending = true;
                this.attacksRemaining = Math.max(0,
                        AntiKB.INSTANCE.attackReduceAttackAmount.getValue().intValue());
                this.missingTargetTicks = 0;
                this.auraTarget = null;
            }
            return;
        }

        if (packet instanceof ClientboundPlayerPositionPacket) {
            this.positionCorrection = true;
            if (this.buffering) this.flush();
            this.reset(false);
            return;
        }

        if (this.shouldAbort()) {
            this.reset(true);
            return;
        }

        if (packet instanceof ClientboundSetEntityMotionPacket velocity
                && velocity.getId() == mc.player.getId()) {
            if (!this.buffering) {
                this.buffering = true;
                this.bufferTicks = 0;
            }
            event.setCancelled(true);
            this.packetQueue.add(packet);
            this.updateAttackReduceRotation();
            // Velocity is in AttackReduce's allow-list; do not let this branch fall
            // through and enqueue it a second time.
            return;
        }

        if (this.isAllowedPacket(packet) || !this.buffering) return;
        this.trackPrediction(packet);
        event.setCancelled(true);
        this.packetQueue.add(packet);
    }

    @Override
    public void onTick(TickEvent event) {
        if (mc.player == null) return;
        this.syncALinkState();
        if (!AntiKB.INSTANCE.isAttackReduceALink()) {
            this.processDirectAttack();
            return;
        }
        this.finishVelocityReleaseIfReady();
        this.auraTarget = this.resolveLinkTarget();
        this.updateAttackReduceRotation();
        if (this.receivedVelocity && ++this.velocityTicks >= 5) {
            this.receivedVelocity = false;
        }

        if (this.shouldAbort() || this.missingTargetTicks >= 3) {
            this.reset(true);
            return;
        }

        if (this.buffering) {
            this.velocityApplied = true;
            this.attacksRemaining = 0;
            if (this.bufferTicks >= AntiKB.INSTANCE.attackReduceTimeout.getValue().intValue()) {
                this.reset(true);
                return;
            }
            this.bufferTicks++;
            if (this.isAimingAtAuraTarget() && mc.player.isSprinting()
                    && (mc.player.onGround() || AntiKB.INSTANCE.attackReduceAirMode.is("Air"))) {
                this.attacksRemaining = AntiKB.INSTANCE.attackReduceAttackAmount.getValue().intValue();
                this.missingTargetTicks = 0;
                this.buffering = false;
                this.flush();
            }
        }

        if (this.attacksRemaining > 0) {
            if (!this.isAimingAtAuraTarget()) {
                this.missingTargetTicks++;
                this.debug("target");
                return;
            }
            if (!mc.player.isSprinting()) {
                this.debug("sprint");
                return;
            }
            if (this.auraTarget != null && mc.gameMode != null) {
                client.sin30.event.impl.AttackEntityEvent.runAs(client.sin30.event.impl.AttackEntityEvent.Source.ATTACK_REDUCE,
                        () -> mc.gameMode.attack(mc.player, this.auraTarget));
                mc.player.swing(InteractionHand.MAIN_HAND);
                this.attacksRemaining--;
            }
        } else if (this.velocityApplied && this.releaseAt == -1L) {
            this.releaseAt = System.currentTimeMillis() + 10L;
        }
    }

    @Override
    public void onStrafe(StrafeEvent event) {
        if (mc.player == null) return;
        if (this.velocityApplied && AntiKB.INSTANCE.attackReduceMovementFix.getValue()
                && (!this.buffering || this.isAimingAtAuraTarget())) {
            event.setForward(1.0f);
            event.setStrafe(0.0f);
        }
        if (this.receivedVelocity && mc.player.isSprinting()) {
            event.setSprinting(true);
            this.receivedVelocity = false;
        }
    }

    @Override
    public void onSprint(SprintEvent event) {
        this.finishVelocityReleaseIfReady();
    }

    private void finishVelocityReleaseIfReady() {
        if (this.releaseAt != -1L
                && (System.currentTimeMillis() >= this.releaseAt
                || mc != null && mc.options.keyUp.isDown())) {
            this.velocityApplied = false;
            this.releaseAt = -1L;
        }
    }

    private void syncALinkState() {
        boolean currentALink = AntiKB.INSTANCE.isAttackReduceALink();
        if (currentALink == this.lastALink) return;

        // If ALink is disabled while a velocity is queued, apply that packet
        // once before dropping the queue so the normal client knockback path
        // remains authoritative. Switching in the other direction discards
        // any direct-attack state from the non-ALink path.
        if (this.lastALink && !currentALink && this.buffering) {
            this.flush();
        }
        this.reset(false);
        this.lastALink = currentALink;
    }

    /**
     * Non-ALink AttackReduce path. The server velocity packet is passed
     * through normally; only the configured follow-up attacks are deferred
     * until the target, crosshair and sprint state are valid.
     */
    private void processDirectAttack() {
        if (!this.directAttackPending || this.attacksRemaining <= 0
                || mc.player == null || mc.gameMode == null) {
            if (this.directAttackPending && this.attacksRemaining <= 0) {
                this.directAttackPending = false;
                this.auraTarget = null;
            }
            return;
        }

        this.auraTarget = this.resolveLinkTarget();
        if (this.auraTarget == null) {
            this.debug("target");
            return;
        }
        if (!this.isAimingAtAuraTarget()) {
            this.debug("target");
            return;
        }
        if (!mc.player.isSprinting()) {
            this.debug("sprint");
            return;
        }

        client.sin30.event.impl.AttackEntityEvent.runAs(client.sin30.event.impl.AttackEntityEvent.Source.ATTACK_REDUCE,
                () -> mc.gameMode.attack(mc.player, this.auraTarget));
        mc.player.swing(InteractionHand.MAIN_HAND);
        this.attacksRemaining--;
        if (this.attacksRemaining <= 0) {
            this.directAttackPending = false;
            this.auraTarget = null;
            this.missingTargetTicks = 0;
        }
    }

    private void handleAppliedVelocity(ClientboundSetEntityMotionPacket velocity) {
        if (mc.player == null || velocity.getId() != mc.player.getId()) return;
        if (AntiKB.INSTANCE.isAttackReduceRotateActive()) {
            if (this.auraTarget == null) {
                float yaw = (float) Math.toDegrees(Math.atan2(
                        velocity.getXa() / 8000.0,
                        -(velocity.getZa() / 8000.0)));
                AntiKB.rotation = new Rotation(yaw, mc.player.getXRot());
            }
            this.velocityApplied = true;
        }
        this.receivedVelocity = true;
        this.velocityTicks = 0;
    }

    private boolean shouldAbort() {
        return mc.player == null || mc.player.isUsingItem()
                || client.sin30.modules.impl.movement.NoSlow.isAttackReduceSessionActive()
                || client.sin30.modules.impl.movement.Scaffold.INSTANCE != null && client.sin30.modules.impl.movement.Scaffold.INSTANCE.isEnabled()
                || this.positionCorrection || mc.getConnection() == null
                || this.auraTarget == null;
    }

    private Entity resolveLinkTarget() {
        // Keep the entity captured when the velocity packet arrived.  The
        // damage event is authoritative when a second entity attacks while
        // ALink is still buffering, so the cached target must win over a
        // stale KillAura selection.
        if (this.isLinkTargetUsable(this.auraTarget)) return this.auraTarget;
        if (this.isLinkTargetUsable(KillAura.target)) return KillAura.target;
        if (mc.hitResult instanceof EntityHitResult hit
                && hit.getEntity() instanceof LivingEntity living && this.isLinkTargetUsable(living)) {
            return living;
        }
        return null;
    }

    private void updateTargetFromDamagePacket(Packet<?> packet) {
        if (!(packet instanceof ClientboundDamageEventPacket damage)
                || mc.player == null || mc.level == null
                || damage.entityId() != mc.player.getId()) return;

        Entity attacker = entityForDamageId(damage.sourceCauseId());
        if (attacker == null) attacker = entityForDamageId(damage.sourceDirectId());
        if (attacker == null || attacker == mc.player || !attacker.isAlive()) return;

        // This packet identifies the entity that caused this exact damage
        // instance. Replace the previous AttackReduce target before the
        // matching velocity packet is processed.
        this.auraTarget = attacker;
        this.missingTargetTicks = 0;
        this.updateAttackReduceRotation();
    }

    private Entity entityForDamageId(int entityId) {
        return entityId < 0 || mc.level == null ? null : mc.level.getEntity(entityId);
    }

    private boolean isLinkTargetUsable(Entity entity) {
        if (entity == null || !entity.isAlive() || mc.player == null) return false;
        double reach = Math.max(0.0, PlatformApi.entityReach(mc.player)) + 0.35;
        return mc.player.distanceToSqr(entity) <= reach * reach;
    }

    private void updateAttackReduceRotation() {
        if (AntiKB.INSTANCE.isAttackReduceRotateActive()
                && this.auraTarget != null
                && (this.buffering || this.attacksRemaining > 0)) {
            AntiKB.rotation = RotationUtil.entityRotation(this.auraTarget);
        } else {
            AntiKB.rotation = null;
        }
    }

    private boolean isAimingAtAuraTarget() {
        if (mc.player == null || this.auraTarget == null) return false;
        HitResult hit = mc.hitResult;
        if (hit instanceof EntityHitResult entityHit
                && entityHit.getEntity() == this.auraTarget) return true;

        // RotationHandler applies AntiKB.rotation after this module's normal
        // tick callback, so mc.hitResult describes the pre-turn view.  The
        // requested ALink rotation is the authoritative aim for this gate;
        // waiting for the old movement rotation makes moving counterattacks
        // stall until the player stops or turns manually.
        Rotation requestedRotation = AntiKB.rotation != null
                ? AntiKB.rotation : RotationHandler.sentRotation;
        if (!AntiKB.INSTANCE.isAttackReduceRotateActive() || requestedRotation == null
                || mc.level == null) return false;
        Vec3 eye = mc.player.getEyePosition();
        double reach = Math.max(0.0, PlatformApi.entityReach(mc.player)) + 0.05;
        Vec3 end = eye.add(RotationUtil.directionFromRotation(requestedRotation).scale(reach));
        var targetHit = this.auraTarget.getBoundingBox().clip(eye, end);
        if (targetHit.isEmpty()) return false;

        HitResult blockHit = mc.level.clip(new ClipContext(
                eye, targetHit.get(), ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE, mc.player));
        return blockHit == null || blockHit.getType() == HitResult.Type.MISS
                || blockHit.getLocation().distanceToSqr(eye) + 1.0E-5
                >= targetHit.get().distanceToSqr(eye);
    }

    private void flush() {
        while (!this.packetQueue.isEmpty()) {
            Packet<ClientGamePacketListener> packet = this.packetQueue.poll();
            if (packet == null || mc.getConnection() == null) continue;
            try {
                packet.handle(mc.getConnection());
                if (packet instanceof ClientboundSetEntityMotionPacket velocity) {
                    this.handleAppliedVelocity(velocity);
                }
            } catch (Exception ignored) { }
        }
    }

    private void reset(boolean flushQueue) {
        if (flushQueue && !this.packetQueue.isEmpty()) this.flush();
        else if (!flushQueue) this.packetQueue.clear();
        this.buffering = false;
        this.velocityApplied = false;
        this.receivedVelocity = false;
        this.positionCorrection = false;
        this.predictedPositions.clear();
        this.releaseAt = -1L;
        this.bufferTicks = 0;
        this.velocityTicks = 0;
        this.missingTargetTicks = 0;
        this.attacksRemaining = 0;
        this.directAttackPending = false;
        this.auraTarget = null;
        AntiKB.rotation = null;
    }

    private boolean isAllowedPacket(Packet<?> packet) {
        // World state must stay live while ALink is buffering combat traffic.
        // Delaying a chunk or light packet leaves a hole around the player until
        // the velocity buffer releases, which can happen after the server has
        // already moved the client to another area.
        if (isWorldStatePacket(packet)) return true;
        return packet instanceof ClientboundSetEntityMotionPacket
                || packet instanceof ClientboundSetHealthPacket
                || packet instanceof ClientboundPlayerPositionPacket
                || packet instanceof ClientboundSoundPacket
                || packet instanceof ClientboundPlayerChatPacket
                || packet instanceof ClientboundPlayerCombatKillPacket
                || packet instanceof ClientboundContainerClosePacket
                || packet instanceof ClientboundDamageEventPacket
                || packet instanceof ClientboundHurtAnimationPacket
                || packet instanceof ClientboundSetTitleTextPacket
                || packet instanceof ClientboundSetPlayerTeamPacket
                || packet instanceof ClientboundSystemChatPacket
                || packet instanceof ClientboundDisconnectPacket
                || packet instanceof ClientboundAnimatePacket animation
                && mc.player != null && animation.getId() != mc.player.getId();
    }

    private boolean isWorldStatePacket(Packet<?> packet) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            for (Packet<?> child : bundle.subPackets()) {
                if (isWorldStatePacket(child)) return true;
            }
            return false;
        }
        return packet instanceof ClientboundLevelChunkWithLightPacket
                || packet instanceof ClientboundForgetLevelChunkPacket
                || packet instanceof ClientboundLightUpdatePacket
                || packet instanceof ClientboundChunksBiomesPacket
                || packet instanceof ClientboundSetChunkCacheCenterPacket
                || packet instanceof ClientboundSetChunkCacheRadiusPacket
                || packet instanceof ClientboundBlockUpdatePacket
                || packet instanceof ClientboundSectionBlocksUpdatePacket
                || packet instanceof ClientboundBlockEntityDataPacket;
    }

    private void trackPrediction(Packet<?> packet) {
        // AttackReduce records relative/absolute entity positions while buffering so
        // its optional Prediction renderer follows queued server movement.  The
        // Forge port keeps the same lifetime and data surface; normal entity
        // packets are replayed from packetQueue at release.
        if (!AntiKB.INSTANCE.attackReducePrediction.getValue()) return;
        // 1.20.1's relative movement packet fields are mapping-specific.  Keep
        // the last live position as a stable prediction anchor.
        for (Entity entity : mc.level.entitiesForRendering()) {
            this.predictedPositions.putIfAbsent(entity, entity.position());
        }
    }

    private void debug(String text) {
        if (AntiKB.INSTANCE.attackReduceDebug.getValue()) {
            String targetName = "target".equals(text) && this.auraTarget != null
                    ? this.auraTarget.getName().getString() : "none";
            ChatUtil.addMessage(debugMessage(text, targetName));
        }
    }

    private static Component debugMessage(String text, String targetName) {
        MutableComponent message = Component.literal("[sin30°] ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal(text).withStyle(
                        "target".equals(text) || "sprint".equals(text)
                                ? ChatFormatting.GOLD : ChatFormatting.WHITE));
        if ("target".equals(text)) {
            message.append(Component.literal(": " + targetName).withStyle(ChatFormatting.WHITE));
        }
        return message;
    }
}


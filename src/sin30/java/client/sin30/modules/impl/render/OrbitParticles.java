package client.sin30.modules.impl.render;

import client.sin30.event.EventPriority;
import client.sin30.event.EventTarget;
import client.sin30.event.impl.PacketEvent;
import client.sin30.event.impl.RenderEvent;
import client.sin30.event.impl.WorldChangeEvent;
import client.sin30.modules.Category;
import client.sin30.modules.Module;
import client.sin30.render.orbit.BakedBladeShape;
import client.sin30.render.orbit.BladeOrbit;
import client.sin30.render.orbit.OrbitMotion;
import client.sin30.render.orbit.OrbitMotion.Point;
import client.sin30.render.orbit.OrbitView;
import client.sin30.render.orbit.TargetOrbit;
import client.sin30.render.sin30.OrbitParticleRenderer;
import client.sin30.render.sin30.OrbitParticleRenderer.Pass;
import client.sin30.settings.impl.ColorSetting;
import client.sin30.settings.impl.NumberSetting;
import client.sin30.utils.misc.PlatformApi;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import io.netty.buffer.Unpooled;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

public final class OrbitParticles extends Module {
    private static final long SWORD = 1, PLAYER = 2;
    private static OrbitParticles active;

    public final ColorSetting color = new ColorSetting("Color", 0xFFB4C4FF);
    public final NumberSetting size = new NumberSetting("Size", .075, .03, .18, .005);
    public final NumberSetting heldRadius = new NumberSetting("Held radius", .8, .3, 1.8, .05);
    public final NumberSetting attackRadius = new NumberSetting("Attack radius", .8, .3, 1.8, .05);
    public final NumberSetting speed = new NumberSetting("Speed", 1, .25, 3, .05);
    public final NumberSetting trail = new NumberSetting("Trail length", .45, .1, 1, .05);
    public final NumberSetting attackDuration = new NumberSetting("Attack duration", 1.8, .5, 4, .1);

    private final OrbitMotion motion = new OrbitMotion();
    private final OrbitView view = new OrbitView();
    private final Point[] homes = new Point[OrbitMotion.COUNT];
    private final AtomicReference<Attack> attack = new AtomicReference<>();
    private OrbitParticleRenderer renderer;
    private ClientLevel world;
    private LocalPlayer owner;
    private LivingEntity target;
    private Point previous;
    private long began, attackUntil, bladeTime;
    private BakedModel measuredModel;
    private BladeOrbit bladeShape = BladeOrbit.GENERATED;
    private boolean drawInHand, capturedHand;

    private record Attack(ClientLevel world, LocalPlayer owner, PacketEvent event, ServerboundInteractPacket packet, long time) {}

    public OrbitParticles() { super("Orbit Particles", Category.RENDER); }

    @Override protected void onEnable() { reset(); active = this; }
    @Override protected void onDisable() {
        active = null;
        reset();
        world = null;
        owner = null;
        releaseRenderer();
    }

    private void releaseRenderer() {
        OrbitParticleRenderer previousRenderer = renderer;
        renderer = null;
        if (previousRenderer == null) return;
        if (RenderSystem.isOnRenderThread()) previousRenderer.close();
        else RenderSystem.recordRenderCall(previousRenderer::close);
    }

    public static void resetResources() {
        if (active != null) { active.reset(); active.releaseRenderer(); }
    }

    private void reset() {
        world = mc == null ? null : mc.level;
        owner = mc == null ? null : mc.player;
        motion.clear();
        view.reset();
        attack.set(null);
        target = null;
        previous = null;
        began = System.nanoTime();
        bladeTime = attackUntil = 0;
        measuredModel = null;
        bladeShape = BladeOrbit.GENERATED;
        drawInHand = capturedHand = false;
    }

    @EventTarget public void onWorldChange(WorldChangeEvent event) { reset(); }

    /** Observe the existing outgoing attack notification. Resolve the entity on the render thread. */
    @EventTarget(EventPriority.LOWEST)
    public void observeAttack(PacketEvent event) {
        if (event.isIncoming() || event.isCancelled() || !(event.getPacket() instanceof ServerboundInteractPacket packet)) return;
        packet.dispatch(new ServerboundInteractPacket.Handler() {
            @Override public void onInteraction(InteractionHand hand) {}
            @Override public void onInteraction(InteractionHand hand, Vec3 hit) {}
            @Override public void onAttack() {
                attack.set(new Attack(mc.level, mc.player, event, packet, System.nanoTime()));
            }
        });
    }

    private void updateTarget(long now, boolean holdingSword) {
        Attack hit = attack.getAndSet(null);
        if (holdingSword && hit != null && hit.world == world && hit.owner == owner
                && !hit.event.isCancelled() && hit.event.getPacket() == hit.packet) {
            // The 1.20.1 packet exposes a ServerLevel lookup. Its first wire field is the entity ID.
            FriendlyByteBuf copy = new FriendlyByteBuf(Unpooled.buffer(16));
            try {
                hit.packet.write(copy);
                Entity entity = world.getEntity(copy.readVarInt());
                if (entity instanceof LivingEntity living && living != owner && living.isAlive()) {
                    target = living;
                    attackUntil = hit.time + (long) (attackDuration.getValue().doubleValue() * 1e9);
                }
            } finally { copy.release(); }
        }
        if (target != null && (!holdingSword || now >= attackUntil || target.level() != world
                || target.isRemoved() || !target.isAlive() || owner.distanceToSqr(target) > 24 * 24)) {
            target = null;
        }
    }

    private boolean firstPerson() {
        return mc.options.getCameraType().isFirstPerson() && mc.getCameraEntity() == owner
                && !mc.options.hideGui && !owner.isSleeping();
    }
    private static boolean isSword(ItemStack stack) { return stack.getItem() instanceof SwordItem; }
    private double seconds(long now) { return (now - began) * 1e-9; }
    private double swordRadius() {
        double glow = OrbitParticleRenderer.handGlowRadius(size.getValue().doubleValue());
        return bladeShape.radius(heldRadius.getValue().doubleValue(), view.glowInModel(glow));
    }
    private static Point point(Vec3 pos) { return new Point(pos.x, pos.y, pos.z); }

    private TargetOrbit targetOrbit(LivingEntity entity, float partial) {
        Vec3 shift = entity.getPosition(partial).subtract(entity.position());
        var box = entity.getBoundingBox().move(shift);
        return TargetOrbit.fit(point(box.getCenter()), box.getXsize(), box.getYsize(), box.getZsize(),
                attackRadius.getValue().doubleValue() / .8);
    }

    @EventTarget(EventPriority.LOW)
    public void world(RenderEvent event) {
        drawInHand = capturedHand = false;
        if (world != mc.level || owner != mc.player) reset();
        if (owner == null || world == null || !owner.isAlive() || owner.isSpectator()) {
            if (previous != null) reset();
            return;
        }
        if (mc.isPaused()) return;
        Point player = point(owner.getPosition(event.partialTick()));
        if (previous != null && player.subtract(previous).lengthSquared() > 12 * 12) reset();
        previous = player;
        long now = System.nanoTime();
        if (!view.world(new Matrix4f(RenderSystem.getModelViewMatrix()).mul(event.poseStack().last().pose()),
                event.projection(), point(mc.gameRenderer.getMainCamera().getPosition()))) return;

        boolean holdingSword = isSword(owner.getMainHandItem());
        updateTarget(now, holdingSword);
        if (!holdingSword || !firstPerson()) {
            view.forgetHand();
            bladeTime = 0;
        }
        double speedValue = speed.getValue().doubleValue(), radius = heldRadius.getValue().doubleValue();
        boolean swordHome = target == null && bladeTime != 0 && now - bladeTime < OrbitMotion.STALE_NS
                && view.swordHomes(homes, bladeShape, seconds(now), speedValue, swordRadius());
        if (swordHome && motion.settledAt(SWORD, now)) {
            // The hand pass uses a fresh depth buffer. The returning tail still belongs to the world.
            if (motion.hasReturnTrail()) draw(Pass.RETURN_TAIL, now, view.handWorldSize(size.getValue().doubleValue()));
            drawInHand = true;
            return;
        }
        long key = target != null ? ((long) target.getId() << 2) | 3 : swordHome ? SWORD : PLAYER;
        double drawSize = size.getValue().doubleValue();
        if (swordHome) drawSize += (view.handWorldSize(drawSize) - drawSize) * motion.progressTo(key, now);
        TargetOrbit path = target == null ? null : targetOrbit(target, event.partialTick());
        if (path != null) {
            for (int i = 0; i < homes.length; i++)
                homes[i] = path.at(i, seconds(now), speedValue);
        } else if (!swordHome) {
            for (int i = 0; i < homes.length; i++)
                homes[i] = player.add(OrbitMotion.aroundPlayer(i, seconds(now), speedValue, radius, owner.getBbHeight()));
        }
        if (path != null && motion.settledAt(key, now)) {
            motion.updateTarget(now, key, homes, trail.getValue().doubleValue(), path,
                    (i, stamp) -> OrbitMotion.attackTrack(i, seconds(stamp), speedValue));
        } else {
            motion.update(now, key, homes, trail.getValue().doubleValue());
        }
        draw(Pass.WORLD, now, drawSize);
    }

    /** Called with the actual first-person pose, including swing, handedness and model overrides. */
    public static void captureBlade(LivingEntity entity, ItemStack stack, ItemDisplayContext context,
                                    boolean leftHand, PoseStack poses) {
        OrbitParticles module = active;
        if (module == null || module.owner == null || entity != module.owner || entity != mc.player
                || !entity.isAlive() || entity.isSpectator() || !module.firstPerson() || mc.isPaused()
                || !isSword(stack) || !isSword(entity.getMainHandItem())) return;
        ItemDisplayContext main = entity.getMainArm() == HumanoidArm.RIGHT
                ? ItemDisplayContext.FIRST_PERSON_RIGHT_HAND : ItemDisplayContext.FIRST_PERSON_LEFT_HAND;
        if (context != main) return;
        var model = mc.getItemRenderer().getModel(stack, entity.level(), entity, entity.getId() + context.ordinal());
        poses.pushPose();
        try {
            BakedModel displayed = PlatformApi.applyTransform(model, context, poses, leftHand);
            if (displayed != module.measuredModel) {
                module.bladeShape = BakedBladeShape.measure(displayed, stack);
                module.measuredModel = displayed;
            }
            Matrix4f blade = new Matrix4f(RenderSystem.getModelViewMatrix()).mul(poses.last().pose());
            if (module.view.blade(blade, RenderSystem.getProjectionMatrix())) {
                module.bladeTime = System.nanoTime();
                module.capturedHand = true;
            }
        } finally { poses.popPose(); }
    }

    /** Vanilla has flushed both held items and their depth buffer at this point. */
    public static void finishHands() {
        OrbitParticles module = active;
        if (module == null || !module.drawInHand || !module.capturedHand) return;
        module.drawInHand = false;
        long now = System.nanoTime();
        double speed = module.speed.getValue().doubleValue(), radius = module.swordRadius();
        BladeOrbit orbit = module.bladeShape;
        if (module.view.swordHomes(module.homes, orbit, module.seconds(now), speed, radius)) {
            module.motion.updateHand(now, SWORD, module.homes, module.trail.getValue().doubleValue());
            module.draw(Pass.HAND, now, module.size.getValue().doubleValue());
        }
    }

    private void draw(Pass pass, long now, double radius) {
        if (renderer == null) renderer = new OrbitParticleRenderer();
        renderer.draw(view, motion, pass, now, trail.getValue().doubleValue(), radius, color.getValue(),
                (float) Math.min(1, (now - began) / 180_000_000.0));
    }
}

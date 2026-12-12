package client.sin30.modules.impl.world;

import client.sin30.event.EventTarget;
import client.sin30.event.impl.DisconnectEvent;
import client.sin30.event.impl.PacketEvent;
import client.sin30.event.impl.RenderEvent;
import client.sin30.event.impl.TickEvent;
import client.sin30.event.impl.WorldChangeEvent;
import client.sin30.modules.Category;
import client.sin30.modules.Module;
import client.sin30.render.esp.GlowAabbRenderer;
import client.sin30.settings.impl.BooleanSetting;
import client.sin30.settings.impl.ModeSetting;
import client.sin30.settings.impl.NumberSetting;
import client.sin30.utils.game.PlayerUtil;
import client.sin30.utils.game.RotationUtil;
import client.sin30.utils.misc.Assets;
import client.sin30.utils.rotation.Rotation;
import client.sin30.utils.rotation.RotationHandler;
import client.sin30.utils.misc.PlatformApi;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import net.minecraft.client.KeyMapping;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Collections;

/**
 * Port of Bed Defender script for the sin30 module/event API.
 * The bundled bed_defenses.json is the source script's complete template set.
 */
public final class AutoProtectBed extends Module {
    public static AutoProtectBed INSTANCE;

    private static final String CATALOG_PATH = "/assets/sin30/bed_defenses.json";
    private static final Map<String, List<DefenseEntry>> DEFENSES = loadDefenses();
    private static final String[] DEFENSE_NAMES = DEFENSES.isEmpty()
            ? new String[]{"No Defenses Found"}
            : DEFENSES.keySet().toArray(String[]::new);
    private static final Direction[] CANDIDATE_FACES = {
            Direction.DOWN, Direction.UP, Direction.SOUTH,
            Direction.NORTH, Direction.WEST, Direction.EAST
    };
    private static final double REACH = 4.5;
    private static final double INSET = 0.05;
    private static final double STEP = 0.2;
    private static final int GRID = (int) Math.round(1.0 / STEP);

    public final BooleanSetting onlyTopBeds = new BooleanSetting("Only Top Beds", true);
    public final NumberSetting delayAfterSwap = new NumberSetting("Delay After Swap", 0, 0, 10, 1);
    public final NumberSetting delayAfterAiming = new NumberSetting("Delay After Aiming", 0, 0, 10, 1);
    public final NumberSetting sneakHoldTicks = new NumberSetting("Sneak Hold Ticks", 5, 0, 20, 1);
    public final NumberSetting fov = new NumberSetting("FOV", 180, 0, 180, 1);
    public final ModeSetting defenseMode = new ModeSetting("Defense", DEFENSE_NAMES).withDefault(DEFENSE_NAMES[0]);

    private int stepIndex;
    private boolean started;
    private boolean sneaked;
    private boolean pendingPlace;
    private String lockedDirection = "";
    private BlockPos origin;
    private BlockPos hitPos;
    private Direction hitFace;
    private Vec3 placePos;
    private BlockPos renderTarget;
    private float serverYaw;
    private float serverPitch;
    private int swapTicks;
    private int aimTicks;
    private int sneakHoldTicksRemaining;
    private List<DefenseEntry> defense = List.of();
    private final Map<String, Integer> inventoryCache = new HashMap<>();
    private final GlowAabbRenderer glowRenderer = new GlowAabbRenderer();

    public AutoProtectBed() {
        super("AutoProtectBed", Category.GHOST);
        INSTANCE = this;
    }

    @Override
    protected void onEnable() {
        resetRuntime();
        String selected = defenseMode.getValue();
        this.defense = DEFENSES.getOrDefault(selected, List.of());
        if (this.defense.isEmpty()) {
            setEnabled(false);
            return;
        }
        if (mc.player != null) {
            this.serverYaw = mc.player.getYRot();
            this.serverPitch = mc.player.getXRot();
        }
    }

    @Override
    protected void onDisable() {
        releaseSneak();
        resetRuntime();
        glowRenderer.close();
    }

    @Override
    protected boolean keepRegisteredWhenDisabled() {
        return true;
    }

    @EventTarget(value = 2)
    public void onTick(TickEvent event) {
        if (!isEnabled()) return;
        if (mc.player == null || mc.level == null || mc.gameMode == null || mc.screen != null) {
            RotationHandler.requestRotation(null);
            releaseSneak();
            return;
        }
        tickSneak();
        if (pendingPlace) {
            pendingPlace = false;
            placePendingBlock();
        }
        if (!started) {
            BedAnchor bed = findBed(8);
            if (bed == null) {
                targetRotation = null;
                return;
            }
            origin = bed.origin();
            lockedDirection = bed.direction();
            started = true;
        }
        while (stepIndex < defense.size()) {
            BlockPos target = origin.offset(rotateOffset(defense.get(stepIndex).offset(), lockedDirection));
            if (mc.level.getBlockState(target).isAir()) break;
            stepIndex++;
        }
        if (stepIndex >= defense.size()) {
            setEnabled(false);
            return;
        }
        BlockPos target = origin.offset(rotateOffset(defense.get(stepIndex).offset(), lockedDirection));
        renderTarget = target;
        Rotation chosen = choosePlacementRotation(target);
        targetRotation = chosen;
        if (chosen != null) RotationHandler.requestRotation(chosen);
    }

    /** RotationHandler consumes this from the world-module priority list. */
    public Rotation getTargetRotation() {
        return targetRotation;
    }

    private Rotation targetRotation;

    @EventTarget
    public void onPacket(PacketEvent event) {
        if (event.isIncoming() || !(event.getPacket() instanceof ServerboundMovePlayerPacket move)
                || !move.hasRotation()) return;
        this.serverYaw = move.getYRot(0.0f);
        this.serverPitch = move.getXRot(0.0f);
    }

    @EventTarget
    public void onWorldChange(WorldChangeEvent event) {
        resetRuntime();
        releaseSneak();
    }

    @EventTarget
    public void onDisconnect(DisconnectEvent event) {
        resetRuntime();
        releaseSneak();
    }

    @EventTarget
    public void onRender(RenderEvent event) {
        if (!isEnabled() || renderTarget == null || mc.gameRenderer == null) return;
        glowRenderer.render(event,
                List.of(new GlowAabbRenderer.Box(new AABB(renderTarget), 0xFFFFFFFF)),
                false, true, 14.0f, 100.0f);
    }

    /** Snapshot consumed by the shared BlockIn-style module status card. */
    public record Status(String defense, int placed, int total, String phase, String block, boolean warning) { }

    public Status statusCard() {
        if (!isEnabled()) return null;
        int total = defense.size();
        int placed = Math.max(0, Math.min(stepIndex, total));
        String selected = defenseMode.getValue();
        if (mc.player == null || mc.level == null) {
            return new Status(selected, placed, total, "Waiting", "", false);
        }
        if (!started) return new Status(selected, placed, total, "Finding bed", "", false);
        if (placed >= total) return new Status(selected, placed, total, "Complete", "", false);
        String block = defense.get(placed).block();
        boolean missing = getMatchingInventorySlot(block) < 0;
        if (missing) return new Status(selected, placed, total, "Missing block", block, true);
        String phase = pendingPlace ? "Placing" : sneaked ? "Sneaking"
                : swapTicks > 0 ? "Switching" : targetRotation == null ? "Aiming" : "Ready";
        return new Status(selected, placed, total, phase, block, false);
    }

    public boolean onPhysicalMouse(long window, int button, int action) {
        if (!isEnabled() || mc.player == null || mc.level == null || mc.screen != null
                || mc.getWindow() == null || window != mc.getWindow().getWindow()
                || (button != GLFW.GLFW_MOUSE_BUTTON_LEFT && button != GLFW.GLFW_MOUSE_BUTTON_RIGHT)) return false;
        if (button == GLFW.GLFW_MOUSE_BUTTON_LEFT) mc.options.keyAttack.setDown(false);
        if (button == GLFW.GLFW_MOUSE_BUTTON_RIGHT) mc.options.keyUse.setDown(false);
        return true;
    }

    private Rotation choosePlacementRotation(BlockPos target) {
        Rotation base = new Rotation(serverYaw, serverPitch);
        Rotation direct = attemptPlace(base, target);
        if (direct != null) return direct;

        Vec3 eye = mc.player.getEyePosition();
        float currentYaw = wrapYaw(mc.player.getYRot());
        float currentPitch = mc.player.getXRot();
        float maxYaw = fov.getValue().floatValue();
        float maxPitch = Math.min(maxYaw, 90.0f);
        List<RotationCandidate> candidates = new ArrayList<>((GRID + 1) * (GRID + 1) * 6);

        for (Direction face : CANDIDATE_FACES) {
            BlockPos support = target.relative(face.getOpposite());
            BlockState supportState = mc.level.getBlockState(support);
            if (supportState.isAir()) continue;
            if (onlyTopBeds.getValue() && supportState.getBlock() instanceof BedBlock && face != Direction.UP) continue;
            for (int row = 0; row <= GRID; row++) {
                boolean leftToRight = (row & 1) == 0;
                double v = clamp01(row * STEP + jitter(STEP * 0.2));
                for (int col = 0; col <= GRID; col++) {
                    double cu = clamp01(col * STEP + jitter(STEP * 0.2));
                    double u = leftToRight ? cu : 1.0 - cu;
                    Vec3 point = facePoint(support, face, u, v);
                    Rotation rotation = RotationUtil.exactRotation(eye, point);
                    float yaw = wrapYaw(rotation.getYaw());
                    float pitch = rotation.getPitch();
                    if (Math.abs(wrapDelta(currentYaw, yaw)) > maxYaw
                            || Math.abs(pitch - currentPitch) > maxPitch
                            || Math.abs(pitch) > 90.0f) continue;
                    double cost = Math.abs(wrapDelta(wrapYaw(serverYaw), yaw))
                            + Math.abs(pitch - serverPitch) - (face == Direction.UP ? 0.25 : 0.0);
                    candidates.add(new RotationCandidate(cost, yaw, pitch));
                }
            }
        }
        candidates.sort(Comparator.comparingDouble(RotationCandidate::cost));
        for (RotationCandidate candidate : candidates) {
            float yaw = unwrapYaw(candidate.yaw(), serverYaw);
            Rotation attempt = attemptPlace(new Rotation(yaw, candidate.pitch()), target);
            if (attempt != null) return attempt;
        }
        return null;
    }

    private Rotation attemptPlace(Rotation rotation, BlockPos target) {
        BlockHitResult hit = rayCastBlock(REACH, rotation.getYaw(), rotation.getPitch());
        if (hit == null || !hit.getBlockPos().relative(hit.getDirection()).equals(target)) return null;
        BlockState support = mc.level.getBlockState(hit.getBlockPos());
        if (onlyTopBeds.getValue() && support.getBlock() instanceof BedBlock && hit.getDirection() != Direction.UP) return null;
        String blockName = defense.get(stepIndex).block();
        int desiredSlot = getMatchingInventorySlot(blockName);
        if (desiredSlot == -1) {
            setEnabled(false);
            return null;
        }
        if (mc.player.getInventory().selected != desiredSlot) {
            mc.player.getInventory().selected = desiredSlot;
            PlayerUtil.sendCarriedItem();
            swapTicks = delayAfterSwap.getValue().intValue();
        }
        if (!(mc.player.getMainHandItem().getItem() instanceof BlockItem)
                || !mc.level.getBlockState(target).canBeReplaced()) return null;
        if (swapTicks > 0) {
            swapTicks--;
            return rotation;
        }
        if (support.getBlock() instanceof BedBlock && !sneaked) {
            setSneak(true);
            sneakHoldTicksRemaining = sneakHoldTicks.getValue().intValue();
            return rotation;
        }
        if (aimTicks > 0 || Math.abs(rotation.getYaw() - serverYaw) > 25.0f
                || Math.abs(rotation.getPitch() - serverPitch) > 25.0f) {
            aimTicks--;
            return rotation;
        }
        aimTicks = delayAfterAiming.getValue().intValue();
        hitPos = hit.getBlockPos();
        hitFace = hit.getDirection();
        placePos = hit.getLocation();
        pendingPlace = true;
        return rotation;
    }

    private void placePendingBlock() {
        if (hitPos == null || hitFace == null || placePos == null || mc.gameMode == null || mc.player == null) return;
        BlockHitResult hit = new BlockHitResult(placePos, hitFace, hitPos, false);
        InteractionResult result = mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, hit);
        if (result.consumesAction()) {
            mc.player.swing(InteractionHand.MAIN_HAND);
            stepIndex++;
        }
        hitPos = null;
        hitFace = null;
        placePos = null;
    }

    private BlockHitResult rayCastBlock(double reach, float yaw, float pitch) {
        Vec3 eye = mc.player.getEyePosition();
        Vec3 end = eye.add(Vec3.directionFromRotation(pitch, yaw).scale(reach));
        BlockHitResult hit = mc.level.clip(new ClipContext(eye, end,
                ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, mc.player));
        return hit.getType() == HitResult.Type.BLOCK ? hit : null;
    }

    private BedAnchor findBed(int range) {
        BlockPos player = mc.player.blockPosition();
        for (int x = player.getX() - range; x <= player.getX() + range; x++) {
            for (int y = player.getY() - range; y <= player.getY() + range; y++) {
                for (int z = player.getZ() - range; z <= player.getZ() + range; z++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    BlockState state = mc.level.getBlockState(pos);
                    if (!(state.getBlock() instanceof BedBlock)) continue;
                    Direction facing = state.getValue(BedBlock.FACING);
                    BlockPos other = state.getValue(BedBlock.PART) == BedPart.HEAD
                            ? pos.relative(facing.getOpposite()) : pos.relative(facing);
                    if (!(mc.level.getBlockState(other).getBlock() instanceof BedBlock)) continue;
                    BlockPos head = state.getValue(BedBlock.PART) == BedPart.HEAD ? pos : other;
                    // Templates put the head at z=0 and the foot at z=1 before rotation.
                    // Keep that origin stable regardless of which end the player approaches.
                    return new BedAnchor(head, facing.getName());
                }
            }
        }
        return null;
    }

    private int getMatchingInventorySlot(String blockName) {
        String key = blockName.toLowerCase(Locale.ROOT);
        Integer cached = inventoryCache.get(key);
        if (cached != null && cached >= 0 && cached < 9 && matchesBlock(mc.player.getInventory().getItem(cached), key)) return cached;
        for (int slot = 0; slot < 9; slot++) {
            if (matchesBlock(mc.player.getInventory().getItem(slot), key)) {
                inventoryCache.put(key, slot);
                return slot;
            }
        }
        return -1;
    }

    private static boolean matchesBlock(ItemStack stack, String token) {
        if (stack == null || stack.isEmpty() || !(stack.getItem() instanceof BlockItem)) return false;
        ResourceLocation key = BuiltInRegistries.ITEM.getKey(stack.getItem());
        String path = key.getPath().toLowerCase(Locale.ROOT);
        if (path.equals(token) || path.endsWith("_" + token)) return true;
        return switch (token) {
            case "wool" -> path.endsWith("_wool");
            case "stained_glass" -> path.endsWith("_stained_glass");
            case "planks" -> path.endsWith("_planks");
            default -> false;
        };
    }

    private void tickSneak() {
        if (!sneaked) return;
        if (sneakHoldTicksRemaining > 0) sneakHoldTicksRemaining--;
        else releaseSneak();
    }

    private void setSneak(boolean pressed) {
        if (mc.options == null) return;
        KeyMapping.set(PlatformApi.key(mc.options.keyShift), pressed);
        mc.options.keyShift.setDown(pressed);
        sneaked = pressed;
    }

    private void releaseSneak() {
        if (mc.options != null) {
            KeyMapping.set(PlatformApi.key(mc.options.keyShift), false);
            mc.options.keyShift.setDown(false);
        }
        sneaked = false;
        sneakHoldTicksRemaining = 0;
    }

    private void resetRuntime() {
        stepIndex = 0;
        started = false;
        pendingPlace = false;
        lockedDirection = "";
        origin = null;
        hitPos = null;
        hitFace = null;
        placePos = null;
        renderTarget = null;
        swapTicks = 0;
        aimTicks = delayAfterAiming.getValue().intValue();
        inventoryCache.clear();
        targetRotation = null;
    }

    private static Vec3 facePoint(BlockPos support, Direction face, double u, double v) {
        double x, y, z;
        if (face == Direction.DOWN || face == Direction.UP) {
            x = support.getX() + u;
            z = support.getZ() + v;
            y = support.getY() + (face == Direction.UP ? 1.0 - INSET - 1.0e-3 : INSET + 1.0e-3);
        } else if (face == Direction.SOUTH || face == Direction.NORTH) {
            x = support.getX() + u;
            y = support.getY() + v;
            z = support.getZ() + (face == Direction.SOUTH ? 1.0 - INSET - 1.0e-3 : INSET + 1.0e-3);
        } else {
            z = support.getZ() + u;
            y = support.getY() + v;
            x = support.getX() + (face == Direction.EAST ? 1.0 - INSET - 1.0e-3 : INSET + 1.0e-3);
        }
        return new Vec3(x, y, z);
    }

    private static BlockPos rotateOffset(BlockPos offset, String direction) {
        int x = offset.getX(), y = offset.getY(), z = offset.getZ();
        return switch (direction) {
            case "south" -> new BlockPos(-x, y, -z);
            case "east" -> new BlockPos(-z, y, x);
            case "west" -> new BlockPos(z, y, -x);
            default -> new BlockPos(x, y, z);
        };
    }

    private static float wrapYaw(float yaw) {
        return ((yaw % 360.0f) + 540.0f) % 360.0f - 180.0f;
    }

    private static float wrapDelta(float base, float target) {
        return wrapYaw(target - base);
    }

    private static float unwrapYaw(float yaw, float previous) {
        return previous + wrapDelta(previous, yaw);
    }

    private static double clamp01(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    private static double jitter(double range) {
        return (Math.random() * 2.0 - 1.0) * range;
    }

    private static Map<String, List<DefenseEntry>> loadDefenses() {
        Map<String, List<DefenseEntry>> loaded = new LinkedHashMap<>();
        try (InputStream input = Assets.open(CATALOG_PATH)) {
            if (input == null) return loaded;
            JsonElement root = JsonParser.parseReader(new InputStreamReader(input, StandardCharsets.UTF_8));
            if (!root.isJsonObject()) return loaded;
            root.getAsJsonObject().entrySet().forEach(entry -> {
                if (!entry.getValue().isJsonArray()) return;
                List<DefenseEntry> entries = new ArrayList<>();
                entry.getValue().getAsJsonArray().forEach(value -> {
                    if (!value.isJsonObject()) return;
                    var object = value.getAsJsonObject();
                    if (!object.has("block") || !object.has("x") || !object.has("y") || !object.has("z")) return;
                    entries.add(new DefenseEntry(object.get("block").getAsString(),
                            new BlockPos(object.get("x").getAsInt(), object.get("y").getAsInt(), object.get("z").getAsInt())));
                });
                if (!entries.isEmpty()) loaded.put(entry.getKey(), List.copyOf(entries));
            });
        } catch (Exception ignored) {
            loaded.clear();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(loaded));
    }

    private record DefenseEntry(String block, BlockPos offset) { }
    private record BedAnchor(BlockPos origin, String direction) { }
    private record RotationCandidate(double cost, float yaw, float pitch) { }
}

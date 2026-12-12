package client.sin30.modules.impl.world;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.client.KeyMapping;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.BrewingStandBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.DispenserBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.DropperBlock;
import net.minecraft.world.level.block.EnchantmentTableBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.JukeboxBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;
import client.sin30.event.EventTarget;
import client.sin30.event.impl.TickEvent;
import client.sin30.modules.Category;
import client.sin30.modules.Module;
import client.sin30.modules.impl.movement.Scaffold;
import client.sin30.modules.impl.player.AutoWeb;
import client.sin30.settings.impl.BooleanSetting;
import client.sin30.settings.impl.NumberSetting;
import client.sin30.utils.game.BlockUtil;
import client.sin30.utils.game.RotationUtil;
import client.sin30.utils.rotation.Rotation;
import client.sin30.utils.rotation.RotationHandler;
import client.sin30.utils.misc.PlatformApi;

/** Sin30 bS Block In port adapted to Minecraft 1.20.1. */
public final class BlockIn extends Module {
    public static BlockIn INSTANCE;

    private static final Direction[] HORIZONTALS = {
            Direction.EAST, Direction.SOUTH, Direction.WEST, Direction.NORTH
    };
    private static final SupportOffset[] SUPPORTS = {
            new SupportOffset(0, 1, 0, Direction.DOWN),
            new SupportOffset(0, -1, 0, Direction.UP),
            new SupportOffset(0, 0, -1, Direction.SOUTH),
            new SupportOffset(0, 0, 1, Direction.NORTH),
            new SupportOffset(1, 0, 0, Direction.WEST),
            new SupportOffset(-1, 0, 0, Direction.EAST)
    };
    private static final double REACH = 4.5;
    private static final double GRID_INSET = 0.05;
    private static final double GRID_STEP = 0.2;
    private static final int GRID_N = (int)Math.round(1.0 / GRID_STEP);
    private static final float FAR_THRESHOLD = 30.0f;

    public final NumberSetting speed = new NumberSetting("Speed", 10, 1, 30, 1);
    public final NumberSetting randomization = new NumberSetting("Randomization", 10, 0, 100, 1);
    public final NumberSetting rotationTolerance = new NumberSetting("Rotation Tolerance", 25, 20, 100, 1);
    public final BooleanSetting ignoreBlocks = new BooleanSetting("Ignore Blocks", false);

    public Rotation targetRotation;

    private boolean placing;
    private boolean slotWasSwapped;
    private int previousSlot = -1;
    private int plannedSlot = -1;
    private boolean placeQueued;
    private BlockPos targetHitPos;
    private Direction targetSide;
    private float aimYaw;
    private float aimPitch;
    private BlockPos hitAt;
    private Direction hitSide;
    private Vec3 placeAt;
    private float fillCount;
    private boolean lastTargetAdjacent;

    public BlockIn() {
        super("BlockIn", Category.GHOST);
        INSTANCE = this;
    }

    @Override
    protected void onEnable() {
        this.resetRuntime();
        if (Scaffold.INSTANCE != null && Scaffold.INSTANCE.isEnabled()) Scaffold.INSTANCE.setEnabled(false);
        if (AutoWeb.INSTANCE != null && AutoWeb.INSTANCE.isEnabled()) AutoWeb.INSTANCE.setEnabled(false);
        super.onEnable();
    }

    @Override
    protected void onDisable() {
        this.disablePlacing();
        this.resetRuntime();
        super.onDisable();
    }

    @Override
    protected boolean keepRegisteredWhenDisabled() {
        return true;
    }

    @EventTarget(value = 2)
    public void onTick(TickEvent event) {
        if (!this.isEnabled()) return;
        if (mc.player == null || mc.level == null || mc.gameMode == null || mc.screen != null) {
            this.disablePlacing();
            this.clearAim();
            return;
        }
        if (this.placeQueued) {
            this.placeQueued = false;
            this.placeQueuedBlock();
        }
        this.runTargetSelection();
        this.updateFillProgress();
    }

    public int filledBlocks() { return Math.max(0, Math.min(9, Math.round(this.fillCount))); }

    @EventTarget public void onWorldChange(client.sin30.event.impl.WorldChangeEvent event) { abandonWorld(); }
    @EventTarget public void onDisconnect(client.sin30.event.impl.DisconnectEvent event) { abandonWorld(); }
    private void abandonWorld() {
        boolean wasPlacing = placing;
        resetRuntime();
        fillCount = 0;
        if (wasPlacing) restoreMouseButtons();
    }

    public boolean isPlacing() {
        return this.placing;
    }

    private void runTargetSelection() {
        this.clearAim();
        int strongSlot = this.pickBlockSlot(true);
        int weakSlot = this.pickBlockSlot(false);
        if (strongSlot == -1 && weakSlot == -1) {
            this.disablePlacing();
            return;
        }
        this.plannedSlot = strongSlot != -1 ? strongSlot : weakSlot;
        if (!this.getTarget()) {
            this.disablePlacing();
            return;
        }
        this.plannedSlot = this.lastTargetAdjacent
                ? (strongSlot != -1 ? strongSlot : weakSlot)
                : (weakSlot != -1 ? weakSlot : strongSlot);
        if (!this.placing) this.enablePlacing();
        if (mc.options.keyAttack.isDown() || mc.options.keyUse.isDown()) this.clearAim();
        KeyMapping.set(PlatformApi.key(mc.options.keyAttack), false);
        KeyMapping.set(PlatformApi.key(mc.options.keyUse), false);
        mc.options.keyAttack.setDown(false);
        mc.options.keyUse.setDown(false);
        this.equipPlannedSlot();
        if (this.targetHitPos == null || this.targetSide == null) return;

        Rotation base = this.serverRotation();
        this.targetRotation = this.smoothRotation(base, new Rotation(this.aimYaw, this.aimPitch));
        RotationHandler.setTargetRotation(this.targetRotation);
        BlockHitResult hit = this.rayCastBlock(REACH,
                this.targetRotation.getYaw(), this.targetRotation.getPitch());
        if (hit == null || !hit.getBlockPos().equals(this.targetHitPos)
                || hit.getDirection() != this.targetSide) return;
        double tolerance = this.rotationTolerance.getValue().doubleValue();
        Rotation sent = RotationHandler.sentRotation;
        if (sent == null
                || Math.abs(Mth.wrapDegrees(this.targetRotation.getYaw() - sent.getYaw())) > tolerance
                || Math.abs(this.targetRotation.getPitch() - sent.getPitch()) > tolerance) return;
        this.hitAt = hit.getBlockPos();
        this.hitSide = hit.getDirection();
        this.placeAt = hit.getLocation();
        this.placeQueued = true;
    }

    private void placeQueuedBlock() {
        if (this.hitAt == null || this.hitSide == null || this.placeAt == null
                || this.plannedSlot < 0 || this.plannedSlot > 8) return;
        this.equipPlannedSlot();
        BlockHitResult hit = new BlockHitResult(this.placeAt, this.hitSide, this.hitAt, false);
        InteractionResult result = mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, hit);
        if (result.consumesAction()) mc.player.swing(InteractionHand.MAIN_HAND);
    }

    private void enablePlacing() {
        if (this.placing || mc.player == null) return;
        this.placing = true;
        this.slotWasSwapped = false;
        this.previousSlot = mc.player.getInventory().selected;
    }

    private void disablePlacing() {
        if (!this.placing) return;
        if (mc.player != null && this.slotWasSwapped && this.previousSlot >= 0
                && this.previousSlot != mc.player.getInventory().selected) {
            mc.player.getInventory().selected = this.previousSlot;
            if (mc.gameMode != null) client.sin30.utils.game.PlayerUtil.sendCarriedItem();
        }
        this.fillCount = 0;
        this.placing = false;
        this.slotWasSwapped = false;
        this.previousSlot = -1;
        this.plannedSlot = -1;
        this.targetRotation = null;
        this.placeQueued = false;
        this.restoreMouseButtons();
    }

    private void restoreMouseButtons() {
        if (mc.options == null || mc.getWindow() == null || mc.screen != null) return;
        long window = mc.getWindow().getWindow();
        boolean attackDown = GLFW.glfwGetMouseButton(window, GLFW.GLFW_MOUSE_BUTTON_LEFT) == GLFW.GLFW_PRESS;
        boolean useDown = GLFW.glfwGetMouseButton(window, GLFW.GLFW_MOUSE_BUTTON_RIGHT) == GLFW.GLFW_PRESS;
        KeyMapping.set(PlatformApi.key(mc.options.keyAttack), attackDown);
        KeyMapping.set(PlatformApi.key(mc.options.keyUse), useDown);
        mc.options.keyAttack.setDown(attackDown);
        mc.options.keyUse.setDown(useDown);
    }

    private void clearAim() {
        this.targetHitPos = null;
        this.targetSide = null;
        this.targetRotation = null;
    }

    private void equipPlannedSlot() {
        if (mc.player == null) return;
        int current = mc.player.getInventory().selected;
        if (this.plannedSlot != -1 && this.plannedSlot != current) {
            mc.player.getInventory().selected = this.plannedSlot;
            if (mc.gameMode != null) client.sin30.utils.game.PlayerUtil.sendCarriedItem();
            this.slotWasSwapped = true;
        }
    }

    private int pickBlockSlot(boolean preferStrong) {
        int best = -1;
        float bestScore = preferStrong ? -1.0f : Float.MAX_VALUE;
        for (int slot = 8; slot >= 0; --slot) {
            ItemStack stack = mc.player.getInventory().getItem(slot);
            if (!this.isAllowed(stack)) continue;
            float score = this.getFistBreakTicks(((BlockItem)stack.getItem()).getBlock());
            if (preferStrong ? score > bestScore : score < bestScore) {
                bestScore = score;
                best = slot;
            }
        }
        return best;
    }

    private boolean isAllowed(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !(stack.getItem() instanceof BlockItem blockItem)) return false;
        return !this.ignoreBlocks.getValue() || !BlockUtil.blacklist.contains(blockItem.getBlock());
    }

    private float getFistBreakTicks(net.minecraft.world.level.block.Block block) {
        float hardness = block.defaultDestroyTime();
        if (hardness < 0.0f) return Float.MAX_VALUE;
        if (hardness == 0.0f) return 0.0f;
        return hardness * 100.0f;
    }

    private boolean getTarget() {
        AimResult result = this.roofAim();
        if (result == null) result = this.sidesAim();
        if (result == null) return false;
        BlockPos placed = result.supportBlock.relative(result.face);
        this.lastTargetAdjacent = this.isDirectAdjacentPlacement(placed);
        this.targetHitPos = result.supportBlock;
        this.targetSide = result.face;
        this.aimYaw = result.yaw;
        this.aimPitch = result.pitch;
        return true;
    }

    private AimResult roofAim() {
        Vec3 position = mc.player.position();
        BlockPos aboveHead = new BlockPos(Mth.floor(position.x), Mth.floor(position.y) + 2,
                Mth.floor(position.z));
        if (!this.isReplaceable(aboveHead) || this.plannedSlot < 0 || this.plannedSlot > 8) return null;
        Vec3 eye = mc.player.getEyePosition();
        double reachSquared = REACH * REACH;
        double expandedReachSquared = (REACH + 1.0) * (REACH + 1.0);
        int minY = Mth.floor(eye.y) + 1;
        int maxY = Mth.floor(eye.y + REACH);
        int minX = Mth.floor(eye.x - REACH);
        int maxX = Mth.floor(eye.x + REACH);
        int minZ = Mth.floor(eye.z - REACH);
        int maxZ = Mth.floor(eye.z + REACH);
        List<BlockCandidate> candidates = new ArrayList<>();
        for (int y = minY; y <= maxY; ++y) {
            for (int x = minX; x <= maxX; ++x) {
                for (int z = minZ; z <= maxZ; ++z) {
                    double dx = x + 0.5 - eye.x;
                    double dy = y + 0.5 - eye.y;
                    double dz = z + 0.5 - eye.z;
                    if (dx * dx + dy * dy + dz * dz > expandedReachSquared) continue;
                    BlockPos pos = new BlockPos(x, y, z);
                    if (this.isReplaceable(pos) || this.isBadSupport(pos)) continue;
                    double distance = this.distanceToUnitBoxSquared(eye, pos);
                    if (distance <= reachSquared) candidates.add(new BlockCandidate(distance, pos));
                }
            }
        }
        candidates.sort(Comparator.comparingDouble(BlockCandidate::distance));
        for (BlockCandidate candidate : candidates) {
            AimResult result = this.getBestRotationsToBlock(candidate.pos, eye, minY);
            if (result != null) return result;
        }
        return null;
    }

    private AimResult getBestRotationsToBlock(BlockPos targetCell, Vec3 eye, int minY) {
        Rotation base = this.serverRotation();
        boolean faceUp = Math.abs(eye.y - (targetCell.getY() + 1.0)) < Math.abs(eye.y - targetCell.getY());
        boolean faceSouth = Math.abs(eye.z - (targetCell.getZ() + 1.0)) < Math.abs(eye.z - targetCell.getZ());
        boolean faceEast = Math.abs(eye.x - (targetCell.getX() + 1.0)) < Math.abs(eye.x - targetCell.getX());
        double bx = targetCell.getX();
        double by = targetCell.getY();
        double bz = targetCell.getZ();
        double gridJitter = GRID_STEP * 0.1;
        List<RotationCandidate> candidates = new ArrayList<>((GRID_N + 1) * (GRID_N + 1) * 3 + 1);
        candidates.add(new RotationCandidate(0.0, base.getYaw(), base.getPitch()));
        for (int row = 0; row <= GRID_N; ++row) {
            double v = clamp01(row * GRID_STEP + jitter(gridJitter));
            for (int column = 0; column <= GRID_N; ++column) {
                double u = clamp01(column * GRID_STEP + jitter(gridJitter));
                this.addRotationCandidate(candidates, base, eye,
                        new Vec3(bx + u, faceUp ? by + 1.0 - GRID_INSET : by + GRID_INSET, bz + v));
                this.addRotationCandidate(candidates, base, eye,
                        new Vec3(bx + u, by + v, faceSouth ? bz + 1.0 - GRID_INSET : bz + GRID_INSET));
                this.addRotationCandidate(candidates, base, eye,
                        new Vec3(faceEast ? bx + 1.0 - GRID_INSET : bx + GRID_INSET, by + v, bz + u));
            }
        }
        candidates.sort(Comparator.comparingDouble(RotationCandidate::cost));
        for (RotationCandidate candidate : candidates) {
            BlockHitResult hit = this.rayCastBlock(REACH, candidate.yaw, candidate.pitch);
            if (hit == null || !hit.getBlockPos().equals(targetCell)
                    || hit.getBlockPos().getY() < minY
                    || hit.getDirection() == Direction.DOWN && targetCell.getY() == minY) continue;
            if (this.isReplaceable(hit.getBlockPos().relative(hit.getDirection()))) {
                return new AimResult(hit.getBlockPos(), hit.getDirection(), candidate.yaw, candidate.pitch);
            }
        }
        return null;
    }

    private void addRotationCandidate(List<RotationCandidate> candidates, Rotation base, Vec3 eye, Vec3 point) {
        Rotation rotation = RotationUtil.exactRotation(eye, point);
        double cost = Math.abs(Mth.wrapDegrees(rotation.getYaw() - base.getYaw()))
                + Math.abs(rotation.getPitch() - base.getPitch());
        candidates.add(new RotationCandidate(cost, rotation.getYaw(), rotation.getPitch()));
    }

    private AimResult sidesAim() {
        BlockPos feet = BlockPos.containing(mc.player.getX(), mc.player.getY(), mc.player.getZ());
        BlockPos head = feet.above();
        Vec3 eye = mc.player.getEyePosition();
        List<BlockPos> baseline = new ArrayList<>(8);
        for (Direction direction : HORIZONTALS) {
            baseline.add(feet.relative(direction));
            baseline.add(head.relative(direction));
        }
        List<BlockPos> primaryGoals = new ArrayList<>(baseline.size());
        for (BlockPos pos : baseline) {
            if (this.isReplaceable(pos) && this.hasAirNeighbor(pos, feet, head)) primaryGoals.add(pos);
        }
        if (primaryGoals.isEmpty()) return null;

        Vec3 enemyPos = this.getClosestPlayerPosition(100.0);
        if (enemyPos != null) {
            baseline.sort(Comparator.comparingDouble(pos -> Vec3.atCenterOf(pos).distanceToSqr(enemyPos)));
            int picked = 0;
            for (BlockPos pos : baseline) {
                if (picked >= 3) break;
                if (!this.isReplaceable(pos) || !this.hasAirNeighbor(pos, feet, head)) continue;
                AimResult enemyResult = this.findBestForGoals(List.of(pos), eye);
                if (enemyResult != null) return enemyResult;
                ++picked;
            }
        }
        AimResult result = this.findBestForGoals(primaryGoals, eye);
        if (result != null) return result;

        List<BlockPos> frontier = new ArrayList<>(primaryGoals);
        Set<BlockPos> seen = new HashSet<>(frontier);
        for (int iteration = 0; iteration < 5 && !frontier.isEmpty(); ++iteration) {
            List<BlockPos> layer = new ArrayList<>(frontier.size() * 3);
            for (BlockPos goal : frontier) {
                for (Direction direction : Direction.values()) {
                    BlockPos next = goal.relative(direction).immutable();
                    if (!this.isReplaceable(next) || !seen.add(next)) continue;
                    layer.add(next);
                }
            }
            if (!layer.isEmpty()) {
                AimResult layerResult = this.findBestForGoals(layer, eye);
                if (layerResult != null) return layerResult;
            }
            frontier = layer;
        }
        return null;
    }

    private AimResult findBestForGoals(List<BlockPos> goals, Vec3 eye) {
        if (goals == null || goals.isEmpty() || this.plannedSlot < 0 || this.plannedSlot > 8) return null;
        Rotation current = this.serverRotation();
        BlockHitResult currentHit = this.rayCastBlock(REACH, current.getYaw(), current.getPitch());
        if (currentHit != null && !this.isReplaceable(currentHit.getBlockPos())) {
            for (BlockPos goal : goals) {
                AimResult result = this.tryPlacement(current.getYaw(), current.getPitch(),
                        currentHit.getBlockPos(), currentHit.getDirection(), goal);
                if (result != null) return result;
            }
        }

        double gridJitter = GRID_STEP * 0.1;
        double insetTop = 1.0 - GRID_INSET - 1.0E-3;
        double insetBottom = GRID_INSET + 1.0E-3;
        List<PlacementCandidate> candidates = new ArrayList<>(
                Math.max(16, goals.size() * 6 * (GRID_N + 1) * (GRID_N + 1)));
        for (BlockPos goal : goals) {
            for (SupportOffset offset : SUPPORTS) {
                BlockPos support = goal.offset(offset.dx, offset.dy, offset.dz);
                if (this.isReplaceable(support) || this.isBadSupport(support)) continue;
                double sx = support.getX();
                double sy = support.getY();
                double sz = support.getZ();
                for (int row = 0; row <= GRID_N; ++row) {
                    boolean leftToRight = (row & 1) == 0;
                    double v = clamp01(row * GRID_STEP + jitter(gridJitter));
                    for (int column = 0; column <= GRID_N; ++column) {
                        double sampled = clamp01(column * GRID_STEP + jitter(gridJitter));
                        double u = leftToRight ? sampled : 1.0 - sampled;
                        double px;
                        double py;
                        double pz;
                        if (offset.dy != 0) {
                            px = sx + u;
                            pz = sz + v;
                            py = sy + (offset.dy < 0 ? insetTop : insetBottom);
                        } else if (offset.dz != 0) {
                            px = sx + u;
                            py = sy + v;
                            pz = sz + (offset.dz < 0 ? insetTop : insetBottom);
                        } else {
                            pz = sz + u;
                            py = sy + v;
                            px = sx + (offset.dx < 0 ? insetTop : insetBottom);
                        }
                        Rotation rotation = RotationUtil.exactRotation(eye, new Vec3(px, py, pz));
                        float yawDelta = Math.abs(Mth.wrapDegrees(rotation.getYaw() - current.getYaw()));
                        float pitchDelta = Math.abs(rotation.getPitch() - current.getPitch());
                        if (yawDelta < 0.1f && pitchDelta < 0.1f) continue;
                        candidates.add(new PlacementCandidate(yawDelta + pitchDelta,
                                rotation.getYaw(), rotation.getPitch(), support, offset.face, goal));
                    }
                }
            }
        }
        candidates.sort(Comparator.comparingDouble(PlacementCandidate::cost));
        for (PlacementCandidate candidate : candidates) {
            AimResult result = this.tryPlacement(candidate.yaw, candidate.pitch,
                    candidate.support, candidate.face, candidate.goal);
            if (result != null) return result;
        }
        return null;
    }

    private AimResult tryPlacement(float yaw, float pitch, BlockPos expectedSupport,
                                   Direction expectedFace, BlockPos goal) {
        BlockHitResult hit = this.rayCastBlock(REACH, yaw, pitch);
        if (hit == null || !hit.getBlockPos().equals(expectedSupport)
                || hit.getDirection() != expectedFace
                || !hit.getBlockPos().relative(hit.getDirection()).equals(goal)) return null;
        return new AimResult(hit.getBlockPos(), hit.getDirection(), yaw, pitch);
    }

    private BlockHitResult rayCastBlock(double reach, float yaw, float pitch) {
        if (mc.player == null || mc.level == null) return null;
        Vec3 eye = mc.player.getEyePosition();
        Vec3 end = eye.add(Vec3.directionFromRotation(pitch, yaw).scale(reach));
        BlockHitResult hit = mc.level.clip(new ClipContext(eye, end,
                ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, mc.player));
        return hit.getType() == HitResult.Type.BLOCK ? hit : null;
    }

    private Rotation smoothRotation(Rotation base, Rotation target) {
        int speedValue = this.speed.getValue().intValue();
        if (speedValue >= 30) return target;
        float yawDelta = Mth.wrapDegrees(target.getYaw() - base.getYaw());
        float pitchDelta = target.getPitch() - base.getPitch();
        float magnitude = Mth.sqrt(yawDelta * yawDelta + pitchDelta * pitchDelta);
        if (magnitude < 0.001f) return target;
        float t = speedValue / 30.0f;
        float stepSize = t * t * 180.0f;
        float randomizationValue = this.randomization.getValue().floatValue() / 100.0f;
        float range = 0.6f * randomizationValue;
        if (range > 0.001f) stepSize *= 1.0f - range / 2.0f + (float)Math.random() * range;
        float proximity = Math.min(1.0f, magnitude / FAR_THRESHOLD);
        proximity = (float)Math.pow(proximity, 0.7);
        stepSize *= Math.max(0.8f, 1.0f - randomizationValue * (1.0f - proximity));
        float scale = Math.min(stepSize, magnitude) / magnitude;
        return new Rotation(base.getYaw() + yawDelta * scale,
                Mth.clamp(base.getPitch() + pitchDelta * scale, -90.0f, 90.0f));
    }

    private Rotation serverRotation() {
        return RotationHandler.sentRotation != null
                ? RotationHandler.sentRotation
                : new Rotation(mc.player.getYRot(), mc.player.getXRot());
    }

    private boolean hasAirNeighbor(BlockPos pos, BlockPos... excluded) {
        for (Direction direction : Direction.values()) {
            BlockPos neighbor = pos.relative(direction);
            if (!this.isReplaceable(neighbor)) continue;
            boolean skip = false;
            for (BlockPos excludedPos : excluded) {
                if (neighbor.equals(excludedPos)) {
                    skip = true;
                    break;
                }
            }
            if (!skip) return true;
        }
        return false;
    }

    private boolean isBadSupport(BlockPos pos) {
        BlockState state = mc.level.getBlockState(pos);
        if (state.canBeReplaced() || state.getShape(mc.level, pos).isEmpty()) return true;
        net.minecraft.world.level.block.Block block = state.getBlock();
        return block instanceof TrapDoorBlock || block instanceof DoorBlock
                || block instanceof BaseEntityBlock || block instanceof JukeboxBlock
                || block instanceof FenceGateBlock || block instanceof ChestBlock
                || block instanceof EnchantmentTableBlock || block instanceof BrewingStandBlock
                || block instanceof BedBlock || block instanceof DropperBlock
                || block instanceof DispenserBlock || block instanceof HopperBlock
                || block instanceof AnvilBlock || block instanceof NoteBlock
                || block instanceof CraftingTableBlock || block instanceof FenceBlock
                || block instanceof WallBlock;
    }

    private boolean isReplaceable(BlockPos pos) {
        return pos != null && mc.level != null && mc.level.getBlockState(pos).canBeReplaced();
    }

    private double distanceToUnitBoxSquared(Vec3 point, BlockPos pos) {
        AABB box = new AABB(pos);
        double x = Mth.clamp(point.x, box.minX, box.maxX);
        double y = Mth.clamp(point.y, box.minY, box.maxY);
        double z = Mth.clamp(point.z, box.minZ, box.maxZ);
        return point.distanceToSqr(x, y, z);
    }

    private Vec3 getClosestPlayerPosition(double maxDistanceSquared) {
        Player closest = null;
        double bestDistance = maxDistanceSquared;
        for (Player player : mc.level.players()) {
            if (player == mc.player) continue;
            double distance = player.distanceToSqr(mc.player);
            if (distance >= bestDistance) continue;
            bestDistance = distance;
            closest = player;
        }
        return closest == null ? null : closest.position();
    }

    private boolean isDirectAdjacentPlacement(BlockPos pos) {
        BlockPos feet = BlockPos.containing(mc.player.getX(), mc.player.getY(), mc.player.getZ());
        int dx = pos.getX() - feet.getX();
        int dy = pos.getY() - feet.getY();
        int dz = pos.getZ() - feet.getZ();
        if (dx == 0 && dz == 0 && dy == 2) return true;
        return (dy == 0 || dy == 1)
                && (Math.abs(dx) == 1 && dz == 0 || Math.abs(dz) == 1 && dx == 0);
    }

    private void updateFillProgress() {
        BlockPos feet = BlockPos.containing(mc.player.getX(), mc.player.getY(), mc.player.getZ());
        this.fillCount = 0.0f;
        if (!this.isReplaceable(feet.above(2))) ++this.fillCount;
        for (Direction direction : HORIZONTALS) {
            BlockPos side = feet.relative(direction);
            if (!this.isReplaceable(side)) ++this.fillCount;
            if (!this.isReplaceable(side.above())) ++this.fillCount;
        }
    }

    private void resetRuntime() {
        this.fillCount = 0;
        this.placing = false;
        this.slotWasSwapped = false;
        this.previousSlot = -1;
        this.plannedSlot = -1;
        this.placeQueued = false;
        this.targetRotation = null;
        this.targetHitPos = null;
        this.targetSide = null;
        this.hitAt = null;
        this.hitSide = null;
        this.placeAt = null;
        this.lastTargetAdjacent = false;
    }

    private static double clamp01(double value) {
        return value < 0.0 ? 0.0 : Math.min(value, 1.0);
    }

    private static double jitter(double range) {
        return range > 0.0 ? (Math.random() * 2.0 - 1.0) * range : 0.0;
    }

    private record SupportOffset(int dx, int dy, int dz, Direction face) { }
    private record BlockCandidate(double distance, BlockPos pos) { }
    private record RotationCandidate(double cost, float yaw, float pitch) { }
    private record PlacementCandidate(double cost, float yaw, float pitch,
                                      BlockPos support, Direction face, BlockPos goal) { }
    private record AimResult(BlockPos supportBlock, Direction face, float yaw, float pitch) { }
}

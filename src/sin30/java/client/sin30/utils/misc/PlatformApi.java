package client.sin30.utils.misc;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import client.sin30.ClientBase;

/**
 * Accessors the modding platform <i>adds</i> to Minecraft classes, with a
 * vanilla fallback for each.
 *
 * <p>This is the sibling of {@link PlatformHooks}: that class covers behaviour
 * the loader injects (event stages vanilla does not have), this one covers
 * <i>API surface</i> the loader adds to existing classes. The difference
 * matters for the failure mode. A missing hook means "skip that stage"; a
 * missing accessor means the source would not compile at all against a vanilla
 * classpath — {@code KeyMapping#getKey()} or
 * {@code LevelRenderer#getFrustum()} simply do not exist upstream.
 *
 * <p>So every entry here is: try the platform accessor reflectively, and when
 * it is absent reproduce what vanilla does internally. The reflective half
 * keeps exact platform semantics (Forge reach modifiers, wrapper models that
 * really do return different render passes); the fallback half is what vanilla
 * would have done anyway, so a vanilla runtime degrades to vanilla behaviour
 * instead of failing.
 *
 * <p>Lookups happen once, in a static initialiser: the <i>classes</i> involved
 * are always present (they are vanilla types), only the added members may be
 * missing, which makes eager resolution safe. The one exception is a private
 * <i>field</i> read, whose name is remapped on an obfuscated runtime, so that
 * path is resolved lazily through {@link ReflectionUtil}.
 */
public final class PlatformApi {

    private PlatformApi() {
    }

    /** {@code KeyMapping#getKey()}, added by the platform; {@code null} on vanilla. */
    private static final Method KEY_MAPPING_GET_KEY = findMethod(
            KeyMapping.class, "getKey");

    /** {@code Player#getEntityReach()}, added by the platform; {@code null} on vanilla. */
    private static final Method PLAYER_GET_ENTITY_REACH = findMethod(
            Player.class, "getEntityReach");

    /** {@code LevelRenderer#getFrustum()}, added by the platform; {@code null} on vanilla. */
    private static final Method LEVEL_RENDERER_GET_FRUSTUM = findMethod(
            LevelRenderer.class, "getFrustum");

    /** {@code BakedModel#applyTransform(ItemDisplayContext,PoseStack,boolean)}. */
    private static final Method MODEL_APPLY_TRANSFORM = findMethod(
            BakedModel.class, "applyTransform",
            ItemDisplayContext.class, PoseStack.class, boolean.class);

    /** {@code BakedModel#getRenderPasses(ItemStack,boolean)}. */
    private static final Method MODEL_GET_RENDER_PASSES = findMethod(
            BakedModel.class, "getRenderPasses", ItemStack.class, boolean.class);

    /** Vanilla's entity pick distance; see {@code GameRenderer#pick}. */
    private static final double ENTITY_REACH_SURVIVAL = 3.0;

    /** Vanilla's entity pick distance in creative; see {@code GameRenderer#pick}. */
    private static final double ENTITY_REACH_CREATIVE = 6.0;

    /**
     * The key a mapping is currently bound to.
     *
     * <p>Vanilla keeps the bound key in a private field with no accessor, so on a
     * vanilla runtime this reads the field. The field name is remapped on an
     * obfuscated runtime, which is why the read goes through
     * {@link ReflectionUtil} rather than a cached {@link Field}.
     *
     * @return the bound key, or {@link InputConstants#UNKNOWN} when neither the
     *         accessor nor the field can be read
     */
    public static InputConstants.Key key(KeyMapping mapping) {
        if (mapping == null) return InputConstants.UNKNOWN;
        if (KEY_MAPPING_GET_KEY != null) {
            try {
                Object key = KEY_MAPPING_GET_KEY.invoke(mapping);
                if (key instanceof InputConstants.Key bound) return bound;
            } catch (ReflectiveOperationException ignored) {
                // Fall through to the field read.
            }
        }
        try {
            Object key = ReflectionUtil.getInstanceField(mapping, "key");
            if (key instanceof InputConstants.Key bound) return bound;
        } catch (RuntimeException ignored) {
            // Neither path worked; report "unbound" rather than throwing from a
            // render or input callback.
        }
        return InputConstants.UNKNOWN;
    }

    /**
     * How far the player can reach to attack an entity.
     *
     * <p>Vanilla computes this inline as a constant pair inside
     * {@code GameRenderer#pick}: creative mode gets the far pick range, survival
     * the near one. The platform replaces it with a reach attribute, which this
     * prefers when present so reach modifiers keep working.
     */
    public static double entityReach(Player player) {
        if (player != null && PLAYER_GET_ENTITY_REACH != null) {
            try {
                Object reach = PLAYER_GET_ENTITY_REACH.invoke(player);
                if (reach instanceof Double value) return value;
                if (reach instanceof Number value) return value.doubleValue();
                if (reach instanceof Float value) return value.doubleValue();
            } catch (ReflectiveOperationException ignored) {
                // Fall through to the vanilla constant pair.
            }
        }
        boolean far = ClientBase.mc != null
                && ClientBase.mc.gameMode != null
                && ClientBase.mc.gameMode.hasFarPickRange();
        return far ? ENTITY_REACH_CREATIVE : ENTITY_REACH_SURVIVAL;
    }

    /**
     * The frustum the renderer culled with on its most recent frame.
     *
     * <p>Vanilla keeps it in two private fields and exposes neither. The captured
     * frustum is preferred because it is the one the visible chunks were culled
     * against; the live culling frustum is the fallback for the frame in which
     * capture has not run yet.
     *
     * @return the frustum, or {@code null} when none is available
     */
    public static Frustum frustum(LevelRenderer renderer) {
        if (renderer == null) return null;
        if (LEVEL_RENDERER_GET_FRUSTUM != null) {
            try {
                Object frustum = LEVEL_RENDERER_GET_FRUSTUM.invoke(renderer);
                if (frustum instanceof Frustum value) return value;
            } catch (ReflectiveOperationException ignored) {
                // Fall through to the field reads.
            }
        }
        for (String field : new String[]{"capturedFrustum", "cullingFrustum"}) {
            try {
                Object frustum = ReflectionUtil.getInstanceField(renderer, field);
                if (frustum instanceof Frustum value) return value;
            } catch (RuntimeException ignored) {
                // Try the next field.
            }
        }
        return null;
    }

    /**
     * Applies the model's transform for {@code context} to {@code poses} and
     * returns the model that should then be rendered.
     *
     * <p>Vanilla does this by hand at the call site
     * ({@code getTransforms().getTransform(ctx).apply(leftHand, poses)}) and
     * always renders the model it started from. The platform folds both steps
     * into one call and may hand back a different (wrapper) model, so it is
     * preferred when present.
     */
    public static BakedModel applyTransform(BakedModel model, ItemDisplayContext context,
                                            PoseStack poses, boolean leftHand) {
        if (model == null) return null;
        if (MODEL_APPLY_TRANSFORM != null) {
            try {
                Object displayed = MODEL_APPLY_TRANSFORM.invoke(model, context, poses, leftHand);
                if (displayed instanceof BakedModel value) return value;
            } catch (ReflectiveOperationException ignored) {
                // Fall through to the vanilla two-step.
            }
        }
        if (model.getTransforms() != null) {
            model.getTransforms().getTransform(context).apply(leftHand, poses);
        }
        return model;
    }

    /**
     * The models that make up {@code stack} for rendering.
     *
     * <p>Vanilla renders exactly one model per item, so the fallback is that
     * single model. The platform can split an item across several passes, which
     * must not be collapsed or half the geometry disappears.
     */
    public static List<BakedModel> renderPasses(BakedModel model, ItemStack stack) {
        if (model == null) return List.of();
        if (MODEL_GET_RENDER_PASSES != null) {
            try {
                Object passes = MODEL_GET_RENDER_PASSES.invoke(model, stack, true);
                if (passes instanceof List<?> list && !list.isEmpty()) {
                    @SuppressWarnings("unchecked")
                    List<BakedModel> typed = (List<BakedModel>) list;
                    return typed;
                }
            } catch (ReflectiveOperationException ignored) {
                // Fall through to the single-model case.
            }
        }
        return List.of(model);
    }

    /**
     * @return the no-argument method named {@code name}, or {@code null} when the
     *         platform did not add it
     */
    private static Method findMethod(Class<?> owner, String name, Class<?>... parameters) {
        try {
            Method method = owner.getMethod(name, parameters);
            method.setAccessible(true);
            return method;
        } catch (NoSuchMethodException | RuntimeException absent) {
            return null;
        }
    }
}

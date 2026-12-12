package client.sin30.utils.misc;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import client.sin30.ClientBase;

/**
 * Optional loader hooks, resolved once at class-init time.
 *
 * <p>A few behaviours the modules want are <i>loader</i> behaviours, not game
 * behaviours: Forge fires {@code onItemRightClick} before {@code ItemStack#use}
 * so other mods can veto or replace the interaction, and instruments mouse
 * buttons so mods can intercept clicks. Vanilla has no such stage — the call
 * simply does not exist there.
 *
 * <p>Rather than linking against Forge (which would make the jar unloadable on
 * a vanilla runtime), each hook is looked up by name on first use and cached as
 * a {@link MethodHandle}. When the class is absent the handle stays {@code
 * null} and the caller falls through to the vanilla path, so behaviour degrades
 * to "no third-party interception", which is exactly what vanilla means.
 *
 * <p>This deliberately keeps the Forge import count at zero: the whole point of
 * the P1 work is that the Java side compiles and links on a runtime without any
 * loader present.
 */
public final class PlatformHooks {

    /** {@code ForgeHooks.onItemRightClick(Player, InteractionHand) -> InteractionResult}. */
    private static final MethodHandle ON_ITEM_RIGHT_CLICK =
            lookup("net.minecraftforge.common.ForgeHooks", "onItemRightClick",
                    "(Lnet/minecraft/world/entity/player/Player;"
                            + "Lnet/minecraft/world/InteractionHand;)"
                            + "Lnet/minecraft/world/InteractionResult;");

    /** {@code ForgeEventFactory.onPlayerDestroyItem(Player, ItemStack, InteractionHand)}. */
    private static final MethodHandle ON_PLAYER_DESTROY_ITEM =
            lookup("net.minecraftforge.event.ForgeEventFactory", "onPlayerDestroyItem",
                    "(Lnet/minecraft/world/entity/player/Player;"
                            + "Lnet/minecraft/world/item/ItemStack;"
                            + "Lnet/minecraft/world/InteractionHand;)V");

    /** {@code ForgeHooksClient.onMouseButtonPre(int, int, int)}. */
    private static final MethodHandle ON_MOUSE_BUTTON_PRE =
            lookup("net.minecraftforge.client.ForgeHooksClient", "onMouseButtonPre", "(III)V");

    /** {@code ForgeHooksClient.onMouseButtonPost(int, int, int)}. */
    private static final MethodHandle ON_MOUSE_BUTTON_POST =
            lookup("net.minecraftforge.client.ForgeHooksClient", "onMouseButtonPost", "(III)V");

    private PlatformHooks() {
    }

    private static MethodHandle lookup(String owner, String name, String descriptor) {
        try {
            Class<?> target = Class.forName(owner, false,
                    PlatformHooks.class.getClassLoader());
            MethodType type = MethodType.fromMethodDescriptorString(
                    descriptor, PlatformHooks.class.getClassLoader());
            Method method = target.getDeclaredMethod(name, type.parameterArray());
            method.setAccessible(true);
            return MethodHandles.lookup().unreflect(method).asType(type);
        } catch (Throwable absent) {
            // No loader, or a loader version without this hook: both mean the
            // same thing to the caller, so they are not distinguished.
            return null;
        }
    }

    /** @return whether a Forge-class loader is present at all. */
    public static boolean hasForge() {
        return ON_ITEM_RIGHT_CLICK != null
                || ON_PLAYER_DESTROY_ITEM != null
                || ON_MOUSE_BUTTON_PRE != null;
    }

    /**
     * Fires the loader's item-use hook.
     *
     * @return the hook's {@code InteractionResult} when a loader handled the
     *         interaction, or {@code null} to mean "continue with vanilla
     *         {@code ItemStack#use}".
     */
    public static Object onItemRightClick(Object player, Object hand) {
        if (ON_ITEM_RIGHT_CLICK == null) return null;
        try {
            return (Object) ON_ITEM_RIGHT_CLICK.invoke(player, hand);
        } catch (Throwable t) {
            ClientBase.logger.error("onItemRightClick hook failed", t);
            return null;
        }
    }

    /** Notifies the loader that the stack was consumed, matching vanilla order. */
    public static void onPlayerDestroyItem(Object player, Object stack, Object hand) {
        if (ON_PLAYER_DESTROY_ITEM == null) return;
        try {
            ON_PLAYER_DESTROY_ITEM.invoke(player, stack, hand);
        } catch (Throwable t) {
            ClientBase.logger.error("onPlayerDestroyItem hook failed", t);
        }
    }

    public static void onMouseButtonPre(int button, int action, int mods) {
        if (ON_MOUSE_BUTTON_PRE == null) return;
        try {
            ON_MOUSE_BUTTON_PRE.invoke(button, action, mods);
        } catch (Throwable t) {
            ClientBase.logger.error("onMouseButtonPre hook failed", t);
        }
    }

    public static void onMouseButtonPost(int button, int action, int mods) {
        if (ON_MOUSE_BUTTON_POST == null) return;
        try {
            ON_MOUSE_BUTTON_POST.invoke(button, action, mods);
        } catch (Throwable t) {
            ClientBase.logger.error("onMouseButtonPost hook failed", t);
        }
    }
}

package client.sin30.modules.impl.misc;

import com.mojang.blaze3d.platform.InputConstants;
import client.sin30.event.impl.MotionEvent;
import client.sin30.modules.Category;
import client.sin30.modules.Module;
import client.sin30.event.EventTarget;
import client.sin30.utils.misc.PlatformApi;
import org.lwjgl.glfw.GLFW;

public class SafeWalk
extends Module {
    public SafeWalk() {
        super("SafeWalk", Category.GHOST);
    }

    public static boolean isOnBlockEdge(float inset) {
        return !mc.level.getCollisions(mc.player, mc.player.getBoundingBox().move(0.0, -0.5, 0.0).inflate(-inset, 0.0, -inset)).iterator().hasNext();
    }

    @EventTarget
    public void onMotion(MotionEvent motionEvent) {
        if (motionEvent.isPost() && mc != null && mc.player != null && mc.level != null) {
            mc.options.keyShift.setDown(isSneakKeyDown() || mc.player.onGround() && SafeWalk.isOnBlockEdge(0.3f));
        }
    }

    @Override
    public void onDisable() {
        if (mc == null || mc.options == null || mc.getWindow() == null) return;
        mc.options.keyShift.setDown(isSneakKeyDown());
    }

    private static boolean isSneakKeyDown() {
        InputConstants.Key key = PlatformApi.key(mc.options.keyShift);
        if (key.getValue() < 0) return false;
        long window = mc.getWindow().getWindow();
        return key.getType() == InputConstants.Type.MOUSE
                ? GLFW.glfwGetMouseButton(window, key.getValue()) == GLFW.GLFW_PRESS
                : InputConstants.isKeyDown(window, key.getValue());
    }
}

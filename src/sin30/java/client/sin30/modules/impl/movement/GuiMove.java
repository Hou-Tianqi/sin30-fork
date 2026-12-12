package client.sin30.modules.impl.movement;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import client.sin30.event.impl.StrafeEvent;
import client.sin30.gui.click.Sin30ClickGui;
import net.minecraft.client.gui.screens.Screen;
import client.sin30.modules.Category;
import client.sin30.modules.Module;
import client.sin30.event.EventTarget;
import client.sin30.settings.impl.BooleanSetting;
import client.sin30.utils.misc.PlatformApi;

public class GuiMove
extends Module {
    public static GuiMove INSTANCE;
    public final BooleanSetting invMove = new BooleanSetting("Inv Move", true);

    public GuiMove() {
        super("GuiMove", Category.MOVEMENT);
        INSTANCE = this;
    }

    @EventTarget(0)
    public void onStrafe(StrafeEvent strafeEvent) {
        if (mc.player == null || mc.screen == null || !this.isMoving()) {
            return;
        }
        strafeEvent.setJumping(this.isMovementKey(mc.options.keyJump));
        strafeEvent.setForward(GuiMove.getMovementSpeed(this.isMovementKey(mc.options.keyUp), this.isMovementKey(mc.options.keyDown)));
        strafeEvent.setStrafe(GuiMove.getMovementSpeed(this.isMovementKey(mc.options.keyLeft), this.isMovementKey(mc.options.keyRight)));
    }

    private boolean isMoving() {
        return allowsMovement(mc.screen);
    }

    public boolean allowsMovement(Screen screen) {
        if (screen == null || screen instanceof ChatScreen) {
            return false;
        }
        if (screen instanceof Sin30ClickGui newClickGui) {
            return !newClickGui.isTextInputActive();
        }
        return this.invMove.getValue() && screen instanceof AbstractContainerScreen<?>;
    }

    private boolean isMovementKey(KeyMapping keyMapping) {
        return InputConstants.isKeyDown(mc.getWindow().getWindow(), PlatformApi.key(keyMapping).getValue());
    }

    private static float getMovementSpeed(boolean forward, boolean back) {
        if (forward == back) {
            return 0.0f;
        }
        return forward ? 1.0f : -1.0f;
    }
}

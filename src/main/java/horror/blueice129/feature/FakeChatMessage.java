package horror.blueice129.feature;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ChatScreen;
import net.minecraft.text.Text;
import net.minecraft.util.math.MathHelper;

/**
 * Client-only "ghost" chat message. Drawn by {@code ChatHudMixin} as if it were a normal chat line,
 * but never added to the real chat log. Vanishes for good the moment the player opens chat, so
 * there is nothing to scroll back to or inspect.
 */

@Environment(EnvType.CLIENT)
public class FakeChatMessage {
    /** Same lifetime as vanilla chat lines before they fade out. */
    private static final int LIFETIME_TICKS = 200;

    private static Text message = null;
    private static int startTick = 0;

    public static void initialize() {
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (message == null) {
                return;
            }
            // Chat opened (or left the world): message is gone forever.
            if (client.currentScreen instanceof ChatScreen || client.world == null) {
                clear();
            }
        });
    }

    /** Show a fake chat line. Replaces any fake line already showing. */
    public static void show(Text text) {
        MinecraftClient client = MinecraftClient.getInstance();
        message = text;
        startTick = client.inGameHud.getTicks();
    }

    public static void clear() {
        message = null;
    }

    /** Message to draw this frame, or null if nothing should render. */
    public static Text getVisibleMessage(int currentTick, boolean chatFocused) {
        if (message == null) {
            return null;
        }
        if (chatFocused || currentTick - startTick >= LIFETIME_TICKS) {
            clear();
            return null;
        }
        return message;
    }

    /** Vanilla fade curve ({@code ChatHud.getMessageOpacityMultiplier}). */
    public static double getOpacity(int currentTick) {
        double d = (double) (currentTick - startTick) / LIFETIME_TICKS;
        d = 1.0 - d;
        d *= 10.0;
        d = MathHelper.clamp(d, 0.0, 1.0);
        return d * d;
    }
}

package horror.blueice129.scheduler;

import horror.blueice129.feature.FakeChatMessage;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;
import net.minecraft.util.math.random.Random;

@Environment(EnvType.CLIENT)
public class ChatMessageScheduler {

    private static final Random rnd = Random.create();

    public static void initialize() {
        ClientTickEvents.START_CLIENT_TICK.register(ChatMessageScheduler::onClientTick);
    }

    private static void onClientTick(MinecraftClient client) {
        final int size = 6; // Amount of messages in en_us.json
        if (rnd.nextDouble() < 0.005) {
            FakeChatMessage.show(Text.translatable("engram.chat.message."+rnd.nextBetween(1, size)));
        }
    }
}

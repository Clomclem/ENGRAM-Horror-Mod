package horror.blueice129.mixin.client;

import horror.blueice129.feature.FakeChatMessage;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.hud.ChatHud;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Text;
import net.minecraft.util.math.MathHelper;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Draws {@link FakeChatMessage} as the newest chat line and pushes real chat lines up to make
 * room, exactly like a real message would. Nothing touches the real chat log.
 */
@Mixin(ChatHud.class)
public abstract class ChatHudMixin {

    @Shadow @Final private MinecraftClient client;

    @Shadow protected abstract boolean isChatHidden();
    @Shadow protected abstract boolean isChatFocused();
    @Shadow protected abstract int getLineHeight();
    @Shadow public abstract int getWidth();
    @Shadow public abstract double getChatScale();

    /** How many lines the fake message occupies this frame (0 = not showing). */
    @org.spongepowered.asm.mixin.Unique
    private int horrorMod129$fakeLines = 0;

    @Inject(method = "render", at = @At("HEAD"))
    private void horrorMod129$renderFakeMessage(DrawContext context, int currentTick, int mouseX, int mouseY,
            CallbackInfo ci) {
        horrorMod129$fakeLines = 0;
        if (isChatHidden()) {
            return;
        }
        Text text = FakeChatMessage.getVisibleMessage(currentTick, isChatFocused());
        if (text == null) {
            return;
        }

        float scale = (float) getChatScale();
        int width = MathHelper.ceil((float) getWidth() / scale);
        List<OrderedText> lines = client.textRenderer.wrapLines(text, width);
        if (lines.isEmpty()) {
            return;
        }
        horrorMod129$fakeLines = lines.size();

        double fade = FakeChatMessage.getOpacity(currentTick);
        double textOpacity = client.options.getChatOpacity().getValue() * 0.9 + 0.1;
        double bgOpacity = client.options.getTextBackgroundOpacity().getValue();
        double spacing = client.options.getChatLineSpacing().getValue();
        int textAlpha = (int) (255.0 * fade * textOpacity);
        int bgAlpha = (int) (255.0 * fade * bgOpacity);
        if (textAlpha <= 3) {
            return; // fully faded; slot stays reserved, like a vanilla expired line
        }

        int lineHeight = getLineHeight();
        int textOffset = (int) Math.round(-8.0 * (spacing + 1.0) + 4.0 * spacing);
        int bottom = MathHelper.floor((float) (context.getScaledWindowHeight() - 40) / scale);

        MatrixStack matrices = context.getMatrices();
        matrices.push();
        matrices.scale(scale, scale, 1.0f);
        matrices.translate(4.0f, 0.0f, 0.0f);
        for (int i = 0; i < lines.size(); i++) {
            int slot = lines.size() - 1 - i; // last wrapped line sits at the bottom
            int y = bottom - slot * lineHeight;
            matrices.push();
            matrices.translate(0.0f, 0.0f, 50.0f);
            context.fill(-4, y - lineHeight, width + 4 + 4, y, bgAlpha << 24);
            matrices.translate(0.0f, 0.0f, 50.0f);
            context.drawTextWithShadow(client.textRenderer, lines.get(i), 0, y + textOffset,
                    0xFFFFFF + (textAlpha << 24));
            matrices.pop();
        }
        matrices.pop();
    }

    /** Vanilla anchors chat at {@code screenHeight - 40}; lift it so the fake line gets the bottom slot. */
    @ModifyConstant(method = "render", constant = @Constant(intValue = 40))
    private int horrorMod129$makeRoomForFakeMessage(int original) {
        if (horrorMod129$fakeLines == 0) {
            return original;
        }
        return original + Math.round(horrorMod129$fakeLines * getLineHeight() * (float) getChatScale());
    }
}

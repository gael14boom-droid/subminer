package com.subminer;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

public class SubMinerClient implements ClientModInitializer {
    static volatile int subsToday = 0, mined = 0, level = 0;

    @Override
    public void onInitializeClient() {
        ClientPlayNetworking.registerGlobalReceiver(SubMiner.SYNC, (client, handler, buf, sender) -> {
            subsToday = buf.readInt();
            mined = buf.readInt();
            level = buf.readInt();
        });

        HudRenderCallback.EVENT.register((ctx, delta) -> {
            MinecraftClient mc = MinecraftClient.getInstance();
            if (mc.options.hudHidden || mc.player == null) return;
            int w = mc.getWindow().getScaledWidth();
            Text t1 = Text.literal("Subs de hoy: +" + subsToday).formatted(Formatting.GOLD, Formatting.BOLD);
            Text t2 = Text.literal("Bloques: " + mined + "  |  Nivel " + level
                    + "  |  Proxima mejora en " + (10 - mined % 10)).formatted(Formatting.GRAY);
            ctx.drawCenteredTextWithShadow(mc.textRenderer, t1, w / 2, 6, 0xFFFFFF);
            ctx.drawCenteredTextWithShadow(mc.textRenderer, t2, w / 2, 18, 0xFFFFFF);
        });
    }
}

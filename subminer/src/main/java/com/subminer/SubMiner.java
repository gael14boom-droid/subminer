package com.subminer;

import com.google.gson.*;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.item.ItemStack;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class SubMiner implements ModInitializer {
    public static final Identifier SYNC = new Identifier("subminer", "sync");
    static SubState st;
    static MinecraftServer server;
    static JsonObject cfg;
    static ScheduledExecutorService pool;
    static int tick = 0;

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(s -> {
            server = s;
            st = s.getOverworld().getPersistentStateManager()
                    .getOrCreate(SubState::fromNbt, SubState::new, "subminer");
            loadConfig();
            checkDay();
            int secs = Math.max(30, cfg.get("pollSeconds").getAsInt());
            pool = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "subminer-poll");
                t.setDaemon(true);
                return t;
            });
            pool.scheduleWithFixedDelay(SubMiner::poll, 5, secs, TimeUnit.SECONDS);
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(s -> {
            if (pool != null) pool.shutdownNow();
        });

        ServerTickEvents.END_SERVER_TICK.register(s -> {
            if (st == null || ++tick % 20 != 0) return;
            checkDay();
            for (ServerPlayerEntity p : s.getPlayerManager().getPlayerList()) {
                int lvl = level(p);
                if (lvl >= 1) {
                    p.addStatusEffect(new StatusEffectInstance(StatusEffects.HASTE, 60, haste(lvl), true, false, false));
                }
                sync(p);
            }
        });

        PlayerBlockBreakEvents.AFTER.register((world, player, pos, bs, be) -> {
            if (!(world instanceof ServerWorld sw) || !(player instanceof ServerPlayerEntity sp) || st == null) return;
            int now = st.mined.merge(sp.getUuid(), 1, Integer::sum);
            st.markDirty();
            int lvl = now / 10;
            ItemStack tool = sp.getMainHandStack();
            boolean magnet = lvl >= 2;

            if (magnet) collect(sw, sp, pos);
            if (lvl >= 5) {
                for (ItemStack s : Block.getDroppedStacks(bs, sw, pos, be, sp, tool)) give(sp, sw, pos, s, magnet);
            }
            int r = radius(lvl);
            if (r > 0) explode(sw, sp, pos, r, tool, magnet);

            if (now % 10 == 0) announce(sp, lvl);
            sync(sp);
        });

        CommandRegistrationCallback.EVENT.register((d, reg, env) -> d.register(
            CommandManager.literal("subs").requires(src -> src.hasPermissionLevel(2))
                .then(CommandManager.literal("add").then(CommandManager.argument("n", IntegerArgumentType.integer())
                    .executes(c -> { setTotal(st.totalSubs + IntegerArgumentType.getInteger(c, "n"));
                        c.getSource().sendFeedback(() -> Text.literal("Subs de hoy: +" + today()), false); return 1; })))
                .then(CommandManager.literal("set").then(CommandManager.argument("n", IntegerArgumentType.integer(0))
                    .executes(c -> { setTotal(IntegerArgumentType.getInteger(c, "n"));
                        c.getSource().sendFeedback(() -> Text.literal("Total de subs: " + st.totalSubs), false); return 1; })))
                .then(CommandManager.literal("resetday").executes(c -> {
                    st.dayStartSubs = st.totalSubs; st.markDirty();
                    c.getSource().sendFeedback(() -> Text.literal("Contador del dia reiniciado"), false); return 1; }))
        ));
    }

    // ---------- niveles / mejoras ----------
    static int level(ServerPlayerEntity p) { return st.mined.getOrDefault(p.getUuid(), 0) / 10; }
    static int haste(int lvl) { return Math.min((lvl - 1) / 2, 4); }
    static int radius(int lvl) { return lvl >= 10 ? 3 : lvl >= 6 ? 2 : lvl >= 3 ? 1 : 0; }

    static void announce(ServerPlayerEntity p, int lvl) {
        String m = switch (lvl) {
            case 1 -> "Prisa minera I";
            case 2 -> "Iman: los drops van directo a tu inventario";
            case 3 -> "Explosion 3x3x3 (+ Prisa II)";
            case 5 -> "Doble drops";
            case 6 -> "Explosion 5x5x5";
            case 10 -> "Explosion 7x7x7";
            default -> "Prisa minera mejorada";
        };
        p.sendMessage(Text.literal("¡MEJORA NIVEL " + lvl + "! " + m).formatted(Formatting.GREEN, Formatting.BOLD), false);
        p.getServerWorld().playSound(null, p.getBlockPos(), SoundEvents.ENTITY_PLAYER_LEVELUP, SoundCategory.PLAYERS, 1f, 1f);
    }

    static void explode(ServerWorld sw, ServerPlayerEntity sp, BlockPos c, int r, ItemStack tool, boolean magnet) {
        sw.spawnParticles(ParticleTypes.EXPLOSION, c.getX() + .5, c.getY() + .5, c.getZ() + .5, 1, 0, 0, 0, 0);
        sw.playSound(null, c, SoundEvents.ENTITY_GENERIC_EXPLODE, SoundCategory.BLOCKS, .6f, 1.2f);
        for (int x = -r; x <= r; x++) for (int y = -r; y <= r; y++) for (int z = -r; z <= r; z++) {
            if (x == 0 && y == 0 && z == 0) continue;
            BlockPos p = c.add(x, y, z);
            BlockState s = sw.getBlockState(p);
            if (s.isAir() || s.getHardness(sw, p) < 0 || !s.getFluidState().isEmpty()) continue;
            BlockEntity be = sw.getBlockEntity(p);
            List<ItemStack> drops = Block.getDroppedStacks(s, sw, p, be, sp, tool);
            sw.breakBlock(p, false, sp);
            for (ItemStack d : drops) give(sp, sw, p, d, magnet);
        }
    }

    static void give(ServerPlayerEntity sp, ServerWorld sw, BlockPos pos, ItemStack s, boolean magnet) {
        if (magnet) sp.getInventory().offerOrDrop(s); else Block.dropStack(sw, pos, s);
    }

    static void collect(ServerWorld sw, ServerPlayerEntity sp, BlockPos pos) {
        for (ItemEntity e : sw.getEntitiesByClass(ItemEntity.class, new Box(pos).expand(1.5), i -> true)) {
            sp.getInventory().insertStack(e.getStack());
            if (e.getStack().isEmpty()) e.discard();
        }
    }

    // ---------- subs ----------
    static int today() { return st.totalSubs - st.dayStartSubs; }

    static void checkDay() {
        long d = LocalDate.now().toEpochDay();
        if (st.day != d) { st.day = d; st.dayStartSubs = st.totalSubs; st.markDirty(); }
    }

    static void setTotal(int total) {
        if (!st.initialized) { st.dayStartSubs = total; st.initialized = true; }
        st.totalSubs = total;
        st.markDirty();
    }

    static void sync(ServerPlayerEntity p) {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeInt(today());
        buf.writeInt(st.mined.getOrDefault(p.getUuid(), 0));
        buf.writeInt(level(p));
        ServerPlayNetworking.send(p, SYNC, buf);
    }

    // ---------- YouTube ----------
    static final String DEFAULT_HANDLE = "@GAEL-z2t";

    static void loadConfig() {
        try {
            Path f = FabricLoader.getInstance().getConfigDir().resolve("subminer.json");
            if (!Files.exists(f)) {
                JsonObject o = new JsonObject();
                o.addProperty("channelHandle", DEFAULT_HANDLE);
                o.addProperty("youtubeApiKey", "");
                o.addProperty("pollSeconds", 60);
                Files.writeString(f, new GsonBuilder().setPrettyPrinting().create().toJson(o));
            }
            cfg = JsonParser.parseString(Files.readString(f)).getAsJsonObject();
        } catch (Exception e) {
            e.printStackTrace();
            cfg = new JsonObject();
        }
        if (!cfg.has("channelHandle")) cfg.addProperty("channelHandle", DEFAULT_HANDLE);
        if (!cfg.has("youtubeApiKey")) cfg.addProperty("youtubeApiKey", "");
        if (!cfg.has("pollSeconds")) cfg.addProperty("pollSeconds", 60);
    }

    static void poll() {
        try {
            String handle = cfg.get("channelHandle").getAsString().trim();
            if (!handle.startsWith("@")) handle = "@" + handle;
            String key = cfg.get("youtubeApiKey").getAsString().trim();
            int c = key.isEmpty() ? scrapeSubs(handle) : apiSubs(handle, key);
            if (c >= 0) server.execute(() -> setTotal(c));
        } catch (Exception e) {
            System.err.println("[SubMiner] No pude leer los subs de YouTube: " + e.getMessage());
        }
    }

    // Opcion 1: API oficial (exacta hasta cierto punto, YouTube igual redondea a 3 cifras)
    static int apiSubs(String handle, String key) throws Exception {
        String url = "https://www.googleapis.com/youtube/v3/channels?part=statistics&forHandle="
                + java.net.URLEncoder.encode(handle, "UTF-8") + "&key=" + key;
        String body = HttpClient.newHttpClient()
                .send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString()).body();
        return JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("items").get(0).getAsJsonObject()
                .getAsJsonObject("statistics").get("subscriberCount").getAsInt();
    }

    // Opcion 2: sin API key, lee la pagina publica del canal
    static int scrapeSubs(String handle) throws Exception {
        HttpRequest rq = HttpRequest.newBuilder(URI.create("https://www.youtube.com/" + handle))
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120 Safari/537.36")
                .header("Cookie", "CONSENT=YES+1; SOCS=CAI")
                .build();
        String html = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).build()
                .send(rq, HttpResponse.BodyHandlers.ofString()).body();
        Matcher m = Pattern.compile("\"(?:simpleText|content)\":\"([\\d.,]+)\\s?([KMBkmb]?) subscribers?\"").matcher(html);
        if (!m.find()) throw new Exception("no encontre el numero de subs en la pagina");
        double n = Double.parseDouble(m.group(1).replace(",", ""));
        switch (m.group(2).toUpperCase()) {
            case "K" -> n *= 1_000;
            case "M" -> n *= 1_000_000;
            case "B" -> n *= 1_000_000_000;
            default -> {}
        }
        return (int) Math.round(n);
    }
}

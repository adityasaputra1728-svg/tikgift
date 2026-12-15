package tikgift;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.logging.LogUtils;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import org.slf4j.Logger;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * TikTok Gift (Fabric) - gift TikTok LIVE memicu efek di Minecraft.
 *
 * Alur: TikTok LIVE -> Euler Stream (WebSocket) -> mod ini -> efek + teks melayang.
 * Semua pengaturan ada di file  config/tikgift.json  (dibuat otomatis saat pertama jalan).
 */
public class TikGiftMod implements ModInitializer {

    private static final Logger LOG = LogUtils.getLogger();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = Path.of("config", "tikgift.json");

    private static final ScheduledExecutorService SCHED = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "tikgift");
        t.setDaemon(true);
        return t;
    });

    private static volatile MinecraftServer server;
    private static volatile Config cfg = Config.defaults();
    private static volatile WebSocket ws;
    private static volatile boolean wantConnect;
    private static int textSlot = 0;

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(TikGiftMod::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPING.register(TikGiftMod::onServerStopping);
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> onRegisterCommands(dispatcher));
    }

    // ------------------------------------------------------------------ config

    public static class Gift {
        public List<String> names = new ArrayList<>();
        public String label = "";
        /** knockback | stun | creeper | levitate | heal | speed | none */
        public String effect = "none";
        /** knockback: jarak blok, stun/levitate/heal/speed: detik, creeper: damage ledakan */
        public int amount = 3;

        public Gift() {}

        Gift(String label, String effect, int amount, String... names) {
            this.label = label;
            this.effect = effect;
            this.amount = amount;
            this.names = new ArrayList<>(Arrays.asList(names));
        }
    }

    public static class Config {
        public String username = "";
        public String apiKey = "";
        public String wsUrl = "wss://ws.eulerstream.com?uniqueId={user}&apiKey={key}";
        /** Siapa yang kena efek. "@a" = semua pemain. Contoh satu orang: "@a[name=NamaKamu]" */
        public String target = "@a";
        /** Gift beruntun (combo) diulang paling banyak sekian kali */
        public int maxRepeat = 3;
        public List<Gift> gifts = new ArrayList<>();

        static Config defaults() {
            Config c = new Config();
            c.gifts.add(new Gift("mawar", "knockback", 3, "Rose", "Mawar"));
            c.gifts.add(new Gift("absen", "stun", 5, "Absen", "Attendance", "Check-in"));
            c.gifts.add(new Gift("kopi", "creeper", 4, "Coffee", "Kopi"));
            c.gifts.add(new Gift("TikTok", "levitate", 3, "TikTok"));
            c.gifts.add(new Gift("jari hati", "heal", 5, "Finger Heart"));
            c.gifts.add(new Gift("donat", "speed", 10, "Doughnut", "Donut"));
            return c;
        }
    }

    private static void loadConfig() {
        try {
            if (Files.exists(CONFIG_PATH)) {
                Config c = GSON.fromJson(Files.readString(CONFIG_PATH, StandardCharsets.UTF_8), Config.class);
                if (c != null) {
                    cfg = c;
                    return;
                }
            }
            Files.createDirectories(CONFIG_PATH.getParent());
            Files.writeString(CONFIG_PATH, GSON.toJson(cfg), StandardCharsets.UTF_8);
        } catch (Exception e) {
            LOG.error("[tikgift] gagal membaca config", e);
        }
    }

    // ------------------------------------------------------------------ events

    private static void onServerStarted(MinecraftServer s) {
        server = s;
        loadConfig();
        if (!cfg.username.isBlank() && !cfg.apiKey.isBlank()) {
            connect();
        } else {
            say("TikGift: isi username dan apiKey di config/tikgift.json, lalu ketik /tikgift connect");
        }
    }

    private static void onServerStopping(MinecraftServer s) {
        disconnect();
        server = null;
    }

    private static void onRegisterCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("tikgift")
                .then(Commands.literal("connect").executes(ctx -> {
                    loadConfig();
                    connect();
                    reply(ctx.getSource(), "Menyambung ke TikTok...");
                    return 1;
                }))
                .then(Commands.literal("disconnect").executes(ctx -> {
                    disconnect();
                    reply(ctx.getSource(), "Sambungan TikTok diputus.");
                    return 1;
                }))
                .then(Commands.literal("reload").executes(ctx -> {
                    loadConfig();
                    reply(ctx.getSource(), "Config dimuat ulang.");
                    return 1;
                }))
                .then(Commands.literal("test")
                        .then(Commands.argument("gift", StringArgumentType.string())
                                .executes(ctx -> {
                                    handleGift("Jamal", StringArgumentType.getString(ctx, "gift"), 1);
                                    return 1;
                                })
                                .then(Commands.argument("nama", StringArgumentType.string())
                                        .executes(ctx -> {
                                            handleGift(StringArgumentType.getString(ctx, "nama"),
                                                    StringArgumentType.getString(ctx, "gift"), 1);
                                            return 1;
                                        })
                                        .then(Commands.argument("jumlah", IntegerArgumentType.integer(1, 99))
                                                .executes(ctx -> {
                                                    handleGift(StringArgumentType.getString(ctx, "nama"),
                                                            StringArgumentType.getString(ctx, "gift"),
                                                            IntegerArgumentType.getInteger(ctx, "jumlah"));
                                                    return 1;
                                                }))))));
    }

    private static void reply(CommandSourceStack src, String msg) {
        src.sendSuccess(() -> Component.literal(msg), false);
    }

    // ------------------------------------------------------------------ TikTok (Euler Stream WebSocket)

    private static void connect() {
        if (cfg.username.isBlank() || cfg.apiKey.isBlank()) {
            say("TikGift: username / apiKey masih kosong di config/tikgift.json");
            return;
        }
        wantConnect = true;
        open();
    }

    private static void disconnect() {
        wantConnect = false;
        WebSocket w = ws;
        ws = null;
        if (w != null) {
            try {
                w.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
            } catch (Exception ignored) {
            }
        }
    }

    private static void open() {
        if (!wantConnect) return;
        String user = cfg.username.replace("@", "").trim();
        String url = cfg.wsUrl
                .replace("{user}", URLEncoder.encode(user, StandardCharsets.UTF_8))
                .replace("{key}", URLEncoder.encode(cfg.apiKey.trim(), StandardCharsets.UTF_8));
        try {
            HttpClient.newHttpClient().newWebSocketBuilder()
                    .buildAsync(URI.create(url), new Listener())
                    .whenComplete((w, err) -> {
                        if (err != null) {
                            LOG.warn("[tikgift] gagal menyambung: {}", String.valueOf(err));
                            say("TikGift: gagal menyambung ke TikTok, mencoba lagi...");
                            retry();
                        } else {
                            ws = w;
                        }
                    });
        } catch (Exception ex) {
            LOG.error("[tikgift] URL tidak valid", ex);
        }
    }

    private static void retry() {
        if (wantConnect) SCHED.schedule(TikGiftMod::open, 8, TimeUnit.SECONDS);
    }

    private static class Listener implements WebSocket.Listener {
        private final StringBuilder buf = new StringBuilder();

        @Override
        public void onOpen(WebSocket webSocket) {
            say("TikGift: tersambung ke live TikTok @" + cfg.username.replace("@", ""));
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String text = buf.toString();
                buf.setLength(0);
                try {
                    parse(text);
                } catch (Exception ex) {
                    LOG.warn("[tikgift] pesan tidak bisa dibaca: {}", ex.toString());
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            LOG.info("[tikgift] sambungan ditutup: {} {}", statusCode, reason);
            if (wantConnect) {
                say("TikGift: sambungan TikTok terputus, menyambung ulang...");
                retry();
            }
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            LOG.warn("[tikgift] error WebSocket: {}", String.valueOf(error));
            if (wantConnect) retry();
        }
    }

    /**
     * Pembaca pesan dibuat longgar karena format pasti dari Euler Stream belum bisa diuji.
     * Jika gift tidak terdeteksi, lihat log game (cari "[tikgift] pesan") lalu sesuaikan di sini.
     */
    private static void parse(String text) {
        JsonElement root = JsonParser.parseString(text);
        List<JsonObject> msgs = new ArrayList<>();
        if (root.isJsonObject() && root.getAsJsonObject().has("messages")
                && root.getAsJsonObject().get("messages").isJsonArray()) {
            for (JsonElement m : root.getAsJsonObject().getAsJsonArray("messages")) {
                if (m.isJsonObject()) msgs.add(m.getAsJsonObject());
            }
        } else if (root.isJsonArray()) {
            for (JsonElement m : (JsonArray) root) {
                if (m.isJsonObject()) msgs.add(m.getAsJsonObject());
            }
        } else if (root.isJsonObject()) {
            msgs.add(root.getAsJsonObject());
        }

        for (JsonObject m : msgs) {
            String type = str(first(m, "type", "method", "msgType", "event"));
            if (type == null || !type.toLowerCase(Locale.ROOT).contains("gift")) continue;

            JsonObject data = m.has("data") && m.get("data").isJsonObject() ? m.getAsJsonObject("data") : m;

            String user = str(first(first(data, "user"), "nickname"));
            if (user == null) user = str(first(data, "nickname"));
            if (user == null) user = str(first(first(data, "user"), "uniqueId", "unique_id"));
            if (user == null) user = "Seseorang";

            String gift = str(first(data, "giftName", "gift_name"));
            if (gift == null) gift = str(first(first(data, "giftDetails", "gift", "giftDetail"), "giftName", "name"));
            if (gift == null) continue;

            int count = 1;
            JsonElement rc = first(data, "repeatCount", "repeat_count");
            if (rc != null && rc.isJsonPrimitive()) {
                try {
                    count = Math.max(1, rc.getAsInt());
                } catch (Exception ignored) {
                }
            }

            // Gift beruntun: tunggu sampai combo selesai agar tidak terhitung berkali-kali
            JsonElement end = first(data, "repeatEnd", "repeat_end");
            JsonElement gtype = first(data, "giftType", "gift_type");
            boolean streakable = gtype != null && gtype.isJsonPrimitive() && "1".equals(gtype.getAsString());
            if (streakable && end != null && end.isJsonPrimitive()) {
                String e = end.getAsString();
                if ("false".equalsIgnoreCase(e) || "0".equals(e)) continue;
            }

            handleGift(user, gift, count);
        }
    }

    private static JsonElement first(JsonElement el, String... keys) {
        if (el == null || !el.isJsonObject()) return null;
        JsonObject o = el.getAsJsonObject();
        for (String k : keys) {
            if (o.has(k) && !o.get(k).isJsonNull()) return o.get(k);
        }
        return null;
    }

    private static String str(JsonElement el) {
        if (el == null || !el.isJsonPrimitive()) return null;
        return el.getAsString();
    }

    // ------------------------------------------------------------------ gift handling

    private static Gift findGift(String name) {
        String n = name.trim().toLowerCase(Locale.ROOT);
        for (Gift g : cfg.gifts) {
            if (g.label != null && g.label.trim().equalsIgnoreCase(n)) return g;
            if (g.names != null) {
                for (String a : g.names) {
                    if (a != null && a.trim().equalsIgnoreCase(n)) return g;
                }
            }
        }
        return null;
    }

    static void handleGift(String user, String giftName, int count) {
        Gift g = findGift(giftName);
        String label = g != null && !g.label.isBlank() ? g.label : giftName;
        String msg = clean(user) + " mengirimkan " + (count == 1 ? "satu" : String.valueOf(count)) + " " + clean(label);
        announce(msg);
        if (g == null) return;
        int reps = Math.min(Math.max(count, 1), Math.max(cfg.maxRepeat, 1));
        for (int i = 0; i < reps; i++) {
            later(i * 900L, () -> apply(g));
        }
    }

    private static String clean(String s) {
        String t = s == null ? "" : s.replaceAll("[^\\p{L}\\p{N} _.,!?'-]", "").trim();
        return t.length() > 32 ? t.substring(0, 32) : t;
    }

    private static void announce(String msg) {
        String t = cfg.target;
        int level = (textSlot++ % 3);
        String tag = "tg" + System.nanoTime();
        double height = 2.2 + level * 0.6;
        run("tellraw @a \"" + msg + "\"");
        run("execute as " + t + " at @s run summon minecraft:text_display ^ ^" + height + " ^2.5 "
                + "{text:\"" + msg + "\",billboard:\"center\",see_through:1b,Tags:[\"tikgift_txt\",\"" + tag + "\"],"
                + "transformation:{left_rotation:[0f,0f,0f,1f],right_rotation:[0f,0f,0f,1f],"
                + "translation:[0f,0f,0f],scale:[2f,2f,2f]}}");
        later(5000, () -> run("kill @e[type=minecraft:text_display,tag=" + tag + "]"));
    }

    private static void apply(Gift g) {
        String t = cfg.target;
        int a = g.amount;
        switch (g.effect == null ? "none" : g.effect.toLowerCase(Locale.ROOT)) {
            case "knockback" -> {
                int d = Math.max(a, 1);
                run("execute as " + t + " at @s if block ^ ^ ^-" + d + " minecraft:air if block ^ ^1 ^-" + d
                        + " minecraft:air run tp @s ^ ^0.4 ^-" + d);
                run("execute as " + t + " at @s run particle minecraft:crit ~ ~1 ~ 0.3 0.3 0.3 0.1 20");
                run("execute as " + t + " at @s run playsound minecraft:entity.player.attack.knockback player @a ~ ~ ~ 1");
            }
            case "stun" -> {
                int s = Math.max(a, 1);
                run("effect give " + t + " minecraft:slowness " + s + " 255 true");
                run("effect give " + t + " minecraft:jump_boost " + s + " 250 true");
                run("effect give " + t + " minecraft:mining_fatigue " + s + " 10 true");
                run("title " + t + " actionbar \"STUN!\"");
                run("execute as " + t + " at @s run particle minecraft:angry_villager ~ ~2 ~ 0.3 0.2 0.3 0 8");
            }
            case "creeper" -> {
                String sel = "@e[type=minecraft:creeper,tag=tikgift_cr]";
                run("execute as " + t + " at @s run summon minecraft:creeper ^ ^ ^3 "
                        + "{NoAI:1b,Silent:1b,Invulnerable:1b,PersistenceRequired:1b,"
                        + "DeathLootTable:\"minecraft:empty\",Tags:[\"tikgift_cr\"]}");
                run("execute as " + t + " at @s run playsound minecraft:entity.creeper.primed hostile @a ~ ~ ~ 1");
                later(1500, () -> {
                    run("execute as " + sel + " at @s run particle minecraft:explosion_emitter ~ ~1 ~");
                    run("execute as " + sel + " at @s run playsound minecraft:entity.generic.explode hostile @a ~ ~ ~ 2");
                    run("execute as " + sel + " at @s run damage @a[distance=..5] " + Math.max(a, 0) + " minecraft:explosion");
                    run("kill " + sel);
                });
            }
            case "levitate" -> run("effect give " + t + " minecraft:levitation " + Math.max(a, 1) + " 0 true");
            case "heal" -> run("effect give " + t + " minecraft:regeneration " + Math.max(a, 1) + " 1 true");
            case "speed" -> run("effect give " + t + " minecraft:speed " + Math.max(a, 1) + " 2 true");
            default -> {
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private static void later(long ms, Runnable r) {
        SCHED.schedule(r, ms, TimeUnit.MILLISECONDS);
    }

    private static void say(String msg) {
        run("tellraw @a \"" + clean(msg).replace("\\", "") + "\"");
    }

    /** Menjalankan perintah Minecraft di thread server. */
    private static void run(String cmd) {
        MinecraftServer s = server;
        if (s == null) return;
        s.execute(() -> {
            try {
                s.getCommands().performPrefixedCommand(s.createCommandSourceStack().withSuppressedOutput(), cmd);
            } catch (Exception ex) {
                LOG.warn("[tikgift] perintah gagal: {} ({})", cmd, ex.toString());
            }
        });
    }
              }

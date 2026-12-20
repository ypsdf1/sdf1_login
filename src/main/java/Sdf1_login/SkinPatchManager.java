package Sdf1_login;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import java.io.File;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 万用皮肤补丁（服务端版）：
 * <ul>
 *   <li>玩家上线后，并发查询多个皮肤站（Mojang / BlessingSkin 系站点），谁先返回用谁的；</li>
 *   <li>结果缓存在内存里，同一个昵称下次进服直接取缓存；</li>
 *   <li>配置来自 {@code 万用皮肤补丁/skin.md}（通用模板自动释放/补行，按 mtime 热更新）。</li>
 * </ul>
 *
 * <p>思路参考 CustomSkinLoader（客户端模组）的多加载源 + Profile 缓存，
 * 但这是服务端实现：通过 {@link Player#setPlayerProfile(PlayerProfile)} 下发 textures 属性，
 * 没有搬运它的任何代码。</p>
 */
public class SkinPatchManager implements Listener, CommandExecutor, TabCompleter {

    /** 相对插件数据目录的配置文件 */
    private static final String REL_PATH = "万用皮肤补丁/skin.md";

    /** 并发查询的总等待上限（秒）：超时没结果就放弃本轮 */
    private static final int FETCH_TIMEOUT_S = 8;
    /** 单个 HTTP 请求超时（秒） */
    private static final int HTTP_TIMEOUT_S = 6;
    /** 查不到时的负缓存（毫秒）：避免玩家反复进服时反复打接口 */
    private static final long MISS_TTL_MS = 5 * 60_000L;
    /** 负缓存条目上限，超过就整体清空（很小的表） */
    private static final int MISS_MAX = 1000;
    /** 上线后延迟多少 tick 再处理（让登录/验证插件先完成） */
    private static final long JOIN_DELAY_TICKS = 10L;
    /**
     * MineSkin：把图片直链转换成「带签名的 textures 属性」。
     * 客户端只认真正签名过的皮肤属性，直接把外链塞进 textures 里通常不会显示。
     * 用法参考 SkinsRestorer（同为 Paper 服务端皮肤插件）的请求/响应结构，未搬运其代码。
     */
    private static final String MINESKIN_ENDPOINT = "https://api.mineskin.org/v2/generate";
    /** MineSkin 生成可能排队，超时给得比普通接口长 */
    private static final int MINESKIN_TIMEOUT_S = 20;
    /** 允许下载的皮肤图片上限（2 MB；普通皮肤只有几 KB） */
    private static final int MAX_IMAGE_BYTES = 2 * 1024 * 1024;
    /** 后台代查超时（秒）：PHP 可能串行试多个皮肤源，比普通请求给得长 */
    private static final int WEB_LOOKUP_TIMEOUT_S = 15;

    private final Main plugin;
    /** 调 Mojang / MineSkin 等可信接口：正常校验证书 */
    private final HttpClient http;
    /**
     * 只用下载玩家提供的图片：允许自签名证书（配置说明只要求「有 SSL」，不要求 CA 签名）。
     * 绝不用它访问 Mojang / MineSkin，避免把这种宽松校验带到真正的账号接口上。
     */
    private final HttpClient imageHttp;

    /** 昵称(小写) → 皮肤 */
    private final Map<String, CachedSkin> cache = new ConcurrentHashMap<>();
    /** 昵称(小写) → 上次查不到的时间 */
    private final Map<String, Long> misses = new ConcurrentHashMap<>();
    /** 玩家 UUID → 本插件最近下发的 textures value（用于区分登录自带皮肤和自己下发的皮肤） */
    private final Map<java.util.UUID, String> applied = new ConcurrentHashMap<>();
    /** 正在查询中的昵称，防重复请求 */
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    // ---- skin.md 配置（volatile：异步线程读到的永远是一个完整快照）----
    private volatile UrlMode mode = UrlMode.OFF;
    private volatile List<String> whiteList = List.of();
    private volatile List<String> blackList = List.of();
    private volatile List<SkinSource> sources = defaultSources();

    private File file;
    private long lastModified = Long.MIN_VALUE;

    /** 一个缓存下来的皮肤：textures 属性 + 来源 + 缓存时间 */
    public record CachedSkin(String value, String signature, String source, long ts) {}

    /** 一个皮肤源：label 只用于日志/提示；baseUrl 为空表示 Mojang 官方接口 */
    private record SkinSource(String label, String baseUrl) {}

    /** 链接皮肤转换结果：成功时 skin 非空，失败时 error 说明原因 */
    private record UrlResult(CachedSkin skin, String error) {}

    /** 下载到的图片：成功时 bytes 非空，失败时 error 说明原因 */
    private record ImageData(byte[] bytes, String error) {}

    /** URL 校验模式 */
    private enum UrlMode { OFF, WHITE, BLACK }

    public SkinPatchManager(Main plugin) {
        this.plugin = plugin;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(HTTP_TIMEOUT_S))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.imageHttp = newImageClient();
        loadIfChanged();
    }

    // ==================== 配置加载 ====================

    /** 文件有变化才重新加载（mtime 指纹） */
    public synchronized void loadIfChanged() {
        File f = resolveFile();
        if (f == null) return;
        long lm = f.lastModified();
        if (lm == lastModified) return;
        lastModified = lm;
        try {
            parse(Files.readString(f.toPath(), StandardCharsets.UTF_8));
            plugin.getLogger().info("[皮肤] 已加载 " + REL_PATH + "：模式=" + mode
                    + "，白名单" + whiteList.size() + "条，黑名单" + blackList.size() + "条"
                    + "，皮肤源=" + labels(sources));
        } catch (Exception e) {
            plugin.getLogger().warning("[皮肤] " + REL_PATH + " 解析失败，沿用上一次配置: " + e.getMessage());
        }
    }

    /** 数据目录优先；缺失时从 jar 释放；都没有返回 null */
    private File resolveFile() {
        if (file != null && file.exists()) return file;
        File f = new File(plugin.getDataFolder(), REL_PATH);
        if (!f.exists()) {
            try {
                if (plugin.getResource(REL_PATH) != null) {
                    f.getParentFile().mkdirs();
                    plugin.saveResource(REL_PATH, false);
                }
            } catch (Exception ignored) {
            }
        }
        file = f.exists() ? f : null;
        return file;
    }

    /**
     * 解析配置区表格：{@code | 选项 | 参数值 | 说明 |}。
     * ★ 只看「配置区域开始」到「配置区域结束」之间，后面的示例表格里有同名行（模式/白名单），
     *   越界解析会把示例值当成真配置。
     */
    private void parse(String text) {
        UrlMode m = UrlMode.OFF;
        List<String> white = new ArrayList<>();
        List<String> black = new ArrayList<>();
        List<SkinSource> src = new ArrayList<>();
        boolean sawSources = false;

        int start = text.indexOf("配置区域开始");
        int end = text.indexOf("配置区域结束");
        String region = (start >= 0 && end > start) ? text.substring(start, end) : text;

        for (String line : region.split("\n")) {
            String t = line.trim();
            if (!t.startsWith("|")) continue;
            List<String> cells = splitRow(t);
            if (cells.size() < 2) continue;
            String key = clean(cells.get(0));
            String val = clean(cells.get(1));
            switch (key) {
                case "模式" -> m = parseMode(val);
                case "url白名单", "URL白名单" -> white = splitBr(val);
                case "url黑名单", "URL黑名单" -> black = splitBr(val);
                case "皮肤源" -> { sawSources = true; src = parseSources(val); }
                default -> { }
            }
        }
        // 没写「皮肤源」行 → 用默认源；写了但留空 → 关闭自动查询（只用缓存）
        if (!sawSources) src = defaultSources();
        mode = m;
        whiteList = List.copyOf(white);
        blackList = List.copyOf(black);
        sources = List.copyOf(src);
    }

    private static UrlMode parseMode(String v) {
        String s = v == null ? "" : v.trim().toLowerCase(Locale.ROOT);
        return switch (s) {
            case "1", "黑名单", "black" -> UrlMode.BLACK;
            case "2", "白名单", "white", "true" -> UrlMode.WHITE;
            // free/自由 = 不校验，任意地址都允许
            case "0", "false", "off", "free", "自由", "关闭" -> UrlMode.OFF;
            default -> UrlMode.OFF; // 空、* 等也表示不校验
        };
    }

    private static List<SkinSource> defaultSources() {
        // 默认：正版接口 + LittleSkin（BlessingSkin 系，实测可用）
        return List.of(new SkinSource("Mojang", null),
                new SkinSource("littleskin.cn", "https://littleskin.cn"));
    }

    private static List<SkinSource> parseSources(String v) {
        List<SkinSource> out = new ArrayList<>();
        for (String raw : splitBr(v)) {
            String s = clean(raw);
            if (s.isEmpty()) continue;
            if (s.equalsIgnoreCase("mojang") || s.equals("正版") || s.equalsIgnoreCase("official")) {
                out.add(new SkinSource("Mojang", null));
                continue;
            }
            String base = s.contains("://") ? s : "https://" + s;
            String host = hostOf(base);
            if (host == null || host.isBlank()) continue;
            boolean dup = out.stream().anyMatch(o -> o.baseUrl() != null && host.equalsIgnoreCase(o.label()));
            if (!dup) out.add(new SkinSource(host, trimSlash(base)));
        }
        return out;
    }

    private static String labels(List<SkinSource> srcs) {
        List<String> out = new ArrayList<>();
        for (SkinSource s : srcs) out.add(s.label());
        return out.isEmpty() ? "无" : String.join(",", out);
    }

    // ==================== 上线加载 ====================

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        // 延迟一点：登录/验证/OAuth 插件可能还会改动 Profile，先让它们完成
        Bukkit.getScheduler().runTaskLater(plugin, () -> begin(p), JOIN_DELAY_TICKS);
    }

    @EventHandler
    public void onQuit(org.bukkit.event.player.PlayerQuitEvent e) {
        // 玩家退出后清掉「我们自己下发过的皮肤」标记，避免 map 越积越多
        applied.remove(e.getPlayer().getUniqueId());
    }

    /** 进服入口：登录 Profile 自带皮肤 > 内存缓存 > 并发查询 */
    private void begin(Player p) {
        query(p, false, false);
    }

    /**
     * 查询并应用皮肤。
     *
     * @param force  true 时忽略「登录 Profile 自带皮肤」和缓存/负缓存，强制重新查询（/skin update 用），
     *               查询失败时保留旧缓存
     * @param notify true 时把过程结果发给玩家（指令触发）
     */
    private void query(Player p, boolean force, boolean notify) {
        if (!p.isOnline()) return;
        loadIfChanged();
        String name = p.getName();
        String key = key(name);

        if (!force) {
            // ① 真实账号登录带下来的 textures（正版/OAuth）：最权威，直接缓存。
            //    但要排除我们自己下发过的皮肤，否则 /skin update 会误以为是登录皮肤而静默返回。
            ProfileProperty existing = texturesProperty(p.getPlayerProfile());
            if (existing != null && !existing.getValue().equals(applied.get(p.getUniqueId()))) {
                cache.put(key, new CachedSkin(existing.getValue(), existing.getSignature(),
                        "登录账号", System.currentTimeMillis()));
                return;
            }
            // ② 内存缓存优先
            CachedSkin hit = cache.get(key);
            if (hit != null) {
                apply(p, hit);
                return;
            }
            // ③ 负缓存期内不重复查询
            Long missAt = misses.get(key);
            if (missAt != null && System.currentTimeMillis() - missAt < MISS_TTL_MS) {
                if (notify) p.sendMessage("§7[皮肤] 最近查询过但没有结果，稍后再试（或检查皮肤源）");
                return;
            }
        }
        if (!inFlight.add(key)) {
            if (notify) p.sendMessage("§7[皮肤] 正在查询中，请稍候…");
            return;
        }

        List<SkinSource> srcs = sources;
        if (srcs.isEmpty()) {
            if (notify) p.sendMessage("§7[皮肤] 没有配置皮肤源，正在向后台确认…");
            webLookup(p, name, notify, key, srcs);
            return;
        }
        plugin.getLogger().info("[皮肤] " + name + " 开始并发查询: " + labels(srcs));
        race(srcs, name).whenComplete((skin, t) -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (skin != null) {
                finishHit(p, name, key, skin, notify);
                return;
            }
            // 皮肤源没结果：交给后台兜底（先看托管皮肤，没有就由 PHP 代查）
            webLookup(p, name, notify, key, srcs);
        }));
    }

    /**
     * 后台兜底：POST api/skin.php?action=lookup（secret 鉴权）。
     * PHP 先查该玩家在后台托管的皮肤，没有则代为查询外部皮肤源，
     * 把结果（托管地址 / 签名后的 textures）回传给 Java。
     */
    private void webLookup(Player p, String name, boolean notify, String key, List<SkinSource> srcs) {
        String wb = webBase();
        String secret = plugin.webManager == null ? null : plugin.webManager.getSecretKey();
        if (wb == null || secret == null || secret.isBlank()) {
            finishMiss(p, name, notify, key, srcs);
            return;
        }
        JsonObject body = new JsonObject();
        body.addProperty("player", name);
        JsonArray arr = new JsonArray();
        for (SkinSource s : srcs) arr.add(s.baseUrl() == null ? "mojang" : s.baseUrl());
        body.add("sources", arr);
        String url = trimSlash(wb) + "/api/skin.php?action=lookup&secret=" + enc(secret);
        plugin.getLogger().info("[皮肤] " + name + " 皮肤源无结果，转后台代查");
        if (notify) p.sendMessage("§7[皮肤] 皮肤源没查到，正在向后台确认…");
        request("POST", url, body.toString(), WEB_LOOKUP_TIMEOUT_S).whenComplete((res, t) ->
                Bukkit.getScheduler().runTask(plugin, () -> {
                    JsonObject data = null;
                    if (res != null && res.isJsonObject()) {
                        JsonElement d = res.getAsJsonObject().get("data");
                        if (d != null && d.isJsonObject()) data = d.getAsJsonObject();
                    }
                    boolean found = data != null && data.has("found")
                            && !data.get("found").isJsonNull() && data.get("found").getAsBoolean();
                    if (!found) {
                        finishMiss(p, name, notify, key, srcs);
                        return;
                    }
                    if ("web".equals(optString(data, "kind"))) {
                        applyWebHostedSkin(p, name, notify, key, srcs, optString(data, "url"));
                        return;
                    }
                    String value = optString(data, "value");
                    if (value == null || value.isBlank()) {
                        finishMiss(p, name, notify, key, srcs);
                        return;
                    }
                    String source = optString(data, "source");
                    CachedSkin skin = new CachedSkin(value, optString(data, "signature"),
                            "后台代查(" + (source == null || source.isBlank() ? "?" : source) + ")",
                            System.currentTimeMillis());
                    finishHit(p, name, key, skin, notify);
                }));
    }

    /** 后台托管的皮肤是 PNG：下载后交 MineSkin 换签名，再应用 */
    private void applyWebHostedSkin(Player p, String name, boolean notify, String key,
                                    List<SkinSource> srcs, String skinUrl) {
        if (skinUrl == null || skinUrl.isBlank()) {
            finishMiss(p, name, notify, key, srcs);
            return;
        }
        plugin.getLogger().info("[皮肤] " + name + " 使用后台托管皮肤: " + skinUrl);
        fetchMineSkin(skinUrl, name).whenComplete((r, t) ->
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (r == null || r.skin() == null) {
                        String why = (r == null || r.error() == null) ? "网络错误或服务不可用" : r.error();
                        plugin.getLogger().warning("[皮肤] 后台皮肤转换失败 " + name + ": " + why);
                        finishMiss(p, name, notify, key, srcs);
                        return;
                    }
                    finishHit(p, name, key, new CachedSkin(r.skin().value(), r.skin().signature(),
                            "后台托管", System.currentTimeMillis()), notify);
                }));
    }

    /** 一次查询成功：清负缓存、写缓存、在线就应用 */
    private void finishHit(Player p, String name, String key, CachedSkin skin, boolean notify) {
        inFlight.remove(key);
        misses.remove(key);
        cache.put(key, skin);
        evictIfNeeded();
        if (p.isOnline()) {
            apply(p, skin);
            plugin.getLogger().info("[皮肤] " + name + " ← " + skin.source() + " 已应用");
            if (notify) p.sendMessage("§a[皮肤] 已更新: §e" + skin.source());
        }
    }

    /** 一次查询彻底失败：写负缓存并提示 */
    private void finishMiss(Player p, String name, boolean notify, String key, List<SkinSource> srcs) {
        inFlight.remove(key);
        if (misses.size() > MISS_MAX) misses.clear();
        misses.put(key, System.currentTimeMillis());
        plugin.getLogger().info("[皮肤] " + name + " 皮肤源与后台均无结果");
        if (notify) p.sendMessage("§c[皮肤] 各皮肤源都没有查到你的皮肤（" + labels(srcs) + "），后台也没有");
    }

    /** 缓存上限保护：超过 5000 条时按缓存时间淘汰最旧的，保留最近 4000 条 */
    private void evictIfNeeded() {
        if (cache.size() <= 5000) return;
        List<Map.Entry<String, CachedSkin>> all = new ArrayList<>(cache.entrySet());
        all.sort(Map.Entry.comparingByValue(java.util.Comparator.comparingLong(CachedSkin::ts)));
        int drop = all.size() - 4000;
        for (int i = 0; i < drop; i++) {
            Map.Entry<String, CachedSkin> en = all.get(i);
            cache.remove(en.getKey(), en.getValue());
        }
    }

    /** 并发查询：第一个拿到皮肤的源获胜；全部失败/超时返回 null */
    private CompletableFuture<CachedSkin> race(List<SkinSource> srcs, String name) {
        CompletableFuture<CachedSkin> winner = new CompletableFuture<>();
        if (srcs.isEmpty()) return CompletableFuture.completedFuture(null);
        AtomicInteger left = new AtomicInteger(srcs.size());
        for (SkinSource src : srcs) {
            fetchFrom(src, name).whenComplete((skin, t) -> {
                if (skin != null) winner.complete(skin);
                else if (left.decrementAndGet() == 0) winner.complete(null);
            });
        }
        return winner.completeOnTimeout(null, FETCH_TIMEOUT_S, TimeUnit.SECONDS);
    }

    private CompletableFuture<CachedSkin> fetchFrom(SkinSource src, String name) {
        return src.baseUrl() == null ? fetchMojang(name) : fetchYggdrasil(src.baseUrl(), name);
    }

    /** Mojang 官方：昵称 → UUID → 带签名的 textures 属性 */
    private CompletableFuture<CachedSkin> fetchMojang(String name) {
        return getJson("https://api.mojang.com/users/profiles/minecraft/" + enc(name)).thenCompose(res -> {
            String id = (res != null && res.isJsonObject()) ? optString(res.getAsJsonObject(), "id") : null;
            if (id == null || id.isBlank()) return CompletableFuture.completedFuture(null);
            return getJson("https://sessionserver.mojang.com/session/minecraft/profile/"
                    + id + "?unsigned=false").thenApply(prof -> texturesOf(prof, "Mojang"));
        });
    }

    /** BlessingSkin 系（LittleSkin 等）：Yggdrasil 公开接口按昵称取档案 */
    private CompletableFuture<CachedSkin> fetchYggdrasil(String baseUrl, String name) {
        String api = trimSlash(baseUrl) + "/api/yggdrasil";
        JsonArray body = new JsonArray();
        body.add(name);
        return postJson(api + "/api/profiles/minecraft", body.toString()).thenCompose(res -> {
            String id = null;
            if (res != null && res.isJsonArray()) {
                JsonArray arr = res.getAsJsonArray();
                if (arr.size() > 0 && arr.get(0).isJsonObject()) id = optString(arr.get(0).getAsJsonObject(), "id");
            }
            if (id == null || id.isBlank()) return CompletableFuture.completedFuture(null);
            return getJson(api + "/sessionserver/session/minecraft/profile/" + id + "?unsigned=false")
                    .thenApply(prof -> texturesOf(prof, hostOf(baseUrl)));
        });
    }

    /** 从 profile JSON 里取 textures 属性（value + signature） */
    private static CachedSkin texturesOf(JsonElement profEl, String source) {
        if (profEl == null || !profEl.isJsonObject()) return null;
        JsonArray props = profEl.getAsJsonObject().getAsJsonArray("properties");
        if (props == null) return null;
        for (JsonElement el : props) {
            if (!el.isJsonObject()) continue;
            JsonObject o = el.getAsJsonObject();
            if (!"textures".equals(optString(o, "name"))) continue;
            String value = optString(o, "value");
            if (value == null || value.isEmpty()) continue;
            return new CachedSkin(value, optString(o, "signature"), source, System.currentTimeMillis());
        }
        return null;
    }

    /** 把皮肤应用到在线玩家（必须主线程） */
    private void apply(Player p, CachedSkin s) {
        PlayerProfile prof = p.getPlayerProfile();
        ProfileProperty pp = (s.signature() == null || s.signature().isBlank())
                ? new ProfileProperty("textures", s.value())
                : new ProfileProperty("textures", s.value(), s.signature());
        prof.setProperty(pp);
        p.setPlayerProfile(prof);
        applied.put(p.getUniqueId(), s.value());
    }

    private static ProfileProperty texturesProperty(PlayerProfile prof) {
        if (prof == null) return null;
        for (ProfileProperty pp : prof.getProperties()) {
            if ("textures".equals(pp.getName()) && pp.getValue() != null && !pp.getValue().isEmpty()) return pp;
        }
        return null;
    }

    // ==================== HTTP ====================

    private CompletableFuture<JsonElement> getJson(String url) {
        return request("GET", url, null);
    }

    private CompletableFuture<JsonElement> postJson(String url, String body) {
        return request("POST", url, body);
    }

    private String userAgent() {
        return "Sdf1_login/" + plugin.getPluginMeta().getVersion() + " (skin patch)";
    }

    /**
     * 下载玩家图片专用的 HttpClient：信任自签名证书。
     * 配置说明的口径是「必须有 SSL，不论是自签名还是 CA 签名」，即只要求加密、不验证身份；
     * 这个客户端只用于图片地址，Mojang / MineSkin 仍走严格校验的 {@link #http}。
     */
    private static HttpClient newImageClient() {
        HttpClient.Builder b = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(HTTP_TIMEOUT_S))
                .followRedirects(HttpClient.Redirect.NORMAL);
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) { }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) { }

                @Override
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }}, new SecureRandom());
            b.sslContext(ctx);
        } catch (Exception ignored) {
            // 构造失败就用默认校验，不影响插件启动
        }
        return b.build();
    }

    private CompletableFuture<JsonElement> request(String method, String url, String body) {
        return request(method, url, body, HTTP_TIMEOUT_S);
    }

    /** 发 JSON 请求：非 200 一律把状态码、地址（密钥打码）和原始响应片段打到控制台 */
    private CompletableFuture<JsonElement> request(String method, String url, String body, int timeoutS) {
        HttpRequest req;
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(timeoutS))
                    .header("User-Agent", userAgent())
                    .header("Accept", "application/json");
            if ("POST".equals(method)) {
                b.header("Content-Type", "application/json");
                b.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body, StandardCharsets.UTF_8));
            } else {
                b.GET();
            }
            req = b.build();
        } catch (Exception e) {
            plugin.getLogger().warning("[皮肤] 请求构造失败 " + method + " " + safeUrl(url)
                    + " → " + rootMessage(e));
            return CompletableFuture.completedFuture(null);
        }
        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .thenApply(resp -> {
                    if (resp.statusCode() != 200) {
                        logHttp(method, url, resp.statusCode(), resp.body());
                        return null;
                    }
                    try {
                        return JsonParser.parseString(resp.body());
                    } catch (Exception e) {
                        plugin.getLogger().warning("[皮肤] 响应不是合法 JSON " + method + " " + safeUrl(url)
                                + " | 响应: " + snippet(resp.body()));
                        return null;
                    }
                })
                .exceptionally(t -> {
                    plugin.getLogger().warning("[皮肤] 请求异常 " + method + " " + safeUrl(url)
                            + " → " + rootMessage(t));
                    return null;
                });
    }

    /** 日志用地址：secret/token/key 这类查询参数一律打码 */
    private static String safeUrl(String url) {
        if (url == null) return "";
        return url.replaceAll("(?i)(secret|token|key)=([^&]*)", "$1=***");
    }

    /** 响应片段：压成一行并截断，避免刷屏 */
    private static String snippet(String body) {
        String s = body == null ? "" : body.replaceAll("\\s+", " ").trim();
        return s.length() > 400 ? s.substring(0, 400) + "…" : s;
    }

    /** 非 200 统一日志：状态码 + 方法 + 地址 + 原始响应片段 */
    private void logHttp(String method, String url, int status, String body) {
        plugin.getLogger().warning("[皮肤] HTTP " + status + " " + method + " " + safeUrl(url)
                + (body == null || body.isEmpty() ? "" : " | 响应: " + snippet(body)));
    }

    // ==================== 指令 ====================

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        loadIfChanged();
        if (args.length == 0) { help(sender, label); return true; }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "url" -> { return cmdUrl(sender, args); }
            case "clear", "清理", "清除" -> { return cmdClear(sender); }
            case "ol", "正版" -> { return cmdOnline(sender, args); }
            case "update", "更新" -> { return cmdUpdate(sender); }
            case "get", "获取" -> { return cmdGet(sender, args); }
            case "add", "添加" -> { return cmdList(sender, args, true); }
            case "remove", "del", "删除" -> { return cmdList(sender, args, false); }
            case "addblack", "加黑" -> { return cmdBlack(sender, args, true); }
            case "removeblack", "delblack", "删黑", "去黑" -> { return cmdBlack(sender, args, false); }
            case "model", "模式" -> { return cmdModel(sender, args); }
            case "list", "列表" -> { return cmdShowList(sender); }
            case "cache", "缓存" -> { return cmdCache(sender); }
            default -> { help(sender, label); return true; }
        }
    }

    /** 帮助：按权限打印（OP / 插件管理员看全部，普通玩家只看能用的） */
    private void help(CommandSender s, String label) {
        boolean admin = canAdmin(s);
        s.sendMessage("§a§l万用皮肤补丁 §7(" + label + ")");
        s.sendMessage("§e/" + label + " §7- 查看帮助");
        s.sendMessage("§e/" + label + " url <图片直链> §7- 用链接设置自己的皮肤");
        s.sendMessage("§e/" + label + " clear §7- 清除当前皮肤，恢复默认外观");
        s.sendMessage("§e/" + label + " ol <玩家名> §7- 用正版玩家的皮肤");
        s.sendMessage("§e/" + label + " update §7- 清缓存并重新查询");
        s.sendMessage("§e/" + label + " get [玩家] §7- 查看皮肤缓存");
        s.sendMessage("§e/" + label + " list §7- 列出当前白/黑名单全部地址");
        if (admin) {
            s.sendMessage("§e/" + label + " add <地址> §7- 加白/加黑一个地址 §8(管理员)");
            s.sendMessage("§e/" + label + " remove <地址> §7- 删除一个地址 §8(管理员)");
            s.sendMessage("§e/" + label + " addblack <地址> §7- 加入黑名单 §8(管理员)");
            s.sendMessage("§e/" + label + " removeblack <地址> §7- 移出黑名单 §8(管理员)");
            s.sendMessage("§e/" + label + " model [white|black|free|off] §7- 查看/切换 URL 模式 §8(管理员)");
            s.sendMessage("§e/" + label + " cache §7- 查看内存缓存 §8(管理员)");
        } else {
            s.sendMessage("§8更多管理指令需要 OP 或插件管理员权限");
        }
        s.sendMessage("§7当前模式: §f" + modeName() + " §7，皮肤源: §f" + labels(sources)
                + " §7，缓存 §f" + cache.size() + " §7个");
    }

    private boolean cmdUrl(CommandSender sender, String[] args) {
        if (!(sender instanceof Player p)) { sender.sendMessage("§c只有玩家可以使用该指令"); return true; }
        if (args.length < 2) { p.sendMessage("§c用法: /skin url <图片直链>"); return true; }
        // 规范化：缺 scheme 补 https；http 且配置里同域名写了 https 时自动补 s（要和源站走 SSL）
        String url = normalizeUrl(args[1]);
        UrlCheck check = checkUrl(url);
        p.sendMessage("§7[皮肤] 地址: §f" + url
                + (probeSsl(url) ? " §8(先试 https，失败回退 http)" : ""));
        if (!check.allowed()) {
            p.sendMessage("§c[皮肤] 该地址不可用 §7(" + check.reason() + ")");
            p.sendMessage("§7当前模式: §f" + modeName() + " §7，白名单: §f" + listText(whiteList)
                    + " §7，黑名单: §f" + listText(blackList));
            return true;
        }
        p.sendMessage("§a[皮肤] 该地址可用 §7(" + check.reason() + ")");
        p.sendMessage("§7[皮肤] 正在转换链接为皮肤，请稍候…");
        fetchMineSkin(url, p.getName()).whenComplete((res, t) -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (!p.isOnline()) return;
            if (res == null || res.skin() == null) {
                String why = (res == null || res.error() == null) ? "网络错误或服务不可用" : res.error();
                p.sendMessage("§c[皮肤] 转换失败: §7" + why);
                p.sendMessage("§7请确认链接是可以直接打开的 PNG 皮肤图片，或稍后再试（MineSkin 有频率限制）");
                return;
            }
            cache.put(key(p.getName()), res.skin());
            evictIfNeeded();
            apply(p, res.skin());
            p.sendMessage("§a[皮肤] §f已应用链接皮肤: §e" + url);
        }));
        return true;
    }

    /**
     * 清除当前皮肤：删掉本插件缓存的皮肤与「已下发」标记，
     * 再从玩家 Profile 里移除 textures 属性并重新下发，客户端即回到默认外观。
     */
    private boolean cmdClear(CommandSender sender) {
        if (!(sender instanceof Player p)) { sender.sendMessage("§c只有玩家可以使用该指令"); return true; }
        String k = key(p.getName());
        CachedSkin old = cache.remove(k);
        misses.remove(k);
        applied.remove(p.getUniqueId());
        PlayerProfile prof = p.getPlayerProfile();
        boolean hadTextures = prof.removeProperty("textures");
        p.setPlayerProfile(prof);
        if (hadTextures || old != null) {
            p.sendMessage("§a[皮肤] §f已清除当前皮肤，恢复默认外观"
                    + (old != null && old.source() != null ? " §7(原皮肤来源: " + old.source() + ")" : ""));
            p.sendMessage("§7重新设置: §e/skin url <图片直链> §7或 §e/skin ol <玩家名>");
        } else {
            p.sendMessage("§7[皮肤] 当前没有已应用的皮肤，缓存已清空");
        }
        return true;
    }

    /**
     * 把图片直链转换成带签名的 textures 属性：
     * 先由本插件下载图片（白/黑名单校验的就是这一步的地址），再以 multipart 文件上传给 MineSkin。
     *
     * <p>为什么不直接把 URL 交给 MineSkin：实测同一张图，
     * 传 URL 会返回 {@code Invalid image file size: undefined}
     * （MineSkin 抓不到图床的图片），改用文件上传则成功。
     * 本机下载还能顺便校验图片类型、尺寸和大小，报错也更具体。</p>
     *
     * <p>MineSkin 请求字段与 SkinsRestorer（同为 Paper 服务端皮肤插件）一致：
     * variant/name/visibility，响应取 {@code skin.texture.data.value} 与 {@code signature}。</p>
     */
    private CompletableFuture<UrlResult> fetchMineSkin(String url, String name) {
        return downloadImage(url).thenCompose(img -> {
            if (img.bytes() == null) return CompletableFuture.completedFuture(new UrlResult(null, img.error()));
            return uploadToMineSkin(img.bytes(), name);
        });
    }

    /**
     * 下载并校验图片。
     * 裸域名白名单（如 {@code example.com}）不强制 SSL：先试 https，失败再回退纯 http 明文；
     * 带 {@code https://} 的条目已经在上一步强制补成 https，不会走明文回退。
     */
    private CompletableFuture<ImageData> downloadImage(String url) {
        if (!probeSsl(url)) return downloadOnce(url);
        String httpsUrl = "https://" + url.substring(7);
        return downloadOnce(httpsUrl).thenCompose(first -> {
            if (first.bytes() != null) return CompletableFuture.completedFuture(first);
            return downloadOnce(url).thenApply(second -> second.bytes() != null ? second
                    : new ImageData(null, "SSL: " + first.error() + "；明文: " + second.error()));
        });
    }

    /** 该地址是否属于「先试 SSL、再试明文」：http 且名单里只有裸域名（没有 https 条目） */
    private boolean probeSsl(String url) {
        if (url == null || !url.regionMatches(true, 0, "http://", 0, 7)) return false;
        String host = hostOf(url);
        return !hasHttpsEntry(host) && hasBareEntry(host);
    }

    /** 名单里是否有同域名的裸域名条目（不带 scheme，表示不强制 SSL） */
    private boolean hasBareEntry(String host) {
        for (List<String> l : List.of(whiteList, blackList)) {
            for (String e : l) {
                String c = clean(e);
                if (c.isEmpty() || c.contains("://")) continue;
                // 单独的 * 只是「全部允许」，不代表该域名有 SSL，不做 https 探测
                if (c.equals("*")) continue;
                if (hostMatch(host, c)) return true;
            }
        }
        return false;
    }

    /** 下载一次（不换协议）：校验必须是 PNG、皮肤尺寸、大小不超过上限 */
    private CompletableFuture<ImageData> downloadOnce(String url) {
        HttpRequest req;
        try {
            req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(HTTP_TIMEOUT_S))
                    .header("User-Agent", userAgent())
                    .header("Accept", "image/png,image/*;q=0.8,*/*;q=0.5")
                    .GET()
                    .build();
        } catch (Exception e) {
            return CompletableFuture.completedFuture(new ImageData(null, "地址格式不正确"));
        }
        return imageHttp.sendAsync(req, HttpResponse.BodyHandlers.ofByteArray()).thenApply(resp -> {
            if (resp.statusCode() != 200) {
                logHttp("GET-IMG", url, resp.statusCode(), "");
                return new ImageData(null, "图片地址返回 HTTP " + resp.statusCode());
            }
            byte[] b = resp.body();
            if (b == null || b.length == 0) return new ImageData(null, "图片内容为空");
            if (b.length > MAX_IMAGE_BYTES) {
                return new ImageData(null, "图片太大（上限 " + (MAX_IMAGE_BYTES / 1024) + " KB）");
            }
            int[] wh = pngSize(b);
            if (wh == null) return new ImageData(null, "不是有效的 PNG 图片");
            int w = wh[0];
            int h = wh[1];
            if (w <= 0 || h <= 0 || w % 64 != 0 || h % 32 != 0 || (h != w && h != w / 2)) {
                return new ImageData(null, "图片尺寸 " + w + "x" + h
                        + " 不是皮肤尺寸（需 64x32/64x64 或它们的整数倍）");
            }
            return new ImageData(b, null);
        }).exceptionally(t -> {
            String msg = "下载图片失败: " + rootMessage(t);
            plugin.getLogger().warning("[皮肤] " + msg + " " + safeUrl(url));
            return new ImageData(null, msg);
        });
    }

    /** 以 multipart/form-data 上传 PNG 给 MineSkin，换回签名后的 textures 属性 */
    private CompletableFuture<UrlResult> uploadToMineSkin(byte[] png, String name) {
        String boundary = "----Sdf1Login" + Long.toHexString(System.nanoTime());
        byte[] body = multipartBody(boundary, name, png);
        HttpRequest req;
        try {
            req = HttpRequest.newBuilder(URI.create(MINESKIN_ENDPOINT))
                    .timeout(Duration.ofSeconds(MINESKIN_TIMEOUT_S))
                    .header("User-Agent", userAgent())
                    .header("Accept", "application/json")
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build();
        } catch (Exception e) {
            return CompletableFuture.completedFuture(new UrlResult(null, "请求构造失败"));
        }
        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .thenApply(resp -> {
                    if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                        logHttp("POST-MineSkin", MINESKIN_ENDPOINT, resp.statusCode(), resp.body());
                    }
                    return parseMineSkin(resp.body());
                })
                .exceptionally(t -> {
                    String msg = "连接 MineSkin 失败: " + rootMessage(t);
                    plugin.getLogger().warning("[皮肤] " + msg);
                    return new UrlResult(null, msg);
                });
    }

    /** 拼 multipart 请求体：variant/visibility/name 三个文本字段 + file 文件字段 */
    private static byte[] multipartBody(String boundary, String name, byte[] png) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (String[] f : new String[][]{{"variant", "classic"}, {"visibility", "unlisted"}, {"name", name}}) {
            if (f[1] == null || f[1].isBlank()) continue;
            out.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + f[0]
                    + "\"\r\n\r\n" + f[1] + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
        out.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\";"
                + " filename=\"skin.png\"\r\nContent-Type: image/png\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.writeBytes(png);
        out.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    /** 解析 MineSkin 响应：成功取签名属性，失败拼出原因（含限流等待时间） */
    private static UrlResult parseMineSkin(String body) {
        JsonElement res;
        try {
            res = JsonParser.parseString(body);
        } catch (Exception e) {
            return new UrlResult(null, "服务返回了无法解析的内容");
        }
        if (res == null || !res.isJsonObject()) return new UrlResult(null, "服务无响应");
        JsonObject o = res.getAsJsonObject();
        JsonElement okEl = o.get("success");
        boolean ok = okEl != null && !okEl.isJsonNull() && okEl.getAsBoolean();
        if (ok) {
            JsonObject data = obj(obj(obj(o, "skin"), "texture"), "data");
            String value = optString(data, "value");
            if (value != null && !value.isBlank()) {
                return new UrlResult(new CachedSkin(value, optString(data, "signature"),
                        "链接", System.currentTimeMillis()), null);
            }
            return new UrlResult(null, "响应缺少皮肤数据");
        }
        String err = null;
        JsonElement errors = o.get("errors");
        if (errors != null && errors.isJsonArray() && !errors.getAsJsonArray().isEmpty()) {
            JsonElement first = errors.getAsJsonArray().get(0);
            if (first.isJsonObject()) {
                JsonObject eo = first.getAsJsonObject();
                String msg = optString(eo, "message");
                String code = optString(eo, "code");
                err = (msg == null || msg.isBlank()) ? code : msg;
            }
        }
        String secs = optString(obj(obj(o, "rateLimit"), "delay"), "seconds");
        if (secs != null) err = (err == null ? "请求过于频繁" : err) + "（约 " + secs + " 秒后可重试）";
        return new UrlResult(null, err == null ? "图片无法识别" : err);
    }

    private boolean cmdOnline(CommandSender sender, String[] args) {
        if (!(sender instanceof Player p)) { sender.sendMessage("§c只有玩家可以使用该指令"); return true; }
        if (args.length < 2) { p.sendMessage("§c用法: /skin ol <玩家名>"); return true; }
        String target = args[1];
        // ★ 目标玩家在线时拒绝：两个在线玩家同时用同一张皮肤会冲突。
        //   本人查自己放行（Alex 用 ol steve 才拦；steve 用 ol steve 正常应用）。
        Player online = Bukkit.getPlayerExact(target);
        if (online == null) {
            for (Player op : Bukkit.getOnlinePlayers()) {
                if (op.getName().equalsIgnoreCase(target)) { online = op; break; }
            }
        }
        if (online != null && !online.getUniqueId().equals(p.getUniqueId())) {
            p.sendMessage("§c[皮肤] 玩家 §e" + online.getName()
                    + " §c当前在线，已拒绝：两个在线玩家使用同一张皮肤会冲突，请等他下线后再试");
            return true;
        }
        p.sendMessage("§7正在通过后台查询 §e" + target + " §7的正版皮肤…");
        webMojangLookup(p, target);
        return true;
    }

    /**
     * /skin ol：经 PHP 后台代查 Mojang。
     * 与进服兜底不同，后台这次只打 Mojang，不查 PHP 自己的托管皮肤，也不查其它平台。
     * 后台未配置时才退回本地直查，避免功能整体不可用。
     */
    private void webMojangLookup(Player p, String target) {
        String wb = webBase();
        String secret = plugin.webManager == null ? null : plugin.webManager.getSecretKey();
        if (wb == null || secret == null || secret.isBlank()) {
            p.sendMessage("§7[皮肤] 后台未配置，改为直接查询 Mojang…");
            fetchMojang(target).whenComplete((skin, t) -> Bukkit.getScheduler().runTask(plugin, () -> {
                if (!p.isOnline()) return;
                if (skin == null) { p.sendMessage("§c[皮肤] 未找到 §e" + target + " §c的正版皮肤"); return; }
                CachedSkin s = new CachedSkin(skin.value(), skin.signature(),
                        "Mojang(" + target + ")", System.currentTimeMillis());
                cache.put(key(p.getName()), s);
                evictIfNeeded();
                apply(p, s);
                p.sendMessage("§a[皮肤] §f已应用 §e" + target + " §f的正版皮肤");
            }));
            return;
        }
        JsonObject body = new JsonObject();
        body.addProperty("player", target);
        // ★ 只查 Mojang：后台不读托管皮肤表，也不查 BlessingSkin 等其它平台
        body.addProperty("mode", "mojang");
        String url = trimSlash(wb) + "/api/skin.php?action=lookup&secret=" + enc(secret);
        plugin.getLogger().info("[皮肤] " + target + " 转后台代查 Mojang");
        request("POST", url, body.toString(), WEB_LOOKUP_TIMEOUT_S).whenComplete((res, t) ->
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (!p.isOnline()) return;
                    JsonObject data = null;
                    if (res != null && res.isJsonObject()) {
                        JsonElement d = res.getAsJsonObject().get("data");
                        if (d != null && d.isJsonObject()) data = d.getAsJsonObject();
                    }
                    boolean found = data != null && data.has("found")
                            && !data.get("found").isJsonNull() && data.get("found").getAsBoolean();
                    String value = found ? optString(data, "value") : null;
                    if (value == null || value.isBlank()) {
                        p.sendMessage("§c[皮肤] 未找到 §e" + target + " §c的正版皮肤");
                        return;
                    }
                    String source = optString(data, "source");
                    CachedSkin skin = new CachedSkin(value, optString(data, "signature"),
                            "后台代查Mojang(" + (source == null || source.isBlank() ? "Mojang" : source) + ")",
                            System.currentTimeMillis());
                    cache.put(key(p.getName()), skin);
                    evictIfNeeded();
                    apply(p, skin);
                    p.sendMessage("§a[皮肤] §f已应用 §e" + target + " §f的正版皮肤");
                }));
    }

    private boolean cmdUpdate(CommandSender sender) {
        if (!(sender instanceof Player p)) { sender.sendMessage("§c只有玩家可以使用该指令"); return true; }
        p.sendMessage("§a[皮肤] §f正在重新查询你的皮肤…");
        // force：忽略登录 Profile 自带皮肤、缓存和负缓存；查询失败时旧缓存仍在
        query(p, true, true);
        return true;
    }

    private boolean cmdGet(CommandSender sender, String[] args) {
        String target = args.length >= 2 ? args[1]
                : (sender instanceof Player p ? p.getName() : null);
        if (target == null) { sender.sendMessage("§c用法: /skin get <玩家>"); return true; }
        CachedSkin s = cache.get(key(target));
        if (s == null) {
            sender.sendMessage("§7" + target + " 暂无皮肤缓存"
                    + (misses.containsKey(key(target)) ? "（上次查询无结果）" : ""));
            return true;
        }
        sender.sendMessage("§a[皮肤] §f" + target + " §7来源: §e" + s.source()
                + " §7缓存于: §e" + new SimpleDateFormat("HH:mm:ss").format(new Date(s.ts()))
                + (s.signature() == null || s.signature().isBlank() ? " §8(无签名)" : " §8(已签名)"));
        return true;
    }

    private boolean cmdList(CommandSender sender, String[] args, boolean add) {
        if (!canAdmin(sender)) { sender.sendMessage("§c该地址不可访问（域名不存在或不在允许列表内）"); return true; }
        if (args.length < 2) {
            sender.sendMessage("§c用法: /skin " + (add ? "add" : "remove") + " <地址>");
            return true;
        }
        String url = args[1];
        List<String> white = new ArrayList<>(whiteList);
        List<String> black = new ArrayList<>(blackList);
        List<String> list = (mode == UrlMode.BLACK) ? black : white;
        if (add) {
            if (!list.contains(url)) list.add(url);
        } else {
            list.remove(url);
        }
        Map<String, String> rows = new LinkedHashMap<>();
        rows.put("url白名单", String.join("<br>", white));
        rows.put("url黑名单", String.join("<br>", black));
        sender.sendMessage(writeConfigRows(rows)
                ? "§a[皮肤] §f列表已更新并重载（当前模式: " + modeName() + "）"
                : "§c写入配置失败，请检查 " + REL_PATH + " 是否可写");
        return true;
    }

    /** 显式加黑 / 删黑：不受当前 URL 模式影响，直接改 url黑名单 一行 */
    private boolean cmdBlack(CommandSender sender, String[] args, boolean add) {
        if (!canAdmin(sender)) { sender.sendMessage("§c该地址不可访问（域名不存在或不在允许列表内）"); return true; }
        if (args.length < 2) {
            sender.sendMessage("§c用法: /skin " + (add ? "addblack" : "removeblack") + " <地址>");
            return true;
        }
        String url = args[1];
        List<String> black = new ArrayList<>(blackList);
        if (add) {
            if (!black.contains(url)) black.add(url);
        } else {
            black.remove(url);
        }
        boolean ok = writeConfigRows(Map.of("url黑名单", String.join("<br>", black)));
        sender.sendMessage(ok
                ? "§a[皮肤] §f黑名单已" + (add ? "添加" : "移除") + "并重载（当前 " + black.size() + " 条）"
                : "§c写入配置失败，请检查 " + REL_PATH + " 是否可写");
        return true;
    }

    private boolean cmdModel(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage("§a[皮肤] §f当前 URL 模式: §e" + modeName()
                    + " §7(白名单 " + whiteList.size() + " 条，黑名单 " + blackList.size() + " 条)");
            return true;
        }
        if (!canAdmin(sender)) { sender.sendMessage("§c模式不是一个合法有效的键值"); return true; }
        String v = args[1].toLowerCase(Locale.ROOT);
        UrlMode m = switch (v) {
            case "white", "白名单", "2", "true" -> UrlMode.WHITE;
            case "black", "黑名单", "1" -> UrlMode.BLACK;
            case "off", "false", "0", "free", "自由", "关", "关闭" -> UrlMode.OFF;
            default -> null;
        };
        if (m == null) {
            sender.sendMessage("§c用法: /skin model <white|black|free|off>");
            return true;
        }
        String text = m == UrlMode.WHITE ? "白名单" : m == UrlMode.BLACK ? "黑名单" : "自由";
        boolean ok = writeConfigRows(Map.of("模式", text));
        sender.sendMessage(ok ? "§a[皮肤] §f模式已切换为 §e" + modeName() : "§c写入配置失败");
        return true;
    }

    /** 列出当前白/黑名单的全部地址 */
    private boolean cmdShowList(CommandSender sender) {
        sender.sendMessage("§a[皮肤] §f当前模式: §e" + modeName());
        String wb = webBase();
        sender.sendMessage("§7web通信地址 §f(始终允许): §e" + (wb == null ? "未配置" : wb));
        sender.sendMessage("§7白名单 §f(" + whiteList.size() + "):");
        if (whiteList.isEmpty()) sender.sendMessage("§8- 空");
        else for (String s : whiteList) sender.sendMessage("§7- §f" + s);
        sender.sendMessage("§7黑名单 §f(" + blackList.size() + "):");
        if (blackList.isEmpty()) sender.sendMessage("§8- 空");
        else for (String s : blackList) sender.sendMessage("§7- §f" + s);
        return true;
    }

    private boolean cmdCache(CommandSender sender) {
        if (!canAdmin(sender)) { sender.sendMessage("§c参数不是一个合法有效的键值"); return true; }
        sender.sendMessage("§a[皮肤] §f内存缓存 §e" + cache.size() + " §f个，负缓存 §e" + misses.size() + " §f个");
        int i = 0;
        for (Map.Entry<String, CachedSkin> en : cache.entrySet()) {
            if (i++ >= 20) { sender.sendMessage("§7…"); break; }
            sender.sendMessage("§7- §f" + en.getKey() + " §7← §e" + en.getValue().source());
        }
        return true;
    }

    private boolean canAdmin(CommandSender s) {
        return s.isOp() || plugin.isAdmin(s);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> base = new ArrayList<>(List.of("url", "clear", "ol", "update", "get", "list"));
            if (canAdmin(sender)) {
                base.addAll(List.of("add", "remove", "addblack", "removeblack", "model", "cache"));
            }
            return filter(base, args[0]);
        }
        if (args.length == 2) {
            switch (args[0].toLowerCase(Locale.ROOT)) {
                case "get":
                    List<String> names = new ArrayList<>();
                    for (Player p : Bukkit.getOnlinePlayers()) names.add(p.getName());
                    return filter(names, args[1]);
                case "ol":
                    // 在线玩家会被 ol 拒绝，不再作为补全候选
                    return List.of();
                case "model":
                    return filter(List.of("white", "black", "off"), args[1]);
                case "removeblack", "delblack", "删黑":
                    return filter(new ArrayList<>(blackList), args[1]);
                default:
                    return List.of();
            }
        }
        return List.of();
    }

    private static List<String> filter(List<String> options, String prefix) {
        String p = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String o : options) if (o.toLowerCase(Locale.ROOT).startsWith(p)) out.add(o);
        return out;
    }

    // ==================== URL 校验 ====================

    /**
     * 规范化用户粘贴的地址：
     * <ul>
     *   <li>没写 scheme（如 {@code img.example.com/a.png}）→ 补 {@code https://}；</li>
     *   <li>写的是 {@code http://}，而白/黑名单里同一域名配的是 {@code https://} → 自动补 s。
     *       因为要和源站交换 SSL（只要求有 SSL，不校验证书是否为 CA 签发）。</li>
     * </ul>
     */
    private String normalizeUrl(String raw) {
        if (raw == null) return "";
        String u = raw.trim();
        if (u.isEmpty()) return u;
        if (!u.matches("(?i)^[a-z][a-z0-9+.-]*://.*")) u = "https://" + u;
        if (u.regionMatches(true, 0, "http://", 0, 7) && hasHttpsEntry(hostOf(u))) {
            return "https://" + u.substring(7);
        }
        return u;
    }

    /** 白/黑名单里是否有同域名的 https 条目（有就说明该域名支持 SSL） */
    private boolean hasHttpsEntry(String host) {
        for (List<String> l : List.of(whiteList, blackList)) {
            for (String e : l) {
                if (e.regionMatches(true, 0, "https://", 0, 8) && hostMatch(host, hostOf(e))) return true;
            }
        }
        // web 后台地址配的是 https 时，同域名也强制 SSL
        String wb = webBase();
        return wb != null && wb.regionMatches(true, 0, "https://", 0, 8) && sameHost(host, webHost());
    }

    /** 插件设置.txt 里的 web通信-地址；未初始化/为空返回 null */
    private String webBase() {
        if (plugin.webManager == null) return null;
        String b = plugin.webManager.getWebBaseUrl();
        return (b == null || b.isBlank()) ? null : b.trim();
    }

    private String webHost() {
        String b = webBase();
        return b == null ? null : hostOf(b);
    }

    /** 地址校验结果：allowed=可用；reason 说明命中了哪条白/黑名单 */
    private record UrlCheck(boolean allowed, String reason) {}

    private UrlCheck checkUrl(String url) {
        UrlMode m = mode;
        if (url == null || url.isBlank()) return new UrlCheck(false, "地址为空");
        URI u;
        try { u = URI.create(url); } catch (Exception e) { return new UrlCheck(false, "地址格式不正确"); }
        if (u.getScheme() == null || u.getHost() == null) return new UrlCheck(false, "不是合法的 http/https 地址");
        if (!u.getScheme().equalsIgnoreCase("http") && !u.getScheme().equalsIgnoreCase("https")) {
            return new UrlCheck(false, "只支持 http/https 地址");
        }
        // web 后台地址永远放行：白名单为空、甚至被写进黑名单也一样
        String wh = webHost();
        if (wh != null && sameHost(u.getHost(), wh)) {
            return new UrlCheck(true, "web通信地址(" + wh + ")，始终允许");
        }
        if (m == UrlMode.OFF) return new UrlCheck(true, "未开启校验，允许全部地址");
        String hit = firstMatch(url, m == UrlMode.BLACK ? blackList : whiteList);
        if (m == UrlMode.BLACK) {
            return hit != null ? new UrlCheck(false, "命中黑名单: " + hit) : new UrlCheck(true, "未命中黑名单");
        }
        return hit != null ? new UrlCheck(true, "命中白名单: " + hit)
                : new UrlCheck(false, "域名 " + u.getHost() + " 不在白名单内");
    }

    /** 返回第一个命中的名单条目，没命中返回 null */
    private static String firstMatch(String url, List<String> entries) {
        URI u;
        try { u = URI.create(url); } catch (Exception e) { return null; }
        if (u.getScheme() == null || u.getHost() == null) return null;
        for (String raw : entries) {
            String e = clean(raw);
            if (e.isEmpty()) continue;
            if (e.startsWith("http://") || e.startsWith("https://")) {
                URI eu;
                try { eu = URI.create(e); } catch (Exception ex) { continue; }
                if (eu.getScheme() == null || eu.getHost() == null) continue;
                if (!u.getScheme().equalsIgnoreCase(eu.getScheme())) continue;
                if (!hostMatch(u.getHost(), eu.getHost())) continue;
                String ep = eu.getPath() == null ? "" : eu.getPath();
                String p = u.getPath() == null ? "" : u.getPath();
                if (ep.isEmpty() || ep.equals("/") || p.startsWith(ep)) return e;
            } else if (hostMatch(u.getHost(), e)) {
                return e;
            }
        }
        return null;
    }

    /**
     * 域名通配匹配：
     * <ul>
     *   <li>{@code *} → 全部域名；</li>
     *   <li>{@code *.example.com} → example.com 及其所有子域名；</li>
     *   <li>其它 → 与 {@link #sameHost} 一致（精确域名或子域名）。</li>
     * </ul>
     */
    private static boolean hostMatch(String host, String pattern) {
        if (host == null || pattern == null) return false;
        String p = pattern.trim();
        if (p.equals("*")) return true;
        if (p.startsWith("*.")) return sameHost(host, p.substring(2));
        return sameHost(host, p);
    }

    private static boolean sameHost(String h, String e) {
        if (h == null || e == null) return false;
        h = h.toLowerCase(Locale.ROOT);
        e = e.toLowerCase(Locale.ROOT);
        return h.equals(e) || h.endsWith("." + e);
    }

    private String modeName() {
        return switch (mode) {
            case WHITE -> "白名单";
            case BLACK -> "黑名单";
            default -> "自由(允许全部)";
        };
    }

    private static String listText(List<String> l) {
        return l.isEmpty() ? "空" : String.join(", ", l);
    }

    // ==================== 配置写回 ====================

    /** 把若干配置行写回 skin.md（只改配置区内对应行，其余原样保留） */
    private synchronized boolean writeConfigRows(Map<String, String> rows) {
        File f = resolveFile();
        if (f == null) return false;
        try {
            List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
            boolean inRegion = false;
            int lastTableRow = -1;
            for (Map.Entry<String, String> en : rows.entrySet()) {
                String key = en.getKey();
                String val = en.getValue() == null ? "" : en.getValue().replace("|", "\\|");
                boolean done = false;
                inRegion = false;
                for (int i = 0; i < lines.size(); i++) {
                    String t = lines.get(i).trim();
                    if (t.contains("配置区域开始")) { inRegion = true; continue; }
                    if (t.contains("配置区域结束")) break;
                    if (!inRegion || !t.startsWith("|")) continue;
                    lastTableRow = i;
                    List<String> cells = splitRow(t);
                    if (cells.isEmpty() || !clean(cells.get(0)).equals(key)) continue;
                    StringBuilder sb = new StringBuilder("| ").append(key).append(" | ").append(val).append(" |");
                    for (int c = 2; c < cells.size(); c++) sb.append(' ').append(cells.get(c).trim()).append(" |");
                    lines.set(i, sb.toString());
                    done = true;
                    break;
                }
                if (!done && lastTableRow >= 0) {
                    lines.add(lastTableRow + 1, "| " + key + " | " + val + " | |");
                }
            }
            Files.write(f.toPath(), lines, StandardCharsets.UTF_8);
            lastModified = Long.MIN_VALUE; // 强制重新解析
            loadIfChanged();
            return true;
        } catch (Exception e) {
            plugin.getLogger().warning("[皮肤] 写回 " + REL_PATH + " 失败: " + e.getMessage());
            return false;
        }
    }

    // ==================== 小工具 ====================

    /** 拆 Markdown 表格行：去掉首尾竖线后按未转义的 | 切分 */
    private static List<String> splitRow(String line) {
        String s = line.trim();
        if (s.startsWith("|")) s = s.substring(1);
        if (s.endsWith("|")) s = s.substring(0, s.length() - 1);
        List<String> cells = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '|' && (i == 0 || s.charAt(i - 1) != '\\')) {
                cells.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        cells.add(cur.toString());
        return cells;
    }

    /** 去反引号/空白 */
    private static String clean(String s) {
        if (s == null) return "";
        return s.trim().replaceAll("^`+|`+$", "").trim();
    }

    private static List<String> splitBr(String v) {
        List<String> out = new ArrayList<>();
        if (v == null) return out;
        for (String s : v.split("(?i)<br\\s*/?>")) {
            String t = clean(s);
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private static String trimSlash(String s) {
        if (s == null) return "";
        String t = s.trim();
        while (t.endsWith("/")) t = t.substring(0, t.length() - 1);
        return t;
    }

    private static String hostOf(String url) {
        try {
            URI u = URI.create(url.contains("://") ? url : "https://" + url);
            return u.getHost() == null ? url : u.getHost();
        } catch (Exception e) {
            return url;
        }
    }

    private static String optString(JsonObject o, String key) {
        if (o == null) return null;
        JsonElement el = o.get(key);
        return (el == null || el.isJsonNull()) ? null : el.getAsString();
    }

    /** 取嵌套对象，缺失/类型不对都返回 null（调用链可以一路 obj(obj(...)) 不怕 NPE） */
    private static JsonObject obj(JsonObject o, String key) {
        if (o == null) return null;
        JsonElement el = o.get(key);
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : null;
    }

    /** 读 PNG 的 IHDR 宽高；不是 PNG 返回 null */
    private static int[] pngSize(byte[] b) {
        if (b == null || b.length < 24) return null;
        if ((b[0] & 0xFF) != 0x89 || b[1] != 'P' || b[2] != 'N' || b[3] != 'G') return null;
        int w = ((b[16] & 0xFF) << 24) | ((b[17] & 0xFF) << 16) | ((b[18] & 0xFF) << 8) | (b[19] & 0xFF);
        int h = ((b[20] & 0xFF) << 24) | ((b[21] & 0xFF) << 16) | ((b[22] & 0xFF) << 8) | (b[23] & 0xFF);
        return new int[]{w, h};
    }

    /** 异常链最里层的消息（异步请求常被 CompletionException 包一层） */
    private static String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur != null && cur.getCause() != null && cur.getCause() != cur) cur = cur.getCause();
        String msg = cur == null ? null : cur.getMessage();
        return (msg == null || msg.isBlank()) ? String.valueOf(t) : msg;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String key(String name) {
        return name == null ? "" : name.toLowerCase(Locale.ROOT);
    }

    /** 插件关闭时释放 HttpClient（Java 21+ 可关闭） */
    public void close() {
        try { http.close(); } catch (Exception ignored) { }
        try { imageHttp.close(); } catch (Exception ignored) { }
        cache.clear();
        misses.clear();
        inFlight.clear();
        applied.clear();
    }
}

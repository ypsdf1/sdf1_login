package Sdf1_login;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 125 续15l-6 通配封禁监听器：
 *
 * 监听原版 /ban、/ban-ip 命令（控制台 + 玩家），对形如 “steve_*” 的带通配符目标：
 * 1. 不向 MC 传通配符本身（原版 /ban 会把 “steve_*” 当成非法玩家名直接报 Unknown player）；
 * 2. 把该通配封禁完整记录到 ban/通配封禁.json（字段：time、user、msg、starttime、endtime、source）；
 * 3. 玩家进入时先检查是否匹配该文件，匹配则直接退回（不弹屏、不进游戏）；
 * 4. 封禁到期（endtime>0 且已过期）后自动从 json 移除条目；endtime=0 永久封禁不移除。
 *
 * 与 用户协议/deny.json 完全解耦：本管理器只管封号，不管用户协议。
 * 普通 “ban user msg”（user 不含 *）直接交还原版执行，不写 json、不额外处理。
 * 用户明令“不注册顶替”：不创建/校验玩家注册状态，纯封禁记录。
 *
 * 字段中文过滤：除 msg 字段外，user/time/starttime/endtime/source 等含中文的条目被忽略（不参与匹配）。
 */
public class WildcardBanManager {

    private static final String WILDCARD_BAN_FILE = "ban/通配封禁.json";
    private static final long TEN_YEARS_MS = 10L * 365L * 24 * 3600 * 1000;

    private final JavaPlugin plugin;
    private final File jsonFile;
    private final Gson gson = new Gson();
    private final Set<String> cachedPatterns = new HashSet<>();
    private final Set<String> cachedExactNames = new HashSet<>();
    private String cachedFingerprint = "";
    private boolean loadedOnce = false;

    public WildcardBanManager(JavaPlugin plugin) {
        this.plugin = plugin;
        this.jsonFile = new File(plugin.getDataFolder(), WILDCARD_BAN_FILE);
        ensureJsonExists();
    }

    /** 供 Main.guardVanillaBan 调用：返回 true 表示已处理（调用方取消事件）。 */
    public boolean guardWildcardBan(org.bukkit.command.CommandSender sender, String rawCommand) {
        if (rawCommand == null) return false;
        String lower = rawCommand.toLowerCase(Locale.ROOT);
        if (lower.startsWith("minecraft:")) {
            rawCommand = rawCommand.substring(10);
            lower = lower.substring(10);
        }
        String[] parts = rawCommand.trim().split("\\s+");
        if (parts.length < 2) return false;

        boolean isNameBan = "ban".equals(lower) || lower.startsWith("ban ");
        boolean isIpBan = "ban-ip".equals(lower) || lower.startsWith("ban-ip ")
                || "banip".equals(lower) || lower.startsWith("banip ");
        if (!isNameBan && !isIpBan) return false;

        String target = parts[1];
        // 普通 ban user msg（不含 *）→ 交还原版，本管理器不写 json、不拦截
        if (!target.contains("*")) return false;

        // ---- 通配封禁：完整记录 + 不让 MC 执行 ----
        String msg = parts.length > 2 ? String.join(" ", java.util.Arrays.copyOfRange(parts, 2, parts.length)) : "";
        recordWildcardBan(target, msg, sender.getName());
        sender.sendMessage("§6§l[通配封禁] §f已记录通配封禁 §e" + target
                + "§f（" + (msg.isEmpty() ? "无理由" : msg) + "）");
        return true;
    }

    /** 玩家进入时检查是否匹配通配封禁。 */
    public boolean isWildcardBanned(Player p) {
        if (p == null) return false;
        pruneExpired();
        String name = p.getName().toLowerCase(Locale.ROOT);
        for (String pattern : cachedPatterns) {
            if (matches(name, pattern)) return true;
        }
        for (String exact : cachedExactNames) {
            if (name.equals(exact)) return true;
        }
        return false;
    }

    /** 清理 已到期 的通配封禁条目（endtime>0 且过期）。 */
    public void pruneExpired() {
        reload();
        List<JsonElement> entries = loadRaw();
        if (entries.isEmpty()) return;

        long now = System.currentTimeMillis();
        List<JsonElement> kept = new ArrayList<>();
        int removed = 0;
        for (JsonElement el : entries) {
            if (el == null || !el.isJsonObject()) { kept.add(el); continue; }
            JsonObject obj = el.getAsJsonObject();
            int endtime = 0;
            if (obj.has("endtime") && !obj.get("endtime").isJsonNull()) {
                try { endtime = obj.get("endtime").getAsInt(); } catch (Exception ignored) {}
            }
            boolean expired = endtime > 0 && endtime < 100_000_000_000L && (endtime * 1000L) <= now;
            if (expired) {
                removed++;
            } else {
                kept.add(el);
            }
        }
        if (removed > 0) {
            writeRaw(kept);
            plugin.getLogger().info("[通配封禁] 已清理 " + removed + " 条到期记录");
            cachedFingerprint = ""; // 强制下次 reload
        }
    }

    private void recordWildcardBan(String target, String msg, String source) {
        pruneExpired(); // 先清一遍到期条目，再追加
        List<JsonElement> entries = loadRaw();
        entries.add(buildEntry(target, msg, source));
        writeRaw(entries);
        cachedFingerprint = "";
        plugin.getLogger().info("[通配封禁] 新增记录 user=" + target + " msg=" + msg + " source=" + source
                + "（共 " + entries.size() + " 条）");
    }

    private JsonObject buildEntry(String target, String msg, String source) {
        JsonObject obj = new JsonObject();
        String nowStr = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy年MM月dd日 HH点mm分"));
        obj.addProperty("time", nowStr);
        obj.addProperty("user", target);
        obj.addProperty("msg", msg == null ? "" : msg);
        obj.addProperty("source", source == null ? "console" : source);
        obj.addProperty("starttime", nowStr);
        obj.addProperty("endtime", 0); // 永久封禁
        return obj;
    }

    /** 懒重载：指纹未变直接复用内存。 */
    private void reload() {
        String fp = fingerprint();
        if (loadedOnce && fp.equals(cachedFingerprint)) return;

        cachedPatterns.clear();
        cachedExactNames.clear();

        List<JsonElement> entries = loadRaw();
        for (JsonElement el : entries) {
            if (el == null || !el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();

            // 除 msg 字段外，其它字段含中文 → 整条忽略
            String user = str(obj, "user");
            String time = str(obj, "time");
            String starttime = str(obj, "starttime");
            String source = str(obj, "source");
            if (containsChinese(user) || containsChinese(time) || containsChinese(starttime)
                    || containsChinese(source)) {
                continue;
            }
            if (user.isEmpty()) continue;

            if (user.contains("*")) {
                cachedPatterns.add(user.toLowerCase(Locale.ROOT));
            } else {
                cachedExactNames.add(user.toLowerCase(Locale.ROOT));
            }
        }
        cachedFingerprint = fp;
        loadedOnce = true;
        plugin.getLogger().fine("[通配封禁] 懒重载完成：通配模式 " + cachedPatterns.size()
                + " 条，精确名单 " + cachedExactNames.size() + " 条");
    }

    private List<JsonElement> loadRaw() {
        if (!jsonFile.exists()) return new ArrayList<>();
        try {
            byte[] bytes = Files.readAllBytes(Paths.get(jsonFile.getAbsolutePath()));
            String txt = new String(bytes, StandardCharsets.UTF_8).trim();
            if (txt.isEmpty() || txt.equals("[]")) return new ArrayList<>();
            JsonElement root = JsonParser.parseString(txt);
            if (root.isJsonArray()) {
                List<JsonElement> out = new ArrayList<>();
                for (JsonElement el : root.getAsJsonArray()) out.add(el);
                return out;
            }
        } catch (Exception ex) {
            plugin.getLogger().warning("[通配封禁] 读取 " + WILDCARD_BAN_FILE + " 失败: " + ex.getMessage());
        }
        return new ArrayList<>();
    }

    private void writeRaw(List<JsonElement> entries) {
        try {
            File parent = jsonFile.getParentFile();
            if (!parent.exists()) parent.mkdirs();
            StringBuilder sb = new StringBuilder();
            sb.append("[\n");
            for (int i = 0; i < entries.size(); i++) {
                if (entries.get(i) == null) continue;
                sb.append("  ").append(gson.toJson(entries.get(i)));
                if (i < entries.size() - 1) sb.append(",");
                sb.append("\n");
            }
            sb.append("]");
            Files.write(jsonFile.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException ex) {
            plugin.getLogger().severe("[通配封禁] 写入 " + WILDCARD_BAN_FILE + " 失败: " + ex.getMessage());
        }
    }

    private String fingerprint() {
        if (!jsonFile.exists()) return "missing";
        try {
            byte[] bytes = Files.readAllBytes(Paths.get(jsonFile.getAbsolutePath()));
            return jsonFile.length() + "B/" + java.util.Arrays.hashCode(bytes);
        } catch (Exception ex) {
            return "err:" + ex.getMessage();
        }
    }

    private void ensureJsonExists() {
        File parent = jsonFile.getParentFile();
        if (!parent.exists()) parent.mkdirs();
        if (!jsonFile.exists()) {
            try {
                Files.write(jsonFile.toPath(), "[]".getBytes(StandardCharsets.UTF_8));
                plugin.getLogger().info("[通配封禁] 已创建空模板 ban/通配封禁.json");
            } catch (IOException ex) {
                plugin.getLogger().warning("[通配封禁] 创建模板失败: " + ex.getMessage());
            }
        }
    }

    private static String str(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return (el == null || el.isJsonNull()) ? "" : el.getAsString();
    }

    private static boolean containsChinese(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return true;
        }
        return false;
    }

    private static boolean matches(String name, String pattern) {
        if (name == null || pattern == null) return false;
        name = name.toLowerCase(Locale.ROOT);
        pattern = pattern.toLowerCase(Locale.ROOT);
        if (!pattern.contains("*")) return name.equals(pattern);
        String[] parts = pattern.split("\\*", -1);
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) regex.append(".*");
            regex.append(Pattern.quote(parts[i]));
        }
        return Pattern.compile(regex.toString()).matcher(name).matches();
    }
}

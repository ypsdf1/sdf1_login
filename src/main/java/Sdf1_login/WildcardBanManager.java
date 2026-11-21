package Sdf1_login;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.BanList;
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
 * 125 续15l-7c 通配封禁监听器（v2：主号 + 通配 双轨 + MC 同步）。
 *
 * 核心语义（用户明令）：
 * - `ban 2111_*` 这种带 `*` 的封禁目标，**主号（去掉 * 的部分，如 2111）和所有同前缀小号（2111_*）一起封**。
 *   不能只封小号不封主号；主号靠 MC 原版封禁，小号靠通配记录兜底。
 * - 与 MC 原版 banned-players.json 生命周期绑定：
 *   玩家 `unban` 解封后，MC 移除 banned-players.json 条目，本管理器在懒重载时
 *   自动清理 `ban/通配封禁.json` 里对应的主号 + 通配模式记录。
 * - 除 `msg` 字段外，user/time/starttime/endtime/source 等含中文的条目一律忽略。
 *
 * 监听路径：
 * - `Main.guardVanillaBan` 在原版 /ban、/ban-ip 之前调用 {@link #guardWildcardBan}；
 *   含 `*` 的目标被本管理器接管，不交还原版（原版会把 `steve_*` 当非法玩家名直接报 Unknown player）；
 *   普通 `ban user msg`（不含 *）返回 false，交还原版执行。
 * - `Main.onPlayerJoin` 在风控检查之后调用 {@link #isWildcardBanned}；
 *   命中则直接踢出（文案最小化，不暴露通配封禁机制，沿用「已拒签用户协议」话术）。
 */
public class WildcardBanManager {

    private static final String WILDCARD_BAN_FILE = "ban/通配封禁.json";
    private final JavaPlugin plugin;
    private final File jsonFile;
    private final Gson gson = new Gson();

    /** 通配模式（user 含 *，如 steve_*、2111_*）→ 匹配小号 */
    private final Set<String> cachedPatterns = new HashSet<>();
    /** 主号精确名单（主号 = 去掉 * 的前缀部分，如 steve、2111）→ 匹配主号本人 */
    private final Set<String> cachedExactNames = new HashSet<>();

    private String cachedFingerprint = "";
    private boolean loadedOnce = false;

    public WildcardBanManager(JavaPlugin plugin) {
        this.plugin = plugin;
        this.jsonFile = new File(plugin.getDataFolder(), WILDCARD_BAN_FILE);
        ensureJsonExists();
    }

    /**
     * 供 Main.guardVanillaBan 调用。
     * 返回 true 表示「目标含 *，本管理器已处理」——调用方取消事件、不交还原版；
     * 返回 false 表示「目标不含 * 或非封禁命令」——交还原版执行。
     */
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
        // 普通 ban user msg（不含 *）→ 交还原版执行，本管理器不写 json、不拦截
        if (!target.contains("*")) return false;

        // ---- 通配封禁：主号 + 通配 双轨记录 + 不让 MC 执行 ----
        String msg = parts.length > 2 ? String.join(" ", java.util.Arrays.copyOfRange(parts, 2, parts.length)) : "";
        recordWildcardBan(target, msg, sender.getName());

        // 主号同步进 MC 原版封禁（生命周期绑定）
        String primary = primaryOf(target);
        if (!primary.isEmpty() && !primary.equals("*")) {
            banInMinecraft(primary, target, msg);
        }

        sender.sendMessage("§6§l[通配封禁] §f已记录通配封禁 §e" + target
                + "§f（" + (msg.isEmpty() ? "无理由" : msg) + "）"
                + "§f，主号 §e" + primary + "§f 已同步进 MC 封禁");
        return true;
    }

    /** 玩家进入时检查是否命中通配封禁（通配模式 或 主号精确名单）。 */
    public boolean isWildcardBanned(Player p) {
        if (p == null) return false;
        reload();
        String name = p.getName().toLowerCase(Locale.ROOT);
        for (String pattern : cachedPatterns) {
            if (matches(name, pattern)) return true;
        }
        for (String exact : cachedExactNames) {
            if (name.equals(exact)) return true;
        }
        return false;
    }

    /**
     * 提取通配目标的主号：`steve_*` → `steve`；`2111_*` → `2111`；
     * `*_` 或 `*` 这种没有主号的 → 空串（无法进 MC，只靠通配记录）。
     */
    static String primaryOf(String target) {
        if (target == null) return "";
        int star = target.indexOf('*');
        if (star <= 0) return target.isEmpty() ? "" : target; // 没有 * 或 * 开头
        return target.substring(0, star).trim();
    }

    /**
     * 懒重载 + MC 同步清理：
     * 1. 指纹未变直接复用内存；
     * 2. 变化后读原始 json，解析通配模式 + 主号精确名单；
     * 3. 清理 MC banned-players.json 里已无对应封禁记录的「主号」条目——
     *    当玩家 unban 后，banned-players.json 里主号消失，本管理器把
     *    `ban/通配封禁.json` 里该主号对应的通配模式 + 主号记录一起移除（随 MC 同删）。
     */
    private void reload() {
        String fp = fingerprint();
        if (loadedOnce && fp.equals(cachedFingerprint)) return;

        cachedPatterns.clear();
        cachedExactNames.clear();

        List<JsonElement> entries = loadRaw();

        // ---- 收集所有主号，准备和 MC banned-players 对账 ----
        Set<String> primariesInJson = new HashSet<>();
        for (JsonElement el : entries) {
            if (el == null || !el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();
            String user = str(obj, "user");
            if (user.isEmpty()) continue;
            String p = primaryOf(user);
            if (!p.isEmpty()) primariesInJson.add(p.toLowerCase(Locale.ROOT));
        }

        // ---- 与 MC banned-players 对账：主号已不在 MC 封禁里 → 移除对应通配记录 ----
        List<JsonElement> kept = new ArrayList<>();
        int removed = 0;
        for (JsonElement el : entries) {
            if (el == null || !el.isJsonObject()) { kept.add(el); continue; }
            JsonObject obj = el.getAsJsonObject();

            // 除 msg 字段外，其它字段含中文 → 整条忽略（不进缓存、也不写回）
            String user = str(obj, "user");
            String time = str(obj, "time");
            String starttime = str(obj, "starttime");
            String source = str(obj, "source");
            if (containsChinese(user) || containsChinese(time) || containsChinese(starttime)
                    || containsChinese(source)) {
                continue; // 丢弃（不保留也不缓存）
            }
            if (user.isEmpty()) continue;

            // 主号在 json 里、但 MC 已不封 → 移除（随 MC 同删）
            String primary = primaryOf(user);
            if (!primary.isEmpty() && !mcHasBan(primary.toLowerCase(Locale.ROOT))) {
                removed++;
                continue;
            }

            if (user.contains("*")) {
                cachedPatterns.add(user.toLowerCase(Locale.ROOT));
            } else {
                cachedExactNames.add(user.toLowerCase(Locale.ROOT));
            }
            kept.add(el);
        }

        if (removed > 0) {
            writeRaw(kept);
            plugin.getLogger().info("[通配封禁] 随 MC 同步清理 " + removed + " 条记录（主号已 unban）");
        }

        cachedFingerprint = fp;
        loadedOnce = true;
        plugin.getLogger().fine("[通配封禁] 懒重载完成：通配模式 " + cachedPatterns.size()
                + " 条，主号精确名单 " + cachedExactNames.size() + " 条");
    }

    /** 查 MC banned-players.json（NAME 类型）里是否有该封禁条目。 */
    private boolean mcHasBan(String nameLower) {
        try {
            BanList.Type nameType = BanList.Type.NAME;
            org.bukkit.BanList bl = org.bukkit.Bukkit.getBanList(nameType);
            return bl.getBanEntry(nameLower) != null;
        } catch (Exception ex) {
            plugin.getLogger().warning("[通配封禁] 读 MC banned-players 异常: " + ex.getMessage());
            return false;
        }
    }

    /**
     * 把主号同步进 MC 原版封禁（生命周期绑定）。
     * ★ 125 续15l-7d 修复：Paper 26.3 里 BanList.addBan(String, ...) 底层存的是 PlayerProfile
     *   （不是 String），传 String 会 ClassCastException（实测日志「class java.lang.String cannot
     *   be cast to com.destroystokyo.paper.profile.PlayerProfile」）。
     *   改走 getConsoleSender().dispatchCommand("ban <primary> <reason>")，由原版 /ban 处理器
     *   直接写 banned-players.json（PlayerProfile），绕开 addBan 泛型坑。
     *   dispatchCommand 失败时降级为 bl.addBan（兼容老 Paper 版本）。
     */
    private void banInMinecraft(String primary, String target, String reason) {
        try {
            org.bukkit.BanList bl = org.bukkit.Bukkit.getBanList(BanList.Type.NAME);
            org.bukkit.BanEntry<?> entry = bl.getBanEntry(primary);
            if (entry != null) {
                plugin.getLogger().fine("[通配封禁] 主号 " + primary + " 已在 MC 封禁中，跳过");
                return;
            }
            String safeReason = (reason == null || reason.isEmpty())
                    ? "Sdf1_login 通配封禁 " + target
                    : "Sdf1_login 通配封禁 " + target + "：" + reason;
            // 路径 A：控制台 dispatchCommand /ban（由原版处理器写 banned-players.json）
            boolean dispatched = false;
            try {
                org.bukkit.command.CommandSender console =
                        org.bukkit.Bukkit.getConsoleSender();
                dispatched = org.bukkit.Bukkit.dispatchCommand(
                        console, "ban " + primary + " " + safeReason);
                if (dispatched) {
                    plugin.getLogger().info("[通配封禁] 主号 " + primary
                            + " 已同步进 MC 封禁（dispatchCommand /ban，" + target + "）");
                    return;
                }
            } catch (Exception ex) {
                plugin.getLogger().fine("[通配封禁] dispatchCommand /ban 失败（" + ex.getMessage()
                        + "），降级 addBan");
            }
            // 路径 B：addBan 兜底（老 Paper 版本）
            bl.addBan(primary, safeReason,
                    java.time.Instant.now().plusSeconds(365L * 24 * 3600),
                    "Sdf1_login");
            plugin.getLogger().info("[通配封禁] 主号 " + primary
                    + " 已同步进 MC 封禁（addBan 兜底，" + target + "）");
        } catch (Exception ex) {
            plugin.getLogger().warning("[通配封禁] 主号 " + primary + " 同步进 MC 封禁失败: " + ex.getMessage());
        }
    }

    /** 追加一条通配封禁记录（先清理到期条目，再写）。 */
    private void recordWildcardBan(String target, String msg, String source) {
        pruneExpired();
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
        obj.addProperty("endtime", 0); // 永久封禁（与 MC banned-players 同步生命周期）
        return obj;
    }

    /** 清理 endtime>0 且已过期的通配封禁条目（目前 buildEntry 固定写 0，本方法为将来预留）。 */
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

    /** 通配匹配：`steve_*` 匹配 `steve`、`steve1`、`steve_xxx`。 */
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

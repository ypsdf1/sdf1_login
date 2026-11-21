package Sdf1_login;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 125 续15l-6 用户协议拒签名单 deny.json 管理器。
 *
 * 职责（与 ban/通配封禁.json 完全解耦，各司其职）：
 * 1. 只读 用户协议/deny.json（字符串数组），检查玩家是否命中拒签名单；
 * 2. 命中则 CustomScreenManager 不弹屏，直接按 action.json 的 denyAction 踢出；
 * 3. 支持 * 通配符；deny.json 里出现中文字符的条目一律忽略（不参与匹配、不报错）；
 * 4. 不再监听 ban/通配封禁.json，也不把通配封禁写进 deny.json。
 *
 * 写入场景（仍由 CustomScreenManager 触发）：
 * - action.json 的 deny 参数是 ban 或 banip 时，把玩家名写入 用户协议/deny.json。
 * 终身封禁/10 年封禁属于封禁职责，由 ban/通配封禁.json 管，不写 deny.json。
 */
public class DenyListManager {


    private final JavaPlugin plugin;
    private final File denyJson;

    /** 手动维护的 用户协议/deny.json 里解析出的用户/通配模式（小写，纯 ASCII）。 */
    private Set<String> cachedPatterns = new HashSet<>();
    private String manualFp = "";
    private boolean loadedOnce = false;

    public DenyListManager(JavaPlugin plugin) {
        this.plugin = plugin;
        this.denyJson = new File(plugin.getDataFolder(), "用户协议/deny.json");
        ensureDenyJsonExists();
    }

    /**
     * 玩家进入时调用：懒重载 用户协议/deny.json，命中当前玩家名返回 true。
     */
    public boolean isDenied(Player p) {
        if (p == null) return false;
        reload();
        String name = p.getName().toLowerCase(Locale.ROOT);
        for (String pattern : cachedPatterns) {
            if (matches(name, pattern)) return true;
        }
        return false;
    }

    /** 供外部（如 /reg 回执锁）查询某玩家是否命中 deny 名单。 */
    public boolean isDeniedName(String playerName) {
        reload();
        String name = playerName == null ? "" : playerName.toLowerCase(Locale.ROOT);
        for (String pattern : cachedPatterns) {
            if (matches(name, pattern)) return true;
        }
        return false;
    }

    /**
     * 懒重载 用户协议/deny.json；指纹未变时跳过磁盘读。
     */
    private void reload() {
        String mfp = fingerprint(denyJson);
        boolean changed = !mfp.equals(manualFp);
        if (loadedOnce && !changed) return;

        cachedPatterns = filterPatterns(loadStringPatterns(denyJson));

        manualFp = mfp;
        loadedOnce = true;
        plugin.getLogger().info("[拒签名单] 懒重载完成：用户协议/deny.json，生效模式 "
                + cachedPatterns.size() + " 条（" + joinAll() + "）");
    }

    private String joinAll() {
        return String.join(", ", cachedPatterns);
    }

    /**
     * 过滤说明文本：deny.json 里任何含中文（CJK）或空格的条目一律忽略；
     * 纯用户名/通配模式（如 steve_*、2111_*）保留。
     */
    private Set<String> filterPatterns(java.util.Set<String> raw) {
        java.util.Set<String> clean = new java.util.HashSet<>();
        for (String p : raw) {
            if (p == null) continue;
            p = p.trim().toLowerCase(Locale.ROOT);
            if (p.isEmpty()) continue;
            if (p.contains(" ") || containsChinese(p)) {
                continue;
            }
            clean.add(p);
        }
        return clean;
    }

    /** 是否包含中文（CJK 统一表意文字范围）。 */
    private static boolean containsChinese(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return true;
        }
        return false;
    }

    /** 读 用户协议/deny.json 的字符串数组。 */
    private Set<String> loadStringPatterns(File f) {
        Set<String> out = new HashSet<>();
        try {
            byte[] bytes = Files.readAllBytes(Paths.get(f.getAbsolutePath()));
            String txt = new String(bytes, java.nio.charset.StandardCharsets.UTF_8).trim();
            if (txt.isEmpty()) return out;
            JsonElement root = JsonParser.parseString(txt);
            if (root.isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray()) {
                    if (el != null && el.isJsonPrimitive()) {
                        out.add(el.getAsString());
                    }
                }
            }
        } catch (Exception ex) {
            plugin.getLogger().warning("[拒签名单] 读取 " + f.getName() + " 失败: " + ex.getMessage());
        }
        return out;
    }

    /** 通配符匹配：支持 *（任意串），其余字符精确；不含 * 则 equals。 */
    private static boolean matches(String name, String pattern) {
        if (name == null || pattern == null) return false;
        name = name.toLowerCase(Locale.ROOT);
        pattern = pattern.toLowerCase(Locale.ROOT);
        if (!pattern.contains("*")) {
            return name.equals(pattern);
        }
        String[] parts = pattern.split("\\*", -1);
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) regex.append(".*");
            regex.append(java.util.regex.Pattern.quote(parts[i]));
        }
        return java.util.regex.Pattern.compile(regex.toString()).matcher(name).matches();
    }

    /** 文件指纹：长度 + 内容 hash，用于懒重载判变。 */
    private String fingerprint(File f) {
        if (f == null || !f.exists()) return "missing";
        try {
            byte[] bytes = Files.readAllBytes(Paths.get(f.getAbsolutePath()));
            return f.length() + "B/" + java.util.Arrays.hashCode(bytes);
        } catch (Exception ex) {
            return "err:" + ex.getMessage();
        }
    }

    /**
     * 写入 用户协议/deny.json：仅在 action.json 的 deny 参数为 ban/banip 时调用。
     * 终身/10 年封禁不写 deny.json（属于通配封禁.json 的职责）。
     */
    public void addDeny(String playerName, String reason) {
        if (playerName == null || playerName.isEmpty()) return;
        String entry = playerName.trim().toLowerCase(Locale.ROOT);
        if (entry.isEmpty()) return;

        reload();
        if (cachedPatterns.contains(entry)) {
            plugin.getLogger().info("[拒签名单] " + entry + " 已存在于 用户协议/deny.json，跳过写入");
            return;
        }

        List<String> existing = loadStringPatternsRaw(denyJson);
        existing.add(entry);
        writeDenyJson(existing, reason);
        plugin.getLogger().info("[拒签名单] 玩家 " + entry + " 已写入 用户协议/deny.json（" + reason + "）");
    }

    /** 读 用户协议/deny.json 的原始字符串数组（保留说明文本，写入时原样保留）。 */
    private List<String> loadStringPatternsRaw(File f) {
        List<String> out = new java.util.ArrayList<>();
        if (!f.exists()) return out;
        try {
            byte[] bytes = Files.readAllBytes(Paths.get(f.getAbsolutePath()));
            String txt = new String(bytes, java.nio.charset.StandardCharsets.UTF_8).trim();
            if (txt.isEmpty()) return out;
            JsonElement root = JsonParser.parseString(txt);
            if (root.isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray()) {
                    if (el != null && el.isJsonPrimitive()) {
                        out.add(el.getAsString());
                    }
                }
            }
        } catch (Exception ex) {
            plugin.getLogger().warning("[拒签名单] 读取 用户协议/deny.json 原始内容失败: " + ex.getMessage());
        }
        return out;
    }

    private void writeDenyJson(List<String> values, String reason) {
        try {
            File parent = denyJson.getParentFile();
            if (!parent.exists()) parent.mkdirs();
            StringBuilder sb = new StringBuilder();
            sb.append("[\n");
            com.google.gson.Gson gson = new com.google.gson.Gson();
            for (int i = 0; i < values.size(); i++) {
                sb.append("  ").append(gson.toJson(values.get(i)));
                if (i < values.size() - 1) sb.append(",");
                sb.append("\n");
            }
            sb.append("]");
            Files.write(denyJson.toPath(), sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException ex) {
            plugin.getLogger().severe("[拒签名单] 写入 用户协议/deny.json 失败: " + ex.getMessage());
        }
    }

    private void ensureDenyJsonExists() {
        File parent = denyJson.getParentFile();
        if (!parent.exists()) parent.mkdirs();
        if (!denyJson.exists()) {
            try {
                Files.write(denyJson.toPath(),
                        "[\n  \"说明：本文件只列用户协议拒签名单（纯用户名或 * 通配模式，全小写）；含中文的条目会被忽略。\"\n]".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                plugin.getLogger().info("[拒签名单] 已创建空的 用户协议/deny.json");
            } catch (IOException ex) {
                plugin.getLogger().warning("[拒签名单] 创建 用户协议/deny.json 失败: " + ex.getMessage());
            }
        }
    }
}

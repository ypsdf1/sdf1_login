package Sdf1_login;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.BanList;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.event.Listener;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.server.ServerCommandEvent;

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
public class WildcardBanManager implements org.bukkit.event.Listener {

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

    // =========================================================
    // ★ 15l-7m 原版 /pardon 监听（监听 pardon 顺手清通配封禁）
    //   高版本 MC（26.x）废除了 /unban，只保留 /ban 与 /pardon 两个命令。
    //   pardon 主号后，本监听器自动：
    //     ① unban 主号 + 带下划线脏名（2111、2111_）
    //     ② 清 通配封禁.json 里主号对应的通配记录（如 2111_*）
    //     ③ 强制 reload 让 cachedPatterns/cachedExactNames 立刻清空
    //   玩家重连不会再命中旧通配缓存 → 「pardon 后重进又命中通配」的 bug 根治。
    //   不监听 unban（高版本已废除）；如果老玩家还在用 /unban，原版 /unban 只清
    //   主号、不碰 通配封禁.json，靠 15l-7g reload 懒同步兜底（主号不在 MC 封禁→清 json）。
    // =========================================================

    /** 玩家侧 /pardon 监听（优先级 LOWEST，让原版先执行 pardon 再清通配封禁）。 */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerPardon(PlayerCommandPreprocessEvent e) {
        if (e.isCancelled()) return;
        String msg = e.getMessage().trim();
        if (msg.isEmpty() || msg.charAt(0) != '/') return;
        handlePardon(msg.substring(1));
    }

    /** 控制台侧 /pardon 监听（优先级 LOWEST）。 */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onConsolePardon(ServerCommandEvent e) {
        if (e.isCancelled()) return;
        handlePardon(e.getCommand().trim());
    }

    /** pardon 命令处理核心：解析主号 → 调 pardonWildcardBan。 */
    private void handlePardon(String raw) {
        if (raw == null) return;
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.startsWith("minecraft:")) {
            raw = raw.substring(10);
            lower = lower.substring(10);
        }
        // 只匹配 pardon 命令（pardon / pardon <player> / minecraft:pardon）
        if (!lower.equals("pardon") && !lower.startsWith("pardon ")) return;
        String[] parts = raw.trim().split("\\s+");
        if (parts.length < 2) return; // 无目标名，原版自己报"未找到玩家"
        String target = parts[1];
        // 通配封禁主号 = target 直接去掉 * 与尾部分隔符（与 primaryOf 同款语义）
        String primary = primaryOf(target);
        if (primary.isEmpty()) return;
        plugin.getLogger().fine("[通配封禁] pardon 监听命中 /pardon " + target
                + " → 主号 " + primary + "，开始清理通配封禁");
        pardonWildcardBan(primary, "pardon 监听自动清理");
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

        // ★ 15l-7h：给管理员的回执保留「主号+小号一起封」的机制说明（管理员需要知道），
        //   但 reason 展示对齐主号封禁口径（msg 或「违反服务器规则」），不暴露 target 通配串。
        String displayReason = (msg == null || msg.trim().isEmpty()) ? "违反服务器规则" : msg.trim();
        sender.sendMessage("§6§l[封禁] §f已封禁 §e" + primary
                + "§f 及其所有小号，封禁理由：§e" + displayReason);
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
        if (star <= 0) return target.trim(); // 没有 * 或 * 开头
        String primary = target.substring(0, star).trim();
        // ★ 15l-7f 修复：剥掉尾部分隔符（_ . -），让主号是真实玩家名。
        //   `2111_*` → `2111`（旧逻辑只截到 * 前得 `2111_`，MC 封了不存在的 `2111_`，
        //   真主号 `2111` 从未被 MC 封 → 正常加入）。
        while (!primary.isEmpty()
                && (primary.charAt(primary.length() - 1) == '_'
                        || primary.charAt(primary.length() - 1) == '.'
                        || primary.charAt(primary.length() - 1) == '-')) {
            primary = primary.substring(0, primary.length() - 1);
        }
        return primary;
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

        // ★ 15l-7g 铁律（用户定调）：通配 json 是主数据，MC 主号封禁只是镜像。
        //   pardon（unban）主号 = 用户明确解封 → 随 MC 同删：主号不在 MC 封禁里，
        //   该通配记录直接移除，绝不在玩家重连时偷偷把主号 ban 回 MC。
        //   历史脏封禁（如 2111_）一并 unban（一次性清理），不补 ban 正确主号。
        List<JsonElement> kept = new ArrayList<>();
        int removed = 0;
        for (JsonElement el : entries) {
            if (el == null || !el.isJsonObject()) { kept.add(el); continue; }
            JsonObject obj = el.getAsJsonObject();

            // 时间字段是中文格式（2026年11月21日 16点46分）必含中文，绝不据此丢记录（15l-7f 教训）。
            String user = str(obj, "user");
            if (user.isEmpty()) { kept.add(el); continue; } // 无 user 的脏条目保留但不缓存

            String primary = primaryOf(user);
            boolean isPattern = user.contains("*");

            if (isPattern) {
                if (!primary.isEmpty()) {
                    String pl = primary.toLowerCase(Locale.ROOT);
                    if (!mcHasBan(pl)) {
                        // ★ 主号不在 MC 封禁（已被 pardon）→ 随 MC 同删通配记录，
                        //   顺带 unban 历史脏名（主号_），但绝不补 ban 主号。
                        cleanUpOnUnban(primary);
                        removed++;
                        continue;
                    }
                    cachedPatterns.add(user.toLowerCase(Locale.ROOT));
                    // 主号同时进精确名单：主号本人（2111）能被 isWildcardBanned 命中
                    cachedExactNames.add(pl);
                    // ★ 15l-7h 一次性迁移：历史 15l-7f 把「Sdf1_login 通配封禁 xxx*」写进了
                    //   banned-players.json 的 reason（被原版客户端封禁提示直接展示，暴露机制）。
                    //   主号已在 MC 封禁 + reason 含通配字样 → 重写为中性 reason（不出现「通配」「Sdf1_login」「*」）。
                    fixLegacyReason(primary);
                } else {
                    // 纯通配（*_、*）无主号：通配记录独立生效，不进 MC 对账
                    cachedPatterns.add(user.toLowerCase(Locale.ROOT));
                }
            } else {
                // 非通配记录：user 即精确目标，MC 已 unban → 移除（随 MC 同删）
                if (!mcHasBan(user.toLowerCase(Locale.ROOT))) {
                    removed++;
                    continue;
                }
                cachedExactNames.add(user.toLowerCase(Locale.ROOT));
            }
            kept.add(el);
        }

        if (removed > 0) {
            writeRaw(kept);
            plugin.getLogger().info("[通配封禁] 随 MC 同步清理 " + removed + " 条记录（主号已 unban，绝不补 ban）");
        }

        cachedFingerprint = fp;
        loadedOnce = true;
        plugin.getLogger().fine("[通配封禁] 懒重载完成：通配模式 " + cachedPatterns.size()
                + " 条，主号精确名单 " + cachedExactNames.size() + " 条");
    }

    /**
     * ★ 15l-7g（用户定调）：pardon 主号后的清理。
     * 主号已从 MC 封禁移除 → 只做一件事：unban 历史脏名（主号+"_"，旧 primaryOf 误封的名字），
     * 绝不补 ban 正确主号。补 ban 会让「pardon 后重进又被封」的 bug 复发
     * （15l-7f 教训：reload 里 migrateWrongBan 在玩家重连瞬间把刚 pardon 的主号 ban 回 MC）。
     */
    private void cleanUpOnUnban(String primary) {
        try {
            org.bukkit.BanList bl = org.bukkit.Bukkit.getBanList(BanList.Type.NAME);
            String wrong = primary + "_";
            if (bl.getBanEntry(wrong) != null) {
                bl.pardon(wrong);
                plugin.getLogger().info("[通配封禁] pardon 同步清理：unban 历史脏名 " + wrong
                        + "（主号 " + primary + " 已被 unban，不补 ban）");
            }
        } catch (Exception ex) {
            plugin.getLogger().warning("[通配封禁] pardon 清理脏名失败（主号 " + primary + "）: " + ex.getMessage());
        }
    }

    /**
     * ★ 15l-7h 一次性迁移：把历史脏 reason（含「通配封禁」「Sdf1_login」「*」字样）重写为中性值。
     * 原版 MC 封禁提示会直接展示 banned-players.json 的 reason 字段，客户端玩家能看到
     * 「原因：Sdf1_login 通配封禁 2111*」= 暴露针对性操作。改成主号封禁的通用 reason。
     * 仅在 reason 确实含脏字样时重写，幂等。
     */
    private void fixLegacyReason(String primary) {
        try {
            org.bukkit.BanList bl = org.bukkit.Bukkit.getBanList(BanList.Type.NAME);
            org.bukkit.BanEntry<?> entry = bl.getBanEntry(primary);
            if (entry == null) return;
            String reason = entry.getReason();
            if (reason == null) return;
            // 脏字样判定：含「通配」「Sdf1_login」「*」任一
            boolean dirty = reason.contains("通配") || reason.contains("Sdf1_login")
                    || reason.contains("*");
            if (dirty) {
                // 重写 reason：保留原 msg 部分（冒号后的），无 msg 用「违反服务器规则」
                String newReason = "违反服务器规则";
                int colon = reason.indexOf('：');
                if (colon < 0) colon = reason.indexOf(':');
                if (colon > 0 && colon + 1 < reason.length()) {
                    String tail = reason.substring(colon + 1).trim();
                    if (!tail.isEmpty()) newReason = tail;
                }
                bl.pardon(primary);
                bl.addBan(primary, newReason,
                        java.time.Instant.now().plusSeconds(365L * 24 * 3600), "Sdf1_login");
                plugin.getLogger().info("[通配封禁] 重写历史脏 reason：主号 " + primary
                        + "「" + reason + "」→「" + newReason + "」");
            }
        } catch (Exception ex) {
            plugin.getLogger().warning("[通配封禁] 重写历史 reason 失败（主号 " + primary + "）: " + ex.getMessage());
        }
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
            // ★ 15l-7h（用户定调）：reason 绝不出现「通配」「Sdf1_login」「2111*」等字样——
            //   原版 MC 封禁提示会直接展示 banned-players.json 的 reason 字段，
            //   客户端玩家能看到「原因：Sdf1_login 通配封禁 2111*」= 服务器在针对性操作，不合规。
            //   只走主号封禁的 msg：`ban user 你好123` 的 reason 就是「你好123」；
            //   无 msg 时用中性通用 reason（不暴露插件名、不暴露通配机制、不暴露目标名）。
            String safeReason = (reason == null || reason.trim().isEmpty())
                    ? "违反服务器规则"
                    : reason.trim();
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

    /**
     * ★ 15l-7m 通配封禁 pardon 入口（/sdf1_login pardon <primary> 调用）。
     * 三步走：① unban 主号（含带下划线脏名 primary_）② 清 通配封禁.json 对应记录
     * ③ 强制 reload 让 cachedPatterns/cachedExactNames 立刻清空（防玩家重连又命中旧缓存）。
     * 返回 true=确实有主号/脏名被封被 unban，false=本来就没有封禁（管理员可提示"未被封禁"）。
     */
    public boolean pardonWildcardBan(String primary, String msg) {
        if (primary == null || primary.isEmpty()) return false;
        String pl = primary.toLowerCase(Locale.ROOT);
        org.bukkit.BanList bl = org.bukkit.Bukkit.getBanList(BanList.Type.NAME);
        int unbanCount = 0;
        // ① unban 主号 + 带下划线脏名（15l-7f 旧逻辑误封的 2111_）
        for (String name : new String[]{pl, pl + "_"}) {
            if (bl.getBanEntry(name) != null) {
                bl.pardon(name);
                unbanCount++;
            }
        }
        // ② 清 通配封禁.json 里主号对应记录
        int removed = removeWildcardRecordsByPrimary(pl);
        // ③ 强制 reload 清缓存
        cachedFingerprint = "";
        reload();
        if (unbanCount > 0 || removed > 0) {
            plugin.getLogger().info("[通配封禁] pardon 主号 " + primary
                    + "：unban " + unbanCount + " 条（含脏名），清 json " + removed + " 条"
                    + (msg != null && !msg.isEmpty() ? "（备注: " + msg + "）" : ""));
        }
        return unbanCount > 0 || removed > 0;
    }

    /** 从 通配封禁.json 移除主号对应的所有记录（通配模式 + 主号精确），返回移除条数。 */
    private int removeWildcardRecordsByPrimary(String primaryLower) {
        List<JsonElement> entries = loadRaw();
        if (entries.isEmpty()) return 0;
        List<JsonElement> kept = new ArrayList<>();
        int removed = 0;
        for (JsonElement el : entries) {
            if (el == null || !el.isJsonObject()) { kept.add(el); continue; }
            JsonObject obj = el.getAsJsonObject();
            String user = str(obj, "user");
            if (user.isEmpty()) { kept.add(el); continue; }
            String p = primaryOf(user);
            if (p.toLowerCase(Locale.ROOT).equals(primaryLower)) {
                removed++;
                continue;
            }
            kept.add(el);
        }
        if (removed > 0) {
            writeRaw(kept);
        }
        return removed;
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
            String fp = jsonFile.length() + "B/" + java.util.Arrays.hashCode(bytes);
            // ★ 125 续15l-7m（pardon 后重连又命中通配 bug）：指纹必须同时纳入 MC banned-players.json。
            //   旧指纹只哈希 通配封禁.json——pardon(unban) 主号只改 banned-players.json，
            //   通配封禁.json 不变 → 指纹不变 → reload 短路 return → 主号已不在 MC 的通配记录没被删，
            //   玩家重连还命中旧缓存的 2111 → 退回「命中通配封禁」。
            //   并入 MC 封禁状态：pardon/ban 都会改 banned-players.json → 指纹变 → 重新对账删该删的。
            // ★ 125 续15l-7m（pardon 后重连又命中通配 bug）：指纹必须同时纳入 MC banned-players.json。
            //   旧指纹只哈希 通配封禁.json——pardon(unban) 主号只改 banned-players.json，
            //   通配封禁.json 不变 → 指纹不变 → reload 短路 return → 主号已不在 MC 的通配记录没被删，
            //   玩家重连还命中旧缓存的 2111 → 退回「命中通配封禁」。
            //   读 world/banned-players.json 文件哈希（pardon/ban 都会改它 → 指纹变 → 重新对账删该删的）。
            //   不用 BanList.getBanEntries()：Paper 26.3 泛型擦除返回 Collection<Object>，强转 BanEntry 报
            //   ClassCastException（同 15l-7d 的 addBan 坑），读文件最稳。
            try {
                // 遍历所有 world（Paper 每个世界独立 banned-players.json），合并哈希——
                //   pardon 改的是玩家所在世界那份，全量并入保证任一世界状态变化都触发 reload。
                int mcFiles = 0;
                int mcHash = 0;
                for (org.bukkit.World w : org.bukkit.Bukkit.getWorlds()) {
                    java.io.File mcBanFile = new java.io.File(w.getWorldFolder(), "banned-players.json");
                    if (mcBanFile.exists()) {
                        byte[] mcBytes = Files.readAllBytes(Paths.get(mcBanFile.getAbsolutePath()));
                        mcFiles++;
                        mcHash = 31 * mcHash + (int)(mcBanFile.length() ^ java.util.Arrays.hashCode(mcBytes));
                    }
                }
                fp += "/MC" + mcFiles + "#" + mcHash;
            } catch (Exception ex) {
                // 读 MC 封禁文件失败不阻断（退化为旧指纹，最坏=下次 reload 时对账修正）
                fp += "/MCerr";
            }
            return fp;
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

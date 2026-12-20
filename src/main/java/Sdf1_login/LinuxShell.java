package Sdf1_login;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Linux 风格 Shell（面板服无 shell 时的临时替代品）
 *
 * 安全模型（铁律）：
 *   1. 所有路径操作锁定在服务器 /plugins 目录内（canonical containment），
 *      cd 绝逃不出 /plugins，绝不触碰服务器根目录
 *   2. rm -rf /* → 无条件直接拒
 *   3. rm 任何 .jar → 拒（毁服操作）。按"展开后的真实文件"判定，不只查字面量：
 *      rm xxx.jar / rm -f *.jar / rm *.jar / rm -rf *（当前目录含 jar）/ rm -rf **\/* 全部拒绝；
 *      通配符展开结果含 .jar 或含 .jar/白名单配置的目录 → 整条目标一个都不删
 *   4. rm /plugins 本身 → 拒；glob 展开项逐个 canonical containment 校验（防符号链接逃逸）
 *   5. curl → 正常发 http/https 请求返回响应；拒绝写入服务器文件（-o/-O/-T/--data-binary）；wget 拒（远程文件下载）
 *   6. kill 及相关 → 拒（不允许杀进程，避免误伤服务器）
 *   7. 复合指令：&&（Linux）与 ;（PowerShell 习惯）都支持，双引号/单引号内不拆
 *   8. bash/user.json（白名单配置）→ 拒绝一切读取
 *   9. 重定向 > / >> 写入 .jar → 拒（截断即毁服）
 *
 * 权限：控制台永远可用；玩家须在 dataFolder/bash/user.json 白名单内。
 *   模板未填（默认）→ 锁死玩家，仅控制台可用。
 *
 * 会话：每个 sender（玩家或控制台）独立 cwd，初始 /plugins。
 */
public class LinuxShell implements Listener {

    /** rm -i / -y 的确认等待时长：3 秒（60 ticks） */
    private static final long RM_CONFIRM_TICKS = 60L;
    private static final long RM_CONFIRM_TIMEOUT_MS = 3000L;

    /** 每个会话（玩家名 / console）最多一条待确认的 rm */
    private final Map<String, PendingRm> pendingRm = new ConcurrentHashMap<>();

    /** 挂起等候确认的 rm：cwd/目标/选项在发起时就固定，确认后按原样执行 */
    private static final class PendingRm {
        final File cwd;
        final List<String> targets;
        final boolean hasR, hasF;
        final long deadline;
        BukkitTask timer;

        PendingRm(File cwd, List<String> targets, boolean hasR, boolean hasF) {
            this.cwd = cwd;
            this.targets = targets;
            this.hasR = hasR;
            this.hasF = hasF;
            this.deadline = System.currentTimeMillis() + RM_CONFIRM_TIMEOUT_MS;
        }
    }

    /** 可作为原生 bash 命令分发的指令名 */
    public static final Set<String> SHELL_COMMANDS;
    static {
        Set<String> s = new HashSet<>(Arrays.asList(
                "ls", "pwd", "cd", "mkdir", "rmdir", "touch", "rm", "mv", "cp",
                "cat", "tail", "echo", "nslookup", "ping", "grep",
                "sha256", "sha512", "md5", "sha1",
                "curl", "wget", "kill", "pkill", "killall"));
        SHELL_COMMANDS = Collections.unmodifiableSet(s);
    }

    private final Main plugin;
    /** shell 的根：服务器 plugins 目录。所有操作锁死在此子树内 */
    private final File pluginsRoot;
    /** 服务器根目录（仅用于解析绝对路径，随后 containment 校验拦截） */
    private final File serverRoot;
    /** 白名单配置：dataFolder/bash/user.json 的副本（拒绝一切读取） */
    private final File userJsonFile;
    /** 黑名单配置：dataFolder/bash/blackfile.json（受保护文件/路径，只读） */
    private final File blackfileJson;
    private final Set<String> whitelist = new HashSet<>();
    /** 受保护文件（canonical 绝对路径）：禁删、禁重定向写入 */
    private final Set<String> protectedFiles = new HashSet<>();
    /** 受保护路径（canonical 绝对路径）：只读，仅允许逐个删除文件 */
    private final Set<String> protectedPaths = new HashSet<>();
    private long blackfileMtime = -1;
    private final Map<String, File> cwdSessions = new ConcurrentHashMap<>();
    /** 上个目录（cd - 用，原生 bash OLDPWD 行为） */
    private final Map<String, File> prevDirSessions = new ConcurrentHashMap<>();

    public LinuxShell(Main plugin) {
        this.plugin = plugin;
        this.pluginsRoot = plugin.getDataFolder().getParentFile();
        this.serverRoot = pluginsRoot.getParentFile();
        this.userJsonFile = new File(new File(plugin.getDataFolder(), "bash"), "user.json");
        this.blackfileJson = new File(new File(plugin.getDataFolder(), "bash"), "blackfile.json");
        loadUserJson();
        loadBlackfile(true);
    }

    // ==================== 白名单 ====================

    /** 热重载 user.json（每次 bash 指令前调用）；仅在白名单变化时打日志，避免刷屏 */
    private void hotReloadUserJson() {
        int before = whitelist.size();
        loadUserJsonQuiet();
        if (whitelist.size() != before) {
            plugin.getLogger().info("[Bash] 白名单热重载: " + before + " → " + whitelist.size() + " 人");
        }
    }

    /** 静默加载（不刷日志） */
    /** 判定行是否含中文（含 CJK 字符 → 模板说明行，跳过） */
    private static boolean containsChinese(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return true;  // CJK 统一汉字
            if (c >= 0x3400 && c <= 0x4DBF) return true;  // CJK 扩展A
            if (c >= 0xF900 && c <= 0xFAFF) return true;  // CJK 兼容
            if (c >= 0x3000 && c <= 0x303F) return true;  // CJK 标点
            if (c >= 0xFF00 && c <= 0xFFEF) return true;  // 全角字符
        }
        return false;
    }

    private void loadUserJsonQuiet() {
        whitelist.clear();
        if (!userJsonFile.exists()) return;
        try {
            String content = new String(Files.readAllBytes(userJsonFile.toPath()));
            for (String line : content.split("\\r?\\n")) {
                String name = line.trim();
                if (name.isEmpty() || name.startsWith("//")) continue;
                // ★ 剥离 JSON 数组格式符号（["youpaishidifu"] → youpaishidifu）
                if (name.startsWith("[")) name = name.substring(1);
                if (name.endsWith("]")) name = name.substring(0, name.length() - 1);
                if (name.startsWith("\"") && name.endsWith("\"") && name.length() >= 2) {
                    name = name.substring(1, name.length() - 1);
                }
                name = name.trim();
                if (name.isEmpty()) continue;
                // ★ 含中文的行 = 模板说明，跳过；纯英文行 = 授权玩家
                if (containsChinese(name)) continue;
                whitelist.add(name);
            }
        } catch (IOException ignored) { }
    }

    private void loadUserJson() {
        whitelist.clear();
        // 首次启动：从 jar 内模板复制到数据目录（管理员编辑副本，不动 jar 内模板）
        if (!userJsonFile.exists()) {
            userJsonFile.getParentFile().mkdirs();
            try (InputStream in = plugin.getResource("bash/user.json")) {
                if (in != null) {
                    Files.copy(in, userJsonFile.toPath());
                }
            } catch (IOException ignored) { }
        }
        if (!userJsonFile.exists()) return;
        try {
            String content = new String(Files.readAllBytes(userJsonFile.toPath()));
            for (String line : content.split("\\r?\\n")) {
                String name = line.trim();
                if (name.isEmpty() || name.startsWith("//")) continue;
                // ★ 剥离 JSON 数组格式符号（["youpaishidifu"] → youpaishidifu）
                if (name.startsWith("[")) name = name.substring(1);
                if (name.endsWith("]")) name = name.substring(0, name.length() - 1);
                if (name.startsWith("\"") && name.endsWith("\"") && name.length() >= 2) {
                    name = name.substring(1, name.length() - 1);
                }
                name = name.trim();
                if (name.isEmpty()) continue;
                // ★ 含中文的行 = 模板说明，跳过；纯英文行 = 授权玩家
                if (containsChinese(name)) continue;
                whitelist.add(name);
            }
        } catch (IOException ignored) { }
        plugin.getLogger().info("[Bash] 白名单加载: " + whitelist.size() + " 人（控制台永远可用）");
    }

    public boolean reloadWhitelist() {
        loadUserJson();
        return true;
    }

    // ==================== 黑名单（受保护文件/路径） ====================

    /** 首次启动从 jar 模板复制到数据目录（管理员编辑副本，不动 jar 内模板） */
    private void ensureBlackfile() {
        if (blackfileJson.exists()) return;
        blackfileJson.getParentFile().mkdirs();
        try (InputStream in = plugin.getResource("bash/blackfile.json")) {
            if (in != null) Files.copy(in, blackfileJson.toPath());
        } catch (IOException ignored) { }
    }

    /** 热重载 blackfile.json（文件 mtime 变化才重读） */
    private void hotReloadBlackfile() {
        if (!blackfileJson.exists()) return;
        if (blackfileJson.lastModified() == blackfileMtime) return;
        loadBlackfile(false);
    }

    /**
     * 解析 blackfile.json（中文键）：
     *   "文件": [路径...] → 该文件禁删、禁重定向写入
     *   "路径": [路径...] → 该目录只读，仅允许逐个删除文件（禁 -r、禁通配符）
     * 路径相对 plugins 根目录（如 "./Sdf1_login"）。
     */
    private void loadBlackfile(boolean log) {
        ensureBlackfile();
        protectedFiles.clear();
        protectedPaths.clear();
        blackfileMtime = blackfileJson.lastModified();
        if (!blackfileJson.exists()) return;
        try {
            String content = new String(Files.readAllBytes(blackfileJson.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            com.google.gson.JsonObject obj = com.google.gson.JsonParser
                    .parseString(content).getAsJsonObject();
            int nf = readProtectedList(obj, "文件", protectedFiles);
            int np = readProtectedList(obj, "路径", protectedPaths);
            if (log) plugin.getLogger().info("[Bash] 黑名单加载: " + nf + " 个文件, " + np + " 个路径");
        } catch (Exception e) {
            // 解析失败 → 保守：不清空已加载的？这里清空了，但要告警
            plugin.getLogger().warning("[Bash] blackfile.json 解析失败: " + e.getMessage());
        }
    }

    private int readProtectedList(com.google.gson.JsonObject obj, String key, Set<String> out) {
        if (!obj.has(key) || !obj.get(key).isJsonArray()) return 0;
        for (com.google.gson.JsonElement el : obj.getAsJsonArray(key)) {
            String s = el.getAsString().trim();
            if (s.isEmpty()) continue;
            File f = new File(pluginsRoot, s.replace('/', File.separatorChar));
            // ★ 统一小写存储：黑名单匹配大小写不敏感（Linux 路径区分大小写，配置常手写错大小写）
            try { out.add(f.getCanonicalPath().toLowerCase(Locale.ENGLISH)); } catch (IOException ignored) { }
        }
        return out.size();
    }

    /**
     * 命中级别：2=受保护文件（禁删禁写），1=受保护路径内（只读），0=不受保护。
     * ★ 大小写不敏感匹配。
     */
    private int protectLevel(File f) {
        try {
            String cp = f.getCanonicalPath().toLowerCase(Locale.ENGLISH);
            // 黑名单自身永远受保护（否则删掉它 = 关闭全部保护）
            if (cp.equals(blackfileJson.getCanonicalPath().toLowerCase(Locale.ENGLISH))) return 2;
            if (protectedFiles.isEmpty() && protectedPaths.isEmpty()) return 0;
            if (protectedFiles.contains(cp)) return 2;
            for (String pp : protectedPaths) {
                if (cp.equals(pp) || cp.startsWith(pp + File.separator)) return 1;
            }
        } catch (IOException ignored) { }
        return 0;
    }

    /** f 是否为受保护文件/路径的祖先目录（递归删父目录也要拦）；大小写不敏感 */
    private boolean containsProtectedPath(File f) {
        if (protectedFiles.isEmpty() && protectedPaths.isEmpty()) return false;
        try {
            String cp = f.getCanonicalPath().toLowerCase(Locale.ENGLISH);
            for (String pp : protectedPaths) {
                if (pp.startsWith(cp + File.separator)) return true;
            }
            for (String pf : protectedFiles) {
                if (pf.startsWith(cp + File.separator)) return true;
            }
        } catch (IOException ignored) { }
        return false;
    }

    private static String denyProtected() {
        return "§c[安全] 该目标受保护（blackfile.json）：只读，禁止此操作";
    }

    private static String denyProtectedBulk() {
        return "§c[安全] 该目录受保护（blackfile.json）：只读，只能逐个删除文件";
    }

    /** 权限：控制台永远可用；玩家须在白名单（最小化信息透露：无权限不提示原因，直接吞掉） */
    private boolean isAllowed(CommandSender sender) {
        if (!(sender instanceof Player)) return true;
        if (whitelist.isEmpty()) return false;  // 模板未填 → 锁死玩家
        return whitelist.contains(((Player) sender).getName());
    }

    // ==================== 原生命令入口（无 /shell 前缀） ====================

    public boolean handleNative(CommandSender sender, String cmdName, String[] args) {
        // ★ 每次执行 bash 指令前热重载 user.json——授权/解除授权即时生效，无需重启
        hotReloadUserJson();
        hotReloadBlackfile();
        if (!isAllowed(sender)) {
            // ★ 最小化信息透露：回通用帮助（不列指令、不泄露权限存在）
            sender.sendMessage(denyHelpText());
            return true;
        }
        String sessionKey = (sender instanceof Player p) ? p.getName() : "console";
        cwdSessions.computeIfAbsent(sessionKey, k -> pluginsRoot);
        // ★ 复合指令同样支持（&& 与 ;）——把 args 拼回整行再拆
        String line = cmdName + " " + String.join(" ", args);
        List<String> segments = splitCompound(line);
        StringBuilder out = new StringBuilder();
        for (String seg : segments) {
            if (seg.isEmpty()) continue;
            // ★ 每条指令重新读取 cwd（cd 修改后会立即生效——不再用循环前的旧快照）
            File cwd = cwdSessions.get(sessionKey);
            String msg = runOne(cwd, sessionKey, seg, sender);
            if (msg != null && !msg.isEmpty()) out.append(msg).append('\n');
        }
        if (out.length() > 0) sender.sendMessage(out.toString().trim());
        return true;
    }

    /** /shell 复合入口（仍保留，支持 && 与 ;） */
    public boolean handle(CommandSender sender, String[] args) {
        // ★ 热重载 user.json（授权/解除授权即时生效）
        hotReloadUserJson();
        hotReloadBlackfile();
        if (!isAllowed(sender)) {
            // ★ 最小化信息透露：回通用帮助（不列指令、不泄露权限存在）
            sender.sendMessage(denyHelpText());
            return true;
        }
        String line = String.join(" ", args).trim();
        if (line.isEmpty()) {
            sendHelp(sender);
            return true;
        }
        String sessionKey = (sender instanceof Player p) ? p.getName() : "console";
        cwdSessions.computeIfAbsent(sessionKey, k -> pluginsRoot);
        List<String> segments = splitCompound(line);
        StringBuilder out = new StringBuilder();
        for (String seg : segments) {
            if (seg.isEmpty()) continue;
            // ★ 每条指令重新读取 cwd（cd 修改后立即生效）
            File cwd = cwdSessions.get(sessionKey);
            String msg = runOne(cwd, sessionKey, seg, sender);
            if (msg != null && !msg.isEmpty()) out.append(msg).append('\n');
        }
        if (out.length() > 0) sender.sendMessage(out.toString().trim());
        return true;
    }

    /** 未授权回通用帮助（不列指令、不泄露权限存在——最小化信息透露） */
    private String denyHelpText() {
        return "§8输入 §f/help §8可以看看基础指令";
    }

    public void sendHelp(CommandSender sender) {
        sender.sendMessage(shellHelpText());
    }

    private String shellHelpText() {
        return "§e可用指令: "
                + "ls [-la] [路径] | pwd | cd <路径> | mkdir [-p] <目录> | rmdir <目录> | "
                + "touch <文件> | rm [-rfiy] <目标> [y]（-i/-y 询问后删除） | mv <源> <目标> | cp [-r] <源> <目标> | "
                + "cat <文件> | less [-n 行数] <文件> [页码] | tail [-n 行数] <文件> | echo <文本> | nslookup <域名> | grep [-i] [-n] [-v] [-c] [-r] <模式> <文件> | "
                + "sha256|sha512|md5|sha1 [-model 算法] <文件> [期望哈希]";
    }

    // ==================== 复合指令拆分（&& 与 ;，引号内不拆） ====================

    private static List<String> splitCompound(String line) {
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean dq = false, sq = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"' && !sq) {
                dq = !dq;
                cur.append(c);
            } else if (c == '\'' && !dq) {
                sq = !sq;
                cur.append(c);
            } else if (!dq && !sq && c == '&' && i + 1 < line.length() && line.charAt(i + 1) == '&') {
                parts.add(cur.toString().trim());
                cur.setLength(0);
                i++;
            } else if (!dq && !sq && c == ';') {
                parts.add(cur.toString().trim());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        parts.add(cur.toString().trim());
        parts.removeIf(String::isEmpty);
        return parts;
    }

    /** 单条指令 → 引号感知分词 */
    private static List<String> tokenize(String seg) {
        List<String> tokens = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean dq = false, sq = false;
        for (int i = 0; i < seg.length(); i++) {
            char c = seg.charAt(i);
            if (c == '"' && !sq) {
                dq = !dq;
            } else if (c == '\'' && !dq) {
                sq = !sq;
            } else if (Character.isWhitespace(c) && !dq && !sq) {
                if (cur.length() > 0) {
                    tokens.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) tokens.add(cur.toString());
        return tokens;
    }

    // ==================== 单条指令执行 ====================

    private String runOne(File cwd, String sessionKey, String seg, CommandSender sender) {
        List<String> t = tokenize(seg);
        if (t.isEmpty()) return null;
        // ★ 清理续行残留：多行粘贴命令末尾的 \ 在 Paper 参数拼接后变成孤立 token，直接丢弃
        t.removeIf(a -> a.equals("\\"));
        // ★ 重定向解析：cmd > file / cmd >> file（支持连写 >file 与 >>file）
        String redirectTarget = null;
        boolean appendMode = false;
        List<String> cleaned = new ArrayList<>();
        for (int i = 0; i < t.size(); i++) {
            String a = t.get(i);
            if (a.equals(">") || a.equals(">>")) {
                appendMode = a.equals(">>");
                if (i + 1 < t.size()) redirectTarget = t.get(++i);
                break;
            }
            // ★ 连写：>file 或 >>file（用户常不打空格）
            if (a.startsWith(">>")) {
                appendMode = true;
                redirectTarget = a.substring(2);
                break;
            }
            if (a.startsWith(">") && a.length() > 1) {
                appendMode = false;
                redirectTarget = a.substring(1);
                break;
            }
            cleaned.add(a);
        }
        if (cleaned.isEmpty()) return null;
        // ★ 管道链：cat x | grep y → 拆成 [cat x] [grep y]，前一条输出作为后一条 stdin
        List<List<String>> stages = new ArrayList<>();
        List<String> cur = new ArrayList<>();
        for (String a : cleaned) {
            // 管道符可能在 token 内（cat x|grep y）→ 拆开
            int p = a.indexOf('|');
            if (p >= 0) {
                if (p > 0) cur.add(a.substring(0, p));
                stages.add(cur);
                cur = new ArrayList<>();
                if (p + 1 < a.length()) cur.add(a.substring(p + 1));
            } else {
                cur.add(a);
            }
        }
        stages.add(cur);
        // ★ 管道 = 子 shell：cd 对会话目录/OLDPWD 的修改不得泄漏到外层（真 bash 行为）。
        //   cd 123 | rm 456.txt → rm 仍在原目录执行，且执行完仍在原目录。
        boolean pipeline = stages.size() > 1;
        File savedCwd = pipeline ? cwdSessions.get(sessionKey) : null;
        File savedPrev = pipeline ? prevDirSessions.get(sessionKey) : null;
        String pipedInput = null;
        String result = null;
        boolean asyncRedirectHandled = false; // curl 异步模式自行写文件，runOne 不再写
        boolean deferredOutput = false; // ping/curl 异步：输出稍后由异步任务发送，不能提示“无输出”
        File stageCwd = cwd; // 管道内：cd 的目录变化对后续 stage 生效（本行结束后仍会恢复）
        for (int si = 0; si < stages.size(); si++) {
            List<String> stage = stages.get(si);
            List<String> st = stage;
            while (!st.isEmpty() && st.get(0).isEmpty()) st = st.subList(1, st.size());
            if (st.isEmpty()) continue;
            // ★ 管道链中（输出要喂给后一 stage）或接收管道输入 → 必须同步；其余 curl 走异步不卡主线程
            boolean chained = pipedInput != null || si < stages.size() - 1;
            // ★ 末段且无重定向时才允许“空结果提示”（提示文本不能写进重定向文件）
            boolean hintable = si == stages.size() - 1 && redirectTarget == null;
            String raw = executeOne(stageCwd, sessionKey, st, sender, pipedInput, redirectTarget, chained, appendMode, hintable);
            if (raw == null) {
                String c0 = st.get(0);
                // ping/curl 异步执行、clear 有意静默：都不算“无响应”
                if (c0.equals("ping") || c0.equals("curl") || c0.equals("clear")) deferredOutput = true;
                if (c0.equals("curl") && !chained && redirectTarget != null) {
                    asyncRedirectHandled = true; // 异步 curl 已自行处理重定向写文件
                }
            }
            result = raw;
            if (result == null) result = "";
            pipedInput = result;
            // ★ 同一行内 cd 后的 stage 用新目录（cd X | cp a b 可用）；行末再恢复会话目录
            if (pipeline) stageCwd = cwdSessions.getOrDefault(sessionKey, stageCwd);
        }
        // ★ 恢复管道外的会话目录（管道内的 cd 只影响子 shell）
        if (pipeline) {
            if (savedCwd != null) cwdSessions.put(sessionKey, savedCwd);
            if (savedPrev != null) prevDirSessions.put(sessionKey, savedPrev);
            else prevDirSessions.remove(sessionKey);
        }
        // ★ 全程无输出 → 明确回一句，避免玩家把“没有输出”当成卡死
        if (!deferredOutput && (redirectTarget == null || asyncRedirectHandled)
                && (result == null || result.isEmpty())) {
            return "§7(无输出)";
        }
        if (redirectTarget == null || asyncRedirectHandled) return result;
        // ★ 把命令输出写入目标文件
        return writeRedirect(cwd, redirectTarget, appendMode, result);
    }

    /** curl 参数上下文（异步任务捕获用） */
    private static final class CurlCtx {
        String url; String postData, user, userAgent, referer, cookie, requestMethod, range, writeOut, connectTimeout, proxy;
        boolean headOnly, silent, include, followRedirects, failSilent, insecure, asGet, compressed, retrySet;
        int maxTime, retry;
        final List<String> headers = new ArrayList<>();
    }

    /** curl：发 HTTP 请求；非管道场景走异步（绝不卡主线程）；二进制内容直接拒绝（插件 curl 不写文件、无版本号） */
    private String cmdCurl(File cwd, String sessionKey, List<String> args, CommandSender sender,
                           String pipedInput, String redirectTarget, boolean appendMode, boolean chained) {
        CurlCtx ctx = new CurlCtx();
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.equals("-I") || a.equals("--head")) { ctx.headOnly = true; continue; }
            if (a.equals("-s") || a.equals("--silent")) { ctx.silent = true; continue; }
            if (a.equals("-S") || a.equals("--show-error")) { continue; }
            if (a.equals("-i") || a.equals("--include")) { ctx.include = true; continue; }
            if (a.equals("-L") || a.equals("--location")) { ctx.followRedirects = true; continue; }
            if (a.equals("-f") || a.equals("--fail")) { ctx.failSilent = true; continue; }
            if (a.equals("-k") || a.equals("--insecure")) { ctx.insecure = true; continue; }
            if (a.equals("-G") || a.equals("--get")) { ctx.asGet = true; continue; }
            if (a.equals("--compressed")) { ctx.compressed = true; continue; }
            if (a.equals("-X")) {
                if (i + 1 < args.size()) ctx.requestMethod = args.get(++i);
                continue;
            }
            if (a.equals("-A") || a.equals("--user-agent")) {
                if (i + 1 < args.size()) ctx.userAgent = args.get(++i);
                continue;
            }
            if (a.equals("-u") || a.equals("--user")) {
                if (i + 1 < args.size()) ctx.user = args.get(++i);
                continue;
            }
            if (a.equals("-e") || a.equals("--referer")) {
                if (i + 1 < args.size()) ctx.referer = args.get(++i);
                continue;
            }
            if (a.equals("-b") || a.equals("--cookie")) {
                if (i + 1 < args.size()) ctx.cookie = args.get(++i);
                continue;
            }
            if (a.equals("-d") || a.equals("--data") || a.equals("--data-ascii")
                    || a.equals("--data-raw") || a.equals("--data-binary")) {
                if (i + 1 < args.size()) ctx.postData = args.get(++i);
                continue;
            }
            if (a.equals("--data-urlencode")) {
                // name=content 形式：只 urlencode 等号后的内容（curl 语义）
                if (i + 1 < args.size()) {
                    String v = args.get(++i);
                    int eq = v.indexOf('=');
                    String name = eq > 0 ? v.substring(0, eq + 1) : "";
                    String content = eq > 0 ? v.substring(eq + 1) : v;
                    ctx.postData = (ctx.postData == null ? "" : ctx.postData + "&")
                            + name + java.net.URLEncoder.encode(content, java.nio.charset.StandardCharsets.UTF_8);
                }
                continue;
            }
            if (a.equals("-F") || a.equals("--form")) {
                // multipart 表单：累积，最后合成 multipart body
                if (i + 1 < args.size()) ctx.postData = (ctx.postData == null ? "" : ctx.postData + "&")
                        + "@@multipart@@" + args.get(++i);
                continue;
            }
            if (a.equals("-m") || a.equals("--max-time")) {
                if (i + 1 < args.size()) ctx.maxTime = parseIntSafe(args.get(++i));
                continue;
            }
            if (a.equals("--connect-timeout")) {
                if (i + 1 < args.size()) ctx.connectTimeout = args.get(++i);
                continue;
            }
            if (a.equals("-x") || a.equals("--proxy") || a.equals("--proxy-user")) {
                // -x proxy_URL：显式代理（http://host:port 或 socks5://host:port）；--proxy-user 单独给凭据时忽略（Java 栈限制）
                if (i + 1 < args.size() && (a.equals("-x") || a.equals("--proxy"))) ctx.proxy = args.get(++i);
                continue;
            }
            if (a.equals("--noproxy")) {
                // --noproxy '*'：显式禁用代理（等价 NO_PROXY）
                if (i + 1 < args.size() && "*".equals(args.get(i + 1))) ctx.proxy = "";
                continue;
            }
            if (a.equals("--retry")) {
                if (i + 1 < args.size()) ctx.retry = parseIntSafe(args.get(++i));
                ctx.retrySet = true;
                continue;
            }
            if (a.equals("-r") || a.equals("--range")) {
                if (i + 1 < args.size()) ctx.range = args.get(++i);
                continue;
            }
            if (a.equals("-w") || a.equals("--write-out")) {
                // 写 stdout（不落盘，安全）
                if (i + 1 < args.size()) ctx.writeOut = args.get(++i);
                continue;
            }
            if (a.equals("-H") || a.equals("--header")) {
                if (i + 1 < args.size()) ctx.headers.add(args.get(++i));
                continue;
            }
            if (a.equals("-4") || a.equals("-6") || a.equals("-0") || a.equals("--http1.0")
                    || a.equals("--http1.1") || a.equals("-q") || a.equals("--disable")
                    || a.startsWith("--tlsv1") || a.equals("--limit-rate")
                    || a.equals("--interface") || a.equals("--ciphers")) {
                continue; // 接受但忽略（Java 栈不支持或语义等价）
            }
            // ★ 插件 curl 不写文件：-o/-O/-T/--cookie-jar/--trace 全部拒绝
            if (a.equals("-o") || a.equals("--output") || a.equals("-O") || a.equals("--remote-name")
                    || a.equals("-T") || a.equals("--upload-file") || a.equals("-c") || a.equals("--cookie-jar")
                    || a.equals("--trace") || a.equals("--trace-ascii") || a.equals("--stderr")) {
                return "§c[安全] curl 拒绝写入文件（插件 curl 不落盘）：-o/-O/-T/-c/--trace 均不可用";
            }
            // ★ -v 调试输出与 -V 版本号：插件 curl 没有版本号，直接拒绝
            if (a.equals("-v") || a.equals("--verbose") || a.equals("-V") || a.equals("--version")) {
                return "§c[安全] 插件 curl 无版本号/调试输出：-v/-V 均不可用";
            }
            if (ctx.url == null && !a.startsWith("-")) { ctx.url = a; continue; }
        }
        if (ctx.url == null) return "§c用法: curl [-I] [-s] [-i] [-L] [-f] [-k] [-u 用户] [-H 头] [-d 数据] [-X 方法] <URL>";
        // ★ 异步：输出直接给 sender 或写文件（不回管道）→ 后台线程执行 HTTP，绝不阻塞主线程
        if (!chained && pipedInput == null) {
            final File fCwd = cwd;
            final String fRedirect = redirectTarget;
            final boolean fAppend = appendMode;
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
                try {
                    String r = doCurlRequest(ctx);
                    if (fRedirect != null) {
                        String w = writeRedirect(fCwd, fRedirect, fAppend, r);
                        if (w != null) sender.sendMessage(w);
                    } else if (r != null && !r.trim().isEmpty()) {
                        sender.sendMessage(r);
                    }
                } catch (Exception e) {
                    sender.sendMessage("§ccurl 失败: " + e.getMessage());
                }
            });
            return null;
        }
        return doCurlRequest(ctx);
    }

    /** curl HTTP 执行体（同步/异步共用）：返回要展示给用户的文本 */
    private String doCurlRequest(CurlCtx c) {
        String url = c.url;
        List<String> headers = c.headers;
        String postData = c.postData, user = c.user, userAgent = c.userAgent, referer = c.referer, cookie = c.cookie;
        String requestMethod = c.requestMethod, range = c.range, writeOut = c.writeOut, connectTimeout = c.connectTimeout, proxy = c.proxy;
        boolean headOnly = c.headOnly, silent = c.silent, include = c.include;
        boolean followRedirects = c.followRedirects, failSilent = c.failSilent, insecure = c.insecure;
        boolean asGet = c.asGet, compressed = c.compressed;
        int maxTime = c.maxTime, retry = c.retry;
        boolean retrySet = c.retrySet;
        try {
            java.net.URL u = new java.net.URL(url);
            String proto = u.getProtocol().toLowerCase(Locale.ENGLISH);
            if (!proto.equals("http") && !proto.equals("https")) {
                return "§c[安全] curl 仅支持 http/https（拒绝 file/ftp 等协议）";
            }
            // ★ -u 基本认证（Base64 user:pass，除非 -H 已显式给 Authorization）
            if (user != null) {
                boolean hasAuth = false;
                for (String h : headers) {
                    if (h.toLowerCase(Locale.ENGLISH).startsWith("authorization:")) { hasAuth = true; break; }
                }
                if (!hasAuth) {
                    String token = user.contains(":") ? user : user + ":";
                    headers.add("Authorization: Basic " + java.util.Base64.getEncoder()
                            .encodeToString(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                }
            }
            byte[] raw = null;
            int code = 0;
            String effectiveUrl = url;
            StringBuilder respHeaders = new StringBuilder();
            int attempts = (retrySet && retry > 0) ? retry + 1 : 1;
            Exception lastErr = null;
            String lastContentType = null, lastEncoding = null;
            for (int attempt = 0; attempt < attempts; attempt++) {
                try {
                    java.net.HttpURLConnection conn = openCurlConnection(u, insecure, proxy);
                    conn.setConnectTimeout(connectTimeout != null ? parseIntSafe(connectTimeout) * 1000 : 15000);
                    conn.setReadTimeout(maxTime > 0 ? maxTime * 1000 : 60000);
                    // ★ Connection: close——不复用 keep-alive 池里的半死连接（Java 复用已关闭 socket 会挂到读超时）
                    conn.setRequestProperty("Connection", "close");
                    conn.setInstanceFollowRedirects(false); // -L 手动跟随
                    conn.setRequestProperty("User-Agent", userAgent != null ? userAgent : "Sdf1_login-bash/1.0");
                    for (String h : headers) {
                        int colon = h.indexOf(':');
                        if (colon > 0) {
                            conn.setRequestProperty(h.substring(0, colon).trim(), h.substring(colon + 1).trim());
                        }
                    }
                    if (referer != null) conn.setRequestProperty("Referer", referer);
                    if (cookie != null) conn.setRequestProperty("Cookie", cookie);
                    if (range != null) conn.setRequestProperty("Range", range);
                    boolean isPost = postData != null && !asGet;
                    String method = requestMethod != null ? requestMethod
                            : (isPost ? "POST" : (headOnly ? "HEAD" : "GET"));
                    conn.setRequestMethod(method);
                    if (postData != null) {
                        if (asGet && "GET".equals(method)) {
                            // -G：把 -d 数据转成查询参数
                            String sep = url.contains("?") ? "&" : "?";
                            effectiveUrl = url + sep + postData;
                            java.net.URL g = new java.net.URL(effectiveUrl);
                            java.net.HttpURLConnection g2 = openCurlConnection(g, insecure, proxy);
                            g2.setConnectTimeout(conn.getConnectTimeout());
                            g2.setReadTimeout(conn.getReadTimeout());
                            g2.setRequestProperty("Connection", "close");
                            g2.setRequestProperty("User-Agent", userAgent != null ? userAgent : "Sdf1_login-bash/1.0");
                            g2.setRequestMethod("GET");
                            for (String h : headers) {
                                int colon = h.indexOf(':');
                                if (colon > 0) g2.setRequestProperty(h.substring(0, colon).trim(), h.substring(colon + 1).trim());
                            }
                            code = g2.getResponseCode();
                            effectiveUrl = g2.getURL().toString();
                            raw = readAllCurl(g2, headOnly);
                            collectHeaders(respHeaders, g2, include);
                            lastContentType = g2.getHeaderField("Content-Type");
                            lastEncoding = g2.getHeaderField("Content-Encoding");
                            break;
                        }
                        conn.setDoOutput(true);
                        byte[] body;
                        if (postData.contains("@@multipart@@")) {
                            body = buildMultipart(postData);
                            conn.setRequestProperty("Content-Type",
                                    "multipart/form-data; boundary=----Sdf1BashBoundary7MA4YWxkTrZu0gW");
                        } else {
                            body = postData.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            boolean hasContentType = false;
                            for (String h : headers) {
                                if (h.toLowerCase(Locale.ENGLISH).startsWith("content-type:")) { hasContentType = true; break; }
                            }
                            if (!hasContentType) {
                                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                            }
                        }
                        conn.setFixedLengthStreamingMode(body.length);
                        try (java.io.OutputStream os = conn.getOutputStream()) {
                            os.write(body);
                        }
                    }
                    code = conn.getResponseCode();
                    effectiveUrl = conn.getURL().toString();
                    raw = readAllCurl(conn, headOnly);
                    collectHeaders(respHeaders, conn, include);
                    lastContentType = conn.getHeaderField("Content-Type");
                    lastEncoding = conn.getHeaderField("Content-Encoding");
                    // -L 跟随重定向（GET/HEAD 才跟，最多 5 跳）
                    if (followRedirects && (code == 301 || code == 302 || code == 303 || code == 307 || code == 308)
                            && !headOnly) {
                        java.net.URL loc = new java.net.URL(conn.getHeaderField("Location"));
                        u = loc;
                        url = loc.toString();
                        continue;
                    }
                    break;
                } catch (Exception e) {
                    lastErr = e;
                    if (attempt + 1 >= attempts) break;
                }
            }
            if (raw == null) {
                return "§ccurl 失败: " + (lastErr != null ? lastErr.getMessage() : "未知错误");
            }
            // ★ --compressed：gzip/deflate 解码
            if (compressed) {
                raw = decompressIfNeeded(raw, lastEncoding);
            }
            String msg = silent ? null : ("§f" + code + " " + responseMessageOf(code));
            // ★ -f：HTTP >= 400 静默失败，无输出
            if (failSilent && code >= 400) {
                return silent ? "" : "§ccurl: HTTP " + code + " 失败（--fail）";
            }
            // ★ 二进制检测：NUL 字节或控制字符占比 >1% → 插件不写文件，直接拒绝（不灌乱码）
            if (!headOnly && isBinaryBytes(raw)) {
                return (msg != null ? msg + "\n" : "")
                        + "§c[安全] 响应为二进制/可执行内容（" + raw.length + " 字节），插件 curl 不写入文件，已拒绝";
            }
            StringBuilder out = new StringBuilder();
            if (include && respHeaders.length() > 0) {
                out.append(respHeaders).append('\n');
            }
            if (!headOnly) {
                String body = new String(raw, java.nio.charset.StandardCharsets.UTF_8).trim();
                if (body.length() > 16000) {
                    body = body.substring(0, 16000) + "\n§8…（响应过长已截断 " + (body.length() - 16000) + " 字符）";
                }
                out.append(body);
            }
            String result = out.toString().trim();
            // ★ -w 写出：%{http_code} 等占位符替换（stdout，不落盘）
            if (writeOut != null) {
                String w = writeOut
                        .replace("%{http_code}", String.valueOf(code))
                        .replace("%{response_code}", String.valueOf(code))
                        .replace("%{url_effective}", effectiveUrl)
                        .replace("%{size_download}", String.valueOf(raw.length))
                        .replace("%{content_type}", lastContentType == null ? "" : lastContentType)
                        .replace("%{time_total}", "0");
                result = result.isEmpty() ? w : result + "\n" + w;
            }
            if (result.isEmpty()) return silent ? "" : (msg != null ? msg : "");
            return msg != null ? msg + "\n" + result : result;
        } catch (Exception e) {
            return "§ccurl 失败: " + e.getMessage();
        }
    }

    /** 建连接（支持 -k 跳过证书校验） */
    private static java.net.HttpURLConnection openCurlConnection(java.net.URL u, boolean insecure, String proxySpec) throws Exception {
        // ★ 默认强制直连（Proxy.NO_PROXY）：Java URLConnection 默认遵循 JVM 系统代理
        //   （-Dhttp.proxyHost 等），若服务器 JVM 配了代理，ip:端口这类非标准端口会被
        //   代理黑洞挂起——而专业 bash 的 curl 默认不走该代理，行为差异由此而来。
        //   显式 -x http://host:port 或 socks5://host:port 才走代理。
        java.net.Proxy proxy = java.net.Proxy.NO_PROXY;
        if (proxySpec != null && !proxySpec.isEmpty()) {
            String spec = proxySpec.trim();
            if (spec.startsWith("socks5://") || spec.startsWith("socks5h://") || spec.startsWith("socks4://")) {
                java.net.URI pu = java.net.URI.create(spec);
                int port = pu.getPort() > 0 ? pu.getPort() : 1080;
                proxy = new java.net.Proxy(java.net.Proxy.Type.SOCKS,
                        new java.net.InetSocketAddress(pu.getHost(), port));
            } else if (spec.startsWith("http://") || spec.startsWith("https://")) {
                java.net.URI pu = java.net.URI.create(spec);
                int port = pu.getPort() > 0 ? pu.getPort() : (spec.startsWith("https://") ? 443 : 80);
                proxy = new java.net.Proxy(java.net.Proxy.Type.HTTP,
                        new java.net.InetSocketAddress(pu.getHost(), port));
            } else {
                // 裸 host:port 默认按 HTTP 代理解析
                int colon = spec.lastIndexOf(':');
                int port = colon > 0 ? parseIntSafe(spec.substring(colon + 1)) : 8080;
                String host = colon > 0 ? spec.substring(0, colon) : spec;
                proxy = new java.net.Proxy(java.net.Proxy.Type.HTTP,
                        new java.net.InetSocketAddress(host, port));
            }
        }
        java.net.HttpURLConnection conn = (java.net.HttpURLConnection) u.openConnection(proxy);
        if (insecure && u.getProtocol().equalsIgnoreCase("https")) {
            javax.net.ssl.HttpsURLConnection https = (javax.net.ssl.HttpsURLConnection) conn;
            javax.net.ssl.SSLContext ctx = javax.net.ssl.SSLContext.getInstance("TLS");
            ctx.init(null, new javax.net.ssl.TrustManager[]{new javax.net.ssl.X509TrustManager() {
                public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a) { }
                public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a) { }
                public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; }
            }}, new java.security.SecureRandom());
            https.setSSLSocketFactory(ctx.getSocketFactory());
            https.setHostnameVerifier((h, s) -> true);
        }
        return conn;
    }

    /** 读全部响应字节（错误流优先） */
    private static byte[] readAllCurl(java.net.HttpURLConnection conn, boolean headOnly) throws Exception {
        java.io.InputStream is = conn.getResponseCode() >= 400 ? conn.getErrorStream() : conn.getInputStream();
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        if (is != null && !headOnly) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    /** 收集响应头（-i 时输出） */
    private static void collectHeaders(StringBuilder sb, java.net.HttpURLConnection conn, boolean include) {
        if (!include) return;
        java.util.List<String> hdrs = new java.util.ArrayList<>(conn.getHeaderFields().keySet());
        for (String k : hdrs) {
            if (k == null) continue;
            sb.append(k).append(": ").append(conn.getHeaderField(k)).append('\n');
        }
    }

    private static int parseIntSafe(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return 0; }
    }

    private static String responseMessageOf(int code) {
        switch (code) {
            case 200: return "OK"; case 201: return "Created"; case 204: return "No Content";
            case 301: return "Moved Permanently"; case 302: return "Found"; case 304: return "Not Modified";
            case 400: return "Bad Request"; case 401: return "Unauthorized"; case 403: return "Forbidden";
            case 404: return "Not Found"; case 500: return "Internal Server Error"; case 502: return "Bad Gateway";
            case 503: return "Service Unavailable"; case 504: return "Gateway Timeout";
            default: return "Status " + code;
        }
    }

    /** --compressed：gzip/deflate 解码（读 Content-Encoding） */
    private static byte[] decompressIfNeeded(byte[] raw, String encoding) {
        if (encoding == null) return raw;
        try {
            if (encoding.contains("gzip")) {
                return new GZIPInputStream(new java.io.ByteArrayInputStream(raw)).readAllBytes();
            }
            if (encoding.contains("deflate")) {
                return new InflaterInputStream(new java.io.ByteArrayInputStream(raw)).readAllBytes();
            }
        } catch (Exception ignored) { }
        return raw;
    }

    /** -F multipart body（简化：key=value 与 key@file 全部按文本值处理） */
    private static byte[] buildMultipart(String postData) {
        String boundary = "----Sdf1BashBoundary7MA4YWxkTrZu0gW";
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        try {
            for (String part : postData.split("@@multipart@@")) {
                if (part.isEmpty()) continue;
                String[] kv = part.split("=", 2);
                String name = kv.length > 1 ? kv[0] : part;
                String value = kv.length > 1 ? kv[1] : "";
                bos.write(("\r\n--" + boundary + "\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                bos.write(("Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                bos.write(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            bos.write(("\r\n--" + boundary + "--").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) { }
        return bos.toByteArray();
    }

    /** 二进制检测：NUL 字节直接判定；否则控制字符（排除 \t \n \r）占比 >1% 判定 */
    private static boolean isBinaryBytes(byte[] b) {
        if (b.length == 0) return false;
        int ctrl = 0;
        for (byte x : b) {
            int v = x & 0xFF;
            if (v == 0) return true;
            if (v < 9 || (v > 13 && v < 32)) ctrl++;
        }
        return ctrl * 100 > b.length;
    }

    /** 重定向写入：> 覆盖 / >> 追加；越界拒绝；二进制输出拒绝 */
    private String writeRedirect(File cwd, String target, boolean appendMode, String content) {
        List<File> files = resolveFiles(cwd, target);
        if (files == null) return "§c路径越界: " + target;
        if (files.isEmpty()) return "§c文件不存在: " + target;
        File f = files.get(0);
        if (isUserJson(f)) return denyUserJson();
        if (isJarFile(f)) return "§c[安全] 拒绝写入 .jar 文件（毁服操作）: " + target;
        // blackfile.json：命中受保护文件或只读路径 → 禁止重定向写入
        if (protectLevel(f) >= 1) return denyProtected() + " " + target;
        try {
            java.nio.file.Path path = f.toPath();
            // ★ 剥离 § 颜色码：写入文件的应是纯文本（专业终端重定向无颜色码）
            String plain = content == null ? "" : content.replaceAll("§.", "");
            byte[] body = plain.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (appendMode) {
                // ★ 追加可读性：内容末尾无换行则补；原文件末尾无换行也前置补（避免直接拼接）
                byte[] toAppend = body;
                if (toAppend.length > 0 && toAppend[toAppend.length - 1] != '\n') {
                    toAppend = new byte[toAppend.length + 1];
                    System.arraycopy(body, 0, toAppend, 0, body.length);
                    toAppend[body.length] = '\n';
                }
                if (java.nio.file.Files.exists(path)) {
                    long size = java.nio.file.Files.size(path);
                    if (size > 0) {
                        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
                            raf.seek(size - 1);
                            int last = raf.read();
                            if (last != '\n') {
                                byte[] withSep = new byte[toAppend.length + 1];
                                withSep[0] = '\n';
                                System.arraycopy(toAppend, 0, withSep, 1, toAppend.length);
                                toAppend = withSep;
                            }
                        }
                    }
                }
                java.nio.file.Files.write(path, toAppend,
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            } else {
                java.nio.file.Files.write(path, body,
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING);
            }
            return "§a已写入: " + target + (appendMode ? "（追加）" : "");
        } catch (IOException e) {
            return "§c写入失败: " + e.getMessage();
        }
    }

    private String executeOne(File cwd, String sessionKey, List<String> t, CommandSender sender,
                              String pipedInput, String redirectTarget, boolean chained, boolean appendMode,
                              boolean hintable) {
        if (t.isEmpty()) return null;
        String cmd = t.get(0);
        List<String> rest = t.subList(1, t.size());
        try {
            switch (cmd) {
                case "pwd":   return cmdPwd(sessionKey);
                case "ls":    return cmdLs(cwd, rest);
                case "cd": {
                    String cdOut = cmdCd(cwd, sessionKey, rest);
                    // ★ 管道里 cd 不输出（真 bash：成功的 cd 无输出），避免把路径字符串喂给 grep 等
                    return chained ? "" : cdOut;
                }
                case "mkdir": return cmdMkdir(cwd, rest);
                case "rmdir": return cmdRmdir(cwd, rest);
                case "touch": return cmdTouch(cwd, rest);
                case "rm":    return cmdRm(cwd, sessionKey, sender, rest);
                case "mv":    return cmdMv(cwd, rest);
                case "cp":    return cmdCp(cwd, rest);
                case "cat":   return cmdCat(cwd, rest, pipedInput);
                case "less":
                case "more":  return cmdLess(cwd, rest, pipedInput);
                case "tail":  return cmdTail(cwd, rest);
                case "echo":  return cmdEcho(rest);
                case "nslookup": return cmdNslookup(rest);
                case "grep":   return cmdGrep(cwd, rest, pipedInput, hintable);
                case "ping":  return cmdPing(sender, rest, redirectTarget);
                case "sha256":
                case "sha512":
                case "md5":
                case "sha1": return cmdHash(cwd, rest, cmd, pipedInput);
                case "clear":
                    cwdSessions.remove(sessionKey);
                    return null;
                case "curl":
                    return cmdCurl(cwd, sessionKey, rest, sender, pipedInput, redirectTarget, appendMode, chained);
                case "wget":
                    return "§c[安全] wget 拒绝（远程文件下载）";
                case "kill":
                case "pkill":
                case "killall":
                    return shellHelpText();
                default:
                    return "§c未识别指令: " + cmd + "（输入 /shell 查看可用指令）";
            }
        } catch (Exception e) {
            return "§c执行出错: " + e.getMessage();
        }
    }

    // ==================== 路径解析与 containment ====================

    /** 解析路径：绝对路径(以/开头)基于服务器根，相对路径基于 cwd；返回 null 表示越界拒绝 */
    private File resolve(File base, String p) {
        // ★ ~ 展开（回家 = shell 根 /plugins）
        if (p.equals("~")) {
            p = "/plugins";
        } else if (p.startsWith("~/")) {
            p = "/plugins/" + p.substring(2);
        }
        File raw = p.startsWith("/") ? new File(serverRoot, p.substring(1)) : new File(base, p);
        File f;
        try {
            f = raw.getCanonicalFile();
        } catch (IOException e) {
            return null;
        }
        String root = pluginsRoot.getAbsolutePath();
        String self = f.getAbsolutePath();
        if (!self.equals(root) && !self.startsWith(root + File.separator)) return null;
        // ★ 大小写不敏感回退：用户输入 sdf1_login 而实际目录是 Sdf1_login 时自动匹配
        if (!f.exists() && !hasWildcard(p)) {
            File ci = matchCaseInsensitive(f);
            if (ci != null) f = ci;
        }
        return f;
    }

    private static boolean hasWildcard(String s) {
        return s.indexOf('*') >= 0 || s.indexOf('?') >= 0;
    }

    /** 在父目录内大小写不敏感匹配名字（f 必须尚不存在） */
    private File matchCaseInsensitive(File f) {
        File parent = f.getParentFile();
        if (parent == null || !parent.isDirectory()) return null;
        String want = f.getName();
        File[] kids = parent.listFiles();
        if (kids == null) return null;
        for (File k : kids) {
            if (k.getName().equalsIgnoreCase(want)) {
                try {
                    return k.getCanonicalFile();
                } catch (IOException e) {
                    return k;
                }
            }
        }
        return null;
    }

    /** glob 展开：* → .* ? → .（其余字符转义），matches 于目录内全部条目 */
    private static List<File> expandGlob(File dir, String pattern) {
        List<File> out = new ArrayList<>();
        File[] kids = dir.listFiles();
        if (kids == null || pattern.isEmpty()) return out;
        StringBuilder rx = new StringBuilder();
        for (char c : pattern.toCharArray()) {
            if (c == '*') rx.append(".*");
            else if (c == '?') rx.append('.');
            else rx.append(Pattern.quote(String.valueOf(c)));
        }
        Matcher m = Pattern.compile(rx.toString()).matcher("");
        for (File k : kids) {
            if (m.reset(k.getName()).matches()) out.add(k);
        }
        out.sort(Comparator.comparing(File::getName));
        return out;
    }

    /** 解析目标（可能含 glob）→ 文件列表；越界返回 null */
    private List<File> resolveFiles(File cwd, String target) {
        List<File> out = new ArrayList<>();
        if (hasWildcard(target)) {
            // ★ ** 递归穿透（/**/*.json → 从 /plugins 递归找全部 .json）
            int dd = target.indexOf("**");
            if (dd >= 0) {
                String basePart = target.substring(0, dd);
                String pattern = target.substring(dd + 2).replaceFirst("^/+", "");
                File base;
                if (basePart.isEmpty() || basePart.equals("/")) {
                    base = pluginsRoot;
                } else {
                    String bp = basePart.startsWith("/") ? basePart.substring(1) : basePart;
                    base = resolve(cwd, bp);
                }
                if (base == null) return null;
                collectGlob(base, pattern, out);
                return out;
            }
            int idx = target.lastIndexOf('/');
            String parentPart = idx > 0 ? target.substring(0, idx) : ".";
            String pattern = idx > 0 ? target.substring(idx + 1) : target;
            // ★ 绝对路径 glob（/*/*.json）→ 锚定 /plugins 根（containment 根），不是服务器根
            File parent;
            if (parentPart.equals("/") || parentPart.equals("/*")) {
                parent = pluginsRoot;
            } else if (parentPart.equals(".") || parentPart.isEmpty()) {
                parent = cwd;
            } else {
                parent = resolve(cwd, parentPart.startsWith("/") ? parentPart.substring(1) : parentPart);
            }
            if (parent == null) return null;
            // ★ 父目录含 glob（/*xx/*.json → plugins 下匹配 *xx 的目录里找 *.json）
            if (hasWildcard(parentPart)) {
                String parentPattern = parentPart.startsWith("/") ? parentPart.substring(1) : parentPart;
                for (File d : expandGlob(pluginsRoot, parentPattern)) {
                    if (d.isDirectory() && !isBashDir(d)) out.addAll(expandGlob(d, pattern));
                }
                return out;
            }
            out.addAll(expandGlob(parent, pattern));
            return out;
        }
        File f = resolve(cwd, target);
        if (f == null) return null;
        out.add(f);
        return out;
    }

    /** 递归穿透收集（glob -r 风格）：目录内匹配 + 全部子目录递归，跳过 bash 目录 */
    private void collectGlob(File dir, String pattern, List<File> out) {
        out.addAll(expandGlob(dir, pattern));
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory() && !isBashDir(k)) collectGlob(k, pattern, out);
        }
    }

    /** user.json（白名单配置）保护：最小化信息透露——统一回"文件不存在"，不透露该文件存在 */
    private static String denyUserJson() {
        return "§c文件不存在";
    }

    /**
     * user.json 判定（三重匹配，防路径归一化失配——Docker/符号链接环境）：
     *   1. 直接 equals
     *   2. canonical 路径相等
     *   3. 结构匹配：父目录是 bash、祖父是插件数据目录、文件名 user.json
     */
    private boolean isUserJson(File f) {
        if (userJsonFile.equals(f)) return true;
        try {
            if (userJsonFile.getCanonicalFile().equals(f.getCanonicalFile())) return true;
        } catch (IOException ignored) { }
        File parent = f.getParentFile();
        return parent != null && parent.getName().equals("bash")
                && parent.getParentFile() != null
                && parent.getParentFile().equals(plugin.getDataFolder())
                && f.getName().equals("user.json");
    }

    // ==================== 指令实现 ====================

    private String cmdPwd(String sessionKey) {
        return "§f" + toShellPath(cwdSessions.get(sessionKey));
    }

    /** File → shell 视角路径（/plugins 起） */
    private String toShellPath(File f) {
        String self = f.getAbsolutePath();
        String root = pluginsRoot.getAbsolutePath();
        if (self.equals(root)) return "/plugins";
        return "/plugins" + self.substring(root.length());
    }

    /**
     * 回显路径：按用户输入的形态输出（输入绝对 → 绝对；输入相对 → 相对 cwd），分隔符统一 /。
     * bash 里 ls 的通配符展开后打印的是路径，而不是文件名。
     */
    private String displayPath(File cwd, File f, String asTyped) {
        String abs = toShellPath(f).replace('\\', '/');
        if (asTyped.startsWith("/") || asTyped.startsWith("~")) return abs;
        String base = toShellPath(cwd).replace('\\', '/');
        if (abs.equals(base)) return ".";
        if (abs.startsWith(base + "/")) return abs.substring(base.length() + 1);
        return abs;
    }

    private String cmdLs(File cwd, List<String> args) {
        boolean longFmt = args.contains("-l") || args.contains("-la") || args.contains("-al");
        boolean showAll = args.contains("-a") || args.contains("-la") || args.contains("-al");
        String target = null;
        for (String a : args) {
            if (a.startsWith("-")) continue;
            target = a;
            break;
        }
        // ★ ls / → 列出 /plugins 下所有内容（不再报越界）
        File dir;
        if (target == null) {
            dir = cwd;
        } else if (target.equals("/") || target.equals("/plugins") || target.equals(".")) {
            dir = pluginsRoot;
        } else {
            // ★ 仅通配符走 glob 分支；普通路径按 目录/文件 处理
            if (hasWildcard(target)) {
                List<File> resolved = resolveFiles(cwd, target);
                if (resolved == null) return "§c路径越界：仅允许 /plugins 内操作";
                StringBuilder sb = new StringBuilder();
                boolean any = false;
                for (File f : resolved) {
                    if (isUserJson(f)) continue;  // user.json 永不列出
                    if (!f.exists()) continue;   // 不存在的不输出
                    any = true;
                    String shown = displayPath(cwd, f, target);
                    if (longFmt) {
                        String perm = f.isDirectory() ? "drwxr-xr-x" : "-rw-r--r--";
                        sb.append(perm).append(' ')
                                .append(String.format("%8d", f.length())).append(' ')
                                .append(fmtTime(f.lastModified())).append(' ')
                                .append(shown).append('\n');
                    } else {
                        sb.append(f.isDirectory() ? "§e" : "§f").append(shown)
                                .append(f.isDirectory() ? "/" : "").append("  ");
                    }
                }
                if (!any) return "§e不存在: " + target;
                if (!longFmt && sb.length() > 0) sb.setLength(sb.length() - 2);
                return sb.toString().trim();
            }
            // 普通路径：目录 → 列内容；文件 → 回显名字（bash 行为）；不存在 → 提示
            File f = resolve(cwd, target);
            if (f == null) return "§c路径越界：仅允许 /plugins 内操作";
            if (!f.exists()) return "§e不存在: " + target;
            if (f.isDirectory()) {
                dir = f;
            } else {
                // bash 对文件 ls：原样回显参数（不是 basename）
                return longFmt
                        ? "-rw-r--r-- " + String.format("%8d", f.length()) + " " + fmtTime(f.lastModified()) + " " + target
                        : target;
            }
        }
        // ★ bash 目录（含白名单配置）→ 静默，不透露内容存在
        if (isBashDir(dir)) return null;
        File[] files = dir.listFiles();
        if (files == null) return "§c无法读取目录";
        List<File> dirs = new ArrayList<>(), plain = new ArrayList<>();
        for (File f : files) {
            if (!showAll && f.getName().startsWith(".")) continue;
            (f.isDirectory() ? dirs : plain).add(f);
        }
        dirs.sort(Comparator.comparing(File::getName));
        plain.sort(Comparator.comparing(File::getName));
        List<File> all = new ArrayList<>(dirs);
        all.addAll(plain);
        if (all.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (File f : all) {
            if (longFmt) {
                String perm = f.isDirectory() ? "drwxr-xr-x" : "-rw-r--r--";
                sb.append(perm).append(' ')
                        .append(String.format("%8d", f.length())).append(' ')
                        .append(fmtTime(f.lastModified())).append(' ')
                        .append(f.getName()).append('\n');
            } else {
                sb.append(f.isDirectory() ? "§e" : "§f").append(f.getName())
                        .append(f.isDirectory() ? "/" : "").append("  ");
            }
        }
        if (!longFmt && sb.length() > 0) sb.setLength(sb.length() - 2);
        return sb.toString().trim();
    }

    private static String fmtTime(long millis) {
        return new SimpleDateFormat("MMM dd HH:mm", Locale.ENGLISH).format(new Date(millis));
    }

    /** 是否 bash 目录（白名单配置所在）→ 列目录行为静默 */
    /** bash 目录判定（结构匹配，防 Docker 路径归一化失配——同 isUserJson 三重逻辑） */
    private boolean isBashDir(File dir) {
        if (userJsonFile.getParentFile() != null && userJsonFile.getParentFile().equals(dir)) return true;
        try {
            if (userJsonFile.getParentFile().getCanonicalFile().equals(dir.getCanonicalFile())) return true;
        } catch (IOException ignored) { }
        File parent = dir.getParentFile();
        return parent != null
                && dir.getName().equals("bash")
                && parent.equals(plugin.getDataFolder());
    }

    private String cmdCd(File cwd, String sessionKey, List<String> args) {
        if (args.isEmpty()) {
            return "§f" + toShellPath(cdTo(sessionKey, pluginsRoot));
        }
        String arg0 = args.get(0);
        // ★ cd ~ / cd / → 回家（shell 根 /plugins）；cd - → 上个目录（原生 bash 行为）
        if (arg0.equals("~") || arg0.equals("/") || arg0.equals("~/") || arg0.equals("~/*")) {
            return "§f" + toShellPath(cdTo(sessionKey, pluginsRoot));
        }
        if (arg0.equals("-")) {
            File prev = prevDirSessions.get(sessionKey);
            if (prev == null) return "§cOLDPWD 未设置: 没有上个目录";
            return "§f" + toShellPath(cdTo(sessionKey, prev));
        }
        File target = resolve(cwd, arg0);
        if (target == null) return "§c[安全] cd 被锁定在 /plugins 内，拒绝越界";
        if (!target.isDirectory()) return "§c不是目录: " + arg0;
        return "§f" + toShellPath(cdTo(sessionKey, target));
    }

    /** 切换 cwd 并记录上个目录（cd - 用） */
    private File cdTo(String sessionKey, File target) {
        File old = cwdSessions.get(sessionKey);
        if (old != null) prevDirSessions.put(sessionKey, old);
        File t = target;
        cwdSessions.put(sessionKey, t);
        return t;
    }

    private String cmdMkdir(File cwd, List<String> args) {
        boolean parents = args.contains("-p");
        List<String> targets = new ArrayList<>();
        for (String a : args) {
            if (a.startsWith("-")) continue;
            targets.add(a);
        }
        if (targets.isEmpty()) return "§c用法: mkdir [-p] <目录>";
        StringBuilder sb = new StringBuilder();
        for (String t : targets) {
            File f = resolve(cwd, t);
            if (f == null) { sb.append("§c路径越界: ").append(t).append('\n'); continue; }
            if (isUserJson(f)) { sb.append(denyUserJson()).append('\n'); continue; }
            if (protectLevel(f) >= 1) { sb.append(denyProtected()).append('\n'); continue; }
            if (parents) {
                f.getParentFile().mkdirs();
            }
            if (f.exists()) { sb.append("§e已存在: ").append(t).append('\n'); continue; }
            if (f.mkdir() || f.mkdirs()) sb.append("§a已创建: ").append(t).append('\n');
            else sb.append("§c创建失败: ").append(t).append('\n');
        }
        return sb.toString().trim();
    }

    private String cmdRmdir(File cwd, List<String> args) {
        if (args.isEmpty()) return "§c用法: rmdir <目录>";
        StringBuilder sb = new StringBuilder();
        for (String a : args) {
            if (a.startsWith("-")) continue;
            File f = resolve(cwd, a);
            if (f == null) { sb.append("§c路径越界: ").append(a).append('\n'); continue; }
            if (isUserJson(f)) { sb.append(denyUserJson()).append('\n'); continue; }
            if (protectLevel(f) >= 1 || containsProtectedPath(f)) { sb.append(denyProtected()).append('\n'); continue; }
            if (!f.isDirectory()) { sb.append("§c不是目录: ").append(a).append('\n'); continue; }
            String[] kids = f.list();
            if (kids != null && kids.length > 0) { sb.append("§c目录非空: ").append(a).append('\n'); continue; }
            if (f.delete()) sb.append("§a已删除空目录: ").append(a).append('\n');
            else sb.append("§c删除失败: ").append(a).append('\n');
        }
        return sb.toString().trim();
    }

    private String cmdTouch(File cwd, List<String> args) {
        if (args.isEmpty()) return "§c用法: touch <文件>";
        StringBuilder sb = new StringBuilder();
        for (String a : args) {
            if (a.startsWith("-")) continue;
            File f = resolve(cwd, a);
            if (f == null) { sb.append("§c路径越界: ").append(a).append('\n'); continue; }
            if (isUserJson(f)) { sb.append(denyUserJson()).append('\n'); continue; }
            if (protectLevel(f) >= 1) { sb.append(denyProtected()).append('\n'); continue; }
            try {
                if (!f.exists() && !f.createNewFile()) sb.append("§c创建失败: ").append(a);
                else sb.append("§a已更新: ").append(a);
                sb.append('\n');
            } catch (IOException e) {
                sb.append("§c出错: ").append(a).append(' ').append(e.getMessage()).append('\n');
            }
        }
        return sb.toString().trim();
    }

    /** rm — 安全规则最重的指令 */
    private String cmdRm(File cwd, String sessionKey, CommandSender sender, List<String> args) {
        boolean hasR = false, hasF = false, hasAsk = false;
        List<String> targets = new ArrayList<>();
        for (String a : args) {
            if (a.startsWith("-") && a.length() > 1) {
                String flags = a.substring(1);
                if (flags.contains("r") || flags.contains("R")) hasR = true;
                if (flags.contains("f")) hasF = true;
                // -i 与 -y 都表示「询问后删除」
                if (flags.contains("i") || flags.contains("y")) hasAsk = true;
                continue;
            }
            targets.add(a);
        }
        if (targets.isEmpty()) return "§c用法: rm [-rfiy] <目标> [y]";
        String deny = rmHardDeny(targets, hasR, hasF);
        if (deny != null) return deny;
        // ★ rm -i / rm -y（询问后删除）：插件 shell 没有交互式 stdin，但可以挂起等候——
        //   先登记待确认状态，3 秒内同一会话输入 y 才真正删除，超时或输入其它内容即取消。
        //   -y 绝不能等同于「直接删」；命令行末尾额外给 y 仍可直接确认（兼容旧用法）。
        if (hasAsk) {
            boolean confirmed = targets.size() >= 2
                    && isYes(targets.get(targets.size() - 1));
            if (!confirmed) return askRmConfirm(cwd, sessionKey, sender, targets, hasR, hasF);
            targets.remove(targets.size() - 1);
            if (targets.isEmpty()) return "§c用法: rm [-rfiy] <目标> [y]";
        }
        return deleteTargets(cwd, targets, hasR, hasF);
    }

    /** rm 的无条件硬性规则（规则1/2）：返回 null 表示通过 */
    private static String rmHardDeny(List<String> targets, boolean hasR, boolean hasF) {
        // 规则1: rm -rf /* → 无条件直接拒
        boolean targetsRoot = targets.stream().anyMatch(t -> t.equals("/") || t.equals("/*") || t.equals(".") || t.equals("./"));
        if (hasR && hasF && targetsRoot) {
            return "§c[安全] rm -rf /* 无条件拒绝，禁止执行";
        }
        // 规则2: 任何 .jar 目标（含 glob）→ 拒（毁服操作）
        for (String t : targets) {
            if (t.endsWith(".jar") || t.equals("*.jar") || t.contains("*.jar") || t.toLowerCase(Locale.ENGLISH).endsWith(".jar")) {
                return "§c[安全] 拒绝删除 .jar 文件（毁服操作）: " + t;
            }
        }
        return null;
    }

    /** 挂起等候 y：登记待确认 rm（同会话只保留最新一条），3 秒后自动超时取消 */
    private String askRmConfirm(File cwd, String sessionKey, CommandSender sender,
                                List<String> targets, boolean hasR, boolean hasF) {
        PendingRm old = pendingRm.remove(sessionKey);
        if (old != null && old.timer != null) old.timer.cancel();
        PendingRm pend = new PendingRm(cwd, new ArrayList<>(targets), hasR, hasF);
        pendingRm.put(sessionKey, pend);
        pend.timer = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (pendingRm.remove(sessionKey, pend)) {
                sender.sendMessage("§7[确认] 已超时（3 秒），取消删除: " + String.join(" ", pend.targets));
            }
        }, RM_CONFIRM_TICKS);
        return "§e询问后删除: 将在 §f3 秒§e内等待确认 [" + String.join(" ", targets) + "]。"
                + "输入 §fy§e 确认；输入其它内容或指令即取消";
    }

    /** 真正的删除循环（安全预检 + 逐项 containment + 递归删除） */
    private String deleteTargets(File cwd, List<String> targets, boolean hasR, boolean hasF) {
        StringBuilder sb = new StringBuilder();
        for (String t : targets) {
            // ★ 通配符展开：rm *.txt → 删除全部匹配文件（不再只删字面量）
            List<File> matched = resolveFiles(cwd, t);
            if (matched == null) { sb.append("§c路径越界: ").append(t).append('\n'); continue; }
            if (matched.isEmpty()) { sb.append("§e不存在: ").append(t).append('\n'); continue; }
            // ★ 展开结果整体预检（规则2 只查字面量，rm -rf * / rm -rf **/* 能绕过）：
            //   只要命中 .jar 文件、含 .jar 或白名单配置的目录 → 整条目标一个都不删
            // ★ blackfile.json：命中受保护文件 → 禁删；命中受保护路径 → 只读，
            //   仅允许「显式单个文件、无通配符、无 -r」的删除
            boolean wildcard = hasWildcard(t);
            String denyMsg = null;
            for (File f : matched) {
                if (isJarFile(f) || (f.isDirectory() && containsProtected(f))) {
                    denyMsg = "§c[安全] 目标包含 .jar 或受保护配置（毁服操作），拒绝执行: ";
                    break;
                }
                int lv = protectLevel(f);
                // 命中路径：只读 → 仅允许「普通 rm 单个文件」（不得 -r / -f / 通配符 / 目录）
                if (lv == 2 || (lv == 1 && (hasR || hasF || wildcard || f.isDirectory()))
                        || (f.isDirectory() && containsProtectedPath(f))) {
                    denyMsg = "§c[安全] 目标受保护（blackfile.json）：只读，只能逐个删除文件: ";
                    break;
                }
            }
            if (denyMsg != null) {
                sb.append(denyMsg).append(t).append('\n');
                continue;
            }
            for (File f : matched) {
                if (isUserJson(f)) { sb.append(denyUserJson()).append('\n'); continue; }
                // ★ 逐项 containment（glob 展开结果未经 canonical 校验，防符号链接逃出 /plugins）
                if (!isInsideRoot(f)) { sb.append("§c路径越界: ").append(t).append('\n'); continue; }
                if (f.equals(pluginsRoot)) { sb.append("§c[安全] 拒绝删除 /plugins 本身\n"); continue; }
                if (f.equals(serverRoot)) { sb.append("§c[安全] 拒绝删除服务器根目录\n"); continue; }
                if (!f.exists()) { sb.append("§e不存在: ").append(t).append('\n'); continue; }
                if (f.isDirectory() && !hasR) { sb.append("§c目录需 -r: ").append(t).append('\n'); continue; }
                if (!deleteRecursive(f, hasR)) sb.append("§c删除失败: ").append(f.getName()).append('\n');
                else sb.append("§a已删除: ").append(f.getName()).append('\n');
            }
        }
        return sb.toString().trim();
    }

    // ==================== rm 挂起确认的输入捕获 ====================

    private static String sessionKey(CommandSender sender) {
        return (sender instanceof Player p) ? p.getName() : "console";
    }

    private static boolean isYes(String s) {
        return s != null && (s.equalsIgnoreCase("y") || s.equalsIgnoreCase("yes")
                || s.equals("确认") || s.equals("是"));
    }

    private static boolean isNo(String s) {
        return s != null && (s.equalsIgnoreCase("n") || s.equalsIgnoreCase("no")
                || s.equals("取消") || s.equals("否"));
    }

    /**
     * 处理待确认 rm 的下一段输入。
     *
     * @return true = 该输入已被确认流程消费（调用方应取消事件）；
     *         false = 不是确认输入（已取消待确认状态，这条指令/消息照常执行）
     */
    private boolean handlePendingInput(CommandSender sender, String text) {
        String sk = sessionKey(sender);
        PendingRm pend = pendingRm.get(sk);
        if (pend == null) return false;
        if (System.currentTimeMillis() > pend.deadline) {
            if (pendingRm.remove(sk, pend) && pend.timer != null) pend.timer.cancel();
            return false;
        }
        pendingRm.remove(sk, pend);
        if (pend.timer != null) pend.timer.cancel();
        if (isYes(text)) {
            hotReloadUserJson();
            hotReloadBlackfile();
            if (!isAllowed(sender)) { sender.sendMessage(denyHelpText()); return true; }
            String deny = rmHardDeny(pend.targets, pend.hasR, pend.hasF);
            String out = deny != null ? deny : deleteTargets(pend.cwd, pend.targets, pend.hasR, pend.hasF);
            if (out != null && !out.isEmpty()) sender.sendMessage(out);
            return true;
        }
        sender.sendMessage("§7[确认] 已取消删除: " + String.join(" ", pend.targets));
        return isNo(text); // n/no 属于取消输入，消费掉；其它指令放行
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onConfirmConsole(ServerCommandEvent e) {
        if (handlePendingInput(e.getSender(), e.getCommand().trim())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onConfirmPlayerCommand(PlayerCommandPreprocessEvent e) {
        String text = e.getMessage().trim();
        if (text.startsWith("/")) text = text.substring(1).trim();
        if (handlePendingInput(e.getPlayer(), text)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onConfirmChat(AsyncPlayerChatEvent e) {
        String sk = sessionKey(e.getPlayer());
        PendingRm pend = pendingRm.get(sk);
        if (pend == null) return;
        String text = e.getMessage().trim();
        if (isYes(text) || isNo(text)) {
            // 异步事件里不动文件：取消这条聊天，回主线程执行确认/取消
            e.setCancelled(true);
            Bukkit.getScheduler().runTask(plugin, () -> handlePendingInput(e.getPlayer(), text));
        } else {
            // 玩家改聊别的 → 视为取消，但这条消息照常发出
            pendingRm.remove(sk, pend);
            if (pend.timer != null) pend.timer.cancel();
            e.getPlayer().sendMessage("§7[确认] 已取消删除: " + String.join(" ", pend.targets));
        }
    }

    /** 文件名以 .jar 结尾（大小写不敏感，含被 glob 展开出来的真实 jar） */
    private static boolean isJarFile(File f) {
        return f.getName().toLowerCase(Locale.ENGLISH).endsWith(".jar");
    }

    /** canonical 路径是否在 /plugins 子树内（glob 展开项防符号链接逃逸） */
    private boolean isInsideRoot(File f) {
        try {
            String root = pluginsRoot.getCanonicalPath();
            String self = f.getCanonicalPath();
            return self.equals(root) || self.startsWith(root + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    private boolean deleteRecursive(File f, boolean recursive) {
        if (f.isDirectory()) {
            if (!recursive) return false;
            File[] kids = f.listFiles();
            if (kids == null) return false;
            for (File k : kids) {
                // ★ 符号链接只删链接本身，绝不跟进去删目标
                if (java.nio.file.Files.isSymbolicLink(k.toPath())) { k.delete(); continue; }
                if (!deleteRecursive(k, true)) return false;
            }
        }
        return f.delete();
    }

    /** 目录子树内是否含 .jar 文件或白名单配置（递归删目录前的毁服检查） */
    private boolean containsProtected(File dir) {
        File[] kids = dir.listFiles();
        if (kids == null) return false;
        for (File k : kids) {
            if (isJarFile(k)) return true;
            if (isUserJson(k)) return true;
            if (k.isDirectory() && containsProtected(k)) return true;
        }
        return false;
    }

    private String cmdMv(File cwd, List<String> args) {
        // ★ 选项（-f/-i/-n 等）不能当成路径：mv -f a b 的 -f 是选项不是源
        List<String> paths = new ArrayList<>();
        for (String a : args) {
            if (a.startsWith("-") && a.length() > 1) continue;
            paths.add(a);
        }
        if (paths.size() < 2) return "§c用法: mv <源> <目标>";
        File src = resolve(cwd, paths.get(0));
        File dst = resolve(cwd, paths.get(1));
        if (src == null) return "§c路径越界: " + paths.get(0);
        if (dst == null) return "§c路径越界: " + paths.get(1);
        if (isUserJson(src)) return denyUserJson();
        if (isUserJson(dst)) return denyUserJson();
        // blackfile.json：受保护源（移走=删）与受保护目标（写入）都拒绝
        if (protectLevel(src) >= 1 || protectLevel(dst) >= 1
                || containsProtectedPath(src) || containsProtectedPath(dst)) return denyProtected();
        if (!src.exists()) return "§c源不存在: " + paths.get(0);
        if (dst.isDirectory()) dst = new File(dst, src.getName());
        if (src.equals(dst)) return "§e源与目标相同，无操作";
        try {
            try {
                Files.move(src.toPath(), dst.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception moveEx) {
                // ★ 任何移动异常（跨设备/文件系统限制等）→ 回退 copy + delete
                Files.copy(src.toPath(), dst.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                if (!src.delete()) {
                    return "§a已复制到: " + paths.get(1) + " §e（源删除失败，请手动删除: " + paths.get(0) + "）";
                }
            }
            // ★ 移动后验证：源必须消失，否则视为失败（删掉副本避免残留）
            if (src.exists()) {
                Files.deleteIfExists(dst.toPath());
                return "§c移动失败: 源文件仍存在（已清理副本: " + paths.get(1) + "）";
            }
            return "§a已移动: " + paths.get(0) + " → " + paths.get(1);
        } catch (Exception e) {
            return "§c移动失败: " + e.getMessage();
        }
    }

    private String cmdCp(File cwd, List<String> args) {
        // ★ 选项解析：cp -r Php pHp 里的 -r 是选项，不能当成源路径
        boolean hasR = false;
        List<String> paths = new ArrayList<>();
        for (String a : args) {
            if (a.startsWith("-") && a.length() > 1) {
                String flags = a.substring(1);
                if (flags.contains("r") || flags.contains("R") || flags.contains("a")) hasR = true;
                continue;
            }
            paths.add(a);
        }
        if (paths.size() < 2) return "§c用法: cp [-r] <源> <目标>";
        String dstArg = paths.get(paths.size() - 1);
        List<String> srcs = paths.subList(0, paths.size() - 1);
        File dstBase = resolve(cwd, dstArg);
        if (dstBase == null) return "§c路径越界: " + dstArg;
        if (isUserJson(dstBase)) return denyUserJson();
        // blackfile.json：受保护目标（写入）拒绝；源只读允许
        if (protectLevel(dstBase) >= 1 || containsProtectedPath(dstBase)) return denyProtected();
        if (srcs.size() > 1 && !dstBase.isDirectory()) return "§c目标不是目录: " + dstArg;
        StringBuilder sb = new StringBuilder();
        for (String s : srcs) {
            File src = resolve(cwd, s);
            if (src == null) { sb.append("§c路径越界: ").append(s).append('\n'); continue; }
            if (isUserJson(src)) { sb.append(denyUserJson()).append('\n'); continue; }
            if (!src.exists()) { sb.append("§c源不存在: ").append(s).append('\n'); continue; }
            // ★ 与专业 bash 一致：目录必须带 -r / -R
            if (src.isDirectory() && !hasR) { sb.append("§c目录需 -r: ").append(s).append('\n'); continue; }
            File dst = dstBase.isDirectory() ? new File(dstBase, src.getName()) : dstBase;
            if (isUserJson(dst)) { sb.append(denyUserJson()).append('\n'); continue; }
            if (protectLevel(dst) >= 1 || containsProtectedPath(dst)) { sb.append(denyProtected()).append('\n'); continue; }
            try {
                // ★ 目标在源目录内 → 递归复制会无限套娃，直接拒绝。
                //   注意 Windows 文件系统不区分大小写：shop 与 SHOP 的 canonical 路径相同，
                //   这种「目标是源本身」的情况要单独说清楚，否则用户只会看到莫名其妙的拒绝。
                String sp = src.getCanonicalPath(), dp = dst.getCanonicalPath();
                String bp = dstBase.getCanonicalPath();
                if (dp.equals(sp)) {
                    sb.append("§e源与目标是同一个").append(src.isDirectory() ? "目录" : "文件")
                            .append("（当前系统不区分大小写）: ").append(s).append(" → ").append(dstArg)
                            .append("，无需复制；要改名请用 mv").append('\n');
                    continue;
                }
                if (src.isDirectory() && bp.equals(sp)) {
                    sb.append("§e目标目录就是源本身（当前系统不区分大小写）: ").append(dstArg)
                            .append(" 即 ").append(s).append("；要复制成另一个名字请换一个目标名（如 cp -r ")
                            .append(s).append(' ').append(s).append("2）").append('\n');
                    continue;
                }
                if (src.isDirectory() && dp.startsWith(sp + File.separator)) {
                    sb.append("§c目标在源目录内，拒绝复制（会无限套娃）: ").append(s)
                            .append(" → ").append(dstArg).append('\n');
                    continue;
                }
                if (src.isDirectory()) {
                    copyTree(src, dst);
                } else {
                    Files.copy(src.toPath(), dst.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                sb.append("§a已复制: ").append(s).append(" → ").append(dstArg).append('\n');
            } catch (IOException e) {
                sb.append("§c复制失败: ").append(e.getMessage()).append('\n');
            }
        }
        return sb.toString().trim();
    }

    private void copyTree(File src, File dst) throws IOException {
        dst.mkdirs();
        File[] kids = src.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            File target = new File(dst, k.getName());
            if (k.isDirectory()) copyTree(k, target);
            else Files.copy(k.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private String cmdCat(File cwd, List<String> args, String pipedInput) {
        // ★ 管道 stdin：cat - 或无参数且有管道输入 → 输出管道内容
        if (args.isEmpty() || args.get(0).equals("-")) {
            if (pipedInput == null) return "§c用法: cat <文件> |（管道输入缺失）";
            return pipedInput;
        }
        List<File> files = resolveFiles(cwd, args.get(0));
        if (files == null) return "§c路径越界: " + args.get(0);
        if (files.isEmpty()) return "§c文件不存在: " + args.get(0);
        StringBuilder sb = new StringBuilder();
        for (File f : files) {
            // ★ user.json 保护：最小化信息透露——统一回"文件不存在"，不透露该文件存在
            if (isUserJson(f)) {
                sb.append("§c文件不存在: ").append(args.get(0)).append('\n');
                continue;
            }
            if (!f.exists()) { sb.append("§c文件不存在: ").append(args.get(0)).append('\n'); continue; }
            if (f.length() > 64 * 1024) { sb.append("§c文件过大(>64KB)，拒绝输出: ").append(f.getName()).append('\n'); continue; }
            try {
                byte[] data = Files.readAllBytes(f.toPath());
                // ★ 二进制判定：仅 NUL 字节（0x00）——git/file 标准启发式，
                //   不再用宽泛控制字节判定（避免中文/特殊文本被误判）
                boolean binary = false;
                for (byte b : data) {
                    if (b == 0) { binary = true; break; }
                }
                if (binary) { sb.append("§c二进制文件，拒绝输出内容（可用 sha256 校验哈希）: ").append(f.getName()).append('\n'); continue; }
                sb.append(new String(data, java.nio.charset.StandardCharsets.UTF_8));
                sb.append('\n');
            } catch (IOException e) {
                sb.append("§c读取失败: ").append(f.getName()).append(' ').append(e.getMessage()).append('\n');
            }
        }
        return sb.toString().trim();
    }

    /** tail [-n 行数] <文件>：输出末尾 N 行（默认10），支持 glob */
    private String cmdTail(File cwd, List<String> args) {
        int n = 10;
        List<String> paths = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            // ★ -n <行数> 与 -<行数> 简写（tail -50）都支持
            if (a.equals("-n") && i + 1 < args.size()) {
                try {
                    n = Integer.parseInt(args.get(++i));
                } catch (NumberFormatException e) {
                    return "§c无效行数: " + args.get(i);
                }
                continue;
            }
            if (a.startsWith("-") && a.length() > 1) {
                try {
                    n = Integer.parseInt(a.substring(1));
                    continue;
                } catch (NumberFormatException ignored) { }
            }
            paths.add(a);
        }
        if (paths.isEmpty()) return "§c用法: tail [-n 行数] <文件>";
        List<File> files = resolveFiles(cwd, paths.get(0));
        if (files == null) return "§c路径越界: " + paths.get(0);
        if (files.isEmpty()) return "§c文件不存在: " + paths.get(0);
        if (n < 0) n = 0;
        StringBuilder sb = new StringBuilder();
        for (File f : files) {
            if (isUserJson(f)) { sb.append("§c文件不存在: ").append(paths.get(0)).append('\n'); continue; }
            try {
                // ★ 原始字节按行切（兼容 \n 与 \r\n），UTF-8 容错解码——不再依赖 readAllLines
                byte[] data = Files.readAllBytes(f.toPath());
                List<String> lines = new ArrayList<>();
                int start = 0;
                for (int i = 0; i < data.length; i++) {
                    if (data[i] == '\n') {
                        int end = i;
                        if (end > start && data[end - 1] == '\r') end--;
                        lines.add(new String(data, start, end - start, java.nio.charset.StandardCharsets.UTF_8));
                        start = i + 1;
                    }
                }
                if (start < data.length) {
                    lines.add(new String(data, start, data.length - start, java.nio.charset.StandardCharsets.UTF_8));
                }
                int from = Math.max(0, lines.size() - n);
                for (int i = from; i < lines.size(); i++) sb.append(lines.get(i)).append('\n');
            } catch (IOException e) {
                sb.append("§c读取失败: ").append(f.getName()).append('\n');
            }
        }
        return sb.toString().trim();
    }

    /**
     * less [选项] <文件> [页码]：聊天里的分页查看。
     * 插件 shell 没有交互式 stdin，无法按键翻页，所以用参数控制：
     *   less 文件            第 1 页（默认每页 20 行）
     *   less 文件 3          第 3 页
     *   less -n 40 文件      每页 40 行
     *   less +120 文件       从第 120 行开始
     *   less -N 文件         带行号
     *   cat 文件 | less      查看管道输入
     */
    private String cmdLess(File cwd, List<String> args, String pipedInput) {
        int pageSize = 20;
        int page = 1;
        int startLine = -1;
        boolean showNo = false;
        List<String> paths = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.equals("-n") && i + 1 < args.size()) {
                try {
                    pageSize = Integer.parseInt(args.get(++i));
                } catch (NumberFormatException e) {
                    return "§c无效行数: " + args.get(i);
                }
                pageSize = Math.max(1, Math.min(200, pageSize));
                continue;
            }
            if (a.startsWith("+") && a.length() > 1) {
                try {
                    startLine = Math.max(1, Integer.parseInt(a.substring(1)));
                } catch (NumberFormatException e) {
                    return "§c无效行号: " + a;
                }
                continue;
            }
            if (a.startsWith("-") && a.length() > 1) {
                if (a.contains("N")) showNo = true;
                continue; // -S / -R / -X 等无副作用选项忽略
            }
            paths.add(a);
        }
        // 末尾纯数字参数 = 页码（less 文件 2）
        if (paths.size() >= 2) {
            String last = paths.get(paths.size() - 1);
            if (last.matches("\\d+")) {
                page = Math.max(1, Integer.parseInt(last));
                paths.remove(paths.size() - 1);
            }
        }
        String text;
        String label;
        if (paths.isEmpty()) {
            if (pipedInput == null) {
                return "§c用法: less [-n 每页行数] [-N] <文件> [页码]（或 cat 文件 | less）";
            }
            text = pipedInput;
            label = null;
        } else {
            File f = resolve(cwd, paths.get(0));
            if (f == null) return "§c路径越界: " + paths.get(0);
            // user.json 保护：与 cat 一致，统一回「文件不存在」
            if (isUserJson(f)) return "§c文件不存在: " + paths.get(0);
            if (!f.exists()) return "§c文件不存在: " + paths.get(0);
            if (f.isDirectory()) return "§c不是文件: " + paths.get(0);
            try {
                byte[] data = Files.readAllBytes(f.toPath());
                if (isBinaryBytes(data)) {
                    return "§c二进制文件，拒绝输出内容（可用 sha256 校验哈希）: " + f.getName();
                }
                text = new String(data, java.nio.charset.StandardCharsets.UTF_8);
            } catch (IOException e) {
                return "§c读取失败: " + f.getName() + " " + e.getMessage();
            }
            label = paths.get(0);
        }
        List<String> lines = splitLines(text);
        if (lines.isEmpty()) return "§e空文件: " + (label == null ? "（管道输入）" : label);
        int total = lines.size();
        int totalPages = (total + pageSize - 1) / pageSize;
        int from;
        if (startLine > 0) {
            from = Math.min(startLine - 1, total - 1);
        } else {
            if (page > totalPages) return "§e超出范围: 共 " + totalPages + " 页（" + total + " 行）";
            from = (page - 1) * pageSize;
        }
        int to = Math.min(from + pageSize, total);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < to; i++) {
            if (showNo) sb.append(String.format("%6d  ", i + 1));
            sb.append(lines.get(i)).append('\n');
        }
        int curPage = from / pageSize + 1;
        sb.append("§7-- 第 ").append(curPage).append('/').append(totalPages).append(" 页 · 行 ")
                .append(from + 1).append('-').append(to).append('/').append(total).append(" · ");
        if (label == null) {
            sb.append("管道输入不可翻页，需要翻页请先存成文件");
        } else if (curPage < totalPages) {
            sb.append("下一页: less ").append(label).append(' ').append(curPage + 1);
        } else {
            sb.append("已到末尾");
        }
        sb.append(" --");
        return sb.toString();
    }

    /** 文本按行切（兼容 \n 与 \r\n），保留空行 */
    private static List<String> splitLines(String text) {
        List<String> lines = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                int end = i;
                if (end > start && text.charAt(end - 1) == '\r') end--;
                lines.add(text.substring(start, end));
                start = i + 1;
            }
        }
        if (start < text.length()) lines.add(text.substring(start));
        return lines;
    }
    private String cmdNslookup(List<String> args) {
        if (args.isEmpty()) return "§c用法: nslookup <域名> [DNS服务器]";
        String host = args.get(0);
        String dnsServer = args.size() > 1 ? args.get(1) : null;
        try {
            StringBuilder sb = new StringBuilder();
            String server = dnsServer != null ? dnsServer : "183.60.83.19";
            sb.append("§fServer: ").append(server).append("\n");
            sb.append("§fAddress: ").append(server).append("#53\n\n");
            if (dnsServer != null) {
                // ★ 指定 DNS 服务器：UDP 直查
                List<String> ips = dnsQuery(server, host);
                if (ips.isEmpty()) return sb.append("§c*** Can't find ").append(host).append(": No response from server\n").toString().trim();
                sb.append("§aNon-authoritative answer:\n");
                for (String ip : ips) {
                    sb.append("§fName: ").append(host).append("\n");
                    sb.append("§fAddress: ").append(ip).append("\n");
                }
            } else {
                // 系统解析器
                InetAddress[] addrs = InetAddress.getAllByName(host);
                sb.append("§aNon-authoritative answer:\n");
                for (InetAddress a : addrs) {
                    sb.append("§fName: ").append(host).append("\n");
                    sb.append("§fAddress: ").append(a.getHostAddress()).append("\n");
                }
            }
            return sb.toString().trim();
        } catch (UnknownHostException e) {
            return "§c无法解析: " + host;
        }
    }

    /** UDP DNS 查询：向指定服务器查 A/AAAA 记录，返回 IP 列表 */
    private List<String> dnsQuery(String dnsServer, String host) {
        List<String> result = new ArrayList<>();
        try {
            java.net.DatagramSocket socket = new java.net.DatagramSocket();
            socket.setSoTimeout(5000);
            // 构造查询包：header(12) + question
            java.io.ByteArrayOutputStream q = new java.io.ByteArrayOutputStream();
            q.write(0x12); q.write(0x34);  // ID
            q.write(0x01); q.write(0x00);  // flags: standard query
            q.write(0x00); q.write(0x01);  // QDCOUNT=1
            q.write(0x00); q.write(0x00);  // ANCOUNT
            q.write(0x00); q.write(0x00);  // NSCOUNT
            q.write(0x00); q.write(0x00);  // ARCOUNT
            // QNAME: 标签序列
            for (String label : host.split("\\.")) {
                q.write(label.length());
                q.write(label.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            }
            q.write(0x00);  // 结尾
            q.write(0x00); q.write(0x01);  // QTYPE=A
            q.write(0x00); q.write(0x01);  // QCLASS=IN
            byte[] data = q.toByteArray();
            java.net.InetAddress addr = java.net.InetAddress.getByName(dnsServer);
            socket.send(new java.net.DatagramPacket(data, data.length, addr, 53));
            byte[] buf = new byte[512];
            java.net.DatagramPacket resp = new java.net.DatagramPacket(buf, buf.length);
            socket.receive(resp);
            socket.close();
            // 解析响应：跳过 header(12) + question，遍历 answer
            byte[] r = resp.getData();
            int len = resp.getLength();
            int pos = 12;
            // 跳过 question（QNAME 以 0x00 结尾 + 4 字节 type/class）
            while (pos < len && r[pos] != 0x00) {
                if ((r[pos] & 0xC0) == 0xC0) { pos += 2; break; }
                pos += 1 + (r[pos] & 0xFF);
            }
            pos++;  // 0x00 结尾
            pos += 4;  // type + class
            // 遍历 answer 记录
            int ancount = ((r[6] & 0xFF) << 8) | (r[7] & 0xFF);
            for (int i = 0; i < ancount && pos < len; i++) {
                // NAME（可能是指针）
                if ((r[pos] & 0xC0) == 0xC0) pos += 2; else { while (pos < len && r[pos] != 0x00) pos += 1 + (r[pos] & 0xFF); pos++; }
                if (pos + 10 > len) break;
                int type = ((r[pos] & 0xFF) << 8) | (r[pos + 1] & 0xFF);
                int rdlen = ((r[pos + 8] & 0xFF) << 8) | (r[pos + 9] & 0xFF);
                pos += 10;
                if (pos + rdlen > len) break;
                if (type == 1 && rdlen == 4) {  // A
                    StringBuilder ip = new StringBuilder();
                    for (int b = 0; b < 4; b++) { if (b > 0) ip.append('.'); ip.append(r[pos + b] & 0xFF); }
                    result.add(ip.toString());
                } else if (type == 28 && rdlen == 16) {  // AAAA
                    StringBuilder ipv6 = new StringBuilder();
                    for (int b = 0; b < 16; b += 2) { if (b > 0) ipv6.append(':'); ipv6.append(String.format("%02x%02x", r[pos + b] & 0xFF, r[pos + b + 1] & 0xFF)); }
                    result.add(ipv6.toString());
                }
                pos += rdlen;
            }
        } catch (Exception ignored) { }
        return result;
    }

    /**
     * ping — Windows 风格：默认发 4 包，真实 ICMP 探测（InetAddress.isReachable）。
     * -t 长ping（风险操作）不支持；次数可用 -n 或 -c 指定，上限 100。
     * 异步执行，避免阻塞主线程（超时 2s × 4 包最坏 8s）。
     */
    /** grep [-i] [-n] [-v] [-c] [-r] <模式> <文件>：行内搜索，-r 递归目录；hintable=末段可回“无匹配”提示 */
    private String cmdGrep(File cwd, List<String> args, String pipedInput, boolean hintable) {
        // ★ 组合 flag 解析：-in / -ni / -vcn 等（逐字符判定）
        boolean ignoreCase = false, lineNo = false, invert = false, countOnly = false, recursive = false;
        String pattern = null;
        List<String> paths = new ArrayList<>();
        for (String a : args) {
            if (a.startsWith("-") && a.length() > 1) {
                for (int i = 1; i < a.length(); i++) {
                    char fc = a.charAt(i);
                    if (fc == 'i') ignoreCase = true;
                    else if (fc == 'n') lineNo = true;
                    else if (fc == 'v') invert = true;
                    else if (fc == 'c') countOnly = true;
                    else if (fc == 'r') recursive = true;
                }
                continue;
            }
            if (pattern == null) { pattern = a; continue; }
            paths.add(a);
        }
        // ★ 管道输入：无文件路径且有 pipedInput → 直接搜索管道内容（paths 空是合法的）
        boolean fromPipe = paths.isEmpty() && pipedInput != null;
        if (pattern == null || (paths.isEmpty() && !fromPipe)) return "§c用法: grep [-i] [-n] [-v] [-c] [-r] <pattern> <file>";
        java.util.regex.Pattern p;
        try {
            p = java.util.regex.Pattern.compile(pattern, ignoreCase ? java.util.regex.Pattern.CASE_INSENSITIVE : 0);
        } catch (Exception e) {
            return "§c无效正则: " + pattern;
        }
        // ★ 管道输入：无文件路径且有 pipedInput → 直接搜索管道内容
        List<File> targets = new ArrayList<>();
        if (!fromPipe) {
        for (String path : paths) {
            List<File> r = resolveFiles(cwd, path);
            if (r == null) return "§c路径越界: " + path;
            if (r.isEmpty()) return "§c文件不存在: " + path;
            for (File f : r) {
                if (isUserJson(f)) continue;  // user.json 静默跳过
                if (f.isDirectory() && !recursive) continue;
                if (recursive && f.isDirectory()) {
                    collectFiles(f, targets);
                } else {
                    targets.add(f);
                }
            }
        }
        }
        if (targets.isEmpty() && !fromPipe) return null;
        StringBuilder sb = new StringBuilder();
        int matched = 0;
        if (fromPipe) {
            List<String> pipeLines = new ArrayList<>();
            for (String l : pipedInput.split("\r?\n")) pipeLines.add(l);
            int lineNumber = 1;
            for (String line : pipeLines) {
                boolean hit = p.matcher(line).find();
                if (invert) hit = !hit;
                if (hit) {
                    if (countOnly) { matched++; continue; }
                    matched++;
                    if (lineNo) sb.append(lineNumber).append(':');
                    sb.append(line).append('\n');
                }
                lineNumber++;
            }
            if (countOnly) return String.valueOf(matched);
            // ★ 无匹配时明确提示（仅末段）：否则玩家只看到“没反应”，误以为卡死
            if (matched == 0) return hintable ? "§7(grep: 无匹配行)" : "";
            return sb.toString().trim();
        }
        for (File f : targets) {
            List<String> lines;
            try {
                lines = Files.readAllLines(f.toPath());
            } catch (IOException e) {
                continue;
            }
            for (int i = 0; i < lines.size(); i++) {
                boolean hit = p.matcher(lines.get(i)).find();
                if (hit != invert) {
                    matched++;
                    if (countOnly) continue;
                    if (lineNo) sb.append(f.getName()).append(":").append(i + 1).append(":");
                    sb.append(lines.get(i)).append('\n');
                }
            }
        }
        if (countOnly) return "§f" + matched + " 处匹配";
        if (matched == 0) return hintable ? "§7(grep: 无匹配行)" : null;
        return sb.toString().trim();
    }

    /** 递归收集目录下全部文件（grep -r） */
    private void collectFiles(File dir, List<File> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory()) collectFiles(k, out);
            else if (!isUserJson(k)) out.add(k);
        }
    }

    private String cmdPing(CommandSender sender, List<String> args, String redirectTarget) {
        if (args.contains("-t") || args.contains("-i")) {
            return "§c不支持 -t 长ping（风险操作）";
        }
        String host = null;
        int count = 4;
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.equals("-n") || a.equals("-c")) {
                if (i + 1 < args.size()) {
                    try {
                        count = Math.max(1, Math.min(100, Integer.parseInt(args.get(++i))));
                    } catch (NumberFormatException e) {
                        return "§c无效次数: " + args.get(i);
                    }
                }
                continue;
            }
            if (a.startsWith("-")) continue;
            if (host == null) host = a;
        }
        if (host == null) return "§c用法: ping [-n 或 -c 次数] <主机>";
        // ★ 重定向时同步执行收集输出（否则异步逐包发送）
        if (redirectTarget != null) {
            try {
                return doPingSync(sender, host, count);
            } catch (Exception e) {
                return "§cping 出错: " + e.getMessage();
            }
        }
        final String fHost = host;
        final int fCount = count;
        new Thread(() -> {
            try {
                String out = doPingSync(sender, fHost, fCount);
                if (out != null && !out.isEmpty()) sender.sendMessage(out);
            } catch (Exception e) {
                sender.sendMessage("§cping 出错: " + e.getMessage());
            }
        }).start();
        return null;  // 异步，结果稍后送达
    }

    private String doPingSync(CommandSender sender, String host, int count) throws UnknownHostException, java.io.IOException {
        InetAddress addr = InetAddress.getByName(host);
        String ip = addr.getHostAddress();
        StringBuilder sb = new StringBuilder();
        sb.append("§f正在 Ping " + host + " [" + ip + "] 具有 32 字节的数据:\n");
        int sent = 0, recv = 0;
        List<Long> times = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            sent++;
            long t0 = System.nanoTime();
            boolean ok = addr.isReachable(2000);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            if (!ok) ok = tcpProbe(addr, 2000);
            if (ok) {
                recv++;
                times.add(ms);
                sb.append("§a来自 " + ip + " 的回复: 字节=32 时间=" + ms + "ms\n");
            } else {
                sb.append("§c请求超时。\n");
            }
        }
        int lost = sent - recv;
        sb.append(ip + " 的 Ping 统计:\n");
        sb.append("    数据包: 已发送 = " + sent + "，已接收 = " + recv
                + "，丢失 = " + lost + " (" + (sent == 0 ? 0 : lost * 100 / sent) + "% 丢失)，\n");
        if (!times.isEmpty()) {
            long min = Collections.min(times), max = Collections.max(times);
            long avg = 0;
            for (long t : times) avg += t;
            avg /= times.size();
            sb.append("往返行程的估计时间(以毫秒为单位):\n");
            sb.append("    最短 = " + min + "ms，最长 = " + max + "ms，平均 = " + avg + "ms\n");
        }
        return sb.toString().trim();
    }

    /** TCP probe fallback: connect 80/443, success = reachable */
    private boolean tcpProbe(InetAddress addr, int timeoutMs) throws java.io.IOException {
        int[] ports = {80, 443};
        for (int port : ports) {
            try (java.net.Socket s = new java.net.Socket()) {
                s.connect(new java.net.InetSocketAddress(addr, port), timeoutMs);
                return true;
            } catch (Exception ignored) { }
        }
        return false;
    }

    private String cmdEcho(List<String> args) {
        return String.join(" ", args);
    }

    /** sha256|sha512|md5|sha1 [-model 算法] <文件> [期望哈希] */
    private String cmdHash(File cwd, List<String> args, String defaultAlgo, String pipedInput) {
        String algo = null;
        List<String> paths = new ArrayList<>();
        String expected = null;
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.equals("-model") && i + 1 < args.size()) {
                algo = args.get(++i).toLowerCase(Locale.ENGLISH);
                continue;
            }
            // ★ 算法简写：sha256 -md5 / sha256 -sha1 / md5 -sha512 等
            if (a.equals("-md5")) { algo = "md5"; continue; }
            if (a.equals("-sha256")) { algo = "sha256"; continue; }
            if (a.equals("-sha1")) { algo = "sha1"; continue; }
            if (a.equals("-sha512")) { algo = "sha512"; continue; }
            if (a.startsWith("-")) continue;
            if (paths.isEmpty() && !a.matches("(?i)^[0-9a-f]{32,128}$")) {
                paths.add(a);
            } else if (expected == null) {
                expected = a.toLowerCase(Locale.ENGLISH);
            }
        }
        if (algo == null) algo = defaultAlgo;
        // 管道输入：无文件且有 pipedInput → 哈希管道内容
        byte[] data;
        if (paths.isEmpty()) {
            if (pipedInput == null) return "§c用法: " + algo + " [-model 算法] <文件> [期望哈希]";
            data = pipedInput.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        } else {
            File f = resolve(cwd, paths.get(0));
            if (f == null) return "§c路径越界: " + paths.get(0);
            if (isUserJson(f)) return denyUserJson();
            if (!f.exists()) return "§e不存在: " + paths.get(0);
            if (f.length() > 64 * 1024 * 1024) return "§c文件过大(>64MB)";
            try {
                data = java.nio.file.Files.readAllBytes(f.toPath());
            } catch (IOException e) {
                return "§c读取失败: " + f.getName();
            }
        }
        if (!Arrays.asList("sha256", "sha512", "md5", "sha1").contains(algo)) {
            return "§c不支持算法: " + algo + "（可选 sha256/sha512/md5/sha1）";
        }
        try {
            MessageDigest md = MessageDigest.getInstance(algo);
            byte[] dig = md.digest(data);
            StringBuilder hex = new StringBuilder();
            for (byte b : dig) hex.append(String.format("%02x", b));
            String hash = hex.toString();
            String display = paths.isEmpty() ? "（管道输入）" : toShellPath(resolve(cwd, paths.get(0)));
            String line = "§f" + hash + "  " + display;
            if (expected != null) {
                boolean ok = hash.equals(expected);
                line += ok ? "  §a✓ 哈希一致" : "  §c✗ 哈希不一致（期望 " + expected + "）";
            }
            return line;
        } catch (NoSuchAlgorithmException e) {
            return "§c校验失败: " + e.getMessage();
        }
    }
}

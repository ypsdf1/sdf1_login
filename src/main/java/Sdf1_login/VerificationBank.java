package Sdf1_login;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 人机验证题库：解析 {@code 人机验证/验证码题库.md}。
 *
 * <p>文件结构（与项目内其它 .md 配置一致）：
 * <ul>
 *   <li>{@code ----配置区域开始----} 与 {@code ----配置区域结束----} 之间是一段 JSON：
 *       三类题库开关、豁免规则、GUI/数学题/自定义题库的比例配制；</li>
 *   <li>{@code --验证码题目区域--} 之后是 Markdown 表格 {@code | 题目 | 答案 |}。</li>
 * </ul>
 *
 * <p>比例规则：三项相加必须等于 100，否则整组强制回落到默认 25/25/50。
 * 某一类被开关关掉（或自定义题库为空、基岩版不能出 GUI）时，该类权重按 0 处理，
 * 其余题库按权重重新分配，不会出现「抽到空题库」。
 */
public class VerificationBank {

    /** 题库种类 */
    public enum Kind { GUI, MATH, CUSTOM }

    public static final int DEFAULT_GUI = 25;
    public static final int DEFAULT_MATH = 25;
    public static final int DEFAULT_CUSTOM = 50;

    /** 相对插件数据目录的题库文件 */
    private static final String REL_PATH = "人机验证/验证码题库.md";

    // ---- 配置区域（默认值与资源文件内一致）----
    private boolean customEnabled = true;
    private boolean mathEnabled = true;
    private boolean guiEnabled = true;
    private boolean exemptOAuth = false;
    private boolean exemptPremium = true;
    private int ratioGui = DEFAULT_GUI;
    private int ratioMath = DEFAULT_MATH;
    private int ratioCustom = DEFAULT_CUSTOM;

    /** 自定义题库：每项 {题目, 答案}（整体替换，读线程永远看到一致的快照） */
    private volatile List<String[]> questions = new ArrayList<>();

    private File file;
    private long lastModified = Long.MIN_VALUE;

    // ==================== 对外访问 ====================

    public boolean isCustomEnabled() { return customEnabled; }
    public boolean isMathEnabled() { return mathEnabled; }
    public boolean isGuiEnabled() { return guiEnabled; }
    /** 豁免规则：正版验证通过（Web → addVerifiedPremiumPlayer）是否免人机验证 */
    public boolean isExemptPremium() { return exemptPremium; }
    /** 豁免规则：OAuth 授权成功是否免人机验证 */
    public boolean isExemptOAuth() { return exemptOAuth; }
    public int getRatioGui() { return ratioGui; }
    public int getRatioMath() { return ratioMath; }
    public int getRatioCustom() { return ratioCustom; }
    public int getQuestionCount() { return questions.size(); }

    /** 题库文件（可能为 null：资源与数据目录都没有） */
    public File getFile() { return file; }

    /** 当前配置下是否还有可出的题（guiAllowed=false 表示基岩版，不能出 GUI） */
    public boolean hasAnyChallenge(boolean guiAllowed) {
        return pickKind(new Random(), guiAllowed) != null;
    }

    /**
     * 按比例抽一种题库。全部关闭/为空时返回 null（调用方应视为「验证码整体关闭」）。
     */
    public Kind pickKind(Random rand, boolean guiAllowed) {
        int wGui = (guiAllowed && guiEnabled) ? Math.max(0, ratioGui) : 0;
        int wMath = mathEnabled ? Math.max(0, ratioMath) : 0;
        int wCustom = (customEnabled && !questions.isEmpty()) ? Math.max(0, ratioCustom) : 0;
        int total = wGui + wMath + wCustom;
        if (total <= 0) return null;
        int r = rand.nextInt(total);
        if (r < wGui) return Kind.GUI;
        if (r < wGui + wMath) return Kind.MATH;
        return Kind.CUSTOM;
    }

    /** 随机取一道自定义题 {题目, 答案}；题库为空返回 null */
    public String[] randomQuestion(Random rand) {
        if (questions.isEmpty()) return null;
        return questions.get(rand.nextInt(questions.size()));
    }

    /** OAuth 第三方授权登录的 registerType（autoLogin 的入参） */
    public static boolean isOAuthType(String registerType) {
        if (registerType == null) return false;
        switch (registerType.toLowerCase(Locale.ROOT)) {
            case "github":
            case "gitee":
            case "discord":
            case "gitlab":
            case "steam":
                return true;
            default:
                return false;
        }
    }

    // ==================== 加载与解析 ====================

    /**
     * 文件有变化才重新加载（按 lastModified 指纹，聊天出题时调用也不会频繁读盘）。
     */
    public synchronized void loadIfChanged(JavaPlugin plugin) {
        File f = resolveFile(plugin);
        if (f == null) return;
        long lm = f.lastModified();
        if (lm == lastModified) return;
        lastModified = lm;
        try {
            parse(plugin, Files.readString(f.toPath(), StandardCharsets.UTF_8));
            plugin.getLogger().info("[验证码] 已加载 " + REL_PATH
                    + "：自定义题库 " + questions.size() + " 题，比例 GUI/数学/自定义 = "
                    + ratioGui + "/" + ratioMath + "/" + ratioCustom
                    + "，开关 答题/数学/GUI = " + customEnabled + "/" + mathEnabled + "/" + guiEnabled
                    + "，豁免 正版/OAuth = " + exemptPremium + "/" + exemptOAuth);
        } catch (Exception e) {
            plugin.getLogger().warning("[验证码] " + REL_PATH + " 解析失败，沿用上一次配置: " + e.getMessage());
        }
    }

    /** 数据目录优先；缺失时从 jar 释放；都没有返回 null */
    private File resolveFile(JavaPlugin plugin) {
        File f = new File(plugin.getDataFolder(), REL_PATH);
        if (f.exists()) return f;
        try {
            if (plugin.getResource(REL_PATH) != null) {
                f.getParentFile().mkdirs();
                plugin.saveResource(REL_PATH, false);
            }
        } catch (Exception ignored) {
        }
        return f.exists() ? f : null;
    }

    private void parse(JavaPlugin plugin, String text) throws IOException {
        // ---- 1. 配置区域 JSON ----
        boolean custom = true, math = true, gui = true;
        boolean exOAuth = false, exPremium = true;
        int g = DEFAULT_GUI, m = DEFAULT_MATH, c = DEFAULT_CUSTOM;

        int start = text.indexOf("配置区域开始");
        int end = text.indexOf("配置区域结束");
        String region = (start >= 0 && end > start) ? text.substring(start, end) : text;
        int lb = region.indexOf('{');
        int rb = region.lastIndexOf('}');
        JsonObject obj = null;
        if (lb >= 0 && rb > lb) {
            try {
                obj = JsonParser.parseString(region.substring(lb, rb + 1)).getAsJsonObject();
            } catch (Exception e) {
                plugin.getLogger().warning("[验证码] 配置区域 JSON 不合法，使用默认配置: " + e.getMessage());
            }
        }
        if (obj != null) {
            custom = getBool(obj, "答题验证码开关", custom);
            math = getBool(obj, "数学题验证开关", math);
            gui = getBool(obj, "GUI验证码开关", gui);
            JsonObject exempt = getObject(obj, "豁免规则");
            if (exempt != null) {
                exOAuth = getBool(exempt, "oauth授权成功", exOAuth);
                exPremium = getBool(exempt, "正版验证通过", exPremium);
            }
            JsonObject ratio = getObject(obj, "比例配制");
            if (ratio != null) {
                g = getInt(ratio, "GUI", g);
                m = getInt(ratio, "数学题", m);
                c = getInt(ratio, "自定义题库", c);
            }
        }

        // ---- 2. 题目表格 ----
        Set<String> seen = new LinkedHashSet<>();
        List<String[]> list = new ArrayList<>();
        boolean inFence = false; // 代码块里的示例表格不算题目
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.startsWith("```")) { inFence = !inFence; continue; }
            if (inFence) continue;
            // ★ 配置区域结束之后是使用说明（含同义词对照表等），不属于题库，必须停止解析
            if (t.contains("配置区域结束")) break;
            if (!t.startsWith("|")) continue;
            String row = t.substring(1);
            if (row.endsWith("|")) row = row.substring(0, row.length() - 1);

            // 找到第一个未被转义的 |
            int bar = -1;
            for (int i = 0; i < row.length(); i++) {
                if (row.charAt(i) == '|' && (i == 0 || row.charAt(i - 1) != '\\')) {
                    bar = i;
                    break;
                }
            }
            if (bar < 0) continue;
            String q = row.substring(0, bar).replace("\\|", "|").trim();
            String a = row.substring(bar + 1).replace("\\|", "|").trim();
            if (q.isEmpty() || a.isEmpty()) continue;
            // 表头与分隔行
            if (q.equals("题目") && a.equals("答案")) continue;
            if (a.replace("-", "").replace(":", "").replace(" ", "").isEmpty() && a.contains("-")) continue;
            if (seen.add(q + "\u0000" + a)) list.add(new String[]{q, a});
        }

        // ---- 3. 比例校验：三项相加必须等于 100，否则整组回落默认值 ----
        if (g < 0 || m < 0 || c < 0 || g + m + c != 100) {
            plugin.getLogger().warning("[验证码] 比例配制 " + g + "+" + m + "+" + c
                    + " ≠ 100，已强制校正为默认 " + DEFAULT_GUI + "/" + DEFAULT_MATH + "/" + DEFAULT_CUSTOM);
            g = DEFAULT_GUI;
            m = DEFAULT_MATH;
            c = DEFAULT_CUSTOM;
        }

        // ---- 4. 一次性提交（解析成功才覆盖旧配置）----
        this.customEnabled = custom;
        this.mathEnabled = math;
        this.guiEnabled = gui;
        this.exemptOAuth = exOAuth;
        this.exemptPremium = exPremium;
        this.ratioGui = g;
        this.ratioMath = m;
        this.ratioCustom = c;
        this.questions = new ArrayList<>(list);
    }

    private static JsonObject getObject(JsonObject o, String key) {
        try {
            JsonElement el = o.get(key);
            return el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean getBool(JsonObject o, String key, boolean def) {
        try {
            JsonElement el = o.get(key);
            return el != null && el.isJsonPrimitive() ? el.getAsBoolean() : def;
        } catch (Exception e) {
            return def;
        }
    }

    private static int getInt(JsonObject o, String key, int def) {
        try {
            JsonElement el = o.get(key);
            return el != null && el.isJsonPrimitive() ? el.getAsInt() : def;
        } catch (Exception e) {
            return def;
        }
    }

    // ==================== 答案解析 ====================

    private static final Pattern INT_TOKEN = Pattern.compile("-?\\d+");

    /** 全角 → 半角（含全角空格） */
    public static String toHalfWidth(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\u3000') {
                sb.append(' ');
            } else if (ch >= '\uFF01' && ch <= '\uFF5E') {
                sb.append((char) (ch - 0xFEE0));
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    /**
     * 数学题答案归一化解析：
     * 全角转半角 → 取最后一个 '=' 之后的内容 → 只接受「恰好一个整数」。
     * 这样「81」「 81 」「８１」「9×9=81」「答案是81」都能判对，
     * 而「8 1」「9×9」（多个数字、含义不明）一律不猜。
     */
    public static Integer parseMathAnswer(String raw) {
        String t = toHalfWidth(raw).trim();
        int eq = t.lastIndexOf('=');
        if (eq >= 0) {
            Integer after = firstInt(t.substring(eq + 1));
            if (after != null) return after;
        }
        return firstInt(t);
    }

    private static Integer firstInt(String s) {
        Matcher m = INT_TOKEN.matcher(s);
        Integer only = null;
        while (m.find()) {
            if (only != null) return null; // 出现多个数字 → 不猜
            try {
                only = Integer.parseInt(m.group());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return only;
    }

    /**
     * 文字答案归一化：全角转半角、转小写，只保留字母/数字/汉字。
     * 「明确玩家权利和义务。」与「明确玩家权利和义务」视为同一答案。
     */
    public static String normalizeText(String s) {
        String t = toHalfWidth(s).toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(t.length());
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            if (Character.isLetterOrDigit(ch)) sb.append(ch);
        }
        return sb.toString();
    }

    // ==================== 判断题：肯定/否定的多种说法 ====================

    /** 肯定答案的各种说法（归一化后精确匹配） */
    private static final Set<String> BOOL_TRUE = Set.of(
            "是", "对", "正确", "真", "可以", "行", "能", "会", "有", "需要", "要",
            "同意", "允许", "应该", "必须", "肯定",
            "yes", "y", "true", "t", "ok", "okay", "right", "correct", "accept", "accepted");

    /** 否定答案的各种说法（归一化后精确匹配） */
    private static final Set<String> BOOL_FALSE = Set.of(
            "否", "不", "错", "错误", "假", "不可以", "不行", "不能", "不会", "没有", "无",
            "不同意", "不允许", "不应该", "不必", "不用", "不要", "不需要", "不可",
            "no", "n", "false", "f", "wrong", "incorrect", "deny", "denied", "reject", "rejected");

    /**
     * 判断题答案语义归一化：是/否、对/错、true/false、√/×、可以/不可以、行/不行、能/不能……
     * 命中任意一种都归一到 {@link Boolean#TRUE}/{@link Boolean#FALSE}；
     * 无法判定返回 null（调用方按普通文字题处理，不改变原有判卷）。
     */
    public static Boolean parseBooleanAnswer(String raw) {
        if (raw == null) return null;
        String t = toHalfWidth(raw).trim().toLowerCase(Locale.ROOT);
        if (t.isEmpty()) return null;
        // 符号答案：normalizeText 会丢掉符号，先单独判定
        String sym = t.replaceAll("[\\s。，、！!？?.]", "");
        if (sym.matches("[√✓✔]+")) return Boolean.TRUE;
        if (sym.matches("[×✗✘]+")) return Boolean.FALSE;
        String s = normalizeText(t);
        if (s.isEmpty()) return null;
        // 语气词尾巴：是的 / 对的 / 可以呀 / 行吧
        while (s.length() > 1 && "的呀啊吧呢嘛哦啦".indexOf(s.charAt(s.length() - 1)) >= 0) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.equals("不错")) return Boolean.TRUE; // 口语「不错」= 肯定，避免被「不」前缀误判
        if (BOOL_FALSE.contains(s)) return Boolean.FALSE;
        if (BOOL_TRUE.contains(s)) return Boolean.TRUE;
        // 「不/没」+ 肯定词 → 否定：不是 / 不对 / 没有 / 不同意（未列举的组合同样生效）
        if (s.length() > 1 && (s.charAt(0) == '不' || s.charAt(0) == '没')
                && BOOL_TRUE.contains(s.substring(1))) {
            return Boolean.FALSE;
        }
        return null;
    }
}

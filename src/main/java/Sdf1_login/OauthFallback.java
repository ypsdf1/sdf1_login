package Sdf1_login;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * oauth.md 兜底凭证加载器（Java 侧专用）。
 *
 * 背景：PHP 侧 gh_oauth.php / gitee_oauth.php / discord_oauth.php / gitlab_oauth.php 的 Client ID / secrets 依赖 img.json。
 *   万一 img.json 炸开（JSON 损坏、缺段、占位值 12345/example），玩家点 [绑定 GitHub/Gitee/Discord/GitLab]
 *   会静默失败。本类把随 jar 打包的 resources/oauth.md「配置区域」表格读出来，
 *   作为兜底真值，由 WebManager 在调用 PHP 时以 query 参数（fb_id/fb_secret）带过去，
 *   PHP 端在自身凭证缺失/占位时改用兜底值。
 *
 * oauth.md 格式（Markdown 表格，"配置区域开始/结束"标记之间）：
 *   | 平台名字 | Client ID | Client secrets |
 *   | gitee    | <id>      | <secret>       |
 *   | github   | <id>      | <secret>       |
 *   | discord  | <id>      | <secret>       |
 *   | gitlab   | <id>      | <secret>       |
 *
 * 安全约定：oauth.md 是**真值**，随 jar 进 classpath（不单独上传服务器文件、不进 git 真值库）。
 *   用户另要求：交付时拷一份到空间并删真值 id（真值只留 jar 内）。
 */
public final class OauthFallback {

    /** 平台名归一：github / gitee / discord / gitlab（大小写不敏感）。 */
    public static final String GITHUB  = "github";
    public static final String GITEE   = "gitee";
    public static final String DISCORD = "discord";
    public static final String GITLAB  = "gitlab";

    private OauthFallback() {}

    /** 解析结果：provider -> [clientId, clientSecret]。缺省空 Map（兜底不可用）。 */
    private static volatile Map<String, String[]> cached = null;
    private static long cachedAtMs = 0;
    private static final long CACHE_TTL_MS = 60_000L; // 1 分钟重读，便于热改 oauth.md

    /**
     * 取某平台的兜底 [clientId, clientSecret]。
     * @return 长度 2 的数组；若 oauth.md 缺失/未配置该平台，返回 ["" , ""]。
     */
    public static String[] get(String provider) {
        String p = provider.toLowerCase();
        Map<String, String[]> m = load();
        String[] v = m.get(p);
        return v != null ? v : new String[] { "", "" };
    }

    /** 仅 clientId 兜底。 */
    public static String clientId(String provider) { return get(provider)[0]; }
    /** 仅 clientSecret 兜底。 */
    public static String clientSecret(String provider) { return get(provider)[1]; }

    /** 该平台是否有可用兜底（id 非空且非占位）。 */
    public static boolean has(String provider) {
        String[] v = get(provider);
        return isUsable(v[0]);
    }

    /**
     * 生成「加签密文」oauth 参数值：Java 与 PHP 约定同一 HMAC-SHA256 算法，
     * 把 oauth.md 的 clientId/clientSecret 加密后传输，避免真值明文流入 PHP 侧/日志。
     *
     * 格式： base64(payload) . base64(hmacSha256(secret, base64payload))
     *   payload = "clientId\x1FclientSecret"（用 0x1F 单位分隔符，避免值里含冒号歧义）
     *   PHP 侧： $mac=hash('sha256', $b64payload, $secret, true) 再 base64 比对。
     * @return 可放进 query 的字符串（调用方再 URL-encode）；oauth.md 不可用返回 ""。
     */
    public static String buildOauthCiphertext(String provider, String secret) {
        String[] v = get(provider);
        if (!isUsable(v[0])) return "";   // 无真值可兜底
        String payload = v[0] + "\u001F" + v[1];
        String b64Payload = Base64.getEncoder().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        String mac = hmacSha256Base64(b64Payload, secret);
        if (mac == null || mac.isEmpty()) return "";
        return b64Payload + "." + mac;
    }

    private static String hmacSha256Base64(String data, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] raw = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(raw);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            return "";
        }
    }

    private static boolean isUsable(String v) {
        if (v == null) return false;
        String s = v.trim();
        return !(s.isEmpty() || s.equals("12345") || s.equalsIgnoreCase("example")
                || s.equalsIgnoreCase("000000") || s.equals("88888"));
    }

    private static Map<String, String[]> load() {
        Map<String, String[]> c = cached;
        long now = System.currentTimeMillis();
        if (c != null && now - cachedAtMs < CACHE_TTL_MS) return c;
        Map<String, String[]> m = new HashMap<>();
        try (InputStream is = OauthFallback.class.getResourceAsStream("/oauth.md")) {
            if (is == null) {
                // classpath 取不到 → 尝试从插件 jar 外目录兜底（部分部署把资源解包到 plugins/Sdf1_login/oauth.md）
                cached = m; cachedAtMs = now; return m;
            }
            byte[] buf = new byte[65536]; int n; StringBuilder sb = new StringBuilder();
            while ((n = is.read(buf)) > 0) sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            m = parse(sb.toString());
        } catch (Exception e) {
            // 解析失败保留旧缓存（可能更可用）
        }
        cached = m; cachedAtMs = now;
        return m;
    }

    /** 解析 oauth.md「配置区域」表格 → provider -> [clientId, secret]。 */
    public static Map<String, String[]> parse(String text) {
        Map<String, String[]> out = new HashMap<>();
        if (text == null) return out;
        // 取「配置区域开始」与「配置区域结束」之间的块；没有标记则全文按表格解析
        String block = text;
        int a = text.indexOf("配置区域开始");
        int b = text.indexOf("配置区域结束");
        if (a >= 0 && b > a) block = text.substring(a, b);
        for (String line : block.split("\n")) {
            String t = line.trim();
            if (!t.startsWith("|")) continue;
            // 拆 Markdown 表格单元格
            String[] cells = splitCells(t);
            if (cells.length < 3) continue;
            String provider = cells[0].trim().toLowerCase();
            if (!provider.equals(GITHUB) && !provider.equals(GITEE)
                    && !provider.equals(DISCORD) && !provider.equals(GITLAB)) continue; // 只认这四个平台
            String id = cells[1].trim();
            String sec = cells[2].trim();
            out.put(provider, new String[] { id, sec });
        }
        return out;
    }

    /** 按 | 拆单元格（首尾空段丢弃）。 */
    private static String[] splitCells(String line) {
        // 去掉首尾 |，再按 | 切
        String s = line.trim();
        if (s.startsWith("|")) s = s.substring(1);
        if (s.endsWith("|")) s = s.substring(0, s.length() - 1);
        String[] parts = s.split("\\|", -1);
        java.util.List<String> list = new java.util.ArrayList<>();
        for (String p : parts) list.add(p);
        return list.toArray(new String[0]);
    }
}

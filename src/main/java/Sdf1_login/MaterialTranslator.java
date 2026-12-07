package Sdf1_login;

import org.bukkit.Bukkit;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * 多源在线翻译工具 —— 将MC英文材料名翻译为中文。
 * 优先使用国内接口(有道)，失败后降级到Google。
 * 结果缓存避免重复请求。
 */
public class MaterialTranslator {

    /** 插件实例（Main.onEnable 注入，用于落盘调试数据到 getDataFolder） */
    private static Main plugin;

    /** Main.onEnable 调用：注入插件实例（decodeBody 落盘调试用） */
    public static void setPlugin(Main p) { plugin = p; }

    private static final ConcurrentHashMap<String, String> cache = new ConcurrentHashMap<>();
    private static final ExecutorService executor = Executors.newFixedThreadPool(2);
    private static final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    // 翻译源优先级（第123批再续8 用户定调，2026-11-20 125续15l 移除停运的简心 + 15l-14 新增 uapis）：
    // uapis.cn 排第一（质量稳、有免费配额；填 key.txt 的 key 则走付费 Bearer，未填走免费配额）。
    // 有道 aa1.cn 排第二（用户给定的官方接口，准确度没问题但故障率略高），
    // Google 殿后（对非英语语种质量差，仅兜底）。
    // 必应 HTML 接口服务端取不到 SPA 译文，不在 fallback 链里，
    // 只在 translateChatText 的 isLowQualityTranslation 兜底路径调用
    private static final List<TranslationSource> SOURCES = Arrays.asList(
            TranslationSource.UAPIS,
            TranslationSource.YOUDAO,
            TranslationSource.GOOGLE
    );

    /**
     * 翻译源枚举
     */
    private enum TranslationSource {
        UAPIS("UAPIs翻译"),
        YOUDAO("有道翻译"),
        GOOGLE("Google翻译"),
        BING("必应翻译");

        final String name;

        TranslationSource(String name) {
            this.name = name;
        }
    }

    /**
     * 将材料名（如 GRASS_BLOCK）转为可读英文（Grass Block）
     */
    public static String toReadable(String materialName) {
        if (materialName == null || materialName.isEmpty()) return "";
        return Arrays.stream(materialName.split("_"))
                .map(w -> w.substring(0, 1).toUpperCase() + w.substring(1).toLowerCase())
                .reduce((a, b) -> a + " " + b)
                .orElse(materialName);
    }

    /**
     * 同步翻译单个材料名（有缓存则直接返回）。
     * 优先走 MC 官方 zh_cn.json 翻译，查不到才走机翻。
     */
    public static String translate(String materialName) {
        if (materialName == null || materialName.isEmpty()) return "";
        String key = materialName.toUpperCase();

        // 缓存命中
        if (cache.containsKey(key)) {
            return cache.get(key);
        }

        // 1. 官方翻译（基于原始 Material 名 GRASS_BLOCK → block.minecraft.grass_block）
        String official = OfficialTranslations.lookUp(materialName);
        if (official != null && !official.isEmpty()) {
            cache.put(key, official);
            return official;
        }

        // 2. 机翻兜底
        String readable = toReadable(key);
        String zh = translateWithFallback(readable);
        if (zh != null && !zh.isEmpty()) {
            cache.put(key, zh);
            return zh;
        }

        return readable; // fallback 可读英文
    }

    /**
     * 批量异步翻译，返回 future map
     */
    public static CompletableFuture<Map<String, String>> translateBatch(Collection<String> materials) {
        Set<String> unique = new LinkedHashSet<>();
        for (String m : materials) {
            if (m != null && !m.isEmpty() && !cache.containsKey(m.toUpperCase())) {
                unique.add(m);
            }
        }
        if (unique.isEmpty()) {
            Map<String, String> result = new HashMap<>();
            for (String m : materials) {
                if (m != null) result.put(m, cache.getOrDefault(m.toUpperCase(), toReadable(m)));
            }
            return CompletableFuture.completedFuture(result);
        }

        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (String m : unique) {
            futures.add(CompletableFuture.runAsync(() -> translate(m), executor));
        }

        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                .thenApply(v -> {
                    Map<String, String> result = new HashMap<>();
                    for (String m : materials) {
                        if (m != null) {
                            result.put(m, cache.getOrDefault(m.toUpperCase(), toReadable(m)));
                        }
                    }
                    return result;
                });
    }

    /**
     * 多源翻译，按优先级尝试，失败自动降级
     */
    private static String translateWithFallback(String text) {
        sourceTraces.get().clear();
        for (TranslationSource source : SOURCES) {
            try {
                String result = null;
                switch (source) {
                    case UAPIS:
                        result = translateViaUapis(text);
                        break;
                    case YOUDAO:
                        result = translateViaYoudao(text);
                        break;
                    case GOOGLE:
                        result = translateViaGoogle(text);
                        break;
                }
                // ★ 再续11：逐源记录原始返回（落盘取证用；截断防刷盘）
                String show = result == null ? "null" : (result.length() > 120 ? result.substring(0, 120) + "…" : result);
                sourceTraces.get().add(source.name + "=" + show);
                if (result != null && !result.isEmpty()) {
                    return result;
                }
            } catch (Exception e) {
                sourceTraces.get().add(source.name + "=异常:" + e.getClass().getSimpleName() + ":" + e.getMessage());
                Bukkit.getLogger().warning("[翻译] 机翻 " + source.name + " 异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        return null;
    }

    // ==================== 翻译源实现 ====================

    /** uapis.cn 账户 key（125 续15l-14：从 插件数据目录/机器翻译/key.txt 读「key=xxx」，
     *  空=未填→走 uapis 免费配额（方可）；非空→Bearer 付费请求。volatile 缓存，热重载友好。 */
    private static volatile String uapisKey = null;
    private static volatile boolean uapisKeyLoaded = false;
    // ★ ipcfg.json 指纹（动态懒加载：变化→重载 IpApiManager 配置）
    private static long ipcfgLastModified = 0;
    private static long ipcfgFileSize = 0;
    private static boolean ipcfgFingerprintInit = false;

    /** ★ 检查 ipcfg.json 是否变化，有变化→触发 IpApiManager 重载 */
    private static void checkIpCfgReload(File dataFolder) {
        File cfgFile = new File(dataFolder, "ipapi" + java.io.File.separator + "ipcfg.json");
        if (!cfgFile.exists()) return;
        long mtime = cfgFile.lastModified();
        long size = cfgFile.length();
        if (!ipcfgFingerprintInit) {
            ipcfgLastModified = mtime;
            ipcfgFileSize = size;
            ipcfgFingerprintInit = true;
            return;
        }
        if (mtime == ipcfgLastModified && size == ipcfgFileSize) return;
        // ★ ipcfg.json 变化→重载 IpApiManager 配置+清缓存
        Bukkit.getLogger().info("[机翻] ★ ipcfg.json 指纹变化，触发 IpApiManager 重载");
        try {
            Sdf1_login.IpApiManager.loadConfig(dataFolder);
            Sdf1_login.IpApiManager.loadUapiproKey(dataFolder);
        } catch (Exception ignored) {}
        ipcfgLastModified = mtime;
        ipcfgFileSize = size;
    }

    /** 读取插件数据目录 机器翻译/key.txt 的 key（Main.onEnable 调用，dataFolder 传入）。
     *  文件格式（用户给定）：# 注释行 + key=xxx。无 key= 行或 key 为空 → uapisKey=null（走免费配额）。
     *  允许重复调用刷新（热重载）。 */
    public static void loadUapisKey(File dataFolder) {
        try {
            String val = null;
            // ★ 1. 先读 ipcfg.json 的 key.uapipro（和 IpApiManager 一致）
            if (dataFolder != null) {
                File cfgFile = new File(dataFolder, "ipapi" + java.io.File.separator + "ipcfg.json");
                if (cfgFile.exists()) {
                    String content = new String(java.nio.file.Files.readAllBytes(cfgFile.toPath()), StandardCharsets.UTF_8);
                    com.google.gson.JsonObject cfg = com.google.gson.JsonParser.parseString(content).getAsJsonObject();
                    com.google.gson.JsonElement keyEl = cfg.get("key");
                    if (keyEl != null && keyEl.isJsonObject()) {
                        com.google.gson.JsonElement k = keyEl.getAsJsonObject().get("uapipro");
                        if (k != null && !k.isJsonNull() && !k.getAsString().isEmpty()) {
                            val = k.getAsString();
                        }
                    }
                }
            }
            // ★ 2. ipcfg.json 没有，再读 机器翻译/key.txt
            if (val == null && dataFolder != null) {
                File f = new File(dataFolder, "机器翻译" + java.io.File.separator + "key.txt");
                if (f.exists()) {
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            line = line.trim();
                            if (line.isEmpty() || line.startsWith("#")) continue;
                            int eq = line.indexOf('=');
                            if (eq > 0 && line.substring(0, eq).trim().equalsIgnoreCase("key")) {
                                val = line.substring(eq + 1).trim();
                                break;
                            }
                        }
                    }
                }
            }
            uapisKey = (val == null || val.isEmpty()) ? null : val;
            uapisKeyLoaded = true;
            if (Bukkit.getLogger() != null) {
                Bukkit.getLogger().info("[机翻] uapis key 加载完成: " + (uapisKey == null ? "未填(走免费配额)" : "已填" + uapisKey.length() + "位"));
            }
            // ★ 检查 ipcfg.json 是否变化，变化→触发 IpApiManager 重载
            checkIpCfgReload(dataFolder);
        } catch (Exception e) {
            Bukkit.getLogger().warning("[机翻] 读取 key 失败: " + e.getMessage());
        }
    }

    /**
     * uapis.cn 翻译 API（125 续15l-14）
     * POST https://uapis.cn/api/v1/translate/text?to_lang=zh
     * body: {"text":"原文"}
     * 响应: {"translate":"译文","text":"原文"}
     * 认证: 填了 key 则 Bearer key（付费），未填走免费配额（方可）。
     * 质量稳 + 100+ 语种，作主翻译源。
     */
    private static String translateViaUapis(String text) {
        try {
            String body = "{\"text\":" + escapeJson(text) + "}";
            HttpRequest.Builder b = HttpRequest.newBuilder()
                    .uri(URI.create("https://uapis.cn/api/v1/translate/text?to_lang=zh"))
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "Mozilla/5.0")
                    .timeout(Duration.ofSeconds(5))
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            if (uapisKey != null && !uapisKey.isEmpty()) {
                b.header("Authorization", "Bearer " + uapisKey);
            }
            HttpResponse<byte[]> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() == 200) {
                String json = decodeBody(resp);
                String t = parseJsonField(json, "translate");
                if (t != null && !t.isEmpty()) return t;
            } else if (resp.statusCode() == 401 || resp.statusCode() == 402) {
                // 401/402 = key 无效或余额不足 → 本源失败，走下一源（有道/Google）
                sourceTraces.get().add("UAPIs翻译=状态码" + resp.statusCode());
            }
        } catch (Exception e) {
            // 静默降级（translateWithFallback 已记录）
        }
        return null;
    }

    /** JSON 字符串转义（供 uapis POST body 用；text 含引号/反斜杠/换行需转义）。 */
    private static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        sb.append('"');
        return sb.toString();
    }

    /**
     * 有道翻译API
     * URL: https://v.api.aa1.cn/api/api-fanyi-yd/index.php
     * 参数: msg=翻译内容, type=1(中→英) / 2(英→中)
     */
    private static String translateViaYoudao(String text) {
        try {
            String encoded = URLEncoder.encode(text, StandardCharsets.UTF_8);
            // type=2 表示英→中
            String url = "https://v.api.aa1.cn/api/api-fanyi-yd/index.php?msg=" + encoded + "&type=2";

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("User-Agent", "Mozilla/5.0")
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();

            HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() == 200) {
                // 返回: {"type":"中英互译","desc":"中文翻译英文","text":"翻译结果"}
                return parseJsonField(decodeBody(resp), "text");
            }
        } catch (Exception e) {
            // 静默降级
        }
        return null;
    }

    /**
     * Google Translate 免费接口
     */
    private static String translateViaGoogle(String text) {
        try {
            String encoded = URLEncoder.encode(text, StandardCharsets.UTF_8);
            String url = "https://clients5.google.com/translate_a/single"
                    + "?client=gtx&sl=en&tl=zh-CN&dt=t&q=" + encoded;

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("User-Agent", "Mozilla/5.0")
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();


            HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() == 200) {
                // 响应格式: [["翻译结果","原文",...],...]
                String body = decodeBody(resp);
                int firstQuote = body.indexOf("[[\"");
                if (firstQuote >= 0) {
                    int endQuote = body.indexOf("\"", firstQuote + 3);
                    if (endQuote > firstQuote) {
                        return decodeUnicodeEscapes(body.substring(firstQuote + 3, endQuote));
                    }
                }
            }
        } catch (Exception e) {
            // 静默降级
        }
        return null;
    }

    /**
     * 必应翻译（免费网页接口，非 API，第123批再续6 用户指定）。
     * URL: https://cn.bing.com/translator/?ref=TThis&text=内容&from=&to=
     * 返回不是 JSON，是整页 HTML——译文在 id="translation" 的 div 里，
     * 形如 <div id="translation" ...>译文</div>（属性顺序/多余属性不固定，
     * 只锚定 id="translation" 起始标签，取其到下一个 </div> 之间的文本）。
     * 文本经 HTML 实体编码（&amp; &lt; &gt; &#39; &quot; 等），须反转义。
     * from 留空=自动检测源语言，to=zh 固定中文简体。
     */
    private static String translateViaBing(String text) {
        try {
            String encoded = URLEncoder.encode(text, StandardCharsets.UTF_8);
            String url = "https://cn.bing.com/translator/?ref=TThis&text=" + encoded
                    + "&from=&to=";

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"
                            + " AppleWebKit/537.36 (KHTML, like Gecko)"
                            + " Chrome/120.0.0.0 Safari/537.36")
                    .header("Accept-Language", "zh-CN,zh;q=0.9")
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();

            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                String body = resp.body();
                if (body == null || body.isEmpty()) return null;
                // 锚定 id="translation" 的起始标签（属性顺序不固定，只认 id 值）
                int idx = indexOfAttr(body, "id", "translation");
                if (idx < 0) return null;
                // 跳过起始标签到内容开头
                int tagEnd = body.indexOf('>', idx);
                if (tagEnd < 0) return null;
                int contentStart = tagEnd + 1;
                // 内容到下一个 </div> 为止（译文内不含嵌套 div；若有嵌套会截断，
                // 但聊天译文基本是纯文本，可接受）
                int divEnd = body.indexOf("</div>", contentStart);
                if (divEnd < 0) return null;
                String raw = body.substring(contentStart, divEnd).trim();
                if (raw.isEmpty()) return null;
                return unescapeHtml(raw);
            }
        } catch (Exception e) {
            // 静默降级
        }
        return null;
    }

    /**
     * 在 HTML 中定位形如 <tag ... id="value" ...> 的属性（属性顺序不固定）。
     * @return 匹配到的标签起始下标；未命中返回 -1。
     */
    private static int indexOfAttr(String html, String attrName, String attrValue) {
        String needle = attrName + "=\"" + attrValue + "\"";
        int idx = html.indexOf(needle);
        if (idx < 0) {
            // 单引号变体
            idx = html.indexOf(attrName + "='" + attrValue + "'");
            if (idx < 0) return -1;
        }
        // 回溯到标签开头 '<'
        int tagStart = html.lastIndexOf('<', idx);
        return tagStart >= 0 ? tagStart : idx;
    }

    /** HTML 实体反转义（聊天译文常见 &amp; &lt; &gt; &quot; &#39; 数字实体） */
    private static String unescapeHtml(String s) {
        if (s == null) return null;
        String out = s
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&nbsp;", " ")
                .replace("&mdash;", "—")
                .replace("&ndash;", "–");
        // 数字实体 &#1234; / &#x1F600;
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("&#(\\d+);").matcher(out);
            StringBuilder sb = new StringBuilder();
            int pos = 0;
            while (m.find()) {
                sb.append(out, pos, m.start());
                sb.appendCodePoint(Integer.parseInt(m.group(1)));
                pos = m.end();
            }
            sb.append(out.substring(pos));
            out = sb.toString();
        } catch (Exception ignored) { }
        return out;
    }

    // ==================== JSON解析工具 ====================

    /**
     * 翻译源响应体解码（第123批再续10：翻译源对长句可能返回 GBK 编码，
     * 插件按 UTF-8 解码得到乱码 → isLowQualityTranslation 判低质 → 必应兜底失败
     * → null → 长句不翻译。修复：先读 bytes，按 Content-Type charset 解码，
     * 无 charset 时 UTF-8 优先、GBK 回退）。
     *
     * ★ 第123批再续10 用户思路：解码失败/结果可疑时把原始 bytes + Content-Type
     *   + 各编码尝试结果落盘插件数据目录 _translate_debug/，运维直接读文件就能
     *   看到插件到底拿到什么、解码各试了什么。落盘不阻断流程（失败也静默）。
     */
    private static String decodeBody(HttpResponse<byte[]> resp) {
        byte[] bytes = resp.body();
        if (bytes == null) return "";
        String ctype = resp.headers().firstValue("Content-Type").orElse("");
        String charset = null;
        // 从 Content-Type 提取 charset=xxx
        int idx = ctype.toLowerCase(java.util.Locale.ROOT).indexOf("charset=");
        if (idx >= 0) {
            charset = ctype.substring(idx + 8).trim();
            int semi = charset.indexOf(';');
            if (semi >= 0) charset = charset.substring(0, semi);
            charset = charset.replace("\"", "").trim();
        }
        if (charset != null && !charset.isEmpty()) {
            try {
                return new String(bytes, java.nio.charset.Charset.forName(charset));
            } catch (Exception ignored) { }
        }
        // 无 charset：UTF-8 优先
        String utf8 = null, gbk = null;
        try {
            utf8 = new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception ignored) { }
        try {
            gbk = new String(bytes, java.nio.charset.Charset.forName("GBK"));
        } catch (Exception ignored) { }
        // 命中可疑特征（乱码/替换符/控制字符过多）→ 落盘原始数据
        boolean suspect = false;
        String pick = (utf8 != null) ? utf8 : (gbk != null ? gbk : "");
        if (pick.isEmpty() || pick.contains("\uFFFD") || pick.contains("杩") || pick.contains("瑷")
                || pick.contains("鎴") || pick.contains("閿")) {
            suspect = true;
        }
        if (suspect) {
            dumpTranslateDebug(bytes, ctype, charset, utf8, gbk);
        }
        return pick;
    }

    /** 解码可疑时落盘原始响应（bytes hex + Content-Type + UTF-8/GBK 解码结果） */
    private static void dumpTranslateDebug(byte[] bytes, String ctype, String charset,
                                           String utf8, String gbk) {
        try {
            Main pl = plugin;
            if (pl == null) return;   // 未注入则不落盘（解码仍正常返回）
            File dir = new File(pl.getDataFolder(), "_translate_debug");
            if (!dir.isDirectory()) dir.mkdirs();
            StringBuilder sb = new StringBuilder();
            sb.append("time=").append(System.currentTimeMillis()).append('\n');
            sb.append("content-type=").append(ctype).append('\n');
            sb.append("charset-param=").append(charset == null ? "(none)" : charset).append('\n');
            sb.append("bytes.len=").append(bytes.length).append('\n');
            sb.append("bytes.hex(head 512B)=");
            int n = Math.min(bytes.length, 512);
            for (int i = 0; i < n; i++) sb.append(String.format("%02x", bytes[i]));
            sb.append('\n');
            sb.append("decode.utf8=").append(utf8 == null ? "(fail)" : utf8).append('\n');
            sb.append("decode.gbk=").append(gbk == null ? "(fail)" : gbk).append('\n');
            File f = new File(dir, "dump_" + System.currentTimeMillis() + ".txt");
            try (java.io.FileWriter fw = new java.io.FileWriter(f, StandardCharsets.UTF_8)) {
                fw.write(sb.toString());
            }
            Bukkit.getLogger().warning("[翻译] 响应解码可疑，已落盘 " + f.getName()
                    + "（Content-Type=" + ctype + " bytes.len=" + bytes.length + "）");
        } catch (Throwable ignored) { }
    }

    /**
     * 简单JSON字段解析（单层）
     * 从 {"key":"value"} 中提取 value，并解码 Unicode 转义序列（backslash-u-4位hex）。
     * ★ 第125批：翻译API返回内容含 JSON/XML 等编程格式时，这些格式被 Unicode
     *   编码（如 backslash-u-0022 → 双引号），原样返回会导致显示乱码。须解码还原。
     */
    private static String parseJsonField(String json, String field) {
        try {
            String pattern = "\"" + field + "\"";
            int idx = json.indexOf(pattern);
            if (idx < 0) return null;

            // 找到冒号后的引号
            int colon = json.indexOf(':', idx + pattern.length());
            if (colon < 0) return null;

            int quoteStart = json.indexOf('"', colon + 1);
            if (quoteStart < 0) return null;

            int quoteEnd = json.indexOf('"', quoteStart + 1);
            if (quoteEnd < 0) return null;

            return decodeUnicodeEscapes(json.substring(quoteStart + 1, quoteEnd));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 解码 JSON Unicode 转义序列（backslash-u-4位hex → 原字符）。
     * 同时处理常见 JSON 转义：\n \r \t \" \\ \/ \b \f。
     * ★ 第125批：翻译API返回内容含 JSON/XML 等编程格式时被 Unicode 编码，
     *   不解码则聊天里显示 backslash-u-0022 backslash-u-002f 等乱码。
     */
    private static String decodeUnicodeEscapes(String s) {
        if (s == null) return null;
        if (s.indexOf('\\') < 0) return s;   // 无转义直接返回
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(i + 1);
                switch (next) {
                    case 'u':
                        // backslash-u-4位hex → 原字符
                        if (i + 5 < s.length()) {
                            String hex = s.substring(i + 2, i + 6);
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                                i += 6;
                                continue;
                            } catch (NumberFormatException ignored) { }
                        }
                        sb.append(c);
                        break;
                    case 'n': sb.append('\n'); i += 2; continue;
                    case 'r': sb.append('\r'); i += 2; continue;
                    case 't': sb.append('\t'); i += 2; continue;
                    case 'b': sb.append('\b'); i += 2; continue;
                    case 'f': sb.append('\f'); i += 2; continue;
                    case '"': sb.append('"'); i += 2; continue;
                    case '\\': sb.append('\\'); i += 2; continue;
                    case '/': sb.append('/'); i += 2; continue;
                    default:
                        sb.append(c);
                        break;
                }
            } else {
                sb.append(c);
            }
            i++;
        }
        return sb.toString();
    }

    /**
     * 嵌套JSON字段解析
     * 从 {"outer":{"inner":"value"}} 中提取 value
     */
    private static String parseNestedJsonField(String json, String outerField, String innerField) {
        try {
            // 找到外层对象
            String outerPattern = "\"" + outerField + "\"";
            int outerIdx = json.indexOf(outerPattern);
            if (outerIdx < 0) return null;

            // 找到外层对象的开始大括号
            int braceStart = json.indexOf('{', outerIdx);
            if (braceStart < 0) return null;

            // 从外层对象内部解析内层字段
            int depth = 1;
            int i = braceStart + 1;
            while (i < json.length() && depth > 0) {
                char c = json.charAt(i);
                if (c == '{') depth++;
                else if (c == '}') depth--;
                i++;
            }
            String innerJson = json.substring(braceStart, i);
            return parseJsonField(innerJson, innerField);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 清理缓存（可选）
     */
    public static void clearCache() {
        cache.clear();
        chatCache.clear();
    }

    // ==================== 聊天整句机翻（28批新增） ====================

    /** 聊天机翻独立缓存（与材料名缓存隔离），上限保护防内存膨胀 */
    private static final ConcurrentHashMap<String, String> chatCache = new ConcurrentHashMap<>();
    private static final int CHAT_CACHE_MAX = 500;

    /**
     * 聊天整句机翻（非简中→中）。复用 translateWithFallback 的
     * YOUDAO→GOOGLE→BING 降级链（与领地系统同一套 API 流程）。
     *
     * ★ 第123批再续6（用户定调「质量差的时候用必应」）：现有源译文质量差时
     *   （乱码/与原文相同/疑似纯英文回显），自动加译必应并以其为准——
     *   必应对德语/日语等非英语语种质量明显更好（用户截图实锤：同一句德语
     *   有道译成「德泽活动是一间小木屋」，必应译出正确中文）。
     *   判定「质量差」的口径（满足任一即切必应）：
     *   ① 译文==原文（源没翻出来）；
     *   ② 译文不含任何 CJK 统一表意文字（源把非拉丁原文当英文回显）；
     *   ③ 译文与原文长度比 >3 或 <0.2（极端异常）。
     * 结果独立缓存（上限500条，满则整体清空重来），不污染材料名缓存。
     * 同步阻塞 HTTP（每源 3~5s 超时），调用方必须放在异步线程执行。
     * 返回 null 表示翻译失败或译文无意义。
     */
    public static String translateChatText(String text) {
        if (text == null) return null;
        String key = text.trim();
        if (key.isEmpty()) return null;
        String hit = chatCache.get(key);
        if (hit != null) return hit;
        // ★ 第123批再续11：全链路诊断（用户实锤：长句不翻译且无落盘）。
        //   入口 INFO 日志（同一原文 10 秒节流，防刷屏）+ 失败落盘。
        long nowMs = System.currentTimeMillis();
        Long lastLog = chatDiagLogTs.get(key);
        if (lastLog == null || nowMs - lastLog > 10000L) {
            chatDiagLogTs.put(key, nowMs);
            Bukkit.getLogger().info("[机翻诊断] 收到翻译请求 原文前40字="
                    + key.substring(0, Math.min(40, key.length())));
        }
        String zh = translateWithFallback(key);
        List<String> traces = new ArrayList<>(sourceTraces.get());
        sourceTraces.remove();
        // 现有源质量差 → 必应兜底（仅聊天整句；材料名单字不触发）
        if (isLowQualityTranslation(key, zh)) {
            String bing = translateViaBing(key);
            traces.add("必应兜底=" + (bing == null ? "null" : "[" + bing + "]"));
            if (bing != null && !bing.isEmpty() && !bing.equals(key)
                    && containsCjk(bing)) {
                zh = bing;   // 必应译文更可信，以其为准
            } else {
                // 必应也没取到 → 质量差时不展示（避免英文回显污染聊天）
                dumpTranslateFail(key, zh, traces);
                return null;
            }
        }
        if (zh != null && !zh.isEmpty() && !zh.equals(key)) {
            if (chatCache.size() >= CHAT_CACHE_MAX) chatCache.clear();
            chatCache.put(key, zh);
            return zh;
        }
        dumpTranslateFail(key, zh, traces);
        return null;
    }

    /** ★ 再续11：整条翻译链失败（返回 null）时落盘插件数据目录 _translate_debug/ */
    private static void dumpTranslateFail(String original, String zh, List<String> traces) {
        try {
            Main pl = plugin;
            if (pl == null) return;
            File dir = new File(pl.getDataFolder(), "_translate_debug");
            if (!dir.isDirectory()) dir.mkdirs();
            StringBuilder sb = new StringBuilder();
            sb.append("time=").append(System.currentTimeMillis()).append('\n');
            sb.append("type=translate_chain_fail\n");
            sb.append("original=").append(original).append('\n');
            sb.append("fallback_result=").append(zh == null ? "null" : "[" + zh + "]").append('\n');
            sb.append("--- source traces ---\n");
            if (traces.isEmpty()) sb.append("(空：translateWithFallback 未记录任何源)\n");
            for (String t : traces) sb.append(t).append('\n');
            File f = new File(dir, "fail_" + System.currentTimeMillis() + ".txt");
            try (java.io.FileWriter fw = new java.io.FileWriter(f, StandardCharsets.UTF_8)) {
                fw.write(sb.toString());
            }
            Bukkit.getLogger().warning("[翻译] 整条翻译链失败（返回 null），已落盘 " + f.getName()
                    + " 原文前40字=" + original.substring(0, Math.min(40, original.length())));
        } catch (Throwable ignored) { }
    }

    /** ★ 再续11：聊天机翻诊断日志节流（原文 → 上次打日志时间戳） */
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> chatDiagLogTs = new java.util.concurrent.ConcurrentHashMap<>();
    /** ★ 再续11：当前线程的翻译源明细（translateWithFallback 逐源追加，落盘时读出） */
    private static final ThreadLocal<List<String>> sourceTraces = ThreadLocal.withInitial(ArrayList::new);

    /** 译文质量判定：乱码/回显/极端长度比/英文回显 → 质量差 */
    private static boolean isLowQualityTranslation(String original, String translated) {
        if (translated == null || translated.isEmpty()) return true;
        if (translated.equals(original)) return true;                 // ① 没翻出来
        if (!containsCjk(translated)) {
            // ② 译文不含 CJK：若原文含拉丁字母（英/德/法等），译文也是纯拉丁 → 英文回显，质量差
            if (containsLatin(original) && containsLatin(translated)) return true;
            // 译文不含 CJK 但原文也不含拉丁（日文假名等）：可能是源语言本身没有中文对应，也算质量差
            if (!containsLatin(original)) return true;
            return true;
        }
        int olen = original.codePointCount(0, original.length());
        int tlen = translated.codePointCount(0, translated.length());
        if (olen > 0 && (tlen > olen * 3 || tlen < olen * 0.2)) {
            return true;                                              // ③ 极端异常
        }
        return false;
    }

    /** 是否含拉丁字母（a-z / A-Z） */
    private static boolean containsLatin(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) return true;
        }
        return false;
    }

    /** 是否含 CJK 统一表意文字（中文/日文汉字等） */
    private static boolean containsCjk(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '一' && c <= '鿿') return true;
        }
        return false;
    }

    // ==================== 机翻屏蔽关键词（98批，mod 客户端/模组相关） ====================

    /** 机翻屏蔽关键词（小写）。来源：插件数据目录 mod_keywords.txt，缺失时回退 jar 内置模板 */
    private static final Set<String> MOD_KEYWORDS = new LinkedHashSet<>();

    /** 编译好的匹配正则：仅要求关键词「前面不是字母数字」，兼容 fabric / fabricapi / neoforged / forgehax */
    private static java.util.regex.Pattern modKeywordPattern = null;

    /** 内置兜底词表（仅当数据目录与 jar 内置模板都读不到时使用） */
    private static final List<String> DEFAULT_MOD_KEYWORDS = Arrays.asList(
            "fabric", "neoforge", "newforge", "forge", "quilt", "liteloader", "rift",
            "banner", "mohist", "arclight", "optifine", "sodium", "iris", "jei",
            "tweakeroo", "badlion", "lunar", "novoline", "modpack", "modded", "mods");

    /**
     * 加载机翻屏蔽关键词（98批，用户口径「机翻屏蔽下常见的 mod 客户端，别浪费 api」）。
     * 读取插件数据目录的 mod_keywords.txt（每行一个词，# 注释），文件缺失时回退 jar 内置模板，
     * 两者都读不到才用内置兜底词表。加载后编译成单条正则，匹配开销极小。
     */
    public static void loadModKeywords(File dataFolder) {
        Set<String> words = new LinkedHashSet<>();
        File f = (dataFolder == null) ? null : new File(dataFolder, "mod_keywords.txt");
        boolean loaded = false;
        if (f != null && f.isFile()) {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    String t = line.trim();
                    if (t.isEmpty() || t.startsWith("#")) continue;
                    words.add(t.toLowerCase(Locale.ROOT));
                }
                loaded = true;
            } catch (Exception e) {
                Bukkit.getLogger().warning("[机翻屏蔽] 读取 mod_keywords.txt 失败，回退内置模板: " + e.getMessage());
            }
        }
        if (!loaded) {
            try (InputStream in = MaterialTranslator.class.getResourceAsStream("/mod_keywords.txt")) {
                if (in != null) {
                    BufferedReader r = new BufferedReader(
                            new InputStreamReader(in, StandardCharsets.UTF_8));
                    String line;
                    while ((line = r.readLine()) != null) {
                        String t = line.trim();
                        if (t.isEmpty() || t.startsWith("#")) continue;
                        words.add(t.toLowerCase(Locale.ROOT));
                    }
                    loaded = true;
                }
            } catch (Exception ignored) {
                // 内置模板也读不到 → 走兜底词表
            }
        }
        if (words.isEmpty()) {
            words.addAll(DEFAULT_MOD_KEYWORDS);
            Bukkit.getLogger().info("[机翻屏蔽] 词表为空，已启用内置兜底词表（" + words.size() + " 个）");
        }
        MOD_KEYWORDS.clear();
        MOD_KEYWORDS.addAll(words);
        // 编译正则：(?i) 大小写不敏感；(?<![a-z0-9]) 保证关键词前面不是字母数字 ——
        // 因此 drift 不会被 rift 命中、forged 会被 forge 命中、fabricapi 会被 fabric 命中。
        StringBuilder sb = new StringBuilder("(?i)(?<![a-z0-9])(");
        boolean first = true;
        for (String w : MOD_KEYWORDS) {
            if (w == null || w.isEmpty()) continue;
            if (!first) sb.append('|');
            sb.append(java.util.regex.Pattern.quote(w));
            first = false;
        }
        sb.append(')');
        modKeywordPattern = first ? null : java.util.regex.Pattern.compile(sb.toString());
        Bukkit.getLogger().info("[机翻屏蔽] 已加载 " + MOD_KEYWORDS.size() + " 个 mod 关键词");
    }

    /**
     * 判断消息是否为 mod 客户端/模组相关（98批）。命中则不做机翻，直接原样展示。
     */
    public static boolean isModRelatedMessage(String text) {
        if (text == null || text.isEmpty()) return false;
        java.util.regex.Pattern p = modKeywordPattern;
        if (p == null) return false;
        return p.matcher(text).find();
    }

    /**
     * 获取当前使用的翻译源信息（调试用）
     */
    public static String getSourceInfo() {
        StringBuilder sb = new StringBuilder("翻译源优先级: ");
        for (int i = 0; i < SOURCES.size(); i++) {
            TranslationSource src = SOURCES.get(i);
            sb.append(i + 1).append(".").append(src.name);
            if (i < SOURCES.size() - 1) sb.append(" > ");
        }
        return sb.toString();
    }
}

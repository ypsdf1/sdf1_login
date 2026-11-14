package Sdf1_login;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 联网搜索工具（第74批，2026-11-03；第109批重构兜底链路）。
 * <p>
 * 提供两种搜索后端：
 * <ul>
 *   <li><b>DeepSeek Search API</b>（优先）：POST https://api.deepseek.com/v1/tools/search
 *       与聊天 API 共用 Bearer key，返回结构化 JSON（title/url/snippet/summary/content）。</li>
 *   <li><b>公开搜索 HTML 兜底</b>（第109批起多后端轮询）：DeepSeek 失败/无 key 时，
 *       依次尝试 好搜(so.com) → Bing(cn.bing.com) → 搜狗(sogou.com)，
 *       首个解析出结果的后端即返回。不再单点依赖 DuckDuckGo（实测多数环境超时/不可达）。
 *       百度实测反爬（200 但 0 结果）、minecraft.wiki API 403，均不纳入。</li>
 * </ul>
 * 同时提供 DeepSeek Fetch API（POST /v1/tools/fetch）抓取单页 URL 返回 Markdown。
 * <p>
 * 由 AIChatManager 的简易 agent 循环调用。
 */
public class WebSearchTool {

    private static final int MAX_RESULTS = 5;
    private static final int TIMEOUT_MS = 10000;
    // ★ 第121批续16-遗留4-问题①：wiki 独立超时——zh.minecraft.wiki 走 Cloudflare，
    //   TCP connect 偶发 10s+ 挂起（SocketTimeoutException: Connect timed out），
    //   阻塞 agent 循环导致「模型迟迟不输出」。wiki 连接 5s/读取 8s，超时快速 fallthrough。
    private static final int WIKI_CONNECT_TIMEOUT_MS = 5000;
    private static final int WIKI_READ_TIMEOUT_MS = 8000;
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    private static final String DEEPSEEK_SEARCH_URL = "https://api.deepseek.com/v1/tools/search";
    private static final String DEEPSEEK_FETCH_URL = "https://api.deepseek.com/v1/tools/fetch";

    // ★ 第110批：中文 Minecraft Wiki（zh.minecraft.wiki）——MC 话题权威源，质量最高。
    //   ⚠️ Cloudflare 对「浏览器 UA」发 JS 挑战(403)，对「Java 默认 UA」放行(200)——
    //   实测 curl 默认 UA / Java/17 / Java/21 / Apache-HttpClient 均 200，Chrome UA 403。
    //   故 wiki 请求必须用 WIKI_UA，绝不能复用 USER_AGENT。
    private static final String WIKI_UA = "Java/21.0.1";
    private static final String WIKI_SEARCH_URL = "https://zh.minecraft.wiki/?search=";
    private static final String WIKI_SEARCH_PARAMS =
            "&title=Special%3ASearch&profile=advanced&fulltext=1"
            + "&ns0=1&ns9994=1&ns9996=1&ns9998=1&ns10000=1"
            + "&ns10002=1&ns10004=1&ns10006=1&ns10010=1&ns10014=1";
    private static final String WIKI_ARTICLE_URL = "https://zh.minecraft.wiki/w/";

    // ★ 第109批：公开搜索兜底后端（按实测质量排序）
    //   第110批：mcWiki 排最前——MC 话题命中时质量最高（官方 wiki 正文摘要）
    private static final String[] FALLBACK_BACKENDS = {"wiki", "so", "bing", "sogou"};

    /**
     * 联网搜索，返回摘要结果文本。
     * 优先用 DeepSeek Search API（如果有 key），失败时按序轮询公开搜索后端。
     *
     * @param query      搜索关键词
     * @param apiKey     DeepSeek API key（可为 null/空，则直接走公开搜索兜底）
     * @return 搜索结果摘要文本；全部失败返回 null
     */
    public static String search(String query, String apiKey) {
        return searchEx(query, apiKey).result;
    }

    /**
     * ★ 第121批续16-遗留5：search 扩展版，附带「有效结果」判定与尝试通道数。
     * <p>
     * 旧逻辑把「后端返回了东西」当成功，但好搜常返回 5 条全无关视频/垃圾页，
     * 模型拿到手只能说「没查到」（用户反馈：工具返回了结果他却说没找到信息）。
     * 本方法：结果文本 ≤20 字（只有「搜索结果（共0条…」头）或解析 0 条视为无效，
     * 自动换下一通道再搜；最多 3 个通道（事不过三），全部无效才返回 null。
     *
     * @return SearchOutcome(result=有效结果文本或null, attempted=尝试过的通道数)
     */
    public static SearchOutcome searchEx(String query, String apiKey) {
        if (query == null || query.trim().isEmpty()) return new SearchOutcome(null, 0);

        int attempted = 0;

        // 优先：DeepSeek Search API
        if (apiKey != null && !apiKey.isEmpty()) {
            attempted++;
            String dsResult = deepseekSearch(query, apiKey);
            if (dsResult != null && isValidResult(dsResult, query)) return new SearchOutcome(dsResult, attempted);
            System.out.println("[WebSearchTool] DeepSeek Search 结果无效，换通道重试, query=" + query);
        }

        // 兜底：公开搜索后端轮询（有效结果即返回；无效换下一通道；最多 3 通道）
        for (String backend : FALLBACK_BACKENDS) {
            if (attempted >= 3) {
                System.out.println("[WebSearchTool] 已试满3通道仍无有效结果，放弃, query=" + query);
                break;
            }
            attempted++;
            String result = publicSearch(backend, query);
            if (result != null && isValidResult(result, query)) return new SearchOutcome(result, attempted);
            System.out.println("[WebSearchTool] " + backend + " 结果无效，换下一通道, query=" + query);
        }
        System.out.println("[WebSearchTool] 搜索无有效结果: 已试 " + attempted + " 通道("
                + String.join("/", FALLBACK_BACKENDS) + "), query=" + query);
        return new SearchOutcome(null, attempted);
    }

    /**
     * ★ 第121批续16-遗留5 + 续16-遗留8（好搜结果完全无关，2026-11-14 用户反馈）：结果有效性判定。
     * <p>
     * 旧逻辑只判「长度 > 20 字」，好搜对冷门/精确 query 会返回 1 条**完全无关的抖音短视频**
     * （如问「旋风人」→ 给「Cyclo Chambers 循环房间 烟花模拟器」），长度远超 20 → 误判有效
     * → 模型照抄这无关结果回答玩家（用户截图实证：模型把抖音视频摘要当「查到的资料」回给玩家）。
     * <p>
     * 新判定三层：
     * <ol>
     *   <li>长度 > 20（防 0 条空壳）；</li>
     *   <li>不含垃圾特征（「烟花模拟器」「减压」「#游戏视频」「抖音」等娱乐/短视频词）；</li>
     *   <li>相关性闸：结果文本必须命中 query 的核心词（query 各词至少 1 个出现在结果里），
     *       纯无关结果（如「Cyclo Chambers」对「旋风人/Breeze」）判无效 → 换下一通道。</li>
     * </ol>
     *
     * @param query  本次搜索关键词（用于相关性判定）
     * @param result 后端返回的结果文本
     */
    private static boolean isValidResult(String result, String query) {
        if (result == null || result.trim().length() <= 20) return false;
        String low = result.toLowerCase();
        // 垃圾特征过滤：娱乐/短视频/无关视频摘要
        String[] junk = {"烟花模拟器", "减压游戏", "#游戏视频", "循环房间", "抖音号"};
        for (String j : junk) if (low.contains(j.toLowerCase())) {
            System.out.println("[WebSearchTool] 结果命中垃圾特征「" + j + "」，判无效");
            return false;
        }
        // 相关性闸：query 各非停用词，至少 1 个出现在结果里
        if (query != null && !query.isEmpty()) {
            boolean anyHit = false;
            String[] words = query.toLowerCase().split("[\\s,，、;；!！?？]+");
            for (String w : words) {
                if (w.length() < 2) continue; // 跳过单字/标点
                if (low.contains(w)) { anyHit = true; break; }
            }
            if (!anyHit) {
                System.out.println("[WebSearchTool] 结果与 query「" + query + "」无词交集，判无关无效");
                return false;
            }
        }
        return true;
    }

    /** 兼容旧签名（不传 query 时只做长度+垃圾特征判定） */
    private static boolean isValidResult(String result) {
        return isValidResult(result, null);
    }

    /** searchEx 的返回载体：有效结果文本 + 尝试过的通道数 */
    public static final class SearchOutcome {
        public final String result;
        public final int attempted;
        SearchOutcome(String result, int attempted) {
            this.result = result;
            this.attempted = attempted;
        }
    }

    /** 公开搜索后端路由 */
    private static String publicSearch(String backend, String query) {
        switch (backend) {
            case "wiki": return mcWikiSearch(query);
            case "so": return soSearch(query);
            case "bing": return bingSearch(query);
            case "sogou": return sogouSearch(query);
            default: return null;
        }
    }

    // ==================== DeepSeek Search API ====================

    /**
     * 使用 DeepSeek Search API 搜索。
     * POST https://api.deepseek.com/v1/tools/search
     * Body: {"query":"...","count":5,"need_content":true}
     * Response: {"results":[{"title":"...","url":"...","snippet":"...","summary":"...","content":"..."}]}
     */
    private static String deepseekSearch(String query, String apiKey) {
        try {
            String body = "{\"query\":\"" + escapeJson(query)
                    + "\",\"count\":" + MAX_RESULTS + ",\"need_content\":true}";

            HttpURLConnection conn = (HttpURLConnection) new URL(DEEPSEEK_SEARCH_URL).openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setDoOutput(true);

            java.io.OutputStreamWriter w = new java.io.OutputStreamWriter(
                    conn.getOutputStream(), StandardCharsets.UTF_8);
            w.write(body);
            w.close();

            int code = conn.getResponseCode();
            if (code != 200) {
                // 读取错误体用于诊断
                String err = readErrorBody(conn);
                // ★ 第109批：DeepSeek 失败诊断（此前静默回退，key 无效/403 全黑盒）
                System.out.println("[WebSearchTool] DeepSeek Search HTTP " + code
                        + " errBody=" + (err == null ? "" : err.substring(0, Math.min(200, err.length()))));
                return null; // 回退到公开搜索
            }

            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder resp = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                resp.append(line);
            }
            reader.close();
            conn.disconnect();

            JsonObject json = JsonParser.parseString(resp.toString()).getAsJsonObject();
            if (!json.has("results")) return null;

            JsonArray results = json.getAsJsonArray("results");
            if (results.size() == 0) {
                // ★ 第109批：DeepSeek 200 但 0 结果（查询无命中，与失败区分）
                System.out.println("[WebSearchTool] DeepSeek Search 200 但 results 为空, query=" + query);
                return null;
            }

            StringBuilder sb = new StringBuilder();
            sb.append("搜索结果（共").append(results.size()).append("条）：\n");
            int n = Math.min(results.size(), MAX_RESULTS);
            for (int i = 0; i < n; i++) {
                JsonObject item = results.get(i).getAsJsonObject();
                String title = item.has("title") ? item.get("title").getAsString() : "无标题";
                String snippet = item.has("snippet") ? item.get("snippet").getAsString() : "";
                String summary = item.has("summary") ? item.get("summary").getAsString() : "";
                String content = item.has("content") ? item.get("content").getAsString() : "";

                sb.append(i + 1).append(". ").append(title).append("\n");
                if (!snippet.isEmpty()) sb.append("   摘要: ").append(snippet).append("\n");
                if (!summary.isEmpty()) sb.append("   总结: ").append(summary).append("\n");
                if (!content.isEmpty()) sb.append("   内容: ").append(content.substring(0, Math.min(500, content.length()))).append("\n");
            }
            return sb.toString();
        } catch (Exception e) {
            // ★ 第109批：DeepSeek 异常诊断
            System.out.println("[WebSearchTool] DeepSeek Search 异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    // ==================== DeepSeek Fetch API ====================

    /**
     * 使用 DeepSeek Fetch API 抓取单个 URL，返回 Markdown 内容。
     * POST https://api.deepseek.com/v1/tools/fetch
     * Body: {"url":"..."}
     * Response: {"title":"...","content":"Markdown..."}
     */
    public static String fetchUrl(String url, String apiKey) {
        if (url == null || url.isEmpty()) return null;
        // ★ 第110批：wiki 域名走直抓（无需 key，CF 放行 Java UA）——DeepSeek 不可用时仍能抓 wiki
        if (url.contains("zh.minecraft.wiki")) {
            String wikiResult = mcWikiFetch(url);
            if (wikiResult != null) return wikiResult;
        }
        if (apiKey == null || apiKey.isEmpty()) return null;
        return deepseekFetch(url, apiKey);
    }

    /** DeepSeek Fetch（原 fetchUrl 的 DeepSeek 分支，改名为内部方法） */
    private static String deepseekFetch(String url, String apiKey) {
        try {
            String body = "{\"url\":\"" + escapeJson(url) + "\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(DEEPSEEK_FETCH_URL).openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setDoOutput(true);

            java.io.OutputStreamWriter w = new java.io.OutputStreamWriter(
                    conn.getOutputStream(), StandardCharsets.UTF_8);
            w.write(body);
            w.close();

            int code = conn.getResponseCode();
            if (code != 200) {
                String err = readErrorBody(conn);
                System.out.println("[WebSearchTool] DeepSeek Fetch HTTP " + code
                        + " errBody=" + (err == null ? "" : err.substring(0, Math.min(200, err.length()))));
                return null;
            }

            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder resp = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                resp.append(line);
            }
            reader.close();
            conn.disconnect();

            JsonObject json = JsonParser.parseString(resp.toString()).getAsJsonObject();
            String title = json.has("title") ? json.get("title").getAsString() : "";
            String content = json.has("content") ? json.get("content").getAsString() : "";
            if (content.isEmpty()) return null;
            return title.isEmpty() ? content : title + "\n\n" + content;
        } catch (Exception e) {
            System.out.println("[WebSearchTool] DeepSeek Fetch 异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    // ==================== 公开搜索后端（第109批） ====================

    /**
     * ★ 第110批：中文 Minecraft Wiki 搜索（zh.minecraft.wiki）。
     * 接口：?search=关键词&title=Special%3ASearch&profile=advanced&fulltext=1&ns0=1...
     * 结构：li.mw-search-result > div.mw-search-result-heading > a(href,标题) + div.searchresult(摘要)
     * ⚠️ 必须用 WIKI_UA（Java UA）——Cloudflare 对浏览器 UA 发 JS 挑战返回 403。
     */
    private static String mcWikiSearch(String query) {
        try {
            String url = WIKI_SEARCH_URL
                    + URLEncoder.encode(query, StandardCharsets.UTF_8.name()).replace("+", "%20")
                    + WIKI_SEARCH_PARAMS;
            String html = httpGet(url, WIKI_UA, WIKI_CONNECT_TIMEOUT_MS, WIKI_READ_TIMEOUT_MS);
            if (html == null) return null;

            Pattern tp = Pattern.compile(
                    "<li class=\"mw-search-result[^\"]*\"[^>]*>.*?<div class=\"mw-search-result-heading\">\\s*<a href=\"([^\"]+)\"[^>]*>(.*?)</a>",
                    Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
            Matcher tm = tp.matcher(html);
            List<String> titles = new ArrayList<>();
            List<String> urls = new ArrayList<>();
            while (tm.find() && titles.size() < MAX_RESULTS) {
                String t = stripTags(tm.group(2));
                if (!t.isEmpty()) {
                    titles.add(t);
                    urls.add(tm.group(1));
                }
            }
            Pattern sp = Pattern.compile(
                    "<div class=\"searchresult\">(.*?)</div>",
                    Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
            Matcher sm = sp.matcher(html);
            List<String> snippets = new ArrayList<>();
            while (sm.find() && snippets.size() < MAX_RESULTS) {
                snippets.add(stripTags(sm.group(1)));
            }

            return buildResult("Minecraft Wiki", titles, snippets, urls);
        } catch (Exception e) {
            System.out.println("[WebSearchTool] Minecraft Wiki异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * ★ 第110批：抓取中文 Minecraft Wiki 文章页正文（zh.minecraft.wiki/w/标题）。
     * 提取 mw-content-ltr mw-parser-output 容器内正文（到 printfooter 为止），
     * 去注释/style/script/标签，截断到 4000 字（防上下文爆炸）。
     * ⚠️ 同 mcWikiSearch：必须用 WIKI_UA。
     */
    private static String mcWikiFetch(String url) {
        try {
            String encoded = encodeWikiUrl(url);
            String html = httpGet(encoded, WIKI_UA, WIKI_CONNECT_TIMEOUT_MS, WIKI_READ_TIMEOUT_MS);
            if (html == null) return null;

            int s = html.indexOf("<div class=\"mw-content-ltr mw-parser-output\"");
            if (s < 0) return null;
            s = html.indexOf('>', s) + 1;
            int e = html.indexOf("<div class=\"printfooter\"");
            if (e < 0 || e <= s) e = html.length();
            String body = html.substring(s, e);
            body = body.replaceAll("(?s)<!--.*?-->", "");
            body = body.replaceAll("(?s)<style[^>]*>.*?</style>", "");
            body = body.replaceAll("(?s)<script[^>]*>.*?</script>", "");
            body = stripTags(body);
            if (body.isEmpty()) return null;
            return body.length() > 4000 ? body.substring(0, 4000) + "…" : body;
        } catch (Exception e) {
            System.out.println("[WebSearchTool] Minecraft Wiki抓取异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    /** wiki URL 路径逐段编码（模型输出的 URL 可能含未编码中文，Java URL 不接受） */
    private static String encodeWikiUrl(String url) {
        if (url == null) return null;
        int schemeEnd = url.indexOf("://");
        if (schemeEnd < 0) return url;
        int pathStart = url.indexOf('/', schemeEnd + 3);
        if (pathStart < 0) return url;
        String base = url.substring(0, pathStart);
        String path = url.substring(pathStart);
        // ★ 修复：path 以 '/' 开头时首段为空串，必须保留段间斜杠，
        //   否则 base 尾部 '/' 丢失 → "zh.minecraft.wiki" + "w/..." = "zh.minecraft.wikiw/..."
        String[] segs = path.split("/", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < segs.length; i++) {
            if (i > 0) sb.append('/');
            try {
                sb.append(URLEncoder.encode(segs[i], StandardCharsets.UTF_8.name()));
            } catch (Exception e) {
                sb.append(segs[i]);
            }
        }
        return base + sb;
    }

    /**
     * 好搜(so.com) 搜索。实测摘要最全（含百科/金字塔等级等正文片段），质量最高，排第一。
     * 页面结构：<h3 class="res-title"><a href="...">标题</a></h3> + <p class="res-desc">摘要</p>
     */
    private static String soSearch(String query) {
        try {
            String url = "https://www.so.com/s?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8.name());
            String html = httpGet(url);
            if (html == null) return null;

            // 标题+链接
            Pattern tp = Pattern.compile(
                    "<h3[^>]*class=\"[^\"]*res-title[^\"]*\"[^>]*>\\s*<a[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>",
                    Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
            Matcher tm = tp.matcher(html);
            List<String> titles = new ArrayList<>();
            List<String> urls = new ArrayList<>();
            while (tm.find() && titles.size() < MAX_RESULTS) {
                String t = stripTags(tm.group(2));
                if (!t.isEmpty()) {
                    titles.add(t);
                    urls.add(tm.group(1));
                }
            }
            // 摘要（res-desc，与标题按序对应；数量可能略少，缺失留空）
            Pattern sp = Pattern.compile(
                    "<p[^>]*class=\"[^\"]*res-desc[^\"]*\"[^>]*>(.*?)</p>",
                    Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
            Matcher sm = sp.matcher(html);
            List<String> snippets = new ArrayList<>();
            while (sm.find() && snippets.size() < MAX_RESULTS) {
                snippets.add(stripTags(sm.group(1)));
            }

            return buildResult("好搜", titles, snippets, urls);
        } catch (Exception e) {
            System.out.println("[WebSearchTool] 好搜异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Bing(cn.bing.com) 搜索。标题稳定，摘要常缺（无 <p> 时留空）。
     * 页面结构：<li class="b_algo"><h2><a href="...">标题</a></h2>...<p>摘要</p>
     */
    private static String bingSearch(String query) {
        try {
            String url = "https://cn.bing.com/search?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8.name());
            String html = httpGet(url);
            if (html == null) return null;

            Pattern tp = Pattern.compile(
                    "<li class=\"b_algo\".*?<h2><a[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>",
                    Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
            Matcher tm = tp.matcher(html);
            List<String> titles = new ArrayList<>();
            List<String> urls = new ArrayList<>();
            List<String> snippets = new ArrayList<>();
            while (tm.find() && titles.size() < MAX_RESULTS) {
                String t = stripTags(tm.group(2));
                if (!t.isEmpty()) {
                    titles.add(t);
                    urls.add(tm.group(1));
                    // 摘要：该 li 内首个 <p>（可能没有）
                    int liEnd = html.indexOf("</li>", tm.end());
                    String li = liEnd > 0 ? html.substring(tm.start(), liEnd) : "";
                    Matcher sm = Pattern.compile("<p[^>]*>(.*?)</p>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(li);
                    snippets.add(sm.find() ? stripTags(sm.group(1)) : "");
                }
            }

            return buildResult("Bing", titles, snippets, urls);
        } catch (Exception e) {
            System.out.println("[WebSearchTool] Bing异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * 搜狗(sogou.com) 搜索。仅标题稳定（摘要结构多变），作为最后兜底。
     * 页面结构：<h3><a href="...">标题</a></h3>
     */
    private static String sogouSearch(String query) {
        try {
            String url = "https://www.sogou.com/web?query=" + URLEncoder.encode(query, StandardCharsets.UTF_8.name());
            String html = httpGet(url);
            if (html == null) return null;

            Pattern tp = Pattern.compile(
                    "<h3[^>]*>\\s*<a[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>",
                    Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
            Matcher tm = tp.matcher(html);
            List<String> titles = new ArrayList<>();
            List<String> urls = new ArrayList<>();
            List<String> snippets = new ArrayList<>();
            while (tm.find() && titles.size() < MAX_RESULTS) {
                String t = stripTags(tm.group(2));
                if (!t.isEmpty()) {
                    titles.add(t);
                    urls.add(tm.group(1));
                    snippets.add("");
                }
            }

            return buildResult("搜狗", titles, snippets, urls);
        } catch (Exception e) {
            System.out.println("[WebSearchTool] 搜狗异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    /** 统一拼装结果文本；无结果返回 null */
    private static String buildResult(String backend, List<String> titles, List<String> snippets, List<String> urls) {
        if (titles.isEmpty()) {
            System.out.println("[WebSearchTool] " + backend + " 解析 0 条结果");
            return null;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("搜索结果（共").append(titles.size()).append("条，来源:").append(backend).append("）：\n");
        for (int i = 0; i < titles.size(); i++) {
            sb.append(i + 1).append(". ").append(titles.get(i)).append("\n");
            if (i < snippets.size() && !snippets.get(i).isEmpty()) {
                sb.append("   摘要: ").append(snippets.get(i)).append("\n");
            }
            if (i < urls.size() && !urls.get(i).isEmpty()) {
                sb.append("   链接: ").append(urls.get(i)).append("\n");
            }
        }
        return sb.toString();
    }

    /** GET 请求拉整页；非 200 或异常返回 null（调用方决定下一个后端） */
    private static String httpGet(String urlStr) throws Exception {
        return httpGet(urlStr, USER_AGENT, TIMEOUT_MS, TIMEOUT_MS);
    }

    /** GET 请求拉整页（自定义 UA——wiki 必须用 Java UA 过 Cloudflare） */
    private static String httpGet(String urlStr, String ua) throws Exception {
        return httpGet(urlStr, ua, TIMEOUT_MS, TIMEOUT_MS);
    }

    /** GET 请求拉整页（自定义 UA + 独立 connect/read 超时——wiki 快速 fallthrough） */
    private static String httpGet(String urlStr, String ua, int connectTimeout, int readTimeout) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("GET");
        conn.setRequestProperty("User-Agent", ua);
        conn.setRequestProperty("Accept", "text/html");
        conn.setConnectTimeout(connectTimeout);
        conn.setReadTimeout(readTimeout);

        int code = conn.getResponseCode();
        if (code != 200) {
            String err = readErrorBody(conn);
            System.out.println("[WebSearchTool] HTTP " + code + " url=" + urlStr
                    + " errBody=" + (err == null ? "" : err.substring(0, Math.min(200, err.length()))));
            return null;
        }

        BufferedReader reader = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
        StringBuilder html = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            html.append(line).append("\n");
        }
        reader.close();
        conn.disconnect();
        return html.toString();
    }

    /** 读取 HTTP 错误响应体（用于诊断） */
    private static String readErrorBody(HttpURLConnection conn) {
        try {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getErrorStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            reader.close();
            return sb.toString();
        } catch (Exception e) {
            return "(无法读取错误体)";
        }
    }

    /** JSON 字符串转义 */
    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    /** 去除 HTML 标签和转义字符 */
    private static String stripTags(String html) {
        String s = html.replaceAll("<[^>]+>", "");
        // ★ 第110批：wiki 残留清理——数字实体(&#160; &#8220;)、wiki 链接语法([[ ]])
        s = s.replaceAll("&#\\d+;", " ");
        s = s.replace("[[", "").replace("]]", "");
        s = s.replaceAll("&amp;", "&")
                .replaceAll("&lt;", "<")
                .replaceAll("&gt;", ">")
                .replaceAll("&quot;", "\"")
                .replaceAll("&#x27;", "'")
                .replaceAll("&#39;", "'")
                .replaceAll("&nbsp;", " ");
        // 实体还原后可能再生出标签（如 &lt;dataTag&gt; → <dataTag>），再去一次
        s = s.replaceAll("<[^>]+>", " ");
        return s.replaceAll("\\s+", " ").trim();
    }
}

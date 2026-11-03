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
 * 联网搜索工具（第74批，2026-11-03）。
 * <p>
 * 提供两种搜索后端：
 * <ul>
 *   <li><b>DeepSeek Search API</b>（优先）：POST https://api.deepseek.com/v1/tools/search
 *       与聊天 API 共用 Bearer key，返回结构化 JSON（title/url/snippet/summary/content）。</li>
 *   <li><b>DuckDuckGo HTML</b>（兜底）：无需 API key，解析 HTML 搜索结果页。</li>
 * </ul>
 * 同时提供 DeepSeek Fetch API（POST /v1/tools/fetch）抓取单页 URL 返回 Markdown。
 * <p>
 * 由 AIChatManager 的简易 agent 循环调用。
 */
public class WebSearchTool {

    private static final int MAX_RESULTS = 5;
    private static final int TIMEOUT_MS = 10000;
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    private static final String DEEPSEEK_SEARCH_URL = "https://api.deepseek.com/v1/tools/search";
    private static final String DEEPSEEK_FETCH_URL = "https://api.deepseek.com/v1/tools/fetch";

    /**
     * 联网搜索，返回摘要结果文本。
     * 优先用 DeepSeek Search API（如果有 key），否则回退到 DuckDuckGo HTML。
     *
     * @param query      搜索关键词
     * @param apiKey     DeepSeek API key（可为 null/空，则回退 DDG）
     * @return 搜索结果摘要文本；全部失败返回 null
     */
    public static String search(String query, String apiKey) {
        if (query == null || query.trim().isEmpty()) return null;

        // 优先：DeepSeek Search API
        if (apiKey != null && !apiKey.isEmpty()) {
            String dsResult = deepseekSearch(query, apiKey);
            if (dsResult != null) return dsResult;
        }

        // 兜底：DuckDuckGo HTML
        return duckDuckGoSearch(query);
    }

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
                return null; // 回退到 DDG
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
            if (results.size() == 0) return null;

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
            return null;
        }
    }

    /**
     * 使用 DeepSeek Fetch API 抓取单个 URL，返回 Markdown 内容。
     * POST https://api.deepseek.com/v1/tools/fetch
     * Body: {"url":"..."}
     * Response: {"title":"...","content":"Markdown..."}
     */
    public static String fetchUrl(String url, String apiKey) {
        if (url == null || url.isEmpty() || apiKey == null || apiKey.isEmpty()) return null;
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
            if (code != 200) return null;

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
            return null;
        }
    }

    /** DuckDuckGo HTML 搜索兜底 */
    private static String duckDuckGoSearch(String query) {
        try {
            String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8.name());
            String url = "https://html.duckduckgo.com/html/?q=" + encoded;

            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("Accept", "text/html");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);

            int code = conn.getResponseCode();
            if (code != 200) return null;

            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder html = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                html.append(line).append("\n");
            }
            reader.close();
            conn.disconnect();

            return parseDdgResults(html.toString());
        } catch (Exception e) {
            return null;
        }
    }

    /** 解析 DuckDuckGo HTML 搜索结果页 */
    private static String parseDdgResults(String html) {
        List<String> titles = new ArrayList<>();
        List<String> snippets = new ArrayList<>();

        Pattern titlePattern = Pattern.compile(
                "<a[^>]*class=\"result__a\"[^>]*>(.*?)</a>", Pattern.DOTALL);
        Pattern snippetPattern = Pattern.compile(
                "<a[^>]*class=\"result__snippet\"[^>]*>(.*?)</a>", Pattern.DOTALL);

        Matcher tm = titlePattern.matcher(html);
        Matcher sm = snippetPattern.matcher(html);

        while (tm.find() && titles.size() < MAX_RESULTS) {
            titles.add(stripTags(tm.group(1)));
        }
        while (sm.find() && snippets.size() < MAX_RESULTS) {
            snippets.add(stripTags(sm.group(1)));
        }

        int n = Math.min(titles.size(), snippets.size());
        if (n == 0) return null;

        StringBuilder sb = new StringBuilder();
        sb.append("搜索结果（共").append(n).append("条）：\n");
        for (int i = 0; i < n; i++) {
            sb.append(i + 1).append(". ").append(titles.get(i)).append("\n");
            sb.append("   ").append(snippets.get(i)).append("\n");
        }
        return sb.toString();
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
        return html.replaceAll("<[^>]+>", "")
                .replaceAll("&amp;", "&")
                .replaceAll("&lt;", "<")
                .replaceAll("&gt;", ">")
                .replaceAll("&quot;", "\"")
                .replaceAll("&#x27;", "'")
                .replaceAll("&#39;", "'")
                .replaceAll("&nbsp;", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }
}

package Sdf1_login;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * IP归属地查询管理器（七级供应商链）
 * 供应商顺序：uapipro → ip9 → ip-api → ip-sb → ipinfo → ipwhois → 夏柔API(aa1.cn兜底)
 * 配置文件：插件数据目录 ./ipapi/ipcfg.json
 * uapipro 的 key 同时读 ./机器翻译/key.txt 和 ./ipapi/ipcfg.json 的 key.uapipro
 */
public class IpApiManager {

    private static final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    // ipcfg.json 配置
    private static volatile com.google.gson.JsonObject ipCfg = null;
    private static volatile boolean ipCfgLoaded = false;

    // 内存缓存
    private static final ConcurrentHashMap<String, String> cache = new ConcurrentHashMap<>();

    /**
     * 加载 ipcfg.json 配置（Main.onEnable 调用）
     */
    public static void loadConfig(File dataFolder) {
        try {
            File cfgFile = new File(dataFolder, "ipapi" + File.separator + "ipcfg.json");
            if (cfgFile.exists()) {
                String content = new String(Files.readAllBytes(cfgFile.toPath()), StandardCharsets.UTF_8);
                ipCfg = com.google.gson.JsonParser.parseString(content).getAsJsonObject();
            } else {
                ipCfg = new com.google.gson.JsonObject();
            }
            ipCfgLoaded = true;
            Bukkit.getLogger().info("[IpApi] ipcfg.json 加载完成: " + (ipCfg != null && ipCfg.size() > 0 ? "已加载" : "空配置"));
        } catch (Exception e) {
            Bukkit.getLogger().warning("[IpApi] 读取 ipcfg.json 失败: " + e.getMessage());
            ipCfg = new com.google.gson.JsonObject();
            ipCfgLoaded = true;
        }
    }

    /**
     * 获取配置中的 key 值
     */
    private static String getKey(String provider) {
        if (ipCfg == null) return null;
        com.google.gson.JsonElement keyEl = ipCfg.get("key");
        if (keyEl == null || !keyEl.isJsonObject()) return null;
        com.google.gson.JsonObject keyObj = keyEl.getAsJsonObject();
        com.google.gson.JsonElement val = keyObj.get(provider);
        if (val == null || val.isJsonNull()) return null;
        if (val.isJsonObject()) {
            // ip9 的 key 是 {baseurl, token} 对象
            com.google.gson.JsonObject m = val.getAsJsonObject();
            com.google.gson.JsonElement token = m.get("token");
            return (token == null || token.isJsonNull()) ? null : token.getAsString();
        }
        return val.getAsString();
    }

    /**
     * 获取 ip9 的 baseurl
     */
    private static String getIp9BaseUrl() {
        if (ipCfg == null) return "";
        com.google.gson.JsonElement keyEl = ipCfg.get("key");
        if (keyEl == null || !keyEl.isJsonObject()) return "";
        com.google.gson.JsonObject keyObj = keyEl.getAsJsonObject();
        com.google.gson.JsonElement ip9 = keyObj.get("ip9");
        if (ip9 == null || !ip9.isJsonObject()) return "";
        com.google.gson.JsonObject m = ip9.getAsJsonObject();
        com.google.gson.JsonElement bu = m.get("baseurl");
        return (bu == null || bu.isJsonNull()) ? "" : bu.getAsString();
    }

    /**
     * uapipro 的 key：从 ./机器翻译/key.txt 和 ./ipapi/ipcfg.json 两处读取
     * 优先用 ipcfg.json 的，没有再用 key.txt 的
     */
    private static volatile String uapiproKey = null;

    public static void loadUapiproKey(File dataFolder) {
        String key = null;
        // 1. 先读 ipcfg.json 的 key.uapipro
        if (ipCfg != null) {
            com.google.gson.JsonElement keyEl = ipCfg.get("key");
            if (keyEl != null && keyEl.isJsonObject()) {
                com.google.gson.JsonElement k = keyEl.getAsJsonObject().get("uapipro");
                if (k != null && !k.isJsonNull() && !k.getAsString().isEmpty()) {
                    key = k.getAsString();
                }
            }
        }
        // 2. ipcfg.json 没有，再读 机器翻译/key.txt
        if (key == null && dataFolder != null) {
            File f = new File(dataFolder, "机器翻译" + File.separator + "key.txt");
            if (f.exists()) {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        line = line.trim();
                        if (line.isEmpty() || line.startsWith("#")) continue;
                        int eq = line.indexOf('=');
                        if (eq > 0 && line.substring(0, eq).trim().equalsIgnoreCase("key")) {
                            String val = line.substring(eq + 1).trim();
                            if (!val.isEmpty()) key = val;
                            break;
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        uapiproKey = key;
    }

    /** 供应商固定顺序（默认使用键提到最前，其余按此顺序顺延） */
    private static final String[] ALL_PROVIDERS = {
            "uapipro", "ip9", "ip-api", "ip-sb", "ipinfo", "ipwhois", "夏柔API"
    };

    /** 获取动态排序后的供应商链（默认使用提到最前，其余按固定顺序） */
    private static String[] getProviderChain() {
        String defaultProvider = "uapipro"; // ★ 兜底：ipcfg.json 解码失败或「默认使用」键缺失时，按预设顺序
        if (ipCfg != null) {
            com.google.gson.JsonElement dp = ipCfg.get("默认使用");
            if (dp != null && !dp.isJsonNull() && !dp.getAsString().isEmpty()) {
                defaultProvider = dp.getAsString();
            }
        }
        // 默认供应商提到最前，其余按固定顺序
        java.util.List<String> chain = new java.util.ArrayList<>();
        chain.add(defaultProvider);
        for (String p : ALL_PROVIDERS) {
            if (!p.equals(defaultProvider)) chain.add(p);
        }
        return chain.toArray(new String[0]);
    }

    /** 获取当前供应商链的 hash（用于缓存失效：链变了旧缓存自动作废） */
    private static String getChainHash() {
        String[] chain = getProviderChain();
        StringBuilder sb = new StringBuilder();
        for (String p : chain) { if (sb.length() > 0) sb.append(','); sb.append(p); }
        return Integer.toHexString(sb.toString().hashCode());
    }

    /**
     * 查询 IP 归属地（动态供应商链）
     * @return 归属地字符串，失败返回 null
     */
    public static String queryIpLocation(String ip) {
        if (ip == null || ip.isEmpty() || ip.equals("-") || ip.equals("127.0.0.1")
                || ip.startsWith("10.") || ip.startsWith("192.168.")) {
            return "内网IP";
        }
        // ★ 缓存 key 带 chain_hash：供应商链变更时旧缓存自动失效
        String chainHash = getChainHash();
        String cacheKey = ip + ":" + chainHash;
        String cached = cache.get(cacheKey);
        if (cached != null) {
            Bukkit.getLogger().info("[IpApi] cache hit: " + ip + " -> " + cached + " (chainHash=" + chainHash + ")");
            return cached;
        }

        // 按动态排序的供应商链依次尝试
        String[] chain = getProviderChain();
        Bukkit.getLogger().info("[IpApi] query: " + ip + " chain=" + java.util.Arrays.toString(chain) + " hash=" + chainHash);
        for (String provider : chain) {
            String result = queryViaProvider(provider, ip);
            Bukkit.getLogger().info("[IpApi]   " + provider + " -> " + (result == null ? "null" : result));
            if (result != null) { cache.put(cacheKey, result); return result; }
        }
        return null;
    }

    /** 按供应商名分发查询 */
    private static String queryViaProvider(String provider, String ip) {
        switch (provider) {
            case "uapipro":    return queryViaUapipro(ip);
            case "ip9":        return queryViaIp9(ip);
            case "ip-api":     return queryViaIpApi(ip);
            case "ip-sb":      return queryViaIpSb(ip);
            case "ipinfo":     return queryViaIpinfo(ip);
            case "ipwhois":    return queryViaIpwhois(ip);
            case "夏柔API":     return queryViaAa1(ip);
            default:           return null;
        }
    }

    // ========== 供应商1: uapipro (uapis.cn) ==========
    private static String queryViaUapipro(String ip) {
        try {
            String url = "https://uapis.cn/api/v1/network/ipinfo?ip=" + ip;
            HttpRequest.Builder b = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Accept", "application/json")
                    .header("User-Agent", "Mozilla/5.0")
                    .timeout(Duration.ofSeconds(3))
                    .GET();
            if (uapiproKey != null && !uapiproKey.isEmpty()) {
                b.header("Authorization", "Bearer " + uapiproKey);
            }
            HttpResponse<String> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                String json = resp.body();
                com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
                if (obj.has("region") && !obj.get("region").getAsString().isEmpty()
                        && !obj.get("region").getAsString().contains("China")) {
                    // ★ 去掉"中国 "前缀 + 内部分隔空格，拼成"内蒙古呼和浩特"格式（适配校验函数）
                    String region = obj.get("region").getAsString().trim();
                    if (region.startsWith("中国 ")) region = region.substring(3);
                    region = region.replace(" ", "");
                    String loc = region;
                    if (obj.has("isp") && !obj.get("isp").getAsString().isEmpty()) {
                        loc += " " + obj.get("isp").getAsString();
                    }
                    if (isValidFormat(loc)) return loc;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ========== 供应商2: ip9 (ip9.com.cn) ==========
    private static String queryViaIp9(String ip) {
        try {
            String baseUrl = getIp9BaseUrl();
            String url;
            if (!baseUrl.isEmpty()) {
                // 付费端点
                url = baseUrl + (baseUrl.contains("?") ? "&" : "?") + "ip=" + ip;
            } else {
                // 公共端点
                url = "https://ip9.com.cn/get?ip=" + ip;
            }
            URL u = new URL(url);
            HttpURLConnection conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 SDF1_IP_Lookup/1.0");
            if (!baseUrl.isEmpty()) {
                String token = getKey("ip9");
                if (token != null) conn.setRequestProperty("Authorization", "Bearer " + token);
            }
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                String json = sb.toString();
                com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
                if (obj.has("ret") && obj.get("ret").getAsInt() == 200) {
                    com.google.gson.JsonElement dataEl = obj.get("data");
                    com.google.gson.JsonObject item = null;
                    if (dataEl.isJsonArray() && dataEl.getAsJsonArray().size() > 0) {
                        item = dataEl.getAsJsonArray().get(0).getAsJsonObject();
                    } else if (dataEl.isJsonObject()) {
                        item = dataEl.getAsJsonObject();
                    }
                    if (item != null) {
                        StringBuilder loc = new StringBuilder();
                        if (item.has("prov")) loc.append(item.get("prov").getAsString());
                        if (item.has("city")) loc.append(item.get("city").getAsString());
                        if (item.has("isp")) loc.append(" ").append(item.get("isp").getAsString());
                        String s = loc.toString().trim();
                        if (isValidFormat(s)) return s;
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ========== 供应商3: ip-api (ip-api.com) ==========
    private static String queryViaIpApi(String ip) {
        try {
            String url = "http://ip-api.com/json/" + ip + "?lang=zh-CN&fields=status,country,regionName,city,isp";
            URL u = new URL(url);
            HttpURLConnection conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 SDF1_IP_Lookup/1.0");
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                String json = sb.toString();
                com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
                if (obj.has("status") && "success".equals(obj.get("status").getAsString())) {
                    StringBuilder loc = new StringBuilder();
                    // ★ 不拼 country（"中国"前缀），直接省+市+运营商
                    if (obj.has("regionName") && !obj.get("regionName").getAsString().isEmpty())
                        loc.append(obj.get("regionName").getAsString());
                    if (obj.has("city") && !obj.get("city").getAsString().isEmpty())
                        loc.append(" ").append(obj.get("city").getAsString());
                    if (obj.has("isp") && !obj.get("isp").getAsString().isEmpty())
                        loc.append(" ").append(obj.get("isp").getAsString());
                    String s = loc.toString().trim();
                    if (isValidFormat(s)) return s;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ========== 供应商4: ip.sb ==========
    private static String queryViaIpSb(String ip) {
        try {
            String url = "https://api.ip.sb/geoip/" + ip;
            URL u = new URL(url);
            HttpURLConnection conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 SDF1_IP_Lookup/1.0");
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                String json = sb.toString();
                com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
                if (obj.has("country") && !obj.get("country").getAsString().isEmpty()) {
                    StringBuilder loc = new StringBuilder();
                    // ★ 不拼 country（"China"前缀），直接 region+city+org
                    if (obj.has("region") && !obj.get("region").getAsString().isEmpty())
                        loc.append(obj.get("region").getAsString());
                    if (obj.has("city") && !obj.get("city").getAsString().isEmpty())
                        loc.append(" ").append(obj.get("city").getAsString());
                    if (obj.has("organization") && !obj.get("organization").getAsString().isEmpty())
                        loc.append(" ").append(obj.get("organization").getAsString());
                    String s = loc.toString().trim();
                    if (isValidFormat(s)) return s;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ========== 供应商5: ipinfo (ipinfo.io) ==========
    private static String queryViaIpinfo(String ip) {
        try {
            String key = getKey("ipinfo");
            String url = "https://ipinfo.io/" + ip + "/json";
            URL u = new URL(url);
            HttpURLConnection conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 SDF1_IP_Lookup/1.0");
            if (key != null) conn.setRequestProperty("Authorization", "Bearer " + key);
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                String json = sb.toString();
                com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
                if (obj.has("country") && !obj.get("country").getAsString().isEmpty()) {
                    StringBuilder loc = new StringBuilder();
                    // ★ 不拼 country（"CN"前缀），直接 region+city+org
                    if (obj.has("region") && !obj.get("region").getAsString().isEmpty())
                        loc.append(obj.get("region").getAsString());
                    if (obj.has("city") && !obj.get("city").getAsString().isEmpty())
                        loc.append(" ").append(obj.get("city").getAsString());
                    if (obj.has("org") && !obj.get("org").getAsString().isEmpty())
                        loc.append(" ").append(obj.get("org").getAsString());
                    String s = loc.toString().trim();
                    if (isValidFormat(s)) return s;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ========== 供应商6: ipwhois (ipwhois.io) ==========
    private static String queryViaIpwhois(String ip) {
        try {
            String key = getKey("ipwhois");
            String url = "https://ipwhois.io/json/" + ip;
            URL u = new URL(url);
            HttpURLConnection conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 SDF1_IP_Lookup/1.0");
            if (key != null) conn.setRequestProperty("Authorization", "Bearer " + key);
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                String json = sb.toString();
                com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
                if (obj.has("country") && !obj.get("country").getAsString().isEmpty()) {
                    StringBuilder loc = new StringBuilder();
                    // ★ 不拼 country（"China"前缀），直接 region+city+org
                    if (obj.has("region") && !obj.get("region").getAsString().isEmpty())
                        loc.append(obj.get("region").getAsString());
                    if (obj.has("city") && !obj.get("city").getAsString().isEmpty())
                        loc.append(" ").append(obj.get("city").getAsString());
                    if (obj.has("org") && !obj.get("org").getAsString().isEmpty())
                        loc.append(" ").append(obj.get("org").getAsString());
                    String s = loc.toString().trim();
                    if (isValidFormat(s)) return s;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ========== 供应商7: 夏柔API aa1.cn（兜底） ==========
    private static String queryViaAa1(String ip) {
        try {
            String url = "https://v.api.aa1.cn/api/ipcha-baidu/?ip=" + ip;
            URL u = new URL(url);
            HttpURLConnection conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 SDF1_IP_Lookup/1.0");
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                String json = sb.toString();
                com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
                if (obj.has("code") && obj.get("code").getAsInt() == 1
                        && obj.has("ip_add") && !obj.get("ip_add").getAsString().isEmpty()
                        && !obj.get("ip_add").getAsString().startsWith("中国 ")) {
                    String loc = obj.get("ip_add").getAsString().trim();
                    if (isValidFormat(loc)) return loc;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * 格式校验：非空、非英文格式、含中文即可（不限定具体省/市名，避免内蒙古/呼和浩特等漏判）
     */
    private static boolean isValidFormat(String loc) {
        if (loc == null || loc.isEmpty()) return false;
        if (loc.startsWith("China")) return false;
        if (loc.startsWith("中国 -") || loc.startsWith("中国 - -")) return false;
        // 含中文即认为有效（不限定具体省/市关键词，覆盖内蒙古/呼和浩特等）
        for (int i = 0; i < loc.length(); i++) {
            char c = loc.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return true; // CJK 统一汉字
        }
        return false;
    }
}

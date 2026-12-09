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

    /** ★ 英文地名→中文翻译表（ipinfo/ipwhois/ip-sb 等返回英文时翻译） */
    private static final java.util.Map<String, String> EN2CN = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    static {
        // 直辖市
        EN2CN.put("Beijing", "北京"); EN2CN.put("Shanghai", "上海");
        EN2CN.put("Tianjin", "天津"); EN2CN.put("Chongqing", "重庆");
        // 省份
        EN2CN.put("Hebei", "河北"); EN2CN.put("Shanxi", "山西");
        EN2CN.put("Liaoning", "辽宁"); EN2CN.put("Jilin", "吉林");
        EN2CN.put("Heilongjiang", "黑龙江"); EN2CN.put("Jiangsu", "江苏");
        EN2CN.put("Zhejiang", "浙江"); EN2CN.put("Anhui", "安徽");
        EN2CN.put("Fujian", "福建"); EN2CN.put("Jiangxi", "江西");
        EN2CN.put("Shandong", "山东"); EN2CN.put("Henan", "河南");
        EN2CN.put("Hubei", "湖北"); EN2CN.put("Hunan", "湖南");
        EN2CN.put("Guangdong", "广东"); EN2CN.put("Hainan", "海南");
        EN2CN.put("Sichuan", "四川"); EN2CN.put("Guizhou", "贵州");
        EN2CN.put("Yunnan", "云南"); EN2CN.put("Shaanxi", "陕西");
        EN2CN.put("Gansu", "甘肃"); EN2CN.put("Qinghai", "青海");
        EN2CN.put("Inner Mongolia", "内蒙古"); EN2CN.put("Neimenggu", "内蒙古");
        EN2CN.put("Guangxi", "广西"); EN2CN.put("Tibet", "西藏");
        EN2CN.put("Xizang", "西藏"); EN2CN.put("Ningxia", "宁夏");
        EN2CN.put("Xinjiang", "新疆"); EN2CN.put("Taiwan", "台湾");
        EN2CN.put("Hong Kong", "香港"); EN2CN.put("Macau", "澳门");
        // 常见城市
        EN2CN.put("Guangzhou", "广州"); EN2CN.put("Shenzhen", "深圳");
        EN2CN.put("Dongguan", "东莞"); EN2CN.put("Foshan", "佛山");
        EN2CN.put("Zhuhai", "珠海"); EN2CN.put("Nanjing", "南京");
        EN2CN.put("Hangzhou", "杭州"); EN2CN.put("Chengdu", "成都");
        EN2CN.put("Wuhan", "武汉"); EN2CN.put("Changsha", "长沙");
        EN2CN.put("Zhengzhou", "郑州"); EN2CN.put("Jinan", "济南");
        EN2CN.put("Qingdao", "青岛"); EN2CN.put("Tianjin", "天津");
        EN2CN.put("Suzhou", "苏州"); EN2CN.put("Wuxi", "无锡");
        EN2CN.put("Ningbo", "宁波"); EN2CN.put("Xiamen", "厦门");
        EN2CN.put("Changchun", "长春"); EN2CN.put("Harbin", "哈尔滨");
        EN2CN.put("Shenyang", "沈阳"); EN2CN.put("Dalian", "大连");
        EN2CN.put("Shijiazhuang", "石家庄"); EN2CN.put("Taiyuan", "太原");
        EN2CN.put("Hohhot", "呼和浩特"); EN2CN.put("Guiyang", "贵阳");
        EN2CN.put("Kunming", "昆明"); EN2CN.put("Xi'an", "西安");
        EN2CN.put("Lanzhou", "兰州"); EN2CN.put("Xining", "西宁");
        EN2CN.put("Nanning", "南宁"); EN2CN.put("Haikou", "海口");
        EN2CN.put("Urumqi", "乌鲁木齐"); EN2CN.put("Lhasa", "拉萨");
        EN2CN.put("Yinchuan", "银川"); EN2CN.put("Hefei", "合肥");
        EN2CN.put("Nanchang", "南昌"); EN2CN.put("Fuzhou", "福州");
        EN2CN.put("Nanchang", "南昌"); EN2CN.put("Wuhan", "武汉");
        // 运营商
        EN2CN.put("China Telecom", "电信"); EN2CN.put("China Unicom", "联通");
        EN2CN.put("China Mobile", "移动"); EN2CN.put("China Tietong", "铁通");
        EN2CN.put("Telecom", "电信"); EN2CN.put("Unicom", "联通");
        EN2CN.put("Mobile", "移动"); EN2CN.put("Tietong", "铁通");
        EN2CN.put("China", ""); // ★ 国家名不是省名，翻译为空
        // ★ 英文公司名后缀/长尾词 → 空（剥离残留英文）
        EN2CN.put("Communications", "");
        EN2CN.put("Communication", "");
        EN2CN.put("Group", "");
        EN2CN.put("Co.", "");
        EN2CN.put("Ltd.", "");
        EN2CN.put("Limited", "");
        EN2CN.put("Corporation", "");
        EN2CN.put("Corp", "");
        EN2CN.put("Inc", "");
        EN2CN.put("LLC", "");
        EN2CN.put("Inc.", "");
        EN2CN.put("Co", "");
        EN2CN.put("Ltd", "");
        EN2CN.put("Co.,", "");
        EN2CN.put("Company", "");
        EN2CN.put("Company,", "");
        EN2CN.put("Enterprise", "");
        EN2CN.put("Enterprises", "");
        EN2CN.put("Pte", "");
        EN2CN.put("Pte.", "");
        EN2CN.put("Sdn", "");
        EN2CN.put("Bhd", "");
        EN2CN.put("AG", "");
        EN2CN.put("GmbH", "");
        EN2CN.put("SA", "");
        EN2CN.put("NV", "");
        EN2CN.put("BV", "");
        EN2CN.put("PLC", "");
        EN2CN.put("LP", "");
        EN2CN.put("LLP", "");
        EN2CN.put("Ltd,", "");
        EN2CN.put("Network", "");
        EN2CN.put("Network Technologies", "");
        EN2CN.put("Technologies", "");
        EN2CN.put("Technology", "");
        // ★ 不覆盖 Telecom/Unicom（它们是运营商名不是公司后缀，映射为空会覆盖之前的"电信"/"联通"）
        EN2CN.put("Telecommunications", "");
        EN2CN.put("Broadband", "");
        EN2CN.put("Wireless", "");
        EN2CN.put("Internet", "");
        EN2CN.put("Services", "");
        EN2CN.put("Service", "");
        EN2CN.put("Solutions", "");
        EN2CN.put("Solution", "");
        EN2CN.put("Systems", "");
        EN2CN.put("System", "");
        EN2CN.put("Holding", "");
        EN2CN.put("Holdings", "");
        EN2CN.put("China Mobile Communications", "");
        EN2CN.put("China Telecom Corporation", "");
        // ★ 2026-12-09 补漏：骨干网名/公司后缀变体
        EN2CN.put("China169", "");     // 联通骨干网 ASN 名
        EN2CN.put("Backbone", "");     // 骨干网
        EN2CN.put("Co.,Ltd", "");     // 公司后缀（无空格连写）
        EN2CN.put("Chinanet", "电信"); // 电信骨干网名→电信
    }

    /** 英文地名翻译为中文（逐词替换，未命中保留原文） */
    private static String translateEnToCn(String loc) {
        if (loc == null || loc.isEmpty()) return loc;
        // ★ 去掉 AS 号（如 "AS140638 China Telecom" → "China Telecom"）
        loc = loc.replaceAll("\\bAS\\d+\\b", "").trim();
        if (loc.isEmpty()) return loc;
        // 按空格分词，逐词翻译——中文词不在映射表里自然保留，英文词命中翻译
        String[] parts = loc.split("\\s+");
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (String part : parts) {
            String cn = EN2CN.get(part);
            if (cn != null && cn.isEmpty()) continue; // ★ 翻译为空则跳过（如"China"）
            if (cn != null) {
                if (!first) sb.append(" ");
                sb.append(cn);
                first = false;
            } else {
                if (!first) sb.append(" ");
                sb.append(part);
                first = false;
            }
        }
        return sb.toString().trim();
    }

    /**
     * 加载 ipcfg.json 配置（Main.onEnable 调用）
     * ★ 启动后验证键完整性：缺失则从 .bak 或 JAR 模板恢复
     */
    public static void loadConfig(File dataFolder) {
        cache.clear(); // ★ 清缓存——配置重载后旧 chain 的缓存全部作废
        try {
            File cfgFile = new File(dataFolder, "ipapi" + File.separator + "ipcfg.json");
            if (cfgFile.exists()) {
                String content = new String(Files.readAllBytes(cfgFile.toPath()), StandardCharsets.UTF_8);
                ipCfg = com.google.gson.JsonParser.parseString(content).getAsJsonObject();
                // ★ 验证键完整性：key 对象必须有 uapipro、ip9、ipwhois
                com.google.gson.JsonElement keyEl = ipCfg.get("key");
                if (keyEl == null || !keyEl.isJsonObject()) {
                    Bukkit.getLogger().warning("[IpApi] ipcfg.json key 对象缺失或损坏，尝试恢复...");
                    restoreIpCfg(cfgFile, dataFolder);
                } else {
                    com.google.gson.JsonObject keyObj = keyEl.getAsJsonObject();
                    if (keyObj.get("uapipro") == null || keyObj.get("ip9") == null || keyObj.get("ipwhois") == null) {
                        Bukkit.getLogger().warning("[IpApi] ipcfg.json key 缺失字段(uapipro/ip9/ipwhois)，尝试恢复...");
                        restoreIpCfg(cfgFile, dataFolder);
                    }
                }
            } else {
                ipCfg = new com.google.gson.JsonObject();
            }
            ipCfgLoaded = true;
            Bukkit.getLogger().info("[IpApi] ipcfg.json 加载完成: " + (ipCfg != null && ipCfg.size() > 0 ? "已加载" : "空配置"));
            // ★ 初始化指纹（启动时记录，供后续动态懒加载比对）
            File cfgFile2 = new File(dataFolder, "ipapi" + File.separator + "ipcfg.json");
            if (cfgFile2.exists()) {
                cfgLastModified = cfgFile2.lastModified();
                cfgFileSize = cfgFile2.length();
                cfgFingerprintInitialized = true;
                cfgDataFolder = dataFolder;
            }
        } catch (Exception e) {
            Bukkit.getLogger().warning("[IpApi] 读取 ipcfg.json 失败: " + e.getMessage());
            ipCfg = new com.google.gson.JsonObject();
            ipCfgLoaded = true;
        }
    }

    /** ★ 从 .bak 或 JAR 模板恢复 ipcfg.json */
    private static void restoreIpCfg(File cfgFile, File dataFolder) {
        // 1. 尝试从 .bak 恢复
        File bakFile = new File(cfgFile.getParentFile(), cfgFile.getName() + ".bak");
        if (bakFile.exists()) {
            try {
                String bakContent = new String(Files.readAllBytes(bakFile.toPath()), StandardCharsets.UTF_8);
                com.google.gson.JsonObject bak = com.google.gson.JsonParser.parseString(bakContent).getAsJsonObject();
                com.google.gson.JsonElement bakKey = bak.get("key");
                if (bakKey != null && bakKey.isJsonObject()) {
                    com.google.gson.JsonObject bakKeyObj = bakKey.getAsJsonObject();
                    if (bakKeyObj.get("uapipro") != null && bakKeyObj.get("ip9") != null && bakKeyObj.get("ipwhois") != null) {
                        Files.write(cfgFile.toPath(), bakContent.getBytes(StandardCharsets.UTF_8));
                        ipCfg = bak;
                        Bukkit.getLogger().info("[IpApi] ipcfg.json 从 .bak 恢复成功");
                        return;
                    }
                }
            } catch (Exception e) {
                Bukkit.getLogger().warning("[IpApi] .bak 恢复失败: " + e.getMessage());
            }
        }
        // 2. 尝试从 JAR 模板恢复
        try {
            java.io.InputStream tpl = IpApiManager.class.getResourceAsStream("/ipapi/ipcfg.json");
            if (tpl != null) {
                byte[] tplBytes = tpl.readAllBytes();
                String tplContent = new String(tplBytes, StandardCharsets.UTF_8);
                Files.write(cfgFile.toPath(), tplBytes);
                ipCfg = com.google.gson.JsonParser.parseString(tplContent).getAsJsonObject();
                Bukkit.getLogger().info("[IpApi] ipcfg.json 从 JAR 模板恢复成功");
            }
        } catch (Exception e) {
            Bukkit.getLogger().warning("[IpApi] JAR 模板恢复失败: " + e.getMessage());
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
            "uapipro", "ip9", "ip-api", "ip-sb", "ipinfo", "ipwhois", "ipwho", "夏柔API"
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

    // ★ 动态懒加载：记录上次配置文件指纹（mtime+size），有变化→重载
    private static long cfgLastModified = 0;
    private static long cfgFileSize = 0;
    private static boolean cfgFingerprintInitialized = false;
    private static File cfgDataFolder = null;

    /** ★ 检查配置文件是否变化，有变化→重载配置+清缓存+联动机器翻译 */
    private static void checkConfigReload(File dataFolder) {
        File cfgFile = new File(dataFolder, "ipapi" + File.separator + "ipcfg.json");
        if (!cfgFile.exists()) return;
        long mtime = cfgFile.lastModified();
        long size = cfgFile.length();
        if (!cfgFingerprintInitialized) {
            cfgLastModified = mtime;
            cfgFileSize = size;
            cfgFingerprintInitialized = true;
            cfgDataFolder = dataFolder;
            return;
        }
        if (mtime == cfgLastModified && size == cfgFileSize) return; // 无变化
        // ★ 有变化→重载
        Bukkit.getLogger().info("[IpApi] ★ ipcfg.json 指纹变化(mtime=" + mtime + "/" + cfgLastModified + ", size=" + size + "/" + cfgFileSize + ")，重载配置+清缓存");
        cache.clear();
        loadConfig(dataFolder);
        loadUapiproKey(dataFolder);
        cfgLastModified = mtime;
        cfgFileSize = size;
        cfgDataFolder = dataFolder;
        // ★ 联动机器翻译：uapipro key 可能也变了
        if (cfgDataFolder != null) {
            try {
                Sdf1_login.MaterialTranslator.loadUapisKey(cfgDataFolder);
            } catch (Exception ignored) {}
        }
    }

    /**
     * 查询 IP 归属地（动态供应商链）
     * @return 归属地字符串，失败返回 null
     */
    public static String queryIpLocation(String ip, File dataFolder) {
        if (ip == null || ip.isEmpty() || ip.equals("-") || ip.equals("127.0.0.1")
                || ip.startsWith("10.") || ip.startsWith("192.168.")) {
            return "内网IP";
        }
        // ★ 动态懒加载：检查配置文件指纹
        checkConfigReload(dataFolder);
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
            if (result != null) {
                // ★ 英文结果翻译为中文
                String translated = translateEnToCn(result);
                if (!translated.equals(result)) {
                    Bukkit.getLogger().info("[IpApi]   translated: " + result + " -> " + translated);
                }
                cache.put(cacheKey, translated);
                return translated;
            }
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
            case "ipwho":      return queryViaIpwho(ip);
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
                if (obj.has("region") && !obj.get("region").getAsString().isEmpty()) {
                    // ★ 去掉"中国"前缀（含/不含空格）+ 内部分隔空格（仅中文region）
                    String region = obj.get("region").getAsString().trim();
                    if (region.startsWith("中国 ")) region = region.substring(3);
                    else if (region.startsWith("中国")) region = region.substring(2);
                    // ★ 英文region（如"China Beijing"）不走去空格逻辑，交给translateEnToCn翻译
                    if (!region.codePoints().anyMatch(cp -> cp >= 0x4e00 && cp <= 0x9fff)) {
                        // 纯英文：保留原样，translateEnToCn会翻译
                    } else {
                        // 中文：去掉内部分隔空格
                        region = region.replace(" ", "");
                    }
                    String loc = region;
                    if (obj.has("isp") && !obj.get("isp").getAsString().isEmpty()) {
                        loc += " " + obj.get("isp").getAsString();
                    }
                    if (isValidFormat(loc)) return loc;
                }
            }
        } catch (Exception e) {
            Bukkit.getLogger().info("[IpApi] uapipro EXCEPTION: " + e.getMessage());
        }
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
                    // ★ region="China" 是国家名不是省名，跳过
                    if (obj.has("region") && !obj.get("region").getAsString().isEmpty()
                            && !obj.get("region").getAsString().equals("China"))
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

    // ========== 供应商7b: ipwho.org（强制要密钥） ==========
    private static String queryViaIpwho(String ip) {
        // ★ ipwho.org 强制要密钥——key为空且默认使用是ipwho则跳过
        String ipwhoKey = getKey("ipwho");
        if (ipwhoKey == null || ipwhoKey.isEmpty()) {
            String defaultProvider = "uapipro";
            if (ipCfg != null) {
                com.google.gson.JsonElement dp = ipCfg.get("默认使用");
                if (dp != null && !dp.isJsonNull() && !dp.getAsString().isEmpty()) {
                    defaultProvider = dp.getAsString();
                }
            }
            if ("ipwho".equals(defaultProvider)) return null; // ★ 跳过，不浪费时间
        }
        try {
            String url = "https://api.ipwho.org/" + ip + "?token=" + ipwhoKey + "&fields=country,region,city,org";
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

    // ========== 供应商8: 夏柔API aa1.cn（兜底） ==========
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
                int code = obj.has("code") ? obj.get("code").getAsInt() : 0;
                // ★ 新格式：code=200 + data.Province/City/isp
                if (code == 200 && obj.has("data")) {
                    com.google.gson.JsonObject data = obj.getAsJsonObject("data");
                    String province = data.has("Province") ? data.get("Province").getAsString() : "";
                    String city = data.has("City") ? data.get("City").getAsString() : "";
                    String isp = data.has("isp") ? data.get("isp").getAsString() : "";
                    if (!province.isEmpty() && !city.isEmpty()) {
                        // 先试 省+市+运营商
                        String loc = province + city;
                        if (!isp.isEmpty()) loc += " " + isp;
                        if (isValidFormat(loc)) return loc;
                        // 退回 省+市（无运营商）
                        loc = province + city;
                        if (isValidFormat(loc)) return loc;
                    }
                }
                // ★ 旧格式兼容：code=1 + ip_add 字符串
                if (code == 1 && obj.has("ip_add") && !obj.get("ip_add").getAsString().isEmpty()
                        && !obj.get("ip_add").getAsString().startsWith("中国 ")) {
                    String loc = obj.get("ip_add").getAsString().trim();
                    if (isValidFormat(loc)) return loc;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * 格式校验：与 PHP 端 isValidIpLocationFormat 对齐。
     * ★ 不再要求含中文——英文结果（如 ipinfo 返回 "Beijing China Telecom"）也是有效归属地。
     * ★ 省级后缀（省/自治区/内蒙古）后面必须有城市级后缀（市/州/盟/地区/区/县），否则无效。
     *   如"江苏省 电信"→locationPart="江苏省"→省后无城市→无效，跳过该供应商顺位下一个。
     * ★ 纯中文 locationPart（如"江苏南京"、"内蒙古呼和浩特"）→ 直接有效，不要求城市后缀。
     * ★ 运营商可能含空格（如"China Telecom"），用第一个空格分割 locationPart，纯中文直接有效。
     */
    private static boolean isValidFormat(String loc) {
        if (loc == null || loc.isEmpty()) return false;
        if (loc.startsWith("中国 -") || loc.startsWith("中国 - -")) return false;
        // ★ 无空格格式：纯中文2-6字（省+市无运营商）→ 有效
        if (loc.indexOf(' ') < 0) {
            if (loc.codePoints().allMatch(cp -> cp >= 0x4e00 && cp <= 0x9fff) && loc.length() >= 2 && loc.length() <= 6) return true;
            return false;
        }
        // ★ 有空格：优先用第一个空格分割（运营商可能含空格如"China Telecom"）
        int firstSpace = loc.indexOf(' ');
        String locationPart = loc.substring(0, firstSpace).trim();
        String operatorPart = loc.substring(firstSpace + 1).trim();
        if (locationPart.isEmpty()) return false;
        // ★ 纯中文 locationPart（如"内蒙古呼和浩特"）→ 直接有效，不管运营商是什么
        if (locationPart.codePoints().allMatch(cp -> cp >= 0x4e00 && cp <= 0x9fff)) return true;
        // ★ 英文结果直接有效（如 "Beijing China Telecom" → locationPart="Beijing"）
        if (locationPart.matches("[a-zA-Z][a-zA-Z0-9 ,.'\\-()]*")) return true;
        // ★ 直辖市：北京/天津/上海/重庆
        if (locationPart.equals("北京") || locationPart.equals("北京市")
                || locationPart.equals("天津") || locationPart.equals("天津市")
                || locationPart.equals("上海") || locationPart.equals("上海市")
                || locationPart.equals("重庆") || locationPart.equals("重庆市")) return true;
        // ★ 城市级后缀：市/州/盟/地区/区/县 → 有效
        if (locationPart.matches(".*?(市|州|盟|地区|区|县)$")) return true;
        // ★ 省级后缀：省/自治区/内蒙古 → 必须同时有城市级后缀
        if (locationPart.matches(".*?(省|自治区|内蒙古)$")) {
            // 检查省后面是否还有城市名
            if (locationPart.matches(".*?(省|自治区|内蒙古).*?(市|州|盟|地区|区|县)$")) return true;
            return false; // "江苏省"→只有省份无城市→无效
        }
        return false;
    }
}

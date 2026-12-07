package Sdf1_login;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.logging.Logger;

import org.bukkit.Bukkit;

public class ConfigManager {

    private static final Logger logger = Logger.getLogger("Sdf1_login");

    /**
     * ★ 通配智能 JSON 处理器：匹配的资源文件走 upgradeSmartJson 而非 upgradeJsonMissing。
     * <p>
     * 适用场景：文件含 null 值、空字符串等"合法但特殊"的键值，
     * 普通 mergeJsonMissing 会把 null 当"缺失键"重新插入，removeRootLevelDuplicates
     * 会删"模板里没有的根级键"，组合导致键被误删（2026-12-07 ipcfg.json 事故）。
     * <p>
     * 智能处理器行为：
     *   - null / 空字符串 → 视为合法值，不碰（不当缺失键重插，不删）
     *   - 真正的新增键（JAR 模板有、文件完全没有）→ 补入
     *   - 已有键值 → 原样保留
     *   - 不删任何已有键
     * <p>
     * 新增通配只需加一行 glob，无需改逻辑。支持 * 通配。
     */
    private static final String[] SYNC_SMART_JSON_GLOBS = {
            "*ipcfg.json",             // IP 查询接口配置（null 值多）
            // 后续如需更多文件走智能合并，在此追加 glob 即可
    };

    /** 检查资源名是否命中智能 JSON 通配规则（glob 匹配，路径相对 jar 根目录）。 */
    private static boolean isSmartJson(String resourceName) {
        for (String glob : SYNC_SMART_JSON_GLOBS) {
            String pat = glob.replace(".", "\\\\.").replace("*", ".*");
            if (resourceName.matches(pat)) return true;
        }
        return false;
    }
    private final File dataFolder;
    private final Map<String, String> messages
            = new LinkedHashMap<>();
    private final Map<String, String> smtpSettings
            = new LinkedHashMap<>();

    // ===== 公共字段 =====
    public String adminTag = "admin";
    public String adminPassword = "qweasd";
    public int maxAccountsPerIP = 3;
    public String approvalMode = "manual";
    public int autoApproveDelayMinutes = 30;
    public int loginTimeout = 60;
    public boolean afkEnabled = false;
    public int afkTimeout = 300;
    public boolean smtpSsl = true;
    public String smtpVerifyCode = "";
    public long smtpVerifyExpire = 0;
    public long smtpLastSendTime = 0;
    /** 历史遗留字段：SMTP 配置过程中操作者名。当前版本未读取，保留以兼容外部/历史引用。 */
    public String smtpConfiguringPlayer = "";
    public String broadcastServerUrl = "";
    public int httpPort = 8080;
    /** 历史遗留字段：垃圾站管理员标签。当前版本改用领地权限体系判定，保留以兼容历史引用。 */
    public String garbageTag = "admin";

    public double checkinRewardFixed = 0;
    public double checkinRewardMin = 0;
    public double checkinRewardMax = 0;
    public boolean checkinGivePoints = true;
    public int checkinPoints = 10;
    public String checkinRewardType = "none";
    public int backCheckPointMultiplier = 5;
    public int checkinBondMin = 1;
    public int checkinBondMax = 3;

    public double providerPointsPerScore = 2.0;
    public int baseEconomyReward = 100;
    public double providerEconomyPerScore = 50.0;
    public int requesterPointsReward = 10;

    // ===== 密码错误封禁配置 =====
    public int passwordFailThreshold = 5;   // 密码错误阈值（达到后封禁）
    public int passwordBanDuration = 300;   // 封禁时长（秒），默认5分钟

    public boolean garbageEnabled = true;
    public int garbageInterval = 300;
    public int garbageMaxRounds = 1;


    /** ★ 第30批：垃圾站启发式拦截 —— 仅控制「红区title警告 + 双击Q抢救窗口」。
     *  ★ 第32批：与顶部血条解耦，关闭时血条照常显示。默认开启。 */

    public boolean garbageHeuristic = true;


    // ===== 区域防护配置 =====
    public String areaProtectAdminMode = "tag"; // "tag" 或 "op"，不共存
    public String areaProtectAdminTag = "admin"; // 管理员Tag名
    public double areaProtectPricePerSqM = 10.0; // 每平米价格(债券)
    public int areaProtectMaxLands = 3; // 每个玩家最大领地数

    // ===== 传送配置 =====
    public int tpRequestValidSeconds = 90; // 请求有效时间（秒）
    public int tpSendIntervalSeconds = 10; // 发送间隔（秒）

    // ===== 商店打包配置（来自 PHP shop_config，定时拉取）=====
    public double packingFee = 5.0;     // 彩色潜影盒打包加收债券数（原色免费，支持小数）
    public double greenDiscount = 10.0;  // 环保单折扣率（折数）：10=不打折，9.9=9.9折(支付99%)，9.8=9.8折(支付98%)，支持小数

    // ★ 构造函数接收 File，和 Main.java 调用一致 ★
    public ConfigManager(File dataFolder) {
        this.dataFolder = dataFolder;
    }
    public String rewardChannel = "债券";  // bonds = 债券，economy = Vault经济


    // ==================== 消息 ====================

    public void loadMessages() {
        messages.clear();
        File file = new File(dataFolder, "消息.txt");
        // ★ 安全交换（2026-10-13）：模板有新字段时自动备份→重建→老值回填
        safeUpgrade(file, templateMessages(), "消息配置");
        loadMap(file, messages);
    }

    public String msg(String key) {
        String val = messages.getOrDefault(key, key);
        val = val.replace("<b>", "&l");
        val = val.replace("</b>", "&r");
        val = val.replace("<br>", "\n");
        val = val.replace("\\n", "\n");
        val = val.replaceAll(
                "&([0-9a-fk-orA-FK-OR])", "§$1");
        return val;
    }

    /** 消息配置模板（jar 内置默认，新装=直接落盘；升级=safeUpgrade 骨架） */
    private List<String> templateMessages() {
        List<String> L = new ArrayList<>();
        L.add("# ===== Sdf1_login 消息配置 =====");
        L.add("login_timeout=§c登录超时");
        L.add("not_registered=§e您尚未注册");
        L.add("not_logged_in=§e您尚未登录");
        L.add("already_registered=§c您已注册过");
        L.add("already_logged_in=§c您已登录");
        L.add("reg_success=§a注册成功！");
        L.add("login_success=§a登录成功！");
        L.add("login_failed=§c密码错误");
        L.add("password_wrong=§c密码错误");
        L.add("password_changed=§a密码修改成功！");
        L.add("password_format_error=§c密码需6位以上含大小写和数字");
        L.add("password_same=§c新密码不能与旧密码相同");
        L.add("checkin_already=§c您今日已签到");
        L.add("checkin_success=§a签到成功！获得 {points} 积分");
        L.add("chat_muted=§c你已被禁言");
        L.add("未知参数=§c未知参数或权限不足");
        return L;
    }

    // ==================== SMTP ====================

    public void loadSmtp() {
        smtpSettings.clear();
        File file = new File(dataFolder, "SMTP设置.txt");
        // ★ 安全交换（2026-10-13）：模板有新字段时自动备份→重建→老值回填
        safeUpgrade(file, templateSmtp(), "邮件配置");
        // 加载配置文件
        loadMap(file, smtpSettings);
        // 检查并补全缺失的配置项（安全交换后的兜底，正常不触发）
        ensureSmtpConfigComplete(file);
        logger.info("[Sdf1_login] 加载邮件配置: 已加载 " + smtpSettings.size() + " 个配置项");
        for (String key : smtpSettings.keySet()) {
            logger.info("[Sdf1_login]   " + key + " = " + smtpSettings.get(key));
        }
    }

    /**
     * 重新加载邮件配置文件（热更新）
     */
    public void reloadSmtp() {
        loadSmtp();
    }

    /**
     * 确保SMTP配置文件包含所有必要的配置项
     * 如果缺少配置项，自动补充默认值并保存
     */
    private void ensureSmtpConfigComplete(File file) {
        boolean changed = false;

        // 检查必要的SMTP配置项
        String[] requiredSmtpKeys = {"smtp地址", "smtp端口", "smtp账号", "smtp密码", "发件人名称", "smtp加密"};
        for (String key : requiredSmtpKeys) {
            if (!smtpSettings.containsKey(key)) {
                logger.info("[Sdf1_login] 邮件配置缺失: " + key + "，自动补全");
                // 根据key提供默认值
                String defaultValue = "";
                switch (key) {
                    case "smtp地址": defaultValue = "smtp.example.com"; break;
                    case "smtp端口": defaultValue = "465"; break;
                    case "发件人名称": defaultValue = "Sdf1_login"; break;
                    case "smtp加密": defaultValue = "true"; break;
                }
                smtpSettings.put(key, defaultValue);
                changed = true;
            }
        }

        // 检查邮箱验证模式配置项
        if (!smtpSettings.containsKey("邮箱验证模式")) {
            logger.info("[Sdf1_login] 邮件配置缺失: 邮箱验证模式，自动补全");
            smtpSettings.put("邮箱验证模式", "默认");
            changed = true;
        }

        // 检查邮箱后缀列表配置项
        if (!smtpSettings.containsKey("邮箱后缀列表")) {
            logger.info("[Sdf1_login] 邮件配置缺失: 邮箱后缀列表，自动补全");
            smtpSettings.put("邮箱后缀列表", "");
            changed = true;
        }

        // 检查管理员报警邮箱配置项（备用收件人；2FA 解绑报警现发玩家本人，见 TwoFactorManager）
        if (!smtpSettings.containsKey("管理员邮箱")) {
            logger.info("[Sdf1_login] 邮件配置缺失: 管理员邮箱，自动补全");
            smtpSettings.put("管理员邮箱", "");
            changed = true;
        }

        // 如果有变更，保存配置文件
        if (changed) {
            logger.info("[Sdf1_login] 邮件配置有变更，保存配置文件");
            saveSmtp();
        } else {
            logger.info("[Sdf1_login] 邮件配置完整，无需补全");
        }
    }

    public String getSmtp(String key) {
        return smtpSettings.getOrDefault(key, "");
    }

    /** 管理员报警邮箱（备用收件人，当前 2FA 解绑报警不使用），未配置返回空串 */
    public String getAdminEmail() {
        return getSmtp("管理员邮箱").trim();
    }

    public void setSmtp(String key, String value) {
        smtpSettings.put(key, value);
    }

    /**
     * 获取邮箱验证模式
     * @return "默认" / "白名单" / "黑名单"
     */
    public String getEmailValidationMode() {
        return smtpSettings.getOrDefault("邮箱验证模式", "默认");
    }

    /**
     * 获取邮箱后缀列表
     * @return 后缀列表（每行一个，不含@）
     */
    public String getEmailSuffixList() {
        return smtpSettings.getOrDefault("邮箱后缀列表", "");
    }

    /**
     * 检查邮箱后缀是否允许
     * @param email 邮箱地址
     * @return true=允许, false=禁止
     */
    public boolean isEmailSuffixAllowed(String email) {
        String mode = getEmailValidationMode();
        if ("默认".equals(mode)) {
            return true; // 默认模式不校验
        }

        String suffixList = getEmailSuffixList();
        if (suffixList == null || suffixList.trim().isEmpty()) {
            return true; // 列表为空，不校验
        }

        // 提取邮箱后缀
        String suffix = "";
        int atIndex = email.indexOf('@');
        if (atIndex >= 0 && atIndex < email.length() - 1) {
            suffix = email.substring(atIndex + 1).toLowerCase().trim();
        }

        // 解析后缀列表
        String[] suffixes = suffixList.split("[,;\\n]+");
        boolean found = false;
        for (String s : suffixes) {
            String trimmed = s.trim().toLowerCase();
            if (!trimmed.isEmpty() && trimmed.equals(suffix)) {
                found = true;
                break;
            }
        }

        if ("白名单".equals(mode)) {
            return found; // 白名单模式：必须在列表中
        } else if ("黑名单".equals(mode)) {
            return !found; // 黑名单模式：不能在列表中
        }

        return true;
    }

    /**
     * 获取允许的邮箱后缀提示信息
     * @return 如 "允许的后缀: @qq.com, @163.com" 或空字符串
     */
    public String getAllowedSuffixHint() {
        String mode = getEmailValidationMode();
        if ("默认".equals(mode)) return "";
        String suffixList = getEmailSuffixList();
        if (suffixList == null || suffixList.trim().isEmpty()) return "";
        String[] suffixes = suffixList.split("[,;\\n]+");
        StringBuilder sb = new StringBuilder();
        for (String s : suffixes) {
            String t = s.trim();
            if (!t.isEmpty()) {
                if (sb.length() > 0) sb.append(", ");
                sb.append("@").append(t);
            }
        }
        if (sb.length() == 0) return "";
        if ("白名单".equals(mode)) {
            return "§b§l允许的后缀: " + sb.toString();
        } else if ("黑名单".equals(mode)) {
            return "§c§l以下后缀被禁止: " + sb.toString();
        }
        return "";
    }

    public void saveSmtp() {
        File file = new File(dataFolder, "SMTP设置.txt");
        List<String> L = new ArrayList<>();
        // 记录已写入的key，最后追加未写入的未知key
        java.util.Set<String> writtenKeys = new java.util.LinkedHashSet<>();

        L.add("# ===== 邮件配置 =====");
        L.add("# --- SMTP 信息 ---");
        // 保存SMTP相关配置（按固定顺序）
        String[] smtpKeys = {"smtp地址", "smtp端口", "smtp账号", "smtp密码", "发件人名称", "smtp加密"};
        for (String key : smtpKeys) {
            if (smtpSettings.containsKey(key)) {
                L.add(key + "=" + smtpSettings.get(key));
                writtenKeys.add(key);
            }
        }
        L.add("");
        L.add("# --- 邮箱验证模式 ---");
        L.add("# 模式: 默认 / 白名单 / 黑名单");
        L.add("# 默认: 不校验邮箱后缀");
        L.add("# 白名单: 只允许列表中的后缀");
        L.add("# 黑名单: 禁止列表中的后缀");
        // 保存邮箱验证模式
        if (smtpSettings.containsKey("邮箱验证模式")) {
            L.add("邮箱验证模式=" + smtpSettings.get("邮箱验证模式"));
        } else {
            L.add("邮箱验证模式=默认");
        }
        writtenKeys.add("邮箱验证模式");
        // 保存邮箱后缀列表（支持多行格式：每行一个后缀）
        L.add("# 邮箱后缀列表（每行一个，不含@）");
        String suffixVal = smtpSettings.getOrDefault("邮箱后缀列表", "");
        if (suffixVal != null && !suffixVal.trim().isEmpty()) {
            String[] parts = suffixVal.split("[,\\n]+");
            boolean firstSuffix = true;
            for (String s : parts) {
                String trimmed = s.trim();
                if (!trimmed.isEmpty()) {
                    if (firstSuffix) {
                        L.add("邮箱后缀列表=" + trimmed);
                        firstSuffix = false;
                    } else {
                        L.add(trimmed);
                    }
                }
            }
            if (firstSuffix) {
                L.add("邮箱后缀列表=");
            }
        } else {
            L.add("邮箱后缀列表=");
        }
        writtenKeys.add("邮箱后缀列表");

        // 保存管理员报警邮箱（2FA 解绑等安全事件收件人）
        L.add("");
        L.add("# --- 管理员报警邮箱（备用收件人，2FA解绑报警现发玩家本人，留空则只记日志） ---");
        L.add("管理员邮箱=" + smtpSettings.getOrDefault("管理员邮箱", ""));
        writtenKeys.add("管理员邮箱");

        // ★ 追加所有未写入的未知key（防止丢失用户自定义配置项）
        java.util.Set<String> allKeys = new java.util.LinkedHashSet<>(smtpSettings.keySet());
        allKeys.removeAll(writtenKeys);
        if (!allKeys.isEmpty()) {
            L.add("");
            L.add("# --- 其他配置 ---");
            for (String key : allKeys) {
                L.add(key + "=" + smtpSettings.get(key));
            }
        }

        writeLines(file, L);
    }

    /** 邮件配置模板（jar 内置默认） */
    private List<String> templateSmtp() {
        List<String> L = new ArrayList<>();
        L.add("# ===== 邮件配置 =====");
        L.add("# --- SMTP 信息 ---");
        L.add("smtp地址=smtp.example.com");
        L.add("smtp端口=465");
        L.add("smtp账号=");
        L.add("smtp密码=");
        L.add("发件人名称=Sdf1_login");
        L.add("smtp加密=true");
        L.add("");
        L.add("# --- 邮箱验证模式 ---");
        L.add("# 模式: 默认 / 白名单 / 黑名单");
        L.add("# 默认: 不校验邮箱后缀");
        L.add("# 白名单: 只允许列表中的后缀");
        L.add("# 黑名单: 禁止列表中的后缀");
        L.add("邮箱验证模式=默认");
        L.add("# 邮箱后缀列表（每行一个，不含@）");
        L.add("# 示例: qq.com");
        L.add("# 示例: gmail.com");
        L.add("邮箱后缀列表=");
        L.add("# --- 管理员报警邮箱（备用收件人，2FA解绑报警现发玩家本人，留空则只记日志） ---");
        L.add("管理员邮箱=");
        return L;
    }

    // ==================== 插件设置 ====================

    /** ★ 第31批（#204/#205）：上次加载时 插件设置.txt 的内容指纹与键值快照，
     *  供 reloadSettingsIfChanged() 做「无变化静默 / 有变化重载并打日志」。 */
    private String settingsContentHash = null;
    private Map<String, String> lastSettingsMap = null;

    public void loadSettings() {
        File file = new File(dataFolder, "插件设置.txt");
        // ★ 安全交换（2026-10-13）：模板有新字段时自动备份→重建→老值回填
        safeUpgrade(file, templateSettings(), "插件设置");
        Map<String, String> m = new LinkedHashMap<>();
        loadMap(file, m);

        // （旧的「追加新增配置项」块已由 safeUpgrade 取代：
        //   模板新字段在升级时统一补入，不再用 FileWriter 追加）

        // 读取ConfigManager管理的配置项
        adminTag = m.getOrDefault("管理标签", adminTag);
        adminPassword = m.getOrDefault("管理密码", adminPassword);
        maxAccountsPerIP = parseInt(m.getOrDefault("每IP最大账号数", "3"), 3);
        approvalMode = m.getOrDefault("审批模式", approvalMode);
        autoApproveDelayMinutes = parseInt(m.getOrDefault("自动审批延迟分钟", "30"), 30);
        loginTimeout = parseInt(m.getOrDefault("登录超时秒数", "60"), 60);
        afkEnabled = Boolean.parseBoolean(m.getOrDefault("挂机踢出", "false"));
        afkTimeout = parseInt(m.getOrDefault("挂机超时秒数", "300"), 300);
        smtpSsl = Boolean.parseBoolean(m.getOrDefault("smtp加密", "true"));
        httpPort = parseInt(m.getOrDefault("http-port", "8080"), 8080);
        broadcastServerUrl = m.getOrDefault("resource-pack-url", "");

        providerPointsPerScore = parseDouble(m.getOrDefault("服务商积分倍率", "2.0"), 2.0);
        baseEconomyReward = parseInt(m.getOrDefault("基础经济奖励", "100"), 100);
        providerEconomyPerScore = parseDouble(m.getOrDefault("经济奖励每评分", "50.0"), 50.0);
        requesterPointsReward = parseInt(m.getOrDefault("报单人积分奖励", "10"), 10);

        // 密码错误封禁配置
        passwordFailThreshold = parseInt(m.getOrDefault("密码错误封禁阈值", "5"), 5);
        passwordBanDuration = parseInt(m.getOrDefault("密码错误封禁时长秒", "300"), 300);

        garbageEnabled = Boolean.parseBoolean(m.getOrDefault("垃圾站_启用", "true"));
        garbageInterval = parseInt(m.getOrDefault("垃圾站_清理间隔秒", "300"), 300);
        garbageMaxRounds = parseInt(m.getOrDefault("垃圾站_保留轮数", "1"), 1);


        garbageHeuristic = Boolean.parseBoolean(m.getOrDefault("垃圾站_启发式拦截", "true"));

        if (!garbageHeuristic) {
            Bukkit.getLogger().warning("[Sdf1配置] 垃圾站启发式拦截已关闭：不再做红区title警告与双击Q抢救拦截（顶部血条照常显示）。");
        }


        checkinRewardFixed = parseDouble(m.getOrDefault("签到固定金额", "0"), 0);
        checkinRewardMin = parseDouble(m.getOrDefault("签到最小金额", "0"), 0);
        checkinRewardMax = parseDouble(m.getOrDefault("签到最大金额", "0"), 0);
        checkinGivePoints = Boolean.parseBoolean(m.getOrDefault("签到给积分", "true"));
        checkinPoints = parseInt(m.getOrDefault("签到积分数量", "10"), 10);
        backCheckPointMultiplier = parseInt(m.getOrDefault("补签积分倍率", "5"), 5);
        checkinBondMin = parseInt(m.getOrDefault("签到债券最小", "1"), 1);
        checkinBondMax = parseInt(m.getOrDefault("签到债券最大", "3"), 3);
        if (checkinBondMax < checkinBondMin) checkinBondMax = checkinBondMin;

        if (checkinRewardFixed > 0) checkinRewardType = "fixed";
        else if (checkinRewardMin > 0 && checkinRewardMax > checkinRewardMin) checkinRewardType = "range";
        else checkinRewardType = "none";
        rewardChannel = m.getOrDefault("奖励发放方式", "债券");
        rewardChannel = normalizeRewardChannel(rewardChannel);

        // ===== 区域防护配置 =====
        areaProtectAdminMode = m.getOrDefault("区域防护_管理员模式", "tag").toLowerCase();
        areaProtectAdminTag = m.getOrDefault("区域防护_管理员Tag", adminTag);
        areaProtectPricePerSqM = parseDouble(m.getOrDefault("区域防护_每平米价格", "10"), 10.0);
        areaProtectMaxLands = parseInt(m.getOrDefault("区域防护_最大领地数", "3"), 3);

        tpRequestValidSeconds = parseIntFromString(m.getOrDefault("传送_请求有效秒", "90"));
        // 安全下限：防止配置被误设为极小值（如把"3"当"3分钟"）导致传送请求秒过期。
        // 若发现配置过小，强制下限并告警，便于定位插件设置.txt 中的异常值。
        if (tpRequestValidSeconds < 30) {
            Bukkit.getLogger().warning("[Sdf1配置] 警告: 传送_请求有效秒=" + tpRequestValidSeconds
                    + " 过小，已强制下限为 30 秒（请检查插件设置.txt 是否误设为极小值）");
            tpRequestValidSeconds = 30;
        }
        tpSendIntervalSeconds = parseIntFromString(m.getOrDefault("传送_发送间隔秒", "10"));
        Bukkit.getLogger().info("[Sdf1配置] 传送请求有效时间 = " + tpRequestValidSeconds + " 秒；发送间隔 = "
                + tpSendIntervalSeconds + " 秒");

        // rewardChannel 已标准化为 bonds/economy，默认bonds

        // ★ 第31批（#204/#205）：记录本次加载的键值快照与内容指纹（增量重载比对基线）
        lastSettingsMap = new LinkedHashMap<>(m);
        settingsContentHash = hashSettingsFile(file);
    }

    /**
     * ★ 第31批（#204/#205）：插件设置.txt 增量自动重载。
     *
     * <p>由 Web 配置热重载（web感知）与垃圾箱倒计时节点两处调用：
     * <ul>
     *   <li>文件内容没变 → 直接返回 false，不打任何日志（静默）</li>
     *   <li>内容变了但键值没变（注释/空行/原样重写）→ 更新指纹，静默返回 false</li>
     *   <li>键值真的变了 → 整份 loadSettings() 重载，并逐条打出 old → new</li>
     * </ul>
     *
     * @return true = 本次发生了键值变化并已重载
     */
    public boolean reloadSettingsIfChanged() {
        try {
            File file = new File(dataFolder, "插件设置.txt");
            if (!file.exists()) return false;
            String h = hashSettingsFile(file);
            if (h == null || h.equals(settingsContentHash)) {
                return false;   // 没变 → 静默
            }
            Map<String, String> fresh = new LinkedHashMap<>();
            loadMap(file, fresh);
            if (lastSettingsMap != null
                    && fresh.equals(lastSettingsMap)) {
                settingsContentHash = h;   // 只有注释/格式变动 → 静默
                return false;
            }
            Map<String, String> old = lastSettingsMap;
            loadSettings();   // 整份重载（内部会刷新 hash 与快照）
            java.util.List<String> diffs =
                    new java.util.ArrayList<>();
            if (old != null) {
                for (Map.Entry<String, String> e
                        : fresh.entrySet()) {
                    String ov = old.get(e.getKey());
                    if (ov == null || !ov.equals(e.getValue())) {
                        diffs.add(e.getKey() + ": "
                                + (ov == null ? "(无)" : ov)
                                + " -> " + e.getValue());
                    }
                }
                for (Map.Entry<String, String> e
                        : old.entrySet()) {
                    if (!fresh.containsKey(e.getKey())) {
                        diffs.add(e.getKey() + ": "
                                + e.getValue() + " -> (已移除)");
                    }
                }
            }
            Bukkit.getLogger().info(
                    "[Sdf1配置] 插件设置.txt 检测到变化，已整份重载: "
                            + (diffs.isEmpty()
                            ? "(键值集合变化)"
                            : String.join(" | ", diffs)));
            return true;
        } catch (Exception e) {
            Bukkit.getLogger().warning(
                    "[Sdf1配置] 插件设置.txt 增量重载失败（沿用旧配置): "
                            + e.getClass().getSimpleName()
                            + ": " + e.getMessage());
            return false;
        }
    }

    /** 读文件全文做 MD5 指纹（读失败返回 null） */
    private String hashSettingsFile(File file) {
        try {
            byte[] bytes = java.nio.file.Files.readAllBytes(
                    file.toPath());
            java.security.MessageDigest md =
                    java.security.MessageDigest.getInstance("MD5");
            byte[] d = md.digest(bytes);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(Character.forDigit(
                        (b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }
    /**
     * 奖励方式标准化：中英文全兼容
     * "债券" "bonds" "Bond" "BONDS" → "bonds"
     * "经济" "economy" "Economy" "ECONOMY" → "economy"
     * 其他任何值 → "bonds"（默认债券）
     */
    private String normalizeRewardChannel(String raw) {
        if (raw == null) return "bonds";
        String s = raw.trim().toLowerCase();
        // 中文
        if (s.contains("债券")) return "bonds";
        if (s.contains("经济")) return "economy";
        // 英文
        if (s.contains("bond")) return "bonds";
        if (s.contains("econ")) return "economy";
        if (s.contains("Vault")) return "economy";
        // 兜底
        return "bonds";
    }

    public void saveSettings() {
        File file = new File(dataFolder, "插件设置.txt");

        // ★ 读取已有配置，保留Web通信等其他模块管理的配置行
        java.util.LinkedHashMap<String, String> existingPairs = new java.util.LinkedHashMap<>();
        java.util.List<String> existingLines = new ArrayList<>();
        if (file.exists()) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    existingLines.add(line);
                    String trimmed = line.trim();
                    if (!trimmed.isEmpty() && !trimmed.startsWith("#") && trimmed.contains("=")) {
                        int eq = trimmed.indexOf('=');
                        String k = trimmed.substring(0, eq).trim();
                        existingPairs.put(k, trimmed.substring(eq + 1).trim());
                    }
                }
            } catch (IOException ignored) {}
        }

        // ★ ConfigManager管理的配置项
        java.util.LinkedHashMap<String, String> managed = new java.util.LinkedHashMap<>();
        managed.put("管理标签", adminTag);
        managed.put("管理密码", adminPassword);
        managed.put("每IP最大账号数", String.valueOf(maxAccountsPerIP));
        managed.put("审批模式", approvalMode);
        managed.put("自动审批延迟分钟", String.valueOf(autoApproveDelayMinutes));
        managed.put("登录超时秒数", String.valueOf(loginTimeout));
        managed.put("挂机踢出", String.valueOf(afkEnabled));
        managed.put("挂机超时秒数", String.valueOf(afkTimeout));
        managed.put("resource-pack-url", broadcastServerUrl);
        managed.put("http-port", String.valueOf(httpPort));
        managed.put("垃圾站_启用", String.valueOf(garbageEnabled));
        managed.put("垃圾站_清理间隔秒", String.valueOf(garbageInterval));
        managed.put("垃圾站_保留轮数", String.valueOf(garbageMaxRounds));


        managed.put("垃圾站_启发式拦截", String.valueOf(garbageHeuristic));

        managed.put("签到固定金额", String.valueOf(checkinRewardFixed));
        managed.put("签到最小金额", String.valueOf(checkinRewardMin));
        managed.put("签到最大金额", String.valueOf(checkinRewardMax));
        managed.put("签到给积分", String.valueOf(checkinGivePoints));
        managed.put("签到积分数量", String.valueOf(checkinPoints));
        managed.put("签到债券最小", String.valueOf(checkinBondMin));
        managed.put("签到债券最大", String.valueOf(checkinBondMax));
        managed.put("补签积分倍率", String.valueOf(backCheckPointMultiplier));
        managed.put("奖励发放方式", "债券");
        managed.put("传送_请求有效秒", String.valueOf(tpRequestValidSeconds));
        managed.put("传送_发送间隔秒", String.valueOf(tpSendIntervalSeconds));
        managed.put("密码错误封禁阈值", String.valueOf(passwordFailThreshold));
        managed.put("密码错误封禁时长秒", String.valueOf(passwordBanDuration));

        // ★ 保留非ConfigManager管理的配置行（如web通信-*等）
        // ★ 同时保留连续的注释块（如 "# ===== Web通信配置 ====="）
        java.util.List<String> preservedLines = new ArrayList<>();
        for (String line : existingLines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            // 如果是注释行，检查后面是否有非管理配置，保留这种注释块
            if (trimmed.startsWith("#")) {
                // 检查后续是否有非管理配置
                int idx = existingLines.indexOf(line);
                boolean hasNonManaged = false;
                for (int j = idx + 1; j < existingLines.size(); j++) {
                    String next = existingLines.get(j).trim();
                    if (next.isEmpty() || next.startsWith("#")) continue;
                    if (next.contains("=")) {
                        int eq = next.indexOf('=');
                        String k = next.substring(0, eq).trim();
                        if (!managed.containsKey(k)) { hasNonManaged = true; break; }
                    }
                }
                if (hasNonManaged) preservedLines.add(line);
                continue;
            }
            if (!trimmed.contains("=")) continue;
            int eq = trimmed.indexOf('=');
            String key = trimmed.substring(0, eq).trim();
            if (!managed.containsKey(key)) {
                preservedLines.add(key + "=" + trimmed.substring(eq + 1).trim());
            }
        }

        // ★ 写入完整配置：管理的配置在前，其他模块配置在后（带注释分隔）
        List<String> L = new ArrayList<>();
        L.add("# ===== Sdf1_login 插件设置 =====");
        for (java.util.Map.Entry<String, String> e : managed.entrySet()) {
            L.add(e.getKey() + "=" + e.getValue());
        }
        // 追加保留的其他模块配置
        if (!preservedLines.isEmpty()) {
            L.add("");
            // 从 preservedLines 中找出开头的注释块并添加
            int firstDataIdx = 0;
            for (int i = 0; i < preservedLines.size(); i++) {
                if (preservedLines.get(i).startsWith("#")) {
                    L.add(preservedLines.get(i));
                    firstDataIdx = i + 1;
                } else {
                    break;
                }
            }
            for (int i = firstDataIdx; i < preservedLines.size(); i++) {
                L.add(preservedLines.get(i));
            }
        }
        writeLines(file, L);
    }

    /** 插件设置模板（jar 内置默认，新装=直接落盘；升级=safeUpgrade 骨架） */
    private List<String> templateSettings() {
        List<String> L = new ArrayList<>();
        L.add("# ===== Sdf1_login 插件设置 =====");
        L.add("管理标签=admin");
        L.add("管理密码=qweasd");
        L.add("每IP最大账号数=3");
        L.add("审批模式=manual");
        L.add("自动审批延迟分钟=30");
        L.add("登录超时秒数=60");
        L.add("挂机踢出=false");
        L.add("挂机超时秒数=300");
        L.add("resource-pack-url=");
        L.add("http-port=8080");
        L.add("垃圾站_启用=true");
        L.add("垃圾站_清理间隔秒=300");
        L.add("垃圾站_保留轮数=1");


        L.add("垃圾站_启发式拦截=true");

        L.add("签到固定金额=0");
        L.add("签到最小金额=50");
        L.add("签到最大金额=500");
        L.add("签到给积分=true");
        L.add("签到积分数量=10");
        L.add("签到债券最小=1");
        L.add("签到债券最大=3");
        L.add("补签积分倍率=5");
        L.add("奖励发放方式=债券");
        // 区域防护配置
        L.add("区域防护_管理员模式=tag");
        L.add("区域防护_管理员Tag=admin");
        L.add("区域防护_每平米价格=10");
        L.add("区域防护_最大领地数=3");
        L.add("传送_请求有效秒=90");
        L.add("传送_发送间隔秒=10");
        // 密码错误封禁
        L.add("密码错误封禁阈值=5");
        L.add("密码错误封禁时长秒=300");
        // Web通信配置（默认禁用，需手动开启）
        L.add("");
        L.add("# ===== Web通信配置 =====");
        L.add("web通信-启用=false");
        L.add("web通信-地址=https://caoyuan.ypshidifu.cn/plugin");
        L.add("web通信-Token有效期秒=600");
        L.add("web通信-同步间隔分钟=5");
        L.add("web通信-回调端口=9090");
        L.add("web通信-密钥=sdf1_web_comm_2026_ypshidifu");
        L.add("");
        L.add("# ===== 其他模块配置 =====");
        // 始终附加空行和注释分隔符，让后续追加逻辑更容易识别边界
        return L;
    }
    public List<String> getAfkWhitelist() {
        List<String> list = new ArrayList<>();
        File file = new File(dataFolder, "挂机白名单.txt");
        if (!file.exists()) {
            try {
                file.createNewFile();
                FileWriter fw = new FileWriter(file);
                fw.write("# 每行一个玩家名\n");
                fw.flush();
                fw.close();
            } catch (IOException ignored) {}
            return list;
        }
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(
                        new FileInputStream(file),
                        StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty() && !line.startsWith("#"))
                    list.add(line);
            }
        } catch (IOException ignored) {}
        return list;
    }

    // ==================== 其他 ====================

    public String generateSmtpVerifyCode() {
        String chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        StringBuilder sb = new StringBuilder();
        java.util.Random r = new java.util.Random();
        for (int i = 0; i < 6; i++) sb.append(chars.charAt(r.nextInt(chars.length())));
        smtpVerifyCode = sb.toString();
        smtpVerifyExpire = System.currentTimeMillis() + 300000L;
        return smtpVerifyCode;
    }

    public boolean checkSmtpVerifyCode(String code) {
        if (System.currentTimeMillis() > smtpVerifyExpire) { smtpVerifyCode = ""; return false; }
        return smtpVerifyCode.equalsIgnoreCase(code);
    }

    public void clearSmtpVerifyCode() { smtpVerifyCode = ""; smtpVerifyExpire = 0; }
    public boolean canSendSmtpVerify() { return System.currentTimeMillis() - smtpLastSendTime >= 60000L; }
    public void recordSmtpSendTime() { smtpLastSendTime = System.currentTimeMillis(); }

    // ==================== 文件工具 ====================

    private void loadMap(File file, Map<String, String> map) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            boolean firstLine = true;
            String lastKey = null; // 跟踪上一个key，用于续行
            while ((line = r.readLine()) != null) {
                // 处理UTF-8 BOM头
                if (firstLine) {
                    firstLine = false;
                    if (line.startsWith(UnicodeChars.BOM_TEXT)) {
                        line = line.substring(1);
                    }
                }
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    lastKey = null; // 空行/注释行中断续行
                    continue;
                }
                int eq = line.indexOf('=');
                if (eq > 0) {
                    // key=value 标准行
                    String key = line.substring(0, eq).trim();
                    String val = line.substring(eq + 1).trim();
                    map.put(key, val);
                    lastKey = key; // 记录key，后续裸行可续行
                } else if (lastKey != null && !map.getOrDefault(lastKey, "").isEmpty()) {
                    // 裸行 + 上一个key有值 → 续行，用\n连接
                    String existing = map.get(lastKey);
                    map.put(lastKey, existing + "\n" + line);
                } else if (lastKey != null) {
                    // 裸行 + 上一个key值为空 → 直接赋值
                    map.put(lastKey, line);
                }
            }
        } catch (IOException ignored) {}
    }

    private boolean writeLines(File file, List<String> lines) {
        // ★ 原子写入：先写临时文件再rename，防止写入中断导致文件损坏
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8))) {
            for (String l : lines) { w.write(l); w.newLine(); }
            w.flush(); // 强制刷盘
            w.close(); // 确保关闭
            // ★ 原子替换：将.tmp文件重命名为目标文件
            if (!tmp.renameTo(file)) {
                // renameTo在Windows上可能失败（文件锁定等），fallback到copy+delete
                try {
                    java.nio.file.Files.copy(tmp.toPath(), file.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    tmp.delete();
                } catch (IOException e) {
                    logger.warning("[Sdf1_login] 配置文件保存失败: " + e.getMessage());
                    tmp.delete();
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            logger.warning("[Sdf1_login] 配置文件写入失败: " + e.getMessage());
            tmp.delete();
            return false;
        }
    }

    // ==================== ★ 配置安全交换（2026-10-13） ====================

    /**
     * 配置文件安全交换升级：<br>
     * 当 jar 内置模板比服务器上的旧配置多出字段时——<br>
     * ① 先把旧配置完整加载进内存（含续行值，与运行时同一套解析）；<br>
     * ② 【动手前】备份原文件为 <名字>.bak 并逐字节校验，<b>备份失败整个操作全部取消</b>（原文件不动）；<br>
     * ③ 校验通过后删除原文件，以模板为骨架重建（新字段=模板默认值，旧字段=内存里的老值）；<br>
     * ④ 写入失败则自动从 .bak 还原，绝不留空文件；<br>
     * ⑤ 旧文件里模板没有的键（用户自定义/其他模块）原样追加保留，做到无感切换。<br>
     * 文件不存在 → 直接落盘模板（首装）；无缺失字段 → 不动文件不产生 .bak。
     *
     * @return true=本次执行了升级写入
     */
    private boolean safeUpgrade(File file, List<String> template, String label) {
        if (file == null || template == null) return false;
        try {
            if (!file.exists()) {
                // 首装：直接落盘模板
                writeLines(file, template);
                return false;
            }
            // ① 旧配置加载进内存（与 loadMap 同一套解析：BOM/续行一致）
            Map<String, String> oldValues = new LinkedHashMap<>();
            loadMap(file, oldValues);
            // ② 模板键集合 + 缺失检测
            Set<String> templateKeys = new LinkedHashSet<>();
            for (String l : template) {
                String t = l.trim();
                if (t.isEmpty() || t.startsWith("#")) continue;
                int eq = t.indexOf('=');
                if (eq > 0) templateKeys.add(t.substring(0, eq).trim());
            }
            List<String> missing = new ArrayList<>();
            for (String k : templateKeys) {
                if (!oldValues.containsKey(k)) missing.add(k);
            }
            if (missing.isEmpty()) return false; // 无新字段，什么都不动
            logger.info("[" + label + "] 检测到模板新增 " + missing.size() + " 个字段: " + missing
                    + "，开始安全交换升级");
            // ③ 备份原文件 → .bak（失败=整个操作取消，原文件不动）
            File bak = new File(file.getParentFile(), file.getName() + ".bak");
            try {
                java.nio.file.Files.copy(file.toPath(), bak.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception e) {
                logger.warning("[" + label + "] ★升级取消：备份 .bak 失败（" + e.getMessage()
                        + "），原文件未改动");
                return false;
            }
            // 备份校验：大小 + 逐字节比对（任一不过=视同备份失败，取消升级）
            boolean bakOk = bak.exists() && bak.length() == file.length();
            if (bakOk) {
                try {
                    bakOk = java.util.Arrays.equals(
                            java.nio.file.Files.readAllBytes(file.toPath()),
                            java.nio.file.Files.readAllBytes(bak.toPath()));
                } catch (Exception e) { bakOk = false; }
            }
            if (!bakOk) {
                bak.delete();
                logger.warning("[" + label + "] ★升级取消：备份校验不通过，原文件未改动");
                return false;
            }
            // ④ 删除原始配置（已有可信备份）
            if (!file.delete()) {
                logger.warning("[" + label + "] ★升级取消：旧配置文件无法删除（可能被占用），"
                        + "请重启后重试。备份保留在: " + bak.getName());
                return false;
            }
            // ⑤ 以模板为骨架重建：老值回填，新字段用模板默认值
            List<String> out = new ArrayList<>();
            Set<String> emitted = new HashSet<>();
            for (String line : template) {
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("#")) { out.add(line); continue; }
                int eq = t.indexOf('=');
                if (eq > 0) {
                    String key = t.substring(0, eq).trim();
                    emitted.add(key);
                    if (oldValues.containsKey(key)) {
                        emitValueLines(out, key, oldValues.get(key)); // 内存里的老值优先
                    } else {
                        out.add(line); // 新字段 → 保留模板默认值
                    }
                } else {
                    out.add(line);
                }
            }
            // ⑥ 模板没有的老键（用户自定义/其他模块配置）追加保留
            List<String> extra = new ArrayList<>();
            for (Map.Entry<String, String> e : oldValues.entrySet()) {
                if (!emitted.contains(e.getKey())) extra.add(e.getKey());
            }
            if (!extra.isEmpty()) {
                out.add("");
                out.add("# ===== 以下为原文件保留的配置项（模板中不存在） =====");
                for (String k : extra) emitValueLines(out, k, oldValues.get(k));
            }
            // ⑦ 原子写入；失败则从 .bak 还原
            if (!writeLines(file, out)) {
                try {
                    java.nio.file.Files.copy(bak.toPath(), file.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    logger.warning("[" + label + "] ★升级失败：写入出错，已从 "
                            + bak.getName() + " 还原原文件");
                } catch (Exception e2) {
                    logger.severe("[" + label + "] ★升级失败且还原失败！原文件完整备份仍在: "
                            + bak.getAbsolutePath());
                }
                return false;
            }
            logger.info("[" + label + "] 安全交换升级完成：补入 " + missing.size()
                    + " 个新字段，老值已保留；原文件备份: " + bak.getName());
            return true;
        } catch (Exception e) {
            // 兜底：升级流程任何异常都不允许影响插件启动
            logger.warning("[" + label + "] 配置升级异常（已跳过，保持原文件）: " + e.getMessage());
            return false;
        }
    }

    /** 按 loadMap 的续行语义回写一个键值（多行值 → 首行 key=v1，后续裸行） */
    private void emitValueLines(List<String> out, String key, String value) {
        if (value == null || value.isEmpty()) { out.add(key + "="); return; }
        String[] parts = value.split("\n", -1);
        out.add(key + "=" + parts[0]);
        for (int i = 1; i < parts.length; i++) out.add(parts[i]);
    }

    // ==================== 配置+说明文档混合文件安全交换（2026-10-13） ====================

    /** 从 jar 读取内置资源为行列表（md 安全交换取模板用；缺失/失败返回 null） */
    public static List<String> readJarResourceLines(java.io.InputStream in) {
        if (in == null) return null;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            List<String> L = new ArrayList<>();
            String line;
            while ((line = br.readLine()) != null) L.add(line);
            return L;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 配置+说明文档混合文件（md）安全交换升级。<br>
     * 饭店换桌比喻（用户原话）：不能只上新菜——不能整文件换成模板把用户说明文字丢掉；
     * 要旧菜新菜一起端上桌——<b>以原文件为基底</b>，说明文本与用户改过的配置值原样保留，
     * 只把模板里多出的配置行（表格行 / 围栏代码块）补进配置区。<br>
     * ① 动手前备份原文件 .bak 并逐字节校验，<b>备份失败整个操作全部取消</b>（原文件不动）；
     * ② 模板无新增配置时幂等返回（不写文件、不产生 .bak）；
     * ③ 原文件没有围栏代码块而模板有（如二手理由列表 JSON）→ 整块补入；
     *    原文件已有代码块 → 视为用户自有内容，原样保留不覆盖；
     * ④ 原子写入，失败自动从 .bak 还原；整体 try/catch 兜底，绝不影响启动。<br>
     * 配置区标记与现有解析器同一套约定：## 标题行含「配置区」+「开始/结束」。
     *
     * @return true=本次执行了升级写入
     */
    public boolean safeUpgradeDoc(File file, List<String> template, String label) {
        if (file == null || template == null) return false;
        boolean jsonMerged = false; // ★ 第37批：md 内嵌 json 数据块是否已补入（返回值组合）
        try {
            if (!file.exists()) {
                // 首装：直接落盘模板
                writeLines(file, template);
                return false;
            }
            // ★ 第37批：md 内嵌 json 数据块缺键补入（先于表格逻辑执行，随后重读快照）
            jsonMerged = mergeMdJsonBlock(file, template, label);
            // ① 原文件快照进内存（保留原始行，不 trim，用户文字逐字不动）
            List<String> orig = new ArrayList<>();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) orig.add(line);
            }
            // ② 解析原文件：配置区表格键集合 + 配置区是否已有围栏代码块
            Set<String> origKeys = new LinkedHashSet<>();
            boolean origHasCfgBlock = false;
            boolean inCfg = false;
            for (String raw : orig) {
                String t = raw.trim();
                if (t.startsWith("##") && t.contains("配置区") && t.contains("开始")) {
                    inCfg = true; continue;
                }
                if (t.startsWith("##") && t.contains("配置区") && t.contains("结束")) {
                    inCfg = false; continue;
                }
                if (!inCfg) continue;
                if (t.startsWith("```")) { origHasCfgBlock = true; continue; }
                if (!t.startsWith("|")) continue;
                String[] cols = t.split("\\|", -1);
                if (cols.length < 3) continue;
                String key = cols[1].trim();
                if (key.isEmpty() || key.matches("[-:\\s]+")) continue; // 表头分隔行
                origKeys.add(key);
            }
            // ③ 解析模板：原文件缺失的配置行 + 配置区围栏代码块（含```边界行）
            List<String> missingRows = new ArrayList<>();
            List<String> tplCfgBlocks = new ArrayList<>();
            Set<String> tplKeys = new LinkedHashSet<>();
            boolean tplInCfg = false, tplInBlock = false, tplHasCfgBlock = false, tplHasCfgZone = false;
            for (String raw : template) {
                String t = raw.trim();
                if (t.startsWith("##") && t.contains("配置区") && t.contains("开始")) {
                    tplInCfg = true; continue;
                }
                if (t.startsWith("##") && t.contains("配置区") && t.contains("结束")) {
                    tplInCfg = false; tplHasCfgZone = true; continue;
                }
                if (tplInBlock) {
                    tplCfgBlocks.add(raw);
                    if (t.startsWith("```")) tplInBlock = false;
                    continue;
                }
                if (!tplInCfg) continue;
                if (t.startsWith("```")) {
                    tplInBlock = true; tplHasCfgBlock = true; tplCfgBlocks.add(raw);
                    continue;
                }
                if (!t.startsWith("|")) continue;
                String[] cols = t.split("\\|", -1);
                if (cols.length < 3) continue;
                String key = cols[1].trim();
                if (key.isEmpty() || key.matches("[-:\\s]+")) continue;
                tplKeys.add(key);
                if (!origKeys.contains(key)) missingRows.add(raw);
            }
            boolean needBlocks = tplHasCfgBlock && !origHasCfgBlock
                    && !tplCfgBlocks.isEmpty();
            // ④ 定位原文件配置区结束标记（结构校验锚点）；找不到=结构异常，取消不动
            int endIdx = -1;
            for (int i = orig.size() - 1; i >= 0; i--) {
                String t = orig.get(i).trim();
                if (t.startsWith("##") && t.contains("配置区") && t.contains("结束")) {
                    endIdx = i; break;
                }
            }
            if (endIdx < 0) {
                // ★ 第37批：模板本身无配置区（如 公告.md 用「公告区域」+ 纯 json 块）属
                //   正常形态，静默放行（表格无事可做，json 块结果由返回值带回）；
                //   模板有配置区而原文件丢了结束标记才是结构异常，照旧告警
                if (tplHasCfgZone) {
                    logger.warning("[" + label + "] ★升级取消：原文件缺少配置区结束标记，"
                            + "结构异常，表格部分未改动");
                }
                return jsonMerged;
            }
            // ⑤ 定位主表格段（配置区开始→结束之间第一段连续 | 行）的末行；
            //    并收集「孤儿行」= 主表格段之后游离在表格外的模板配置行
            //    （第二十三批：把历史误插到 json 块后/表格区外的行自愈归位）
            int startIdx = -1;
            for (int i = 0; i < endIdx; i++) {
                String t = orig.get(i).trim();
                if (t.startsWith("##") && t.contains("配置区") && t.contains("开始")) {
                    startIdx = i; break;
                }
            }
            int tableEndIdx = -1;
            java.util.List<Integer> orphanIdxs = new ArrayList<>();
            boolean inFence = false;
            for (int i = startIdx + 1; i < endIdx; i++) {
                String t = orig.get(i).trim();
                if (t.startsWith("```")) { inFence = !inFence; continue; }
                if (inFence) continue;
                if (t.startsWith("|")) {
                    String[] cols = t.split("\\|", -1);
                    String key = cols.length >= 3 ? cols[1].trim() : "";
                    boolean isData = !key.isEmpty() && !key.matches("[-:\\s]+");
                    if (tableEndIdx < 0) {
                        if (isData || key.matches("[-:\\s]+")) tableEndIdx = i;
                    } else if (i == tableEndIdx + 1 && (isData
                            || key.matches("[-:\\s]+"))) {
                        tableEndIdx = i;   // 表格段连续延伸
                    } else if (isData && tplKeys.contains(key)) {
                        orphanIdxs.add(i); // 表格外的模板配置行 → 归位
                    }
                }
            }
            boolean hasTable = tableEndIdx >= 0;
            boolean needOrphan = !orphanIdxs.isEmpty();
            if (missingRows.isEmpty() && !needBlocks && !needOrphan) {
                return jsonMerged; // 无新增、无归位（json 块可能已补入）
            }
            // ⑥ 备份原文件 → .bak（失败=表格部分取消，json 块结果保留）
            File bak = new File(file.getParentFile(), file.getName() + ".bak");
            try {
                java.nio.file.Files.copy(file.toPath(), bak.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception e) {
                logger.warning("[" + label + "] ★升级取消：备份 .bak 失败（" + e.getMessage()
                        + "），表格部分未改动");
                return jsonMerged;
            }
            boolean bakOk = bak.exists() && bak.length() == file.length();
            if (bakOk) {
                try {
                    bakOk = java.util.Arrays.equals(
                            java.nio.file.Files.readAllBytes(file.toPath()),
                            java.nio.file.Files.readAllBytes(bak.toPath()));
                } catch (Exception e) { bakOk = false; }
            }
            if (!bakOk) {
                bak.delete();
                logger.warning("[" + label + "] ★升级取消：备份校验不通过，表格部分未改动");
                return jsonMerged;
            }
            // ⑦ 以原文件为基底组装新文件：
            //    a) 先摘掉孤儿行（归位准备）
            //    b) 缺失表格行插到主表格段末行之后（表格内部）；
            //       原文件没有表格（纯 json 配置）才回退插结束标记前
            //    c) 围栏代码块需要时整块补入（保持在表格之后、结束标记之前）
            java.util.List<Integer> orphans = new ArrayList<>(orphanIdxs);
            List<String> out = new ArrayList<>();
            for (int i = 0; i < orig.size(); i++) {
                if (!orphans.contains(i)) out.add(orig.get(i));
            }
            // 摘除孤儿行后重定位表格末行/结束标记
            int newTableEnd = -1, newEndIdx = -1;
            {
                int shift = 0;
                for (int i = 0; i < orig.size(); i++) {
                    if (orphans.contains(i)) { shift++; continue; }
                    if (i == tableEndIdx) newTableEnd = i - shift;
                    if (i == endIdx) newEndIdx = i - shift;
                }
                if (newEndIdx < 0) newEndIdx = out.size() - 1;
            }
            List<String> insert = new ArrayList<>(missingRows);
            if (needBlocks) {
                insert.add("");
                insert.addAll(tplCfgBlocks);
            }
            if (!insert.isEmpty()) {
                int at = hasTable ? newTableEnd + 1 : newEndIdx;
                out.addAll(at, insert);
            }
            // 归位行追加到表格末行之后（缺失行之后），保持模板顺序内聚
            if (hasTable) {
                int at = newTableEnd + 1 + insert.size();
                java.util.List<String> moved = new ArrayList<>();
                for (Integer oi : orphans) moved.add(orig.get(oi));
                out.addAll(at, moved);
            }
            // ⑧ 原子写入；失败则从 .bak 还原
            if (!writeLines(file, out)) {
                try {
                    java.nio.file.Files.copy(bak.toPath(), file.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    logger.warning("[" + label + "] ★升级失败：写入出错，已从 "
                            + bak.getName() + " 还原原文件");
                } catch (Exception e2) {
                    logger.severe("[" + label + "] ★升级失败且还原失败！原文件完整备份仍在: "
                            + bak.getAbsolutePath());
                }
                return jsonMerged;
            }
            logger.info("[" + label + "] 文档配置安全交换完成：补入 " + missingRows.size()
                    + " 行配置" + (needOrphan ? "，归位 " + orphans.size() + " 行到表格内" : "")
                    + (needBlocks ? " + 1 个配置代码块" : "")
                    + "，说明文本与已有配置值原样保留；原文件备份: " + bak.getName());
            return true;
        } catch (Exception e) {
            logger.warning("[" + label + "] 文档配置升级异常（已跳过，保持原文件）: " + e.getMessage());
            return jsonMerged;
        }
    }

    // ==================== ★ 第37批：md 内嵌 json 数据块缺键补入 ====================

    /** md 中第一个可解析为 JsonObject 的 ```json 围栏块（供 mergeMdJsonBlock 用） */
    private static final class MdJsonBlock {
        int contentStart;          // 内容首行下标（fence 开闭行之间）
        int contentEndExclusive;   // 内容结束行下标（不含，= 闭合 fence 行）
        String json;               // 块内文本
        String heading;            // 最近前置 ## 标题（trim），无标题 = ""
    }

    /**
     * ★ 第38批：剥掉 json 文本里的「尾逗号」（对象/数组末尾多余的逗号）。
     *
     * <p>实测 Gson 2.13：{@code JsonReader.setLenient(true)} 与
     * {@code JsonParser.parseString} <b>都不接受</b>尾逗号（报
     * {@code Expected name at line N column M path $.x}）。用户手抖多打一个逗号
     * 就让整块 json 解析失败 → 公告板一条都加载不出来。这里做容错清洗：
     * 只删「逗号后面（忽略空白）紧跟 } 或 ]」的逗号，字符串内的逗号不受影响。
     */
    public static String stripTrailingCommas(String s) {
        if (s == null || s.isEmpty()) return s;
        StringBuilder sb = new StringBuilder(s.length());
        boolean inStr = false, esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                sb.append(c);
                if (esc) { esc = false; continue; }
                if (c == '\\') { esc = true; continue; }
                if (c == '"') inStr = false;
                continue;
            }
            if (c == '"') { inStr = true; sb.append(c); continue; }
            if (c == ',') {
                int j = i + 1;
                while (j < s.length() && Character.isWhitespace(s.charAt(j))) j++;
                if (j < s.length() && (s.charAt(j) == '}' || s.charAt(j) == ']')) {
                    continue; // 尾逗号 → 丢弃
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /**
     * 找文件中第一个内容能解析成 JsonObject 的 ```json 围栏块；
     * 解析不出的块（说明示例、坏 JSON）继续往后找；找不到返回 null。
     * heading 取 fence 之前最近的 ## 行，用于模板/原文件块配对防错位。
     */
    private static MdJsonBlock findFirstJsonObjectBlock(List<String> lines) {
        boolean inFence = false;
        boolean jsonFence = false;
        int bodyStart = -1;
        String heading = "";
        for (int i = 0; i < lines.size(); i++) {
            String t = lines.get(i).trim();
            if (!inFence) {
                if (t.startsWith("##")) { heading = t; continue; }
                if (t.startsWith("```")) {
                    inFence = true;
                    jsonFence = t.equals("```json") || t.startsWith("```json");
                    bodyStart = i + 1;
                }
                continue;
            }
            if (t.startsWith("```")) {
                if (jsonFence && bodyStart < i) {
                    StringBuilder sb = new StringBuilder();
                    for (int j = bodyStart; j < i; j++) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(lines.get(j));
                    }
                    try {
                        // ★ 第38批：剥掉尾逗号再判定 —— 实测 Gson 2.13 连 lenient 都不接受
                        //   尾逗号（Expected name at line N）。若不剥，用户手抖多打的
                        //   逗号会让**数据块**解析失败 → 本函数跳过它继续往后找 →
                        //   选中「示例模板」块 → 更新器把新键插进了示例块（用户第39批
                        //   截图实证）。剥掉后数据块永远能被正确选中。
                        com.google.gson.JsonElement el =
                                com.google.gson.JsonParser.parseString(
                                        stripTrailingCommas(sb.toString()));
                        if (el != null && el.isJsonObject()) {
                            MdJsonBlock b = new MdJsonBlock();
                            b.contentStart = bodyStart;
                            b.contentEndExclusive = i;
                            b.json = sb.toString();
                            b.heading = heading;
                            return b;
                        }
                    } catch (Exception ignore) {
                        // 非 JSON 对象块（示例/坏块）→ 继续找后面的块
                    }
                }
                inFence = false;
                jsonFence = false;
                continue;
            }
        }
        return null;
    }

    /**
     * ★ 第37批：md 内嵌 json 数据块缺键补入（用户口径「模板内公告.md 发生变动，
     * 有新加入的键值对，更新器没动作」—— safeUpgradeDoc 只补表格行，头部 ```json
     * 数据块里的新增键永远不会被合并）。
     *
     * <p>取块口径与各 md 解析器一致：文件中第一个可解析成 JsonObject 的 ```json
     * 围栏块即数据块（公告.md 第一块在公告区域内，示例模板等后续块属说明文档，
     * 永不触碰）；模板块与原文件块的最近前置 ## 标题必须一致才合并，防止错位补键。
     * 合并语义与 upgradeJsonMissing 相同：只补模板有而原文件缺失的键（顶层与嵌套
     * 对象递归），已有值 / 自定义键 / 数组一律原样保留。原文件块解析失败（用户改坏）
     * → 跳过不动。动手前备份 .bak 逐字节校验，写后复解析校验，失败从 .bak 还原。
     *
     * @return true=本次执行了写入
     */
    private boolean mergeMdJsonBlock(File file, List<String> template, String label) {
        try {
            // ① 模板与原文件各取第一个 json 数据块
            MdJsonBlock tpl = findFirstJsonObjectBlock(template);
            if (tpl == null) return false; // 模板无 json 数据块（纯表格 md，正常）
            List<String> orig = readUtf8Lines(java.nio.file.Files.readAllBytes(file.toPath()));
            MdJsonBlock have = findFirstJsonObjectBlock(orig);
            if (have == null) {
                logger.info("[" + label + "] 原文件没有 json 数据块，跳过块合并");
                return false;
            }
            // ② 前置标题配对（防错位：模板块与原文件块必须处在同一 ## 标题下）
            if (!java.util.Objects.equals(tpl.heading, have.heading)) {
                logger.info("[" + label + "] json 块前置标题不一致（模板「" + tpl.heading
                        + "」/ 原文件「" + have.heading + "」），跳过块合并，原文件未改动");
                return false;
            }
            // ③ 两边解析（原文件解析失败=用户改坏，跳过不动）
            com.google.gson.JsonElement tplEl;
            try {
                // ★ 第38批：剥尾逗号后解析（用户手抖多打的逗号不再致命）
                tplEl = com.google.gson.JsonParser.parseString(stripTrailingCommas(tpl.json));
            } catch (Exception e) {
                logger.warning("[" + label + "] 模板 json 数据块解析失败，跳过块合并");
                return false;
            }
            com.google.gson.JsonElement oldEl;
            try {
                oldEl = com.google.gson.JsonParser.parseString(stripTrailingCommas(have.json));
            } catch (Exception e) {
                // ★ 续16-遗留7（回退坏json策略，2026-11-14 用户口径）：原 json 块解析失败（用户删坏花括号）
                //   → 跳过块合并（保持 json 坏状态），让 StackConfigManager.reload 因「json 坏+MD 表无真实物品行」
                //   触发「配置无效已清空映射」→ 堆叠停用。不整块替换为模板（会塞回配置示范键让 json 变合法，
                //   真实物品键又生效 → 坏配置仍正常堆叠，与用户诉求相反）。
                logger.warning("[" + label + "] 原文件 json 数据块解析失败（可能被改坏），跳过块合并（保持坏状态由堆叠管理器清空映射）");
                return false;
            }
            if (!tplEl.isJsonObject() || !oldEl.isJsonObject()) return false;
            // ④ 只补缺失键（已有值 / 自定义键 / 数组一律不碰）
            // ★ 第38批：新补入的键必须落在**顶层最前**（用户口径「模板里 开关状态/
            //   翻页时间 都在最顶层，代码插到了最底层」）——Gson 的 JsonObject.add()
            //   是追加语义，直接补会追加到对象末尾。这里按「模板键顺序」重建顶层：
            //   模板有的键取用户原值（嵌套对象递归补缺键）/ 缺失键取模板默认值，
            //   模板没有而原文件有的用户自定义键追加保留（用户内容不丢）。
            com.google.gson.JsonObject oldRoot = oldEl.getAsJsonObject();
            com.google.gson.JsonObject tplRoot = tplEl.getAsJsonObject();
            com.google.gson.JsonObject root = new com.google.gson.JsonObject();
            List<String> added = new ArrayList<>();
            boolean changed = false;
            for (Map.Entry<String, com.google.gson.JsonElement> en : tplRoot.entrySet()) {
                String k = en.getKey();
                if (k.startsWith("#")) continue; // 模板示例说明键，不算配置
                // ★ 变量名避开 have（外层已有 MdJsonBlock have，同方法内不可重名）
                com.google.gson.JsonElement curVal = oldRoot.get(k);
                if (curVal == null || curVal.isJsonNull()) {
                    root.add(k, en.getValue().deepCopy());
                    added.add(k);
                    changed = true;
                } else {
                    // 已有键 → 保留用户原值；对象则递归补其内部缺失键
                    if (curVal.isJsonObject() && en.getValue().isJsonObject()) {
                        changed |= mergeJsonMissing(curVal.getAsJsonObject(),
                                en.getValue().getAsJsonObject(), k + ".", added);
                    }
                    root.add(k, curVal.deepCopy());
                }
            }
            // 模板没有、原文件有的键（用户自定义）→ 追加保留
            for (Map.Entry<String, com.google.gson.JsonElement> en : oldRoot.entrySet()) {
                if (!root.has(en.getKey())) {
                    root.add(en.getKey(), en.getValue().deepCopy());
                }
            }
            if (!changed || added.isEmpty()) {
                return false; // 无缺失键，幂等
            }
            // ⑤ 备份原文件 → .bak 并逐字节校验（失败=取消，原文件不动）
            File bak = new File(file.getParentFile(), file.getName() + ".bak");
            java.nio.file.Files.copy(file.toPath(), bak.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            boolean bakOk = bak.exists() && bak.length() == file.length();
            if (bakOk) {
                try {
                    bakOk = Arrays.equals(java.nio.file.Files.readAllBytes(file.toPath()),
                            java.nio.file.Files.readAllBytes(bak.toPath()));
                } catch (Exception e) { bakOk = false; }
            }
            if (!bakOk) {
                bak.delete();
                logger.warning("[" + label + "] ★块合并取消：备份 .bak 校验不通过，原文件未改动");
                return false;
            }
            // ⑥ 用合并后 pretty JSON 替换块内容行（fence 行与文件其余部分逐字不动）
            com.google.gson.Gson g = new com.google.gson.GsonBuilder()
                    .setPrettyPrinting().disableHtmlEscaping().create();
            String pretty = g.toJson(root);
            String[] pl = pretty.split("\n", -1);
            List<String> out = new ArrayList<>(orig.subList(0, have.contentStart));
            for (String p : pl) out.add(p);
            out.addAll(orig.subList(have.contentEndExclusive, orig.size()));
            // ⑦ 原子写入 + 复解析校验，失败从 .bak 还原
            if (!writeLines(file, out)) {
                try {
                    java.nio.file.Files.copy(bak.toPath(), file.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    logger.warning("[" + label + "] ★块合并失败：写入出错，已从 "
                            + bak.getName() + " 还原原文件");
                } catch (Exception e2) {
                    logger.severe("[" + label + "] ★块合并失败且还原失败！完整备份仍在: "
                            + bak.getAbsolutePath());
                }
                return false;
            }
            try {
                List<String> chk = readUtf8Lines(java.nio.file.Files.readAllBytes(file.toPath()));
                MdJsonBlock vb = findFirstJsonObjectBlock(chk);
                if (vb == null) throw new IllegalStateException("写回后 json 块丢失");
                com.google.gson.JsonParser.parseString(
                        stripTrailingCommas(vb.json)).getAsJsonObject();
            } catch (Exception e) {
                try {
                    java.nio.file.Files.copy(bak.toPath(), file.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    logger.warning("[" + label + "] ★块合并失败：写后校验不过，已从 "
                            + bak.getName() + " 还原原文件");
                } catch (Exception e2) {
                    logger.severe("[" + label + "] ★块合并失败且还原失败！完整备份仍在: "
                            + bak.getAbsolutePath());
                }
                return false;
            }
            logger.info("[" + label + "] json 数据块安全交换完成：补入 " + added.size()
                    + " 个缺失键 " + added + "，已有配置值与其它内容原样保留；备份: " + bak.getName());
            return true;
        } catch (Exception e) {
            logger.warning("[" + label + "] json 数据块升级异常（已跳过，保持原文件）: " + e.getMessage());
            return false;
        }
    }

    // ==================== 35批：resources 模板通用同步（全量扫描，缺啥补啥） ====================

    /**
     * 通用模板同步（35批，用户口径「处理所有我们插件 resources 里的模板文件，如果插件数据目录
     * 里的文件内容缺了模板里的一些配置值，立刻备份，提取内容出来，安全释放新的。只插入对应的
     * 配置，不能误伤其它内容」）：启动时扫描 jar 内全部资源模板，与插件数据目录逐一对照 ——
     * ① 数据目录缺该文件 → 直接安全释放新版；
     * ② 文件存在但缺模板里的配置值 → 先备份 .bak（逐字节校验）→ 只把缺失项插入，
     *    用户已有配置值、自定义键、说明文档一律原样保留（绝不整文件覆盖）；
     * ③ 内容与模板一致 → 安静跳过（幂等，不产生 .bak）。
     * 按扩展名分派：.md → safeUpgradeDoc（只补配置区表格行，说明文档不动）；
     * .json → 递归缺键补入（Gson 解析失败=用户加了注释/格式特殊 → 跳过不动）；
     * 纯文本（.txt/.yml 等）→ 缺失数据行追加；未识别类型只记录不改动。
     * 任何异常只打日志，绝不影响启动。必须在任何 Manager 读配置文件之前调用（onEnable 早期）。
     */
    public void syncAllResourceTemplates() {
        try {
            java.net.URL loc = ConfigManager.class.getProtectionDomain()
                    .getCodeSource().getLocation();
            if (loc == null) return;
            File jar = new File(loc.toURI());
            if (!jar.isFile()) return; // 开发态（class 目录）无 jar 可扫，跳过
            int released = 0, upgraded = 0, skipped = 0;
            try (java.util.jar.JarFile jf = new java.util.jar.JarFile(jar)) {
                java.util.Enumeration<java.util.jar.JarEntry> en = jf.entries();
                while (en.hasMoreElements()) {
                    java.util.jar.JarEntry je = en.nextElement();
                    if (je.isDirectory()) continue;
                    String name = je.getName();
                    if (name.startsWith("META-INF/")) continue;
                    if (name.endsWith(".class")) continue;
                    if (name.equals("plugin.yml")) continue; // 插件描述文件，不是配置模板
                    try {
                        byte[] tpl;
                        try (InputStream in = jf.getInputStream(je)) {
                            tpl = readAllBytes(in);
                        }
                        if (tpl == null || tpl.length == 0) continue;
                        File target = new File(dataFolder, name);
                        if (!target.exists()) {
                            File parent = target.getParentFile();
                            if (parent != null) parent.mkdirs();
                            java.nio.file.Files.write(target.toPath(), tpl);
                            released++;
                            continue;
                        }
                        byte[] cur = java.nio.file.Files.readAllBytes(target.toPath());
                        if (Arrays.equals(cur, tpl)) continue; // 与模板一致 → 安静
                        String label = "通用模板:" + name;
                        String lower = name.toLowerCase(Locale.ROOT);
                        boolean ok;
                        // ★ 通配智能 JSON：null/空字符串视为合法值不碰，新增键仍补入
                        if (isSmartJson(name)) {
                            ok = upgradeSmartJson(target, tpl, label);
                        }
                        // ★ 第81批：供应商.json 结构特殊（嵌套键名→URL字符串，非同构对象），
                        //   upgradeJsonMissing 的递归补键逻辑会把它搞坏（空对象+写回空对象）。
                        //   这里特殊处理：如果原文件解析后键数 < 模板键数，直接用模板覆盖。
                        else if (lower.endsWith(".json") && name.contains("供应商")) {
                            com.google.gson.JsonElement tplEl2 = com.google.gson.JsonParser.parseString(
                                new String(tpl, StandardCharsets.UTF_8));
                            com.google.gson.JsonElement curEl2 = com.google.gson.JsonParser.parseString(
                                new String(cur, StandardCharsets.UTF_8));
                            int tplKeyCount = tplEl2.isJsonObject() ? tplEl2.getAsJsonObject().size() : 0;
                            int curKeyCount = curEl2.isJsonObject() ? curEl2.getAsJsonObject().size() : 0;
                            if (curKeyCount < tplKeyCount) {
                                java.nio.file.Files.write(target.toPath(), tpl);
                                logger.info("[" + label + "] 原文件键数(" + curKeyCount + ") < 模板(" + tplKeyCount + ")，直接用模板覆盖");
                                upgraded++;
                                ok = true;
                            } else {
                                ok = upgradeJsonMissing(target, tpl, label);
                            }
                        } else if (lower.endsWith(".md")) {
                            ok = safeUpgradeDoc(target, readUtf8Lines(tpl), label);
                        } else if (lower.endsWith(".json")) {
                            ok = upgradeJsonMissing(target, tpl, label);
                        } else if (lower.endsWith(".txt") || lower.endsWith(".yml")
                                || lower.endsWith(".yaml") || lower.endsWith(".cfg")
                                || lower.endsWith(".conf") || lower.endsWith(".properties")
                                || lower.endsWith(".csv")) {
                            ok = upgradeLineList(target, readUtf8Lines(tpl), label);
                        } else {
                            logger.info("[" + label + "] 未识别的资源类型，跳过（不改动）");
                            skipped++;
                            continue;
                        }
                        if (ok) upgraded++;
                    } catch (Throwable inner) {
                        skipped++;
                        logger.warning("[通用模板:" + name + "] 处理失败（已跳过，不影响启动）: "
                                + inner.getMessage());
                    }
                }
            }
            if (released > 0 || upgraded > 0) {
                logger.info("[通用模板] 扫描完成：首装释放 " + released + " 个文件，安全升级 "
                        + upgraded + " 个文件（只补缺失配置，其余原样保留）"
                        + (skipped > 0 ? "，跳过 " + skipped + " 个" : ""));
            }
        } catch (Throwable t) {
            // 兜底：模板同步任何异常都不允许影响插件启动
            logger.warning("[通用模板] 同步异常（已跳过，不影响启动）: " + t.getMessage());
        }
    }

    /** 读 InputStream → 字节数组（jar 资源读取用） */
    private static byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    /** 字节数组 → 行列表（UTF-8，去 BOM，去 CR，去文件末空行） */
    private static List<String> readUtf8Lines(byte[] data) {
        String s = new String(data, StandardCharsets.UTF_8);
        if (!s.isEmpty() && s.charAt(0) == UnicodeChars.BOM) s = s.substring(1);
        List<String> L = new ArrayList<>();
        for (String line : s.split("\n", -1)) {
            if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
            L.add(line);
        }
        if (!L.isEmpty() && L.get(L.size() - 1).isEmpty()) L.remove(L.size() - 1);
        return L;
    }

    /**
     * JSON 配置缺键补入（35批）：以原文件为基底，递归把模板里 target 缺失的键插进去 ——
     * 只插入、绝不覆盖已有值（数组/标量/类型不同一律不碰，用户改过的值原样保留）；
     * 键名以 "#" 开头的视为模板示例说明（opwl.json「以下是模板文件」节），不回插。
     * 原文件 JSON 解析失败（用户加了注释/格式特殊）→ 跳过不动。
     * 动手前备份 .bak 并逐字节校验（失败=取消）；写后重新解析校验，失败从 .bak 还原。
     *
     * @return true=本次执行了升级写入
     */
    /**
     * ★ 通配智能 JSON 合并（2026-12-07）：匹配 SYNC_SMART_JSON_GLOBS 的资源走此路径。
     * <p>
     * 与 upgradeJsonMissing 的区别：
     *   - null / 空字符串 → 视为合法值，不碰（不当缺失键重插，不删）
     *   - 真正的新增键（JAR 模板有、文件完全没有该键名）→ 补入
     *   - 已有键值 → 原样保留（含 null、空字符串）
     *   - 不删任何已有键（用户自定义的键也保留）
     *   - 不重排键顺序
     * <p>
     * 解决 ipcfg.json 事故：mergeJsonMissing 把 null 当"缺失"重插，
     * removeRootLevelDuplicates 删"模板根级无此键"，组合误删 uapipro/ipwhois。
     */
    private boolean upgradeSmartJson(File file, byte[] tplBytes, String label) {
        try {
            String tplText = new String(tplBytes, StandardCharsets.UTF_8);
            if (!tplText.isEmpty() && tplText.charAt(0) == UnicodeChars.BOM) tplText = tplText.substring(1);
            byte[] cur = java.nio.file.Files.readAllBytes(file.toPath());
            String oldText = new String(cur, StandardCharsets.UTF_8);
            if (!oldText.isEmpty() && oldText.charAt(0) == UnicodeChars.BOM) oldText = oldText.substring(1);
            com.google.gson.JsonElement tplEl;
            try {
                tplEl = com.google.gson.JsonParser.parseString(tplText);
            } catch (Exception e) {
                logger.warning("[" + label + "] 智能合并：模板 JSON 解析失败，跳过");
                return false;
            }
            if (!tplEl.isJsonObject()) return false;
            com.google.gson.JsonElement oldEl;
            try {
                oldEl = com.google.gson.JsonParser.parseString(oldText);
            } catch (Exception e) {
                logger.warning("[" + label + "] 智能合并：原文件 JSON 解析失败，跳过不动");
                return false;
            }
            if (!oldEl.isJsonObject()) return false;
            com.google.gson.JsonObject root = oldEl.getAsJsonObject();
            List<String> added = new ArrayList<>();
            boolean merged = mergeSmartJsonMissing(root, tplEl.getAsJsonObject(), "", added);
            if (!merged) {
                return false; // 无新增键，幂等
            }
            // ① 备份原文件 → .bak 并逐字节校验（失败=取消，原文件不动）
            File bak = new File(file.getParentFile(), file.getName() + ".bak");
            java.nio.file.Files.copy(file.toPath(), bak.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            boolean bakOk = bak.exists() && bak.length() == file.length();
            if (bakOk) {
                try {
                    bakOk = Arrays.equals(cur, java.nio.file.Files.readAllBytes(bak.toPath()));
                } catch (Exception e) { bakOk = false; }
            }
            if (!bakOk) {
                bak.delete();
                logger.warning("[" + label + "] ★智能合并取消：备份 .bak 校验不通过，原文件未改动");
                return false;
            }
            // ② 写回（pretty + 不转义 HTML），写后复解析校验
            com.google.gson.Gson g = new com.google.gson.GsonBuilder()
                    .setPrettyPrinting().disableHtmlEscaping().create();
            try {
                byte[] out = g.toJson(root).getBytes(StandardCharsets.UTF_8);
                java.nio.file.Files.write(file.toPath(), out);
                com.google.gson.JsonParser.parseString(
                        new String(out, StandardCharsets.UTF_8)).getAsJsonObject();
            } catch (Exception e) {
                try {
                    java.nio.file.Files.copy(bak.toPath(), file.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    logger.warning("[" + label + "] ★智能合并失败：写入/校验出错，已从 "
                            + bak.getName() + " 还原原文件");
                } catch (Exception e2) {
                    logger.severe("[" + label + "] ★智能合并失败且还原失败！完整备份仍在: "
                            + bak.getAbsolutePath());
                }
                return false;
            }
            logger.info("[" + label + "] 智能合并完成：补入 " + added.size()
                    + " 个新增键 " + added + "，null/空字符串值原样保留，不删任何键；备份: " + bak.getName());
            return true;
        } catch (Exception e) {
            logger.warning("[" + label + "] 智能合并异常（已跳过，保持原文件）: " + e.getMessage());
            return false;
        }
    }

    /**
     * ★ 智能合并递归：只补"文件完全没有"的键，null/空字符串视为合法值不碰。
     * <p>
     * 与 mergeJsonMissing 的核心区别：
     *   mergeJsonMissing: have == null || have.isJsonNull() → 当缺失重插
     *   mergeSmartJsonMissing: 只有 have == null（键完全不存在）才补入；
     *                          have.isJsonNull() → 合法值，不碰
     */
    private boolean mergeSmartJsonMissing(com.google.gson.JsonObject target,
            com.google.gson.JsonObject tpl, String path, List<String> added) {
        boolean changed = false;
        for (Map.Entry<String, com.google.gson.JsonElement> en : tpl.entrySet()) {
            String k = en.getKey();
            if (k.startsWith("#")) continue; // 模板示例说明键，不算配置
            com.google.gson.JsonElement have = target.get(k);
            if (have == null) {
                // ★ 键完全不存在 → 补入模板值（无论模板值是 null 还是其他）
                target.add(k, en.getValue().deepCopy());
                added.add(path + k);
                changed = true;
            } else if (have.isJsonObject() && en.getValue().isJsonObject()) {
                // 嵌套对象 → 递归
                changed |= mergeSmartJsonMissing(have.getAsJsonObject(),
                        en.getValue().getAsJsonObject(), path + k + ".", added);
            }
            // ★ have != null（含 isJsonNull()）→ 已有值，原样保留，不碰
            //   这就是和普通 mergeJsonMissing 的关键区别：null 不再当"缺失"
        }
        return changed;
    }

    private boolean upgradeJsonMissing(File file, byte[] tplBytes, String label) {
        try {
            String tplText = new String(tplBytes, StandardCharsets.UTF_8);
            if (!tplText.isEmpty() && tplText.charAt(0) == UnicodeChars.BOM) tplText = tplText.substring(1);
            byte[] cur = java.nio.file.Files.readAllBytes(file.toPath());
            String oldText = new String(cur, StandardCharsets.UTF_8);
            if (!oldText.isEmpty() && oldText.charAt(0) == UnicodeChars.BOM) oldText = oldText.substring(1);
            com.google.gson.JsonElement tplEl;
            try {
                tplEl = com.google.gson.JsonParser.parseString(tplText);
            } catch (Exception e) {
                logger.warning("[" + label + "] 模板 JSON 解析失败，跳过");
                return false;
            }
            if (!tplEl.isJsonObject()) return false;
            com.google.gson.JsonElement oldEl;
            try {
                oldEl = com.google.gson.JsonParser.parseString(oldText);
            } catch (Exception e) {
                logger.warning("[" + label + "] 原文件 JSON 解析失败（可能含注释或被改坏），跳过不动");
                return false;
            }
            if (!oldEl.isJsonObject()) {
                logger.warning("[" + label + "] 原文件 JSON 顶层不是对象，跳过不动");
                return false;
            }
            com.google.gson.JsonObject root = oldEl.getAsJsonObject();
            List<String> added = new ArrayList<>();
            boolean merged = mergeJsonMissing(root, tplEl.getAsJsonObject(), "", added);
            boolean cleaned = removeRootLevelDuplicates(root, tplEl.getAsJsonObject());
            boolean reordered = reorderToTemplateOrder(root, tplEl.getAsJsonObject());
            if (!merged && !cleaned && !reordered) {
                return false; // 无缺失键、无多余键、顺序一致，幂等
            }
            // ① 备份原文件 → .bak 并逐字节校验（失败=取消，原文件不动）
            File bak = new File(file.getParentFile(), file.getName() + ".bak");
            java.nio.file.Files.copy(file.toPath(), bak.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            boolean bakOk = bak.exists() && bak.length() == file.length();
            if (bakOk) {
                try {
                    bakOk = Arrays.equals(cur, java.nio.file.Files.readAllBytes(bak.toPath()));
                } catch (Exception e) { bakOk = false; }
            }
            if (!bakOk) {
                bak.delete();
                logger.warning("[" + label + "] ★升级取消：备份 .bak 校验不通过，原文件未改动");
                return false;
            }
            // ② 写回（pretty + 不转义 HTML，与 OpWhiteListManager 写回同款格式），写后复解析校验
            com.google.gson.Gson g = new com.google.gson.GsonBuilder()
                    .setPrettyPrinting().disableHtmlEscaping().create();
            try {
                byte[] out = g.toJson(root).getBytes(StandardCharsets.UTF_8);
                java.nio.file.Files.write(file.toPath(), out);
                com.google.gson.JsonParser.parseString(
                        new String(out, StandardCharsets.UTF_8)).getAsJsonObject();
            } catch (Exception e) {
                try {
                    java.nio.file.Files.copy(bak.toPath(), file.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    logger.warning("[" + label + "] ★升级失败：写入/校验出错，已从 "
                            + bak.getName() + " 还原原文件");
                } catch (Exception e2) {
                    logger.severe("[" + label + "] ★升级失败且还原失败！完整备份仍在: "
                            + bak.getAbsolutePath());
                }
                return false;
            }
            logger.info("[" + label + "] JSON 配置安全交换完成：补入 " + added.size()
                    + " 个缺失键 " + added + "，已有配置值与其它内容原样保留；备份: " + bak.getName());
            return true;
        } catch (Exception e) {
            logger.warning("[" + label + "] JSON 配置升级异常（已跳过，保持原文件）: " + e.getMessage());
            return false;
        }
    }

    /**
     * ★ 第77批-后续修复 + 第81批修复bug：清理根级多余键。
     * <p>
     * 第77批：历史同步 bug 导致某些本应嵌套在 配置部分.2 内的键
     * （如 填写规范、配置填写示例）被误加到 models.json 根级，造成键值重复。
     * <p>
     * ★ 第81批修复：第77批硬编码了「人设部分/配置部分」两个键名，
     *   对供应商.json 这种根级键名不同的配置文件，会把所有键都删掉 → 清空成 {}。
     *   改为通用逻辑：只删除模板里没有的根级键（传入 tpl 做键集合对比）。
     */
    private boolean removeRootLevelDuplicates(com.google.gson.JsonObject root,
                                               com.google.gson.JsonObject tpl) {
        List<String> toRemove = new ArrayList<>();
        for (String key : root.keySet()) {
            if (!tpl.has(key)) {
                toRemove.add(key);
            }
        }
        for (String key : toRemove) {
            root.remove(key);
            logger.info("[配置升级] 清理根级多余键: " + key + "（模板根级无此键）");
        }
        return !toRemove.isEmpty();
    }

    /**
     * ★ 第77批修复（#353）：按模板键顺序重排 target 的键（递归处理嵌套对象）。
     * <p>
     * mergeJsonMissing 用 target.add() 插入缺失键，Gson JsonObject
     * 底层是 LinkedHashMap，add() 把新键追加到末尾而非模板对应位置。
     * 此方法在 mergeJsonMissing 之后调用，按模板顺序重建 JsonObject。
     * <p>
     * 递归处理嵌套对象（如 配置部分.2 内的键顺序），确保所有层级都按模板排列。
     *
     * @param target 已补入缺失键的对象（会被重建）
     * @param tpl    模板对象（提供键顺序）
     */
    private boolean reorderToTemplateOrder(com.google.gson.JsonObject target,
                                            com.google.gson.JsonObject tpl) {
        com.google.gson.JsonObject reordered = new com.google.gson.JsonObject();
        boolean changed = false;
        // 先按模板顺序放入模板中存在的键
        for (Map.Entry<String, com.google.gson.JsonElement> en : tpl.entrySet()) {
            String k = en.getKey();
            if (k.startsWith("#")) continue;
            com.google.gson.JsonElement have = target.get(k);
            if (have != null) {
                // 递归重排嵌套对象
                if (have.isJsonObject() && en.getValue().isJsonObject()) {
                    changed |= reorderToTemplateOrder(have.getAsJsonObject(), en.getValue().getAsJsonObject());
                }
                reordered.add(k, have);
            }
        }
        // 再放入 target 中存在但模板中没有的键（用户自定义键保留）
        for (Map.Entry<String, com.google.gson.JsonElement> en : target.entrySet()) {
            String k = en.getKey();
            if (!reordered.has(k)) {
                // 递归重排嵌套对象
                if (en.getValue().isJsonObject()) {
                    reorderToTemplateOrder(en.getValue().getAsJsonObject(), new com.google.gson.JsonObject());
                }
                reordered.add(k, en.getValue());
            }
        }
        // 检查顺序是否变化
        if (target.size() == reordered.size()) {
            boolean orderMatch = true;
            int i = 0;
            for (String k : target.keySet()) {
                if (!k.equals(reordered.keySet().toArray(new String[0])[i])) {
                    orderMatch = false;
                    break;
                }
                i++;
            }
            if (orderMatch) return changed; // 顺序一致，未变化
        }
        changed = true;
        // 清空原 target 并写入重排后的内容
        for (String key : new java.util.ArrayList<>(target.keySet())) {
            target.remove(key);
        }
        for (Map.Entry<String, com.google.gson.JsonElement> en : reordered.entrySet()) {
            target.add(en.getKey(), en.getValue());
        }
        return changed;
    }

    /** 递归把模板里 target 缺失的键补进去（只插入不覆盖；# 说明键跳过） */
    private boolean mergeJsonMissing(com.google.gson.JsonObject target,
            com.google.gson.JsonObject tpl, String path, List<String> added) {
        boolean changed = false;
        for (Map.Entry<String, com.google.gson.JsonElement> en : tpl.entrySet()) {
            String k = en.getKey();
            if (k.startsWith("#")) continue; // 模板示例说明键，不算配置，不回插
            com.google.gson.JsonElement have = target.get(k);
            if (have == null || have.isJsonNull()) {
                // ★ 修复：先在 target 子树里找同名键（用户可能把键放错了层级）。
                //   找到则把「与模板值不同」的那次（用户真正改过的值）移到当前层级，
                //   并清除其余错位副本 —— 避免补入模板副本造成重复块。
                com.google.gson.JsonElement moved = findMisplacedAndMove(
                        target, k, tpl, en.getValue(), added, path);
                if (moved != null) {
                    target.add(k, moved);
                    added.add(path + k + "（从深层移正，保留用户值）");
                } else {
                    target.add(k, en.getValue().deepCopy());
                    added.add(path + k);
                }
                changed = true;
            } else if (have.isJsonObject() && en.getValue().isJsonObject()) {
                changed |= mergeJsonMissing(have.getAsJsonObject(),
                        en.getValue().getAsJsonObject(), path + k + ".", added);
            } else if (!have.isJsonObject() && en.getValue().isJsonObject()) {
                // ★ 第75批：类型冲突——target 是数组/标量，tpl 是对象
                //   说明配置格式已升级（如黑名单从数组→对象），用模板对象覆盖旧值
                //   但先备份旧值里的说明性字段（如有）
                target.add(k, en.getValue().deepCopy());
                added.add(path + k + "（类型升级：数组/标量→对象）");
                changed = true;
            } else if (!have.getClass().equals(en.getValue().getClass())) {
                // ★ 第78批：类型不匹配——target 和 template 的 JSON 类型不同
                //   例：target 的 说明 是字符串，template 的 说明 是数组
                //   用 template 值覆盖，让用户看到正确的格式
                target.add(k, en.getValue().deepCopy());
                added.add(path + k + "（类型升级：" + have.getClass().getSimpleName()
                        + "→" + en.getValue().getClass().getSimpleName() + "）");
                changed = true;
            }
            // 已存在的对象/数组/标量 → 不碰，用户值原样保留
        }
        return changed;
    }

    /**
     * ★ 修复：target 中缺失键 key 时，在 target 子树（不含 target 自身）里找同名键。
     * <p>历史事故：用户手动改 models.json 时把「配置部分.2」整块误嵌进「配置部分.1」内层，
     * 而补全逻辑只看当前层级，发现 "2" 缺失就补一份模板副本 → 出现重复块（且原错位块仍在）。
     * <p>本方法把错位块移回模板规定的层级（保留用户值），并清除多余副本。
     * 选择哪一份：优先取「与模板差异最大」的那份（用户真正改过的值改得最多）。
     * <p>保护：若模板在当前层级子树里该键出现多次（如通用键名「说明」多处合法存在），
     * 无法判断哪份是错位 → 直接返回 null 走原补全逻辑，避免误伤正常结构。
     *
     * @return 选中的错位值（已从原位置移除）；子树里没有同名键则返回 null
     */
    private com.google.gson.JsonElement findMisplacedAndMove(
            com.google.gson.JsonObject target, String key,
            com.google.gson.JsonObject tpl, com.google.gson.JsonElement tplValue,
            List<String> added, String path) {
        if (countKeyInSubtree(tpl, key) > 1) return null;
        List<com.google.gson.JsonObject> parents = new ArrayList<>();
        List<com.google.gson.JsonElement> vals = new ArrayList<>();
        List<String> paths = new ArrayList<>();
        collectKeyOccurrences(target, key, parents, vals, paths, path);
        if (vals.isEmpty()) return null;
        // 优先选「与模板差异最大」的那份（用户真正改过的值改得最多）；
        // 差异数相同则取最先找到的（更浅层）
        int best = 0;
        int bestScore = -1;
        for (int i = 0; i < vals.size(); i++) {
            int score = countDifferences(vals.get(i), tplValue);
            if (score > bestScore) { bestScore = score; best = i; }
        }
        for (int i = 0; i < parents.size(); i++) {
            parents.get(i).remove(key);
            if (i != best) added.add(paths.get(i) + "（清除错位副本）");
        }
        return vals.get(best);
    }

    /**
     * 统计两个 JSON 元素「不同的叶子值」数量（用于判断哪份错位副本是用户真正改过的）。
     * 对象：合并键集合逐键递归；数组：逐个位置递归 + 长度差；标量：不等即 1。
     */
    private int countDifferences(com.google.gson.JsonElement a,
            com.google.gson.JsonElement b) {
        if (a == null && b == null) return 0;
        if (a == null || b == null) return 1;
        if (a.isJsonObject() && b.isJsonObject()) {
            java.util.Set<String> keys = new java.util.HashSet<>();
            for (String k : a.getAsJsonObject().keySet()) keys.add(k);
            for (String k : b.getAsJsonObject().keySet()) keys.add(k);
            int n = 0;
            for (String k : keys) {
                n += countDifferences(a.getAsJsonObject().get(k),
                        b.getAsJsonObject().get(k));
            }
            return n;
        }
        if (a.isJsonArray() && b.isJsonArray()) {
            int n = Math.abs(a.getAsJsonArray().size()
                    - b.getAsJsonArray().size());
            int m = Math.min(a.getAsJsonArray().size(),
                    b.getAsJsonArray().size());
            for (int i = 0; i < m; i++) {
                n += countDifferences(a.getAsJsonArray().get(i),
                        b.getAsJsonArray().get(i));
            }
            return n;
        }
        return a.equals(b) ? 0 : 1;
    }

    /**
     * 统计模板对象子树里 key 的出现次数（含 obj 顶层）。
     * 用于判断「该键在当前层级的模板子树里是否唯一」——唯一才允许搬移错位副本。
     */
    private int countKeyInSubtree(com.google.gson.JsonObject obj, String key) {
        int n = 0;
        for (Map.Entry<String, com.google.gson.JsonElement> en : obj.entrySet()) {
            if (en.getKey().equals(key)) n++;
            if (en.getValue() != null && en.getValue().isJsonObject()) {
                n += countKeyInSubtree(en.getValue().getAsJsonObject(), key);
            }
        }
        return n;
    }

    /**
     * 递归收集 obj 的子树里所有名为 key 的键（不含 obj 自身）。
     * 只深入对象值（数组/标量不可能是容器），记录父对象 / 值 / 路径，供移正与清重。
     */
    private void collectKeyOccurrences(com.google.gson.JsonObject obj, String key,
            List<com.google.gson.JsonObject> parents,
            List<com.google.gson.JsonElement> vals,
            List<String> paths, String path) {
        for (Map.Entry<String, com.google.gson.JsonElement> en : obj.entrySet()) {
            com.google.gson.JsonElement v = en.getValue();
            if (v == null || !v.isJsonObject()) continue;
            com.google.gson.JsonElement got = v.getAsJsonObject().get(key);
            String childPath = path + en.getKey() + ".";
            if (got != null) {
                parents.add(v.getAsJsonObject());
                vals.add(got);
                paths.add(childPath + key);
            }
            collectKeyOccurrences(v.getAsJsonObject(), key, parents, vals, paths, childPath);
        }
    }

    /**
     * 纯文本行列表缺行补入（35批，illegal_domains.txt 等）：原文件没有的模板数据行
     * （非空非注释）追加到文件末尾；已有行、用户自加行原样保留。
     * 备份/校验/写失败还原与 safeUpgrade 同一套安全约定。
     *
     * @return true=本次执行了升级写入
     */
    private boolean upgradeLineList(File file, List<String> tpl, String label) {
        try {
            List<String> orig = readUtf8Lines(java.nio.file.Files.readAllBytes(file.toPath()));
            Set<String> have = new HashSet<>();
            for (String raw : orig) {
                String t = raw.trim();
                if (!t.isEmpty()) have.add(t);
            }
            List<String> missing = new ArrayList<>();
            for (String raw : tpl) {
                String t = raw.trim();
                if (t.isEmpty() || t.startsWith("#")) continue;
                if (!have.contains(t)) missing.add(raw);
            }
            if (missing.isEmpty()) return false; // 幂等
            File bak = new File(file.getParentFile(), file.getName() + ".bak");
            java.nio.file.Files.copy(file.toPath(), bak.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            boolean bakOk = bak.exists() && bak.length() == file.length();
            if (bakOk) {
                try {
                    bakOk = Arrays.equals(
                            java.nio.file.Files.readAllBytes(file.toPath()),
                            java.nio.file.Files.readAllBytes(bak.toPath()));
                } catch (Exception e) { bakOk = false; }
            }
            if (!bakOk) {
                bak.delete();
                logger.warning("[" + label + "] ★升级取消：备份 .bak 校验不通过，原文件未改动");
                return false;
            }
            List<String> out = new ArrayList<>(orig);
            out.add("");
            out.add("# ===== 以下为模板补充行（通用模板同步自动补入，可自行删改） =====");
            out.addAll(missing);
            if (!writeLines(file, out)) {
                try {
                    java.nio.file.Files.copy(bak.toPath(), file.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    logger.warning("[" + label + "] ★升级失败：写入出错，已从 "
                            + bak.getName() + " 还原原文件");
                } catch (Exception e2) {
                    logger.severe("[" + label + "] ★升级失败且还原失败！完整备份仍在: "
                            + bak.getAbsolutePath());
                }
                return false;
            }
            logger.info("[" + label + "] 行列表安全交换完成：补入 " + missing.size()
                    + " 行，已有内容原样保留；备份: " + bak.getName());
            return true;
        } catch (Exception e) {
            logger.warning("[" + label + "] 行列表升级异常（已跳过，保持原文件）: " + e.getMessage());
            return false;
        }
    }

    private double parseDouble(String s, double def) { try { return Double.parseDouble(s.trim()); } catch (Exception e) { return def; } }
    private int parseInt(String s, int def) { try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; } }
    

    /**
     * 将自然语言时间字符串解析为秒数
     * 支持：90 | 1:30 | 1.30 | 一分钟三十秒 | 2分钟 | 90秒 | minute | min | II | IX | 贰分 | Roman numerals
     */
    public int parseIntFromString(String s) {
        if (s == null || s.trim().isEmpty()) return 90;
        String trimmed = s.trim();

        // ====== 0. 中文混合解析（优先：支持"2分钟"、"一分钟三十秒"、"贰分钟"等） ======
        String testTrimmed = trimmed;
        boolean hasChinese = false;
        for (int ci = 0; ci < testTrimmed.length(); ci++) {
            char cc = testTrimmed.charAt(ci);
            if (cc >= '一' && cc <= '鿿') { hasChinese = true; break; }
        }
        if (hasChinese) {
            int cnResult = parseChineseTime(testTrimmed);
            if (cnResult >= 0) return cnResult;
        }

        // ====== 1. 英文混合解析（支持"2 minutes"、"one hour thirty seconds"等） ======
        int enResult = parseEnglishTime(testTrimmed.toLowerCase());
        if (enResult >= 0) return enResult;

        // ====== 2. 纯数字（秒） ======
        try { return Integer.parseInt(testTrimmed); } catch (Exception ignored) {}

        // ====== 3. 冒号分隔 mm:ss ======
        if (testTrimmed.contains(":")) {
            String[] parts = testTrimmed.split(":");
            try {
                int min = Integer.parseInt(parts[0].trim());
                int sec = parts.length > 1 ? Integer.parseInt(parts[1].trim()) : 0;
                return min * 60 + sec;
            } catch (Exception ignored) {}
        }

        // ====== 4. 点号分隔 mm.ss ======
        if (testTrimmed.matches(".*\\d+\\.\\d+.*")) {
            try {
                String[] parts = testTrimmed.split("\\.");
                if (parts.length == 2 && parts[0].matches("\\d+") && parts[1].matches("\\d+")) {
                    int min = Integer.parseInt(parts[0]);
                    int sec = Integer.parseInt(parts[1]);
                    return min * 60 + sec;
                }
            } catch (Exception ignored) {}
        }

        // ====== 5. 罗马数字（支持含空格：如"ii ii"→10） ======
        String testLower = testTrimmed.toLowerCase();
        if (testLower.chars().allMatch(c -> "ivxlcdm ".indexOf(c) >= 0) && !testTrimmed.replace(" ", "").isEmpty()) {
            String[] parts = testTrimmed.split("\\s+");
            int total = 0;
            for (String part : parts) {
                if (part.isEmpty()) continue;
                int val = parseRoman(part);
                if (val > 0) total += val;
            }
            if (total > 0) return total;
        }

        // ====== 6. 兜底：提取所有数字 ======
        java.util.regex.Matcher nm = java.util.regex.Pattern.compile("\\d+").matcher(testTrimmed);
        java.util.List<Integer> nums = new java.util.ArrayList<>();
        while (nm.find()) nums.add(Integer.parseInt(nm.group()));
        if (nums.size() == 1) return nums.get(0);
        if (nums.size() >= 2) return nums.get(0) * 60 + nums.get(1);

        return 90;
    }

    /** 解析单个罗马数字串 */
    private int parseRoman(String s) {
        s = s.toLowerCase();
        java.util.Map<Character, Integer> m = new java.util.HashMap<>();
        m.put('i', 1); m.put('v', 5); m.put('x', 10);
        m.put('l', 50); m.put('c', 100); m.put('d', 500); m.put('m', 1000);
        int total = 0, prev = 0;
        for (int i = s.length() - 1; i >= 0; i--) {
            int curr = m.getOrDefault(s.charAt(i), 0);
            if (curr < prev) total -= curr; else total += curr;
            prev = curr;
        }
        return total;
    }

    /**
     * 中文时间解析（含阿拉伯数字+中文单位混合，如"2分钟"、"90秒"、"一分钟三十秒"、"贰分"等）
     * 返回秒数，无法解析返回-1
     */
    private int parseChineseTime(String raw) {
        // 中文数字映射（含繁体/大写/各种变体）
        java.util.Map<String, Integer> cnDigit = new java.util.LinkedHashMap<>();
        cnDigit.put("零", 0); cnDigit.put("〇", 0);
        cnDigit.put("一", 1); cnDigit.put("壹", 1); cnDigit.put("幺", 1);
        cnDigit.put("二", 2); cnDigit.put("贰", 2); cnDigit.put("貳", 2); cnDigit.put("两", 2); cnDigit.put("弐", 2);
        cnDigit.put("三", 3); cnDigit.put("叁", 3); cnDigit.put("參", 3);
        cnDigit.put("四", 4); cnDigit.put("肆", 4);
        cnDigit.put("五", 5); cnDigit.put("伍", 5);
        cnDigit.put("六", 6); cnDigit.put("陆", 6); cnDigit.put("陸", 6);
        cnDigit.put("七", 7); cnDigit.put("柒", 7); cnDigit.put("漆", 7);
        cnDigit.put("八", 8); cnDigit.put("捌", 8);
        cnDigit.put("九", 9); cnDigit.put("玖", 9);

        // 时间单位映射（优先匹配长单位）
        java.util.List<java.util.Map.Entry<String, Integer>> unitsList = new java.util.ArrayList<>();
        unitsList.add(new java.util.AbstractMap.SimpleEntry<>("秒钟", 1));
        unitsList.add(new java.util.AbstractMap.SimpleEntry<>("小时", 3600));
        unitsList.add(new java.util.AbstractMap.SimpleEntry<>("小時", 3600));
        unitsList.add(new java.util.AbstractMap.SimpleEntry<>("分钟", 60));
        unitsList.add(new java.util.AbstractMap.SimpleEntry<>("分鍾", 60));
        unitsList.add(new java.util.AbstractMap.SimpleEntry<>("分鐘", 60));
        unitsList.add(new java.util.AbstractMap.SimpleEntry<>("分種", 60));
        unitsList.add(new java.util.AbstractMap.SimpleEntry<>("秒", 1));
        unitsList.add(new java.util.AbstractMap.SimpleEntry<>("分", 60));
        unitsList.add(new java.util.AbstractMap.SimpleEntry<>("钟", 60));
        unitsList.add(new java.util.AbstractMap.SimpleEntry<>("鐘", 60));
        unitsList.add(new java.util.AbstractMap.SimpleEntry<>("時", 3600));
        unitsList.add(new java.util.AbstractMap.SimpleEntry<>("s", 1));
        unitsList.add(new java.util.AbstractMap.SimpleEntry<>("m", 60));
        unitsList.add(new java.util.AbstractMap.SimpleEntry<>("h", 3600));

        java.util.Set<String> multipliers = new java.util.HashSet<>(
            java.util.Arrays.asList("十", "拾", "百", "佰", "千", "仟", "万"));
        
        // 英文数字映射（混合解析用）
        java.util.Map<String, Integer> enDigit = new java.util.LinkedHashMap<>();
        enDigit.put("zero", 0); enDigit.put("one", 1); enDigit.put("two", 2); enDigit.put("three", 3); enDigit.put("four", 4);
        enDigit.put("five", 5); enDigit.put("six", 6); enDigit.put("seven", 7); enDigit.put("eight", 8); enDigit.put("nine", 9);
        enDigit.put("ten", 10); enDigit.put("eleven", 11); enDigit.put("twelve", 12); enDigit.put("thirteen", 13);
        enDigit.put("fourteen", 14); enDigit.put("fifteen", 15); enDigit.put("sixteen", 16); enDigit.put("seventeen", 17);
        enDigit.put("eighteen", 18); enDigit.put("nineteen", 19);
        enDigit.put("twenty", 20); enDigit.put("thirty", 30); enDigit.put("forty", 40); enDigit.put("fifty", 50);
        enDigit.put("sixty", 60); enDigit.put("seventy", 70); enDigit.put("eighty", 80); enDigit.put("ninety", 90);
        enDigit.put("hundred", 100); enDigit.put("thousand", 1000);
        
        String s = raw;
        int totalSeconds = 0;
        int pendingValue = 0;

        // ★ 第一步：按最大匹配原则分词
        java.util.List<String> tokens = new java.util.ArrayList<>();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c >= '一' && c <= '鿿') {
                // 尝试2字符匹配（先匹配单位复合词）
                if (i + 1 < s.length() && s.charAt(i+1) >= '一' && s.charAt(i+1) <= '鿿') {
                    String two = s.substring(i, i+2);
                    boolean matchedUnit = false;
                    for (var entry : unitsList) {
                        if (entry.getKey().equals(two)) {
                            tokens.add(two);
                            i += 2;
                            matchedUnit = true;
                            break;
                        }
                    }
                    if (matchedUnit) continue;
                    
                    // 检查两个中文字符串是否可以组合成中文数字（如"十五"→15、「三十」→30、「一百」→100）
                    String firstChar = String.valueOf(s.charAt(i));
                    String secondChar = String.valueOf(s.charAt(i+1));
                    Integer dFirst = cnDigit.get(firstChar);
                    Integer dSecond = cnDigit.get(secondChar);
                    
                    if (dFirst != null && dSecond != null) {
                        // 两个都是数字 → 拼成一个完整中文数字（如"一二"→12, "二五"→25）
                        tokens.add(firstChar + secondChar);
                        i += 2;
                        continue;
                    }
                    // 注：原此处有一个恒为空的 if 分支（"数字+乘法器"），
                    // 条件为真时也只是什么都不做，等价于直接落到下面的「拆开」逻辑，
                    // 故已删除该死分支（避免空 if 体）。
                    // 不满足组合条件 → 拆开
                    tokens.add(firstChar);
                    i++;
                } else {
                    tokens.add(String.valueOf(c));
                    i++;
                }
            } else if ((c >= '0' && c <= '9') || c == '.') {
                int start = i;
                while (i < s.length() && ((s.charAt(i) >= '0' && s.charAt(i) <= '9') || s.charAt(i) == '.')) i++;
                tokens.add(s.substring(start, i));
            } else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                int start = i;
                while (i < s.length() && ((s.charAt(i) >= 'a' && s.charAt(i) <= 'z') || (s.charAt(i) >= 'A' && s.charAt(i) <= 'Z'))) i++;
                tokens.add(s.substring(start, i).toLowerCase());
            } else {
                i++;
            }
        }

        // ★ 第二步：将token中的中文数字组合串解析为实际数值
        // 如"十五"→15、"三十"→30、「一百二十」→120
        java.util.List<Integer> parsedTokens = new java.util.ArrayList<>();
        for (String tok : tokens) {
            // 检查是否是多字符中文数字组合（如"十五"）
            boolean isMultiCharNum = false;
            for (String t : tokens) {
                if (t.equals(tok) && t.length() > 1 && t.chars().allMatch(c -> (c >= '一' && c <= '鿿') || (c >= '0' && c <= '9'))) {
                    // 所有字符都是中文数字或乘法器 → 解析中文数字组合
                    int val = evalChineseCompoundNum(tok, cnDigit, multipliers);
                    if (val >= 0) {
                        parsedTokens.add(val);
                        isMultiCharNum = true;
                        break;
                    }
                }
            }
            if (isMultiCharNum) continue;
            parsedTokens.add(null); // placeholder
        }
        
        // ★ 第三步：遍历解析后的token序列，计算总值
        for (int idx = 0; idx < tokens.size(); idx++) {
            String tok = tokens.get(idx);
            
            // 检查是否是中文复合数字（已通过parsedTokens解析为整数）
            if (parsedTokens.get(idx) != null) {
                int val = parsedTokens.get(idx);
                if (val >= 0) {
                    pendingValue = val;
                }
                continue;
            }
            
            // 中文数字映射
            Integer digit = cnDigit.get(tok);
            if (digit != null) {
                pendingValue = digit;
                continue;
            }

            // 乘法器（十百千万）
            if (multipliers.contains(tok)) {
                if (pendingValue == 0) pendingValue = 1;
                if (tok.equals("十") || tok.equals("拾")) pendingValue *= 10;
                else if (tok.equals("百") || tok.equals("佰")) pendingValue *= 100;
                else if (tok.equals("千") || tok.equals("仟")) pendingValue *= 1000;
                else if (tok.equals("万")) pendingValue *= 10000;
                continue;
            }

            // 时间单位
            Integer unitMul = null;
            for (var entry : unitsList) {
                if (entry.getKey().equals(tok)) {
                    unitMul = entry.getValue();
                    break;
                }
            }
            if (unitMul != null) {
                if (pendingValue == 0) pendingValue = 1;
                totalSeconds += pendingValue * unitMul;
                pendingValue = 0;
                continue;
            }

            // 阿拉伯数字
            try {
                if (tok.contains(".")) pendingValue = (int) Double.parseDouble(tok);
                else pendingValue = Integer.parseInt(tok);
                continue;
            } catch (Exception ignored) {}

            // 英文数字单词（混合解析：如"壹零zero秒" → 100秒）
            Integer enVal = enDigit.get(tok);
            if (enVal != null) {
                pendingValue = enVal;
                continue;
            }

            // ★ 罗马数字（如"II分X秒"→2分10秒=130秒）
            if (tok.length() > 0 && tok.chars().allMatch(c -> "ivxlcdm".indexOf(c) >= 0)) {
                int romanVal = parseRoman(tok);
                if (romanVal > 0) {
                    pendingValue = romanVal;
                    continue;
                }
            }
            
            // 无法识别的token
            pendingValue = 0;
        }

        // 剩余的pendingValue当作秒
        totalSeconds += pendingValue;

        return totalSeconds > 0 ? totalSeconds : -1;
    }

    /** 评估中文数字组合串（如"十五"→15、「一百二十三」→123） */
    private int evalChineseCompoundNum(String s, java.util.Map<String, Integer> cnDigit, java.util.Set<String> multipliers) {
        int total = 0, current = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            String ch = String.valueOf(c);
            Integer d = cnDigit.get(ch);
            if (d != null && d > 0) {
                if (current > 0) current = current * 10 + d;
                else current = d;
            } else if (d != null && d == 0) {
                // 数字 0：跳过，不参与累加（原为空体，在 for 循环里等价于 continue）
                continue;
            } else if (multipliers.contains(ch)) {
                if (ch.equals("十") || ch.equals("拾")) current = (current == 0 ? 1 : current) * 10;
                else if (ch.equals("百") || ch.equals("佰")) current = (current == 0 ? 1 : current) * 100;
                else if (ch.equals("千") || ch.equals("仟")) current = (current == 0 ? 1 : current) * 1000;
                else if (ch.equals("万")) current = (current == 0 ? 1 : current) * 10000;
                total += current;
                current = 0;
            } else {
                // non-digit, non-multiplier character → not a pure Chinese number
                return -1;
            }
        }
        total += current;
        return total > 0 ? total : -1;
    }

    /** 解析英文时间字符串，返回秒数或-1(无法解析) */
    private int parseEnglishTime(String s) {
        // 英文数字映射（1-90, 100, 1000）
        java.util.Map<String, Integer> en = new java.util.LinkedHashMap<>();
        en.put("zero", 0); en.put("one", 1); en.put("two", 2); en.put("three", 3); en.put("four", 4);
        en.put("five", 5); en.put("six", 6); en.put("seven", 7); en.put("eight", 8); en.put("nine", 9);
        en.put("ten", 10); en.put("eleven", 11); en.put("twelve", 12); en.put("thirteen", 13);
        en.put("fourteen", 14); en.put("fifteen", 15); en.put("sixteen", 16); en.put("seventeen", 17);
        en.put("eighteen", 18); en.put("nineteen", 19); en.put("twenty", 20);
        en.put("thirty", 30); en.put("forty", 40); en.put("fifty", 50); en.put("sixty", 60);
        en.put("seventy", 70); en.put("eighty", 80); en.put("ninety", 90);
        en.put("hundred", 100); en.put("thousand", 1000);

        // 单位倍率
        java.util.Map<String, Integer> units = new java.util.LinkedHashMap<>();
        units.put("second", 1); units.put("seconds", 1); units.put("sec", 1); units.put("secs", 1);
        units.put("second", 1); units.put("minute", 60); units.put("minutes", 60); units.put("min", 60); units.put("mins", 60);
        units.put("hour", 3600); units.put("hours", 3600); units.put("hr", 3600); units.put("hrs", 3600);
        // 单字母缩写
        units.put("s", 1); units.put("m", 60); units.put("h", 3600);

        // 按空格和逗号分割
        String[] words = s.split("[\\s,]+");
        int totalSeconds = 0;
        int currentNum = 0;
        boolean hasUnit = false;

        for (String word : words) {
            if (word.isEmpty()) continue;

            // 1. 检查是否是单位（可能紧跟数字，如"2min"→拆分为"2"和"min"，这里处理不含数字的情况）
            // 由于已经按空格分割了，单位应该是独立的word
            Integer unitMul = units.get(word);
            if (unitMul != null) {
                if (currentNum == 0) currentNum = 1;
                totalSeconds += currentNum * unitMul;
                currentNum = 0;
                hasUnit = true;
                continue;
            }

            // 2. 检查是否是阿拉伯数字
            try {
                // 可能是带单位的合并词如"2min"、"5h"
                java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("(\\d+)([a-z]+)").matcher(word);
                if (matcher.matches()) {
                    currentNum = Integer.parseInt(matcher.group(1));
                    String unitStr = matcher.group(2);
                    Integer uMul = units.get(unitStr);
                    if (uMul != null) {
                        totalSeconds += currentNum * uMul;
                        currentNum = 0;
                        hasUnit = true;
                        continue;
                    }
                }
                currentNum = Integer.parseInt(word);
                continue;
            } catch (Exception ignored) {}

            // 3. 检查是否是英文数字单词
            Integer numVal = en.get(word);
            if (numVal != null) {
                if (numVal >= 100) {
                    if (currentNum == 0) currentNum = 1;
                    currentNum *= numVal;
                } else {
                    currentNum += numVal;
                }
                continue;
            }

            // 4. 检查连字符数字（twenty-one, thirty-five）
            if (word.contains("-")) {
                String[] parts = word.split("-");
                int compound = 0;
                for (String p : parts) {
                    Integer pv = en.get(p);
                    if (pv != null) compound += pv;
                }
                if (compound > 0) {
                    currentNum += compound;
                }
            }
        }

        return hasUnit ? totalSeconds : -1;
    }
}

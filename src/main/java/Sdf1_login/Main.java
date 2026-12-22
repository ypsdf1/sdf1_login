package Sdf1_login;

import org.bukkit.*;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.TextDecoration;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.exceptions.BuiltInExceptionProvider;
import com.mojang.brigadier.exceptions.CommandExceptionType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import io.papermc.paper.command.brigadier.CommandSourceStack;

public class Main extends JavaPlugin
        implements CommandExecutor, Listener,
        TabCompleter {

    private DatabaseManager db;
    private MenuIconManager menuIconMgr;
    private ConfigManager config;
    private EmailManager email;
    private LoginManager loginMgr;
    private AFKManager afk;
    private GiftManager gift;
    private CheckInManager checkIn;
    private InviteManager invite;
    private PointsManager points;
    private CreditManager creditManager;
    private AIChatManager aiChatManager;
    public GUIManager gui;
    public AssistFeatures assistFeatures;
    /** 万用皮肤补丁：上线并发查询多个皮肤源 + 内存缓存 */
    public SkinPatchManager skinPatch;
    private ChatInputManager chatInput;
    private VerificationManager verification;
    private RiskControlManager riskControl;
    private IPGroupManager ipGroup;
    private AccountRequestManager accountRequest;
    private TicketManager ticket;
    private ChatFilterManager chatFilter;
    private GarbageManager garbage;
    public RadioManager radio;
    // 在 lastActivity 字段后面添加：
    // [ADDED] 任务追踪系统
    private QuestTracker questTracker;
    // [FIX] 垃圾箱防抖锁（记录上次操作时间戳）
    private final Map<UUID, Long> garbageBusy =
            new ConcurrentHashMap<>();
    // [ADDED] 群系检测节流
    private final Map<UUID, Long> lastBiomeCheck =
            new ConcurrentHashMap<>();
    // [ADDED] 垃圾站宝箱物品投入次数计数器（事不过三，按物品单独计数）
    private final Map<String, Integer> treasureDiscardCount =
            new ConcurrentHashMap<>();
    // 在 private WelcomeManager welcome; 字段（若不存在）添加：
    public WelcomeManager welcome;
    public WebManager webManager;
    private final Set<String> pendingAdminAuth =
            new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    /*
    资源包下载部分控制，不经过RadioDownloadListener的熔断控制
     */
    private RadioDownloadListener radioDL;
    private final Set<String> chatInputActive =
            ConcurrentHashMap.newKeySet();
    // 补签确认：玩家名 → "日期:总积分"
    public final Map<String, String>
            pendingBackCheck =
            new HashMap<>();
    public MenuManager menu;

    // ★ 自身发起的封禁标记（防止PlayerBanEvent双重广播）
    private final Set<String> selfInitiatedBans = ConcurrentHashMap.newKeySet();

    // ★ 登录态按"精确玩家名"记录（大小写敏感）：
    //   登录必须绑定到当前会话的玩家名。原先用大小写不敏感集合，
    //   会导致大小写变体的两个会话共享登录态——一人登录另一人免登录，
    //   且一方下线会把另一方"突然冻结"（现象B根因之一）。
    private final Set<String> loggedIn = new HashSet<>();
    // ★ 已通过Microsoft OAuth验证的正版玩家（服务器重启前有效）
    // 格式: playerName -> [mcUuid, mcUsername, verifiedAt]
    private final ConcurrentHashMap<String, String[]> verifiedPremiumPlayers = new ConcurrentHashMap<>();
    // ★ 强制改密标记：同样按精确玩家名记录，避免跨大小写会话串扰
    private final Set<String> needsPasswordChange = new HashSet<>();
    // ★ 密码泄露标记：密码曾在公屏泄露，强制改密（登录后冻结只允许 /pw，跳过旧密码验证）
    private final Set<String> leakedPasswordUsers = new HashSet<>();
    // ★ 125 续15 修复 Bug2（拒签删号后重进仍"自动登录"）：拒签执行 del 删号后，
    //   玩家名记入此集合（精确名 + 过期时间），所有自动登录入口（检查点0/1/2）先查此集合——
    //   命中则拦截，强制走 /reg 重新注册 + /login 登录，绝不允许"自动登录"放行已删号玩家。
    //   值 = 标记时间戳(ms)；30 分钟过期自动失效（避免永久误拦合法重新注册后）。
    private final ConcurrentHashMap<String, Long> deletedByDeny = new ConcurrentHashMap<>();
    /** ★ 12-01（四步验证重写）：一键还原背包四步身份验证状态机（玩家名 -> 状态机记录）。
     *  步骤：1 玩家名（迁移目标旧账号，需已存在）→ 2 旧账号密码 → 3 旧账号 2FA（绑定则强制，未绑 skip）→ 4 OAuth。
     *  四步全过才真正调用 restoreInventory；任一步失败即取消并复位。
     *  每步 15 秒超时未通过则自动清除拦截状态（超时定时器在 /mslogin restore 里挂）。 */
    private static final class RestoreState {
        /** 当前步骤：1=输玩家名 2=输密码 3=输2FA码/skip 4=输OAuth选择(github/gitee/ms) */
        int step = 1;
        /** 第 1 步锁定下来的迁移目标玩家名（旧账号），后续第 2/3 步都针对该账号校验 */
        String target = null;
        /** 进入当前步骤的时间戳(ms)，用于 15 秒超时判定 */
        long stepStart = 0L;
        /** 进入第 4 步后锁定的 OAuth 方式（github/gitee/ms），防止玩家中途换方式导致会话错乱 */
        String provider = null;
        /** ★ 12-01 安全：第 2/3 步累计错误次数（密码+2FA），≥5 次冻结 10 分钟 */
        int failCount = 0;
    }
    /** ★ 12-01 安全：还原验证失败冻结（玩家名 -> 冻结截止时间戳 ms），冻结期间拒绝发起 restore */
    private final ConcurrentHashMap<String, Long> restoreFrozenUntil = new ConcurrentHashMap<>();
    /** ★ 12-01 安全：还原验证失败冻结时长（10 分钟） */
    private static final long RESTORE_FREEZE_MS = 10 * 60 * 1000L;
    /** ★ 12-01 安全：还原验证失败上限（5 次） */
    private static final int RESTORE_MAX_FAIL = 5;
    private final ConcurrentHashMap<String, RestoreState> pendingRestore = new ConcurrentHashMap<>();
    /** 四步验证每步的超时（ms），超时未通过自动取消拦截 */
    private static final long RESTORE_STEP_TIMEOUT_MS = 15_000L;
    /** ★ 12-01 四步验证：第 4 步 OAuth 发起后，把"待还原"状态移交到此 map，
     *  等 OAuth 成功回调（WebManager poller）时调 finishRestoreOAuth 收口真正还原。
     *  key=当前玩家名，value=已完成的 RestoreState（含 target 与 provider）。 */
    private final ConcurrentHashMap<String, RestoreState> restoreAwaitOAuth = new ConcurrentHashMap<>();
    private static final long DELETED_BY_DENY_TTL_MS = 30 * 60 * 1000L;
    // ★ 冻结态"请先登录"提示节流（玩家UUID -> 上次提示时间）
    private final ConcurrentHashMap<UUID, Long> lastFrozenHint = new ConcurrentHashMap<>();
    private final Map<UUID, Long> joinTime =
            new ConcurrentHashMap<>();
    private final Map<UUID, Location> joinLoc =
            new HashMap<>();
    private final Map<String, Long> ipAutoLogin =
            new HashMap<>();
    private static final long IP_SKIP_MS = 300000L;
    // ★ 第56批：/webbind 批准密码验证失败计数（玩家名 -> 失败次数）
    // ★ 第57批续5: /webbind approve 改聊天框输入密码（玩家名 -> 请求ID）
    private final ConcurrentHashMap<String, String> pendingWebbindApprove = new ConcurrentHashMap<>();
    private SalesStatsManager salesStats;

    private final Map<UUID, Long> lastActivity =
            new ConcurrentHashMap<>();
    private CommissionManager commission;
    // 余额操作待处理
    private String balanceTarget = null;
    private boolean balanceGiveMode = false;
    private BondManager bondManager;
    private TreasureBridge treasureBridge;
    private CDKManager cdkManager;
    private UserGroupManager userGroupManager;
    private CypayCommand cypayCommand;
    private UpdateChecker updateChecker;

    public BondManager getBonds() {
        return bondManager;
    }

    public CDKManager getCDK() {
        return cdkManager;
    }

    public UserGroupManager getUserGroup() {
        return userGroupManager;
    }

    public CypayCommand getCypay() {
        return cypayCommand;
    }

    // 在 Main.java 字段声明区域（bondManager 附近）添加：
// 在 bondManager 字段附近添加：
    private BondPrinter bondPrinter;
    private SnManager snManager;
    /** 2FA(TOTP) 绑定管理（全部逻辑Java本地，PHP只展示二维码） */
    private TwoFactorManager twofa;
    /** Linux风格Shell（ls/rm/cat/sha256等，锁定/plugins内，面板服无shell时的临时替代） */
    private LinuxShell linuxShell;
    /** 配置文件自修复（JSON/MD 指纹监听，规则移植自 IDE 插件） */
    private ConfigFileWatcher configWatcher;
    private OrderManager orderManager;
    // ★ 第66批：物品堆叠数量修改管理器
    private StackConfigManager stackConfigMgr;
    // ★ 第66批：玩家消息记录管理器
    private PlayerMessageManager playerMsgMgr;

    public OrderManager getOrderManager() {
        return orderManager;
    }

    public AreaProtection areaProtection;
    public AreaGUIManager areaGUIManager;
    public AreaCLIManager areaCLIManager;
    /** ★ 药水类+装备类成就防作弊（2026-10-04 起；11-15 第123批扩到装备成就）：
     *  插件给的效果/装备一律打标记，靠插件拿到的原版成就立即撤销（药水两条 + 铁/钻/合金套三条） */
    public AchievementEffectGuard achievementEffectGuard;
    public LandRecordManager landRecordManager;
    public InventoryAutoBackup inventoryAutoBackup;
    /** 26批：箱子搬运（精准采集斧拆箱→2秒窗口打包→放置回填） */
    public ChestCarryManager chestCarryManager;
    /** 26批：/json JSON消息构造器（tellraw/大标题/小标题 + 颜色 + 报错接管） */
    public JsonMessageGui jsonGui;
    /** ★ 第30批：群控黑名单（软折磨） */
    public BlacklistManager blacklist;
    private TeleportManager teleportMgr;
    /** ★ 第93批：地狱门传送接管（记录门A/门B，从记录门出境时取消原版128搜索、指定坐标交原版传送） */
    private NetherPortalManager netherPortalMgr;
    private HomeManager homeMgr;
    private DeathReport deathReport;
    private QuickBack quickBack;
    /** OP白名单（opwl 命令 + 15秒文件热重载 + 整点定点扫描，仅控制台可用） */
    private OpWhiteListManager opWhiteListMgr;


    // 钱包流水查看目标（玩家名 → 查看目标）
    private final Map<String, String> walletViewTarget =
            new ConcurrentHashMap<>();

    // 流水格式化
    private static final java.text.SimpleDateFormat
            TX_SDF = new java.text.SimpleDateFormat(
            "yyyy-MM-dd HH:mm:ss");

    private ShopManager shopManager; //商店
    private CustomScreenManager customScreenManager; //用户协议 & 公告送达（第125批）
    private RulesCLIManager rulesCLIManager; //用户协议查看 /rules（125续15g CLI+GUI 双通道）
    private DenyListManager denyListManager; //用户协议拒签集合（125续15l-2）
    private WildcardBanManager wildcardBanManager; //通配封禁监听（125续15l-3）

    /** 125 续15l-7d：供 RulesCLIManager 复用 CustomScreenManager 的贪心 380 成书分页。 */
    public CustomScreenManager getCustomScreenManager() { return customScreenManager; }
    // ★ 交易记录独立库（2026-10-11 任务5：正常商店订单/二手订单/玩家出售偏好）
    private TradeLogManager tradeLog;


    public CommissionManager getCommission() {
        return commission;
    }

    //pvp
    private PVPManager pvpManager;

    /**
     * ★ 第35批：公告计分板（侧边栏），数据源 公告/公告.md。
     */
    private AnnouncementBoard announcementBoard;
    //pvp竞技场（独立世界模式）
    private PVPArenaManager pvPArenaManager;
    //pvp练习测试场（独立世界 pvp_test）
    private PVPTestManager pvpTestManager;
    // ★ PVP自定义模式（pvp.md 第一关：/pvp join custom CLI 菜单）
    private PVPCustomModeManager customModeManager;




    private static class PwdRollback {
        final String hash;
        final String salt;
        final long time;

        PwdRollback(String h, String s, long t) {
            hash = h;
            salt = s;
            time = t;
        }
    }

    // 待删除的玩家名（仅保留最后一个）
    private String pendingDeleteName = null;
    private BukkitTask pendingDeleteTask = null;

    // ★ 2026-12-02：/getop help 求助推送冷却（玩家名 → 上次发送时间戳，60 秒内不可重复）
    private final java.util.Map<String, Long> getopHelpCooldown = new java.util.HashMap<>();

    // ★ 定时任务引用（onDisable 时需取消）
    private int chatFilterIdleTaskId = -1;
    private int chatFilterCleanupTaskId = -1;
    private BukkitTask glowCheckTask = null;
    private BukkitTask peaceModeTask = null;

    private final Map<String, PwdRollback>
            pwdRollback =
            new ConcurrentHashMap<>();
    private final Map<String, String> menuChatField =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Integer> menuChatIdx =
            new java.util.concurrent.ConcurrentHashMap<>();


    public void recordPasswordChange(String name,
                                     String oldHash, String oldSalt) {
        pwdRollback.put(name,
                new PwdRollback(oldHash, oldSalt,
                        System.currentTimeMillis()));
    }

    // ===== Getters =====
    public DatabaseManager getDb() {
        return db;
    }


    public ConfigManager getConfig2() {
        return config;
    }

    public EmailManager getEmail() {
        return email;
    }

    // getEconomy() 已移除 — Sdf1_login 放弃对 Vault Economy 的支持，使用 BondManager 替代

    public LoginManager getLoginMgr() {
        return loginMgr;
    }

    public AFKManager getAfk() {
        return afk;
    }

    public GiftManager getGift() {
        return gift;
    }

    public CheckInManager getCheckIn() {
        return checkIn;
    }

    public InviteManager getInvite() {
        return invite;
    }

    public PointsManager getPoints() {
        return points;
    }

    public CreditManager getCreditManager() {
        return creditManager;
    }

    public GUIManager getGui() {
        return gui;
    }

    public AssistFeatures getAssistFeatures() {
        return assistFeatures;
    }

    public ChatInputManager getChatInput() {
        return chatInput;
    }

    public VerificationManager getVerification() {
        return verification;
    }

    public TeleportManager getTeleport() {
        return teleportMgr;
    }

    public RiskControlManager getRiskControl() {
        return riskControl;
    }

    public IPGroupManager getIPGroup() {
        return ipGroup;
    }

    public AccountRequestManager getAccountRequest() {
        return accountRequest;
    }

    public TicketManager getTicket() {
        return ticket;
    }

    public QuestTracker getQuestTracker() {
        return questTracker;
    }

    public ChatFilterManager getChatFilter() {
        return chatFilter;
    }

    public GarbageManager getGarbage() {
        return garbage;
    }

    /** ★ 第30批：黑名单管理器 */
    public BlacklistManager getBlacklist() {
        return blacklist;
    }

    /** 可点击交互菜单项（对齐领地 AreaCLIManager.clickableAction 范式）：emoji+[标签]，hover 点击执行，click runCommand */
    static net.kyori.adventure.text.Component loginClickableAction(String emoji, String label, String command) {
        return net.kyori.adventure.text.Component.empty()
                .append(net.kyori.adventure.text.Component.text("§a" + emoji + " [§f" + label + "§a]")
                        .hoverEvent(net.kyori.adventure.text.event.HoverEvent.showText(
                                net.kyori.adventure.text.Component.text("§e点击执行")))
                        .clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand(command)));
    }

    /** 置灰不可点菜单项（未绑定第三方凭证时禁用登录入口）：emoji+[标签]，hover 提示原因，无点击事件 */
    static net.kyori.adventure.text.Component loginDisabledAction(String emoji, String label, String reason) {
        return net.kyori.adventure.text.Component.empty()
                .append(net.kyori.adventure.text.Component.text("§8" + emoji + " [§c" + label + "§8]")
                        .hoverEvent(net.kyori.adventure.text.event.HoverEvent.showText(
                                net.kyori.adventure.text.Component.text("§c" + reason))));
    }

    /** 拉起聊天框预填命令的菜单项：点击后客户端聊天框自动打开并预填 suggestText（如 "/login "），
     *  玩家只需补全密码即可发送。hover 提示 reason。 */
    static net.kyori.adventure.text.Component loginSuggestAction(String emoji, String label, String suggestText, String reason) {
        return net.kyori.adventure.text.Component.empty()
                .append(net.kyori.adventure.text.Component.text("§a" + emoji + " [§f" + label + "§a]")
                        .hoverEvent(net.kyori.adventure.text.event.HoverEvent.showText(
                                net.kyori.adventure.text.Component.text("§e" + reason)))
                        .clickEvent(net.kyori.adventure.text.event.ClickEvent.suggestCommand(suggestText)));
    }

    // ==================== 12-04 OAuth 占位（discord / xiaomi / gitlab） ====================
    // 管理面板可见三个新平台入口，点击提示「[名字]账号授权开发中」（固定前半句）
    // + 幽默轮换后半句。PHP 后端 OAuth 流程落地后替换为真实链路（WebManager.startXxxAuth）。
    private static final String[] OAUTH_DEV_TIPS = {
            "§7  请耐心等候~",
            "§7  一起期待吧",
            "§7  工程师正在赶工，稍安勿躁",
            "§7  进度条已画好，正在填充…",
            "§7  咖啡已续杯，这事就快成了",
            "§7  已经在路上了，再等等嘛",
            "§7  摸鱼中，但真的在做",
            "§7  再等等，给你留了个位置",
            "§7  快了快了，就差临门一脚",
            "§7  已在工位，键盘都敲热了",
            "§7  排期中，前排已为你预留",
            "§7  别催啦，再催要糊了（但确实在做）",
    };

    /** 占位提示的幽默后半句：每次点击随机轮换，不顶死同一句 */
    private static String oauthDevTip() {
        return OAUTH_DEV_TIPS[new java.util.Random().nextInt(OAUTH_DEV_TIPS.length)];
    }

    /** ★ 第30批：判断玩家是否被拉黑（未初始化时返回 false） */
    public boolean isBlacklisted(Player p) {
        if (blacklist == null || p == null) return false;
        return blacklist.isBlacklisted(p.getName());
    }

    public Set<String> getLoggedIn() {
        return loggedIn;
    }

    public Set<String> getNeedsPasswordChange() {
        return needsPasswordChange;
    }

    public Set<String> getLeakedPasswordUsers() {
        return leakedPasswordUsers;
    }


    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent e) {
        // ★ 抑制非法域名/Kick玩家的退出消息
        if (illegalNameKickedPlayers.contains(e.getPlayer().getName())) {
            e.setQuitMessage(null);
            illegalNameKickedPlayers.remove(e.getPlayer().getName());
            return;
        }

        if (areaProtection != null) {
            Player p = e.getPlayer();
            areaProtection.onPlayerOffline(
                    p.getUniqueId(), p.getName(), "");
            if (areaProtection != null) {
                areaProtection.onPlayerQuit(p.getName());
            }
        }

        // ★ 第109批：清理该玩家的快问快答作弊意图记录（防内存随在线玩家数增长）
        if (aiChatManager != null) {
            aiChatManager.clearQuizCheatIntent(e.getPlayer().getName());
        }

        // ★ 第58批-问题4：玩家下线时触发一次在线玩家同步
        //   Bukkit.getOnlinePlayers() 已不含下线玩家 → 对账检出差异 → 推送更新名单
        //   → PHP 端移除下线玩家。定时心跳保持不动。
        if (webManager != null) {
            final String quitName = e.getPlayer().getName();
            Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                try {
                    getLogger().info("[Web通信] 玩家下线触发在线玩家同步: " + quitName);
                    webManager.syncOnlinePlayers();
                } catch (Exception ex) {
                    getLogger().warning("[Web通信] 下线同步syncOnlinePlayers异常: " + ex.getMessage());
                }
            });
        }
    }


    // public RadioManager radio;
    @Override
    public void onEnable() {
        getDataFolder().mkdirs();
        // ★ 自动释放 illegal_domains.txt 配置文件（jar打包的复制到插件数据目录，仅文件不存在时）
        File illegalDomainsFile = new File(getDataFolder(), "illegal_domains.txt");
        if (!illegalDomainsFile.exists()) {
            saveResource("illegal_domains.txt", false);
            getLogger().info("[配置] 已自动释放 illegal_domains.txt 到插件目录");
        }
        // ★ 26批：自动释放 json解码配置/解码配置.md（调色板自定义色，仅不存在时）
        try {
            File jsonCfg = new File(getDataFolder(), "json解码配置/解码配置.md");
            if (!jsonCfg.exists()) {
                saveResource("json解码配置/解码配置.md", false);
                getLogger().info("[配置] 已自动释放 json解码配置/解码配置.md");
            }
        } catch (Throwable t) {
            getLogger().warning("[配置] 解码配置.md 释放失败: " + t.getMessage());
        }
        // ★ 30批：自动释放 chest/cfg.json（箱子搬运运维开关，仅不存在时；存在=运维改过不覆盖）
        try {
            File chestCfg = new File(getDataFolder(), "chest/cfg.json");
            if (!chestCfg.exists()) {
                saveResource("chest/cfg.json", false);
                getLogger().info("[配置] 已自动释放 chest/cfg.json");
            }
        } catch (Throwable t) {
            getLogger().warning("[配置] chest/cfg.json 释放失败: " + t.getMessage());
        }
        // ★ 任务94：根目录5类文件归位（必须在任何 Manager 打开文件/DB 之前）
        migrateRootDataFiles();
        // 启动时清理.sdf1临时文件
        cleanupSdf1Files();
        salesStats = new SalesStatsManager(this);

        // ===== 1. 基础配置 =====
        config = new ConfigManager(getDataFolder());
        // ★ 35批：通用模板同步——启动即扫描 jar 全部 resources 模板：数据目录缺文件=安全释放，
        //   缺模板里的配置值=先备份 .bak 再只插缺失项（说明文档与用户改过的值原样保留）。
        //   必须在任何 Manager 读配置之前（illegal_domains.txt / chest/cfg.json /
        //   OP白名单/opwl.json / 各 md 配置都由它先对齐）。
        config.syncAllResourceTemplates();
        // ★ 配置文件自修复：监听所有 JSON/MD 配置指纹，变化即校验修复（规则移植自 IDE 插件）
        configWatcher = new ConfigFileWatcher(this);
        configWatcher.start();
        config.loadMessages();
        config.loadSmtp();
        config.loadSettings();
        configMgr = new ConfigManager(getDataFolder());
        configMgr.loadSettings();
        configMgr.loadMessages();
        orderManager = new OrderManager(this);
        // ===== 2. 数据库 =====
        db = new DatabaseManager(getDataFolder());
        db.init();
        menuIconMgr = new MenuIconManager(this);


        // ===== 3. 菜单 =====
        menu = new MenuManager(this);
        menu.loadMenu();

        // ===== 4. GUI（依赖 menu） =====
        gui = new GUIManager(this);
        tradeLog = new TradeLogManager(this);
        shopManager = new ShopManager(this);
        Bukkit.getPluginManager().registerEvents(shopManager, this);
        // 第125批：用户协议 & 公告送达
        customScreenManager = new CustomScreenManager(this);
        // 125 续15g：/rules 双通道（CLI + GUI，书与笔展示已签协议原文）
        rulesCLIManager = new RulesCLIManager(this);
        // 125 续15l-2：用户协议拒签集合（deny.json + ban/通配封禁.json 懒重载）
        denyListManager = new DenyListManager(this);
        // 125 续15l-3：通配封禁监听（ban steve_* 等记录到 ban/通配封禁.json）
        // ★ 15l-7m：WildcardBanManager 内含 @EventHandler（监听原版 /pardon 顺手清通配封禁），
        //   构造后必须 registerEvents 才生效。
        wildcardBanManager = new WildcardBanManager(this);
        getServer().getPluginManager().registerEvents(wildcardBanManager, this);
        // shopManager.loadCategories();  // 构造器内已调用，此处重复

        getServer().getPluginManager()
                .registerEvents(gui, this);

        // ===== 辅助功能（灵魂出窍和自由放置板块）：鞘翅自动切换 + 工具自动切换 + 药水续费 =====
        assistFeatures = new AssistFeatures(this);
        getServer().getPluginManager().registerEvents(assistFeatures, this);
        assistFeatures.startPotionScanner();
        assistFeatures.startPlantScanner();
        assistFeatures.startWeaponScanner();

        // ===== 万用皮肤补丁：上线并发查询多个皮肤源，谁先返回用谁的；内存缓存，下次进服优先命中 =====
        skinPatch = new SkinPatchManager(this);
        getServer().getPluginManager().registerEvents(skinPatch, this);
        if (getCommand("skin") != null) getCommand("skin").setExecutor(skinPatch);
        if (getCommand("皮肤") != null) getCommand("皮肤").setExecutor(skinPatch);

        // ===== 5. 其他管理器 =====
        email = new EmailManager(config);
        loginMgr = new LoginManager(this);
        afk = new AFKManager(config, this);
        gift = new GiftManager(this);
        gift.loadStages();
        checkIn = new CheckInManager(this);
        invite = new InviteManager(this);
        points = new PointsManager(this);
        creditManager = new CreditManager(this);
        aiChatManager = new AIChatManager(this);
        aiChatManager.onEnable();
        chatInput = new ChatInputManager();
        verification = new VerificationManager(this);
        riskControl = new RiskControlManager(this);
        ipGroup = new IPGroupManager(this,
                config.maxAccountsPerIP);
        accountRequest =
                new AccountRequestManager(this);
        accountRequest.setMode(config.approvalMode);
        accountRequest.setAutoDelayMinutes(
                config.autoApproveDelayMinutes);
        ticket = new TicketManager(this);
        commission = new CommissionManager(this);
        questTracker = new QuestTracker(this);
        treasureBridge = new TreasureBridge();
        treasureBridge.hook();
        chatFilter = new ChatFilterManager(this);
        chatFilter.loadConfig();
        chatFilter.loadIllegalDomains(); // 加载非法域名后缀
        // ★ 98批：加载机翻屏蔽关键词（mod 客户端/模组相关，命中不发机翻，省 API）
        MaterialTranslator.loadModKeywords(getDataFolder());
        // ★ 125 续15l-14：加载 uapis.cn 翻译源 key（机器翻译/key.txt，未填走免费配额）
        MaterialTranslator.loadUapisKey(getDataFolder());
        // ★ IP归属地查询：syncAllResourceTemplates 已释放+智能合并 ipcfg.json，此处只加载配置 + uapipro key
        //   （移除 saveResource：它可能在 smart processor 之后覆盖文件，导致重启损毁）
        IpApiManager.loadConfig(getDataFolder());
        IpApiManager.loadUapiproKey(getDataFolder());
        // ★ 第123批再续10：注入插件实例（解码可疑时落盘 _translate_debug/ 用）
        MaterialTranslator.setPlugin(this);
        chatFilter.loadMutes(); // 启动加载持久化禁言（muted_until 字段）
        welcome = new WelcomeManager(this);
        twofa = new TwoFactorManager(this);
        linuxShell = new LinuxShell(this);
        // ★ rm -i/-y 挂起等候确认：监听下一段控制台/玩家输入（3 秒超时）
        Bukkit.getPluginManager().registerEvents(linuxShell, this);

        // ===== 5.5 Web通信管理器 =====
        webManager = new WebManager(this);
        webManager.start();

        // ===== 6. 垃圾箱 =====
        garbage = new GarbageManager(this);
        garbage.init();

        garbage.loadConfig();
        garbage.startAutoCleanup();
        // ★ 第30批：垃圾站事件（顶部血条 / 双击Q抢救拦截）
        getServer().getPluginManager()
                .registerEvents(garbage, this);

        // ===== 6.5 公告计分板（第35批）=====
        announcementBoard = new AnnouncementBoard(this);
        announcementBoard.init();
        // 监听切世界（部分插件/世界会重置玩家计分板 -> 需重刷公告板）
        getServer().getPluginManager()
                .registerEvents(announcementBoard, this);

        // ===== 7. Radio =====
        radio = new RadioManager(this);
        radio.init();
        radioDL = new RadioDownloadListener(this);
        getServer().getPluginManager()
                .registerEvents(radioDL, this);

        // ===== 铁块电梯 =====
        getServer().getPluginManager()
                .registerEvents(new IronBlockElevator(), this);

        // ===== 8. 经济 =====
        // 经济系统已移除，Sdf1_login 不再依赖 Vault
        // 所有经济相关功能使用 BondManager（债券系统）替代

        // ===== 9. 注册命令 =====
        
        // 启动广告机/挂机检测定时器 + 验证码过期清理
        if (chatFilter != null) {
            // 每60秒检查一次广告机和挂机
            chatFilterIdleTaskId = Bukkit.getScheduler().scheduleSyncRepeatingTask(this, () -> {
                chatFilter.checkIdlePlayers();
            }, 6000L, 6000L);
            // 每5秒清理一次过期的验证码
            chatFilterCleanupTaskId = Bukkit.getScheduler().scheduleSyncRepeatingTask(this, () -> {
                chatFilter.cleanupExpiredVerifications();
            }, 5000L, 5000L);
        }

        // 每30秒清理一次过期的风控封禁记录
        getServer().getScheduler().runTaskTimer(this, () -> {
            if (riskControl != null) riskControl.cleanup();
        }, 600L, 600L);
        
        if (getCommand("sdf1_login") != null) {
            getCommand("sdf1_login")
                    .setExecutor(this);
            getCommand("sdf1_login")
                    .setTabCompleter(this);
        }
        // ★ bash 指令（ls/rm/cat 等）：显式绑定 executor——Paper 26.x 不自动绑 onCommand，
        //   缺绑定则玩家命令被静默丢弃（控制台路径不同故"看似可用"）
        for (String bashCmd : LinuxShell.SHELL_COMMANDS) {
            if (getCommand(bashCmd) != null) {
                getCommand(bashCmd).setExecutor(this);
            }
        }
        if (getCommand("reg") != null)
            getCommand("reg").setExecutor(this);
        if (getCommand("login") != null)
            getCommand("login").setExecutor(this);
        if (getCommand("l") != null)
            getCommand("l").setExecutor(this);
        if (getCommand("mslogin") != null)
            getCommand("mslogin").setExecutor(this);
        if (getCommand("正版") != null)
            getCommand("正版").setExecutor(this);
        if (getCommand("签到") != null)
            getCommand("签到")
                    .setExecutor(this);
        if (getCommand("recycle") != null)
            getCommand("recycle")
                    .setExecutor(this);
        if (getCommand("垃圾清理") != null)
            getCommand("垃圾清理")
                    .setExecutor(this);
      /*  if (getCommand("oa") != null)
            getCommand("oa").setExecutor(this);*/
        if (getCommand("menu") != null)
            getCommand("menu").setExecutor(this);
        if (getCommand("printer") != null) {
            getCommand("printer").setExecutor(this);
            getCommand("shop").setExecutor(this);
            getCommand("商店").setExecutor(this);
            //       getCommand("testorder").setExecutor(this);
            if (getCommand("printer") != null) {
                getCommand("printer").setExecutor(this);
                getCommand("shop").setExecutor(this);
                getCommand("商店").setExecutor(this);
            }
// protect 命令独立注册
            if (getCommand("protect") != null) {
                getCommand("protect").setExecutor(this);
                getCommand("protect").setTabCompleter(this);
            }
            // ★ Issue 10: /传送 命令注册
            if (getCommand("传送") != null) {
                getCommand("传送").setExecutor(this);
            }
        }

        // ===== 10. 注册事件 =====
        getServer().getPluginManager()
                .registerEvents(this, this);

        // ===== 11. 定时任务 =====
        // ★ 第十五批：主线程卡顿看门狗（生产 14:52:08~14:52:29 主线程静默 21 秒、
        //   全程无 ERROR 只有 SSL 断路器 WARN —— 日志抓不到卡点栈，靠它下次复现
        //   直接把主线程栈打进日志定位）
        new MainThreadWatchdog(this).start();
        // ★ 第十六批：游戏内轮询封禁播报（耻辱台）
        //   配置 ban/规则配置.md 或 ban/*.json，丢失自愈补发、解码失败备份重置
        new BanBroadcastManager(this).start();
        afk.startCheck();
        startLoginReminder();
        startTimeoutCheck();
        startPasswordReminder();
        startTicketAutoProcess();
        radio.startMainRadio();
        new BukkitRunnable() {
            public void run() {
                final QuestTracker qt = questTracker;
                if (qt == null) return;
                // ★ QuestStorage.getCondition 是同步 SELECT（SQLITE_BUSY 时
                //   会在调用线程 sleep 重试）-> 主线程只攒名单，DB 全部下沉异步
                final List<String> names = new ArrayList<>();
                for (Player p :
                        Bukkit.getOnlinePlayers()) {
                    if (!isFrozen(p))
                        names.add(p.getName());
                }
                if (names.isEmpty()) return;
                Bukkit.getScheduler()
                        .runTaskAsynchronously(Main.this, () -> {
                            for (String n : names)
                                qt.onPlayTime(n, 30000L);
                        });
            }
        }.runTaskTimer(this, 600L, 600L);
// [新增] Printer 文件清理（每小时检测一次）
        new BukkitRunnable() {
            public void run() {
                if (bondPrinter != null)
                    bondPrinter.cleanupOldFiles();
            }
            // ★ 纯文件 listFiles/delete -> 异步，不占主线程
        }.runTaskTimerAsynchronously(this, 1200L, 72000L);

        // 12 ===PVP===
        pvpManager = new PVPManager(this);
        getServer().getPluginManager()
                .registerEvents(pvpManager, this);
// PVP区域检测定时器
        getServer().getScheduler()
                .runTaskTimer(this,
                        () -> pvpManager.tickRegions(),
                        20L, 20L);
        // ★ 第104批：setupPVPTab() 已删除（单独注册的 setTabCompleter 优先级高于全局
        //   onTabComplete，会把 /pvp 新板块补全全部覆盖）。/pvp 补全只维护全局 onTabComplete 一处。

        // 12.1 ===PVP竞技场（独立世界模式）===
        pvPArenaManager = new PVPArenaManager(this);
        getServer().getPluginManager()
                .registerEvents(pvPArenaManager, this);
        // 确保PVP世界存在
        pvPArenaManager.ensurePVPWorldExists();
        // PVP模板世界改为懒加载：首次 /pvp join 时按需创建（不再启动时同步生成，避免拖慢启动50秒）

        // 12.2 ===PVP练习测试场（独立世界 pvp_test，首次加载预生成30x30露天环境）===
        pvpTestManager = new PVPTestManager(this);
        getServer().getPluginManager()
                .registerEvents(pvpTestManager, this);
        // 确保测试场世界存在（首次生成/之后复用）
        pvpTestManager.ensurePVPTestWorldExists();

        // ★ PVP自定义模式（pvp.md 第一关）
        customModeManager = new PVPCustomModeManager(this);

        // 13 ====cypay债券====
        // 债券系统（独立DB）
        bondManager = new BondManager(this);

        // ★ 注册交易监听器：交易发生后立即同步到Web端
        if (webManager != null) {
            webManager.registerTransactionListener(bondManager);
        }

        // ★ 第十批：存量邀请数据自愈（回填 invited_at + 重算月度计数）
        invite.reconcileInviteData();

        cdkManager = new CDKManager(this);
        userGroupManager = new UserGroupManager(this);
        cypayCommand = new CypayCommand(this);
/*加载CDK文件
        cdkManager.loadCDKsFromDir();*/
        // cypay 命令
        if (getCommand("cypay") != null) {
            getCommand("cypay").setExecutor(cypayCommand);
            getCommand("cypay").setTabCompleter(cypayCommand);
        }
        bondPrinter = new BondPrinter(this);
        // ===== SN 防刷系统：建表 + 注册事件 =====
        try {
            snManager = new SnManager(this);
            snManager.init();
            getServer().getPluginManager()
                    .registerEvents(snManager, this);
        } catch (Throwable t) {
            snManager = null;
            getLogger().severe("[SN] 初始化失败: " + t.getMessage());
            t.printStackTrace();
        }
        //   cdkManager.loadCDKsFromDir();
//14 ====商店====
        // ★ 构造器内已加载完毕，此处重复
        // if (shopManager != null) {
        //     shopManager.loadCategories();
        // }

        configMgr = new ConfigManager(getDataFolder());
        configMgr.loadSettings();
        orderManager = new OrderManager(this);

// 15 ======区域保护=========
        areaProtection = new AreaProtection(this);
        getServer().getPluginManager()
                .registerEvents(areaProtection, this);
        // 区域防护GUI
        areaGUIManager = new AreaGUIManager(this, areaProtection);
        getServer().getPluginManager()
                .registerEvents(areaGUIManager, this);
        // 26批：箱子搬运（依赖 areaProtection 权限链）
        chestCarryManager = new ChestCarryManager(this);
        getServer().getPluginManager()
                .registerEvents(chestCarryManager, this);
        // 26批：/json JSON消息构造器（含解码配置.md 调色板）
        jsonGui = new JsonMessageGui(this);
        getServer().getPluginManager()
                .registerEvents(jsonGui, this);
        // 区域防护CLI
        areaCLIManager = new AreaCLIManager(this, areaProtection);

// 发光效果检测（每2秒扫描一次）
        glowCheckTask = getServer().getScheduler().runTaskTimer(this, () -> {
            if (areaProtection != null) {
                areaProtection.checkGlowingPlayers();
            }
        }, 20L, 40L);

// 和平模式独立检测
        peaceModeTask = getServer().getScheduler().runTaskTimer(this, () -> {
            if (areaProtection == null) return;
            areaProtection.scanAllLandsPeaceMode();
        }, 40L, 40L);
        areaProtection.startEnforceTask();
        if (areaProtection != null) {
            areaProtection.reload();
            areaProtection.startEnforceTask();
        }

// 15.1 ====领地记录系统（回声碎片）====
        landRecordManager = new LandRecordManager(this);
        getServer().getPluginManager()
                .registerEvents(landRecordManager, this);

// 15.1.1 ====MC官方中文翻译加载（异步下载 zh_cn.json）====
        OfficialTranslations.init(this);

// ★ 第30批：群控黑名单（依赖 bondManager + areaProtection，必须在其后初始化）
        blacklist = new BlacklistManager(this);
        blacklist.init();

        // 15.2 ====背包滚动自动备份（每小时 0/15/30/45 分准点）====
        inventoryAutoBackup = new InventoryAutoBackup(this);
        // ★ 第26批：改准点备份。原 runTaskTimer 从【启动时刻】起算 15 分钟周期，
        //   落点永远带启动偏移（如 10:07/10:22/10:37…）。改为墙钟自对齐、每轮
        //   执行完按【执行时刻】重排下一个 900000ms 边界的 runTaskLater
        //   （同 OpWhiteListManager.scheduleAligned 范式），无论 TPS 高低、服务器
        //   何时启动，都精确落在每小时第 0/15/30/45 分（period=900000ms=15 分钟）。
        final Runnable[] invBackupTick = new Runnable[1];
        invBackupTick[0] = () -> {
            try {
                if (inventoryAutoBackup != null) {
                    inventoryAutoBackup.runBackup();
                }
            } catch (Throwable t) {
                getLogger().warning("[自动备份] 定时任务异常(下轮照常): " + t.getMessage());
            } finally {
                if (isEnabled()) {
                    long now = System.currentTimeMillis();
                    long next = (now / 900000L + 1) * 900000L;
                    getServer().getScheduler().runTaskLater(this, invBackupTick[0],
                            Math.max(1L, (next - now + 49L) / 50L));
                }
            }
        };
        // 首跑：同样对齐到下一个 0/15/30/45 分墙钟边界（不再等固定 15 分钟）
        {
            long now = System.currentTimeMillis();
            long next = (now / 900000L + 1) * 900000L;
            getServer().getScheduler().runTaskLater(this, invBackupTick[0],
                    Math.max(1L, (next - now + 49L) / 50L));
        }

// 15.3 ====领地记录每日清理（保留 7 天）====
        // 每天 0 点附近跑一次：用 24h 周期，首跑延迟到下一个整点对齐不强制，
        // 这里简单采用「每小时检测一次，命中当天 0 点窗口即清理」过于繁琐，
        // 故改为每日定时：延迟 1 小时后启动，之后每 24 小时执行一次。
        long dayTicks = 24L * 60L * 60L * 20L;
        // ★ 纯 DB 清理 + 日志，主线程跑会随保留数据量增长而卡顿 -> 异步
        getServer().getScheduler().runTaskTimerAsynchronously(this,
                () -> {
                    try {
                        long cutoff = System.currentTimeMillis()
                                - (long) LandRecordManager.RETENTION_DAYS
                                * 24L * 60L * 60L * 1000L;
                        int removed = getDb().pruneLandRecordsOlderThan(
                                cutoff);
                        if (removed > 0) {
                            getLogger().info("[领地记录] 已清理 "
                                    + removed + " 条超过 "
                                    + LandRecordManager.RETENTION_DAYS
                                    + " 天的旧记录");
                        }
                    } catch (Exception e) {
                        getLogger().warning("[领地记录] 每日清理失败: "
                                + e.getMessage());
                    }
                },
                3600L,   // 首跑：启动 1 小时后
                dayTicks); // 之后每 24 小时

        // ★ 启动时异步检查更新（GitHub/Gitee双通道）
        updateChecker = new UpdateChecker(this);
        updateChecker.checkOnEnable();
        
        // ===== 传送系统 =====
        teleportMgr = new TeleportManager(this);
        getServer().getPluginManager().registerEvents(teleportMgr, this);
        teleportMgr.initDatabase();
        teleportMgr.startExpirationTimer(); // 启动请求过期定时器

        // ★ 第93批：地狱门传送接管（监听 PortalEnter/Exit，双向记录门A/门B）
        netherPortalMgr = new NetherPortalManager(this);
        getServer().getPluginManager().registerEvents(netherPortalMgr, this);

        // 注册传送命令执行器和Tab补全
        getCommand("tpa").setExecutor(this);
        getCommand("tpaccept").setExecutor(this);
        getCommand("tpdeny").setExecutor(this);
        getCommand("tpauto").setExecutor(this);
        getCommand("tpahere").setExecutor(this);
        getCommand("tpaall").setExecutor(this);
        getCommand("tpacancel").setExecutor(this);
        getCommand("tpa").setTabCompleter(this);
        getCommand("tpaccept").setTabCompleter(this);
        getCommand("tpdeny").setTabCompleter(this);
        getCommand("tpauto").setTabCompleter(this);
        getCommand("tpahere").setTabCompleter(this);
        getCommand("tpaall").setTabCompleter(this);
        getCommand("tpacancel").setTabCompleter(this);
        getCommand("getop").setExecutor(this);
        getCommand("getop").setTabCompleter(this);

        // ===== Home传送点系统 =====
        homeMgr = new HomeManager(this);
        getServer().getPluginManager().registerEvents(homeMgr, this);
        getCommand("sethome").setExecutor(this);
        getCommand("delhome").setExecutor(this);
        getCommand("home").setExecutor(this);
        getCommand("homes").setExecutor(this);
        getCommand("sethome").setTabCompleter(this);
        getCommand("delhome").setTabCompleter(this);
        getCommand("home").setTabCompleter(this);
        getCommand("homes").setTabCompleter(this);
        
        // ===== 死亡报告系统 =====
        deathReport = new DeathReport(this);
        deathReport.initTable();
        getServer().getPluginManager().registerEvents(deathReport, this);
        
        // ===== 快速返回系统 =====
        quickBack = new QuickBack(this);
        quickBack.initTable();
        getCommand("back").setExecutor(quickBack);

        // ===== 维护模式（白名单）=====
        // 配置文件 plugins/Sdf1_login/白名单.txt，登录/加入/退出时热重载
        getServer().getPluginManager().registerEvents(new MaintenanceManager(this), this);

        // ===== OP白名单（opwl，仅控制台；15秒文件热重载 + 整点(:15/:30/:45)定点扫描）=====
        opWhiteListMgr = new OpWhiteListManager(this);
        getServer().getPluginManager().registerEvents(opWhiteListMgr, this);
        // ★ 2026-10-08 最小化信息透露：opwl 不再在 plugin.yml 注册，
        //   改由 onUnknownCommand 的 dispatchConsoleOnlyCommand 接管（仅控制台），
        //   玩家侧表现为「这指令不存在」（不进 /help、不进 Tab、不进相似建议）。
        getCommand("back").setTabCompleter(quickBack);

        // ===== 成就防作弊（药水类 + 装备类，同文件 AchievementEffectGuard）=====
        // 药水类：插件给的效果必须打标记；玩家靠插件效果凑齐 nether/all_potions(17种) 或
        //   nether/all_effects(34种) 时，服务端立即撤销该成就——这两条必须手打。
        // 装备类（第123批）：PVP 世界里穿插件发放的装备（lore 带 [PVP竞技场专属] 标记）触发
        //   story/obtain_armor(铁套) / story/shiny_gear(钻套) / nether/netherite_armor(合金套)
        //   时同样撤销；其它成就（瞄准目标等）一律不碰，手穿自备套不受影响。
        achievementEffectGuard = new AchievementEffectGuard(this);
        getServer().getPluginManager().registerEvents(achievementEffectGuard, this);
        getLogger().info("[成就防作弊] 已启用：药水类 nether/all_potions、nether/all_effects；"
                + "装备类 story/obtain_armor、story/shiny_gear、nether/netherite_armor");

        // ===== 第66批：物品堆叠数量修改 + 玩家消息记录 =====
        stackConfigMgr = new StackConfigManager(this);
        getServer().getPluginManager().registerEvents(stackConfigMgr, this);
        getLogger().info("[物品堆叠] 管理器已注册（懒加载模式，玩家操作时自动检查配置变更）");

        playerMsgMgr = new PlayerMessageManager(this);
        playerMsgMgr.init();
        getLogger().info("[消息记录] 管理器已启用，玩家发言将记录到 playermsg/msg.json");

        // 注册传送命令已在 onCommand 中通过条件分支完成
        
        getLogger().info("§b[Sdf1_login]启动完毕\n§lS欢迎使用sdf1系列插件，如有问题，您可在\nGitHub和Gitee提交反馈");
        // 大字画
        getLogger().info("\n" +
                "  ____      _  __ _     _             _                          \n" +
                " / ___|  __| |/ _/ |   | | ___   __ _(_)_ __                     \n" +
                " \\___ \\ / _` | |_| |   | |/ _ \\ / _` | | '_ \\                    \n" +
                "  ___) | (_| |  _| |   | | (_) | (_| | | | | |                   \n" +
                " |____/ \\__,_|_| |_|___|_|\\___/ \\__, |_|_| |_|                   \n" +
                "  ____      _  __ |_____| _     |___/   _                        \n" +
                " / ___|  __| |/ _/ |_ __ | |_   _  __ _(_)_ __                   \n" +
                " \\___ \\ / _` | |_| | '_ \\| | | | |/ _` | | '_ \\                  \n" +
                "  ___) | (_| |  _| | |_) | | |_| | (_| | | | | |                 \n" +
                " |____/ \\__,_|_| |_| .__/|_|\\__,_|\\__, |_|_| |_|___      _  __ _ \n" +
                "  _ __   _____     |_|___ _ __  | |___/_   _  / ___|  __| |/ _/ |\n" +
                " | '_ \\ / _ \\ \\ /\\ / / _ \\ '__| | '_ \\| | | | \\___ \\ / _` | |_| |\n" +
                " | |_) | (_) \\ V  V /  __/ |    | |_) | |_| |  ___) | (_| |  _| |\n" +
                " | .__/ \\___/ \\_/\\_/ \\___|_|    |_.__/ \\__, | |____/ \\__,_|_| |_|\n" +
                " |_|                                   |___/                     "
        );
    }

    public BondPrinter getBondPrinter() {
        return bondPrinter;
    }

    public SnManager getSnManager() {
        return snManager;
    }

    /** 第66批：物品堆叠数量修改管理器（调试/指令用） */
    public StackConfigManager getStackConfigManager() {
        return stackConfigMgr;
    }

    /** 第66批：玩家消息记录管理器（调试/指令用） */
    public PlayerMessageManager getPlayerMessageManager() {
        return playerMsgMgr;
    }

    /** 交易记录库（订单/玩家出售偏好） */
    public TradeLogManager getTradeLog() {
        return tradeLog;
    }

    public ShopManager getShopManager() {
        return shopManager;
    }

    private ConfigManager configMgr;

    public ConfigManager getConfigMgr() {
        return configMgr;
    }


    @Override
    public void onDisable() {
        // 卸载时清理.sdf1临时文件
        cleanupSdf1Files();
        // ★ 2026-07-07 移除 onDisable 的 shopManager.saveAll()：不再复写 .md 商品文件
        //   （商品目录由管理员手工维护，插件仅内存管理并单向同步给 PHP）
        // 取消未执行的删除任务
        if (pendingDeleteTask != null) {
            pendingDeleteTask.cancel();
            pendingDeleteTask = null;
            getLogger().info(
                    "[Sdf1_login] 服务器关闭，"
                            + "取消待删除: "
                            + pendingDeleteName);
            pendingDeleteName = null;
        }
        // ★ 取消所有定时任务，避免 async task 未关闭警告
        if (chatFilterIdleTaskId != -1) {
            Bukkit.getScheduler().cancelTask(chatFilterIdleTaskId);
            chatFilterIdleTaskId = -1;
        }
        if (chatFilterCleanupTaskId != -1) {
            Bukkit.getScheduler().cancelTask(chatFilterCleanupTaskId);
            chatFilterCleanupTaskId = -1;
        }
        if (glowCheckTask != null) {
            glowCheckTask.cancel();
            glowCheckTask = null;
        }
        if (peaceModeTask != null) {
            peaceModeTask.cancel();
            peaceModeTask = null;
        }
        if (garbage != null) garbage.close();
        if (assistFeatures != null) assistFeatures.close();
        if (skinPatch != null) skinPatch.close();
        if (aiChatManager != null) aiChatManager.onDisable();
        if (chatTransPool != null) {
            chatTransPool.shutdownNow();
        }
        if (questTracker != null)
            questTracker.shutdown();
        if (homeMgr != null)
            homeMgr.shutdown();
        if (deathReport != null)
            deathReport = null;
        if (quickBack != null) {
            quickBack.shutdown();
            quickBack = null;
        }
        if (areaProtection != null) {
            areaProtection.stopEnforceTask();
        }
        if (areaProtection != null) {
            for (BukkitTask task : areaProtection.getPendingTasks()) {
                task.cancel();
            }
            areaProtection.saveWhitelists();
            areaProtection.stopEnforceTask();
        }
        // 取消所有延时清理任务，立即清理
        if (areaProtection != null) {
            for (Map.Entry<UUID, BukkitTask> entry
                    : areaProtection.getPendingClearTasks().entrySet()) {
                entry.getValue().cancel();
                // 立即清理效果
                Player p = Bukkit.getPlayer(entry.getKey());
                if (p != null && p.isOnline()) {
                    List<PotionEffectType> marked =
                            areaProtection.getPlayerMarkedEffects()
                                    .remove(entry.getKey());
                    if (marked != null) {
                        for (PotionEffectType type : marked) {
                            p.removePotionEffect(type);
                        }
                    }
                }
            }
            areaProtection.stopEnforceTask();
            areaProtection.saveWhitelists();
            areaProtection.getAlreadyForced().clear();
        }
        if (webManager != null) {
            webManager.shutdown();
        }
        // ★ DB 必须最后关：WebManager/各管理器的线程池里可能还有存量任务在查库，
        //   先 close() 会让它们抛 "database connection closed"。
        //   顺序：先停各管理器与线程池（shutdown 内部会等待存量任务排干）→ 最后关 DB。
        if (db != null) db.close();
    }

    // ===== 任务94：根目录杂项归位（2026-10-08）；#99 quest_data.db 归任务面板 =====
    /**
     * 启动最早期把根目录杂项移入对应子文件夹（幂等）。
     * 目标已存在则跳过不覆盖；迁移失败只警告不阻断启动。
     * 必须在任何 Manager 打开文件/数据库之前调用。
     *
     * ★ sqlite 三件套（.db/-shm/-wal）必须**整体**搬运：单搬 .db 会丢掉
     *   -wal 里尚未 checkpoint 的事务（数据回退），单搬 -wal/-shm 缺主库
     *   直接损坏。故每组三件套作为一个事务处理，任一失败即整组回滚。
     */
    private void migrateRootDataFiles() {
        File root = getDataFolder();
        // {文件名, 目标子目录}；sqlite 组以第三位 true 标记「三件套整体搬」
        String[][] moves = {
                {"bond.db", "财务债券", "1"},
                {"chat.txt", "发言规则管控", "0"},
                {"garbage.db", "垃圾箱", "1"},
                {"pvp.db", "pvp", "1"},
                {"maxsell_config.txt", "shop", "0"},
                // #99 quest_data.db 归入「任务面板」（任务进度数据）
                {"quest_data.db", "任务面板", "1"},
                // #100 2026-10-08 三库归位（用户指令：代码层面迁移）
                {"login.db", "登录凭证", "1"},
                {"usergroup.db", "用户组", "1"},
                {"web_sync.db", "Php", "1"},
        };
        for (String[] m : moves) {
            boolean group = "1".equals(m[2]);
            // sqlite 组：主库不在根目录就整组跳过（已迁移或从未存在）
            File src = new File(root, m[0]);
            if (!src.exists()) {
                continue;
            }
            File dir = new File(root, m[1]);
            dir.mkdirs();
            File dst = new File(dir, m[0]);
            if (dst.exists()) {
                getLogger().warning("[归位] " + m[0]
                        + " 目标已存在，跳过（根目录保留副本）: "
                        + m[1] + "/" + m[0]);
                continue;
            }
            if (!group) {
                // 普通单文件：直接搬
                if (src.renameTo(dst)) {
                    getLogger().info("[归位] " + m[0] + " → " + m[1] + "/");
                } else {
                    getLogger().warning("[归位] " + m[0] + " → " + m[1]
                            + "/ 迁移失败（保留原位，请手动移动）");
                }
                continue;
            }
            // sqlite 三件套：主库 + -shm + -wal 作为一个整体搬，任一失败整组回滚
            String[] ext = {"", "-shm", "-wal"};
            File[] from = new File[3];
            File[] to = new File[3];
            boolean anyMoved = false;
            for (int i = 0; i < 3; i++) {
                from[i] = new File(root, m[0] + ext[i]);
                to[i] = new File(dir, m[0] + ext[i]);
            }
            for (int i = 0; i < 3; i++) {
                if (!from[i].exists()) {
                    continue;
                }
                if (to[i].exists()) {
                    getLogger().warning("[归位] " + m[0] + ext[i]
                            + " 目标已存在，整组跳过（根目录保留副本）: "
                            + m[1] + "/" + m[0] + ext[i]);
                    // 目标存在 → 不能安全合并，整组不动（主库已在上面判过 dst 不存在，
                    // 走到这里只可能是 -shm/-wal 残留）
                    continue;
                }
                if (from[i].renameTo(to[i])) {
                    anyMoved = true;
                    getLogger().info("[归位] " + m[0] + ext[i]
                            + " → " + m[1] + "/");
                } else {
                    getLogger().warning("[归位] " + m[0] + ext[i]
                            + " → " + m[1] + "/ 迁移失败，整组回滚");
                    // 回滚：把本次已搬的搬回去，避免留下 db 与 wal 分离
                    for (int k = 0; k < 3; k++) {
                        if (to[k].exists() && !from[k].exists()) {
                            to[k].renameTo(from[k]);
                        }
                    }
                    break;
                }
            }
            if (!anyMoved) {
                continue;
            }
        }
        // 用户点名的 maxshell_*.txt 也归入 shop/
        File[] extras = root.listFiles((d, n) ->
                n.toLowerCase().startsWith("maxshell_")
                        && n.toLowerCase().endsWith(".txt"));
        if (extras != null) {
            File dir = new File(root, "shop");
            for (File src : extras) {
                File dst = new File(dir, src.getName());
                if (dst.exists()) {
                    continue;
                }
                dir.mkdirs();
                if (src.renameTo(dst)) {
                    getLogger().info("[归位] " + src.getName() + " → shop/");
                }
            }
        }
    }

    /**
     * 清理插件目录下的 .sdf1 后缀文件
     * 用于防风控任务准备
     */
    private void cleanupSdf1Files() {
        File dataFolder = getDataFolder();
        if (dataFolder == null || !dataFolder.exists()) {
            return;
        }

        File[] sdf1Files = dataFolder.listFiles(
                (dir, name) -> name.endsWith(".sdf1")
        );

        if (sdf1Files != null && sdf1Files.length > 0) {
            int deletedCount = 0;
            for (File file : sdf1Files) {
                if (file.delete()) {
                    deletedCount++;
                }
            }
            getLogger().info("[Sdf1_login] 已清理 "
                    + deletedCount + " 个 .sdf1 临时文件");
        }
    }

    // setupEconomy() 已移除 — Sdf1_login 放弃对 Vault Economy 的支持

    // ===== Timers =====
    private void startTimeoutCheck() {
        new BukkitRunnable() {
            public void run() {
                long now = System.currentTimeMillis();
                Iterator<Map.Entry<UUID, Long>> it =
                        joinTime.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<UUID, Long> entry =
                            it.next();

                    Player p = Bukkit.getPlayer(
                            entry.getKey());
                    if (p == null || !p.isOnline()) {
                        it.remove();
                        continue;
                    }

                    // ★ 检查Web登录验证状态（在超时踢出前检查）
                    if (webManager != null && webManager.isWebLoginVerified(p.getName())) {
                        getLogger().info("[Web登录] 玩家 " + p.getName() + " 已通过Web密码验证（超时检查中），自动登录");
                        webManager.clearWebLoginVerified(p.getName());
                        autoLogin(p, "web_password");
                        it.remove();
                        continue;
                    }

                    if (now - entry.getValue()
                            > config.loginTimeout
                            * 1000L) {
                        if (!loggedIn.contains(
                                p.getName()))
                            p.kickPlayer(config.msg(
                                    "login_timeout"));
                        it.remove();
                    }
                }
            }
        }.runTaskTimer(this, 80L, 80L);
    }

    private void startLoginReminder() {
        new BukkitRunnable() {
            public void run() {
                // ★ 主线程只做 Bukkit 操作（踢出/自动登录/在线判定），
                //   db.userExists 是同步 DB → 攒名单异步查，回主线程发提示
                Iterator<UUID> it =
                        joinTime.keySet().iterator();
                final List<String> needCheck = new ArrayList<>();
                while (it.hasNext()) {
                    UUID uuid = it.next();
                    Player p = Bukkit.getPlayer(uuid);
                    if (p == null || !p.isOnline()) {
                        it.remove();
                        continue;
                    }
                    if (loggedIn.contains(
                            p.getName())) {
                        it.remove();
                        continue;
                    }

                    // ★ 检查Web登录验证状态（Java验证成功后立即记录）
                    if (webManager != null && webManager.isWebLoginVerified(p.getName())) {
                        getLogger().info("[Web登录] 玩家 " + p.getName() + " 已通过Web密码验证（登录提醒中），自动登录");
                        webManager.clearWebLoginVerified(p.getName());
                        autoLogin(p, "web_password");
                        it.remove();
                        continue;
                    }

                    // 已注册→提示登录，未注册→提示注册（DB 查询下沉到异步）
                    needCheck.add(p.getName());
                }

                if (!needCheck.isEmpty()) {
                    Bukkit.getScheduler().runTaskAsynchronously(Main.this, () -> {
                        final Map<String, Boolean> existsMap = new LinkedHashMap<>();
                        for (String n : needCheck) {
                            existsMap.put(n, db.userExists(n));
                        }
                        Bukkit.getScheduler().runTask(Main.this, () -> {
                            for (Map.Entry<String, Boolean> e : existsMap.entrySet()) {
                                Player pl = Bukkit.getPlayerExact(e.getKey());
                                if (pl == null || !pl.isOnline()) continue;
                                if (loggedIn.contains(pl.getName())) continue;
                                pl.sendMessage(config.msg(
                                        Boolean.TRUE.equals(e.getValue())
                                                ? "not_logged_in"
                                                : "not_registered"));
                            }
                        });
                    });
                }
            }
        }.runTaskTimer(this, 200L, 200L);
    }

    /**
     * ★ 安全侦听：检测消息是否包含玩家登录密码（明文泄露）。
     * 提取所有长度 6-20 的连续字母数字子串（含大小写+数字），逐个算 hash 与库中比对。
     * @return 匹配到的密码明文；未匹配返回 null
     */
    private String detectLeakedPassword(String name, String msg) {
        if (msg == null || msg.length() < 6) return null;
        // 快速排除：密码必须含大写+小写+数字，消息若缺任一类直接跳过
        boolean hasUpper = false, hasLower = false, hasDigit = false;
        for (int i = 0; i < msg.length(); i++) {
            char c = msg.charAt(i);
            if (c >= 'A' && c <= 'Z') hasUpper = true;
            else if (c >= 'a' && c <= 'z') hasLower = true;
            else if (c >= '0' && c <= '9') hasDigit = true;
        }
        if (!hasUpper || !hasLower || !hasDigit) return null;
        String salt = (String) db.getField(name, "password_salt");
        String storedHash = (String) db.getField(name, "password_hash");
        if (salt == null || storedHash == null || storedHash.isEmpty()) return null;
        String cleanStored = DatabaseManager.b64Clean(storedHash);
        int n = msg.length();
        for (int len = 6; len <= 20 && len <= n; len++) {
            for (int i = 0; i + len <= n; i++) {
                String cand = msg.substring(i, i + len);
                if (!isPasswordLike(cand)) continue;
                String h = DatabaseManager.b64Clean(
                        PasswordUtils.hash(cand, salt));
                if (h.equals(cleanStored)) return cand;
            }
        }
        return null;
    }

    /** 候选密码特征：仅字母数字，且含大写+小写+数字 */
    private boolean isPasswordLike(String s) {
        boolean hasUpper = false, hasLower = false, hasDigit = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 'A' && c <= 'Z') hasUpper = true;
            else if (c >= 'a' && c <= 'z') hasLower = true;
            else if (c >= '0' && c <= '9') hasDigit = true;
            else return false;
        }
        return hasUpper && hasLower && hasDigit;
    }

    /** ★ 密码泄露改密成功后的安全教育（仅本人可见） */
    public void sendLeakEducation(Player p) {
        p.sendMessage("§c§l⚠ 安全提醒：§e你的密码曾在公屏泄露，已被强制报废。");
        p.sendMessage("§e请牢记：密码不要发给任何人，也不要在公屏输入。");
        p.sendMessage("§e如遇账号异常，请联系管理员。");
    }

    private void startPasswordReminder() {
        new BukkitRunnable() {
            public void run() {
                for (Player p :
                        Bukkit.getOnlinePlayers()) {
                    if (needsPasswordChange.contains(
                            p.getName())) {
                        p.sendTitle("§c§l请修改密码",
                                "§f使用 /sdf1_login pw 修改密码",
                                10, 40, 10);
                        p.playSound(p.getLocation(),
                                Sound.BLOCK_NOTE_BLOCK_PLING,
                                1.0f, 1.0f);
                    }
                }
            }
        }.runTaskTimer(this, 200L, 200L);
    }

    private void startTicketAutoProcess() {
        new BukkitRunnable() {
            public void run() {
                // ★ autoProcessCompleted 是「多轮同步 DB 查询 + 写回」
                //   -> 整体异步；内部所有 Bukkit 操作自行回主线程
                final TicketManager tk = ticket;
                if (tk != null)
                    tk.autoProcessCompleted();
            }
        }.runTaskTimerAsynchronously(this, 6000L, 6000L);
    }

    // ===== Utils =====
    public String getPlayerIP(Player p) {
        InetSocketAddress addr = p.getAddress();
        if (addr == null) return null;
        return addr.getAddress().getHostAddress();
    }


    public void resetActivity(Player p) {
        lastActivity.put(p.getUniqueId(),
                System.currentTimeMillis());
    }

    public boolean canAutoLogin(Player p) {
        String ip = getPlayerIP(p);
        if (ip == null) return false;
        Long last = ipAutoLogin.get(ip);
        return last != null
                && System.currentTimeMillis() - last
                < IP_SKIP_MS;
    }

    public void recordIPLogin(Player p) {
        String ip = getPlayerIP(p);
        if (ip != null)
            ipAutoLogin.put(ip,
                    System.currentTimeMillis());
    }

    public boolean isFrozen(Player p) {
        return !loggedIn.contains(p.getName());
    }
    private String debugCodePoints(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            if (i > 0) sb.append(" ");
            sb.append(String.format("U+%04X",
                    (int) s.charAt(i)));
        }
        return sb.toString();
    }

    // ==================== 注册/改密后的"保存账号密码"actionbar 提示 ====================
    /** 玩家当前正在播放的提示任务（重复触发先取消旧的） */
    private final java.util.Map<java.util.UUID, org.bukkit.scheduler.BukkitTask>
            credentialSaveTasks = new java.util.concurrent.ConcurrentHashMap<>();
    /** 提示持续时长：1 分钟 */
    private static final long CREDENTIAL_SAVE_MS = 60_000L;

    /**
     * 注册 / 改密码成功后调用：actionbar 连续显示 60 秒
     * "请尽快保存刚才的账号和密码"，1 分钟后自动清除提示。
     *
     * @param account  刚注册/刚改密的账号名
     * @param password 刚设置的明文密码（仅本次会话内存中使用）
     */
    public void showCredentialSaveReminder(Player p,
                                           String account,
                                           String password) {
        if (p == null || !p.isOnline() || account == null) return;
        java.util.UUID uid = p.getUniqueId();

        // 同一玩家重复触发：先掐掉上一个提示任务
        org.bukkit.scheduler.BukkitTask old =
                credentialSaveTasks.remove(uid);
        if (old != null) old.cancel();

        final String line = "§e§l[账号安全] §f请尽快保存 §e"
                + account + " §7/ §e" + password
                + " §7· §860秒后自动消失";
        final long endAt = System.currentTimeMillis() + CREDENTIAL_SAVE_MS;

        org.bukkit.scheduler.BukkitTask task =
                getServer().getScheduler().runTaskTimer(this, () -> {
                    Player pl = Bukkit.getPlayer(uid);
                    boolean expired =
                            System.currentTimeMillis() >= endAt;
                    if (pl == null || !pl.isOnline() || expired) {
                        if (pl != null && pl.isOnline()) {
                            // 1 分钟到：清空 actionbar 小标题
                            pl.spigot().sendMessage(
                                    net.md_5.bungee.api.ChatMessageType.ACTION_BAR,
                                    net.md_5.bungee.api.chat.TextComponent
                                            .fromLegacyText(""));
                        }
                        org.bukkit.scheduler.BukkitTask cur =
                                credentialSaveTasks.remove(uid);
                        if (cur != null) cur.cancel();
                        return;
                    }
                    pl.spigot().sendMessage(
                            net.md_5.bungee.api.ChatMessageType.ACTION_BAR,
                            net.md_5.bungee.api.chat.TextComponent
                                    .fromLegacyText(line));
                }, 0L, 20L);
        credentialSaveTasks.put(uid, task);
    }

    // ==================== 未绑定邮箱玩家的登录安全提示 ====================
    /** 未绑邮箱提示任务（与保存密码提示互不覆盖，重复触发先取消旧的） */
    private final java.util.Map<java.util.UUID, org.bukkit.scheduler.BukkitTask>
            emailBindTasks = new java.util.concurrent.ConcurrentHashMap<>();
    /** 提示持续时长：15 秒 */
    private static final long EMAIL_BIND_MS = 15_000L;

    /**
     * 登录/注册成功后统一调用：只有"未绑定邮箱"的玩家才弹提示。
     * 已绑定邮箱直接静默返回。
     */
    public void remindEmailBindIfNeeded(Player p) {
        if (p == null || !p.isOnline()) return;
        try {
            Object v = db.getField(p.getName(), "email");
            String email = v == null ? "" : String.valueOf(v).trim();
            if (!email.isEmpty()) return;   // 已绑定邮箱：不打扰
        } catch (Exception e) {
            getLogger().warning("[邮箱提示] 读取email失败: " + e.getMessage());
            return;
        }
        showEmailBindReminder(p);
    }

    /**
     * 未绑定邮箱提示：聊天框打印一次 + actionbar 连续显示 15 秒。
     * 若"保存账号密码"提示正在播放（注册场景），聊天先给，
     * actionbar 等它放完再开始，避免两条提示互相顶掉。
     */
    public void showEmailBindReminder(Player p) {
        if (p == null || !p.isOnline()) return;
        final java.util.UUID uid = p.getUniqueId();

        // 重复触发：先掐掉上一个提示（含还在等待中的）
        org.bukkit.scheduler.BukkitTask old = emailBindTasks.remove(uid);
        if (old != null) old.cancel();

        p.sendMessage("§e§l[安全提示] §7您还没有绑定邮箱，"
                + "绑定后才能找回账号、接收安全告警。");
        p.sendMessage("§e         §7输入 §f/email §7开始绑定"
                + " §8(已绑定可忽略本条)");

        // 注册场景"保存密码"提示还在播：actionbar 顺延到它结束后
        long delayTicks = 0L;
        if (credentialSaveTasks.containsKey(uid)) {
            delayTicks = CREDENTIAL_SAVE_MS / 50L + 5L; // 60秒 + 5 tick
        }

        final String line = "§e§l[安全提示] §f尚未绑定邮箱 "
                + "§7· §f/email §7绑定 §8(15秒后消失)";
        final long endAt = System.currentTimeMillis() + EMAIL_BIND_MS;

        org.bukkit.scheduler.BukkitTask holder =
                getServer().getScheduler().runTaskLater(this, () -> {
            if (!p.isOnline()) return;
            org.bukkit.scheduler.BukkitTask task =
                    getServer().getScheduler().runTaskTimer(this, () -> {
                Player pl = Bukkit.getPlayer(uid);
                boolean expired =
                        System.currentTimeMillis() >= endAt;
                if (pl == null || !pl.isOnline() || expired) {
                    if (pl != null && pl.isOnline()) {
                        // 15秒到：清空 actionbar 小标题
                        pl.spigot().sendMessage(
                                net.md_5.bungee.api.ChatMessageType.ACTION_BAR,
                                net.md_5.bungee.api.chat.TextComponent
                                        .fromLegacyText(""));
                    }
                    org.bukkit.scheduler.BukkitTask cur =
                            emailBindTasks.remove(uid);
                    if (cur != null) cur.cancel();
                    return;
                }
                pl.spigot().sendMessage(
                        net.md_5.bungee.api.ChatMessageType.ACTION_BAR,
                        net.md_5.bungee.api.chat.TextComponent
                                .fromLegacyText(line));
            }, 0L, 20L);
            emailBindTasks.put(uid, task); // 用真正的刷新任务替换等待任务
        }, delayTicks);
        emailBindTasks.put(uid, holder);
    }

    public boolean isAdmin(CommandSender sender) {
        if (sender instanceof Player)
            return ((Player) sender)
                    .getScoreboardTags()
                    .contains(config.adminTag);
        return true;
    }

    /**
     * ★ 2026-12-02：/getop 指令
     *   /getop             → 列出在线 OP/管理员（isOp 或 adminTag）
     *   /getop help [内容] → 以玩家身份向在线全部管理员推送求助信息（60 秒冷却，防刷屏）
     */
    private boolean handleGetop(CommandSender sender, String[] args) {
        // /getop —— 在线管理员列表
        if (args.length < 1 || !args[0].equalsIgnoreCase("help")) {
            List<Player> ops = new ArrayList<>();
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.isOp() || (p.getScoreboardTags() != null
                        && p.getScoreboardTags().contains(config.adminTag))) {
                    ops.add(p);
                }
            }
            if (ops.isEmpty()) {
                sender.sendMessage("§e当前没有在线的管理员。");
                return true;
            }
            sender.sendMessage("§a§l[在线管理员] §f共 " + ops.size() + " 名：");
            for (Player op : ops) {
                sender.sendMessage("§e- " + op.getName()
                        + "§7（" + op.getWorld().getName() + "）");
            }
            return true;
        }
        // /getop help —— 求助推送（仅玩家）
        if (!(sender instanceof Player)) {
            sender.sendMessage("§c仅玩家可使用");
            return true;
        }
        Player p = (Player) sender;
        // 冷却 1 分钟，不可重复复发
        long now = System.currentTimeMillis();
        Long last = getopHelpCooldown.get(p.getName());
        if (last != null && now - last < 60000L) {
            long left = (last + 60000L - now) / 1000L;
            p.sendMessage("§c求助发送冷却中，请 " + left + " 秒后再试。");
            return true;
        }
        // 求助内容：/getop help [内容] —— 2026-12-02 用户要求：msg 可选，不强迫输入求助内容；
        //   未填写时推送占位文案，管理员仍会收到提醒并主动联系玩家
        String msg = (args.length >= 2) ? String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length)).trim() : "";
        if (msg.isEmpty()) msg = "（未填写具体内容，请主动联系该玩家）";
        int pushed = 0;
        for (Player op : Bukkit.getOnlinePlayers()) {
            if (op.isOp() || (op.getScoreboardTags() != null
                    && op.getScoreboardTags().contains(config.adminTag))) {
                op.sendMessage("§d§l[求助] §f§n" + p.getName() + "§f: " + msg);
                pushed++;
            }
        }
        getopHelpCooldown.put(p.getName(), now);
        if (pushed == 0) {
            p.sendMessage("§e当前没有在线的管理员，求助未送达。");
        } else {
            p.sendMessage("§a已向 " + pushed + " 名在线管理员发送求助。");
        }
        return true;
    }

    /**
     * 权限提升判定：OP、插件Tag管理员(读取 config.adminTag)、
     * 大后台(控制台, isOp()=true) 均视为有权限。
     */
    private boolean isPrivileged(CommandSender sender) {
        if (sender.isOp()) return true;
        if (sender instanceof Player)
            return ((Player) sender).getScoreboardTags()
                    .contains(config.adminTag);
        return false;
    }

    /** 判断目标是否为 IP 地址（IPv4 或 IPv6），用于区分名字封禁与 IP 封禁 */
    private boolean isIpTarget(String t) {
        if (t == null) return false;
        if (t.matches("^\\d{1,3}(\\.\\d{1,3}){3}$")) return true;
        return t.contains(":");
    }

    /**
     * ★ 注册校验：封禁目标必须在 login.db 的 users 表中已注册，
     *   未注册直接中止并告知执行者「玩家不存在」。
     *   IP 目标（isIpTarget）不参与校验；DB 未就绪或查询异常时放行（只告警）。
     * 返回 true = 放行；false = 已提示，调用方应直接 return。
     */
    private boolean ensureRegistered(CommandSender sender, String target) {
        if (target == null || target.isEmpty()) return true;
        if (isIpTarget(target)) return true;   // 纯 IP 不是玩家名
        DatabaseManager d = getDb();
        if (d == null) return true;            // DB 未就绪不阻断封禁
        boolean exists;
        try {
            exists = d.userExistsIgnoreCase(target);
        } catch (Exception ex) {
            getLogger().warning("[封禁防护] 注册校验异常(放行): "
                    + ex.getMessage());
            return true;
        }
        if (!exists) {
            sender.sendMessage(
                    "§c§l[封禁] §f玩家不存在: §e" + target);
            return false;
        }
        return true;
    }

    /** 统一封禁入口：根据目标自动选择 NAME / IP 封禁名单 */
    private void applyBan(CommandSender sender, String target,
                          String reason, Long expireMs) {
        org.bukkit.BanList.Type type = isIpTarget(target)
                ? org.bukkit.BanList.Type.IP
                : org.bukkit.BanList.Type.NAME;
        // ★ 标记为自身发起（防止PlayerBanEvent双重广播）
        selfInitiatedBans.add(target.toLowerCase());

        Bukkit.getBanList(type).addBan(target, reason,
                expireMs == null ? null : new java.util.Date(expireMs),
                sender.getName());

        // ★ 公屏广播封禁警告
        broadcastBanWarning(target, type, reason, expireMs, sender.getName());

        // ★ 立即异步同步封禁到PHP（避免等待15-25秒定时同步）
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            WebManager wm = webManager;
            if (wm != null) wm.forceSyncBansAndAdmins();
        });

        // ★ 清除标记（延迟1秒，确保事件已触发）
        String tgt = target.toLowerCase();
        Bukkit.getScheduler().runTaskLater(this, () -> selfInitiatedBans.remove(tgt), 20L);
    }

    /**
     * ★ 封禁事件公屏广播警告
     * 从"释放警告消息.txt"读取随机标语，结合封禁信息发送给全服
     */
    private void broadcastBanWarning(String target, org.bukkit.BanList.Type type,
                                     String reason, Long expireMs, String adminName) {
        try {
            // 确定封禁类型描述
            boolean isIpBan = (type == org.bukkit.BanList.Type.IP);
            boolean isPerm = (expireMs == null);

            // 如果是IP封禁，获取被封IP对应的在线玩家名
            String displayTarget = target;
            String ipInfo = "";
            if (isIpBan) {
                // IP封禁：target是IP，尝试查找对应玩家
                for (org.bukkit.entity.Player p : Bukkit.getOnlinePlayers()) {
                    if (p.getAddress() != null && p.getAddress().getAddress() != null) {
                        String playerIp = p.getAddress().getAddress().getHostAddress();
                        if (target.equals(playerIp)) {
                            displayTarget = p.getName();
                            ipInfo = ",IP: " + target;
                            break;
                        }
                    }
                }
                if (displayTarget.equals(target)) {
                    // 没找到在线玩家，直接用IP
                    ipInfo = ",IP: " + target;
                }
            }

            // 构建封禁描述
            String banDesc;
            if (isIpBan) {
                banDesc = "被永久封禁IP";
            } else if (isPerm) {
                banDesc = "被终身封禁";
            } else {
                banDesc = "被封禁至" + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(new java.util.Date(expireMs));
            }

            // 读取警告标语
            String warningLine = loadBanWarningMessage();

            // 构建消息
            String msg = "§c§l⚠ " + displayTarget + ipInfo + "因违反服务器规则" + banDesc + "。";
            if (reason != null && !reason.isEmpty() && !reason.startsWith("§")) {
                msg += "§r§7理由: " + reason + "。";
            }
            msg += "§r§c" + warningLine;

            // 广播
            for (org.bukkit.entity.Player online : Bukkit.getOnlinePlayers()) {
                online.sendMessage(msg);
            }
            // 控制台也打印
            getLogger().info("[封禁广播] " + msg.replaceAll("§[0-9a-fk-orA-FK-OR]", ""));
        } catch (Exception e) {
            getLogger().warning("[封禁广播] 异常: " + e.getMessage());
        }
    }

    /**
     * 从"释放警告消息.txt"读取随机标语
     */
    private String loadBanWarningMessage() {
        try {
            java.io.File file = new java.io.File(getDataFolder(), "释放警告消息.txt");
            if (!file.exists()) {
                // 创建默认文件
                getDataFolder().mkdirs();
                java.io.FileWriter fw = new java.io.FileWriter(file);
                fw.write("请大家引以为戒，务必遵守服务器规则。\n");
                fw.write("请大家务必遵守服务器规则，切勿以身试险。\n");
                fw.write("请大家务必遵守规则，注意一言一行。\n");
                fw.close();
            }
            java.util.List<String> lines = new java.util.ArrayList<>();
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(file), java.nio.charset.StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty()) lines.add(line);
            }
            br.close();
            if (lines.isEmpty()) return "请大家遵守服务器规则。";
            return lines.get(new java.util.Random().nextInt(lines.size()));
        } catch (Exception e) {
            return "请大家遵守服务器规则。";
        }
    }

    /** 临时封禁（名字或IP），由 /tempban 与 /tempbanip 共用 */
    private void doTempBan(CommandSender sender, String label,
                           String[] args) {
        if (!isPrivileged(sender)) {
            sender.sendMessage("§c权限不足");
            return;
        }
        // ★ 2026-10-04 改版：必填 1 个（玩家名/IP），选填 2 个
        //   args[1] 时长可省略 -> 默认 10 分钟；args[2..] 理由可省略
        //   -> 默认「你已被此服务器封禁」
        if (args.length < 1) {
            sender.sendMessage("§e/" + label
                    + " <玩家名/IP> [时长] [理由]");
            sender.sendMessage("§7时长不填默认封 §e10 分钟§7，"
                    + "理由不填默认 §e你已被此服务器封禁");
            sender.sendMessage("§7时长示例: 10分钟 / 壹小时 / 1s / 1年 / 2026年7月9日 / 253402271999");
            return;
        }
        String target = args[0];
        // ★ 安全防护：目标必须已注册，否则直接返回「玩家不存在」
        if (!ensureRegistered(sender, target)) return;
        long DEFAULT_MS = 10L * 60 * 1000L;   // 默认封禁 10 分钟
        StringBuilder reason = new StringBuilder();
        for (int i = 2; i < args.length; i++) {
            if (reason.length() > 0) reason.append(" ");
            reason.append(args[i]);
        }
        long expireMs;
        if (args.length < 2) {
            // ① 只给目标 -> 默认 10 分钟 + 默认理由
            expireMs = System.currentTimeMillis() + DEFAULT_MS;
        } else {
            String durStr = args[1];
            try {
                expireMs = DurationParser.parseToExpireMs(durStr);
            } catch (IllegalArgumentException ex) {
                // ② 第 2 个参数不是合法时长 -> 降级为「理由」，时长仍取默认 10 分钟
                expireMs = System.currentTimeMillis() + DEFAULT_MS;
                reason = new StringBuilder();
                for (int i = 1; i < args.length; i++) {
                    if (reason.length() > 0) reason.append(" ");
                    reason.append(args[i]);
                }
                sender.sendMessage("§7「" + durStr + "」不是合法时长，"
                        + "已按默认 §e10 分钟§7 封禁，并将该参数作为理由。");
            }
        }
        long durMs = expireMs - System.currentTimeMillis();
        long MIN = 1000L;
        long MAX = 10L * 365 * 24 * 3600 * 1000; // 约10年
        if (durMs < MIN) {
            sender.sendMessage("§c封禁时长至少 1 秒");
            return;
        }
        if (durMs > MAX) {
            sender.sendMessage("§c封禁时长最长 10 年");
            return;
        }
        // ★ 2026-10-04 改版：默认理由固定为「你已被此服务器封禁」
        String r = reason.length() > 0
                ? reason.toString()
                : "你已被此服务器封禁";

        // ★ 改判（反向）：目标已被永久封禁 -> tempban 改判有期徒刑
        if (!isIpTarget(target)) {
            try {
                org.bukkit.BanEntry<?> oldBan =
                        Bukkit.getBanList(org.bukkit.BanList.Type.NAME)
                                .getBanEntry(target);
                if (oldBan != null && oldBan.getExpiration() == null) {
                    // 永久封禁 -> 改判为临时封禁
                    applyBan(sender, target, r, expireMs);
                    sender.sendMessage(
                            "§6§l[改判] §f目标 §e" + target
                                    + " §f原已被永久封禁，"
                                    + "§a已改判为有期徒刑 §e"
                                    + DurationParser.formatExpire(expireMs));
                    // 踢出在线玩家
                    org.bukkit.entity.Player tp =
                            Bukkit.getPlayerExact(target);
                    if (tp != null) tp.kickPlayer("§c§l" + r);
                    return;
                }
            } catch (Exception ex) {
                getLogger().warning("[改判] 反向改判检查异常: "
                        + ex.getMessage());
            }
        }

        applyBan(sender, target, r, expireMs);
        sender.sendMessage("§a已封禁 " + target
                + " 至 " + DurationParser.formatExpire(expireMs)
                + (isIpTarget(target) ? " §7(IP)" : ""));
        if (isIpTarget(target)) {
            for (org.bukkit.entity.Player p : Bukkit.getOnlinePlayers()) {
                try {
                    String ip = p.getAddress().getAddress().getHostAddress();
                    if (ip.equals(target)) p.kickPlayer("§c§l" + r);
                } catch (Exception ignored) {}
            }
        } else {
            org.bukkit.entity.Player tp =
                    Bukkit.getPlayerExact(target);
            if (tp != null) tp.kickPlayer("§c§l" + r);
        }
    }

    /** 永久封禁（名字或IP），等效原生 ban ip/名字 */
    private void doBanIp(CommandSender sender, String[] args) {
        if (!isPrivileged(sender)) {
            sender.sendMessage("§c权限不足");
            return;
        }
        if (args.length < 1) {
            sender.sendMessage("§e/banip <玩家名/IP> [永久] [理由]");
            return;
        }
        String target = args[0];
        // ★ 安全防护：目标必须已注册，否则直接返回「玩家不存在」
        if (!ensureRegistered(sender, target)) return;
        int reasonStart = 1;
        if (args.length > 1
                && (args[1].equals("永久")
                    || args[1].equalsIgnoreCase("forever")
                    || args[1].equalsIgnoreCase("perm"))) {
            reasonStart = 2;
        }
        StringBuilder reason = new StringBuilder();
        for (int i = reasonStart; i < args.length; i++) {
            if (reason.length() > 0) reason.append(" ");
            reason.append(args[i]);
        }
        String r = reason.length() > 0
                ? reason.toString()
                : "§c您已被服务器永久封禁";
        applyBan(sender, target, r, null);
        sender.sendMessage("§a已永久封禁 " + target
                + (isIpTarget(target) ? " §7(IP)" : ""));
        if (isIpTarget(target)) {
            for (org.bukkit.entity.Player p : Bukkit.getOnlinePlayers()) {
                try {
                    String ip = p.getAddress().getAddress().getHostAddress();
                    if (ip.equals(target)) p.kickPlayer("§c§l" + r);
                } catch (Exception ignored) {}
            }
        } else {
            org.bukkit.entity.Player tp =
                    Bukkit.getPlayerExact(target);
            if (tp != null) tp.kickPlayer("§c§l" + r);
        }
    }

    /** whois 命令分发：处理权限与参数规则 */
    private void doWhoIs(CommandSender sender, String[] args) {
        // 唯独控制台禁止不带参数
        if (sender instanceof org.bukkit.command.ConsoleCommandSender
                && args.length == 0) {
            sender.sendMessage("§c控制台必须指定玩家名: /whois <玩家名>");
            return;
        }
        boolean admin = isPrivileged(sender);
        String target;
        if (args.length >= 1 && admin) {
            target = args[0];
        } else {
            // 普通玩家（无论是否带参）只能看自己；其他无参发送者提示
            if (sender instanceof Player) {
                target = ((Player) sender).getName();
            } else {
                sender.sendMessage("§c请指定玩家名: /whois <玩家名>");
                return;
            }
        }
        showWhoIs(sender, target);
    }

    private void showWhoIs(CommandSender sender, String target) {
        if (!db.userExists(target)) {
            sender.sendMessage("§c未找到玩家: " + target);
            return;
        }
        // ★ 第十一批：秒/毫秒混存归一化（PHP 同步行为秒、本地注册为毫秒）
        long reg = DurationParser.toMs(
                asLong(db.getField(target, "register_time")));
        long lastLogin = DurationParser.toMs(
                asLong(db.getField(target, "last_login_time")));
        Object ipObj = db.getField(target, "last_login_ip");
        String lastIp = (ipObj == null
                || String.valueOf(ipObj).isEmpty())
                ? "未知" : String.valueOf(ipObj);
        boolean muted = chatFilter != null
                && chatFilter.isMuted(target);
        String muteReason = (muted && chatFilter != null)
                ? chatFilter.getMuteReason(target) : null;
        long muteExpire = (muted && chatFilter != null)
                ? chatFilter.getMuteExpire(target) : 0;

        sender.sendMessage("§8========== §e玩家信息: " + target + " §8==========");
        sender.sendMessage("§7注册时间: §f"
                + (reg > 0 ? DurationParser.formatExpire(reg) : "未知"));
        sender.sendMessage("§7最近登录: §f"
                + (lastLogin > 0 ? DurationParser.formatExpire(lastLogin) : "未知"));
        sender.sendMessage("§7登录IP: §f" + lastIp);
        if (!lastIp.equals("未知") && !lastIp.equals("127.0.0.1") && !lastIp.equals("localhost")) {
            String ip = lastIp;
            CommandSender fs = sender;
            Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                try {
                    String loc = IpApiManager.queryIpLocation(ip, getDataFolder());
                    if (loc != null) {
                        String finalLoc = loc;
                        Bukkit.getScheduler().runTask(this, () ->
                                fs.sendMessage("§7IP归属: §f" + finalLoc));
                    }
                } catch (Exception ignored) {}
            });
        }
        sender.sendMessage("§7禁言状态: "
                + (muted ? "§c已禁言" : "§a正常"));
        if (muted) {
            sender.sendMessage("§7禁言理由: §f"
                    + (muteReason == null || muteReason.isEmpty()
                        ? "未填写" : muteReason));
            sender.sendMessage("§7禁言到期: §f"
                    + (muteExpire > 0 ? DurationParser.formatExpire(muteExpire) : "未知"));
        }

        // ---- 封禁状态（Bukkit BanList） ----
        boolean nameBanned = false;
        boolean ipBanned = false;
        org.bukkit.BanEntry nameBan = null;
        org.bukkit.BanEntry ipBan = null;
        try {
            nameBan = Bukkit.getBanList(org.bukkit.BanList.Type.NAME).getBanEntry(target);
            nameBanned = (nameBan != null);
        } catch (Exception ignored) {}
        if (!lastIp.equals("未知") && !lastIp.equals("127.0.0.1") && !lastIp.equals("localhost")) {
            try {
                ipBan = Bukkit.getBanList(org.bukkit.BanList.Type.IP).getBanEntry(lastIp);
                ipBanned = (ipBan != null);
            } catch (Exception ignored) {}
        }
        if (nameBanned || ipBanned) {
            StringBuilder banInfo = new StringBuilder("§7封禁状态: §c已封禁");
            // 名称封禁优先展示
            if (nameBanned && nameBan != null) {
                String r = nameBan.getReason();
                Date exp = nameBan.getExpiration();
                banInfo.append(" §7[名称封禁]");
                if (r != null && !r.trim().isEmpty()) {
                    sender.sendMessage("§7封禁理由: §f" + r);
                }
                if (exp != null) {
                    sender.sendMessage("§7封禁到期: §f" + DurationParser.formatExpire(exp.getTime()));
                } else {
                    sender.sendMessage("§7封禁到期: §c永久");
                }
            }
            if (ipBanned && ipBan != null) {
                String r = ipBan.getReason();
                Date exp = ipBan.getExpiration();
                banInfo.append(" §7[IP封禁]");
                if (r != null && !r.trim().isEmpty()) {
                    sender.sendMessage("§7封禁理由: §f" + r);
                }
                if (exp != null) {
                    sender.sendMessage("§7封禁到期: §f" + DurationParser.formatExpire(exp.getTime()));
                } else {
                    sender.sendMessage("§7封禁到期: §c永久");
                }
            }
            sender.sendMessage(banInfo.toString());
        } else {
            sender.sendMessage("§7封禁状态: §a正常");
        }
    }

    /** 在线玩家列表，仅限大后台/OP/插件管理员 */
    private void doWho(CommandSender sender) {
        if (!isPrivileged(sender)) {
            sender.sendMessage("§c权限不足");
            return;
        }
        StringBuilder sb = new StringBuilder();
        java.util.Collection<? extends org.bukkit.entity.Player> online =
                Bukkit.getOnlinePlayers();
        sb.append("§e在线玩家 (").append(online.size()).append("): §f");
        java.util.List<String> names = new java.util.ArrayList<>();
        for (org.bukkit.entity.Player p : online) names.add(p.getName());
        if (names.isEmpty()) sb.append("§7无");
        else sb.append(String.join(", ", names));
        sender.sendMessage(sb.toString());
    }

    /**
     * /banget 点名查询封禁：全量原生 banlist（不应用播报起点过滤，
     * 插件安装之前的历史封禁也能查到），替代原版 /banlist 一屏全量打印。
     * 用法：/banget <玩家名|IP>（自动识别）| /banget user <名> | /banget ip <IP>
     */
    @SuppressWarnings("unchecked")
    private void doBanGet(CommandSender sender, String[] args) {
        if (!isPrivileged(sender)) {
            sender.sendMessage("§c权限不足");
            return;
        }
        String kind = null;   // user / ip / null=自动识别
        String target = null;
        if (args.length == 1) {
            String a = args[0].toLowerCase();
            if (a.equals("user") || a.equals("ip")) {
                sender.sendMessage("§c请指定查询目标: /banget " + a + " <玩家名或IP>");
                return;
            }
            target = args[0];
        } else if (args.length >= 2) {
            String a = args[0].toLowerCase();
            if (!a.equals("user") && !a.equals("ip")) {
                sender.sendMessage("§c用法: /banget [user|ip] <玩家名或IP>");
                return;
            }
            kind = a;
            target = args[1];
        } else {
            sender.sendMessage("§c用法: /banget [user|ip] <玩家名或IP>");
            sender.sendMessage("§7示例: §f/banget Notch §7| §f/banget user Notch"
                    + " §7| §f/banget ip 127.0.0.1");
            return;
        }
        boolean ipMode = kind != null ? kind.equals("ip") : isIpTarget(target);

        sender.sendMessage("§8========== §e封禁查询: §f" + target
                + (ipMode ? " §7[IP]" : " §7[玩家名]") + " §8==========");
        int hits = 0;
        int expiredHits = 0;
        SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd HH:mm");
        try {
            org.bukkit.BanList bl = Bukkit.getBanList(ipMode
                    ? org.bukkit.BanList.Type.IP : org.bukkit.BanList.Type.NAME);
            // ★ 全量查询：不应用播报起点，历史封禁照查；
            // getEntries() 实际返回 Set，按 Collection 中转强转（防 ClassCastException）
            for (Object oo : (java.util.Collection<?>) bl.getEntries()) {
                org.bukkit.BanEntry e = (org.bukkit.BanEntry) oo;
                if (!banEntryMatches(e, target)) continue;
                hits++;
                Date created = e.getCreated();
                Date exp = e.getExpiration();
                boolean expired = exp != null
                        && exp.getTime() <= System.currentTimeMillis();
                if (expired) expiredHits++;
                String reason = e.getReason();
                if (reason == null || reason.trim().isEmpty()) {
                    reason = "违反服务器规则";
                }
                String src;
                try { src = e.getSource(); } catch (Throwable t) { src = null; }
                if (src == null || src.trim().isEmpty()) src = "未知";
                sender.sendMessage((expired ? "§8⌛ §f" : "§c☠ §f")
                        + target + " §7- " + reason);
                sender.sendMessage("§7  封于§f"
                        + (created != null ? df.format(created) : "未知时间")
                        + " §8| " + (expired ? "§a已过期"
                            : (exp != null ? "§7至§f" + df.format(exp) : "§c永久"))
                        + " §8| §7来源§f" + src);
            }
        } catch (Exception ex) {
            sender.sendMessage("§c查询封禁名单失败: " + ex.getMessage());
            return;
        }
        if (hits == 0) {
            sender.sendMessage("§7未查到相关封禁（全量查询，含插件安装前的历史数据）");
        } else {
            sender.sendMessage("§7共§f" + hits + "§7条记录"
                    + (expiredHits > 0
                        ? " §8(其中§f" + expiredHits + "§8条已过期)" : ""));
        }
    }

    /**
     * banget 目标匹配：getTarget() 字符串直比 + GameProfile[id=..,name=..] 兜底。
     * （NAME 型 getBanEntry(String) 新 API 已不可靠，故遍历 getEntries 自行匹配）
     */
    private boolean banEntryMatches(org.bukkit.BanEntry e, String target) {
        try {
            String t = e.getTarget();
            if (t != null && t.equalsIgnoreCase(target)) return true;
        } catch (Throwable ignored) { }
        try {
            Object bt = e.getBanTarget();
            if (bt == null) return false;
            String bs = String.valueOf(bt);
            if (bs.equalsIgnoreCase(target)) return true;
            int ni = bs.indexOf("name=");
            if (ni >= 0) {
                String nm = bs.substring(ni + 5);
                int end = nm.indexOf(']');
                if (end >= 0) nm = nm.substring(0, end);
                if (nm.equalsIgnoreCase(target)) return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private long asLong(Object o) {
        if (o == null) return 0;
        if (o instanceof Number) return ((Number) o).longValue();
        try { return Long.parseLong(String.valueOf(o)); }
        catch (NumberFormatException e) { return 0; }
    }

    // ★ 集群更新：同时唤醒所有sdf1系列插件检查更新
    private void checkAllPluginsUpdate(CommandSender sender) {
        // 1. Sdf1_login 自身
        if (updateChecker == null) {
            updateChecker = new UpdateChecker(this);
        }
        updateChecker.checkUpdate(sender);

        // 2. Sdf1_game
        try {
            org.bukkit.plugin.Plugin gamePlugin =
                    org.bukkit.Bukkit.getPluginManager().getPlugin("Sdf1_game");
            if (gamePlugin != null && gamePlugin.isEnabled()) {
                java.lang.reflect.Method m = gamePlugin.getClass().getMethod("getUpdateChecker");
                Object checker = m.invoke(gamePlugin);
                if (checker != null) {
                    java.lang.reflect.Method check = checker.getClass().getMethod("checkUpdate", CommandSender.class);
                    check.invoke(checker, sender);
                }
            }
        } catch (Exception ignored) {}

        // 3. CY_beibao
        try {
            org.bukkit.plugin.Plugin cyPlugin =
                    org.bukkit.Bukkit.getPluginManager().getPlugin("CY_beibao");
            if (cyPlugin != null && cyPlugin.isEnabled()) {
                java.lang.reflect.Method m = cyPlugin.getClass().getMethod("getUpdateChecker");
                Object checker = m.invoke(cyPlugin);
                if (checker != null) {
                    java.lang.reflect.Method check = checker.getClass().getMethod("checkUpdate", CommandSender.class);
                    check.invoke(checker, sender);
                }
            }
        } catch (Exception ignored) {}

        // 4. sdf1
        try {
            org.bukkit.plugin.Plugin sdf1Plugin =
                    org.bukkit.Bukkit.getPluginManager().getPlugin("sdf1");
            if (sdf1Plugin != null && sdf1Plugin.isEnabled()) {
                // sdf1 使用不同的更新检查方式，直接调用 /sdf1 update
                org.bukkit.Bukkit.dispatchCommand(sender, "sdf1 update");
            }
        } catch (Exception ignored) {}
    }

    private void clearPlayer(Player p) {
        p.getInventory().clear();
        p.getInventory().setArmorContents(
                new ItemStack[4]);
        p.getInventory().setExtraContents(
                new ItemStack[1]);
        p.setLevel(0);
        p.setExp(0f);
    }

    /** ★ 12-01 四步验证：判断某玩家当前 restore 状态机是否已超时（15 秒未通过）。
     *  调用方在每次 onChat 进入 pendingRestore 分支前先调本方法；超时则清状态并回执。 */
    private boolean isRestoreTimedOut(Player p) {
        RestoreState st = pendingRestore.get(p.getName());
        if (st == null) return false;
        if (System.currentTimeMillis() - st.stepStart > RESTORE_STEP_TIMEOUT_MS) {
            pendingRestore.remove(p.getName());
            p.sendMessage("§c[一键还原] §e身份验证超时（15 秒未通过），已自动取消。如需继续请重新执行 §f/mslogin restore§f。");
            getLogger().info("[mslogin-restore] 玩家 " + p.getName() + " 第 " + st.step + " 步 15 秒超时，自动取消拦截");
            return true;
        }
        return false;
    }

    /** ★ 12-01 安全：判断某玩家是否处于还原验证失败冻结期（10 分钟内拒绝发起 restore） */
    private boolean isRestoreFrozen(String playerName) {
        Long until = restoreFrozenUntil.get(playerName);
        if (until == null) return false;
        if (System.currentTimeMillis() < until) return true;
        restoreFrozenUntil.remove(playerName);
        return false;
    }

    /** ★ 12-01 安全：记录一次还原验证失败，达到上限则冻结 10 分钟 + 报警邮件/消息 */
    private void recordRestoreFailure(Player p, RestoreState st) {
        st.failCount++;
        int remaining = RESTORE_MAX_FAIL - st.failCount;
        if (st.failCount >= RESTORE_MAX_FAIL) {
            // 冻结 10 分钟
            long freezeUntil = System.currentTimeMillis() + RESTORE_FREEZE_MS;
            restoreFrozenUntil.put(p.getName(), freezeUntil);
            pendingRestore.remove(p.getName());
            getLogger().warning("[mslogin-restore] 玩家 " + p.getName() + " 还原验证失败 " + st.failCount
                    + " 次（目标=" + st.target + "），冻结 10 分钟 + 报警");
            p.sendMessage("§c§l[安全警告] §e还原身份验证连续失败 " + RESTORE_MAX_FAIL + " 次，已冻结 10 分钟。");
            // 报警：邮件给目标账号（如绑定邮箱）+ 游戏内消息（目标上线时提醒）
            alarmRestoreFailure(st.target, p.getName());
        } else {
            p.sendMessage("§c[一键还原] 验证失败（第 " + st.failCount + "/" + RESTORE_MAX_FAIL + " 次），剩余 " + remaining + " 次机会。");
        }
    }

    /** ★ 12-01 安全：还原验证失败报警——发邮件给目标账号（如绑定邮箱）+ 记录游戏内消息 */
    private void alarmRestoreFailure(String targetName, String attackerName) {
        try {
            Object emailObj = db.getField(targetName, "email");
            String email = (emailObj == null) ? "" : String.valueOf(emailObj);
            if (email != null && !email.isEmpty()) {
                EmailManager em = getEmail();
                if (em != null) {
                    String subject = "[Sdf1_login] 安全警告：装备还原验证失败";
                    String body = "玩家 " + targetName + " 的装备还原请求连续验证失败 " + RESTORE_MAX_FAIL + " 次。\n"
                            + "发起者（当前昵称）：" + attackerName + "\n"
                            + "时间：" + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
                            .format(new java.util.Date()) + "\n\n"
                            + "已冻结该发起者 10 分钟。如非本人操作，请立即修改密码并检查账号安全。";
                    Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                        boolean ok = em.sendBody(email, subject, body);
                        getLogger().info("[mslogin-restore] 报警邮件发送 " + (ok ? "成功" : "失败") + " -> " + email);
                    });
                }
            } else {
                getLogger().info("[mslogin-restore] 目标账号 " + targetName + " 未绑定邮箱，跳过报警邮件");
            }
        } catch (Exception ex) {
            getLogger().warning("[mslogin-restore] 报警邮件异常: " + ex.getMessage());
        }
        // 游戏内消息：记录到 targetPlayerMessages，目标玩家下次上线时提醒
        try {
            String msg = "§c§l[安全警告] §e有人（" + attackerName + "）尝试还原你的装备，连续验证失败 "
                    + RESTORE_MAX_FAIL + " 次，已被冻结 10 分钟。如非本人操作请立即修改密码。";
            chatFilter.pendingMessages.computeIfAbsent(targetName, k -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(msg);
            getLogger().info("[mslogin-restore] 已记录游戏内报警消息给目标玩家 " + targetName);
        } catch (Exception ex) {
            getLogger().warning("[mslogin-restore] 记录游戏内报警消息异常: " + ex.getMessage());
        }
    }

    /** ★ 12-01 四步验证：第 3 步用恢复代码兜底验证（仅当动态码失败时）。
     *  恢复代码存 twofa_recovery_codes（8 组 SHA-256 逗号拼接），匹配到即消耗（一次性）。 */
    private boolean consumeRestoreRecoveryCode(String name, String code) {
        try {
            Object rc = db.getField(name, "twofa_recovery_codes");
            String joined = (rc == null) ? "" : String.valueOf(rc);
            if (joined.isEmpty()) return false;
            String want = TwoFactorManager.sha256Hex(code);
            if (want.isEmpty()) return false;
            String[] hashes = joined.split(",");
            List<String> kept = new ArrayList<>();
            boolean hit = false;
            for (String h : hashes) {
                String t = h.trim();
                if (t.isEmpty()) continue;
                if (!hit && t.equalsIgnoreCase(want)) {
                    hit = true;
                    continue;
                }
                kept.add(t);
            }
            if (!hit) return false;
            StringBuilder sb = new StringBuilder();
            for (String k : kept) {
                if (sb.length() > 0) sb.append(',');
                sb.append(k);
            }
            db.setField(name, "twofa_recovery_codes", sb.toString());
            getLogger().info("[mslogin-restore] 玩家 " + name + " 使用恢复代码通过第 3 步验证");
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    /** ★ 12-01：判断某玩家是否正在等待 OAuth 回调收口（restore 第 4 步发起后）。
     *  WebManager OAuth verified 分支据此跳过 autoLogin（restore 流程玩家已登录，不需再 autoLogin）。 */
    public boolean isRestoreAwaitingOAuth(String playerName) {
        return restoreAwaitOAuth.containsKey(playerName);
    }

    /** ★ 12-01 四步验证：第 4 步 OAuth 成功回调收口 —— 由 WebManager.poller 在
     *  检测到 OAuth verified 后调用本方法，真正执行还原。 */
    public void finishRestoreOAuth(Player p) {
        RestoreState st = restoreAwaitOAuth.remove(p.getName());
        if (st == null) {
            // 没有等待中的还原请求（普通第三方登录而非 restore 流程）→ 静默
            return;
        }
        completeRestore(p, st.target, st.provider);
    }

    /** ★ 12-01 四步验证：四步全部通过后的收口 —— 清状态 + 真正还原 + 回执。
     *  target = 第 1 步输入的目标旧账号名，备份存在该名下，需按此名查备份再还原到当前玩家。 */
    private void completeRestore(Player p, String target, String provider) {
        getLogger().info("[mslogin-restore] 玩家 " + p.getName()
                + " 四步身份验证全部通过（目标账号=" + target
                + "，OAuth方式=" + provider + "），按目标账号备份还原背包");
        restoreInventoryFromBackup(target, p);
        p.sendMessage("§a§l一键还原背包完成§r §f已从 §e" + target + " §f的备份恢复装备。若背包为空说明没有备份记录。");
    }

    /** ★ 12-01：按指定账号名查 DB 备份，还原到当前在线玩家 p 的背包。
     *  与 restoreInventory(Player) 的区别：备份名用 targetName（旧账号），
     *  背包写回用 p（当前玩家）。用于换号还原场景。 */
    public void restoreInventoryFromBackup(String targetName, Player p) {
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            String[] backup = null;
            try {
                backup = db.loadInventoryBackup(targetName);
            } catch (Exception e) {
                getLogger().severe("[Sdf1_login] 还原背包失败(目标=" + targetName + "): " + e.getMessage());
                e.printStackTrace();
            }
            final String[] b = backup;
            Bukkit.getScheduler().runTask(this, () -> {
                try {
                    if (b != null && isValidBackup(b)) {
                        List<ItemStack> healExtras = new ArrayList<>();
                        boolean healedAny = false;
                        ItemStack[] contents = InventorySerializer.fromBase64(b[0]);
                        if (contents != null && chestCarryManager != null)
                            healedAny |= chestCarryManager.healOversizedArray(contents, healExtras);
                        if (contents != null) p.getInventory().setContents(contents);
                        if (b[1] != null && !b[1].isEmpty()) {
                            ItemStack[] armor = InventorySerializer.fromBase64(b[1]);
                            if (armor != null && chestCarryManager != null)
                                healedAny |= chestCarryManager.healOversizedArray(armor, healExtras);
                            if (armor != null) p.getInventory().setArmorContents(armor);
                        }
                        if (b[2] != null && !b[2].isEmpty()) {
                            ItemStack[] extra = InventorySerializer.fromBase64(b[2]);
                            if (extra != null && chestCarryManager != null)
                                healedAny |= chestCarryManager.healOversizedArray(extra, healExtras);
                            if (extra != null) p.getInventory().setExtraContents(extra);
                        }
                        for (ItemStack healAdd : healExtras) {
                            HashMap<Integer, ItemStack> remH = p.getInventory().addItem(healAdd);
                            if (!remH.isEmpty())
                                remH.values().forEach(x -> p.getWorld().dropItemNaturally(p.getLocation(), x));
                        }
                        if (healedAny)
                            getLogger().info("[Sdf1_login] " + targetName + " DB备份中的超大打包箱已拆分修复");
                        int lv = Integer.parseInt(b[3]);
                        if (lv > 0) p.setLevel(lv);
                        double xp = Double.parseDouble(b[4]);
                        if (xp > 0) p.setExp((float) xp);
                        getLogger().info("[Sdf1_login] 已按目标账号 " + targetName + " 备份还原玩家 " + p.getName() + " 背包");
                    } else {
                        getLogger().warning("[Sdf1_login] 目标账号 " + targetName + " 无有效备份，无法还原");
                        Bukkit.getScheduler().runTask(this, () -> {
                            if (p.isOnline())
                                p.sendMessage("§c[一键还原] 目标账号 §f" + targetName + " §c无有效备份记录，无法还原。");
                        });
                    }
                } catch (Exception e) {
                    getLogger().severe("[Sdf1_login] 还原背包失败(目标=" + targetName + "): " + e.getMessage());
                    e.printStackTrace();
                }
            });
        });
    }

    public void restoreInventory(Player p) {
        restoreInventory(p, null);
    }

    /**
     * ★ 二十二批：背包读写分离 —— DB 读挪异步线程（共享 SQLite 连接
     * 上的同步 SELECT 会与 WebManager db-worker 争锁，曾致主线程
     * 卡10秒触发 Paper watchdog 转储），背包写回（setContents 等
     * Bukkit API）仍在主线程执行。afterRestore 在恢复完成后于主线程
     * 回调，保持「先恢复背包、再发菜单雪球」的原调用顺序。
     */
    public void restoreInventory(Player p,
                                 Runnable afterRestore) {
        final String name = p.getName();
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            String[] backup = null;
            try {
                backup = db.loadInventoryBackup(name);
            } catch (Exception e) {
                getLogger().severe(
                        "[Sdf1_login] 还原背包失败: " + name);
                e.printStackTrace();
            }
            final String[] b = backup;
            Bukkit.getScheduler().runTask(this, () -> {
                try {
                    if (b != null && isValidBackup(b)) {
                        debugPrintBase64("恢复前", name, b[0]);
                        // ★ 33批二十四次修正：DB 背包备份里也可能存着旧超大打包箱
                        //（19:33:39 实锤：登录自愈清掉背包炸弹后，这里又从 DB 塞回来
                        // → container_set_slot 编码失败照样被踢）。先拆分再 setContents。
                        List<ItemStack> healExtras = new ArrayList<>();
                        boolean healedAny = false;
                        ItemStack[] contents =
                                InventorySerializer
                                        .fromBase64(b[0]);
                        if (contents != null && chestCarryManager != null)
                            healedAny |= chestCarryManager.healOversizedArray(contents, healExtras);
                        if (contents != null)
                            p.getInventory()
                                    .setContents(contents);
                        if (b[1] != null && !b[1].isEmpty()) {
                            ItemStack[] armor =
                                    InventorySerializer
                                            .fromBase64(b[1]);
                            if (armor != null && chestCarryManager != null)
                                healedAny |= chestCarryManager.healOversizedArray(armor, healExtras);
                            if (armor != null)
                                p.getInventory()
                                        .setArmorContents(
                                                armor);
                        }
                        if (b[2] != null && !b[2].isEmpty()) {
                            ItemStack[] extra =
                                    InventorySerializer
                                            .fromBase64(b[2]);
                            if (extra != null && chestCarryManager != null)
                                healedAny |= chestCarryManager.healOversizedArray(extra, healExtras);
                            if (extra != null)
                                p.getInventory()
                                        .setExtraContents(
                                                extra);
                        }
                        for (ItemStack healAdd : healExtras) {
                            HashMap<Integer, ItemStack> remH =
                                    p.getInventory().addItem(healAdd);
                            if (!remH.isEmpty())
                                remH.values().forEach(x ->
                                        p.getWorld().dropItemNaturally(p.getLocation(), x));
                        }
                        if (healedAny)
                            getLogger().info("[Sdf1_login] " + name
                                    + " DB背包备份中的超大打包箱已拆分修复");
                        int lv = Integer.parseInt(b[3]);
                        if (lv > 0) p.setLevel(lv);
                        double xp = Double.parseDouble(b[4]);
                        if (xp > 0) p.setExp((float) xp);
                        debugPrintBase64("恢复后", name,
                                InventorySerializer.toBase64(
                                        p.getInventory()
                                                .getContents()));
                        getLogger().info(
                                "[Sdf1_login] " + name
                                        + " 背包已恢复");
                    }
                } catch (Exception e) {
                    getLogger().severe(
                            "[Sdf1_login] 还原背包失败: "
                                    + name);
                    e.printStackTrace();
                } finally {
                    if (afterRestore != null) {
                        try {
                            afterRestore.run();
                        } catch (Exception e2) {
                            e2.printStackTrace();
                        }
                    }
                }
            });
        });
    }

    public void backupInventory(Player p) {
        String name = p.getName();
        int cnt = countItems(p)
                + countArmor(p)
                + countExtra(p);
        if (cnt == 0) {
            getLogger().warning(
                    "[Sdf1_login] " + name
                            + " 背包为空，跳过备份");
            return;
        }
        try {
            String invB64 =
                    InventorySerializer.toBase64(
                            p.getInventory()
                                    .getContents());
            String armorB64 =
                    InventorySerializer.toBase64(
                            p.getInventory()
                                    .getArmorContents());
            String extraB64 =
                    InventorySerializer.toBase64(
                            p.getInventory()
                                    .getExtraContents());
            db.saveInventoryBackup(name, invB64,
                    armorB64, extraB64,
                    p.getLevel(), p.getExp());
            getLogger().info(
                    "[Sdf1_login] " + name
                            + " 背包已备份 (物品:"
                            + cnt + ")");
        } catch (Exception e) {
            getLogger().severe(
                    "[Sdf1_login] 背包备份失败: "
                            + name);
            e.printStackTrace();
        }
    }

    private void hideInventory(Player p) {
        String name = p.getName();
        try {
            debugPrintBase64("清空前", name,
                    InventorySerializer.toBase64(
                            p.getInventory()
                                    .getContents()));

            // 清空背包（备份已在上次退出时保存）
            p.getInventory().clear();
            p.getInventory()
                    .setArmorContents(null);
            p.getInventory()
                    .setExtraContents(null);
            p.setLevel(0);
            p.setExp(0);

            debugPrintBase64("清空后", name,
                    InventorySerializer.toBase64(
                            p.getInventory()
                                    .getContents()));
        } catch (Exception e) {
            getLogger().severe(
                    "[Sdf1_login] hideInventory失败: "
                            + name);
            e.printStackTrace();
        }
    }

    private void hideInventoryDelayed(Player p,
                                      int attempt) {
        String name = p.getName();
        if (!p.isOnline()) return;
        if (!isFrozen(p)) return;

        // ★ 二十二批：DB 读挪异步线程（watchdog 卡点 =
        //   主线程同步 SELECT 与 db-worker 争锁），结果回主线程
        //   重查 isOnline/isFrozen 再动背包。
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            String[] existing = null;
            try {
                existing = db.loadInventoryBackup(name);
            } catch (Exception e) {
                getLogger().severe(
                        "[Sdf1_login] 加载背包备份失败: " + name);
                e.printStackTrace();
            }
            final String[] ex = existing;
            Bukkit.getScheduler().runTask(this, () -> {
                if (!p.isOnline()) return;
                if (!isFrozen(p)) return;

                // 调试打印
                debugPrintBase64("加入-加载DB", name,
                        ex != null ? ex[0] : null);

                // 无有效备份 → 跳过清空背包
                if (ex == null || !isValidBackup(ex)) {
                    getLogger().info(
                            "[Sdf1_login] " + name
                                    + " 无有效备份，"
                                    + "跳过清空背包");
                    return;
                }

                // 有有效备份 → 清空当前背包
                hideInventory(p);
            });
        });
    }

    // ===== Microsoft OAuth正版验证（Java仅开session+轮询，所有输入交web后端） =====

    /**
     * 处理正版验证命令：调用PHP后端获取授权URL，显示给玩家，启动轮询
     */
    public void handleMinecraftAuth(Player player) {
        if (webManager == null) {
            player.sendMessage("§cWeb后端未启用，无法进行正版验证");
            return;
        }
        player.sendMessage("§e正在生成正版验证链接...");
        webManager.startMinecraftAuth(player);
    }

    /**
     * 检查玩家是否已通过Microsoft OAuth验证为正版玩家
     */
    public boolean isVerifiedPremiumPlayer(String playerName) {
        return verifiedPremiumPlayers.containsKey(playerName);
    }

    /**
     * 记录玩家为已验证的正版玩家（PHP OAuth验证成功后调用）
     *
     * <p>语义：<b>只在本次服务器运行期内</b>赋予正版免登录权，重启即清空——
     * 这样即便有人侥幸拿到过一次验证窗口，重启后也必须重新走 OAuth，
     * 只有账号真正的主人才能每次都通过。
     *
     * <p>写入时<b>不看玩家是否在线</b>：网速慢、后端没及时对齐都可能错过窗口，
     * 只要 PHP 判了 verified 就照写，人不在也照写。
     */
    public void addVerifiedPremiumPlayer(String playerName, String mcUuid, String mcUsername) {
        verifiedPremiumPlayers.put(playerName, new String[]{mcUuid, mcUsername, String.valueOf(System.currentTimeMillis())});
        getLogger().info("[正版验证] 玩家 " + playerName + " 已通过Microsoft OAuth验证 (UUID: " + mcUuid + ", MCName: " + mcUsername + ")，本次运行期内免登录");
    }

    /** 2FA 管理器访问器：登录流程据此判断是否走「密码+2FA」顺序两关 */
    public TwoFactorManager getTwofa() {
        return twofa;
    }

    /**
     * 移除玩家的正版验证标记（下线时不清除，服务器重启时随内存一并清空）
     */
    public void removeVerifiedPremiumPlayer(String playerName) {
        verifiedPremiumPlayers.remove(playerName);
    }

    /**
     * 获取正版玩家的Minecraft UUID（如果已验证）
     */
    public String getVerifiedPremiumUuid(String playerName) {
        String[] data = verifiedPremiumPlayers.get(playerName);
        return data != null ? data[0] : null;
    }

    /**
     * ★ 125 续15 修复 Bug2：标记玩家被拒签删号（del 动作执行后调用）。
     * 记录精确玩家名 + 当前时间戳，isDeletedByDeny 在 30 分钟内拦截其所有自动登录。
     */
    public void markDeletedByDeny(String playerName) {
        if (playerName == null || playerName.isEmpty()) return;
        deletedByDeny.put(playerName, System.currentTimeMillis());
        // 同时清掉该玩家的内存登录态（检查点1 loggedIn / 检查点2 Web 验证记录），
        // 避免 5 分钟快速重连窗口内检查点1/2 在 autoLogin 漏斗之前就已放行。
        loggedIn.remove(playerName);
        if (webManager != null) {
            try {
                webManager.clearJavaLoginRecord(playerName);
                webManager.clearWebLoginVerified(playerName);
            } catch (Exception ignored) {}
        }
    }

    /**
     * ★ 125 续15 修复 Bug2：判断玩家是否处于"拒签删号待重新注册"状态（30 分钟窗口内）。
     * 过期自动失效，避免永久误拦合法重新注册后的玩家。
     */
    public boolean isDeletedByDeny(String playerName) {
        if (playerName == null || playerName.isEmpty()) return false;
        Long ts = deletedByDeny.get(playerName);
        if (ts == null) return false;
        if (System.currentTimeMillis() - ts > DELETED_BY_DENY_TTL_MS) {
            deletedByDeny.remove(playerName);
            return false;
        }
        return true;
    }

    public void autoLogin(Player p,
                          String registerType) {        String name = p.getName();
        // ★ 125 续15 修复 Bug2：拒签 del 删号玩家 → 所有自动登录入口（autoLogin 是唯一漏斗）统一拦下。
        //   del 已清 login.db 的 users 记录；此处再拦自动登录，迫使重进走 /reg 重新注册 + /login 登录。
        if (isDeletedByDeny(name)) {
            getLogger().info("[拒签删号] 拦截自动登录: 玩家 " + name + " 账号已被拒签删除，需重新 /reg 注册");
            if (p.isOnline()) {
                p.sendMessage("§c§l[账号已删除] §f您拒签了用户协议，账号已被删除并被踢出。");
                p.sendMessage("§f若仍需进入本服务器，请重新执行 §l/reg §f注册账号并 §l/login §f登录。");
            }
            return;
        }
        // ★ IP风控双验证进行中：所有自动登录入口统一拦下，
        //   必须「/login 密码 + /2fa code」两步全过才解冻恢复背包（单一未通过不放行）
        if (twofa != null && twofa.isDualVerify(p)) {
            getLogger().info("[双重验证] 拦截自动登录: 玩家 " + name + " 仍需完成「密码 + 2FA」两关");
            if (p.isOnline()) {
                p.sendMessage("§c§l[双重验证] §fIP风控未解除：请先 §f/login <密码> §7，再 §f/2fa code <动态码|恢复代码>");
            }
            return;
        }
        String ip = getPlayerIP(p);
        String uuid =
                p.getUniqueId().toString();
        String defaultPwd = "123456aA";

        if (!db.userExists(name)) {
            if (config.maxAccountsPerIP > 0
                    && ip != null
                    && !ipGroup.canRegister(ip)) {
                p.kickPlayer(
                        buildIPKickMessage(p, ip));
                return;
            }
            if (!"manual".equals(
                    config.approvalMode)) {
                AccountRequestManager.Request req =
                        accountRequest.createRequest(
                                name, name, ip);
                if (req != null) {
                    p.kickPlayer(
                            config.msg("need_approval")
                                    .replace("{id}",
                                            String.valueOf(
                                                    req.id)));
                    return;
                }
            }
            String salt =
                    PasswordUtils.generateSalt();
            String hash = PasswordUtils.hash(
                    defaultPwd, salt);
            db.createUser(name, hash, salt);
            db.setField(name,
                    "premium_uuid", uuid);
            db.setField(name,
                    "register_ip", ip);
            db.setField(name,
                    "register_type", registerType);
            db.recordIP(name, ip);
        }

        loggedIn.add(name);
        // ★ 记录Java手动登录：5分钟内重连可直接放行（检查点1）
        if (webManager != null) {
            webManager.recordJavaLogin(name, ip);
        }
        p.setAllowFlight(false);
        p.setFlying(false);


        db.setLoggedIn(name, true);
        db.setField(name,
                "last_login_time",
                System.currentTimeMillis());
        db.setField(name,
                "last_online_check",
                System.currentTimeMillis());
        db.recordIP(name, ip);
        joinTime.remove(p.getUniqueId());
        recordIPLogin(p);

        // ★ 立即同步在线状态到PHP（异步，避免阻塞主线程）
        if (webManager != null) {
            Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                try {
                    webManager.syncOnlinePlayers();
                } catch (Exception e) {
                    getLogger().warning("[Web通信] 异步syncOnlinePlayers异常: " + e.getMessage());
                }
            });
        }

        // 只在有有效备份时恢复（菜单雪球延后到恢复完成回调，
        //   保持「先恢复背包、再发菜单雪球」原顺序）
        restoreInventory(p, () -> giveMenuSnowball(p));
        p.sendMessage("§a[Sdf1_login] §f您已自动登录！");
        // ★ 第三方绑定提示：登录后告知玩家可用 /mslogin 绑定微软/GitHub/Gitee 账户
        p.sendMessage("§7[提示] §f/mslogin §7可绑定 §a微软§7/§aGitHub§7/§aGitee§7/§aDiscord§7/§aGitLab §7账户，换设备一键还原装备");
        if (welcome != null) welcome.onLogin(p);
        // ★ 未绑定邮箱：登录后提示（聊天 + actionbar 15秒）
        remindEmailBindIfNeeded(p);
        activateBeibao(p);
        pushPendingAlerts(p);

        // ★ 玩家上线时恢复区域效果
        AreaProtection areaProt = getAreaProtection();
        if (areaProt != null) {
            areaProt.onPlayerJoin(p);
        }

        // ★ 第64批：每日登录自动恢复信誉积分
        if (creditManager != null) {
            creditManager.tryDailyLoginRestore(p);
        }

        // ★ 豁免规则：第三方 OAuth 授权成功 → 按配置免人机验证
        //   （人机验证/验证码题库.md → 豁免规则.oauth授权成功，内部自行判断类型与开关）
        if (chatFilter != null) {
            chatFilter.exemptAfterOAuth(name, registerType);
        }

    }

    /**
     * Web端密码验证入口
     * PHP后端只做消息转发，密码校验必须在Java本地完成（login.db）
     */
    public String handleWebPasswordVerify(String playerName, String password) {
        getLogger().info("[Web密码验证] 开始验证 player=" + playerName + " pwdLen=" + (password != null ? password.length() : 0));
        if (db.userExists(playerName)) {
            getLogger().info("[Web密码验证] 玩家存在，获取盐值");
            String salt = (String) db.getField(playerName, "password_salt");
            String storedHash = (String) db.getField(playerName, "password_hash");
            getLogger().info("[Web密码验证] DB中存储的hash=" + storedHash + " salt=" + salt);
            if (salt != null) {
                getLogger().info("[Web密码验证] 盐值获取成功，saltLen=" + salt.length());
                String hash = PasswordUtils.hash(password, salt);
                getLogger().info("[Web密码验证] 计算hash=" + hash + "  存储hash=" + storedHash + " 是否匹配=" + hash.equals(storedHash));
                // ★ 与 /login 保持一致：先查主密码，再查临时密码
                String pwdResult = db.checkPasswordWithFallback(playerName, hash);
                if (pwdResult != null) {
                    if ("main".equals(pwdResult)) {
                        getLogger().info("[Web密码验证] ★ 主密码验证成功");
                    } else {
                        getLogger().info("[Web密码验证] ★ 临时密码验证成功");
                    }
                    return "\"success\"";
                }
                getLogger().info("[Web密码验证] 临时密码也不匹配，密码验证失败");
            } else {
                getLogger().warning("[Web密码验证] 盐值为null!");
            }
        } else {
            getLogger().warning("[Web密码验证] 玩家不存在: " + playerName);
            return "\"not_registered\"";
        }
        return "\"failed\"";
    }

    /**
     * 处理Web登录确认（Token验证通过后的自动登录）
     */
    public boolean handleWebLoginConfirmation(String playerName) {
        Player p = Bukkit.getPlayer(playerName);
        if (p != null && p.isOnline()) {
            autoLogin(p, "web_token");
            return true;
        }
        return false;
    }

    private void activateBeibao(Player p) {
        try {
            org.bukkit.plugin.Plugin cy =
                    Bukkit.getPluginManager()
                            .getPlugin("CY_beibao");
            if (cy != null && cy.isEnabled())
                cy.getClass().getMethod(
                                "onSdf1Activation",
                                String.class,
                                int.class, int.class)
                        .invoke(cy, p.getName(),
                                0, 0);
        } catch (Exception ignored) {
        }
    }

    public void triggerSecurityAlert(Player player,
                                     String suspiciousIP) {
        String name = player.getName();
        db.recordSecurityAlert(name, suspiciousIP);
        Bukkit.broadcastMessage(
                "§c§l[安全警告] §e" + name
                        + " §f账号疑似遭到 §c"
                        + suspiciousIP
                        + " §f的盗号尝试");
        String emailAddr =
                (String) db.getField(name, "email");
        if (emailAddr != null
                && !emailAddr.isEmpty()) {
            String body = "玩家 " + name
                    + "：\n您的账号在 "
                    + new java.text.SimpleDateFormat(
                    "yyyy-MM-dd HH:mm:ss")
                    .format(new java.util.Date())
                    + " 疑似遭到 IP: "
                    + suspiciousIP
                    + " 的盗号尝试。\n"
                    + "建议立即修改密码。";
            final String to = emailAddr;
            final String finalBody = body;
            Bukkit.getScheduler()
                    .runTaskAsynchronously(this,
                            () -> email
                                    .sendTempPassword(
                                            to, name,
                                            finalBody));
        }
    }

    public void pushPendingAlerts(Player p) {
        String name = p.getName();
        List<Map<String, Object>> alerts =
                db.getUnnotifiedAlerts(name);
        if (alerts.isEmpty()) return;
        p.sendMessage("§c§l========== 安全报警 ==========");
        for (Map<String, Object> alert : alerts) {
            p.sendMessage("§e时间: §f"
                    + alert.get("alert_date"));
            p.sendMessage("§e可疑IP: §c"
                    + alert.get("alert_ip"));
            db.markAlertNotified(
                    ((Number) alert.get("id"))
                            .intValue());
        }
        p.sendMessage(
                "§c建议使用 §e/sdf1_login pw §c修改密码");
        p.sendMessage(
                "§c§l==================================");
    }

    public void handleReset(Player p) {
        loginMgr.handleReset(p);
    }

    public boolean dailySign(Player p) {
        if (checkIn.isCheckedInToday(p.getName()))
            return false;
        p.sendMessage(checkIn.checkIn(p));
        invite.onInviteeCheckIn(p.getName());
        return true;
    }

    public void openTaskPanel(Player p) {
        Inventory g = Bukkit.createInventory(
                null, 27, "§6§l任务面板");
        ItemStack gl = new ItemStack(
                Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta glm = gl.getItemMeta();
        if (glm != null) {
            glm.setDisplayName(" ");
            gl.setItemMeta(glm);
        }
        for (int i = 0; i < 27; i++)
            g.setItem(i, gl);

        // 打卡按钮（独立，slot 11）
        g.setItem(11, mkItem(Material.COMPASS,
                "§b§l群系打卡",
                "§7在不同群系打卡完成任务",
                "§7打卡范围: 32格去重"));

        // 新人任务（slot 15）
        g.setItem(15, mkItem(Material.BOOK,
                "§e新人任务",
                "§7完成新手阶段获取奖励"));

        // 返回
        g.setItem(22, mkItem(Material.ARROW,
                "§7返回"));

        p.openInventory(g);
    }

    public void openAccountRequestPanel(Player p) {
        Inventory g = Bukkit.createInventory(
                null, 27, "§e§l账号请求");
        ItemStack gl = new ItemStack(
                Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta glm = gl.getItemMeta();
        if (glm != null) {
            glm.setDisplayName(" ");
            gl.setItemMeta(glm);
        }
        for (int i = 0; i < 27; i++)
            g.setItem(i, gl);
        g.setItem(10, mkItem(Material.BARRIER,
                "§c申请删除账号",
                "§7申请删除自己名下的账号"));
        g.setItem(13, mkItem(Material.PAPER,
                "§6提交工单",
                "§7提交bug反馈、求助、举报等"));
        g.setItem(16, mkItem(Material.REDSTONE,
                "§e找回密码",
                "§7通过邮箱找回密码"));
        g.setItem(22, mkItem(Material.ARROW,
                "§7返回"));
        p.openInventory(g);
    }

    private void playSuccessSound(Player p) {
        p.playSound(p.getLocation(),
                Sound.BLOCK_NOTE_BLOCK_CHIME,
                1.0f, 0.79f);
        p.playSound(p.getLocation(),
                Sound.BLOCK_NOTE_BLOCK_BASS,
                1.0f, 0.79f);
        p.playSound(p.getLocation(),
                Sound.BLOCK_NOTE_BLOCK_PLING,
                1.0f, 0.79f);
    }

    private int countItems(Player p) {
        int c = 0;
        for (ItemStack it : p.getInventory()
                .getContents())
            if (it != null && it.getType()
                    != Material.AIR) c++;
        return c;
    }

    private int countArmor(Player p) {
        int c = 0;
        for (ItemStack it : p.getInventory()
                .getArmorContents())
            if (it != null && it.getType()
                    != Material.AIR) c++;
        return c;
    }

    private int countExtra(Player p) {
        int c = 0;
        for (ItemStack it : p.getInventory()
                .getExtraContents())
            if (it != null && it.getType()
                    != Material.AIR) c++;
        return c;
    }

    /**
     * 检查备份是否有效（包含非雪球的真实物品）
     */
    public boolean isValidBackup(String[] backup) {
        if (backup == null
                || backup[0] == null
                || backup[0].isEmpty()) {
            return false;
        }
        try {
            ItemStack[] items =
                    InventorySerializer
                            .fromBase64(backup[0]);
            if (items == null) return false;
            for (ItemStack item : items) {
                if (item == null
                        || item.getType()
                        == Material.AIR)
                    continue;
                if (isMenuSnowball(item))
                    continue;
                if (isTreasureItem(item))
                    continue; // Sdf1_game宝箱物品不计入
                return true;
            }
        } catch (Exception e) {
            return false;
        }
        return false;
    }

    /**
     * 控制台打印 base64 前10位
     */
    private void debugPrintBase64(String label,
                                  String name, String base64) {
        if (base64 == null || base64.isEmpty()) {
            getLogger().info(
                    "[BACKUP_DEBUG] " + label
                            + " " + name
                            + ": <empty>");
            return;
        }
        String preview =
                base64.length() > 10
                        ? base64.substring(0, 10)
                        : base64;
        getLogger().info(
                "[BACKUP_DEBUG] " + label + " "
                        + name + ": " + preview);
    }

    private ItemStack mkItem(Material mat,
                             String name, String... lore) {
        ItemStack it = new ItemStack(mat);
        ItemMeta im = it.getItemMeta();
        if (im != null) {
            im.setDisplayName(name);
            if (lore.length > 0) {
                List<String> list =
                        new ArrayList<>();
                for (String l : lore)
                    if (!l.isEmpty()) list.add(l);
                if (!list.isEmpty())
                    im.setLore(list);
            }
            it.setItemMeta(im);
        }
        return it;
    }

    private String buildIPKickMessage(Player p,
                                      String ip) {
        List<Map<String, Object>> accounts =
                db.getAccountDetailsByIP(ip);
        StringBuilder sb = new StringBuilder();
        sb.append("§c§l======== IP注册已满 ========\n");
        sb.append("§e您的IP §f").append(ip)
                .append(" §e下已注册 §f")
                .append(accounts.size())
                .append(" §e个账号：\n");
        java.text.SimpleDateFormat sdf =
                new java.text.SimpleDateFormat(
                        "yyyy-MM-dd HH:mm");
        int idx = 1;
        for (Map<String, Object> acc : accounts) {
            long regTime = ((Number) acc.get(
                    "register_time")).longValue();
            String dateStr = regTime > 0
                    ? sdf.format(new java.util.Date(
                    regTime))
                    : "未知";
            sb.append("§7").append(idx)
                    .append(". §f")
                    .append(acc.get("player_name"))
                    .append(" §7注册于: §e")
                    .append(dateStr).append("\n");
            idx++;
        }
        sb.append("§7-----------------------------\n");
        sb.append("§e请使用已有账号登录\n");
        sb.append("§e登录后输入 §f/oa §e提交工单\n");
        sb.append("§c§l============================");
        return sb.toString();
    }

    /**
     * 读取备份，返回物品名预览
     * @param tableType "login" 查 inventory_backups，其他查 inv_backup_auto
     */
    private String getBackupItemPreview(
            int backupId, String tableType) {
        try {
            String[] backup = "login".equals(tableType)
                    ? db.getLoginBackupById(backupId)
                    : db.getInventoryBackupById(backupId);
            if (backup == null
                    || backup[0] == null
                    || backup[0].isEmpty())
                return "§7空";
            ItemStack[] items =
                    InventorySerializer
                            .fromBase64(
                                    backup[0]);
            if (items == null)
                return "§7空";
            Map<String, Integer> counts =
                    new LinkedHashMap<>();
            for (ItemStack it : items) {
                if (it == null
                        || it.getType()
                        == Material.AIR)
                    continue;
                String name = translateMaterial(
                        it.getType().name());
                counts.merge(name,
                        it.getAmount(),
                        Integer::sum);
            }
            if (counts.isEmpty())
                return "§7空";
            StringBuilder sb =
                    new StringBuilder();
            int shown = 0;
            for (Map.Entry<String, Integer> en
                    : counts.entrySet()) {
                if (shown >= 5) {
                    sb.append(" §7...");
                    break;
                }
                if (shown > 0)
                    sb.append("§7, ");
                sb.append("§f").append(en.getKey())
                        .append("§7x")
                        .append(en.getValue());
                shown++;
            }
            return sb.toString();
        } catch (Exception e) {
            return "§7解析失败";
        }
    }

    private String translateMaterial(String name) {
        if (name == null || name.isEmpty()) return "";
        // 优先走官方 zh_cn.json 翻译；机翻兜底（与领地方块记录系统一致）
        return MaterialTranslator.translate(name);
    }

    // ===== 非法URL/非法域名用户名拦截（最高优先级） =====
    private final Set<String> illegalNameKickedPlayers = ConcurrentHashMap.newKeySet();

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {

        Player p = e.getPlayer();
        String name = p.getName();
        String ip = getPlayerIP(p);
        // ★ 第57批：插件管理员登录 → CLI 通知待确认的封禁缺口
        if (webManager != null && webManager.hasBanPending() && isAdmin(p)) {
            p.sendMessage(net.kyori.adventure.text.Component.text()
                    .append(net.kyori.adventure.text.Component.text("§c§l[封禁-缺口] §f检测到 "))
                    .append(net.kyori.adventure.text.Component.text(String.valueOf(webManager.getBanPendingCount()))
                            .color(net.kyori.adventure.text.format.NamedTextColor.RED))
                    .append(net.kyori.adventure.text.Component.text(" 条封禁数据缺口待确认"))
                    .build());
            p.sendMessage(net.kyori.adventure.text.Component.text()
                    .append(net.kyori.adventure.text.Component.text("§a[点击拉回封禁] §7").clickEvent(
                            net.kyori.adventure.text.event.ClickEvent.runCommand("/sdf1_login confirm ban")))
                    .append(net.kyori.adventure.text.Component.text("§7= /sdf1_login confirm ban"))
                    .build());
            p.sendMessage(net.kyori.adventure.text.Component.text()
                    .append(net.kyori.adventure.text.Component.text("§c[点击确认解封] §7").clickEvent(
                            net.kyori.adventure.text.event.ClickEvent.runCommand("/sdf1_login cancel ban")))
                    .append(net.kyori.adventure.text.Component.text("§7= /sdf1_login cancel ban"))
                    .build());
        }

        // ===== 公告计分板（第35批）=====
        // 延后 1 秒：避免与登录/权限流程抢计分板
        // （applyTo 内部自带 PVP 区域/竞技场避让，这里不再重复判定）
        if (announcementBoard != null) {
            final Player ap = p;
            getServer().getScheduler()
                    .runTaskLater(this, () -> {
                        if (ap.isOnline()) {
                            announcementBoard.applyTo(ap);
                        }
                    }, 20L);
        }

        // ===== ★ 第64批修复（#334）：每日登录恢复信誉积分 =====
        // tryDailyLoginRestore 只在 autoLogin() 里调用，但以下路径会绕过它：
        //   1. 双验证（IP风控两关）早退：autoLogin 第2513行 return，永不到第2610行
        //   2. 手动 /login 登录：不经过 autoLogin
        // 修复：在 onJoin 入口就排一个延迟任务，所有路径都覆盖
        // 幂等保护：tryDailyLoginRestore 内部有 lastRestoreDate 当日去重
        if (creditManager != null) {
            final Player restorePlayer = p;
            getServer().getScheduler()
                    .runTaskLater(this, () -> {
                        if (restorePlayer.isOnline()) {
                            creditManager.tryDailyLoginRestore(restorePlayer);
                        }
                    }, 100L); // 100 tick = 5秒，等登录流程稳定后触发
        }

        // ===== 风控封禁检查：密码错误阈值封禁期间拒绝加入 =====
        if (riskControl != null && riskControl.isBanned(name)) {
            int remaining = riskControl.getBanRemainingSeconds(name);
            e.setJoinMessage(null);
            p.kickPlayer(
                    "§c§l[安全风控] §f密码错误次数过多，"
                            + "账号已被临时封禁 §e" + remaining
                            + " §f秒\n"
                            + "§7请等待封禁到期后重试");
            return;
        }

        // ===== 125 续15l-3 通配封禁检查：ban steve_* 记录后，玩家进入先匹配则退回 =====
        if (wildcardBanManager != null && wildcardBanManager.isWildcardBanned(p)) {
            e.setJoinMessage(null);
            p.kickPlayer("§c§l[用户协议] §f您已拒签用户协议，无法进入服务器。\n"
                    + "§7如有疑问请联系管理员。");
            getLogger().info("[通配封禁] 玩家 " + name + " 命中通配封禁，已被退回");
            return;
        }

        // ===== 非法URL/非法域名用户名拦截（最高优先级） =====
        if (chatFilter != null && chatFilter.isEnabled()) {
            // 每次玩家加入时热重载非法域名后缀（支持热更新）
            chatFilter.loadIllegalDomains();
            
            // 注意：不使用extractUrls检测用户名！URL_PATTERN的下划线分隔模式会误匹配
            // 合法MC用户名(如Wings_of_Ashes)，仅用containsIllegalDomain检测非法域名后缀
            boolean isIllegalDomain = chatFilter.containsIllegalDomain(name);
            if (isIllegalDomain) {
                e.setJoinMessage(null); // 抑制加入消息
                p.kickPlayer("§c§l禁止使用含非法域名的名称\n§7请修改您的游戏名称后再加入");
                illegalNameKickedPlayers.add(name); // 记录以便抑制退出消息
                getLogger().warning("[安全] 玩家 " + name + " 因名称含非法域名被踢出 (domain=true)");
                return;
            }
        }

        // ===== 注册封顶限制：IP已达上限且当前玩家非已注册账号，拒绝加入 =====
        if (ipGroup != null) {
            String playerIp = getPlayerIP(p);
            if (playerIp != null && !playerIp.isEmpty()) {
                if (!ipGroup.canRegister(playerIp)) {
                    List<String> accounts = ipGroup.getAccounts(playerIp);
                    if (!accounts.contains(name)) {
                        e.setJoinMessage(null);
                        p.kickPlayer("§c§l[注册限制] §f该IP下注册的账号数量已达上限"
                                + " §e" + ipGroup.getMaxAccounts() + " §f个\n"
                                + "§7请联系管理员或使用已有账号登录");
                        return;
                    }
                }
            }
        }

        // ===== 竞技场/测试场断线重进防绕过：上线若仍在竞技场/测试场，强制离场遣返出生点 =====
        // 防止玩家在竞技场退出重进，让系统回收公平装备、发放自己背包装备从而绕过公平限制
        if (pvPArenaManager != null) {
            World arenaW = pvPArenaManager.getPVPWorld();
            boolean inArena = (arenaW != null && p.getWorld().equals(arenaW))
                    || pvPArenaManager.isInPVPArena(name);
            if (!inArena && db != null) {
                // 兜底：断线时未还原的竞技场背包备份仍存在（说明上次在竞技场掉线）
                try {
                    if (db.getPvpInventoryBackup(name) != null) inArena = true;
                } catch (Exception ignore) {}
            }
            if (inArena) {
                pvPArenaManager.forceLeaveArena(p, false);
                World main = Bukkit.getWorlds().get(0);
                if (main != null) p.teleport(main.getSpawnLocation());
                p.sendMessage("§e§l[PVP] 检测到你上次在竞技场掉线，已遣返主世界并恢复背包");
            }
        }
        if (pvpTestManager != null
                && p.getWorld().getName().equals(PVPTestManager.PVP_TEST_WORLD_NAME)
                && !pvpTestManager.isInTest(p)) {
            // 掉线重进落在测试场世界但状态已清：直接遣返主世界（背包已在断线时还原）
            World main = Bukkit.getWorlds().get(0);
            if (main != null) p.teleport(main.getSpawnLocation());
            p.sendMessage("§e§l[PVP测试] 检测到你上次在测试场掉线，已遣返主世界");
        }

        // ===== 异地登录检测：异步通知PHP比较IP归属并发提醒邮件 =====
        if (webManager != null && ip != null
                && !ip.isEmpty()) {
            final String alertName = name;
            final String alertIp = ip;
            new BukkitRunnable() {
                @Override
                public void run() {
                    webManager.reportLoginLocation(
                            alertName, alertIp);
                }
            }.runTaskAsynchronously(this);
        }

        // ★ 传送联动：登录阶段自动开启接受传送（基岩版玩家跳过）
        if (teleportMgr != null) {
            teleportMgr.onPlayerLogin(p);
        }

        // ★ 用户组到期检查：登录时自动移除过期用户组
        if (userGroupManager != null) {
            List<String> expiredGroups = userGroupManager.checkAndRemoveExpiredForPlayer(p.getName());
            if (!expiredGroups.isEmpty()) {
                p.sendMessage("§c以下用户组已过期并自动移除: §e" + String.join("§c, §e", expiredGroups));
                p.sendMessage("§7使用 §e/group buy <组名> §7重新购买");
            }

            // ★ 到期提醒：10分钟内到期的用户组
            List<Map<String, Object>> expiring = userGroupManager.getExpiringGroups();
            for (Map<String, Object> g : expiring) {
                String group = (String) g.get("group");
                long expiry = (long) g.get("expiry");
                if (p.getName().equalsIgnoreCase((String) g.get("player"))) {
                    long remaining = expiry - System.currentTimeMillis();
                    if (remaining > 0) {
                        UserGroupManager.UserGroupConfig cfg = userGroupManager.getGroupConfig(group);
                        String displayName = cfg != null && !cfg.displayName.isEmpty() ? cfg.displayName : group;
                        int minutes = (int) (remaining / 60000);
                        p.sendMessage("§e§l提醒: §f用户组 §e" + displayName + " §f将在 §c" + minutes + " 分钟 §f后到期！");
                        if (cfg != null && cfg.autoRenew && cfg.renewPrice > 0) {
                            p.sendMessage("§7已开启自动续费，到期时将自动扣费 §e" + cfg.renewPrice + " 张债券");
                        } else {
                            p.sendMessage("§7使用 §e/group renew " + group + " §7手动续费");
                        }
                    }
                }
            }
        }

        // ★ 玩家加入时立即允许登录轮询（不等全量同步完成）
        if (webManager != null) {
            webManager.allowLoginPolling = true;
        }

        // ===== 快速重连三层检查（严格按流程图） =====
        
        // ===== IP风控基准：当前IP vs 该玩家上次登录IP =====
        // 记录点IP（本运行期Java登录记录，最准）优先，其次 DB last_login_ip / last_oauth_ip 兜底
        String riskRefIP = (webManager != null) ? webManager.getJavaLoginRecordIp(name) : null;
        if (riskRefIP == null || riskRefIP.isEmpty()) {
            Object refObj = db.getField(name, "last_login_ip");
            if (refObj != null && !String.valueOf(refObj).isEmpty()) {
                riskRefIP = String.valueOf(refObj);
            }
        }
        if (riskRefIP == null || riskRefIP.isEmpty()) {
            Object refObj = db.getField(name, "last_oauth_ip");
            if (refObj != null && !String.valueOf(refObj).isEmpty()) {
                riskRefIP = String.valueOf(refObj);
            }
        }
        boolean riskIpChanged = ip != null && riskRefIP != null
                && !riskRefIP.isEmpty() && !ip.equals(riskRefIP);
        // ★ 最基础防护：已绑定二次验证 + IP变更 → 强制「密码 + 2FA」顺序两关；
        //   未绑定二次验证的玩家不在此拦截，维持原有「记录点时效内自动登录」逻辑
        boolean riskDualRequired = riskIpChanged && twofa != null
                && db.userExists(name) && twofa.isEnabled(name);
        if (riskDualRequired && !twofa.isDualVerify(p)) {
            getLogger().warning("[IP风控] 玩家 " + name + " 登录IP变更（上次: " + riskRefIP
                    + "，当前: " + ip + "）且已绑定二次验证 → 强制双重验证");
            twofa.markDualVerify(p, ip);
            p.sendMessage("§c§l[安全风控] §f检测到登录 IP 与上次不同，需完成双重验证");
            p.sendMessage("§7上次IP: §e" + riskRefIP);
            p.sendMessage("§7当前IP: §e" + ip);
            p.sendMessage("§7第一步 §f/login <密码> §7→ 第二步 §f/2fa code <动态码|恢复代码> §7，两步全过才解冻+恢复背包");
        }

        // ★ 检查点1：检查玩家是否有Java手动登录记录
        // 优先检查loggedIn（当前在线），再检查javaLoginRecords（5分钟内重连有效）
        boolean hasJavaLogin = loggedIn.contains(name) || (webManager != null && webManager.isJavaLoginRecorded(name));
        if (hasJavaLogin) {
            if (riskDualRequired) {
                // ★ IP已变更且绑定2FA：5分钟记录点不再直接放行，转入「密码 + 2FA」顺序两关
                getLogger().info("[Web登录] 检查点1拦截: 玩家 " + name
                        + " 有Java登录记录，但IP已变更且绑定2FA → 强制双重验证");
            } else {
                getLogger().info("[Web登录] 检查点1通过: 玩家 " + name + " 有Java登录记录，自动登录");
                autoLogin(p, "java_reconnect");
                return;  // 检查点1通过 → 直接放行
            }
        } else {
            getLogger().info("[Web登录] 检查点1失败: 玩家 " + name + " 无Java登录记录");
        }
        
        // 辅助操作：生成Web Token + 同步PHP注册数据
        if (webManager != null) {
            webManager.autoGenerateWebLoginToken(p);
            if (!db.userExists(name)) {
                webManager.syncUserOnJoin(name);
            }
            // 第47批：进服静默同步网页端 2FA 绑定状态（登录风控 isEnabled 读到同步后结果）
            if (twofa != null) {
                twofa.syncOnJoin(name);
            }
        }
        
        // ★ 同IP判断：只作为开启自动登录验证的钥匙，不作为自动登录依据
        boolean sameIP = canAutoLogin(p);
        if (!sameIP) {
            // 不同IP → 跳过检查点2，直接强制密码验证
            getLogger().info("[Web登录] 同IP检查: 玩家 " + name + " IP不同，跳过快速重连验证");
            // ★ 2FA联动：IP变更 + 已绑定二次验证 → 进入「密码 + 2FA」顺序两关（正版玩家由检查点0统一判定）
            if (twofa != null && db.userExists(name)
                    && !isVerifiedPremiumPlayer(name)
                    && twofa.isEnabled(name)
                    && !twofa.isDualVerify(p)) {
                // ★ IP风控双验证（强制顺序两关）：第一步 /login，第二步 /2fa code
                twofa.markDualVerify(p, getPlayerIP(p));
                p.sendMessage("§c§l[安全风控] §f检测到登录 IP 与上次不同，需完成双重验证");
                p.sendMessage("§7第一步 §f/login <密码> §7→ 第二步 §f/2fa code <动态码|恢复代码>");
                p.sendMessage("§c两步全部通过才会解冻并恢复背包（只过一步不放行）");
            }
        } else {
            getLogger().info("[Web登录] 同IP检查: 玩家 " + name + " IP相同，允许快速重连验证");
        }
        
        // ★ 检查点2：只有同IP才检查服务器内存中是否有该玩家来自PHP的验证请求
        // ★ IP变更+已绑2FA 的玩家即使有PHP验证记录也不放行（密码类验证不能替代二次验证）
        if (!riskDualRequired && sameIP && webManager != null && webManager.isWebLoginVerified(name)) {
            getLogger().info("[Web登录] 检查点2通过: 玩家 " + name + " 同IP且内存中有PHP验证记录，自动登录");
            webManager.clearWebLoginVerified(name);
            autoLogin(p, "web_password");
            return;  // 检查点2通过 → 直接放行，不继续后面流程
        } else {
            if (sameIP) {
                getLogger().info("[Web登录] 检查点2失败: 玩家 " + name + " 同IP但内存中无PHP验证记录");
            }
        }
        
        // ★ 检查点3：上述2路验证都失败 → 强制重新验证密码（走正常登录流程）
        getLogger().info("[Web登录] 检查点3: 上述2路验证都失败，强制重新验证密码");
        afk.remove(p.getUniqueId());
        afk.recordAction(p.getUniqueId());
        hideInventoryDelayed(p, 0);
        // ★ 资源包：只发送一次，延迟3秒确保客户端就绪
        if (radio != null) {
            final Player jp = p;
            Bukkit.getScheduler().runTaskLater(
                    this, () -> {
                        if (jp.isOnline()) {
                            radio.sendResourcePack(jp);
                        }
                    }, 60L);
        }



        // ===== 登录连续天数更新（基于上线，非签到） =====
        if (db.userExists(name)) {
            String today = new java.text.SimpleDateFormat(
                    "yyyy-MM-dd").format(new java.util.Date());
            Object lastLoginObj = db.getField(name, "last_login_date");
            String lastLoginDate = lastLoginObj != null ? lastLoginObj.toString() : "";
            Object streakObj = db.getField(name, "login_streak");
            int loginStreak = streakObj instanceof Number ? ((Number) streakObj).intValue() : 0;

            if (!lastLoginDate.isEmpty() && !lastLoginDate.equals(today)) {
                try {
                    java.util.Date lastD = new java.text.SimpleDateFormat("yyyy-MM-dd").parse(lastLoginDate);
                    java.util.Date todayD = new java.text.SimpleDateFormat("yyyy-MM-dd").parse(today);
                    long diff = todayD.getTime() - lastD.getTime();
                    if (diff > 86400000L * 2) {
                        loginStreak = 1;
                    } else if (diff > 86400000L) {
                        loginStreak++;
                    }
                } catch (Exception ignored) {}
            } else if (lastLoginDate.isEmpty()) {
                loginStreak = 1;
            }
            db.setField(name, "login_streak", loginStreak);
            db.setField(name, "last_login_date", today);
        }

        // ★ 15m44z：第三方凭证自动匹配（进服时按玩家自己名下的 ms/gh 凭证
        //   反查库内已有玩家，命中则按凭证还原那个玩家的背包给当前昵称）。
        //   非强制正版：第三方登录（github/gitee）验证成功的玩家，
        //   即使不是 Minecraft 正版账号也能进服。
        String matchedByCredential = null;
        if (db.userExists(name)) {
            String msAccount = (String) db.getField(name, "ms_account");
            String ghAccount = (String) db.getField(name, "gh_account");
            String msEmail = (String) db.getField(name, "ms_email");
            String ghEmail = (String) db.getField(name, "gh_email");
            String giteeAccount = (String) db.getField(name, "gitee_account");
            String giteeEmail = (String) db.getField(name, "gitee_email");
            matchedByCredential = db.findPlayerByThirdPartyCredential(
                    msAccount, ghAccount, msEmail, ghEmail, giteeAccount, giteeEmail);
            if (matchedByCredential != null
                    && !matchedByCredential.equals(name)) {
                getLogger().info("[第三方登录] 凭证匹配命中: 玩家 " + name
                        + " -> 库内已有玩家 " + matchedByCredential
                        + "（按凭证还原该玩家背包）");
            }
        }
        // ★ 12-01 安全修复：按凭证匹配命中已有玩家 → 不 autoLogin（防"进服即登录拿装备"），
        //   不自动还原背包。强制玩家先手动登录（/login 密码），再走 /mslogin restore 四步验证。
        //   凭证匹配只用于"认号不认人"的身份关联，不等于身份已验证。
        if (matchedByCredential != null
                && !matchedByCredential.equals(name)) {
            String targetName = matchedByCredential;
            // 当前昵称不存在 → 创建新账号并挂上目标玩家的第三方凭证
            if (!db.userExists(name)) {
                String defaultPwd = "123456aA";
                String salt = PasswordUtils.generateSalt();
                String hash = PasswordUtils.hash(defaultPwd, salt);
                db.createUser(name, hash, salt);
                db.setField(name, "premium_uuid", p.getUniqueId().toString());
                db.setField(name, "register_ip", getPlayerIP(p));
                db.setField(name, "register_type", "thirdparty_match");
                db.recordIP(name, getPlayerIP(p));
            }
            // 把目标玩家的第三方凭证挂到当前昵称下（让下次进服仍能匹配）
            String tMs = (String) db.getField(targetName, "ms_account");
            String tMsE = (String) db.getField(targetName, "ms_email");
            String tGh = (String) db.getField(targetName, "gh_account");
            String tGhE = (String) db.getField(targetName, "gh_email");
            if (tMs != null && !tMs.isEmpty()) {
                db.setMsAccount(name, tMs, tMsE);
            }
            if (tGh != null && !tGh.isEmpty()) {
                db.setGhAccount(name, tGh, tGhE);
            }
            // ★ 12-01：不 autoLogin、不自动还原背包。提示玩家先手动登录再走 restore。
            getLogger().info("[第三方登录] 凭证匹配命中: " + name + " -> " + targetName
                    + "（不 autoLogin，需手动登录 + /mslogin restore 四步验证后才还原装备）");
            p.sendMessage("§6§l[第三方登录] §e检测到凭证匹配到已有玩家 §f" + targetName);
            p.sendMessage("§7为保护装备安全，请先 §f/login <密码> §7手动登录，再执行 §f/mslogin restore §7完成四步身份验证后还原装备。");
            return;
        }

        // ★ 检查点0：已通过OAuth验证的正版玩家直接自动登录
        if (isVerifiedPremiumPlayer(name)) {
            String currentIP = getPlayerIP(p);
            String lastOAuthIP = (String) db.getField(name, "last_oauth_ip");

            if (lastOAuthIP != null && !lastOAuthIP.isEmpty()
                    && currentIP != null && !currentIP.equals(lastOAuthIP)) {
                // ★ 异地登录风控：IP不一致 → 拒绝自动登录
                getLogger().warning("[正版验证] 检查点0风控拦截: 玩家 " + name
                        + " OAuth IP不一致 (上次: " + lastOAuthIP
                        + ", 当前: " + currentIP + ")，要求手动登录");
                p.sendMessage("§c§l[安全风控] §f检测到登录IP与上次不同");
                p.sendMessage("§7上次IP: §e" + lastOAuthIP);
                p.sendMessage("§7当前IP: §e" + currentIP);
                p.sendMessage("§c请使用 /login <密码> 手动登录，或重新完成 /mslogin 验证");
                // ★ 2FA联动：已绑定二次验证 → 强制「密码 + 2FA」顺序两关
                if (twofa != null && twofa.isEnabled(name) && !twofa.isDualVerify(p)) {
                    if (db.userExists(name)) {
                        twofa.markDualVerify(p, currentIP);
                        p.sendMessage("§e您已绑定二次验证，需完成双重验证:");
                        p.sendMessage("§7第一步 §f/login <密码> §7→ 第二步 §f/2fa code <动态码|恢复代码>");
                        p.sendMessage("§c两步全部通过才会解冻并恢复背包（只过一步不放行）");
                    } else {
                        twofa.markLoginPending(p, currentIP);
                        p.sendMessage("§e您已绑定二次验证，执行 §f/2fa code <动态码|恢复代码> §e完成验证");
                        p.sendMessage("§7验证通过后将自动信任本次 IP 并登录");
                    }
                }
                // 不return，继续往下走触发正常登录流程
            } else {
                // IP一致或首次登录 → 记录IP并放行
                if (currentIP != null && !currentIP.isEmpty()) {
                    db.setField(name, "last_oauth_ip", currentIP);
                }
                getLogger().info("[正版验证] 检查点0通过: 玩家 " + name
                        + " 已通过OAuth验证，自动登录");
                autoLogin(p, "premium");
                return;
            }
        }

        verification.verifyPremiumAsync(p,
                isPremium -> {
                    if (isPremium) {
                        Bukkit.getScheduler()
                                .runTask(this,
                                        () -> autoLogin(p,
                                                "premium"));
                    } else {
                        Bukkit.getScheduler()
                                .runTask(this, () -> {
                                    joinTime.put(
                                            p.getUniqueId(),
                                            System.currentTimeMillis());
                                    if (!db.userExists(name))
                                        p.sendMessage(config.msg(
                                                "not_registered"));
                                    else
                                        p.sendMessage(config.msg(
                                                "not_logged_in"));

                                    // ★ 验证完成后延时5秒自动触发正版验证
                                    final Player autoAuthPlayer = p;
                                    final String autoAuthName = name;
                                    Bukkit.getScheduler().runTaskLater(this, () -> {
                                        if (autoAuthPlayer.isOnline()
                                                && !loggedIn.contains(autoAuthName)
                                                && (webManager == null || !webManager.isMinecraftAuthPending(autoAuthName))) {
                                            // 玩家5秒内未完成登录 → 自动发起正版验证
                                            handleMinecraftAuth(autoAuthPlayer);
                                        }
                                    }, 100L); // 100 tick = 5秒
                                });
                    }
                });
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        String name = p.getName();
        chatInput.reset(p);
        // ★ 2FA：清理"IP变更待验证"状态（下次上线重新判定）
        if (twofa != null) {
            twofa.clearLoginPending(p);
        }

        // ★ 这里刻意不停正版验证轮询：玩家下线后轮询继续，
        //   只要 PHP 判定通过就照样写入内存+数据库，下次上线直接登录

        boolean wasLoggedIn =
                loggedIn.contains(name);

        // 判断是否需要保存：
        // 1. 已登录 → 保存当前背包
        // 2. 未登录但有真实物品 → 保存
        //    （插件安装前的老玩家）
        // 3. 未登录且背包被插件清空 → 不保存
        //    （避免覆盖有效备份）
        boolean hasRealItems = false;
        for (ItemStack it : p.getInventory()
                .getContents()) {
            if (it != null
                    && it.getType()
                    != Material.AIR
                    && !isMenuSnowball(it)) {
                hasRealItems = true;
                break;
            }
        }

        // ★ 2026-07-09：PVP 竞技场 / 测试场内的玩家，其真实背包已存于独立的
        //   pvp_inventory_backup，当前身上的背包是竞技场装备，
        //   绝不能写回主备份，否则真实装备会被覆盖丢失。
        boolean inArenaBackup = pvPArenaManager != null
                && pvPArenaManager.isInPVPArena(name);
        boolean inTestBackup = pvpTestManager != null
                && pvpTestManager.isInTest(p);

        if (inArenaBackup || inTestBackup) {
            getLogger().info("[Sdf1_login] " + name
                    + " 在PVP竞技场/测试场内退出，跳过主备份保存"
                    + "（真实背包已存于独立备份）");
        } else if (wasLoggedIn || hasRealItems) {
            try {
                String contents =
                        InventorySerializer
                                .toBase64(
                                        p.getInventory()
                                                .getContents());
                String armor =
                        InventorySerializer
                                .toBase64(
                                        p.getInventory()
                                                .getArmorContents());
                String extra =
                        InventorySerializer
                                .toBase64(
                                        p.getInventory()
                                                .getExtraContents());
                int level = p.getLevel();
                double exp = p.getExp();

                debugPrintBase64(
                        "退出保存", name,
                        contents);
                db.saveInventoryBackup(name,
                        contents, armor, extra,
                        level, exp);
            } catch (Exception ex) {
                getLogger().severe(
                        "[Sdf1_login] "
                                + "退出保存背包失败: "
                                + name);
            }
        } else {
            getLogger().info(
                    "[BACKUP_DEBUG] 退出跳过 "
                            + name
                            + ": 背包为空"
                            + "（插件已清空）");
        }

        if (wasLoggedIn) {
            loggedIn.remove(name);
            db.setLoggedIn(name, false);
            recordIPLogin(p);
        }

        lastActivity.remove(p.getUniqueId());
        joinTime.remove(p.getUniqueId());
        joinLoc.remove(p.getUniqueId());
        needsPasswordChange.remove(name);
        // [ADDED] 清除 Radio 熔断状态
        // [ADDED] 清除 Radio 熔断状态
        if (radioDL != null)
            radioDL.onPlayerQuit(
                    p.getUniqueId());
        pendingAdminAuth.remove(name);
        
        // ★ 传送联动：退出时关闭自动接受传送
        if (teleportMgr != null) {
            teleportMgr.onPlayerLogout(name);
        }
    }

    /**
     * SN 打标：为即将发放的物品登记 SN 并写入物品。
     *
     * @return true = 可以发放；false = 被 SN 管控拒绝（调用方放弃发放）
     */
    private boolean snTag(Player p, ItemStack it,
                          String type, String what) {
        if (snManager == null) return true;
        String sn = snManager.applySnQuiet(p, type, what);
        if (sn == null) {
            // 冷静期 / 同种类已有有效登记 → 拒绝发放
            if (snManager.isBlocked(p, type)) return false;
            // 数据库异常等：放行但不打标，避免卡死正常发放
            getLogger().warning("[SN] 打标失败: " + what
                    + " -> " + p.getName());
            return true;
        }
        snManager.writeSn(it, sn, type);
        return true;
    }

    /** 轻点：清理某玩家背包内无 SN 的插件自定义物品并补发带 SN 版本 */
    private void snSweep(CommandSender sender, Player target) {
        int[] r = snManager.auditAndResend(target, false);
        sender.sendMessage("§a[SN] " + target.getName()
                + "：清理 §f" + r[0] + " §a件，补发 §f" + r[1] + " §a件");
    }

    private static final String MENU_SNOWBALL_TAG =
            "sdf1_menu";

    public void giveMenuSnowball(Player p) {
        giveMenuSnowball(p, null);
    }

    /**
     * @param reuseSn 复用的旧 SN（自定义图标≉雪球互换时转移登记，
     *                不重新申领、不触发冷静期）；null = 正常申领
     */
    public void giveMenuSnowball(Player p, String reuseSn) {
        String name = p.getName();
        try {
        // getLogger().info("[菜单] ★调用 giveMenuSnowball: " + name);
        Object val = db.getField(name, "menu_snowball");
        if (val != null) {
            int on = val instanceof Number
                    ? ((Number) val).intValue() : 1;
            if (on == 0) {
                // getLogger().info("[菜单] " + name + " menu_snowball=0, 跳过发放");
                return;
            }
        }

        boolean hasMenu = false;
        for (ItemStack it : p.getInventory()
                .getContents()) {
            if (isMenuSnowball(it)) { hasMenu = true; break; }
            if (isCustomMenuTrigger(it)) { hasMenu = true; break; }
            if (isTreasureItem(it)) continue; // 跳过Sdf1_game宝箱物品
        }
        if (hasMenu) {
            // getLogger().info("[菜单] " + name + " 已有菜单物品, 跳过发放");
            return;
        }

        // ★ SN 管控：1人同种类仅限1个，旧SN未注销/冷静期未过不再发放
        // ★ 复用旧 SN 换载体时不拦——登记本来就是本人的
        if (reuseSn == null && snManager != null
                && snManager.isBlocked(p, SnManager.TYPE_MENU)) {
            return;
        }

        ItemStack customIcon =
                menuIconMgr != null ? menuIconMgr.getIcon(p) : null;
        // getLogger().info("[菜单] " + name + " 自定义图标: " + (customIcon != null ? customIcon.getType().name() : "null"));
        if (customIcon != null) {
            tagAsMenuTrigger(customIcon);
            // 加外观标识
            ItemMeta cm = customIcon.getItemMeta();
            if (cm != null) {
                String originalName =
                        cm.getDisplayName();
                if (originalName == null
                        || originalName.isEmpty()
                        || originalName.equals(
                        customIcon.getType()
                                .name())) {
                    originalName = "自定义物品";
                }
                cm.setDisplayName(
                        "§e§l[菜单] §f"
                                + originalName);
                List<String> cmLore =
                        cm.hasLore()
                                ? new ArrayList<>(cm.getLore())
                                : new ArrayList<>();
                // 避免重复添加
                if (cmLore.isEmpty()
                        || !cmLore.get(0).contains(
                        "§7右键打开主菜单")) {
                    cmLore.add(0,
                            "§7右键打开主菜单");
                }
                cm.setLore(cmLore);
                customIcon.setItemMeta(cm);
            }
            if (!snTag(p, customIcon,
                    SnManager.TYPE_MENU, "自定义菜单图标")) {
                return;
            }
            int slot = p.getInventory()
                    .firstEmpty();
            if (slot >= 0) {
                p.getInventory().setItem(
                        slot, customIcon);
            } else {
                p.getWorld().dropItemNaturally(
                        p.getLocation(), customIcon);
            }
            return;
        }

        // getLogger().info("[菜单] " + name + " 发放默认雪球菜单");
        ItemStack snow = new ItemStack(
                Material.SNOWBALL);
        ItemMeta im = snow.getItemMeta();
        if (im != null) {
            im.setDisplayName(
                    "§e§l[菜单] §f右键打开主菜单");
            List<String> lore = new ArrayList<>();
            lore.add("§7右键点击打开功能菜单");
            lore.add("§8" + MENU_SNOWBALL_TAG);
            im.setLore(lore);
            snow.setItemMeta(im);
        }
        if (reuseSn != null && snManager != null) {
            // ★ 图标≉雪球互换：SN 转移到新载体，登记不动（不触发冷静期）
            snManager.writeSn(snow, reuseSn,
                    SnManager.TYPE_MENU);
            snManager.logSn(reuseSn, SnManager.TYPE_MENU,
                    "xfer", p.getName(),
                    "菜单载体转换:自定义图标->雪球");
        } else if (!snTag(p, snow, SnManager.TYPE_MENU, "雪球菜单")) {
            return;
        }
        int slot = p.getInventory()
                .firstEmpty();
        if (slot >= 0) {
            p.getInventory().setItem(slot, snow);
        } else {
            p.getWorld().dropItemNaturally(
                    p.getLocation(), snow);
        }
        } catch (Exception e) {
            getLogger().severe("[菜单] giveMenuSnowball异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            e.printStackTrace();
        }
    }


    /**
     * 手动发放雪球菜单（绕过开关检查）
     */
    public void forceGiveMenuSnowball(
            Player p) {
        // 只检查是否已有
        for (ItemStack it : p.getInventory()
                .getContents()) {
            if (isMenuSnowball(it)) {
                return;
            }
        }

        // ★ SN 管控：1人同种类仅限1个，旧SN未注销/冷静期未过不再发放
        if (snManager != null
                && snManager.isBlocked(p, SnManager.TYPE_MENU)) {
            return;
        }
        ItemStack snow = new ItemStack(
                Material.SNOWBALL);
        ItemMeta im = snow.getItemMeta();
        if (im != null) {
            im.setDisplayName(
                    "§e§l[菜单] §f右键打开主菜单");
            List<String> lore =
                    new ArrayList<>();
            lore.add("§7右键点击打开功能菜单");
            lore.add("§8" + MENU_SNOWBALL_TAG);
            im.setLore(lore);
            snow.setItemMeta(im);
        }
        if (!snTag(p, snow, SnManager.TYPE_MENU, "雪球菜单")) {
            return;
        }
        int slot = p.getInventory()
                .firstEmpty();
        if (slot >= 0) {
            p.getInventory().setItem(
                    slot, snow);
        } else {
            p.getWorld().dropItemNaturally(
                    p.getLocation(), snow);
        }
    }

    /**
     * ★ 第十六批：雪球菜单 SN 校验（仅雪球开 GUI 路径调用）
     * 规则：
     *   - 无 SN（历史雪球）→ 放行；
     *   - SN 未登记 → 拒绝（数据异常/伪造）；
     *   - 状态 illegal（锁定）→ 拒绝；
     *   - 登记持有者 ≠ 实际持有者 → 拒绝；
     *   - active/lost 且持有者一致 → 放行。
     * 校验异常时放行（防 DB 抖动误伤），只记日志。
     * @return true=放行可打开主 GUI；false=已提示并拒绝
     */
    private boolean verifyMenuSnowballSn(Player p) {
        try {
            if (snManager == null) return true;
            ItemStack it = p.getInventory().getItemInMainHand();
            if (!isMenuSnowball(it)) it = p.getInventory().getItemInOffHand();
            String sn = snManager.readSn(it);
            if (sn == null || sn.isEmpty()) return true;   // 历史雪球无 SN，放行
            java.util.Map<String, Object> row = snManager.getSn(sn);
            if (row == null) {
                p.sendMessage("§c§l[菜单] §f菜单雪球校验失败：SN 未登记，请联系管理员");
                getLogger().info("[菜单] 雪球SN校验拒绝: " + p.getName() + " SN=" + sn + " 未登记");
                return false;
            }
            String st = row.get("status") == null ? "" : String.valueOf(row.get("status"));
            if (SnManager.ST_ILLEGAL.equals(st)) {
                p.sendMessage("§c§l[菜单] §f该菜单雪球已被锁定，无法打开菜单");
                getLogger().info("[菜单] 雪球SN校验拒绝: " + p.getName() + " SN=" + sn + " 已锁定");
                return false;
            }
            String owner = row.get("owner") == null ? "" : String.valueOf(row.get("owner"));
            String me = p.getName();
            // 持有者精确匹配（离线模式大小写不同=不同玩家）
            if (!owner.isEmpty() && !owner.equals(me)) {
                p.sendMessage("§c§l[菜单] §f该菜单雪球不属于你，无法打开菜单");
                getLogger().info("[菜单] 雪球SN校验拒绝: " + me + " 持有 " + owner + " 的 SN=" + sn);
                return false;
            }
            return true;
        } catch (Exception e) {
            getLogger().warning("[菜单] 雪球SN校验异常(放行): " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return true;
        }
    }

    private boolean isMenuSnowball(ItemStack item) {
        if (item == null
                || item.getType()
                != Material.SNOWBALL)
            return false;
        if (!item.hasItemMeta())
            return false;
        ItemMeta im = item.getItemMeta();
        if (im == null) return false;
        if (!im.hasLore()) return false;
        List<String> lore = im.getLore();
        if (lore == null) return false;
        for (String line : lore) {
            if (line.contains(MENU_SNOWBALL_TAG))
                return true;
        }
        return false;
    }
    // 运行时初始化版本（避免静态加载问题）
    private NamespacedKey getTriggerKey() {
        return new NamespacedKey(this, "menu_trigger");
    }

    /**
     * 给物品打上菜单触发标记
     */
    private void tagAsMenuTrigger(ItemStack item) {
        if (item == null) return;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return;
        meta.getPersistentDataContainer().set(
                getTriggerKey(),
                PersistentDataType.STRING,
                "true");
        item.setItemMeta(meta);
    }

    /**
     * 检查物品是否带菜单触发标记
     */
    private boolean isCustomMenuTrigger(
            ItemStack item) {
        if (item == null) return false;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return false;
        // 检查两种标记：menu_trigger（主标记）和 custom_menu_icon（MenuIconManager标记）
        return meta.getPersistentDataContainer()
                .has(getTriggerKey(),
                        PersistentDataType.STRING)
                || meta.getPersistentDataContainer()
                .has(menuIconMgr.getIconKey(),
                        PersistentDataType.STRING);
    }

    /**
     * 检查物品是否是Sdf1_game宝箱自定义物品
     * Sdf1_game的宝箱物品lore中包含"§0§k"标记
     */
    private boolean isTreasureItem(ItemStack item) {
        if (item == null) return false;
        if (!item.hasItemMeta()) return false;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return false;
        if (!meta.hasLore()) return false;
        List<String> lore = meta.getLore();
        if (lore == null) return false;
        for (String line : lore) {
            // Sdf1_game宝箱物品标记格式: §0§kCUSTOM|玩家|...
            // 同时检查两种标记格式
            if (line.contains("CUSTOM")
                    || line.contains("§0§k"))
                return true;
        }
        return false;
    }


    @EventHandler
    public void onMove(PlayerMoveEvent e) {
        Player p = e.getPlayer();
        Location from = e.getFrom();
        Location to = e.getTo();
        if (to == null) return;

        // 冻结处理（未登录玩家不能移动）
        if (isFrozen(p)) {
            if (from.getBlockX() == to.getBlockX()
                    && from.getBlockY() == to.getBlockY()
                    && from.getBlockZ() == to.getBlockZ()) {
                return;
            }
            e.setCancelled(true);
            p.setAllowFlight(true);
            // ★ 提示冻结原因（5秒节流）：让未登录玩家立刻知道自己为什么不能动，
            //   避免"莫名其妙被冻结"的体感（现象B）
            long hintNow = System.currentTimeMillis();
            Long hintLast = lastFrozenHint.get(p.getUniqueId());
            if (hintLast == null || hintNow - hintLast > 5000L) {
                lastFrozenHint.put(p.getUniqueId(), hintNow);
                p.sendMessage("§c§l[登录] §f你还未登录，无法移动。请使用 §e/l <密码> §f登录（新玩家请先 §e/reg <密码> 注册）");
            }
        }
        
        // PVP竞技场世界检测
        if (pvPArenaManager != null) {
            String fromWorld = from.getWorld().getName();
            String toWorld = to.getWorld().getName();
            
            // 检测玩家是否进入PVP世界
            if (!fromWorld.equals(toWorld) && toWorld.equals("pvp_arena")) {
                pvPArenaManager.onPlayerEnterPVPWorld(p);
            }
            // 检测玩家是否离开PVP世界
            else if (!fromWorld.equals(toWorld) && fromWorld.equals("pvp_arena")) {
                pvPArenaManager.onPlayerExitPVPWorld(p);
            }
        }
    }

    private List<String> filterTab(List<String> opts, String prefix) {
        List<String> r = new ArrayList<>();
        for (String o : opts) {
            if (o.toLowerCase().startsWith(prefix.toLowerCase())) {
                r.add(o);
            }
        }
        return r;
    }


    /*
    雪球菜单：
    同时检测左右手
     */
    /**
     * ★ 2026-12-02：耕地/压地/去皮权限闸（持盾交互补的锄/铲/斧三个分支共用）。
     * 领地内：领地主/管理员无条件放行；普通玩家按领地开关 denyHoeFarmland/denyShovelPath/denyAxeStrip
     *   判定（默认 true=禁止访客，可在 /protect cli perm 列表或领地GUI权限页切换）；
     * 不在领地（公共区域）：放行。判定异常 fail-open（避免误拦正常行为）。
     * @param denyField "denyHoeFarmland" | "denyShovelPath" | "denyAxeStrip"
     */
    private boolean canStripOrPath(Player p, org.bukkit.block.Block clicked, String denyField) {
        if (p == null || clicked == null) return true;
        if (areaProtection == null) return true;
        try {
            org.bukkit.Location loc = clicked.getLocation();
            if (loc.getWorld() == null) return true;
            AreaProtection.AreaConfig ac = areaProtection.findContainingMainLand(
                    loc.getWorld().getName(),
                    loc.getBlockX(), loc.getBlockZ(),
                    loc.getBlockX(), loc.getBlockZ());
            if (ac == null) return true;   // 不在领地 → 公共区域放行
            // 领地主/管理员无条件放行
            if (areaProtection.samePlayer(p.getName(), ac.owner)
                    || areaProtection.isAreaAdmin(p)) return true;
            // 普通玩家按领地开关判定（默认禁止）
            boolean denied;
            switch (denyField) {
                case "denyHoeFarmland": denied = ac.denyHoeFarmland; break;
                case "denyShovelPath":  denied = ac.denyShovelPath;  break;
                case "denyAxeStrip":    denied = ac.denyAxeStrip;    break;
                default:               denied = true; break;
            }
            return !denied;
        } catch (Throwable t) {
            getLogger().warning("[权限] 去皮/压地权限判定异常 玩家=" + p.getName() + " 异常=" + t);
            return true;
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInteract(PlayerInteractEvent e) {
        // ★ 过滤物理交互（压力板、绊线等），防止GUI被反复打开
        if (e.getAction() == org.bukkit.event.block.Action.PHYSICAL) return;

        Player p = e.getPlayer();
        if (isFrozen(p)) {
            e.setCancelled(true);
            return;
        }

        ItemStack hand = p.getInventory()
                .getItemInMainHand();
        ItemStack offhand = p.getInventory()
                .getItemInOffHand();

        // ★ 屏蔽Sdf1_game宝箱自定义物品
        if (isTreasureItem(hand) || isTreasureItem(offhand)) return;

        // ★ 第65批修复：持盾锄地/去皮
        //   MC 原版bug：副手盾牌右击方块时，盾牌格挡优先于主手工具交互
        //   正确场景：主手锄头/斧头 + 副手盾 → 右击方块
        if (e.getAction() == org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK) {
            org.bukkit.block.Block clicked = e.getClickedBlock();
            if (clicked != null) {
                // 场景：主手锄头 + 副手盾
                String handName = hand.getType().name();
                String offhandName = offhand.getType().name();
                boolean handIsHoe = handName.endsWith("_HOE");
                boolean handIsAxe = handName.endsWith("_AXE");
                boolean handIsShovel = handName.endsWith("_SHOVEL");
                boolean offhandIsShield = offhand.getType() == Material.SHIELD;

                if (offhandIsShield) {
                    // 主手锄头 + 副手盾 → 耕地
                    if (handIsHoe) {
                        Material bt = clicked.getType();
                        if (bt == Material.GRASS_BLOCK || bt == Material.PODZOL) {
                            // ★ 2026-12-02：耕地权限闸（领地开关 denyHoeFarmland，领地主/管理员放行）
                            if (!canStripOrPath(p, clicked, "denyHoeFarmland")) {
                                e.setCancelled(true);
                                p.sendMessage("§c你没有在该领地进行耕地的权限（领地主/管理员可执行，或领地已开启允许耕地）。");
                                return;
                            }
                            e.setCancelled(true);
                            clicked.setType(Material.FARMLAND);
                            clicked.getWorld().playSound(clicked.getLocation(), Sound.BLOCK_GRASS_HIT, 1, 1);
                            // ★ 第99批续：耕地消耗锄头 1 点耐久（对齐原版锄地行为，同压地分支）
                            org.bukkit.event.player.PlayerItemDamageEvent die =
                                    new org.bukkit.event.player.PlayerItemDamageEvent(p, hand, 1, 1);
                            getServer().getPluginManager().callEvent(die);
                            if (!die.isCancelled() && die.getDamage() > 0
                                    && hand.getItemMeta() instanceof org.bukkit.inventory.meta.Damageable dm) {
                                int max = hand.getType().getMaxDurability();
                                int newDamage = dm.getDamage() + die.getDamage();
                                if (max > 0 && newDamage > max) {
                                    hand.setAmount(hand.getAmount() - 1);
                                } else {
                                    dm.setDamage(newDamage);
                                    hand.setItemMeta(dm);
                                }
                            }
                            return;
                        }
                    }
                    // 主手铲 + 副手盾 → 压地（草方块 → 土径）
                    //   与原版一致：铲子右击草方块生成 DIRT_PATH（土径），
                    //   这里补上持盾时主手铲交互被盾格挡吃掉的场景。
                    //   注意：新版已无独立 GRASS_PATH 方块（仅 LEGACY_GRASS_PATH），
                    //   原版草方块被铲子压成土径即 GRASS_BLOCK → DIRT_PATH。
                    if (handIsShovel) {
                        Material bt = clicked.getType();
                        if (bt == Material.GRASS_BLOCK) {
                            // ★ 2026-12-02：压地权限闸（领地开关 denyShovelPath，领地主/管理员放行）
                            if (!canStripOrPath(p, clicked, "denyShovelPath")) {
                                e.setCancelled(true);
                                p.sendMessage("§c你没有在该领地进行压地的权限（领地主/管理员可执行，或领地已开启允许压地）。");
                                return;
                            }
                            e.setCancelled(true);
                            clicked.setType(Material.DIRT_PATH);
                            clicked.getWorld().playSound(clicked.getLocation(), Sound.BLOCK_GRASS_HIT, 1, 1);
                            // ★ 第99批续：压地消耗铲子 1 点耐久（对齐原版铲子压地行为）。
                            //   我们 setCancelled(true) 手动改方块，吞掉了原版交互 → 原版扣耐久不再触发，必须手动补。
                            //   走 PlayerItemDamageEvent：让其它插件（耐久保护/豁免）照常介入。
                            org.bukkit.event.player.PlayerItemDamageEvent die =
                                    new org.bukkit.event.player.PlayerItemDamageEvent(p, hand, 1, 1);
                            getServer().getPluginManager().callEvent(die);
                            if (!die.isCancelled() && die.getDamage() > 0) {
                                int dmg = die.getDamage();
                                if (hand.getItemMeta() instanceof org.bukkit.inventory.meta.Damageable dm) {
                                    int max = hand.getType().getMaxDurability();
                                    int newDamage = dm.getDamage() + dmg;
                                    // 超过最大耐久 → 原版行为是工具损坏消失
                                    if (max > 0 && newDamage > max) {
                                        hand.setAmount(hand.getAmount() - 1);
                                    } else {
                                        dm.setDamage(newDamage);
                                        hand.setItemMeta(dm);
                                    }
                                }
                            }
                            return;
                        }
                    }
                    // 主手斧头 + 副手盾 → 去皮
                    if (handIsAxe) {
                        Material bt = clicked.getType();
                        String btName = bt.name();
                        if (btName.endsWith("_LOG") || btName.endsWith("_STEM")) {
                            // ★ 2026-12-02：去皮权限闸（领地开关 denyAxeStrip，领地主/管理员放行）
                            if (!canStripOrPath(p, clicked, "denyAxeStrip")) {
                                e.setCancelled(true);
                                p.sendMessage("§c你没有在该领地进行去皮的权限（领地主/管理员可执行，或领地已开启允许去皮）。");
                                return;
                            }
                            e.setCancelled(true);
                            String strippedName = "STRIPPED_" + btName;
                            Material strippedMat = Material.getMaterial(strippedName);
                            if (strippedMat != null) {
                                clicked.setType(strippedMat);
                                clicked.getWorld().playSound(clicked.getLocation(), Sound.BLOCK_WOOD_HIT, 1, 1);
                                // ★ 第99批续：去皮消耗斧头 1 点耐久（对齐原版去皮行为，同压地分支）
                                org.bukkit.event.player.PlayerItemDamageEvent die =
                                        new org.bukkit.event.player.PlayerItemDamageEvent(p, hand, 1, 1);
                                getServer().getPluginManager().callEvent(die);
                                if (!die.isCancelled() && die.getDamage() > 0
                                        && hand.getItemMeta() instanceof org.bukkit.inventory.meta.Damageable dm) {
                                    int max = hand.getType().getMaxDurability();
                                    int newDamage = dm.getDamage() + die.getDamage();
                                    if (max > 0 && newDamage > max) {
                                        hand.setAmount(hand.getAmount() - 1);
                                    } else {
                                        dm.setDamage(newDamage);
                                        hand.setItemMeta(dm);
                                    }
                                }
                                return;
                            }
                        }
                    }
                }
            }
        }

        if (isMenuSnowball(hand)
                || isMenuSnowball(offhand)) {
            e.setCancelled(true);
            // ★ 第十六批：雪球菜单打开 GUI 前校验 SN
            //   被锁定 / SN登记持有者与实际持有者不符 → 拒绝打开主 GUI
            //   主指令 /sdf1_login 不走这里，不受影响
            if (!verifyMenuSnowballSn(p)) {
                return;
            }
            gui.openMain(p);
            return;
        }

        // ★ 自定义菜单物品：只需PDC标记即可触发（不再额外检查DB）
        if (isCustomMenuTrigger(hand)
                || isCustomMenuTrigger(offhand)) {
            e.setCancelled(true);
            gui.openMain(p);
        }
    }


    @EventHandler
    public void onBlockBreak(BlockBreakEvent e) {
        Player p = e.getPlayer();
        if (isFrozen(p)) {
            e.setCancelled(true);
            return;
        }
        // ★ 第30批：拉黑玩家禁止破坏方块
        if (isBlacklisted(p)) {
            e.setCancelled(true);
            p.sendMessage("§c§l[罪人] §f你已被拉黑，禁止破坏方块");
            return;
        }
        afk.recordAction(p.getUniqueId());
        // [ADDED] 任务计数
        if (questTracker != null)
            questTracker.onBlockMined(p.getName(),
                    e.getBlock().getType().name());

        // ★ 第65批：连锁采集 — 按住Shift+斧头/稿子触发范围采集
        tryChainBreak(p, e.getBlock());

    }

    /**
     * ★ 第65批：连锁采集功能
     *   按住Shift+斧头/稿子采矿/砍树时，自动将9×9范围内的同种类方块变成掉落物
     *   仅按住Shift时生效，未按住Shift交还原版逻辑
     */
    private void tryChainBreak(Player p, org.bukkit.block.Block centerBlock) {
        // ★ 第121批续11：连锁采集跳过「禁用放置破坏方块」的自定义 PVP 世界。
        //   连锁采集用 block.setType(AIR) 直接破坏方块（不派发 BlockBreakEvent），
        //   会绕过 onCustomNoBuild 的统一拦截 → 玩家采下来方块却用不了放置，
        //   产生「采了不能用」的误会。此处直接跳过连锁采集，交还原版单块破坏
        //   （由 onCustomNoBuild 统一拦），行为自洽。
        //   判定复用 PVPArenaManager.isNoBuildState，与 onCustomNoBuild/onCustomNoPlace
        //   同口径；公开/私人房未指定自定义模式时 noBuild 未启用，不影响其它世界。
        if (pvPArenaManager != null && pvPArenaManager.isNoBuildState(p)) {
            return; // 禁用放置破坏方块的自定义 PVP 世界：不触发连锁采集
        }

        // 检查是否按住Shift
        if (!p.isSneaking()) return;

        // 检查主手工具
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand == null || hand.getType() == org.bukkit.Material.AIR) return;

        String toolName = hand.getType().name();
        boolean isPickaxe = toolName.endsWith("_PICKAXE");
        boolean isAxe = toolName.endsWith("_AXE");
        if (!isPickaxe && !isAxe) return;

        // 检查当前方块是否为矿物或树木
        Material targetType = centerBlock.getType();
        boolean isOre = isOreBlock(targetType);
        boolean isLog = isLogBlock(targetType);
        if (!isOre && !isLog) return;

        // 工具匹配检查：矿物需要稿子，树木需要斧头
        if (isOre && !isPickaxe) return;
        if (isLog && !isAxe) return;

        // 连锁采集：树木垂直上下搜索，矿物3D 9×9×9搜索
        org.bukkit.Location center = centerBlock.getLocation();
        int range = 4; // 9×9×9 = 中心±4

        List<org.bukkit.block.Block> sameTypeBlocks = new ArrayList<>();
        org.bukkit.World world = center.getWorld();
        int cx = center.getBlockX();
        int cy = center.getBlockY();
        int cz = center.getBlockZ();

        if (isLog) {
            // 树木：以被破坏方块为中心，垂直上下搜索整棵树干
            // ★ 第99批续2：丛林原木大树树干是 4x4 截面，不能只搜中心单列——
            //   每层搜 4x4 截面（中心±1），该层任一命中即算这层有树干，继续向上/下延伸；
            //   该层 4x4 全空才停止（树冠/地面结束）。普通 1x1 树干也兼容（4x4 里只有中心命中）。
            final int logHalf = 1; // 4x4 截面 = 中心±1
            for (int y = cy + 1; y <= 255; y++) {
                boolean anyThisLayer = false;
                for (int dx = -logHalf; dx <= logHalf; dx++) {
                    for (int dz = -logHalf; dz <= logHalf; dz++) {
                        org.bukkit.block.Block block = world.getBlockAt(cx + dx, y, cz + dz);
                        if (block.getType() == targetType && block.getType().isSolid()) {
                            sameTypeBlocks.add(block);
                            anyThisLayer = true;
                        }
                    }
                }
                if (!anyThisLayer) break;
            }
            for (int y = cy - 1; y >= 0; y--) {
                boolean anyThisLayer = false;
                for (int dx = -logHalf; dx <= logHalf; dx++) {
                    for (int dz = -logHalf; dz <= logHalf; dz++) {
                        org.bukkit.block.Block block = world.getBlockAt(cx + dx, y, cz + dz);
                        if (block.getType() == targetType && block.getType().isSolid()) {
                            sameTypeBlocks.add(block);
                            anyThisLayer = true;
                        }
                    }
                }
                if (!anyThisLayer) break;
            }
        } else {
            // 矿物：以被破坏方块为中心，3D 9×9×9 搜索
            // 不管是否连在一起，高处的、卡墙里的都能采到
            for (int x = -range; x <= range; x++) {
                for (int y = -range; y <= range; y++) {
                    for (int z = -range; z <= range; z++) {
                        if (x == 0 && y == 0 && z == 0) continue;
                        org.bukkit.block.Block block = world.getBlockAt(cx + x, cy + y, cz + z);
                        if (block.getType() == targetType && block.getType().isSolid()) {
                            sameTypeBlocks.add(block);
                        }
                    }
                }
            }
        }

        if (sameTypeBlocks.isEmpty()) return;

        // 掉落物汇总位置：第一个被破坏的方块上方
        org.bukkit.Location dropCenter = centerBlock.getLocation().add(0.5, 0.5, 0.5);

        // 延迟1tick执行，避免主线程卡顿
        Bukkit.getScheduler().runTaskLater(this, () -> {
            int broken = 0;
            for (org.bukkit.block.Block block : sameTypeBlocks) {
                if (block.getType() != targetType) continue;

                // 用 block.getDrops(hand) 获取正确掉落物
                // 矿物需要镐子 → 掉落矿石物品（COPPER_ORE→COPPER_RAW_ORE）
                // 树木需要斧头 → 掉落原木
                java.util.Collection<org.bukkit.inventory.ItemStack> drops = block.getDrops(hand);
                for (org.bukkit.inventory.ItemStack drop : drops) {
                    org.bukkit.entity.Item item = (org.bukkit.entity.Item)
                        world.dropItemNaturally(dropCenter, drop);
                    item.setPickupDelay(0);
                }

                block.setType(org.bukkit.Material.AIR);
                broken++;
            }

            if (broken > 0) {
                p.sendMessage("§a§l[连锁采集] §f采集了 §e" + broken + " §f个" + (isLog ? "方块" : "矿物"));
                // ★ 第99批续：连锁采集按破坏方块数消耗主手工具耐久（连锁多少块扣多少点）。
                //   与单块交互耐久同语义：走 PlayerItemDamageEvent 让其它插件（耐久保护/豁免）照常介入；
                //   超最大耐久按原版行为工具损坏消失（数量-1）。
                if (hand != null && hand.getType() != org.bukkit.Material.AIR
                        && hand.getItemMeta() instanceof org.bukkit.inventory.meta.Damageable dm) {
                    int each = 1; // 每方块消耗 1 点耐久
                    int total = each * broken;
                    org.bukkit.event.player.PlayerItemDamageEvent die =
                            new org.bukkit.event.player.PlayerItemDamageEvent(p, hand, total, total);
                    org.bukkit.Bukkit.getPluginManager().callEvent(die);
                    if (!die.isCancelled() && die.getDamage() > 0) {
                        int dmg = die.getDamage();
                        int max = hand.getType().getMaxDurability();
                        int newDamage = dm.getDamage() + dmg;
                        if (max > 0 && newDamage > max) {
                            hand.setAmount(hand.getAmount() - 1);
                            p.sendMessage("§c§l[连锁采集] §f工具耐久耗尽，已损坏");
                        } else {
                            dm.setDamage(newDamage);
                            hand.setItemMeta(dm);
                        }
                    }
                }
            }
        }, 1L);
    }

    /** 获取方块的掉落物类型（矿物掉落矿石物品，原木掉落原木） */
    private Material getDropMaterial(Material blockType, boolean isOre) {
        if (isOre) {
            // 矿物→矿石物品映射（用字符串查找，避免Paper 26.x enum缺失）
            String name = blockType.name();
            if (name.endsWith("_RAW_ORE")) return blockType; // 已经是矿石物品
            // 深板岩矿石先去掉 DEEPSLATE_ 前缀匹配
            String stripped = name.startsWith("DEEPSLATE_") ? name.substring(10) : name;
            // 映射到矿石物品名
            String dropName = null;
            if (stripped.equals("COPPER_ORE")) dropName = "COPPER_RAW_ORE";
            else if (stripped.equals("IRON_ORE")) dropName = "IRON_RAW_ORE";
            else if (stripped.equals("GOLD_ORE")) dropName = "GOLD_RAW_ORE";
            else if (stripped.equals("DIAMOND_ORE")) dropName = "DIAMOND";
            else if (stripped.equals("COAL_ORE")) dropName = "COAL";
            else if (stripped.equals("EMERALD_ORE")) dropName = "EMERALD";
            else if (stripped.equals("LAPIS_LAZULI_ORE")) dropName = "LAPIS_LAZULI";
            else if (stripped.equals("LAPIS_ORE")) dropName = "LAPIS_LAZULI";
            else if (stripped.equals("NETHER_QUARTZ_ORE")) dropName = "QUARTZ";
            else if (stripped.equals("ANCIENT_DEBRIS")) dropName = "ANCIENT_DEBRIS";
            if (dropName != null) {
                Material m = Material.getMaterial(dropName);
                if (m != null) return m;
            }
            return blockType; // 找不到就返回原方块
        } else {
            return blockType; // 树木直接返回原木
        }
    }

    /** 检查是否为矿物方块 */
    private boolean isOreBlock(org.bukkit.Material type) {
        String name = type.name();
        return name.endsWith("_ORE")
            || name.contains("_ORE")
            || name.equals("COAL_BLOCK")
            || name.equals("IRON_BLOCK")
            || name.equals("GOLD_BLOCK")
            || name.equals("DIAMOND_BLOCK")
            || name.equals("EMERALD_BLOCK")
            || name.equals("LAPIS_BLOCK")
            || name.equals("QUARTZ_BLOCK")
            || name.equals("ANCIENT_DEBRIS");
    }

    /** 检查是否为树木方块 */
    private boolean isLogBlock(org.bukkit.Material type) {
        String name = type.name();
        return name.endsWith("_LOG")
            || name.endsWith("_STEM")
            || name.endsWith("_WOOD");
    }

    @EventHandler
    public void onBlockPlace2(BlockPlaceEvent e) {
        Player p = e.getPlayer();
        if (isFrozen(p)) return;
        // ★ 第30批：拉黑玩家禁止放置方块
        if (isBlacklisted(p)) {
            e.setCancelled(true);
            p.sendMessage("§c§l[罪人] §f你已被拉黑，禁止放置方块");
            return;
        }
        afk.recordAction(p.getUniqueId());
        if (questTracker != null)
            questTracker.onBlockPlaced(
                    p.getName(),
                    e.getBlock().getType().name());
    }

    @EventHandler
    public void onChatTrack(AsyncPlayerChatEvent e) {
        if (isFrozen(e.getPlayer())) return;
        if (questTracker != null)
            questTracker.onPlayerChat(
                    e.getPlayer().getName());
    }

    // ★ 第66批：玩家消息记录（MONITOR 优先级，在所有过滤/取消逻辑之后执行）
    //   只记录未被取消的消息——即实际会被广播的消息
    @EventHandler(priority = EventPriority.MONITOR)
    public void onChatRecord(AsyncPlayerChatEvent e) {
        if (e.isCancelled()) return;
        if (playerMsgMgr == null) return;
        try {
            playerMsgMgr.recordMessage(e.getPlayer(), e.getMessage());
        } catch (Throwable t) {
            getLogger().warning("[消息记录] 记录失败: " + t.getMessage());
        }
    }

    // ===== 告示牌/编辑书/私信链接过滤 =====
    // 告示牌通过 onSignChange 拦截，编辑书通过 onPlayerEditBook 拦截
    // 私信通过 PlayerCommandPreprocessEvent 拦截（/tell, /msg, /w, /r）
    
    /** 私信命令标签（/r 回复类单独处理），2026-10-08 扩展命名空间与别名 */
    private static final Set<String> TELL_CMDS = new HashSet<>(java.util.Arrays.asList(
            "tell", "msg", "w", "whisper", "pm"));
    /** 最近私信会话：本玩家 → 对方玩家（供 /r 定位接收方，禁言收发屏蔽用） */
    private final java.util.Map<String, String> lastTellPeer =
            new java.util.concurrent.ConcurrentHashMap<>();

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPrivateMessage(org.bukkit.event.player.PlayerCommandPreprocessEvent e) {
        Player p = e.getPlayer();
        String raw = e.getMessage();
        // ★ 解析命令标签（兼容 /minecraft:msg 命名空间、连续空格）
        String[] tok = raw.trim().split("\\s+");
        if (tok.length == 0) return;
        String label = tok[0].startsWith("/") ? tok[0].substring(1) : tok[0];
        label = label.toLowerCase(java.util.Locale.ROOT);
        int colon = label.indexOf(':');
        if (colon >= 0) label = label.substring(colon + 1);
        boolean isTellCmd = TELL_CMDS.contains(label);
        boolean isReplyCmd = label.equals("r") || label.equals("reply");
        if (!isTellCmd && !isReplyCmd) return;
        if (isFrozen(p)) return;
        if (chatFilter == null || !chatFilter.isEnabled()) return;

        // ===== 禁言屏蔽（2026-10-08）：禁言期间屏蔽一切私信收发 =====
        // 1) 发送方被禁言 → 拦
        if (chatFilter.isMuted(p.getName())) {
            e.setCancelled(true);
            String r = chatFilter.getMuteReason(p.getName());
            long expire = chatFilter.getMuteExpire(p.getName());
            StringBuilder sb = new StringBuilder("§c§l[私信] §f你已被禁言，禁言期间无法发送私信");
            if (r != null && !r.isEmpty()) sb.append("\n§7原因: §f").append(r);
            if (expire > 0) sb.append("\n§7到期: §f")
                    .append(new java.text.SimpleDateFormat("yyyy年M月d日 HH点mm分")
                            .format(new java.util.Date(expire)));
            p.sendMessage(sb.toString());
            return;
        }
        // 2) 解析接收方（/r 取最近会话对方）
        Player peer = null;
        if (isTellCmd && tok.length >= 2 && !tok[1].startsWith("@")) {
            peer = org.bukkit.Bukkit.getPlayerExact(tok[1]);
            if (peer == null) peer = org.bukkit.Bukkit.getPlayer(tok[1]);
            if (peer == null) {
                try {
                    peer = org.bukkit.Bukkit.getPlayer(java.util.UUID.fromString(tok[1]));
                } catch (Exception ignore) {
                }
            }
        } else if (isReplyCmd) {
            String prev = lastTellPeer.get(p.getName());
            if (prev != null) peer = org.bukkit.Bukkit.getPlayerExact(prev);
        }
        // 3) 接收方被禁言 → 拦（禁言期间任何人不得私信被禁言者）
        if (peer != null && chatFilter.isMuted(peer.getName())) {
            e.setCancelled(true);
            p.sendMessage("§c§l[私信] §f对方 §e" + peer.getName() + " §f已被禁言，暂时无法接收私信");
            return;
        }

        if (chatFilter.isPlayerWhitelisted(p.getName())) return;
        if (filterLinkInContent(p, raw)) {
            e.setCancelled(true);
            return;
        }
        // 记录会话（供 /r 判断接收方）；链接被拦则不记
        if (peer != null) {
            lastTellPeer.put(p.getName(), peer.getName());
            lastTellPeer.put(peer.getName(), p.getName());
        }
    }
    
    @EventHandler
    public void onSignChange(org.bukkit.event.block.SignChangeEvent e) {
        Player p = e.getPlayer();
        if (isFrozen(p)) return;
        if (chatFilter == null || !chatFilter.isEnabled()) return;
        if (chatFilter.isPlayerWhitelisted(p.getName())) return;
        String content = e.getLine(0) + e.getLine(1) + e.getLine(2) + e.getLine(3);
        if (filterLinkInContent(p, content)) e.setCancelled(true);
    }
    
    @EventHandler
    public void onPlayerEditBook(org.bukkit.event.player.PlayerEditBookEvent e) {
        Player p = e.getPlayer();
        if (isFrozen(p)) return;
        if (chatFilter == null || !chatFilter.isEnabled()) return;
        if (chatFilter.isPlayerWhitelisted(p.getName())) return;
        StringBuilder content = new StringBuilder();
        // Paper 1.21.4: PlayerEditBookEvent 用 getNewBook() 取 ItemStack
        // 通过反射调用 getNewBook() 因为 Paper API 未公开此方法
        try {
            java.lang.reflect.Method m = e.getClass().getMethod("getNewBook");
            org.bukkit.inventory.ItemStack newBook = (org.bukkit.inventory.ItemStack) m.invoke(e);
            if (newBook != null && newBook.hasItemMeta() && newBook.getItemMeta() instanceof org.bukkit.inventory.meta.BookMeta) {
                for (String page : ((org.bukkit.inventory.meta.BookMeta)newBook.getItemMeta()).getPages()) {
                    content.append(page).append("\n");
                }
            }
        } catch (Exception ex) {
            // 反射失败，不做拦截
        }
        if (content.length() > 0 && filterLinkInContent(p, content.toString())) e.setCancelled(true);
    }
    
    @EventHandler
    public void onBlockPlace(BlockPlaceEvent e) {
        if (isFrozen(e.getPlayer())) {
            e.setCancelled(true);
            return;
        }
        // ★ 第30批：拉黑玩家禁止放置方块（兜底）
        if (isBlacklisted(e.getPlayer())) {
            e.setCancelled(true);
            e.getPlayer().sendMessage("§c§l[罪人] §f你已被拉黑，禁止放置方块");
            return;
        }
    }

    // ★ 未登录(冻结)玩家只允许「与注册登录直接相关」的命令（含中文版）：
    //   注册/登录 : /login(/登录)  /l  /reg(/注册)  /sdf1_login reset
    //   正版验证  : /mslogin(/正版)          —— 微软 OAuth 是登录的替代路径
    //   找回密码  : /找回密码                 —— 忘密自救，登录的前置
    //   Web令牌   : /web(/控制台)            —— Web 端登录令牌生成
    //   1) 堵住"没登录却能跑 /protect 等管理命令"的越权口子；
    //   2) 其余命令（改密码/2fa/删除账号/通过/拒绝/help/绑定邮箱等）
    //      一律移到登录之后，避免未登录试探插件面；
    //   3) /sdf1_login 是多子命令容器，只放行 reset 子命令（见下方闸门逐条判定）。
    private static final Set<String> FROZEN_ALLOWED_CMDS = new HashSet<>(java.util.Arrays.asList(
            "l", "login", "reg", "sdf1_login",
            "注册", "登录",
            "mslogin", "正版", "gl", "github", "gitee", "steam", "discord", "gitlab",
            "找回密码",
            "web", "控制台"));

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onFrozenCommandGuard(org.bukkit.event.player.PlayerCommandPreprocessEvent e) {
        if (e.isCancelled()) return;
        Player p = e.getPlayer();
        if (!isFrozen(p)) return;
        String msg = e.getMessage().trim();
        if (msg.isEmpty() || msg.charAt(0) != '/') return;
        String body = msg.substring(1).trim().toLowerCase();
        if (body.isEmpty()) return;
        String[] parts = body.split(" ", 3);
        String cmd = parts[0];
        // /sdf1_login 只放行 reset（找回密码），其余子命令（email/reload/sign/pw…）一律拦
        if (cmd.equals("sdf1_login")) {
            if (parts.length >= 2 && parts[1].equals("reset")) return;
            e.setCancelled(true);
            p.sendMessage("§c§l[登录] §f你还未登录，未登录仅允许 §e/sdf1_login reset §f找回密码。请先使用 §e/l <密码> §f登录");
            return;
        }
        if (FROZEN_ALLOWED_CMDS.contains(cmd)) return;
        e.setCancelled(true);
        p.sendMessage("§c§l[登录] §f你还未登录，无法使用该命令。请先使用 §e/l <密码> §f登录"
                + "§7（也可 §e/mslogin §7正版登录、§e/找回密码 §7、§e/web §7）");
    }

    // ★ /op 拦截（2026-10-08 第四轮）：按「启用状态」分支
    //   true  → 全拦（含已有 OP 玩家在游戏内 /op 给别人的直授路径），引导 opwl add / 改 json；
    //   false → 放开 /op，只做注册用户真实性校验：目标不是本服注册用户就拦下
    //           （防「后面这个玩家真的来了却自动获得 OP」），注册了就放行。
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onConsoleOpGuard(org.bukkit.event.server.ServerCommandEvent e) {
        if (e.isCancelled()) return;
        String raw = e.getCommand().trim();
        if (raw.isEmpty()) return;
        String lower = raw.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("minecraft:")) {
            raw = raw.substring(10);
            lower = lower.substring(10);
        }
        // 仅拦「op <玩家>」；op 单独（查列表）不拦
        if (!lower.equals("op") && !lower.startsWith("op ")) return;
        String[] p = raw.split("\\s+", 2);
        if (p.length < 2 || p[1].trim().isEmpty()) return; // 无参数，放行给原版
        String target = p[1].trim();

        boolean enabled = opWhiteListMgr != null
                && opWhiteListMgr.isEnabled();
        if (enabled) {
            // 启用：全拦，引导白名单通道
            e.setCancelled(true);
            CommandSender cs = e.getSender();
            cs.sendMessage("§c§l[OP白名单] §f白名单已接管原生 OP，请改用：");
            cs.sendMessage("§f  · 控制台 §e/opwl add <玩家> §7（仅本服注册用户）");
            cs.sendMessage("§f  · 直接编辑 §eplugins/Sdf1_login/OP白名单/opwl.json §7（强制手段，不查注册）");
            getLogger().info("[OP白名单] 拦截 /op " + target + " → 引导到 opwl add / 改 json");
            return;
        }
        // 未启用：只做注册真实性校验
        if (!isRegisteredPlayer(target)) {
            e.setCancelled(true);
            CommandSender cs = e.getSender();
            cs.sendMessage("§c[OP校验] §f" + target + " §c不是本服注册用户，禁止授予 OP。");
            cs.sendMessage("§7若其将来登录会触发注册，届时可再授权。");
            getLogger().info("[OP校验] /op " + target + " 被拦：非本服注册用户");
        }
    }

    /** 查目标是不是本服注册用户（OP 校验用；db 未就绪时保守返回 true 放行给原版处理） */
    private boolean isRegisteredPlayer(String name) {
        if (name == null || name.isEmpty()) return true;
        try {
            DatabaseManager db2 = getDb();
            if (db2 == null) return true;
            return db2.userExistsIgnoreCase(name);
        } catch (Throwable t) {
            getLogger().warning("[OP校验] 注册查询异常，放行: " + t.getMessage());
            return true;
        }
    }

    // ★ 拦截原版 /ban、/ban-ip 命令，补充广播封禁警告（覆盖永久/临时封禁）
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerCommandPreprocess(org.bukkit.event.player.PlayerCommandPreprocessEvent e) {
        if (e.isCancelled()) return;
        String msg = e.getMessage().trim();
        if (msg.isEmpty() || msg.charAt(0) != '/') return;
        handleBanCommand(msg.substring(1));
    }

    // ★ 拦截控制台 ban、ban-ip 命令（包括 minecraft:ban 形式）
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onServerCommand(org.bukkit.event.server.ServerCommandEvent e) {
        if (e.isCancelled()) return;
        handleBanCommand(e.getCommand().trim());
    }

    // =========================================================
    // ★ 问题4（2026-10-13）：控制台命令里的 @s 选择器报错中文化
    //   控制台不是玩家，原版只会甩一句 "No player was found"，
    //   这里在执行前拦下，用中文说清是哪条命令、哪个词、该怎么改。
    //   优先级 HIGH：早于原版执行，取消后原版提示不会出现。
    // =========================================================
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onConsoleSelfSelector(org.bukkit.event.server.ServerCommandEvent e) {
        if (e.isCancelled()) return;
        CommandSender cs = e.getSender();
        if (cs instanceof Player) return; // 玩家执行时 @s 合法
        String raw = e.getCommand().trim();
        if (raw.isEmpty()) return;
        String[] toks = raw.split("\\s+");
        String head = toks[0].toLowerCase(java.util.Locale.ROOT);
        if (head.startsWith("minecraft:")) head = head.substring(10);
        // execute 链静态扫描：@s 出现在任何 as 之前 = 指向控制台自身 → 拦截提示；
        //   出现在 as 之后 = 指向被 as 的实体，合法放行。
        // ★ 问题1（2026-10-14）：原实现对 head=execute 一刀切 return，
        //   execute at @s run say 123 这类从控制台发出原版【静默无输出】，
        //   插件完全没监管 —— 现扫到就拦，给中文改法提示。
        if (head.equals("execute")) {
            int eIdx = -1;
            // ★ 第十五批（2026-10-14）执行者状态机（修第十四批 asSeen 布尔残留）：
            //   executorIsEntity=false 时当前执行者是控制台（非实体），链上任何 @s
            //   都解析不到 → 原版整条【静默中止】；只有 as <实体/选择器> 才把执行者
            //   换成实体，positioned/rotated as 只取位置朝向、不换执行者。
            //   `execute as @s run say 1`（生产复现指令）在旧代码里 asSeen 已置真
            //   而被放行 → 原版静默失败没人管，现拦下给中文改法。
            boolean executorIsEntity = false;
            for (int i = 1; i < toks.length; i++) {
                String t = toks[i].toLowerCase(java.util.Locale.ROOT);
                if (t.equals("as")) {
                    if (i + 1 >= toks.length) break;
                    // positioned as / rotated as 的 as 不改执行者
                    boolean passiveAs = i > 1
                            && (toks[i - 1].equalsIgnoreCase("positioned")
                                || toks[i - 1].equalsIgnoreCase("rotated"));
                    String tgt = toks[i + 1].toLowerCase(java.util.Locale.ROOT);
                    if (tgt.equals("@s") || tgt.startsWith("@s[")) {
                        // as @s：@s 指向「当前执行者」——执行者还是控制台 → 拦；
                        //   执行者已是实体（如 as Steve 后再 as @s）→ 合法放行。
                        if (!executorIsEntity) { eIdx = i + 1; break; }
                        i++;
                        continue;
                    }
                    if (!passiveAs) executorIsEntity = true; // as <实体> → 执行者变实体
                    i++; // 跳过 as 的目标 token，避免误判
                    continue;
                }
                if (t.equals("run")) {
                    if (i + 1 >= toks.length) break;
                    String nx = toks[i + 1].toLowerCase(java.util.Locale.ROOT);
                    if (nx.startsWith("minecraft:")) nx = nx.substring(10);
                    // run 后只有仍嵌套 execute 才继续扫；say/me/help 等文本命令里
                    // 的字面 @s 不是选择器，直接停（防误伤）
                    if (!nx.equals("execute")) break;
                    i++; // 跳过内层 execute 本身，继续扫下一段链
                    continue;
                }
                if (!executorIsEntity && (toks[i].equals("@s") || toks[i].startsWith("@s["))) {
                    eIdx = i;
                    break;
                }
            }
            if (eIdx < 0) return;
            // 命中的 @s 是否紧跟 as（execute as @s 形态，positioned/rotated as 除外）
            boolean asTarget = eIdx > 1 && toks[eIdx - 1].equalsIgnoreCase("as")
                    && !(eIdx > 2 && (toks[eIdx - 2].equalsIgnoreCase("positioned")
                        || toks[eIdx - 2].equalsIgnoreCase("rotated")));
            e.setCancelled(true);
            cs.sendMessage("§c§l[命令未执行] §f/" + raw);
            if (asTarget) {
                cs.sendMessage("§c原因: §f§eexecute as @s §f—— @s 指向「当前执行者」，"
                        + "而控制台不是实体，原版会静默中止整条指令。");
            } else {
                cs.sendMessage("§c原因: §f第 " + eIdx + " 个参数 §e" + toks[eIdx]
                        + " §f是 @s（=执行者自己），但控制台不是玩家，没有“自己”可指。");
            }
            cs.sendMessage("§7原版此情况【静默无输出】：execute 的 @s 解析不到就直接中止，不报任何错。");
            cs.sendMessage("§7改法三选一:");
            cs.sendMessage("§7  · 想对该玩家执行 → 直接写玩家名，如 §e/execute at Steve run say 123");
            cs.sendMessage("§7  · 想对全体在线玩家 → 换成 §e@a");
            cs.sendMessage("§7  · 想让某个玩家自己执行 → 用 §e/execute as <玩家> run §7加原命令");
            getLogger().info("[命令] 控制台 execute 链含 @s 被拦: " + raw
                    + (asTarget ? "（execute as @s 指向控制台自身）"
                            : "（@s 在执行者变为实体之前）"));
            return;
        }
        // 纯文本广播命令：@s 是要发出去的字面文字，不是选择器，不拦
        if (head.equals("say") || head.equals("me") || head.equals("teammsg")
                || head.equals("tm") || head.equals("help") || head.equals("?")) {
            return;
        }
        // 找第一个 @s 选择器（含 @s[...] 形态）
        int idx = -1;
        for (int i = 1; i < toks.length; i++) {
            if (toks[i].equals("@s") || toks[i].startsWith("@s[")) {
                idx = i;
                break;
            }
        }
        if (idx < 0) return;
        e.setCancelled(true);
        cs.sendMessage("§c§l[命令未执行] §f/" + raw);
        cs.sendMessage("§c原因: §f第 " + idx + " 个参数 §e" + toks[idx]
                + " §f是 @s（=执行者自己），但控制台不是玩家，没有“自己”可指。");
        cs.sendMessage("§7原版只会报: No player was found（没找到玩家），不说是哪句出的问题。");
        cs.sendMessage("§7改法三选一:");
        cs.sendMessage("§7  · 想对该玩家执行 → 直接写玩家名，如 §e/clear Steve minecraft:creeper_spawn_egg");
        cs.sendMessage("§7  · 想对全体在线玩家 → 换成 §e@a");
        cs.sendMessage("§7  · 想让某个玩家自己执行 → 用 §e/execute as <玩家> run §7加原命令");
        getLogger().info("[命令] 控制台命令含 @s 被拦: " + raw + "（控制台无执行者自身）");
    }

    // =========================================================
    // ★ 任务50：无感切换 —— 服务端接管聊天栏 "/指令"
    //   · 命中服务器指令（含原版 + 插件）→ 直接执行
    //   · 指令名大小写不敏感（/SDF1_login 与 /sdf1_login 等价）
    //   · 未命中 → 取消事件（压制原生 "Unknown command"），
    //     按普通聊天经插件聊天管道转发公屏
    //   优先级 LOWEST：必须在服务端处理命令之前拦截，
    //   MONITOR 太晚（命令已执行/已返回 unknown）。
    // =========================================================


    /**
     * 把「未命中指令」的文本当作玩家聊天，走插件既有聊天管道
     * （验证码 / 敏感词过滤 / 自定义格式 / 其它插件监听）。
     */
    /**
     * 把「未命中指令」的文本当作玩家聊天，走插件既有聊天管道
     * （验证码 / 敏感词过滤 / 自定义格式 / 其它插件监听）。
     * Paper 26.x 已弃用 AsyncPlayerChatEvent，改用 AsyncChatEvent。
     */
    /**
     * 把「未命中指令」的文本当作玩家聊天，走插件既有聊天管道
     * （验证码 / 敏感词过滤 / 自定义格式 / 其它插件监听）。
     *
     * ★ Paper 26.x 真实签名（已从 paper-api-26.2 字节码核实）：
     *   AsyncChatEvent(boolean async, Player, Set&lt;Audience&gt;,
     *                  ChatRenderer, Component message,
     *                  Component originalMessage, SignedMessage)
     *   父类 AbstractChatEvent 提供 message():Component /
     *   viewers():Set&lt;Audience&gt; / setCancelled(boolean)。
     *   旧版 AsyncPlayerChatEvent(String) 构造与 getRecipients() 已不存在。
     */
    private void forwardAsChat(Player p, String text) {
        if (text == null || text.isEmpty()) return;
        try {
            net.kyori.adventure.text.Component msg =
                    net.kyori.adventure.text.Component.text(text);
            io.papermc.paper.event.player.AsyncChatEvent ev =
                    new io.papermc.paper.event.player.AsyncChatEvent(
                            false, p,
                            java.util.Collections.emptySet(),
                            null, msg, msg, null);
            Bukkit.getPluginManager().callEvent(ev);
            if (ev.isCancelled()) return;

            java.util.Set<net.kyori.adventure.audience.Audience> rs =
                    ev.viewers();
            if (rs == null || rs.isEmpty()) {
                java.util.Set<net.kyori.adventure.audience.Audience> all =
                        new java.util.HashSet<>();
                for (Player o : Bukkit.getOnlinePlayers())
                    all.add(o);
                rs = all;
            }
            for (net.kyori.adventure.audience.Audience a : rs)
                a.sendMessage(p.displayName()
                        .append(net.kyori.adventure.text.Component.text(
                                "§r: "))
                        .append(ev.message()));
        } catch (Throwable t) {
            getLogger().warning("[无感切换] 转发聊天失败: "
                    + t.getMessage());
            for (Player o : Bukkit.getOnlinePlayers())
                o.sendMessage("§f" + p.getName() + "§r: " + text);
        }
    }

    // =========================================================
    // ★ 任务48：改判系统 + 注册校验（原版 /ban 执行前拦截）
    //   优先级 HIGH —— 早于 MONITOR 的 handleBanCommand，
    //   取消后原版命令根本不执行 => 天然压制 MC 原生提示。
    // =========================================================
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlayerBanGuard(
            org.bukkit.event.player.PlayerCommandPreprocessEvent e) {
        if (e.isCancelled()) return;
        String msg = e.getMessage().trim();
        if (msg.isEmpty() || msg.charAt(0) != '/') return;
        if (!guardVanillaBan(e.getPlayer(), msg.substring(1)))
            e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onConsoleBanGuard(
            org.bukkit.event.server.ServerCommandEvent e) {
        if (e.isCancelled()) return;
        if (!guardVanillaBan(e.getSender(), e.getCommand().trim()))
            e.setCancelled(true);
    }

    /**
     * 原版 /ban、/ban-ip 前置守卫。
     * 返回 true = 放行交回原版；false = 已处理/已拒绝（调用方取消事件）。
     */
    private boolean guardVanillaBan(CommandSender sender,
                                    String rawCommand) {
        if (rawCommand == null || rawCommand.isEmpty()) return true;

        // ★ 125 续15l-3/7c 通配封禁优先拦截：ban steve_* 等含 * 的目标由本管理器接管，
        // 主号（去掉 *）同步进 MC banned-players，小号靠 通配封禁.json 兜底；
        // 直接取消事件，不交还原版（原版会报 Unknown player）。
        // 主号封禁后由 PlayerPreLoginEvent 路径统一广播 + PHP 同步，这里不再单独 broadcastBanWarning。
        if (wildcardBanManager != null && wildcardBanManager.guardWildcardBan(sender, rawCommand)) {
            return false;
        }

        String lower = rawCommand.toLowerCase();
        // 兼容 minecraft:ban / minecraft:ban-ip 形式
        if (lower.startsWith("minecraft:")) {
            rawCommand = rawCommand.substring(10);
            lower = lower.substring(10);
        }
        boolean isNameBan = lower.equals("ban")
                || lower.startsWith("ban ");
        boolean isIpBan = lower.equals("ban-ip")
                || lower.startsWith("ban-ip ")
                || lower.equals("banip")
                || lower.startsWith("banip ");
        if (!isNameBan && !isIpBan) return true;   // 非封禁命令放行

        String[] parts = rawCommand.split("\\s+");
        if (parts.length < 2) return true;          // 参数不足交回原版提示
        String target = parts[1];
        if (isIpTarget(target)) return true;        // 纯 IP 目标不校验注册

        // 无权限玩家直接交回原版（原版自行拒绝），不泄露注册信息
        if (sender instanceof Player && !isPrivileged(sender)
                && !sender.hasPermission("minecraft:ban")
                && !sender.hasPermission("minecraft:op")) {
            return true;
        }

        // ---- 1) 注册校验：未注册 -> 拒绝并提示 ----
        if (!ensureRegistered(sender, target)) return false;

        // ---- 2) 改判：目标处于「生效中的临时封禁」时，
        //         原版 /ban 直接改判为永久封禁 ----
        if (isNameBan) {
            try {
                org.bukkit.BanEntry<?> old =
                        Bukkit.getBanList(org.bukkit.BanList.Type.NAME)
                                .getBanEntry(target);
                java.util.Date exp = old == null
                        ? null : old.getExpiration();
                if (exp != null
                        && exp.getTime() > System.currentTimeMillis()) {
                    StringBuilder rb = new StringBuilder();
                    for (int i = 2; i < parts.length; i++) {
                        if (rb.length() > 0) rb.append(' ');
                        rb.append(parts[i]);
                    }
                    String reason = rb.length() > 0 ? rb.toString()
                            : "违反服务器规则（临时封禁改判为永久）";
                    // 取消原版执行 -> 原生 "Banned player ..." 不再出现
                    applyBan(sender, target, reason, null);
                    sender.sendMessage(
                            "§6§l[改判] §f目标 §e" + target
                                    + " §f正处于临时封禁中，"
                                    + "§c已直接改判为永久封禁");
                    return false;
                }
            } catch (Exception ex) {
                getLogger().warning("[改判] 读取封禁条目异常: "
                        + ex.getMessage());
            }
        }
        return true;
    }

    // =========================================================
    // ★ 任务50（2026-10-03 修正）：无感切换 —— 服务端接管聊天栏 "/指令"
    //
    //   【为什么不能用 PlayerCommandPreprocessEvent】
    //   Paper 26.x 的命令分发已重构为 Brigadier：
    //     · net.minecraft.commands.Commands 走 PlayerCommandSendEvent
    //       + fillUsableCommands(命令可用性过滤)
    //     · PlayerCommandPreprocessEvent 只在
    //       ServerGamePacketListenerImpl 里作为「遗留兼容路径」保留，
    //       且 API 已标注 @Deprecated
    //   实测：处理器注册成功、代码在 JAR 内，但日志一行都打不出来
    //   -> 事件从未被调用，MONITOR/LOWEST 改优先级都无效。
    //
    //   【正确拦截点】
    //   org.bukkit.event.command.UnknownCommandEvent
    //     —— Paper 26.x 新链路里「未命中」的唯一拦截点，Cancellable，
    //        取消后服务端不再输出 "Unknown or incomplete command"。
    //
    //   · 命中指令（含原版 + 插件，大小写不敏感）-> 服务端自己执行，本插件不干预
    //   · 玩家未命中 -> 压制原生提示 + 相似指令建议；控制台未命中见下方任务50
    // =========================================================



    // =========================================================
    // ★ 任务50（2026-10-03 修正）：无感切换 —— 服务端接管聊天栏 "/指令"
    //
    //   【为什么 PlayerCommandPreprocessEvent 不再可用】
    //   Paper 26.x 把命令分发改成了 Brigadier：
    //     · net.minecraft.commands.Commands.sendCommands ->
    //       PlayerCommandSendEvent + fillUsableCommands（命令可用性过滤）
    //     · PlayerCommandPreprocessEvent 仅在
    //       ServerGamePacketListenerImpl 作为「遗留兼容路径」保留，
    //       API 已标注 @Deprecated
    //   实测：处理器注册成功、字节码在 JAR 内，但运行日志一行都打不出来
    //   -> 事件从未被调用，改 MONITOR/LOWEST 优先级均无效。
    //
    //   【26.2 可用拦截点】
    //   org.bukkit.event.command.UnknownCommandEvent
    //     · getCommandLine():String  玩家原始命令行
    //     · getSender():CommandSender
    //     · getMessage():Component   ★ 父类是 org.bukkit.event.Event，
    //       不能 setCancelled，但可以 setMessage() 改掉最终提示文案。
    //     改 message 为空 -> 服务端不再向玩家输出
    //     "Unknown or incomplete command"，压制原生 unknown。
    //
    //   · 命中指令（含原版 + 插件）-> 服务端自己执行，本插件不干预
    //   · 玩家未命中 -> 压制提示 + 回相似指令建议（不广播）
    //   · 控制台未命中分两类（2026-10-04 刷屏修复）：
    //       ① 首词是已注册指令根（execute/say/...）= 命令尝试
    //          -> 绝不广播，保留原声报错，同一条 5 分钟只放行一次
    //       ② 否则（中文 / 原生 JSON：title·tellraw 等）
    //          -> 按普通聊天广播（/conmsg 署名）；与 & 色码写法并存互不替代
    // =========================================================


    // =========================================================
    // ★ 任务50（2026-10-03 定案）：无感切换 —— 只接管 sdf1 系列 4 插件
    //
    //   【管辖范围：仅我们自己的 4 个插件】
    //     CY_beibao / sdf1 / Sdf1_game / Sdf1_login
    //     其余插件（LuckPerms 等）与原版指令一律不碰，
    //     绝不破坏别人的判断与拦截链。
    //
    //   【Paper 26.x 拦截点（javap 反汇编服务端字节码定案）】
    //     UnknownCommandEvent 唯一构造点 =
    //       Commands.finishParsing(ParseResults, String)
    //       玩家 + 控制台都走这里，是"未命中"的唯一拦截点。
    //       父类是 org.bukkit.event.Event（无 Cancellable），
    //       但 setMessage(String) 可改最终文案 -> 压制原生 unknown。
    //     （PlayerCommandSendEvent 只对玩家触发且 getCommands()
    //       返回 String 集合不可改写，故不用它做拦截。）
    //
    //   【三条分支】
    //     1) 命中我们 4 插件的指令（大小写不敏感）-> 直接执行
    //     2) 命中别人插件 / 原版指令 -> 完全不干预
    //     3) 确实啥都没命中 -> 压制原生 unknown，
    //        把我们 4 插件注册的指令清单回给玩家，由玩家手动执行
    //
    //   ★ 控制台不接管：控制台输错是运维操作，必须保留原声报错。
    // =========================================================

    /** 我们自己的 4 个插件名（小写比较） */
    private static final Set<String> OWN_PLUGIN_NAMES = new HashSet<>(
            java.util.Arrays.asList("cy_beibao", "sdf1", "sdf1_game",
                    "sdf1_login"));

    /**
     * 管理类指令：普通玩家敲了也没用（会被 isAdmin/isPrivileged 拦），
     * 所以在"你是不是想输入"的建议里对非管理员隐藏，避免误导。
     * 依据 plugin.yml 的 permission 声明 + 代码里的 isAdmin/isPrivileged 判定整理。
     */
    private static final Set<String> ADMIN_ONLY = new HashSet<>(
            java.util.Arrays.asList(
                    // 封禁 / 改判 / 注销
                    "tempban", "tempbanip", "banip", "banget", "whois", "clear",
                    "cleartake", "清空队列",
                    "resumequeue", "恢复队列",
                    // 在线玩家列表 / 查封禁（32批最小化信息披露：非 OP 走近似建议流）
                    "who", "banget",
                    // 账号管理
                    "删除", "删除账号", "通过", "拒绝", "accept", "deny",
                    "printer", "take", "give",
                    // 聊天 / 清理 / 菜单
                    "chat", "聊天", "menu", "垃圾清理", "recycle",
                    // ★ 31批：/json（OP 以上才能用 JSON 构造器，非 OP 在近似建议里拿掉）
                    "json",
                    // 系统运维
                    "update", "import",
                    // 商店 / 领地运营
                    "shopadd", "shopdel", "landrec",
                    // 插件默认 OP 的管理入口
                    "quiz", "出题", "treasure", "寻宝"));

    /** 控制台发言署名（/conmsg 设置），null=用默认"管理员" */
    private volatile String consoleName = null;

    /** 控制台"命令尝试"的节流窗口：同一条 5 分钟内只提示一次 */
    private static final long CONSOLE_MISS_WARN_MS = 5L * 60L * 1000L;

    /** 命令行 -> 上次放行时间（防别的插件反复 dispatch 刷日志） */
    private final java.util.concurrent.ConcurrentHashMap<String, Long>
            consoleMissWarnAt = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Brigadier 命令分发器（Paper 26.x 唯一能拿到「指令树」的入口）。
     * 反射 NMS 取，取不到则「中文友好报错」整体降级为原生报错。
     */
    private volatile CommandDispatcher<CommandSourceStack> brigDispatcher;
    private volatile boolean brigDispatcherResolved;

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onUnknownCommand(
            org.bukkit.event.command.UnknownCommandEvent e) {
        // ★ 控制台与玩家走同一条 finishParsing -> callEvent 路径，
        //   这里不做 sender 类型限制，两者都要接管。
        org.bukkit.command.CommandSender sender = e.getSender();
        if (sender == null) return;

        String body = e.getCommandLine();
        if (body == null) return;
        body = body.trim();
        // ★ 问题2 补刀（2026-10-14 生产 14:50:22 实证，第十五批）：
        //   commandLine 原样就是空串时（原生报错 "<--[HERE]" 缩进为 0 = 位置 0），
        //   旧代码第一个 isEmpty() 直接 return 不压制 → Paper 原生
        //   "Unknown or incomplete command" 照样溜给运维。
        //   现统一：先去开头斜杠，凡是"最终为空"（空串 / 纯空白 / 仅"/"）
        //   一律 suppressUnknown 压掉原生报错 + 中文提示正确写法。
        if (!body.isEmpty() && body.charAt(0) == '/') body = body.substring(1).trim();
        if (body.isEmpty()) {
            suppressUnknown(e);
            if (sender instanceof Player) {
                sender.sendMessage("§c§l[命令未执行] §7命令为空（只有 §f/ §7或什么都没输），"
                        + "请输入完整指令，如 §f/list§7、§f/tpa Steve");
            } else {
                sender.sendMessage("§c§l[命令未执行] §7命令为空：控制台直接输入指令名即可（无需斜杠），"
                        + "如 §flist§7、§fsay 你好");
            }
            getLogger().info("[无感切换] 空指令(空串或仅斜杠)已拦下并中文化: "
                    + String.valueOf(e.getCommandLine()));
            return;
        }

        // ---- 0) 诊断日志：确认本处理器是否真的被触发 ----
        boolean isPlayer = sender instanceof Player;
        String senderTag = isPlayer
                ? ("玩家/" + ((Player) sender).getName())
                : sender.getClass().getSimpleName();

        // ---- 0.5) 控制台专属指令（conmsg / opwl）----
        // ★ 2026-10-08 最小化信息透露：这俩指令已从 plugin.yml 摘除，
        //   玩家敲它 = 与「不存在的指令」完全一样（走下面第 3 步：压制原生 unknown
        //   报错、相似建议里也永远不含它们），绝不再回「仅控制台可用 / 需要控台权限」
        //   —— 那等于告诉玩家「有指令、只是你没权限」，反而会勾起攻打控制台抢权限。
        //   控制台侧则在这里就地接管执行，功能不变。
        if (!isPlayer && dispatchConsoleOnlyCommand(sender, body)) {
            suppressUnknown(e);
            getLogger().info("[无感切换] 控制台专属指令已执行: \"" + body + "\"");
            return;
        }

        // ---- 1) 命中我们 4 插件的指令 -> 大小写不敏感直接执行 ----
        if (dispatchOwnCommand(sender, body)) {
            getLogger().info("[无感切换] 已接管并执行: \"" + body
                    + "\"  来源=" + senderTag);
            suppressUnknown(e);
            return;
        }

        // ---- 1.5) 原版 title/tellraw 报错 -> /json 构造器接管并提取用户原文 ----
        //（26批 任务170：玩家 JSON 写错时不再干看原版报错，直接拉起可视化编辑器）
        // ★ 30批：/json 构造器权限调到 OP 以上（与原版 /title、/tellraw 对齐）——
        //   非 OP 玩家打 title/tellraw → 交还原版报错（原生已自带「无权限」文案），
        //   不再被本构造器接管。
        // ★ 31批：title 接管收窄——OP 玩家打 title/tellraw 时：
        //   ① 载荷是 JSON（以 { 开头）→ 接管进构造器（预填原文 + 直接打开）；
        //   ② 载荷非 JSON（缺括号/转义符/乱填中文等语法错）→ **不接管、不弹构造器**，
        //      但仍压制原生 "<--[HERE]" 语法报错（交给「近似指令建议」风格处理，
        //      玩家不会被强制拉起可视化编辑器，体验更自然）。
        if (isPlayer && jsonGui != null && ((Player) sender).isOp()) {
            String lowerBody = body.toLowerCase(java.util.Locale.ROOT);
            boolean isTitleOrTellraw =
                    lowerBody.startsWith("tellraw ") || lowerBody.startsWith("title ");
            if (isTitleOrTellraw) {
                boolean taken = jsonGui.tryTakeover((Player) sender, body);
                if (taken) {
                    // 接管成功 → 压掉原生报错 + 开构造器
                    suppressUnknown(e);
                    getLogger().info("[无感切换] title/tellraw JSON报错已接管进JSON构造器: \""
                            + body + "\"");
                    return;
                } else {
                    // ★ 31批：未接管（非 JSON 载荷的语法错）→ 仍压掉原生报错，
                    //   走「近似指令建议」风格提示，不弹构造器、不预填
                    suppressUnknown(e);
                    sendSimilarHint((Player) sender, body);
                    getLogger().info("[无感切换] title/tellraw 非JSON语法错已压制+出近似建议: \""
                            + body + "\"");
                    return;
                }
            }
        }

        // ---- 2) 指令根存在，但参数不全/语法写错 -> 中文友好报错 ----
        //（2026-10-04 新功能，详见 buildFriendlySyntaxError 注释）
        if (looksLikeCommandAttempt(body)) {
            Component friendly = buildFriendlySyntaxError(e, body);
            if (friendly != null) {
                if (isPlayer) {
                    e.message(friendly);
                    getLogger().info("[无感切换] 玩家参数报错(已中文化): \""
                            + body + "\"");
                    return;
                }
                // 控制台：同一条 5 分钟只提示一次，
                // 防别的插件反复 dispatchCommand 把日志刷爆
                if (consoleMissAllowed(body)) {
                    e.message(friendly);
                    getLogger().info("[无感切换] 控制台参数报错(已中文化、已节流): \""
                            + body + "\"");
                } else {
                    suppressUnknown(e);
                }
                return;
            }
            // 分发器没拿到 -> 降级，继续走下面的原生分支
        }

        // ---- 3) 啥都没命中，按来源分流 ----
        if (isPlayer) {
            // 玩家端：压制原生提示 + 出相似指令建议
            //（像搜索引擎的"你是不是找 xxx"），不广播
            suppressUnknown(e);
            getLogger().info("[无感切换] 玩家未命中: \"" + body
                    + "\" -> 出相似建议");
            sendSimilarHint((Player) sender, body);
            return;
        }

        // 控制台端：分流逻辑独立成方法
        //（2026-10-04 刷屏修复，详见 handleConsoleMiss 注释）
        handleConsoleMiss(e, sender, body);
    }

    /**
     * 控制台未命中的分流（2026-10-04 刷屏修复）。
     *
     * <p><b>★ 为什么要分两类：</b>控制台这行文本有两种完全不同的来源 --
     * <ol>
     *   <li><b>命令尝试</b>：别的插件/函数用 dispatchCommand 反复打
     *       原生指令（生产服实测 247 条
     *       {@code execute store result bossbar ...}，每条都被当聊天
     *       Bukkit.broadcast 全服 -> 一直刷屏）。这类首词一定是
     *       <b>已注册的指令根</b>，绝不能广播。</li>
     *   <li><b>运维手打的话</b>：管理员在控制台敲一句中文/JSON 通知，
     *       首词不是任何指令 -> 才是真正的"控制台发言"，
     *       继续走 broadcastAsChat（/conmsg 署名）。</li>
     * </ol>
     *
     * <p><b>★ 命令尝试侧再叠一层节流：</b>同一条指令 5 分钟内只放行一次。
     *   放行时<b>故意不调用</b> suppressUnknown，让 Paper 原生
     *   "Unknown or incomplete command" 原样打给运维看；
     *   节流窗口内彻底静默，日志不再被同一条指令刷屏。
     */
    private void handleConsoleMiss(
            org.bukkit.event.command.UnknownCommandEvent e,
            org.bukkit.command.CommandSender sender, String body) {
        if (!looksLikeCommandAttempt(body)) {
            // ② 运维手打的话 -> 照旧转发为聊天（/conmsg 署名）
            suppressUnknown(e);
            getLogger().info("[无感切换] 控制台未命中(转发为聊天): \""
                    + body + "\"");
            broadcastAsChat(sender, body);
            return;
        }

        // ① 命令尝试 -> 绝不广播；同一条 5 分钟内只放行一次
        if (!consoleMissAllowed(body)) {
            // 节流窗口内：压掉原生报错，不打日志 -> 彻底静默
            suppressUnknown(e);
            return;
        }
        // 放行：不 suppress -> 保留原声报错（运维手误仍看得见）
        getLogger().info("[无感切换] 控制台命令尝试(未接管、未广播、已节流): \""
                + body + "\"");
    }

    /**
     * 判断控制台这行"未命中文本"是不是一次<b>命令尝试</b>。
     * 依据：首词（去掉命名空间前缀后）在命令映射里能查到 --
     * 说明指令根是存在的，只是参数不完整/子命令没命中，
     * 这是命令执行失败，绝不能当聊天广播。
     * 反之（中文、<b>原生 JSON</b> 通知等）才是运维手打的话。
     *
     * <p><b>★ 原生 JSON 永远会放行（2026-10-04 用户定案，勿删）：</b>
     *   MC 原生 title / tellraw / bossbar message 本来就吃 JSON 文本组件，
     *   运维把一整段原生 JSON 直接扔控制台必须原样解析发送；
     *   <b>& 色码是并存的另一套简易写法，不是 JSON 的替代品</b>
     *   （也就是说不用拆成一个个手工 &a&b）。
     */
    private boolean looksLikeCommandAttempt(String body) {
        try {
            if (body == null || body.isEmpty()) return false;

            // ★ 原生 JSON 快速通道（2026-10-04 用户定案，勿删）：
            //   原生 title/tellraw/bossbar 的 JSON 恰以 { 或 [ 开头，
            //   而任何指令根都不会以它们开头 -> 直接判“非命令”，
            //   交给 broadcastAsChat -> parseBody 的 Gson 层原样解析发送。
            //   这条前置也保证了 & 色码与 JSON 两套写法并存。
            char c0 = body.charAt(0);
            if (c0 == '{' || c0 == '[') return false;

            int sp = body.indexOf(' ');
            String label = (sp < 0 ? body : body.substring(0, sp)).trim();
            if (label.isEmpty()) return false;
            if (label.charAt(0) == '/') label = label.substring(1).trim();
            label = label.toLowerCase(java.util.Locale.ROOT);
            int colon = label.lastIndexOf(':');
            if (colon >= 0 && colon < label.length() - 1)
                label = label.substring(colon + 1);
            if (label.isEmpty()) return false;
            org.bukkit.command.CommandMap cm = Bukkit.getCommandMap();
            if (cm == null) return false;
            return cm.getCommand(label) != null
                    || cm.getCommand("minecraft:" + label) != null;
        } catch (Throwable t) {
            return false;
        }
    }


    /**
     * 控制台「命令尝试」的 5 分钟节流闸门。
     *
     * @return true = 本次允许提示；false = 还在窗口内，调用方应彻底静默
     */
    private boolean consoleMissAllowed(String body) {
        long now = System.currentTimeMillis();
        Long last = consoleMissWarnAt.get(body);
        if (last != null && now - last < CONSOLE_MISS_WARN_MS) return false;
        if (consoleMissWarnAt.size() > 256) consoleMissWarnAt.clear();
        consoleMissWarnAt.put(body, now);
        return true;
    }

    // =========================================================
    // ★ 2026-10-04 新功能：命令「参数不全 / 语法写错」的中文友好报错
    //
    //   【为什么需要】
    //   原生 finishParsing 只会甩一句 Unknown command
    //   + 一个 execute<---[HERE] 指针，玩家根本看不懂到底缺什么。
    //   尤其 execute / title 这种多参数指令，输一半必然报错。
    //
    //   【怎么做的】
    //   拿 Brigadier 的分发器把命令行**再 parse 一次**，
    //   判定顺序 100% 复刻 Paper 的 Commands.finishParsing：
    //     validateParseResults（reader 还有字 -> exceptions/range 判定）
    //     -> context.build -> ContextChain.tryFlatten（返回空 = 指令没写完）
    //   拿到精确的 CommandSyntaxException 后：
    //     · 用 ex.getType() **身份比对** BUILT_IN_EXCEPTIONS 的单例
    //       -> 得到中文原因（不靠字符串匹配，稳）
    //     · ex.getInput()/getCursor() -> 复刻原版 <--[HERE] 指针
    //     · 解析出的最深节点/出错节点 -> 「后面还能填什么」
    //
    //   【铁律】
    //   任何一步失败都返回 null -> 调用方保持原生报错，
    //   绝不因为这个增强功能把报错弄丢。
    // =========================================================

    /**
     * 取 Brigadier 分发器（NMS 反射，只取一次）。
     * CraftServer#console (DedicatedServer)
     *   -> MinecraftServer#getCommands() -> Commands#getDispatcher()
     */
    private synchronized CommandDispatcher<CommandSourceStack>
            resolveBrigDispatcher() {
        if (brigDispatcherResolved) return brigDispatcher;
        brigDispatcherResolved = true;
        try {
            java.lang.reflect.Field f = Bukkit.getServer().getClass()
                    .getDeclaredField("console");
            f.setAccessible(true);
            Object dedicated = f.get(Bukkit.getServer());
            Object commands = dedicated.getClass()
                    .getMethod("getCommands").invoke(dedicated);
            Object disp = commands.getClass()
                    .getMethod("getDispatcher").invoke(commands);
            @SuppressWarnings("unchecked")
            CommandDispatcher<CommandSourceStack> d =
                    (CommandDispatcher<CommandSourceStack>) disp;
            brigDispatcher = d;
            getLogger().info("[命令报错] Brigadier 分发器就绪，"
                    + "参数不全/语法错会输出中文提示");
        } catch (Throwable t) {
            getLogger().warning("[命令报错] 取 Brigadier 分发器失败，"
                    + "报错保持原版样式: " + t);
        }
        return brigDispatcher;
    }

    /** 在 dispatcher 根节点下找指令根（兼容命名空间前缀） */
    private CommandNode<CommandSourceStack> findRootNode(
            CommandDispatcher<CommandSourceStack> disp, String label) {
        if (label == null || label.isEmpty()) return null;
        CommandNode<CommandSourceStack> n = disp.getRoot().getChild(label);
        if (n != null) return n;
        n = disp.getRoot().getChild("minecraft:" + label);
        if (n != null) return n;
        for (CommandNode<CommandSourceStack> c : disp.getRoot().getChildren()) {
            String nm = c.getName();
            if (nm != null && nm.endsWith(":" + label)) return c;
        }
        return null;
    }

    /**
     * 把「指令存在但参数有问题」翻译成中文报错组件。
     *
     * @return null = 放弃增强，调用方保持原生报错
     */
    private Component buildFriendlySyntaxError(
            org.bukkit.event.command.UnknownCommandEvent e, String body) {
        try {
            // spigot.yml 的 unknown-command 被清空 = 运维明确要求不出提示，不越权
            if (e.message() == null) return null;

            CommandSourceStack css = e.getCommandSource();
            if (css == null) return null;
            CommandDispatcher<CommandSourceStack> disp = resolveBrigDispatcher();
            if (disp == null) return null;

            // ---- 0) 指令根必须存在，且当前来源有权限用 ----
            //      没权限时原版是「未知命令」，我们保持一致，不泄露指令存在性
            String rootLabel = body;
            int sp0 = rootLabel.indexOf(' ');
            if (sp0 >= 0) rootLabel = rootLabel.substring(0, sp0);
            rootLabel = rootLabel.trim().toLowerCase(java.util.Locale.ROOT);
            CommandNode<CommandSourceStack> rootNode =
                    findRootNode(disp, rootLabel);
            if (rootNode == null) return null;
            if (!rootNode.canUse(css)) return null;

            // ---- 1) 复刻 finishParsing，拿到精确异常 ----
            ParseResults<CommandSourceStack> pr = disp.parse(body, css);
            CommandSyntaxException ex = null;
            boolean incomplete = false;
            if (pr.getReader().canRead()) {
                if (pr.getExceptions().size() == 1) {
                    ex = pr.getExceptions().values().iterator().next();
                } else if (pr.getContext().getRange().isEmpty()) {
                    ex = CommandSyntaxException.BUILT_IN_EXCEPTIONS
                            .dispatcherUnknownCommand()
                            .createWithContext(pr.getReader());
                } else {
                    ex = CommandSyntaxException.BUILT_IN_EXCEPTIONS
                            .dispatcherUnknownArgument()
                            .createWithContext(pr.getReader());
                }
            } else {
                CommandContext<CommandSourceStack> ctx =
                        pr.getContext().build(body);
                if (!ContextChain.tryFlatten(ctx).isPresent()) {
                    incomplete = true;
                    ex = CommandSyntaxException.BUILT_IN_EXCEPTIONS
                            .dispatcherUnknownCommand()
                            .createWithContext(pr.getReader());
                }
            }
            if (ex == null) return null; // 其实是合法命令，本不该走到这

            // ---- 2) 中文原因（认不出类型才回退到原生那行）----
            String reason = explainSyntaxByType(ex, incomplete);
            boolean typed = reason != null;
            if (reason == null) reason = explainSyntaxFallback(ex);
            if (reason == null) reason = "参数写法有误";

            TextComponent.Builder b = Component.text();
            b.append(Component.text("✗ 命令用法有误 ", NamedTextColor.RED)
                    .decorate(TextDecoration.BOLD));
            b.append(Component.text(reason, NamedTextColor.YELLOW));

            // 类型没识别出来时，把原生那行补上（客户端会自己本地化，信息不丢）
            if (!typed) {
                Component origin = nativeReasonLine(e);
                if (origin != null) {
                    b.append(Component.newline());
                    b.append(origin);
                }
            }

            Component ptr = renderPointer(ex.getInput(), ex.getCursor());
            if (ptr != null) {
                b.append(Component.newline());
                b.append(ptr);
            }

            Component hint = buildNextHint(pr, css);
            if (hint != null) {
                b.append(Component.newline());
                b.append(hint);
            }

            // 最后补一行「看得懂的实例」（权限门见 buildExampleLine）
            Component example = buildExampleLine(e, rootLabel);
            if (example != null) {
                b.append(Component.newline());
                b.append(example);
            }
            return b.build();
        } catch (Throwable t) {
            getLogger().info("[命令报错] 中文化失败，降级为原版: " + t);
            return null;
        }
    }


    // =========================================================
    // ★ 2026-10-04 第二轮：报错里补「最小标准实例 + 一句话用法」
    //
    //   用户原话：干巴巴的参数提示看不懂，
    //   要的是 /title @a title {"text":"你好世界"} 向所有人发送一个大标题
    //   这种「示例 + 一句话」的写法。
    //
    //   ★ 权限门（用户定案，别改）：
    //     · 控制台  -> **无条件**展示
    //     · 玩家    -> **必须 OP**（或显式授权
    //                   sdf1.command.usageexample），否则普通玩家
    //                   照着示例就能学走 give/op/execute 这类命令的
    //                   完整写法，麻烦就大了
    //     · 命令方块 -> 一律不给（它不是"管理员"）
    // ========================================================= */

    /** 指令根(小写、无命名空间) -> {最小标准示例, 一句话用法} */
    private static final Map<String, String[]> CMD_EXAMPLES =
            new HashMap<>();

    static {
        cmdExample("title",
                "/title @a title {\"text\":\"你好世界\"}",
                "向所有人显示一条大标题；类型可换 subtitle(副标题)、actionbar(操作栏)、times(时长)");
        cmdExample("tellraw",
                "/tellraw @a {\"text\":\"你好世界\"}",
                "向所有人发送一条 JSON 文本消息，不带聊天框的说话人前缀");
        cmdExample("execute",
                "/execute as @a run say 你好",
                "先把执行者换成 @a 再跑命令：as=由谁执行，run=执行什么，判断条件写 if/unless");
        cmdExample("bossbar",
                "/bossbar add demo:bar 100 {\"text\":\"血量\"}",
                "新建一条满值 100 的 BOSS 血条，后面可用 set/remove/value 调整");
        cmdExample("give", "/give @s diamond 64",
                "给自己 64 个钻石，最后那个数字是数量");
        cmdExample("summon", "/summon zombie ~ ~ ~",
                "在脚下坐标生成一只僵尸，末尾还能接 NBT 数据");
        cmdExample("effect", "/effect give @s speed 30 1",
                "给自己 30 秒的速度 II；最后的数字是等级减 1，填 0 就是 I 级");
        cmdExample("gamemode", "/gamemode creative @s",
                "把自己切换成创造模式（survival / adventure / spectator 同理）");
        cmdExample("tp", "/tp @s ~ ~10 ~",
                "把自己传送到正上方 10 格，~ 表示相对当前坐标的偏移");
        cmdExample("teleport", "/teleport @s ~ ~10 ~",
                "把自己传送到正上方 10 格，~ 表示相对当前坐标的偏移");
        cmdExample("setblock", "/setblock ~ ~ ~ stone",
                "把自己所在位置的方块替换成石头");
        cmdExample("fill", "/fill ~ ~ ~ ~ ~3 ~ stone",
                "把自己到上方 3 格的这一长条区域全部填成石头");
        cmdExample("kill", "/kill @e[type=zombie]",
                "杀掉所有僵尸；@e 是全部实体，用 type= 只挑某一类");
        cmdExample("time", "/time set day",
                "把时间改成白天（night / midnight 同理）");
        cmdExample("weather", "/weather clear",
                "把天气改成晴天（rain 下雨、thunder 打雷）");
        cmdExample("difficulty", "/difficulty easy",
                "把难度改成简单（peaceful / normal / hard）");
        cmdExample("gamerule", "/gamerule doDaylightCycle false",
                "关掉昼夜自动更替，填 true 就是恢复");
        cmdExample("scoreboard",
                "/scoreboard objectives add demo dummy \"演示\"",
                "新建一个名叫 demo 的计分项，dummy 表示只能手动加减");
        cmdExample("team", "/team add 红队",
                "新建一个名叫「红队」的队伍");
        cmdExample("function", "/function demo:init",
                "一次性执行数据包里 demo:init 这个函数里的全部命令");
        cmdExample("particle", "/particle happy_villager ~ ~1 ~ 0 0 0 0.1 20",
                "在头顶撒 20 个粒子；后面依次是 位置、扩散范围、速度、数量");
        cmdExample("playsound",
                "/playsound entity.player.levelup master @s ~ ~ ~ 1 1",
                "给自己播一段升级音效，最后两个数字是音量和音调");
        cmdExample("xp", "/xp add @s 100 levels",
                "给自己加 100 级经验（写 points 加的才是经验条）");
        cmdExample("experience", "/experience add @s 100 levels",
                "给自己加 100 级经验（写 points 加的才是经验条）");
        cmdExample("enchant", "/enchant @s sharpness 5",
                "给手上拿着的武器附魔锋利 V");
        cmdExample("clear", "/clear @s",
                "清空自己的背包，后面可以只清某一类物品");
        cmdExample("spawnpoint", "/spawnpoint @s ~ ~ ~",
                "把自己的重生点设在当前位置");
        cmdExample("worldborder", "/worldborder set 1000",
                "把世界边界设成边长 1000 格");
        cmdExample("msg", "/msg Steve 你好",
                "私聊 Steve，只有他自己看得到");
        cmdExample("tell", "/tell Steve 你好",
                "私聊 Steve，只有他自己看得到");
        cmdExample("kick", "/kick Steve 先休息一下",
                "把 Steve 踢出服务器，后面那段字是踢人原因");
        cmdExample("data", "/data get entity @s",
                "读取自己的实体数据，后面还能跟字段路径取具体值");
        cmdExample("tag", "/tag @s add 试用",
                "给自己打一个名叫「试用」的标签");
        cmdExample("damage", "/damage @s 4",
                "让自己受到 4 点伤害，后面的数字是伤害值");
        cmdExample("op", "/op Steve",
                "把 Steve 提升成 OP 管理员");
        cmdExample("item",
                "/item replace entity @s weapon.mainhand with diamond",
                "把主手上的物品直接换成钻石");
    }

    private static void cmdExample(String cmd, String example, String desc) {
        CMD_EXAMPLES.put(cmd, new String[]{example, desc});
    }

    /**
     * 「标准示例 + 一句话用法」这一行。
     *
     * <p><b>★ 权限门（2026-10-04 用户定案，勿改）：</b>
     * <ul>
     *   <li><b>控制台 = 无条件展示</b>（RCON 同理）</li>
     *   <li><b>玩家 = 必须 OP</b>，或者显式拿到
     *       {@code sdf1.command.usageexample} 权限 —— 否则普通玩家
     *       照着示例就能学走 give / op / execute 的完整写法，麻烦大了</li>
     *   <li><b>命令方块 = 一律不给</b>，它不是管理员</li>
     * </ul>
     *
     * <p>没收录进 {@link #CMD_EXAMPLES} 的指令返回 null，
     * 那种情况仍由「后面可填」那一行兜底。
     */
    private Component buildExampleLine(
            org.bukkit.event.command.UnknownCommandEvent e, String rootLabel) {
        try {
            if (rootLabel == null || rootLabel.isEmpty()) return null;
            String[] ex = CMD_EXAMPLES.get(
                    rootLabel.toLowerCase(java.util.Locale.ROOT));
            if (ex == null || ex.length < 2) return null;

            org.bukkit.command.CommandSender sender = e.getSender();
            boolean allowed;
            if (sender instanceof Player) {
                allowed = sender.isOp()
                        || sender.hasPermission("minecraft.command.op")
                        || sender.hasPermission("sdf1.command.usageexample");
            } else if (sender instanceof org.bukkit.command.BlockCommandSender) {
                allowed = false; // 命令方块不算管理员
            } else {
                allowed = true;  // 控制台 / RCON：无条件
            }
            if (!allowed) return null;

            return Component.text()
                    .append(Component.text("标准示例: ", NamedTextColor.GOLD))
                    .append(Component.text(ex[0], NamedTextColor.WHITE))
                    .append(Component.text("   " + ex[1],
                            NamedTextColor.GRAY))
                    .build();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 按异常类型**身份比对**（BUILT_IN_EXCEPTIONS 返回的是单例）
     * 得到中文原因。认不出来返回 null，交给调用方用原生文案。
     */
    private String explainSyntaxByType(CommandSyntaxException ex,
                                       boolean incomplete) {
        try {
            BuiltInExceptionProvider b =
                    CommandSyntaxException.BUILT_IN_EXCEPTIONS;
            CommandExceptionType t = ex.getType();
            if (t == null) return null;
            if (t == b.dispatcherUnknownCommand())
                return incomplete
                        ? "指令不完整，后面还必须继续跟参数或子命令"
                        : "指令不存在，或者写法不对";
            if (t == b.dispatcherUnknownArgument())
                return "这一段参数不符合该指令要求的格式";
            if (t == b.dispatcherExpectedArgumentSeparator())
                return "参数之间要用空格隔开，这里有识别不了的多余内容";
            if (t == b.literalIncorrect())
                return "这个位置只能填固定的子命令";
            if (t == b.readerExpectedInt() || t == b.readerExpectedLong())
                return "这里要填一个整数";
            if (t == b.readerExpectedFloat() || t == b.readerExpectedDouble())
                return "这里要填一个小数";
            if (t == b.readerExpectedBool())
                return "这里要填 true 或 false";
            if (t == b.readerInvalidInt() || t == b.readerInvalidLong())
                return "这个值不是有效的整数";
            if (t == b.readerInvalidFloat() || t == b.readerInvalidDouble())
                return "这个值不是有效的小数";
            if (t == b.readerInvalidBool())
                return "真假值只能写 true 或 false";
            if (t == b.readerExpectedStartOfQuote())
                return "文本要用英文双引号 \" 包起来";
            if (t == b.readerExpectedEndOfQuote())
                return "英文双引号没有闭合";
            if (t == b.readerInvalidEscape())
                return "转义符写法有误";
            if (t == b.readerExpectedSymbol())
                return "缺了必要的符号或参数";
            if (t == b.dispatcherParseException())
                return "参数解析失败（多半是 JSON 写错了）";
            if (t == b.integerTooLow() || t == b.integerTooHigh()
                    || t == b.longTooLow() || t == b.longTooHigh()
                    || t == b.floatTooLow() || t == b.floatTooHigh()
                    || t == b.doubleTooLow() || t == b.doubleTooHigh())
                return "数值超出了允许范围";
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 类型没识别出来时的兜底：从原生错误文本里认 JSON 类错误。
     * 典型场景：title/tellraw/bossbar 的文本组件 JSON 写错。
     */
    private String explainSyntaxFallback(CommandSyntaxException ex) {
        try {
            String raw = ex.getRawMessage() == null
                    ? null : ex.getRawMessage().getString();
            String low = raw == null ? ""
                    : raw.toLowerCase(java.util.Locale.ROOT);
            if (low.contains("json") || low.contains("gson")
                    || low.contains("component") || low.contains("malformed")
                    || low.contains("begin_object") || low.contains("begin_array")
                    || low.contains("end of input")) {
                return "JSON 格式错误，文本组件写法不对";
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 取原生 message 里的「原因」那一行（结构 = [原因, 换行, 指针]） */
    private Component nativeReasonLine(
            org.bukkit.event.command.UnknownCommandEvent e) {
        try {
            Component m = e.message();
            if (m == null) return null;
            List<Component> kids = m.children();
            if (kids == null || kids.isEmpty()) return null;
            Component kid = kids.get(0);
            if (kid == null) return null;
            return Component.text().color(NamedTextColor.RED)
                    .append(kid).build();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 复刻原版 finishParsing 的出错指针（灰底 + 红色下划线 + &lt;--[HERE]）。
     * 这行是语言无关的，玩家一眼能看出断在哪。
     */
    private Component renderPointer(String input, int cursor) {
        try {
            if (input == null || cursor < 0) return null;
            int shown = Math.min(input.length(), cursor);
            TextComponent.Builder line = Component.text();
            line.color(NamedTextColor.GRAY);
            if (shown > 10) line.append(Component.text("…"));
            line.append(Component.text(
                    input.substring(Math.max(0, shown - 10), shown)));
            if (shown < input.length()) {
                line.append(Component.text(input.substring(shown))
                        .color(NamedTextColor.RED)
                        .decorate(TextDecoration.UNDERLINED));
            }
            line.append(Component.text("<--[HERE]")
                    .color(NamedTextColor.RED)
                    .decorate(TextDecoration.ITALIC));
            return line.build();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 「下一步还能填什么」—— 这才是玩家真正需要的信息。
     * ① 有精确出错节点 -> 直接说这个位置该填什么（带示例）
     * ② 指令本身没写完 -> 列出后面可接的子命令/参数
     */
    private Component buildNextHint(ParseResults<CommandSourceStack> pr,
                                    CommandSourceStack css) {
        try {
            // ① 出错节点
            if (pr.getExceptions().size() == 1) {
                CommandNode<CommandSourceStack> bad =
                        pr.getExceptions().keySet().iterator().next();
                if (bad instanceof LiteralCommandNode) {
                    return Component.text()
                            .append(Component.text("这里只能填子命令: ",
                                    NamedTextColor.GRAY))
                            .append(Component.text(bad.getName(),
                                    NamedTextColor.WHITE))
                            .build();
                }
                if (bad instanceof ArgumentCommandNode) {
                    ArgumentCommandNode<?, ?> an =
                            (ArgumentCommandNode<?, ?>) bad;
                    TextComponent.Builder hb = Component.text();
                    hb.append(Component.text("这里需要参数 ",
                            NamedTextColor.GRAY));
                    hb.append(Component.text(an.getUsageText(),
                            NamedTextColor.WHITE));
                    Collection<String> examples = an.getExamples();
                    if (examples != null && !examples.isEmpty()) {
                        List<String> sample = new ArrayList<>();
                        for (String s : examples) {
                            if (s == null || s.isEmpty()) continue;
                            sample.add(s);
                            if (sample.size() >= 4) break;
                        }
                        if (!sample.isEmpty()) {
                            hb.append(Component.text("，例如 ",
                                    NamedTextColor.GRAY));
                            hb.append(Component.text(
                                    String.join(" / ", sample),
                                    NamedTextColor.WHITE));
                        }
                    }
                    return hb.build();
                }
            }

            // ② 指令没写完 -> 列后面可接的
            List<ParsedCommandNode<CommandSourceStack>> nodes =
                    pr.getContext().getNodes();
            if (nodes == null || nodes.isEmpty()) return null;
            CommandNode<CommandSourceStack> deepest =
                    nodes.get(nodes.size() - 1).getNode();
            if (deepest == null) return null;

            List<String> names = new ArrayList<>();
            int total = 0;
            for (CommandNode<CommandSourceStack> c : deepest.getChildren()) {
                if (c == null) continue;
                total++;
                if (!c.canUse(css)) continue;
                if (names.size() >= 6) continue;
                String ut = c.getUsageText();
                if (ut == null || ut.isEmpty()) continue;
                names.add(ut);
            }
            if (names.isEmpty()) return null;

            TextComponent.Builder hb = Component.text();
            hb.append(Component.text("后面可填: ", NamedTextColor.GRAY));
            for (int i = 0; i < names.size(); i++) {
                if (i > 0) hb.append(Component.text(" | ",
                        NamedTextColor.DARK_GRAY));
                hb.append(Component.text(names.get(i), NamedTextColor.WHITE));
            }
            if (total > names.size()) {
                hb.append(Component.text(" | ...", NamedTextColor.DARK_GRAY));
            }
            return hb.build();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 控制台手打的<b>非指令</b>文本 -> 当普通聊天广播到全服。
     * 控制台本身不会触发聊天事件，所以这里直接 broadcast。
     * （命令尝试绝不会走到这里，见 handleConsoleMiss。）
     *
     * ★ 署名不写死 "Console"：低龄玩家只见过单人存档，
     *   单人存档里没有 Console/Server 这类词，直接暴露会吓到他们。
     *   用 /conmsg <名字> 设置一个亲切署名（默认 "管理员"）。
     *
     * ★ 正文（text）与署名（who）解析规则不同，刻意区分：
     *   - 署名：只做 & 色码兼容，**不支持换行**（用户名占一行，多行会破版式）。
     *   - 正文：JSON 组件 + & 色码 + 换行三者并存，
     *       即 {"text":"test","color":"red"} 和 &ctest 都能出红色 test。
     */
    private void broadcastAsChat(
            org.bukkit.command.CommandSender sender, String text) {
        try {
            String who = (sender instanceof Player)
                    ? ((Player) sender).getName()
                    : getConsoleName();

            // 署名：仅 & 色码兼容，强制单行
            Component nameComp = parseLegacyOneLine(who);
            // 正文：JSON / &色码 / 换行 并存
            Component bodyComp = parseBody(text);

            Component msg = Component.text()
                    .append(nameComp)
                    .append(Component.text(": ")
                            .color(NamedTextColor.GRAY))
                    .append(bodyComp)
                    .build();
            Bukkit.broadcast(msg);
        } catch (Throwable t) {
            getLogger().warning("[无感切换] 控制台转发聊天失败: "
                    + t.getMessage());
            sender.sendMessage("§f" + text);
        }
    }

    /**
     * 署名专用解析：只把 & 色码转 §，不处理 JSON、不处理换行。
     * 换行/回车一律压成空格，避免用户名把聊天框撑成多行。
     */
    private Component parseLegacyOneLine(String raw) {
        if (raw == null || raw.isEmpty())
            return Component.text("管理员", NamedTextColor.WHITE);
        // 先剥掉可能混进来的 § 原生色码，避免与 & 转换叠加出乱码
        String s = raw.replace("§", "&");
        // 压掉换行与制表，保证单行
        s = s.replaceAll("[\\r\\n\\t]+", " ").trim();
        return LegacyComponentSerializer.legacyAmpersand()
                .deserialize(s)
                .colorIfAbsent(NamedTextColor.WHITE);
    }

    /**
     * 正文解析：JSON 组件 / & 色码 / 换行三者并存。
     *
     * 判定顺序很关键（用户 2026-10-03 明确）：
     *   ① 整体是合法 JSON 组件 → 直接用（{"text":"test","color":"red"} 出红色）
     *   ② 否则按 & 色码 + 逐行渲染（&ctest 出红色，多行保留换行）
     *   ③ JSON 解析失败 → 退回 ②，绝不把 JSON 源码原样吐给玩家
     */
    private Component parseBody(String raw) {
        if (raw == null || raw.isEmpty())
            return Component.empty();

        // ---- ① 整体就是 JSON 组件 ----
        String t = raw.trim();
        if (looksLikeJsonComponent(t)) {
            try {
                return GsonComponentSerializer.gson().deserialize(t);
            } catch (Throwable ignored) {
                // 落到 ②
            }
        }

        // ---- ②& 色码 + 换行 ----
        List<Component> lines = new ArrayList<>();
        for (String line : raw.split("\\r?\\n", -1)) {
            lines.add(LegacyComponentSerializer.legacyAmpersand()
                    .deserialize(line)
                    .colorIfAbsent(NamedTextColor.WHITE));
        }
        if (lines.isEmpty())
            return LegacyComponentSerializer.legacyAmpersand()
                    .deserialize(raw);
        // ★ Adventure 5.x（Paper 26.2 带的 adventure-api-5.2.0）里
        //   Component.join(separator, ...) 的分隔符类型已改为
        //   JoinConfiguration，不再是 Component。
        //   newlines() 正是"用换行拼接"，语义完全对上。
        return Component.join(
                JoinConfiguration.newlines(), lines);
    }

    /** 是否"看起来像"一个 JSON 文本组件（避免把普通聊天误判成 JSON） */
    private boolean looksLikeJsonComponent(String t) {
        if (t == null || t.length() < 2) return false;
        char a = t.charAt(0), b = t.charAt(t.length() - 1);
        boolean brace = (a == '{' && b == '}');
        boolean bracket = (a == '[' && b == ']');
        if (!brace && !bracket) return false;
        // 必须含 "key": 或 "key":value 形态，纯 {abc} 不算
        return t.matches("(?s).*\"[^\"]+\"\\s*:.*");
    }

    /** 控制台发言署名（/conmsg 设置），默认"管理员" */
    private String getConsoleName() {
        String n = consoleName;
        if (n == null || n.trim().isEmpty()) return "管理员";
        return n.trim();
    }

    /** 编辑距离（Levenshtein），用于相似指令匹配 */
    private static int levenshtein(String a, String b) {
        int n = a.length(), m = b.length();
        if (n == 0) return m;
        if (m == 0) return n;
        int[] prev = new int[m + 1];
        int[] cur = new int[m + 1];
        for (int j = 0; j <= m; j++) prev[j] = j;
        for (int i = 1; i <= n; i++) {
            cur[0] = i;
            for (int j = 1; j <= m; j++) {
                int cost = (a.charAt(i - 1) == b.charAt(j - 1)) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1),
                        prev[j - 1] + cost);
            }
            int[] t = prev; prev = cur; cur = t;
        }
        return prev[m];
    }

    /**
     * 玩家未命中任何指令时的温柔提示。
     *
     * ★ 三条原则（用户 2026-10-03 要求）：
     *   ① 按权限分层——普通玩家只看到自己能用得上的指令，
     *      管理员才看到管理类指令，避免"我明明没这权限还一直推荐"。
     *   ② 真的找不到就老实说找不到，不甩一整屏清单刷屏。
     *   ③ 绝不出现血红色的 Unknown 报错，语气尽量平和。
     */
    private void sendSimilarHint(Player p, String typed) {
        int sp = typed.indexOf(' ');
        String label = (sp < 0 ? typed : typed.substring(0, sp))
                .toLowerCase(java.util.Locale.ROOT);
        String rest = sp < 0 ? "" : typed.substring(sp + 1).trim();

        boolean admin = isPrivileged(p);

        // 只收集该身份能用的指令
        java.util.LinkedHashMap<String, String> usable =
                filterByPermission(p, admin);
        if (usable.isEmpty()) {
            p.sendMessage("§7没有找到你要的指令，"
                    + "可以问问管理员～");
            return;
        }

        // 打分：编辑距离越小越好
        java.util.List<java.util.Map.Entry<Integer, String>> scored =
                new java.util.ArrayList<>();
        for (String cmd : usable.keySet()) {
            scored.add(new java.util.AbstractMap.SimpleEntry<>(
                    levenshtein(label, cmd), cmd));
        }
        scored.sort((a, b) -> a.getKey() - b.getKey());

        final int LIMIT = 5;
        final int MAX_DIST = Math.max(2, label.length() / 2 + 1);

        java.util.List<String> picked = new java.util.ArrayList<>();
        for (java.util.Map.Entry<Integer, String> en : scored) {
            if (picked.size() >= LIMIT) break;
            if (en.getKey() > MAX_DIST) break;
            picked.add(en.getValue());
        }

        p.sendMessage("§8§m                    ");
        if (picked.isEmpty()) {
            // ★ 老实说没找到，不甩清单
            p.sendMessage("§7没有找到对应的指令呢，"
                    + "换个说法试试？");
            p.sendMessage("§8你输入的是：§f" + typed);
            if (!admin) {
                p.sendMessage("§8输入 §f/help §8可以看看基础指令");
            }
        } else {
            p.sendMessage("§e你是不是想输入：");
            for (String c : picked) {
                p.sendMessage("§8  §f/" + c
                        + (rest.isEmpty() ? "" : " " + rest));
            }
            p.sendMessage("§8输入 §f/help §8查看更多指令");
        }
        p.sendMessage("§8§m                    ");
    }

    /**
     * 按身份过滤自有指令：
     * 玩家层（无 admin）拿掉管理类指令，管理员拿全部。
     * conmsg 是控制台独占，任何玩家都看不到。
     */
    private java.util.LinkedHashMap<String, String> filterByPermission(
            Player p, boolean admin) {
        java.util.LinkedHashMap<String, String> all = collectOwnCommands();
        java.util.LinkedHashMap<String, String> out =
                new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<String, String> en : all.entrySet()) {
            String cmd = en.getKey();
            // conmsg 永不下发给玩家
            if ("conmsg".equals(cmd)) continue;
            // opwl 仅控制台，永不下发给玩家
            if ("opwl".equals(cmd)) continue;
            // 管理类指令仅管理员可见
            if (!admin && ADMIN_ONLY.contains(cmd)) continue;
            out.put(en.getKey(), en.getValue());
        }
        return out;
    }

    /** 收集 4 插件指令：label(小写) -> 显示用 label */
    private java.util.LinkedHashMap<String, String> collectOwnCommands() {
        java.util.LinkedHashMap<String, String> map =
                new java.util.LinkedHashMap<>();
        try {
            org.bukkit.command.CommandMap cm = Bukkit.getCommandMap();
            if (cm == null) return map;
            java.util.Map<String, org.bukkit.command.Command> known =
                    cm.getKnownCommands();
            if (known == null) return map;
            for (java.util.Map.Entry<String, org.bukkit.command.Command> en
                    : known.entrySet()) {
                String label = en.getKey();
                org.bukkit.command.Command c = en.getValue();
                if (label == null || label.isEmpty() || c == null) continue;
                if (label.indexOf(':') >= 0) continue;
                Plugin owner = resolveCommandPlugin(c);
                if (owner == null) continue;
                String pn = owner.getName()
                        .toLowerCase(java.util.Locale.ROOT);
                if (!OWN_PLUGIN_NAMES.contains(pn)) continue;
                String show = (c.getLabel() != null && !c.getLabel().isEmpty())
                        ? c.getLabel() : label;
                map.putIfAbsent(show.toLowerCase(java.util.Locale.ROOT), show);
            }
        } catch (Throwable t) {
            getLogger().warning("[无感切换] 收集指令失败: "
                    + t.getMessage());
        }
        return map;
    }

    /** 打印分组清单（供完整清单模式使用） */
    private void sendCommandListBody(Player p,
            java.util.LinkedHashMap<String, String> own) {
        // 复用旧逻辑：按插件分组
        try {
            org.bukkit.command.CommandMap cm = Bukkit.getCommandMap();
            if (cm == null) return;
            java.util.Map<String, org.bukkit.command.Command> known =
                    cm.getKnownCommands();
            if (known == null) return;
            java.util.LinkedHashMap<String, java.util.List<String>> byPlugin =
                    new java.util.LinkedHashMap<>();
            for (java.util.Map.Entry<String, org.bukkit.command.Command> en
                    : known.entrySet()) {
                String label = en.getKey();
                org.bukkit.command.Command c = en.getValue();
                if (label == null || label.isEmpty() || c == null) continue;
                if (label.indexOf(':') >= 0) continue;
                Plugin owner = resolveCommandPlugin(c);
                if (owner == null) continue;
                String pn = owner.getName()
                        .toLowerCase(java.util.Locale.ROOT);
                if (!OWN_PLUGIN_NAMES.contains(pn)) continue;
                String show = (c.getLabel() != null && !c.getLabel().isEmpty())
                        ? c.getLabel() : label;
                byPlugin.computeIfAbsent(owner.getName(),
                        k -> new java.util.ArrayList<>()).add(show);
            }
            for (java.util.List<String> lst : byPlugin.values())
                lst.sort(java.util.Comparator.comparingInt(String::length));
            for (java.util.Map.Entry<String, java.util.List<String>> en
                    : byPlugin.entrySet()) {
                p.sendMessage("§8[§b" + en.getKey() + "§8] §f"
                        + String.join(" §7| §f", en.getValue()));
            }
        } catch (Throwable t) {
            getLogger().warning("[无感切换] 清单打印失败: "
                    + t.getMessage());
        }
    }

    /**
     * 把 body 首段在【我们 4 个插件】的命令映射里小写复核，
     * 命中则分发执行。返回 true 表示已接管。
     */
    private boolean dispatchOwnCommand(
            org.bukkit.command.CommandSender sender, String body) {
        try {
            int sp = body.indexOf(' ');
            String label = sp < 0 ? body : body.substring(0, sp);
            final String lower =
                    label.toLowerCase(java.util.Locale.ROOT);

            org.bukkit.command.Command hit = findOwnCommand(lower);
            if (hit == null) return false;

            final String rest = sp < 0 ? "" : body.substring(sp + 1);
            final String dispatch = lower
                    + (rest.isEmpty() ? "" : " " + rest);
            // 控制台不可用调度器异步分发，改为主线程同步分发
            final boolean isConsole =
                    !(sender instanceof Player);
            if (isConsole) {
                try {
                    Bukkit.dispatchCommand(sender, dispatch);
                } catch (Throwable t) {
                    getLogger().warning("[无感切换] 控制台分发失败: "
                            + t.getMessage());
                }
                return true;
            }
            Bukkit.getScheduler().runTask(this, () -> {
                try {
                    Bukkit.dispatchCommand(sender, dispatch);
                } catch (Throwable t) {
                    getLogger().warning("[无感切换] 指令分发失败: "
                            + t.getMessage());
                }
            });
            return true;
        } catch (Throwable t) {
            getLogger().warning("[无感切换] 大小写复核异常: "
                    + t.getMessage());
            return false;
        }
    }

    /** 在命令映射里找属于我们 4 插件的命令（lower 必须已小写） */
    private org.bukkit.command.Command findOwnCommand(String lower) {
        try {
            org.bukkit.command.CommandMap cm = Bukkit.getCommandMap();
            if (cm == null) return null;
            org.bukkit.command.Command c = cm.getCommand(lower);
            if (c == null)
                c = cm.getCommand("minecraft:" + lower);
            if (c == null) return null;
            // ★ 归属判定：命令的 executor 所属插件是否在我们 4 个之内
            Plugin owner = resolveCommandPlugin(c);
            if (owner != null && OWN_PLUGIN_NAMES.contains(
                    owner.getName().toLowerCase(java.util.Locale.ROOT)))
                return c;
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 反查命令所属插件：优先取 PluginCommand.getPlugin，其次扫已加载插件的 onCommand 归属 */
    private Plugin resolveCommandPlugin(
            org.bukkit.command.Command c) {
        try {
            if (c instanceof org.bukkit.command.PluginCommand) {
                Plugin p = ((org.bukkit.command.PluginCommand) c).getPlugin();
                if (p != null) return p;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 压制 "Unknown or incomplete command" 的最终输出。
     *
     * ★ 关键：必须用 {@code message(null)} 而不是 {@code setMessage("")}。
     *   Paper 26.2 的 finishParsing 字节码是
     *       311: message()
     *       314: ifnull 330      <-- 只有 null 才跳过输出
     *       327: sendFailure(...)
     *   而 setMessage("") 会把空串反序列化成「空组件」（非 null），
     *   ifnull 不成立，原样报错照样打出来 —— 这就是上一轮"改了没效果"的隐藏根因。
     */
    private void suppressUnknown(
            org.bukkit.event.command.UnknownCommandEvent e) {
        try {
            e.message(null);
        } catch (Throwable t1) {
            // 兜底：老 API 才有的 setMessage
            try {
                e.setMessage("");
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 把「我们 4 插件」的指令清单发给玩家（去重、按长度排序、按插件分组）。
     * 让玩家自己挑一个手动执行，而不是原样甩 unknown。
     */


    // ===== 控制台专属指令（conmsg / opwl）：2026-10-08 最小化信息透露 =====
    //
    // 【为什么从 plugin.yml 摘掉注册】只要插件注册了指令，Bukkit 就认识它：
    //   玩家敲 /opwl 会命中 onCommand，我们只能回一句「仅控制台可用 / 需要控台权限」——
    //   这等于亲口告诉玩家「有这么个指令，只是你没权限」，反而可能勾起攻打控制台
    //   抢权限的念头；而且它还会出现在 /help、Tab 补全和相似指令建议里。
    //   摘掉注册后，玩家敲它会落到 UnknownCommandEvent，走与「不存在的指令」完全
    //   相同的路径：suppressUnknown 压掉原生报错 + sendSimilarHint 的候选里永远
    //   没有 conmsg/opwl（filterByPermission 双保险）=> 玩家的体感就是
    //   「这指令不存在」，一个字都不多说。
    //   控制台则由下面的 dispatchConsoleOnlyCommand 就地接管执行，功能一点不减。

    /**
     * 控制台专属指令（conmsg / opwl）就地分发。
     *
     * <p><b>★ 认领了就一定返回 true</b>（哪怕执行时抛异常）——否则会漏到
     * {@code handleConsoleMiss}，被当成「运维手打的话」广播给全服。
     *
     * @return true = 已接管执行（调用方负责 suppressUnknown）；
     *         false = 不归我管，交回 UnknownCommandEvent 的通用流程
     */
    private boolean dispatchConsoleOnlyCommand(
            org.bukkit.command.CommandSender sender, String body) {
        // 玩家一律不接管：让他们走「指令不存在」的通用路径，一个字都不提示
        if (sender instanceof Player) return false;

        String label;
        String rest;
        try {
            int sp = body.indexOf(' ');
            label = (sp < 0 ? body : body.substring(0, sp)).trim();
            rest = sp < 0 ? "" : body.substring(sp + 1);
        } catch (Throwable t) {
            return false;
        }
        if (label.startsWith("/")) label = label.substring(1);
        label = label.toLowerCase(java.util.Locale.ROOT);
        int colon = label.lastIndexOf(':');
        if (colon >= 0 && colon < label.length() - 1) label = label.substring(colon + 1);

        boolean ours = "opwl".equals(label) || "conmsg".equals(label);
        if (!ours) return false;

        try {
            String[] args = splitArgs(rest);
            if ("opwl".equals(label)) {
                if (opWhiteListMgr == null) {
                    sender.sendMessage("§c[OP白名单] 模块未加载，指令暂不可用。");
                } else {
                    opWhiteListMgr.onCommand(sender, args);
                }
            } else {
                runConmsg(sender, args);
            }
        } catch (Throwable t) {
            getLogger().warning("[无感切换] 控制台专属指令执行失败: "
                    + t.getClass().getSimpleName() + " - " + t.getMessage());
        }
        return true;
    }

    /** 按空白切参（连续空格自动合并；空串返回空数组） */
    private static String[] splitArgs(String rest) {
        rest = rest == null ? "" : rest.trim();
        return rest.isEmpty() ? new String[0] : rest.split("\\s+");
    }

    /**
     * /conmsg 执行体（设置控制台发言署名）。
     * ★ 2026-10-08：原来玩家分支的「这个指令只有控制台能用哦 / 这是控制台用的指令」
     *   提示已全部删除 —— 指令不在 plugin.yml 里，玩家根本走不到这里，也不该走到。
     */
    private boolean runConmsg(org.bukkit.command.CommandSender sender, String[] args) {
        String nm = args.length > 0 ? args[0].trim() : "";
        // ★ 用户名只做 & 色码兼容，**不支持换行**：
        //   换行/制表一律压成空格（署名占一行，多行会破聊天框版式）；
        //   色码保留，由 parseLegacyOneLine 统一按 & 解析。
        nm = nm.replaceAll("[\\r\\n\\t]+", " ").trim();
        // ★ "clear" 是 conmsg 的保留子参数 = 恢复出厂设置（署名回到默认"管理员"）。
        //   只在本方法拦：控制台直接敲 /clear 仍走原版清背包，插件不接管。
        if ("clear".equalsIgnoreCase(nm)) {
            consoleName = null;
            sender.sendMessage("§a已恢复控制台发言署名为默认：§f" + getConsoleName());
            sender.sendMessage("§7（想清背包请直接敲 §f/clear §7，那是原版指令）");
            getLogger().info("[无感切换] 控制台署名已恢复默认");
            return true;
        }
        if (nm.isEmpty()) {
            sender.sendMessage("§e用法: §f/conmsg <名字> §e或 §f/conmsg clear §8(恢复默认)");
            sender.sendMessage("§7当前署名: §f" + getConsoleName());
        } else {
            if (nm.length() > 16) nm = nm.substring(0, 16);
            consoleName = nm;
            sender.sendMessage("§a已设置控制台发言署名为: §f" + nm);
            getLogger().info("[无感切换] 控制台署名已改为: " + nm);
        }
        return true;
    }

    private void handleBanCommand(String rawCommand) {
        if (rawCommand.isEmpty()) return;
        String lower = rawCommand.toLowerCase();
        // 兼容 minecraft:ban / minecraft:ban-ip 形式
        if (lower.startsWith("minecraft:")) {
            rawCommand = rawCommand.substring(10);
            lower = lower.substring(10);
        }

        boolean isNameBan = lower.equals("ban") || lower.startsWith("ban ");
        boolean isIpBan = lower.equals("ban-ip") || lower.startsWith("ban-ip ")
                || lower.equals("banip") || lower.startsWith("banip ");
        if (!isNameBan && !isIpBan) return;

        // 解析 /ban <player> [reason...] 或 /ban-ip <player|ip> [reason...]
        String[] parts = rawCommand.split("\\s+");
        if (parts.length < 2) return;
        String target = parts[1];

        // ★ 125 续15l-3：含通配符的目标由 guardVanillaBan 记录，这里不再延迟读 BanList 广播
        if (target.contains("*")) return;

        // ★ 延迟2tick执行（等Vanilla ban完成后读取BanList）
        Bukkit.getScheduler().runTaskLater(this, () -> {
            try {
                // 检查是否已被自身插件处理（防御重复广播）
                if (selfInitiatedBans.remove(target.toLowerCase())) return;

                if (isNameBan) {
                    org.bukkit.BanList banList = Bukkit.getBanList(org.bukkit.BanList.Type.NAME);
                    org.bukkit.BanEntry<?> entry = banList.getBanEntry(target);
                    if (entry == null) return;
                    String reason = entry.getReason() != null ? entry.getReason() : "已被服务器封禁";
                    String source = entry.getSource() != null ? entry.getSource() : "Server";
                    java.util.Date expireDate = entry.getExpiration();
                    Long expireMs = expireDate != null ? expireDate.getTime() : null;
                    broadcastBanWarning(target, org.bukkit.BanList.Type.NAME, reason, expireMs, source);
                } else {
                    // IP封禁：target可能是玩家名或IP，尝试解析为IP
                    String ip = target;
                    org.bukkit.entity.Player tp = Bukkit.getPlayerExact(target);
                    if (tp != null && tp.getAddress() != null && tp.getAddress().getAddress() != null) {
                        ip = tp.getAddress().getAddress().getHostAddress();
                    }
                    org.bukkit.BanList ipList = Bukkit.getBanList(org.bukkit.BanList.Type.IP);
                    org.bukkit.BanEntry<?> entry = ipList.getBanEntry(ip);
                    if (entry == null) return;
                    String reason = entry.getReason() != null ? entry.getReason() : "已被服务器封禁";
                    String source = entry.getSource() != null ? entry.getSource() : "Server";
                    java.util.Date expireDate = entry.getExpiration();
                    Long expireMs = expireDate != null ? expireDate.getTime() : null;
                    broadcastBanWarning(ip, org.bukkit.BanList.Type.IP, reason, expireMs, source);
                }

                // 立即同步封禁到PHP（ Vanilla ban 不走 applyBan，所以这里手动触发）
                Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                    WebManager wm = webManager;
                    if (wm != null) wm.forceSyncBansAndAdmins();
                });
            } catch (Exception ex) {
                getLogger().warning("[封禁广播] 拦截ban命令异常: " + ex.getMessage());
            }
        }, 2L);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onProjectileLaunch(
            org.bukkit.event.entity.ProjectileLaunchEvent e) {
        if (e.isCancelled()) return;
        if (!(e.getEntity()
                instanceof org.bukkit.entity.Snowball))
            return;
        org.bukkit.entity.Snowball sb =
                (org.bukkit.entity.Snowball) e.getEntity();
        // 检查发射者（可能是玩家或生物）
        Object shooter = sb.getShooter();
        // 如果是玩家发射菜单雪球 → 取消并归还
        if (shooter instanceof Player) {
            Player p = (Player) shooter;
            ItemStack main =
                    p.getInventory().getItemInMainHand();
            ItemStack off =
                    p.getInventory().getItemInOffHand();
            if (isMenuSnowball(main)
                    || isMenuSnowball(off)) {
                e.setCancelled(true);
                giveMenuSnowball(p);
                return;
            }
        }
        // 检查雪球的item meta是否携带菜单标记（兜底：恶魂投喂时雪球已被分离）
        if (sb.hasMetadata("menu_snowball")) {
            e.setCancelled(true);
            return;
        }
    }

    // ★ 防止玩家主动丢弃菜单雪球（避免丢失后无法拾取）
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerDropMenuSnowball(
            org.bukkit.event.player.PlayerDropItemEvent e) {
        if (e.isCancelled()) return;
        ItemStack item = e.getItemDrop().getItemStack();
        if (isMenuSnowball(item)) {
            e.setCancelled(true);
            e.getPlayer().sendMessage("§c§l[菜单] §f菜单雪球不可丢弃");
        }
    }

    // ★ 防止任何生物拾取菜单雪球掉落物（防恶魂投喂）
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onEntityPickupItem(
            org.bukkit.event.entity.EntityPickupItemEvent e) {
        if (e.isCancelled()) return;
        ItemStack item = e.getItem().getItemStack();
        if (isMenuSnowball(item)) {
            // 玩家自己可以拾取（防丢失），仅阻止生物（如恶魂）投喂
            if (e.getEntity() instanceof Player) return;
            e.setCancelled(true);
        }
    }

    // ==================== ★ 第33批(#213)：拉黑玩家行为硬拦截 ====================

    /** 拉黑玩家提示节流（同一玩家 2 秒最多一条，防刷屏） */
    private final Map<UUID, Long> blackMsgAt = new ConcurrentHashMap<>();

    /** 是否为生效中的拉黑玩家 */
    private boolean isBlackPlayer(Player p) {
        if (p == null) return false;
        BlacklistManager bl = getBlacklist();
        return bl != null && bl.isBlacklisted(p.getName());
    }

    /** 拉黑拦截统一提示（2 秒节流） */
    private void blackBlocked(Player p, String what) {
        long now = System.currentTimeMillis();
        Long last = blackMsgAt.get(p.getUniqueId());
        if (last != null && now - last < 2000L) return;
        blackMsgAt.put(p.getUniqueId(), now);
        p.sendMessage("§c§l[罪人] §f你已被拉黑，" + what);
    }

    // ★ 拉黑玩家不能打开任何容器（箱子/木桶/熔炉/末影箱…含村民交易界面）
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlackOpenInventory(
            org.bukkit.event.inventory.InventoryOpenEvent e) {
        if (!(e.getPlayer() instanceof Player)) return;
        Player p = (Player) e.getPlayer();
        if (!isBlackPlayer(p)) return;
        e.setCancelled(true);
        blackBlocked(p, "不能打开任何容器");
    }

    // ★ 拉黑玩家不能拾取任何物品
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlackPickup(
            org.bukkit.event.entity.EntityPickupItemEvent e) {
        if (!(e.getEntity() instanceof Player)) return;
        Player p = (Player) e.getEntity();
        if (!isBlackPlayer(p)) return;
        e.setCancelled(true);
        blackBlocked(p, "不能拾取任何物品");
    }

    // ★ 拉黑玩家不能与村民交易（村民交易界面走 InventoryOpenEvent，
    //   此处拦右键交互入口兜底，防交易界面闪出）
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlackVillagerTrade(
            org.bukkit.event.player.PlayerInteractEntityEvent e) {
        if (!(e.getRightClicked() instanceof org.bukkit.entity.Villager)) return;
        Player p = e.getPlayer();
        if (!isBlackPlayer(p)) return;
        e.setCancelled(true);
        blackBlocked(p, "不能与村民交易");
    }

    // ★ 防止玩家右键实体时交出菜单雪球（防恶魂投喂）
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerInteractEntity(
            org.bukkit.event.player.PlayerInteractEntityEvent e) {
        if (e.isCancelled()) return;
        Player p = e.getPlayer();
        ItemStack main = p.getInventory().getItemInMainHand();
        ItemStack off = p.getInventory().getItemInOffHand();
        if (isMenuSnowball(main) || isMenuSnowball(off)) {
            e.setCancelled(true);
        }
    }


    @EventHandler
    public void onPickup(PlayerPickupItemEvent e) {
        Player p = e.getPlayer();
        if (isFrozen(p)) {
            e.setCancelled(true);
            return;
        }

        // ★ 拾取物品后检测违禁品没收
        if (areaProtection != null) {
            String areaName = areaProtection.getPlayerArea(p);
            if (areaName != null) {
                AreaProtection.AreaConfig ac =
                        areaProtection.getArea(
                                p.getWorld().getName(),
                                p.getLocation().getBlockX(),
                                p.getLocation().getBlockY(),
                                p.getLocation().getBlockZ());
                if (ac != null
                        && !areaProtection.isExemptFromConfiscation(
                        p, areaName)) {
                    areaProtection.handleConfiscate(p, ac);
                }
            }
        }
    }

    @EventHandler
    public void onDamage(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player) {
            if (isFrozen((Player) e.getEntity()))
                e.setCancelled(true);
        }
    }

    @EventHandler
    public void onEntityAttack(
            EntityDamageByEntityEvent e) {
        if (e.getDamager() instanceof Player
                && isFrozen(
                (Player) e.getDamager()))
            e.setCancelled(true);
        if (e.getEntity() instanceof Player
                && isFrozen(
                (Player) e.getEntity()))
            e.setCancelled(true);
    }

    // [ADDED] 击杀追踪
    @EventHandler
    public void onEntityDeath(EntityDeathEvent e) {
        if (questTracker == null) return;
        org.bukkit.entity.Entity k = e.getDamageSource().getCausingEntity();
        Player killer = (k instanceof Player) ? (Player) k : null;
        if (killer == null || isFrozen(killer)) return;
        if (e.getEntity() instanceof Player)
            questTracker.onPlayerKill(killer.getName());
        else
            questTracker.onMobKill(killer.getName(),
                    e.getEntityType().name());
    }

    // [ADDED] 合成追踪
    @EventHandler
    public void onCraft(CraftItemEvent e) {
        if (e.getWhoClicked() instanceof Player) {
            Player p = (Player) e.getWhoClicked();
            if (!isFrozen(p) && questTracker != null)
                questTracker.onItemCrafted(p.getName());
        }
    }

    // [ADDED] 钓鱼追踪
    @EventHandler
    public void onFish(PlayerFishEvent e) {
        Player p = e.getPlayer();
        if (p == null || isFrozen(p)) return;
        if (questTracker != null
                && e.getState() == PlayerFishEvent.State.CAUGHT_FISH)
            questTracker.onFishCaught(p.getName());
    }

    // [ADDED] 村民交易追踪
    @EventHandler(priority = EventPriority.MONITOR,
            ignoreCancelled = true)
    public void onVillagerTrade(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player))
            return;
        Player p = (Player) e.getWhoClicked();
        if (isFrozen(p)) return;
        if (questTracker == null) return;

        Inventory topInv =
                e.getView().getTopInventory();
        if (topInv == null
                || topInv.getHolder() == null)
            return;
        if (!(topInv.getHolder()
                instanceof org.bukkit.entity.Villager))
            return;

        // 结果槽 = 2
        if (e.getRawSlot() != 2) return;
        ItemStack result = topInv.getItem(2);
        if (result == null
                || result.getType() == Material.AIR)
            return;

        final Player fp = p;
        Bukkit.getScheduler().runTaskLater(this,
                () -> {
                    if (fp.isOnline())
                        questTracker.onVillagerTrade(
                                fp.getName());
                }, 2L);
    }



    @EventHandler
    public void onChat(AsyncPlayerChatEvent e) {
        Player p = e.getPlayer();
        String msg = e.getMessage();

        // ★ 安全防线：检测公屏泄露的webtoken并立即作废
        if (webManager != null && msg.length() >= 48) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\\b([a-f0-9]{48})\\b")
                    .matcher(msg.toLowerCase());
            while (m.find()) {
                String leakedToken = m.group(1);
                if (webManager.revokeToken(leakedToken)) {
                    p.sendMessage("§c§l⚠ 安全警告：§e你刚才在公屏发送了有效的webtoken！");
                    p.sendMessage("§c该token已被立即作废，以防止他人盗用。");
                    p.sendMessage("§e请勿将token分享给任何人，token是你唯一的登录凭证。");
                    p.sendMessage("§7如需重新获取token，请执行 /web");
                }
            }
        }

        // ★ 12-01 四步验证：一键还原流程中玩家会在公屏输入旧账号密码（第 2 步），
        //   必须加白，否则 detectLeakedPassword 会把密码原文判成泄露并强制改密，
        //   既污染又误拦。restore 进行中跳过该玩家的全局密码泄露检测。
        boolean inRestore = pendingRestore.containsKey(p.getName());
        if (inRestore && isRestoreTimedOut(p)) {
            inRestore = false;  // 超时已清状态并回执，本轮消息恢复正常检测
        }

        // ★ 安全防线：检测公屏泄露的登录密码并立即强制改密（restore 流程中跳过）
        if (db != null && msg.length() >= 6 && !inRestore) {
            String leaked = detectLeakedPassword(p.getName(), msg);
            if (leaked != null) {
                e.setCancelled(true);
                Bukkit.broadcastMessage("§c§l[⚠安全警告]§e" + p.getName()
                        + "§f的消息涉及其个人隐私，为保护安全，已屏蔽消息原文");
                p.sendMessage("§c§l⚠ 安全警告：§e你刚才在公屏发送的消息包含了你的登录密码！");
                p.sendMessage("§c该密码已被标记为泄露，将被强制报废。");
                p.sendMessage("§e请立即使用 /sdf1_login pw <新密码> 修改密码（无需旧密码）。");
                needsPasswordChange.add(p.getName());
                leakedPasswordUsers.add(p.getName());
                return;
            }
        }

        // ★ 12-01（四步验证重写）：一键还原背包四步身份验证。
        //   第1步 玩家名（迁移目标旧账号，需已存在）→ 第2步 旧账号密码 →
        //   第3步 旧账号2FA（绑定则强制输6位码，未绑输 skip 跳过）→ 第4步 选1种OAuth方式。
        //   四步全过才真正还原；任一步失败/超时即取消。cancel（聊天输入）随时取消。
        if (pendingRestore.containsKey(p.getName()) && db != null) {
            RestoreState st = pendingRestore.get(p.getName());
            if (st == null || isRestoreTimedOut(p)) {
                e.setCancelled(true);
                return;
            }
            String playerMsg = msg.trim();
            if (playerMsg.equalsIgnoreCase("cancel")) {
                pendingRestore.remove(p.getName());
                p.sendMessage("§e已取消一键还原背包请求。");
                getLogger().info("[mslogin-restore] 玩家 " + p.getName() + " 在第 " + st.step + " 步输入 cancel，取消还原");
                e.setCancelled(true);
                return;
            }

            // ============ 第 1 步：输入玩家名（迁移目标旧账号，需已存在）============
            if (st.step == 1) {
                String target = playerMsg;
                boolean exists = false;
                try {
                    exists = db.userExists(target);
                } catch (Exception ex) {
                    exists = false;
                }
                if (!exists) {
                    p.sendMessage("§c[一键还原·1/4] 玩家 §f" + target + "§c 不存在，请输入正确的玩家名。");
                } else {
                    // ★ 12-01 安全：目标玩家在线 → 直接打回去（装备还原需目标离线）
                    Player targetOnline = Bukkit.getPlayerExact(target);
                    if (targetOnline != null && targetOnline.isOnline()) {
                        p.sendMessage("§c§l[安全拦截] §e目标玩家 §f" + target + " §e当前在线，装备还原请求被拒绝。");
                        p.sendMessage("§7装备还原仅允许目标玩家离线时进行，请稍后再试。");
                        getLogger().warning("[mslogin-restore] 玩家 " + p.getName() + " 尝试还原在线玩家 " + target + " 的背包，已拦截");
                        pendingRestore.remove(p.getName());
                        e.setCancelled(true);
                        return;
                    }
                    st.target = target;
                    st.step = 2;
                    st.stepStart = System.currentTimeMillis();
                    p.sendMessage("§a[一键还原·1/4] 玩家 §f" + target + "§a 存在且离线。");
                    p.sendMessage("§6[一键还原·2/4] §e请输入 §f" + target + "§e 的登录密码（在聊天框输入，不会显示在屏幕上）。");
                    p.sendMessage("§7聊天框输入 §c取消/cancel§7 可中止；15 秒未输入自动取消。");
                }
                e.setCancelled(true);
                return;
            }

            // ============ 第 2 步：输入旧账号密码 ============
            if (st.step == 2) {
                String target = st.target;
                String salt;
                try {
                    salt = (String) db.getField(target, "password_salt");
                } catch (Exception ex) {
                    salt = null;
                }
                if (salt == null || salt.isEmpty()) {
                    pendingRestore.remove(p.getName());
                    p.sendMessage("§c[一键还原·2/4] 玩家 §f" + target + "§c 未找到密码记录，无法验证。请重新执行 §f/mslogin restore§c。");
                    e.setCancelled(true);
                    return;
                }
                String inputHash;
                try {
                    inputHash = PasswordUtils.hash(playerMsg, salt);
                } catch (Exception ex) {
                    p.sendMessage("§c[一键还原] 密码校验异常，请重试。");
                    e.setCancelled(true);
                    return;
                }
                boolean pwdOk = false;
                try {
                    pwdOk = db.checkPassword(target, inputHash);
                    if (!pwdOk) {
                        String fb = db.checkPasswordWithFallback(target, inputHash);
                        pwdOk = (fb != null);
                    }
                } catch (Exception ex) {
                    pwdOk = false;
                }
                if (!pwdOk) {
                    recordRestoreFailure(p, st);
                } else {
                    st.step = 3;
                    st.stepStart = System.currentTimeMillis();
                    p.sendMessage("§a[一键还原·2/4] 密码验证通过。");
                    boolean twoFaBound = twofa != null && twofa.isEnabled(target);
                    if (twoFaBound) {
                        p.sendMessage("§6[一键还原·3/4] §e" + target + "§e 已绑定二次验证，请输入 §f6 位动态码§e（或恢复代码）：");
                    } else {
                        p.sendMessage("§e[一键还原·3/4] " + target + "§e 未绑定二次验证，在聊天框输入 §fskip§e 跳过本步：");
                    }
                    p.sendMessage("§7聊天框输入 §c取消/cancel§7 可中止；15 秒未输入自动取消。");
                }
                e.setCancelled(true);
                return;
            }

            // ============ 第 3 步：输入 2FA 动态码 或 skip ============
            if (st.step == 3) {
                String target = st.target;
                boolean twoFaBound = twofa != null && twofa.isEnabled(target);
                if (!twoFaBound) {
                    // 未绑定 → 只能 skip 跳过
                    if (playerMsg.equalsIgnoreCase("skip")) {
                        st.step = 4;
                        st.stepStart = System.currentTimeMillis();
                        p.sendMessage("§a[一键还原·3/4] 未绑定二次验证，已跳过本步。");
                        p.sendMessage("§6[一键还原·4/4] §e请选择 1 种 OAuth 验证方式：在聊天框输入 §fgithub§e / §fgitee§e / §fsteam§e / §fdiscord§e / §fgitlab§e / §fms§e。");
                        p.sendMessage("§7聊天框输入 §c取消/cancel§7 可中止。");
                    } else {
                        recordRestoreFailure(p, st);
                    }
                    e.setCancelled(true);
                    return;
                }
                // 已绑定 → 强制验证 6 位码（动态码或恢复代码）
                if (!playerMsg.matches("\\d{6}")) {
                    p.sendMessage("§c[一键还原·3/4] 动态码 / 恢复代码均为 6 位数字，请重新输入。");
                    e.setCancelled(true);
                    return;
                }
                boolean twoFaOk = false;
                try {
                    String secret = String.valueOf(db.getField(target, "twofa_secret"));
                    if (secret != null && !secret.equals("null") && !secret.isEmpty()) {
                        twoFaOk = TwoFactorManager.verifyCode(secret, playerMsg);
                    }
                    if (!twoFaOk) {
                        twoFaOk = consumeRestoreRecoveryCode(target, playerMsg);
                    }
                } catch (Exception ex) {
                    twoFaOk = false;
                }
                if (!twoFaOk) {
                    recordRestoreFailure(p, st);
                    e.setCancelled(true);
                    return;
                }
                st.step = 4;
                st.stepStart = System.currentTimeMillis();
                p.sendMessage("§a[一键还原·3/4] 二次验证通过。");
                p.sendMessage("§6[一键还原·4/4] §e请选择 1 种 OAuth 验证方式：在聊天框输入 §fgithub§e / §fgitee§e / §fsteam§e / §fdiscord§e / §fgitlab§e / §fms§e。");
                p.sendMessage("§7聊天框输入 §c取消/cancel§7 可中止。");
                e.setCancelled(true);
                return;
            }

            // ============ 第 4 步：选择 1 种 OAuth 方式并发起验证 ============
            if (st.step == 4) {
                String lower = playerMsg.toLowerCase();
                String prov = null;
                if (lower.equals("github")) prov = "github";
                else if (lower.equals("gitee")) prov = "gitee";
                else if (lower.equals("steam")) prov = "steam";
                else if (lower.equals("discord")) prov = "discord";
                else if (lower.equals("gitlab")) prov = "gitlab";
                else if (lower.equals("ms") || lower.equals("microsoft") || lower.equals("微软")) prov = "ms";
                if (prov == null) {
                    p.sendMessage("§c[一键还原·4/4] 请输入合法的 OAuth 方式：§fgithub§c / §fgitee§c / §fsteam§c / §fdiscord§c / §fgitlab§c / §fms§c。");
                    e.setCancelled(true);
                    return;
                }
                st.provider = prov;
                st.stepStart = System.currentTimeMillis();
                if (webManager == null) {
                    pendingRestore.remove(p.getName());
                    p.sendMessage("§c[一键还原·4/4] Web 后端未启用，无法发起 OAuth。请稍后重试。");
                    e.setCancelled(true);
                    return;
                }
                p.sendMessage("§e[一键还原·4/4] 正在发起 §f" + prov + "§e 验证，请查收下方链接并完成授权…");
                try {
                    if ("github".equals(prov)) webManager.startGitHubAuth(p);
                    else if ("gitee".equals(prov)) webManager.startGiteeAuth(p);
                    else if ("steam".equals(prov)) webManager.startSteamAuth(p);
                    else if ("discord".equals(prov)) webManager.startDiscordAuth(p);
                    else if ("gitlab".equals(prov)) webManager.startGitlabAuth(p);
                    else webManager.startMinecraftAuth(p);
                } catch (Exception ex) {
                    pendingRestore.remove(p.getName());
                    p.sendMessage("§c[一键还原·4/4] OAuth 发起异常，已取消。请重新执行 §f/mslogin restore§c。");
                    e.setCancelled(true);
                    return;
                }
                // ★ 关键：发起后清掉本地聊天拦截（玩家去点浏览器链接），把"待还原"状态
                //   移交到 restoreAwaitOAuth，等 OAuth 成功回调时调 finishRestoreOAuth 收口。
                pendingRestore.remove(p.getName());
                restoreAwaitOAuth.put(p.getName(), st);
                e.setCancelled(true);
                return;
            }
            e.setCancelled(true);
            return;
        }

        // ★ 标记玩家活跃（用于挂机检测）
        if (chatFilter != null) {
            chatFilter.markPlayerActive(p.getName());
        }

        // ★ 第58批：AI聊天介入 — @//模型名/ 前缀触发直接提问
        if (aiChatManager != null) {
            aiChatManager.handlePlayerChat(p, msg);
        }

        // ★ 第58批：信誉积分聊天引导 — 上报/加分/扣分分步输入
        if (creditManager != null && creditManager.isInChatFlow(p)) {
            e.setCancelled(true);
            creditManager.handleChatInput(p, msg);
            return;
        }
        
        // ★ 先探一次禁言状态：若刚好到期，isMuted() 内部会立即解禁并打上
        //   「需重新人机验证」标记（2026-10-08：解禁≠解除人机验证）
        if (chatFilter != null) {
            chatFilter.isMuted(p.getName());
        }

        // ★ 第64批：信誉积分聊天违规检测 — 脏话/违规链接扣分（不阻止聊天）
        if (creditManager != null) {
            creditManager.checkChatViolation(p, msg);
        }

        // ===== 新玩家验证码检查（N+1机制） =====
        if (chatFilter != null && chatFilter.isEnabled()) {
            ChatFilterManager.VerificationResult vr = chatFilter.checkNewPlayerVerification(p);
            
            if (vr == ChatFilterManager.VerificationResult.NEED_VERIFICATION) {
                // ★ 首次触发验证码 → 缓存消息, 拦截
                chatFilter.cachePendingMessage(p.getName(), msg);
                chatFilter.generateMathVerification(p.getName());
                p.sendMessage("§e[验证码] 请先回答验证码才能发言");
                e.setCancelled(true);
                return;
            }

            if (vr == ChatFilterManager.VerificationResult.TIMEOUT) {
                // ★ 30秒超时：不放行（已在 ChatFilterManager 里清旧题并换新题）
                //   这条消息：纯数字按"超时的答案"吞掉，其它照样缓存，避免玩家打的字丢失
                if (!msg.trim().matches("-?\\d+")) {
                    chatFilter.cachePendingMessage(p.getName(), msg);
                }
                e.setCancelled(true);
                return;
            }
            
            if (vr == ChatFilterManager.VerificationResult.PENDING) {
                // 验证进行中：当前聊天框输入就是答案
                // ★ 如果是GUI验证码，跳过聊天答案
                ChatFilterManager.VerificationData vd = chatFilter.verificationData.get(p.getName());
                if (vd != null && vd.type == ChatFilterManager.VerificationType.GUI) {
                    // GUI验证码，聊天输入不算答案，拦截
                    e.setCancelled(true);
                    return;
                }
                
                ChatFilterManager.VerificationResult checkResult = chatFilter.checkAnswer(p.getName(), msg);
                if (checkResult == ChatFilterManager.VerificationResult.VERIFIED) {
                    // ★ 答对了 → 释放所有缓存消息 + 当前消息
                    chatFilter.broadcastCachedMessages(p.getName());
                    Bukkit.broadcastMessage(p.getDisplayName() + ": " + msg);
                    // 35批：机翻无条件执行——验证通过手动广播的这条也照常追加机翻
                    tryScheduleChatTranslation(p, msg);
                    p.sendMessage("§a§l[验证码] §a验证通过！");
                    e.setCancelled(true);
                    return;
                } else if (checkResult == ChatFilterManager.VerificationResult.FAILED) {
                    // ★ 答错了 → 清除缓存，但保留原题让玩家重答
                    //   （换题会导致「看着旧题答新题」，永远答不对）
                    chatFilter.clearPendingMessages(p.getName());
                    p.sendMessage("§c§l[验证码] §c回答错误，请重新回答");
                    e.setCancelled(true);
                    return;
                }
                // PENDING → 未识别的答案类型，拦截
                e.setCancelled(true);
                return;
            }
            // VERIFIED → 正常放行聊天（但先检查URL）
        }
        
        // ===== 冻结检查 =====
        if (isFrozen(p)) {
            e.setCancelled(true);
            return;
        }
        
        // ★ CDK/经济/债券输入拦截 — 必须在所有聊天处理之前
        if (this.getCDK() != null && this.getCDK().isListening(p.getName())) {
            e.setCancelled(true);
            this.getCDK().onChat(p, msg);
            return;
        }

        // ★ 第57批续5: /webbind approve 密码输入拦截
        String pendingBindReq = pendingWebbindApprove.get(p.getName());
        if (pendingBindReq != null) {
            e.setCancelled(true);
            String input = msg.trim();
            // 拒绝选项
            if (input.equalsIgnoreCase("拒绝") || input.equalsIgnoreCase("reject")) {
                pendingWebbindApprove.remove(p.getName());
                p.sendMessage("§e已拒绝，网页端直接返回");
                webManager.submitWebEmailBindResult(pendingBindReq, p.getName(),
                        "reject", "", status -> {});
                return;
            }
            // ★ 第57批续10：接入统一风控（RiskControlManager），与 /login 完全一致
            //   密码错5次 → Bukkit真实封禁5分钟 + 踢出 + 报警邮件（不再仅提示）
            if (riskControl != null && riskControl.isBanned(p.getName())) {
                int rem2 = riskControl.getBanRemainingSeconds(p.getName());
                pendingWebbindApprove.remove(p.getName());
                p.sendMessage("§c§l[风控] §f密码错误次数过多，账号已被临时封禁 §e"
                        + rem2 + " §f秒");
                return;
            }
            String pwdSalt2 = (String) db.getField(p.getName(), "password_salt");
            String pwdHash2 = PasswordUtils.hash(input, pwdSalt2);
            String pwdResult2 = db.checkPasswordWithFallback(p.getName(), pwdHash2);
            if (pwdResult2 == null) {
                int remaining2 = riskControl != null
                        ? riskControl.recordFailAttempt(p) : 4;
                if (remaining2 < 0) {
                    // 已达阈值：triggerBan 已真实封禁并踢出
                    return;
                }
                p.sendMessage("§c密码错误");
                if (remaining2 > 0) {
                    p.sendMessage("§c§l[风控] §f剩余 §e" + remaining2 + " §f次尝试机会");
                } else {
                    p.sendMessage("§c§l[风控] §f连续5次失败，已被临时封禁");
                    pendingWebbindApprove.remove(p.getName());
                }
                return;
            }
            // 验证通过，重置风控计数
            if (riskControl != null) riskControl.onLoginSuccess(p.getName());
            String reqId2 = pendingBindReq;
            pendingWebbindApprove.remove(p.getName());
            p.sendMessage("§e正在提交批准…");
            webManager.submitWebEmailBindResult(reqId2, p.getName(),
                    "approve", "", true, status -> {});
            return;
        }

        // ★ 2FA 解绑确认输入拦截（30秒 confirm 窗口，
        //   输入 confirm=解绑，其它任意内容/超时=取消）
        if (twofa != null && twofa.isRemoveConfirming(p)) {
            e.setCancelled(true);
            twofa.handleRemoveConfirm(p, msg);
            return;
        }

        // ★ 管理员配置输入拦截（GUI点击后聊天栏输入）
        if (areaProtection != null && areaProtection.handleConfigInput(p, msg)) {
            e.setCancelled(true);
            return;
        }

        // ★ 添加成员输入拦截（GUI点击后聊天栏输入玩家名）
        if (areaProtection != null && areaProtection.handleAddMemberInput(p, msg)) {
            e.setCancelled(true);
            return;
        }

        // ★ 效果管理输入拦截（GUI点击后聊天栏输入效果名）
        if (areaProtection != null && areaProtection.handleEffectInput(p, msg)) {
            e.setCancelled(true);
            return;
        }

        // ★ 领地公告管理输入拦截（CLI输入进出消息）
        if (areaCLIManager != null && areaCLIManager.handleAnnouncementInput(p, msg)) {
            e.setCancelled(true);
            return;
        }

        // ★ 过户领地输入拦截（CLI输入新所有者名）
        if (areaProtection != null && areaProtection.handleTransferInput(p, msg)) {
            e.setCancelled(true);
            return;
        }

        // ★ 用户组配置编辑输入拦截（CLI/GUI输入价格/数量等）
        if (areaProtection != null && areaProtection.handleGroupEditInput(p, msg)) {
            e.setCancelled(true);
            return;
        }

        // ★ 传送系统管理员配置聊天输入拦截
        if (teleportMgr != null && teleportMgr.handleTeleportAdminChat(p, msg)) {
            e.setCancelled(true);
            return;
        }

        // ★ 菜单聊天输入
        if (getMenu().isEditing(p.getName())) {
            e.setCancelled(true);
            getMenu().onChat(p, msg);
            return;
        }

        // ★ 125 续15l：/rules 聊天输入。仅当玩家显式进入「/rules cli」分页模式（cliActive）时接管；
        //   拦截 数字 / 精确协议名 / prev|next|back|quit，其它普通聊天一律放行（不 cancel、不 return、不吞）。
        //   15s 无操作自动退出分页模式（RulesCLIManager.restartCliTimer），避免永久吞聊天。
        if (rulesCLIManager != null && rulesCLIManager.isViewing(p.getName())) {
            String low = msg.trim().toLowerCase();
            boolean isRulesCmd = low.equals("quit") || low.equals("q") || low.equals("prev")
                    || low.equals("next") || low.equals("back") || msg.trim().matches("[0-9]+");
            if (isRulesCmd || rulesCLIManager.matchesSignedAgreement(p.getName(), msg.trim())) {
                e.setCancelled(true);
                rulesCLIManager.onChat(p, msg);
                return;
            }
            // 非精确匹配 → 普通聊天放行，不打招呼
        }

        // ===== 聊天输入流程（改密码/绑邮箱等） =====
        if (chatInput.isInFlow(p)) {
            e.setCancelled(true);
            chatInput.handleInput(p, msg, this);
            return;
        }

        // ===== 管理员密码验证 =====
        if (pendingAdminAuth.contains(p.getName())) {
            e.setCancelled(true);
            pendingAdminAuth.remove(p.getName());
            if (msg.equals(config.adminPassword)) {
                p.sendMessage("§a验证通过");
                p.sendMessage("§7输入的密码已验证");
            } else {
                p.sendMessage("§c密码错误");
            }
            return;
        }

        // ★ 用户组聊天前缀：检查玩家所属组，在名字前加 [组名] 前缀（颜色由组配置决定）
        String chatPrefix = "";
        if (userGroupManager != null) {
            UserGroupManager.UserGroupConfig highestGroup = userGroupManager.getHighestGroup(p.getName());
            if (highestGroup != null) {
                chatPrefix = highestGroup.displayColor + "[" + highestGroup.name + "]§f";
            }
        }
        // ★ 第31批（#201）：拉黑玩家签名加在消息【尾部】——
        //   「你好今天怎么样  ----我是罪人user」（空2格 + 签名），不再放最前面
        String chatSuffix = "";
        if (isBlacklisted(p)) {
            chatSuffix = "  ----我是罪人" + p.getName();
        }
        if (!chatPrefix.isEmpty() || !chatSuffix.isEmpty()) {
            e.setFormat(chatPrefix + "%1$s: %2$s" + chatSuffix);
        }

        // ===== 聊天过滤 - 开关检查 =====
        if (!chatFilter.isEnabled()) {
            // 35批：机翻无条件执行——过滤关闭也照常追加英文机翻（机翻是展示功能，不随开关走）
            tryScheduleChatTranslation(p, msg);
            return;
        }

        // ===== 白名单玩家 =====
        if (chatFilter.isPlayerWhitelisted(
                p.getName())) {
            // 35批：机翻无条件执行——加白玩家不过滤，但英文机翻照常（机翻没有任何豁免）
            tryScheduleChatTranslation(p, msg);
            return;
        }

        // ===== 禁言检查 =====
        if (chatFilter.isMuted(p.getName())) {
            e.setCancelled(true);
            String r = chatFilter.getMuteReason(p.getName());
            String issuer = chatFilter.getMuteIssuer(p.getName());
            long start = chatFilter.getMuteStart(p.getName());
            long expire = chatFilter.getMuteExpire(p.getName());
            if (r == null) r = "未填写";
            if (issuer == null) issuer = "系统";
            StringBuilder sb = new StringBuilder("§c§l你已被禁言");
            sb.append("\n§7原因: §f").append(r);
            sb.append("\n§7执行人: §f").append(issuer);
            if (start > 0)
                sb.append("\n§7处罚开始: §f")
                  .append(new SimpleDateFormat("yyyy年M月d日 HH点mm分")
                          .format(new Date(start)));
            if (expire > 0)
                sb.append("\n§7处罚到期: §f")
                  .append(new SimpleDateFormat("yyyy年M月d日 HH点mm分")
                          .format(new Date(expire)));
            p.sendMessage(sb.toString());
            return;
        }

        // ===== 广告机检测 =====
        if (chatFilter.checkAdBotBehavior(p.getName(), msg)) {
            e.setCancelled(true);
            p.kickPlayer("§c§l[反广告] 检测到广告机行为，已被踢出服务器");
            // 发送管理员通知邮件
            chatFilter.sendAdminNotification(
                "[安全告警] 检测到广告机",
                "玩家: " + p.getName() + "\n" +
                "行为: 短时间内多次发送非白名单链接且包含推广内容\n" +
                "IP: " + (p.getAddress() != null ? p.getAddress().getAddress().getHostAddress() : "未知") +
                "\n时间: " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date())
            );
            return;
        }

        // ===== 敏感词过滤（静默本地模式） =====
        {
            List<String> ms = chatFilter.checkSensitiveWords(msg);
            if (!ms.isEmpty()) {
                e.setCancelled(true);
                try {
                    String fmt = e.getFormat();
                    if (fmt == null) fmt = "<%1$s> %2$s";
                    p.sendMessage(String.format(fmt, p.getDisplayName(), msg));
                } catch (Exception ignored) {
                    // 格式渲染失败 → 静默丢弃（玩家不看到消息但也不广播）
                }
                chatFilter.incrementViolation(p.getName());
                int sc = chatFilter.getViolationCount(p.getName());
                // ★ 第65批修复（#338）：最小信息泄露——不告诉玩家命中的敏感词、
                //   累计次数、处罚档位。只告知消息被拦截，避免被用作绕过探测工具。
                getLogger().info("[Sdf1_chat] " + p.getName() + " 命中敏感词，累计违规 " + sc + " 次，消息已拦截");
                p.sendMessage("§c§l[聊天过滤] §7你的消息包含违规内容，已被拦截");
                String swReason = "说出敏感词("
                        + ms.get(0) + ")";
                String ptype = chatFilter.applyPunishment(
                        p, sc, swReason, "系统");
                if (!"warn".equals(ptype)) {
                    chatFilter.resetViolationCount(p.getName());
                }
                return;
            }
        }

        // ===== IPv4/IPv6 地址检测（35批修订口径：加白 IP / 加白玩家不受影响，
        //      其它玩家消息含 IPv4/IPv6 一律无条件拦截）=====
        // 加白玩家：上面「白名单玩家」已早退，根本走不到这里；
        // 加白 IP：复用 chat.txt「白名单」节条目（isWhitelisted，支持完整 IP 与 *.x.x.x 后缀），
        // 消息里的 IP 全部加白才放行，出现任何一个未加白的 IP 即拦。
        if (chatFilter != null && chatFilter.containsNonWhitelistedIp(msg)) {
            e.setCancelled(true);
            p.sendMessage("§c§l[聊天过滤] §7消息包含未加白的 IP 地址，已被拦截");
            chatFilter.incrementViolation(p.getName());
            int ipCount = chatFilter.getViolationCount(p.getName());
            p.sendMessage(chatFilter.msg(
                    "chat_url_violation",
                    "count", String.valueOf(ipCount)));
            chatFilter.applyPunishment(p, ipCount,
                    "发送IP地址", "系统");
            return;
        }

        // ===== URL检测 =====
        List<String> urls =
                chatFilter.extractUrls(msg);
        if (urls.isEmpty()) {
            // 28批：无链接的正常消息放行 → 触发英文聊天机翻（不拦截，追加双语展示）
            tryScheduleChatTranslation(p, msg);
            return;
        }

        // 过滤白名单 + 下划线误匹配（player_name 不在非法域名列表则跳过）
        List<String> blocked = new ArrayList<>();
        for (String url : urls) {
            if (chatFilter.shouldBlockUrl(url)) {
                blocked.add(url);
            }
        }
        if (blocked.isEmpty()) {
            // 28批：URL 全部放行（白名单/未命中非法后缀）→ 同样触发英文聊天机翻
            tryScheduleChatTranslation(p, msg);
            return;
        }

        // 取消消息
        e.setCancelled(true);

        for (String url : blocked) {
            p.sendMessage(chatFilter.msg(
                    "chat_url_blocked",
                    "url", url));
        }

        // 增加违规计数
        chatFilter.incrementViolation(p.getName());
        int count = chatFilter.getViolationCount(
                p.getName());
        p.sendMessage(chatFilter.msg(
                "chat_url_violation",
                "count", String.valueOf(count)));

        // 处罚
        chatFilter.applyPunishment(p, count,
                "发送违规链接", "系统");
        
        // ===== 广告机检测（独立于URL过滤） =====
        if (chatFilter.checkAdBotBehavior(p.getName(), msg)) {
            e.setCancelled(true);
            p.kickPlayer("§c§l[反广告] 检测到广告机行为，已被踢出服务器");
            chatFilter.sendAdminNotification(
                "[安全告警] 检测到广告机",
                "玩家: " + p.getName() + "\n" +
                "行为: 短时间内多次发送非白名单链接且包含推广内容\n" +
                "IP: " + (p.getAddress() != null ? p.getAddress().getAddress().getHostAddress() : "未知") +
                "\n时间: " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date())
            );
            return;
        }
        
        // ===== 补签确认 =====
        if (pendingBackCheck.containsKey(
                p.getName())) {
            e.setCancelled(true);
            String data = pendingBackCheck
                    .remove(p.getName());
            String[] parts = data.split(":");
            String dateStr = parts[0];
            int totalPoints =
                    Integer.parseInt(parts[1]);

            if (msg.trim().equals("1")
                    || msg.trim()
                    .equalsIgnoreCase("yes")
                    || msg.trim().contains("是")
                    || msg.trim().contains("愿意")) {
                int extra = totalPoints - 10;
                if (extra > 0
                        && !db.deductPoints(
                        p.getName(), extra)) {
                    db.addPoints(p.getName(), 10);
                    p.sendMessage("§c积分也不足，"
                            + "10积分已退还");
                    return;
                }
                checkIn.doBackCheckIn(p, dateStr);
                p.sendMessage("§a补签成功！日期: "
                        + dateStr + " §7(扣除"
                        + totalPoints
                        + "积分，免经济)");
                playSuccessSound(p);
            } else {
                db.addPoints(p.getName(), 10);
                p.sendMessage("§c补签已取消，"
                        + "10积分已退还");
            }
            return;
        }

    }

// ==================== 聊天过滤辅助方法 ====================

    // ===== 英文聊天机翻（28批新增，35批去豁免） =====
    /** 机翻专用线程池（HTTP 阻塞最多 ~9s，不能占用 ForkJoinPool.commonPool） */
    /** ★ 第123批再续11：机翻调度入口诊断日志节流（原文 → 上次打日志时间戳） */
    private final java.util.concurrent.ConcurrentHashMap<String, Long> chatTransDiagTs = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ExecutorService chatTransPool =
            java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "Sdf1-chat-translator");
                t.setDaemon(true);
                return t;
            });

    /**
     * 英文聊天机翻调度（28批用户定稿口径，35批修正「机翻无条件执行，没有豁免」）：
     * - 所有消息一律不拦截、原样放行（交 MC 自行处理），本方法只做「追加双语展示」；
     * - 触发口径不变：整条消息不含任何中文字符（如 what are you doing?）才机翻，
     *   原始消息由 MC 正常广播之后，再追加一条「[机翻] 原文 → 译文」；
     *   中文/中英夹杂（如「你需要用water来免伤」）一律原样输出、不做机翻
     *   —— 脱离第三方模型无法判定英文单词在语境中的真实含义，强行翻反而出错。
     * - ★ 35批：无条件执行、没有任何豁免 —— 10秒/人冷却与 200 字符上限已删除，
     *   每条英文消息都触发机翻（白名单玩家/过滤关闭/验证通过等早退路径也补了调度）。
     * - ★ 35批修订2：触发口径收紧（防乱翻/防浪费 API）——
     *   ① 整条消息必须包含 ≥3 个英文字母（"a"→「一个」、「abc」→「美国广播公司」属乱翻，跳过）；
     *   ② 消息内含域名 / IPv4 / IPv6 地址的一律不发机翻（地址由过滤体系管辖，翻了无意义）。
     * - ★ 98批：mod 客户端/模组关键词不发机翻（fabric→「织物」这类结果毫无意义，纯浪费 API）——
     *   词表为插件数据目录 mod_keywords.txt（# 注释，每行一词，可自增删，reload 生效）。
     * - ★ 35批修订3：在线玩家名内存关 —— 整条消息就是玩家名（无上下文）→ 跳过；
     *   名字夹在上下文里 → 摘成占位符只翻剩余部分，译文回来换回原名，名字永不被翻译。
     * 异步：HTTP 翻译在线程池执行（每源3s超时，YOUDAO→JIANXIN→GOOGLE 降级），
     * 结果回主线程广播；任何异常静默吞掉，绝不影响聊天主流程。
     */
    private void tryScheduleChatTranslation(Player p, String msg) {
        try {
            if (p == null || msg == null) return;
            String text = msg.trim();
            if (text.isEmpty()) return;
            // ★ 第123批再续11：调度入口阶段日志（同一原文 10 秒节流），定位长句静默断点
            long nowD = System.currentTimeMillis();
            Long lastD = chatTransDiagTs.get(text);
            if (lastD == null || nowD - lastD > 10000L) {
                chatTransDiagTs.put(text, nowD);
                getLogger().info("[机翻调度] 进入 玩家=" + p.getName()
                        + " 原文前30字=" + text.substring(0, Math.min(30, text.length())));
            }
            // 触发口径（第123批再续4 用户定调「非简中→自动机翻，句子不限长短」）：
            //   整条消息「不含任何简体中文字符」才机翻（含简中=原样输出）；
            //   不再要求 ≥3 个英文字母——德语（ä/ö/ü/ß）、日语（假名）、法语等
            //   非拉丁字母文本此前被字母数门槛漏掉（用户截图实锤：德语/日语整句不翻）。
            //   "a"、"hi" 这类 1~2 字母短串交给 translateChatText 的「译文==原文判 null」
            //   兜底（翻出来没意义就不展示），不在这里浪费判断。
            //
            //   ★ 第123批再续13g（用户实锤「日语被闸1跳过」）：
            //     旧判据 `c>='一' && c<='鿿'` 把「基本汉字区」当成「简中」，但日语汉字
            //     （我/作/画/図/書/数…）与简体汉字【共用同一 CJK 统一区】，导致日语句
            //     「この操作は私が自ら計画した…」（含 我/作/画）被误判「含简中」而跳过，
            //     可日语属于「非简中」本应自动机翻。修复：判「含简中」时排除「含日文明示特征」
            //     （平假名 U+3040~309F / 片假名 U+30A0~30FF）的句子——含假名=日语→放行去翻；
            //     不含假名的纯汉字句才当简中跳过。
            boolean hasChinese = false;
            boolean hasKana = false; // 日语假名（平/片）→ 日文明示特征
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c >= '一' && c <= '鿿') { hasChinese = true; }
                if ((c >= 0x3040 && c <= 0x309F) || (c >= 0x30A0 && c <= 0x30FF)) { hasKana = true; }
            }
            if (hasChinese && !hasKana) {
                getLogger().info("[机翻调度] 闸1含简中(无日语假名)→跳过 玩家=" + p.getName()
                        + " 原文前30字=" + text.substring(0, Math.min(30, text.length())));
                return;
            }
            // ★ 第123批再续13（用户定调「只翻译非中文&非纯数字，≤3字符跳过」）：
            //   纯数字（24、123.45、1,000）翻出来是「24个」这类无意义结果，纯浪费 API；
            //   总字符 ≤3（"hi"/"ok"/"24"/"1"）同样无意义。两者都直接跳过不翻。
            //   判据：去掉所有空白后，若全是数字（可含小数点/千分位逗号/负号）→ 纯数字跳过；
            //         若去空白后长度 ≤3 → 短串跳过。（"24" 既纯数字又 ≤3，命中第一条即跳）
            String compact = text.replaceAll("\\s+", "");
            boolean pureNumber = compact.matches("-?[0-9][0-9.,]*");   // 纯数字（含小数/千分位/负号）
            if (pureNumber || compact.length() <= 3) {
                getLogger().info("[机翻调度] 闸0.5无意义短串/纯数字→跳过 玩家=" + p.getName()
                        + " 原文=" + (text.length() > 20 ? text.substring(0, 20) + "…" : text));
                return;
            }
            // 触发口径（35批修订2）：消息内含域名 / IPv4 / IPv6 地址的一律不发机翻 ——
            // 这类内容由过滤体系管辖（域名按 illegal_domains.txt 后缀、IP 按加白名单），
            // 对地址做机翻毫无意义（2408:8352::1 翻出来还是原样），纯浪费 API 次数。
            if (chatFilter != null) {
                if (!chatFilter.extractIpAddresses(text).isEmpty()) {
                    getLogger().info("[机翻调度] 闸2含IP→跳过 玩家=" + p.getName()
                            + " IP=" + chatFilter.extractIpAddresses(text));
                    return;
                }
                // ★ 第123批再续11：URL 闸只拦「真正会被 onChat 拦截的 URL」（显式协议:// 或
                //   命中非法域名后缀），裸域名 token 误判（如 "myself. It" 被点分隔支匹配成
                //   "myself.it"，it=意大利 ccTLD 在 illegal_domains.txt 里）不再静默吞掉整句翻译。
                //   判据：extractUrls 结果里存在 shouldBlockUrl==true 的才拦；
                //   白名单/合法/纯误判的裸 token 放行机翻。
                List<String> urlsFound = chatFilter.extractUrls(text);
                boolean hasBlockingUrl = false;
                for (String u : urlsFound) {
                    if (u.contains("://") || chatFilter.shouldBlockUrl(u)) {
                        hasBlockingUrl = true;
                        break;
                    }
                }
                if (hasBlockingUrl) {
                    getLogger().info("[机翻调度] 闸3含真URL→跳过 玩家=" + p.getName()
                            + " URL=" + urlsFound);
                    return;
                }
            }
            // 触发口径（98批）：mod 客户端/模组关键词不发机翻 ——
            // "fabric" 翻成「织物」、「neoforge」翻出来还是原文，这类词翻译纯属浪费 API 次数。
            // 词表见插件数据目录 mod_keywords.txt（# 注释，每行一个词，可自增删）。
            if (MaterialTranslator.isModRelatedMessage(text)) {
                getLogger().info("[机翻调度] 闸4mod词→跳过 玩家=" + p.getName()
                        + " 原文前30字=" + text.substring(0, Math.min(30, text.length())));
                return;
            }
            // 触发口径（35批修订3/97批修复）：在线玩家名内存关 —— 玩家名不是英文，不做翻译对象
            // ① 整条消息就是玩家名（名字前后无任何上下文）→ 跳过机翻，不浪费 API；
            // ② 名字夹在上下文里（如 "Notch hi there"）→ 把名字摘成 @N@ 占位符、
            //    只翻剩余部分，译文回来后再把占位符换回原名 —— 玩家名永远原样展示。
            //    ★ 97批修复：曾用 "@@N@@" 双圈占位，但有道API实测会把 "@@0@@" 整个丢弃
            //    （"the player @@0@@ skin is a dog?" → "玩家的皮肤是一只狗？"，玩家名丢失），
            //    改用 "@N@" 单圈后有道原样返回（"玩家@0@皮肤是一只狗？"）。还原正则兼容 @N@/@@N@@。
            // 名字按词边界匹配（前后不许紧贴字母/数字），防止玩家 "cat" 误伤 "category"。
            String toTranslate = text;
            final java.util.List<String> usedNames = new java.util.ArrayList<>();
            java.util.List<String> onlineNames = new java.util.ArrayList<>();
            for (Player online : Bukkit.getOnlinePlayers()) {
                onlineNames.add(online.getName());
            }
            if (!onlineNames.isEmpty()) {
                // 长名优先，防止短名先吃掉长名的前缀（如 Notch 先匹配 NotchBoy）
                onlineNames.sort((a, b) -> b.length() - a.length());
                String stripped = text;
                for (String nm : onlineNames) {
                    java.util.regex.Pattern namePat = java.util.regex.Pattern.compile(
                            "(?<![A-Za-z0-9])" + java.util.regex.Pattern.quote(nm) + "(?![A-Za-z0-9])",
                            java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE);
                    java.util.regex.Matcher m = namePat.matcher(stripped);
                    if (!m.find()) continue;
                    String token = "@" + usedNames.size() + "@";
                    stripped = m.replaceAll(java.util.regex.Matcher.quoteReplacement(token));
                    usedNames.add(nm);
                }
                if (!usedNames.isEmpty()) {
                    // 去掉占位符后若已无上下文 → 整条就是玩家名 → 跳过机翻
                    String bare = stripped.replaceAll("@[0-9]+@", "");
                    if (bare.replaceAll("[^A-Za-z]", "").isEmpty()) return;
                    toTranslate = stripped;
                }
            }

            final String original = text;
            final String toSend = toTranslate;
            final String sender = p.getName();
            // ★ 再续11：占位符段诊断（命中玩家名 + 实际 toSend）
            getLogger().info("[机翻调度] 闸5玩家名占位 玩家=" + p.getName()
                    + " 命中=" + usedNames + " toSend前30字=" + toSend.substring(0, Math.min(30, toSend.length())));
            java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> MaterialTranslator.translateChatText(toSend), chatTransPool)
                .thenAccept(zh0 -> {
                    getLogger().info("[机翻调度] 翻译链返回 玩家=" + sender
                            + " zh0=" + (zh0 == null ? "null" : "[" + zh0.substring(0, Math.min(40, zh0.length())) + "]"));
                    if (zh0 == null || zh0.isEmpty()) return;
                    // 占位符换回玩家原名（容忍翻译API在占位符里插空格，如 "@ 1 @"）
                    // 有道API返回原样 "@0@"；部分源可能再包一层 → 正则同时容忍 @N@ 与 @@N@@
                    // ★ 遗留修复（2026-11-18）：有道API实测会把 "@0@" 改造成 "@@0"（单尾），
                    //   旧正则 "@@?\s*N\s*@@?" 只匹配 @N@/@N/@@N@@，漏了 @@N 单尾 → 占位符残留显示。
                    //   改为同时匹配：@N@、@@N@@、@@N、@N、@@N 单尾/单头/双圈 全部形式。
                    String zh = zh0;
                    for (int i = 0; i < usedNames.size(); i++) {
                        // 匹配顺序：先双圈 @@N@@，再单尾 @@N / 单头 N@@，最后 @N@ 与裸 @N
                        zh = zh.replaceAll("@@?\\s*" + i + "\\s*@@?",
                                java.util.regex.Matcher.quoteReplacement(usedNames.get(i)));
                        // 二次保险：处理翻译API把 "@@0" 单尾 改造成 "0" 裸数字或 "@ 0" 带空格变体
                        zh = zh.replaceAll("\\s*@@?\\s*" + i + "\\s*@@?",
                                java.util.regex.Matcher.quoteReplacement(usedNames.get(i)));
                    }
                    final String translated = zh;
                    // 切主线程追加「机翻」双语展示（原始消息已由 MC 自行广播）
                    Bukkit.getScheduler().runTask(this, () ->
                        Bukkit.broadcastMessage("§8[机翻] §7" + sender + ": §f"
                                + original + " §7→ §a" + translated));
                });
        } catch (Throwable ignored) {
            // 机翻任何异常都不影响聊天
        }
    }

    /**
     * 过滤内容中的链接（用于告示牌、编辑书等非聊天场景）
     * @return 是否有违规链接
     */
    private boolean filterLinkInContent(Player p, String content) {
        if (content == null || content.isEmpty()) return false;
        if (chatFilter == null || !chatFilter.isEnabled()) return false;
        if (chatFilter.isPlayerWhitelisted(p.getName())) return false;
        // 35批修订：私信/告示牌/书本内容同样拦 IP —— 加白 IP 放行，其余 IPv4/IPv6 无条件拦
        // （加白玩家已在上一行豁免）
        if (chatFilter.containsNonWhitelistedIp(content)) {
            p.sendMessage("§c§l[聊天过滤] §7内容包含未加白的 IP 地址，已被拦截");
            return true;
        }

        List<String> urls = chatFilter.extractUrls(content);
        if (urls.isEmpty()) return false;
        
        List<String> blocked = new ArrayList<>();
        for (String url : urls) {
            if (chatFilter.shouldBlockUrl(url)) {
                blocked.add(url);
            }
        }
        if (blocked.isEmpty()) return false;
        
        p.sendMessage(chatFilter.msg("chat_url_blocked", "url", blocked.get(0)));
        chatFilter.incrementViolation(p.getName());
        int count = chatFilter.getViolationCount(p.getName());
        p.sendMessage(chatFilter.msg("chat_url_violation", "count", String.valueOf(count)));
        chatFilter.applyPunishment(p, count);
        return true;
    }

    // 在 getter 区域添加
    public MenuManager getMenu() {
        return menu;
    }
    public PVPManager getPVPManager() {
        return pvpManager;
    }
    
    /**
     * ★ 第35批：公告计分板（可能被置 null）。
     */
    public AnnouncementBoard getAnnouncementBoard() {
        return announcementBoard;
    }

    public PVPArenaManager getPVPArenaManager() {
        return pvPArenaManager;
    }

    public PVPTestManager getPVPTestManager() {
        return pvpTestManager;
    }

    public PVPCustomModeManager getCustomModeManager() {
        return customModeManager;
    }
    /** 统一离开 PVP 场景：测试场优先，否则竞技场 */
    public void leavePVP(Player p) {
        if (pvpTestManager != null && pvpTestManager.isInTest(p)) {
            pvpTestManager.leaveTest(p);
        } else {
            pvPArenaManager.leaveArena(p);
        }
    }

    /**
     * ★ 第123批：玩家是否「在 PVP 竞技体系内」（/pvp leave 管辖判定用）。
     * 覆盖公共竞技场 + 私人房 + 私人陪练(password)房——
     * 旧口径只看 inPVPArena，password 房落地走 onPlayerEnterPVPWorld 登记前就被
     * /pvp leave 判成「你不在PVP竞技场中」，且 password 房不在 leavePVP 管辖内。
     */
    public boolean isInPVPScope(Player p) {
        if (p == null) return false;
        if (pvpTestManager != null && pvpTestManager.isInTest(p)) return true;
        return pvPArenaManager.isInPVPArena(p.getName())
                || pvPArenaManager.isPrivateRoomWorld(p.getWorld().getName());
    }
    // 在 Main.java 中（与其他 getter 放一起）
    public AreaProtection getAreaProtection() {
        return areaProtection;
    }

// ==================== 我的钱包 ====================

    public void openMyWallet(Player p) {
        openWalletGUI(p, p.getName());
    }

    private void openWalletGUI(Player p, String target) {
        Inventory g = Bukkit.createInventory(
                null, 27, "§6§l我的钱包");


        ItemStack glass = new ItemStack(
                Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta gm = glass.getItemMeta();
        if (gm != null) {
            gm.setDisplayName(" ");
            glass.setItemMeta(gm);
        }
        for (int i = 0; i < 27; i++)
            g.setItem(i, glass);

        // 债券余额 (slot 4)
        int balance = bondManager.getBonds(target);
        g.setItem(4, mkItem(Material.GOLD_INGOT,
                "§6§l债券余额: §e" + balance + " §6枚",
                "§7当前持有的债券数量"));

        // 积分余额 (slot 5)
        int pointsBalance = points.getPoints(target);
        g.setItem(5, mkItem(Material.EMERALD,
                "§6§l积分余额: §e" + pointsBalance + " §6分",
                "§7当前持有的积分数量"));

        // 账户状态 (slot 10)
        String status = bondManager
                .getAccountStatus(target);
        if ("frozen".equals(status)) {
            g.setItem(10, mkItem(Material.REDSTONE,
                    "§c§l账户状态: 冻结中",
                    "§7无法进行任何资金交易"));
        } else {
            g.setItem(10, mkItem(Material.EMERALD,
                    "§a§l账户状态: 正常",
                    "§7账户运行正常"));
        }

        // 同IP玩家 (slot 11)
        if (target.equals(p.getName())) {
            List<String> sameIP = bondManager
                    .getSameIPPlayers(target);
            List<String> lore = new ArrayList<>();
            lore.add("§7同IP下注册的其他玩家:");
            if (sameIP.isEmpty()) {
                lore.add("§a  无");
            } else {
                for (String n : sameIP)
                    lore.add("§c  - " + n);
            }
            lore.add("§7");
            lore.add("§7转账限制:");
            lore.add("§7  不能与同IP玩家转账");
            g.setItem(11, mkItem(Material.PAPER,
                    "§e§l同IP玩家", lore.toArray(
                            new String[0])));
        }

        // 近7天流水 (slot 12)
        g.setItem(12, mkItem(Material.BOOK,
                "§e近7天流水",
                "§7点击查看最近7天交易记录"));

        // 近14天流水 (slot 13)
        g.setItem(13, mkItem(Material.BOOK,
                "§e近14天流水",
                "§7点击查看最近14天交易记录",
                "§8(系统最大支持14天)"));

        // 转账记录 (slot 14)
        g.setItem(14, mkItem(Material.PAPER,
                "§e转账记录",
                "§7点击查看所有转账明细"));

        // 返回 (slot 22)
        g.setItem(22, mkItem(Material.ARROW,
                "§7← 返回"));

        walletViewTarget.put(p.getName(), target);
        p.openInventory(g);
    }

// ==================== 流水记录GUI ====================

    public void openWalletTransactions(
            Player p, int days) {
        String target = walletViewTarget.getOrDefault(
                p.getName(), p.getName());
        openWalletTxGUI(p, target, days, false);
    }

    public void openWalletTransfers(Player p) {
        String target = walletViewTarget.getOrDefault(
                p.getName(), p.getName());
        openWalletTxGUI(p, target, 14, true);
    }

    private void openWalletTxGUI(Player p,
                                 String target,
                                 int days,
                                 boolean transfersOnly) {
        days = Math.min(days, 14); // 普通玩家最大14天
        String title = transfersOnly
                ? "§e§l转账记录 - " + target
                : "§e§l流水记录 - 近" + days
                  + "天 - " + target;

        Inventory g = Bukkit.createInventory(
                null, 54, title);

        List<Map<String, Object>> txs = transfersOnly
                ? bondManager.getTransferTransactions(
                target, days)
                : bondManager.getTransactions(
                target, days);

        int slot = 0;
        for (Map<String, Object> tx : txs) {
            if (slot >= 45) break;

            String type = (String) tx.get("type");
            int amount = ((Number) tx.get("amount"))
                    .intValue();
            String tgt = (String) tx.get("target_player");
            String reason = (String) tx.get("reason");
            int bal = ((Number) tx.get("balance_after"))
                    .intValue();
            long time = ((Number) tx.get("time"))
                    .longValue();

            boolean isExpense = "shop_buy".equals(type)
                    || "shop_packing".equals(type);
            boolean pos = isExpense ? false : (amount > 0);
            String sign = pos ? "+" : (isExpense ? "-" : "");
            String color = pos ? "§a" : (isExpense ? "§c" : (amount < 0 ? "§c" : ""));
// 金额取绝对值显示
            int displayAmount = Math.abs(amount);


            // 用 if-else 替代 switch 避免编译问题
            Material mat = Material.PAPER;
            if (BondManager.TX_TRANSFER_OUT.equals(type)) {
                mat = Material.RED_WOOL;
            } else if (BondManager.TX_TRANSFER_IN
                    .equals(type)) {
                mat = Material.LIME_WOOL;
            } else if (BondManager.TX_ADMIN_GIVE
                    .equals(type)) {
                mat = Material.GOLD_BLOCK;
            } else if (BondManager.TX_ADMIN_DEDUCT
                    .equals(type)) {
                mat = Material.REDSTONE_BLOCK;
            } else if (BondManager.TX_REDEEM
                    .equals(type)) {
                mat = Material.NAME_TAG;
            } else if (BondManager.TX_SHOP_BUY
                    .equals(type)) {
                mat = Material.CHEST;
            } else if (BondManager.TX_FREEZE
                    .equals(type)) {
                mat = Material.BARRIER;
            } else if (BondManager.TX_UNFREEZE
                    .equals(type)) {
                mat = Material.EMERALD_BLOCK;
            } else if (pos) {
                mat = Material.LIME_WOOL;
            } else {
                mat = Material.RED_WOOL;
            }
            String typeName = walletFormatType(type);

            List<String> lore = new ArrayList<>();
            lore.add("§7类型: " + typeName);
            lore.add("§7金额: " + color + sign + displayAmount
                    + " §6枚");

            if (tgt != null && !tgt.isEmpty())
                lore.add("§7对象: §e" + tgt);
            if (reason != null && !reason.isEmpty())
                lore.add("§7理由: §7" + reason);
            lore.add("§7余额: §f" + bal + " §6枚");
            lore.add("§8" + TX_SDF.format(
                    new Date(time)));

            ItemStack item = new ItemStack(mat);
            ItemMeta im = item.getItemMeta();
            if (im != null) {
                im.setDisplayName(color + sign + displayAmount
                        + " §6枚 - " + typeName);

                im.setLore(lore);
                item.setItemMeta(im);
            }
            g.setItem(slot, item);
            slot++;
        }

        if (txs.isEmpty()) {
            ItemStack empty = new ItemStack(
                    Material.BARRIER);
            ItemMeta em = empty.getItemMeta();
            if (em != null) {
                em.setDisplayName("§7暂无记录");
                empty.setItemMeta(em);
            }
            g.setItem(22, empty);
        } else if (txs.size() > 45) {
            g.setItem(49, mkItem(Material.PAPER,
                    "§7还有 " + (txs.size() - 45)
                            + " 条未显示"));
        }

        g.setItem(53, mkItem(Material.ARROW,
                "§7← 返回钱包"));

        p.openInventory(g);
    }


    private String walletFormatType(String type) {
        if (type == null) return "未知";
        switch (type) {
            case BondManager.TX_ADMIN_GIVE:
                return "管理员发放";
            case BondManager.TX_ADMIN_DEDUCT:
                return "管理员扣除";
            case BondManager.TX_TRANSFER_OUT:
                return "转出";
            case BondManager.TX_TRANSFER_IN:
                return "转入";
            case BondManager.TX_REDEEM:
                return "CDK兑换";
            case BondManager.TX_SHOP_BUY:
                return "商城购买";
            case BondManager.TX_DAILY_SIGN:
                return "签到奖励";
            case BondManager.TX_FREEZE:
                return "冻结";
            case BondManager.TX_UNFREEZE:
                return "解冻";
            default:
                return type;
        }
    }


    // ===== Inventory Close - 验证码GUI关闭处理 =====
    @EventHandler
    public void onInvClose(InventoryCloseEvent e) {
        if (!(e.getPlayer() instanceof Player))
            return;
        Player p = (Player) e.getPlayer();
        String title = e.getView().getTitle();
        
        // ★ 验证码GUI关闭 → 清除验证码状态，下次消息重新触发验证码
        if (title != null && title.contains("点击") && title.contains("完成验证")) {
            if (chatFilter != null && chatFilter.isEnabled()) {
                // 移除验证码数据
                chatFilter.verificationData.remove(p.getName());
                // 清除缓存的消息（关闭GUI时丢弃）
                List<String> cachedList = chatFilter.pendingMessages.remove(p.getName());
                if (cachedList != null) {
                    // 消息已丢弃，下次发消息会重新触发验证码
                }
                // 不加入verifiedPlayers，玩家需要重新通过验证
            }
        }
    }

    // ===== Inventory Click（旧逻辑 + 新主菜单布局 + 新功能） =====
    @EventHandler
    public void onInvClick(InventoryClickEvent e) {
        if (e.isCancelled()) return;
        if (!(e.getWhoClicked() instanceof Player))
            return;
        Player p = (Player) e.getWhoClicked();

        // ===== 验证码GUI点击处理 =====
        // 标题格式: "§e§l点击XX完成验证" （XX为中文物品名）
        String title = e.getView().getTitle();
        if (title != null && title.contains("点击") && title.contains("完成验证")) {
            e.setCancelled(true);
            if (e.getCurrentItem() == null || e.getCurrentItem().getType() == Material.AIR) return;
            String clickedMat = e.getCurrentItem().getType().name();
            if (chatFilter != null && chatFilter.isEnabled()) {
                ChatFilterManager.VerificationResult vr = chatFilter.checkGUIClick(p.getName(), clickedMat);
                List<String> cachedList = chatFilter.pendingMessages.get(p.getName());
                if (vr == ChatFilterManager.VerificationResult.VERIFIED) {
                    p.closeInventory();
                    p.sendMessage("§a§l[验证码] §a验证通过！");
                    if (cachedList != null) {
                        // N+1: 广播缓存消息
                        for (String cm : cachedList) {
                            Bukkit.broadcastMessage(p.getDisplayName() + ": " + cm);
                        }
                        chatFilter.pendingMessages.remove(p.getName());
                    }
                } else if (vr == ChatFilterManager.VerificationResult.TIMEOUT) {
                    // ★ 超时/旧题已被清理：不放行、不清缓存消息，直接换新题
                    p.closeInventory();
                    p.sendMessage("§c§l[验证码] §c上一题超时，已为你换新题");
                    chatFilter.generateMathVerification(p.getName());
                } else {
                    p.closeInventory();
                    chatFilter.pendingMessages.remove(p.getName());
                    p.sendMessage("§c§l[验证码] §c点击错误，请重新选择");
                    chatFilter.generateMathVerification(p.getName());
                }
            }
            return;
        }
        
        // ===== PVP装备选择GUI点击处理 =====
        if (title.equals("§6§l选择PVP装备")) {
            if (pvPArenaManager != null) {
                e.setCancelled(true);
                pvPArenaManager.handleEquipmentClick(p, e.getRawSlot());
            }
            return;
        }

        // ===== PVP练习测试场GUI点击处理 =====
        if (title.equals("§6§lPVP测试场")) {
            if (pvpTestManager != null) {
                e.setCancelled(true);
                pvpTestManager.handleClick(p, e.getRawSlot(), e.isShiftClick());
            }
            return;
        }

        // 传送面板不受登录冻结限制（基岩版玩家免登录也要能用）
        if (!title.equals("§6§l传送系统")) {
            if (isFrozen(p)) {
                e.setCancelled(true);
                return;
            }
        }
        int slot = e.getRawSlot();

        // ===== 工单 =====
        if (title.equals(TicketManager.T_TICKET_MAIN)
                || title.equals(
                TicketManager.T_TICKET_CREATE)
                || title.equals(
                TicketManager.T_TICKET_MY)
                || title.equals(
                TicketManager.T_TICKET_ADMIN)
                || title.equals(
                TicketManager.T_TICKET_DETAIL)
                || title.equals("§d§l服务商面板")
                || title.equals("§6§l抢单大厅")
                || title.equals(
                "§b§l我处理中的工单")) {
            if (e.getClickedInventory() == null)
                return;
            if (e.getClickedInventory()
                    != e.getView().getTopInventory())
                return;
            e.setCancelled(true);
            ticket.handleClick(p, title, slot);
            return;
        }

        // ===== 信誉积分 GUI 点击处理 =====
        if (title != null && title.contains("信誉积分")) {
            if (creditManager != null) {
                e.setCancelled(true);
                if (e.isRightClick()) {
                    creditManager.handleRightClick(p, slot, title);
                } else {
                    creditManager.handleClick(p, slot, title);
                }
            }
            return;
        }

        // ===== 垃圾箱 =====
        // ===== 垃圾回收站 =====
        if (title.equals("§6§l垃圾回收站")) {
            if (e.getClickedInventory() == null)
                return;

            // 玩家背包普通点击 → 完全不管
            if (e.getClickedInventory()
                    == p.getInventory()
                    && !e.isShiftClick()) {
                return;
            }

            // Shift+Click 从玩家背包存入
            if (e.isShiftClick()
                    && e.getClickedInventory()
                    == p.getInventory()
                    && e.getCurrentItem() != null
                    && e.getCurrentItem().getType()
                    != Material.AIR
                    && !isMenuSnowball(
                    e.getCurrentItem())) {
                e.setCancelled(true);
                long now = System.currentTimeMillis();
                Long last = garbageBusy.get(
                        p.getUniqueId());
                if (last != null && now - last < 200L)
                    return;
                garbageBusy.put(p.getUniqueId(), now);
                ItemStack toSave =
                        e.getCurrentItem().clone();
                int slotIndex = e.getSlot();

                // ★ 宝箱物品防护（事不过三，按物品单独计数）
                if (isTreasureItem(toSave)) {
                    UUID uid = p.getUniqueId();
                    // 按物品类型单独计数（玩家UUID+物品类型）
                    String itemKey = uid + ":" + toSave.getType().name();
                    int count = treasureDiscardCount
                            .getOrDefault(itemKey, 0) + 1;
                    treasureDiscardCount.put(itemKey, count);
                    if (count < 3) {
                        // 前两次：仅警告（事件已取消，物品仍在背包）
                        p.sendMessage("§c§l[防护] §f该物品是宝箱自定义物品，"
                                + "禁止投入垃圾站！"
                                + "§7（第" + count + "/3次警告）");
                    } else {
                        // 第三次：直接没收（从背包移除）
                        p.getInventory().setItem(slotIndex, null);
                        p.sendMessage("§c§l[防护] §f您多次尝试投入宝箱物品，"
                                + "物品已被没收！");
                        treasureDiscardCount.remove(itemKey);
                        // 清空该玩家的寻宝领取记录
                        if (treasureBridge != null && treasureBridge.isHooked()) {
                            int cleared = treasureBridge.clearPlayerAllClaims(p.getName());
                            if (cleared > 0) {
                                p.sendMessage("§7已清空" + cleared + "条寻宝领取记录");
                            }
                        }
                    }
                    return;
                }

                // ★ 正常物品：保存到数据库后从背包移除（防止刷物品）
                p.getInventory().setItem(slotIndex, null);
                garbage.saveItem(toSave);
                Bukkit.getScheduler()
                        .runTaskLater(this, () -> {
                            garbage.openRecyclePage(p, 0);
                        }, 1L);
                return;
            }

            // GUI 内点击 → 全部取消，由 garbage.handleClick 处理
            e.setCancelled(true);

            // 功能格 49-53
            if (slot >= 49 && slot <= 53) {
                garbage.handleClick(p, title, slot);
                return;
            }

            // 光标有物品 → 存入
            if (slot < 54
                    && e.getCursor() != null
                    && e.getCursor().getType()
                    != Material.AIR
                    && !isMenuSnowball(
                    e.getCursor())) {
                e.setCancelled(true);
                ItemStack toSave =
                        e.getCursor().clone();
                p.getOpenInventory().setCursor(null);

                // ★ 宝箱物品防护（事不过三，按物品单独计数）
                if (isTreasureItem(toSave)) {
                    UUID uid = p.getUniqueId();
                    // 按物品类型单独计数（玩家UUID+物品类型）
                    String itemKey = uid + ":" + toSave.getType().name();
                    int count = treasureDiscardCount
                            .getOrDefault(itemKey, 0) + 1;
                    treasureDiscardCount.put(itemKey, count);
                    if (count < 3) {
                        // 前两次：警告 + 踢回背包
                        p.sendMessage("§c§l[防护] §f该物品是宝箱自定义物品，"
                                + "禁止投入垃圾站！"
                                + "§7（第" + count + "/3次警告）");
                        p.getInventory().addItem(toSave);
                    } else {
                        // 第三次：直接没收
                        p.sendMessage("§c§l[防护] §f您多次尝试投入宝箱物品，"
                                + "物品已被没收！");
                        treasureDiscardCount.remove(itemKey);
                        // 清空该玩家的寻宝领取记录
                        if (treasureBridge != null && treasureBridge.isHooked()) {
                            int cleared = treasureBridge.clearPlayerAllClaims(p.getName());
                            if (cleared > 0) {
                                p.sendMessage("§7已清空" + cleared + "条寻宝领取记录");
                            }
                        }
                    }
                    return;
                }

                garbage.saveItem(toSave);
                Bukkit.getScheduler()
                        .runTaskLater(this, () -> {
                            garbage.openRecyclePage(p, 0);
                        }, 2L);
                return;
            }

            // 点击有 ID 的物品 → 取出
            if (slot < 54) {
                ItemStack inSlot =
                        e.getInventory().getItem(slot);
                if (inSlot != null
                        && inSlot.hasItemMeta()
                        && inSlot.getItemMeta()
                        .hasLore()) {
                    List<String> lore =
                            inSlot.getItemMeta().getLore();
                    if (lore != null && !lore.isEmpty()
                            && lore.get(0).startsWith(
                            "§7ID: #")) {
                        try {
                            String numStr = lore.get(0)
                                    .replace(
                                            "§7ID: #", "")
                                    .trim();
                            int dbId =
                                    Integer.parseInt(
                                            numStr);
                            // ★ 取回必须用 DB 原始存档：GUI 展示
                            //   副本的 lore 已被覆盖成「ID/点击取出
                            //   」，直接给玩家会抹掉 §8SN 行。
                            ItemStack original =
                                    garbage.fetchItem(dbId);
                            if (garbage.removeItem(
                                    dbId)) {
                                ItemStack give;
                                if (original != null) {
                                    give = original;
                                } else {
                                    // 兜底：存档读不到时退回展示
                                    // 副本，剥掉展示行
                                    give = inSlot.clone();
                                    ItemMeta gm =
                                            give.getItemMeta();
                                    if (gm == null)
                                        gm = Bukkit
                                                .getItemFactory()
                                                .getItemMeta(
                                                        give
                                                                .getType());
                                    gm.setLore(null);
                                    give.setItemMeta(gm);
                                }
                                // ★ SN 物品确保 §8SN 行在位（PDC 是
                                //   真值来源，lore 只是展示）
                                if (getSnManager() != null) {
                                    String gsn =
                                            getSnManager()
                                                    .readSn(give);
                                    String gtype =
                                            gsn == null
                                                    ? null
                                                    : getSnManager()
                                                            .detectType(give);
                                    if (gsn != null
                                            && gtype != null)
                                        getSnManager()
                                                .writeSn(
                                                        give,
                                                        gsn,
                                                        gtype);
                                }
                                java.util.Map<Integer,
                                        ItemStack> left =
                                        p.getInventory()
                                                .addItem(give);
                                // 背包满 → 掉脚下，绝不吞物品
                                // （DB 已删，此处不能直接丢弃）
                                if (left != null
                                        && !left.isEmpty()) {
                                    p.getWorld()
                                            .dropItemNaturally(
                                                    p.getLocation(),
                                                    give);
                                }
                                // ★ SN 物品取回 → 回到本人身上，
                                //   脱离管控的 12 小时计时清零
                                if (getSnManager() != null) {
                                    getSnManager()
                                            .onRecovered(give, p);
                                }
                                e.getInventory()
                                        .setItem(
                                                slot, null);
                            }
                        } catch (Exception ex) {
                            p.sendMessage(
                                    "§c取出失败");
                        }
                    }
                }
            }
            return;
        }


        // ===== [DEBUG] 标题追踪 =====
        {
            String dt = title;
            if (dt.contains("钱包")
                    || dt.contains("余额")
                    || dt.contains("流水")
                    || dt.contains("转账")) {
                getLogger().info(
                        "[DEBUG-CLICK] "
                                + "player=" + p.getName()
                                + " title=[" + dt + "]"
                                + " slot=" + slot
                                + " codePoints="
                                + debugCodePoints(dt));
            }
        }

        // ===== 二级菜单（.txt）—— 排除所有固定GUI =====
        if (title.startsWith("§6§l")
                && !title.equals(GUIManager.T_MAIN)
                && !title.equals(GUIManager.T_ADMIN)
                && !title.equals(GUIManager.T_MY_INFO)
                && !title.equals(GUIManager.T_INVITE)
                && !title.equals(
                GUIManager.T_MONTHLY_INVITE)
                && !title.equals(
                GUIManager.T_TASK_CENTER)
                && !title.equals(
                GUIManager.T_GIFT_STAGES)
                && !title.equals("§6§l任务面板")
                && !title.equals("§6§l垃圾回收站")
                && !title.equals("§6§l我的钱包")
                && !title.equals("§6§l余额操作")
                && !title.equals("§6§l传送系统")
                // ★ 二手商店系 GUI（2026-10-11）：点击由各自 handler 处理，
                //   不能被二级菜单分支 cancel 或把 49 号位当成「返回主菜单」
                && !title.equals("§6§l二手商店")
                && !title.equals("§6§l我的二手上架")
                && !title.equals("§6§l二手上架")
                // ★ 第十二批（2026-10-13）：管理员面板 + 下架理由面板
                && !title.equals("§6§l二手管理")
                && !title.equals("§6§l下架理由")) {
            e.setCancelled(true);
            if (slot == 49) {
                gui.openMain(p);
                return;
            }
            if (slot < 45
                    && slot < e.getInventory()
                    .getSize()
                    && e.getCurrentItem() != null) {
                ItemMeta subLm = e.getCurrentItem()
                        .getItemMeta();
                if (subLm != null
                        && subLm.getLore() != null) {
                    for (String subLn
                            : subLm.getLore()) {
                        if (subLn.contains(
                                "§7指令: §f")) {
                            String cmd = subLn
                                    .replace("§7指令: §f", "")
                                    .trim()
                                    .replaceAll("§[0-9a-fk-or]", ""); // 剥离残留MC颜色代码
                            if (cmd.isEmpty()
                                    || cmd.equals("/")
                                    || cmd.equals("null")) {
                                p.sendMessage("§c指令为空");
                                return;
                            }
                            // ★ 提取权限类型（控制台/玩家/OP）
                            String permType = "玩家";
                            for (String pl : subLm.getLore()) {
                                if (pl.contains("§7权限: §f")) {
                                    permType = pl.replace("§7权限: §f", "").trim();
                                    break;
                                }
                            }
                            p.closeInventory();
                            if (cmd.startsWith("/")) {
                                cmd = cmd.substring(1);
                            }
                            // ★ 子菜单项如果是.txt文件，打开子菜单而非执行命令
                            if (cmd.endsWith(".txt")) {
                                gui.openSubMenu(p, cmd);
                            } else {
                                // ★ 替换玩家名变量（支持中英文括号形式，不限制具体写法）
                                String playerName = p.getName();
                                cmd = cmd.replaceAll("\\{player\\}", playerName)
                                        .replaceAll("%player%", playerName)
                                        .replaceAll("<player>", playerName)
                                        .replaceAll("\\[player\\]", playerName)
                                        .replaceAll("\\(player\\)", playerName)
                                        // ★ 中文占位符（用户实际在菜单中使用的格式）
                                        .replaceAll("\\{玩家名\\}", playerName)
                                        .replaceAll("%玩家名%", playerName)
                                        .replaceAll("<玩家名>", playerName)
                                        .replaceAll("\\[玩家名\\]", playerName)
                                        .replaceAll("\\(玩家名\\)", playerName);
                                // ★ 根据权限类型选择执行身份
                                if ("控制台".equals(permType) || "console".equalsIgnoreCase(permType)) {
                                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);
                                    p.sendMessage("§a[菜单] 已以控制台身份执行: /" + cmd);
                                } else {
                                    Bukkit.dispatchCommand(p, cmd);
                                }
                            }
                            return;
                        }
                    }
                }
            }
            return;
        }

        // ===== 我的钱包（唯一handler） =====
        if (title.equals("§6§l我的钱包")) {
            e.setCancelled(true);
            if (slot == 22) {
                gui.openMain(p);
            } else if (slot == 12) {
                openWalletTransactions(p, 7);
            } else if (slot == 13) {
                openWalletTransactions(p, 14);
            } else if (slot == 14) {
                openWalletTransfers(p);
            }
            return;
        }

        // ===== 流水/转账记录（唯一handler） =====
        if (title.startsWith("§e§l流水记录")
                || title.startsWith("§e§l转账记录")) {
            e.setCancelled(true);
            if (slot == 53) {
                openMyWallet(p);
            }
            return;
        }

        // ===== 余额操作（唯一handler） =====
        if (title.equals("§d§l余额操作")) {
            e.setCancelled(true);
            if (slot == 49) {
                gui.openMain(p);
                return;
            }
            if (slot >= 0
                    && slot < e.getInventory().getSize()) {
                ItemStack item = e.getInventory()
                        .getItem(slot);
                if (item == null
                        || !item.hasItemMeta()
                        || !item.getItemMeta()
                        .hasDisplayName()) {
                    return;
                }
                // 在 slot == 49 的 return 之后、读取 item 之前
             //   ItemStack item = e.getInventory().getItem(slot);
                if (item == null) return;
                Material mat = item.getType();
// 以下是常见的装饰性玻璃板材质，按需扩展
                if (mat.name().contains("STAINED_GLASS")
                        || mat.name().contains("GLASS_PANE")
                        || mat == Material.LIGHT_BLUE_STAINED_GLASS_PANE
                        || mat == Material.GRAY_STAINED_GLASS_PANE
                        // ... 其他装饰物
                        || mat == Material.BLACK_STAINED_GLASS_PANE) {
                    e.setCancelled(true);
                    return; // 装饰物品，不处理
                }

                String targetName = item.getItemMeta()
                        .getDisplayName()
                        .replace("§e", "")
                        .replace("§a", "");
                if (targetName.equals(p.getName())) {
                    p.sendMessage("§c不能操作自己");
                    return;
                }
                if (e.isLeftClick()) {
                    balanceTarget = targetName;
                    balanceGiveMode = true;
                    p.closeInventory();
                    p.sendMessage(
                            "§e请输入金额和理由");
                    p.sendMessage(
                            "§7例: +100 给款 / -100 扣款");
                } else if (e.isRightClick()) {
                    if (this.getCDK() != null) {
                        this.getCDK().requestInput(
                                p, "bond",
                                targetName);
                    }
                    p.closeInventory();
                    p.sendMessage(
                            "§e【债券操作】对 §a"
                                    + targetName
                                    + " §e进行债券操作");
                    p.sendMessage(
                            "§e输入 +金额 给债券,"
                                    + " -金额 扣债券");
                    p.sendMessage(
                            "§7可附加理由: §a+100 "
                                    + "活动奖励 §7不填默认:"
                                    + "管理员手动调整");
                }
            }
            return;
        }




// ===== 菜单管理 =====
        if (title.equals("§c§l菜单管理")) {
            e.setCancelled(true);
            if (slot == 26) {
                gui.openMain(p);
            } else if (slot == 22) {
                gui.openEditor(p, -1);
            } else if (slot >= 0 && slot < 9) {
                List<MenuManager.MenuItem> items =
                        getMenu().getItems();
                if (slot < items.size()) {
                    if (e.isLeftClick()) {
                        gui.openEditor(p, slot);
                    } else if (e.isRightClick()) {
                        MenuManager.MenuItem mi =
                                items.get(slot);
                        if ("OP".equals(mi.permType)) {
                            mi.permType =
                                    "玩家";
                        } else {
                            mi.permType = "OP";
                        }
                        gui.openMenuManager(p);
                        p.sendMessage(
                                "§a" + mi.title
                                        + " §7权限切换为: §e"
                                        + mi.permType);
                    }
                }
            }
            return;
        }

        // ===== 全局 slot 检查（放后面） =====
        if (e.getClickedInventory() == null) return;
        if (e.getClickedInventory()
                != e.getView().getTopInventory())
            return;
        if (slot < 0 || slot >= e.getInventory()
                .getSize()) return;
        if (e.getCurrentItem() == null) return;


        // ==================== 群系传送（新） ====================
        if (title.equals(GUIManager.T_BIOME)) {
            e.setCancelled(true);
            if (slot == 49) {
                gui.openMain(p);
                return;
            }
            if (slot < 12) {
                String[] cats = {
                        "海洋", "平原", "森林", "沙漠",
                        "恶地", "雪原", "沼泽", "河流",
                        "地下", "蘑菇岛", "下界", "末地"
                };
                p.closeInventory();
                gui.teleportToBiome(p, cats[slot]);
            }
            return;
        }

        // ===== 编辑器 =====
        if (title.equals(GUIManager.T_EDITOR)) {
            e.setCancelled(true);
            if (slot >= 27) return;
            List<MenuManager.MenuItem> el =
                    getMenu().getItems();
            int ei = el.size() - 1;
            if (ei < 0) return;
            MenuManager.MenuItem em = el.get(ei);
            switch (slot) {
                case 10:
                    getMenu().editTitle(p, ei);
                    break;
                case 11:
                    getMenu().editCommand(p, ei);
                    break;
                case 20:
                    em.permType =
                            "玩家".equals(em.permType)
                                    ? "OP" : "玩家";
                    gui.openEditor(p, ei);
                    break;
                // 编辑器 case 22（保存）
                case 22:
                    if (getMenu() != null) {
                        MenuManager.MenuItem last =
                                getMenu().getItems().get(ei);
                        if (last.command == null
                                || last.command.trim().isEmpty()
                                || last.command.trim()
                                .equals("/")) {
                            p.sendMessage(
                                    "§c指令不能为空，请先填写指令");
                            gui.openEditor(p, ei);
                            return;
                        }
                        getMenu().saveMenu();
                        p.closeInventory();
                        p.sendMessage("§a已保存！");
                        gui.openMain(p);
                    }
                    break;

                case 24:
                    getMenu().loadMenu();
                    // ★ 如果最后一项是空指令的新项，删掉 ★
                    List<MenuManager.MenuItem> cancelItems =
                            getMenu().getItems();
                    if (!cancelItems.isEmpty()) {
                        MenuManager.MenuItem last =
                                cancelItems
                                        .get(cancelItems.size() - 1);
                        if ((last.command == null
                                || last.command.trim().isEmpty()
                                || last.command.trim().equals("/"))
                                && "新菜单项"
                                .equals(last.title)) {
                            cancelItems.remove(
                                    cancelItems.size() - 1);
                        }
                    }
                    p.closeInventory();
                    p.sendMessage("§c已取消");
                    gui.openMain(p);
                    break;
            }
        }
        // ==================== 主菜单（新布局） ====================
        // ==================== 主菜单（新布局） ====================
        if (title.equals(GUIManager.T_MAIN)) {
            e.setCancelled(true);

            // ★ 统一：所有自定义菜单项通过 lore 识别 ★
            if (e.getCurrentItem() != null) {
                ItemMeta meta = e.getCurrentItem()
                        .getItemMeta();
                if (meta != null && meta.getLore() != null) {
                    for (String ln : meta.getLore()) {
                        if (ln.contains("§7指令: §f")) {
                            String cmd = ln.replace(
                                    "§7指令: §f", "").trim()
                                    .replaceAll("§[0-9a-fk-or]", ""); // 剥离残留MC颜色代码
                            if (cmd.isEmpty()
                                    || cmd.equals("/")
                                    || cmd.equals("null")) {
                                p.sendMessage("§c指令为空");
                                return;
                            }
                            // ★ 提取权限类型（控制台/玩家/OP）
                            String permType = "玩家";
                            for (String pl : meta.getLore()) {
                                if (pl.contains("§7权限: §f")) {
                                    permType = pl.replace("§7权限: §f", "").trim();
                                    break;
                                }
                            }
                            p.closeInventory();
                            if (cmd.startsWith("/")) {
                                cmd = cmd.substring(1);
                            }
                            if (cmd.endsWith(".txt")) {
                                gui.openSubMenu(p, cmd);
                            } else {
                                // ★ 替换玩家名变量（支持中英文括号形式）
                                String playerName = p.getName();
                                cmd = cmd.replaceAll("\\{player\\}", playerName)
                                        .replaceAll("%player%", playerName)
                                        .replaceAll("<player>", playerName)
                                        .replaceAll("\\[player\\]", playerName)
                                        .replaceAll("\\(player\\)", playerName)
                                        // ★ 中文占位符
                                        .replaceAll("\\{玩家名\\}", playerName)
                                        .replaceAll("%玩家名%", playerName)
                                        .replaceAll("<玩家名>", playerName)
                                        .replaceAll("\\[玩家名\\]", playerName)
                                        .replaceAll("\\(玩家名\\)", playerName);
                                // ★ 根据权限类型选择执行身份
                                if ("控制台".equals(permType) || "console".equalsIgnoreCase(permType)) {
                                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);
                                    p.sendMessage("§a[菜单] 已以控制台身份执行: /" + cmd);
                                } else {
                                    Bukkit.dispatchCommand(p, cmd);
                                }
                            }
                            return;
                        }
                    }
                }
            }

            // 固定按钮
            if (slot == 10) {
                gui.openMyInfo(p);
            } else if (slot == 12) {
                gui.openInvite(p);
            } else if (slot == 14) {
                p.openInventory(points.createShopGUI(p));
            } else if (slot == 16) {
                gui.openBiomeMenu(p);
            } else if (slot == 19) {
                ticket.openMain(p);
            } else if (slot == 20) {
                openMyWallet(p);
            } else if (slot == 21) {
                dailySignWithReward(p);
                gui.openMain(p);
            } else if (slot == 23) {
                gui.openTaskCenter(p);
            } else if (slot == 25) {
                if (p.isOp() || isAdmin(p)) {
                    garbage.openRecycle(p);
                }
            } else if (slot == 29) {
                if (isAdmin(p)) {
                    p.closeInventory();
                    chatInput.getState(p).type =
                            ChatInputManager.InputType.ADMIN_AUTH;
                    p.sendMessage("请输入管理密码:");
                }
            } else if (slot == 31) {
                if (p.isOp()) {
                    gui.openMenuManager(p);
                }
            } else if (slot == 34) {
                if (p.isOp() || isAdmin(p)) {
                    gui.openBalanceOps(p);
                }
            } else if (slot == 39) {
                // ★ 领地系统入口 - 读取用户偏好
                int uiMode = 1;
                try {
                    uiMode = getDb()
                            .getUiMode(p.getName());
                } catch (Exception ignored) {}
                p.closeInventory();
                if (uiMode == 0) {
                    // GUI模式
                    if (areaGUIManager != null) {
                        areaGUIManager.openMainMenu(p);
                    } else {
                        p.sendMessage("§c领地管理器未初始化");
                    }
                } else {
                    // CLI模式
                    Bukkit.dispatchCommand(p, "protect menu");
                }
            } else if (slot == 40) {
                // ★ 信誉积分入口
                p.closeInventory();
                if (creditManager != null) {
                    p.openInventory(creditManager.createMainGUI(p));
                } else {
                    p.sendMessage("§c信誉积分模块未初始化");
                }
            } else if (slot == 41) {
                // ★ 125 续15g 用户协议入口（信誉积分旁边）→ 调起 /rules gui
                p.closeInventory();
                if (rulesCLIManager != null) {
                    rulesCLIManager.openGUI(p);
                } else {
                    p.sendMessage("§c用户协议模块未初始化");
                }
            }


            return;
        }

        // ==================== 新人礼包 ====================
        if (title.equals(GUIManager.T_GIFT_STAGES)) {
            e.setCancelled(true);
            if (slot == 26) {
                gui.openTaskCenter(p);
            } else if (slot >= 10 && slot <= 18) {
                QuestTracker qt = getQuestTracker();
                if (qt != null) {
                    List<QuestTracker.QuestFile> quests =
                            qt.getQuests("新人任务");
                    int idx = slot - 10;
                    if (idx >= 0 && idx < quests.size()) {
                        QuestTracker.QuestFile qf =
                                quests.get(idx);
                        String pn = p.getName();
                        if (qt.hasClaimed(pn, qf)) {
                            p.sendMessage(
                                    "§c该阶段奖励已领取");
                        } else if (!qt.isStageCompleted(
                                pn, qf)) {
                            p.sendMessage("§c条件未满足");
                        } else {
                            qt.claimRewards(p, qf);
                            qt.markClaimed(pn, qf);
                            gui.openGiftStages(p);
                            playSuccessSound(p);
                        }
                    }
                } else {
                    int stage = slot - 9;
                    if (gift.canClaim(p, stage)) {
                        gift.claimReward(p, stage);
                        gui.openGiftStages(p);
                    } else {
                        p.sendMessage(config.msg(
                                "gift_not_ready"));
                    }
                }
            }
            return;
        }

        // ==================== 主线/支线任务 ====================
        if (title.equals("§d§l主线任务")
                || title.equals("§d§l支线任务")) {
            e.setCancelled(true);
            if (slot == e.getInventory().getSize() - 1) {
                gui.openTaskCenter(p);
            } else if (questTracker != null) {
                String cat = title.contains("主线")
                        ? "主线任务" : "支线任务";
                List<QuestTracker.QuestFile> quests =
                        questTracker.getQuests(cat);
                if (slot < quests.size()) {
                    QuestTracker.QuestFile qf =
                            quests.get(slot);
                    if (!questTracker.isStageCompleted(
                            p.getName(), qf)) {
                        p.sendMessage("§c条件未满足");
                    } else if (questTracker.hasClaimed(
                            p.getName(), qf)) {
                        p.sendMessage("§c已领取过");
                    } else {
                        questTracker.claimRewards(p, qf);
                        questTracker.markClaimed(
                                p.getName(), qf);
                        gui.openTaskList(p, cat);
                        playSuccessSound(p);
                    }
                }
            }
            return;
        }

        // ==================== 我的信息 ====================
        if (title.equals(GUIManager.T_MY_INFO)) {
            e.setCancelled(true);
            // ★ 图标槽(slot 31)和清除槽(slot 32)调用自定义图标处理
            if ((slot == 31 || slot == 32)
                    && gui.handleMyInfoIconClick(p, e)) {
                return;
            }
            if (slot == 26) gui.openMain(p);

            else if (slot == 10) {
                if (checkIn.isCheckedInToday(
                        p.getName()))
                    p.sendMessage(
                            config.msg("checkin_already"));
                else {
                    p.sendMessage(checkIn.checkIn(p));
                    invite.onInviteeCheckIn(
                            p.getName());
                    playSuccessSound(p);
                    gui.openMyInfo(p);
                }
            } else if (slot == 11) {
                chatInput.getState(p).type =
                        ChatInputManager.InputType
                                .CHANGE_PWD_STEP1;
                p.closeInventory();
                p.sendMessage("§e请输入当前密码:");
            } else if (slot == 12) {
                chatInput.getState(p).type =
                        ChatInputManager.InputType
                                .BACK_CHECKIN;
                p.closeInventory();
                p.sendMessage("§e请输入补签日期:");
            } else if (slot == 13) {
                String code = (String) db.getField(
                        p.getName(), "invite_code");
                if (code == null || code.isEmpty())
                    code = invite.generateCode(p);
                p.sendMessage("§e邀请码: " + code);
            } else if (slot == 14) {
                chatInput.getState(p).type =
                        ChatInputManager.InputType
                                .SET_EMAIL;
                p.closeInventory();
                p.sendMessage("§e请输入邮箱:");
            } else if (slot == 15) {
                p.openInventory(
                        points.createShopGUI(p));
            }
            return;
        }


        // ==================== 管理面板 ====================
        if (title.equals(GUIManager.T_ADMIN)) {
            e.setCancelled(true);
            if (slot == 22) gui.openMain(p);
            else if (slot == 10) {
                chatInput.getState(p).type =
                        ChatInputManager.InputType
                                .SMTP_CONFIG;
                p.closeInventory();
                p.sendMessage("§e当前SMTP: "
                        + config.getSmtp("smtp地址"));
                p.sendMessage(
                        "§e输入新地址(0跳过):");
            } else if (slot == 11)
                gui.openUserManagement(p);
            else if (slot == 12) gui.openMyInfo(p);
            else if (slot == 14)
                p.openInventory(
                        points.createShopGUI(p));
            else if (slot == 16) {
                if (e.getClick().isLeftClick()) {
                    config.afkEnabled =
                            !config.afkEnabled;
                    p.sendMessage(config.msg(
                            config.afkEnabled
                                    ? "afk_set_enabled"
                                    : "afk_set_disabled"));
                    config.saveSettings();
                    gui.openAdmin(p);
                } else if (e.getClick()
                        .isRightClick()) {
                    p.closeInventory();
                    chatInput.getState(p).type =
                            ChatInputManager.InputType
                                    .ADMIN_SET_AFK_TIME;
                    p.sendMessage(
                            "§e输入挂机时长(分钟):");
                }
            }
            return;
        }

        // ==================== 任务中心 ====================
        if (title.equals(GUIManager.T_TASK_CENTER)) {
            e.setCancelled(true);
            if (slot == 22) gui.openMain(p);
            else if (slot == 10)
                gui.openGiftStages(p);
            else if (slot == 12) {
                if (questTracker != null) {
                    Location loc = p.getLocation();
                    String result =
                            questTracker
                                    .checkInAtPosition(
                                            p.getName(),
                                            p.getWorld()
                                                    .getName(),
                                            loc.getX(),
                                            loc.getY(),
                                            loc.getZ());
                    p.sendMessage(result);
                    playSuccessSound(p);
                }
            } else if (slot == 14)
                gui.openTaskList(p, "主线任务");
            else if (slot == 16)
                gui.openTaskList(p, "支线任务");
            else if (slot == 18)
                ticket.openMain(p);
            else if (slot == 20) {
                dailySignWithReward(p);
                gui.openMain(p);
            }
            return;
        }

        // ==================== 邀请 ====================
        if (title.equals(GUIManager.T_INVITE)) {
            e.setCancelled(true);
            if (slot == 26) gui.openMain(p);
            else if (slot == 10) {
                String code =
                        invite.generateCode(p);
                p.sendMessage("§e邀请码: " + code);
                gui.openInvite(p);
            } else if (slot == 12) {
                // ★ 第十批：「本月邀请」→ 头颅明细 GUI
                gui.openMonthlyInvite(p);
            } else if (slot == 16) {
                // ★ 第九批：已绑定邀请人则拦截，不再进入输入
                Object boundInvite = db.getField(
                        p.getName(), "invited_by");
                if (boundInvite != null && !boundInvite
                        .toString().isEmpty()) {
                    p.sendMessage("§c你已绑定邀请人（"
                            + boundInvite
                            + "），邀请码仅能使用一次");
                } else {
                    chatInput.getState(p).type =
                            ChatInputManager.InputType
                                    .INVITE_INPUT_CODE;
                    p.closeInventory();
                    p.sendMessage("§e请输入邀请码:");
                }
            }
            return;
        }

        // ==================== 本月邀请明细（第十批） ====================
        if (title.equals(GUIManager.T_MONTHLY_INVITE)) {
            e.setCancelled(true);
            if (slot == 49) gui.openInvite(p);
            return;
        }

        // ==================== 用户管理 ====================
        if (title.equals(GUIManager.T_USER_MGMT)) {
            e.setCancelled(true);
            if (slot == 53) gui.openAdmin(p);
            else if (slot >= 0 && slot < 45) {
                ItemStack item =
                        e.getInventory().getItem(slot);
                if (item != null && item.hasItemMeta()
                        && item.getItemMeta()
                        .hasDisplayName())
                    gui.openUserDetail(p,
                            item.getItemMeta()
                                    .getDisplayName()
                                    .replace("§e", "")
                                    .replace("§a", ""));
            }
            return;
        }

        // ==================== 用户详情 ====================
        if (title.startsWith("§e§l管理: ")) {
            e.setCancelled(true);
            String tgt = title.substring(
                    "§e§l管理: ".length());
            if (slot == 22) gui.openUserManagement(p);
            else if (slot == 10) {
                chatInput.getState(p).type =
                        ChatInputManager.InputType
                                .ADMIN_SET_POINTS;
                chatInput.getState(p)
                        .targetPlayer = tgt;
                p.closeInventory();
                p.sendMessage(
                        "§e输入" + tgt + "的新积分:");
            } else if (slot == 12) {
                chatInput.getState(p).type =
                        ChatInputManager.InputType
                                .ADMIN_SET_PWD;
                chatInput.getState(p)
                        .targetPlayer = tgt;
                p.closeInventory();
                p.sendMessage(
                        "§e输入" + tgt + "的临时密码:");
            } else if (slot == 14) {
                Player tp = Bukkit.getPlayer(tgt);
                if (tp != null && tp.isOnline()) {
                    forceGiveMenuSnowball(tp);
                    p.sendMessage(
                            "§a已发放雪球菜单给 "
                                    + tgt);
                } else {
                    p.sendMessage("§c玩家不在线");
                }
            } else if (slot == 16) {
                chatInput.getState(p).type =
                        ChatInputManager.InputType
                                .ADMIN_DELETE_CONFIRM;
                chatInput.getState(p)
                        .targetPlayer = tgt;
                p.closeInventory();
                p.sendMessage(config.msg(
                        "admin_delete_confirm"));
            }
            return;
        }

        // ==================== 积分商城 ====================
        if (title.startsWith("§d§l积分商城")) {
            e.setCancelled(true);
            if (slot == 49) gui.openMain(p);
            else if (slot == 50 && isAdmin(p))
                gui.openShopAdmin(p);
            else points.handleClick(p, slot);
            return;
        }

        // ==================== 商城管理 ====================
        if (title.equals("§c§l商城管理")) {
            e.setCancelled(true);
            if (slot == 49)
                p.openInventory(
                        points.createShopGUI(p));
            return;
        }

        // ==================== CY背包商城 ====================
        if (title.startsWith("§d§lCY背包商城")) {
            e.setCancelled(true);
            int size = e.getInventory().getSize();
            if (slot == size - 1)
                p.openInventory(
                        points.createShopGUI(p));
            else points.handleCYClick(p, slot);
            return;
        }

        // ==================== 任务面板 ====================
        if (title.equals("§6§l任务面板")) {
            e.setCancelled(true);
            if (slot == 22) gui.openMain(p);
            else if (slot == 11) {
                Location loc = p.getLocation();
                String result =
                        questTracker.checkInAtPosition(
                                p.getName(),
                                p.getWorld().getName(),
                                loc.getX(), loc.getY(),
                                loc.getZ());
                p.sendMessage(result);
                playSuccessSound(p);
                openTaskPanel(p);
            } else if (slot == 15) {
                gui.openGiftStages(p);
            }
            return;
        }

        // ==================== 账号请求面板 ====================
        if (title.equals("§e§l账号请求")) {
            e.setCancelled(true);
            if (slot == 22) gui.openMain(p);
            else if (slot == 10) {
                p.closeInventory();
                p.sendMessage("§c§l[确认] §f请输入:");
                p.sendMessage("§e/sdf1_login del "
                        + p.getName());
            } else if (slot == 13) {
                ticket.openCreate(p);
            } else if (slot == 16) {
                p.closeInventory();
                loginMgr.handleReset(p);
            }
        }
        
    }

            /*
     * 签到 + 盲盒经济奖励
     */
    public void dailySignWithReward(Player p) {
        String name = p.getName();

        if (checkIn.isCheckedInToday(name)) {
            p.sendMessage(
                    config.msg("checkin_already"));
            return;
        }

        // ===== 1. 执行签到（内部已加积分） =====
        p.sendMessage(checkIn.checkIn(p));
        invite.onInviteeCheckIn(name);

        // ===== 2. 获取连续天数 =====
        int streak = checkIn.getStreak(name);
        double multiplier = 1.0;
        if (streak >= 21) {
            multiplier = 1.3;
        } else if (streak >= 14) {
            multiplier = 1.2;
        } else if (streak >= 7) {
            multiplier = 1.1;
        }

        // ===== 3. 经济奖励已移除 =====
        // 签到不再通过Vault经济发放奖励，所有经济奖励已通过债券系统或积分系统替代

        // 无经济奖励
        playSuccessSound(p);
    }

    public BondManager getBondManager() {
        return bondManager;
    }


    @EventHandler
    public void onVillagerTrade(
            org.bukkit.event.inventory.TradeSelectEvent e) {
        // TradeSelectEvent 在玩家点击交易时触发
        if (!(e.getWhoClicked() instanceof Player)) return;
        Player p = (Player) e.getWhoClicked();
        if (isFrozen(p) || questTracker == null) return;
        questTracker.onVillagerTrade(p.getName());
    }

    @EventHandler
    public void onInvDrag(InventoryDragEvent e) {
        if (!(e.getWhoClicked() instanceof Player))
            return;
        Player p = (Player) e.getWhoClicked();
        if (isFrozen(p)) {
            e.setCancelled(true);
            return;
        }
        String t = e.getView().getTitle();
// 禁止T_MY_INFO拖拽，只允许点击操作
        // 我的信息：允许拖入图标槽(31)
        if (GUIManager.T_MY_INFO.equals(
                e.getView().getTitle())) {
            boolean toIconSlot = false;
            for (int raw : e.getRawSlots()) {
                if (raw == 31) {
                    toIconSlot = true;
                    break;
                }
            }
            if (toIconSlot) {
                ItemStack dragged =
                        e.getOldCursor().clone();
                // ★ 拦截宝箱自定义物品（事不过三原则）
                if (gui.handleTreasureItemBlock(p, dragged)) {
                    e.setCancelled(true);
                    return;
                }
                String b64 = gui.serializeItem(dragged);
                if (b64 != null) {
                    db.saveMenuIcon(p.getName(), b64,
                            dragged.getType().name());
                }
                p.sendMessage("§a已保存菜单图标: "
                        + dragged.getType().name());
                // 刷新GUI显示
                Bukkit.getScheduler()
                        .runTaskLater(this, () ->
                                gui.openMyInfo(p), 2L);
            }
            e.setCancelled(true);
            return;
        }


        // 回收站拖拽
        if (t.equals("§6§l垃圾回收站")) {
            boolean toGUI = false;
            for (int rawSlot : e.getRawSlots()) {
                if (rawSlot < 54) {
                    toGUI = true;
                    break;
                }
            }
            if (toGUI) {
                ItemStack cur = e.getCursor();
                if (cur != null
                        && cur.getType() != Material.AIR
                        && !isMenuSnowball(cur)) {
                    // ★ 宝箱物品防护（事不过三，按物品单独计数）
                    if (isTreasureItem(cur)) {
                        UUID uid = p.getUniqueId();
                        // 按物品类型单独计数（玩家UUID+物品类型）
                        String itemKey = uid + ":" + cur.getType().name();
                        int count = treasureDiscardCount
                                .getOrDefault(itemKey, 0) + 1;
                        treasureDiscardCount.put(itemKey, count);
                        e.setCancelled(true);
                        if (count < 3) {
                            // 前两次：警告 + 踢回背包
                            p.sendMessage("§c§l[防护] §f该物品是宝箱自定义物品，"
                                    + "禁止投入垃圾站！"
                                    + "§7（第" + count + "/3次警告）");
                            p.getInventory().addItem(cur.clone());
                        } else {
                            // 第三次：直接没收
                            p.sendMessage("§c§l[防护] §f您多次尝试投入宝箱物品，"
                                    + "物品已被没收！");
                            treasureDiscardCount.remove(itemKey);
                            // 清空该玩家的寻宝领取记录
                            if (treasureBridge != null && treasureBridge.isHooked()) {
                                int cleared = treasureBridge.clearPlayerAllClaims(p.getName());
                                if (cleared > 0) {
                                    p.sendMessage("§7已清空" + cleared + "条寻宝领取记录");
                                }
                            }
                        }
                        p.getOpenInventory().setCursor(null);
                        return;
                    }
                    
                    e.setCancelled(true);
                    p.getOpenInventory().setCursor(null);
                    garbage.saveItem(cur.clone());
                    Bukkit.getScheduler()
                            .runTaskLater(this, () -> {
                                garbage.openRecyclePage(
                                        p,
                                        garbage
                                                .getRecyclePage(
                                                        p
                                                                .getName()));
                            }, 2L);
                    return;
                }
            }
            return;
        }



        //服务商工单系统
        if (t.equals(TicketManager.T_TICKET_MAIN)
                || t.equals(
                TicketManager.T_TICKET_CREATE)
                || t.equals(
                TicketManager.T_TICKET_MY)
                || t.equals(
                TicketManager.T_TICKET_ADMIN)
                || t.equals(
                TicketManager.T_TICKET_DETAIL)
                || t.equals("§d§l服务商面板")
                || t.equals("§6§l抢单大厅")
                || t.equals(
                "§b§l我处理中的工单")
                || t.equals("§6§l我的历史工单")
                || t.equals("§c§l商城管理")) {
            e.setCancelled(true);
        }
    }
    /** 验证玩家是否在主库中真实存在 */
    public boolean isRealPlayer(String name) {
        if (name == null || name.isEmpty()) return false;
        try {
            Map<String, Object> user =
                    getDb().getUser(name);
            return user != null && !user.isEmpty()
                    && user.containsKey("player_name");
        } catch (Exception e) {
            return false;
        }
    }

    // ===== 铁砧改名颜色代码支持（&→§）=====
    @EventHandler
    public void onAnvilRename(org.bukkit.event.inventory.PrepareAnvilEvent e) {
        if (e.getResult() == null) return;
        ItemStack result = e.getResult();
        if (result == null || !result.hasItemMeta()) return;
        ItemMeta meta = result.getItemMeta();
        if (meta == null || !meta.hasDisplayName()) return;

        String name = meta.getDisplayName();
        // 检查是否包含 & 颜色码
        if (!name.contains("&")) return;

        // 转换 &颜色码 → §颜色码
        String converted = convertColorCodes(name);
        if (!converted.equals(name)) {
            meta.setDisplayName(converted);
            result.setItemMeta(meta);
            e.setResult(result);
        }
    }

    /**
     * 将 & 颜色码转为 § 颜色码
     * 支持 &0-9, &a-f, &k-l, &n, &o, &r
     */
    private String convertColorCodes(String text) {
        if (text == null) return text;
        String result = text;
        // 数字
        for (int i = 0; i <= 9; i++) {
            result = result.replace("&" + i, "§" + i);
        }
        // 字母
        for (char c : "abcdefklnor".toCharArray()) {
            result = result.replace("&" + c, "§" + c);
        }
        // 大写
        for (char c : "ABCDEFKLNOR".toCharArray()) {
            result = result.replace("&" + c, "§" + Character.toLowerCase(c));
        }
        return result;
    }

    // ===== PVP 单指令直开旗标（2026-12-04，pvp.md「支持一条指令配置」） =====

    /** 单指令直开旗标解析：--key=value / -key=value / key=value（Linux CLI 风格）
     *  键：seed/tool/iteam/block(容错bloack)/card/air/kill/start；值同 CLI 菜单口径 */
    private void applyPvpFlag(PVPCustomModeManager.CustomConfig cfg, String flag) {
        int eq = flag.indexOf('=');
        if (eq < 0) return; // 无值旗标（如 --start）忽略：单指令模式本来就是直开
        // ★ 12-04 三轮修复：正确处理无杠前缀的 key=value（如 start=true）
        int skip = flag.startsWith("--") ? 2 : (flag.startsWith("-") ? 1 : 0);
        String key = flag.substring(skip, eq).trim().toLowerCase();
        String val = flag.substring(eq + 1).trim();
        switch (key) {
            case "seed":
                try { cfg.seed = Long.parseLong(val); } catch (NumberFormatException ignored) {}
                break;
            case "tool": case "装备": cfg.forceEquip = parseFlagBool(val); break;
            // ★ 2026-12-04 键名修正：item=物品（道具）；iteam 是笔误别名兼容
            case "item": case "iteam": case "道具": cfg.itemsOn = parseFlagBool(val); break;
            case "block": case "bloack": case "方块": cfg.blockBreakPlace = parseFlagBool(val); break;
            case "air": case "徒手": cfg.bareHands = parseFlagBool(val); break;
            case "kill": case "击杀换装":
                // ★ 2026-12-04：false/0/关/否 = 关闭击杀换装（killsToSwap=0，下游 >0 才换装）；
                //   数字 = 换装阈值（夹 2~64）
                String kv = val.toLowerCase();
                if (kv.equals("false") || kv.equals("0") || kv.equals("关") || kv.equals("否")
                        || kv.equals("off") || kv.equals("no")) {
                    cfg.killsToSwap = 0;
                } else {
                    try { cfg.killsToSwap = Math.max(2, Integer.parseInt(val)); } catch (NumberFormatException ignored) {}
                }
                break;
            case "card": case "盾牌":
                // ★ 2026-12-04：三态显式——true/开/on=强制使用，false/关/off=强制不使用，free/自由=自由
                String cv = val.toLowerCase();
                if (cv.equals("true") || cv.equals("1") || cv.equals("on") || cv.equals("开")) {
                    cfg.shieldMode = PVPCustomModeManager.ShieldMode.ON;
                } else if (cv.equals("free") || cv.equals("自由")) {
                    cfg.shieldMode = PVPCustomModeManager.ShieldMode.FREE;
                } else {
                    cfg.shieldMode = PVPCustomModeManager.ShieldMode.OFF;
                }
                break;
            case "start": case "直接开始": break; // --start=true 免确认直开（入口已识别）
            case "look": case "lk": case "观赏": cfg.look = parseFlagBool(val); break;
            case "spell": case "enchant": case "附魔":
                // ★ 2026-12-14 附魔三态：true/开/on/统一=ON，false/关/off=OFF，free/自由/空=FREE
                String sv = val == null ? "" : val.toLowerCase().trim();
                if (sv.equals("true") || sv.equals("1") || sv.equals("on") || sv.equals("开") || sv.equals("是") || sv.equals("统一")) {
                    cfg.spellMode = PVPCustomModeManager.SpellMode.ON;
                } else if (sv.equals("false") || sv.equals("0") || sv.equals("off") || sv.equals("关") || sv.equals("否") || sv.equals("不")) {
                    cfg.spellMode = PVPCustomModeManager.SpellMode.OFF;
                } else {
                    cfg.spellMode = PVPCustomModeManager.SpellMode.FREE;
                }
                break;
            case "type": case "房间类型":
                cfg.roomType = val.equalsIgnoreCase("private") || val.equalsIgnoreCase("priv")
                        || val.equalsIgnoreCase("pre") || val.equalsIgnoreCase("私人")
                        ? PVPCustomModeManager.RoomType.PRIVATE
                        : PVPCustomModeManager.RoomType.PUBLIC; // 不加/公开 = 公开房
                break;
            default: break;
        }
    }

    /** 旗标布尔解析（与 CLI 菜单 parseBool 同口径） */
    private boolean parseFlagBool(String val) {
        if (val == null) return false;
        String t = val.toLowerCase();
        return t.equals("是") || t.equals("y") || t.equals("yes") || t.equals("开")
                || t.equals("on") || t.equals("1") || t.equals("true");
    }

    /** 2026-12-04：剥掉子命令头的 --/-（/pvp join --custom → custom） */
    private static String dashStrip(String s) {
        if (s == null) return "";
        while (s.startsWith("--")) s = s.substring(2);
        while (s.startsWith("-")) s = s.substring(1);
        return s;
    }

    /** 2026-12-04：双杠感知补全——用户输 -- 给 -- 前缀建议，输 - 给单杠建议，否则原样 */
    private List<String> pvpTabDashed(List<String> plain, String typed) {
        if (typed != null && typed.startsWith("--")) {
            List<String> r = new ArrayList<>();
            String p = typed.substring(2).toLowerCase();
            for (String s : plain) {
                if (s.toLowerCase().startsWith(p)) r.add("--" + s);
            }
            return r;
        }
        if (typed != null && typed.startsWith("-")) {
            List<String> r = new ArrayList<>();
            String p = typed.substring(1).toLowerCase();
            for (String s : plain) {
                if (s.toLowerCase().startsWith(p)) r.add("-" + s);
            }
            return r;
        }
        return filterTab(plain, typed);
    }

    /** ★ 2026-12-10 动态扫描 pvp 目录，返回合法QuickStart模板名（校验含QuickStart配置键） */
    private List<String> scanQuickStartTemplates() {
        List<String> names = new ArrayList<>();
        File pvpDir = new File(getDataFolder(), "pvp");
        if (!pvpDir.exists()) return names;
        File[] files = pvpDir.listFiles((dir, name) -> {
            if (name.endsWith(".md") || name.endsWith(".json")) {
                File f = new File(dir, name);
                return f.length() > 0; // 非空
            }
            return false;
        });
        if (files != null) {
            for (File f : files) {
                // ★ 校验：文件必须是合法QuickStart模板（含QuickStart配置键），排除tool.json等非模板
                if (customModeManager.isValidQuickStartTemplate(f)) {
                    String base = f.getName();
                    int dot = base.lastIndexOf('.');
                    if (dot > 0) names.add(base.substring(0, dot));
                }
            }
        }
        Collections.sort(names);
        return names;
    }

    // ===== Commands =====
    @Override
    public boolean onCommand(CommandSender sender,
                             Command cmd, String label,
                             String[] args) {

        String cmdName = cmd.getName().toLowerCase();

        // ===== 原生 bash 指令（无 /shell 前缀，白名单玩家/控制台）=====
        // ★ /sdf1_login <bashcmd> 带前缀形式：cmdName=sdf1_login 时检查 args[0]
        if (cmdName.equals("sdf1_login") && args.length > 0
                && LinuxShell.SHELL_COMMANDS.contains(args[0].toLowerCase())) {
            cmdName = args[0].toLowerCase();
            args = Arrays.copyOfRange(args, 1, args.length);
        }
        // ★ /sdf1_login:<bashcmd> 冒号形式（玩家常打冒号）：剥离前缀
        if (cmdName.startsWith("sdf1_login:")
                && LinuxShell.SHELL_COMMANDS.contains(
                        cmdName.substring("sdf1_login:".length()))) {
            cmdName = cmdName.substring("sdf1_login:".length());
        }
        if (LinuxShell.SHELL_COMMANDS.contains(cmdName)) {
            if (linuxShell == null) {
                sender.sendMessage("§c指令未加载");
                return true;
            }
            return linuxShell.handleNative(sender, cmdName, args);
        }

        // ===== /opwl：OP白名单（仅控制台）=====
        // ★ 2026-10-08 最小化信息透露：opwl 已从 plugin.yml 摘除，正常走不到这里；
        //   此处只做兜底，玩家侧一律静默 —— 绝不再回「OP白名单仅控制台可用」，
        //   那等于告诉玩家「有这个指令、只是你没权限」，反而会勾起攻打控制台的念头。
        if (cmdName.equals("opwl")) {
            if (!(sender instanceof Player) && opWhiteListMgr != null) {
                opWhiteListMgr.onCommand(sender, args);
            }
            return true;
        }

        // ===== /conmsg <名字>：控制台发言署名（仅控制台）=====
        // ★ 2026-10-08 最小化信息透露：conmsg 已从 plugin.yml 摘除，正常走不到这里；
        //   此处只做兜底（万一有人把注册加回来），玩家侧一律静默，不给任何提示。
        if (cmdName.equals("conmsg")) {
            if (sender instanceof Player) {
                return true;
            }
            return runConmsg(sender, args);
        }

        // ===== /shell：Linux风格shell（ls/rm/cat/sha256等，锁定/plugins内）=====
        if (cmdName.equals("shell")) {
            if (linuxShell == null) {
                sender.sendMessage("§cShell模块未加载");
                return true;
            }
            return linuxShell.handle(sender, args);
        }

        // ===== /2fa 二次验证绑定（TOTP，全部校验在Java本地）=====
        if (cmdName.equals("2fa")) {
            if (twofa == null) {
                sender.sendMessage("§c2FA模块未加载");
                return true;
            }
            if (!(sender instanceof Player)) {
                // ★ 控制台 = 管理员强制解绑专用入口（权限级别=控制台），结果全盘输出
                return twofa.handleConsoleCommand(sender, args);
            }
            return twofa.handleCommand((Player) sender, args);
        }

        // 区域防护（必须在最前面）
        if (cmd.getName().equalsIgnoreCase("protect")
                || cmd.getName().equals("区域保护")) {
            if (areaProtection == null) {
                sender.sendMessage("§c区域防护未初始化");
                return true;
            }
            // 所有子命令（包括空参数）交给 areaProtection
            // areaProtection内部有自己的showHelp()
            try {
                return areaProtection.handleCommand(sender, args);
            } catch (Exception e) {
                sender.sendMessage("§c执行出错: " + e.getMessage());
                e.printStackTrace();
                return true;
            }
        }

        // ★ Issue 10: /传送 命令 → 委托给 areaProtection 的 tp 子命令
        if (cmd.getName().equals("传送")) {
            if (areaProtection == null) {
                sender.sendMessage("§c区域防护未初始化");
                return true;
            }
            if (args.length == 0) {
                sender.sendMessage("§c用法: /传送 <领地名>");
                return true;
            }
            String[] tpArgs = new String[]{"tp", args[0]};
            try {
                return areaProtection.handleCommand(sender, tpArgs);
            } catch (Exception e) {
                sender.sendMessage("§c执行出错: " + e.getMessage());
                e.printStackTrace();
                return true;
            }
        }

        // ★ 领地记录系统：/landrec 命令（回声碎片发放）
        if (cmd.getName().equalsIgnoreCase("landrec")) {
            if (landRecordManager == null) {
                sender.sendMessage("§c领地记录系统未初始化");
                return true;
            }
            try {
                return landRecordManager.handleCommand(sender, args);
            } catch (Exception e) {
                sender.sendMessage("§c执行出错: " + e.getMessage());
                e.printStackTrace();
                return true;
            }
        }

        // ★ 独立 /update 命令 → 集群更新所有插件
        if (cmd.getName().equalsIgnoreCase("update")) {
            if (!isAdmin(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            sender.sendMessage("§e[更新] 正在检查所有插件更新...");
            sender.sendMessage("§a§l欢迎游玩草原探险服务器");
            sender.sendMessage("§a§l服务器ip：mc2.ypshidifu.cn");
            sender.sendMessage("§a§lJava免输端口，基岩版30679");
            checkAllPluginsUpdate(sender);
            return true;
        }

        if (cmd.getName().equalsIgnoreCase("shop")
                || cmd.getName().equals("商店")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可使用");
                return true;
            }
            if (shopManager != null) {
                shopManager.openShopMain((Player) sender);
            } else {
                sender.sendMessage("§c商店系统未加载");
            }
            return true;
        }

        // ===== /shopbuy 二手交易商店（2026-10-11）=====
        if (cmd.getName().equalsIgnoreCase("shopbuy")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可使用");
                return true;
            }
            if (shopManager != null) {
                shopManager.openSecondHandShop((Player) sender, 0);
            } else {
                sender.sendMessage("§c商店系统未加载");
            }
            return true;
        }

        // ===== /tempban 临时封禁（名字或IP，DurationParser 解析时长） =====
        if (cmd.getName().equalsIgnoreCase("tempban")) {
            doTempBan(sender, "tempban", args);
            return true;
        }

        // ===== /tempbanip 临时IP/名字封禁（同 tempban，走 IP/NAME 自动识别） =====
        if (cmd.getName().equalsIgnoreCase("tempbanip")) {
            doTempBan(sender, "tempbanip", args);
            return true;
        }

        // ===== /banip 永久封禁（名字或IP，等效原生 ban ip/名字） =====
        if (cmd.getName().equalsIgnoreCase("banip")) {
            doBanIp(sender, args);
            return true;
        }

        // ===== /whois 玩家信息查询（普通玩家只查自己，OP/Tag管理员/控制台可查他人） =====
        if (cmd.getName().equalsIgnoreCase("whois")) {
            doWhoIs(sender, args);
            return true;
        }

        // ===== /who 在线玩家列表（仅大后台/OP/插件管理员） =====
        if (cmd.getName().equalsIgnoreCase("who")) {
            // ★ 32批：最小化信息披露——/who 是 OP 级指令，非 OP 玩家敲 /who
            //   不再回「§c权限不足」（那等于告知"有这指令、只是你没权限"），
            //   而是走近似指令建议流（"你是不是想输入..."），让玩家无法判断
            //   是服务器没这指令还是参数传错。OP/控制台正常执行。
            if (!(sender instanceof org.bukkit.command.ConsoleCommandSender)
                    && !isPrivileged(sender)) {
                if (sender instanceof Player) {
                    sendSimilarHint((Player) sender, "who");
                }
                return true;
            }
            doWho(sender);
            return true;
        }

        // ===== /banget 点名查询封禁（全量 banlist，含插件安装前的历史封禁） =====
        if (cmd.getName().equalsIgnoreCase("banget")) {
            // ★ 32批：最小化信息披露——非 OP 走近似指令建议（同 /who）
            if (!(sender instanceof org.bukkit.command.ConsoleCommandSender)
                    && !isPrivileged(sender)) {
                if (sender instanceof Player) {
                    sendSimilarHint((Player) sender, "banget");
                }
                return true;
            }
            doBanGet(sender, args);
            return true;
        }

        String sub = (args.length > 0) ? args[0].toLowerCase() : "";

// ===== 在 onCommand 方法体内，最开头加： =====
        if (cmd.getName().equalsIgnoreCase("sdf1_login")
                && args.length > 0
                && args[0].equalsIgnoreCase("shop")) {
            if (shopManager == null) {
                sender.sendMessage("§c商店未加载");
                return true;
            }
            return shopManager.handleCommand(sender, args);
        }
        // ★ 第125批：用户协议 & 公告送达命令
        if (cmd.getName().equalsIgnoreCase("sdf1_login") && customScreenManager != null) {
            if (args.length >= 1 && args[0].equalsIgnoreCase("sign") && args.length >= 2) {
                if (!(sender instanceof Player)) { sender.sendMessage("§c仅限玩家使用"); return true; }
                Player p = (Player) sender;
                String[] signArgs = new String[args.length - 1];
                System.arraycopy(args, 1, signArgs, 0, args.length - 1);
                return customScreenManager.handleSignCommand(p, signArgs);
            }
            if (args.length >= 1 && args[0].equalsIgnoreCase("deny") && args.length >= 2) {
                if (!(sender instanceof Player)) { sender.sendMessage("§c仅限玩家使用"); return true; }
                Player p = (Player) sender;
                String[] denyArgs = new String[args.length - 1];
                System.arraycopy(args, 1, denyArgs, 0, args.length - 1);
                return customScreenManager.handleDenyCommand(p, denyArgs);
            }
            if (args.length >= 2 && args[0].equalsIgnoreCase("confirm") && args[1].equalsIgnoreCase("deny")) {
                if (!(sender instanceof Player)) { sender.sendMessage("§c仅限玩家使用"); return true; }
                Player p = (Player) sender;
                String[] confirmArgs = new String[args.length - 1];
                System.arraycopy(args, 1, confirmArgs, 0, args.length - 1);
                customScreenManager.handleConfirmDeny(p, confirmArgs);
                return true;
            }
            // ★ 125 续15j：/sdf1_login cancel deny 取消拒签（后悔继续签署）
            if (args.length >= 2 && args[0].equalsIgnoreCase("cancel") && args[1].equalsIgnoreCase("deny")) {
                if (!(sender instanceof Player)) { sender.sendMessage("§c仅限玩家使用"); return true; }
                Player p = (Player) sender;
                customScreenManager.handleCancelDeny(p);
                return true;
            }
            if (args.length >= 1 && args[0].equalsIgnoreCase("cancel")) {
                // ★ 控制台不拦截 cancel：落入主 CLI 分支处理删号冷静期取消
                //   （控制台 /sdf1_login del 发起删号后必须能 /sdf1_login cancel 反悔）
                if (sender instanceof Player) {
                    Player p = (Player) sender;
                    customScreenManager.handleCancelDeny(p);
                    return true;
                }
            }
        }
        // ★ 125 续15g：/rules 双通道（CLI + GUI，展示已签协议原文）
        if (cmd.getName().equalsIgnoreCase("rules")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅限玩家使用");
                return true;
            }
            if (rulesCLIManager == null) {
                sender.sendMessage("§c/rules 管理器未初始化，请重启插件。");
                return true;
            }
            return rulesCLIManager.handleCommand((Player) sender, args);
        }
        // ★ menu 子命令 - 重载菜单配置
        if (cmd.getName().equalsIgnoreCase("sdf1_login")
                && args.length >= 2
                && args[0].equalsIgnoreCase("menu")
                && args[1].equalsIgnoreCase("reload")) {
            if (!isAdmin(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            if (menu == null) {
                sender.sendMessage("§c菜单系统未加载");
                return true;
            }
            menu.loadMenu();
            sender.sendMessage("§a菜单已重载，共 "
                    + menu.getItems().size()
                    + " 个菜单项");
            return true;
        }
        // ★ weblogin 子命令 - 生成Web登录Token
        if (sub.equals("weblogin")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可使用");
                return true;
            }
            if (webManager == null) {
                sender.sendMessage("§cWeb通信未初始化");
                return true;
            }
            webManager.handleWebLogin((Player) sender);
            return true;
        }
        // ★ 独立 /web 和 /控制台 命令 - 跟 /sdf1_login weblogin 一样
        if (cmdName.equals("web") || cmdName.equals("控制台")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可使用");
                return true;
            }
            if (webManager == null) {
                sender.sendMessage("§cWeb通信未初始化");
                return true;
            }
            webManager.handleWebLogin((Player) sender);
            return true;
        }
        // set
        if (sub.equals("set")) {
            if (!isAdmin(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            // 打包费配置：/sdf1_login set packmoney <金额>
            if (args.length >= 2 && args[1].equalsIgnoreCase("packmoney")) {
                if (args.length < 3) {
                    sender.sendMessage("§e用法: /sdf1_login set packmoney <金额>");
                    return true;
                }
                try {
                    double amt = Double.parseDouble(args[2]);
                    if (amt < 0 || amt > 9999) {
                        sender.sendMessage("§c打包费需在 0~9999 之间");
                        return true;
                    }
                    getConfigMgr().packingFee = amt;
                    webManager.pushShopConfig("packmoney", String.valueOf(amt));
                    sender.sendMessage("§a打包费已设置为 " + amt + " 债券（已同步至Web配置）");
                } catch (NumberFormatException e) {
                    sender.sendMessage("§c金额必须为数字");
                }
                return true;
            }
            if (args.length < 3) {
                sender.sendMessage("§e用法: /sdf1_login set <玩家> <临时密码>");
                return true;
            }
            String tgt = args[1];
            String tempPwd = args[2];
            if (!db.userExists(tgt)) {
                sender.sendMessage("§c玩家不存在");
                return true;
            }
            String salt = (String) db.getField(tgt, "password_salt");
            if (salt == null || salt.trim().isEmpty()) {
                sender.sendMessage("§c玩家密码盐值缺失，无法设置临时密码");
                return true;
            }
            salt = salt.trim();
            // 清理所有非 Base64 字符（反斜杠、引号等）
            salt = salt.replaceAll("[^A-Za-z0-9+/=]", "");
            if (salt.isEmpty()) {
                sender.sendMessage("§c玩家密码盐值格式非法，无法设置临时密码");
                return true;
            }
            String hash = PasswordUtils.hash(tempPwd, salt);
            // ★ 只设置临时密码，不覆盖主密码
            db.setField(tgt, "temp_password", hash);
            db.setField(tgt, "temp_pw_expire",
                    System.currentTimeMillis() + 300000L);
            db.setField(tgt, "temp_pw_used", 0);
            sender.sendMessage("§a已为 " + tgt + " 设置临时密码: " + tempPwd);

            // ★ 推送密码凭证到 Web 端（含临时密码）
            Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                webManager.pushWebLoginCredentials();
            });

            // ★ 立即发邮件和推送密码到 Web
            String emailAddr = (String) db.getField(tgt, "email");
            if (emailAddr != null && !emailAddr.isEmpty()) {
                // 获取最近登录信息
                Object lastLoginObj = db.getField(tgt, "last_login_time");
                long lastLogin = lastLoginObj != null
                        ? DurationParser.toMs(((Number) lastLoginObj).longValue()) : 0;
                String lastIP = (String) db.getField(tgt, "last_ip");
                if (lastIP == null || lastIP.isEmpty())
                    lastIP = "未知";

                java.text.SimpleDateFormat sdf =
                        new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
                String loginTimeStr = lastLogin > 0
                        ? sdf.format(new java.util.Date(lastLogin))
                        : "未知时间";

                final String to = emailAddr;
                final String fName = tgt;
                final String pwd = tempPwd;
                final String ipInfo = lastIP;
                final String timeInfo = loginTimeStr;
                final Main self = this;

                Bukkit.getScheduler().runTaskAsynchronously(this,
                        () -> {
                            // ★ 发送临时密码邮件
                            boolean sent = email.sendTempPassword(
                                    to, fName, pwd);
                            // ★ 额外发送安全通知邮件
                            if (sent) {
                                String body = "玩家 " + fName
                                        + "：\n\n"
                                        + "管理员已为您的账号设置了临时密码。\n\n"
                                        + "临时密码: " + pwd + "\n"
                                        + "过期时间: 5分钟内\n\n"
                                        + "最近登录记录:\n"
                                        + "  时间: " + timeInfo + "\n"
                                        + "  IP地址: " + ipInfo + "\n\n"
                                        + "如果您本人未操作，请忽略此邮件。\n"
                                        + "如果您怀疑账号被盗，请立即修改密码。";
                                email.sendBody(to,
                                        "【安全通知】账号临时密码已设置", body);
                            }
                            Bukkit.getScheduler().runTask(self, () -> {
                                if (sent) {
                                    sender.sendMessage("§a临时密码已发送至 "
                                            + tgt + " 的邮箱");
                                }
                            });
                        });
            } else {
                sender.sendMessage("§7该玩家未绑定邮箱，跳过邮件通知");
            }

            // ★ 推送新密码到 Web 端
            Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                webManager.pushWebLoginCredentials();
            });

            // ★ 删除重复的推送（已在上面推送过）

            // 踢人
            Player tp = Bukkit.getPlayer(tgt);
            if (tp != null && tp.isOnline())
                tp.kickPlayer("§c管理员已设置了临时密码，请用新密码登录");
            sender.sendMessage("§a已为 " + tgt + " 设置临时密码");
            return true;
        }


        if (label.equalsIgnoreCase("pvp")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            Player p = (Player) sender;
            // ★ 2026-12-04 Linux CLI 风格：子命令可带 --/− 打头（/pvp --version ≡ /pvp version）
            if (args.length > 0) {
                String a0 = args[0];
                while (a0.startsWith("--") || a0.startsWith("-")) {
                    a0 = a0.substring(a0.startsWith("--") ? 2 : 1);
                }
                args[0] = a0;
            }
            // ★ 第125批简写归一（pvp.md 简写表）：le→leave、t→test（其余简写在各分发点 equalsIgnoreCase 覆盖）
            if (args.length > 0) {
                String a0l = args[0].toLowerCase();
                if (a0l.equals("le")) args[0] = "leave";
                else if (a0l.equals("t")) args[0] = "test";
            }

            // PVP练习测试场：/pvp test 打开设置面板（强制选装追踪）
            if (args.length > 0 && args[0].equalsIgnoreCase("test")) {
                pvpTestManager.openGUIWithTracking(p);
                return true;
            }

            // PVP练习测试场：/pvp back 返回出生点(床)，由测试场管理器处理
            if (args.length > 0 && args[0].equalsIgnoreCase("back")) {
                pvpTestManager.handleBack(p);
                return true;
            }

            // ★ PVP自定义模式（pvp.md 第一关）：/pvp join custom|c → CLI 菜单
            // ★ 2026-12-04：args[1] 也剥杠（/pvp join --custom ≡ /pvp join custom）
            String a1raw = (args.length >= 2) ? args[1] : "";
            String a1 = dashStrip(a1raw);
            boolean isJoinCmd = args.length > 0 && (args[0].equalsIgnoreCase("join")
                    || args[0].equalsIgnoreCase("arena") || args[0].equalsIgnoreCase("j"));
            if (isJoinCmd && args.length >= 2
                    && (a1.equalsIgnoreCase("custom") || a1.equalsIgnoreCase("c"))) {
                // ★ 2026-12-04 单指令直开（不经 CLI 菜单）：/pvp join custom --start=true --seed=1 --tool=true ...
                //   12-04 三轮口径（用户明令）：必须显式 --start=true 才免确认直开
                //   （等价写法 start=true / -start=true，剥杠后同形）；裸 --start 不免确认，
                //   落入 CLI 菜单二次确认；--start=false 旗标照常预填。
                //   其余旗标作为菜单初始配置预填（玩家可在菜单里再调整）。
                //   房间类型用 --type= 旗标（public/private 或 公开/私人），不加=公开房；参数不分前后顺序。
                PVPCustomModeManager.CustomConfig quick = null;
                boolean startFlag = false;
                for (int i = 2; i < args.length; i++) {
                    String a = args[i];
                    // ★ 12-04 三轮修复：也接受无杠前缀的 key=value（如 start=true）
                    boolean isFlag = a.startsWith("--") || a.startsWith("-") || a.contains("=");
                    if (isFlag) {
                        if (quick == null) quick = new PVPCustomModeManager.CustomConfig();
                        applyPvpFlag(quick, a);
                        String bare = a.toLowerCase();
                        while (bare.startsWith("-")) bare = bare.substring(1);
                        // ★ 12-04 三轮修复：仅显式 start=true 免确认（裸 --start 落入菜单）
                        if (bare.startsWith("start=")) {
                            String v = bare.substring(6).trim();
                            if ("true".equalsIgnoreCase(v)) startFlag = true;
                        }
                    }
                }
                if (startFlag) {
                    // 徒手与强制装备是一对：air=true 自动补开 forceEquip
                    if (quick != null && quick.bareHands) quick.forceEquip = true;
                    PVPCustomModeManager.CustomConfig cfg = (quick != null) ? quick
                            : new PVPCustomModeManager.CustomConfig();
                    p.sendMessage(Component.text("§a§l单指令直开: " + cfg.describe()));
                    pvPArenaManager.joinArena(p, cfg);
                    return true;
                }
                // 非 --start：旗标值预填进 CLI 菜单（玩家二次确认/微调后点[开始游戏]）
                if (quick != null) {
                    customModeManager.presetConfig(p, quick);
                }
                customModeManager.openCustomMenu(p);
                return true;
            }

            // ★ PVP自定义模式菜单按钮（领地 CLI 风格：[是]/[否]/[+1]/[-1] 点击切换，
            //   底部 [恢复出厂] / [开始游戏]）：/pvp custom set <项> <值>|reset|start
            if (args.length > 0 && args[0].equalsIgnoreCase("custom")) {
                if (args.length >= 2 && args[1].equalsIgnoreCase("reset")) {
                    customModeManager.reset(p);
                    return true;
                }
                if (args.length >= 2 && args[1].equalsIgnoreCase("start")) {
                    customModeManager.start(p);
                    return true;
                }
                if (args.length >= 4 && args[1].equalsIgnoreCase("set")) {
                    if (customModeManager.setOption(p, args[2], args[3])) {
                        return true;
                    }
                    p.sendMessage("§c用法: /pvp custom set <force|items|kills|build|shield|bare|room|seed> <是|否|数字|随机>");
                    return true;
                }
                p.sendMessage("§c用法: /pvp custom set <项> <值> | /pvp custom reset | /pvp custom start");
                return true;
            }

            // ★ 2026-12-09 QuickStart：/pvp quikstart <模板名> → 从 pvp 目录 JSON 模板快速开局
            if (args.length > 0 && args[0].equalsIgnoreCase("quikstart")
                    && args.length >= 2) {
                // ★ 修复：房间进行中时拒绝 QuickStart（避免进现有房间强制改模式引起 bug）
                if (pvPArenaManager.isArenaOccupied()) {
                    p.sendMessage("§c当前房间正在进行中，QuickStart 无法创建新房。请等待结束后再试。");
                    return true;
                }
                String tplName = dashStrip(args[1]);
                PVPCustomModeManager.CustomConfig tplCfg = customModeManager.loadQuickStartTemplate(tplName);
                if (tplCfg == null) {
                    p.sendMessage("§c模板不存在: " + tplName + "（可用模板: default.json, look.json）");
                    return true;
                }
                p.sendMessage(Component.text("§a§lQuickStart: " + tplCfg.describe()));
                pvPArenaManager.joinArena(p, tplCfg);
                return true;
            }

            // ★ PVP私人房间（pvp.md 第一关）：/pvp join private|pre|私密 → 独立地图+邀请制
            if (args.length > 0
                    && (args[0].equalsIgnoreCase("join")
                        || args[0].equalsIgnoreCase("arena"))
                    && args.length >= 2
                    && (args[1].equalsIgnoreCase("private")
                        || args[1].equalsIgnoreCase("pre")
                        || args[1].equalsIgnoreCase("私密"))) {
                pvPArenaManager.joinPrivateArena(p);
                return true;
            }

            // PVP竞技场命令（由pvpManager统一处理）
            if (args.length > 0 && args[0].equalsIgnoreCase("arena")) {
                return pvpManager.onCommand(p, args);
            }

            // ★ 第125批：room 房间模式（pvp.md 2.1）——队长 /pvp join room [model] [type] 开房，
            //   队员 /pvp join room [code] 凭房码加入；简写 j join / d default / c custom 生效。
            if (args.length >= 2 && (args[0].equalsIgnoreCase("join")
                    || args[0].equalsIgnoreCase("j") || args[0].equalsIgnoreCase("arena"))
                    && dashStrip(args[1]).equalsIgnoreCase("room")) {
                if (args.length >= 3 && args[2].matches("\\d{3}")) {
                    pvPArenaManager.joinRoomByCode(p, args[2]);
                } else {
                    String model = args.length >= 3 ? dashStrip(args[2]) : "default";
                    // ★ 第125批订正13：custom 模式解析所有 --key=value 参数，预填配置
                    boolean isCustom = model.equalsIgnoreCase("custom") || model.equalsIgnoreCase("c");
                    if (isCustom) {
                        PVPCustomModeManager.CustomConfig preset = new PVPCustomModeManager.CustomConfig();
                        java.util.Map<String, String> kvMap = new java.util.LinkedHashMap<>();
                        boolean startTrue = false;
                        // ★ 2026-12-12：已知 key 集合（用于 --key-value 无等号格式兜底）
                        java.util.Set<String> knownKeys = new java.util.HashSet<>(java.util.Arrays.asList(
                                "force","tool","items","item","kills","kill","build","block","bloack",
                                "shield","card","bare","air","room","type","seed","look","lk","start",
                                "spell","enchant","附魔"));
                        for (int i = 3; i < args.length; i++) {
                            String raw = args[i];
                            String a = dashStrip(raw);
                            if (a.equalsIgnoreCase("start=true") || a.equalsIgnoreCase("start")) {
                                startTrue = true;
                                continue;
                            }
                            // 解析 --key=value 或 --key-value（无等号兜底）
                            int eq = a.indexOf('=');
                            if (eq > 0) {
                                String key = a.substring(0, eq).trim().toLowerCase();
                                String val = a.substring(eq + 1).trim();
                                kvMap.put(key, val);
                                PVPCustomModeManager.applyConfigKey(preset, key, val);
                            } else {
                                // ★ 无等号：尝试 --key-value 格式（如 --type-private）
                                //   遍历已知 key，取最长匹配前缀，剩余作为 value
                                String matchedKey = null;
                                String matchedVal = null;
                                for (String k : knownKeys) {
                                    if (a.length() > k.length() + 1
                                            && a.startsWith(k) && a.charAt(k.length()) == '-') {
                                        if (matchedKey == null || k.length() > matchedKey.length()) {
                                            matchedKey = k;
                                            matchedVal = a.substring(k.length() + 1);
                                        }
                                    }
                                }
                                if (matchedKey != null) {
                                    kvMap.put(matchedKey, matchedVal);
                                    PVPCustomModeManager.applyConfigKey(preset, matchedKey, matchedVal);
                                }
                            }
                        }
                        if (startTrue) {
                            pvPArenaManager.createRoom(p, preset, kvMap);
                        } else {
                            pvPArenaManager.joinRoomAsCaptainWithConfig(p, preset, kvMap);
                        }
                    } else {
                        pvPArenaManager.joinRoomAsCaptain(p, model, null);
                    }
                }
                return true;
            }

            // ★ 第125批：/pvp room start|s 开局 | remove|rm <玩家|--all|*> [--force|f] [!例外...] | accept|deny
            if (args.length >= 2 && dashStrip(args[0]).equalsIgnoreCase("room")) {
                String roomSub = dashStrip(args[1]).toLowerCase();
                // ★ 第125批订正2：/pvp room <3位房码> = 凭房码加入房间（等价 /pvp join room <房码>）
                if (roomSub.matches("\\d{3}")) {
                    pvPArenaManager.joinRoomByCode(p, args[1]);
                    return true;
                }
                if (roomSub.equals("start") || roomSub.equals("s")) {
                    pvPArenaManager.startRoom(p);
                    return true;
                }
                if (roomSub.equals("accept") || roomSub.equals("apt")) {
                    pvPArenaManager.handleRoomResponse(p, true);
                    return true;
                }
                if (roomSub.equals("deny") || roomSub.equals("dy")) {
                    pvPArenaManager.handleRoomResponse(p, false);
                    return true;
                }
                if (roomSub.equals("give")) {
                    if (args.length >= 3) {
                        pvPArenaManager.giveRoom(p, dashStrip(args[2]));
                    } else {
                        p.sendMessage("§c用法: /pvp room give <玩家名>");
                    }
                    return true;
                }
                if (roomSub.equals("edit")) {
                    // edit 后面无参 → 开 CLI；有参 --key=value → 直接应用
                    List<String> editArgs = new ArrayList<>();
                    for (int i = 2; i < args.length; i++) editArgs.add(dashStrip(args[i]));
                    pvPArenaManager.editRoom(p, editArgs);
                    return true;
                }
                if (roomSub.equals("remove") || roomSub.equals("rm")) {
                    // 目标=首个非旗标参数（--all/* = 全队协商）；--force|f = 强制；!开头 = 例外名单
                    List<String> targets = new ArrayList<>();
                    List<String> exceptions = new ArrayList<>();
                    boolean force = false;
                    for (int i = 2; i < args.length; i++) {
                        String a = dashStrip(args[i]);
                        if (a.equals("--force") || a.equalsIgnoreCase("force")
                                || a.equalsIgnoreCase("f")) {
                            force = true;
                        } else if (a.startsWith("!")) {
                            exceptions.add(a.substring(1));
                        } else {
                            targets.add(a);
                        }
                    }
                    if (targets.isEmpty()) {
                        p.sendMessage("§c用法: /pvp room remove <玩家|--all|*> [--force] [!例外玩家...]");
                        return true;
                    }
                    pvPArenaManager.removeRoomMember(p, targets, force, exceptions);
                    return true;
                }
                p.sendMessage("§c用法: /pvp room start | remove <玩家|--all|*> [--force] [!例外...] "
                        + "| accept|deny | give <玩家> | edit [--key=value...]");
                return true;
            }

            // ★ 第125批订正6：/pvp welcome|we <玩家> → 队长直接邀请玩家入房（玩家 room accept/deny 应答）
            if (args.length >= 2 && (dashStrip(args[0]).equalsIgnoreCase("welcome")
                    || dashStrip(args[0]).equalsIgnoreCase("we"))) {
                pvPArenaManager.welcomeRoomMember(p, dashStrip(args[1]));
                return true;
            }

            // ★ 第125批订正4：/pvp list —— room 语境优先（队长查队员名单/队员查队伍+队长），
            //   非 room 玩家回落 PVPManager 原区域列表
            if (args.length >= 1 && (args[0].equalsIgnoreCase("list")
                    || args[0].equalsIgnoreCase("ls"))) {
                if (pvPArenaManager.isRoomPlayer(p)) {
                    pvPArenaManager.roomList(p);
                    return true;
                }
            }

            // ★ 第125批：/pvp give <玩家> → 转让队长（room 语境）；/pvp --version|v → 查看房间模型配置
            if (args.length >= 2 && dashStrip(args[0]).equalsIgnoreCase("give")) {
                pvPArenaManager.giveRoom(p, dashStrip(args[1]));
                return true;
            }
            if (args.length >= 1 && (args[0].equalsIgnoreCase("version")
                    || args[0].equalsIgnoreCase("v"))) {
                pvPArenaManager.roomVersion(p);
                return true;
            }

            return pvpManager.onCommand(p, args);
        }

        if (cmdName.equals("cypay")) {
            if (args.length > 0) {
                String target = args[0];
                if (!getDb().userExists(target)) {
                    sender.sendMessage("§c玩家 " + target
                            + " 不存在于服务器");
                    return true;
                }
            }
            return cypayCommand.onCommand(
                    sender, cmd, label, args);
        }
        
        // ★ 传送系统命令
        if (cmd.getName().equalsIgnoreCase("tpa")
                || cmd.getName().equalsIgnoreCase("tpaccept")
                || cmd.getName().equalsIgnoreCase("tpdeny")
                || cmd.getName().equalsIgnoreCase("tpauto")
                || cmd.getName().equalsIgnoreCase("tpahere")
                || cmd.getName().equalsIgnoreCase("tpaall")
                || cmd.getName().equalsIgnoreCase("tpacancel")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可使用");
                return true;
            }
            if (teleportMgr == null) {
                sender.sendMessage("§c传送系统未初始化");
                return true;
            }
            try {
                // ★ 重要：handleCommand 返回的是是否成功处理，不是是否允许命令执行
                // 返回 true = 已处理，返回 false = 未处理（不应该发生，因为上面已覆盖了所有 case）
                // ★ 第114批（2026-11-09 用户要求）：tpahere 一律走本插件原生 TeleportManager
                //   流程（handleTPAH：冷却 + 请求登记 + 可点击接受/拒绝通知），PVP 不再另起一套。
                //   仅保留一个副作用：若发起者是私人房房主，邀请发出即取消该房间 5 分钟清场计时。
                if (cmd.getName().equalsIgnoreCase("tpahere") && args.length >= 1) {
                    pvPArenaManager.cancelPrivateRoomCleanupOnInvite((Player) sender);
                }
                return teleportMgr.handleCommand((Player) sender, cmd.getName(), args);
            } catch (Exception e) {
                sender.sendMessage("§c执行出错: " + e.getMessage());
                e.printStackTrace();
                return true;
            }
        }

        // ★ 2026-12-02：/getop —— 查看在线管理员；/getop help [内容] 向在线管理员推送求助（1分钟冷却）
        if (cmd.getName().equalsIgnoreCase("getop")) {
            return handleGetop(sender, args);
        }

        // ★ Home传送点命令
        if (cmd.getName().equalsIgnoreCase("sethome")
                || cmd.getName().equalsIgnoreCase("delhome")
                || cmd.getName().equalsIgnoreCase("home")
                || cmd.getName().equalsIgnoreCase("homes")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可使用");
                return true;
            }
            if (homeMgr == null) {
                sender.sendMessage("§cHome系统未初始化");
                return true;
            }
            try {
                return homeMgr.handleCommand((Player) sender, cmd.getName(), args);
            } catch (Exception e) {
                sender.sendMessage("§c执行出错: " + e.getMessage());
                e.printStackTrace();
                return true;
            }
        }

        // ===== /group buy|renew|info [组名] =====
        if (label.equalsIgnoreCase("group")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可使用");
                return true;
            }
            if (userGroupManager == null) {
                sender.sendMessage("§c用户组系统未初始化");
                return true;
            }
            Player p = (Player) sender;

            // 检查登录状态
            if (!loggedIn.contains(p.getName())) {
                p.sendMessage("§c请先登录");
                return true;
            }

            if (args.length == 0) {
                // /group → 打开用户组GUI
                if (gui != null) {
                    gui.openUserGroup(p);
                } else {
                    // 降级到文本帮助
                    p.sendMessage("§6§l用户组§7 命令列表:");
                    p.sendMessage("§7────────────────────");
                    p.sendMessage("§e/group buy <组名> §7- 付费加入用户组");
                    p.sendMessage("§e/group renew <组名> §7- 续费用户组");
                    p.sendMessage("§e/group info §7- 查看我的用户组");
                    p.sendMessage("§7────────────────────");
                    List<UserGroupManager.UserGroupConfig> allGroups2 = userGroupManager.getAllGroups();
                    boolean hasBuyable = false;
                    for (UserGroupManager.UserGroupConfig cfg : allGroups2) {
                        if (cfg.joinPrice > 0) {
                            if (!hasBuyable) { p.sendMessage("§6可购买的用户组:"); hasBuyable = true; }
                            String displayName = cfg.displayName.isEmpty() ? cfg.name : cfg.displayName;
                            p.sendMessage("§e  • " + displayName + " §7- " + cfg.joinPrice + " 张债券");
                        }
                    }
                }
                return true;
            }

            if (sub.equals("buy")) {
                // /group buy <组名>
                if (args.length < 2) {
                    p.sendMessage("§c用法: /group buy <组名>");
                    return true;
                }
                String groupName = args[1];
                UserGroupManager.UserGroupConfig cfg = userGroupManager.getGroupConfig(groupName);
                if (cfg == null) {
                    p.sendMessage("§c未找到用户组: " + groupName);
                    return true;
                }

                p.sendMessage("§7正在处理加入请求...");
                String err = userGroupManager.joinGroupByPrice(p.getName(), cfg.name);
                if (err != null) {
                    p.sendMessage("§c" + err);
                } else {
                    String displayName = cfg.displayName.isEmpty() ? cfg.name : cfg.displayName;
                    p.sendMessage("§a§l成功！ §7你已加入用户组 §e" + displayName);
                    p.sendMessage("§7到期时间: §e" + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date(System.currentTimeMillis() + cfg.durationMinutes * 60 * 1000)));
                }
                return true;

            } else if (sub.equals("renew")) {
                // /group renew <组名>
                if (args.length < 2) {
                    p.sendMessage("§c用法: /group renew <组名>");
                    return true;
                }
                String groupName = args[1];
                UserGroupManager.UserGroupConfig cfg = userGroupManager.getGroupConfig(groupName);
                if (cfg == null) {
                    p.sendMessage("§c未找到用户组: " + groupName);
                    return true;
                }

                p.sendMessage("§7正在处理续费请求...");
                String err = userGroupManager.renewGroup(p.getName(), cfg.name);
                if (err != null) {
                    p.sendMessage("§c" + err);
                } else {
                    long newExpiry = userGroupManager.getExpiryTime(p.getName(), cfg.name);
                    String displayName = cfg.displayName.isEmpty() ? cfg.name : cfg.displayName;
                    p.sendMessage("§a§l续费成功！ §7用户组 §e" + displayName + " §7已续期");
                    if (newExpiry > 0) {
                        p.sendMessage("§7新到期时间: §e" + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date(newExpiry)));
                    }
                }
                return true;

            } else if (sub.equals("info")) {
                // /group info
                List<Map<String, Object>> groups = userGroupManager.getPlayerGroups(p.getName());
                long now = System.currentTimeMillis();

                if (groups.isEmpty()) {
                    p.sendMessage("§e你还没有加入任何用户组");
                    p.sendMessage("§7使用 §e/group buy <组名> §7付费加入用户组");
                    return true;
                }

                p.sendMessage("§6§l我的用户组§7 (" + groups.size() + "个)");
                p.sendMessage("§7────────────────────");

                for (Map<String, Object> g : groups) {
                    String groupName = (String) g.get("group_name");
                    long expiry = (long) g.get("expiry_time");
                    boolean expired = (boolean) g.get("expired");

                    UserGroupManager.UserGroupConfig cfg = userGroupManager.getGroupConfig(groupName);
                    String displayName = cfg != null && !cfg.displayName.isEmpty() ? cfg.displayName : groupName;
                    String color = cfg != null ? cfg.displayColor : "§f";

                    if (expired) {
                        p.sendMessage(color + "  • " + displayName + " §c[已过期]");
                    } else if (expiry > 0) {
                        long remaining = expiry - now;
                        String timeLeft;
                        if (remaining > 3600000) {
                            timeLeft = (remaining / 3600000) + "小时";
                        } else if (remaining > 60000) {
                            timeLeft = (remaining / 60000) + "分钟";
                        } else {
                            timeLeft = (remaining / 1000) + "秒";
                        }
                        p.sendMessage(color + "  • " + displayName + " §7[剩余 §e" + timeLeft + " §7]");
                    } else {
                        p.sendMessage(color + "  • " + displayName + " §a[永久]");
                    }
                }

                p.sendMessage("§7────────────────────");
                return true;

            } else {
                p.sendMessage("§c未知子命令: " + sub);
                p.sendMessage("§7用法: /group <buy|renew|info> [组名]");
                return true;
            }
        }

        // ===== /back 快速返回 =====
        if (label.equalsIgnoreCase("back")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c此命令仅限玩家使用");
                return true;
            }
            if (quickBack == null) {
                sender.sendMessage("§c快速返回系统未初始化");
                return true;
            }
            return quickBack.onCommand(sender, cmd, label, args);
        }

        // ===== /printer [玩家名] =====
        if (label.equalsIgnoreCase("printer")) {
            if (bondPrinter == null) {
                sender.sendMessage("§cPrinter未初始化");
                return true;
            }
            if (!sender.isOp()
                    && !isAdmin(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            if (args.length == 0) {
                // 打印全服
                sender.sendMessage(
                        "§e正在导出全服流水...");
                bondPrinter.printAll(sender);
                return true;
            }
            // ===== /printer item [玩家名] → 导出 SN 记录 =====
            if (args.length >= 1
                    && "item".equalsIgnoreCase(args[0])) {
                if (snManager == null) {
                    sender.sendMessage("§cSN系统未初始化");
                    return true;
                }
                String snTarget = args.length >= 2
                        ? args[1] : null;
                sender.sendMessage("§e正在导出SN记录...");
                snManager.printSnRecords(sender, snTarget);
                return true;
            }
            // ===== /printer sweep [玩家名] → 一次性轻点补发 =====
            if (args.length >= 1
                    && "sweep".equalsIgnoreCase(args[0])) {
                if (snManager == null) {
                    sender.sendMessage("§cSN系统未初始化");
                    return true;
                }
                if (args.length >= 2) {
                    Player tp = Bukkit.getPlayer(args[1]);
                    if (tp == null) {
                        sender.sendMessage("§c玩家不在线: " + args[1]);
                        return true;
                    }
                    snSweep(sender, tp);
                    return true;
                }
                sender.sendMessage("§e正在轻点全体在线玩家...");
                int removed = 0, resent = 0;
                for (Player tp : Bukkit.getOnlinePlayers()) {
                    int[] r = snManager.auditAndResend(tp, false);
                    removed += r[0];
                    resent += r[1];
                }
                sender.sendMessage("§a[SN] 轻点完成：清理 §f" + removed
                        + " §a件，补发 §f" + resent + " §a件");
                return true;
            }
            if (args.length == 1) {
                // 打印指定玩家
                String target = args[0];
                sender.sendMessage("§e正在导出 "
                        + target + " 的流水...");
                bondPrinter.printPlayer(
                        target, sender);
                return true;
            }
            sender.sendMessage(
                    "§7用法: /printer [玩家名] | /printer item [玩家名]"
                            + " | /printer sweep [玩家名]");
            return true;
        }
        // ===== /chat 独立命令 =====
        if (cmdName.equals("chat")
                || cmdName.equals("聊天")) {
            if (sender instanceof Player) {
                Player chatP = (Player) sender;
                if (!chatP.getScoreboardTags()
                        .contains(config.adminTag)) {
                    sender.sendMessage("§c权限不足");
                    return true;
                }
            }
            if (args.length < 1) {
                sender.sendMessage(
                        "§e/chat <reload|开|关|add|remove|addplayer|takeplayer|addsw|removesw|unmute|reset>");
                return true;
            }
            String cs = args[0].toLowerCase();
            if (cs.equals("mute")) {
                if (args.length < 3) {
                    sender.sendMessage(
                            "§e/chat mute <玩家名> <时长> [理由]");
                    sender.sendMessage(
                            "§7时长示例: 1秒 / 1s / 1年 / 2026年7月9日 / 253402271999");
                    return true;
                }
                String target = args[1];
                String durStr = args[2];
                StringBuilder reason = new StringBuilder();
                for (int i = 3; i < args.length; i++) {
                    if (reason.length() > 0)
                        reason.append(" ");
                    reason.append(args[i]);
                }
                long expireMs;
                try {
                    expireMs = DurationParser
                            .parseToExpireMs(durStr);
                } catch (IllegalArgumentException ex) {
                    sender.sendMessage("§c时长格式无法解析: "
                            + ex.getMessage());
                    return true;
                }
                long durMs = expireMs
                        - System.currentTimeMillis();
                long MIN = 1000L;
                long MAX = 30L * 24 * 3600 * 1000; // 1个月
                if (durMs < MIN) {
                    sender.sendMessage("§c禁言时长至少 1 秒");
                    return true;
                }
                if (durMs > MAX) {
                    sender.sendMessage("§c禁言时长最长 1 个月");
                    return true;
                }
                String r = reason.length() > 0
                        ? reason.toString()
                        : "您已被管理员禁言，效期至："
                        + DurationParser.formatExpire(expireMs);
                chatFilter.mutePlayer(target, expireMs, r);
                sender.sendMessage("§a已禁言 " + target
                        + " 至 " + DurationParser.formatExpire(expireMs));
                org.bukkit.entity.Player tp =
                        Bukkit.getPlayerExact(target);
                if (tp != null)
                    tp.sendMessage("§c§l" + r);
                return true;
            }
            if (cs.equals("reload")) {
                chatFilter.loadConfig();
                sender.sendMessage("§a聊天配置已重载");
                return true;
            }
            if (cs.equals("开") || cs.equals("on")) {
                chatFilter.setEnabled(true);
                chatFilter.saveConfig();
                sender.sendMessage("§aURL过滤已开启");
                return true;
            }
            if (cs.equals("关") || cs.equals("off")) {
                chatFilter.setEnabled(false);
                chatFilter.saveConfig();
                sender.sendMessage("§cURL过滤已关闭");
                return true;
            }
            if (cs.equals("add")) {
                if (args.length < 2) {
                    sender.sendMessage("§e/chat add <URL>");
                    return true;
                }
                chatFilter.addUrl(args[1]);
                sender.sendMessage("§a已添加白名单: " + args[1]);
                return true;
            }
            if (cs.equals("remove")) {
                if (args.length < 2) {
                    sender.sendMessage("§e/chat remove <URL>");
                    return true;
                }
                if (chatFilter.removeUrl(args[1]))
                    sender.sendMessage("§c已移除: " + args[1]);
                else
                    sender.sendMessage("§c未找到: " + args[1]);
                return true;
            }
            if (cs.equals("addplayer")) {
                if (args.length < 2) {
                    sender.sendMessage("§e/chat addplayer <玩家>");
                    return true;
                }
                chatFilter.addWhitelistPlayer(args[1]);
                sender.sendMessage("§a白名单玩家: " + args[1]);
                return true;
            }
            if (cs.equals("takeplayer")) {
                if (args.length < 2) {
                    sender.sendMessage("§e/chat takeplayer <玩家>");
                    return true;
                }
                if (chatFilter.removeWhitelistPlayer(args[1]))
                    sender.sendMessage("§c已移除白名单: " + args[1]);
                else
                    sender.sendMessage("§c未找到: " + args[1]);
                return true;
            }
            if (cs.equals("addsw")) {
                if (args.length < 2) {
                    sender.sendMessage("§e/chat addsw <敏感词>");
                    return true;
                }
                chatFilter.addSensitiveWord(args[1]);
                sender.sendMessage("§a已添加敏感词: " + args[1]);
                return true;
            }
            if (cs.equals("removesw")) {
                if (args.length < 2) {
                    sender.sendMessage("§e/chat removesw <敏感词>");
                    return true;
                }
                if (chatFilter.removeSensitiveWord(args[1]))
                    sender.sendMessage("§c已移除敏感词: " + args[1]);
                else
                    sender.sendMessage("§c未找到: " + args[1]);
                return true;
            }
            if (cs.equals("unmute")) {
                if (args.length < 2) {
                    sender.sendMessage("§e/chat unmute <玩家>");
                    return true;
                }
                chatFilter.unmutePlayer(args[1]);
                sender.sendMessage("§a已解禁: " + args[1]);
                return true;
            }
            if (cs.equals("reset")) {
                if (args.length < 2) {
                    sender.sendMessage("§e/chat reset <玩家>");
                    return true;
                }
                chatFilter.resetPlayer(args[1]);
                sender.sendMessage("§a已重置: " + args[1]);
                return true;
            }
            sender.sendMessage("§c未知子命令");
            return true;
        }
        if (label.equalsIgnoreCase("sdf1_login")
                && args.length >= 2
                && args[0].equalsIgnoreCase("give")) {
            if (!sender.isOp()) {
                sender.sendMessage("§c仅OP可用");
                return true;
            }
            Player target =
                    Bukkit.getPlayer(args[1]);
            if (target == null || !target.isOnline()) {
                sender.sendMessage(
                        "§c玩家不在线: " + args[1]);
                return true;
            }
            giveMenuSnowball(target);
            sender.sendMessage("§a已发放菜单雪球给 "
                    + target.getName());
            target.sendMessage(
                    "§a管理员已发放菜单雪球给你");
            return true;
        }

        if (cmdName.equals("recycle")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            Player pr = (Player) sender;
            if (!pr.isOp()
                    && !pr.getScoreboardTags()
                    .contains(config.adminTag)) {
                pr.sendMessage("§c权限不足");
                return true;
            }
            garbage.openRecycle(pr);
            return true;
        }

        // ===== /公告板（第35批）：刷新/查看公告计分板 =====
        if (cmdName.equals("公告板")) {
            if (announcementBoard == null) {
                sender.sendMessage("§c公告板模块未初始化");
                return true;
            }
            if (sender instanceof Player) {
                Player ap = (Player) sender;
                if (isAdmin(sender)) {
                    // OP/管理员 → 重载公告文件并刷新全员
                    announcementBoard.reloadAndApply();
                    sender.sendMessage("§a[公告板] §f已重载并刷新，共 §e"
                            + announcementBoard.getNoticeCount()
                            + " §f条公告");
                } else {
                    announcementBoard.applyTo(ap);
                    sender.sendMessage("§a[公告板] §f已刷新，共 §e"
                            + announcementBoard.getNoticeCount()
                            + " §f条公告");
                }
            } else {
                announcementBoard.reload();
                sender.sendMessage("§a[公告板] §f已重载，共 §e"
                        + announcementBoard.getNoticeCount()
                        + " §f条公告");
            }
            return true;
        }

        // ===== /json：JSON消息构造器（tellraw/大标题/小标题/actionbar + 颜色）=====
        // ★ 30批：权限调到 OP 以上（与原版 /title、/tellraw 对齐）。
        //   非 OP 玩家 → 提示「权限不足」，不开面板、不接管 title/tellraw 报错。
        if (cmdName.equals("json")) {
            // ★ 31批：/json 保留在 plugin.yml（对非 OP 玩家隐藏存在性，
            //   最小化信息披露——玩家不知道是"没这个指令"还是"参数传错"）。
            //   非 OP 玩家敲 /json → 直接走相似指令建议（"你是不是想输入"），
            //   与 26批 conmsg/opwl 同款做法：onCommand 不静默吞掉，
            //   而是把球交给 onUnknownCommand → sendSimilarHint 流。
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            Player p = (Player) sender;
            if (!p.isOp()) {
                // 非 OP：不泄露 /json 存在性，直接出相似指令建议
                // （OP 候选里 /json 仍会命中，但非 OP 的 filterByPermission 拿掉 OP 专用候选）
                sendSimilarHint(p, "json");
                return true;
            }
            if (jsonGui != null) {
                jsonGui.open(p);
            }
            return true;
        }

        // ===== /credits：信誉积分管理 =====
        if (cmdName.equals("credits")) {
            if (creditManager == null) {
                sender.sendMessage("§c信誉积分模块未初始化");
                return true;
            }
            return creditManager.handleCommand(sender, args);
        }


        // ★ 第30批：/addblack <玩家> [时长] [理由] —— 拉黑
        if (cmdName.equals("addblack")) {
            if (!isAdmin(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            if (args.length < 1) {
                sender.sendMessage("§c用法: /addblack <玩家名> [时长] [理由]");
                sender.sendMessage("§7时长: 空/0/终身=永久，2026-10-21 18:00=到点，2026-10-21=当天23:59:59");
                sender.sendMessage("§7     相对时长: 30分 / 2小时 / 3天 / 1周（到期自动解除，无需改文件）");
                return true;
            }
            if (blacklist == null) {
                sender.sendMessage("§c黑名单模块未初始化");
                return true;
            }
            String bTime = args.length >= 2 ? args[1] : "";
            String bReason = args.length >= 3 ? String.join(" ",
                    java.util.Arrays.copyOfRange(args, 2, args.length)) : "";
            String err = blacklist.addBlacklist(args[0], bTime, bReason);
            if (err == null) {
                sender.sendMessage("§a§l[黑名单] §f已拉黑 §e" + args[0]);
            } else {
                sender.sendMessage("§c§l[黑名单] §f添加失败: §e" + err);
            }
            return true;
        }

        // ★ 第30批：/removeblack <玩家> —— 解除拉黑
        if (cmdName.equals("removeblack")) {
            if (!isAdmin(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            if (args.length < 1) {
                sender.sendMessage("§c用法: /removeblack <玩家名>");
                return true;
            }
            if (blacklist == null) {
                sender.sendMessage("§c黑名单模块未初始化");
                return true;
            }
            String err = blacklist.removeBlacklist(args[0]);
            if (err == null) {
                sender.sendMessage("§a§l[黑名单] §f已解除 §e" + args[0] + " §f的拉黑");
            } else {
                sender.sendMessage("§c§l[黑名单] §f解除失败: §e" + err);
            }
            return true;
        }

        // ★ 第30批：/垃圾抢救 —— 紧急取消本轮垃圾站清理
        if (cmdName.equals("垃圾抢救")) {
            if (!isAdmin(sender) && !(sender instanceof Player)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            if (garbage == null) {
                sender.sendMessage("§c垃圾站模块未初始化");
                return true;
            }
            garbage.rescueRound(sender instanceof Player ? (Player) sender : null);
            return true;
        }

        // /垃圾清理
        if (cmdName.equals("垃圾清理")) {
            if (!isAdmin(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            int count = garbage.collectItems();
            sender.sendMessage("§a已清理 "
                    + count + " 个掉落物");
            return true;
        }
        // ===== 清空队列 / cleartake — 清空DB队列中未回应的web任务 =====
        if (cmdName.equals("清空队列") || cmdName.equals("cleartake")) {
            if (!isAdmin(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            if (webManager == null) {
                sender.sendMessage("§cWeb通信管理器未初始化");
                return true;
            }
            String clearSummary = webManager.clearQueue();
            sender.sendMessage("§a已清空DB队列: §f" + clearSummary);
            sender.sendMessage("§e已冻结周期喂入，需 /sdf1_login resumequeue 恢复（PHP 恢复后执行）");
            return true;
        }
        // ===== 恢复队列 / resumequeue — 解除清空队列的喂入冻结（125 续15l-19）=====
        if (cmdName.equals("恢复队列") || cmdName.equals("resumequeue")) {
            if (!isAdmin(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            if (webManager == null) {
                sender.sendMessage("§cWeb通信管理器未初始化");
                return true;
            }
            String resumeSummary = webManager.resumeQueue();
            sender.sendMessage("§a" + resumeSummary);
            return true;
        }
        // /menu 开关雪球菜单
        if (cmdName.equals("menu")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage(
                        "§c仅玩家可用");
                return true;
            }
            Player p2 = (Player) sender;
            if (args.length == 0) {
                p2.sendMessage(
                        "§e用法: /menu <开/关>");
                return true;
            }
            String arg = args[0];
            if (arg.equals("开")) {
                db.setField(p2.getName(),
                        "menu_snowball", 1);
                p2.sendMessage(
                        "§a雪球菜单已开启，"
                                + "下次进入将发放");
            } else if (arg.equals("关")) {
                db.setField(p2.getName(),
                        "menu_snowball", 0);
                p2.sendMessage(
                        "§c雪球菜单已关闭，"
                                + "下次进入不再发放");
            } else {
                p2.sendMessage(
                        "§e用法: /menu <开/关>");
            }
            return true;
        }

        if (cmdName.equals("reg")
                || cmdName.equals("注册")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            Player p = (Player) sender;
            chatInput.reset(p);
            // ★ 125 续15c 协议回执锁（/reg 前置）：有用户协议但缺签收回执 = 侥幸绕过自定义屏幕
            //   （典型：拒签 del 删号后同会话直接 /reg，未重进、未过协议弹窗）。拒绝注册并重新弹屏。
            if (customScreenManager != null && customScreenManager.hasUnsignedAgreement(p)) {
                p.sendMessage("§c§l[用户协议] §f您尚未签收用户协议，无法注册。");
                p.sendMessage("§c请先在弹出的协议窗口中选择 §l签收§r 或 §l拒签§r，完成表态后再注册。");
                getLogger().info("[协议回执锁] 玩家 " + p.getName() + " /reg 被拦：缺用户协议签收回执，已拒绝注册并重新弹屏");
                customScreenManager.forceShowAgreement(p);
                return true;
            }
            if (db.userExists(p.getName())) {
                p.sendMessage(
                        "§c您已注册过，请使用 /login");
                return true;
            }
            try {
                loginMgr.handleRegister(p, args);
                // [ADDED] 欢迎仪式
                if (welcome != null
                        && loggedIn.contains(p.getName())) {
                    welcome.onRegister(p);
                }

                // ★ 未绑定邮箱：注册即登录，同样提示
                if (loggedIn.contains(p.getName())) {
                    remindEmailBindIfNeeded(p);
                }

            } catch (Exception e) {
                getLogger().severe(
                        "[Sdf1_login] reg命令异常: "
                                + e.getMessage());
                e.printStackTrace();
                p.sendMessage("§c注册出错，请联系管理员");
            }
            return true;
        }


        if (cmdName.equals("login")
                || cmdName.equals("l")
                || cmdName.equals("登录")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            Player p = (Player) sender;
            chatInput.reset(p);
            if (loggedIn.contains(p.getName())) {
                p.sendMessage("§c您已登录");
                return true;
            }
            try {
                loginMgr.handleLogin(p, args);
                // [FIX] 手动登录后关闭飞行（仅一次）
                if (loggedIn.contains(p.getName())
                        && p.getAllowFlight()) {
                    p.setAllowFlight(false);
                    p.setFlying(false);
                }

                // [ADDED] 欢迎仪式
                if (welcome != null
                        && loggedIn.contains(p.getName())) {
                    welcome.onLogin(p);
                }

                // ★ 未绑定邮箱：登录成功后提示
                if (loggedIn.contains(p.getName())) {
                    remindEmailBindIfNeeded(p);
                    // ★ 第57批续6：/login成功后重新推送weblogin token（onJoin时推送的token login_verified=0，Web端不认）
                    if (webManager != null) {
                        webManager.autoGenerateWebLoginToken(p);
                    }
                }

            } catch (Exception e) {
                getLogger().severe(
                        "[Sdf1_login] login命令异常: "
                                + e.getMessage());
                e.printStackTrace();
                p.sendMessage("§c登录出错，请联系管理员");
            }
            return true;
        }

        // ===== /mslogin（或 /正版）：第三方登录管理器 CLI =====

        // 用法：
        //   /mslogin              → 显示菜单
        //   /mslogin bind <ms|github|gitee>  → 绑定（发起 OAuth，授权后自动写入凭证列）
        //   /mslogin unbind <ms|github|gitee> → 解绑（清空 users 表对应凭证列）
        //   /mslogin status       → 查看当前玩家已绑定的第三方凭证
        if (cmdName.equals("mslogin") || cmdName.equals("正版")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            Player p = (Player) sender;
            String msPname = p.getName();
            // ★ 连字符单 token（如 bind-github）必须在「带不带参数」判断之前归一化：
            //   手敲 /mslogin bind-github → args=["bind-github"]（单 token，length=1）。
            //   旧版条件 args.length>=2 漏掉了单 token，bind 永远落到菜单分支不触发。
            //   拆成 [mslogin, bind, github] 后 length=3，下方 bind/unbind/status 才接得住。
            // ★ 单 token 子命令归一化(status / 连字符 token 如 bind-github)：
            //   /mslogin status        → args=["status"]      → 拆成 [mslogin,status]
            //   /mslogin bind-github   → args=["bind-github"] → 拆成 [mslogin,bind,github]
            //   旧版只归一化连字符 token，漏掉 status 这种纯单词 token → args.length=1<2 误入菜单分支。
            if (args.length == 1) {
                String _first = args[0].toLowerCase();
                if (_first.contains("-")) {
                    String _act = _first.substring(0, _first.indexOf('-'));
                    String _tgt = _first.substring(_first.indexOf('-') + 1);
                    args = new String[] { "mslogin", _act, _tgt };
                } else {
                    // 纯单词 token(status 等)→ 补成 [mslogin, token]，下方 status 分支才接得住
                    args = new String[] { "mslogin", _first };
                }
            }
            // 不带参数 → 菜单(此时 args.length<2 说明是裸 /mslogin)
            if (args.length < 2) {
                // ★ 11-30 逻辑改造：已登录→管理面板(绑定/解绑/查看)；未登录→登录面板(GitHub/Gitee/微软，已绑定才可点)
                if (loggedIn.contains(msPname)) {
                    p.sendMessage(net.kyori.adventure.text.Component.text("\n§6§l═══════ 第三方登录管理器 ═══════\n"));
                    p.sendMessage(net.kyori.adventure.text.Component.text("§7把游戏账号绑定到第三方平台，换设备也能一键还原装备。"));
                    p.sendMessage(net.kyori.adventure.text.Component.empty());
                    p.sendMessage(loginClickableAction("🔗", "绑定 微软", "/mslogin bind-ms"));
                    p.sendMessage(loginClickableAction("🐱", "绑定 GitHub", "/mslogin bind-github"));
                    p.sendMessage(loginClickableAction("🐧", "绑定 Gitee", "/mslogin bind-gitee"));
                    p.sendMessage(loginClickableAction("🎮", "绑定 Steam", "/mslogin bind-steam"));
                    p.sendMessage(loginClickableAction("💬", "绑定 Discord", "/mslogin bind-discord"));
                    p.sendMessage(loginClickableAction("📱", "绑定 小米", "/mslogin bind-xiaomi"));
                    p.sendMessage(loginClickableAction("🦊", "绑定 GitLab", "/mslogin bind-gitlab"));
                    p.sendMessage(net.kyori.adventure.text.Component.empty());
                    p.sendMessage(loginClickableAction("✂", "解绑 微软", "/mslogin unbind-ms"));
                    p.sendMessage(loginClickableAction("✂", "解绑 GitHub", "/mslogin unbind-github"));
                    p.sendMessage(loginClickableAction("✂", "解绑 Gitee", "/mslogin unbind-gitee"));
                    p.sendMessage(loginClickableAction("✂", "解绑 Steam", "/mslogin unbind-steam"));
                    p.sendMessage(loginClickableAction("✂", "解绑 Discord", "/mslogin unbind-discord"));
                    p.sendMessage(loginClickableAction("✂", "解绑 GitLab", "/mslogin unbind-gitlab"));
                    p.sendMessage(net.kyori.adventure.text.Component.empty());
                    p.sendMessage(loginClickableAction("🔍", "查看当前绑定", "/mslogin status"));
                    p.sendMessage(net.kyori.adventure.text.Component.empty());
                    p.sendMessage(loginClickableAction("🎒", "一键还原背包", "/mslogin restore"));
                    p.sendMessage(net.kyori.adventure.text.Component.text("§7提示: 绑定后换设备，点下方「登录」即可一键还原装备。"));
                    p.sendMessage(net.kyori.adventure.text.Component.text("§6§l───────────────────────────────"));
                } else {
                    // 未登录 → 登录面板：先查当前昵称在 users 表的三凭证，已绑定的方式才可点
                    if (getDb() == null) {
                        // ★ 12-01 启动时序兜底：数据库未就绪（刚进服第一秒开 /mslogin）时不出一堆"未绑定"灰按钮，
                        //   明确提示"数据库初始化中，稍后再试"，避免玩家误以为全没绑定。
                        getLogger().info("[mslogin菜单] getDb()=null（数据库未就绪）player=" + msPname + " → 提示稍后重试");
                        p.sendMessage("§c数据库初始化中，请稍后再试（约 1-2 秒后自动就绪）");
                        p.sendMessage(net.kyori.adventure.text.Component.text("§6§l───────────────────────────────"));
                        return true;
                    }
                    java.util.Map<String, String> cred = getDb().getPlayerCredentialInfo(msPname);
                    boolean ghBound = cred.getOrDefault("gh_account", "").length() > 0;
                    boolean giteeBound = cred.getOrDefault("gitee_account", "").length() > 0;
                    boolean steamBound = cred.getOrDefault("steam_account", "").length() > 0;
                    boolean msBound = cred.getOrDefault("ms_account", "").length() > 0;
                    boolean discordBound = cred.getOrDefault("discord_account", "").length() > 0;
                    boolean gitlabBound = cred.getOrDefault("gitlab_account", "").length() > 0;
                    p.sendMessage(net.kyori.adventure.text.Component.text("\n§6§l═══════ 第三方登录 ═══════\n"));
                    p.sendMessage(net.kyori.adventure.text.Component.text("§7选一个已绑定的平台登录，授权后自动还原装备。"));
                    p.sendMessage(net.kyori.adventure.text.Component.empty());
                    if (ghBound) p.sendMessage(loginClickableAction("🐱", "GitHub 登录", "/gl github"));
                    else p.sendMessage(loginDisabledAction("🐱", "GitHub 登录", "未绑定 GitHub，无法登录。请先 /mslogin bind-github 绑定"));
                    if (giteeBound) p.sendMessage(loginClickableAction("🐧", "Gitee 登录", "/gl gitee"));
                    else p.sendMessage(loginDisabledAction("🐧", "Gitee 登录", "未绑定 Gitee，无法登录。请先 /mslogin bind-gitee 绑定"));
                    if (steamBound) p.sendMessage(loginClickableAction("🎮", "Steam 登录", "/gl steam"));
                    else p.sendMessage(loginDisabledAction("🎮", "Steam 登录", "未绑定 Steam，无法登录。请先 /mslogin bind-steam 绑定"));
                    if (discordBound) p.sendMessage(loginClickableAction("💬", "Discord 登录", "/gl discord"));
                    else p.sendMessage(loginDisabledAction("💬", "Discord 登录", "未绑定 Discord，无法登录。请先 /mslogin bind-discord 绑定"));
                    if (gitlabBound) p.sendMessage(loginClickableAction("🦊", "GitLab 登录", "/gl gitlab"));
                    else p.sendMessage(loginDisabledAction("🦊", "GitLab 登录", "未绑定 GitLab，无法登录。请先 /mslogin bind-gitlab 绑定"));
                    if (msBound) p.sendMessage(loginClickableAction("🔗", "微软 登录", "/gl ms"));
                    else p.sendMessage(loginDisabledAction("🔗", "微软 登录", "未绑定微软，无法登录。请先 /mslogin bind-ms 绑定"));
                    p.sendMessage(net.kyori.adventure.text.Component.empty());
                    p.sendMessage(net.kyori.adventure.text.Component.text("§c您尚未登录，无法绑定。请先手动登录，进管理面板后才能真正绑定第三方账号。"));
                    p.sendMessage(loginSuggestAction("🔗", "手动登录", "/login ", "点击后在聊天框补全 /l <密码> 即可登录，再进管理面板绑定"));
                    p.sendMessage(net.kyori.adventure.text.Component.text("§6§l───────────────────────────────"));
                }
                return true;
            }
            // ★ 可点击菜单 runCommand 发的是连字符单 token（如 bind-github / unbind-ms / status）
            //   这里归一化：把 args[1] 的连字符 token 拆成等价的 "action target" 两段，
            //   让下方既有 bind / unbind / status 分支原样工作，避免多 token 拆解陷阱。
            String _first = args[1].toLowerCase();
            if (_first.contains("-")) {
                String _act = _first.substring(0, _first.indexOf('-'));
                String _tgt = _first.substring(_first.indexOf('-') + 1);
                args = new String[] { args[0], _act, _tgt };
            }
            String msSub = args[1].toLowerCase();
            if (msSub.equals("bind")) {
                // ★ 探针(分发层)：绑定入口一进入就吱声，一锤定音分清「没登录被拦」还是「进了分支但后续静默」
                getLogger().info("[mslogin绑定-探针] 进入 bind 分支 player=" + msPname
                        + " loggedIn.contains=" + loggedIn.contains(msPname)
                        + " 会话数=" + (webManager != null ? "webManager就绪" : "webManager为null"));
                if (!loggedIn.contains(msPname)) {
                    getLogger().info("[mslogin绑定-探针] 拦截: 玩家 " + msPname + " 未通过 loggedIn 登录态检查 → 提示先 /l 登录");
                    p.sendMessage("§c请先 §e/l <密码> §c登录，再执行 /mslogin bind");
                    return true;
                }
                if (args.length < 3) {
                    p.sendMessage("§c用法: §f/mslogin bind <ms|github|gitee|steam|discord|gitlab>（小米开发中）");
                    return true;
                }
                String msTarget = args[2].toLowerCase();
                // ★ 小米保持占位
                if (msTarget.equals("xiaomi")) {
                    p.sendMessage("§e§l[第三方登录] §e小米账号授权开发中");
                    p.sendMessage(oauthDevTip());
                    return true;
                }
                if (webManager == null) {
                    p.sendMessage("§cWeb后端未启用，无法绑定");
                    return true;
                }
                if (msTarget.equals("ms")) {
                    if (webManager.isMinecraftAuthPending(msPname)) {
                        p.sendMessage("§e您已有一个验证会话进行中，请查看聊天中的链接");
                        return true;
                    }
                    handleMinecraftAuth(p);
                } else if (msTarget.equals("github")) {
                    if (webManager.isGitHubAuthPending(msPname)) {
                        p.sendMessage("§e您已有一个 GitHub 验证会话进行中");
                        return true;
                    }
                    webManager.startGitHubAuth(p);
                } else if (msTarget.equals("gitee")) {
                    if (webManager.isGiteeAuthPending(msPname)) {
                        p.sendMessage("§e您已有一个 Gitee 验证会话进行中");
                        return true;
                    }
                    webManager.startGiteeAuth(p);
                } else if (msTarget.equals("steam")) {
                    if (webManager.isSteamAuthPending(msPname)) {
                        p.sendMessage("§e您已有一个 Steam 验证会话进行中");
                        return true;
                    }
                    webManager.startSteamAuth(p);
                } else if (msTarget.equals("discord")) {
                    if (webManager.isDiscordAuthPending(msPname)) {
                        p.sendMessage("§e您已有一个 Discord 验证会话进行中");
                        return true;
                    }
                    webManager.startDiscordAuth(p);
                } else if (msTarget.equals("gitlab")) {
                    if (webManager.isGitlabAuthPending(msPname)) {
                        p.sendMessage("§e您已有一个 GitLab 验证会话进行中");
                        return true;
                    }
                    webManager.startGitlabAuth(p);
                } else {
                    p.sendMessage("§c未知绑定目标: " + msTarget + "，请选 ms / github / gitee / steam / discord / gitlab（小米开发中）");
                    return true;
                }
                p.sendMessage("§a已发起 " + msTarget + " 绑定，请按聊天链接完成授权。授权成功后自动写入凭证并登录");
                return true;
            }
            if (msSub.equals("unbind")) {
                if (!loggedIn.contains(msPname)) {
                    p.sendMessage("§c请先登录，再解绑");
                    return true;
                }
                if (args.length < 3) {
                    p.sendMessage("§c用法: §f/mslogin unbind <ms|github|gitee|steam|discord|gitlab>");
                    return true;
                }
                String msTarget = args[2].toLowerCase();
                if (getDb() == null) {
                    p.sendMessage("§c数据库未就绪，无法解绑");
                    return true;
                }
                if (msTarget.equals("ms")) {
                    getDb().setMsAccount(msPname, "", "");
                    p.sendMessage("§a已解绑微软凭证（ms_account / ms_email 已清空）");
                } else if (msTarget.equals("github")) {
                    getDb().setGhAccount(msPname, "", "");
                    p.sendMessage("§a已解绑 GitHub 凭证（gh_account / gh_email 已清空）");
                } else if (msTarget.equals("gitee")) {
                    getDb().setGiteeAccount(msPname, "", "");
                    p.sendMessage("§a已解绑 Gitee 凭证（gitee_account / gitee_email 已清空）");
                } else if (msTarget.equals("steam")) {
                    getDb().setSteamAccount(msPname, "");
                    p.sendMessage("§a已解绑 Steam 凭证（steam_account 已清空）");
                } else if (msTarget.equals("discord")) {
                    getDb().setDiscordAccount(msPname, "", "");
                    p.sendMessage("§a已解绑 Discord 凭证（discord_account / discord_email 已清空）");
                } else if (msTarget.equals("gitlab")) {
                    getDb().setGitlabAccount(msPname, "", "");
                    p.sendMessage("§a已解绑 GitLab 凭证（gitlab_account / gitlab_email 已清空）");
                } else {
                    p.sendMessage("§c未知解绑目标: " + msTarget + "，请选 ms / github / gitee / steam / discord / gitlab");
                    return true;
                }
                return true;
            }
            if (msSub.equals("status")) {
                if (getDb() == null) {
                    getLogger().info("[mslogin-status] getDb()=null（数据库未就绪）player=" + msPname + " → 提示稍后重试");
                    p.sendMessage("§c数据库初始化中，请稍后再试（约 1-2 秒后自动就绪）");
                    return true;
                }
                java.util.Map<String, String> info = getDb().getPlayerCredentialInfo(msPname);
                p.sendMessage("§6§l===== 当前绑定状态 =====");
                p.sendMessage("§7玩家: §f" + msPname);
                p.sendMessage("§7微软: " + (info.getOrDefault("ms_account", "").isEmpty() ? "§c未绑定" : "§a" + info.get("ms_account")));
                p.sendMessage("§7GitHub: " + (info.getOrDefault("gh_account", "").isEmpty() ? "§c未绑定" : "§a" + info.get("gh_account")));
                p.sendMessage("§7Gitee: " + (info.getOrDefault("gitee_account", "").isEmpty() ? "§c未绑定" : "§a" + info.get("gitee_account")));
                p.sendMessage("§7Steam: " + (info.getOrDefault("steam_account", "").isEmpty() ? "§c未绑定" : "§a" + info.get("steam_account")));
                p.sendMessage("§7Discord: " + (info.getOrDefault("discord_account", "").isEmpty() ? "§c未绑定" : "§a" + info.get("discord_account")));
                p.sendMessage("§7GitLab: " + (info.getOrDefault("gitlab_account", "").isEmpty() ? "§c未绑定" : "§a" + info.get("gitlab_account")));
                p.sendMessage("§6§l======================");
                return true;
            }
            if (msSub.equals("restore")) {
                // ★ 12-01（四步验证重写）：一键还原背包——需通过「玩家名→密码→2FA→OAuth」四步身份验证后才执行
                if (!loggedIn.contains(msPname)) {
                    p.sendMessage("§c请先登录，再还原背包");
                    return true;
                }
                RestoreState st = pendingRestore.get(msPname);
                if (st != null) {
                    // 已有进行中的四步验证流程，提示当前步骤并继续
                    p.sendMessage("§e您已发起一键还原请求，当前在第 " + st.step + " 步，请继续按提示输入。");
                    p.sendMessage("§7聊天框输入 §c取消/cancel§7 可随时中止。");
                    return true;
                }
                // ★ 12-01 安全：冻结期内拒绝发起 restore
                if (isRestoreFrozen(msPname)) {
                    Long until = restoreFrozenUntil.get(msPname);
                    long remainSec = (until - System.currentTimeMillis()) / 1000;
                    p.sendMessage("§c§l[安全冻结] §e还原验证失败已冻结，剩余 " + remainSec + " 秒后可重试。");
                    return true;
                }
                // 发起四步验证流程：从第 1 步（输入玩家名）开始
                RestoreState fresh = new RestoreState();
                fresh.step = 1;
                fresh.stepStart = System.currentTimeMillis();
                pendingRestore.put(msPname, fresh);
                getLogger().info("[mslogin-restore] 玩家 " + msPname + " 发起一键还原背包，进入四步身份验证第 1 步");
                p.sendMessage("§6§l[一键还原背包] §e四步身份验证，全部通过才还原装备：");
                p.sendMessage("§6[1/4]§e 请在聊天框输入您要还原装备的§f 目标玩家名§e（旧账号，需已存在）。");
                p.sendMessage("§7后续依次：密码 → 二次验证(绑定才需) → 选1种OAuth方式。");
                p.sendMessage("§7每步 15 秒未输入自动取消；聊天框输入 §c取消/cancel§7 可随时中止。");
                // 15 秒超时定时器：到点若仍停在本步（聊天里没输入）则自动清拦截
                long targetMs = System.currentTimeMillis() + RESTORE_STEP_TIMEOUT_MS;
                Bukkit.getScheduler().runTaskLater(this, () -> {
                    RestoreState cur = pendingRestore.get(msPname);
                    if (cur != null && cur == fresh && System.currentTimeMillis() >= targetMs
                            && (cur.step < 4 || System.currentTimeMillis() - cur.stepStart > RESTORE_STEP_TIMEOUT_MS)) {
                        pendingRestore.remove(msPname);
                        getLogger().info("[mslogin-restore] 玩家 " + msPname + " 第 " + cur.step + " 步超时，自动取消拦截");
                        if (p.isOnline()) {
                            p.sendMessage("§c[一键还原] §e身份验证超时（15 秒未通过），已自动取消。如需继续请重新执行 §f/mslogin restore§f。");
                        }
                    }
                }, RESTORE_STEP_TIMEOUT_MS * 20L / 1000L);
                return true;
            }
            p.sendMessage("§c未知子命令: " + msSub + "，可用: bind / unbind / status / restore");
            return true;
        }

        // ===== /gl <provider>：第三方登录（github / gitee）=====
        // 用法：/gl github 或 /gl gitee；/gl 不带参数 → 列出可用方式
        if (cmdName.equals("gl") || cmdName.equals("github") || cmdName.equals("gitee") || cmdName.equals("steam") || cmdName.equals("discord") || cmdName.equals("gitlab")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            Player p = (Player) sender;
            // ★ 11-30 探针：/gl 分支一进入就吱声，定位"点了登录按钮却显示菜单"的根因
            //   （cmdName/args 实际值，看 github 参数是否被吞）
            getLogger().info("[gl-探针] 进入 /gl 分支 cmdName=" + cmdName
                    + " args=[" + String.join(",", args) + "]"
                    + " loggedIn.contains=" + loggedIn.contains(p.getName()));
            String provider;
            if (cmdName.equals("gl")) {
                // ★ 12-01 真因修复：Paper 的 args 不含命令名（/gl github → args=["github"]，length=1），
                //   旧版 args.length>1 把带参命令误判为"不带参数"→ 出菜单→点按钮又出菜单，死循环"点了没反应"。
                //   改 args.length>=1 取 args[0]，带参才走 provider，裸 /gl 才出菜单。
                if (args.length >= 1) {
                    provider = args[0].toLowerCase();
                    getLogger().info("[gl-探针] cmdName=gl args.length=" + args.length + " provider=" + provider);
                } else {
                    // 不带参数 → 菜单：查凭证，已绑定的方式才可点，加 ms
                    if (getDb() == null) {
                        // ★ 12-01 启动时序兜底：数据库未就绪（刚进服第一秒开 /gl）时不出一堆"未绑定"灰按钮，
                        //   明确提示"数据库初始化中，稍后再试"。
                        getLogger().info("[gl菜单] getDb()=null（数据库未就绪）player=" + p.getName() + " → 提示稍后重试");
                        p.sendMessage("§c数据库初始化中，请稍后再试（约 1-2 秒后自动就绪）");
                        p.sendMessage(net.kyori.adventure.text.Component.text("§6§l───────────────────────────────"));
                        return true;
                    }
                    java.util.Map<String, String> cred = getDb().getPlayerCredentialInfo(p.getName());
                    boolean ghBound = cred.getOrDefault("gh_account", "").length() > 0;
                    boolean giteeBound = cred.getOrDefault("gitee_account", "").length() > 0;
                    boolean steamBound = cred.getOrDefault("steam_account", "").length() > 0;
                    boolean msBound = cred.getOrDefault("ms_account", "").length() > 0;
                    boolean discordBound = cred.getOrDefault("discord_account", "").length() > 0;
                    boolean gitlabBound = cred.getOrDefault("gitlab_account", "").length() > 0;
                    p.sendMessage(net.kyori.adventure.text.Component.text("\n§6§l═══════ 第三方登录 ═══════\n"));
                    p.sendMessage(net.kyori.adventure.text.Component.text("§7选一个已绑定的平台登录，授权后自动还原装备。"));
                    p.sendMessage(net.kyori.adventure.text.Component.empty());
                    if (ghBound) p.sendMessage(loginClickableAction("🐱", "GitHub 登录", "/gl github"));
                    else p.sendMessage(loginDisabledAction("🐱", "GitHub 登录", "未绑定 GitHub。请先 /mslogin bind-github"));
                    if (giteeBound) p.sendMessage(loginClickableAction("🐧", "Gitee 登录", "/gl gitee"));
                    else p.sendMessage(loginDisabledAction("🐧", "Gitee 登录", "未绑定 Gitee。请先 /mslogin bind-gitee"));
                    if (steamBound) p.sendMessage(loginClickableAction("🎮", "Steam 登录", "/gl steam"));
                    else p.sendMessage(loginDisabledAction("🎮", "Steam 登录", "未绑定 Steam。请先 /mslogin bind-steam"));
                    if (discordBound) p.sendMessage(loginClickableAction("🎮", "Discord 登录", "/gl discord"));
                    else p.sendMessage(loginDisabledAction("🎮", "Discord 登录", "未绑定 Discord。请先 /mslogin bind-discord"));
                    if (gitlabBound) p.sendMessage(loginClickableAction("🏷️", "GitLab 登录", "/gl gitlab"));
                    else p.sendMessage(loginDisabledAction("🏷️", "GitLab 登录", "未绑定 GitLab。请先 /mslogin bind-gitlab"));
                    if (msBound) p.sendMessage(loginClickableAction("🔗", "微软 登录", "/gl ms"));
                    else p.sendMessage(loginDisabledAction("🔗", "微软 登录", "未绑定微软。请先 /mslogin bind-ms"));
                    p.sendMessage(net.kyori.adventure.text.Component.empty());
                    p.sendMessage(net.kyori.adventure.text.Component.text("§c您尚未登录，无法绑定。请先手动登录，进管理面板后才能真正绑定第三方账号。"));
                    p.sendMessage(loginSuggestAction("🔗", "手动登录", "/login ", "点击后在聊天框补全 /l <密码> 即可登录，再进管理面板绑定"));
                    p.sendMessage(net.kyori.adventure.text.Component.text("§6§l───────────────────────────────"));
                    return true;
                }
            } else if (cmdName.equals("gitee")) {
                provider = "gitee";
            } else if (cmdName.equals("steam")) {
                provider = "steam";
            } else if (cmdName.equals("discord")) {
                provider = "discord";
            } else if (cmdName.equals("gitlab")) {
                provider = "gitlab";
            } else {
                provider = "github";
            }
            // ★ 11-30：第三方登录核心语义=用 OAuth 代替 MC 密码（浏览器验证第三方身份→自动放行）。
            //   未登录玩家若已绑定该 provider，应放行走 OAuth（不要求 MC 密码）；
            //   仅"未绑定"才拦（无凭证可查，需先手动登录绑定）。
            //   故"未登录拦截"必须在凭证校验之后（见下方），不能在此处一律拦。
            if (!provider.equals("github") && !provider.equals("gitee") && !provider.equals("steam") && !provider.equals("discord") && !provider.equals("gitlab") && !provider.equals("ms")) {
                p.sendMessage("§c未知登录方式: " + provider + "，请选 github / gitee / steam / discord / gitlab / ms");
                return true;
            }
            if (webManager == null) {
                p.sendMessage("§cWeb后端未启用");
                return true;
            }
            // ★ 11-30 凭证校验：未绑定该 provider → 未登录玩家拦（先手动登录绑定），已登录玩家同样拦（提示换方式）
            boolean credBound = false;
            if (getDb() == null) {
                // ★ 12-01 启动时序兜底：数据库未就绪（刚进服第一秒点 /gl）时不静默，
                //   提示"数据库初始化中，稍后再试"，避免"点了没反应"。
                getLogger().info("[gl-拦截] getDb()=null（数据库未就绪）player=" + p.getName() + " provider=" + provider + " → 提示稍后重试");
                p.sendMessage("§c数据库初始化中，请稍后再试（约 1-2 秒后自动就绪）");
                return true;
            }
            if (true) {
                java.util.Map<String, String> cred = getDb().getPlayerCredentialInfo(p.getName());
                if (provider.equals("github")) credBound = !cred.getOrDefault("gh_account", "").isEmpty();
                else if (provider.equals("gitee")) credBound = !cred.getOrDefault("gitee_account", "").isEmpty();
                else if (provider.equals("steam")) credBound = !cred.getOrDefault("steam_account", "").isEmpty();
                else if (provider.equals("discord")) credBound = !cred.getOrDefault("discord_account", "").isEmpty();
                else if (provider.equals("gitlab")) credBound = !cred.getOrDefault("gitlab_account", "").isEmpty();
                else credBound = !cred.getOrDefault("ms_account", "").isEmpty();
                // ★ 12-01 凭证状态日志：无论绑定与否都打，定位"点了 /gl 到底走到哪一步"
                getLogger().info("[gl-凭证] player=" + p.getName() + " provider=" + provider
                        + " credBound=" + credBound
                        + " gh=" + cred.getOrDefault("gh_account", "")
                        + " gitee=" + cred.getOrDefault("gitee_account", "")
                        + " steam=" + cred.getOrDefault("steam_account", "")
                        + " discord=" + cred.getOrDefault("discord_account", "")
                        + " gitlab=" + cred.getOrDefault("gitlab_account", "")
                        + " ms=" + cred.getOrDefault("ms_account", ""));
                if (!credBound) {
                    String pname;
                    if (provider.equals("github")) pname = "GitHub";
                    else if (provider.equals("gitee")) pname = "Gitee";
                    else if (provider.equals("steam")) pname = "Steam";
                    else if (provider.equals("discord")) pname = "Discord";
                    else if (provider.equals("gitlab")) pname = "GitLab";
                    else pname = "微软";
                    getLogger().info("[gl-拦截] player=" + p.getName() + " provider=" + provider
                            + " credBound=" + credBound + " loggedIn=" + loggedIn.contains(p.getName())
                            + " → 拦截（未绑定" + (loggedIn.contains(p.getName()) ? "但已登录" : "且未登录") + "）");
                    if (loggedIn.contains(p.getName())) {
                        p.sendMessage("§c您未绑定 " + pname + "，无法用此方式登录。请先 /mslogin bind-" + provider + " 绑定，或手动 /l <密码> 登录");
                    } else {
                        // 未登录且未绑定 → 拦，提示先手动登录再绑定
                        p.sendMessage(net.kyori.adventure.text.Component.empty());
                        p.sendMessage(net.kyori.adventure.text.Component.text("§c您尚未登录且未绑定 " + pname + "，无法使用第三方登录。请先手动登录，进管理面板绑定该账号。"));
                        p.sendMessage(loginSuggestAction("🔗", "手动登录", "/login ", "点击后在聊天框补全 /l <密码> 即可登录，再进管理面板绑定"));
                        p.sendMessage(net.kyori.adventure.text.Component.text("§6§l───────────────────────────────"));
                    }
                    return true;
                }
            }
            if (provider.equals("github") && webManager.isGitHubAuthPending(p.getName())) {
                p.sendMessage("§e您已有一个 GitHub 验证会话进行中，请查看聊天中的链接");
                return true;
            }
            if (provider.equals("gitee") && webManager.isGiteeAuthPending(p.getName())) {
                p.sendMessage("§e您已有一个 Gitee 验证会话进行中，请查看聊天中的链接");
                return true;
            }
            if (provider.equals("steam") && webManager.isSteamAuthPending(p.getName())) {
                p.sendMessage("§e您已有一个 Steam 验证会话进行中，请查看聊天中的链接");
                return true;
            }
            if (provider.equals("discord") && webManager.isDiscordAuthPending(p.getName())) {
                p.sendMessage("§e您已有一个 Discord 验证会话进行中，请查看聊天中的链接");
                return true;
            }
            if (provider.equals("gitlab") && webManager.isGitlabAuthPending(p.getName())) {
                p.sendMessage("§e您已有一个 GitLab 验证会话进行中，请查看聊天中的链接");
                return true;
            }
            if (provider.equals("ms") && webManager.isMinecraftAuthPending(p.getName())) {
                p.sendMessage("§e您已有一个微软验证会话进行中，请查看聊天中的链接");
                return true;
            }
            if (provider.equals("github")) {
                webManager.startGitHubAuth(p);
            } else if (provider.equals("gitee")) {
                webManager.startGiteeAuth(p);
            } else             if (provider.equals("steam")) {
                webManager.startSteamAuth(p);
            } else if (provider.equals("discord")) {
                webManager.startDiscordAuth(p);
            } else if (provider.equals("gitlab")) {
                webManager.startGitlabAuth(p);
            } else {
                webManager.startMinecraftAuth(p);
            }
            return true;
        }

        // /找回密码
        if (cmdName.equals("找回密码")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            handleReset((Player) sender);
            return true;
        }

        // /签到
        if (cmdName.equals("签到")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            if (dailySign((Player) sender))
                playSuccessSound((Player) sender);
            else
                ((Player) sender).sendMessage(
                        config.msg("checkin_already"));
            return true;
        }

        // ★ 第53批：网页端绑邮箱 · 游戏内批准/拒绝（/webbind approve|reject <id>）
        if (cmdName.equals("webbind")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            final Player wp = (Player) sender;
            if (isFrozen(wp)) {
                wp.sendMessage("§c§l[登录] §f你还未登录，无法使用该命令。请先使用 §e/l <密码> §f登录");
                return true;
            }
            if (args.length < 2
                    || (!args[0].equalsIgnoreCase("approve")
                            && !args[0].equalsIgnoreCase("reject"))) {
                wp.sendMessage("§c用法: /webbind approve|reject <id> [密码]");
                return true;
            }
            final String bindReqId = args[1];
            if (!bindReqId.matches("[0-9]+")) {
                wp.sendMessage("§c无效的请求ID");
                return true;
            }
            if (webManager == null) {
                wp.sendMessage("§cWeb通信未启用，无法处理");
                return true;
            }
            final boolean bindApprove = args[0].equalsIgnoreCase("approve");
            // ★ 第56批：approve 时需要密码（Java端直接验证，不再依赖PHP复核）
            if (bindApprove) {
                // ★ 第57批续5: 改聊天框输入密码（不再要求命令行参数密码）
                // ★ 第57批续10：接入统一风控，封禁期内直接拒绝
                if (riskControl != null && riskControl.isBanned(wp.getName())) {
                    int rem = riskControl.getBanRemainingSeconds(wp.getName());
                    wp.sendMessage("§c§l[风控] §f密码错误次数过多，账号已被临时封禁 §e"
                            + rem + " §f秒，请稍后再试");
                    return true;
                }
                pendingWebbindApprove.put(wp.getName(), bindReqId);
                wp.sendMessage("§e请在聊天框输入密码完成验证");
                wp.sendMessage("§7还是输入「拒绝」拒绝本次绑定");
                return true;
            }
            // reject 不需要密码
            wp.sendMessage("§e正在提交拒绝…");
            webManager.submitWebEmailBindResult(bindReqId, wp.getName(),
                    "reject", "", status -> {
                        if (status == null) {
                            wp.sendMessage("§c提交失败，请稍后重试");
                        } else if ("rejected".equals(status)) {
                            wp.sendMessage("§e已拒绝，网页端将直接返回，不做任何处置");
                        } else if ("expired".equals(status)) {
                            wp.sendMessage("§c请求已超时，未做任何处置");
                        } else {
                            wp.sendMessage("§7请求当前状态: §f" + status + " §7（重复操作已忽略）");
                        }
                    });
            return true;
        }

        // 绑定邮箱
        if (cmdName.equals("绑定邮箱")) {
            // ★ 2026-12-09 /email reload → 重读 SMTP 配置
            if (args.length >= 1 && args[0].equalsIgnoreCase("reload")) {
                config.reloadSmtp();
                sender.sendMessage("§aSMTP 配置已重新加载");
                sender.sendMessage("§7  邮箱验证模式=" + config.getEmailValidationMode());
                sender.sendMessage("§7  邮箱后缀列表=" + config.getEmailSuffixList());
                return true;
            }
            // ★ 3.0 安全修复：邮箱绑定必须登录后才能执行（未登录越权绑邮箱 + 任意收件人 SMTP 滥发）
            if (sender instanceof Player && isFrozen((Player) sender)) {
                sender.sendMessage("§c§l[登录] §f你还未登录，无法使用该命令。请先使用 §e/l <密码> §f登录");
                return true;
            }
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            Player p2 = (Player) sender;
            if (args.length >= 1) {
                String emailAddr = args[0];
                if (!emailAddr.contains("@")
                        || !emailAddr.contains(".")) {
                    p2.sendMessage("§c邮箱格式不正确");
                    return true;
                }
                // 邮箱后缀黑白名单校验
                if (!config.isEmailSuffixAllowed(emailAddr)) {
                    String mode = config.getEmailValidationMode();
                    if ("白名单".equals(mode)) {
                        p2.sendMessage("§c该邮箱后缀不在允许列表中");
                    } else if ("黑名单".equals(mode)) {
                        p2.sendMessage("§c该邮箱后缀被禁止使用");
                    }
                    String hint = config.getAllowedSuffixHint();
                    if (!hint.isEmpty()) p2.sendMessage(hint);
                    return true;
                }
                String oldEmail = (String) db.getField(
                        p2.getName(), "email");
                if (oldEmail != null
                        && !oldEmail.isEmpty()) {
                    chatInput.getState(p2).type =
                            ChatInputManager.InputType
                                    .SET_EMAIL_VERIFY;
                    chatInput.getState(p2)
                            .targetPlayer = emailAddr;
                    chatInput.getState(p2)
                            .ticketTitle = "need_pwd";
                    p2.sendMessage("§e您已绑定邮箱: "
                            + oldEmail);
                    p2.sendMessage(
                            "§e请输入登录密码以确认修改:");
                } else {
                    String code = String.valueOf(
                            (int) (Math.random()
                                    * 900000 + 100000));
                    chatInput.getState(p2).type =
                            ChatInputManager.InputType
                                    .SET_EMAIL_VERIFY;
                    chatInput.getState(p2)
                            .targetPlayer = emailAddr;
                    chatInput.getState(p2)
                            .ticketTitle = code;
                    final String to = emailAddr;
                    final String c = code;
                    final Player fp = p2;
                    Bukkit.getScheduler()
                            .runTaskAsynchronously(this,
                                    () -> {
                                        boolean sent = email
                                                .sendVerifyCode(to, c);
                                        Bukkit.getScheduler().runTask(
                                                this, () -> {
                                                    if (sent) {
                                                        fp.sendMessage(
                                                                "§a验证码已发送到 "
                                                                        + to);
                                                        fp.sendMessage(
                                                                "§e输入6位验证码(0取消):");
                                                    } else {
                                                        fp.sendMessage(
                                                                "§c发送失败");
                                                    }
                                                });
                                    });
                }
            } else {
                chatInput.getState(p2).type =
                        ChatInputManager.InputType
                                .SET_EMAIL;
                p2.sendMessage("§e请输入邮箱:");
            }
            return true;
        }


        // /oa
        if (cmdName.equals("oa")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            openAccountRequestPanel(
                    (Player) sender);
            return true;
        }

        // /玩家信息
        if (cmdName.equals("玩家信息")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            gui.openMain((Player) sender);
            return true;
        }

        // ===== /email /绑定 独立命令 =====
        if (cmdName.equals("email") || cmdName.equals("绑定")) {
            // ★ 3.0 安全修复：邮箱绑定必须登录后才能执行（未登录越权绑邮箱 + 任意收件人 SMTP 滥发）
            if (sender instanceof Player && isFrozen((Player) sender)) {
                sender.sendMessage("§c§l[登录] §f你还未登录，无法使用该命令。请先使用 §e/l <密码> §f登录");
                return true;
            }
            // /email reload —— 控制台/玩家均可执行
            if (args.length >= 1
                    && args[0].equalsIgnoreCase("reload")) {
                if (!isAdmin(sender)) {
                    sender.sendMessage("§c权限不足，仅管理员可用");
                    return true;
                }
                config.reloadSmtp();
                sender.sendMessage("§a邮件配置已重载");
                sender.sendMessage("§7SMTP地址: "
                        + config.getSmtp("smtp地址"));
                sender.sendMessage("§7验证模式: "
                        + config.getEmailValidationMode());
                return true;
            }
            // 以下为玩家专属操作
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            Player p2 = (Player) sender;
            if (args.length >= 1) {
                String emailAddr = args[0];
                if (!emailAddr.contains("@")
                        || !emailAddr.contains(".")) {
                    p2.sendMessage("§c邮箱格式不正确");
                    return true;
                }
                // 邮箱后缀黑白名单校验
                if (!config.isEmailSuffixAllowed(emailAddr)) {
                    String mode = config.getEmailValidationMode();
                    if ("白名单".equals(mode)) {
                        p2.sendMessage("§c该邮箱后缀不在允许列表中");
                    } else if ("黑名单".equals(mode)) {
                        p2.sendMessage("§c该邮箱后缀被禁止使用");
                    }
                    String hint = config.getAllowedSuffixHint();
                    if (!hint.isEmpty()) p2.sendMessage(hint);
                    return true;
                }
                String oldEmail = (String) db.getField(
                        p2.getName(), "email");
                if (oldEmail != null && !oldEmail.isEmpty()) {
                    chatInput.getState(p2).type =
                            ChatInputManager.InputType.SET_EMAIL_VERIFY;
                    chatInput.getState(p2).targetPlayer = emailAddr;
                    chatInput.getState(p2).ticketTitle = "need_pwd";
                    p2.sendMessage("§e您已绑定邮箱: " + oldEmail);
                    p2.sendMessage("§e请输入登录密码以确认修改:");
                } else {
                    String code = String.valueOf(
                            (int) (Math.random() * 900000 + 100000));
                    chatInput.getState(p2).type =
                            ChatInputManager.InputType.SET_EMAIL_VERIFY;
                    chatInput.getState(p2).targetPlayer = emailAddr;
                    chatInput.getState(p2).ticketTitle = code;
                    final String to = emailAddr;
                    final String c = code;
                    final Player fp = p2;
                    Bukkit.getScheduler()
                            .runTaskAsynchronously(this,
                                    () -> {
                                        boolean sent =
                                                email.sendVerifyCode(to, c);
                                        Bukkit.getScheduler()
                                                .runTask(this, () -> {
                                                    if (sent) {
                                                        fp.sendMessage("§a验证码已发送到 " + to);
                                                        fp.sendMessage("§e输入6位验证码(0取消):");
                                                    } else {
                                                        fp.sendMessage("§c发送失败");
                                                    }
                                                });
                                    });
                }
            } else {
                chatInput.getState(p2).type =
                        ChatInputManager.InputType.SET_EMAIL;
                p2.sendMessage("§e请输入邮箱:");
            }
            return true;
        }

        // ===== /sdf1_login =====
        if (!cmdName.equals("sdf1_login"))
            return false;

        // ★ /sdf1_login reload: 重载全部设置
        if (args.length > 0 && args[0].equalsIgnoreCase("reload")) {
            if (!isAdmin(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            reloadConfig();
            // ★ 第31批（#205）：/reload 此前漏了 loadSettings，
            //   插件设置.txt 改完 reload 不生效（启发式拦截/垃圾间隔没动静的根因）
            if (config != null) config.loadSettings();
            // ★ 每次加载配置都做模板去重（清理错位/重复块，保留用户值）
            if (config != null) config.syncAllResourceTemplates();
            // ★ 98批：重载后同步刷新机翻屏蔽关键词（mod_keywords.txt 改动即时生效）
            MaterialTranslator.loadModKeywords(getDataFolder());
            // ★ 125 续15l-14：重载后同步刷新 uapis key（机器翻译/key.txt 改动即时生效）
            MaterialTranslator.loadUapisKey(getDataFolder());
            // ★ IP归属地：重载后同步刷新 ipcfg.json + uapipro key
            IpApiManager.loadConfig(getDataFolder());
            IpApiManager.loadUapiproKey(getDataFolder());
            // ★ 第42批：整份重载后把垃圾站启停应用到运行态
            if (garbage != null) garbage.applyEnabledState();
            if (areaProtection != null) areaProtection.reload();
            if (webManager != null) webManager.reloadWebConfig();
            sender.sendMessage("§a[§2Sdf1_login§a] 插件全部设置已重载");

            return true;
        }

        if (args.length == 0) {
            if (!(sender instanceof Player)) {
                sender.sendMessage(
                        "§e用法: /sdf1_login <子命令>");
                return true;
            }
            gui.openMain((Player) sender);
            return true;
        }

// ===== del / confirm / cancel（最先处理） =====
        if (sub.equals("del")) {
            if (!isAdmin(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            if (args.length < 2) {
                sender.sendMessage(
                        "§e用法: /sdf1_login del <玩家>");
                return true;
            }
            String target = args[1];
            // ★ 第57批续3：/del ban 拦截（ban 不作为待删除玩家账号的名字）
            if (target.equalsIgnoreCase("ban")) {
                sender.sendMessage("§cban 是封禁缺口确认命令，不是玩家账号名");
                sender.sendMessage("§7确认拉回封禁：§a/sdf1_login confirm ban");
                sender.sendMessage("§7确认解封：§a/sdf1_login cancel ban");
                return true;
            }
            if (!db.userExists(target)) {
                String twin = db.findSimilarUserNameIgnoreCase(target);
                sender.sendMessage(
                        "§c玩家 " + target + " 不存在"
                                + (twin != null
                                ? "（仅存在大小写不同的账号 §e" + twin
                                + "§c，精准匹配下不可删）" : ""));
                return true;
            }
            if (pendingDeleteTask != null) {
                pendingDeleteTask.cancel();
                String old = pendingDeleteName;
                pendingDeleteTask = null;
                pendingDeleteName = null;
                getLogger().info(
                        "[Sdf1_login] 取消旧待删除: " + old);
            }
            pendingDeleteName = target;
            // ★ 墙钟 deadline + 轮询：tick 快慢不干涉 60 秒确认窗口时长
            //   （旧 runTaskLater(1200L) 按 tick 计数，1 tick/秒服务器上 60 秒拖成 20 分钟）
            final long deleteDeadline = System.currentTimeMillis() + 60_000L;
            // holder 数组绕开 javac 对「lambda 自引用被声明变量」的 DA 限制
            final BukkitTask[] deleteTaskBox = new BukkitTask[1];
            deleteTaskBox[0] = getServer().getScheduler().runTaskTimer(this, () -> {
                if (System.currentTimeMillis() < deleteDeadline) return;
                deleteTaskBox[0].cancel();
                String name = pendingDeleteName;
                pendingDeleteName = null;
                pendingDeleteTask = null;
                if (name == null) return;
                // ★ 精准匹配：TEST 与 test 是两个人，只删完全相等的那条
                int deleted = db.deleteUser(name);
                if (webManager != null && deleted > 0) {
                    webManager.deleteWebUser(name);
                }
                if (deleted <= 0) {
                    String twin = db.findSimilarUserNameIgnoreCase(name);
                    getLogger().warning(
                            "[Sdf1_login] 未删除（精准匹配）: " + name
                                    + (twin != null
                                    ? "，仅存在大小写不同的账号 " + twin : "，账号不存在"));
                    return;
                }
                getLogger().info(
                        "[Sdf1_login] 已删除: " + name);
                // ★ 只踢名字完全相同的在线玩家，避免误伤大小写不同的账号
                Player tp = Bukkit.getPlayerExact(name);
                if (tp != null && tp.isOnline())
                    tp.kickPlayer(
                            "§c账号已被管理员删除");
            }, 20L, 20L);
            pendingDeleteTask = deleteTaskBox[0];
            sender.sendMessage("§e§l[删除确认] 目标: §c"
                    + target);
            sender.sendMessage("§760秒后执行，"
                    + "§a/sdf1_login confirm §7确认，"
                    + "§c/sdf1_login cancel §7取消");
            getLogger().warning("[Sdf1_login] 待删除: "
                    + target + " by " + sender.getName());
            return true;
        }

        // ★ 第57批：confirm ban 确认封禁缺口拉回
        if (sub.equals("confirm") && args.length >= 2 && args[1].equalsIgnoreCase("ban")) {
            if (!isAdmin(sender)) { sender.sendMessage("\u00a7c权限不足"); return true; }
            if (webManager == null) { sender.sendMessage("\u00a7cWeb通信未初始化"); return true; }
            if (!webManager.hasBanPending()) { sender.sendMessage("§c当前没有待确认的封禁缺口"); return true; }
            webManager.confirmBanGap(sender);
            return true;
        }
        // ★ 第57批：cancel ban 确认解封（清空PHP封禁数据，不写回banned-players.json）
        if (sub.equals("cancel") && args.length >= 2 && args[1].equalsIgnoreCase("ban")) {
            if (!isAdmin(sender)) { sender.sendMessage("\u00a7c权限不足"); return true; }
            if (webManager == null) { sender.sendMessage("\u00a7cWeb通信未初始化"); return true; }
            if (!webManager.hasBanPending()) { sender.sendMessage("§c当前没有待确认的封禁缺口"); return true; }
            webManager.cancelBanGap(sender);
            return true;
        }

        if (sub.equals("confirm")) {
            if (!isAdmin(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            if (pendingDeleteName == null
                    || pendingDeleteTask == null) {
                sender.sendMessage(
                        "§c当前没有待删除的账号");
                return true;
            }
            pendingDeleteTask.cancel();
            String name = pendingDeleteName;
            pendingDeleteName = null;
            pendingDeleteTask = null;
            int deleted = db.deleteUser(name);
            if (webManager != null && deleted > 0) {
                webManager.deleteWebUser(name);
            }
            if (deleted <= 0) {
                String twin = db.findSimilarUserNameIgnoreCase(name);
                sender.sendMessage("§c未删除：账号 " + name + " 不存在"
                        + (twin != null
                        ? "（仅存在大小写不同的账号 §e" + twin
                        + "§c，已按精准匹配跳过）" : ""));
                return true;
            }
            sender.sendMessage("§a已立即删除: " + name);
            // ★ 只踢名字完全相同的在线玩家，避免误伤大小写不同的账号
            Player tp = Bukkit.getPlayerExact(name);
            if (tp != null && tp.isOnline())
                tp.kickPlayer("§c账号已被管理员删除");
            return true;
        }

        if (sub.equals("cancel")) {
            if (!isAdmin(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            if (pendingDeleteName == null
                    || pendingDeleteTask == null) {
                sender.sendMessage(
                        "§c当前没有待删除的账号");
                return true;
            }
            pendingDeleteTask.cancel();
            String name = pendingDeleteName;
            pendingDeleteName = null;
            pendingDeleteTask = null;
            sender.sendMessage("§a已取消删除: " + name);
            return true;
        }

// ===== stop =====
        if (sub.equals("stop")) {
            if (!(sender instanceof Player)) {
                if (args.length >= 2) {
                    db.clearTempPassword(args[1]);
                    sender.sendMessage("§a已报废 "
                            + args[1] + " 的临时密码");
                } else {
                    db.clearAllTempPasswords();
                    sender.sendMessage("§a已报废所有临时密码");
                }
                return true;
            }
            Player p2 = (Player) sender;
            if (args.length >= 2) {
                String tgt = args[1];
                String myIP = getPlayerIP(p2);
                String targetIP =
                        db.getPlayerIPByName(tgt);
                if (targetIP == null) {
                    Player tp = Bukkit.getPlayer(tgt);
                    if (tp != null && tp.isOnline())
                        targetIP = getPlayerIP(tp);
                }
                if (targetIP == null
                        || !targetIP.equals(myIP)) {
                    p2.sendMessage("§c只能操作同IP下的玩家");
                    return true;
                }
                db.clearTempPassword(tgt);
                p2.sendMessage("§a已报废 " + tgt + " 的临时密码");
            } else {
                db.clearTempPassword(p2.getName());
                p2.sendMessage("§a已报废您的临时密码");
            }
            return true;
        }

// ===== reload =====
        if (sub.equals("reload")) {
            if (!isAdmin(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            // 重载时清理.sdf1临时文件
            cleanupSdf1Files();
            config.loadMessages();
            config.loadSmtp();
            config.loadSettings();
            // ★ 每次加载配置都做模板去重（清理错位/重复块，保留用户值）
            config.syncAllResourceTemplates();
            // ★ 第42批：整份重载后把垃圾站启停应用到运行态
            if (garbage != null) garbage.applyEnabledState();
            chatFilter.loadConfig();
            if (radio != null) radio.reload();
            if (getMenu() != null) {
                getMenu().loadMenu();
            }
            if (shopManager != null) {
                shopManager.loadCategories();
            }
            if (shopManager != null) shopManager.loadCategories();
            if (areaProtection != null) {
                areaProtection.clearAllPlayerAreas();
            }
            if (questTracker != null) {
                questTracker.reload();
            }
            sender.sendMessage("§a§l配置已重载！");
            return true;
        }

// ===== update =====
        if (sub.equals("update")) {
            if (!isAdmin(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            if (updateChecker == null) {
                updateChecker = new UpdateChecker(this);
            }
            updateChecker.checkUpdate(sender);
            return true;
        }

// ===== updateall =====
        if (sub.equals("updateall")) {
            if (!isAdmin(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            // ★ 集群更新：同时唤醒所有sdf1系列插件检查更新
            sender.sendMessage("§e[更新] 正在检查所有插件更新...");
            checkAllPluginsUpdate(sender);
            return true;
        }

// ===== back =====
        if (sub.equals("back")) {
            if (!isAdmin(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }
            if (args.length < 2) {
                sender.sendMessage("§e用法: /sdf1_login back <玩家> [#L编号|#A编号]");
                return true;
            }
            String backTarget = args[1];

            // 解析 #Lxxx / #Axxx / #xxx
            boolean hasRestoreArg = false;
            Integer bid = null;
            boolean isLoginBk = false;
            if (args.length >= 3 && args[2].startsWith("#")) {
                hasRestoreArg = true;
                String raw = args[2].substring(1);
                try {
                    if (raw.toUpperCase().startsWith("L")) {
                        isLoginBk = true;
                        bid = Integer.parseInt(raw.substring(1));
                    } else if (raw.toUpperCase().startsWith("A")) {
                        isLoginBk = false;
                        bid = Integer.parseInt(raw.substring(1));
                    } else {
                        bid = Integer.parseInt(raw);
                    }
                } catch (NumberFormatException | StringIndexOutOfBoundsException ex) {
                    sender.sendMessage("§c无效编号，格式: #L编号(登录) 或 #A编号(自动)");
                    return true;
                }
            }

            if (hasRestoreArg && bid != null) {
                String[] backup = isLoginBk
                        ? db.getLoginBackupById(bid)
                        : db.getInventoryBackupById(bid);
                if (backup == null) {
                    sender.sendMessage("§c备份 " + (isLoginBk ? "#L" : "#A") + bid + " 不存在");
                    return true;
                }
                Player tp = Bukkit.getPlayer(backTarget);
                if (tp != null && tp.isOnline()) {
                    try {
                        tp.getInventory().setContents(
                                InventorySerializer.fromBase64(backup[0]));
                        if (backup[1] != null && !backup[1].isEmpty())
                            tp.getInventory().setArmorContents(
                                    InventorySerializer.fromBase64(backup[1]));
                        if (backup[2] != null && !backup[2].isEmpty())
                            tp.getInventory().setExtraContents(
                                    InventorySerializer.fromBase64(backup[2]));
                        int lv = Integer.parseInt(backup[3]);
                        if (lv > 0) tp.setLevel(lv);
                        tp.sendMessage("§a管理员已恢复您的背包");
                        String typeLabel = isLoginBk ? "登录备份" : "自动备份";
                        sender.sendMessage("§a已恢复 " + backTarget + " (" + typeLabel + "#"
                                + (isLoginBk ? "L" : "A") + bid + ")");
                    } catch (Exception e) {
                        sender.sendMessage("§c恢复失败: " + e.getMessage());
                    }
                } else {
                    db.saveInventoryBackup(backTarget,
                            backup[0], backup[1], backup[2],
                            Integer.parseInt(backup[3]),
                            Double.parseDouble(backup[4]));
                    sender.sendMessage("§a" + backTarget + " 离线，备份已写入");
                }
            } else {
                // 列出登录+自动备份
                List<Map<String, Object>> loginBks =
                        db.getLoginBackups(backTarget, 3);
                List<Map<String, Object>> autoBks =
                        db.getInventoryBackups(backTarget, 3);
                if (loginBks.isEmpty() && autoBks.isEmpty()) {
                    sender.sendMessage("§c" + backTarget + " 没有背包备份");
                    return true;
                }
                sender.sendMessage("§e§l=== " + backTarget + " 的背包备份 ===");
                java.text.SimpleDateFormat sdf =
                        new java.text.SimpleDateFormat("MM-dd HH:mm:ss");
                if (!loginBks.isEmpty()) {
                    sender.sendMessage("§6[登录备份]（登录时保存）");
                    for (Map<String, Object> b : loginBks) {
                        int id = ((Number) b.get("id")).intValue();
                        long st = b.get("save_time") != null
                                ? ((Number) b.get("save_time")).longValue() : 0;
                        String time = st > 0 ? sdf.format(new java.util.Date(st)) : "未知时间";
                        sender.sendMessage("§7#L" + id + " §f" + time + " §7: "
                                + getBackupItemPreview(id, "login"));
                    }
                }
                if (!autoBks.isEmpty()) {
                    sender.sendMessage("§6[自动备份]（每小时 0/15/30/45 分准点保存）");
                    for (Map<String, Object> b : autoBks) {
                        int id = ((Number) b.get("id")).intValue();
                        long st = b.get("save_time") != null
                                ? ((Number) b.get("save_time")).longValue() : 0;
                        String time = st > 0 ? sdf.format(new java.util.Date(st)) : "未知时间";
                        sender.sendMessage("§7#A" + id + " §f" + time + " §7: "
                                + getBackupItemPreview(id, "auto"));
                    }
                }
                sender.sendMessage("§7使用 §e/sdf1_login back " + backTarget
                        + " #L编号 §7(登录备份) §e#A编号 §7(自动备份)");
            }
            return true;
        }

// ===== backup（背包备份管理——仅OP/插件管理员/控制台可用）=====
        if (sub.equals("backup")) {
            // 权限检查：仅 OP、插件管理员(tag)、控制台可执行
            if (!isPrivileged(sender)) {
                sender.sendMessage("§c权限不足");
                return true;
            }

            // 解析目标玩家
            String targetName;
            Player targetPlayer = null;

            if (args.length >= 2 && !args[1].startsWith("#")) {
                // 有玩家名参数 → 查询目标玩家
                targetName = args[1];
                targetPlayer = Bukkit.getPlayerExact(targetName);
            } else if (sender instanceof Player) {
                // 无参数 + 玩家 → 默认显示自己
                targetName = ((Player) sender).getName();
                targetPlayer = (Player) sender;
            } else {
                // 控制台必须带参数
                sender.sendMessage(
                        "§c用法: /sdf1_login backup <玩家名> [#编号]");
                return true;
            }

            // 场内拦截（仅对在线目标生效）
            if (targetPlayer != null) {
                if (pvPArenaManager != null
                        && pvPArenaManager.isInPVPArena(targetName)) {
                    sender.sendMessage("§c" + targetName
                            + " 在竞技场内，无法还原主背包，请先 /pvp leave");
                    return true;
                }
                if (pvpTestManager != null
                        && pvpTestManager.isInTest(targetPlayer)) {
                    sender.sendMessage("§c" + targetName
                            + " 在测试场内，无法还原主背包，请先 /pvp leave");
                    return true;
                }
            }

            // 解析 #编号/#L编号/#A编号
            Integer bid = null;
            boolean isLoginBackup = false;
            for (int i = 1; i < args.length; i++) {
                if (args[i].startsWith("#")) {
                    String raw = args[i].substring(1);
                    try {
                        if (raw.toUpperCase().startsWith("L")) {
                            isLoginBackup = true;
                            bid = Integer.parseInt(raw.substring(1));
                        } else if (raw.toUpperCase().startsWith("A")) {
                            isLoginBackup = false;
                            bid = Integer.parseInt(raw.substring(1));
                        } else {
                            bid = Integer.parseInt(raw); // 无前缀默认自动备份
                        }
                    } catch (NumberFormatException | StringIndexOutOfBoundsException ex) {
                        sender.sendMessage("§c无效编号，格式: #L编号(登录) 或 #A编号(自动)");
                        return true;
                    }
                }
            }

            // 带编号 → 还原
            if (bid != null) {
                if (targetPlayer == null) {
                    sender.sendMessage("§c玩家 " + targetName
                            + " 当前不在线，无法还原实时背包");
                    return true;
                }
                String[] bk = isLoginBackup
                        ? db.getLoginBackupById(bid)
                        : db.getInventoryBackupById(bid);
                if (bk == null) {
                    sender.sendMessage("§c备份 " + (isLoginBackup ? "#L" : "#A") + bid + " 不存在");
                    return true;
                }
                try {
                    targetPlayer.getInventory().setContents(
                            InventorySerializer.fromBase64(bk[0]));
                    if (bk[1] != null && !bk[1].isEmpty())
                        targetPlayer.getInventory().setArmorContents(
                                InventorySerializer.fromBase64(bk[1]));
                    if (bk[2] != null && !bk[2].isEmpty())
                        targetPlayer.getInventory().setExtraContents(
                                InventorySerializer.fromBase64(bk[2]));
                    int lv = Integer.parseInt(bk[3]);
                    if (lv > 0) targetPlayer.setLevel(lv);
                    targetPlayer.setExp((float) Double.parseDouble(bk[4]));
                    String typeLabel = isLoginBackup ? "登录备份" : "自动备份";
                    sender.sendMessage("§a已为 " + targetName
                            + " 还原" + typeLabel + " #" + (isLoginBackup ? "L" : "A") + bid);
                } catch (Exception e) {
                    sender.sendMessage("§c还原失败: " + e.getMessage());
                }
                return true;
            }

            // 不带编号 → 列出登录备份 + 自动备份（各最近 3 份）
            List<Map<String, Object>> loginList =
                    db.getLoginBackups(targetName, 3);
            List<Map<String, Object>> autoList =
                    db.getInventoryBackups(targetName, 3);

            if (loginList.isEmpty() && autoList.isEmpty()) {
                sender.sendMessage("§c" + targetName + " 没有任何背包备份");
                return true;
            }

            java.text.SimpleDateFormat sdf =
                    new java.text.SimpleDateFormat("MM-dd HH:mm:ss");

            sender.sendMessage("§e§l=== " + targetName + " 的背包备份 ===");

            // 登录备份
            if (!loginList.isEmpty()) {
                sender.sendMessage("§6[登录备份]（登录时保存）");
                for (Map<String, Object> b : loginList) {
                    int bidi = ((Number) b.get("id")).intValue();
                    long st = b.get("save_time") != null
                            ? ((Number) b.get("save_time")).longValue() : 0;
                    String time = st > 0 ? sdf.format(new java.util.Date(st)) : "未知时间";
                    sender.sendMessage("§7#L" + bidi + " §f" + time + " §7: "
                            + getBackupItemPreview(bidi, "login"));
                }
            }

            // 自动备份
            if (!autoList.isEmpty()) {
                sender.sendMessage("§6[自动备份]（每小时 0/15/30/45 分准点保存）");
                for (Map<String, Object> b : autoList) {
                    int bidi = ((Number) b.get("id")).intValue();
                    long st = b.get("save_time") != null
                            ? ((Number) b.get("save_time")).longValue() : 0;
                    String time = st > 0 ? sdf.format(new java.util.Date(st)) : "未知时间";
                    sender.sendMessage("§7#A" + bidi + " §f" + time + " §7: "
                            + getBackupItemPreview(bidi, "auto"));
                }
            }

            sender.sendMessage("§7使用 §e/sdf1_login backup "
                    + (sender instanceof Player && targetPlayer == (Player) sender
                    ? "#编号" : targetName + " #编号")
                    + " §7（#L编号=登录备份, #A编号=自动备份）");
            return true;
        }

// ===== pw / password =====
        if (sub.equals("pw") || sub.equals("password")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            Player p2 = (Player) sender;

            if (args.length >= 3) {
                String oldPwd = args[1];
                String newPwd = args[2];
                if (!PasswordUtils.validate(newPwd)) {
                    p2.sendMessage(config.msg("password_format_error"));
                    return true;
                }
                // ★ 密码泄露强制改密：跳过旧密码验证（旧密码已泄露，不作验证依据）
                boolean forceByLeak = leakedPasswordUsers.contains(
                        p2.getName());
                String salt = (String) db.getField(
                        p2.getName(), "password_salt");
                String pwdResult;
                if (forceByLeak) {
                    pwdResult = "leak";
                } else {
                    String hash = PasswordUtils.hash(oldPwd, salt);
                    // ★ 同时校验真实密码 + 临时密码（临时密码不再受5分钟有效期限制）
                    pwdResult = db.checkPasswordForChange(
                            p2.getName(), hash);
                }
                if (pwdResult == null) {
                    p2.sendMessage(config.msg("password_wrong"));
                    return true;
                }
                boolean isTemp = "temp".equals(pwdResult);
                String oldHash = (String) db.getField(
                        p2.getName(), "password_hash");
                String newSalt = PasswordUtils.generateSalt();
                String newHash = PasswordUtils.hash(newPwd, newSalt);
                if (newHash.equals(oldHash)) {
                    p2.sendMessage(config.msg("password_same"));
                    return true;
                }
                recordPasswordChange(p2.getName(), oldHash, salt);
                db.setField(p2.getName(), "password_hash", newHash);
                db.setField(p2.getName(), "password_salt", newSalt);
                // ★ 同步密码到Web端（异步推送，不阻塞主线程）
                final Main self = this;
                Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                    webManager.pushWebLoginCredentials();
                });
                // ★ 无论用真实密码还是临时密码改密成功，都作废旧的临时密码
                db.clearTempPassword(p2.getName());
                needsPasswordChange.remove(p2.getName());
                boolean wasLeak = leakedPasswordUsers.remove(p2.getName());
                p2.sendMessage(config.msg("password_changed"));
                // ★ 改密成功：actionbar 提示1分钟保存账号密码
                showCredentialSaveReminder(p2, p2.getName(), newPwd);
                if (wasLeak) {
                    sendLeakEducation(p2);
                }
                if (isTemp) {
                    p2.sendMessage("§7(本次是用临时密码改的，临时密码已作废)");
                }

                return true;
            }

            if (args.length == 2) {
                // ★ 密码泄露强制改密：直接设置新密码（无需旧密码）
                if (leakedPasswordUsers.contains(p2.getName())) {
                    String newPwd = args[1];
                    if (!PasswordUtils.validate(newPwd)) {
                        p2.sendMessage(config.msg("password_format_error"));
                        return true;
                    }
                    String oldHash = (String) db.getField(
                            p2.getName(), "password_hash");
                    String oldSalt = (String) db.getField(
                            p2.getName(), "password_salt");
                    String newSalt = PasswordUtils.generateSalt();
                    String newHash = PasswordUtils.hash(newPwd, newSalt);
                    if (newHash.equals(oldHash)) {
                        p2.sendMessage(config.msg("password_same"));
                        return true;
                    }
                    recordPasswordChange(p2.getName(), oldHash, oldSalt);
                    db.setField(p2.getName(), "password_hash", newHash);
                    db.setField(p2.getName(), "password_salt", newSalt);
                    final Main self = this;
                    Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                        webManager.pushWebLoginCredentials();
                    });
                    db.clearTempPassword(p2.getName());
                    needsPasswordChange.remove(p2.getName());
                    leakedPasswordUsers.remove(p2.getName());
                    p2.sendMessage(config.msg("password_changed"));
                    showCredentialSaveReminder(p2, p2.getName(), newPwd);
                    sendLeakEducation(p2);
                    return true;
                }
                String oldPwd = args[1];
                String salt = (String) db.getField(
                        p2.getName(), "password_salt");
                String hash = PasswordUtils.hash(oldPwd, salt);
                // ★ 同时校验真实密码 + 临时密码（临时密码不再受5分钟有效期限制）
                String pwdResult = db.checkPasswordForChange(
                        p2.getName(), hash);
                if (pwdResult == null) {
                    p2.sendMessage(config.msg("password_wrong"));
                    return true;
                }
                chatInput.getState(p2).type =
                        ChatInputManager.InputType.CHANGE_PWD_STEP2;
                chatInput.getState(p2).ticketTitle =
                        pwdResult;
                p2.sendMessage("§e请输入新密码:");
                return true;
            }

            chatInput.getState(p2).type =
                    ChatInputManager.InputType.CHANGE_PWD_STEP1;
            p2.sendMessage("§e请输入当前密码:");
            return true;
        }

// ===== email =====
        if (sub.equals("email")) {
            // ★ 3.0 安全修复：邮箱绑定必须登录后才能执行（未登录越权绑邮箱 + 任意收件人 SMTP 滥发）
            if (sender instanceof Player && isFrozen((Player) sender)) {
                sender.sendMessage("§c§l[登录] §f你还未登录，无法使用该命令。请先使用 §e/l <密码> §f登录");
                return true;
            }
            // email reload —— 控制台/玩家均可执行，仅需isAdmin
            if (args.length >= 2
                    && args[1].equalsIgnoreCase("reload")) {
                if (!isAdmin(sender)) {
                    sender.sendMessage("§c权限不足，仅管理员可用");
                    return true;
                }
                config.reloadSmtp();
                sender.sendMessage("§a邮件配置已重载");
                sender.sendMessage("§7SMTP地址: "
                        + config.getSmtp("smtp地址"));
                sender.sendMessage("§7验证模式: "
                        + config.getEmailValidationMode());
                return true;
            }
            // 以下为玩家专属操作
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            Player p2 = (Player) sender;
            if (args.length >= 2) {
                String emailAddr = args[1];
                if (!emailAddr.contains("@")
                        || !emailAddr.contains(".")) {
                    p2.sendMessage("§c邮箱格式不正确");
                    return true;
                }
                // 邮箱后缀黑白名单校验
                if (!config.isEmailSuffixAllowed(emailAddr)) {
                    String mode = config.getEmailValidationMode();
                    if ("白名单".equals(mode)) {
                        p2.sendMessage("§c该邮箱后缀不在允许列表中");
                    } else if ("黑名单".equals(mode)) {
                        p2.sendMessage("§c该邮箱后缀被禁止使用");
                    }
                    String hint = config.getAllowedSuffixHint();
                    if (!hint.isEmpty()) p2.sendMessage(hint);
                    return true;
                }
                String oldEmail = (String) db.getField(
                        p2.getName(), "email");
                if (oldEmail != null && !oldEmail.isEmpty()) {
                    chatInput.getState(p2).type =
                            ChatInputManager.InputType.SET_EMAIL_VERIFY;
                    chatInput.getState(p2).targetPlayer = emailAddr;
                    chatInput.getState(p2).ticketTitle = "need_pwd";
                    p2.sendMessage("§e您已绑定邮箱: " + oldEmail);
                    p2.sendMessage("§e请输入登录密码以确认修改:");
                } else {
                    String code = String.valueOf(
                            (int) (Math.random() * 900000 + 100000));
                    chatInput.getState(p2).type =
                            ChatInputManager.InputType.SET_EMAIL_VERIFY;
                    chatInput.getState(p2).targetPlayer = emailAddr;
                    chatInput.getState(p2).ticketTitle = code;
                    final String to = emailAddr;
                    final String c = code;
                    final Player fp = p2;
                    Bukkit.getScheduler()
                            .runTaskAsynchronously(this,
                                    () -> {
                                        boolean sent =
                                                email.sendVerifyCode(to, c);
                                        Bukkit.getScheduler()
                                                .runTask(this, () -> {
                                                    if (sent) {
                                                        fp.sendMessage("§a验证码已发送到 " + to);
                                                        fp.sendMessage("§e输入6位验证码(0取消):");
                                                    } else {
                                                        fp.sendMessage("§c发送失败");
                                                    }
                                                });
                                    });
                }
            } else {
                chatInput.getState(p2).type =
                        ChatInputManager.InputType.SET_EMAIL;
                p2.sendMessage("§e请输入邮箱:");
            }
            return true;
        }

// ===== sign =====
        if (sub.equals("sign")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            dailySignWithReward((Player) sender);
            return true;
        }

// ===== reset =====
        if (sub.equals("reset")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            loginMgr.handleReset((Player) sender);
            return true;
        }

// ===== undo（密码撤销） =====
        if (sub.equals("undo")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("§c仅玩家可用");
                return true;
            }
            Player p2 = (Player) sender;
            PwdRollback rb = pwdRollback.get(p2.getName());
            if (rb == null) {
                p2.sendMessage("§c无可撤销记录");
                return true;
            }
            if (System.currentTimeMillis() - rb.time > 600000L) {
                pwdRollback.remove(p2.getName());
                p2.sendMessage("§c撤销已过期");
                return true;
            }
            db.setField(p2.getName(), "password_hash", rb.hash);
            db.setField(p2.getName(), "password_salt", rb.salt);
            pwdRollback.remove(p2.getName());
            p2.sendMessage("§a密码已撤销！");
            return true;
        }

            // radio子命令（控制台+玩家）
        // sdf1_login radio → 停止全服广播
        // sdf1_login radio reload → 重载
        // sdf1_login radio <歌名> → 全服播放
        // sdf1_login radio <歌名> <玩家名> → 指定玩家播放
        // sdf1_login radio <歌名> login → 推送给登录中玩家
        if (sub.equals("radio")) {
            if (args.length < 2) {
                // 无参数 = 停止
                radio.stopMainRadio();
                sender.sendMessage("§c全服广播已停止");
                return true;
            }
            String arg1 = args[1];

            // reload
            if (arg1.equalsIgnoreCase("reload")) {
                if (!isAdmin(sender)) {
                    sender.sendMessage("§c权限不足");
                    return true;
                }
                radio.reload();
                sender.sendMessage("§aRadio已重载");
                return true;
            }

            // radio <歌名> → 全服播放
            // radio <歌名> <玩家名> → 指定玩家
            // radio <歌名> login → 登录阶段播放
            String songName = arg1;

            if (args.length >= 3) {
                String target = args[2];

                if (target.equalsIgnoreCase("login")) {
                    if (radio.hasSong(songName)) {
                        radio.playToLoginPlayers(songName);
                        sender.sendMessage(
                                "§a已推送 §e" + songName
                                        + " §a给登录中玩家");
                    } else {
                        sender.sendMessage(
                                "§c未找到歌曲: " + songName);
                        return true;
                    }
                } else {
                    Player targetP =
                            Bukkit.getPlayer(target);
                    if (targetP != null
                            && targetP.isOnline()) {
                        if (radio.hasSong(songName)) {
                            radio.playToPlayer(
                                    targetP, songName);
                            sender.sendMessage(
                                    "§a已向 §e" + target
                                            + " §a播放 §e"
                                            + songName);
                            targetP.sendMessage(
                                    "§6§l[广播] §f正在播放: §e"
                                            + songName);
                        } else {
                            sender.sendMessage(
                                    "§c未找到歌曲: "
                                            + songName);
                        }
                    } else {
                        sender.sendMessage(
                                "§c玩家不在线: "
                                        + target);
                    }
                    return true;
                }
            } else {
                if (radio.hasSong(songName)) {
                    radio.playToAll(songName);
                    sender.sendMessage(
                            "§a全服播放: §e" + songName);
                } else {
                    sender.sendMessage(
                            "§c未找到歌曲: " + songName);
                }
                return true;
            }


        }



            // sign
            if (sub.equals("sign")) {
                if (!(sender instanceof Player)) {
                    sender.sendMessage("§c仅玩家可用");
                    return true;
                }
                if (dailySign((Player) sender))
                    playSuccessSound((Player) sender);
                else
                    ((Player) sender).sendMessage(
                            config.msg("checkin_already"));
                return true;
            }

            // reset
            if (sub.equals("reset")) {
                if (!(sender instanceof Player)) {
                    sender.sendMessage("§c仅玩家可用");
                    return true;
                }
                loginMgr.handleReset(
                        (Player) sender);
                return true;
            }

            // undo
            if (sub.equals("undo")) {
                if (!(sender instanceof Player)) {
                    sender.sendMessage("§c仅玩家可用");
                    return true;
                }
                Player p2 = (Player) sender;
                PwdRollback rb =
                        pwdRollback.get(p2.getName());
                if (rb == null) {
                    p2.sendMessage("§c无可撤销记录");
                    return true;
                }
                if (System.currentTimeMillis() - rb.time
                        > 600000L) {
                    pwdRollback.remove(p2.getName());
                    p2.sendMessage("§c撤销已过期");
                    return true;
                }
                db.setField(p2.getName(),
                        "password_hash", rb.hash);
                db.setField(p2.getName(),
                        "password_salt", rb.salt);
                pwdRollback.remove(p2.getName());
                p2.sendMessage("§a密码已撤销！");
                return true;
            }

            // take
            if (sub.equals("take")) {
                if (!isAdmin(sender)) {
                    sender.sendMessage("§c权限不足");
                    return true;
                }
                if (args.length < 3) {
                    sender.sendMessage(
                            "§e用法: /sdf1_login take <玩家> <积分>");
                    return true;
                }
                int amount;
                try {
                    amount = Integer.parseInt(args[2]);
                } catch (NumberFormatException ex) {
                    sender.sendMessage("§c无效数字");
                    return true;
                }
                if (!db.deductPoints(args[1], amount)) {
                    sender.sendMessage("§c积分不足");
                    return true;
                }
                sender.sendMessage("§a已扣除 " + args[1]
                        + " " + amount + " 积分");
                return true;
            }


            // give - 手动发放雪球菜单
            if (sub.equals("give")) {
                if (args.length < 2) {
                    sender.sendMessage(
                            "§e用法: /sdf1_login give <玩家名>");
                    return true;
                }
                Player tp = Bukkit.getPlayer(
                        args[1]);
                if (tp == null || !tp.isOnline()) {
                    sender.sendMessage(
                            "§c玩家不在线: "
                                    + args[1]);
                    return true;
                }
                forceGiveMenuSnowball(tp);
                tp.sendMessage(
                        "§a管理员已为您发放菜单雪球");
                sender.sendMessage(
                        "§a已发放雪球菜单给 "
                                + args[1]);
                return true;
            }

            // shopadd
            if (sub.equals("shopadd")) {
                if (!isAdmin(sender)) {
                    sender.sendMessage("§c权限不足");
                    return true;
                }
                if (args.length < 4) {
                    sender.sendMessage(
                            "§e用法: /sdf1_login shopadd <名称> <价格> <命令>");
                    return true;
                }
                String shopName = args[1];
                int price;
                try {
                    price = Integer.parseInt(args[2]);
                } catch (NumberFormatException ex) {
                    sender.sendMessage("§c无效数字");
                    return true;
                }
                String shopCmd = args[3];
                points.addItem(shopName, price, shopCmd);
                sender.sendMessage("§a已添加商品: "
                        + shopName + " (" + price
                        + "积分)");
                return true;
            }

            // shopdel
            if (sub.equals("shopdel")) {
                if (!isAdmin(sender)) {
                    sender.sendMessage("§c权限不足");
                    return true;
                }
                if (args.length < 2) {
                    sender.sendMessage(
                            "§e用法: /sdf1_login shopdel <序号>");
                    return true;
                }
                try {
                    int idx = Integer.parseInt(args[1]);
                    points.removeItem(idx);
                    sender.sendMessage("§a已删除商品 #" + idx);
                } catch (NumberFormatException ex) {
                    sender.sendMessage("§c无效数字");
                }
                return true;
            }

            // get
            if (sub.equals("get")) {
                String target;
                boolean isSelf = false;
                if (sender instanceof Player) {
                    Player p = (Player) sender;
                    if (args.length < 2) {
                        target = p.getName();
                        isSelf = true;
                    } else {
                        if (!isAdmin(sender)) {
                            sender.sendMessage("§c权限不足");
                            return true;
                        }
                        target = args[1];
                    }
                } else {
                    // 控制台必须携带玩家名
                    if (args.length < 2) {
                        sender.sendMessage("§e用法: /sdf1_login get <玩家>");
                        return true;
                    }
                    target = args[1];
                }
                Map<String, Object> user = db.getUser(target);
                if (user.isEmpty()) {
                    sender.sendMessage("§c玩家 " + target + " 不存在");
                    return true;
                }
                if (isSelf)
                    sender.sendMessage("§e=== 我的账号 ===");
                else
                    sender.sendMessage("§e=== " + target + " 的账号 ===");
                sender.sendMessage("§7玩家名: §e" + target);
                sender.sendMessage("§7邮箱: §e" + user.getOrDefault("email", "无"));
                Object regTime = user.get("register_time");
                if (regTime instanceof Number) {
                    // ★ 第十一批：秒/毫秒混存归一化
                    long rt = DurationParser.toMs(
                            ((Number) regTime).longValue());
                    if (rt > 0) {
                        String date = new java.text.SimpleDateFormat(
                                "yyyy-MM-dd HH:mm")
                                .format(new java.util.Date(rt));
                        sender.sendMessage("§7注册时间: §e" + date);
                    }
                }
                sender.sendMessage("§7积分: §e" + user.getOrDefault("points", 0));
                sender.sendMessage("§7签到天数: §e" + user.getOrDefault("total_checkin_days", 0));
                sender.sendMessage("§7邀请码: §e" + user.getOrDefault("invite_code", "无"));
                // 同IP账号列表（仅管理员可见）
                if (!isSelf && isAdmin(sender)) {
                    String ip = (String) user.get("ip_address");
                    if (ip != null && !ip.isEmpty() && ipGroup != null) {
                        List<String> sameIpAccounts = ipGroup.getAccounts(ip);
                        if (sameIpAccounts.size() > 1) {
                            StringBuilder sb = new StringBuilder("§7同IP下账号: §e");
                            for (String a : sameIpAccounts) {
                                if (!a.equals(target))
                                    sb.append(a).append(" ");
                            }
                            sender.sendMessage(sb.toString());
                        }
                    }
                }
                return true;
            }


            // kick (挂机)
            if (sub.equals("kick")) {
                if (!isAdmin(sender)) {
                    sender.sendMessage("§c权限不足");
                    return true;
                }
                if (args.length < 2) {
                    sender.sendMessage(
                            "§e用法: /sdf1_login kick <开关> [分钟]");
                    return true;
                }
                String mode = args[1].toLowerCase();
                if (mode.equals("on")
                        || mode.equals("开")
                        || mode.equals("启用")) {
                    config.afkEnabled = true;
                    if (args.length >= 3) {
                        try {
                            config.afkTimeout =
                                    Integer.parseInt(
                                            args[2]) * 60;
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    config.saveSettings();
                    int minutes =
                            config.afkTimeout / 60;
                    sender.sendMessage(
                            "§a挂机踢出已开启，超时: "
                                    + minutes + " 分钟");
                } else if (mode.equals("off")
                        || mode.equals("关")
                        || mode.equals("停用")) {
                    config.afkEnabled = false;
                    config.saveSettings();
                    sender.sendMessage(
                            "§c挂机踢出已关闭");
                } else {
                    sender.sendMessage(
                            "§c无效参数 on/off");
                }
                return true;
            }

            // add
            if (sub.equals("add")) {
                if (!isAdmin(sender)) {
                    sender.sendMessage("§c权限不足");
                    return true;
                }
                if (args.length < 3) {
                    sender.sendMessage(
                            "§e用法: /sdf1_login add <玩家> <积分>");
                    return true;
                }
                int amount;
                try {
                    amount = Integer.parseInt(args[2]);
                } catch (NumberFormatException ex) {
                    sender.sendMessage("§c无效数字");
                    return true;
                }
                db.addPoints(args[1], amount);
                sender.sendMessage("§a已为 " + args[1]
                        + " 增加 " + amount + " 积分");
                return true;
            }

            // ticket
            if (sub.equals("ticket")
                    || sub.equals("工单")) {
                if (!(sender instanceof Player)) {
                    sender.sendMessage("§c仅玩家可用");
                    return true;
                }
                ticket.openMain((Player) sender);
                return true;
            }

            sender.sendMessage("§c未知参数");
            return true;
    }
    /**
     * 供SDF1反射调用的CDK兑换
     * 返回: "success:金额:余额前:余额后"
     *       或 "fail:原因"
     */
    public String redeemBondForExternal(
            String playerName, String code) {
        if (cdkManager == null)
            return "fail:CDK未初始化";
        String res = cdkManager.redeem(code, playerName);
        // ★ 第31批（#202）：web通信关闭时本地未匹配 → 直接返回，
        //   不再让外部（sdf1）进入「正在查询远程验证」流程干等45秒
        if ("fail:not_found".equals(res)
                && webManager != null
                && !webManager.isEnabled()) {
            return "fail:web_disabled";
        }
        return res;
    }
    // 旧的（可能缺失或拼写错误）
    public SalesStatsManager getSalesStats() {
        return salesStats;
    }

    /**
     * 是否是垃圾站展示物品（带ID lore）
     */
    private boolean isTrashDisplayItem(
            ItemStack item) {
        if (item == null
                || item.getType()
                == Material.AIR)
            return false;
        if (!item.hasItemMeta())
            return false;
        ItemMeta im = item.getItemMeta();
        if (im == null || !im.hasLore())
            return false;
        List<String> lore = im.getLore();
        if (lore == null || lore.isEmpty())
            return false;
        return lore.get(0)
                .startsWith("§7ID: #");
    }

    private void sendChatHelp(Player p) {
        p.sendMessage(
                "§e§l======== 聊天过滤帮助 ==========");
        p.sendMessage("§e/chat reload §7- 重载配置");
        p.sendMessage("§e/chat 开/关 §7- 开启/关闭聊天过滤");
        p.sendMessage("§e/chat add <URL> §7- 添加白名单URL");
        p.sendMessage("§e/chat remove <URL> §7- 移除白名单URL");
        p.sendMessage("§e/chat addplayer <玩家> §7- 添加白名单玩家");
        p.sendMessage("§e/chat takeplayer <玩家> §7- 移除白名单玩家");
        p.sendMessage("§e/chat unmute <玩家> §7- 解禁玩家");
        p.sendMessage("§e/chat reset <玩家> §7- 重置违规记录");
        p.sendMessage("§e/chat addsw <敏感词> §7- 添加敏感词");
        p.sendMessage("§e/chat removesw <敏感词> §7- 移除敏感词");
        p.sendMessage(
                "§e§l==================================");
    }

    private int findEmptySlot(Inventory inv) {
        for (int i = 0; i < 49; i++) {
            ItemStack item = inv.getItem(i);
            if (item == null
                    || item.getType()
                    == Material.AIR)
                return i;
        }
        return -1;
    }

    // ===== TabComplete =====
    @Override
    public List<String> onTabComplete(
            CommandSender sender, Command cmd,
            String label, String[] args) {
        List<String> list = new ArrayList<>();
        // ★ /2fa 二次验证子命令补全（code/remove 第二层是动态码，不补全）
        if (cmd.getName().equalsIgnoreCase("2fa")) {
            if (args.length == 1) {
                return filterTab(Arrays.asList(
                        "add", "code", "remove", "解绑", "help"),
                        args[0]);
            }
            return list;
        }
        // ★ /banget 点名查询封禁：第一层 user/ip 提示
        if (cmd.getName().equalsIgnoreCase("banget")) {
            if (args.length == 1) {
                return filterTab(Arrays.asList("user", "ip"), args[0]);
            }
            return list;
        }
        // ★ /pvp Tab补全（全局唯一处，setupPVPTab 已删，后续只更新这里）：
        //   第1层 = 全部子命令（join/arena/j + custom/private 等新板块 + 旧 create/stats/... 保留）；
        //   第2层按子命令分流：join/arena/j → 模式；custom → 菜单按钮命令；
        //   stats → 在线玩家；delete/on/off/tempban → 区域名；leave/exit/test/equip/adjust → see。
        if (cmd.getName().equalsIgnoreCase("pvp")) {
            // ★ 2026-12-04 Linux CLI 风格补全：子命令可带 --/- 打头（--join ≡ join），
            //   补全建议与用户输入同风格（输 -- 给 -- 前缀建议，输 - 给 - 前缀建议）。
            String sub0 = args[0].toLowerCase();
            while (sub0.startsWith("--")) sub0 = sub0.substring(2);
            while (sub0.startsWith("-")) sub0 = sub0.substring(1);
            if (args.length == 1) {
                return pvpTabDashed(Arrays.asList(
                        "join", "arena", "j", "custom", "c", "password", "ps", "room",
                        "welcome", "we",
                        "create", "stats", "list", "delete",
                        "tool", "on", "off", "tempban",
                        "leave", "le", "exit", "test", "equip",
                        "give", "version", "v", "list", "ls",
                        "adjust", "see", "quikstart"), args[0]);
            }
            // 各级 args 里的子命令也可能带杠（/pvp join --custom）：统一剥杠再比对
            String a1 = dashStrip(args[1]);
            if (args.length == 2 && (sub0.equals("join") || sub0.equals("arena")
                    || sub0.equals("j"))) {
                return pvpTabDashed(Arrays.asList(
                        "custom", "c", "default", "d", "private", "pre",
                        "public", "pub", "password", "ps", "room"), args[1]);
            }
            // ★ QuickStart 模板名补全：/pvp quikstart <Tab>（动态扫描pvp目录）
            if (args.length == 2 && sub0.equals("quikstart")) {
                return pvpTabDashed(scanQuickStartTemplates(), args[1]);
            }
            // ★ 第123批问题1：/pvp join custom <房间类型>（传参即定初始类型，默认公开）
            if (args.length == 3 && (sub0.equals("join") || sub0.equals("arena")
                    || sub0.equals("j"))
                    && (a1.equalsIgnoreCase("custom") || a1.equalsIgnoreCase("c"))) {
                // ★ 2026-12-04：单指令旗标也参与补全（--start= --seed= … --type= 等，参数不分前后顺序）
                List<String> flags = new ArrayList<>(Arrays.asList("public", "pub", "private", "pre"));
                flags.add("--type="); flags.add("--start="); flags.add("--seed="); flags.add("--tool=");
                flags.add("--item="); flags.add("--iteam="); flags.add("--block="); flags.add("--card="); flags.add("--air=");
                flags.add("--kill="); flags.add("--spell="); flags.add("--enchant=");
                return pvpTabDashed(flags, args[2]);
            }
            // ★ 第123批问题1：/pvp join password <密码> [model]
            if ((sub0.equals("join") || sub0.equals("arena") || sub0.equals("j"))
                    && (a1.equalsIgnoreCase("password") || a1.equalsIgnoreCase("ps"))) {
                if (args.length == 3) {
                    // 密码为自由文本，空串时给个占位提示即可（非空前缀不匹配时自然无补全）
                    return args[2].isEmpty()
                            ? Arrays.asList("<密码>") : list;
                }
                if (args.length == 4) {
                    return pvpTabDashed(Arrays.asList("default", "d", "custom", "c"), args[3]);
                }
            }
            // ★ 第125批：/pvp room <子命令> 补全（start|s / remove|rm / accept|apt / deny|dy / give / edit）
            if (sub0.equals("room") && args.length == 2) {
                return pvpTabDashed(Arrays.asList(
                        "start", "s", "remove", "rm", "accept", "apt", "deny", "dy", "give", "edit"), args[1]);
            }
            // /pvp room remove <目标>：--all/* 全队协商；!开头=例外名单
            if (sub0.equals("room") && args.length >= 3
                    && (dashStrip(args[1]).equalsIgnoreCase("remove")
                        || dashStrip(args[1]).equalsIgnoreCase("rm"))) {
                if (args.length == 3) {
                    return pvpTabDashed(Arrays.asList("--all", "*", "!玩家名"), args[2]);
                }
                if (args.length == 4 && dashStrip(args[2]).startsWith("!")) {
                    return pvpTabDashed(Arrays.asList("--force", "f"), args[3]);
                }
            }
            // ★ 第125批订正6：/pvp welcome|we <玩家> → 在线玩家名补全
            if (args.length == 2 && (dashStrip(args[0]).equalsIgnoreCase("welcome")
                    || dashStrip(args[0]).equalsIgnoreCase("we"))) {
                List<String> online = new ArrayList<>();
                for (Player op : Bukkit.getOnlinePlayers()) online.add(op.getName());
                return filterTab(online, args[1]);
            }
            // ★ 第125批：/pvp give <玩家> → 在线玩家名补全
            if (sub0.equals("give") && args.length == 2) {
                List<String> online = new ArrayList<>();
                for (Player op : Bukkit.getOnlinePlayers()) online.add(op.getName());
                return filterTab(online, args[1]);
            }
            // ★ 第125批订正11：/pvp room give <玩家> → 在线玩家名补全
            if (sub0.equals("room") && args.length >= 3
                    && dashStrip(args[1]).equalsIgnoreCase("give")) {
                List<String> online = new ArrayList<>();
                for (Player op : Bukkit.getOnlinePlayers()) online.add(op.getName());
                return filterTab(online, args[2]);
            }
            // /pvp custom <子命令>：菜单按钮命令的补全
            if (sub0.equals("custom") || sub0.equals("c")) {
                if (args.length == 2) {
                    return pvpTabDashed(Arrays.asList("set", "reset", "start"), args[1]);
                }
                if (args.length == 3 && args[1].equalsIgnoreCase("set")) {
                    // ★ 第123批问题1：补上 room（房间类型）选项 + 2026-12-04 seed
                    return pvpTabDashed(Arrays.asList(
                            "force", "items", "kills", "build", "shield", "bare", "room", "seed"), args[2]);
                }
                // ★ 第123批问题1：shield 三态专用值
                if (args.length == 4 && args[1].equalsIgnoreCase("set")
                        && args[2].equalsIgnoreCase("shield")) {
                    return filterTab(Arrays.asList("关", "自由", "开"), args[3]);
                }
                // ★ 2026-12-04 seed 专用值：数字或「随机」
                if (args.length == 4 && args[1].equalsIgnoreCase("set")
                        && args[2].equalsIgnoreCase("seed")) {
                    return filterTab(Arrays.asList("随机"), args[3]);
                }
                // ★ 第123批问题1：room 房间类型专用值
                if (args.length == 4 && args[1].equalsIgnoreCase("set")
                        && args[2].equalsIgnoreCase("room")) {
                    return filterTab(Arrays.asList("公开", "私人"), args[3]);
                }
                if (args.length == 4 && args[1].equalsIgnoreCase("set")
                        && !args[2].equalsIgnoreCase("kills")) {
                    return filterTab(Arrays.asList("是", "否"), args[3]);
                }
                if (args.length == 4 && args[1].equalsIgnoreCase("set")
                        && args[2].equalsIgnoreCase("kills")) {
                    return filterTab(Arrays.asList("2", "3", "5", "10"), args[3]);
                }
            }
            // /pvp stats <玩家名>
            if (args.length == 2 && sub0.equals("stats")) {
                List<String> online = new ArrayList<>();
                for (Player pp : Bukkit.getOnlinePlayers()) {
                    if (pp.getName().toLowerCase().startsWith(args[1].toLowerCase())) {
                        online.add(pp.getName());
                    }
                }
                return filterTab(online, args[1]);
            }
            // /pvp delete|on|off|tempban <区域名>
            if (args.length == 2 && (sub0.equals("delete") || sub0.equals("on")
                    || sub0.equals("off") || sub0.equals("tempban"))) {
                List<String> regions = new ArrayList<>();
                for (String rn : pvpManager.getRegionNames()) {
                    if (rn.toLowerCase().startsWith(args[1].toLowerCase())) {
                        regions.add(rn);
                    }
                }
                return filterTab(regions, args[1]);
            }
            // /pvp leave|le|exit|test|equip|adjust see|room —— 观赛/房间离场
            if (args.length == 2 && (sub0.equals("leave") || sub0.equals("le") || sub0.equals("exit")
                    || sub0.equals("test") || sub0.equals("equip") || sub0.equals("adjust"))) {
                if ("see".startsWith(args[1].toLowerCase())) {
                    list.add("see");
                }
                if ("room".startsWith(args[1].toLowerCase())) {
                    list.add("room");
                }
                return list;
            }
            return list;
        }
        // ★ /tpahere Tab补全：第2层 = 在线玩家名（私人房间房主邀请用）
        if (cmd.getName().equalsIgnoreCase("tpahere") && args.length == 1) {
            List<String> online = new ArrayList<>();
            for (Player pl : Bukkit.getOnlinePlayers()) online.add(pl.getName());
            return filterTab(online, args[0]);
        }
        if (cmd.getName().equalsIgnoreCase(
                "sdf1_login")
                && args.length == 1) {
            if (isAdmin(sender)) {
                list.addAll(Arrays.asList(
                        "reload", "pw", "email",
                        "sign", "reset", "undo",
                        "get", "del", "set",
                        "take", "add", "kick",
                        "ticket", "oa", "stop",
                        "shopadd", "shopdel", "back", "radio", "back", "shop",
                        "update", "updateall", "menu"));
            } else {
                list.addAll(Arrays.asList(
                        "pw", "email", "sign",
                        "reset", "undo",
                        "ticket", "oa", "stop"));
            }
        }
        // ★ menu reload Tab补全
        if (cmd.getName().equalsIgnoreCase("sdf1_login")
                && args.length == 2
                && args[0].equalsIgnoreCase("menu")) {
            if (isAdmin(sender)) {
                list.add("reload");
            }
        }
        // 独立 /update 命令无子命令
        if (cmd.getName().equalsIgnoreCase("update")) {
            return list;
        }
        if (cmd.getName().equalsIgnoreCase("protect")
                || cmd.getName().equals("区域保护")) {

            String sub = args.length > 0 ? args[0].toLowerCase() : "";

            // ===== 第一层：子命令 =====
            if (args.length == 1) {
                List<String> opts = Arrays.asList(
                        "工具", "创建", "列表", "重载", "删除",
                        "add", "remove",
                        "additem", "removeitem",
                        "on", "off", "tempon",
                        "expand", "contraction",
                        "accept", "deny",
                        "list", "listitem",
                        "addname", "removename", "listname",
                        "addwhite", "removewhite", "listwhite",
                        "settp", "setwarp", "tp", "warp",
                        "setowner", "addvisitor", "removevisitor", "listvisitors", "transfer",
                        "info", "shop",
                        "cli", "menu", "菜单",
                        "取消删除", "canceldelete",
                        "removemember", "addmember",
                        "config", "配置",
                        "delete", "create", "reload");
                return filterTab(opts, args[0]);
            }

            // ===== 第二层 =====
            if (args.length == 2) {
                // groupadd/groupdel: 第二层是用户组名
                if (sub.equals("groupadd") || sub.equals("groupdel")
                        || sub.equals("addmember") || sub.equals("removemember")) {
                    return filterTab(areaProtection.getUserGroupNames(), args[1]);
                }
                // add/remove: 区域名 + global + 在线玩家
                if (sub.equals("add") || sub.equals("remove")) {
                    List<String> all = new ArrayList<>();
                    all.add("global");
                    all.addAll(areaProtection.getAreaNames());
                    for (Player pl : Bukkit.getOnlinePlayers())
                        all.add(pl.getName());
                    return filterTab(all, args[1]);
                }
                // additem/removeitem: 区域名 + global
                if (sub.equals("additem") || sub.equals("removeitem")) {
                    List<String> all = new ArrayList<>();
                    all.add("global");
                    all.addAll(areaProtection.getAreaNames());
                    return filterTab(all, args[1]);
                }
                // list/listitem: 区域名
                if (sub.equals("list") || sub.equals("listitem")) {
                    return filterTab(
                            new ArrayList<>(areaProtection.getAreaNames()),
                            args[1]);
                }
                // expand/contraction: 数字
                if (sub.equals("expand") || sub.equals("contraction")) {
                    return Arrays.asList("1", "3", "5", "10", "20", "50");
                }
                // accept/deny: 待审批的领地名或申请人
                if (sub.equals("accept") || sub.equals("deny")) {
                    return filterTab(areaProtection.getPendingApprovalTargets(), args[1]);
                }
                // 创建/删除: 区域名
                if (sub.equals("创建") || sub.equals("delete")) {
                    return filterTab(
                            new ArrayList<>(areaProtection.getAreaNames()),
                            args[1]);
                }
                // ★ 删除也支持中文
                if (sub.equals("删除")) {
                    return filterTab(
                            new ArrayList<>(areaProtection.getAreaNames()),
                            args[1]);
                }
                // addname/removename/listname: 区域名
                if (sub.equals("addname") || sub.equals("removename")
                        || sub.equals("listname")) {
                    return filterTab(
                            new ArrayList<>(areaProtection.getAreaNames()),
                            args[1]);
                }
                // addwhite/removewhite/listwhite: 区域名
                if (sub.equals("addwhite") || sub.equals("removewhite")
                        || sub.equals("listwhite")) {
                    return filterTab(
                            new ArrayList<>(areaProtection.getAreaNames()),
                            args[1]);
                }
                // ★ settp/setwarp/tp/warp: 区域名
                if (sub.equals("settp") || sub.equals("setwarp")
                        || sub.equals("tp") || sub.equals("warp")) {
                    return filterTab(
                            new ArrayList<>(areaProtection.getAreaNames()),
                            args[1]);
                }
                // ★ setowner: 区域名
                if (sub.equals("setowner") || sub.equals("transfer")) {
                    return filterTab(
                            new ArrayList<>(areaProtection.getAreaNames()),
                            args[1]);
                }
                // ★ addvisitor/removevisitor/listvisitors/removemember/addmember: 区域名
                if (sub.equals("addvisitor") || sub.equals("removevisitor")
                        || sub.equals("listvisitors") || sub.equals("removemember")
                        || sub.equals("addmember")) {
                    return filterTab(
                            new ArrayList<>(areaProtection.getAreaNames()),
                            args[1]);
                }
                // ★ cli: 子命令
                if (sub.equals("cli")) {
                    return filterTab(
                            Arrays.asList("menu", "lands", "manage", "members", "visitorperm", "toggle", "create", "config",
                                    "memberperm", "playerperm", "toggleplayerperm", "clearplayerperm"),
                            args[1]);
                }
            }

            // ===== 第三层 =====
            if (args.length == 3) {
                // groupadd/groupdel: 第三层是在线玩家名
                if (sub.equals("groupadd") || sub.equals("groupdel")
                        || sub.equals("addmember") || sub.equals("removemember")) {
                    List<String> players = new ArrayList<>();
                    for (Player pl : Bukkit.getOnlinePlayers())
                        players.add(pl.getName());
                    return filterTab(players, args[2]);
                }
                // add/remove: 第三层是玩家名
                if (sub.equals("add") || sub.equals("remove")) {
                    List<String> players = new ArrayList<>();
                    for (Player pl : Bukkit.getOnlinePlayers())
                        players.add(pl.getName());
                    return filterTab(players, args[2]);
                }
                // additem/removeitem: 第三层是物品ID
                if (sub.equals("additem") || sub.equals("removeitem")) {
                    List<String> items = Arrays.asList(
                            "TNT", "BROWN_MUSHROOM", "RED_MUSHROOM",
                            "MUSHROOM_STEW", "POISONOUS_POTATO",
                            "SPIDER_EYE", "POTION", "SPLASH_POTION",
                            "OMINOUS_BOTTLE", "ENDER_PEARL",
                            "BOW", "CROSSBOW", "ARROW",
                            "FLINT_AND_STEEL");
                    return filterTab(items, args[2]);
                }
                // addname/removename: 第三层是生物名字（自由输入）
                if (sub.equals("addname") || sub.equals("removename")) {
                    return null;
                }
                // addwhite/removewhite: 第三层是玩家名
                if (sub.equals("addwhite") || sub.equals("removewhite")) {
                    List<String> players = new ArrayList<>();
                    for (Player pl : Bukkit.getOnlinePlayers())
                        players.add(pl.getName());
                    return filterTab(players, args[2]);
                }
                // ★ setowner: 第三层是玩家名
                if (sub.equals("setowner")) {
                    List<String> players = new ArrayList<>();
                    for (Player pl : Bukkit.getOnlinePlayers())
                        players.add(pl.getName());
                    return filterTab(players, args[2]);
                }
                // ★ addvisitor/removevisitor: 第三层是玩家名
                if (sub.equals("addvisitor") || sub.equals("removevisitor")) {
                    List<String> players = new ArrayList<>();
                    for (Player pl : Bukkit.getOnlinePlayers())
                        players.add(pl.getName());
                    return filterTab(players, args[2]);
                }
                // ★ removemember/addmember: 第三层是玩家名
                if (sub.equals("removemember") || sub.equals("addmember")) {
                    List<String> players = new ArrayList<>();
                    for (Player pl : Bukkit.getOnlinePlayers())
                        players.add(pl.getName());
                    return filterTab(players, args[2]);
                }
                // ★ config: 第三层是配置key
                if (sub.equals("config")) {
                    return filterTab(
                            Arrays.asList("create_price", "max_lands", "default_height", "peace_duration", "refund_ratio",
                "max_free_area", "max_land_side"),
                            args[2]);
                }
                // ★ cli manage/members/visitorperm/toggle/memberperm/playerperm/toggleplayerperm/clearplayerperm: 第三层是领地名
                if (sub.equals("cli")) {
                    String action = args[1].toLowerCase();
                    if (action.equals("manage") || action.equals("members")
                            || action.equals("visitorperm") || action.equals("toggle")
                            || action.equals("memberperm") || action.equals("playerperm")
                            || action.equals("toggleplayerperm") || action.equals("clearplayerperm")) {
                        return filterTab(
                                new ArrayList<>(areaProtection.getAreaNames()),
                                args[2]);
                    }
                }
            }

            // ★ 第四层：cli toggle需要权限key，cli manage/members/visitorperm/memberperm需要页码
            // playerperm/toggleplayerperm需要玩家名，clearplayerperm需要玩家名
            if (args.length == 4) {
                if (sub.equals("cli")) {
                    String action = args[1].toLowerCase();
                    if (action.equals("toggle")) {
                        // toggle: 第四层是权限key
                        return filterTab(Arrays.asList(
                                "move", "block_place", "block_break", "pvp", "mount",
                                "ender_pearl", "thrown_projectiles", "raid", "bow", "potion",
                                "fire", "fire_spread", "pickup", "drop", "explosion",
                                "fall_damage", "hunger", "all_damage", "all_effects",
                                "item_frame", "redstone", "door", "audio", "lead",
                                "crop_harvest", "wool_shear", "animal_feed", "glowing", "peace_mode",
                                "spawn_egg", "wax", "villager_trade"),
                                args[3]);
                    }
                    if (action.equals("manage") || action.equals("members")
                            || action.equals("visitorperm") || action.equals("memberperm")) {
                        // 页码
                        return Arrays.asList("1", "2", "3", "4", "5");
                    }
                    if (action.equals("playerperm") || action.equals("clearplayerperm")) {
                        // 玩家名
                        List<String> players = new ArrayList<>();
                        for (Player pl : Bukkit.getOnlinePlayers())
                            players.add(pl.getName());
                        return filterTab(players, args[3]);
                    }
                    if (action.equals("toggleplayerperm")) {
                        // 玩家名
                        List<String> players = new ArrayList<>();
                        for (Player pl : Bukkit.getOnlinePlayers())
                            players.add(pl.getName());
                        return filterTab(players, args[3]);
                    }
                }
            }

            // ★ 第五层：cli toggleplayerperm需要权限key
            if (args.length == 5) {
                if (sub.equals("cli")) {
                    String action = args[1].toLowerCase();
                    if (action.equals("toggleplayerperm")) {
                        // 权限key
                        return filterTab(Arrays.asList(
                                "denyMove", "denyBlockPlace", "denyBlockBreak", "denyEntityInteract", "denyPVP", "denyMount",
                                "denyEnderPearl", "denyThrownProjectiles", "denyRaid", "denyBow", "denyPotion",
                                "denyFire", "denyFireSpread", "denyPickup", "denyDrop", "denyExplosion",
                                "denyFallDamage", "denyHunger", "denyAllDamage", "denyAllEffects",
                                "denyItemFrame", "denyRedstoneInteraction", "denyDoorInteraction", "denyNoteblockJukebox",
                                "denyLead", "denyCropHarvest", "denyWoolShear", "denyAnimalFeeding", "denyGlowing", "peaceMode",
                                "denySpawnEgg", "denyWax", "denyVillagerTrade",
                                "denyHoeFarmland", "denyShovelPath", "denyAxeStrip"),
                                args[4]);
                    }
                }
            }

            return null;
        }


        if (cmd.getName().equalsIgnoreCase("chat")
                && args.length == 1
                && isAdmin(sender)) {
            list.addAll(Arrays.asList(
                    "reload", "add", "remove",
                    "addplayer", "takeplayer",
                    "mute", "unmute", "reset"));
        }
        if (cmd.getName().equalsIgnoreCase("cypay")) {
            return cypayCommand.onTabComplete(sender, cmd, label, args);
        }

        // ★ Home传送点命令 - Tab补全
        if (cmd.getName().equalsIgnoreCase("sethome")
                || cmd.getName().equalsIgnoreCase("delhome")
                || cmd.getName().equalsIgnoreCase("home")
                || cmd.getName().equalsIgnoreCase("homes")) {
            if (sender instanceof Player && homeMgr != null) {
                return homeMgr.onTabComplete(sender, cmd, label, args);
            }
        }

        // ★ 传送系统命令 - Tab补全
        if (cmd.getName().equalsIgnoreCase("tpa")
                || cmd.getName().equalsIgnoreCase("tpaccept")
                || cmd.getName().equalsIgnoreCase("tpdeny")
                || cmd.getName().equalsIgnoreCase("tpahere")
                || cmd.getName().equalsIgnoreCase("tpaall")
                || cmd.getName().equalsIgnoreCase("tpacancel")
                || cmd.getName().equalsIgnoreCase("tpauto")) {
            if (args.length == 1) {
                if (sender instanceof Player && teleportMgr != null) {
                    String cmdName = cmd.getName().toLowerCase();
                    // tpa/tpahere: 显示在线玩家名
                    if (cmdName.equals("tpa") || cmdName.equals("tpahere")) {
                        for (Player p : Bukkit.getOnlinePlayers()) {
                            list.add(p.getName());
                        }
                    }
                    // tpaccept/tpdeny: 显示待处理请求的发送者名
                    else if (cmdName.equals("tpaccept") || cmdName.equals("tpdeny")) {
                        Set<String> senders = teleportMgr.getIncomingSenders(((Player) sender).getName());
                        for (String s : senders) {
                            list.add(s);
                        }
                        // 如果没有待处理请求，fallback到在线玩家
                        if (list.isEmpty()) {
                            for (Player p : Bukkit.getOnlinePlayers()) {
                                list.add(p.getName());
                            }
                        }
                    }
                    // tpacancel/tpauto/tpaall: 无参数补全
                }
            }
            return list;
        }

        return list;
    }

}

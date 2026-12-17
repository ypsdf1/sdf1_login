package Sdf1_login;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.scoreboard.*;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;
import org.bukkit.util.io.BukkitObjectInputStream;
import org.bukkit.util.io.BukkitObjectOutputStream;

import org.bukkit.entity.Egg;
import org.bukkit.entity.Entity;
import org.bukkit.entity.SmallFireball;
import org.bukkit.entity.Arrow;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * PVP竞技场管理器 - 独立世界模式（完整主世界地形）
 *
 * 流程（修正后）：
 * 1. 玩家传送进入PVP世界（/pvp join）
 * 2. 标记状态，先打开装备选择GUI（玩家仍持有原背包）
 * 3. 玩家确认装备选择 / 一键全套
 * 4. ★ 此时才：备份原背包 → 清空 → 发放PVP装备
 * 5. 战斗阶段（死亡/击杀）
 * 6. 退场（任何方式离开PVP世界）：
 *    - 立即回收PVP装备
 *    - 还原入场时的背包数据
 *    - 从竞技场状态移除
 *
 * 退场触发条件：
 * - /pvp leave 命令
 * - 传送到其他世界（PlayerChangedWorldEvent）
 * - 死亡（PlayerDeathEvent）→ 复活后立即还原并传走
 * - 掉线/被踢（PlayerQuitEvent）→ 标记待还原，下次上线时处理
 */
public class PVPArenaManager implements Listener {

    private final Main plugin;
    private final DatabaseManager db;

    // PVP世界名称
    private static final String PVP_WORLD_NAME = "pvp_arena";
    /**
     * 当前PVP世界的实际名字（每次创建时随机生成 pvp_arena_<随机数>，彻底绕开旧目录残留冲突）。
     * 历史写死 PVP_WORLD_NAME 的创建/获取/卸载/玩家移动判定统一改用本字段，确保指向同一个随机世界。
     */
    private String pvpWorldName = PVP_WORLD_NAME;

    // PVP世界空场冷却时间（毫秒）：所有玩家退场后世界继续保留此时长，
    // 冷却内若有玩家重新进入则取消删除；冷却结束且仍无人则删除世界，下次进入随机重新生成地形。
    // 目的：①战斗破坏的地形/被砍的树随世界删除而完全复原；②每次地形随机刷新，防止背图玩家单方面碾压。
    private static final long PVP_WORLD_IDLE_DELETE_MS = 5 * 60 * 1000L; // 5分钟（可按需调整）

    // 玩家在PVP世界中的状态
    private final Set<String> inPVPArena = ConcurrentHashMap.newKeySet();

    // 已完成装备选择的玩家（备份+清空+发装备已执行完毕）
    private final Set<String> equipmentConfirmed = ConcurrentHashMap.newKeySet();

    // ★ 永久确认玩家（选装一次即锁定，退出再进入也不能重新选装，仅调整食物/盾牌/弓弩）
    private final Set<String> permanentlyConfirmed = ConcurrentHashMap.newKeySet();

    // ★ 永久确认玩家的选装结果（跨次保留，供调整GUI使用）
    private static class SavedSelection {
        int weaponTier, armorTier, rangedWeapon, food;
        boolean enchant, shield;
        SavedSelection(int w, int a, int r, boolean e, boolean sh, int f) {
            weaponTier=w; armorTier=a; rangedWeapon=r; enchant=e; shield=sh; food=f;
        }
    }
    private final Map<String, SavedSelection> savedSelections = new ConcurrentHashMap<>();

    // 程序内重开装备GUI（如切换档位）时，旧GUI关闭事件需忽略，避免误触发遣返
    private final Set<String> guiReopening = ConcurrentHashMap.newKeySet();

    // ★ GUI打开时间戳（用于宽限期机制：GUI刚打开后短时间内的关闭事件视为过渡误触，忽略遣返）
    private final Map<String, Long> guiOpenedMillis = new ConcurrentHashMap<>();

    // 玩家背包备份缓存 (玩家名 -> 备份数据)
    private final Map<String, InventoryBackup> inventoryBackups = new ConcurrentHashMap<>();

    // ★ PVP装备选择超时定时器（玩家名 -> BukkitTask）：进入PVP后N秒未确认则自动遣返
    //   防止玩家进入后一直开着GUI不操作也不退出（卡死/挂机/忘记关游戏）
    private final Map<String, BukkitTask> kickTimeoutTasks = new ConcurrentHashMap<>();

    /** 装备选择超时时间（秒）：进入PVP后此时间内必须确认，否则自动遣返 */
    private static final long EQUIPMENT_SELECT_TIMEOUT_SECONDS = 60L;

    /** 装备GUI打开后的宽限期（毫秒）：此窗口内的关闭事件视为世界加载/过渡导致的瞬时误触，
     *  忽略遣返并在玩家当前未打开任何GUI时自动重开，让其能正常选装备（避免地图加载即被踢）。 */
    private static final long EQUIPMENT_SELECT_GRACE_MILLIS = 3000L;

    /** 宽限期内自动重开次数上限（防极端情况下世界持续强制关闭GUI导致死循环） */
    private final Map<String, Integer> graceReopenCount = new ConcurrentHashMap<>();

    // 待执行的"空场冷却删除世界"定时任务（有人重新进入时取消）
    private BukkitTask pendingDeleteTask = null;

    // 随机地形种子生成器（每次创建世界用新种子 → 地形不同）
    private final Random worldSeedRandom = new Random();

    // PVP装备列表 (管理员可配置) — 当前默认用于向后兼容，实际由档位系统驱动
    private final List<ItemStack> pvpEquipment = new ArrayList<>();

    // ★ PVP战绩榜（记分板侧边栏）：记录本局竞技场玩家的击杀/死亡数
    private Scoreboard pvpScoreboard = null;
    private final Map<String, Integer> pvpKills = new ConcurrentHashMap<>();
    private final Map<String, Integer> pvpDeaths = new ConcurrentHashMap<>();
    /** ★ 2026-12-12 装备升级进度：被击杀后归零，从第1阶段重新打（独立于总击杀数） */
    private final Map<String, Integer> upgradeProgress = new ConcurrentHashMap<>();
    /** ★ 2026-12-13 上次已升级的阶段号（仅跨入新阶段才发装备+消息，否则不发） */
    private final Map<String, Integer> lastUpgradeStage = new ConcurrentHashMap<>();

    // ★ 第106批：私人房间战绩隔离——私人房与公共竞技场各用各的击杀/死亡 Map + 各用各的记分板，
    //   私人房战绩只记在自己房间里，不混进公共竞技场的榜面，也不写公共 DB 会话（不同步给公开战绩）。
    private Scoreboard privateScoreboard = null;
    private final Map<String, Integer> privateKills = new ConcurrentHashMap<>();
    private final Map<String, Integer> privateDeaths = new ConcurrentHashMap<>();

    // ★ 第114批（2026-11-09）：击杀归因改为【完全对齐原版死亡消息】。
    //   原版规则（DamageSource#getLocalizedDeathMessage，26.2 字节码实证）：
    //     · causingEntity 非空                     → 用 causingEntity（近战/箭/火球，射手即 causingEntity）
    //     · causingEntity 空、directEntity 非空    → 用 directEntity
    //     · 两者皆空（摔死/溺水/火烧/窒息等环境伤害）→ getKillCredit()，即 LivingEntity#getKiller()
    //       （"最后出手者"，与原版死亡消息同源，无自造时间窗口）
    //   旧实现（第106批自造的"15 秒内最后伤害者一律算人头"）已删除：它会在原版并不归因时
    //   也记人头（A 打 B 一下、B 自己跑开摔死也算 A 的），与用户要求
    //   "不要因为 A 打了 B，就判定 A 的人头" 相悖。

    // ★ 当前竞技场会话ID（持久化到DB；仅公共竞技场使用，私人房不创建会话）
    private int currentSessionId = -1;

    // 连杀播报（移植自 PVPManager，全服播报）
    private final Map<String, PVPManager.KillSession>
            arenaKillSessions =
            new ConcurrentHashMap<>();
    private final Set<String> arenaTripleAnnounced =
            ConcurrentHashMap.newKeySet();
    private static final String ARENA_LABEL = "PVP竞技场";

    // ★ PVP特殊道具常量
    private static final String FIRE_CHARGE_NAME = "§c§lPVP火球";
    private static final String BRIDGE_EGG_NAME = "§a§lPVP搭桥蛋";
    private static final Material BRIDGE_BLOCK = Material.GLASS;

    // ★ pvp.md 第三部分：新增道具常量
    private static final String EXPLOSIVE_BOW_NAME = "§c§l爆炸弓";
    private static final String PIERCING_BOW_NAME = "§6§l穿甲弓";
    private static final String FIRE_BOW_NAME = "§e§l燃烧弓";
    private static final String GLOW_BOW_NAME = "§b§l光拽弓";
    private static final String HEAL_POTION_NAME = "§a§l治疗球";
    private static final String TOTEM_NAME = "§d§l保命符";
    private static final String TELEPORT_SCROLL_NAME = "§5§l传送卷轴";
    private static final String POTATO_MINE_NAME = "§6§l土豆雷";

    // ★ 新增道具已发放追踪（防重复发放）
    private final Set<String> givenExplosiveBow = ConcurrentHashMap.newKeySet();
    private final Set<String> givenPiercingBow = ConcurrentHashMap.newKeySet();
    private final Set<String> givenFireBow = ConcurrentHashMap.newKeySet();
    private final Set<String> givenGlowBow = ConcurrentHashMap.newKeySet();
    private final Set<String> givenHealPotion = ConcurrentHashMap.newKeySet();
    private final Set<String> givenTotem = ConcurrentHashMap.newKeySet();
    private final Set<String> givenTeleportScroll = ConcurrentHashMap.newKeySet();
    private final Set<String> givenPotatoMine = ConcurrentHashMap.newKeySet();
    // ★ 保命符激活状态（玩家名 -> true 表示已激活，免死一次后移除）
    private final Set<String> totemActive = ConcurrentHashMap.newKeySet();
    /** 保命符诊断日志只打印一次 */
    private boolean totemDiagPrinted = false;
    // ★ 2026-12-09 观赏模式：look=true 的玩家不得互掐
    private final Set<String> lookModePlayers = ConcurrentHashMap.newKeySet();
    // ★ 土豆雷追踪：mineKey(world:x:y:z) -> MineData{owner, armed, taskId}
    private final Map<String, PotatoMineData> potatoMines = new ConcurrentHashMap<>();

    // ★ 土豆雷数据
    private static class PotatoMineData {
        UUID ownerUuid;     // 种植者UUID（免疫判定用UUID更可靠）
        String owner;       // 种植者名（日志用）
        boolean armed;      // 是否已布防（20秒后）
        BukkitTask armTask; // 布防墙钟轮询任务
        long armTime;       // 布防墙钟时间戳（毫秒）
        Location tntLoc;    // TNT方块坐标（布防后TNT方块被移除，用坐标定位爆炸中心）
        Block plateBlock;   // 压力板方块（TNT 上方）
        Material originalBlock; // ★ 放置时记录的原始方块，爆炸后恢复
        PotatoMineData(UUID ownerUuid, String owner) { this.ownerUuid = ownerUuid; this.owner = owner; }
    }

    // ★ PVP 武器配置（tool.json 驱动）—— 每个武器的启用/连杀/目标
    private static class ToolConfig {
        boolean enabled = true;     // 启用该武器
        boolean consecutive = true; // true=连杀达标才给，false=累计达标即可
        int target = 3;             // 目标击杀数
    }
    private final Map<String, ToolConfig> toolConfig = new ConcurrentHashMap<>();

    // ★ 抑制"按住右键连发"（2026-11-09 用户要求）：
    //   火球/搭桥蛋堆叠后长按右键，客户端每 4 tick 发一次使用包（itemUseCooldown 门控），
    //   几秒内会把整组消耗干净。客户端中断（删物品再还回）实测无效，改为服务端硬拦：
    //   ① 每次右键无论发射成败都算 1 次发射，先占位再判冷却 —— 按住期间每次包
    //      都刷新冷却，永不发射；松开后 ≥ 2 秒才能再发射；
    //   ② 发射后删除整组、下一 tick 还回 N-1，仅作数量修正（等价消耗 1 个）。
    private static final long PROJECTILE_USE_COOLDOWN_MS = 2000L;
    private final Map<String, Long> lastFireballUseMs = new ConcurrentHashMap<>();
    private final Map<String, Long> lastBridgeEggUseMs = new ConcurrentHashMap<>();

    // 搭桥蛋追踪：egg实体ID -> 跟随任务的ID
    private final Map<Integer, Integer> bridgeEggTrackers = new ConcurrentHashMap<>();
    // 搭桥蛋已跳过的tick数（前2tick跳过，避免生成在玩家身上）
    private final Map<Integer, Integer> bridgeEggSkipTicks = new ConcurrentHashMap<>();
    // 搭桥蛋上一tick的位置（方块放这里，避免蛋撞自己刚放的方块）
    private final Map<Integer, Location> bridgeLastLoc = new ConcurrentHashMap<>();

    // 记分板条目缓存：玩家名 -> 侧边栏条目字符串（用于精确清除）
    private final Map<String, String> scoreEntries = new ConcurrentHashMap<>();
    // ★ 第106批：私人房榜的 entry 记录独立一份（与公共榜 scoreEntries 分开，防互相 resetScores 覆盖）
    private final Map<String, String> privateScoreEntries = new ConcurrentHashMap<>();

    // ★ PVP自定义模式（pvp.md 第一关，2026-11-10）
    //   本局生效的自定义配置（玩家名 -> 配置；null/缺省 = 默认搭配）
    private final Map<String, PVPCustomModeManager.CustomConfig> customCfg =
            new ConcurrentHashMap<>();
    //   徒手模式玩家（不发任何装备）
    private final Set<String> bareHandsPlayers = ConcurrentHashMap.newKeySet();
    //   禁止破坏放置方块的玩家（本局全局标记：禁止时拦所有玩家，含房主）
    private final Set<String> noBuildPlayers = ConcurrentHashMap.newKeySet();
    // ★ 第120批：本局开局房主名（自定义模式第一个带 cfg 进世界的人）
    private String customModeOwner = null;
    // ★ 第121批续8：OFF 模式盾牌三振计数（玩家名 -> 违规次数，1/2 警告，3 遣返到出生点并清零）。
    //   清零条件（或逻辑，满足任一即清零该玩家）：① 玩家被遣返 ② 世界解散（全部清零）。
    private final Map<String, Integer> shieldViolations = new ConcurrentHashMap<>();
    // ★ 第120批：本局是否全局禁止破坏放置（forceEquip 无关，blockBreakPlace=否 即全局拦）
    private volatile boolean noBuildGlobal = false;
    // ★ 第120批：本局是否全局徒手（bareHands=开 即全员不发装备、不弹选装GUI）
    private volatile boolean bareHandsGlobal = false;
    //   自定义击杀换装阈值（覆盖默认 5 杀轮回）
    private final Map<String, Integer> customKillsToSwap = new ConcurrentHashMap<>();

    // 装备选择GUI标题
    private static final String EQUIPMENT_GUI_TITLE = "§6§l选择PVP装备";

    // ★ 新装备模型（2026-07-10 改版）：
    //   主武器 = 同材质剑 + 斧（两者必发），材质可选：铁/金/钻石/下界合金；
    //   护甲 = 同材质全套 4 件，材质可选：铁/金/钻石/下界合金；
    //   附魔 = 锋利V + 击退II（作用于主武器）；盾牌可选（副手）；补血普通食物 = 熟牛肉（数量可调）。
    //   ★ 公平锁定：首个进入PVP世界的玩家定死"武器/护甲/附魔"三档，后续加入者不可更改（保证公平）。
    //     盾牌与熟牛肉数量对所有玩家始终可选。
    private final Map<String, Boolean> selEnchant = new ConcurrentHashMap<>(); // 该玩家是否要附魔主武器
    private final Map<String, Boolean> selShield = new ConcurrentHashMap<>();  // 该玩家是否拿盾牌
    private final Map<String, Integer> selFood = new ConcurrentHashMap<>();    // 熟牛肉数量
    private final Map<String, Integer> selWeaponTier = new ConcurrentHashMap<>(); // 主武器材质档 0铁1金2钻3合金
    private final Map<String, Integer> selRangedWeapon = new ConcurrentHashMap<>(); // 远程武器 0弓(默认) 1弩
    private final Map<String, Integer> selArmorTier = new ConcurrentHashMap<>();  // 护甲材质档 0铁1金2钻3合金

    private static final int FOOD_MIN = 1;
    private static final int FOOD_MAX = 64;
    private static final int FOOD_DEFAULT = 16;

    // ★ 第121批续7：OFF 模式全员禁盾——持续没收（enforceShieldConfiscationScan 每秒扫一次）。
    //   UseCooldown 组件实测无效（OFF 拦右键 → 原版永不触发冷却），改为直接没收盾牌。

    private static final Material[] SWORD_TIERS = {
            Material.IRON_SWORD, Material.GOLDEN_SWORD, Material.DIAMOND_SWORD, Material.NETHERITE_SWORD };
    private static final Material[] AXE_TIERS = {
            Material.IRON_AXE, Material.GOLDEN_AXE, Material.DIAMOND_AXE, Material.NETHERITE_AXE };
    private static final Material[][] ARMOR_SETS = {
            { Material.IRON_HELMET, Material.IRON_CHESTPLATE, Material.IRON_LEGGINGS, Material.IRON_BOOTS },
            { Material.GOLDEN_HELMET, Material.GOLDEN_CHESTPLATE, Material.GOLDEN_LEGGINGS, Material.GOLDEN_BOOTS },
            { Material.DIAMOND_HELMET, Material.DIAMOND_CHESTPLATE, Material.DIAMOND_LEGGINGS, Material.DIAMOND_BOOTS },
            { Material.NETHERITE_HELMET, Material.NETHERITE_CHESTPLATE, Material.NETHERITE_LEGGINGS, Material.NETHERITE_BOOTS } };
    private static final String[] WEAPON_TIER_NAMES = { "§7铁", "§e金", "§b钻石", "§8下界合金" };
    private static final String[] ARMOR_TIER_NAMES = { "§7铁", "§e金", "§b钻石", "§8下界合金" };

    // ★ 公平锁定状态：首个进入本局PVP世界的玩家定死武器/护甲/附魔
    private String lockedEnchantOwner = null;
    private Boolean lockedEnchant = null;
    private String lockedWeaponOwner = null;
    private Integer lockedWeaponTier = null;
    private String lockedArmorOwner = null;
    private Integer lockedArmorTier = null;

    // 玩家是否已在装备GUI中发生过交互（点击任意功能按钮），用于 onInventoryClose 区分"已选/ESC跳过"
    private final Set<String> equipInteracted = ConcurrentHashMap.newKeySet();

    // PVP专属物品标记（写入 lore，isPVPEquipment 据此精准识别，避免误删玩家自带同材质物品）
    private static final String PVP_ITEM_MARKER = "§8§o[PVP竞技场专属]";

    /**
     * 背包备份数据类
     */
    public static class InventoryBackup {
        public ItemStack[] contents;
        public ItemStack[] armor;
        public ItemStack offHand;
        public int expLevel;
        public float exp;

        public InventoryBackup(ItemStack[] contents, ItemStack[] armor, ItemStack offHand, int expLevel, float exp) {
            this.contents = contents != null ? contents.clone() : new ItemStack[36];
            this.armor = armor != null ? armor.clone() : new ItemStack[4];
            this.offHand = offHand;
            this.expLevel = expLevel;
            this.exp = exp;
        }
    }

    public PVPArenaManager(Main plugin) {
        this.plugin = plugin;
        this.db = plugin.getDb();

        // 初始化默认PVP装备
        initDefaultEquipment();

        // 加载配置
        loadConfig();

        // ★ 观赛身份强制巡视（每2秒）：已登记为观战者且仍在PVP世界的玩家，
        //   若模式被外部改成生存/冒险等 → 立即强制恢复观察者并打印诊断日志。
        //   战斗拦截另有"登记身份"双保险（见 isProtectedSpectator），二者共同保证
        //   观赛者以任何形式都无法攻击玩家或被玩家攻击。
        Bukkit.getScheduler().runTaskTimer(plugin, this::enforceSpectatorModes, 40L, 40L);

        // ★ 第121批续7：OFF 模式全员禁盾持续没收（每秒 20 tick）。
        //   UseCooldown 组件实测无效（OFF 拦右键 → 原版永不触发冷却），改为直接没收：
        //   扫背包+主手+副手+盔甲，发现盾牌立刻清空，玩家拿到的盾下一秒就被收走。
        //   仅 OFF 模式生效；FREE/ON 交还原版，不误伤。范围仅 PVP 世界。
        Bukkit.getScheduler().runTaskTimer(plugin, this::enforceShieldConfiscationScan, 20L, 20L);

        // ★ 插件语义"和平模式"：剔除 PVP 世界玩家周边的敌对生物（墙钟 1 秒 1 次），
        //   代替原生 Difficulty.PEACEFUL（原生和平会强制回血+不消耗饱食度，杀敌困难）。
        startPeacefulMobCleanupTask();

        // ★ 土豆雷巡检：每5秒检查所有雷的TNT方块是否还在（防静默消失）
        Bukkit.getScheduler().runTaskTimer(plugin, this::inspectPotatoMines, 100L, 100L);

        // ★ 土豆雷拆弹：每tick检查PrimedTNT实体（压力板红石点燃TNT后走原版引信，BlockIgniteEvent不触发）
        Bukkit.getScheduler().runTaskTimer(plugin, this::defusePrimedTNT, 1L, 1L);
    }

    /** 土豆雷拆弹：每tick检查靠近土豆雷的TNTPrimed实体，移除后恢复TNT方块 */
    private void defusePrimedTNT() {
        for (PotatoMineData d : potatoMines.values()) {
            if (!d.armed) continue;
            World world = d.tntLoc.getWorld();
            if (world == null) continue;
            for (Entity e : world.getEntitiesByClass(org.bukkit.entity.TNTPrimed.class)) {
                if (e.getLocation().distance(d.tntLoc) < 2.0) {
                    plugin.getLogger().info("[土豆雷] 拆弹! 移除TNTPrimed+恢复TNT方块 owner=" + d.owner
                        + " tntLoc@" + d.tntLoc.getBlockX() + "," + d.tntLoc.getBlockY() + "," + d.tntLoc.getBlockZ());
                    e.remove();
                    d.tntLoc.getBlock().setType(Material.TNT);
                }
            }
        }
    }

    /** 土豆雷巡检：检查TNT方块是否还在 */
    private void inspectPotatoMines() {
        for (java.util.Iterator<PotatoMineData> it = potatoMines.values().iterator(); it.hasNext(); ) {
            PotatoMineData d = it.next();
            Block tntBlock = d.tntLoc.getBlock();
            if (tntBlock.getType() != Material.TNT && !d.armed) {
                // TNT方块消失但未布防——异常
                plugin.getLogger().info("[土豆雷] 巡检发现TNT方块消失(未布防) owner=" + d.owner
                    + " tntLoc@" + d.tntLoc.getBlockX() + "," + d.tntLoc.getBlockY() + "," + d.tntLoc.getBlockZ()
                    + " 当前方块=" + tntBlock.getType());
                it.remove();
                if (d.armTask != null) d.armTask.cancel();
                if (d.plateBlock != null) d.plateBlock.setType(Material.AIR);
                tntBlock.setType(d.originalBlock);
            }
        }
    }

    /**
     * 初始化默认PVP装备
     */
    private void initDefaultEquipment() {
        pvpEquipment.clear();

        // 铁甲套装
        pvpEquipment.add(new ItemStack(Material.IRON_HELMET));
        pvpEquipment.add(new ItemStack(Material.IRON_CHESTPLATE));
        pvpEquipment.add(new ItemStack(Material.IRON_LEGGINGS));
        pvpEquipment.add(new ItemStack(Material.IRON_BOOTS));

        // 钻石剑
        ItemStack sword = new ItemStack(Material.DIAMOND_SWORD);
        ItemMeta swordMeta = sword.getItemMeta();
        if (swordMeta != null) {
            swordMeta.setDisplayName("§b§lPVP钻石剑");
            sword.setItemMeta(swordMeta);
        }
        pvpEquipment.add(sword);

        // 弓
        pvpEquipment.add(new ItemStack(Material.BOW));

        // 箭 x 64
        pvpEquipment.add(new ItemStack(Material.ARROW, 64));

        // 金苹果 x 8
        pvpEquipment.add(new ItemStack(Material.GOLDEN_APPLE, 8));

        // 药水（带真实治疗效果 NBT）
        ItemStack potion = new ItemStack(Material.POTION, 3);
        ItemMeta potionMeta = potion.getItemMeta();
        if (potionMeta instanceof PotionMeta) {
            PotionMeta pMeta = (PotionMeta) potionMeta;
            pMeta.setDisplayName("§a§l瞬间治疗药水");
            pMeta.addCustomEffect(new org.bukkit.potion.PotionEffect(
                    org.bukkit.potion.PotionEffectType.INSTANT_HEALTH,
                    1, 0, false, false), true);
            pMeta.setBasePotionType(org.bukkit.potion.PotionType.HEALING);
            potion.setItemMeta(pMeta);
        }
        pvpEquipment.add(potion);
    }

    /**
     * 加载配置
     */
    private void loadConfig() {
        loadToolConfig();
    }

    /** ★ 加载 pvp/tool.json —— 每个武器的启用/连杀/目标配置 */
    private void loadToolConfig() {
        toolConfig.clear();
        try {
            File toolFile = new File(plugin.getDataFolder(), "pvp" + File.separator + "tool.json");
            if (!toolFile.exists()) {
                plugin.saveResource("pvp/tool.json", false);
            }
            String content = new String(Files.readAllBytes(toolFile.toPath()), StandardCharsets.UTF_8);
            com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseString(content).getAsJsonObject();
            for (String key : obj.keySet()) {
                com.google.gson.JsonObject entry = obj.getAsJsonObject(key);
                ToolConfig tc = new ToolConfig();
                if (entry.has("启用该武器")) tc.enabled = entry.get("启用该武器").getAsBoolean();
                if (entry.has("连杀")) tc.consecutive = entry.get("连杀").getAsBoolean();
                if (entry.has("目标")) tc.target = entry.get("目标").getAsInt();
                toolConfig.put(key, tc);
            }
            plugin.getLogger().info("[PVP] tool.json 已加载: " + toolConfig.size() + " 个武器配置");
        } catch (Exception e) {
            plugin.getLogger().warning("[PVP] tool.json 加载失败: " + e.getMessage());
        }
    }

    /**
     * 保存配置
     */
    public void saveConfig() {
        // TODO: 保存PVP装备列表到配置文件
    }

    /**
     * 检查并确保PVP世界可用。
     *
     * ★ 2026-07-08 改为"懒创建"模型（按用户要求）：
     *   - 插件不干预玩家出生点（不再 setSpawnLocation 锁定 0,0）；
     *   - 世界仅在玩家 /pvp join 时按需创建；
     *   - 启动阶段无玩家，不预创建世界（符合"没人了就删除"的语义）。
     *   真正的创建/复用/删除逻辑在 joinArena() 中按"有无玩家在场"判断。
     */
    public void ensurePVPWorldExists() {
        cancelPendingDeletion();
        // ★ 启动时顺手清理历史回收站目录，避免磁盘无限增长
        cleanupOldTrashWorlds();
        // ★ 启动时清理历史残留的 pvp_arena* 世界目录（新布局 world/dimensions/minecraft/ 下的也一并清）
        cleanupStalePVPArenaWorlds();
        World w = Bukkit.getWorld(pvpWorldName);
        if (w != null && !w.getPlayers().isEmpty()) {
            plugin.getLogger().info("[PVP] 检查：PVP世界已有玩家在场，保持现状");
        } else {
            plugin.getLogger().info("[PVP] 检查：暂不创建PVP世界（懒创建，首次 /pvp join 时生成）");
        }
    }

    /**
     * 创建全新PVP世界 — 纯 NORMAL 主世界地形，插件全程不插手地形生成、不干预出生点。
     *
     * ★ 2026-07-08（按用户明确要求，2026-07-08 晚修正）：
     *   1) 每次随机种子 + 每次随机世界名 —— 即便 MC/Paper 忽略 seed，全新世界名也保证地形必为全新生成；
     *   2) 不调用 setSpawnLocation —— 完全保留 MC 自然出生点（不再锁定 0,0，也不做任何"就近迁移"）；
     *   3) 仅设游戏规则（常昼/无天气/PVP 开启）并预生成出生点周边区块（确保地形已就绪）；
     *   4) 出生点是否合格由 joinArena() 做"唯一一次"脚下方块检查（水→上移该玩家，非水→直接放行）。
     */
    /**
     * 创建PVP竞技场世界（随机种子，防背图）。
     *
     * 设计：玩家全部离开后世界被删除，下次加入时重新随机种子生成【全新地形】，
     * 避免熟悉地图的玩家背图追杀新手。
     *
     * ★ 卡服根因修复（2026-07-08）：原实现用 WorldType.NORMAL + Bukkit.createWorld 在主线程
     *   同步"搜索出生点 + 生成自然地形"，耗时 13s 触发 Paper 看门狗（Chunk wait）导致卡服/报错。
     *   现改回 WorldType.NORMAL 真实自然地形：地形由 Minecraft 自然生成（丘陵/水域/洞穴/树木），不再人造。
     *   ★ 重要：Bukkit.createWorld 内部会【同步】触发 WorldInitEvent/WorldLoadEvent，Paper 只允许主线程触发，
     *     故 createWorld 必须在主线程执行（异步会抛 IllegalStateException 崩溃，第22轮已踩坑）。
     *   ★ 为消除原 13s 卡服：① 移除"水→删除重建换种子"循环（改为 forceSafeSpawn 兜底平台，createWorld 只跑一次）；
     *     ② 周边区块由 preGenerateSpawnChunksAsync 同步分批预生成（每 tick 一行，不冻服）。主线程仅承担单次 createWorld(NORMAL)。
     */
    private World createPVPWorld() {
        return createPVPWorld(null);
    }

    /** 2026-12-04：seed 非 null=指定种子（地形确定）；null=随机（防背图现状） */
    private World createPVPWorld(Long seed) {
        long t0 = System.currentTimeMillis();

        // 随机新世界名（彻底绕开旧目录残留冲突）
        deleteWorldFolderIfExists(pvpWorldName);
        this.pvpWorldName = PVP_WORLD_NAME + "_" + Long.toUnsignedString(worldSeedRandom.nextLong());

        long seedVal = (seed != null) ? seed : worldSeedRandom.nextLong();
        plugin.getLogger().info("[PVP] createPVPWorld seed入参=" + seed + " 实际seed=" + seedVal);
        WorldCreator c = new WorldCreator(pvpWorldName);
        c.environment(World.Environment.NORMAL);
        // ★ 真实自然地形：丘陵/水域/洞穴/树木由 Minecraft 生成（非人造）
        c.type(WorldType.NORMAL);
        c.seed(seedVal);
        // ★ 关键性能：关闭村庄/神庙/矿洞等结构生成。结构生成是每次 createWorld 出生点搜索时
        //   单个区块被拖到十几秒卡死的主因。hill/water/cave/tree 等自然地形特征不受影响，
        //   仍保持"真实自然地形"，只是不再生成人造结构。
        c.generateStructures(false);
        // 注意：Paper 26.x 已移除 WorldCreator.keepSpawnInMemory(boolean)；
        // World.setKeepSpawnInMemory 自 1.21.9 起失效（vanilla 移除 spawn chunks 概念），不再调用。

        plugin.getLogger().info("[PVP] 生成PVP竞技场世界 " + pvpWorldName + " 种子=" + seedVal + " (NORMAL真实自然地形, 主线程同步createWorld)");
        World pvpWorld = Bukkit.createWorld(c);
        long dt = System.currentTimeMillis() - t0;
        if (pvpWorld == null) {
            plugin.getLogger().severe("[PVP] 无法创建PVP竞技场世界! (Bukkit.createWorld返回null, 耗时" + dt + "ms)");
            return null;
        }

        // ★ 固化安全出生点：中心半径找实体非流体方块；找不到兜底在 (0,24,0) 搭平台（不再"水→删除重建"导致多次 createWorld）
        forceSafeSpawn(pvpWorld);
        // 同步分批预生成出生点周边区块（半径2=5×5=25个，每 tick 一行，均摊不冻服）
        preGenerateSpawnChunksAsync(pvpWorld, 2);
        reapplyWorldRules(pvpWorld);
        // ★ 创建DB会话记录（持久化战绩）
        currentSessionId = db.createArenaSession(pvpWorldName);
        if (currentSessionId > 0) {
            plugin.getLogger().info("[PVP] 创建竞技场会话 #" + currentSessionId + " (world=" + pvpWorldName + ")");
        }

        plugin.getLogger().info("[PVP] PVP竞技场世界就绪 种子=" + seedVal + " 耗时=" + dt + "ms（NORMAL真实自然地形, 出生点已固化）");
        return pvpWorld;
    }

    /**
     * 固化PVP世界出生点：仅检查 Minecraft 出生点搜索已确定的出生列（位于已生成的 (0,0) 区块内，
     * 不会触发任何额外区块生成），安全则保留天然地形并抬高 1 格；仅当该列不安全时才在出生点
     * 原地搭 3×3 小平台。★ 绝不再做半径 8 的广域扫描（旧实现会触发 289 列同步区块生成，是卡服主因之一）。
     */
    private void forceSafeSpawn(World world) {
        Location spawn = world.getSpawnLocation();
        int x = spawn.getBlockX();
        int z = spawn.getBlockZ();
        int top = getTopSolidY(world, x, z);
        Material m = world.getBlockAt(x, top, z).getType();
        if (m.isSolid() && !isFluid(m)) {
            // 出生列已安全，保留天然地形，仅把出生点设在方块顶部上方 1 格
            world.setSpawnLocation(x, top + 1, z);
            return;
        }
        // 兜底：仅在出生点原地搭 3×3 安全平台（只动这一处，O(1)，零额外区块生成）
        int sy = Math.max(top + 1, 64);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int y = sy - 3; y <= sy; y++) {
                    Block b = world.getBlockAt(x + dx, y, z + dz);
                    b.setType(y == sy ? Material.GRASS_BLOCK : Material.STONE);
                }
            }
        }
        for (int y = sy + 1; y <= sy + 4; y++) world.getBlockAt(x, y, z).setType(Material.AIR);
        world.setSpawnLocation(x, sy + 1, z);
    }

    /** 是否为实体（固体）方块：玩家可站立的地面。水/空气/岩浆等非固体返回 false */
    private boolean isSolidBlock(Material m) {
        if (m == null || m.isAir() || m == Material.WATER || m == Material.LAVA) return false;
        return m.isSolid() && !m.name().contains("WATER") && !m.name().contains("LAVA");
    }

    /**
     * 同步分批预生成出生点周边区块（radius 个区块半径）。
     *
     * ★ 2026-07-08 修复：原实现用 runTaskAsynchronously + world.loadChunk() 被 Paper AsyncCatcher
     *   全部拦截（chunk 操作必须在主线程），导致 81 个区块全部预生成失败，
     *   玩家进入时实时生成造成 ~16 秒卡顿。
     *   现改为 runTaskTimer 同步分批：每 tick 生成一行（2*radius+1 个 chunk），
     *   共 (2*radius+1) tick 完成，均摊到各 tick 不冻结主线程。
     */
    private void preGenerateSpawnChunksAsync(final World world, final int radius) {
        final int cx = world.getSpawnLocation().getBlockX() >> 4;
        final int cz = world.getSpawnLocation().getBlockZ() >> 4;
        final AtomicInteger row = new AtomicInteger(-radius);

        // 用数组持有任务引用，供 lambda 内部自取消（Bukkit 无 getCurrentTask）
        final BukkitTask[] taskHolder = new BukkitTask[1];
        taskHolder[0] = Bukkit.getScheduler().runTaskTimer(plugin, (Runnable) () -> {
            int r = row.getAndIncrement();
            if (r > radius) {
                taskHolder[0].cancel();
                return;
            }
            for (int dz = -radius; dz <= radius; dz++) {
                try {
                    world.loadChunk(cx + r, cz + dz, true);
                } catch (Exception e) {
                    // 单个 chunk 失败不阻断整体
                }
            }
        }, 1L, 1L); // 延迟 1tick 启动（给世界加载留缓冲），每 1tick 一行
    }

    // ==================== PVP 战绩榜（记分板侧边栏）====================

    private Scoreboard getOrCreatePVPScoreboard() {
        if (pvpScoreboard == null) {
            pvpScoreboard = Bukkit.getScoreboardManager().getNewScoreboard();
            // paper-api 1.21.4: registerNewObjective 需要 (name, criteria, displayName) 三参数，setCriteria 已废弃
            Objective obj = pvpScoreboard.registerNewObjective("pvp_stats", Criteria.DUMMY, "§e§lPVP 战绩榜");
            obj.setDisplaySlot(DisplaySlot.SIDEBAR);
        }
        return pvpScoreboard;
    }

    /** 玩家进入PVP世界时登记战绩并显示侧边栏（第106批：公共/私人分流，战绩互不相通） */
    private void registerPlayerStats(Player p) {
        // ★ 2026-12-09 观赏模式：不登记战绩、不显示计分板（玩家间不能互掐，无意义）
        if (lookModePlayers.contains(p.getName())) {
            p.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
            return;
        }
        if (isPrivateRoomWorld(p.getWorld().getName())) {
            privateKills.putIfAbsent(p.getName(), 0);
            privateDeaths.putIfAbsent(p.getName(), 0);
            p.setScoreboard(getOrCreatePrivateScoreboard());
            refreshPrivateScoreboard();
            return;
        }
        pvpKills.putIfAbsent(p.getName(), 0);
        pvpDeaths.putIfAbsent(p.getName(), 0);
        p.setScoreboard(getOrCreatePVPScoreboard());
        refreshPVPScoreboard();
    }

    /** 刷新战绩榜：每个在场玩家一行（按击杀数降序，条目前缀显示死亡数） */
    private void refreshPVPScoreboard() {
        if (pvpScoreboard == null) return;
        Objective obj = pvpScoreboard.getObjective("pvp_stats");
        if (obj == null) return;
        // 清除上一次所有条目（避免残留/重复）
        for (String entry : scoreEntries.values()) {
            pvpScoreboard.resetScores(entry);
        }
        scoreEntries.clear();
        // 按击杀数降序排列（手动选择排序，不使用 Comparator/lambda，规避 JDK26 javac 类型推断内部崩溃）
        // ★ 显示所有曾踏入本世界的参与者（即使已离开但世界未销毁，战绩仍保留在死亡榜上）
        List<String> sorted = new ArrayList<String>(pvpKills.keySet());
        for (int i = 0; i < sorted.size(); i++) {
            for (int j = i + 1; j < sorted.size(); j++) {
                if (pvpKills.getOrDefault(sorted.get(j), 0) > pvpKills.getOrDefault(sorted.get(i), 0)) {
                    String tmp = sorted.get(i);
                    sorted.set(i, sorted.get(j));
                    sorted.set(j, tmp);
                }
            }
        }
        for (String name : sorted) {
            int k = pvpKills.getOrDefault(name, 0);
            int d = pvpDeaths.getOrDefault(name, 0);
            String entry = "§c" + d + "死 §a" + name;
            scoreEntries.put(name, entry);
            obj.getScore(entry).setScore(k);
        }
    }

    // ==================== 私人房间战绩榜（第106批：与公共竞技场完全隔离）====================

    private Scoreboard getOrCreatePrivateScoreboard() {
        if (privateScoreboard == null) {
            privateScoreboard = Bukkit.getScoreboardManager().getNewScoreboard();
            Objective obj = privateScoreboard.registerNewObjective("pvp_private_stats", Criteria.DUMMY, "§e§lPVP 私人房间战绩榜");
            obj.setDisplaySlot(DisplaySlot.SIDEBAR);
        }
        return privateScoreboard;
    }

    /** 刷新私人房战绩榜：每个在场玩家一行（按击杀数降序，条目前缀显示死亡数） */
    private void refreshPrivateScoreboard() {
        if (privateScoreboard == null) return;
        Objective obj = privateScoreboard.getObjective("pvp_private_stats");
        if (obj == null) return;
        // 清除上一次所有条目（避免残留/重复；★ 第106批：用独立的 privateScoreEntries，
        //   与公共榜 scoreEntries 分开，防两榜互相 resetScores 覆盖）
        for (String entry : privateScoreEntries.values()) {
            privateScoreboard.resetScores(entry);
        }
        privateScoreEntries.clear();
        // 按击杀数降序排列（同公共榜口径，手动选择排序）
        List<String> sorted = new ArrayList<String>(privateKills.keySet());
        for (int i = 0; i < sorted.size(); i++) {
            for (int j = i + 1; j < sorted.size(); j++) {
                if (privateKills.getOrDefault(sorted.get(j), 0) > privateKills.getOrDefault(sorted.get(i), 0)) {
                    String tmp = sorted.get(i);
                    sorted.set(i, sorted.get(j));
                    sorted.set(j, tmp);
                }
            }
        }
        for (String name : sorted) {
            int k = privateKills.getOrDefault(name, 0);
            int d = privateDeaths.getOrDefault(name, 0);
            String entry = "§c" + d + "死 §a" + name;
            privateScoreEntries.put(name, entry);
            obj.getScore(entry).setScore(k);
        }
    }

    /** 第106批：私人房解散时清空本房战绩与记分板（公共战绩不受影响） */
    private void clearPrivateRoomStats() {
        privateKills.clear();
        privateDeaths.clear();
        if (privateScoreboard != null) {
            for (String entry : privateScoreEntries.values()) {
                privateScoreboard.resetScores(entry);
            }
        }
        privateScoreEntries.clear();
        privateScoreboard = null;
    }

    /** 玩家离开PVP世界时仅将其个人记分板切回主世界；其战绩(击杀/死亡)保留在死亡榜上，
     *  直到 PVP 世界被真正销毁(deletePVPWorld) 才统一清空。
     *  ★ 修复：之前无论世界是否销毁都会删除该玩家战绩，导致“世界不销毁却清空战机”。 */
    private void cleanupPlayerStats(Player p) {
        if (p == null) return;
        String name = p.getName();
        // 仅将离场玩家个人记分板切回主世界（其战绩行仍保留在PVP记分板供其余玩家查看）
        // ★ 第35批：优先归还公告板，避免玩家看到空白侧边栏
        if (p.isOnline()) {
            if (plugin.getAnnouncementBoard() != null) {
                plugin.getAnnouncementBoard().applyTo(p, true);
            } else {
                p.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
            }
        }
        // 世界未被销毁 → 保留所有参与者战绩，仅刷新榜面（含已离开玩家）
        //   ★ 第106批：按玩家所在世界分流刷榜——私人房刷私人榜，公共刷公共榜，互不串扰
        if (p.isOnline() && isPrivateRoomWorld(p.getWorld().getName())) {
            if (privateScoreboard != null) {
                refreshPrivateScoreboard();
            }
        } else if (pvpScoreboard != null) {
            refreshPVPScoreboard();
        }
    }


    /**
     * 判断出生点是否落在“实体方块”之上（玩家可站立、非水非空气）。
     * ★ 这是插件对 PVP 世界唯一的“干预判定”：只有返回 false 时才由 ensurePVPWorldExists 删除重生。
     */
    private boolean isSpawnOnSolidGround(World world) {
        Location s = world.getSpawnLocation();
        Block under = world.getBlockAt(s.getBlockX(), s.getBlockY() - 1, s.getBlockZ());
        Block feet  = world.getBlockAt(s.getBlockX(), s.getBlockY(),     s.getBlockZ());
        Material u = under.getType();
        Material f = feet.getType();
        boolean solidUnder = !u.isAir() && u != Material.WATER && u != Material.LAVA;
        boolean notInFluid = f != Material.WATER && f != Material.LAVA;
        boolean ok = solidUnder && notInFluid;
        plugin.getLogger().info("[PVP] isSpawnOnSolidGround: 出生点=(" + s.getBlockX() + "," + s.getBlockY() + "," + s.getBlockZ()
                + "), 脚下方块=" + u.name() + ", 脚部方块=" + f.name()
                + " => " + (ok ? "实体地面(放行不重建)" : "非实体(需重建)"));
        return ok;
    }

    private void reapplyWorldRules(World w) {
        w.setPVP(true);
        // ★ 难度继承主世界（2026-11-10 用户要求）：PVP 世界难度跟随主世界，
        //   不再硬编码 NORMAL。主世界若为 PEACEFUL 则落 NORMAL ——
        //   原生和平会强制回血+不消耗饱食度，杀敌极困难；
        //   "和平效果"由下方 startPeacefulMobCleanupTask 墙钟 1 秒 1 次剔除敌对生物实现。
        World main = Bukkit.getWorlds().isEmpty() ? null : Bukkit.getWorlds().get(0);
        Difficulty inherited = main != null ? main.getDifficulty() : Difficulty.NORMAL;
        w.setDifficulty(inherited == Difficulty.PEACEFUL ? Difficulty.NORMAL : inherited);
        w.setGameRule(GameRules.ADVANCE_TIME, false);
        w.setGameRule(GameRules.ADVANCE_WEATHER, false);
        w.setTime(6000);
        // ★ 不常驻出生点区块：原 setKeepSpawnInMemory(false) 自 1.21.9 起已失效
        //   (vanilla 移除 spawn chunks 概念，调用为纯 no-op)，保留注释仅供追溯。
    }

        // ★ 插件语义"和平模式"：PVP 世界难度继承主世界（原生和平会强制回血+不消耗饱食度，
        //   杀敌极困难），由本任务墙钟 1 秒 1 次剔除玩家周边 50×50（±25 格）内敌对生物。
        //   日志静默：成功不吭声；只有抛异常才 severe 报哪里出了问题。
        //   复用 AreaProtection 的 HOSTILE_TYPES 判定口径（isHostile 私有，此处独立维护同一份词表）。
    private static final Set<String> PVP_HOSTILE_TYPES = new HashSet<>(Arrays.asList(
            "ZOMBIE", "ZOMBIE_VILLAGER", "HUSK", "DROWNED",
            "SKELETON", "STRAY", "BOGGED", "WITHER_SKELETON",
            "CREEPER", "SPIDER", "CAVE_SPIDER", "ENDERMITE",
            "SILVERFISH", "BLAZE", "GHAST", "BIG_GHAST",
            "MAGMA_CUBE", "SLIME", "WITCH",
            "GUARDIAN", "ELDER_GUARDIAN",
            "PILLAGER", "VINDICATOR", "EVOKER", "RAVAGER",
            "ILLUSIONER", "VEX",
            "PHANTOM", "SHULKER", "WARDEN", "BREEZE",
            "PIGLIN", "PIGLIN_BRUTE", "ZOGLIN",
            "ZOMBIFIED_PIGLIN", "ENDER_DRAGON",
            "ENDERMAN", "WITHER"
    ));

    /**
     * ★ 第123批再续11：PVP 场地中立生物清单（狼/铁傀儡/蜜蜂/狐狸/熊猫/兔子/猫/猪等）。
     * 这些生物平时中立不清理；一旦被玩家攻击转为敌对（带仇恨目标）就即时剔除，
     * 避免玩家误打中立生物后它反追玩家（PVP 场地里中立生物本就不该有威胁）。
     */
    private static final Set<String> PVP_NEUTRAL_TYPES = new HashSet<>(Arrays.asList(
            "WOLF", "IRON_GOLEM", "BEE", "FOX", "PANDA", "RABBIT", "CAT", "OCELOT"
    ));

    /**
     * ★ 第123批再续11g 问题①：中立生物被玩家命中（转敌对）即时清理。
     * getTargetEntity(32) 对铁傀儡不可靠（被击倒/锁定延迟）→ 玩家打中立生物命中即标待清，
     * 下一 tick 清理任务直接 remove，消除「被击杀 4 秒后才清」的懒作为。
     */
    private final java.util.Set<Entity> pvpNeutralHitPending =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Entity, Boolean>());

    /**
     * 判定一个实体是否该被 PVP 和平清理：
     * ① 纯敌对生物（类型在 PVP_HOSTILE_TYPES）→ 一律清；
     * ② 中立生物（类型在 PVP_NEUTRAL_TYPES）且被玩家命中（转敌对）→ 清；
     *    但 ②a 玩家驯服的狼（Tameable.isTamed）不清——驯服狼只咬对主人不友善的，不威胁 PVP；
     *    ②b 铁傀儡本就不攻击任何玩家（只主动打敌对生物），玩家召唤的/野生的都不清，
     *        仅当被玩家攻击转敌对才清（靠 pvpNeutralHitPending 标记）。
     */
    private boolean shouldRemoveForPeaceful(World w, Entity ent) {
        if (ent == null || ent instanceof Player) return false;
        if (PVP_HOSTILE_TYPES.contains(ent.getType().name())) return true;
        if (PVP_NEUTRAL_TYPES.contains(ent.getType().name())) {
            if (ent instanceof org.bukkit.entity.Tameable && ((org.bukkit.entity.Tameable) ent).isTamed()) return false;
            if (pvpNeutralHitPending.contains(ent)) return true;
            if (ent instanceof org.bukkit.entity.Mob) {
                org.bukkit.entity.Mob mob = (org.bukkit.entity.Mob) ent;
                if (mob.getTargetEntity(32) != null) return true;
            }
        }
        return false;
    }

    private void startPeacefulMobCleanupTask() {
        final long[] lastSweepMs = {0L};
        final int[] sweepCount = {0};
        Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            long now = System.currentTimeMillis();
            if (now - lastSweepMs[0] < 250L) return; // 每250ms扫描一次
            lastSweepMs[0] = now;
            sweepCount[0]++;
            int removed = 0;
            try {
                for (World w : Bukkit.getWorlds()) {
                    if (!isPVPWorld(w) || w.getPlayers().isEmpty()) continue;
                    for (Player p : w.getPlayers()) {
                        for (Entity ent : w.getNearbyEntities(p.getLocation(), 25.0, 25.0, 25.0)) {
                            if (shouldRemoveForPeaceful(w, ent)) {
                                ent.remove();
                                pvpNeutralHitPending.remove(ent);
                                removed++;
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                plugin.getLogger().severe("[PVP和平] 扫描剔除失败: " + t);
            }
            if (removed > 0) {
                plugin.getLogger().info("[PVP和平] 第" + sweepCount[0] + "次扫描 移除敌对生物=" + removed);
            }
            Iterator<Entity> it = pvpNeutralHitPending.iterator();
            while (it.hasNext()) {
                Entity e2 = it.next();
                if (e2 == null || e2.isDead()) it.remove();
            }
        }, 5L, 5L);
    }

    /**
     * 在FLAT空世界上手动生成随机PVP竞技场地形
     *
     * 使用多层叠加噪声模拟自然地形：
     * - 基底: y=0~3 (石头+基岩)
     * - 地形层: y=4~terrainHeight (草地方块/沙子/水)
     * - 特征: 随机丘陵、偶尔湖泊、树木散布
     *
     * @param world FLAT空世界
     * @param seed  地形种子
     */
    private void generatePVPTerrain(World world, long seed) {
        Random rng = new Random(seed);
        final int RADIUS = 48; // 生成半径（96x96格）
        final int BASE_Y = 4;   // FLAT石基底顶层
        final int CX = 0, CZ = 0; // 以世界原点为中心

        // ★ 噪声网格：用低频+高频两层叠加产生自然感
        int gridSize = 8;  // 控制点网格间距
        int gridCount = (RADIUS * 2 / gridSize) + 2;
        float[][] heightMap = new float[gridCount][gridCount];

        // 生成控制点高度
        for (int gx = 0; gx < gridCount; gx++) {
            for (int gz = 0; gz < gridCount; gz++) {
                // 双八度噪声: 大尺度起伏(10~28) + 小尺度细节(-3~3)
                float large = 10 + rng.nextFloat() * 18;
                float small = (rng.nextFloat() - 0.5f) * 6;
                heightMap[gx][gz] = large + small;
            }
        }

        // ★ 双线性插值填充每个方块的高度
        for (int x = -RADIUS; x <= RADIUS; x++) {
            for (int z = -RADIUS; z <= RADIUS; z++) {
                // 距离衰减：边缘逐渐降低高度形成自然边界
                double distFromCenter = Math.sqrt(x * x + z * z);
                double edgeFalloff = Math.max(0, 1.0 - distFromCenter / (RADIUS + 5));

                if (edgeFalloff <= 0) continue; // 超出范围不生成

                // 双线性插值
                float gx_f = (x + RADIUS) / (float) gridSize;
                float gz_f = (z + RADIUS) / (float) gridSize;
                int gx0 = Math.min((int) gx_f, gridCount - 2);
                int gz0 = Math.min((int) gz_f, gridCount - 2);
                float fx = gx_f - gx0, fz = gz_f - gz0;

                float h00 = heightMap[gx0][gz0], h01 = heightMap[gx0][gz0 + 1];
                float h10 = heightMap[gx0 + 1][gz0], h11 = heightMap[gx0 + 1][gz0 + 1];
                float height = h00 * (1 - fx) * (1 - fz) + h01 * (1 - fx) * fz
                        + h10 * fx * (1 - fz) + h11 * fx * fz;

                // 边缘衰减应用
                height *= edgeFalloff;

                int terrainHeight = BASE_Y + Math.max(2, (int) height); // 至少2格高

                // 决定表面方块类型
                Material surface = Material.GRASS_BLOCK;
                Material below = Material.DIRT;
                boolean isWater = false;

                // ~8% 概率生成水域（低洼处更容易是水）
                float waterChance = 0.08f + (1.0f - height / 28f) * 0.12f;
                if (rng.nextFloat() < waterChance && height < 14) {
                    isWater = true;
                }

                // ★ 填充柱子：从BASE_Y往上堆叠到地形高度
                for (int y = BASE_Y; y < terrainHeight; y++) {
                    Block b = world.getBlockAt(x, y, z);
                    if (y == terrainHeight - 1) {
                        b.setType(isWater ? Material.WATER : surface);
                    } else if (y >= terrainHeight - 4) {
                        b.setType(isWater ? Material.WATER : below);
                    } else {
                        b.setType(Material.STONE);
                    }
                }

                // 水域填充到基准面
                if (isWater) {
                    for (int y = terrainHeight; y < BASE_Y + 14; y++) {
                        world.getBlockAt(x, y, z).setType(Material.WATER);
                    }
                }
            }
        }

        // ★ 散布一些树（5%概率在每个高地点）
        for (int tx = -RADIUS + 3; tx < RADIUS - 3; tx += rng.nextInt(4) + 3) {
            for (int tz = -RADIUS + 3; tz < RADIUS - 3; tz += rng.nextInt(4) + 3) {
                double d = Math.sqrt(tx * tx + tz * tz);
                if (d > RADIUS - 8 || rng.nextFloat() > 0.055) continue;

                // 找地面高度
                int groundY = -1;
                for (int y = BASE_Y + 30; y >= BASE_Y; y--) {
                    Material m = world.getBlockAt(tx, y, tz).getType();
                    if (!m.isAir() && m != Material.WATER) { groundY = y; break; }
                }
                if (groundY < 0 || groundY < BASE_Y + 5) continue;

                // 生成简易树干+树叶
                Material log = rng.nextBoolean() ? Material.OAK_LOG : Material.BIRCH_LOG;
                Material leaf = rng.nextBoolean() ? Material.OAK_LEAVES : Material.BIRCH_LEAVES;
                int treeH = 4 + rng.nextInt(4);

                for (int ty = 1; ty <= treeH; ty++) {
                    Block b = world.getBlockAt(tx, groundY + ty, tz);
                    if (b.getType().isAir()) b.setType(log);
                }
                // 树冠（球形近似）
                int topY = groundY + treeH;
                for (int lx = -2; lx <= 2; lx++) {
                    for (int lz = -2; lz <= 2; lz++) {
                        for (int ly = -1; ly <= 2; ly++) {
                            if (Math.abs(lx) + Math.abs(lz) + Math.abs(ly) > 4) continue;
                            Block lb = world.getBlockAt(tx + lx, topY + ly, tz + lz);
                            if (lb.getType().isAir()) lb.setType(leaf);
                        }
                    }
                }
            }
        }

        // 强制加载并保存中心区块（确保地形持久化）
        for (int cx = -3; cx <= 3; cx++) {
            for (int cz = -3; cz <= 3; cz++) {
                try {
                    world.loadChunk(cx, cz, true);
                } catch (Exception ignored) {}
            }
        }

        plugin.getLogger().info("[PVP] 手动地形生成完成: 半径=" + RADIUS + " 格, 种子=" + seed);
    }

    /**
     * 递归删除世界目录
     */
    // ==================== 世界目录解析（兼容 1.20.4+ / 26.x 新存储布局） ====================
    //
    // MC 1.20.4 起多世界不再存放在 Bukkit.getWorldContainer()（服务器根目录），
    // 而是存放在 <主世界目录>/dimensions/<命名空间>/<世界名>/（本服即 world/dimensions/minecraft/pvp_arena_xxx）。
    // 旧实现一律 new File(Bukkit.getWorldContainer(), name) → exists() 恒 false →
    // 删除/回收站/残留清理全部静默 no-op，磁盘上因此堆出 20+ 个 pvp_arena_* 残留目录。
    // 以下方法统一按"已加载世界 → 根目录老布局 → 新布局 dimensions/<ns>/<名字>"兜底解析。

    /** 世界根目录候选：服务器根目录 + 其下每个一级子目录（主世界目录） */
    private static File[] worldRootCandidates() {
        List<File> roots = new ArrayList<>();
        File container = Bukkit.getWorldContainer();
        if (container == null) return roots.toArray(new File[0]);
        roots.add(container);
        File[] kids = container.listFiles();
        if (kids != null) {
            for (File k : kids) {
                if (k.isDirectory()) roots.add(k);
            }
        }
        return roots.toArray(new File[0]);
    }

    /**
     * 按世界名解析其磁盘目录。
     * 找不到时返回"老布局"路径（<根目录>/<世界名>），由调用方用 exists() 判断。
     */
    public static File resolveWorldFolder(String worldName) {
        if (worldName == null || worldName.isEmpty()) return null;
        World loaded = Bukkit.getWorld(worldName);
        if (loaded != null) {
            File f = loaded.getWorldFolder();
            if (f != null && f.exists()) return f;
        }
        File container = Bukkit.getWorldContainer();
        if (container == null) return null;
        File direct = new File(container, worldName);
        if (direct.exists()) return direct;
        for (File root : worldRootCandidates()) {
            File dims = new File(root, "dimensions");
            File[] namespaces = dims.listFiles();
            if (namespaces == null) continue;
            for (File ns : namespaces) {
                if (!ns.isDirectory()) continue;
                File cand = new File(ns, worldName);
                if (cand.exists()) return cand;
            }
        }
        return direct;
    }

    /**
     * 列出所有名字以 prefix 开头的世界目录（新旧布局都扫，按绝对路径去重）。
     * 供清理类逻辑使用——旧实现只扫根目录，新布局下的残留永远扫不到。
     */
    public static List<File> listWorldFolders(String prefix) {
        Map<String, File> found = new LinkedHashMap<>();
        for (File root : worldRootCandidates()) {
            collectByPrefix(root, prefix, found);
            File dims = new File(root, "dimensions");
            File[] namespaces = dims.listFiles();
            if (namespaces == null) continue;
            for (File ns : namespaces) {
                if (ns.isDirectory()) collectByPrefix(ns, prefix, found);
            }
        }
        return new ArrayList<>(found.values());
    }

    private static void collectByPrefix(File dir, String prefix, Map<String, File> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory() && k.getName().startsWith(prefix)) {
                out.put(k.getAbsolutePath(), k);
            }
        }
    }

    /** 统计目录规模：返回 [文件数, 总字节数]（用于删除前后日志对比） */
    private static long[] dirStats(File dir) {
        long[] s = {0L, 0L};
        if (dir == null || !dir.exists()) return s;
        File[] kids = dir.listFiles();
        if (kids == null) return s;
        for (File k : kids) {
            if (k.isDirectory()) {
                long[] r = dirStats(k);
                s[0] += r[0];
                s[1] += r[1];
            } else {
                s[0] += 1L;
                s[1] += k.length();
            }
        }
        return s;
    }

    /** 人类可读大小 */
    private static String fmtSize(long bytes) {
        if (bytes >= 1024L * 1024L * 1024L) return (bytes / (1024.0 * 1024 * 1024)) + "GB";
        if (bytes >= 1024L * 1024L) return (bytes / (1024.0 * 1024)) + "MB";
        if (bytes >= 1024L) return (bytes / 1024.0) + "KB";
        return bytes + "B";
    }

    /**
     * 递归删除目录，失败路径收集进 failed（供入口打印明细）。
     * ★ 旧实现忽略 File.delete() 返回值 → Windows 文件锁下静默失败、
     *   上层却照常打印"删除成功"，导致"日志说删了、世界还躺在磁盘上"。
     * @return true = 已彻底删干净
     */
    private boolean deleteWorldFolder(File folder, List<String> failed) {
        if (folder == null || !folder.exists()) return true;
        boolean ok = true;
        File[] children = folder.listFiles();
        if (children != null) {
            for (File c : children) {
                if (!deleteWorldFolder(c, failed)) ok = false;
            }
        }
        if (!folder.delete() && folder.exists()) {
            ok = false;
            if (failed != null) failed.add(folder.getAbsolutePath());
        }
        return ok && !folder.exists();
    }

    /** 递归删除目录（带失败统计日志），返回是否彻底删干净 */
    private boolean deleteWorldFolder(File folder) {
        List<String> failed = new ArrayList<>();
        boolean ok = deleteWorldFolder(folder, failed);
        if (!ok) {
            plugin.getLogger().warning("[PVP] 递归删除未彻底：失败 " + failed.size()
                    + " 项，首个失败路径=" + (failed.isEmpty() ? "(无)" : failed.get(0)));
        }
        return ok;
    }

    /**
     * 将旧世界目录"重命名"移入回收站，随后【立即尝试把回收站也删掉】，全程打完整日志。
     * ★ 原因：Windows 上 unloadWorld 后 region 文件可能仍被 OS 锁定，
     *   File.delete() 会静默失败导致旧世界残留；File.renameTo() 移动目录在文件锁定时
     *   仍常能成功。移走后 createWorld() 因目录不存在而生成全新 NORMAL 主世界地形。
     * ★ 2026-09-28：旧实现只移进回收站、从不验证磁盘结果，回收站目录要等【重启】才清理
     *   （cleanupOldTrashWorlds 仅在启动时跑）→ 玩家看到"日志说删了，世界还在磁盘上"。
     *   现改为：删除/重命名每步打日志 → 立即删回收站 → 失败自动重试（5s/10s/20s/40s/80s）
     *   → 最后以磁盘 exists() 复核为准打印结论。
     * @return true = 原目录已从磁盘消失
     */
    private boolean moveWorldToTrash(File folder) {
        if (folder == null || !folder.exists()) return true;
        long[] st = dirStats(folder);
        plugin.getLogger().info("[PVP] 删除世界目录: " + folder.getAbsolutePath()
                + "（文件数=" + st[0] + "，大小=" + fmtSize(st[1]) + "）");

        File parent = folder.getParentFile();
        String base = folder.getName();
        long ts = System.currentTimeMillis();
        File trash = new File(parent, base + "_trash_" + ts);
        int i = 0;
        while (trash.exists()) {
            i++;
            trash = new File(parent, base + "_trash_" + ts + "_" + i);
        }

        File target; // 最终还需要从磁盘上弄消失的目录（重命名成功=回收站，失败=原目录）
        if (folder.renameTo(trash)) {
            plugin.getLogger().info("[PVP] 步骤A 重命名进回收站成功(规避Windows删除锁): "
                    + trash.getAbsolutePath());
            target = trash;
            // ★ 立即尝试彻底删除回收站（锁已随卸载释放时可直接删干净）
            List<String> failed = new ArrayList<>();
            if (deleteWorldFolder(trash, failed) && !trash.exists()) {
                plugin.getLogger().info("[PVP] 步骤B ✓ 回收站已立即彻底删除，磁盘无残留: "
                        + trash.getName());
                return !folder.exists();
            }
            plugin.getLogger().info("[PVP] 步骤B 回收站暂未删净（文件仍被占用，失败 "
                    + failed.size() + " 项），已安排自动重试: " + trash.getName());
        } else {
            plugin.getLogger().warning("[PVP] 步骤A 重命名失败(被占用?)，退回直接递归删除: " + base);
            target = folder;
            List<String> failed = new ArrayList<>();
            if (deleteWorldFolder(folder, failed) && !folder.exists()) {
                plugin.getLogger().info("[PVP] 步骤B ✓ 直接递归删除成功，磁盘无残留: " + base);
                return true;
            }
            plugin.getLogger().info("[PVP] 步骤B 直接删除未删净（失败 " + failed.size()
                    + " 项），已安排自动重试: " + base);
        }

        boolean gone = !folder.exists();
        if (gone) {
            plugin.getLogger().info("[PVP] ✓ 原目录已从磁盘移除: " + base);
        } else {
            plugin.getLogger().warning("[PVP] ⚠ 原目录仍在磁盘(等待重试清除): "
                    + folder.getAbsolutePath());
        }
        scheduleDirRemovalRetry(target, 1);
        return gone;
    }

    /**
     * 世界目录删除失败后的自动重试（5s/10s/20s/40s/80s 共5次），每次打印磁盘现状。
     * ★ 供 moveWorldToTrash / deletePVPWorld 在"日志说删了但磁盘还有"时兜底，
     *   确保最终要么删干净、要么留下明确的失败日志（不再出现无凭据的"删除成功"）。
     */
    private void scheduleDirRemovalRetry(final File dir, final int attempt) {
        if (dir == null || attempt > 5) {
            if (dir != null && dir.exists()) {
                plugin.getLogger().warning("[PVP] ⚠ 重试5次后目录仍残留于磁盘（可能被进程锁定）: "
                        + dir.getAbsolutePath());
            }
            return;
        }
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!dir.exists()) {
                plugin.getLogger().info("[PVP] 重试删除(" + attempt + "/5): " + dir.getName()
                        + " → 已不存在，✓ 删除成功");
                return;
            }
            long[] st = dirStats(dir);
            plugin.getLogger().info("[PVP] 重试删除(" + attempt + "/5): " + dir.getAbsolutePath()
                    + "（文件数=" + st[0] + "，大小=" + fmtSize(st[1]) + "）");
            List<String> failed = new ArrayList<>();
            deleteWorldFolder(dir, failed);
            if (!dir.exists()) {
                plugin.getLogger().info("[PVP] ✓ 第" + attempt + "次重试删除成功，磁盘无残留: "
                        + dir.getName());
            } else {
                plugin.getLogger().warning("[PVP] 第" + attempt + "次重试后仍残留（失败 "
                        + failed.size() + " 项）: " + dir.getAbsolutePath());
                scheduleDirRemovalRetry(dir, attempt + 1);
            }
        }, 100L * attempt);
    }

    /**
     * 清理历史回收站目录（pvp_arena_trash_*），避免磁盘无限增长。
     * best-effort，失败不阻断主流程。
     */
    private void cleanupOldTrashWorlds() {
        int cleaned = 0, left = 0;
        for (File f : listWorldFolders(PVP_WORLD_NAME + "_")) {
            if (!f.getName().contains("_trash_")) continue;
            long[] st = dirStats(f);
            plugin.getLogger().info("[PVP] 清理回收站目录: " + f.getAbsolutePath()
                    + "（文件数=" + st[0] + "，大小=" + fmtSize(st[1]) + "）");
            deleteWorldFolder(f);
            if (f.exists()) {
                left++;
                plugin.getLogger().warning("[PVP] ⚠ 回收站清理失败(目录仍被占用): "
                        + f.getAbsolutePath() + "，已安排自动重试");
                scheduleDirRemovalRetry(f, 1);
            } else {
                cleaned++;
                plugin.getLogger().info("[PVP] ✓ 回收站已删除: " + f.getName());
            }
        }
        if (cleaned > 0 || left > 0) {
            plugin.getLogger().info("[PVP] 回收站清理汇总: 成功=" + cleaned + "，待重试=" + left);
        }
    }

    /**
     * ★ 启动时清理历史残留的 PVP 世界目录（含新布局 world/dimensions/minecraft/ 下的）。
     * 旧实现只扫服务器根目录，1.20.4+ 新布局根本扫不到 → 磁盘上堆出 20+ 个 pvp_arena_* 目录。
     * 规则：凡是【未被加载】的 pvp_arena* 目录都视为残留 → 移入回收站（Windows 删除锁友好）。
     * world/dimensions/minecraft/ 下的 pvp_arena_* 全部属于一次性随机命名世界，删掉不影响任何在局对局。
     */
    private void cleanupStalePVPArenaWorlds() {
        int n = 0, left = 0;
        for (File f : listWorldFolders(PVP_WORLD_NAME)) {
            String name = f.getName();
            if (name.contains("_trash_")) continue;   // 回收站交给 cleanupOldTrashWorlds()
            if (Bukkit.getWorld(name) != null) continue; // 世界已加载 → 正在使用，跳过
            long[] st = dirStats(f);
            plugin.getLogger().info("[PVP] 清理残留PVP世界目录: " + f.getAbsolutePath()
                    + "（文件数=" + st[0] + "，大小=" + fmtSize(st[1]) + "）");
            // 启动阶段这些世界都未加载（上面已跳过已加载的），直接递归删除即可立即释放磁盘；
            // 若个别文件被占用删不掉，退回重命名移入回收站
            deleteWorldFolder(f);
            if (f.exists()) moveWorldToTrash(f);
            if (f.exists()) {
                left++;
                plugin.getLogger().warning("[PVP] ⚠ 残留目录未能删除，已安排自动重试: "
                        + f.getAbsolutePath());
                scheduleDirRemovalRetry(f, 1);
            }
            n++;
        }
        if (n > 0) {
            plugin.getLogger().info("[PVP] 共清理 " + n + " 个残留PVP世界目录（历史清理失效遗留），"
                    + "其中仍需重试=" + left);
        }
    }

    /**
     * 取消待执行的"空场冷却删除世界"任务（有人重新进入时调用）
     */
    private void cancelPendingDeletion() {
        if (pendingDeleteTask != null) {
            pendingDeleteTask.cancel();
            pendingDeleteTask = null;
        }
    }

    /**
     * 当竞技场世界内已无任何玩家时立即删除世界（"没人了就删除"）。
     * 下次 /pvp join 会随机重新生成地形，破坏/砍树的痕迹随删除完全复原，杜绝背图玩家单方面碾压。
     * ★ 2026-07-08：改为"无人即删"，取消原先的 5 分钟空场冷却（冷却期仍可被复用，与用户要求的
     *   "有玩家就复用、没人就删除"语义不一致）。
     * ★ 2026-09-28 修复"2人全下线却仍提示还有玩家驻场"：
     *   PlayerQuitEvent 处理过程中，world.getPlayers() 里【仍包含正在退出的玩家】，
     *   当场判定必然误报"仍有玩家在场" → 世界永远删不掉、日志天天喊"驻场"。
     *   现改为延后 1 tick（退出玩家已彻底移出世界）再判定，并把"到底还剩谁"打出来。
     */
    private void scheduleWorldDeletionIfEmpty() {
        // 延后一 tick 判定：断线/换世界要等事件处理完，玩家才真正从 world.getPlayers() 消失
        Bukkit.getScheduler().runTask(plugin, this::checkWorldEmptyAndDelete);
    }

    /**
     * 空场判定实体（延后一 tick 执行）：仍有人 → 打印剩余名单并保留世界；真的没人 → 立即删除。
     * ★ 第114批（2026-11-09 用户要求）："任何方式离场都删，和公开房间对齐。
     *   硬性条件只有一个：世界里没有 1 个玩家了就删。"
     *   旧实现只查公共世界 {@code pvpWorldName}，私人房世界（pvp_private_*）永远删不掉；
     *   现改为遍历所有 PVP 世界（公共 pvp_arena_* + 全部 pvp_private_*）逐个判定。
     * ★ 第123批再续4（2026-11-15 用户要求）：私人房间成员下线≠送客。
     * ★ 12-04 口径修正（用户定调）：保留期 = 房主【在世界内】的空闲时段——房主在世界内
     *   5 分钟没退场没邀请才送客（joinPrivateArena 计时器）；房主退场=世界空=立即解散删图，
     *   与公开房同口径（「房主在线但人已离开世界」不再是保留理由）。
     */
    private void checkWorldEmptyAndDelete() {
        for (World w : new ArrayList<>(Bukkit.getWorlds())) {
            if (!isPVPWorld(w)) continue;
            // ★ 第123批续19：pvp_test 是 PVPTestManager 专属的固定 30×30 靶场（FLAT 露天，
            //   仅启动时 ensurePVPTestWorldExists 创建一次，无「无人即删」语义，删了也不会
            //   自动重建 → 之后 /pvp test 恒报「测试场世界未加载」）。它只是恰好也用
            //   pvp_ 前缀才被旧逻辑误伤。此处白名单排除，绝不参与「无人即删」。
            if (w.getName().equals(PVPTestManager.PVP_TEST_WORLD_NAME)) continue;
            List<String> names = new ArrayList<>();
            for (Player p : w.getPlayers()) names.add(p.getName());
            // 仍有玩家滞留于该 PVP 世界内 → 保留世界（多人保护，后续进入直接加入战斗）
            if (!names.isEmpty()) {
                plugin.getLogger().info("[PVP] PVP世界 " + w.getName() + " 仍有玩家在场（"
                        + String.join(", ", names) + "），保留世界（后续进入直接加入战斗）");
                continue;
            }
            if (isPrivateRoomWorld(w.getName())) {
                // ★ 12-04 口径修正（用户定调）：所有房间玩家离场就解散删图删配置；
                //   私人房的「保留期」= 房主【在世界内】的空闲时段（房主在世界内 5 分钟
                //   没退场没邀请才送客，由 joinPrivateArena 计时器管）。世界已空 = 房主
                //   已退场 = 局已结束 → 立即解散，不再因「房主在线」保留（房主在线但
                //   人已离开世界 = 已退场，保留逻辑不成立）。
                String owner = privateRoomOwners.get(w.getName());
                if (owner != null) {
                    plugin.getLogger().info("[PVP] 私人房间 " + w.getName()
                            + " 已无玩家（房主已退场），立即解散删图（房主: " + owner + "）");
                    dissolvePrivateRoom(owner, null);
                } else {
                    plugin.getLogger().info("[PVP] 私人房间 " + w.getName()
                            + " 已无玩家（登记缺失），直接删图");
                    deletePVPWorld(w);
                }
                continue;
            }
            // ★ 公共世界已空但登记表还有人 → 说明是断线漏清理的"幽灵在场"，顺手清掉，
            //   否则下次 /pvp join 会误判"已有其他玩家在场"而复用一个空局。
            // ★ 第123批续18：逐个校验而非全量 clear —— 旧实现在删除某个 PVP 世界时
            //   把 inPVPArena 全清，会把「正站在【另一个】PVP 世界里的活跃玩家」也当成
            //   幽灵清掉 → 该玩家随后 /pvp leave 走 forceLeaveArena 时因 inPVPArena 已无
            //   登记而提前 return，背包还原/装备回收不执行 → PVP装备带出主城+背包空白。
            //   现只清「已下线 或 不在任何 PVP 世界」的残留；正站在某 PVP 世界里的玩家保留。
            if (!inPVPArena.isEmpty()) {
                List<String> ghosts = new ArrayList<>();
                List<String> active = new ArrayList<>();
                for (String reg : inPVPArena) {
                    Player pl = Bukkit.getPlayerExact(reg);
                    if (pl != null && pl.isOnline() && isPVPWorld(pl.getWorld())) {
                        active.add(reg);          // 正站在某 PVP 世界 → 不是幽灵，保留
                    } else {
                        ghosts.add(reg);         // 已下线 / 不在 PVP 世界 → 真幽灵
                    }
                }
                for (String g : ghosts) {
                    inPVPArena.remove(g);
                }
                if (!ghosts.isEmpty()) {
                    plugin.getLogger().warning("[PVP] ⚠ 公共世界 " + w.getName()
                            + " 已空，登记表幽灵残留: " + ghosts + " 已清理"
                            + (active.isEmpty() ? "" : "；仍在 PVP 世界的活跃玩家保留: " + active));
                } else {
                    plugin.getLogger().info("[PVP] 公共世界 " + w.getName()
                            + " 已空，登记表无幽灵残留（活跃玩家均在 PVP 世界: " + active + "）");
                }
            }
            plugin.getLogger().info("[PVP] PVP世界 " + w.getName()
                    + " 已无玩家，立即删除世界以释放资源（下次进入随机重生）");
            deletePVPWorld(w);
        }
    }

    /**
     * 卸载并删除PVP世界（含磁盘目录），下次进入将随机重新生成地形
     */
    private void deletePVPWorld(World world) {
        deletePVPWorld(world, true);
    }

    /**
     * 卸载并删除PVP世界（含磁盘目录），下次进入将随机重新生成地形。
     * ★ 2026-09-28 全链路日志加固：三步（卸载 → 目录清除 → 磁盘复核）逐步打印，
     *   每步以真实返回值/exists() 为准；卸载失败先清人并延迟重试，绝不再出现
     *   "日志说删除成功、世界却安安稳稳躺在磁盘上"的假成功。
     *
     * @param allowUnloadRetry 卸载失败时是否允许5秒后重试一次（防递归套娃，仅一层）
     */
    private void deletePVPWorld(World world, boolean allowUnloadRetry) {
        if (world == null) return;
        String worldName = world.getName();
        // ★ 世界销毁：清空本局所有玩家战绩(击杀/死亡)与死亡榜（仅此时才清战机）
        //   ★ 第106批：公共/私人分流——私人房删图只清私人榜，绝不能误清公共竞技场战绩
        if (isPrivateRoomWorld(worldName)) {
            clearPrivateRoomStats();
        } else {
            pvpKills.clear();
            pvpDeaths.clear();
            scoreEntries.clear();
            pvpScoreboard = null;
        }
        // ★ 第121批续8：世界解散 → 全部玩家盾牌违规计数清零（三振清零条件②）
        shieldViolations.clear();

        // ★ 2026-12-07 用户定调（问题4+6）：PVP连杀记录与奖励待领状态跟房间共存亡——
        //   清零条件B（房间解散/世界销毁）→ 本房全部玩家的连杀会话/连杀播报标记/
        //   保命符激活态/七类奖励已领标记一次性清零，下一局进新房重新起算、重新可领。
        //   （清零条件A——玩家死亡——已在 onPlayerDeath 内对受害者实现。）
        //   ★ 先取名单再遣返：下面 teleport 之后 world.getPlayers() 就空了。
        List<String> roomPlayers = new ArrayList<>();
        for (Player p : world.getPlayers()) roomPlayers.add(p.getName());
        if (!roomPlayers.isEmpty()) {
            arenaKillSessions.keySet().removeAll(roomPlayers);
            arenaTripleAnnounced.removeAll(roomPlayers);
            totemActive.removeAll(roomPlayers);
            givenExplosiveBow.removeAll(roomPlayers);
            givenPiercingBow.removeAll(roomPlayers);
            givenFireBow.removeAll(roomPlayers);
            givenGlowBow.removeAll(roomPlayers);
            givenHealPotion.removeAll(roomPlayers);
            givenTotem.removeAll(roomPlayers);
            givenTeleportScroll.removeAll(roomPlayers);
            givenPotatoMine.removeAll(roomPlayers);
            lookModePlayers.removeAll(roomPlayers);
        }
        // ★ 土豆雷：世界销毁时清理所有残留雷
        potatoMines.clear();

        // 兜底：把仍在世界内的玩家送回主世界。
        // ★ 若取到的落点本身还在本世界内（复活点被锁在竞技场），必须强制改用主世界出生点，
        //   否则玩家传了等于没传 → unloadWorld 必失败 → 目录删不掉 → 假"删除成功"。
        World main = Bukkit.getWorlds().get(0);
        for (Player p : new ArrayList<>(world.getPlayers())) {
            Location dest = getBedOrSpawnLocation(p);
            if (dest == null || dest.getWorld() == null || dest.getWorld().equals(world)) {
                dest = main.getSpawnLocation();
            }
            p.teleport(dest);
            p.sendMessage("§e[PVP] 竞技场已关闭，你被传回主世界");
        }

        // ★ 卸载前先取真实世界目录：unload 后 Bukkit.getWorld() 返回 null，
        //   而新布局下根目录根本不存在该文件夹（旧实现取根目录路径 → exists() 恒 false → 从不删除）
        File worldFolder = world.getWorldFolder();
        long[] preStats = (worldFolder != null && worldFolder.exists()) ? dirStats(worldFolder) : null;
        plugin.getLogger().info("[PVP] ==== 开始删除PVP世界 " + worldName
                + " | 目录=" + (worldFolder == null ? "(未知)" : worldFolder.getAbsolutePath())
                + (preStats == null ? "" : " | 文件数=" + preStats[0] + " 大小=" + fmtSize(preStats[1])));

        // 步骤1：卸载世界（★ 旧实现忽略返回值，卸载失败也照样往下"删"）
        boolean unloaded = Bukkit.unloadWorld(world, false); // false=不保存（即将删除，避免残留破坏的地形）
        if (unloaded) {
            plugin.getLogger().info("[PVP] 步骤1/3 卸载世界成功: " + worldName);
        } else {
            List<String> still = new ArrayList<>();
            for (Player q : world.getPlayers()) still.add(q.getName());
            plugin.getLogger().warning("[PVP] 步骤1/3 ⚠ 卸载世界失败: " + worldName
                    + "，仍在场玩家=" + still + " → 暂停删除（目录属于运行中的世界，强删会出脏数据）");
            if (allowUnloadRetry) {
                // 5秒后复核：世界空了就重试完整删除；已卸载就直接清目录；还有人则放弃等下次空场
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    World again = Bukkit.getWorld(worldName);
                    if (again == null) {
                        plugin.getLogger().info("[PVP] 延迟复核: 世界 " + worldName + " 已卸载，继续清理其目录");
                        File f = resolveWorldFolder(worldName);
                        if (f != null && f.exists()) moveWorldToTrash(f);
                    } else if (again.getPlayers().isEmpty()) {
                        plugin.getLogger().info("[PVP] 延迟复核: 世界 " + worldName + " 已无人，重试删除");
                        deletePVPWorld(again, false);
                    } else {
                        plugin.getLogger().warning("[PVP] 延迟复核: 世界 " + worldName
                                + " 仍有玩家 " + again.getPlayers().size() + " 人，放弃删除（下次空场时再删）");
                    }
                }, 100L);
            }
            resetMatchLock();
            return;
        }

        // 步骤2：定位并清除目录（unload 后 getWorldFolder 可能失效 → resolveWorldFolder 兜底）
        if (worldFolder == null || !worldFolder.exists()) {
            File resolved = resolveWorldFolder(worldName);
            plugin.getLogger().info("[PVP] 步骤2/3 getWorldFolder 不可用，改用 resolveWorldFolder 解析: "
                    + (resolved == null ? "(null)" : resolved.getAbsolutePath()));
            worldFolder = resolved;
        }
        if (worldFolder == null || !worldFolder.exists()) {
            plugin.getLogger().info("[PVP] 步骤2/3 目标目录不存在，无需删除: " + worldName);
        } else {
            moveWorldToTrash(worldFolder); // 内部含：统计 → 重命名/删除 → 回收站即删 → 失败自动重试
        }

        // ★ 世界销毁 → 重置本局公平锁定，下一局首位玩家重新定死附魔
        resetMatchLock();

        // 步骤3：磁盘复核——结论以 exists() 为唯一依据，不再无凭据打印"已删除"
        boolean stillThere = worldFolder != null && worldFolder.exists();
        if (!stillThere) {
            plugin.getLogger().info("[PVP] 步骤3/3 ✓ 磁盘复核通过：PVP世界目录已彻底删除（"
                    + worldName + "），下次进入将随机重新生成地形");
        } else {
            plugin.getLogger().warning("[PVP] 步骤3/3 ⚠ 磁盘复核未通过：目录仍在磁盘上！"
                    + worldFolder.getAbsolutePath() + "（已安排自动重试删除，删不掉会持续告警）");
        }
    }

    /**
     * 在创建全新 PVP 世界前，彻底删除磁盘上可能残留的旧世界目录。
     * ★ 必要性：旧版本曾对出生点执行 setSpawnLocation 并对周边强制造陆（小岛），
     *   若上次删除因 Windows 文件锁而失败，createWorld() 会误加载到该旧世界
     *   （出生点被锁定为 0,0、地形被切成小岛）。这里用重命名+重试确保目录真正消失，
     *   保证每次进入都是 MC 自然生成的全新主世界，自然出生点完全由 MC 决定。
     */
    /**
     * best-effort 清理指定名字的世界目录：先移入回收站（绕开 Windows 删除锁），失败不抛异常。
     * ★ 即便清理失败（如文件锁），调用方也已改用全新随机世界名，不影响本次生成。
     */
    private void deleteWorldFolderIfExists(String name) {
        if (name == null) return;
        File folder = resolveWorldFolder(name);
        if (folder == null || !folder.exists()) {
            plugin.getLogger().info("[PVP] best-effort 清理上一次世界目录: " + name
                    + " → 目录不存在（" + (folder == null ? "无法解析路径" : folder.getAbsolutePath()) + "），跳过");
            return;
        }
        long[] st = dirStats(folder);
        plugin.getLogger().info("[PVP] best-effort 清理上一次世界目录: " + folder.getAbsolutePath()
                + "（文件数=" + st[0] + "，大小=" + fmtSize(st[1]) + "）");
        moveWorldToTrash(folder);
        if (folder.exists()) {
            plugin.getLogger().warning("[PVP] ⚠ 上一次世界目录仍残留（已安排自动重试）: "
                    + folder.getAbsolutePath());
        } else {
            plugin.getLogger().info("[PVP] ✓ 上一次世界目录已清除: " + name);
        }
    }

    /**
     * 异步非阻塞预生成出生点周边区块（半径 radius 个区块）。
     * ★ 关键修复（2026-07-08）：原实现在主线程同步 loadChunk 81 个区块，
     *   导致单次创建世界总阻塞主线程 >10s，触发 Paper Watchdog 超时（"The server has not responded for 10 seconds"）。
     *   改为通过 Paper 的 getChunkAtAsync 全部异步派发，主线程瞬间返回，区块在后台线程生成，
     *   既不卡死服务器也保留了"出生点周边地形就绪"的意图。
     *   出生点所在区块已由 Bukkit.createWorld 加载（即 createWorld 耗时约 8s 的由来），
     *   因此 joinArena 的出生点脚下检查不会触发额外同步加载。
     */
    private void preGenerateSpawnChunks(World world, int radius) {
        int cx = world.getSpawnLocation().getBlockX() >> 4;
        int cz = world.getSpawnLocation().getBlockZ() >> 4;
        int n = 0;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                final int x = cx + dx, z = cz + dz;
                try {
                    // 异步非阻塞生成：true=强制生成；回调仅用于异常兜底，绝不阻塞主线程
                    world.getChunkAtAsync(x, z, true, chunk -> {});
                    n++;
                } catch (Exception e) {
                    plugin.getLogger().warning("[PVP] 触发异步生成区块失败: " + x + "," + z);
                }
            }
        }
        plugin.getLogger().info("[PVP] 已派发 " + n + " 个区块异步预生成（后台进行，不阻塞主线程，避免 Watchdog 超时）");
    }



    /**
     * 判断方块是否为流体（水/熔岩），流体上不适合作为安全出生地面
     */
    private boolean isFluid(Material type) {
        return type == Material.WATER || type == Material.LAVA;
    }


    /**
     * 获取指定列从顶部向下的第一个非空气、非流体方块 Y 坐标（用于确定出生点地形高度）
     */
    private int getTopSolidY(World world, int x, int z) {
        for (int y = 255; y >= 1; y--) {
            Material t = world.getBlockAt(x, y, z).getType();
            if (!t.isAir() && t != Material.WATER && t != Material.LAVA) return y;
        }
        return 64;
    }


    // ==================== GUI关闭事件（防止ESC跳过装备选择）====================

    /**
     * ★ 关键安全补丁：装备选择GUI关闭事件
     *
     * 漏洞：玩家打开装备GUI后按ESC关闭 → 跳过confirmEquipment() →
     *       原背包未被备份/清空 → 玩家带着自己的神装进PVP战斗
     *
     * 修复：检测到装备GUI被关闭时，
     *   - 若玩家已确认过装备 → 正常（可能是其他背包操作）
     *   - 若未确认 → 立即遣返回主世界 + 清理状态（不给作弊机会）
     */
    @EventHandler
    public void onInventoryClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player)) return;
        Player player = (Player) event.getPlayer();
        String title = event.getView().getTitle();

        if (!EQUIPMENT_GUI_TITLE.equals(title)) return;
        if (!inPVPArena.contains(player.getName())) return;

        // 程序内重开装备GUI（切换档位）导致的旧GUI关闭，忽略，不遣返
        if (guiReopening.remove(player.getName())) return;

        // ★ 宽限期：GUI 刚打开后短时间内（世界加载/过渡导致的瞬时关闭）视为误触，
        //   忽略遣返，并在玩家当前未打开任何 GUI 时延迟自动重开，让其能正常选装备。
        Long openedAt = guiOpenedMillis.get(player.getName());
        if (openedAt != null
                && System.currentTimeMillis() - openedAt < EQUIPMENT_SELECT_GRACE_MILLIS) {
            plugin.getLogger().info("[PVP] 玩家 " + player.getName()
                    + " 装备GUI在宽限期内关闭，疑似过渡误触，延迟自动重开");
            int cnt = graceReopenCount.getOrDefault(player.getName(), 0);
            if (cnt < 4) {
                graceReopenCount.put(player.getName(), cnt + 1);
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    if (inPVPArena.contains(player.getName())
                            && !equipmentConfirmed.contains(player.getName())
                            && player.isOnline()
                            && (player.getOpenInventory() == null
                                || player.getOpenInventory().getType()
                                    == org.bukkit.event.inventory.InventoryType.CRAFTING)) {
                        openEquipmentSelection(player);
                    }
                }, 5L);
            }
            return;
        }

        // ★★★ 核心改进：基于确定性状态判断，而非猜测关闭原因 ★★★
        //
        // 方案：检查玩家是否已在装备GUI中操作过（equipInteracted 有值）
        //   - 已操作过 → 玩家在浏览/切换，自动重开 GUI（不遣返）
        //   - 从未操作 → 玩家直接跳过了（ESC/未交互），执行遣返
        //
        // 同时配合超时安全网（onPlayerEnterPVPWorld 中注册60秒定时器），
        // 防止玩家一直开着 GUI 不操作也不退出

        // ★ 关键修复：确认过装备（equipmentConfirmed 有值）也绝不能遣返。
        if (equipmentConfirmed.contains(player.getName())) {
            plugin.getLogger().info("[PVP] 玩家 " + player.getName()
                    + " 已确认装备但GUI关闭，忽略（不遣返）");
            return;
        }

        // 玩家已在GUI中操作过（点过附魔/盾牌/食物/确认）→ 自动重开GUI让其继续或点确认
        if (equipInteracted.contains(player.getName())) {
            plugin.getLogger().info("[PVP] 玩家 " + player.getName()
                    + " 已操作装备GUI但未确认就关了，自动重开");
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (inPVPArena.contains(player.getName())
                        && !equipmentConfirmed.contains(player.getName())
                        && player.isOnline()) {
                    openEquipmentSelection(player);
                    player.sendMessage("§e[PVP] §7请点击 §a确认按钮 §7完成装备选择");
                }
            }, 5L); // 5 tick (~250ms) 延迟确保关闭事件完成
            return;
        }

        // 从未选择任何档位 → 视为跳过/ESC，遣返
        plugin.getLogger().info("[PVP] 玩家 " + player.getName()
                + " 未选择任何装备就关闭了PVP装备GUI，执行遣返");

        // 还原原背包（进入时已清空）
        restoreInventory(player);

        // 清理状态并取消超时定时器
        inPVPArena.remove(player.getName());
        cancelKickTimeout(player.getName());

        // ★ 关键修复：遣返前必须清除PVP战绩榜，否则玩家回到主世界
        //   仍携带榜单（onPlayerChangedWorld 触发 forceLeaveArena 时会因
        //   inPVPArena 已移除而提前 return，导致 cleanupPlayerStats 不被调用）。
        cleanupPlayerStats(player);

        // 延迟一帧传回主世界（避免与关闭事件冲突）
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.isOnline()) {
                player.teleport(getBedOrSpawnLocation(player));
                player.sendMessage("§c§l[PVP] §c你未确认装备选择，已被遣返回主世界");
                player.sendMessage("§7提示：进入PVP后必须选择并确认装备才能开始战斗");
                player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0f, 1.0f);
            }
        });
    }

    // ==================== 进入流程 ====================

    /**
     * 玩家进入PVP世界（由 PlayerChangedWorldEvent 触发 或 /pvp join 命令调用）
     *
     * 新流程：
     * 1. 标记进入状态
     * 2. 先打开装备选择GUI（此时玩家仍持有原背包！）
     * 3. 待玩家确认后才备份+清空+发装备
     */
    public void onPlayerEnterPVPWorld(Player player) {
        String playerName = player.getName();

        // ★ 懒重载：玩家进出竞技场时检查 pvp 配置文件是否被修改
        plugin.getCustomModeManager().checkAndReloadConfigs();

        if (inPVPArena.contains(playerName)) {
            return; // 已经在流程中，防止重复触发
        }

        // ★ 第122批：私人陪练 password 房间——非 `/pvp join [code] [password]` 入口落地的玩家，
        //   先输密码（聊天框监听）再走后续选装流程；输密码期间无敌（见 onEntityDamage），
        //   错5次弹回出生点。命令入口（passwordVerified）已校验过密码，不再拦。
        //   提前 return：不登记 inPVPArena、不清背包、不开选装 GUI、不启动 60 秒踢人计时，
        //   输对后由 handlePasswordInput 放行重走本流程。
        // ★ 续25（靶场空背包根因，2026-11-18）：pvp_test 靶场世界由 PVPTestManager 独占管理背包。
        //   此前 isPVPWorld 匹配 pvp_ 前缀把 pvp_test 也接管，本系统 onPlayerEnterPVPWorld 会
        //   backupInventory(skipDb=false 写 DB)+clearInventory+选装GUI，与 PVPTestManager.startTest
        //   的备份/清空/发装备互相踩踏，还原时本系统读 DB 旧坏备份 → 死亡/离场还原空白背包。
        //   靶场背包全程交给 PVPTestManager，本系统对 pvp_test 世界直接放行。
        String worldName = player.getWorld().getName();
        if (PVPTestManager.PVP_TEST_WORLD_NAME.equals(worldName)) {
            plugin.getLogger().info("[PVP] 玩家 " + playerName + " 进入靶场世界 " + worldName
                    + "，背包由 PVP测试系统独占管理，本系统跳过备份/清空/选装");
            return;
        }
        // ★ 第125批：room 房间——开局前落地只登记等待，不走选装流程（等队长 /pvp room start）
        if (isRoomWorld(worldName)) {
            RoomInfo room = roomByWorld.get(worldName);
            if (room != null && !room.started) {
                room.members.add(playerName);
                roomByPlayer.put(playerName, room);
                roomWaiting.add(playerName);
                player.sendMessage("§6§l[PVP房间] 已在房间 " + room.code + "，等待队长开始游戏");
                plugin.getLogger().info("[PVP房间] " + playerName + " 落地等待开局（房码 " + room.code + "）");
                return;
            }
        }
        if (isPrivateRoomWorld(worldName)
                && passwordRoomPwd.containsKey(worldName)
                && !passwordRoomPwd.get(worldName).isEmpty()
                && !passwordVerified.contains(playerName)) {
            passwordPending.put(playerName, worldName);
            passwordInvulnerable.add(playerName);
            passwordWrongCount.put(playerName, 0);
            // ★ 同步登记 ChatInputManager 状态：Main.onChat 只拦 isInFlow 的玩家，
            //   不登记则密码消息会被当普通聊天发出去（本流程靠聊天框监听输密码）。
            plugin.getChatInput().getState(player).type =
                    ChatInputManager.InputType.PVP_PASSWORD;
            player.sendMessage("§6§l[PVP] 这是私人陪练房间，请在聊天框输入密码后开始练习");
            player.sendMessage("§7（输密码期间无敌；输错5次将弹回出生点；输入 取消 可离开）");
            return;
        }
        // 已通过命令校验的玩家落地放行，标记用后即清（下次进房若再非命令入口仍会被拦）
        passwordVerified.remove(playerName);

        // 标记进入PVP世界
        inPVPArena.add(playerName);
        // ★ 2026-12-13 连杀继承修复：进新竞技场清旧连杀会话（上一局残留不继承）
        arenaKillSessions.remove(playerName);
        arenaTripleAnnounced.remove(playerName);
        // ★ 2026-12-13 升级进度继承修复：进新竞技场清旧升级进度（换新房间不继承）
        if (upgradeProgress.containsKey(playerName)) {
            plugin.getLogger().info("[PVP] 玩家 " + playerName + " 进入新竞技场，升级进度归零（原=" + upgradeProgress.get(playerName) + "）");
            upgradeProgress.remove(playerName);
            lastUpgradeStage.remove(playerName);
        }
        // ★ 2026-12-09 观赏模式：cfg.look=true → 加入观赏模式集合（不得互掐）
        //   cfg.look=false → 强制清除旧标记（防止上一局观赏模式残留导致普通房被免疫）
        PVPCustomModeManager.CustomConfig joinCfg = customCfg.get(playerName);
        if (joinCfg != null && joinCfg.look) {
            lookModePlayers.add(playerName);
            player.sendMessage("§b§l[PVP] §f你已进入观赏模式——仅观赏地形，不得互掐");
        } else {
            lookModePlayers.remove(playerName);
        }
        // ★ 第124批续7：加入竞技场那一刻立即读成就进场快照（公开/私人房都走这里）。
        //   此刻背包未清、玩家未穿插件装备，obtain_armor 等装备成就不可能 done，
        //   快照收录的 done=true 才是「加入竞技场之前真正手打过的成就」。
        //   用户定调：「哪怕上一秒刚完成成就，下一秒加竞技场，他都不应该被定时器打中」
        //   ——快照必须在此刻读，confirmEquipment 不再强制重建（否则会抹掉进场后
        //   到发放前这段窗口里玩家自己手打的成就）。
        if (plugin.achievementEffectGuard != null) {
            plugin.achievementEffectGuard.forceSnapshotBeforeEquip(player);
        }
        registerPlayerStats(player);
        equipmentConfirmed.remove(playerName);

        // ★ 第120批：徒手模式（本局全局）→ 不发统一PVP装备、不弹选装GUI，玩家空手发育
        // ★ 12-04 修复：徒手=「空手进场」——仍备份并清空原背包（玩家不带自己装备进场，
        //   在 PVP 世界捡材料自己造），此前直接 return 连背包都不清（用户实测：
        //   直开房徒手模式没清背包，玩家自带全套钻石进场，违背「徒手」语义）。
        if (bareHandsGlobal || bareHandsPlayers.contains(playerName)) {
            bareHandsPlayers.add(playerName);
            backupInventory(player, isPrivateRoomWorld(player.getWorld().getName()));
            clearInventory(player);
            equipmentConfirmed.add(playerName);
            cancelKickTimeout(playerName);
            player.sendMessage("§e[PVP] 徒手模式：已清空背包空手进场，不发统一装备，靠自己发育");
            plugin.getLogger().info("[PVP] 玩家 " + playerName + " 徒手模式：已备份清空背包，空手进场（跳过选装GUI与发装备）");
            return;
        }

        // ★ 进入竞技场立即备份并清空原背包，防止玩家用自带装备战斗
        //   私人房间与主竞技场共享同一份 DB 备份列，跳过 DB 备份（只存内存），
        //   避免私人房的备份覆盖主竞技场备份、断线还原串场（pvp.md 第一关要求）。
        backupInventory(player, isPrivateRoomWorld(player.getWorld().getName()));
        clearInventory(player);

        // ★ 2026-12-09 观赏模式：跳过选装 GUI，直接标记已确认（观赏者不参与战斗，无需装备）
        if (lookModePlayers.contains(playerName)) {
            equipmentConfirmed.add(playerName);
            cancelKickTimeout(playerName);
            player.sendMessage("§b§l[PVP] 观赏模式已就绪——仅观赏地形，不受伤害");
            plugin.getLogger().info("[PVP] 观赏模式玩家 " + playerName + " 跳过选装GUI，直接就绪");
            return;
        }

        // 打开装备选择GUI
        openEquipmentSelection(player);

        // ★ 注册超时安全网：60秒内必须确认，否则自动遣返
        scheduleKickTimeout(playerName);

        player.sendMessage("§a§l欢迎来到PVP竞技场!");
        player.sendMessage("§7请先选择你的装备套装，确认后将发放PVP装备");
        player.sendMessage("§e§l★ 选装期间免疫一切伤害，请放心选择");
        player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.0f);

        plugin.getLogger().info("[PVP] 玩家 " + playerName + " 进入PVP竞技场（已备份清空原背包，等待选装备）");
    }

    /**
     * 执行"确认装备"步骤：发放PVP装备
     * 由装备GUI的确认按钮和一键装备按钮触发
     */
    public void confirmEquipment(Player player) {
        String playerName = player.getName();
        if (!inPVPArena.contains(playerName)) return;
        if (equipmentConfirmed.contains(playerName)) return;

        // ★ 第124批续7：快照已在 onPlayerEnterPVPWorld（加入竞技场那一刻）建好，
        //   此处不再强制重建。续4 的强制重建会抹掉「进场后→发放装备前」这段窗口里
        //   玩家自己手打完成的成就（用户定调：上一秒刚完成成就、下一秒加竞技场，
        //   定时器也不应该打中他）——快照必须保留加入竞技场那一刻的真实状态。

        // 此时背包已在进入时清空，直接发放PVP装备
        equipFullSet(player);

        // 标记已完成装备确认 + 取消超时定时器
        equipmentConfirmed.add(playerName);
        cancelKickTimeout(playerName);

        // ★ 永久锁定：记录确认状态和选装结果，退出再进入也不能重新选装
        permanentlyConfirmed.add(playerName);
        savedSelections.put(playerName, new SavedSelection(
                selWeaponTier.getOrDefault(playerName, 0),
                selArmorTier.getOrDefault(playerName, 0),
                selRangedWeapon.getOrDefault(playerName, 0),
                selEnchant.getOrDefault(playerName, false),
                selShield.getOrDefault(playerName, true),
                selFood.getOrDefault(playerName, FOOD_DEFAULT)
        ));

        player.sendMessage("§a§l装备已就绪，开始战斗!");
        player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1.0f, 1.0f);
        plugin.getLogger().info("[PVP] 玩家 " + playerName + " 装备确认完毕");
    }

    // ==================== 退出流程（统一出口）====================

    /**
     * 强制离开竞技场 — 所有退场的唯一入口
     *
     * 无论通过什么方式离开（命令、传送、死亡、掉线），都调用此方法：
     * 1. 回收所有PVP专属装备
     * 2. 还原入场时的背包数据
     * 3. 清理状态标记

    // ==================== 超时安全网 ====================

    /**
     * 注册装备选择超时定时器：玩家进入PVP后N秒未确认则自动遣返
     */
    private void scheduleKickTimeout(String playerName) {
        cancelKickTimeout(playerName); // 先取消已有的（防止重复注册）
        // ★ 12-04 计时修复（用户实测 tick 调整 → 超时失真）：旧实现
        //   EQUIPMENT_SELECT_TIMEOUT_SECONDS * 20L = tick 计数，服务器 tick 速率
        //   不是恒定 20/s（实测 1 tick/秒时 60 秒超时拉长成 20 分钟，玩家一直赖在
        //   PVP 房间）。改为读系统真实时间截止点 deadline，轮询任务只到点检查，
        //   tick 快慢不干涉时长。
        final long deadline = System.currentTimeMillis()
                + EQUIPMENT_SELECT_TIMEOUT_SECONDS * 1000L;
        // holder 数组绕开 javac「lambda 自引用被声明变量」DA 限制
        final BukkitTask[] taskBox = new BukkitTask[1];
        taskBox[0] = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            if (System.currentTimeMillis() < deadline) return; // 未到点
            if (kickTimeoutTasks.remove(playerName) != null) taskBox[0].cancel();
            if (inPVPArena.contains(playerName) && !equipmentConfirmed.contains(playerName)) {
                Player p = Bukkit.getPlayerExact(playerName);
                plugin.getLogger().info("[PVP] 超时遣返: " + playerName
                        + " 进入PVP超过 " + EQUIPMENT_SELECT_TIMEOUT_SECONDS + "秒未确认装备");
                // 超时未确认：还原原背包并送走
                if (p != null && p.isOnline()) {
                    restoreInventory(p);
                }
                inPVPArena.remove(playerName);
                cleanupPlayerStats(p);
                guiReopening.remove(playerName);
                guiOpenedMillis.remove(playerName);
                graceReopenCount.remove(playerName);
                selEnchant.remove(playerName);
                selShield.remove(playerName);
                selFood.remove(playerName);
                selWeaponTier.remove(playerName);
                selRangedWeapon.remove(playerName);
                selArmorTier.remove(playerName);
                equipInteracted.remove(playerName);
                customCfg.remove(playerName);
                bareHandsPlayers.remove(playerName);
                noBuildPlayers.remove(playerName);
                customKillsToSwap.remove(playerName);
                if (p != null && p.isOnline()) {
                    p.closeInventory();
                    p.teleport(getBedOrSpawnLocation(p));
                    p.sendMessage("§c§l[PVP] §c装备选择超时（" + EQUIPMENT_SELECT_TIMEOUT_SECONDS + "秒），已被自动遣返");
                    p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0f, 1.0f);
                }
            }
        }, 20L, 20L); // 轮询周期 1 秒（判定全交给 deadline，tick 快慢不干涉时长）
        kickTimeoutTasks.put(playerName, taskBox[0]);
    }

    /**
     * 取消玩家的装备选择超时定时器（确认/正常退出时调用）
     */
    private void cancelKickTimeout(String playerName) {
        BukkitTask task = kickTimeoutTasks.remove(playerName);
        if (task != null && !task.isCancelled()) {
            task.cancel();
        }
    }

    /**
     * 强制离开竞技场 — 所有退场的唯一入口
     *
     * @param player       玩家对象（可能在线也可能离线——离线时只清理状态+存DB标记）
     * @param isDisconnect 是否为掉线场景。★续17起：断线也当场回收装备+还原背包
     *                     （PlayerQuitEvent 里 player 仍在线，setContents 立即生效并
     *                     随玩家数据持久化）；isDisconnect 仅影响日志口径与观赛模式还原。
     */
    public void forceLeaveArena(Player player, boolean isDisconnect) {
        String playerName = player.getName();

        // ★ 第125批订正3：room 房间钩子上移到 inPVPArena 检查【之前】——
        //   room 纯登记制玩家不在 inPVPArena 也不在 PVP 世界，旧位置在检查之后
        //   永远走不到（/pvp leave room 实测报「你不在PVP竞技场中」且人没被传送走）。
        //   roomByPlayer 不依赖玩家当前世界，传送离场/断线/死亡离场都命中。
        RoomInfo room = roomByPlayer.remove(playerName);
        if (room != null) exitRoom(room, playerName);

        if (!inPVPArena.contains(playerName)) return;

        // ★ 私人房间（pvp.md 第一关）：私人竞技场也算竞技场，受 /pvp leave 管辖。
        //   ★ 第123批再续4（2026-11-15 用户要求）：私人房间其他成员下线不代表可以送客。
        //     只有满足以下任一条件才解散：① 空场超 5 分钟无人加入（joinPrivateArena
        //     的 5 分钟计时兜底）。
        //   ★ 第123批再续5（2026-11-15 用户定调）：房主离线分两路——
        //     房内还有其他玩家 → 抽签抽 1 名继任房主，房间继承（不送客）；
        //     房内只剩房主一人 → 解散。普通成员离场绝不触发解散/继任。
        if (isPrivateRoomWorld(player.getWorld().getName())) {
            String owner = privateRoomOwners.get(player.getWorld().getName());
            if (owner != null && owner.equals(playerName)) {
                // 房主离场：先看房内还有没有别的玩家
                List<String> others = new ArrayList<>();
                for (Player pl : player.getWorld().getPlayers()) {
                    if (!pl.getName().equals(playerName)) others.add(pl.getName());
                }
                if (others.isEmpty()) {
                    // 只剩房主一人 → 解散（excludeName=离场房主本人，不对其发遣返消息）
                    dissolvePrivateRoom(owner, playerName);
                } else {
                    // 房内有人 → 抽签抽 1 名继任房主，房间继承
                    String successor = others.get(new java.util.Random().nextInt(others.size()));
                    privateRooms.remove(owner);
                    privateRooms.put(successor, player.getWorld().getName());
                    privateRoomOwners.put(player.getWorld().getName(), successor);
                    plugin.getLogger().info("[PVP私人房间] 房主 " + owner
                            + " 离场，房内还有 " + others.size() + " 名玩家，抽签继任房主: "
                            + successor + "（房间 " + player.getWorld().getName() + " 继承）");
                    for (String nm : others) {
                        Player pl = Bukkit.getPlayerExact(nm);
                        if (pl != null && pl.isOnline()) {
                            pl.sendMessage("§e§l[PVP] §f原房主 " + owner
                                    + " 已离开，房主已移交给 " + successor
                                    + "，房间继续保留");
                        }
                    }
                }
            }
        }

        // ★ 第123批续17（2026-11-17 用户要求）：回收PVP装备 + 还原背包，不再跳过断线。
        //   旧逻辑断线时两处都被 isDisconnect 跳过 → PVP装备留在身上被带出主城（触发
        //   残骸裹身成就），且原背包从未还原（空白背包，必须靠定时备份找回）。
        //   实测断线瞬间 PlayerQuitEvent 里 player 仍在线，setContents 立即生效并随
        //   玩家数据一起持久化；onPlayerJoin 的 DB 还原路径保留作兜底（防极端时序）。
        if (player.isOnline()) {
            // 先回收PVP专属装备（回收物返还背包空槽，防吞物），再还原原背包
            回收PVPEquipment(player, true);
            restoreInventory(player);
            player.sendMessage("§e§l你已离开PVP竞技场，背包已恢复");
            player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1.0f, 1.0f);
        } else {
            // 真离线（对象已不可用）：确保备份已在DB中（下次onPlayerJoin时还原）
            plugin.getLogger().warning("[PVP] 玩家 " + playerName + " 断线时对象已离线，依赖DB备份下次登录还原");
        }

        // ★ 还原观赛前的游戏模式（避免把观察者模式一路带到主世界）
        GameMode backMode = spectatorBackups.remove(playerName);
        if (backMode != null && !isDisconnect && player.isOnline()
                && player.getGameMode() == GameMode.SPECTATOR) {
            // ★ 兜底：还原目标为观察者或创造时一律回生存（退出观赛绝不回创造，防止作弊）
            GameMode restore = (backMode == GameMode.SPECTATOR
                    || backMode == GameMode.CREATIVE) ? GameMode.SURVIVAL : backMode;
            player.setGameMode(restore);
        }

        // 清理所有状态（含取消超时定时器）
        inPVPArena.remove(playerName);
        passwordPending.remove(playerName);
        passwordInvulnerable.remove(playerName);
        passwordWrongCount.remove(playerName);
        equipmentConfirmed.remove(playerName);
        // ★ 续17：inventoryBackups 在上方 restoreInventory 里已 remove；此处仅防泄漏兜底
        inventoryBackups.remove(playerName);
        guiReopening.remove(playerName);
        guiOpenedMillis.remove(playerName);
        graceReopenCount.remove(playerName);
        selEnchant.remove(playerName);
        selShield.remove(playerName);
        selFood.remove(playerName);
        selWeaponTier.remove(playerName);
        selArmorTier.remove(playerName);
        equipInteracted.remove(playerName);
        cancelKickTimeout(playerName);
        // ★ 第114批：原"击杀归因留痕"字段已删除，无需清理。
        cleanupPlayerStats(player);

        plugin.getLogger().info("[PVP] 玩家 " + playerName + " 离开PVP竞技场"
                + (isDisconnect ? "（断线）" : ""));

        // ★ 12-04（用户口径：所有房间玩家离场即解散；私人房空闲5分钟才送客）：
        //   公开竞技场玩家全离场 → 世界立即删（scheduleWorldDeletionIfEmpty）→ resetMatchLock，
        //   本处兜底重置无副作用；但私人房保留期（等 /tpahere 加入）世界里无人 ≠ 局结束，
        //   此时 resetMatchLock 会清掉房主配好的 customCfg——保留期内有人加入就拿不到配置。
        //   故：还有保留中的私人房（privateRooms 非空）→ 局还在，不重置。
        boolean anyPvpWorldAlive = false;
        for (World w : Bukkit.getWorlds()) {
            if (isPVPWorld(w) && !w.getPlayers().isEmpty()) { anyPvpWorldAlive = true; break; }
        }
        if (!anyPvpWorldAlive && privateRooms.isEmpty()) resetMatchLock();

        // 注：世界"无人即删"的判定已统一移至 onPlayerChangedWorld / onPlayerQuit 中、
        //     在玩家【实际离开世界后】再调用 scheduleWorldDeletionIfEmpty()，
        //     避免死亡/传送尚未完成时就误判"仍在场"而漏删。
    }

    /**
     * 玩家退出PVP世界（由 PlayerChangedWorldEvent 触发）
     */
    public void onPlayerExitPVPWorld(Player player) {
        // 强制离开（内部已统一触发空场冷却删除逻辑）
        forceLeaveArena(player, false);
    }

    /**
     * 玩家切换世界事件 — 进入/离开PVP世界时触发装备选择GUI与背包还原
     */
    @EventHandler
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        String from = event.getFrom().getName();
        String to = player.getWorld().getName();

        // ★ 第105批：进入/离开判断改用 isPVPWorld 统一口径（pvp_arena* / pvp_test / pvp_private_*）。
        //   旧逻辑硬编码 equals(pvpWorldName)，私人房世界 pvp_private_<房主名> 进出完全不触发：
        //   进 → 不清背包不选装备不加 inPVPArena（房主看到"你不在PVP竞技场中"）；
        //   离 → 不解散不删图（私人房变主世界）。现私人房与公共竞技场同口径。
        boolean toIsPVP = isPVPWorld(player.getWorld());
        boolean fromIsPVP = isPVPWorld(Bukkit.getWorld(from));
        if (toIsPVP && !fromIsPVP) {
            // ★ 第121批续7：OFF 模式下持续没收由 enforceShieldConfiscationScan 每秒扫一次，
            //   进世界时无需额外处理（清背包逻辑在 onPlayerEnterPVPWorld 里）。
            // 进入PVP世界 → 打开装备选择GUI（此时玩家仍持有原背包）
            onPlayerEnterPVPWorld(player);
        } else if (fromIsPVP && !toIsPVP) {
            // 离开PVP世界 → 回收装备并还原背包
            onPlayerExitPVPWorld(player);
            // ★ 玩家已实际离开 PVP 世界，检查世界是否空了 → 空了立即删除（"没人了就删除"）
            scheduleWorldDeletionIfEmpty();
        }
    }

    // ==================== 事件处理器 ====================

    /**
     * ★ 自定义模式"破坏放置方块=禁止"（pvp.md 第一关）：
     *   禁止时取消该玩家在 PVP 世界内的破坏/放置事件。
     */
    @EventHandler
    public void onCustomNoBuild(BlockBreakEvent event) {
        Player p = event.getPlayer();
        // ★ 第120批：禁止破坏时全局拦所有玩家（含房主），不只拦发起人
        if (!noBuildGlobal && !noBuildPlayers.contains(p.getName())) return;
        if (!isPVPWorld(p.getWorld())) return;
        event.setCancelled(true);
    }

    @EventHandler
    public void onCustomNoPlace(BlockPlaceEvent event) {
        Player p = event.getPlayer();
        // ★ 第120批：禁止放置时全局拦所有玩家（含房主），不只拦发起人
        if (!noBuildGlobal && !noBuildPlayers.contains(p.getName())) return;
        if (!isPVPWorld(p.getWorld())) return;
        event.setCancelled(true);
    }

    /**
     * ★ 第121批续11：该玩家当前是否处于「禁用放置/破坏方块」的自定义 PVP 世界。
     *   判定口径与 onCustomNoBuild / onCustomNoPlace 完全一致：
     *   全局禁用(noBuildGlobal) 或 该玩家被单独禁用(noBuildPlayers)，且位于 PVP 世界。
     *   供 Main.tryChainBreak 等其它入口复用，避免各自重写判定逻辑导致口径漂移。
     */
    public boolean isNoBuildState(Player p) {
        if (p == null || p.getWorld() == null) return false;
        if (!noBuildGlobal && !noBuildPlayers.contains(p.getName())) return false;
        return isPVPWorld(p.getWorld());
    }

    /**
     * ★ 第121批续12：取本局盾牌模式（对「未指定自定义模式」的公开房安全）。
     *   公开房（customModeOwner==null，即 /pvp join 无参加入）没有房主配置，
     *   不再默认 OFF 误报「盾牌被锁定」，而是返回 FREE（玩家可自由开关盾）。
     *   自定义房统一取房主键 customModeOwner 的配置，取不到才退回 FREE（最保守，
     *   不禁盾、不锁盾，交还原版）。
     */
    private PVPCustomModeManager.ShieldMode resolveShieldMode(String playerName) {
        PVPCustomModeManager.CustomConfig cfg =
                (customModeOwner != null) ? customCfg.get(customModeOwner) : customCfg.get(playerName);
        if (cfg == null) return PVPCustomModeManager.ShieldMode.FREE;
        return cfg.shieldMode;
    }

    /** ★ 2026-12-14 附魔三态：直接返回配置值，不转换
     *  ON=统一附魔(锁定) / OFF=统一不附魔(锁定) / FREE=自由选定(不锁定) */
    private PVPCustomModeManager.SpellMode resolveSpellMode(String playerName) {
        PVPCustomModeManager.CustomConfig cfg =
                (customModeOwner != null) ? customCfg.get(customModeOwner) : customCfg.get(playerName);
        if (cfg == null) return PVPCustomModeManager.SpellMode.FREE;
        return cfg.spellMode;
    }

    /**
     * PVP火球 — 右键火焰弹发射SmallFireball，造成伤害。
     * ★ 抑制"按住右键连发"（2026-11-09 用户要求）：
     *   ① 服务端硬拦：每次右键无论发射成败都算 1 次发射，先占位再判冷却，
     *      按住期间每次包都刷新冷却，永不发射；松开后 ≥ 2 秒才能再发射；
     *   ② 发射后删除整组、下一 tick 还回 N-1（等价消耗 1 个，客户端视觉反馈）。
     */
    @EventHandler
    public void onFireBallUse(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player player = event.getPlayer();
        if (!inPVPArena.contains(player.getName()) || !equipmentConfirmed.contains(player.getName())) return;

        ItemStack item = player.getInventory().getItemInMainHand();
        if (item.getType() != Material.FIRE_CHARGE) return;

        event.setCancelled(true);

        // ★ 服务端硬拦：每次右键无论发射成败都算 1 次发射，先占位再判冷却。
        //   按住期间每次包都刷新冷却 → 永不发射；松开后 ≥ 2 秒才能再发射。
        long now = System.currentTimeMillis();
        Long last = lastFireballUseMs.get(player.getName());
        lastFireballUseMs.put(player.getName(), now);
        if (last != null && now - last < PROJECTILE_USE_COOLDOWN_MS) {
            return;
        }

        // 发射火焰弹（落点爆炸 + 点燃方块）— 发射逻辑保持原样
        Vector dir = player.getLocation().getDirection().normalize().multiply(2.0);
        SmallFireball fb = player.launchProjectile(SmallFireball.class, dir);
        fb.setYield(1.5f);       // 爆炸威力约1.5格半径
        fb.setIsIncendiary(true); // 点燃爆炸范围内方块
        player.playSound(player.getLocation(), Sound.ENTITY_BLAZE_SHOOT, 0.5f, 1.2f);

        // ★ 发射后：删除整组物品，下一 tick 还回来（等价于只消耗 1 个，
        //   但会先向客户端发一次"空槽"同步，强制打断按住右键的连续使用状态）
        int amount = item.getAmount();
        if (amount > 1) {
            ItemStack rest = item.clone();
            rest.setAmount(amount - 1);
            player.getInventory().setItemInMainHand(null);
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                if (player.isOnline()) {
                    player.getInventory().setItemInMainHand(rest);
                }
            });
        } else {
            player.getInventory().setItemInMainHand(null);
        }
    }

    /**
     * PVP搭桥蛋 — 抑制"按住右键连发"（2026-11-09 用户要求）。
     * ① 服务端硬拦：每次右键无论发射成败都算 1 次发射，先占位再判冷却，
     *    按住期间每次包都刷新冷却，永不发射；松开后 ≥ 2 秒才能再发射；
     * ② 发射后下一 tick 删除整组、再下一 tick 还回 N-1（等价消耗 1 个，客户端视觉反馈）。
     * 放行原版扔蛋（发射逻辑保持原样，原版消耗 1 个），onBridgeEggLaunch 负责放方块。
     */
    /**
     * 第121批：盾牌模式=OFF 全员禁盾使用闸。
     * 拦玩家在 PVP 世界右键使用带 PVP 标记的盾牌（含主手/副手，含管理员从面板帮忙拿出的）。
     * 盾牌本身已带超长 UseCooldown，这里再在交互瞬间硬拦，双保险。
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPVPShieldUse(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player player = event.getPlayer();
        if (!inPVPArena.contains(player.getName())) return;

        // ★ 第121批续8：仅自定义模式房间（customModeOwner!=null）+ 盾模式=OFF 才拦，
        //   非自定义房间（公开/私人房未指定模式）直接放行，不碰任何盾牌。
        if (customModeOwner == null) return;
        PVPCustomModeManager.CustomConfig useCfg = customCfg.get(customModeOwner);
        PVPCustomModeManager.ShieldMode useMode =
                (useCfg != null) ? useCfg.shieldMode : PVPCustomModeManager.ShieldMode.OFF;
        if (useMode != PVPCustomModeManager.ShieldMode.OFF) return; // FREE/ON 交还原版

        // 主手或副手持盾 → 拦 + 记三振
        boolean hasShield = false;
        ItemStack main = player.getInventory().getItemInMainHand();
        if (main != null && main.getType() == Material.SHIELD) hasShield = true;
        ItemStack off = player.getInventory().getItemInOffHand();
        if (off != null && off.getType() == Material.SHIELD) hasShield = true;
        if (!hasShield) return;

        event.setCancelled(true);
        registerShieldViolation(player);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onBridgeEggUse(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player player = event.getPlayer();
        if (!inPVPArena.contains(player.getName())) return;

        ItemStack item = player.getInventory().getItemInMainHand();
        if (item.getType() != Material.EGG) return;
        ItemMeta m = item.getItemMeta();
        if (m == null || !m.hasDisplayName()) return;
        if (!BRIDGE_EGG_NAME.equals(m.getDisplayName())) return;

        // ★ 服务端硬拦：每次右键无论发射成败都算 1 次发射，先占位再判冷却。
        //   按住期间每次包都刷新冷却 → 永不发射；松开后 ≥ 2 秒才能再发射。
        long now = System.currentTimeMillis();
        Long last = lastBridgeEggUseMs.get(player.getName());
        lastBridgeEggUseMs.put(player.getName(), now);
        if (last != null && now - last < PROJECTILE_USE_COOLDOWN_MS) {
            event.setCancelled(true);
            return;
        }

        // ★ 放行原版扔蛋（发射逻辑保持原样，原版会消耗 1 个）
        // ★ 发射后：下一 tick 删除整组，再下一 tick 还回来（强制打断客户端按住右键）
        int amount = item.getAmount();
        if (amount > 1) {
            ItemStack rest = item.clone();
            rest.setAmount(amount - 1);
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                if (!player.isOnline()) return;
                player.getInventory().setItemInMainHand(null);
            }, 1L);
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                if (!player.isOnline()) return;
                player.getInventory().setItemInMainHand(rest);
            }, 2L);
        }
    }

    /**
     * 搭桥蛋 — 右键扔出蛋后，每隔1tick在蛋当前位置放置方块，形成桥梁
     */
    @EventHandler
    public void onBridgeEggLaunch(ProjectileLaunchEvent event) {
        if (!(event.getEntity() instanceof Egg egg)) return;
        if (!(egg.getShooter() instanceof Player player)) return;
        if (!inPVPArena.contains(player.getName())) return;

        int eid = egg.getEntityId();
        int taskId = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            if (egg.isDead() || !egg.isValid()) {
                Integer tid = bridgeEggTrackers.remove(eid);
                if (tid != null) Bukkit.getScheduler().cancelTask(tid);
                bridgeEggSkipTicks.remove(eid);
                bridgeLastLoc.remove(eid);
                return;
            }
            int skip = bridgeEggSkipTicks.merge(eid, 1, Integer::sum);
            // 前2tick只记录位置不放置（蛋在玩家体内/附近），保证 skip=3 起桥位已就绪
            if (skip <= 2) {
                bridgeLastLoc.put(eid, egg.getLocation().clone());
                return;
            }
            // 方块放在蛋的上一tick位置（蛋已离开，不会撞自己放的桥）
            Location prevLoc = bridgeLastLoc.get(eid);
            if (prevLoc != null) {
                Block b = prevLoc.getBlock();
                if (b.getType().isAir()) {
                    b.setType(BRIDGE_BLOCK);
                }
            }
            // 记录当前位置供下一tick使用
            bridgeLastLoc.put(eid, egg.getLocation().clone());
        }, 1L, 1L).getTaskId();

        bridgeEggTrackers.put(eid, taskId);
    }

    /**
     * 搭桥蛋命中 — 停止方块追踪
     */
    @EventHandler
    public void onBridgeEggHit(ProjectileHitEvent event) {
        if (!(event.getEntity() instanceof Egg)) return;
        int eid = event.getEntity().getEntityId();
        Integer taskId = bridgeEggTrackers.remove(eid);
        if (taskId != null) {
            Bukkit.getScheduler().cancelTask(taskId);
        }
        bridgeEggSkipTicks.remove(eid);
        bridgeLastLoc.remove(eid);
    }

    // ========== pvp.md 第三部分：新增道具事件处理 ==========

    /**
     * 爆炸弓 — 箭命中方块时在落点【即刻】产生爆炸（不破坏地形，只造TNT等量伤害）。
     * ★ 2026-12-08 修复：ProjectileHitEvent 在箭命中玩家时可能不触发，
     *   玩家命中改由 onExplosiveBowPlayerHit（EntityDamageByEntityEvent）处理。
     */
    @EventHandler
    public void onExplosiveBowHit(ProjectileHitEvent event) {
        if (!(event.getEntity() instanceof Arrow)) return;
        Arrow arrow = (Arrow) event.getEntity();
        if (!(arrow.getShooter() instanceof Player shooter)) return;
        if (!inPVPArena.contains(shooter.getName())) return;
        ItemStack hand = shooter.getInventory().getItemInMainHand();
        if (!isCustomBow(hand, EXPLOSIVE_BOW_NAME)) return;
        // 跳过实体命中——由 onExplosiveBowPlayerHit 处理（避免双触发）
        if (event.getHitEntity() != null) return;
        Block hitBlock = event.getHitBlock();
        if (hitBlock == null) return;
        Location hitLoc = hitBlock.getLocation().add(0.5, 0.5, 0.5);
        hitLoc.getWorld().createExplosion(hitLoc, 4.0f, false, false);
        shooter.playSound(shooter.getLocation(), Sound.ENTITY_TNT_PRIMED, 1.0f, 1.0f);
        event.setCancelled(true);
    }

    /**
     * 爆炸弓 — 箭命中玩家时在玩家位置【即刻】产生爆炸。
     * ★ 2026-12-08 修复：ProjectileHitEvent 不触发于玩家命中，改走 EntityDamageByEntityEvent。
     */
    @EventHandler
    public void onExplosiveBowPlayerHit(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim)) return;
        if (!(event.getDamager() instanceof Arrow arrow)) return;
        if (!(arrow.getShooter() instanceof Player shooter)) return;
        if (!inPVPArena.contains(shooter.getName())) return;
        if (!inPVPArena.contains(victim.getName())) return;
        ItemStack hand = shooter.getInventory().getItemInMainHand();
        if (!isCustomBow(hand, EXPLOSIVE_BOW_NAME)) return;
        Location hitLoc = arrow.getLocation();
        if (hitLoc != null && hitLoc.getWorld() != null) {
            hitLoc.getWorld().createExplosion(hitLoc, 4.0f, false, false);
        }
        shooter.playSound(shooter.getLocation(), Sound.ENTITY_TNT_PRIMED, 1.0f, 1.0f);
        event.setCancelled(true);
    }

    /**
     * 穿甲弓 — 箭命中玩家时造成8点魔法伤害（4个心），无视护甲。
     * ★ 2026-12-08 用户定调：伤害8点(4个心)；"必须让玩家脱光衣服"——
     *   穿着衣服衣服就把伤害挡了。方案：临时卸护甲 → 调度任务内 damage(8.0) →
     *   同栈恢复护甲。★ 不能在事件处理器内直接 victim.damage()——Paper 26.x
     *   拦截同事件处理器内的 damage 调用，伤害被吞。改用 runTask 下一 tick 执行。
     */
    @EventHandler
    public void onPiercingBowHit(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim)) return;
        if (!(event.getDamager() instanceof Arrow arrow)) return;
        if (!(arrow.getShooter() instanceof Player shooter)) return;
        if (!inPVPArena.contains(shooter.getName())) return;
        if (!inPVPArena.contains(victim.getName())) return;
        ItemStack hand = shooter.getInventory().getItemInMainHand();
        if (!isCustomBow(hand, PIERCING_BOW_NAME)) return;
        event.setCancelled(true); // 取消原版箭伤害，用自定义魔法伤害替代
        // ★ 临时卸护甲 → 下一 tick damage(8.0) → 同栈恢复护甲
        final ItemStack[] savedArmor = victim.getInventory().getArmorContents();
        victim.getInventory().setArmorContents(new ItemStack[] { null, null, null, null });
        Bukkit.getScheduler().runTask(plugin, () -> {
            victim.damage(8.0, shooter); // 8点=4个心，无视护甲（已卸）
            victim.getInventory().setArmorContents(savedArmor); // 恢复护甲
            victim.playSound(victim.getLocation(), Sound.ENTITY_PLAYER_HURT, 1.0f, 1.0f);
        });
    }

    /**
     * 燃烧弓 — 箭命中方块时点燃方块
     * ★ 2026-12-08 修复：ProjectileHitEvent 不触发于玩家命中，
     *   玩家命中改由 onFireBowPlayerHit（EntityDamageByEntityEvent）处理。
     */
    @EventHandler
    public void onFireBowHit(ProjectileHitEvent event) {
        if (!(event.getEntity() instanceof Arrow)) return;
        Arrow arrow = (Arrow) event.getEntity();
        if (!(arrow.getShooter() instanceof Player shooter)) return;
        if (!inPVPArena.contains(shooter.getName())) return;
        ItemStack hand = shooter.getInventory().getItemInMainHand();
        if (!isCustomBow(hand, FIRE_BOW_NAME)) return;
        // 跳过实体命中——由 onFireBowPlayerHit 处理
        if (event.getHitEntity() != null) return;
        Block hitBlock = event.getHitBlock();
        if (hitBlock == null) return;
        hitBlock.getWorld().spawnParticle(Particle.FLAME,
                hitBlock.getLocation().add(0.5, 0.5, 0.5), 15, 0.2, 0.2, 0.2, 0.01);
        if (hitBlock.getType() == Material.FIRE || hitBlock.getType() == Material.AIR) return;
        hitBlock.setType(Material.FIRE);
        shooter.playSound(shooter.getLocation(), Sound.ENTITY_BLAZE_SHOOT, 1.0f, 1.0f);
    }

    /**
     * 燃烧弓 — 箭命中玩家时点燃目标玩家
     * ★ 2026-12-08 修复：ProjectileHitEvent 不触发于玩家命中，改走 EntityDamageByEntityEvent。
     */
    @EventHandler
    public void onFireBowPlayerHit(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim)) return;
        if (!(event.getDamager() instanceof Arrow arrow)) return;
        if (!(arrow.getShooter() instanceof Player shooter)) return;
        if (!inPVPArena.contains(shooter.getName())) return;
        if (!inPVPArena.contains(victim.getName())) return;
        ItemStack hand = shooter.getInventory().getItemInMainHand();
        if (!isCustomBow(hand, FIRE_BOW_NAME)) return;
        victim.setFireTicks(8 * 20); // 8秒燃烧
        shooter.playSound(shooter.getLocation(), Sound.ENTITY_BLAZE_SHOOT, 1.0f, 1.0f);
    }

    /**
     * 光拽弓 — 箭命中玩家时赋予30秒发光
     */
    @EventHandler
    public void onGlowBowHit(ProjectileHitEvent event) {
        if (!(event.getEntity() instanceof Arrow)) return;
        Arrow arrow = (Arrow) event.getEntity();
        if (!(arrow.getShooter() instanceof Player shooter)) return;
        if (!inPVPArena.contains(shooter.getName())) return;
        ItemStack hand = shooter.getInventory().getItemInMainHand();
        if (!isCustomBow(hand, GLOW_BOW_NAME)) return;
        // 命中玩家 → 30秒发光
        if (event.getHitEntity() instanceof Player target) {
            if (inPVPArena.contains(target.getName())) {
                target.addPotionEffect(new PotionEffect(PotionEffectType.GLOWING, 30 * 20, 0));
                target.sendMessage("§b你被光拽弓命中了！30秒发光");
                // ★ 2026-12-07 用户实测：发光效果自然过期后客户端残留白边发光轮廓。
                //   修复：到期后+1秒缓冲由服务端显式 removePotionEffect 强制刷新客户端状态，
                //   消除"效果没了、边还在"的视觉残留。
                final String tName = target.getName();
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    Player tp = Bukkit.getPlayerExact(tName);
                    if (tp != null && tp.isOnline() && tp.getWorld() != null
                            && isPVPWorld(tp.getWorld())) {
                        tp.removePotionEffect(PotionEffectType.GLOWING);
                    }
                }, 30 * 20 + 20);
            }
        }
    }

    /**
     * 治疗球 — 右键朝天发射splash药水，命中自己/其他玩家持续10秒生命恢复2
     */
    @EventHandler
    public void onHealPotionUse(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player player = event.getPlayer();
        if (!inPVPArena.contains(player.getName()) || !equipmentConfirmed.contains(player.getName())) return;
        ItemStack item = player.getInventory().getItemInMainHand();
        if (item.getType() != Material.SPLASH_POTION) return;
        ItemMeta m = item.getItemMeta();
        if (m == null || !m.hasDisplayName() || !m.getDisplayName().equals(HEAL_POTION_NAME)) return;
        event.setCancelled(true);
        // 治疗球：直接给自身和附近玩家施加生命恢复2持续10秒
        player.addPotionEffect(new PotionEffect(PotionEffectType.REGENERATION, 10 * 20, 1));
        player.sendMessage("§a治疗球生效！10秒生命恢复2");
        player.playSound(player.getLocation(), Sound.ENTITY_SPLASH_POTION_THROW, 1.0f, 1.0f);
        player.getWorld().spawnParticle(Particle.CRIT, player.getLocation().add(0, 1, 0), 20, 0.5, 0.5, 0.5, 0.1);
        // 附近玩家也生效
        for (Entity nearby : player.getNearbyEntities(3, 3, 3)) {
            if (nearby instanceof Player np && inPVPArena.contains(np.getName())) {
                np.addPotionEffect(new PotionEffect(PotionEffectType.REGENERATION, 10 * 20, 1));
            }
        }
        // 消耗1个
        int amount = item.getAmount();
        if (amount > 1) {
            ItemStack rest = item.clone();
            rest.setAmount(amount - 1);
            player.getInventory().setItemInMainHand(rest);
        } else {
            player.getInventory().setItemInMainHand(null);
        }
    }

    /**
     * 治疗球命中 — 给命中玩家10秒生命恢复2
     */
    @EventHandler
    public void onHealPotionHit(ProjectileHitEvent event) {
        if (!(event.getEntity() instanceof org.bukkit.entity.ThrownPotion)) return;
        if (event.getHitEntity() instanceof Player target) {
            if (inPVPArena.contains(target.getName())) {
                target.addPotionEffect(new PotionEffect(PotionEffectType.REGENERATION, 10 * 20, 1));
                target.sendMessage("§a你被治疗球命中了！10秒生命恢复");
            }
        }
    }

    /** 墙钟秒 → tick（Paper PotionEffect 只收 tick，1秒=20tick） */
    private static int sec(int s) { return s * 20; }

    /**
     * 保命符 — 免除一次致命伤害
     * ★ 插件不做监管员，只在危急时刻试着拉一把，失败了就放手：
     *   1. 主手有图腾 → 插件不管，交原版
     *   2. 副手有图腾 → 插件不管，交原版
     *   3. 主/副手都没 → 插件扫背包 → 有则消耗接管 → 没有则放手让原版自然死亡
     */
    @EventHandler
    public void onTotemProtect(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        if (event.isCancelled()) return;
        if (event.getFinalDamage() <= 0) return;
        // ★ 只有"这次伤害会致命"（health - finalDamage <= 0）才消耗图腾抵消；
        //   非致命伤害（如坠落未摔死）放手不碰图腾，交还原版自然行为
        if (player.getHealth() - event.getFinalDamage() > 0) return;
        // ① 主手有图腾 → 插件不管，交原版
        ItemStack mainHand = player.getInventory().getItemInMainHand();
        if (mainHand != null && mainHand.getType() == Material.TOTEM_OF_UNDYING) return;
        // ② 副手有图腾 → 插件不管，交原版
        ItemStack offHand = player.getInventory().getItemInOffHand();
        if (offHand != null && offHand.getType() == Material.TOTEM_OF_UNDYING) return;
        // ③ 主/副手都没 → 插件扫背包
        ItemStack found = null;
        int foundSlot = -1;
        for (int slot = 0; slot < player.getInventory().getSize(); slot++) {
            if (slot == player.getInventory().getHeldItemSlot() || slot == 40) continue;
            ItemStack it = player.getInventory().getItem(slot);
            if (it != null && it.getType() == Material.TOTEM_OF_UNDYING) {
                found = it; foundSlot = slot; break;
            }
        }
        if (found == null) return;  // 背包也没 → 放手，让原版自然死亡
        // ★ 背包有图腾：插件接管——消耗 + 免死 + 原版增益效果
        consumeTotem(player, found, foundSlot, -1);
        event.setCancelled(true);
        player.setHealth(1.0);
        player.setFireTicks(0);
        player.addPotionEffect(new PotionEffect(PotionEffectType.ABSORPTION, sec(5), 1));
        player.addPotionEffect(new PotionEffect(PotionEffectType.FIRE_RESISTANCE, sec(30), 0));
        player.addPotionEffect(new PotionEffect(PotionEffectType.REGENERATION, sec(30), 1));
        player.sendMessage("§d保命符生效！免除了一次致命伤害！");
        player.playSound(player.getLocation(), Sound.ITEM_TOTEM_USE, 1.0f, 1.0f);
        player.getWorld().spawnParticle(Particle.TOTEM_OF_UNDYING, player.getLocation().add(0, 1, 0), 20, 0.5, 0.5, 0.5, 0.1);
    }

    /** 消耗一个保命符（主手/副手/指定槽位） */
    private void consumeTotem(Player player, ItemStack totem, Integer slot, int offHandSlot) {
        if (totem.getAmount() > 1) {
            ItemStack rest = totem.clone();
            rest.setAmount(totem.getAmount() - 1);
            if (slot != null) {
                player.getInventory().setItem(slot, rest);
            } else if (offHandSlot == 40) {
                player.getInventory().setItemInOffHand(rest);
            } else {
                player.getInventory().setItemInMainHand(rest);
            }
        } else {
            if (slot != null) {
                player.getInventory().setItem(slot, null);
            } else if (offHandSlot == 40) {
                player.getInventory().setItemInOffHand(null);
            } else {
                player.getInventory().setItemInMainHand(null);
            }
        }
    }

    /**
     * 传送卷轴 — 右键使用后以自身为中心9×9随机传送
     */
    @EventHandler
    public void onTeleportScrollUse(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player player = event.getPlayer();
        if (!inPVPArena.contains(player.getName()) || !equipmentConfirmed.contains(player.getName())) return;
        ItemStack item = player.getInventory().getItemInMainHand();
        if (item.getType() != Material.ENDER_PEARL) return;
        ItemMeta m = item.getItemMeta();
        if (m == null || !m.hasDisplayName() || !m.getDisplayName().equals(TELEPORT_SCROLL_NAME)) return;
        event.setCancelled(true);
        // 9×9随机传送
        Location loc = player.getLocation();
        World world = loc.getWorld();
        int rX = loc.getBlockX() + (int) (ThreadLocalRandom.current().nextDouble() * 9 - 4);
        int rZ = loc.getBlockZ() + (int) (ThreadLocalRandom.current().nextDouble() * 9 - 4);
        int rY = loc.getBlockY();
        // 找最近的可站立位置
        Location target = new Location(world, rX + 0.5, rY, rZ + 0.5);
        // 向下找地面
        for (int dy = 0; dy <= 5; dy++) {
            Block b = world.getBlockAt(rX, rY - dy, rZ);
            if (b.getType().isSolid() && (dy == 0 || world.getBlockAt(rX, rY - dy + 1, rZ).getType().isAir())) {
                target = new Location(world, rX + 0.5, rY - dy + 1, rZ + 0.5);
                break;
            }
        }
        player.teleport(target);
        player.playSound(player.getLocation(), Sound.ENTITY_ENDERMAN_TELEPORT, 1.0f, 1.0f);
        player.getWorld().spawnParticle(Particle.PORTAL, target, 20, 0.5, 0.5, 0.5, 0.1);
        // 消耗1个
        int amount = item.getAmount();
        if (amount > 1) {
            ItemStack rest = item.clone();
            rest.setAmount(amount - 1);
            player.getInventory().setItemInMainHand(rest);
        } else {
            player.getInventory().setItemInMainHand(null);
        }
    }

    // ========== 土豆雷事件处理 ==========

    /** 土豆雷 — 右键地面种植（TNT 放在点击方块位置，20秒后上方放压力板） */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = false)
    public void onPotatoMinePlace(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        String pName = player.getName();
        if (!inPVPArena.contains(pName)) return;
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        ItemStack hand = player.getInventory().getItemInMainHand();
        // ★ 拦截打火石/火焰弹等点燃土豆雷 TNT
        if (hand != null && (hand.getType() == Material.FLINT_AND_STEEL || hand.getType() == Material.FIRE_CHARGE)) {
            Block clicked = event.getClickedBlock();
            if (clicked != null && clicked.getType() == Material.TNT) {
                String ignKey = mineKey(clicked);
                if (potatoMines.containsKey(ignKey)) {
                    event.setCancelled(true);
                    plugin.getLogger().info("[土豆雷] 拦截打火石点燃 player=" + pName + " block@" + clicked.getX() + "," + clicked.getY() + "," + clicked.getZ());
                    return;
                }
            }
        }
        if (hand == null || hand.getType() != Material.TNT) return;
        ItemMeta m = hand.getItemMeta();
        if (m == null) return;
        String dn = m.getDisplayName();
        boolean nameMatch = dn != null && (dn.equals(POTATO_MINE_NAME) || dn.contains("土豆雷"));
        boolean loreMatch = m.getLore() != null && m.getLore().contains(PVP_ITEM_MARKER);
        if (!nameMatch && !loreMatch) {
            plugin.getLogger().info("[土豆雷] 物品名/lore不匹配 player=" + pName + " dn=" + dn);
            return;
        }
        Block clicked = event.getClickedBlock();
        if (clicked == null) return;
        Location tntLoc = clicked.getLocation();
        Block tntBlock = tntLoc.getBlock();
        final Block finalTntBlock = tntBlock;
        String key = mineKey(tntBlock);
        if (potatoMines.containsKey(key)) {
            plugin.getLogger().info("[土豆雷] 该位置已有雷 player=" + pName + " key=" + key);
            return;
        }
        event.setCancelled(true);
        Material originalBlockType = tntBlock.getType();
        tntBlock.setType(Material.TNT);
        PotatoMineData data = new PotatoMineData(player.getUniqueId(), player.getName());
        data.tntLoc = tntLoc.clone();
        data.originalBlock = originalBlockType;
        data.armTime = System.currentTimeMillis() + 20_000;
        potatoMines.put(key, data);
        data.armTask = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            if (System.currentTimeMillis() >= data.armTime) {
                data.armed = true;
                if (data.armTask != null) data.armTask.cancel();
                Block plateBlock = finalTntBlock.getLocation().add(0, 1, 0).getBlock();
                if (plateBlock.getType().isAir()) {
                    plateBlock.setType(Material.STONE_PRESSURE_PLATE);
                    data.plateBlock = plateBlock;
                }
                // ★ 布防后保留TNT方块（诱饵作用：主人踩上不爆，对手以为安全踩上去就炸）
                finalTntBlock.getWorld().spawnParticle(Particle.CRIT, finalTntBlock.getLocation().add(0.5, 0.5, 0.5), 10, 0.3, 0.3, 0.3, 0.05);
                plugin.getLogger().info("[土豆雷] 布防完成 player=" + data.owner + " tntLoc@" + data.tntLoc.getBlockX() + "," + data.tntLoc.getBlockY() + "," + data.tntLoc.getBlockZ() + " plate@" + plateBlock.getX() + "," + plateBlock.getY() + "," + plateBlock.getZ());
            }
        }, 20L, 20L);
        int amount = hand.getAmount();
        if (amount > 1) {
            ItemStack rest = hand.clone();
            rest.setAmount(amount - 1);
            player.getInventory().setItemInMainHand(rest);
        } else {
            player.getInventory().setItemInMainHand(null);
        }
        player.sendMessage("§6土豆雷已种植！20秒后布防");
        plugin.getLogger().info("[土豆雷] 种植成功 player=" + pName + " tntLoc@" + tntLoc.getBlockX() + "," + tntLoc.getBlockY() + "," + tntLoc.getBlockZ() + " key=" + key);
    }

    /** 土豆雷 — 破坏方块时清理 */
    @EventHandler
    public void onPotatoMineBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        String key = mineKey(block);
        PotatoMineData data = potatoMines.get(key);
        if (data == null) {
            for (PotatoMineData d : potatoMines.values()) {
                if (d.plateBlock != null && d.plateBlock.equals(block)) {
                    data = d;
                    potatoMines.remove(mineKey(d.tntLoc.getBlock()));
                    if (data.armTask != null) data.armTask.cancel();
                    event.setCancelled(true);
                    block.setType(Material.AIR);
                    if (data.tntLoc.getBlock().getType() != data.originalBlock) {
                        data.tntLoc.getBlock().setType(data.originalBlock);
                    }
                    plugin.getLogger().info("[土豆雷] 破坏压力板→清理 owner=" + data.owner);
                    return;
                }
            }
            return;
        }
        plugin.getLogger().info("[土豆雷] BlockBreak: player=" + event.getPlayer().getName()
            + " block=" + block.getType() + "@" + block.getX() + "," + block.getY() + "," + block.getZ()
            + " armed=" + data.armed + " owner=" + data.owner);
        potatoMines.remove(key);
        if (data.armTask != null) data.armTask.cancel();
        event.setCancelled(true);
        block.setType(data.originalBlock);
        if (data.plateBlock != null) data.plateBlock.setType(Material.AIR);
    }

    /** 土豆雷 — 禁止打火石/火焰弹等点燃 TNT（只能通过踩压力板触发） */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPotatoMineIgnite(BlockIgniteEvent event) {
        Block block = event.getBlock();
        if (block.getType() != Material.TNT) return;
        String key = mineKey(block);
        if (potatoMines.containsKey(key)) {
            event.setCancelled(true);
            plugin.getLogger().info("[土豆雷] 拦截点燃 player=" + (event.getPlayer() != null ? event.getPlayer().getName() : "环境")
                + " block@" + block.getX() + "," + block.getY() + "," + block.getZ());
        }
    }

    /** 土豆雷 — 火球等投射物击中TNT方块前拦截（防止引燃） */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPotatoMineProjectileHit(ProjectileHitEvent event) {
        if (!(event.getEntity() instanceof org.bukkit.entity.SmallFireball)) return;
        if (event.getHitBlock() == null) return;
        if (event.getHitBlock().getType() != Material.TNT) return;
        String key = mineKey(event.getHitBlock());
        if (potatoMines.containsKey(key)) {
            event.setCancelled(true);
            event.getEntity().remove();
            plugin.getLogger().info("[土豆雷] 拦截火球击中TNT player=" + (event.getEntity().getShooter() instanceof Player ? ((Player) event.getEntity().getShooter()).getName() : "环境")
                + " block@" + event.getHitBlock().getX() + "," + event.getHitBlock().getY() + "," + event.getHitBlock().getZ());
        }
    }

    /** 土豆雷 — 取消任何实体靠近土豆雷的爆炸（火球/TNT/苦力怕等） */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPotatoMineEntityExplode(EntityExplodeEvent event) {
        for (PotatoMineData d : potatoMines.values()) {
            if (!d.armed) continue;
            if (event.getEntity().getLocation().distance(d.tntLoc) < 4.0) {
                event.setCancelled(true);
                event.getEntity().remove();
                // ★ 恢复TNT方块（红石引燃消耗了TNT方块，拆弹后要恢复诱饵）
                d.tntLoc.getBlock().setType(Material.TNT);
                plugin.getLogger().info("[土豆雷] 取消实体爆炸+恢复TNT entity=" + event.getEntity().getType().name()
                    + " owner=" + d.owner + " tntLoc@" + d.tntLoc.getBlockX() + "," + d.tntLoc.getBlockY() + "," + d.tntLoc.getBlockZ());
                return;
            }
        }
    }

    /** 土豆雷 — 踩压力板触发 → 下一tick瞬爆 */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPotatoMineTrigger(PlayerMoveEvent event) {
        if (event.getTo() == null) return;
        Player player = event.getPlayer();
        if (!inPVPArena.contains(player.getName())) return;
        Block feet = event.getTo().getWorld().getBlockAt(
            event.getTo().getBlockX(), event.getTo().getBlockY(), event.getTo().getBlockZ());
        PotatoMineData data = null;
        for (PotatoMineData d : potatoMines.values()) {
            if (d.plateBlock != null && d.plateBlock.equals(feet)) { data = d; break; }
        }
        if (data == null) return;
        if (!data.armed) {
            plugin.getLogger().info("[土豆雷] 踩到未布防 player=" + player.getName() + " armed=false");
            return;
        }
        if (player.getUniqueId().equals(data.ownerUuid)) {
            plugin.getLogger().info("[土豆雷] 种植者踩压力板→免疫 player=" + player.getName());
            return;
        }
        plugin.getLogger().info("[土豆雷] 触发! player=" + player.getName() + " owner=" + data.owner);
        String key = mineKey(data.tntLoc.getBlock());
        potatoMines.remove(key);
        if (data.armTask != null) data.armTask.cancel();
        if (data.plateBlock != null) data.plateBlock.setType(Material.AIR);
        final PotatoMineData fData = data;
        Bukkit.getScheduler().runTask(plugin, () -> {
            Location loc = fData.tntLoc.clone().add(0.5, 0.5, 0.5);
            World world = fData.tntLoc.getWorld();
            List<Player> victims = new ArrayList<>();
            for (Player p : world.getPlayers()) {
                if (p.getLocation().distance(loc) <= 4.0 && !p.getUniqueId().equals(fData.ownerUuid)) {
                    victims.add(p);
                }
            }
            for (Player v : victims) {
                v.setHealth(0);
                v.sendMessage("§c§l你踩中了土豆雷！");
            }
            world.createExplosion(loc, 4.0f, false, false);
            int kills = victims.size();
            if (kills > 0) {
                boolean inPrivate = isPrivateRoomWorld(world.getName());
                if (inPrivate) {
                    privateKills.put(fData.owner, privateKills.getOrDefault(fData.owner, 0) + kills);
                } else {
                    pvpKills.put(fData.owner, pvpKills.getOrDefault(fData.owner, 0) + kills);
                }
            }
            // ★ 爆炸后移除TNT方块+恢复原始方块
            Block tntBlock = fData.tntLoc.getBlock();
            tntBlock.setType(fData.originalBlock);
            plugin.getLogger().info("[土豆雷] 爆炸完成 kills=" + kills + " owner=" + fData.owner);
        });
    }

    private String mineKey(Block block) {
        return block.getWorld().getName() + ":" + block.getX() + ":" + block.getY() + ":" + block.getZ();
    }

    // ========== 观赏模式伤害取消 ==========

    /** 观赏模式 — 玩家间伤害全部取消（不得互掐） */
    @EventHandler
    public void onLookModeDamage(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim)) return;
        if (!(event.getDamager() instanceof Player damager)) return;
        if (lookModePlayers.contains(victim.getName()) || lookModePlayers.contains(damager.getName())) {
            event.setCancelled(true);
        }
    }

    /** 和平模式 — 中立生物(铁傀儡/狼等)对玩家的伤害全部取消 */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onNeutralMobDamagePlayer(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim)) return;
        if (!(event.getDamager() instanceof org.bukkit.entity.Mob damager)) return;
        if (!inPVPArena.contains(victim.getName())) return;
        // 驯服动物不清除伤害（驯服狼只咬对主人不友善的，不算中立威胁）
        if (damager instanceof org.bukkit.entity.Tameable && ((org.bukkit.entity.Tameable) damager).isTamed()) return;
        // 中立生物类型 → 取消伤害
        if (PVP_NEUTRAL_TYPES.contains(damager.getType().name())) {
            event.setCancelled(true);
        }
    }

    /**
     * ★ 第123批再续11g 问题①：玩家命中中立生物（转敌对）即时标待清。
     * 修复铁傀儡懒作为：getTargetEntity 对铁傀儡不可靠，玩家打中立生物命中即标记，
     * 下一 tick 清理任务（startPeacefulMobCleanupTask 墙钟 1 秒 1 次扫）直接 remove。
     * 驯服狼（isTamed）不标（它不会威胁 PVP）；纯敌对生物本就被无条件清，无需标。
     */
    @EventHandler
    public void onPlayerHitNeutralPvpMob(org.bukkit.event.entity.EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player)) return;
        org.bukkit.entity.Entity ent = e.getEntity();
        if (ent instanceof Player) return;
        if (!PVP_NEUTRAL_TYPES.contains(ent.getType().name())) return;
        if (ent instanceof org.bukkit.entity.Tameable && ((org.bukkit.entity.Tameable) ent).isTamed()) return;
        if (ent.getWorld() != null && pvpWorldName != null && !ent.getWorld().getName().equals(pvpWorldName)) return;
        pvpNeutralHitPending.add(ent);
    }

    /**
     * ★ 选装前无敌：玩家在PVP世界中未完成装备选择时，免疫一切伤害
     */
    @EventHandler
    public void onEntityDamage(org.bukkit.event.entity.EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player)) return;
        Player player = (Player) event.getEntity();
        String name = player.getName();
        // ★ 2026-12-09 观赏模式：lookModePlayers 免疫一切伤害（摔落/溺水/玩家/爆炸等）
        if (lookModePlayers.contains(name)) {
            event.setCancelled(true);
            return;
        }
        // 在PVP世界中但未确认装备 → 取消所有伤害
        // ★ 第124批续21：pvp_test（PVPTestManager 固定靶场）排除在外——靶场是「练习生物打玩家」
        //   的专属场景，伤害完全交给 PVPTestManager 的固定伤害逻辑；若此处也对靶场取消，
        //   玩家操作的是 PVPTestManager 的练习 GUI（非 PVP 选装 GUI），PVP 侧 equipmentConfirmed
        //   恒 false，会把练习生物对玩家的伤害也全取消 → 敌对生物打不到玩家、kill 不了。
        World curWorld = player.getWorld();
        boolean inTestWorld = curWorld != null
                && curWorld.getName().equals(PVPTestManager.PVP_TEST_WORLD_NAME);
        if (inPVPArena.contains(name) && !equipmentConfirmed.contains(name) && !inTestWorld) {
            event.setCancelled(true);
        }

        // ★ 第122批：输密码期间无敌（落地后先输密码的玩家，输对之前不受任何伤害）
        if (passwordInvulnerable.contains(name)) {
            event.setCancelled(true);
            return;
        }

        // ★ 第125批：room 房间等待开局期间无敌（队员已落地、比赛未开始，避免等待期互殴）
        if (roomWaiting.contains(name)) {
            event.setCancelled(true);
            return;
        }

        // ★ 第114批：原"最后伤害者留痕"已删除——归因改为读取原版 kill credit（见 onPlayerDeath），
        //   无需插件自造时间窗口。
    }

    /**
     * 玩家死亡事件 — 死亡后强制离开PVP
     */
    @EventHandler
    public void onPlayerDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        if (!inPVPArena.contains(player.getName())) return;
        // ★ 第114批：击杀归因【完全对齐原版死亡消息】（用户要求：只有原版因果关系触发才计分）。
        //   原版 DamageSource#getLocalizedDeathMessage（26.2 字节码实证）三分支：
        //     ① causingEntity 非空（近战/箭/火球，射手即 causingEntity）→ 用它
        //     ② causingEntity 空、directEntity 非空 → 用 directEntity
        //     ③ 两者皆空（摔死/溺水/火烧/窒息等纯环境伤害）→ getKillCredit()，
        //       即 LivingEntity#getKiller()（"最后出手者"，与原版死亡消息同源）
        org.bukkit.entity.Entity killer = event.getDamageSource().getCausingEntity();
        if (killer == null) {
            org.bukkit.entity.Entity direct = event.getDamageSource().getDirectEntity();
            killer = (direct != null) ? direct : player.getKiller();
        }
        // ★ 死亡状态留痕（2026-09-28）：把双方"是不是观赛者"直接打进日志。
        //   下次再出现"观赛者被人击杀了"的反馈，日志一句话给出答案：
        //   受害者当时的模式 / 是否登记观赛身份 / 保护判定，不用再靠回忆对时间线。
        Player killerPlayer = killer != null ? resolveDamageActor(killer) : null;
        plugin.getLogger().info("[PVP] 竞技场死亡状态：受害者 " + describePlayerState(player)
                + "，观赛保护=" + (isProtectedSpectator(player) ? "应拦截却死亡⚠(严重异常)" : "不保护(正常可死)")
                + "；来源=" + (killerPlayer != null ? describePlayerState(killerPlayer)
                : (killer != null ? killer.getType().name() : "环境/其他"))
                + (killerPlayer != null ? "，观赛保护=" + (isProtectedSpectator(killerPlayer)
                ? "应拦截却出手⚠(严重异常)" : "不保护(正常可出手)") : ""));
        String vName = player.getName();
        // ★ 第114批：只有"原版会归因 + 归因者已登记在竞技场"的击杀才计人头。
        //   旧的自造 15 秒窗口已删除——它在原版不归因时（A 打 B 一下、B 自己走开摔死）
        //   也记人头，与用户要求相悖。
        String kName = null;
        Player creditedKiller = null;
        if (killerPlayer != null && !killerPlayer.getName().equals(vName)
                && inPVPArena.contains(killerPlayer.getName())) {
            kName = killerPlayer.getName();
            creditedKiller = killerPlayer;
        }
        if (kName == null) {
            plugin.getLogger().info("[PVP] 死亡归因：受害者 " + vName
                    + " 本次死亡【无原版因果归因】（纯环境伤害/归因者未登记在竞技场），不计人头");
        } else {
            plugin.getLogger().info("[PVP] 死亡归因：原版因果 → " + kName
                    + " 记为 " + vName + " 的击杀");
        }
        if (kName != null) {
            // 总榜击杀数（第106批：公共/私人分流——私人房只记私人榜，不写公共DB会话）
            boolean inPrivate = isPrivateRoomWorld(player.getWorld().getName());
            if (inPrivate) {
                privateKills.put(kName, privateKills.getOrDefault(kName, 0) + 1);
            } else {
                pvpKills.put(kName, pvpKills.getOrDefault(kName, 0) + 1);
            }
            // ★ 2026-12-11 装备升级：击杀达标后按规则升级盔甲
            if (!inPrivate && creditedKiller != null) {
                PVPCustomModeManager.CustomConfig killerCfg = customCfg.get(kName);
                if (killerCfg != null && killerCfg.armorUpgradeEnabled) {
                    // ★ 升级进度累加（独立于总击杀数——被击杀时归零，总击杀数不清零）
                    upgradeProgress.put(kName, upgradeProgress.getOrDefault(kName, 0) + 1);
                    tryArmorUpgrade(creditedKiller, killerCfg);
                }
            }

            // ★ 持久化到DB（仅公共竞技场：私人房战绩不同步给公开房间战绩）
            //   归因者离线时拿不到 uuid，跳过击杀写入（死亡记录照常）
            if (!inPrivate && currentSessionId > 0 && creditedKiller != null) {
                db.recordArenaKill(currentSessionId, creditedKiller.getUniqueId().toString(), kName);
                db.recordArenaDeath(currentSessionId, player.getUniqueId().toString(), vName);
            }

            // ★ 本局自定义配置（未配置 = 默认搭配）
            PVPCustomModeManager.CustomConfig cfg = customCfg.get(kName);

            // ★ 击杀奖励：N杀一个轮回（N 默认 5，自定义模式可改）
            //   2杀：16熟食补血 + 1火焰弹
            //   5杀：16箭 + 1搭桥蛋 + 1火焰弹 + 替换全身装备(头盔胸甲裤子靴子)
            //   自定义模式"道具开启=关"时击杀不发任何道具
            // ★ 修复：私人房读 privateKills，公共读 pvpKills（之前硬编码 pvpKills 导致私人房 newKills 恒 0）
            boolean killerInPrivate = isPrivateRoomWorld(player.getWorld().getName());
            int newKills = killerInPrivate
                    ? privateKills.getOrDefault(kName, 0)
                    : pvpKills.getOrDefault(kName, 0);
            // ★ 2026-12-04：killsToSwap=0（--kill=false 关闭击杀换装）→ 永不换装（MAX_VALUE 让取模永不命中）
            int swapN = customKillsToSwap.getOrDefault(kName, 5);
            if (swapN <= 0) swapN = Integer.MAX_VALUE;
            int cyclePos = newKills % swapN;
            boolean itemsOn = (cfg == null) || cfg.itemsOn;

            if (cyclePos == 2 && newKills > 0 && itemsOn && creditedKiller != null) {
                // ▼ 2杀奖励 ▼（自定义模式"道具开启=关"时不发；归因者离线时不发）
                Player killerP = creditedKiller;
                // 16熟食
                ItemStack food = new ItemStack(Material.COOKED_BEEF, 16);
                ItemMeta foodMeta = food.getItemMeta();
                if (foodMeta != null) {
                    foodMeta.setDisplayName("§c§lPVP熟食补血");
                    food.setItemMeta(foodMeta);
                }
                Map<Integer, ItemStack> leftover = killerP.getInventory().addItem(food);
                int givenFood = 16;
                for (ItemStack rem : leftover.values()) givenFood -= rem.getAmount();

                // 1火焰弹
                ItemStack fc = new ItemStack(Material.FIRE_CHARGE, 1);
                ItemMeta fcMeta = fc.getItemMeta();
                if (fcMeta != null) {
                    fcMeta.setDisplayName(FIRE_CHARGE_NAME);
                    fc.setItemMeta(fcMeta);
                }
                killerP.getInventory().addItem(fc);

                if (givenFood > 0) {
                    killerP.sendMessage("§a§l[PVP] §f击杀达 §e2 §f次！获得 §6" + givenFood + " 个熟食§7(补血) §c+ 火焰弹§7×1");
                    killerP.playSound(killerP.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.6f, 1.4f);
                }
            }

            if (cyclePos == 0 && newKills > 0 && itemsOn && creditedKiller != null) {
                // ▼ 5杀奖励 ▼（自定义模式"道具开启=关"时不发；归因者离线时不发）
                Player killerP = creditedKiller;

                // 16箭
                ItemStack arrows = new ItemStack(Material.ARROW, 16);
                ItemMeta aMeta = arrows.getItemMeta();
                if (aMeta != null) {
                    aMeta.setDisplayName("§b§lPVP箭矢");
                    arrows.setItemMeta(aMeta);
                }
                killerP.getInventory().addItem(arrows);

                // 1搭桥蛋
                ItemStack bridgeEgg = new ItemStack(Material.EGG, 1);
                ItemMeta eMeta = bridgeEgg.getItemMeta();
                if (eMeta != null) {
                    eMeta.setDisplayName(BRIDGE_EGG_NAME);
                    eMeta.setLore(Arrays.asList("§7右键发射，沿抛物线生成放置方块"));
                    bridgeEgg.setItemMeta(eMeta);
                }
                killerP.getInventory().addItem(bridgeEgg);

                // 1火焰弹
                ItemStack fc5 = new ItemStack(Material.FIRE_CHARGE, 1);
                ItemMeta fc5Meta = fc5.getItemMeta();
                if (fc5Meta != null) {
                    fc5Meta.setDisplayName(FIRE_CHARGE_NAME);
                    fc5.setItemMeta(fc5Meta);
                }
                killerP.getInventory().addItem(fc5);

                // 替换全身装备：按房间类型决定装备来源
                PVPCustomModeManager.CustomConfig killerCfg = customCfg.get(killerP.getName());
                String armorDesc = "铁套";
                Material[] armorSet = null;
                if (customModeOwner != null && killerCfg != null && killerCfg.armorUpgradeEnabled && !killerCfg.armorUpgradeRules.isEmpty()) {
                    // ★ 自定义房间+强制装备+有升级规则 → 按升级阶段发对应装备
                    int upStage = lastUpgradeStage.getOrDefault(killerP.getName(), 0);
                    String upRule = killerCfg.armorUpgradeRules.get(upStage);
                    if (upRule != null && !upRule.isEmpty()) {
                        String armorPart = upRule.split("\\+")[0].trim();
                        String[] armorNames = PVPCustomModeManager.expandArmorSet(armorPart);
                        if (armorNames != null) {
                            armorSet = new Material[4];
                            for (int i = 0; i < 4; i++) armorSet[i] = resolveSingleMaterial(armorNames[i]);
                            armorDesc = armorPart;
                        }
                    }
                }
                if (armorSet == null) {
                    // ★ 普通房间 → 房主装备选择；自定义房间不强制装备 → 每人自己的选择
                    int tier;
                    if (customModeOwner == null) {
                        // 普通房间：找房主装备选择
                        RoomInfo room = roomByWorld.get(killerP.getWorld().getName());
                        String captainName = (room != null) ? room.captain : null;
                        tier = captainName != null ? selArmorTier.getOrDefault(captainName, 0) : selArmorTier.getOrDefault(killerP.getName(), 0);
                    } else {
                        // 自定义房间不强制装备 → 每人自己的选择
                        tier = selArmorTier.getOrDefault(killerP.getName(), 0);
                    }
                    armorSet = ARMOR_SETS[tier];
                    armorDesc = ARMOR_TIER_NAMES[tier];
                }
                killerP.getInventory().setHelmet(new ItemStack(armorSet[0]));
                killerP.getInventory().setChestplate(new ItemStack(armorSet[1]));
                killerP.getInventory().setLeggings(new ItemStack(armorSet[2]));
                killerP.getInventory().setBoots(new ItemStack(armorSet[3]));
                killerP.sendMessage("§a§l[PVP] §f击杀达 §e" + swapN + " §f次！获得 §b箭矢×16 §a+ 搭桥蛋 §c+ 火焰弹 §f+ 全新" + armorDesc + "护甲");
                killerP.playSound(killerP.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.0f);
            }

            // 击杀者连杀会话
            PVPManager.KillSession ks = arenaKillSessions.get(kName);
            if (ks == null
                    || System.currentTimeMillis() - ks.lastKill
                    > 5 * 60 * 1000) {
                arenaTripleAnnounced.remove(kName);
                PVPManager.KillSession ns =
                        new PVPManager.KillSession();
                ns.region = ARENA_LABEL;
                ns.count = 1;
                ns.firstKill = System.currentTimeMillis();
                ns.lastKill = System.currentTimeMillis();
                arenaKillSessions.put(kName, ns);
            } else {
                ks.count++;
                ks.lastKill = System.currentTimeMillis();
            }

            // 终结检测：受害者连杀 >= 3 被终结
            PVPManager.KillSession victimSession =
                    arenaKillSessions.get(vName);
            if (victimSession != null
                    && victimSession.count >= 3) {
                String endMsg = "§b§l" + kName + " §e终结了 "
                        + vName + " §e的 " + victimSession.count
                        + "连杀！§a恭喜终结者 " + kName
                        + "§e！§7快来挑战！";
                arenaKillSessions.remove(vName);
                broadcastWithSound(endMsg,
                        org.bukkit.Sound.ENTITY_ENDER_DRAGON_GROWL);
            }
            // 多杀通报（全服播报；归因者离线则跳过）
            PVPManager.KillSession killerSession =
                    arenaKillSessions.get(kName);
            if (killerSession != null && creditedKiller != null) {
                checkArenaMultiKill(creditedKiller, killerSession);

                // ★ pvp.md 第三部分：新增道具奖励（tool.json 驱动）
                int consecutiveKills = killerSession.count;
                int totalKills = newKills;
                Player killerP = creditedKiller;

                if (itemsOn) {
                    // 遍历 tool.json 中每个武器配置
                    for (Map.Entry<String, ToolConfig> entry : toolConfig.entrySet()) {
                        String weaponName = entry.getKey();
                        ToolConfig tc = entry.getValue();
                        if (!tc.enabled) continue; // 启用该武器=false → 跳过
                        // 连杀=true → 用连续击杀数判断；连杀=false → 用累计击杀数判断
                        int kills = tc.consecutive ? consecutiveKills : totalKills;
                        if (kills != tc.target) continue;
                        // 防重复发放
                        Set<String> givenSet = weaponGivenSet(weaponName);
                        if (givenSet == null || !givenSet.add(kName)) continue;
                        // 发放
                        ItemStack reward = makeToolReward(weaponName);
                        if (reward == null) continue;
                        killerP.getInventory().addItem(reward);
                        String killType = tc.consecutive ? "连续击杀" : "累计击杀";
                        killerP.sendMessage("§a§l[PVP] §f" + killType + tc.target + "次！获得 " + rewardName(weaponName));
                        killerP.playSound(killerP.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.8f, 1.2f);
                    }
                }
            }

            // 第106批：击杀数提示按世界分流读取（私人房读私人榜，公共读公共榜；归因者离线则跳过）
            int curKills = isPrivateRoomWorld(player.getWorld().getName())
                    ? privateKills.getOrDefault(kName, 0)
                    : pvpKills.getOrDefault(kName, 0);
            if (creditedKiller != null) {
                creditedKiller.sendMessage("§a§l击杀 " + vName + "§a 当前击杀: " + curKills);
            }
        }
        // ★ 2026-12-09 修复：玩家死亡（无论被击杀还是意外死亡）一律清空其连杀会话。
        //   之前放在 if(kName!=null) 块内，意外死亡（摔死/溺水/环境伤害）时 kName=null，
        //   整个块被跳过 → 受害者连杀会话不清零 → 意外死亡后仍继续累加连杀（用户实测 bug）。
        arenaKillSessions.remove(vName);
        arenaTripleAnnounced.remove(vName);
        // ★ 2026-12-12 被击杀归零升级进度：配置"被击杀是否归零进度"=true →
        //   升级进度归零（第0阶段，从第1阶段重新打）——总击杀数不清零（记分板照常累加）
        PVPCustomModeManager.CustomConfig victimCfg = customCfg.get(vName);
        if (victimCfg != null && victimCfg.armorUpgradeResetOnDeath) {
            int hadProgress = upgradeProgress.getOrDefault(vName, 0);
            if (hadProgress > 0) {
                upgradeProgress.put(vName, 0);
                lastUpgradeStage.remove(vName);
                plugin.getLogger().info("[PVP] 玩家 " + vName + " 被击杀，升级进度归零（第0阶段重来，原进度=" + hadProgress + "）");
            }
        }

        // 总榜死亡数（第106批：公共/私人分流——私人房只记私人榜，不写公共DB会话）
        boolean victimInPrivate = isPrivateRoomWorld(player.getWorld().getName());
        if (victimInPrivate) {
            privateDeaths.put(player.getName(), privateDeaths.getOrDefault(player.getName(), 0) + 1);
        } else {
            pvpDeaths.put(player.getName(), pvpDeaths.getOrDefault(player.getName(), 0) + 1);
        }
        // ★ 非击杀死亡也持久化（如摔死/溺水；仅公共竞技场，私人房战绩不进DB）
        if (!victimInPrivate && currentSessionId > 0) {
            db.recordArenaDeath(currentSessionId, player.getUniqueId().toString(), player.getName());
        }
        // 第106批：按死者所在世界分流刷榜
        if (victimInPrivate) {
            refreshPrivateScoreboard();
        } else {
            refreshPVPScoreboard();
        }

        // 死亡时保留经验（避免丢失）
        event.setKeepLevel(true);
        event.setKeepInventory(true); // 不掉落PVP装备（因为要回收）
        // 复活处理统一交给 onPlayerRespawn，避免1秒空窗期被利用
    }

    /**
     * 玩家复活事件 — 在PVP竞技场阵亡后立即还原背包并送回主世界
     */
    @EventHandler
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        if (!inPVPArena.contains(player.getName())) return;

        // ★ 优先床/重生点，兜底主世界出生点
        //   ★ 第105批：床世界判断改用 isPVPWorld 统一口径（私人房 pvp_private_* 同享"床在PVP世界则回床"语义）
        Location bed = player.getRespawnLocation();
        if (bed != null && !isPVPWorld(bed.getWorld())) {
            event.setRespawnLocation(bed);
        } else {
            event.setRespawnLocation(Bukkit.getWorlds().get(0).getSpawnLocation());
        }

        if (!equipmentConfirmed.contains(player.getName())) {
            // 未确认装备：身上仍是原背包，只需清状态
            cleanupPlayerStats(player);
            inPVPArena.remove(player.getName());
            equipmentConfirmed.remove(player.getName());
            guiReopening.remove(player.getName());
            guiOpenedMillis.remove(player.getName());
            graceReopenCount.remove(player.getName());
            selEnchant.remove(player.getName());
            selShield.remove(player.getName());
            selFood.remove(player.getName());
            selWeaponTier.remove(player.getName());
            selArmorTier.remove(player.getName());
            equipInteracted.remove(player.getName());
            cancelKickTimeout(player.getName());
            player.sendMessage("§c§l你在PVP中阵亡，已自动退出");
            // ★ 第114批："任何方式离场都删"——死亡复活也是离场方式之一，
            //   无论 PlayerChangedWorldEvent 是否因跨世界复活触发，都主动复核一次空场删除。
            scheduleWorldDeletionIfEmpty();
            return;
        }

        // 已确认装备：回收PVP装备并还原原背包
        forceLeaveArena(player, false);
        player.sendMessage("§c§l你在PVP中阵亡，已自动退出并还原背包");
        // ★ 第114批：同上，死亡离场后主动复核空场删除（公共 + 私人房统一口径）
        scheduleWorldDeletionIfEmpty();
    }

    // ===== 全服击杀播报（移植自 PVPManager） =====
    private void broadcastWithSound(String msg,
                                    org.bukkit.Sound sound) {
        AssistFeatures.broadcast(msg);
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.playSound(p.getLocation(), sound,
                    1.0f, 1.0f);
        }
    }

    private void checkArenaMultiKill(Player killer,
                                     PVPManager.KillSession session) {
        int count = session.count;
        String kName = killer.getName();
        String msg = null;
        if (count >= 5) {
            msg = "§c§l" + kName + " §e在「" + ARENA_LABEL
                    + "」达成 " + count + "连杀！§7§l快来挑战！";
        } else if (count == 3) {
            if (arenaTripleAnnounced.add(kName)) {
                msg = "§6§l三杀！" + kName
                        + " 势不可挡！§7快来挑战！";
            }
        }
        if (msg != null) {
            if (count >= 5) {
                broadcastWithSound(msg,
                        org.bukkit.Sound.ENTITY_ENDER_DRAGON_GROWL);
            } else {
                broadcastWithSound(msg,
                        org.bukkit.Sound.BLOCK_END_PORTAL_SPAWN);
            }
        }
    }

    /**
     * 玩家加入事件 — 如果上次在PVP中断线，还原背包并送回主世界
     */
    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();

        // 检查是否有待还原的PVP背包备份
        String[] data = db.getPvpInventoryBackup(player.getName());
        if (data != null && !data[0].isEmpty()) {
            plugin.getLogger().info("[PVP] 玩家 " + player.getName()
                    + " 上次在PVP中断线，正在还原背包...");
            // 延迟2 tick 让玩家完全加载
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                if (!player.isOnline()) return;
                InventoryBackup backup = new InventoryBackup(
                        deserializeItems(data[0]),
                        deserializeItems(data[1]),
                        deserializeItem(data[2]),
                        Integer.parseInt(data[3]),
                        Float.parseFloat(data[4])
                );
                inventoryBackups.put(player.getName(), backup);
                restoreInventory(player);
                db.deletePvpInventoryBackup(player.getName());
                player.sendMessage("§a§l检测到你上次在PVP中断线，背包已自动恢复");

                // ★ 上次以观赛身份断线（幽灵/裁判任一形态）→ 重连统一结束观赛，避免身份残留：
                //   幽灵强制回生存；裁判本就是生存，仅注销身份（背包已还原、即将送回主世界）
                if (player.getGameMode() == GameMode.SPECTATOR) {
                    // ★ 先注销观赛身份再改模式：否则留着身份残留，会被战斗拦截/强制巡视误伤
                    spectatorBackups.remove(player.getName());
                    player.setGameMode(GameMode.SURVIVAL);
                    player.sendMessage("§a§l[PVP观赛] §f已退出观赛（幽灵形态已恢复生存）");
                } else if (spectatorBackups.remove(player.getName()) != null) {
                    player.sendMessage("§a§l[PVP观赛] §f已退出观赛（裁判身份已注销）");
                }

                // 若仍在竞技场世界，送回主世界（第105批：isPVPWorld 统一口径，含私人房）
                if (isPVPWorld(player.getWorld())) {
                    player.teleport(getBedOrSpawnLocation(player));
                    cleanupPlayerStats(player);
                    inPVPArena.remove(player.getName());
                    player.sendMessage("§e[PVP] 已送你回主世界");
                }
            }, 2L);
            return;
        }

        // 防止玩家登录时就在PVP世界（异常情况兜底；第105批：isPVPWorld 统一口径，含私人房）
        if (isPVPWorld(player.getWorld())) {
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                if (!player.isOnline()) return;
                player.teleport(getBedOrSpawnLocation(player));
                cleanupPlayerStats(player);
                inPVPArena.remove(player.getName());
                // ★ 观赛断线残留（幽灵/裁判任一形态）→ 统一结束观赛（先注销身份，避免身份残留）
                if (player.getGameMode() == GameMode.SPECTATOR) {
                    spectatorBackups.remove(player.getName());
                    player.setGameMode(GameMode.SURVIVAL);
                } else {
                    spectatorBackups.remove(player.getName());
                }
                player.sendMessage("§e[PVP] 检测到你在竞技场非正常断线，已送你回主世界");
            }, 5L);
        }
    }

    /**
     * 玩家退出事件 — 断线处理
     */
    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        // ★ 先记录"退出时人在哪/在不在登记表"：forceLeaveArena 之后登记会被清掉，事后就判断不出来了
        //   ★ 第105批：改用 isPVPWorld 统一口径，私人房断线同样走"人在竞技场世界"分支
        boolean quitInArenaWorld = player.getWorld() != null
                && isPVPWorld(player.getWorld());
        boolean inArenaRegistry = inPVPArena.contains(player.getName());
        if (inArenaRegistry) {
            // 断线前最后备份一次当前状态
            if (equipmentConfirmed.contains(player.getName())) {
                // 已装备确认过 → 当前身上是PVP装备，需要用之前的备份来还原
                // 备份已经在进入时做过，这里只需标记
                forceLeaveArena(player, true); // isDisconnect=true
            } else {
                // 还没确认装备 → 进入时已清空，必须还原原背包
                restoreInventory(player);
                inPVPArena.remove(player.getName());
                equipmentConfirmed.remove(player.getName());
                guiReopening.remove(player.getName());
                guiOpenedMillis.remove(player.getName());
                graceReopenCount.remove(player.getName());
                selEnchant.remove(player.getName());
                selShield.remove(player.getName());
                selFood.remove(player.getName());
                selWeaponTier.remove(player.getName());
                selRangedWeapon.remove(player.getName());
                selArmorTier.remove(player.getName());
                equipInteracted.remove(player.getName());
                customCfg.remove(player.getName());
                bareHandsPlayers.remove(player.getName());
                noBuildPlayers.remove(player.getName());
                customKillsToSwap.remove(player.getName());
                cancelKickTimeout(player.getName());
                cleanupPlayerStats(player);
            }
        }
        // ★ 第125批订正3：room 成员断线——清房间登记（人在主世界，无 PVP 装备可还原；
        //   队长断线同样走抽签继任/解散）。forceLeaveArena 钩子对断线不触发（无人调用），
        //   在此显式补一道，避免 roomByPlayer 残留死登记。
        RoomInfo rqRoom = roomByPlayer.remove(player.getName());
        if (rqRoom != null) exitRoom(rqRoom, player.getName());

        // 断线后若世界已无玩家（含本玩家），立即删除世界（"没人了就删除"）
        // ★ 无论有没有登记，只要退出时人在 PVP 世界都要复核一次：未登记的旁观者/误入者
        //   下线后同样该触发空场删除，否则世界会卡在"没人却删不掉"的状态。
        //   判定本身已延后 1 tick（见 scheduleWorldDeletionIfEmpty），此时退出玩家才算真正离场。
        if (inArenaRegistry || quitInArenaWorld) {
            scheduleWorldDeletionIfEmpty();
        }
    }

    // ==================== 辅助方法 ====================

    /**
     * 备份玩家背包
     */
    private void backupInventory(Player player) {
        backupInventory(player, false);
    }

    /**
     * 备份玩家背包
     *
     * @param skipDb 私人房间传 true：只存内存（离场还原正常），不写 DB 备份列，
     *               避免与主竞技场共享的 DB 备份互相覆盖导致断线还原串场
     */
    private void backupInventory(Player player, boolean skipDb) {
        String playerName = player.getName();

        InventoryBackup backup = new InventoryBackup(
                player.getInventory().getContents(),
                player.getInventory().getArmorContents(),
                player.getInventory().getItemInOffHand(),
                player.getLevel(),
                player.getExp()
        );

        inventoryBackups.put(playerName, backup);

        // 同时保存到数据库（用于断线还原）；私人房间跳过（仅内存，见上）
        if (!skipDb) {
            db.savePvpInventoryBackup(
                    playerName,
                    serializeItems(backup.contents),
                    serializeItems(backup.armor),
                    serializeItem(backup.offHand),
                    backup.expLevel,
                    backup.exp
            );
        }

        plugin.getLogger().info("[PVP] 已备份玩家 " + playerName + " 的背包"
                + (skipDb ? "（私人房间：仅内存，跳过DB）" : ""));
    }

    /**
     * 恢复玩家背包
     */
    private void restoreInventory(Player player) {
        String playerName = player.getName();

        // 先从缓存获取
        InventoryBackup backup = inventoryBackups.remove(playerName);

        // 缓存没有则从数据库获取
        if (backup == null) {
            String[] data = db.getPvpInventoryBackup(playerName);
            if (data != null) {
                backup = new InventoryBackup(
                        deserializeItems(data[0]),
                        deserializeItems(data[1]),
                        deserializeItem(data[2]),
                        Integer.parseInt(data[3]),
                        Float.parseFloat(data[4])
                );
                // 删除数据库备份
                db.deletePvpInventoryBackup(playerName);
            }
        }

        if (backup != null) {
            player.getInventory().setContents(backup.contents);
            player.getInventory().setArmorContents(backup.armor);
            player.getInventory().setItemInOffHand(backup.offHand);
            player.setLevel(backup.expLevel);
            player.setExp(backup.exp);
            // ★ 无论备份来自缓存还是数据库，还原后必须清理数据库备份，
            //   否则断线重连时 onPlayerJoin 会再次覆盖玩家当前背包（序列化生效后的隐藏坑）
            db.deletePvpInventoryBackup(playerName);
            plugin.getLogger().info("[PVP] 已还原玩家 " + playerName + " 的背包"
                    + "（主手=" + (backup.contents != null && backup.contents.length > 0
                            ? backup.contents[0] : null)
                    + " 盔甲=" + (backup.armor != null ? backup.armor.length : 0) + "格）");
        } else {
            // ★ 续17：未找到备份是重大事故信号（空白背包根源），必须 loud 告警 + 线程栈，
            //   便于从日志直接定位是哪条链路把备份弄丢的。
            plugin.getLogger().warning("[PVP] 未找到玩家 " + playerName + " 的背包备份"
                    + "（续17：还原失败，玩家背包将保持现状）");
        }
    }

    /**
     * 清空玩家背包
     */
    private void clearInventory(Player player) {
        player.getInventory().clear();
        player.getInventory().setArmorContents(new ItemStack[4]);
        player.getInventory().setItemInOffHand(null);
        player.setLevel(0);
        player.setExp(0.0f);
    }

    /**
     * 回收PVP装备
     */
    private void 回收PVPEquipment(Player player) {
        回收PVPEquipment(player, false);
    }

    /**
     * ★ 第123批续17：回收PVP装备时把回收物返还玩家背包（放进行列）。
     *   旧实现直接置 null 销毁 —— 断线当场回收 + 还原背包后，回收的 PVP 装备
     *   凭空消失，等于玩家进竞技场前背包里的物品被吞（用户反馈"给了个空白背包"
     *   的另一半原因）。现在：回收的 PVP 装备先尝试放回背包空槽，放不下的才销毁，
     *   并打日志列出销毁清单（防静默吞物）。
     */
    private void 回收PVPEquipment(Player player, boolean returnToInventory) {
        java.util.List<ItemStack> reclaimed = new ArrayList<>();
        ItemStack[] contents = player.getInventory().getContents();
        for (int i = 0; i < contents.length; i++) {
            if (contents[i] != null && isPVPEquipment(contents[i])) {
                reclaimed.add(contents[i].clone());
                contents[i] = null;
            }
        }
        player.getInventory().setContents(contents);

        ItemStack[] armor = player.getInventory().getArmorContents();
        for (int i = 0; i < armor.length; i++) {
            if (armor[i] != null && isPVPEquipment(armor[i])) {
                reclaimed.add(armor[i].clone());
                armor[i] = null;
            }
        }
        player.getInventory().setArmorContents(armor);

        ItemStack offHand = player.getInventory().getItemInOffHand();
        if (offHand != null && isPVPEquipment(offHand)) {
            reclaimed.add(offHand.clone());
            player.getInventory().setItemInOffHand(null);
        }

        if (returnToInventory && !reclaimed.isEmpty()) {
            java.util.List<ItemStack> overflow = new ArrayList<>();
            for (ItemStack it : reclaimed) {
                java.util.HashMap<Integer, ItemStack> left =
                        player.getInventory().addItem(it);
                if (left != null && !left.isEmpty()) {
                    overflow.addAll(left.values());
                }
            }
            if (!overflow.isEmpty()) {
                plugin.getLogger().warning("[PVP] 回收PVP装备时背包已满，以下装备无法返还将销毁: "
                        + overflow.stream().map(i -> i.getType().name() + "x" + i.getAmount())
                        .collect(java.util.stream.Collectors.joining(", "))
                        + " 玩家=" + player.getName());
            } else {
                plugin.getLogger().info("[PVP] 回收的 " + reclaimed.size()
                        + " 件PVP装备已返还玩家背包 玩家=" + player.getName());
            }
        }
    }

    /**
     * 检查物品是否是PVP装备（覆盖所有档位）
     */
    private boolean isPVPEquipment(ItemStack item) {
        if (item == null) return false;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return false;
        List<String> lore = meta.getLore();
        if (lore == null) return false;
        for (String line : lore) {
            if (line != null && line.contains("PVP竞技场专属")) return true;
        }
        return false;
    }

    /**
     * 打开装备选择GUI
     */
    public void openEquipmentSelection(Player player) {
        String name = player.getName();

        // ★ 2026-12-10 专属武器/自定义盔甲：跳过GUI，只发自定义装备不发默认铁套
        PVPCustomModeManager.CustomConfig selCfg = customCfg.get(name);
        // ★ 2026-12-12 tp/join 无配置加入：查世界中已有玩家是否有模板配置，有则继承
        if ((selCfg == null || (selCfg.specifiedWeapons.isEmpty() && !selCfg.customArmor))
                && isPVPWorld(player.getWorld())) {
            for (Player existing : player.getWorld().getPlayers()) {
                if (existing.equals(player)) continue;
                PVPCustomModeManager.CustomConfig existingCfg = customCfg.get(existing.getName());
                if (existingCfg != null
                        && (!existingCfg.specifiedWeapons.isEmpty() || existingCfg.customArmor)) {
                    selCfg = existingCfg;
                    customCfg.put(name, existingCfg);
                    plugin.getLogger().info("[PVP] 玩家 " + name + " tp/join继承模板配置来自 " + existing.getName()
                            + ": " + existingCfg.describeForLog());
                    break;
                }
            }
        }
        if (selCfg != null && (!selCfg.specifiedWeapons.isEmpty() || selCfg.customArmor)) {
            // 只发专属武器 + 自定义盔甲，不发默认铁套
            giveSpecifiedWeapons(player, selCfg.specifiedWeapons);
            giveCustomArmor(player, selCfg);
            equipmentConfirmed.add(name);
            cancelKickTimeout(name);
            player.sendMessage("§a§l装备已就绪（含专属武器: " + String.join("、", selCfg.specifiedWeapons) + "）");
            plugin.getLogger().info("[PVP] 玩家 " + name + " 专属武器直接发放: " + String.join("、", selCfg.specifiedWeapons)
                    + (selCfg.customArmor ? " 盔甲:" + selCfg.armorHelmet + "/" + selCfg.armorChestplate + "/" + selCfg.armorLeggings + "/" + selCfg.armorBoots : ""));
            return;
        }

        // ★ 永久确认：选装一次即锁定，退出再进入也不能重新选装
        if (permanentlyConfirmed.contains(name)) {
            // 恢复之前保存的选装状态到临时map（供 equipFullSet 和 openAdjustmentGUI 读取）
            SavedSelection saved = savedSelections.get(name);
            if (saved != null) {
                selWeaponTier.put(name, saved.weaponTier);
                selArmorTier.put(name, saved.armorTier);
                selRangedWeapon.put(name, saved.rangedWeapon);
                selEnchant.put(name, saved.enchant);
                selShield.put(name, saved.shield);
                selFood.put(name, saved.food);
            }
            // ★ 关键：背包已在 onPlayerEnterPVPWorld 中清空，必须重新发放锁定装备
            equipFullSet(player);
            // 标记本次进入已确认（超时遣返不触发）
            equipmentConfirmed.add(name);
            cancelKickTimeout(name);
            openAdjustmentGUI(player);
            player.sendMessage("§a§l装备已就绪（沿用上次选择）");
            return;
        }

        // ★ 已确认装备的玩家（同一次进入内）→ 打开调整GUI（仅食物/盾牌/弓弩，其他锁定）
        if (equipmentConfirmed.contains(name)) {
            openAdjustmentGUI(player);
            return;
        }

        // ★ 记录GUI打开时间（宽限期机制：此后短时间内内的关闭事件不触发遣返）
        guiOpenedMillis.put(name, System.currentTimeMillis());
        graceReopenCount.put(name, 0);

        // ★ 第121批：强制装备=开 仅锁定 武器材质/护甲材质/附魔 三项（GUI 里灰显不可点不可改）；
        //   弓/弩/熟食/盾牌 未锁定时仍可自由切换选装。强制=关 时全员不锁定，自由选。
        //   第120批的「非房主直接跳 GUI 发统一装备」已删（与 121 批需求冲突：强制模式也要让玩家
        //   在 GUI 里搭配弓弩/熟食/盾）。
        PVPCustomModeManager.CustomConfig openCfg = customCfg.get(name);
        boolean forceEquip = (openCfg != null) ? openCfg.forceEquip : true;
        boolean isOwner = (customModeOwner != null && customModeOwner.equals(name));
        // ★ 第121批续：房主拥有「一次性选装权限」——开 GUI 时若 lock 尚未固化，房主先以默认档
        //   选装（GUI 可点），选完点确认才把 lock 定死给后续玩家；非房主在 forceEquip 下
        //   lock 一旦固化即锁定。原先硬编码 0=铁套直接定死，房主进屋就是铁套、无选装机会。
        boolean isFirst = isOwner && (lockedWeaponOwner == null);
        if (isFirst && forceEquip) {
            lockedWeaponOwner = name;
            lockedWeaponTier = 0;
            lockedArmorOwner = name;
            lockedArmorTier = 0;
            lockedEnchantOwner = name;
            // ★ 第121批续16-遗留修复：join 无参默认 = 强制装备+附魔+自由盾。
            //   原 lockedEnchant=false 与用户语义「默认附魔」矛盾 → 非房主被 lock 成无附魔，
            //   与房主实际选的附魔不一致。修复：默认固化附魔=开启（房主开 GUI 后可自己关）。
            lockedEnchant = true;
        }
        // 为所有玩家初始化默认值（强制模式下材质/附魔默认跟随锁定值，非强制模式自由）
        // ★ 第121批续4：盾模式判定提前到 selShield 默认初始化前——OFF 时默认不选盾（false），
        //   避免旧逻辑 selShield 默认硬编码 true 导致「盾关了还发盾」。
        // ★ 第121批续12：公开房（customModeOwner==null）不再默认 OFF 误报锁定，交 resolveShieldMode 兜底 FREE
        PVPCustomModeManager.ShieldMode shieldMode = resolveShieldMode(name);
        // ★ 2026-12-13 附魔三态
        PVPCustomModeManager.SpellMode spellMode = resolveSpellMode(name);

        if (!selWeaponTier.containsKey(name)) selWeaponTier.put(name, lockedWeaponTier != null ? lockedWeaponTier : 0);
        if (!selArmorTier.containsKey(name)) selArmorTier.put(name, lockedArmorTier != null ? lockedArmorTier : 0);
        if (!selEnchant.containsKey(name)) {
            if (spellMode == PVPCustomModeManager.SpellMode.ON) selEnchant.put(name, true);
            else if (spellMode == PVPCustomModeManager.SpellMode.OFF) selEnchant.put(name, false);
            else if (spellMode == PVPCustomModeManager.SpellMode.FREE) selEnchant.put(name, false);  // FREE: 默认不附魔，玩家自己开
            else selEnchant.put(name, lockedEnchant != null ? lockedEnchant : false);
        }
        if (!selShield.containsKey(name)) selShield.put(name, shieldMode != PVPCustomModeManager.ShieldMode.OFF);
        if (!selFood.containsKey(name)) selFood.put(name, FOOD_DEFAULT);
        if (!selRangedWeapon.containsKey(name)) selRangedWeapon.put(name, 0); // 0=弓(默认)

        boolean shieldLocked = (shieldMode == PVPCustomModeManager.ShieldMode.ON)
                || (shieldMode == PVPCustomModeManager.ShieldMode.OFF);
        // ★ 第121批续2：锁定判定 = 非房主 && lock已固化 && 强制开。
        //   房主（customModeOwner）在开 GUI 时永远可选（用公开房间那套原生选装，不用灰玻璃板），
        //   点选实时写 lock；非房主在 lock 固化且强制开时锁定（灰玻璃板不可点）。
        //   加 lockedXxxOwner!=null 前置防 NPE：lock 未固化时 lockedEnchant==null，
        //   解包会在 lore 处崩（第121批 NPE 根因）。
        boolean isOwnerPlayer = (customModeOwner != null && customModeOwner.equals(name));
        boolean weaponLocked = !isOwnerPlayer && forceEquip && (lockedWeaponOwner != null);
        boolean armorLocked = !isOwnerPlayer && forceEquip && (lockedArmorOwner != null);
        boolean enchantLocked = (spellMode == PVPCustomModeManager.SpellMode.ON || spellMode == PVPCustomModeManager.SpellMode.OFF)
                || (!isOwnerPlayer && forceEquip && (lockedEnchantOwner != null) && spellMode != PVPCustomModeManager.SpellMode.FREE);

        // ★ 队伍模式：非队长不可选装武器/护甲/附魔——仅队长可选，队员仅能预览+调食物/盾/弓弩
        RoomInfo rRoom = roomForPlayer(player);
        if (rRoom != null && !rRoom.captain.equals(name)) {
            weaponLocked = true;
            armorLocked = true;
            enchantLocked = true;
            // 同步队长已锁定的值（队长未确认前默认铁套）
            selWeaponTier.put(name, lockedWeaponTier != null ? lockedWeaponTier : 0);
            selArmorTier.put(name, lockedArmorTier != null ? lockedArmorTier : 0);
            selEnchant.put(name, lockedEnchant != null ? lockedEnchant : false);
        }

        int myWeapon = selWeaponTier.getOrDefault(name, 0);
        int myArmor = selArmorTier.getOrDefault(name, 0);
        boolean myEnchant = selEnchant.getOrDefault(name, false);
        // 盾牌默认值：ON 强制开 / OFF 默认关(且超冷) / FREE 默认开(玩家可自关)
        boolean myShield = selShield.getOrDefault(name, shieldMode != PVPCustomModeManager.ShieldMode.OFF);
        int myFood = selFood.getOrDefault(name, FOOD_DEFAULT);
        int myRanged = selRangedWeapon.getOrDefault(name, 0); // 0弓 1弩

        Inventory gui = Bukkit.createInventory(null, 54, EQUIPMENT_GUI_TITLE);

        // ★ 顶部预览（0-8）：当前所选装备
        gui.setItem(0, previewItem(SWORD_TIERS[myWeapon], "§b§l" + WEAPON_TIER_NAMES[myWeapon] + "§l剑", "§7主武器·必发"));
        gui.setItem(1, previewItem(AXE_TIERS[myWeapon], "§b§l" + WEAPON_TIER_NAMES[myWeapon] + "§l斧", "§7主武器·必发"));
        gui.setItem(2, previewItem(ARMOR_SETS[myArmor][0], "§b§l" + ARMOR_TIER_NAMES[myArmor] + "§l盔", "§7护甲·全套4件"));
        gui.setItem(3, previewItem(ARMOR_SETS[myArmor][1], "§b§l" + ARMOR_TIER_NAMES[myArmor] + "§l胸甲", "§7护甲·全套4件"));
        gui.setItem(4, previewItem(ARMOR_SETS[myArmor][2], "§b§l" + ARMOR_TIER_NAMES[myArmor] + "§l腿甲", "§7护甲·全套4件"));
        gui.setItem(5, previewItem(ARMOR_SETS[myArmor][3], "§b§l" + ARMOR_TIER_NAMES[myArmor] + "§l靴", "§7护甲·全套4件"));
        if (myShield) gui.setItem(6, previewItem(Material.SHIELD, "§a§l盾牌 ✓", "§7已选·副手装备"));
        else gui.setItem(6, grayPreview("§7盾牌 ✗", "§7未选（可开启）"));
        gui.setItem(7, previewItem(Material.COOKED_BEEF, "§c§l熟牛肉 x" + myFood, "§7补血普通食物"));

        // 信息面板（8）
        ItemStack info = new ItemStack(Material.PAPER);
        ItemMeta infoM = info.getItemMeta();
        if (infoM != null) {
            infoM.setDisplayName("§6§lPVP装备选择");
            List<String> lore = new ArrayList<>();
            lore.add("§7主武器: " + WEAPON_TIER_NAMES[myWeapon] + "§7剑 + " + WEAPON_TIER_NAMES[myWeapon] + "§7斧（必发）");
            lore.add("§7护甲: " + ARMOR_TIER_NAMES[myArmor] + "§7全套4件");
            lore.add("§7附魔: §d锋利V + 击退II");
            lore.add("");
            lore.add("§7你的附魔: " + (myEnchant ? "§a已开启" : "§c未开启"));
            lore.add("§7你的盾牌: " + (myShield ? "§a已装备" : "§c未装备"));
            lore.add("§7远程武器: " + (myRanged == 1 ? "§b弩" : "§b弓") + "§7（默认装备）");
            lore.add("§7熟牛肉: §a" + myFood + " §7个");
            if (weaponLocked || armorLocked || enchantLocked) {
                lore.add("");
                lore.add("§e⚠ 本局平衡已锁定（首人: " + lockedWeaponOwner + "）");
                if (weaponLocked) lore.add("§7  武器材质: " + WEAPON_TIER_NAMES[lockedWeaponTier != null ? lockedWeaponTier : 0]);
                if (armorLocked) lore.add("§7  护甲材质: " + ARMOR_TIER_NAMES[lockedArmorTier != null ? lockedArmorTier : 0]);
                if (enchantLocked) lore.add("§7  附魔: " + (lockedEnchant ? "开启" : "关闭"));
            }
            infoM.setLore(lore);
            info.setItemMeta(infoM);
        }
        gui.setItem(8, info);

        // 分隔线（36-44，跳过40）
        for (int i = 36; i < 45; i++) {
            if (i == 40) continue;
            gui.setItem(i, new ItemStack(Material.GRAY_STAINED_GLASS_PANE));
        }

        // 分组标签
        gui.setItem(9, labelItem("§6§l主武器材质", "§7点击直接选择，自动切换"));
        gui.setItem(18, labelItem("§6§l护甲材质", "§7点击直接选择，自动切换"));
        gui.setItem(27, labelItem("§6§l其他选项", "§7附魔 / 盾牌 / 食物"));

        // 武器材质 4 档（10-13）：铁/金/钻/合金
        for (int t = 0; t < 4; t++) {
            gui.setItem(10 + t, makeTierButton(SWORD_TIERS[t], WEAPON_TIER_NAMES[t] + "§l剑", t, myWeapon, weaponLocked, lockedWeaponTier));
        }
        // 护甲材质 4 档（19-22）：铁/金/钻/合金
        for (int t = 0; t < 4; t++) {
            gui.setItem(19 + t, makeTierButton(ARMOR_SETS[t][0], ARMOR_TIER_NAMES[t] + "§l盔", t, myArmor, armorLocked, lockedArmorTier));
        }

        // 附魔开关（28）— 仅首位玩家可切换，后续玩家灰显锁定
        ItemStack enchBtn = new ItemStack(
                enchantLocked ? Material.GRAY_STAINED_GLASS_PANE
                        : (myEnchant ? Material.LIME_STAINED_GLASS_PANE : Material.RED_STAINED_GLASS_PANE));
        ItemMeta em = enchBtn.getItemMeta();
        if (em != null) {
            em.setDisplayName(enchantLocked ? "§7§l附魔 (已锁定)"
                    : (myEnchant ? "§a§l附魔: 开" : "§c§l附魔: 关"));
            List<String> lore = new ArrayList<>();
            lore.add("§7锋利V + 击退II（作用于主武器）");
            if (enchantLocked) {
                lore.add("§e由首位玩家设定: " + (lockedEnchant ? "开启" : "关闭"));
                lore.add("§7本局不可更改");
            } else {
                lore.add(myEnchant ? "§a点击关闭" : "§a点击开启");
            }
            em.setLore(lore);
            enchBtn.setItemMeta(em);
        }
        gui.setItem(28, enchBtn);

        // 盾牌开关（30）— 第121批三态：ON=锁定开 / OFF=锁定关(超冷) / FREE=可自由开/关
        if (shieldLocked) {
            Material lockMat = myShield ? Material.LIME_STAINED_GLASS_PANE : Material.RED_STAINED_GLASS_PANE;
            ItemStack shBtnLock = new ItemStack(lockMat);
            ItemMeta smL = shBtnLock.getItemMeta();
            if (smL != null) {
                smL.setDisplayName((myShield ? "§a§l" : "§c§l")
                        + "盾牌: " + (myShield ? "强制装备" : "禁用") + " (已锁定)");
                smL.setLore(Arrays.asList("§7由房主设定: " + shieldMode.name(),
                        myShield ? "§e全员必须使用盾牌" : "§e全员不可使用盾牌（超冷）"));
                shBtnLock.setItemMeta(smL);
            }
            gui.setItem(30, shBtnLock);
        } else {
            // FREE 中间值：玩家自选开/关
            ItemStack shBtn = new ItemStack(myShield ? Material.LIME_STAINED_GLASS_PANE : Material.RED_STAINED_GLASS_PANE);
            ItemMeta sm = shBtn.getItemMeta();
            if (sm != null) {
                sm.setDisplayName(myShield ? "§a§l盾牌: 装备" : "§c§l盾牌: 不装备");
                sm.setLore(Arrays.asList("§7副手装备，可随时开关（自由模式）", myShield ? "§a点击取消" : "§a点击装备"));
                shBtn.setItemMeta(sm);
            }
            gui.setItem(30, shBtn);
        }

        // 远程武器切换（29）— 弓/弩二选一，默认弓，属默认装备
        ItemStack rwBtn = new ItemStack(myRanged == 1 ? Material.CROSSBOW : Material.BOW);
        ItemMeta rwm = rwBtn.getItemMeta();
        if (rwm != null) {
            rwm.setDisplayName(myRanged == 1 ? "§b§l远程武器: 弩" : "§a§l远程武器: 弓");
            rwm.setLore(Arrays.asList("§7点击在 弓 / 弩 之间切换", "§e当前: " + (myRanged == 1 ? "弩 (默认装备)" : "弓 (默认装备)"), "§7会同时发放对应箭矢"));
            rwBtn.setItemMeta(rwm);
        }
        gui.setItem(29, rwBtn);

        // 熟牛肉快捷数量（32-35 = 8/16/32/64，点哪个直接设为哪个）
        int[] foodOpts = {8, 16, 32, 64};
        for (int i = 0; i < 4; i++) {
            gui.setItem(32 + i, makeFoodButton(foodOpts[i], myFood));
        }

        // 确认（49）
        ItemStack confirm = new ItemStack(Material.LIME_STAINED_GLASS_PANE);
        ItemMeta confirmMeta = confirm.getItemMeta();
        if (confirmMeta != null) {
            confirmMeta.setDisplayName("§a§l确认装备（将备份你的原背包）");
            List<String> lore = new ArrayList<>();
            lore.add(WEAPON_TIER_NAMES[myWeapon] + "§7剑 + " + WEAPON_TIER_NAMES[myWeapon] + "§7斧"
                    + (myEnchant ? "（§d附魔§7）" : "（§7未附魔§7）"));
            lore.add(ARMOR_TIER_NAMES[myArmor] + "§7全套护甲");
            lore.add(myShield ? "§7含 §a盾牌" : "§7不含盾牌");
            lore.add("§7远程武器: " + (myRanged == 1 ? "§b弩" : "§b弓") + "（默认发放）");
            lore.add("§7熟牛肉 x" + myFood);
            confirmMeta.setLore(lore);
            confirm.setItemMeta(confirmMeta);
        }
        gui.setItem(49, confirm);

        player.openInventory(gui);
    }

    /**
     * 已确认装备玩家的调整GUI：武器/护甲/附魔只读锁定，仅可调食物/盾牌/弓弩
     */
    private void openAdjustmentGUI(Player player) {
        String name = player.getName();

        // ★ 第121批：盾三态（取本局房主配置）：ON=强制开 / OFF=禁用(超冷) / FREE=中间值可自选
        // ★ 第121批续12：公开房交 resolveShieldMode 兜底 FREE，避免「盾牌被锁定」误伤
        PVPCustomModeManager.ShieldMode adjShieldMode = resolveShieldMode(name);
        boolean adjShieldLocked = (adjShieldMode == PVPCustomModeManager.ShieldMode.ON)
                || (adjShieldMode == PVPCustomModeManager.ShieldMode.OFF);

        int myWeapon = selWeaponTier.getOrDefault(name, 0);
        int myArmor = selArmorTier.getOrDefault(name, 0);
        boolean myEnchant = selEnchant.getOrDefault(name, false);
        boolean myShield = selShield.getOrDefault(name, adjShieldMode != PVPCustomModeManager.ShieldMode.OFF);
        int myFood = selFood.getOrDefault(name, FOOD_DEFAULT);
        int myRanged = selRangedWeapon.getOrDefault(name, 0);

        Inventory gui = Bukkit.createInventory(null, 54, EQUIPMENT_GUI_TITLE);

        // 顶部预览（0-7）：锁定状态的装备显示
        gui.setItem(0, previewItem(SWORD_TIERS[myWeapon], "§7§l" + WEAPON_TIER_NAMES[myWeapon] + "§l剑 §c🔒", "§7已锁定·不可更改"));
        gui.setItem(1, previewItem(AXE_TIERS[myWeapon], "§7§l" + WEAPON_TIER_NAMES[myWeapon] + "§l斧 §c🔒", "§7已锁定·不可更改"));
        gui.setItem(2, previewItem(ARMOR_SETS[myArmor][0], "§7§l" + ARMOR_TIER_NAMES[myArmor] + "§l盔 §c🔒", "§7已锁定·不可更改"));
        gui.setItem(3, previewItem(ARMOR_SETS[myArmor][1], "§7§l" + ARMOR_TIER_NAMES[myArmor] + "§l胸甲 §c🔒", "§7已锁定·不可更改"));
        gui.setItem(4, previewItem(ARMOR_SETS[myArmor][2], "§7§l" + ARMOR_TIER_NAMES[myArmor] + "§l腿甲 §c🔒", "§7已锁定·不可更改"));
        gui.setItem(5, previewItem(ARMOR_SETS[myArmor][3], "§7§l" + ARMOR_TIER_NAMES[myArmor] + "§l靴 §c🔒", "§7已锁定·不可更改"));
        if (myShield) gui.setItem(6, previewItem(Material.SHIELD, "§a§l盾牌 ✓", "§7已选·点击可停用"));
        else gui.setItem(6, grayPreview("§7盾牌 ✗", "§7未选·点击可启用"));
        gui.setItem(7, previewItem(Material.COOKED_BEEF, "§c§l熟牛肉 x" + myFood, "§7可调整数量"));

        // 信息面板（8）
        ItemStack info = new ItemStack(Material.PAPER);
        ItemMeta infoM = info.getItemMeta();
        if (infoM != null) {
            infoM.setDisplayName("§6§lPVP装备调整");
            List<String> lore = new ArrayList<>();
            lore.add("§7装备已锁定，仅可调整以下选项：");
            lore.add("");
            lore.add("§e⚡ 当前装备状态");
            lore.add("§7  主武器: " + WEAPON_TIER_NAMES[myWeapon] + "§7剑 + " + WEAPON_TIER_NAMES[myWeapon] + "§7斧");
            lore.add("§7  护甲: " + ARMOR_TIER_NAMES[myArmor] + "§7全套4件");
            lore.add("§7  附魔: " + (myEnchant ? "§a已开启" : "§c未开启"));
            lore.add("");
            lore.add("§a↕ 可调整项:");
            lore.add("§7  - 食物补给数量");
            lore.add("§7  - 盾牌启用/停用");
            lore.add("§7  - 弓/弩切换");
            infoM.setLore(lore);
            info.setItemMeta(infoM);
        }
        gui.setItem(8, info);

        // 分隔线（36-44，跳过40）
        for (int i = 36; i < 45; i++) {
            if (i == 40) continue;
            gui.setItem(i, new ItemStack(Material.GRAY_STAINED_GLASS_PANE));
        }

        // 分组标签：武器/护甲标为已锁定
        gui.setItem(9, labelItem("§7§l主武器材质 §c(已锁定)", "§7首次选装后不可更改"));
        gui.setItem(18, labelItem("§7§l护甲材质 §c(已锁定)", "§7首次选装后不可更改"));
        gui.setItem(27, labelItem("§6§l可调整选项", "§7点击直接切换/选择"));

        // 武器材质（10-13）：全部只读灰显
        for (int t = 0; t < 4; t++) {
            ItemStack btn;
            if (t == myWeapon) {
                btn = new ItemStack(SWORD_TIERS[t]);
                ItemMeta bm = btn.getItemMeta();
                if (bm != null) {
                    bm.setDisplayName("§7" + WEAPON_TIER_NAMES[t] + "剑 §a✔");
                    bm.setLore(Arrays.asList("§7已锁定"));
                    btn.setItemMeta(bm);
                }
            } else {
                btn = grayPreview("§7" + WEAPON_TIER_NAMES[t] + "剑", "§7已锁定");
            }
            gui.setItem(10 + t, btn);
        }

        // 护甲材质（19-22）：全部只读灰显
        for (int t = 0; t < 4; t++) {
            ItemStack btn;
            if (t == myArmor) {
                btn = new ItemStack(ARMOR_SETS[t][0]);
                ItemMeta bm = btn.getItemMeta();
                if (bm != null) {
                    bm.setDisplayName("§7" + ARMOR_TIER_NAMES[t] + "盔 §a✔");
                    bm.setLore(Arrays.asList("§7已锁定"));
                    btn.setItemMeta(bm);
                }
            } else {
                btn = grayPreview("§7" + ARMOR_TIER_NAMES[t] + "盔", "§7已锁定");
            }
            gui.setItem(19 + t, btn);
        }

        // 附魔（28）：只读灰显
        ItemStack enchBtn = grayPreview(
                myEnchant ? "§7附魔: 开 §c(已锁定)" : "§7附魔: 关 §c(已锁定)",
                "§7首次选装后不可更改");
        gui.setItem(28, enchBtn);

        // 盾牌开关（30）— 第121批三态：ON=锁定开 / OFF=锁定关(超冷) / FREE=可自由开/关
        if (adjShieldLocked) {
            ItemStack shBtnLock = new ItemStack(myShield ? Material.LIME_STAINED_GLASS_PANE
                    : Material.RED_STAINED_GLASS_PANE);
            ItemMeta smL = shBtnLock.getItemMeta();
            if (smL != null) {
                smL.setDisplayName((myShield ? "§a§l" : "§c§l")
                        + "盾牌: " + (myShield ? "强制装备" : "禁用") + " (已锁定)");
                smL.setLore(Arrays.asList("§7由房主设定: " + adjShieldMode.name(),
                        myShield ? "§e全员必须使用盾牌" : "§e全员不可使用盾牌（超冷）"));
                shBtnLock.setItemMeta(smL);
            }
            gui.setItem(30, shBtnLock);
        } else {
            ItemStack shBtn = new ItemStack(myShield ? Material.LIME_STAINED_GLASS_PANE
                    : Material.RED_STAINED_GLASS_PANE);
            ItemMeta sm = shBtn.getItemMeta();
            if (sm != null) {
                sm.setDisplayName(myShield ? "§a§l盾牌: 装备" : "§c§l盾牌: 不装备");
                sm.setLore(Arrays.asList("§7副手装备（自由模式）", myShield ? "§a点击取消" : "§a点击装备"));
                shBtn.setItemMeta(sm);
            }
            gui.setItem(30, shBtn);
        }

        // 远程武器切换（29）— 可调整
        ItemStack rwBtn = new ItemStack(myRanged == 1 ? Material.CROSSBOW : Material.BOW);
        ItemMeta rwm = rwBtn.getItemMeta();
        if (rwm != null) {
            rwm.setDisplayName(myRanged == 1 ? "§b§l远程武器: 弩" : "§a§l远程武器: 弓");
            rwm.setLore(Arrays.asList("§7点击在 弓 / 弩 之间切换",
                    "§e当前: " + (myRanged == 1 ? "弩" : "弓"),
                    "§7调整后立即生效"));
            rwBtn.setItemMeta(rwm);
        }
        gui.setItem(29, rwBtn);

        // 熟牛肉快捷数量（32-35 = 8/16/32/64）
        int[] foodOpts = {8, 16, 32, 64};
        for (int i = 0; i < 4; i++) {
            gui.setItem(32 + i, makeFoodButton(foodOpts[i], myFood));
        }

        // 关闭按钮（49）
        ItemStack close = new ItemStack(Material.BARRIER);
        ItemMeta cm = close.getItemMeta();
        if (cm != null) {
            cm.setDisplayName("§c§l关闭");
            cm.setLore(Arrays.asList("§7关闭装备调整界面"));
            close.setItemMeta(cm);
        }
        gui.setItem(49, close);

        player.openInventory(gui);
    }

    private ItemStack previewItem(Material mat, String name, String desc) {
        ItemStack it = new ItemStack(mat);
        ItemMeta m = it.getItemMeta();
        if (m != null) {
            m.setDisplayName(name);
            m.setLore(Arrays.asList(desc));
            it.setItemMeta(m);
        }
        return it;
    }

    private ItemStack grayPreview(String name, String desc) {
        return previewItem(Material.GRAY_STAINED_GLASS_PANE, name, desc);
    }

    private ItemStack labelItem(String name, String desc) {
        ItemStack it = new ItemStack(Material.NAME_TAG);
        ItemMeta m = it.getItemMeta();
        if (m != null) {
            m.setDisplayName(name);
            m.setLore(Arrays.asList(desc));
            it.setItemMeta(m);
        }
        return it;
    }

    private ItemStack makeTierButton(Material mat, String label, int tier, int selectedTier, boolean locked, Integer lockedTier) {
        boolean selected = (tier == selectedTier);
        // ★ 第121批续2：房主可选装备时（未锁定）一律用对应材质物品直接渲染，
        //   不再用灰色玻璃板占位符——保持与公开房间原生选装一致的观感，
        //   灰色玻璃板仅用于「已锁定且非当前选中」的不可点项（公开房间无此场景）。
        ItemStack it;
        if (locked && !selected) {
            it = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        } else {
            it = new ItemStack(mat);
        }
        ItemMeta m = it.getItemMeta();
        if (m != null) {
            String mark = selected ? " §a✔" : "";
            m.setDisplayName((locked && !selected ? "§7§l" : "") + label + mark);
            List<String> lore = new ArrayList<>();
            if (locked) {
                lore.add("§e本局已由首位玩家锁定");
                int lt = (lockedTier != null) ? lockedTier : 0;
                lore.add("§7锁定材质: " + (lt >= 0 && lt < WEAPON_TIER_NAMES.length ? WEAPON_TIER_NAMES[lt] : "?"));
                lore.add("§7不可更改");
            } else if (selected) {
                lore.add("§a当前选择，点击取消");
            } else {
                lore.add("§a点击选择此材质");
            }
            m.setLore(lore);
            it.setItemMeta(m);
        }
        return it;
    }

    private ItemStack makeFoodButton(int foodVal, int currentFood) {
        boolean selected = (foodVal == currentFood);
        ItemStack it = selected ? new ItemStack(Material.LIME_STAINED_GLASS_PANE) : new ItemStack(Material.PAPER);
        ItemMeta m = it.getItemMeta();
        if (m != null) {
            m.setDisplayName((selected ? "§a§l" : "§e§l") + "熟牛肉 x" + foodVal + (selected ? " ✔" : ""));
            m.setLore(Arrays.asList(selected ? "§a当前数量" : "§a点击设为 " + foodVal + " 个"));
            it.setItemMeta(m);
        }
        return it;
    }

    // ★ 旧5档护甲系统已废弃（2026-07-09 改版为铁剑+铁斧+可选盾牌+可选附魔+可调熟牛肉）
    //   原 buildTierEquipment(EquipmentTier) 与 makePotion 整体移除，装备由 equipFullSet 按新模型直接构建。

    /**
     * 创建带PVP标记的箭矢堆
     */
    private ItemStack makeArrowStack(int amount) {
        ItemStack arrows = new ItemStack(Material.ARROW, amount);
        ItemMeta m = arrows.getItemMeta();
        if (m != null) {
            m.setDisplayName("§b§lPVP箭矢");
            m.setLore(Arrays.asList("§7远程武器弹药", PVP_ITEM_MARKER));
            arrows.setItemMeta(m);
        }
        return arrows;
    }

    // ========== pvp.md 第三部分：新增道具制作 ==========

    private ItemStack makeExplosiveBow() {
        ItemStack bow = new ItemStack(Material.BOW);
        ItemMeta m = bow.getItemMeta();
        if (m != null) {
            m.setDisplayName(EXPLOSIVE_BOW_NAME);
            m.setLore(Arrays.asList("§7落点即刻爆炸(半径约4格,不破坏地形)", "§7连续击杀5次获得", PVP_ITEM_MARKER));
            // ★ 最大耐久3：射出3发即由MC自行销毁（★ setMaxDamage=设"最大耐久"，
            //   不是 setDurability=设"已损耗点数"——后者会让弓到手就几乎全新）
            if (m instanceof Damageable d) d.setMaxDamage(3);
            bow.setItemMeta(m);
        }
        return bow;
    }

    private ItemStack makePiercingBow() {
        ItemStack bow = new ItemStack(Material.BOW);
        ItemMeta m = bow.getItemMeta();
        if (m != null) {
            m.setDisplayName(PIERCING_BOW_NAME);
            m.setLore(Arrays.asList("§7命中玩家时造成4点魔法伤害(无视护甲)", "§7连续击杀3次获得", PVP_ITEM_MARKER));
            // ★ 最大耐久3：射出3发即由MC自行销毁（★ setMaxDamage=设"最大耐久"，
            //   不是 setDurability=设"已损耗点数"——后者会让弓到手就几乎全新）
            if (m instanceof Damageable d) d.setMaxDamage(3);
            bow.setItemMeta(m);
        }
        return bow;
    }

    private ItemStack makeFireBow() {
        ItemStack bow = new ItemStack(Material.BOW);
        ItemMeta m = bow.getItemMeta();
        if (m != null) {
            m.setDisplayName(FIRE_BOW_NAME);
            m.setLore(Arrays.asList("§7点燃落点或目标玩家", "§7累计击杀5次获得", PVP_ITEM_MARKER));
            // ★ 最大耐久3：射出3发即由MC自行销毁（★ setMaxDamage=设"最大耐久"，
            //   不是 setDurability=设"已损耗点数"——后者会让弓到手就几乎全新）
            if (m instanceof Damageable d) d.setMaxDamage(3);
            bow.setItemMeta(m);
        }
        return bow;
    }

    private ItemStack makeGlowBow() {
        ItemStack bow = new ItemStack(Material.BOW);
        ItemMeta m = bow.getItemMeta();
        if (m != null) {
            m.setDisplayName(GLOW_BOW_NAME);
            m.setLore(Arrays.asList("§7命中玩家时赋予30秒发光", "§7累计击杀3次获得", PVP_ITEM_MARKER));
            // ★ 最大耐久3：射出3发即由MC自行销毁（★ setMaxDamage=设"最大耐久"，
            //   不是 setDurability=设"已损耗点数"——后者会让弓到手就几乎全新）
            if (m instanceof Damageable d) d.setMaxDamage(3);
            bow.setItemMeta(m);
        }
        return bow;
    }

    private ItemStack makeHealPotion() {
        ItemStack potion = new ItemStack(Material.SPLASH_POTION);
        PotionMeta m = (PotionMeta) potion.getItemMeta();
        if (m != null) {
            m.setDisplayName(HEAL_POTION_NAME);
            m.setLore(Arrays.asList("§7朝天发射命中自己持续10秒生命恢复2", "§7命中其他玩家同样生效", "§7连续击杀10次获得", PVP_ITEM_MARKER));
            m.addCustomEffect(new PotionEffect(PotionEffectType.REGENERATION, 200, 1), true);
            potion.setItemMeta(m);
        }
        return potion;
    }

    private ItemStack makeTotem() {
        ItemStack totem = new ItemStack(Material.TOTEM_OF_UNDYING);
        ItemMeta m = totem.getItemMeta();
        if (m != null) {
            m.setDisplayName(TOTEM_NAME);
            m.setLore(Arrays.asList("§7免除一次致命伤害", "§7累计击杀10次获得", PVP_ITEM_MARKER));
            totem.setItemMeta(m);
        }
        return totem;
    }

    private ItemStack makeTeleportScroll() {
        ItemStack scroll = new ItemStack(Material.ENDER_PEARL);
        ItemMeta m = scroll.getItemMeta();
        if (m != null) {
            m.setDisplayName(TELEPORT_SCROLL_NAME);
            m.setLore(Arrays.asList("§7使用后以自身为中心9×9随机传送", "§7连续击杀10次获得", PVP_ITEM_MARKER));
            scroll.setItemMeta(m);
        }
        return scroll;
    }

    private ItemStack makePotatoMine() {
        ItemStack mine = new ItemStack(Material.TNT);
        ItemMeta m = mine.getItemMeta();
        if (m != null) {
            m.setDisplayName(POTATO_MINE_NAME);
            m.setLore(Arrays.asList("§7右键地面种植，20秒后布防", "§7踩中者即死(种植者免疫)", "§7连续击杀5次获得", PVP_ITEM_MARKER));
            mine.setItemMeta(m);
        }
        return mine;
    }

    // ========== 新增道具识别 ==========

    private boolean isCustomBow(ItemStack item, String bowName) {
        if (item == null || item.getType() != Material.BOW) return false;
        ItemMeta m = item.getItemMeta();
        if (m == null || !m.hasDisplayName()) return false;
        return m.getDisplayName().equals(bowName);
    }

    // ========== tool.json 驱动的奖励发放辅助 ==========

    /** 武器名 → 对应的 givenXxx Set（防重复发放） */
    private Set<String> weaponGivenSet(String weaponName) {
        switch (weaponName) {
            case "穿甲弓":   return givenPiercingBow;
            case "爆炸弓":   return givenExplosiveBow;
            case "光拽弓":   return givenGlowBow;
            case "燃烧弓":   return givenFireBow;
            case "治疗球":   return givenHealPotion;
            case "传送卷轴": return givenTeleportScroll;
            case "保命符":   return givenTotem;
            case "土豆雷":   return givenPotatoMine;
            default:        return null;
        }
    }

    /** 武器名 → 制作方法 */
    private ItemStack makeToolReward(String weaponName) {
        switch (weaponName) {
            case "穿甲弓":   return makePiercingBow();
            case "爆炸弓":   return makeExplosiveBow();
            case "光拽弓":   return makeGlowBow();
            case "燃烧弓":   return makeFireBow();
            case "治疗球":   return makeHealPotion();
            case "传送卷轴": return makeTeleportScroll();
            case "保命符":   return makeTotem();
            case "土豆雷":   return makePotatoMine();
            default:        return null;
        }
    }

    /** 武器名 → 显示名（带颜色码） */
    private String rewardName(String weaponName) {
        switch (weaponName) {
            case "穿甲弓":   return "§6穿甲弓§7(命中造成魔法伤害)";
            case "爆炸弓":   return "§c爆炸弓§7(落点爆炸)";
            case "光拽弓":   return "§b光拽弓§7(命中赋予发光)";
            case "燃烧弓":   return "§e燃烧弓§7(点燃目标)";
            case "治疗球":   return "§a治疗球§7(自我恢复)";
            case "传送卷轴": return "§5传送卷轴§7(9×9随机传送)";
            case "保命符":   return "§d保命符§7(免除一次致命伤害)";
            case "土豆雷":   return "§6土豆雷§7(种植20秒后布防,踩中即死)";
            default:        return weaponName;
        }
    }

    private ItemStack makeWeapon(Material mat, String name, boolean enchant) {
        ItemStack item = new ItemStack(mat);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(name);
            List<String> lore = new ArrayList<>();
            lore.add("§7PVP竞技场主武器");
            if (enchant) {
                // ★ 新附魔：锋利V + 击退II（取代旧 SHARPNESS4/UNBREAKING3/MENDING1）
                meta.addEnchant(org.bukkit.enchantments.Enchantment.SHARPNESS, 5, true);
                meta.addEnchant(org.bukkit.enchantments.Enchantment.KNOCKBACK, 2, true);
                lore.add("§d附魔: 锋利V + 击退II");
            } else {
                lore.add("§7未附魔");
            }
            lore.add(PVP_ITEM_MARKER);
            meta.setLore(lore);
            item.setItemMeta(meta);
        }
        return item;
    }

    /**
     * 处理装备选择GUI点击
     */
    public boolean handleEquipmentClick(Player player, int slot) {
        if (!player.getOpenInventory().getTitle().equals(EQUIPMENT_GUI_TITLE)) {
            return false;
        }

        if (!inPVPArena.contains(player.getName())) {
            return false;
        }

        String name = player.getName();

        // ★ 已确认装备 → 调整模式：仅允许调整食物/盾牌/弓弩，其余全部锁定
        boolean confirmed = equipmentConfirmed.contains(name);
        if (confirmed) {
            // 武器材质（10-13）— 锁定
            if (slot >= 10 && slot <= 13) {
                player.sendMessage("§e[PVP] §7装备已锁定，不可更改武器材质");
                player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0f, 1.0f);
                return true;
            }
            // 护甲材质（19-22）— 锁定
            if (slot >= 19 && slot <= 22) {
                player.sendMessage("§e[PVP] §7装备已锁定，不可更改护甲材质");
                player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0f, 1.0f);
                return true;
            }
            // 附魔（28）— 锁定
            if (slot == 28) {
                player.sendMessage("§e[PVP] §7附魔已锁定，不可更改");
                player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0f, 1.0f);
                return true;
            }
            // 盾牌（30）— 可调整（仅 FREE 模式；ON/OFF 已由房主锁定）
            if (slot == 30) {
                // ★ 第121批续12：公开房交 resolveShieldMode 兜底 FREE
                PVPCustomModeManager.ShieldMode md = resolveShieldMode(name);
                if (md == PVPCustomModeManager.ShieldMode.ON
                        || md == PVPCustomModeManager.ShieldMode.OFF) {
                    player.sendMessage("§e[PVP] §7本局盾牌模式已由房主锁定（" + md.name() + "），不可更改");
                    player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0f, 1.0f);
                    return true;
                }
                boolean cur = selShield.getOrDefault(name, true);
                selShield.put(name, !cur);
                reEquipAdjustments(player);
                guiReopening.add(name);
                openAdjustmentGUI(player);
                player.sendMessage("§a[PVP] 盾牌已" + (!cur ? "§a装备" : "§c取消") + "（自由模式）");
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.2f);
                return true;
            }
            // 远程武器（29）— 可调整
            if (slot == 29) {
                int cur = selRangedWeapon.getOrDefault(name, 0);
                selRangedWeapon.put(name, cur == 0 ? 1 : 0);
                reEquipAdjustments(player);
                guiReopening.add(name);
                openAdjustmentGUI(player);
                player.sendMessage("§a[PVP] 远程武器已切换为 " + (cur == 0 ? "§b弩" : "§b弓"));
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.2f);
                return true;
            }
            // 食物数量（32-35）— 可调整
            if (slot >= 32 && slot <= 35) {
                int[] foodOpts = {8, 16, 32, 64};
                int food = foodOpts[slot - 32];
                selFood.put(name, food);
                reEquipAdjustments(player);
                guiReopening.add(name);
                openAdjustmentGUI(player);
                player.sendMessage("§a[PVP] 熟牛肉数量已设为 " + food);
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.5f, 1.0f);
                return true;
            }
            // 关闭（49）
            if (slot == 49) {
                player.closeInventory();
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.5f, 1.0f);
                return true;
            }
            // 预览区/标签（0-8, 9, 18, 27）：仅音效
            if ((slot >= 0 && slot <= 8) || slot == 9 || slot == 18 || slot == 27) {
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.5f, 1.0f);
                return true;
            }
            return false;
        }

        // ★ 第121批续2：锁定口径与渲染一致——房主永不锁定（可用公开房间原生选装），
        //   非房主在 lock 固化后锁定。原写法 !lockedXxxOwner.equals(name) 在房主未设 lock
        //   时（lockedXxxOwner==null）会把房主误判为锁定 → 房主被灰玻璃板挡住。
        boolean clickOwner = (customModeOwner != null && customModeOwner.equals(name));
        boolean weaponLocked = !clickOwner && lockedWeaponOwner != null;
        boolean armorLocked = !clickOwner && lockedArmorOwner != null;
        // ★ 2026-12-14 附魔锁定口径与 GUI 打开一致：ON/OFF 强制锁定；FREE 时仅强制装备=开才锁首人值
        PVPCustomModeManager.SpellMode clickSpellMode = resolveSpellMode(name);
        PVPCustomModeManager.CustomConfig clickCfg = customCfg.get(name);
        boolean clickForceEquip = (clickCfg != null) ? clickCfg.forceEquip : true;
        boolean enchantLocked = (clickSpellMode == PVPCustomModeManager.SpellMode.ON
                || clickSpellMode == PVPCustomModeManager.SpellMode.OFF)
                || (!clickOwner && clickForceEquip && lockedEnchantOwner != null
                    && clickSpellMode != PVPCustomModeManager.SpellMode.FREE);

        // ★ 队伍模式：非队长不可选装武器/护甲/附魔
        RoomInfo clickRoom = roomForPlayer(player);
        if (clickRoom != null && !clickRoom.captain.equals(name)) {
            weaponLocked = true;
            armorLocked = true;
            enchantLocked = true;
        }

        // ★ 武器材质直选（10-13）：铁/金/钻/合金，点哪个直接切换
        if (slot >= 10 && slot <= 13) {
            int tier = slot - 10;
            if (weaponLocked) {
                int lt = (lockedWeaponTier != null) ? lockedWeaponTier : 0;
                if (tier == lt) { player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.5f, 1.0f); return true; }
                player.sendMessage("§e[PVP] §7本局武器材质已由首位玩家锁定，不可更改");
                player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0f, 1.0f);
                return true;
            }
            selWeaponTier.put(name, tier);
            // ★ 第121批续16-遗留修复：全局 lock 只能由房主（clickOwner）定死。
            //   原逻辑非房主点选也写 lockedWeaponTier → 房主还没定 lock 就被后来者改写，
            //   且 equipFullSet 发放时非房主读自己的 selWeaponTier 不跟随 lock（强制装备失效）。
            //   修复：仅房主点选时写全局 lock；非房主只写自己的 sel，发放时跟随房主 lock。
            if (clickOwner) lockedWeaponTier = tier; // 房主实时定锁
            equipInteracted.add(name);
            guiReopening.add(name);
            openEquipmentSelection(player);
            player.sendMessage("§a[PVP] 主武器材质已选: " + WEAPON_TIER_NAMES[tier] + "（" + WEAPON_TIER_NAMES[tier] + "§l剑 + " + WEAPON_TIER_NAMES[tier] + "§l斧）");
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.2f);
            return true;
        }

        // ★ 护甲材质直选（19-22）：铁/金/钻/合金，点哪个直接切换
        if (slot >= 19 && slot <= 22) {
            int tier = slot - 19;
            if (armorLocked) {
                int lt = (lockedArmorTier != null) ? lockedArmorTier : 0;
                if (tier == lt) { player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.5f, 1.0f); return true; }
                player.sendMessage("§e[PVP] §7本局护甲材质已由首位玩家锁定，不可更改");
                player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0f, 1.0f);
                return true;
            }
            selArmorTier.put(name, tier);
            // ★ 同上：全局 lock 仅房主可定，非房主只写自己的 sel
            if (clickOwner) lockedArmorTier = tier;
            equipInteracted.add(name);
            guiReopening.add(name);
            openEquipmentSelection(player);
            player.sendMessage("§a[PVP] 护甲材质已选: " + ARMOR_TIER_NAMES[tier] + "（全套4件）");
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.2f);
            return true;
        }

        // 附魔开关（28）— 仅首位玩家可切换，后续玩家锁定不可改
        if (slot == 28) {
            if (enchantLocked) {
                player.sendMessage("§e[PVP] §7本局附魔已由首位玩家锁定，不可更改");
                player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0f, 1.0f);
                return true;
            }
            boolean cur = selEnchant.getOrDefault(name, false);
            selEnchant.put(name, !cur);
            // ★ 同上：全局附魔 lock 仅房主可定，非房主只写自己的 sel
            if (clickOwner) lockedEnchant = !cur;
            equipInteracted.add(name);
            guiReopening.add(name);
            openEquipmentSelection(player);
            player.sendMessage("§a[PVP] 主武器附魔已" + (!cur ? "§d开启（锋利V+击退II）" : "§7关闭"));
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.2f);
            return true;
        }

        // 盾牌开关（30）— 第121批三态：ON/OFF 锁定时拒点，FREE 可自由切换
        if (slot == 30) {
            // ★ 第121批续12：公开房交 resolveShieldMode 兜底 FREE
            PVPCustomModeManager.ShieldMode md = resolveShieldMode(name);
            if (md == PVPCustomModeManager.ShieldMode.ON
                    || md == PVPCustomModeManager.ShieldMode.OFF) {
                player.sendMessage("§e[PVP] §7本局盾牌模式已由房主锁定（" + md.name() + "），不可更改");
                player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0f, 1.0f);
                return true;
            }
            boolean cur = selShield.getOrDefault(name, true);
            selShield.put(name, !cur);
            equipInteracted.add(name);
            guiReopening.add(name);
            openEquipmentSelection(player);
            player.sendMessage("§a[PVP] 盾牌已" + (!cur ? "§a装备" : "§c取消") + "（自由模式）");
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.2f);
            return true;
        }

        // 远程武器切换（29）— 弓/弩二选一，默认弓
        if (slot == 29) {
            int cur = selRangedWeapon.getOrDefault(name, 0);
            selRangedWeapon.put(name, cur == 0 ? 1 : 0);
            equipInteracted.add(name);
            guiReopening.add(name);
            openEquipmentSelection(player);
            player.sendMessage("§a[PVP] 远程武器已切换为 " + (cur == 0 ? "§b弩" : "§b弓") + "§a（默认装备）");
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.2f);
            return true;
        }

        // 熟牛肉快捷数量（32-35 = 8/16/32/64），点哪个直接设为哪个
        if (slot >= 32 && slot <= 35) {
            int[] foodOpts = {8, 16, 32, 64};
            int food = foodOpts[slot - 32];
            selFood.put(name, food);
            equipInteracted.add(name);
            guiReopening.add(name);
            openEquipmentSelection(player);
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.5f, 1.0f);
            return true;
        }

        // 确认（49）→ 备份+清空+发装备
        if (slot == 49) {
            equipInteracted.add(name);
            guiReopening.add(name);
            player.closeInventory();
            confirmEquipment(player);
            return true;
        }

        // 预览区 / 标签（0-8, 9, 18, 27）：仅音效，不操作
        if ((slot >= 0 && slot <= 8) || slot == 9 || slot == 18 || slot == 27) {
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.5f, 1.0f);
            return true;
        }

        return false;
    }

    /**
     * 装备全套PVP装备到玩家背包（按新模型：铁剑+铁斧+可选盾牌+可选附魔+可调熟牛肉）
     */
    private void equipFullSet(Player player) {
        String name = player.getName();

        // ★ 徒手模式：不发任何装备（pvp.md 第一关）
        if (bareHandsPlayers.contains(name)) {
            plugin.getLogger().info("[PVP] 玩家 " + name + " 徒手模式：跳过发装备");
            return;
        }

        // ★ 公平锁定：非首人玩家强制使用首人定死的附魔值；首人使用自身选择
        //   自定义模式"强制装备=否"时跳过锁定，全员自由选择
        PVPCustomModeManager.CustomConfig cfg = customCfg.get(name);
        boolean forceEquip = (cfg != null) ? cfg.forceEquip : true;
        // ★ 2026-12-13 附魔三态：ON=统一附魔(强制true) / OFF=统一不附魔(强制false) / FREE=自由选定
        PVPCustomModeManager.SpellMode spellMode = resolveSpellMode(name);
        boolean enchant;
        if (spellMode == PVPCustomModeManager.SpellMode.ON) {
            enchant = true;  // 统一附魔
        } else if (spellMode == PVPCustomModeManager.SpellMode.OFF) {
            enchant = false;  // 统一不附魔
        } else if (forceEquip && lockedEnchantOwner != null
                && !lockedEnchantOwner.equals(name) && spellMode != PVPCustomModeManager.SpellMode.FREE) {
            enchant = (lockedEnchant != null) ? lockedEnchant : false;
        } else {
            enchant = selEnchant.getOrDefault(name, false);
        }
        // ★ 第121批续16-遗留修复：强制装备=开 时，非房主玩家的武器/护甲材质也必须跟随
        //   首人定死的 lock，与附魔 lock 对称。原逻辑只读 selWeaponTier/selArmorTier 玩家自己的
        //   选择 → 部分玩家打开 GUI 点过钻套/铁套后，发放时用自己的 tier，强制装备对他们失效
        //   （截图 bug：房主没选附魔，部分用户却能自选钻套/铁套+附魔）。
        //   修复后：非房主 && lock 已固化 && 强制开 → wTier/aTier 取 lock 值。
        int wTier;
        int aTier;
        if (forceEquip && lockedWeaponOwner != null
                && !lockedWeaponOwner.equals(name)) {
            wTier = (lockedWeaponTier != null) ? lockedWeaponTier : 0;
        } else {
            wTier = selWeaponTier.getOrDefault(name, 0);
        }
        if (forceEquip && lockedArmorOwner != null
                && !lockedArmorOwner.equals(name)) {
            aTier = (lockedArmorTier != null) ? lockedArmorTier : 0;
        } else {
            aTier = selArmorTier.getOrDefault(name, 0);
        }
        // ★ 第121批续4：盾模式统一取房主键（customModeOwner），非房主键 customCfg.get(name)
        //   取不到房主配置会导致 OFF 误判成默认 true → 盾关了还发盾。
        // ★ 第121批续12：公开房交 resolveShieldMode 兜底 FREE，避免 OFF 误判锁盾
        PVPCustomModeManager.ShieldMode shieldMode = resolveShieldMode(name);
        // 盾默认值：ON 强制发 / FREE 玩家自定(默认发) / OFF 不发（超冷+使用闸拦）
        boolean shield = selShield.getOrDefault(name, shieldMode != PVPCustomModeManager.ShieldMode.OFF);
        int food = selFood.getOrDefault(name, FOOD_DEFAULT);
        int rw = selRangedWeapon.getOrDefault(name, 0); // 0弓 1弩

        // 主武器：同材质剑 + 斧（两者都发，附魔作用于两者）
        player.getInventory().addItem(makeWeapon(SWORD_TIERS[wTier], "§l" + WEAPON_TIER_NAMES[wTier] + "§l剑", enchant));
        player.getInventory().addItem(makeWeapon(AXE_TIERS[wTier], "§l" + WEAPON_TIER_NAMES[wTier] + "§l斧", enchant));

        // 护甲：同材质全套 4 件（带 PVP 标记，便于回收；不附魔）
        // ★ ARMOR_SETS 顺序: [头盔, 胸甲, 护腿, 靴子]
        //   setArmorContents 顺序: [靴子, 护腿, 胸甲, 头盔] — 必须反转
        ItemStack[] armorPieces = new ItemStack[4];
        for (int i = 0; i < ARMOR_SETS[aTier].length; i++) {
            Material armorMat = ARMOR_SETS[aTier][i];
            ItemStack a = new ItemStack(armorMat);
            ItemMeta m = a.getItemMeta();
            if (m != null) {
                m.setDisplayName("§l" + ARMOR_TIER_NAMES[aTier] + "§l护甲");
                m.setLore(Arrays.asList("§7PVP竞技场护甲", PVP_ITEM_MARKER));
                a.setItemMeta(m);
            }
            armorPieces[3 - i] = a; // 反转: armorPieces[0]=靴子, armorPieces[3]=头盔
        }
        player.getInventory().setArmorContents(armorPieces);

        // 盾牌（副手）— 第121批续4：OFF 全员禁盾不发（使用闸硬拦）；ON/FREE 才发
        if (shield && shieldMode != PVPCustomModeManager.ShieldMode.OFF) {
            ItemStack sh = new ItemStack(Material.SHIELD);
            ItemMeta m = sh.getItemMeta();
            if (m != null) {
                m.setDisplayName("§a§lPVP盾牌");
                m.setLore(Arrays.asList("§7格挡近战攻击", PVP_ITEM_MARKER));
                sh.setItemMeta(m);
            }
            player.getInventory().setItemInOffHand(sh);
        } else if (shieldMode == PVPCustomModeManager.ShieldMode.OFF) {
            // OFF：副手清空不发盾，杜绝任何来源的盾
            player.getInventory().setItemInOffHand(null);
        }

        // 远程武器（默认装备）：弓/弩二选一，默认弓，统一发放对应弹药（箭）
        if (rw == 1) {
            ItemStack crossbow = new ItemStack(Material.CROSSBOW);
            ItemMeta cm = crossbow.getItemMeta();
            if (cm != null) {
                cm.setDisplayName("§b§lPVP弩");
                cm.setLore(Arrays.asList("§7远程武器（默认装备）", PVP_ITEM_MARKER));
                crossbow.setItemMeta(cm);
            }
            player.getInventory().addItem(crossbow);
            player.getInventory().addItem(makeArrowStack(64));
        } else {
            ItemStack bow = new ItemStack(Material.BOW);
            ItemMeta bm = bow.getItemMeta();
            if (bm != null) {
                bm.setDisplayName("§b§lPVP弓");
                bm.setLore(Arrays.asList("§7远程武器（默认装备）", PVP_ITEM_MARKER));
                bow.setItemMeta(bm);
            }
            player.getInventory().addItem(bow);
            player.getInventory().addItem(makeArrowStack(64));
        }

        // 补血普通食物：熟牛肉（数量可调）
        if (food > 0) {
            ItemStack beef = new ItemStack(Material.COOKED_BEEF, food);
            ItemMeta m = beef.getItemMeta();
            if (m != null) {
                m.setDisplayName("§c§lPVP熟牛肉");
                m.setLore(Arrays.asList("§7补血普通食物 x" + food, PVP_ITEM_MARKER));
                beef.setItemMeta(m);
            }
            player.getInventory().addItem(beef);
        }

        plugin.getLogger().info("[PVP] 玩家 " + name + " 发放装备: "
                + WEAPON_TIER_NAMES[wTier] + "剑+斧 / " + ARMOR_TIER_NAMES[aTier] + "护甲"
                + (enchant ? "(附魔)" : "(未附魔)") + (shield ? " +盾牌" : "")
                + " 远程:" + (rw == 1 ? "弩" : "弓") + " 熟牛肉x" + food);
    }

    // ★ 2026-12-10 zh_cn.json 官方翻译反向查表：中文物品名 → Material
    // 数据源：插件数据目录 zh_cn.json（官方翻译生成器产物），键格式 item.minecraft.<snake_case材质名>
    // 惰性加载：zh_cn.json 可能晚于本插件生成；mtime 缓存：生成器更新文件后自动重载
    private static final Map<String, Material> ZH_CN_ITEM_MAP = new HashMap<>();
    /** ★ 盔甲直接映射表（不依赖 zh_cn.json，覆盖所有材质×4件套） */
    private static final Map<String, Material> ARMOR_DIRECT_MAP = new HashMap<>();
    static {
        String[][] armorSets = {
            {"皮革", "LEATHER"}, {"金", "GOLD"}, {"锁链", "CHAIN"},
            {"铁", "IRON"}, {"钻石", "DIAMOND"}, {"下界合金", "NETHERITE"},
        };
        String[][] slots = {
            {"头盔", "HELMET"}, {"胸甲", "CHESTPLATE"}, {"护腿", "LEGGINGS"}, {"靴子", "BOOTS"},
        };
        for (String[] mat : armorSets) {
            for (String[] slot : slots) {
                Material m = Material.matchMaterial(mat[1] + "_" + slot[1]);
                if (m != null && m.isItem()) {
                    ARMOR_DIRECT_MAP.put(mat[0] + slot[0], m);
                }
            }
        }
    }
    /** Material → 官方中文措辞（显示名用） */
    private static final Map<Material, String> MATERIAL_ZH_NAME = new HashMap<>();
    private static File zhCnFileRef;
    private static long zhCnMtime = -1L;
    private static boolean zhCnLoadFailed = false;

    /** 确保 zh_cn.json 反向查表就绪（惰性 + mtime 缓存） */
    private void ensureZhCnLookup() {
        if (zhCnLoadFailed) return; // 曾解析失败 → 不再重试（避免每次发装备重复读文件）
        File f = new File(plugin.getDataFolder(), "zh_cn.json");
        if (zhCnFileRef == null) zhCnFileRef = f;
        if (ZH_CN_ITEM_MAP.isEmpty() || f.lastModified() != zhCnMtime) {
            loadZhCnLookup();
        }
    }

    /** 解析 zh_cn.json：item.minecraft.<材质名> 键 → 中文值，反向建 中文名→Material 表 */
    private void loadZhCnLookup() {
        try {
            File f = zhCnFileRef;
            if (f == null || !f.exists()) return; // 文件未生成：不置 failed，下次调用再试
            zhCnMtime = f.lastModified();
            String text = Files.readString(f.toPath(), StandardCharsets.UTF_8);
            com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseString(text).getAsJsonObject();
            int count = 0;
            for (java.util.Map.Entry<String, com.google.gson.JsonElement> e : obj.entrySet()) {
                String key = e.getKey();
                // 只认 item.minecraft.<snake_case> 物品键，其余（UI文案/lore等）跳过
                if (!key.startsWith("item.minecraft.") || !e.getValue().isJsonPrimitive()) continue;
                String zh = e.getValue().getAsString().trim();
                if (zh.isEmpty()) continue;
                // 材质名取第一段：item.minecraft.potion.effect.swiftness → POTION（药水变体都归到基础材质）
                String raw = key.substring("item.minecraft.".length());
                int dot = raw.indexOf('.');
                if (dot > 0) raw = raw.substring(0, dot);
                String matName = raw.toUpperCase(java.util.Locale.ROOT);
                Material m = Material.matchMaterial(matName);
                if (m != null && m.isItem()) {
                    ZH_CN_ITEM_MAP.putIfAbsent(zh, m);
                    MATERIAL_ZH_NAME.putIfAbsent(m, zh);
                    count++;
                }
            }
            plugin.getLogger().info("[PVP] zh_cn.json 反向查表就绪: " + count + " 个中文物品名 → Material");
        } catch (Exception ex) {
            zhCnLoadFailed = true;
            plugin.getLogger().warning("[PVP] zh_cn.json 加载失败（专属武器回退英文名匹配）: " + ex.getMessage());
        }
    }

    /** zh_cn.json 官方措辞与中文俗称的极小归一表（仅措辞差异，不映射 Material） */
    private static String normalizeZhAlias(String n) {
        // ★ 盔甲俗称归一：官方措辞是 皮革外套/皮革靴子/皮革帽子/海龟壳
        // 模板里常用 胸甲/鞋子/头盔/海龟帽 → 统一归一到官方措辞
        if (n.endsWith("胸甲")) n = n.substring(0, n.length() - 2) + "外套";   // 皮革胸甲 → 皮革外套
        if (n.endsWith("鞋子")) n = n.substring(0, n.length() - 2) + "靴子";   // 皮革鞋子 → 皮革靴子
        if (n.endsWith("头盔")) n = n.substring(0, n.length() - 2) + "帽子";   // 皮革头盔 → 皮革帽子
        if (n.equals("海龟帽")) n = "海龟壳";
        return switch (n) {
            case "熟牛肉" -> "牛排";       // item.minecraft.cooked_beef
            case "烟花" -> "烟花火箭";     // item.minecraft.firework_rocket
            case "马", "马匹" -> "马刷怪蛋"; // item.minecraft.horse_spawn_egg（可骑乘马匹，非鞍）
            case "木制长矛" -> "木矛";     // item.minecraft.wooden_spear
            case "铁长矛" -> "铁矛";       // item.minecraft.iron_spear
            case "钻石长矛" -> "钻石矛";   // item.minecraft.diamond_spear
            default -> n;
        };
    }

    /**
     * ★ 2026-12-11 贪婪匹配：从自然语言/一坨文本中提取zh_cn.json物品名
     * 层1 子串精确：物品名连续出现在剩余文本 → 全部剥离继续（允许多个，都是确证）
     * 层2 字符集模糊：物品名的字全在剩余文本 → 候选必须唯一(==1)才剥离；>1打印候选提醒运维；0打印失败日志
     * 直到全部匹配完毕或无法匹配则停止
     */
    private List<Material> greedyMatchZhCn(String text) {
        List<Material> result = new ArrayList<>();
        if (ZH_CN_ITEM_MAP.isEmpty()) return result;
        StringBuilder remaining = new StringBuilder(text);
        int guard = 0;
        while (remaining.length() > 0 && guard++ < 64) {
            // 层1：子串精确命中（最长优先剥离，防短名抢长名）
            List<String> hits = new ArrayList<>();
            for (String zh : ZH_CN_ITEM_MAP.keySet()) {
                if (remaining.indexOf(zh) >= 0) hits.add(zh);
            }
            if (!hits.isEmpty()) {
                hits.sort((a, b) -> Integer.compare(b.length(), a.length()));
                for (String zh : hits) {
                    int pos = remaining.indexOf(zh);
                    if (pos >= 0) {
                        result.add(ZH_CN_ITEM_MAP.get(zh));
                        remaining.delete(pos, pos + zh.length());
                    }
                }
                continue;
            }
            // 层2：字符集模糊（候选必须唯一才发，歧义时提醒运维精准描述）
            List<String> fuzzy = new ArrayList<>();
            for (java.util.Map.Entry<String, Material> e : ZH_CN_ITEM_MAP.entrySet()) {
                String zh = e.getKey();
                if (zh.length() < 2) continue; // 单字太宽泛，跳过
                boolean allIn = true;
                for (int i = 0; i < zh.length(); i++) {
                    if (remaining.indexOf(String.valueOf(zh.charAt(i))) < 0) { allIn = false; break; }
                }
                if (allIn) fuzzy.add(zh);
            }
            if (fuzzy.size() == 1) {
                String zh = fuzzy.get(0);
                result.add(ZH_CN_ITEM_MAP.get(zh));
                // 剥离该物品名的所有字符（乱序命中也能清干净）
                for (int i = 0; i < zh.length(); i++) {
                    int idx = remaining.indexOf(String.valueOf(zh.charAt(i)));
                    if (idx >= 0) remaining.deleteCharAt(idx);
                }
                continue;
            }
            if (fuzzy.size() > 1) {
                plugin.getLogger().warning("[PVP] 专属武器模糊匹配' " + text + "' 有" + fuzzy.size()
                        + "个候选: " + String.join("、", fuzzy) + "，请更精准描述");
                break;
            }
            // 两层都空：剩余文本无法匹配，提醒运维写错或插件匹配失败
            plugin.getLogger().warning("[PVP] 专属武器无法匹配剩余文本: '" + remaining
                    + "'（原文: " + text + "），请检查武器名描述");
            break;
        }
        return result;
    }

    /** ★ 2026-12-10 专属武器发放：根据cfg.specifiedWeapons里的武器名直接发放对应物品 */
    private void giveSpecifiedWeapons(Player player, java.util.List<String> weapons) {
        // ★ 先发专属武器
        for (String w : weapons) {
            List<Material> mats = resolveWeaponMaterials(w);
            if (mats.isEmpty()) {
                plugin.getLogger().warning("[PVP] 专属武器无法识别: " + w + " 玩家=" + player.getName());
                continue;
            }
            for (Material mat : mats) {
                player.getInventory().addItem(makeSpecifiedItem(mat, w));
            }
        }
    }

    /** ★ 2026-12-11 发放自定义盔甲：customArmor=true时按头盔/胸甲/裤子/鞋子发放 */
    private void giveCustomArmor(Player player, PVPCustomModeManager.CustomConfig cfg) {
        if (!cfg.customArmor) return;
        ensureZhCnLookup();
        // 初始盔甲套装
        String[] parts = {cfg.armorHelmet, cfg.armorChestplate, cfg.armorLeggings, cfg.armorBoots};
        for (int i = 0; i < 4; i++) {
            if (parts[i] == null || parts[i].isEmpty()) continue;
            Material mat = resolveSingleMaterial(parts[i]);
            if (mat != null && mat.isItem()) {
                org.bukkit.inventory.ItemStack item = makeSpecifiedItem(mat, parts[i]);
                // 穿戴到对应槽位
                switch (i) {
                    case 0: player.getInventory().setHelmet(item); break;
                    case 1: player.getInventory().setChestplate(item); break;
                    case 2: player.getInventory().setLeggings(item); break;
                    case 3: player.getInventory().setBoots(item); break;
                }
            } else {
                plugin.getLogger().warning("[PVP] 盔甲部件无法识别: " + parts[i] + " 玩家=" + player.getName());
            }
        }
    }

    /** ★ 2026-12-11 装备升级：升级进度（被击杀归零后从第0阶段重来）达标后按规则升级 */
    private void tryArmorUpgrade(Player player, PVPCustomModeManager.CustomConfig cfg) {
        if (!cfg.armorUpgradeEnabled || cfg.armorUpgradeKills <= 0) return;
        String name = player.getName();
        // ★ 2026-12-12 用升级进度计阶段（独立于总击杀数——总击杀数不清零）
        int progress = upgradeProgress.getOrDefault(name, 0);
        if (progress < cfg.armorUpgradeKills) return;
        // 确定当前阶段：progress/killsThreshold → 阶段号（第0阶段=未升级，5杀→第1阶段）
        int stage = 1;
        for (int s : cfg.armorUpgradeRules.keySet()) {
            if (s <= progress / cfg.armorUpgradeKills) stage = s;
        }
        // ★ 2026-12-13 只在跨入新阶段时触发——同阶段内反复击杀不发装备不发消息
        int prevStage = lastUpgradeStage.getOrDefault(name, 0);
        if (stage == prevStage) return;  // 同阶段，不重复触发
        lastUpgradeStage.put(name, stage);
        String rule = cfg.armorUpgradeRules.get(stage);
        if (rule == null || rule.isEmpty()) {
            // ★ 规则为空 → 按兜底顺序：皮革→黄金→锁链→铁→钻石→合金
            String[] fallback = {"皮革套装", "黄金套装", "锁链套装", "铁质套装", "钻石套装", "合金套装"};
            stage = Math.min(stage - 1, fallback.length - 1);
            if (stage < 0) stage = 0;
            rule = fallback[stage];
        }
        // ★ 2026-12-12 重写：规则按 "+" 拆段——"铁质套装+保护1附魔+铁矛1杆"
        //   段1=盔甲段、段2=附魔段(保护N附魔)、段3=武器段(材质N杆)
        ensureZhCnLookup();
        int enchantLevel = 0;      // 0=不附魔
        String weaponPart = null;  // 武器段（如 "铁矛1杆"）
        String armorPart = rule;
        String[] segs = rule.split("\\+");
        java.util.List<String> armorSegs = new java.util.ArrayList<>();
        for (String seg : segs) {
            String s = seg.trim();
            if (s.isEmpty()) continue;
            if (s.contains("附魔")) {
                // 附魔段："保护1附魔" → 保护 I（"保护2附魔" → Protection II）
                java.util.regex.Matcher em = java.util.regex.Pattern.compile("保护(\\d+)").matcher(s);
                if (em.find()) enchantLevel = Integer.parseInt(em.group(1));
            } else if (s.endsWith("杆") || s.contains("矛")) {
                // 武器段："铁矛1杆" / "钻石矛1杆"
                weaponPart = s;
            } else {
                armorSegs.add(s);
            }
        }
        armorPart = armorSegs.isEmpty() ? rule : String.join("+", armorSegs);
        // 展开套装并穿戴
        String[] armor = PVPCustomModeManager.expandArmorSet(armorPart);
        org.bukkit.inventory.ItemStack[] items = new org.bukkit.inventory.ItemStack[4];
        if (armor != null) {
            for (int i = 0; i < 4; i++) {
                Material mat = resolveSingleMaterial(armor[i]);
                items[i] = mat != null ? makeSpecifiedItem(mat, armor[i]) : null;
            }
        } else {
            // 规则里不是"xx套装"格式，尝试贪婪匹配
            List<Material> mats = greedyMatchZhCn(armorPart);
            if (mats.size() >= 4) {
                for (int i = 0; i < 4; i++) {
                    items[i] = makeSpecifiedItem(mats.get(i), armorPart);
                }
            } else {
                plugin.getLogger().warning("[PVP] 装备升级规则无法解析: " + rule + " 玩家=" + name);
                return;
            }
        }
        // 穿戴到对应槽位
        player.getInventory().setHelmet(items[0]);
        player.getInventory().setChestplate(items[1]);
        player.getInventory().setLeggings(items[2]);
        player.getInventory().setBoots(items[3]);
        // ★ 附魔段：保护N附魔 → 4件盔甲全部附保护N（强制附魔，覆盖已有）
        if (enchantLevel > 0) {
            org.bukkit.enchantments.Enchantment protection = null;
            // Paper 26.2 多级回退获取保护附魔
            try { protection = org.bukkit.enchantments.Enchantment.getByKey(org.bukkit.NamespacedKey.minecraft("protection")); } catch (Exception ignored) {}
            if (protection == null) {
                try { protection = org.bukkit.enchantments.Enchantment.getByName("protection"); } catch (Exception ignored) {}
            }
            if (protection != null) {
                for (int i = 0; i < 4; i++) {
                    if (items[i] != null) {
                        items[i].addUnsafeEnchantment(protection, enchantLevel);
                    }
                }
                // 重新设置确保附魔生效（Paper 可能内部 copy 引用）
                player.getInventory().setHelmet(items[0]);
                player.getInventory().setChestplate(items[1]);
                player.getInventory().setLeggings(items[2]);
                player.getInventory().setBoots(items[3]);
                player.updateInventory();
            } else {
                plugin.getLogger().warning("[PVP] 附魔获取失败: protection enchantment not found, 玩家=" + name + " 附魔等级=" + enchantLevel);
            }
        }
        // ★ 武器段："铁矛1杆" → 材质名+数量（贪婪匹配解析材质）
        if (weaponPart != null) {
            java.util.regex.Matcher wm = java.util.regex.Pattern.compile("^(.+?)(\\d+)杆$").matcher(weaponPart);
            String wName = weaponPart;
            int wCount = 1;
            if (wm.find()) {
                wName = wm.group(1);
                wCount = Integer.parseInt(wm.group(2));
            }
            List<Material> wMats = resolveWeaponMaterials(wName);
            if (!wMats.isEmpty()) {
                for (int i = 0; i < wCount && i < 16; i++) {
                    player.getInventory().addItem(makeSpecifiedItem(wMats.get(0), wName));
                }
            } else {
                plugin.getLogger().warning("[PVP] 装备升级武器段无法解析: " + weaponPart + " 玩家=" + name);
            }
        }
        // ★ 玩家提示（升级成功必须让玩家知道）
        player.sendMessage("§a§l[PVP] §f升级进度 §e" + progress + " §f！装备升级到 §e第" + stage + "阶段§7: " + rule);
        player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.6f, 1.4f);
        plugin.getLogger().info("[PVP] 玩家 " + name + " 装备升级到第" + stage + "阶段: " + rule
                + (enchantLevel > 0 ? " 附魔=保护" + enchantLevel : "")
                + (weaponPart != null ? " 武器=" + weaponPart : ""));
    }

    /** 解析单个物品名 → Material（官方精确→俗称归一→盔甲直映→英文直传，不贪婪匹配） */
    private Material resolveSingleMaterial(String name) {
        String n = name.trim();
        ensureZhCnLookup();
        Material m = ZH_CN_ITEM_MAP.get(n);
        if (m != null) return m;
        m = ZH_CN_ITEM_MAP.get(normalizeZhAlias(n));
        if (m != null) return m;
        // ★ 盔甲直接映射（不依赖 zh_cn.json）
        m = ARMOR_DIRECT_MAP.get(n);
        if (m != null) return m;
        return Material.matchMaterial(n);
    }

    /** 解析武器名 → Material列表：①官方精确 ②俗称归一精确 ③贪婪匹配 ④英文直传 */
    private List<Material> resolveWeaponMaterials(String name) {
        String n = name.trim();
        ensureZhCnLookup();
        List<Material> out = new ArrayList<>();
        Material m = ZH_CN_ITEM_MAP.get(n);
        if (m != null) { out.add(m); return out; }
        m = ZH_CN_ITEM_MAP.get(normalizeZhAlias(n));
        if (m != null) { out.add(m); return out; }
        out.addAll(greedyMatchZhCn(n));
        if (!out.isEmpty()) return out;
        m = Material.matchMaterial(n);
        if (m != null) out.add(m);
        return out;
    }

    /** ★ 2026-12-10 生成专属武器ItemStack（显示名用官方中文措辞） */
    private ItemStack makeSpecifiedItem(Material mat, String rawName) {
        ItemStack item = new ItemStack(mat);
        ItemMeta m = item.getItemMeta();
        if (m != null) {
            String disp = MATERIAL_ZH_NAME.getOrDefault(mat, rawName);
            m.setDisplayName("§e§l" + disp);
            m.setLore(Arrays.asList("§7专属武器", PVP_ITEM_MARKER));
            item.setItemMeta(m);
        }
        // ★ 2026-12-12 药水效果：POTION/SPLASH_POTION/LINGERING_POTION 需通过 PotionMeta 写入效果，
        //   否则玩家拿到的是无效果空瓶（实测"速度药水无效"根因）。
        if (mat == Material.POTION || mat == Material.SPLASH_POTION || mat == Material.LINGERING_POTION) {
            PotionEffectType pet = resolvePotionEffect(rawName);
            if (pet != null && m instanceof PotionMeta) {
                PotionMeta pm = (PotionMeta) m;
                // 迅捷/治疗等即时药水：持续 3 分钟（3600 tick）， amplifier 0
                PotionEffect eff = new PotionEffect(pet, 3600, 0, false, false);
                pm.addCustomEffect(eff, true);
                item.setItemMeta(pm);
                plugin.getLogger().info("[PVP] 药水效果已写入: " + rawName + " → " + pet.getName()
                        + " 物品=" + item.getType().name());
            } else if (pet == null) {
                plugin.getLogger().warning("[PVP] 药水名无法识别效果: " + rawName
                        + "（物品已生成但无效果，请检查模板中的药水名）");
            }
        }
        return item;
    }

    /** ★ 2026-12-12 中文药水名 → PotionEffectType（去掉"药水"后缀查表 + 常见别名） */
    private static PotionEffectType resolvePotionEffect(String rawName) {
        if (rawName == null) return null;
        String n = rawName.trim();
        // 去掉"药水"/"喷溅药水"/"滞留药水"后缀，取纯效果名
        String effectName = n;
        if (n.endsWith("喷溅药水")) effectName = n.substring(0, n.length() - 4);
        else if (n.endsWith("滞留药水")) effectName = n.substring(0, n.length() - 4);
        else if (n.endsWith("药水")) effectName = n.substring(0, n.length() - 2);
        // 常见别名归一化
        if (effectName.equals("速度")) effectName = "迅捷";
        if (effectName.equals("生命恢复药水") || effectName.equals("再生药水")) effectName = "生命恢复";
        if (effectName.equals("治疗药水")) effectName = "瞬间治疗";
        if (effectName.equals("抗火药水") || effectName.equals("防火药水")) effectName = "抗火";
        if (effectName.equals("水下呼吸药水")) effectName = "水下呼吸";
        if (effectName.equals("隐身药水")) effectName = "隐身";
        if (effectName.equals("夜视药水")) effectName = "夜视";
        if (effectName.equals("力量药水")) effectName = "力量";
        if (effectName.equals("跳跃提升药水") || effectName.equals("弹跳药水")) effectName = "跳跃提升";
        if (effectName.equals("抗性药水") || effectName.equals("伤害吸收药水")) effectName = "抗性提升";
        // 查表
        switch (effectName) {
            case "迅捷": return PotionEffectType.SPEED;
            case "急迫": return PotionEffectType.HASTE;
            case "力量": return PotionEffectType.STRENGTH;
            case "瞬间治疗": return PotionEffectType.INSTANT_HEALTH;
            case "跳跃提升": return PotionEffectType.JUMP_BOOST;
            case "生命恢复": return PotionEffectType.REGENERATION;
            case "抗性提升": return PotionEffectType.RESISTANCE;
            case "抗火": return PotionEffectType.FIRE_RESISTANCE;
            case "水下呼吸": return PotionEffectType.WATER_BREATHING;
            case "隐身": return PotionEffectType.INVISIBILITY;
            case "夜视": return PotionEffectType.NIGHT_VISION;
            case "发光": return PotionEffectType.GLOWING;
            case "生命提升": return PotionEffectType.HEALTH_BOOST;
            case "伤害吸收": return PotionEffectType.ABSORPTION;
            case "饱和": return PotionEffectType.SATURATION;
            case "幸运": return PotionEffectType.LUCK;
            case "村庄英雄": return PotionEffectType.HERO_OF_THE_VILLAGE;
            case "缓降": return PotionEffectType.SLOW_FALLING;
            case "潮涌能量": return PotionEffectType.CONDUIT_POWER;
            case "海豚的恩惠": return PotionEffectType.DOLPHINS_GRACE;
            case "缓慢": return PotionEffectType.SLOWNESS;
            case "挖掘疲劳": return PotionEffectType.MINING_FATIGUE;
            case "瞬间伤害": return PotionEffectType.INSTANT_DAMAGE;
            case "反胃": return PotionEffectType.NAUSEA;
            case "失明": return PotionEffectType.BLINDNESS;
            case "饥饿": return PotionEffectType.HUNGER;
            case "虚弱": return PotionEffectType.WEAKNESS;
            case "中毒": return PotionEffectType.POISON;
            case "凋零": return PotionEffectType.WITHER;
            case "飘浮": return PotionEffectType.LEVITATION;
            case "霉运": return PotionEffectType.UNLUCK;
            case "黑暗": return PotionEffectType.DARKNESS;
            default: return null;
        }
    }

    /**
     * 移除可调整类的PVP物品（食物/弓/弩/箭/盾牌），保留武器+护甲不动
     */
    private void removePVPAdjustables(Player player) {
        // 副手盾牌
        ItemStack off = player.getInventory().getItemInOffHand();
        if (off != null && off.getType() == Material.SHIELD) {
            player.getInventory().setItemInOffHand(null);
        }
        // 背包中带PVP标记的食物/弓/弩/箭
        for (int i = 0; i < player.getInventory().getSize(); i++) {
            ItemStack item = player.getInventory().getItem(i);
            if (item == null || !item.hasItemMeta()) continue;
            ItemMeta m = item.getItemMeta();
            if (m == null || !m.hasLore()) continue;
            List<String> lore = m.getLore();
            if (lore == null || !lore.contains(PVP_ITEM_MARKER)) continue;
            Material t = item.getType();
            if (t == Material.COOKED_BEEF || t == Material.BOW || t == Material.CROSSBOW || t == Material.ARROW) {
                player.getInventory().setItem(i, null);
            }
        }
    }

    /**
     * 为已确认装备的玩家重新应用食物/盾牌/远程武器调整
     * （武器材质/护甲材质/附魔已锁定，不做变动）
     */
    private void reEquipAdjustments(Player player) {
        String name = player.getName();
        if (!equipmentConfirmed.contains(name)) return;

        removePVPAdjustables(player);

        // 第121批续4：盾模式取房主键（customModeOwner），OFF 不发盾（清空副手），ON/FREE 才发
        // ★ 第121批续12：公开房交 resolveShieldMode 兜底 FREE
        PVPCustomModeManager.ShieldMode adjMode = resolveShieldMode(name);
        boolean shield = selShield.getOrDefault(name, adjMode != PVPCustomModeManager.ShieldMode.OFF);
        int food = selFood.getOrDefault(name, FOOD_DEFAULT);
        int rw = selRangedWeapon.getOrDefault(name, 0);

        // 盾牌（副手）
        if (shield && adjMode != PVPCustomModeManager.ShieldMode.OFF) {
            ItemStack sh = new ItemStack(Material.SHIELD);
            ItemMeta sm = sh.getItemMeta();
            if (sm != null) {
                sm.setDisplayName("§a§lPVP盾牌");
                sm.setLore(Arrays.asList("§7格挡近战攻击", PVP_ITEM_MARKER));
                sh.setItemMeta(sm);
            }
            player.getInventory().setItemInOffHand(sh);
        } else if (adjMode == PVPCustomModeManager.ShieldMode.OFF) {
            player.getInventory().setItemInOffHand(null);
        }

        // 远程武器 + 箭矢
        if (rw == 1) {
            ItemStack crossbow = new ItemStack(Material.CROSSBOW);
            ItemMeta cm = crossbow.getItemMeta();
            if (cm != null) {
                cm.setDisplayName("§b§lPVP弩");
                cm.setLore(Arrays.asList("§7远程武器（默认装备）", PVP_ITEM_MARKER));
                crossbow.setItemMeta(cm);
            }
            player.getInventory().addItem(crossbow);
        } else {
            ItemStack bow = new ItemStack(Material.BOW);
            ItemMeta bm = bow.getItemMeta();
            if (bm != null) {
                bm.setDisplayName("§b§lPVP弓");
                bm.setLore(Arrays.asList("§7远程武器（默认装备）", PVP_ITEM_MARKER));
                bow.setItemMeta(bm);
            }
            player.getInventory().addItem(bow);
        }
        player.getInventory().addItem(makeArrowStack(64));

        // 食物
        if (food > 0) {
            ItemStack beef = new ItemStack(Material.COOKED_BEEF, food);
            ItemMeta bm = beef.getItemMeta();
            if (bm != null) {
                bm.setDisplayName("§c§lPVP熟牛肉");
                bm.setLore(Arrays.asList("§7补血普通食物 x" + food, PVP_ITEM_MARKER));
                beef.setItemMeta(bm);
            }
            player.getInventory().addItem(beef);
        }

        player.sendMessage("§a§l[PVP] §7装备调整已应用");
        player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.6f, 1.2f);
    }

    /**
     * 第121批续8：OFF 模式盾牌三振——记一次违规，1/2 次警告，第 3 次遣返到玩家自己的
     * 出生点并清零该玩家计数。
     * 清零条件（或逻辑，满足任一即清零该玩家）：① 玩家被遣返（本方法内自动清零）
     * ② 世界解散（deletePVPWorld 时全量清空）。
     * 仅 OFF 模式 + PVP 世界调用；其他场景不记违规。
     */
    private void registerShieldViolation(Player p) {
        String name = p.getName();
        int n = shieldViolations.merge(name, 1, Integer::sum);
        if (n <= 2) {
            // 前两次警告：不透露违规次数（避免「写 1/n = 告诉玩家这次不罚你」），
            // 用模糊的「再犯将被处罚」表述，让玩家知道有后果但不知具体计数。
            p.sendMessage("§e§l[PVP] §f本局禁用盾牌，继续使用将被强制遣返");
            p.playSound(p.getLocation(), Sound.ENTITY_ENDER_DRAGON_GROWL, 0.4f, 1.2f);
            return;
        }
        // 第三次：遣返到玩家自己的出生点 + 清零（同样不透露「3 次」）
        p.sendMessage("§c§l[PVP] §f盾牌使用违规，已被强制遣返到你的出生点");
        Location dest = getBedOrSpawnLocation(p);
        if (dest == null || dest.getWorld() == null) {
            World main = Bukkit.getWorlds().get(0);
            dest = main.getSpawnLocation();
        }
        p.teleport(dest);
        shieldViolations.remove(name);
        p.playSound(p.getLocation(), Sound.ENTITY_ENDER_DRAGON_DEATH, 0.3f, 1.0f);
        plugin.getLogger().info("[PVP] 玩家 " + name + " 盾牌违规 3 次，已遣返到出生点并清零计数");
    }

    /**
     * 第121批续7：OFF 模式全员禁盾——持续扫描没收盾牌（每秒 20 tick，由 loadConfig 定时任务驱动）。
     * UseCooldown 组件实测无效（OFF 时拦了右键，原版永不触发冷却），改为直接没收：
     *   扫背包+主手+副手+盔甲，发现盾牌立刻 setItem(null) 没收，玩家拿到的盾下一秒就被清。
     * 仅自定义模式房间 + 盾模式=OFF 时生效；FREE/ON/非自定义房间直接返回，交还原版，不误伤。
     * 范围：仅 PVP 世界在线玩家（isPVPWorld 判定），离开 PVP 世界后背包还原自动失效。
     */
    private void enforceShieldConfiscationScan() {
        // ★ 第121批续8：仅自定义模式房间生效——customModeOwner==null（公开/私人房未指定模式）
        //   时直接返回，不碰任何盾牌。避免误伤私人房间（用户实测：私人房未指定模式也被
        //   提示「房主禁用盾牌」）。
        if (customModeOwner == null) return;
        PVPCustomModeManager.CustomConfig ownerCfg = customCfg.get(customModeOwner);
        PVPCustomModeManager.ShieldMode mode =
                (ownerCfg != null) ? ownerCfg.shieldMode : PVPCustomModeManager.ShieldMode.OFF;
        if (mode != PVPCustomModeManager.ShieldMode.OFF) return; // FREE/ON 交还原版

        World pvpW = Bukkit.getWorld(pvpWorldName);
        if (pvpW == null || pvpW.getPlayers().isEmpty()) return;
        for (Player p : pvpW.getPlayers()) {
            if (!p.isOnline() || !isPVPWorld(p.getWorld())) continue;
            int cleared = 0;
            // 背包（0-35）
            for (int i = 0; i < p.getInventory().getSize(); i++) {
                ItemStack it = p.getInventory().getItem(i);
                if (it != null && it.getType() == Material.SHIELD) {
                    p.getInventory().setItem(i, null);
                    cleared++;
                }
            }
            // 副手
            ItemStack off = p.getInventory().getItemInOffHand();
            if (off != null && off.getType() == Material.SHIELD) {
                p.getInventory().setItemInOffHand(null);
                cleared++;
            }
            // 盔甲栏（盾牌不会出现在盔甲，但防御性扫）
            ItemStack[] arm = p.getInventory().getArmorContents();
            if (arm != null) {
                for (int i = 0; i < arm.length; i++) {
                    if (arm[i] != null && arm[i].getType() == Material.SHIELD) {
                        arm[i] = null;
                        p.getInventory().setArmorContents(arm);
                        cleared++;
                    }
                }
            }
            if (cleared > 0) {
                // 没收提示保留数量（事实陈述）；处罚提示不透露次数（最小化信息披露，第121批续9）
                p.sendMessage("§c§l[PVP] §f本局禁用盾牌，已没收 " + cleared + " 个盾牌");
                p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
                registerShieldViolation(p);
            }
        }
    }

    // ==================== 命令入口 ====================

    /**
     * 玩家进入PVP竞技场（/pvp join）
     *
     * ★ 2026-07-08 生命周期（按用户要求）：
     *   - 世界存在且仍有其他玩家在场 → 直接加入当前对局（不删除、不重建、不干预出生点）；
     *   - 世界不存在 或 已无人 → 删除旧世界（内存中或磁盘残留）后重新生成全新主世界；
     *   - 传送至 MC 自然出生点；只做一次"脚下方块是否水"的检查：
     *       非水 → 直接放行（不管出生点在天上还是地下）；
     *       是水 → 仅上移【该玩家】至地表空气处（不删除世界、不改世界出生点），并打日志打印 seed 便于排查。
     */
    public void joinArena(Player player) {
        joinArena(player, null);
    }

    /**
     * ★ PVP自定义模式（pvp.md 第一关）：带配置加入。
     * cfg 为 null 时等同默认搭配（即原 /pvp join 行为）。
     */
    public void joinArena(Player player, PVPCustomModeManager.CustomConfig cfg) {
        // ★ 2026-12-08：公共房间发起时懒重载 tool.json
        loadToolConfig();
        // ★ 懒重载：建房/建队时检查 pvp 配置文件是否被修改
        plugin.getCustomModeManager().checkAndReloadConfigs();
        // ★ 12-04（用户定调）：已在竞技场内的玩家不需要再 join——保留期内房主就在
        //   私人房世界里，再跑 join 命令逻辑不成立（世界没空，不存在「开新房」）。
        if (isPVPWorld(player.getWorld())) {
            player.sendMessage("§e你已在PVP竞技场内，无需加入（离场用 /pvp leave）");
            return;
        }
        if (cfg != null) {
            // ★ 12-04 局边界修正（用户口径：所有房间玩家离场即解散，私人房空闲5分钟才送客）：
            //   全局自定义旗标（noBuildGlobal/bareHandsGlobal/customModeOwner）只在世界删除时
            //   重置，私人房保留期不删图 → 上一局 block=false 泄漏到下一局 block=true
            //   （生产实锤 16:21→16:24）。joinArena=开新局入口，在此处先把旧局全局旗标清零，
            //   再按新 cfg 重新设置——局边界才是重置点，而非玩家离场（离场时私人房可能还在保留）。
            noBuildGlobal = false;
            bareHandsGlobal = false;
            customModeOwner = null;
            customCfg.put(player.getName(), cfg);
            plugin.getLogger().info("[PVP] 自定义模式加入: " + player.getName()
                    + " 配置=" + cfg.describeForLog());
            // ★ 第121批续：房主认定前移——带自定义配置加入的人即本局开局房主（拥有选装权限）。
            //   原先在 finalizeJoin 里认定，若非房主先开了 GUI 会因 customModeOwner==null
            //   导致 isFirst=false、lockedEnchant 未初始化 → NPE。前移后房主一定先于其他玩家定 lock。
            if (customModeOwner == null) {
                customModeOwner = player.getName();
                plugin.getLogger().info("[PVP] 自定义模式开局房主: " + player.getName());
            }
            // ★ 第121批续16：房间类型=私人 → 路由到 joinPrivateArena（独立世界 + 5分钟清场 + /tpahere 邀请）
            //   cfg 已在上方写入 customCfg 与 customModeOwner 认定，自定义模式在私人房也生效。
            //   12-04 口径修正：保留期内房主就在世界里，join 入口已被「已在场内」检查挡住，
            //   无需再「先解散旧房」（房主退场后世界空会立即解散，旧房不会残留）。
            if (cfg.roomType == PVPCustomModeManager.RoomType.PRIVATE) {
                joinPrivateArena(player);
                return;
            }
        } else {
            // ★ 2026-12-09 修复：无参 join 强制清旧配置 + 新建默认（防止继承上一局观赏模式等残留）
            customCfg.remove(player.getName()); // 清掉该玩家旧配置
            // ★ 第121批续16-遗留修复：join 无参默认 = 强制装备+附魔+自由盾。
            //   原逻辑无参 join 时 cfg==null → customModeOwner 永不认定 → lock 永不固化
            //   → 所有玩家 weaponLocked=false 全员自由选装（截图 bug：强制装备强了个寂寞）。
            //   修复：无参 join 也写入默认 CustomConfig（forceEquip=true/enchant 默认开/盾 FREE）
            //   并认定房主，让第一个人开 GUI 时即固化 lock，后续玩家只能调配盾/弓弩。
            PVPCustomModeManager.CustomConfig def = new PVPCustomModeManager.CustomConfig();
            def.forceEquip = true;
            def.shieldMode = PVPCustomModeManager.ShieldMode.FREE;
            customCfg.put(player.getName(), def);
            customModeOwner = player.getName();
            plugin.getLogger().info("[PVP] 默认模式开局房主(无参join): " + player.getName()
                    + " 配置=" + def.describeForLog());
        }
        World pvpWorld = Bukkit.getWorld(pvpWorldName);

        // ★ 多人保护：世界中仍有其他玩家在战斗 → 复用同一局，直接加入（不删除、不重建、不干预出生点）
        if (pvpWorld != null && !pvpWorld.getPlayers().isEmpty()) {
            plugin.getLogger().info("[PVP] PVP世界已有其他玩家在场，玩家 " + player.getName() + " 直接加入当前对局（不删除/不重建）");
            finalizeJoin(player, pvpWorld);
            return;
        }

        // ★ 玩家全离开后世界已删除（见 scheduleWorldDeletionIfEmpty），此处重新生成全新随机地形：
        //   createPVPWorld() 在主线程同步执行（Bukkit.createWorld 触发 WorldInitEvent 必须主线程，异步会抛 IllegalStateException 崩溃）。
        //   为消除原 13s 卡服：① 移除"水→删除重建换种子"循环（forceSafeSpawn 兜底平台，createWorld 只跑一次）；
        //   ② 周边区块由 preGenerateSpawnChunksAsync 异步预生成。主线程仅承担单次 createWorld(NORMAL) 的真实地形生成。
        //   若出生点脚下是水，finalizeJoin 仅上移该玩家至地表（不删除世界），彻底绕开"水→重建"卡服链路。
        if (pvpWorld != null) {
            plugin.getLogger().info("[PVP] PVP世界当前无人，主线程卸载旧世界并重新生成全新主世界");
            deletePVPWorld(pvpWorld);
        } else {
            File folder = resolveWorldFolder(pvpWorldName);
            if (folder != null && folder.exists()) {
                plugin.getLogger().info("[PVP] 检测到磁盘残留PVP世界目录（无人在场），移入回收站后重新生成: "
                        + folder.getAbsolutePath());
                moveWorldToTrash(folder);
            }
        }

        player.sendMessage("§a§l正在生成PVP竞技场世界，请稍候...");
        // ★ 主线程异步任务（下一tick执行）：createWorld(NORMAL) 真实地形生成需 ~12s，
        //   放入独立 runTask 让 /pvp join 命令所在 tick 立即返回（"正在生成"提示先送达），
        //   不再冻结命令执行线程。注意 createWorld 仍必须在主线程（触发 WorldInitEvent），
        //   故用 runTask 而非 runTaskAsynchronously；自然地形生成的 Watchdog 提示为 Paper 已知良性提示。
        final Player fp = player;
        final Long fSeed = (cfg != null) ? cfg.seed : null;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!fp.isOnline()) return;
            World w = createPVPWorld(fSeed);
            if (w == null) {
                fp.sendMessage("§c§l[PVP] 竞技场世界加载失败，请联系管理员");
                return;
            }
            finalizeJoin(fp, w);
        });
    }

    /**
     * 传送玩家至PVP世界并安排打开装备GUI（必须在主线程调用）
     *
     * 从 joinArena 抽出，便于「复用现有世界」与「异步创建后回主线程」两种路径共用同一套传送+GUI逻辑。
     */
    private void finalizeJoin(Player player, World pvpWorld) {
        if (pvpWorld == null) {
            player.sendMessage("§c§l[PVP] 竞技场世界加载失败，请联系管理员");
            return;
        }
        if (!player.isOnline()) return;
        if (inPVPArena.contains(player.getName())) {
            player.sendMessage("§e你已在PVP竞技场中，请选择装备或输入 /pvp leave 离开");
            return;
        }

        // ★ 自定义模式生效（pvp.md 第一关）
        PVPCustomModeManager.CustomConfig cfg = customCfg.get(player.getName());
        // ★ 2026-12-12 模板房间继承：新加入玩家若无指定武器/自定义盔甲，且世界中已有玩家带此类配置，
        //   则继承该配置（QuickStart /pvp join 后续加入的玩家自动拿模板装备，不开 GUI）
        if (cfg != null && cfg.specifiedWeapons.isEmpty() && !cfg.customArmor) {
            for (Player existing : pvpWorld.getPlayers()) {
                if (existing.equals(player)) continue;
                PVPCustomModeManager.CustomConfig existingCfg = customCfg.get(existing.getName());
                if (existingCfg != null
                        && (!existingCfg.specifiedWeapons.isEmpty() || existingCfg.customArmor)) {
                    cfg = existingCfg;
                    customCfg.put(player.getName(), cfg);
                    plugin.getLogger().info("[PVP] 玩家 " + player.getName() + " 继承模板配置来自 " + existing.getName()
                            + ": " + cfg.describeForLog());
                    break;
                }
            }
        }
        if (cfg != null) {
            // ★ 第120批：本局开局房主 = 第一个带自定义配置进世界的人（/pvp join custom 点开始游戏者）
            if (customModeOwner == null) {
                customModeOwner = player.getName();
                plugin.getLogger().info("[PVP] 自定义模式开局房主: " + player.getName());
            }
            // 徒手模式：不发任何装备（和强制装备是一对，必须全开，管理器已保证两者同开）
            // ★ 第120批：本局全局生效——发起人开了徒手，后续进的人也不发装备、不弹选装GUI
            if (cfg.bareHands) {
                bareHandsPlayers.add(player.getName());
                bareHandsGlobal = true;
            }
            // 道具开启：关闭时击杀不发火焰弹/箭矢/搭桥蛋/换装
            // 击杀换装阈值：覆盖默认 5 杀轮回
            if (cfg.killsToSwap != PVPCustomModeManager.DEF_KILLS_TO_SWAP) {
                customKillsToSwap.put(player.getName(), cfg.killsToSwap);
            }
            // 破坏放置方块：禁止时全局拦所有玩家（含房主），不是只拦发起人
            if (!cfg.blockBreakPlace) {
                noBuildGlobal = true;
                noBuildPlayers.add(player.getName());
                plugin.getLogger().info("[PVP] 自定义模式: 破坏放置方块=禁止，本局全局拦截所有玩家");
            }
            player.sendMessage("§6§l[PVP] 自定义模式已生效: " + cfg.describe());
        }

        // 传送至世界自然出生点（插件不干预出生点，由 MC 自行决定）
        Location spawn = pvpWorld.getSpawnLocation();

        // ★ 只做一次检查：脚下方块是水 → 需要上移到地表；不是水 → 直接放行（不管天上地下）
        Block feet = pvpWorld.getBlockAt(spawn.getBlockX(), spawn.getBlockY() - 1, spawn.getBlockZ());
        if (isFluid(feet.getType())) {
            // 失败种子日志：出生点脚下是水，记录 MC 种子便于排查
            plugin.getLogger().warning("[PVP] ⚠ 失败种子 seed=" + pvpWorld.getSeed()
                    + " 自然出生点脚下为水 loc=(" + spawn.getBlockX() + "," + spawn.getBlockY() + "," + spawn.getBlockZ()
                    + ")，仅上移该玩家至地表（不删除世界、不改世界出生点）");
            int topY = getTopSolidY(pvpWorld, spawn.getBlockX(), spawn.getBlockZ());
            spawn = new Location(pvpWorld, spawn.getBlockX(), topY + 1, spawn.getBlockZ());
        } else {
            plugin.getLogger().info("[PVP] 出生点脚下非水（" + feet.getType().name() + "），直接放行（不干预出生点）");
        }

        player.teleport(spawn);

        // ★ 装备 GUI 由 PlayerChangedWorldEvent 在玩家【抵达 pvp_arena 世界后】打开，
        //   避免传送完成前于主世界打开 GUI 被跨世界事件强制关闭而误遣返。
        //   兜底：若玩家本就已在 PVP 世界内（如重连边界场景，不触发跨世界事件），延迟任务在其所在世界内打开。
        //   ★ 第105批：改用 isPVPWorld 统一口径，私人房 pvp_private_* 同样兜底（旧逻辑硬编码
        //     pvpWorldName 导致私人房房主传送后永远打不开选装 GUI、不清背包）。
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!inPVPArena.contains(player.getName())
                    && player.isOnline()
                    && isPVPWorld(player.getWorld())) {
                onPlayerEnterPVPWorld(player);
            }
        }, 5L);

        player.sendMessage("§a§l正在前往PVP竞技场...");
    }

    /**
     * 玩家离开PVP竞技场（/pvp leave）
     */
    public void leaveArena(Player player) {
        // ★ 懒重载：玩家离场时检查 pvp 配置文件是否被修改
        plugin.getCustomModeManager().checkAndReloadConfigs();

        // ★ 第123批：/pvp leave 管辖扩展到「所有 PVP 世界」（公共竞技场 + 私人房 +
        //   私人陪练 password 房）。旧口径只看 inPVPArena，password 房落地后
        //   /pvp leave 报「你不在PVP竞技场中」、且 5 分钟清场也不管 password 房。
        //   现判定：名字在 inPVPArena，或当前世界是 pvp_* 世界（含 pvp_private_*）。
        boolean inName = inPVPArena.contains(player.getName());
        boolean inWorld = isPVPWorld(player.getWorld());
        if (!inName && !inWorld) {
            player.sendMessage("§e你不在PVP竞技场中");
            return;
        }
        // 传回主世界（触发 PlayerChangedWorldEvent → forceLeaveArena），优先床
        player.teleport(getBedOrSpawnLocation(player));
        player.sendMessage("§a§l正在离开PVP竞技场...");
    }

    // ==================== PVP 观赛（/pvp see 观察者模式）====================


    /** 玩家名 → 进入观察者前的游戏模式（离场/重连时还原，避免把观察者模式带到主世界） */
    private final Map<String, GameMode> spectatorBackups = new ConcurrentHashMap<>();

    /** 是否 PVP 世界（pvp_arena* 竞技场 / pvp_test 测试场）——观赛功能仅在这些世界生效 */
    public boolean isPVPWorld(World w) {
        if (w == null) return false;
        return w.getName().startsWith("pvp_");
    }

    /** ★ QuickStart 用：PVP 世界是否已有其他玩家（有人=房间进行中，QuickStart 应拒绝） */
    public boolean isArenaOccupied() {
        World pvpWorld = Bukkit.getWorld(pvpWorldName);
        return pvpWorld != null && !pvpWorld.getPlayers().isEmpty();
    }

    /** ★ /pvp join 无参用：PVP 世界是否有观赏模式玩家在（有=观赛房进行中） */
    public boolean isSpectatorRoomActive() {
        World pvpWorld = Bukkit.getWorld(pvpWorldName);
        if (pvpWorld == null || pvpWorld.getPlayers().isEmpty()) return false;
        for (Player p : pvpWorld.getPlayers()) {
            if (lookModePlayers.contains(p.getName())) return true;
        }
        return false;
    }

    /**
     * /pvp see —— PVP 观赛模式（仅 PVP 世界生效）
     *
     * 三种调用形式：
     *   /pvp see       → 切换观赛形态（mode=null）
     *   /pvp join see  → 强制进入观赛（mode="enter"，默认幽灵形态）
     *   /pvp leave see → 彻底退出观赛（mode="exit"，并重新触发选装、补发PVP装备）
     *
     * ★ v3 形态设计（2026-09-28 修正）：观赛有两种形态，/pvp see 只在二者之间来回切：
     *   ① 幽灵形态 = 原版观察者模式：能看到别人，别人看不到你；
     *   ② 裁判形态 = 普通生存模式 + 已登记观赛身份：可见站在现场像裁判，
     *      但不能伤人、别人也不能伤害你（双向免伤，见 onSpectatorCombat）。
     *   ★ 切换【绝不】把玩家变成无保护的普通玩家；只有 /pvp leave see 才彻底退出，
     *     且退出时重新触发选装、补发装备，避免"退出观赛后没装备打不过"。
     */
    public void handleSeeCommand(Player p) {
        handleSeeCommand(p, null);
    }

    /**
     * @param mode null=切换形态  "enter"=强制进入观赛(幽灵)  "exit"=彻底退出观赛(补发装备)
     */
    public void handleSeeCommand(Player p, String mode) {
        boolean ghost = p.getGameMode() == GameMode.SPECTATOR;
        boolean registered = spectatorBackups.containsKey(p.getName());
        boolean spectating = ghost || registered; // 幽灵/裁判任一形态都算观赛者

        // ★ /pvp leave see → 彻底退出观赛：注销身份 + 还原模式 + 重新触发选装补发装备
        //   （任何世界都放行，防止玩家被带离PVP世界后卡在观赛身份回不来）
        if ("exit".equals(mode)) {
            if (!spectating) {
                p.sendMessage("§e§l[PVP观赛] §f你当前不在观赛状态");
                return;
            }
            // ★ 先回收可能残留的PVP专属装备，防止接下来补发时装备翻倍
            回收PVPEquipment(p);
            exitSpectator(p);
            // ★ 重新触发PVP选装补发装备（仅限仍在PVP世界的参战者；
            //   已被带离竞技场的玩家由离场流程还原自己的背包，不发PVP装备）
            if (isPVPWorld(p.getWorld())) {
                p.sendMessage("§e§l[PVP观赛] §f正在重新打开选装界面并补发你的PVP装备");
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (!p.isOnline() || !isPVPWorld(p.getWorld())) return;
                    if (p.getGameMode() == GameMode.SPECTATOR
                            || spectatorBackups.containsKey(p.getName())) return; // 已再次进入观赛
                    openEquipmentSelection(p);
                    // 未完成过选装的玩家重新计时（60秒未确认自动遣返的安全网继续生效）
                    if (!equipmentConfirmed.contains(p.getName()) && inPVPArena.contains(p.getName())) {
                        scheduleKickTimeout(p.getName());
                    }
                    plugin.getLogger().info("[PVP观赛] 玩家 " + p.getName()
                            + " 彻底退出观赛，已重新触发PVP选装补发装备");
                });
            }
            return;
        }

        if (!isPVPWorld(p.getWorld())) {
            p.sendMessage("§c§l[PVP观赛] §f仅在PVP世界可用（/pvp join 进入竞技场后再使用）");
            return;
        }

        if ("enter".equals(mode)) {
            if (spectating) {
                p.sendMessage(ghost
                        ? "§e§l[PVP观赛] §f你已经在观赛中（幽灵形态，别人看不到你）"
                        : "§e§l[PVP观赛] §f你已经在观赛中（裁判形态，§7/pvp see §f可切幽灵）");
                return;
            }
            enterSpectator(p);
            return;
        }

        // mode == null → 在两种观赛形态之间切换（普通玩家首次按 → 先进幽灵形态）
        if (!spectating) {
            enterSpectator(p);
        } else if (ghost) {
            toReferee(p);
        } else {
            toGhost(p);
        }
    }

    /** 进入观赛（默认幽灵形态）：回收PVP装备(不退自己装备) → 记录原模式 → 进入原版观察者 */
    private void enterSpectator(Player p) {
        if (p.getGameMode() == GameMode.SPECTATOR) return;

        // 1) 回收PVP专属装备；★ 玩家自己的装备【不发还】，仍留在备份中，离场时统一还原
        回收PVPEquipment(p);

        // ★ 观赛期间没有"选装中"这回事 → 暂停60秒未确认遣返定时器（退出观赛时重新计时）
        cancelKickTimeout(p.getName());

        // 2) 记录原模式并进入 MC 原版观察者（幽灵形态）
        //    ★ 必须【先记再切】：观赛身份登记是战斗保护的唯一依据
        //    ★ 绝不把【创造模式】当作还原目标：以创造进入观赛的，退出一律回生存（防止退出观赛变成创造作弊）
        GameMode before = p.getGameMode();
        if (before == GameMode.CREATIVE || before == GameMode.SPECTATOR) {
            before = GameMode.SURVIVAL;
        }
        spectatorBackups.put(p.getName(), before);
        p.setGameMode(GameMode.SPECTATOR);

        p.sendMessage("§a§l[PVP观赛] §f已进入【幽灵形态】：能看到别人，别人看不到你");
        p.sendMessage("§7  §f/pvp see §7→ 切换为裁判形态（可见站在现场，同样互不伤害）");
        p.sendMessage("§7  §f/pvp leave see §7→ 彻底退出观赛（重新选装并补发PVP装备）");
        p.sendMessage("§7  观赛期间你与他人互不伤害，可放心观战");
        p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1.0f, 1.0f);
        plugin.getLogger().info("[PVP] 玩家 " + p.getName() + " 进入观赛（幽灵形态）");
    }

    /**
     * 幽灵形态 → 裁判形态：原版观察者切回普通生存模式，但【保留观赛身份登记】。
     * 裁判可见站在现场，却依旧双向免伤——保护依据是登记身份而不是游戏模式（见 isProtectedSpectator）。
     */
    private void toReferee(Player p) {
        // 兜底：没走过 enterSpectator 的野生观察者 → 补登记，否则切回生存后彻底没人保护
        spectatorBackups.putIfAbsent(p.getName(), GameMode.SURVIVAL);

        // 幽灵常悬在高空或钻进方块里 → 落地安全处理（同退出流程：安全落点 + 缓降）
        safeRecoverPosition(p);
        p.addPotionEffect(new org.bukkit.potion.PotionEffect(
                org.bukkit.potion.PotionEffectType.SLOW_FALLING, 20 * 8, 0, false, true));
        p.setGameMode(GameMode.SURVIVAL);

        p.sendMessage("§a§l[PVP观赛] §f已切换为【裁判形态】：可见站在现场，你与他人互不伤害");
        p.sendMessage("§7  §f/pvp see §7→ 切换为幽灵形态（别人看不到你）");
        p.sendMessage("§7  §f/pvp leave see §7→ 彻底退出观赛（重新选装并补发PVP装备）");
        p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1.0f, 1.0f);
        plugin.getLogger().info("[PVP] 玩家 " + p.getName() + " 观赛切换 → 裁判形态（生存+登记保护）");
    }

    /** 裁判形态 → 幽灵形态：切回原版观察者（保留登记；期间持有的物品随身带进幽灵） */
    private void toGhost(Player p) {
        if (p.getGameMode() == GameMode.SPECTATOR) return;
        p.setGameMode(GameMode.SPECTATOR);

        p.sendMessage("§a§l[PVP观赛] §f已切换为【幽灵形态】：能看到别人，别人看不到你");
        p.sendMessage("§7  §f/pvp see §7→ 切换为裁判形态（可见站在现场）");
        p.sendMessage("§7  §f/pvp leave see §7→ 彻底退出观赛（重新选装并补发PVP装备）");
        p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1.0f, 1.0f);
        plugin.getLogger().info("[PVP] 玩家 " + p.getName() + " 观赛切换 → 幽灵形态");
    }

    /** 彻底退出观赛 → 注销身份并还原进入前的游戏模式（默认生存），含安全落点与缓降保护 */
    private void exitSpectator(Player p) {
        boolean wasGhost = p.getGameMode() == GameMode.SPECTATOR;
        GameMode back = spectatorBackups.remove(p.getName());

        // ★ 兜底：备份缺失/观察者/创造 一律还原为生存（退出观赛绝不回创造，防止作弊）
        if (back == null || back == GameMode.SPECTATOR || back == GameMode.CREATIVE) {
            back = GameMode.SURVIVAL;
        }

        // 幽灵形态才需要落点/缓降恢复（裁判形态本来就站在地面上）
        if (wasGhost) {
            // 观察者常悬在高空或钻进方块里 → 切回可玩模式前先挪到可站立的空气格
            safeRecoverPosition(p);
            // 先给缓降再切模式，落地不摔死
            p.addPotionEffect(new org.bukkit.potion.PotionEffect(
                    org.bukkit.potion.PotionEffectType.SLOW_FALLING, 20 * 8, 0, false, true));
        }
        p.setGameMode(back);

        p.sendMessage("§a§l[PVP观赛] §f已退出观赛，恢复为" + gameModeName(back) + "模式");
        p.sendMessage("§c§l⚠ 你现在是普通参战者：§f可以被攻击、也会攻击到别人");
        p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1.0f, 1.0f);
        plugin.getLogger().info("[PVP] 玩家 " + p.getName() + " 彻底退出观赛（原形态="
                + (wasGhost ? "幽灵" : "裁判") + "）→ " + back.name());
    }

    /** 观察者常卡在方块内部/高空 → 切回可玩模式前，把玩家挪到最近的可站立空气格 */
    private void safeRecoverPosition(Player p) {
        Location loc = p.getLocation();
        World w = loc.getWorld();
        if (w == null) return;
        int x = loc.getBlockX(), y = loc.getBlockY(), z = loc.getBlockZ();
        if (w.getBlockAt(x, y, z).isPassable()) return;
        for (int dy = 1; dy <= 8; dy++) {
            Block up = w.getBlockAt(x, y + dy, z);
            if (up.isPassable()) {
                p.teleport(new Location(w, x + 0.5, y + dy, z + 0.5, loc.getYaw(), loc.getPitch()));
                return;
            }
        }
    }

    private String gameModeName(GameMode gm) {
        switch (gm) {
            case CREATIVE: return "创造";
            case ADVENTURE: return "冒险";
            case SPECTATOR: return "观察者";
            default: return "生存";
        }
    }

    /** 观赛者模式漂移诊断日志限频：玩家名 → 上次打印时间戳（10秒内不重复刷屏） */
    private final Map<String, Long> spectatorDriftLogAt = new ConcurrentHashMap<>();

    /** ★ 观赛拦截留痕限频：key → 上次打印时间戳（5秒内不重复刷屏）——每次拦截都必须留下证据 */
    private final Map<String, Long> spectatorBlockLogAt = new ConcurrentHashMap<>();

    /** 观赛名册巡视日志上次打印时间戳（30秒一条，用于确认"身份到底登记上没有"） */
    private long spectatorRosterLogAt = 0L;

    /**
     * ★ 观赛身份判定（战斗保护唯一依据，2026-09-28 重构 / 同日二次加固 + 形态修正）：
     *   观赛有两种形态，二者都受保护：
     *   - 幽灵形态 = 原版观察者模式（GameMode.SPECTATOR）→ 是观赛者（任何世界）；
     *   - 裁判形态 = 普通生存模式 + 已在 spectatorBackups 登记 → 是观赛者，
     *     【不再限定 PVP 世界】（即使模式被领地强制模式/其他插件改成生存、
     *       甚至被带出竞技场也照样算；所有正常退出流程都会先注销登记，不会误伤）。
     * 只要判定为观赛者，攻与被攻一律拦截：不看世界、不看来源类型、不看伤害对象是不是玩家。
     */
    private boolean isProtectedSpectator(Player p) {
        if (p == null) return false;
        if (p.getGameMode() == GameMode.SPECTATOR) return true;
        return spectatorBackups.containsKey(p.getName());
    }

    /** 观赛者状态漂移诊断日志（限频：同一key 10秒最多一条），用于定位"谁把观赛者改成了生存" */
    private void logSpectatorDrift(String key, String msg) {
        long now = System.currentTimeMillis();
        Long last = spectatorDriftLogAt.get(key);
        if (last != null && now - last < 10_000L) return;
        spectatorDriftLogAt.put(key, now);
        plugin.getLogger().warning("[PVP观赛] " + msg);
    }

    /**
     * ★ 观赛拦截留痕日志（限频：同一key 5秒最多一条）。
     * 旧版只在"身份与模式不一致"时才打印，正常拦截是静默的 —— 结果"到底拦没拦住"完全无从查证。
     * 现在每一次拦截都打印，日志里能直接看到拦截证据。
     */
    private void logSpectatorBlocked(String key, String msg) {
        long now = System.currentTimeMillis();
        Long last = spectatorBlockLogAt.get(key);
        if (last != null && now - last < 5_000L) return;
        spectatorBlockLogAt.put(key, now);
        plugin.getLogger().info("[PVP观赛] " + msg);
    }

    /** 玩家观赛状态描述（日志用）：名字 / 当前模式 / 是否登记观赛身份 / 所在世界 */
    private String describePlayerState(Player p) {
        return p.getName() + "(模式=" + p.getGameMode().name()
                + ",登记=" + (spectatorBackups.containsKey(p.getName()) ? "是" : "否")
                + ",world=" + p.getWorld().getName() + ")";
    }

    /**
     * 解析伤害来源中的玩家（玩家直击 / 弹射物 shooter），非玩家来源返回 null。
     */
    private Player resolveDamageActor(org.bukkit.entity.Entity damager) {
        if (damager instanceof Player) return (Player) damager;
        if (damager instanceof org.bukkit.entity.Projectile) {
            org.bukkit.projectiles.ProjectileSource src =
                    ((org.bukkit.entity.Projectile) damager).getShooter();
            if (src instanceof Player) return (Player) src;
        }
        return null;
    }

    /** 伤害来源描述（日志用） */
    private String describeDamager(org.bukkit.entity.Entity damager) {
        Player a = resolveDamageActor(damager);
        if (a != null) return "玩家 " + a.getName();
        return damager.getType().name();
    }

    /**
     * 每2秒巡视（2026-09-28 二次加固）：
     *   ① PVP世界里出现"观察者模式但没登记"的玩家 → 自动补登记，
     *      堵住"不是走 enterSpectator 进的观察者 → 身份没登记 → 被改成生存后彻底没人保护"的漏洞；
     *   ② 已登记观赛者在PVP世界内：生存/冒险=合法裁判形态（不纠偏）；
     *      创造等非法形态 → 强制回到裁判形态（生存）；
     *      在 PVP 世界之外则保留身份并告警（战斗照样拦截，避免把人硬锁在观察者里）；
     *   ③ 每30秒打印一次观赛名册，用来确认"身份到底登记上没有"。
     * 这是"观赛者以任何形式都不能攻击/被攻击"的第二道防线
     * （第一道：isProtectedSpectator 直接拦截战斗事件）。
     */
    private void enforceSpectatorModes() {
        StringBuilder roster = new StringBuilder();
        int total = 0;
        for (Player p : Bukkit.getOnlinePlayers()) {
            boolean registered = spectatorBackups.containsKey(p.getName());
            GameMode gm = p.getGameMode();

            // ① PVP世界内的"野生观察者"自动补登记（备份目标取生存，绝不把创造当还原目标）
            if (!registered && gm == GameMode.SPECTATOR && isPVPWorld(p.getWorld())) {
                spectatorBackups.put(p.getName(), GameMode.SURVIVAL);
                registered = true;
                plugin.getLogger().info("[PVP观赛] 巡视发现 " + p.getName()
                        + " 在PVP世界处于观察者模式却没登记观赛身份，已自动补登记"
                        + "（退出观赛将还原为生存）。world=" + p.getWorld().getName()
                        + "；不是本人主动观赛的，请执行 /pvp leave see 注销身份");
                p.sendMessage("§e§l[PVP观赛] §f检测到你在PVP世界处于观察者模式，已按观赛者保护"
                        + "（与他人互不伤害）。不是主动观赛请执行 §a/pvp leave see §f注销身份");
            }
            if (!registered) continue;

            total++;
            if (gm == GameMode.SPECTATOR) {
                roster.append(p.getName()).append("(幽灵@").append(p.getWorld().getName()).append(") ");
                continue;
            }

            if (isPVPWorld(p.getWorld())) {
                if (gm == GameMode.SURVIVAL || gm == GameMode.ADVENTURE) {
                    // ② 裁判形态（生存/冒险 + 登记）= 合法形态：可见现场但双向免伤，不纠偏
                    roster.append(p.getName()).append("(裁判@").append(p.getWorld().getName()).append(") ");
                } else {
                    // ② 异常形态（创造等）：强制回到裁判形态（生存）——绝不把观赛者留在创造里
                    p.setGameMode(GameMode.SURVIVAL);
                    logSpectatorDrift("enforce:" + p.getName(),
                            "观赛者 " + p.getName() + " 在PVP世界内处于非法形态 " + gm.name()
                                    + "，已强制回到裁判形态（生存，world=" + p.getWorld().getName()
                                    + "）。若反复出现请排查：其他插件的 setGameMode");
                    roster.append(p.getName()).append("(强制裁判,原").append(gm.name()).append(") ");
                }
            } else {
                // ② 出了PVP世界：只告警+保留保护，不硬锁观察者（正常退出会先注销身份）
                logSpectatorDrift("outside:" + p.getName(),
                        "观赛身份残留：" + p.getName() + " 已不在PVP世界（world="
                                + p.getWorld().getName() + "）但模式是 " + gm.name()
                                + "，仍按观赛者拦截战斗；如需彻底退出请执行 /pvp leave see");
                roster.append(p.getName()).append("(身份残留@").append(p.getWorld().getName()).append(") ");
            }
        }

        // ③ 名册日志（30秒一条）
        long now = System.currentTimeMillis();
        if (total > 0 && now - spectatorRosterLogAt >= 30_000L) {
            spectatorRosterLogAt = now;
            plugin.getLogger().info("[PVP观赛] 巡视名册：观赛者 " + total + " 名 → " + roster);
        }
    }

    /**
     * 观赛者模式被改动的诊断钩子（仅记录，不拦截——真正的纠偏交给 enforceSpectatorModes）。
     * ★ v3 形态语义：幽灵⇄裁判切换（本插件 /pvp see 或外部改成生存/冒险）都是正常形态，
     *   且登记保护不受游戏模式影响，故不告警；只有切到创造等非法形态才留痕
     *   （enforceSpectatorModes 会在2秒内强制拉回裁判形态）。
     * 插件自身的正常退出（exitSpectator/forceLeaveArena/onPlayerJoin重置）都会【先移除登记】
     * 再改模式，因此不会触发本日志。
     */
    @EventHandler(priority = org.bukkit.event.EventPriority.MONITOR, ignoreCancelled = true)
    public void onSpectatorGameModeChanged(org.bukkit.event.player.PlayerGameModeChangeEvent e) {
        Player p = e.getPlayer();
        if (!spectatorBackups.containsKey(p.getName())) return;
        GameMode nm = e.getNewGameMode();
        if (nm == GameMode.SPECTATOR) return;                          // 幽灵形态：合法
        if (nm == GameMode.SURVIVAL || nm == GameMode.ADVENTURE) return; // 裁判形态：合法（登记保护仍生效）
        logSpectatorDrift("change:" + p.getName(),
                "观赛者 " + p.getName() + " 的模式被外部改为 " + nm
                        + "（world=" + p.getWorld().getName() + "）→ 2秒内将强制恢复裁判形态（生存）");
    }

    /**
     * ★ 观赛者战斗保护（2026-09-28 重构 + 二次加固，以"登记身份"为准，不再只看 GameMode）：
     *   ① 观赛者不能伤害任何人（含投掷物/药水等一切以其为伤害来源的判定，也含打生物）
     *   ② 任何人不能伤害观赛者（含玩家、生物、箭、TNT、摔落等一切伤害来源）
     *   ③ "观赛者" = 原版观察者模式 ∪ 已登记观赛身份（不再限定PVP世界）
     *      —— 即使模式被外部改成生存（"观赛者+生存"），攻击/被攻击照样全部拦截。
     *   ④ 每次拦截都打印留痕日志（5秒限频），"拦没拦住"必须能在日志里查到。
     *   ⑤ 拦截时若发现身份与模式不一致（漂移），另打印限频告警帮助定位根因。
     */
    @EventHandler(priority = org.bukkit.event.EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSpectatorCombat(org.bukkit.event.entity.EntityDamageByEntityEvent e) {
        Player victim = e.getEntity() instanceof Player ? (Player) e.getEntity() : null;
        Player attacker = resolveDamageActor(e.getDamager());

        boolean victimProtected = victim != null && isProtectedSpectator(victim);
        boolean attackerProtected = attacker != null && isProtectedSpectator(attacker);
        if (!victimProtected && !attackerProtected) return;

        // ①/② 双向一律取消——观赛者以任何形式不能攻击、也不能被攻击
        e.setCancelled(true);

        // ④ 拦截留痕：每次拦截都看得见
        if (victimProtected) {
            logSpectatorBlocked("cbv:" + victim.getName(),
                    "拦截【被攻击】观赛者 " + describePlayerState(victim)
                            + " 被 " + describeDamager(e.getDamager())
                            + " 攻击 → 已取消，cause=" + e.getCause());
        }
        if (attackerProtected && attacker != null) {
            logSpectatorBlocked("cba:" + attacker.getName(),
                    "拦截【攻击】观赛者 " + describePlayerState(attacker)
                            + " 攻击 " + (victim != null ? victim.getName()
                            : e.getEntity().getType().name())
                            + " → 已取消，cause=" + e.getCause());
        }

        // ⑤ 漂移诊断：登记为观赛者但模式不是观察者 → 说明被外部改过
        if (victimProtected && victim.getGameMode() != GameMode.SPECTATOR) {
            logSpectatorDrift("victim:" + victim.getName(),
                    "拦截：观赛者 " + victim.getName() + "（模式=" + victim.getGameMode().name()
                            + "，world=" + victim.getWorld().getName() + "）遭到 " +
                            describeDamager(e.getDamager())
                            + " 攻击，已取消（身份与模式不一致，将强制恢复观察者）");
        }
        if (attackerProtected && attacker != null && attacker.getGameMode() != GameMode.SPECTATOR) {
            logSpectatorDrift("attacker:" + attacker.getName(),
                    "拦截：观赛者 " + attacker.getName() + "（模式=" + attacker.getGameMode().name()
                            + "，world=" + attacker.getWorld().getName() + "）攻击了 "
                            + (victim != null ? victim.getName() : e.getEntity().getType().name())
                            + "，已取消（身份与模式不一致，将强制恢复观察者）");
        }
    }

    /** 观赛者被其他实体（非EntityDamageByEntity路径）直接伤害时的兜底：一律取消（以登记身份为准） */
    @EventHandler(priority = org.bukkit.event.EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSpectatorHurt(org.bukkit.event.entity.EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player)) return;
        Player victim = (Player) e.getEntity();
        if (!isProtectedSpectator(victim)) return;
        e.setCancelled(true);
        // 拦截留痕：每次拦截都看得见
        logSpectatorBlocked("hurt:" + victim.getName(),
                "拦截【受伤】观赛者 " + describePlayerState(victim)
                        + " 受到 " + e.getCause() + " 伤害 → 已取消");
        if (victim.getGameMode() != GameMode.SPECTATOR) {
            logSpectatorDrift("hurt:" + victim.getName(),
                    "拦截：观赛者 " + victim.getName() + "（模式=" + victim.getGameMode().name()
                            + "，world=" + victim.getWorld().getName()
                            + "）受到 " + e.getCause() + " 伤害，已取消（身份与模式不一致）");
        }
    }

    /**
     * ★ 战斗保护安全网（MONITOR 最后一道闸门，2026-09-28 二次加固）：
     *  正常情况下 onSpectatorCombat / onSpectatorHurt 已在 HIGHEST 阶段取消；
     *  若同优先级更靠后、或 MONITOR 阶段的其他插件把这次取消【又解除了】，
     *  这里会发现"涉及观赛者却没有被取消"，强制补取消并打告警——
     *  这正是"观赛者还能互殴"的头号可疑根因，日志会直接把它揪出来。
     */
    @EventHandler(priority = org.bukkit.event.EventPriority.MONITOR, ignoreCancelled = false)
    public void onSpectatorCombatSafetyNet(org.bukkit.event.entity.EntityDamageEvent e) {
        if (e.isCancelled()) return;   // 已被拦截（含我们HIGHEST阶段的取消）→ 无需兜底
        Player victim = e.getEntity() instanceof Player ? (Player) e.getEntity() : null;
        Player attacker = null;
        if (e instanceof org.bukkit.event.entity.EntityDamageByEntityEvent) {
            attacker = resolveDamageActor(
                    ((org.bukkit.event.entity.EntityDamageByEntityEvent) e).getDamager());
        }
        boolean victimProtected = victim != null && isProtectedSpectator(victim);
        boolean attackerProtected = attacker != null && isProtectedSpectator(attacker);
        if (!victimProtected && !attackerProtected) return;

        e.setCancelled(true);
        plugin.getLogger().warning("[PVP观赛] ⚠ 观赛拦截未生效（可能被其他插件解除），已在MONITOR强制补取消："
                + "victim=" + (victim != null ? describePlayerState(victim) : "-")
                + "，attacker=" + (attacker != null ? describePlayerState(attacker) : "-")
                + "，cause=" + e.getCause()
                + "。若频繁出现，请排查在 HIGHEST/MONITOR 阶段解除取消的其他插件");
    }

// ==================== 公共查询 ====================

    public boolean isInPVPArena(String playerName) {
        return inPVPArena.contains(playerName);
    }

    /** 获取PVP世界击杀数据（供外部排行榜汇总） */
    public Map<String, Integer> getPVPWorldKills() {
        return Collections.unmodifiableMap(pvpKills);
    }

    /** 获取PVP世界死亡数据（供外部排行榜汇总） */
    public Map<String, Integer> getPVPWorldDeaths() {
        return Collections.unmodifiableMap(pvpDeaths);
    }

    public World getPVPWorld() {
        return Bukkit.getWorld(pvpWorldName);
    }

    public List<ItemStack> getPVPEquipment() {
        return Collections.unmodifiableList(pvpEquipment);
    }

    public void addPVPEquipment(ItemStack item) {
        pvpEquipment.add(item);
        saveConfig();
    }

    /** 获取当前会话ID */
    public int getCurrentSessionId() {
        return currentSessionId;
    }

    /** 获取某玩家所有会话的总战绩（从DB） */
    public Map<String, Object> getTotalArenaStats(String uuid) {
        return db.getArenaTotalStats(uuid);
    }

    /** 获取指定会话编号的信息 */
    public Map<String, Object> getArenaSessionByNumber(int number) {
        return db.getArenaSessionByNumber(number);
    }

    /** 获取某玩家在指定会话中的战绩 */
    public Map<String, Object> getArenaSessionStats(String uuid, int sessionId) {
        return db.getArenaSessionStats(uuid, sessionId);
    }

    /** 优先传送玩家到床/重生点，兜底世界出生点 */
    public Location getBedOrSpawnLocation(Player player) {
        Location bed = player.getRespawnLocation();
        if (bed != null) return bed;
        return Bukkit.getWorlds().get(0).getSpawnLocation();
    }

    /** 重置本局公平锁定状态（世界销毁/全量重置时调用，下一局首位玩家重新定死装备） */
    private void resetMatchLock() {
        lockedEnchantOwner = null;
        lockedEnchant = null;
        lockedWeaponOwner = null;
        lockedWeaponTier = null;
        lockedArmorOwner = null;
        lockedArmorTier = null;
        selEnchant.clear();
        selShield.clear();
        selFood.clear();
        selWeaponTier.clear();
        selRangedWeapon.clear();
        selArmorTier.clear();
        equipInteracted.clear();
        permanentlyConfirmed.clear();
        savedSelections.clear();
        // ★ 自定义模式：本局配置/标记随世界销毁一并清空
        customCfg.clear();
        bareHandsPlayers.clear();
        noBuildPlayers.clear();
        customKillsToSwap.clear();
        // ★ 第120批：房主/全局禁止/徒手标记随本局一并清空
        customModeOwner = null;
        noBuildGlobal = false;
        bareHandsGlobal = false;
    }

    public void clearAllPVPArenaStates() {
        inPVPArena.clear();
        equipmentConfirmed.clear();
        inventoryBackups.clear();
        spectatorBackups.clear();
        guiReopening.clear();
        guiOpenedMillis.clear();
        resetMatchLock();
        // ★ 同时清空本局所有玩家战绩(击杀/死亡)与死亡榜（含私人房榜，第106批）
        pvpKills.clear();
        pvpDeaths.clear();
        scoreEntries.clear();
        pvpScoreboard = null;
        clearPrivateRoomStats();
        // 取消所有超时定时器
        for (BukkitTask t : kickTimeoutTasks.values()) {
            if (t != null && !t.isCancelled()) t.cancel();
        }
        kickTimeoutTasks.clear();
    }

    // ==================== 序列化（基于 BukkitObjectStream + Base64）====================

    /**
     * 序列化整个物品数组（背包/盔甲）为 Base64 字符串
     */
    private String serializeItems(ItemStack[] items) {
        if (items == null) return "";
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            BukkitObjectOutputStream oos = new BukkitObjectOutputStream(baos);
            oos.writeInt(items.length);
            for (ItemStack item : items) {
                oos.writeObject(item); // null 元素安全
            }
            oos.close();
            return Base64.getEncoder().encodeToString(baos.toByteArray());
        } catch (IOException e) {
            plugin.getLogger().warning("[PVP] 背包序列化失败: " + e.getMessage());
            return "";
        }
    }

    /**
     * 反序列化物品数组
     */
    private ItemStack[] deserializeItems(String data) {
        if (data == null || data.isEmpty()) return new ItemStack[0];
        try {
            ByteArrayInputStream bais = new ByteArrayInputStream(Base64.getDecoder().decode(data));
            BukkitObjectInputStream ois = new BukkitObjectInputStream(bais);
            int len = ois.readInt();
            ItemStack[] items = new ItemStack[len];
            for (int i = 0; i < len; i++) {
                Object obj = ois.readObject();
                items[i] = (obj instanceof ItemStack) ? (ItemStack) obj : null;
            }
            ois.close();
            return items;
        } catch (Exception e) {
            plugin.getLogger().warning("[PVP] 背包反序列化失败: " + e.getMessage());
            return new ItemStack[0];
        }
    }

    /**
     * 序列化单个物品（副手）
     */
    private String serializeItem(ItemStack item) {
        if (item == null) return "";
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            BukkitObjectOutputStream oos = new BukkitObjectOutputStream(baos);
            oos.writeObject(item);
            oos.close();
            return Base64.getEncoder().encodeToString(baos.toByteArray());
        } catch (IOException e) {
            plugin.getLogger().warning("[PVP] 物品序列化失败: " + e.getMessage());
            return "";
        }
    }

    /**
     * 反序列化单个物品（副手）
     */
    private ItemStack deserializeItem(String data) {
        if (data == null || data.isEmpty()) return null;
        try {
            ByteArrayInputStream bais = new ByteArrayInputStream(Base64.getDecoder().decode(data));
            BukkitObjectInputStream ois = new BukkitObjectInputStream(bais);
            Object obj = ois.readObject();
            ois.close();
            return (obj instanceof ItemStack) ? (ItemStack) obj : null;
        } catch (Exception e) {
            plugin.getLogger().warning("[PVP] 物品反序列化失败: " + e.getMessage());
            return null;
        }
    }

    // ==================== 私人房间（pvp.md 第一关：public/private，2026-11-11）====================
    //   /pvp join [model] [type]，model=public|private（简写 pub|pre|公开|私密）。
    //   public = 现有公共竞技场（无参默认进第一个 public 房间）；
    //   private = 独立地图 pvp_private_<房主名>，仅房主通过 /tphere <user> 邀请加入；
    //   防滥用：private 地图创建超过 5 分钟无其他玩家加入 → 清客（房主遣返出生点）+ 删图。

    /** 私人房间世界名前缀 */
    private static final String PRIVATE_WORLD_PREFIX = "pvp_private_";
    /** 私人房间房主 → 世界名 */
    private final Map<String, String> privateRooms = new ConcurrentHashMap<>();
    /** 私人房间世界名 → 房主名 */
    private final Map<String, String> privateRoomOwners = new ConcurrentHashMap<>();
    /** 私人房间创建时间（世界名 → 创建毫秒时间戳） */
    private final Map<String, Long> privateRoomCreatedAt = new ConcurrentHashMap<>();
    /** 私人房间 5 分钟无其他人加入的清场任务句柄（世界名 → 任务） */
    private final Map<String, BukkitTask> privateRoomTasks = new ConcurrentHashMap<>();
    /** 私人房间超时时间（毫秒）：5 分钟 */
    private static final long PRIVATE_ROOM_TIMEOUT_MS = 5 * 60 * 1000L;

    // ===== 第122批：私人陪练 password 模式（pvp.md 第二板块）=====
    /** 房码(3位数字) → 世界名 */
    private final Map<String, String> passwordRoomCodes = new ConcurrentHashMap<>();
    /** 世界名 → 房主设定的密码（空串=无密码） */
    private final Map<String, String> passwordRoomPwd = new ConcurrentHashMap<>();
    /** 世界名 → 房主命令里指定的模型（default/custom，未指定=default） */
    private final Map<String, String> passwordRoomModel = new ConcurrentHashMap<>();
    /** 玩家名 → 落地后待输密码的世界名（非命令入口进入时先输密码） */
    private final Map<String, String> passwordPending = new ConcurrentHashMap<>();
    /** 玩家名 → 密码错误次数（错5次弹回出生点） */
    private final Map<String, Integer> passwordWrongCount = new ConcurrentHashMap<>();
    /** 输密码期间无敌的玩家名集合（输密码期间不受伤害） */
    private final Set<String> passwordInvulnerable = ConcurrentHashMap.newKeySet();
    /** 已通过 `/pvp join [code] [password]` 命令校验的玩家（落地不再二次拦输密码） */
    private final Set<String> passwordVerified = ConcurrentHashMap.newKeySet();
    /** 密码错误次数上限：错5次弹回出生点 */
    private static final int PASSWORD_MAX_WRONG = 5;

    // ===== 第125批：room 房间模式（pvp.md 2.1：仅开房邀请伙伴加入并等候队长开始游戏）=====

    /** room 房间信息 */
    static class RoomInfo {
        final String code;            // 3位房码
        final String worldName;       // pvp_room_<队长名>
        String captain;               // 队长（可转让）
        final Set<String> members = ConcurrentHashMap.newKeySet(); // 在房玩家（含队长）
        String model;                  // default / custom（/pvp join room model type 可转换）
        PVPCustomModeManager.CustomConfig cfg; // custom 模型配置（default 时为默认配置）—— /pvp room edit 可改
        final long createdAt;
        volatile boolean started;     // 队长 /pvp room start 后置位
        BukkitTask timeoutTask;       // 5 分钟未开局 → 自动解散
        final Map<String, String> removalRequests = new ConcurrentHashMap<>(); // 被请离者 → 发起队长
        RoomInfo(String code, String worldName, String captain, String model,
                 PVPCustomModeManager.CustomConfig cfg) {
            this.code = code; this.worldName = worldName; this.captain = captain;
            this.model = model; this.cfg = cfg; this.createdAt = System.currentTimeMillis();
        }
    }

    /** 房码 → 房间 */
    private final Map<String, RoomInfo> roomByCode = new ConcurrentHashMap<>();
    /** room 世界名 → 房间 */
    private final Map<String, RoomInfo> roomByWorld = new ConcurrentHashMap<>();
    /** 玩家名 → 所在房间（离场/转让/开局判定用，不依赖玩家当前世界） */
    private final Map<String, RoomInfo> roomByPlayer = new ConcurrentHashMap<>();
    /** custom 模型挂起：/pvp join room custom 先开菜单，菜单点[开始游戏]后由 PVPCustomModeManager.start() 回调 createRoom */
    private String roomPendingCaptain = null;
    /** /pvp room edit 无参开 CLI：菜单完成后 start() 把配置写回此房间（而非建新房间） */
    private RoomInfo pendingEditRoom = null;
    /** 第125批订正6：队长邀请（/pvp welcome <玩家>）——待应答入房邀请（玩家名 → 房间） */
    private final Map<String, RoomInfo> roomInvites = new ConcurrentHashMap<>();
    /** 等待开局（未开始）的房间成员——等待期间无敌，避免等待期互殴/恶意伤害 */
    private final Set<String> roomWaiting = ConcurrentHashMap.newKeySet();
    /** room 超时：创建成功起 5 分钟内队长必须开始游戏/解散，否则自动解散 */
    private static final long ROOM_TIMEOUT_MS = 5 * 60 * 1000L;

    /** 是否 room 房间世界名 */
    public boolean isRoomWorld(String worldName) {
        return worldName != null && worldName.startsWith("pvp_room_");
    }

    /** custom 模型挂起登记（joinRoomAsCaptain 调用） */
    public void setRoomPendingCaptain(String name) { roomPendingCaptain = name; }

    /** 消费挂起的 room 队长（PVPCustomModeManager.start 回调建房间用） */
    public String consumeRoomPendingCaptain(String name) {
        if (name != null && name.equals(roomPendingCaptain)) {
            roomPendingCaptain = null;
            return name;
        }
        return null;
    }

    /** 消费挂起的编辑房间（/pvp room edit 无参开 CLI，菜单完成后写回配置） */
    public RoomInfo consumePendingEditRoom() {
        RoomInfo r = pendingEditRoom;
        pendingEditRoom = null;
        return r;
    }

    /** 公开：更新指定玩家的自定义配置（/pvp room edit CLI 完成后调用） */
    public void putCustomCfg(String playerName, PVPCustomModeManager.CustomConfig cfg) {
        customCfg.put(playerName, cfg);
    }

    /** 当前玩家所在的 room（不在房间返回 null） */
    private RoomInfo roomForPlayer(Player p) {
        return (p == null) ? null : roomByPlayer.get(p.getName());
    }

    /** room 默认配置（与 password 房同口径：强制装备+盾 FREE） */
    private PVPCustomModeManager.CustomConfig defaultRoomConfig() {
        PVPCustomModeManager.CustomConfig def = new PVPCustomModeManager.CustomConfig();
        def.forceEquip = true;
        def.shieldMode = PVPCustomModeManager.ShieldMode.FREE;
        return def;
    }

    /**
     * 第125批：队长 `/pvp join room (model) (type)` —— 开 room 房间（pvp.md 2.1）。
     * 生成3位房码，队员凭 `/pvp join room [code]` 加入；队长等队员齐了用 /pvp room start 开局。
     * model：default/d（默认）或 custom/c（先开自定义 CLI 菜单，配置完成后建房间）。
     * type（公开/私人）：房间语义天然为房码邀请制，仅接受不生效。
     */
    public void joinRoomAsCaptain(Player owner, String model, String type) {
        String name = owner.getName();
        // ★ 第125批订正12：已是房主的玩家再次 /pvp join room model type → 转换房型
        for (RoomInfo r : roomByCode.values()) {
            if (name.equals(r.captain)) {
                convertRoomType(owner, r, model, type);
                return;
            }
        }
        boolean isCustom = model != null
                && (model.equalsIgnoreCase("custom") || model.equalsIgnoreCase("c"));
        if (isCustom) {
            setRoomPendingCaptain(name);
            plugin.getCustomModeManager().openCustomMenu(owner);
            owner.sendMessage("§7提示: 此菜单为 room 房间配置，配置完成点[开始游戏]将创建房间（房码见系统消息）");
            return;
        }
        createRoom(owner, null);
    }

    /**
     * ★ 第125批订正13：custom 模式带 --key=value 参数 → 预填配置后开 CLI 菜单。
     * 玩家可在 CLI 里微调后点[开始游戏]，或直接敲 /pvp join room custom --start=true 跳过 CLI。
     * kvMap = 显式传入的 key→value（已是房主时只应用这些键，避免默认值误覆盖）。
     */
    public void joinRoomAsCaptainWithConfig(Player owner, PVPCustomModeManager.CustomConfig preset,
                                            java.util.Map<String, String> kvMap) {
        String name = owner.getName();
        for (RoomInfo r : roomByCode.values()) {
            if (name.equals(r.captain)) {
                // 已是房主 → 只应用显式传入的键
                mergeRoomConfig(owner, r, kvMap);
                return;
            }
        }
        setRoomPendingCaptain(name);
        plugin.getCustomModeManager().presetConfig(owner, preset);
        plugin.getCustomModeManager().openCustomMenu(owner);
        owner.sendMessage("§7提示: 已预填配置 " + preset.describe() + "，可微调后点[开始游戏]");
    }

    /**
     * ★ 第125批订正14：已是房主的玩家再次 /pvp join room custom --key=value → 只应用显式传入的键。
     * 避免 preset 默认值误覆盖房间已改过的配置。
     */
    private void mergeRoomConfig(Player owner, RoomInfo room, java.util.Map<String, String> kvMap) {
        if (kvMap == null || kvMap.isEmpty()) {
            owner.sendMessage("§7房间 " + room.code + " 未传入新参数，配置不变");
            return;
        }
        if (room.cfg == null) room.cfg = defaultRoomConfig();
        boolean changed = false;
        for (java.util.Map.Entry<String, String> e : kvMap.entrySet()) {
            String key = e.getKey();
            String val = e.getValue();
            boolean ok = PVPCustomModeManager.applyConfigKey(room.cfg, key, val);
            if (ok) {
                changed = true;
                // ★ 第125批订正17：输出中文名+中文值，不用英文键名+布尔值
                owner.sendMessage("§a§l[" + PVPCustomModeManager.optionZhName(key)
                        + "] = " + PVPCustomModeManager.optionZhVal(key, val));
            } else {
                owner.sendMessage("§c未知配置项: " + PVPCustomModeManager.optionZhName(key));
            }
        }
        if (changed) {
            for (String m : room.members) customCfg.put(m, room.cfg);
            owner.sendMessage("§a§l[PVP房间] 房间 " + room.code + " 配置已更新: " + room.cfg.describe());
        }
        plugin.getLogger().info("[PVP房间] " + owner.getName() + " 合并配置到房间 " + room.code
                + ": " + room.cfg.describeForLog());
    }

    /**
     * 第125批订正12：已是房主的玩家再次 /pvp join room model type → 转换房型。
     * model: custom/c ↔ default/d 切换；type: public/公开 ↔ private/私人 切换。
     * 仅转换 model 和 type，其他配置不变。
     */
    private void convertRoomType(Player owner, RoomInfo room, String model, String type) {
        boolean wantCustom = model != null
                && (model.equalsIgnoreCase("custom") || model.equalsIgnoreCase("c"));
        boolean isPrivate = type != null
                && (type.equalsIgnoreCase("private") || type.equalsIgnoreCase("pre")
                    || type.equalsIgnoreCase("私人") || type.equalsIgnoreCase("私"));

        String oldModel = room.model;
        if (wantCustom && !"custom".equals(oldModel)) {
            // default → custom：切换为 custom 模式，保留现有配置作为基础
            room.model = "custom";
            if (room.cfg == null) room.cfg = defaultRoomConfig();
            owner.sendMessage("§a§l[PVP房间] 房间 " + room.code + " 已从 default 转换为 custom 模式");
        } else if (!wantCustom && "custom".equals(oldModel)) {
            // custom → default：切换为 default 模式
            room.model = "default";
            owner.sendMessage("§a§l[PVP房间] 房间 " + room.code + " 已从 custom 转换为 default 模式");
        }

        // type 转换（仅 custom 模式下有意义）
        if (room.cfg != null) {
            PVPCustomModeManager.RoomType oldType = room.cfg.roomType;
            PVPCustomModeManager.RoomType newType = isPrivate
                    ? PVPCustomModeManager.RoomType.PRIVATE : PVPCustomModeManager.RoomType.PUBLIC;
            if (oldType != newType) {
                room.cfg.roomType = newType;
                for (String m : room.members) customCfg.put(m, room.cfg);
                owner.sendMessage("§a§l[PVP房间] 房间 " + room.code + " 房型已转换为 "
                        + (isPrivate ? "私人" : "公开"));
            }
        }
        plugin.getLogger().info("[PVP房间] " + owner.getName() + " 转换房间 " + room.code
                + " 房型: model=" + room.model + " type=" + (room.cfg != null ? room.cfg.roomType : "null"));
    }

    /** 第125批订正：真正登记 room 房间（default 直接调用；custom 由菜单 start 回调）。 */
    public void createRoom(Player owner, PVPCustomModeManager.CustomConfig cfg) {
        createRoom(owner, cfg, null);
    }

    /**
     * ★ 第125批订正15：已是房主 + --start=true → 合并显式传入的键（不拦"已创建房间"）。
     * kvMap = Main 解析出的显式 key→value；已是房主时只应用这些键。
     */
    public void createRoom(Player owner, PVPCustomModeManager.CustomConfig cfg,
                           java.util.Map<String, String> kvMap) {
        // ★ 2026-12-08：队伍房间发起时懒重载 tool.json
        loadToolConfig();
        // ★ 懒重载：建房时检查 pvp 配置文件是否被修改
        plugin.getCustomModeManager().checkAndReloadConfigs();
        String name = owner.getName();
        for (RoomInfo r : roomByCode.values()) {
            if (name.equals(r.captain)) {
                if (kvMap != null && !kvMap.isEmpty()) {
                    mergeRoomConfig(owner, r, kvMap);
                } else {
                    owner.sendMessage("§e你已创建房间，请勿重复创建");
                }
                return;
            }
        }
        String worldName = "pvp_room_" + name;
        PVPCustomModeManager.CustomConfig useCfg = (cfg != null) ? cfg : defaultRoomConfig();
        String code;
        do { code = String.valueOf(100 + new java.util.Random().nextInt(900)); }
        while (roomByCode.containsKey(code));
        RoomInfo room = new RoomInfo(code, worldName, name,
                (cfg != null) ? "custom" : "default", useCfg);
        roomByCode.put(code, room);
        roomByWorld.put(worldName, room);
        roomByPlayer.put(name, room);
        room.members.add(name);
        // 5 分钟未开局 → 自动解散（墙钟 deadline + 短周期轮询，tick 快慢不干涉时长）
        final long deadline = System.currentTimeMillis() + ROOM_TIMEOUT_MS;
        final RoomInfo fRoom = room;
        final BukkitTask[] tBox = new BukkitTask[1];
        tBox[0] = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            if (System.currentTimeMillis() < deadline) return; // 未到点，继续等
            if (roomByWorld.get(fRoom.worldName) == fRoom) tBox[0].cancel();
            if (roomByWorld.get(fRoom.worldName) != fRoom) return;     // 已解散
            plugin.getLogger().info("[PVP房间] " + fRoom.worldName + " 创建5分钟未开局，自动解散");
            dissolveRoom(fRoom, null);
        }, 20L, 20L);
        room.timeoutTask = tBox[0];
        owner.sendMessage("§a§l[PVP房间] 房间已登记: 房码 §e" + code
                + " §7（队员用 /pvp join room " + code + " 加入）");
        owner.sendMessage("§7队员到齐后输入 §b/pvp room start §7开始游戏——届时才创建地图"
                + "并把全体队员一起传送过去（5分钟内未开始将自动解散）");
    }

    /** 第125批订正：队员 `/pvp join room [code]` —— 凭3位房码登记加入房间，等待开局（不传送）。 */
    public void joinRoomByCode(Player player, String code) {
        RoomInfo room = roomByCode.get(code);
        if (room == null) {
            player.sendMessage("§c房码不存在: " + code);
            return;
        }
        String name = player.getName();
        if (room.members.contains(name)) {
            player.sendMessage("§e你已在房间 " + code + " 中");
            return;
        }
        room.members.add(name);
        roomByPlayer.put(name, room);
        // ★ 2026-12-12 custom 房间：加入即下发 cfg（防止成员晚于 startRoom 加入时 customCfg 为空 → 开 GUI）
        if ("custom".equals(room.model) && room.cfg != null) {
            customCfg.put(name, room.cfg);
            plugin.getLogger().info("[PVP房间] custom 房间 " + code + " 已向 " + name + " 下发配置: "
                    + room.cfg.describeForLog());
        }
        player.sendMessage("§a§l[PVP房间] 已登记加入房间 " + code + "，等待队长开始游戏");
        // ★ 给队长实时提示：谁加入了房间 + 提示可用 /pvp room start 开始游戏
        if (!name.equals(room.captain)) {
            Player cap = Bukkit.getPlayerExact(room.captain);
            if (cap != null && cap.isOnline()) {
                cap.sendMessage("§a[PVP房间] §b" + name + " §a加入了房间 " + code
                        + "，当前 §b" + room.members.size() + " §a人；"
                        + "可用 §b/pvp room start §a开始游戏");
            }
        }
        plugin.getLogger().info("[PVP房间] " + name + " 登记加入房间 " + code
                + "（房码 " + code + "，尚未开局）");
    }

    /**
     * 第125批订正：队长 `/pvp room start` —— 此时才创建世界，把全体队员一起传送过去，
     * 落地即触发标准进入流程（清背包/计分板/选装GUI）。
     */
    public void startRoom(Player p) {
        RoomInfo room = roomForPlayer(p);
        if (room == null) { p.sendMessage("§e你不在任何房间中"); return; }
        if (!room.captain.equals(p.getName())) { p.sendMessage("§c仅队长可开始游戏"); return; }
        if (room.started) { p.sendMessage("§e本局已开始"); return; }
        room.started = true;
        if (room.timeoutTask != null) { room.timeoutTask.cancel(); room.timeoutTask = null; }
        // ★ 队长始终认定为房主（拥有选装权限）——room 模式不论 default/custom 都生效
        if (customModeOwner == null) customModeOwner = room.captain;
        // ★ custom 模型配置下发到全体成员（customCfg 按玩家名索引，选装/禁建方块等按它取）
        if ("custom".equals(room.model) && room.cfg != null) {
            for (String m : room.members) customCfg.put(m, room.cfg);
            // ★ 2026-12-12 房间模式全局旗标：startRoom 不走 finalizeJoin，
            //   bareHands/noBuild 需在此手动设置，否则 onPlayerEnterPVPWorld 读不到
            if (room.cfg.bareHands) bareHandsGlobal = true;
            if (!room.cfg.blockBreakPlace) {
                noBuildGlobal = true;
                for (String m : room.members) noBuildPlayers.add(m);
            }
        }
        // ★ 全员登记 roomByPlayer（开局后离场钩子按它判定房间归属）
        roomByPlayer.put(room.captain, room);
        for (String m : room.members) roomByPlayer.put(m, room);
        p.sendMessage("§a§l[PVP房间] 正在创建地图并传送全体队员，请稍候...");
        Bukkit.getScheduler().runTask(plugin, () -> {
            World w = Bukkit.getWorld(room.worldName);
            if (w == null) {
                w = createPrivateWorld(room.worldName, room.cfg.seed);
                if (w == null) {
                    p.sendMessage("§c§l[PVP] 地图创建失败，请联系管理员");
                    return;
                }
            }
            for (String m : new ArrayList<>(room.members)) {
                roomWaiting.remove(m);
                Player mp = Bukkit.getPlayerExact(m);
                if (mp != null && mp.isOnline()) {
                    mp.teleport(w.getSpawnLocation()); // 触发 onPlayerEnterPVPWorld 标准流程
                }
            }
            plugin.getLogger().info("[PVP房间] 队长 " + p.getName() + " 开始房间 " + room.code
                    + "，成员: " + room.members);
        });
    }

    /**
     * 第125批订正6：队长 `/pvp welcome|we <玩家>` —— 直接向玩家发起入房邀请。
     * 玩家用 /pvp room accept/deny 应答：同意 → 自动加入待命状态；不同意 → 保持原样不动。
     */
    public void welcomeRoomMember(Player captain, String target) {
        RoomInfo room = roomForPlayer(captain);
        if (room == null) { captain.sendMessage("§e你不在任何房间中"); return; }
        if (!room.captain.equals(captain.getName())) { captain.sendMessage("§c仅队长可邀请玩家"); return; }
        String t = (target == null) ? "" : target.trim();
        if (t.isEmpty()) { captain.sendMessage("§c用法: /pvp welcome <玩家名>（简写 /pvp we <玩家名>）"); return; }
        if (room.members.contains(t)) { captain.sendMessage("§e" + t + " 已在房间 " + room.code + " 中"); return; }
        if (roomInvites.containsKey(t)) { captain.sendMessage("§e已邀请过 " + t + "，请等其应答"); return; }
        Player tp = Bukkit.getPlayerExact(t);
        if (tp == null || !tp.isOnline()) { captain.sendMessage("§c玩家不在线: " + t); return; }
        roomInvites.put(t, room);
        tp.sendMessage("§e§l[PVP房间] 队长 " + captain.getName() + " 邀请你加入房间 " + room.code
                + "：输入 §b/pvp room accept §7同意 或 §b/pvp room deny §7拒绝");
        captain.sendMessage("§7已向 " + t + " 发起入房邀请，等待其应答");
        plugin.getLogger().info("[PVP房间] 队长 " + captain.getName() + " 邀请 " + t
                + " 加入房间 " + room.code + "（待应答）");
    }

    /**
     * 第125批订正6：`/pvp room accept|deny` 统一入口——
     * 先查入房邀请（welcome 发起）：同意 → 自动加入待命；不同意 → 保持原样；
     * 无邀请则回落原协商离队应答。
     */
    public void handleRoomResponse(Player p, boolean accept) {
        RoomInfo inviteRoom = roomInvites.remove(p.getName());
        if (inviteRoom != null) {
            if (roomByWorld.get(inviteRoom.worldName) != inviteRoom) {
                // 房间已解散，邀请失效
                p.sendMessage("§c§l[PVP房间] 房间已解散，邀请失效");
                Player cp = Bukkit.getPlayerExact(inviteRoom.captain);
                if (cp != null && cp.isOnline()) {
                    cp.sendMessage("§7你邀请的 " + p.getName() + " 应答时房间已解散");
                }
                return;
            }
            if (roomByPlayer.containsKey(p.getName())) {
                p.sendMessage("§e你已在其他房间中，无法加入房间 " + inviteRoom.code);
                Player cp = Bukkit.getPlayerExact(inviteRoom.captain);
                if (cp != null && cp.isOnline()) cp.sendMessage("§7" + p.getName() + " 拒绝入房（已在其他房间）");
                return;
            }
            if (accept) {
                inviteRoom.members.add(p.getName());
                roomByPlayer.put(p.getName(), inviteRoom);
                p.sendMessage("§a§l[PVP房间] 已同意加入房间 " + inviteRoom.code
                        + "，待命中，等待队长开始游戏");
                Player cp = Bukkit.getPlayerExact(inviteRoom.captain);
                if (cp != null && cp.isOnline()) {
                    cp.sendMessage("§a你邀请的" + p.getName() + "已同意，" + p.getName()
                            + "已加入你的" + inviteRoom.code + "房间。现在你的房间有"
                            + inviteRoom.members.size() + "人");
                }
                plugin.getLogger().info("[PVP房间] " + p.getName() + " 同意邀请加入房间 "
                        + inviteRoom.code + "（队长 " + inviteRoom.captain + "）");
            } else {
                p.sendMessage("§a已拒绝加入房间 " + inviteRoom.code + "，保持原样");
                Player cp = Bukkit.getPlayerExact(inviteRoom.captain);
                if (cp != null && cp.isOnline()) cp.sendMessage("§7" + p.getName() + " 拒绝了你的邀请");
            }
            return;
        }
        handleRoomRemovalResponse(p, accept);
    }

    /**
     * 第125批订正4：`/pvp leave room` 按身份分流——
     *   队长 → 解散房间（无论房内有没有队员）；
     *   队员 → 直接退房（开局前移出名单，全员走光自动解散；开局后仅移出名单）。
     * ★ 退房不传送——玩家本来就在主世界（未开局没人进过 PVP 世界），
     *   传送回出生点是多余的（用户实测「退房也被强制传送一次」）。
     */
    public void leaveRoom(Player p) {
        RoomInfo room = roomForPlayer(p);
        if (room == null) { p.sendMessage("§e你不在任何房间中"); return; }
        if (room.captain.equals(p.getName())) {
            dissolveRoom(room, p.getName());
            p.sendMessage("§a§l[PVP房间] 你已解散房间 " + room.code);
            return;
        }
        // 队员：直接退房（不传送）
        roomByPlayer.remove(p.getName());
        exitRoom(room, p.getName());
        p.sendMessage("§a§l[PVP房间] 你已离开房间 " + room.code);
    }

    /** 第125批订正：队长 `/pvp leave room --force` —— 强制解散房间后退场。 */
    public void leaveRoomForce(Player p) {
        RoomInfo room = roomForPlayer(p);
        if (room == null) { p.sendMessage("§e你不在任何房间中"); return; }
        if (!room.captain.equals(p.getName())) { p.sendMessage("§c仅队长可强制解散房间"); return; }
        dissolveRoom(room, p.getName());
        // ★ 未开局时玩家在主世界，无需传送；仅开局后（人在 PVP 世界）才遣返
        if (room.started && p.getWorld().getName().equals(room.worldName)) {
            p.teleport(getBedOrSpawnLocation(p));
        }
        forceLeaveArena(p, false);
    }

    /** 第125批：队长 `/pvp give <玩家>` —— 转让队长给指定队员。 */
    public void giveRoom(Player p, String target) {
        RoomInfo room = roomForPlayer(p);
        if (room == null) { p.sendMessage("§e你不在任何房间中"); return; }
        if (!room.captain.equals(p.getName())) { p.sendMessage("§c仅队长可转让房间"); return; }
        if (!room.members.contains(target)) { p.sendMessage("§c目标玩家不在房间中: " + target); return; }
        room.captain = target;
        Player tp = Bukkit.getPlayerExact(target);
        if (tp != null && tp.isOnline()) {
            tp.sendMessage("§a§l[PVP房间] 你已成为队长，可用 /pvp room start 开始游戏或 /pvp give 转让");
        }
        p.sendMessage("§a已将队长转让给 " + target);
        plugin.getLogger().info("[PVP房间] " + p.getName() + " 将队长转让给 " + target
                + "（房码 " + room.code + "）");
    }

    /**
     * 第125批订正11：队长 `/pvp room edit [--key=value...]` —— 开房后落地前编辑自定义配置。
     * 无参 → 开 CLI 菜单（菜单完成后 start() 把配置写回房间）；
     * 有参 → 直接解析 --key=value 应用变更，不开 CLI。
     * 可编辑项：force/items/kills/build/shield/bare/room/seed（与 OPTION_KEYS 一致）。
     */
    public void editRoom(Player p, List<String> editArgs) {
        RoomInfo room = roomForPlayer(p);
        if (room == null) { p.sendMessage("§e你不在任何房间中"); return; }
        if (!room.captain.equals(p.getName())) { p.sendMessage("§c仅队长可编辑房间配置"); return; }
        if (room.started) { p.sendMessage("§e本局已开始，无法编辑配置"); return; }
        if (!"custom".equals(room.model)) {
            p.sendMessage("§e仅 custom 模式房间可编辑配置——先用 /pvp join room custom 转换房型");
            return;
        }
        if (editArgs == null || editArgs.isEmpty()) {
            // 无参 → 开 CLI 菜单，菜单完成后 start() 写回配置
            pendingEditRoom = room;
            plugin.getCustomModeManager().presetConfig(p, room.cfg);
            plugin.getCustomModeManager().openCustomMenu(p);
            p.sendMessage("§7提示: 编辑完成后点[开始游戏]保存配置到房间 " + room.code);
            return;
        }
        // 有参 → 解析 key=value（editArgs 已 dashStrip，无 -- 前缀）
        PVPCustomModeManager.CustomConfig cfg = room.cfg;
        boolean changed = false;
        for (String arg : editArgs) {
            int eq = arg.indexOf('=');
            if (eq < 0) {
                p.sendMessage("§c参数格式错误: " + arg + "（应为 key=value）");
                continue;
            }
            String key = arg.substring(0, eq).trim();
            String val = arg.substring(eq + 1).trim();
            boolean ok = applyEditKey(cfg, key, val);
            if (ok) {
                changed = true;
                p.sendMessage("§a§l[" + PVPCustomModeManager.optionZhName(key)
                        + "] = " + PVPCustomModeManager.optionZhVal(key, val));
            } else {
                p.sendMessage("§c未知配置项: " + PVPCustomModeManager.optionZhName(key)
                        + "（可用: 强制装备/道具开启/击杀换装/破坏放置方块/盾牌模式/徒手模式/房间类型/指定种子）");
            }
        }
        if (changed) {
            room.cfg = cfg;
            // 同步 customCfg 给全体成员
            for (String m : room.members) customCfg.put(m, cfg);
            p.sendMessage("§a§l[PVP房间] 房间 " + room.code + " 配置已更新");
            plugin.getLogger().info("[PVP房间] " + p.getName() + " 编辑房间 " + room.code
                    + " 配置: " + cfg.describeForLog());
        }
    }

    /** editRoom 参数解析：委托 PVPCustomModeManager.applyConfigKey（支持别名） */
    private boolean applyEditKey(PVPCustomModeManager.CustomConfig cfg, String key, String val) {
        return PVPCustomModeManager.applyConfigKey(cfg, key, val);
    }

    /**
     * 第125批：队长 `/pvp room remove <玩家|--all|*> [--force] [!例外...]`。
     * 非强制 → 向目标发起协商离队（目标用 /pvp room accept/deny 应答）；
     * 强制(--force) → 立即请离，目标不可拒绝。
     * --all/* = 向全体队员发起协商离队；!开头 = 例外名单（如 --all !ZhangSan 除 ZhangSan 外全体）。
     */
    public void removeRoomMember(Player captain, List<String> targets, boolean force,
                                 List<String> exceptions) {
        RoomInfo room = roomForPlayer(captain);
        if (room == null) { captain.sendMessage("§e你不在任何房间中"); return; }
        if (!room.captain.equals(captain.getName())) { captain.sendMessage("§c仅队长可移除队员"); return; }
        for (String t : targets) {
            if (t.equals("--all") || t.equals("*") || t.equalsIgnoreCase("all")) {
                List<String> list = new ArrayList<>(room.members);
                list.remove(captain.getName());
                if (exceptions != null) list.removeAll(exceptions);
                for (String nm : list) requestRoomRemoval(room, captain, nm, false);
                captain.sendMessage("§7已向 " + list.size() + " 名队员发起协商离队");
                return;
            }
            if (!room.members.contains(t)) {
                captain.sendMessage("§c房间成员不存在: " + t);
                return;
            }
            requestRoomRemoval(room, captain, t, force);
        }
    }

    /** 发起协商离队（非强制）或立即请离（强制）——双方都发提示 */
    private void requestRoomRemoval(RoomInfo room, Player captain, String target, boolean force) {
        if (force) {
            kickRoomMember(room, target, captain.getName(), true);
            captain.sendMessage("§a已将 " + target + " 强制请离房间 "
                    + room.code + "（对方已收到遣返提示）");
            return;
        }
        room.removalRequests.put(target, captain.getName());
        Player tp = Bukkit.getPlayerExact(target);
        if (tp != null && tp.isOnline()) {
            tp.sendMessage("§e§l[PVP房间] 队长 " + captain.getName() + " 邀请你离队："
                    + "输入 §b/pvp room accept §7同意 或 §b/pvp room deny §7拒绝");
        }
        captain.sendMessage("§7已向 " + target + " 发起协商离队，等待其应答");
    }

    /** 请离房间成员（协商同意/强制）——开局后走标准离场流程还原背包；未开局仅移出名单（人本就在主世界） */
    private void kickRoomMember(RoomInfo room, String target, String byCaptain, boolean forced) {
        room.members.remove(target);
        room.removalRequests.remove(target);
        roomByPlayer.remove(target);
        roomWaiting.remove(target);
        if (room.started) {
            Player tp = Bukkit.getPlayerExact(target);
            if (tp != null && tp.isOnline()) {
                tp.sendMessage("§c§l[PVP房间] " + (forced ? "已被队长强制请离" : "你已同意离队")
                        + "，遣返回出生点");
                // ★ 绕开 leaveArena 管辖检查（同 leaveRoom 口径）：直接传送+forceLeaveArena
                tp.teleport(getBedOrSpawnLocation(tp));
                forceLeaveArena(tp, false);
            }
        }
        plugin.getLogger().info("[PVP房间] " + target + " 离开房间 " + room.code
                + "（队长 " + byCaptain + (forced ? "，强制" : "，协商") + "）");
    }

    /** 第125批：被邀请者 `/pvp room accept|deny` —— 应答队长发起的协商离队。 */
    public void handleRoomRemovalResponse(Player p, boolean accept) {
        RoomInfo room = roomForPlayer(p);
        if (room == null) { p.sendMessage("§e你不在任何房间中"); return; }
        String captain = room.removalRequests.remove(p.getName());
        if (captain == null) { p.sendMessage("§e当前没有队长发起的离队请求"); return; }
        if (accept) {
            kickRoomMember(room, p.getName(), captain, false);
            Player cp = Bukkit.getPlayerExact(captain);
            if (cp != null && cp.isOnline()) cp.sendMessage("§a" + p.getName() + " 已同意离队");
        } else {
            Player cp = Bukkit.getPlayerExact(captain);
            if (cp != null && cp.isOnline()) cp.sendMessage("§7" + p.getName() + " 拒绝了离队请求");
            p.sendMessage("§a已拒绝离队请求，留在房间");
        }
    }

    /** 当前玩家是否在 room 房间中（/pvp list 分流用） */
    public boolean isRoomPlayer(Player p) {
        return p != null && roomByPlayer.containsKey(p.getName());
    }

    /** 第125批订正4：`/pvp list` —— room 语境：队长查队员名单；队员查队伍+队长信息。 */
    public void roomList(Player p) {
        RoomInfo room = roomForPlayer(p);
        if (room == null) return; // 非 room 语境 → 回落 PVPManager 原区域列表
        boolean isCaptain = room.captain.equals(p.getName());
        p.sendMessage("§6§l[PVP房间] 房码 §e" + room.code
                + " §7模式 " + room.model + " §7队长 §b" + room.captain
                + " §7成员 " + room.members.size() + " 人");
        if (isCaptain) {
            p.sendMessage("§7队员名单: §f" + String.join("§7, §f", room.members));
        } else {
            p.sendMessage("§7你所在的队伍: §b房码 " + room.code
                    + " §7队长 §b" + room.captain
                    + " §7（" + (room.started ? "已开始" : "等待开局") + "）");
        }
    }

    /** 第125批：`/pvp --version|v` —— 队员查看当前房间模式(default/custom)与自定义配置。 */
    public void roomVersion(Player p) {
        RoomInfo room = roomForPlayer(p);
        if (room == null) {
            p.sendMessage("§e你当前不在任何房间中（/pvp join room <房码> 加入）");
            return;
        }
        p.sendMessage("§6§l[PVP房间] 房码 " + room.code + " §7队长 " + room.captain
                + " §7成员 " + room.members.size() + " 人 §7模式 " + room.model
                + " §7（" + (room.started ? "已开始" : "等待开局") + "）");
        p.sendMessage("§7配置: " + room.cfg.describe());
    }

    /**
     * room 成员离场统一逻辑（forceLeaveArena 开头 / onPlayerQuit 复用）：
     * 队长开局前离场 → 空房解散 / 随机抽 1 名继任队长；
     * 普通成员开局前离场 → 移出名单，全员走光 → 解散；
     * 开局后离场 → 仅移出名单，房间与世界保留给进行中的对局；开局后全员离场 → 清登记。
     */
    private void exitRoom(RoomInfo room, String playerName) {
        room.members.remove(playerName);
        roomWaiting.remove(playerName);
        if (!room.started && playerName.equals(room.captain)) {
            List<String> others = new ArrayList<>(room.members);
            if (others.isEmpty()) {
                dissolveRoom(room, null);
            } else {
                String successor = others.get(new java.util.Random().nextInt(others.size()));
                room.captain = successor;
                plugin.getLogger().info("[PVP房间] 队长 " + playerName + " 离场，"
                        + "抽签继任队长: " + successor + "（房码 " + room.code + "）");
                for (String nm : others) {
                    Player pl = Bukkit.getPlayerExact(nm);
                    if (pl != null && pl.isOnline()) {
                        pl.sendMessage("§e§l[PVP房间] 原队长 " + playerName
                                + " 已离场，队长移交给 §b" + successor
                                + "§e，请等待其 /pvp room start");
                    }
                }
            }
        } else if (!room.started && room.members.isEmpty()) {
            dissolveRoom(room, null);
        } else if (room.started && room.members.isEmpty()) {
            // ★ 开局后全员离场 → 清房间登记（世界本身由空场删除逻辑处理）
            dissolveRoom(room, null);
        } else {
            // ★ 普通成员退房 → 给队长实时提示：谁走了、剩余几人
            if (!playerName.equals(room.captain)) {
                Player cp = Bukkit.getPlayerExact(room.captain);
                if (cp != null && cp.isOnline()) {
                    cp.sendMessage("§e[PVP房间] " + playerName + " 已退房，"
                            + "当前房间剩余 §b" + room.members.size() + " §7人");
                }
            }
        }
    }

    /**
     * 解散 room 房间：清登记 + 取消计时 + 遣返成员 + 删图。
     * @param excludeName 不遣返的玩家（通常为触发者本人，其离场由调用方主流程处理）
     */
    private void dissolveRoom(RoomInfo room, String excludeName) {
        if (room == null) return;
        roomByCode.values().removeIf(r -> r == room);
        roomByWorld.remove(room.worldName);
        // ★ 先清 roomByPlayer 再发提示——被提示者若后续走 forceLeaveArena 不会递归再触发本方法
        for (String m : new ArrayList<>(room.members)) roomByPlayer.remove(m);
        // ★ 房间解散：全体成员升级进度归零（换新房间不继承旧进度）
        for (String m : new ArrayList<>(room.members)) {
            if (upgradeProgress.containsKey(m)) {
                plugin.getLogger().info("[PVP] 房间解散 " + room.code + "，玩家 " + m + " 升级进度归零（原=" + upgradeProgress.get(m) + "）");
                upgradeProgress.put(m, 0);
                lastUpgradeStage.remove(m);
            }
        }
        // ★ 提示全员（含触发解散的队长本人）：房间已解散——此前只遣返 PVP 世界里的非触发者，
        //   房主/成员（人都在主世界）一条提示都收不到（用户实测 bug2）
        for (String m : new ArrayList<>(room.members)) {
            Player pl = Bukkit.getPlayerExact(m);
            if (pl != null && pl.isOnline()) {
                pl.sendMessage("§c§l[PVP房间] 房间已解散（房码 " + room.code + "）");
            }
        }
        room.members.clear();
        room.removalRequests.clear();
        roomInvites.values().removeIf(r -> r == room); // ★ 入房邀请随房间解散一并失效
        for (String m : new ArrayList<>(roomWaiting)) roomWaiting.remove(m);
        if (room.timeoutTask != null) { room.timeoutTask.cancel(); room.timeoutTask = null; }
        World w = Bukkit.getWorld(room.worldName);
        if (w != null) {
            for (Player pl : new ArrayList<>(w.getPlayers())) {
                if (pl.getName().equals(excludeName)) continue;
                forceLeaveArena(pl, false);
                pl.teleport(getBedOrSpawnLocation(pl));
                pl.sendMessage("§c§l[PVP房间] 房间已解散，你已被遣返回出生点");
            }
            deletePVPWorld(w);
        }
        plugin.getLogger().info("[PVP房间] " + room.code + "(" + room.worldName + ") 已解散");
    }

    /** 是否私人房间世界名 */
    public boolean isPrivateRoomWorld(String worldName) {
        return worldName != null && worldName.startsWith(PRIVATE_WORLD_PREFIX);
    }

    /**
     * 第122批：房主 `/pvp join password [password] (model)` —— 创建 password 私人陪练房间。
     * 复用私人房体系（独立世界 + 5分钟清场 + /tpahere 邀请），额外生成3位数字房码。
     * model 不填默认 default；★ 第123批问题2：填 custom 先开自定义 CLI 菜单，
     *   配置完成点[开始游戏]后由 createPasswordRoom 真正开房（配置应用到私人房世界）。
     */
    public void joinPasswordArena(Player owner, String pwd, String model) {
        String name = owner.getName();
        if (privateRooms.containsKey(name)) {
            owner.sendMessage("§c你已创建私人房间，请勿重复创建");
            return;
        }
        // 模型参数归一：不填/model=default → default；custom → 走自定义菜单
        boolean isDefault = (model == null || model.trim().isEmpty()
                || model.equalsIgnoreCase("default")
                || model.equalsIgnoreCase("d"));
        if (!isDefault) {
            // ★ 第123批问题2：model=custom → 先开 CLI 菜单（挂起 password），
            //   配置完成由 PVPCustomModeManager.start() 回调 createPasswordRoom。
            plugin.getCustomModeManager().openCustomMenuForPassword(owner, pwd);
            return;
        }
        createPasswordRoom(owner, pwd, null);
    }

    /**
     * 第123批问题2：真正创建 password 私人陪练房间。
     * default 模式由 joinPasswordArena 直接调用（cfg=null）；
     * custom 模式由 PVPCustomModeManager.start() 在菜单配置完成后回调（cfg 非空，应用到私人房）。
     */
    public void createPasswordRoom(Player owner, String pwd,
                                   PVPCustomModeManager.CustomConfig cfg) {
        // ★ 2026-12-08：密码房间发起时懒重载 tool.json
        loadToolConfig();
        String name = owner.getName();
        if (privateRooms.containsKey(name)) {
            owner.sendMessage("§c你已创建私人房间，请勿重复创建");
            return;
        }
        String worldName = PRIVATE_WORLD_PREFIX + name;
        String m = (cfg == null) ? "default" : "custom";
        // 自定义配置：写入 customCfg（私人房世界内生效）+ 认定开局房主（拥有选装权限）
        // ★ 第123批再续2：default 模型（cfg=null）也必须写——否则后来者开 GUI 时
        //   customModeOwner==null → isFirst=true 把后来者当成房主拿到永久选装权
        //   （截图 bug：房主 ps 直接加入默认模式应锁装备，后来者仍能自由选装）。
        //   与 joinArena 无参分支同口径：默认 forceEquip=true/附魔开/盾 FREE。
        if (cfg != null) {
            customCfg.put(name, cfg);
            if (customModeOwner == null) {
                customModeOwner = name;
            }
            plugin.getLogger().info("[PVP私人陪练] " + name + " 自定义配置: " + cfg.describeForLog());
        } else {
            PVPCustomModeManager.CustomConfig def = new PVPCustomModeManager.CustomConfig();
            def.forceEquip = true;
            def.shieldMode = PVPCustomModeManager.ShieldMode.FREE;
            customCfg.put(name, def);
            if (customModeOwner == null) {
                customModeOwner = name;
            }
            plugin.getLogger().info("[PVP私人陪练] " + name + " 默认模式开局房主(密码房): "
                    + "配置=" + def.describeForLog());
        }
        // 生成3位数字房码（避免与既有房码冲突）
        String code;
        do {
            code = String.valueOf(100 + new java.util.Random().nextInt(900));
        } while (passwordRoomCodes.containsKey(code));
        passwordRoomCodes.put(code, worldName);
        passwordRoomPwd.put(worldName, pwd == null ? "" : pwd);
        passwordRoomModel.put(worldName, m);
        passwordVerified.add(name); // ★ 房主开房者落地不被自己密码拦
        owner.sendMessage("§a§l[PVP] 私人陪练房间已创建: 房码 §e" + code
                + " §7模型=" + m + " §7（队员用 /pvp join " + code + " <密码> 加入）");
        // 复用既有私人房创建链路（独立世界+5分钟清场+tpahere邀请）
        joinPrivateArena(owner);
    }

    /**
     * 第122批：队员 `/pvp join [code] [password]` —— 凭3位房码+密码加入私人陪练房间。
     */
    public void joinPasswordArenaByCode(Player player, String code, String pwd) {
        String worldName = passwordRoomCodes.get(code);
        if (worldName == null) {
            player.sendMessage("§c房码不存在: " + code);
            return;
        }
        String realPwd = passwordRoomPwd.get(worldName);
        if (realPwd == null) realPwd = "";
        if (!realPwd.equals(pwd == null ? "" : pwd)) {
            player.sendMessage("§c密码错误，无法加入房间 " + code);
            return;
        }
        World w = Bukkit.getWorld(worldName);
        if (w == null) {
            player.sendMessage("§c房间已解散（世界不存在）");
            return;
        }
        // ★ 第123批：byCode 密码口径改可选——
        //   ① 命令里传了密码且正确（走到这里说明已过校验）→ passwordVerified 标记，落地不二次拦；
        //   ② 命令里没传密码 / 传了但没过校验 → 不标记，落地闸（onPlayerEnterPVPWorld）
        //     会拦下让他在聊天栏输密码：对→选装GUI；错+1；满5次弹回出生点（getBedOrSpawnLocation 兜底）。
        boolean pwdGiven = pwd != null && !pwd.isEmpty();
        if (pwdGiven) passwordVerified.add(player.getName());
        player.teleport(w.getSpawnLocation());
        player.sendMessage("§a§l[PVP] 已加入私人陪练房间 " + code
                + (pwdGiven ? "" : " §7（请在聊天栏输入房间密码）"));
        plugin.getLogger().info("[PVP私人陪练] " + player.getName()
                + " 凭房码 " + code + " 加入 " + worldName
                + (pwdGiven ? "（命令已校验密码）" : "（落地待输密码）"));
    }

    /** 是否该玩家是某私人房间的房主 */
    public boolean isPrivateRoomOwner(String playerName) {
        return privateRooms.containsKey(playerName);
    }

    // ===== 第122批：password 房间落地输密码消费（由 ChatInputManager 聊天框调用）=====

    /** 该玩家是否正等待输入私人陪练房间密码 */
    public boolean isPasswordPending(Player p) {
        return p != null && passwordPending.containsKey(p.getName());
    }

    /**
     * 消费玩家在聊天框输入的内容（第122批：输密码流程）。
     * 对 → 清状态并放行进标准选装流程；错 → 计次，错满5次弹回出生点并清状态。
     * @return true=已消费（聊天框不外发）；false=该玩家不在输密码流程中
     */
    public boolean handlePasswordInput(Player p, String msg) {
        if (p == null) return false;
        String name = p.getName();
        String wName = passwordPending.get(name);
        if (wName == null) return false;

        // 取消：弹回出生点
        if (msg.trim().equalsIgnoreCase("取消")
                || msg.trim().equals("0")) {
            passwordPending.remove(name);
            passwordInvulnerable.remove(name);
            passwordWrongCount.remove(name);
            p.sendMessage("§c已取消进入私人陪练房间");
            p.teleport(getBedOrSpawnLocation(p));
            return true;
        }

        String realPwd = passwordRoomPwd.get(wName);
        if (realPwd != null && realPwd.equals(msg.trim())) {
            // ★ 输对：清状态，先给短暂无敌缓冲（选装 GUI 由后续 onPlayerEnterPVPWorld 重开），
            //   再重走标准进入流程（登记 inPVPArena/清背包/选装 GUI/超时计时）
            passwordPending.remove(name);
            passwordInvulnerable.remove(name);
            passwordWrongCount.remove(name);
            p.sendMessage("§a§l[PVP] 密码正确，欢迎加入私人陪练练习");
            onPlayerEnterPVPWorld(p);
            return true;
        }

        // 输错：计次，满5次弹回出生点
        int wrong = passwordWrongCount.getOrDefault(name, 0) + 1;
        passwordWrongCount.put(name, wrong);
        if (wrong >= PASSWORD_MAX_WRONG) {
            passwordPending.remove(name);
            passwordInvulnerable.remove(name);
            passwordWrongCount.remove(name);
            p.sendMessage("§c§l[PVP] 密码错误已达 " + PASSWORD_MAX_WRONG
                    + " 次，已弹回出生点");
            p.teleport(getBedOrSpawnLocation(p));
            plugin.getLogger().info("[PVP私人陪练] " + name
                    + " 输密码错满5次，已弹回出生点（房间 " + wName + "）");
        } else {
            p.sendMessage("§c密码错误（" + wrong + "/" + PASSWORD_MAX_WRONG
                    + "），请重试；输入 取消 可离开");
        }
        return true;
    }

    /**
     * 创建私人房间并进入（private 分支入口）
     */
    public void joinPrivateArena(Player owner) {
        // ★ 2026-12-08：私人房间发起时懒重载 tool.json
        loadToolConfig();
        String name = owner.getName();
        if (privateRooms.containsKey(name)) {
            owner.sendMessage("§c你已创建私人房间，请勿重复创建");
            return;
        }
        String wName = PRIVATE_WORLD_PREFIX + name;
        // 兜底：磁盘残留同名世界先清掉
        File folder = resolveWorldFolder(wName);
        if (folder != null && folder.exists()) {
            moveWorldToTrash(folder);
        }
        owner.sendMessage("§a§l正在生成私人PVP房间，请稍候...");
        final Player fOwner = owner;
        final String fName = wName;
        // ★ 2026-12-04：指定种子（customCfg 里房主配置的 seed；无配置=随机）
        final Long fSeed = customCfg.containsKey(name)
                ? customCfg.get(name).seed : null;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!fOwner.isOnline()) return;
            World w = createPrivateWorld(fName, fSeed);
            if (w == null) {
                fOwner.sendMessage("§c§l[PVP] 私人房间创建失败，请联系管理员");
                return;
            }
            privateRooms.put(name, fName);
            privateRoomOwners.put(fName, name);
            privateRoomCreatedAt.put(fName, System.currentTimeMillis());
            // 5 分钟无人加入 → 送客+删图（12-04 口径：保留期=房主在世界内的空闲时段——
            //   房主在世界内 5 分钟既没退场也没邀请人 → 送客解散；有人加入则房间继续）
            // ★ 12-04 计时修复（用户实测 20:39:29 开房 → 20:42:11 送客，5 分钟只跑了 2 分 42 秒）：
            //   旧实现 PRIVATE_ROOM_TIMEOUT_MS / 50L = 6000 tick 计数——服务器 tick 速率
            //   不是恒定 20/s，tick 计时就把「5 分钟」跑飞。改为读系统真实时间截止点
            //   （deadline = now + 5min），轮询任务只负责到点检查，tick 快慢不干涉时长。
            final long deadline = System.currentTimeMillis() + PRIVATE_ROOM_TIMEOUT_MS;
            // holder 数组绕开 javac「lambda 自引用被声明变量」DA 限制
            final BukkitTask[] tBox = new BukkitTask[1];
            tBox[0] = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
                if (System.currentTimeMillis() < deadline) return; // 未到点，继续等
                if (privateRoomTasks.remove(fName) != null) tBox[0].cancel();
                World w2 = Bukkit.getWorld(fName);
                if (w2 == null) return; // 已删
                if (w2.getPlayers().size() <= 1) {
                    plugin.getLogger().info("[PVP私人房间] " + fName + " 房主在世界内超5分钟无其他玩家加入，执行送客+删图");
                    dissolvePrivateRoom(name, null);
                }
            }, 20L, 20L); // 每 1 秒轮询一次真实时间
            privateRoomTasks.put(fName, tBox[0]);
            finalizeJoin(fOwner, w);
            fOwner.sendMessage("§6§l[PVP] 私人房间已创建: " + fName
                    + " §7（用 /tpahere <玩家名> 邀请加入；5分钟无人加入将自动清客删图）");
        });
    }

    /** 创建私人房间世界（与公共竞技场同口径：真实自然地形+无结构+固化出生点） */
    private World createPrivateWorld(String wName) {
        return createPrivateWorld(wName, null);
    }

    /** 2026-12-04：seed 非 null=指定种子（地形确定）；null=随机 */
    private World createPrivateWorld(String wName, Long seed) {
        long seedVal = (seed != null) ? seed : worldSeedRandom.nextLong();
        WorldCreator c = new WorldCreator(wName);
        c.environment(World.Environment.NORMAL);
        c.type(WorldType.NORMAL);
        c.seed(seedVal);
        c.generateStructures(false);
        World w = Bukkit.createWorld(c);
        if (w == null) {
            plugin.getLogger().severe("[PVP私人房间] 创建世界失败: " + wName);
            return null;
        }
        forceSafeSpawn(w);
        preGenerateSpawnChunksAsync(w, 2);
        reapplyWorldRules(w);
        plugin.getLogger().info("[PVP私人房间] 世界就绪: " + wName + " 种子=" + seedVal);
        return w;
    }

    /**
     * 解散私人房间：清客（全员遣返出生点）+ 取消计时 + 卸载删图 + 清登记。
     * 被邀请者接受 /tpahere 后落地即自动走标准进入流程（见 onPlayerChangedWorld）。
     *
     * @param ownerName 房主名
     * @param excludeName 不强制遣返的玩家（通常为触发解散的房主本人，其离场由 forceLeaveArena 主流程处理）；传 null 表示全员遣返
     */
    private void dissolvePrivateRoom(String ownerName, String excludeName) {
        String wName = privateRooms.remove(ownerName);
        if (wName == null) return;
        privateRoomOwners.remove(wName);
        privateRoomCreatedAt.remove(wName);
        // ★ 第122批：解散时清掉房码/密码/模型登记 + 所有待输密码状态
        passwordRoomPwd.remove(wName);
        passwordRoomModel.remove(wName);
        String codeToRemove = null;
        for (java.util.Map.Entry<String, String> en : passwordRoomCodes.entrySet()) {
            if (en.getValue().equals(wName)) { codeToRemove = en.getKey(); break; }
        }
        if (codeToRemove != null) passwordRoomCodes.remove(codeToRemove);
        for (java.util.Iterator<java.util.Map.Entry<String, String>> it =
                passwordPending.entrySet().iterator(); it.hasNext(); ) {
            if (wName.equals(it.next().getValue())) it.remove();
        }
        BukkitTask task = privateRoomTasks.remove(wName);
        if (task != null && !task.isCancelled()) task.cancel();
        World w = Bukkit.getWorld(wName);
        if (w == null) return;
            for (Player pl : new ArrayList<>(w.getPlayers())) {
            if (pl.getName().equals(excludeName)) continue;
            forceLeaveArena(pl, false);
            pl.teleport(getBedOrSpawnLocation(pl));
            pl.sendMessage("§c§l[PVP] 私人房间已解散，你已被遣返回出生点");
        }
        deletePVPWorld(w);
        plugin.getLogger().info("[PVP私人房间] " + wName + " 已解散（房主: " + ownerName + "）");
    }


    /**
     * 房主通过 /tpahere 邀请玩家进入私人房间（pvp.md 第一关）——仅作副作用。
     * ★ 第114批（2026-11-09 用户要求）：tpahere 统一走本插件原生 TeleportManager 流程
     *   （{@code TeleportManager#handleTPAH}，含冷却/登记/可点击通知），PVP 不再另起一套、
     *   也不再短路拦截。这里只保留一个副作用：房主发起邀请即取消该房间 5 分钟清场计时，
     *   避免"邀请已发出、人还没进来，房间先被清场"。
     *
     * @return true=发起者确实是私人房房主（已取消清场计时）；false=非房主，无需处理
     */
    public boolean cancelPrivateRoomCleanupOnInvite(Player owner) {
        String wName = privateRooms.get(owner.getName());
        if (wName == null) return false;
        // 取消该房间 5 分钟清场计时（已发出邀请，等对方接受）
        BukkitTask task = privateRoomTasks.remove(wName);
        if (task != null && !task.isCancelled()) task.cancel();
        privateRoomCreatedAt.remove(wName);
        plugin.getLogger().info("[PVP私人房间] 房主 " + owner.getName()
                + " 发起 tpahere 邀请（房间 " + wName + "），已取消 5 分钟清场计时");
        return true;
    }
}

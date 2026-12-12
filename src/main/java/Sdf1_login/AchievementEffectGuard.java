package Sdf1_login;

import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.advancement.Advancement;
import org.bukkit.advancement.AdvancementProgress;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPotionEffectEvent;
import com.destroystokyo.paper.event.player.PlayerAdvancementCriterionGrantEvent;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.io.File;

/**
 * ★ 药水类成就防作弊（2026-10-04 用户要求）
 *
 * <p><b>需求原文</b>：「插件给的一定要做标记，原版成就判断出来就查，如果有人靠插件药水到手
 * 获得，立即撤销。……两条关联成就必须要玩家手打。绝不能靠插件作弊。」</p>
 *
 * <p><b>为什么是这两条</b>：Java 版只有两条成就是「同时身上带着某一整套效果」即可完成，
 * 触发器都是 {@code minecraft:effects_changed}（每次效果增删都触发，不看来源）：</p>
 * <ul>
 *   <li>{@code minecraft:nether/all_potions} —— A Furious Cocktail，需 17 种效果同时存在</li>
 *   <li>{@code minecraft:nether/all_effects} —— How Did We Get Here?，需 34 种效果同时存在</li>
 * </ul>
 *
 * <p><b>为什么要撤销而不是拦 toast</b>：Toast 推送由客户端与服务端共同完成，
 * 单靠服务端无法保证「不弹」，但可以在授予的同一 tick 内撤销进度——
 * 玩家在成绩界面看到的就是「未完成」，这就满足了需求里的「服务端撤销即可」。</p>
 *
 * <p><b>判定口径</b>：只要玩家当前身上的效果集合里，<b>有任意一项</b>是本插件给出去的
 * （即带插件标记），就撤销这两条成就。<b>不撤销别的成就</b>——只有这两条的判定完全由
 * 效果集合构成，其他成就（酿造药水、击杀生物、探险家等）跟插件效果无关，误伤代价大。</p>
 *
 * <p><b>标记的建立</b>：插件每一次 {@code addPotionEffect} 成功后，都会把效果类型登记进
 * {@link #pluginMarked}（见 {@code AreaProtection.markPluginEffects}）。这份标记在玩家退出
 * 领地、效果自然到期时统一清理，避免「插件给过一次就永久背锅」。</p>
 */
public class AchievementEffectGuard implements Listener {

    // ==================== 成就效果清单（服务端 advancement json 原文） ====================

    /**
     * A Furious Cocktail（{@code nether/all_potions}）要求的 17 种效果。
     * 取自 {@code data/minecraft/advancement/nether/all_potions.json} 的 criteria.effects 键集。
     */
    private static final Set<String> ADV_SET_ALL_POTIONS = Set.of(
            "fire_resistance", "infested", "invisibility", "jump_boost", "night_vision",
            "oozing", "poison", "regeneration", "resistance", "slow_falling", "slowness",
            "speed", "strength", "water_breathing", "weakness", "weaving", "wind_charged");

    /**
     * How Did We Get Here?（{@code nether/all_effects}）要求的 34 种效果。
     * 注意这份清单里<b>混有负面效果</b>（中毒/缓慢/虚弱/凋零/反胃…），
     * 所以 2026-10-04 把负面配置拆成独立子菜单之后，防作弊覆盖面反而更完整。
     */
    private static final Set<String> ADV_SET_ALL_EFFECTS = Set.of(
            "absorption", "bad_omen", "blindness", "breath_of_the_nautilus", "conduit_power",
            "darkness", "dolphins_grace", "fire_resistance", "glowing", "haste",
            "hero_of_the_village", "hunger", "infested", "invisibility", "jump_boost",
            "levitation", "mining_fatigue", "nausea", "night_vision", "oozing", "poison",
            "raid_omen", "regeneration", "resistance", "slow_falling", "slowness", "speed",
            "strength", "trial_omen", "water_breathing", "weakness", "weaving", "wind_charged",
            "wither");

    /** 两条成就的 key（延迟解析，插件早期启动时 advancement 尚未加载完） */
    private static final String ADV_KEY_ALL_POTIONS = "nether/all_potions";
    private static final String ADV_KEY_ALL_EFFECTS = "nether/all_effects";

    // ===== 第123批：装备类成就防作弊（与药水守卫同文件，撤销逻辑共用 revokeAll）=====
    /** 整装上阵：穿铁盔甲（story/obtain_armor） */
    private static final String ADV_OBTAIN_ARMOR = "story/obtain_armor";
    /** 钻石护体：背包里有钻石盔甲（story/shiny_gear） */
    private static final String ADV_SHINY_GEAR = "story/shiny_gear";
    /** 残骸裹身：整套下界合金盔甲（nether/netherite_armor） */
    private static final String ADV_NETHERITE = "nether/netherite_armor";
    /** ★ 2026-12-12 天空即为极限：在高空建造结构（adventure/sky's_the_limit）——
     *  插件给缓降/漂浮等效果让玩家飞到高空建造即可触发，需管控 */
    private static final String ADV_SKY_LIMIT = "adventure/sky's_the_limit";
    /** 四条装备/建造成就（只撤销这四条；瞄准目标等其它成就不碰） */
    private static final List<String> ARMOR_ADV_KEYS = List.of(
            ADV_OBTAIN_ARMOR, ADV_SHINY_GEAR, ADV_NETHERITE, ADV_SKY_LIMIT);
    /** ★ 2026-12-12 Advancement 缓存：key → Advancement 对象。
     *  sky's_the_limit 含撇号（NamespacedKey 非法字符），Bukkit.getAdvancement 解析失败。
     *  从事件（onAdvancementCriterionGrant/onAdvancementDone）缓存 Advancement 对象兜底。 */
    private final Map<String, Advancement> advCache = new HashMap<>();
    /** wrapNmsToBukkitAdvancement 诊断日志只打印一次 */
    private boolean wrapDiagPrinted = false;
    /** 注册表 key 诊断日志只打印一次 */
    private boolean registryDiagPrinted = false;
    /** 已撤销过的 (玩家UUID:成就key)，避免同玩家同成就重复刷日志/刷提示（不同成就不互拦） */
    private final Set<String> revokedLogged = new HashSet<>();
    /** ★ 2026-12-02：玩家「独立完成」的成就（UUID:advKey）——完成瞬间身上没有插件给的
     *  药水效果 = 玩家自己手打/自己喝药水完成的，永久豁免高频定时器撤销。
     *  用户定调（123批再续12）：「直到玩家独立完成一次，获得了这个成就，插件再不监管」。
     *  旧实现无条件撤销，把玩家在场地内独立完成的成就也撤了（退出/切维度弹吊销实锤）。 */
    private final Set<String> handCompleted = new HashSet<>();
    /** ★ 2026-12-02 续：handCompleted 落盘文件（插件数据目录 handCompleted.txt，
     *  每行 "uuid:advKey"）——纯内存集合在插件重启后清空，老玩家手打完成的成就
     *  重启后又失去豁免，进领地照样被撤（用户截图实锤）。落盘后跨重启永久豁免。 */
    private final File handCompletedFile;
    /** 装备成就撤销冷却（玩家UUID:成就key → 10 秒内同成就不再重复处理，扼制连刷） */
    private final Set<String> armorRevokeCooldown = new HashSet<>();
    /** ★ 第123批再续12：玩家「进入 PVP 竞技场前已有」的受管控成就（UUID → 进场时 isDone=true 的
     *  成就 key 集合）。进场快照：进竞技场时读一次 5 条受管控成就，已有（done）= 手打过的 →
     *  永久跳过，高频定时器不再监管；没有（done=false）= 插件给的 → 高频无条件清理。
     *  离开 PVP 世界即清空快照，下次再进重新读（对齐用户「加入竞技场时读一次」定调）。 */
    private final Map<UUID, Set<String>> pvpPreExisting = new HashMap<>();
    /** 当前处于 PVP 世界的玩家（UUID）。用于判定「首次进入」触发进场快照 */
    private final Set<UUID> inPvpWorld = new HashSet<>();

    // ★ 2026-12-02 续2（用户定调）：领地内成就吊销三条件快照。
    //   条件1：玩家【进入这个领地以前】从未获得 all_potions/all_effects 两成就
    //   条件2：玩家【进入这个领地以前】身上不带插件标记（干净进领地）
    //   条件3：玩家身处领地内，且领地为他在身上添加了至少 1 个效果增益
    //   三条件全满足 → 撤销；任一不满足 → 不撤销。
    //   语义：玩家空手进配了效果的领地 → 插件给效果凑成成就 = 作弊 → 撤；
    //   玩家自己带着效果/成就进领地（进入前身上有插件标记或已有成就）→ 不撤。
    /** 玩家当前身处哪个领地（UUID → landName；不在领地 = null） */
    private final Map<UUID, String> playerCurrentLand = new HashMap<>();
    /** 进入领地时的快照（UUID → landName → 快照） */
    private final Map<UUID, Map<String, EnterSnapshot>> enterSnapshots = new HashMap<>();
    /** ★ 2026-12-03：领地进场快照（PVP 同款模式）——进入领地时读一次
     *  all_potions/all_effects 是否已 done，done=true = 玩家手打过 → 永久跳过；
     *  done=false = 插件给的 → 高频定时器无条件撤销。离开领地即清空。 */
    private final Map<UUID, Set<String>> landPreExisting = new HashMap<>();

    /** 进入领地快照 */
    static class EnterSnapshot {
        /** 进入时 all_potions 是否已 done（true = 进入前已获得 → 永久不撤该成就） */
        boolean hadAllPotions;
        /** 进入时 all_effects 是否已 done */
        boolean hadAllEffects;
        /** 进入时身上不带任何插件标记（条件2） */
        boolean cleanOnEnter;
        /** 该领地配置了至少 1 个效果增益（条件3 的领地侧） */
        boolean landHasEffects;
    }

    // ==================== 领地进入快照（三条件门卫，2026-12-02 续2） ====================

    /**
     * ★ 2026-12-02 续2：玩家进入领地时调用（AreaProtection.applyRegionEffects
     *  在贴标【前】调用）——捕获进入快照，供成就吊销三条件门卫判定。
     *
     *  <p>三条件（用户定调原文）：</p>
     *  <ol>
     *    <li>进入这个领地以前，从未获得[狂乱的鸡尾酒]&[为什么会变成这样？]这 2 个管控成就；</li>
     *    <li>进入这个领地以前，身上不带插件标记（干净进领地）；</li>
     *    <li>玩家身处领地内，且领地为他在身上添加了至少 1 个效果增益。</li>
     *  </ol>
     *  <p>三条件全满足 → 撤销；任一不满足 → 不撤销。</p>
     *
     *  <p>每次进入都刷新快照（覆盖旧值）——「进入这个领地以前」以最近一次进入
     *  那一刻的状态为准：玩家在两次进入之间手打完成了成就，再进领地时快照读到
     *  done=true → 条件1 不满足 → 插件效果再好也不撤（保护手打成就）。</p>
     *
     * @param landAddedEffects 该领地为玩家实际添加了 ≥1 个效果增益（条件3 的领地侧）
     */
    public void onLandEnter(UUID uid, Player p, String landName, boolean landAddedEffects) {
        if (uid == null || landName == null) return;
        EnterSnapshot snap = new EnterSnapshot();
        if (p != null && p.isOnline()) {
            snap.hadAllPotions = isDone(p, ADV_KEY_ALL_POTIONS);
            snap.hadAllEffects = isDone(p, ADV_KEY_ALL_EFFECTS);
            snap.cleanOnEnter = !hasPluginMarkedEffects(p);
        }
        snap.landHasEffects = landAddedEffects;
        enterSnapshots.computeIfAbsent(uid, k -> new HashMap<>()).put(landName, snap);
        playerCurrentLand.put(uid, landName);
        // ★ 2026-12-03：领地进场快照（PVP 同款）——读一次成就状态，
        //   done=true = 玩家手打过 → 永久跳过；done=false = 插件给的 → 高频撤销
        //   ★ 幂等：只设一次，不覆盖。applyRegionEffects 可能被 join+move 多次调用，
        //   第二次调用时 MC 已重新授予成就 → hadAllPotions=true → 覆盖后永久锁死。
        if (!landPreExisting.containsKey(uid)) {
            Set<String> snapshot = new HashSet<>();
            if (p != null && p.isOnline()) {
                if (isDone(p, ADV_KEY_ALL_POTIONS)) snapshot.add(ADV_KEY_ALL_POTIONS);
                if (isDone(p, ADV_KEY_ALL_EFFECTS)) snapshot.add(ADV_KEY_ALL_EFFECTS);
            }
            landPreExisting.put(uid, snapshot);
        }
        logSnapshotIfChanged(uid, p, landName, snap);
    }

    /** ★ 2026-12-02 续2：玩家离开领地时调用（AreaProtection 各离开路径）——清「当前身处领地」。 */
    public void onLandLeave(UUID uid) {
        if (uid == null) return;
        playerCurrentLand.remove(uid);
        landPreExisting.remove(uid);   // ★ 离开领地清快照，下次进重新读
    }

    /**
     * ★ 2026-12-02 续2 三条件门卫——领地内成就吊销的前提校验。
     * ★ 续6（用户定调）：条件2 不再要求「净身入户」——只要玩家身上的效果命中插件标记
     *   （当前有插件给且生效的效果）即算满足条件2。旧口径 cleanOnEnter（进入时干净）
     *   把「带着别处插件效果进领地」的玩家误判为不撤销，与两分支验证（分支B 才拦截）
     *   语义冲突。返回 null = 三条件全满足（允许撤销）；非 null = 不满足的条件说明。
     */
    private String landGateReason(Player p) {
        UUID uid = p.getUniqueId();
        String land = playerCurrentLand.get(uid);
        if (land == null) return "玩家当前不在任何领地内（条件3前半：身处领地内）";
        Map<String, EnterSnapshot> byLand = enterSnapshots.get(uid);
        EnterSnapshot snap = byLand == null ? null : byLand.get(land);
        if (snap == null) return "领地[" + land + "]进入快照缺失（条件1/2/3）";
        if (snap.hadAllPotions || snap.hadAllEffects) {
            return "进入领地[" + land + "]以前已获得管控成就[狂乱的鸡尾酒/为什么会变成这样？]（条件1）";
        }
        // ★ 续6：条件2 = 身上效果命中插件标记（当前有插件给且生效的效果），不要求净身入户
        if (!hasPluginMarkedEffects(p)) {
            return "玩家身上没有命中插件标记的效果（条件2）";
        }
        if (!snap.landHasEffects) {
            return "领地[" + land + "]未为玩家添加效果增益（条件3后半）";
        }
        return null;
    }

    /** 上次门卫日志的状态指纹——状态无变化不打日志（用户定调：无变化就闭嘴） */
    private final Map<UUID, String> lastGateLogState = new HashMap<>();

    /** 快照日志去重：玩家+领地 → 上次快照内容指纹，内容不变不打日志 */
    private final Map<String, String> lastSnapLogState = new HashMap<>();

    /** 状态变化才打门卫日志：stateKey 与上次一致 → 静默（玩家站领地里效果高频变动，
     *  旧 30 秒节流仍会周期性冒日志；改为状态指纹比对，真无变化一条不打） */
    private void logGateIfChanged(Player p, String stateKey, String msg) {
        if (p == null) return;
        UUID uid = p.getUniqueId();
        if (stateKey.equals(lastGateLogState.get(uid))) return;   // 状态无变化 → 闭嘴
        lastGateLogState.put(uid, stateKey);
        plugin.getLogger().info(msg);
    }

    /** 快照日志去重：snapshotKey = "uid|landName|hadAllPotions|hadAllEffects|cleanOnEnter|landHasEffects"，
     *  与上次一致 → 不打日志（玩家反复进出领地时内容不变就不刷屏） */
    private void logSnapshotIfChanged(UUID uid, Player p, String landName, EnterSnapshot snap) {
        String key = uid + "|" + landName + "|" + snap.hadAllPotions + "|"
                + snap.hadAllEffects + "|" + snap.cleanOnEnter + "|" + snap.landHasEffects;
        if (key.equals(lastSnapLogState.get(uid + "|" + landName))) return;  // 内容不变 → 闭嘴
        lastSnapLogState.put(uid + "|" + landName, key);
        plugin.getLogger().info("[成就防作弊] 领地进入快照 玩家=" + (p == null ? uid : p.getName())
                + " 领地=" + landName
                + " 进入前已有[狂乱的鸡尾酒]=" + snap.hadAllPotions
                + " 进入前已有[为什么会变成这样？]=" + snap.hadAllEffects
                + " 进入时干净=" + snap.cleanOnEnter
                + " 领地添加效果=" + snap.landHasEffects
                + "（三条件全满足才允许吊销）");
    }

    /**
     * ★ 2026-12-02 续3：两分支验证——玩家身上带了效果时：
     *   分支A：效果不带插件标记 = 玩家自己喝的药水/信标给的 → 放行，
     *         绝不参与成就撤销判定（取交集时天然排除）；
     *   分支B：效果带插件标记且实际生效 = 插件给的 → 拦截，唯一可触发成就撤销的来源。
     *   依据（用户原话）：玩家自己喝药或者用信标绝对不可能拿到插件给的标记
     *   ——标记只由插件贴出，是插件来源的可靠判据。
     *
     * @return 分支B 全集（插件给且实际生效的效果 ID）；玩家无任何插件给的效果 → 空集（分支A 放行）
     */
    private Set<String> branchPluginGivenLive(Player p, Set<String> marked) {
        Set<String> active = new HashSet<>();
        for (PotionEffect eff : p.getActivePotionEffects()) {
            active.add(normalizeEffectId(eff.getType()));
        }
        // 已被自然到期/喝牛奶清掉的标记不参与判定
        Set<String> live = new HashSet<>();
        for (String m : marked) {
            if (active.contains(m)) live.add(m);
        }
        return live;
    }

    private final Main plugin;

    /** 插件给出去的效果标记：玩家 UUID → 本插件施加过的效果类型名（小写英文 ID） */
    private final Map<UUID, Set<String>> pluginMarked = new HashMap<>();

    /** 每个玩家的判定冷却：同一玩家 1 秒内最多判一次，防抖 */
    private final Map<UUID, Long> lastCheckTs = new HashMap<>();

    private static final long CHECK_COOLDOWN_MS = 1000L;

    public AchievementEffectGuard(Main plugin) {
        this.plugin = plugin;
        // ★ 2026-12-02 续：handCompleted 落盘文件（重启后豁免不丢）
        this.handCompletedFile = new File(plugin.getDataFolder(), "handCompleted.txt");
        loadHandCompleted();
        // ★ 第123批再续12：用户定调——进场读一次成就：已有（手打过）→ 跳过；
        //   若无 → 保持现状高频无条件清理。玩家在 PVP 场地穿插件服装，进场前没
        //   拿过的受管控成就，高频定时器「MC 给一次就撤一次」；进场前已拿过的
        //   成就（老玩家手打过）永久不碰。不脱装备、不丢弃。
        startHighFrequencyRevokeTimer();
        // ★ 2026-12-12 预缓存所有 advancement——sky's_the_limit 含撇号，
        //   NamespacedKey 解析失败，Bukkit.getAdvancement 返回 null。
        //   事件缓存（advCache）只在事件触发时填充，玩家成就来自插件加载
        //   之前时缓存为空 → resolveAdvancement 返回 null → revokeAll 直接
        //   return → 成就无法吊销。启动时预缓存所有 advancement 彻底解决。
        Bukkit.getScheduler().runTaskLater(plugin, this::preCacheAllAdvancements, 40L);
    }

    /**
     * ★ 2026-12-12 预缓存所有 advancement——启动时遍历 NMS 内部注册表，
     *   把全部 Advancement 对象按 key 缓存到 advCache。
     *
     * <p>解决 sky's_the_limit 含撇号导致 NamespacedKey 解析失败的问题：
     * Bukkit.getAdvancement(NamespacedKey) 无法构造含撇号的 key → 返回 null →
     * resolveAdvancement 返回 null → revokeAll 直接 return → 成就无法吊销。
     * 预缓存后 resolveAdvancement 永远从缓存命中，不再依赖 NamespacedKey。</p>
     *
     * <p>反射路径：CraftServer.server → MinecraftServer.advancementManager
     *   → ServerAdvancementManager.advancements (Map<ResourceLocation, Advancement>)</p>
     */
    /**
     * ★ 2026-12-12 暴力查找 advancement 注册表——递归遍历对象图，不依赖任何字段名。
     *
     * <p>Paper 26.2 对象层级：CraftServer.console → MinecraftServer.advancementManager
     *   → ServerAdvancementManager.advancements (Map)。旧版只遍历 2 层找不到，
     *   改为递归遍历（最多 5 层深度），找到任何 Map 且 key 含 "minecraft:" 前缀
     *   且值类名含 "advancement" → 就是注册表。</p>
     */
    private Map<?, ?> findAdvancementRegistry() {
        try {
            Object craftServer = Bukkit.getServer();
            Map<?, ?> result = recursiveFindAdvancementMap(craftServer, 0, new java.util.HashSet<>());
            if (result != null) {
                plugin.getLogger().info("[成就防作弊] 找到 advancement 注册表: 类型=" + result.getClass().getName());
            }
            return result;
        } catch (Throwable t) {
            plugin.getLogger().warning("[成就防作弊] findAdvancementRegistry 异常: " + t);
        }
        return null;
    }

    /** 递归遍历对象图查找 advancement Map */
    private Map<?, ?> recursiveFindAdvancementMap(Object obj, int depth, java.util.Set<Object> visited) {
        if (obj == null || depth > 5 || visited.contains(obj)) return null;
        visited.add(obj);
        try {
            Class<?> clazz = obj.getClass();
            while (clazz != null) {
                for (java.lang.reflect.Field f : clazz.getDeclaredFields()) {
                    try {
                        f.setAccessible(true);
                        Object val = f.get(obj);
                        if (val == null) continue;
                        if (val instanceof Map) {
                            Map<?, ?> map = (Map<?, ?>) val;
                            for (Object k : map.keySet()) {
                                if (k != null && k.toString().startsWith("minecraft:")) {
                                    for (Object v : map.values()) {
                                        if (v != null && v.getClass().getName().toLowerCase().contains("advancement")) {
                                            plugin.getLogger().info("[成就防作弊] 递归找到 advancement 注册表: "
                                                    + clazz.getName() + "." + f.getName()
                                                    + " 深度=" + depth + " key样本=" + k);
                                            return map;
                                        }
                                    }
                                }
                            }
                        }
                        // 递归深入
                        Map<?, ?> found = recursiveFindAdvancementMap(val, depth + 1, visited);
                        if (found != null) return found;
                    } catch (Throwable t) {}
                }
                clazz = clazz.getSuperclass();
            }
        } catch (Throwable t) {}
        return null;
    }

    private void preCacheAllAdvancements() {
        Map<?, ?> advMap = findAdvancementRegistry();
        if (advMap == null) {
            plugin.getLogger().warning("[成就防作弊] 预缓存: findAdvancementRegistry 返回 null——暴力遍历未找到含 minecraft: key 的 Map");
            return;
        }
        int count = 0;
        // ★ 诊断：打印含 sky/limit 的 key
        for (Map.Entry<?, ?> entry : advMap.entrySet()) {
            Object keyObj = entry.getKey();
            if (keyObj != null) {
                String ks = keyObj.toString().toLowerCase();
                if (ks.contains("sky") || ks.contains("limit") || ks.contains("elytra")) {
                    plugin.getLogger().info("[成就防作弊][诊断] 预缓存中含sky/limit/elytra的key: " + keyObj.toString()
                            + " class=" + keyObj.getClass().getName()
                            + " valClass=" + (entry.getValue() != null ? entry.getValue().getClass().getName() : "null"));
                }
            }
        }
        for (Map.Entry<?, ?> entry : advMap.entrySet()) {
            Object keyObj = entry.getKey();
            Object valObj = entry.getValue();
            if (keyObj == null) continue;
            try {
                String keyStr = keyObj.toString();
                String plain = keyStr.startsWith("minecraft:") ? keyStr.substring("minecraft:".length()) : keyStr;
                Advancement bukkitAdv = null;
                if (valObj instanceof Advancement) {
                    bukkitAdv = (Advancement) valObj;
                } else {
                    // ★ NMS Advancement——包装成 Bukkit CraftAdvancement
                    bukkitAdv = wrapNmsToBukkitAdvancement(valObj);
                }
                if (bukkitAdv != null) {
                    advCache.put(plain, bukkitAdv);
                    count++;
                }
            } catch (Throwable t) {
                // 跳过单条
            }
        }
        plugin.getLogger().info("[成就防作弊] 预缓存完成: 共缓存 " + count + " 个成就");
        if (count == 0) {
            plugin.getLogger().warning("[成就防作弊] 预缓存: 0 个成就被缓存");
        }
    }

    /** 启动时加载 handCompleted.txt（每行 "uuid:advKey"；坏行跳过） */
    private void loadHandCompleted() {
        if (handCompletedFile == null || !handCompletedFile.exists()) return;
        try {
            int loaded = 0;
            try (java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(
                            new java.io.FileInputStream(handCompletedFile),
                            java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    String t = line.trim();
                    if (t.isEmpty() || t.length() < 2 || t.indexOf(':') < 0) continue;
                    if (handCompleted.add(t)) loaded++;
                }
            }
            if (loaded > 0) {
                plugin.getLogger().info("[成就防作弊] 已加载手打完成豁免记录 " + loaded
                        + " 条（跨重启永久豁免）");
            }
        } catch (Throwable t) {
            plugin.getLogger().warning("[成就防作弊] handCompleted.txt 加载失败: " + t);
        }
    }

    /** ★ 落盘一条手打完成豁免（uuid:plainKey） */
    private void saveHandCompleted(String entry) {
        if (handCompletedFile == null) return;
        try (java.io.BufferedWriter bw = new java.io.BufferedWriter(
                new java.io.OutputStreamWriter(
                        new java.io.FileOutputStream(handCompletedFile, true),
                        java.nio.charset.StandardCharsets.UTF_8))) {
            bw.write(entry);
            bw.newLine();
        } catch (Throwable t) {
            plugin.getLogger().warning("[成就防作弊] handCompleted.txt 写入失败: " + t);
        }
    }

    /**
     * ★ 第123批再续11：高频撤销定时器（每秒 1 次，20 tick）。
     *
     * <p>用户定调原文：「玩家穿了装备直接打。成就后台默默撤销。不能脱装备、不能丢弃。
     * 不然玩家体验就很差。穿了装备因为防作弊插件会给他脱了，不穿装备，PVP 没法打。
     * 别人都有就你没有。因此我的思路是挂高频定时器一直撤销。玩家在 pvp 场地内、穿着插件
     * 给的服装，只要没获得成就，高频定时器，MC 给他一次，插件就给他撤销一次。直到玩家
     * 独立完成一次，获得了这个成就，插件在不监管」。</p>
     *
     * <p>为什么需要它：生产存档实锤 revoke() 只改内存不调 save()，且原版同 tick 重授
     * （玩家身上还穿插件装备 → 库存变更 → criterion 重新 awarded → done 重新 true →
     * 写盘）。事件路径（grant/done）的三连重撤只能压当场，退出重进后存档里 done 仍是
     * true。定时器是最终兜底：只要玩家还穿着插件装备站在 PVP 世界，每秒钟都会再撤一次，
     * 存档里永远写不进 done=true（或写完下一秒又被撤掉重算）。</p>
     *
     * <p>★ 第123批再续12 监管口径（用户定调「进场读一次成就，已有→跳过，若无→
     * 高频无条件清理」）：进 PVP 竞技场时读一次 5 条受管控成就，进场前已 done 的
     * （老玩家手打过）记入进场快照 pvpPreExisting、永久不碰；进场前未 done 的
     * （插件给的）由高频定时器「MC 给一次就撤一次」。离开 PVP 世界清空快照。</p>
     *
     * <p>★ 第124批续6 无条件撤销口径（用户定调）：
     * 「撤销无条件撤销，只要玩家没有达成。不管是插件发的，玩家捡的。
     * 只要含 pvp 标记，且这名玩家加入竞技场之前（不论公开、私人）没有这个成就，
     * 就对着他挂高频定时器，每秒撤销成就。」
     * 监管前提只剩「有进场快照」：快照在就一直每秒撤，不再要求穿插件装备、
     * 不再区分装备来源（发的/捡的/手穿的都撤）。</p>
     */
    private void startHighFrequencyRevokeTimer() {
        Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p == null || !p.isOnline()) continue;
                try {
                    tickPlayer(p);
                } catch (Throwable t) {
                    // 单个玩家判定异常不影响其他玩家
                    plugin.getLogger().warning("[成就防作弊] 定时器判定异常 玩家="
                            + p.getName() + " 异常=" + t);
                }
            }
        }, 20L, 20L);
    }

    /**
     * 定时器单玩家判定（★ 第124批续6 无条件撤销）：
     *
     * <p>用户定调：「撤销无条件撤销，只要玩家没有达成。不管是插件发的，玩家捡的。
     * 只要含 pvp 标记，且这名玩家加入竞技场之前（不论公开、私人）没有这个成就，
     * 就对着他挂高频定时器，每秒撤销成就。」</p>
     *
     * <p>判定基准只剩一条：<b>加入竞技场时读一次受管控成就（5 条），done=true 的记入
     * 进场快照 pvpPreExisting 永久跳过（手打过的）；done=false 的由高频定时器每秒
     * 无条件撤销</b>——不再要求「穿插件装备」（玩家捡的/手动穿的都覆盖），不再要求
     * 「当前在 PVP 世界」（快照在就一直监管，直到玩家手打达成或离开竞技场清快照）。
     * 药水 2 条与装备 3 条同口径：进场前没有的，一律高频清。</p>
     */
    private void tickPlayer(Player p) {
        UUID uid = p.getUniqueId();
        // ★ 2026-12-03：PVP 与领地两条路径独立判定，互不干扰
        // ===== PVP 路径 =====
        if (pvpPreExisting.containsKey(uid)) {
            if (!isPVPWorld(p)) {
                // ★ 2026-12-09 修复成就作弊：离场前先撤销进场后获得的成就（快照里没有的），
                //   再清快照。否则玩家穿装备→退出→重进时，新快照包含上一局残留的装备成就，
                //   定时器永远不撤销 → 装备加成成就永久保留。
                Set<String> preExisting = pvpPreExisting.get(uid);
                if (preExisting != null) {
                    for (String key : allGuardedKeys()) {
                        if (preExisting.contains(key)) continue;
                        revokeAll(p, key, "离场撤销：进场前未获得的成就（防退出重进快照污染）");
                    }
                }
                inPvpWorld.remove(uid);
                pvpPreExisting.remove(uid);
            } else {
                Set<String> preExisting = pvpPreExisting.get(uid);
                if (preExisting != null) {
                    for (String key : allGuardedKeys()) {
                        if (preExisting.contains(key)) continue;
                        revokeAll(p, key, "高频定时器撤销：进场前未获得的成就（插件发的/捡的/手穿的装备或药水触发的都撤）");
                    }
                }
            }
        }
        // ===== 领地路径（2026-12-03 续8 新口径） =====
        //   进场前已获得（快照有键=手打）→ 跳过；进场前未获得 + 身上有插件标记效果
        //   → 无条件管辖（done=true 也撤——插件给的完成瞬间；done=false 也撤——
        //   条目写丢/重授）。不再查历史豁免表（获得过一次就再也不撤销的 bug 元凶）。
        if (landPreExisting.containsKey(uid)) {
            String land = playerCurrentLand.get(uid);
            if (land == null || !hasPluginMarkedEffects(p)) {
                // 不在领地或身上无插件效果 → 清快照停止监管
                landPreExisting.remove(uid);
            } else {
                Set<String> preExisting = landPreExisting.get(uid);
                if (preExisting != null) {
                    for (String key : List.of(ADV_KEY_ALL_POTIONS, ADV_KEY_ALL_EFFECTS)) {
                        if (preExisting.contains(key)) continue;      // 进场前已有（手打过）→ 不碰
                        revokeAll(p, key, "领地高频定时器撤销：进入领地前未获得的成就（插件给药水效果触发的都撤）");
                    }
                }
            }
        }
    }

    /** 全部受管控成就 key（药水 2 + 装备 3），快照与高频清理共用 */
    private List<String> allGuardedKeys() {
        List<String> all = new java.util.ArrayList<>(ARMOR_ADV_KEYS);
        all.add(ADV_KEY_ALL_POTIONS);
        all.add(ADV_KEY_ALL_EFFECTS);
        return all;
    }

    /** 成就是否已 done（定时器用，容忍 null） */
    private boolean isDone(Player p, String advKey) {
        Advancement adv = resolveAdvancement(advKey);
        if (adv == null) return false;
        AdvancementProgress prog = p.getAdvancementProgress(adv);
        return prog != null && prog.isDone();
    }

    /**
     * ★ 第124批续2：isDone 诊断版（仅快照路径调用）。
     * 生产实锤：老玩家手打成就 isDone 返回 false 致快照为空，需区分
     * 「resolveAdvancement 解析失败」与「进度真的未完成」。
     */
    private boolean isDoneDiag(Player p, String advKey) {
        Advancement adv = resolveAdvancement(advKey);
        if (adv == null) {
            plugin.getLogger().warning("[成就防作弊][诊断] resolveAdvancement 返回 null! key=" + advKey
                    + " 玩家=" + p.getName() + " → 快照无法收录该成就");
            return false;
        }
        AdvancementProgress prog = p.getAdvancementProgress(adv);
        if (prog == null) {
            plugin.getLogger().warning("[成就防作弊][诊断] getAdvancementProgress 返回 null! key=" + advKey
                    + " 玩家=" + p.getName());
            return false;
        }
        boolean done = prog.isDone();
        if (!done) {
            plugin.getLogger().info("[成就防作弊][诊断] isDone=false key=" + advKey
                    + " 玩家=" + p.getName()
                    + " 已授criterion=" + prog.getAwardedCriteria()
                    + " 剩余criterion=" + prog.getRemainingCriteria()
                    + "（advancement 对象=" + adv.getKey() + "）");
        }
        return done;
    }

    // ==================== 标记接口（供 AreaProtection 调用） ====================

    /**
     * 登记「这些效果是插件给的」。
     *
     * @param types 本插件刚刚施加成功的效果类型
     */
    public void markPluginEffects(UUID uid, List<PotionEffectType> types) {
        if (uid == null || types == null || types.isEmpty()) return;
        Set<String> set = pluginMarked.computeIfAbsent(uid, k -> new HashSet<>());
        for (PotionEffectType t : types) {
            if (t == null) continue;
            set.add(normalizeEffectId(t));
        }
    }

    /**
     * 清掉某玩家的插件效果标记（离开领地 / 插件不再持有该效果时调用）。
     *
     * @param keepStillApplied 仍由插件持有的效果，保留标记；其余标记删除
     */
    public void clearPluginEffects(UUID uid, Set<PotionEffectType> keepStillApplied) {
        if (uid == null) return;
        Set<String> keep = new HashSet<>();
        if (keepStillApplied != null) {
            for (PotionEffectType t : keepStillApplied) {
                if (t != null) keep.add(normalizeEffectId(t));
            }
        }
        Set<String> cur = pluginMarked.get(uid);
        if (cur == null) return;
        cur.retainAll(keep);
        if (cur.isEmpty()) pluginMarked.remove(uid);
    }

    /** 玩家退出时彻底清账 */
    public void forgetPlayer(UUID uid) {
        if (uid == null) return;
        pluginMarked.remove(uid);
        // revokedLogged 是 Set<String>（UUID:advKey），前缀清理
        for (java.util.Iterator<String> it = revokedLogged.iterator(); it.hasNext(); ) {
            if (it.next().startsWith(uid + ":")) it.remove();
        }
        lastCheckTs.remove(uid);
        lastGateLogState.remove(uid);   // ★ 2026-12-02 续6：门卫日志状态指纹随退出清理
        lastSnapLogState.keySet().removeIf(k -> k.startsWith(uid + "|"));  // ★ 快照日志去重表随退出清理
        for (java.util.Iterator<String> it = armorRevokeCooldown.iterator(); it.hasNext(); ) {
            if (it.next().startsWith(uid + ":")) it.remove();
        }
        // ★ 2026-12-02：handCompleted 不清——玩家手打完成的成就要跨会话永久豁免。
        //   旧实现退出即清 → 重进后 onJoin checkAndRevoke 见到残留插件效果又撤（50% 复发实锤）。
        // ★ 第123批再续12：离场清掉进场快照与在场所标记（避免离线残留影响下次进场）
        pvpPreExisting.remove(uid);
        inPvpWorld.remove(uid);
        // ★ 2026-12-02 续2：退出即离开领地（清「当前身处领地」；enterSnapshots 随
        //   玩家退出清空，下次进入重新捕获快照）
        playerCurrentLand.remove(uid);
        enterSnapshots.remove(uid);
        landPreExisting.remove(uid);   // ★ 2026-12-03：领地进场快照随退出清理
    }

    /** 该玩家当前是否还带着插件给的效果（诊断用） */
    public boolean hasPluginMarkedEffects(Player p) {
        if (p == null) return false;
        Set<String> marked = pluginMarked.get(p.getUniqueId());
        if (marked == null || marked.isEmpty()) return false;
        for (PotionEffect eff : p.getActivePotionEffects()) {
            if (marked.contains(normalizeEffectId(eff.getType()))) return true;
        }
        return false;
    }

    // ==================== 事件监听 ====================

    /**
     * 每次效果变化都复核一遍。
     *
     * <p>用 LOWEST 优先级 + {@code ignoreCancelled = false}：即便别的插件把事件取消了
     * （等于说效果最终会被加上），我们也已经先记录并撤销了。</p>
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    public void onPotionEffectChange(EntityPotionEffectEvent event) {
        if (!(event.getEntity() instanceof Player)) return;
        Player p = (Player) event.getEntity();

        // 插件自己施加的：立刻打标记（与 AreaProtection 的登记互为兜底）
        if (event.getCause() == EntityPotionEffectEvent.Cause.PLUGIN
                && event.getAction() != EntityPotionEffectEvent.Action.CLEARED
                && event.getAction() != EntityPotionEffectEvent.Action.REMOVED) {
            PotionEffectType type = event.getModifiedType();
            if (type != null) {
                markPluginEffects(p.getUniqueId(), Collections.singletonList(type));
            }
        }

        // 效果被移除/清除时，同步把标记里已经不生效的项剔掉
        if (event.getAction() == EntityPotionEffectEvent.Action.CLEARED) {
            pluginMarked.remove(p.getUniqueId());
        } else if (event.getAction() == EntityPotionEffectEvent.Action.REMOVED) {
            Set<String> marked = pluginMarked.get(p.getUniqueId());
            if (marked != null && event.getModifiedType() != null) {
                marked.remove(normalizeEffectId(event.getModifiedType()));
                if (marked.isEmpty()) pluginMarked.remove(p.getUniqueId());
            }
        }

        scheduleCheck(p);
    }

    /**
     * criterion 授予时的防御性处理（第123批再续2：尽力撤销，不依赖取消语义）。
     *
     * <p>★ Paper 实证（生产日志 19:20:27）：grant 事件即使 setCancelled(true)，
     * 原版仍会继续推进 → 同秒 Done 派发 + System chat 播报。刷屏压制主战场在
     * {@link #onAdvancementDone}（清空 event.message）；这里只做不依赖取消语义的
     * 防御性撤销尝试：</p>
     * <ul>
     *   <li>药水线：效果标记在册 → revokeAll 尝试撤整条；</li>
     *   <li>装备线：PVP世界+穿插件装备 → 冷却内 revokeAll 尝试撤整条。</li>
     * </ul>
     *
     * <p>★ 第123批再续9（生产存档实锤）：revokeAll 的 isDone 判在 grant 阶段会拦住
     * 撤销（grant 时进度未 done 是常态），导致原版继续推进 → Done 派发 → 撤销后
     * 玩家身上还穿着插件装备 → 原版 inventory 变更立即重新授予 criterion → done
     * 重新变 true（存档文件 iron_chestplate 时间戳与撤销同秒即实锤）。修复：grant
     * 阶段不走 revokeAll（带 isDone 判），直接 revokeCriteria 撤当前 criterion
     * （不做 isDone 判），并延迟 1 tick 再撤一次覆盖原版异步重授。</p>
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onAdvancementCriterionGrant(PlayerAdvancementCriterionGrantEvent event) {
        Advancement adv = event.getAdvancement();
        if (adv == null || adv.getKey() == null) return;
        String key = adv.getKey().toString();   // 形如 nether/all_potions
        // ★ 2026-12-12 缓存 Advancement 对象（sky's_the_limit 含撇号，Bukkit.getAdvancement 解析失败）
        String plainKey = key.startsWith("minecraft:") ? key.substring("minecraft:".length()) : key;
        advCache.put(plainKey, adv);
        Player p = event.getPlayer();
        if (p == null || !p.isOnline()) return;

        // ★ 诊断：确认事件触发（尤其 sky's_the_limit）
        if (isGuardedArmorAdvancement(key)) {
            plugin.getLogger().info("[成就防作弊][诊断] onAdvancementCriterionGrant 触发 key=" + plainKey
                    + " 玩家=" + p.getName() + " criterion=" + event.getCriterion() + " 缓存已put");
        }

        // ① 药水类两条（原有）：在领地 + 快照没有（进场前未获得）+ 身上有插件标记
        //   效果 → 撤（2026-12-03 续8 新口径：插件给的无条件撤销，不查历史豁免表）。
        if (isGuardedAdvancement(key)) {
            // ★ 2026-12-03：领地快照模式（PVP 同款）——进入领地前未获得 → 撤
            Set<String> landPre = landPreExisting.get(p.getUniqueId());
            if (landPre == null) return;   // 不在领地 → 不撤
            if (landPre.contains(plainKey)) return;   // 进场前已有（手打过）→ 不撤
            if (hasPluginMarkedEffects(p)) {
                revokeAll(p, key, "criterion 授予时检测到插件来源效果（领地快照：进场前未获得）");
                revokeCriterionNow(p, key, event.getCriterion(), "grant 阶段直接撤当前 criterion");
            }
            return;
        }
        // ② 装备类三条（第123批新增）：有进场快照且快照没有该成就 → 撤
        //   ★ 第124批续6 无条件撤销口径：不再要求「PVP 世界 + 穿插件装备」——
        //     玩家手动穿脱插件装备一次、或在场内捡一套插件装备穿，只要进场前
        //     没达成过该成就，grant 阶段照样撤（定时器每秒兜底，grant 只是压当场）。
        if (isGuardedArmorAdvancement(key)) {
            // ★ grant 路径尊重「进场快照」——老玩家手打过的成就
            //   （进场时 done=true 已记入 pvpPreExisting）绝不撤。
            //   快照未建（插件重启/事件先于定时器）→ 现场补建一次，保证手打成就不被误撤。
            if (!pvpPreExisting.containsKey(p.getUniqueId())) {
                ensurePvpSnapshot(p);
            }
            // ★ 事件 key 带 minecraft: 前缀，快照存短 key，
            //   contains 前必须归一化——否则永远不命中，快照检查形同虚设，
            //   老玩家手打成就被误撤（生产 20:51/21:39 实锤）。
            if (pvpPreExisting.getOrDefault(p.getUniqueId(), java.util.Collections.emptySet()).contains(plainKey)) {
                return;
            }
            // ★ 同成就 60 秒冷却：grant 高频（每次护甲变动都派发），
            //   冷却内同玩家同成就不再处理，防日志/消息连刷。
            //   ★ 第123批再续9 修正：冷却只压日志/消息，撤销动作每次都做——
            //     原版会在撤销后同 tick 重授（玩家还穿插件装备），冷却内不撤
            //     会导致 criterion 重新变 awarded → done 重新 true（假吊销实锤）。
            boolean inCooldown = !armorRevokeCooldown.add(p.getUniqueId() + ":" + key);
            if (!inCooldown) {
                // ★ 墙钟：tick 快慢不干涉 60 秒冷却（holder 数组绕开 lambda 自引用 DA 限制）
                final BukkitTask[] cdBox = new BukkitTask[1];
                cdBox[0] = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
                    armorRevokeCooldown.remove(p.getUniqueId() + ":" + key);
                    cdBox[0].cancel();
                }, 20L, 20L);
            }
            // ★ 第124批续3：grant 路径不再走 revokeAll（其 isDone 拦截已失效）——
            //   生产存档实锤：上一轮撤销链把 obtain_armor 的 criteria 撤空后，
            //   原版写盘时把 done=false 的空条目整个丢弃，成就从存档消失。
            //   条目消失 → isDone 永远 false → revokeAll 的 isDone 拦截形同虚设 →
            //   装备一发放 Done 事件无条件 suppressAndRevoke → 手打成就永远回不来
            //   （玩家进度面板显示完成、服务端读空 的恶性循环实锤）。
            //   修复：grant 阶段只撤当前 criterion（与 Done 路径 revokeCriterionNow
            //   同语义，不做 isDone 判）——插件装备给一次 criterion 就 award 一次、
            //   撤一次；手打成就的 criterion 早已 awarded 且不在装备触发链上，
            //   revokeCriteria 对不存在的 criterion 无害返回 false，天然免疫。
            revokeCriterionNow(p, key, event.getCriterion(), "grant 阶段直接撤当前 criterion（跳过 revokeAll 的 isDone 拦截——存档条目已被上一轮撤销链清空，isDone 恒 false 失效）");
        }
    }

    /**
     * grant 阶段直接撤销当前 criterion（不做 isDone 判——grant 时进度未 done 是常态）。
     * 撤销后延迟 1/2/3 tick 三连重撤，覆盖原版 inventory 变更触发的异步重授窗口
     *（生产实锤：撤销同 tick 原版即重授，单次延迟 1 tick 仍漏）。
     *
     * <p>★ 第124批续10：日志节流——grant 高频触发（穿脱一次装备 4 criterion ×
     * 每秒多次），旧实现每次 grant 都打日志 → 生产刷屏实锤（Theer305 残骸裹身
     * 18:22:35-18:22:47 每秒十几条）。日志走 revokedLogged 集合（UUID:advKey
     * 维度，随玩家退出清理），同一玩家同一成就只打一条；撤销动作不节流。</p>
     */
    private void revokeCriterionNow(Player p, String advKey, String criterion, String reason) {
        if (criterion == null || criterion.isEmpty()) return;
        Advancement adv = resolveAdvancement(advKey);
        if (adv == null) return;
        AdvancementProgress progress = p.getAdvancementProgress(adv);
        if (progress == null) return;
        // grant 阶段 criterion 可能刚被授予（awarded）或仍是 remaining——
        // 两种情况都撤：awarded 的 revoke 掉，remaining 的 revoke 也无害（返回 false）
        boolean revoked = progress.revokeCriteria(criterion);
        if (revoked && revokedLogged.add(p.getUniqueId() + ":" + advKey)) {
            // ★ 第124批续10：日志节流——grant 高频触发（穿脱一次装备 4 criterion
            //   × 每秒多次），旧实现每次 grant 都打日志 → 生产刷屏实锤
            //   （Theer305 残骸裹身 18:22:35-18:22:47 每秒十几条）。
            //   同一玩家同一成就只打一条；撤销动作不节流（防同 tick 重授）。
            plugin.getLogger().warning("[成就防作弊] grant 阶段直接撤销 criterion=" + criterion
                    + " 成就=" + advKey + " 玩家=" + p.getName() + " 原因=" + reason
                    + "（同玩家同成就只打一条，撤销动作不节流）");
        }
        // 延迟 1/2/3 tick 三连重撤：原版可能在同 tick 或随后几 tick 的 inventory
        // 变更里重新授予（玩家身上还穿插件装备），单次重撤仍漏。重撤不打日志（防刷屏）。
        for (long delay : new long[]{1L, 2L, 3L}) {
            final String crit = criterion;
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (p == null || !p.isOnline()) return;
                AdvancementProgress prog2 = p.getAdvancementProgress(adv);
                if (prog2 == null) return;
                prog2.revokeCriteria(crit);
            }, delay);
        }
    }

    /**
     * Done 事件：压制左下角「完成了挑战 [残骸裹身]」类刷屏（第123批再续4 用户定调）。
     *
     * <p>★ 为什么以压制为主线：撤销链在 Paper 上不可靠——grant 事件 setCancelled
     * 不生效（生产日志实锤）、revokeCriteria 后玩家成绩面板仍显示已完成（用户截图
     * 实锤）。用户定调「回滚最开始刷屏的那个办法：通过插件压制住左下角的
     * 完成了挑战[残骸裹身]这类刷屏的信息」。本处理器做两件事：</p>
     * <ul>
     *   <li>受管控 5 条命中作弊条件时：清空 message（System chat 与 toast 文本
     *     同源，清空即压制左下角播报），并尽力 revokeAll 撤销（成功更好，
     *     不成功也不刷屏）；</li>
     *   <li>未命中条件（玩家手打）时：message 原样放行，不压制正常成就播报。</li>
     * </ul>
     *
     * <p>只撤受管控的 5 条（药水 2 + 装备 3）；其它成就（瞄准目标等）一律不碰。</p>
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onAdvancementDone(PlayerAdvancementDoneEvent event) {
        Advancement adv = event.getAdvancement();
        // ★ 诊断：确认事件触发（最顶部，不依赖任何前置条件）
        plugin.getLogger().info("[成就防作弊][诊断] onAdvancementDone 事件触发 adv=" + (adv == null ? "null" : adv.getClass().getName()) + " key=" + (adv != null && adv.getKey() != null ? adv.getKey().toString() : "null"));
        if (adv == null || adv.getKey() == null) return;
        String key = adv.getKey().toString();
        // ★ 2026-12-12 缓存 Advancement 对象
        String plainKey = key.startsWith("minecraft:") ? key.substring("minecraft:".length()) : key;
        advCache.put(plainKey, adv);
        Player p = event.getPlayer();
        if (p == null || !p.isOnline()) return;

        // ★ 诊断：确认事件触发（尤其 sky's_the_limit）
        if (isGuardedArmorAdvancement(key)) {
            plugin.getLogger().info("[成就防作弊][诊断] onAdvancementDone 触发 key=" + plainKey
                    + " 玩家=" + p.getName() + " 缓存已put");
        }

        // ★ 第123批再续12：Done 事件只压播报+尽力撤销，不再做「手打完成」标记——
        //   监管口径已改为「进场快照」（见 tickPlayer）：进竞技场时读一次成就，
        //   已有→跳过，没有→高频无条件清。进场前已拿的成就即便此刻又 Done，
        //   高频定时器也不会碰（不在快照清理范围）。

        // 药水类两条（2026-12-03 续8 用户新口径）：
        //   「已达成的跳过，未达成/插件给的全部无条件管辖。成就必须手打，
        //    插件给的无条件撤销」——判定 = 当前状态，不查历史豁免表：
        //   在领地 + 快照没有（进场前未获得）+ 身上有插件标记效果（分支B）
        //     → 压制播报 + 无条件撤销（done=true 也撤——插件给的完成瞬间）；
        //   快照有（进场前已获得=手打）/ 无插件标记效果（自己喝药凑的）/ 不在领地
        //     → 播报放行，成就保留（已达成跳过）。
        if (isGuardedAdvancement(key)) {
            Set<String> preExisting = landPreExisting.get(p.getUniqueId());
            if (preExisting != null && !preExisting.contains(plainKey) && hasPluginMarkedEffects(p)) {
                suppressAndRevoke(event, p, key, "领地成就完成：进入领地前未获得，插件给的效果凑成成就");
            }
            return;
        }
        // 装备类三条：有进场快照且快照没有该成就 → 压制播报 + 尽力撤销（60秒冷却防抖）
        //   ★ 第124批续6 无条件撤销口径：不再要求「PVP 世界 + 穿插件装备」。
        if (isGuardedArmorAdvancement(key)) {
            // ★ Done 路径同样尊重「进场快照」——老玩家手打过的成就
            //   （进场时已记入 pvpPreExisting）绝不撤。原实现漏查快照，
            //   老玩家穿插件装备触发 Done → suppressAndRevoke 把手打成就误撤。
            //   快照未建（插件重启/事件先于定时器）→ 现场补建一次。
            if (!pvpPreExisting.containsKey(p.getUniqueId())) {
                ensurePvpSnapshot(p);
            }
            // ★ 同 grant 路径，事件 key 带前缀，快照存短 key，
            //   contains 前先归一化，否则老玩家手打成就必被误撤。
            if (pvpPreExisting.getOrDefault(p.getUniqueId(), java.util.Collections.emptySet()).contains(plainKey)) {
                return;
            }
            if (!armorRevokeCooldown.add(p.getUniqueId() + ":" + key)) {
                // 冷却内连公告文本也压制（冷却期间同一成就的 Done 不再重复尝试撤销，
                // 但播报仍要压住，否则冷却内每条 criterion 满足都会刷一次屏）
                event.message(net.kyori.adventure.text.Component.empty());
                return;
            }
            final BukkitTask[] cdBox2 = new BukkitTask[1];
            cdBox2[0] = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
                armorRevokeCooldown.remove(p.getUniqueId() + ":" + key);
                cdBox2[0].cancel();
            }, 20L, 20L); // ★ 墙钟：tick 快慢不干涉 60 秒冷却
            suppressAndRevoke(event, p, key, "无条件撤销：进场前未获得的装备成就（插件发的/捡的/手穿的装备触发的都撤）");
        }
    }

    /**
     * 压制 Done 播报 + 尽力撤销（0 信任模式的执行体）。
     *
     * <p>顺序：先清空 event.message（System chat 播报与 toast 文本同源，清空即压制左下角
     * 「完成了挑战」播报），再 revokeAll 撤 awarded criterion（尽力而为——Paper 对
     * 已完成成就的 revoke 不保证面板即时刷新，但压制已保证玩家眼前不再被刷屏）。
     * 撤销按「先读已获得，有就不管」：revokeAll 内 isDone 判保证只撤已完成的。</p>
     */
    private void suppressAndRevoke(PlayerAdvancementDoneEvent event, Player p,
                                   String key, String reason) {
        // ① 压制播报（System chat + toast 文本同源，清空即不刷屏）
        event.message(net.kyori.adventure.text.Component.empty());
        // ② 尽力撤销（成功更好；不成功也有压制兜底）
        revokeAll(p, key, reason + "（压制播报+尽力撤销）");
        // ③ ★ 第123批再续9：撤销后延迟 1/2/3 tick 三连重撤——生产存档实锤 revoke 后
        //   原版同 tick 重授（玩家身上还穿插件装备），done 重新变 true。单次重撤
        //   仍漏（原版重授可能在 2~3 tick 后），三连覆盖异步重授窗口。
        //   注：再续11 起撤销主战场已交给高频定时器（见 startHighFrequencyRevokeTimer），
        //   这里的三连重撤只压 Done 当场的播报+尽力撤销，不再承担断源职责。
        for (long delay : new long[]{1L, 2L, 3L}) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (p == null || !p.isOnline()) return;
                Advancement adv = resolveAdvancement(key);
                if (adv == null) return;
                AdvancementProgress prog = p.getAdvancementProgress(adv);
                if (prog == null) return;
                for (String crit : new java.util.ArrayList<>(prog.getAwardedCriteria())) {
                    prog.revokeCriteria(crit);
                }
                plugin.getLogger().warning("[成就防作弊] Done 后延迟 " + delay + "tick 重撤 成就=" + key
                        + " 玩家=" + p.getName() + " 原因=" + reason);
            }, delay);
        }
    }

    /** 玩家进服立刻复核一次（防止插件重启期间拿到成就、或上次下线前漏撤） */
    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        // 延后一 tick：刚进服时 effect / advancement 数据可能还没完全同步
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            Player p = event.getPlayer();
            if (p != null && p.isOnline()) {
                checkAndRevoke(p, false);
                checkArmorAndRevokeOnJoin(p); // ★ 第123批：装备成就进服复核
            }
        }, 20L);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        forgetPlayer(event.getPlayer().getUniqueId());
    }

    // ==================== 核心判定 ====================

    /**
     * 排一个下一 tick 的复核任务（同一 tick 内插件可能批量加多个效果，
     * 每次都全量扫描 34 项是浪费）。
     */
    private void scheduleCheck(Player p) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (p != null && p.isOnline()) {
                checkAndRevoke(p, true);
            }
        });
    }

    /**
     * 判定并撤销。
     *
     * @param useCooldown 是否走 1 秒冷却（进服复核不走冷却）
     */
    private void checkAndRevoke(Player p, boolean useCooldown) {
        UUID uid = p.getUniqueId();
        long now = System.currentTimeMillis();
        if (useCooldown) {
            Long last = lastCheckTs.get(uid);
            if (last != null && now - last < CHECK_COOLDOWN_MS) return;
            lastCheckTs.put(uid, now);
        }

        Set<String> marked = pluginMarked.get(uid);
        if (marked == null || marked.isEmpty()) return;   // 分支A：身上没有任何插件给的效果 → 放行，绝不碰成就

        // ★ 2026-12-02 续3：两分支验证（用户定调：玩家自己喝药/用信标绝对不可能
        //   拿到插件给的标记 → 标记即插件来源判据）。分支A（非插件给的效果）已在
        //   取交集时天然排除；这里只处理分支B（插件给且实际生效）。
        Set<String> live = branchPluginGivenLive(p, marked);
        if (live.isEmpty()) {
            pluginMarked.remove(uid);
            return;
        }

        // ★ 2026-12-03 续8 新口径：领地快照模式——进场前未获得（快照无键）
        //   + 身上有插件标记效果（分支B）→ 无条件撤销（done=true 也撤）。
        //   不再查历史豁免表（获得过一次就再也不撤销的 bug 元凶）。
        Set<String> landPre = landPreExisting.get(uid);
        if (landPre == null) return;   // 不在领地 → 不撤销
        for (String key : List.of(ADV_KEY_ALL_POTIONS, ADV_KEY_ALL_EFFECTS)) {
            String plainKey = key.startsWith("minecraft:") ? key.substring("minecraft:".length()) : key;
            if (landPre.contains(plainKey)) continue;   // 进场前已有（手打过）→ 不碰
            revokeAll(p, key, "领地快照撤销：进入领地前未获得，插件给的效果触发（done=true 也撤）");
        }
    }

    /**
     * 撤销一条受管控成就的全部条件（★ 第124批续8：已完成才撤 + 条目写丢修复）。
     *
     * <p>用户定调（第124批续7）：「哪个没完成就撤销哪个」——已完成（达成过）的才撤，
     * 未完成的不碰也不播报。第124批续6 去掉 isDone 拦截后，未完成的成就也被「撤销」
     * 并播报（生产实锤：905 身上只挂 6 个信标效果、从未凑齐 17 种药水，
     * 「汹涌药水」「你是怎么到这里的？」两条从未完成的成就也收到吊销提示；
     * 新玩家测试 5 条全撤）。本版恢复 isDone 拦截。</p>
     *
     * <p>★ isDone 拦截的「条目被写丢」例外（第124批续3 实锤的恶性循环）：
     * 上一轮撤销链把 criteria 撤空后，原版写盘把 done=false 的空条目整个丢弃，
     * 成就条目从存档消失 → isDone 恒 false → 拦截挡住真撤销 → 作弊漏洞。
     * 检测：awarded 空 + remaining 空 + advancement 定义的要求 criterion 非空
     * = 条目被清丢。修复：强制重授予任一 criterion（重建条目）再撤掉，
     * 让写盘路径能正确把 done=false 的非空条目写回存档。</p>
     *
     * <p>★ 手打成就不撤的最终防线在调用方：grant/done/tick 三条路径都先查
     * pvpPreExisting 快照，快照里有（进场前 done=true = 手打过）直接 return，
     * 根本不进本方法。本方法只负责「快照没有 = 插件可撤」的成就。</p>
     */
    private void revokeAll(Player p, String advKey, String reason) {
        Advancement adv = resolveAdvancement(advKey);
        if (adv == null) return;

        AdvancementProgress progress = p.getAdvancementProgress(adv);
        if (progress == null) return;

        // ★ 已完成才撤；未完成的不碰也不播报（续6 去掉本判导致未完成成就被误撤误播报）
        //   例外：条目被上一轮撤销链写丢（awarded+remaining 双空但 advancement 有要求）
        //   时 isDone 恒 false，必须强制重建条目再撤，否则作弊漏洞（续3 实锤）。
        if (!progress.isDone()) {
            boolean awardedEmpty = progress.getAwardedCriteria() == null
                    || progress.getAwardedCriteria().isEmpty();
            boolean remainingEmpty = progress.getRemainingCriteria() == null
                    || progress.getRemainingCriteria().isEmpty();
            if (!(awardedEmpty && remainingEmpty)) {
                return;   // 真未完成（remaining 还有内容）→ 不撤不播报
            }
            // awarded+remaining 双空 = 条目被写丢 → 强制重授予任一 criterion 重建条目
            java.util.Collection<String> defs = adv.getCriteria();
            if (defs == null || defs.isEmpty()) return;   // 无要求 criterion，无法重建
            String anyCrit = defs.iterator().next();
            try {
                progress.awardCriteria(anyCrit);
            } catch (Throwable t) {
                plugin.getLogger().warning("[成就防作弊] 条目写丢修复 awardCriteria 失败 key="
                        + advKey + " crit=" + anyCrit + " 玩家=" + p.getName() + " 异常=" + t);
                return;
            }
            plugin.getLogger().warning("[成就防作弊][诊断] 条目被写丢检测 key=" + advKey
                    + " 玩家=" + p.getName() + " awarded+remaining 双空，已强制重授予 ["
                    + anyCrit + "] 重建条目");
            // 重建后进度对象应已 awarded，走下方正常撤销
            progress = p.getAdvancementProgress(adv);
            if (progress == null) return;
        }

        int revoked = 0;
        // ① 撤已 awarded 的 criterion（让 done 回到 false）
        for (String crit : new java.util.ArrayList<>(progress.getAwardedCriteria())) {
            if (progress.revokeCriteria(crit)) revoked++;
        }
        // ② 兜底：remaining 里的 criterion 也撤一次（awarded 读取可能滞后于原版重授）
        for (String crit : new java.util.ArrayList<>(progress.getRemainingCriteria())) {
            progress.revokeCriteria(crit);
        }

        // ★ 2026-12-03 续8：日志+玩家提示都只在首次撤销时输出——tickPlayer 每秒高频撤销，
        //   旧实现玩家消息每次都发 → 生产疯狂刷屏（用户实锤「不退出就一直刷」）。
        //   首次之后全部静默（死循环撤销仍在进行，只是不再刷屏）。
        if (revokedLogged.add(p.getUniqueId() + ":" + advKey)) {
            plugin.getLogger().warning("[成就防作弊] 已撤销 " + advKey
                    + " 玩家=" + p.getName()
                    + " 原因=" + reason
                    + " 撤销条件数=" + revoked
                    + "（已完成才撤：进场前未获得且已达成的成就被重授/作弊触发）");
            p.sendMessage("§c§l[成就防作弊] 成就 §e" + advDisplayName(advKey)
                    + " §c已被重置。若你确已通过正常途径达成，请重新完成一次以恢复。");
        }
    }

    /**
     * 成就 key → 玩家可读中文名（与 Minecraft 成就面板标题一致）。
     * 只用于玩家提示文案；日志仍保留原始 key。
     */
    private static String advDisplayName(String advKey) {
        if (advKey == null) return "未知成就";
        String plain = advKey.startsWith("minecraft:") ? advKey.substring("minecraft:".length()) : advKey;
        switch (plain) {
            case "nether/all_potions": return "狂乱的鸡尾酒";
            case "nether/all_effects": return "为什么会变成这样？";
            case "story/obtain_armor": return "整装上阵";
            case "story/shiny_gear": return "钻石护体";
            case "nether/netherite_armor": return "残骸裹身";
            case "adventure/sky's_the_limit": return "天空即为极限";
            default: return advKey;
        }
    }

    /**
     * 解析 advancement：优先用 NamespacedKey（{@code Bukkit.getAdvancement}），
     * 失败则回退成 Bukkit 可识别的短 key。
     * ★ 2026-12-12：sky's_the_limit 含撇号（NamespacedKey 非法字符），
     *   NamespacedKey 解析失败时用反射遍历 CraftServer 内部 advancement 注册表兜底。
     */
    private Advancement resolveAdvancement(String key) {
        String plain = key.startsWith("minecraft:") ? key.substring("minecraft:".length()) : key;
        // ★ 2026-12-12 缓存优先：从事件缓存的 Advancement 对象直接取
        Advancement cached = advCache.get(plain);
        if (cached != null) return cached;
        Advancement adv = null;
        try {
            adv = Bukkit.getAdvancement(NamespacedKey.minecraft(plain));
        } catch (Throwable t) {
            plugin.getLogger().warning("[成就防作弊][诊断] NamespacedKey.minecraft 失败 key=" + plain
                    + " 异常=" + t.getClass().getSimpleName() + ":" + t.getMessage());
        }
        if (adv == null) {
            try {
                adv = Bukkit.getAdvancement(new NamespacedKey("minecraft", plain));
            } catch (Throwable t) {
                plugin.getLogger().warning("[成就防作弊][诊断] NamespacedKey(minecraft,plain) 失败 key=" + plain
                        + " 异常=" + t.getClass().getSimpleName() + ":" + t.getMessage());
            }
        }
        // ★ 兜底1：NamespacedKey 不支持撇号 → 用反射绕过 NamespacedKey 验证，
        //   直接构造含撇号的 key 查 Bukkit.getAdvancement
        if (adv == null) {
            adv = resolveAdvancementViaReflection(plain);
        }
        // ★ 兜底2：暴力遍历 NMS 内部注册表（不依赖字段名）
        if (adv == null) {
            Map<?, ?> advMap = findAdvancementRegistry();
            if (advMap != null) {
                // ★ 诊断：打印含 "sky" 的 key（确认 sky's_the_limit 在 Map 里的实际格式）
                if (!registryDiagPrinted) {
                    registryDiagPrinted = true;
                    for (Map.Entry<?, ?> entry : advMap.entrySet()) {
                        Object k = entry.getKey();
                        if (k != null && k.toString().toLowerCase().contains("sky")) {
                            plugin.getLogger().info("[成就防作弊][诊断] Map中含sky的key: toString=" + k.toString()
                                    + " class=" + k.getClass().getName()
                                    + " hashCode=" + k.hashCode());
                        }
                    }
                }
                for (Map.Entry<?, ?> entry : advMap.entrySet()) {
                    Object keyObj = entry.getKey();
                    Object valObj = entry.getValue();
                    if (keyObj == null) continue;
                    try {
                        String keyStr = keyObj.toString();
                        String entryPlain = keyStr.startsWith("minecraft:") ? keyStr.substring("minecraft:".length()) : keyStr;
                        if (entryPlain.equals(plain)) {
                            // ★ 值可能是 NMS Advancement——包装成 Bukkit Advancement
                            if (valObj instanceof Advancement) {
                                adv = (Advancement) valObj;
                            } else {
                                adv = wrapNmsToBukkitAdvancement(valObj);
                            }
                            if (adv != null) {
                                plugin.getLogger().info("[成就防作弊][诊断] 暴力遍历找到 advancement key=" + plain
                                        + " 类=" + (adv == null ? "null" : adv.getClass().getName()));
                            }
                            break;
                        }
                    } catch (Throwable t) {}
                }
            }
            if (adv == null) {
                plugin.getLogger().warning("[成就防作弊][诊断] 暴力遍历未命中 key=" + plain);
            }
        }
        if (adv != null) advCache.put(plain, adv);
        return adv;
    }

    /**
     * ★ 2026-12-12 反射绕过 NamespacedKey 验证——含撇号的 key 无法通过
     *   NamespacedKey 构造器验证（撇号非法），但 Bukkit.getAdvancement 内部
     *   只是 Map.get(key) 查找。用反射构造一个合法 NamespacedKey，再改 key 字段
     *   为含撇号的值，直接查 CraftServer 的 advancement Map。
     */
    private Advancement resolveAdvancementViaReflection(String plain) {
        try {
            // 用合法 key 构造 NamespacedKey（撇号替换为下划线）
            String safeKey = plain.replace("'", "_");
            NamespacedKey nk = NamespacedKey.minecraft(safeKey);
            // 反射改 key 字段为含撇号的原始值
            java.lang.reflect.Field keyField = NamespacedKey.class.getDeclaredField("key");
            keyField.setAccessible(true);
            keyField.set(nk, plain);
            // 直接查 CraftServer.getAdvancement
            Advancement adv = Bukkit.getAdvancement(nk);
            if (adv != null) {
                plugin.getLogger().info("[成就防作弊][诊断] 反射 NamespacedKey 绕过成功 key=" + plain
                        + " 类=" + adv.getClass().getName());
            }
            return adv;
        } catch (Throwable t) {
            plugin.getLogger().warning("[成就防作弊][诊断] 反射 NamespacedKey 绕过失败 key=" + plain
                    + " 异常=" + t.getClass().getSimpleName() + ":" + t.getMessage());
            return null;
        }
    }

    /**
     * ★ 2026-12-12 将 NMS Advancement 包装成 Bukkit Advancement（CraftAdvancement）。
     * Paper 的 CraftAdvancement 构造器接受 NMS Advancement 对象。
     * ★ 修复：不再用 getConstructor(exactClass)——Paper 26.2 构造器参数类型可能
     *   与 NMS 类不是精确匹配（接口/父类）。改为扫描所有构造器，用 isAssignableFrom
     *   匹配参数类型，兼容任何签名。
     */
    private Advancement wrapNmsToBukkitAdvancement(Object nmsAdvancement) {
        if (nmsAdvancement == null) return null;
        try {
            Class<?> craftAdvClass = Class.forName("org.bukkit.craftbukkit.advancement.CraftAdvancement");
            // ★ 诊断：打印所有构造器签名
            if (!wrapDiagPrinted) {
                wrapDiagPrinted = true;
                StringBuilder sb = new StringBuilder("[成就防作弊] CraftAdvancement 构造器: ");
                for (java.lang.reflect.Constructor<?> ctor : craftAdvClass.getDeclaredConstructors()) {
                    sb.append(ctor).append("; ");
                }
                plugin.getLogger().info(sb.toString());
            }
            for (java.lang.reflect.Constructor<?> ctor : craftAdvClass.getDeclaredConstructors()) {
                try {
                    ctor.setAccessible(true);
                    Class<?>[] params = ctor.getParameterTypes();
                    if (params.length == 0) continue;
                    boolean match = true;
                    for (Class<?> param : params) {
                        if (!param.isAssignableFrom(nmsAdvancement.getClass())) {
                            match = false;
                            break;
                        }
                    }
                    if (match) {
                        return (Advancement) ctor.newInstance(nmsAdvancement);
                    }
                } catch (Throwable ignored) {}
            }
            plugin.getLogger().warning("[成就防作弊] wrapNmsToBukkitAdvancement: 未找到匹配构造器, NMS类="
                    + nmsAdvancement.getClass().getName());
        } catch (Throwable t) {
            plugin.getLogger().warning("[成就防作弊] wrapNmsToBukkitAdvancement 失败: " + t);
        }
        return null;
    }

    /** 是否是本插件要管的成就（只管这两条 potion 类成就） */
    private boolean isGuardedAdvancement(String key) {
        if (key == null) return false;
        String plain = key.startsWith("minecraft:") ? key.substring("minecraft:".length()) : key;
        return plain.equals(ADV_KEY_ALL_POTIONS) || plain.equals(ADV_KEY_ALL_EFFECTS);
    }

    // ==================== 装备类成就防作弊（第123批） ====================

    /**
     * 进服复核（无条件撤销口径）：有进场快照且快照没有的受管控成就已完成 → 撤销。
     * 覆盖 grant 事件之外的路径（如插件重启期间发放装备后才进的服）。
     *   ★ 第124批续6：不再要求「穿插件装备」——只要快照没有（进场前没手打过），
     *     不管成就怎么来的都撤。
     */
    private void checkArmorAndRevokeOnJoin(Player p) {
        // ★ 进服复核同样尊重「进场快照」——在 PVP 世界且快照未建则先建
        //   （读一次进场前成就状态），只清「进场前未获得」的成就，老玩家手打过的不碰。
        UUID uid = p.getUniqueId();
        if (!isPVPWorld(p)) return;
        if (!inPvpWorld.contains(uid)) {
            inPvpWorld.add(uid);
            Set<String> snapshot = new HashSet<>();
            for (String key : allGuardedKeys()) {
                if (isDoneDiag(p, key)) snapshot.add(key);
            }
            pvpPreExisting.put(uid, snapshot);
        }
        Set<String> preExisting = pvpPreExisting.get(uid);
        if (preExisting == null) return;
        for (String key : allGuardedKeys()) {
            if (preExisting.contains(key)) continue;      // 进场前已有（手打过）→ 不碰
            revokeAll(p, key, "进服复核无条件撤销：进场前未获得的成就被重授");
        }
    }

    /** 建立进场快照（进 PVP 世界时读一次受管控成就状态），幂等 */
    private void ensurePvpSnapshot(Player p) {
        ensurePvpSnapshot(p, false);
    }

    /**
     * 建立进场快照（进 PVP 世界时读一次受管控成就状态）。
     *
     * <p>★ 第124批续4：force=true 时跳过 inPvpWorld 幂等标记直接重建——
     * 用于「发放装备前强制补建」场景。旧实现只靠定时器首次 tick 触发快照，
     * 而定时器首次 tick 晚于 confirmEquipment 发放装备（插件铁盔甲已穿身上、
     * obtain_armor 已 done），快照把插件装备触发的新 done 误判为「手打已有」，
     * 老玩家/新玩家都被误伤（生产 13:46:05 实锤：新玩家 0a0b 快照含 obtain_armor）。
     * 修复：confirmEquipment 发放装备前 force=true 补建快照，此刻玩家还没穿
     * 插件装备，obtain_armor 不可能 done，快照才是「进场前真实状态」。</p>
     */
    private void ensurePvpSnapshot(Player p, boolean force) {
        UUID uid = p.getUniqueId();
        if (!force && inPvpWorld.contains(uid)) return;
        inPvpWorld.add(uid);
        Set<String> snapshot = new HashSet<>();
        for (String key : allGuardedKeys()) {
            if (isDoneDiag(p, key)) snapshot.add(key);
        }
        pvpPreExisting.put(uid, snapshot);
        plugin.getLogger().info("[成就防作弊] 进场快照 玩家=" + p.getName()
                + " 已有(手打)成就=" + snapshot + " 监管范围=" + allGuardedKeys()
                + (force ? " [强制重建:发放装备前]" : ""));
    }

    /**
     * 供 PVPArenaManager 在加入竞技场那一刻调用：建立进场快照（幂等）。
     *
     * <p>★ 第124批续7：不再 force=true 强制重建。用户定调「哪怕上一秒刚完成成就，
     * 下一秒加竞技场，他都不应该被定时器打中」——快照必须保留加入竞技场那一刻
     * 读取的真实状态。旧实现（续4）在 confirmEquipment 发放装备前强制重建，会抹掉
     * 「进场后→发放前」这段窗口里玩家自己手打完成的成就（obtain_armor 刚 done 就被
     * 重建快照记成「手打已有」→ 定时器永不撤 → 作弊漏洞）。现在快照只在
     * onPlayerEnterPVPWorld 首次进入时建一次，此后不再重建。</p>
     */
    public void forceSnapshotBeforeEquip(Player p) {
        if (p == null || !p.isOnline()) return;
        ensurePvpSnapshot(p, false);
    }

    /** 是否是本守卫管的三条装备成就 */
    private boolean isGuardedArmorAdvancement(String key) {
        if (key == null) return false;
        String plain = key.startsWith("minecraft:") ? key.substring("minecraft:".length()) : key;
        return ARMOR_ADV_KEYS.contains(plain);
    }

    /** PVP 世界判定（pvp_arena_* / pvp_test / pvp_private_*，与 PVPArenaManager.isPVPWorld 同口径） */
    private boolean isPVPWorld(Player p) {
        if (p == null || p.getWorld() == null) return false;
        return p.getWorld().getName().startsWith("pvp_");
    }

    // ==================== 工具 ====================

    /**
     * 效果类型统一成小写英文 ID（如 {@code SLOWNESS} → {@code slowness}）。
     *
     * <p>不同 Paper 版本的 {@code PotionEffectType#getKey()} 可能带命名空间，
     * 这里只取 {@code :} 后半段，和 advancement json 的写法对齐。</p>
     */
    private static String normalizeEffectId(PotionEffectType type) {
        if (type == null) return "";
        String key;
        try {
            key = type.getKey().toString();     // 形如 minecraft:speed
        } catch (Throwable t) {
            key = type.getName();               // 老版本退路
        }
        if (key == null) return "";
        int idx = key.indexOf(':');
        if (idx >= 0) key = key.substring(idx + 1);
        return key.toLowerCase(java.util.Locale.ROOT);
    }

    /** 命中清单的可读化截断，避免日志刷屏 */
    private static String summarize(List<String> hit) {
        if (hit.size() <= 6) return String.join(",", hit);
        return String.join(",", hit.subList(0, 6)) + " …共" + hit.size() + "项";
    }
}
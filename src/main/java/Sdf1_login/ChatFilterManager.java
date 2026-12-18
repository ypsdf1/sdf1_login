package Sdf1_login;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ChatFilterManager {

    private final JavaPlugin plugin;
    private final List<String> whitelistUrls =
            new ArrayList<>();
    private final Set<String> whitelistPlayers =
            new TreeSet<>(
                    String.CASE_INSENSITIVE_ORDER);
    private final Map<Integer, String>
            punishmentRules =
            new LinkedHashMap<>();
    private final Map<Integer, Integer>
            punishmentDurations =
            new LinkedHashMap<>();
    private final Map<String, Integer>
            violationCount =
            new ConcurrentHashMap<>();
    private final Map<String, Long>
            mutedPlayers =
            new ConcurrentHashMap<>();
    // ★ 禁言理由（内存镜像，持久化到 users.muted_until / mute_reason）
    private final Map<String, String>
            muteReasons =
            new ConcurrentHashMap<>();
    // ★ 禁言执行人
    private final Map<String, String>
            muteIssuers =
            new ConcurrentHashMap<>();
    // ★ 禁言开始时间戳(ms)
    private final Map<String, Long>
            muteStarts =
            new ConcurrentHashMap<>();
    private final Map<String, String> messages =
            new LinkedHashMap<>();
    // ★ 广告机检测：记录每个玩家发送链接的频率
    private final Map<String, List<Long>> linkSendHistory =
            new ConcurrentHashMap<>();
    // ★ 挂机检测
    private final Map<String, Long> playerLastActiveTime =
            new ConcurrentHashMap<>();
    // ★ 管理员邮件地址
    private String adminEmail = "admin@example.com";
    private boolean notifyAdmin = true;
    private boolean notifyAll = false;
    private int muteDuration = 300;
    private boolean enabled = true;
    
    // ★ 非法域名后缀列表（热更新）
    private final Set<String> illegalDomainSuffixes = new HashSet<>();
    
    // ★ 敏感词列表
    private final List<String> sensitiveWords = new ArrayList<>();
    
    /** 默认预设敏感词（writeDefaultFile / 配置补全用） */
    private static final List<String> DEFAULT_SENSITIVE_WORDS = Arrays.asList(
            // 英文粗口
            "fuck", "shit", "bitch", "asshole", "damn", "bastard",
            "suck", "dick", "piss", "crap", "screw",
            // 拼音/缩写粗口
            "sb", "tmd", "nmb", "mdzz", "qnmb", "wqnmlgb", "cnm", "nmsl", "wcnm",
            "cao", "caonima", "草", "艹", "操",
            // 中文粗口
            "你妈", "他妈", "你娘", "他娘", "你妹", "他爹",
            "傻逼", "傻b", "煞笔", "沙比",
            "草泥马", "操你", "干你", "去你",
            "垃圾", "废物", "废柴", "蠢货", "智障", "脑残", "白痴",
            "王八蛋", "狗屎", "放屁", "滚", "死全家",
            "变态", "色狼", "恶心", "不要脸",
            // 常见拼音变体
            "nima", "wocao", "wokao", "woqu", "fuck", "fuc", "fck",
            "caonim", "caoma", "qnm", "qnmd",
            // 广告/推广
            "加群", "qq群", "q群", "加我q", "加qq");
    
    // ============================================================
    // ★ 新玩家验证码系统
    // ============================================================
    
    /** 已验证过的玩家名单（永久，跨session持久化到内存） */
    private final Set<String> verifiedPlayers = ConcurrentHashMap.newKeySet();

    /** ★ 解禁后强制重新人机验证名单（2026-10-08：解禁≠解除人机验证） */
    private final Set<String> reverifyRequired = ConcurrentHashMap.newKeySet();

    /** ★ 人机验证题库与配置（人机验证/验证码题库.md，支持热更新） */
    private final VerificationBank verificationBank = new VerificationBank();

    /** 题库访问器（配置查询 / 其它模块判豁免规则时使用） */
    public VerificationBank getVerificationBank() {
        return verificationBank;
    }
    
    /** 验证码数据存储（public供Main.java访问清理） */
    public final Map<String, VerificationData> verificationData = new ConcurrentHashMap<>();
    
    /** 验证码类型对外公开 */
    public enum VerificationType {
        MATH,   // 数学题
        GUI,    // GUI物品选择
        CUSTOM  // 自定义题库（人机验证/验证码题库.md 的表格题目）
    }
    
    static class VerificationData {
        long createTime;
        int a, b, op; // 0=加法, 1=减法, 2=乘法, 3=除法（均为99以内小学运算）
        String guiTargets; // GUI模式下需要选择的物品名列表（"|"分隔）
        List<Material> guiItems; // GUI展示用物品（生成时定好，展示时不再随机，保证与目标一致）
        String customQuestion; // 自定义题库：题面
        String customAnswer;   // 自定义题库：标准答案（原文，比较时再归一化）
        VerificationType type; // 验证码类型
        boolean completed;
        
        VerificationData(int a, int b, int op, VerificationType type) {
            this.createTime = System.currentTimeMillis();
            this.a = a; this.b = b; this.op = op;
            this.type = type;
        }
        
        /** 30秒未作答 = 超时；超时【不放行】，由上层清掉旧题重新出题 */
        boolean isExpired() {
            return System.currentTimeMillis() - createTime > 30000;
        }
    }

    /** 验证码结果：通过/失败 */
    public enum VerificationResult {
        NEED_VERIFICATION, // 需要验证码
        PENDING,           // 验证码进行中
        VERIFIED,          // 已验证
        FAILED,            // 验证失败（消息吞噬）
        TIMEOUT            // 超时未作答（不放行，自动重新出题）
    }

    /** 验证码答案缓存，供外部判断是否为答案（只判不消费，绝不改验证码状态） */
    public boolean isPendingVerificationAnswer(String playerName, String msg) {
        VerificationData vd = verificationData.get(playerName);
        if (vd == null || vd.completed) return false;
        if (vd.type == VerificationType.GUI) return false;
        return isAnswerCorrect(vd, msg);
    }

    /**
     * 检查玩家是否需要验证码
     */
    public VerificationResult checkNewPlayerVerification(Player p) {
        String name = p.getName();

        // ★ 题库配置可能被管理员热改：判定前按 mtime 指纹重载（未变则零开销）
        verificationBank.loadIfChanged(plugin);

        // ★ 三类题库全部关闭（或都为空 / 基岩版只剩GUI）→ 根本出不了题，必须放行，不能把玩家卡死
        if (!verificationBank.hasAnyChallenge(!isBedrockPlayer(p))) {
            return VerificationResult.VERIFIED;
        }

        // ★ 解禁 ≠ 解除人机验证（2026-10-08）：解禁后必须重新过人机验证才能发言。
        //   该分支优先级最高——连 verifiedPlayers 与正版OAuth豁免也压过。
        if (reverifyRequired.contains(name)) {
            VerificationData vd0 = verificationData.get(name);
            if (vd0 != null && vd0.completed) {
                verifiedPlayers.add(name);
                verificationData.remove(name);
                reverifyRequired.remove(name);
                return VerificationResult.VERIFIED;
            }
            if (vd0 != null && vd0.isExpired()) {
                verificationData.remove(name);
                p.sendMessage("§c§l[验证码] §c上一题超时，已为你换新题");
                generateMathVerification(name);
                return VerificationResult.TIMEOUT;
            }
            if (vd0 != null) {
                return VerificationResult.PENDING;
            }
            return VerificationResult.NEED_VERIFICATION;
        }
        
        // ★ 永久已验证的玩家 → 直接放行
        if (verifiedPlayers.contains(name)) {
            return VerificationResult.VERIFIED;
        }

        // ★ 联控：已通过正版 OAuth 验证（提交时已过人机验证）→ 豁免游戏内验证码
        //   是否豁免由 人机验证/验证码题库.md → 豁免规则.正版验证通过 控制
        if (verificationBank.isExemptPremium() && ((Main) plugin).isVerifiedPremiumPlayer(name)) {
            verifiedPlayers.add(name);
            verificationData.remove(name);
            return VerificationResult.VERIFIED;
        }

        // 正在验证中（等待答案）
        if (verificationData.containsKey(name)) {
            VerificationData vd = verificationData.get(name);
            if (vd.completed) {
                verifiedPlayers.add(name);
                verificationData.remove(name);
                return VerificationResult.VERIFIED;
            }
            // ★ 30秒未作答 = 超时：不放行，清掉旧题并重新出题（绝不加入 verifiedPlayers）
            if (vd.isExpired()) {
                verificationData.remove(name);
                p.sendMessage("§c§l[验证码] §c上一题超时，已为你换新题");
                generateMathVerification(name);
                return VerificationResult.TIMEOUT;
            }
            return VerificationResult.PENDING;
        }

        // ★ 2026-10-11 用户裁定（任务6 严重bug修复）：
        //   人机验证豁免必须是【内存态】——服务器重启后，所有人都要重新过一次人机验证。
        //   旧实现按 register_time（DB 持久化字段）判定「老玩家直接永久验证通过」，
        //   等于把豁免做成了持久化存储，重启也形同虚设，已废除。
        //   唯一免验证通道：正版 OAuth 验证通过（上方分支），仅本次运行期内有效，
        //   重启后随内存一并清空；再次放行请重新走 /mslogin 一键通过。
        return VerificationResult.NEED_VERIFICATION;
    }

    /** 全局共享的Random实例，避免频繁创建产生相同序列 */
    private static final ThreadLocal<Random> sharedRandom = ThreadLocal.withInitial(Random::new);
    
    /**
     * 生成随机验证码：GUI / 数学题 / 自定义题库 三类，按 验证码题库.md 的比例抽取。
     * ★ 算术题统一为小学水平「99以内加减乘除」（和/积≤99、减法不为负、除法整除）。
     *
     * ★ 同一玩家同时只允许存在一道「活着的题」：聊天事件是异步的，两条消息可能并发进来。
     *   用 verificationData.compute 原子地「有活题就复用、没有才新建」，保证玩家看到的题面
     *   与校验用的数据永远是同一道。旧实现两条消息各出一题、后一题覆盖前一题，
     *   玩家按先看到的题作答就被判错（9×9 答 81 提示错误即此因）。
     *
     * ★ 出题前必须先关掉可能还开着的旧验证码GUI：旧GUI 的 InventoryCloseEvent
     *   会清 verificationData，让它先跑完，否则刚生成的新题会被清掉（点哪儿都没用）。
     */
    public void generateMathVerification(String playerName) {
        verificationBank.loadIfChanged(plugin);
        Player online = org.bukkit.Bukkit.getPlayer(playerName);
        if (online != null) {
            closeVerificationGuiIfOpen(online);
        }
        boolean guiAllowed = online == null || !isBedrockPlayer(online);
        // ★ 基岩版特性：没法用聊天框唤醒GUI验证码 → 基岩版不出 GUI
        if (!verificationBank.hasAnyChallenge(guiAllowed)) {
            return; // 三类题库全关/全空 → checkNewPlayerVerification 已放行，这里不出题
        }

        Random rand = sharedRandom.get();
        final VerificationData[] created = new VerificationData[1];
        verificationData.compute(playerName, (k, old) -> {
            if (old != null && !old.completed && !old.isExpired()) {
                return old; // ★ 已有活题 → 绝不覆盖
            }
            VerificationData nd = buildChallenge(rand, guiAllowed);
            created[0] = nd;
            return nd;
        });

        VerificationData vd = created[0];
        if (vd == null) return;
        if (vd.type == VerificationType.GUI) {
            showGuiChallenge(playerName, vd);
        } else {
            showChatChallenge(playerName, vd);
        }
    }

    /** 按比例抽一道题并构造数据（纯数据，不触发任何 Bukkit 调度） */
    private VerificationData buildChallenge(Random rand, boolean guiAllowed) {
        VerificationBank.Kind kind = verificationBank.pickKind(rand, guiAllowed);
        if (kind == null) return null;
        switch (kind) {
            case GUI:
                return buildGUIChallenge(rand);
            case MATH:
                return buildMathChallenge(rand.nextInt(4), rand);
            default:
                return buildCustomChallenge(rand);
        }
    }

    /** 自定义题库：从 验证码题库.md 表格里随机抽一题 */
    private VerificationData buildCustomChallenge(Random rand) {
        String[] qa = verificationBank.randomQuestion(rand);
        if (qa == null) return buildMathChallenge(rand.nextInt(4), rand); // 题库刚好为空 → 降级数学题
        VerificationData vd = new VerificationData(0, 0, 0, VerificationType.CUSTOM);
        vd.customQuestion = qa[0];
        vd.customAnswer = qa[1];
        return vd;
    }

    /** ★ 基岩版玩家判定：UUID特征 + Geyser/Floodgate API 兜底 */
    private boolean isBedrockPlayer(Player p) {
        if (!(plugin instanceof Main)) return false;
        Main main = (Main) plugin;
        try {
            VerificationManager vm = main.getVerification();
            if (vm != null && vm.isBedrockPlayer(p)) return true;
            TeleportManager tm = main.getTeleport();
            return tm != null && tm.isBedrockPlayer(p);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 关掉还开着的验证码GUI（标题匹配才关，避免误关玩家自己的箱子/菜单） */
    private void closeVerificationGuiIfOpen(Player p) {
        try {
            String title = p.getOpenInventory().getTitle();
            if (title != null && title.contains("点击") && title.contains("完成验证")) {
                p.closeInventory();
            }
        } catch (Exception ignored) {
        }
    }
    
    /**
     * 构造数学题数据（op: 0加 1减 2乘 3除）
     * ★ 小学水平「99以内加减乘除」：加法和≤99、减法不出现负数、乘法积≤99、除法整除且被除数≤99
     */
    private VerificationData buildMathChallenge(int op, Random rand) {
        int a, b;

        switch (op) {
            case 0: // 加法：两数之和不超过99
                a = 1 + rand.nextInt(98);            // a ∈ [1, 98]
                b = 1 + rand.nextInt(99 - a);        // b ∈ [1, 99-a] → a+b ≤ 99
                break;
            case 1: // 减法：被减数不超过99，结果≥1（小学不出现负数/零）
                a = 2 + rand.nextInt(98);            // a ∈ [2, 99]
                b = 1 + rand.nextInt(a - 1);         // b ∈ [1, a-1] → 结果 ∈ [1, a-1]
                break;
            case 2: // 乘法：积不超过99（如 12×7=84、11×9=99）
                b = 2 + rand.nextInt(8);             // b ∈ [2, 9]
                a = 2 + rand.nextInt((99 / b) - 1);  // a ∈ [2, floor(99/b)] → a*b ≤ 99
                break;
            default: // 除法：整除且被除数不超过99（如 96÷8=12、99÷9=11）
                b = 2 + rand.nextInt(8);             // b ∈ [2, 9]
                int q = 2 + rand.nextInt((99 / b) - 1); // 商 ∈ [2, floor(99/b)]
                a = b * q;                           // a ≤ 99
                break;
        }

        return new VerificationData(a, b, op, VerificationType.MATH);
    }

    /**
     * 聊天框答题（数学题 / 自定义题库）。
     * ★ 题面一律取自已存下的 VerificationData：显示与判卷用同一份数据，不可能对不上。
     */
    private void showChatChallenge(String playerName, VerificationData vd) {
        final String text = vd.type == VerificationType.CUSTOM
                ? vd.customQuestion
                : vd.a + " " + opSymbol(vd.op) + " " + vd.b + " = ?";
        org.bukkit.Bukkit.getScheduler().runTask(plugin, () -> {
            Player p = org.bukkit.Bukkit.getPlayer(playerName);
            if (p != null && p.isOnline()) {
                p.sendMessage("§e§l[验证码] §f请回答: §e" + text);
                p.sendMessage("§7(30秒内输入答案，超时会自动换新题)");
            }
        });
    }

    private static String opSymbol(int op) {
        return switch (op) {
            case 0 -> "+";
            case 1 -> "-";
            case 2 -> "×";
            default -> "÷";
        };
    }
    
    /** 中文物品名映射表 */
    private static final Map<String, String> MATERIAL_CN = new HashMap<>();
    static {
        MATERIAL_CN.put("EMERALD", "绿宝石");
        MATERIAL_CN.put("DIAMOND", "钻石");
        MATERIAL_CN.put("IRON_INGOT", "铁锭");
        MATERIAL_CN.put("GOLD_INGOT", "金锭");
        MATERIAL_CN.put("STONE", "石头");
        MATERIAL_CN.put("COBBLESTONE", "圆石");
        MATERIAL_CN.put("SAND", "沙子");
        MATERIAL_CN.put("GRAVEL", "砂砾");
        MATERIAL_CN.put("REDSTONE", "红石粉");
        MATERIAL_CN.put("LAPIS_LAZULI", "青金石");
        MATERIAL_CN.put("QUARTZ", "石英");
        MATERIAL_CN.put("APPLE", "苹果");
        MATERIAL_CN.put("BOWL", "碗");
        MATERIAL_CN.put("CAKE", "蛋糕");
        MATERIAL_CN.put("BOOK", "书");
        MATERIAL_CN.put("FLINT", "燧石");
        MATERIAL_CN.put("FLINT_AND_STEEL", "打火石");
        MATERIAL_CN.put("LEATHER_HELMET", "皮革头盔");
        MATERIAL_CN.put("LEATHER_CHESTPLATE", "皮革上衣");
        MATERIAL_CN.put("LEATHER_LEGGINGS", "皮革护腿");
        MATERIAL_CN.put("LEATHER_BOOTS", "皮革靴子");
        MATERIAL_CN.put("GOLDEN_APPLE", "附魔金苹果");
        MATERIAL_CN.put("OBSIDIAN", "黑曜石");
        MATERIAL_CN.put("DIAMOND_HELMET", "钻石头盔");
        MATERIAL_CN.put("DIAMOND_CHESTPLATE", "钻石护甲");
        MATERIAL_CN.put("DIAMOND_LEGGINGS", "钻石护腿");
        MATERIAL_CN.put("DIAMOND_BOOTS", "钻石靴子");
        MATERIAL_CN.put("IRON_HELMET", "铁头盔");
        MATERIAL_CN.put("IRON_CHESTPLATE", "铁护甲");
        MATERIAL_CN.put("IRON_LEGGINGS", "铁护腿");
        MATERIAL_CN.put("IRON_BOOTS", "铁靴子");
        MATERIAL_CN.put("WOODEN_SWORD", "木剑");
        MATERIAL_CN.put("STONE_SWORD", "石剑");
        MATERIAL_CN.put("IRON_SWORD", "铁剑");
        MATERIAL_CN.put("GOLDEN_SWORD", "金剑");
        MATERIAL_CN.put("DIAMOND_SWORD", "钻石剑");
        MATERIAL_CN.put("GREEN_CONCRETE", "绿色混凝土");
        MATERIAL_CN.put("LIME_CONCRETE", "淡绿色混凝土");
        MATERIAL_CN.put("JUNGLE_PLANKS", "丛林木板");
        MATERIAL_CN.put("ACACIA_PLANKS", "金合欢木板");
        MATERIAL_CN.put("BLAZE_ROD", "烈焰棒");
        MATERIAL_CN.put("MAGMA_CREAM", "熔浆膏");
        MATERIAL_CN.put("CLAY_BALL", "黏土球");
        MATERIAL_CN.put("MUSIC_DISC_13", "音乐唱片C13");
        MATERIAL_CN.put("MUSIC_DISC_PIGSTEP", "音乐唱片PigStep");
        MATERIAL_CN.put("END_CRYSTAL", "末影水晶");
        MATERIAL_CN.put("GLOWSTONE", "萤石粉");
        MATERIAL_CN.put("DRAGON_EGG", "龙蛋");
        MATERIAL_CN.put("NETHERITE_SCRAP", "下界合金碎片");
        MATERIAL_CN.put("CREEPER_HEAD", "爬行者头颅");
        MATERIAL_CN.put("GOLDEN_APPLE", "金苹果");
        MATERIAL_CN.put("ENCHANTED_GOLDEN_APPLE", "附魔金苹果");
    }
    
    /** 生成中文物品名 */
    private String toChineseName(String materialName) {
        String upper = materialName.toUpperCase();
        return MATERIAL_CN.getOrDefault(upper, materialName.replace("_", " "));
    }

    /** 构造GUI验证码数据：N个物品+1个正确答案（展示在主线程另行打开） */
    private VerificationData buildGUIChallenge(Random rand) {
        // 丰富物品池，保证足够多样性
        Material[] materials = {Material.STONE, Material.COBBLESTONE, Material.GRAVEL, 
                               Material.SAND, Material.CLAY_BALL, Material.REDSTONE, 
                               Material.LAPIS_LAZULI, Material.QUARTZ, Material.IRON_INGOT,
                               Material.GOLD_INGOT, Material.DIAMOND, Material.EMERALD,
                               Material.GREEN_CONCRETE, Material.LIME_CONCRETE,
                               Material.JUNGLE_PLANKS, Material.ACACIA_PLANKS,
                               Material.BLAZE_ROD, Material.CREEPER_HEAD, Material.DRAGON_EGG,
                               Material.NETHERITE_SCRAP, Material.END_CRYSTAL, Material.GLOWSTONE,
                               Material.MAGMA_CREAM, Material.MUSIC_DISC_13, Material.MUSIC_DISC_PIGSTEP,
                               Material.BOOK, Material.BOWL, Material.CAKE, Material.FLINT,
                               Material.FLINT_AND_STEEL, Material.LEATHER_HELMET, Material.LEATHER_CHESTPLATE,
                               Material.LEATHER_LEGGINGS, Material.LEATHER_BOOTS, Material.APPLE,
                               Material.GOLDEN_APPLE, Material.ENCHANTED_GOLDEN_APPLE,
                               Material.OBSIDIAN, Material.DIAMOND_HELMET, Material.DIAMOND_CHESTPLATE,
                               Material.DIAMOND_LEGGINGS, Material.DIAMOND_BOOTS, Material.IRON_HELMET,
                               Material.IRON_CHESTPLATE, Material.IRON_LEGGINGS, Material.IRON_BOOTS,
                               Material.WOODEN_SWORD, Material.STONE_SWORD, Material.IRON_SWORD,
                               Material.GOLDEN_SWORD, Material.DIAMOND_SWORD};
        
        // 随机选1个正确答案
        Material correctItem = materials[rand.nextInt(materials.length)];
        
        // 选N-1个干扰项（5~10个物品，其中1个正确，其余干扰）
        int totalItems = 5 + rand.nextInt(6); // 5~10
        List<Material> distractorPool = new ArrayList<>();
        for (Material m : materials) {
            if (m != correctItem) distractorPool.add(m);
        }
        Collections.shuffle(distractorPool, rand);
        
        List<Material> itemsToPlace = new ArrayList<>();
        itemsToPlace.add(correctItem);
        for (int i = 0; i < Math.min(totalItems - 1, distractorPool.size()); i++) {
            itemsToPlace.add(distractorPool.get(i));
        }
        
        // 随机打乱物品位置
        Collections.shuffle(itemsToPlace, rand);
        
        // 存储：正确答案的Material名（用英文做校验），显示用中文名；
        // ★ 展示用物品清单一并存下，展示时不再随机，保证玩家看到的选项与目标一致
        VerificationData vd = new VerificationData(0, 0, 0, VerificationType.GUI);
        vd.guiTargets = correctItem.name(); // 校验用英文
        vd.guiItems = itemsToPlace;
        return vd;
    }

    /** 在主线程打开GUI点选验证码：物品清单取自已存的 VerificationData */
    private void showGuiChallenge(String playerName, VerificationData vd) {
        final String chineseName = toChineseName(vd.guiTargets);
        final List<Material> itemsToPlace =
                vd.guiItems != null ? vd.guiItems : new ArrayList<>();
        
        org.bukkit.Bukkit.getScheduler().runTask(plugin, () -> {
            Player p = org.bukkit.Bukkit.getPlayer(playerName);
            if (p != null && p.isOnline()) {
                // ★ 题目已被换掉/已关闭 → 不再打开，避免GUI与校验数据不一致
                if (verificationData.get(playerName) != vd) return;
                try {
                    // 在GUI标题中明确显示中文目标物品名
                    Inventory inv = Bukkit.createInventory(null, 27, "§e§l点击" + chineseName + "完成验证");
                    
                    // 填充灰色玻璃半透明方块作为背景
                    ItemStack glass = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
                    ItemMeta gm = glass.getItemMeta();
                    if (gm != null) { gm.setDisplayName(" "); glass.setItemMeta(gm); }
                    for (int i = 0; i < 27; i++) inv.setItem(i, glass);
                    
                    // 随机打乱物品放置位置（避开边框slot 0-8, 18-26, 9,14,19）
                    List<Integer> availableSlots = Arrays.asList(9, 10, 11, 13, 14, 15, 17, 19, 20, 21);
                    Collections.shuffle(availableSlots, new java.util.Random());
                    
                    int itemIdx = 0;
                    for (int slot : availableSlots) {
                        if (itemIdx >= itemsToPlace.size()) break;
                        Material mat = itemsToPlace.get(itemIdx);
                        String cnName = toChineseName(mat.name());
                        inv.setItem(slot, mkItem(mat, "§f" + cnName, ""));
                        itemIdx++;
                    }
                    
                    p.openInventory(inv);
                } catch (Exception ex) {
                    plugin.getLogger().warning("[验证码] GUI挑战生成失败: " + ex.getMessage());
                    // 降级为数学题：先丢弃本题再重新出题（否则「有活题不覆盖」的守卫会挡住）
                    verificationData.remove(playerName, vd);
                    generateMathVerification(playerName);
                }
            }
        });
    }
    
    // 辅助方法：创建带显示名的物品
    private ItemStack mkItem(Material mat, String displayName, String lore) {
        ItemStack stack = new ItemStack(mat);
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(displayName);
            List<String> lores = new ArrayList<>();
            lores.add(lore);
            meta.setLore(lores);
            stack.setItemMeta(meta);
        }
        return stack;
    }

    public VerificationResult checkAnswer(String playerName, String answerStr) {
        VerificationData vd = verificationData.get(playerName);
        if (vd == null) return VerificationResult.VERIFIED;

        // ★ 超时不放行：清旧题并重新出题
        if (vd.isExpired()) {
            verificationData.remove(playerName);
            generateMathVerification(playerName);
            return VerificationResult.TIMEOUT;
        }

        // GUI验证码：聊天输入不作为答案，等待GUI点击；数学题/自定义题库都交给判卷
        if (vd.type == VerificationType.GUI) {
            return VerificationResult.PENDING;
        }
        return checkMathAnswer(playerName, answerStr);
    }

    /**
     * 判卷并发放通过：数学题（99以内加减乘除）与自定义题库共用。
     * @deprecated 使用 checkAnswer 代替
     */
    @Deprecated
    public VerificationResult checkMathAnswer(String playerName, String answerStr) {
        VerificationData vd = verificationData.get(playerName);
        if (vd == null) return VerificationResult.VERIFIED; // 无验证码 → 放行

        // ★ 超时不放行：清旧题并重新出题
        if (vd.isExpired()) {
            verificationData.remove(playerName);
            generateMathVerification(playerName);
            return VerificationResult.TIMEOUT;
        }

        if (vd.type == VerificationType.GUI) {
            return (answerStr == null || answerStr.isEmpty())
                    ? VerificationResult.PENDING
                    : VerificationResult.FAILED;
        }

        if (isAnswerCorrect(vd, answerStr)) {
            vd.completed = true;
            verificationData.remove(playerName);
            verifiedPlayers.add(playerName); // 永久记录 - 验证通过
            reverifyRequired.remove(playerName); // 解禁重验已通过
            return VerificationResult.VERIFIED;
        }
        // ★ 回答错误 → 丢弃旧题并重新抽题（不加入 verifiedPlayers）：
        //   旧题必须移除，否则「有活题不覆盖」的守卫会让新题永远出不来，玩家卡死。
        verificationData.remove(playerName, vd);
        generateMathVerification(playerName);
        return VerificationResult.FAILED;
    }

    /**
     * 判卷：数学题比较归一化后的整数；自定义题库比较归一化后的文字。
     * 纯判定，不改任何状态（isPendingVerificationAnswer 也复用本方法）。
     */
    private boolean isAnswerCorrect(VerificationData vd, String answerStr) {
        if (vd == null || answerStr == null) return false;
        if (vd.type == VerificationType.MATH) {
            Integer ans = VerificationBank.parseMathAnswer(answerStr);
            if (ans == null) return false;
            int expected = switch (vd.op) {
                case 0 -> vd.a + vd.b;
                case 1 -> vd.a - vd.b;
                case 2 -> vd.a * vd.b;
                default -> vd.b == 0 ? Integer.MIN_VALUE : vd.a / vd.b; // 生成时保证整除
            };
            return ans == expected;
        }
        if (vd.type == VerificationType.CUSTOM) {
            // ★ 判断题语义放宽：是/否、对/错、true/false、√/×、可以/不可以、行/不行……
            //   两边都能判定成肯定/否定时，只比较语义；相反则直接判错（不再走包含匹配）。
            //   放在 normalizeText 空判定之前：√/× 这类符号归一化后是空串。
            Boolean expBool = VerificationBank.parseBooleanAnswer(vd.customAnswer);
            Boolean userBool = VerificationBank.parseBooleanAnswer(answerStr);
            if (expBool != null && userBool != null) {
                return expBool.equals(userBool);
            }
            String user = VerificationBank.normalizeText(answerStr);
            String expected = VerificationBank.normalizeText(vd.customAnswer);
            if (user.isEmpty() || expected.isEmpty()) return false;
            if (user.equals(expected)) return true;
            // 文字题放宽：一方包含另一方（至少3个字），如「警告封号」vs「警告封号等」
            if (Math.min(user.length(), expected.length()) >= 3
                    && (user.contains(expected) || expected.contains(user))) {
                return true;
            }
            // 纯数字答案允许带单位：答案 7 ← 「7天」
            return expected.matches("\\d+")
                    && user.startsWith(expected)
                    && !user.substring(expected.length()).matches(".*\\d.*");
        }
        return false;
    }
    
    /**
     * 处理GUI物品点击验证码
     * @param playerName 玩家名
     * @param clickedItemName 点击的物品Material名（如"STONE"）
     * @return 验证结果
     */
    public VerificationResult checkGUIClick(String playerName, String clickedItemName) {
        String name = playerName;
        VerificationData vd = verificationData.get(name);
        // ★ 没有题目（旧题已被5秒定时器清掉）时绝不能算通过，
        //   否则超时后随便点一下就绕过验证；已通过的老玩家仍按通过处理（防连点二次出题）
        if (vd == null) {
            return verifiedPlayers.contains(name)
                    ? VerificationResult.VERIFIED
                    : VerificationResult.TIMEOUT;
        }
        if (!VerificationType.GUI.equals(vd.type)) return VerificationResult.PENDING;

        // ★ 30秒未点选 = 超时：不放行，重新出题
        if (vd.isExpired()) {
            verificationData.remove(name);
            generateMathVerification(name);
            return VerificationResult.TIMEOUT;
        }
        
        // ★ 关键修复：点击的物品名必须等于目标物品名才通过
        if (clickedItemName != null && clickedItemName.equals(vd.guiTargets)) {
            vd.completed = true;
            verificationData.remove(name);
            verifiedPlayers.add(name);
            reverifyRequired.remove(name); // 解禁重验已通过
            return VerificationResult.VERIFIED;
        }
        
        // 点击错误物品 → 丢弃本题（上层会重新出题），避免「GUI已关闭但题还在」把玩家卡死
        verificationData.remove(name, vd);
        return VerificationResult.FAILED;
    }

    // ★ 临时缓存玩家未验证的消息（N+1 机制：缓存列表，答对第N题后释放N条）
    public final Map<String, List<String>> pendingMessages = new ConcurrentHashMap<>();

    /** 缓存玩家消息，等验证通过时代为广播 */
    public void cachePendingMessage(String playerName, String message) {
        pendingMessages.computeIfAbsent(playerName, k -> new ArrayList<>()).add(message);
    }

    /** 广播所有缓存的消息（N+1机制：广播缓存的N-1条 + 当前第N条） */
    public void broadcastCachedMessages(String playerName) {
        List<String> messages = pendingMessages.remove(playerName);
        if (messages != null) {
            for (String msg : messages) {
                Bukkit.broadcastMessage(msg);
            }
        }
    }

    /** 清除玩家缓存的消息（验证失败时调用） */
    public void clearPendingMessages(String playerName) {
        pendingMessages.remove(playerName);
    }

    /**
     * 清理过期的验证码（只做内存回收，绝不把玩家标记为已验证；
     * 玩家下一次发言/点击会走 NEED_VERIFICATION 或 TIMEOUT 分支重新出题）
     */
    public void cleanupExpiredVerifications() {
        long now = System.currentTimeMillis();
        verificationData.entrySet().removeIf(e -> {
            if (e.getValue().isExpired() && !e.getValue().completed) {
                return true;
            }
            return false;
        });
    }

    /**
     * 检查玩家是否为新玩家（register_time 在1小时内）
     */
    public boolean isNewPlayerUnder1Hour(Player p) {
        if (p == null || !p.isOnline()) return false;
        try {
            Main mainPlugin = (Main) plugin;
            DatabaseManager db = mainPlugin.getDb();
            if (db == null) return false; // 查不到就不拦截，直接放行
            
            // ★ 第十一批：register_time 秒/毫秒混存（PHP 同步行为秒、
            //   本地注册为毫秒）→ 统一归一化为毫秒。
            //   旧代码无条件 ×1000：对已是毫秒的行会算出巨大负数
            //   elapsed，恒判「新玩家」。
            Object regTimeObj = db.getField(p.getName(), "register_time");
            if (regTimeObj == null) return false; // 没注册记录 → 放行

            long regTimeMs = DurationParser.toMs(
                    ((Number) regTimeObj).longValue());
            if (regTimeMs == 0) return false; // 注册时间为0 → 放行

            long elapsed = System.currentTimeMillis() - regTimeMs;
            boolean isNew = elapsed < 3600000;
            
            // 日志调试：打印注册时间差值
            if (isNew) {
                plugin.getLogger().info("[验证码] 新玩家: " + p.getName() + " 注册" + (elapsed/1000) + "秒前");
            }
            
            return isNew;
        } catch (Exception e) {
            return false; // 出错时默认放行，不卡玩家
        }
    }


    // ==================== 广告机检测 ====================

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean v) {
        enabled = v;
    }


    private static final Pattern URL_PATTERN =
            Pattern.compile(
                    "(?i)"
                    // 1. 标准URL: http://xxx.com/...
                    + "(?:https?://\\S+)"
                    // 2. 点分隔域名: xxx.com, my.site.cn
                    + "|(?:(?:[\\p{L}0-9](?:[\\p{L}0-9\\-]*[\\p{L}0-9])?\\.)+[\\p{L}]{2,})(?:/\\S*)?"
                    // 3. 下划线分隔域名: xxx_com, my_site.cn, 123_ypshidifu.cn
                    + "|(?:[\\p{L}0-9](?:[\\p{L}0-9\\-]*[\\p{L}0-9])?)"
                    + "(?:[_.][\\p{L}0-9](?:[\\p{L}0-9\\-]*[\\p{L}0-9])?)*"
                    + "[_.][\\p{L}]{2,}");
    private static final Pattern DOT_VARIANTS =
            Pattern.compile(
                    "[．。‥…·･﹒]");
    /** 零宽/不可见字符：变形URL归一前剔除（如 baidu.<零宽空格>com） */
    private static final Pattern INVISIBLE =
            Pattern.compile(
                    "[" + UnicodeChars.INVISIBLE_CHARS + "]");
    /** 点周带空白的变形域名：baidu . com（2026-10-08 加强拦截） */
    private static final Pattern SPACED_DOT_URL =
            Pattern.compile(
                    "(?i)(?:[\\p{L}0-9](?:[\\p{L}0-9\\-]*[\\p{L}0-9])?[\\s"
                            + UnicodeChars.IDEOGRAPHIC_SPACE_TEXT + "]*\\.)+[\\s"
                            + UnicodeChars.IDEOGRAPHIC_SPACE_TEXT + "]*[\\p{L}]{2,}");
    private static final Pattern COLOR_CODES =
            Pattern.compile(
                    "§[0-9a-fk-orA-FK-OR]");

    private static final Set<String> FILE_EXT;
    static {
        Set<String> s = new HashSet<>(
                Arrays.asList(
                        "txt", "yml", "yaml",
                        "json", "xml", "java",
                        "class", "jar", "png",
                        "jpg", "jpeg", "gif",
                        "bmp", "svg", "ico",
                        "webp", "mp3", "mp4",
                        "avi", "mkv", "wav",
                        "flac", "ogg", "zip",
                        "rar", "7z", "tar",
                        "gz", "cfg", "conf",
                        "ini", "log", "db",
                        "sql", "sh", "bat",
                        "html", "htm", "css",
                        "js", "md", "pdf",
                        "dll", "so", "exe",
                        "bin", "c", "cpp",
                        "py", "rb", "go",
                        "rs", "kt", "lua",
                        "php", "asp", "jsp"));
        FILE_EXT = Collections.unmodifiableSet(s);
    }

    public ChatFilterManager(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    // ========== 配置加载 ==========

    public void loadConfig() {
        whitelistUrls.clear();
        whitelistPlayers.clear();
        punishmentRules.clear();
        punishmentDurations.clear();
        messages.clear();
        sensitiveWords.clear(); // 重新加载前先清空

        File f = new File(
                new File(plugin.getDataFolder(), "发言规则管控"), "chat.txt");
        f.getParentFile().mkdirs();
        if (!f.exists()) writeDefaultFile(f);
        boolean hasSensitiveSection = false; // 记录文件是否已有敏感词列表节
        try (BufferedReader r =
                     new BufferedReader(
                             new InputStreamReader(
                                     new FileInputStream(f),
                                     StandardCharsets.UTF_8))) {
            String section = "";
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith(UnicodeChars.BOM_TEXT))
                    line = line.substring(1);
                String t = line.trim();

                if (t.isEmpty()
                        || t.startsWith("#"))
                    continue;
                if (t.equals("白名单")
                        || t.equals("白名单:")) {
                    section = "whitelist";
                    continue;
                }
                if (t.equals("处罚规则")
                        || t.equals("处罚规则:")) {
                    section = "punishment";
                    continue;
                }
                if (t.equals("白名单玩家")
                        || t.equals("白名单玩家:")) {
                    section = "players";
                    continue;
                }
                if (t.equals("敏感词列表")
                        || t.equals("敏感词列表:")) {
                    section = "sensitive";
                    hasSensitiveSection = true;
                    continue;
                }
                if (t.contains(":")) {
                    String[] kv = t.split(":", 2);
                    String k = kv[0].trim();
                    String v = kv[1].trim();
                    if (k.equals("启用过滤")
                            || k.equals("enabled")) {
                        enabled = parseBool(v);
                        continue;
                    }

                    if (k.equals("通知管理员")) {
                        notifyAdmin = parseBool(v);
                        continue;
                    }
                    if (k.equals("全服通报")) {
                        notifyAll = parseBool(v);
                        continue;
                    }
                    if (k.equals("禁言时长")) {
                        try {
                            muteDuration =
                                    Integer.parseInt(v);
                        } catch (Exception ignored) {
                        }
                        continue;
                    }
                }
                switch (section) {
                    case "whitelist":
                        whitelistUrls.add(
                                t.toLowerCase());
                        break;
                    case "punishment":
                        String[] parts = t.split(":");
                        if (parts.length >= 2) {
                            try {
                                int cnt =
                                        Integer.parseInt(
                                                parts[0]
                                                        .trim());
                                String type =
                                        parts[1].trim()
                                                .toLowerCase();
                                int dur =
                                        parts.length >= 3
                                                ? Integer.parseInt(
                                                parts[2]
                                                .trim())
                                                : muteDuration;
                                punishmentRules.put(
                                        cnt, type);
                                punishmentDurations.put(
                                        cnt, dur);
                            } catch (Exception ignored) {
                            }
                        }
                        break;
                    case "players":
                        whitelistPlayers.add(t);
                        break;
                    case "sensitive":
                        sensitiveWords.add(t.toLowerCase());
                        break;
                }
            }
        } catch (Exception e) {
            plugin.getLogger().severe(
                    "[Sdf1_chat] 配置加载失败: "
                            + e.getMessage());
        }

        // ★ 配置补全：敏感词列表节缺失时追加预设值
        appendMissingConfigSections(f, hasSensitiveSection);

        // 从消息.txt读取chat_开头的消息
        loadMessages();

        // ★ 人机验证题库与开关/比例/豁免规则（人机验证/验证码题库.md，按 mtime 指纹热更新）
        verificationBank.loadIfChanged(plugin);
    }

    /**
     * 检测 chat.txt 是否缺少配置节，缺失则在文件末尾追加预设内容。
     * 已有该节则跳过补全（不覆盖用户已有配置）。
     */
    private void appendMissingConfigSections(File f, boolean hasSensitiveSection) {
        if (hasSensitiveSection) return; // 已有敏感词列表节，跳过
        // 追加敏感词列表节到文件末尾
        try (PrintWriter pw = new PrintWriter(
                new OutputStreamWriter(
                        new FileOutputStream(f, true),
                        StandardCharsets.UTF_8))) {
            pw.println();
            pw.println("敏感词列表:");
            pw.println("# ★ 以下为自动补全的预设敏感词，可自行增删");
            for (String sw : DEFAULT_SENSITIVE_WORDS) {
                pw.println(sw);
            }
            // 同步到内存
            sensitiveWords.addAll(DEFAULT_SENSITIVE_WORDS.stream().map(String::toLowerCase).toList());
            plugin.getLogger().info("[Sdf1_chat] 配置文件缺少敏感词列表节，已在末尾追加" + DEFAULT_SENSITIVE_WORDS.size() + "条预设");
        } catch (IOException e) {
            plugin.getLogger().warning("[Sdf1_chat] 配置补全写入失败: " + e.getMessage());
        }
    }

    private void loadMessages() {
        File msgFile = new File(
                plugin.getDataFolder(),
                "消息.txt");
        if (!msgFile.exists()) return;
        try (BufferedReader mr =
                     new BufferedReader(
                             new InputStreamReader(
                                     new FileInputStream(
                                             msgFile),
                                     StandardCharsets.UTF_8))) {
            String mline;
            while ((mline = mr.readLine()) != null) {
                mline = mline.trim();
                if (mline.isEmpty()
                        || mline.startsWith("#"))
                    continue;
                // 支持 = 和 : 两种分隔符
                int eqIdx = mline.indexOf('=');
                int coIdx = mline.indexOf(':');
                int splitIdx = -1;
                if (eqIdx >= 0 && coIdx >= 0) {
                    splitIdx = Math.min(eqIdx, coIdx);
                } else if (eqIdx >= 0) {
                    splitIdx = eqIdx;
                } else if (coIdx >= 0) {
                    splitIdx = coIdx;
                }
                if (splitIdx < 0) continue;
                String k = mline.substring(0,
                        splitIdx).trim();
                String v = mline.substring(
                        splitIdx + 1).trim();
                if (k.startsWith("chat_")) {
                    messages.put(k, v);
                }
            }
        } catch (Exception ignored) {
        }
    }


    private void writeDefaultFile(File f) {
        try (PrintWriter pw = new PrintWriter(
                new OutputStreamWriter(
                        new FileOutputStream(f),
                        StandardCharsets.UTF_8))) {
            pw.println("# Sdf1_chat 聊天过滤配置");
            pw.println("启用过滤: " + enabled);
            pw.println("通知管理员: true");
            pw.println("全服通报: false");
            pw.println("禁言时长: 300");
            pw.println();
            pw.println("白名单:");
            pw.println("*.minecraft.net");
            pw.println("baidu.com");
            pw.println("github.com");
            pw.println();
            pw.println("处罚规则:");
            pw.println("1:warn:0");
            pw.println("2:warn:0");
            pw.println("3:mute:300");
            pw.println("5:mute:600");
            pw.println("8:kick:0");
            pw.println("10:ban:0");
            pw.println();
            pw.println("白名单玩家:");
            pw.println();
            pw.println("敏感词列表:");
            pw.println("# 每行一个敏感词，触发后消息仅发送者可见，计数器+1");
            pw.println("# 达到处罚规则中次数后自动处罚并归零计数器");
            for (String sw : DEFAULT_SENSITIVE_WORDS) {
                pw.println(sw);
            }
        } catch (IOException ignored) {
        }
    }

    public void saveConfig() {
        File f = new File(
                new File(plugin.getDataFolder(), "发言规则管控"), "chat.txt");
        f.getParentFile().mkdirs();
        try (PrintWriter pw = new PrintWriter(
                new OutputStreamWriter(
                        new FileOutputStream(f),
                        StandardCharsets.UTF_8))) {
            pw.println("# Sdf1_chat 聊天过滤配置");
            pw.println("通知管理员: " + notifyAdmin);
            pw.println("全服通报: " + notifyAll);
            pw.println("禁言时长: " + muteDuration);
            pw.println();
            pw.println("白名单:");
            for (String u : whitelistUrls)
                pw.println(u);
            pw.println();
            pw.println("处罚规则:");
            for (Map.Entry<Integer, String> entry
                    : punishmentRules.entrySet()) {
                int dur = punishmentDurations
                        .getOrDefault(entry.getKey(),
                                muteDuration);
                pw.println(entry.getKey() + ":"
                        + entry.getValue()
                        + ":" + dur);
            }
            pw.println();
            pw.println("白名单玩家:");
            for (String p : whitelistPlayers)
                pw.println(p);
            pw.println();
            pw.println("敏感词列表:");
            for (String s : sensitiveWords)
                pw.println(s);
        } catch (IOException e) {
            plugin.getLogger().severe(
                    "[Sdf1_chat] 保存失败: "
                            + e.getMessage());
        }
    }

    // ========== 消息 ==========

    public String msg(String key,
                      String... args) {
        String template = messages.getOrDefault(
                key, key);
        for (int i = 0; i < args.length - 1;
             i += 2) {
            template = template.replace(
                    "{" + args[i] + "}",
                    args[i + 1]);
        }
        return template;
    }

    // ========== URL检测 ==========

    private String normalizeMessage(String msg) {
        msg = INVISIBLE.matcher(msg)
                .replaceAll("");
        msg = COLOR_CODES.matcher(msg)
                .replaceAll("");
        msg = DOT_VARIANTS.matcher(msg)
                .replaceAll(".");
        return msg;
    }

    public List<String> extractUrls(
            String message) {
        String normalized =
                normalizeMessage(message);
        List<String> urls = new ArrayList<>();
        Matcher m = URL_PATTERN
                .matcher(normalized);
        while (m.find()) {
            String url = m.group().toLowerCase();
            url = url.replaceAll(
                    "[\\s.,;!?，。；！？、）》」』】"
                            + "\\]\\[\\(（]+$",
                    "");
            if (url.isEmpty()) continue;
            // ★ 28批修复（用户口径「接入illegal_domains.txt，命中的中英文后缀一律拦截」）：
            //   显式协议URL（含 ://，如 http://1.2.3.4/x、https://a.com）无条件收录；
            //   裸域名/下划线 token 必须命中非法域名后缀（含中文后缀：中国/网络/公司…
            //   与英文后缀 com/cn/net…，均来自 illegal_domains.txt）才收录。
            //   —— 修「今天.天气真好啊」被 URL_PATTERN 点分隔支整句匹配为域名而误伤。
            if (!url.contains("://")) {
                String probe = url;
                int slash = probe.indexOf('/');
                if (slash > 0) probe = probe.substring(0, slash);
                if (!containsIllegalDomain(probe)) continue;
            }
            if (!urls.contains(url)) urls.add(url);
        }
        // ★ 变形URL加强（2026-10-08）：点周带空白（baidu . com）压缩空白后再判定；
        //   仅当顶级域命中「非法域名后缀」才收录，避免误伤 "OK. Good" 之类正常英文句子
        Matcher m2 = SPACED_DOT_URL.matcher(normalized);
        while (m2.find()) {
            String token = m2.group();
            if (token.indexOf(' ') < 0 && token.indexOf('\t') < 0
                    && token.indexOf(UnicodeChars.IDEOGRAPHIC_SPACE) < 0) continue;   // 无空白 = 常规域名，上面已提取
            String compact = token.replaceAll("[\\s" + UnicodeChars.IDEOGRAPHIC_SPACE + "]+", "").toLowerCase();
            int dot = compact.lastIndexOf('.');
            if (dot < 0) continue;
            String tld = compact.substring(dot + 1);
            // ★ 第124批：normal 英文句「单词. It/was/is...」被本支误当变形域名（myself. It
            //   → myself.it，it=意大利 ccTLD 在 illegal_domains.txt → 闸3 跳过整句翻译）。
            //   点后 token 若是常见英文句中词（代词/be动词/介词/短连词），它绝不是 TLD → 跳过。
            //   真正的变形域名（baidu . com / google . cn）点后是 com/cn 等，不在句中词表。
            if (COMMON_ENGLISH_SENTENCE_WORDS.contains(tld)) continue;
            if (!illegalDomainSuffixes.contains(tld)) continue;
            if (!urls.contains(compact)) urls.add(compact);
        }
        return urls;
    }

    /**
     * ★ 第124批：常见英文句中词（代词/be动词/介词/短连词/短助动词）。
     *   用于 SPACED_DOT_URL 支排除「单词. It / was not . be」这类正常英文句子
     *   被误当变形域名。这些词同时是 ccTLD（it/is/...）或非法后缀表成员时才需排除，
     *   故表只收「长度为 2~4 且会撞非法后缀」的句中词，避免误放真域名。
     */
    private static final java.util.Set<String> COMMON_ENGLISH_SENTENCE_WORDS = new java.util.HashSet<>(java.util.Arrays.asList(
            "it", "is", "was", "are", "be", "am", "me", "my", "we", "he", "she",
            "us", "an", "as", "at", "by", "do", "go", "if", "in", "of", "on", "or",
            "so", "to", "up", "us", "no", "ok", "hi", "ok", "im", "ive", "id", "ill"));

    public boolean isWhitelisted(String url) {
        String clean = url
                .replaceAll("^https?://", "")
                .toLowerCase();
        int colon = clean.indexOf(':');
        int slash = clean.indexOf('/');
        if (colon > 0 && (slash < 0
                || colon < slash)) {
            clean = clean.substring(0, colon);
        }
        slash = clean.indexOf('/');
        if (slash > 0) {
            clean = clean.substring(0, slash);
        }
        for (String entry : whitelistUrls) {
            String e = entry.toLowerCase().trim();
            if (e.startsWith("*.")) {
                String suffix = e.substring(1);
                if (clean.endsWith(suffix)
                        || clean.equals(
                        suffix.substring(1)))
                    return true;
            } else {
                if (clean.equals(e)
                        || clean.endsWith(
                        "." + e))
                    return true;
            }
        }
        return false;
    }

    /**
     * 判断URL是否应被拦截
     * ★ 28批修复（用户口径）：接入 illegal_domains.txt，命中的中英文后缀一律拦截，其余放行。
     * - 白名单优先放行；
     * - 显式协议URL（含 ://，如 http://a.com、http://1.2.3.4/x）非白名单一律拦截
     *   （IP直链无后缀可查，保持反广告强度）；
     * - 裸域名/下划线 token（如 xxx.com、xxx_com、今天.天气真好啊）：
     *   必须命中非法域名后缀（英文 com/cn/net… 或中文 中国/网络/公司…）才拦截 —— 修误伤。
     */
    public boolean shouldBlockUrl(String url) {
        if (isWhitelisted(url)) return false;
        // 显式协议URL → 非白名单一律拦截（原行为保持）
        if (url.contains("://")) {
            return true;
        }
        // 裸域名/下划线token → 必须命中非法域名后缀才拦截
        String probe = url;
        int slash = probe.indexOf('/');
        if (slash > 0) probe = probe.substring(0, slash);
        return containsIllegalDomain(probe);
    }

    // ==================== 35批修订：IPv4/IPv6 地址检测（加白豁免，其余无条件拦） ====================

    /** IPv4：四段 0-255，前后用非数字边界包住（"1.21.4" 三段版本号不匹配，"1.2.3.4.5" 不匹配） */
    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "(?<![0-9.])(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)"
                    + "(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}(?![0-9]|\\.\\d)");

    /** IPv6 候选：>=1 个冒号的十六进制/冒号/点串（粗取后 isRealIpv6 严格校验，防 12:34:56 时间误伤） */
    private static final Pattern IPV6_CAND = Pattern.compile(
            "(?i)(?:[0-9a-f]{0,4}:){1,}[0-9a-f:.]*");

    /**
     * 提取消息里全部 IPv4/IPv6 地址（严格校验、按出现顺序去重）。
     * IPv4 按 0-255 校验；IPv6 先粗取候选再去尾点后校验组数/::唯一性/组格式，
     * 时间 "12:34:56"、三段冒号串不会误伤；句末句号（"…cbd5."）不吞。
     */
    public java.util.List<String> extractIpAddresses(String msg) {
        java.util.List<String> out = new ArrayList<>();
        if (msg == null || msg.isEmpty()) return out;
        Matcher m4 = IPV4_PATTERN.matcher(msg);
        while (m4.find()) {
            String ip = m4.group();
            if (!out.contains(ip)) out.add(ip);
        }
        Matcher m6 = IPV6_CAND.matcher(msg);
        while (m6.find()) {
            String cand = m6.group();
            // 去尾部句点（英文句号紧跟 IP 时不能因此漏判）
            int end = cand.length();
            while (end > 0 && cand.charAt(end - 1) == '.') end--;
            cand = cand.substring(0, end);
            if (cand.isEmpty() || !isRealIpv6(cand)) continue;
            if (!out.contains(cand)) out.add(cand);
        }
        return out;
    }

    /**
     * 消息是否包含「未加白」的 IPv4/IPv6（35批修订口径，用户原话：
     * 「对加白的ip和玩家不受影响，其它玩家ipv6、ipv4全部无条件拦下来」）。
     * 加白 IP = chat.txt「白名单」节条目（与域名共用同一列表，支持完整 IP 与 *.x.x.x 后缀）；
     * 消息里的 IP 全部加白才放行，出现任何一个未加白 IP 即返回 true。
     * 加白玩家在 onChat 更早的「白名单玩家」早退里豁免，走不到 IP 检测。
     */
    public boolean containsNonWhitelistedIp(String msg) {
        for (String ip : extractIpAddresses(msg)) {
            if (!isWhitelistedIp(ip)) return true;
        }
        return false;
    }

    /**
     * 加白 IP 判定。不复用 isWhitelisted：它按第一个冒号剥「端口」，
     * 对 IPv6（2408:8352::1）会截断成 "2408" 误判未加白 —— 这里不剥端口，
     * 提取出来的 IP 本就不含端口；条目支持完整等值与 *.段 后缀通配。
     */
    private boolean isWhitelistedIp(String ip) {
        if (ip == null || ip.isEmpty()) return false;
        String clean = ip.trim().toLowerCase(java.util.Locale.ROOT);
        for (String entry : whitelistUrls) {
            String e = entry.trim().toLowerCase(java.util.Locale.ROOT);
            if (e.isEmpty()) continue;
            if (e.startsWith("*.")) {
                if (clean.endsWith(e.substring(1))) return true;
            } else if (clean.equals(e)) {
                return true;
            }
        }
        return false;
    }

    /** 候选串是否为合法 IPv6（:: 压缩、末段 IPv4-mapped、%scope 尾巴） */
    private static boolean isRealIpv6(String t) {
        if (t == null || t.isEmpty()) return false;
        String s = t;
        int pct = s.indexOf('%');
        if (pct >= 0) s = s.substring(0, pct);   // fe80::1%eth0
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash); // CIDR 尾巴
        if (s.indexOf(':') < 0) return false;
        int dc = s.indexOf("::");
        if (dc >= 0 && s.indexOf("::", dc + 1) >= 0) return false; // 两个 :: 非法
        String body = dc >= 0
                ? s.substring(0, dc) + ":" + s.substring(dc + 2) : s;
        int groups = 0;
        for (String part : body.split(":", -1)) {
            if (part.isEmpty()) continue;
            if (part.indexOf('.') >= 0) {
                // 末段 IPv4 形态（::ffff:192.168.1.1）→ 按 IPv4 校验，计 2 组
                if (!part.matches("(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)"
                        + "(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}")) return false;
                groups += 2;
            } else {
                if (!part.matches("[0-9a-fA-F]{1,4}")) return false;
                groups++;
            }
            if (groups > 8) return false;
        }
        if (dc >= 0) return groups < 8;  // :: 至少压缩 1 组 -> 显式组 <=7
        return groups == 8;              // 无 :: 必须恰好 8 组
    }

    public boolean isLikelyDomain(String url) {
        int lastDot = url.lastIndexOf('.');
        if (lastDot < 0
                || lastDot >= url.length() - 1)
            return false;
        String ext = url.substring(lastDot + 1)
                .toLowerCase();
        return !FILE_EXT.contains(ext);
    }

    // ========== 玩家操作 ==========

    public boolean isMuted(String name) {
        Long expiry = mutedPlayers.get(name);
        if (expiry == null) return false;
        if (System.currentTimeMillis()
                >= expiry) {
            mutedPlayers.remove(name);
            muteReasons.remove(name);
            muteIssuers.remove(name);
            muteStarts.remove(name);
            clearMuteDb(name);
            // ★ 2026-10-08 用户裁定：玩家已通过人机验证后，禁言到期自动解禁
            //   **不再**吊销验证状态。此前这里调 markReverify 导致
            //   「验证码通过 → 被禁言 → 到期解禁 → 又要重验」的死循环。
            //   2026-10-08 用户裁定再收紧：命令解禁 /chat unmute 与重置 /chat reset
            //   也【不再】吊销——解禁/重置发言违规 与 人机验证 两件事彻底隔开。
            return false;
        }
        return true;
    }

    public String fmtDuration(int seconds) {
        if (seconds <= 0) return "0秒";
        int day = seconds / 86400;
        int hr = (seconds % 86400) / 3600;
        int min = (seconds % 3600) / 60;
        int sec = seconds % 60;
        StringBuilder sb = new StringBuilder();
        if (day > 0) sb.append(day).append("天");
        if (hr > 0)
            sb.append(hr).append("小时");
        if (min > 0)
            sb.append(min).append("分");
        if (sec > 0 || sb.length() == 0)
            sb.append(sec).append("秒");
        return sb.toString();
    }

    /** 处罚类型英文→中文 */
    private String switchPunishType(String type) {
        return switch (type) {
            case "mute" -> "禁言";
            case "kick" -> "踢出服务器";
            case "ban"  -> "封禁";
            case "banip" -> "IP封禁";
            default -> "警告";
        };
    }

    /**
     * 应用处罚规则。返回应用的处罚类型: "warn"/"mute"/"kick"/"ban"/"banip"
     */
    public String applyPunishment(Player player,
                                int violation) {
        return applyPunishment(player, violation,
                "触发敏感词", "系统");
    }

    /**
     * 应用处罚规则（可指定原因和执行人）。
     * 自动通知管理员，kick/ban/banip 全服广播，mute 给详细消息。
     */
    public String applyPunishment(Player player,
                                int violation,
                                String reason,
                                String issuer) {
        String type = "warn";
        int duration = muteDuration;
        int maxRule = 0;
        for (Map.Entry<Integer, String> entry
                : punishmentRules.entrySet()) {
            if (violation >= entry.getKey()
                    && entry.getKey() > maxRule) {
                maxRule = entry.getKey();
                type = entry.getValue();
                duration = punishmentDurations
                        .getOrDefault(
                                entry.getKey(),
                                muteDuration);
            }
        }
        if (type.equals("mute")) {
            if (isMuted(player.getName()))
                return "already_muted";
            long expireMs = System.currentTimeMillis()
                    + (long) duration * 1000L;
            mutedPlayers.put(player.getName(),
                    expireMs);
            muteStarts.put(player.getName(),
                    System.currentTimeMillis());
            if (reason != null && !reason.isEmpty())
                muteReasons.put(player.getName(),
                        reason);
            if (issuer != null && !issuer.isEmpty())
                muteIssuers.put(player.getName(),
                        issuer);
        }
        final String fType = type;
        final int fDur = duration;
        final String fName = player.getName();
        final String fReason = reason != null
                ? reason : "触发敏感词";
        final String fIssuer = issuer != null
                ? issuer : "系统";
        Bukkit.getScheduler().runTask(plugin,
                () -> {
                    Player p = Bukkit.getPlayer(fName);
                    if (p == null) return;
                    long now = System.currentTimeMillis();
                    long endMs = now
                            + (long) fDur * 1000L;
                    String startStr = new SimpleDateFormat(
                            "yyyy年M月d日 HH点mm分")
                            .format(new Date(now));
                    String endStr = new SimpleDateFormat(
                            "yyyy年M月d日 HH点mm分")
                            .format(new Date(endMs));
                    String durStr = fmtDuration(fDur);
                    switch (fType) {
                        case "warn":
                            break;
                        case "mute":
                            p.sendMessage("§c§l你因为" + fReason
                                    + "被" + fIssuer
                                    + "执行禁言" + durStr
                                    + "，处罚开始时间："
                                    + startStr
                                    + " 处罚到期时间："
                                    + endStr);
                            break;
                        case "kick":
                            p.kickPlayer("§c你因" + fReason
                                    + "被踢出服务器");
                            break;
                        case "ban":
                            Bukkit.dispatchCommand(
                                    Bukkit.getConsoleSender(),
                                    "ban " + fName
                                            + " §c" + fReason);
                            break;
                        case "banip":
                            InetSocketAddress addr =
                                    p.getAddress();
                            if (addr != null) {
                                String ip = addr
                                        .getAddress()
                                        .getHostAddress();
                                Bukkit.dispatchCommand(
                                        Bukkit.getConsoleSender(),
                                        "ban-ip " + ip
                                                + " §c" + fReason);
                            }
                            break;
                    }
                    // 非 warn → 按配置通知
                    if (!"warn".equals(fType)) {
                        String typeCn = switchPunishType(fType);
                        // 管理员通知：含具体原因
                        if (notifyAdmin) {
                            String adminMsg = "§c[聊天监控] §f"
                                    + "玩家 " + fName
                                    + " 因" + fReason
                                    + "被" + fIssuer
                                    + "处罚：" + typeCn;
                            if ("mute".equals(fType))
                                adminMsg += " " + durStr;
                            for (Player op :
                                    Bukkit.getOnlinePlayers()) {
                                if (op.hasPermission(
                                        "sdf1.admin")
                                        || op.isOp()) {
                                    op.sendMessage(adminMsg);
                                }
                            }
                        }
                        // 全服公告：只说"违规发言"，不暴露具体违禁词
                        if (notifyAll) {
                            Bukkit.broadcastMessage(
                                    "§c[公告] §f"
                                    + "玩家 " + fName
                                    + " 因违规发言被"
                                    + fIssuer
                                    + "处罚：" + typeCn
                                    + ("mute".equals(fType)
                                            ? " " + durStr
                                            : ""));
                        }
                    }
                });
        return type;
    }

    public void unmutePlayer(String name) {
        mutedPlayers.remove(name);
        muteReasons.remove(name);
        muteIssuers.remove(name);
        muteStarts.remove(name);
        clearMuteDb(name);
        // ★ 解禁≠解除人机验证（2026-10-08 用户裁定，且必须落到代码上）：
        //   解禁只清禁言状态，绝不触碰人机验证（markReverify 调用已移除）。
    }

    /**
     * ★ 显式重置人机验证（2026-10-08 起无内部调用方，保留为对外能力）：
     *   移出已验证名单、清掉挂起的题与缓存消息，下次发言必须重新过人机验证。
     *   注意：unmutePlayer（解禁）/ resetPlayer（重置发言违规）已按用户裁定
     *   与本方法解耦，不再调用。
     */
    public void markReverify(String name) {
        reverifyRequired.add(name);
        verifiedPlayers.remove(name);
        verificationData.remove(name);
        pendingMessages.remove(name);
    }

    /**
     * ★ 豁免规则：第三方 OAuth 授权登录成功（人机验证/验证码题库.md → 豁免规则.oauth授权成功）。
     *   只在 autoLogin 成功之后调用；命中则免掉本次运行期内的人机验证。
     *   解禁重验（reverifyRequired）优先级最高，豁免也压不过。
     */
    public void exemptAfterOAuth(String playerName, String registerType) {
        if (playerName == null || !VerificationBank.isOAuthType(registerType)) return;
        verificationBank.loadIfChanged(plugin);
        if (!verificationBank.isExemptOAuth()) return;
        if (reverifyRequired.contains(playerName)) return;
        verifiedPlayers.add(playerName);
        verificationData.remove(playerName);
        plugin.getLogger().info("[验证码] OAuth(" + registerType + ") 授权成功，按豁免规则免人机验证: " + playerName);
    }

    // ========== 禁言持久化（重启后仍生效） ==========

    /** 禁言指定玩家，到期时间戳为 expireMs（绝对毫秒） */
    public void mutePlayer(String name, long expireMs,
                           String reason) {
        mutedPlayers.put(name, expireMs);
        if (reason != null && !reason.isEmpty())
            muteReasons.put(name, reason);
        persistMute(name, expireMs, reason);
        plugin.getLogger().info(
                "[聊天] 已禁言 " + name + " 至 "
                        + new java.util.Date(expireMs));
    }

    private void persistMute(String name, long expireMs,
                             String reason) {
        try {
            Main mainPlugin = (Main) plugin;
            DatabaseManager db = mainPlugin.getDb();
            if (db == null) return;
            db.setField(name, "muted_until", expireMs);
            db.setField(name, "mute_reason",
                    reason == null ? "" : reason);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void clearMuteDb(String name) {
        try {
            Main mainPlugin = (Main) plugin;
            DatabaseManager db = mainPlugin.getDb();
            if (db == null) return;
            db.setField(name, "muted_until", 0);
            db.setField(name, "mute_reason", "");
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    /** 插件启动时从数据库加载仍有效的禁言 */
    public void loadMutes() {
        try {
            Main mainPlugin = (Main) plugin;
            DatabaseManager db = mainPlugin.getDb();
            if (db == null) return;
            for (Object[] row : db.getActiveMutes()) {
                String name = (String) row[0];
                long expire = (Long) row[1];
                String reason = (String) row[2];
                mutedPlayers.put(name, expire);
                if (reason != null
                        && !reason.isEmpty())
                    muteReasons.put(name, reason);
            }
            if (!mutedPlayers.isEmpty())
                plugin.getLogger().info(
                        "[聊天] 已加载 " + mutedPlayers.size()
                                + " 条有效禁言");
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public String getMuteReason(String name) {
        return muteReasons.get(name);
    }

    public String getMuteIssuer(String name) {
        return muteIssuers.get(name);
    }

    /** 返回禁言开始时间戳(ms)，未禁言返回 0 */
    public long getMuteStart(String name) {
        Long s = muteStarts.get(name);
        return s != null ? s : 0;
    }

    /** 返回当前仍有效的禁言到期时间戳(ms)，已过期或未禁言返回 0 */
    public long getMuteExpire(String name) {
        Long expiry = mutedPlayers.get(name);
        if (expiry == null) return 0;
        if (System.currentTimeMillis() >= expiry) return 0;
        return expiry;
    }

    public void resetPlayer(String name) {
        mutedPlayers.remove(name);
        muteReasons.remove(name);
        muteIssuers.remove(name);
        muteStarts.remove(name);
        violationCount.remove(name);
        clearMuteDb(name); // 同步清 DB 的 muted_until，避免重启后禁言复活
        // ★ 2026-10-08 用户裁定：「重置发言违规」与「重置人机验证」彻底隔开——
        //   这里只清禁言与违规计数，不再调用 markReverify，
        //   人机验证状态（verifiedPlayers/reverifyRequired 等）原样保留。
    }

    /**
     * 下一次违规真正会吃到的处罚描述（命中时给玩家预告），
     * 没达到任何处罚阈值时返回 null。
     * ★ 2026-10-08 修正（用户反馈「不是每次违规都罚15分钟，要按规则配置」）：
     *   旧实现取「大于当前计数的下一个阈值」（k > violation），
     *   但 applyPunishment 的判据是 violation >= 阈值 取最高档——
     *   例如规则 3:mute:300 / 6:mute:900 时，第3次违规实际按第3档禁言5分，
     *   旧预告却已跳到第6档「禁言15分」，且第4、5次也一直报15分，
     *   预告与实际处罚长期对不上。这里改为按与 applyPunishment 完全相同的
     *   判据，计算「计数 + 1」时真正命中的那一档，时长取该档配置。
     * 另：文案只报处罚档位、不带「第 N 次违规」前缀——
     *   否则与上一行的「本次为第 N 次违规」并列会被读成计数跳号。
     */
    public String nextPunishHint(int violation) {
        int target = violation + 1; // 下一次违规时的计数
        int bestKey = Integer.MIN_VALUE;
        for (Integer k : punishmentRules.keySet()) {
            if (k <= target && k > bestKey) {
                bestKey = k; // 与 applyPunishment 同款：violation >= 阈值 取最高档
            }
        }
        if (bestKey == Integer.MIN_VALUE) {
            return null; // 尚未达到任何处罚阈值
        }
        String type = punishmentRules.get(bestKey);
        int dur = punishmentDurations.getOrDefault(bestKey, muteDuration);
        String cn = switchPunishType(type);
        if ("mute".equals(type)) {
            cn += " " + fmtDuration(dur);
        }
        return cn;
    }

    public boolean isPlayerWhitelisted(
            String name) {
        return whitelistPlayers.contains(name);
    }

    public boolean isNotifyAdmin() {
        return notifyAdmin;
    }

    public boolean isNotifyAll() {
        return notifyAll;
    }

    public int getViolationCount(String name) {
        return violationCount
                .getOrDefault(name, 0);
    }

    public void incrementViolation(
            String name) {
        violationCount.put(name,
                getViolationCount(name) + 1);
    }

    public List<String> getWhitelistUrls() {
        return whitelistUrls;
    }

    public List<String> getSensitiveWords() {
        return sensitiveWords;
    }

    public Set<String> getWhitelistPlayers() {
        return whitelistPlayers;
    }

    public Map<Integer, String>
    getPunishmentRules() {
        return punishmentRules;
    }

    public Map<Integer, Integer>
    getPunishmentDurations() {
        return punishmentDurations;
    }

    public Map<String, Long>
    getMutedPlayers() {
        return mutedPlayers;
    }

    public void setNotifyAdmin(boolean v) {
        notifyAdmin = v;
    }

    public void setNotifyAll(boolean v) {
        notifyAll = v;
    }

    public void setMuteDuration(int v) {
        muteDuration = v;
    }

    public void addUrl(String url) {
        whitelistUrls.add(
                url.toLowerCase().trim());
        saveConfig();
    }

    public boolean removeUrl(String url) {
        boolean r = whitelistUrls.remove(
                url.toLowerCase().trim());
        saveConfig();
        return r;
    }

    public void addSensitiveWord(String word) {
        sensitiveWords.add(word.toLowerCase().trim());
        saveConfig();
    }

    public boolean removeSensitiveWord(String word) {
        boolean r = sensitiveWords.remove(word.toLowerCase().trim());
        saveConfig();
        return r;
    }

    public void addWhitelistPlayer(
            String name) {
        whitelistPlayers.add(name);
        saveConfig();
    }

    public boolean removeWhitelistPlayer(
            String name) {
        boolean r =
                whitelistPlayers.remove(name);
        saveConfig();
        return r;
    }

    public void cleanExpired() {
        long now = System.currentTimeMillis();
        mutedPlayers.entrySet().removeIf(
                e -> e.getValue() <= now);
    }

    private boolean parseBool(String v) {
        String s = v.toLowerCase().trim();
        return s.equals("true")
                || s.equals("on")
                || s.equals("yes")
                || s.equals("1")
                || s.contains("开启")
                || s.contains("启用")
                || s.contains("是");
    }

    // ==================== 广告机检测 ====================

    /**
     * 检查消息是否包含第三方推广内容（邮件、游戏内推广等）
     */
    public boolean isAdvertisingContent(String msg) {
        String lower = msg.toLowerCase();
        // 检测关键词
        String[] keywords = {"群", "群号", "QQ", "qq群", "加群", "交流群", "服务器", "开服", "联机", "白嫖", "免费送", "折扣", "打折", "代充", "充值优惠", "外挂", "脚本", "辅助", "破解"};
        for (String kw : keywords) {
            if (lower.contains(kw)) return true;
        }
        return false;
    }

    /**
     * 记录玩家发送链接的行为，检测广告机
     * @return 如果检测到广告机返回true
     */
    public boolean checkAdBotBehavior(String playerName, String msg) {
        long now = System.currentTimeMillis();
        
        // 提取URL
        List<String> urls = extractUrls(msg);
        if (urls.isEmpty()) return false;
        
        // 检查是否全部非白名单
        boolean hasNonWhitelisted = false;
        for (String url : urls) {
            if (!isWhitelisted(url)) {
                hasNonWhitelisted = true;
                break;
            }
        }
        if (!hasNonWhitelisted) return false;
        
        // 检查是否包含推广关键词
        if (!isAdvertisingContent(msg)) return false;
        
        // 记录链接发送时间
        linkSendHistory.computeIfAbsent(playerName, k -> new ArrayList<>()).add(now);
        
        // 清理超过10分钟前的记录
        List<Long> history = linkSendHistory.get(playerName);
        history.removeIf(t -> (now - t) > 600000);
        
        // 10分钟内发送超过3次非白名单链接 → 广告机
        if (history.size() >= 3) {
            linkSendHistory.remove(playerName);
            return true; // 检测到广告机
        }
        
        return false;
    }

    /**
     * 标记玩家活跃（用于挂机检测）
     */
    public void markPlayerActive(String playerName) {
        playerLastActiveTime.put(playerName, System.currentTimeMillis());
    }

    /**
     * 检查玩家是否长时间挂机（超过5分钟）
     */
    public boolean isPlayerIdle(String playerName, long idleThresholdMs) {
        Long lastActive = playerLastActiveTime.get(playerName);
        if (lastActive == null) return true;
        return (System.currentTimeMillis() - lastActive) > idleThresholdMs;
    }

    /**
     * 发送管理员通知邮件
     */
    public void sendAdminNotification(String subject, String body) {
        // 异步发送，不阻塞主线程
        org.bukkit.Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                EmailManager emailMgr = ((Main) plugin).getEmail();
                if (emailMgr != null) {
                    emailMgr.sendBody(adminEmail, subject, body);
                    plugin.getLogger().info("[广告机检测] 已发送管理员通知: " + subject);
                }
            } catch (Exception e) {
                plugin.getLogger().warning("[广告机检测] 发送管理员通知失败: " + e.getMessage());
            }
        });
    }

    // ==================== 非法域名后缀管理 ====================

    /**
     * 加载非法域名后缀配置文件（支持热更新）
     * 配置文件: plugins/Sdf1_login/illegal_domains.txt
     * 每行一个后缀，如: com, cn, test 等
     */
    public void loadIllegalDomains() {
        illegalDomainSuffixes.clear();
        File f = new File(plugin.getDataFolder(), "illegal_domains.txt");
        if (!f.exists()) {
            plugin.getLogger().info("[非法域名] 配置文件不存在，已加载默认内置后缀");
            // 内置默认后缀作为兜底
            for (String s : new String[]{"com", "cn", "net", "org", "io", "xyz", "top", "club", "site", "online", "store", "tech", "info", "biz"}) {
                illegalDomainSuffixes.add(s.toLowerCase());
            }
            return;
        }
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                // 去掉可能的 * 前缀
                String suffix = line.replaceFirst("^\\*", "").toLowerCase();
                if (!suffix.isEmpty()) {
                    illegalDomainSuffixes.add(suffix);
                }
            }
            plugin.getLogger().info("[非法域名] 已加载 " + illegalDomainSuffixes.size() + " 个非法后缀（来自配置文件）");
        } catch (Exception e) {
            plugin.getLogger().warning("[非法域名] 加载失败，使用内置默认后缀: " + e.getMessage());
            // 加载失败时用内置兜底
            for (String s : new String[]{"com", "cn", "net", "org", "io", "xyz", "top", "club", "site", "online", "store", "tech", "info", "biz"}) {
                illegalDomainSuffixes.add(s.toLowerCase());
            }
        }
    }

    /**
     * 检查名称是否包含非法域名格式（如 baidu_com, mysite.cn 等）
     */
    public boolean containsIllegalDomain(String name) {
        if (name == null || name.isEmpty()) return false;
        String lowerName = name.toLowerCase();
        
        // 支持两种格式：1) dot分隔 xxx.com  2) underscore分隔 xxx_com
        for (String separator : new String[]{".", "_"}) {
            int idx = lowerName.lastIndexOf(separator);
            if (idx < 0) continue;
            
            String suffix = lowerName.substring(idx + 1);
            
            // 去掉可能的前缀嵌套
            if (suffix.contains(separator)) {
                suffix = suffix.substring(suffix.lastIndexOf(separator) + 1);
            }
            
            for (String domainSuffix : illegalDomainSuffixes) {
                if (suffix.equals(domainSuffix) && !suffix.isEmpty()) {
                    // 前面必须有主体部分（排除纯后缀如 .com 本身）
                    String before = lowerName.substring(0, idx);
                    if (!before.isEmpty() && before.length() >= 2) {
                        return true;
                    }
                }
            }
        }
        
        return false;
    }

    /**
     * 检查消息是否包含敏感词
     * ★ 第64批修复（#333）：归一化后匹配，防止 "s.b" / "s b" / "s*b" 绕过
     *   归一化：去除空格、点号、连字符、星号、下划线、斜杠等分隔符
     *   "s.b" / "s b" / "s*b" / "s_b" 全部归一化为 "sb" 再匹配
     *   短 ASCII 词（≤3 字符，如 "sb"/"cao"）用词边界正则防误匹配
     *   （"is bad"→"isbad" 含 "sb" 子串，词边界可排除）
     *   白名单URL不受影响（URL在 extractUrls/shouldBlockUrl 单独处理，不走这里）
     * @return 匹配到的敏感词列表（空列表表示无匹配）
     */
    public List<String> checkSensitiveWords(String msg) {
        if (msg == null || msg.isEmpty() || sensitiveWords.isEmpty())
            return Collections.emptyList();
        String lower = msg.toLowerCase();
        // ★ 第65批修复（#339）：归一化扩展 + 叠词压缩
        //   分隔符：空格、点号、连字符、星号、下划线、斜杠、反斜杠、反引号、中点号、波浪线
        //   "c`n`m" → "cnm", "s·b" → "sb", "s~b" → "sb"
        String normalized = lower.replaceAll("[\\s.\\-*_/\\\\`·~]", "");
        // ★ 叠词压缩：连续重复字母 → 单字母
        //   "ssbb" → "sb", "ccnnmm" → "cm", "sssb" → "sb"
        //   逐字符扫描：同字母连续出现则跳过
        StringBuilder compressed = new StringBuilder();
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (i > 0 && c == normalized.charAt(i - 1)) continue; // 跳过重复字母
            compressed.append(c);
        }
        String compact = compressed.toString();
        List<String> matched = new ArrayList<>();
        for (String sw : sensitiveWords) {
            if (sw.isEmpty()) continue;
            if (sw.length() <= 3 && sw.matches("[a-z]+")) {
                // 短 ASCII 词：词边界正则，只在独立出现时匹配
                // 归一化后 "sb你" → "sb" 后跟中文（非 a-z）→ 匹配；"isbad" → "sb" 前后都是 a-z → 不匹配
                java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                    "(?<![a-z])" + java.util.regex.Pattern.quote(sw) + "(?![a-z])");
                if (p.matcher(normalized).find() || p.matcher(compact).find()) {
                    matched.add(sw);
                }
            } else {
                // 长词或中文词：原文、归一化文本、压缩文本各查一次
                // 原文查：保持原有行为（"fuck you" 直接含 "fuck"）
                // 归一化查：捕获 "s.h.i.t" → "shit" 等分隔符变体
                // 压缩查：捕获 "shhhiitt" → "shit" 等叠词变体
                if (lower.contains(sw) || normalized.contains(sw) || compact.contains(sw)) {
                    matched.add(sw);
                }
            }
        }
        return matched;
    }

    /** 重置玩家违规计数 */
    public void resetViolationCount(String name) {
        violationCount.remove(name);
    }

    /**
     * 定时检查空闲玩家
     */
    public void checkIdlePlayers() {
        long idleThreshold = 5 * 60 * 1000L; // 5分钟
        org.bukkit.Bukkit.getOnlinePlayers().forEach(p -> {
            if (isPlayerIdle(p.getName(), idleThreshold)) {
                // 不再发送空闲消息，仅刷新计时
                playerLastActiveTime.put(p.getName(), System.currentTimeMillis()); // 刷新计时
            }
        });
    }
}

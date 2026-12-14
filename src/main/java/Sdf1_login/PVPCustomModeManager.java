package Sdf1_login;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import org.bukkit.entity.Player;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * PVP 自定义模式管理器（pvp.md 第一关，2026-11-10）
 *
 * /pvp join custom 开启 CLI 菜单，6 项配置均可自定义：
 *   1. 是否强制装备（1位玩家选了后面的玩家是否还能继续选）
 *   2. 是否开启道具（满足条件后发放道具）
 *   3. 多少击杀换新装备
 *   4. 破坏放置方块
 *   5. 盾牌开关
 *   6. 徒手模式（不发任何装备，和强制装备是一对，必须全开）
 *
 * 默认搭配（pvp.md）：
 *   强制装备=是 / 道具开启=双杀给火焰弹,5杀换新装+新装备 / 破坏放置=允许 /
 *   盾牌=默认关 / 徒手=关 / 换装阈值=5
 *
 * 交互风格完全对齐领地 CLI（AreaCLIManager.showConfigPage）：
 *   - 每个配置项清清楚楚列成一行：名称 + 当前值 + [+1]/[-1] 可点击按钮，点击即切换（不拉起聊天栏）
 *   - 所有选项最下面就俩按钮：恢复出厂 / 开始游戏
 *   - 击杀换装项的 [+1]/[-1] 为数值 ±1
 *   - 聊天框输入 值/数字 仍可精确调整（领地同款兜底）；输入 取消 随时退出
 */
public class PVPCustomModeManager {

    private final Main plugin;

    /** 6 项配置的默认值（pvp.md 默认搭配） */
    public static final boolean DEF_FORCE_EQUIP = true;   // 强制装备=是
    public static final boolean DEF_ITEMS_ON = true;      // 道具开启（双杀火焰弹+5杀换新装）
    public static final int    DEF_KILLS_TO_SWAP = 5;     // 多少击杀换新装备=5
    public static final boolean DEF_BLOCK_BREAK_PLACE = true; // 破坏放置方块=允许
    public static final boolean DEF_SHIELD_ON = false;    // 盾牌开关=默认关
    public static final boolean DEF_BARE_HANDS = false;   // 徒手模式=关

    /** 配置项中文名（CLI 菜单展示用） */
    public static final String[] OPTION_NAMES = {
            "强制装备", "道具开启", "击杀换装", "破坏放置方块", "盾牌模式", "徒手模式", "房间类型", "指定种子", "观赏模式", "附魔"
    };

    /** 盾牌三态（第121批）：关=禁盾/自由=中间值(玩家自选装不装)/开=强制装盾 */
    public enum ShieldMode { OFF, FREE, ON }

    /** 房间类型（第121批续16）：public=公开房(现状) / private=私人房(独立世界+5分钟清场+/tpahere邀请) */
    public enum RoomType { PUBLIC, PRIVATE }

    /** ★ 附魔三态：OFF=统一不附魔 / FREE=自由选定(玩家GUI自选) / ON=统一附魔 */
    public enum SpellMode { OFF, FREE, ON }

    /** 当前正在配置的玩家 → 配置快照 */
    public static class CustomConfig {
        public boolean forceEquip = DEF_FORCE_EQUIP;
        public boolean itemsOn = DEF_ITEMS_ON;
        public int killsToSwap = DEF_KILLS_TO_SWAP;
        public boolean blockBreakPlace = DEF_BLOCK_BREAK_PLACE;
        /** 第121批：盾牌三态。OFF=禁盾(强制=关时全员发超冷盾), FREE=中间值(玩家自选), ON=强制开盾 */
        public ShieldMode shieldMode = ShieldMode.OFF;
        /** 旧字段兼容（等价于 shieldMode==ON），供未迁移的调用点 */
        public boolean isShieldOn() { return shieldMode == ShieldMode.ON; }
        public boolean bareHands = DEF_BARE_HANDS;
        /** 第121批续16：房间类型。默认 PUBLIC（现状），选 PRIVATE 走独立私人房世界（5分钟清场+/tpahere邀请） */
        public RoomType roomType = RoomType.PUBLIC;
        /** 2026-12-04 指定种子：null=随机（防背图现状）；非 null=固定种子（地形确定，适合练固定图/复现对局） */
        public Long seed = null;
        /** ★ 2026-12-09 观赏模式：true=仅观赏地形，不得互掐（--look / -lk） */
        public boolean look = false;
        /** ★ 2026-12-10 专属武器：tool为数组时解析，指定武器直接发放不经过GUI */
        public java.util.List<String> specifiedWeapons = new java.util.ArrayList<>();
        /** ★ 2026-12-11 自定义盔甲：true=按头盔/胸甲/裤子/鞋子发放，false=不发 */
        public boolean customArmor = false;
        public String armorHelmet = "";
        public String armorChestplate = "";
        public String armorLeggings = "";
        public String armorBoots = "";
        /** ★ 2026-12-11 装备升级：是否启用 */
        public boolean armorUpgradeEnabled = false;
        /** ★ 升级条件击杀数 */
        public int armorUpgradeKills = 0;
        /** ★ 升级规则：阶段号→盔甲描述（如 1→"铁质套装", 2→"铁质套装+保护1附魔"） */
        public java.util.Map<Integer, String> armorUpgradeRules = new java.util.LinkedHashMap<>();
        /** ★ 被击杀是否归零升级进度（击杀数清零重来） */
        public boolean armorUpgradeResetOnDeath = false;
        /** ★ 2026-12-13 附魔三态：OFF=统一不附魔 / FREE=自由选定 / ON=统一附魔 */
        public SpellMode spellMode = SpellMode.FREE;

        public String describe() {
            // ★ 第120批：统一「是/否」用词，与 CLI 展示和按钮标签一致；盾牌改三态文案
            // ★ 种子码不向玩家显示（防背图），只显示"随机"或"指定"
            return "强制装备=" + (forceEquip ? "是" : "否")
                    + " 道具开启=" + (itemsOn ? "是" : "否")
                    + " 击杀换装=" + killsToSwap
                    + " 破坏放置方块=" + (blockBreakPlace ? "是" : "否")
                    + " 盾牌模式=" + shieldModeLabel()
                    + " 徒手模式=" + (bareHands ? "是" : "否")
                    + " 房间类型=" + roomTypeLabel()
                    + " 种子=" + (seed == null ? "随机" : "指定")
                    + " 观赏模式=" + (look ? "是" : "否")
                    + " 专属武器=" + (specifiedWeapons.isEmpty() ? "无" : String.join("、", specifiedWeapons))
                    + " 附魔=" + spellModeLabel();
        }

        /** 控制台日志用：显示真实种子码 */
        public String describeForLog() {
            return "强制装备=" + (forceEquip ? "是" : "否")
                    + " 道具开启=" + (itemsOn ? "是" : "否")
                    + " 击杀换装=" + killsToSwap
                    + " 破坏放置方块=" + (blockBreakPlace ? "是" : "否")
                    + " 盾牌模式=" + shieldModeLabel()
                    + " 徒手模式=" + (bareHands ? "是" : "否")
                    + " 房间类型=" + roomTypeLabel()
                    + " 种子=" + (seed == null ? "随机" : String.valueOf(seed))
                    + " 观赏模式=" + (look ? "是" : "否")
                    + " 专属武器=" + (specifiedWeapons.isEmpty() ? "无" : String.join("、", specifiedWeapons))
                    + " 附魔=" + spellModeLabel();
        }

        /** 盾牌三态文案：关/自由/开 */
        private String shieldModeLabel() {
            switch (shieldMode) {
                case ON: return "开";
                case FREE: return "自由";
                case OFF:
                default: return "关";
            }
        }

        /** 房间类型文案：公开/私人 */
        private String roomTypeLabel() {
            return roomType == RoomType.PRIVATE ? "私人" : "公开";
        }

        /** 附魔三态文案：统一附魔/自由选定/统一不附魔 */
        private String spellModeLabel() {
            switch (spellMode) {
                case ON: return "统一附魔";
                case OFF: return "统一不附魔";
                case FREE:
                default: return "自由选定";
            }
        }
    }

    private final Map<String, CustomConfig> configs = new HashMap<>();
    /** ★ 2026-12-13 懒重载：配置文件 mtime 追踪（运维改文件即生效，无需重启） */
    private long lastConfigMtime = 0L;
    private boolean configMtimeChecked = false;

    // ===== 第123批问题2：password 房挂接模式 =====
    /** 玩家名 → 该玩家 custom 菜单配置完成后应创建的 password 房密码；
     *  null/不含 = 普通 /pvp join custom（菜单 start 走 joinArena 通用链）。 */
    private final Map<String, String> passwordPendingPwd = new HashMap<>();

    public PVPCustomModeManager(Main plugin) {
        this.plugin = plugin;
    }

    /** 开启自定义配置流程：发标题 + 默认搭配 + 全部选项 + 底部俩按钮 */
    public void openCustomMenu(Player p) {
        String name = p.getName();
        // ★ 2026-12-04：putIfAbsent——单指令旗标预填（presetConfig）后再开菜单时不被默认值覆盖
        configs.putIfAbsent(name, new CustomConfig());
        renderMenu(p);
    }

    /**
     * 第123批问题2：password 房挂接模式入口。
     * 房主 `/pvp join password <pwd> custom` 时调用：挂起 password 密码，
     * 开 custom 菜单强制房间类型=私人；配置完成点 [开始游戏] 后由 start()
     * 转出 createPasswordRoom 真正开房（此时才把配置应用到私人房世界）。
     */
    public void openCustomMenuForPassword(Player p, String pwd) {
        String name = p.getName();
        passwordPendingPwd.put(name, pwd == null ? "" : pwd);
        CustomConfig cfg = new CustomConfig();
        cfg.roomType = RoomType.PRIVATE; // password 房强制私人
        configs.put(name, cfg);
        renderMenu(p);
        p.sendMessage(Component.text("§7提示: 此菜单为私人陪练(password)房配置，"
                + "房间类型已锁定为§b私人§7，配置完成点[开始游戏]将创建带密码的私人房间。"));
    }

    /** 渲染整个 CLI 菜单（领地 showConfigPage 风格：一页全列 + 底部俩按钮） */
    private void renderMenu(Player p) {
        String name = p.getName();
        CustomConfig cfg = configs.get(name);
        if (cfg == null) return;

        p.sendMessage(Component.text("\n§6§l═══════ PVP自定义模式 ═══════\n"));
        p.sendMessage(Component.text("§7默认搭配：强制装备=是 道具开启=双杀火焰弹+5杀换新装 "
                + "破坏放置方块=允许 盾牌=默认关 徒手模式=关"));

        // 6 个配置项：每项一行，[+1]/[-1] 点击直接切换（不拉起聊天栏）
        for (int i = 0; i < OPTION_NAMES.length; i++) {
            renderOption(p, cfg, i);
        }

        p.sendMessage(Component.text("§7提示: 点击按钮直接切换；输入 §c取消 §7随时退出"));

        // 所有选项最下面就俩按钮：恢复出厂 / 开始游戏
        p.sendMessage(Component.empty()
                .append(Component.text("§a[恢复出厂] ")
                        .clickEvent(ClickEvent.runCommand("/pvp custom reset"))
                        .hoverEvent(HoverEvent.showText(
                                Component.text("§e点击恢复默认搭配"))))
                .append(Component.text("§a[开始游戏] ")
                        .clickEvent(ClickEvent.runCommand("/pvp custom start"))
                        .hoverEvent(HoverEvent.showText(
                                Component.text("§e点击按当前配置进入PVP竞技场")))));
        p.sendMessage(Component.text("§7§l───────────────────────────────"));
    }

    /** 单个配置项一行：名称 + 当前值 + [+1]/[-1] 可点击按钮 */
    private void renderOption(Player p, CustomConfig cfg, int step) {
        String cur = currentValue(cfg, step);
        Component line = Component.empty()
                .append(Component.text("§a" + OPTION_NAMES[step] + ": §f" + cur + " "));
        if (step == 2) {
            // 击杀换装：数值项，[+1]/[-1] 按钮建议输入 新值（点击即填入聊天框，回车生效）
            // ★ 第120批：同是/否按钮，拆成独立 Component 防 clickEvent 链式覆盖。
            Component btnPlus = Component.text("§a[+1] ")
                    .clickEvent(ClickEvent.suggestCommand(
                            String.valueOf(Math.max(2, Math.min(64, cfg.killsToSwap + 1)))))
                    .hoverEvent(HoverEvent.showText(Component.text("§e点击+1")));
            Component btnMinus = Component.text("§c[-1] ")
                    .clickEvent(ClickEvent.suggestCommand(
                            String.valueOf(Math.max(2, cfg.killsToSwap - 1))))
                    .hoverEvent(HoverEvent.showText(Component.text("§e点击-1")));
            line = line.append(btnPlus).append(btnMinus);
        } else if (step == 4) {
            // ★ 第121批续2：盾牌三态「关/自由/开」——三档按钮全部独立 Component 后 append，
            //   标签与展示文案（currentValue: 关/自由/开）一一对应，彻底消除
            //   「按钮写 是/否、参数发 on/off」的语义错位。
            //   ★ 与 120 批同根因防护：每个按钮单独构造、各自挂 clickEvent，
            //   绝不 .append 后再链式 .clickEvent（会被父组件覆盖）。
            //   参数 parseShieldMode 接受 开/关/自由/on/off/free 等中英变体，
            //   此处用中文值（与展示文案一致，最直观）。
            Component btnOff = Component.text("§c[关] ")
                    .clickEvent(ClickEvent.runCommand(
                            "/pvp custom set " + OPTION_KEYS[step] + " 关"))
                    .hoverEvent(HoverEvent.showText(Component.text("§e全员不可用盾牌（超长冷却）")));
            Component btnFree = Component.text("§b[自由] ")
                    .clickEvent(ClickEvent.runCommand(
                            "/pvp custom set " + OPTION_KEYS[step] + " 自由"))
                    .hoverEvent(HoverEvent.showText(Component.text("§e玩家自选是否装配盾牌")));
            Component btnOn = Component.text("§a[开] ")
                    .clickEvent(ClickEvent.runCommand(
                            "/pvp custom set " + OPTION_KEYS[step] + " 开"))
                    .hoverEvent(HoverEvent.showText(Component.text("§e全员必须使用盾牌（冷却交还原版破盾）")));
            line = line.append(btnOff).append(btnFree).append(btnOn);
        } else if (step == 6) {
            // ★ 第121批续16：房间类型「公开/私人」——两档独立 Component，与 120/121 批同根因防护。
            //   参数发中文「公开/私人」（与展示文案一致），parseRoomType 同时接受 public/private 英文变体。
            Component btnPublic = Component.text("§a[公开] ")
                    .clickEvent(ClickEvent.runCommand(
                            "/pvp custom set " + OPTION_KEYS[step] + " 公开"))
                    .hoverEvent(HoverEvent.showText(Component.text("§e公开房间：进 pvp_arena_* 公共世界，任何人可加入")));
            Component btnPrivate = Component.text("§b[私人] ")
                    .clickEvent(ClickEvent.runCommand(
                            "/pvp custom set " + OPTION_KEYS[step] + " 私人"))
                    .hoverEvent(HoverEvent.showText(Component.text("§e私人房间：独立 pvp_private_<房主> 世界 + 5 分钟清场 + /tpahere 邀请")));
            line = line.append(btnPublic).append(btnPrivate);
        } else if (step == 7) {
            // ★ 2026-12-04 指定种子：显示当前种子（随机/数字），[随机]一键恢复随机；
            //   指定具体数字走 /pvp custom set seed <数字>（聊天框输入，回车生效）
            Component btnRandom = Component.text("§b[随机] ")
                    .clickEvent(ClickEvent.runCommand(
                            "/pvp custom set seed 随机"))
                    .hoverEvent(HoverEvent.showText(Component.text("§e恢复随机地形（防背图）")));
            line = line.append(btnRandom);
        } else if (step == 9) {
            // ★ 2026-12-14 附魔三态「统一附魔/自由选定/统一不附魔」——三档按钮全部独立 Component
            Component btnOn = Component.text("§a[统一附魔] ")
                    .clickEvent(ClickEvent.runCommand(
                            "/pvp custom set " + OPTION_KEYS[step] + " on"))
                    .hoverEvent(HoverEvent.showText(Component.text("§e全员强制附魔")));
            Component btnFree = Component.text("§b[自由选定] ")
                    .clickEvent(ClickEvent.runCommand(
                            "/pvp custom set " + OPTION_KEYS[step] + " free"))
                    .hoverEvent(HoverEvent.showText(Component.text("§e玩家自选是否附魔")));
            Component btnOff = Component.text("§c[统一不附魔] ")
                    .clickEvent(ClickEvent.runCommand(
                            "/pvp custom set " + OPTION_KEYS[step] + " off"))
                    .hoverEvent(HoverEvent.showText(Component.text("§e全员强制不附魔")));
            line = line.append(btnOn).append(btnFree).append(btnOff);
        } else {
            // 是/否项（step 0/1/3/5）：按钮点击即执行 /pvp custom set <项> <值>，直接切换（不拉起聊天栏）
            // ★ 第120批根因：原写法 line.append(text("[是]").clickEvent(on).hover(...).append(text("[否]")).clickEvent(off))
            //   中 .append() 返回父组件，后续 .clickEvent(off) 会覆盖父组件(即[是])的点击事件，
            //   导致点[是]也执行 off → 日志只有 off 没有 on → 永远渲染「否」。
            //   修复：[是]/[否] 拆成两个独立 Component，各自挂 clickEvent 后再 append。
            //   参数用 ASCII on/off（parseBool 接受），绕开中文传输不可靠问题。
            Component btnYes = Component.text("§a[是] ")
                    .clickEvent(ClickEvent.runCommand(
                            "/pvp custom set " + OPTION_KEYS[step] + " on"))
                    .hoverEvent(HoverEvent.showText(Component.text("§e点击切换为「是」")));
            Component btnNo = Component.text("§c[否] ")
                    .clickEvent(ClickEvent.runCommand(
                            "/pvp custom set " + OPTION_KEYS[step] + " off"))
                    .hoverEvent(HoverEvent.showText(Component.text("§e点击切换为「否」")));
            line = line.append(btnYes).append(btnNo);
        }
        p.sendMessage(line);
    }

    /** 配置项命令键（/pvp custom set <键> <值> 用） */
    private static final String[] OPTION_KEYS = {
            "force", "items", "kills", "build", "shield", "bare", "room", "seed", "look", "spell"
    };

    /**
     * ★ 第125批订正13：解析 --key=value 参数到 CustomConfig（支持常见别名）。
     * 别名映射：tool→force, item→items, block→build, air→bare, type→room。
     * 返回 true=识别到 key，false=未知 key。
     */
    public static boolean applyConfigKey(CustomConfig cfg, String key, String val) {
        String k = key.toLowerCase();
        // ★ 第125批订正16：复数归一化——用户常敲 --cards/--tools/--seeds（pvp.md 写单数 card/tool/seed）
        if (k.endsWith("s")) {
            String sing = k.substring(0, k.length() - 1);
            if (sing.equals("card") || sing.equals("tool") || sing.equals("block") || sing.equals("bloack")
                    || sing.equals("air") || sing.equals("type") || sing.equals("seed") || sing.equals("item")
                    || sing.equals("kill") || sing.equals("force") || sing.equals("build") || sing.equals("shield")
                    || sing.equals("bare") || sing.equals("room") || sing.equals("look")) {
                k = sing;
            }
        }
        switch (k) {
            case "force": case "tool":
                cfg.forceEquip = parseBoolStatic(val); return true;
            case "items": case "item":
                cfg.itemsOn = parseBoolStatic(val); return true;
            case "kills": case "kill": {
                // ★ 第125批订正14：kill=null/false/off/0 = 关闭击杀换装（设0），不是默认值
                // ★ 2026-12-12：kill=true/on/是 = 启用击杀换装（默认5），不是数字
                String tv = val == null ? "" : val.toLowerCase().trim();
                if (tv.equals("null") || tv.equals("false") || tv.equals("off")
                        || tv.equals("0") || tv.equals("否") || tv.equals("关") || tv.equals("n") || tv.equals("no")) {
                    cfg.killsToSwap = 0;
                    return true;
                }
                if (tv.equals("true") || tv.equals("on") || tv.equals("是") || tv.equals("开")) {
                    cfg.killsToSwap = 5;  // 默认5杀换装
                    return true;
                }
                try {
                    int v = Integer.parseInt(val);
                    if (v < 2 || v > 64) return false;
                    cfg.killsToSwap = v;
                    return true;
                } catch (NumberFormatException e) { return false; }
            }
            case "build": case "block": case "bloack":
                cfg.blockBreakPlace = parseBoolStatic(val); return true;
            case "shield": case "card":
                cfg.shieldMode = parseShieldModeStatic(val); return true;
            case "bare": case "air":
                cfg.bareHands = parseBoolStatic(val); return true;
            case "room": case "type": {
                String t = val.toLowerCase();
                cfg.roomType = t.equals("私人") || t.equals("private") || t.equals("pre")
                        ? RoomType.PRIVATE : RoomType.PUBLIC;
                return true;
            }
            case "seed": {
                // ★ 第125批订正16：--seed=null 字面量 → 随机种子（null），不是 parseLong 异常
                String sv = val == null ? "" : val.toLowerCase().trim();
                if (sv.equals("null") || sv.equals("随机") || sv.equals("random") || sv.isEmpty()) {
                    cfg.seed = null; return true;
                }
                try { cfg.seed = Long.parseLong(val); return true; }
                catch (NumberFormatException e) { return false; }
            }
            case "look": case "lk": case "观赏":
                cfg.look = parseBoolStatic(val); return true;
            case "spell": case "enchant": case "附魔":
                String sv = val == null ? "" : val.toLowerCase().trim();
                if (sv.equals("true") || sv.equals("on") || sv.equals("1") || sv.equals("开") || sv.equals("是") || sv.equals("统一")) {
                    cfg.spellMode = SpellMode.ON; return true;
                }
                if (sv.equals("false") || sv.equals("off") || sv.equals("0") || sv.equals("关") || sv.equals("否") || sv.equals("不")) {
                    cfg.spellMode = SpellMode.OFF; return true;
                }
                cfg.spellMode = SpellMode.FREE; return true;  // free/mid/自由/空 = 自由选定
            default: return false;
        }
    }

    /** ★ 第125批订正17：key → 中文名（mergeRoomConfig 输出用） */
    public static String optionZhName(String key) {
        String k = key.toLowerCase();
        if (k.endsWith("s")) k = k.substring(0, k.length() - 1);
        switch (k) {
            case "force": case "tool": return "强制装备";
            case "items": case "item": return "道具开启";
            case "kills": case "kill": return "击杀换装";
            case "build": case "block": case "bloack": return "破坏放置方块";
            case "shield": case "card": return "盾牌模式";
            case "bare": case "air": return "徒手模式";
            case "room": case "type": return "房间类型";
            case "look": case "lk": return "观赏模式";
            case "spell": case "enchant": return "附魔";
            case "seed": return "指定种子";
            default: return key;
        }
    }

    /** ★ 第125批订正17：key + val → 中文值（mergeRoomConfig 输出用） */
    public static String optionZhVal(String key, String val) {
        String k = key.toLowerCase();
        if (k.endsWith("s")) k = k.substring(0, k.length() - 1);
        String v = val == null ? "" : val.toLowerCase().trim();
        switch (k) {
            case "force": case "tool":
            case "items": case "item":
            case "build": case "block": case "bloack":
            case "bare": case "air":
                return v.equals("true") || v.equals("1") || v.equals("是") || v.equals("开") || v.equals("on") ? "是" : "否";
            case "kills": case "kill":
                if (v.equals("null") || v.equals("false") || v.equals("0") || v.equals("关") || v.equals("否")) return "关";
                return v;
            case "shield": case "card":
                if (v.equals("on") || v.equals("1") || v.equals("true") || v.equals("开") || v.equals("是")) return "开";
                if (v.equals("free") || v.equals("2") || v.equals("mid") || v.equals("自由")) return "自由";
                return "关";
            case "room": case "type":
                if (v.equals("private") || v.equals("pre") || v.equals("私人") || v.equals("私")) return "私人";
                return "公开";
            case "spell": case "enchant":
                if (v.equals("on") || v.equals("1") || v.equals("true") || v.equals("开") || v.equals("是") || v.equals("统一")) return "统一附魔";
                if (v.equals("off") || v.equals("0") || v.equals("false") || v.equals("关") || v.equals("否") || v.equals("不")) return "统一不附魔";
                return "自由选定";
            case "seed":
                if (v.equals("null") || v.equals("随机") || v.equals("random") || v.isEmpty()) return "随机";
                return v;
            default: return val;
        }
    }

    private static boolean parseBoolStatic(String val) {
        if (val == null) return false;
        String t = val.toLowerCase().trim();
        return t.equals("是") || t.equals("y") || t.equals("yes") || t.equals("开")
                || t.equals("on") || t.equals("1") || t.equals("true");
    }

    private static ShieldMode parseShieldModeStatic(String val) {
        if (val == null) return ShieldMode.OFF;
        String t = val.toLowerCase().trim();
        if (t.equals("开") || t.equals("on") || t.equals("1") || t.equals("true") || t.equals("是")) return ShieldMode.ON;
        if (t.equals("自由") || t.equals("free") || t.equals("2") || t.equals("mid")) return ShieldMode.FREE;
        return ShieldMode.OFF;
    }

    /** ★ 2026-12-14 附魔三态：true/开/统一=ON，false/关=OFF，free/自由=FREE */
    private static SpellMode parseSpellModeStatic(String val) {
        if (val == null) return SpellMode.FREE;
        String t = val.toLowerCase().trim();
        if (t.equals("true") || t.equals("on") || t.equals("1") || t.equals("开") || t.equals("是") || t.equals("统一")) return SpellMode.ON;
        if (t.equals("false") || t.equals("off") || t.equals("0") || t.equals("关") || t.equals("否") || t.equals("不")) return SpellMode.OFF;
        return SpellMode.FREE;
    }

    /** 取消整个流程（不进入PVP） */
    public void cancel(Player p) {
        configs.remove(p.getName());
        passwordPendingPwd.remove(p.getName()); // ★ 第123批：清掉 password 挂接，避免残留
        p.sendMessage(Component.text("§c已取消自定义模式配置，未进入PVP"));
    }

    /**
     * 2026-12-04：单指令旗标预填——/pvp join custom --seed=123（未带 --start=true）时调用：
     * 把旗标解析出的配置作为 CLI 菜单初始值，玩家二次确认/微调后点[开始游戏]。
     */
    public void presetConfig(Player p, CustomConfig preset) {
        configs.put(p.getName(), preset);
    }

    /**
     * 设置单个配置项（点击 [是]/[否] 或 [+1]/[-1] 按钮触发）；渲染后返回菜单。
     * @return true=已处理；false=项名/值非法
     */
    public boolean setOption(Player p, String key, String val) {
        CustomConfig cfg = configs.get(p.getName());
        if (cfg == null) {
            p.sendMessage(Component.text("§c当前没有进行中的自定义配置（先 /pvp join custom）"));
            return true;
        }
        int idx = keyIndex(key);
        // ★ 第120批诊断日志：hex 打 val + key 是否命中，放在 return 前，确保 on/off 都能被抓
        if (plugin != null && plugin.getLogger() != null) {
            StringBuilder hex = new StringBuilder();
            for (byte b : val.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
                hex.append(String.format("%02x ", b));
            }
            plugin.getLogger().info("[PVP自定义] setOption 收到 key='" + key
                    + "' val='" + val + "' (UTF8: " + hex.toString().trim() + ")"
                    + (idx < 0 ? " -> 项名非法(未命中)" : " -> " + OPTION_NAMES[idx]));
        }
        if (idx < 0) return false;
        switch (idx) {
            case 0: cfg.forceEquip = parseBool(val); break;
            case 1: cfg.itemsOn = parseBool(val); break;
            case 2:
                int v;
                try {
                    v = Integer.parseInt(val);
                } catch (NumberFormatException e) {
                    p.sendMessage(Component.text("§c击杀换装需为数字（2~64）"));
                    return true;
                }
                if (v < 2 || v > 64) {
                    p.sendMessage(Component.text("§c击杀换装需在 2~64 之间"));
                    return true;
                }
                cfg.killsToSwap = v;
                break;
            case 3: cfg.blockBreakPlace = parseBool(val); break;
            case 4: cfg.shieldMode = parseShieldMode(val); break;
            case 5: cfg.bareHands = parseBool(val); break;
            case 6: cfg.roomType = parseRoomType(val); break;
            case 7: cfg.seed = parseSeed(val); break;
            case 9: cfg.spellMode = parseSpellModeStatic(val); break;
            default: return false;
        }
        renderMenu(p);
        return true;
    }

    private int keyIndex(String key) {
        for (int i = 0; i < OPTION_KEYS.length; i++) {
            if (OPTION_KEYS[i].equalsIgnoreCase(key)) return i;
        }
        return -1;
    }

    private boolean parseBool(String val) {
        if (val == null) return false;
        String t = val.toLowerCase().trim();
        // ★ 第120批：显式列出 true/false 两侧，避免默认 false 造成「点是否定了」的假象。
        //   是侧：是/y/yes/开/on/1/true；否侧：否/n/no/关/off/0/false。
        if (t.equals("是") || t.equals("y") || t.equals("yes")
                || t.equals("开") || t.equals("on") || t.equals("1") || t.equals("true")) {
            return true;
        }
        if (t.equals("否") || t.equals("n") || t.equals("no")
                || t.equals("关") || t.equals("off") || t.equals("0") || t.equals("false")) {
            return false;
        }
        // 未识别值：默认 false（与旧行为一致），但日志会在 setOption 入口先抓到原始 val
        return false;
    }

    /** 盾牌三态解析（第121批）：开/自由/关，CLI 按钮发 on/free/off 三档 */
    private ShieldMode parseShieldMode(String val) {
        if (val == null) return ShieldMode.OFF;
        String t = val.toLowerCase().trim();
        if (t.equals("开") || t.equals("on") || t.equals("1")
                || t.equals("true") || t.equals("yes") || t.equals("是")) {
            return ShieldMode.ON;
        }
        if (t.equals("自由") || t.equals("free") || t.equals("2") || t.equals("mid")) {
            return ShieldMode.FREE;
        }
        return ShieldMode.OFF; // 关/off/0/false/否 及未识别
    }

    /** 房间类型解析（第121批续16）：公开/私人，CLI 按钮发中文，parseRoomType 同时接受英文变体 */
    private RoomType parseRoomType(String val) {
        if (val == null) return RoomType.PUBLIC;
        String t = val.toLowerCase().trim();
        if (t.equals("私人") || t.equals("private") || t.equals("priv") || t.equals("1")) {
            return RoomType.PRIVATE;
        }
        return RoomType.PUBLIC; // 公开/public/0 及未识别
    }

    /** 2026-12-04 指定种子解析：随机/空 → null（随机地形）；数字串 → 固定种子 */
    private Long parseSeed(String val) {
        if (val == null) return null;
        String t = val.trim();
        if (t.isEmpty() || t.equalsIgnoreCase("随机") || t.equalsIgnoreCase("random")
                || t.equalsIgnoreCase("r")) {
            return null;
        }
        try {
            return Long.parseLong(t);
        } catch (NumberFormatException e) {
            return null; // 非数字按随机处理（setOption 入口已有 hex 日志可抓原始值）
        }
    }

    /** 恢复出厂默认搭配 */
    public void reset(Player p) {
        configs.put(p.getName(), new CustomConfig());
        p.sendMessage(Component.text("§a已恢复默认搭配"));
        renderMenu(p);
    }

    /** 开始游戏：校验+收尾（徒手与强制装备必须全开）+ 进入竞技场 */
    public void start(Player p) {
        String name = p.getName();
        CustomConfig cfg = configs.remove(name);
        if (cfg == null) {
            p.sendMessage(Component.text("§c当前没有进行中的自定义配置（先 /pvp join custom）"));
            return;
        }
        // 徒手模式与强制装备是一对，必须全开
        if (cfg.bareHands && !cfg.forceEquip) {
            p.sendMessage(Component.text("§c徒手模式开启时强制装备必须同时开启，已自动补开"));
            cfg.forceEquip = true;
        }
        p.sendMessage(Component.text("§a§l配置完成: " + cfg.describe()));
        // ★ 第123批问题2：password 挂接模式 → 配置完成后创建带密码的私人房
        //   （强制私人：password 房语义就是私人陪练，忽略菜单里被改回公开的情况）
        String pwd = passwordPendingPwd.remove(name);
        if (pwd != null) {
            plugin.getPVPArenaManager().createPasswordRoom(p, pwd, cfg);
            return;
        }
        // ★ 第125批订正11：/pvp room edit 无参开 CLI → 菜单完成后写回已有房间配置
        PVPArenaManager.RoomInfo editRoom = plugin.getPVPArenaManager().consumePendingEditRoom();
        if (editRoom != null) {
            editRoom.cfg = cfg;
            for (String m : editRoom.members) plugin.getPVPArenaManager().putCustomCfg(m, cfg);
            p.sendMessage(Component.text("§a§l[PVP房间] 房间 " + editRoom.code + " 配置已更新: " + cfg.describe()));
            return;
        }
        // ★ 第125批：room 挂接模式 → /pvp join room custom 先开菜单，菜单完成后建房间
        String roomCap = plugin.getPVPArenaManager().consumeRoomPendingCaptain(name);
        if (roomCap != null) {
            plugin.getPVPArenaManager().createRoom(p, cfg);
            return;
        }
        plugin.getPVPArenaManager().joinArena(p, cfg);
    }

    private String currentValue(CustomConfig cfg, int step) {
        // ★ 第120批：所有布尔项统一显示「是/否」，与按钮标签 [是]/[否] 完全一致，
        //   不再混用 开/关、允许/禁止 造成「按钮写是否、展示写开关」的语义错位。
        switch (step) {
            case 0: return cfg.forceEquip ? "是" : "否";
            case 1: return cfg.itemsOn ? "是" : "否";
            case 2: return cfg.killsToSwap <= 0 ? "关" : String.valueOf(cfg.killsToSwap);
            case 3: return cfg.blockBreakPlace ? "是" : "否";
            case 4:
                switch (cfg.shieldMode) {
                    case ON: return "开";
                    case FREE: return "自由";
                    case OFF:
                    default: return "关";
                }
            case 5: return cfg.bareHands ? "是" : "否";
            case 6: return cfg.roomTypeLabel();
            case 7: return cfg.seed == null ? "随机" : String.valueOf(cfg.seed);
            case 8: return cfg.look ? "是" : "否";
            case 9:
                switch (cfg.spellMode) {
                    case ON: return "统一附魔";
                    case OFF: return "统一不附魔";
                    case FREE:
                    default: return "自由选定";
                }
            default: return "?";
        }
    }

    /** 供其他模块读取某玩家当前生效的配置（未配置时返回默认搭配） */
    public CustomConfig getConfig(String playerName) {
        CustomConfig c = configs.get(playerName);
        return c != null ? c : new CustomConfig();
    }

    /** ★ QuickStart 合法模板键（中文+英文），用于校验文件是否为QuickStart模板 */
    private static final Set<String> QUICKSTART_KEYS = new HashSet<>(java.util.Arrays.asList(
            "强制装备", "道具开启", "激励道具", "击杀换装", "破坏放置方块", "方块",
            "徒手模式", "观赏模式", "指定种子", "种子", "盾牌模式", "房间类型", "指定武器",
            "force", "block", "tool", "item", "kill", "air", "look", "seed",
            "spell", "enchant", "附魔"
    ));

    /** ★ 校验：解析后的JsonObject是否含QuickStart合法键（排除tool.json等非模板文件） */
    public boolean isValidQuickStartJson(com.google.gson.JsonObject obj) {
        if (obj == null || obj.isEmpty()) return false;
        for (java.util.Map.Entry<String, com.google.gson.JsonElement> e : obj.entrySet()) {
            if (QUICKSTART_KEYS.contains(e.getKey())) {
                // 值必须是简单类型（布尔/数字/字符串/数组），嵌套对象=非模板（如tool.json的击杀换装）
                com.google.gson.JsonElement v = e.getValue();
                if (!v.isJsonObject()) return true;
            }
        }
        return false;
    }

    /** ★ 校验：文件是否为合法QuickStart模板（解析.json/.md内联JSON/.md表格后检查键） */
    public boolean isValidQuickStartTemplate(java.io.File file) {
        if (file == null || !file.exists() || file.length() == 0) return false;
        try {
            String name = file.getName().toLowerCase();
            if (name.endsWith(".json")) {
                String text = new String(java.nio.file.Files.readAllBytes(file.toPath()), java.nio.charset.StandardCharsets.UTF_8);
                return isValidQuickStartJson(com.google.gson.JsonParser.parseString(text).getAsJsonObject());
            }
            if (name.endsWith(".md")) {
                String md = new String(java.nio.file.Files.readAllBytes(file.toPath()), java.nio.charset.StandardCharsets.UTF_8);
                // 内联JSON
                int s = md.indexOf("```json");
                if (s >= 0) {
                    s = md.indexOf('\n', s);
                    int e = md.indexOf("```", s + 1);
                    if (s >= 0 && e > s) {
                        String mdJson = md.substring(s + 1, e).trim();
                        if (isValidQuickStartJson(com.google.gson.JsonParser.parseString(mdJson).getAsJsonObject())) return true;
                    }
                }
                // md表格
                com.google.gson.JsonObject table = parseMdTable(md);
                if (table != null && isValidQuickStartJson(table)) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    /** ★ QuickStart：从 pvp 目录模板加载配置（支持 .json / .md 内联JSON / .md表格） */
    public CustomConfig loadQuickStartTemplate(String tplName) {
        try {
            java.io.File baseDir = new java.io.File(plugin.getDataFolder(), "pvp");
            if (!baseDir.exists()) baseDir.mkdirs();
            java.io.File tplFile = new java.io.File(baseDir, tplName + ".json");
            if (!tplFile.exists() || tplFile.length() == 0) {
                try { plugin.saveResource("pvp/" + tplName + ".json", false); } catch (Exception ignored) {}
            }
            java.io.File mdFile = new java.io.File(baseDir, tplName + ".md");
            if (!mdFile.exists() || mdFile.length() == 0) {
                try { plugin.saveResource("pvp/" + tplName + ".md", false); } catch (Exception ignored) {}
            }
            // ★ 防护：.json / .md内联JSON / .md表格 都解析，按键数打分，高分胜出
            java.util.Map.Entry<com.google.gson.JsonObject, String> best = null;
            int bestScore = -1;
            // 1) 解析 .json
            if (tplFile.exists() && tplFile.length() > 0) {
                try {
                    String json = new String(java.nio.file.Files.readAllBytes(tplFile.toPath()), java.nio.charset.StandardCharsets.UTF_8);
                    com.google.gson.JsonObject jsonObj = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
                    int score = jsonObj.size();
                    if (score > bestScore) { bestScore = score; best = new java.util.AbstractMap.SimpleEntry<>(jsonObj, "json"); }
                } catch (Exception ignored) {}
            }
            // 2) 解析 .md 内联 JSON 块
            if (mdFile.exists() && mdFile.length() > 0) {
                String md = new String(java.nio.file.Files.readAllBytes(mdFile.toPath()), java.nio.charset.StandardCharsets.UTF_8);
                int s = md.indexOf("```json");
                if (s >= 0) {
                    s = md.indexOf('\n', s);
                    int e = md.indexOf("```", s + 1);
                    if (s >= 0 && e > s) {
                        String mdJson = md.substring(s + 1, e).trim();
                        try {
                            com.google.gson.JsonObject mdObj = com.google.gson.JsonParser.parseString(mdJson).getAsJsonObject();
                            int score = mdObj.size();
                            if (score > bestScore) { bestScore = score; best = new java.util.AbstractMap.SimpleEntry<>(mdObj, "md-json"); }
                        } catch (Exception ignored) {}
                    }
                }
            }
            // 3) 解析 .md 表格（chuizi.md 格式）
            if (mdFile.exists() && mdFile.length() > 0) {
                String md = new String(java.nio.file.Files.readAllBytes(mdFile.toPath()), java.nio.charset.StandardCharsets.UTF_8);
                com.google.gson.JsonObject tableObj = parseMdTable(md);
                if (tableObj != null && tableObj.size() > bestScore) {
                    bestScore = tableObj.size();
                    best = new java.util.AbstractMap.SimpleEntry<>(tableObj, "md-table");
                }
            }
            if (best == null) {
                plugin.getLogger().warning("[QuickStart] 模板 " + tplName + " 不存在");
                return null;
            }
            // ★ 校验：best含QuickStart合法键才算合法模板（排除tool.json等非模板文件）
            if (!isValidQuickStartJson(best.getKey())) {
                plugin.getLogger().warning("[QuickStart] 模板 " + tplName + " 格式不合法（不含QuickStart配置键），已拒绝");
                return null;
            }
            plugin.getLogger().info("[QuickStart] 模板 " + tplName + " 选用 " + best.getValue() + "（" + bestScore + " 键）");
            com.google.gson.JsonObject obj = best.getKey();
            CustomConfig cfg = new CustomConfig();
            cfg.forceEquip = false;
            cfg.itemsOn = false;
            cfg.killsToSwap = 0;
            cfg.blockBreakPlace = false;
            cfg.bareHands = false;
            cfg.look = false;
            // ★ 中文键（yaqian.json 格式 + 旧中文键）——布尔值支持 true/false 和中文字符串
            if (obj.has("强制装备")) {
                com.google.gson.JsonElement fe = obj.get("强制装备");
                if (fe.isJsonArray()) {
                    for (com.google.gson.JsonElement e : fe.getAsJsonArray()) {
                        if (e.isJsonPrimitive()) {
                            cfg.specifiedWeapons.add(e.getAsString());
                        } else if (e.isJsonObject()) {
                            // ★ 嵌套盔甲对象：{"自定义盔甲":true,"头盔":"皮革帽子",...}
                            parseArmorConfig(cfg, e.getAsJsonObject());
                        }
                    }
                    cfg.itemsOn = true;
                } else {
                    cfg.forceEquip = parseBoolStatic(fe.isJsonPrimitive() ? fe.getAsString() : String.valueOf(fe));
                }
            }
            if (obj.has("道具开启")) cfg.itemsOn = parseBoolStatic(obj.get("道具开启").getAsString());
            if (obj.has("激励道具")) cfg.itemsOn = parseBoolStatic(obj.get("激励道具").getAsString());
            if (obj.has("击杀换装")) {
                com.google.gson.JsonElement ks = obj.get("击杀换装");
                if (ks.isJsonPrimitive() && ks.getAsJsonPrimitive().isNumber()) cfg.killsToSwap = ks.getAsInt();
            }
            if (obj.has("破坏放置方块")) cfg.blockBreakPlace = parseBoolStatic(obj.get("破坏放置方块").getAsString());
            if (obj.has("方块")) cfg.blockBreakPlace = parseBoolStatic(obj.get("方块").getAsString());
            if (obj.has("徒手模式")) cfg.bareHands = parseBoolStatic(obj.get("徒手模式").getAsString());
            if (obj.has("观赏模式")) cfg.look = parseBoolStatic(obj.get("观赏模式").getAsString());
            if (obj.has("附魔")) {
                String sp = obj.get("附魔").getAsString().toLowerCase().trim();
                if (sp.equals("true") || sp.equals("开") || sp.equals("统一")) cfg.spellMode = SpellMode.ON;
                else if (sp.equals("false") || sp.equals("关")) cfg.spellMode = SpellMode.OFF;
                else cfg.spellMode = SpellMode.FREE;
            }
            if (obj.has("spell")) {
                String sp = obj.get("spell").getAsString().toLowerCase().trim();
                if (sp.equals("true") || sp.equals("on") || sp.equals("1") || sp.equals("开") || sp.equals("统一")) cfg.spellMode = SpellMode.ON;
                else if (sp.equals("false") || sp.equals("off") || sp.equals("0") || sp.equals("关")) cfg.spellMode = SpellMode.OFF;
                else cfg.spellMode = SpellMode.FREE;
            }
            if (obj.has("指定种子")) {
                try { cfg.seed = obj.get("指定种子").getAsLong(); } catch (Exception ignored) {}
            }
            if (obj.has("种子")) {
                try {
                    com.google.gson.JsonElement seedEl = obj.get("种子");
                    if (seedEl.isJsonPrimitive() && seedEl.getAsJsonPrimitive().isString()) {
                        cfg.seed = Long.parseLong(seedEl.getAsString());
                    } else if (seedEl.isJsonPrimitive()) {
                        cfg.seed = seedEl.getAsLong();
                    }
                } catch (Exception ignored) {}
            }
            if (obj.has("盾牌模式")) {
                String sv = obj.get("盾牌模式").getAsString();
                if ("开".equals(sv)) cfg.shieldMode = ShieldMode.ON;
                else if ("自由".equals(sv)) cfg.shieldMode = ShieldMode.FREE;
                else cfg.shieldMode = ShieldMode.OFF;
            }
            if (obj.has("房间类型")) {
                String rv = obj.get("房间类型").getAsString();
                cfg.roomType = ("私人".equals(rv) || "private".equalsIgnoreCase(rv)) ? RoomType.PRIVATE : RoomType.PUBLIC;
            }
            // ★ 指定武器（chuizi.md表格 / yaqian.json数组 / 旧英文tool数组）
            if (obj.has("指定武器")) {
                com.google.gson.JsonElement sw = obj.get("指定武器");
                if (sw.isJsonArray()) {
                    for (com.google.gson.JsonElement e : sw.getAsJsonArray()) {
                        String w = e.getAsString().trim();
                        if (w.endsWith("套装")) {
                            // ★ "xx套装" → 展开4件盔甲
                            String[] armor = expandArmorSet(w);
                            if (armor != null) {
                                cfg.customArmor = true;
                                cfg.armorHelmet = armor[0];
                                cfg.armorChestplate = armor[1];
                                cfg.armorLeggings = armor[2];
                                cfg.armorBoots = armor[3];
                            }
                        } else {
                            cfg.specifiedWeapons.add(w);
                        }
                    }
                } else if (sw.isJsonPrimitive()) {
                    // chuizi.md 表格值可能是顿号分隔字符串："重锤、烟花、鞘翅、皮革套装" → 拆分
                    for (String w : sw.getAsString().split("[、,，]")) {
                        String t = w.trim();
                        if (t.endsWith("套装")) {
                            String[] armor = expandArmorSet(t);
                            if (armor != null) {
                                cfg.customArmor = true;
                                cfg.armorHelmet = armor[0];
                                cfg.armorChestplate = armor[1];
                                cfg.armorLeggings = armor[2];
                                cfg.armorBoots = armor[3];
                            }
                        } else if (!t.isEmpty()) {
                            cfg.specifiedWeapons.add(t);
                        }
                    }
                }
                cfg.itemsOn = true;
            }
            // ★ 顶层装备升级/升级规则（chuizi.md表格格式）
            if (obj.has("装备升级")) {
                String upVal = obj.get("装备升级").getAsString();
                cfg.armorUpgradeEnabled = parseBoolStatic(upVal);
            }
            if (obj.has("升级规则")) {
                String ruleText = obj.get("升级规则").getAsString();
                parseMdUpgradeRules(cfg, ruleText);
                if (!cfg.armorUpgradeRules.isEmpty()) cfg.armorUpgradeEnabled = true;
            }
            // ★ 2026-12-13 markdown表格无"升级条件(击杀数)"键 → 默认5（与yaqian.json一致）
            if (cfg.armorUpgradeEnabled && cfg.armorUpgradeKills <= 0) {
                cfg.armorUpgradeKills = 5;
            }
            // ★ tool 数组支持（tool=[武器1,武器2] → 指定武器，不经过GUI）
            //   tool 也支持字符串："tool":"开"/"tool":"启用" → itemsOn=true
            if (obj.has("tool")) {
                com.google.gson.JsonElement tool = obj.get("tool");
                if (tool.isJsonArray()) {
                    for (com.google.gson.JsonElement e : tool.getAsJsonArray()) cfg.specifiedWeapons.add(e.getAsString());
                    cfg.itemsOn = true;
                } else {
                    cfg.itemsOn = parseBoolStatic(tool.getAsString());
                }
            }
            // ★ item 也支持字符串："item":"开"/"item":"启用"
            if (obj.has("item")) cfg.itemsOn = parseBoolStatic(obj.get("item").getAsString());
            // ★ 英文键（.md 内联 JSON 用）
            if (obj.has("force")) cfg.forceEquip = parseBoolStatic(obj.get("force").getAsString());
            if (obj.has("block")) cfg.blockBreakPlace = parseBoolStatic(obj.get("block").getAsString());
            if (obj.has("kill")) cfg.killsToSwap = obj.get("kill").getAsInt();
            if (obj.has("air")) cfg.bareHands = parseBoolStatic(obj.get("air").getAsString());
            if (obj.has("look")) cfg.look = parseBoolStatic(obj.get("look").getAsString());
            if (obj.has("seed")) {
                try {
                    com.google.gson.JsonElement seedEl = obj.get("seed");
                    if (seedEl.isJsonPrimitive() && seedEl.getAsJsonPrimitive().isString()) {
                        cfg.seed = Long.parseLong(seedEl.getAsString());
                    } else {
                        cfg.seed = seedEl.getAsLong();
                    }
                    plugin.getLogger().info("[QuickStart] 模板 " + tplName + " seed=" + cfg.seed);
                } catch (Exception e) {
                    plugin.getLogger().warning("[QuickStart] 模板 " + tplName + " seed解析失败: " + e.getMessage());
                }
            }
            // ★ 2026-12-13 贪婪匹配：扫描所有未精确匹配的键，按语义猜含义
            java.util.Set<String> matchedKeys = new java.util.HashSet<>();
            matchedKeys.add("强制装备"); matchedKeys.add("道具开启"); matchedKeys.add("激励道具");
            matchedKeys.add("击杀换装"); matchedKeys.add("破坏放置方块"); matchedKeys.add("方块");
            matchedKeys.add("徒手模式"); matchedKeys.add("观赏模式"); matchedKeys.add("指定种子");
            matchedKeys.add("种子"); matchedKeys.add("盾牌模式"); matchedKeys.add("房间类型");
            matchedKeys.add("指定武器"); matchedKeys.add("装备升级"); matchedKeys.add("升级规则");
            matchedKeys.add("tool"); matchedKeys.add("item"); matchedKeys.add("force");
            matchedKeys.add("block"); matchedKeys.add("kill"); matchedKeys.add("air");
            matchedKeys.add("look"); matchedKeys.add("seed"); matchedKeys.add("spell"); matchedKeys.add("enchant"); matchedKeys.add("附魔");
            for (java.util.Map.Entry<String, com.google.gson.JsonElement> entry : obj.entrySet()) {
                String key = entry.getKey();
                if (matchedKeys.contains(key)) continue;
                com.google.gson.JsonElement val = entry.getValue();
                if (val == null || !val.isJsonPrimitive()) continue;
                String vs = val.getAsString();
                if (key.contains("归零") || key.contains("重置")) {
                    cfg.armorUpgradeResetOnDeath = parseBoolStatic(vs);
                } else if (key.equals("spell") || key.equals("enchant") || key.equals("附魔")) {
                    // ★ 附魔三态：true/开/统一=ON，false/关=OFF，free/自由= FREE
                    String sp = vs.toLowerCase().trim();
                    if (sp.equals("true") || sp.equals("开") || sp.equals("统一") || sp.equals("on")) cfg.spellMode = SpellMode.ON;
                    else if (sp.equals("false") || sp.equals("关") || sp.equals("off")) cfg.spellMode = SpellMode.OFF;
                    else cfg.spellMode = SpellMode.FREE;
                } else if (key.contains("升级") || key.contains("阶段")
                        || key.contains("套装") || key.contains("盔甲")) {
                    if (key.contains("条件") || key.contains("击杀数") || key.contains("多少")) {
                        try { cfg.armorUpgradeKills = Integer.parseInt(vs); } catch (Exception ignored) {}
                    } else if (key.contains("规则") || key.contains("目标")) {
                        parseMdUpgradeRules(cfg, vs);
                        if (!cfg.armorUpgradeRules.isEmpty()) cfg.armorUpgradeEnabled = true;
                    } else {
                        cfg.armorUpgradeEnabled = parseBoolStatic(vs);
                    }
                } else if (key.contains("击杀") && key.contains("换装")) {
                    try { cfg.killsToSwap = Integer.parseInt(vs); } catch (Exception ignored) {}
                } else if (key.contains("连杀") || key.contains("击杀数") || key.contains("目标")) {
                    // 连杀/击杀数/目标 → 暂存（tool.json 驱动，QuickStart 不直接用）
                } else if (key.contains("道具") || key.contains("激励")) {
                    cfg.itemsOn = parseBoolStatic(vs);
                } else if (key.contains("方块") || key.contains("破坏")) {
                    cfg.blockBreakPlace = parseBoolStatic(vs);
                } else if (key.contains("徒手") || key.contains("空手")) {
                    cfg.bareHands = parseBoolStatic(vs);
                } else if (key.contains("观赏")) {
                    cfg.look = parseBoolStatic(vs);
                } else if (key.contains("种子")) {
                    try { cfg.seed = Long.parseLong(vs); } catch (Exception ignored) {}
                } else if (key.contains("盾")) {
                    if ("开".equals(vs)) cfg.shieldMode = ShieldMode.ON;
                    else if ("自由".equals(vs)) cfg.shieldMode = ShieldMode.FREE;
                    else cfg.shieldMode = ShieldMode.OFF;
                } else if (key.contains("房间") || key.contains("类型")) {
                    cfg.roomType = ("私人".equals(vs) || "private".equalsIgnoreCase(vs)) ? RoomType.PRIVATE : RoomType.PUBLIC;
                } else if (key.contains("武器") || key.contains("装备")) {
                    for (String w : vs.split("[、,，]")) {
                        String t = w.trim();
                        if (t.endsWith("套装")) {
                            String[] armor = expandArmorSet(t);
                            if (armor != null) {
                                cfg.customArmor = true;
                                cfg.armorHelmet = armor[0]; cfg.armorChestplate = armor[1];
                                cfg.armorLeggings = armor[2]; cfg.armorBoots = armor[3];
                            }
                        } else if (!t.isEmpty()) cfg.specifiedWeapons.add(t);
                    }
                    cfg.itemsOn = true;
                } else {
                    plugin.getLogger().warning("[QuickStart] 模板 " + tplName + " 无法识别的键: " + key + "=" + vs + "（走默认值）");
                }
            }
            // ★ 2026-12-13 markdown表格无"升级条件(击杀数)"键 → 默认5（与yaqian.json一致）
            if (cfg.armorUpgradeEnabled && cfg.armorUpgradeKills <= 0) {
                cfg.armorUpgradeKills = 5;
            }
            return cfg;
        } catch (Exception e) {
            return null;
        }
    }

    /** ★ 2026-12-13 懒重载：检查配置文件 mtime，变了就清缓存（运维改文件即生效，无需重启） */
    public void checkAndReloadConfigs() {
        try {
            java.io.File baseDir = new java.io.File(plugin.getDataFolder(), "pvp");
            if (!baseDir.exists()) return;
            long maxMtime = 0L;
            java.io.File[] files = baseDir.listFiles();
            if (files == null) return;
            for (java.io.File f : files) {
                if (f.isFile() && (f.getName().endsWith(".json") || f.getName().endsWith(".md"))) {
                    if (f.lastModified() > maxMtime) maxMtime = f.lastModified();
                }
            }
            if (configMtimeChecked && maxMtime > lastConfigMtime) {
                configs.clear();
                plugin.getLogger().info("[QuickStart] 配置文件已变更，清缓存重载（mtime " + lastConfigMtime + " → " + maxMtime + "）");
            }
            lastConfigMtime = maxMtime;
            configMtimeChecked = true;
        } catch (Exception ignored) {}
    }

    /** ★ 解析 markdown 表格（chuizi.md 格式）为 JsonObject */
    private com.google.gson.JsonObject parseMdTable(String md) {
        try {
            com.google.gson.JsonObject obj = new com.google.gson.JsonObject();
            String[] lines = md.split("\n");
            boolean inTable = false;
            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.startsWith("|") && trimmed.contains("---")) continue; // 跳过分隔行
                if (trimmed.startsWith("|") && !inTable) {
                    inTable = true; // 表头行，跳过
                    continue;
                }
                if (trimmed.startsWith("|") && inTable) {
                    String[] parts = trimmed.split("\\|");
                    if (parts.length >= 3) {
                        String key = parts[1].trim();
                        String val = parts[2].trim();
                        if (key.isEmpty()) continue;
                        // 布尔值解析
                        if (val.equals("开") || val.equals("是") || val.equals("true") || val.equals("1")) {
                            obj.addProperty(key, true);
                        } else if (val.equals("关") || val.equals("否") || val.equals("false") || val.equals("0") || val.isEmpty()) {
                            obj.addProperty(key, false);
                        } else if (val.equals("允许")) {
                            obj.addProperty(key, true);
                        } else if (val.equals("禁止")) {
                            obj.addProperty(key, false);
                        } else {
                            // 非布尔：尝试数字或字符串
                            try {
                                obj.addProperty(key, Integer.parseInt(val));
                            } catch (NumberFormatException e) {
                                obj.addProperty(key, val);
                            }
                        }
                    }
                    continue;
                }
                if (inTable && !trimmed.startsWith("|")) {
                    inTable = false;
                }
            }
            return obj.size() > 0 ? obj : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** ★ 解析嵌套盔甲对象：{"自定义盔甲":true,"头盔":"皮革帽子","衣服":"皮革胸甲",...} */
    private void parseArmorConfig(CustomConfig cfg, com.google.gson.JsonObject armor) {
        cfg.customArmor = parseBoolStatic(armor.has("自定义盔甲") ? armor.get("自定义盔甲").getAsString() : "false");
        if (!cfg.customArmor) return;
        if (armor.has("头盔")) cfg.armorHelmet = armor.get("头盔").getAsString();
        if (armor.has("衣服") || armor.has("胸甲")) cfg.armorChestplate = armor.has("衣服") ? armor.get("衣服").getAsString() : armor.get("胸甲").getAsString();
        if (armor.has("裤子")) cfg.armorLeggings = armor.get("裤子").getAsString();
        if (armor.has("鞋子")) cfg.armorBoots = armor.get("鞋子").getAsString();
        // ★ 装备升级
        if (armor.has("装备升级")) {
            com.google.gson.JsonObject up = armor.getAsJsonObject("装备升级");
            cfg.armorUpgradeEnabled = parseBoolStatic(up.has("是否启用升级") ? up.get("是否启用升级").getAsString() : "false");
            if (cfg.armorUpgradeEnabled) {
                if (up.has("升级条件(击杀数)")) cfg.armorUpgradeKills = up.get("升级条件(击杀数)").getAsInt();
                if (up.has("升级条件")) cfg.armorUpgradeKills = up.get("升级条件").getAsInt();
                // ★ 被击杀是否归零升级进度
                if (up.has("被击杀是否归零进度")) cfg.armorUpgradeResetOnDeath = parseBoolStatic(up.get("被击杀是否归零进度").getAsString());
                if (up.has("被击杀是否归零")) cfg.armorUpgradeResetOnDeath = parseBoolStatic(up.get("被击杀是否归零").getAsString());
                // ★ 升级规则：{"第N阶段":"...","第1阶段":"铁质套装",...}
                if (up.has("升级规则") && up.get("升级规则").isJsonObject()) {
                    com.google.gson.JsonObject rules = up.getAsJsonObject("升级规则");
                    for (java.util.Map.Entry<String, com.google.gson.JsonElement> e : rules.entrySet()) {
                        String k = e.getKey();
                        if (k.startsWith("第") && k.contains("阶段")) {
                            try {
                                int stage = Integer.parseInt(k.replaceAll("[^0-9]", ""));
                                cfg.armorUpgradeRules.put(stage, e.getValue().getAsString());
                            } catch (Exception ignored) {}
                        }
                    }
                }
            }
        }
    }

    /** ★ "xx套装" → 4件盔甲名展开。皮革套装→皮革帽子/皮革胸甲/皮革裤子/皮革鞋子 */
    public static String[] expandArmorSet(String setName) {
        String base = setName.replace("套装", "").replace("质", "").trim();
        // 材质名→4件套前缀映射（生成 zh_cn.json 官方中文名：头盔/胸甲/护腿/靴子）
        String[][] sets = {
            {"皮革", "皮革"}, {"皮", "皮革"},
            {"黄金", "金"}, {"金", "金"},
            {"锁链", "锁链"}, {"链", "锁链"},
            {"铁", "铁"},
            {"钻石", "钻石"}, {"钻", "钻石"},
            {"合金", "下界合金"}, {"下界合金", "下界合金"}, {"海", "下界合金"},
        };
        for (String[] s : sets) {
            if (base.contains(s[0])) {
                String m = s[1];
                return new String[]{m + "头盔", m + "胸甲", m + "护腿", m + "靴子"};
            }
        }
        return null; // 未知套装
    }

    /** ★ 解析markdown表格里的升级规则文本："第一阶段：铁质套装<br>第二阶段：..." → Map<Integer,String> */
    private void parseMdUpgradeRules(CustomConfig cfg, String ruleText) {
        if (ruleText == null || ruleText.isEmpty()) return;
        // 统一分隔符：<br> / 逗号 / 顿号 → 换行
        String normalized = ruleText.replaceAll("<br\\s*/?>", "\n").replaceAll("[，,]", "\n");
        String[] lines = normalized.split("\n");
        int stage = 0;
        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            // 提取"第N阶段"标记（N支持阿拉伯/中文/大写/罗马/英文数字）
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("第([0-9零一二三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟IVXLCDMivxlcdm]+|one|two|three|four|five|six|seven|eight|nine|ten|first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth)阶段").matcher(t);
            if (m.find()) {
                String numStr = m.group(1);
                // ★ 复用AreaProtection智能数字解析：支持阿拉伯/中文/大写/罗马/英文数字
                Integer stageNum = AreaProtection.parseSmartNumber(numStr);
                stage = stageNum != null ? stageNum : 1;
                // 去掉"第N阶段："前缀，剩下的就是盔甲描述
                String desc = t.substring(m.end()).replaceAll("^[：:\\s]+", "").trim();
                if (!desc.isEmpty()) cfg.armorUpgradeRules.put(stage, desc);
            } else if (stage > 0 && !t.isEmpty()) {
                // 无"第N阶段"前缀但属于上一个阶段（chuizi.md的<br>分割）
                cfg.armorUpgradeRules.put(stage, t);
            }
        }
    }

    /** 是否有进行中的配置流程 */
    public boolean isConfiguring(String playerName) {
        return configs.containsKey(playerName);
    }

    /** 清空某玩家流程（掉线/离场兜底） */
    public void drop(String playerName) {
        configs.remove(playerName);
        passwordPendingPwd.remove(playerName); // ★ 第123批：同步清 password 挂接
    }
}

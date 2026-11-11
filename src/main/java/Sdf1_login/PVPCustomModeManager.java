package Sdf1_login;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import org.bukkit.entity.Player;

import java.util.HashMap;
import java.util.Map;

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
 * 交互风格对齐项目 CLI 菜单（AreaCLIManager）：
 *   header 双线标题 + 选项行（当前值高亮 + [是]/[否] 可点击按钮，suggestCommand 直接点选）
 *   + 底部提示行（聊天框输入 或 点击按钮）；任意时刻输入 取消 退出；
 *   末项确认后自动进入竞技场。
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
            "强制装备", "道具开启", "击杀换装", "破坏放置方块", "盾牌开关", "徒手模式"
    };

    /** 当前正在配置的玩家 → 配置快照 */
    public static class CustomConfig {
        public boolean forceEquip = DEF_FORCE_EQUIP;
        public boolean itemsOn = DEF_ITEMS_ON;
        public int killsToSwap = DEF_KILLS_TO_SWAP;
        public boolean blockBreakPlace = DEF_BLOCK_BREAK_PLACE;
        public boolean shieldOn = DEF_SHIELD_ON;
        public boolean bareHands = DEF_BARE_HANDS;

        public String describe() {
            return "强制装备=" + (forceEquip ? "是" : "否")
                    + " 道具开启=" + (itemsOn ? "开" : "关")
                    + " 击杀换装=" + killsToSwap
                    + " 破坏放置方块=" + (blockBreakPlace ? "允许" : "禁止")
                    + " 盾牌开关=" + (shieldOn ? "开" : "关")
                    + " 徒手模式=" + (bareHands ? "开" : "关");
        }
    }

    private final Map<String, CustomConfig> configs = new HashMap<>();
    private final Map<String, Integer> steps = new HashMap<>();

    public PVPCustomModeManager(Main plugin) {
        this.plugin = plugin;
    }

    /** 开启自定义配置流程：发标题 + 默认搭配 + 第1项 */
    public void openCustomMenu(Player p) {
        String name = p.getName();
        configs.put(name, new CustomConfig());
        steps.put(name, 0);
        p.sendMessage(Component.text("\n§6§l═══════ PVP自定义模式 ═══════\n"));
        p.sendMessage(Component.text("§7默认搭配：强制装备=是 道具开启=双杀火焰弹+5杀换新装 "
                + "破坏放置方块=允许 盾牌=默认关 徒手模式=关"));
        p.sendMessage(Component.text("§7逐项点击按钮或在聊天框输入值；输入 §c取消 §7随时退出"));
        askCurrent(p);
    }

    /** 取消整个流程（不进入PVP） */
    public void cancel(Player p) {
        configs.remove(p.getName());
        steps.remove(p.getName());
        p.sendMessage(Component.text("§c已取消自定义模式配置，未进入PVP"));
    }

    /** 处理玩家的一次聊天输入；返回 true=已消费该消息（不再进其他流程） */
    public boolean handleInput(Player p, String msg) {
        String name = p.getName();
        CustomConfig cfg = configs.get(name);
        if (cfg == null) return false;

        String m = msg.trim();
        if (m.equalsIgnoreCase("取消")) {
            cancel(p);
            return true;
        }

        int step = steps.getOrDefault(name, 0);
        switch (step) {
            case 0: // 强制装备
                if (!applyBool(p, m)) return true;
                cfg.forceEquip = lastBool;
                break;
            case 1: // 道具开启
                if (!applyBool(p, m)) return true;
                cfg.itemsOn = lastBool;
                break;
            case 2: // 击杀换装（数字）
                int v;
                try {
                    v = Integer.parseInt(m);
                } catch (NumberFormatException e) {
                    p.sendMessage(Component.text("§c请输入数字（2~64），或 取消 退出"));
                    return true;
                }
                if (v < 2 || v > 64) {
                    p.sendMessage(Component.text("§c击杀换装需在 2~64 之间，请重新输入"));
                    return true;
                }
                cfg.killsToSwap = v;
                break;
            case 3: // 破坏放置方块
                if (!applyBool(p, m)) return true;
                cfg.blockBreakPlace = lastBool;
                break;
            case 4: // 盾牌开关
                if (!applyBool(p, m)) return true;
                cfg.shieldOn = lastBool;
                break;
            case 5: // 徒手模式
                if (!applyBool(p, m)) return true;
                cfg.bareHands = lastBool;
                break;
            default:
                configs.remove(name);
                steps.remove(name);
                return false;
        }

        // 进入下一项或收尾
        int next = step + 1;
        if (next >= OPTION_NAMES.length) {
            configs.remove(name);
            steps.remove(name);
            p.sendMessage(Component.text("§a§l配置完成: " + cfg.describe()));
            // 徒手模式与强制装备是一对，必须全开
            if (cfg.bareHands && !cfg.forceEquip) {
                p.sendMessage(Component.text("§c徒手模式开启时强制装备必须同时开启，已自动补开"));
                cfg.forceEquip = true;
            }
            plugin.getPVPArenaManager().joinArena(p, cfg);
            return true;
        }
        steps.put(name, next);
        askCurrent(p);
        return true;
    }

    /** 解析 是/否 类输入；非法时提示并返回 false（保持当前步） */
    private boolean lastBool;
    private boolean applyBool(Player p, String m) {
        String t = m.toLowerCase();
        if (t.equals("是") || t.equals("y") || t.equals("yes")
                || t.equals("开") || t.equals("on") || t.equals("1") || t.equals("true")) {
            lastBool = true;
            return true;
        }
        if (t.equals("否") || t.equals("n") || t.equals("no")
                || t.equals("关") || t.equals("off") || t.equals("0") || t.equals("false")) {
            lastBool = false;
            return true;
        }
        p.sendMessage(Component.text("§c请输入 是/否(y/n) 或 开/关(on/off)；输入 取消 退出"));
        return false;
    }

    /** 输出当前项：标题行 + [是]/[否] 可点击按钮 + 底部提示分隔线 */
    private void askCurrent(Player p) {
        String name = p.getName();
        int step = steps.getOrDefault(name, 0);
        if (step < 0 || step >= OPTION_NAMES.length) return;
        CustomConfig cfg = configs.get(name);
        String cur = currentValue(cfg, step);

        p.sendMessage(Component.text("§a" + OPTION_NAMES[step] + " §7当前: §f" + cur));
        if (step == 2) {
            // 击杀换装：数字项，点按钮直接建议输入当前值±
            p.sendMessage(Component.empty()
                    .append(Component.text("§a[§f-1§a] ").clickEvent(ClickEvent.suggestCommand(
                            String.valueOf(Math.max(2, cfg.killsToSwap - 1))))
                            .hoverEvent(HoverEvent.showText(Component.text("§e点击后输入新值"))))
                    .append(Component.text("§a[§f+1§a] ").clickEvent(ClickEvent.suggestCommand(
                            String.valueOf(Math.min(64, cfg.killsToSwap + 1))))
                            .hoverEvent(HoverEvent.showText(Component.text("§e点击后输入新值"))))
                    .append(Component.text("§7或在聊天框输入数字（2~64）")));
        } else {
            p.sendMessage(Component.empty()
                    .append(Component.text("§a[§f是§a] ").clickEvent(ClickEvent.suggestCommand("是"))
                            .hoverEvent(HoverEvent.showText(Component.text("§e点击选择「是」"))))
                    .append(Component.text("§a[§f否§a] ").clickEvent(ClickEvent.suggestCommand("否"))
                            .hoverEvent(HoverEvent.showText(Component.text("§e点击选择「否」"))))
                    .append(Component.text("§7或输入 是/否(y/n)")));
        }
        p.sendMessage(Component.text("§7§l───────────────────────────────"));
    }

    private String currentValue(CustomConfig cfg, int step) {
        switch (step) {
            case 0: return cfg.forceEquip ? "是" : "否";
            case 1: return cfg.itemsOn ? "开" : "关";
            case 2: return String.valueOf(cfg.killsToSwap);
            case 3: return cfg.blockBreakPlace ? "允许" : "禁止";
            case 4: return cfg.shieldOn ? "开" : "关";
            case 5: return cfg.bareHands ? "开" : "关";
            default: return "?";
        }
    }

    /** 供其他模块读取某玩家当前生效的配置（未配置时返回默认搭配） */
    public CustomConfig getConfig(String playerName) {
        CustomConfig c = configs.get(playerName);
        return c != null ? c : new CustomConfig();
    }

    /** 是否有进行中的配置流程 */
    public boolean isConfiguring(String playerName) {
        return configs.containsKey(playerName);
    }

    /** 清空某玩家流程（掉线/离场兜底） */
    public void drop(String playerName) {
        configs.remove(playerName);
        steps.remove(playerName);
    }
}

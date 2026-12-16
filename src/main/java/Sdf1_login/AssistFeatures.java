package Sdf1_login;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.PlayerInventory;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ★ 辅助功能（灵魂出窍和自由放置板块）：
 *   1) 盔甲自动切换（鞘翅）：纵身一跃 → 未穿鞘翅则扫背包，有鞘翅自动穿上、
 *      胸甲与鞘翅对调；落地 → 若仍穿着鞘翅则自动换回胸甲。
 *      玩家已穿鞘翅 → 不干涉；背包也没有 → 放手交还原版。
 *   2) 工具自动切换：手持低耐久工具（剩余<10%）→ 背包同款满耐久（剩余≥90%）对调。
 *   玩家级开关存 灵魂出窍和自由放置/辅助功能.db；
 *   全局前提读 灵魂出窍和自由放置/配置文件.md（自动鞘翅/自动替换工具 开启才生效）。
 */
public class AssistFeatures implements Listener {

    public static final String TITLE = "§b§l辅助功能";

    private final Main plugin;
    private Connection conn;

    /** 本回合鞘翅是否由插件穿上（落地只恢复插件自己穿上的） */
    private final Map<String, Boolean> pluginEquipped = new ConcurrentHashMap<>();
    /** 上一 tick 着地状态（纵身一跃/落地检测） */
    private final Map<String, Boolean> wasOnGround = new ConcurrentHashMap<>();

    // ===== 全局前提（配置文件.md）=====
    private volatile boolean globalElytra = false;
    private volatile boolean globalTool = false;

    public AssistFeatures(Main plugin) {
        this.plugin = plugin;
        initDb();
        reloadGlobal();
    }

    // ================= DB =================
    private File dbDir() {
        File dir = new File(plugin.getDataFolder(), "灵魂出窍和自由放置");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private void initDb() {
        try {
            Class.forName("org.sqlite.JDBC");
            File dbFile = new File(dbDir(), "辅助功能.db");
            conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + dbFile.getAbsolutePath());
            try (Statement st = conn.createStatement()) {
                st.executeUpdate("CREATE TABLE IF NOT EXISTS assist_settings ("
                        + " player_name TEXT PRIMARY KEY,"
                        + " fall_elytra INTEGER NOT NULL DEFAULT 1,"
                        + " land_restore INTEGER NOT NULL DEFAULT 1,"
                        + " tool_swap INTEGER NOT NULL DEFAULT 1)");
            }
        } catch (Exception e) {
            plugin.getLogger().warning("[辅助功能] DB初始化失败: " + e.getMessage());
        }
    }

    private boolean getSetting(String playerName, String col) {
        if (conn == null) return true;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + col + " FROM assist_settings WHERE player_name=?")) {
            ps.setString(1, playerName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return rs.getInt(1) != 0;
            }
        } catch (SQLException ignored) {}
        return true; // 默认全开
    }

    private void setSetting(String playerName, String col, boolean v) {
        if (conn == null) return;
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT OR REPLACE INTO assist_settings(player_name, " + col + ") "
                        + "VALUES(?, ?)")) {
            ps.setString(1, playerName);
            ps.setInt(2, v ? 1 : 0);
            ps.executeUpdate();
        } catch (SQLException ignored) {}
    }

    // ================= 全局配置（配置文件.md 前提开关） =================
    private long cfgMtime = -1;

    public void reloadGlobal() {
        // 热重载：文件 mtime 变化才重读（2s 轮询零开销）
        try {
            File f = new File(dbDir(), "配置文件.md");
            if (!f.exists()) {
                try { plugin.saveResource("灵魂出窍和自由放置/配置文件.md", false); } catch (Exception ignored) {}
            }
            if (!f.exists()) return;
            long mt = f.lastModified();
            if (mt == cfgMtime) return;
            cfgMtime = mt;
            globalElytra = false;
            globalTool = false;
            String md = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            // md 表格：| 配置项目 | 值 | → 键值对
            java.util.Map<String, String> kv = new java.util.LinkedHashMap<>();
            boolean inTable = false;
            for (String line : md.split("\n")) {
                String t = line.trim();
                if (t.startsWith("|") && t.contains("---")) continue;
                if (t.startsWith("|") && !inTable) { inTable = true; continue; }
                if (t.startsWith("|") && inTable) {
                    String[] parts = t.split("\\|");
                    if (parts.length >= 3 && !parts[1].trim().isEmpty()) {
                        kv.put(parts[1].trim(), parts[2].trim());
                    }
                    continue;
                }
                if (inTable && !t.startsWith("|")) inTable = false;
            }
            // ★ 前提开关：配置文件里对应选项必须是开着的状态
            String e = kv.get("是否启用自动鞘翅");
            globalElytra = e != null && (e.equals("是") || e.equals("开") || e.equals("true") || e.equals("1"));
            String r = kv.get("是否启用自动替换工具/装备");
            globalTool = r != null && (r.equals("是") || r.equals("开") || r.equals("true") || r.equals("1")
                    || r.equals("替换") || r.equals("对调"));
        } catch (Exception e) {
            plugin.getLogger().warning("[辅助功能] 配置文件读取失败: " + e.getMessage());
        }
    }

    // ================= 鞘翅流程 =================
    @EventHandler
    public void onMove(PlayerMoveEvent e) {
        Player p = e.getPlayer();
        String name = p.getName();
        boolean now = p.isOnGround();
        Boolean prev = wasOnGround.put(name, now);
        if (prev == null) return;
        // 纵身一跃：离地瞬间（非鞘翅滑翔）
        if (prev && !now && !p.isFlying() && globalElytra
                && getSetting(name, "fall_elytra")) {
            onFallStart(p);
        }
        // 落地
        if (!prev && now && globalElytra) {
            onLand(p);
        }
    }

    private void onFallStart(Player p) {
        // 已穿鞘翅 → 不干涉
        if (p.getInventory().getChestplate() != null
                && p.getInventory().getChestplate().getType() == Material.ELYTRA) return;
        PlayerInventory inv = p.getInventory();
        int slot = findFirst(inv, Material.ELYTRA);
        if (slot < 0) return; // 背包也没有 → 放手交还原版
        ItemStack elytra = inv.getItem(slot);
        ItemStack chest = inv.getChestplate();
        // 对调：鞘翅穿上，胸甲放回鞘翅槽位
        inv.setItem(slot, chest);
        p.getInventory().setChestplate(elytra);
        pluginEquipped.put(p.getName(), true);
    }

    private void onLand(Player p) {
        String name = p.getName();
        if (!pluginEquipped.remove(name, Boolean.TRUE)) return; // 非插件穿上 → 不干涉
        if (!getSetting(name, "land_restore")) return;
        ItemStack chestNow = p.getInventory().getChestplate();
        if (chestNow == null || chestNow.getType() != Material.ELYTRA) return; // 玩家自己脱了
        PlayerInventory inv = p.getInventory();
        int chestSlot = findFirstChestplate(inv);
        if (chestSlot < 0) return; // 背包没有胸甲可换回 → 保持鞘翅
        ItemStack chest = inv.getItem(chestSlot);
        ItemStack elytra = chestNow;
        inv.setItem(chestSlot, elytra);
        p.getInventory().setChestplate(chest);
    }

    // ================= 工具自动切换 =================
    @EventHandler
    public void onInvClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (!e.getView().getTitle().equals(TITLE)) return;
        e.setCancelled(true);
        int raw = e.getRawSlot();
        if (raw == 11) { toggle(p, "fall_elytra"); return; }
        if (raw == 13) { toggle(p, "land_restore"); return; }
        if (raw == 15) { toggle(p, "tool_swap"); return; }
        if (raw == 49) { plugin.getGui().openMain(p); return; }
    }

    private void toggle(Player p, String col) {
        reloadGlobal(); // 开关切换时顺手刷新全局前提
        boolean cur = getSetting(p.getName(), col);
        setSetting(p.getName(), col, !cur);
        p.sendMessage("§a[辅助功能] " + labelOf(col) + "：§e" + (!cur ? "开" : "关"));
        openAssistGui(p);
    }

    private static String labelOf(String col) {
        switch (col) {
            case "fall_elytra": return "摔落自动穿鞘翅";
            case "land_restore": return "落地自动换回胸甲";
            default: return "自动更换低耐久工具";
        }
    }

    /** 背包扫描：找第一个指定材质槽位（0-8 热键 + 9-35 主背包；已装备槽自动排除） */
    private static int findFirst(Inventory inv, Material mat) {
        for (int s = 0; s < inv.getSize(); s++) {
            ItemStack it = inv.getItem(s);
            if (it != null && it.getType() == mat && it.getAmount() > 0) return s;
        }
        return -1;
    }

    /** 背包扫描：找第一个胸甲类槽位（铁/钻/金/锁链/皮革/下界合金） */
    private static int findFirstChestplate(Inventory inv) {
        for (int s = 0; s < inv.getSize(); s++) {
            ItemStack it = inv.getItem(s);
            if (it != null && it.getAmount() > 0
                    && it.getType().name().endsWith("_CHESTPLATE")) return s;
        }
        return -1;
    }

    /** 剩余耐久比例（0=全新，1=碎） */
    private static float usedRatio(ItemStack it) {
        if (it.getType().getMaxDurability() <= 0) return 0f;
        if (!(it.getItemMeta() instanceof org.bukkit.inventory.meta.Damageable dm)) return 0f;
        return dm.getDamage() / (float) it.getType().getMaxDurability();
    }

    /** 工具类判定（鞘翅等装备不参与工具切换） */
    private static boolean isTool(Material m) {
        String n = m.name();
        return n.endsWith("_SWORD") || n.endsWith("_PICKAXE") || n.endsWith("_AXE")
                || n.endsWith("_SHOVEL") || n.endsWith("_HOE");
    }

    /** 低耐久工具 → 背包同款满耐久对调 */
    public void checkToolSwap(Player p) {
        String name = p.getName();
        if (!globalTool || !getSetting(name, "tool_swap")) return;
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand == null || hand.getAmount() != 1) return;
        Material m = hand.getType();
        if (!isTool(m) || m.getMaxDurability() <= 0) return;
        float used = usedRatio(hand);
        if (used < 0.90f) return; // 剩余>10% 不动（手持剩余<10% 才发起对调）
        // 背包找同款且剩余≥90%的最高耐久槽位
        PlayerInventory inv = p.getInventory();
        int bestSlot = -1;
        float bestUsed = 1f;
        for (int s = 0; s < inv.getSize(); s++) {
            if (s >= 36 && s <= 43) continue; // armor/offhand
            ItemStack it = inv.getItem(s);
            if (it == null || it.getType() != m || it.getAmount() != 1) continue;
            float u = usedRatio(it);
            if (u <= 0.10f && u < bestUsed) { bestUsed = u; bestSlot = s; }
        }
        if (bestSlot < 0) return;
        ItemStack good = inv.getItem(bestSlot);
        // 主手槽位：热键 0-8 中与手持同款同耐久的槽
        int curSlot = -1;
        for (int s = 0; s < 9; s++) {
            ItemStack it = inv.getItem(s);
            if (it != null && it.getType() == m && it.getAmount() == 1
                    && usedRatio(it) == used) {
                curSlot = s;
                break;
            }
        }
        if (curSlot < 0) return;
        inv.setItem(curSlot, good);
        inv.setItem(bestSlot, hand);
        plugin.getLogger().info("[辅助功能] " + p.getName() + " 工具对调: " + m.name()
                + " 手持剩余" + Math.round((1 - used) * 100) + "% ↔ 背包剩余" + Math.round((1 - bestUsed) * 100) + "%");
    }

    /** 玩家+工具类型 → 上次触发时间戳（每分钟每玩家每种工具只触发一次） */
    private final Map<String, Long> lastScanTs = new ConcurrentHashMap<>();

    /**
     * ★ 工具使用触发（替代轮询）：玩家使用工具瞬间调用。
     * 去重键 = 玩家名 + 工具类型：同玩家同工具 1 分钟内只触发一次（减轻服务器压力）；
     * 换工具 / 别的玩家用工具 → 键不同 → 再次触发热重载 + 扫描。
     */
    public void onToolUse(Player p) {
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand == null || hand.getAmount() != 1) return;
        Material m = hand.getType();
        if (!isTool(m)) return;
        String key = p.getName() + ":" + m.name();
        long now = System.currentTimeMillis();
        Long last = lastScanTs.get(key);
        if (last == null || now - last >= 60_000L) {
            // 热重载去重：同玩家同工具 1 分钟内只重载一次（mtime 守卫零开销）
            lastScanTs.put(key, now);
            reloadGlobal();
        }
        // ★ 检查每次都做（不被去重窗口拦截）——否则工具从 50% 磨到 <10% 的过程
        //   全被窗口跳过，等窗口过了工具已经炸了，永远不对调
        checkToolSwap(p);
    }

    /** 挖矿瞬间触发（工具耐久主要消耗场景） */
    @EventHandler
    public void onBlockBreak(BlockBreakEvent e) {
        onToolUse(e.getPlayer());
    }

    /** 攻击瞬间触发 */
    @EventHandler
    public void onAttack(EntityDamageByEntityEvent e) {
        if (e.getDamager() instanceof Player p) onToolUse(p);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        String name = e.getPlayer().getName();
        pluginEquipped.remove(name);
        wasOnGround.remove(name);
        // 清理该玩家的触发去重键（防 Map 无限增长）
        lastScanTs.keySet().removeIf(k -> k.startsWith(name + ":"));
    }

    // ================= 辅助功能 GUI =================
    public void openAssistGui(Player p) {
        Inventory g = Bukkit.createInventory(null, 54, TITLE);
        g.setItem(11, mkToggle(p, Material.ELYTRA, "§a§l摔落自动穿鞘翅",
                "摔落时自动穿上鞘翅（胸甲入包对调）", "fall_elytra"));
        g.setItem(13, mkToggle(p, Material.IRON_CHESTPLATE, "§a§l落地自动换回胸甲",
                "落地后把鞘翅换回胸甲", "land_restore"));
        g.setItem(15, mkToggle(p, Material.DIAMOND_SWORD, "§a§l自动更换低耐久工具",
                "手持工具剩余<10%时，背包同款满耐久自动对调", "tool_swap"));
        ItemStack back = new ItemStack(Material.ARROW);
        ItemMeta bm = back.getItemMeta();
        bm.setDisplayName("§c返回主菜单");
        back.setItemMeta(bm);
        g.setItem(49, back);
        p.openInventory(g);
    }

    private ItemStack mkToggle(Player p, Material icon, String name, String desc, String col) {
        boolean on = getSetting(p.getName(), col);
        ItemStack it = new ItemStack(icon);
        ItemMeta im = it.getItemMeta();
        im.setDisplayName(name);
        List<String> lore = new ArrayList<>();
        lore.add(desc);
        lore.add("");
        lore.add("§7当前状态: " + (on ? "§a开" : "§c关"));
        lore.add("§a左键切换");
        im.setLore(lore);
        it.setItemMeta(im);
        return it;
    }

    private static ItemStack mkItem(Material m, String name, String... lore) {
        ItemStack it = new ItemStack(m);
        ItemMeta im = it.getItemMeta();
        im.setDisplayName(name);
        if (lore.length > 0) im.setLore(new ArrayList<>(java.util.Arrays.asList(lore)));
        it.setItemMeta(im);
        return it;
    }
}

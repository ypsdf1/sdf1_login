package Sdf1_login;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerItemDamageEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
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
 * ★ 辅助功能：
 *   1) 盔甲自动切换（鞘翅）：纵身一跃 → 未穿鞘翅则扫背包，有鞘翅自动穿上、
 *      胸甲与鞘翅对调；落地 → 若仍穿着鞘翅则自动换回胸甲。
 *      玩家已穿鞘翅 → 不干涉；背包也没有 → 放手交还原版。
 *   2) 工具自动切换：手持低耐久工具（剩余<10%）→ 背包同款满耐久（剩余≥90%）对调。
 *   3) 药水自动续费：墙钟校正（游戏内到期但墙钟未到→补buff；墙钟到期→抹除）；
 *      墙钟剩余<总时长的20%→扣背包最短时长药水续费（续费时长=扣除药水的实际时长）。
 *   4) 放置自动选材：放置方块时匹配相邻方块材质，自动从背包选同材质物品与手持物品对调。
 *   5) 自动修正方块角度：楼梯/半砖放置时自动修正朝向与相邻方块一致。
 *   6) 自动补货：手持物品数量≤5时，扫背包找同物品更多数量对调（独立于工具切换）。
 *   玩家级开关存 辅助功能/辅助功能.db；
 *   全局前提读 辅助功能/配置文件.md（各项开启才生效）。
 */
public class AssistFeatures implements Listener {

    public static final String TITLE = "§b§l辅助功能";

    private final Main plugin;
    private Connection conn;

    /** 本回合鞘翅是否由插件穿上（落地只恢复插件自己穿上的） */
    private final Map<String, Boolean> pluginEquipped = new ConcurrentHashMap<>();
    /** 上一 tick 着地状态（纵身一跃/落地检测） */
    private final Map<String, Boolean> wasOnGround = new ConcurrentHashMap<>();
    /** 已触发鞘翅切换（防重复） */
    private final Map<String, Boolean> elytraTriggered = new ConcurrentHashMap<>();
    /** 调试：只打印一次扫描记录 */
    private boolean debugLoggedRenew = false;

    // ===== 全局前提（配置文件.md）=====
    private volatile boolean globalElytra = false;
    private volatile boolean globalTool = false;
    private volatile boolean globalPotion = false;
    private volatile boolean globalAutoPickPlace = false;
    private volatile boolean globalAutoCorrectOrient = false;
    private volatile boolean globalAutoRestock = false;

    public AssistFeatures(Main plugin) {
        this.plugin = plugin;
        initDb();
        reloadGlobal();
    }

    // ================= DB =================
    private File dbDir() {
        File dir = new File(plugin.getDataFolder(), "辅助功能");
        if (!dir.exists() && !dir.mkdirs()) {
            plugin.getLogger().warning("[辅助功能] 目录创建失败: " + dir.getAbsolutePath());
        }
        return dir;
    }

    private void initDb() {
        try {
            Class.forName("org.sqlite.JDBC");
            File dbFile = new File(dbDir(), "辅助功能.db");
            conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + dbFile.getAbsolutePath());
            try (Statement st = conn.createStatement()) {
                // ★ WAL + 忙等待：多连接（/reload 旧实例未关）时写不再直接 SQLITE_BUSY 丢数据
                st.executeUpdate("PRAGMA journal_mode=WAL");
                st.executeUpdate("PRAGMA synchronous=FULL");
                st.executeUpdate("PRAGMA busy_timeout=5000");
                st.executeUpdate("CREATE TABLE IF NOT EXISTS assist_settings ("
                        + " player_name TEXT PRIMARY KEY,"
                        + " fall_elytra INTEGER NOT NULL DEFAULT 1,"
                        + " land_restore INTEGER NOT NULL DEFAULT 1,"
                        + " tool_swap INTEGER NOT NULL DEFAULT 1,"
                        + " potion_renew INTEGER NOT NULL DEFAULT 1,"
                        + " auto_pick_place INTEGER NOT NULL DEFAULT 1,"
                        + " auto_correct_orient INTEGER NOT NULL DEFAULT 1,"
                        + " auto_restock INTEGER NOT NULL DEFAULT 1)");
                // 老库补列（已存在则忽略）
                try { st.executeUpdate("ALTER TABLE assist_settings ADD COLUMN potion_renew INTEGER NOT NULL DEFAULT 1"); } catch (SQLException ignored) {}
                try { st.executeUpdate("ALTER TABLE assist_settings ADD COLUMN auto_pick_place INTEGER NOT NULL DEFAULT 1"); } catch (SQLException ignored) {}
                try { st.executeUpdate("ALTER TABLE assist_settings ADD COLUMN auto_correct_orient INTEGER NOT NULL DEFAULT 1"); } catch (SQLException ignored) {}
                try { st.executeUpdate("ALTER TABLE assist_settings ADD COLUMN auto_restock INTEGER NOT NULL DEFAULT 1"); } catch (SQLException ignored) {}
            }
        } catch (Exception e) {
            plugin.getLogger().warning("[辅助功能] DB初始化失败: " + e.getMessage());
        }
    }

    /** 插件卸载时关闭连接（否则 /reload 后旧连接仍占锁，新实例写入会丢） */
    public void close() {
        if (conn == null) return;
        try {
            conn.close();
        } catch (SQLException ignored) {
        }
        conn = null;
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
        // ★ UPSERT：只改目标列。原来的 INSERT OR REPLACE 会先删行再插入，
        //   未列出的列全部回落默认值(1) → 玩家每切一个开关，其它开关被静默重置，
        //   重启后看到的就是“开关回弹”。
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO assist_settings(player_name, " + col + ") VALUES(?, ?) "
                        + "ON CONFLICT(player_name) DO UPDATE SET " + col + "=excluded." + col)) {
            ps.setString(1, playerName);
            ps.setInt(2, v ? 1 : 0);
            ps.executeUpdate();
        } catch (SQLException e) {
            plugin.getLogger().warning("[辅助功能] 保存开关失败 " + playerName + "." + col
                    + ": " + e.getMessage());
        }
    }

    // ================= 全局配置（配置文件.md 前提开关） =================
    private long cfgMtime = -1;

    public void reloadGlobal() {
        // 热重载：文件 mtime 变化才重读（2s 轮询零开销）
        try {
            File f = new File(dbDir(), "配置文件.md");
            if (!f.exists()) {
                try { plugin.saveResource("辅助功能/配置文件.md", false); } catch (Exception ignored) {}
            }
            if (!f.exists()) return;
            long mt = f.lastModified();
            if (mt == cfgMtime) return;
            cfgMtime = mt;
            globalElytra = false;
            globalTool = false;
            globalPotion = false;
            globalAutoPickPlace = false;
            globalAutoRestock = false;
            String md = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            // ★ 只解析第一张表（配置区域开始→结束），第二张是文档表（默认值列会污染真实配置）
            java.util.Map<String, String> kv = new java.util.LinkedHashMap<>();
            boolean inConfig = false;
            for (String line : md.split("\n")) {
                String t = line.trim();
                if (t.contains("配置区域开始")) { inConfig = true; continue; }
                if (t.contains("配置区域结束")) { inConfig = false; continue; }
                if (!inConfig) continue;
                if (t.startsWith("|") && t.contains("---")) continue;
                if (t.startsWith("|")) {
                    String[] parts = t.split("\\|");
                    if (parts.length >= 3 && !parts[1].trim().isEmpty()) {
                        kv.put(parts[1].trim(), parts[2].trim());
                    }
                }
            }
            // ★ 前提开关：配置文件里对应选项必须是开着的状态
            String e = kv.get("是否启用自动鞘翅");
            globalElytra = e != null && (e.equals("是") || e.equals("开") || e.equals("true") || e.equals("1"));
            String r = kv.get("是否启用自动替换工具/装备");
            globalTool = r != null && (r.equals("是") || r.equals("开") || r.equals("true") || r.equals("1")
                    || r.equals("替换") || r.equals("对调"));
            String pot = kv.get("药水自动续费");
            globalPotion = pot != null && (pot.equals("是") || pot.equals("开") || pot.equals("true") || pot.equals("1"));
            String ap = kv.get("放置自动选材");
            globalAutoPickPlace = ap != null && (ap.equals("是") || ap.equals("开") || ap.equals("true") || ap.equals("1"));
            String ao = kv.get("自动矫正");
            globalAutoCorrectOrient = ao != null && (ao.equals("是") || ao.equals("开") || ao.equals("true") || ao.equals("1"));
            String ar = kv.get("自动补货");
            globalAutoRestock = ar != null && (ar.equals("是") || ar.equals("开") || ar.equals("true") || ar.equals("1"));
        } catch (Exception e) {
            plugin.getLogger().warning("[辅助功能] 配置文件读取失败: " + e.getMessage());
        }
    }

    // ================= 鞘翅流程 =================
    /**
     * ★ 触发条件：空中时「离地高度≥5」（脚下连续 5 格可通过），起跳/走出悬崖的瞬间就切换，
     *   而不是等坠落 5 格后才切。坠落一段后已失去滑翔能力，晚切等于白费一个图腾、多死一次。
     */
    @EventHandler
    public void onMove(PlayerMoveEvent e) {
        Player p = e.getPlayer();
        String name = p.getName();
        boolean now = p.isOnGround();
        Boolean prev = wasOnGround.put(name, now);
        if (prev == null) return;
        // 落地：还原胸甲，清空本次腾空状态
        if (now) {
            if (!prev && globalElytra) onLand(p);
            elytraTriggered.remove(name);
            return;
        }
        // 空中：飞行中 / 未开启 / 本次腾空已处理过 → 不处理
        if (p.isFlying() || !globalElytra || !getSetting(name, "fall_elytra")) return;
        if (elytraTriggered.containsKey(name)) return;
        // ★ 离地高度≥5 立即切换（不等坠落 5 格）
        if (hasClearDrop(e.getTo(), 5)) {
            onFallStart(p);
            elytraTriggered.put(name, true);
        }
    }

    /** 从 loc 所在方块往下连续 need 格是否全部可通过（即离地高度≥need） */
    private static boolean hasClearDrop(org.bukkit.Location loc, int need) {
        org.bukkit.World w = loc.getWorld();
        if (w == null) return false;
        int bx = loc.getBlockX(), by = loc.getBlockY(), bz = loc.getBlockZ();
        for (int i = 0; i < need; i++) {
            if (!w.getBlockAt(bx, by - i, bz).isPassable()) return false;
        }
        return true;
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
        if (raw == 49) { plugin.getGui().openMain(p); return; }
        for (ToggleDef t : TOGGLES) {
            if (t.slot() == raw) { toggle(p, t.col()); return; }
        }
    }

    private void toggle(Player p, String col) {
        reloadGlobal(); // 开关切换时顺手刷新全局前提
        // ★ 服务端总开关关着：不允许玩家开启，GUI 同步显示禁用状态
        if (!globalOf(col)) {
            p.sendMessage("§c[辅助功能] " + labelOf(col) + " 已被服务端禁用，无法开启");
            openAssistGui(p);
            return;
        }
        boolean cur = getSetting(p.getName(), col);
        setSetting(p.getName(), col, !cur);
        p.sendMessage("§a[辅助功能] " + labelOf(col) + "：§e" + (!cur ? "开" : "关"));
        openAssistGui(p);
    }

    /** 功能对应的服务端总开关（配置文件.md 前提开关） */
    private boolean globalOf(String col) {
        switch (col) {
            case "fall_elytra":
            case "land_restore": return globalElytra;
            case "tool_swap": return globalTool;
            case "potion_renew": return globalPotion;
            case "auto_correct_orient": return globalAutoCorrectOrient;
            case "auto_pick_place": return globalAutoPickPlace;
            case "auto_restock": return globalAutoRestock;
            default: return true;
        }
    }

    private static String labelOf(String col) {
        switch (col) {
            case "fall_elytra": return "摔落自动穿鞘翅";
            case "land_restore": return "落地自动换回胸甲";
            case "potion_renew": return "药水自动续费";
            case "auto_correct_orient": return "自动修正方块角度";
            case "auto_pick_place": return "放置自动选材";
            case "auto_restock": return "自动补货";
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

    // ================= 药水自动续费 =================
    /** 玩家当前墙钟记录的生效药水 */
    private static final class PotionRecord {
        final org.bukkit.potion.PotionEffectType type;
        int amplifier; // 非 final：喝药加时时更新
        long expireWallMs; // 非 final：续费顺延
        long totalDurationMs; // 非 final：喝药加时时累加（续费阈值=总时长的20%）
        PotionRecord(org.bukkit.potion.PotionEffectType t, int a, long e, long d) {
            type = t; amplifier = a; expireWallMs = e; totalDurationMs = d;
        }
    }
    private final Map<String, List<PotionRecord>> activePotions = new ConcurrentHashMap<>();

    /**
     * 读取药水主效果（Paper 26：PotionMeta 无 getMainEffect）：
     * ① 自定义效果优先（模组/命令给的药水）；
     * ② ★ 否则回退到基础 PotionType（原版酿造的药水 customEffects 为空——
     *    之前只走 getCustomEffects() 导致背包原版药水永远读不到 → 续费找不到可扣的药水）。
     */
    private static org.bukkit.potion.PotionEffect readPotionEffect(ItemStack it) {
        if (it == null) return null; // 空槽位（背包扫描时 getItem 返回 null）
        if (it.getType() != Material.POTION && it.getType() != Material.SPLASH_POTION
                && it.getType() != Material.LINGERING_POTION) return null;
        if (!(it.getItemMeta() instanceof org.bukkit.inventory.meta.PotionMeta pm)) return null;
        java.util.Collection<org.bukkit.potion.PotionEffect> custom = pm.getCustomEffects();
        if (custom != null && !custom.isEmpty()) return custom.iterator().next();
        org.bukkit.potion.PotionType base = pm.getBasePotionType();
        if (base != null && base != org.bukkit.potion.PotionType.WATER) {
            org.bukkit.potion.PotionEffectType t = base.getEffectType();
            if (t != null) {
                // Paper 26: getPotionEffects() 返回 List<PotionEffect>，取第一个拿 duration
                java.util.List<org.bukkit.potion.PotionEffect> effects = base.getPotionEffects();
                if (effects != null && !effects.isEmpty()) {
                    org.bukkit.potion.PotionEffect eff = effects.get(0);
                    return new org.bukkit.potion.PotionEffect(t, eff.getDuration(), 0);
                }
                return new org.bukkit.potion.PotionEffect(t, 900, 0); // 兜底 45s
            }
        }
        return null;
    }

    /**
     * 喝药记录（EntityPotionEffectEvent，直接捕获游戏内真实效果）：
     * 只记录玩家主动喝/喷溅（POTION_DRINK/POTION_SPLASH），跳过我们自己补的（PLUGIN）
     * 与瞬间效果（时长0）。墙钟到期 = now + 游戏内真实 tick 时长。
     * 同效果已有记录 → 加时（墙钟顺延），不新增。
     */
    @EventHandler
    public void onPotionEffect(org.bukkit.event.entity.EntityPotionEffectEvent e) {
        if (!globalPotion) return;
        org.bukkit.event.entity.EntityPotionEffectEvent.Cause c = e.getCause();
        if (c != org.bukkit.event.entity.EntityPotionEffectEvent.Cause.POTION_DRINK
                && c != org.bukkit.event.entity.EntityPotionEffectEvent.Cause.POTION_SPLASH) return;
        if (e.getAction() != org.bukkit.event.entity.EntityPotionEffectEvent.Action.ADDED) return;
        if (!(e.getEntity() instanceof Player p)) return;
        org.bukkit.potion.PotionEffect eff = e.getNewEffect();
        if (eff == null || eff.getDuration() <= 0) return; // 瞬间效果（治疗等）跳过
        long addMs = eff.getDuration() * 50L; // tick→ms
        String name = p.getName();
        List<PotionRecord> list = activePotions.computeIfAbsent(name, k -> new ArrayList<>());
        for (PotionRecord r : list) {
            if (r.type == eff.getType()) {
                r.expireWallMs += addMs;
                r.totalDurationMs += addMs;
                if (eff.getAmplifier() > r.amplifier) r.amplifier = eff.getAmplifier();
                plugin.getLogger().info("[辅助功能] " + name + " 喝药加时: " + eff.getType().getName()
                        + " +" + (addMs / 1000) + "s amp=" + r.amplifier
                        + " totalDuration=" + (r.totalDurationMs / 1000) + "s");
                return;
            }
        }
        list.add(new PotionRecord(eff.getType(), eff.getAmplifier(),
                System.currentTimeMillis() + addMs, addMs));
        plugin.getLogger().info("[辅助功能] " + name + " 喝药记录: " + eff.getType().getName()
                + " 游戏内" + eff.getDuration() + "tick → 墙钟" + (addMs / 1000) + "s"
                + " totalDuration=" + (addMs / 1000) + "sthreshold=" + (addMs / 1000 * 0.2) + "s");
    }

    /**
     * 墙钟校正扫描（1s 一次，只遍历 activePotions 记录表，开销可忽略）：
     * ① 墙钟到期 → 抹除记录（若游戏内仍有该效果 → removePotionEffect 强制同步，tick 被调延长的情况）；
     * ② 游戏内效果没了但墙钟未到 → 补 buff（tick 被调/没足额给）；
     * ③ 墙钟剩余 < 总时长的 20% → 续费。
     */
    private void checkPotionRenew(Player p) {
        String name = p.getName();
        if (!globalPotion) return;
        boolean playerOn = getSetting(name, "potion_renew");
        List<PotionRecord> list = activePotions.get(name);
        if (list == null || list.isEmpty()) return;
        // 调试：首次扫描时打印所有记录
        if (!debugLoggedRenew) {
            debugLoggedRenew = true;
            for (PotionRecord rec : list) {
                plugin.getLogger().info("[辅助功能][DEBUG] " + name + " 扫描记录: "
                        + rec.type.getName() + " amp=" + rec.amplifier
                        + " expireIn=" + (rec.expireWallMs - System.currentTimeMillis()) / 1000 + "s"
                        + " totalDuration=" + rec.totalDurationMs / 1000 + "s"
                        + " threshold=" + (rec.totalDurationMs * 0.2 / 1000) + "s"
                        + " playerOn=" + playerOn);
            }
        }
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (int i = list.size() - 1; i >= 0; i--) {
            PotionRecord rec = list.get(i);
            if (now >= rec.expireWallMs) {
                list.remove(i); changed = true;
                if (p.hasPotionEffect(rec.type)) p.removePotionEffect(rec.type); // 墙钟到期 → 强制抹除游戏内残留
                continue;
            }
            // 游戏内没了但墙钟未到 → 按实测 TPS 换算补 buff（一次补满墙钟剩余，实打实）
            // ★ 构造器顺序是 (type, duration, amplifier)——duration 在前！
            if (!p.hasPotionEffect(rec.type)) {
                long remainMs = rec.expireWallMs - now;
                long ticks = (long) (remainMs / 1000.0 * measuredTps);
                int dur = Math.max(20, (int) ticks);
                p.addPotionEffect(new org.bukkit.potion.PotionEffect(
                        rec.type, dur, rec.amplifier));
                boolean after = p.hasPotionEffect(rec.type);
                plugin.getLogger().info("[辅助功能] " + name + " 补buff: " + rec.type.getName()
                        + " amp=" + rec.amplifier + " 墙钟剩" + (remainMs / 1000) + "s → " + dur
                        + "tick(tps=" + (int) measuredTps + ") 补后复查=" + after);
            }
            if (!playerOn) continue;
            // ★ 续费阈值：剩余时间 ≤ 总时长的 20%（不固定 30s，短时长药水也能正确触发）
            if (rec.expireWallMs - now <= rec.totalDurationMs * 0.2) {
                int slot = findShortestPotion(p.getInventory());
                if (slot < 0) continue; // 背包没有 → 放手（到期自然消失）
                ItemStack potion = p.getInventory().getItem(slot);
                org.bukkit.potion.PotionEffect eff = readPotionEffect(potion);
                if (eff == null) continue;
                long durMs = eff.getDuration() * 50L; // 扣掉的药水是多久的 → 续费多久
                int amt = potion.getAmount();
                if (amt <= 1) { p.getInventory().setItem(slot, null); }
                else { potion.setAmount(amt - 1); p.getInventory().setItem(slot, potion); }
                rec.expireWallMs += durMs; // 墙钟按该药水时长顺延
                long renewTicks = (long) (durMs / 1000.0 * measuredTps); // 按实测 TPS 换算
                p.addPotionEffect(new org.bukkit.potion.PotionEffect(
                        rec.type, Math.max(20, (int) renewTicks), rec.amplifier));
                changed = true;
                // ★ 标题栏通知：扣除xx药水(等级)1瓶，续费xx秒，到期时间还剩xx秒
                long remainAfter = rec.expireWallMs - now;
                p.sendMessage("§a[辅助功能] §f扣除" + eff.getType().getName()
                        + "(等级" + (rec.amplifier + 1) + ")1瓶，续费" + (durMs / 1000) + "秒，"
                        + "到期时间还剩" + (remainAfter / 1000) + "秒");
                plugin.getLogger().info("[辅助功能] " + name + " 药水续费: " + rec.type.getName()
                        + " 扣" + (durMs / 1000) + "s药水(剩" + (amt - 1) + "瓶) 续费" + (durMs / 1000) + "s"
                        + " 到期剩" + (remainAfter / 1000) + "s");
            }
        }
        if (changed && list.isEmpty()) activePotions.remove(name);
    }

    /** 背包找时长最短的任意种类药水（喷溅/普通/滞留均可） */
    private static int findShortestPotion(Inventory inv) {
        int bestSlot = -1;
        int bestDur = Integer.MAX_VALUE;
        for (int s = 0; s < inv.getSize(); s++) {
            org.bukkit.potion.PotionEffect eff = readPotionEffect(inv.getItem(s));
            if (eff == null) continue;
            int d = eff.getDuration();
            if (d > 0 && d < bestDur) { bestDur = d; bestSlot = s; }
        }
        return bestSlot;
    }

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

    /** ★ 耐久变化瞬间触发（挖掘/耕地/任何消耗途径全覆盖，最精准钩子） */
    @EventHandler
    public void onItemDamage(PlayerItemDamageEvent e) {
        // ★ 不能在事件里改手持槽：原版随后还要结算耐久/消耗，扣的是被换走的那组
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!p.isOnline()) return;
            onToolUse(p);
            checkAutoRestock(p);
        });
    }

    // ================= 自动修正方块角度 =================
    /**
     * 半砖&楼梯放置时，自动修正朝向/高度与相邻方块一致。
     * ★ 不再"放下后再改"（会被服务端后续写入/邻居更新覆盖），改为：
     *   取消原版放置 → 等 1 tick（服务端恢复原方块后）按修正数据自己放置（applyPhysics=false）
     *   → 扣除手中物品。
     * ★ 优先参考玩家点击的方块（getBlockAgainst），没有再搜六方向邻居。
     * 楼梯：复制 half + facing（facing 相同时才复制 shape，否则用直梯避免内/外角错乱）；
     * 半砖：复制 type（上/下；双砖不复制，否则凭空变整块）。
     * ★ 用 HIGH 优先级，确保先于「放置自动选材」(HIGHEST) 执行。
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onCorrectOrientation(org.bukkit.event.block.BlockPlaceEvent e) {
        if (!globalAutoCorrectOrient) return;
        Player p = e.getPlayer();
        if (!getSetting(p.getName(), "auto_correct_orient")) return;

        Block placed = e.getBlockPlaced();
        org.bukkit.block.data.BlockData placedData = placed.getBlockData();
        boolean isStairs = placedData instanceof org.bukkit.block.data.type.Stairs;
        boolean isSlab = placedData instanceof org.bukkit.block.data.type.Slab;
        if (!isStairs && !isSlab) return;
        if (isSlab && ((org.bukkit.block.data.type.Slab) placedData).getType()
                == org.bukkit.block.data.type.Slab.Type.DOUBLE) return;

        // 参考方块列表：先点击方块，再六方向邻居
        List<Block> refs = new ArrayList<>();
        refs.add(e.getBlockAgainst());
        for (BlockFace face : new BlockFace[]{BlockFace.NORTH, BlockFace.SOUTH,
                BlockFace.EAST, BlockFace.WEST, BlockFace.DOWN, BlockFace.UP}) {
            refs.add(placed.getRelative(face));
        }

        org.bukkit.block.data.BlockData corrected = null;
        for (Block ref : refs) {
            if (ref == null || ref.equals(placed) || ref.getType() != placed.getType()) continue;
            org.bukkit.block.data.BlockData adjData = ref.getBlockData();
            if (isStairs && adjData instanceof org.bukkit.block.data.type.Stairs adj) {
                org.bukkit.block.data.type.Stairs cur =
                        (org.bukkit.block.data.type.Stairs) placedData.clone();
                cur.setHalf(adj.getHalf());
                cur.setFacing(adj.getFacing());
                cur.setShape(cur.getFacing() == adj.getFacing() ? adj.getShape()
                        : org.bukkit.block.data.type.Stairs.Shape.STRAIGHT);
                corrected = cur;
                break;
            }
            if (isSlab && adjData instanceof org.bukkit.block.data.type.Slab adj
                    && adj.getType() != org.bukkit.block.data.type.Slab.Type.DOUBLE) {
                org.bukkit.block.data.type.Slab cur =
                        (org.bukkit.block.data.type.Slab) placedData.clone();
                cur.setType(adj.getType());
                corrected = cur;
                break;
            }
        }
        if (corrected == null || corrected.equals(placedData)) return;

        // ★ 取消原版放置。注意：取消后服务端会在事件返回后把方块恢复原状，
        //   所以不能在这里 setBlockData（会被恢复覆盖 → 方块直接消失、放不出来）。
        //   延迟 1 tick，等恢复完成后再由我们自己按修正数据放置并扣除物品。
        e.setCancelled(true);
        final org.bukkit.block.data.BlockData toPlace = corrected;
        final Material placedMat = placedData.getMaterial();
        final EquipmentSlot handSlot = e.getHand();
        final Block target = placed;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!p.isOnline()) return;
            // 目标位置必须已恢复（空气/水/可替换方块才放；有其他方块说明被别的插件占了）
            Material at = target.getType();
            if (!at.isAir() && at != Material.WATER && !target.isReplaceable()) return;
            PlayerInventory inv = p.getInventory();
            ItemStack hand = handSlot == EquipmentSlot.OFF_HAND
                    ? inv.getItemInOffHand() : inv.getItemInMainHand();
            if (hand == null || hand.getType() != placedMat) return; // 玩家换手/换物品了，放弃
            int before = hand.getAmount();
            target.setBlockData(toPlace, false);
            if (target.getType() != placedMat) return; // 没放成功就不扣
            if (p.getGameMode() != GameMode.CREATIVE) {
                ItemStack left = hand.clone();
                left.setAmount(hand.getAmount() - 1);
                if (left.getAmount() <= 0) left = new ItemStack(Material.AIR);
                if (handSlot == EquipmentSlot.OFF_HAND) inv.setItemInOffHand(left);
                else inv.setItemInMainHand(left);
            }
            // 与选材/补货的日志分开，方便事后核对「一次放置到底扣了几次」
            plugin.getLogger().info("[辅助功能] " + p.getName() + " 角度矫正: 放置" + placedMat.name()
                    + " 扣1 → 剩余" + Math.max(0, before - 1));
        });
    }

    // ================= 放置自动选材 =================
    /**
     * 放置方块时匹配相邻方块材质，自动从背包选同材质物品与手持物品对调。
     * ★ 必须在放置前对调：取消原版放置 → 对调手持↔背包 → 手动放置方块。
     *   否则方块已放下去再对调 = 多出一个方块（玩家白赚一个）。
     * 背包没有 → 放行交给原版。
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onAutoPickPlace(org.bukkit.event.block.BlockPlaceEvent e) {
        Player p = e.getPlayer();
        if (e.isCancelled()) return; // 角度矫正已取消原版放置并自行放置，不能再放一次
        if (!globalAutoPickPlace || !getSetting(p.getName(), "auto_pick_place")) {
            restockNextTick(p);
            return;
        }
        ItemStack hand = e.getItemInHand();
        if (hand == null || hand.getAmount() <= 0) { restockNextTick(p); return; }
        Material handMat = hand.getType();
        if (!handMat.isBlock()) { restockNextTick(p); return; }
        Block placed = e.getBlockPlaced();
        // ★ 邻居优先级：先看玩家点击的那个方块（树干侧面 → 树干），再水平四向，最后头顶/脚下。
        //   原来 DOWN 排第一，站在地面/平台上时永远先匹配脚下，树干旁边的方块永远选不到木头。
        List<Block> refs = new ArrayList<>();
        refs.add(e.getBlockAgainst());
        for (BlockFace face : new BlockFace[]{BlockFace.NORTH, BlockFace.SOUTH,
                BlockFace.EAST, BlockFace.WEST, BlockFace.UP, BlockFace.DOWN}) {
            refs.add(placed.getRelative(face));
        }
        Material adjMat = null;
        for (Block ref : refs) {
            if (ref == null || ref.equals(placed)) continue;
            Material rm = ref.getType();
            if (rm.isBlock() && rm != handMat) {
                adjMat = rm;
                break;
            }
        }
        if (adjMat == null) { restockNextTick(p); return; } // 相邻没有不同材质的方块 → 放行
        // 背包找同材质物品（数量>0）
        PlayerInventory inv = p.getInventory();
        int bestSlot = -1;
        int bestAmt = 0;
        for (int s = 0; s < inv.getSize(); s++) {
            if (s >= 36 && s <= 43) continue; // armor/offhand
            ItemStack it = inv.getItem(s);
            if (it == null || it.getType() != adjMat || it.getAmount() <= 0) continue;
            if (it.getAmount() > bestAmt) { bestAmt = it.getAmount(); bestSlot = s; }
        }
        if (bestSlot < 0) { restockNextTick(p); return; } // 背包没有 → 放行交给原版
        // ★ 取消原版放置
        e.setCancelled(true);
        // ★ 不在事件里改手持槽：原版在事件返回后结算消耗，useItem 已指向被换到背包的那组，
        //   结果是「一次放置扣两种方块」（木头+草方块同时 -1）。下一 tick 再对调并只扣一次。
        final Material targetMat = adjMat;
        final int slot = bestSlot;
        final int handAmt = hand.getAmount();
        final Block target = placed;
        final EquipmentSlot handSlot = e.getHand();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!p.isOnline()) return;
            Material at = target.getType();
            if (!at.isAir() && at != Material.WATER && !target.isReplaceable()) return;
            PlayerInventory pi = p.getInventory();
            ItemStack now = handSlot == EquipmentSlot.OFF_HAND
                    ? pi.getItemInOffHand() : pi.getItemInMainHand();
            // 手持已经变了（换物品/被别的功能换走）→ 放弃，避免扣错组
            if (now == null || now.getType() != handMat || now.getAmount() != handAmt) return;
            ItemStack fromBag = pi.getItem(slot);
            if (fromBag == null || fromBag.getType() != targetMat) return;
            int fromAmt = fromBag.getAmount();
            target.setType(targetMat, false);
            if (target.getType() != targetMat) return; // 没放成功就不扣
            ItemStack bagAfter = now.clone();
            ItemStack handAfter = fromBag.clone();
            int left = fromAmt - 1;
            handAfter.setAmount(left);
            pi.setItem(slot, bagAfter);
            if (handSlot == EquipmentSlot.OFF_HAND) {
                pi.setItemInOffHand(left > 0 ? handAfter : null);
            } else {
                pi.setItemInMainHand(left > 0 ? handAfter : null);
            }
            plugin.getLogger().info("[辅助功能] " + p.getName() + " 放置选材: 手持" + handMat.name()
                    + "(" + handAmt + ") ↔ 背包" + targetMat.name() + " 槽" + slot
                    + "(" + fromAmt + ") → 放置1个，槽内剩余" + left);
            checkAutoRestock(p);
        });
    }

    /** ★ 补货统一延后一 tick：事件里改手持槽会被原版随后的消耗结算扣到“被换走的那组” */
    private void restockNextTick(Player p) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (p.isOnline()) checkAutoRestock(p);
        });
    }

    // ================= 自动补货 =================
    /**
     * 手持物品数量≤5时，扫背包找同物品更多数量对调。
     * 独立于工具切换（工具切换只看耐久，这里看数量）。
     * ★ 用定时扫描（每2秒）：PlayerItemDamageEvent 只对有耐久物品触发，
     *   面包/食物等无耐久物品永远不触发 → 必须定时扫。
     */
    private void checkAutoRestock(Player p) {
        checkAutoRestock(p, null);
    }

    /**
     * @param consumed 刚被消耗的材质（食物事件延迟一 tick 调用时传入）：
     *                 手持已空则继续补同种食物（无限食物）；玩家已换手则放弃。
     */
    private void checkAutoRestock(Player p, Material consumed) {
        if (!globalAutoRestock) return;
        if (!getSetting(p.getName(), "auto_restock")) return;
        PlayerInventory inv = p.getInventory();
        ItemStack hand = inv.getItemInMainHand();
        boolean empty = hand == null || hand.getAmount() <= 0;
        if (!empty && consumed != null && hand.getType() != consumed) return; // 玩家已换手
        Material m = empty ? consumed : hand.getType();
        if (m == null) return;
        // 空手只在吃完食物后补同种食物；药水等不自动补（同 Material 不同效果会拿错）
        if (empty && !m.isEdible()) return;
        if (!empty && hand.getAmount() > 5) return;
        // 背包找同材质且数量更多的槽位
        int bestSlot = -1;
        int bestAmt = empty ? 0 : hand.getAmount();
        for (int s = 0; s < inv.getSize(); s++) {
            if (s >= 36 && s <= 43) continue; // armor/offhand
            ItemStack it = inv.getItem(s);
            if (it == null || it.getType() != m || it.getAmount() <= bestAmt) continue;
            bestSlot = s;
            bestAmt = it.getAmount();
        }
        if (bestSlot < 0) return; // 背包没有更多的
        ItemStack more = inv.getItem(bestSlot);
        int moreAmt = more.getAmount();
        int oldAmt = empty ? 0 : hand.getAmount();
        inv.setItem(bestSlot, empty ? null : hand);
        inv.setItemInMainHand(more);
        // 日志打对调后的真实库存（不是对调前的镜像），事后可直接从日志判断是否真的换掉了
        ItemStack afterHand = inv.getItemInMainHand();
        ItemStack afterSlot = inv.getItem(bestSlot);
        plugin.getLogger().info("[辅助功能] " + p.getName() + " 自动补货: " + m.name()
                + " 手持" + oldAmt + " ↔ 槽" + bestSlot + "(" + moreAmt + ")"
                + " → 手持" + (afterHand == null ? 0 : afterHand.getAmount())
                + " 槽" + bestSlot + "(" + (afterSlot == null ? 0 : afterSlot.getAmount()) + ")");
    }

    /** ★ 被动触发1：食物消耗（PlayerItemConsumeEvent） */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onConsume(org.bukkit.event.player.PlayerItemConsumeEvent e) {
        Player p = e.getPlayer();
        Material consumed = e.getItem().getType();
        int preAmount = e.getItem().getAmount();
        // 副手食用：不动主手（否则会拿错槽位）
        if (e.getHand() == EquipmentSlot.OFF_HAND) return;
        // ★ 必须等原版把消耗流程走完（扣数量、结算饱食度/药水效果）再对调：
        //   在事件里直接改手持槽，原版随后扣的是刚换进来的那组 → 数量错乱。
        Bukkit.getScheduler().runTask(plugin, () -> restockAfterConsume(p, consumed, preAmount, 0));
    }

    /**
     * 下一 tick 再对调，并确认原版确实已扣数量：
     * 手持仍是「刚吃的那组、数量没变」说明消耗还没结算（极端时序/创造模式），
     * 再等一 tick 重试，最多 5 次后按现状处理，避免在错误时机改手持槽。
     */
    private void restockAfterConsume(Player p, Material consumed, int preAmount, int retries) {
        if (!p.isOnline()) return;
        ItemStack hand = p.getInventory().getItemInMainHand();
        int now = hand == null ? 0 : hand.getAmount();
        if (retries < 5 && now == preAmount && (hand == null || hand.getType() == consumed)) {
            Bukkit.getScheduler().runTask(plugin,
                    () -> restockAfterConsume(p, consumed, preAmount, retries + 1));
            return;
        }
        checkAutoRestock(p, consumed);
    }

    /** ★ 被动触发2：方块破坏（BlockBreakEvent） */
    @EventHandler
    public void onBreak(org.bukkit.event.block.BlockBreakEvent e) {
        restockNextTick(e.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        String name = e.getPlayer().getName();
        pluginEquipped.remove(name);
        wasOnGround.remove(name);
        elytraTriggered.remove(name);
        activePotions.remove(name);
        // 清理该玩家的触发去重键（防 Map 无限增长）
        lastScanTs.keySet().removeIf(k -> k.startsWith(name + ":"));
    }

    /**
     * 墙钟校正扫描（1s 一次）：墙钟到期抹除 / 游戏内缺失补 buff / 即将到期续费。
     * 只遍历 activePotions 记录表（非全服玩家），开销可忽略。
     */
    /** 实测服务器 TPS（游戏 tick 增量/墙钟增量；200tps 服务器按 20tps 换算会缩水 10 倍） */
    private long lastProbeTick = -1;
    private long lastProbeMs = -1;
    private volatile double measuredTps = 20.0;

    public void startPotionScanner() {
        Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            reloadGlobal(); // mtime 守卫：未变零开销——改完配置文件 1s 内生效，无需重启
            syncOpenGuis(); // 已打开的辅助功能 GUI 与服务端总开关同步
            // TPS 实测：游戏 tick 增量 / 墙钟增量（每次扫描都更新——20tick周期在200tps下仅100ms，
            // 若加 dm>500 门槛则永远测不到 → measuredTps 停在20 → 补buff按20tps换算缩水1/10）
            long t = Bukkit.getCurrentTick();
            long ms = System.currentTimeMillis();
            if (lastProbeTick > 0 && ms > lastProbeMs) {
                long dt = t - lastProbeTick;
                long dm = ms - lastProbeMs;
                if (dt > 0) measuredTps = Math.max(1.0, dt * 1000.0 / dm);
            }
            lastProbeTick = t;
            lastProbeMs = ms;
            if (!globalPotion) return;
            for (Player p : Bukkit.getOnlinePlayers()) checkPotionRenew(p);
        }, 10L, 10L);
    }

    // ================= 辅助功能 GUI =================
    /** 一个开关项：槽位 / 图标 / 名称 / 说明 / 数据库列 */
    private record ToggleDef(int slot, Material icon, String name, String desc, String col) {}

    private static final java.util.List<ToggleDef> TOGGLES = java.util.List.of(
            new ToggleDef(11, Material.ELYTRA, "§a§l摔落自动穿鞘翅",
                    "摔落时自动穿上鞘翅（胸甲入包对调）", "fall_elytra"),
            new ToggleDef(13, Material.IRON_CHESTPLATE, "§a§l落地自动换回胸甲",
                    "落地后把鞘翅换回胸甲", "land_restore"),
            new ToggleDef(15, Material.DIAMOND_SWORD, "§a§l自动更换低耐久工具",
                    "手持工具剩余<10%时，背包同款满耐久自动对调", "tool_swap"),
            new ToggleDef(17, Material.POTION, "§a§l药水自动续费",
                    "药水剩余≤总时长20%时，扣背包最短时长药水续费\n喷溅/普通/滞留均可", "potion_renew"),
            new ToggleDef(19, Material.STONE_SLAB, "§a§l自动修正方块角度",
                    "楼梯/半砖放置时自动修正朝向\n与相邻方块一致", "auto_correct_orient"),
            new ToggleDef(21, Material.STONE, "§a§l放置自动选材",
                    "放置方块时匹配相邻材质\n自动从背包选同材质物品对调", "auto_pick_place"),
            new ToggleDef(23, Material.BREAD, "§a§l自动补货",
                    "手持物品≤5时扫背包\n找同物品更多数量对调", "auto_restock"));

    public void openAssistGui(Player p) {
        reloadGlobal(); // GUI 反映最新总开关
        Inventory g = Bukkit.createInventory(null, 54, TITLE);
        for (ToggleDef t : TOGGLES) g.setItem(t.slot(), mkToggle(p, t));
        ItemStack back = new ItemStack(Material.ARROW);
        ItemMeta bm = back.getItemMeta();
        bm.setDisplayName("§c返回主菜单");
        back.setItemMeta(bm);
        g.setItem(49, back);
        p.openInventory(g);
    }

    /**
     * 已打开的 GUI 与服务端总开关同步（1s 轮询里调用）：
     * 总开关被关掉后，槽位立即变为禁用样式，并提示玩家一次。
     */
    public void syncOpenGuis() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            org.bukkit.inventory.InventoryView view = p.getOpenInventory();
            if (!TITLE.equals(view.getTitle())) continue;
            Inventory top = view.getTopInventory();
            for (ToggleDef t : TOGGLES) {
                ItemStack want = mkToggle(p, t);
                ItemStack cur = top.getItem(t.slot());
                if (cur != null && cur.equals(want)) continue;
                top.setItem(t.slot(), want);
                if (!globalOf(t.col())) {
                    p.sendMessage("§c[辅助功能] " + labelOf(t.col()) + " 已被服务端禁用");
                }
            }
        }
    }

    private ItemStack mkToggle(Player p, ToggleDef t) {
        boolean on = getSetting(p.getName(), t.col());
        boolean global = globalOf(t.col());
        ItemStack it = new ItemStack(t.icon());
        ItemMeta im = it.getItemMeta();
        List<String> lore = new ArrayList<>();
        lore.add(t.desc());
        lore.add("");
        if (global) {
            im.setDisplayName(t.name());
            lore.add("§7当前状态: " + (on ? "§a开" : "§c关"));
            lore.add("§a左键切换");
        } else {
            im.setDisplayName("§7§l" + t.name().replaceAll("§.", ""));
            lore.add("§7当前状态: §c关 §8(服务端禁用)");
            lore.add("§c该辅助功能已被服务器关闭");
            lore.add("§8个人开关保留: " + (on ? "开" : "关"));
        }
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

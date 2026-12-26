package Sdf1_login;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerInteractEvent;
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
 *   7) 自动种植：站在耕地内时，以自身为中心铺开 3×3，自动播种手中农作物并扣背包。
 *   8) 自适应武器：近战攻击时按玩家偏好（剑/斧/关闭）自动切换主手武器。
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

    // ===== 辅助功能设置内存缓存（主线程零 DB I/O） =====
    /**
     * 缓存 assist_settings 表全部行（键=normName，值=各列原始值）。
     * 主线程热路径（startPotionScanner 每 0.5s 跑一次）读的是这份内存 map，
     * 绝不碰 SQLite——WAL 写锁等待 5000ms 不会拖死主线程。
     * 值用 String 存（统一各列类型），读取时再转型。
     */
    private volatile Map<String, Map<String, String>> settingCache = new ConcurrentHashMap<>();
    /** 缓存是否已从 DB 加载过（首次 getSetting 冷启动时同步加载一次） */
    private volatile boolean cacheLoaded = false;
    /** 异步全量刷新计时（30s 一次，防外部改库失步） */
    private long lastCacheRefreshTs = 0;

    // ===== 全局前提（配置文件.md）=====
    private volatile boolean globalElytra = false;
    private volatile boolean globalTool = false;
    private volatile boolean globalPotion = false;
    private volatile boolean globalAutoPickPlace = false;
    private volatile boolean globalAutoCorrectOrient = false;
    private volatile boolean globalAutoRestock = false;
    private volatile boolean globalAutoPlant = false;
    private volatile boolean globalAutoHarvest = false;
    private volatile boolean globalAutoWeapon = false;

    // ===== 进阶配置（配置文件.md 的 json 块）：药水续费按效果类型分别授权 =====
    // ★ 基础配置的「药水自动续费」+ 这里对应类型（正面/中性/负面 3 选 1）全开才续费。
    //   默认只续正面效果（json 缺失/解析失败时也走这个默认）。
    private volatile boolean potionRenewPositive = true;
    private volatile boolean potionRenewNeutral = false;
    private volatile boolean potionRenewNegative = false;
    /** 自定义覆盖：键=药水名（中文名/英文名/ID 均可），值=true 续费 / false 不续费 */
    private volatile Map<String, Boolean> potionRenewCustom = new ConcurrentHashMap<>();

    public AssistFeatures(Main plugin) {
        this.plugin = plugin;
        initDb();
        reloadGlobal(true);
    }

    // ================= DB =================
    /** 缓存的「辅助功能」目录（15s 内复用，避免每 2s 周期任务都 File.exists+mkdirs 卡主线程） */
    private File dbDirCache;
    private long dbDirCacheTs;

    private File dbDir() {
        File cached = dbDirCache;
        if (cached != null) {
            return cached; // 缓存命中：零磁盘 I/O（目录路径在插件生命周期内不变，无需重探）
        }
        File dir = new File(plugin.getDataFolder(), "辅助功能");
        if (!dir.exists() && !dir.mkdirs()) {
            plugin.getLogger().warning("[辅助功能] 目录创建失败: " + dir.getAbsolutePath());
        }
        dbDirCache = dir;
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
                        + " auto_restock INTEGER NOT NULL DEFAULT 1,"
                        + " auto_plant INTEGER NOT NULL DEFAULT 1,"
                        + " auto_harvest INTEGER NOT NULL DEFAULT 1,"
                        + " auto_weapon INTEGER NOT NULL DEFAULT 1,"
                        + " weapon_mode TEXT NOT NULL DEFAULT 'sword')");
                // 老库补列：显式检查每列是否存在，缺哪列补哪列（幂等 + 打日志确认）
                ensureColumns(st);
                // 老库行名迁移：历史上按原始大小写存行（如 "YoupaishidIfu"），
                // 现在统一按 NFKC+小写 存储，避免大小写变体产生重复行、丢失个性化配置。
                migrateRowNames(st);
            }
        } catch (Exception e) {
            plugin.getLogger().warning("[辅助功能] DB初始化失败: " + e.getMessage());
        }
        // 启动时同步加载一次设置缓存（此时主线程刚构造，DB 锁竞争最小）
        if (conn != null) refreshSettingCache(true);
    }

    /**
     * 全量刷新 assist_settings 缓存（DB → 内存）。
     * @param sync true=同步执行（启动/写后）；false=异步（周期兜底）
     */
    private void refreshSettingCache(boolean sync) {
        lastCacheRefreshTs = System.currentTimeMillis();
        if (conn == null) return;
        Runnable task = () -> {
            if (conn == null) return;
            try (java.sql.Statement st = conn.createStatement();
                 java.sql.ResultSet rs = st.executeQuery(
                         "SELECT player_name, fall_elytra, land_restore, tool_swap, potion_renew, "
                                 + "auto_pick_place, auto_correct_orient, auto_restock, auto_plant, "
                                 + "auto_harvest, auto_weapon, weapon_mode FROM assist_settings")) {
                Map<String, Map<String, String>> fresh = new ConcurrentHashMap<>();
                while (rs.next()) {
                    String name = normName(rs.getString(1));
                    Map<String, String> row = new java.util.HashMap<>();
                    row.put("fall_elytra", rs.getString(2));
                    row.put("land_restore", rs.getString(3));
                    row.put("tool_swap", rs.getString(4));
                    row.put("potion_renew", rs.getString(5));
                    row.put("auto_pick_place", rs.getString(6));
                    row.put("auto_correct_orient", rs.getString(7));
                    row.put("auto_restock", rs.getString(8));
                    row.put("auto_plant", rs.getString(9));
                    row.put("auto_harvest", rs.getString(10));
                    row.put("auto_weapon", rs.getString(11));
                    row.put("weapon_mode", rs.getString(12));
                    fresh.put(name, row);
                }
                this.settingCache = fresh;
                this.cacheLoaded = true;
            } catch (SQLException e) {
                // 刷新失败不清缓存（沿用旧值），避免一次锁库把已读到的设置全丢了
                plugin.getLogger().warning("[辅助功能] 缓存刷新失败(沿用旧缓存): " + e.getMessage());
            }
        };
        if (sync) {
            task.run();
        } else {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, task);
        }
    }

    /** 老库行名迁移：把历史按原始大小写存储的行统一为 NFKC+小写，
     *  若两个大小写变体指向同一归一化名则合并（保留目标行，旧行差异列吸收后删除）。 */
    private void migrateRowNames(Statement st) {
        try {
            java.util.List<String> oldNames = new java.util.ArrayList<>();
            try (java.sql.ResultSet rs = st.executeQuery(
                    "SELECT player_name FROM assist_settings")) {
                while (rs.next()) oldNames.add(rs.getString(1));
            }
            int changed = 0;
            for (String old : oldNames) {
                String norm = normName(old);
                if (old.equals(norm)) continue; // 已是归一化形式
                boolean targetExists;
                try (java.sql.PreparedStatement chk = conn.prepareStatement(
                        "SELECT 1 FROM assist_settings WHERE player_name=?")) {
                    chk.setString(1, norm);
                    targetExists = chk.executeQuery().next();
                } catch (SQLException e) { continue; }
                if (!targetExists) {
                    // 无冲突：直接改名
                    st.executeUpdate("UPDATE assist_settings SET player_name='"
                            + norm.replace("'", "''") + "' WHERE player_name='"
                            + old.replace("'", "''") + "'");
                    changed++;
                    plugin.getLogger().info("[辅助功能] 行名迁移: '" + old + "' → '" + norm + "'");
                } else {
                    // 冲突：合并（旧行各列值若为目标行默认值，保持目标值；否则覆盖目标行）
                    try (java.sql.PreparedStatement getRow = conn.prepareStatement(
                            "SELECT * FROM assist_settings WHERE player_name=?")) {
                        getRow.setString(1, old);
                        try (java.sql.ResultSet r = getRow.executeQuery()) {
                            if (r.next()) {
                                java.sql.ResultSetMetaData md = r.getMetaData();
                                int n = md.getColumnCount();
                                for (int i = 1; i <= n; i++) {
                                    String colName = md.getColumnLabel(i).toLowerCase(java.util.Locale.ROOT);
                                    if (colName.equals("player_name")) continue;
                                    String def = defaultColValue(colName);
                                    Object valObj = r.getObject(i);
                                    String val = valObj == null ? null : valObj.toString();
                                    if (val == null || val.equals(def)) continue; // 与默认相同，不覆盖
                                    st.executeUpdate("UPDATE assist_settings SET " + colName
                                            + "='" + val.replace("'", "''") + "' WHERE player_name='"
                                            + norm.replace("'", "''") + "'");
                                }
                            }
                        }
                    }
                    st.executeUpdate("DELETE FROM assist_settings WHERE player_name='"
                            + old.replace("'", "''") + "'");
                    changed++;
                    plugin.getLogger().info("[辅助功能] 行名迁移(合并): '" + old + "' → '" + norm
                            + "'，已合并差异列并删除旧行");
                }
            }
            if (changed > 0) plugin.getLogger().info("[辅助功能] 行名迁移完成: 共处理 " + changed + " 行");
        } catch (SQLException e) {
            plugin.getLogger().warning("[辅助功能] 行名迁移失败: " + e.getMessage());
        }
    }

    /** 列默认值（与建表/补列定义保持一致） */
    private static String defaultColValue(String col) {
        return switch (col) {
            case "weapon_mode" -> "sword";
            case "player_name" -> "";
            default -> "1";
        };
    }

    /** 老库补列：用 PRAGMA table_info 读已有列名，缺列才 ALTER，缺哪补哪并打日志。 */
    private void ensureColumns(Statement st) throws SQLException {
        // 期望列 → 定义
        String[][] expected = {
            {"potion_renew", "INTEGER NOT NULL DEFAULT 1"},
            {"auto_pick_place", "INTEGER NOT NULL DEFAULT 1"},
            {"auto_correct_orient", "INTEGER NOT NULL DEFAULT 1"},
            {"auto_restock", "INTEGER NOT NULL DEFAULT 1"},
            {"auto_plant", "INTEGER NOT NULL DEFAULT 1"},
            {"auto_harvest", "INTEGER NOT NULL DEFAULT 1"},
            {"auto_weapon", "INTEGER NOT NULL DEFAULT 1"},
            {"weapon_mode", "TEXT NOT NULL DEFAULT 'sword'"},
        };
        // 读现有列名
        java.util.Set<String> have = new java.util.HashSet<>();
        try (ResultSet rs = st.executeQuery("PRAGMA table_info(assist_settings)")) {
            while (rs.next()) have.add(rs.getString("name"));
        }
        for (String[] col : expected) {
            if (have.contains(col[0])) continue; // 已存在，跳过
            try {
                st.executeUpdate("ALTER TABLE assist_settings ADD COLUMN " + col[0] + " " + col[1]);
                have.add(col[0]);
                plugin.getLogger().info("[辅助功能] 老库补列成功: " + col[0]);
            } catch (SQLException e) {
                plugin.getLogger().warning("[辅助功能] 补列失败 " + col[0] + ": " + e.getMessage());
            }
        }
        // 老库补列后，已有行 weapon_mode 为 NULL（SQLite ALTER ADD 不填默认值）
        // 补一次：NULL → 'sword'；但 'off' 是玩家显式关闭，不动
        if (have.contains("weapon_mode")) {
            try {
                int n = st.executeUpdate(
                        "UPDATE assist_settings SET weapon_mode='sword' WHERE weapon_mode IS NULL");
                if (n > 0) plugin.getLogger().info("[辅助功能] 老库数据迁移: weapon_mode NULL→sword 更新了 " + n + " 行");
            } catch (SQLException e) {
                plugin.getLogger().warning("[辅助功能] 老库数据迁移失败: " + e.getMessage());
            }
        }
        // 最终确认
        plugin.getLogger().info("[辅助功能] assist_settings 现有列: " + have);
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

    /**
     * 玩家名归一化：NFKC + 纯小写（Locale.ROOT）。
     * 与 AreaProtection.normName 保持一致——本服离线模式，名字大小写不同视为同一人。
     * 所有 DB 读写必须走此函数，禁止直接用 p.getName() 精确匹配。
     */
    private static String normName(String s) {
        if (s == null || s.isEmpty()) return "";
        return java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC)
                .toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * 读玩家某开关列（0/1 → boolean）。
     * ★ 缓存优先：主线程热路径（startPotionScanner 每 0.5s）只读内存 map，绝不碰 SQLite。
     *   WAL 写锁等待 5000ms 不再拖死主线程。缓存未加载时同步加载一次（冷启动）。
     *   行不存在 → 默认 true（全开）。
     */
    private boolean getSetting(String playerName, String col) {
        String key = normName(playerName);
        if (!cacheLoaded && conn != null) {
            refreshSettingCache(true); // 冷启动同步加载一次
        }
        Map<String, String> row = settingCache.get(key);
        if (row == null) return true; // 无行 = 未设置 = 默认开
        String v = row.get(col);
        if (v == null) return true;   // 列缺失 = 默认开
        return !v.equals("0");
    }

    /** 诊断用：读某列原始 0/1 值（行/列不存在返回 "?"），用于定位"开关到底存成什么"。 */
    private String queryRawSetting(String playerName, String col) {
        String key = normName(playerName);
        if (!cacheLoaded && conn != null) refreshSettingCache(true);
        Map<String, String> row = settingCache.get(key);
        if (row == null) return "?";
        String v = row.get(col);
        return v == null ? "?" : v;
    }

    /** 老库补列（幂等） */
    private void addMissingColumn(String col) {
        if (conn == null) return;
        String def = switch (col) {
            case "auto_plant" -> "INTEGER NOT NULL DEFAULT 1";
            case "auto_weapon" -> "INTEGER NOT NULL DEFAULT 1";
            case "weapon_mode" -> "TEXT NOT NULL DEFAULT 'sword'";
            case "potion_renew" -> "INTEGER NOT NULL DEFAULT 1";
            case "auto_pick_place" -> "INTEGER NOT NULL DEFAULT 1";
            case "auto_correct_orient" -> "INTEGER NOT NULL DEFAULT 1";
            case "auto_restock" -> "INTEGER NOT NULL DEFAULT 1";
            default -> "INTEGER NOT NULL DEFAULT 1";
        };
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("ALTER TABLE assist_settings ADD COLUMN " + col + " " + def);
            plugin.getLogger().info("[辅助功能] 老库补列: " + col + " " + def);
        } catch (SQLException e) {
            plugin.getLogger().warning("[辅助功能] 老库补列失败 " + col + ": " + e.getMessage());
        }
    }

    private void setSetting(String playerName, String col, boolean v) {
        String key = normName(playerName);
        if (conn == null) return;
        // ★ UPSERT：只改目标列。原来的 INSERT OR REPLACE 会先删行再插入，
        //   未列出的列全部回落默认值(1) → 玩家每切一个开关，其它开关被静默重置，
        //   重启后看到的就是“开关回弹”。
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO assist_settings(player_name, " + col + ") VALUES(?, ?) "
                        + "ON CONFLICT(player_name) DO UPDATE SET " + col + "=excluded." + col)) {
            ps.setString(1, key);
            ps.setInt(2, v ? 1 : 0);
            ps.executeUpdate();
        } catch (SQLException e) {
            plugin.getLogger().warning("[辅助功能] 保存开关失败 " + key + "." + col
                    + ": " + e.getMessage());
            return;
        }
        // 写库成功后立即同步内存缓存（主线程读的是这份，不刷会读到旧值）
        // 行用 ConcurrentHashMap：写路径（本方法）与异步刷新线程（refreshSettingCache 原子替换）
        // 可能并发访问同一 Map 实例，必须线程安全。
        Map<String, String> row = settingCache.get(key);
        if (row == null) {
            row = new ConcurrentHashMap<>();
            settingCache.put(key, row);
        }
        row.put(col, v ? "1" : "0");
        cacheLoaded = true;
    }

    /** 读取武器偏好模式：sword / axe / off。行不存在或值为空时默认 sword（开启）。缓存优先。 */
    private String getWeaponMode(String playerName) {
        String key = normName(playerName);
        if (!cacheLoaded && conn != null) refreshSettingCache(true);
        Map<String, String> row = settingCache.get(key);
        if (row == null) return "sword"; // 无行 = 未设置 = 默认
        String m = row.get("weapon_mode");
        // 显式写了 "off" 才返回 off；null/空 = 未设置 = 默认 sword
        return (m != null && !m.isBlank()) ? m : "sword";
    }

    /** 保存武器偏好模式 */
    private void setWeaponMode(String playerName, String mode) {
        String key = normName(playerName);
        if (conn == null) return;
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO assist_settings(player_name, weapon_mode) VALUES(?, ?) "
                        + "ON CONFLICT(player_name) DO UPDATE SET weapon_mode=excluded.weapon_mode")) {
            ps.setString(1, key);
            ps.setString(2, mode);
            ps.executeUpdate();
        } catch (SQLException e) {
            if (e.getMessage() != null && e.getMessage().contains("no such column")) {
                addMissingColumn("weapon_mode");
                try (PreparedStatement ps2 = conn.prepareStatement(
                        "INSERT INTO assist_settings(player_name, weapon_mode) VALUES(?, ?) "
                                + "ON CONFLICT(player_name) DO UPDATE SET weapon_mode=excluded.weapon_mode")) {
                    ps2.setString(1, key);
                    ps2.setString(2, mode);
                    ps2.executeUpdate();
                } catch (SQLException ignored) {}
            } else {
                plugin.getLogger().warning("[辅助功能] 保存武器偏好失败 " + key
                        + ": " + e.getMessage());
                return;
            }
        }
        // 写库成功后立即同步内存缓存（ConcurrentHashMap 行，与异步刷新线程并发安全）
        Map<String, String> row = settingCache.get(key);
        if (row == null) {
            row = new ConcurrentHashMap<>();
            settingCache.put(key, row);
        }
        row.put("weapon_mode", mode);
        cacheLoaded = true;
    }

    // ================= 全局配置（配置文件.md 前提开关） =================
    private long cfgMtime = -1;
    /** 周期 reloadGlobal 的节流窗口（15s）：把每 2s 一次的磁盘 I/O 降为 15s 一次，避免主线程卡顿 */
    private long lastReloadTs;
    private long lastReloadCfgMtime = -1;

    /** 周期调用（1s 轮询）：15s 节流窗口，窗口内用缓存值零磁盘 I/O。 */
    public void reloadGlobal() {
        reloadGlobal(false);
    }

    /**
     * force=true：立即走磁盘（GUI 开关/toggle/工具耐久等用户触发的即时刷新）。
     * force=false：周期 1s 轮询路径——15s 内且 mtime 未变直接复用缓存，零磁盘 I/O，
     *   避免每 2s 都 File.exists+mkdirs 把生产慢盘的主线程拖死。
     */
    public void reloadGlobal(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastReloadTs < 15_000L && lastReloadCfgMtime >= 0) {
            return; // 15s 节流窗口内：复用缓存（窗口内改配置文件最坏 15s 后生效，可接受）
        }
        lastReloadTs = now;
        // 热重载：文件 mtime 变化才重读
        try {
            File f = new File(dbDir(), "配置文件.md");
            if (!f.exists()) {
                try { plugin.saveResource("辅助功能/配置文件.md", true); } catch (Exception ignored) {}
            }
            if (!f.exists()) return;
            long mt = f.lastModified();
            if (mt == cfgMtime) { lastReloadCfgMtime = cfgMtime; return; }
            cfgMtime = mt;
            lastReloadCfgMtime = mt;
            globalElytra = false;
            globalTool = false;
            globalPotion = false;
            globalAutoPickPlace = false;
            globalAutoRestock = false;
            globalAutoPlant = false;
            globalAutoHarvest = false;
            globalAutoWeapon = false;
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
            String ap2 = kv.get("自动种植");
            globalAutoPlant = ap2 != null && (ap2.equals("是") || ap2.equals("开") || ap2.equals("true") || ap2.equals("1"));
            String ah = kv.get("自动收获");
            globalAutoHarvest = ah != null && (ah.equals("是") || ah.equals("开") || ah.equals("true") || ah.equals("1"));
            String aw = kv.get("自适应武器");
            globalAutoWeapon = aw != null && (aw.equals("是") || aw.equals("开") || aw.equals("true") || aw.equals("1"));
            // ★ 进阶配置 json 块（药水续费按效果类型授权）
            parsePotionAdvanced(md);
        } catch (Exception e) {
            plugin.getLogger().warning("[辅助功能] 配置文件读取失败: " + e.getMessage());
        }
    }

    /**
     * 解析进阶配置 json 块：药水续费的「模式」。
     * 正面/中性/负面 3 选 1 + 自定义覆盖；缺省或解析失败 = 只续正面效果。
     */
    private void parsePotionAdvanced(String md) {
        boolean pos = true, neu = false, neg = false;
        Map<String, Boolean> custom = new java.util.LinkedHashMap<>();
        int i = md.indexOf("```json");
        int j = i < 0 ? -1 : md.indexOf("```", i + 7);
        if (j > i) {
            String json = md.substring(i + 7, j).trim();
            try {
                com.google.gson.JsonObject root =
                        com.google.gson.JsonParser.parseString(json).getAsJsonObject();
                com.google.gson.JsonObject mode = root;
                if (root.has("模式") && root.get("模式").isJsonObject()) {
                    mode = root.getAsJsonObject("模式");
                }
                pos = jsonBool(mode, "正面自动续费", pos);
                neu = jsonBool(mode, "中性自动续费", neu);
                neg = jsonBool(mode, "负面自动续费", neg);
                if (mode.has("自定义") && mode.get("自定义").isJsonObject()) {
                    for (Map.Entry<String, com.google.gson.JsonElement> en
                            : mode.getAsJsonObject("自定义").entrySet()) {
                        if (en.getKey().equals("说明")) continue;
                        Boolean b = jsonBoolOrNull(en.getValue());
                        if (b != null) custom.put(en.getKey(), b);
                    }
                }
            } catch (Exception ex) {
                plugin.getLogger().warning("[辅助功能] 进阶配置解析失败，按默认（只续正面效果）: " + ex.getMessage());
            }
        }
        potionRenewPositive = pos;
        potionRenewNeutral = neu;
        potionRenewNegative = neg;
        potionRenewCustom = custom;
    }

    private static boolean jsonBool(com.google.gson.JsonObject obj, String key, boolean def) {
        if (obj == null || !obj.has(key)) return def;
        Boolean b = jsonBoolOrNull(obj.get(key));
        return b == null ? def : b;
    }

    /** true/false、"true"/"false"、1/0、是/否、开/关 都认；其它返回 null */
    private static Boolean jsonBoolOrNull(com.google.gson.JsonElement el) {
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) return null;
        com.google.gson.JsonPrimitive p = el.getAsJsonPrimitive();
        if (p.isBoolean()) return p.getAsBoolean();
        if (p.isNumber()) return p.getAsInt() != 0;
        String s = p.getAsString().trim();
        if (s.equalsIgnoreCase("true") || s.equals("1") || s.equals("是") || s.equals("开")) return true;
        if (s.equalsIgnoreCase("false") || s.equals("0") || s.equals("否") || s.equals("关")) return false;
        return null;
    }

    /** 药水效果中文名（原版 zh_cn 译名；未收录的回退英文名） */
    private static final Map<String, String> POTION_CN = Map.ofEntries(
            Map.entry("speed", "迅捷"), Map.entry("slowness", "缓慢"),
            Map.entry("haste", "急迫"), Map.entry("mining_fatigue", "挖掘疲劳"),
            Map.entry("strength", "力量"), Map.entry("instant_health", "瞬间治疗"),
            Map.entry("instant_damage", "瞬间伤害"), Map.entry("jump_boost", "跳跃提升"),
            Map.entry("nausea", "反胃"), Map.entry("regeneration", "生命恢复"),
            Map.entry("resistance", "抗性提升"), Map.entry("fire_resistance", "防火"),
            Map.entry("water_breathing", "水下呼吸"), Map.entry("invisibility", "隐身"),
            Map.entry("blindness", "失明"), Map.entry("night_vision", "夜视"),
            Map.entry("hunger", "饥饿"), Map.entry("weakness", "虚弱"),
            Map.entry("poison", "中毒"), Map.entry("wither", "凋零"),
            Map.entry("health_boost", "生命提升"), Map.entry("absorption", "伤害吸收"),
            Map.entry("saturation", "饱和"), Map.entry("glowing", "发光"),
            Map.entry("levitation", "飘浮"), Map.entry("luck", "幸运"),
            Map.entry("unluck", "霉运"), Map.entry("slow_falling", "缓慢下落"),
            Map.entry("conduit_power", "潮涌能量"), Map.entry("dolphins_grace", "海豚的恩惠"),
            Map.entry("bad_omen", "不祥之兆"), Map.entry("hero_of_the_village", "村庄英雄"),
            Map.entry("darkness", "黑暗"), Map.entry("trial_omen", "试炼之兆"),
            Map.entry("raid_omen", "袭击之兆"), Map.entry("wind_charged", "风爆"),
            Map.entry("weaving", "编织"), Map.entry("oozing", "渗浆"),
            Map.entry("infested", "寄生"), Map.entry("breath_of_the_nautilus", "鹦鹉螺之息"),
            Map.entry("density", "密度"), Map.entry("breach", "破甲"));

    private static String potionCn(org.bukkit.potion.PotionEffectType t) {
        if (t == null) return "未知";
        String cn = POTION_CN.get(t.getKey().getKey());
        return cn != null ? cn : t.getName();
    }

    /**
     * 这个效果类型是否被授权续费：
     * 正面/中性/负面 按分类取开关（3 选 1），自定义里命中名字的优先。
     * ★ 自定义键支持等级后缀：如 "中毒2" 只匹配中毒 II，不带数字则匹配该药水所有等级。
     */
    private boolean renewAllowed(org.bukkit.potion.PotionEffectType type, int amplifier) {
        if (type == null) return false;
        int level = amplifier + 1; // amplifier 0 = I 级
        boolean base;
        switch (type.getCategory()) {
            case BENEFICIAL: base = potionRenewPositive; break;
            case HARMFUL: base = potionRenewNegative; break;
            default: base = potionRenewNeutral; break;
        }
        Map<String, Boolean> custom = potionRenewCustom;
        if (custom.isEmpty()) return base;
        String cn = normPotionKey(potionCn(type));
        String id = normPotionKey(type.getKey().getKey());
        String en = normPotionKey(type.getName());
        Boolean allLevels = null; // 不带等级后缀的键：匹配所有等级
        for (Map.Entry<String, Boolean> en3 : custom.entrySet()) {
            String k = normPotionKey(en3.getKey());
            if (k.isEmpty()) continue;
            int cut = k.length();
            while (cut > 0 && Character.isDigit(k.charAt(cut - 1))) cut--;
            int wantLevel = 0;
            if (cut > 0 && cut < k.length()) {
                try {
                    wantLevel = Integer.parseInt(k.substring(cut));
                } catch (NumberFormatException ignored) {
                    wantLevel = 0;
                }
                k = k.substring(0, cut);
            }
            if (!(k.equals(cn) || k.equals(id) || k.equals(en))) continue;
            if (wantLevel == 0) allLevels = en3.getValue();
            else if (wantLevel == level) return en3.getValue(); // 指定等级优先
        }
        return allLevels != null ? allLevels : base;
    }

    /**
     * 进阶配置里是否至少有一类药水被授权：
     * 正面/中性/负面 任一开启，或自定义里有 true。全关 = 服务端禁用该功能。
     */
    private boolean potionRenewAnyEnabled() {
        if (potionRenewPositive || potionRenewNeutral || potionRenewNegative) return true;
        for (Boolean b : potionRenewCustom.values()) {
            if (b != null && b) return true;
        }
        return false;
    }

    private static String normPotionKey(String s) {
        if (s == null) return "";
        return s.trim().toLowerCase(java.util.Locale.ROOT)
                .replace("药水", "").replace("potion", "")
                .replace("_", "").replace("-", "").replace(" ", "");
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
        // ★ 武器槽位：左键=剑、右键=斧、中键=关闭
        if (raw == 27) {
            onWeaponGuiClick(p, raw, e.getClick());
            return;
        }
        for (ToggleDef t : TOGGLES) {
            if (t.slot() == raw) { toggle(p, t.col()); return; }
        }
    }

    private void toggle(Player p, String col) {
        reloadGlobal(true); // 开关切换即时刷新全局前提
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
            case "potion_renew": return globalPotion && potionRenewAnyEnabled();
            case "auto_correct_orient": return globalAutoCorrectOrient;
            case "auto_pick_place": return globalAutoPickPlace;
            case "auto_restock": return globalAutoRestock;
            case "auto_plant": return globalAutoPlant;
            case "auto_harvest": return globalAutoHarvest;
            case "auto_weapon": return globalAutoWeapon;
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
            case "auto_plant": return "自动种植";
            case "auto_harvest": return "自动收获";
            case "auto_weapon": return "自适应武器";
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
                    // ★ 保留真实等级（强效药水是 II）：旧代码写死 0，导致中毒 II 被提示成「等级1」，
                    //   续费时还会拿低等级药水去匹配高等级效果。
                    return new org.bukkit.potion.PotionEffect(t, eff.getDuration(), eff.getAmplifier());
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
        // ★ 瞬间效果（瞬间治疗/瞬间伤害）本身没有持续时间，永远不参与续费
        if (eff.getType().isInstant()) return;
        // ★ 基础开关 + 进阶配置里该效果类型（正面/中性/负面）的开关，两个都开才管理
        if (!renewAllowed(eff.getType(), eff.getAmplifier())) return;
        long addMs = eff.getDuration() * 50L; // tick→ms
        String name = p.getName();
        List<PotionRecord> list = activePotions.computeIfAbsent(name, k -> new ArrayList<>());
        for (PotionRecord r : list) {
            if (r.type == eff.getType()) {
                r.expireWallMs += addMs;
                r.totalDurationMs += addMs;
                if (eff.getAmplifier() > r.amplifier) r.amplifier = eff.getAmplifier();
                plugin.getLogger().info("[辅助功能] " + name + " 喝药加时: " + potionCn(eff.getType())
                        + " +" + (addMs / 1000) + "s amp=" + r.amplifier
                        + " totalDuration=" + (r.totalDurationMs / 1000) + "s");
                return;
            }
        }
        list.add(new PotionRecord(eff.getType(), eff.getAmplifier(),
                System.currentTimeMillis() + addMs, addMs));
        plugin.getLogger().info("[辅助功能] " + name + " 喝药记录: " + potionCn(eff.getType())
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
                        + potionCn(rec.type) + " amp=" + rec.amplifier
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
            // ★ 类型未授权（进阶配置里正面/中性/负面没开这一档）→ 不补 buff、不续费，到期自然清除
            if (!renewAllowed(rec.type, rec.amplifier)) continue;
            // 游戏内没了但墙钟未到 → 按实测 TPS 换算补 buff（一次补满墙钟剩余，实打实）
            // ★ 构造器顺序是 (type, duration, amplifier)——duration 在前！
            if (!p.hasPotionEffect(rec.type)) {
                long remainMs = rec.expireWallMs - now;
                long ticks = (long) (remainMs / 1000.0 * measuredTps);
                int dur = Math.max(20, (int) ticks);
                p.addPotionEffect(new org.bukkit.potion.PotionEffect(
                        rec.type, dur, rec.amplifier));
                boolean after = p.hasPotionEffect(rec.type);
                plugin.getLogger().info("[辅助功能] " + name + " 补buff: " + potionCn(rec.type)
                        + " amp=" + rec.amplifier + " 墙钟剩" + (remainMs / 1000) + "s → " + dur
                        + "tick(tps=" + (int) measuredTps + ") 补后复查=" + after);
            }
            if (!playerOn) continue;
            // ★ 续费阈值：剩余时间 ≤ 总时长的 20%（不固定 30s，短时长药水也能正确触发）
            if (rec.expireWallMs - now <= rec.totalDurationMs * 0.2) {
                // ★ 必须同款同等级：给中毒 II 续费不能扣一瓶中毒 I
                int slot = findShortestPotion(p.getInventory(), rec.type, rec.amplifier);
                if (slot < 0) continue; // 背包没有同款同等级 → 放手（到期自然消失）
                ItemStack potion = p.getInventory().getItem(slot);
                org.bukkit.potion.PotionEffect eff = readPotionEffect(potion);
                if (eff == null) continue;
                long durMs = eff.getDuration() * 50L; // 扣掉的药水是多久的 → 续费多久
                // ★ 先在游戏内真实剩余上叠加，再决定是否扣药水。
                //   旧实现直接 addPotionEffect（无 force）：当游戏内剩余不短于这瓶药时调用会
                //   静默失败 → 药水扣了、效果没延长（用户反馈的「虚无的扣费」）。
                org.bukkit.potion.PotionEffect cur = p.getPotionEffect(rec.type);
                if (cur != null && cur.getDuration() < 0) continue; // 无限时长效果不续费，避免被覆盖成有限时长
                int newAmp = Math.max(rec.amplifier, eff.getAmplifier());
                if (cur != null) newAmp = Math.max(newAmp, cur.getAmplifier()); // 不降级
                long renewTicks = (long) (durMs / 1000.0 * measuredTps); // 按实测 TPS 换算
                int baseTicks = (cur != null && cur.getAmplifier() >= newAmp) ? cur.getDuration() : 0;
                int finalTicks = baseTicks + Math.max(20, (int) renewTicks);
                p.addPotionEffect(new org.bukkit.potion.PotionEffect(
                        rec.type, finalTicks, newAmp), true);
                org.bukkit.potion.PotionEffect after = p.getPotionEffect(rec.type);
                if (after == null || after.getDuration() < baseTicks + 20) {
                    plugin.getLogger().warning("[辅助功能] " + name + " 续费未生效，不扣药水: "
                            + potionCn(rec.type) + " amp=" + newAmp);
                    continue;
                }
                Material mat = potion.getType();
                int amt = potion.getAmount();
                String slotsBefore = matchingPotionSlots(p.getInventory(), rec.type, rec.amplifier);
                if (amt <= 1) { p.getInventory().setItem(slot, null); }
                else { potion.setAmount(amt - 1); p.getInventory().setItem(slot, potion); }
                // ★ 诊断 + 兜底：槽位没清掉的话，同一瓶药下一轮会被再次续费（用户反馈的「虚空续费」）
                ItemStack left = p.getInventory().getItem(slot);
                boolean slotOk = (amt <= 1)
                        ? left == null
                        : (left != null && left.getType() == mat && left.getAmount() == amt - 1);
                plugin.getLogger().info("[辅助功能] " + name + " 续费来源: 槽" + slot + " " + mat + "x" + amt
                        + " (" + potionCn(eff.getType()) + " amp=" + eff.getAmplifier() + ")"
                        + " 扣前同款槽: " + slotsBefore
                        + " 扣后=" + (left == null ? "空" : left.getType() + "x" + left.getAmount()));
                if (!slotOk) {
                    plugin.getLogger().warning("[辅助功能] " + name + " 扣药后槽" + slot
                            + "内容异常，兜底清空，防止同一瓶被重复续费");
                    if (amt <= 1) p.getInventory().clear(slot);
                }
                rec.amplifier = newAmp;
                // ★ 墙钟对齐游戏内真实剩余（按实测 TPS 换算），避免墙钟先到期把还没用完的效果强行抹掉
                rec.expireWallMs = now + (long) (after.getDuration() / measuredTps * 1000);
                changed = true;
                // ★ 标题栏通知：扣除xx药水(等级)1瓶，续费xx秒，到期时间还剩xx秒
                long remainAfter = rec.expireWallMs - now;
                p.sendMessage("§a[辅助功能] §f扣除" + potionCn(eff.getType())
                        + "(等级" + (eff.getAmplifier() + 1) + ")1瓶，续费" + (durMs / 1000) + "秒，"
                        + "到期时间还剩" + (remainAfter / 1000) + "秒");
                plugin.getLogger().info("[辅助功能] " + name + " 药水续费: " + potionCn(rec.type)
                        + " 扣" + (durMs / 1000) + "s药水(剩" + (amt - 1) + "瓶) 续费" + (durMs / 1000) + "s"
                        + " amp=" + newAmp + " 到期剩" + (remainAfter / 1000) + "s");
            }
        }
        if (changed && list.isEmpty()) activePotions.remove(name);
    }

    /**
     * 背包里所有「同款同等级」药水的槽位快照（诊断用）：
     * 续费时打印一次，可区分「玩家确实还有多瓶」与「同一瓶没被扣掉」。
     */
    private static String matchingPotionSlots(Inventory inv, org.bukkit.potion.PotionEffectType type, int amplifier) {
        StringBuilder sb = new StringBuilder();
        for (int s = 0; s < inv.getSize(); s++) {
            org.bukkit.potion.PotionEffect e2 = readPotionEffect(inv.getItem(s));
            if (e2 == null || !e2.getType().getKey().equals(type.getKey())
                    || e2.getAmplifier() != amplifier) continue;
            sb.append(s).append('(').append(e2.getDuration()).append("t) ");
        }
        return sb.length() == 0 ? "无" : sb.toString().trim();
    }

    /**
     * 背包找「与当前续费效果同款、同等级、时长最短」的药水（喷溅/普通/滞留均可）。
     * ★ 必须同款同等级：原来只按类型匹配，会给中毒 II 续费却扣掉一瓶中毒 I，
     *   既浪费药水又误导提示（提示里显示的是被扣的那瓶）。
     */
    private static int findShortestPotion(Inventory inv, org.bukkit.potion.PotionEffectType type, int amplifier) {
        if (type == null) return -1;
        int bestSlot = -1;
        int bestDur = Integer.MAX_VALUE;
        for (int s = 0; s < inv.getSize(); s++) {
            org.bukkit.potion.PotionEffect eff = readPotionEffect(inv.getItem(s));
            if (eff == null || !eff.getType().getKey().equals(type.getKey())) continue;
            if (eff.getAmplifier() != amplifier) continue; // 等级不同不匹配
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
            reloadGlobal(true); // 工具耐久用户操作：即时走磁盘刷新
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

        // ★ 不取消原版放置，也不再手动扣物品。
        //   取消会让客户端对自己那次放置的预测一直不落地：客户端继续显示默认朝向，
        //   直到玩家再动一次那个位置才对齐（和「拆掉又回填」是同一类问题）。
        //   原版已经把这个方块放好、扣好物品了，这里直接把朝向改成修正值即可。
        placed.setBlockData(corrected, false);
        plugin.getLogger().info("[辅助功能] " + p.getName() + " 角度矫正: "
                + placedData.getMaterial().name() + " 朝向已按相邻方块修正");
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
        // ★ 不再取消原版放置。
        //   取消会让客户端对自己那次放置的预测一直不落地：客户端继续显示原物品的方块，
        //   直到玩家再动一次那个位置才对齐 → 看起来像「拆掉以后又回填了一个方块」（时序反了）。
        //   放行原版：正常扣 1 个手持物品、正常下发方块；下一 tick 再把方块换成相邻材质，
        //   并把多扣的 1 个手持物品退回、从背包扣 1 个目标材质（净效果与对调等价）。
        final Material targetMat = adjMat;
        final int slot = bestSlot;
        final int handAmt = hand.getAmount();
        final ItemStack handSnapshot = hand.clone();
        final Block target = placed;
        final EquipmentSlot handSlot = e.getHand();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!p.isOnline()) return;
            // 原版放下的必须还是手持物品，且方块还在原位（没被拆掉/替换）
            if (target.getType() != handMat) return;
            PlayerInventory pi = p.getInventory();
            ItemStack now = handSlot == EquipmentSlot.OFF_HAND
                    ? pi.getItemInOffHand() : pi.getItemInMainHand();
            if (now != null && now.getType() != handMat) return; // 手持已经变了 → 放弃，避免扣错组
            int nowAmt = now == null ? 0 : now.getAmount();
            // 正常是 handAmt-1（原版扣了 1 个）；创造模式不扣，仍是 handAmt
            boolean consumed = nowAmt == handAmt - 1;
            if (!consumed && nowAmt != handAmt) return;
            if (now == null && handAmt != 1) return;
            ItemStack fromBag = pi.getItem(slot);
            if (fromBag == null || fromBag.getType() != targetMat) return;
            int fromAmt = fromBag.getAmount();
            target.setType(targetMat, false);
            if (target.getType() != targetMat) return; // 没换成功就不退不扣
            // ★ 对调（保持原有手感）：手持换成刚放下去的材质（-1），背包收回原来那组
            //   （原版已扣的 1 个在这里退回，净效果=0 个手持材质、-1 个目标材质）。
            int left = fromAmt - 1;
            ItemStack handAfter = fromBag.clone();
            handAfter.setAmount(left);
            ItemStack bagAfter = now == null ? handSnapshot.clone() : now.clone();
            bagAfter.setAmount((now == null ? 0 : nowAmt) + (consumed ? 1 : 0));
            pi.setItem(slot, bagAfter);
            pi.setItem(handSlot, left > 0 ? handAfter : null);
            plugin.getLogger().info("[辅助功能] " + p.getName() + " 放置选材: 手持" + handMat.name()
                    + "(" + handAmt + ") ↔ 背包" + targetMat.name() + " 槽" + slot
                    + "(" + fromAmt + ") → 放置1个，手持" + targetMat.name() + "(" + left + ")"
                    + "，槽内" + handMat.name() + "(" + bagAfter.getAmount() + ")");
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
            reloadGlobal(); // 周期轮询路径：15s 节流窗口，窗口内零磁盘 I/O，避免主线程卡顿
            // 30s 一次异步全量刷新设置缓存（防外部改库失步，异步不卡主线程）
            if (System.currentTimeMillis() - lastCacheRefreshTs >= 30_000L) {
                refreshSettingCache(false);
            }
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

    // ================= 自动种植（纯事件驱动：放置方块时触发 3×3 补种，无轮询） =================
    /** 可种植的作物方块集合（放在耕地/沙地上面的方块） */
    private static final java.util.Set<Material> CROP_BLOCKS = java.util.Set.of(
            Material.WHEAT, Material.BEETROOTS, Material.POTATOES, Material.CARROTS,
            Material.NETHER_WART, Material.COCOA, Material.MELON_STEM, Material.PUMPKIN_STEM,
            Material.BAMBOO, Material.SUGAR_CANE);

    /** 可作为种植底面的方块（作物种在这些方块上面） */
    private static final java.util.Set<Material> TILLABLE_GROUND = java.util.Set.of(
            Material.FARMLAND, Material.SOUL_SAND, Material.SAND);

    /** 果实方块（成熟作物藤蔓旁长出的果实，需收获但不种） */
    private static final java.util.Set<Material> FRUIT_BLOCKS = java.util.Set.of(
            Material.MELON, Material.PUMPKIN);

    /** 手持「作物物品」→ 该种下的「作物方块」映射（物品不能 setType 成地块，必须翻译） */
    private static final java.util.Map<Material, Material> CROP_ITEM_TO_BLOCK = java.util.Map.of(
            Material.POTATO, Material.POTATOES,
            Material.CARROT, Material.CARROTS,
            Material.WHEAT, Material.WHEAT,
            Material.BEETROOT, Material.BEETROOTS,
            Material.COCOA_BEANS, Material.COCOA,
            Material.NETHER_WART, Material.NETHER_WART,
            Material.WHEAT_SEEDS, Material.WHEAT);

    /** 成熟「作物方块」→ 该收获的「物品」映射（收成熟作物/果实时给玩家的掉落物，=原版收成口径） */
    private static final java.util.Map<Material, Material> CROP_BLOCK_TO_ITEM;
    static {
        java.util.HashMap<Material, Material> m = new java.util.HashMap<>();
        m.put(Material.WHEAT, Material.WHEAT);
        m.put(Material.BEETROOTS, Material.BEETROOT);
        m.put(Material.POTATOES, Material.POTATO);
        // ★ 收成口径=原版：CARROTS 方块收成熟后掉 CARROT 胡萝卜物品（CARROTS 是方块不是物品，不能 new ItemStack）
        m.put(Material.CARROTS, Material.CARROT);
        m.put(Material.NETHER_WART, Material.NETHER_WART);
        m.put(Material.COCOA, Material.COCOA_BEANS);
        m.put(Material.MELON_STEM, Material.MELON_SLICE);
        m.put(Material.PUMPKIN_STEM, Material.PUMPKIN);
        m.put(Material.BAMBOO, Material.BAMBOO);
        m.put(Material.SUGAR_CANE, Material.SUGAR_CANE);
        // 果实方块（无 Ageable，doHarvest 里直接收）
        m.put(Material.MELON, Material.MELON_SLICE);
        m.put(Material.PUMPKIN, Material.PUMPKIN);
        CROP_BLOCK_TO_ITEM = java.util.Collections.unmodifiableMap(m);
    }

    /** 每格种植成功后立即扣 1 个对应作物（手持优先，不够扫背包） */
    /**
     * 扣 1 个对应作物：扫全背包 0-35（含热键栏）→ 副手 40。扣不到返回 false。
     * ★ 通配匹配：按材质名（如 CARROT / WHEAT_SEEDS），原版和带自定义组件的都不管，只要名字对就扣。
     */
    private boolean deductOneSeed(Player p, Material mat) {
        String matName = mat.name();
        PlayerInventory inv = p.getInventory();
        for (int s = 0; s < 36; s++) {
            ItemStack it = inv.getItem(s);
            if (it == null || !it.getType().name().equals(matName)) continue;
            it.setAmount(it.getAmount() - 1);
            if (it.getAmount() <= 0) inv.setItem(s, null);
            else inv.setItem(s, it);
            return true;
        }
        // 副手
        ItemStack off = inv.getItem(40);
        if (off != null && off.getType().name().equals(matName) && off.getAmount() >= 1) {
            off.setAmount(off.getAmount() - 1);
            if (off.getAmount() <= 0) inv.setItem(40, null);
            else inv.setItem(40, off);
            return true;
        }
        return false;
    }

    /**
     * 一次扣 N 个对应作物：「只扣最少的那一格」——
     * 先扣背包里数量最少的那格（扣到 0 为止），不够再续下一格（仍按数量少→多）。
     * 其它格子（数量多的）绝不动。例：3 格 64 + 1 格 10，扣 5 → 只扣 10 那格（10→5），不碰 64。
     * 扣不到 N 个返回实际扣到的数量（可能 < N，甚至 0）。
     */
    private int deductNSeeds(Player p, Material mat, int n) {
        if (n <= 0) return 0;
        String matName = mat.name();
        PlayerInventory inv = p.getInventory();

        // 第一遍：收集所有匹配槽位的数量，按数量少→多排序（同数量按槽位号小→大）
        java.util.List<int[]> slots = new java.util.ArrayList<>(); // [slot, amount]
        for (int s = 0; s <= 40; s++) {
            ItemStack it = inv.getItem(s);
            if (it != null && it.getType().name().equals(matName)) {
                slots.add(new int[]{s, it.getAmount()});
            }
        }
        slots.sort((a, b) -> a[1] != b[1] ? Integer.compare(a[1], b[1]) : Integer.compare(a[0], b[0]));

        // 第二遍：从最少的格开始扣，扣完才续下一格
        int remaining = n;
        int deducted = 0;
        for (int[] slot : slots) {
            if (remaining <= 0) break;
            int s = slot[0];
            ItemStack it = inv.getItem(s);
            if (it == null || !it.getType().name().equals(matName)) continue;
            int take = Math.min(it.getAmount(), remaining);
            it.setAmount(it.getAmount() - take);
            if (it.getAmount() <= 0) inv.setItem(s, null);
            else inv.setItem(s, it);
            remaining -= take;
            deducted += take;
        }
        return deducted;
    }

    /**
     * ★ 事件驱动 + 5tick 延时：玩家种下作物（放置方块）时，以种子种下的位置（placed）为中心 3×3。
     * 流程：
     *   1. 原版放方块 → 扣 1 个种子（BlockPlaceEvent 同步触发）
     *   2. 5 tick 后插件执行：先收获（3×3 成熟作物/果实 → 收成物品给玩家）→ 再补种（3×3 空耕地格 → 种 1 扣 1）
     *   3. 无成熟作物则跳过收获；无库存或无空耕地则刹车补种
     * 延时 5 tick 让原版走完结算流程，插件不会多扣。
     * 收获和种植共用 auto_plant 开关。收获只收成熟的，种子不收。
     * ★ 中心点=种子实际种下的位置（placed），不依赖玩家脚部坐标（站在耕地外也能扫到周边耕地）。
     */
    /**
     * ★ 收获路径触发器：玩家左键点击作物/果实方块时，以点击格为中心 3×3 纯收获（不播种）。
     * 与播种路径（BlockPlaceEvent 右键）完全分家——左键只管收获，右键只管播种，互不干扰。
     * 5 tick 延时让原版先处理完左键交互。
     * 开关：总开关 auto_harvest（配置文件"自动收获"）+ 个人 auto_plant（与播种共用1个个人开关）。
     */
    @EventHandler
    public void onAutoHarvest(PlayerInteractEvent e) {
        if (!(e.getPlayer() instanceof Player p)) return;
        if (e.getHand() != EquipmentSlot.HAND) return; // 只看主手
        if (e.getAction() != org.bukkit.event.block.Action.LEFT_CLICK_BLOCK) return; // 只处理左键点击方块
        if (!globalAutoHarvest || !getSetting(p.getName(), "auto_plant")) {
            plugin.getLogger().info("[辅助功能] " + p.getName() + " 收获路径刹车: 总开关=" + globalAutoHarvest
                    + " / 个人auto_plant=" + getSetting(p.getName(), "auto_plant"));
            return;
        }
        Block clicked = e.getClickedBlock();
        if (clicked == null) return;
        Material clickedMat = clicked.getType();
        // 只处理作物方块和果实方块（不处理其它方块）
        if (!CROP_BLOCKS.contains(clickedMat) && !FRUIT_BLOCKS.contains(clickedMat)) {
            plugin.getLogger().info("[辅助功能] " + p.getName() + " 收获路径刹车: 点击方块="
                    + clickedMat.name() + " 不在CROP_BLOCKS/FRUIT_BLOCKS，不触发收获");
            return;
        }

        final org.bukkit.World w = clicked.getWorld();
        final String playerName = p.getName();
        final int cx = clicked.getX(), cy = clicked.getY(), cz = clicked.getZ();

        // ===== 5 tick 后执行（让原版先处理完左键交互）=====
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player onlineP = Bukkit.getPlayerExact(playerName);
            if (onlineP == null || !onlineP.isOnline()) {
                plugin.getLogger().info("[辅助功能] " + playerName + " 收获路径刹车: 5tick后玩家已离线");
                return;
            }
            // ===== 纯收获：以点击格为中心 3×3，只收成熟的，不播种 =====
            java.util.Set<String> harvested = doHarvest(onlineP, w, cx, cz, cy);
            plugin.getLogger().info("[辅助功能] " + playerName + " 收获路径完成(左键): 收走 "
                    + harvested.size() + " 格成熟作物 @(" + cx + "," + cy + "," + cz + ")");
        });
    }

    @EventHandler
    public void onAutoPlant(BlockPlaceEvent e) {
        if (!(e.getPlayer() instanceof Player p)) {
            plugin.getLogger().info("[辅助功能] 自动种植刹车: 事件源不是玩家 (type=" + e.getPlayer().getClass().getSimpleName() + ")");
            return;
        }
        if (!globalAutoPlant || !getSetting(p.getName(), "auto_plant")) {
            plugin.getLogger().info("[辅助功能] " + p.getName() + " 自动种植刹车: 总开关=" + globalAutoPlant
                    + " / 个人auto_plant=" + getSetting(p.getName(), "auto_plant"));
            return;
        }
        Block placed = e.getBlockPlaced();
        Material placedMat = placed.getType();
        // 诊断：玩家实际手持材质（可能 ≠ 种下的方块材质，自定义材质场景）
        Material handMat = p.getInventory().getItemInMainHand().getType();
        if (!CROP_BLOCKS.contains(placedMat)) {
            // 种下的不是作物方块，但若手持是可种植作物（自定义材质），仍允许触发
            if (!CROP_BLOCKS.contains(handMat)) {
                plugin.getLogger().info("[辅助功能] " + p.getName() + " 自动种植刹车: 种下方块="
                        + placedMat.name() + " 手持=" + handMat.name() + " 均不在CROP_BLOCKS");
                return;
            }
        }

        final org.bukkit.World w = placed.getWorld();
        final String playerName = p.getName();
        // ★ 中心点=种子实际种下的位置（placed），不依赖玩家脚部坐标
        final int cx = placed.getX(), cy = placed.getY(), cz = placed.getZ();

        // ===== 5 tick 后执行（让原版扣款完成）=====
        Bukkit.getScheduler().runTask(plugin, () -> {
            // 玩家可能已离线
            Player onlineP = Bukkit.getPlayerExact(playerName);
            if (onlineP == null || !onlineP.isOnline()) {
                plugin.getLogger().info("[辅助功能] " + playerName + " 自动种植刹车: 5tick后玩家已离线 (onlineP=" + onlineP + ")");
                return;
            }

            // ===== 纯播种路径（右键种地不触发收获，收获走左键 onAutoHarvest，两条路径完全分家）=====
            // ★ 只扫 cy（种子所在层）和 cy+1（种子上一层），不扫脚部层（避免偏层）
            // ★ 播种三关校验：目标格必须空白(AIR) + 下方必须是耕地 + 有库存，任一不满足跳过该格
            java.util.List<Block> validCells = new java.util.ArrayList<>();
            int totalScanned = 0, skippedNotAir = 0, skippedNoGround = 0;
            for (int y = cy; y <= cy + 1; y++) {
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        Block cell = w.getBlockAt(cx + dx, y, cz + dz);
                        totalScanned++;
                        // 第1关：目标格必须空白（无方块/无农作物），有则跳过
                        if (cell.getType() != Material.AIR) {
                            skippedNotAir++;
                            plugin.getLogger().info("[辅助功能] 播种跳过 @" + cell.getX() + "," + cell.getY() + "," + cell.getZ()
                                    + " 第1关: 该格=" + cell.getType().name() + " (有作物/方块，非空白)");
                            continue;
                        }
                        // 第2关：该格下方必须是耕地/沙地（TILLABLE_GROUND）
                        if (!TILLABLE_GROUND.contains(cell.getRelative(BlockFace.DOWN).getType())) {
                            skippedNoGround++;
                            plugin.getLogger().info("[辅助功能] 播种跳过 @" + cell.getX() + "," + cell.getY() + "," + cell.getZ()
                                    + " 第2关: 下方=" + cell.getRelative(BlockFace.DOWN).getType().name() + " (非耕地)");
                            continue;
                        }
                        validCells.add(cell);
                    }
                }
            }
            plugin.getLogger().info("[辅助功能] " + playerName + " 播种路径: 扫 " + totalScanned
                    + " 格，有效空地 " + validCells.size() + " 格"
                    + "，有作物跳过 " + skippedNotAir + " 格，无耕地跳过 " + skippedNoGround + " 格"
                    + "（中心 " + cx + "," + cy + "," + cz + "）");

            Material seedMat = onlineP.getInventory().getItemInMainHand().getType();
            // ★ 种下方块材质=手持物品映射（CARROT→CARROTS）；setType 用方块
            Material blockMat = CROP_ITEM_TO_BLOCK.getOrDefault(seedMat, seedMat);
            // ★ 库存判定/扣款材质=手持物品（seedMat，如 CARROT），和原版种地扣款口径一致。
            //   原版右键种 1 格扣 1 个手持物品；插件补种 N 格扣 N 个手持物品（原版那格不在补种范围内）。
            //   绝不扣方块（blockMat）——玩家背包堆的是种子物品，方块是种在场上不是背包。
            int stock = countSeedInInventory(onlineP, seedMat);
            int canPlant = Math.min(validCells.size(), stock);
            if (canPlant <= 0) {
                int offN = 0;
                ItemStack off = onlineP.getInventory().getItem(40);
                if (off != null && off.getType().name().equals(seedMat.name())) offN = off.getAmount();
                plugin.getLogger().info("[辅助功能] " + playerName + " 播种路径刹车: 手持物品 "
                        + seedMat.name() + "（种 " + blockMat.name() + "）有效空地 " + validCells.size()
                        + " 格"
                        + (stock <= 0 ? "，第3关: 库存不足(全背包查得 " + stock + " 个，副手 " + offN + ")" : "，无有效空地")
                        + "，本轮不播种");
                return;
            }

            // ===== 逐格执行：种 1 格成功 → 扣 1 个（种失败不扣）=====
            int placedCount = 0;
            int skipped = 0;
            for (int i = 0; i < canPlant; i++) {
                Block cell = validCells.get(i);
                // ★ 种植前再校验（防 5tick 内被其它逻辑占据）
                if (cell.getType() != Material.AIR) {
                    skipped++;
                    plugin.getLogger().info("[辅助功能] " + playerName + " 种植跳过 @("
                            + cell.getX() + "," + cell.getY() + "," + cell.getZ()
                            + ") 再校验: 该格=" + cell.getType().name() + " (已非空白)");
                    continue;
                }
                if (!TILLABLE_GROUND.contains(cell.getRelative(BlockFace.DOWN).getType())) {
                    skipped++;
                    plugin.getLogger().info("[辅助功能] " + playerName + " 种植跳过 @("
                            + cell.getX() + "," + cell.getY() + "," + cell.getZ()
                            + ") 再校验: 下方=" + cell.getRelative(BlockFace.DOWN).getType().name() + " (已非耕地)");
                    continue;
                }
                String result = tryPlantSeedDetail(cell, blockMat);
                if (result.equals("OK")) {
                    placedCount++;
                } else {
                    skipped++;
                    plugin.getLogger().info("[辅助功能] " + playerName + " 种植跳过 @("
                            + cell.getX() + "," + cell.getY() + "," + cell.getZ() + ") "
                            + blockMat.name() + ": " + result);
                }
            }
            // ===== 一次性全量扣款：材质=seedMat（手持物品，原版扣款口径），先扣最少格扣完才续下一格 =====
            int deducted = 0;
            if (placedCount > 0) {
                deducted = deductNSeeds(onlineP, seedMat, placedCount);
                if (deducted < placedCount) {
                    plugin.getLogger().warning("[辅助功能] " + playerName
                            + " 种植扣款不足: 种了 " + placedCount + " 格但只扣到 " + deducted
                            + " 个（差 " + (placedCount - deducted) + " 个），疑似 5tick 内库存被消耗");
                }
            }
            plugin.getLogger().info("[辅助功能] " + playerName + " 播种路径完成: "
                    + "手持 " + seedMat.name() + "（种 " + blockMat.name() + "）补种 " + placedCount
                    + " 格" + (skipped > 0 ? "，跳过 " + skipped + " 格" : "")
                    + "，已扣 " + deducted + " 个（全背包 " + seedMat.name() + " 库存 " + stock + "）");
        });
    }

    /**
     * 收获 3×3 范围内（以种子所在格为中心，扫 cy/cy+1/cy+2 三层）的成熟作物/果实方块。
     * 只收成熟的（Ageable.getAge() == getMaximumAge()），未成熟/种子不收。
     * 果实方块（MELON/PUMPKIN）无 Ageable，直接收。
     * 收成 CROP_BLOCK_TO_ITEM 映射的物品给玩家（扫背包，满则扔地上）。
     * 收完设 AIR + update(true) 物理传播。
     * @return 收获过的坐标集合（用于补种阶段排除，防止刚收的格立即被种回）
     */
    private java.util.Set<String> doHarvest(Player p, org.bukkit.World w, int cx, int cz, int cy) {
        java.util.Set<String> harvestedCells = new java.util.HashSet<>();
        for (int y = cy; y <= cy + 2; y++) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    Block cell = w.getBlockAt(cx + dx, y, cz + dz);
                    Material cellMat = cell.getType();

                    // 作物方块：需 Ageable 成熟判定
                    if (CROP_BLOCKS.contains(cellMat)) {
                        org.bukkit.block.data.BlockData bd = cell.getBlockData();
                        if (!(bd instanceof org.bukkit.block.data.Ageable ageable)) {
                            plugin.getLogger().info("[辅助功能] 收获跳过 @" + cell.getX() + "," + cell.getY() + "," + cell.getZ()
                                    + " " + cellMat.name() + " 不是Ageable (blockData=" + bd.getClass().getSimpleName() + ")");
                            continue;
                        }
                        if (ageable.getAge() < ageable.getMaximumAge()) {
                            plugin.getLogger().info("[辅助功能] 收获跳过 @" + cell.getX() + "," + cell.getY() + "," + cell.getZ()
                                    + " " + cellMat.name() + " 未成熟 (age=" + ageable.getAge() + "/" + ageable.getMaximumAge() + ")");
                            continue;
                        }
                    }
                    // 果实方块（MELON/PUMPKIN）：无 Ageable，直接收
                    else if (!FRUIT_BLOCKS.contains(cellMat)) {
                        plugin.getLogger().info("[辅助功能] 收获跳过 @" + cell.getX() + "," + cell.getY() + "," + cell.getZ()
                                + " " + cellMat.name() + " 既不在CROP_BLOCKS也不在FRUIT_BLOCKS，跳过");
                        continue;
                    }

                    // 收获物品映射（WHEAT→WHEAT, COCOA→COCOA_BEANS, MELON→MELON_SLICE, PUMPKIN→PUMPKIN 等）
                    Material dropMat = CROP_BLOCK_TO_ITEM.getOrDefault(cellMat, cellMat);

                    // ★ 收获路径刹车门第1关：背包没空间就停收（本轮剩余格不再收）
                    // 先试加 1 个，放不下 → 背包满 → 刹车本轮剩余收获
                    java.util.Map<Integer, org.bukkit.inventory.ItemStack> results =
                            p.getInventory().addItem(new org.bukkit.inventory.ItemStack(dropMat, 1));
                    if (!results.isEmpty()) {
                        // 背包满：把多出来的扔地上（保底不丢物品），但标记"背包没空间"
                        for (org.bukkit.inventory.ItemStack left : results.values()) {
                            w.dropItemNaturally(cell.getLocation(), left);
                        }
                        plugin.getLogger().info("[辅助功能] 收获刹车 @" + cell.getX() + "," + cell.getY() + "," + cell.getZ()
                                + " 背包没有空间了，第1关刹车，本轮剩余格不再收（多出的 " + dropMat.name() + " 扔地上）");
                        // 刹车：跳出收获循环，已收的保留
                        return harvestedCells;
                    }

                    // 收成后设 AIR（物理传播，确保方块消失）
                    org.bukkit.block.BlockState bs = cell.getState();
                    bs.setType(Material.AIR);
                    bs.update(true);
                    harvestedCells.add(cell.getX() + "," + cell.getY() + "," + cell.getZ());
                    plugin.getLogger().info("[辅助功能] 收获 @" + cell.getX() + "," + cell.getY() + "," + cell.getZ()
                            + " " + cellMat.name() + " → " + dropMat.name());
                }
            }
        }
        return harvestedCells;
    }

    /** 种 1 格：BlockState.setType + update(true)（物理传播），回读校验。 */
    private static String tryPlantSeedDetail(Block cell, Material blockMat) {
        org.bukkit.block.BlockState bs = cell.getState();
        try {
            bs.setType(blockMat);
            bs.update(true); // 开物理传播，确保作物方块生效
        } catch (Exception ex) {
            return "异常: " + ex.getClass().getSimpleName() + " " + ex.getMessage();
        }
        Material actual = cell.getType();
        if (actual == blockMat) return "OK";
        return "回读=" + actual.name() + "(期望 " + blockMat.name() + ")";
    }

    /**
     * 统计玩家「全背包 0-35 + 副手 40」中指定作物的总数量。
     * ★ 扫全背包（含热键 0-8）：种子类物品（如 WHEAT_SEEDS）常堆在热键栏，跳过热键会导致"全在热键"场景查得 0。
     *   原版放方块扣的是当前手持格（已扣 1 个），插件查全背包得到的是扣后余量，不算双算。
     * 通配匹配：按材质名（如 CARROT / WHEAT_SEEDS），原版和带自定义组件的都不管。
     */
    private static int countSeedInInventory(Player p, Material mat) {
        String matName = mat.name();
        PlayerInventory inv = p.getInventory();
        int count = 0;
        // 全背包 0-35（含热键栏，原版扣的是当前手持格，其他格不受影响）
        for (int s = 0; s < 36; s++) {
            ItemStack it = inv.getItem(s);
            if (it != null && it.getType().name().equals(matName)) count += it.getAmount();
        }
        // 副手
        ItemStack off = inv.getItem(40);
        if (off != null && off.getType().name().equals(matName)) count += off.getAmount();
        return count;
    }

    // ================= 自适应武器（纯事件驱动：攻击时触发，无轮询） =================
    /**
     * 武器偏好：GUI 左键→剑、右键→斧、中键→关闭。
     * 近战攻击时自动切换主手到偏好武器。
     */
    @EventHandler
    public void onEntityDamageByEntity(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player p)) return;
        if (e.getEntity() instanceof org.bukkit.entity.Projectile) return;
        // 只有攻击玩家或敌对生物才触发
        if (!(e.getEntity() instanceof org.bukkit.entity.Player)
                && !(e.getEntity() instanceof org.bukkit.entity.Monster)) {
            return;
        }
        if (!globalAutoWeapon) return; // 服务端总开关关（配置文件.md 前提），静默
        if (!getSetting(p.getName(), "auto_weapon")) {
            // 个人开关关：打一次诊断再跳过，避免“开关开着却不切换”的误判静默
            String onVal = queryRawSetting(p.getName(), "auto_weapon");
            plugin.getLogger().info("[辅助功能] " + p.getName()
                    + " 自适应武器: 个人开关=关 (DB auto_weapon=" + onVal + ")，跳过切换");
            return;
        }
        String mode = getWeaponMode(p.getName());
        if (!mode.equals("sword") && !mode.equals("axe")) {
            // 未知模式（历史残留 off 等）→ 打印一次诊断，避免静默
            plugin.getLogger().info("[辅助功能] " + p.getName()
                    + " 武器模式=" + mode + "（非 sword/axe），跳过切换");
            return;
        }
        Material want;
        if (mode.equals("sword")) {
            want = p.getInventory().getItemInMainHand().getType().name().endsWith("_SWORD")
                    ? p.getInventory().getItemInMainHand().getType() : findBestWeapon(p, true);
        } else { // axe
            want = p.getInventory().getItemInMainHand().getType().name().endsWith("_AXE")
                    ? p.getInventory().getItemInMainHand().getType() : findBestWeapon(p, false);
        }
        if (want == null) {
            plugin.getLogger().info("[辅助功能] " + p.getName()
                    + " 自适应武器: 背包无可用" + (mode.equals("sword") ? "剑" : "斧") + "，跳过切换");
            return;
        }
        PlayerInventory inv = p.getInventory();
        int slot = findWeaponSlot(inv, want, mode.equals("sword"));
        if (slot < 0) {
            plugin.getLogger().info("[辅助功能] " + p.getName()
                    + " 自适应武器: 未找到 " + want.name() + " 槽位，跳过切换");
            return;
        }
        // ★ 原子交换（swap）：主手 ↔ 背包格互换，保留全部 NBT/组件/附魔/外观。
        //   Bukkit 里主手 = 热键栏 heldSlot（0-8 共享物理槽位），不能直接 setItemInMainHand + setItem(slot,null)
        //   （主手和 slot 可能是同一物理格，会互相覆盖）。正确做法：交换 heldSlot 和 weaponSlot 两个独立槽位。
        //   服务端看到的是"物品在两个合法槽位间移动"，不触发新物品合法性校验 → 不消失（原版按数字键切换的行为）。
        int heldSlot = inv.getHeldItemSlot(); // 主手对应的热键格（0-8）
        if (heldSlot == slot) {
            // 武器已经在主手当前热键格，无需切换
            return;
        }
        // 交换两个槽位的物品（各自保留 NBT/组件/附魔/外观）
        ItemStack atHeld = inv.getItem(heldSlot);   // 原主手物品（可能是 AIR）
        ItemStack atWeapon = inv.getItem(slot);      // 背包格武器（含全部 NBT/组件）
        inv.setItem(slot, atHeld);                   // 背包格 ← 原主手
        inv.setItem(heldSlot, atWeapon);              // 主手热键格 ← 武器
        inv.setHeldItemSlot(heldSlot);                // 确保主手选中态不变（仍指向 heldSlot）
        plugin.getLogger().info("[辅助功能] " + p.getName() + " 自适应武器: 切换为 " + want.name()
                + "（槽位交换 heldSlot=" + heldSlot + " ↔ weaponSlot=" + slot + "，保留全部 NBT/组件）");
    }

    private static int findWeaponSlot(PlayerInventory inv, Material want, boolean sword) {
        // 按材质名通配匹配（原版/自定义组件都认），不依赖 enum 精确匹配
        String wantName = want.name();
        for (int s = 0; s < inv.getSize(); s++) {
            if (s >= 36 && s <= 43) continue;
            ItemStack it = inv.getItem(s);
            if (it == null || it.getAmount() != 1) continue;
            if (!it.getType().name().equals(wantName)) continue;
            return s;
        }
        return -1;
    }

    private Material findBestWeapon(Player p, boolean sword) {
        // 背包里找最好的同类武器（最高耐久优先）
        PlayerInventory inv = p.getInventory();
        Material best = null;
        float bestDur = -1f;
        for (int s = 0; s < inv.getSize(); s++) {
            if (s >= 36 && s <= 43) continue;
            ItemStack it = inv.getItem(s);
            if (it == null || it.getAmount() != 1) continue;
            Material m = it.getType();
            if (sword ? !m.name().endsWith("_SWORD") : !m.name().endsWith("_AXE")) continue;
            float dur = 1f - usedRatio(it);
            if (dur > bestDur) { bestDur = dur; best = m; }
        }
        return best;
    }

    /** GUI 交互：auto_weapon 槽位——左键循环 剑→斧→剑、右键切换开/关（不改偏好） */
    private void onWeaponGuiClick(Player p, int rawSlot, org.bukkit.event.inventory.ClickType click) {
        if (rawSlot != 27) return; // 27 = auto_weapon 槽位
        switch (click) {
            case LEFT:
                // 循环：sword→axe→sword→axe…（默认 sword）
                String cur = getWeaponMode(p.getName());
                String mode = cur.equals("sword") ? "axe" : "sword";
                setWeaponMode(p.getName(), mode);
                p.sendMessage("§a[辅助功能] 自适应武器偏好：§e" + (mode.equals("sword") ? "剑" : "斧"));
                openAssistGui(p);
                break;
            case RIGHT:
                // 右键切换 auto_weapon 个人开关（开/关），不动偏好
                boolean on = getSetting(p.getName(), "auto_weapon");
                setSetting(p.getName(), "auto_weapon", !on);
                p.sendMessage("§a[辅助功能] 自适应武器：" + (!on ? "§a已开启" : "§c已关闭"));
                openAssistGui(p);
                break;
        }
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
                    "手持物品≤5时扫背包\n找同物品更多数量对调", "auto_restock"),
            new ToggleDef(25, Material.WHEAT, "§a§l自动种植/收获",
                    "右键种地自动补种3×3空地，左键点击作物自动收获3×3成熟作物\n先扣最少那格集中扣", "auto_plant"),
            new ToggleDef(27, Material.IRON_AXE, "§a§l自适应武器",
                    "近战攻击时按偏好自动切换武器\n左键循环(剑/斧) / 右键开关", "auto_weapon"));

    public void openAssistGui(Player p) {
        reloadGlobal(true); // GUI 打开：即时走磁盘反映最新总开关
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
        if (t.col().equals("auto_weapon")) {
            // ★ 武器槽位特殊：右键开关、左键循环偏好
            String mode = getWeaponMode(p.getName());
            String modeLabel = mode.equals("axe") ? "斧" : "剑";
            if (global) {
                im.setDisplayName(t.name());
                lore.add("§7当前状态: " + (on ? "§a开" : "§c关"));
                lore.add("§7偏好: " + modeLabel);
                lore.add("§a左键循环偏好(剑/斧) / 右键开关");
            } else {
                im.setDisplayName("§7§l" + t.name().replaceAll("§.", ""));
                lore.add("§7当前状态: §c关 §8(服务端禁用)");
                lore.add("§7偏好: " + modeLabel + " §8(保留)");
                lore.add("§c该辅助功能已被服务器关闭");
            }
        } else if (global) {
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

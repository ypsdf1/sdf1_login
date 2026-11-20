package Sdf1_login;

import com.google.gson.*;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCreativeEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * 物品堆叠数量修改管理器（第66批，2026-11-02）。
 * <p>
 * 读取 {@code 物品堆叠修改/item.md} 配置，支持：
 * <ul>
 *   <li>英文物品名（apple, gold）</li>
 *   <li>中文物品名（苹果, 黄金）—— 通过 OfficialTranslations 反向索引翻译</li>
 *   <li>通配符 * （如 oak_* 匹配所有 oak 开头的物品）</li>
 *   <li>中文通配符「所有」（如 所有羊毛 → 所有 *_wool 物品）</li>
 * </ul>
 * <p>
 * 懒加载策略：玩家操作堆叠时检查配置文件 CRC32 指纹，
 * 有变更则增量重载并在控台播报，无变更则静默跳过。
 */
public class StackConfigManager implements Listener {

    private final Main plugin;
    private final File configFile;

    /** 当前生效的映射：Material → maxStackSize */
    private final Map<Material, Integer> stackMap = new ConcurrentHashMap<>();

    /** 配置来源的原始键值（用于变更播报） */
    private final Map<String, Integer> rawConfig = new ConcurrentHashMap<>();

    /** 文件指纹（CRC32），用于懒加载比对 */
    private String lastFileHash = "";

    /** 是否已完成首次加载 */
    private boolean loaded = false;

    /** ★ 第83批：JSON 语法错误仅首条警告，JSON 恢复正常后重置 */
    private boolean jsonErrorWarned = false;

    /** ★ 续16-遗留7（四次修复，2026-11-14）：标记本次 parseConfigJson 是否因「json 块解析失败」返回 null。
     *  区分「无 json 块」（首次安装，可回退 MD 表）vs「json 块解析失败」（用户改坏，应直接清空映射）。
     *  每次 reload 前重置为 false，parseConfigJson 解析失败时置 true。 */
    private boolean lastJsonParseFailed = false;

    /**
     * ★ 续16-遗留7（2026-11-14）：玩法开关。
     * 读取「玩法开关」配置（JSON 优先，MD 表格「(独立)玩法开关」行回退；键缺失默认 true 保持向后兼容）。
     * 为 false 时：所有堆叠处理器直接返回、applyStackSize 不写入，并对已写组件的物品还原为类型默认值。
     */
    private boolean stackEnabled = true;

    /** 上一次广播的开关状态，用于状态变化时播报 */
    private boolean lastBroadcastEnabled = true;

    /** ★ 第124批续24-A（0信任模式，2026-11-18）：取物品类型的 vanilla 默认堆叠上限。
     *  使用 Bukkit 内置 Material.getMaxStackSize()（跟随 vanilla 更新，无需硬编码），
     *  停用（开关关/坏JSON）时，若物品数量超过该值且已写过自定义组件 → 强制炸开。 */
    private int getVanillaMax(Material m) {
        // Material.getMaxStackSize() 返回 vanilla 默认（鸡蛋→16，告示牌→16，方块→64），
        // 由 Paper 内置维护，游戏更新自动跟进，杜绝硬编码跟不上版本迭代的维护成本。
        try {
            return m.getMaxStackSize();
        } catch (Exception e) {
            return 64; // 兜底
        }
    }

    /** ★ 续24-C：清理 PVP/练习装备残留（PVP 系统发放在背包的裸装备/带标记装备），
     *  在 0信任炸开前调用，避免 PVP 专属装备被误炸。返回回收件数。 */
    private int stripPVPEquipment(Player p) {
        try {
            PVPTestManager test = plugin.getPVPTestManager();
            if (test == null) return 0;
            return test.reclaimAndStripPVPSpecialEquip(p);
        } catch (Exception e) {
            plugin.getLogger().warning("[物品堆叠] PVP 装备残留清理异常: " + e.getMessage());
            return 0;
        }
    }

    /** ★ 续24-C：遍历所有在线玩家，清理 PVP/练习装备残留。返回总回收件数。 */
    private int stripPVPEquipmentAllPlayers() {
        int total = 0;
        for (org.bukkit.entity.Player p : plugin.getServer().getOnlinePlayers()) {
            total += stripPVPEquipment(p);
        }
        if (total > 0) {
            plugin.getLogger().info("[物品堆叠] 炸开前清理 PVP/练习装备残留: 共回收 " + total + " 件");
        }
        return total;
    }

    public StackConfigManager(Main plugin) {
        this.plugin = plugin;
        this.configFile = new File(plugin.getDataFolder(), "物品堆叠修改/item.md");
    }

    // ===================== 懒加载 =====================

    /**
     * 懒加载检查：比对文件指纹，有变更则重新加载。
     * 在玩家操作堆叠时调用。
     *
     * @return true = 有变更并已重载；false = 无变更或未加载
     */
    public boolean checkAndReload() {
        // 首次加载：提取文件 + 加载
        if (!loaded) {
            extractAndLoad();
            return true;
        }
        // 检查文件指纹
        String hash = computeFileHash();
        if (!hash.equals(lastFileHash)) {
            reload();
            return true;
        }
        return false;
    }

    /** 提取配置文件从 JAR 到数据目录（仅首次） */
    private void extractAndLoad() {
        if (!configFile.isFile()) {
            try {
                File targetDir = new File(plugin.getDataFolder(), "物品堆叠修改");
                if (!targetDir.exists()) targetDir.mkdirs();
                try (InputStream in = plugin.getResource("物品堆叠修改/item.md")) {
                    if (in != null) {
                        Files.copy(in, configFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                        plugin.getLogger().info("[物品堆叠] 已提取配置文件到数据目录");
                    }
                }
            } catch (Exception e) {
                plugin.getLogger().warning("[物品堆叠] 提取配置文件失败: " + e.getMessage());
            }
        }
        reload();
        loaded = true;
    }

    /** 计算文件 CRC32 指纹 */
    private String computeFileHash() {
        try {
            if (!configFile.isFile()) return "";
            byte[] bytes = Files.readAllBytes(configFile.toPath());
            CRC32 crc = new CRC32();
            crc.update(bytes);
            return String.valueOf(crc.getValue());
        } catch (Exception e) {
            return "";
        }
    }

    /** 重新加载配置 */
    public void reload() {
        Map<Material, Integer> newMap = new ConcurrentHashMap<>();
        Map<String, Integer> newRaw = new ConcurrentHashMap<>();

        if (!configFile.isFile()) {
            clearAll("配置文件不存在");
            return;
        }

        String content;
        try {
            content = Files.readString(configFile.toPath(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            // ★ 续16-遗留7：读文件异常也清空旧映射，绝不静默保留上一次配置
            clearAll("读取配置文件失败: " + e.getMessage());
            return;
        }

        try {
            // ★ 续16-遗留7：玩法开关（JSON 优先读布尔；读不到再回退 MD 表格「(独立)玩法开关」行；均缺省 → true）
            applySwitch(content, newMap, newRaw);
            lastJsonParseFailed = false; // ★ 续16-遗留7：每次 reload 重置标记

            // ★ 第68批：先尝试 JSON 代码块，无有效顶层键值时回退解析 MD 表格
            JsonObject rootObj = parseConfigJson(content);
            boolean jsonHasValidConfig = false;

            if (rootObj != null) {
                jsonHasValidConfig = loadFromJson(rootObj, newMap, newRaw);
            }

            // ★ 续16-遗留7（四次修复）：坏 json 块（解析失败）→ 直接清空映射，不回退 MD 表。
            //   用户口径「json 损坏就停用堆叠」——坏 json 时 MD 表（模板占位行如 gold/示范-苹果）
            //   不应当有效配置，否则 gold 行被解析 → tableParsed=true → 不清空 → 堆叠照常。
            //   仅「无 json 块」（首次安装 extractAndLoad 提取后）才回退 MD 表。
            // ★ 续16-遗留7（交还原版，2026-11-14 用户口径）：坏 json 时强制 stackEnabled=false。
            //   旧逻辑坏 json 不清 stackEnabled（保持 true）→ 热重载下 7 个事件处理器仍跑，
            //   onInventoryOpen/click 走 cfgMax<=0 → restoreDefaultStackSize 仍写组件 → 告示牌
            //   max 被抬到 64（旧 def=64 写死）→ 「交还原版」交还失败、堆叠仍生效（必须冷启动才还原）。
            //   改：坏 json 直接 stackEnabled=false → 处理器入口 if(!stackEnabled)return 全 return，
            //   不写任何组件、不还原、不干预 → 真正交还 MC 原版堆叠逻辑，插件完全不管。
            boolean tableParsed = false;
            if (!jsonHasValidConfig) {
                if (lastJsonParseFailed) {
                    // json 块解析失败（用户删坏花括号）→ 直接清空映射 + 强制停用
                    stackEnabled = false; // ★ 交还原版：坏配置下处理器全 return
                    plugin.getLogger().warning("[物品堆叠] ★ JSON 块解析失败（坏配置），已清空全部堆叠映射并强制停用（交还MC原版堆叠逻辑）");
                    newMap.clear();
                    newRaw.clear();
                } else {
                    // 无 json 块（首次安装/纯表格配置）→ 回退解析 MD 表格
                    tableParsed = loadFromMdTable(content, newMap, newRaw);
                    if (tableParsed) {
                        plugin.getLogger().info("[物品堆叠] 无 JSON 块，已回退解析 MD 表格");
                    } else {
                        plugin.getLogger().warning("[物品堆叠] ★ 无有效配置（既无 JSON 块也无 MD 表物品行），已清空全部堆叠映射");
                        newMap.clear();
                        newRaw.clear();
                    }
                }
            }

            // 检测变更并播报
            List<String> changes = new ArrayList<>();
            for (Map.Entry<Material, Integer> e : newMap.entrySet()) {
                Integer old = stackMap.get(e.getKey());
                if (old == null) {
                    changes.add("新增: " + e.getKey().name() + " → " + e.getValue());
                } else if (!old.equals(e.getValue())) {
                    changes.add("修改: " + e.getKey().name() + " " + old + " → " + e.getValue());
                }
            }
            for (Material m : stackMap.keySet()) {
                if (!newMap.containsKey(m)) {
                    changes.add("移除: " + m.name());
                }
            }

            stackMap.clear();
            stackMap.putAll(newMap);
            rawConfig.clear();
            rawConfig.putAll(newRaw);
            lastFileHash = computeFileHash();

            if (!changes.isEmpty()) {
                plugin.getLogger().info("[物品堆叠] 配置已更新，变更项 " + changes.size() + " 个:");
                for (String c : changes) {
                    plugin.getLogger().info("  " + c);
                }
                // ★ 第86批修复（#359）：预写只在打开背包那一刻生效，配置变更后
                //   背包里已有物品的 max 仍是旧值（点击合并时读旧 max → 堆叠失败）。
                //   变更确定后立即补扫所有在线玩家：主背包 + 当前打开的容器都重写 max。
                rescanOnlinePlayers();
            }

            // ★ 续16-遗留7：开关状态变化时播报；关闭时补扫还原全部在线玩家已写组件的物品
            if (stackEnabled != lastBroadcastEnabled) {
                if (stackEnabled) {
                    plugin.getLogger().info("[物品堆叠] 玩法开关 → 开启，堆叠功能已重新启用");
                } else {
                    plugin.getLogger().warning("[物品堆叠] 玩法开关 → 关闭，堆叠功能已停用（在线玩家物品将还原为原版堆叠）");
                    rescanOnlinePlayers(); // 关闭时还原已写组件的物品
                }
                lastBroadcastEnabled = stackEnabled;
            }
        } catch (Exception e) {
            // ★ 续16-遗留7：catch 兜底清空旧映射。旧逻辑仅打警告、保留上一次 stackMap，
            //   导致「配置文件解析失败、删了键值，依然能解析」。
            clearAll("加载配置异常: " + e.getMessage());
        }
    }

    /**
     * ★ 第124批续24（0信任模式）：强制炸开单个已堆叠物品。
     *  若物品已写过自定义堆叠组件、且当前数量超过其 vanilla 默认上限 →
     *  原地拆分成不超过默认上限的多个堆叠（同槽放不下则溢出到相邻空槽），
     *  并 resetData 交还原版。返回本次新产生的堆叠槽数（用于日志/继续写回）。
     */
    private int burstItem(Inventory inv, int slot, ItemStack item) {
        if (item == null || item.getType() == Material.AIR) return 0;
        // 仅对「已写过自定义组件」的物品炸开：从未被插件写过的物品保持原版，不动。
        Integer current;
        boolean hadComponent;
        try {
            current = item.getData(io.papermc.paper.datacomponent.DataComponentTypes.MAX_STACK_SIZE);
            hadComponent = current != null;
        } catch (Exception e) {
            ItemMeta meta = item.getItemMeta();
            hadComponent = meta != null && meta.getMaxStackSize() > 0;
            current = null;
        }
        if (!hadComponent) return 0;
        int vanillaMax = getVanillaMax(item.getType());
        int amount = item.getAmount();
        if (amount <= vanillaMax) {
            // 数量未超默认 → 只交还原版组件即可（合并自然受限）
            // ★ 续33：改用 forceVanillaStackSize 显式写 vanilla 默认值（兜底 unsetData）
            forceVanillaStackSize(item, vanillaMax);
            return 0;
        }
        // 炸开：本槽保留 vanillaMax，剩余依次填入相邻空槽（同堆叠类型），并全部 resetData
        int leftover = amount - vanillaMax;
        // ★ 续31（2026-11-18 用户截图：背包 36 格 + 装备槽 4 格 + offhand 1 格，
        //   续30 探测空槽时把装备槽/offhand 也算进去，结果告示牌被填进装备槽位置 →
        //   玩家装备槽有东西时会再次发生「误清/覆盖装备」）：
        //   探测空槽 + 填入目标都严格限制在 slot 0-35（玩家主背包），装备槽（36-39）和
        //   offhand（40）完全不参与。剩余部分 drop 到地上（最安全，不丢不爆背包）。
        final int MAIN_PACK_SIZE = 36; // 玩家主背包 36 格（slot 0-35）
        int emptySlots = 0;
        for (int n = 0; n < MAIN_PACK_SIZE; n++) {
            if (n == slot) continue; // 本槽已保留 vanillaMax，不算空槽
            ItemStack cur = inv.getItem(n);
            if (cur == null || cur.getType() == Material.AIR) emptySlots++;
        }
        int neededSlots = (leftover + vanillaMax - 1) / vanillaMax; // 拆分所需空槽数
        // 主背包能装下的部分：min(leftover, 空槽数*vanillaMax)；剩余 drop 到地上
        int toEmptySlots = (emptySlots < neededSlots)
                ? Math.min(leftover, emptySlots * vanillaMax)
                : leftover;
        int dropToGroundAmount = leftover - toEmptySlots; // 落地部分
        int leftoverInSlots = toEmptySlots;
        // ★ 续32 诊断日志：确认 burstItem 实际走了哪条路径（emptySlots/neededSlots/dropToGroundAmount）
        plugin.getLogger().info("[物品堆叠][诊断] " + item.getType() + " x" + amount
                + " vanillaMax=" + vanillaMax + " emptySlots=" + emptySlots
                + " neededSlots=" + neededSlots + " toEmptySlots=" + toEmptySlots
                + " dropToGroundAmount=" + dropToGroundAmount
                + " inv=" + inv.getClass().getSimpleName());
        item.setAmount(vanillaMax);
        // ★ 续33（2026-11-18 用户视频 22.07/22.10 发现：炸开后 58 告示牌仍带自定义 max=64 组件，
        //   双击合并回 64。根因：unsetData 没真正清除 MAX_STACK_SIZE 组件（Paper 的 unsetData
        //   对已 set 过的组件只是标记删除，客户端协议层仍缓存旧值 → 58+6 仍能合并到 64）。
        //   修复：改用 setItemMeta 显式写 vanilla 默认值（鸡蛋→16，告示牌→16，方块→64），
        //   彻底覆盖自定义组件，客户端协议层收到新值 → 合并受限到 vanillaMax。
        forceVanillaStackSize(item, vanillaMax);
        inv.setItem(slot, item);
        int newStacks = 0;
        while (leftoverInSlots > 0) {
            int take = Math.min(vanillaMax, leftoverInSlots);
            ItemStack part = item.clone();
            // ★ 续33：clone 后用 forceVanillaStackSize 显式写 vanilla 默认值（兜底 unsetData）
            part.setAmount(take);
            forceVanillaStackSize(part, vanillaMax);
            // 找相邻空槽：★ 续31 严格限制 slot 0-35（主背包），装备槽/offhand 不参与
            int target = -1;
            for (int n = 0; n < MAIN_PACK_SIZE; n++) {
                if (n == slot) continue;
                ItemStack cur = inv.getItem(n);
                if (cur == null || cur.getType() == Material.AIR) { target = n; break; }
            }
            if (target < 0) {
                // 兜底：理论上探测已保证足够空槽，此处触发说明并发修改。
                // 把剩余物品 drop 到地上（最安全，不丢不爆背包，不覆盖装备槽），不再回填本槽
                dropToGround(inv, item, leftoverInSlots);
                leftoverInSlots = 0;
                break;
            }
            inv.setItem(target, part);
            newStacks++;
            leftoverInSlots -= take;
        }
        // 落地：主背包空槽装不下全部拆分堆叠时，把剩余 drop 到玩家脚下（装备槽/offhand 不占）
        if (dropToGroundAmount > 0) {
            dropToGround(inv, item, dropToGroundAmount);
        }
        return newStacks;
    }

    /**
     * ★ 续33（2026-11-18 用户视频 22.07/22.10 发现：炸开后 58 告示牌仍带自定义 max=64 组件，
     *   双击合并回 64。根因：Paper 的 unsetData(MAX_STACK_SIZE) 只是「标记删除」，
     *   客户端协议层仍缓存旧值 → 58+6 仍能合并到 64（vanillaMax=16 受限失败）。
     *   修复：改用 setItemMeta 显式写 vanilla 默认值（鸡蛋→16，告示牌→16，方块→64），
     *   彻底覆盖自定义组件，客户端协议层收到新值 → 合并受限到 vanillaMax。
     *  兜底：若 meta 路径也失败（理论上不会），再尝试 unsetData 二次清除。
     */
    /**
     * ★ 124批34续根治（2026-11-20 用户明令「要炸开，但炸了不能再合并」）：
     *   交还原版 = 彻底【删掉】MAX_STACK_SIZE 组件（unsetData），不写任何组件值。
     *
     *   续33 旧做法 forceVanillaStackSize(item,16) 用 setItemMeta 显式写 16 —— 失败：
     *   客户端协议层缓存的是「物品格」的旧组件值（64），服务端改 ItemStack 对象的组件值
     *   不会让客户端已渲染那格重算 → 58+6 仍按缓存 64 合并。
     *
     *   正解：删组件（unsetData 把 MAX_STACK_SIZE 从 ItemStack.components 移除）→ 物品变成
     *   「无组件」→ vanilla 合并逻辑读 Material.getMaxStackSize() 类型默认（告示牌 16 / 方块 64）。
     *   配合 rescanPlayerInventory 末尾 updateInventory() 强制客户端全量重拉（清掉本地缓存的旧组件），
     *   客户端拿到无组件物品 → 走 vanilla 默认上限 → 告示牌不可能合到 64。
     */
    private void forceVanillaStackSize(ItemStack item, int vanillaMax) {
        if (item == null || item.getType() == Material.AIR) return;
        // 彻底删组件（unsetData 为主，让物品回 vanilla 默认堆叠）
        boolean unsetOk = false;
        try {
            Integer cur = item.getData(io.papermc.paper.datacomponent.DataComponentTypes.MAX_STACK_SIZE);
            if (cur != null) {
                item.unsetData(io.papermc.paper.datacomponent.DataComponentTypes.MAX_STACK_SIZE);
                unsetOk = true;
            }
        } catch (Exception ignored) {}
        // meta 路径兜底：旧组件写在 CustomData 时（unsetData 读不到才走这里）
        if (!unsetOk) {
            try {
                ItemMeta meta = item.getItemMeta();
                if (meta != null && meta.getMaxStackSize() > 0) {
                    meta.setMaxStackSize(vanillaMax); // 仅 meta 兜底时写默认值（无组件路径不写值）
                    item.setItemMeta(meta);
                }
            } catch (Exception ignored) {}
        }
    }

    /**
     * ★ 续30（2026-11-18 用户令「无空槽也要炸，直接丢地上，炸到地上最安全」）：
     * 把物品 drop 到该背包所属玩家的脚下位置（原地落地，随玩家移动而移动）。
     * 落地前 unsetData 交还原版堆叠组件，防止落地的 itemStack 残留自定义上限。
     * 仅处理玩家背包场景（其它 Inventory 类型跳过 drop）。
     */
    private void dropToGround(Inventory inv, ItemStack item, int amount) {
        if (amount <= 0) return;
        if (!(inv instanceof org.bukkit.inventory.PlayerInventory)) return;
        org.bukkit.entity.HumanEntity holder = ((org.bukkit.inventory.PlayerInventory) inv).getHolder();
        if (!(holder instanceof Player)) return;
        Player p = (Player) holder;
        ItemStack drop = item.clone();
        // ★ 续33：落地物品也显式写 vanilla 默认值（兜底 unsetData），防止客户端缓存旧值
        int vanillaMax = getVanillaMax(item.getType());
        drop.setAmount(amount);
        forceVanillaStackSize(drop, vanillaMax);
        org.bukkit.Location loc = p.getLocation();
        org.bukkit.entity.Item dropped = p.getWorld().dropItem(loc, drop);
        if (dropped != null) {
            // 让落地的物品轻微向玩家前方弹出，避免 100% 堆叠到同一个点
            dropped.setVelocity(
                p.getLocation().getDirection().multiply(0.12)
                .add(new org.bukkit.util.Vector(0, 0.3, 0))
            );
            // MC 26.x 已移除 setPickable(boolean)，保持 Item 默认可拾取
        }
        plugin.getLogger().info("[物品堆叠] " + p.getName() + " 的 " + drop.getType()
                + " x" + amount + " 已炸到地上（位于 " + (int)loc.getX() + "," + (int)loc.getY() + "," + (int)loc.getZ() + "），稍后可拾取");
    }

    /**
     * ★ 续16-遗留7：清空映射并大声告警（「直接炸掉」语义）。
     * 用于「文件缺失 / 读取失败 / JSON 坏 + MD 表空 / 加载异常」等一切「无法解析出有效配置」的情形，
     * 杜绝旧映射残留。映射清空后，已写入组件的物品将还原为类型默认值 → 强制拆散、无法再堆叠。
     * 开关状态保持不动（由 applySwitch 单独管理）。
     */
    private void clearAll(String reason) {
        stackMap.clear();
        rawConfig.clear();
        stackEnabled = false; // ★ 续16-遗留8（交还原版）：坏配置下强制停用，处理器全 return 不写组件
        // ★ 续16-遗留7：置 null 而非设当前指纹 → 下次任何 checkAndReload 必因 hash 不等触发 reload+rescan，
        //   保证坏配置下在线玩家「已堆叠物品」被强制拆散还原，不依赖文件再次变更。
        lastFileHash = null;
        plugin.getLogger().warning("[物品堆叠] ★ 配置无效，已清空全部堆叠映射并强制停用（交还MC原版堆叠逻辑）: " + reason);
        // ★ 续24-C：炸开前清理 PVP/练习装备残留（PVP 系统发放的裸装备/带标记装备），
        //   避免被误炸到相邻空槽导致玩家背包多出 PVP 装备。
        stripPVPEquipmentAllPlayers();
        // 映射已清空 → applyStackSize 不再写新组件；已写入组件的物品需还原（强制拆散）
        rescanOnlinePlayers();
    }

    /**
     * ★ 续16-遗留7：解析「玩法开关」。
     * 优先级：JSON 围栏块内 "玩法开关" 布尔值 > MD 表格「(独立)玩法开关」行 > 缺省 true。
     */
    private void applySwitch(String content, Map<Material, Integer> newMap, Map<String, Integer> newRaw) {
        boolean found = false;
        // 1. JSON 围栏块
        JsonObject obj = parseConfigJson(content);
        if (obj != null && obj.has("玩法开关")) {
            JsonElement el = obj.get("玩法开关");
            if (el.isJsonPrimitive()) {
                JsonPrimitive prim = el.getAsJsonPrimitive();
                if (prim.isBoolean()) {
                    stackEnabled = prim.getAsBoolean();
                    found = true;
                } else {
                    // "true"/"false" 字符串
                    String s = prim.getAsString().trim().toLowerCase(Locale.ROOT);
                    if (s.equals("true")) { stackEnabled = true; found = true; }
                    else if (s.equals("false")) { stackEnabled = false; found = true; }
                }
            }
        }
        // 2. MD 表格「(独立)玩法开关」行
        if (!found) {
            Pattern rowPattern = Pattern.compile("^\\s*\\|\\s*([^|]+?)\\s*\\|\\s*([^|]+?)\\s*\\|\\s*$");
            for (String line : content.split("\\r?\\n")) {
                Matcher m = rowPattern.matcher(line);
                if (!m.matches()) continue;
                String key = m.group(1).trim();
                if (key.replace(" ", "").contains("玩法开关")) {
                    String val = m.group(2).trim().toLowerCase(Locale.ROOT);
                    if (val.equals("true") || val.equals("1") || val.equals("开") || val.equals("开启")) {
                        stackEnabled = true;
                    } else if (val.equals("false") || val.equals("0") || val.equals("关") || val.equals("关闭")) {
                        stackEnabled = false;
                    }
                    found = true;
                    break;
                }
            }
        }
        // 3. 均未找到 → 保持当前值（首次为 true，向后兼容）
        if (!found) {
            // 不覆盖 stackEnabled（首次默认 true；后续保留上一次解析结果）
        }
    }

    /**
     * ★ 第86批修复（#359）：配置变更后补扫在线玩家背包。
     *
     * 背景：onInventoryOpen 的预写只在打开背包那一刻生效。一旦配置变更
     * （如后台改 item.md），背包里已有物品的 maxStackSize 停留在旧值，
     * 玩家点击合并时服务端读到旧 max（如 64），仍然堆叠失败——
     * 表现为「必须重新进出容器才能堆叠」。
     *
     * 修复：配置变更后遍历在线玩家，对主背包 + 当前打开的容器重新
     * 应用 applyStackSize 并 setItem 写回（写回是必须的：CraftInventoryPlayer
     * getContents 返回副本，只改副本不生效）。
     */
    private void rescanOnlinePlayers() {
        Collection<? extends Player> online;
        try {
            online = Bukkit.getServer().getOnlinePlayers();
        } catch (Exception e) {
            plugin.getLogger().warning("[物品堆叠] 获取在线玩家列表失败: " + e.getMessage());
            return;
        }
        if (online.isEmpty()) return;
        try {
            for (Player p : online) {
                try {
                    rescanPlayerInventory(p, p.getInventory(), "主背包");
                    // 玩家当前打开的容器（箱子等）也要重写，打开容器期间配置变更的角落场景
                    try {
                        InventoryView view = p.getOpenInventory();
                        if (view != null) {
                            Inventory top = view.getTopInventory();
                            if (top != null && top != p.getInventory()) {
                                rescanPlayerInventory(p, top, "打开的容器");
                            }
                        }
                    } catch (Exception ignored) {
                        // 玩家瞬间下线/关闭容器，忽略单次失败
                    }
                    // ★ 续28（2026-11-18）：0信任 clearAll 时，对玩家【光标物品】也 unsetData。
                    //   此前只扫背包槽+容器，拖在光标上的物品（如从48蛋拖出的14蛋）带 max=64 组件，
                    //   clearAll 没清 → 14+2=16 受 64 约束无法合并到 16（原版上限）。
                    //   现在 clearAll 时清光标，玩家像原版一样堆叠。放在容器分支外，主背包场景也覆盖。
                    try {
                        InventoryView view = p.getOpenInventory();
                        if (view != null) {
                            ItemStack cursor = view.getCursor();
                            if (cursor != null && cursor.getType() != Material.AIR) {
                                int cfgMax = getMaxStackSize(cursor.getType());
                                if (cfgMax <= 0) {
                                    cursor.unsetData(io.papermc.paper.datacomponent.DataComponentTypes.MAX_STACK_SIZE);
                                    view.setCursor(cursor);
                                }
                            }
                        }
                        // ★ 续29（2026-11-18）：清完背包槽+容器+光标后，强制客户端同步。
                        //   Paper 的 setCursor 改服务端光标，但客户端合并逻辑读的是本地缓存的
                        //   max_stack_size 组件——unsetData 后客户端仍缓存带组件的物品 → 15+1 不能合并到 16。
                        //   updateInventory() 强制客户端重新拉取干净物品，15+1 按原版 16 上限合并。
                        p.updateInventory();
                    } catch (Exception ignored) {}
                } catch (Exception e) {
                    plugin.getLogger().warning("[物品堆叠] 补扫玩家 " + p.getName() + " 失败: " + e.getMessage());
                }
            }
            plugin.getLogger().info("[物品堆叠] 配置变更后已补扫在线玩家背包（" + online.size() + " 人）");
        } catch (Exception e) {
            plugin.getLogger().warning("[物品堆叠] 补扫在线玩家背包失败: " + e.getMessage());
        }
    }

    /**
     * ★ 第86批：重写指定玩家某个背包容器内所有物品的 maxStackSize。
     *
     * 与 onInventoryOpen 预写逻辑一致：getContents 拿到副本 → applyStackSize
     * 改 meta → setItem 写回槽位。变更数 > 0 时记日志。
     */
    private void rescanPlayerInventory(Player player, Inventory inv, String label) {
        int changed = 0;
        boolean clientResyncNeeded = false; // ★ 124批34续根治：停用态删组件后需强制客户端重拉
        try {
            ItemStack[] contents = inv.getContents();
            if (contents == null) return;
            // ★ 续24-C：炸开前清理 PVP/练习装备残留（PVP 系统发放的裸装备/带标记装备），
            //   避免被误炸到相邻空槽导致玩家背包多出 PVP 装备。
            int pvpStripped = stripPVPEquipment(player);
            if (pvpStripped > 0) {
                contents = inv.getContents(); // PVP 清理后刷新 contents
            }
            for (int i = 0; i < contents.length; i++) {
                ItemStack item = contents[i];
                if (item == null || item.getType() == Material.AIR) continue;
                // ★ 续16-遗留7（开关语义 v2）：
                //   该物品在映射中无配置（getMaxStackSize == -1，含开关关闭/映射被清空/该物品本就未配置）
                //   且已被写入过自定义组件 → 还原为类型默认值（强制拆散、无法再堆叠）。
                //   该物品在映射中仍有配置 → 走 applyStackSize 正常写目标 max。
                int cfgMax = getMaxStackSize(item.getType());
                if (cfgMax <= 0) {
                    // ★ 124批34续根治（0信任模式，用户明令）：停用/烂json 时已堆叠物品【必须炸开】
                    //   到 vanilla 默认上限（burstItem），但炸开后要【删组件而非写 16 值】，
                    //   并强制 updateInventory 清客户端缓存 —— 否则客户端缓存旧 64 组件值仍能合并。
                    //   数量未超默认 → 删组件交还原版；超默认 → 拆到多槽每份≤vanilla + 删组件。
                    int burst = burstItem(inv, i, item);
                    if (burst > 0 || stripCustomStackSize(item)) {
                        inv.setItem(i, item);
                        changed++;
                        clientResyncNeeded = true; // 炸过/删过组件 → 需强制客户端重拉
                    }
                } else if (applyStackSize(item)) {
                    inv.setItem(i, item);
                    changed++;
                }
            }
        } catch (Exception e) {
            plugin.getLogger().warning("[物品堆叠] 补扫" + label + "异常: " + e.getMessage());
            return;
        }
        // ★ 124批34续根治：停用态删过组件 → 强制客户端全量重拉（清掉本地缓存的旧 max 组件值）
        if (clientResyncNeeded) {
            try { player.updateInventory(); } catch (Exception ignored) {}
        }
        if (changed > 0) {
            plugin.getLogger().info("[物品堆叠] 补扫玩家 " + player.getName() + " 的" + label + ": " + changed
                    + " 个物品已更新" + (clientResyncNeeded ? "（停用态已交还原版并强制客户端重拉）" : ""));
        }
    }

    /**
     * ★ 124批34续根治：删掉物品上的自定义 MAX_STACK_SIZE 数据组件（交还原版堆叠规则）。
     *  与 forceVanillaStackSize「显式写 vanilla 默认值」不同：本方法只删组件不写值，
     *  让物品回到「无组件」状态，vanilla 合并逻辑读类型默认（告示牌 16 / 方块 64），
     *  配合 updateInventory 清客户端缓存，彻底杜绝「烂 json 停用后仍合 64」。
     *
     * @return true = 物品原本带自定义组件且已删除；false = 无组件/删除失败
     */
    private boolean stripCustomStackSize(ItemStack item) {
        if (item == null || item.getType() == Material.AIR) return false;
        boolean had = false;
        Integer cur;
        try {
            cur = item.getData(io.papermc.paper.datacomponent.DataComponentTypes.MAX_STACK_SIZE);
            had = cur != null;
            if (had) {
                item.unsetData(io.papermc.paper.datacomponent.DataComponentTypes.MAX_STACK_SIZE);
            }
        } catch (Exception e) {
            // meta 路径兜底：旧组件写在 CustomData 时
            try {
                ItemMeta meta = item.getItemMeta();
                if (meta != null) {
                    int vanillaDefault = getVanillaMax(item.getType());
                    int mmax = meta.getMaxStackSize();
                    had = mmax > 0 && mmax != vanillaDefault;
                    if (had) {
                        meta.setMaxStackSize(vanillaDefault);
                        item.setItemMeta(meta);
                    }
                }
            } catch (Exception ignored) {}
        }
        return had;
    }

    /**
     * 从 JSON 对象加载配置。
     *
     * @return true = 有有效配置；false = 无有效顶层键值（需回退 MD 表格）
     */
    private boolean loadFromJson(JsonObject rootObj,
                                 Map<Material, Integer> newMap,
                                 Map<String, Integer> newRaw) {
        boolean hasValid = false;
        for (Map.Entry<String, JsonElement> entry : rootObj.entrySet()) {
            String key = entry.getKey();
            JsonElement val = entry.getValue();

            // 跳过元数据/模板键
            if (isMetadataKey(key)) continue;
            // 跳过非基本类型（对象/数组通常是模板）
            if (!val.isJsonPrimitive()) continue;

            JsonPrimitive prim = val.getAsJsonPrimitive();
            int stackSize;

            // 数字值直接取
            if (prim.isNumber()) {
                stackSize = prim.getAsInt();
            } else {
                // ★ 第68批：字符串值走 NumberParser，支持 "一百个"/"贰佰"/"One hundred"
                stackSize = NumberParser.parse(prim.getAsString());
                if (stackSize < 0) continue;  // 无法解析则跳过
            }

            if (resolveAndAdd(key, stackSize, newMap)) {
                // ★ 续16-遗留7（五次修复）：只有解析出真实物品才算有效配置。
                hasValid = true;
                newRaw.put(key, stackSize);
            }
        }
        return hasValid;
    }

    /**
     * 从 Markdown 表格解析配置（JSON 无有效键值时的回退方案）。
     *
     * 表格格式：
     *   | 物品名字 | 数量 |
     *   | :---: | :---: |
     *   | 苹果 | 100个 |
     *   | gold | 128 |
     *
     * @return true = 解析成功；false = 无表格或无有效行
     */
    private boolean loadFromMdTable(String content,
                                    Map<Material, Integer> newMap,
                                    Map<String, Integer> newRaw) {
        // 匹配 Markdown 表格行：| key | value |
        // 跳过表头（含"物品"/"名称"/"数量"等字样）和分隔行（含 :---: 或 ---）
        Pattern rowPattern = Pattern.compile(
                "^\\s*\\|\\s*([^|]+?)\\s*\\|\\s*([^|]+?)\\s*\\|\\s*$");

        boolean hasValid = false;
        String[] lines = content.split("\\r?\\n");
        for (String line : lines) {
            Matcher m = rowPattern.matcher(line);
            if (!m.matches()) continue;

            String key = m.group(1).trim();
            String valStr = m.group(2).trim();

            // 跳过表头行
            if (key.contains("物品") || key.contains("名称") || key.contains("名字")) continue;
            // 跳过分隔行
            if (key.matches(":?-+:?") || valStr.matches(":?-+:?")) continue;
            // 跳过空键
            if (key.isEmpty()) continue;
            // ★ 续16-遗留7：跳过模板占位符键（示范-*/(独立)玩法开关），它们不是真实物品配置，
            //   不能当有效行 → 纯示范表不产生 tableParsed=true，触发坏配置清空。
            String keyNorm = key.replace(" ", "");
            if (keyNorm.startsWith("示范") || keyNorm.startsWith("(示范")
                    || keyNorm.contains("玩法开关")) continue;

            // 解析数字（支持非标准写法）
            int stackSize = NumberParser.parse(valStr);
            if (stackSize < 0) continue;

            if (resolveAndAdd(key, stackSize, newMap)) {
                // ★ 续16-遗留7（五次修复）：只有解析出真实物品才算有效配置。
                //   裸 gold（非有效 Material）等无效键不置 hasValid → 触发清空。
                hasValid = true;
                newRaw.put(key, stackSize);
            }
        }
        return hasValid;
    }

    /** 从 item.md 内容中提取 JSON 对象 */
    private JsonObject parseConfigJson(String content) {
        int jsonStart = content.indexOf("```json");
        if (jsonStart < 0) jsonStart = content.indexOf("```");
        if (jsonStart < 0) return null;

        int contentStart = content.indexOf('\n', jsonStart);
        if (contentStart < 0) return null;

        int jsonEnd = content.indexOf("```", contentStart);
        if (jsonEnd < 0) return null;

        String jsonStr = content.substring(contentStart + 1, jsonEnd).trim();
        try {
            return new Gson().fromJson(jsonStr, JsonObject.class);
        } catch (Exception e) {
            // ★ 第83批：JSON 语法错误不持续报错，仅首条警告
            if (!jsonErrorWarned) {
                plugin.getLogger().warning("[物品堆叠] JSON 解析失败（坏 json 块）: " + e.getMessage());
                jsonErrorWarned = true;
            }
            lastJsonParseFailed = true; // ★ 续16-遗留7：标记 json 块解析失败（reload 据此直接清空映射）
            return null;
        }
    }

    /**
     * 判断是否为元数据/模板键（非实际物品配置）。
     * 这些键的值是字符串说明或嵌套对象，不应被当作物品名解析。
     */
    private boolean isMetadataKey(String key) {
        // ★ 续16-遗留7：「示范」前缀键（示范-苹果/示范-xxx）也是模板占位符，不当物品配置
        return key.equals("配置示范")
                || key.startsWith("示范")
                || key.equals("示例内容")
                || key.equals("物品堆叠映射")
                || key.equals("食用方法")
                || key.equals("规范格式")
                || key.equals("example")
                || key.equals("玩家消息记录复盘")
                || key.equals("玩法开关");
    }

    // ===================== 键名解析 =====================

    /**
     * 解析配置键名并添加到映射表。
     * 支持：英文直接匹配、中文翻译、通配符 *、中文通配符「所有」。
     */
    /** 解析配置键名并添加到映射表。@return true=至少解析出 1 个 Material；false=键名无效（如裸 gold） */
    private boolean resolveAndAdd(String key, int stackSize, Map<Material, Integer> out) {
        // ★ 第70批：Paper 26.3 强制 maxStackSize ∈ [1,99]，配置值 clamp
        // ★ 第77批-问题3：clamp 时打警告日志，让用户知道配置值被自动修正
        if (stackSize < 1 || stackSize > 99) {
            plugin.getLogger().warning("[物品堆叠] 配置项「" + key + "」值 " + stackSize
                    + " 超出 Paper 26.x 限制 [1,99]，已自动修正为 " + Math.max(1, Math.min(99, stackSize)));
        }
        stackSize = Math.max(1, Math.min(99, stackSize));
        int sizeBefore = out.size();
        // 1. 通配符 * （如 oak_* 或 *_wool）
        if (key.contains("*")) {
            String[] parts = key.split("\\*", -1);
            String prefix = parts[0];
            String suffix = parts.length > 1 ? parts[1] : "";
            for (Material m : Material.values()) {
                String name = m.name().toLowerCase(Locale.ROOT);
                if (name.startsWith(prefix) && name.endsWith(suffix)
                        && !m.name().equals("AIR")) {
                    out.put(m, stackSize);
                }
            }
            return out.size() > sizeBefore;
        }

        // 2. 中文通配符「所有」+ 名称
        if (key.startsWith("所有")) {
            String zhPart = key.substring(2); // 去掉"所有"，如 羊毛
            if (zhPart.isEmpty()) {
                plugin.getLogger().warning("[物品堆叠] 无法解析中文通配符: " + key);
                return false;
            }
            // ★ 第89批修复（2026-11-06）：原逻辑把中文先翻译成单个英文键（如 羊毛 → white_wool），
            //   再 name.contains("white_wool") → 只匹配白色羊毛，「所有羊毛」实际只匹配一种。
            //   新逻辑：遍历全部 Material，查其官方中文名，中文名包含 zhPart 即匹配。
            //   「所有羊毛」→ 16 种颜色羊毛全部命中；「所有橡木」→ 所有橡木系方块命中。
            int matched = 0;
            for (Material m : Material.values()) {
                if (m.name().equals("AIR")) continue;
                String zh;
                try {
                    zh = OfficialTranslations.lookUp(m.name());
                } catch (Exception e) {
                    zh = null;
                }
                if (zh != null && !zh.isEmpty() && zh.contains(zhPart)) {
                    out.put(m, stackSize);
                    matched++;
                }
            }
            if (matched == 0) {
                plugin.getLogger().warning("[物品堆叠] 中文通配符「所有" + zhPart
                        + "」未匹配任何物品（翻译库可能为空或未加载）");
            }
            return out.size() > sizeBefore;
        }


        // 3. 直接英文 Material 名
        Material direct = Material.matchMaterial(key);
        if (direct != null) {
            out.put(direct, stackSize);
            return out.size() > sizeBefore;
        }

        // 4. 中文精确名 → 英文（通过 OfficialTranslations 反向索引）
        Map<String, List<String>> rev = OfficialTranslations.reverseMap();
        if (!rev.isEmpty()) {
            List<String> names = rev.get(key);
            if (names != null) {
                for (String en : names) {
                    Material m = Material.matchMaterial(en);
                    if (m != null) out.put(m, stackSize);
                }
                return out.size() > sizeBefore;
            }
        }

        plugin.getLogger().warning("[物品堆叠] 无法解析配置键: " + key);
        return false;
    }

    /** 中文→英文翻译（利用 OfficialTranslations 反向索引） */
    private String translateChinese(String zh) {
        Map<String, List<String>> rev = OfficialTranslations.reverseMap();
        if (rev.isEmpty()) return null;

        List<String> names = rev.get(zh);
        if (names != null && !names.isEmpty()) {
            return names.get(0);
        }

        // 模糊匹配：找包含 zh 的中文键
        for (Map.Entry<String, List<String>> entry : rev.entrySet()) {
            if (entry.getKey().contains(zh) && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return null;
    }

    // ===================== 应用堆叠数量 =====================

    /** 获取物品的自定义堆叠上限，未配置返回 -1 */
    public int getMaxStackSize(Material m) {
        if (m == null) return -1;
        if (!stackEnabled) return -1; // ★ 续16-遗留7：开关关闭时一律不生效
        Integer v = stackMap.get(m);
        return v != null ? v : -1;
    }

    /**
     * 对 ItemStack 应用自定义堆叠上限。
     * 仅在配置了堆叠数量时才修改，避免副作用。
     *
     * ★ 第88批根因（2026-11-05）：26.x 中 max_stack_size 已是数据组件
     *   (vanilla DataComponents.MAX_STACK_SIZE，位于 ItemStack.components)。
     *   Paper 官方文档: "you can use ItemStack#setData along with the
     *   MAX_STACK_SIZE data component. This faithfully represents how the
     *   max stack size is actually handled internally."
     *   旧路径 meta.setMaxStackSize 只写进 Paper.CustomData 私有标签,
     *   vanilla 合并逻辑 (shift-click/拖拽) 读的是组件 -> 读到类型默认 64。
     *   表现为日志(CraftItemStack 读 Paper.CustomData)max=99 但游戏内合并仍 64。
     *
     * ★ 续16-遗留7：开关关闭时，若物品已被写入过 max 组件，则还原为类型默认值，
     *   避免关闭后旧组件仍让物品按 99 堆叠。
     *
     * @return true = 已修改（含还原）；false = 未配置/开关关/无需修改
     */
    public boolean applyStackSize(ItemStack item) {
        if (item == null || item.getType() == Material.AIR) return false;
        if (!stackEnabled) {
            // ★ 续16-遗留7（开关语义 v2，2026-11-14 用户补语义）：
            //   开关关闭 = 「不再接受新的堆叠」。
            //   - 已堆叠到一起的物品：保持其已写入的 max 组件不动。已拆开的堆叠因
            //     该物品类型 max 仍为旧值（如 99），新物品合并时受 99 上限约束，
            //     实际无法再重新堆到 99 → 「拆开了就不能再合体」。
            //   - 未堆叠过、尚未写入组件的物品：保持类型默认（64），不再写新组件。
            //   因此关闭时这里直接返回 false，不还原、不写新组件。
            return false;
        }
        int max = getMaxStackSize(item.getType());
        if (max <= 0) {
            // ★ 续16-遗留7（修 bug 物品，2026-11-14 二次）：映射未配置该物品 → 只不写新值，
            //   **不主动还原**（旧逻辑调 restoreDefaultStackSize 把旧组件值写回 → 异常 max
            //   → 客户端渲染成「未知物品」）。还原只在「清映射(clearAll)」触发的 rescan 路径发生，
            //   由 clearAll 统一把 def=64 写回。玩家清映射后的常规操作（开背包/点击/创造拖入）
            //   不再逐物品还原，避免反复写组件造成渲染异常。
            return false;
        }
        int target = Math.max(1, Math.min(99, max));
        // 第70批：防御性 clamp 已并入 target
        Integer current = null;
        try {
            current = item.getData(io.papermc.paper.datacomponent.DataComponentTypes.MAX_STACK_SIZE);
        } catch (Exception ignored) {
            // 对象无 setData 能力时走下面的 meta 兜底
        }
        if (current != null && current.intValue() == target) return false; // 组件已是目标值
        // 第一优先：直接写数据组件（vanilla 合并逻辑真正读取的位置）
        try {
            item.setData(io.papermc.paper.datacomponent.DataComponentTypes.MAX_STACK_SIZE, target);
        } catch (Exception e) {
            // 兜底：走 meta 路径（兼容未实现 setData 的 Paper 版本）
            try {
                ItemMeta meta = item.getItemMeta();
                if (meta != null) {
                    meta.setMaxStackSize(target);
                    item.setItemMeta(meta);
                }
            } catch (Exception ignored) {
                // 两条路都失败则视为写入失败
            }
        }
        return true;
    }

    /**
     * ★ 续16-遗留7：将物品的 max_stack_size 还原为类型默认值（清除自定义组件）。
     * 用于「开关关闭但映射被清空（坏配置炸掉）」时，让已写入组件的物品回到原版堆叠行为。
     * 注意：开关单纯关闭（映射仍可解析）时**不**调用本方法——保留已写组件才能
     * 让「拆开的旧堆叠无法再合体」。
     *
     * @return true = 确实做了还原；false = 该物品本就无自定义组件
     */
    private boolean restoreDefaultStackSize(ItemStack item) {
        if (item == null || item.getType() == Material.AIR) return false;
        Integer current = null;
        boolean hasComponent = false;
        try {
            current = item.getData(io.papermc.paper.datacomponent.DataComponentTypes.MAX_STACK_SIZE);
            hasComponent = current != null;
        } catch (Exception ignored) {
            ItemMeta meta = item.getItemMeta();
            if (meta != null && meta.getMaxStackSize() > 0) {
                hasComponent = true;
            }
        }
        if (!hasComponent) return false;
        // ★ 续33（2026-11-18）：改用 forceVanillaStackSize 显式写 vanilla 默认值。
        //   unsetData 只「标记删除」，客户端协议层仍缓存旧值（MAX_STACK_SIZE=64），
        //   告示牌/鸡蛋仍能堆到 64。forceVanillaStackSize 用 setItemMeta+setMaxStackSize
        //   显式写 Material.getMaxStackSize()（告示牌→16，鸡蛋→16），彻底覆盖自定义组件。
        int vanillaMax = item.getType().getMaxStackSize();
        forceVanillaStackSize(item, vanillaMax);
        return true;
    }

    // ===================== 事件监听 =====================

    /** 玩家点击物品栏时触发懒加载 + 应用堆叠数量。
     *  LOWEST 优先级确保先于其它处理器执行。
     *
     *  ★ 第77批修复（#352）：此事件在服务端处理点击**之后**才触发，
     *    即使 LOWEST 优先级也晚了——服务端合并时读的是旧的 maxStackSize=64。
     *    真正的修复在 onInventoryOpen 中预先写入。
     *    此事件仅作为兜底，处理拖拽/光标等边角场景。
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onInventoryClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player)) return;
        checkAndReload();
        if (!stackEnabled) return; // ★ 续16-遗留7：开关关闭时不干预

        // ★ 第71批：无条件对点击槽位应用（含箱子等容器）。
        // 旧逻辑只对玩家背包(getHolder() instanceof Player)应用，
        // 导致箱子里的 64 组苹果永远没有 max 组件，叠加上不去。
        // 点击事件在 LOWEST 优先级最先执行，meta 写完后
        // 服务端才执行实际的合并堆叠逻辑，因此生效。
        //
        // ★ 第74批：玩家背包(CraftInventoryPlayer)的 getCurrentItem() 返回
        //   副本而非底层数组引用——改副本无效，服务端合并时读底层数组
        //   （max=64）→ 背包里堆叠不上。箱子等容器返回引用，改即生效。
        //   因此修改后必须显式 setItem() 写回槽位、setCursor() 写回光标。
        Inventory clicked = e.getClickedInventory();
        if (clicked == null) return; // 第67批 NPE 修复

        boolean changed = false;

        ItemStack current = e.getCurrentItem();
        if (current != null && applyStackSize(current)) {
            changed = true;
            // ★ 第86批：创造模式点击槽位 rawSlot 可达 45，而 CraftInventoryPlayer
            //   只有 43 槽（0-42），直接 setItem 抛 AIOOBE 中断整个处理器
            //   （连 cursor 写回都丢失）。必须先做边界守卫。
            int rawSlot = e.getRawSlot();
            if (rawSlot >= 0 && rawSlot < clicked.getSize()) {
                clicked.setItem(rawSlot, current);
            }
        }

        // ★ 续27（2026-11-18）：0信任（stackEnabled=false / 坏JSON停用）时，
        //   对当前/光标物品 unsetData 清除自定义 max_stack_size 组件，彻底交还原版堆叠。
        //   此前 applyStackSize 在 0信任时直接 return false 不写组件、也不清除已有组件，
        //   导致玩家拖出的 14 蛋仍带 max=64 组件，14+2=16 受 64 约束无法合并到 16（原版上限）。
        //   修复：0信任时 unsetData 清除，玩家像原版一样堆叠（16 蛋满格）。
        if (!stackEnabled) {
            if (current != null) {
                try {
                    current.unsetData(io.papermc.paper.datacomponent.DataComponentTypes.MAX_STACK_SIZE);
                    int rawSlot = e.getRawSlot();
                    if (rawSlot >= 0 && rawSlot < clicked.getSize()) {
                        clicked.setItem(rawSlot, current);
                    }
                    changed = true;
                } catch (Exception ignored) {}
            }
            ItemStack cur2 = e.getCursor();
            if (cur2 != null) {
                try {
                    cur2.unsetData(io.papermc.paper.datacomponent.DataComponentTypes.MAX_STACK_SIZE);
                    e.setCursor(cur2);
                    changed = true;
                } catch (Exception ignored) {}
            }
        } else {
            ItemStack cursor = e.getCursor();
            if (cursor != null && applyStackSize(cursor)) {
                changed = true;
                e.setCursor(cursor);
            }
        }

        if (changed) logApplyThrottled(current, e.getCursor());
    }

    /**
     * ★ 第77批修复（#352）：打开背包时预先给所有物品写入 maxStackSize
     *
     * 根因：InventoryClickEvent 在服务端处理点击之后才触发，
     *       即使 LOWEST 优先级也晚了——服务端合并时读的是旧的 maxStackSize=64。
     *       背包里堆叠不上的根因就在这里。
     *
     * 修复：InventoryOpenEvent 在背包打开时、玩家操作之前触发，
     *       此时给背包所有槽位写入正确的 maxStackSize，
     *       后续玩家拖拽/点击时服务端读到的已经是修正后的 maxStackSize。
     *
     * 注意：只处理玩家主背包（CraftInventoryPlayer），不处理箱子等容器
     *       ——容器里的物品在 InventoryClickEvent 里 setItem 已生效（容器返回引用）。
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onInventoryOpen(InventoryOpenEvent e) {
        if (!(e.getPlayer() instanceof Player)) return;
        checkAndReload();
        if (!stackEnabled) return; // ★ 续16-遗留7：开关关闭时不预写

        Inventory inv = e.getInventory();
        // 只处理玩家主背包（玩家自己打开的背包）
        if (!(inv.getHolder() instanceof Player)) return;

        int changed = 0;
        ItemStack[] contents = inv.getContents();
        for (int i = 0; i < contents.length; i++) {
            ItemStack item = contents[i];
            if (item == null || item.getType() == Material.AIR) continue;
            int cfgMax = getMaxStackSize(item.getType());
            if (cfgMax > 0) {
                // 映射有配置 → 正常写目标 max
                if (applyStackSize(item)) { inv.setItem(i, item); changed++; }
            } else if (restoreDefaultStackSize(item)) {
                // ★ 续16-遗留7（修 bug 物品，2026-11-14 二次）：映射未配置但已带自定义组件
                //   → 还原为 64（玩家主动开背包的安全时点），杜绝残留 16/1 等异常组件渲染成未知物品。
                inv.setItem(i, item);
                changed++;
            }
        }

        if (changed > 0) {
            plugin.getLogger().info("[物品堆叠] 打开背包时预写入/还原 " + changed + " 个物品的 maxStackSize");
        }
    }

    /**
     * ★ 第86批修复（#359）：玩家加入时补扫背包。
     *
     * 背景：玩家背包里可能已有上次登出时按旧配置堆好的物品（max 停留在旧值），
     * 直接操作堆叠时读旧 max → 堆叠失败。
     *
     * 修复：加入后立即对主背包应用当前配置的 maxStackSize 并写回。
     * MONITOR 优先级：等其它系统（领地/权限/背包同步等）都处理完再扫，
     * 避免与登录流程抢数据。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        checkAndReload();
        // ★ 续24（0信任模式）：开关关闭/坏JSON停用后，玩家重登仍要补扫炸开已堆叠物品。
        //   旧逻辑 if(!stackEnabled)return 会在停用后跳过 rescan → 已堆叠物(如99铁桶)无法炸开，
        //   玩家手动拆才生效，不符合「指望玩家手动点击不靠谱」的 0 信任口径。
        //   rescanPlayerInventory 内部：cfgMax<=0 时走 restoreDefault+burstItem，开关关也正常执行。
        try {
            rescanPlayerInventory(p, p.getInventory(), "主背包");
        } catch (Exception ex) {
            plugin.getLogger().warning("[物品堆叠] 玩家加入补扫失败: " + ex.getMessage());
        }
    }

    /** 应用堆叠上限时记日志（30秒节流，防刷屏） */
    private long lastApplyLog = 0;
    private void logApplyThrottled(ItemStack... items) {
        long now = System.currentTimeMillis();
        if (now - lastApplyLog < 30000) return;
        lastApplyLog = now;
        StringBuilder sb = new StringBuilder("[物品堆叠] 已应用上限: ");
        for (ItemStack it : items) {
            sb.append(it == null ? "无" : it.getType().name() + "(max=" + it.getMaxStackSize() + ")").append(' ');
        }
        plugin.getLogger().info(sb.toString());
    }

    /**
     * ★ 第89批修复（#362）：创造性面板拖入玩家背包时堆叠到配置上限（2026-11-06）。
     *
     * 背景：生存模式堆叠正常，创造性模式拖动只到 64（原文：煤炭/苹果拖动上限=64）。
     *
     * 根因（vanilla handleSetCreativeModeSlot 26.3 字节码分析，非 26.2）：
     *   事件触发前，客户端用创造性面板物品模板（vanilla max=64）构造
     *   isValidItem = count <= stack.getMaxStackSize()（65 > 64 判死）；
     *   事件后按 Result 分支：
     *     ALLOW   → 强制 isValidItem=true → setByPlayer(事件 cursor)+setRemoteSlot → 服务端管控写入
     *     DEFAULT → 使用前置计算的 isValidItem 决定是否写入
     *     DENY    → 恢复原内容+清光标，不写入
     *   因此：InventoryCreativeEvent + Result.ALLOW 是 vanilla 留给插件的强制写入入口，
     *   服务端可按修正后的 cursor 写入。
     *
     * 处理范围（沿用 vanilla isPlayerInventory 判据）：slotNum 1..45 = 玩家背包槽。
     *   rawSlot=-999（vanilla 传 -999 表示光标槽）→ ALLOW 会让 vanilla 丢出物品，绝不处理；
     *   rawSlot>45（创造性面板格子）→ 不干预，走 vanilla 默认。
     *
     * 仅处理"配置了自定义上限的物品"：
     *   - 面板来源特征：客户端发的 count 等于该 stack 的完整一组（== stack.getMaxStackSize()=64），
     *     vanilla 创造性语义即"取一组"→ 服务端提升到配置上限（99）符合"一组"语义；
     *   - 玩家背包内拖动（count < max，如 40 个）→ 保持原数不凭空添加，仅写入正确上限组件；
     *   - 超过配置上限的 count → 截断到上限。
     *
     * vanilla 前置跳过：目标槽位已有同物品时事件不触发，vanilla 直接按客户端 stack 写；
     * 此时槽位物品已带我们写入的上限组件，客户端合并按新上限计算，天然成立。
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onInventoryCreative(InventoryCreativeEvent e) {
        int slot = e.getRawSlot(); // vanilla slotNum：<1 光标(-999)，1..45 玩家背包槽，>45 面板格子
        if (slot < 1 || slot > 45) return;
        checkAndReload();
        if (!stackEnabled) return; // ★ 续16-遗留7：开关关闭时不提升/截断，交还原版
        ItemStack cur = e.getCursor(); // 客户端发来的 stack
        if (cur == null || cur.getType() == Material.AIR) return;
        int target = getMaxStackSize(cur.getType()); // 未配置返回 -1
        if (target <= 0) return;         // 未配置 → 交给 vanilla 默认逻辑
        target = Math.max(1, Math.min(99, target));
        if (cur.getAmount() > target) {
            // 超过配置上限 → 截断
            cur.setAmount(target);
        } else if (cur.getMaxStackSize() == 64 && cur.getAmount() == 64) {
            // ★ 第91批-问题2：仅当"vanilla 面板特征"（客户端 max==64 且 count==64）时提升。
            //   旧判据 cur.getAmount() >= cur.getMaxStackSize() 过于宽松：
            //   创造模式玩家背包内双击复制一起时，服务端读到的 cursor 也是满组语义，
            //   导致后端把 35 个的一堆也「秒变99」——玩家背包里 2 个分散堆叠，
            //   双击其中一堆后总数翻倍（99+35 的真实场景）。
            //   判据修复：客户端栈必须仍是 vanilla 默认 max=64 且 count=64，
            //   才是「creative 面板拖入一组」语义；背包内已应用过我们写入的
            //   目标上限（max=target）的 stack 一律只截断、不提升。
            cur.setAmount(target);
        }
        applyStackSize(cur); // 写入正确 max 组件
        e.setCursor(cur);
        e.setResult(Event.Result.ALLOW); // vanilla 强制写入入口
    }

    /** 玩家拖拽物品时应用堆叠数量 */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onInventoryDrag(InventoryDragEvent e) {
        if (!(e.getWhoClicked() instanceof Player)) return;
        checkAndReload();
        if (!stackEnabled) return; // ★ 续16-遗留7：开关关闭时不写组件
        // Paper 26.x 移除了 getNewContents()，改用 getNewItems()
        java.util.Map<Integer, ItemStack> newItems = null;
        try {
            newItems = e.getNewItems();
        } catch (Throwable t) {
            try {
                Object v = e.getClass().getMethod("getNewContents").invoke(e);
                if (v instanceof java.util.Map) {
                    @SuppressWarnings("unchecked")
                    java.util.Map<Integer, ItemStack> m = (java.util.Map<Integer, ItemStack>) v;
                    newItems = m;
                }
            } catch (Throwable ignored) {}
        }
        if (newItems == null) return;
        for (ItemStack item : newItems.values()) {
            applyStackSize(item);
        }
    }

    /** 玩家拾取地上物品时应用堆叠数量 */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onItemPickup(EntityPickupItemEvent e) {
        if (!(e.getEntity() instanceof Player)) return;
        checkAndReload();
        if (!stackEnabled) return; // ★ 续16-遗留7：开关关闭时不写组件
        applyStackSize(e.getItem().getItemStack());
    }

    /** 玩家合成物品时应用堆叠数量 */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onCraftItem(CraftItemEvent e) {
        if (!(e.getWhoClicked() instanceof Player)) return;
        checkAndReload();
        if (!stackEnabled) return; // ★ 续16-遗留7：开关关闭时不写组件
        // Paper 26.x: getResult() 返回 Event.Result<ItemStack>，旧版直接返回 ItemStack
        Object resultObj;
        try {
            resultObj = e.getResult();
        } catch (Throwable t) {
            return;
        }
        if (resultObj == null) return;
        ItemStack crafted = null;
        if (resultObj instanceof ItemStack) {
            crafted = (ItemStack) resultObj;
        } else {
            // Event.Result<ItemStack> → 取 .get()
            try {
                Object val = resultObj.getClass().getMethod("get").invoke(resultObj);
                if (val instanceof ItemStack) {
                    crafted = (ItemStack) val;
                }
            } catch (Throwable ignored) {}
        }
        applyStackSize(crafted);
    }

    // ===================== 调试 =====================

    /** 获取当前配置映射（调试用） */
    public Map<Material, Integer> getStackMap() {
        return Collections.unmodifiableMap(stackMap);
    }

    /** 是否已加载 */
    public boolean isLoaded() {
        return loaded;
    }
}

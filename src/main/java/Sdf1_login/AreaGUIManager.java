package Sdf1_login;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 区域防护GUI管理器
 * 提供领地管理的图形界面
 */
public class AreaGUIManager implements Listener {

    private final Main plugin;
    private final AreaProtection areaProtect;

    // 菜单标题
    private static final String T_MAIN = "§6§l区域防护主菜单";
    private static final String T_LAND_LIST = "§6§l我的领地";
    private static final String T_LAND_MANAGE = "§6§l管理领地";
    private static final String T_MEMBER_LIST = "§6§l成员列表";
    private static final String T_VISITOR_PERM = "§6§l访客权限";
    private static final String T_ADD_MEMBER = "§6§l添加成员";
    private static final String T_LAND_SETTINGS = "§6§l领地设置";
    private static final String T_MEMBER_PERM_LIST = "§6§l成员权限列表";
    private static final String T_PLAYER_PERM = "§6§l成员权限";
    private static final String T_EFFECTS_MGMT = "§b§l效果管理";
    private static final String T_EFFECTS_CLEAR = "§b§l单清效果";
    private static final String T_EFFECTS_GIVE = "§b§l增益效果";
    private static final String T_LAND_TRANSFER = "§6§l过户领地";
    private static final String T_CONFISCATE = "§c§l违禁品管理 - ";

    // 每页显示数量
    private static final int PAGE_SIZE = 45;

    // 玩家当前页码
    private final Map<UUID, Integer> landListPages = new HashMap<>();
    private final Map<UUID, Integer> memberListPages = new HashMap<>();
    private final Map<UUID, Integer> visitorPermPages = new HashMap<>();

    // 玩家当前管理的领地
    private final Map<UUID, String> managingLand = new HashMap<>();

    // ★ 玩家当前编辑的per-player目标玩家
    private final Map<UUID, String> playerPermTarget = new HashMap<>();

    // ★ 效果管理待处理输入：UUID → [landName, inputType]
    private final Map<UUID, String[]> pendingEffectInput = new HashMap<>();

    public AreaGUIManager(Main plugin, AreaProtection areaProtect) {
        this.plugin = plugin;
        this.areaProtect = areaProtect;
    }

    /**
     * 打开区域防护主菜单
     */
    // ★ 管理员面板标题
    private static final String T_ADMIN_PANEL = "§6§l管理员配置面板";
    private static final String T_PUBLIC_BUILDING = "§b§l公共建筑传送";

    public void openMainMenu(Player p) {
        Inventory inv = Bukkit.createInventory(null, 54, T_MAIN);

        // ★ 获取圈地工具（位置3）
        inv.setItem(3, createItem(Material.STICK, "§a§l获取圈地工具",
                "§7获取选择区域的木棍工具",
                "",
                "§e点击获取"));

        // 创建领地（位置12）
        inv.setItem(12, createItem(Material.GRASS_BLOCK, "§a§l创建领地",
                "§7在你周围创建一个新的领地",
                "",
                "§e点击开始创建"));

        // 领地列表（位置14）
        inv.setItem(14, createItem(Material.CHEST, "§a§l领地列表",
                "§7列出你的所有领地（含可管理领地）",
                "",
                "§e点击查看"));

        // 权限模板（位置22）
        inv.setItem(22, createItem(Material.PAPER, "§a§l权限模板",
                "§7通过预先设置的权限模板",
                "§7快速设置领地成员的权限",
                "",
                "§e点击管理"));

        // 文档链接（位置40）
        inv.setItem(40, createItem(Material.BOOK, "§a§l文档链接",
                "§7在浏览器中打开插件文档页面",
                "",
                "§e点击查看"));

        // ★ 公共设施传送（位置41）
        inv.setItem(41, createItem(Material.BELL, "§b§l公共设施传送",
                "§7查看公共建筑列表",
                "§7点击传送到公共设施",
                "",
                "§e点击查看"));

        // ★ 管理员面板：只有tag管理员可见（位置4）
        if (areaProtect.isAreaAdmin(p)) {
            inv.setItem(4, createItem(Material.NETHER_STAR, "§c§l管理员面板",
                    "§7调整区域防护全局配置",
                    "§7每平米价格、最大领地数等",
                    "",
                    "§e点击进入"));
        }

        // ★ 切换到CLI模式（位置42）
        inv.setItem(42, createItem(Material.COMMAND_BLOCK, "§b§l切换到CLI模式",
                "§7切换到命令行交互模式",
                "§7权限管理更便捷，支持批量操作",
                "",
                "§e点击切换"));

        // ★ 回声碎片：领地记录查询工具（位置33）
        inv.setItem(33, createItem(Material.ECHO_SHARD, "§b§l回声碎片",
                "§7获取领地记录查询工具",
                "§7手持后右键/左键方块或容器",
                "§7查看该处的破坏/拿取记录",
                "",
                "§e点击获取"));

        // 返回按钮（位置49）
        inv.setItem(49, createItem(Material.ARROW, "§c§l返回主菜单", ""));

        p.openInventory(inv);
    }

    /**
     * 打开领地列表菜单
     */
    public void openLandList(Player p, int page) {
        landListPages.put(p.getUniqueId(), page);
        Inventory inv = Bukkit.createInventory(null, 54, T_LAND_LIST);

        String playerName = p.getName();
        List<AreaProtection.AreaConfig> playerLands = areaProtect.getLandsByOwner(playerName);

        // 也显示玩家有权限管理的领地（管理员领地）
        List<AreaProtection.AreaConfig> allManageableLands = new ArrayList<>(playerLands);

        // ★ Issue 6: 管理员可以看到所有领地
        if (areaProtect.isAreaAdmin(p)) {
            for (AreaProtection.AreaConfig ac : areaProtect.getAllLands().values()) {
                if (!allManageableLands.contains(ac)) {
                    allManageableLands.add(ac);
                }
            }
        }

        int totalPages = (int) Math.ceil((double) allManageableLands.size() / PAGE_SIZE);
        if (totalPages == 0) totalPages = 1;

        int start = page * PAGE_SIZE;
        int end = Math.min(start + PAGE_SIZE, allManageableLands.size());

        for (int i = start; i < end; i++) {
            AreaProtection.AreaConfig land = allManageableLands.get(i);
            int slot = i - start;

            ItemStack landItem = createItem(Material.GRASS_BLOCK, "§a§l" + land.name,
                    "§7所有者: §f" + land.owner,
                    "§7世界: §f" + land.world,
                    "§7坐标: §f(" + land.x1 + "," + land.z1 + ") → (" + land.x2 + "," + land.z2 + ")",
                    "",
                    "§e左键: 管理领地",
                    "§c右键: 删除领地",
                    "§bShift+左键: 传送");

            inv.setItem(slot, landItem);
        }

        // 分页控制
        if (page > 0) {
            inv.setItem(45, createItem(Material.ARROW, "§e§l上一页", "§7点击返回上一页"));
        }
        inv.setItem(49, createItem(Material.PAPER, "§7§l" + (page + 1) + "/" + totalPages, ""));
        if (page < totalPages - 1) {
            inv.setItem(53, createItem(Material.ARROW, "§e§l下一页", "§7点击进入下一页"));
        }

        // 返回按钮（位置48）
        inv.setItem(48, createItem(Material.ARROW, "§c§l返回", ""));

        p.openInventory(inv);
    }

    /**
     * 打开管理领地菜单
     */
    public void openLandManage(Player p, String landName) {
        managingLand.put(p.getUniqueId(), landName);
        Inventory inv = Bukkit.createInventory(null, 54, T_LAND_MANAGE + " - " + landName);

        AreaProtection.AreaConfig land = areaProtect.getLand(landName);
        if (land == null) {
            p.sendMessage("§c领地不存在");
            return;
        }

        // 成员列表（位置11）
        inv.setItem(11, createItem(Material.PLAYER_HEAD, "§a§l成员列表",
                "§7管理领地的成员",
                "",
                "§e点击查看"));

        // 访客权限（位置13）
        inv.setItem(13, createItem(Material.REDSTONE_TORCH, "§a§l访客权限",
                "§7设置访客可以做什么",
                "",
                "§e点击配置"));

        // 领地设置（位置15）
        inv.setItem(15, createItem(Material.REDSTONE, "§a§l领地设置",
                "§7配置领地的基本属性",
                "",
                "§e点击设置"));

        // 效果管理（位置16）
        inv.setItem(16, createItem(Material.BREWING_STAND, "§b§l效果管理",
                "§7配置清除/增益效果",
                "§7单清指定效果 · 全清负面",
                "§e点击管理"));

        // 领地信息（位置22）
        inv.setItem(22, createItem(Material.BOOK, "§e§l领地信息",
                "§7所有者: §f" + land.owner,
                "§7坐标: §f(" + land.x1 + "," + land.z1 + ") → (" + land.x2 + "," + land.z2 + ")",
                "§7高度: §f" + land.yMin + " - " + land.yMax));

        // 传送（位置31）
        inv.setItem(31, createItem(Material.ENDER_PEARL, "§a§l传送到领地", "§7点击传送"));

        // 过户领地（位置32）
        inv.setItem(32, createItem(Material.GOLD_INGOT, "§e§l过户领地",
                "§7将领地所有权转移给他人",
                "§7需要有领地所有者权限"));

        // 领地改名（位置33）
        long[] cd = areaProtect.getRenameCooldown(p);
        String renameLore;
        if (cd != null) {
            long rm = cd[0] / 60;
            long rs = cd[0] % 60;
            renameLore = "§c冷却中（已用" + cd[1] + "/5次）\n§c" + rm + "分" + rs + "秒后解锁";
        } else {
            renameLore = "§7剩余次数: §a" + areaProtect.getRemainingRenames(p) + "/5\n§71小时限5次，自然滚动窗口";
        }
        inv.setItem(33, createItem(Material.NAME_TAG, "§e§l领地改名",
                renameLore, "", "§e点击输入新名字"));

        // 违禁品管理（位置34，2026-10-11）
        inv.setItem(34, createItem(Material.BARRIER, "§c§l违禁品管理",
                "§7配置访客禁止携带的物品",
                "§7进入回收 · 退出按设置归还",
                "§7累计没收: §f" + land.confiscateCount + " §7次",
                "§7退出归还: " + (land.returnOnLeave ? "§a开启" : "§c关闭"),
                "",
                "§e点击管理"));

        // 返回按钮（位置48）
        inv.setItem(48, createItem(Material.ARROW, "§c§l返回领地列表", ""));

        p.openInventory(inv);
    }

    /**
     * 打开成员列表菜单
     */
    public void openMemberList(Player p, String landName, int page) {
        managingLand.put(p.getUniqueId(), landName);
        memberListPages.put(p.getUniqueId(), page);
        Inventory inv = Bukkit.createInventory(null, 54, T_MEMBER_LIST + " - " + landName);

        Set<String> members = areaProtect.getLandMembers(landName);
        List<String> memberList = new ArrayList<>(members);

        int totalPages = (int) Math.ceil((double) memberList.size() / PAGE_SIZE);
        if (totalPages == 0) totalPages = 1;

        int start = page * PAGE_SIZE;
        int end = Math.min(start + PAGE_SIZE, memberList.size());

        for (int i = start; i < end; i++) {
            String member = memberList.get(i);
            int slot = i - start;

            ItemStack memberItem = createItem(Material.PLAYER_HEAD, "§a§l" + member,
                    "§7左键: 编辑权限",
                    "§7右键: 移除成员");
            SkullMeta skull = (SkullMeta) memberItem.getItemMeta();
            if (skull != null) {
                skull.setOwningPlayer(Bukkit.getOfflinePlayer(member));
                memberItem.setItemMeta(skull);
            }

            inv.setItem(slot, memberItem);
        }

        // 添加成员按钮（位置45）
        inv.setItem(45, createItem(Material.EMERALD, "§a§l添加成员", "§7点击添加新成员"));

        // 分页控制
        if (page > 0) {
            inv.setItem(46, createItem(Material.ARROW, "§e§l上一页", "§7点击返回上一页"));
        }
        inv.setItem(49, createItem(Material.PAPER, "§7§l" + (page + 1) + "/" + totalPages, ""));
        if (page < totalPages - 1) {
            inv.setItem(53, createItem(Material.ARROW, "§e§l下一页", "§7点击进入下一页"));
        }

        // 返回按钮（位置48）
        inv.setItem(48, createItem(Material.ARROW, "§c§l返回管理领地", ""));

        p.openInventory(inv);
    }

    /**
     * 打开访客权限菜单
     */
    public void openVisitorPerm(Player p, String landName, int page) {
        managingLand.put(p.getUniqueId(), landName);
        visitorPermPages.put(p.getUniqueId(), page);
        Inventory inv = Bukkit.createInventory(null, 54, T_VISITOR_PERM + " - " + landName);

        AreaProtection.AreaConfig land = areaProtect.getLand(landName);
        if (land == null) {
            p.sendMessage("§c领地不存在");
            return;
        }

        // 权限列表（分页显示）
        List<PermEntry> perms = getPermEntries(land);

        int totalPages = (int) Math.ceil((double) perms.size() / PAGE_SIZE);
        if (totalPages == 0) totalPages = 1;

        int start = page * PAGE_SIZE;
        int end = Math.min(start + PAGE_SIZE, perms.size());

        for (int i = start; i < end; i++) {
            PermEntry perm = perms.get(i);
            int slot = i - start;

            Material mat = perm.enabled ? Material.LIME_DYE : Material.GRAY_DYE;
            String status = perm.enabled ? "§a✔ 已启用" : "§c✘ 已禁用";

            inv.setItem(slot, createItem(mat, "§e§l" + perm.name,
                    status,
                    "",
                    "§e点击切换状态"));
        }

        // 分页控制
        if (page > 0) {
            inv.setItem(45, createItem(Material.ARROW, "§e§l上一页", "§7点击返回上一页"));
        }
        inv.setItem(49, createItem(Material.PAPER, "§7§l" + (page + 1) + "/" + totalPages, ""));
        if (page < totalPages - 1) {
            inv.setItem(53, createItem(Material.ARROW, "§e§l下一页", "§7点击进入下一页"));
        }

        // 返回按钮（位置48）
        inv.setItem(48, createItem(Material.ARROW, "§c§l返回管理领地", ""));

        p.openInventory(inv);
    }

    /**
     * 打开成员权限列表（per-player权限编辑入口）
     */
    public void openMemberPermList(Player p, String landName) {
        managingLand.put(p.getUniqueId(), landName);
        Inventory inv = Bukkit.createInventory(null, 54, T_MEMBER_PERM_LIST + " - " + landName);

        AreaProtection.AreaConfig land = areaProtect.getLand(landName);
        if (land == null) {
            p.sendMessage("§c领地不存在");
            return;
        }

        // 获取成员列表
        Set<String> members = areaProtect.getLandMembers(landName);
        List<String> memberList = new ArrayList<>(members);

        int slot = 0;
        for (String member : memberList) {
            if (slot >= 45) break;

            boolean isOwner = AreaProtection.samePlayer(member, land.owner);
            String roleTag = isOwner ? " §c[所有者]" : "";

            // 检查是否有自定义权限
            int landId = areaProtect.getLandIdFromDb(landName);
            String permJson = "";
            if (landId > 0) {
                permJson = areaProtect.getPlayerPermJson(landId, member);
            }
            boolean hasCustom = permJson != null && !permJson.isEmpty();
            String customTag = hasCustom ? " §e[自定义]" : "";

            ItemStack playerItem = createItem(Material.PLAYER_HEAD,
                    "§a§l" + member + roleTag + customTag,
                    "§7左键编辑该成员的独立权限",
                    "",
                    "§e点击编辑");
            SkullMeta skull = (SkullMeta) playerItem.getItemMeta();
            if (skull != null) {
                try {
                    Player target = Bukkit.getPlayer(member);
                    if (target != null) skull.setOwningPlayer(target);
                } catch (Exception ignored) {}
                playerItem.setItemMeta(skull);
            }

            inv.setItem(slot, playerItem);
            slot++;
        }

        // 返回按钮（位置48）
        inv.setItem(48, createItem(Material.ARROW, "§c§l返回管理领地", ""));

        p.openInventory(inv);
    }

    /**
     * 打开某个成员的独立权限编辑页面
     */
    public void openPlayerPerm(Player p, String landName, String targetPlayer) {
        managingLand.put(p.getUniqueId(), landName);
        // 用 playerPermTarget 保存目标玩家
        playerPermTarget.put(p.getUniqueId(), targetPlayer);
        Inventory inv = Bukkit.createInventory(null, 54, T_PLAYER_PERM + " - " + targetPlayer);

        AreaProtection.AreaConfig land = areaProtect.getLand(landName);
        if (land == null) {
            p.sendMessage("§c领地不存在");
            return;
        }

        int landId = areaProtect.getLandIdFromDb(landName);
        if (landId <= 0) {
            p.sendMessage("§c领地数据库ID获取失败");
            return;
        }

        // 获取per-player权限
        Map<String, Boolean> playerPerms = areaProtect.getPlayerPermMap(landId, targetPlayer);
        int slot = 0;

        // ★ 权限检查：只有所有者、全局tag管理员、或领地管理员能编辑成员权限
        boolean isOwner = AreaProtection.samePlayer(p.getName(), land.owner);
        boolean isGlobalAdmin = areaProtect.isAreaAdmin(p);

        // ★ 管理员状态检测（领地级管理员，非全局tag）
        boolean isAdmin = areaProtect.isLandAdmin(landName, targetPlayer);

        // ★ 管理员提示：非领地主且非全局tag管理员操作管理员时简化显示
        if (isAdmin && !isOwner && !isGlobalAdmin) {
            inv.setItem(22, createItem(Material.GOLD_BLOCK, "§6§l管理员权限",
                    "§7该玩家是此领地管理员，自动获得所有权限",
                    "§7点击切换管理员身份"));
            // 管理员只保留发光效果权限控制
            boolean glowingDefault = !land.denyGlowing;
            boolean glowingOverride = playerPerms.containsKey("denyGlowing") ? playerPerms.get("denyGlowing") : glowingDefault;
            boolean glowingAllowed = !glowingOverride;
            Material glowingMat = glowingAllowed ? Material.LIME_DYE : Material.GRAY_DYE;
            String glowingStatus = glowingAllowed ? "§a✔ 允许" : "§c✘ 禁止";
            String glowingOverrideTag = playerPerms.containsKey("denyGlowing") ? " §e★自定义" : " §7[默认]";
            inv.setItem(0, createItem(glowingMat,
                    "§e§l玩家发光" + glowingOverrideTag,
                    glowingStatus,
                    "",
                    "§e点击切换"));
            // 跳过权限列表循环
            slot = 45;
        }

        // 权限列表
        String[][] permDefs = {
                {"移动", "denyMove"}, {"放置方块", "denyBlockPlace"}, {"破坏方块", "denyBlockBreak"},
                {"生物蛋", "denySpawnEgg"}, {"涂蜡/刮蜡", "denyWax"}, {"液体使用", "denyLiquidUse"},
                {"实体交互", "denyEntityInteract"},
                {"容器管理", "denyContainer"}, {"玩家对战", "denyPVP"}, {"骑乘坐具", "denyMount"}, {"投掷末影珍珠", "denyEnderPearl"},
                {"投掷物", "denyThrownProjectiles"}, {"禁止袭击", "denyRaid"}, {"弓箭射击", "denyBow"},
                {"药水效果", "denyPotion"}, {"点燃", "denyFire"}, {"火焰蔓延", "denyFireSpread"},
                {"允许拾取", "allowPickup"}, {"允许丢弃", "allowDrop"}, {"爆炸", "denyExplosion"},
                {"摔落伤害", "denyFallDamage"}, {"饥饿", "denyHunger"}, {"所有伤害", "denyAllDamage"},
                {"所有效果", "denyAllEffects"}, {"禁止展示框", "denyItemFrame"}, {"红石电路", "denyRedstoneInteraction"},
                {"门禁交互", "denyDoorInteraction"}, {"音频", "denyNoteblockJukebox"}, {"拴绳使用", "denyLead"},
                {"农作物收获", "denyCropHarvest"}, {"剪切羊毛", "denyWoolShear"}, {"投喂动物", "denyAnimalFeeding"},
                {"攻击生物", "denyMobAttack"},
                {"禁止编辑告示牌", "denySignEdit"},
                {"玩家发光", "denyGlowing"}, {"传送", "allowTeleport"}, {"和平模式", "peaceMode"},
                {"耕地破坏", "denyFarmlandTrample"}, {"末影人行为", "denyEnderTeleport"},
                {"村民交易", "denyVillagerTrade"},
                {"耕地(锄)", "denyHoeFarmland"}, {"压地(铲)", "denyShovelPath"}, {"去皮(斧)", "denyAxeStrip"}
        };

        for (String[] def : permDefs) {
            if (slot >= 45) break;
            String name = def[0];
            String field = def[1];

            boolean landDefault = getLandDefaultVal(land, field);
            boolean isOverridden = playerPerms.containsKey(field);
            boolean effective = isOverridden ? playerPerms.get(field) : landDefault;

            // ★ denyRaid/denyFire/denyCropHarvest 动态名称
            if (field.equals("denyRaid")) {
                name = landDefault ? "禁止袭击" : "启用袭击";
            }
            if (field.equals("denyFire")) {
                name = landDefault ? "禁止点燃" : "启用点燃";
            }
            if (field.equals("denyCropHarvest")) {
                name = landDefault ? "禁用农作物收获" : "启用农作物收获";
            }
            if (field.equals("denyAnimalFeeding")) {
                name = landDefault ? "禁止投喂" : "允许投喂动物";
            }
            if (field.equals("denyMobAttack")) {
                name = landDefault ? "禁止攻击生物" : "允许攻击生物";
            }
            if (field.equals("denySignEdit")) {
                name = landDefault ? "禁止编辑告示牌" : "允许编辑告示牌";
            }
            if (field.equals("denyFarmlandTrample")) {
                name = landDefault ? "禁用耕地破坏" : "启用耕地破坏";
            }
            if (field.equals("denyEnderTeleport")) {
                name = landDefault ? "禁用末影人行为" : "启用末影人行为";
            }
            if (field.equals("denyItemFrame")) {
                name = landDefault ? "禁止交互展示框" : "允许交互展示框";
            }
            if (field.equals("denyVillagerTrade")) {
                name = landDefault ? "禁止村民交易" : "允许村民交易";
            }
            // ★ 2026-12-02 耕地/压地/去皮动态显示名称
            if (field.equals("denyHoeFarmland")) {
                name = landDefault ? "禁止耕地(锄)" : "允许耕地(锄)";
            }
            if (field.equals("denyShovelPath")) {
                name = landDefault ? "禁止压地(铲)" : "允许压地(铲)";
            }
            if (field.equals("denyAxeStrip")) {
                name = landDefault ? "禁止去皮(斧)" : "允许去皮(斧)";
            }
            // ★ denyDoorInteraction显示名称（2026-10-10 按启停状态动态显示）
            if (field.equals("denyDoorInteraction")) {
                name = landDefault ? "禁止门禁交互" : "允许门禁交互";
            }

            // ★ 对于 allowPickup/allowDrop，enabled=true 表示"允许操作"（即 allow=true）
            // 其他权限，enabled = true 表示"允许操作"（即 deny=false）
            boolean allowed;
            if (field.equals("allowPickup") || field.equals("allowDrop")) {
                allowed = effective;
            } else {
                allowed = !effective;
            }
            Material mat = allowed ? Material.LIME_DYE : Material.GRAY_DYE;
            String status = allowed ? "§a✔ 允许" : "§c✘ 禁止";
            String overrideTag = isOverridden ? " §e★自定义" : " §7[默认]";

            inv.setItem(slot, createItem(mat,
                    "§e§l" + name + overrideTag,
                    status,
                    "",
                    "§e点击切换"));
            slot++;
        }

        // 清除所有自定义权限按钮（位置48）
        inv.setItem(48, createItem(Material.BARRIER, "§c§l清除所有自定义",
                "§7恢复为领地默认权限"));

        // 返回按钮（位置49）
        inv.setItem(49, createItem(Material.ARROW, "§a§l返回成员列表", ""));

        // ★ 管理员按钮（位置47）：显示当前管理员状态
        Material adminMat = isAdmin ? Material.GOLD_BLOCK : Material.IRON_BLOCK;
        String adminStatus = isAdmin ? "§a✔ 管理员" : "§c✘ 普通成员";
        inv.setItem(47, createItem(adminMat, "§6§l管理员权限",
                "§7当前状态: " + adminStatus,
                "",
                "§7管理员自动拥有所有权限",
                "§7使用命令设置: §e/protect setadmin <玩家>",
                "§7使用命令移除: §e/protect unsetadmin <玩家>"));

        p.openInventory(inv);
    }

    /**
     * 获取领地默认deny值（按字段名）
     */
    private boolean getLandDefaultVal(AreaProtection.AreaConfig land, String field) {
        switch (field) {
            case "denyMove": return land.denyMove;
            case "denyBlockPlace": return land.denyBlockPlace;
            case "denyBlockBreak": return land.denyBlockBreak;
            case "denySpawnEgg": return land.denySpawnEgg;
            case "denyWax": return land.denyWax;
            case "denyLiquidUse": return land.denyLiquidUse;
            case "denyMobAttack": return land.denyMobAttack;
            case "denyFarmlandTrample": return land.denyFarmlandTrample;
            case "denyEnderTeleport": return land.denyEnderTeleport;
            case "denyEntityInteract": return land.denyEntityInteract;
            case "denyContainer": return land.denyContainer;
            case "denyPVP": return land.denyPVP;
            case "denyMount": return land.denyMount;
            case "denyEnderPearl": return land.denyEnderPearl;
            case "denyThrownProjectiles": return land.denyThrownProjectiles;
            case "denyRaid": return land.denyRaid;
            case "denyBow": return land.denyBow;
            case "denyPotion": return land.denyPotion;
            case "denyFire": return land.denyFire;
            case "denyFireSpread": return land.denyFireSpread;
            case "allowPickup": return land.allowPickup;
            case "allowDrop": return land.allowDrop;
            case "denyExplosion": return land.denyExplosion;
            case "denyFallDamage": return land.denyFallDamage;
            case "denyHunger": return land.denyHunger;
            case "denyAllDamage": return land.denyAllDamage;
            case "denyAllEffects": return land.denyAllEffects;
            case "denyItemFrame": return land.denyItemFrame;
            case "denyRedstoneInteraction": return land.denyRedstoneInteraction;
            case "denyDoorInteraction": return land.denyDoorInteraction;
            case "denyNoteblockJukebox": return land.denyNoteblockJukebox;
            case "denyLead": return land.denyLead;
            case "denyCropHarvest": return land.denyCropHarvest;
            case "denyWoolShear": return land.denyWoolShear;
            case "denyAnimalFeeding": return land.denyAnimalFeeding;
            case "denyGlowing": return land.denyGlowing;
            case "denySignEdit": return land.denySignEdit;
            case "denyVillagerTrade": return land.denyVillagerTrade;
            case "denyHoeFarmland": return land.denyHoeFarmland;
            case "denyShovelPath": return land.denyShovelPath;
            case "denyAxeStrip": return land.denyAxeStrip;
            case "peaceMode": return land.peaceMode;
            default: return false;
        }
    }

    /**
     * 打开添加成员菜单 - 显示在线玩家 + 自定义输入
     */
    public void openAddMember(Player p, String landName) {
        managingLand.put(p.getUniqueId(), landName);
        Inventory inv = Bukkit.createInventory(null, 54, T_ADD_MEMBER + " - " + landName);

        // 显示在线玩家（排除自身和领地主人）
        List<Player> onlinePlayers = new ArrayList<>(Bukkit.getOnlinePlayers());
        Set<String> existingMembers = areaProtect.getLandMembers(landName);
        AreaProtection.AreaConfig land = areaProtect.getLand(landName);
        String ownerName = land != null ? land.owner : "";

        int slot = 0;
        for (Player target : onlinePlayers) {
            if (slot >= 45) break;
            if (target.getUniqueId().equals(p.getUniqueId())) continue; // ★ 排除自身
            if (AreaProtection.samePlayer(target.getName(), ownerName)) continue; // ★ 排除领地主人
            if (existingMembers.contains(target.getName())) continue;

            ItemStack playerItem = createItem(Material.PLAYER_HEAD, "§a§l" + target.getName(),
                    "§7点击添加该玩家");
            SkullMeta skull = (SkullMeta) playerItem.getItemMeta();
            if (skull != null) {
                skull.setOwningPlayer(target);
                playerItem.setItemMeta(skull);
            }

            inv.setItem(slot, playerItem);
            slot++;
        }

        // 自定义输入成员（位置45）
        inv.setItem(45, createItem(Material.PAPER, "§e§l自定义输入成员",
                "§7点击后在聊天栏输入玩家名",
                "§7将添加到该领地"));

        // 返回按钮（位置48）
        inv.setItem(48, createItem(Material.ARROW, "§c§l返回成员列表", ""));

        p.openInventory(inv);
    }

    /**
     * 获取权限条目列表
     */
    private List<PermEntry> getPermEntries(AreaProtection.AreaConfig land) {
        List<PermEntry> perms = new ArrayList<>();
        perms.add(new PermEntry("移动", !land.denyMove));
        perms.add(new PermEntry("放置方块", !land.denyBlockPlace));
        perms.add(new PermEntry("破坏方块", !land.denyBlockBreak));
        perms.add(new PermEntry("生物蛋", !land.denySpawnEgg));
        perms.add(new PermEntry("涂蜡/刮蜡", !land.denyWax));
        perms.add(new PermEntry("液体使用", !land.denyLiquidUse));
        perms.add(new PermEntry("实体交互(船/矿车/盔甲架/展示框)", !land.denyEntityInteract));
        perms.add(new PermEntry("容器管理", !land.denyContainer));
        perms.add(new PermEntry("玩家对战", !land.denyPVP));
        perms.add(new PermEntry("骑乘坐具", !land.denyMount));
        perms.add(new PermEntry("投掷末影珍珠", !land.denyEnderPearl));
        perms.add(new PermEntry("投掷物(三叉戟/雪球/风蛋)", !land.denyThrownProjectiles));
        perms.add(new PermEntry(land.denyRaid ? "禁止袭击" : "启用袭击", !land.denyRaid));
        perms.add(new PermEntry("弓箭射击", !land.denyBow));
        perms.add(new PermEntry("药水效果", !land.denyPotion));
        perms.add(new PermEntry(land.denyFire ? "禁止点燃" : "启用点燃", !land.denyFire));
        perms.add(new PermEntry("火焰蔓延", !land.denyFireSpread));
        perms.add(new PermEntry("允许拾取", land.allowPickup));
        perms.add(new PermEntry("允许丢弃", land.allowDrop));
        perms.add(new PermEntry("爆炸", !land.denyExplosion));
        perms.add(new PermEntry("摔落伤害", !land.denyFallDamage));
        perms.add(new PermEntry("饥饿", !land.denyHunger));
        perms.add(new PermEntry("所有伤害", !land.denyAllDamage));
        perms.add(new PermEntry("所有效果", !land.denyAllEffects));
        // ★ 2026-10-10 文案动态化：按启停状态显示"允许/禁止交互展示框"
        perms.add(new PermEntry(land.denyItemFrame ? "禁止交互展示框" : "允许交互展示框", !land.denyItemFrame));
        perms.add(new PermEntry("红石电路(按钮/压力板/中继器/比较器)", !land.denyRedstoneInteraction));
        // ★ 2026-10-10 文案动态化：按启停状态显示"允许/禁止门禁交互"
        perms.add(new PermEntry(land.denyDoorInteraction ? "禁止门禁交互(门/栅栏门)" : "允许门禁交互(门/栅栏门)", !land.denyDoorInteraction));
        perms.add(new PermEntry("音频(音符盒/唱片机)", !land.denyNoteblockJukebox));
        perms.add(new PermEntry("拴绳使用", !land.denyLead));
        perms.add(new PermEntry(land.denyCropHarvest ? "禁用农作物收获" : "启用农作物收获", !land.denyCropHarvest));
        perms.add(new PermEntry("剪切羊毛/生物", !land.denyWoolShear));
        perms.add(new PermEntry(land.denyAnimalFeeding ? "禁止投喂" : "允许投喂动物", !land.denyAnimalFeeding));
        perms.add(new PermEntry(land.denyMobAttack ? "禁止攻击生物" : "允许攻击生物", !land.denyMobAttack));
        perms.add(new PermEntry(land.denyVillagerTrade ? "禁止村民交易" : "允许村民交易", !land.denyVillagerTrade));
        perms.add(new PermEntry(land.denySignEdit ? "禁止编辑告示牌" : "允许编辑告示牌", !land.denySignEdit));
        // ★ 2026-12-02：耕地/压地/去皮（持盾锄/铲/斧交互权限，默认禁止访客）
        perms.add(new PermEntry(land.denyHoeFarmland ? "禁止耕地(锄)" : "允许耕地(锄)", !land.denyHoeFarmland));
        perms.add(new PermEntry(land.denyShovelPath ? "禁止压地(铲)" : "允许压地(铲)", !land.denyShovelPath));
        perms.add(new PermEntry(land.denyAxeStrip ? "禁止去皮(斧)" : "允许去皮(斧)", !land.denyAxeStrip));
        perms.add(new PermEntry("玩家发光", !land.denyGlowing));
        perms.add(new PermEntry(land.denyFarmlandTrample ? "禁用耕地破坏" : "启用耕地破坏", !land.denyFarmlandTrample));
        perms.add(new PermEntry(land.denyEnderTeleport ? "禁用末影人行为" : "启用末影人行为", !land.denyEnderTeleport));
        perms.add(new PermEntry("传送", land.allowVisitorTeleport));
        perms.add(new PermEntry("和平模式", land.peaceMode));
        perms.add(new PermEntry("公共建筑设施", land.isPublicBuilding));
        return perms;
    }

    /**
     * 权限条目内部类
     */
    static class PermEntry {
        String name;
        boolean enabled;

        PermEntry(String name, boolean enabled) {
            this.name = name;
            this.enabled = enabled;
        }
    }

    /**
     * 切换权限状态
     */
    private void togglePerm(AreaProtection.AreaConfig land, String permName) {
        switch (permName) {
            case "移动": land.denyMove = !land.denyMove; break;
            case "放置方块": land.denyBlockPlace = !land.denyBlockPlace; break;
            case "破坏方块": land.denyBlockBreak = !land.denyBlockBreak; break;
            case "生物蛋": land.denySpawnEgg = !land.denySpawnEgg; break;
            case "涂蜡/刮蜡": land.denyWax = !land.denyWax; break;
            case "液体使用": land.denyLiquidUse = !land.denyLiquidUse; break;
            case "实体交互(船/矿车/盔甲架/展示框)": land.denyEntityInteract = !land.denyEntityInteract; break;
            case "容器管理": land.denyContainer = !land.denyContainer; break;
            case "玩家对战": land.denyPVP = !land.denyPVP; break;
            case "骑乘坐具": land.denyMount = !land.denyMount; break;
            case "投掷末影珍珠": land.denyEnderPearl = !land.denyEnderPearl; break;
            case "投掷物(三叉戟/雪球/风蛋)": land.denyThrownProjectiles = !land.denyThrownProjectiles; break;
            case "禁止袭击": land.denyRaid = !land.denyRaid; break;
            case "启用袭击": land.denyRaid = !land.denyRaid; break;
            case "弓箭射击": land.denyBow = !land.denyBow; break;
            case "药水效果": land.denyPotion = !land.denyPotion; break;
            case "点燃": land.denyFire = !land.denyFire; break;
            case "禁止点燃": land.denyFire = !land.denyFire; break;
            case "启用点燃": land.denyFire = !land.denyFire; break;
            case "火焰蔓延": land.denyFireSpread = !land.denyFireSpread; break;
            case "允许拾取": land.allowPickup = !land.allowPickup; break;
            case "允许丢弃": land.allowDrop = !land.allowDrop; break;
            case "爆炸": land.denyExplosion = !land.denyExplosion; break;
            case "摔落伤害": land.denyFallDamage = !land.denyFallDamage; break;
            case "饥饿": land.denyHunger = !land.denyHunger; break;
            case "所有伤害": land.denyAllDamage = !land.denyAllDamage; break;
            case "所有效果": land.denyAllEffects = !land.denyAllEffects; break;
            case "禁止展示框": case "允许交互展示框": case "禁止交互展示框": land.denyItemFrame = !land.denyItemFrame; break;
            case "红石电路(按钮/压力板/中继器/比较器)": land.denyRedstoneInteraction = !land.denyRedstoneInteraction; break;
            case "门禁交互(门/栅栏门)": case "禁止门禁交互(门/栅栏门)": case "允许门禁交互(门/栅栏门)": land.denyDoorInteraction = !land.denyDoorInteraction; break;
            case "音频(音符盒/唱片机)": land.denyNoteblockJukebox = !land.denyNoteblockJukebox; break;
            case "拴绳使用": land.denyLead = !land.denyLead; break;
            case "农作物收获": land.denyCropHarvest = !land.denyCropHarvest; break;
            case "禁用农作物收获": land.denyCropHarvest = !land.denyCropHarvest; break;
            case "启用农作物收获": land.denyCropHarvest = !land.denyCropHarvest; break;
            case "剪切羊毛/生物": land.denyWoolShear = !land.denyWoolShear; break;
            case "禁止投喂": case "允许投喂动物": land.denyAnimalFeeding = !land.denyAnimalFeeding; break;
            case "禁止攻击生物": case "允许攻击生物": land.denyMobAttack = !land.denyMobAttack; break;
            case "禁止村民交易": case "允许村民交易": land.denyVillagerTrade = !land.denyVillagerTrade; break;
            case "禁止耕地(锄)": case "允许耕地(锄)": land.denyHoeFarmland = !land.denyHoeFarmland; break;
            case "禁止压地(铲)": case "允许压地(铲)": land.denyShovelPath = !land.denyShovelPath; break;
            case "禁止去皮(斧)": case "允许去皮(斧)": land.denyAxeStrip = !land.denyAxeStrip; break;
            case "禁止编辑告示牌": case "允许编辑告示牌": land.denySignEdit = !land.denySignEdit; break;
            case "玩家发光": land.denyGlowing = !land.denyGlowing; break;
            case "禁用耕地破坏": case "启用耕地破坏": land.denyFarmlandTrample = !land.denyFarmlandTrample; break;
            case "禁用末影人行为": case "启用末影人行为": land.denyEnderTeleport = !land.denyEnderTeleport; break;
            case "传送": land.allowVisitorTeleport = !land.allowVisitorTeleport; break;
            case "和平模式": land.peaceMode = !land.peaceMode; break;
            case "公共建筑设施": land.isPublicBuilding = !land.isPublicBuilding; break;
        }
        areaProtect.saveAreaToDb(land);
    }

    /**
     * 创建物品
     */
    private ItemStack createItem(Material mat, String name, String... lore) {
        ItemStack item = new ItemStack(mat);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(name);
            if (lore.length > 0) {
                meta.setLore(Arrays.asList(lore));
            }
            item.setItemMeta(meta);
        }
        return item;
    }

    /**
     * mkItem: 从GUIManager继承的辅助方法
     */
    private ItemStack mkItem(Material mat, String name, String... lore) {
        return createItem(mat, name, lore);
    }

    /**
     * fillBg: 填充背景玻璃
     */
    private void fillBg(Inventory inv) {
        ItemStack glass = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta gm = glass.getItemMeta();
        if (gm != null) {
            gm.setDisplayName(" ");
            glass.setItemMeta(gm);
        }
        for (int i = 0; i < inv.getSize(); i++) {
            if (inv.getItem(i) == null) {
                inv.setItem(i, glass);
            }
        }
    }

    /**
     * closeInventorySilently
     */
    private void closeInventorySilently(Player p) {
        p.closeInventory();
    }

    /**
     * 安全传送位置搜索：优先中心点，然后随机40次寻找头顶≥2空气+脚下非实体方块+在领地范围内
     */
    private Location findSafeLocation(World w, int cx, int cz, int yMin, int yMax) {
        // 先检查中心点
        for (int y = Math.min(yMax, w.getMaxHeight()); y >= Math.max(yMin, w.getMinHeight()); y--) {
            org.bukkit.block.Block foot = w.getBlockAt(cx, y, cz);
            if (!foot.getType().isSolid()) continue;
            if (w.getBlockAt(cx, y + 1, cz).getType().isSolid()) continue;
            if (w.getBlockAt(cx, y + 2, cz).getType().isSolid()) continue;
            return new Location(w, cx + 0.5, y + 1, cz + 0.5);
        }
        // 随机40次
        java.util.Random rng = new java.util.Random();
        int x1 = Math.min(cx - 5, cx + 5), x2 = Math.max(cx - 5, cx + 5);
        int z1 = Math.min(cz - 5, cz + 5), z2 = Math.max(cz - 5, cz + 5);
        for (int i = 0; i < 40; i++) {
            int rx = x1 + rng.nextInt(Math.max(1, x2 - x1 + 1));
            int rz = z1 + rng.nextInt(Math.max(1, z2 - z1 + 1));
            for (int y = Math.min(yMax, w.getMaxHeight()); y >= Math.max(yMin, w.getMinHeight()); y--) {
                org.bukkit.block.Block foot = w.getBlockAt(rx, y, rz);
                if (!foot.getType().isSolid()) continue;
                if (w.getBlockAt(rx, y + 1, rz).getType().isSolid()) continue;
                if (w.getBlockAt(rx, y + 2, rz).getType().isSolid()) continue;
                return new Location(w, rx + 0.5, y + 1, rz + 0.5);
            }
        }
        return null; // 找不到安全位置
    }

    /**
     * 处理菜单点击事件
     */
    @EventHandler
    public void onInvClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player)) return;
        Player p = (Player) event.getWhoClicked();
        String title = event.getView().getTitle();
        int raw = event.getRawSlot();

        // 区域防护主菜单
        if (T_MAIN.equals(title)) {
            event.setCancelled(true);
            if (raw == 3) {
                // ★ 获取圈地工具
                p.closeInventory();
                giveWandTool(p);
            } else if (raw == 12) {
                // ★ 创建领地 - 无选点则快速创建（自身3×3），有选点则给工具
                p.closeInventory();
                boolean hasPos = areaProtect.hasPos1(p.getUniqueId()) && areaProtect.hasPos2(p.getUniqueId());
                if (hasPos) {
                    p.performCommand("protect 工具");
                } else {
                    // 快速创建：以自身为中心3×3
                    areaProtect.quickCreateLand(p);
                }
            } else if (raw == 14) {
                openLandList(p, 0);
            } else if (raw == 22) {
                p.closeInventory();
                p.sendMessage("§7权限模板功能开发中...");
            } else if (raw == 40) {
                p.closeInventory();
                p.sendMessage("§a文档链接: https://wiki.ypshidifu.cn");
            } else if (raw == 4 && areaProtect.isAreaAdmin(p)) {
                // ★ 管理员面板
                openAdminPanel(p);
            } else if (raw == 42) {
                // ★ 切换到CLI模式
                p.closeInventory();
                try {
                    plugin.getDb().setUiMode(p.getName(), 1);
                } catch (Exception ignored) {}
                if (plugin.areaCLIManager != null) {
                    plugin.areaCLIManager.showMainMenu(p);
                } else {
                    p.sendMessage("§cCLI管理器未初始化");
                }
            } else if (raw == 41) {
                // ★ 公共设施传送 - 打开GUI直接传送
                event.setCancelled(true);
                openPublicBuildingList(p);
            } else if (raw == 49) {
                plugin.getGui().openMain(p);
            } else if (raw == 33) {
                // ★ 回声碎片：发放领地记录查询工具
                p.closeInventory();
                plugin.landRecordManager.giveEchoShard(p);
            }
            return;
        }

        // 领地列表
        if (T_LAND_LIST.equals(title)) {
            event.setCancelled(true);
            if (raw < 0 || raw >= 54) return;

            // ★ 获取可管理领地列表（和openLandList一致，包含管理员可见领地）
            String playerName = p.getName();
            List<AreaProtection.AreaConfig> allManageableLands = new ArrayList<>(areaProtect.getLandsByOwner(playerName));
            if (areaProtect.isAreaAdmin(p)) {
                for (AreaProtection.AreaConfig ac : areaProtect.getAllLands().values()) {
                    if (!allManageableLands.contains(ac)) {
                        allManageableLands.add(ac);
                    }
                }
            }

            int page = landListPages.getOrDefault(p.getUniqueId(), 0);
            int start = page * PAGE_SIZE;
            int end = Math.min(start + PAGE_SIZE, allManageableLands.size());

            if (raw >= 0 && raw < (end - start)) {
                // 点击领地
                AreaProtection.AreaConfig land = allManageableLands.get(start + raw);
                if (event.isLeftClick() && !event.isShiftClick()) {
                    openLandManage(p, land.name);
                } else if (event.isRightClick()) {
                    // ★ 删除领地：走延迟确认流程
                    p.closeInventory();
                    p.performCommand("protect 删除 " + land.name);
                } else if (event.isShiftClick() && event.isLeftClick()) {
                    // 传送 - 优先传送点，否则安全搜索中心
                    p.closeInventory();
                    if (land.warpWorld != null && !land.warpWorld.isEmpty()) {
                        World ww = Bukkit.getWorld(land.warpWorld);
                        if (ww != null) {
                            p.teleport(new Location(ww, land.warpX, land.warpY, land.warpZ, land.warpYaw, land.warpPitch));
                        }
                    } else {
                        int cx = (Math.min(land.x1, land.x2) + Math.max(land.x1, land.x2)) / 2;
                        int cz = (Math.min(land.z1, land.z2) + Math.max(land.z1, land.z2)) / 2;
                        World ww = Bukkit.getWorld(land.world);
                        if (ww != null) {
                            Location safeLoc = findSafeLocation(ww, cx, cz, land.yMin, land.yMax);
                            if (safeLoc != null) p.teleport(safeLoc);
                        }
                    }
                }
            } else if (raw == 45 && page > 0) {
                openLandList(p, page - 1);
            } else if (raw == 53 && page < (int) Math.ceil((double) allManageableLands.size() / PAGE_SIZE) - 1) {
                openLandList(p, page + 1);
            } else if (raw == 48) {
                openMainMenu(p);
            }
            return;
        }

        // 管理领地
        if (title.startsWith(T_LAND_MANAGE)) {
            event.setCancelled(true);
            String landName = managingLand.get(p.getUniqueId());
            if (landName == null) return;

            if (raw == 11) {
                openMemberList(p, landName, 0);
            } else if (raw == 13) {
                openVisitorPerm(p, landName, 0);
            } else if (raw == 15) {
                openLandSettings(p, landName);
            } else if (raw == 16) {
                openEffectsManagement(p, landName, 1);
            } else if (raw == 34) {
                // ★ 违禁品管理面板（2026-10-11）
                openConfiscatePanel(p, landName);
            } else if (raw == 32) {
                // 过户领地
                openTransferLandPanel(p, landName);
            } else if (raw == 33) {
                // ★ 领地改名
                p.closeInventory();
                // ★ 12-04：走 setPendingEffectInput（内部挂 10 秒墙钟超时），
                //   此前裸 put 无超时——玩家开着改名窗口永久占用输入状态
                areaProtect.setPendingEffectInput(p.getUniqueId(),
                        landName, "rename_land", 1);
                p.sendMessage(AreaCLIManager.header("领地改名: " + landName));
                long[] cooldownInfo = areaProtect.getRenameCooldown(p);
                if (cooldownInfo != null) {
                    long rm = cooldownInfo[0] / 60;
                    long rs = cooldownInfo[0] % 60;
                    p.sendMessage("§c冷却中！已用" + cooldownInfo[1] + "/5次，" + rm + "分" + rs + "秒后解锁");
                } else {
                    p.sendMessage("§7剩余次数: §a" + areaProtect.getRemainingRenames(p) + "/5");
                }
                p.sendMessage("§e请在聊天栏输入新的领地名:");
                p.sendMessage("§7输入 §c取消 §7放弃修改");
            } else if (raw == 31) {
                // 传送 - 优先传送点，否则安全搜索中心
                p.closeInventory();
                AreaProtection.AreaConfig land = areaProtect.getLand(landName);
                if (land != null) {
                    if (land.warpWorld != null && !land.warpWorld.isEmpty()) {
                        // 有传送点 → 直接传送
                        World ww = Bukkit.getWorld(land.warpWorld);
                        if (ww != null) {
                            p.teleport(new Location(ww, land.warpX, land.warpY, land.warpZ, land.warpYaw, land.warpPitch));
                        }
                    } else {
                        // 无传送点 → 中心点安全搜索
                        int cx = (Math.min(land.x1, land.x2) + Math.max(land.x1, land.x2)) / 2;
                        int cz = (Math.min(land.z1, land.z2) + Math.max(land.z1, land.z2)) / 2;
                        World ww = Bukkit.getWorld(land.world);
                        if (ww != null) {
                            Location safeLoc = findSafeLocation(ww, cx, cz, land.yMin, land.yMax);
                            if (safeLoc != null) p.teleport(safeLoc);
                        }
                    }
                }
            } else if (raw == 48) {
                openLandList(p, 0);
            }
            return;
        }

        // 过户领地面板
        if (title.startsWith(T_LAND_TRANSFER_PANEL)) {
            event.setCancelled(true);
            String landName = title.substring(T_LAND_TRANSFER_PANEL.length()).trim();
            if (event.isLeftClick()) {
                handleTransferLandPanelClick(p, landName, raw, true);
            }
            return;
        }

        // ★ 违禁品管理面板（2026-10-11）
        if (title.startsWith(T_CONFISCATE)) {
            event.setCancelled(true);
            String landName = title.substring(T_CONFISCATE.length()).trim();
            if (!event.isLeftClick()) return;

            AreaProtection.AreaConfig land = areaProtect.getLand(landName);
            if (land == null) { p.closeInventory(); return; }

            int[] slots = {10,11,12,13,14,15,16, 19,20,21,22,23,24,25, 28,29,30,31,32,33,34};
            // 判断点击是否命中某个禁带物品
            int hitIdx = -1;
            for (int i = 0; i < slots.length && i < land.confiscateItems.size(); i++) {
                if (slots[i] == raw) { hitIdx = i; break; }
            }
            if (hitIdx >= 0) {
                String removed = land.confiscateItems.remove(hitIdx);
                areaProtect.saveAreaToDb(land);
                p.sendMessage("§a§l[违禁品] §f已移除禁带物品: §e" + removed);
                openConfiscatePanel(p, landName);
                return;
            }
            if (raw == 22) {
                // 切换退出归还开关
                land.returnOnLeave = !land.returnOnLeave;
                areaProtect.saveAreaToDb(land);
                p.sendMessage(land.returnOnLeave
                        ? "§a§l[违禁品] §f已开启：玩家离开领地时退还没收物"
                        : "§c§l[违禁品] §f已关闭：玩家离开领地时不退还没收物");
                openConfiscatePanel(p, landName);
                return;
            }
            if (raw == 40) {
                // 添加禁带物品 → 关闭GUI转聊天输入
                p.closeInventory();
                areaProtect.setPendingEffectInput(p.getUniqueId(), landName, "confiscate_add", 1);
                p.sendMessage("§e§l[违禁品] §f请在聊天栏输入物品名（支持中文，如 §e钻石、黑曜石§f；支持通配符如 §e*_bucket§f），输入 §c取消/cancel §7放弃");
                return;
            }
            if (raw == 48) {
                openLandManage(p, landName);
                return;
            }
            return;
        }

        // 成员列表
        if (title.startsWith(T_MEMBER_LIST)) {
            event.setCancelled(true);
            String landName = managingLand.get(p.getUniqueId());
            if (landName == null) return;

            int page = memberListPages.getOrDefault(p.getUniqueId(), 0);
            Set<String> members = areaProtect.getLandMembers(landName);
            List<String> memberList = new ArrayList<>(members);
            int start = page * PAGE_SIZE;
            int end = Math.min(start + PAGE_SIZE, memberList.size());

            if (raw >= 0 && raw < (end - start)) {
                String member = memberList.get(start + raw);
                if (event.isLeftClick()) {
                    // 左键：编辑该成员的独立权限
                    openPlayerPerm(p, landName, member);
                } else if (event.isRightClick()) {
                    // 右键：移除成员
                    areaProtect.removeLandMember(landName, member);
                    // ★ GUI模式不发送聊天消息
                    openMemberList(p, landName, page);
                }
            } else if (raw == 45) {
                openAddMember(p, landName);
            } else if (raw == 46 && page > 0) {
                openMemberList(p, landName, page - 1);
            } else if (raw == 53 && page < (int) Math.ceil((double) memberList.size() / PAGE_SIZE) - 1) {
                openMemberList(p, landName, page + 1);
            } else if (raw == 48) {
                openLandManage(p, landName);
            }
            return;
        }

        // 访客权限
        if (title.startsWith(T_VISITOR_PERM)) {
            event.setCancelled(true);
            String landName = managingLand.get(p.getUniqueId());
            if (landName == null) return;

            AreaProtection.AreaConfig land = areaProtect.getLand(landName);
            if (land == null) return;

            int page = visitorPermPages.getOrDefault(p.getUniqueId(), 0);
            List<PermEntry> perms = getPermEntries(land);
            int start = page * PAGE_SIZE;
            int end = Math.min(start + PAGE_SIZE, perms.size());

            if (raw >= 0 && raw < (end - start)) {
                PermEntry perm = perms.get(start + raw);
                togglePerm(land, perm.name);
                // ★ GUI模式不发送聊天消息（视觉反馈已在GUI中体现）
                openVisitorPerm(p, landName, page);
            } else if (raw == 45 && page > 0) {
                openVisitorPerm(p, landName, page - 1);
            } else if (raw == 53 && page < (int) Math.ceil((double) perms.size() / PAGE_SIZE) - 1) {
                openVisitorPerm(p, landName, page + 1);
            } else if (raw == 48) {
                openLandManage(p, landName);
            }
            return;
        }

        // ★ 成员权限列表
        if (title.startsWith(T_MEMBER_PERM_LIST)) {
            event.setCancelled(true);
            String landName = managingLand.get(p.getUniqueId());
            if (landName == null) return;

            if (raw >= 0 && raw < 45) {
                ItemStack item = event.getView().getTopInventory().getItem(raw);
                if (item != null && item.getType() == Material.PLAYER_HEAD) {
                    ItemMeta meta = item.getItemMeta();
                    if (meta != null && meta.getDisplayName() != null) {
                        String playerName = meta.getDisplayName()
                                .replaceAll("§[0-9a-fk-orA-FK-OR]", "")
                                .replaceAll("\\[所有者\\]", "")
                                .replaceAll("\\[自定义\\]", "")
                                .trim();
                        openPlayerPerm(p, landName, playerName);
                    }
                }
            } else if (raw == 48) {
                openLandManage(p, landName);
            }
            return;
        }

        // ★ 成员权限编辑
        if (title.startsWith(T_PLAYER_PERM)) {
            event.setCancelled(true);
            String landName = managingLand.get(p.getUniqueId());
            String targetPlayer = playerPermTarget.get(p.getUniqueId());
            if (landName == null || targetPlayer == null) return;

            AreaProtection.AreaConfig land = areaProtect.getLand(landName);
            if (land == null) return;

            int landId = areaProtect.getLandIdFromDb(landName);
            if (landId <= 0) return;

            // ★ 管理员权限提示项（slot 22）点击返回
            if (raw == 22) {
                ItemStack item = event.getView().getTopInventory().getItem(raw);
                if (item != null && item.getType() == Material.GOLD_BLOCK) {
                    openMemberList(p, landName, 0);
                    return;
                }
            }

            if (raw >= 0 && raw < 45) {
                // 切换权限
                String[][] permDefs = {
                        {"移动", "denyMove"}, {"放置方块", "denyBlockPlace"}, {"破坏方块", "denyBlockBreak"},
                        {"生物蛋", "denySpawnEgg"}, {"涂蜡/刮蜡", "denyWax"}, {"液体使用", "denyLiquidUse"},
                        {"实体交互", "denyEntityInteract"},
                        {"容器管理", "denyContainer"}, {"玩家对战", "denyPVP"}, {"骑乘坐具", "denyMount"}, {"投掷末影珍珠", "denyEnderPearl"},
                        {"投掷物", "denyThrownProjectiles"}, {"禁止袭击", "denyRaid"}, {"弓箭射击", "denyBow"},
                        {"药水效果", "denyPotion"}, {"点燃", "denyFire"}, {"火焰蔓延", "denyFireSpread"},
                        {"允许拾取", "allowPickup"}, {"允许丢弃", "allowDrop"}, {"爆炸", "denyExplosion"},
                        {"摔落伤害", "denyFallDamage"}, {"饥饿", "denyHunger"}, {"所有伤害", "denyAllDamage"},
                        {"所有效果", "denyAllEffects"}, {"禁止展示框", "denyItemFrame"}, {"红石电路", "denyRedstoneInteraction"},
                        {"门禁交互", "denyDoorInteraction"}, {"音频", "denyNoteblockJukebox"}, {"拴绳使用", "denyLead"},
                        {"农作物收获", "denyCropHarvest"}, {"剪切羊毛", "denyWoolShear"}, {"投喂动物", "denyAnimalFeeding"},
                        {"攻击生物", "denyMobAttack"},
                        {"禁止编辑告示牌", "denySignEdit"},
                        {"玩家发光", "denyGlowing"}, {"传送", "allowTeleport"}, {"和平模式", "peaceMode"},
                        {"耕地破坏", "denyFarmlandTrample"}, {"末影人行为", "denyEnderTeleport"},
                        {"村民交易", "denyVillagerTrade"},
                        {"耕地(锄)", "denyHoeFarmland"}, {"压地(铲)", "denyShovelPath"}, {"去皮(斧)", "denyAxeStrip"}
                };

                if (raw < permDefs.length) {
                    String field = permDefs[raw][1];
                    // 获取当前effective值
                    Map<String, Boolean> currentPerms = areaProtect.getPlayerPermMap(landId, targetPlayer);
                    boolean currentVal = currentPerms.containsKey(field)
                            ? currentPerms.get(field)
                            : getLandDefaultVal(land, field);
                    boolean newVal = !currentVal;
                    areaProtect.setPlayerPerm(landId, targetPlayer, field, newVal);
                    // ★ GUI模式不发送聊天消息
                    openPlayerPerm(p, landName, targetPlayer);
                }
            } else if (raw == 48) {
                // 清除所有自定义权限
                areaProtect.setPlayerPermJson(landId, targetPlayer, "");
                // ★ GUI模式不发送聊天消息
                openMemberList(p, landName, 0);
            } else if (raw == 47) {
                // ★ 管理员按钮：切换领地管理员状态（非全局tag）
                boolean isTargetAdmin = areaProtect.isLandAdmin(landName, targetPlayer);
                areaProtect.setLandAdmin(landName, targetPlayer, !isTargetAdmin);
                if (!isTargetAdmin) {
                    p.sendMessage("§a已将 §e" + targetPlayer + " §a设置为此领地管理员");
                } else {
                    p.sendMessage("§a已将 §e" + targetPlayer + " §a移除此领地管理员");
                }
                openPlayerPerm(p, landName, targetPlayer);
            } else if (raw == 49) {
                // 返回成员列表
                openMemberList(p, landName, 0);
            }
            return;
        }

        // 效果管理
        if (title.startsWith("§b§l效果管理") || title.startsWith("§b§l单清效果")
                || title.startsWith("§b§l增益效果") || title.startsWith("§c§l负面效果")) {
            event.setCancelled(true);
            String landName = managingLand.get(p.getUniqueId());
            if (landName == null) return;

            // 从标题提取subPage（注意：负面效果标题含"效果"但不含"单清"，先判长的）
            int subPage = 1;
            if (title.contains("负面效果")) subPage = 4;
            else if (title.contains("单清效果")) subPage = 2;
            else if (title.contains("增益效果")) subPage = 3;

            handleEffectsManagementClick(p, raw, subPage, landName);
            return;
        }

        // 添加成员
        if (title.startsWith(T_ADD_MEMBER)) {
            event.setCancelled(true);
            String landName = managingLand.get(p.getUniqueId());
            if (landName == null) return;

            if (raw >= 0 && raw < 45) {
                ItemStack item = event.getView().getTopInventory().getItem(raw);
                if (item != null && item.getType() == Material.PLAYER_HEAD) {
                    ItemMeta meta = item.getItemMeta();
                    if (meta != null && meta.getDisplayName() != null) {
                        String playerName = meta.getDisplayName()
                                .replaceAll("§[0-9a-fk-orA-FK-OR]", "");
                        boolean added = areaProtect.addLandMember(landName, playerName);
                        if (!added) {
                            p.sendMessage("§c§l[区域防护] §f领地主不能作为成员添加");
                        }
                        // ★ GUI模式不发送聊天消息
                        openAddMember(p, landName);
                    }
                }
            } else if (raw == 45) {
                // 自定义输入成员：打开聊天栏等待玩家名
                p.closeInventory();
                p.sendMessage("§e§l[添加成员] §f请输入要添加的玩家名:");
                areaProtect.setPendingAddMemberInput(p.getUniqueId(), landName);
            } else if (raw == 48) {
                openMemberList(p, landName, 0);
            }
            return;
        }

        // 领地设置
        if (title.startsWith(T_LAND_SETTINGS)) {
            event.setCancelled(true);
            String landName = managingLand.get(p.getUniqueId());
            if (landName == null) return;

            AreaProtection.AreaConfig land = areaProtect.getLand(landName);
            if (land == null) return;

            if (raw == 11) {
                // 切换公告
                land.enableAnnounce = !land.enableAnnounce;
                areaProtect.saveAreaToDb(land);
                // ★ GUI模式不发送聊天消息
                openLandSettings(p, landName);
            } else if (raw == 13) {
                // 切换和平模式
                land.peaceMode = !land.peaceMode;
                areaProtect.saveAreaToDb(land);
                // ★ GUI模式不发送聊天消息
                openLandSettings(p, landName);
            } else if (raw == 15) {
                // 切换强制游戏模式 —— 仅服务器管理员可操作
                if (!areaProtect.isAreaAdmin(p)) {
                    p.sendMessage("§c仅服务器管理员可操作强制游戏模式");
                    openLandSettings(p, landName);
                    return;
                }
                if (land.enforceGameMode == null || land.enforceGameMode.isEmpty()) {
                    land.enforceGameMode = "SURVIVAL";
                } else if ("SURVIVAL".equals(land.enforceGameMode)) {
                    land.enforceGameMode = "CREATIVE";
                } else if ("CREATIVE".equals(land.enforceGameMode)) {
                    land.enforceGameMode = "ADVENTURE";
                } else if ("ADVENTURE".equals(land.enforceGameMode)) {
                    land.enforceGameMode = "SPECTATOR";
                } else {
                    land.enforceGameMode = null;
                }
                areaProtect.saveAreaToDb(land);
                String modeStr = land.enforceGameMode != null ? land.enforceGameMode : "无";
                p.sendMessage("§a强制游戏模式: §f" + modeStr);
                openLandSettings(p, landName);
            } else if (raw == 19) {
                // ★ 编辑进入消息 → 关闭GUI，提示聊天输入
                p.closeInventory();
                p.sendMessage("§a请输入§f进入消息§a（支持HTML标签和颜色代码）:");
                p.sendMessage("§7当前: " + (land.enterMsg != null && !land.enterMsg.isEmpty() ? land.enterMsg : "（默认: 欢迎(玩家)来到(领地)）"));
                p.sendMessage("§7输入 §c清空 §7可恢复默认。§7输入 §c取消 §7放弃修改");
                p.sendMessage("§7变量: §f(玩家) §7= 玩家名, §f(领地) §7= 领地名");
                p.sendMessage("§7括号: §f() [] {} 【】 <> 《》");
                p.sendMessage("§7标签: §f<b>加粗</b> §o<i>斜体</i> §n<u>下划线</u> §m<s>删除线</s>");
                p.sendMessage("§7HTML: &amp; &lt; &gt; &quot; &apos; &nbsp;");
                if (plugin.areaCLIManager != null) {
                    plugin.areaCLIManager.setPendingAnnouncementInput(p.getUniqueId(), landName, "announcement_enter");
                }
            } else if (raw == 21) {
                // ★ 编辑离开消息 → 关闭GUI，提示聊天输入
                p.closeInventory();
                p.sendMessage("§a请输入§f离开消息§a（支持HTML标签和颜色代码）:");
                p.sendMessage("§7当前: " + (land.leaveMsg != null && !land.leaveMsg.isEmpty() ? land.leaveMsg : "（默认: 感谢(玩家)光临(领地)）"));
                p.sendMessage("§7输入 §c清空 §7可恢复默认。§7输入 §c取消 §7或 §c0 §7放弃修改");
                p.sendMessage("§7变量: §f(玩家) §7= 玩家名, §f(领地) §7= 领地名");
                p.sendMessage("§7括号: §f() [] {} 【】 <> 《》");
                p.sendMessage("§7标签: &lt;b&gt;加粗 &lt;i&gt;斜体 &lt;u&gt;下划线 &lt;s&gt;删除线");
                p.sendMessage("§7HTML: &amp; &lt; &gt; &quot; &apos; &nbsp;");
                if (plugin.areaCLIManager != null) {
                    plugin.areaCLIManager.setPendingAnnouncementInput(p.getUniqueId(), landName, "announcement_leave");
                }
            } else if (raw == 31) {
                // ★ 设置传送点
                p.closeInventory();
                p.performCommand("protect settp " + landName);
            } else if (raw == 48) {
                openLandManage(p, landName);
            }
            return;
        }

        // ★ 管理员面板
        if (T_ADMIN_PANEL.equals(title)) {
            event.setCancelled(true);
            handleAdminPanelClick(p, raw, event.isLeftClick(), event.isRightClick());
            return;
        }

        // ★ 用户组管理面板
        if (T_USER_GROUP_PANEL.equals(title)) {
            event.setCancelled(true);
            handleUserGroupPanelClick(p, raw);

            // 右键删除用户组
            if (event.isRightClick() && raw < 45) {
                UserGroupManager ugm = plugin.getUserGroup();
                if (ugm != null) {
                    List<String> names = new ArrayList<>(ugm.getGroupConfigs().keySet());
                    if (raw < names.size()) {
                        String groupName = names.get(raw);
                        if (p.hasPermission("sdf1.admin")) {
                            ugm.deleteGroupConfig(groupName);
                            // ★ 通知PHP同步（从插件配置读取地址和密钥，不写死）
                            try {
                                String landApiUrl = plugin.webManager.getWebBaseUrl() + "/api/land_api.php";
                                java.net.URL url = new java.net.URL(landApiUrl);
                                java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
                                conn.setRequestMethod("POST");
                                conn.setDoOutput(true);
                                conn.setConnectTimeout(5000);
                                conn.setReadTimeout(5000);
                                String body = "action=delete_user_group&name=" + groupName + "&secret=" + java.net.URLEncoder.encode(plugin.webManager.getSecretKey(), "UTF-8");
                                java.io.OutputStream os = conn.getOutputStream();
                                os.write(body.getBytes());
                                os.flush();
                                os.close();
                                conn.getResponseCode(); // trigger
                                conn.disconnect();
                            } catch (Exception ignored) {}
                            p.sendMessage("§a已删除用户组: " + groupName);
                            openUserGroupPanel(p); // 刷新
                        }
                    }
                }
            }
            return;
        }

        // ★ 用户组配置编辑面板
        if (title.startsWith(T_GROUP_EDIT)) {
            event.setCancelled(true);
            String groupName = title.substring(T_GROUP_EDIT.length()).trim();
            handleGroupEditClick(p, groupName, raw, event.isLeftClick());
            return;
        }

        // ★ 用户组成员管理面板
        if (title.startsWith(T_GROUP_MEMBER)) {
            event.setCancelled(true);
            String groupName = title.substring(T_GROUP_MEMBER.length()).trim();
            UserGroupManager ugm2 = plugin.getUserGroup();
            if (ugm2 == null) return;
            UserGroupManager.UserGroupConfig cfg2 = ugm2.getGroupConfig(groupName);
            if (cfg2 == null) { p.closeInventory(); return; }

            if (raw == 48) {
                // 返回用户组配置编辑面板
                openGroupEditPanel(p, groupName);
            } else if (raw == 45) {
                // ★ 添加在线玩家 — 打开在线玩家选择面板
                openGroupAddPlayerPanel(p, groupName);
            } else if (raw == 46) {
                // CLI提示
                p.closeInventory();
                p.sendMessage("§e请输入: §f/protect groupadd <玩家名> " + groupName);
            } else if (raw < 45) {
                // 右键移除成员
                if (event.isRightClick()) {
                    UserGroupManager ugm3 = plugin.getUserGroup();
                    if (ugm3 != null) {
                        List<Map<String, Object>> members = ugm3.getGroupMembers(groupName);
                        if (raw < members.size()) {
                            String targetPlayer = (String) members.get(raw).get("player_name");
                            ugm3.removePlayer(targetPlayer, groupName);
                            p.sendMessage("§a已将 §f" + targetPlayer + " §a移出用户组: " + cfg2.displayName);
                            Player online = plugin.getServer().getPlayerExact(targetPlayer);
                            if (online != null) {
                                online.sendMessage("§a§l[用户组] §f你已被移出用户组: §e" + cfg2.displayName);
                            }
                            openGroupMemberPanel(p, groupName); // 刷新
                        }
                    }
                }
            }
            return;
        }

        // ★ 用户组添加在线玩家面板
        if (title.startsWith("§a§l选择玩家加入 - ")) {
            event.setCancelled(true);
            String groupName = title.substring("§a§l选择玩家加入 - ".length()).trim();
            UserGroupManager ugm4 = plugin.getUserGroup();
            if (ugm4 == null) return;
            if (raw == 48) {
                openGroupMemberPanel(p, groupName);
            } else if (raw < 45) {
                // 获取在线玩家列表
                java.util.List<Player> onlinePlayers = new ArrayList<>(plugin.getServer().getOnlinePlayers());
                if (raw < onlinePlayers.size()) {
                    Player target = onlinePlayers.get(raw);
                    String err4 = ugm4.addPlayer(target.getName(), groupName, p.getName());
                    if (err4 == null) {
                        UserGroupManager.UserGroupConfig cfg3 = ugm4.getGroupConfig(groupName);
                        p.sendMessage("§a已将 §f" + target.getName() + " §a加入用户组: §f" + (cfg3 != null ? cfg3.displayName : groupName));
                        target.sendMessage("§a§l[用户组] §f你已被加入用户组: §e" + (cfg3 != null ? cfg3.displayName : groupName));
                    } else {
                        p.sendMessage("§c" + err4);
                    }
                    openGroupMemberPanel(p, groupName); // 刷新
                }
            }
            return;
        }

        // ★ 公共建筑传送
        if (T_PUBLIC_BUILDING.equals(title)) {
            event.setCancelled(true);
            if (raw == 49) {
                openMainMenu(p);
                return;
            }
            if (raw < 0 || raw >= 45) return;
            // 获取公共建筑列表
            java.util.List<AreaProtection.AreaConfig> publicLands = new ArrayList<>();
            for (AreaProtection.AreaConfig ac : areaProtect.getAllLands().values()) {
                if (ac.isPublicBuilding) publicLands.add(ac);
            }
            if (raw < publicLands.size()) {
                AreaProtection.AreaConfig target = publicLands.get(raw);
                p.closeInventory();
                // 传送（优先传送点，否则领地中心）
                org.bukkit.Location dest;
                if (target.warpX != 0 || target.warpZ != 0 || target.warpY != 0) {
                    org.bukkit.World w = Bukkit.getWorld(target.warpWorld != null && !target.warpWorld.isEmpty() ? target.warpWorld : p.getWorld().getName());
                    if (w == null) w = p.getWorld();
                    dest = new org.bukkit.Location(w, target.warpX + 0.5, target.warpY, target.warpZ + 0.5, target.warpYaw, target.warpPitch);
                } else {
                    dest = new org.bukkit.Location(p.getWorld(),
                            (target.x1 + target.x2) / 2.0 + 0.5,
                            p.getWorld().getHighestBlockYAt((target.x1 + target.x2) / 2, (target.z1 + target.z2) / 2) + 1,
                            (target.z1 + target.z2) / 2.0 + 0.5);
                }
                p.teleport(dest);
                p.sendMessage("§a已传送至公共建筑: §f" + target.name);
            }
            return;
        }

        // 效果选择列表（增益 / 负面 / 单清 三种标题）
        if (title.startsWith("§a§l选择效果 - ") || title.startsWith("§a§l选择增益效果 - ")
                || title.startsWith("§a§l选择负面效果 - ")) {
            event.setCancelled(true);
            EffectSelectionState state = pendingEffectSelection.get(p.getUniqueId());
            if (state == null) return;

            if (raw == 48) {
                // 返回按钮
                pendingEffectSelection.remove(p.getUniqueId());
                openEffectsManagement(p, state.landName, state.returnSubPage);
                return;
            }

            if (raw < 0 || raw >= 45) return;

            // 获取效果名（★ 必须按 type 走对应档位的槽位映射）
            String effName = getEffectNameBySlot(raw, state.type);
            if (effName == null) return;

            AreaProtection.AreaConfig land = areaProtect.getLand(state.landName);
            if (land == null) return;

            if (state.type.equals("clear")) {
                // 添加到清除效果列表
                if (!land.clearEffects.contains(effName)) {
                    land.clearEffects.add(effName);
                    areaProtect.saveAreaToDb(land);
                    p.sendMessage("§a§l[效果管理] §f已添加清除效果: §e" + effName);
                } else {
                    p.sendMessage("§c§l[效果管理] §f该效果已在清除列表中: §e" + effName);
                }
            } else if ("bad".equals(state.type)) {
                // 添加到负面效果列表（2026-10-04 从增益拆出）
                boolean alreadyExists = false;
                for (String[] be : land.badEffects) {
                    if (be[0].equals(effName)) { alreadyExists = true; break; }
                }
                if (!alreadyExists) {
                    // 负面效果与增益共用数量上限口径（都受用户组 max_effects 约束）
                    int maxEff = areaProtect.getMaxGiveEffects(land.owner);
                    if (land.giveEffects.size() + land.badEffects.size() >= maxEff) {
                        p.sendMessage("§c§l[效果管理] §f效果已达上限 §e"
                                + maxEff + " §f个（增益+负面合计，按用户组配置），请先移除再添加");
                    } else {
                        int cap = areaProtect.getEffectLevelCap(effName, land.owner);
                        land.badEffects.add(new String[]{effName, "1", "300"});
                        areaProtect.saveAreaToDb(land);
                        p.sendMessage("§c§l[效果管理] §f已添加负面效果: §c" + effName + " Lv1 300秒"
                                + " §7(等级上限 Lv" + cap + ")");
                    }
                } else {
                    p.sendMessage("§c§l[效果管理] §f该负面效果已存在: §e" + effName);
                }
            } else {
                // 添加到增益效果列表
                boolean alreadyExists = false;
                for (String[] ge : land.giveEffects) {
                    if (ge[0].equals(effName)) { alreadyExists = true; break; }
                }
                if (!alreadyExists) {
                    // ★ 数量上限（2026-10-04 任务3）
                    int maxEff = areaProtect.getMaxGiveEffects(land.owner);
                    if (land.giveEffects.size() + land.badEffects.size() >= maxEff) {
                        p.sendMessage("§c§l[效果管理] §f效果已达上限 §e"
                                + maxEff + " §f个（增益+负面合计，按用户组配置），请先移除再添加");
                    } else {
                        int cap = areaProtect.getEffectLevelCap(effName, land.owner);
                        land.giveEffects.add(new String[]{effName, "1", "300"});
                        areaProtect.saveAreaToDb(land);
                        p.sendMessage("§a§l[效果管理] §f已添加增益效果: §a" + effName + " Lv1 300秒"
                                + " §7(等级上限 Lv" + cap + ")");
                    }
                } else {
                    p.sendMessage("§c§l[效果管理] §f该增益效果已存在: §e" + effName);
                }
            }

            // 刷新选择列表
            openEffectsSelection(p, state.landName, state.type, state.returnSubPage);
            return;
        }
    }

    /**
     * 根据槽位获取效果名
     *
     * <p>槽位编排必须和 {@link #openEffectsSelection} 里实际画出来的顺序<b>完全一致</b>，
     * 否则会出现「点了 A 名字却存了 B」。两类页面各按自己的档位顺序算：</p>
     * <ul>
     *   <li>单清 / 负面：负面 → 中性 → 正面（负面页只画前两段）</li>
     *   <li>增益：只画正面一段，槽位从 0 开始就是正面第 1 个</li>
     * </ul>
     */
    private String getEffectNameBySlot(int slot, String type) {
        boolean isGive = "give".equals(type);
        boolean isBad = "bad".equals(type);

        if (isGive) {
            if (slot >= 0 && slot < EFFECTS_GOOD.length) return EFFECTS_GOOD[slot][0];
            return null;
        }
        if (isBad) {
            // 负面页：负面(16) + 中性(3)
            int total = EFFECTS_BAD.length + EFFECTS_NEUTRAL.length;
            if (slot >= 0 && slot < total) {
                if (slot < EFFECTS_BAD.length) return EFFECTS_BAD[slot][0];
                return EFFECTS_NEUTRAL[slot - EFFECTS_BAD.length][0];
            }
            return null;
        }
        // 单清：三种全列，顺序与 openEffectsSelection 一致
        int nBad = EFFECTS_BAD.length;
        int nNeu = EFFECTS_NEUTRAL.length;
        int total = nBad + nNeu + EFFECTS_GOOD.length;
        if (slot < 0 || slot >= total) return null;
        if (slot < nBad) return EFFECTS_BAD[slot][0];
        if (slot < nBad + nNeu) return EFFECTS_NEUTRAL[slot - nBad][0];
        return EFFECTS_GOOD[slot - nBad - nNeu][0];
    }

    /**
     * 打开领地设置菜单
     */
    private void openLandSettings(Player p, String landName) {
        managingLand.put(p.getUniqueId(), landName);
        Inventory inv = Bukkit.createInventory(null, 54, T_LAND_SETTINGS + " - " + landName);

        AreaProtection.AreaConfig land = areaProtect.getLand(landName);
        if (land == null) {
            p.sendMessage("§c领地不存在");
            return;
        }

        // 公告开关（位置11）
        Material announceMat = land.enableAnnounce ? Material.LIME_DYE : Material.GRAY_DYE;
        inv.setItem(11, createItem(announceMat, "§e§l领地公告",
                "§7当前状态: " + (land.enableAnnounce ? "§a已启用" : "§c已禁用"),
                "",
                "§e点击切换"));

        // 进入消息编辑（位置19）
        String enterPreview = (land.enterMsg != null && !land.enterMsg.isEmpty()) ? land.enterMsg : "§7（默认: 欢迎(玩家)来到(领地)）";
        inv.setItem(19, createItem(Material.WRITTEN_BOOK, "§a§l编辑进入消息",
                "§7当前: " + enterPreview,
                "",
                "§7变量: §f(玩家) §7= 玩家名, §f(领地) §7= 领地名",
                "§7支持: §f() [] {} 【】 <> 《》",
                "§7颜色: §f&a绿色 §6金色 §c红色 §7灰色",
                "",
                "§e点击编辑（聊天栏输入）"));

        // 离开消息编辑（位置21）
        String leavePreview = (land.leaveMsg != null && !land.leaveMsg.isEmpty()) ? land.leaveMsg : "§7（默认: 感谢(玩家)光临(领地)）";
        inv.setItem(21, createItem(Material.WRITTEN_BOOK, "§b§l编辑离开消息",
                "§7当前: " + leavePreview,
                "",
                "§7变量: §f(玩家) §7= 玩家名, §f(领地) §7= 领地名",
                "§7支持: §f() [] {} 【】 <> 《》",
                "§7颜色: §f&a绿色 §6金色 §c红色 §7灰色",
                "",
                "§e点击编辑（聊天栏输入）"));

        // 和平模式（位置13）
        Material peaceMat = land.peaceMode ? Material.LIME_DYE : Material.GRAY_DYE;
        inv.setItem(13, createItem(peaceMat, "§e§l和平模式",
                "§7当前状态: " + (land.peaceMode ? "§a已启用" : "§c已关闭"),
                "§7新生物进入领地后有保护期",
                "",
                "§e点击切换"));

        // 强制游戏模式（位置15）—— 仅服务器管理员可操作
        boolean isAdmin = areaProtect.isAreaAdmin(p);
        if (isAdmin) {
            String modeStr = land.enforceGameMode != null ? land.enforceGameMode : "无";
            inv.setItem(15, createItem(Material.COMPASS, "§e§l强制游戏模式",
                    "§7当前模式: §f" + modeStr,
                    "",
                    "§e点击切换: 生存→创造→冒险→旁观→无"));
        } else {
            inv.setItem(15, createItem(Material.BARRIER, "§7§l强制游戏模式",
                    "§7当前模式: §f" + (land.enforceGameMode != null ? land.enforceGameMode : "无"),
                    "",
                    "§c仅服务器管理员可操作"));
        }

        // ★ 设置传送点（位置31）
        inv.setItem(31, createItem(Material.ENDER_PEARL, "§a§l设置传送点",
                "§7将你当前位置设为领地传送点",
                "",
                "§e点击设置"));

        // 返回按钮（位置48）
        inv.setItem(48, createItem(Material.ARROW, "§c§l返回管理领地", ""));

        p.openInventory(inv);
    }

    // ==================== 管理员面板 ====================

    /**
     * ★ 打开管理员配置面板
     */
    public void openAdminPanel(Player p) {
        Inventory inv = Bukkit.createInventory(null, 54, T_ADMIN_PANEL);

        // 读取全局配置
        int pricePerSqm = 10;
        int maxLands = 5;
        int defaultHeight = 255;
        int peaceDuration = 3600;
        int refundRatio = 0;
        int maxFreeArea = 3500;
        int maxLandSide = 7000;
        try {
            String val = areaProtect.getAreaConfigValue("create_price_per_sqm");
            if (val != null) pricePerSqm = Integer.parseInt(val);
            val = areaProtect.getAreaConfigValue("max_lands_per_player");
            if (val != null) maxLands = Integer.parseInt(val);
            val = areaProtect.getAreaConfigValue("default_height");
            if (val != null) defaultHeight = Integer.parseInt(val);
            val = areaProtect.getAreaConfigValue("peace_mode_max_duration");
            if (val != null) peaceDuration = Integer.parseInt(val);
            val = areaProtect.getAreaConfigValue("refund_ratio_per_cent");
            if (val != null) refundRatio = Integer.parseInt(val);
            val = areaProtect.getAreaConfigValue("max_free_area_sqm");
            if (val != null) maxFreeArea = Integer.parseInt(val);
            val = areaProtect.getAreaConfigValue("max_land_side_blocks");
            if (val != null) maxLandSide = Integer.parseInt(val);
        } catch (Exception ignored) {}

        // 每平米价格（位置11）
        inv.setItem(11, createItem(Material.EMERALD, "§e§l每平米价格",
                "§7当前: §f" + pricePerSqm + " 元/㎡",
                "",
                "§e左键+10 / 右键-10"));

        // 最大领地数（位置13）
        inv.setItem(13, createItem(Material.NAME_TAG, "§e§l每玩家最大领地数",
                "§7当前: §f" + maxLands + " 个",
                "",
                "§e左键+1 / 右键-1"));

        // 默认高度（位置15）
        inv.setItem(15, createItem(Material.BARRIER, "§e§l默认领地高度",
                "§7当前: §f" + defaultHeight + " 格",
                "",
                "§e左键+32 / 右键-32"));

        // 删除退费比例（位置16）
        inv.setItem(16, createItem(Material.GOLD_INGOT, "§e§l删除领地退费比例",
                "§7当前: §f" + refundRatio + "% " + (refundRatio <= 0 ? "§c(已关闭退费)"
                        : (refundRatio >= 100 ? "§a(全额退款)" : "§e(原价×比例)")),
                "",
                "§70=不退款  100=全额退款  其他=原价×比例%",
                "§7强制删除(-f)与自动清理不退费",
                "",
                "§e左键+10 / 右键-10（自动限制0~100）"));

        // 单次扩建免审面积上限（位置17）
        inv.setItem(17, createItem(Material.PAPER, "§e§l单次扩建免审上限",
                "§7当前: §f" + maxFreeArea + " ㎡",
                "",
                "§7单次扩建超出即需管理员到领地现场审批",
                "§7(管理员与OP不受此限制)",
                "",
                "§e点击后在聊天栏输入新值"));

        // 领地免审边长上限（位置21）
        inv.setItem(21, createItem(Material.COMPASS, "§e§l领地免审边长上限",
                "§7当前: §f" + maxLandSide + " 格 × " + maxLandSide + " 格",
                "",
                "§7单边超过即需管理员到现场审批扩建",
                "§7最大可设 7000(7000×7000)",
                "",
                "§e点击后在聊天栏输入新值"));

        // 和平模式最大时间（位置22）
        inv.setItem(22, createItem(Material.SHIELD, "§e§l和平模式最长时间",
                "§7当前: §f" + peaceDuration + " 秒",
                "",
                "§e左键+600 / 右键-600"));

        // ★ 用户组管理（位置31）
        UserGroupManager ugm = plugin.getUserGroup();
        int groupCount = (ugm != null) ? ugm.getGroupConfigs().size() : 0;
        inv.setItem(31, createItem(Material.PLAYER_HEAD, "§6§l用户组管理",
                "§7当前: §f" + groupCount + " 个用户组",
                "§7管理用户组的独立价格、上限和默认权限",
                "",
                "§e点击进入管理"));

        // 返回按钮（位置48）
        inv.setItem(48, createItem(Material.ARROW, "§c§l返回主菜单", ""));

        p.openInventory(inv);
    }

    /**
     * ★ 获取圈地工具（木棍）
     */
    private void giveWandTool(Player p) {
        // ★ 5秒冷却
        long now = System.currentTimeMillis();
        Long lastGive = areaProtect.wandCooldownMap.get(p.getUniqueId());
        if (lastGive != null && now - lastGive < 5000) {
            long remaining = (5000 - (now - lastGive)) / 1000 + 1;
            p.sendMessage("§c请等待 " + remaining + " 秒后再获取");
            return;
        }
        ItemStack wand = new ItemStack(Material.BLAZE_ROD);
        ItemMeta meta = wand.getItemMeta();
        if (meta != null) {
            meta.setDisplayName("§a§l区域选择工具");
            meta.setLore(Arrays.asList(
                    "§7左键点击选择第一个点",
                    "§7右键点击选择第二个点",
                    "§7手持工具输入 /protect 创建 <名称>",
                    "",
                    "§e草原探险 - 区域防护"
            ));
            wand.setItemMeta(meta);
        }
        // 检查背包是否已有
        for (ItemStack item : p.getInventory().getContents()) {
            if (item != null && item.getType() == Material.BLAZE_ROD
                    && item.hasItemMeta() && item.getItemMeta() != null
                    && item.getItemMeta().hasDisplayName()
                    && item.getItemMeta().getDisplayName().contains("区域选择工具")) {
                p.sendMessage("§e你已拥有圈地工具");
                return;
            }
        }
        // ★ SN 管控：1人同种类仅限1个
        if (plugin.getSnManager() != null
                && plugin.getSnManager().isBlocked(
                p, SnManager.TYPE_WAND)) {
            long cdMin = plugin.getSnManager().cooldownMinutesLeft(p.getName());
            if (cdMin > 0) {
                p.sendMessage("§e注销冷静期未结束，还剩约 §f" + cdMin + " §e分钟，期间无法申领区域选择工具");
            } else {
                p.sendMessage("§e你已有区域选择工具的有效登记，"
                        + "旧SN未注销前不能重新申领");
            }
            areaProtect.wandCooldownMap.put(p.getUniqueId(), now);
            return;
        }
        if (plugin.getSnManager() != null) {
            String sn = plugin.getSnManager().applySn(
                    p, SnManager.TYPE_WAND, "区域选择工具");
            if (sn == null) {
                areaProtect.wandCooldownMap.put(p.getUniqueId(), now);
                return;
            }
            plugin.getSnManager().writeSn(
                    wand, sn, SnManager.TYPE_WAND);
        }
        p.getInventory().addItem(wand);
        // ★ GUI模式不发送聊天消息
        areaProtect.wandCooldownMap.put(p.getUniqueId(), now);
    }

    /**
     * ★ 处理管理员面板点击 - 改为聊天栏输入模式
     * 点击后打开聊天栏，玩家输入任意数字，比原来大=加钱，比原来小=减钱
     * 支持：纯数字、中文数字、中文大写、罗马数字、英文数字
     */
    private void handleAdminPanelClick(Player p, int raw, boolean leftClick, boolean rightClick) {
        if (raw == 11) {
            // 每平米价格 - 打开聊天栏输入
            p.closeInventory();
            p.sendMessage("§e§l[配置] §f请输入新的每平米创建价格（当前值会自动对比）:");
            p.sendMessage("§7支持: 纯数字123、中文一二三、大写壹佰贰拾叁、罗马I II III、英文one two three");
            // 设置等待状态，监听玩家聊天输入
            areaProtect.setPendingConfigInput(p.getUniqueId(), "create_price_per_sqm");
        } else if (raw == 13) {
            // 最大领地数
            p.closeInventory();
            p.sendMessage("§e§l[配置] §f请输入新的每人最大领地数:");
            areaProtect.setPendingConfigInput(p.getUniqueId(), "max_lands_per_player");
        } else if (raw == 15) {
            // 默认高度
            p.closeInventory();
            p.sendMessage("§e§l[配置] §f请输入新的默认高度:");
            areaProtect.setPendingConfigInput(p.getUniqueId(), "default_height");
        } else if (raw == 16) {
            // 删除退费比例
            p.closeInventory();
            p.sendMessage("§e§l[配置] §f请输入删除领地的退费比例(%)，0=关闭，100=全额退款:");
            areaProtect.setPendingConfigInput(p.getUniqueId(), "refund_ratio_per_cent");
        } else if (raw == 17) {
            // 单次扩建免审面积上限
            p.closeInventory();
            p.sendMessage("§e§l[配置] §f请输入单次扩建免审面积上限(㎡)，超出需管理员现场审批:");
            areaProtect.setPendingConfigInput(p.getUniqueId(), "max_free_area_sqm");
        } else if (raw == 21) {
            // 领地免审边长上限
            p.closeInventory();
            p.sendMessage("§e§l[配置] §f请输入领地免审边长上限(格)，单边超过即需审批:");
            areaProtect.setPendingConfigInput(p.getUniqueId(), "max_land_side_blocks");
        } else if (raw == 22) {
            // 和平模式时间
            p.closeInventory();
            p.sendMessage("§e§l[配置] §f请输入新的和平模式最大时长(秒):");
            areaProtect.setPendingConfigInput(p.getUniqueId(), "peace_mode_max_duration");
        } else if (raw == 48) {
            openMainMenu(p);
        } else if (raw == 31) {
            // ★ 用户组管理 - 打开真正的GUI面板
            openUserGroupPanel(p);
        }
    }

    // ==================== 公共建筑传送 GUI ====================

    /**
     * 打开公共建筑列表，点击直接传送
     */
    public void openPublicBuildingList(Player p) {
        // 收集所有公共建筑
        java.util.List<AreaProtection.AreaConfig> publicLands = new ArrayList<>();
        for (AreaProtection.AreaConfig ac : areaProtect.getAllLands().values()) {
            if (ac.isPublicBuilding) publicLands.add(ac);
        }

        Inventory inv = Bukkit.createInventory(null, 54, T_PUBLIC_BUILDING);

        if (publicLands.isEmpty()) {
            inv.setItem(22, createItem(Material.BARRIER, "§7暂无公共建筑设施",
                    "§7管理员可通过 /protect public <领地标记> 创建"));
        } else {
            int slot = 0;
            for (AreaProtection.AreaConfig ac : publicLands) {
                if (slot >= 45) break;
                String warpInfo = (ac.warpX != 0 || ac.warpZ != 0) ? "§a有传送点" : "§7无传送点（将传送到领地中心）";
                inv.setItem(slot, createItem(Material.BELL, "§b§l" + ac.name,
                        "§7所有者: §f" + ac.owner,
                        "§7传送: " + warpInfo,
                        "",
                        "§e点击传送到此公共建筑"));
                slot++;
            }
        }

        // 返回按钮
        inv.setItem(49, createItem(Material.ARROW, "§c§l返回主菜单", ""));

        p.openInventory(inv);
    }

    // ==================== 用户组管理 GUI ====================

    private static final String T_USER_GROUP_PANEL = "§6§l用户组管理面板";

    /**
     * ★ 打开用户组管理GUI面板
     * 显示所有用户组，支持查看和管理
     */
    public void openUserGroupPanel(Player p) {
        // ★ 先从PHP拉取最新用户组
        if (plugin.webManager != null) {
            plugin.webManager.pullUserGroupsFromPHP();
        }

        UserGroupManager ugm = plugin.getUserGroup();
        Map<String, UserGroupManager.UserGroupConfig> groups = (ugm != null) ? ugm.getGroupConfigs() : new LinkedHashMap<>();

        Inventory inv = Bukkit.createInventory(null, 54, T_USER_GROUP_PANEL);

        // 显示所有用户组（每个组一个物品）
        int slot = 0;
        for (UserGroupManager.UserGroupConfig cfg : groups.values()) {
            if (slot >= 45) break; // 留最后一行给操作按钮

            String priceStr = cfg.landPricePerSqm >= 0 ? cfg.landPricePerSqm + "/㎡" : "全局默认";
            String maxStr = cfg.maxLands >= 0 ? String.valueOf(cfg.maxLands) : "全局默认";

            List<String> lore = new ArrayList<>();
            lore.add("§7ID: §f" + cfg.name);
            lore.add("§7优先级: §f" + cfg.priority);
            lore.add("§7领地价格: §f" + priceStr);
            lore.add("§7最大领地数: §f" + maxStr);
            lore.add("§7默认权限: §f" + (cfg.defaultPerms != null ? cfg.defaultPerms : "{}"));
            lore.add("");
            lore.add("§c§l右键删除此用户组");

            inv.setItem(slot, createItem(Material.PLAYER_HEAD, cfg.displayColor + "§l" + cfg.displayName,
                    lore.toArray(new String[0])));
            slot++;
        }

        // 空状态提示
        if (groups.isEmpty()) {
            inv.setItem(22, createItem(Material.BARRIER, "§e§l暂无用户组",
                    "§7当前没有定义任何用户组",
                    "§7可通过PHP管理后台创建用户组",
                    "§7或使用CLI命令 §f/protect groupset <组名> 创建"));
        }

        // 返回按钮（位置48）
        inv.setItem(48, createItem(Material.ARROW, "§c§l返回管理员面板", ""));

        p.openInventory(inv);
    }

    /**
     * ★ 处理用户组管理GUI点击事件
     */
    private void handleUserGroupPanelClick(Player p, int raw) {
        UserGroupManager ugm = plugin.getUserGroup();
        if (ugm == null) return;

        Map<String, UserGroupManager.UserGroupConfig> groups = ugm.getGroupConfigs();
        List<String> groupNames = new ArrayList<>(groups.keySet());

        if (raw == 48) {
            openAdminPanel(p);
        } else if (raw >= 0 && raw < 45 && raw < groupNames.size()) {
            // 左键 = 打开配置编辑面板
            String groupName = groupNames.get(raw);
            openGroupEditPanel(p, groupName);
        }
    }

    // ==================== 用户组配置编辑 GUI ====================
    private static final String T_GROUP_EDIT = "§6§l编辑用户组 - ";

    /**
     * ★ 打开用户组配置编辑面板
     * 显示价格、最大领地数、优先级，支持+/-和手动输入
     */
    public void openGroupEditPanel(Player p, String groupName) {
        UserGroupManager ugm = plugin.getUserGroup();
        if (ugm == null) return;
        UserGroupManager.UserGroupConfig cfg = ugm.getGroupConfig(groupName);
        if (cfg == null) return;

        Inventory inv = Bukkit.createInventory(null, 54, T_GROUP_EDIT + cfg.displayName);
        fillBg(inv);

        // 信息区域（位置4-5）
        inv.setItem(4, createItem(Material.NAME_TAG, cfg.displayColor + "§l" + cfg.displayName,
                "§7ID: §f" + cfg.name,
                "§7优先级: §f" + cfg.priority));

        // ★ 每㎡价格（位置10-12）: [-1] [当前值] [+1]
        String priceLabel = cfg.landPricePerSqm >= 0 ? cfg.landPricePerSqm + "/㎡" : "全局默认(0)";
        inv.setItem(10, createItem(Material.REDSTONE, "§c§l-1", "§7点击减少每㎡价格"));
        inv.setItem(11, createItem(Material.GOLD_INGOT, "§e§l每㎡价格: " + priceLabel,
                "§7当前: §f" + cfg.landPricePerSqm + "/㎡",
                "§7-1=使用全局默认",
                "",
                "§e§l点击手动输入"));
        inv.setItem(12, createItem(Material.EMERALD, "§a§l+1", "§7点击增加每㎡价格"));

        // ★ 最大领地数（位置19-21）: [-1] [当前值] [+1]
        String maxLabel = cfg.maxLands >= 0 ? String.valueOf(cfg.maxLands) : "全局默认(0)";
        inv.setItem(19, createItem(Material.REDSTONE, "§c§l-1", "§7点击减少最大领地数"));
        inv.setItem(20, createItem(Material.CHEST, "§e§l最大领地数: " + maxLabel,
                "§7当前: §f" + cfg.maxLands,
                "§7-1=使用全局默认",
                "",
                "§e§l点击手动输入"));
        inv.setItem(21, createItem(Material.EMERALD, "§a§l+1", "§7点击增加最大领地数"));

        // ★ 优先级（位置28-30）: [-1] [当前值] [+1]
        inv.setItem(28, createItem(Material.REDSTONE, "§c§l-1", "§7点击减少优先级"));
        inv.setItem(29, createItem(Material.PAPER, "§e§l优先级: " + cfg.priority,
                "§7当前: §f" + cfg.priority,
                "§7数值越高优先级越高",
                "",
                "§e§l点击手动输入"));
        inv.setItem(30, createItem(Material.EMERALD, "§a§l+1", "§7点击增加优先级"));

        // ★ 成员管理入口（位置40）
        inv.setItem(40, createItem(Material.PLAYER_HEAD, "§b§l管理成员",
                "§7点击查看和编辑此组的成员"));

        // 返回按钮（位置48）
        inv.setItem(48, createItem(Material.ARROW, "§c§l返回用户组列表", ""));

        p.openInventory(inv);
    }

    /**
     * ★ 处理用户组配置编辑GUI点击事件
     */
    private void handleGroupEditClick(Player p, String groupName, int slot, boolean leftClick) {
        UserGroupManager ugm = plugin.getUserGroup();
        if (ugm == null) return;
        UserGroupManager.UserGroupConfig cfg = ugm.getGroupConfig(groupName);
        if (cfg == null) return;

        if (slot == 48) {
            openUserGroupPanel(p);
            return;
        }

        // ★ 成员管理入口
        if (slot == 40) {
            openGroupMemberPanel(p, groupName);
            return;
        }

        // ★ 手动输入（点击当前值格子）
        if (slot == 11 || slot == 20 || slot == 29) {
            String field;
            String fieldLabel;
            String currentValue;
            if (slot == 11) {
                field = "price";
                fieldLabel = "每㎡价格";
                currentValue = String.valueOf(cfg.landPricePerSqm) + "/㎡";
            } else if (slot == 20) {
                field = "maxlands";
                fieldLabel = "最大领地数";
                currentValue = String.valueOf(cfg.maxLands);
            } else {
                field = "priority";
                fieldLabel = "优先级";
                currentValue = String.valueOf(cfg.priority);
            }
            // 记录等待输入状态
            areaProtect.pendingGroupEditInput.put(p.getUniqueId(), new String[]{groupName, field});
            p.closeInventory();
            p.sendMessage("§e请输入新的" + fieldLabel + "（当前: §f" + currentValue + "§e）");
            p.sendMessage("§7支持: 纯数字、中文数字、罗马数字、英文数字");
            p.sendMessage("§7输入 §c取消§7 放弃编辑");
            p.sendMessage("§7§l───────────────────────────────");
            return;
        }

        // ★ +1/-1 按钮
        boolean isPlus = (slot == 12 || slot == 21 || slot == 30);
        boolean isMinus = (slot == 10 || slot == 19 || slot == 28);
        if (!isPlus && !isMinus) return;

        int delta = isPlus ? 1 : -1;

        if (slot == 10 || slot == 12) {
            // 每㎡价格 +1/-1
            if (cfg.landPricePerSqm < 0) cfg.landPricePerSqm = 0;
            cfg.landPricePerSqm = Math.max(0, Math.min(999999, cfg.landPricePerSqm + delta));
            p.sendMessage("§a每㎡价格修改为 §e" + cfg.landPricePerSqm + "/㎡");
        } else if (slot == 19 || slot == 21) {
            // 最大领地数 +1/-1
            if (cfg.maxLands < 0) cfg.maxLands = 0;
            cfg.maxLands = Math.max(0, Math.min(999, cfg.maxLands + delta));
            p.sendMessage("§a最大领地数修改为 §e" + cfg.maxLands);
        } else if (slot == 28 || slot == 30) {
            // 优先级 +1/-1
            cfg.priority = Math.max(0, Math.min(100, cfg.priority + delta));
            p.sendMessage("§a优先级修改为 §e" + cfg.priority);
        }

        // 保存并刷新面板
        ugm.updateGroupConfig(cfg);
        openGroupEditPanel(p, groupName);
    }

    // ==================== 用户组成员管理 GUI ====================
    private static final String T_GROUP_MEMBER = "§6§l用户组成员 - ";

    /**
     * ★ 打开用户组成员管理面板
     */
    public void openGroupMemberPanel(Player p, String groupName) {
        UserGroupManager ugm = plugin.getUserGroup();
        if (ugm == null) return;
        UserGroupManager.UserGroupConfig cfg = ugm.getGroupConfig(groupName);
        if (cfg == null) return;

        List<Map<String, Object>> groupMembers = ugm.getGroupMembers(groupName);

        Inventory inv = Bukkit.createInventory(null, 54, T_GROUP_MEMBER + cfg.displayName);

        // 显示成员列表
        int slot = 0;
        for (Map<String, Object> member : groupMembers) {
            if (slot >= 45) break;
            String playerName = (String) member.get("player_name");
            String addedBy = (String) member.get("added_by");
            inv.setItem(slot, createItem(Material.PLAYER_HEAD, "§a§l" + playerName,
                    "§7操作人: §f" + (addedBy != null ? addedBy : "system"),
                    "",
                    "§c右键移除此成员"));
            slot++;
        }

        if (groupMembers.isEmpty()) {
            inv.setItem(22, createItem(Material.BARRIER, "§7§l暂无成员",
                    "§7使用 §f/protect groupadd <玩家> <组名> §7添加",
                    "§7或点击下方按钮添加在线玩家"));
        }

        // ★ 添加在线玩家按钮
        inv.setItem(45, createItem(Material.EMERALD, "§a§l添加在线玩家",
                "§7点击选择在线玩家加入此组"));

        // ★ CLI命令提示按钮
        inv.setItem(46, createItem(Material.PAPER, "§e§lCLI添加",
                "§7点击后在聊天栏输入玩家名"));

        inv.setItem(48, createItem(Material.ARROW, "§c§l返回配置编辑", ""));

        p.openInventory(inv);
    }

    /**
     * ★ 打开在线玩家选择面板（添加到用户组）
     */
    public void openGroupAddPlayerPanel(Player p, String groupName) {
        UserGroupManager ugm = plugin.getUserGroup();
        if (ugm == null) return;
        UserGroupManager.UserGroupConfig cfg = ugm.getGroupConfig(groupName);
        if (cfg == null) return;

        java.util.List<Player> onlinePlayers = new ArrayList<>(plugin.getServer().getOnlinePlayers());
        // 已在组内的成员
        List<Map<String, Object>> existing = ugm.getGroupMembers(groupName);
        java.util.Set<String> existingNames = new java.util.HashSet<>();
        for (Map<String, Object> m : existing) {
            existingNames.add(((String) m.get("player_name")).toLowerCase());
        }

        Inventory inv = Bukkit.createInventory(null, 54, "§a§l选择玩家加入 - " + cfg.displayName);

        int slot = 0;
        for (Player target : onlinePlayers) {
            if (slot >= 45) break;
            boolean inGroup = existingNames.contains(target.getName().toLowerCase());
            Material mat = inGroup ? Material.LIME_DYE : Material.PLAYER_HEAD;
            String prefix = inGroup ? "§a✓ " : "";
            inv.setItem(slot, createItem(mat, prefix + "§l" + target.getName(),
                    inGroup ? "§7已在组内" : "§7点击加入 " + cfg.displayName));
            slot++;
        }

        if (onlinePlayers.isEmpty()) {
            inv.setItem(22, createItem(Material.BARRIER, "§7§l无在线玩家"));
        }

        inv.setItem(48, createItem(Material.ARROW, "§c§l返回成员列表", ""));
        p.openInventory(inv);
    }

    // ==================== 过户领地 GUI ====================
    private static final String T_LAND_TRANSFER_PANEL = "§6§l过户领地面板 - ";

    /**
     * 打开过户领地面板
     */
    public void openTransferLandPanel(Player p, String landName) {
        managingLand.put(p.getUniqueId(), landName);
        Inventory inv = Bukkit.createInventory(null, 27, T_LAND_TRANSFER_PANEL + landName);
        fillBg(inv);

        AreaProtection.AreaConfig land = areaProtect.getLand(landName);
        if (land == null) {
            p.sendMessage("§c领地不存在");
            p.closeInventory();
            return;
        }

        // 显示领地信息和当前所有者
        inv.setItem(11, createItem(Material.PLAYER_HEAD, "§e§l" + landName,
                "§7当前所有者: §f" + (land.owner != null ? land.owner : "未知"),
                "§7点击输入新所有者"));

        // 提示冷却信息（如果有进行中的过户）
        String cooldownInfo = "";
        WebManager.TransferInfo ti = plugin.webManager.getActiveTransfer(landName);
        if (ti != null) {
            long remain = ti.expiresAt - System.currentTimeMillis();
            if (remain > 0) {
                cooldownInfo = "§c冷却中: §e" + (remain / 1000) + "秒后结束\n§7点击取消过户";
            }
        }

        if (cooldownInfo.isEmpty()) {
            inv.setItem(11, mkItem(Material.PLAYER_HEAD, "§e§l" + landName,
                    "§7当前所有者: §f" + (land.owner != null ? land.owner : "未知"),
                    "§7点击输入新所有者",
                    "§7需要领地所有者权限",
                    "§e点击过户"));
        } else {
            inv.setItem(11, mkItem(Material.PLAYER_HEAD, "§c§l" + landName,
                    cooldownInfo));
            // 取消过户按钮
            inv.setItem(12, mkItem(Material.BARRIER, "§c§l取消过户",
                    "§7点击取消当前过户冷却"));
        }

        // 返回按钮
        inv.setItem(22, createItem(Material.ARROW, "§c§l返回管理面板", "§7点击返回"));

        p.openInventory(inv);
    }

    /**
     * ★ 违禁品管理面板（2026-10-11）。
     *
     * <p>展示没收计数、当前访客禁带物品列表（点击移除）、添加入口、
     * 以及「退出领地是否归还没收物」开关（默认关闭=不退）。
     */
    public void openConfiscatePanel(Player p, String landName) {
        managingLand.put(p.getUniqueId(), landName);
        Inventory inv = Bukkit.createInventory(null, 54, T_CONFISCATE + landName);
        fillBg(inv);

        AreaProtection.AreaConfig land = areaProtect.getLand(landName);
        if (land == null) {
            p.sendMessage("§c领地不存在");
            p.closeInventory();
            return;
        }

        // 没收计数（位置4）
        inv.setItem(4, createItem(Material.HOPPER, "§e§l没收计数",
                "§7该领地累计没收违禁品次数",
                "§7累计: §f" + land.confiscateCount + " §7次"));

        // 退出归还开关（位置22）
        inv.setItem(22, createItem(land.returnOnLeave ? Material.LIME_DYE : Material.GRAY_DYE,
                land.returnOnLeave ? "§a§l退出归还: 开启" : "§c§l退出归还: 关闭",
                "§7玩家离开领地时是否退还没收物",
                "§7当前: " + (land.returnOnLeave ? "§a开启，退出时退还" : "§c关闭，退出不退还"),
                "",
                "§e点击切换"));

        // 禁带物品列表（位置 10-16, 19-25, 28-34）
        int[] slots = {10,11,12,13,14,15,16, 19,20,21,22,23,24,25, 28,29,30,31,32,33,34};
        java.util.List<String> items = land.confiscateItems;
        for (int i = 0; i < items.size() && i < slots.length; i++) {
            final int idx = i;
            String item = items.get(i);
            org.bukkit.Material mat = org.bukkit.Material.matchMaterial(item);
            inv.setItem(slots[i], createItem(
                    mat != null ? mat : Material.BARRIER,
                    "§c" + ItemNameResolver.toChinese(mat),
                    "§7英文ID: §f" + item,
                    "§7访客禁止携带此物品",
                    "",
                    "§e点击移除"));
        }

        // 添加物品按钮（位置40）
        inv.setItem(40, createItem(Material.EMERALD, "§a§l添加禁带物品",
                "§7在聊天栏输入物品名（支持中文）",
                "§7示例: 钻石、黑曜石、diamond",
                "",
                "§e点击添加"));

        // 当前数量提示（位置49）
        inv.setItem(49, createItem(Material.PAPER, "§7§l共 " + items.size() + " 种禁带物品",
                "§7列表已满时请先移除"));

        // 返回按钮（位置48）
        inv.setItem(48, createItem(Material.ARROW, "§c§l返回管理领地", ""));

        p.openInventory(inv);
    }

    /**
     * 处理过户领地GUI点击事件
     */
    private void handleTransferLandPanelClick(Player p, String landName, int slot, boolean leftClick) {
        if (leftClick && slot == 11) {
            // ★ 打开输入新所有者 → 关闭GUI，转为聊天栏交互输入
            AreaProtection.AreaConfig land = areaProtect.getLand(landName);
            if (land == null) {
                p.sendMessage("§c领地不存在");
                return;
            }
            p.closeInventory();
            p.sendMessage("§e请在聊天栏输入新所有者名称（§c取消§e可取消操作）:");
            p.sendMessage("§7当前所有者: §f" + (land.owner != null ? land.owner : "未知"));
            // 设置待输入状态
            if (plugin.areaProtection != null) {
                plugin.areaProtection.pendingTransferInput.put(p.getUniqueId(), new String[]{landName});
            }
        } else if (leftClick && slot == 12) {
            // 取消过户
            cancelTransfer(p, landName);
        } else if (slot == 22) {
            // 返回管理面板
            openLandManage(p, landName);
        }
    }

    /**
     * 打开输入面板（用于输入新所有者名称）
     */
    private void openTransferInputScreen(Player p, String landName) {
        Inventory inv = Bukkit.createInventory(null, 27, "§6§l输入新所有者名称 - " + landName);
        fillBg(inv);

        AreaProtection.AreaConfig land = areaProtect.getLand(landName);
        if (land == null) return;

        // 显示提示
        inv.setItem(11, createItem(Material.WRITABLE_BOOK, "§e§l新所有者",
                "§7当前所有者: §f" + (land.owner != null ? land.owner : "未知"),
                "§7请输入3-16位英文字母、数字或下划线"));

        // 取消按钮
        inv.setItem(15, createItem(Material.BARRIER, "§c§l取消", "§7取消过户操作"));

        // 返回按钮
        inv.setItem(22, createItem(Material.ARROW, "§c§l返回", "§7返回过户面板"));

        p.openInventory(inv);
    }

    /**
     * 处理输入新所有者点击事件
     */
    private void handleTransferInputClick(Player p, String landName, int slot, boolean leftClick) {
        TransferInputState state = pendingTransferInputs.remove(p.getUniqueId());
        if (state == null) return;

        if (state.currentAction == TransferAction.SELECT) {
            if (slot == 11 && leftClick) {
                state.action = TransferAction.ENTER_NAME;
                state.pendingInput = landName;
                p.sendMessage("§e请输入新所有者名称:");
                pendingTransferInputs.put(p.getUniqueId(), state);
                return;
            } else if (slot == 15) {
                closeInventorySilently(p);
                return;
            } else if (slot == 22) {
                openLandManage(p, landName);
                return;
            }
        } else if (state.currentAction == TransferAction.ENTER_NAME) {
            // 输入的名字会作为slot传递
            String newName = state.pendingInput;
            if (newName.isEmpty() || newName.length() < 3 || newName.length() > 16) {
                p.sendMessage("§c玩家名格式无效：3-16位英文字母、数字或下划线");
                openTransferLandPanel(p, state.pendingInput);
                return;
            }
            if (!newName.matches("^[a-zA-Z0-9_]+$")) {
                p.sendMessage("§c玩家名格式无效：仅允许英文字母、数字和下划线");
                openTransferLandPanel(p, state.pendingInput);
                return;
            }
            sendTransferRequest(p, state.pendingInput, newName);
        }
    }

    private enum TransferAction {
        SELECT, ENTER_NAME, INPUT_NAME
    }

    private static class TransferInputState {
        TransferAction currentAction;
        String pendingInput;
        TransferAction action;
    }

    private final Map<UUID, TransferInputState> pendingTransferInputs = new HashMap<>();

    /**
     * 发送过户请求到PHP后端
     */
    private void sendTransferRequest(Player p, String landName, String newOwner) {
        // 检查是否有进行中的过户
        WebManager.TransferInfo existing = plugin.webManager.getActiveTransfer(landName);
        if (existing != null && System.currentTimeMillis() < existing.expiresAt) {
            long remain = (existing.expiresAt - System.currentTimeMillis()) / 1000;
            p.sendMessage("§c该领地正在过户冷却中（还剩" + remain + "秒）");
            openTransferLandPanel(p, landName);
            return;
        }

        // 构建HTTP请求
        String urlStr = plugin.webManager.getWebBaseUrl() + "/api/land_api.php?action=transfer_land&land=" + landName + "&new_owner=" + newOwner + "&secret=" + plugin.webManager.getSecretKey();

        try {
            java.net.URL url = new java.net.URL(urlStr);
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);

            String body = "land=" + java.net.URLEncoder.encode(landName, "UTF-8")
                    + "&new_owner=" + java.net.URLEncoder.encode(newOwner, "UTF-8");
            java.io.OutputStream os = conn.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.flush();
            os.close();

            int responseCode = conn.getResponseCode();
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(conn.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();

            String response = sb.toString();
            conn.disconnect();

            if (responseCode == 200) {
                // 简单解析响应（假设是JSON）
                if (response.contains("\"success\":true")) {
                    p.sendMessage("§a过户请求已提交，等待验证中...");
                    // ★ 可点击取消超链接
                    p.sendMessage(Component.empty()
                            .append(Component.text("§c[点击取消过户] "))
                            .hoverEvent(HoverEvent.showText(Component.text("§c点击取消领地 §e" + landName + " §c的过户")))
                            .clickEvent(ClickEvent.runCommand("/protect canceltransfer " + landName))
                    );
                } else {
                    p.sendMessage("§c过户失败: " + response);
                }
            } else {
                p.sendMessage("§c连接PHP后端失败，HTTP " + responseCode);
            }
        } catch (Exception e) {
            p.sendMessage("§c过户请求发送失败: " + e.getMessage());
        }

        openTransferLandPanel(p, landName);
    }

    /**
     * 取消过户（关闭冷却期的进行中过户）
     */
    private void cancelTransfer(Player p, String landName) {
        // 使用WebManager统一取消：回退owner + 通知PHP
        if (plugin.webManager.cancelTransfer(landName, p.getName())) {
            p.sendMessage("§a已取消领地 [§e" + landName + "§a] 的过户冷却");
        } else {
            p.sendMessage("§c没有进行中的过户");
        }
        openTransferLandPanel(p, landName);
    }

    // ==================== 效果管理 GUI ====================

    /**
     * ★ 效果清单唯一来源（2026-10-04 用户要求拆分后集中）
     *
     * <p>此前 {@code openEffectsSelection} 与 {@code getEffectNameBySlot} 各写了一份数组，
     * 两份一旦漂移就会出现「点了没反应 / 槽位对不上」。现统一到这两个常量。</p>
     */
    /** 负面效果：缓慢、中毒、凋零这类会拖垮玩家的效果（用户要求单独一个子菜单）。 */
    private static final String[][] EFFECTS_BAD = {
            {"缓慢", "slowness"}, {"挖掘疲劳", "mining_fatigue"}, {"瞬间伤害", "instant_damage"},
            {"反胃", "nausea"}, {"失明", "blindness"}, {"饥饿", "hunger"},
            {"虚弱", "weakness"}, {"中毒", "poison"}, {"凋零", "wither"},
            {"飘浮", "levitation"}, {"霉运", "unluck"}, {"黑暗", "darkness"},
            {"蓄风", "wind_charged"}, {"盘丝", "weaving"}, {"渗浆", "oozing"}, {"寄生", "infested"}
    };

    /** 中性效果：不吉不利也不算增益，单列一档。 */
    private static final String[][] EFFECTS_NEUTRAL = {
            {"不祥之兆", "bad_omen"}, {"袭击之兆", "raid_omen"}, {"试炼之兆", "trial_omen"}
    };

    /** 增益效果：全部正面效果（用户要求「增益效果只归纳增益」）。 */
    private static final String[][] EFFECTS_GOOD = {
            {"迅捷", "speed"}, {"急迫", "haste"}, {"力量", "strength"},
            {"瞬间治疗", "instant_health"}, {"跳跃提升", "jump_boost"}, {"生命恢复", "regeneration"},
            {"抗性提升", "resistance"}, {"抗火", "fire_resistance"}, {"水下呼吸", "water_breathing"},
            {"隐身", "invisibility"}, {"夜视", "night_vision"}, {"发光", "glowing"},
            {"生命提升", "health_boost"}, {"伤害吸收", "absorption"}, {"饱和", "saturation"},
            {"幸运", "luck"}, {"村庄英雄", "hero_of_the_village"}, {"缓降", "slow_falling"},
            {"潮涌能量", "conduit_power"}, {"海豚的恩惠", "dolphins_grace"}
    };

    /**
     * 打开效果管理菜单
     */
    public void openEffectsManagement(Player p, String landName, int subPage) {
        managingLand.put(p.getUniqueId(), landName);

        AreaProtection.AreaConfig land = areaProtect.getLand(landName);
        if (land == null) {
            p.sendMessage("§c领地不存在: " + landName);
            return;
        }

        // ========== 子菜单1：开关管理 ==========
        if (subPage == 1) {
            Inventory inv = Bukkit.createInventory(null, 54, "§b§l效果管理 - " + landName);

            // ★ 槽位布局（2026-10-04 修正）：原实现 11/13 各被两个按钮占用，
            //   后写的「添加增益」「添加负面」把「清除所有负面」「禁止所有效果」直接覆盖掉了。
            //   现在 11~15 连排五格，与 handleEffectsManagementClick 的分发一一对应。
            // 11 全清负面效果
            Material clearAllMat = land.clearAllBadEffects ? Material.LIME_DYE : Material.GRAY_DYE;
            inv.setItem(11, createItem(clearAllMat, "§e§l清除所有负面效果",
                    "§7当前: " + (land.clearAllBadEffects ? "§a已开启" : "§c已关闭"),
                    "§7进入领地时清除所有负面/中性药水效果",
                    "",
                    "§e点击切换"));

            // 12 禁止所有效果
            Material denyAllMat = land.denyAllEffects ? Material.RED_DYE : Material.GRAY_DYE;
            inv.setItem(12, createItem(denyAllMat, "§e§l禁止所有效果",
                    "§7当前: " + (land.denyAllEffects ? "§a已开启" : "§c已关闭"),
                    "§7进入领地时禁止接收所有药水效果",
                    "",
                    "§e点击切换"));

            // 13 单清指定效果
            inv.setItem(13, createItem(Material.MAGMA_CREAM, "§b§l单清指定效果",
                    "§7当前列表: §f" + land.clearEffects.size() + " 个效果",
                    "§7进入领地时清除玩家身上的这些效果",
                    "",
                    "§e点击查看/编辑"));

            // 14 添加增益效果（只放正面效果）
            inv.setItem(14, createItem(Material.BREWING_STAND, "§a§l添加增益效果",
                    "§7当前增益: §f" + land.giveEffects.size() + " 个",
                    "§7只列正面效果（力量、抗性、跳跃提升…）",
                    "§7等级上限按原版生存可获取档位封顶",
                    "",
                    "§e点击查看/编辑"));

            // 15 添加负面效果（独立子菜单，2026-10-04 用户要求拆出）
            inv.setItem(15, createItem(Material.WITHER_SKELETON_SKULL, "§c§l添加负面效果",
                    "§7当前负面: §f" + land.badEffects.size() + " 个",
                    "§7缓慢、中毒、凋零、虚弱、蓄风…",
                    "§7含不祥之兆等中性效果，不与增益混排",
                    "",
                    "§e点击查看/编辑"));

            // 返回
            inv.setItem(48, createItem(Material.ARROW, "§c§l返回管理领地", ""));

            p.openInventory(inv);
        }

        // ========== 子菜单2：单清效果列表 ==========
        else if (subPage == 2) {
            Inventory inv = Bukkit.createInventory(null, 54, "§b§l单清效果 - " + landName);

            if (land.clearEffects.isEmpty()) {
                inv.setItem(22, createItem(Material.BARRIER, "§7§l暂无清除效果",
                        "§7使用快捷指令添加: /protect cli effectsclearadd <效果名>",
                        "",
                        "§e效果名可使用中文（如：缓慢、中毒）"));
            } else {
                for (int i = 0; i < Math.min(land.clearEffects.size(), 36); i++) {
                    String eff = land.clearEffects.get(i);
                    inv.setItem(i, createItem(Material.MAGMA_CREAM, "§f" + eff,
                            "§7点击移除此清除效果",
                            "§e序号: " + (i + 1)));
                }
            }

            inv.setItem(48, createItem(Material.ARROW, "§c§l返回效果管理", ""));
            inv.setItem(53, createItem(Material.BOOK, "§a§l添加效果",
                    "§7点击选择要清除的效果"));

            p.openInventory(inv);
        }

        // ========== 子菜单3：增益效果列表（只列正面效果） ==========
        else if (subPage == 3) {
            Inventory inv = Bukkit.createInventory(null, 54, "§b§l增益效果 - " + landName);

            if (land.giveEffects.isEmpty()) {
                inv.setItem(22, createItem(Material.BARRIER, "§7§l暂无增益效果",
                        "§7使用快捷指令添加: /protect cli effectsaddadd <效果名> [等级] [秒数]",
                        "",
                        "§e示例: /protect cli effectsaddadd 力量 2 300"));
            } else {
                for (int i = 0; i < Math.min(land.giveEffects.size(), 36); i++) {
                    String[] eff = land.giveEffects.get(i);
                    String desc = eff[0] + (eff.length > 1 ? " Lv" + eff[1] : "") + (eff.length > 2 ? " " + eff[2] + "秒" : "");
                    inv.setItem(i, createItem(Material.GOLDEN_CARROT, "§a" + desc,
                            "§7点击移除此增益效果",
                            "§e序号: " + (i + 1),
                            "§7等级上限: §fLv" + areaProtect.getEffectLevelCap(eff[0], land.owner)));
                }
            }

            inv.setItem(48, createItem(Material.ARROW, "§c§l返回效果管理", ""));
            inv.setItem(53, createItem(Material.BOOK, "§a§l添加增益",
                    "§7点击选择要添加的增益效果"));

            p.openInventory(inv);
        }

        // ========== 子菜单4：负面效果列表（2026-10-04 从增益里拆出） ==========
        else if (subPage == 4) {
            Inventory inv = Bukkit.createInventory(null, 54, "§c§l负面效果 - " + landName);

            if (land.badEffects.isEmpty()) {
                inv.setItem(22, createItem(Material.BARRIER, "§7§l暂无负面效果",
                        "§7使用快捷指令添加: /protect cli effectsbadadd <效果名> [等级] [秒数]",
                        "",
                        "§e示例: /protect cli effectsbadadd 缓慢 1 300"));
            } else {
                for (int i = 0; i < Math.min(land.badEffects.size(), 36); i++) {
                    String[] eff = land.badEffects.get(i);
                    String desc = eff[0] + (eff.length > 1 ? " Lv" + eff[1] : "") + (eff.length > 2 ? " " + eff[2] + "秒" : "");
                    inv.setItem(i, createItem(Material.WITHER_SKELETON_SKULL, "§c" + desc,
                            "§7点击移除此负面效果",
                            "§e序号: " + (i + 1),
                            "§7等级上限: §fLv" + areaProtect.getEffectLevelCap(eff[0], land.owner)));
                }
            }

            inv.setItem(48, createItem(Material.ARROW, "§c§l返回效果管理", ""));
            inv.setItem(53, createItem(Material.BOOK, "§c§l添加负面",
                    "§7点击选择要添加的负面效果"));

            p.openInventory(inv);
        }
    }

    /**
     * 处理效果管理GUI点击事件
     */
    private void handleEffectsManagementClick(Player p, int raw, int subPage, String landName) {
        AreaProtection.AreaConfig land = areaProtect.getLand(landName);
        if (land == null) return;

        // 子菜单1：开关管理
        if (subPage == 1) {
            if (raw == 11) {
                // 切换清除所有负面效果
                land.clearAllBadEffects = !land.clearAllBadEffects;
                areaProtect.saveAreaToDb(land);
                openEffectsManagement(p, landName, 1);
            } else if (raw == 12) {
                // 切换禁止所有效果
                land.denyAllEffects = !land.denyAllEffects;
                areaProtect.saveAreaToDb(land);
                openEffectsManagement(p, landName, 1);
            } else if (raw == 13) {
                // 打开单清效果列表
                openEffectsManagement(p, landName, 2);
            } else if (raw == 14) {
                // 打开增益效果列表（只列正面效果）
                openEffectsManagement(p, landName, 3);
            } else if (raw == 15) {
                // 打开负面效果列表（2026-10-04 从增益拆出）
                openEffectsManagement(p, landName, 4);
            } else if (raw == 48) {
                // 返回管理领地
                openLandManage(p, landName);
            }
        }
        // 子菜单2：单清效果列表
        else if (subPage == 2) {
            if (raw < land.clearEffects.size()) {
                // 移除单清效果
                String removed = land.clearEffects.remove(raw);
                areaProtect.saveAreaToDb(land);
                p.sendMessage("§a§l[效果管理] §f已移除清除效果: §e" + removed);
                openEffectsManagement(p, landName, 2);
            } else if (raw == 48) {
                openEffectsManagement(p, landName, 1);
            } else if (raw == 53) {
                // 打开效果选择列表
                openEffectsSelection(p, landName, "clear", 2);
            }
        }
        // 子菜单3：增益效果列表
        else if (subPage == 3) {
            if (raw < land.giveEffects.size()) {
                // 移除增益效果
                String[] removed = land.giveEffects.remove(raw);
                String desc = removed[0] + (removed.length > 1 ? " Lv" + removed[1] : "") + (removed.length > 2 ? " " + removed[2] + "秒" : "");
                areaProtect.saveAreaToDb(land);
                p.sendMessage("§a§l[效果管理] §f已移除增益效果: §a" + desc);
                openEffectsManagement(p, landName, 3);
            } else if (raw == 48) {
                openEffectsManagement(p, landName, 1);
            } else if (raw == 53) {
                // 打开增益效果选择列表（只列正面效果）
                openEffectsSelection(p, landName, "give", 3);
            }
        }
        // 子菜单4：负面效果列表（2026-10-04 从增益拆出）
        else if (subPage == 4) {
            if (raw < land.badEffects.size()) {
                // 移除负面效果
                String[] removed = land.badEffects.remove(raw);
                String desc = removed[0] + (removed.length > 1 ? " Lv" + removed[1] : "") + (removed.length > 2 ? " " + removed[2] + "秒" : "");
                areaProtect.saveAreaToDb(land);
                p.sendMessage("§c§l[效果管理] §f已移除负面效果: §c" + desc);
                openEffectsManagement(p, landName, 4);
            } else if (raw == 48) {
                openEffectsManagement(p, landName, 1);
            } else if (raw == 53) {
                // 打开负面效果选择列表
                openEffectsSelection(p, landName, "bad", 4);
            }
        }
    }

    /**
     * 打开效果选择列表（可点击选择）
     *
     * <p>2026-10-04 用户要求：增益只列增益、负面单独一个子菜单，
     * 原来三种混排在一页里，加错效果很难发现。现按 {@code type} 分类只列对应档位。</p>
     *
     * @param type "clear"=单清指定效果（负面+中性+正面全列）、
     *             "give"=增益效果（只列正面）、
     *             "bad"=负面效果（只列负面+中性）
     * @param returnSubPage 返回时的子菜单页码
     */
    private void openEffectsSelection(Player p, String landName, String type, int returnSubPage) {
        AreaProtection.AreaConfig land = areaProtect.getLand(landName);
        if (land == null) return;

        String title;
        if ("bad".equals(type)) {
            title = "§a§l选择负面效果 - " + landName;
        } else if ("give".equals(type)) {
            title = "§a§l选择增益效果 - " + landName;
        } else {
            title = "§a§l选择效果 - " + landName;
        }
        Inventory inv = Bukkit.createInventory(null, 54, title);

        // 按用途决定列出哪些档位
        boolean isClear = "clear".equals(type);
        boolean isGive = "give".equals(type);
        boolean isBad = "bad".equals(type);
        // 单清：三种都列（这是"移除指定效果"，语义与增益/负面无关，保持原样）
        // 增益：只列正面；负面：列负面+中性
        boolean showBad = isClear || isBad;
        boolean showNeutral = isClear || isBad;
        boolean showGood = isClear || isGive;

        int slot = 0;
        String[][] badEffects = showBad ? EFFECTS_BAD : new String[0][];
        String[][] neutralEffects = showNeutral ? EFFECTS_NEUTRAL : new String[0][];
        String[][] goodEffects = showGood ? EFFECTS_GOOD : new String[0][];

        // 负面效果
        for (String[] eff : badEffects) {
            if (slot >= 45) break;
            boolean alreadyInList = isClear && land.clearEffects.contains(eff[0]);
            Material mat = alreadyInList ? Material.GRAY_DYE : Material.RED_DYE;
            String name = alreadyInList ? "§7" + eff[0] + " (已添加)" : "§c" + eff[0];
            inv.setItem(slot, createItem(mat, name,
                    isClear ? "§7点击添加到清除列表" : "§7点击添加到负面效果列表",
                    "§e英文名: " + eff[1],
                    "§7等级上限: §fLv" + areaProtect.getEffectLevelCap(eff[0], land.owner)));
            slot++;
        }

        // 中性效果
        for (String[] eff : neutralEffects) {
            if (slot >= 45) break;
            boolean alreadyInList = isClear && land.clearEffects.contains(eff[0]);
            Material mat = alreadyInList ? Material.GRAY_DYE : Material.YELLOW_DYE;
            String name = alreadyInList ? "§7" + eff[0] + " (已添加)" : "§e" + eff[0];
            inv.setItem(slot, createItem(mat, name,
                    isClear ? "§7点击添加到清除列表" : "§7点击添加到负面效果列表",
                    "§e英文名: " + eff[1],
                    "§7等级上限: §fLv" + areaProtect.getEffectLevelCap(eff[0], land.owner)));
            slot++;
        }

        // 正面效果
        for (String[] eff : goodEffects) {
            if (slot >= 45) break;
            boolean alreadyInList = isClear && land.clearEffects.contains(eff[0]);
            Material mat = alreadyInList ? Material.GRAY_DYE : Material.LIME_DYE;
            String name = alreadyInList ? "§7" + eff[0] + " (已添加)" : "§a" + eff[0];
            inv.setItem(slot, createItem(mat, name,
                    isClear ? "§7点击添加到清除列表" : "§7点击添加到增益效果列表",
                    "§e英文名: " + eff[1],
                    "§7等级上限: §fLv" + areaProtect.getEffectLevelCap(eff[0], land.owner)));
            slot++;
        }

        // 返回按钮
        inv.setItem(48, createItem(Material.ARROW, "§c§l返回", ""));

        p.openInventory(inv);

        // 存储选择状态
        pendingEffectSelection.put(p.getUniqueId(), new EffectSelectionState(landName, type, returnSubPage));
    }

    // 效果选择状态
    private final java.util.Map<java.util.UUID, EffectSelectionState> pendingEffectSelection = new java.util.HashMap<>();

    private static class EffectSelectionState {
        final String landName;
        final String type;
        final int returnSubPage;

        EffectSelectionState(String landName, String type, int returnSubPage) {
            this.landName = landName;
            this.type = type;
            this.returnSubPage = returnSubPage;
        }
    }
}
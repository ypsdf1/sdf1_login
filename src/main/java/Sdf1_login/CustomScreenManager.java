package Sdf1_login;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerChatEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 用户协议 & 公告送达（第125批）
 *
 * 核心功能：
 * - 玩家上线时扫描「用户协议/签收回执/」和「公告/自定义屏幕/签收回执/」目录
 * - 用户协议：所有 .md 对全服玩家生效（全局协议），签收回执 = 玩家名.md
 * - 公告：按 玩家名.标题.md 匹配，签收回执 = 原文件名
 * - GUI：2 按钮（签收/拒签）+ 书与笔（完整协议塞入书页），死循环弹窗强制表态
 * - 签收 → 落盘回执单；拒签 → 二次弹窗确认 → 执行拒签动作（del/rm/kick/ban/banip）
 * - Geyser 基岩版玩家 → GUI（书与笔）；Java 版 → GUI（统一逻辑）
 */
public class CustomScreenManager implements Listener {

    private final JavaPlugin plugin;
    private final DenyListManager denyListManager;
    private final Map<UUID, PendingSign> pendingSigs = new ConcurrentHashMap<>();
    private final Map<UUID, String> draftSignatures = new ConcurrentHashMap<>();
    // ★ 125 续15d 知情同意门控：记录"已点过查看协议原文"的玩家UUID。
    //   基岩版签收前必须命中此集合（未查看原文拒签收）——堵"没读协议就盲签"的冒名顶替/侥幸路径。
    private final Set<UUID> readAgreement = java.util.concurrent.ConcurrentHashMap.newKeySet();

    // 目录常量
    private static final String AGREEMENT_DIR = "用户协议";
    private static final String NOTIFICATION_DIR = "公告/自定义屏幕";
    private static final String ACK_DIR_AGREEMENT = AGREEMENT_DIR + "/签收回执";
    private static final String ACK_DIR_NOTIFICATION = NOTIFICATION_DIR + "/签收回执";

    // 正则：玩家.标题.md
    private static final Pattern FILENAME_PATTERN = Pattern.compile("^(.+)\\.(.+\\.md)$");

    // action.json 正则：提取 deny 动作
    private static final Pattern ACTION_PATTERN = Pattern.compile(
            "\"deny\"\\s*:\\s*(?:\"([a-z]+)\"|\\{[^}]*\"action\"\\s*:\\s*\"([a-z]+)\")", Pattern.DOTALL);

    public CustomScreenManager(JavaPlugin plugin) {
        this.plugin = plugin;
        this.denyListManager = new DenyListManager(plugin);
        Bukkit.getPluginManager().registerEvents(this, plugin);
        plugin.getLogger().info("[自定义屏幕] 管理器已注册（用户协议 & 公告送达）");
    }

    /**
     * ★ 125 续15c 协议回执锁（/reg 前置校验）：
     * 该玩家是否存在「有用户协议文件但缺签收回执」——即侥幸绕过了自定义屏幕（拒签删号后
     * 同会话直接 /reg，未重进、未过协议弹窗）。命中则 Main 的 /reg 必须拒绝注册并重新弹屏。
     *
     * 判定：用户协议目录（AGREEMENT_DIR）下存在任意 .md，且 该玩家名.md 的签收回执不存在/为空。
     * 只要有一个全局协议未签，就视为"侥幸绕过"（全局协议对全服玩家强制生效）。
     */
    public boolean hasUnsignedAgreement(Player p) {
        if (p == null) return false;
        String name = p.getName();
        File agrDir = new File(plugin.getDataFolder(), AGREEMENT_DIR);
        if (!agrDir.exists() || !agrDir.isDirectory()) return false;
        File[] files = agrDir.listFiles((d, n) -> n.endsWith(".md"));
        if (files == null || files.length == 0) return false; // 无协议文件 → 不锁
        // 全局协议回执 = 玩家名.md（任意一个协议未签即锁；一个全局协议足够，不叠加）
        File ackDir = new File(plugin.getDataFolder(), ACK_DIR_AGREEMENT);
        File ackFile = new File(ackDir, name + ".md");
        return !ackFile.exists() || ackFile.length() == 0;
    }

    /**
     * ★ 125 续15e "第一道闸就干活"：签名乱写（不匹配）的玩家送客。
     * 语义：闲杂人员（乱写签名/拒签）过不了协议门禁 → 立即 kick，不让他们在楼里自由活动。
     * 重进后可 /reg 重新注册（15c 回执锁保证没签协议不能注册），再走协议流程。
     */
    private void kickUnsignedPlayer(Player p, String badSig, String reason) {
        pendingSigs.remove(p.getUniqueId());
        draftSignatures.remove(p.getUniqueId());
        readAgreement.remove(p.getUniqueId());
        String msg = "§c§l[用户协议] §f" + reason + "。"
                + "§f签名「" + badSig + "」与您的游戏ID（" + p.getName() + "）不匹配，已被送客。"
                + "§f请重新进入服务器，执行 §l/reg §f注册并正确签收用户协议后方可进入。";
        p.kick(Component.text(msg));
        plugin.getLogger().warning("[自定义屏幕] 玩家 " + p.getName() + " 送客（" + reason + "，签名=" + badSig + "）");
    }

    /**
     * ★ 125 续15c：强制重弹该玩家的用户协议自定义屏幕（供 /reg 被回执锁拦截后调用）。
     * 复用 checkAndShowPending 的弹窗逻辑（基岩版 GUI / Java 版 Dialog）。
     */
    public void forceShowAgreement(Player p) {
        try {
            checkAndShowPending(p);
        } catch (Exception ex) {
            plugin.getLogger().warning("[自定义屏幕] " + p.getName() + " 强制重弹协议异常: " + ex.getMessage());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        // 延迟 3 秒再弹（让玩家先完成加载/传送/聊天）
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            try {
                checkAndShowPending(p);
            } catch (Exception ex) {
                plugin.getLogger().warning("[自定义屏幕] " + p.getName() + " 检查待签收通知异常: " + ex.getMessage());
            }
        }, 60L); // 3 秒
    }

    /**
     * ★ 12-02 用户定调（拒签名单提前拦截）：玩家进入服务器【之前】就拦住——
     *   AsyncPlayerPreLoginEvent 阶段命中 用户协议/deny.json 拒签名单 → 直接 disallow，
     *   服务端不为其分配世界/区块（进写字楼前拦住，而不是进了楼保安睁一只眼闭一只眼
     *   被人提醒了才送客）。deny.json 由 DenyListManager 懒重载（指纹判变）。
     *   进服后的 checkAndShowPending 门禁保留作兜底（deny.json 热更时在线玩家下次进服仍拦）。
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent e) {
        if (denyListManager == null) return;
        try {
            if (!denyListManager.isDeniedName(e.getName())) return;
            e.disallow(AsyncPlayerPreLoginEvent.Result.KICK_BANNED,
                    Component.text("您已拒签用户协议，无法进入服务器。如有疑问请联系管理员。"));
            plugin.getLogger().info("[自定义屏幕] 预登录拦截拒签名单玩家: " + e.getName()
                    + "（进服前拦截，不分配世界）");
        } catch (Throwable t) {
            plugin.getLogger().warning("[自定义屏幕] 预登录拦截异常: " + t.getMessage());
        }
    }

    /**
     * 检查玩家是否有未签收的通知/协议，有则弹出自定义屏幕。
     * 基岩版（Geyser）→ GUI 确认；Java 版 → GUI 确认（统一逻辑，死循环弹窗）。
     *
     * 用户协议目录：所有 .md 文件对全服玩家生效（全局协议），签收回执 = 玩家名.md。
     * 公告/自定义屏幕目录：按 玩家名.标题.md 匹配，签收回执 = 玩家名.标题.md。
     */
    private void checkAndShowPending(Player p) {
        // ★ 125 续15l-2 拒签集合门禁：命中 用户协议/deny.json 或 ban/通配封禁.json 的玩家
        //   不弹任何自定义屏幕，直接按正常拒签话术踢出（沿用 用户协议/action.json 的 denyAction，默认 kick）。
        if (denyListManager != null && denyListManager.isDenied(p)) {
            plugin.getLogger().info("[自定义屏幕] " + p.getName() + " 命中 用户协议/deny.json 拒签名单，不弹屏，直接踢出");
            String deny = loadAgreementDenyAction();
            kickByDenyAction(p, deny, false);
            pendingSigs.remove(p.getUniqueId());
            draftSignatures.remove(p.getUniqueId());
            return;
        }

        String name = p.getName();

        // 1. 扫描用户协议目录（全局协议：所有 .md 对所有玩家生效）
        File agrDir = new File(plugin.getDataFolder(), AGREEMENT_DIR);
        File ackDirAgr = new File(plugin.getDataFolder(), ACK_DIR_AGREEMENT);
        ensureDir(ackDirAgr);

        // 2. 扫描公告/自定义屏幕目录（按玩家名匹配）
        File notiDir = new File(plugin.getDataFolder(), NOTIFICATION_DIR);
        File ackDirNoti = new File(plugin.getDataFolder(), ACK_DIR_NOTIFICATION);
        ensureDir(ackDirNoti);

        // 找该玩家所有待签收文件
        String[] agrFiles = findGlobalPendingFiles(agrDir, name);
        String[] notiFiles = findPlayerPendingFiles(notiDir, name);

        if (agrFiles.length == 0 && notiFiles.length == 0) {
            plugin.getLogger().info("[自定义屏幕] " + name + " 无待签收（全局协议=" + agrFiles.length + " 玩家通知=" + notiFiles.length + "）");
            return; // 无待签收
        }

        // ★ 125 续15l-1 签收顺序铁律：用户协议（agrFiles）严格优先于自定义通知（notiFiles）。
        //   合并后取第一个未签收的作为主弹窗；agrFiles 已排前，故玩家先签用户协议，
        //   签完 handleAccept 会重新调用 checkAndShowPending 自动弹出剩余的自定义通知。
        String[] all = new String[agrFiles.length + notiFiles.length];
        System.arraycopy(agrFiles, 0, all, 0, agrFiles.length);
        System.arraycopy(notiFiles, 0, all, agrFiles.length, notiFiles.length);

        // 取第一个未签收的作为主弹窗（一次只弹一个）
        String pendingFile = all[0];
        boolean isGlobal = pendingFile.contains(AGREEMENT_DIR);
        String ackDir = isGlobal ? ACK_DIR_AGREEMENT : ACK_DIR_NOTIFICATION;

        // 检查签收回执是否已存在
        // 全局协议：签收回执文件名 = 玩家名.md
        // 玩家通知：签收回执文件名 = 原文件名（玩家名.标题.md）
        String fileName = new File(pendingFile).getName();
        String ackFileName = isGlobal ? name + ".md" : fileName;
        File ackFile = new File(new File(plugin.getDataFolder(), ackDir), ackFileName);
        if (ackFile.exists() && ackFile.length() > 0) {
            plugin.getLogger().info("[自定义屏幕] " + name + " 已签收 " + ackFileName + "，跳过弹窗");
            return; // 已签收
        }

        plugin.getLogger().info("[自定义屏幕] " + name + " 待签收: " + pendingFile + " (ack=" + ackFileName + ")");

        // 读取通知内容
        String content;
        try {
            content = new String(Files.readAllBytes(Paths.get(pendingFile)));
        } catch (IOException ex) {
            plugin.getLogger().warning("[自定义屏幕] 读取 " + pendingFile + " 失败: " + ex.getMessage());
            return;
        }

        // 提取动作配置
        ActionConfig actions = parseActionConfig(content, fileName);

        // ★ 125 续15i：展示正文剥离内嵌 JSON 动作配置块（元数据不进玩家视野）
        String displayContent = stripJsonBlock(content);

        // 基岩版走 GUI（书与笔），Java 版也走 GUI（统一逻辑，死循环弹窗）
        if (isBedrock(p)) {
            showBedrockSign(p, pendingFile, ackFileName, displayContent, actions);
        } else {
            showCustomScreen(p, pendingFile, ackFileName, displayContent, actions);
        }
    }

    /**
     * 全局协议：目录下所有 .md 文件对所有玩家生效。
     * 签收回执 = 玩家名.md（一个玩家一个文件）。
     */
    private String[] findGlobalPendingFiles(File dir, String playerName) {
        if (!dir.exists() || !dir.isDirectory()) return new String[0];
        File[] files = dir.listFiles((d, n) -> n.endsWith(".md"));
        if (files == null || files.length == 0) return new String[0];

        File ackDir = new File(plugin.getDataFolder(), ACK_DIR_AGREEMENT);
        if (!ackDir.exists()) ensureDir(ackDir);

        java.util.List<String> pending = new java.util.ArrayList<>();
        for (File f : files) {
            String ackName = playerName + ".md"; // 全局协议：回执文件名 = 玩家名.md
            File ackFile = new File(ackDir, ackName);
            if (!ackFile.exists() || ackFile.length() == 0) {
                pending.add(f.getAbsolutePath());
                break; // 一个全局协议足够，不叠加
            }
        }
        return pending.toArray(new String[0]);
    }

    /**
     * 玩家通知：按 {玩家名}.*.md 匹配，签收回执 = 原文件名。
     */
    private String[] findPlayerPendingFiles(File dir, String playerName) {
        if (!dir.exists() || !dir.isDirectory()) return new String[0];
        File[] files = dir.listFiles((d, n) -> n.startsWith(playerName + ".") && n.endsWith(".md"));
        if (files == null || files.length == 0) return new String[0];

        File ackDir = new File(plugin.getDataFolder(), ACK_DIR_NOTIFICATION);
        if (!ackDir.exists()) ensureDir(ackDir);

        java.util.List<String> pending = new java.util.ArrayList<>();
        for (File f : files) {
            String ackName = f.getName();
            File ackFile = new File(ackDir, ackName);
            if (!ackFile.exists() || ackFile.length() == 0) {
                pending.add(f.getAbsolutePath());
            }
        }
        return pending.toArray(new String[0]);
    }

    private void ensureDir(File dir) {
        if (!dir.exists()) dir.mkdirs();
    }

    /**
     * ★ 125 续15i：剥离 markdown 内嵌 ```json ... ``` 块（动作配置），只留正文。
     * 根因：JSON 块（accept/deny 动作配置）是服务端元数据，不该出现在玩家看到的 GUI 正文/书里。
     * 截图1 铁证：2111.测试1 的 JSON 块「```json {"accept":"","deny":"kick"}```」直接渲染在 GUI 正文里。
     * 解析配置用原文（parseActionConfig 在剥离前调用），展示用剥离后正文，二者解耦。
     */
    private String stripJsonBlock(String raw) {
        if (raw == null) return null;
        // 删除 ```json ... ``` 块（含围栏行），保留其余正文
        // ★ 12-04：闭围栏缺失时剥到文末（容错缺尾围栏——生产实锤 jia_nan.md，
        //   否则 JSON 配置会泄漏进玩家视野的 GUI 正文/书里）。
        String stripped = raw.replaceAll("(?s)```\\s*json\\s*\\n[\\s\\S]*?(?:```|$)", "");
        // 清理剥离后多余的空行（连续 3 个以上换行压成 2 个）
        stripped = stripped.replaceAll("\\n{3,}", "\n\n");
        return stripped.trim();
    }

    /**
     * 判断是否为基岩版玩家（Geyser 代理）。
     */
    private boolean isBedrock(Player p) {
        try {
            org.bukkit.plugin.Plugin geyser = Bukkit.getPluginManager().getPlugin("Geyser-Spigot");
            if (geyser == null || !geyser.isEnabled()) {
                geyser = Bukkit.getPluginManager().getPlugin("Geyser");
                if (geyser == null || !geyser.isEnabled()) return false;
            }
            Class<?> apiClass = Class.forName("org.geysermc.geyser.api.GeyserApi");
            java.lang.reflect.Method apiMethod = apiClass.getMethod("api");
            Object api = apiMethod.invoke(null);
            java.lang.reflect.Method isBedrock = apiClass.getMethod("isBedrockPlayer", UUID.class);
            return (boolean) isBedrock.invoke(api, p.getUniqueId());
        } catch (Exception ex) {
            return false; // Geyser 未安装或非基岩版
        }
    }

    /**
     * 基岩版玩家：自定义 GUI 确认（书与笔完整协议 + 签收/拒签按钮）。
     * 死循环弹窗：关闭即重弹，必须表态（签收或拒签）。
     */
    private void showBedrockSign(Player p, String pendingFile, String ackFileName, String content, ActionConfig actions) {
        PendingSign ps = new PendingSign(pendingFile, ackFileName, content, actions, actions.fromJsonBlock);
        pendingSigs.put(p.getUniqueId(), ps);

        // ══ 125 续15 修复 Bug1（基岩版按钮无效）：标题用纯 ASCII "AGREEMENT_SIGN" ══
        // 根因：Geyser 转发 Inventory GUI 正常（TPA 的"传送系统"基岩版可点），唯独用户协议 GUI 按钮无效——
        // 真因是旧标题 "§6【待签收】" 的中文方括号【】在基岩版渲染成 ?（k_10 帧 tooltip 的问号），
        // 导致 onInventoryClickGUI 的 title 匹配永远失败。纯 ASCII 标题在基岩版不变形，与
        // TPA 的"§6§l传送系统"同属"固定标题精确 equals"范本。
        // 同时去掉"右键书写签名"依赖（基岩版 BOOK 交互不可靠）：签收直接 handleAccept(玩家名兜底)，
        // 拒签进二次确认 GUI（同为 ASCII 标题）。
        org.bukkit.inventory.Inventory gui = Bukkit.createInventory(null, 9, "AGREEMENT_SIGN");

        // slot 3: 查看协议原文（书写/成书，点击打开书读全文）★ 125 续15l-5
        // Paper 26.3 里 Material.BOOK 的 ItemMeta 不是 BookMeta（新 NBT 体系），instanceof 恒 false。
        // 改用 Material.WRITTEN_BOOK（同 WebManager 小票范式）强转 BookMeta + Player.openBook。
        ItemStack readItem = new ItemStack(Material.WRITTEN_BOOK, 1);
        readItem.setItemMeta(buildMeta(Material.WRITTEN_BOOK, "§e§l📖 查看协议原文", "点击打开协议全文，阅读后再签收。未查看原文无法签收。"));
        gui.setItem(3, readItem);

        // slot 4: 签收（绿）
        ItemStack signItem = new ItemStack(Material.LIME_STAINED_GLASS_PANE, 1);
        signItem.setItemMeta(buildMeta(Material.LIME_STAINED_GLASS_PANE, "§a§l✔ 签收", "已查看原文后点此确认签收（以您的游戏ID「" + p.getName() + "」作为签名落盘回执）"));
        gui.setItem(4, signItem);

        // slot 5: 拒签（红）
        ItemStack denyItem = new ItemStack(Material.RED_STAINED_GLASS_PANE, 1);
        denyItem.setItemMeta(buildMeta(Material.RED_STAINED_GLASS_PANE, "§c§l✘ 拒签", "点击拒绝（将执行 " + ps.actions.denyAction + " 动作）"));
        gui.setItem(5, denyItem);

        p.openInventory(gui);
        p.sendMessage(Component.text("§6【基岩版签收】点 📖查看协议原文 阅读全文，再点绿色按钮签收（以游戏ID「" + p.getName() + "」为签名），点红色按钮拒签。"));
        p.sendMessage(Component.text("§e未查看原文无法签收。"));
    }

    /**
     * ★ 125 续15l-7d：供 RulesCLIManager（/rules 命令路径）复用本类的贪心 380 分页。
     * 与 GUI 书与笔 slot 3 同一条分页逻辑，避免 /rules 与 GUI 成书页数不一致。
     */
    public org.bukkit.inventory.ItemStack buildBookItem(String content, String fileName) {
        return createBookItem(content, fileName);
    }

    /**
     * 创建书与笔（含完整协议内容）。
     * ★ 125 续15l-7 成书分页（Material.WRITTEN_BOOK + 封页补肉 + 去 markdown + 贪心语义分页）：
     * 1. 使用 Material.WRITTEN_BOOK（同 WebManager 小票范式），BookMeta 强转 + Player.openBook 正常；
     * 2. 正文先去 markdown 标记（#、**、__、*、`、>、```），保留文字；
     * 3. 封页 = 标题 + 正文前 ~350 字（避免一页只有一句话的稀疏感）；
     * 4. 正文按「段落 + 贪心填充」分页：尽量写满 ~380 字符，段落放不下则找语义边界截断。
     * ★ 125 续15l-7f 修复：fileName 可能是回执路径（用户协议/签收回执/2111.md），
     *   封页标题改用协议内容第一行（如「草原探险服务器玩家用户协议」）而非回执文件名。
     */
    private ItemStack createBookItem(String content, String fileName) {
        org.bukkit.inventory.ItemStack book = new org.bukkit.inventory.ItemStack(Material.WRITTEN_BOOK, 1);
        org.bukkit.inventory.meta.ItemMeta meta = book.getItemMeta();
        if (!(meta instanceof org.bukkit.inventory.meta.BookMeta)) {
            return book;
        }
        org.bukkit.inventory.meta.BookMeta bookMeta = (org.bukkit.inventory.meta.BookMeta) meta;

        // ★ 15l-7i（用户定调）：封页不放文件名/标题，整本书直接是协议全文。
        //   封页 = 正文前 ~380 字（贪心填充），避免封页只有一行的稀疏感。
        bookMeta.setTitle("§6用户协议");
        bookMeta.setAuthor("Sdf1_login");

        String body = content == null ? "" : content.trim();
        // 正文按行规整：去 markdown 残留、压缩空行
        body = markdownToPlain(body);

        java.util.List<String> pages = new java.util.ArrayList<>();

        // ★ 15l-7j 封页补肉：正文前 ~100 字进封页，但必须在语义边界（。！？；\n）处切，
        //   残句续下一页（与正文分页同一套 findSemanticCut 切法）。
        //   ★ 15l-7m 修复：limit 120→100（容差收紧 +10 后最大切点 110 字，安全落 MC
        //   成书 UI 一屏竖排视口 ~130 字内）。旧 120+容差20=140 仍劈「使用/法」。
        //   100 字 + 语义切点（。！？；）+ 残句续下一页，每页保守不劈字。
        //   ★ 15l-7k 的「投票规则详见第六章第3节；」分号容差需求，靠 findSemanticCut 的
        //   容差 limit+10=110 仍能满足（分号若落在 100~110 之间仍纳入切点）。
        // ★ 15m3 回退 15m2 的 cut<60 并入逻辑：封页正常 fill 85（标题+协议目的+长段开头）。
        //   ★ 15m4 封页根治稀疏：旧 findSemanticCut(body,85) 在标题行后 早停到 20 字，
        //   封页只填 20 字孤稀。改贪心 fill 直接取前 85 字（残句续下一页），封页满屏。
        //   正文页仍用 findSemanticCut 语义切（不劈词）。
        if (!body.isEmpty()) {
            // 15m10 封页统一整字符硬切100(封页不再往回扫句末, 与正文页同策略):
            //   先验证"整字符切"会不会断标点。封页/正文页都先歇着句末切点, 纯按字数切。
            int coverLimit = 115;
            // [15m8 句末切点歇着] int best=-1; for(i..) if(。！？；\n){best=i+1;break;}
            // [15m8 句末切点歇着] int cut = (best<55)? Math.min(body.length(),coverLimit) : Math.min(body.length(),best);
            int cut = protectCut(body, Math.min(body.length(), coverLimit));
            pages.add(body.substring(0, cut));
            body = body.substring(cut);
        }

        if (!body.isEmpty()) {
            String[] paragraphs = body.split("\\n");
            StringBuilder page = new StringBuilder();
            for (int i = 0; i < paragraphs.length; i++) {
                String p = paragraphs[i];
                if (p.isEmpty()) {
                    if (page.length() > 60) page.append("\n");
                    continue;
                }

                // 当前页为空：直接开始新段落
                if (page.length() == 0) {
                    if (p.length() > 115) {
                        java.util.List<String> sentences = splitSentences(p);
                        for (String s : sentences) {
                            // ★ 15m：单句本身超 85（长句无句末可拆）→ 硬切 85，残句进下一页
                            while (s.length() > 115) {
                                if (page.length() + 115 + 1 > 115 && page.length() > 0) {
                                    pages.add(page.toString().trim());
                                    page = new StringBuilder();
                                }
                                // 15m28: 115 硬切前套 protectCut, 防劈"第N节/章/条/款"编号
                                int hardCut = protectCut(s, 115);
                                page.append(s.substring(0, hardCut));
                                s = s.substring(hardCut);
                            }
                            if (page.length() + s.length() + 1 > 115 && page.length() > 0) {
                                pages.add(page.toString().trim());
                                page = new StringBuilder();
                            }
                            page.append(s);
                        }
                    } else {
                        page.append(p);
                    }
                    continue;
                }

                // 当前页已有内容：判断段落是否能整段放入
                if (page.length() + p.length() + 1 <= 115) {
                    page.append("\n").append(p);
                    continue;
                }

                // 整段放不进：在「当前页 + 段落」里找语义边界截断
                String candidate = page.toString() + "\n" + p;
                int cut = protectCut(candidate, findSemanticCut(candidate, 115));
                // ★ 15l-7f 修复：不 trim，保留语义边界（。！？；\n）在页内，避免吃掉前面整段
                String firstHalf = candidate.substring(0, cut);
                String secondHalf = candidate.substring(cut);
                // 去掉末尾空白（但不影响中间内容）
                while (firstHalf.endsWith("\n") || firstHalf.endsWith(" ")) firstHalf = firstHalf.substring(0, firstHalf.length() - 1);
                while (secondHalf.startsWith("\n") || secondHalf.startsWith(" ")) secondHalf = secondHead(secondHalf);
                pages.add(firstHalf);
                page = new StringBuilder(secondHalf);

                // 若剩余段仍超页，继续按语义截断或按句拆
                while (page.length() > 115) {
                    int nextCut = protectCut(page.toString(), findSemanticCut(page.toString(), 115));
                    String chunk = page.substring(0, nextCut);
                    String remain = page.substring(nextCut);
                    while (chunk.endsWith("\n") || chunk.endsWith(" ")) chunk = chunk.substring(0, chunk.length() - 1);
                    while (remain.startsWith("\n") || remain.startsWith(" ")) remain = secondHead(remain);
                    pages.add(chunk);
                    page = new StringBuilder(remain);
                }
                if (page.length() == 0 && i + 1 < paragraphs.length) {
                    continue;
                }
            }
            if (page.length() > 0) {
                pages.add(page.toString().trim());
            }
        }

        // 末尾页若过短（<20 字），并入上一页，避免孤页
        if (pages.size() > 2) {
            String last = pages.get(pages.size() - 1);
            String prev = pages.get(pages.size() - 2);
            if (last.length() < 20 && (prev.length() + last.length() + 1) <= 115) {
                pages.set(pages.size() - 2, prev + "\n" + last);
                pages.remove(pages.size() - 1);
            }
        }

        // 15m4 中间孤短页合并: 封页贪心fill切出的残句页(<40字)并入下页, 避免孤稀
        for (int pi = 1; pi + 1 < pages.size(); pi++) {
            String cur = pages.get(pi);
            String nxt = pages.get(pi + 1);
            if (cur.length() < 50 && (cur.length() + nxt.length() + 1) <= 165) {
                pages.set(pi + 1, cur + "\n" + nxt);
                pages.remove(pi);
            }
        }

        bookMeta.setPages(pages);
        book.setItemMeta(meta);
        return book;
    }

    /** 从尾部去掉空白字符（保留内容）。 */
    private static String secondTail(String s) {
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == '\n' || s.charAt(end - 1) == ' ')) end--;
        return s.substring(0, end);
    }

    /**
     * 15m12 去头部空白（与 secondTail 对称）。
     * ★ 15m11 死循环根治：旧代码 while(xxx.startsWith("\n")) xxx = secondTail(xxx) 头部判断+尾部操作，
     *   当 xxx 头部有 \n 但尾部无空白时 secondTail 返回不变 → 死循环 → 服务器卡死崩溃。
     *   改 secondHead 去头部空白，while 条件与操作一致, 每轮削掉头部一个空白必收敛。
     */
    private static String secondHead(String s) {
        int start = 0;
        while (start < s.length() && (s.charAt(start) == '\n' || s.charAt(start) == ' ')) start++;
        return s.substring(start);
    }

    /**
     * 15m27 整字符硬切 + 编号保护: 切点若劈到"第 N 节/章/条/款"编号中间(如"第六章第 3"被切成
     *   "第六章第 3" + "节；"), 回退到编号前(让"节"跟数字一起进下一页)。
     *   只保护"第X"类编号(节/章/条/款), 不影响其他整字符切点。
     */
    static int safeCut(int limit) {
        return limit; // 先返回limit, 调用处拿到substring(0,cut)后检查切点
    }

    /** 15m28 编号保护(放宽触发): 切点若把"第X节/章/条/款"类编号劈开, 回退到"第"前。
     *  15m27 bug: 原触发要"末字=数字/第 且 下页首字=节/章/条/款"同时成立才回退,
     *  实际渲染"节"被甩到下一页时 Java 切点处 lastChar 常是普通汉字(非数字), 触发不中。
     *  放宽: 只要 末字是数字/"第"(编号主体留页) 或 下页首字是"节/章/条/款"(编号后缀甩页), 一律回退。 */
    /** 15m29 编号保护: 用正则识别"第N节/章/条/款"整短语(第+数字+后缀, 间可有空格),
     *  切点若落在短语内部(把"第 3 节"劈成"第"+"3 节"或"第 3"+"节")→ 回退到短语起点"第"前,
     *  让整段编号完整留页或完整翻页, 绝不被劈。 */
    static int protectCut(String s, int cut) {
        if (cut <= 0 || cut >= s.length()) return cut;
        // 15m30: 嵌套编号"第X章第X节"(X=汉字/阿拉伯数字)整串保护, 切点在短语内回退到最外层"第"前
        int from = Math.max(0, cut - 12);
        int to = Math.min(s.length(), cut + 5);
        String window = s.substring(from, to);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("第\s*[0-9一二三四五六七八九十]+\s*[节章条款](\s*第\s*[0-9一二三四五六七八九十]+\s*[节章条款]){0,2}").matcher(window);
        while (m.find()) {
            int phraseStart = from + m.start();
            int phraseEnd = from + m.end();
            if (cut >= phraseStart && cut < phraseEnd) {
                return Math.max(phraseStart - 1, cut - 12); // 回退到最外层"第"前, 整串编号翻页
            }
        }
        // 15m42 英文词/括号/数字边界保护: 切点若劈在 英文单词/ASCII括号/数字串 中间
        //   (前字或后字是 ASCII 字母/数字/括号/._@/-), 回退到该"原子段"起点前, 让整段
        //   (GitHub/(Gitee)/981954292/mcserver/@/._) 完整留页或完整翻页, 绝不被劈。
        //   15m32 旧版只认"前字母+后字母", 劈到 (Gitee)/981954 中间无效。15m42 扩展到数字+括号。
        char prev = s.charAt(cut - 1);
        char next = (cut < s.length()) ? s.charAt(cut) : 0;
        boolean prevAtom = (prev < 128 && (Character.isLetterOrDigit(prev) || "([]{}<>=/._@-".indexOf(prev) >= 0));
        boolean nextAtom = (next < 128 && next != 0 && (Character.isLetterOrDigit(next) || "()[]{}<>=/._@-".indexOf(next) >= 0));
        if (prevAtom || nextAtom) {
            // 向前退到原子段起点(前一个非 ASCII 原子字符, 即中文/空格/标点边界)
            int start = cut;
            while (start > 0 && s.charAt(start - 1) < 128
                    && (Character.isLetterOrDigit(s.charAt(start - 1)) || "([]{}<>=/._@-".indexOf(s.charAt(start - 1)) >= 0)) {
                start--;
            }
            // 向后看: 若切点后紧跟原子段(未含在 forward 扫描里), 也整体挪走
            int atomEnd = cut;
            while (atomEnd < s.length() && s.charAt(atomEnd) < 128
                    && (Character.isLetterOrDigit(s.charAt(atomEnd)) || "()[]{}<>=/._@-".indexOf(s.charAt(atomEnd)) >= 0)) {
                atomEnd++;
            }
            // 原子段跨切点(切点落在原子段内) -> 整段翻页(回退到 start 前)
            if (atomEnd > cut) {
                return start;
            }
            // 切点恰在原子段边界(prev 是原子末 / next 是原子首, 整段未劈) -> 保留切点
            return cut;
        }
        // 15m43 全角括号原子段: 切点若劈在 中文括号「（）」内(如「（GitHub|）」), 整段括号留页/翻页。
        //   全角括号 U+FF08/FF09 在汉字区(>127), 上面 ASCII 原子段保护覆盖不到, 单独补一刀。
        if ((prev == '（' || prev == '）') || (next == '（' || next == '）')) {
            // 向前退到全角括号「（」起点(让整段（xxx）跟内容一起进下一页)
            int fstart = cut;
            while (fstart > 0 && (s.charAt(fstart - 1) == '（' || s.charAt(fstart - 1) == '）'
                    || Character.isLetterOrDigit(s.charAt(fstart - 1)) || s.charAt(fstart - 1) < 128
                    || "([]{}<>=/._@-".indexOf(s.charAt(fstart - 1)) >= 0)) {
                if (s.charAt(fstart - 1) == '（') break; // 退到全角左括号即停
                fstart--;
            }
            // 向后看: 若切点后紧跟全角括号段, 整段挪走
            int fend = cut;
            while (fend < s.length()) {
                char fc = s.charAt(fend);
                if (fc == '（' || fc == '）' || Character.isLetterOrDigit(fc) || fc < 128
                        || "([]{}<>=/._@-".indexOf(fc) >= 0) fend++;
                else break;
            }
            if (fend > cut) return fstart; // 整段（xxx）翻页
            // 切点恰在（前/）后边界 -> 保留
            return cut;
        }
        return cut;
    }

    /**
     * 去 markdown 标记：# 标题、**加粗**、__下划线__、*斜体*、`代码`、> 引用、```代码块```。
     * 只保留文字，避免书页里出现一堆符号。
     */
    private String markdownToPlain(String raw) {
        if (raw == null) return "";
        String s = raw;
        // 15m3 根治 CRLF 残留: 去掉所有回车符, 防止成书 UI 渲染成 CR 方块
        s = s.replace("\r", "");
        // 去掉 ``` 代码块围栏本身，保留内容
        s = s.replaceAll("(?m)^\\s*```\\s*$", "");
        // 去掉 > 引用行首
        s = s.replaceAll("(?m)^\\s*>\\s?", "");
        // 去掉 # 标题行首（含多级 ##、###）
        s = s.replaceAll("(?m)^\\s*#+\\s*", "");
        // 去掉列表行首的 - * + （保留文字）
        s = s.replaceAll("(?m)^\\s*[-*+]\\s*", "");
        // 去加粗 **xxx** / __xxx__ / *xxx*
        s = s.replace("**", "").replace("__", "");
        s = s.replaceAll("(?<!\\*)\\*(?!\\*)", "");
        // 去代码反引号
        s = s.replace("`", "");
        // 15m42 撤销链接补来源(短词/英文标识): 用户实测「手动复制带壳原文都不劈, 代码去壳反劈」,
        //   真因是代码分页把字劈开, 成书 UI 本身能正常显示。成书里只留原文 text(不追加任何短词/英文),
        //   完整 url 由 openBook 时聊天框补提示(横排不劈), 读者成书看原文、聊天看完整地址。
        //   15m35-41 的"补来源短词/英文标识"(官方工单/GitHub issue)一律撤销——短词里的 (GitHub) 英文
        //   又成了竖排劈点, 且"补来源"非用户核心诉求(用户要的是"别劈")。
        s = s.replaceAll("!\\[[^\\]]*\\]\\([^)]*\\)", "");      // 图片 ![](url) 整删
        // 15m43 链接补"最小平台标识"(收口): 工单类 [text](url) -> text（平台）, email 类 [text](mailto) 不加后缀。
        //   用户实测(15m42截图): 纯去壳后"工单系统"光秃秃, 读者不知去哪个平台提工单; 但 email(mcserver@...)本身可读
        //   不用加。故只给 github/gitee/gitcode/webhost(插件PHP工单) 补 2-6字平台标识(GitHub/Gitee/GitCode/工单后台),
        //   竖排每列7-8字, 标识短不劈。protectCut 同步防劈(切点落 (GitHub) 中间回退括号前)。
        {
            String webHost = "";
            try {
                java.io.File f = new java.io.File(plugin.getDataFolder(), "插件设置.txt");
                if (f.exists()) {
                    for (String line : java.nio.file.Files.readAllLines(f.toPath(), java.nio.charset.StandardCharsets.UTF_8)) {
                        line = line.trim();
                        if (line.startsWith("web通信-地址=")) {
                            String webAddr = line.substring("web通信-地址=".length()).trim();
                            if (webAddr.startsWith("https://")) webHost = webAddr.substring(8);
                            else if (webAddr.startsWith("http://")) webHost = webAddr.substring(7);
                            else webHost = webAddr;
                            webHost = webHost.replaceAll("/.*$", "").trim(); // 取 host
                            break;
                        }
                    }
                }
            } catch (Exception ignored) {}
            java.util.regex.Matcher lm = java.util.regex.Pattern.compile("\\[([^\\]]+)\\]\\(([^)]*)\\)").matcher(s);
            StringBuffer buf = new StringBuffer();
            while (lm.find()) {
                String text = lm.group(1), url = lm.group(2);
                String src;
                if (!webHost.isEmpty() && url.contains(webHost)) src = "工单后台";   // 命中插件自己的 PHP 工单
                else if (url.contains("gitee.com")) src = "Gitee";
                else if (url.contains("gitcode.com")) src = "GitCode";
                else if (url.contains("github.com")) src = "GitHub";
                else src = "";  // mailto 等不加后缀(email 本身可读)
                String rep = src.isEmpty() ? text : text + "（" + src + "）";
                lm.appendReplacement(buf, java.util.regex.Matcher.quoteReplacement(rep));
            }
            lm.appendTail(buf);
            s = buf.toString();
        }
        s = s.replaceAll("\\[([^\\]]*)\\]", "$1");              // 残留方括号 [x] -> x(防 $N 泄漏)
        // 15m15 去 emoji/非常规字符(⚠️=U+26A0+U+FE0F, ✅❌等), 防成书 UI 渲染乱码方块
        //   保留常见标点与中英文, 其他非 BMP 字符(emoji 区段 U+1F000~U+FFFF) + 变体选择符 U+FE00~FE0F 直接删
        s = s.replaceAll("[\\x{1F000}-\\x{1FFFF}\\x{2600}-\\x{27BF}\\x{2B00}-\\x{2BFF}\\x{FE00}-\\x{FE0F}\\x{200D}]", "");
            // 15m31: 去"第 N 节/章/条/款"编号内空格(第3节), 防成书UI一列溢出劈编号
            for (char nn = '0'; nn <= '9'; nn++) {
                for (char su : new char[]{'节','章','条','款'}) {
                    s = s.replace("第 " + nn + " " + su, "第" + nn + su);
                    s = s.replace("第 " + nn + su, "第" + nn + su);
                    s = s.replace("第" + nn + " " + su, "第" + nn + su);
                }
            }
        // 压缩 3 行以上空行
        s = s.replaceAll("\\n{3,}", "\n\n");
        return s;
    }

    /** 取正文第一段（非空行/非空段落），用于封页补肉。 */
    private String firstNonEmptyParagraph(String body) {
        for (String line : body.split("\\n")) {
            String p = line.trim();
            if (!p.isEmpty()) return p;
        }
        return "";
    }

    /** 把一段文字按中文/英文句界拆成短句列表。 */
    private java.util.List<String> splitSentences(String text) {
        java.util.List<String> out = new java.util.ArrayList<>();
        String t = text.trim();
        int last = 0;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '；' || c == '.' || c == '!' || c == '?' || c == ';') {
                String s = t.substring(last, i + 1).trim();
                if (!s.isEmpty()) out.add(s);
                last = i + 1;
            }
        }
        if (last < t.length()) {
            String tail = t.substring(last).trim();
            if (!tail.isEmpty()) out.add(tail);
        }
        return out;
    }

    /**
     * 在 limit 以内找最佳语义截断点（。！？；、行首）。
     * ★ 15l-7i 修复：从后往前扫时只接受 i < limit 的句末标点（避免 best 落在 limit 之后
     *   导致切点越界、丢内容）。扫不到则退化按逗号/空格，再退化硬切 limit。
     * ★ 15l-7m：容差收紧 limit+20→limit+10——旧 +20 把切点推到 140 字（120+20），
     *   超 MC 成书 UI 一屏竖排实际视口 ~130 字，仍劈「使用/法」。+10 时 100+10=110，
     *   安全落视口内。超 limit+10 仍硬切 limit。
    /**
     * 在 limit 以内找最佳语义截断点（。！？；、行首）。
     * ★ 15l-7i/7m/9 语义切逻辑已实现, 但 15m10 先"歇着"——验证整字符硬切是否会断标点。
     *   当前直接硬切 limit(纯按字数), 句末/逗号切点全部块注释保留(不删), 后续若整字符
     *   也断标点(说明水还深)再启语义切。
     */
    private int findSemanticCut(String s, int limit) { return findSemanticCut(s, limit, 10); }
    private int findSemanticCut(String s, int limit, int tol) {
        if (s.length() <= limit) return s.length();
        // 15m33 恢复句末语义切: 在 limit 附近找最近句末标点(。！？；)或段落边界(\n)切, 避免劈词/劈标题。
        //   整字符 115 硬切已验证会劈"详见第六章第3节"→"详|见"、劈"三、运营方"→"三|、",
        //   恢复句末切: 切点落句末标点/段落边界, 残句自然续下一页, 整篇读着连贯。
        //   段落边界(\n)=标题行/新段落, 整行翻页不劈; 句末标点=句子切分。
        int searchEnd = Math.min(s.length() - 1, limit + tol);
        // 15m34 下限提到 95(115-20): 句末/段边界切点只在 [95, limit+tol=125] 区间采纳——
        //   15m33 下限 55 太宽松, 55~115 的句末被采纳致大量半页(页7/9/13 留1/3~1/2)。
        //   优先填满: 找不到 [95,125] 内标点则兜底硬切 115(宁可劈词不半页, 后续 protectCut 救编号/英文词)。
        // ① 最近段落边界 \n(标题行整行翻页, 防劈"三、运营方"标题)
        for (int i = searchEnd; i >= 0; i--) {
            if (s.charAt(i) == '\n') {
                int pcut = i + 1;
                if (pcut >= 95 && pcut <= limit + tol) return pcut;
            }
        }
        // ② 最近句末标点(。！？；)
        int best = -1;
        for (int i = searchEnd; i >= 0; i--) {
            char c = s.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '；') { best = i + 1; break; }
        }
        // 下限 95: 句末切点太靠前(<95, 页不满)则放弃, 兜底硬切 115
        if (best < 95) best = -1;
        if (best > 0 && best <= limit + tol) return best;
        // ③ 逗号/顿号/空格退化切(只在 [95,115] 找, 避免半页)
        for (int i = Math.min(s.length() - 1, limit - 1); i >= 94; i--) {
            char c = s.charAt(i);
            if (c == '，' || c == ',' || c == '、' || c == ' ' || c == '\n') return i + 1;
        }
        // 兜底硬切 limit (后续套 protectCut 保护编号/英文词)
        return limit;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onInventoryClose(org.bukkit.event.inventory.InventoryCloseEvent e) {
        if (!(e.getPlayer() instanceof Player)) return;
        Player p = (Player) e.getPlayer();
        PendingSign ps = pendingSigs.get(p.getUniqueId());
        if (ps == null) return;

        // 只对基岩版 GUI 做死循环重弹（Java 版用 TextDialog + 聊天确认，不需要 GUI 死循环）
        if (!isBedrock(p)) return;

        // 基岩版修复：去掉死循环重弹。原逻辑关闭后 1 tick 又弹回 showBedrockSign，
        // 与「签收走 showSignatureDialog、拒签走二次确认」流程冲突（关 Dialog 时 pendingSigs 还在会反复重弹）。
        // 现在关闭即由 pendingSigs 自然过期；玩家未表态时由 showCustomScreen 重新触发。
        // （仅保留对 isBedrock 的判空，避免误伤 Java 版）
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onInventoryClickGUI(org.bukkit.event.inventory.InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player)) return;
        Player p = (Player) e.getWhoClicked();
        PendingSign ps = pendingSigs.get(p.getUniqueId());
        if (ps == null) return;

        org.bukkit.inventory.Inventory gui = e.getInventory();
        if (gui.getSize() != 9 || gui.getHolder() != null) return; // 非 9 槽 GUI

        // ══ 基岩版修复：标题用固定 ASCII 串精确 equals 匹配 ══
        // 原 title.contains("【待签收】") 在基岩版（Geyser）下因中文【】变形成 ? 而永远匹配不上。
        // showBedrockSign 已改为 createInventory(null, 9, "AGREEMENT_SIGN")。
        String title = p.getOpenInventory().getTitle().toString();
        if (!"AGREEMENT_SIGN".equals(title)) return;

        int slot = e.getSlot();
        ItemStack clicked = e.getCurrentItem();
        e.setCancelled(true); // 默认取消，防止玩家拿走 GUI 物品

        // slot 3: 查看协议原文 ★ 125 续15d（知情同意门控入口）
        if (slot == 3 && clicked != null && clicked.getType() == Material.WRITTEN_BOOK) {
            // 打开书写全文，标记“已查看原文”（签收前置条件）
            readAgreement.add(p.getUniqueId());
            try {
                org.bukkit.inventory.meta.ItemMeta rawMeta = createBookItem(ps.content, new File(ps.pendingFile).getName()).getItemMeta();
                if (rawMeta instanceof org.bukkit.inventory.meta.BookMeta) {
                    p.openBook((org.bukkit.inventory.meta.BookMeta) rawMeta);
                } else {
                    p.sendMessage(Component.text("§7协议原文：\n" + (ps.content != null && ps.content.length() > 400 ? ps.content.substring(0, 400) + "..." : String.valueOf(ps.content))));
                }
            } catch (Exception ex) {
                p.sendMessage(Component.text("§7协议原文：\n" + (ps.content != null && ps.content.length() > 400 ? ps.content.substring(0, 400) + "..." : String.valueOf(ps.content))));
            }
            return;
        }

        if (slot == 4 && clicked != null && clicked.getType() == Material.LIME_STAINED_GLASS_PANE) {
            // ★ 125 续15d 知情同意门控：未查看原文 → 拒签收（堵"没读协议就盲签"的侥幸路径）
            if (!readAgreement.contains(p.getUniqueId())) {
                p.sendMessage(Component.text("§c请先点 📖查看协议原文 阅读全文，再签收。"));
                p.sendMessage(Component.text("§e未阅读协议原文无法签收。"));
                return;
            }
            // 签收：基岩版直接用真实玩家名作为签名落盘（签名=真实游戏ID，冒名顶替无法伪造他人ID）
            handleAccept(p, ps, p.getName());
            readAgreement.remove(p.getUniqueId());
            p.closeInventory();
        } else if (slot == 5 && clicked != null && clicked.getType() == Material.RED_STAINED_GLASS_PANE) {
            // 拒签：二次确认 GUI（标题同为固定 ASCII）
            showDenyConfirmGUI(p, ps);
            p.closeInventory();
        }
    }

    private String getSignatureFromGUI(org.bukkit.inventory.Inventory gui) {
        // 签名从书（slot 3）的 lore 读取
        ItemStack book = gui.getItem(3);
        if (book == null || book.getType() != Material.WRITTEN_BOOK) return "";
        org.bukkit.inventory.meta.ItemMeta meta = book.getItemMeta();
        if (meta == null) return "";
        java.util.List<Component> lore = meta.lore();
        if (lore == null || lore.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Component c : lore) sb.append(c.toString());
        return sb.toString().trim();
    }

    /**
     * 拒签二次确认 GUI：2 按钮（确认拒签/取消）。
     */
    private void showDenyConfirmGUI(Player p, PendingSign ps) {
        org.bukkit.inventory.Inventory gui = Bukkit.createInventory(null, 9, "AGREEMENT_DENY"); // 基岩版修复：固定 ASCII 标题，避免【】变形

        // slot 3: 拒签后果信息
        ItemStack info = new ItemStack(Material.RED_STAINED_GLASS_PANE, 1);
        info.setItemMeta(buildMeta(Material.RED_STAINED_GLASS_PANE, "§c§l拒签后果", "执行动作：" + ps.actions.denyAction + "\n请慎重考虑"));
        gui.setItem(3, info);

        // slot 4: 确认拒签（红）
        ItemStack confirm = new ItemStack(Material.RED_STAINED_GLASS_PANE, 1);
        confirm.setItemMeta(buildMeta(Material.RED_STAINED_GLASS_PANE, "§c§l确认拒签", "点击执行拒签动作（不可撤销）"));
        gui.setItem(4, confirm);

        // slot 5: 取消（绿）
        ItemStack cancel = new ItemStack(Material.LIME_STAINED_GLASS_PANE, 1);
        cancel.setItemMeta(buildMeta(Material.LIME_STAINED_GLASS_PANE, "§a§l取消", "返回继续签收流程"));
        gui.setItem(5, cancel);

        p.openInventory(gui);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onInventoryClickDenyConfirm(org.bukkit.event.inventory.InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player)) return;
        Player p = (Player) e.getWhoClicked();
        PendingSign ps = pendingSigs.get(p.getUniqueId());
        if (ps == null) return;

        org.bukkit.inventory.Inventory gui = e.getInventory();
        if (gui.getSize() != 9 || gui.getHolder() != null) return;

        String title = p.getOpenInventory().getTitle().toString();
        if (!"AGREEMENT_DENY".equals(title)) return; // 基岩版修复：固定 ASCII 标题精确匹配

        int slot = e.getSlot();
        ItemStack clicked = e.getCurrentItem();
        e.setCancelled(true);

        if (slot == 4 && clicked != null && clicked.getType() == Material.RED_STAINED_GLASS_PANE) {
            // 确认拒签
            confirmDeny(p, new File(ps.pendingFile).getName(), draftSignatures.get(p.getUniqueId()));
            p.closeInventory();
        } else if (slot == 5 && clicked != null && clicked.getType() == Material.LIME_STAINED_GLASS_PANE) {
            // 取消 → 恢复草稿
            cancelDeny(p);
            p.closeInventory();
        }
    }

    /**
     * Java 版玩家：动态注入 GUI（与基岩版统一逻辑，死循环弹窗）。
     * 注：Paper 1.21+ 的 Dialog API 底层仍用数据包实现，为保持灵活性（动态内容），
     * 改用 Inventory GUI + 书与笔（完整协议塞入书页），死循环弹窗强制表态。
     */
    /**
     * Java 版玩家：MC 1.21.6+ 自定义屏幕（Dialog API）。
     * 用 Dialog.create + ClickEvent.showDialog 弹出对话框，
     * 签收按钮 → 确认；拒签按钮 → 执行拒签动作。
     * 死循环：未表态前每次上线都重新弹。
     */
    private void showCustomScreen(Player p, String pendingFile, String ackFileName, String content, ActionConfig actions) {
        PendingSign ps = new PendingSign(pendingFile, ackFileName, content, actions, actions.fromJsonBlock);
        pendingSigs.put(p.getUniqueId(), ps);

        try {
            String title = "【待签收】" + new File(pendingFile).getName();
            String body = content.length() > 500 ? content.substring(0, 500) + "…（正文较长，此处显示前 500 字，完整原文请阅读后再表态）" : content;

            // 构建 DialogBase：标题 + 正文 + 签名输入框
            io.papermc.paper.registry.data.dialog.DialogBase base =
                    io.papermc.paper.registry.data.dialog.DialogBase.builder(
                            Component.text(title)
                    )
                    .canCloseWithEscape(false)
                    .afterAction(io.papermc.paper.registry.data.dialog.DialogBase.DialogAfterAction.CLOSE)
                    .body(java.util.List.of(
                            io.papermc.paper.registry.data.dialog.body.DialogBody.plainMessage(
                                    Component.text(body).color(net.kyori.adventure.text.format.NamedTextColor.GRAY),
                                    400
                            )
                    ))
                    .inputs(java.util.List.of(
                            io.papermc.paper.registry.data.dialog.input.DialogInput.text(
                                    "signature",
                                    300,
                                    Component.text("签名（输入您的游戏ID）"),
                                    true,
                                    "",
                                    64,
                                    null
                            )
                    ))
                    .build();

            // ConfirmationType：签收（yes）+ 拒签（no）
            // ★ 125 续8：两个按钮都挂 DialogAction.customClick 回调（旧代码第4参传 null → 按钮点击只关弹窗不执行任何 Java 代码，
            //   这是「点拒签/签收都只是关屏幕、action 没执行」的根因）。回调里 audience=点按钮的玩家，
            //   响应数据（DialogResponseView）含 DialogInput 的 key-value（signature 等），可判断 yes/no。
            // ★ 125 续12：ConfirmationType → MultiActionType（独立按钮独立回调，彻底杜绝「点签收误触发拒签」）。
            //   根因：ConfirmationType 的 yes/no 两按钮在 Paper 26.2 客户端协议层无法通过 DialogResponseView
            //   区分（getBoolean 没有 native key），125 续9 的「签名匹配推断意图」把「签名空/不匹配」误判为拒签。
            //   修复：MultiActionType 多个独立 ActionButton，每个按钮独立 customClick 回调：
            //   - 点「签收」按钮 → 直接 handleAccept（签收意图已由按钮点击表达，签名只是附加信息，不填也能签收）
            //   - 点「拒签」按钮 → 直接 confirmDeny → executeDenyAction（del/kick/ban）
            final ClickCallback.Options acceptOptions = ClickCallback.Options.builder()
                    .uses(ClickCallback.UNLIMITED_USES).build();
            final ClickCallback.Options denyOptions = ClickCallback.Options.builder()
                    .uses(ClickCallback.UNLIMITED_USES).build();

            io.papermc.paper.registry.data.dialog.ActionButton acceptBtn =
                    io.papermc.paper.registry.data.dialog.ActionButton.create(
                            Component.text("§a§l✔ 签收"),
                            Component.text("确认签收用户协议（落盘回执单，玩家正常游戏）"),
                            200,
                            io.papermc.paper.registry.data.dialog.action.DialogAction.customClick(
                                    (response, audience) -> {
                                        if (!(audience instanceof Player player)) return;
                                        PendingSign cur = pendingSigs.get(player.getUniqueId());
                                        if (cur == null) return;
                                        // ★ 125 续13：点「签收」按钮 = 明确同意。
                                        //   签名从 DialogInput key="signature" 取；若空 → 弹新 Dialog 要求签名（不粗暴拒绝，
                                        //   满足玩家「爱撒谎/没看见」的路径——知情即可，签名只是附加确认层）；
                                        //   签名非空 → 直接 handleAccept 落盘回执单（用玩家名兜底保证校验通过）。
                                        String signature = response.getText("signature");
                                        String sigTrim = signature != null ? signature.trim() : "";
                                        if (sigTrim.isEmpty()) {
                                            // 签名缺失 → 弹签名 Dialog（要求填写游戏ID）
                                            showSignatureDialog(player, cur);
                                        } else if (sigTrim.equalsIgnoreCase(player.getName())) {
                                            // ★ 125 续15：签名与玩家名一致 → 正常签收落盘
                                            handleAccept(player, cur, sigTrim);
                                        } else {
                                            // ★ 125 续15 修复 Bug3（服务端"瞎了"）：签名非空但与玩家游戏ID不匹配。
                                            //   旧逻辑（125续13）这里用 player.getName() 兜底后照样 handleAccept 落盘——
                                            //   即玩家随便填"123"也能签收成功，服务端只提示不拦截（f018帧铁证"签名123不匹配"+"已签收"）。
                                            //   现改为拒绝：不落盘，要求重签或改走拒签，绝不允许不匹配签名放行。
                                            // ★ 125 续15f 解耦：乱写签名=闲杂人员，走拒签路径（executeDenyAction）而非"用户协议送客"路径。
                                            //   旧 15e 硬编码 kickUnsignedPlayer 带"[用户协议]"标签 + "请重新 /reg"文案——
                                            //   把用户协议专属处置套到 JSON 块场景（用户铁证：JSON 块配置 deny:kick，但被按用户协议规则处置）。
                                            //   现改：提示乱写 + 立即执行当前 JSON 块 denyAction（kick/del/ban），两种处置彻底解耦。
                                            player.sendMessage(Component.text("§c签名「" + sigTrim + "」与您的游戏ID（" + player.getName() + "）不匹配，闲杂人员过不了门禁，将执行拒签动作。"));
                                            executeDenyAction(player, cur.actions, cur.isJsonBlock, cur);
                                            cleanupUI(player);
                                            pendingSigs.remove(player.getUniqueId());
                                            draftSignatures.remove(player.getUniqueId());
                                        }
                                    },
                                    acceptOptions
                            )
                    );

            io.papermc.paper.registry.data.dialog.ActionButton denyBtn =
                    io.papermc.paper.registry.data.dialog.ActionButton.create(
                            Component.text("§c§l✘ 拒签"),
                            Component.text("执行 " + ps.actions.denyAction + " 动作（不可撤销）"),
                            200,
                            io.papermc.paper.registry.data.dialog.action.DialogAction.customClick(
                                    (response, audience) -> {
                                        if (!(audience instanceof Player player)) return;
                                        PendingSign cur = pendingSigs.get(player.getUniqueId());
                                        if (cur == null) return;
                                        // ★ 125 续13：点「拒签」按钮 → 弹二次确认 Dialog（讲清利害关系：
                                        //   拒签后果=del 删号+踢出，需重新注册；两按钮「确认拒签」/「后悔继续签署」）。
                                        showDenyConfirmDialog(player, cur);
                                    },
                                    denyOptions
                            )
                    );

            // ★ 125 续12：MultiActionType（2 个独立按钮 + 无 exit 按钮 + 1 列布局）
            io.papermc.paper.registry.data.dialog.type.MultiActionType type =
                    io.papermc.paper.registry.data.dialog.type.DialogType.multiAction(
                            java.util.List.of(acceptBtn, denyBtn),
                            null,  // 无 exit 按钮
                            1      // 1 列（两个按钮上下排列）
                    );

            io.papermc.paper.dialog.Dialog dialog = io.papermc.paper.dialog.Dialog.create(
                    builder -> builder.empty()
                            .base(base)
                            .type(type)
            );

            // 直接调用 player.showDialog(dialog)（Paper 服务端运行时实现，发送 Dialog 包给客户端）
            p.showDialog(dialog);

            plugin.getLogger().info("[自定义屏幕] " + p.getName() + " Java版自定义屏幕已弹出: " + new File(pendingFile).getName());

        } catch (Exception ex) {
            plugin.getLogger().warning("[自定义屏幕] " + p.getName() + " 自定义屏幕失败，fallback 聊天: " + ex.getMessage());
            p.sendMessage(Component.text("§6【待签收】" + new File(pendingFile).getName()));
            p.sendMessage(Component.text("§7请输入您的游戏ID作为签名，然后回复："));
            p.sendMessage(Component.text("  §a/sign§r = 签收  |  §c/deny§r = 拒签（执行 " + ps.actions.denyAction + "）"));
            p.sendMessage(Component.text("§e未表态前每次上线都会重新提示，必须表态"));
        }
    }

    /**
     * ★ 125 续13：签名缺失时弹新 Dialog（要求填写游戏ID，不粗暴拒绝——知情即可，签名是附加确认层）。
     * 类比 app 设计：打了勾（点签收按钮）就能进，只不过额外加一层签名确认。
     */
    private void showSignatureDialog(Player p, PendingSign ps) {
        try {
            io.papermc.paper.registry.data.dialog.DialogBase base =
                    io.papermc.paper.registry.data.dialog.DialogBase.builder(
                            Component.text("【请签收】" + new File(ps.pendingFile).getName())
                    )
                    .canCloseWithEscape(false)
                    .afterAction(io.papermc.paper.registry.data.dialog.DialogBase.DialogAfterAction.CLOSE)
                    .body(java.util.List.of(
                            io.papermc.paper.registry.data.dialog.body.DialogBody.plainMessage(
                                    Component.text("§e您尚未填写签名。请输入您的游戏ID作为签名后确认签收。")
                                            .color(net.kyori.adventure.text.format.NamedTextColor.YELLOW),
                                    300
                            )
                    ))
                    .inputs(java.util.List.of(
                            io.papermc.paper.registry.data.dialog.input.DialogInput.text(
                                    "signature", 300,
                                    Component.text("签名（输入您的游戏ID）"),
                                    true, "", 64, null
                            )
                    ))
                    .build();

            final ClickCallback.Options sigOpts = ClickCallback.Options.builder()
                    .uses(ClickCallback.UNLIMITED_USES).build();

            io.papermc.paper.registry.data.dialog.ActionButton confirmBtn =
                    io.papermc.paper.registry.data.dialog.ActionButton.create(
                            Component.text("§a§l✔ 确认签收"),
                            Component.text("填写签名后确认签收用户协议"),
                            200,
                            io.papermc.paper.registry.data.dialog.action.DialogAction.customClick(
                                    (response, audience) -> {
                                        if (!(audience instanceof Player player)) return;
                                        PendingSign cur = pendingSigs.get(player.getUniqueId());
                                        if (cur == null) return;
                                        String signature = response.getText("signature");
                                        String sigTrim = signature != null ? signature.trim() : "";
                                        if (sigTrim.isEmpty()) {
                                            // 仍为空 → 提示重新填写（不粗暴拒绝，再弹一次）
                                            player.sendMessage(Component.text("§c签名不能为空，请重新填写您的游戏ID"));
                                            showSignatureDialog(player, cur);
                                            return;
                                        }
                                        if (sigTrim.equalsIgnoreCase(player.getName())) {
                                            // ★ 125 续15 修复 Bug3：签名与玩家游戏ID一致 → 正常签收落盘
                                            handleAccept(player, cur, sigTrim);
                                        } else {
                                            // ★ 125 续15f 解耦：乱写签名=闲杂人员，走拒签路径（executeDenyAction）而非"用户协议送客"路径。
                                            //   提示乱写 + 立即执行当前 JSON 块 denyAction（kick/del/ban），两种处置彻底解耦。
                                            player.sendMessage(Component.text("§c签名「" + sigTrim + "」与您的游戏ID（" + player.getName() + "）不匹配，闲杂人员过不了门禁，将执行拒签动作。"));
                                            executeDenyAction(player, cur.actions, cur.isJsonBlock, cur);
                                            cleanupUI(player);
                                            pendingSigs.remove(player.getUniqueId());
                                            draftSignatures.remove(player.getUniqueId());
                                        }
                                    },
                                    sigOpts
                            )
                    );

            io.papermc.paper.registry.data.dialog.type.MultiActionType type =
                    io.papermc.paper.registry.data.dialog.type.DialogType.multiAction(
                            java.util.List.of(confirmBtn), null, 1);

            io.papermc.paper.dialog.Dialog dialog = io.papermc.paper.dialog.Dialog.create(
                    builder -> builder.empty().base(base).type(type));
            p.showDialog(dialog);
            plugin.getLogger().info("[自定义屏幕] " + p.getName() + " 签名 Dialog 已弹出（签名缺失，要求填写）");
        } catch (Exception ex) {
            plugin.getLogger().warning("[自定义屏幕] 签名 Dialog 弹出失败: " + ex.getMessage());
            p.sendMessage(Component.text("§c签名 Dialog 弹出失败，请直接输入 /sdf1_login sign <您的游戏ID> 签收"));
        }
    }

    /**
     * ★ 125 续13：拒签二次确认 Dialog（讲清利害关系，可后悔退回）。
     * 两按钮：「确认拒签」（走 executeDenyAction）/「后悔，继续签署」（退回主 Dialog 重新签署）。
     */
    /**
     * 拒签二次确认 Dialog（Java 版用，基岩版走 showDenyConfirmGUI）。
     * 125 续15j 人性化兜底：Dialog 弹出失败时，不再让玩家手敲 /sdf1_login confirm deny <长标题>，
     * 改成 ① 自动延迟 3 秒重弹一次（Geyser 偶发失败）；② 仍失败 → 提示"用 /sdf1_login deny 直接拒签（跳过二次确认）"。
     */
    private void showDenyConfirmDialog(Player p, PendingSign ps) {
        try {
            String consequences = ps.actions.denyAction.equalsIgnoreCase("del")
                    ? "§c拒签后果：账号将从登录数据库删除，并被踢出服务器，需重新注册后方可再次进入。此操作不可撤销。"
                    : "§c拒签后果：执行 " + ps.actions.denyAction + " 动作（具体后果取决于配置）。";

            io.papermc.paper.registry.data.dialog.DialogBase base =
                    io.papermc.paper.registry.data.dialog.DialogBase.builder(
                            Component.text("【拒签确认】" + new File(ps.pendingFile).getName())
                    )
                    .canCloseWithEscape(true)
                    .afterAction(io.papermc.paper.registry.data.dialog.DialogBase.DialogAfterAction.NONE)
                    .body(java.util.List.of(
                            io.papermc.paper.registry.data.dialog.body.DialogBody.plainMessage(
                                    Component.text(consequences)
                                            .color(net.kyori.adventure.text.format.NamedTextColor.RED),
                                    400
                            ),
                            io.papermc.paper.registry.data.dialog.body.DialogBody.plainMessage(
                                    Component.text("§7您确定要拒签吗？点「确认拒签」执行，点「后悔，继续签署」退回重新签署。")
                                            .color(net.kyori.adventure.text.format.NamedTextColor.GRAY),
                                    300
                            )
                    ))
                    .build();

            final ClickCallback.Options denyConfirmOpts = ClickCallback.Options.builder()
                    .uses(ClickCallback.UNLIMITED_USES).build();
            final ClickCallback.Options denyCancelOpts = ClickCallback.Options.builder()
                    .uses(ClickCallback.UNLIMITED_USES).build();

            io.papermc.paper.registry.data.dialog.ActionButton confirmDenyBtn =
                    io.papermc.paper.registry.data.dialog.ActionButton.create(
                            Component.text("§c§l✘ 确认拒签"),
                            Component.text("执行 " + ps.actions.denyAction + " 动作（不可撤销）"),
                            200,
                            io.papermc.paper.registry.data.dialog.action.DialogAction.customClick(
                                    (response, audience) -> {
                                        if (!(audience instanceof Player player)) return;
                                        PendingSign cur = pendingSigs.get(player.getUniqueId());
                                        if (cur == null) return;
                                        confirmDeny(player, new File(cur.pendingFile).getName(), "");
                                    },
                                    denyConfirmOpts
                            )
                    );

            io.papermc.paper.registry.data.dialog.ActionButton regretBtn =
                    io.papermc.paper.registry.data.dialog.ActionButton.create(
                            Component.text("§a§l↩ 后悔，继续签署"),
                            Component.text("退回主 Dialog 重新签署用户协议"),
                            200,
                            io.papermc.paper.registry.data.dialog.action.DialogAction.customClick(
                                    (response, audience) -> {
                                        if (!(audience instanceof Player player)) return;
                                        PendingSign cur = pendingSigs.get(player.getUniqueId());
                                        if (cur == null) return;
                                        player.sendMessage(Component.text("§6已退回，请重新签署用户协议"));
                                        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                                            if (player.isOnline() && pendingSigs.containsKey(player.getUniqueId())) {
                                                showCustomScreen(player, cur.pendingFile, cur.ackFileName, cur.content, cur.actions);
                                            }
                                        }, 2L);
                                    },
                                    denyCancelOpts
                            )
                    );

            io.papermc.paper.registry.data.dialog.type.MultiActionType type =
                    io.papermc.paper.registry.data.dialog.type.DialogType.multiAction(
                            java.util.List.of(confirmDenyBtn, regretBtn), null, 1);

            io.papermc.paper.dialog.Dialog dialog = io.papermc.paper.dialog.Dialog.create(
                    builder -> builder.empty().base(base).type(type));
            p.showDialog(dialog);
            plugin.getLogger().info("[自定义屏幕] " + p.getName() + " 拒签二次确认 Dialog 已弹出");
        } catch (Exception ex) {
            // ★ 12-02 用户定调「拒签就送客」：Dialog 不可用时不再重弹（重弹必然再失败、
            //   白等 3 秒还可能被玩家 Esc 掉）——直接执行拒签动作（kick/del/ban）送客。
            //   action.json 在 executeDenyAction 入口重读，拒签动作以当前配置为准。
            plugin.getLogger().warning("[自定义屏幕] " + p.getName() + " 拒签确认 Dialog 弹出失败: "
                    + ex.getMessage() + "，Dialog 不可用，直接执行拒签动作送客");
            try {
                confirmDeny(p, new File(ps.pendingFile).getName(), "");
            } catch (Exception ex2) {
                plugin.getLogger().severe("[自定义屏幕] " + p.getName() + " 自动拒签送客失败: " + ex2.getMessage());
            }
        }
    }

    private org.bukkit.inventory.meta.ItemMeta buildMeta(Material mat, String displayName, String lore) {
        org.bukkit.inventory.meta.ItemMeta meta = plugin.getServer().getItemFactory().getItemMeta(mat);
        if (meta != null) {
            meta.setDisplayName(displayName);
            java.util.List<Component> lores = new java.util.ArrayList<>();
            for (String line : lore.split("\\n")) {
                lores.add(Component.text(line).color(net.kyori.adventure.text.format.NamedTextColor.GRAY));
            }
            meta.lore(lores);
        }
        return meta;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryClick(org.bukkit.event.inventory.InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player)) return;
        Player p = (Player) e.getWhoClicked();
        PendingSign ps = pendingSigs.get(p.getUniqueId());
        if (ps == null) return;

        // 检查是否是 GUI（9 槽无 holder）
        org.bukkit.inventory.Inventory gui = e.getInventory();
        if (gui.getSize() != 9 || gui.getHolder() != null) return; // 非 GUI，不处理

        // Paper 26.x：Inventory 没有 getTitle()，用 InventoryView 获取
        String title = p.getOpenInventory().getTitle().toString();
        int slot = e.getSlot();
        ItemStack clicked = e.getCurrentItem();
        e.setCancelled(true); // 默认取消，防止玩家拿走 GUI 物品

        if (title.contains("【待签收】")) {
            if (slot == 4 && clicked != null && clicked.getType() == Material.LIME_STAINED_GLASS_PANE) {
                // 签收：检查签名（从书 lore 读）
                String signature = getSignatureFromGUI(gui);
                if (signature == null || signature.isEmpty()) {
                    p.sendMessage(Component.text("§c请先右键书（slot 3）写入您的游戏ID作为签名再签收"));
                    return;
                }
                if (!signature.equalsIgnoreCase(p.getName())) {
                    p.sendMessage(Component.text("§c签名与您的游戏ID不匹配，请重新写入"));
                    return;
                }
                handleAccept(p, ps, signature);
                p.closeInventory();
            } else if (slot == 5 && clicked != null && clicked.getType() == Material.RED_STAINED_GLASS_PANE) {
                // 拒签：二次确认 GUI
                showDenyConfirmGUI(p, ps);
                p.closeInventory();
            } else if (slot == 3 && clicked != null && clicked.getType() == Material.WRITTEN_BOOK) {
                // 点书 → 提示玩家右键写入签名
                p.sendMessage(Component.text("§e右键书 → 填写您的游戏ID作为签名 → 关闭书本"));
                p.sendMessage(Component.text("§7填写后关闭书本，再点绿色按钮签收"));
            }
        } else if (title.contains("【拒签确认】")) {
            if (slot == 4 && clicked != null && clicked.getType() == Material.RED_STAINED_GLASS_PANE) {
                // 确认拒签
                confirmDeny(p, new File(ps.pendingFile).getName(), draftSignatures.get(p.getUniqueId()));
                p.closeInventory();
            } else if (slot == 5 && clicked != null && clicked.getType() == Material.LIME_STAINED_GLASS_PANE) {
                // 取消 → 恢复草稿
                cancelDeny(p);
                p.closeInventory();
            }
        }
    }

    /**
     * 玩家点「签收」→ 校验签名 → 落盘回执单 → 清理 UI。
     */
    private void handleAccept(Player p, PendingSign ps, String signature) {
        if (signature == null || signature.isEmpty()) {
            p.sendMessage(Component.text("§c请先右键书（slot 3）输入您的游戏ID作为签名再签收"));
            return;
        }
        if (!signature.equalsIgnoreCase(p.getName())) {
            p.sendMessage(Component.text("§c签名与您的游戏ID不匹配，请重新输入"));
            return;
        }
        // 落盘回执单（全局协议：回执文件名 = 玩家名.md；玩家通知：回执文件名 = 原文件名）
        boolean isGlobal = ps.pendingFile.contains(AGREEMENT_DIR);
        File ackDir = new File(plugin.getDataFolder(), isGlobal ? ACK_DIR_AGREEMENT : ACK_DIR_NOTIFICATION);
        ensureDir(ackDir);
        String ackName = isGlobal ? p.getName() + ".md" : new File(ps.pendingFile).getName();
        File ackFile = new File(ackDir, ackName);
        try {
            String content = "accept " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy年MM月dd日 HH点mm分")) + "\n";
            content += "签名：" + signature + "\n";
            content += "来源：" + new File(ps.pendingFile).getName() + "\n";
            Files.write(ackFile.toPath(), content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException ex) {
            plugin.getLogger().warning("[自定义屏幕] 写入回执单失败: " + ex.getMessage());
            p.sendMessage(Component.text("§c回执单写入失败，请联系管理员"));
            return;
        }
        plugin.getLogger().info("[自定义屏幕] " + p.getName() + " 签收成功: " + ackName + "（来源 " + new File(ps.pendingFile).getName() + "）");
        p.sendMessage(Component.text("§a已签收：" + new File(ps.pendingFile).getName()));
        cleanupUI(p);
        pendingSigs.remove(p.getUniqueId());
        draftSignatures.remove(p.getUniqueId());

        // ★ 125 续15l-1 签收顺序铁律：用户协议签完后立即重查剩余待签项（通常是自定义通知）。
        //   若还有未签协议/通知 → 延迟 1 秒自动弹出下一个；若已无 → 静默结束。
        //   这样玩家先签用户协议，签完自动进入自定义通知，不会漏签。
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (!p.isOnline()) return;
            try {
                checkAndShowPending(p);
            } catch (Exception ex) {
                plugin.getLogger().warning("[自定义屏幕] " + p.getName() + " 签收后自动重弹异常: " + ex.getMessage());
            }
        }, 20L);
    }

    /**
     * 玩家点「拒签」→ 二次弹窗确认利害关系 → 执行拒签动作。
     */
    private void handleDeny(Player p, PendingSign ps) {
        // 二次确认：用聊天命令
        p.sendMessage(Component.text("§c§l【拒签确认】"));
        p.sendMessage(Component.text("§7您即将拒签「" + new File(ps.pendingFile).getName() + "」"));
        p.sendMessage(Component.text("§e拒签后果：" + ps.actions.denyAction));
        p.sendMessage(Component.text("§7输入 /sdf1_login confirm deny " + new File(ps.pendingFile).getName() + " 确认拒签，或 /sdf1_login cancel 取消"));
        pendingSigs.put(p.getUniqueId(), ps); // 保持待处理状态
    }

    /**
     * 二次确认：玩家输入 /sdf1_login confirm deny <title> 后调用。
     * @param player 执行拒签的玩家
     * @param title  拒签的通知标题（文件名）
     * @param signature 签名（可为空）
     */
    public void confirmDeny(Player player, String title, String signature) {
        PendingSign ps = pendingSigs.get(player.getUniqueId());
        if (ps == null) {
            player.sendMessage(Component.text("§c未找到待签收通知"));
            return;
        }
        if (!new File(ps.pendingFile).getName().contains(title)) {
            player.sendMessage(Component.text("§c标题不匹配，当前待签收：" + new File(ps.pendingFile).getName()));
            return;
        }
        // 执行拒签动作
        executeDenyAction(player, ps.actions, ps.isJsonBlock, ps);
        cleanupUI(player);
        pendingSigs.remove(player.getUniqueId());
        draftSignatures.remove(player.getUniqueId());
    }

    /**
     * 玩家取消拒签 → 恢复草稿（保留已签的字）。
     */
    public void cancelDeny(Player player) {
        PendingSign ps = pendingSigs.get(player.getUniqueId());
        if (ps == null) {
            player.sendMessage(Component.text("§7无待确认的拒签"));
            return;
        }
        String draft = draftSignatures.get(player.getUniqueId());
        if (draft != null && !draft.isEmpty()) {
            player.sendMessage(Component.text("§6已恢复草稿，签名：" + draft + "。请重新点绿色按钮签收或红色按钮拒签"));
        } else {
            player.sendMessage(Component.text("§6已取消拒签。请重新点绿色按钮签收或红色按钮拒签"));
        }
    }

    /**
     * 执行拒签动作。
     */
    /**
     * 拒签动作归一化：trim + 别名映射（支持中文别名与常见英文变体）。
     * del/rm/delete/remove/delaccount/删号/删号  → del
     * kick/踢出/踢掉/踢  → kick
     * ban/banip 保持原样（精确匹配）
     * 未知值 → 原样返回（由 executeDenyAction 的 default 分支兜底为 kick）
     */
    private static String normalizeAction(String raw) {
        if (raw == null) return "";
        String a = raw.trim().toLowerCase();
        switch (a) {
            case "rm":
            case "delete":
            case "remove":
            case "delaccount":
            case "删号":
            case "删除":
                return "del";
            case "踢出":
            case "踢掉":
            case "踢":
                return "kick";
            default:
                return a; // del/kick/ban/banip 及其它未知值原样
        }
    }

    private void executeDenyAction(Player p, ActionConfig actions, boolean jsonBlockSource, PendingSign ps) {
        // ★ 125 续11：入口重新读 action.json（用当前时刻值覆盖弹窗时刻的旧值）
        //   根因：弹窗时刻 parseActionConfig 读 action.json 失败走默认 kick → PendingSign.actions.denyAction=kick；
        //   拒签执行时重新读 action.json 成功（del），但旧代码仍用旧对象的 kick 值（"动作挂错了"）。
        //   修复：executeDenyAction 入口先重新读 action.json，若读到合法 deny 值则覆盖 actions.denyAction。
        // ★ 125 续15h 解耦：JSON 块场景（jsonBlockSource=true）跳过重读 action.json——
        //   JSON 块的 deny 来自 markdown 内嵌 json 块（已在 parseActionConfig 阶段正确读入 actions.denyAction），
        //   不应被 用户协议/action.json 的 deny 值覆盖（15f 漏改根因：JSON 块 deny:kick 被 action.json del 覆盖 → 按用户协议处置）。
        String oldDeny = actions.denyAction;
        // ★ 12-04 口径根治：action.json 只属于「用户协议」——自定义通知（公告/自定义屏幕/*.md）
        //   的 deny 只来自其 markdown 内嵌 JSON 块，绝不重读 用户协议/action.json 覆盖。
        //   旧条件 !jsonBlockSource 在 JSON 块识别失败（缺闭围栏/坏 JSON）时为 false，
        //   自定义通知被 用户协议/action.json 的 deny 覆盖（生产实锤：通知 rm 被 action.json 的 kick 覆盖）。
        boolean isAgreement = ps != null && ps.pendingFile != null && ps.pendingFile.contains(AGREEMENT_DIR);
        if (isAgreement && !jsonBlockSource) {
            try {
                File diagJson = new File(plugin.getDataFolder(), AGREEMENT_DIR + "/action.json");
                if (diagJson.exists()) {
                    String raw = new String(Files.readAllBytes(diagJson.toPath()));
                    plugin.getLogger().warning("[自定义屏幕][诊断] action.json 原文（路径: " + diagJson.getAbsolutePath() + "）:\n" + raw);
                    // 解析重新读到的 deny 值（覆盖旧值）
                    ActionConfig fresh = new ActionConfig();
                    parseJsonConfig(raw, fresh);
                    if (fresh.denyAction != null && !fresh.denyAction.isEmpty()
                            && !fresh.denyAction.equalsIgnoreCase(oldDeny)) {
                        plugin.getLogger().warning("[自定义屏幕][诊断] 重新读取 action.json 的 deny 值: " + fresh.denyAction
                                + "（弹窗时刻旧值: " + oldDeny + "），已覆盖");
                        actions.denyAction = fresh.denyAction;
                    }
                } else {
                    plugin.getLogger().warning("[自定义屏幕][诊断] action.json 不存在（路径: " + diagJson.getAbsolutePath() + "），沿用弹窗时刻值 " + oldDeny);
                }
            } catch (Exception ex) {
                plugin.getLogger().warning("[自定义屏幕][诊断] 读取 action.json 失败: " + ex.getMessage() + "，沿用弹窗时刻值 " + oldDeny);
            }
        } else {
            plugin.getLogger().info("[自定义屏幕][诊断] 非用户协议场景（" + (ps != null && ps.pendingFile != null ? new File(ps.pendingFile).getName() : "?")
                    + "），沿用弹窗时刻 deny 值: " + oldDeny + "（不重读 action.json）");
        }
        String action = normalizeAction(actions.denyAction);
        // ★ 11-30：deny 动作空（JSON 块未配 deny/deny.action）→ 不执行任何处置动作，只落拒签回执单。
        //   自定义通知不是用户协议，deny 空就"拒签且不动作"，玩家正常游戏；回执单写明"拒签"供管理员查。
        if (action.isEmpty()) {
            if (ps != null) {
                try {
                    boolean isGlobal = ps.pendingFile != null && ps.pendingFile.contains(AGREEMENT_DIR);
                    File ackDir = new File(plugin.getDataFolder(), isGlobal ? ACK_DIR_AGREEMENT : ACK_DIR_NOTIFICATION);
                    ensureDir(ackDir);
                    String ackName = isGlobal ? p.getName() + ".md" : new File(ps.pendingFile).getName();
                    File ackFile = new File(ackDir, ackName);
                    String content = "deny " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy年MM月dd日 HH点mm分")) + "\n";
                    content += "签名：" + p.getName() + "\n";
                    content += "来源：" + new File(ps.pendingFile).getName() + "\n";
                    content += "拒签原因：该通知的 deny 动作为空，按配置不执行处置动作\n";
                    Files.write(ackFile.toPath(), content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    plugin.getLogger().info("[自定义屏幕] " + p.getName() + " 拒签（deny 动作为空，不处置），已落回执单: " + ackName);
                    p.sendMessage(Component.text("§e您已拒签该通知。因未配置拒签处置动作，本次不做任何处置，已记录您的拒签回执。"));
                } catch (Exception ex) {
                    plugin.getLogger().warning("[自定义屏幕] " + p.getName() + " 拒签（deny 空）落回执单失败: " + ex.getMessage());
                    p.sendMessage(Component.text("§e您已拒签该通知（未配置处置动作），已记录拒签回执。"));
                }
            } else {
                plugin.getLogger().warning("[自定义屏幕] " + p.getName() + " 拒签（deny 空）但无 PendingSign，无法落回执单");
                p.sendMessage(Component.text("§e您已拒签该通知（未配置处置动作），已记录拒签回执。"));
            }
            cleanupUI(p);
            pendingSigs.remove(p.getUniqueId());
            draftSignatures.remove(p.getUniqueId());
            return;
        }
        plugin.getLogger().info("[自定义屏幕] 玩家 " + p.getName() + " 拒签，执行动作: " + action
                + "（弹窗时刻旧 deny 值: " + oldDeny + "，最终执行值: " + actions.denyAction + "）");
        Main main = (Main) plugin;
        switch (action) {
            case "del":
                // 删号：先删 DB 记录再踢出
                try {
                    if (main.getDb() != null) {
                        main.getDb().deleteUser(p.getName());
                        plugin.getLogger().info("[自定义屏幕] " + p.getName() + " 账号已删除（del/rm）");
                    } else {
                        plugin.getLogger().warning("[自定义屏幕] " + p.getName() + " 拒签 del 动作但 DB 未初始化，跳过删号仅踢出");
                    }
                } catch (Exception ex) {
                    plugin.getLogger().warning("[自定义屏幕] 删号失败: " + ex.getMessage());
                }
                // ★ 125 续9：del 动作 = 删号 + 踢出双动作（先删 login.db 记录使必须重新注册，再踢出服务器）
                // ★ 125 续15 修复 Bug2：删号后标记该玩家为"拒签删号态"并清内存登录态，
                //   阻断 5 分钟快速重连窗口内检查点1/2 的"自动登录"（f030帧铁证"您已自动登录!"）。
                //   重进时 autoLogin 漏斗命中 isDeletedByDeny → 强制 /reg 重新注册 + /login。
                main.markDeletedByDeny(p.getName());
                // ★ 125 续15h 解耦文案：用户协议 vs JSON 块公告 两种场景文案分开
                p.kick(Component.text(jsonBlockSource
                        ? "您已拒签该通知，账号已被删除并被踢出服务器，需重新注册后方可再次进入。如有疑问请联系管理员。"
                        : "您已拒签用户协议，账号已被删除并被踢出服务器，需重新注册后方可再次进入。如有疑问请联系管理员。"));
                break;
            case "kick":
                p.kick(Component.text(jsonBlockSource
                        ? "您已拒签该通知，已被踢出服务器。如有疑问请联系管理员。"
                        : "您已拒签用户协议，已被踢出服务器。如有疑问请联系管理员。"));
                plugin.getLogger().info("[自定义屏幕] " + p.getName() + " 已踢出（kick）");
                break;
            case "ban":
                p.ban(jsonBlockSource
                        ? "您已拒签该通知，已被封禁 1 年。如有疑问请联系管理员。"
                        : "您已拒签用户协议，已被封禁 1 年。如有疑问请联系管理员。",
                    java.time.Duration.ofDays(365), "Sdf1_login", false);
                plugin.getLogger().info("[自定义屏幕] " + p.getName() + " 已封禁 1 年（ban）");
                break;
            case "banip":
                String ip = p.getAddress() != null ? p.getAddress().getAddress().getHostAddress() : "";
                if (!ip.isEmpty()) {
                    // 封 IP：先 ban 玩家 1 年，再 banIp 封禁 IP 1 年
                    p.ban("IP " + ip + " 已被封禁 1 年。如有疑问请联系管理员。",
                        java.time.Duration.ofDays(365), "Sdf1_login", false);
                    try {
                        p.banIp(ip, java.time.Duration.ofDays(365), "Sdf1_login", false);
                    } catch (Exception ignored) {}
                    plugin.getLogger().info("[自定义屏幕] " + p.getName() + " IP " + ip + " 已封禁 1 年（banip）");
                } else {
                    p.kick(Component.text("IP 获取失败，请重新登录并拒签。"));
                }
                break;
            default:
                // ★ 125 续7：未知动作不再静默跳过（旧行为是"跳过执行"，玩家看起来像"只关屏幕没后果"），
                //   保底执行 kick（最小副作用），同时大声 warning 提示管理员检查 action.json 配置。
                plugin.getLogger().warning("[自定义屏幕] 未知拒签动作「" + action + "」（原始值「" + actions.denyAction + "」），已保底执行 kick。合法值：del/rm/delete/删号、kick/踢出、ban、banip");
                p.kick(Component.text(jsonBlockSource
                        ? "您已拒签该通知，已被踢出服务器（拒签动作未识别，已执行保底踢出）。如有疑问请联系管理员。"
                        : "您已拒签用户协议，已被踢出服务器（拒签动作未识别，已执行保底踢出）。如有疑问请联系管理员。"));
                break;
        }
    }

    /**
     * 读取 用户协议/action.json 的 deny 值（默认 kick）。
     */
    private String loadAgreementDenyAction() {
        try {
            File f = new File(plugin.getDataFolder(), AGREEMENT_DIR + "/action.json");
            if (f.exists()) {
                String raw = new String(Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8);
                ActionConfig cfg = new ActionConfig();
                parseJsonConfig(raw, cfg);
                if (cfg.denyAction != null && !cfg.denyAction.isEmpty()) {
                    return cfg.denyAction;
                }
            }
        } catch (Exception ignored) {}
        return "kick";
    }

    /**
     * 按指定 deny 动作踢出玩家（用于拒签集合门禁命中场景）。
     * 文案最小化信息透露：不暴露“拒签集合/通配封禁”机制，只说“已拒签用户协议”。
     */
    private void kickByDenyAction(Player p, String action, boolean jsonBlockSource) {
        action = normalizeAction(action);
        String msg = "您已拒签用户协议，无法进入服务器。如有疑问请联系管理员。";
        switch (action) {
            case "del":
                Main main = (Main) plugin;
                try {
                    if (main.getDb() != null) main.getDb().deleteUser(p.getName());
                    main.markDeletedByDeny(p.getName());
                } catch (Exception ignored) {}
                p.kick(Component.text(msg));
                break;
            case "kick":
            default:
                p.kick(Component.text(msg));
                break;
        }
    }

    /**
     * 清理 UI：关闭当前 GUI 即可（GUI 物品不存盘，关闭自动消失）。
     */
    private void cleanupUI(Player p) {
        p.closeInventory();
    }

    // ==================== 解析配置 ====================

    /**
     * 解析 markdown 里的动作配置。
     * 用户协议：从 action.json 读取。
     * 自定义屏幕：从 markdown 里的 json 块读取。
     */
    private ActionConfig parseActionConfig(String content, String fileName) {
        ActionConfig config = new ActionConfig();
        config.acceptAction = "";
        config.denyAction = "kick"; // 默认踢出

        // ★ 12-04 根治：JSON 块识别不再依赖「开围栏+JSON+闭围栏」三件套正则——
        //   生产实锤 jia_nan.md：开围栏后 JSON 缺逗号 + 缺闭围栏 ``` → 旧正则整体不命中
        //   → fromJsonBlock=false → 拒签回退去读 用户协议/action.json 的 deny=kick，
        //   自定义通知的 rm（删号）被用户协议配置覆盖。
        //   改为：找 ```json 开围栏 → 取到闭围栏或文末 → 平衡花括号提取（嵌套 deny 对象
        //   不再被非贪婪正则在第一个 } 处截断——模板嵌套格式此前必解析失败落默认 kick）。
        String json = extractEmbeddedJson(content);
        if (json != null) {
            parseJsonConfig(json, config);
            // ★ 12-01 复发根治 + 12-04 强化：命中内嵌 json 围栏（哪怕块为空 {} / deny 缺失 /
            //   deny 空 / JSON 语法残缺修复失败），就标记来源为 JSON 块——
            //   executeDenyAction 据此绝不被 用户协议/action.json 覆盖。
            config.fromJsonBlock = true;
        } else {
            // 用户协议场景：从 action.json 文件读取
            // ★ 125 续10：修复「action.json 读取失败静默吞异常 → deny 值始终是默认 kick（不删 DB）」
            //   旧代码 L805 catch (IOException ignored) 没打日志，读取失败时完全不知道，
            //   玩家点拒签只被 kick（账号还在 login.db），whois 仍能查到（"口头删除"）。
            if (fileName.contains(AGREEMENT_DIR)) {
                File actionJson = new File(plugin.getDataFolder(), AGREEMENT_DIR + "/action.json");
                boolean loaded = false;
                try {
                    String rawJson = new String(Files.readAllBytes(actionJson.toPath()));
                    parseJsonConfig(rawJson, config);
                    loaded = true;
                    plugin.getLogger().info("[自定义屏幕] 已加载 action.json: " + actionJson.getAbsolutePath()
                            + "（deny=" + config.denyAction + ", accept=" + config.acceptAction + "）");
                } catch (IOException ex) {
                    // ★ 125 续10：不再静默吞，大声 warning + 兜底用绝对路径重读
                    plugin.getLogger().warning("[自定义屏幕] 读取 action.json 失败: " + ex.getMessage()
                            + "（尝试路径: " + actionJson.getAbsolutePath() + "），deny 保持默认 " + config.denyAction);
                    // 兜底：getDataFolder() 可能因 Paper 版本差异返回非预期路径，用绝对路径重读
                    String absPath = plugin.getDataFolder().getAbsolutePath()
                            + java.io.File.separator + AGREEMENT_DIR + java.io.File.separator + "action.json";
                    try {
                        String json2 = new String(Files.readAllBytes(java.nio.file.Paths.get(absPath)));
                        parseJsonConfig(json2, config);
                        loaded = true;
                        plugin.getLogger().info("[自定义屏幕] 兜底路径加载 action.json 成功: " + absPath
                                + "（deny=" + config.denyAction + "）");
                    } catch (IOException ex2) {
                        plugin.getLogger().severe("[自定义屏幕] 兜底路径也读取失败: " + ex2.getMessage()
                                + "，action.json 未生效，deny 动作保持默认 kick（不删 DB，仅踢出）。"
                                + "请检查 用户协议/action.json 是否存在且 JSON 合法。");
                    }
                }
            }
        }
        return config;
    }

    /**
     * ★ 12-04：从 markdown 提取 ```json 围栏块内的 JSON 文本（null = 全文没有 json 围栏）。
     * ① 大小写不敏感找 ```json 开围栏（容忍 ```JSON / 围栏后空白）；
     * ② 闭围栏 ``` 找不到时取到文末（容错缺尾围栏——生产实锤 jia_nan.md）；
     * ③ 平衡花括号提取（嵌套 deny 对象完整保留，不再被正则截断）。
     */
    private String extractEmbeddedJson(String content) {
        if (content == null) return null;
        int fence = indexOfJsonFence(content);
        if (fence < 0) return null;
        int bodyStart = content.indexOf('\n', fence);
        bodyStart = (bodyStart < 0) ? content.length() : bodyStart + 1;
        int close = content.indexOf("```", bodyStart);
        String body = (close < 0) ? content.substring(bodyStart) : content.substring(bodyStart, close);
        return extractBalancedJson(body);
    }

    /** 大小写不敏感找 ```json 开围栏（围栏后须跟空白换行，防止误匹配正文里的裸词）。 */
    private int indexOfJsonFence(String content) {
        String lower = content.toLowerCase();
        int pos = lower.indexOf("```json");
        while (pos >= 0) {
            int j = pos + 7;
            // ★ 只跳空格/tab（不能跳 \r\n——换行被吃光就没法确认围栏行结束，探针实测此 bug）
            while (j < content.length() && (content.charAt(j) == ' ' || content.charAt(j) == '\t')) j++;
            if (j < content.length() && (content.charAt(j) == '\n' || content.charAt(j) == '\r')) {
                return pos;
            }
            pos = lower.indexOf("```json", pos + 7);
        }
        return -1;
    }

    /** 平衡花括号提取：从第一个 { 起配对扫描（尊重字符串内转义），depth 归零处截取。 */
    private String extractBalancedJson(String body) {
        int start = body.indexOf('{');
        if (start < 0) return null;
        int depth = 0;
        boolean inStr = false;
        for (int i = start; i < body.length(); i++) {
            char c = body.charAt(i);
            if (inStr) {
                if (c == '\\') { i++; continue; }
                if (c == '"') inStr = false;
            } else {
                if (c == '"') inStr = true;
                else if (c == '{') depth++;
                else if (c == '}') {
                    depth--;
                    if (depth == 0) return body.substring(start, i + 1);
                }
            }
        }
        return null; // 花括号不平衡
    }

    private void parseJsonConfig(String json, ActionConfig config) {
        try {
            parseJsonObject(json, config);
            return;
        } catch (Exception ex) {
            plugin.getLogger().warning("[自定义屏幕] JSON 配置解析失败: " + ex.getMessage()
                    + "（原文: " + json.replace("\n", "\\n").replace("\r", "") + "），尝试容错修复…");
        }
        // ★ 12-04 容错：成员字符串之间缺逗号（生产实锤 jia_nan.md "accept":"" 后缺逗号）
        //   ——补上成员间缺失逗号再试一次；修复成功则正常生效，失败保持默认值并大声留痕。
        String fixed = json.replaceAll("(\"(?:[^\"\\\\]|\\\\.)*\"\\s*)(\\s*\\n\\s*\")", "$1,$2");
        if (!fixed.equals(json)) {
            try {
                parseJsonObject(fixed, config);
                plugin.getLogger().info("[自定义屏幕] JSON 容错修复成功（已补成员间缺失逗号）");
                return;
            } catch (Exception ex2) {
                plugin.getLogger().warning("[自定义屏幕] JSON 容错修复后仍解析失败: " + ex2.getMessage()
                        + "（deny 保持默认 kick，请检查 JSON 语法）");
            }
        }
    }

    /** 解析单个 JSON 对象到 config（严格模式，异常向上抛由 parseJsonConfig 兜底）。 */
    private void parseJsonObject(String json, ActionConfig config) {
        com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
        // accept
        if (obj.has("accept")) {
            com.google.gson.JsonElement el = obj.get("accept");
            if (el.isJsonPrimitive()) {
                config.acceptAction = el.getAsString();
            } else if (el.isJsonObject()) {
                com.google.gson.JsonObject ao = el.getAsJsonObject();
                if (ao.has("action")) config.acceptAction = ao.get("action").getAsString();
            }
        }
        // deny
        if (obj.has("deny")) {
            com.google.gson.JsonElement el = obj.get("deny");
            if (el.isJsonPrimitive()) {
                // ★ 125 续7：解析即归一化（trim+别名），保证 GUI 文案与 executeDenyAction 判定一致
                config.denyAction = normalizeAction(el.getAsString());
            } else if (el.isJsonObject()) {
                com.google.gson.JsonObject dobj = el.getAsJsonObject();
                if (dobj.has("action")) config.denyAction = normalizeAction(dobj.get("action").getAsString());
            }
        }
    }

    // ==================== 聊天命令支持（Java 版 TextDialog 后续确认）====================

    /**
     * 监听聊天：Java 版玩家在 TextDialog 输入签名后，回复 sign/deny 确认。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(PlayerChatEvent e) {
        Player p = e.getPlayer();
        PendingSign ps = pendingSigs.get(p.getUniqueId());
        if (ps == null) return;

        String msg = e.getMessage().trim().toLowerCase();
        String draft = draftSignatures.get(p.getUniqueId());

        // 第一阶段：玩家输入签名（游戏ID）
        if (draft == null || draft.isEmpty()) {
            // 检查是否想拒签（直接输入 deny/拒签）
            if (msg.equals("deny") || msg.equals("d") || msg.equals("拒签")) {
                confirmDeny(p, new File(ps.pendingFile).getName(), "");
                e.setCancelled(true);
                return;
            }
            // 否则视为签名输入
            if (!msg.equals("sign") && !msg.equals("s") && !msg.equals("签收")) {
                draftSignatures.put(p.getUniqueId(), e.getMessage().trim());
                p.sendMessage(Component.text("§a已记录签名：" + e.getMessage().trim()));
                p.sendMessage(Component.text("§e回复 §l/sign§r 签收 或 §l/deny§r 拒签（执行 " + ps.actions.denyAction + "）"));
                e.setCancelled(true);
                return;
            }
            // 输入了 sign/s/签收 但还没签名
            p.sendMessage(Component.text("§c请先输入您的游戏ID作为签名，再回复 sign 签收"));
            e.setCancelled(true);
            return;
        }

        // 第二阶段：已有签名，等确认
        if (msg.equals("sign") || msg.equals("s") || msg.equals("签收")) {
            if (!draft.equalsIgnoreCase(p.getName())) {
                // ★ 125 续15f 解耦：聊天里乱写签名=闲杂人员，走拒签路径（executeDenyAction）而非"用户协议送客"路径。
                p.sendMessage(Component.text("§c签名「" + draft + "」与您的游戏ID（" + p.getName() + "）不匹配，闲杂人员过不了门禁，将执行拒签动作。"));
                executeDenyAction(p, ps.actions, ps.isJsonBlock, ps);
                cleanupUI(p);
                pendingSigs.remove(p.getUniqueId());
                draftSignatures.remove(p.getUniqueId());
                e.setCancelled(true);
                return;
            }
            handleAccept(p, ps, draft);
            e.setCancelled(true);
            return;
        }

        if (msg.equals("deny") || msg.equals("d") || msg.equals("拒签")) {
            confirmDeny(p, new File(ps.pendingFile).getName(), draft);
            e.setCancelled(true);
            return;
        }
    }

    // ==================== 自定义屏幕 Dialog 点击处理 ====================

    /**
     * 处理 Java 版自定义屏幕（Dialog API）的按钮点击。
     * 签收按钮 → 读取签名输入框 → 校验 → 落盘回执；
     * 拒签按钮 → 执行拒签动作。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onCustomClick(io.papermc.paper.event.player.PlayerCustomClickEvent e) {
        if (e.getDialogResponseView() == null) return;

        // 通过 IP 匹配在线玩家
        var connection = e.getCommonConnection();
        if (connection == null) return;

        java.net.SocketAddress addr = connection.getAddress();
        if (!(addr instanceof java.net.InetSocketAddress)) return;
        String ip = ((java.net.InetSocketAddress) addr).getAddress().getHostAddress();

        Player p = null;
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (online.getAddress() != null && online.getAddress().getAddress().getHostAddress().equals(ip)) {
                p = online;
                break;
            }
        }
        if (p == null) return;

        PendingSign ps = pendingSigs.get(p.getUniqueId());
        if (ps == null) return;

        io.papermc.paper.dialog.DialogResponseView view = e.getDialogResponseView();
        String signature = view.getText("signature");
        plugin.getLogger().info("[自定义屏幕] " + p.getName() + " 自定义屏幕点击, 签名=" + signature);

        if (signature != null && !signature.isEmpty()) {
            if (signature.equalsIgnoreCase(p.getName())) {
                handleAccept(p, ps, signature);
            } else {
                // ★ 125 续15f 解耦：乱写签名=闲杂人员，走拒签路径（executeDenyAction）而非"用户协议送客"路径。
                p.sendMessage(Component.text("§c签名「" + signature + "」与您的游戏ID（" + p.getName() + "）不匹配，闲杂人员过不了门禁，将执行拒签动作。"));
                executeDenyAction(p, ps.actions, ps.isJsonBlock, ps);
                cleanupUI(p);
                pendingSigs.remove(p.getUniqueId());
                draftSignatures.remove(p.getUniqueId());
            }
        } else {
            confirmDeny(p, new File(ps.pendingFile).getName(), "");
        }
    }

    /**
     * 处理 /sdf1_login sign [signature] 命令（备用，无需指定标题——自动匹配当前待签收）。
     * @return true 已处理，false 未处理（非签收命令）
     */
    public boolean handleSignCommand(Player p, String[] args) {
        PendingSign ps = pendingSigs.get(p.getUniqueId());
        if (ps == null) {
            p.sendMessage(Component.text("§c未找到待签收通知，请重新上线"));
            return true;
        }
        String signature = args.length > 0 ? args[0] : draftSignatures.getOrDefault(p.getUniqueId(), "");
        handleAccept(p, ps, signature);
        return true;
    }

    /**
     * 处理 /sdf1_login deny 命令（备用，自动匹配当前待签收）。
     * @return true 已处理，false 未处理
     */
    public boolean handleDenyCommand(Player p, String[] args) {
        PendingSign ps = pendingSigs.get(p.getUniqueId());
        if (ps == null) {
            p.sendMessage(Component.text("§c未找到待签收通知"));
            return true;
        }
        confirmDeny(p, new File(ps.pendingFile).getName(), draftSignatures.get(p.getUniqueId()));
        return true;
    }

    /**
     * 处理 /sdf1_login confirm deny <title> 命令（二次确认，备用）。
     */
    public void handleConfirmDeny(Player p, String[] args) {
        if (args.length < 2) {
            p.sendMessage(Component.text("§c用法: /sdf1_login confirm deny <标题>"));
            return;
        }
        confirmDeny(p, args[1], draftSignatures.get(p.getUniqueId()));
    }

    /**
     * 处理 /sdf1_login cancel 命令（取消拒签）。
     */
    public void handleCancelDeny(Player p) {
        cancelDeny(p);
    }

    /**
     * 处理 /sdf1_login sign-accept <title> [signature] 命令（Java 版备用）。
     */
    public boolean handleSignAcceptCommand(Player p, String[] args) {
        if (args.length < 1) return false;
        String title = args[0];
        String signature = args.length > 1 ? args[1] : "";
        PendingSign ps = pendingSigs.get(p.getUniqueId());
        if (ps == null) {
            p.sendMessage(Component.text("§c未找到待签收通知"));
            return true;
        }
        if (!new File(ps.pendingFile).getName().contains(title)) {
            p.sendMessage(Component.text("§c标题不匹配"));
            return true;
        }
        handleAccept(p, ps, signature);
        return true;
    }

    // ==================== 内部类 ====================

    private static class PendingSign {
        final String pendingFile;   // 绝对路径（用户协议/player.md 或 公告/自定义屏幕/玩家.标题.md）
        final String ackFileName;   // 回执文件名（全局协议=玩家名.md，玩家通知=原文件名）
        final String content;
        final ActionConfig actions;
        // ★ 125 续15h：标记来源（用户协议 / JSON 块公告）。
        //   JSON 块场景（pendingFile 含「公告/自定义屏幕」）的 actions.denyAction 来自 markdown 内嵌 json 块，
        //   executeDenyAction 不应再重新读 用户协议/action.json 覆盖（15f 漏改的根因：JSON 块 deny:kick 被用户协议 action.json 的 del 覆盖）。
        final boolean isJsonBlock;
        PendingSign(String pendingFile, String ackFileName, String content, ActionConfig actions, boolean isJsonBlock) {
            this.pendingFile = pendingFile;
            this.ackFileName = ackFileName;
            this.content = content;
            this.actions = actions;
            this.isJsonBlock = isJsonBlock;
        }
    }

    static class ActionConfig {
        String acceptAction = "";
        String denyAction = "kick";
        // ★ 12-01 复发根治：标记 deny 动作是否来自「内容内嵌 ```json 动作块」。
        //   true = 配置来自 markdown 内嵌 json 块（哪怕块为空 {} / deny 键缺失 / deny 值空），
        //         executeDenyAction 必须信任此源，绝不重读 用户协议/action.json 覆盖。
        //   false = 来自 用户协议/action.json 文件（或默认 kick），允许入口重读刷新。
        boolean fromJsonBlock = false;
    }
}

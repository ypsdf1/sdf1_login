package Sdf1_login;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ★ 125 续15g：/rules 指令双通道（GUI 成书阅读 + 可选 CLI 分页）
 *
 * 设计（★125 续15l 修订）：
 * - /rules            默认走 GUI（成书阅读：每个已签协议一个 BOOK 物品，点 BOOK → 书与笔全屏阅读）
 * - /rules gui        同默认（显式 GUI）
 * - /rules <协议名>   直接打开该协议的书与笔（成书 UI，内容不在聊天框打印）
 * - /rules cli        进入「聊天框分页」模式（可选）：仅 数字/协议名/prev/next/back/quit 生效，
 *                     其它聊天放行；15 秒无操作自动结束，绝不吞普通聊天
 * - 数据来源：
 *   - 用户协议：用户协议/签收回执/<玩家名>.md（全局协议，回执里的「来源：xxx.md」指回原文）
 *   - 玩家通知：公告/自定义屏幕/签收回执/玩家名.标题.md
 */
public class RulesCLIManager implements Listener {

    private final Main plugin;

    // ===== 可选：聊天框分页模式 =====
    // 处于分页模式的玩家（按名）
    private final Set<String> cliActive = ConcurrentHashMap.newKeySet();
    // 分页模式下当前查看的协议 key
    private final Map<UUID, String> viewing = new ConcurrentHashMap<>();
    // 分页模式下当前页码
    private final Map<UUID, Integer> currentPage = new ConcurrentHashMap<>();
    // 分页模式自动结束任务（15s 无操作 → 退出，防止永久吞聊天）
    private final Map<UUID, BukkitTask> cliTimer = new ConcurrentHashMap<>();
    private static final int CLI_TIMEOUT_MS = 15000;
    private static final int PAGE_SIZE = 150;

    // 签收回执目录常量（与 CustomScreenManager 对齐）
    private static final String AGREEMENT_DIR = "用户协议";
    private static final String NOTIFICATION_DIR = "公告/自定义屏幕";
    private static final String ACK_DIR_AGREEMENT = AGREEMENT_DIR + "/签收回执";
    private static final String ACK_DIR_NOTIFICATION = NOTIFICATION_DIR + "/签收回执";

    // GUI 标题（ASCII，基岩版可识别）
    private static final String GUI_TITLE = "RULES_MENU";

    public RulesCLIManager(Main plugin) {
        this.plugin = plugin;
        Bukkit.getPluginManager().registerEvents(this, plugin);
        plugin.getLogger().info("[用户协议] /rules 双通道管理器已注册（GUI 成书阅读 + 可选 CLI 分页）");
    }

    // ==================== 数据读取 ====================

    public LinkedHashMap<String, String> listSignedAgreements(String playerName) {
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        // 用户协议：玩家名.md
        File agrDir = new File(plugin.getDataFolder(), ACK_DIR_AGREEMENT);
        if (agrDir.exists()) {
            File ack = new File(agrDir, playerName + ".md");
            if (ack.exists() && ack.length() > 0) {
                String content = readFile(ack);
                String source = parseSource(content);
                File sourceFile = new File(agrDir.getParentFile(), source != null ? source : "用户协议.md");
                if (sourceFile.exists()) {
                    result.put(playerName + ".md", sourceFile.getAbsolutePath());
                }
            }
        }
        // 玩家通知：玩家名.标题.md（隐私隔离：只列该玩家自己的通知，不能看别人签的）
        File notiDir = new File(plugin.getDataFolder(), ACK_DIR_NOTIFICATION);
        if (notiDir.exists()) {
            File[] files = notiDir.listFiles((d, n) -> n.endsWith(".md") && n.startsWith(playerName + "."));
            if (files != null) {
                for (File f : files) {
                    String base = f.getName();
                    String content = readFile(f);
                    String source = parseSource(content);
                    File sourceFile = new File(notiDir.getParentFile(), source != null ? source : base);
                    if (sourceFile.exists()) {
                        result.put("公告:" + sourceFile.getName(), sourceFile.getAbsolutePath());
                    }
                }
            }
        }
        return result;
    }

    private String parseSource(String receiptContent) {
        if (receiptContent == null) return null;
        for (String line : receiptContent.split("\n")) {
            if (line.startsWith("来源：")) {
                return line.substring(3).trim();
            }
            if (line.startsWith("来源:")) {
                return line.substring(3).trim();
            }
        }
        return null;
    }

    private String readFile(File f) {
        try {
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            plugin.getLogger().warning("[用户协议] 读文件失败 " + f.getAbsolutePath() + ": " + ex.getMessage());
            return null;
        }
    }

    // ==================== 命令入口 ====================

    /**
     * 处理 /rules 命令。
     * <p>★ 125 续15l：默认开 GUI（成书阅读）；/rules &lt;协议名&gt; 直接开成书 UI；
     * /rules cli 进入可选的聊天框分页模式（15s 自动结束）。</p>
     * @param args /rules 后的参数（不含 rules 本身）
     * @return true 已处理
     */
    public boolean handleCommand(Player p, String[] args) {
        String sub = args.length > 0 ? args[0].toLowerCase() : "";

        // /rules gui / /rules 菜单 → 显式开 GUI
        if (sub.equals("gui") || sub.equals("菜单")) {
            openGUI(p);
            return true;
        }

        // /rules cli → 进入可选的聊天框分页模式
        if (sub.equals("cli")) {
            enterCliMode(p);
            return true;
        }

        // /rules prev|next|back|quit —— 仅 CLI 分页模式下才有效（否则视作子协议名）
        if ((sub.equals("prev") || sub.equals("next") || sub.equals("back")
                || sub.equals("quit") || sub.equals("q")) && cliActive.contains(p.getName())) {
            if (sub.equals("prev")) { movePage(p, -1); restartCliTimer(p); return true; }
            if (sub.equals("next")) { movePage(p, +1); restartCliTimer(p); return true; }
            if (sub.equals("back")) { closeViewer(p); restartCliTimer(p); return true; }
            exitCliMode(p, "§7已结束协议分页模式。");
            return true;
        }

        // /rules <协议名> [页码] → 直接打开成书 UI（GUI 主通道）
        if (args.length >= 1 && !sub.isEmpty()) {
            String target = args[0];
            int page = args.length > 1 ? parsePage(args[1]) : 1;
            openAgreement(p, target, page);
            return true;
        }

        // 无参 → 默认开 GUI
        openGUI(p);
        return true;
    }

    private int parsePage(String s) {
        try {
            int v = Integer.parseInt(s);
            return Math.max(1, v);
        } catch (Exception e) {
            return 1;
        }
    }

    // ==================== 可选：聊天框分页模式 ====================

    /** 进入 CLI 分页模式：列出已签协议 + 开 15s 自动结束。数字/协议名翻页，其它聊天放行。 */
    private void enterCliMode(Player p) {
        cliActive.add(p.getName());
        restartCliTimer(p);
        showList(p);
    }

    private void restartCliTimer(Player p) {
        cancelCliTimer(p);
        BukkitTask task = Bukkit.getScheduler().runTaskLater(plugin,
                () -> { cliActive.remove(p.getName()); cancelCliTimer(p); },
                CLI_TIMEOUT_MS / 50L);
        cliTimer.put(p.getUniqueId(), task);
    }

    private void cancelCliTimer(Player p) {
        BukkitTask t = cliTimer.remove(p.getUniqueId());
        if (t != null) t.cancel();
    }

    private void exitCliMode(Player p, String note) {
        cliActive.remove(p.getName());
        cancelCliTimer(p);
        viewing.remove(p.getUniqueId());
        currentPage.remove(p.getUniqueId());
        if (note != null) p.sendMessage(Component.text(note));
    }

    private void showList(Player p) {
        String name = p.getName();
        LinkedHashMap<String, String> signed = listSignedAgreements(name);
        p.sendMessage(Component.text("§d§l[用户协议] §f聊天分页模式（共 §e" + signed.size() + " §f份，15 秒无操作自动结束）："));
        int i = 0;
        for (String key : signed.keySet()) {
            i++;
            // ★ 125 续15i：key 是纯字符串直接拼接（不包 Component）
            p.sendMessage(Component.text("  §e" + i + "§f " + key));
        }
        if (i > 0) {
            p.sendMessage(Component.text("§7输入 §e1~" + i + "§7 调出原文 | prev/next 翻页 | back 返回 | quit 立即结束 | 普通聊天不受影响"));
        } else {
            p.sendMessage(Component.text("§7（暂无签收回执。请先完成用户协议签收流程。）"));
        }
    }

    /**
     * ★ 125 续15l：/rules 聊天输入。仅 CLI 分页模式且玩家确实在模式内才处理；
     * 只拦 数字 / 精确协议名 / prev|next|back|quit，其它一律放行（不打招呼、不 cancel、不吞）。
     * @param p 玩家
     * @param msg 聊天消息（已 trim）
     */
    public void onChat(Player p, String msg) {
        String name = p.getName();
        if (!cliActive.contains(name)) return;
        String m = msg.trim();
        if (m.isEmpty()) return;
        String low = m.toLowerCase();
        if (low.equals("quit") || low.equals("q")) { exitCliMode(p, "§7已结束协议分页模式。"); return; }
        if (low.equals("prev")) { movePage(p, -1); restartCliTimer(p); return; }
        if (low.equals("next")) { movePage(p, +1); restartCliTimer(p); return; }
        if (low.equals("back")) { closeViewer(p); restartCliTimer(p); return; }
        if (m.matches("\\d+")) { openAgreement(p, m, 1); restartCliTimer(p); return; }
        LinkedHashMap<String, String> signed = listSignedAgreements(name);
        boolean known = false;
        for (String k : signed.keySet()) {
            if (m.equalsIgnoreCase(k) || m.equals(k + ".md") || m.equals("公告:" + k)) {
                known = true;
                break;
            }
        }
        if (known) { openAgreement(p, m, 1); restartCliTimer(p); return; }
        // ★ 未知聊天：直接放行（不 cancel、不打招呼）——普通聊天绝不被吞
    }

    /**
     * 判断消息是否精确匹配该玩家已签的某个协议 key（供 Main.onChat 判断是否 cancel 聊天）。
     * @param name 玩家名
     * @param msg 聊天消息（已 trim）
     * @return true = 精确匹配（应拦截），false = 普通聊天（应放行）
     */
    public boolean matchesSignedAgreement(String name, String msg) {
        if (msg == null || msg.isEmpty()) return false;
        LinkedHashMap<String, String> signed = listSignedAgreements(name);
        for (String k : signed.keySet()) {
            if (msg.equalsIgnoreCase(k) || msg.equals(k + ".md") || msg.equals("公告:" + k)) {
                return true;
            }
        }
        return false;
    }

    /** 仅 CLI 分页模式内才返回 true（普通聊天 /rules 不介入）。 */
    public boolean isViewing(String name) {
        return cliActive.contains(name);
    }

    private void closeViewer(Player p) {
        viewing.remove(p.getUniqueId());
        currentPage.remove(p.getUniqueId());
        p.sendMessage(Component.text("§7已返回协议列表（仍在分页模式，15 秒无操作自动结束；quit 立即结束）。"));
    }

    /** 翻页（CLI 分页模式下）：dir=-1 上一页，+1 下一页 */
    private void movePage(Player p, int dir) {
        String key = viewing.get(p.getUniqueId());
        if (key == null) {
            p.sendMessage(Component.text("§7当前未查看任何协议，输入 1~N 调出原文。"));
            return;
        }
        int cur = currentPage.getOrDefault(p.getUniqueId(), 1);
        String content = findAgreementContent(key, p.getName());
        int total = content == null ? 1 : paginate(content, PAGE_SIZE).size();
        int next = cur + dir;
        if (next < 1 || next > total) {
            p.sendMessage(Component.text("§7已是第 " + (next < 1 ? "1" : String.valueOf(total)) + " 页（共 " + total + " 页），无法" + (dir < 0 ? "往前" : "往后") + "翻页。"));
            return;
        }
        currentPage.put(p.getUniqueId(), next);
        p.sendMessage(Component.text("§d§l[用户协议] §f「" + key + "」 §7(" + next + "/" + total + " 页)"));
        List<String> pages = paginate(content, PAGE_SIZE);
        String text = pages.get(next - 1);
        for (String line : text.split("\n")) {
            if (line.isEmpty()) continue;
            p.sendMessage(Component.text("§f" + line));
        }
        p.sendMessage(Component.text("§7prev 上一页 | next 下一页 | back 返回列表 | quit 退出 | 普通聊天不受影响"));
    }

    private String findAgreementContent(String key, String playerName) {
        LinkedHashMap<String, String> signed = listSignedAgreements(playerName);
        String path = signed.get(key);
        if (path == null) return null;
        // ★ 125 续15l-3：成书/CLI 展示前剥离 JSON 动作配置块（```json ... ```），
        //   避免 JSON 块泄漏进协议正文（与 CustomScreenManager.stripJsonBlock 同范式）。
        // ★ 125 续15l-4：再经 markdown 清洗成纯文本 —— 协议源是 markdown（###/-/ **/表格线），
        //   原样喂成书会显示裸符号与空 bullet（截图怪象），清洗后才适合阅读。
        String cleaned = stripJsonBlock(readFile(new File(path)));
        return markdownToPlain(cleaned);
    }

    /** 删除 ``` 围栏块（json 动作配置），保留其余正文。 */
    private String stripJsonBlock(String raw) {
        if (raw == null) return null;
        // 按 ``` 分段：奇数段是代码块（丢弃），偶数段是正文（保留）
        String[] parts = raw.split("```", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i += 2) {
            sb.append(parts[i]);
        }
        return sb.toString().trim();
    }

    /**
     * markdown → 纯文本（供成书 / CLI 阅读，避免裸 ### / ** / - / 表格线 泄漏进书页）。
     * 规则（行级）：
     *  - 行首 #/##/### 标题符 → 去 #，保留文字
     *  - 行首 - / * / + 无序列表符 → 去符，留文字（空 bullet「-」整行丢弃）
     *  - 行内 **加粗** / `代码` / [链接](url) → 去标记留文字
     *  - 表格分隔线 | --- | --- | 整行丢弃
     *  - 行首 &gt; 引用符 → 去符
     *  保留换行结构，供 paginate 折行。
     */
    private String markdownToPlain(String raw) {
        if (raw == null) return null;
        // 15m38 读 web通信-地址(插件自己的 PHP 工单系统 host), 链接去壳时补来源短标识
        //   命中该 host -> "插件PHP工单"; 否则按平台: gitee->Gitee issue, gitcode->GitCode issue, github->GitHub issue, mailto->邮箱
        String webHost = "";
        try {
            java.io.File pf = new java.io.File(plugin.getDataFolder(), "插件设置.txt");
            if (pf.exists()) {
                for (String pl : java.nio.file.Files.readAllLines(pf.toPath(), java.nio.charset.StandardCharsets.UTF_8)) {
                    pl = pl.trim();
                    if (pl.startsWith("web通信-地址=")) {
                        String wa = pl.substring("web通信-地址=".length()).trim();
                        webHost = wa.startsWith("https://") ? wa.substring(8) : (wa.startsWith("http://") ? wa.substring(7) : wa);
                        webHost = webHost.replaceAll("/.*$", "").trim();
                        break;
                    }
                }
            }
        } catch (Exception ignored) {}
        StringBuilder out = new StringBuilder();
        for (String line : raw.split("\n", -1)) {
            String s = line;
            // 表格分隔线（如 | :--- | ---: |）→ 整行丢弃
            if (s.trim().matches("^\\|?[\\s:|-]+$")) continue;
            // 标题 # 前缀
            s = s.replaceAll("^[\\s]*#+[\\s]*", "");
            // 无序列表符（- * + 后跟空格）
            s = s.replaceAll("^[\\s]*[-*+][\\s]+", "");
            // 引用 >
            s = s.replaceAll("^[\\s]*>[\\s]*", "");
            // 行内代码 `x` → x（保留内文，只删反引号；无捕获组）
            s = s.replace("`", "");
            // 加粗 **x** / __x__ → 删标记留文字
            s = s.replace("**", "").replace("__", "");
            // 斜体 *x* → 删标记
            s = s.replace("*", "");
            // 15m38 链接 [文字](url) → 去壳并补来源: 命中 web通信 host->插件PHP工单, 否则按平台特征(gitee/gitcode/github/mailto)
            if (s.contains("](")) {
                java.util.regex.Matcher lm = java.util.regex.Pattern.compile("\\[([^\\]]*)\\]\\(([^)]*)\\)").matcher(s);
                StringBuffer lb = new StringBuffer();
                while (lm.find()) {
                    String text = lm.group(1), url = lm.group(2);
                    // 15m41 成书UI竖排短词, 对齐 CustomScreenManager (长英文地址必劈, 用短词+聊天补完整url)
                    String src;
                    if (!webHost.isEmpty() && url.contains(webHost)) src = "官方工单";
                    else if (url.contains("gitee.com")) src = "官方工单(Gitee)";
                    else if (url.contains("gitcode.com")) src = "官方工单(GitCode)";
                    else if (url.contains("github.com")) src = "官方工单(GitHub)";
                    else if (url.startsWith("mailto:")) src = "官方邮箱";
                    else src = "";
                    String rep = src.isEmpty() ? text : text + "（" + src + "）";
                    lm.appendReplacement(lb, java.util.regex.Matcher.quoteReplacement(rep));
                }
                lm.appendTail(lb);
                s = lb.toString();
            } else {
                // 无链接: 旧逻辑删 (url) + [] 留字面(防残留 $N)
                s = s.replaceAll("\\]\\([^)]*\\)", "");
                s = s.replaceAll("\\[([^\\]]*)\\]", "$1");
                s = s.replaceAll("\\$\\d", "");
            }
            // 行尾多余空格
            s = s.replaceAll("[ \\t]+$", "");
            out.append(s).append("\n");
        }
        // 收敛连续空行为单空行（保持章节间距，不留大片空白）
        String text = out.toString().replaceAll("[ \\t]*\\n[ \\t]*\\n[ \\t]*\\n+", "\n\n");
        return text.trim();
    }

    /**
     * 分页：每页最多 pageSize 字。
     * ★ 125 续15l-9：改"语义边界切"——长行优先在最近的句号/分号/问号/叹号处断句，
     *   退而求其次在空格/换行处断，最后才按字数硬切。一条 bullet / 一句话尽量整条进同一页，
     *   避免"投票规则详见第六章第3节"这种半句被劈到下一页的断续感。
     *   （MC 成书按页切行，它不知道哪是句子边界，故我们在喂书前自己按语义切好）
     */
    private List<String> paginate(String content, int pageSize) {
        List<String> pages = new ArrayList<>();
        if (content == null || content.isEmpty()) {
            pages.add("（空协议原文）");
            return pages;
        }
        // 1) 语义切分：每个逻辑行（trim 后）若超长，优先在最近的句子标点处断
        List<String> segs = new ArrayList<>();
        for (String line : content.split("\n", -1)) {
            String l = line.trim();
            if (l.isEmpty()) { segs.add(""); continue; }
            if (l.length() <= pageSize) { segs.add(l); continue; }
            // 长行：在 [0, pageSize) 范围内从后往前找最近的句子边界标点（。！？；；、），在其后断
            int cut = findSemanticCut(l, pageSize);
            StringBuilder built = new StringBuilder();
            String remain = l;
            while (remain.length() > 0) {
                if (remain.length() <= pageSize) {
                    built.append(remain);
                    remain = "";
                } else {
                    int c = findSemanticCut(remain, pageSize);
                    built.append(remain, 0, c).append('\n');
                    remain = remain.substring(c);
                }
            }
            // 把 built 按 \n 拆回多段（已保证每段 ≤ pageSize）
            for (String s : built.toString().split("\n")) {
                if (!s.isEmpty()) segs.add(s.trim());
            }
        }
        // 2) 按页累积段 + 章节粘连（★ 125 续15l-10b 重写）：
        //    逐段塞进当前页；封页前回找「当前页里最后一个章节标题段」，
        //    若它不是本页首段（说明前面还有上一章内容）且其后还跟着同章条目，
        //    就把「该标题 + 其后所有段」整体扣到下一页开头，
        //    让「章节标题与整章条目同页」，玩家翻页绝不看到孤儿 bullet / 半章。
        //    这样「1. 玩家权利」标题永远和它的 4 条 bullet 在同一页，
        //    下一章标题（「三、运营方…」）不会被压到本页尾。
        List<String> nonEmpty = new ArrayList<>();
        for (String seg : segs) {
            if (!seg.isEmpty()) nonEmpty.add(seg);
        }
        int i = 0;
        while (i < nonEmpty.size()) {
            // 预取：从 i 起能塞进一页的连续段
            List<String> buf = new ArrayList<>();
            int blen = 0;
            while (i < nonEmpty.size()) {
                String seg = nonEmpty.get(i);
                int addLen = seg.length() + 1;
                if (!buf.isEmpty() && blen + addLen > pageSize) break;
                buf.add(seg);
                blen += addLen;
                i++;
            }
            // 章节粘连：buf 里回找最后一个标题段（从后往前第一个 isSectionTitle）
            int lastTitle = -1;
            for (int k = buf.size() - 1; k >= 0; k--) {
                if (isSectionTitle(buf.get(k))) { lastTitle = k; break; }
            }
            if (lastTitle > 0) {
                // 标题在 buf 中间/尾，且前还有上一章内容 → 把「标题..末」移到下一页
                List<String> head = new ArrayList<>(buf.subList(0, lastTitle));
                List<String> tail = new ArrayList<>(buf.subList(lastTitle, buf.size()));
                if (!head.isEmpty()) {
                    pages.add(String.join("\n", head).trim());
                }
                // tail 作为下一页开头，剩余段继续累积到下一页
                List<String> cur = tail;
                int curLen = 0;
                for (String x : cur) curLen += x.length() + 1;
                while (i < nonEmpty.size()) {
                    String seg2 = nonEmpty.get(i);
                    int add2 = seg2.length() + 1;
                    if (curLen + add2 > pageSize) break;
                    cur.add(seg2);
                    curLen += add2;
                    i++;
                }
                pages.add(String.join("\n", cur).trim());
                continue;
            }
            // 无粘连：整 buf 封一页
            pages.add(String.join("\n", buf).trim());
        }

        if (pages.isEmpty()) pages.add("（空协议原文）");
        return pages;
    }

    /** ★ 125 续15l-16：成书切法改「固定字数硬切 + 残句续下一页」。
     *  不再在句末标点切（那样切点在句子边界，下一页从下一个完整词开新句，读着像断章/两篇，
     *  玩家反馈"插件截断后不能像复制粘贴那样续写"）。
     *  现在：在 limit 处按字数硬切（保留 5 字余量到 limit-5，防成书 UI 竖排一行约 15 字符
     *  折行溢出），残句（limit-5 之后）直接续到下一页开头。整篇读着像连续段落，无断章感，
     *  等同用户手动复制粘贴的连续阅读体验。方法名/签名不变，调用点无需改。 */
    /**
     * 15m39 句末语义切(对齐 CustomScreenManager 15m34): 在 limit 附近找句末标点/段落边界/英文词边界切,
     * 避免"工单系统（GitHub issue）或发送申诉内容至mcserver@"被 15l-16 纯 limit-5 硬切劈在
     * "GitHub|issue"/"m|cserver@"处。切点落标点不劈词; 找不到标点则回退英文词边界, 再兜底硬切。
     */
    private int findSemanticCut(String s, int limit) {
        if (s.length() <= limit) return s.length();
        int searchEnd = Math.min(s.length(), limit + 10);
        // ① 段落边界 \n(在 [limit-25, limit+10] 内, 整行翻页不劈标题)
        for (int i = searchEnd - 1; i >= 0; i--) {
            if (s.charAt(i) == '\n') {
                int pcut = i + 1;
                if (pcut >= limit - 25 && pcut <= limit + 10) return pcut;
            }
        }
        // ② 句末标点(。！？；)在 [limit-25, limit+10] 内
        for (int i = searchEnd - 1; i >= 0; i--) {
            char c = s.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '；') {
                int scut = i + 1;
                if (scut >= limit - 25 && scut <= limit + 10) return scut;
            }
        }
        // ③ 英文词边界: 切点若劈在 ASCII 英文单词中间(前字=字母且后字=字母且都<128), 回退到单词起点前
        int cut = limit;
        char prev = s.charAt(cut - 1);
        char next = (cut < s.length()) ? s.charAt(cut) : 0;
        if (Character.isLetter(prev) && Character.isLetter(next) && prev < 128 && next < 128) {
            int wordStart = cut;
            while (wordStart > 0 && Character.isLetter(s.charAt(wordStart - 1)) && s.charAt(wordStart - 1) < 128) wordStart--;
            return Math.max(wordStart, limit - 25);
        }
        // ④ 逗号/顿号退化([limit-25, limit]内), 兜底硬切 limit-5
        for (int i = Math.min(s.length() - 1, limit - 1); i >= limit - 25; i--) {
            char c = s.charAt(i);
            if (c == '，' || c == ',' || c == '、' || c == ' ') return i + 1;
        }
        return Math.max(1, limit - 5);
    }

    /** ★ 125 续15l-10b：判断一行（清洗后）是否为章节标题，用于章节粘连分页。
     *  匹配：N. xxx（1. 玩家权利）/ #..# xxx / 第X、xxx / 一二三、xxx。 */
    private boolean isSectionTitle(String line) {
        String l = line.trim();
        if (l.isEmpty()) return false;
        return l.matches("^\\d+\\.\\s.*")
                || l.matches("^#{1,6}\\s.*")
                || l.matches("^第[一二三四五六七八九十]+、.*")
                || l.matches("^[一二三四五六七八九十]+、.*");
    }

    // ==================== GUI（按钮式：选协议 + 翻页，领地范式）====================

    /** GUI 标题（ASCII，基岩版可识别） */
    private static final String GUI_TITLE_LIST = "RULES_MENU";
    // 每个玩家当前 GUI 页码
    private final Map<UUID, Integer> guiPage = new ConcurrentHashMap<>();
    private static final int GUI_PAGE_SIZE = 45; // 0~44 槽位给协议按钮

    private ItemStack mkItem(Material mat, String name, String... lore) {
        ItemStack item = new ItemStack(mat);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(name);
            if (lore.length > 0) meta.setLore(java.util.Arrays.asList(lore));
            item.setItemMeta(meta);
        }
        return item;
    }

    /**
     * 打开 /rules GUI（按钮式，原样参考领地 AreaGUIManager）：
     * 上方 0~44 槽位 = 已签协议按钮（点击直接开成书 UI 阅读）；
     * 底部 45/48/53 = 上一页/关闭/下一页。
     * 内容不在聊天框打印；点协议按钮 → 书与笔成书全屏阅读。
     */
    public void openGUI(Player p) {
        openGuiPage(p, guiPage.getOrDefault(p.getUniqueId(), 0));
    }

    private void openGuiPage(Player p, int page) {
        guiPage.put(p.getUniqueId(), page);
        LinkedHashMap<String, String> signed = listSignedAgreements(p.getName());
        List<String> keys = new ArrayList<>(signed.keySet());
        Inventory inv = Bukkit.createInventory(null, 54, GUI_TITLE_LIST);

        int start = page * GUI_PAGE_SIZE;
        int end = Math.min(start + GUI_PAGE_SIZE, keys.size());

        for (int i = start; i < end; i++) {
            String key = keys.get(i);
            int slot = i - start;
            // ★ 125 续15l-4：预览也走 JSON 块剥离 + markdown 清洗，避免裸符号进 lore
            String content = markdownToPlain(stripJsonBlock(readFile(new File(signed.get(key)))));
            String preview = truncatePreview(content, 100);
            List<String> lore = new ArrayList<>();
            lore.add("§7前 100 字预览：");
            lore.add("§f" + (preview != null ? preview : "（空）"));
            lore.add("");
            lore.add("§a点击 → 书与笔成书 UI 阅读全文");
            lore.add("§7可翻页 / 合上 / 随时返回菜单");
            inv.setItem(slot, mkItem(Material.BOOK, "§e§l📜 " + key,
                    lore.toArray(new String[0])));
        }

        if (keys.isEmpty()) {
            inv.setItem(22, mkItem(Material.BARRIER, "§c§l未签收任何协议",
                    "§7先完成用户协议签收流程，", "§7再 /rules 查看原文。"));
        }

        // 底部分页控制（对齐领地 T_LAND_LIST：45 上一页 / 48 关闭 / 53 下一页）
        int totalPages = Math.max(1, (int) Math.ceil((double) keys.size() / GUI_PAGE_SIZE));
        if (page > 0) {
            inv.setItem(45, mkItem(Material.ARROW, "§e§l上一页", "§7点击返回上一页"));
        }
        inv.setItem(48, mkItem(Material.NETHER_STAR, "§c§l关闭菜单", "§7点击关闭 /rules 菜单"));
        inv.setItem(49, mkItem(Material.PAPER, "§7§l" + (page + 1) + "/" + totalPages + " 页", ""));
        if (page < totalPages - 1) {
            inv.setItem(53, mkItem(Material.ARROW, "§e§l下一页", "§7点击进入下一页"));
        }
        p.openInventory(inv);
    }

    private String truncatePreview(String content, int maxChars) {
        if (content == null) return null;
        content = content.replaceAll("\\s+", " ").trim();
        if (content.length() <= maxChars) return content;
        return content.substring(0, maxChars) + "…";
    }

    /** GUI 点击分发（对齐领地 onInvClick：按 getTitle() 精确匹配 + 槽位判断） */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onGuiClick(InventoryClickEvent e) {
        String title = e.getView().getTitle();
        if (!GUI_TITLE_LIST.equals(title)) return;
        if (!(e.getWhoClicked() instanceof Player)) return;
        Player p = (Player) e.getWhoClicked();
        int raw = e.getRawSlot();
        e.setCancelled(true); // 防拿走 GUI 物品

        if (raw < 0) return; // 玩家自身物品栏

        LinkedHashMap<String, String> signed = listSignedAgreements(p.getName());
        List<String> keys = new ArrayList<>(signed.keySet());
        int page = guiPage.getOrDefault(p.getUniqueId(), 0);
        int start = page * GUI_PAGE_SIZE;
        int end = Math.min(start + GUI_PAGE_SIZE, keys.size());

        // 协议按钮（0~44 槽位）
        if (raw >= 0 && raw < (end - start)) {
            String key = keys.get(start + raw);
            if (e.isLeftClick() && !e.isShiftClick()) {
                p.closeInventory();
                openBook(p, key);
            }
            return;
        }
        // 分页控制
        int totalPages = Math.max(1, (int) Math.ceil((double) keys.size() / GUI_PAGE_SIZE));
        if (raw == 45 && page > 0) {
            openGuiPage(p, page - 1);
        } else if (raw == 53 && page < totalPages - 1) {
            openGuiPage(p, page + 1);
        } else if (raw == 48) {
            p.closeInventory();
            guiPage.remove(p.getUniqueId());
        }
    }

    /** 调出指定协议：打开成书 UI（供 /rules <名> 子命令）。 */
    private void openAgreement(Player p, String target, int page) {
        String name = p.getName();
        LinkedHashMap<String, String> signed = listSignedAgreements(name);
        if (signed.isEmpty()) {
            p.sendMessage(Component.text("§c您尚未签收任何协议。"));
            return;
        }
        String key = null;
        if (target.matches("[0-9]+")) {
            int idx = Integer.parseInt(target) - 1;
            List<String> keys = new ArrayList<>(signed.keySet());
            if (idx >= 0 && idx < keys.size()) key = keys.get(idx);
        } else {
            key = target;
            if (!signed.containsKey(key) && !key.startsWith("公告:")) {
                key = "公告:" + key;
                if (!signed.containsKey(key)) key = null;
            }
        }
        if (key == null || !signed.containsKey(key)) {
            p.sendMessage(Component.text("§c未找到协议「" + target + "」。当前已签：" + signed.keySet()));
            return;
        }
        openBook(p, key);
    }

    /**
     * 打开成书 UI：Material.WRITTEN_BOOK（成书）的 BookMeta + Player.openBook 全屏阅读。
     * ★ 125 续15l-2：Paper 26.3 中 Material.BOOK 的 ItemMeta 不是 BookMeta（新 NBT 体系），
     *   改用 Material.WRITTEN_BOOK（和 WebManager 小票同范式），强转 BookMeta 成功。
     * ★ 125 续15l-7d：统一走 CustomScreenManager.createBookItem 的贪心 380 分页
     *   （与 GUI 书与笔同一路径，不再用本类的 paginate(150)），
     *   否则 /rules 与 GUI 成书页数不一致（/rules 36 页 vs GUI 11 页）。
     * 仅当 openBook 异常时才回退聊天贴全文。
     */
    private void openBook(Player p, String key) {
        String content = findAgreementContent(key, p.getName());
        if (content == null) {
            p.sendMessage(Component.text("§c协议原文「" + key + "」读取失败。"));
            return;
        }
        try {
            // ★ 15l-7d：统一走 CustomScreenManager 的贪心 380 分页（与 GUI 书与笔一致）
            org.bukkit.inventory.ItemStack book =
                    ((CustomScreenManager) ((Main) plugin).getCustomScreenManager())
                            .buildBookItem(content, key);
            org.bukkit.inventory.meta.ItemMeta rawMeta = book.getItemMeta();
            if (!(rawMeta instanceof org.bukkit.inventory.meta.BookMeta)) {
                p.sendMessage(Component.text("§c成书元数据创建失败（WRITTEN_BOOK 的 ItemMeta 不是 BookMeta）。"));
                return;
            }
            org.bukkit.inventory.meta.BookMeta bm = (org.bukkit.inventory.meta.BookMeta) rawMeta;
            p.openBook(bm);
            int pageCount = ((org.bukkit.inventory.meta.BookMeta) book.getItemMeta()).getPages().size();
            p.sendMessage(Component.text("§a已打开成书「" + key + "」（共 " + pageCount + " 页），右键翻页，合上后再次右键可继续。"));
            // 15m41 成书里链接只放短词(官方工单/官方邮箱, 竖排不劈), 完整地址这里聊天补(横排不劈), 读者成书看短词聊天看完整
            List<String> urls = extractLinkUrls(content);
            if (!urls.isEmpty()) {
                StringBuilder tip = new StringBuilder("§e[申诉渠道完整地址] §7");
                for (int k = 0; k < urls.size(); k++) {
                    if (k > 0) tip.append(" §7| ");
                    tip.append("§f").append(urls.get(k));
                }
                p.sendMessage(Component.text(tip.toString()));
            }
        } catch (Exception ex) {
            plugin.getLogger().warning("[用户协议] openBook 失败 " + key + ": " + ex.getMessage());
            p.sendMessage(Component.text("§c成书打开失败，改用聊天展示原文："));
            for (String pg : paginate(content, 150)) p.sendMessage(Component.text("§7" + pg));
        }
    }

    /** 15m41 提取 markdown 内容里所有 [text](url) 的 url(去重保序), 供开成书时聊天补完整地址. */
    private java.util.List<String> extractLinkUrls(String rawContent) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (rawContent == null) return out;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\[([^\\]]*)\\]\\(([^)]*)\\)").matcher(rawContent);
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        while (m.find()) {
            String url = m.group(2).trim();
            if (!url.isEmpty() && !url.equals("#") && seen.add(url)) out.add(url);
        }
        return out;
    }
}

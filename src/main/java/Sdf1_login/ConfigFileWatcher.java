package Sdf1_login;

import com.google.gson.JsonParser;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 配置文件自修复：监听本插件所有 JSON / MD 配置文件的指纹（sha256），
 * 指纹发生变化的瞬间校验格式，不通过就自动修复（规则 1:1 移植自 IDE 插件 EdgeFixerRules）。
 *
 * <p>JSON 配置（整篇即 JSON）：括号配平、补逗号、补闭合、删多余符号、删非法空引号、清空行。
 * <p>MD 配置：内联 JSON 区域（fenced / 裸块）同上修复；表格行缺闭合 | 自动补。
 *
 * <p>幂等：修复收敛到不动点后写回并更新指纹，再次触发零编辑。
 */
public class ConfigFileWatcher {

    private final Main plugin;
    /** 相对 dataFolder 的路径 → 内容指纹 */
    private final Map<String, String> fingerprints = new HashMap<>();
    /** 无法修复/部分修复按指纹去重：rel → 上次上报时的指纹（形态变化才再报） */
    private final Map<String, String> reportedUnfixable = new HashMap<>();
    private boolean armed = false;

    public ConfigFileWatcher(Main plugin) {
        this.plugin = plugin;
    }

    /** 启动：初始快照（不修存量文件，只记录指纹），随后周期扫描 */
    public void start() {
        snapshot();
        new BukkitRunnable() {
            @Override
            public void run() {
                checkAll();
            }
        }.runTaskTimer(plugin, 100L, 100L); // 每 5 秒扫一遍（文件都很小）
    }

    /** 递归收集所有 .json / .md（排除 bash 目录——那是 shell 授权文件，格式特殊不修） */
    private ArrayList<File> collectConfigFiles(File root) {
        ArrayList<File> out = new ArrayList<>();
        collect(root, root.getAbsolutePath(), out);
        return out;
    }

    private void collect(File dir, String rootPath, ArrayList<File> out) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            String rel = f.getAbsolutePath().substring(rootPath.length()).replace('\\', '/');
            if (f.isDirectory()) {
                if (rel.startsWith("/bash") || rel.equals("/bash")) continue;
                // ★ 辅助功能配置文件不监听——用户手动改值，watcher 修复会盖掉
                if (rel.startsWith("/辅助功能")) continue;
                collect(f, rootPath, out);
            } else if (f.isFile()) {
                String name = f.getName().toLowerCase();
                if (name.endsWith(".json") || name.endsWith(".md")) out.add(f);
            }
        }
    }

    /** 初始快照：只记指纹，不修复（避免开服就把历史文件全动一遍） */
    private void snapshot() {
        for (File f : collectConfigFiles(plugin.getDataFolder())) {
            try {
                fingerprints.put(relName(f), sha256(Files.readAllBytes(f.toPath())));
            } catch (Exception ignored) {
            }
        }
        armed = true;
    }

    /** 周期扫描：指纹变化 → 校验修复 */
    public void checkAll() {
        if (!armed) return;
        for (File f : collectConfigFiles(plugin.getDataFolder())) {
            String rel = relName(f);
            byte[] bytes;
            try {
                bytes = Files.readAllBytes(f.toPath());
            } catch (Exception e) {
                continue;
            }
            String fp = sha256(bytes);
            String prev = fingerprints.get(rel);
            if (prev == null) {
                // 新文件：只记录
                fingerprints.put(rel, fp);
                reportedUnfixable.remove(rel);
                continue;
            }
            if (prev.equals(fp)) continue; // 未变化
            // ★ 指纹变化：校验 + 自动修复
            fingerprints.put(rel, fp); // 先更新，避免修复过程中重复触发
            repairFile(f, rel, bytes);
        }
    }

    private String relName(File f) {
        return f.getAbsolutePath().substring(plugin.getDataFolder().getAbsolutePath().length())
                .replace('\\', '/');
    }

    /** 校验并修复单个文件：修语法 → 套格式 → 双 OK 才写回；如实上报，绝不虚假、绝不刷屏 */
    private void repairFile(File f, String rel, byte[] bytes) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        boolean isJson = rel.toLowerCase().endsWith(".json");
        // 第一步：修语法（括号配平/补逗号/删多余符号/清空行）
        String fixed;
        if (isJson) {
            fixed = EdgeFixerRules.convergeSaveText(text, true, false, true,
                    true, true, true, true, true, false, 2);
        } else {
            fixed = EdgeFixerRules.convergeSaveText(text, false, true, true,
                    true, true, true, true, true, false, 2);
            fixed = closeMdTableRows(fixed);
        }

        if (fixed.equals(text)) {
            // 规则零编辑：文件语法本来就合法（或规则修不动的形态）
            if (contentValid(fixed, isJson)) {
                // ★ 合法也要套格式（用户定调：保存瞬间套一次格式+语法，双 OK 就过）
                String formatted = applyPrettyPrint(fixed, isJson);
                if (!formatted.equals(fixed) && contentValid(formatted, isJson)) {
                    try {
                        Files.write(f.toPath(), formatted.getBytes(StandardCharsets.UTF_8));
                        fingerprints.put(rel, sha256(formatted.getBytes(StandardCharsets.UTF_8)));
                        plugin.getLogger().info("ﾧa[配置格式] " + rel + " 已自动排版（语法合法，格式矫正）");
                    } catch (Exception e) {
                        plugin.getLogger().warning("ﾧa[配置格式] 写回失败 " + rel + ": " + e.getMessage());
                    }
                } else {
                    reportedUnfixable.remove(rel); // 格式已齐或无法美化 → 静默
                }
                return;
            }
            reportUnfixable(rel, fpOf(fixed)); // 如实报：规则修不动（IDE 插件同规则同局限）
            return;
        }

        // 第二步：语法修好了 → 套格式矫正（prettyPrintJson，IDE 插件同款）
        if (contentValid(fixed, isJson)) {
            String formatted = applyPrettyPrint(fixed, isJson);
            if (formatted != null && !formatted.equals(fixed) && contentValid(formatted, isJson)) {
                // 格式矫正产出且仍合法 → 写回
                try {
                    Files.write(f.toPath(), formatted.getBytes(StandardCharsets.UTF_8));
                    fingerprints.put(rel, sha256(formatted.getBytes(StandardCharsets.UTF_8)));
                    reportedUnfixable.remove(rel);
                    plugin.getLogger().info("ﾧa[配置自修复] " + rel + " 已自动修复并写回（语法+格式双校验通过）");
                } catch (Exception e) {
                    plugin.getLogger().warning("ﾧa[配置自修复] 写回失败 " + rel + ": " + e.getMessage());
                }
                return;
            }
            // 格式矫正跳过（原文档格式已齐或无法美化）→ 直接写回语法修复版
            try {
                Files.write(f.toPath(), fixed.getBytes(StandardCharsets.UTF_8));
                fingerprints.put(rel, sha256(fixed.getBytes(StandardCharsets.UTF_8)));
                reportedUnfixable.remove(rel);
                plugin.getLogger().info("ﾧa[配置自修复] " + rel + " 已自动修复并写回（Gson 校验通过）");
            } catch (Exception e) {
                plugin.getLogger().warning("ﾧa[配置自修复] 写回失败 " + rel + ": " + e.getMessage());
            }
            return;
        }

        // 编辑了但仍不合法：部分修复。不写回（保住原文），如实上报一次
        reportUnfixable(rel + "（部分修复仍未通过校验，未写回）", fpOf(fixed));
    }

    /**
     * 格式矫正（IDE 插件 prettyPrintJson 同款）：JSON 整篇美化；
     * MD 只美化内联 JSON 区域，正文排版不动。
     * @return 美化后的文本；无法美化（无注释/垃圾括号/结构歧义整块跳过）返回原文本
     */
    private static String applyPrettyPrint(String text, boolean isJson) {
        try {
            List<EdgeFixerRules.JsonRegion> regions = isJson ? null : EdgeFixerRules.findJsonRegions(text, true);
            List<EdgeFixerRules.TextEdit> edits = EdgeFixerRules.prettyPrintJson(text, regions, 2);
            if (edits.isEmpty()) return text;
            return EdgeFixerRules.applyTextEdits(text, edits);
        } catch (Exception e) {
            return text; // 美化失败不影响已修好的语法版
        }
    }

    /** 无法修复/部分修复上报：按指纹去重，同形态只报一次，形态变化才再报 */
    private void reportUnfixable(String key, String fp) {
        String rel = key.contains("（") ? key.substring(0, key.indexOf('（')) : key;
        String last = reportedUnfixable.get(rel);
        if (fp.equals(last)) return; // 同形态已报过，不刷屏
        reportedUnfixable.put(rel, fp);
        plugin.getLogger().warning("ﾧa[配置自修复] " + key
                + " —— 规则已达上限，IDE 插件同规则同样无法修复此形态，请人工处理");
    }

    private static String fpOf(String s) {
        return sha256(s.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 真校验：JSON 整篇过 Gson；MD 所有内联 JSON 区域过 Gson + 表格行闭合。
     * 不靠「规则没报错」这种自证，必须解析器点头。
     */
    private static boolean contentValid(String text, boolean isJson) {
        if (text == null || text.trim().isEmpty()) return !isJson;
        if (isJson) {
            try {
                JsonParser.parseString(text); // 解析器点头才算合法
                return true;
            } catch (Exception e) {
                return false;
            }
        }
        // MD：内联 JSON 区域全部合法 + 表格行闭合
        try {
            List<EdgeFixerRules.JsonRegion> regions = EdgeFixerRules.findJsonRegions(text, true);
            for (EdgeFixerRules.JsonRegion r : regions) {
                if (r.end > r.start) {
                    JsonParser.parseString(text.substring(r.start, r.end));
                }
            }
        } catch (Exception e) {
            return false;
        }
        String[] lines = text.split("\n", -1);
        for (String line : lines) {
            String t = line.trim();
            if (isUnclosedTableRow(t)) {
                return false; // 表格行未闭合（真表格行：| 开头、| 结尾前无表外内容、上方有分隔行）
            }
        }
        return true;
    }

    /** 表格分隔行：| --- | / | :---: | 等（EdgeFixerRules.MD_SEPARATOR_ROW 同款） */
    private static final java.util.regex.Pattern MD_SEP_ROW =
            java.util.regex.Pattern.compile("^\\|?\\s*:?-{3,}:?\\s*(\\|\\s*:?-{3,}:?\\s*)*\\|?\\s*$");

    /**
     * 「未闭合真表格行」判定（对齐 IDE 插件 markdownTableClose 的保守语义）：
     * ① trim 后以 | 开头、不以 | 结尾；② 只有行首一个 |（有第二个 | 就意味着末 |
     *    是闭合符、其后是表外内容——「| aqua |  1」的 1 → IDE 无动于衷，插件也不动）；
     * ③ 竖线间有实际内容；④ 上方同一连续块内存在分隔行（真表格结构，防误伤普通文本）。
     */
    private static boolean isUnclosedTableRow(String t) {
        if (t.isEmpty() || !t.startsWith("|") || t.endsWith("|")) return false;
        if (t.lastIndexOf('|') > 0) return false; // 第二个 | = 闭合符，其后是表外内容 → 不动
        if (t.replace("|", "").trim().isEmpty()) return false; // 只有竖线
        if (MD_SEP_ROW.matcher(t).matches()) return false; // 分隔行
        return true;
    }

    /**
     * MD 表格行批量补闭合 |（markdownTableClose 的批量版，保守语义）：
     * 只修「未闭合真表格行」——| 开头、| 结尾前无表外内容、上方有分隔行。
     * 表外有内容的行（如「| aqua |  1」）一律不动（对齐 IDE 插件对非表格内容的无动于衷）。
     */
    private static String closeMdTableRows(String text) {
        String[] lines = text.split("\n", -1);
        boolean changed = false;
        // 块追踪：连续非空行算一个块；块内含分隔行 → 块是表格，块内未闭合行才补 |
        boolean inTableBlock = false;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.isEmpty()) {
                inTableBlock = false; // 空行结束块
                continue;
            }
            if (MD_SEP_ROW.matcher(t).matches() && t.contains("-")) {
                inTableBlock = true; // 遇到分隔行 → 当前块是表格
            }
            if (!inTableBlock) continue; // 非表格块 → 无动于衷
            if (!isUnclosedTableRow(t)) continue;
            lines[i] = lines[i].replaceAll("\\s+$", "") + " |";
            changed = true;
        }
        return changed ? String.join("\n", lines) : text;
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(bytes.hashCode());
        }
    }
}

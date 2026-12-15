/*
 * 自动修边 (Edge Fixer) — 纯文本判定规则
 * Copyright (C) 2026 youpaishidifu
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package Sdf1_login;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 与 vscode/src/rules.ts 一一对应的纯规则实现。
 *
 * <p>刻意不依赖任何 IntelliJ Platform API：不解析 JSON、不解析 Markdown AST、
 * 不看 PSI、不做括号配对，只根据「刚插入的字符 + 相邻行的文本」决策。
 * 这个类可以脱离 IDE 单独编译运行（见 src/test/java 下的测试）。
 */
public final class EdgeFixerRules {

    private EdgeFixerRules() {
    }

    /** 一次行内修补：把目标行的 [from, to) 替换为 text。列号是行内字符偏移。 */
    public static final class Fix {
        public final int from;
        public final int to;
        public final String text;

        public Fix(int from, int to, String text) {
            this.from = from;
            this.to = to;
            this.text = text;
        }

        @Override
        public String toString() {
            return "Fix{from=" + from + ", to=" + to + ", text='" + text + "'}";
        }
    }

    private static final Pattern MD_SEPARATOR_ROW =
            Pattern.compile("^\\|?\\s*:?-{3,}:?\\s*(\\|\\s*:?-{3,}:?\\s*)*\\|?\\s*$");

    /** 行尾去掉空白后的长度。 */
    public static int rtrimLength(String s) {
        int i = s.length();
        while (i > 0 && Character.isWhitespace(s.charAt(i - 1))) {
            i--;
        }
        return i;
    }

    /** 判断这次文档变更是不是「按了回车」（换行 + 可选自动缩进），排除粘贴。 */
    public static boolean isEnterInsert(String inserted) {
        if (inserted == null || inserted.isEmpty()) {
            return false;
        }
        int i;
        if (inserted.startsWith("\r\n")) {
            i = 2;
        } else if (inserted.charAt(0) == '\n') {
            i = 1;
        } else {
            return false;
        }
        for (; i < inserted.length(); i++) {
            char c = inserted.charAt(i);
            if (c != ' ' && c != '\t') {
                return false;
            }
        }
        return true;
    }

    /** 判断这次文档变更是不是「敲了一个英文双引号」，兼容自动闭合插入的 ""。 */
    public static boolean isQuoteInsert(String inserted) {
        return "\"".equals(inserted) || "\"\"".equals(inserted);
    }

    /**
     * 规则一：换行后在新行首个非空位置输入英文双引号 → 给上一非空行补逗号。
     *
     * @param curLinePrefix    插入点之前、当前行行首到光标的那段文本（应为空白）
     * @param prevNonEmptyLine 向上找到的最近非空行文本；null 表示没有上一行
     * @param inserted         本次插入的文本（" 或 ""）
     * @return 作用在 prevNonEmptyLine 上的修补；null 表示不需要动
     */
    public static Fix jsonComma(String curLinePrefix, String prevNonEmptyLine, String inserted) {
        if (!isQuoteInsert(inserted)) {
            return null;
        }
        if (curLinePrefix == null || !curLinePrefix.trim().isEmpty()) {
            return null;
        }
        if (prevNonEmptyLine == null) {
            return null;
        }
        String t = prevNonEmptyLine.trim();
        if (t.isEmpty()) {
            return null;
        }
        if (t.startsWith("//") || t.startsWith("/*") || t.startsWith("*") || t.startsWith("#")) {
            return null;
        }
        char last = t.charAt(t.length() - 1);
        // 已有逗号 / 容器起始 / 键值冒号：不需要补
        if (last == ',' || last == '[' || last == '{' || last == ':') {
            return null;
        }
        // 插在 trimEnd 边界上，不改动已有的行尾空白
        int at = rtrimLength(prevNonEmptyLine);
        return new Fix(at, at, ",");
    }

    /**
     * 规则二：Markdown 表格行按回车换行时，末尾没闭合 → 补一个闭合符。
     *
     * <p>行尾空白会被规范化掉，然后追加 padding 个空格 + '|'，
     * 保证「内容」与闭合符之间恰好 padding 格（默认 2）。
     *
     * @param line               换行前那一行的文本（不含换行符）
     * @param padding            闭合符前的空格数，夹到 [0, 8]
     * @param requireLeadingPipe 是否要求该行以 | 开头（防止误伤普通文本）
     * @return 作用在该行上的修补；null 表示不需要动
     */
    public static Fix markdownTableClose(String line, int padding, boolean requireLeadingPipe) {
        if (line == null) {
            return null;
        }
        String t = line.trim();
        if (t.isEmpty() || t.endsWith("|")) {
            return null; // 已闭合，幂等
        }
        if (requireLeadingPipe) {
            if (!t.startsWith("|")) {
                return null;
            }
        } else if (t.indexOf('|') < 0) {
            return null;
        }
        if (MD_SEPARATOR_ROW.matcher(t).matches()) {
            return null; // | --- | --- 对齐行
        }
        if (t.replace("|", "").trim().isEmpty()) {
            return null; // 只有竖线的空行
        }
        int pad = Math.max(0, Math.min(8, padding));
        int at = rtrimLength(line);
        return new Fix(at, line.length(), " ".repeat(pad) + "|");
    }

    /** 把 Fix 应用到一行文本上（测试与调试用）。 */
    public static String applyFixToLine(String line, Fix fix) {
        return line.substring(0, fix.from) + fix.text + line.substring(fix.to);
    }

    /** 扩展名列表解析：逗号/分号/空白分隔，忽略前导点，统一小写。纯文本工具。 */
    public static Set<String> parseExtensions(String raw) {
        Set<String> out = new LinkedHashSet<>();
        if (raw == null) {
            return out;
        }
        for (String part : raw.split("[,;\\s]+")) {
            String ext = part.trim().toLowerCase(Locale.ROOT);
            if (ext.startsWith(".")) {
                ext = ext.substring(1);
            }
            if (!ext.isEmpty()) {
                out.add(ext);
            }
        }
        return out;
    }

    /** 要删除的文档区间 [start, end)，offset 为全文字符偏移。 */
    public static final class DeleteRange {
        public final int start;
        public final int end;

        public DeleteRange(int start, int end) {
            this.start = start;
            this.end = end;
        }

        @Override
        public String toString() {
            return "DeleteRange{" + start + ".." + end + "}";
        }
    }

    private static final class ScannedLine {
        final int start;
        final int contentEnd;
        final int end;
        final boolean hasNewline;

        ScannedLine(int start, int contentEnd, int end, boolean hasNewline) {
            this.start = start;
            this.contentEnd = contentEnd;
            this.end = end;
            this.hasNewline = hasNewline;
        }
    }

    /** 按行扫描全文并记录精确 offset；不会产生 split 带来的「幽灵末尾行」。 */
    private static List<ScannedLine> scanLines(String text) {
        List<ScannedLine> out = new ArrayList<>();
        int pos = 0;
        while (pos < text.length()) {
            int start = pos;
            int contentEnd = pos;
            while (contentEnd < text.length()
                    && text.charAt(contentEnd) != '\n'
                    && text.charAt(contentEnd) != '\r') {
                contentEnd++;
            }
            int end = contentEnd;
            boolean hasNewline = false;
            if (contentEnd < text.length()) {
                hasNewline = true;
                end = (text.charAt(contentEnd) == '\r'
                        && contentEnd + 1 < text.length()
                        && text.charAt(contentEnd + 1) == '\n')
                        ? contentEnd + 2 : contentEnd + 1;
            }
            out.add(new ScannedLine(start, contentEnd, end, hasNewline));
            pos = end;
            if (!hasNewline) {
                break;
            }
        }
        return out;
    }

    /** 文档里一段「内联 JSON」的字符区间。 */
    public static final class JsonRegion {
        public final int start;
        public final int end;
        public final String kind; // "fence" / "bare"

        public JsonRegion(int start, int end, String kind) {
            this.start = start;
            this.end = end;
            this.kind = kind;
        }

        @Override
        public String toString() {
            return "JsonRegion{" + kind + ", " + start + ".." + end + "}";
        }
    }

    private static final Pattern FENCE_OPEN = Pattern.compile("^\\s*(`{3,}|~{3,})\\s*(\\S*)\\s*$");
    private static final Pattern FENCE_ONLY = Pattern.compile("^[`~]+$");
    private static final Pattern JSON_KEY = Pattern.compile("\"[^\"\\r\\n]*\"\\s*:");
    private static final Pattern QUOTED_LINE = Pattern.compile("^\\s*\"");
    private static final Set<String> JSON_FENCE_LANGS = Set.of("json", "jsonc", "json5");

    /** 从 { 或 [ 起，跳过字符串做括号配对，返回闭合符之后的位置；配不上返回 -1。 */
    private static int scanBalanced(String text, int start) {
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        boolean started = false;
        for (int i = start; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (inString) {
                if (escaped) escaped = false;
                else if (ch == '\\') escaped = true;
                else if (ch == '"') inString = false;
                continue;
            }
            if (ch == '"') {
                inString = true;
            } else if (ch == '{' || ch == '[') {
                depth++;
                started = true;
            } else if (ch == '}' || ch == ']') {
                depth--;
                if (depth < 0) return -1;
                if (started && depth == 0) return i + 1;
            }
        }
        return -1;
    }

    /**
     * 从 { 或 [ 起，跳过字符串做括号配对，返回闭合符之后的位置；配不上返回 -1。
     * 若根容器闭合后紧跟的仍是 JSON 内容（多余闭合符 / 顶层逗号 / "键": 形式），
     * 继续贪婪延伸，把「根提前闭合后的损坏尾巴」也纳入区域。
     */
    private static int scanBareRegion(String text, int start) {
        int end = scanBalanced(text, start);
        if (end < 0) return -1;
        int pos = end;
        for (int guard = 0; guard < 10000 && pos < text.length(); guard++) {
            while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) pos++;
            if (pos >= text.length()) break;
            char ch = text.charAt(pos);
            if (ch == '}' || ch == ']' || ch == ',') {
                pos++;
                end = Math.max(end, pos);
                continue;
            }
            if (ch == '"') {
                String probe = text.substring(pos, Math.min(pos + 500, text.length()));
                if (JSON_KEY.matcher(probe).find()) end = text.length();
                break;
            }
            break;
        }
        return end;
    }

    /** 降低裸块误判：必须含 "key": 形式，或至少两行以引号开头（多行字符串数组）。 */
    private static boolean looksLikeJsonBody(String fragment) {
        if (!fragment.contains("\"")) return false;
        if (JSON_KEY.matcher(fragment).find()) return true;
        int quotedLines = 0;
        for (String line : fragment.split("\\r?\\n", -1)) {
            if (QUOTED_LINE.matcher(line).find()) quotedLines++;
        }
        return quotedLines >= 2;
    }

    /**
     * 找出文档里所有「内联 JSON 区域」。只做区域级识别，不解析 JSON 语法树：
     *  1. fenced code block —— ```json / ```jsonc / ~~~json 等；无语言标注时要求块内首个非空行以 { 或 [ 开头；
     *  2. 裸 JSON 块 —— 以 { 或 [ 起、括号能配对，且内容看起来是 JSON。
     */
    public static List<JsonRegion> findJsonRegions(String text, boolean allowBare) {
        List<JsonRegion> regions = new ArrayList<>();
        if (text == null || text.isEmpty()) return regions;
        List<ScannedLine> lines = scanLines(text);
        List<int[]> fenced = new ArrayList<>();

        int i = 0;
        while (i < lines.size()) {
            ScannedLine openLine = lines.get(i);
            Matcher m = FENCE_OPEN.matcher(text.substring(openLine.start, openLine.contentEnd));
            if (!m.matches()) {
                i++;
                continue;
            }
            char marker = m.group(1).charAt(0);
            String info = m.group(2).toLowerCase(Locale.ROOT);
            int close = -1;
            for (int j = i + 1; j < lines.size(); j++) {
                ScannedLine l = lines.get(j);
                String body = text.substring(l.start, l.contentEnd).trim();
                if (body.length() >= 3 && body.charAt(0) == marker
                        && FENCE_ONLY.matcher(body).matches()) {
                    close = j;
                    break;
                }
            }
            if (close < 0) {
                i++;
                continue;
            }
            int contentStart = openLine.end;
            int contentEnd = lines.get(close).start;
            boolean accept = JSON_FENCE_LANGS.contains(info);
            if (!accept && info.isEmpty()) {
                for (int k = i + 1; k < close; k++) {
                    String first = text.substring(lines.get(k).start, lines.get(k).contentEnd).trim();
                    if (first.isEmpty()) continue;
                    accept = first.startsWith("{") || first.startsWith("[");
                    break;
                }
            }
            fenced.add(new int[]{openLine.start, lines.get(close).end});
            if (accept && contentEnd > contentStart) {
                regions.add(new JsonRegion(contentStart, contentEnd, "fence"));
            }
            i = close + 1;
        }

        if (allowBare) {
            for (ScannedLine line : lines) {
                String body = text.substring(line.start, line.contentEnd).trim();
                if (!(body.startsWith("{") || body.startsWith("["))) continue;
                boolean covered = false;
                for (int[] f : fenced) {
                    if (line.start >= f[0] && line.start < f[1]) {
                        covered = true;
                        break;
                    }
                }
                if (covered) continue;
                int end = scanBareRegion(text, line.start);
                if (end < 0 || !looksLikeJsonBody(text.substring(line.start, Math.min(end, line.start + 4000)))) continue;
                boolean overlap = false;
                for (JsonRegion r : regions) {
                    if (line.start < r.end && end > r.start) {
                        overlap = true;
                        break;
                    }
                }
                if (!overlap) regions.add(new JsonRegion(line.start, end, "bare"));
            }
        }
        regions.sort(Comparator.comparingInt((JsonRegion r) -> r.start).thenComparingInt(r -> r.end));
        return regions;
    }

    /** 两个 offset 是否落在同一个 JSON 区域内（防止跨区域补逗号）。 */
    public static boolean sameJsonRegion(List<JsonRegion> regions, int a, int b) {
        JsonRegion ra = regionAt(regions, a);
        JsonRegion rb = regionAt(regions, b);
        return ra != null && ra == rb;
    }

    public static JsonRegion regionAt(List<JsonRegion> regions, int offset) {
        if (regions == null) return null;
        for (JsonRegion r : regions) {
            if (offset >= r.start && offset <= r.end) return r;
        }
        return null;
    }

    private static boolean insideOne(List<JsonRegion> restrictTo, int start, int end) {
        if (restrictTo == null) return true;
        for (JsonRegion r : restrictTo) {
            if (start >= r.start && end <= r.end) return true;
        }
        return false;
    }

    /**
     * 规则三：JSON 文件保存时剔除多余空行。
     *
     * <p>删除所有「空白行」（trim 后为空，含纯空格/制表符行），包括内容行之间的空行、
     * 开头的空行、闭合 } 之后的空行。每个区间连同该行的换行符一起删除，
     * 因此末尾自然只保留最后一个内容行的那一个换行符。
     *
     * <p>不解析 JSON：JSON 字符串里不允许出现字面换行（只能是转义形式），
     * 所以按行删空行不会破坏结构；代价是 jsonc 的多行块注释内部的空行也会被删。
     *
     * @return 按 start 升序、互不重叠的删除区间；没有空行时返回空列表
     */
    public static List<DeleteRange> jsonBlankLineEdits(String text) {
        return jsonBlankLineEdits(text, null);
    }

    /**
     * 判断 [start, end) 内的非空白字符是否都会被 extraDeletes 删掉。
     *
     * <p>解决「格式修复删掉独占一行的 } / ] / , / ， 之后留下空行」的问题：
     * 这些行在原文里不算空白行，但格式修复落地后就会变成空白行，
     * 若不预先纳入删除区间，用户就得再按一次 Ctrl+S 才能清干净。
     */
    private static boolean lineBecomesEmpty(String text, int start, int end,
                                            List<TextEdit> extraDeletes) {
        for (int i = start; i < end; i++) {
            if (Character.isWhitespace(text.charAt(i))) continue;
            boolean covered = false;
            for (TextEdit e : extraDeletes) {
                if (i >= e.start && i < e.end) {
                    covered = true;
                    break;
                }
            }
            if (!covered) return false;
        }
        return true;
    }

    public static List<DeleteRange> jsonBlankLineEdits(String text, List<JsonRegion> restrictTo) {
        return jsonBlankLineEdits(text, restrictTo, null);
    }

    /**
     * 带范围限制的版本：传入内联区域列表时只删除区域内的空白行，
     * md 正文 / 代码文件其它部分的空行一律保留；传 null 则全文处理。
     *
     * @param extraDeletes 同一批保存里「格式修复」产生的纯删除编辑；传入后，
     *                     凡是这些编辑落地后就会变空的行也一并删除（一次保存收敛）
     */
    public static List<DeleteRange> jsonBlankLineEdits(String text, List<JsonRegion> restrictTo,
                                                       List<TextEdit> extraDeletes) {
        List<DeleteRange> ranges = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return ranges;
        }
        if (restrictTo != null && restrictTo.isEmpty()) {
            return ranges;
        }
        List<TextEdit> extra = new ArrayList<>();
        if (extraDeletes != null) {
            for (TextEdit e : extraDeletes) {
                if (e != null && e.text.isEmpty() && e.end > e.start) extra.add(e);
            }
        }
        List<ScannedLine> lines = scanLines(text);
        for (ScannedLine line : lines) {
            boolean originallyBlank = text.substring(line.start, line.contentEnd).trim().isEmpty();
            if (!originallyBlank && (extra.isEmpty()
                    || !lineBecomesEmpty(text, line.start, line.contentEnd, extra))) {
                continue;
            }
            if (!insideOne(restrictTo, line.start, line.end)) {
                continue;
            }
            DeleteRange last = ranges.isEmpty() ? null : ranges.get(ranges.size() - 1);
            if (last != null && last.end == line.start
                    && insideOne(restrictTo, last.start, line.end)) {
                ranges.set(ranges.size() - 1, new DeleteRange(last.start, line.end));
            } else {
                ranges.add(new DeleteRange(line.start, line.end));
            }
        }
        if (ranges.isEmpty()) {
            return ranges;
        }

        // 全文模式：全篇只有空行时至少保留一个行终止符，避免保存后变成 0 字节文件
        if (restrictTo == null) {
            DeleteRange first = ranges.get(0);
            DeleteRange last = ranges.get(ranges.size() - 1);
            if (first.start == 0 && last.end == text.length()) {
                ScannedLine tail = lines.get(lines.size() - 1);
                int newlineLen = tail.hasNewline ? tail.end - tail.contentEnd : 0;
                if (newlineLen > 0) {
                    if (last.end - newlineLen > last.start) {
                        ranges.set(ranges.size() - 1,
                                new DeleteRange(last.start, last.end - newlineLen));
                    } else {
                        ranges.remove(ranges.size() - 1);
                    }
                }
            }
        }
        ranges.removeIf(r -> r.end <= r.start);
        return ranges;
    }

    /** 从后往前应用删除区间，得到结果文本（测试与调试用；接入层用区间生成精确编辑）。 */
    public static String applyDeletes(String text, List<DeleteRange> ranges) {
        String out = text;
        for (int i = ranges.size() - 1; i >= 0; i--) {
            DeleteRange r = ranges.get(i);
            if (r.start >= 0 && r.end <= out.length() && r.start < r.end) {
                out = out.substring(0, r.start) + out.substring(r.end);
            }
        }
        return out;
    }

    /* ============================================================
     * 规则四：保存时 JSON 格式自动修复（补逗号 / 补括号）
     * ============================================================ */

    /** 文档级文本编辑：start==end 为插入，text 为空为删除。 */
    public static final class TextEdit {
        public final int start;
        public final int end;
        public final String text;

        public TextEdit(int start, int end, String text) {
            this.start = start;
            this.end = end;
            this.text = text;
        }

        @Override
        public String toString() {
            return "TextEdit{" + start + ".." + end + " '" + text + "'}";
        }
    }

    private static final class Tok {
        final char kind; // { } [ ] : , 或 'v'（值）/ 'j'（垃圾括号）
        final int start;
        final int end;

        Tok(char kind, int start, int end) {
            this.kind = kind;
            this.start = start;
            this.end = end;
        }
    }

    private static boolean isTokenBreak(char c) {
        return Character.isWhitespace(c) || c == '{' || c == '}' || c == '[' || c == ']'
                || c == ':' || c == ',' || c == '"' || c == '，' || c == '。'
                || c == '：' || c == '“' || c == '”' || c == '【' || c == '】';
    }

    /** 不属于 Unicode Ps/Pe 类别、但视觉上同样是括号的字符。 */
    private static final String EXTRA_BRACKETS = "<>＜＞«»‹›";

    /**
     * 「垃圾括号」：不是 JSON 语法字符，出现在结构位置只会破坏解析。
     * 常见来源是中文输入法误打、或从别处粘贴时带进来的全角/半角括号。
     *
     * 判定用 Unicode 开/闭标点类别 Ps / Pe（覆盖各语言圆括号、全角括号、
     * 中文括号、数学括号等），排除 JSON 自身语法的 { } [ ]；
     * 再补上不属于 Ps/Pe 的尖括号与书名号类。
     * 字符串内的同名字符由 tokenizeJson 的字符串分支整体吞掉，不受影响。
     *
     * @return text[i] 处垃圾括号占的 UTF-16 码元数；0 表示不是
     */
    private static int junkBracketLen(String text, int i) {
        int cp = text.codePointAt(i);
        if (cp == '{' || cp == '}' || cp == '[' || cp == ']') return 0;
        int type = Character.getType(cp);
        boolean unicodeBracket = type == Character.START_PUNCTUATION
                || type == Character.END_PUNCTUATION;
        boolean extraBracket = EXTRA_BRACKETS.indexOf(cp) >= 0;
        return (unicodeBracket || extraBracket) ? Character.charCount(cp) : 0;
    }

    /**
     * 判断 text[i] 处的垃圾括号是「开类」还是「闭类」。
     * 开类（Unicode Ps：各类左括号、尖括号左、书名号左）→ 替换为 [；
     * 闭类（Pe）→ 替换为 ]。EXTRA_BRACKETS 里 &lt; 是开、&gt; 是闭，«‹ 开、»› 闭。
     */
    private static boolean isJunkOpen(String text, int i) {
        int cp = text.codePointAt(i);
        if (cp == Character.MIN_VALUE) return true;
        String ch = new String(Character.toChars(cp));
        int idx = EXTRA_BRACKETS.indexOf(cp);
        if (idx >= 0) {
            return ch.equals("<") || ch.equals("＜") || ch.equals("«") || ch.equals("‹");
        }
        // 其余按 Unicode 括号类别判定：START_PUNCTUATION = 开，END_PUNCTUATION = 闭；
        // 拿不到类别时保守当开类
        int type = Character.getType(cp);
        if (type == Character.START_PUNCTUATION) return true;
        if (type == Character.END_PUNCTUATION) return false;
        return true;
    }

    /** 轻量词法扫描：标点、字符串（含转义）、字面量、jsonc 注释；不做语法树。 */
    private static List<Tok> tokenizeJson(String text, int from, int to) {
        List<Tok> out = new ArrayList<>();
        int i = from;
        while (i < to) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (c == '/' && i + 1 < to && text.charAt(i + 1) == '/') {
                i += 2;
                while (i < to && text.charAt(i) != '\n' && text.charAt(i) != '\r') i++;
                continue;
            }
            if (c == '/' && i + 1 < to && text.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < to && !(text.charAt(i) == '*' && text.charAt(i + 1) == '/')) i++;
                i = Math.min(to, i + 2);
                continue;
            }
            if (c == '，' || c == '。') {
                // 中文逗号 U+FF0C / 中文句号 U+3002：结构位置一律当分隔符，
                // tokenize 为 ',' 但保留原始位置，由 repairRegion 删除或规范化成英文逗号
                out.add(new Tok(',', i, i + 1));
                i++;
                continue;
            }
            if (c == '：') {
                // v1.7.9：全角冒号 U+FF1A 是结构位置的冒号误写，
                // tokenize 为 ':' 但保留原始位置，由 repairRegion 替换成英文 ':'
                out.add(new Tok(':', i, i + 1));
                i++;
                continue;
            }
            if (c == '{' || c == '}' || c == '[' || c == ']' || c == ':' || c == ','
                    || isChineseBracket(c)) {
                // v1.8.0：中文方括号 【】 是 [] 的别名，tokenize 成 '[' / ']'，
                // 由 repairRegion 把原文符号替换成英文方括号；字符串内的由字符串分支吞掉
                out.add(new Tok(c == '【' ? '[' : c == '】' ? ']' : c, i, i + 1));
                i++;
                continue;
            }
            if (c == '"' || c == '“') {
                // v1.7.9：中文弯引号 “...” 与英文引号一样整体成 value token，
                // 由 repairRegion 把首尾替换成英文双引号；中文引号不跨行
                boolean isCN = c == '“';
                char closeCh = isCN ? '”' : '"';
                int j = i + 1;
                boolean escaped = false;
                while (j < to) {
                    char d = text.charAt(j);
                    if (isCN && (d == '\n' || d == '\r')) break;
                    if (escaped) escaped = false;
                    else if (d == '\\') escaped = true;
                    else if (d == closeCh) {
                        j++;
                        break;
                    } else if (!isCN && (d == '“' || d == '”')
                            && isChineseQuoteClosing(text, j + 1, to)) {
                        // v1.8.2：英文开引号 + 中文闭引号的混写，中文引号当闭引号收尾
                        j++;
                        break;
                    }
                    j++;
                }
                out.add(new Tok('v', i, Math.min(j, to)));
                i = Math.min(j, to);
                continue;
            }
            int junkLen = junkBracketLen(text, i);
            if (junkLen > 0) {
                // 结构位置的非法括号：单独成 token，由 repairRegion 删除
                out.add(new Tok('j', i, i + junkLen));
                i += junkLen;
                continue;
            }
            int j = i;
            // 任何垃圾括号都要断开字面量，否则「（1）」会把 '）' 卷进 value token
            while (j < to && !isTokenBreak(text.charAt(j)) && junkBracketLen(text, j) == 0) j++;
            if (j > i) {
                out.add(new Tok('v', i, j));
                i = j;
            } else {
                i++;
            }
        }
        return out;
    }

    private static final class Frame {
        final char type; // '{' 或 '['
        String state;    // keyOrEnd / colon / value / commaOrEnd / valueOrEnd
        int lastValueEnd;
        int keyStart;      // 当前键的起始位置（-1 表示无）
        boolean hadRealValue; // 是否已添加过至少一个非空白值
        int keyIndent;     // 对象帧内第一个键的行首缩进（-1 表示未知）

        Frame(char type) {
            this.type = type;
            this.keyIndent = -1;
        }
    }

    private static void insertEdit(List<TextEdit> edits, int at, String s, int from, int to) {
        if (s != null && !s.isEmpty() && at >= from && at <= to) {
            edits.add(new TextEdit(at, at, s));
        }
    }

    /** 计算 pos 紧邻左侧的空白宽度（同一行内，遇非空白或换行即停）。 */
    private static int indentOf(String text, int pos) {
        int n = 0;
        int i = pos;
        while (i > 0 && text.charAt(i - 1) != '\n' && Character.isWhitespace(text.charAt(i - 1))) {
            n++;
            i--;
        }
        return n;
    }

    private static void closeTop(List<Frame> stack, char close, int insertAt, int valueEnd,
                                 boolean brackets, boolean removeExtra,
                                 List<TextEdit> edits, int from, int to) {
        char want = close == '}' ? '{' : '[';
        // 类型不匹配：要么中间少了一个闭合符，要么当前闭合符本身多余
        if (!stack.isEmpty() && stack.get(stack.size() - 1).type != want) {
            boolean hasMatch = false;
            for (Frame f : stack) {
                if (f.type == want) {
                    hasMatch = true;
                    break;
                }
            }
            if (!hasMatch && removeExtra) {
                // 整个栈里都没有对应容器（如 [1, 2}）→ 当前闭合符多余，删掉且保持栈不变
                edits.add(new TextEdit(insertAt, valueEnd, ""));
                return;
            }
            Frame top = stack.get(stack.size() - 1);
            if (brackets) insertEdit(edits, insertAt, top.type == '{' ? "}" : "]", from, to);
            stack.remove(stack.size() - 1);
        }
        if (!stack.isEmpty() && stack.get(stack.size() - 1).type == want) {
            stack.remove(stack.size() - 1);
            if (!stack.isEmpty()) {
                Frame parent = stack.get(stack.size() - 1);
                parent.lastValueEnd = valueEnd; // 子容器整体是父容器一个「值」
                parent.state = "commaOrEnd";
                parent.hadRealValue = true;
            }
        }
    }

    /**
     * 根容器已闭合后又出现成员（"键": 形式）：说明前面的闭合符写早了。
     * 往前找连续的 } 链（跳过空白、逗号、和已被多余删除的 }），保留链中第一个
     * （它前面是 ] / " 等，是合法的对象闭合），删除链中其余的 }，并逐个回滚 frame。
     *
     * 回滚扫描还要跳过「顶层游离的 []」：根提前闭合后、下一个键之前可能多打了一行
     * []（供应商.json 现场就是这么坏的），它既不是 } 链的一员，也不该挡住
     * 往后找 } 链；整对跳过即可，[] 本身留给下一轮按「无键裸容器」规则删。
     * @return 是否成功回滚
     */
    private static boolean rollbackRootClose(String text, int from, int to, Tok keyTok,
                                              List<Frame> stack, List<TextEdit> edits,
                                              Set<Integer> extraDeleted) {
        if (!stack.isEmpty()) return false;
        List<Integer> chain = new ArrayList<>();
        for (int i = keyTok.start - 1; i >= from; i--) {
            char ch = text.charAt(i);
            if (Character.isWhitespace(ch) || ch == ',') continue;
            if (ch == '}') {
                if (extraDeleted.contains(i)) continue;
                chain.add(i);
                continue;
            }
            if (ch == ']') {
                // 跳过整对 []（含嵌套），不让它中断回滚扫描；找不到配对的 [ 就停止
                int depth = 0;
                int j = i;
                for (; j >= from; j--) {
                    char c = text.charAt(j);
                    if (c == ']') depth++;
                    else if (c == '[') {
                        depth--;
                        if (depth == 0) break;
                    }
                }
                if (j >= from) {
                    i = j;
                    continue;
                }
            }
            break;
        }
        if (chain.isEmpty()) return false;
        // 保留链中第一个（最前面的 = chain 末尾），删除其余；只有 1 个时也删
        List<Integer> toDelete = chain.size() >= 2
                ? chain.subList(0, chain.size() - 1) : chain;
        for (int pos : toDelete) {
            int end = (pos + 1 < text.length() && text.charAt(pos + 1) == ',') ? pos + 2 : pos + 1;
            int lineStart = pos;
            while (lineStart > from && text.charAt(lineStart - 1) != '\n') lineStart--;
            String before = text.substring(lineStart, pos).trim();
            if (before.isEmpty()) {
                int nextLine = end;
                while (nextLine < to && text.charAt(nextLine) != '\n') nextLine++;
                if (nextLine < to) nextLine++;
                edits.add(new TextEdit(lineStart, nextLine, ""));
            } else {
                edits.add(new TextEdit(pos, end, ""));
            }
        }
        for (int pos : toDelete) {
            int lvEnd = pos;
            for (int j = pos - 1; j >= from; j--) {
                char ch = text.charAt(j);
                if (!Character.isWhitespace(ch) && ch != ',') { lvEnd = j + 1; break; }
            }
            Frame f = new Frame('{');
            f.state = "commaOrEnd";
            f.lastValueEnd = lvEnd;
            f.keyStart = -1;
            f.hadRealValue = true;
            stack.add(f);
        }
        return true;
    }

    /** 检查某位置是否落在某个已收集的删除区间内 */
    private static boolean isDeleted(List<TextEdit> edits, int pos) {
        for (TextEdit e : edits) {
            if (e.text.isEmpty() && pos >= e.start && pos < e.end) return true;
        }
        return false;
    }

    /** 补逗号：检查目标位置是否已是逗号（含中文逗号）或已被删除，避免重复插入 */
    private static void insertComma(List<TextEdit> edits, int at, boolean commas,
                                     int from, int to, String text) {
        if (commas && at >= from && at <= to && at < text.length()
                && (isDeleted(edits, at) || (text.charAt(at) != ',' && text.charAt(at) != '，'))) {
            edits.add(new TextEdit(at, at, ","));
        }
    }

    /** 判断 token 是否为空字符串 ""（恰好两个引号字符） */
    private static boolean isEmptyStr(String text, Tok tok) {
        return tok.kind == 'v' && tok.end - tok.start == 2
                && text.charAt(tok.start) == '"' && text.charAt(tok.start + 1) == '"';
    }

    /**
     * 空引号出现在「键位置」时是否合法：后面确实跟着冒号才是合法的空键 {"": 1}。
     * 用户 2026-11-09 明令：合法的空字符串值/空键一律保留，只有非法的裸空引号才删。
     */
    private static boolean isLegalEmptyKey(List<Tok> tokens, int idx) {
        return idx + 1 < tokens.size() && tokens.get(idx + 1).kind == ':';
    }

    /**
     * 删除**结构位置非法**的裸空引号（没有键、没有冒号、缺冒号等）。
     * 合法的 "key": ""、数组里的 "" 元素由状态机正常保留，不会走到这里。
     * 优先整行删除，否则内联删除 + 前后逗号处理。
     */
    private static void deleteEmptyValue(String text, int from, int to,
                                          Frame frame, Tok valTok, List<TextEdit> edits) {
        // 只有 state==='value' 时才是真正的 "key": "" 键值对，用 keyStart 删整对；
        // 其它状态（keyOrEnd / commaOrEnd）下的裸 "" 没有关联键，只删 "" 自身。
        int keyStart = (frame.type == '{' && "value".equals(frame.state) && frame.keyStart >= 0)
                ? frame.keyStart : valTok.start;
        int delStart = keyStart;
        int delEnd = valTok.end;

        // 尝试整行删除
        int lineStart = delStart;
        while (lineStart > from && text.charAt(lineStart - 1) != '\n') lineStart--;
        int lineEnd = delEnd;
        while (lineEnd < to && text.charAt(lineEnd) != '\n') lineEnd++;
        String beforeOnLine = text.substring(lineStart, delStart).trim();
        String afterOnLine = text.substring(delEnd, lineEnd).trim();
        if (beforeOnLine.isEmpty() && (afterOnLine.isEmpty() || afterOnLine.equals(","))) {
            int end = lineEnd;
            if (end < to && text.charAt(end) == '\n') end++;
            edits.add(new TextEdit(lineStart, end, ""));
            return;
        }

        // 内联删除：先找后逗号，找不到再找前逗号
        int start = delStart;
        int end = delEnd;
        int p = delEnd;
        while (p < to && Character.isWhitespace(text.charAt(p))) p++;
        if (p < to && text.charAt(p) == ',') {
            end = p + 1;
        } else {
            p = delStart - 1;
            while (p >= from && Character.isWhitespace(text.charAt(p))) p--;
            if (p >= from && text.charAt(p) == ',') start = p;
        }
        edits.add(new TextEdit(start, end, ""));
    }

    /** 删除一个结构符号；若独占一行则连整行（含换行）一起删，避免留下空行。 */
    private static void deleteStructuralToken(String text, int from, int to,
                                              Tok tok, List<TextEdit> edits) {
        int lineStart = tok.start;
        while (lineStart > from && text.charAt(lineStart - 1) != '\n') lineStart--;
        int lineEnd = tok.end;
        while (lineEnd < to && text.charAt(lineEnd) != '\n') lineEnd++;
        boolean before = text.substring(lineStart, tok.start).trim().isEmpty();
        boolean after = text.substring(tok.end, lineEnd).trim().isEmpty();
        if (before && after) {
            edits.add(new TextEdit(lineStart, lineEnd < to ? lineEnd + 1 : lineEnd, ""));
        } else {
            edits.add(new TextEdit(tok.start, tok.end, ""));
        }
    }

    /** 对象里 { / [ 只能作为「冒号之后的值」；其它状态出现即「没有键的裸容器符号」。 */
    private static boolean isBareContainerOpen(Frame parent) {
        return parent != null && parent.type == '{' && !"value".equals(parent.state);
    }

    /** 从 idx+1 起找紧跟的同类型重开符号，中间只允许 junk 括号；找不到返回 -1。 */
    private static int findImmediateReopen(List<Tok> tokens, int idx, char openKind) {
        for (int k = idx + 1; k < tokens.size(); k++) {
            Tok t = tokens.get(k);
            if (t.kind == 'j') continue;
            return t.kind == openKind ? k : -1;
        }
        return -1;
    }

    /**
     * 判断 idx 处的 junk 开括号是否是一个「被误换成其它括号的数组开括号」：
     * 往后找配对的 junk 闭括号（含嵌套），且包裹内至少有一个逗号（= 多元素数组）。
     * 遇到真冒号（说明包裹的是键值对，不是数组）、或被真闭合符截断 → 不算。
     * @return 配对闭括号的下标；不是数组括号时返回 -1
     */
    private static int findJunkArrayPair(String text, List<Tok> tokens, int idx) {
        int depth = 1;   // 已进入 idx 处的 junk 开括号
        int realDepth = 0;
        boolean sawComma = false;
        for (int k = idx + 1; k < tokens.size(); k++) {
            Tok t = tokens.get(k);
            if (t.kind == 'j') {
                if (isJunkOpen(text, t.start)) depth++;
                else {
                    depth--;
                    if (depth == 0) return sawComma ? k : -1;
                }
                continue;
            }
            if (t.kind == ',') { sawComma = true; continue; }
            if (t.kind == '{' || t.kind == '[') { realDepth++; continue; }
            if (t.kind == '}' || t.kind == ']') {
                if (realDepth > 0) { realDepth--; continue; }
                return -1; // 被真闭合符截断
            }
            if (t.kind == ':') {
                if (realDepth == 0) return -1; // 包裹里直接是键值对 → 不是数组
                continue;
            }
            // value / 其它：继续
        }
        return -1;
    }

    /**
     * v1.7.4：判断 idx 处的闭合符是不是「写错类型」的闭合符。
     * 紧跟其后（跳过 junk 与逗号）还有同类闭合符，说明当前这个符号是多余的
     * ——例如把数组 ] 误换成 } 后，后面仍有一整串 } 等着关父对象。
     */
    private static boolean hasSpareClose(List<Tok> tokens, int idx, char kind) {
        for (int k = idx + 1; k < tokens.size(); k++) {
            char kk = tokens.get(k).kind;
            if (kk == 'j' || kk == ',') continue;
            return kk == kind;
        }
        return false;
    }

    /**
     * v1.7.6：判断 idx 处的 junk 开括号是不是「被换成其它括号的对象开括号」。
     * 用户只换了 { 一个符号、闭括号仍是真 } 时，findJunkArrayPair 找不到配对的
     * junk 闭括号；此时往后看第一个非 junk / 非逗号 token，若它是 value 且紧跟
     * 冒号（= 键值对成员），说明里面是对象内容 → 应还原成 { 而不是删掉。
     */
    private static boolean isJunkObjectOpen(List<Tok> tokens, int idx) {
        for (int k = idx + 1; k < tokens.size(); k++) {
            Tok t = tokens.get(k);
            if (t.kind == 'j' || t.kind == ',') continue;
            return t.kind == 'v' && k + 1 < tokens.size()
                    && tokens.get(k + 1).kind == ':';
        }
        return false;
    }

    /** 栈里是否存在指定类型的容器。 */
    private static boolean hasFrameOfType(List<Frame> stack, char want) {
        for (Frame f : stack) {
            if (f.type == want) return true;
        }
        return false;
    }

    /**
     * v1.7.5：全局 } 是否比 { 多。按 token 计数（字符串里的括号已被 tokenizer 吞掉）。
     * 只有为真时才启用「用户多补了一个 }」的删除判定，合法文件一律不进这个分支。
     */
    /**
     * v1.8.4：全局是否存在缺失的 '}'。合法 JSON 里缩进浅只是排版不齐，
     * v1.7.3 的「缩进判定补闭合」只应在确实缺闭合时启用，否则会把
     * 缩进不齐的子键错误顶出父对象（img.json 现场）。
     */
    private static boolean hasMissingClose(List<Tok> tokens) {
        int open = 0, close = 0;
        for (Tok t : tokens) {
            if (t.kind == '{') open++;
            else if (t.kind == '}') close++;
        }
        return open > close;
    }

    private static boolean hasExtraCloseBrace(List<Tok> tokens) {
        int open = 0;
        int close = 0;
        for (Tok t : tokens) {
            if (t.kind == '{') open++;
            else if (t.kind == '}') close++;
        }
        return close > open;
    }

    /**
     * v1.7.7：把裸文本包装成 JSON 字符串（补一对双引号）。
     * 已经是带引号的字符串、数字、true/false/null 等合法 JSON 字面量则原样返回。
     */
    /**
     * v1.7.9：结构位置的中文标点规范化。tokenizer 已把全角冒号切成 ':'
     * token、把 “...” 整体切成 value，这里只做文本替换，状态机仍按合法符号处理。
     * 英文引号字符串内部的同名字符由 tokenizer 的字符串分支吞掉，不受影响。
     * 仅在 removeExtra 开启时由 repairRegion 调用。
     */
    private static void normalizeChinesePunctuation(String text, Tok tok,
                                                    List<TextEdit> edits,
                                                    List<Tok> tokens, int idx) {
        // v1.8.0：中文闭方括号 】 直接替换符号；开方括号 【 需要区分是数组 [
        // 还是对象 { 的误写（v1.7.6），由 [ handler 按后续是否键值对决定
        if (tok.kind == ']' && tok.start < text.length()
                && text.charAt(tok.start) == '】') {
            edits.add(new TextEdit(tok.start, tok.end, "]"));
        }
        if (tok.kind == ':' && tok.start < text.length()
                && text.charAt(tok.start) == '：') {
            // v1.9.9：前面已有英文冒号（"键":：值）时中文冒号多余 → 删，避免 "::"
            Tok prev = idx > 0 ? tokens.get(idx - 1) : null;
            boolean dup = prev != null && prev.kind == ':';
            edits.add(new TextEdit(tok.start, tok.end, dup ? "" : ":"));
        }
        if (tok.kind == 'v' && tok.start < text.length()
                && text.charAt(tok.start) == '“') {
            String raw = text.substring(tok.start, tok.end);
            if (raw.length() >= 2 && raw.endsWith("”")) {
                // 整体替换成合法 JSON 字符串：内部的英文双引号 / 反斜杠要转义
                String inner = raw.substring(1, raw.length() - 1);
                String esc = inner.replace("\\", "\\\\").replace("\"", "\\\"");
                edits.add(new TextEdit(tok.start, tok.end, "\"" + esc + "\""));
            } else {
                // 没找到配对闭引号：只把开引号换成英文引号
                edits.add(new TextEdit(tok.start, tok.start + 1, "\""));
            }
        }
        // v1.8.2：英文开引号 + 中文闭引号混写（"值“、），把末尾中文引号换成英文引号。
        // tokenizer 只在中文引号后紧跟结构位置时才这样收尾，合法字符串内部不受影响。
        if (tok.kind == 'v' && tok.start < text.length()
                && text.charAt(tok.start) == '"' && tok.end > tok.start + 1) {
            char last = text.charAt(tok.end - 1);
            if (last == '“' || last == '”') {
                edits.add(new TextEdit(tok.end - 1, tok.end, "\""));
            }
        }
    }

    /**
     * v1.8.5：对象里键值对后面的裸参数（"k": "v",1` 里的 1`）不是合法键。
     * v1.10.1：带引号的字符串也可能是多余参数（"k": "v","3"）——
     * 孤立地夹在逗号后（前后跳过逗号都找不到别的引号值）→ 悬空参数，删。
     * 同质的引号串（"a","b"）不删——那是删了括号的数组元素，归 v1.7.4 (b) 分支还原。
     */
    private static boolean isBareJunkValue(String text, List<Tok> tokens, Tok tok, int idx) {
        if (tok.kind != 'v') return false;
        // 后面紧跟冒号 → 是下一个键（合法），不删
        if (idx + 1 < tokens.size() && tokens.get(idx + 1).kind == ':') return false;
        // 被 junk 括号包住的值（（1））由「删括号保留值」规则处理，不能删
        if (idx > 0 && idx + 1 < tokens.size()
                && tokens.get(idx - 1).kind == 'j' && tokens.get(idx + 1).kind == 'j') return false;
        boolean quoted = tok.start < text.length()
                && (text.charAt(tok.start) == '"' || text.charAt(tok.start) == '“');
        if (!quoted) {
            // 裸值：非引号开头的都是多余参数（JSON5 裸键后面有冒号，上面已排除）
            return true;
        }
        // 引号值：必须夹在逗号后
        if (!(idx > 0 && tokens.get(idx - 1).kind == ',')) return false;
        // 向前跳过逗号找最近的 value
        int back = idx - 2;
        while (back >= 0 && tokens.get(back).kind == ',') back--;
        if (back >= 0 && isQuotedValue(text, tokens.get(back))) return false;
        // 向后跳过逗号找最近的 value；若是引号值但后面紧跟冒号 → 它是下一个键
        int fwd = idx + 2;
        while (fwd < tokens.size() && tokens.get(fwd).kind == ',') fwd++;
        if (fwd < tokens.size() && isQuotedValue(text, tokens.get(fwd))
                && !(fwd + 1 < tokens.size() && tokens.get(fwd + 1).kind == ':')) return false;
        return true;
    }

    /** v1.10.1：token 是否是带引号的字符串值。 */
    private static boolean isQuotedValue(String text, Tok tok) {
        return tok.kind == 'v' && tok.start < text.length()
                && (text.charAt(tok.start) == '"' || text.charAt(tok.start) == '“');
    }

    /**
     * v1.10.2：值位置的裸值不是合法 JSON 字面量（现场 "开关": true+123）→
     * 修剪成合法形式。有合法前缀（true/false/null/数字）就保留前缀、删掉后面的
     * 垃圾字符；连前缀都不合法（如 abc123）就按裸文本加英文双引号（不丢数据）。
     * @return 修剪后的文本；无需修剪返回 null
     */
    private static String trimJunkLiteral(String raw) {
        if (raw.matches("-?\\d+(\\.\\d+)?([eE][+-]?\\d+)?|true|false|null")) return null;
        java.util.regex.Matcher kw = java.util.regex.Pattern.compile("^(true|false|null)").matcher(raw);
        if (kw.find()) return kw.group(1);
        java.util.regex.Matcher num = java.util.regex.Pattern
                .compile("^-?\\d+(\\.\\d+)?([eE][+-]?\\d+)?").matcher(raw);
        if (num.find() && num.group().length() < raw.length()) return num.group();
        return "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /**
     * v1.8.2：英文开引号字符串里遇到中文引号时，判断它是否是「误写的闭引号」。
     * 只有后面紧跟明确的结构位置（逗号 / 闭合符 / 换行 / 区域末尾）才算；
     * 空格、冒号、句号都可能是字符串内部的中文标点，必须原样保留。
     */
    private static boolean isChineseQuoteClosing(String text, int pos, int to) {
        if (pos >= to) return true;
        char c = text.charAt(pos);
        return c == ',' || c == '，' || c == '}' || c == ']' || c == '\r' || c == '\n';
    }

    /** v1.8.0：中文方括号 【】 判定（与 [] 等价的数组括号别名）。 */
    private static boolean isChineseBracket(char c) {
        return c == '【' || c == '】';
    }

    /**
     * v1.8.1：剥掉裸值外层的中文弯引号 “...”，避免被 quoteBareValue
     * 再包一层英文引号变成 "“内容”"。仅剥最外层一对，内部的中文标点保留。
     */
    private static String stripChineseQuotes(String raw) {
        if (raw.length() >= 2 && raw.startsWith("“") && raw.endsWith("”")) {
            return raw.substring(1, raw.length() - 1);
        }
        return raw;
    }

    private static String quoteBareValue(String raw) {
        if (raw.startsWith("\"")) return raw;
        if (raw.matches("-?\\d+(\\.\\d+)?([eE][+-]?\\d+)?|true|false|null")) return raw;
        return "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /**
     * v1.7.7：从 idx 起收集「逗号分隔的裸值序列」，用于把空数组 [] 后面的值塞回去。
     * 与 findBareValueSequence 的区别：遇到冒号时不是直接判否，而是把刚读到的那个
     * value 当作「下一个键」剔除、序列在它之前结束（例如 []"a","b", "next": 1）。
     * 合法 JSON 里 [] 之后必然是「, + 键 + :」或直接 }，所以剩 1 个值也安全。
     * @return int[]{firstIdx, lastIdx, lastEnd}；判定失败返回 null
     */
    private static int[] collectBareArrayTokens(List<Tok> tokens, int idx) {
        return collectBareArrayTokens(tokens, idx, false);
    }

    private static int[] collectBareArrayTokens(List<Tok> tokens, int idx,
                                                boolean skipCloseBrace) {
        int k = idx;
        while (k < tokens.size()
                && (tokens.get(k).kind == ',' || tokens.get(k).kind == 'j'
                    || (skipCloseBrace && tokens.get(k).kind == '}'))) k++;
        int firstIdx = k;
        List<Integer> valueIdxs = new ArrayList<>();
        boolean expectValue = true;
        for (; k < tokens.size(); k++) {
            Tok t = tokens.get(k);
            if (t.kind == 'v') {
                if (!expectValue) break;
                valueIdxs.add(k);
                expectValue = false;
                continue;
            }
            if (t.kind == ',' && !expectValue) { expectValue = true; continue; }
            // 已有数组后面夹着多打的 } / 垃圾符号：跳过它们继续找裸值，
            // 这些符号会连同范围替换一起被清掉；遇到「下一个键 + :」仍会回退。
            if (skipCloseBrace && expectValue && (t.kind == '}' || t.kind == 'j')) continue;
            if (t.kind == ':' && !expectValue) {
                if (!valueIdxs.isEmpty()) valueIdxs.remove(valueIdxs.size() - 1);
                break;
            }
            break;
        }
        if (valueIdxs.isEmpty()) return null;
        int lastIdx = valueIdxs.get(valueIdxs.size() - 1);
        return new int[]{firstIdx, lastIdx, tokens.get(lastIdx).end};
    }

    /** v1.7.8：从 idx 处的 [ 起找配对的 ]（含嵌套），找不到返回 -1。 */
    private static int findArrayCloseIdx(List<Tok> tokens, int idx) {
        int depth = 0;
        for (int k = idx; k < tokens.size(); k++) {
            char kk = tokens.get(k).kind;
            if (kk == '[') depth++;
            else if (kk == ']') {
                depth--;
                if (depth == 0) return k;
            }
        }
        return -1;
    }

    /**
     * v1.7.4：从 idx 起找「逗号分隔的裸值序列」value(,value)*。
     * 数组开括号被删掉 / 被换成 {} 后，元素会以裸值串留在对象里。
     * 序列里出现冒号（键值对）、或两个值紧挨着没逗号 → 都不是数组。
     * @return int[]{firstIdx, lastIdx, lastEnd, count, closeIdx}；判定失败返回 null
     */
    private static int[] findBareValueSequence(String text, List<Tok> tokens, int idx) {
        int k = idx;
        while (k < tokens.size()
                && (tokens.get(k).kind == ',' || tokens.get(k).kind == 'j')) k++;
        int firstIdx = k;
        int lastIdx = k;
        int lastEnd = -1;
        int count = 0;
        int quotedCount = 0;
        boolean expectValue = true;
        for (; k < tokens.size(); k++) {
            Tok t = tokens.get(k);
            if (t.kind == 'v') {
                if (!expectValue) return null;
                count++;
                // v1.10.1：引号值与裸值混合（如 true,"2"）→ 是「合法键值 + 多余参数」，
                // 不是删了括号的数组 → 不做数组还原。
                if (t.start < text.length()
                        && (text.charAt(t.start) == '"' || text.charAt(t.start) == '“')) quotedCount++;
                lastIdx = k;
                lastEnd = t.end;
                expectValue = false;
                continue;
            }
            if (t.kind == ',' && !expectValue) { expectValue = true; continue; }
            if (t.kind == ':') return null;
            break;
        }
        if (count < 2) return null;
        // v1.10.1：引号值与裸值混合 → 不是数组元素序列
        if (quotedCount > 0 && quotedCount < count) return null;
        int closeIdx = -1;
        if (lastIdx + 1 < tokens.size() && tokens.get(lastIdx + 1).kind == ']') {
            closeIdx = lastIdx + 1;
        }
        return new int[]{firstIdx, lastIdx, lastEnd, count, closeIdx};
    }

    /**
     * v1.9.7/1.9.8：两边括号都被删干净的值串兜底还原成数组。
     *
     * 现场一 models.json：键后是「"值1","值2",..., "下一个键": ...」；
     * 现场二 供应商.json：键后是「"值1","值2",..., "值N" aa }」尾部带裸文本。
     * findBareValueSequence 遇冒号无条件否，collectBareArrayTokens 回退末尾的
     * 「下一个键」并在无逗号裸值处 break。需额外确认序列里有至少两个「非空」
     * 带引号字符串——否则 `"驳回": "已驳回",1`（v1.8.5 裸参数）、
     * `"默认使用": "", "" ""`（合法空串）都会被误判。
     *
     * v1.9.8：尾部紧跟的裸文本（如 aa）收进数组、加英文双引号+逗号规范化，
     * 内容一字不丢（用户明令：符合数组格式的裸值一律加引号+逗号，最安全）。
     *
     * @return int[]{firstIdx, lastIdx, lastEnd, count, closeIdx(-1), hasTail(1/0)}；否则 null
     */
    private static int[] recoverBareQuotedArray(String text, List<Tok> tokens, int idx,
                                                int from, int to) {
        // v1.9.10：括号和逗号全删干净、元素挤在一行（"a" "b" "c"）→
        // collectBareArrayTokens 遇紧挨 value 会 break（返回只含 1 个值），
        // 用相邻引号收集兜底（要求序列后是「键+冒号」或闭合符）。
        int[] adj = collectAdjacentQuotedValues(text, tokens, idx);
        if (adj != null) {
            return new int[]{adj[0], adj[1], adj[2], adj[3], -1, 1}; // hasTail=1 → 范围替换
        }
        if (idx + 1 >= tokens.size() || tokens.get(idx + 1).kind != ',') return null;
        int[] cand = collectBareArrayTokens(tokens, idx, false);
        if (cand == null) return null;
        int firstIdx = cand[0];
        int lastIdx = cand[1];
        int count = 0;
        int quoted = 0;
        for (int k = firstIdx; k <= lastIdx; k++) {
            Tok kt = tokens.get(k);
            if (kt.kind == 'v') {
                count++;
                // 空字符串 "" 是合法值，不能作为「这是数组」的证据
                if (kt.end - kt.start > 2 && kt.start < text.length()
                        && (text.charAt(kt.start) == '"' || text.charAt(kt.start) == '“')) quoted++;
            }
        }
        if (count < 2 || quoted < 2) return null;
        // v1.9.8：尾部裸文本（无引号、紧跟末值、无逗号）收进数组
        int lastEnd = cand[2];
        int hasTail = 0;
        while (lastIdx + 1 < tokens.size()) {
            Tok tail = tokens.get(lastIdx + 1);
            if (tail.kind != 'v' || tail.start >= text.length()
                    || text.charAt(tail.start) == '"' || text.charAt(tail.start) == '“') break;
            lastIdx++;
            lastEnd = tail.end;
            count++;
            hasTail = 1;
        }
        // 尾部是「, 键 :」也合法（v1.9.7 现场）；否则必须收进了裸文本
        if (hasTail == 0) {
            if (lastIdx + 3 >= tokens.size()) return null;
            Tok after = tokens.get(lastIdx + 1);
            Tok nextKey = tokens.get(lastIdx + 2);
            Tok colon = tokens.get(lastIdx + 3);
            if (after.kind != ',' || nextKey.kind != 'v' || colon.kind != ':') return null;
        }
        // seq[4] 保持 closeIdx 语义（与 findBareValueSequence 一致），seq[5] 是 hasTail
        return new int[]{firstIdx, lastIdx, lastEnd, count, -1, hasTail};
    }

    /** v1.9.8：兜底序列是否带尾部裸文本（需范围替换重生成规范数组）。 */
    private static boolean hasBareTail(int[] seq) {
        return seq != null && seq.length > 5 && seq[5] == 1;
    }

    /** v1.9.9：当前冒号前一个 token 也是冒号（"键"::值）→ 多余，应删。 */
    private static boolean isDuplicateColon(List<Tok> tokens, int idx) {
        return idx > 0 && tokens.get(idx - 1).kind == ':';
    }

    /**
     * v1.9.10：从 idx 起收集「相邻带引号字符串」——允许有逗号或无逗号分隔，
     * 用于括号和逗号全删干净、元素挤在一行的现场（"a" "b" "c"）。
     * @return int[]{firstIdx, lastIdx, lastEnd, count}；否则 null
     */
    private static int[] collectAdjacentQuotedValues(String text, List<Tok> tokens, int start) {
        List<Integer> idxs = new ArrayList<>();
        boolean sawComma = false;
        int k = start;
        for (; k < tokens.size(); k++) {
            Tok t = tokens.get(k);
            if (t.kind == ',') { sawComma = true; continue; } // 有逗号 → v1.9.7/1.9.8 走原路径
            if (t.kind == 'v') {
                if (t.end - t.start > 2 && t.start < text.length()
                        && (text.charAt(t.start) == '"' || text.charAt(t.start) == '“')) {
                    idxs.add(k);
                } else {
                    break;
                }
                continue;
            }
            // 冒号前刚收的 value 其实是「下一个键」，剔除它（"a" "b" "c" "x": 1）
            if (t.kind == ':' && !idxs.isEmpty()) {
                idxs.remove(idxs.size() - 1);
            }
            break;
        }
        if (sawComma) return null; // 有逗号 → 交给 collectBareArrayTokens（保留尾部裸值处理）
        if (idxs.size() < 2) return null;
        int lastIdx = idxs.get(idxs.size() - 1);
        int firstIdx = idxs.get(0);
        return new int[]{firstIdx, lastIdx, tokens.get(lastIdx).end, idxs.size()};
    }

    /** 扫描一个 JSON 区域，只补不删；无法确定的位置一律不动。 */
    private static void repairRegion(String text, int from, int to, boolean commas,
                                     boolean brackets, boolean removeExtra,
                                     boolean removeEmptyValues,
                                     List<TextEdit> edits) {
        boolean removeEV = removeEmptyValues;
        List<Tok> tokens = tokenizeJson(text, from, to);
        List<Frame> stack = new ArrayList<>();
        int lastTokEnd = -1;
        char lastTokKind = 0;
        Set<Integer> extraDeleted = new LinkedHashSet<>();
        // v1.7.5：只有全局 } 比 { 多时才启用「用户多补了一个 }」的删除判定。
        boolean extraCloseBrace = hasExtraCloseBrace(tokens);
        // v1.8.4：只有确实缺闭合时才启用「缩进判定补闭合」
        boolean missingClose = hasMissingClose(tokens);
        // 「根容器提前闭合 + 立即重开」里被判定多余的重开符号下标
        Set<Integer> mergeReopen = new LinkedHashSet<>();
        // 对象里「没有键的裸容器开符号」：成对等待闭合符一起删，避免误弹合法容器
        List<Character> orphanOpens = new ArrayList<>();

        for (int idx = 0; idx < tokens.size(); idx++) {
            Tok tok = tokens.get(idx);
            if (removeExtra) normalizeChinesePunctuation(text, tok, edits, tokens, idx);
            // 结构位置的非法括号：默认删除；但「值位置上、包裹逗号分隔多元素的 junk 括号对」
            // 是用户把数组 [] 误换成其它括号，应还原成 []（v1.7.2）。
            // 字符串内的同名字符由 tokenizer 的字符串分支吞掉，不受影响。
            if (tok.kind == 'j') {
                if (removeExtra) {
                    Frame top = stack.isEmpty() ? null : stack.get(stack.size() - 1);
                    boolean inValuePos = top != null && (
                            (top.type == '{' && "value".equals(top.state))
                            || (top.type == '[' && ("valueOrEnd".equals(top.state)
                                    || "commaOrEnd".equals(top.state))));
                    int pairIdx = -1;
                    if (inValuePos && isJunkOpen(text, tok.start)) {
                        pairIdx = findJunkArrayPair(text, tokens, idx);
                    }
                    if (pairIdx >= 0) {
                        // 整段（含嵌套 junk）还原成对应类型的 JSON 括号
                        for (int k = idx; k <= pairIdx; k++) {
                            Tok t = tokens.get(k);
                            if (t.kind == 'j') {
                                edits.add(new TextEdit(t.start, t.end,
                                        isJunkOpen(text, t.start) ? "[" : "]"));
                            }
                        }
                        Tok closeTok = tokens.get(pairIdx);
                        // 把这对括号当作一个「值」消费掉：对象/数组都进入 commaOrEnd
                        top.state = "commaOrEnd";
                        top.lastValueEnd = closeTok.end;
                        top.hadRealValue = true;
                        lastTokEnd = closeTok.end;
                        lastTokKind = ']';
                        idx = pairIdx; // 跳过内部 token，避免被对象状态机误处理
                        continue;
                    }
                    // v1.7.6：对象 { 被换成 junk 开括号（闭括号仍是真 }）→ 还原成 {。
                    // 旧版找不到配对的 junk 闭括号就直接删，导致整个对象散架、末尾 } 被误删
                    // （models.json 现场："黑名单": 【 保存后 黑名单 整块报错）。
                    if (inValuePos && isJunkOpen(text, tok.start)
                            && isJunkObjectOpen(tokens, idx)) {
                        edits.add(new TextEdit(tok.start, tok.end, "{"));
                        Frame f = new Frame('{');
                        f.state = "keyOrEnd";
                        f.lastValueEnd = tok.end;
                        f.keyStart = -1;
                        f.hadRealValue = false;
                        stack.add(f);
                        lastTokEnd = tok.end;
                        lastTokKind = '{';
                        continue;
                    }
                    edits.add(new TextEdit(tok.start, tok.end, ""));
                }
                continue;
            }
            // 误重开的 { / [：删掉符号，不新建 Frame、不参与补括号判定
            if (mergeReopen.contains(idx)) {
                if (removeExtra) deleteStructuralToken(text, from, to, tok, edits);
                continue;
            }
            // 对象里 { / [ 只能作为「冒号之后的值」。出现在 keyOrEnd / commaOrEnd / colon
            // 状态的都是没有键的裸容器符号（用户堆出来的一串 { { { } } }），删掉。
            if (removeExtra && (tok.kind == '{' || tok.kind == '[')
                    && isBareContainerOpen(stack.isEmpty()
                            ? null : stack.get(stack.size() - 1))) {
                orphanOpens.add(tok.kind);
                edits.add(new TextEdit(tok.start, tok.end, ""));
                continue;
            }
            // 与裸开符号配对的闭合符：一并删掉，不动容器栈（否则会误把根对象闭合）
            if (removeExtra && (tok.kind == '}' || tok.kind == ']') && !orphanOpens.isEmpty()) {
                char want = tok.kind == '}' ? '{' : '[';
                if (orphanOpens.get(orphanOpens.size() - 1) == want) {
                    orphanOpens.remove(orphanOpens.size() - 1);
                    edits.add(new TextEdit(tok.start, tok.end, ""));
                    continue;
                }
            }
            lastTokEnd = tok.end;
            lastTokKind = tok.kind;
            // 所有容器都已闭合后还出现的闭合符 / 逗号，一定是多余的
            if (stack.isEmpty() && removeExtra
                    && (tok.kind == '}' || tok.kind == ']' || tok.kind == ',')) {
                edits.add(new TextEdit(tok.start, tok.end, ""));
                if (tok.kind == '}' || tok.kind == ']') extraDeleted.add(tok.start);
                continue;
            }
            // 根容器「提前闭合 + 立即重开」：] } { "b": 1 —— 两个符号都多余，
            // 删掉后合并为同一个根容器，状态机会在 ] 后自然补上缺失的逗号。
            if (removeExtra && (tok.kind == '}' || tok.kind == ']')
                    && stack.size() == 1
                    && stack.get(0).type == (tok.kind == '}' ? '{' : '[')) {
                char openKind = tok.kind == '}' ? '{' : '[';
                int reopen = findImmediateReopen(tokens, idx, openKind);
                if (reopen >= 0) {
                    mergeReopen.add(reopen);
                    deleteStructuralToken(text, from, to, tok, edits);
                    continue; // 不 pop 栈：后面的成员仍属于同一个根容器
                }
            }
            if (tok.kind == '}') {
                // v1.7.5：用户多补了一个 }。全局 } 多于 { 时，前瞻下一个 token：
                // (1) 栈顶是数组帧、后面紧跟 ] → 数组马上要正常闭合，这个 } 纯属多打，删掉不动栈；
                // (2) 栈顶是对象帧、下一个键的缩进比「关掉当前帧后的父帧」子键缩进更深
                //     → 后面的成员其实还属于当前对象，这个 } 是多余的，删掉且不 pop 栈。
                // 否则它会被当成合法闭合符，把整个板块提前关掉，后面的键被顶成顶层
                // （供应商.json「末尾多加了括号」现场：备注 被顶出 特别说明）。
                if (extraCloseBrace && removeExtra && stack.size() >= 2) {
                    int nk = idx + 1;
                    while (nk < tokens.size()
                            && (tokens.get(nk).kind == 'j' || tokens.get(nk).kind == ',')) nk++;
                    Tok nextTok = nk < tokens.size() ? tokens.get(nk) : null;
                    Frame topFrame = stack.get(stack.size() - 1);
                    if (topFrame.type == '[' && nextTok != null && nextTok.kind == ']') {
                        deleteStructuralToken(text, from, to, tok, edits);
                        continue;
                    }
                    if (topFrame.type == '{' && nextTok != null && nextTok.kind == 'v'
                            && nk + 1 < tokens.size() && tokens.get(nk + 1).kind == ':') {
                        Frame parentFrame = stack.get(stack.size() - 2);
                        if (parentFrame.type == '{' && parentFrame.keyIndent >= 0
                                && indentOf(text, nextTok.start) > parentFrame.keyIndent) {
                            deleteStructuralToken(text, from, to, tok, edits);
                            topFrame.state = "commaOrEnd";
                            continue;
                        }
                    }
                }
                // 尾逗号：往回找最后一个非删除非空白字符，是逗号就删
                if (removeExtra) {
                    Frame t = stack.isEmpty() ? null : stack.get(stack.size() - 1);
                    if (t != null && t.type == '{') {
                        for (int p = tok.start - 1; p >= from; p--) {
                            if (isDeleted(edits, p) || Character.isWhitespace(text.charAt(p))) continue;
                            if (text.charAt(p) == ',') edits.add(new TextEdit(p, p + 1, ""));
                            break;
                        }
                    }
                }
                // v1.7.4：闭合符写错类型（如数组 ] 被换成 }），后面还有同类闭合符 →
                // 把当前符号替换成栈顶真正需要的闭合符，只关栈顶容器。
                // 旧行为会补一个符号再让当前符号继续弹父对象，一个符号弹两次栈，
                // 导致后面整条 } 链提前一级闭合（供应商.json「换了底层括号」现场）。
                if (brackets && !stack.isEmpty()
                        && stack.get(stack.size() - 1).type != '{'
                        && hasFrameOfType(stack, '{')
                        && hasSpareClose(tokens, idx, tok.kind)) {
                    char need = stack.get(stack.size() - 1).type == '{' ? '}' : ']';
                    edits.add(new TextEdit(tok.start, tok.end, String.valueOf(need)));
                    stack.remove(stack.size() - 1);
                    if (!stack.isEmpty()) {
                        Frame p = stack.get(stack.size() - 1);
                        p.lastValueEnd = tok.end;
                        p.state = "commaOrEnd";
                        p.hadRealValue = true;
                    }
                    lastTokEnd = tok.end;
                    lastTokKind = need;
                    continue;
                }
                closeTop(stack, '}', tok.start, tok.end, brackets, removeExtra,
                        edits, from, to);
                continue;
            }
            if (tok.kind == ']') {
                // 尾逗号：同上
                if (removeExtra) {
                    Frame t = stack.isEmpty() ? null : stack.get(stack.size() - 1);
                    if (t != null && t.type == '[') {
                        for (int p = tok.start - 1; p >= from; p--) {
                            if (isDeleted(edits, p) || Character.isWhitespace(text.charAt(p))) continue;
                            if (text.charAt(p) == ',') edits.add(new TextEdit(p, p + 1, ""));
                            break;
                        }
                    }
                }
                // v1.7.4：与上面 } 分支对称，栈顶是对象而来了个 ] 时同样只关栈顶容器。
                if (brackets && !stack.isEmpty()
                        && stack.get(stack.size() - 1).type != '['
                        && hasFrameOfType(stack, '[')
                        && hasSpareClose(tokens, idx, tok.kind)) {
                    char need = stack.get(stack.size() - 1).type == '{' ? '}' : ']';
                    edits.add(new TextEdit(tok.start, tok.end, String.valueOf(need)));
                    stack.remove(stack.size() - 1);
                    if (!stack.isEmpty()) {
                        Frame p = stack.get(stack.size() - 1);
                        p.lastValueEnd = tok.end;
                        p.state = "commaOrEnd";
                        p.hadRealValue = true;
                    }
                    lastTokEnd = tok.end;
                    lastTokKind = need;
                    continue;
                }
                closeTop(stack, ']', tok.start, tok.end, brackets, removeExtra,
                        edits, from, to);
                continue;
            }

            // v1.7.4：数组开括号被换成 {}/{} 或整个删掉 → 还原成 [ ... ]。
            // 判定：对象帧处于「冒号之后等值」(state==='value')，且后面是一串逗号分隔的
            // 裸值（至少 2 个、中间无冒号）。合法对象成员是 key:value，不会命中。
            if (brackets) {
                Frame parent = stack.isEmpty() ? null : stack.get(stack.size() - 1);
                boolean inValue = parent != null && parent.type == '{'
                        && "value".equals(parent.state);

                // (d) v1.7.7：值位置的空数组 [] 后面跟一串裸值 → 展开成数组。
                //     把 ] 到末值整段替换成规范化的数组内容：裸值自动补双引号、
                //     中文逗号转英文逗号、末尾补 ]；[ 保留在原文。
                if (inValue && tok.kind == '[') {
                    // 找配对的 ]（支持数组里已经有元素的情况）
                    int closeIdx = findArrayCloseIdx(tokens, idx);
                    if (closeIdx >= 0) {
                        Tok closeTok = tokens.get(closeIdx);
                        boolean isEmpty = closeIdx == idx + 1;
                        // 非空数组时允许跳过夹在 ] 与裸值之间的多余 } / 垃圾符号
                        int[] seq = isEmpty
                                ? collectBareArrayTokens(tokens, idx + 2)
                                : collectBareArrayTokens(tokens, closeIdx + 1, true);
                        if (seq != null) {
                            // 已有元素 → 先补一个逗号；空数组 → 直接接第一个元素
                            StringBuilder norm = new StringBuilder(isEmpty ? "" : ",");
                            for (int k = seq[0]; k <= seq[1]; k++) {
                                Tok t = tokens.get(k);
                                if (t.kind == 'v') {
                                    // v1.8.1：范围替换绕过了 normalizeChinesePunctuation，
                                    // 中文引号包裹的裸值要先剥外层引号，否则会变成 "“内容”"
                                    norm.append(quoteBareValue(
                                            stripChineseQuotes(text.substring(t.start, t.end))));
                                } else if (t.kind == ',') {
                                    norm.append(',');
                                }
                            }
                            norm.append(']');
                            edits.add(new TextEdit(closeTok.start, seq[2], norm.toString()));
                            int arrayEnd = closeTok.start + norm.length();
                            parent.state = "commaOrEnd";
                            parent.lastValueEnd = arrayEnd;
                            parent.hadRealValue = true;
                            lastTokEnd = arrayEnd;
                            lastTokKind = ']';
                            idx = seq[1];
                            continue;
                        }
                    }
                }

                // (a) 值位置的 {：把 {（及紧跟的 } 与其后逗号）整体替换成 [
                if (inValue && tok.kind == '{') {
                    Tok closeTok = idx + 1 < tokens.size() ? tokens.get(idx + 1) : null;
                    boolean isEmpty = closeTok != null && closeTok.kind == '}';
                    int seqStart = isEmpty ? idx + 2 : idx + 1;
                    int[] seq = findBareValueSequence(text, tokens, seqStart);
                    if (seq != null) {
                        int end = isEmpty ? closeTok.end : tok.end;
                        Tok after = seqStart < tokens.size() ? tokens.get(seqStart) : null;
                        if (isEmpty && after != null && after.kind == ',') end = after.end;
                        edits.add(new TextEdit(tok.start, end, "["));
                        if (seq[4] < 0) insertEdit(edits, seq[2], "]", from, to);
                        int arrayEnd = seq[4] >= 0 ? tokens.get(seq[4]).end : seq[2] + 1;
                        parent.state = "commaOrEnd";
                        parent.lastValueEnd = arrayEnd;
                        parent.hadRealValue = true;
                        lastTokEnd = arrayEnd;
                        lastTokKind = ']';
                        idx = seq[4] >= 0 ? seq[4] : seq[1];
                        continue;
                    }
                }

                // (b) 值位置直接是裸值串（开括号被删）：首值前补 [，末尾补 ]（已有 ] 则复用）
                if (inValue && tok.kind == 'v') {
                    int[] seq = findBareValueSequence(text, tokens, idx);
                    // v1.9.7：两边括号都被删干净时，序列末尾是「下一个键 + :」，
                    // findBareValueSequence 遇冒号无条件否 → 用具名兜底还原。
                    if (seq == null) {
                        seq = recoverBareQuotedArray(text, tokens, idx, from, to);
                    }
                    if (seq != null) {
                        boolean hasTail = hasBareTail(seq);
                        if (hasTail) {
                            // v1.9.8：尾部有裸文本 → 范围替换重生成规范数组。
                            // 裸值经 quoteBareValue 补英文双引号、逐元素补逗号，内容一字不丢。
                            StringBuilder norm = new StringBuilder("[");
                            for (int k = seq[0]; k <= seq[1]; k++) {
                                Tok kt = tokens.get(k);
                                if (kt.kind == 'v') {
                                    if (k > seq[0]) norm.append(',');
                                    norm.append(quoteBareValue(
                                            stripChineseQuotes(text.substring(kt.start, kt.end))));
                                }
                            }
                            norm.append(']');
                            int start = tokens.get(seq[0]).start;
                            edits.add(new TextEdit(start, seq[2], norm.toString()));
                            int arrayEnd = start + norm.length();
                            parent.state = "commaOrEnd";
                            parent.lastValueEnd = arrayEnd;
                            parent.hadRealValue = true;
                            lastTokEnd = arrayEnd;
                            lastTokKind = ']';
                            idx = seq[1];
                            continue;
                        }
                        insertEdit(edits, tokens.get(seq[0]).start, "[", from, to);
                        if (seq[4] < 0) insertEdit(edits, seq[2], "]", from, to);
                        int arrayEnd = seq[4] >= 0 ? tokens.get(seq[4]).end : seq[2] + 1;
                        parent.state = "commaOrEnd";
                        parent.lastValueEnd = arrayEnd;
                        parent.hadRealValue = true;
                        lastTokEnd = arrayEnd;
                        lastTokKind = ']';
                        idx = seq[4] >= 0 ? seq[4] : seq[1];
                        continue;
                    }

                    // (c) v1.7.6：值位置直接是「键 + 冒号」→ 说明对象 { 被删了。
                    //     在键前补 { 并 push 对象帧；不 continue，当前 value 继续按
                    //     新帧的 keyOrEnd 被当成键消费。
                    // v1.10.2：冒号后面是裸值（不是带引号的键）→ 是悬空冒号，
                    //     用户多打了一段（"k": "v" :xxx），不补 { 、删掉冒号和参数。
                    if (idx + 1 < tokens.size() && tokens.get(idx + 1).kind == ':') {
                        Tok afterColon = idx + 2 < tokens.size() ? tokens.get(idx + 2) : null;
                        boolean colonIsDangling = afterColon != null && afterColon.kind == 'v'
                                && text.charAt(afterColon.start) != '"'
                                && text.charAt(afterColon.start) != '“'
                                && !(idx + 3 < tokens.size() && tokens.get(idx + 3).kind == ':');
                        if (colonIsDangling) {
                            edits.add(new TextEdit(tokens.get(idx + 1).start, afterColon.end, ""));
                            idx = idx + 2;
                            parent.state = "commaOrEnd";
                            parent.lastValueEnd = tok.end;
                            parent.hadRealValue = true;
                            lastTokEnd = tok.end;
                            lastTokKind = '}';
                            continue;
                        }
                        insertEdit(edits, tok.start, "{", from, to);
                        Frame f = new Frame('{');
                        f.state = "keyOrEnd";
                        f.lastValueEnd = tok.start;
                        f.keyStart = -1;
                        f.hadRealValue = false;
                        stack.add(f);
                        lastTokEnd = tok.start + 1;
                        lastTokKind = '{';
                    }
                }
            }

            if (tok.kind == '{' || tok.kind == '[') {
                // v1.8.0：【 默认等价于 [；但若后面是键值对，则是 v1.7.6 的「对象 {
                // 误写」现场（models.json："黑名单": 【），仍还原成 {，不能被新规则抢走。
                boolean cnOpen = tok.kind == '[' && tok.start < text.length()
                        && text.charAt(tok.start) == '【';
                boolean asObject = cnOpen && removeExtra && isJunkObjectOpen(tokens, idx);
                char kind = asObject ? '{' : tok.kind;
                if (cnOpen && removeExtra) {
                    edits.add(new TextEdit(tok.start, tok.end, String.valueOf(kind)));
                }
                Frame parent = stack.isEmpty() ? null : stack.get(stack.size() - 1);
                if (parent != null && "commaOrEnd".equals(parent.state)) {
                    if (commas && parent.lastValueEnd >= 0) {
                        insertComma(edits, parent.lastValueEnd, commas, from, to, text);
                    }
                    parent.state = parent.type == '{' ? "keyOrEnd" : "valueOrEnd";
                }
                Frame f = new Frame(kind);
                f.state = kind == '{' ? "keyOrEnd" : "valueOrEnd";
                f.lastValueEnd = tok.end;
                f.keyStart = -1;
                f.hadRealValue = false;
                stack.add(f);
                continue;
            }
            if (tok.kind == ':') {
                // v1.9.9：连续冒号（"键"::值）→ 删掉多余的（用户写 "键":：值 被旧版替换成 ::）
                if (removeExtra && isDuplicateColon(tokens, idx)) {
                    edits.add(new TextEdit(tok.start, tok.end, ""));
                    continue;
                }
                // v1.10.2：悬空冒号——冒号前面不是键（是逗号 / 开括号），
                // 冒号后面是裸参数（"k": "v", :xxx）→ 冒号和参数一起删。
                if (removeExtra) {
                    Tok after = idx + 1 < tokens.size() ? tokens.get(idx + 1) : null;
                    Tok prev = idx > 0 ? tokens.get(idx - 1) : null;
                    boolean prevIsKey = prev != null && prev.kind == 'v';
                    boolean paramIsBare = after != null && after.kind == 'v'
                            && text.charAt(after.start) != '"' && text.charAt(after.start) != '“'
                            && !(idx + 2 < tokens.size() && tokens.get(idx + 2).kind == ':');
                    if (!prevIsKey && paramIsBare) {
                        edits.add(new TextEdit(tok.start, after.end, ""));
                        idx = idx + 1;
                        Frame top0 = stack.isEmpty() ? null : stack.get(stack.size() - 1);
                        if (top0 != null && top0.type == '{') top0.state = "commaOrEnd";
                        continue;
                    }
                }
                Frame top = stack.isEmpty() ? null : stack.get(stack.size() - 1);
                if (top != null && top.type == '{') top.state = "value";
                continue;
            }
            if (tok.kind == ',') {
                // 中文逗号 / 中文句号 → 删除并跳过状态转换
                if (removeExtra && tok.start < text.length()
                        && (text.charAt(tok.start) == '，' || text.charAt(tok.start) == '。')) {
                    edits.add(new TextEdit(tok.start, tok.end, ""));
                    continue;
                }
                Frame top = stack.isEmpty() ? null : stack.get(stack.size() - 1);
                if (top != null) {
                    // 连续逗号去重
                    if (removeExtra && ("keyOrEnd".equals(top.state) || "valueOrEnd".equals(top.state))) {
                        edits.add(new TextEdit(tok.start, tok.end, ""));
                    } else {
                        top.state = top.type == '{' ? "keyOrEnd" : "valueOrEnd";
                    }
                }
                continue;
            }
            // 缩进判定（v1.7.3）：对象帧遇到键时，若键缩进小于该帧子键缩进，
            // 说明该帧的闭合符被误删了 → 在该帧最后一个值之后补闭合、弹出该帧，
            // 让后续键回到正确层级。避免缺失闭合被补到文件末尾导致结构塌方。
            if (brackets && tok.kind == 'v') {
                Frame t0 = stack.isEmpty() ? null : stack.get(stack.size() - 1);
                if (t0 != null && t0.type == '{'
                        && ("keyOrEnd".equals(t0.state) || "commaOrEnd".equals(t0.state))) {
                    int ind = indentOf(text, tok.start);
                    if (t0.keyIndent < 0) t0.keyIndent = ind;
                    while (stack.size() >= 2) {
                        Frame t = stack.get(stack.size() - 1);
                        if (t.type != '{' || t.keyIndent < 0 || ind >= t.keyIndent || t.lastValueEnd < 0) break;
                        // v1.8.4：括号配对完整 → 缩进浅只是排版不齐，不改结构
                        if (!missingClose) break;
                        insertEdit(edits, t.lastValueEnd, "}", from, to);
                        stack.remove(stack.size() - 1);
                        Frame p = stack.get(stack.size() - 1);
                        p.state = "commaOrEnd";
                        p.lastValueEnd = t.lastValueEnd + 1;
                        p.hadRealValue = true;
                        lastTokEnd = t.lastValueEnd + 1;
                        lastTokKind = '}';
                    }
                }
            }
            // 值 token
            Frame top = stack.isEmpty() ? null : stack.get(stack.size() - 1);
            if (top == null) {
                if (tok.kind == 'v' && removeExtra
                        && rollbackRootClose(text, from, to, tok, stack, edits, extraDeleted)) {
                    top = stack.isEmpty() ? null : stack.get(stack.size() - 1);
                    if (top == null) continue;
                } else {
                    continue;
                }
            }
            if (top.type == '{') {
                if ("keyOrEnd".equals(top.state)) {
                    // 裸空引号当键：后面有冒号才是合法空键，否则是非法裸引号 → 删
                    if (removeEV && isEmptyStr(text, tok) && !isLegalEmptyKey(tokens, idx)) {
                        deleteEmptyValue(text, from, to, top, tok, edits);
                        continue;
                    }
                    // v1.8.5：键值对后面跟的裸参数不是合法键 → 删掉
                    if (isBareJunkValue(text, tokens, tok, idx)) {
                        edits.add(new TextEdit(tok.start, tok.end, ""));
                        continue;
                    }
                    top.state = "colon";
                    top.keyStart = tok.start;
                } else if ("value".equals(top.state)) {
                    // v1.10.2：值位置的裸值带垃圾字符（"开关": true+123）→ 修剪成合法字面量
                    if (removeExtra && tok.kind == 'v' && text.charAt(tok.start) != '"'
                            && text.charAt(tok.start) != '“') {
                        String raw = text.substring(tok.start, tok.end);
                        String trimmed = trimJunkLiteral(raw);
                        if (trimmed != null && !trimmed.equals(raw)) {
                            edits.add(new TextEdit(tok.start, tok.end, trimmed));
                            top.lastValueEnd = tok.start + trimmed.length();
                            continue;
                        }
                    }
                    // "key": "" 是合法 JSON 值 → 保留（v1.7.0 收窄）
                    top.state = "commaOrEnd";
                    top.lastValueEnd = tok.end;
                    top.hadRealValue = true;
                } else if ("commaOrEnd".equals(top.state)) {
                    // 下一个键是裸空引号：后面有冒号才是合法空键，否则删且不补逗号
                    if (removeEV && isEmptyStr(text, tok) && !isLegalEmptyKey(tokens, idx)) {
                        deleteEmptyValue(text, from, to, top, tok, edits);
                        continue;
                    }
                    // v1.8.5：键值对后面跟的裸参数不是合法键 → 删掉
                    if (isBareJunkValue(text, tokens, tok, idx)) {
                        edits.add(new TextEdit(tok.start, tok.end, ""));
                        continue;
                    }
                    if (commas && top.lastValueEnd >= 0) {
                        insertComma(edits, top.lastValueEnd, commas, from, to, text);
                    }
                    top.state = "colon";
                    top.keyStart = tok.start;
                } else if ("colon".equals(top.state)) {
                    // 缺冒号后出现的空引号 → 意图不明的非法裸引号，删除
                    if (removeEV && isEmptyStr(text, tok)) {
                        edits.add(new TextEdit(tok.start, tok.end, ""));
                        continue;
                    }
                    // 缺冒号的非空值：无法确定，不动
                }
            } else {
                // v1.8.0：数组里没加引号的裸文本自动补一对双引号，与 quoteBareValue
                // 一致（数字 / true / false / null 保持原类型）。“…” 已由
                // normalizeChinesePunctuation 整体替换，不能再包一层。
                if (tok.kind == 'v' && removeExtra && tok.start < text.length()
                        && text.charAt(tok.start) != '"' && text.charAt(tok.start) != '“') {
                    String raw = text.substring(tok.start, tok.end);
                    String quoted = quoteBareValue(raw);
                    if (!quoted.equals(raw)) {
                        edits.add(new TextEdit(tok.start, tok.end, quoted));
                    }
                }
                // 数组里的 "" 是合法元素 → 保留（v1.7.0）
                if ("valueOrEnd".equals(top.state)) {
                    top.state = "commaOrEnd";
                    top.lastValueEnd = tok.end;
                    top.hadRealValue = true;
                } else if ("commaOrEnd".equals(top.state)) {
                    if (commas && top.lastValueEnd >= 0) {
                        insertComma(edits, top.lastValueEnd, commas, from, to, text);
                    }
                    top.lastValueEnd = tok.end;
                    top.hadRealValue = true;
                }
            }
        }

        // 结束仍有未闭合容器：在最后一个有效 token 之后按栈顺序补齐
        if (brackets && !stack.isEmpty() && lastTokEnd > from
                && lastTokKind != ',' && lastTokKind != ':') {
            StringBuilder tail = new StringBuilder();
            for (int i = stack.size() - 1; i >= 0; i--) {
                tail.append(stack.get(i).type == '{' ? '}' : ']');
            }
            insertEdit(edits, lastTokEnd, tail.toString(), from, to);
        }
    }

    /** 兼容旧签名：默认开启「删除多余括号」和「删除空白值」。 */
    public static List<TextEdit> jsonFormatFixes(String text, List<JsonRegion> regions,
                                                  boolean commas, boolean brackets) {
        return jsonFormatFixes(text, regions, commas, brackets, true, true);
    }

    /** 兼容旧签名：默认开启「删除空白值」。 */
    public static List<TextEdit> jsonFormatFixes(String text, List<JsonRegion> regions,
                                                  boolean commas, boolean brackets,
                                                  boolean removeExtra) {
        return jsonFormatFixes(text, regions, commas, brackets, removeExtra, true);
    }

    /** 计算格式修复编辑。regions 为 null 表示整篇文档视为一个 JSON 区域。 */
    public static List<TextEdit> jsonFormatFixes(String text, List<JsonRegion> regions,
                                                  boolean commas, boolean brackets,
                                                  boolean removeExtra,
                                                  boolean removeEmptyValues) {
        List<TextEdit> edits = new ArrayList<>();
        if (text == null || text.isEmpty()
                || (!commas && !brackets && !removeExtra && !removeEmptyValues)) return edits;
        List<JsonRegion> list = regions == null
                ? List.of(new JsonRegion(0, text.length(), "bare"))
                : regions;
        for (JsonRegion r : list) {
            if (r.end > r.start) {
                repairRegion(text, r.start, r.end, commas, brackets, removeExtra,
                        removeEmptyValues, edits);
            }
        }
        return mergeTextEdits(List.of(edits));
    }

    /** 合并多组编辑：升序、互不重叠；冲突时保守跳过，同位置插入合并文本。 */
    public static List<TextEdit> mergeTextEdits(List<List<TextEdit>> groups) {
        List<TextEdit> all = new ArrayList<>();
        for (List<TextEdit> g : groups) {
            for (TextEdit e : g) {
                if (e != null && e.start >= 0 && e.end >= e.start
                        && (!e.text.isEmpty() || e.end > e.start)) {
                    all.add(e);
                }
            }
        }
        all.sort(Comparator.comparingInt((TextEdit e) -> e.start).thenComparingInt(e -> e.end));
        List<TextEdit> out = new ArrayList<>();
        for (TextEdit e : all) {
            if (out.isEmpty()) {
                out.add(e);
                continue;
            }
            TextEdit last = out.get(out.size() - 1);
            if (e.start == last.start && e.end == last.end) {
                out.set(out.size() - 1, new TextEdit(e.start, e.end, last.text + e.text));
            } else if (e.start >= last.end) {
                out.add(e);
            } else if (e.text.isEmpty() && last.text.isEmpty()) {
                // 两个纯删除编辑重叠：合并为一个大删除
                out.set(out.size() - 1, new TextEdit(last.start, Math.max(last.end, e.end), ""));
            }
            // 其它重叠：保守跳过
        }
        return out;
    }

    /** 从后往前应用文档级编辑（测试与调试用）。 */
    public static String applyTextEdits(String text, List<TextEdit> edits) {
        String out = text;
        for (int i = edits.size() - 1; i >= 0; i--) {
            TextEdit e = edits.get(i);
            if (e.start >= 0 && e.end <= out.length() && e.start <= e.end) {
                out = out.substring(0, e.start) + e.text + out.substring(e.end);
            }
        }
        return out;
    }

    /**
     * 把「要连按好几次 Ctrl+S 才干净」的文档，在<b>同一次保存内</b>迭代到不动点。
     *
     * <p>原因：格式修复删掉一批符号后文本结构变了，下一轮才能看到新的缺逗号 /
     * 多余闭合符；只算一轮会留下半修好的 JSON。内联模式每轮都基于当前文本
     * 重新计算区域（offset 会漂移），并用 seen 检测振荡避免死循环。
     */
    /* ---------------- 规则五：保存时自动对齐 JSON 缩进（v1.7.0） ---------------- */

    private static final class PrettyCtx {
        final String text;
        final List<Tok> toks;
        int i;
        final String unit;
        final String eol;

        PrettyCtx(String text, List<Tok> toks, String unit, String eol) {
            this.text = text;
            this.toks = toks;
            this.unit = unit;
            this.eol = eol;
        }
    }

    private static String prettyIndent(int level, String unit) {
        return unit.repeat(Math.min(level, 64));
    }

    /** 渲染一个 JSON 值并做严格结构校验；任何歧义返回 null，调用方整块放弃美化。 */
    private static String prettyValue(PrettyCtx c, int level) {
        if (c.i >= c.toks.size() || level > 64) return null;
        Tok t = c.toks.get(c.i);
        if (t.kind == 'v') {
            c.i++;
            return c.text.substring(t.start, t.end);
        }
        if (t.kind == '{') return prettyObject(c, level);
        if (t.kind == '[') return prettyArray(c, level);
        return null;
    }

    private static String prettyObject(PrettyCtx c, int level) {
        c.i++; // '{'
        if (c.i < c.toks.size() && c.toks.get(c.i).kind == '}') {
            c.i++;
            return "{}";
        }
        List<String> lines = new ArrayList<>();
        for (;;) {
            Tok key = c.i < c.toks.size() ? c.toks.get(c.i) : null;
            if (key == null || key.kind != 'v' || c.text.charAt(key.start) != '"') return null;
            c.i++;
            Tok colon = c.i < c.toks.size() ? c.toks.get(c.i) : null;
            if (colon == null || colon.kind != ':') return null;
            c.i++;
            String val = prettyValue(c, level + 1);
            if (val == null) return null;
            lines.add(prettyIndent(level + 1, c.unit)
                    + c.text.substring(key.start, key.end) + ": " + val);
            Tok sep = c.i < c.toks.size() ? c.toks.get(c.i) : null;
            if (sep == null) return null;
            if (sep.kind == ',') { c.i++; continue; }
            if (sep.kind == '}') { c.i++; break; }
            return null;
        }
        return "{" + c.eol + String.join("," + c.eol, lines) + c.eol
                + prettyIndent(level, c.unit) + "}";
    }

    private static String prettyArray(PrettyCtx c, int level) {
        c.i++; // '['
        if (c.i < c.toks.size() && c.toks.get(c.i).kind == ']') {
            c.i++;
            return "[]";
        }
        List<String> lines = new ArrayList<>();
        for (;;) {
            String val = prettyValue(c, level + 1);
            if (val == null) return null;
            lines.add(prettyIndent(level + 1, c.unit) + val);
            Tok sep = c.i < c.toks.size() ? c.toks.get(c.i) : null;
            if (sep == null) return null;
            if (sep.kind == ',') { c.i++; continue; }
            if (sep.kind == ']') { c.i++; break; }
            return null;
        }
        return "[" + c.eol + String.join("," + c.eol, lines) + c.eol
                + prettyIndent(level, c.unit) + "]";
    }

    /**
     * 计算缩进美化的替换编辑（基于原文档坐标、升序、互不重叠）。
     * 只在收敛后的合法 JSON 上生效；遇到 jsonc 注释、垃圾括号或结构歧义整块跳过。
     * 字符串值原样搬运，空对象/空数组保持一行，换行风格跟随原文（CRLF / LF）。
     */
    public static List<TextEdit> prettyPrintJson(String text, List<JsonRegion> regions,
                                                 int indentSize) {
        List<TextEdit> edits = new ArrayList<>();
        if (text == null || text.isEmpty()) return edits;
        int size = Math.max(1, Math.min(8, indentSize));
        String unit = " ".repeat(size);
        String eol = text.contains("\r\n") ? "\r\n" : "\n";
        List<JsonRegion> list = regions == null
                ? List.of(new JsonRegion(0, text.length(), "bare")) : regions;
        for (JsonRegion r : list) {
            if (r.end <= r.start) continue;
            int start = r.start;
            if (start < text.length() && text.charAt(start) == '\uFEFF') start++;
            if (start >= r.end) continue;
            List<Tok> toks = tokenizeJson(text, start, r.end);
            if (toks.isEmpty()) continue;
            boolean junk = false;
            for (Tok t : toks) if (t.kind == 'j') { junk = true; break; }
            if (junk) continue;
            char first = toks.get(0).kind;
            if (first != '{' && first != '[') continue;
            int end = toks.get(toks.size() - 1).end;
            if (end <= start) continue;
            String core = text.substring(start, end);
            StringBuilder joined = new StringBuilder();
            for (Tok t : toks) joined.append(text, t.start, t.end);
            if (!stripWs(core).equals(stripWs(joined.toString()))) continue; // 注释 / 漏扫
            PrettyCtx c = new PrettyCtx(text, toks, unit, eol);
            String rendered = prettyValue(c, 0);
            if (rendered == null || c.i != toks.size()) continue;
            if (rendered.equals(core)) continue;
            edits.add(new TextEdit(start, end, rendered));
        }
        return edits;
    }

    private static String stripWs(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isWhitespace(s.charAt(i))) b.append(s.charAt(i));
        }
        return b.toString();
    }

    /** 兼容 v1.6.5 签名：默认关闭缩进美化。 */
    public static String convergeSaveText(String text, boolean wholeFile,
                                          boolean allowBare, boolean trimBlankLines,
                                          boolean formatEnabled, boolean commas,
                                          boolean brackets, boolean removeExtra,
                                          boolean removeEmptyValues) {
        return convergeSaveText(text, wholeFile, allowBare, trimBlankLines, formatEnabled,
                commas, brackets, removeExtra, removeEmptyValues, false, 2);
    }

    public static String convergeSaveText(String text, boolean wholeFile,
                                          boolean allowBare, boolean trimBlankLines,
                                          boolean formatEnabled, boolean commas,
                                          boolean brackets, boolean removeExtra,
                                          boolean removeEmptyValues,
                                          boolean prettyPrint, int indentSize) {
        String cur = text;
        Set<String> seen = new LinkedHashSet<>();
        seen.add(text);
        for (int round = 0; round < 12; round++) {
            List<JsonRegion> regions = wholeFile
                    ? null : findJsonRegions(cur, allowBare);
            List<TextEdit> fmt = formatEnabled
                    ? jsonFormatFixes(cur, regions, commas, brackets,
                            removeExtra, removeEmptyValues)
                    : new ArrayList<>();
            List<TextEdit> blanks = new ArrayList<>();
            if (trimBlankLines) {
                for (DeleteRange d : jsonBlankLineEdits(cur, regions, fmt)) {
                    blanks.add(new TextEdit(d.start, d.end, ""));
                }
            }
            String next = applyTextEdits(cur, mergeTextEdits(List.of(fmt, blanks)));
            if (next.equals(cur) || !seen.add(next)) break; // 收敛或振荡
            cur = next;
        }
        // 缩进美化放在收敛之后：先修到合法，再统一排版；排版结果是合法 JSON，
        // 下次保存 converge 与 pretty 都是零编辑（幂等）。
        if (prettyPrint) {
            List<JsonRegion> prettyRegions = wholeFile
                    ? null : findJsonRegions(cur, allowBare);
            cur = applyTextEdits(cur, prettyPrintJson(cur, prettyRegions, indentSize));
        }
        return cur;
    }

    /**
     * 生成真正提交给编辑器的一组编辑（基于<b>原文档</b>坐标、互不重叠）。
     * 一轮就收敛时直接返回精细编辑（行为不变）；需要多轮时用「最小单区间替换」
     * 一次提交，保证按一次 Ctrl+S 就是最终结果。
     */
    public static List<TextEdit> convergedSaveEdits(String text, String finalText,
                                                     List<TextEdit> firstEdits) {
        if (finalText.equals(text)) return new ArrayList<>();
        if (finalText.equals(applyTextEdits(text, firstEdits))) return firstEdits;
        int max = Math.min(text.length(), finalText.length());
        int p = 0;
        while (p < max && text.charAt(p) == finalText.charAt(p)) p++;
        int s = 0;
        while (s < max - p && text.charAt(text.length() - 1 - s)
                == finalText.charAt(finalText.length() - 1 - s)) s++;
        List<TextEdit> out = new ArrayList<>();
        out.add(new TextEdit(p, text.length() - s,
                finalText.substring(p, finalText.length() - s)));
        return out;
    }

    /**
     * 一次待执行的修补计划。recheck 用捕获时的上下文重算规则，
     * 保证幂等：文档若已被别的编辑改过，重算会返回 null。
     */
    public static final class Plan {
        public final int line;
        public final String lineText;
        public final Supplier<Fix> recheck;

        public Plan(int line, String lineText, Supplier<Fix> recheck) {
            this.line = line;
            this.lineText = lineText;
            this.recheck = recheck;
        }
    }
}

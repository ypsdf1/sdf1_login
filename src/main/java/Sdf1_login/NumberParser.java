package Sdf1_login;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通用数字解析器（第68批，2026-11-03）。
 *
 * 支持非标准数字写法，不要求用户必须输入纯数字。
 * 解析顺序：
 *   1. 纯阿拉伯数字（含前后空格/引号）
 *   2. 英文数字词（one/two/.../ninety, 支持 twenty one / twenty-one 连写）
 *   3. 中文数字（一-九/十百千万/壹贰叁.../零〇/两）
 *   4. 混合写法（英文词 + 中文单位，如 "One hundred"）
 *
 * 自动剥离常见量词后缀：个/只/条/块/把/张/根/片/粒/颗/株/棵/座/间/枚/份/套/组/批/次/回/遍/趟/顿/餐/杯/瓶/罐/盒/包/袋/桶/筐/篓/篮/壶/瓶/壶
 *
 * 失败时返回 -1（不抛异常），调用方可静默跳过。
 */
public class NumberParser {

    /** 常见量词后缀（自动剥离） */
    private static final String QUANTIFIER_REGEX =
            "(个|只|条|块|把|张|根|片|粒|颗|株|棵|座|间|枚|份|套|组|批|次|回|遍|趟|顿|餐|杯|瓶|罐|盒|包|袋|桶|筐|篓|篮|壶)$";

    /** 英文数字词表 */
    private static final String[] EN_WORDS = {
            "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
            "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen",
            "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety",
            "hundred", "thousand", "million"
    };

    /** 英文数字词正则（用于匹配替换） */
    private static final Pattern EN_WORD_PATTERN;
    static {
        StringBuilder alt = new StringBuilder();
        for (String w : EN_WORDS) {
            if (alt.length() > 0) alt.append("|");
            alt.append(w);
        }
        // \b 边界 + 词 + (可选连字符/空格 + 另一个词)
        EN_WORD_PATTERN = Pattern.compile(
                "(?i)\\b(" + alt + ")(?:[\\s-]+(" + alt + "))?\\b");
    }

    /** 中文数字映射 */
    private static final Map<Character, Long> CN_DIGITS = new HashMap<>();
    static {
        CN_DIGITS.put('零', 0L); CN_DIGITS.put('〇', 0L);
        CN_DIGITS.put('一', 1L); CN_DIGITS.put('壹', 1L);
        CN_DIGITS.put('二', 2L); CN_DIGITS.put('贰', 2L); CN_DIGITS.put('两', 2L);
        CN_DIGITS.put('三', 3L); CN_DIGITS.put('叁', 3L);
        CN_DIGITS.put('四', 4L); CN_DIGITS.put('肆', 4L);
        CN_DIGITS.put('五', 5L); CN_DIGITS.put('伍', 5L);
        CN_DIGITS.put('六', 6L); CN_DIGITS.put('陆', 6L);
        CN_DIGITS.put('七', 7L); CN_DIGITS.put('柒', 7L);
        CN_DIGITS.put('八', 8L); CN_DIGITS.put('捌', 8L);
        CN_DIGITS.put('九', 9L); CN_DIGITS.put('玖', 9L);
    }

    /**
     * 解析数字字符串为 int。
     * 支持：纯数字、英文数字词、中文数字、混合写法、带量词后缀。
     *
     * @param raw 用户输入的原始字符串
     * @return 解析后的整数值；无法解析返回 -1
     */
    public static int parse(String raw) {
        if (raw == null) return -1;
        String s = raw.trim();
        if (s.isEmpty()) return -1;

        // 去除 JSON 字符串引号（如 "128" → 128）
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1).trim();
        }

        // 剥离量词后缀
        s = stripQuantifier(s);

        // 1. 纯阿拉伯数字
        if (s.matches("\\d+")) {
            return safeParseInt(s);
        }

        // 2. 英文数字词
        int enResult = tryParseEnglish(s);
        if (enResult >= 0) return enResult;

        // 3. 中文数字
        int cnResult = tryParseChinese(s);
        if (cnResult >= 0) return cnResult;

        // 4. 英文词 + 中文数字混合（如 "One hundred 一百"）
        //    先替换英文词为数字，再尝试中文解析
        String mixed = normalizeEnglish(s);
        if (!mixed.equals(s)) {
            int mixedResult = tryParseChinese(mixed);
            if (mixedResult >= 0) return mixedResult;
            // 替换后可能是纯数字
            if (mixed.matches("\\d+")) {
                return safeParseInt(mixed);
            }
        }

        return -1;
    }

    /** 剥离量词后缀 */
    private static String stripQuantifier(String s) {
        return s.replaceAll(QUANTIFIER_REGEX, "").trim();
    }

    /** 尝试解析英文数字词 */
    private static int tryParseEnglish(String s) {
        String normalized = normalizeEnglish(s);
        if (!normalized.equals(s) && normalized.matches("\\d+")) {
            return safeParseInt(normalized);
        }
        return -1;
    }

    /**
     * 英文数字词 → 阿拉伯数字。
     * 只处理整串都是英文数字词的情况（中间允许空格/连字符），
     * 否则原样返回（不污染混合内容）。
     *
     * 标准算法：小值累加到 cur，大单位（hundred/thousand/million）把 cur 固化到 total 并重置。
     *   one hundred → 100 | one hundred twenty → 120 | two thousand → 2000
     *   twenty one → 21 | twenty-one → 21 | one million → 1000000
     *
     * 限制：同一大单位最多出现一次（two hundred thousand 不支持，返回原串）。
     */
    private static String normalizeEnglish(String s) {
        String t = s.trim().toLowerCase(java.util.Locale.ROOT);
        if (t.isEmpty()) return s;

        String[] words = t.split("[\\s-]+");
        // 整串每个词都必须是英文数字词，否则原样返回
        for (String w : words) {
            if (enWordValue(w) < 0) return s;
        }

        long total = 0;
        long cur = 0;
        int hundredCount = 0, thousandCount = 0, millionCount = 0;

        for (String w : words) {
            long v = enWordValue(w);
            if (v == 100) {
                if (cur == 0) cur = 1;
                cur *= 100;
                hundredCount++;
            } else if (v == 1000) {
                if (cur == 0) cur = 1;
                cur *= 1000;
                thousandCount++;
            } else if (v == 1000000) {
                if (cur == 0) cur = 1;
                cur *= 1000000;
                millionCount++;
            } else {
                cur += v;
            }
        }
        total = cur; // 单位词固化后 cur 就是最终值（小单位只出现一次时）

        // 大单位重复出现 → 不支持（如 two hundred thousand）
        if (hundredCount + thousandCount + millionCount > 1) return s;

        return String.valueOf(total);
    }

    /** 英文词备选（动态构建的正则片段） */
    private static final String EN_WORD_ALT =
            "zero|one|two|three|four|five|six|seven|eight|nine|ten"
            + "|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen"
            + "|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety"
            + "|hundred|thousand|million";

    /** 英文数字词值 */
    private static long enWordValue(String w) {
        switch (w.toLowerCase(java.util.Locale.ROOT)) {
            case "zero": return 0;
            case "one": return 1;
            case "two": return 2;
            case "three": return 3;
            case "four": return 4;
            case "five": return 5;
            case "six": return 6;
            case "seven": return 7;
            case "eight": return 8;
            case "nine": return 9;
            case "ten": return 10;
            case "eleven": return 11;
            case "twelve": return 12;
            case "thirteen": return 13;
            case "fourteen": return 14;
            case "fifteen": return 15;
            case "sixteen": return 16;
            case "seventeen": return 17;
            case "eighteen": return 18;
            case "nineteen": return 19;
            case "twenty": return 20;
            case "thirty": return 30;
            case "forty": return 40;
            case "fifty": return 50;
            case "sixty": return 60;
            case "seventy": return 70;
            case "eighty": return 80;
            case "ninety": return 90;
            case "hundred": return 100;
            case "thousand": return 1000;
            case "million": return 1000000;
            default: return -1;   // 非数字词 → -1（不是 0！0 只属于 "zero"）
        }
    }

    /** 尝试解析中文数字（先归一化大写单位：拾→十 佰→百 仟→千 萬→万 億→亿） */
    private static int tryParseChinese(String s) {
        // 提取中文数字部分（去掉英文和标点）
        StringBuilder cn = new StringBuilder();
        for (char ch : s.toCharArray()) {
            if (CN_DIGITS.containsKey(ch) || isUnitChar(ch)) {
                cn.append(normalizeUnit(ch));
            }
        }
        if (cn.length() == 0) return -1;

        String cnStr = cn.toString().trim();
        if (cnStr.isEmpty()) return -1;

        return parseChineseNumber(cnStr);
    }

    private static boolean isUnitChar(char ch) {
        return ch == '十' || ch == '百' || ch == '千' || ch == '万' || ch == '亿'
                || ch == '拾' || ch == '佰' || ch == '仟' || ch == '萬' || ch == '億';
    }

    /** 大写位权字符 → 小写 */
    private static char normalizeUnit(char ch) {
        switch (ch) {
            case '拾': return '十';
            case '佰': return '百';
            case '仟': return '千';
            case '萬': return '万';
            case '億': return '亿';
            default: return ch;
        }
    }

    /**
     * 解析中文数字字符串。
     * 支持：十/百/千/万/亿 位权，壹贰叁...大写，两=2，零〇=0。
     * 算法：逐位扫描，遇到位权字符（十百千万亿）时累加到 section。
     */
    private static int parseChineseNumber(String s) {
        long section = 0;      // 当前段（万以下）
        long total = 0;        // 总计（万以上）
        long num = 0;          // 当前累积的数字
        boolean hasNum = false;

        for (char ch : s.toCharArray()) {
            if (ch == ' ') continue;

            if (CN_DIGITS.containsKey(ch)) {
                num = CN_DIGITS.get(ch);
                hasNum = true;
            } else if (ch == '十') {
                if (!hasNum) num = 1;
                section += num * 10;
                hasNum = false;
                num = 0;
            } else if (ch == '百') {
                if (!hasNum) num = 1;
                section += num * 100;
                hasNum = false;
                num = 0;
            } else if (ch == '千') {
                if (!hasNum) num = 1;
                section += num * 1000;
                hasNum = false;
                num = 0;
            } else if (ch == '万') {
                if (!hasNum) num = 1;
                total = (total + section + num) * 10000;
                section = 0;
                hasNum = false;
                num = 0;
            } else if (ch == '亿') {
                if (!hasNum) num = 1;
                total = (total + section + num) * 100000000L;
                section = 0;
                hasNum = false;
                num = 0;
            }
            // 其它字符忽略
        }

        long result = total + section + (hasNum ? num : 0);
        // 检查溢出
        if (result < 0 || result > Integer.MAX_VALUE) return -1;
        return (int) result;
    }

    /** 安全 parseInt */
    private static int safeParseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}

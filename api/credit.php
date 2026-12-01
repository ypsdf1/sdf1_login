<?php
// ★ 信誉积分API - 用户上报 / 管理员审批 / 查询积分
// ★ Version: 2026-10-28
ob_start();
if (function_exists('opcache_invalidate')) { @opcache_invalidate(__FILE__); }
while (ob_get_level() > 0) ob_end_clean();
ob_start();

$coreFile = __DIR__ . '/../core.php';
if (!file_exists($coreFile)) {
    while (ob_get_level() > 0) ob_end_clean();
    header('Content-Type: application/json; charset=utf-8');
    http_response_code(500);
    echo json_encode(['success' => false, 'message' => 'core.php not found'], JSON_UNESCAPED_UNICODE);
    exit;
}
set_error_handler(function($errno, $errstr, $errfile, $errline) {
    @error_log("[credit.php PRE-LOAD] $errstr in $errfile on line $errline");
    return true;
});
// ★ 第65批：未捕获异常（如 DB 连接断开、SQL 执行失败抛出的 Exception）
//   默认会被 PHP 顶层处理器输出成 HTML 错误页，污染 JSON 响应导致前端崩溃。
//   这里把所有未捕获异常兜底转为 JSON，保证 API 任何路径都返回合法 JSON。
set_exception_handler(function($ex) {
    @error_log('[credit.php UNCAUGHT] ' . $ex->getMessage()
        . ' @ ' . $ex->getFile() . ':' . $ex->getLine());
    while (ob_get_level() > 0) ob_end_clean();
    header('Content-Type: application/json; charset=utf-8');
    http_response_code(500);
    echo json_encode([
        'success' => false,
        'message' => '服务器内部错误: ' . $ex->getMessage(),
    ], JSON_UNESCAPED_UNICODE | JSON_INVALID_UTF8_SUBSTITUTE);
    exit;
});
require_once $coreFile;

$action = $_GET['action'] ?? '';
$db = getDB();

// ====== 跨方言幂等加列 ======
// MySQL 无 PRAGMA，老逻辑靠 PRAGMA table_info 预检在 db_mode=mysql 下恒失效
// （$cols 为空 → in_array 永远 false → 每次 sync 都裸跑 ALTER → duplicate column 500）。
// 这里用「试 SHOW COLUMNS（MySQL）/ 否则 PRAGMA table_info（SQLite）」双路预检，
// 列已存在直接返回 true 跳过，不存在才真正 ALTER。彻底根治重复加列。
function creditColumnExists($db, $table, $col) {
    // MySQL：SHOW COLUMNS FROM <table> LIKE '<col>'（命中即列在）
    try {
        $r = $db->query("SHOW COLUMNS FROM `" . $table . "` LIKE '" . $col . "'");
        if ($r !== false && $r !== null) {
            $row = $r->fetchArray();
            if (is_array($row) && count($row) > 0) return true;
            // MySQL 侧：SHOW 能执行但 0 行 → 列不在（SQLite 下 fetchArray 也是 []，但 SQLite 根本不认 SHOW，会走到 catch）
            return false;
        }
    } catch (\Throwable $e) {
        // SQLite 不认 SHOW COLUMNS → 落 PRAGMA 分支
    }
    // SQLite：PRAGMA table_info
    try {
        $ci = $db->query("PRAGMA table_info(" . $table . ")");
        while ($c = $ci->fetchArray(SQLITE3_ASSOC)) {
            if ($c['name'] === $col) return true;
        }
        return false;
    } catch (\Throwable $e) {
        return false;
    }
}
function creditAddColumnIfAbsent($db, $table, $col, $defn) {
    if (creditColumnExists($db, $table, $col)) return true;   // 已在 → 幂等跳过
    try {
        $db->exec("ALTER TABLE " . $table . " ADD COLUMN " . $col . " " . $defn);
    } catch (\Throwable $e) {
        // 并发场景列恰好被加 → duplicate 属正常，忽略；其他记日志
        if (stripos($e->getMessage(), 'duplicate') === false) {
            @error_log("[credit] 加列 $table.$col 异常: " . $e->getMessage());
        }
    }
    return true;
}

function ensureCreditTables($db) {
    $db->exec("CREATE TABLE IF NOT EXISTS credit_records (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        target_player TEXT NOT NULL,
        reporter_player TEXT NOT NULL,
        type TEXT NOT NULL,
        content TEXT DEFAULT '',
        status TEXT DEFAULT 'pending',
        score_change REAL DEFAULT 0,
        created_at INTEGER DEFAULT 0,
        approved_at INTEGER DEFAULT 0,
        approve_reason TEXT DEFAULT '',
        source TEXT DEFAULT 'web'
    )");
    $db->exec("CREATE TABLE IF NOT EXISTS credit_rules (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        rule_name TEXT NOT NULL UNIQUE,
        min_score INTEGER DEFAULT 0,
        max_score INTEGER DEFAULT 0,
        restriction_type TEXT DEFAULT '',
        restriction_duration INTEGER DEFAULT 0,
        enabled INTEGER DEFAULT 0,
        description TEXT DEFAULT '',
        limit_amount REAL DEFAULT 0,
        multiplier REAL DEFAULT 0,
        amount REAL DEFAULT 0
    )");
    // ★ 第63/64批：已有表扩展新列 —— 幂等加列（MySQL/SQLite 都先查列在不在，在就跳过，根治 duplicate 500）
    creditAddColumnIfAbsent($db, 'credit_rules', 'limit_amount', 'REAL DEFAULT 0');
    creditAddColumnIfAbsent($db, 'credit_rules', 'multiplier', 'REAL DEFAULT 0');
    creditAddColumnIfAbsent($db, 'credit_rules', 'amount', 'REAL DEFAULT 0');
    // users 表加 credit_score 列（跨方言幂等：列已存在则跳过，绝不重复 ALTER）
    creditAddColumnIfAbsent($db, 'users', 'credit_score', 'REAL DEFAULT 100');
    // ★ 第98批（2026-11-08，#402）：镜像列类型一次性修复
    //   生产 MySQL 的 users.credit_score 是整型（initTables 历史 DDL 建表产物，
    //   实测 caoyuanjava 为 bigint(20)）→ Java 推送的 99.30 被 MySQL 截断成 99，
    //   面板镜像永远显示不出小数。这里直连 java 侧连接，列类型是整型则 MODIFY 成 DOUBLE。
    //   每 worker 进程只查一次（static 守卫）；MySQL 重复 MODIFY 无害，SQLite 侧
    //   REAL/DOUBLE 仿射本就存小数，MODIFY 语法不支持时静默跳过（不影响主流程）。
    static $creditScoreTypeChecked = false;
    if (!$creditScoreTypeChecked) {
        $creditScoreTypeChecked = true;
        try {
            $javaDb = getDB('java');
            $ci2 = $javaDb->query("PRAGMA table_info(users)");
            $t = null;
            while ($c = $ci2->fetchArray(SQLITE3_ASSOC)) {
                if ($c['name'] === 'credit_score') $t = (string)$c['type'];
            }
            if ($t !== null && preg_match('/int/i', $t)) {
                $javaDb->exec("ALTER TABLE users MODIFY COLUMN credit_score DOUBLE DEFAULT 100");
                @error_log('[credit.php] users.credit_score 整型→DOUBLE 迁移执行（原类型 ' . $t . '）');
            }
        } catch (\Throwable $e) {
            @error_log('[credit.php] credit_score 列类型迁移失败: ' . $e->getMessage());
        }
    }
    // ★ 第98批（2026-11-08，#403）：credit_records 建表时没有任何索引，
    //   my_records / approved_list / pending_list / sync_push 去重检查全是全表扫描。
    //   补 3 个索引（MySQL 侧 IF NOT EXISTS 由 core.php 适配层摘除+吞 1061，
    //   与全仓既有 27 处 CREATE INDEX 同款）；static 守卫让每 worker 只尝试一次。
    static $creditIndexesChecked = false;
    if (!$creditIndexesChecked) {
        $creditIndexesChecked = true;
        try {
            $db->exec("CREATE INDEX IF NOT EXISTS idx_credit_records_target ON credit_records(target_player)");
            $db->exec("CREATE INDEX IF NOT EXISTS idx_credit_records_reporter ON credit_records(reporter_player)");
            $db->exec("CREATE INDEX IF NOT EXISTS idx_credit_records_created ON credit_records(created_at)");
        } catch (\Throwable $e) {
            @error_log('[credit.php] credit_records 建索引失败: ' . $e->getMessage());
        }
    }
    // ★ 第63批：6条内置规则，默认全部禁用
    $db->exec("INSERT OR IGNORE INTO credit_rules (rule_name, min_score, max_score, restriction_type, restriction_duration, enabled, description, limit_amount, multiplier) VALUES ('债券交易限额5000', 60, 0, 'bond_trade_limit', 0, 0, '低于60分时债券每小时交易限额5000元(买入/卖出全算)', 5000, 0)");
    $db->exec("INSERT OR IGNORE INTO credit_rules (rule_name, min_score, max_score, restriction_type, restriction_duration, enabled, description, limit_amount, multiplier) VALUES ('禁止群系传送', 20, 0, 'block_biome_tp', 0, 0, '低于20分时禁止使用群系传送', 0, 0)");
    $db->exec("INSERT OR IGNORE INTO credit_rules (rule_name, min_score, max_score, restriction_type, restriction_duration, enabled, description, limit_amount, multiplier) VALUES ('二手商店低信誉警示', 0, 0, 'shop_low_warning', 0, 0, '低于0分时二手商店商品标记为低信誉卖家，提示买家谨慎购买', 0, 0)");
    $db->exec("INSERT OR IGNORE INTO credit_rules (rule_name, min_score, max_score, restriction_type, restriction_duration, enabled, description, limit_amount, multiplier) VALUES ('禁止CDK+债券限额1000', -10, 0, 'block_cdk_and_bond', 0, 0, '低于-10分时禁止使用CDK兑换码，债券每小时交易限额1000元(买入/卖出全算)', 1000, 0)");
    $db->exec("INSERT OR IGNORE INTO credit_rules (rule_name, min_score, max_score, restriction_type, restriction_duration, enabled, description, limit_amount, multiplier) VALUES ('债券交易额1.2倍', 0, 80, 'bond_trade_bonus', 0, 0, '高于80分时债券每小时交易额1.2倍(接入债券出售限额)', 0, 1.2)");
    $db->exec("INSERT OR IGNORE INTO credit_rules (rule_name, min_score, max_score, restriction_type, restriction_duration, enabled, description, limit_amount, multiplier) VALUES ('二手商店高信誉推荐', 0, 100, 'shop_high_recommend', 0, 0, '高于100分时二手商店商品标记为信誉极好卖家，可以放心购买', 0, 0)");
    // ★ 第64批：新规则7 — 每日登录自动恢复积分（默认启用，amount=0.1）
    $db->exec("INSERT OR IGNORE INTO credit_rules (rule_name, min_score, max_score, restriction_type, restriction_duration, enabled, description, limit_amount, multiplier, amount) VALUES ('每日登录恢复0.1分', 0, 0, 'login_restore', 0, 1, '每日登录自动恢复信誉积分(默认0.1分，可配置)', 0, 0, 0.1)");
    // ★ 第64批：新规则8 — 聊天违规扣分（默认禁用，amount=0.5）
    $db->exec("INSERT OR IGNORE INTO credit_rules (rule_name, min_score, max_score, restriction_type, restriction_duration, enabled, description, limit_amount, multiplier, amount) VALUES ('聊天违规扣0.5分', 0, 0, 'chat_penalty', 0, 0, '发送脏话或违规链接扣除信誉积分(默认0.5分，可配置)', 0, 0, 0.5)");
    // ★ 第63批：清理旧规则
    $db->exec("DELETE FROM credit_rules WHERE rule_name IN ('禁止交易', '禁止PVP', '禁止传送')");
}

ensureCreditTables($db);

// ★ 第66批修复（#347b）：一次性数据修复
//   sync_push 无条件 /1000 导致部分记录 created_at 被折成 ~170万秒（1970年）
//   坏数据特征：1000000 ≤ created_at < 999999999（远小于正常秒值17亿）
//   修复：此范围的值 ×1000 还原为正确秒值
//   幂等：修复后值变为 ~17亿，不再落入此范围，重复执行无副作用
try {
    $fixStmt = $db->prepare("UPDATE credit_records SET created_at = created_at * 1000 WHERE created_at >= 1000000 AND created_at < 999999999");
    $fixStmt->execute();
    $fixCount = $db->changes();
    if ($fixCount > 0) {
        @error_log('[credit.php] 一次性修复: ' . $fixCount . ' 条记录的 created_at 从坏值(秒/1000)还原为正确秒值');
    }
    $fixStmt2 = $db->prepare("UPDATE credit_records SET approved_at = approved_at * 1000 WHERE approved_at >= 1000000 AND approved_at < 999999999");
    $fixStmt2->execute();
    $fixCount2 = $db->changes();
    if ($fixCount2 > 0) {
        @error_log('[credit.php] 一次性修复: ' . $fixCount2 . ' 条记录的 approved_at 从坏值(秒/1000)还原为正确秒值');
    }
} catch (Exception $e) {
    @error_log('[credit.php] 一次性修复失败(忽略): ' . $e->getMessage());
}

/** 玩家端 token 校验，返回玩家名 */
function creditRequirePlayer() {
    $token = getParam('token', '');
    if (empty($token)) {
        error('未登录', 401);
    }
    $info = validateTokenSilent($token);
    if (!$info || empty($info['player'])) {
        error('Token 无效或已过期', 401);
    }
    return $info['player'];
}

/** 管理端 session 校验 */
function creditRequireAdmin() {
    if (session_status() === PHP_SESSION_NONE) session_start();
    // ★ 与 core.php requireAdminSession() 保持一致：admin_auth
    if (empty($_SESSION['admin_auth']) || !$_SESSION['admin_auth']) {
        error('需要管理员权限', 401);
    }
}

/**
 * ★ 第66批修复（#346）：时间戳归一化
 *   Java 推送的历史记录 created_at/approved_at 存的是毫秒（System.currentTimeMillis）
 *   前端统一按 `new Date(ts * 1000)` 渲染（秒语义）
 *   → 大于 9999999999 的数值判定为毫秒，除以 1000 折成秒
 *   对新记录（已是秒）无影响，对旧记录（毫秒）自动修复
 */
function creditNormalizeTimestamps($records) {
    if (!is_array($records)) return $records;
    foreach ($records as &$r) {
        if (isset($r['created_at']) && $r['created_at'] > 9999999999) {
            $r['created_at'] = (int)($r['created_at'] / 1000);
        }
        if (isset($r['approved_at']) && $r['approved_at'] > 9999999999) {
            $r['approved_at'] = (int)($r['approved_at'] / 1000);
        }
    }
    unset($r);
    return $records;
}

/**
 * ★ 第58批续29-问题2：审批/调整积分后通知 Java 立即拉取信誉积分数据
 *   写入 sync_requests 标记，Java 的 doActiveSyncBatch 检测到后会执行 pullCreditFromPhp
 */
function creditNotifyJavaSync($db, $playerName) {
    if ($playerName === '' || $playerName === null) return;
    try {
        $db->exec("CREATE TABLE IF NOT EXISTS sync_requests (player_name TEXT PRIMARY KEY, created_at INTEGER NOT NULL)");
        $stmt = $db->prepare("INSERT OR REPLACE INTO sync_requests (player_name, created_at) VALUES (:player, :time)");
        $stmt->bindValue(':player', 'credit_sync_' . $playerName, SQLITE3_TEXT);
        $stmt->bindValue(':time', time(), SQLITE3_INTEGER);
        $stmt->execute();
    } catch (Exception $e) {
        @error_log('[credit.php] sync_requests写入失败: ' . $e->getMessage());
    }
}

/**
 * ★ 第98批（2026-11-08，#401/#402）：积分基准 = java 侧 users.credit_score 镜像
 *
 * 旧版按 web 侧 credit_records 去重 SUM 聚合（100 + SUM），实测两个致命问题：
 *   ① 数据错：两侧 records 是增量同步（push LIMIT 200 / pull LIMIT 500），行集必然分叉；
 *      且 web 副本里同一事件存在多份（game/php 双 source、秒/毫秒双时间戳单位），
 *      按 6 列分组去重对「单位不同/来源不同」的重复行完全失效 → 重复计入
 *      （youpaishidifu 实测：28 行 approved SUM=143 → 面板 100+143=243，游戏里真实 99.30）。
 *   ② 慢：credit_records 无索引，GROUP BY 全表扫描。
 *
 * 权威口径：游戏内显示 = Java CreditManager.getScore() 直接读 users.credit_score 列
 *   （本镜像由 Java 每次积分变动防抖推送 + 周期推送覆盖，秒级收敛），
 *   面板直读该镜像 → 与游戏内显示恒一致；行缺失（新玩家尚未推送）回退默认 100。
 *
 * @param string $target 玩家名
 * @return array ['display' => 展示分(钳制0~1000), 'real' => 镜像真实分]
 */
function creditRealScore($db, $target) {
    // 路由说明：$db 是 SdfDbRouter，users 属 Java 组 → 语句自动落到 java 侧库
    $stmt = $db->prepare("SELECT credit_score FROM users WHERE player_name = ?");
    $stmt->bindValue(1, $target, SQLITE3_TEXT);
    $res = $stmt->execute();
    $real = 100.0;
    if ($row = $res->fetchArray(SQLITE3_ASSOC)) {
        if (isset($row['credit_score']) && is_numeric($row['credit_score'])) {
            $real = (float)$row['credit_score'];
        }
    }
    $display = $real;
    if ($display < 0) $display = 0;
    if ($display > 1000) $display = 1000;
    // ★ 第98批：镜像 double 带 Java 端浮点累加残差（如 99.29999999999998 = 99.3），
    //   面板按 2 位小数展示（与游戏内显示精度一致），JSON 不再吐长尾
    $display = round($display, 2);
    return ['display' => $display, 'real' => $real];
}

/** 管理员:admin_adjust_score 计算新分基准（调用方负责钳制 [0,1000]） */

switch ($action) {
    // ====== 用户端：上报好人好事 ======
    case 'submit_good':
        $player = creditRequirePlayer();
        $target = getParam('target', '');
        $content = getParam('content', '');
        if (!$target) error('缺少目标玩家名');
        $stmt = $db->prepare("INSERT INTO credit_records (target_player, reporter_player, type, content, created_at, source) VALUES (?, ?, 'good', ?, ?, 'web')");
        $stmt->bindValue(1, $target, SQLITE3_TEXT);
        $stmt->bindValue(2, $player, SQLITE3_TEXT);
        $stmt->bindValue(3, $content, SQLITE3_TEXT);
        $stmt->bindValue(4, time(), SQLITE3_INTEGER);
        $stmt->execute();
        // ★ 第96批（#399）：上报写入 credit_records 后写回 sync 队列，
        //   Java 端 doActiveSyncBatch 检测到 credit_sync_ 标记即 pullCreditFromPhp
        //   拉全量，游戏内审批面板才能实时看到新上报。防重复由 Java 端按键去重，
        //   不靠取消写队列（取消写队列会让 Java 端永远拉不到）。
        creditNotifyJavaSync($db, $target);
        creditNotifyJavaSync($db, $player);
        success(['id' => $db->lastInsertRowID()], '好人好事上报成功，等待管理员审批');
        break;

    // ====== 用户端：举报违规 ======
    case 'submit_bad':
        $player = creditRequirePlayer();
        $target = getParam('target', '');
        $content = getParam('content', '');
        if (!$target) error('缺少目标玩家名');
        $stmt = $db->prepare("INSERT INTO credit_records (target_player, reporter_player, type, content, created_at, source) VALUES (?, ?, 'bad', ?, ?, 'web')");
        $stmt->bindValue(1, $target, SQLITE3_TEXT);
        $stmt->bindValue(2, $player, SQLITE3_TEXT);
        $stmt->bindValue(3, $content, SQLITE3_TEXT);
        $stmt->bindValue(4, time(), SQLITE3_INTEGER);
        $stmt->execute();
        // ★ 第96批（#399）：同 submit_good，举报上报后写回 sync 队列，
        //   保证 Java 端能及时拉取新举报记录
        creditNotifyJavaSync($db, $target);
        creditNotifyJavaSync($db, $player);
        success(['id' => $db->lastInsertRowID()], '举报已提交，等待管理员审批');
        break;

    // ====== 用户端：查询自己的积分 ======
    case 'my_score':
        $player = creditRequirePlayer();
        // ★ 第95批：按真实积分展示（credit_records 聚合），非纯净镜像
        $score = creditRealScore($db, $player)['display'];
        success(['player' => $player, 'credit_score' => $score]);
        break;

    // ====== 用户端：查询他人积分 ======
    case 'user_score':
        $player = creditRequirePlayer();
        $target = getParam('target', '');
        if (!$target) error('缺少目标玩家名');
        // ★ 第95批：按真实积分展示（credit_records 聚合），非纯净镜像
        $score = creditRealScore($db, $target)['display'];
        success(['player' => $target, 'credit_score' => $score]);
        break;

    // ====== 用户端：查看自己的积分记录 ======
    case 'my_records':
        $player = creditRequirePlayer();
        $stmt = $db->prepare("SELECT * FROM credit_records WHERE target_player = ? ORDER BY (CASE WHEN created_at > 9999999999 THEN created_at / 1000 ELSE created_at END) DESC LIMIT 50");
        $stmt->bindValue(1, $player, SQLITE3_TEXT);
        $res = $stmt->execute();
        $records = [];
        while ($row = $res->fetchArray(SQLITE3_ASSOC)) $records[] = $row;
        success(['records' => creditNormalizeTimestamps($records)]);
        break;

    // ====== 用户端：查看自己提交的上报（我的上报） ======
    // ★ 第59批-问题3：查询自己作为 reporter_player 的记录
    case 'my_reports':
        $player = creditRequirePlayer();
        $stmt = $db->prepare("SELECT * FROM credit_records WHERE reporter_player = ? ORDER BY (CASE WHEN created_at > 9999999999 THEN created_at / 1000 ELSE created_at END) DESC LIMIT 50");
        $stmt->bindValue(1, $player, SQLITE3_TEXT);
        $res = $stmt->execute();
        $records = [];
        while ($row = $res->fetchArray(SQLITE3_ASSOC)) $records[] = $row;
        success(['records' => creditNormalizeTimestamps($records)]);
        break;

    // ====== 用户端：撤回自己提交的未批准/驳回的上报 ======
    // ★ 第59批-问题3：撤回未批准(pending)或已驳回(rejected)的上报
    //   联动Java端：写 sync_requests 标记，Java 端 pullCreditFromPhp 拉回后同步删除/标记
    case 'revoke':
        $player = creditRequirePlayer();
        $recordId = (int)getParam('id', 0);
        if ($recordId <= 0) error('缺少记录ID');

        // 验证：只能撤回自己提交的记录
        $stmt = $db->prepare("SELECT reporter_player, status FROM credit_records WHERE id = ?");
        $stmt->bindValue(1, $recordId, SQLITE3_INTEGER);
        $res = $stmt->execute();
        $row = $res->fetchArray(SQLITE3_ASSOC);
        if (!$row) error('记录不存在');
        if ($row['reporter_player'] !== $player) error('只能撤回自己提交的上报');

        // 只能撤回未批准(pending)或已驳回(rejected)的记录
        $status = $row['status'];
        if ($status === 'approved') error('已通过的上报不能撤回');

        // ★ 第59批-问题3：把 status 改为 'revoked'（不删除，保留审计痕迹）
        $stmt = $db->prepare("UPDATE credit_records SET status = 'revoked', approve_reason = '上报人自行撤回' WHERE id = ?");
        $stmt->bindValue(1, $recordId, SQLITE3_INTEGER);
        $stmt->execute();

        // ★ 联动Java端：写 sync_requests 标记，Java 端 pullCreditFromPhp 拉回后同步标记 revoked
        creditNotifyJavaSync($db, $row['target_player'] ?? '');
        // 也通知上报人自己（确保 Java 端也更新）
        creditNotifyJavaSync($db, $player);

        success(['id' => $recordId], '上报已撤回');
        break;

    // ====== 管理员：查看待审批列表 ======
    case 'pending_list':
        creditRequireAdmin();
        // ★ 第66批修复（#348）：SQL层归一化排序
        //   数据库里混着毫秒(Java推的)和秒(PHP上报的)，ORDER BY created_at DESC 按原始值排序会乱
        //   用 CASE WHEN 把毫秒折成秒再排序，保证时间顺序正确
        $stmt = $db->prepare("SELECT * FROM credit_records WHERE status = 'pending' ORDER BY (CASE WHEN created_at > 9999999999 THEN created_at / 1000 ELSE created_at END) DESC LIMIT 100");
        $res = $stmt->execute();
        $records = [];
        while ($row = $res->fetchArray(SQLITE3_ASSOC)) $records[] = $row;
        success(['records' => creditNormalizeTimestamps($records)]);
        break;

    // ====== 管理员：审批通过 ======
    case 'approve':
        creditRequireAdmin();
        $recordId = (int)getParam('id', 0);
        $amount = (float)getParam('amount', 10);
        $reason = getParam('reason', '信誉积分审批通过');
        if ($recordId <= 0) error('缺少记录ID');
        // 查目标玩家
        $stmt = $db->prepare("SELECT target_player FROM credit_records WHERE id = ?");
        $stmt->bindValue(1, $recordId, SQLITE3_INTEGER);
        $res = $stmt->execute();
        $target = '';
        if ($row = $res->fetchArray(SQLITE3_ASSOC)) $target = $row['target_player'];
        if (!$target) error('记录不存在');
        // 更新记录
        // ★ 第84批修复：approve 也不直接更新 users.credit_score
        //   PHP 端直接 UPDATE users → Java 拉回后再次 UPDATE → 双写
        //   approved_at=0 标记"PHP端未应用"，Java 拉回后统一应用并标记
        $stmt = $db->prepare("UPDATE credit_records SET status = 'approved', score_change = ?, approved_at = 0, approve_reason = ? WHERE id = ?");
        $stmt->bindValue(1, $amount, SQLITE3_FLOAT);
        // approved_at=0：PHP端未应用，Java端拉回后统一应用
        $stmt->bindValue(3, $reason, SQLITE3_TEXT);
        $stmt->bindValue(4, $recordId, SQLITE3_INTEGER);
        $stmt->execute();
        // ★ 第84批修复：不再直接 UPDATE users.credit_score
        //   Java 端 pullCreditFromPhp 拉回后统一应用积分并设置 approved_at

        // ★ 第58批续29-问题2：审批通过后通知Java立即拉取信誉积分
        creditNotifyJavaSync($db, $target);
        success(['target' => $target, 'amount' => $amount], '审批通过，积分已更新（待Java端同步应用）');
        break;

    // ====== 管理员：审批驳回 ======
    case 'reject':
        creditRequireAdmin();
        $recordId = (int)getParam('id', 0);
        $reason = getParam('reason', '管理员驳回');
        if ($recordId <= 0) error('缺少记录ID');
        // 查目标玩家（驳回也要通知Java，可能玩家正在线需要刷新权限）
        $stmt = $db->prepare("SELECT target_player FROM credit_records WHERE id = ?");
        $stmt->bindValue(1, $recordId, SQLITE3_INTEGER);
        $res = $stmt->execute();
        $rejectTarget = '';
        if ($row = $res->fetchArray(SQLITE3_ASSOC)) $rejectTarget = $row['target_player'];
        $stmt = $db->prepare("UPDATE credit_records SET status = 'rejected', approved_at = ?, approve_reason = ? WHERE id = ?");
        $stmt->bindValue(1, time(), SQLITE3_INTEGER);
        $stmt->bindValue(2, $reason, SQLITE3_TEXT);
        $stmt->bindValue(3, $recordId, SQLITE3_INTEGER);
        $stmt->execute();

        // ★ 第58批续29-问题2：审批驳回后通知Java刷新该玩家权限状态
        creditNotifyJavaSync($db, $rejectTarget);
        success(null, '已驳回，不扣分不加分');
        break;

    // ====== 管理员：查看审批记录 ======
    case 'approved_list':
        creditRequireAdmin();
        // ★ 第66批修复（#348）：SQL层归一化排序，同 pending_list
        $stmt = $db->prepare("SELECT * FROM credit_records ORDER BY (CASE WHEN created_at > 9999999999 THEN created_at / 1000 ELSE created_at END) DESC LIMIT 100");
        $res = $stmt->execute();
        $records = [];
        while ($row = $res->fetchArray(SQLITE3_ASSOC)) $records[] = $row;
        success(['records' => creditNormalizeTimestamps($records)]);
        break;

    // ====== 管理员：查看所有规则 ======
    case 'rules':
        creditRequireAdmin();
        $stmt = $db->prepare("SELECT * FROM credit_rules ORDER BY min_score ASC");
        $res = $stmt->execute();
        $rules = [];
        while ($row = $res->fetchArray(SQLITE3_ASSOC)) $rules[] = $row;
        success(['rules' => $rules]);
        break;

    // ====== 管理员：更新规则（支持完整参数） ======
    case 'update_rule':
        creditRequireAdmin();
        $ruleId = (int)getParam('id', 0);
        if ($ruleId <= 0) error('缺少规则ID');
        // 构建动态 UPDATE
        $sets = [];
        $params = [];
        $paramTypes = [];
        $intFields = ['min_score', 'max_score', 'enabled', 'restriction_duration'];
        $floatFields = ['limit_amount', 'multiplier', 'amount'];
        $strFields = ['restriction_type', 'description'];
        foreach ($intFields as $f) {
            $v = getParam($f, null);
            if ($v !== null) { $sets[] = "$f = ?"; $params[] = (int)$v; $paramTypes[] = SQLITE3_INTEGER; }
        }
        foreach ($floatFields as $f) {
            $v = getParam($f, null);
            if ($v !== null) { $sets[] = "$f = ?"; $params[] = (float)$v; $paramTypes[] = SQLITE3_FLOAT; }
        }
        foreach ($strFields as $f) {
            $v = getParam($f, null);
            if ($v !== null) { $sets[] = "$f = ?"; $params[] = $v; $paramTypes[] = SQLITE3_TEXT; }
        }
        if (empty($sets)) error('没有要更新的字段');
        $sql = "UPDATE credit_rules SET " . implode(', ', $sets) . " WHERE id = ?";
        $params[] = $ruleId;
        $paramTypes[] = SQLITE3_INTEGER;
        try {
            $stmt = $db->prepare($sql);
            for ($i = 0; $i < count($params); $i++) {
                $stmt->bindValue($i + 1, $params[$i], $paramTypes[$i]);
            }
            $stmt->execute();
        } catch (\Throwable $e) {
            @error_log('[credit.php] update_rule 失败: ' . $e->getMessage());
            error('规则更新失败: ' . $e->getMessage(), 500);
        }
        // ★ 第64批：规则变更后通知 Java 立即拉取
        creditNotifyJavaSync($db, '__rules_sync__');
        success(null, '规则已更新');
        break;

    // ====== 管理员：查询玩家当前积分 ======
    case 'admin_player_score':
        creditRequireAdmin();
        $target = getParam('target', '');
        if (!$target) error('缺少玩家名');
        // ★ 第95批：按真实积分展示（credit_records 聚合），非纯净镜像
        $score = creditRealScore($db, $target)['display'];
        success(['player' => $target, 'credit_score' => $score]);
        break;

    // ====== 管理员：手动加减积分（直接调整玩家积分） ======
    // ★ 第78批修复（#351）：PHP端只写credit_records，不直接更新users.credit_score
    //   之前PHP端直接UPDATE users + 写records → Java拉回后再次UPDATE → 双写 → 积分暴涨
    //   现在PHP端写records时approved_at=0（表示PHP端未应用），Java端拉回后统一应用
    case 'admin_adjust_score':
        creditRequireAdmin();
        $target = getParam('target', '');
        $amount = (float)getParam('amount', 0);
        $reason = getParam('reason', '管理员手动调整');
        if (!$target) error('缺少玩家名');
        if ($amount == 0) error('积分变动值不能为0');

        // ★ 第95批修复（2026-11-07）：按真实积分计算基准
        //   旧逻辑以本地 users.credit_score 镜像展示 old_score，该镜像是 Java 同步来的副本，
        //   Java 只推 credit_score != 100 的玩家 → 镜像可能长期停在默认 100，
        //   面板显示 100+amount 与 Java 真实分不符（如真实 99.7 的玩家 +0.5，应得 100.2，
        //   却显示 100.5）。现按与 Java 权威算法一致的 creditRealScore 计算：
        //   realScore = 100 + SUM(status='approved' 去重记录的 score_change)
        $sc = creditRealScore($db, $target);
        $oldScore = $sc['display'];
        $newScore = $oldScore + $amount;
        if ($newScore < 0) $newScore = 0;
        if ($newScore > 1000) $newScore = 1000;

        // ★ 第78批修复：不直接更新users.credit_score，只写credit_records
        //   approved_at=0 表示PHP端未应用，Java端拉回后统一应用
        // 记录一条 credit_record（source='admin' 标记管理员手动调整）
        $stmt = $db->prepare("INSERT INTO credit_records (target_player, reporter_player, type, content, status, score_change, created_at, approved_at, approve_reason, source) VALUES (?, ?, ?, ?, 'approved', ?, ?, 0, ?, 'admin')");
        $type = $amount > 0 ? 'good' : 'bad';
        $stmt->bindValue(1, $target, SQLITE3_TEXT);
        $stmt->bindValue(2, $_SESSION['admin_user'] ?? 'admin', SQLITE3_TEXT);
        $stmt->bindValue(3, $type, SQLITE3_TEXT);
        $stmt->bindValue(4, $reason, SQLITE3_TEXT);
        $stmt->bindValue(5, $amount, SQLITE3_FLOAT);
        $stmt->bindValue(6, time(), SQLITE3_INTEGER);
        // approved_at=0：PHP端未应用，Java端拉回后统一应用
        $stmt->bindValue(7, $reason, SQLITE3_TEXT);
        $stmt->execute();

        // ★ 第58批续29-问题2：管理员手动调整积分后通知Java立即拉取
        creditNotifyJavaSync($db, $target);
        success(['target' => $target, 'old_score' => $oldScore, 'new_score' => $newScore, 'amount' => $amount],
            '积分已调整: ' . $target . ' ' . ($amount > 0 ? '+' : '') . $amount . ' (预计: ' . $newScore . ')');
        break;

    // ====== Java 推送同步：接收 Java 端推送的积分数据（覆盖 PHP 副本） ======
    case 'sync_push':
        // 接收 Java 端 SECRET_KEY 验证
        $syncSecret = getParam('secret', '');
        if (!$syncSecret || $syncSecret !== SECRET_KEY) error('同步密钥无效', 401);

        // ★ getParam 对 JSON body 直接返回已解码数组，无需再 json_decode（PHP8 json_decode(数组) 抛 TypeError）
        $playerData = getParam('players', null);
        if (is_string($playerData)) $playerData = json_decode($playerData, true);
        if (!is_array($playerData)) $playerData = [];

        $recordData = getParam('records', null);
        if (is_string($recordData)) $recordData = json_decode($recordData, true);
        if (!is_array($recordData)) $recordData = [];

        // 批量更新玩家积分
        // ★ 不用 beginTransaction：SdfMySqlDb(MySQL适配器) 未实现事务，__call 直接抛异常
        if (!empty($playerData)) {
            foreach ($playerData as $pname => $score) {
                // 确保玩家存在
                $stmt = $db->prepare("SELECT 1 FROM users WHERE player_name = ?");
                $stmt->bindValue(1, $pname, SQLITE3_TEXT);
                $res = $stmt->execute();
                if ($row = $res->fetchArray()) {
                    $stmt = $db->prepare("UPDATE users SET credit_score = ? WHERE player_name = ?");
                    $stmt->bindValue(1, (float)$score, SQLITE3_FLOAT);
                    $stmt->bindValue(2, $pname, SQLITE3_TEXT);
                    $stmt->execute();
                } else {
                    // 玩家不存在则插入
                    $stmt = $db->prepare("INSERT INTO users (player_name, credit_score) VALUES (?, ?)");
                    $stmt->bindValue(1, $pname, SQLITE3_TEXT);
                    $stmt->bindValue(2, (float)$score, SQLITE3_FLOAT);
                    $stmt->execute();
                }
            }
        }

        // 批量插入/更新积分记录（去重：同 target+source+created_at 的记录跳过）
        if (!empty($recordData)) {
            foreach ($recordData as $rec) {
                $target = $rec['target_player'] ?? '';
                $reporter = $rec['reporter_player'] ?? '';
                $type = $rec['type'] ?? 'good';
                $content = $rec['content'] ?? '';
                $status = $rec['status'] ?? 'approved';
                $scoreChange = (float)($rec['score_change'] ?? 0);
                // ★ 第66批修复（#347）：时间戳单位判定
                //   Java 推来的可能是毫秒（System.currentTimeMillis），也可能是秒（PHP端上报被Java拉回后再推回）
                //   > 9999999999 才是毫秒，才需要 /1000；秒值直接用，否则会被折成1970年
                $rawCreated = (int)($rec['created_at'] ?? 0);
                $rawApproved = (int)($rec['approved_at'] ?? 0);
                $createdAt = $rawCreated > 9999999999 ? (int)($rawCreated / 1000) : $rawCreated;
                $approvedAt = $rawApproved > 9999999999 ? (int)($rawApproved / 1000) : $rawApproved;
                $reason = $rec['approve_reason'] ?? '';
                $source = $rec['source'] ?? 'game';

                if (!$target || !$createdAt) continue;

                // 去重检查
                // ★ 第66批修复（#346）：旧记录 created_at 是毫秒，新记录存秒
                //   去重时需同时匹配秒值和毫秒值，否则旧记录会被重复插入
                $createdAtMs = $createdAt * 1000;
                $stmt = $db->prepare("SELECT 1 FROM credit_records WHERE target_player = ? AND source = ? AND type = ? AND (created_at = ? OR created_at = ?)");
                $stmt->bindValue(1, $target, SQLITE3_TEXT);
                $stmt->bindValue(2, $source, SQLITE3_TEXT);
                $stmt->bindValue(3, $type, SQLITE3_TEXT);
                $stmt->bindValue(4, $createdAt, SQLITE3_INTEGER);
                $stmt->bindValue(5, $createdAtMs, SQLITE3_INTEGER);
                $res = $stmt->execute();
                if ($row = $res->fetchArray()) continue; // 已存在，跳过

                $stmt = $db->prepare("INSERT INTO credit_records (target_player, reporter_player, type, content, status, score_change, created_at, approved_at, approve_reason, source) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
                $stmt->bindValue(1, $target, SQLITE3_TEXT);
                $stmt->bindValue(2, $reporter, SQLITE3_TEXT);
                $stmt->bindValue(3, $type, SQLITE3_TEXT);
                $stmt->bindValue(4, $content, SQLITE3_TEXT);
                $stmt->bindValue(5, $status, SQLITE3_TEXT);
                $stmt->bindValue(6, $scoreChange, SQLITE3_FLOAT);
                $stmt->bindValue(7, $createdAt, SQLITE3_INTEGER);
                $stmt->bindValue(8, $approvedAt, SQLITE3_INTEGER);
                $stmt->bindValue(9, $reason, SQLITE3_TEXT);
                $stmt->bindValue(10, $source, SQLITE3_TEXT);
                $stmt->execute();
            }
        }

        // ★ 第65批修复（#341）：接收 Java 端推送的规则（双向交换）
        //   Java 推规则时把本地完整状态推回，PHP 端按 rule_name 匹配更新
        //   开关状态由 Java 端决定（Java 最后改的说了算）
        $ruleData = getParam('rules', null);
        if (is_string($ruleData)) $ruleData = json_decode($ruleData, true);
        if (!is_array($ruleData)) $ruleData = [];

        if (!empty($ruleData)) {
            foreach ($ruleData as $r) {
                $ruleName = $r['rule_name'] ?? '';
                if (!$ruleName) continue;
                $minScore = (int)($r['min_score'] ?? 0);
                $maxScore = (int)($r['max_score'] ?? 0);
                $restrictionType = $r['restriction_type'] ?? '';
                $restrictionDuration = (int)($r['restriction_duration'] ?? 0);
                $enabled = (int)($r['enabled'] ?? 0);
                $description = $r['description'] ?? '';
                $limitAmount = (float)($r['limit_amount'] ?? 0);
                $multiplier = (float)($r['multiplier'] ?? 0);
                $amount = (float)($r['amount'] ?? 0);

                // 按 rule_name 匹配更新
                $stmt = $db->prepare("UPDATE credit_rules SET min_score=?, max_score=?, restriction_type=?, restriction_duration=?, enabled=?, description=?, limit_amount=?, multiplier=?, amount=? WHERE rule_name=?");
                $stmt->bindValue(1, $minScore, SQLITE3_INTEGER);
                $stmt->bindValue(2, $maxScore, SQLITE3_INTEGER);
                $stmt->bindValue(3, $restrictionType, SQLITE3_TEXT);
                $stmt->bindValue(4, $restrictionDuration, SQLITE3_INTEGER);
                $stmt->bindValue(5, $enabled, SQLITE3_INTEGER);
                $stmt->bindValue(6, $description, SQLITE3_TEXT);
                $stmt->bindValue(7, $limitAmount, SQLITE3_FLOAT);
                $stmt->bindValue(8, $multiplier, SQLITE3_FLOAT);
                $stmt->bindValue(9, $amount, SQLITE3_FLOAT);
                $stmt->bindValue(10, $ruleName, SQLITE3_TEXT);
                $stmt->execute();
                $changed = $db->changes();
                // PHP 没有的规则则插入
                if ($changed === 0) {
                    $stmt2 = $db->prepare("INSERT OR IGNORE INTO credit_rules (rule_name, min_score, max_score, restriction_type, restriction_duration, enabled, description, limit_amount, multiplier, amount) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
                    $stmt2->bindValue(1, $ruleName, SQLITE3_TEXT);
                    $stmt2->bindValue(2, $minScore, SQLITE3_INTEGER);
                    $stmt2->bindValue(3, $maxScore, SQLITE3_INTEGER);
                    $stmt2->bindValue(4, $restrictionType, SQLITE3_TEXT);
                    $stmt2->bindValue(5, $restrictionDuration, SQLITE3_INTEGER);
                    $stmt2->bindValue(6, $enabled, SQLITE3_INTEGER);
                    $stmt2->bindValue(7, $description, SQLITE3_TEXT);
                    $stmt2->bindValue(8, $limitAmount, SQLITE3_FLOAT);
                    $stmt2->bindValue(9, $multiplier, SQLITE3_FLOAT);
                    $stmt2->bindValue(10, $amount, SQLITE3_FLOAT);
                    $stmt2->execute();
                }
            }
        }

        success(['synced' => count($playerData ?? []) . ' players, ' . count($recordData ?? []) . ' records, ' . count($ruleData ?? []) . ' rules'], 'Java同步推送成功');
        break;

    // ====== Java 拉回同步：返回 PHP 端所有积分数据 + 规则数据 ======
    case 'sync_pull':
        $syncSecret = getParam('secret', '');
        if (!$syncSecret || $syncSecret !== SECRET_KEY) error('同步密钥无效', 401);

        // 返回所有玩家积分
        $stmt = $db->prepare("SELECT player_name, credit_score FROM users WHERE credit_score IS NOT NULL ORDER BY player_name");
        $res = $stmt->execute();
        $players = [];
        while ($row = $res->fetchArray(SQLITE3_ASSOC)) {
            $players[$row['player_name']] = (float)$row['credit_score'];
        }

        // 返回所有积分记录
        $stmt = $db->prepare("SELECT * FROM credit_records ORDER BY (CASE WHEN created_at > 9999999999 THEN created_at / 1000 ELSE created_at END) DESC LIMIT 500");
        $res = $stmt->execute();
        $records = [];
        while ($row = $res->fetchArray(SQLITE3_ASSOC)) {
            $records[] = $row;
        }
        $records = creditNormalizeTimestamps($records);

        // ★ 第64批：返回所有规则（Java 端同步用）
        $stmt = $db->prepare("SELECT id, rule_name, min_score, max_score, restriction_type, restriction_duration, enabled, description, limit_amount, multiplier, amount FROM credit_rules ORDER BY id");
        $res = $stmt->execute();
        $rules = [];
        while ($row = $res->fetchArray(SQLITE3_ASSOC)) {
            $rules[] = $row;
        }

        success(['players' => $players, 'records' => $records, 'rules' => $rules], 'Java同步拉回成功');
        break;

    default:
        error('未知操作: ' . $action);
}

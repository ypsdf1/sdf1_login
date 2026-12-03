<?php
/**
 * 换号迁移 + OAuth 绑定管理 API（2026-12-01）
 *
 * 设计：
 *   认号(UUID)不认人。Steve 换了 Alex 的号(UUID 变了)，服务器不认识他，装备不给他。
 *   但 Steve 绑定了 OAuth（GitHub/Gitee/MS），通过 OAuth 验证证明"我就是 Steve"，
 *   从而拿到 Steve 的装备备份。
 *
 *   换绑/解绑：PHP 面板直接操作（写 users 表的 gh_account/gitee_account/ms_account）。
 *   装备迁移：PHP 只负责 OAuth 验证，Java 端执行实际的备份复制。
 *
 * Actions:
 *   bindings     查看当前玩家的 OAuth 绑定状态（gh/gitee/ms）
 *   start        换号迁移步骤1：输入目标玩家名 + 密码 → 密码验证 → 返回 OAuth 授权链接
 *   check        换号迁移步骤2：轮询 OAuth 状态 → verified 后下发迁移命令（Java 执行）
 *   rebind       换绑：通过 OAuth 验证后更新 players 表中的 gh/gitee/ms 账号
 *   unbind       解绑：清除指定 OAuth 类型的绑定（需密码验证）
 *
 * 安全：
 *   - 密码验证只认主密码（临时密码不算）
 *   - OAuth 验证走 PHP 端 gh_oauth.php / gitee_oauth.php / minecraft_auth.php
 *   - 迁移命令走 web_sn_commands（Java 端 pull_commands 拾取）
 *   - 每个 return 都张嘴说话（日志 + 提示玩家），不怕有 bug 最怕 bug 自己闭嘴
 */

while (ob_get_level() > 0) { @ob_end_clean(); }
ob_start();
header('Content-Type: application/json; charset=utf-8');
header('X-Content-Type-Options: nosniff');
header('Cache-Control: no-store, no-cache, must-revalidate');

error_reporting(0); // ★ 防 PHP8.5 Deprecated 污染 JSON
ini_set('display_errors', '0');
ini_set('log_errors', '1');

if (function_exists('opcache_invalidate')) { @opcache_invalidate(__FILE__); }
register_shutdown_function(function () {
    while (ob_get_level() > 0) { @ob_end_flush(); }
});

require_once __DIR__ . '/../core.php';
if (session_status() === PHP_SESSION_NONE) { session_start(); }

$action = getParam('action', '');
$token = getParam('token', '');
$player = '';

// 身份校验
if ($token !== '') {
    $player = migValidateToken($token);
    if ($player === '') {
        debugLog('[migrate] token 校验失败');
        error('身份验证失败，请重新登录', 401);
    }
} else {
    $player = (string)($_SESSION['player'] ?? '');
    if ($player === '') {
        debugLog('[migrate] 无 token 无 session，拒绝');
        error('未登录', 401);
    }
}

try {
    switch ($action) {
        case 'bindings': migBindings($player); break;
        case 'start':    migStart($player); break;
        case 'check':    migCheck($player); break;
        case 'rebind':   migRebind($player); break;
        case 'unbind':   migUnbind($player); break;
        default:
            debugLog('[migrate] 未知 action: ' . $action);
            error('未知操作: ' . $action);
    }
} catch (\Throwable $e) {
    debugLog('[migrate] ' . $action . ' 异常: ' . $e->getMessage());
    error('服务器错误: ' . $e->getMessage());
}

// ============================================================
// 工具
// ============================================================

function migValidateToken($token) {
    $db = getDB();
    try {
        $stmt = $db->prepare("SELECT player_name FROM web_auth_tokens WHERE token = :t AND expires_at > :now");
        $stmt->bindValue(':t', $token, SQLITE3_TEXT);
        $stmt->bindValue(':now', time(), SQLITE3_INTEGER);
        $rr = $stmt->execute();
        if ($row = $rr->fetchArray(SQLITE3_ASSOC)) return (string)$row['player_name'];
    } catch (\Throwable $e) {}
    try {
        $stmt = $db->prepare("SELECT player_name FROM game_tokens WHERE token = :t");
        $stmt->bindValue(':t', $token, SQLITE3_TEXT);
        $rr = $stmt->execute();
        if ($row = $rr->fetchArray(SQLITE3_ASSOC)) return (string)$row['player_name'];
    } catch (\Throwable $e) {}
    return '';
}

/** 密码验证（只认主密码） */
function migPwdCheck($player, $pwd) {
    $db = getDB();
    $stmt = $db->prepare("SELECT password_hash, salt FROM weblogin_credentials WHERE player_name = :p");
    $stmt->bindValue(':p', $player, SQLITE3_TEXT);
    $rr = $stmt->execute();
    $cred = $rr->fetchArray(SQLITE3_ASSOC);
    if (!$cred || empty($cred['password_hash'])) {
        debugLog("[migrate] 密码验证: $player 无凭证记录");
        return false;
    }
    $saltBytes = saltDecode((string)$cred['salt']);
    if ($saltBytes === false || $saltBytes === '') {
        debugLog("[migrate] 密码验证: $player salt 解失败");
        return false;
    }
    $calc = base64_encode(hash('sha256', $saltBytes . $pwd, true));
    $ok = hash_equals(b64Clean((string)$cred['password_hash']), $calc);
    if (!$ok) debugLog("[migrate] 密码验证: $player 密码不匹配");
    return $ok;
}

/** 查 OAuth 绑定 */
function migOauthBindings($player) {
    $db = getDB();
    $stmt = $db->prepare("SELECT gh_account, gh_email, gitee_account, gitee_email, ms_account, ms_email FROM users WHERE player_name = :p");
    $stmt->bindValue(':p', $player, SQLITE3_TEXT);
    $rr = $stmt->execute();
    $row = $rr->fetchArray(SQLITE3_ASSOC);
    if (!$row) return ['gh_account'=>'','gh_email'=>'','gitee_account'=>'','gitee_email'=>'','ms_account'=>'','ms_email'=>''];
    return $row;
}

/** 确保迁移 session 表存在 */
function migEnsureTables($db) {
    $db->exec("CREATE TABLE IF NOT EXISTS web_migrate_sessions (
        session_id TEXT PRIMARY KEY,
        player TEXT NOT NULL,
        target_player TEXT NOT NULL,
        provider TEXT NOT NULL DEFAULT '',
        status TEXT NOT NULL DEFAULT 'pending',
        created_at INTEGER NOT NULL,
        expires_at INTEGER NOT NULL,
        migrated_at INTEGER DEFAULT 0
    )");
}

// ============================================================
// Actions
// ============================================================

/** 查看当前 OAuth 绑定状态 */
function migBindings($player) {
    $db = getDB();
    $b = migOauthBindings($player);
    $hasAny = !empty($b['gh_account']) || !empty($b['gitee_account']) || !empty($b['ms_account']);

    // 查装备备份数量
    $stmt = $db->prepare("SELECT COUNT(*) AS c FROM inventory_backups WHERE player_name = :p");
    $stmt->bindValue(':p', $player, SQLITE3_TEXT);
    $rr = $stmt->execute();
    $bkCount = 0;
    if ($row = $rr->fetchArray(SQLITE3_ASSOC)) $bkCount = (int)$row['c'];

    success([
        'github'  => ['bound' => !empty($b['gh_account']), 'account' => $b['gh_account'], 'email' => $b['gh_email']],
        'gitee'   => ['bound' => !empty($b['gitee_account']), 'account' => $b['gitee_account'], 'email' => $b['gitee_email']],
        'ms'      => ['bound' => !empty($b['ms_account']), 'account' => $b['ms_account'], 'email' => $b['ms_email']],
        'has_any' => $hasAny,
        'backup_count' => $bkCount,
    ], '查询成功');
}

/** 换号迁移步骤1：密码验证 + 返回 OAuth 授权链接 */
function migStart($player) {
    $target = trim(getParam('target_player', ''));
    $pwd = getParam('target_password', '');
    $provider = strtolower(trim(getParam('provider', 'github')));

    if ($target === '') {
        debugLog("[migrate-start] $player 拒绝: target_player 为空");
        error('请输入原目标玩家名');
    }
    if ($pwd === '') {
        debugLog("[migrate-start] $player 拒绝: target_password 为空");
        error('请输入该账号的密码');
    }
    if (!in_array($provider, ['github', 'gitee', 'ms'], true)) {
        debugLog("[migrate-start] $player 拒绝: provider=$provider 不支持");
        error('不支持的 OAuth 类型，可选 github / gitee / ms');
    }
    if (strcasecmp($target, $player) === 0) {
        debugLog("[migrate-start] $player 拒绝: 目标=自己");
        error('不能迁移到自己的账号');
    }

    $db = getDB();

    // 1. 目标玩家存在
    $stmt = $db->prepare("SELECT player_name FROM users WHERE player_name = :t");
    $stmt->bindValue(':t', $target, SQLITE3_TEXT);
    $rr = $stmt->execute();
    if (!$rr->fetchArray(SQLITE3_ASSOC)) {
        debugLog("[migrate-start] $player 拒绝: 目标 $target 不存在");
        error('目标玩家 ' . $target . ' 不存在');
    }

    // 2. 密码验证
    if (!migPwdCheck($target, $pwd)) {
        debugLog("[migrate-start] $player 拒绝: 目标 $target 密码不匹配");
        error('该账号密码错误');
    }
    debugLog("[migrate-start] $player 密码验证通过: 目标=$target provider=$provider");

    // 3. 目标玩家有对应 OAuth 绑定
    $bind = migOauthBindings($target);
    $hasOauth = false;
    if ($provider === 'github' && !empty($bind['gh_account'])) $hasOauth = true;
    if ($provider === 'gitee' && !empty($bind['gitee_account'])) $hasOauth = true;
    if ($provider === 'ms' && !empty($bind['ms_account'])) $hasOauth = true;
    if (!$hasOauth) {
        debugLog("[migrate-start] $player 拒绝: 目标 $target 未绑定 $provider");
        error('目标玩家 ' . $target . ' 未绑定 ' . strtoupper($provider) . ' OAuth，无法验证');
    }

    // 4. 目标有装备备份
    $stmt = $db->prepare("SELECT COUNT(*) AS c FROM inventory_backups WHERE player_name = :t");
    $stmt->bindValue(':t', $target, SQLITE3_TEXT);
    $rr = $stmt->execute();
    if ($row = $rr->fetchArray(SQLITE3_ASSOC)) {
        if ((int)$row['c'] === 0) {
            debugLog("[migrate-start] $player 拒绝: 目标 $target 无备份");
            error('目标玩家 ' . $target . ' 暂无装备备份');
        }
    }

    // 5. 创建 session + 生成授权链接
    $sessionId = 'mig_' . bin2hex(random_bytes(12));
    migEnsureTables($db);
    $stmt = $db->prepare("INSERT INTO web_migrate_sessions
        (session_id, player, target_player, provider, status, created_at, expires_at)
        VALUES (:sid, :p, :tp, :prov, 'pending', :now, :exp)");
    $stmt->bindValue(':sid', $sessionId, SQLITE3_TEXT);
    $stmt->bindValue(':p', $player, SQLITE3_TEXT);
    $stmt->bindValue(':tp', $target, SQLITE3_TEXT);
    $stmt->bindValue(':prov', $provider, SQLITE3_TEXT);
    $stmt->bindValue(':now', time(), SQLITE3_INTEGER);
    $stmt->bindValue(':exp', time() + 600, SQLITE3_INTEGER);
    $stmt->execute();

    // 生成 OAuth 授权链接（复用现有端点）
    $secret = defined('SECRET_KEY') ? SECRET_KEY : '';
    $authUrl = migGetAuthUrl($provider, $target, $secret);
    if ($authUrl === '') {
        debugLog("[migrate-start] $player 授权链接生成失败: provider=$provider");
        error('OAuth 服务暂不可用，请稍后再试');
    }

    success([
        'session_id' => $sessionId,
        'auth_url' => $authUrl,
        'provider' => $provider,
        'target_player' => $target,
    ], '密码验证通过，请在新标签页完成 ' . strtoupper($provider) . ' 授权');
}

/** 获取 OAuth 授权链接 */
function migGetAuthUrl($provider, $player, $secret) {
    $base = 'https://caoyuan.ypshidifu.cn/plugin/api/';
    $s = urlencode($secret);
    $p = urlencode($player);
    $url = '';
    if ($provider === 'github') {
        $url = $base . 'gh_oauth.php?purpose=login&action=create_session&player=' . $p . '&secret=' . $s;
    } elseif ($provider === 'gitee') {
        $url = $base . 'gitee_oauth.php?purpose=login&action=create_session&player=' . $p . '&secret=' . $s;
    } else {
        $url = $base . 'minecraft_auth.php?action=create_session&player=' . $p . '&secret=' . $s;
    }
    $ch = curl_init();
    curl_setopt_array($ch, [
        CURLOPT_URL => $url,
        CURLOPT_RETURNTRANSFER => true,
        CURLOPT_TIMEOUT => 15,
        CURLOPT_HTTP_VERSION => CURL_HTTP_VERSION_1_1,
        CURLOPT_SSL_VERIFYPEER => true,
    ]);
    $resp = curl_exec($ch);
    $err = curl_error($ch);
    // ★ 2026-12-03：删 curl_close（PHP8.5 deprecation 污染响应体）
    if (!$resp) {
        debugLog("[migrate] OAuth 调用失败: $err");
        return '';
    }
    $j = json_decode($resp, true);
    if ($j && isset($j['success']) && $j['success'] && isset($j['data']['auth_url'])) {
        return $j['data']['auth_url'];
    }
    debugLog("[migrate] OAuth 返回异常: " . ($j['error'] ?? substr($resp, 0, 200)));
    return '';
}

/** 换号迁移步骤2：轮询 OAuth 状态 → verified 后下发迁移命令 */
function migCheck($player) {
    $sessionId = trim(getParam('session_id', ''));
    if ($sessionId === '') {
        debugLog("[migrate-check] $player 拒绝: session_id 为空");
        error('缺少 session_id');
    }

    $db = getDB();
    migEnsureTables($db);
    $stmt = $db->prepare("SELECT * FROM web_migrate_sessions WHERE session_id = :sid");
    $stmt->bindValue(':sid', $sessionId, SQLITE3_TEXT);
    $rr = $stmt->execute();
    $row = $rr->fetchArray(SQLITE3_ASSOC);
    if (!$row) {
        debugLog("[migrate-check] $player 拒绝: session 不存在");
        error('迁移会话不存在');
    }
    if (strcasecmp($row['player'], $player) !== 0) {
        debugLog("[migrate-check] $player 拒绝: session 不属于自己");
        error('无权操作此会话');
    }
    if ($row['expires_at'] < time()) {
        debugLog("[migrate-check] $player 拒绝: session 已过期");
        error('授权已过期，请重新发起');
    }
    if ($row['status'] === 'migrated') {
        debugLog("[migrate-check] $player: 已迁移完成");
        success(['status' => 'migrated'], '装备迁移已完成');
    }

    $target = $row['target_player'];
    $provider = $row['provider'];

    // 轮询 OAuth 状态
    $secret = defined('SECRET_KEY') ? SECRET_KEY : '';
    $base = 'https://caoyuan.ypshidifu.cn/plugin/api/';
    $p = urlencode($target);
    $s = urlencode($secret);
    $checkUrl = '';
    if ($provider === 'github') {
        $checkUrl = $base . 'gh_oauth.php?purpose=login&action=check_session&player=' . $p . '&secret=' . $s;
    } elseif ($provider === 'gitee') {
        $checkUrl = $base . 'gitee_oauth.php?purpose=login&action=check_session&player=' . $p . '&secret=' . $s;
    } else {
        $checkUrl = $base . 'minecraft_auth.php?action=check_session&player=' . $p . '&secret=' . $s;
    }

    $ch = curl_init();
    curl_setopt_array($ch, [
        CURLOPT_URL => $checkUrl,
        CURLOPT_RETURNTRANSFER => true,
        CURLOPT_TIMEOUT => 15,
        CURLOPT_HTTP_VERSION => CURL_HTTP_VERSION_1_1,
        CURLOPT_SSL_VERIFYPEER => true,
    ]);
    $resp = curl_exec($ch);
    $err = curl_error($ch);
    // ★ 2026-12-03：删 curl_close（PHP8.5 deprecation 污染响应体）

    if (!$resp) {
        debugLog("[migrate-check] $player OAuth 查询失败: $err");
        success(['status' => 'pending'], 'OAuth 服务暂不可达，请稍候重试');
    }

    $j = json_decode($resp, true);
    if (!$j || !isset($j['success']) || !$j['success']) {
        $err2 = $j['error'] ?? '未知错误';
        debugLog("[migrate-check] $player OAuth 返回: $err2");
        if (in_array(strtolower($err2), ['会话不存在', '已过期', 'expired', 'not found'], true)) {
            $db->exec("UPDATE web_migrate_sessions SET status='failed' WHERE session_id='" . SQLite3::escapeString($sessionId) . "'");
            error('OAuth 会话已失效，请重新发起迁移');
        }
        success(['status' => 'pending'], 'OAuth 验证中，请稍候...');
    }

    $data = $j['data'] ?? [];
    $status = $data['status'] ?? 'pending';

    if ($status === 'verified') {
        debugLog("[migrate-check] $player OAuth 通过: 目标=$target，下发迁移命令");
        // 下发迁移命令（Java 端执行）
        $cmdStmt = $db->prepare(
            "INSERT INTO web_sn_commands
             (cmd, sn, player, item_type, reason, link_type, link_id, is_force, status, created_at)
             VALUES ('migrate', '', :p, '', :reason, 'migrate', :sid, 1, 'pending', :ts)");
        $cmdStmt->bindValue(':p', $player, SQLITE3_TEXT);
        $cmdStmt->bindValue(':reason', "换号迁移: 从 $target ($provider OAuth 验证)", SQLITE3_TEXT);
        $cmdStmt->bindValue(':sid', 0, SQLITE3_INTEGER);
        $cmdStmt->bindValue(':ts', time(), SQLITE3_INTEGER);
        $cmdStmt->execute();

        $db->exec("UPDATE web_migrate_sessions SET status='migrated', migrated_at=" . time()
            . " WHERE session_id='" . SQLite3::escapeString($sessionId) . "'");
        success(['status' => 'migrated', 'target_player' => $target],
            'OAuth 验证通过，装备迁移已下发，在线时自动还原（10~30秒）');
    } elseif ($status === 'failed' || $status === 'expired') {
        $msg = ($status === 'expired') ? 'OAuth 授权已过期' : 'OAuth 验证失败';
        debugLog("[migrate-check] $player $msg");
        $db->exec("UPDATE web_migrate_sessions SET status='failed' WHERE session_id='" . SQLite3::escapeString($sessionId) . "'");
        error($msg . '，请重新发起迁移');
    }

    success(['status' => 'pending'], 'OAuth 授权中，请在浏览器完成授权...');
}

/** 换绑：通过 OAuth 验证后更新绑定 */
function migRebind($player) {
    $provider = strtolower(trim(getParam('provider', 'github')));
    $pwd = getParam('password', '');
    if (!in_array($provider, ['github', 'gitee', 'ms'], true)) {
        debugLog("[migrate-rebind] $player 拒绝: provider=$provider 不支持");
        error('不支持的 OAuth 类型');
    }
    if ($pwd === '') {
        debugLog("[migrate-rebind] $player 拒绝: 密码为空");
        error('请输入密码');
    }
    if (!migPwdCheck($player, $pwd)) {
        debugLog("[migrate-rebind] $player 拒绝: 密码不匹配");
        error('密码错误');
    }

    // 换绑走现有 OAuth 授权流程（跳转 gh_oauth/gitee_oauth 的 bind 用途）
    $secret = defined('SECRET_KEY') ? SECRET_KEY : '';
    $authUrl = migGetAuthUrl($provider, $player, $secret);
    if ($authUrl === '') {
        debugLog("[migrate-rebind] $player 授权链接生成失败");
        error('OAuth 服务暂不可用');
    }
    success(['auth_url' => $authUrl, 'provider' => $provider],
        '密码验证通过，请完成 ' . strtoupper($provider) . ' 授权以更新绑定');
}

/** 解绑：清除指定 OAuth 绑定 */
function migUnbind($player) {
    $provider = strtolower(trim(getParam('provider', '')));
    $pwd = getParam('password', '');
    if (!in_array($provider, ['github', 'gitee', 'ms'], true)) {
        debugLog("[migrate-unbind] $player 拒绝: provider 无效");
        error('请选择要解绑的 OAuth 类型（github/gitee/ms）');
    }
    if ($pwd === '') {
        debugLog("[migrate-unbind] $player 拒绝: 密码为空");
        error('请输入密码');
    }
    if (!migPwdCheck($player, $pwd)) {
        debugLog("[migrate-unbind] $player 拒绝: 密码不匹配");
        error('密码错误');
    }

    $db = getDB();
    $col = $provider === 'github' ? 'gh_account' : ($provider === 'gitee' ? 'gitee_account' : 'ms_account');
    $colEmail = $col . '_email';
    $db->exec("UPDATE users SET $col = '', $colEmail = '' WHERE player_name = '" . SQLite3::escapeString($player) . "'");
    debugLog("[migrate-unbind] $player 已解绑 $provider ($col)");
    success(null, strtoupper($provider) . ' 绑定已解除');
}

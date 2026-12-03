<?php
/**
 * Steam OpenID 2.0 第三方登录（2026-12-03 新增）。
 *
 * 与 gh_oauth/gitee_oauth 的 OAuth2 流程不同——Steam OpenID 无需 client_id/secret
 * （免费、无需申请），流程：
 *   1. create_session：GET steamcommunity.com/openid/login?openid.mode=associate
 *      拿 assoc_handle → 构造 check_authentication 授权 URL 返回给 Java；
 *   2. 玩家在 Steam 页面登录 → Steam 302 回 callback（openid.mode=id_res +
 *      openid.identity=https://steamcommunity.com/openid/id/<steamid64>）；
 *   3. callback：GET check_authentication 二次验证（Steam 返回 is:true 才有效）
 *      → 从 identity 提取 steamid64 → 写 session verified；
 *   4. Java 轮询 check_session 拿 verified → 绑定 steam_account。
 *
 * 复用 mc_auth_sessions 表（provider='steam' 区分），gh_account 列存 steamid64。
 */
require_once __DIR__ . '/../config.php';   // 取 SECRET_KEY（Java 调用校验）

header('Content-Type: application/json; charset=utf-8');

function error($msg, $code = 400) {
    http_response_code($code);
    echo json_encode(['success' => false, 'error' => $msg], JSON_UNESCAPED_UNICODE);
    exit;
}
function success($data) {
    echo json_encode(['success' => true, 'data' => $data], JSON_UNESCAPED_UNICODE);
    exit;
}
function getParam($key, $default = '') {
    $v = isset($_GET[$key]) ? trim((string)$_GET[$key]) : '';
    // ★ 2026-12-03：PHP 解析 query string 时把参数名里的点规范化为下划线
    //   （实测 openid.identity → $_GET['openid_identity']），Steam OpenID 回跳参数全带点，
    //   按原名读永远空 → 报「参数缺失(identity)」。带点时兜底查规范化名。
    if ($v === '' && strpos($key, '.') !== false) {
        $alt = str_replace('.', '_', $key);
        $v = isset($_GET[$alt]) ? trim((string)$_GET[$alt]) : '';
    }
    return $v !== '' ? $v : $default;
}

// ===== curl 封装（出网到 steamcommunity.com） =====
function steamHttp($url, $postBody = null) {
    $ch = curl_init($url);
    curl_setopt($ch, CURLOPT_RETURNTRANSFER, true);
    curl_setopt($ch, CURLOPT_HTTP_VERSION, CURL_HTTP_VERSION_1_1); // CF 断流防护
    curl_setopt($ch, CURLOPT_TIMEOUT, 20);
    curl_setopt($ch, CURLOPT_CONNECTTIMEOUT, 15);
    curl_setopt($ch, CURLOPT_FOLLOWLOCATION, false);
    if ($postBody !== null) {
        curl_setopt($ch, CURLOPT_POST, true);
        curl_setopt($ch, CURLOPT_POSTFIELDS, $postBody);
    }
    $body = curl_exec($ch);
    $code = (int)curl_getinfo($ch, CURLINFO_RESPONSE_CODE);
    $err = curl_error($ch);
    // ★ 2026-12-03：删 curl_close（PHP8.5 deprecation 污染 JSON 响应体），$ch 出作用域自动关闭
    return ['http_code' => $code, 'body' => (string)$body, 'error' => $err];
}

function getDb() {
    $possiblePaths = [
        dirname(__DIR__) . '/data/orders.db',
        dirname(__DIR__) . '/orders.db',
        dirname(__DIR__) . '/../data/orders.db',
        dirname(__DIR__) . '/../orders.db',
    ];
    foreach ($possiblePaths as $path) {
        if (is_file($path)) {
            try { return new PDO('sqlite:' . $path); } catch (Throwable $e) {}
        }
    }
    return null;
}
function ensureTable($db) {
    $db->exec("CREATE TABLE IF NOT EXISTS mc_auth_sessions (
        session_id TEXT PRIMARY KEY,
        player_name TEXT NOT NULL,
        status TEXT NOT NULL DEFAULT 'pending',
        provider TEXT DEFAULT 'ms',
        gh_account TEXT DEFAULT '',
        gh_email TEXT DEFAULT '',
        ip_address TEXT DEFAULT '',
        created_at INTEGER NOT NULL,
        verified_at INTEGER DEFAULT 0,
        expires_at INTEGER NOT NULL
    )");
}
function generateSessionId() {
    return 'st_' . bin2hex(random_bytes(12));
}

// ===== action 分发 =====
$action = getParam('action');
$secret = getParam('secret');
// ★ 2026-12-03：Steam 回跳 URL（steamcommunity.com → return_to）只有 openid.mode/identity/
//   return_to/_sid 参数，**没有 action=callback**——旧版 $action 为空 !== 'callback' →
//   secret 校验误拦「密钥错误」。识别：带 openid.mode 或 _sid 且无 secret → 视为 callback。
if ($action !== 'callback' && $secret === ''
    && (getParam('openid.mode', '') !== '' || getParam('_sid', '') !== '')) {
    $action = 'callback';
}
if ($action !== 'callback' && $secret !== SECRET_KEY) {
    error('密钥错误', 401);
}

$db = getDb();
if ($db === null) error('数据库不可用', 500);
ensureTable($db);

// 回调地址：动态取站点目录（/plugin 或 /test12），Steam 白名单注册纯 path
$host    = isset($_SERVER['HTTP_HOST']) ? $_SERVER['HTTP_HOST'] : 'caoyuan.ypshidifu.cn';
$scheme  = 'https';
$_sn     = $_SERVER['SCRIPT_NAME'] ?? '';
$_tail   = '/api/steam_oauth.php';
$_base   = substr($_sn, 0, -strlen($_tail));
$_base   = ($_base === '') ? '' : rtrim($_base, '/');
$callbackUrl = $scheme . '://' . $host . $_base . '/api/steam_oauth.php';
$realm     = $scheme . '://' . $host . $_base;

switch ($action) {
    case 'create_session':
        $playerName = getParam('player');
        if ($playerName === '') error('player 参数缺失');
        $sessionId = generateSessionId();
        $now = time();
        $st = $db->prepare("INSERT INTO mc_auth_sessions
            (session_id, player_name, status, provider, ip_address, created_at, expires_at)
            VALUES (?, ?, 'pending', 'steam', ?, ?, ?)");
        $ip = $_SERVER['REMOTE_ADDR'] ?? '';
        $st->execute([$sessionId, $playerName, $ip, $now, $now + 600]);

        // ① Steam OpenID 是无状态简化版：不支持 associate（实测返回
        //    error:Associations not supported），无需 assoc_handle。
        //    旧版先做 assoc 拿 handle → 必然握手失败 → 503。跳过此步直接拼授权 URL。
        // ② 构造授权 URL（checkid_setup 标准网页流程：浏览器跳 Steam 登录页，
        //    Steam 回跳 return_to 带 openid.mode=id_res + identity；服务端再 check_authentication 二次验证）
        // ★ Steam OpenID 无 state 参数——把 session_id 附加在 return_to 尾部（Steam 会
        //   原样回传整个 return_to），callback 据此精确定位会话，避免多玩家并发串号。
        $returnToWithSid = $callbackUrl . (strpos($callbackUrl, '?') === false ? '?' : '&')
            . '_sid=' . urlencode($sessionId);
        $authParams = [
            'openid.ns'         => 'http://specs.openid.net/auth/2.0',
            'openid.mode'       => 'checkid_setup',
            'openid.return_to'  => $returnToWithSid,
            'openid.realm'      => $realm,
            'openid.identity'   => 'http://specs.openid.net/auth/2.0/identifier_select',
            'openid.claimed_id' => 'http://specs.openid.net/auth/2.0/identifier_select',
        ];
        $authUrl = 'https://steamcommunity.com/openid/login?' . http_build_query($authParams);
        success([
            'session_id' => $sessionId,
            'auth_url'   => $authUrl,
            'player_name' => $playerName,
        ]);
        break;

    case 'callback':
        // Steam 回跳：openid.mode=id_res + openid.identity + openid.return_to（含 _sid）
        // ★ Steam OpenID 无状态版不返回 assoc_handle（不支持 associate），只强制 identity
        $identity = getParam('openid.identity');
        $assocHandle = getParam('openid.assoc_handle');
        $returnTo = getParam('openid.return_to');
        if ($identity === '') {
            error('Steam 回调参数缺失（identity）', 400);
        }
        // ★ 2026-12-04 取证：原始 QUERY_STRING 全量落盘（绕过 PHP 参数名规范化，
        //   供 FTP 事后核对 Steam 到底回了什么参数、check 到底发了什么、Steam 回了什么）。
        @file_put_contents(__DIR__ . '/steam_debug.log',
            date('c') . " query_string=" . ($_SERVER['QUERY_STRING'] ?? '(empty)')
            . " remote=" . ($_SERVER['REMOTE_ADDR'] ?? '') . "\n", FILE_APPEND);
        // ★ 会话定位：优先从 return_to 解析 _sid（create_session 时拼入，Steam 原样回传）；
        //   解析不到（玩家手动打开回调页）再按玩家名查最新 pending 兜底。
        $row = null;
        if ($returnTo !== '' && preg_match('/[?&]_sid=([a-zA-Z0-9_]+)/', $returnTo, $m)) {
            $st = $db->prepare("SELECT * FROM mc_auth_sessions WHERE session_id = ?");
            $st->execute([$m[1]]);
            $row = $st->fetch(PDO::FETCH_ASSOC);
        }
        if ($row === false) {
            $st = $db->prepare("SELECT * FROM mc_auth_sessions
                WHERE provider='steam' AND status='pending'
                ORDER BY created_at DESC LIMIT 1");
            $st->execute();
            $row = $st->fetch(PDO::FETCH_ASSOC);
        }
        if (!$row) error('Steam 会话不存在或已完成', 404);
        if (time() > (int)$row['expires_at']) {
            $db->prepare("UPDATE mc_auth_sessions SET status='expired' WHERE session_id=?")->execute([$row['session_id']]);
            error('会话已过期', 410);
        }
        // ③ check_authentication 二次验证（Steam 返回 is_valid:true 才有效）
        // ★ 2026-12-04 技术分析定案（用户提供）：Steam OpenID 2.0 无 realm 注册步骤，
        //   is_valid:false 的真因 = check 时必须把 Steam 回传的全部参数（含 return_to）
        //   一字不差回传，漏一个/改一个/解码不对 Steam 就拒。旧版手工挑参数（identity/
        //   claimed_id/return_to）= stateless 模式丢参数高危写法。
        // ★ 修法：从原始 QUERY_STRING 逐字解析全部 openid.* 参数原样回传
        //   （绕过 PHP 把 openid.return_to 规范化成 openid_return_to 的改名）。
        $checkParams = [];
        foreach (explode('&', (string)($_SERVER['QUERY_STRING'] ?? '')) as $pair) {
            $pos = strpos($pair, '=');
            if ($pos === false) continue;
            $k = urldecode(substr($pair, 0, $pos));
            $v = urldecode(substr($pair, $pos + 1));
            if (strncmp($k, 'openid', 6) === 0) $checkParams[$k] = $v;
        }
        $checkParams['openid.ns'] = 'http://specs.openid.net/auth/2.0';
        $checkParams['openid.mode'] = 'check_authentication';
        $checkUrl = 'https://steamcommunity.com/openid/login?' . http_build_query($checkParams);
        $check = steamHttp($checkUrl);
        $body = (string)$check['body'];
        @file_put_contents(__DIR__ . '/steam_debug.log',
            date('c') . " check_url=" . $checkUrl . " http=" . $check['http_code']
            . " body=" . str_replace(["\r", "\n"], ' ', mb_substr($body, 0, 300)) . "\n\n", FILE_APPEND);
        // Steam 验证通过返回 'is_valid:true'；失败返回 'is_valid:false'
        if (strpos($body, 'is_valid:true') === false) {
            @error_log('[steam_oauth] check_authentication 失败 http=' . $check['http_code'] . ' body=' . mb_substr($body, 0, 200));
            $db->prepare("UPDATE mc_auth_sessions SET status='failed' WHERE session_id=? AND status<>'verified'")->execute([$row['session_id']]);
            http_response_code(400);
            header('Content-Type: text/html; charset=utf-8', true);
            while (ob_get_level() > 0) { @ob_end_clean(); }
            echo '<!DOCTYPE html><html><head><meta charset="utf-8"><title>Steam 授权失败</title></head><body style="font-family:sans-serif;background:#1a1a2e;color:#fff;display:flex;justify-content:center;align-items:center;min-height:100vh;padding:20px;margin:0"><div style="background:#16213e;padding:40px;border-radius:12px;max-width:440px"><h2>❌ Steam 授权失败</h2><p style="color:#facc15">Steam 返回验证失败（可能未登录或会话已过期），请返回游戏重新发起</p><p style="color:#888;font-size:13px">' . htmlspecialchars(mb_substr($body, 0, 150)) . '</p><p style="margin-top:18px"><a style="color:#4ade80" href="javascript:history.back()">返回</a></p></div></body></html>';
            exit;
        }
        // ④ 从 identity 提取 steamid64：https://steamcommunity.com/openid/id/<steamid64>
        $steamId = '';
        if (preg_match('#^https://steamcommunity\.com/openid/id/(\d+)$#', $identity, $m)) {
            $steamId = $m[1];
        }
        if ($steamId === '') {
            $db->prepare("UPDATE mc_auth_sessions SET status='failed' WHERE session_id=? AND status<>'verified'")->execute([$row['session_id']]);
            error('Steam 身份格式异常: ' . $identity, 400);
        }
        // ⑤ 写 verified（gh_account 列存 steamid64，provider='steam' 区分）
        try {
            $st = $db->prepare("UPDATE mc_auth_sessions SET status='verified',
                gh_account=?, gh_email='', verified_at=? WHERE session_id=?");
            $st->execute([$steamId, time(), $row['session_id']]);
        } catch (Throwable $e) {
            @error_log('[steam_oauth] 写库异常: ' . $e->getMessage());
            error('授权成功但写入凭证失败', 500);
        }
        // 浏览器提示
        while (ob_get_level() > 0) { @ob_end_clean(); }
        header('Content-Type: text/html; charset=utf-8', true);
        echo '<!DOCTYPE html><html><head><meta charset="utf-8"><title>Steam 授权成功</title></head><body style="font-family:monospace;text-align:center;padding:40px">';
        echo '<h2 style="color:#66c0f4">✓ Steam 授权成功</h2>';
        echo '<p>SteamID：<b>' . htmlspecialchars($steamId) . '</b></p>';
        echo '<p>正在等待游戏内登录… 请返回游戏</p>';
        echo '<script>setTimeout(function(){ window.close(); }, 8000);</script>';
        echo '</body></html>';
        exit;

    case 'check_session':
        $sessionId = getParam('session_id');
        if ($sessionId === '') error('session_id 参数缺失');
        $st = $db->prepare("SELECT * FROM mc_auth_sessions WHERE session_id = ?");
        $st->execute([$sessionId]);
        $row = $st->fetch(PDO::FETCH_ASSOC);
        if (!$row) error('会话不存在', 404);
        if ($row['status'] === 'pending' && (int)$row['expires_at'] > 0 && time() > (int)$row['expires_at']) {
            $db->prepare("UPDATE mc_auth_sessions SET status='expired' WHERE session_id=?")->execute([$sessionId]);
            $row['status'] = 'expired';
        }
        success([
            'status'     => $row['status'],
            'player_name' => $row['player_name'],
            'provider'   => $row['provider'] ?? 'steam',
            'gh_account' => $row['gh_account'] ?? '',
            'gh_email'   => $row['gh_email'] ?? '',
        ]);
        break;

    default:
        error('未知 action');
}

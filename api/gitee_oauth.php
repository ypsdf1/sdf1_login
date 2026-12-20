<?php
/**
 * Gitee OAuth 登录 - 第三方登录凭证绑定
 *
 * 流程：
 * 1. Java 调 create_session → 生成 Gitee 授权 URL → 返回给 Java
 * 2. 玩家浏览器打开 URL → Gitee 登录授权 → 回调到本文件 callback
 * 3. callback 处理 code → 换 token → 拉取 user 信息 → 存 mc_auth_sessions(status=verified)
 * 4. Java 轮询 check_session → 命中 verified 后写入玩家 gh_account/gh_email
 *
 * 凭证来源：Web/img.json 的 oauth.gitee 段（占位符进 git，真值由运维
 * 单独 FTP 上传到 /plugin/img.json，不经 git）。account.json 里的
 * "gitee oauth" 段是参考真值，部署时由运维同步到 img.json。
 *
 * 回调地址：动态（按 host+脚本目录，test12/生产 各自匹配 Gitee 控制台白名单）
 *   （需在 Gitee OAuth 应用配置中注册为「重定向 URL」）
 */

header('Content-Type: application/json; charset=utf-8');
header('Access-Control-Allow-Origin: *');

// 加载密钥配置
require_once __DIR__ . '/pay_secrets.php';
require_once __DIR__ . '/../security.php';
require_once __DIR__ . '/../config.php';
require_once __DIR__ . '/../captcha_guard.php';

// ===== IP 黑名单拦截（与 minecraft_auth.php 同逻辑）=====
function giteeAuthIpBlacklisted() {
    if (PHP_SAPI === 'cli') return false;
    $ip = $_SERVER['REMOTE_ADDR'] ?? '';
    if ($ip === '') return false;
    if (isset($_REQUEST['secret']) && $_REQUEST['secret'] === SECRET_KEY) return false;
    try {
        $path = sqlDbFile('java');
        if (!file_exists($path)) return false;
        $w = new PDO('sqlite:' . $path);
        $w->setAttribute(PDO::ATTR_ERRMODE, PDO::ERRMODE_EXCEPTION);
        $st = $w->prepare("SELECT 1 FROM web_ip_blacklist WHERE ip = ? AND (expire = 0 OR expire > ?) LIMIT 1");
        $st->execute([$ip, time()]);
        if (!$st->fetch()) return false;
        $token = isset($_REQUEST['web_token']) ? (string)$_REQUEST['web_token'] : '';
        if ($token === '') return true;
        $t = $w->prepare("SELECT created_at, expire_seconds FROM weblogin_tokens WHERE web_token = ? LIMIT 1");
        $t->execute([$token]);
        $row = $t->fetch(PDO::FETCH_ASSOC);
        return !($row && (time() - (int)$row['created_at']) <= (int)$row['expire_seconds']);
    } catch (\Throwable $e) {
        return false;
    }
}
if (giteeAuthIpBlacklisted()) {
    http_response_code(403);
    while (ob_get_level() > 0) { @ob_end_clean(); }
    echo json_encode(['success' => false, 'blocked_ip' => true,
        'message' => '该IP已被服务器封禁，需在游戏内执行 /web 获取授权token后才能访问'], JSON_UNESCAPED_UNICODE);
    exit;
}

function success($data = null) {
    while (ob_get_level() > 0) { @ob_end_clean(); }
    echo json_encode(['success' => true, 'data' => $data], JSON_UNESCAPED_UNICODE);
    exit;
}
function error($msg, $code = 400) {
    while (ob_get_level() > 0) { @ob_end_clean(); }
    http_response_code($code);
    echo json_encode(['success' => false, 'error' => $msg], JSON_UNESCAPED_UNICODE);
    exit;
}
function getParam($key, $default = '') {
    return isset($_GET[$key]) ? trim($_GET[$key]) : $default;
}

// ===== 读取 Gitee OAuth 凭证 =====
function loadGiteeCreds() {
    // img.json 优先（真值），account.json 兜底（参考）
    $candidates = [
        __DIR__ . '/../img.json',
        __DIR__ . '/../../Sdf1_login/account.json',
        __DIR__ . '/../../../Sdf1_login/account.json',
    ];
    foreach ($candidates as $f) {
        if (!is_file($f)) continue;
        $raw = @file_get_contents($f);
        if ($raw === false) continue;
        $j = @json_decode($raw, true);
        if (!is_array($j)) continue;
        // ★ 2026-12-04：优先读顶层 oauth.gitee（新格式），兜底读 "gitee oauth"（旧格式兼容）
        $sec = $j['oauth']['gitee'] ?? ($j['gitee oauth'] ?? null);
        if (is_array($sec) && !empty($sec['Client ID']) && !empty($sec['Client Secret'])) {
            return [
                'client_id' => $sec['Client ID'],
                'client_secret' => $sec['Client Secret'],
            ];
        }
    }
    return null;
}

// ===== 会话表（与 minecraft_auth.php 共用 mc_auth_sessions，但用前缀区分）=====
function getDb() {
    $possiblePaths = [
        dirname(__DIR__) . '/data/orders.db',
        dirname(__DIR__) . '/orders.db',
        dirname(__DIR__) . '/../data/orders.db',
        dirname(__DIR__) . '/../orders.db',
    ];
    foreach ($possiblePaths as $path) {
        if (file_exists($path)) {
            $db = new PDO('sqlite:' . $path);
            $db->setAttribute(PDO::ATTR_ERRMODE, PDO::ERRMODE_EXCEPTION);
            $db->exec('PRAGMA busy_timeout=5000'); try { $db->exec('PRAGMA journal_mode=WAL'); } catch (\Throwable $e) { /* 已是 WAL 即可 */ }
            return $db;
        }
    }
    $dir = dirname($possiblePaths[0]);
    if (!is_dir($dir)) @mkdir($dir, 0755, true);
    $db = new PDO('sqlite:' . $possiblePaths[0]);
    $db->setAttribute(PDO::ATTR_ERRMODE, PDO::ERRMODE_EXCEPTION);
    $db->exec('PRAGMA busy_timeout=5000'); try { $db->exec('PRAGMA journal_mode=WAL'); } catch (\Throwable $e) { /* 已是 WAL 即可 */ }
    return $db;
}

function ensureTable($db) {
    $db->exec("CREATE TABLE IF NOT EXISTS mc_auth_sessions (
        session_id TEXT PRIMARY KEY,
        player_name TEXT NOT NULL,
        status TEXT NOT NULL DEFAULT 'pending',
        mc_uuid TEXT DEFAULT '',
        mc_username TEXT DEFAULT '',
        mc_access_token TEXT DEFAULT '',
        ip_address TEXT DEFAULT '',
        provider TEXT DEFAULT 'ms',
        gh_account TEXT DEFAULT '',
        gh_email TEXT DEFAULT '',
        gh_access_token TEXT DEFAULT '',
        created_at INTEGER NOT NULL,
        verified_at INTEGER DEFAULT 0,
        expires_at INTEGER NOT NULL
    )");
    // 兼容老表：补新列
    $cols = $db->query("PRAGMA table_info(mc_auth_sessions)")->fetchAll(PDO::FETCH_ASSOC);
    $names = array_column($cols, 'name');
    foreach (['provider','gh_account','gh_email','gh_access_token'] as $c) {
        if (!in_array($c, $names)) {
            $db->exec("ALTER TABLE mc_auth_sessions ADD COLUMN $c TEXT DEFAULT ''");
        }
    }
    // ★ 2026-12-03：creds 持久化列——create_session 用 oauth.md 兜底值时存真值，
    //   回调（浏览器回跳不带 oauth 密文）按 state=session_id 取回，避免 invalid_client。
    foreach (['cred_client_id','cred_client_secret'] as $c) {
        if (!in_array($c, $names)) {
            $db->exec("ALTER TABLE mc_auth_sessions ADD COLUMN $c TEXT DEFAULT ''");
        }
    }
}

function generateSessionId() {
    return 'gi_' . bin2hex(random_bytes(12)); // gitee 前缀区分
}

// ===== Gitee API 工具 =====
function giteePost($url, $data, $headers = []) {
    $ch = curl_init($url);
    $defaultHeaders = ['Accept: application/json'];
    $hasContentType = false;
    foreach ($headers as $h) {
        if (stripos($h, 'Content-Type:') === 0) $hasContentType = true;
    }
    if (!$hasContentType) $defaultHeaders[] = 'Content-Type: application/x-www-form-urlencoded';
    curl_setopt_array($ch, [
        CURLOPT_POST => true,
        CURLOPT_POSTFIELDS => is_array($data) ? http_build_query($data) : $data,
        CURLOPT_RETURNTRANSFER => true,
        CURLOPT_TIMEOUT => 20,   // 1727: 生产到 gitee.com 出站抖动 15s，12s 太短 → 超时报 Failed to connect
        CURLOPT_CONNECTTIMEOUT => 8,
        CURLOPT_SSL_VERIFYPEER => true,
        CURLOPT_HTTPHEADER => array_merge($defaultHeaders, $headers),
    ]);
    $response = curl_exec($ch);
    $httpCode = curl_getinfo($ch, CURLINFO_HTTP_CODE);
    $error = curl_error($ch);
    // PHP8.5 curl_close() 废弃 → 不显式关闭（与 15m44w 续5c 一致）
    return ['body' => $response, 'http_code' => $httpCode, 'error' => $error];
}

// ★ Gitee v5 鉴权接口: GET + Authorization: Bearer <token> (官方文档标准, 非 POST body 传 access_token)
function giteeGetAuth($url, $token) {
    $ch = curl_init($url);
    curl_setopt_array($ch, [
        CURLOPT_RETURNTRANSFER => true,
        CURLOPT_TIMEOUT => 20,   // 1727: 生产到 gitee.com 出站抖动 15s，12s 太短 → 超时报 Failed to connect
        CURLOPT_CONNECTTIMEOUT => 8,
        CURLOPT_SSL_VERIFYPEER => true,
        CURLOPT_HTTP_VERSION => CURL_HTTP_VERSION_1_1,
    ]);
    curl_setopt($ch, CURLOPT_HTTPHEADER, [
        'Accept: application/json',
        'Authorization: Bearer ' . $token,
        'User-Agent: Sdf1-login/1.0',
    ]);
    $response = curl_exec($ch);
    $httpCode = curl_getinfo($ch, CURLINFO_HTTP_CODE);
    $error = curl_error($ch);
    return ['body' => $response, 'http_code' => $httpCode, 'error' => $error];
}

// ===== 主逻辑 =====
$action = getParam('action', 'create_session');
$secret = getParam('secret', '');

// ★ 回调识别: Gitee 回跳时 redirect_uri 是纯路径(不带 ?action=callback), 靠 code 参数识别
//   无 action 参数但带 code(且无 secret) → 视为 callback(浏览器回跳)
if ($action !== 'callback' && getParam('code', '') !== '' && $secret === '') {
    $action = 'callback';
}
if ($secret !== SECRET_KEY) {
    // callback 是浏览器回调，无需 secret；其它 action 必须带
    if ($action !== 'callback') {
        error('密钥错误', 401);
    }
}

$creds = loadGiteeCreds();
// ★ oauth.md 加签兜底（Java 侧 OauthFallback.buildOauthCiphertext 传 oauth=<密文>）：
//   img.json 缺 "gitee oauth" 段时，解密 Java 加签传来的 oauth 密文取 Gitee 真值。
//   算法与 gh_oauth.php 完全一致（HMAC-SHA256，密钥=SECRET_KEY）：
//     payload=base64("id\x1Fsecret"); mac=base64(hash_hmac('sha256',payload,secret,true)); oauth=payload.mac
$fbUsed = false;   // ★ 2026-12-03：标记兜底是否生效（create_session 落库供回调取回）
if ($creds === null && $action !== 'callback') {
    $cipher = trim((string)(isset($_GET['oauth']) ? $_GET['oauth'] : ''));
    $fbId = ''; $fbSec = '';
    if ($cipher !== '') {
        $dot = strrpos($cipher, '.');
        if ($dot !== false) {
            $payload = substr($cipher, 0, $dot);
            $mac     = substr($cipher, $dot + 1);
            $expect  = base64_encode(hash_hmac('sha256', $payload, SECRET_KEY, true));
            if (hash_equals($expect, $mac)) {
                $raw = base64_decode($payload, true);
                if ($raw !== false) {
                    $pp = explode(chr(0x1F), $raw, 2);   // ★ 2026-12-03：\u001F 在 PHP 双引号不是合法转义（字面6字符），必须 chr(0x1F)
                    if (count($pp) === 2) { $fbId = trim($pp[0]); $fbSec = trim($pp[1]); }
                }
            }
        }
    }
    if ($fbId !== '' && $fbSec !== '') {
        $creds = ['client_id' => $fbId, 'client_secret' => $fbSec];
        $fbUsed = true;   // ★ 2026-12-03：标记兜底生效（create_session 落库供回调取回）
        @error_log('[gitee_oauth.php] Gitee 凭证用 oauth.md 加签兜底（img.json 缺 oauth.gitee 段）');
    }
}
// ★ 2026-12-03 三次修复：旧门控「非 callback 且 creds 空 → 500」把 check_session
//   （Java 轮询）也拦了——img.json 损毁态 creds=null → 轮询直接 500「未配置」终止，
//   回调明明已写库 verified，Java 却永远拿不到。callback 的 creds 已从会话行取回、
//   check_session 根本不需要 creds——只有 create_session（拼 auth_url）才必须非空。
if ($action === 'create_session' && $creds === null) {
    error('Gitee OAuth 未配置（img.json 缺 oauth.gitee 段）', 500);
}

$db = getDb();
ensureTable($db);
// ★ 11-30 修复：回调 URL 不能写死 /plugin——test12 站发起 Gitee 授权会命中 Gitee 控制台白名单
//   里不存在的组合 → 报『无效的回调 url』。按当前 host + 脚本目录动态取。
$host      = isset($_SERVER['HTTP_HOST']) ? $_SERVER['HTTP_HOST'] : 'caoyuan.ypshidifu.cn';
$scheme    = 'https';
// ★ 11-30 三次修复：SCRIPT_NAME 去掉脚本自身尾巴，剩余即真实站点目录（/plugin 或 /test12）
//   不受 Nginx fast-cgi 是否 rewrite index.php 影响（SCRIPT_NAME 恒为 PHP 脚本真实路径）。
$_sn   = $_SERVER['SCRIPT_NAME'] ?? '';
$_tail = '/api/gitee_oauth.php';
$_base = substr($_sn, 0, -strlen($_tail));   // /plugin/api/gitee_oauth.php -> /plugin
$_base = ($_base === '') ? '' : rtrim($_base, '/');  // 兼容 SCRIPT_NAME=/index.php 等异常 -> 空
// ★ 11-30 四次修复：Gitee 白名单只注册纯 path（不带 ?action=callback），OAuth 校验只看 path 忽略 query。
//   旧写死版带 ?action=callback → Gitee 把查询串当 path 一部分匹配 → 报「无效的登录回调地址」。
//   动态化后必须去掉查询串，redirect_uri 只拼到 /api/gitee_oauth.php。
$callbackUrl = $scheme . '://' . $host . $_base . '/api/gitee_oauth.php';

switch ($action) {
    case 'create_session':
        $playerName = getParam('player');
        if ($playerName === '') error('player 参数缺失');
        $sessionId = generateSessionId();
        $now = time();
        $st = $db->prepare("INSERT INTO mc_auth_sessions
            (session_id, player_name, status, provider, ip_address, created_at, expires_at)
            VALUES (?, ?, 'pending', 'gitee', ?, ?, ?)");
        $ip = $_SERVER['REMOTE_ADDR'] ?? '';
        $st->execute([$sessionId, $playerName, $ip, $now, $now + 600]);
        // ★ 2026-12-03：用了 oauth.md 兜底就把真值落库——回调（浏览器回跳不带密文）按
        //   state=session_id 查会话行取回，否则回调阶段 creds 空 → Gitee invalid_client。
        if ($fbUsed) {
            try {
                $db->prepare("UPDATE mc_auth_sessions SET cred_client_id=?, cred_client_secret=? WHERE session_id=?")
                    ->execute([$creds['client_id'], $creds['client_secret'], $sessionId]);
            } catch (Throwable $e) { @error_log('[gitee_oauth] 落库 creds 失败: ' . $e->getMessage()); }
        }

        $redirectUri = urlencode($callbackUrl);
        $authUrl = 'https://gitee.com/oauth/authorize?'
            . http_build_query([
                'client_id' => $creds['client_id'],
                'redirect_uri' => $callbackUrl,
                'response_type' => 'code',
                'scope' => 'user_info',
                'state' => $sessionId,
            ]);
        success([
            'session_id' => $sessionId,
            'auth_url' => $authUrl,
        ]);
        break;

    case 'callback':
        $code = getParam('code');
        $state = getParam('state');
        $err = getParam('error');
        if ($err !== '') {
            http_response_code(400);
            header('Content-Type: text/html; charset=utf-8', true);
            while (ob_get_level() > 0) { @ob_end_clean(); }
            echo '<h2>Gitee 授权失败</h2><p>' . htmlspecialchars($err) . '</p><p><a href="javascript:history.back()">返回</a></p>';
            exit;
        }
        if ($code === '' || $state === '') {
            error('code/state 参数缺失');
        }
        // 查 session
        $st = $db->prepare("SELECT * FROM mc_auth_sessions WHERE session_id = ?");
        $st->execute([$state]);
        $row = $st->fetch(PDO::FETCH_ASSOC);
        if (!$row) error('会话不存在', 404);
        if (time() > (int)$row['expires_at']) {
            $db->prepare("UPDATE mc_auth_sessions SET status='expired' WHERE session_id=?")->execute([$state]);
            error('会话已过期', 410);
        }
        // ★ 2026-12-03：create_session 用 oauth.md 兜底时 creds 已落库——回调（浏览器回跳
        //   不带 oauth 密文）从会话行取回，否则 img.json 损毁态 creds 空 → invalid_client。
        if (!empty($row['cred_client_id'])) {
            $creds = ['client_id' => (string)$row['cred_client_id'], 'client_secret' => (string)$row['cred_client_secret']];
            @error_log('[gitee_oauth] 回调取回 oauth.md 兜底 creds（session=' . $state . '）');
        }
        // 换 token
        $tokenUrl = 'https://gitee.com/oauth/token';
        $res = giteePost($tokenUrl, [
            'client_id' => $creds['client_id'],
            'client_secret' => $creds['client_secret'],
            'grant_type' => 'authorization_code',
            'code' => $code,
            'redirect_uri' => $callbackUrl,
        ]);
        if ($res['http_code'] !== 200 && $res['http_code'] !== 201) {
            $db->prepare("UPDATE mc_auth_sessions SET status='failed' WHERE session_id=? AND status='pending'")->execute([$state]);
            $rawBody = (string)$res['body'];
            // code 失效/拒绝类 Gitee 业务错误 -> 友好 HTML 页(非 502)
            $isBiz = (stripos($rawBody,'invalid_grant')!==false || stripos($rawBody,'invalid_client')!==false
                     || stripos($rawBody,'access_denied')!==false || stripos($rawBody,'失效')!==false);
            if ($isBiz) {
                http_response_code(400);
                header('Content-Type: text/html; charset=utf-8', true);
                while (ob_get_level() > 0) { @ob_end_clean(); }
                echo '<!DOCTYPE html><html><head><meta charset="utf-8"><title>Gitee 授权失败</title>';
                echo '<style>body{font-family:sans-serif;display:flex;justify-content:center;align-items:center;height:100vh;background:#1a1a2e;color:#fff;margin:0}.card{background:#16213e;padding:40px;border-radius:12px;text-align:center;max-width:420px}.icon{font-size:44px}</style></head><body><div class="card">';
                echo '<div class="icon">' . '❌' . '</div><h2>Gitee 授权失败</h2>';
                echo '<p style="color:#facc15">授权码已失效或授权被拒绝，请返回游戏重新发起 Gitee 授权</p>';
                echo '<p style="color:#888;font-size:13px">' . htmlspecialchars(mb_substr($rawBody, 0, 150)) . '</p>';
                echo '<p style="margin-top:18px"><a style="color:#4ade80" href="javascript:history.back()">返回</a></p></div></body></html>';
                exit;
            }
            // curl 网络失败(http_code=0) 或 Gitee 服务端异常 -> 友好页(非 502)
            if ($res['http_code'] === 0 || $res['http_code'] === 0) {
                http_response_code(503);
                header('Content-Type: text/html; charset=utf-8', true);
                while (ob_get_level() > 0) { @ob_end_clean(); }
                echo '<!DOCTYPE html><html><head><meta charset="utf-8"><title>Gitee 授权异常</title></head><body style="font-family:sans-serif;background:#1a1a2e;color:#fff;display:flex;justify-content:center;align-items:center;min-height:100vh;padding:20px;margin:0"><div style="background:#16213e;padding:40px;border-radius:12px;max-width:440px"><h2>Gitee 授权异常</h2><p style="color:#facc15">服务端连接 Gitee 接口超时，请重新发起 Gitee 授权</p><p style="color:#888;font-size:13px">' . htmlspecialchars((string)$res['error']) . '</p><p style="margin-top:18px"><a style="color:#4ade80" href="javascript:history.back()">返回</a></p></div></body></html>';
                exit;
            }
            http_response_code(503);
            header('Content-Type: text/html; charset=utf-8', true);
            while (ob_get_level() > 0) { @ob_end_clean(); }
            echo '<!DOCTYPE html><html><head><meta charset="utf-8"><title>Gitee 授权异常</title></head><body style="font-family:sans-serif;background:#1a1a2e;color:#fff;display:flex;justify-content:center;align-items:center;min-height:100vh;padding:20px;margin:0"><div style="background:#16213e;padding:40px;border-radius:12px;max-width:440px"><h2>Gitee 授权异常</h2><p style="color:#facc15">服务端交换 Gitee 授权码失败，请重新发起 Gitee 授权</p><p style="color:#888;font-size:13px">http=' . (int)$res['http_code'] . ' body=' . htmlspecialchars(mb_substr($rawBody,0,150)) . '</p><p style="margin-top:18px"><a style="color:#4ade80" href="javascript:history.back()">返回</a></p></div></body></html>';
            exit;
        }
        $tokenData = json_decode((string)$res['body'], true);
        // ★ 网络抖动保护: Gitee token 接口偶发空响应/半程中断 → 重试一次, 仍失败才 503 友好页(非 502)
        if (!is_array($tokenData) || empty($tokenData['access_token'])) {
            $res2 = giteePost($tokenUrl, [
                'client_id' => $creds['client_id'],
                'client_secret' => $creds['client_secret'],
                'grant_type' => 'authorization_code',
                'code' => $code,
                'redirect_uri' => $callbackUrl,
            ]);
            $tokenData = json_decode((string)$res2['body'], true);
        }
        if (!is_array($tokenData) || empty($tokenData['access_token'])) {
            $db->prepare("UPDATE mc_auth_sessions SET status='failed' WHERE session_id=? AND status='pending'")->execute([$state]);
            http_response_code(503);
            header('Content-Type: text/html; charset=utf-8', true);
            while (ob_get_level() > 0) { @ob_end_clean(); }
            echo '<!DOCTYPE html><html><head><meta charset="utf-8"><title>Gitee 授权异常</title></head><body style="font-family:sans-serif;background:#1a1a2e;color:#fff;display:flex;justify-content:center;align-items:center;min-height:100vh;padding:20px;margin:0"><div style="background:#16213e;padding:40px;border-radius:12px;max-width:440px"><h2>Gitee 授权异常</h2><p style="color:#facc15">服务端连接 Gitee 接口异常，请重新发起 Gitee 授权</p><p style="color:#888;font-size:13px">重试后 access_token 仍缺失，多为出网抖动，稍后再试一次即可</p><p style="margin-top:18px"><a style="color:#4ade80" href="javascript:history.back()">返回</a></p></div></body></html>';
            exit;
        }
        $accessToken = $tokenData['access_token'];
        // 拉 user 信息
        $userRes = giteeGetAuth('https://gitee.com/api/v5/user', $accessToken);
        // ★ user 拉取偶发网络异常也重试一次 + 失败走 503 友好页(非 502)
        if ($userRes['http_code'] !== 200) {
            $userRes = giteeGetAuth('https://gitee.com/api/v5/user', $accessToken);
        }
        if ($userRes['http_code'] !== 200) {
            $db->prepare("UPDATE mc_auth_sessions SET status='failed' WHERE session_id=? AND status='pending'")->execute([$state]);
            http_response_code(503);
            header('Content-Type: text/html; charset=utf-8', true);
            while (ob_get_level() > 0) { @ob_end_clean(); }
            echo '<!DOCTYPE html><html><head><meta charset="utf-8"><title>Gitee 授权异常</title></head><body style="font-family:sans-serif;background:#1a1a2e;color:#fff;display:flex;justify-content:center;align-items:center;min-height:100vh;padding:20px;margin:0"><div style="background:#16213e;padding:40px;border-radius:12px;max-width:440px"><h2>Gitee 授权异常</h2><p style="color:#facc15">服务端拉取 Gitee 用户信息失败，请重新发起 Gitee 授权</p><p style="color:#888;font-size:13px">重试后仍异常，多为出网抖动，稍后再试一次即可</p><p style="margin-top:18px"><a style="color:#4ade80" href="javascript:history.back()">返回</a></p></div></body></html>';
            exit;
        }
        $user = json_decode((string)$userRes['body'], true);
        if (!is_array($user) || empty($user['login'])) {
            $db->prepare("UPDATE mc_auth_sessions SET status='failed' WHERE session_id=? AND status='pending'")->execute([$state]);
            http_response_code(503);
            header('Content-Type: text/html; charset=utf-8', true);
            while (ob_get_level() > 0) { @ob_end_clean(); }
            echo '<!DOCTYPE html><html><head><meta charset="utf-8"><title>Gitee 授权异常</title></head><body style="font-family:sans-serif;background:#1a1a2e;color:#fff;display:flex;justify-content:center;align-items:center;min-height:100vh;padding:20px;margin:0"><div style="background:#16213e;padding:40px;border-radius:12px;max-width:440px"><h2>Gitee 授权异常</h2><p style="color:#facc15">服务端获取 Gitee 用户信息异常，请重新发起 Gitee 授权</p><p style="color:#888;font-size:13px">http=' . (int)$userRes['http_code'] . ' body=' . htmlspecialchars(substr((string)$userRes['body'],0,120)) . '</p><p style="margin-top:18px"><a style="color:#4ade80" href="javascript:history.back()">返回</a></p></div></body></html>';
            exit;
        }
        $giteeLogin = $user['login'];
        $giteeEmail = $user['email'] ?? '';
        // Gitee 的 email 可能是 null，走 /v5/emails 接口拿（access_token 作 query 参数）
        if ($giteeEmail === '' || $giteeEmail === null) {
            $emailRes = giteeGetAuth('https://gitee.com/api/v5/emails?access_token=' . urlencode($accessToken), $accessToken);
            if ($emailRes['http_code'] === 200) {
                $emails = json_decode((string)$emailRes['body'], true);
                if (is_array($emails)) {
                    foreach ($emails as $e) {
                        if (!empty($e['email']) && !empty($e['primary'])) {
                            $giteeEmail = $e['email'];
                            break;
                        }
                    }
                    if ($giteeEmail === '') {
                        foreach ($emails as $e) {
                            if (!empty($e['email'])) { $giteeEmail = $e['email']; break; }
                        }
                    }
                }
            }
        }
        // 写 session 为 verified
        try {
            $st = $db->prepare("UPDATE mc_auth_sessions SET status='verified',
                gh_account=?, gh_email=?, gh_access_token=?, verified_at=?
                WHERE session_id=?");
            $st->execute([$giteeLogin, $giteeEmail, $accessToken, time(), $state]);
        } catch (\Throwable $e) {
            @error_log('[gitee_oauth] 写库异常: ' . $e->getMessage());
            http_response_code(500);
            header('Content-Type: text/html; charset=utf-8', true);
            while (ob_get_level() > 0) { @ob_end_clean(); }
            echo '<!DOCTYPE html><html><head><meta charset="utf-8"><title>Gitee 授权异常</title></head><body style="font-family:sans-serif;background:#1a1a2e;color:#fff;display:flex;justify-content:center;align-items:center;min-height:100vh;padding:20px;margin:0"><div style="background:#16213e;padding:40px;border-radius:12px;max-width:440px"><h2>Gitee 授权异常</h2><p style="color:#facc15">授权成功但写入凭证失败，请返回游戏重新授权</p><p style="color:#888;font-size:13px">' . htmlspecialchars($e->getMessage()) . '</p><p style="margin-top:18px"><a style="color:#4ade80" href="javascript:history.back()">返回</a></p></div></body></html>';
            exit;
        }

        // 浏览器提示（玩家点完授权后看到）
        while (ob_get_level() > 0) { @ob_end_clean(); }
        header('Content-Type: text/html; charset=utf-8', true);
        echo '<!DOCTYPE html><html><head><meta charset="utf-8"><title>Gitee 授权成功</title></head><body style="font-family:monospace;text-align:center;padding:40px">';
        echo '<h2 style="color:#4d90fe">✓ Gitee 授权成功</h2>';
        echo '<p>账号：<b>' . htmlspecialchars($giteeLogin) . '</b></p>';
        echo $giteeEmail !== '' ? '<p>邮箱：<b>' . htmlspecialchars($giteeEmail) . '</b></p>' : '';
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
            'status' => $row['status'],
            'player_name' => $row['player_name'],
            'provider' => $row['provider'] ?? 'gitee',
            'gh_account' => $row['gh_account'] ?? '',
            'gh_email' => $row['gh_email'] ?? '',
        ]);
        break;

    default:
        error('未知 action');
}
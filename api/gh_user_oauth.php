<?php
/**
 * GitHub 用户 OAuth 登录 - 第三方登录凭证绑定
 * 与 gitee_oauth.php 同构，但走 GitHub OAuth App 流程
 * 凭证来源：img.json "github oauth" 段（Client ID / Client secrets）
 * 回调地址：https://caoyuan.ypshidifu.cn/api/gh_user_oauth.php?action=callback
 * scope：user:email（只读，不写 GitHub 邮箱）
 */
header('Content-Type: application/json; charset=utf-8');
header('Access-Control-Allow-Origin: *');

require_once __DIR__ . '/pay_secrets.php';
require_once __DIR__ . '/../security.php';
require_once __DIR__ . '/../config.php';
require_once __DIR__ . '/../captcha_guard.php';

function ghUserIpBlacklisted() {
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
if (ghUserIpBlacklisted()) {
    http_response_code(403);
    while (ob_get_level() > 0) { @ob_end_clean(); }
    echo json_encode(['success' => false, 'blocked_ip' => true,
        'message' => '该IP已被服务器封禁'], JSON_UNESCAPED_UNICODE);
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

function loadGhCreds() {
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
        $sec = $j['github oauth'] ?? null;
        if (is_array($sec) && !empty($sec['Client ID']) && !empty($sec['Client secrets'])) {
            return [
                'client_id' => $sec['Client ID'],
                'client_secret' => $sec['Client secrets'],
            ];
        }
    }
    return null;
}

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
            $db->exec('PRAGMA journal_mode=WAL');
            return $db;
        }
    }
    $dir = dirname($possiblePaths[0]);
    if (!is_dir($dir)) @mkdir($dir, 0755, true);
    $db = new PDO('sqlite:' . $possiblePaths[0]);
    $db->setAttribute(PDO::ATTR_ERRMODE, PDO::ERRMODE_EXCEPTION);
    $db->exec('PRAGMA journal_mode=WAL');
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
    $cols = $db->query("PRAGMA table_info(mc_auth_sessions)")->fetchAll(PDO::FETCH_ASSOC);
    $names = array_column($cols, 'name');
    foreach (['provider','gh_account','gh_email','gh_access_token'] as $c) {
        if (!in_array($c, $names)) {
            $db->exec("ALTER TABLE mc_auth_sessions ADD COLUMN $c TEXT DEFAULT ''");
        }
    }
}

function generateSessionId() {
    return 'gh_' . bin2hex(random_bytes(12));
}

function ghPost($url, $data, $headers = []) {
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
        CURLOPT_TIMEOUT => 30,
        CURLOPT_SSL_VERIFYPEER => true,
        CURLOPT_HTTPHEADER => array_merge($defaultHeaders, $headers),
    ]);
    $response = curl_exec($ch);
    $httpCode = curl_getinfo($ch, CURLINFO_HTTP_CODE);
    $error = curl_error($ch);
    return ['body' => $response, 'http_code' => $httpCode, 'error' => $error];
}

$action = getParam('action', 'create_session');
$secret = getParam('secret', '');
if ($secret !== SECRET_KEY && $action !== 'callback') error('密钥错误', 401);

$creds = loadGhCreds();
if ($action !== 'callback' && $creds === null) {
    error('GitHub OAuth 未配置（img.json 缺 github oauth 段）', 500);
}

$db = getDb();
ensureTable($db);
$callbackUrl = 'https://caoyuan.ypshidifu.cn/api/gh_user_oauth.php?action=callback';

switch ($action) {
    case 'create_session':
        $playerName = getParam('player');
        if ($playerName === '') error('player 参数缺失');
        $sessionId = generateSessionId();
        $now = time();
        $st = $db->prepare("INSERT INTO mc_auth_sessions
            (session_id, player_name, status, provider, ip_address, created_at, expires_at)
            VALUES (?, ?, 'pending', 'github', ?, ?, ?)");
        $ip = $_SERVER['REMOTE_ADDR'] ?? '';
        $st->execute([$sessionId, $playerName, $ip, $now, $now + 600]);

        $authUrl = 'https://github.com/login/oauth/authorize?'
            . http_build_query([
                'client_id' => $creds['client_id'],
                'redirect_uri' => $callbackUrl,
                'scope' => 'user:email',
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
            while (ob_get_level() > 0) { @ob_end_clean(); }
            echo '<h2>GitHub 授权失败</h2><p>' . htmlspecialchars($err) . '</p>';
            exit;
        }
        if ($code === '' || $state === '') error('code/state 参数缺失');

        $st = $db->prepare("SELECT * FROM mc_auth_sessions WHERE session_id = ?");
        $st->execute([$state]);
        $row = $st->fetch(PDO::FETCH_ASSOC);
        if (!$row) error('会话不存在', 404);
        if (time() > (int)$row['expires_at']) {
            $db->prepare("UPDATE mc_auth_sessions SET status='expired' WHERE session_id=?")->execute([$state]);
            error('会话已过期', 410);
        }
        // 换 token（Basic auth）
        $tokenUrl = 'https://github.com/login/oauth/access_token';
        $basic = base64_encode($creds['client_id'] . ':' . $creds['client_secret']);
        $res = ghPost($tokenUrl, [
            'grant_type' => 'authorization_code',
            'code' => $code,
            'redirect_uri' => $callbackUrl,
        ], ['Authorization: Basic ' . $basic]);
        if ($res['http_code'] !== 200) {
            $db->prepare("UPDATE mc_auth_sessions SET status='failed' WHERE session_id=?")->execute([$state]);
            error('token 交换失败: ' . mb_substr((string)$res['body'], 0, 200), 502);
        }
        $tokenData = json_decode((string)$res['body'], true);
        if (!is_array($tokenData) || empty($tokenData['access_token'])) {
            $db->prepare("UPDATE mc_auth_sessions SET status='failed' WHERE session_id=?")->execute([$state]);
            error('access_token 缺失', 502);
        }
        $accessToken = $tokenData['access_token'];
        // 拉 user
        $userRes = ghPost('https://api.github.com/user', [
            'access_token' => $accessToken,
        ]);
        if ($userRes['http_code'] !== 200) {
            $db->prepare("UPDATE mc_auth_sessions SET status='failed' WHERE session_id=?")->execute([$state]);
            error('user 拉取失败: ' . mb_substr((string)$userRes['body'], 0, 200), 502);
        }
        $user = json_decode((string)$userRes['body'], true);
        if (!is_array($user) || empty($user['login'])) {
            $db->prepare("UPDATE mc_auth_sessions SET status='failed' WHERE session_id=?")->execute([$state]);
            error('user 信息异常', 502);
        }
        $ghLogin = $user['login'];
        $ghEmail = $user['email'] ?? '';
        if ($ghEmail === '' || $ghEmail === null) {
            $emailRes = ghPost('https://api.github.com/user/emails', [
                'access_token' => $accessToken,
            ], ['Accept: application/vnd.github.v3+json']);
            if ($emailRes['http_code'] === 200) {
                $emails = json_decode((string)$emailRes['body'], true);
                if (is_array($emails)) {
                    foreach ($emails as $e) {
                        if (!empty($e['email']) && !empty($e['primary'])) {
                            $ghEmail = $e['email'];
                            break;
                        }
                    }
                    if ($ghEmail === '') {
                        foreach ($emails as $e) {
                            if (!empty($e['email'])) { $ghEmail = $e['email']; break; }
                        }
                    }
                }
            }
        }
        $st = $db->prepare("UPDATE mc_auth_sessions SET status='verified',
            gh_account=?, gh_email=?, gh_access_token=?, verified_at=?
            WHERE session_id=?");
        $st->execute([$ghLogin, $ghEmail, $accessToken, time(), $state]);

        while (ob_get_level() > 0) { @ob_end_clean(); }
        echo '<!DOCTYPE html><html><head><meta charset="utf-8"><title>GitHub 授权成功</title></head><body style="font-family:monospace;text-align:center;padding:40px">';
        echo '<h2 style="color:#181717">✓ GitHub 授权成功</h2>';
        echo '<p>账号：<b>' . htmlspecialchars($ghLogin) . '</b></p>';
        echo $ghEmail !== '' ? '<p>邮箱：<b>' . htmlspecialchars($ghEmail) . '</b></p>' : '';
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
        if ($row['status'] === 'pending' && time() > (int)$row['expires_at']) {
            $db->prepare("UPDATE mc_auth_sessions SET status='expired' WHERE session_id=?")->execute([$sessionId]);
            $row['status'] = 'expired';
        }
        success([
            'status' => $row['status'],
            'player_name' => $row['player_name'],
            'provider' => $row['provider'] ?? 'github',
            'gh_account' => $row['gh_account'] ?? '',
            'gh_email' => $row['gh_email'] ?? '',
        ]);
        break;

    default:
        error('未知 action');
}

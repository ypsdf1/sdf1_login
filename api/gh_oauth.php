<?php
/**
 * 15m44l 工单第二批 / 15m44m：GitHub issue 双向同步 —— OAuth 授权端点（玩家逐次授权）
 *
 * 两个用途：
 *   1) 发起授权（GET, 无 code）：302 到 GitHub OAuth App 的 authorize 页，state=玩家名（CSRF）。
 *      玩家名解析优先级：?token=（validateTokenSilent 反解）→ ?player=（兜底）→ 'anon'。
 *      前端只需带自己的 TOKEN 即可，不用知道玩家名。
 *   2) 回调（GET, 带 code+state）：code+client_secret 换 access_token，state=玩家名，
 *      写 web_tickets.gh_access_token（按玩家名），回跳 player.php?gh_ok=1&gh_user=xxx。
 *
 * 凭据全在 img.json（repo.Client ID / Client secrets + repo.webhook_secret），本文件不含敏感值。
 * gh_enabled=false（模式.type≠GitHub）时直接报错，避免误跳。
 *
 * 给用户配的 2 条 URL 之一：
 *   OAuth 回调(Redirect URI): https://caoyuan.ypshidifu.cn/plugin/api/gh_oauth.php
 *
 * ★ 15m44z 第三方登录用途（?purpose=login&player=xxx）：
 *   scope=user:email 只读，回调写 users.gh_account/gh_email，回跳 player.php?gl_ok=1。
 *   工单用途（无 purpose）维持现状：scope=repo，写 gh_auth_tokens，回跳 player.php?gh_ok=1。
 */

while (ob_get_level() > 0) { @ob_end_clean(); }
ob_start();
header('X-Content-Type-Options: nosniff');

error_reporting(E_ALL);
ini_set('display_errors', '0');
if (function_exists('opcache_invalidate')) { @opcache_invalidate(__FILE__); }

require_once __DIR__ . '/../core.php';
require_once __DIR__ . '/../lsky.php';
require_once __DIR__ . '/../config.php';   // 取 SECRET_KEY（Java 调用校验）
require_once __DIR__ . '/../gh_api.php';   // 15m44s: ghApiRequest（验活 token）


$cfg = loadImgJson();
// ★ 15m44u 起：gh_enabled 只门控「工单 issue 双向同步」。
//   但 purpose=login（玩家绑定/第三方登录）是独立用途，不应因工单同步关闭而失效，
//   否则玩家点 [绑定 GitHub] 时 gh_oauth.php 一进来就吐 HTML「未启用」→ Java 解析炸 → 完全静默。
//   故：仅当「非 login 用途」且 gh_enabled=false 时才拦；login 用途放行（用 gh_client_id 走 OAuth）。
$_purposeEarly = isset($_GET['purpose']) ? trim((string)$_GET['purpose']) : '';
if (!$cfg['gh_enabled'] && $_purposeEarly !== 'login') {
    header('Content-Type: text/html; charset=utf-8');
    echo '<meta charset="utf-8"><title>GitHub 工单同步未启用</title>'
       . '<p>GitHub issue 工单同步未启用（img.json 的 模式.type 需填 GitHub）。</p>'
       . '<p><a href="javascript:history.back()">返回</a></p>';
    exit;
}

$clientId    = $cfg['gh_client_id'];
$clientSec   = $cfg['gh_client_secret'];
$baseSite    = rtrim('https://caoyuan.ypshidifu.cn/plugin', '/');
$oauthUrl    = $baseSite . '/api/gh_oauth.php';

// ★ oauth.md 加签兜底（Java 侧 OauthFallback.buildOauthCiphertext 传 oauth=<密文>）：
//   img.json 的 gh_client_id / gh_client_secret 缺失或占位（12345/example/000000/88888）时，
//   解密 Java 传来的 oauth 密文取 GitHub 真值。真值不裸奔：HMAC-SHA256 加签，防篡改+防泄露。
//   算法（Java/PHP 约定一致，密钥=SECRET_KEY）：
//     payload = base64("clientId\x1FclientSecret")
//     mac     = base64( hash_hmac('sha256', payload, SECRET_KEY, raw) )
//     oauth   = payload . "." . mac
//   解密：按最后一个 "." 拆出 mac 验签 → base64_decode(payload) → 按 \x1F 拆出 id/secret。
$isOauthPlaceholder = function ($v) {
    $s = trim((string)$v);
    return ($s === '' || $s === '12345' || strtolower($s) === 'example'
        || $s === '000000' || $s === '88888');
};
// 解密 oauth 密文 → [id, secret]；验签失败/格式错返回 null（维持 img.json 原值不动）
$oauthFb = function ($cipher, $secret) {
    if ($cipher === '' || $secret === '') return null;
    $dot = strrpos($cipher, '.');
    if ($dot === false) return null;
    $payload = substr($cipher, 0, $dot);
    $mac     = substr($cipher, $dot + 1);
    // 验签：HMAC-SHA256(payload, secret) 的 base64，恒时比较防 timing attack
    $expect = base64_encode(hash_hmac('sha256', $payload, $secret, true));
    if (!hash_equals($expect, $mac)) return null;
    $raw = base64_decode($payload, true);
    if ($raw === false) return null;
    $parts = explode("\u001F", $raw, 2);
    if (count($parts) < 2) return null;
    return [trim($parts[0]), trim($parts[1])];
};
$fb = $oauthFb(isset($_GET['oauth']) ? trim((string)$_GET['oauth']) : '', SECRET_KEY);
if (((string)($purpose ?? '') === 'login' || (string)($code ?? '') !== '') && $fb !== null) {
    if ($isOauthPlaceholder($clientId) && $fb[0] !== '') {
        $clientId = $fb[0];
        @error_log('[gh_oauth.php] gh_client_id 用 oauth.md 加签兜底（img.json 缺失/占位）');
    }
    if ($isOauthPlaceholder($clientSec) && $fb[1] !== '') {
        $clientSec = $fb[1];
        @error_log('[gh_oauth.php] gh_client_secret 用 oauth.md 加签兜底（img.json 缺失/占位）');
    }
}

// ★ 15m44z 第三方登录用途（Java 调）：靠 action + purpose=login 区分
//   Java 带 secret 调 create_session / check_session，返回 JSON；
//   浏览器走 callback（无 secret），302 回跳 player.php。
$action = isset($_GET['action']) ? trim((string)$_GET['action']) : '';
$purpose = isset($_GET['purpose']) ? trim((string)$_GET['purpose']) : '';
$secret = isset($_GET['secret']) ? trim((string)$_GET['secret']) : '';

if ($purpose === 'login' && $action !== '' && $action !== 'callback') {
    // Java 调用：必须带 secret
    if ($secret !== SECRET_KEY) {
        while (ob_get_level() > 0) { @ob_end_clean(); }
        header('Content-Type: application/json; charset=utf-8');
        http_response_code(401);
        echo json_encode(['success' => false, 'error' => '密钥错误'], JSON_UNESCAPED_UNICODE);
        exit;
    }
    $db = getDB();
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
    if ($action === 'create_session') {
        $playerName = isset($_GET['player']) ? trim((string)$_GET['player']) : '';
        if ($playerName === '') {
            while (ob_get_level() > 0) { @ob_end_clean(); }
            header('Content-Type: application/json; charset=utf-8');
            echo json_encode(['success' => false, 'error' => 'player 参数缺失'], JSON_UNESCAPED_UNICODE);
            exit;
        }
        $sessionId = 'gh_' . bin2hex(random_bytes(12));
        $st = $db->prepare("INSERT INTO mc_auth_sessions
            (session_id, player_name, status, provider, ip_address, created_at, expires_at)
            VALUES (?, ?, 'pending', 'github_login', ?, ?, ?)");
        $st->bindValue(1, $sessionId, SQLITE3_TEXT);
        $st->bindValue(2, $playerName, SQLITE3_TEXT);
        $st->bindValue(3, isset($_SERVER['REMOTE_ADDR']) ? $_SERVER['REMOTE_ADDR'] : '', SQLITE3_TEXT);
        $st->bindValue(4, time(), SQLITE3_INTEGER);
        $st->bindValue(5, time() + 600, SQLITE3_INTEGER);
        $st->execute();
        $authUrl = 'https://github.com/login/oauth/authorize?' . http_build_query([
            'client_id' => $cfg['gh_client_id'],
            'redirect_uri' => $oauthUrl,
            'scope' => 'user:email',
            'state' => $sessionId, // state=session_id（回调据此定位会话）
        ]);
        while (ob_get_level() > 0) { @ob_end_clean(); }
        header('Content-Type: application/json; charset=utf-8');
        echo json_encode(['success' => true, 'data' => [
            'session_id' => $sessionId,
            'auth_url' => $authUrl,
            'player_name' => $playerName,
        ]], JSON_UNESCAPED_UNICODE);
        exit;
    }
    if ($action === 'check_session') {
        $sessionId = isset($_GET['session_id']) ? trim((string)$_GET['session_id']) : '';
        $playerName = isset($_GET['player']) ? trim((string)$_GET['player']) : '';
        $row = null;
        if ($sessionId !== '') {
            $st = $db->prepare("SELECT * FROM mc_auth_sessions WHERE session_id = ?");
            $st->bindValue(1, $sessionId, SQLITE3_TEXT);
            $rs = $st->execute();
            if ($rs) $row = $rs->fetchArray(SQLITE3_ASSOC);
        } elseif ($playerName !== '') {
            // 兜底：按玩家名查最近一条 github_login 会话
            $st = $db->prepare("SELECT * FROM mc_auth_sessions
                WHERE player_name = ? AND provider = 'github_login'
                ORDER BY created_at DESC LIMIT 1");
            $st->bindValue(1, $playerName, SQLITE3_TEXT);
            $rs = $st->execute();
            if ($rs) $row = $rs->fetchArray(SQLITE3_ASSOC);
        }
        if (!$row) {
            while (ob_get_level() > 0) { @ob_end_clean(); }
            header('Content-Type: application/json; charset=utf-8');
            http_response_code(404);
            echo json_encode(['success' => false, 'error' => '会话不存在'], JSON_UNESCAPED_UNICODE);
            exit;
        }
        $status = (string)$row['status'];
        if ($status === 'pending' && time() > (int)$row['expires_at']) {
            $db->prepare("UPDATE mc_auth_sessions SET status='expired' WHERE session_id=?")
                ->bindValue(1, $sessionId ?: '', SQLITE3_TEXT);
            $db->prepare("UPDATE mc_auth_sessions SET status='expired' WHERE session_id=?")->execute();
            $status = 'expired';
        }
        while (ob_get_level() > 0) { @ob_end_clean(); }
        header('Content-Type: application/json; charset=utf-8');
        echo json_encode(['success' => true, 'data' => [
            'status' => $status,
            'player_name' => $row['player_name'],
            'provider' => 'github_login',
            'gh_account' => (string)($row['gh_account'] ?? ''),
            'gh_email' => (string)($row['gh_email'] ?? ''),
        ]], JSON_UNESCAPED_UNICODE);
        exit;
    }
    // 未知 action
    while (ob_get_level() > 0) { @ob_end_clean(); }
    header('Content-Type: application/json; charset=utf-8');
    echo json_encode(['success' => false, 'error' => '未知 action'], JSON_UNESCAPED_UNICODE);
    exit;
}


$ghAuthorize = 'https://github.com/login/oauth/authorize';
$ghToken     = 'https://github.com/login/oauth/access_token';

$code = isset($_GET['code']) ? trim((string)$_GET['code']) : '';

// ★ 15m44s 变动：token 继承 —— 玩家已授权过且 access_token 仍有效，直接继承，不重弹授权。
//   只有真无效（401/过期）才重新走 OAuth。避免"一股脑说无效要重新授权"。
//   发起授权前（无 code）先查 gh_auth_tokens 里该玩家的 token，调 GitHub /user 验活：
//   - 有效 → 302 回 player.php?gh_ok=1&gh_inherit=1（前端据此显示「已授权」，不弹 GitHub）
//   - 无效/无记录 → 继续走下方 authorize 302 重新授权
if ($code === '') {
    $probePlayer = '';
    $probeTk = isset($_GET['token']) ? trim((string)$_GET['token']) : '';
    if ($probeTk !== '') {
        $pi = validateTokenSilent($probeTk);
        if ($pi && !empty($pi['player'])) $probePlayer = $pi['player'];
        // ★ 15m44w 续5 根治横条消失：普通 token 未命中（weblogin token 600s 已过期）→
        //   直接查 weblogin_tokens 拿玩家身份（不过期也认），保证能继承已存 GitHub token。
        if ($probePlayer === '') {
            try {
                $dbProbe = getDB();
                $stProbe = $dbProbe->prepare("SELECT player_name FROM weblogin_tokens WHERE web_token = :wtk");
                $stProbe->bindValue(':wtk', $probeTk, SQLITE3_TEXT);
                $pr = $stProbe->execute()->fetchArray(SQLITE3_ASSOC);
                if ($pr && !empty($pr['player_name'])) $probePlayer = $pr['player_name'];
            } catch (\Throwable $e) { /* ignore */ }
        }
    }
    if ($probePlayer === '' && isset($_GET['player'])) $probePlayer = trim((string)$_GET['player']);
    if ($probePlayer !== '') {
        $db = getDB();
        try {
            $db->exec("CREATE TABLE IF NOT EXISTS gh_auth_tokens (
                player_name VARCHAR(500) PRIMARY KEY,
                gh_login VARCHAR(500) DEFAULT '',
                access_token TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )");
            $st = $db->prepare("SELECT access_token, gh_login FROM gh_auth_tokens WHERE player_name = :p AND access_token != '' LIMIT 1");
            $st->bindValue(':p', $probePlayer, SQLITE3_TEXT);
            $trow = $st->execute()->fetchArray(SQLITE3_ASSOC);
        } catch (\Throwable $e) { $trow = null; }
        if ($trow && !empty($trow['access_token'])) {
            // 验活：GitHub /user 用该 token，200=有效 401=失效。
            // ★ 15m44v 修：验活加"破缓存"query —— 给 URL 拼一个每毫秒唯一的随机尾巴
            //   (如 /user?x=nocache_<ts><rand>)，让 Cloudflare 无法把【同一 token 的验活响应】
            //   缓存复用。根因：gh_oauth.php 发起授权时调 /user，CF 边缘可能缓存了该 token
            //   上一次的 200 响应；token 真失效后（被 GitHub 撤销/过期），CF 仍吐缓存 200 →
            //   前端误判"已授权"（用户实测：没授权却显示已授权、提单后 GitHub 又真同步了
            //   说明 token 实际有效，但验活逻辑被 CF 缓存干扰导致显示态不可信）。
            //   随机尾巴让每个验活都是全新 GET，CF 命中不了缓存，真实 200/401 才可信。
            $v = ghApiRequest('GET', '/user?x=nocache_' . (int)microtime(true) . mt_rand(100000, 999999), null, $trow['access_token']);
            ghLog('oauth probe player=' . $probePlayer . ' token=' . substr((string)$trow['access_token'], 0, 8)
                 . ' status=' . (int)$v['status'] . ' ok=' . ($v['ok'] ? 'y' : 'n'));
            if (!empty($v['ok'])) {
                $freshDir = __DIR__ . '/../gh_oauth_fresh';
                @mkdir($freshDir, 0755, true);
                @file_put_contents($freshDir . '/' . md5($probePlayer) . '.json', json_encode([
                    'player' => $probePlayer, 'ts' => time(), 'exp' => time() + 600,
                ]));
                @chmod($freshDir . '/' . md5($probePlayer) . '.json', 0600);
                header('Location: ' . $baseSite . '/player.php?gh_ok=1&gh_inherit=1&gh_user=' . urlencode((string)($trow['gh_login'] ?: '')));
                exit;
            }
            // token 失效 → 继续走下方 authorize 重新授权
        }
    }
}

if ($code !== '') {
    // ===== 回调：换 token =====
    $player = isset($_GET['state']) ? trim((string)$_GET['state']) : '';
    $scope  = 'repo'; // issue 读+写需要 repo 权限

    $ch = curl_init();
    curl_setopt($ch, CURLOPT_URL, $ghToken);
    curl_setopt($ch, CURLOPT_POST, true);
    curl_setopt($ch, CURLOPT_POSTFIELDS, http_build_query([
        'client_id'     => $clientId,
        'client_secret' => $clientSec,
        'code'          => $code,
        'scope'         => $scope,
    ]));
    curl_setopt($ch, CURLOPT_RETURNTRANSFER, true);
    curl_setopt($ch, CURLOPT_CONNECTTIMEOUT, 10);
    curl_setopt($ch, CURLOPT_TIMEOUT, 30);
    curl_setopt($ch, CURLOPT_SSL_VERIFYPEER, true);
    curl_setopt($ch, CURLOPT_SSL_VERIFYHOST, 2);
    // ★ 15m44x：强制 HTTP/1.1（与全仓 curl 一致，防 CF h2 断流）
    curl_setopt($ch, CURLOPT_HTTP_VERSION, CURL_HTTP_VERSION_1_1);
    $body = curl_exec($ch);
    $errno = curl_errno($ch);
    if ($errno) {
        header('Content-Type: text/html; charset=utf-8');
        echo '<meta charset="utf-8"><p>获取 GitHub token 失败（cURL ' . htmlspecialchars((string)$errno) . '）。</p>';
        exit;
    }
    parse_str((string)$body, $tok);
    $accessToken = isset($tok['access_token']) ? (string)$tok['access_token'] : '';
    $ghUser      = isset($tok['user_login']) ? (string)$tok['user_login'] : '';
    if ($accessToken === '') {
        $err = isset($tok['error']) ? (string)$tok['error'] : 'unknown';
        header('Content-Type: text/html; charset=utf-8');
        echo '<meta charset="utf-8"><p>GitHub 授权失败: ' . htmlspecialchars($err) . '。</p>'
           . '<p><a href="javascript:history.back()">返回</a></p>';
        exit;
    }

    // ★ 全局拉 GitHub 用户 login: token 接口(/login/oauth/access_token)不返回 user_login,
    //   恒空 → 必须调 /user 取 login。放在所有分支之前, 玩家授权/登录/admin 共用。
    //   (此前只在 login 分支拉, 普通玩家授权分支回跳 gh_user 恒空, 见 15m44)。
    if ($ghUser === '') {
        $chU = curl_init();
        curl_setopt($chU, CURLOPT_URL, 'https://api.github.com/user');
        curl_setopt($chU, CURLOPT_HTTPHEADER, [
            'Authorization: token ' . $accessToken,
            'Accept: application/vnd.github.v3+json',
        ]);
        curl_setopt($chU, CURLOPT_RETURNTRANSFER, true);
        curl_setopt($chU, CURLOPT_TIMEOUT, 15);
        curl_setopt($chU, CURLOPT_SSL_VERIFYPEER, true);
        curl_setopt($chU, CURLOPT_HTTP_VERSION, CURL_HTTP_VERSION_1_1);
        $userBody = curl_exec($chU);
        @error_log('[gh_oauth 全局/user] curl_err=' . curl_error($chU) . ' http=' . curl_getinfo($chU, CURLINFO_HTTP_CODE) . ' body=' . substr((string)$userBody, 0, 120));
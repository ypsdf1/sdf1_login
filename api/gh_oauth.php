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
// ★ 2026-12-03：带 code 的是 OAuth 回调（浏览器从 GitHub 回跳，不带 purpose），
//   工单开关 gh_enabled 不该门控 OAuth 回调——否则 img.json 损毁态（gh_enabled=false）
//   回调直接 404「工单未启用」，OAuth 登录链断。工单同步与 OAuth 登录彻底解耦：
//   仅拦「无 code 非 login 用途」的纯工单入口。
if (!$cfg['gh_enabled'] && $_purposeEarly !== 'login' && (string)($_GET['code'] ?? '') === '') {
    header('Content-Type: text/html; charset=utf-8');
    echo '<meta charset="utf-8"><title>GitHub 工单同步未启用</title>'
       . '<p>GitHub issue 工单同步未启用（img.json 的 模式.type 需填 GitHub）。</p>'
       . '<p><a href="javascript:history.back()">返回</a></p>';
    exit;
}

$clientId    = $cfg['gh_client_id'];
$clientSec   = $cfg['gh_client_secret'];
// ★ 11-30 修复：回调 URL 不能写死 /plugin——test12 站发起的 GitHub 授权若回调指向生产
//   /plugin/api/gh_oauth.php，会命中 GitHub 控制台白名单里不存在的组合 → 报『无效的回调 url』。
//   按当前请求 host + 脚本所在目录动态取，同一份文件部署到 test12 自动用 test12、生产自动用生产。
$host       = isset($_SERVER['HTTP_HOST']) ? $_SERVER['HTTP_HOST'] : 'caoyuan.ypshidifu.cn';
$scheme     = 'https';
// ★ 11-30 三次修复：SCRIPT_NAME 去脚本自身尾巴取站点目录，不受 Nginx rewrite 影响
$_sn      = $_SERVER['SCRIPT_NAME'] ?? '';
$_tail    = '/api/gh_oauth.php';
$_baseDir = substr($_sn, 0, -strlen($_tail));   // /plugin/api/gh_oauth.php -> /plugin
$_baseDir = ($_baseDir === '') ? '' : rtrim($_baseDir, '/');
$baseSite  = $scheme . '://' . $host . $_baseDir;
$oauthUrl  = $baseSite . '/api/gh_oauth.php';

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
    $parts = explode(chr(0x1F), $raw, 2);   // ★ 2026-12-03：\u001F 在 PHP 双引号不是合法转义（字面6字符），必须 chr(0x1F)
    if (count($parts) < 2) return null;
    return [trim($parts[0]), trim($parts[1])];
};
$fb = $oauthFb(isset($_GET['oauth']) ? trim((string)$_GET['oauth']) : '', SECRET_KEY);
$fbUsed = false;   // ★ 2026-12-03：标记本次请求是否用了 oauth.md 兜底值（落库供回调取回）
// ★ 2026-12-03 二次修复：旧条件用 $purpose/$code，但两变量分别在 L111/L237 才定义，
//   本行执行时恒 undefined → 条件恒 false → oauth.md 兜底从未执行过（死代码）！
//   img.json 完好时靠原值蒙混，损毁后 auth_url 带空 client_id → GitHub 授权异常/回调 404。
//   改为直接读 $_GET，消除变量定义顺序依赖。
if (((string)($_GET['purpose'] ?? '') === 'login' || (string)($_GET['code'] ?? '') !== '') && $fb !== null) {
    if ($isOauthPlaceholder($clientId) && $fb[0] !== '') {
        $clientId = $fb[0];
        $fbUsed = true;
        @error_log('[gh_oauth.php] gh_client_id 用 oauth.md 加签兜底（img.json 缺失/占位）');
    }
    if ($isOauthPlaceholder($clientSec) && $fb[1] !== '') {
        $clientSec = $fb[1];
        $fbUsed = true;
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
    // ★ 2026-12-03：creds 持久化列——create_session 用 oauth.md 兜底值时把真值存会话行，
    //   回调（浏览器回跳不带 oauth 密文）按 state 取出，避免回调阶段 creds 又空。
    try { $db->exec("ALTER TABLE mc_auth_sessions ADD COLUMN cred_client_id TEXT DEFAULT ''"); } catch (\Throwable $e) {}
    try { $db->exec("ALTER TABLE mc_auth_sessions ADD COLUMN cred_client_secret TEXT DEFAULT ''"); } catch (\Throwable $e) {}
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
        // ★ 2026-12-03：用了 oauth.md 兜底就把真值落库——回调（浏览器回跳不带 oauth 密文）
        //   按 state=session_id 查会话行取回，否则回调阶段 $clientId 又是 img.json 坏值 → unknown。
        if ($fbUsed) {
            try {
                // ★ router(SdfMySqlDb) 的 execute() 不接受数组参数（INSERT 段全用 bindValue），
                //   execute([...]) 会静默失败 → creds 永远空 → 回调取不到。
                $stU = $db->prepare("UPDATE mc_auth_sessions SET cred_client_id=?, cred_client_secret=? WHERE session_id=?");
                $stU->bindValue(1, $clientId, SQLITE3_TEXT);
                $stU->bindValue(2, $clientSec, SQLITE3_TEXT);
                $stU->bindValue(3, $sessionId, SQLITE3_TEXT);
                $stU->execute();
            } catch (\Throwable $e) { @error_log('[gh_oauth] 落库 creds 失败: ' . $e->getMessage()); }
        }
        $authUrl = 'https://github.com/login/oauth/authorize?' . http_build_query([
            'client_id' => $clientId,   // ★ 2026-12-03：用替换后的 $clientId（oauth.md 兜底生效时才是真值），
                                        //   旧版误用 $cfg['gh_client_id']（img.json 原值）→ img.json 损毁时
                                        //   兜底修好了变量但 auth_url 仍带坏 client_id → GitHub 授权异常/回调 404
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
            // ★ 1745 根治：兜底按玩家名查时优先取 verified（verified_at>0）最新一条。
            //   此前 ORDER BY created_at DESC 会命中同玩家新创建的 pending 行（create_session
            //   每次授权都建新 pending gh_+24hex），pending 的 created_at 比 verified 行新 →
            //   取到 pending → Java 拿不到 verified → gh_account 不写库。
            //   先查 verified，无 verified 再退最新任意行。
            $stV = $db->prepare("SELECT * FROM mc_auth_sessions
                WHERE player_name = ? AND provider = 'github_login' AND status = 'verified' AND verified_at > 0
                ORDER BY verified_at DESC LIMIT 1");
            $stV->bindValue(1, $playerName, SQLITE3_TEXT);
            $rsV = $stV->execute();
            if ($rsV) $row = $rsV->fetchArray(SQLITE3_ASSOC);
            if ($row === null || $row === false) {
                $st = $db->prepare("SELECT * FROM mc_auth_sessions
                    WHERE player_name = ? AND provider = 'github_login'
                    ORDER BY created_at DESC LIMIT 1");
                $st->bindValue(1, $playerName, SQLITE3_TEXT);
                $rs = $st->execute();
                if ($rs) $row = $rs->fetchArray(SQLITE3_ASSOC);
            }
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

    // ★ 2026-12-03：create_session 用 oauth.md 兜底时 creds 已落库——回调（浏览器回跳不带
    //   oauth 密文）按 state=session_id 查会话行取回，否则 img.json 损毁态回调 creds 空
    //   → GitHub 换 token 报 unknown/invalid_client。
    if (preg_match('/^gh_[0-9a-f]{24}$/', (string)$player)) {
        try {
            $dbG = getDB();
            $stC = $dbG->prepare("SELECT cred_client_id, cred_client_secret FROM mc_auth_sessions WHERE session_id = ? LIMIT 1");
            $stC->bindValue(1, $player, SQLITE3_TEXT);
            $rsC = $stC->execute();
            $rowC = $rsC ? $rsC->fetchArray(SQLITE3_ASSOC) : null;
            if ($rowC && !empty($rowC['cred_client_id'])) {
                $clientId = (string)$rowC['cred_client_id'];
                $clientSec = (string)$rowC['cred_client_secret'];
                @error_log('[gh_oauth] 回调取回 oauth.md 兜底 creds（session=' . $player . '）');
            }
        } catch (\Throwable $eC) { /* 列不存在/查询失败 → 维持 img.json 原值 */ }
    }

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
        // ★ 2026-12-03：标记会话 failed（旧版只吐错误页不写库 → 会话永停 pending →
        //   Java 轮询 660s 超时才报「验证超时」，玩家不知道授权其实被拒了）。
        //   仅 gh_+24hex 新格式会话可定位；守卫 status<>'verified' 防二次回调覆盖成功行。
        if (preg_match('/^gh_[0-9a-f]{24}$/', (string)$player)) {
            try {
                $dbG = getDB();
                $stG = $dbG->prepare("UPDATE mc_auth_sessions SET status='failed' WHERE session_id=? AND status<>'verified'");
                $stG->bindValue(1, $player, SQLITE3_TEXT);
                $stG->execute();
            } catch (\Throwable $eG) { /* 标记失败不影响错误页展示 */ }
        }
        header('Content-Type: text/html; charset=utf-8');
        echo '<meta charset="utf-8"><p>GitHub 授权失败: ' . htmlspecialchars($err) . '。</p>'
           . '<p><a href="javascript:history.back()">返回</a></p>';
        exit;
    }

    // ★ 全局拉 GitHub 用户 login: token 接口(/login/oauth/access_token)不返回 user_login,
    //   恒空 → 必须调 /user 取 login。放在所有分支之前, 玩家授权/登录/admin 共用。
    //   (此前只在 login 分支拉, 普通玩家授权分支回跳 gh_user 恒空, 见 15m44)。
    if ($ghUser === '') {
        // 调 /user 取 login; 403/非200 重试一次(网络或瞬时 rate limit), 仍失败记完整诊断+友好页(不静默回跳空)
        $ghUserHttp = 0;
        $chU = curl_init();
        curl_setopt($chU, CURLOPT_URL, 'https://api.github.com/user');
        curl_setopt($chU, CURLOPT_HTTPHEADER, [
            'Authorization: token ' . $accessToken,
            'Accept: application/vnd.github.v3+json',
            'User-Agent: Sdf1-login-GitHub-OAuth/1.0 (caoyuan.ypshidifu.cn)',
            'X-GitHub-Api-Version: 2022-11-28',
        ]);
        curl_setopt($chU, CURLOPT_RETURNTRANSFER, true);
        curl_setopt($chU, CURLOPT_TIMEOUT, 15);
        curl_setopt($chU, CURLOPT_SSL_VERIFYPEER, true);
        curl_setopt($chU, CURLOPT_HTTP_VERSION, CURL_HTTP_VERSION_1_1);
        $userBody = curl_exec($chU);
        $ghUserHttp = (int)curl_getinfo($chU, CURLINFO_HTTP_CODE);
        @error_log('[gh_oauth 全局/user] curl_err=' . curl_error($chU) . ' http=' . $ghUserHttp . ' body=' . substr((string)$userBody, 0, 200));
        $userObj = json_decode((string)$userBody, true);
        if (is_array($userObj) && !empty($userObj['login'])) {
            $ghUser = (string)$userObj['login'];
        }
        // ★ 403/429/0 或仍无 login → 重试一次(瞬时抖动/限流可恢复)
        if ($ghUser === '' && ($ghUserHttp === 403 || $ghUserHttp === 429 || $ghUserHttp === 0)) {
            sleep(1);
            $chU2 = curl_init();
            curl_setopt($chU2, CURLOPT_URL, 'https://api.github.com/user');
            curl_setopt($chU2, CURLOPT_HTTPHEADER, [
                'Authorization: token ' . $accessToken,
                'Accept: application/vnd.github.v3+json',
                'User-Agent: Sdf1-login-GitHub-OAuth/1.0 (caoyuan.ypshidifu.cn)',
                'X-GitHub-Api-Version: 2022-11-28',
            ]);
            curl_setopt($chU2, CURLOPT_RETURNTRANSFER, true);
            curl_setopt($chU2, CURLOPT_TIMEOUT, 15);
            curl_setopt($chU2, CURLOPT_SSL_VERIFYPEER, true);
            curl_setopt($chU2, CURLOPT_HTTP_VERSION, CURL_HTTP_VERSION_1_1);
            $userBody2 = curl_exec($chU2);
            $ghUserHttp2 = (int)curl_getinfo($chU2, CURLINFO_HTTP_CODE);
            @error_log('[gh_oauth 全局/user 重试] curl_err=' . curl_error($chU2) . ' http=' . $ghUserHttp2 . ' body=' . substr((string)$userBody2, 0, 200));
            $userObj2 = json_decode((string)$userBody2, true);
            if (is_array($userObj2) && !empty($userObj2['login'])) {
                $ghUser = (string)$userObj2['login'];
            }
            $ghUserHttp = $ghUserHttp2;
            $userBody = $userBody2;
        }
        // ★ 重试后仍取不到 login → 503 友好页(覆盖JSON content-type), 提示玩家重授权, 不静默回跳空
        if ($ghUser === '') {
            @error_log('[gh_oauth 全局/user 最终失败] http=' . $ghUserHttp . ' token前缀=' . substr((string)$accessToken, 0, 4));
            http_response_code(503);
            while (ob_get_level() > 0) { @ob_end_clean(); }
            header('Content-Type: text/html; charset=utf-8', true);
            echo '<!DOCTYPE html><html><head><meta charset="utf-8"><title>GitHub 授权异常</title></head><body style="font-family:sans-serif;background:#1a1a2e;color:#fff;display:flex;justify-content:center;align-items:center;min-height:100vh;padding:20px;margin:0"><div style="background:#16213e;padding:40px;border-radius:12px;max-width:440px"><h2>GitHub 授权异常</h2><p style="color:#facc15">服务端获取 GitHub 用户信息失败(http ' . $ghUserHttp . ')，请重新发起 GitHub 授权</p><p style="color:#888;font-size:13px">多为出网抖动或 API 限流，稍后再试一次即可</p><p style="margin-top:18px"><a style="color:#4ade80" href="javascript:history.back()">返回</a></p></div></body></html>';
            exit;
        }
    }

    // 写库：独立表 gh_auth_tokens（玩家名→GitHub access_token），不污染 web_tickets。
    //   工单表只留 gh_issue_number 一列（记录已同步的 issue 号），授权 token 单独存。
    // ★ 15m44z：admin 分支 —— ?admin=1 发起的授权（state='admin'），token 写独立表 gh_admin_tokens，
    //   供「后台管理员后台回复同步 GitHub」使用（与玩家 token 表隔离，后台不复用玩家身份）。
    // ★ 15m44z修：state 可能是 'admin' 或 'admin::SEC令牌'（secrelay 透传），前缀匹配即 admin 授权
    $isAdminAuth = (strpos($player, 'admin') === 0);
    // ★ 15m44z 第三方登录：state='login::<玩家名>' 或 state='gh_'+24hex(sessionId) → 用户登录用途
    //   旧格式 state='login::玩家名'；新 create_session 的 state=sessionId(gh_+24hex) 也走登录分支
    $isLoginAuth = (strpos($player, 'login::') === 0 || preg_match('/^gh_[0-9a-f]{24}$/', trim((string)$player)));
    $db = getDB();
    if ($isAdminAuth) {
        // 管理员 GitHub 授权表：存 admin 的 token（gh_login 记授权账号），按 admin 唯一键 upsert
        try {
            $db->exec("CREATE TABLE IF NOT EXISTS gh_admin_tokens (
                admin_key VARCHAR(500) PRIMARY KEY,
                gh_login VARCHAR(500) DEFAULT '',
                access_token TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )");
        } catch (\Throwable $e) {}
        $upsertOk = false;
        try {
            // ★ 12-29 修：线上 SQLite 不支持 MySQL 的 ON DUPLICATE KEY UPDATE，改走 SQLite upsert 参数绑定
            $stMy = $db->prepare("INSERT INTO gh_admin_tokens (admin_key, gh_login, access_token, updated_at)
                                  VALUES ('admin', :l, :t, :now)
                                  ON CONFLICT(admin_key) DO UPDATE SET
                                    gh_login = excluded.gh_login,
                                    access_token = excluded.access_token,
                                    updated_at = excluded.updated_at");
            $stMy->bindValue(':l', $ghUser, SQLITE3_TEXT);
            $stMy->bindValue(':t', $accessToken, SQLITE3_TEXT);
            $stMy->bindValue(':now', time(), SQLITE3_INTEGER);
            $upsertOk = $stMy->execute() !== false;
        } catch (\Throwable $e) { $upsertOk = false; }
        if (!$upsertOk) {
            // 兜底：DELETE + INSERT（参数绑定，避免裸拼接）
            try {
                $stDel = $db->prepare("DELETE FROM gh_admin_tokens WHERE admin_key = :k");
                $stDel->bindValue(':k', 'admin', SQLITE3_TEXT);
                $stDel->execute();
                $stIns = $db->prepare("INSERT INTO gh_admin_tokens (admin_key, gh_login, access_token, updated_at)
                                       VALUES ('admin', :l, :t, :now)");
                $stIns->bindValue(':l', $ghUser, SQLITE3_TEXT);
                $stIns->bindValue(':t', $accessToken, SQLITE3_TEXT);
                $stIns->bindValue(':now', time(), SQLITE3_INTEGER);
                $stIns->execute();
                @error_log('[gh_oauth admin 落库] upsert 失败走 DELETE+INSERT 兜底');
            } catch (\Throwable $e2) {
                @error_log('[gh_oauth admin 落库] 兜底仍失败: ' . $e2->getMessage());
            }
        }
    } elseif ($isLoginAuth) {
        // ===== 第三方登录用途：写 users.gh_account / users.gh_email =====
        // 玩家名从 state 还原：
        //   旧格式 state='login::<玩家名>' → 玩家名=substr($player, 7)
        //   ★ 15m44z修：新 create_session 的 state='gh_'+24hex(sessionId)，substr($player,7) 会取到
        //     sessionId 后段乱码 → 写 users/mc_auth_sessions 全用乱码玩家名 → Java 按真玩家名轮询查不到
        //     verified 行 → 卡登录页。故：state 匹配 sessionId 时，从 create_session 落库的 pending 行
        //     回查真 player_name（player_name 在 create_session 时已按真玩家名写入）。
        $loginPlayer = '';
        if (preg_match('/^gh_[0-9a-f]{24}$/', trim((string)$player))) {
            try {
                $stPf = $db->prepare("SELECT player_name FROM mc_auth_sessions WHERE session_id = ? LIMIT 1");
                $stPf->bindValue(1, trim((string)$player), SQLITE3_TEXT);
                $rsPf = $stPf->execute();
                $rowPf = $rsPf ? $rsPf->fetchArray(SQLITE3_ASSOC) : null;
                if ($rowPf && !empty($rowPf['player_name'])) {
                    $loginPlayer = (string)$rowPf['player_name'];
                }
            } catch (\Throwable $ePf) { /* 回查失败退旧逻辑 */ }
        }
        if ($loginPlayer === '') {
            $loginPlayer = substr($player, 7);
        }
        if ($loginPlayer === '' || $loginPlayer === 'anon') {
            header('Content-Type: text/html; charset=utf-8');
            echo '<meta charset="utf-8"><p>登录用途缺少玩家名，无法绑定凭证。</p>'
               . '<p><a href="javascript:history.back()">返回</a></p>';
            exit;
        }
        // 写 users 表（Java 侧权威库 caoyuanjava）—— 通过 sync.php 的 action=gh_bind 走
        // 双语法兼容（与玩家授权段一致）
        $upsertOk = false;
        try {
            // MySQL 路径
            $stMy = $db->prepare("INSERT INTO users (player_name, gh_account, gh_email)
                                  VALUES (:p, :l, :e)
                                  ON DUPLICATE KEY UPDATE
                                    gh_account = VALUES(gh_account),
                                    gh_email = VALUES(gh_email)");
            $stMy->bindValue(':p', $loginPlayer, SQLITE3_TEXT);
            $stMy->bindValue(':l', $ghUser, SQLITE3_TEXT);
            $stMy->bindValue(':e', '', SQLITE3_TEXT); // 邮箱先占位，下面单独拉
            $upsertOk = $stMy->execute() !== false;
        } catch (\Throwable $e) { $upsertOk = false; }
        if (!$upsertOk) {
            try {
                // SQLite 路径
                $st = $db->prepare("INSERT INTO users (player_name, gh_account, gh_email)
                                    VALUES (:p, :l, :e)
                                    ON CONFLICT(player_name) DO UPDATE SET
                                      gh_account = :l2,
                                      gh_email = :e2");
                $st->bindValue(':p', $loginPlayer, SQLITE3_TEXT);
                $st->bindValue(':l', $ghUser, SQLITE3_TEXT);
                $st->bindValue(':e', '', SQLITE3_TEXT);
                $st->bindValue(':l2', $ghUser, SQLITE3_TEXT);
                $st->bindValue(':e2', '', SQLITE3_TEXT);
                $upsertOk = $st->execute() !== false;
            } catch (\Throwable $e2) { $upsertOk = false; }
        }
        // ★ 拉 GitHub 用户 login（token 接口不返回 user_login, 需调 /user 取 login）
        if ($ghUser === '') {
            $chU = curl_init();
            curl_setopt($chU, CURLOPT_URL, 'https://api.github.com/user');
            curl_setopt($chU, CURLOPT_HTTPHEADER, [
                'Authorization: token ' . $accessToken,
                'Accept: application/vnd.github.v3+json',
                'User-Agent: Sdf1-login-GitHub-OAuth/1.0 (caoyuan.ypshidifu.cn)',
                'X-GitHub-Api-Version: 2022-11-28',
            ]);
            curl_setopt($chU, CURLOPT_RETURNTRANSFER, true);
            curl_setopt($chU, CURLOPT_TIMEOUT, 15);
            curl_setopt($chU, CURLOPT_SSL_VERIFYPEER, true);
            curl_setopt($chU, CURLOPT_HTTP_VERSION, CURL_HTTP_VERSION_1_1);
            $userBody = curl_exec($chU);
            $userObj = json_decode((string)$userBody, true);
            if (is_array($userObj) && !empty($userObj['login'])) {
                $ghUser = (string)$userObj['login'];
            }
            // ★ 2026-12-03：删 curl_close（PHP8.5 deprecation 污染响应体）
        }
        // 拉 GitHub 主邮箱（只读 user:email scope）
        $ghEmail = '';
        $chE = curl_init();
        curl_setopt($chE, CURLOPT_URL, 'https://api.github.com/user/emails');
        curl_setopt($chE, CURLOPT_HTTPHEADER, [
            'Authorization: token ' . $accessToken,
            'Accept: application/vnd.github.v3+json',
            'User-Agent: Sdf1-login-GitHub-OAuth/1.0 (caoyuan.ypshidifu.cn)',
            'X-GitHub-Api-Version: 2022-11-28',
        ]);
        curl_setopt($chE, CURLOPT_RETURNTRANSFER, true);
        curl_setopt($chE, CURLOPT_TIMEOUT, 15);
        curl_setopt($chE, CURLOPT_SSL_VERIFYPEER, true);
        curl_setopt($chE, CURLOPT_HTTP_VERSION, CURL_HTTP_VERSION_1_1);
        $emailBody = curl_exec($chE);
        $emails = json_decode((string)$emailBody, true);
        if (is_array($emails)) {
            foreach ($emails as $em) {
                if (!empty($em['email']) && !empty($em['primary'])) {
                    $ghEmail = (string)$em['email'];
                    break;
                }
            }
            if ($ghEmail === '') {
                foreach ($emails as $em) {
                    if (!empty($em['email'])) { $ghEmail = (string)$em['email']; break; }
                }
            }
        }
        // 写回 gh_email（单独更新，避免 upsert 把已有邮箱清掉）
        if ($ghEmail !== '') {
            try {
                $stUpd = $db->prepare("UPDATE users SET gh_email = :e WHERE player_name = :p AND (gh_email = '' OR gh_email IS NULL)");
                $stUpd->bindValue(':e', $ghEmail, SQLITE3_TEXT);
                $stUpd->bindValue(':p', $loginPlayer, SQLITE3_TEXT);
                $stUpd->execute();
            } catch (\Throwable $e) { /* 忽略，回跳仍成功 */ }
        }
        // ★ 15m44z：写 mc_auth_sessions（Java 轮询依赖）—— 会话已 verify 成功
        //   会话号从 state 还原：发起授权时 state='login::'<玩家名>，但这里没有会话号，
        //   改用「玩家名+凭证」为 key 的长期会话（不靠 session_id，Java 轮询按玩家名查）。
        //   会话表加 provider='github_login' 区分，Java 端 startGitHubAuthPoller 改成按
        //   玩家名查最近一条 status=verified 且 provider='github_login' 的记录。
        try {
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
            // 双路兜底：
            //   - 新逻辑 create_session：state = sessionId（gh_ + 24 hex = 27 字符）→ 直接用
            //   - 旧逻辑 302 发起：state = 'login::<playerName>' → 按玩家名查最近一条
            $stateRaw = isset($_GET['state']) ? trim((string)$_GET['state']) : '';
            if (preg_match('/^gh_[0-9a-f]{24}$/', $stateRaw)) {
                $key = $stateRaw; // sessionId 直接命中
            } else {
                // 按玩家名查最近一条 github_login 会话
                $stFind = $db->prepare("SELECT session_id FROM mc_auth_sessions
                    WHERE player_name = ? AND provider = 'github_login'
                    ORDER BY created_at DESC LIMIT 1");
                $stFind->bindValue(1, $loginPlayer, SQLITE3_TEXT);
                $rsFind = $stFind->execute();
                $found = $rsFind ? $rsFind->fetchArray(SQLITE3_ASSOC) : null;
                $key = ($found && !empty($found['session_id'])) ? $found['session_id'] : ('ghlogin_' . md5($loginPlayer));
            }
            // 双语法兼容（与工单段一致）：先 MySQL ON DUPLICATE，失败退 SQLite ON CONFLICT
            $upsertOk = false;
            try {
                $stS = $db->prepare("INSERT INTO mc_auth_sessions
                    (session_id, player_name, status, provider, gh_account, gh_email,
                     ip_address, created_at, verified_at, expires_at)
                    VALUES (:s, :p, 'verified', 'github_login', :l, :e,
                            :ip, :now, :now, :now)
                    ON DUPLICATE KEY UPDATE
                        status = 'verified',
                        gh_account = VALUES(gh_account),
                        gh_email = VALUES(gh_email),
                        verified_at = VALUES(verified_at)");
                $stS->bindValue(':s', $key, SQLITE3_TEXT);
                $stS->bindValue(':p', $loginPlayer, SQLITE3_TEXT);
                $stS->bindValue(':l', $ghUser, SQLITE3_TEXT);
                $stS->bindValue(':e', $ghEmail, SQLITE3_TEXT);
                $stS->bindValue(':ip', isset($_SERVER['REMOTE_ADDR']) ? $_SERVER['REMOTE_ADDR'] : '', SQLITE3_TEXT);
                $stS->bindValue(':now', time(), SQLITE3_INTEGER);
                $upsertOk = $stS->execute() !== false;
            } catch (\Throwable $e) { $upsertOk = false; }
            if (!$upsertOk) {
                try {
                    $stS = $db->prepare("INSERT INTO mc_auth_sessions
                        (session_id, player_name, status, provider, gh_account, gh_email,
                         ip_address, created_at, verified_at, expires_at)
                        VALUES (:s, :p, 'verified', 'github_login', :l, :e,
                                :ip, :now, :now, :now)
                        ON CONFLICT(session_id) DO UPDATE SET
                            status = 'verified',
                            gh_account = :l2,
                            gh_email = :e2,
                            verified_at = :now2");
                    $stS->bindValue(':s', $key, SQLITE3_TEXT);
                    $stS->bindValue(':p', $loginPlayer, SQLITE3_TEXT);
                    $stS->bindValue(':l', $ghUser, SQLITE3_TEXT);
                    $stS->bindValue(':e', $ghEmail, SQLITE3_TEXT);
                    $stS->bindValue(':ip', isset($_SERVER['REMOTE_ADDR']) ? $_SERVER['REMOTE_ADDR'] : '', SQLITE3_TEXT);
                    $stS->bindValue(':now', time(), SQLITE3_INTEGER);
                    $stS->bindValue(':l2', $ghUser, SQLITE3_TEXT);
                    $stS->bindValue(':e2', $ghEmail, SQLITE3_TEXT);
                    $stS->bindValue(':now2', time(), SQLITE3_INTEGER);
                    $stS->execute();
                } catch (\Throwable $e2) { /* 忽略 */ }
            }
        } catch (\Throwable $e) { /* 忽略，回跳仍成功 */ }

        // 回跳：player.php?gl_ok=1&gl_user=xxx（Java 轮询时按玩家名查 mc_auth_sessions）
        $q = 'gl_ok=1&gl_user=' . urlencode($ghUser) . '&gl_email=' . urlencode($ghEmail);
        header('Location: ' . $baseSite . '/player.php?' . $q);
        exit;
    } else {
    // ★ 1727 根治：gh_auth_tokens.player_name 此前用 $player(=sessionId gh_+24hex) 写库，
    //   与 mc_auth_sessions 回查的真玩家名不一致 → Java 按玩家名查 gh_auth_tokens 拿不到 token。
    //   回查真 player_name（gh_+24hex 是 create_session 的 sessionId），回查失败退旧逻辑。
    $ghBindPlayer = trim((string)$player);
    if (preg_match('/^gh_[0-9a-f]{24}$/', $ghBindPlayer)) {
        try {
            $stPf = $db->prepare("SELECT player_name FROM mc_auth_sessions WHERE session_id = ? LIMIT 1");
            $stPf->bindValue(1, $ghBindPlayer, SQLITE3_TEXT);
            $rsPf = $stPf->execute();
            $rowPf = $rsPf ? $rsPf->fetchArray(SQLITE3_ASSOC) : null;
            if ($rowPf && !empty($rowPf['player_name'])) { $ghBindPlayer = (string)$rowPf['player_name']; }
        } catch (\Throwable $ePf) { /* 回查失败用原值 */ }
    }
    try { $db->exec("ALTER TABLE web_tickets ADD COLUMN gh_issue_number TEXT DEFAULT ''"); } catch (\Throwable $e) {}
        // ★ 15m44w 修：双语法兼容 upsert —— 线上已切 MySQL(运行模式=mysql)，
        //   旧版只写 SQLite 语法 `ON CONFLICT(...) DO UPDATE`，MySQL 直接报 1064 被吞，
        //   玩家重新授权 token 没写进库 → gh_cfg.php 验活拿旧 token 401 → 授权横条消失。
        //   策略：先试 MySQL `ON DUPLICATE KEY UPDATE`（主键 player_name），失败再试
        //   SQLite `ON CONFLICT`，再失败退 DELETE+INSERT。
        $upsertOk = false;
        try {
            // MySQL 路径（caoyuanphp.gh_auth_tokens 主键 player_name）
            // ★ 15m44w 续4：建表用 VARCHAR(500) 对齐线上 caoyuanphp 实际 schema(MySQL TEXT 不能做 PK)。
            $db->exec("CREATE TABLE IF NOT EXISTS gh_auth_tokens (
                player_name VARCHAR(500) PRIMARY KEY,
                gh_login VARCHAR(500) DEFAULT '',
                access_token TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )");
            $stMy = $db->prepare("INSERT INTO gh_auth_tokens (player_name, gh_login, access_token, updated_at)
                                  VALUES (:p, :l, :t, :now)
                                  ON DUPLICATE KEY UPDATE
                                    gh_login = VALUES(gh_login),
                                    access_token = VALUES(access_token),
                                    updated_at = VALUES(updated_at)");
            $stMy->bindValue(':p', $ghBindPlayer, SQLITE3_TEXT);
            $stMy->bindValue(':l', $ghUser, SQLITE3_TEXT);
            $stMy->bindValue(':t', $accessToken, SQLITE3_TEXT);
            $stMy->bindValue(':now', time(), SQLITE3_INTEGER);
            $upsertOk = $stMy->execute() !== false;
        } catch (\Throwable $e) { $upsertOk = false; }
        if (!$upsertOk) {
            try {
                // SQLite 路径（老 db 模式）
                $st = $db->prepare("INSERT INTO gh_auth_tokens (player_name, gh_login, access_token, updated_at)
                                    VALUES (:p, :l, :t, :now)
                                    ON CONFLICT(player_name) DO UPDATE SET
                                      gh_login = :l2, access_token = :t2, updated_at = :now2");
                $st->bindValue(':p', $ghBindPlayer, SQLITE3_TEXT);
                $st->bindValue(':l', $ghUser, SQLITE3_TEXT);
                $st->bindValue(':t', $accessToken, SQLITE3_TEXT);
                $st->bindValue(':now', time(), SQLITE3_INTEGER);
                $st->bindValue(':l2', $ghUser, SQLITE3_TEXT);
                $st->bindValue(':t2', $accessToken, SQLITE3_TEXT);
                $st->bindValue(':now2', time(), SQLITE3_INTEGER);
                $upsertOk = $st->execute() !== false;
            } catch (\Throwable $e2) { $upsertOk = false; }
        }
        if (!$upsertOk) {
            // 双语法都失败（主键类型冲突等）→ 退 DELETE+INSERT
            try {
                $db->exec("DELETE FROM gh_auth_tokens WHERE player_name = '" . str_replace("'", "''", $ghBindPlayer) . "'");
                $db->exec("INSERT INTO gh_auth_tokens (player_name, gh_login, access_token, updated_at)
                           VALUES ('" . str_replace("'", "''", $player) . "', '" . str_replace("'", "''", $ghUser) . "',
                                   '" . str_replace("'", "''", $accessToken) . "', " . time() . ")");
            } catch (\Throwable $e3) { /* 忽略，回跳仍成功 */ }
        }
    } // end else (玩家授权写 gh_auth_tokens)

    // ★ 12-01 根治：绑定分支此前不拉邮箱 → mc_auth_sessions.gh_email 恒空
    //   → Java 按玩家名兜底查到本行时拿到空邮箱。此处补拉 /user/emails（与 login 分支一致）。
    if (!isset($ghEmail) || $ghEmail === '') {
        $chEB = curl_init();
        curl_setopt($chEB, CURLOPT_URL, 'https://api.github.com/user/emails');
        curl_setopt($chEB, CURLOPT_HTTPHEADER, [
            'Authorization: token ' . $accessToken,
            'Accept: application/vnd.github.v3+json',
            'User-Agent: Sdf1-login-GitHub-OAuth/1.0 (caoyuan.ypshidifu.cn)',
            'X-GitHub-Api-Version: 2022-11-28',
        ]);
        curl_setopt($chEB, CURLOPT_RETURNTRANSFER, true);
        curl_setopt($chEB, CURLOPT_TIMEOUT, 15);
        curl_setopt($chEB, CURLOPT_SSL_VERIFYPEER, true);
        curl_setopt($chEB, CURLOPT_HTTP_VERSION, CURL_HTTP_VERSION_1_1);
        $emailBodyB = curl_exec($chEB);
        $emailsB = json_decode((string)$emailBodyB, true);
        if (is_array($emailsB)) {
            foreach ($emailsB as $em) {
                if (!empty($em['email']) && !empty($em['primary'])) {
                    $ghEmail = (string)$em['email'];
                    break;
                }
            }
            if (!isset($ghEmail) || $ghEmail === '') {
                foreach ($emailsB as $em) {
                    if (!empty($em['email'])) { $ghEmail = (string)$em['email']; break; }
                }
            }
        }
    }

    // ★ 15m44z 续（19:59 根治）：OAuth 回调成功后写 fresh flag（短期 10min，按玩家名）
    //   gh_cfg 读到 flag → 免 /user 验活直接判有效，彻底避开 CF 边缘偶发 401 把刚授权的有效
    //   token 误判成「token 可能已失效」。flag 路径 __DIR__/../gh_oauth_fresh/{player}.json
    $freshDir = __DIR__ . '/../gh_oauth_fresh';
    @mkdir($freshDir, 0755, true);
    @file_put_contents($freshDir . '/' . md5($player) . '.json', json_encode([
        'player' => $player, 'ts' => time(), 'exp' => time() + 600,
    ]));
    @chmod($freshDir . '/' . md5($player) . '.json', 0600);

    // ★ 对齐 Gitee: 玩家「绑定 GitHub」也写 mc_auth_sessions status=verified(provider=github_login),
    //   让 Java 轮询 check_session 命中 verified 后自动 setGhAccount 入库, 不再卡 player.php 登录页。
    //   (Gitee 回跳前 L413 即写 verified, 故 Gitee 授权后游戏内自动完成; GitHub 此前漏写→卡登录页。)
    if (!$isAdminAuth) {
        try {
            // ★ 15m44z修：$player 可能是 create_session 的 sessionId(gh_+24hex) 而非真玩家名，
            //   写 mc_auth_sessions 前先回查真 player_name，否则 Java 按玩家名轮询查不到。
            $bindPlayer = trim((string)$player);
            if (preg_match('/^gh_[0-9a-f]{24}$/', $bindPlayer)) {
                try {
                    $stPf = $db->prepare("SELECT player_name FROM mc_auth_sessions WHERE session_id = ? LIMIT 1");
                    $stPf->bindValue(1, $bindPlayer, SQLITE3_TEXT);
                    $rsPf = $stPf->execute();
                    $rowPf = $rsPf ? $rsPf->fetchArray(SQLITE3_ASSOC) : null;
                    if ($rowPf && !empty($rowPf['player_name'])) { $bindPlayer = (string)$rowPf['player_name']; }
                } catch (\Throwable $ePf) { /* 回查失败用原值 */ }
            }
            $sessKey = 'ghbind_' . md5($bindPlayer);
            $upOk = false;
            try {
                $stS = $db->prepare("INSERT INTO mc_auth_sessions
                    (session_id, player_name, status, provider, gh_account, gh_email,
                     ip_address, created_at, verified_at, expires_at)
                    VALUES (:s, :p, 'verified', 'github_login', :l, :e,
                            :ip, :now, :now, :now)
                    ON DUPLICATE KEY UPDATE
                        status = 'verified',
                        gh_account = VALUES(gh_account),
                        gh_email = VALUES(gh_email),
                        verified_at = VALUES(verified_at)");
                $stS->bindValue(':s', $sessKey, SQLITE3_TEXT);
                $stS->bindValue(':p', $bindPlayer, SQLITE3_TEXT);
                $stS->bindValue(':l', $ghUser, SQLITE3_TEXT);
                $stS->bindValue(':e', isset($ghEmail) ? $ghEmail : '', SQLITE3_TEXT);
                $stS->bindValue(':ip', isset($_SERVER['REMOTE_ADDR']) ? $_SERVER['REMOTE_ADDR'] : '', SQLITE3_TEXT);
                $stS->bindValue(':now', time(), SQLITE3_INTEGER);
                $upOk = $stS->execute() !== false;
            } catch (\Throwable $e) { $upOk = false; }
            if (!$upOk) {
                $stS = $db->prepare("INSERT INTO mc_auth_sessions
                    (session_id, player_name, status, provider, gh_account, gh_email,
                     ip_address, created_at, verified_at, expires_at)
                    VALUES (:s, :p, 'verified', 'github_login', :l, :e,
                            :ip, :now, :now, :now)
                    ON CONFLICT(session_id) DO UPDATE SET
                        status = 'verified',
                        gh_account = :l2,
                        gh_email = :e2,
                        verified_at = :now2");
                $stS->bindValue(':s', $sessKey, SQLITE3_TEXT);
                $stS->bindValue(':p', $bindPlayer, SQLITE3_TEXT);
                $stS->bindValue(':l', $ghUser, SQLITE3_TEXT);
                $stS->bindValue(':e', isset($ghEmail) ? $ghEmail : '', SQLITE3_TEXT);
                $stS->bindValue(':ip', isset($_SERVER['REMOTE_ADDR']) ? $_SERVER['REMOTE_ADDR'] : '', SQLITE3_TEXT);
                $stS->bindValue(':now', time(), SQLITE3_INTEGER);
                $stS->bindValue(':l2', $ghUser, SQLITE3_TEXT);
                $stS->bindValue(':e2', isset($ghEmail) ? $ghEmail : '', SQLITE3_TEXT);
                $stS->bindValue(':now2', time(), SQLITE3_INTEGER);
                $stS->execute();
            }
            @error_log('[gh_oauth 玩家绑定] 写 mc_auth_sessions verified player=' . $bindPlayer . ' ghUser=' . $ghUser);
        } catch (\Throwable $e) {
            @error_log('[gh_oauth 玩家绑定] 写 mc_auth_sessions 异常: ' . $e->getMessage());
        }
    }

    // 回跳：admin 授权 → admin.php?gh_admin_ok=1；玩家授权 → player.php?gh_ok=1
    // ★ 15m44z修：admin 回跳带上 SEC 动态令牌（从 state 的 admin::SEC 还原），否则 secTokenGate 404
    $secTok = '';
    if ($isAdminAuth && strpos($player, 'admin::') === 0) {
        $secTok = substr($player, 7);   // 'admin::' 后 7 字符 = SEC 令牌
        // 重新算 isAdminAuth 用的 $player 是完整 state，写库时应只用 'admin'
    }
    if ($isAdminAuth) {
        $q = 'gh_admin_ok=1&gh_user=' . urlencode($ghUser);
        if ($secTok !== '') $q .= '&token=' . urlencode($secTok);
        header('Location: ' . $baseSite . '/admin.php?' . $q);
    } else {
        header('Location: ' . $baseSite . '/player.php?gh_ok=1&gh_user=' . urlencode($ghUser));
    }
    exit;
}

// ===== 发起授权：解析玩家名（token 优先，player 兜底）=====
$playerName = '';
$tk = isset($_GET['token']) ? trim((string)$_GET['token']) : '';
if ($tk !== '') {
    $info = validateTokenSilent($tk);
    if ($info && !empty($info['player'])) $playerName = $info['player'];
    // ★ 15m44w 续5：weblogin token 过期也能认玩家身份（查 weblogin_tokens 不过期判定），
    //   避免授权 token 被存到 'anon' 名下（旧逻辑普通 token 未命中直接落 anon）。
    if ($playerName === '') {
        try {
            $dbN = getDB();
            $stN = $dbN->prepare("SELECT player_name FROM weblogin_tokens WHERE web_token = :wtk");
            $stN->bindValue(':wtk', $tk, SQLITE3_TEXT);
            $pr = $stN->execute()->fetchArray(SQLITE3_ASSOC);
            if ($pr && !empty($pr['player_name'])) $playerName = $pr['player_name'];
        } catch (\Throwable $e) { /* ignore */ }
    }
}
if ($playerName === '' && isset($_GET['player'])) $playerName = trim((string)$_GET['player']);
// ★ 15m44z：?admin=1 → 后台管理员授权，state 固定 'admin'（回调查此值写 gh_admin_tokens）
//   ★ 15m44z修：透传 SEC 动态令牌（secrelay）塞进 state，回调还原后回跳 admin.php?token=xxx，
//   否则回跳不带 token 被 secTokenGate 安全闸 404。
$secRelay = isset($_GET['secrelay']) ? trim((string)$_GET['secrelay']) : '';
// ★ 15m44z 第三方登录用途：?purpose=login&player=xxx → state='login::xxx'，scope 改 user:email 只读
$purpose = isset($_GET['purpose']) ? trim((string)$_GET['purpose']) : '';
$ghScope = 'repo'; // 默认工单用途 scope
if (isset($_GET['admin']) && $_GET['admin'] === '1') {
    $playerName = 'admin';
    if ($secRelay !== '') $playerName = 'admin::' . $secRelay;   // state=「admin::SEC令牌」
} elseif ($purpose === 'login' && $playerName !== '') {
    // 登录用途：玩家名优先 ?player=，兜底 anon
    if ($playerName === 'anon' || $playerName === 'admin') {
        // 防止 admin/anon 误走登录用途
        $playerName = isset($_GET['player']) ? trim((string)$_GET['player']) : '';
    }
    $ghScope = 'user:email'; // 只读邮箱，不写 GitHub
}
if ($playerName === '') $playerName = 'anon';
// state 区分用途：login 用途前缀 'login::'，工单/admin 维持原样
$state = ($purpose === 'login' && strpos($playerName, 'admin') !== 0) ? ('login::' . $playerName) : $playerName;

$authUrl = $ghAuthorize . '?' . http_build_query([
    'client_id'    => $clientId,
    'redirect_uri' => $oauthUrl,
    'scope'        => $ghScope,
    'state'        => $state,
]);
header('Location: ' . $authUrl);
exit;
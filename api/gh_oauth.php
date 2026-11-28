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
 */

while (ob_get_level() > 0) { @ob_end_clean(); }
ob_start();
header('X-Content-Type-Options: nosniff');

error_reporting(E_ALL);
ini_set('display_errors', '0');
if (function_exists('opcache_invalidate')) { @opcache_invalidate(__FILE__); }

require_once __DIR__ . '/../core.php';
require_once __DIR__ . '/../lsky.php';
require_once __DIR__ . '/../gh_api.php';   // 15m44s: ghApiRequest（验活 token）

$cfg = loadImgJson();
if (!$cfg['gh_enabled']) {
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

    // 写库：独立表 gh_auth_tokens（玩家名→GitHub access_token），不污染 web_tickets。
    //   工单表只留 gh_issue_number 一列（记录已同步的 issue 号），授权 token 单独存。
    // ★ 15m44z：admin 分支 —— ?admin=1 发起的授权（state='admin'），token 写独立表 gh_admin_tokens，
    //   供「后台管理员后台回复同步 GitHub」使用（与玩家 token 表隔离，后台不复用玩家身份）。
    // ★ 15m44z修：state 可能是 'admin' 或 'admin::SEC令牌'（secrelay 透传），前缀匹配即 admin 授权
    $isAdminAuth = (strpos($player, 'admin') === 0);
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
            $stMy = $db->prepare("INSERT INTO gh_admin_tokens (admin_key, gh_login, access_token, updated_at)
                                  VALUES ('admin', :l, :t, :now)
                                  ON DUPLICATE KEY UPDATE
                                    gh_login = VALUES(gh_login),
                                    access_token = VALUES(access_token),
                                    updated_at = VALUES(updated_at)");
            $stMy->bindValue(':l', $ghUser, SQLITE3_TEXT);
            $stMy->bindValue(':t', $accessToken, SQLITE3_TEXT);
            $stMy->bindValue(':now', time(), SQLITE3_INTEGER);
            $upsertOk = $stMy->execute() !== false;
        } catch (\Throwable $e) { $upsertOk = false; }
        if (!$upsertOk) {
            try {
                $db->exec("DELETE FROM gh_admin_tokens WHERE admin_key = 'admin'");
                $db->exec("INSERT INTO gh_admin_tokens (admin_key, gh_login, access_token, updated_at)
                           VALUES ('admin', '" . str_replace("'", "''", $ghUser) . "',
                                   '" . str_replace("'", "''", $accessToken) . "', " . time() . ")");
            } catch (\Throwable $e2) { /* 忽略，回跳仍成功 */ }
        }
    } else {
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
            $stMy->bindValue(':p', $player, SQLITE3_TEXT);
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
                $st->bindValue(':p', $player, SQLITE3_TEXT);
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
                $db->exec("DELETE FROM gh_auth_tokens WHERE player_name = '" . str_replace("'", "''", $player) . "'");
                $db->exec("INSERT INTO gh_auth_tokens (player_name, gh_login, access_token, updated_at)
                           VALUES ('" . str_replace("'", "''", $player) . "', '" . str_replace("'", "''", $ghUser) . "',
                                   '" . str_replace("'", "''", $accessToken) . "', " . time() . ")");
            } catch (\Throwable $e3) { /* 忽略，回跳仍成功 */ }
        }
    } // end else (玩家授权写 gh_auth_tokens)

    // ★ 15m44z 续（19:59 根治）：OAuth 回调成功后写 fresh flag（短期 10min，按玩家名）
    //   gh_cfg 读到 flag → 免 /user 验活直接判有效，彻底避开 CF 边缘偶发 401 把刚授权的有效
    //   token 误判成「token 可能已失效」。flag 路径 __DIR__/../gh_oauth_fresh/{player}.json
    $freshDir = __DIR__ . '/../gh_oauth_fresh';
    @mkdir($freshDir, 0755, true);
    @file_put_contents($freshDir . '/' . md5($player) . '.json', json_encode([
        'player' => $player, 'ts' => time(), 'exp' => time() + 600,
    ]));
    @chmod($freshDir . '/' . md5($player) . '.json', 0600);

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
if (isset($_GET['admin']) && $_GET['admin'] === '1') {
    $playerName = 'admin';
    if ($secRelay !== '') $playerName = 'admin::' . $secRelay;   // state=「admin::SEC令牌」
}
if ($playerName === '') $playerName = 'anon';
$state = $playerName;

$authUrl = $ghAuthorize . '?' . http_build_query([
    'client_id'    => $clientId,
    'redirect_uri' => $oauthUrl,
    'scope'        => 'repo',
    'state'        => $state,
]);
header('Location: ' . $authUrl);
exit;

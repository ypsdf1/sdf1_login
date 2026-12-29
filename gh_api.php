<?php
/**
 * 15m44l 工单第二批：GitHub issue 双向同步 —— 共享 GitHub REST API 客户端 + 同步编排
 *
 * 职责（本文件不含敏感凭据，全读 img.json）：
 *   - ghApiRequest()  : 调 GitHub REST（access_token 走 Authorization: Bearer）
 *   - ghSyncCreate()  : PHP 建工单 → GitHub 建 issue（带 [工单#id] 前缀防循环）
 *   - ghSyncReply()   : PHP 回复工单 → GitHub issue 评论
 *   - ghHandleWebhook(): GitHub Webhook 事件 → 校验签名 + 识别前缀 + 回推 PHP
 *
 * 防循环标记：
 *   - PHP→GitHub 的 issue 标题/评论一律带  "[工单#<id>]" 前缀。
 *   - GitHub→PHP 的 Webhook 评论若含该前缀 = 我们 PHP 自己推过去的，直接跳过（不回写），
 *     避免无限循环；不含前缀 = GitHub 侧真人/机器人评论，回写 web_ticket_replies。
 */

// 防循环前缀（写库/写 GitHub 都用它）
if (!defined('GH_TICKET_PREFIX')) {
    define('GH_TICKET_PREFIX', '[工单#');   // 后接 id + "] "
}

// ★ 15m44v: 库文件自失效 —— 每次被 require 时 invalidate 自身 OPcache 副本。
//   部署 gh_api.php 后，只要任一入口（ticket.php/gh_oauth.php）再 require 一次，
//   就强制重读磁盘新版，避免旧版常驻 OPcache 导致新逻辑（占位符替换/ghLog 路径/
//   Cache-Control 头）不生效。入口顶部已有 opcache_invalidate(__FILE__)，但库文件
//   需自失效自身路径，双保险。
if (function_exists('opcache_invalidate')) { @opcache_invalidate(__FILE__, true); }

/** 取 img.json 的 GitHub 配置（懒重载） */
function ghGetCfg() {
    return loadImgJson();
}

// ===== ★ 15m44z 第三部分：GitHub App bot 匿名工单鉴权 =====
// 流程：App 私钥(PEM) 签 RS256 JWT → POST /app/installations/{id}/access_tokens
//       换 installation token（1h 有效）→ 用该 token 建 issue（归属 bot，提单人匿名）。
// installation token 缓存到文件（/plugin/gh_app_token_cache.json，git 拉黑），
//   有效期内复用，过期/失效重取。私钥路径来自 img.json 的 repo.imgrepo."github app".私钥。

/** base64url（无 padding） */
function ghB64Url($bin) {
    return rtrim(strtr(base64_encode($bin), '+/', '-_'), '=');
}

/** 用 App 私钥签 RS256 JWT（GitHub App 鉴权用，有效期 10min 内即可，取 9min）。 */
function ghAppJwt() {
    $cfg = ghGetCfg();
    $pemPath = isset($cfg['gh_app_pem_path']) ? (string)$cfg['gh_app_pem_path'] : '';
    $appId = isset($cfg['gh_app_id']) ? (string)$cfg['gh_app_id'] : '';
    if ($pemPath === '' || $appId === '' || !is_readable($pemPath)) {
        return ''; // 私钥缺失/不可读
    }
    $keyPem = file_get_contents($pemPath);
    if ($keyPem === false) return '';
    if (!function_exists('openssl_pkey_get_private')) return ''; // openssl 扩展缺失
    $priv = openssl_pkey_get_private($keyPem);
    if ($priv === false) return '';
    $now = time();
    $header = ghB64Url(json_encode(['alg' => 'RS256', 'typ' => 'JWT']));
    $payload = ghB64Url(json_encode(['iat' => $now, 'exp' => $now + 540, 'iss' => $appId]));
    $signingInput = $header . '.' . $payload;
    $ok = openssl_sign($signingInput, $signature, $priv, OPENSSL_ALGO_SHA256);
    if (!$ok) return '';
    return $signingInput . '.' . ghB64Url($signature);
}

/**
 * 取（并缓存）installation access token。
 * @return 字符串 token；取不到返回 ''。
 *   缓存文件含 {token, expires_at}，有效期 55min（留 5min 余量防过期）。
 */
function ghAppInstallationToken() {
    $cfg = ghGetCfg();
    if (empty($cfg['gh_app_bot'])) return ''; // appbot 未启用
    $cacheFile = __DIR__ . '/gh_app_token_cache.json';
    $altCacheFile = __DIR__ . '/.gh_app_token_cache.json';
    // ★ 12-28 修：主缓存文件历史上被 root 拥有（旧部署手动产物），www 用户不可写，
    //   过期后写新缓存必失败 → appbot 永久不可用（补推全部静默失败）。
    //   写缓存按「主文件可写 → 主文件；否则写备用点文件（目录 www 可写）」落盘，读也两处都查。
    // 读缓存（主 + 备用，取未过期且剩余>5min 的）
    // ★ 12-29 修：$c 可能为 null（0 字节缓存文件 / json_decode 失败），
    //   不能用 array 类型 hint，否则 TypeError 炸掉整个 ghAppInstallationToken。
    $pickValid = function ($c) {
        return is_array($c) && !empty($c['token']) && (int)($c['expires_at'] ?? 0) > time() + 300;
    };
    foreach ([$cacheFile, $altCacheFile] as $f) {
        if (is_readable($f)) {
            $c = json_decode((string)file_get_contents($f), true);
            if ($pickValid($c)) {
                // 命中主/备用任一有效缓存：若主文件已可写则回写主文件统一单一数据源
                if ($f !== $cacheFile && is_writable($cacheFile)) {
                    @file_put_contents($cacheFile, file_get_contents($f));
                    @file_put_contents($f, '');
                }
                return (string)$c['token'];
            }
        }
    }
    $jwt = ghAppJwt();
    if ($jwt === '') return '';
    $instId = (string)($cfg['gh_app_installation_id'] ?? '');
    // 未配 installation id → 动态查（取该 App 在目标仓 owner 下的第一个安装）
    if ($instId === '' || $instId === '0') {
        $r = ghApiRequest('GET', '/app/installations?per_page=100', null, $jwt);
        if (!$r['ok'] || !is_array($r['data'])) return '';
        $target = (string)($cfg['gh_repo'] ?? '');
        $owner = $target !== '' ? explode('/', $target)[0] : '';
        $found = '';
        foreach ($r['data'] as $ins) {
            if (!is_array($ins)) continue;
            $accLogin = isset($ins['account']['login']) ? (string)$ins['account']['login'] : '';
            $accId = isset($ins['account']['id']) ? (int)$ins['account']['id'] : 0;
            if ($owner !== '' && ($accLogin === $owner || $accId === (int)$owner)) { $found = (string)$ins['id']; break; }
        }
        if ($found === '' && !empty($r['data'][0]['id'])) $found = (string)$r['data'][0]['id'];
        if ($found === '') return '';
        $instId = $found;
    }
    // 换 installation token
    $r = ghApiRequest('POST', '/app/installations/' . $instId . '/access_tokens', [], $jwt);
    if (!$r['ok'] || !is_array($r['data']) || empty($r['data']['token'])) {
        ghLog('appbot install token fail: ' . $r['msg']);
        return '';
    }
    $token = (string)$r['data']['token'];
    $cacheJson = json_encode([
        'token' => $token,
        'expires_at' => time() + 3300,
        'installation_id' => $instId,
    ]);
    // 写缓存：主文件优先；主文件不可写（root 残留）则写备用点文件（www 可写目录）
    $written = false;
    if (@file_put_contents($cacheFile, $cacheJson) !== false) {
        @chmod($cacheFile, 0644);
        @file_put_contents($altCacheFile, ''); // 清掉备用，保持单一数据源
        $written = true;
    } elseif (@file_put_contents($altCacheFile, $cacheJson) !== false) {
        @chmod($altCacheFile, 0644);
        $written = true;
        ghLog('appbot token cache: 主文件不可写，已写备用缓存 ' . $altCacheFile);
    }
    if (!$written) {
        ghLog('appbot token cache: 主/备均不可写，本次不缓存（token 仍可用，下轮重新申请）');
    }
    return $token;
}

/** appbot 是否可用（启用 + 能拿到 installation token）。 */
function ghAppBotReady() {
    $cfg = ghGetCfg();
    if (empty($cfg['gh_app_bot'])) return false;
    return ghAppInstallationToken() !== '';
}

/**
 * ★ 15m44z（用户定调·优先级重排）：管理员后台回复同步 GitHub 的 token 选择。
 *   优先级链路：
 *     ① 后台管理员单独授权的 GitHub token（gh_admin_tokens 表）→ 用该账号身份提交；
 *     ② 没有 → appbot installation token（caoyuan-server bot 兜底代发）；
 *     ③ 都没有 → 返回 ''（ticketAdminReply 捕获后提示：开匿名开关 / 先授权 GitHub / 切内置工单模式）。
 *   不再借用提报玩家身份（后台是管理员角色，与玩家隔离）。
 *
 * ★ 12-29 修：gh_admin_tokens 里存的若是 gho_（玩家 OAuth）则降级走 appbot。
 *   gho_ 只能操作玩家自己账号的仓库，对服务器仓库（caoyuanwiki）无权发评论。
 *   只有 ghp_/github_pat_（管理员 PAT）才算 ① 有效管理员 token。
 */
function ghAdminBotToken($ticketId) {
    $db = getDB();
    // ① 后台管理员授权的 GitHub 用户 token（gh_admin_tokens 独立表）
    //   ★ 12-29：只认 ghp_/github_pat_（管理员 PAT），gho_（玩家 OAuth）降级走 ② appbot
    try {
        $stA = $db->prepare("SELECT access_token FROM gh_admin_tokens WHERE admin_key = :k AND access_token != '' ORDER BY updated_at DESC LIMIT 1");
        $stA->bindValue(':k', 'admin', SQLITE3_TEXT);
        $aRow = $stA->execute()->fetchArray(SQLITE3_ASSOC);
        if ($aRow && !empty($aRow['access_token'])) {
            $tok = (string)$aRow['access_token'];
            // gho_ 是玩家 OAuth → 对服务器仓库无权 → 降级走 appbot
            if (strpos($tok, 'gho_') !== 0) {
                return $tok;
            }
            ghLog('ghAdminBotToken: gh_admin_tokens 存的是 gho_（玩家 OAuth），降级走 appbot');
        }
    } catch (\Throwable $e) { /* 表未建 → 走 appbot */ }
    // ② appbot installation token（兜底代发）
    if (function_exists('ghAppBotReady') && ghAppBotReady()) {
        $tk = ghAppInstallationToken();
        if ($tk !== '') return $tk;
    }
    // ③ 都没有
    return '';
}

/**
 * GitHub REST 底层请求。
 * @return ['ok'=>bool,'status'=>int,'msg'=>string,'data'=>mixed]
 */
function ghApiRequest($method, $path, $payload = null, $token = null) {
    $repo = ghGetCfg()['gh_repo'];
    if ($repo === '') return ['ok' => false, 'status' => 0, 'msg' => 'GitHub 仓库未配置（img.json repo.url）', 'data' => null];
    $url = 'https://api.github.com' . $path;
    if (!function_exists('curl_init')) return ['ok' => false, 'status' => 0, 'msg' => '服务器缺 curl 扩展', 'data' => null];

    $ch = curl_init();
    $headers = [
        'Accept: application/vnd.github+json',
        'X-GitHub-Api-Version: 2022-11-28',
        'User-Agent: caoyuan-ticket-bot',
        // ★ 15m44v: 验活/读操作禁缓存 —— 防止 Cloudflare 边缘缓存 /user 等响应导致
        //   token 验真误判（失效 token 被 CF 吐旧 200 缓存）。写操作(POST 建单/评论)带
        //   no-store 无害。
        'Cache-Control: no-store',
    ];
    if ($token !== null && $token !== '') $headers[] = 'Authorization: Bearer ' . $token;

    if (strtoupper($method) === 'POST') {
        curl_setopt($ch, CURLOPT_POST, true);
        if ($payload !== null) {
            $json = json_encode($payload, JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES);
            curl_setopt($ch, CURLOPT_POSTFIELDS, $json);
            $headers[] = 'Content-Type: application/json';
        }
    } else {
        curl_setopt($ch, CURLOPT_CUSTOMREQUEST, strtoupper($method));
        // ★ 15m44r: 非 POST（PATCH/DELETE 等）若带 payload 也要发 JSON body，
        //   旧版只设 CUSTOMREQUEST 不写 PREFEREDFIELDS → PATCH 关单空 body 必 400。
        if ($payload !== null) {
            $json = json_encode($payload, JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES);
            curl_setopt($ch, CURLOPT_POSTFIELDS, $json);
            $headers[] = 'Content-Type: application/json';
        }
    }
    curl_setopt($ch, CURLOPT_URL, $url);
    curl_setopt($ch, CURLOPT_RETURNTRANSFER, true);
    curl_setopt($ch, CURLOPT_CONNECTTIMEOUT, 10);
    curl_setopt($ch, CURLOPT_TIMEOUT, 30);
    curl_setopt($ch, CURLOPT_SSL_VERIFYPEER, true);
    curl_setopt($ch, CURLOPT_SSL_VERIFYHOST, 2);
    curl_setopt($ch, CURLOPT_HTTPHEADER, $headers);
    // ★ 15m44x：强制 HTTP/1.1 + 断流重试（与 lsky.php 一致，防 CF 边缘偶发 h2 PROTOCOL_ERROR）
    curl_setopt($ch, CURLOPT_HTTP_VERSION, CURL_HTTP_VERSION_1_1);

    $body = curl_exec($ch);
    $errno = curl_errno($ch);
    $err = curl_error($ch);
    for ($attempt = 1; $errno !== 0 && $attempt < 3; $attempt++) {
        $body = curl_exec($ch);
        $errno = curl_errno($ch);
        $err = curl_error($ch);
    }
    $status = (int)curl_getinfo($ch, CURLINFO_RESPONSE_CODE);
    // ★ 15m44w 续5c：删 curl_close(PHP8.0+ 是 no-op, 8.5 报 deprecation 警告污染 JSON 响应体,
    //   致前端 res.json() 解析失败 → GitHub 授权横条消失)。PHP8 下 $ch 出作用域自动关闭。
    if ($errno) return ['ok' => false, 'status' => 0, 'msg' => 'cURL ' . $errno . ': ' . $err, 'data' => null];
    $j = json_decode((string)$body, true);
    $msg = (is_array($j) && isset($j['message']) && $j['message'] !== '')
            ? (string)$j['message']
            : ('HTTP ' . $status . ' ' . substr((string)$body, 0, 200));
    return [
        'ok' => ($status >= 200 && $status < 300),
        'status' => $status,
        'msg' => $msg,
        'data' => is_array($j) ? $j : null,
    ];
}

/** 从 img.json 的 webhook_secret 生成期望的 X-Hub-Signature-256 */
function ghWebhookExpectedSig($rawBody) {
    $secret = ghGetCfg()['gh_webhook_secret'];
    if ($secret === '') return '';
    return 'sha256=' . hash_hmac('sha256', $rawBody, $secret);
}

/** 校验 Webhook 签名（恒时比较防时序攻击）。无 secret 时放行（开发环境）。 */
function ghWebhookVerify($rawBody, $signatureHeader) {
    $secret = ghGetCfg()['gh_webhook_secret'];
    if ($secret === '') return true; // 未配密钥（开发）放行
    $expected = ghWebhookExpectedSig($rawBody);
    return hash_equals($expected, (string)$signatureHeader);
}

/**
 * PHP 建工单 → GitHub 建 issue。
 * 返回 true 成功 / false 失败（调用方非阻塞：失败不影响 PHP 工单入库）。
 * issue 标题带前缀 [工单#id] 供 Webhook 识别。
 */
function ghSyncCreate($ticketId, $player, $title, $description, $images = [], $token = '', $anon = false) {
    $cfg = ghGetCfg();
    if (!$cfg['gh_enabled']) return false;
    if ($token === '') {
        // 没拿到 access_token（玩家未授权）→ 跳过同步（PHP 工单照常）
        ghLog('create issue skipped: no gh token for player ' . $player);
        return false;
    }
    $repo = $cfg['gh_repo'];
    $ghTitle = GH_TICKET_PREFIX . $ticketId . '] ' . $title;
    // issue body：玩家名 + 描述 + 附件
    //   - @gh: 开头 = GitHub 模式占位附件（只记文件名，不走图床）→ 显示为「📎 附件：文件名」
    //   - http(s)  = 真实图床外链 → 用 markdown 图片语法

    // ★ 15m44q: 服务端把描述里的 [图片N] 占位符就地替换成「📎 附件N」。
    //   占位符是前端暂存附件时插进描述的（提交后才在客户端替换），服务端拿到的 description
    //   仍带着 [图片N]。旧版 ghSyncCreate 直接把原始描述塞进 issue body，导致 GitHub 上
    //   显示「abc[图片1]」占位符没被替换（用户实测附件不对根因）。附件名统一在末尾集中
    //   展示一次，描述里的 [图片N] 只标记"此处有附件"不重复展示文件名。
    // ★ 15m44v 修：替换串几经踩坑——
    //   初版 '\U📎 附件\1\E'：\U..\E 是 PCRE【大小写转换开关】（\U=全大写\E=恢复），夹在 emoji 后误转 CJK。
    //   二版 '\u📎 附件\1'：PHP 单引号里 \u 是【字面 反斜杠+u】（单引号只认 \' 和 \\），
    //     传给 PCRE 替换串的 \u = "下个字符转大写"指令，对 emoji 无效→吐出字面 u（issue body 出现 "u 📎 附件1"）。
    //   终版：替换串不含任何大小写/转义指令，emoji 直接写字面值，只留 \1 反向引用（数字组号）。
    //     PCRE 替换串里 \1 = 引用捕获组 1（占位符里的数字 N），emoji「📎」直接是普通字符，无副作用。
    $desc = (string)$description;
    $hasAttach = false;
    foreach ((is_array($images) ? $images : []) as $u) {
        if (is_string($u)) { $hasAttach = true; break; }
    }
    if ($hasAttach) {
        // ★ 15m44v 终版：替换串用【单引号】'📎 附件\1'。
        //   - PHP 单引号里 \1 = 字面 反斜杠+1 → 正确传给 PCRE 作反向引用（引用捕获组1=数字N）。
        //   - 若用双引号 "\U0001F4CE 附件\1"：\1 会被 PHP 解析成八进制 0x01 控制字符，
        //     且 \U0001F4CE 在 PHP 双引号才是 emoji（单引号不认 \U 转义）——两种引号各有坑。
        //   - 单引号 + 直接写字面 emoji（文件本身 UTF-8 存 📎）= 最干净，无大小写指令、无八进制误读。
        $desc = preg_replace('/\[图片(\d+)\]/u', '📎 附件\1', $desc);
    }
    // ★ 15m44v: 建单诊断日志（写 /plugin/gh_sync.log），记录替换后描述 + 附件，定位占位符未替换。
    ghLog('create ticket=' . $ticketId . ' has_attach=' . ($hasAttach ? 'y' : 'n')
         . ' desc_len=' . mb_strlen($desc)
         . ' desc_head=' . mb_substr($desc, 0, 80)
         . ' imgs=' . json_encode($images, JSON_UNESCAPED_UNICODE));
    // ★ 工单正文头部是否写「玩家：xxx」由 $anon（是否匿名）决定，而非 token 类型：
    //   - 勾了匿名（$anon=true）→ 纯匿名：issue 正文不写提单人，只留 PHP 后台（web_tickets.requester）。
    //   - 没勾匿名 → 写「玩家：user」头部（含 appbot 代发的未授权工单），便于运维在 GitHub 追溯提单人。
    $bodyParts = [];
    if (!$anon && $player !== '') {
        $bodyParts[] = '玩家：`' . $player . '`';
        $bodyParts[] = '';
    }
    if ($desc !== '') $bodyParts[] = $desc;
    if (is_array($images) && count($images) > 0) {
        $bodyParts[] = '';
        foreach ($images as $i => $u) {
            if (is_string($u) && strpos($u, '@gh:') === 0) {
                // @gh:附件图N:文件名（图床没配时的回退占位）→ 只显示文件名，让玩家去 GitHub 传原图
                $label = str_replace('@gh:', '', $u);
                $bodyParts[] = '📎 附件' . ($i + 1) . '：`' . $label . '`（需在 GitHub issue 上传原图）';
            } elseif (is_string($u) && strpos($u, '@local:') === 0) {
                // ★ 12-28 三级兜底：GitHub+图床均失败 → 图片存本地 ./issue/，issue body 标注服务器路径
                $fname = str_replace('@local:', '', $u);
                $bodyParts[] = '📎 附件' . ($i + 1) . '：`' . $fname . '`（服务器本地存储，需联系管理员查看原图）';
            } elseif (is_string($u) && (strpos($u, 'http://') === 0 || strpos($u, 'https://') === 0)) {
                // ★ 15m44v: 真实图床 URL → markdown 图片语法嵌进 issue body。
                //   GitHub 会把 ![](外链) 的图片自动转存到 user-images.githubusercontent.com CDN，
                //   issue 页正常显示实际图片（不再只是文件名）。
                $bodyParts[] = '附件' . ($i + 1) . '：' . "\n" . '![' . $u . '](' . $u . ')';
            } else {
                $bodyParts[] = '附件图' . ($i + 1) . '：' . $u;
            }
        }
    }
    $payload = ['title' => mb_substr($ghTitle, 0, 100), 'body' => implode("\n", $bodyParts)];
    $r = ghApiRequest('POST', '/repos/' . $repo . '/issues', $payload, $token);
    if (!$r['ok'] || !is_array($r['data']) || empty($r['data']['number'])) {
        ghLog('create issue failed: ' . $r['msg']);
        return false;
    }
    $issueNo = (string)$r['data']['number'];
    // 回写 gh_issue_number（老库先确保列存在）
    try {
        $db = getDB();
        try { $db->exec("ALTER TABLE web_tickets ADD COLUMN gh_issue_number TEXT DEFAULT ''"); } catch (\Throwable $e) { /* 列已存在 */ }
        // ★ 15m44z 第三部分：记录 issue 归属（bot/realname）——撤单/完结按归属者派发：
        //   bot 建的单→撤/完结交给机器人(installation token)；实名单→玩家 OAuth token(老逻辑)。
        //   判定：installation token 前缀 ghs_，玩家 OAuth token 前缀 gho_/ghp_。
        try { $db->exec("ALTER TABLE web_tickets ADD COLUMN gh_issue_owner TEXT DEFAULT ''"); } catch (\Throwable $e2) { /* 列已存在 */ }
        $owner = (strpos($token, 'ghs_') === 0) ? 'bot' : ((strpos($token, 'gho_') === 0 || strpos($token, 'ghp_') === 0) ? 'realname' : '');
        $st = $db->prepare("UPDATE web_tickets SET gh_issue_number = :n, gh_issue_owner = :o WHERE id = :id");
        $st->bindValue(':n', $issueNo, SQLITE3_TEXT);
        $st->bindValue(':o', $owner, SQLITE3_TEXT);
        $st->bindValue(':id', $ticketId, SQLITE3_INTEGER);
        $st->execute();
    } catch (\Throwable $e) { ghLog('write gh_issue_number: ' . $e->getMessage()); }
    return true;
}

/**
 * PHP 回复工单 → GitHub issue 评论。
 * 评论正文带前缀 [工单#id] 防 Webhook 回推循环。
 * 15m44z 第三部分：按 gh_issue_owner 匿名/实名派发——
 *   bot 建的单 → 评论不写提单人名字（匿名工单，提单信息只记 PHP 后台）；
 *   实名单     → 评论带 [玩家名] 角色标记（提单人是本人，公开无妨）。
 */
function ghSyncReply($ticketId, $message, $token, $sender, $adminAnon = false, $replyImages = []) {
    $cfg = ghGetCfg();
    if (!$cfg['gh_enabled']) return false;
    if ($token === '') return false;
    $repo = $cfg['gh_repo'];
    // 先查 gh_issue_number + gh_issue_owner（一条 SQL 取回，省一次 DB 查询）
    $issueNo = '';
    $owner = '';
    try {
        $db = getDB();
        $st = $db->prepare("SELECT gh_issue_number, gh_issue_owner FROM web_tickets WHERE id = :id");
        $st->bindValue(':id', $ticketId, SQLITE3_INTEGER);
        $row = $st->execute()->fetchArray(SQLITE3_ASSOC);
        if (!$row || empty($row['gh_issue_number'])) {
            // 该工单没对应 GitHub issue（未同步）→ 不评论
            return false;
        }
        $issueNo = (string)$row['gh_issue_number'];
        $owner = isset($row['gh_issue_owner']) ? (string)$row['gh_issue_owner'] : '';
    } catch (\Throwable $e) {
        ghLog('read gh_issue_number: ' . $e->getMessage());
        return false;
    }
    // ★ 12-29 用户定调：匿名工单永远不写玩家名；非匿名工单即使 bot 代发也要写 [sender]。
    //   判定依据是【本工单是不是匿名工单】，不是 token 前缀。
    //   - gh_issue_owner=bot 且 issue 正文不带「玩家：」→ 匿名，不写 [sender]
    //   - gh_issue_owner=realname 或 gh_issue_owner=bot 但正文带玩家名 → 非匿名，写 [sender]
    $isAnonComment = ($owner === 'bot');
    if ($owner === 'bot' && function_exists('ghIssueBodyHasPlayer')) {
        $isAnonComment = !ghIssueBodyHasPlayer($ticketId, $sender);
    }
    // 构造评论正文
    // ★ 15m45：标签 [工单#id]( [玩家名]) 后强制换两行再贴正文，避免 markdown 把
    //   标签与正文挤在同一行导致后续代码块/JSON 等被解析不完整。
    if ($adminAnon) {
        // ★ 15m44y（用户定调·动态拼凑）：管理员后台回复【任何时候都不写提单人身份】，固定 appbot
        //   （caoyuan-server bot）代发。正文按 img.json 的 server 段【动态拼凑两个变量】：
        //     servername（img.json.server.servername）+ adminname（img.json.server.adminname）
        //   → 「以下信息来自{servername}的管理员{adminname}回复：」。缺省兜底：变量空则用默认称呼，
        //   绝不留空占位、绝不写提报玩家名。
        $srvName = isset($cfg['server_name']) ? (string)$cfg['server_name'] : '';
        $admName = isset($cfg['admin_name'])  ? (string)$cfg['admin_name']  : '';
        if ($srvName === '') $srvName = '服务器';
        if ($admName === '') $admName = '管理员';
        $prefix = '以下信息来自' . $srvName . '的管理员' . $admName . '回复：';
        $body = GH_TICKET_PREFIX . $ticketId . '] [' . $srvName . ' 管理员]' . "\n\n"
             . '> **' . $prefix . '**' . "\n\n" . $message;
    } elseif ($isAnonComment) {
        // 匿名单：只写工单 ID 前缀 + 正文，不写提单人名字
        $body = GH_TICKET_PREFIX . $ticketId . ']' . "\n\n" . $message;
    } else {
        // 实名单：写 [工单#id][玩家名] 角色标记
        $body = GH_TICKET_PREFIX . $ticketId . '][' . $sender . ']' . "\n\n" . $message;
    }
    // ★ 12-28：回复附件图同步到 issue 评论
    if (!empty($replyImages)) {
        $imgLines = [];
        foreach ($replyImages as $imgUrl) {
            if (strpos($imgUrl, '@local:') === 0) {
                $imgLines[] = '> 📎 附件图（服务器本地存储，需联系管理员查看原图）';
            } elseif (strpos($imgUrl, '@gh:') === 0) {
                $imgLines[] = '> 📎 ' . substr($imgUrl, 4);
            } else {
                $imgLines[] = '![' . $imgUrl . '](' . $imgUrl . ')';
            }
        }
        $body .= "\n\n" . implode("\n\n", $imgLines);
    }
    $r = ghApiRequest('POST', '/repos/' . $repo . '/issues/' . $issueNo . '/comments', ['body' => $body], $token);
    if (!$r['ok']) ghLog('issue comment failed: ' . $r['msg']);
    return $r['ok'];
}

/** 取工单对应的 GitHub issue 号（无则返回 ''） */
function ghTicketIssueNumber($ticketId) {
    try {
        $db = getDB();
        $st = $db->prepare("SELECT gh_issue_number FROM web_tickets WHERE id = :id");
        $st->bindValue(':id', (int)$ticketId, SQLITE3_INTEGER);
        $row = $st->execute()->fetchArray(SQLITE3_ASSOC);
        return ($row && !empty($row['gh_issue_number'])) ? (string)$row['gh_issue_number'] : '';
    } catch (\Throwable $e) {
        return '';
    }
}

/**
 * ★ 12-29 新增：判断 issue 正文是否带「玩家：」头部。
 *   用于 ghTicketTokenByTicket 二次确认老 bot 工单是否其实是非匿名工单。
 *   返回 true=正文含玩家名，false=不含/读不到。
 */
function ghIssueBodyHasPlayer($ticketId, $player) {
    $issueNo = ghTicketIssueNumber($ticketId);
    if ($issueNo === '' || $player === '') return false;
    $cfg = ghGetCfg();
    if (empty($cfg['gh_enabled'])) return false;
    $repo = $cfg['gh_repo'];
    if ($repo === '') return false;
    // 用当前可用 token 读 issue 正文；只读不写，优先用 appbot，没有则尝试管理员 token
    $token = '';
    if (function_exists('ghAppBotReady') && ghAppBotReady()) {
        $token = ghAppInstallationToken();
    }
    if ($token === '') return false;
    $r = ghApiRequest('GET', '/repos/' . $repo . '/issues/' . $issueNo, null, $token);
    if (!$r['ok'] || !is_array($r['data'])) return false;
    $body = (string)($r['data']['body'] ?? '');
    // ghSyncCreate 非匿名头部固定为：玩家：`$player`
    return strpos($body, '玩家：`' . $player . '`') !== false;
}

/**
 * 15m44o: PHP 完结/驳回 → GitHub 关 issue（+ 一条状态说明评论）。
 * $kind: 'completed'（完结）| 'rejected'（驳回）。带前缀防 Webhook 循环。
 */
function ghSyncClose($ticketId, $kind, $token, $sender = 'admin') {
    $cfg = ghGetCfg();
    if (!$cfg['gh_enabled']) return false;
    if ($token === '') {
        ghLog('close skipped: no token (未授权/无提报玩家 token) ticket=' . $ticketId);
        return false;
    }
    $issueNo = ghTicketIssueNumber($ticketId);
    if ($issueNo === '') {
        ghLog('close skipped: empty gh_issue_number ticket=' . $ticketId);
        return false;
    }
    $repo = $cfg['gh_repo'];
    // ★ 15m44r: 关单不再重复贴「工单已驳回」评论（驳回原因评论已由 ticketReject 的
    //   ghSyncReply 贴出，完结场景也没有单独原因评论可贴，再贴一条纯属噪音）。
    // ★ 15m44p/15m44r: 关 issue 带 state_reason —— 完结→completed(done)/驳回→not_planned。
    $stateReason = ($kind === 'rejected') ? 'not_planned' : 'completed';
    // 首选专用 /close 路由；若失败（部分新版 OAuth token 该子路由 404/405），
    // 退回 canonical PATCH /issues/{n}（state=closed），这是 GitHub 官方推荐的主路径。
    $r = ghApiRequest('POST', '/repos/' . $repo . '/issues/' . $issueNo . '/close',
            ['state' => 'closed', 'state_reason' => $stateReason], $token);
    if (!$r['ok']) {
        $r2 = ghApiRequest('PATCH', '/repos/' . $repo . '/issues/' . $issueNo,
                ['state' => 'closed', 'state_reason' => $stateReason], $token);
        $via = 'patch';
        $r = $r2;
        if (!$r2['ok']) {
            ghLog('close issue #' . $issueNo . ' FAILED close=' . $r['msg'] . ' patch=' . $r2['msg']);
        } else {
            ghLog('close issue #' . $issueNo . ' ok via=' . $via . ' kind=' . $kind . ' reason=' . $stateReason . ' status=' . $r['status']);
        }
    } else {
        ghLog('close issue #' . $issueNo . ' ok kind=' . $kind . ' reason=' . $stateReason . ' status=' . $r['status']);
    }
    return $r['ok'];
}

/**
 * 15m44s 新功能：按工单动作给对应 GitHub issue 打 label（从 repo 实际 label 列表取，保证名字存在）。
 * $action: 'withdraw'→已撤销 | 'user_reply'→已回复 | 'admin_reply'→处理中
 *          | 'rejected'→已驳回 | 'completed'→已完成
 * 逻辑：拉 /labels 拿 repo 现有 label；命中目标中文名则加；同时把互斥的状态类 label 摘掉
 *   （例如完结时摘掉 已驳回/已撤销/已回复/处理中，避免一个 issue 挂着多个终态）。
 * 非阻塞：失败只 ghLog 不影响主流程。返回 bool（是否成功打上目标 label）。
 */
function ghSyncLabel($ticketId, $action, $token) {
    $cfg = ghGetCfg();
    if (!$cfg['gh_enabled']) return false;
    if ($token === '') { ghLog('label skipped: no token action=' . $action . ' ticket=' . $ticketId); return false; }
    $issueNo = ghTicketIssueNumber($ticketId);
    if ($issueNo === '') { ghLog('label skipped: empty issue action=' . $action); return false; }
    $repo = $cfg['gh_repo'];
    // ★ 15m44s: 目标 label 名从 img.json 的 gh_label_map 读（repo.tag 可配），动作→中文 label 名。
    //   $action: 'withdraw'→撤销 | 'user_reply'→已回复 | 'admin_reply'→处理中
    //           | 'rejected'→驳回 | 'completed'→正常关单
    $map = (isset($cfg['gh_label_map']) && is_array($cfg['gh_label_map'])) ? $cfg['gh_label_map'] : [];
    $actionKeyMap = [
        'create'      => '刚建单',
        'withdraw'    => '撤销',
        'user_reply'  => '已回复',
        'admin_reply' => '已回复',   // ★ 11/27 对齐 img.json：img.json tag 分类无「处理中」，回复=已回复态
        'rejected'    => '驳回',
        'completed'   => '正常关单',
    ];
    $key = isset($actionKeyMap[$action]) ? $actionKeyMap[$action] : '';
    $target = (isset($map[$key]) && $map[$key] !== '') ? $map[$key] : '';
    if ($target === '') {
        // 未配置该动作映射 → 用默认中文 label 名兜底
        $defaultMap = ['刚建单'=>'待处理','撤销'=>'已撤销','已回复'=>'已回复','处理中'=>'已回复','驳回'=>'已驳回','正常关单'=>'已完成'];
        $target = isset($defaultMap[$key]) ? $defaultMap[$key] : '';
    }
    if ($target === '') return false;
    // 状态类 label 白名单（中间态互斥组 + 终态兜底），非状态类（申诉状等）中间态保留
    $stateLabels = ['待处理', '已回复', '已完成', '已驳回', '已撤销'];
    // ★ 15m44w 续4：终态动作（撤销/驳回/完结）= 摘【该 issue 当前挂的全部 label】只留目标标
    //   （用户定调"摘掉其它标"——比旧版只摘 stateLabels 白名单更彻底，自定义标签也摘掉）；
    //   中间态动作（回复/处理中）仍只摘互斥的状态组，保留申诉状等非状态类标签。
    $finalStates = array('withdraw', 'rejected', 'completed');
    $lr = ghApiRequest('GET', '/repos/' . $repo . '/labels', null, $token);
    $existingNames = [];
    if (!empty($lr['ok']) && is_array($lr['data'])) {
        foreach ($lr['data'] as $lb) { if (isset($lb['name'])) $existingNames[] = (string)$lb['name']; }
    }
    if (!in_array($target, $existingNames, true)) {
        ghLog('label skipped: target "' . $target . '" not in repo labels action=' . $action);
        return false;
    }
    // 1) 摘 label（终态=摘该 issue 全部当前 label，中间态=摘互斥状态组）
    $issueNow = ghApiRequest('GET', '/repos/' . $repo . '/issues/' . $issueNo, null, $token);
    if (in_array($action, $finalStates, true)) {
        // 终态：拉该 issue 当前挂的 label 全摘（除了即将贴的目标标，其它一律摘）
        $curLabels = [];
        if (!empty($issueNow['ok']) && is_array($issueNow['data']) && isset($issueNow['data']['labels'])) {
            foreach ($issueNow['data']['labels'] as $cl) {
                // label 可能是对象 {name:...} 或字符串（兼容）
                $nm = (is_array($cl) && isset($cl['name'])) ? (string)$cl['name'] : (string)$cl;
                if ($nm !== '' && $nm !== $target) $curLabels[] = $nm;
            }
        }
        // 兜底：旧逻辑的 stateLabels 白名单也一并纳入（防该 issue 还挂着白名单内状态标）
        foreach ($stateLabels as $sl) {
            if ($sl === $target) continue;
            if (in_array($sl, $curLabels, true) || in_array($sl, $existingNames, true)) {
                if (!in_array($sl, $curLabels, true)) $curLabels[] = $sl;
            }
        }
        foreach (array_values(array_unique($curLabels)) as $cl) {
            ghApiRequest('DELETE', '/repos/' . $repo . '/issues/' . $issueNo . '/labels/' . rawurlencode($cl), null, $token);
        }
        // 2) 加目标 label
        $r = ghApiRequest('POST', '/repos/' . $repo . '/issues/' . $issueNo . '/labels', ['labels' => [$target]], $token);
        if (!$r['ok']) {
            ghLog('label add failed action=' . $action . ' target=' . $target . ': ' . $r['msg']);
        } else {
            ghLog('label ok(final, cleared ' . count($curLabels) . ') action=' . $action . ' target=' . $target . ' issue=' . $issueNo);
        }
        return $r['ok'];
    }
    // ★ 11/27 中间态（回复）标签规则（按 img.json tag 分类）：
    //   有回复 → 摘「待处理」（初始态标）+ 打「已回复」标；目标标已挂则跳过。
    //   【只摘「待处理」这一个初始态标，不摘其它】——避免和 GitHub Action 拉扯（一个删一个加）。
    //   终态（撤销/驳回/完结）仍走上面「摘全部 label」逻辑清场。
    // 1) 摘「待处理」（仅当目标标是回复类时，工单已离开初始态）
    if (in_array($target, ['已回复'], true) && in_array('待处理', $existingNames, true)) {
        ghApiRequest('DELETE', '/repos/' . $repo . '/issues/' . $issueNo . '/labels/' . rawurlencode('待处理'), null, $token);
    }
    // 2) 有目标标就跳过：拉该 issue 当前挂的 label，已含目标标则不重复 POST
    $issueNow2 = ghApiRequest('GET', '/repos/' . $repo . '/issues/' . $issueNo, null, $token);
    $curNames = [];
    if (!empty($issueNow2['ok']) && is_array($issueNow2['data']) && isset($issueNow2['data']['labels'])) {
        foreach ($issueNow2['data']['labels'] as $cl2) {
            $nm2 = (is_array($cl2) && isset($cl2['name'])) ? (string)$cl2['name'] : (string)$cl2;
            if ($nm2 !== '') $curNames[] = $nm2;
        }
    }
    if (in_array($target, $curNames, true)) {
        ghLog('label skip: target "' . $target . '" already on issue action=' . $action . ' issue=' . $issueNo);
        return true;
    }
    // 3) 加目标 label
    $r = ghApiRequest('POST', '/repos/' . $repo . '/issues/' . $issueNo . '/labels', ['labels' => [$target]], $token);
    if (!$r['ok']) {
        ghLog('label add failed action=' . $action . ' target=' . $target . ': ' . $r['msg']);
    } else {
        ghLog('label ok action=' . $action . ' target=' . $target . ' issue=' . $issueNo);
    }
    return $r['ok'];
}

/**
 * 处理 GitHub Webhook 事件（gh_webhook.php 调用）。
 * 只关心 issue 的 评论 / 关闭 / 重新打开；识别 [工单#id] 前缀定位 PHP 工单，回推 web_ticket_replies。
 */
function ghHandleWebhook($payload, $event) {
    $cfg = ghGetCfg();
    if (!is_array($payload) || !isset($payload['issue'])) return false;
    $issue = $payload['issue'];
    $issueNo = isset($issue['number']) ? (int)$issue['number'] : 0;
    if ($issueNo <= 0) return false;

    // 1) 找 PHP 工单（按 gh_issue_number）
    $db = getDB();
    try {
        $st = $db->prepare("SELECT id, status, requester FROM web_tickets WHERE gh_issue_number = :n LIMIT 1");
        $st->bindValue(':n', (string)$issueNo, SQLITE3_TEXT);
        $row = $st->execute()->fetchArray(SQLITE3_ASSOC);
    } catch (\Throwable $e) {
        // 列可能还没建
        ghLog('webhook: no gh_issue_number column yet: ' . $e->getMessage());
        return false;
    }
    if (!$row) {
        // 这个 issue 不是我们 PHP 工单建的（GitHub 侧独立 issue）→ 不处理
        return false;
    }
    $ticketId = (int)$row['id'];
    $status = (string)$row['status'];
    $isClosedTicket = in_array($status, ['completed', 'withdrawn', 'rejected'], true);

    // ★ 15m44w 续5（用户定调）：终态工单【仍允许 GitHub 新评论回推】，只是不再复活工单状态。
    //   旧逻辑终态一律 return false，导致工单撤销/完结/驳回后玩家在 GitHub 再评论，PHP 拉不到。
    //   现改为：终态工单收到 issue_comment → 照常入库为补充回复（status 保持终态不变）；
    //     终态工单收到 issues 关/开事件 → 跳过（已处理过终态，不重复联动）。
    if ($isClosedTicket) {
        if ($event === 'issue_comment') {
            // 落到下方 issue_comment 分支正常回推，但不执行「status='replied'」的复活 UPDATE
        } else {
            // 关闭/重开事件对已终态工单无意义
            if ($event === 'issues' && isset($issue['state']) && $issue['state'] === 'closed') {
                ghLog('issue closed on GH for closed ticket #' . $ticketId);
            }
            return false;
        }
    }

    if ($event === 'issue_comment' && isset($payload['comment']) && is_array($payload['comment'])) {
        $comment = $payload['comment'];
        $text = isset($comment['body']) ? (string)$comment['body'] : '';
        $author = isset($comment['user']['login']) ? (string)$comment['user']['login'] : 'gh_user';
        // ★ 15m44z 修：过滤 action bot 写进 issue 评论的内部标记（定时关单/确认的 PENDING_TS
        //   等隐藏注释 <!-- PENDING_TS:... -->），避免回推到 PHP 工单正文暴露给玩家。
        //   剥掉所有 <!-- ... --> HTML 注释标记（工单正文不含内部标记），并清理残留空行。
        $text = preg_replace('/<!--.*?-->/s', '', $text);
        $text = preg_replace('/^[ 	]+|[ 	]+$/m', '', $text);
        // 剥完注释若正文为空（该评论纯粹是内部标记）→ 不入 PHP，跳过
        if (trim($text) === '') {
            ghLog('skip comment: only internal markers (PENDING_TS etc.) on ticket #' . $ticketId);
            return false;
        }
        // 防循环：带 [工单# 前缀 = PHP 推过去的，跳过
        if (strpos($text, GH_TICKET_PREFIX) === 0) {
            ghLog('skip self-pushed comment on ticket #' . $ticketId);
            return false;
        }
        $now = time();
        try {
            $ins = $db->prepare("INSERT INTO web_ticket_replies (ticket_id, sender, role, message, created_at) VALUES (:tid, :sender, 'admin', :msg, :now)");
            $ins->bindValue(':tid', $ticketId, SQLITE3_INTEGER);
            $ins->bindValue(':sender', 'gh:' . $author, SQLITE3_TEXT); // gh: 前缀=GitHub 侧回推
            $ins->bindValue(':msg', $text, SQLITE3_TEXT);
            $ins->bindValue(':now', $now, SQLITE3_INTEGER);
            $ins->execute();
            // 非终态工单才复活为 replied；终态工单保留原状态（仅记补充回复）
            if (!$isClosedTicket) {
                $upd = $db->prepare("UPDATE web_tickets SET status = 'replied', updated_at = :now WHERE id = :id");
                $upd->bindValue(':now', $now, SQLITE3_INTEGER);
                $upd->bindValue(':id', $ticketId, SQLITE3_INTEGER);
                $upd->execute();
            } else {
                // 终态补充回复：只 bump updated_at 让后台轮询能感知到新内容（status 不动）
                $upd = $db->prepare("UPDATE web_tickets SET updated_at = :now WHERE id = :id");
                $upd->bindValue(':now', $now, SQLITE3_INTEGER);
                $upd->bindValue(':id', $ticketId, SQLITE3_INTEGER);
                $upd->execute();
                ghLog('closed ticket #'.$ticketId.' got GH supplement comment (status kept '.$status.')');
            }
        } catch (\Throwable $e) {
            ghLog('webhook insert reply: ' . $e->getMessage());
            return false;
        }
        return true;
    }

    // issue 关闭事件：GitHub 侧关闭 issue → 按【标签优先、reason 兜底】联动 PHP 状态
    //   ★ 15m44w 续5（用户定调·截图实锤 issue#41）：标签=关单端真实意图，优先级高于 reason。
    //     已撤销标→withdrawn（不论 reason，not_planned 也撤销）；
    //     已驳回标 或 not_planned→rejected；其它 done/无 reason→completed。
    //   任何一端都能操作关单：玩家/管理员在 GitHub 关 issue，PHP 按标签回推对应终态。
    if ($event === 'issues' && isset($issue['state']) && $issue['state'] === 'closed') {
        $reason = isset($issue['state_reason']) ? (string)$issue['state_reason'] : '';
        // 15m44w 续4：done + 已撤销 label → withdrawn
        $issueLabels = [];
        if (isset($issue['labels']) && is_array($issue['labels'])) {
            foreach ($issue['labels'] as $lb) {
                // label 可能是对象 {name:...} 或字符串（webhook payload 通常是对象）
                $nm = (is_array($lb) && isset($lb['name'])) ? (string)$lb['name'] : (string)$lb;
                if ($nm !== '') $issueLabels[] = $nm;
            }
        }
        $isWithdrawLabel = in_array('已撤销', $issueLabels, true);
        $isRejectLabel = in_array('已驳回', $issueLabels, true);
        // ★ 15m44w 续5（用户定调·截图实锤 issue#41）：撤销/驳回【以标签为准】，
        //   优先级高于 reason。玩家在 GitHub 发「确认关单」后 bot 打「已撤销」标 +
        //   closed as not_planned → 本意是撤销，旧逻辑因 not_planned 一律打 rejected，
        //   把撤销单误标成驳回。现改：挂「已撤销」→withdrawn；否则挂「已驳回」/not_planned→rejected；
        //   否则 done/无 reason→completed。任何一端都能操作关单，标签=该端真实意图。
        if ($isWithdrawLabel) {
            $phpStatus = 'withdrawn';
        } elseif ($isRejectLabel || $reason === 'not_planned') {
            $phpStatus = 'rejected';
        } else {
            $phpStatus = 'completed';
        }
        $now = time();
        // 关单提示：按最终 PHP 状态 + 触发标签措辞，让管理员后台一眼看懂联动结果
        if ($phpStatus === 'withdrawn') {
            $closeMsg = '↩️ GitHub issue #' . $issueNo . ' 已关闭，标签「已撤销」→ 工单标记为已撤销';
        } elseif ($phpStatus === 'rejected') {
            $closeMsg = '🔒 GitHub issue #' . $issueNo . ' 已关闭（' . ($isRejectLabel ? '标签「已驳回」' : 'not planned') . '）→ 工单标记为已驳回';
        } else {
            $closeMsg = '✅ GitHub issue #' . $issueNo . ' 已关闭（done）→ 工单标记为已完结';
        }
        try {
            $ins = $db->prepare("INSERT INTO web_ticket_replies (ticket_id, sender, role, message, created_at) VALUES (:tid, 'gh:issue', 'admin', :msg, :now)");
            $ins->bindValue(':tid', $ticketId, SQLITE3_INTEGER);
            $ins->bindValue(':msg', $closeMsg, SQLITE3_TEXT);
            $ins->bindValue(':now', $now, SQLITE3_INTEGER);
            $ins->execute();
            $upd = $db->prepare("UPDATE web_tickets SET status = :status, updated_at = :now WHERE id = :id");
            $upd->bindValue(':status', $phpStatus, SQLITE3_TEXT);
            $upd->bindValue(':now', $now, SQLITE3_INTEGER);
            $upd->bindValue(':id', $ticketId, SQLITE3_INTEGER);
            $upd->execute();
            ghLog('webhook issue#'. $issueNo . ' closed reason=' . $reason . ' → php status=' . $phpStatus . ' ticket=' . $ticketId);
        } catch (\Throwable $e) {
            ghLog('webhook close issue: ' . $e->getMessage());
            return false;
        }
        return true;
    }

    return false;
}


/**
 * ★ 15m44w: 把工单附件图推到 GitHub 图片仓（imgrepo = issueimg），拿 raw 链接。
 * 用户定调：GitHub 模式本就是为省服务器内存，附件不走图床 API，改成 git 推图仓。
 *   - 运行时先检测 git 环境：有 git → 走 git commit+push（账号/key 用【img.json 的 PAT】拼认证 URL）；
 *     无 git → 走 GitHub Contents API（token 也从 img.json 读）。
 *   - 文件路径：{玩家名}/{工单号}_{YYYYMMDD}_{工单标题}/{原文件名}（每玩家一个文件夹）
 *   - raw 链接：raw.githubusercontent.com/{owner}/{repo}/{branch}/{path}
 * 失败返回 ['ok'=>false,'msg'=>..]，调用方回退 @gh: 占位。
 */

/** 服务端是否装了 git（git --version 能跑） */
function ghGitAvailable() {
    static $cached = null;
    if ($cached !== null) return $cached;
    $cached = false;
    if (function_exists('exec')) {
        $o = []; $ret = 0;
        @exec('git --version 2>NUL', $o, $ret);   // Windows: 2>NUL 吞错误
        if ($ret !== 0) @exec('git --version 2>/dev/null', $o, $ret);  // Linux
        $cached = ($ret === 0 && !empty($o));
    }
    return $cached;
}

function ghImgRepoPush($player, $ticketId, $title, $tmpPath, $origName) {
    $cfg = ghGetCfg();
    $full = isset($cfg['imgrepo_full']) ? $cfg['imgrepo_full'] : '';
    $owner = isset($cfg['imgrepo_owner']) ? $cfg['imgrepo_owner'] : '';
    $branch = (isset($cfg['imgrepo_branch']) && $cfg['imgrepo_branch'] !== '') ? $cfg['imgrepo_branch'] : 'main';
    $token = isset($cfg['imgrepo_token']) ? $cfg['imgrepo_token'] : '';   // ★ 15m44w：账号/key 走 img.json（真值在 .workbuddy，不进 git）
    // ★ 15m44z 续：imgrepo token 为空 → 回退用 GitHub App installation token（App 须装到 imgrepo 仓）
    //   玩家 token 401 失效时（切匿名模式≠放弃授权，但 token 可能过期），imgrepo 附件推送也能走 App 通道。
    if ($token === '' && function_exists('ghAppInstallationToken')) {
        $token = ghAppInstallationToken();
        if ($token !== '') {
            ghLog('imgrepo: fallback to App installation token for imgrepo push');
        }
    }
    if ($full === '' || strpos($full, '/') === false) {
        return ['ok' => false, 'url' => '', 'path' => '', 'msg' => 'imgrepo 仓库地址未配置（img.json repo.imgrepo.仓库地址）'];
    }
    if ($owner === '') $owner = explode('/', $full)[0];

    // 仓内相对路径（★ 15m44w 续3 用户定调：{仓库名}/{user}/{工单号}_{日期}/{标题}/{原文件名}）
    //   工单多了靠「工单号_日期 + 标题」两层分辨（标题单独一层，不再并进 number_time）
    $safeTitle = preg_replace('/[^A-Za-z0-9_\x{4E00}-\x{9FFF}]/u', '_', mb_substr($title, 0, 30));
    if ($safeTitle === '') $safeTitle = 'untitled';
    $safePlayer = preg_replace('/[^A-Za-z0-9_]/', '_', $player);
    // 原文件名也清洗（防上传图名含空格/特殊字符；保留 .png/.jpg 等扩展名与中文）
    $safeOrig = preg_replace('/[^A-Za-z0-9_.\x{4E00}-\x{9FFF}]/u', '_', $origName);
    if (strpos($safeOrig, '.') === false) $safeOrig = $safeOrig . '.png';  // 兜底扩展名
    $relPath = $safePlayer . '/' . ((int)$ticketId) . '_' . date('Ymd') . '/' . $safeTitle . '/' . $safeOrig;
    // ★ raw URL 中文/特殊字符必须 percent-encode（每段编码保留 / 分隔），
    //   否则 GitHub 渲染 issue body 里的 ![](url) 图片会因未编码中文 raw URL 加载失败
    $rawUrl = 'https://raw.githubusercontent.com/' . $full . '/' . $branch . '/'
        . implode('/', array_map('rawurlencode', explode('/', $relPath)));

    // ===== 分支1：有 git 环境 → git commit + push（账号/key 用 img.json 的 PAT 拼认证 URL）=====
    if (ghGitAvailable()) {
        $commitMsg = 'ticket#' . $ticketId . ': ' . mb_substr($title, 0, 40);
        $r = ghImgRepoPushViaGit($full, $owner, $branch, $relPath, $tmpPath, $token, $commitMsg);
        if (!empty($r['ok'])) {
            ghLog('imgrepo push(via git) ok ticket=' . $ticketId . ' path=' . $relPath);
            return ['ok' => true, 'url' => $rawUrl, 'path' => $relPath, 'msg' => 'ok'];
        }
        // git 失败 → 记日志，落 Contents API 兜底（git 可能没配全局 credential）
        ghLog('imgrepo git push failed ticket=' . $ticketId . ': ' . $r['msg'] . ' → fallback Contents API');
    }

    // ===== 分支2：无 git（或 git 失败）→ GitHub Contents API（token 来自 img.json）=====
    if ($token === '') {
        return ['ok' => false, 'url' => '', 'path' => '', 'msg' => 'img.json repo.imgrepo 的 key/登录密码 未配置（git 与 Contents API 都需要 PAT）'];
    }
    $r2 = ghImgRepoPushViaContents($full, $branch, $relPath, $tmpPath, $token, 'ticket#' . $ticketId . ': ' . mb_substr($title, 0, 40));
    if (!empty($r2['ok'])) {
        ghLog('imgrepo push(via Contents API) ok ticket=' . $ticketId . ' path=' . $relPath);
        return ['ok' => true, 'url' => $rawUrl, 'path' => $relPath, 'msg' => 'ok'];
    }
    ghLog('imgrepo contents api failed ticket=' . $ticketId . ': ' . $r2['msg']);
    return ['ok' => false, 'url' => '', 'path' => '', 'msg' => $r2['msg']];
}

/** git 方式推图（★ 15m44w：账号/key 走 img.json 的 PAT，拼进认证 URL，不依赖服务端全局 git 缓存）
 *  ★ 15m44w 续：服务端 PHP disable_functions 禁了 proc_open/popen，但 exec/shell_exec 可用
 *   → runGit 从 proc_open 改 shell_exec（PAT 直接拼认证 URL，不靠 env 注入 GIT_CONFIG）。
 *   shell_exec 用 2>&1 合流 stderr，末尾 echo 退出码判成功。 */
function ghImgRepoPushViaGit($full, $owner, $branch, $relPath, $tmpPath, $token, $commitMsg) {
    $workRoot = __DIR__ . '/db/gh_imgrepo_work';
    if (!is_dir($workRoot)) @mkdir($workRoot, 0755, true);
    $repoDir = $workRoot . '/' . preg_replace('/[^A-Za-z0-9_.-]/', '_', $full);
    // ★ shell_exec 跑 git：PAT 拼认证 URL，命令 2>&1 合流 + 末尾 echo 退出码判成功
    //   参数转义：非 [A-Za-z0-9_. /=:@-] 字符或含空格/中文 → 单引号包（shell 内 ' 转义为 '\'）
    $q = function($a) {
        if ($a === '' || preg_match('/[^\x20-\x7E]/', $a) || strpos($a, ' ') !== false) {
            return "'" . str_replace("'", "'\\''", $a) . "'";
        }
        return $a;
    };
    $runGit = function($args, $cwd, $q, $timeout = 60) {
        // ★ 15m44w 续4 修：$args[0] 是 git 子命令(clone/add/commit/push...), 必须加 `git` 可执行名前缀,
        //   旧版漏了导致 shell 直接跑 `clone` → "sh: line 1: clone: command not found"。
        $cmd = 'git ' . implode(' ', array_map($q, $args));
        // 2>&1 合流 stderr；GIT_TERMINAL_PROMPT=0 禁交互（避免卡死）；echo 退出码
        $fullCmd = 'cd ' . $q($cwd) . ' && GIT_TERMINAL_PROMPT=0 ' . $cmd . ' 2>&1; echo __EXIT__$?';
        $out = @shell_exec($fullCmd);
        $out = (string)$out;
        if (substr_count($out, '__EXIT__') === 0) {
            return ['ok' => false, 'msg' => 'shell_exec 不可用/未返回（可能仍被禁）: ' . mb_substr($out, 0, 120)];
        }
        $exitStr = substr($out, strrpos($out, '__EXIT__'));
        preg_match('/__EXIT__(\d+)/', $exitStr, $mm);
        $code = isset($mm[1]) ? (int)$mm[1] : 1;
        $msg = trim(str_replace('__EXIT__' . $mm[1], '', $out));
        return ['ok' => ($code === 0), 'msg' => $msg];
    };

    // ★ 15m44z 续修：URL 格式 bug —— $full 已是 owner/repo（含斜杠），不能再拼 $owner: 前缀
    //   旧版拼出 https://owner:token@github.com/owner/repo.git（owner 重复）→ 404
    //   正确：https://x-access-token:{token}@github.com/owner/repo.git（x-access-token 是 GitHub 认证用户名）
    if ($token !== '') {
        $cloneUrl = 'https://x-access-token:' . $token . '@github.com/' . $full . '.git';
    } else {
        $cloneUrl = 'https://github.com/' . $full . '.git';
    }
    try {
        // 1) 本地仓（首次 clone，已有则 fetch）
        if (is_dir($repoDir . '/.git')) {
            $runGit(['fetch', '--all'], $repoDir, 60, $q);
            $runGit(['checkout', '-B', $branch, 'origin/' . $branch], $repoDir, 30, $q);
        } else {
            @mkdir(dirname($repoDir), 0755, true);
            $r = $runGit(['clone', '--depth', '1', '--branch', $branch, '--single-branch', $cloneUrl, $repoDir], $workRoot, $q, 120);
            if (!$r['ok']) return ['ok' => false, 'msg' => 'clone 失败: ' . mb_substr($r['msg'], 0, 160)];
            $runGit(['config', 'user.name', 'caoyuan-ticket-bot'], $repoDir, 10, $q);
            $runGit(['config', 'user.email', 'bot@caoyuan.local'], $repoDir, 10, $q);
        }
        // 2) 写文件到仓内
        $target = $repoDir . '/' . $relPath;
        @mkdir(dirname($target), 0755, true);
        if (!@copy($tmpPath, $target)) return ['ok' => false, 'msg' => '写仓内文件失败'];
        // 3) add + commit + push（认证走 img.json PAT：clone URL 已带 owner:token，push 复用 origin）
        $runGit(['add', '--', $relPath], $repoDir, 30, $q);
        $commit = $runGit(['commit', '-m', $commitMsg, '--allow-empty'], $repoDir, 30, $q);
        $rp = $runGit(['push', 'origin', 'HEAD:refs/heads/' . $branch], $repoDir, 90, $q);
        if (!$rp['ok']) {
            @unlink($target);
            return ['ok' => false, 'msg' => 'push 失败: ' . mb_substr($rp['msg'], 0, 200)];
        }
        return ['ok' => true, 'msg' => 'ok'];
    } catch (\Throwable $e) {
        return ['ok' => false, 'msg' => 'git 异常: ' . $e->getMessage()];
    }
}

/** GitHub Contents API 方式推图（免 git 二进制；token 当 Authorization: Bearer） */
function ghImgRepoPushViaContents($full, $branch, $relPath, $tmpPath, $token, $commitMsg) {
    if (!is_file($tmpPath)) return ['ok' => false, 'msg' => '临时文件不存在'];
    $content = @file_get_contents($tmpPath);
    if ($content === false) return ['ok' => false, 'msg' => '读临时文件失败'];
    $encoded = base64_encode($content);
    // 路径 URL 编码（每段单独编码，保留 /）
    $encPath = implode('/', array_map('rawurlencode', explode('/', $relPath)));
    $apiPath = '/repos/' . $full . '/contents/' . $encPath;
    // 同名文件已存在？GET 拿 sha（Contents API 更新需带 sha）
    $chk = ghApiRequest('GET', $apiPath, null, $token);
    $payload = [
        'message' => $commitMsg,
        'content' => $encoded,
        'branch'  => $branch,
    ];
    if (!empty($chk['ok']) && is_array($chk['data']) && isset($chk['data']['sha'])) {
        $payload['sha'] = $chk['data']['sha'];
    }
    $r = ghApiRequest('PUT', $apiPath, $payload, $token);
    if (!$r['ok']) return ['ok' => false, 'msg' => $r['msg']];
    return ['ok' => true, 'msg' => 'ok'];
}

/** 写诊断日志（1 天自动清理） */
function ghLog($msg) {
    try {
        // ★ 15m44v 修：日志写 __DIR__（= /plugin，gh_api.php 所在目录），与 ticket_debug.log 同目录。
        //   旧版用 dirname(__DIR__)：gh_api.php 在 /plugin/gh_api.php，__DIR__=/plugin，
        //   dirname('/') 得到网站根 /，日志被写到网站根而非 /plugin → 用户/我去 /plugin 找
        //   永远 NOT FOUND（关键谜团根因）。改 __DIR__ 后落 /plugin/gh_sync.log。
        $dir = __DIR__;
        $file = $dir . '/gh_sync.log';
        $cut = time() - 86400;
        if (is_dir($dir)) {
            foreach (glob($dir . '/gh_sync_*.log') as $old) {
                if (file_exists($old) && filemtime($old) < $cut) @unlink($old);
            }
        }
        @file_put_contents($file, '[' . date('Y-m-d H:i:s') . '] ' . $msg . "\n", FILE_APPEND | LOCK_EX);
    } catch (\Throwable $e) { /* 日志失败不影响主流程 */ }
}

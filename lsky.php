<?php
/**
 * 兰空图床（Lsky Pro）API 客户端 —— 工单图片上传专用
 *
 * 接口规格（图床官方 API 文档，站点 https://img.ypshidifu.cn/api/v1/）：
 *   POST /tokens  body {email,password}          -> {status, data:{token, expires_at}}
 *   POST /upload  multipart: file(+strategy_id)
 *                 Header: Authorization: Bearer <token>
 *                 -> {status, data:{key,links:{url,html,markdown,...},thumbnail_url,...}}
 *
 * 设计要点：
 *   - 凭据在 lsky_keys.php（仓库只有空模板，部署脚本永不上传）；
 *   - token 有有效期 -> 文件缓存 + 提前 60 秒自动续签 + 上传遇 401 自动强刷重签重试 1 次；
 *   - 本文件不含任何敏感值，可入库、可批量部署。
 *
 * ★ 依赖 core.php 的 error()/success()（本文件只被 api/ticket.php 引入，core 必然已加载）。
 */

// 图床前缀白名单：写库前校验图片 URL 只能来自自家图床（防存任意 URL）。
// 15m44 改为动态：优先读 img.json 的 baseurl 生成前缀，未配置时兜底旧值。
//   normalizeTicketImages / ticketImageUpload 都调 ticketImageAllowedPrefix()。
if (!defined('LSKY_ALLOWED_HOST_PREFIX')) {
    define('LSKY_ALLOWED_HOST_PREFIX', 'https://img.ypshidifu.cn/');
}

/**
 * 读 img.json 的 EasyImages2.0 配置（baseurl + key + 模式.type）。
 * 返回 ['type'=>''|'GitHub', 'baseurl'=>..., 'key'=>..., 'easy'=>bool]。
 *   - type 留空 或 未填 GitHub → 走 EasyImages2.0（图床）
 *   - type = GitHub → 走 GitHub issue（本期不实现，返回 easy=false）
 * 文件缺失/解析失败 → 全空（调用方按"未配置"兜底 LSKY_ALLOWED_HOST_PREFIX）。
 */
/**
 * 加载 img.json（15m44j 改读新格式 + 每次调用重新读文件=懒重载, 不缓存）。
 *
 * 新格式（用户 2026-11-24 定调）：
 *   api.baseurl / api.key       — EasyImages2.0 图床地址+密钥
 *   图像/附件支持.附件支持      — 总开关（false 时整段禁用图片上传）
 *   图像/附件支持.最大图片数量  — 单工单最多几张（默认 3）
 *   图像/附件支持.最大大小      — 单张大小上限, 单位 MB（默认 2）
 *   图像/附件支持.后缀格式      — 允许的后缀数组（默认 ["jpg","jpeg","png"]）
 *   模式.type                   — 留空=图床, GitHub=issue
 *   repo.url / Client ID / Client secrets — GitHub OAuth App（issue 集成）
 *   webhook_secret              — GitHub Webhook 签名密钥（X-Hub-Signature-256）
 *
 * 返回结构（统一）：
 *   ['type','baseurl','key','easy',
 *    'attach_enabled','max_images','max_size_mb','allowed_exts',
 *    'gh_enabled','gh_repo','gh_client_id','gh_client_secret','gh_webhook_secret']
 * 文件缺失/解析失败 → 全默认值（调用方按"未配置"兜底）。
 */
/**
 * 宽松数字解析：img.json 是给人手改的配置，同一个数字可能写成各种形式。
 *   5 / "5" / "５"           → 阿拉伯数字（含全角）
 *   "one" ... "twenty"      → 英文数字词
 *   "五" / "十五" / "壹" / "贰拾" → 中文小写/大写数字（支持 十/百/千 组合）
 *   "VI" / "iv" / "XX"      → 罗马数字
 * 解析不出来返回 null（调用方用默认值兜底）。
 */
function imgParseLooseNumber($raw) {
    if (is_int($raw)) return $raw;
    if (is_float($raw)) return (int)$raw;
    if (is_bool($raw) || $raw === null || is_array($raw)) return null;
    $s = trim((string)$raw);
    if ($s === '') return null;

    // ① 阿拉伯数字：全角转半角后交给 is_numeric
    $s = strtr($s, array('０' => '0', '１' => '1', '２' => '2', '３' => '3', '４' => '4',
                         '５' => '5', '６' => '6', '７' => '7', '８' => '8', '９' => '9'));
    if (is_numeric($s)) return (int)$s;

    $t = preg_replace('/[\s\-_]+/u', '', $s);
    if ($t === '') return null;
    $low = function_exists('mb_strtolower') ? mb_strtolower($t, 'UTF-8') : strtolower($t);

    // ② 英文数字词
    static $enWords = array(
        'zero' => 0, 'one' => 1, 'two' => 2, 'three' => 3, 'four' => 4, 'five' => 5,
        'six' => 6, 'seven' => 7, 'eight' => 8, 'nine' => 9, 'ten' => 10,
        'eleven' => 11, 'twelve' => 12, 'thirteen' => 13, 'fourteen' => 14, 'fifteen' => 15,
        'sixteen' => 16, 'seventeen' => 17, 'eighteen' => 18, 'nineteen' => 19, 'twenty' => 20,
    );
    if (isset($enWords[$low])) return $enWords[$low];

    // ③ 中文数字（小写 + 大写，支持「十五」「贰拾」这种带单位的组合）
    $cnDigits = array('零' => 0, '〇' => 0, '一' => 1, '壹' => 1, '二' => 2, '两' => 2, '贰' => 2,
                      '三' => 3, '叁' => 3, '四' => 4, '肆' => 4, '五' => 5, '伍' => 5,
                      '六' => 6, '陆' => 6, '七' => 7, '柒' => 7, '八' => 8, '捌' => 8, '九' => 9, '玖' => 9);
    $cnUnits = array('十' => 10, '拾' => 10, '百' => 100, '佰' => 100, '千' => 1000, '仟' => 1000);
    $chars = preg_split('//u', $t, -1, PREG_SPLIT_NO_EMPTY);
    if ($chars) {
        $total = 0;
        $cur = 0;
        $hit = false;
        $ok = true;
        foreach ($chars as $ch) {
            if (isset($cnDigits[$ch])) {
                $cur = $cnDigits[$ch];
                $hit = true;
            } elseif (isset($cnUnits[$ch])) {
                if ($cur === 0) $cur = 1;          // 「十五」= 15
                $total += $cur * $cnUnits[$ch];
                $cur = 0;
                $hit = true;
            } else {
                $ok = false;
                break;
            }
        }
        if ($ok && $hit) return $total + $cur;
    }

    // ④ 罗马数字（右邻比自己大就减，否则加：IV=4、VI=6）
    $rom = strtoupper($t);
    if ($rom !== '' && preg_match('/^[IVXLCDM]+$/', $rom)) {
        $map = array('I' => 1, 'V' => 5, 'X' => 10, 'L' => 50, 'C' => 100, 'D' => 500, 'M' => 1000);
        $total = 0;
        $n = strlen($rom);
        for ($i = 0; $i < $n; $i++) {
            $v = $map[$rom[$i]];
            $next = ($i + 1 < $n) ? $map[$rom[$i + 1]] : 0;
            $total += ($v < $next) ? -$v : $v;
        }
        if ($total > 0) return $total;
    }
    return null;
}

function loadImgJson() {
    // 默认值（文件缺失/解析失败时用）
    $cfg = [
        'type' => '',
        'baseurl' => '',
        'key' => '',
        'easy' => false,
        'attach_enabled' => true,
        'max_images' => 3,
        'max_size_mb' => 2,
        'allowed_exts' => ['jpg', 'jpeg', 'png'],
        // ★ 15m44y：server 段（管理员后台回复 GitHub 时动态拼正文的两变量），缺省空串
        'server_name' => '',
        'admin_name' => '',
        // GitHub issue 集成（15m44l 第二批）
        'gh_enabled' => false,
        'gh_repo' => '',          // "ypsdf1/caoyuanwiki"
        'gh_client_id' => '',
        'gh_client_secret' => '',
        'gh_webhook_secret' => '',
        // ★ oauth.md 兜底（第三方登录凭证）：img.json 炸开/占位时用 oauth.md 的真值。
        //   gitee 的 client 凭证（gitee_oauth.php 用）
        'gi_client_id' => '',
        'gi_client_secret' => '',
        // ★ oauth 顶层键（用户 2026-12-04 定调：所有 oauth 凭证移入顶层 oauth 键）
        //   discord 的 client 凭证（discord_oauth.php 用）
        'disc_client_id' => '',
        'disc_client_secret' => '',
        //   gitlab 的 client 凭证（gitlab_oauth.php 用）
        'gl_client_id' => '',
        'gl_client_secret' => '',
        // 15m44s: GitHub issue label（tag）映射，动作→label 名（可在 img.json repo.tag 配置）
        'gh_label_map' => [
            '正常关单' => '已完成',
            '驳回' => '已驳回',
            '已回复' => '已回复',
            '撤销' => '已撤销',
            '处理中' => '处理中',
        ],
        // ★ 15m44w: GitHub 图片仓（imgrepo）配置——附件走 git 推图仓拿 raw URL，省服务器内存
        //   （用户定调：GitHub 模式本就是为省内存才做的，附件不走图床 API 而走 git 推仓）
        'imgrepo_mode'   => 'gh',      // 'gh'=git仓模式 | 'img'=图床模式（归一化后）
        'imgrepo_owner'  => '',        // 用户名（owner）
        'imgrepo_full'   => '',        // owner/repo（从仓库地址提取）
        'imgrepo_branch' => 'main',   // 分支
        'imgrepo_token'  => '',        // key/登录密码（当 PAT 用）
        // 玩家皮肤托管：每个玩家最多几张（img.json 顶层「玩家皮肤上限」，留空/非法用默认 10）
        'skin_max'       => 10,
        // 会员档位：组名/显示名 => 该档皮肤上限（「玩家皮肤上限.会员」，留空=跟随全局）
        'skin_tiers'     => array(),
    ];
    $file = __DIR__ . '/img.json';
    if (!is_readable($file)) return $cfg;
    $j = json_decode((string)@file_get_contents($file), true);
    if (!is_array($j)) return $cfg;

    // 模式.type
    // ★ 15m44u 归一化：gh / GH / GitHub / github（含 github-issue 等变体）一律算 GitHub。
    //   判定：去掉首尾空格 + 小写后，等于 'github' 或以 'github' 开头，或本身就是 'gh'。
    $typeRaw = isset($j['模式']['type']) ? trim((string)$j['模式']['type']) : '';
    $typeNorm = strtolower($typeRaw);
    $typeNorm = str_replace([' ', '-', '_'], '', $typeNorm);   // github-issue / github_issue → githubissue
    $cfg['type'] = $typeRaw;
    $isGhType = ($typeNorm === 'gh' || $typeNorm === 'github' || strpos($typeNorm, 'github') === 0);

    // api.baseurl / api.key（图床凭据）——代码跟着配置文件走，三种历史写法全认：
    //   「图床api」= 仓库模板里的正式键名；「api」= 已部署配置（生产 img.json）用的短键；
    //   顶层 baseurl/key = 最老的格式。逐键取第一个非空值，缺哪个键也不影响另一个。
    $pickApi = function ($k) use ($j) {
        foreach (array('图床api', 'api') as $sec) {
            if (isset($j[$sec]) && is_array($j[$sec]) && isset($j[$sec][$k]) && trim((string)$j[$sec][$k]) !== '') {
                return trim((string)$j[$sec][$k]);
            }
        }
        return isset($j[$k]) ? trim((string)$j[$k]) : '';
    };
    $cfg['baseurl'] = $pickApi('baseurl');
    $cfg['key'] = $pickApi('key');

    // 玩家皮肤上限（顶层键）：配置文件说了算，数字支持阿拉伯/英文/中文大小写/罗马写法。
    //   两种结构都认： "玩家皮肤上限": 5  或  "玩家皮肤上限": {"max": "五", "会员": {"小会员": "二十"}}
    //   max 留空/解析不出/<=0 时用默认值；会员档位留空/非法则跳过（=该档跟随全局）。
    $skinSection = isset($j['玩家皮肤上限']) ? $j['玩家皮肤上限'] : null;
    $skinMaxRaw = $skinSection;
    if (is_array($skinSection)) {
        $skinMaxRaw = isset($skinSection['max']) ? $skinSection['max'] : null;
        $tiersRaw = isset($skinSection['会员']) ? $skinSection['会员'] : null;
        if (is_array($tiersRaw)) {
            foreach ($tiersRaw as $tierName => $tierVal) {
                $tierName = trim((string)$tierName);
                $tierNum = imgParseLooseNumber($tierVal);
                if ($tierName !== '' && $tierNum !== null && $tierNum > 0) {
                    $cfg['skin_tiers'][$tierName] = $tierNum;
                }
            }
        }
    }
    $skinMaxNum = imgParseLooseNumber($skinMaxRaw);
    if ($skinMaxNum !== null && $skinMaxNum > 0) {
        $cfg['skin_max'] = $skinMaxNum;
    }

    // ★ 15m44y：server 段（顶层）—— 管理员后台回复同步 GitHub 时动态拼凑正文的两个变量。
    //   读 img.json.server.servername / adminname。缺省兜底空串（拼凑时按有无占位）。
    $server = $j['server'] ?? null;
    if (is_array($server)) {
        $cfg['server_name'] = trim((string)($server['servername'] ?? ''));
        $cfg['admin_name'] = trim((string)($server['adminname'] ?? ''));
    } else {
        $cfg['server_name'] = '';
        $cfg['admin_name'] = '';
    }

    // 图像/附件支持 嵌套对象（新格式）；兼容旧格式：顶层布尔
    $attach = $j['图像/附件支持'] ?? null;
    if (is_array($attach)) {
        $cfg['attach_enabled'] = !empty($attach['附件支持']);
        $cfg['max_images'] = isset($attach['最大图片数量']) && is_numeric($attach['最大图片数量']) ? (int)$attach['最大图片数量'] : 3;
        $cfg['max_size_mb'] = isset($attach['最大大小']) && is_numeric($attach['最大大小']) ? (int)$attach['最大大小'] : 2;
        if (isset($attach['后缀格式']) && is_array($attach['后缀格式'])) {
            $cfg['allowed_exts'] = array_map(function($e) { return strtolower(trim((string)$e)); }, $attach['后缀格式']);
        }
    } elseif (is_bool($attach)) {
        // 旧格式：顶层布尔（true/false）
        $cfg['attach_enabled'] = $attach;
    }

    // easy = 走 EasyImages2.0 图床。★ 互斥二选一（用户 2026-11-25 定调）：
    //   - type 留空 → 内置工单 + 附件走图床（easy=true）
    //   - type=GitHub → 附件全走 GitHub issue，图床关闭（easy=false）
    //   两者不并存：选 GitHub 后图床彻底不碰，附件由 ghSyncCreate/ghSyncReply 塞进 issue body。
    //   ★ 15m44u: 用归一化 $isGhType 判断（gh/GH/GitHub/github 全算），不硬比 'GitHub'。
    $cfg['easy'] = (!$isGhType && $cfg['baseurl'] !== '' && $cfg['key'] !== '' && $cfg['attach_enabled']);

    // GitHub issue 集成（15m44m 修正）：
    //   webhook_secret 挪进 repo 段（用户明令：仓库 img.json 模板里 webhook_secret 塞进 repo 值，
    //   顶层不再放敏感值）。优先读 repo.webhook_secret，兜底读顶层 webhook_secret（兼容旧生产文件）。
    if (isset($j['repo']) && is_array($j['repo'])) {
        $url = isset($j['repo']['url']) ? trim((string)$j['repo']['url']) : '';
        // 从 https://github.com/ypsdf1/caoyuanwiki 提取 owner/name（去掉协议+域名+尾斜杠）
        $repoPath = $url;
        $repoPath = preg_replace('#^https?://#i', '', $repoPath);
        $repoPath = preg_replace('#^github\.com/#i', '', $repoPath);
        $repoPath = trim($repoPath, '/');
        $cfg['gh_repo'] = ($repoPath !== '' && strpos($repoPath, '/') !== false) ? $repoPath : '';
        // ★ 2026-12-04：GitHub OAuth 凭证优先读顶层 oauth.github（新格式），兜底 repo.Client ID（旧格式兼容）
        $oauthGh = isset($j['oauth']['github']) && is_array($j['oauth']['github']) ? $j['oauth']['github'] : null;
        if ($oauthGh !== null) {
            $cfg['gh_client_id'] = isset($oauthGh['Client ID']) ? trim((string)$oauthGh['Client ID']) : '';
            $cfg['gh_client_secret'] = isset($oauthGh['Client secrets']) ? trim((string)$oauthGh['Client secrets']) : '';
        } else {
            $cfg['gh_client_id'] = isset($j['repo']['Client ID']) ? trim((string)$j['repo']['Client ID']) : '';
            $cfg['gh_client_secret'] = isset($j['repo']['Client secrets']) ? trim((string)$j['repo']['Client secrets']) : '';
        }
        // ★ 2026-12-04：从顶层 oauth 键读取 gitee/discord/gitlab 凭证（新格式统一入口）
        $oauthTop = isset($j['oauth']) && is_array($j['oauth']) ? $j['oauth'] : null;
        if ($oauthTop !== null) {
            // gitee
            $oauthGitee = isset($oauthTop['gitee']) && is_array($oauthTop['gitee']) ? $oauthTop['gitee'] : null;
            if ($oauthGitee !== null) {
                $cfg['gi_client_id'] = isset($oauthGitee['Client ID']) ? trim((string)$oauthGitee['Client ID']) : '';
                $cfg['gi_client_secret'] = isset($oauthGitee['Client Secret']) ? trim((string)$oauthGitee['Client Secret']) : '';
            }
            // discord
            $oauthDisc = isset($oauthTop['discord']) && is_array($oauthTop['discord']) ? $oauthTop['discord'] : null;
            if ($oauthDisc !== null) {
                $cfg['disc_client_id'] = isset($oauthDisc['客户端ID']) ? trim((string)$oauthDisc['客户端ID']) : '';
                $cfg['disc_client_secret'] = isset($oauthDisc['客户端密钥']) ? trim((string)$oauthDisc['客户端密钥']) : '';
            }
            // gitlab
            $oauthGl = isset($oauthTop['gitlab']) && is_array($oauthTop['gitlab']) ? $oauthTop['gitlab'] : null;
            if ($oauthGl !== null) {
                $cfg['gl_client_id'] = isset($oauthGl['应用id']) ? trim((string)$oauthGl['应用id']) : '';
                $cfg['gl_client_secret'] = isset($oauthGl['应用密码']) ? trim((string)$oauthGl['应用密码']) : '';
            }
        }
        if (isset($j['repo']['webhook_secret'])) {
            $cfg['gh_webhook_secret'] = trim((string)$j['repo']['webhook_secret']);
        }
        // 15m44s: 读 repo.tag（动作→label 名 映射），中文键值。有则覆盖默认。
        if (isset($j['repo']['tag']) && is_array($j['repo']['tag'])) {
            foreach ($j['repo']['tag'] as $k => $v) {
                $k = trim((string)$k);
                if ($k !== '') $cfg['gh_label_map'][$k] = trim((string)$v);
            }
        }
        // ★ 15m44w: 读 repo.imgrepo（GitHub 图片仓）—— 附件走 git 推图仓拿 raw URL，省服务器内存。
        //   归一化判断 模式 字段：true / gh / GH / GitHub / github / GitHub-issue（不区分大小写）
        //     → git仓模式（imgrepo_mode='gh'）；false / img / 图床 / tuchuang → 图床模式（'img'）。
        if (isset($j['repo']['imgrepo']) && is_array($j['repo']['imgrepo'])) {
            $ir = $j['repo']['imgrepo'];
            $modeRaw = $ir['模式'] ?? null;
            // 归一化：布尔 true→'gh'，false→'img'；字符串去空格/小写/去 -_[]，
            //   含 github/gh 或等于 gh 算 git仓；含 img/图床/tuchuang/lan/lsky 算图床；缺省按 true 处理
            $modeNorm = '';
            if (is_bool($modeRaw)) {
                $modeNorm = $modeRaw ? 'gh' : 'img';
            } else {
                $modeNorm = strtolower(trim((string)$modeRaw));
                $modeNorm = str_replace([' ', '-', '_', '[', ']'], '', $modeNorm);
            }
            if ($modeNorm === 'gh' || $modeNorm === 'github' || strpos($modeNorm, 'github') === 0 || $modeNorm === 'true') {
                $cfg['imgrepo_mode'] = 'gh';
            } elseif ($modeNorm === 'img' || $modeNorm === '图床' || $modeNorm === 'tuchuang' || $modeNorm === 'lan' || $modeNorm === 'lsky' || $modeNorm === 'false' || $modeNorm === '') {
                $cfg['imgrepo_mode'] = 'img';
            } else {
                // 未知值按 git仓模式（用户填 GitHub 变体多）
                $cfg['imgrepo_mode'] = 'gh';
            }
            $cfg['imgrepo_owner'] = trim((string)($ir['用户名'] ?? ''));
            $cfg['imgrepo_token'] = trim((string)($ir['key/登录密码'] ?? ''));
            $cfg['imgrepo_branch'] = trim((string)($ir['分支'] ?? 'main'));
            if ($cfg['imgrepo_branch'] === '') $cfg['imgrepo_branch'] = 'main';
            // 仓库地址 https://github.com/owner/name[.git] → 提取 owner/name
            $irUrl = trim((string)($ir['仓库地址'] ?? ''));
            $irPath = preg_replace('#^https?://#i', '', $irUrl);
            $irPath = preg_replace('#^github\.com/#i', '', $irPath);
            $irPath = preg_replace('#\.git$#i', '', $irPath);
            $irPath = trim($irPath, '/');
            $cfg['imgrepo_full'] = (strpos($irPath, '/') !== false) ? $irPath : '';
            // 仓库地址有但 owner 没填 → 从仓库地址补 owner
            if ($cfg['imgrepo_owner'] === '' && $cfg['imgrepo_full'] !== '') {
                $parts = explode('/', $cfg['imgrepo_full']);
                $cfg['imgrepo_owner'] = $parts[0];
            }
            // ★ 15m44z 第三部分：GitHub App bot（匿名工单）凭证。
            //   repo.imgrepo."github-app" 段：appid / 安装 id / 私钥路径。
            //   ★ 12-28 修：生产 img.json 用的是 "github-app"（连字符），本地仓库模板用 "github app"（空格）。
            //   两种键名都认，取第一个非空数组。
            $app = null;
            if (isset($ir['github app']) && is_array($ir['github app'])) {
                $app = $ir['github app'];
            } elseif (isset($ir['github-app']) && is_array($ir['github-app'])) {
                $app = $ir['github-app'];
            }
            if ($app !== null) {
                $ghAppId = trim((string)($app['appid'] ?? ($app['Client ID'] ?? '')));
                $cfg['gh_app_id'] = $ghAppId;
                $cfg['gh_app_installation_id'] = trim((string)($app['安装 id'] ?? $app['installation_id'] ?? ''));
                $cfg['gh_app_bot'] = !empty($ghAppId) && $ghAppId !== '88888' && $ghAppId !== 'example';
                // ★ 15m44z 第三部分+开关：「匿名模式」字段——true=gh模式支持匿名工单(前端出开关)；
                //   false=gh模式一律实名授权(即使 appbot 配了也不给匿名选项)。缺省按 true。
                $anonRaw = $app['匿名模式'] ?? true;
                if (is_bool($anonRaw)) {
                    $cfg['gh_anon_mode'] = $anonRaw;
                } else {
                    $cfg['gh_anon_mode'] = !(strtolower(trim((string)$anonRaw)) === 'false'
                        || (string)$anonRaw === '0' || $anonRaw === 0);
                }
                $pemPath = trim((string)($app['私钥'] ?? ''));
                if ($pemPath !== '' && !preg_match('#^[A-Za-z]:[\\\\/]#', $pemPath)
                        && !preg_match('#^/|^\\\\#', $pemPath) && strpos($pemPath, '://') !== 0) {
                    $pemPath = __DIR__ . '/' . $pemPath;
                }
                $cfg['gh_app_pem_path'] = $pemPath;
            }
        }
    }
    if (!isset($j['repo']['webhook_secret'])) {
        // 兼容旧顶层 webhook_secret（已部署的生产 img.json 可能是旧结构）
        $cfg['gh_webhook_secret'] = isset($j['webhook_secret']) ? trim((string)$j['webhook_secret']) : '';
    }
    // gh_enabled = 模式.type 归一化后算 GitHub（gh/GH/GitHub/github 全算，15m44u）。
    //   不再看 repo 段是否填全——模板值/占位值也算已填，真正缺配置时 gh_* 为空会让
    //   ghSyncCreate 自动跳过，不影响内置工单入库。用户把 模式.type 改成任意 GitHub 写法即启用。
    $cfg['gh_type'] = $isGhType;
    $cfg['gh_enabled'] = $cfg['gh_type'];
    return $cfg;
}

/**
 * 玩家的有效用户组（按优先级从高到低，已排除过期）。
 * web_user_groups 在 Java 库，成员表也在 Java 库；表缺失时返回空数组。
 */
function skinPlayerGroups($player) {
    $player = trim((string)$player);
    if ($player === '' || !function_exists('getDB')) return array();
    try { $db = getDB(); } catch (\Throwable $e) { return array(); }
    $rows = array();
    try {
        $st = $db->prepare("SELECT g.group_name, g.display_name, g.priority FROM web_user_group_members m
            LEFT JOIN web_user_groups g ON m.group_name = g.group_name
            WHERE m.player_name = :p AND (m.expiry_time = 0 OR m.expiry_time > :now)
            ORDER BY g.priority DESC");
        if ($st) {
            $st->bindValue(':p', $player, SQLITE3_TEXT);
            $st->bindValue(':now', time(), SQLITE3_INTEGER);
            $rs = $st->execute();
            if ($rs) {
                while ($row = $rs->fetchArray(SQLITE3_ASSOC)) $rows[] = $row;
                if ($rs instanceof SQLite3Result) $rs->finalize();
            }
            $st->close();
        }
    } catch (\Throwable $e) { /* 表缺失等：当作无用户组 */ }
    return $rows;
}

/**
 * 后台给用户组单独配的皮肤上限：组名 => 上限（0/缺省=跟随全局）。
 * 存 PHP 侧 web.db 的 web_group_skin_limits，避免 Java 同步用户组时被覆盖。
 */
function skinGroupLimits() {
    if (!function_exists('getDB')) return array();
    try { $db = getDB(); } catch (\Throwable $e) { return array(); }
    $map = array();
    try {
        $rs = $db->query("SELECT group_name, skin_limit FROM web_group_skin_limits");
        if ($rs) {
            while ($row = $rs->fetchArray(SQLITE3_ASSOC)) {
                $map[(string)$row['group_name']] = (int)$row['skin_limit'];
            }
            if ($rs instanceof SQLite3Result) $rs->finalize();
        }
    } catch (\Throwable $e) { /* 表还没建：全部跟随全局 */ }
    return $map;
}

/**
 * 会员档位匹配：组ID或显示名与 img.json「会员」下的键同名即命中（忽略大小写/首尾空格）。
 * 命中返回档位键名，否则 null。
 */
function skinTierMatch($name, $tiers) {
    $name = trim((string)$name);
    if ($name === '' || !is_array($tiers)) return null;
    $norm = function ($s) {
        $s = trim((string)$s);
        return function_exists('mb_strtolower') ? mb_strtolower($s, 'UTF-8') : strtolower($s);
    };
    $target = $norm($name);
    foreach ($tiers as $k => $v) {
        if ($norm($k) === $target) return $k;
    }
    return null;
}

/**
 * 玩家实际可托管的皮肤张数（按用户组等级分档）。
 *
 * 取值顺序（优先级从高到低看玩家的有效用户组，先命中先用）：
 *   ① 后台用户组里单独写的配额（web_group_skin_limits.skin_limit > 0）
 *   ② img.json「玩家皮肤上限.会员」里按组ID/显示名配的档位
 *   ③ img.json「玩家皮肤上限.max」全局上限（再兜底内置 10）
 * 留空的档位不参与匹配，所以「留空=跟随全局」。
 */
function skinLimitForPlayer($player, $cfg = null) {
    if ($cfg === null) $cfg = loadImgJson();
    $global = (int)($cfg['skin_max'] ?? 10);
    if ($global <= 0) $global = 10;

    $groups = skinPlayerGroups($player);
    if (empty($groups)) return $global;

    $ownLimits = skinGroupLimits();
    $tiers = isset($cfg['skin_tiers']) && is_array($cfg['skin_tiers']) ? $cfg['skin_tiers'] : array();

    // ① 后台显式配额（组优先级最高的先看）
    foreach ($groups as $g) {
        $name = (string)($g['group_name'] ?? '');
        if ($name !== '' && !empty($ownLimits[$name]) && (int)$ownLimits[$name] > 0) {
            return (int)$ownLimits[$name];
        }
    }
    // ② img.json 会员档位
    foreach ($groups as $g) {
        foreach (array((string)($g['group_name'] ?? ''), (string)($g['display_name'] ?? '')) as $name) {
            $hit = skinTierMatch($name, $tiers);
            if ($hit !== null) return (int)$tiers[$hit];
        }
    }
    // ③ 全局
    return $global;
}

/**
 * 图床 URL 白名单前缀：按 img.json 的 baseurl 动态生成（图床校验跟随配置）。
 * baseurl 形如 https://img.ypshidifu.cn/（带尾斜杠），直接作为前缀。
 * 未配置 baseurl 时兜底 LSKY_ALLOWED_HOST_PREFIX。
 */
function ticketImageAllowedPrefix() {
    $cfg = loadImgJson();
    if ($cfg['baseurl'] !== '') {
        $p = $cfg['baseurl'];
        if (substr($p, -1) !== '/') $p .= '/';
        return $p;
    }
    return LSKY_ALLOWED_HOST_PREFIX;
}

/**
 * EasyImages2.0 图床上传（15m44 引入）。
 * 接口规范（icret/EasyImages2.0 API）：
 *   POST {baseurl}/api/index.php
 *   multipart/form-data: image(文件) + token(key)
 *   成功响应: {result:"success", code:200, url, thumb, srcName, del, message}
 * 凭据在 img.json（baseurl+key），本函数不内置敏感值。
 * 返回 ['ok'=>true,'url'=>..,'thumb'=>..] 或 ['ok'=>false,'msg'=>..]
 */
function easyUploadFile($tmpPath, $origName, $force = false) {
    $cfg = loadImgJson();
    // $force=true：调用方（如玩家皮肤托管）明确要传图床，不受「模式.type=GitHub 时 easy=false」互斥限制，
    //   但仍要求 baseurl+key 配了真值。默认 false 保持原有行为不变。
    if (!$cfg['easy'] && !$force) {
        return ['ok' => false, 'msg' => '图床未配置：img.json 缺少 baseurl 或 key（模式.type 留空走图床）'];
    }
    if ($cfg['baseurl'] === '' || $cfg['key'] === '') {
        return ['ok' => false, 'msg' => '图床未配置：img.json 缺少 baseurl 或 key'];
    }
    $api = rtrim($cfg['baseurl'], '/') . '/api/index.php';
    $mime = 'application/octet-stream';
    $info = @getimagesize($tmpPath);
    if (!empty($info['mime'])) $mime = (string)$info['mime'];
    if (!function_exists('curl_init')) {
        return ['ok' => false, 'msg' => '服务器缺少 PHP curl 扩展'];
    }
    $ch = curl_init();
    $fields = [
        'image' => new CURLFile($tmpPath, $mime, $origName),
        'token' => $cfg['key'],
    ];
    curl_setopt($ch, CURLOPT_URL, $api);
    curl_setopt($ch, CURLOPT_POST, true);
    curl_setopt($ch, CURLOPT_POSTFIELDS, $fields); // 数组 -> multipart
    curl_setopt($ch, CURLOPT_RETURNTRANSFER, true);
    curl_setopt($ch, CURLOPT_CONNECTTIMEOUT, 10);
    curl_setopt($ch, CURLOPT_TIMEOUT, 60);
    curl_setopt($ch, CURLOPT_SSL_VERIFYPEER, true);
    curl_setopt($ch, CURLOPT_SSL_VERIFYHOST, 2);
    curl_setopt($ch, CURLOPT_HTTPHEADER, ['Accept: application/json']);
    // ★ 15m44x：强制 HTTP/1.1 + PROTOCOL_ERROR 重试。
    //   PHP cURL 默认走 HTTP/2，经 Cloudflare 边缘偶发 "HTTP/2 stream 1 was not closed
    //   cleanly: PROTOCOL_ERROR (err 1)"（CF 与 PHP cURL 的 h2 实现互不兼容）。降级 HTTP/1.1
    //   根治；仍偶发则再跑一次（最多 3 次）。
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
    // 15m44w 续5c：删 curl_close(PHP8.5 deprecation 污染响应体), $ch 出作用域自动关闭
    if ($errno) return ['ok' => false, 'msg' => 'cURL错误: ' . $err];
    $j = json_decode((string)$body, true);
    // EasyImages2.0 成功: {result:"success", url:..., thumb:...}；失败: {result:"failed", message:...} 或 code!=200
    if ($status >= 200 && $status < 300 && is_array($j)
            && isset($j['url']) && $j['url'] !== ''
            && (!isset($j['result']) || $j['result'] === 'success')) {
        $url = (string)$j['url'];
        $thumb = isset($j['thumb']) && $j['thumb'] !== '' ? (string)$j['thumb'] : $url;
        return ['ok' => true, 'url' => $url, 'thumb' => $thumb];
    }
    $msg = (is_array($j) && isset($j['message']) && $j['message'] !== '')
            ? (string)$j['message']
            : ('图床响应异常 HTTP ' . $status . ' ' . substr((string)$body, 0, 160));
    return ['ok' => false, 'msg' => $msg];
}

/**
 * 工单图片上传路由（15m44）：按 img.json 的 模式.type 选图床。
 *   - type 留空（或填了其它非 GitHub 值）→ EasyImages2.0（easyUploadFile）
 *   - type = GitHub → 本期不实现，回退 EasyImages2.0（loadImgJson.easy 仍为 true 时）；
 *     若 easy 未配置则报"图床未配置"。GitHub issue 上传留后续批次。
 * 返回结构对齐 lskyUploadFile: ['ok','url','thumb'(可选)]。
 */
function ticketImageUpload($tmpPath, $origName) {
    $cfg = loadImgJson();
    // 15m44v: 图床可用（baseurl+key 配了真值）就传图床拿真实 URL —— 无论是否 GitHub 模式。
    //   旧版（15m44n 互斥铁律）GitHub 模式附件全走 issue 不走图床（easy=false 直接报"图床未配置"），
    //   导致 PHP 后台 + GitHub 都只显示文件名。用户 2026-11-25 定调"附件要显示实际图片"，
    //   故 GitHub 模式附件【也走图床】：传 EasyImages2.0 拿真实 URL，ghSyncCreate 把 URL 用
    //   markdown 图片语法 ![](url) 嵌进 issue body（GitHub 会把外链图片转存到自家 CDN 正常显示）。
    //   只要 baseurl+key 配了（图床可用）就传图床；图床没配才走兜底/报错。
    if ($cfg['easy']) {
        return easyUploadFile($tmpPath, $origName);
    }
    // easy=false 但 baseurl/key 配了（GitHub 模式 + 图床可用）：也传图床拿 URL
    //   （loadImgJson 的 easy 在 gh_type 时被置 false，但图床真值仍可传 —— 15m44v 放开）
    if ($cfg['baseurl'] !== '' && $cfg['key'] !== '' && $cfg['attach_enabled']) {
        return easyUploadFile($tmpPath, $origName);
    }
    // easy 未配置且非 GitHub（含 gh/GH/GitHub/github 任意写法）：兜底旧兰空图床（lsky_keys.php 还在时）
    if (!$cfg['gh_type'] && $cfg['type'] === '') {
        return lskyUploadFile($tmpPath, $origName);
    }
    return ['ok' => false, 'msg' => '图床未配置：img.json 的 baseurl/key 缺失（GitHub 模式附件走图床拿 URL 嵌 issue）'];
}

/** 加载 lsky_keys.php（只加载一次），并检查必填项 */
function lskyLoadKeys() {
    static $done = false;
    if ($done) return;
    $file = __DIR__ . '/lsky_keys.php';
    if (!file_exists($file)) {
        error('图床配置缺失：服务器上没有 lsky_keys.php（请参照仓库模板放置）', 500);
    }
    require_once $file;
    $done = true;
    if (!defined('LSKY_API_URL') || !defined('LSKY_EMAIL') || !defined('LSKY_PASSWORD')) {
        error('图床配置不完整：LSKY_API_URL / LSKY_EMAIL / LSKY_PASSWORD 必须定义', 500);
    }
}

/**
 * 底层 HTTP（curl）。$isMultipart=true 时 $payload 直接作为 CURLOPT_POSTFIELDS 数组
 * （boundary 交给 curl 自动处理，切勿手写 Content-Type）。
 * 返回 ['ok','status','msg','data']。
 */
function lskyCurlJson($method, $url, $payload = null, $token = null, $isMultipart = false) {
    if (!function_exists('curl_init')) {
        return ['ok' => false, 'status' => 0, 'msg' => '服务器缺少 PHP curl 扩展', 'data' => null];
    }
    $ch = curl_init();
    curl_setopt($ch, CURLOPT_URL, $url);
    curl_setopt($ch, CURLOPT_RETURNTRANSFER, true);
    curl_setopt($ch, CURLOPT_CONNECTTIMEOUT, 10);
    curl_setopt($ch, CURLOPT_TIMEOUT, 60);
    curl_setopt($ch, CURLOPT_SSL_VERIFYPEER, true);
    curl_setopt($ch, CURLOPT_SSL_VERIFYHOST, 2);

    $headers = ['Accept: application/json'];
    if ($token !== null && $token !== '') $headers[] = 'Authorization: Bearer ' . $token;

    if ($method === 'POST') {
        curl_setopt($ch, CURLOPT_POST, true);
        if ($isMultipart) {
            curl_setopt($ch, CURLOPT_POSTFIELDS, $payload); // 数组 -> multipart
        } else {
            $json = json_encode($payload === null ? new stdClass() : $payload);
            curl_setopt($ch, CURLOPT_POSTFIELDS, $json);
            $headers[] = 'Content-Type: application/json';
        }
    } else {
        curl_setopt($ch, CURLOPT_CUSTOMREQUEST, $method);
    }
    curl_setopt($ch, CURLOPT_HTTPHEADER, $headers);
    // ★ 15m44x：强制 HTTP/1.1 + PROTOCOL_ERROR 重试（同上传段，CF h2 互不兼容）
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
    // 15m44w 续5c：删 curl_close(PHP8.5 deprecation 污染响应体)
    if ($errno) {
        return ['ok' => false, 'status' => 0, 'msg' => 'cURL错误: ' . $err, 'data' => null];
    }
    $j = json_decode((string)$body, true);
    return [
        'ok'   => ($status >= 200 && $status < 300),
        'status' => $status,
        'msg'  => (is_array($j) && isset($j['message']) && $j['message'] !== '')
                ? (string)$j['message']
                : ('HTTP ' . $status . ' ' . substr((string)$body, 0, 160)),
        'data' => (is_array($j) && isset($j['data']) && is_array($j['data'])) ? $j['data'] : null,
    ];
}

/**
 * 获取 API token：缓存优先（提前 60 秒过期），失效则 POST /tokens 续签并落盘。
 * 续签失败但缓存里还有旧 token 时返回旧 token（图床临时抖动不至于让上传全挂）。
 */
function lskyGetToken($force = false) {
    lskyLoadKeys();
    $cache = defined('LSKY_TOKEN_CACHE') ? LSKY_TOKEN_CACHE : (__DIR__ . '/db/lsky_token.json');
    $cached = null;
    if (!$force && is_readable($cache)) {
        $cached = json_decode((string)@file_get_contents($cache), true);
        if (is_array($cached) && !empty($cached['token'])
                && isset($cached['expire_at']) && time() < (int)$cached['expire_at'] - 60) {
            return $cached['token'];
        }
    }
    $r = lskyCurlJson('POST', rtrim(LSKY_API_URL, '/') . '/tokens',
            ['email' => LSKY_EMAIL, 'password' => LSKY_PASSWORD]);
    if ($r['ok'] && !empty($r['data']['token'])) {
        $token = (string)$r['data']['token'];
        $expire = time() + 3600; // 响应没有 expires_at 时按 1 小时兜底
        if (!empty($r['data']['expires_at'])) {
            $ts = strtotime((string)$r['data']['expires_at']);
            if ($ts !== false && $ts > time()) $expire = $ts;
        }
        $dir = dirname($cache);
        if (!is_dir($dir)) @mkdir($dir, 0755, true);
        @file_put_contents($cache,
            json_encode(['token' => $token, 'expire_at' => $expire, 'cached_at' => time()]),
            LOCK_EX);
        return $token;
    }
    // 续签失败 -> 旧缓存顶着用
    if (is_array($cached) && !empty($cached['token'])) return $cached['token'];
    return null;
}

/**
 * 上传一张已通过校验的图片到图床。
 * 401（token 失效）自动强刷 token 重试 1 次。
 * 成功返回 ['ok'=>true,'url'=>..,'thumb'=>..,'key'=>..]，失败 ['ok'=>false,'msg'=>..]
 */
function lskyUploadFile($tmpPath, $origName) {
    lskyLoadKeys();
    if (!is_uploaded_file($tmpPath)) {
        return ['ok' => false, 'msg' => '非法上传（is_uploaded_file 校验失败）'];
    }
    $mime = 'application/octet-stream';
    $info = @getimagesize($tmpPath);
    if (!empty($info['mime'])) $mime = (string)$info['mime'];

    for ($try = 0; $try < 2; $try++) {
        $token = lskyGetToken($try > 0);
        if (!$token) {
            return ['ok' => false, 'msg' => '获取图床 token 失败（请检查 lsky_keys.php 的邮箱密码）'];
        }
        $fields = ['file' => new CURLFile($tmpPath, $mime, $origName)];
        if (defined('LSKY_STRATEGY_ID') && (int)LSKY_STRATEGY_ID > 0) {
            $fields['strategy_id'] = (int)LSKY_STRATEGY_ID;
        }
        $r = lskyCurlJson('POST', rtrim(LSKY_API_URL, '/') . '/upload', $fields, $token, true);
        if ($r['ok'] && !empty($r['data']['links']['url'])) {
            $url = (string)$r['data']['links']['url'];
            $thumb = !empty($r['data']['thumbnail_url']) ? (string)$r['data']['thumbnail_url'] : $url;
            return ['ok' => true, 'url' => $url, 'thumb' => $thumb,
                    'key' => isset($r['data']['key']) ? (string)$r['data']['key'] : ''];
        }
        if ($r['status'] !== 401) {
            return ['ok' => false, 'msg' => $r['msg']];
        }
        // 401 -> 第 2 轮由 lskyGetToken(true) 强制续签后重试
    }
    return ['ok' => false, 'msg' => '上传失败（token 无效或已过期）'];
}

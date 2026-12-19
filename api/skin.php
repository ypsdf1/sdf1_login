<?php
/**
 * 玩家皮肤托管（玩家后台「我的皮肤」）
 *
 * 玩家把皮肤（PNG）交给 PHP 后台托管，每张皮肤一个独立 UUID，对外地址固定为：
 *   https://<站点>/<WEBSUB_DIR>/api/skin.php?file=<UUID>
 * 真正的存储按 img.json 决定（PHP 负责与上游交互）：
 *   - 模式.type = GitHub 且 repo.imgrepo 配了仓库 → 推到 GitHub 图片仓（raw 链接）
 *   - 留空 / 内置 / 未配图片仓                → 推 EasyImages2.0 图床
 * 本地副本只是 30 分钟缓存（LOCAL_TTL）：过期为上游省磁盘/带宽，过期后 file 动作 302 到上游。
 * 上游存储失败则不收这张皮肤（先删本地副本再报错）——避免 30 分钟后文件凭空消失。
 *
 * 动作：
 *   upload  POST multipart: web_token + skin(文件)   上传一张新皮肤（每张一个 UUID）
 *   info    GET/POST: web_token                      列出该玩家所有已托管皮肤
 *   delete  POST: web_token + uuid                   删除指定皮肤（本地 + 尽力删上游）
 *   file    GET: file=UUID                          公开取图（本地副本在就直出，否则 302 上游）
 */

while (ob_get_level() > 0) { @ob_end_clean(); }
ob_start();
header('X-Content-Type-Options: nosniff');

error_reporting(E_ALL);
ini_set('display_errors', '0');
ini_set('log_errors', '1');

if (function_exists('opcache_invalidate')) { @opcache_invalidate(__FILE__); }

require_once __DIR__ . '/../core.php';
require_once __DIR__ . '/../lsky.php';      // loadImgJson / easyUploadFile
require_once __DIR__ . '/../gh_api.php';   // ghApiRequest / ghImgRepoPushViaGit / ghImgRepoPushViaContents

/** 本地副本目录（db/ 受保护，只能经本接口读取） */
define('SKIN_DIR', dirname(__DIR__) . '/db/skins');
/** 本地副本保留时长（秒）：过期只留上游，file 动作改为 302 */
define('SKIN_LOCAL_TTL', 1800);
/** 皮肤最长边上限（高清皮肤 1024 足够；再大就是误传背景图） */
define('SKIN_MAX_SIDE', 1024);

/** 托管表兜底建表（新表名不在 Java 清单 → 自动路由到 web.db） */
function skinEnsureTable($db) {
    $db->exec("CREATE TABLE IF NOT EXISTS web_player_skins (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        uuid TEXT NOT NULL UNIQUE,
        player_name TEXT NOT NULL,
        url TEXT DEFAULT '',
        source TEXT DEFAULT '',
        local_path TEXT DEFAULT '',
        remote_path TEXT DEFAULT '',
        file_name TEXT DEFAULT '',
        file_size INTEGER DEFAULT 0,
        sha256 TEXT DEFAULT '',
        width INTEGER DEFAULT 0,
        height INTEGER DEFAULT 0,
        created_at INTEGER NOT NULL DEFAULT 0,
        local_expire_at INTEGER NOT NULL DEFAULT 0
    )");
}

/** 玩家名 → 文件系统安全名（MC 名字本只含字母数字下划线，这里再兜一层） */
function skinSafePlayer($p) {
    $s = preg_replace('/[^A-Za-z0-9_]/', '_', (string)$p);
    $s = trim((string)$s, '_');
    return $s === '' ? 'player' : $s;
}

/** 生成 UUID v4（每张皮肤一个，作为对外地址的唯一键） */
function skinNewUuid() {
    $b = random_bytes(16);
    $b[6] = chr((ord($b[6]) & 0x0f) | 0x40);
    $b[8] = chr((ord($b[8]) & 0x3f) | 0x80);
    return vsprintf('%s%s-%s-%s-%s-%s%s%s', str_split(bin2hex($b), 4));
}

/** 对外地址（玩家拿到/分享的就是它） */
function skinPublicUrl($uuid) {
    return getBaseUrl() . '/api/skin.php?file=' . rawurlencode((string)$uuid);
}

/**
 * web_token → 玩家名。缺 token / 过期 / 封禁 / 拉黑一律直接 error()。
 * 兼容前端两种传法：web_token（账号安全接口风格）与 token（player.php 的 api() 风格）。
 */
function skinAuthPlayer() {
    $tk = getParam('web_token');
    if (!$tk) $tk = getParam('token');
    if (!$tk) error('缺少 web_token 参数，请重新登录', 401);
    $info = validateTokenSilent((string)$tk);
    if (!$info || empty($info['player'])) error('登录已过期，请重新登录', 401);
    $player = (string)$info['player'];
    $ban = playerWebBanReason($player);
    if ($ban !== null) error('账号已被封禁：' . $ban, 403);
    $blk = playerWebBlacklistReason($player);
    if ($blk !== null) error('你已被拉黑，无法使用皮肤托管', 403);
    return $player;
}

/** 按 UUID 取一条（UUID 统一小写比较） */
function skinRowByUuid($uuid) {
    $db = getDB();
    skinEnsureTable($db);
    $stmt = $db->prepare("SELECT * FROM web_player_skins WHERE uuid = :u COLLATE NOCASE");
    $stmt->bindValue(':u', strtolower((string)$uuid), SQLITE3_TEXT);
    $row = $stmt->execute()->fetchArray(SQLITE3_ASSOC);
    return $row ? $row : null;
}

/** 该玩家所有皮肤（新→旧） */
function skinRowsOfPlayer($player) {
    $db = getDB();
    skinEnsureTable($db);
    $stmt = $db->prepare("SELECT * FROM web_player_skins WHERE player_name = :p COLLATE NOCASE ORDER BY created_at DESC, id DESC");
    $stmt->bindValue(':p', (string)$player, SQLITE3_TEXT);
    $res = $stmt->execute();
    $out = array();
    while ($row = $res->fetchArray(SQLITE3_ASSOC)) $out[] = $row;
    return $out;
}

/** 懒清理：本地副本超过 30 分钟就删（每个请求最多跑一次；无 cron 也能收敛） */
function skinPurgeExpiredLocal() {
    static $done = false;
    if ($done) return;
    $done = true;
    try {
        $db = getDB();
        skinEnsureTable($db);
        $now = time();
        $res = $db->query("SELECT id, local_path FROM web_player_skins
            WHERE local_path <> '' AND local_expire_at > 0 AND local_expire_at <= " . $now);
        if (!$res) return;
        $rows = array();
        while ($r = $res->fetchArray(SQLITE3_ASSOC)) $rows[] = $r;
        foreach ($rows as $r) {
            $abs = SKIN_DIR . '/' . (string)$r['local_path'];
            if (is_file($abs)) @unlink($abs);
            @rmdir(dirname($abs));
            $db->exec("UPDATE web_player_skins SET local_path = '' WHERE id = " . (int)$r['id']);
        }
    } catch (\Throwable $e) {
        // 清理失败不影响出图
    }
}

/** 皮肤尺寸校验：宽高必须是 64/32 的倍数，且为 64×32（旧版）或 64×64（新版）的整数倍 */
function skinValidSize($w, $h) {
    if ($w <= 0 || $h <= 0 || $w > SKIN_MAX_SIDE || $h > SKIN_MAX_SIDE) return false;
    if ($w % 64 !== 0 || $h % 32 !== 0) return false;
    return ($h === (int)($w / 2)) || ($h === $w);
}

/** 上传错误码 → 玩家能看懂的提示 */
function skinUploadErrMsg($code) {
    $msgs = array(
        UPLOAD_ERR_INI_SIZE   => '皮肤文件超过服务器单文件大小上限',
        UPLOAD_ERR_FORM_SIZE  => '皮肤文件超过表单大小上限',
        UPLOAD_ERR_PARTIAL    => '上传中断，请重试',
        UPLOAD_ERR_NO_TMP_DIR => '服务器临时目录缺失，请联系管理员',
        UPLOAD_ERR_CANT_WRITE => '服务器写入临时文件失败，请联系管理员',
    );
    return isset($msgs[$code]) ? $msgs[$code] : ('上传失败（错误码 ' . $code . '）');
}

/**
 * 把皮肤推到 GitHub 图片仓（repo.imgrepo）。
 * 路径：/skin/<玩家>/<UUID>/<文件名>，返回 raw 链接。
 */
function skinPushGithub($player, $tmpPath, $uuid, $fileName, $cfg) {
    $full = (string)$cfg['imgrepo_full'];
    $branch = (string)$cfg['imgrepo_branch'] !== '' ? (string)$cfg['imgrepo_branch'] : 'main';
    $token = (string)$cfg['imgrepo_token'];
    if ($full === '' || strpos($full, '/') === false) {
        return array('ok' => false, 'url' => '', 'path' => '', 'msg' => '图片仓未配置（img.json repo.imgrepo.仓库地址）');
    }
    if ($token === '' && function_exists('ghAppInstallationToken')) {
        $token = (string)ghAppInstallationToken();   // 没有 PAT 时尝试 GitHub App 通道
    }
    $owner = explode('/', $full)[0];
    // 仓内相对路径（用户定调）：skin/<玩家>/<UUID>/<文件名>，UUID 目录保证每张皮肤互不覆盖
    $relPath = 'skin/' . skinSafePlayer($player) . '/' . $uuid . '/' . $fileName;
    $rawUrl = 'https://raw.githubusercontent.com/' . $full . '/' . $branch . '/'
        . implode('/', array_map('rawurlencode', explode('/', $relPath)));
    $commitMsg = 'skin: ' . $player . ' ' . $uuid;

    // 有 git 环境优先 git（和工单附件同一套逻辑），失败再走 Contents API
    if (function_exists('ghGitAvailable') && ghGitAvailable()) {
        $r = ghImgRepoPushViaGit($full, $owner, $branch, $relPath, $tmpPath, $token, $commitMsg);
        if (!empty($r['ok'])) {
            return array('ok' => true, 'url' => $rawUrl, 'path' => $relPath, 'msg' => 'ok');
        }
        if (function_exists('ghLog')) ghLog('skin imgrepo git push failed ' . $player . ': ' . mb_substr((string)$r['msg'], 0, 160));
    }
    if ($token === '') {
        return array('ok' => false, 'url' => '', 'path' => '', 'msg' => '图片仓缺少 key/登录密码（PAT）');
    }
    $r2 = ghImgRepoPushViaContents($full, $branch, $relPath, $tmpPath, $token, $commitMsg);
    if (!empty($r2['ok'])) {
        return array('ok' => true, 'url' => $rawUrl, 'path' => $relPath, 'msg' => 'ok');
    }
    return array('ok' => false, 'url' => '', 'path' => '', 'msg' => (string)$r2['msg']);
}

/** 尽力删上游（失败只提示，不影响本地删除） */
function skinDeleteUpstream($row) {
    if ((string)$row['source'] !== 'github' || (string)$row['remote_path'] === '') return '';
    $cfg = loadImgJson();
    $full = (string)$cfg['imgrepo_full'];
    $branch = (string)$cfg['imgrepo_branch'] !== '' ? (string)$cfg['imgrepo_branch'] : 'main';
    $token = (string)$cfg['imgrepo_token'];
    if ($full === '') return '上游图片仓未配置，仓库里的旧图未删除';
    if ($token === '' && function_exists('ghAppInstallationToken')) $token = (string)ghAppInstallationToken();
    if ($token === '') return '上游图片仓缺少 PAT，仓库里的旧图未删除';
    try {
        $encPath = implode('/', array_map('rawurlencode', explode('/', (string)$row['remote_path'])));
        $apiPath = '/repos/' . $full . '/contents/' . $encPath;
        $chk = ghApiRequest('GET', $apiPath . '?ref=' . rawurlencode($branch), null, $token);
        if (empty($chk['ok']) || empty($chk['data']['sha'])) return '上游文件查询失败，仓库里的旧图未删除';
        $r = ghApiRequest('DELETE', $apiPath, array(
            'message' => 'skin delete: ' . $row['player_name'] . ' ' . $row['uuid'],
            'sha'     => (string)$chk['data']['sha'],
            'branch'  => $branch,
        ), $token);
        return $r['ok'] ? '' : ('上游删除失败：' . $r['msg']);
    } catch (\Throwable $e) {
        return '上游删除异常：' . $e->getMessage();
    }
}

/** 输出皮肤：本地副本在就直出字节，否则 302 到上游 */
function skinServe($row) {
    $localPath = (string)$row['local_path'];
    $abs = $localPath !== '' ? SKIN_DIR . '/' . $localPath : '';
    if ($abs !== '' && is_file($abs)) {
        $etag = '"' . (string)$row['sha256'] . '"';
        $mtime = (int)$row['created_at'];
        if ($mtime <= 0) $mtime = (int)@filemtime($abs);
        header('Content-Type: image/png');
        header('Cache-Control: public, max-age=3600');
        header('ETag: ' . $etag);
        header('Last-Modified: ' . gmdate('D, d M Y H:i:s', $mtime) . ' GMT');
        $fileName = preg_replace('/[^A-Za-z0-9_.-]/', '_', (string)$row['file_name']);
        header('Content-Disposition: inline; filename="' . ($fileName !== '' ? $fileName : 'skin.png') . '"');
        $noneMatch = isset($_SERVER['HTTP_IF_NONE_MATCH']) ? trim((string)$_SERVER['HTTP_IF_NONE_MATCH']) : '';
        if ($noneMatch !== '' && $noneMatch === $etag) {
            http_response_code(304);
            exit;
        }
        header('Content-Length: ' . filesize($abs));
        while (ob_get_level() > 0) { @ob_end_clean(); }
        readfile($abs);
        exit;
    }
    $upstream = (string)$row['url'];
    if ($upstream !== '') {
        header('Cache-Control: public, max-age=300');
        header('Location: ' . $upstream, true, 302);
        exit;
    }
    http_response_code(404);
    header('Content-Type: text/plain; charset=utf-8');
    echo '皮肤不存在';
    exit;
}

// ============================ 动作分发 ============================

$action = strtolower(trim((string)getParam('action', '')));
if ($action === '' && getParam('file') !== null) $action = 'file';
skinPurgeExpiredLocal();

// -------- 公开取图（不需要登录） --------
if ($action === 'file') {
    $uuid = strtolower(trim((string)getParam('file', '')));
    if ($uuid === '' || !preg_match('/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/', $uuid)) {
        http_response_code(404);
        header('Content-Type: text/plain; charset=utf-8');
        echo '皮肤不存在';
        exit;
    }
    $row = skinRowByUuid($uuid);
    if (!$row) {
        http_response_code(404);
        header('Content-Type: text/plain; charset=utf-8');
        echo '皮肤不存在';
        exit;
    }
    skinServe($row);
}

// -------- 以下动作都要登录 --------
if ($action === 'info') {
    $player = skinAuthPlayer();
    $cfg = loadImgJson();
    $rows = skinRowsOfPlayer($player);
    $list = array();
    foreach ($rows as $row) {
        $hasLocal = (string)$row['local_path'] !== '' && is_file(SKIN_DIR . '/' . (string)$row['local_path']);
        $list[] = array(
            'uuid'       => (string)$row['uuid'],
            'url'        => skinPublicUrl($row['uuid']),
            'source'     => (string)$row['source'],
            'upstream'   => (string)$row['url'],
            'file_name'  => (string)$row['file_name'],
            'file_size'  => (int)$row['file_size'],
            'width'      => (int)$row['width'],
            'height'     => (int)$row['height'],
            'created_at' => (int)$row['created_at'],
            'local'      => $hasLocal,
        );
    }
    success(array(
        'player' => $player,
        'base'   => getBaseUrl() . '/api/skin.php?file=',
        'count'  => count($list),
        'max'    => (int)$cfg['skin_max'],
        'skins'  => $list,
    ), 'ok');
}

if ($action === 'upload') {
    $player = skinAuthPlayer();
    $cfg = loadImgJson();

    $rows = skinRowsOfPlayer($player);
    $maxSkins = max(1, (int)$cfg['skin_max']);
    if (count($rows) >= $maxSkins) {
        error('最多托管 ' . $maxSkins . ' 张皮肤，请先删除不再使用的');
    }

    $f = null;
    foreach (array('skin', 'file', 'image') as $k) {
        if (isset($_FILES[$k]) && is_array($_FILES[$k])
                && (int)($_FILES[$k]['error'] ?? UPLOAD_ERR_NO_FILE) !== UPLOAD_ERR_NO_FILE) {
            $f = $_FILES[$k];
            break;
        }
    }
    if ($f === null) error('请选择要上传的皮肤文件（PNG）');
    $errCode = (int)($f['error'] ?? UPLOAD_ERR_NO_FILE);
    if ($errCode !== UPLOAD_ERR_OK) error(skinUploadErrMsg($errCode));

    $tmp = (string)($f['tmp_name'] ?? '');
    if ($tmp === '' || !is_uploaded_file($tmp)) error('上传临时文件无效，请重试');

    $maxBytes = max(1, (int)$cfg['max_size_mb']) * 1024 * 1024;
    if ((int)($f['size'] ?? 0) > $maxBytes) {
        error('皮肤文件不能超过 ' . round($maxBytes / 1048576, 1) . 'MB');
    }

    $info = @getimagesize($tmp);
    if (!$info || (int)$info[2] !== IMAGETYPE_PNG) error('皮肤必须是 PNG 图片（保留透明通道）');
    $w = (int)$info[0];
    $h = (int)$info[1];
    if (!skinValidSize($w, $h)) {
        error('皮肤尺寸不合法：需为 64×32、64×64 或它们的整数倍（宽是 64 的倍数、高是 32 的倍数）');
    }

    $bytes = @file_get_contents($tmp);
    if ($bytes === false || $bytes === '') error('读取皮肤文件失败，请重试');
    $sha = hash('sha256', $bytes);
    $uuid = skinNewUuid();
    // 仓内文件名：取上传原名（只留安全字符），没有则 skin.png
    $origName = preg_replace('/[^A-Za-z0-9_.-]/', '_', basename((string)($f['name'] ?? '')));
    $origName = trim((string)$origName, '._');
    if ($origName === '' || strtolower((string)pathinfo($origName, PATHINFO_EXTENSION)) !== 'png') $origName = 'skin.png';

    // 本地副本（30 分钟缓存，先落盘再推上游，推失败要删掉）
    $safe = skinSafePlayer($player);
    $dir = SKIN_DIR . '/' . $safe;
    if (!is_dir($dir) && !@mkdir($dir, 0755, true) && !is_dir($dir)) {
        error('皮肤目录创建失败，请联系管理员');
    }
    $relPath = $safe . '/' . $uuid . '.png';
    $absPath = SKIN_DIR . '/' . $relPath;
    if (@file_put_contents($absPath, $bytes) === false) error('保存皮肤文件失败，请联系管理员');

    // 上游存储：GitHub 图片仓 → EasyImages（二者都失败则不收这张皮肤）
    $source = '';
    $upstream = '';
    $remotePath = '';
    $warn = '';
    if (!empty($cfg['gh_type']) && $cfg['imgrepo_mode'] === 'gh' && (string)$cfg['imgrepo_full'] !== '') {
        $gh = skinPushGithub($player, $absPath, $uuid, $origName, $cfg);
        if (!empty($gh['ok'])) {
            $source = 'github';
            $upstream = (string)$gh['url'];
            $remotePath = (string)$gh['path'];
        } else {
            $warn = 'GitHub 图片仓上传失败：' . $gh['msg'];
        }
    }
    if ($upstream === '') {
        // force=true：GitHub 模式下 easy 会被 loadImgJson 置 false，但 baseurl/key 配了就该能传
        $ez = easyUploadFile($absPath, $safe . '_' . $origName, true);
        if (!empty($ez['ok'])) {
            $source = 'easyimages';
            $upstream = (string)$ez['url'];
            $warn = '';
        } elseif ($warn === '') {
            $warn = '图床未配置或上传失败：' . (string)($ez['msg'] ?? '');
        }
    }
    if ($upstream === '') {
        @unlink($absPath);
        error('皮肤存储服务未配置或暂不可用，请稍后重试（' . $warn . '）');
    }

    $now = time();
    $db = getDB();
    $stmt = $db->prepare("INSERT INTO web_player_skins
        (uuid, player_name, url, source, local_path, remote_path, file_name, file_size, sha256, width, height, created_at, local_expire_at)
        VALUES (:uuid, :p, :u, :s, :lp, :rp, :fn, :fs, :sha, :w, :h, :t, :exp)");
    $stmt->bindValue(':uuid', $uuid, SQLITE3_TEXT);
    $stmt->bindValue(':p', $player, SQLITE3_TEXT);
    $stmt->bindValue(':u', $upstream, SQLITE3_TEXT);
    $stmt->bindValue(':s', $source, SQLITE3_TEXT);
    $stmt->bindValue(':lp', $relPath, SQLITE3_TEXT);
    $stmt->bindValue(':rp', $remotePath, SQLITE3_TEXT);
    $stmt->bindValue(':fn', $origName, SQLITE3_TEXT);
    $stmt->bindValue(':fs', strlen($bytes), SQLITE3_INTEGER);
    $stmt->bindValue(':sha', $sha, SQLITE3_TEXT);
    $stmt->bindValue(':w', $w, SQLITE3_INTEGER);
    $stmt->bindValue(':h', $h, SQLITE3_INTEGER);
    $stmt->bindValue(':t', $now, SQLITE3_INTEGER);
    $stmt->bindValue(':exp', $now + SKIN_LOCAL_TTL, SQLITE3_INTEGER);
    $stmt->execute();

    success(array(
        'uuid'       => $uuid,
        'player'     => $player,
        'url'        => skinPublicUrl($uuid),
        'upstream'   => $upstream,
        'source'     => $source,
        'width'      => $w,
        'height'     => $h,
        'file_size'  => strlen($bytes),
        'sha256'     => $sha,
        'created_at' => $now,
    ), '皮肤托管成功');
}

if ($action === 'delete') {
    $player = skinAuthPlayer();
    $uuid = strtolower(trim((string)getParam('uuid', '')));
    if ($uuid === '') error('缺少 uuid 参数');
    $row = skinRowByUuid($uuid);
    // 只能删自己的
    if (!$row || strcasecmp((string)$row['player_name'], $player) !== 0) {
        error('皮肤不存在或不属于你', 404);
    }

    $localPath = (string)$row['local_path'];
    if ($localPath !== '') {
        $abs = SKIN_DIR . '/' . $localPath;
        if (is_file($abs)) @unlink($abs);
        @rmdir(dirname($abs));
    }
    $upWarn = skinDeleteUpstream($row);

    $db = getDB();
    $stmt = $db->prepare("DELETE FROM web_player_skins WHERE id = :id");
    $stmt->bindValue(':id', (int)$row['id'], SQLITE3_INTEGER);
    $stmt->execute();

    success(array('deleted' => true, 'uuid' => $uuid, 'warning' => $upWarn), '皮肤已删除');
}

error('未知的 action 参数', 400);

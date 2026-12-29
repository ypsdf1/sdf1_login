<?php
/**
 * 工单系统API
 * 
 * 用户端：提交工单、查看我的工单、查看详情、回复(MD)、撤销
 * 管理员端：查看所有工单、回复、驳回、分配服务商
 * 服务商端：抢单大厅、我处理的工单、回复、标记完结
 */

while (ob_get_level() > 0) { @ob_end_clean(); }
ob_start();
header('Content-Type: application/json; charset=utf-8');
header('X-Content-Type-Options: nosniff');
header('Cache-Control: no-store, no-cache, must-revalidate');

error_reporting(E_ALL);
ini_set('display_errors', '0');
ini_set('log_errors', '1');

// 仅刷新当前文件的OPcache（不要opcache_reset——会重置整个服务器缓存导致竞态条件）
if (function_exists('opcache_invalidate')) { @opcache_invalidate(__FILE__); }

register_shutdown_function(function() {
    while (ob_get_level() > 0) { @ob_end_flush(); }
});

require_once __DIR__ . '/../core.php';
// 工单附件图：兰空图床客户端（本文件不含敏感值，凭据在 lsky_keys.php）
require_once __DIR__ . '/../lsky.php';
// 15m44l 工单第二批：GitHub issue 双向同步（共享 REST 客户端 + 同步编排）
require_once __DIR__ . '/../gh_api.php';

if (session_status() === PHP_SESSION_NONE) { session_start(); }

$action = getParam('action', '');

try {
switch ($action) {
    // ===== 用户端 =====
    case 'create':     ticketCreate(); break;
    case 'my_list':    ticketMyList(); break;
    case 'detail':     ticketDetail(); break;
    case 'reply':      ticketReply(); break;
    case 'withdraw':   ticketWithdraw(); break;

    // ===== 管理员端 =====
    case 'list_all':   ticketListAll(); break;
    case 'admin_reply': ticketAdminReply(); break;
    case 'gh_state':   ticketGhState(); break;
    case 'gh_push_backlog': ticketGhPushBacklog(); break;
    case 'reject':     ticketReject(); break;
    case 'assign':     ticketAssign(); break;
    case 'admin_create': ticketAdminCreate(); break;
    case 'admin_complete': ticketAdminComplete(); break;

    // ===== 服务商端 =====
    case 'provider_list':   ticketProviderList(); break;
    case 'available':   ticketAvailable(); break;
    case 'grab':        ticketGrab(); break;
    case 'provider_reply': ticketProviderReply(); break;
    case 'complete':    ticketProviderComplete(); break;

    // ===== 通用 =====
    case 'upload_image': ticketUploadImage(); break;
    case 'providers':   ticketProviders(); break;
    case 'provider_check': ticketProviderCheck(); break;

    default:
        error('未知操作: ' . $action);
}

// ★ WAL checkpoint：释放WAL锁，减少database is locked概率
try { walCheckpoint(); } catch (\Throwable $ignored) {}

} catch (\Throwable $e) {
    error('服务器错误: ' . $e->getMessage());
}

// ============================================================
// 工具函数
// ============================================================

function requireWebToken() {
    $token = getParam('token');
    if (!$token) error('缺少token', 401);
    $info = validateTokenSilent($token);
    if (!$info) error('token无效或已过期', 401);
    return $info;
}

function requireAdmin() {
    if (!isAdminLoggedIn()) error('未登录管理后台', 401);
}

/**
 * 检查是否为管理员或授权的服务商用户
 * 管理员通过session认证，用户通过token认证
 */
function getAuthUser() {
    if (isAdminLoggedIn()) return ['player' => 'admin', 'role' => 'admin'];
    return requireWebToken();
}

function isServiceProviderInGame($playerName) {
    // 优先从Web.db的web_service_providers表读取（Java同步数据）
    $db = getDB();
    try {
        $stmt = $db->prepare("SELECT 1 FROM web_service_providers WHERE player_name = :p AND active = 1");
        $stmt->bindValue(':p', $playerName, SQLITE3_TEXT);
        $row = $stmt->execute()->fetchArray();
        if ($row !== false) return true;
    } catch (\Throwable $e) { /* 表可能不存在 */ }

    // 回退：尝试读取Java的login.db（本地开发环境）
    $loginDbPath = GAME_LOGIN_DB;
    if (!file_exists($loginDbPath)) return false;
    try {
        $loginDb = new SQLite3($loginDbPath);
        $loginDb->enableExceptions(true);
        $loginDb->exec('PRAGMA busy_timeout=5000');   // 只读连接也要等锁：Java 写入时别立刻放弃
        $stmt = $loginDb->prepare("SELECT 1 FROM service_providers WHERE player_name = :p AND active = 1");
        $stmt->bindValue(':p', $playerName, SQLITE3_TEXT);
        $result = $stmt->execute();
        $row = $result->fetchArray();
        $loginDb->close();
        return $row !== false;
    } catch (Exception $e) {
        return false;
    }
}

function getServiceProviderRole($playerName) {
    // 优先从Web.db读取
    $db = getDB();
    try {
        $stmt = $db->prepare("SELECT role FROM web_service_providers WHERE player_name = :p AND active = 1");
        $stmt->bindValue(':p', $playerName, SQLITE3_TEXT);
        $row = $stmt->execute()->fetchArray(SQLITE3_ASSOC);
        if ($row) return $row['role'];
    } catch (\Throwable $e) { /* 表可能不存在 */ }

    // 回退：读取Java的login.db
    $loginDbPath = GAME_LOGIN_DB;
    if (!file_exists($loginDbPath)) return null;
    try {
        $loginDb = new SQLite3($loginDbPath);
        $loginDb->enableExceptions(true);
        $stmt = $loginDb->prepare("SELECT role FROM service_providers WHERE player_name = :p AND active = 1");
        $stmt->bindValue(':p', $playerName, SQLITE3_TEXT);
        $result = $stmt->execute();
        $row = $result->fetchArray(SQLITE3_ASSOC);
        $loginDb->close();
        return $row ? $row['role'] : null;
    } catch (Exception $e) {
        return null;
    }
}

// ★ 单张工单附件图上限(15m44c 兜底: 用 defined() 防任何加载顺序坑致 Undefined constant)
// ★ 单张工单附件图上限(15m44j: 改读 img.json 的 图像/附件支持.最大图片数量, 不再硬编码)
//   兼容兜底: img.json 缺失/解析失败时默认 3。loadImgJson 每次调用重新读文件(懒重载)。
function ticketMaxImages() {
    try {
        $cfg = loadImgJson();
        return max(1, (int)($cfg['max_images'] ?? 3));
    } catch (\Throwable $e) {
        return 3;
    }
}

/**
 * 读取并校验请求里的 images 参数（数组或 JSON 字符串均可），返回 URL 列表。
 * 每个 URL 必须以自家图床前缀开头（ticketImageAllowedPrefix，按 img.json baseurl 动态），最多 3 张。
 */
function normalizeTicketImages() {
    $raw = getParam('images', []);
    if (is_string($raw)) $raw = json_decode($raw, true);
    if ($raw === null || $raw === '') $raw = [];
    if (!is_array($raw)) error('images 参数格式错误');
    $prefix = ticketImageAllowedPrefix();
    $out = [];
    foreach ($raw as $u) {
        if (!is_string($u)) error('图片地址格式错误');
        $u = trim($u);
        if ($u === '') continue;
        if (strpos($u, $prefix) !== 0) error('不支持的图片地址（仅接受自家图床）');
        $out[] = $u;
        if (count($out) >= ticketMaxImages()) break;
    }
    return $out;
}

function encodeTicketImages(array $list) {
    return json_encode(array_values($list), JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES);
}

function decodeTicketImages($raw) {
    if (!is_string($raw) || $raw === '') return [];
    $d = json_decode($raw, true);
    return is_array($d) ? $d : [];
}

/**
 * 上传工单附件图片：转存自家兰空图床，返回可直接引用的 URL。
 * 认证：管理后台 session 或用户 token（getAuthUser）。
 * 限制：仅 png/jpg（★ 2026-10-04 起按图片真实内容判定，不看文件名后缀）、单张 ≤2048K；同会话每分钟最多 12 次（防刷）。
 */
/**
 * ★ 清洗上传文件名（2026-10-04 任务4）
 * 全角句点→半角、零宽字符剔除、去老浏览器带的完整路径、去首尾空白。
 */
function sanitizeImageFileName($name) {
    // 全角/非法字符 -> 半角合法字符（Windows 会拒收含全角字符的文件名）
    $name = str_replace(array(
        "\xe3\x80\x8e",   // 全角句点
        "\xef\xbd\xa1",   // 半角浊点
        "\xe3\x80\x8f",   // 全角斜线
        "\xe2\x80\x8b",   // 零宽空格
        "\xe2\x80\x8c",   // 零宽非连接符
        "\xe2\x80\x8d",   // 零宽连接符
        "\xef\xbb\xbf",   // BOM
        "\xef\xbc\x8c",   // 全角 小于号
        "\xef\xbc\x9e",   // 全角 大于号
        "\xef\xbc\x9a",   // 全角 冒号
        "\xef\xbc\x9f",   // 全角 问号
        "\xef\xbc\x8a",   // 全角 星号
        "\xef\xbc\x87",   // 全角 双引号
        "\xef\xbc\x9c",   // 全角 竖线
        "\xef\xbc\xa0",   // 全角空格
    ), array(
        '.', '.', '/', '', '', '', '',
        '_', '_', '_', '_', '_', '_', '_', ' ',
    ), $name);
    // 老浏览器会带完整路径 C:\fakepath\a.png
    $name = str_replace('\\', '/', $name);
    $pos = strrpos($name, '/');
    if ($pos !== false) $name = substr($name, $pos + 1);
    return trim($name);
}

/** 后缀归一：jpeg / jpe / jfif -> jpg，其余转小写去点 */
function normalizeImageExt($ext) {
    $ext = strtolower(trim((string)$ext));
    $ext = str_replace('.', '', $ext);
    if (in_array($ext, array('jpeg', 'jpe', 'jfif', 'jif'), true)) return 'jpg';
    return $ext;
}

/**
 * 工单创建时的附件图：逐张校验 + 转存自家图床，返回可入库的 URL 列表（≤TICKET_MAX_IMAGES）。
 * 前端暂存 File 到本地，提交时以 FormData `images[]` 多文件上送；后端在此统一上传图床，
 * 避免「填单一半图片就进了图床 API」——只有真正点提交工单才转存。
 * 单张校验逻辑（错误码/文件名清洗/大小/真实格式/后缀归一）与 ticketUploadImage 完全一致。
 */

/**
 * 15m44n: GitHub 模式下的附件处理 —— 不上传图床，只取文件名（带 @gh: 前缀标记）。
 * 返回 ['@gh:附件图1:xxx.png', '@gh:附件图2:yy.png', ...]，供 ghSyncCreate 拼进 issue body。
 * 前端拿到 @gh: 开头的"URL"知道这是占位附件（非真实图床链接），渲染时显示为「附件名」而非图片。
 */
function ghTicketFileNames() {
    $cfg = loadImgJson();
    $maxImages = max(1, (int)($cfg['max_images'] ?? 3));
    // 兼容三种字段名（与 uploadTicketFiles 一致）
    $files = null;
    if (isset($_FILES['images[]']) && is_array($_FILES['images[]']) && !empty($_FILES['images[]']['name'])) {
        $files = $_FILES['images[]'];
    } elseif (isset($_FILES['images']) && is_array($_FILES['images'])) {
        $files = $_FILES['images'];
        if (!isset($files['name']) || !is_array($files['name'])) {
            $files = ['name' => [$files['name'] ?? ''], 'tmp_name' => [$files['tmp_name'] ?? ''], 'size' => [$files['size'] ?? 0], 'error' => [$files['error'] ?? UPLOAD_ERR_NO_FILE]];
        }
    } elseif (isset($_FILES['image']) && is_array($_FILES['image'])) {
        $f = $_FILES['image'];
        $files = ['name' => [$f['name'] ?? ''], 'tmp_name' => [$f['tmp_name'] ?? ''], 'size' => [$f['size'] ?? 0], 'error' => [$f['error'] ?? UPLOAD_ERR_NO_FILE]];
    }
    if (empty($files) || !is_array($files) || empty($files['name'])) return [];
    $out = [];
    $n = 0;
    for ($i = 0; $i < count($files['name']) && $n < $maxImages; $i++) {
        if ((int)($files['error'][$i] ?? UPLOAD_ERR_NO_FILE) === UPLOAD_ERR_NO_FILE) continue;
        $name = sanitizeImageFileName(basename((string)$files['name'][$i]));
        if ($name === '') $name = 'attachment';
        $out[] = '@gh:附件图' . (++$n) . ':' . $name;
    }
    return $out;
}

function uploadTicketFiles() {
    // 15m44j: 每次 ticketCreate 前懒重载 img.json（不缓存），读最大图片数量/最大大小/后缀格式
    $cfg = loadImgJson();
    if (empty($cfg['attach_enabled'])) {
        // 附件支持关 → 不接文件，走旧 JSON 路径（images 字段校验自家图床 URL）
        $GLOBALS['__ticket_dbg_uploaded'] = 0;
        $GLOBALS['__ticket_dbg_urls'] = normalizeTicketImages();
        return $GLOBALS['__ticket_dbg_urls'];
    }

    // ★ 15m44w（用户定调新架构）：GitHub 模式附件【走 git 推图片仓】，不走图床 API。
    //   imgrepo.模式 = true/GitHub 变体（不区分大小写）→ git仓模式：把图片 commit+push 到
    //   专用 imgrepo 仓，拿 raw.githubusercontent.com 链接（省服务器内存，用户原话）。
    //   imgrepo.模式 = false/img/图床/tuchuang → 图床模式：走 EasyImages2.0 拿真实 URL。
    //   git仓模式需 ticketId+title（建单后才有）→ 这里先收"待推文件"占位标记
    //   （@ghimgrepo:<临时路径>:<原文件名>），由 ticketCreate 入库后逐个 ghImgRepoPush 替换成 raw URL。
    if (!empty($cfg['gh_enabled']) && isset($cfg['imgrepo_mode']) && $cfg['imgrepo_mode'] === 'gh') {
        // 收集上传文件（暂不推仓，先校验存在 + 大小 + 后缀），返回占位标记
        $maxImages = max(1, (int)($cfg['max_images'] ?? 3));
        $maxBytes  = max(1, (int)($cfg['max_size_mb'] ?? 2)) * 1024 * 1024;
        $allowedExts = array_map('strtolower', (array)($cfg['allowed_exts'] ?? ['jpg','jpeg','png']));
        $files = null;
        if (isset($_FILES['images[]']) && is_array($_FILES['images[]']) && !empty($_FILES['images[]']['name'])) {
            $files = $_FILES['images[]'];
        } elseif (isset($_FILES['images']) && is_array($_FILES['images'])) {
            $files = $_FILES['images'];
            if (!isset($files['name']) || !is_array($files['name'])) {
                $files = ['name' => [$files['name'] ?? ''], 'tmp_name' => [$files['tmp_name'] ?? ''], 'size' => [$files['size'] ?? 0], 'error' => [$files['error'] ?? UPLOAD_ERR_NO_FILE]];
            }
        } elseif (isset($_FILES['image']) && is_array($_FILES['image'])) {
            $f = $_FILES['image'];
            $files = ['name' => [$f['name'] ?? ''], 'tmp_name' => [$f['tmp_name'] ?? ''], 'size' => [$f['size'] ?? 0], 'error' => [$f['error'] ?? UPLOAD_ERR_NO_FILE]];
        }
        if (empty($files) || !is_array($files) || empty($files['name'])) {
            $GLOBALS['__ticket_dbg_uploaded'] = 0;
            $GLOBALS['__ticket_dbg_urls'] = normalizeTicketImages();
            return $GLOBALS['__ticket_dbg_urls'];
        }
        $out = [];
        for ($i = 0; $i < count($files['name']) && count($out) < $maxImages; $i++) {
            if ((int)$files['error'][$i] !== UPLOAD_ERR_OK) {
                if ((int)$files['error'][$i] === UPLOAD_ERR_NO_FILE) continue;
                $msgs = [UPLOAD_ERR_INI_SIZE=>'图片超过服务器单文件大小上限',UPLOAD_ERR_FORM_SIZE=>'图片超过表单大小上限',
                          UPLOAD_ERR_PARTIAL=>'图片上传中断，请重试',UPLOAD_ERR_NO_TMP_DIR=>'服务器临时目录缺失',
                          UPLOAD_ERR_CANT_WRITE=>'服务器写入临时文件失败'];
                error(isset($msgs[(int)$files['error'][$i]]) ? $msgs[(int)$files['error'][$i]] : ('图片上传错误码 '.$files['error'][$i]));
            }
            $orig = sanitizeImageFileName(basename((string)$files['name'][$i]));
            $ext = strtolower(pathinfo($orig, PATHINFO_EXTENSION));
            if (!in_array($ext, $allowedExts, true)) {
                // git仓模式放宽：允许 png/jpg/jpeg/jpe/jfif/bmp/webp（图床模式才严格 getimagesize 校验真格式）
                $okExts = array_merge($allowedExts, ['jfif']);
                if (!in_array($ext, $okExts, true)) error('仅支持后缀 ' . implode(' / ', $allowedExts));
            }
            if ((int)$files['size'][$i] > $maxBytes) error('单张图不能超过 ' . round($maxBytes / 1048576, 1) . 'MB');
            // 临时文件复制到项目可控目录（避免 PHP 上传临时文件被清）
            $keepDir = dirname(__DIR__) . '/db/tmp_uploads';
            if (!is_dir($keepDir)) @mkdir($keepDir, 0755, true);
            $keepPath = $keepDir . '/' . date('Ymd_His') . '_' . mt_rand(1000, 9999) . '_' . $orig;
            if (!@copy($files['tmp_name'][$i], $keepPath)) error('附件暂存失败');
            // 占位标记：ticketCreate 入库后按 ticketId 调 ghImgRepoPush(keepPath, orig) 拿 raw URL
            $out[] = '@ghimgrepo:' . $keepPath . ':' . $orig;
        }
        $GLOBALS['__ticket_dbg_uploaded'] = count($out);
        $GLOBALS['__ticket_dbg_urls'] = $out;
        return $out;
    }

    // ★ 15m44v 变更（用户定调"附件要显示实际图片"）：
    //   非 git仓模式的 GitHub（imgrepo_mode=img）→ 附件走图床拿真实 URL。
    //   仅当图床没配（baseurl/key 空）时才回退 @gh: 文件名占位（玩家去 GitHub 手动传）。
    if (!empty($cfg['gh_enabled'])) {
        if ($cfg['baseurl'] === '' || $cfg['key'] === '' || !$cfg['attach_enabled']) {
            $out = ghTicketFileNames();
            $GLOBALS['__ticket_dbg_uploaded'] = count($out);
            $GLOBALS['__ticket_dbg_urls'] = $out;
            return $out;
        }
        // 图床可用：继续往下走（不 return），附件传图床拿真实 URL
    }
    $maxImages = max(1, (int)($cfg['max_images'] ?? 3));
    $maxBytes  = max(1, (int)($cfg['max_size_mb'] ?? 2)) * 1024 * 1024;
    $allowedExts = array_map('strtolower', (array)($cfg['allowed_exts'] ?? ['jpg','jpeg','png']));
    // 后缀归一：jpeg/jfif/jpe 归到 jpg；其他原样
    $extMap = ['jpg'=>'jpg','jpeg'=>'jpg','jpe'=>'jpg','jfif'=>'jpg','png'=>'png','gif'=>'gif','webp'=>'webp','bmp'=>'bmp'];

    // 15m44f：兼容三种字段名解析：'images[]'（标准）/ 'images'（PHP 8 可能解析成）/ 'image'（单文件兜底）
    $files = null;
    if (isset($_FILES['images[]']) && is_array($_FILES['images[]']) && !empty($_FILES['images[]']['name'])) {
        $files = $_FILES['images[]'];
    } elseif (isset($_FILES['images']) && is_array($_FILES['images'])) {
        $files = $_FILES['images'];
        if (!isset($files['name']) || !is_array($files['name'])) {
            $files = ['name' => [$files['name'] ?? ''], 'tmp_name' => [$files['tmp_name'] ?? ''], 'size' => [$files['size'] ?? 0], 'error' => [$files['error'] ?? UPLOAD_ERR_NO_FILE], 'full_name' => isset($files['full_name']) ? [$files['full_name']] : null];
        }
    } elseif (isset($_FILES['image']) && is_array($_FILES['image'])) {
        $f = $_FILES['image'];
        $files = ['name' => [$f['name'] ?? ''], 'tmp_name' => [$f['tmp_name'] ?? ''], 'size' => [$f['size'] ?? 0], 'error' => [$f['error'] ?? UPLOAD_ERR_NO_FILE]];
    }

    if (empty($files) || !is_array($files) || empty($files['name'])) {
        $GLOBALS['__ticket_dbg_uploaded'] = 0;
        $GLOBALS['__ticket_dbg_urls'] = normalizeTicketImages();
        return $GLOBALS['__ticket_dbg_urls'];
    }

    $names = $files['name'];
    $tmps  = $files['tmp_name'];
    $sizes = $files['size'];
    $errs  = $files['error'];

    $out = [];
    for ($i = 0; $i < count($names); $i++) {
        if ((int)$errs[$i] !== UPLOAD_ERR_OK) {
            $msgs = [
                UPLOAD_ERR_INI_SIZE   => '图片超过服务器单文件大小上限',
                UPLOAD_ERR_FORM_SIZE  => '图片超过表单大小上限',
                UPLOAD_ERR_PARTIAL    => '图片上传中断，请重试',
                UPLOAD_ERR_NO_FILE    => '未选择文件',
                UPLOAD_ERR_NO_TMP_DIR => '服务器临时目录缺失',
                UPLOAD_ERR_CANT_WRITE => '服务器写入临时文件失败',
            ];
            $code = (int)$errs[$i];
            if ($code === UPLOAD_ERR_NO_FILE) continue;
            error(isset($msgs[$code]) ? $msgs[$code] : ('图片上传错误码 ' . $code));
        }
        if (count($out) >= $maxImages) {
            error('附件图最多 ' . $maxImages . ' 张（img.json 配置）');
        }
        $orig = sanitizeImageFileName(basename((string)$names[$i]));
        if ((int)$sizes[$i] > $maxBytes) error('单张图不能超过 ' . round($maxBytes / 1048576, 1) . 'MB');
        if (!is_uploaded_file($tmps[$i])) error('非法上传');
        $info = @getimagesize($tmps[$i]);
        if ($info === false) error('无法识别的图片内容（请确认文件是 ' . implode('/', $allowedExts) . '）');
        $itype = (int)$info[2];
        if ($itype === IMAGETYPE_PNG)       $realExt = 'png';
        elseif ($itype === IMAGETYPE_JPEG) $realExt = 'jpg';
        elseif ($itype === IMAGETYPE_GIF)  $realExt = 'gif';
        elseif ($itype === IMAGETYPE_WEBP) $realExt = 'webp';
        elseif ($itype === IMAGETYPE_BMP)  $realExt = 'bmp';
        else error('仅支持 ' . implode(' / ', $allowedExts) . ' 格式');
        // 后缀白名单校验：真实格式必须在 img.json 允许的后缀里
        if (!in_array($realExt, $allowedExts, true)) {
            error('仅支持后缀 ' . implode(' / ', $allowedExts) . '（img.json 配置）');
        }
        $base = pathinfo($orig, PATHINFO_FILENAME);
        if ($base === '') $base = 'ticket_image';
        $orig = mb_substr($base, 0, 60) . '.' . $realExt;

        $r = ticketImageUpload($tmps[$i], $orig);
        if (empty($r['ok'])) error('图片上传失败: ' . (isset($r['msg']) && $r['msg'] !== '' ? $r['msg'] : '未知错误'));
        $out[] = $r['url'];
    }
    $GLOBALS['__ticket_dbg_uploaded'] = count($out);
    $GLOBALS['__ticket_dbg_urls'] = $out;
    return $out;
}


function ticketUploadImage() {
    getAuthUser();

    // 简单限流：同一会话 1 分钟内最多 12 张
    $now = time();
    $slot = isset($_SESSION['lsky_up']) && is_array($_SESSION['lsky_up']) ? $_SESSION['lsky_up'] : ['t' => 0, 'n' => 0];
    if ($now - (int)$slot['t'] > 60) $slot = ['t' => $now, 'n' => 0];
    if ((int)$slot['n'] >= 12) error('图片上传太频繁，请稍后再试');
    $slot['n']++;
    $_SESSION['lsky_up'] = $slot;

    if (empty($_FILES) || empty($_FILES['image'])) {
        error('未收到图片文件（表单字段名必须是 image）');
    }
    $f = $_FILES['image'];
    if ((int)$f['error'] !== UPLOAD_ERR_OK) {
        $msgs = [
            UPLOAD_ERR_INI_SIZE   => '图片超过服务器单文件大小上限',
            UPLOAD_ERR_FORM_SIZE  => '图片超过表单大小上限',
            UPLOAD_ERR_PARTIAL    => '图片上传中断，请重试',
            UPLOAD_ERR_NO_FILE    => '未选择文件',
            UPLOAD_ERR_NO_TMP_DIR => '服务器临时目录缺失',
            UPLOAD_ERR_CANT_WRITE => '服务器写入临时文件失败',
        ];
        $m = isset($msgs[$f['error']]) ? $msgs[$f['error']] : ('上传错误码 ' . $f['error']);
        error($m);
    }
    // 文件名清洗：全角句点→半角、去零宽字符、去首尾空白
    $orig = sanitizeImageFileName(basename((string)$f['name']));
    // 大小：≤2048K
    if ((int)$f['size'] > 2048 * 1024) error('图片不能超过 2048K');
    if (!is_uploaded_file($f['tmp_name'])) error('非法上传');
    // ★ 2026-10-04 修复：判定「是什么图」只看图片真实内容，不看文件名后缀。
    //   旧逻辑用 pathinfo 后缀判类型，导致 .jpeg / 全角句点 / 尾部空格 /
    //   无后缀的真实 png、jpg 全被误判成「不是 png/jpg 图片」。
    //   这里 getimagesize 认真实格式，防伪造后缀的安全目的依然成立。
    $info = @getimagesize($f['tmp_name']);
    if ($info === false) error('无法识别的图片内容（请确认文件确实是 png 或 jpg）');
    $itype = (int)$info[2];
    if ($itype === IMAGETYPE_PNG)       $realExt = 'png';
    elseif ($itype === IMAGETYPE_JPEG) $realExt = 'jpg';
    else error('仅支持 png / jpg 格式');
    // 后缀归一：jpeg/jpe/jfif 一律当 jpg
    $ext = normalizeImageExt(pathinfo($orig, PATHINFO_EXTENSION));
    // 用真实后缀重命名，去掉 .jpeg / 空格 / 全角点等乱七八糟的原名
    $base = pathinfo($orig, PATHINFO_FILENAME);
    if ($base === '') $base = 'ticket_image';
    $orig = mb_substr($base, 0, 60) . '.' . $realExt;

    $r = ticketImageUpload($f['tmp_name'], $orig);
    if (empty($r['ok'])) error('图片上传失败: ' . (isset($r['msg']) && $r['msg'] !== '' ? $r['msg'] : '未知错误'));

    success(['url' => $r['url'], 'thumbnail' => isset($r['thumb']) ? $r['thumb'] : $r['url']], '上传成功');
}

/**
 * 15m44l: 取工单关联的 GitHub access_token（按玩家名从 web_tickets.gh_access_token 读）。
 * 列不存在/空 → 返回 ''（调用方据此跳过同步，PHP 工单照常）。
 */
function ghTicketToken($player, $wantAnon = false) {
    // ★ 15m44z 第三部分+开关：匿名/实名共存开关。
    //   - $wantAnon=true（前端勾了匿名）且 appbot 可用且「匿名模式」开 → 走 appbot 匿名代发
    //     （issue 归属 bot，提单人信息只写正文+PHP后台，管理员可查）。
    //   - 「匿名模式」关（img.json gh_anon_mode=false）→ 一律实名：即使 appbot 配了也不匿名，
    //     强制走玩家 GitHub OAuth 授权建单。
    //   - 没勾匿名 / appbot 不可用 → 回退玩家 OAuth token（老逻辑）。
    $cfg = ghGetCfg();
    $anonModeOn = !isset($cfg['gh_anon_mode']) || $cfg['gh_anon_mode'] === true; // 缺省开
    if ($wantAnon && $anonModeOn && function_exists('ghAppBotReady') && ghAppBotReady()) {
        return ghAppInstallationToken();
    }
    // 实名路径：玩家 OAuth 授权 token
    $db = getDB();
    $playerToken = '';
    try {
        $st = $db->prepare("SELECT access_token FROM gh_auth_tokens WHERE player_name = :p AND access_token != '' ORDER BY updated_at DESC LIMIT 1");
        $st->bindValue(':p', $player, SQLITE3_TEXT);
        $row = $st->execute()->fetchArray(SQLITE3_ASSOC);
        if ($row && !empty($row['access_token'])) {
            $playerToken = (string)$row['access_token'];
        }
    } catch (\Throwable $e) {
        // 表还没建（玩家未授权过）→ playerToken 保持空，走下方 appbot 兜底
    }
    if ($playerToken !== '') {
        // ★ 12-29 修：玩家 token 可能已 401 失效（GitHub 撤销/过期）。
        //   验活一次；401/403 明确失效 → 走 appbot 兜底；网络/超时状态未知 → 保留 token（避免误杀有效 token）。
        try {
            if (function_exists('ghApiRequest')) {
                $v = ghApiRequest('GET', '/user?x=tokval_' . (int)microtime(true), null, $playerToken);
                $st = (int)($v['status'] ?? 0);
                if (in_array($st, [401, 403], true)) {
                    ghLog('ghTicketToken: player token 401/403 失效，降级 appbot player=' . $player . ' status=' . $st);
                    $playerToken = ''; // 让流程落到下方 appbot 兜底
                }
            }
        } catch (\Throwable $e) { /* 验活异常保留 token，交由 ghSyncCreate 报错 */ }
    }
    if ($playerToken !== '') {
        return $playerToken; // 玩家已 OAuth 授权且 token 有效 → 实名身份建单
    }
    // ★ 玩家未授权 GitHub 且未勾匿名 → 不再静默丢弃，用 appbot 机器人代发兜底。
    //   issue 归属 bot（gh_issue_owner=bot），提单人信息仍写入正文与 PHP 后台，管理员可查。
    //   这样"后台提交工单"即便没走 OAuth 也能同步到 GitHub，不再卡在内置工单不动。
    if ($anonModeOn && function_exists('ghAppBotReady') && ghAppBotReady()) {
        return ghAppInstallationToken();
    }
    return '';
}

/**
 * 15m44o: 按工单 ID 取「提报玩家」的 GitHub token。
 * 管理员/服务商回复/完结/驳回时没有自己的玩家 token，但可用工单提报者已授权的 token
 * 调 GitHub API（OAuth token 绑定的是提报玩家的 GitHub 账号，issue 在其名下创建/评论合理）。
 */
function ghTicketTokenByTicket($ticketId) {
    $db = getDB();
    try {
        $st = $db->prepare("SELECT requester FROM web_tickets WHERE id = :id LIMIT 1");
        $st->bindValue(':id', (int)$ticketId, SQLITE3_INTEGER);
        $row = $st->execute()->fetchArray(SQLITE3_ASSOC);
        if (!$row || empty($row['requester'])) return '';
        // ★ 15m44z 第三部分：按工单 issue 归属判定撤单/完结的 token 派发——
        //   - 工单所有人是机器人(gh_issue_owner=bot) → 撤单/完结交给机器人(appbot installation token)
        //   - 工单所有人是实名GitHub账号(gh_issue_owner=realname) → 保持现有逻辑(玩家 OAuth token)
        //   - 老工单/未记录归属 → 回退：匿名模式开且 appbot 可用→bot，否则玩家 token
        try {
            $stO = $db->prepare("SELECT gh_issue_owner FROM web_tickets WHERE id = :id LIMIT 1");
            $stO->bindValue(':id', (int)$ticketId, SQLITE3_INTEGER);
            $oRow = $stO->execute()->fetchArray(SQLITE3_ASSOC);
            $owner = $oRow ? (string)$oRow['gh_issue_owner'] : '';
        } catch (\Throwable $eO) { $owner = ''; }

        if ($owner === 'bot') {
            // 机器人建的单 → 撤/完结用 appbot token（对安装仓全权限）
            return (function_exists('ghAppBotReady') && ghAppBotReady()) ? ghAppInstallationToken() : '';
        }
        if ($owner === 'realname') {
            // 实名单 → 玩家 OAuth 授权 token（老逻辑，绝不走 bot）
            $cfg = ghGetCfg();
            $stT = $db->prepare("SELECT access_token FROM gh_auth_tokens WHERE player_name = :p AND access_token != '' ORDER BY updated_at DESC LIMIT 1");
            $stT->bindValue(':p', $row['requester'], SQLITE3_TEXT);
            $tRow = $stT->execute()->fetchArray(SQLITE3_ASSOC);
            return ($tRow && !empty($tRow['access_token'])) ? (string)$tRow['access_token'] : '';
        }
        // 老工单/未记录归属 → 回退匿名模式开则优先 bot
        $cfg = ghGetCfg();
        $anonModeOn = !isset($cfg['gh_anon_mode']) || $cfg['gh_anon_mode'] === true;
        return ghTicketToken($row['requester'], $anonModeOn);
    } catch (\Throwable $e) {
        return '';
    }
}

/**
 * 15m44r: 去重命中留痕（复用 gh_sync.log 写入器 ghLog；若未加载则静默）。
 * 用于定位"重复提交被拦截"的实际发生情况，便于核对 CF 卡顿场景。
 */
function ghLogDedup($player, $fingerprint, $existingTicketId) {
    if (function_exists('ghLog')) {
        ghLog('dedup hit: player=' . $player . ' hash=' . substr($fingerprint, 0, 12) . ' existing_ticket=' . $existingTicketId);
    }
}

function ticketCreate() {
    $info = requireWebToken();
    $player = $info['player'];

    $type = trim(getParam('type', ''));
    $title = trim(getParam('title', ''));
    $description = trim(getParam('description', ''));

    if (empty($type)) error('请选择工单类型');
    if (empty($title)) error('请输入工单标题');
    if (mb_strlen($title) > 100) error('标题不能超过100字');
    if (mb_strlen($description) > 5000) error('描述不能超过5000字');

    $validTypes = ['bug', 'help', 'report', 'apply', 'other'];
    if (!in_array($type, $validTypes)) error('无效的工单类型');

    $images = uploadTicketFiles();   // 附件图（≤3，来自 FormData 多文件或旧 JSON）

    $db = getDB();
    $now = time();

    // ★ 15m44r: 老库补 content_hash 列（去重指纹）。ticketListAll 的 lazy bootstrap 也补，双保险。
    try { $db->exec("ALTER TABLE web_tickets ADD COLUMN content_hash TEXT DEFAULT ''"); } catch (\Throwable $e) { /* 列已存在 */ }

    // ★ 15m44r: 同内容去重锁 —— 同一玩家短时间内（60s）提交完全相同内容的工单，
    //   只认第一单，后续返回已建单 ID。兜底 CF 卡顿导致用户"以为没反应"反复点提交
    //   造成重复建单（14:13 实测 19s 内连建 #16/#17 两个内容一致的工单）。
    //   指纹 = type + title + description + 附件文件名（不含随机 URL，避免同内容算出不同指纹）。
    $attachNames = [];
    foreach ((is_array($images) ? $images : []) as $iu) {
        if (is_string($iu)) {
            // @gh:附件图N:文件名 → 取冒号后的文件名；http(s) URL → 原样
            $attachNames[] = (strpos($iu, '@gh:') === 0) ? str_replace('@gh:', '', $iu) : $iu;
        }
    }
    sort($attachNames);
    $fingerprint = hash('sha1', $type . "\x1f" . $title . "\x1f" . $description . "\x1f" . implode("\x1f", $attachNames));
    $dedupWindow = 60;
    $dupStmt = $db->prepare("SELECT id, created_at FROM web_tickets WHERE requester = :player AND status IN ('submitted','replied') AND created_at >= :since ORDER BY created_at DESC LIMIT 1");
    $dupStmt->bindValue(':player', $player, SQLITE3_TEXT);
    $dupStmt->bindValue(':since', $now - $dedupWindow, SQLITE3_INTEGER);
    $dupRow = $dupStmt->execute()->fetchArray(SQLITE3_ASSOC);
    if ($dupRow) {
        // 候选重复单：再按指纹比对它的 content_hash（老单没指纹则回退比标题+描述）
        $dupHash = $dupRow['content_hash'] ?? '';
        $isDup = ($dupHash !== '' && $dupHash === $fingerprint);
        if (!$isDup && $dupHash === '') {
            // 老单无指纹列值 → 退化：同 60s 内同玩家同标题同描述即判重
            $dupFull = $db->prepare("SELECT title, description, images FROM web_tickets WHERE id = :id");
            $dupFull->bindValue(':id', $dupRow['id'], SQLITE3_INTEGER);
            $df = $dupFull->execute()->fetchArray(SQLITE3_ASSOC);
            if ($df && $df['title'] === $title && $df['description'] === $description) {
                $isDup = true;
            }
        }
        if ($isDup) {
            ghLogDedup($player, $fingerprint, (int)$dupRow['id']);
            success(['id' => (int)$dupRow['id'], 'images' => decodeTicketImages($dupRow['images'] ?? null), 'gh_synced' => false, 'dedup' => true], '相同工单已提交，请勿重复提交');
        }
    }

    $db->exec('BEGIN IMMEDIATE');
    try {
        $stmt = $db->prepare("INSERT INTO web_tickets (type, status, requester, title, description, images, content_hash, created_at, updated_at) VALUES (:type, 'submitted', :player, :title, :desc, :images, :hash, :now, :now)");
        $stmt->bindValue(':type', $type, SQLITE3_TEXT);
        $stmt->bindValue(':player', $player, SQLITE3_TEXT);
        $stmt->bindValue(':title', $title, SQLITE3_TEXT);
        $stmt->bindValue(':desc', $description, SQLITE3_TEXT);
        $stmt->bindValue(':images', encodeTicketImages($images), SQLITE3_TEXT);
        $stmt->bindValue(':hash', $fingerprint, SQLITE3_TEXT);
        $stmt->bindValue(':now', $now, SQLITE3_INTEGER);
        $stmt->execute();
        $ticketId = $db->lastInsertRowID();
        $db->exec('COMMIT');
    } catch (Exception $e) {
        $db->exec('ROLLBACK');
        // ★ 兜底：老库无 content_hash 列时回退老 INSERT（不破坏兼容）
        try {
            $db->exec('BEGIN IMMEDIATE');
            $stmt2 = $db->prepare("INSERT INTO web_tickets (type, status, requester, title, description, images, created_at, updated_at) VALUES (:type, 'submitted', :player, :title, :desc, :images, :now, :now)");
            $stmt2->bindValue(':type', $type, SQLITE3_TEXT);
            $stmt2->bindValue(':player', $player, SQLITE3_TEXT);
            $stmt2->bindValue(':title', $title, SQLITE3_TEXT);
            $stmt2->bindValue(':desc', $description, SQLITE3_TEXT);
            $stmt2->bindValue(':images', encodeTicketImages($images), SQLITE3_TEXT);
            $stmt2->bindValue(':now', $now, SQLITE3_INTEGER);
            $stmt2->execute();
            $ticketId = $db->lastInsertRowID();
            $db->exec('COMMIT');
        } catch (Exception $e2) {
            $db->exec('ROLLBACK');
            error('创建失败: ' . $e2->getMessage());
        }
    }

    // 15m44f 诊断日志（success 前写）
    $GLOBALS['__ticket_dbg_player'] = $player;
    $GLOBALS['__ticket_dbg_type'] = $type;
    $GLOBALS['__ticket_dbg_title'] = $title;
    $GLOBALS['__ticket_dbg_urls'] = $images;
    writeTicketCreateDebug();

    // ★ 15m44w: git仓模式附件推仓拿 raw URL —— 入库后逐个把 @ghimgrepo: 占位换成 raw 链接。
    //   此时已有 ticketId+title，调 ghImgRepoPush 推图到 imgrepo 仓，更新 images（写库+同步issue 都用）。
    if (is_array($images) && count(array_filter($images, function($u) { return is_string($u) && strpos($u, '@ghimgrepo:') === 0; })) > 0) {
        $resolved = [];
        foreach ($images as $u) {
            if (is_string($u) && strpos($u, '@ghimgrepo:') === 0) {
                // @ghimgrepo:<临时路径>:<原文件名>
                $parts = explode(':', $u, 3);
                $tmp = isset($parts[1]) ? $parts[1] : '';
                $orig = isset($parts[2]) ? $parts[2] : 'attachment';
                $r = function_exists('ghImgRepoPush') ? ghImgRepoPush($player, $ticketId, $title, $tmp, $orig) : ['ok' => false];
                if (!empty($r['ok'])) {
                    $resolved[] = $r['url'];   // raw.githubusercontent.com 链接
                } else {
                    // ★ 12-28 修复：git仓推送失败 → 回退图床（EasyImages）拿真实 URL，避免把占位符写进 issue
                    $fallbackOk = false;
                    if (is_file($tmp) && function_exists('easyUploadFile')) {
                        $fr = easyUploadFile($tmp, $orig, true); // force=true 不受 gh_type 互斥限制
                        if (!empty($fr['ok'])) {
                            $resolved[] = $fr['url'];
                            $fallbackOk = true;
                            if (function_exists('ghLog')) ghLog('imgrepo→图床回退成功 ticket=' . $ticketId . ' url=' . $fr['url']);
                        }
                    }
                    if (!$fallbackOk && is_file($tmp)) {
                        // ★ 12-28 三级兜底：GitHub+图床均失败 → 存本地 ./issue/ 目录，图片永不丢失
                        //   命名：YmdHis_玩家名.原扩展名，如 202612281805youpaishidifu.png
                        $issueDir = __DIR__ . '/../issue/';
                        if (!is_dir($issueDir)) @mkdir($issueDir, 0755, true);
                        $ext = strtolower(pathinfo($orig, PATHINFO_EXTENSION));
                        if ($ext === '' || strlen($ext) > 5) $ext = 'png';
                        $localName = date('YmdHis') . $player . '.' . $ext;
                        $localPath = $issueDir . $localName;
                        if (@copy($tmp, $localPath)) {
                            $resolved[] = '@local:' . $localName;
                            if (function_exists('ghLog')) ghLog('imgrepo+图床失败→本地兜底 ticket=' . $ticketId . ' file=' . $localName);
                            $fallbackOk = true;
                        }
                    }
                    if (!$fallbackOk) {
                        // 全部失败（含本地写入）→ 落 @gh: 占位（最坏情况，让玩家手动传）
                        if (function_exists('ghLog')) ghLog('imgrepo+图床+本地均失败，落占位 ticket=' . $ticketId . ' orig=' . $orig);
                        $resolved[] = '@gh:附件图' . (count($resolved) + 1) . ':' . $orig;
                    }
                }
                @unlink($tmp); // 清临时文件
            } else {
                $resolved[] = $u;
            }
        }
        $images = $resolved;
        // 回写工单 images（建单时存的是 @ghimgrepo: 占位，现在换成 raw URL）
        try {
            $upd = $db->prepare("UPDATE web_tickets SET images = :imgs WHERE id = :id");
            $upd->bindValue(':imgs', encodeTicketImages($images), SQLITE3_TEXT);
            $upd->bindValue(':id', $ticketId, SQLITE3_INTEGER);
            $upd->execute();
        } catch (\Throwable $e) { /* 回写失败不阻塞 */ }
        $GLOBALS['__ticket_dbg_urls'] = $images;
    }

    // 15m44l: 同步 GitHub issue（非阻塞：失败不影响 PHP 工单入库；未授权/未配置则跳过）
    // ★ 15m44z 第三部分+开关：anon=1 → 匿名工单（appbot 代发，需匿名模式开+appbot 可用）；
    //   否则实名（玩家 OAuth 授权）。匿名模式关时 gh 模式强制实名（ghTicketToken 内判）。
    $wantAnon = (isset($_GET['anon']) && trim((string)$_GET['anon']) === '1');
    $ghToken = ghTicketToken($player, $wantAnon);
    $ghSyncOk = ghSyncCreate($ticketId, $player, $title, $description, $images, $ghToken, $wantAnon);
    // ★ 11/27 建单→打「待处理」标（img.json 刚建单键）；非阻塞，失败不影响工单入库
    try {
        if ($ghSyncOk) ghSyncLabel($ticketId, 'create', $ghToken);
    } catch (\Throwable $ignored) {}

    success(['id' => $ticketId, 'images' => $images, 'gh_synced' => (bool)$ghSyncOk], '工单提交成功');
}

// 15m44f 诊断日志：ticketCreate 在 success 前把关键诊断信息写到 /plugin/ticket_debug.log
//   排查"前端提交带 images[] 多文件，但图床 EasyImages 后台没收到"的根因：
//   - _FILES_keys: 实际收到的 $_FILES 顶层键（区分 'images[]' vs 'images' vs 空）
//   - uploaded: 本次实际转存图床成功的图片数
//   - img_urls: 写库的 image URL 列表
//   - content_type: 请求 Content-Type（区分 FormData multipart vs JSON）
//   日志 1 天自动删除，避免磁盘堆积。
function writeTicketCreateDebug() {
    $logDir = dirname(__DIR__);
    $logFile = $logDir . '/ticket_debug.log';
    // 清理 1 天前的日志
    if (is_dir($logDir)) {
        $cut = time() - 86400;
        foreach (glob($logDir . '/ticket_debug_*.log') as $old) {
            if (file_exists($old) && filemtime($old) < $cut) @unlink($old);
        }
    }
    $ts = date('Ymd_His');
    $line = json_encode([
        'ts' => $ts,
        'player' => $GLOBALS['__ticket_dbg_player'] ?? '',
        'content_type' => $_SERVER['CONTENT_TYPE'] ?? ($_SERVER['HTTP_CONTENT_TYPE'] ?? ''),
        'files_keys' => array_keys((array)$_FILES),
        'files_detail' => array_map(function($k) {
            $f = $_FILES[$k];
            return [
                'name' => is_array($f['name'] ?? null) ? array_map('basename', $f['name']) : ($f['name'] ?? ''),
                'error' => $f['error'] ?? null,
                'size' => $f['size'] ?? null,
            ];
        }, array_keys((array)$_FILES)),
        'uploaded_count' => $GLOBALS['__ticket_dbg_uploaded'] ?? 0,
        'img_urls' => $GLOBALS['__ticket_dbg_urls'] ?? [],
        'type' => $GLOBALS['__ticket_dbg_type'] ?? '',
        'title' => $GLOBALS['__ticket_dbg_title'] ?? '',
    ], JSON_UNESCAPED_UNICODE);
    @file_put_contents($logFile, $line . "\n", FILE_APPEND | LOCK_EX);
}

function ticketMyList() {
    $info = requireWebToken();
    $player = $info['player'];
    $db = getDB();
    
    $status = getParam('status', '');
    $page = max(1, (int)getParam('page', 1));
    $limit = 20;
    $offset = ($page - 1) * $limit;
    
    $where = "WHERE requester = :player";
    $params = [':player' => $player];
    
    if ($status && $status !== 'all') {
        $where .= " AND status = :status";
        $params[':status'] = $status;
    }
    
    $countStmt = $db->prepare("SELECT COUNT(*) as total FROM web_tickets $where");
    foreach ($params as $k => $v) $countStmt->bindValue($k, $v, SQLITE3_TEXT);
    $total = $countStmt->execute()->fetchArray(SQLITE3_ASSOC)['total'];
    
    $stmt = $db->prepare("SELECT * FROM web_tickets $where ORDER BY created_at DESC LIMIT :limit OFFSET :offset");
    foreach ($params as $k => $v) $stmt->bindValue($k, $v, SQLITE3_TEXT);
    $stmt->bindValue(':limit', $limit, SQLITE3_INTEGER);
    $stmt->bindValue(':offset', $offset, SQLITE3_INTEGER);
    $result = $stmt->execute();
    
    $list = [];
    while ($row = $result->fetchArray(SQLITE3_ASSOC)) {
        // ★ 15m44p: 列表视图 images 必须解码成数组，与 ticketDetail 对齐。
        //   旧版列表直接返回原始 JSON 字符串，前端 applyTicketImgs(desc, images)
        //   收到的是字符串而非数组 → [图片N] 占位符替换不到、@gh: 附件名渲染不出来
        //   （用户实测「附件还是不对」的根因）。
        $row['images'] = decodeTicketImages(isset($row['images']) ? $row['images'] : null);
        $list[] = $row;
    }
    
    success([
        'list' => $list,
        'total' => (int)$total,
        'page' => $page,
        'pages' => ceil($total / $limit)
    ]);
}

function ticketDetail() {
    $id = (int)getParam('id', 0);
    if ($id <= 0) error('无效的工单ID');

    $db = getDB();
    $stmt = $db->prepare("SELECT * FROM web_tickets WHERE id = :id");
    $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
    $row = $stmt->execute()->fetchArray(SQLITE3_ASSOC);
    if (!$row) error('工单不存在');

    // 权限检查：管理员可以直接查看，普通用户只能看自己的工单
    if (isAdminLoggedIn()) {
        // 管理员，直接放行
    } else {
        $info = requireWebToken();
        $player = $info['player'];
        if ($row['requester'] !== $player && $row['assigned_to'] !== $player) {
            error('无权查看此工单');
        }
    }

    // 获取回复列表
    $replies = getTicketReplies($id);

    $row['replies'] = $replies;
    // 附件图：老库/老工单没有 images 列时兜底为空数组
    $row['images'] = decodeTicketImages(isset($row['images']) ? $row['images'] : null);
    success($row);
}

function ticketReply() {
    $info = requireWebToken();
    $player = $info['player'];
    $id = (int)getParam('id', 0);
    $message = trim(getParam('message', ''));

    if ($id <= 0) error('无效的工单ID');
    if (empty($message) && empty($_FILES)) error('回复内容不能为空');
    if (mb_strlen($message) > 5000) error('回复内容不能超过5000字');

    $db = getDB();

    // 检查工单状态和权限
    $stmt = $db->prepare("SELECT * FROM web_tickets WHERE id = :id");
    $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
    $ticket = $stmt->execute()->fetchArray(SQLITE3_ASSOC);
    if (!$ticket) error('工单不存在');
    if ($ticket['requester'] !== $player) error('只能回复自己的工单');
    // ★ 15m44w 续7（#43 实锤）：终态(completed/withdrawn/rejected)一律禁止玩家再回复。
    if (in_array($ticket['status'], ['withdrawn', 'rejected', 'completed'])) error('该工单已关闭，无法回复');

    // ★ 12-28：回复附件上传（复用建单三级兜底链）
    $replyImages = [];
    $replyHasFiles = isset($_FILES['images[]']) || isset($_FILES['images']) || isset($_FILES['image']);
    if ($replyHasFiles) {
        $cfg = loadImgJson();
        $maxImages = max(1, (int)($cfg['max_images'] ?? 3));
        $maxBytes  = max(1, (int)($cfg['max_size_mb'] ?? 2)) * 1024 * 1024;
        $allowedExts = array_map('strtolower', (array)($cfg['allowed_exts'] ?? ['jpg','jpeg','png']));

        // 兼容三种字段名（与 uploadTicketFiles 一致）
        $files = null;
        if (isset($_FILES['images[]']) && is_array($_FILES['images[]']) && !empty($_FILES['images[]']['name'])) {
            $files = $_FILES['images[]'];
        } elseif (isset($_FILES['images']) && is_array($_FILES['images'])) {
            $files = $_FILES['images'];
            if (!isset($files['name']) || !is_array($files['name'])) {
                $files = ['name' => [$files['name'] ?? ''], 'tmp_name' => [$files['tmp_name'] ?? ''], 'size' => [$files['size'] ?? 0], 'error' => [$files['error'] ?? UPLOAD_ERR_NO_FILE]];
            }
        } elseif (isset($_FILES['image']) && is_array($_FILES['image'])) {
            $f = $_FILES['image'];
            $files = ['name' => [$f['name'] ?? ''], 'tmp_name' => [$f['tmp_name'] ?? ''], 'size' => [$f['size'] ?? 0], 'error' => [$f['error'] ?? UPLOAD_ERR_NO_FILE]];
        }

        if (!empty($files) && is_array($files) && !empty($files['name'])) {
            $names = $files['name']; $tmps = $files['tmp_name'];
            $sizes = $files['size']; $errs = $files['error'];
            for ($i = 0; $i < count($names); $i++) {
                if ((int)$errs[$i] !== UPLOAD_ERR_OK) {
                    if ((int)$errs[$i] === UPLOAD_ERR_NO_FILE) continue;
                    $msgs = [UPLOAD_ERR_INI_SIZE=>'图片超过服务器单文件大小上限',UPLOAD_ERR_FORM_SIZE=>'图片超过表单大小上限',
                              UPLOAD_ERR_PARTIAL=>'图片上传中断，请重试',UPLOAD_ERR_NO_TMP_DIR=>'服务器临时目录缺失',
                              UPLOAD_ERR_CANT_WRITE=>'服务器写入临时文件失败'];
                    error(isset($msgs[(int)$errs[$i]]) ? $msgs[(int)$errs[$i]] : ('图片上传错误码 '.$errs[$i]));
                }
                if (count($replyImages) >= $maxImages) break;
                $orig = sanitizeImageFileName(basename((string)$names[$i]));
                $ext = strtolower(pathinfo($orig, PATHINFO_EXTENSION));
                if (!in_array($ext, $allowedExts, true)) {
                    $okExts = array_merge($allowedExts, ['jfif']);
                    if (!in_array($ext, $okExts, true)) error('仅支持后缀 ' . implode(' / ', $allowedExts));
                }
                if ((int)$sizes[$i] > $maxBytes) error('单张图不能超过 ' . round($maxBytes / 1048576, 1) . 'MB');
                if (!is_uploaded_file($tmps[$i])) error('非法上传');

                // 三级兜底链：GitHub 图仓 → 图床 → 本地 ./issue/
                $tmpKeepDir = dirname(__DIR__) . '/db/tmp_replies';
                if (!is_dir($tmpKeepDir)) @mkdir($tmpKeepDir, 0755, true);
                $tmpKeepPath = $tmpKeepDir . '/' . date('Ymd_His') . '_' . mt_rand(1000, 9999) . '_' . $orig;
                if (!@copy($tmps[$i], $tmpKeepPath)) error('附件暂存失败');

                $resolved = '';
                // ① GitHub 图仓
                if (!empty($cfg['gh_enabled']) && isset($cfg['imgrepo_mode']) && $cfg['imgrepo_mode'] === 'gh') {
                    try {
                        if (function_exists('ghImgRepoPush')) {
                            // 签名：ghImgRepoPush($player, $ticketId, $title, $tmpPath, $origName) → 返回 ['ok'=>, 'url'=>]
                            $pushTitle = isset($ticket['title']) ? $ticket['title'] : ('工单#' . $id);
                            $pushed = ghImgRepoPush($player, $id, $pushTitle, $tmpKeepPath, $orig);
                            if (!empty($pushed['ok']) && !empty($pushed['url'])) $resolved = $pushed['url'];
                        }
                    } catch (\Throwable $ignored) {}
                }
                // ② 图床
                if ($resolved === '' && function_exists('easyUploadFile')) {
                    $fr = easyUploadFile($tmpKeepPath, $orig, true);
                    if (!empty($fr['ok'])) $resolved = $fr['url'];
                }
                // ③ 本地 ./issue/
                if ($resolved === '') {
                    $issueDir = __DIR__ . '/../issue/';
                    if (!is_dir($issueDir)) @mkdir($issueDir, 0755, true);
                    $localName = date('YmdHis') . $player . '.' . $ext;
                    if (@copy($tmpKeepPath, $issueDir . $localName)) {
                        $resolved = '@local:' . $localName;
                    }
                }
                // ④ 兜底占位（全失败）
                if ($resolved === '') {
                    $resolved = '@gh:附件图' . (count($replyImages) + 1) . ':' . $orig;
                }
                $replyImages[] = $resolved;
                @unlink($tmpKeepPath);
            }
        }
    }

    $now = time();
    $db->exec('BEGIN IMMEDIATE');
    try {
        // 确保 images 列存在
        try {
            $db->exec("ALTER TABLE web_ticket_replies ADD COLUMN images TEXT DEFAULT ''");
        } catch (Exception $e) { /* 列已存在 */ }

        // ★ 15m44w 续7（用户实锤·连点漏发）：后端兜底去重。
        $dup = $db->prepare("SELECT COUNT(*) AS cnt FROM web_ticket_replies WHERE ticket_id = :id AND sender = :s AND role = 'user' AND message = :m AND created_at > :t0");
        $dup->bindValue(':id', $id, SQLITE3_INTEGER);
        $dup->bindValue(':s', $player, SQLITE3_TEXT);
        $dup->bindValue(':m', $message, SQLITE3_TEXT);
        $dup->bindValue(':t0', $now - 5, SQLITE3_INTEGER);
        $dupRow = $dup->execute()->fetchArray(SQLITE3_ASSOC);
        $dupCnt = $dupRow ? (int)(isset($dupRow['cnt']) ? $dupRow['cnt'] : array_values($dupRow)[0]) : 0;
        if ($dupCnt > 0) {
            $db->exec('ROLLBACK');
            error('回复已提交，请勿重复发送');
        }
        // 插入回复（带附件图）
        $imagesJson = !empty($replyImages) ? json_encode($replyImages, JSON_UNESCAPED_UNICODE) : '';
        $stmt = $db->prepare("INSERT INTO web_ticket_replies (ticket_id, sender, role, message, images, created_at) VALUES (:tid, :sender, 'user', :msg, :imgs, :now)");
        $stmt->bindValue(':tid', $id, SQLITE3_INTEGER);
        $stmt->bindValue(':sender', $player, SQLITE3_TEXT);
        $stmt->bindValue(':msg', $message, SQLITE3_TEXT);
        $stmt->bindValue(':imgs', $imagesJson, SQLITE3_TEXT);
        $stmt->bindValue(':now', $now, SQLITE3_INTEGER);
        $stmt->execute();

        // 更新工单状态为已回复
        $stmt = $db->prepare("UPDATE web_tickets SET status = 'replied', updated_at = :now WHERE id = :id");
        $stmt->bindValue(':now', $now, SQLITE3_INTEGER);
        $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
        $stmt->execute();

        $db->exec('COMMIT');
    } catch (Exception $e) {
        $db->exec('ROLLBACK');
        error('回复失败');
    }

    // 15m44l: 同步 GitHub issue 评论（非阻塞，未授权/未配置/无对应issue则跳过）
    // 15m44s 新功能：用户回单 → 打「已回复」label
    $ghSyncOk = false; $ghLabel = false;
    try {
        // ★ 15m44z 第三部分：回复按工单 issue 归属派发——bot 建的单→机器人代发评论，
        //   实名单→玩家 OAuth token（老逻辑）。ghTicketTokenByTicket 内部按 gh_issue_owner 判。
        $ghToken = ghTicketTokenByTicket($id);
        // ★ 15m44z 第三部分：bot 工单 + 玩家 OAuth token 不匹配（ghTicketTokenByTicket 回退
        //   到 ghTicketToken 时，gh_issue_owner 未记录但匿名模式开→走 bot 路径拿 ghs_ token；
        //   若拿到的还是 gho_/ghp_ 玩家 token 但工单归属 bot，说明 token 不匹配→ 静默跳过
        //   评论推送（不暴露玩家名字）。
        if (strpos($ghToken, 'gho_') === 0 || strpos($ghToken, 'ghp_') === 0) {
            try {
                $dbGh = getDB();
                $stO = $dbGh->prepare("SELECT gh_issue_owner FROM web_tickets WHERE id = :id LIMIT 1");
                $stO->bindValue(':id', $id, SQLITE3_INTEGER);
                $oRow = $stO->execute()->fetchArray(SQLITE3_ASSOC);
                $owner = ($oRow && isset($oRow['gh_issue_owner'])) ? (string)$oRow['gh_issue_owner'] : '';
                if ($owner === 'bot') {
                    // bot 工单但拿到玩家 token → 归属不匹配，静默跳过（避免暴露玩家名）
                    ghLog('reply skipped: bot ticket with player token ticket=' . $id);
                    success(['gh_synced' => false, 'gh_label' => false], '回复成功');
                    return;
                }
            } catch (\Throwable $ignored) {}
        }
        $ghSyncOk = ghSyncReply($id, $message, $ghToken, $player, false, $replyImages);
        // ★ 12-29 修复：玩家 OAuth token 失效（Bad credentials）时回退到 bot/admin 代发 token 重试，
        //   避免"Web 回复成功但 GitHub issue #42 看不到评论"。
        if (!$ghSyncOk) {
            $botToken = function_exists('ghAdminBotToken') ? ghAdminBotToken($id) : '';
            if ($botToken !== '' && $botToken !== $ghToken) {
                ghLog('reply retry with bot token ticket=' . $id);
                $ghSyncOk = ghSyncReply($id, $message, $botToken, $player, false, $replyImages);
                if ($ghSyncOk) $ghToken = $botToken;
            }
        }
        $ghLabel = ghSyncLabel($id, 'user_reply', $ghToken);
    } catch (\Throwable $ignored) { $ghSyncOk = false; $ghLabel = false; }

    success(['gh_synced' => (bool)$ghSyncOk, 'gh_label' => (bool)$ghLabel], '回复成功');
}

function ticketWithdraw() {
    $info = requireWebToken();
    $player = $info['player'];
    $id = (int)getParam('id', 0);
    
    if ($id <= 0) error('无效的工单ID');
    
    $db = getDB();
    $stmt = $db->prepare("SELECT * FROM web_tickets WHERE id = :id");
    $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
    $ticket = $stmt->execute()->fetchArray(SQLITE3_ASSOC);
    if (!$ticket) error('工单不存在');
    if ($ticket['requester'] !== $player) error('无权操作此工单');
    if (in_array($ticket['status'], ['completed', 'withdrawn', 'rejected'])) error('该工单已关闭');
    
    $db->exec('BEGIN IMMEDIATE');
    try {
        $stmt = $db->prepare("UPDATE web_tickets SET status = 'withdrawn', updated_at = :now WHERE id = :id");
        $stmt->bindValue(':now', time(), SQLITE3_INTEGER);
        $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
        $stmt->execute();
        $db->exec('COMMIT');
    } catch (Exception $e) {
        $db->exec('ROLLBACK');
        error('撤销失败');
    }

    // 15m44s 新功能：撤单 → GitHub issue 打「已撤销」label + 关 issue（state_reason=not_planned）
    $ghLabel = false; $ghClosed = false;
    try {
        // ★ 15m44z 第三部分：撤销按工单 issue 归属派发——bot 建的单→机器人代发撤/关，
        //   实名单→玩家 OAuth token（老逻辑）。
        $tk = ghTicketTokenByTicket($id);
        $ghLabel = ghSyncLabel($id, 'withdraw', $tk);
        $ghClosed = ghSyncClose($id, 'rejected', $tk, $player);
    } catch (\Throwable $ignored) {}

    success(['gh_label' => (bool)$ghLabel, 'gh_closed' => (bool)$ghClosed], '工单已撤销');
}

// ===== 管理员端 =====

function ticketListAll() {
    requireAdmin();
    $db = getDB();

    // 兜底建表（服务器core.php可能版本旧）
    try {
        $db->exec("CREATE TABLE IF NOT EXISTS web_tickets (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            type TEXT NOT NULL,
            status TEXT DEFAULT 'submitted',
            requester TEXT NOT NULL,
            assigned_to TEXT DEFAULT '',
            title TEXT NOT NULL,
            description TEXT DEFAULT '',
            images TEXT DEFAULT '[]',
            reject_reason TEXT DEFAULT '',
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            gh_issue_number TEXT DEFAULT ''
        )");
        // ★ 迁移：老库补 images 列（工单附件图 URL 数组 JSON）
        try {
            $db->exec("ALTER TABLE web_tickets ADD COLUMN images TEXT DEFAULT '[]'");
        } catch (Exception $e) { /* 列已存在 */ }
        // ★ 15m44l/m GitHub issue 双向同步：老库补 gh_issue_number 列
        //   （授权 access_token 存独立表 gh_auth_tokens，不污染 web_tickets）
        try {
            $db->exec("ALTER TABLE web_tickets ADD COLUMN gh_issue_number TEXT DEFAULT ''");
        } catch (Exception $e) { /* 列已存在 */ }
        // ★ 15m44r: 老库补 content_hash 列（同内容去重指纹）
        try {
            $db->exec("ALTER TABLE web_tickets ADD COLUMN content_hash TEXT DEFAULT ''");
        } catch (Exception $e) { /* 列已存在 */ }
        $db->exec("CREATE TABLE IF NOT EXISTS web_ticket_replies (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            ticket_id INTEGER NOT NULL,
            sender TEXT NOT NULL,
            role TEXT DEFAULT 'user',
            message TEXT NOT NULL,
            created_at INTEGER NOT NULL
        )");
        // ★ 12-28：老库补 images 列（回复附件图 URL 列表，JSON 数组）
        try {
            $db->exec("ALTER TABLE web_ticket_replies ADD COLUMN images TEXT DEFAULT ''");
        } catch (Exception $e) { /* 列已存在 */ }
        $db->exec("CREATE INDEX IF NOT EXISTS idx_wt_requester ON web_tickets(requester)");
        $db->exec("CREATE INDEX IF NOT EXISTS idx_wt_status ON web_tickets(status)");
        $db->exec("CREATE INDEX IF NOT EXISTS idx_wt_assigned ON web_tickets(assigned_to)");
        $db->exec("CREATE INDEX IF NOT EXISTS idx_wtr_ticket ON web_ticket_replies(ticket_id)");
    } catch (\Throwable $e) {
        error('工单表初始化失败: ' . $e->getMessage());
    }

    try {
    $status = getParam('status', 'all');
    $page = max(1, (int)getParam('page', 1));
    $search = trim(getParam('search', ''));
    $limit = 20;
    $offset = ($page - 1) * $limit;

    $where = "WHERE 1=1";
    $params = [];

    if ($status && $status !== 'all') {
        $where .= " AND status = :status";
        $params[':status'] = $status;
    }
    if ($search) {
        $where .= " AND (requester LIKE :search OR title LIKE :search2)";
        $params[':search'] = "%$search%";
        $params[':search2'] = "%$search%";
    }

    $countStmt = $db->prepare("SELECT COUNT(*) as total FROM web_tickets $where");
    foreach ($params as $k => $v) $countStmt->bindValue($k, $v, SQLITE3_TEXT);
    $total = $countStmt->execute()->fetchArray(SQLITE3_ASSOC)['total'];

    $stmt = $db->prepare("SELECT * FROM web_tickets $where ORDER BY created_at DESC LIMIT :limit OFFSET :offset");
    foreach ($params as $k => $v) $stmt->bindValue($k, $v, SQLITE3_TEXT);
    $stmt->bindValue(':limit', $limit, SQLITE3_INTEGER);
    $stmt->bindValue(':offset', $offset, SQLITE3_INTEGER);
    $result = $stmt->execute();

    $list = [];
    while ($row = $result->fetchArray(SQLITE3_ASSOC)) {
        // ★ 15m44p: 列表视图 images 必须解码成数组（同 ticketMyList），与 ticketDetail 对齐
        $row['images'] = decodeTicketImages(isset($row['images']) ? $row['images'] : null);
        $list[] = $row;
    }

    // 统计各状态数量
    $stats = [];
    foreach (['submitted', 'replied', 'completed', 'withdrawn', 'rejected'] as $s) {
        $cnt = $db->querySingle("SELECT COUNT(*) FROM web_tickets WHERE status = '$s'");
        $stats[$s] = (int)$cnt;
    }
    $stats['all'] = (int)$db->querySingle("SELECT COUNT(*) FROM web_tickets");

    success([
        'list' => $list,
        'total' => (int)$total,
        'page' => $page,
        'pages' => ceil($total / $limit),
        'stats' => $stats
    ]);
    } catch (\Throwable $e) {
        error('查询工单失败: ' . $e->getMessage());
    }
}

/**
 * 切回 GitHub 模式时，把此前在「内置工单/未授权」状态下创建、尚未同步到 GitHub 的工单补推。
 * 判定：gh_issue_number 为空（从未建过 issue）+ 未关闭（completed/withdrawn/rejected 跳过）。
 * 用 ghAdminBotToken 的 token 代发（① 管理员 token ② appbot），逐条 ghSyncCreate 建 issue。
 * 非阻塞：单条失败不影响其它工单与返回。
 */
function ticketGhPushBacklog() {
    requireAdmin();
    $db = getDB();
    // 拿代发 token（管理员 token 优先，否则 appbot）
    $token = (function_exists('ghAdminBotToken')) ? ghAdminBotToken(0) : '';
    // 诊断：区分 token 不可用的具体原因
    if ($token === '') {
        $diag = [];
        // ① 检查 gh_admin_tokens 表是否存在 + 有无有效记录
        try {
            $stD = $db->prepare("SELECT COUNT(*) AS n FROM gh_admin_tokens WHERE access_token != ''");
            $diag['admin_token_count'] = (int)($stD->fetchArray(SQLITE3_ASSOC)['n'] ?? 0);
        } catch (\Throwable $e) {
            $diag['admin_token_count'] = -1; // 表不存在
        }
        // ② 检查 appbot 是否可用
        $diag['appbot_ready'] = function_exists('ghAppBotReady') && ghAppBotReady();
        // ③ 检查 gh_enabled
        $cfg = ghGetCfg();
        $diag['gh_enabled'] = !empty($cfg['gh_enabled']);
        $diag['gh_repo'] = $cfg['gh_repo'] ?? '';
        success(['pushed' => 0, 'failed' => 0, 'skipped' => 0, 'total' => 0, 'diag' => $diag],
            'GitHub 同步通道不可用：'
            . ($diag['gh_enabled'] ? 'gh 已启用' : 'gh 未启用（img.json 模式.type 未填 GitHub）')
            . '；appbot=' . ($diag['appbot_ready'] ? '可用' : '不可用')
            . '；admin_token=' . ($diag['admin_token_count'] > 0 ? '有' : ($diag['admin_token_count'] === -1 ? '表不存在' : '无'))
            . '。请先「授权 GitHub（管理员）」或配置 appbot 机器人');
        return;
    }

    // ★ 12-29 修：回复补推独立于 issue 补建——工单已有 issue（gh_issue_number 非空）时
    //   原 empty($rows) 直接 return，回复补推永远走不到。现在提前到 issue 补建之前，
    //   只要有未同步回复就执行，toast 不再误报"没有待同步"。
    $replyMsg = '';
    $replyBacklog = ticketGhPushReplyBacklog($db, $token, $replyMsg);

    // 取所有未同步且未关闭的工单（补建 issue）
    $st = $db->prepare("SELECT id, requester, title, description, images, status FROM web_tickets "
        . "WHERE (gh_issue_number IS NULL OR gh_issue_number = '') "
        . "AND status NOT IN ('completed','withdrawn','rejected') ORDER BY id ASC LIMIT 200");
    $rows = [];
    $resRows = $st->execute();
    while ($r = $resRows->fetchArray(SQLITE3_ASSOC)) { $rows[] = $r; }

    $pushed = 0; $failed = 0; $failDetails = [];
    if (!empty($rows)) {
        foreach ($rows as $t) {
            $tid = (int)$t['id'];
            $player = (string)($t['requester'] ?? '');
            $title = (string)($t['title'] ?? '');
            $desc = (string)($t['description'] ?? '');
            $imgs = decodeTicketImages($t['images'] ?? null);
            $ok = ghSyncCreate($tid, $player, $title, $desc, $imgs, $token, false);
            if ($ok) { $pushed++; } else { $failed++; $failDetails[] = '#' . $tid . ' [' . $player . '] ' . mb_substr($title, 0, 30); }
        }
    }

    // 汇总：issue 补建 + 回复补推，只要任一有动作就报"有内容"
    $issueMsg = '';
    if (!empty($rows)) {
        $issueMsg = '补推完成：成功 ' . $pushed . ' 条，失败 ' . $failed . ' 条，共 ' . count($rows) . ' 条待同步工单';
        if ($failed > 0 && count($failDetails) <= 10) $issueMsg .= '（失败: ' . implode('; ', $failDetails) . '）';
        elseif ($failed > 10) $issueMsg .= '（前10条失败: ' . implode('; ', array_slice($failDetails, 0, 10)) . ' 等）';
    }
    // 合并两段消息
    $parts = [];
    if ($issueMsg !== '') $parts[] = $issueMsg;
    if ($replyBacklog['pushed'] > 0 || $replyBacklog['failed'] > 0) {
        $parts[] = '回复补推：成功 ' . $replyBacklog['pushed'] . ' 条，失败 ' . $replyBacklog['failed'] . ' 条';
    }
    if (empty($parts)) {
        success(['pushed' => 0, 'failed' => 0, 'total' => 0, 'reply_pushed' => 0, 'reply_failed' => 0],
            '没有待同步的历史工单（issue 已全建、回复已全推）');
        return;
    }
    success(['pushed' => $pushed, 'failed' => $failed, 'total' => count($rows), 'fail_details' => $failDetails, 'reply_pushed' => $replyBacklog['pushed'], 'reply_failed' => $replyBacklog['failed']],
        implode('；', $parts));
}

/**
 * ★ 12-29 扩展：补推「已建 issue 但回复评论未同步」的工单。
 *   场景：ghSyncCreate 成功建了 issue，但后续 ticketReply 里 ghSyncReply 因玩家
 *   OAuth token 失效（Bad credentials）失败，回复留在本地未上 GitHub。
 *   幂等依据：本地回复条数 vs GitHub issue 评论数（ghGetIssueComments 拉取，
 *   按 [工单#id] 前缀识别系统评论），仅补推缺口部分。
 *   用 ghAdminBotToken 代发，单条失败不阻塞其它。
 */
function ticketGhPushReplyBacklog($db, $token, &$msg) {
    $res = ['pushed' => 0, 'failed' => 0];
    // ★ 12-29：确保 gh_synced 列存在。core.php 建表钩子已幂等补列（新库自带、老库 ALTER），
    //   此处再兜底一次：建列成功则静默；失败且不是"已存在"则记日志并提前 return，
    //   避免后续 SQL 引用不存在的列炸掉。
    try {
        $db->exec("ALTER TABLE web_ticket_replies ADD COLUMN gh_synced INTEGER DEFAULT 0");
        ghLog('ticketGhPushReplyBacklog: gh_synced 列已补建');
    } catch (\Throwable $e) {
        $m = (string)$e->getMessage();
        if (stripos($m, 'duplicate column') === false && stripos($m, 'already exists') === false) {
            ghLog('ticketGhPushReplyBacklog: 建 gh_synced 列失败（非已存在）→ ' . $m);
            $msg .= '；回复补推跳过：gh_synced 列建列失败（' . $m . '）';
            return $res;
        }
        // "duplicate column" / "already exists" 列已存在，正常，不记
    }
    // 已建 issue + 未关闭的工单（含 gh_issue_owner 用于指纹对称）
    $st = $db->prepare("SELECT id, requester, status, gh_issue_owner FROM web_tickets "
        . "WHERE gh_issue_number != '' AND status NOT IN ('completed','withdrawn','rejected') ORDER BY id ASC LIMIT 200");
    $tickets = [];
    $resTickets = $st->execute();
    while ($r = $resTickets->fetchArray(SQLITE3_ASSOC)) { $tickets[] = $r; }
    if (empty($tickets)) {
        return $res;
    }
    foreach ($tickets as $t) {
        $tid = (int)$t['id'];
        // ★ 12-29 对称修复：ghSyncReply 按 gh_issue_owner 分 realname/anon 两种 body，
        //   指纹必须同规则构造，否则匿名工单（owner=bot，无 [sender]）对不上 → 重复推。
        $owner = (string)($t['gh_issue_owner'] ?? '');
        // 老工单未记录归属 → 按 token 前缀兜底（ghs_=匿名不写 sender）
        $isAnonFp = ($owner === 'bot');
        if (!$isAnonFp && $owner === '') {
            $isAnonFp = (strpos((string)$token, 'ghs_') === 0);
        }
        // 该工单未标记已同步的 user 回复（按时间升序，保序补推）
        $stR = $db->prepare("SELECT id, sender, message, images FROM web_ticket_replies WHERE ticket_id = :id AND role = 'user' AND COALESCE(gh_synced, 0) = 0 ORDER BY id ASC");
        $stR->bindValue(':id', $tid, SQLITE3_INTEGER);
        $pending = [];
        $resPending = $stR->execute();
        while ($r = $resPending->fetchArray(SQLITE3_ASSOC)) { $pending[] = $r; }
        if (empty($pending)) continue;
        // 先查 GitHub 上已存在的本工单评论（按 [工单#id] 前缀 + 正文匹配识别已推），只补缺口
        $existingBodies = ghExistingCommentBodiesForTicket($tid, $token);
        $player = (string)($t['requester'] ?? '');
        foreach ($pending as $rep) {
            $repId = (int)$rep['id'];
            $imgs = array_map('strval', (array)json_decode((string)($rep['images'] ?? ''), true));
            $imgs = array_values(array_filter($imgs, function ($v) { return $v !== '' && $v !== 'null' && $v !== 'false'; }));
            // ★ 12-29 对称修复：与 ghSyncReply 实名/匿名分支完全对称构造 $expectedBody
            if ($isAnonFp) {
                // 匿名单：不写 [sender]（与 ghSyncReply 的 $isAnonComment 分支对称）
                $expectedBody = GH_TICKET_PREFIX . $tid . ']' . "\n\n" . (string)$rep['message'];
            } else {
                // 实名单：写 [工单#id][玩家名] 角色标记（与 ghSyncReply 实名单分支对称）
                $expectedBody = GH_TICKET_PREFIX . $tid . '][' . (string)$rep['sender'] . ']' . "\n\n" . (string)$rep['message'];
            }
            if (!empty($imgs)) {
                $imgLines = [];
                foreach ($imgs as $imgUrl) {
                    if (strpos($imgUrl, '@local:') === 0) {
                        $imgLines[] = '> 📎 附件图（服务器本地存储，需联系管理员查看原图）';
                    } elseif (strpos($imgUrl, '@gh:') === 0) {
                        $imgLines[] = '> 📎 ' . substr($imgUrl, 4);
                    } else {
                        $imgLines[] = '![' . $imgUrl . '](' . $imgUrl . ')';
                    }
                }
                $expectedBody .= "\n\n" . implode("\n\n", $imgLines);
            }
            // 指纹比对：取前 120 字符（与 ghExistingCommentBodiesForTicket 的 substr($body,0,120) 对称）
            $fingerprint = substr($expectedBody, 0, 120);
            $already = in_array($fingerprint, $existingBodies, true);
            $ok = $already ? true : ghSyncReply($tid, (string)$rep['message'], $token, (string)$rep['sender'], false, $imgs);
            if ($ok) {
                try {
                    $stU = $db->prepare("UPDATE web_ticket_replies SET gh_synced = 1 WHERE id = :id");
                    $stU->bindValue(':id', $repId, SQLITE3_INTEGER);
                    $stU->execute();
                } catch (\Throwable $ignored) {}
                $res['pushed']++;
            } else {
                $res['failed']++;
            }
            usleep(300000); // 0.3s 间隔，防 GitHub 限流
        }
    }
    if ($res['pushed'] > 0 || $res['failed'] > 0) {
        $msg .= '；回复补推：成功 ' . $res['pushed'] . ' 条，失败 ' . $res['failed'] . ' 条';
    }
    return $res;
}

/**
 * 拉取工单对应 issue 上由系统推过的评论原文集合（[工单#id] 前缀识别），
 * 供补推幂等判定：本地回复按相同规则构造的正文已存在于该集合则视为已同步，避免重复评论。
 * @return string[] 评论 body 原文列表（仅含带 [工单#id] 前缀的系统评论）
 */
function ghExistingCommentBodiesForTicket($ticketId, $token) {
    try {
        $cfg = ghGetCfg();
        $repo = $cfg['gh_repo'] ?? '';
        if ($repo === '') return [];
        $issueNo = ghTicketIssueNumber($ticketId);
        if ($issueNo === '') return [];
        // ★ 12-29 优化：per_page 30 + 流式前缀指纹匹配，不存全量 body 数组防内存炸
        $r = ghApiRequest('GET', '/repos/' . $repo . '/issues/' . $issueNo . '/comments?per_page=30', null, $token);
        if (empty($r['ok']) || !is_array($r['data'])) return [];
        $out = [];
        foreach ($r['data'] as $cm) {
            $body = (string)($cm['body'] ?? '');
            if (strpos($body, GH_TICKET_PREFIX . $ticketId . ']') === 0) {
                // 指纹：前缀 + 正文前 80 字符（够识别唯一评论，省内存）
                $out[] = substr($body, 0, 120);
            }
        }
        return $out;
    } catch (\Throwable $e) {
        ghLog('ghExistingCommentBodies ticket=' . $ticketId . ': ' . $e->getMessage());
        return [];
    }
}

// ★ 15m44z：后台管理员 GitHub 同步「当前状态」检测（供 admin.php admGhHint 显示用哪个账号/机器人/隐藏）
//   优先级与 ghAdminBotToken 一致：① 管理员 token（gh_admin_tokens，且非 gho_ 玩家 OAuth）② appbot ③ 隐藏
//   ★ 12-29 修：gh_admin_tokens 里若存的是 gho_（玩家 OAuth），与 ghAdminBotToken 的降级口径对齐，
//     不能显示成 admin_token（否则 UI 报"管理员授权"但实际走 appbot）
function ticketGhState() {
    requireAdmin();
    $state = 'hidden';
    $account = '';
    $db = getDB();
    // ① 管理员独立授权的 GitHub token
    try {
        $stA = $db->prepare("SELECT access_token, gh_login FROM gh_admin_tokens WHERE admin_key = :k AND access_token != '' ORDER BY updated_at DESC LIMIT 1");
        $stA->bindValue(':k', 'admin', SQLITE3_TEXT);
        $aRow = $stA->execute()->fetchArray(SQLITE3_ASSOC);
        if ($aRow && !empty($aRow['access_token'])) {
            $tok = (string)$aRow['access_token'];
            if (strpos($tok, 'gho_') !== 0) {
                // 非玩家 OAuth（ghp_/github_pat_/bot token 等），视为有效管理员 token
                $state = 'admin_token';
                $account = (string)($aRow['gh_login'] ?: 'admin');
            } else {
                // gho_ 玩家 OAuth：与 ghAdminBotToken 口径一致，视为无效，走 ② appbot
                $state = 'hidden';
                $account = '';
            }
        }
    } catch (\Throwable $e) { /* 表未建 → 走 appbot */ }
    // ② appbot
    if ($state === 'hidden' && function_exists('ghAppBotReady') && ghAppBotReady()) {
        $state = 'appbot';
    }
    // ③ hidden（内置工单不走 GitHub issue）
    success(['state' => $state, 'account' => $account]);
}

function ticketAdminReply() {
    requireAdmin();
    $id = (int)getParam('id', 0);
    $message = trim(getParam('message', ''));
    
    if ($id <= 0) error('无效的工单ID');
    if (empty($message)) error('回复内容不能为空');
    if (mb_strlen($message) > 5000) error('回复内容不能超过5000字');
    
    $db = getDB();
    $stmt = $db->prepare("SELECT * FROM web_tickets WHERE id = :id");
    $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
    $ticket = $stmt->execute()->fetchArray(SQLITE3_ASSOC);
    if (!$ticket) error('工单不存在');
    if (in_array($ticket['status'], ['completed', 'withdrawn', 'rejected'])) error('该工单已关闭');

    $now = time();
    $db->exec('BEGIN IMMEDIATE');
    try {
        $stmt = $db->prepare("INSERT INTO web_ticket_replies (ticket_id, sender, role, message, created_at) VALUES (:tid, 'admin', 'admin', :msg, :now)");
        $stmt->bindValue(':tid', $id, SQLITE3_INTEGER);
        $stmt->bindValue(':msg', $message, SQLITE3_TEXT);
        $stmt->bindValue(':now', $now, SQLITE3_INTEGER);
        $stmt->execute();
        
        // 管理员回复 → 状态更新为已回复（不改变assigned_to，保留原服务商所有权）
        $stmt = $db->prepare("UPDATE web_tickets SET status = 'replied', updated_at = :now WHERE id = :id");
        $stmt->bindValue(':now', $now, SQLITE3_INTEGER);
        $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
        $stmt->execute();
        
        $db->exec('COMMIT');
    } catch (Exception $e) {
        $db->exec('ROLLBACK');
        error('回复失败');
    }

    // 15m44o: 管理员回复 → 同步 GitHub issue 评论（非阻塞）
    // ★ 15m44y（用户定调·优先级重排）：后台保持实名，但传 GitHub 时【不暴露提单人】——
    //   ① 提报玩家有生效 GitHub token → 用该用户身份（正文标「管理员回复」不写玩家名）；
    //   ② 没有 → appbot（caoyuan-server bot）代发；③ 都没有 → 不同步，提示授权/开匿名/切内置工单。
    // 15m44s 新功能：管理员回单 → 打「已回复」label
    $ghSyncOk = false; $ghLabel = false; $ghNoToken = false;
    try {
        $tk = ghAdminBotToken($id);
        if ($tk === '') {
            $ghNoToken = true;
        } else {
            $ghSyncOk = ghSyncReply($id, $message, $tk, 'admin', true);
            $ghLabel = ghSyncLabel($id, 'admin_reply', $tk);
        }
    } catch (\Throwable $ignored) { $ghSyncOk = false; $ghLabel = false; }

    // ③ 无可用 token（管理员未授权 + appbot 不可用）→ PHP 回复仍成功入库，仅提示同步通道缺失
    if ($ghNoToken) {
        success(
            ['gh_synced' => false, 'gh_label' => false, 'gh_no_token' => true],
            '回复已保存，但 GitHub 同步通道不可用：请管理员点「授权 GitHub（管理员）」授权；或确认 appbot 机器人可用；也可临时切内置工单模式（免 GitHub 授权）'
        );
    }
    success(['gh_synced' => (bool)$ghSyncOk, 'gh_label' => (bool)$ghLabel], '回复成功');
}

function ticketReject() {
    requireAdmin();
    $id = (int)getParam('id', 0);
    $reason = trim(getParam('reason', ''));
    
    if ($id <= 0) error('无效的工单ID');
    if (empty($reason)) error('请输入驳回原因');
    if (mb_strlen($reason) > 500) error('驳回原因不能超过500字');
    
    $db = getDB();
    $stmt = $db->prepare("SELECT * FROM web_tickets WHERE id = :id");
    $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
    $ticket = $stmt->execute()->fetchArray(SQLITE3_ASSOC);
    if (!$ticket) error('工单不存在');
    if ($ticket['status'] === 'withdrawn' || $ticket['status'] === 'rejected') error('该工单已关闭');
    
    $now = time();
    $db->exec('BEGIN IMMEDIATE');
    try {
        $stmt = $db->prepare("UPDATE web_tickets SET status = 'rejected', reject_reason = :reason, updated_at = :now WHERE id = :id");
        $stmt->bindValue(':reason', $reason, SQLITE3_TEXT);
        $stmt->bindValue(':now', $now, SQLITE3_INTEGER);
        $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
        $stmt->execute();
        $db->exec('COMMIT');
    } catch (Exception $e) {
        $db->exec('ROLLBACK');
        error('驳回失败');
    }

    // 15m44o: 驳回 → 同步关 GitHub issue + 留驳回原因评论
    // 15m44s 新功能：驳回 → 打「已驳回」label
    $ghSyncOk = false; $ghLabel = false;
    try {
        $tk = ghTicketTokenByTicket($id);
        ghSyncReply($id, '🚫 驳回原因：' . $reason, $tk, 'admin');
        $ghLabel = ghSyncLabel($id, 'rejected', $tk);
        $ghSyncOk = ghSyncClose($id, 'rejected', $tk, 'admin');
    } catch (\Throwable $ignored) { $ghSyncOk = false; $ghLabel = false; }

    success(['gh_synced' => (bool)$ghSyncOk, 'gh_label' => (bool)$ghLabel], '工单已驳回');
}

function ticketAssign() {
    requireAdmin();
    $id = (int)getParam('id', 0);
    $provider = trim(getParam('provider', ''));
    
    if ($id <= 0) error('无效的工单ID');
    if (empty($provider)) error('请输入服务商名称');
    
    // 验证是否为服务商
    if (!isServiceProviderInGame($provider)) error("$provider 不是服务商");

    $db = getDB();
    $stmt = $db->prepare("SELECT * FROM web_tickets WHERE id = :id");
    $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
    $ticket = $stmt->execute()->fetchArray(SQLITE3_ASSOC);
    if (!$ticket) error('工单不存在');
    if (in_array($ticket['status'], ['completed', 'withdrawn', 'rejected'])) error('该工单已关闭');

    $now = time();
    $db->exec('BEGIN IMMEDIATE');
    try {
        $stmt = $db->prepare("UPDATE web_tickets SET assigned_to = :provider, status = 'replied', updated_at = :now WHERE id = :id");
        $stmt->bindValue(':provider', $provider, SQLITE3_TEXT);
        $stmt->bindValue(':now', $now, SQLITE3_INTEGER);
        $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
        $stmt->execute();
        $db->exec('COMMIT');
    } catch (Exception $e) {
        $db->exec('ROLLBACK');
        error('分配失败');
    }
    
    success(null, "已分配给 $provider");
}

function ticketAdminCreate() {
    requireAdmin();
    $type = trim(getParam('type', ''));
    $title = trim(getParam('title', ''));
    $description = trim(getParam('description', ''));
    $provider = trim(getParam('provider', ''));

    if (empty($type)) error('请选择工单类型');
    if (empty($title)) error('请输入工单标题');
    if (mb_strlen($title) > 100) error('标题不能超过100字');
    if (mb_strlen($description) > 5000) error('描述不能超过5000字');

    $validTypes = ['bug', 'help', 'report', 'apply', 'other'];
    if (!in_array($type, $validTypes)) error('无效的工单类型');

    // 如果指定了服务商，验证身份
    if ($provider && !isServiceProviderInGame($provider)) {
        error("$provider 不是服务商");
    }

    $images = normalizeTicketImages();   // 附件图（≤3，必须来自自家图床）

    $db = getDB();
    $now = time();

    $db->exec('BEGIN IMMEDIATE');
    try {
        $stmt = $db->prepare("INSERT INTO web_tickets (type, status, requester, assigned_to, title, description, images, created_at, updated_at) VALUES (:type, 'replied', 'admin', :provider, :title, :desc, :images, :now, :now)");
        $stmt->bindValue(':type', $type, SQLITE3_TEXT);
        $stmt->bindValue(':provider', $provider, SQLITE3_TEXT);
        $stmt->bindValue(':title', $title, SQLITE3_TEXT);
        $stmt->bindValue(':desc', $description, SQLITE3_TEXT);
        $stmt->bindValue(':images', encodeTicketImages($images), SQLITE3_TEXT);
        $stmt->bindValue(':now', $now, SQLITE3_INTEGER);
        $stmt->execute();
        $ticketId = $db->lastInsertRowID();
        $db->exec('COMMIT');
    } catch (Exception $e) {
        $db->exec('ROLLBACK');
        error('创建失败: ' . $e->getMessage());
    }

    $msg = '工单已创建';
    if ($provider) $msg .= "，已派发给 $provider";
    success(['id' => $ticketId], $msg);
}

function ticketAdminComplete() {
    requireAdmin();
    $id = (int)getParam('id', 0);

    if ($id <= 0) error('无效的工单ID');

    $db = getDB();
    $stmt = $db->prepare("SELECT * FROM web_tickets WHERE id = :id");
    $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
    $ticket = $stmt->execute()->fetchArray(SQLITE3_ASSOC);
    if (!$ticket) error('工单不存在');
    if (in_array($ticket['status'], ['completed', 'withdrawn', 'rejected'])) error('该工单已关闭');

    $now = time();
    $db->exec('BEGIN IMMEDIATE');
    try {
        $stmt = $db->prepare("INSERT INTO web_ticket_replies (ticket_id, sender, role, message, created_at) VALUES (:tid, 'admin', 'admin', '✅ 工单已由管理员标记完结', :now)");
        $stmt->bindValue(':tid', $id, SQLITE3_INTEGER);
        $stmt->bindValue(':now', $now, SQLITE3_INTEGER);
        $stmt->execute();

        $stmt = $db->prepare("UPDATE web_tickets SET status = 'completed', updated_at = :now WHERE id = :id");
        $stmt->bindValue(':now', $now, SQLITE3_INTEGER);
        $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
        $stmt->execute();

        $db->exec('COMMIT');
    } catch (Exception $e) {
        $db->exec('ROLLBACK');
        error('操作失败');
    }

    // 15m44o: 完结 → 同步关 GitHub issue（提报玩家 token）
    // 15m44s 新功能：完结 → 打「已完成」label
    $ghSyncOk = false; $ghLabel = false;
    try {
        $tk = ghTicketTokenByTicket($id);
        $ghLabel = ghSyncLabel($id, 'completed', $tk);
        $ghSyncOk = ghSyncClose($id, 'completed', $tk, 'admin');
    } catch (\Throwable $ignored) { $ghSyncOk = false; $ghLabel = false; }

    success(['gh_synced' => (bool)$ghSyncOk, 'gh_label' => (bool)$ghLabel], '已标记完结');
}

// ===== 服务商端 =====

function ticketProviderList() {
    $info = requireWebToken();
    $player = $info['player'];

    // 验证服务商身份
    $role = getServiceProviderRole($player);
    if (!$role) error('你不是服务商');

    $db = getDB();
    $type = getParam('type', 'all');
    // processing: 活跃(已提交/已回复)
    // completed: 已完结/已撤销/已驳回
    // all: 全部跟过的工单

    $where = "WHERE assigned_to = :player";
    $params = [':player' => $player];

    if ($type === 'processing') {
        $where .= " AND status IN ('submitted', 'replied')";
    } elseif ($type === 'completed') {
        $where .= " AND status IN ('completed', 'withdrawn', 'rejected')";
    }
    // 'all' 不加status过滤

    $stmt = $db->prepare("SELECT * FROM web_tickets $where ORDER BY updated_at DESC LIMIT 100");
    foreach ($params as $k => $v) $stmt->bindValue($k, $v, SQLITE3_TEXT);
    $result = $stmt->execute();

    $list = [];
    while ($row = $result->fetchArray(SQLITE3_ASSOC)) {
        $list[] = $row;
    }

    success(['list' => $list, 'role' => $role]);
}

function ticketAvailable() {
    $info = requireWebToken();
    $player = $info['player'];
    
    if (!isServiceProviderInGame($player)) error('你不是服务商');
    
    $db = getDB();
    $stmt = $db->prepare("SELECT * FROM web_tickets WHERE status = 'submitted' AND assigned_to = '' ORDER BY created_at DESC LIMIT 50");
    $result = $stmt->execute();
    
    $list = [];
    while ($row = $result->fetchArray(SQLITE3_ASSOC)) {
        $list[] = $row;
    }
    
    success(['list' => $list]);
}

function ticketGrab() {
    $info = requireWebToken();
    $player = $info['player'];
    $id = (int)getParam('id', 0);
    
    if ($id <= 0) error('无效的工单ID');
    if (!isServiceProviderInGame($player)) error('你不是服务商');
    
    $db = getDB();
    $stmt = $db->prepare("SELECT * FROM web_tickets WHERE id = :id");
    $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
    $ticket = $stmt->execute()->fetchArray(SQLITE3_ASSOC);
    
    if (!$ticket) error('工单不存在');
    if ($ticket['status'] !== 'submitted') error('该工单已被接单');
    if (!empty($ticket['assigned_to'])) error('该工单已被分配');
    
    $now = time();
    $db->exec('BEGIN IMMEDIATE');
    try {
        $stmt = $db->prepare("UPDATE web_tickets SET assigned_to = :provider, updated_at = :now WHERE id = :id");
        $stmt->bindValue(':provider', $player, SQLITE3_TEXT);
        $stmt->bindValue(':now', $now, SQLITE3_INTEGER);
        $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
        $stmt->execute();
        $db->exec('COMMIT');
    } catch (Exception $e) {
        $db->exec('ROLLBACK');
        error('抢单失败');
    }
    
    success(null, '抢单成功');
}

function ticketProviderReply() {
    $info = requireWebToken();
    $player = $info['player'];
    $id = (int)getParam('id', 0);
    $message = trim(getParam('message', ''));
    
    if ($id <= 0) error('无效的工单ID');
    if (empty($message)) error('回复内容不能为空');
    if (mb_strlen($message) > 5000) error('回复内容不能超过5000字');
    if (!isServiceProviderInGame($player)) error('你不是服务商');
    
    $db = getDB();
    $stmt = $db->prepare("SELECT * FROM web_tickets WHERE id = :id");
    $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
    $ticket = $stmt->execute()->fetchArray(SQLITE3_ASSOC);
    if (!$ticket) error('工单不存在');
    if ($ticket['assigned_to'] !== $player) error('这不是分配给你的工单');
    if (in_array($ticket['status'], ['completed', 'withdrawn', 'rejected'])) error('该工单已关闭');
    
    $now = time();
    $db->exec('BEGIN IMMEDIATE');
    try {
        $stmt = $db->prepare("INSERT INTO web_ticket_replies (ticket_id, sender, role, message, created_at) VALUES (:tid, :sender, 'provider', :msg, :now)");
        $stmt->bindValue(':tid', $id, SQLITE3_INTEGER);
        $stmt->bindValue(':sender', $player, SQLITE3_TEXT);
        $stmt->bindValue(':msg', $message, SQLITE3_TEXT);
        $stmt->bindValue(':now', $now, SQLITE3_INTEGER);
        $stmt->execute();
        
        $stmt = $db->prepare("UPDATE web_tickets SET status = 'replied', updated_at = :now WHERE id = :id");
        $stmt->bindValue(':now', $now, SQLITE3_INTEGER);
        $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
        $stmt->execute();
        
        $db->exec('COMMIT');
    } catch (Exception $e) {
        $db->exec('ROLLBACK');
        error('回复失败');
    }
    
    success(null, '回复成功');
}

function ticketProviderComplete() {
    $info = requireWebToken();
    $player = $info['player'];
    $id = (int)getParam('id', 0);

    if ($id <= 0) error('无效的工单ID');
    if (!isServiceProviderInGame($player)) error('你不是服务商');

    $db = getDB();
    $stmt = $db->prepare("SELECT * FROM web_tickets WHERE id = :id");
    $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
    $ticket = $stmt->execute()->fetchArray(SQLITE3_ASSOC);
    if (!$ticket) error('工单不存在');
    if ($ticket['assigned_to'] !== $player) error('这不是分配给你的工单');
    if (in_array($ticket['status'], ['completed', 'withdrawn', 'rejected'])) error('该工单已关闭');

    $now = time();
    $db->exec('BEGIN IMMEDIATE');
    try {
        // 插入完结回复
        $stmt = $db->prepare("INSERT INTO web_ticket_replies (ticket_id, sender, role, message, created_at) VALUES (:tid, :sender, 'provider', '✅ 工单已处理完毕', :now)");
        $stmt->bindValue(':tid', $id, SQLITE3_INTEGER);
        $stmt->bindValue(':sender', $player, SQLITE3_TEXT);
        $stmt->bindValue(':now', $now, SQLITE3_INTEGER);
        $stmt->execute();

        // 状态改为completed
        $stmt = $db->prepare("UPDATE web_tickets SET status = 'completed', updated_at = :now WHERE id = :id");
        $stmt->bindValue(':now', $now, SQLITE3_INTEGER);
        $stmt->bindValue(':id', $id, SQLITE3_INTEGER);
        $stmt->execute();

        $db->exec('COMMIT');
    } catch (Exception $e) {
        $db->exec('ROLLBACK');
        error('操作失败');
    }

    success(null, '已标记完结');
}

// ===== 通用 =====

function ticketProviders() {
    if (!isAdminLoggedIn()) error('未登录管理后台');
    
    $loginDbPath = GAME_LOGIN_DB;
    if (!file_exists($loginDbPath)) success(['list' => []]);
    
    try {
        $loginDb = new SQLite3($loginDbPath);
        $loginDb->exec('PRAGMA busy_timeout=5000');
        $result = $loginDb->query("SELECT player_name, role, join_time FROM service_providers WHERE active = 1");
        $list = [];
        while ($row = $result->fetchArray(SQLITE3_ASSOC)) {
            $list[] = $row;
        }
        $loginDb->close();
        success(['list' => $list]);
    } catch (Exception $e) {
        success(['list' => []]);
    }
}

function ticketProviderCheck() {
    $info = requireWebToken();
    $player = $info['player'];
    $isProvider = isServiceProviderInGame($player);
    $role = $isProvider ? getServiceProviderRole($player) : null;
    success(['is_provider' => $isProvider, 'role' => $role]);
}

// ===== 辅助函数 =====

function getTicketReplies($ticketId) {
    $db = getDB();
    $stmt = $db->prepare("SELECT * FROM web_ticket_replies WHERE ticket_id = :tid ORDER BY created_at ASC");
    $stmt->bindValue(':tid', $ticketId, SQLITE3_INTEGER);
    $result = $stmt->execute();
    
    $list = [];
    while ($row = $result->fetchArray(SQLITE3_ASSOC)) {
        $list[] = $row;
    }
    return $list;
}

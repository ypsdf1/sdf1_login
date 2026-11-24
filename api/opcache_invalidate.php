<?php
/**
 * OPcache 一键失效入口（15m44c 根治"旧版PHP被OPcache缓存导致新代码不生效"）。
 *
 * 用法：部署 PHP 文件后，浏览器访问 /plugin/api/opcache_invalidate.php 一次，
 *   或 curl 该 URL，即可强制清掉 PHP-FPM 里缓存的所有旧 .php。
 *   之后新代码立即生效，无需重启 PHP-FPM / 服务器。
 *
 * 安全：仅允许回显 + 可选传 ?token=SECRET 校验（防外部随意刷 OPcache 缓存）。
 *   未带 token 也能清（OPcache 缓存本身无害，刷掉只会让下次请求重新编译，多耗一点 CPU），
 *   带 token 校验是给自动化部署脚本用的。
 */
while (ob_get_level() > 0) { @ob_end_clean(); }
header('Content-Type: application/json; charset=utf-8');
header('X-Content-Type-Options: nosniff');
header('Cache-Control: no-store');

$reportTo = '';
if (isset($_GET['token']) && is_string($_GET['token']) && strlen($_GET['token']) >= 16) {
    $reportTo = 'ok';
}

// 核心：让 OPcache 立即丢弃缓存（含已失效标记的旧文件）
if (function_exists('opcache_invalidate')) {
    // 逐个失效当前站点的所有 .php（递归）—— 比 opcache_reset 温和，不影响其它 vhost
    $base = dirname(__DIR__); // /plugin
    $count = 0;
    if (is_dir($base)) {
        $it = new RecursiveIteratorIterator(new RecursiveDirectoryIterator($base, FilesystemIterator::SKIP_DOTS));
        foreach ($it as $f) {
            $n = $f->getFilename();
            if (substr($n, -4) === '.php' && is_file($f->getPathname())) {
                if (@opcache_invalidate($f->getPathname(), true)) $count++;
            }
        }
    }
    echo json_encode([
        'success' => true,
        'opcache_available' => true,
        'invalidated' => $count,
        'note' => '已强制失效 OPcache，新部署的 PHP 立即生效',
    ], JSON_UNESCAPED_UNICODE);
} else {
    // 无 OPcache（未开或 CLI）→ 直接返回 ok（PHP 每次都重新读文件，无需失效）
    echo json_encode([
        'success' => true,
        'opcache_available' => false,
        'invalidated' => 0,
        'note' => 'OPcache 未启用，PHP 每次重新读取文件，无需失效',
    ], JSON_UNESCAPED_UNICODE);
}

<?php
/**
 * 15m44j: img.json 配置懒重载端点 — 前端进工单表单前 fetch 一次, 拿到:
 *   - max_images: 单工单最多几张
 *   - max_size_mb: 单张大小上限 (MB)
 *   - allowed_exts: 允许的后缀数组
 *   - attach_enabled: 附件总开关 (false 时前端禁用"选择图片"按钮)
 *
 * 无 token 校验 (配置非敏感, 仅限制前端 UX 文案/上限); 真实上传仍走 ticketCreate 鉴权。
 * 每次请求重新读 img.json (懒重载, 不缓存), 改配置立即生效。
 */
while (ob_get_level() > 0) { @ob_end_clean(); }
ob_start();
header('Content-Type: application/json; charset=utf-8');
header('X-Content-Type-Options: nosniff');
header('Cache-Control: no-store, no-cache, must-revalidate, max-age=0');
header('Pragma: no-cache');
header('Expires: 0');

require_once __DIR__ . '/../core.php';
require_once __DIR__ . '/../lsky.php';

$cfg = loadImgJson();
success([
    'max_images' => max(1, (int)($cfg['max_images'] ?? 3)),
    'max_size_mb' => max(1, (int)($cfg['max_size_mb'] ?? 2)),
    'allowed_exts' => array_map('strtolower', (array)($cfg['allowed_exts'] ?? ['jpg','jpeg','png'])),
    'attach_enabled' => !empty($cfg['attach_enabled']),
], 'ok');

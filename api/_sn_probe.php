<?php
// 列出线上真实部署的 gitee_oauth.php L250-265（验证 OPcache 是否已清、部署是否到位）
header('Content-Type: text/plain; charset=utf-8');
$f = __DIR__ . '/gitee_oauth.php';
$lines = file($f);
echo "gitee_oauth.php 共 " . count($lines) . " 行\n";
echo "L250-265:\n";
for ($i = 249; $i < 265 && $i < count($lines); $i++) {
    echo ($i + 1) . ': ' . rtrim($lines[$i]);
}
echo "---\n";
echo "当前文件 mtime=" . date('H:i:s', filemtime($f)) . "  size=" . filesize($f) . "\n";
// 同时列出本地 substr 逻辑对真实路径的模拟结果
$sn = '/plugin/api/gitee_oauth.php';
$tail = '/api/gitee_oauth.php';
$base = substr($sn, 0, -strlen($tail));
$base = ($base === '') ? '' : rtrim($base, '/');
echo "simulate(substr, /plugin/api/gitee_oauth.php) = [$base]  cb=https://caoyuan.ypshidifu.cn" . $base . "/api/gitee_oauth.php\n";

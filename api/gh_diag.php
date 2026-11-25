<?php
/**
 * 15m44w 续4 临时诊断端点：gh_cfg.php 验活全链路逐步输出，定位横条消失断点。
 * 带 ?token= 跑：反解玩家名 → 查 gh_auth_tokens → 验活 /user → gh_authorized 判定。
 * 每步 status/结果都打印，找出哪步断了。验完可删（不影响主流程）。
 */
while (ob_get_level() > 0) { @ob_end_clean(); }
ob_start();
// ★ 15m44w 续5c：PHP8.5 下 deprecation/notice 会输出 <br> 污染 JSON 响应体致前端 res.json() 失败，
//   抑制一切错误输出，保证响应体纯净（curl_close 已删, 此为其它警告兜底）。
error_reporting(0);
ini_set('display_errors', '0');
header('Content-Type: application/json; charset=utf-8');
header('X-Content-Type-Options: nosniff');
header('Cache-Control: no-store');

require_once __DIR__ . '/../core.php';
require_once __DIR__ . '/../lsky.php';
require_once __DIR__ . '/../gh_api.php';

$out = [];
$probeTk = isset($_GET['token']) ? trim((string)$_GET['token']) : '';
$out['step0_token'] = ($probeTk === '') ? '(no token passed)' : ('len=' . strlen($probeTk) . ' prefix=' . substr($probeTk, 0, 6));

// 1) 反解玩家名
$pi = validateTokenSilent($probeTk);
$out['step1_validateTokenSilent'] = $pi ? ('player=' . $pi['player'] . ' purpose=' . $pi['purpose']) : 'false';
$probePlayer = ($pi && !empty($pi['player'])) ? $pi['player'] : '';
$out['step2_player'] = ($probePlayer === '') ? '(empty)' : $probePlayer;

if ($probePlayer !== '') {
    // 3) 查 gh_auth_tokens
    $db = getDB();
    $out['step3_db_class'] = get_class($db);
    try {
        // 不建表（避免 TEXT PK 在 MySQL 抛），直接查表（表已存在 varchar PK）
        $st = $db->prepare("SELECT access_token, gh_login, updated_at FROM gh_auth_tokens WHERE player_name = :p AND access_token != '' ORDER BY updated_at DESC LIMIT 1");
        $st->bindValue(':p', $probePlayer, SQLITE3_TEXT);
        $res = $st->execute();
        $trow = $res->fetchArray(SQLITE3_ASSOC);
        $out['step4_token_found'] = $trow ? ('token_prefix=' . substr((string)$trow['access_token'], 0, 8) . ' gh_login=' . $trow['gh_login'] . ' updated=' . $trow['updated_at']) : '(no row)';
        if ($trow && !empty($trow['access_token'])) {
            // 5) 验活
            $v = ghApiRequest('GET', '/user?x=nocache_' . (int)microtime(true) . mt_rand(100000, 999999), null, $trow['access_token']);
            $out['step5_verify'] = ['status' => (int)($v['status'] ?? -1), 'ok' => !empty($v['ok']), 'msg' => mb_substr((string)($v['msg'] ?? ''), 0, 120)];
        }
    } catch (\Throwable $e) {
        $out['step4_exception'] = get_class($e) . ': ' . $e->getMessage();
    }
} else {
    $out['step4'] = 'skipped (no player)';
}

success($out, 'diag');

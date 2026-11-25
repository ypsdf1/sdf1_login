<?php
// 15m44r 诊断探针：手动对指定 issue 调 /close 带 state_reason，把真实 HTTP 状态/消息打出来。
// 用法: https://caoyuan.ypshidifu.cn/plugin/api/gh_close_probe.php?issue=10&kind=rejected
// 仅管理员可调用（requireAdmin 走 session）；返回 JSON 不跳转。
require_once dirname(__DIR__) . '/core.php';
require_once dirname(__DIR__) . '/gh_api.php';
require_once __DIR__ . '/ticket.php';   // 引入 ghTicketTokenByTicket 等（幂等）

header('Content-Type: application/json; charset=utf-8');

if (!isAdminLoggedIn()) {
    http_response_code(403);
    echo json_encode(['ok' => false, 'msg' => 'forbidden']);
    exit;
}

$issueNo = (int)($_GET['issue'] ?? 0);
$kind = ($_GET['kind'] ?? 'rejected') === 'rejected' ? 'rejected' : 'completed';
// 取任意一个提报玩家的 token（用工单 1 的 requester，或指定）
$ticketId = (int)($_GET['ticket'] ?? 1);
$token = ghTicketTokenByTicket($ticketId);
if ($token === '') {
    echo json_encode(['ok' => false, 'msg' => 'no token for ticket ' . $ticketId]);
    exit;
}
$repo = ghGetCfg()['gh_repo'];
$stateReason = ($kind === 'rejected') ? 'not_planned' : 'completed';

// 直接调 close 拿真实响应
$r = ghApiRequest('POST', '/repos/' . $repo . '/issues/' . $issueNo . '/close',
        ['state' => 'closed', 'state_reason' => $stateReason], $token);

// 再读回 issue 状态确认
$after = ghApiRequest('GET', '/repos/' . $repo . '/issues/' . $issueNo, null, $token);

echo json_encode([
    'ok' => $r['ok'],
    'close_status' => $r['status'],
    'close_msg' => $r['msg'],
    'issue_after_state' => is_array($after['data']) ? ($after['data']['state'] ?? null) : null,
    'issue_after_reason' => is_array($after['data']) ? ($after['data']['state_reason'] ?? null) : null,
    'repo' => $repo,
    'issue' => $issueNo,
    'kind' => $kind,
    'token_preview' => substr($token, 0, 8) . '...',
], JSON_UNESCAPED_UNICODE | JSON_PRETTY_PRINT);

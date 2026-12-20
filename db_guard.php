<?php
// ===== 数据安全护栏 / 灾后自愈（2026-10-10）=====
// 用户原则（原话）：「自愈只建立在安全的情况下，其他情况以数据安全作为第一优先级」。
//   · 数据库能连上但被错误清空（TRUNCATE/删表）→ recover：补表结构、把仍为空的表
//     从最近一次可读备份补推 SQL 数据，然后放行与 Java 的握手，等 Java 把其余数据补推回来；
//   · 数据库能连上但「数据不对」（sql.md 指错库/指错机）→ block：停止对该库的一切操作、
//     拒绝与 Java 握手（含对账），提醒登录的管理员并引导修改 sql.md 数据库配置段；
//   · 块模式绝不软回退 SQLite（那是把数据写进另一个库，比停机更危险）。
// 状态文件：data/.db_guard.json（盘上，不依赖数据库——库没了他还在）。
// 节流：每侧至多 240 秒做一次完整体检，避免每次请求都 COUNT 全表。
//
// ===== 2026-12-19 增补：账密变更防护 + MySQL→db 一次性迁移 =====
// 用户原则（原话）：「如果是 MySQL 账密清了，模式留空了，就说明运维打算放弃 MySQL 转 db 了。
//   就不应 503，先尝试之前的 mysql 信息，确认能用就把数据全部迁移进 db，不能用则退出，
//   等 Java 自动推送数据。除非还是 mysql 且账密信息变了才 503 防护。」
// 〇「安全保护」（sql.md）语义：
//     true  = 防护开启；数据库身份（地址/端口/库名/账号/密码指纹）与基线不一致 → 停止操作 + 503，
//             并自动把它改写为 false（留下"发生过变更"的痕迹，等人工核对）。
//     false = 已触发或人工关闭。若仍有待确认的变更（need_ack），站点**继续停止**（数据安全第一），
//             横幅提示；运维核对处理完（迁移 MySQL 库 / 换机 / 改回原配置）后把它改回 true 表示
//             「我已确认」，系统随即以当前配置为新基线、清除告警、恢复运行。
// 〇 上次可用的 MySQL 连接信息落在 data/.db_mysql.json（0600，含明文账密，与 sql.md 同级敏感）：
//     PHP 没有跨请求内存，「运行时把账密读出来丢入内存」在进程模型下只能落盘实现。
// 〇 模式留空 + 账密不全（sqlMdDbConfig()['cleared']）→ 不算"变更"，不 503：
//     用上次的连接信息连旧 MySQL，连得上且库里确有数据 → 全量覆盖迁进 db（Java.db / web.db）；
//     连不上或库是空的 → 放弃，保持 db 运行，等 Java 自动推送数据。
//     迁移是一次性的（状态里记 migrated），绝不会每次请求都拿旧 MySQL 覆盖新数据。

if (!defined('DF_GUARD_TTL')) define('DF_GUARD_TTL', 240);          // 体检节流（秒）
if (!defined('DF_GUARD_BACKUP_MAX_AGE')) define('DF_GUARD_BACKUP_MAX_AGE', 14 * 86400); // 备份可补推的最大年龄
if (!defined('DF_GUARD_MAX_STMTS')) define('DF_GUARD_MAX_STMTS', 3000); // 单次补推最多执行的语句数

/** 块模式异常：穿透 dbOpen 的 SQLite 软回退 catch */
class dfGuardBlockException extends \Exception
{
}

/** 状态文件路径（data/ 不存在则建） */
function dfGuardStateFile()
{
    $dir = __DIR__ . '/data';
    if (!is_dir($dir)) { @mkdir($dir, 0755, true); }
    return $dir . '/.db_guard.json';
}

function dfGuardReadState()
{
    $f = dfGuardStateFile();
    if (!is_file($f)) return array();
    $j = @json_decode((string)@file_get_contents($f), true);
    return is_array($j) ? $j : array();
}

function dfGuardWriteState($st)
{
    $f = dfGuardStateFile();
    $tmp = $f . '.' . getmypid() . '.tmp';
    @file_put_contents($tmp, json_encode($st, dfGuardJsonFlags()), LOCK_EX);
    if (!is_file($tmp)) return false;
    return @rename($tmp, $f);
}

/** json_encode 选项：保留中文；错误信息可能含非 UTF-8 字节，能替换就替换，绝不因它整体写盘失败。 */
function dfGuardJsonFlags()
{
    $f = JSON_UNESCAPED_UNICODE | JSON_PRETTY_PRINT;
    if (defined('JSON_INVALID_UTF8_SUBSTITUTE')) $f |= JSON_INVALID_UTF8_SUBSTITUTE;
    return $f;
}

/**
 * 上次成功连上的 MySQL 连接信息（含账密）。
 * ★ 为什么要落盘：PHP 每个请求都是独立进程，"运行时把账密丢进内存"跨请求就没了。
 *   运维把 sql.md 的账密清空后，还要能拿旧账密去连一次旧库做迁移，只能存盘。
 * ★ 安全性：文件 0600、点号开头，内容与 sql.md 里的明文同级敏感；迁移完成后可手工删除。
 */
function dfGuardMysqlMemoryFile()
{
    $dir = __DIR__ . '/data';
    if (!is_dir($dir)) { @mkdir($dir, 0755, true); }
    return $dir . '/.db_mysql.json';
}

function dfGuardReadMysqlMemory()
{
    $f = dfGuardMysqlMemoryFile();
    if (!is_file($f)) return array();
    $j = @json_decode((string)@file_get_contents($f), true);
    if (!is_array($j)) return array();
    foreach ($j as $side => $rec) {
        if (is_array($rec) && isset($rec['pass'])) $j[$side]['pass'] = dfGuardUnseal($rec['pass']);
    }
    return $j;
}

function dfGuardWriteMysqlMemory($mem)
{
    $f = dfGuardMysqlMemoryFile();
    $out = $mem;
    foreach ($out as $side => $rec) {
        if (is_array($rec) && isset($rec['pass'])) $out[$side]['pass'] = dfGuardSeal($rec['pass']);
    }
    $tmp = $f . '.' . getmypid() . '.tmp';
    if (@file_put_contents($tmp, json_encode($out, dfGuardJsonFlags()), LOCK_EX) === false) return false;
    @chmod($tmp, 0600);
    if (!@rename($tmp, $f)) { @unlink($tmp); return false; }
    @chmod($f, 0600);
    return true;
}

/**
 * 落盘账密的加解密：密钥由 config.php 的 SECRET_KEY 派生。
 * data/ 在站点目录内，万一被当静态文件读走，没有 config.php 也解不出账密；
 * 没有 openssl 扩展时退化为 base64（仍受 0600 保护）。SECRET_KEY 变更会导致解不出 → 迁移放弃，
 * 不会写坏数据。
 */
function dfGuardSeal($plain)
{
    $plain = (string)$plain;
    if (function_exists('openssl_encrypt')) {
        $key = hash('sha256', (defined('SECRET_KEY') ? SECRET_KEY : 'dfguard') . '|df_mysql_mem', true);
        $iv = function_exists('random_bytes') ? random_bytes(16) : openssl_random_pseudo_bytes(16);
        $ct = @openssl_encrypt($plain, 'aes-256-cbc', $key, OPENSSL_RAW_DATA, $iv);
        if ($ct !== false) return 'enc:' . base64_encode($iv . $ct);
    }
    return 'b64:' . base64_encode($plain);
}

function dfGuardUnseal($s)
{
    $s = (string)$s;
    if (strpos($s, 'enc:') === 0) {
        $raw = base64_decode(substr($s, 4), true);
        if ($raw === false || strlen($raw) < 17 || !function_exists('openssl_decrypt')) return '';
        $key = hash('sha256', (defined('SECRET_KEY') ? SECRET_KEY : 'dfguard') . '|df_mysql_mem', true);
        $pt = @openssl_decrypt(substr($raw, 16), 'aes-256-cbc', $key, OPENSSL_RAW_DATA, substr($raw, 0, 16));
        return $pt === false ? '' : $pt;
    }
    if (strpos($s, 'b64:') === 0) return (string)base64_decode(substr($s, 4));
    return $s;
}

/** 连上且判定健康后，记住这一侧的连接参数（同参数不重复写盘）。 */
function dfGuardRememberMysql($conn, $side)
{
    if ($side !== 'java' && $side !== 'web') return;
    if (!is_array($conn) || empty($conn['host'])) return;
    $rec = array(
        'host' => (string)$conn['host'], 'port' => (int)(isset($conn['port']) ? $conn['port'] : 3306),
        'name' => (string)$conn['name'], 'user' => (string)$conn['user'], 'pass' => (string)$conn['pass'],
        'ts'   => time(),
    );
    // 指纹里不放明文密码：用得是截断哈希，落盘也可接受
    $sig = md5(json_encode(array($rec['host'], $rec['port'], $rec['name'], $rec['user'],
        dfGuardPwdFingerprint($rec['pass']))));
    $mem = dfGuardReadMysqlMemory();
    if (isset($mem[$side]['sig']) && $mem[$side]['sig'] === $sig) return;   // 没变，不重复写
    $rec['sig'] = $sig;
    $mem[$side] = $rec;
    dfGuardWriteMysqlMemory($mem);
}

/** 密码指纹：只用于身份比较，绝不把明文密码写进 .db_guard.json。 */
function dfGuardPwdFingerprint($pass)
{
    $p = (string)$pass;
    if ($p === '') return '';
    return substr(hash('sha256', 'dfguard|' . $p), 0, 16);
}

/** 连接身份：库名/地址/端口/账号/密码指纹（密码只存指纹）。 */
function dfGuardIdentity($conn)
{
    return array(
        'db'   => isset($conn['name']) ? (string)$conn['name'] : '',
        'host' => isset($conn['host']) ? (string)$conn['host'] : '',
        'port' => isset($conn['port']) ? (int)$conn['port'] : 0,
        'user' => isset($conn['user']) ? (string)$conn['user'] : '',
        'pwd'  => isset($conn['pass']) ? dfGuardPwdFingerprint($conn['pass']) : '',
    );
}

/** 每侧的核心表：这些表集体归零 = 库被清空的最可靠信号 */
function dfGuardCoreTables($side)
{
    if ($side === 'java') {
        return array('users', 'game_transactions', 'weblogin_credentials', 'web_player_bans');
    }
    return array('web_item_sn', 'web_sn_stock', 'web_sn_log');
}

/**
 * 当前处于块状态的侧（供 sync.php 拒绝握手 / 登录页横幅读取，不打库）。
 * ★ 只在「仍是 MySQL 模式」时才返回内容：已经切到 db（包括运维清空账密、留空模式转 db）时，
 *   历史 block 记录不应再拦人。
 * ★ 2026-12-19：「安全保护」的语义（见文件头）：
 *     · 有待确认的变更（need_ack）且保护仍为 false → 继续拦（数据安全第一，等人工核对）；
 *     · 有待确认的变更但保护已改回 true      → 视为人工已确认，放行（落盘由 dbOpen 的体检完成）；
 *     · 没有待确认变更、保护被手工关闭      → 不拦（运维明确选择关防护）；
 *     · 没有待确认变更、保护开启            → 按历史 block 拦。
 */
function dfGuardBlockedSides()
{
    $guard = true;
    if (function_exists('sqlMdDbConfig')) {
        $c = sqlMdDbConfig();
        if (!isset($c['mode']) || $c['mode'] !== 'mysql') return array();
        if (isset($c['guard'])) $guard = (bool)$c['guard'];
    }
    $st = dfGuardReadState();
    $out = array();
    foreach ($st as $side => $s) {
        if ($side !== 'java' && $side !== 'web') continue;   // 跳过 _switch 等元数据
        if (!is_array($s) || !isset($s['mode']) || $s['mode'] !== 'block' || empty($s['alert'])) continue;
        $ack = !empty($s['need_ack']);
        if ($ack && $guard) continue;          // 已改回 true = 人工已确认
        if (!$ack && !$guard) continue;        // 手工关防护且无待确认变更
        $out[] = $side . '库：' . $s['alert'];
    }
    return $out;
}

/** 某侧的块原因（dbOpen 抛异常用） */
function dfGuardBlockReason($side)
{
    $st = dfGuardReadState();
    $hint = '';
    if (isset($st[$side]) && is_array($st[$side]) && !empty($st[$side]['need_ack'])) {
        $guard = true;
        if (function_exists('sqlMdDbConfig')) {
            $c = sqlMdDbConfig();
            if (isset($c['guard'])) $guard = (bool)$c['guard'];
        }
        $hint = $guard
            ? ' 已把 sql.md 的「安全保护」改回 true（= 我已确认本次变更），下一次请求会自动以新配置为基线恢复运行。'
            : ' 核对无误后，把 sql.md 的「安全保护」改回 true（= 我已确认本次变更）即可恢复运行。';
    }
    if (isset($st[$side]['alert']) && $st[$side]['alert']) return (string)$st[$side]['alert'] . $hint;
    return '数据库状态异常（身份与上次运行不一致），已停止操作并拒绝握手，请检查 sql.md 数据库配置段。' . $hint;
}

/**
 * 纯判定函数（可单测）：给定上次体检快照与本次观测，返回 mode。
 * @param array|null $prev   上次快照：db/host/port/user/pwd/tables/rows/core/ts
 * @param array      $now    本次观测：db/host/port/user/pwd/tables(array)/rows(int)/core(array 表=>行数)
 * @return array    array('mode' => 'ok'|'recover'|'block', 'why' => string, 'changed' => array)
 */
function dfGuardDecide($prev, $now)
{
    $db = isset($now['db']) ? (string)$now['db'] : '';
    $host = isset($now['host']) ? (string)$now['host'] : '';
    $port = isset($now['port']) ? (int)$now['port'] : 0;

    // 没上次快照 → 首次见，先记账不报警（部署/状态文件被删后的正常冷启动）
    if (!is_array($prev) || empty($prev)) {
        return array('mode' => 'ok', 'why' => 'bootstrap', 'changed' => array());
    }
    $pdb = isset($prev['db']) ? (string)$prev['db'] : '';
    $phost = isset($prev['host']) ? (string)$prev['host'] : '';
    $pport = isset($prev['port']) ? (int)$prev['port'] : 0;

    // 身份变化（库名/主机/端口/账号/密码）→ 指错了地方或账密被改：块，绝不往里写。
    // ★ 账号/密码指纹是 2026-12-19 才加进状态的：老状态没有这两个键时不比较，避免升级即误报。
    $changed = array();
    if ($pdb !== $db)     $changed[] = '库名 ' . ($pdb === '' ? '?' : $pdb) . ' → ' . $db;
    if ($phost !== $host) $changed[] = '地址 ' . ($phost === '' ? '?' : $phost) . ' → ' . $host;
    if ($pport !== $port) $changed[] = '端口 ' . $pport . ' → ' . $port;
    if (isset($prev['user']) && (string)$prev['user'] !== (string)(isset($now['user']) ? $now['user'] : '')) {
        $changed[] = '账号 ' . (string)$prev['user'] . ' → ' . (string)(isset($now['user']) ? $now['user'] : '');
    }
    if (isset($prev['pwd']) && (string)$prev['pwd'] !== (string)(isset($now['pwd']) ? $now['pwd'] : '')) {
        $changed[] = '密码已变更';
    }
    if ($changed) {
        return array('mode' => 'block', 'why' => 'identity_mismatch', 'changed' => $changed);
    }

    $core = dfGuardCoreTables($pdb === 'caoyuanphp' || strpos($pdb, 'php') !== false ? 'web' : 'java');
    // 用 prev 记忆的侧别更稳；这里退化用库名猜，调用方会以 $side 覆盖 core 集合
    $tables = isset($now['tables']) ? $now['tables'] : array();
    $coreNow = isset($now['core']) && is_array($now['core']) ? $now['core'] : array();
    $rows = isset($now['rows']) ? (int)$now['rows'] : -1;
    $prevRows = isset($prev['rows']) ? (int)$prev['rows'] : 0;

    // 核心表一张不剩 → 库被连根清空/删库：走 recover（重建+补推+等 Java）
    $haveCore = 0;
    foreach ($core as $t) { if (in_array($t, $tables, true)) $haveCore++; }
    if ($haveCore === 0 && !empty($prev['tables'])) {
        return array('mode' => 'recover', 'why' => 'tables_wiped');
    }

    // 表都在但整体行数塌了（<=2% 或绝对空）→ 被清空：recover
    if ($rows >= 0 && $prevRows > 0) {
        $floor = max(50, (int)($prevRows * 0.02));
        if ($rows <= $floor) {
            return array('mode' => 'recover', 'why' => 'rows_wiped');
        }
        // 核心表精确计数佐证（TABLE_ROWS 是估计值，避免误判）
        $zeroCore = 0;
        $checkedCore = 0;
        foreach ($coreNow as $t => $c) {
            $checkedCore++;
            if ((int)$c <= 0) $zeroCore++;
        }
        if ($checkedCore > 0 && $zeroCore === $checkedCore) {
            return array('mode' => 'recover', 'why' => 'core_zeroed');
        }
    }

    return array('mode' => 'ok', 'why' => 'healthy');
}

/**
 * 连接后体检（在 initTables 之前调用，块模式直接抛，避免往可疑库里建表）。
 * @return string 'ok'|'recover'|'block'
 */
function dfGuardCheck($mdb, $conn, $side)
{
    $st = dfGuardReadState();
    $prev = isset($st[$side]) && is_array($st[$side]) ? $st[$side] : null;
    $now = time();

    $guard = true;
    if (function_exists('sqlMdDbConfig')) {
        $c = sqlMdDbConfig();
        if (isset($c['guard'])) $guard = (bool)$c['guard'];
    }

    // ★ 人工确认：上次因配置/账密变更被拦下（need_ack），运维把「安全保护」改回 true
    //   → 丢掉旧基线，本次按 bootstrap 重新记账（不报警），告警清除。
    if (is_array($prev) && !empty($prev['need_ack']) && $guard) {
        dfGuardLog('dbGuard[' . $side . '] 运维已确认配置变更（安全保护=true），以当前配置为新基线');
        $prev = null;
    }
    // 待确认且保护仍为 false → 继续停止（不查库、不放行），防止往可疑库里写
    if (is_array($prev) && !empty($prev['need_ack'])) {
        return 'block';
    }

    // 节流：刚体检过 → 直接沿用缓存判定（块/恢复态也一样缓存，行为一致）
    if (is_array($prev) && isset($prev['ts']) && ($now - (int)$prev['ts']) < DF_GUARD_TTL
        && in_array(isset($prev['mode']) ? $prev['mode'] : '', array('ok', 'recover', 'block'), true)) {
        if ($prev['mode'] !== 'block') dfGuardRememberMysql($conn, $side);
        return $prev['mode'];
    }

    $id = dfGuardIdentity($conn);

    // ---- 完整体检 ----
    $tables = array();
    $rs = $mdb->query("SELECT table_name FROM information_schema.tables WHERE table_schema='"
        . $mdb->escapeString($id['db']) . "'");
    if ($rs) {
        while ($row = $rs->fetchArray(SQLITE3_ASSOC)) $tables[] = (string)$row['table_name'];
    }
    $estRows = 0;
    $rs = $mdb->query("SELECT SUM(TABLE_ROWS) s FROM information_schema.tables WHERE table_schema='"
        . $mdb->escapeString($id['db']) . "'");
    if ($rs && ($row = $rs->fetchArray(SQLITE3_ASSOC))) $estRows = (int)$row['s'];

    $core = dfGuardCoreTables($side);
    $coreNow = array();
    foreach ($core as $t) {
        if (!in_array($t, $tables, true)) continue;
        $v = dfGuardScalar($mdb, "SELECT COUNT(*) FROM `" . $t . "`");
        if ($v !== null) $coreNow[$t] = (int)$v;
    }

    $nowInfo = array_merge($id, array('tables' => $tables, 'rows' => $estRows, 'core' => $coreNow));
    $decide = dfGuardDecide($prev, $nowInfo);
    $mode = $decide['mode'];

    // 记账：ok/recover 用当前身份覆盖基线；block 时**保留旧基线**（把配置改回原样即可自动恢复）
    $entry = is_array($prev) ? $prev : array();
    $entry['tables'] = count($tables);
    $entry['rows']   = $estRows;
    $entry['core']   = $coreNow;
    $entry['ts']     = $now;
    $entry['mode']   = $mode;
    if ($mode !== 'block') {
        $entry['db'] = $id['db']; $entry['host'] = $id['host']; $entry['port'] = $id['port'];
        $entry['user'] = $id['user']; $entry['pwd'] = $id['pwd'];
        $entry['alert'] = null;
        unset($entry['need_ack'], $entry['guard_written']);
    }

    if ($mode === 'block') {
        $entry['need_ack'] = true;
        $changed = isset($decide['changed']) ? $decide['changed'] : array();
        $entry['alert'] = 'sql.md 里这一侧的数据库连接信息与上次运行不一致'
            . ($changed ? '（' . implode('；', $changed) . '）' : '')
            . '。为避免写错库破坏数据，已停止对该库的一切操作并拒绝与 Java 握手。'
            . '若这是计划内变更（迁移 MySQL 库 / 换机 / 改账密），核对后把 sql.md 的「安全保护」改回 true 即可恢复；'
            . '若不是，请把配置改回原值。';

        // ★ 自动把「安全保护」改为 false：留下"发生过变更、尚未人工确认"的痕迹。
        //   只在原本是 true 时写一次；写不进去（只读）就只在日志里提示人工处理。
        if ($guard) {
            $w = function_exists('sqlMdSetGuard') ? sqlMdSetGuard(false) : false;
            $entry['guard_written'] = $w;
            if (!$w) dfGuardLog('dbGuard[' . $side . '] 自动关闭安全保护失败（sql.md 不可写？），请手工改为 false');
        }
    } elseif ($mode === 'recover') {
        $entry['alert'] = '检测到该库被清空（' . $decide['why'] . '），已执行自愈：补表结构并尝试从最近备份补推 SQL 数据，'
            . '随后放行 Java 握手补推其余数据。PHP 侧自有表（工单/订单/流水等）只能从备份恢复，请检查 debug.log 的补推明细。';
    }

    $st[$side] = $entry;
    dfGuardWriteState($st);

    if ($mode === 'block') {
        dfGuardLog('dbGuard[' . $side . '] ★ 块模式：' . $entry['alert']);
    } else {
        dfGuardRememberMysql($conn, $side);   // 健康连接才记住，供日后清空账密时迁移
        if ($mode === 'recover') {
            dfGuardLog('dbGuard[' . $side . '] ★ 恢复模式：' . $decide['why'] . '，行数 '
                . $estRows . '（上次 ' . (is_array($prev) ? (int)$prev['rows'] : 0) . '）');
        }
    }
    return $mode;
}

function dfGuardScalar($mdb, $sql)
{
    try {
        $rs = $mdb->query($sql);
        if ($rs && ($row = $rs->fetchArray(SQLITE3_ASSOC))) {
            foreach ($row as $v) return $v;
        }
    } catch (\Throwable $e) { return null; }
    return null;
}

function dfGuardLog($msg)
{
    if (function_exists('debugLog')) { debugLog($msg); return; }
    @error_log($msg);
}

/** 恢复模式动作：补表结构（db_schema_mysql.sql）+ 把仍为空的表从最近可读备份补推数据 */
function dfGuardRecover($mdb, $side)
{
    $done = array('schema' => 0, 'restored' => array(), 'skipped' => array(), 'err' => array());

    // 1) 缺的表用内置 schema 补（initTables 通常已经补过，这里是双保险）
    $schemaFile = __DIR__ . '/db_schema_mysql.sql';
    if (is_file($schemaFile) && is_readable($schemaFile)) {
        $done['schema'] = dfGuardApplySchema($mdb, $side, $schemaFile);
    }

    // 2) 仍为空的表 → 从最近一次可读备份补推（只补 0 行表，绝不覆盖有数据的表）
    try {
        $dump = dfGuardPickDump($side);
        if ($dump === null) {
            $done['skipped'][] = 'no_readable_dump';
        } else {
            $done['restored'] = dfGuardRestoreEmptyTables($mdb, $dump);
        }
    } catch (\Throwable $e) {
        $done['err'][] = $e->getMessage();
    }

    dfGuardLog('dbGuard[' . $side . '] 自愈执行明细: ' . json_encode($done, JSON_UNESCAPED_UNICODE));
    return $done;
}

/** 从 db_schema_mysql.sql 里把本侧缺失的表建出来（CREATE TABLE IF NOT EXISTS） */
function dfGuardApplySchema($mdb, $side, $schemaFile)
{
    $javaTables = function_exists('dbJavaTables') ? dbJavaTables() : array();
    $sql = (string)@file_get_contents($schemaFile);
    if ($sql === '') return 0;
    // 只认 CREATE TABLE 段：去掉 DROP/LOCK/UNLOCK（恢复期绝不能删表）
    $lines = preg_split('/\r\n|\r|\n/', $sql);
    $buf = '';
    $statements = array();
    foreach ($lines as $ln) {
        $t = trim($ln);
        if ($t === '' || $t[0] === '#' || strpos($t, '--') === 0) continue;
        if (preg_match('/^(DROP|LOCK|UNLOCK)\b/i', $t)) continue;
        $buf .= $ln . "\n";
        if (substr(rtrim($t), -1) === ';') {
            $statements[] = $buf;
            $buf = '';
        }
    }
    if (trim($buf) !== '') $statements[] = $buf;

    $created = 0;
    foreach ($statements as $s) {
        if (!preg_match('/^CREATE TABLE\s+(?:IF NOT EXISTS\s+)?`?([A-Za-z0-9_]+)`?/i', ltrim($s), $m)) continue;
        $tbl = $m[1];
        // 归属过滤：java 组表只准建到 java 侧，其余建到 web 侧
        if ($side === 'java') {
            if (!in_array($tbl, $javaTables, true)) continue;
        } else {
            if (in_array($tbl, $javaTables, true)) continue;
        }
        // 表已存在就跳过
        $v = dfGuardScalar($mdb, "SELECT COUNT(*) c FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='"
            . $mdb->escapeString($tbl) . "'");
        if ($v !== null && (int)$v > 0) continue;
        try {
            $stmt = preg_replace('/^CREATE TABLE\s+(?!IF NOT EXISTS)/i', 'CREATE TABLE IF NOT EXISTS ', ltrim($s), 1);
            $mdb->exec($stmt);
            $created++;
        } catch (\Throwable $e) {
            dfGuardLog('dbGuard: 建表失败 ' . $tbl . ': ' . $e->getMessage());
        }
    }
    return $created;
}

/** 挑一份最近的可读备份（库名出现在文件名里、年龄合规、按 mtime 新优先） */
function dfGuardPickDump($side)
{
    $st = dfGuardReadState();
    $dbName = isset($st[$side]['db']) ? (string)$st[$side]['db'] : '';
    if ($dbName === '') return null;
    $cands = array_merge(
        glob('/www/backup/dr*/*' . $dbName . '*.sql') ?: array(),
        glob('/www/backup/*' . $dbName . '*.sql') ?: array(),
        glob(__DIR__ . '/../backup/*' . $dbName . '*.sql') ?: array()
    );
    $best = null;
    $bestMt = 0;
    $now = time();
    foreach ($cands as $f) {
        if (!is_file($f) || !is_readable($f)) continue;
        $mt = @filemtime($f);
        if (!$mt || ($now - $mt) > DF_GUARD_BACKUP_MAX_AGE) continue;
        if ($mt > $bestMt) { $bestMt = $mt; $best = $f; }
    }
    return $best;
}

/**
 * 备份补推：只执行「目标表当前 0 行」的 INSERT / 缺失表的 CREATE，其余语句一律跳过。
 * 返回 array('表名' => 补推行数)。
 */
function dfGuardRestoreEmptyTables($mdb, $dumpFile)
{
    $out = array();
    $fh = @fopen($dumpFile, 'r');
    if (!$fh) return $out;
    $buf = '';
    $executed = 0;
    while (!feof($fh)) {
        $line = fgets($fh);
        if ($line === false) break;
        $buf .= $line;
        if (rtrim($line) === '' || substr(rtrim($line), -1) !== ';') continue;
        $stmt = trim($buf);
        $buf = '';
        if ($stmt === '') continue;
        if ($executed >= DF_GUARD_MAX_STMTS) break;
        if (preg_match('/^INSERT INTO\s+`?([A-Za-z0-9_]+)`?/i', $stmt, $m)) {
            $tbl = $m[1];
            $v = dfGuardScalar($mdb, "SELECT COUNT(*) c FROM `" . $tbl . "`");
            if ($v === null) continue;           // 表不存在：跳过（不该由备份建表）
            if ((int)$v > 0) continue;           // 有数据的表绝不覆盖
            try {
                $mdb->exec($stmt);
                $n = 1;
                $out[$tbl] = isset($out[$tbl]) ? $out[$tbl] + $n : $n;
                $executed++;
            } catch (\Throwable $e) {
                dfGuardLog('dbGuard: 补推 ' . $tbl . ' 失败: ' . $e->getMessage());
            }
        } elseif (preg_match('/^CREATE TABLE\s+(?:IF NOT EXISTS\s+)?`?([A-Za-z0-9_]+)`?/i', $stmt, $m)) {
            $tbl = $m[1];
            $v = dfGuardScalar($mdb, "SELECT COUNT(*) c FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='"
                . $mdb->escapeString($tbl) . "'");
            if ($v !== null && (int)$v > 0) continue;
            try {
                $stmt2 = preg_replace('/^CREATE TABLE\s+(?!IF NOT EXISTS)/i', 'CREATE TABLE IF NOT EXISTS ', $stmt, 1);
                $mdb->exec($stmt2);
                $executed++;
            } catch (\Throwable $e) {
                dfGuardLog('dbGuard: 恢复期建表 ' . $tbl . ' 失败: ' . $e->getMessage());
            }
        }
    }
    fclose($fh);
    return $out;
}

/**
 * 模式留空 + MySQL 账密不全（sqlMdDbConfig()['cleared']）= 运维打算放弃 MySQL 转 db：
 * 用上次保存的连接信息连一次旧库，连得上且库里确有数据 → 全量覆盖迁进 db；否则放弃，等 Java 推送。
 * ★ 一次性：状态里记 migrated，成功后绝不再执行——否则每次请求都会拿旧 MySQL 覆盖新数据。
 * ★ 失败 10 分钟内不重试，避免每个请求都去连一个已经下线的库。
 */
function dfGuardSwitchMigrateIfNeeded()
{
    static $done = false;
    if ($done) return;
    $done = true;
    if (!function_exists('sqlMdDbConfig') || !function_exists('sqlDbFile') || !function_exists('initTables')) return;
    if (!function_exists('dbSideOfTable')) return;
    $cfg = sqlMdDbConfig();
    if (empty($cfg['cleared'])) return;                        // 只接管「模式留空 + 账密不全」
    if (!class_exists('SdfMySqlDb')) return;

    // 双库切分还没确认：若 web.db 里还有存量待切分，绝不碰 Java.db（切分逻辑会把无标记的
    // Java.db 当"孤儿"改名重切，会把刚迁进去的数据搬走），等切分完成后的请求再迁。
    $fallback = !empty($GLOBALS['SDF_SPLIT_FALLBACK_WEB']);
    if ($fallback && is_file(str_replace('\\', '/', sqlDbFile('web')))) return;

    $st = dfGuardReadState();
    $sw = isset($st['_switch']) && is_array($st['_switch']) ? $st['_switch'] : array();
    if (!empty($sw['migrated'])) return;
    if (!empty($sw['attempt_ts']) && time() - (int)$sw['attempt_ts'] < 600) return;

    $mem = dfGuardReadMysqlMemory();
    if (!$mem) {
        $sw['migrated'] = true;
        $sw['mode'] = 'ok';
        $sw['alert'] = '运行模式已留空、MySQL 账密已清空（转 db），没有可用的上次连接信息，保持 db 运行并等待 Java 推送数据。';
        $st['_switch'] = $sw;
        dfGuardWriteState($st);
        dfGuardLog('dbGuard[switch] ' . $sw['alert']);
        return;
    }

    $sides = isset($sw['sides']) && is_array($sw['sides']) ? $sw['sides'] : array();
    $targets = array();
    foreach (array('java', 'web') as $side) {
        if (!empty($sides[$side]['ok']) || !empty($sides[$side]['givenup'])) continue;   // 已迁完/已放弃
        if (isset($mem[$side]) && is_array($mem[$side]) && !empty($mem[$side]['host'])) {
            $targets[$side] = array(
                'host' => $mem[$side]['host'], 'port' => (int)$mem[$side]['port'],
                'name' => $mem[$side]['name'], 'user' => $mem[$side]['user'], 'pass' => $mem[$side]['pass'],
            );
        }
    }
    if (!$targets) {
        $sw['migrated'] = true;
        $st['_switch'] = $sw;
        dfGuardWriteState($st);
        return;
    }

    // 多请求并发时只让一个进程真正迁移（另一个下次再说，迁移不是紧急路径）
    $lockFile = __DIR__ . '/data/.db_mysql.lock';
    $lk = @fopen($lockFile, 'c');
    if ($lk === false || !@flock($lk, LOCK_EX | LOCK_NB)) {
        if ($lk) @fclose($lk);
        return;
    }
    @set_time_limit(0);

    $okSides = array(); $errs = array(); $empty = array();
    try {
        foreach ($targets as $side => $conn) {
            // 连接失败 = 旧库已下线：放弃这一侧，不再重试（用户原则「不能用则退出，等 Java 推送」）
            try {
                $mdb = new SdfMySqlDb($conn, $side);
            } catch (\Throwable $e) {
                $errs[$side] = dfGuardClip($e->getMessage());
                $sides[$side]['givenup'] = 'error';
                continue;
            }
            // 连接成功后的迁移错误只是临时的（锁/磁盘），不放弃，稍后重试
            try {
                $mdb->enableExceptions(true);
                $mdb->busyTimeout(8000);
                if (!dfGuardMysqlLooksReal($mdb, $side)) {
                    $empty[] = $side;
                    $sides[$side]['givenup'] = 'empty';
                    continue;
                }
                $okSides[$side] = dfGuardMigrateSide($mdb, $side);
                $sides[$side] = array(
                    'ok' => empty($okSides[$side]['errors']), 'tables' => $okSides[$side]['tables'],
                    'rows' => $okSides[$side]['rows'], 'errors' => array_slice($okSides[$side]['errors'], 0, 5),
                    'skipped' => array_slice($okSides[$side]['skipped'], 0, 10), 'ts' => time(),
                );
                $mdb->close();
            } catch (\Throwable $e) {
                $errs[$side] = dfGuardClip($e->getMessage());
            }
        }
    } finally {
        @flock($lk, LOCK_UN);
        @fclose($lk);
    }

    $sw['sides'] = $sides;
    $sw['attempt_ts'] = time();
    $allDone = true;
    foreach (array('java', 'web') as $side) {
        if (!isset($mem[$side]['host'])) continue;
        if (empty($sides[$side]['ok']) && empty($sides[$side]['givenup'])) $allDone = false;
    }
    if ($allDone) {
        $sw['migrated'] = true;
        $parts = array(); $errSides = array();
        foreach ($sides as $side => $r) {
            if (!empty($r['ok'])) $parts[] = $side . ' ' . (int)$r['tables'] . ' 表/' . (int)$r['rows'] . ' 行';
            elseif (!empty($r['errors'])) $errSides[] = $side;
        }
        if ($parts && !$errSides) {
            $sw['mode'] = 'recover';
            $sw['alert'] = 'MySQL 配置已清空，已用上次连接信息把旧库数据全量迁移进 db（' . implode('，', $parts)
                . '）。请检查 debug.log 明细，确认无误后可删除 data/.db_mysql.json。';
        } elseif ($parts) {
            $sw['mode'] = 'recover';
            $sw['alert'] = 'MySQL 配置已清空，数据已部分迁进 db（' . implode('，', $parts) . '），'
                . implode('，', $errSides) . ' 有错误，请检查 debug.log 后手工核对。';
        } else {
            $sw['mode'] = 'ok';
            $sw['alert'] = 'MySQL 配置已清空，但旧连接不可用'
                . ($errs ? '（' . implode('；', $errs) . '）' : '')
                . ($empty ? '（' . implode('，', $empty) . ' 库内没有数据）' : '')
                . '，保持 db 运行并等待 Java 推送数据。';
        }
    } else {
        $sw['mode'] = 'recover';
        $sw['alert'] = 'MySQL 配置已清空，数据迁移未完成，稍后自动重试（详见 debug.log）。';
    }

    // 迁移确实写过 Java.db 时补一个切分完成标记：
    // 没有 web.db 的全新部署里 dbSplit 不会写它，缺了它下一请求会把 Java.db 当"孤儿"改名重切。
    if ($fallback && !empty($sides['java']['ok'])) {
        @file_put_contents(str_replace('\\', '/', sqlDbFile('java')) . '.splitdone', date('c') . " mysql-merge\n");
        unset($GLOBALS['SDF_SPLIT_FALLBACK_WEB']);   // Java.db 已写全，本请求起恢复独立库
    }

    $st['_switch'] = $sw;
    dfGuardWriteState($st);
    dfGuardLog('dbGuard[switch] ' . $sw['alert']);
}

/** 截断并保证 UTF-8 合法（MySQL 错误信息可能是 latin1，直接 json_encode 会整体失败）。 */
function dfGuardClip($s, $n = 300)
{
    $s = (string)$s;
    if (function_exists('mb_check_encoding') && !mb_check_encoding($s, 'UTF-8')) {
        $s = function_exists('mb_convert_encoding') ? mb_convert_encoding($s, 'UTF-8', 'UTF-8') : @iconv('UTF-8', 'UTF-8//IGNORE', $s);
    }
    if (strlen($s) > $n) $s = substr($s, 0, $n) . '…';
    return $s;
}

/** MySQL 侧的表名清单 */
function dfGuardMysqlTables($mdb)
{
    $out = array();
    $m = $mdb->getMysqli();
    if ($m instanceof mysqli && ($rs = $m->query('SHOW TABLES'))) {
        while ($r = $rs->fetch_row()) $out[] = (string)$r[0];
        $rs->free();
    }
    return $out;
}

/** 这个 MySQL 库是否"确有数据"：至少一行。空库不迁（否则会把 db 里的新数据全删光）。 */
function dfGuardMysqlLooksReal($mdb, $side)
{
    $tables = dfGuardMysqlTables($mdb);
    if (!$tables) return false;
    foreach ($tables as $t) {
        if (dbSideOfTable($t) !== $side) continue;
        $v = dfGuardScalar($mdb, "SELECT COUNT(*) FROM `" . str_replace('`', '', $t) . "`");
        if ($v !== null && (int)$v > 0) return true;
    }
    return false;
}

/**
 * 把 MySQL 一侧的全部数据「全量覆盖」进对应的 SQLite 文件（Java.db / web.db）。
 *   · 先用 initTables() 以 SQLite 原生方言建好本侧全部表（含索引），再逐表搬：
 *     DELETE 全表 + 逐行 INSERT（列取双方交集），整表一个事务，失败回滚保留旧数据；
 *   · 行数据用预处理语句绑定，BLOB / NULL / 整型 / 浮点按列类型正确绑定，不会被字符串拼接破坏；
 *   · MySQL 用 MYSQLI_USE_RESULT 流式读取，大表也不会把内存撑爆。
 * @return array tables/rows/skipped/errors
 */
function dfGuardMigrateSide($mdb, $side)
{
    $m = $mdb->getMysqli();
    if (!($m instanceof mysqli)) throw new \Exception('MySQL 句柄不可用');
    $file = str_replace('\\', '/', sqlDbFile($side));
    $dir = dirname($file);
    if (!is_dir($dir)) @mkdir($dir, 0755, true);

    $db = new SQLite3($file);
    $db->enableExceptions(true);
    $db->exec('PRAGMA busy_timeout=8000');   // ★ 先设超时，切 journal_mode 也要等锁
    try { $db->exec('PRAGMA journal_mode=WAL'); } catch (\Throwable $e) { /* 已是 WAL 即可 */ }
    $db->exec('PRAGMA synchronous=NORMAL');
    initTables($db, $side);

    $res = array('tables' => 0, 'rows' => 0, 'skipped' => array(), 'errors' => array());
    foreach (dfGuardMysqlTables($mdb) as $t) {
        if (dbSideOfTable($t) !== $side) continue;
        $exists = (int)$db->querySingle("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='"
            . $db->escapeString($t) . "'");
        if ($exists === 0) { $res['skipped'][] = $t . '(本地无此表)'; continue; }

        // 列交集：以本地（SQLite）结构为准，只搬双方都有的列
        $scols = array();
        $r = $db->query('PRAGMA table_info(`' . $t . '`)');
        while ($c = $r->fetchArray(SQLITE3_ASSOC)) $scols[(string)$c['name']] = strtoupper((string)$c['type']);
        $mcols = array();
        if ($rs = $m->query('SHOW COLUMNS FROM `' . str_replace('`', '', $t) . '`')) {
            while ($c = $rs->fetch_assoc()) $mcols[] = (string)$c['Field'];
            $rs->free();
        }
        $cols = array_values(array_intersect($mcols, array_keys($scols)));
        if (!$cols) { $res['skipped'][] = $t . '(无公共列)'; continue; }

        $qcols = '`' . implode('`,`', $cols) . '`';
        $rs = null;
        $db->exec('BEGIN IMMEDIATE');
        try {
            $db->exec('DELETE FROM `' . $t . '`');   // 全量覆盖
            $rs = $m->query('SELECT ' . $qcols . ' FROM `' . str_replace('`', '', $t) . '`', MYSQLI_USE_RESULT);
            if (!$rs) throw new \Exception('读取失败: ' . $m->error);
            $ins = $db->prepare('INSERT INTO `' . $t . '` (' . $qcols . ') VALUES ('
                . implode(',', array_fill(0, count($cols), '?')) . ')');
            $n = 0;
            while ($row = $rs->fetch_assoc()) {
                foreach ($cols as $i => $cn) {
                    $v = $row[$cn];
                    if ($v === null)          $ty = SQLITE3_NULL;
                    elseif (is_int($v))       $ty = SQLITE3_INTEGER;
                    elseif (is_float($v))     $ty = SQLITE3_FLOAT;
                    elseif (strpos($scols[$cn], 'BLOB') !== false) $ty = SQLITE3_BLOB;
                    else                      $ty = SQLITE3_TEXT;
                    $ins->bindValue($i + 1, $v, $ty);
                }
                $ins->execute();
                $ins->reset();
                $n++;
            }
            $rs->free();
            $rs = null;
            $ins->close();
            $db->exec('COMMIT');
            $res['tables']++;
            $res['rows'] += $n;
        } catch (\Throwable $e) {
            if ($rs instanceof mysqli_result) { try { $rs->free(); } catch (\Throwable $_) {} }
            try { $db->exec('ROLLBACK'); } catch (\Throwable $_) {}
            $res['errors'][] = dfGuardClip($t . ':' . $e->getMessage());
        }
    }
    $db->close();
    return $res;
}

/**
 * 管理登录页横幅：有未消除的护栏告警时就亮出来（块/恢复态都会显示）。
 * 告警是派生状态：数据库恢复健康后下一次体检自动转 ok，横幅随之消失。
 */
function dfGuardAdminBanner()
{
    $st = dfGuardReadState();
    $labels = array('java' => 'Java 库(caoyuanjava)', 'web' => 'PHP 库(caoyuanphp)', '_switch' => 'MySQL→db 切换');
    $msgs = array();
    foreach ($st as $side => $s) {
        if (!isset($labels[$side])) continue;
        if (!is_array($s) || empty($s['alert'])) continue;
        if (!in_array(isset($s['mode']) ? $s['mode'] : '', array('block', 'recover'), true)) continue;
        $label = $labels[$side];
        $tip = $s['mode'] === 'block' ? '已停止操作并拒绝握手' : '自愈/迁移进行中';
        $extra = '';
        if (!empty($s['need_ack'])) {
            $guard = true;
            if (function_exists('sqlMdDbConfig')) {
                $c = sqlMdDbConfig();
                if (isset($c['guard'])) $guard = (bool)$c['guard'];
            }
            $extra = $guard ? '（已确认，下一次请求自动恢复）' : '（核对后把 sql.md 的「安全保护」改回 true 即可恢复）';
        }
        $msgs[] = '<b>[' . htmlspecialchars($label) . ']</b> ' . htmlspecialchars((string)$s['alert'])
            . ' <span style="opacity:.8">(' . htmlspecialchars($tip) . ')</span>'
            . ($extra === '' ? '' : '<br><span style="opacity:.85">' . htmlspecialchars($extra) . '</span>');
    }
    if (!$msgs) return '';
    $css = '<style>.df-guard-banner{margin:0 0 14px;padding:10px 12px;border:1px solid #f85149;'
        . 'border-radius:8px;background:#3d1416;color:#ffb3b3;font-size:12px;line-height:1.6;text-align:left;}'
        . '.df-guard-banner b{color:#ff8f8f;}</style>';
    return $css . '<div class="df-guard-banner">⚠ 数据库安全护栏告警：<br>' . implode('<br>', $msgs) . '</div>';
}

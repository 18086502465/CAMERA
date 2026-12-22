#!/bin/bash
# ==============================================================================
# 测试相机数据增量清理（每小时 :15 执行，root）
#
# 【2026-11-12 改名：cleanup-zk54-incremental.sh → cleanup-test-cameras.sh】
#   原名带 "ZK54"，看起来像一次性产线专用脚本，而它实际是**每小时在跑的通用清理任务**，
#   下一位维护者检索「test 清理」搜不到它，容易误判为废弃脚本。
#   日志文件名**故意保持** cleanup_zk54.log 不变 —— logrotate 按**路径**配置，
#   改日志名会让新文件脱离轮转、无限增长（现场每小时追加，长期吃满数据盘）。
#
# 【2026-11-05 职责重构：从"硬编码白名单"改为"按相机类型判定"】
#
# 旧版：KEEP="'DA8119489','DA4733319'" 写死在脚本里。
#   → 加一台真实相机必须改脚本并重跑，改漏即误删真实数据；
#   → 相机属性无法在系统内表达。
#
# 新版：真实相机由数据库字段 camera_type='REAL' 标记（dim_camera 为权威源，
#       camera_status 为冗余副本），脚本**只读不判** —— 标记即生效，脚本永不需要改。
#
# 保护集合（Protected Set）= 以下三者取并集：
#   ① dim_camera 中 camera_type='REAL' 且 is_deleted=0 的相机（权威源）
#   ② camera_status 中 camera_type='REAL' 且 is_active=1 的相机（冗余副本）
#      → 任一表标记 REAL 即受保护：单表漏更新不会导致误删
#   ③ 环境变量 PROTECTED_CODES（运维临时加码，不必改代码）
#
# 清理范围 = 保护集合之外的一切（TEST 相机 + 不在任何相机表中的孤儿数据）。
#
# 三道防误删防线（详见 docs/archive/方案-相机类型隔离与测试相机数据清理-20261105.md）：
#   防线一：双表 OR 保护（任一表标 REAL 即跳过）
#   防线二：保护集合为空 → 判定"标记被整体误改" → 中止本轮 + 告警
#   防线三：单轮待删量超阈值 → 中止本轮 + 告警
#   附加：清理后自检 REAL 相机数据是否减少（事后检测）
#
# 幂等性：判据是"相机类型"而非"处理状态标记"，重复执行第二次影响 0 行。
#   flock 独占锁防并发重入；中途失败下一轮自动补齐。
#
# 顺序铁律：先删库 → 再删磁盘 → 最后清图片指针。
#   若顺序反过来（先删文件），删库失败会留下"有记录无文件"的坏数据（页面裂图）；
#   先删库后删文件失败，最坏只是留下孤儿文件，下一轮自动清。
#
# 【2026-12-13 增补第 5 步：同步失效图片指针】
#   现象：相机看板「采集图片」列 10 台 TEST 相机全部破图，
#         且这 10 台的 last_upload_at 显示"刚刚"，让上传时效判定误以为正常。
#   根因：本脚本删掉了图片文件与 defect_image_file 行，却没动
#         camera_status.latest_image_path / last_upload_at —— 那是**另一张表**，
#         指针长期指向已被删除的文件。实测这 10 台 defect_image_file 均为 0 行。
#   修复：删库删盘之后，把非保护相机的这两个列置 NULL。
#         图不在了，指针就必须失效：NULL 才是「没有可用图片」的正确表达。
#         顺带消除 DA8119487 的占位哨兵 last_upload_at=2026-01-01（永久卡异常）。
#         只清非保护集合，REAL 相机一行不碰（与第 5 步自检同一口径）。
#
# 【2026-12-13 二次扩展：从「清图片」扩展到「清上报数据」】
#   现象：本脚本此前只清图片链路（file/box/batch/camera_images/磁盘/指针），
#         TEST 相机上报的其他数据从不清理 —— 心跳明细 fact_camera_heartbeat
#         实测 39 万行（仅靠 31 天守卫兜底），上传流水峰值日增 16.6 万行，
#         TEST 异常事件永久占用告警页。更严重的是：统计聚合按心跳差分算检测量，
#         图片被删但心跳还在 → agg_* 里 TEST 相机持续贡献假产能
#         （ZK54 CV1-4：18831 缺陷计数、图片 0）。
#   目标：定期清理 TEST 相机上报的数据、图片及其他关联信息，且**不做任何统计处理**。
#   新增清理（均按保护集之外判定，保留短窗口，避免与实时写入/02:45 聚合争抢）：
#     ① fact_camera_heartbeat     心跳明细       保留 TEST_KEEP_HOURS（默认 1h）
#     ② defect_image_upload_log   上传流水       保留 TEST_KEEP_HOURS（默认 1h）
#     ③ sys_exception_event       异常事件       仅 CAMERA/IMAGE 类，保留 TEST_EVENT_KEEP_HOURS（默认 24h）
#   明确不清：
#     · agg_* / report_snapshot —— 用户约束「不做统计处理」；清理源数据后统计自然不再产出 TEST 行；
#     · camera_status / fact_camera_status_current 的计数列 —— 心跳每 5s 累加，清 0 立刻回填，
#       且展示层已用 REAL 口径排除 TEST 产能（f78a4df），清计数无意义还会破坏在线状态展示。
#   总开关 CLEAN_TEST_REPORT_DATA=0 可一键回退到「只清图片 + 指针」的既有行为。
#   单轮上限 TEST_MAX_DELETE（默认 20 万行/表）+ 分批 TEST_BATCH（默认 5000），积压多轮收敛。
#   同步扩展：第 6 步自检新增 REAL 心跳/流水行数比对（防误删）、汇总日志新增 heartbeat/uploadLog/event。
#
# 【2026-11-07 删目录改为「先改名后删除」】
#   现象：CLEANUP_FAILED 间歇性报「删除磁盘目录失败」，集中在 TEST 相机目录
#         （DA9467294 单目录 907MB / 数千文件，且每小时仍在上传），
#         同一目录 18:15 失败、19:15 成功；rm 在 3 秒内返回，权限正常。
#   根因：TEST 相机持续上传，`rm -rf` 递归删完内容后 `rmdir` 时新文件刚被创建
#         → ENOTEMPTY。删除失败但目录其实已空 99%，下一轮又从头删，形成拉锯。
#   修复：先把目录原子 `mv` 到 trash 区（同文件系统，rename 是原子操作），
#         上传端随即在原路径重新 mkdir 并写入新目录，旧目录瞬间静止 → 再 rm 干净。
#         同时记录 rm 的真实 stderr 与目录状态，失败不再只有一句「失败」。
#
# 【2026-11-07 告警改为「同一问题只占一行 + 自动恢复」】
#   现象：同一失败原因连 4 轮 = 4 条未恢复告警，且成功后永不关闭（现场累积 12 条）。
#   修复：本轮失败时若已有未恢复的 CLEANUP_FAILED 就原地更新（不新增行）；
#         本轮全绿时把未恢复的 CLEANUP_FAILED 全部置为已恢复。
#         告警页反映「当前状态」，不是「历史次数」。
#
# 频率：cron 每小时 :15（root）
# 日志：/main/app/data/backup/cleanup_zk54.log（追加，分级 INFO/WARN/ERROR）
#
# 可配置环境变量（建议写进 /etc/default/camera-detection）：
#   MYSQL_PASSWORD          数据库口令（必需）
#   IMG_ROOT                图片根目录
#   LOG                     日志文件路径
#   LOCK                    锁文件路径
#   DB_NAME / DB_HOST / DB_USER
#   PROTECTED_CODES         额外保护的真实相机编号（逗号分隔，运维临时加码用）
#   MAX_SINGLE_DELETE       单轮允许删除的 defect_image_file 最大行数（默认 50000）
#   ALLOW_EMPTY_PROTECT     0（默认）/1。纯测试环境（没有任何 REAL 相机）设为 1：
#                           保护集合为空时跳过本轮清理、不写告警，并把历史 CLEANUP_FAILED 告警关掉
#                           （默认 0 仍按防线二中止并告警，生产机不要动它）
#   TRASH                   待删中转目录（默认 /main/app/data/images/.cleanup-trash，
#                           必须与 IMG_ROOT 同文件系统；勿指到 IMG_ROOT 内部）
#   NO_TEST_SKIP            1（默认）：两表都没有 TEST 相机时本轮直接跳过（不执行任何删除/统计 SQL）；
#                           0：回退旧口径（清保护集之外，含孤儿数据）
#   CLEAN_TEST_REPORT_DATA  0 关闭心跳/流水/事件清理；默认 1 开启
#
# 参数：
#   --dry-run          只统计与打印将要删除的范围，不实际删除
#   --keep-codes LIST  临时覆盖保护集合（逗号分隔），仅本轮生效
#
# 退出码：0=成功；2=有步骤失败；3=保护集合为空而中止；4=超阈值中止；5=未获锁跳过
# ==============================================================================
set -uo pipefail

# --- 口令来源 ----------------------------------------------------------------
# 优先从 /etc/default/camera-detection 读（640 root:root）——
# cron 文件是全局可读的，把口令写进 cron 等于把库口令公开给所有本地用户。
# 找不到该文件时回退到已导出的 MYSQL_PASSWORD 环境变量（手工调试用）。
#
# ★ 但「调用方显式传入的值必须优先于该文件」：
#   运维临时收紧阈值 / 回归测试降到 2 行时，写在外面的 MAX_SINGLE_DELETE=2 不能被
#   /etc/default 里的 50000 覆盖，否则防线三（超阈值中止）根本没法验证 —— 现场实测：
#   迁移把 MAX_SINGLE_DELETE 写进 /etc/default 后，防线三回归从「退出码 4」变成「退出码 0」，
#   而且真的删了数据。所以先记住外部值，source 之后再盖回去。
_ENV_MAX_SINGLE_DELETE="${MAX_SINGLE_DELETE:-}"
_ENV_PROTECTED_CODES="${PROTECTED_CODES:-}"
_ENV_ALLOW_EMPTY_PROTECT="${ALLOW_EMPTY_PROTECT:-}"
# 2026-12-13 二次扩展：新增清理开关/窗口/批量配置同样遵循「调用方显式值优先于 /etc/default」
_ENV_CLEAN_TEST_REPORT_DATA="${CLEAN_TEST_REPORT_DATA:-}"
_ENV_TEST_KEEP_HOURS="${TEST_KEEP_HOURS:-}"
_ENV_TEST_EVENT_KEEP_HOURS="${TEST_EVENT_KEEP_HOURS:-}"
_ENV_TEST_BATCH="${TEST_BATCH:-}"
_ENV_TEST_MAX_DELETE="${TEST_MAX_DELETE:-}"
_ENV_NO_TEST_SKIP="${NO_TEST_SKIP:-}"
if [[ -z "${MYSQL_PASSWORD:-}" && -r /etc/default/camera-detection ]]; then
  # shellcheck disable=SC1091
  . /etc/default/camera-detection
fi
[[ -n "$_ENV_MAX_SINGLE_DELETE" ]] && MAX_SINGLE_DELETE="$_ENV_MAX_SINGLE_DELETE"
[[ -n "$_ENV_PROTECTED_CODES" ]] && PROTECTED_CODES="$_ENV_PROTECTED_CODES"
[[ -n "$_ENV_ALLOW_EMPTY_PROTECT" ]] && ALLOW_EMPTY_PROTECT="$_ENV_ALLOW_EMPTY_PROTECT"
[[ -n "$_ENV_CLEAN_TEST_REPORT_DATA" ]] && CLEAN_TEST_REPORT_DATA="$_ENV_CLEAN_TEST_REPORT_DATA"
[[ -n "$_ENV_TEST_KEEP_HOURS" ]] && TEST_KEEP_HOURS="$_ENV_TEST_KEEP_HOURS"
[[ -n "$_ENV_TEST_EVENT_KEEP_HOURS" ]] && TEST_EVENT_KEEP_HOURS="$_ENV_TEST_EVENT_KEEP_HOURS"
[[ -n "$_ENV_TEST_BATCH" ]] && TEST_BATCH="$_ENV_TEST_BATCH"
[[ -n "$_ENV_TEST_MAX_DELETE" ]] && TEST_MAX_DELETE="$_ENV_TEST_MAX_DELETE"
[[ -n "$_ENV_NO_TEST_SKIP" ]] && NO_TEST_SKIP="$_ENV_NO_TEST_SKIP"

IMG_ROOT="${IMG_ROOT:-/main/app/data/images/defect-images}"
# 待删中转区：必须与 IMG_ROOT 在同一文件系统（rename 不能跨盘），
# 但要放在 IMG_ROOT **之外** —— 放里面会被其他清理任务和备份脚本当成日期目录扫到。
TRASH="${TRASH:-/main/app/data/images/.cleanup-trash}"
LOG="${LOG:-/main/app/logs/cleanup_zk54.log}"
LOCK="${LOCK:-/var/run/camera-detection-cleanup.lock}"
DB_NAME="${DB_NAME:-wms-new}"
DB_HOST="${DB_HOST:-127.0.0.1}"
DB_USER="${DB_USER:-root}"
MAX_SINGLE_DELETE="${MAX_SINGLE_DELETE:-50000}"
PROTECTED_CODES="${PROTECTED_CODES:-}"
ALLOW_EMPTY_PROTECT="${ALLOW_EMPTY_PROTECT:-0}"
DRY_RUN=0
KEEP_OVERRIDE=""

# --- 2026-12-13 二次扩展配置 ---
# 总开关：0=关闭上报数据清理（回退到只清图片+指针）；其他值/缺省=开启
CLEAN_TEST_REPORT_DATA="${CLEAN_TEST_REPORT_DATA:-1}"
# 心跳明细 / 上传流水保留窗口（小时）；0=全清（含当分钟刚写入的行）
TEST_KEEP_HOURS="${TEST_KEEP_HOURS:-1}"
# 异常事件保留窗口（小时），比心跳长一档，保留告警追溯
TEST_EVENT_KEEP_HOURS="${TEST_EVENT_KEEP_HOURS:-24}"
# 新增清理的分批大小 / 单轮单表上限（防长事务锁表）
TEST_BATCH="${TEST_BATCH:-5000}"
TEST_MAX_DELETE="${TEST_MAX_DELETE:-200000}"

MP="${MYSQL_PASSWORD:?请以环境变量提供 MYSQL_PASSWORD}"

# --- 日志（分级） ------------------------------------------------------------
log()  { echo "[$(date '+%F %T')] INFO  $*" >> "$LOG"; }
warn() { echo "[$(date '+%F %T')] WARN  $*" >> "$LOG"; }
err()  { echo "[$(date '+%F %T')] ERROR $*" >> "$LOG"; }

# --- 参数解析 ----------------------------------------------------------------
# 必须用 `while [[ $# -gt 0 ]]` + `shift`：for 会在开始时把 "$@" 展开成固定列表，
# shift 改不动它，带值参数会取到"参数名本身"而不是值。
while [[ $# -gt 0 ]]; do
  case "$1" in
    --dry-run) DRY_RUN=1; shift ;;
    --keep-codes) KEEP_OVERRIDE="${2:?--keep-codes 需要一个值}"; shift 2 ;;
    -h|--help) sed -n '2,60p' "$0"; exit 0 ;;
    *) log "未知参数：$1"; exit 1 ;;
  esac
done

# --- 并发锁 ------------------------------------------------------------------
# 上轮未跑完时下一轮已到点（每小时触发），无锁会并发删同一批数据。
# flock 非阻塞：拿不到锁立即退出（退出码 5），下一轮自然补齐。
if command -v flock >/dev/null 2>&1; then
  exec 9>"$LOCK" 2>/dev/null || true
  if ! flock -n 9; then
    log "上一轮清理尚未结束，本次跳过（退出码 5）"
    exit 5
  fi
fi

# --- 数据库访问 --------------------------------------------------------------
# SQL() 用于写操作：stderr **不吞** —— 吞掉会把"清理失败"伪装成"清理成功"。
SQL()  { mysql -h"$DB_HOST" -u"$DB_USER" -p"$MP" -N -B -D "$DB_NAME" -e "$1"; }
# SQLQ 用于只读查询：失败返回空串，调用方按"空 = 异常"处理
SQLQ() { mysql -h"$DB_HOST" -u"$DB_USER" -p"$MP" -N -B -D "$DB_NAME" -e "$1" 2>/dev/null; }

FAILED=0
FAIL_DETAIL=""
fail_step() {
  FAILED=$((FAILED+1))
  err "$1"
  # 汇总进告警正文（alert_message 是 varchar(500)，最后统一截断）
  case "$1" in
    *磁盘*|*中转区*) FAIL_DETAIL="${FAIL_DETAIL}${FAIL_DETAIL:+；}$1" ;;
  esac
}

# ---------------------------------------------------------------------------
# 分时分段删除（2026-12-13 二次扩展）
#
# 对「保护集之外 + 超过保留窗口」的行分批删除：
#   batch_delete_rows <表> <时间列> <保留小时> <where 后缀> <日志名>
#   · where 后缀必须包含基于 TARGET_CAM_IN 的「清理目标」判据（TEST 名单 IN / 回退时 NOT IN 保护集）；
#   · 每批 TEST_BATCH 行、单轮单表上限 TEST_MAX_DELETE，积压多轮收敛；
#   · DELETE 与 SELECT ROW_COUNT() 放在同一条 -e：以**实际删除行数**驱动循环，
#     避免「删前 COUNT>0 但 DELETE 影响 0 行」造成死循环；
#   · ROW_COUNT()=0 立即收尾；单轮达 TEST_MAX_DELETE 上限后留给下轮；
#   · DRY_RUN 时只统计不删。
# ★ 不能用 `N=$(batch_delete_rows ...)` 捕获返回值：函数在子 shell 执行，
#   其中的 fail_step() 对 FAILED/FAIL_DETAIL 的修改传不回主 shell —— 删除失败会被静默吞掉。
#   改为写入全局变量 BATCH_RESULT（行数），失败在主 shell 的调用点统一计数。
# 输出：设置 BATCH_RESULT = 本轮删除行数（写操作）/ 待删行数（dry-run）；发生失败时 BATCH_ERR 非空。
BATCH_RESULT=0
BATCH_ERR=""
batch_delete_rows() {
  local table="$1" time_col="$2" keep_hours="$3" where_extra="$4" label="$5"
  local where="(${time_col} < DATE_SUB(NOW(), INTERVAL ${keep_hours} HOUR)) AND ${where_extra}"
  local deleted=0 n out
  BATCH_RESULT=0
  BATCH_ERR=""
  if [[ "$DRY_RUN" == "1" ]]; then
    # dry-run 只数总量，不做循环（否则会无限统计同一批）
    n=$(SQLQ "SELECT COUNT(*) FROM ${table} WHERE ${where}")
    case "${n:-}" in ''|*[!0-9]*) n=0 ;; esac
    BATCH_RESULT=$n
    return 0
  fi
  while :; do
    # ★ DELETE 与 ROW_COUNT() 放在同一条 -e 里：用**实际删除行数**驱动循环。
    #   不能用「删前 COUNT」驱动 —— 若 DELETE 成功但影响 0 行（权限/触发器/并发），
    #   删前 COUNT 恒 >0 就会死循环。ROW_COUNT() 为 0 立即收尾。
    if out=$(SQL "DELETE FROM ${table} WHERE ${where} LIMIT ${TEST_BATCH}; SELECT ROW_COUNT();" 2>&1); then
      # ROW_COUNT() 是最后一行输出；可能有 warning 行，取最后一行数字
      n=$(printf '%s\n' "$out" | grep -Eo '[0-9]+' | tail -1)
      case "${n:-}" in ''|*[!0-9]*) n=0 ;; esac
      if [[ "$n" -eq 0 ]]; then break; fi
      deleted=$((deleted + n))
    else
      BATCH_ERR="清理 ${label} 失败：${out}"
      break
    fi
    if [[ "$deleted" -ge "$TEST_MAX_DELETE" ]]; then
      log "${label} 本轮达到上限 ${TEST_MAX_DELETE} 行，剩余下轮继续"
      break
    fi
  done
  BATCH_RESULT=$deleted
}

# 失败时把目录的真实状态打出来 —— 「删除失败」四个字对排障毫无价值。
# 记录：是否还存在、顶层条目数、属主权限、所在文件系统/挂载点。
diag_dir() {
  local p="$1" n own mnt
  if [[ ! -e "$p" ]]; then
    printf '目录已不存在'
    return 0
  fi
  n=$(find "$p" -maxdepth 1 2>/dev/null | wc -l)
  own=$(stat -c '%U:%G %a' "$p" 2>/dev/null)
  mnt=$(df --output=fstype,source,target "$p" 2>/dev/null | tail -1 | tr -s ' \t' ' ')
  printf '仍存在，顶层条目=%s，属主=%s，挂载=%s' "${n:-?}" "${own:-?}" "${mnt:-?}"
}

# --- 告警落库 ----------------------------------------------------------------
# 清理失败/中止时写 fact_anomaly_alert，前端告警页可见（不只是文本日志）。
# 该表 message 列为 NOT NULL，必须一并赋值。
# 同一问题只占一行：已有未恢复的 CLEANUP_FAILED 就原地更新，不新增。
alert() {
  local level="$1" title="$2" message="$3" esc_t esc_m existing
  esc_t=$(printf "%s" "$title"   | sed "s/'/''/g")
  esc_m=$(printf "%s" "$message" | sed "s/'/''/g")
  if [[ "${#esc_m}" -gt 480 ]]; then esc_m="${esc_m:0:480}…"; fi
  existing=$(SQLQ "SELECT alert_id FROM fact_anomaly_alert
                    WHERE alert_type='CLEANUP_FAILED' AND is_resolved=0
                    ORDER BY alert_id DESC LIMIT 1" | tail -1)
  case "${existing:-}" in ''|*[!0-9]*) existing="" ;; esac
  if [[ -n "$existing" ]]; then
    if SQL "UPDATE fact_anomaly_alert
                SET alert_level='$level', alert_title='$esc_t',
                    alert_message='$esc_m', message='$esc_m',
                    detect_time=NOW(), update_time=NOW()
              WHERE alert_id=$existing" >/dev/null 2>&1; then
      log "已更新告警（alert_id=$existing，未恢复不新增）：[$level] $title"
    else
      warn "告警更新失败（不影响清理结果）：[$level] $title"
    fi
    return 0
  fi
  if SQL "INSERT INTO fact_anomaly_alert(line_id, workstation_id, detection_id, alert_type, alert_level,
        alert_title, alert_message, message, detect_time, is_resolved, create_time, update_time)
       VALUES(0, 0, NULL, 'CLEANUP_FAILED', '$level',
        '$esc_t', '$esc_m', '$esc_m', NOW(), 0, NOW(), NOW())" >/dev/null 2>&1; then
    log "已写入告警：[$level] $title"
  else
    warn "告警写入失败（不影响清理结果）：[$level] $title"
  fi
}

# 本轮全部成功 → 把历史未恢复的 CLEANUP_FAILED 置为已恢复。
# 只在「真的成功了」时调用：DRY_RUN 和 VIOLATION 分支都不调。
resolve_alerts() {
  local n
  [[ "$DRY_RUN" == "1" ]] && return 0
  n=$(SQLQ "SELECT COUNT(*) FROM fact_anomaly_alert
             WHERE alert_type='CLEANUP_FAILED' AND is_resolved=0")
  case "${n:-}" in ''|*[!0-9]*) warn "无法统计未恢复告警，跳过自动恢复"; return 0 ;; esac
  [[ "$n" -eq 0 ]] && return 0
  if SQL "UPDATE fact_anomaly_alert
             SET is_resolved=1, resolved_at=NOW(), resolved_by='cleanup-zk54',
                 resolve_comment='本轮清理全部成功，自动恢复', update_time=NOW()
           WHERE alert_type='CLEANUP_FAILED' AND is_resolved=0" >/dev/null 2>&1; then
    log "已自动恢复 ${n} 条 CLEANUP_FAILED 告警"
  else
    warn "自动恢复 CLEANUP_FAILED 告警失败（不影响清理结果）：${n} 条"
  fi
}

# ==============================================================================
# 第 1 步：确定保护集合
# ==============================================================================
REAL_DIM=$(SQLQ "SELECT camera_code FROM dim_camera WHERE camera_type='REAL' AND IFNULL(is_deleted,0)=0")
REAL_STATUS=$(SQLQ "SELECT camera_code FROM camera_status WHERE camera_type='REAL' AND IFNULL(is_active,0)=1")

if [[ -n "$KEEP_OVERRIDE" ]]; then
  PROTECTED="$KEEP_OVERRIDE"
  log "本轮使用 --keep-codes 覆盖保护集合：$PROTECTED"
else
  PROTECTED=$(printf '%s\n%s\n%s' "$REAL_DIM" "$REAL_STATUS" "$PROTECTED_CODES" \
             | tr ',' '\n' | sed '/^[[:space:]]*$/d' | sort -u | tr '\n' ',')
  PROTECTED="${PROTECTED%,}"
fi

# 拆成数组，供 SQL 片段与磁盘判定共用
#
# ★ 必须用 here-string（`<<<`）而不是 `printf '%s' | tr`：
#   `printf '%s' "$PROTECTED"` 不带末尾换行 → tr 转换后最后一行也没有换行符 →
#   `while read` 读到最后一行时返回非零 → **循环体不执行 → 最后一个相机被静默丢弃**。
#   而被丢弃的恰好是真实相机 → 保护集合少一台 → 该相机的数据会被误删。
#   here-string 等价于 `printf '%s\n'`，末尾恒有换行，最后一行必被读到。
CODES=()
while IFS= read -r c; do
  [[ -z "$c" ]] && continue
  CODES+=("$c")
done < <(tr ',' '\n' <<< "$PROTECTED" | sed '/^[[:space:]]*$/d')

PROTECTED_COUNT=${#CODES[@]}
log "清理开始 protected=[${PROTECTED}] count=${PROTECTED_COUNT} dry_run=${DRY_RUN}"

# 防线二：保护集合为空 → 可能是"所有相机被误标为 TEST"，中止本轮
if [[ "$PROTECTED_COUNT" -eq 0 ]]; then
  if [[ "${ALLOW_EMPTY_PROTECT:-0}" == "1" ]]; then
    # 2026-12-15：纯测试环境（没有任何 REAL 相机，例如只有演示数据的机器）显式开启：
    # 没有真实相机可保护，不必每小时写一条 HIGH 告警；关掉历史告警后正常跳过本轮。
    log "没有 REAL 相机，且 ALLOW_EMPTY_PROTECT=1（纯测试环境）：跳过本轮清理，不写告警"
    resolve_alerts
    exit 0
  fi
  err "保护集合为空（无 REAL 相机）—— 疑似相机类型被整体误改，中止本轮清理"
  alert "HIGH" "测试相机清理已中止：保护集合为空" \
        "系统里没有任何一台「真实」相机（可能被全部标成了测试），本轮清理已中止，请核对相机类型。"
  exit 3
fi

# ==============================================================================
# 防线四（2026-12-22）：没有任何 TEST 相机 → 本轮直接跳过
# ==============================================================================
# 现场（72）整改后 34 台相机全部为 REAL、0 台 TEST，但脚本仍每小时执行：
#   · DELETE defect_image_batch WHERE camera_id NOT IN (34 台 REAL) —— 全表扫 495MB，单次 253s
#   · SELECT COUNT(*) FROM camera_images WHERE image_path LIKE '%/Code/%' OR ... —— 全表扫 144 万行，单次 190s
#   · DELETE camera_images / defect_image_file / box / 心跳流水 各一遍，全部 0 行但实打实占 IO
# 在灌图 IO 已饱和（PSI io avg10 24%）的情况下，这些空转 SQL 是夜间维护任务被 10s 超时打断的主因之一。
# 判据：dim_camera 与 camera_status 两表都没有 camera_type='TEST' 的行 → 没有任何按类型可清的对象。
# （孤儿数据不在常规清理范围：若确有孤儿需人工处理，可设 NO_TEST_SKIP=0 回退旧行为。）
NO_TEST_SKIP="${NO_TEST_SKIP:-1}"
TEST_DIM=$(SQLQ "SELECT camera_code FROM dim_camera WHERE camera_type='TEST' AND IFNULL(is_deleted,0)=0")
TEST_STATUS=$(SQLQ "SELECT camera_code FROM camera_status WHERE camera_type='TEST' AND IFNULL(is_active,0)=1")
if [[ "$NO_TEST_SKIP" == "1" && -z "$TEST_DIM" && -z "$TEST_STATUS" ]]; then
  log "无 TEST 相机（全部为 REAL，protected=${PROTECTED_COUNT}）—— 本轮跳过，不执行任何删除 SQL"
  resolve_alerts
  exit 0
fi

# 构造 SQL 片段
PROTECTED_SQL=""     # 'A','B'  → 用于 IN (...)
PATH_NOT_LIKE=""     # image_path NOT LIKE '%/A/%' AND image_path NOT LIKE '%/B/%' AND
PATH_LIKE_OR=""      # image_path LIKE '%/A/%' OR image_path LIKE '%/B/%' OR
for c in "${CODES[@]}"; do
  esc=$(printf '%s' "$c" | sed "s/'/''/g")
  PROTECTED_SQL="${PROTECTED_SQL}'${esc}',"
  PATH_NOT_LIKE="${PATH_NOT_LIKE}image_path NOT LIKE '%/${esc}/%' AND "
  PATH_LIKE_OR="${PATH_LIKE_OR}image_path LIKE '%/${esc}/%' OR "
done
PROTECTED_SQL="${PROTECTED_SQL%,}"
PATH_NOT_LIKE="${PATH_NOT_LIKE}1=1"
PATH_LIKE_OR="${PATH_LIKE_OR}1=0"

# 2026-12-22：删除 SQL 改为按 TEST 相机名单（IN）而非「NOT IN 34 台 REAL」。
# 现场 0 台 TEST 时已在防线四跳过；有 TEST 时 IN (TEST) 可走 camera_id 索引、跳过全表 NOT IN 过滤。
TEST_CODES=()
while IFS= read -r c; do
  [[ -n "$c" ]] && TEST_CODES+=("$c")
done < <(printf '%s\n%s\n' "$TEST_DIM" "$TEST_STATUS" | tr ',' '\n' | sed '/^[[:space:]]*$/d' | sort -u)
TEST_SQL=""          # 'X','Y'
TEST_PATH_LIKE_OR="" # image_path LIKE '%/X/%' OR image_path LIKE '%/Y/%' OR
TEST_TARGET_CODES=()
for c in "${TEST_CODES[@]}"; do
  # 保护集合优先：同一编号不可能同时是 REAL 与 TEST，双表并集时若出现两边都有，保守跳过
  skip_t=0
  for p in "${CODES[@]}"; do [[ "$c" == "$p" ]] && skip_t=1 && break; done
  [[ "$skip_t" == "1" ]] && continue
  esc=$(printf '%s' "$c" | sed "s/'/''/g")
  TEST_SQL="${TEST_SQL}'${esc}',"
  TEST_PATH_LIKE_OR="${TEST_PATH_LIKE_OR}image_path LIKE '%/${esc}/%' OR "
  TEST_TARGET_CODES+=("$c")
done
TEST_SQL="${TEST_SQL%,}"
TEST_PATH_LIKE_OR="${TEST_PATH_LIKE_OR}1=0"

# 删除判据（2026-12-22 起的两档口径）：
#   · 有 TEST 相机 → 按名单 IN (TEST_SQL)（走 camera_id 索引，不做全表 NOT IN 过滤）
#   · NO_TEST_SKIP=0 且没有 TEST 相机 → 回退旧口径「保护集之外」（含孤儿数据，人工排查时用）
if [[ -n "$TEST_SQL" ]]; then
  TARGET_CAM_IN="IN (${TEST_SQL})"
  TARGET_PATH="${TEST_PATH_LIKE_OR}"
  TARGET_IS_TEST=1
  log "本轮清理目标 TEST 相机：${TEST_TARGET_CODES[*]:-（无）}"
else
  if [[ "$NO_TEST_SKIP" == "1" ]]; then
    log "TEST 集合经保护去重后为空 —— 本轮跳过"
    resolve_alerts
    exit 0
  fi
  TARGET_CAM_IN="NOT IN (${PROTECTED_SQL})"
  TARGET_PATH="${PATH_NOT_LIKE}"
  TARGET_IS_TEST=0
  log "NO_TEST_SKIP=0 且无 TEST 相机 —— 回退旧口径（清保护集之外，含孤儿数据）"
fi

# ==============================================================================
# 第 2 步：统计待删量（防线三：超阈值中止）+ 清理前 REAL 基线
# ==============================================================================
N_FILE=$(SQLQ "SELECT COUNT(*) FROM defect_image_file WHERE camera_id ${TARGET_CAM_IN}")
N_FILE="${N_FILE:-0}"
log "待删统计 defect_image_file=${N_FILE} 行（阈值 ${MAX_SINGLE_DELETE}）"

if [[ "$N_FILE" -gt "$MAX_SINGLE_DELETE" ]]; then
  err "单轮待删 ${N_FILE} 行超过阈值 ${MAX_SINGLE_DELETE} —— 中止本轮清理（疑似类型标记异常）"
  alert "HIGH" "测试相机清理已中止：一轮要删的数据太多" \
        "这一轮要删的图片记录有 ${N_FILE} 行，超过安全上限 ${MAX_SINGLE_DELETE} 行，可能是相机类型被批量改错了。已中止本轮清理，请核对相机类型后再看日志。"
  exit 4
fi

# 清理前 REAL 相机的数据基线（用于事后自检）
BEFORE_FILE=$(SQLQ "SELECT COUNT(*) FROM defect_image_file WHERE camera_id IN (${PROTECTED_SQL})")
BEFORE_IMG=$(SQLQ "SELECT COUNT(*) FROM camera_images WHERE ${PATH_LIKE_OR}")
BEFORE_FILE="${BEFORE_FILE:-0}"
BEFORE_IMG="${BEFORE_IMG:-0}"
# 2026-12-13 二次扩展：REAL 心跳/流水基线（第 4b 步清理后自检，防误删）
# 心跳明细 camera_code 有索引前缀，上传流水 camera_id 存的是 camera_code（code-first）
BEFORE_HEARTBEAT=$(SQLQ "SELECT COUNT(*) FROM fact_camera_heartbeat WHERE IFNULL(camera_code,'') IN (${PROTECTED_SQL})")
BEFORE_UPLOADLOG=$(SQLQ "SELECT COUNT(*) FROM defect_image_upload_log WHERE IFNULL(camera_id,'') IN (${PROTECTED_SQL})")
BEFORE_HEARTBEAT="${BEFORE_HEARTBEAT:-0}"
BEFORE_UPLOADLOG="${BEFORE_UPLOADLOG:-0}"

# ==============================================================================
# 第 3 步：删库（先 box → file → batch → camera_images）
# ==============================================================================
N1=0; N2=0; N3=0; N4=0

if [[ "$DRY_RUN" == "1" ]]; then
  N1=$(SQLQ "SELECT COUNT(*) FROM defect_image_box b JOIN defect_image_file f ON f.image_id=b.image_id WHERE f.camera_id ${TARGET_CAM_IN}")
  N2="$N_FILE"
  N3=$(SQLQ "SELECT COUNT(*) FROM defect_image_batch WHERE camera_id ${TARGET_CAM_IN}")
  N4=$(SQLQ "SELECT COUNT(*) FROM camera_images WHERE ${TARGET_PATH}")
  log "[dry-run] 将删除 box=${N1:-0} file=${N2:-0} batch=${N3:-0} camera_images=${N4:-0}"
else
  # 每步单独执行并检查返回码，失败记 ERROR 并计数（不再 || true 吞错）
  if OUT=$(SQL "DELETE b FROM defect_image_box b JOIN defect_image_file f ON f.image_id=b.image_id WHERE f.camera_id ${TARGET_CAM_IN};" 2>&1); then
    N1=$(SQLQ "SELECT COUNT(*) FROM defect_image_box b JOIN defect_image_file f ON f.image_id=b.image_id WHERE f.camera_id ${TARGET_CAM_IN}" || echo 0)
  else
    fail_step "删除 defect_image_box 失败：${OUT}"
  fi

  if OUT=$(SQL "DELETE FROM defect_image_file WHERE camera_id ${TARGET_CAM_IN};" 2>&1); then
    N2="$N_FILE"
  else
    fail_step "删除 defect_image_file 失败：${OUT}"
  fi

  if OUT=$(SQL "DELETE FROM defect_image_batch WHERE camera_id ${TARGET_CAM_IN};" 2>&1); then
    N3=$(SQLQ "SELECT COUNT(*) FROM defect_image_batch WHERE camera_id ${TARGET_CAM_IN}" || echo 0)
  else
    fail_step "删除 defect_image_batch 失败：${OUT}"
  fi

  # camera_images 是旧兼容表，只有 image_path，按路径中的相机目录名判定
  if OUT=$(SQL "DELETE FROM camera_images WHERE ${TARGET_PATH};" 2>&1); then
    N4=$(SQLQ "SELECT COUNT(*) FROM camera_images WHERE ${TARGET_PATH}" || echo 0)
  else
    fail_step "删除 camera_images 失败：${OUT}"
  fi
fi

# ==============================================================================
# 第 4 步：删磁盘（仅删不在保护集合内的相机目录）
# ==============================================================================
DISK=0
DISK_FAILED=0
DISK_RETRIED=0
if [[ -d "$IMG_ROOT" ]]; then
  # 先清上一轮的中转残留，**清不掉就算本轮失败**。
  # ★ 为什么必须这样：`mv` 成功但 `rm` 失败时，源路径已经不存在了 —— 下一轮
  #   的 find 扫不到它，会直接报「全部成功」并把告警自动恢复，而残留仍在占 /data。
  #   这里把「中转区清空」当作清理成功的必要条件，失败才能持续可见。
  #   flock 保证同一时刻只有一轮在跑，所以中转区里的东西一定属于之前的轮次。
  if [[ "$DRY_RUN" != "1" ]]; then
    mkdir -p "$TRASH" 2>/dev/null || warn "无法创建中转目录：${TRASH}（将退化为直接 rm）"
    while IFS= read -r t; do
      [[ -z "$t" ]] && continue
      if rm -rf -- "$t" 2>/dev/null; then
        log "已清除上轮中转残留：$(basename "$t")"
      else
        DISK_FAILED=$((DISK_FAILED+1))
        fail_step "中转区目录无法删除：$t（$(diag_dir "$t")；占用 $(du -sh "$t" 2>/dev/null | cut -f1)）"
      fi
    done < <(find "$TRASH" -mindepth 1 -maxdepth 1 2>/dev/null)
  fi

  while IFS= read -r d; do
    [[ -z "$d" ]] && continue
    name="$(basename "$d")"
    # 磁盘判定必须与删库口径一致（2026-12-22）：
    #   · 有 TEST 名单 → 只删名单内的目录（孤儿目录不碰，避免「库还在、图被删」）
    #   · 回退旧口径 → 删保护集之外的目录
    skip=1
    if [[ "$TARGET_IS_TEST" == "1" ]]; then
      for c in "${TEST_TARGET_CODES[@]}"; do
        if [[ "$name" == "$c" ]]; then skip=0; break; fi
      done
    else
      skip=0
      for c in "${CODES[@]}"; do
        if [[ "$name" == "$c" ]]; then skip=1; break; fi
      done
    fi
    [[ "$skip" == "1" ]] && continue

    if [[ "$DRY_RUN" == "1" ]]; then
      log "DRY-RUN 将删除：$d（$(du -sh "$d" 2>/dev/null | cut -f1)）"
      DISK=$((DISK+1))
      continue
    fi

    # 先原子改名再删（详见文件头 2026-11-07 说明）
    stamp=$(date '+%Y%m%d%H%M%S')
    tgt="${TRASH}/${name}.${stamp}.$$"
    rm_ok=0
    moved=0
    rm_err=""
    for attempt in 1 2; do
      # ★ moved 必须显式跟踪：改名成功后原路径就不存在了，若拿「原路径不存在」
      #   当成功标志，rm 失败会被第二次重试判成成功（曾经踩：中转区里躺着删不掉的
      #   目录，本轮却报 diskFailed=0）。
      if [[ "$moved" == "0" ]]; then
        if [[ ! -d "$d" ]]; then rm_ok=1; break; fi   # 上一轮/并发已删干净
        if mv_out=$(mv -- "$d" "$tgt" 2>&1); then
          moved=1
        else
          rm_err="mv(stderr)=$(printf '%s' "$mv_out" | head -3 | tr '\n' ' ')"
          mkdir -p "$TRASH" 2>/dev/null || true        # 中转目录可能被同轮清掉
        fi
      fi
      if [[ "$moved" == "1" ]]; then
        if rm_out=$(rm -rf -- "$tgt" 2>&1); then rm_ok=1; break; fi
        rm_err="rm(stderr)=$(printf '%s' "$rm_out" | head -3 | tr '\n' ' ')"
      fi
      if [[ "$attempt" == "1" ]]; then
        DISK_RETRIED=$((DISK_RETRIED+1))
        sleep 1                                          # 让并发写入落定后重试一次
      fi
    done

    if [[ "$rm_ok" == "1" ]]; then
      DISK=$((DISK+1))
    else
      DISK_FAILED=$((DISK_FAILED+1))
      # 改了名却删不掉时，数据在中转区 —— 必须把位置告诉运维，否则空间占用查不到
      residue=""
      [[ "$moved" == "1" ]] && residue="；已移入中转区 ${tgt}"
      fail_step "删除磁盘目录失败：$d（${rm_err:-无 stderr}；$(diag_dir "${tgt:-$d}")${residue}）"
    fi
  done < <(find "$IMG_ROOT" -mindepth 2 -maxdepth 2 -type d 2>/dev/null)

  # 清空的日期目录
  if [[ "$DRY_RUN" != "1" ]]; then
    find "$IMG_ROOT" -mindepth 1 -maxdepth 1 -type d -empty -delete 2>/dev/null || true
  fi
else
  warn "图片目录不存在：${IMG_ROOT}（跳过磁盘步骤）"
fi

# ==============================================================================
# 第 4b 步：清理 TEST 相机上报数据（★ 2026-12-13 二次扩展）
# ==============================================================================
# 【范围】与图片链路同一判据：保护集之外（TEST + 孤儿）才清，REAL 一行不碰。
# 【为什么保留短窗口】心跳每 5s 写入、上传流水持续追加；保留 TEST_KEEP_HOURS
#   避免删掉「当分钟刚写入、聚合任务正要读」的行，与 02:45 统计任务错峰。
# 【不做统计处理】只删源表行，不动 agg_* / report_snapshot（用户明确约束）。
# 【表与列（现场 DDL 已核对）】
#   · fact_camera_heartbeat   （camera_code, report_time）  心跳明细，统计检测量来源
#   · defect_image_upload_log （camera_id,  upload_time）   camera_id 存的是 camera_code
#   · sys_exception_event     （camera_code, last_seen_at） 附加 category IN ('CAMERA','IMAGE') 双重限定
N_HEARTBEAT=0; N_UPLOADLOG=0; N_EVENT=0
# 包裹函数：调用 batch_delete_rows 后把全局变量结果提升到指定变量，并在主 shell 里计失败数。
# 之所以多一层函数：fail_step 必须在主 shell 执行才能累加 FAILED（子 shell 隔离）。
run_report_cleanup() {
  local var_name="$1"; shift
  batch_delete_rows "$@"
  printf -v "$var_name" '%s' "$BATCH_RESULT"
  # ★ 在主 shell 计失败：BATCH_ERR 是 batch_delete_rows 写在全局变量里的错误
  if [[ -n "$BATCH_ERR" ]]; then
    fail_step "$BATCH_ERR"
    BATCH_ERR=""
  fi
}
if [[ "$CLEAN_TEST_REPORT_DATA" == "0" ]]; then
  log "CLEAN_TEST_REPORT_DATA=0，跳过 TEST 上报数据清理（回退到只清图片+指针）"
else
  run_report_cleanup N_HEARTBEAT fact_camera_heartbeat report_time "$TEST_KEEP_HOURS" \
      "IFNULL(camera_code,'') ${TARGET_CAM_IN}" "心跳明细"
  run_report_cleanup N_UPLOADLOG defect_image_upload_log upload_time "$TEST_KEEP_HOURS" \
      "IFNULL(camera_id,'') ${TARGET_CAM_IN}" "上传流水"
  run_report_cleanup N_EVENT sys_exception_event last_seen_at "$TEST_EVENT_KEEP_HOURS" \
      "IFNULL(camera_code,'') ${TARGET_CAM_IN} AND category IN ('CAMERA','IMAGE')" "异常事件"
  if [[ "$DRY_RUN" == "1" ]]; then
    log "[dry-run] 将清理 TEST 上报数据：心跳=${N_HEARTBEAT:-0} 流水=${N_UPLOADLOG:-0} 事件=${N_EVENT:-0}"
  else
    log "TEST 上报数据清理：心跳=${N_HEARTBEAT:-0} 流水=${N_UPLOADLOG:-0} 事件=${N_EVENT:-0}"
  fi
fi

# ==============================================================================
# 第 5 步：同步失效图片指针（★ 2026-12-13 P0-2 修复）
# ==============================================================================
# 【为什么这一步是必需的】
# 上面三步删掉了 TEST 相机的图片文件与 defect_image_file / camera_images 行，
# 但 camera_status 的 latest_image_path / last_upload_at 是**另一张表的列**，
# 不会随之失效 —— 指针长期指向一个已被删除的文件。
# 现场表现（2026-12-13 实测 35 台相机）：
#   · 10 台 TEST 相机「采集图片」列全部破图（文件已删、指针还在）；
#   · 这 10 台的 last_upload_at 都是「刚刚」，于是「上传时效」判定认为它们正常，
#     而它们的 defect_image_file 实际是 0 行 —— 看板在显示一个不存在的状态；
#   · 其中 DA8119487 的 last_upload_at 是占位哨兵 2026-01-01，永久卡在"异常"。
# 图不在了，指针就必须同步失效：NULL 才是「没有可用图片」的正确表达。
#
# 【范围】只清非保护集合（= TEST 相机 + 孤儿相机）。REAL 相机一行不碰。
# 【为什么放在删磁盘之后】先删库再删盘，最后清指针 —— 与文件头「顺序铁律」一致：
# 若中途失败，最坏是留下指向已删文件的指针（下一轮会再清），而不是
# 先把指针清了、图还在（那才是真的"有图看不见"）。
if [[ "$DRY_RUN" != "1" ]]; then
  _STALE=$(SQLQ "SELECT COUNT(*) FROM camera_status
                   WHERE IFNULL(camera_code,'') ${TARGET_CAM_IN}
                     AND (IFNULL(latest_image_path,'') <> '' OR last_upload_at IS NOT NULL)")
  _STALE="${_STALE:-0}"
  N5=0
  if [[ "$_STALE" -gt 0 ]]; then
    if OUT=$(SQL "UPDATE camera_status
                     SET latest_image_path = NULL, last_upload_at = NULL, update_time = NOW()
                   WHERE IFNULL(camera_code,'') ${TARGET_CAM_IN}
                     AND (IFNULL(latest_image_path,'') <> '' OR last_upload_at IS NOT NULL);" 2>&1); then
      N5="$_STALE"
      log "已清空 ${_STALE} 台测试相机的图片指针（latest_image_path / last_upload_at → NULL）"
    else
      fail_step "清空测试相机图片指针失败：${OUT}"
    fi
  fi
else
  N5=$(SQLQ "SELECT COUNT(*) FROM camera_status
               WHERE IFNULL(camera_code,'') ${TARGET_CAM_IN}
                 AND (IFNULL(latest_image_path,'') <> '' OR last_upload_at IS NOT NULL)")
  N5="${N5:-0}"
  log "[dry-run] 将清空 ${N5} 台测试相机的图片指针"
fi

# ==============================================================================
# 第 6 步：事后自检 —— REAL 相机的数据是否被误删
# ==============================================================================
VIOLATION=0
if [[ "$DRY_RUN" != "1" ]]; then
  AFTER_FILE=$(SQLQ "SELECT COUNT(*) FROM defect_image_file WHERE camera_id IN (${PROTECTED_SQL})")
  AFTER_IMG=$(SQLQ "SELECT COUNT(*) FROM camera_images WHERE ${PATH_LIKE_OR}")
  AFTER_FILE="${AFTER_FILE:-0}"
  AFTER_IMG="${AFTER_IMG:-0}"
  if [[ "$AFTER_FILE" -lt "$BEFORE_FILE" || "$AFTER_IMG" -lt "$BEFORE_IMG" ]]; then
    VIOLATION=1
    err "★ 自检告警：REAL 相机数据减少 file:${BEFORE_FILE}->${AFTER_FILE} img:${BEFORE_IMG}->${AFTER_IMG} —— 可能有真实相机数据被误删"
    alert "HIGH" "清理后发现真实相机的数据变少了" \
          "清理前真实相机有 ${BEFORE_FILE} 条图片记录、${BEFORE_IMG} 张原始图；清理后只剩 ${AFTER_FILE} 条、${AFTER_IMG} 张。可能有真实相机被误标成了测试相机，请马上核对相机档案里的相机类型。"
  fi

  # ★ 2026-12-13 二次扩展：REAL 心跳/流水不得减少。
  # 心跳每 5s 上报、节流到 1 条/分钟，清理期间只会新增；一旦减少 = 4b 步误删了 REAL 数据。
  if [[ "$CLEAN_TEST_REPORT_DATA" != "0" ]]; then
    AFTER_HEARTBEAT=$(SQLQ "SELECT COUNT(*) FROM fact_camera_heartbeat WHERE IFNULL(camera_code,'') IN (${PROTECTED_SQL})")
    AFTER_UPLOADLOG=$(SQLQ "SELECT COUNT(*) FROM defect_image_upload_log WHERE IFNULL(camera_id,'') IN (${PROTECTED_SQL})")
    AFTER_HEARTBEAT="${AFTER_HEARTBEAT:-0}"
    AFTER_UPLOADLOG="${AFTER_UPLOADLOG:-0}"
    if [[ "$AFTER_HEARTBEAT" -lt "$BEFORE_HEARTBEAT" || "$AFTER_UPLOADLOG" -lt "$BEFORE_UPLOADLOG" ]]; then
      VIOLATION=1
      err "★ 自检告警：REAL 心跳/流水减少 hb:${BEFORE_HEARTBEAT}->${AFTER_HEARTBEAT} log:${BEFORE_UPLOADLOG}->${AFTER_UPLOADLOG} —— 4b 步疑似误删真实相机数据"
      alert "HIGH" "清理后发现真实相机的心跳或上传记录变少了" \
            "清理前真实相机有 ${BEFORE_HEARTBEAT} 条心跳、${BEFORE_UPLOADLOG} 条上传记录；清理后只剩 ${AFTER_HEARTBEAT} 条、${AFTER_UPLOADLOG} 条。说明清理时误删了真实相机的数据，请马上核对相机档案里的相机类型。"
    fi
  fi
fi

# ==============================================================================
# 第 6 步附加：REAL 相机的图片指针必须指向真实存在的文件
# ==============================================================================
# 【为什么这条也要自检】
# 「行数没少」不等于「页面能显示」。第 6 步主自检只看 defect_image_file 计数，
# 而看板缩略图读的是 camera_status.latest_image_path —— 这是另一张表的列。
# 两者脱节的典型故障：行还在、文件也在，但指针被写成了别的路径（或文件被人工删了），
# 页面就是一张裂图，而所有计数都正常，没人会发现。
# 逐台 stat 的成本只有 19 次，换来「裂图必被报出来」，值得。
# 只查 REAL：TEST 相机的悬空指针由第 5 步每轮清空，且中间 1 小时窗口内本就可能有图。
if [[ "$DRY_RUN" != "1" ]]; then
  BROKEN_PTR=0
  BROKEN_LIST=""
  while IFS=$'\t' read -r _code _path; do
    [[ -z "${_code:-}" ]] && continue
    [[ -z "${_path:-}" || "$_path" == "NULL" ]] && continue
    _rel="${_path#/api/v1/defect-images/file/}"
    if [[ ! -f "${IMG_ROOT}/${_rel}" ]]; then
      BROKEN_PTR=$((BROKEN_PTR+1))
      [[ "$BROKEN_PTR" -le 5 ]] && BROKEN_LIST="${BROKEN_LIST}${BROKEN_LIST:+,}${_code}"
    fi
  done < <(SQLQ "SELECT camera_code, latest_image_path FROM camera_status
                  WHERE camera_code IN (${PROTECTED_SQL}) AND IFNULL(latest_image_path,'') <> ''")

  if [[ "$BROKEN_PTR" -gt 0 ]]; then
    VIOLATION=1
    err "★ 自检告警：${BROKEN_PTR} 台 REAL 相机的最新图指针指向不存在的文件（看板会裂图）：${BROKEN_LIST}"
    alert "HIGH" "相机看板图片打不开：最新图片找不到了" \
          "有 ${BROKEN_PTR} 台真实相机的最新图片地址指向一个已经不存在的文件（如 ${BROKEN_LIST}），看板上的缩略图会显示成坏图。请检查图片是不是被误删，或者归档任务把还在用的文件搬走了。"
  fi
fi

# ==============================================================================
# 汇总
# ==============================================================================
REMAIN=$(SQLQ "SELECT COUNT(*) FROM defect_image_file")
REMAIN="${REMAIN:-0}"
log "box=${N1:-0} file=${N2:-0} batch=${N3:-0} camera_images=${N4:-0} pointer=${N5:-0} diskDirs=${DISK} diskFailed=${DISK_FAILED} diskRetried=${DISK_RETRIED} remain_file=${REMAIN} protected=${PROTECTED_COUNT} heartbeat=${N_HEARTBEAT:-0} uploadLog=${N_UPLOADLOG:-0} event=${N_EVENT:-0} reportClean=${CLEAN_TEST_REPORT_DATA}"

if [[ "$FAILED" -gt 0 ]]; then
  err "本轮存在 ${FAILED} 个步骤失败，退出码 2"
  alert "HIGH" "测试相机清理没做完" \
        "这一轮有 ${FAILED} 个步骤失败（磁盘删除重试 ${DISK_RETRIED} 次）。明细：${FAIL_DETAIL:-见日志}。清理可以重复执行，下一轮会自动补做；补完后这条告警会自动消失。"
  exit 2
fi

if [[ "$VIOLATION" == "1" ]]; then
  # 数据被误删的告警**不**自动恢复 —— 需要人确认 camera_type 标记是否改错。
  exit 2
fi

resolve_alerts
log "清理完成"
exit 0

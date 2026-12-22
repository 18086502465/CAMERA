#!/usr/bin/env bash
# ==============================================================================
# 产线缺陷在线AI检测系统 —— 系统健康巡检（磁盘水位 + 备份新鲜度）
#
# 为什么需要：
#   磁盘写满时应用**能正常启动**，但图片上传与数据库写入会陆续失败，
#   表现为「服务活着但业务全错」——这是最难排查的一类故障。
#
#   备份则相反：它的失败模式是**静默停摆**。timer 被 disable、系统时间漂移、
#   有人 `systemctl stop` 了 service —— 这三种情况不产生任何错误日志，因为
#   根本没有「失败」，只是「没有发生」。原脚本只查磁盘，管不到这一块。
#
# 检查项：
#   1. 关键分区水位（/ /main），超过 THRESHOLD 告警
#      ⚠️ 2026-11-13 前这里是「/ /var /data」——统一布局后 /data 已不是挂载点，
#      `df /data` 返回的是系统盘，500G 数据盘 /main 从未被巡检。改默认值却忘了改现场
#      已存在的 /etc/cron.d 条目，就是这个后果；现在由 verify.sh 的「cron 脚本路径」项守。
#   2. 最新数据库备份的年龄，超过 BACKUP_MAX_AGE_H 告警
#   3. 存储容量预测：按 REAL 相机近 7 天实际日增，推算剩余可写天数
#   4. 告警**同时**写入 fact_anomaly_alert（前端告警页可见）+ journal + 本地文件
#      原脚本只写 journal 和文件 —— 磁盘水位是唯一能提前数小时预警「服务活着但
#      业务全错」的信号，却恰恰是唯一不进告警页的信号。
#
# 去重：本脚本每 30 分钟跑一次。若每次都插一条告警，一天就是 48 条，会把真正
#   需要看的东西挤出页面。所以同类型告警未恢复时**只更新 update_time**。
#
# 安装：
#   sudo install -m 0755 check-disk-usage.sh /usr/local/bin/
#   sudo tee /etc/cron.d/check-disk-usage > /dev/null <<'EOF'
#   */30 * * * * root /main/app/dist/scripts/check-disk-usage.sh
#   EOF
#
# 可配置环境变量：
#   THRESHOLD         水位阈值百分比（默认 85）
#   ALERT_FILE        告警文件路径（默认 /main/app/logs/disk-alert.log）
#   MOUNTS            要检查的分区，空格分隔（默认 "/ /main"）
#   BACKUP_FULL_DIR   备份目录（默认 /main/app/data/backup/db/full）
#   BACKUP_MAX_AGE_H  备份最大年龄（小时，默认 26 = 每日一次 + 余量）
#   CAPACITY_WARN_DAYS  容量预测告警阈值（天，默认 180）
#   CAPACITY_MOUNT      容量预测针对的分区（默认 /data）
#   MYSQL_PASSWORD    数据库口令（不给则自读 /etc/default/camera-detection）
#
# 退出码：0=全部正常；1=有异常（便于 cron / 监控采集）
# ==============================================================================
set -uo pipefail

# emit 必须先于任何校验逻辑定义：THRESHOLD 校验失败时要靠它留痕（2026-12-08）。
emit() {
  local msg="[$(date '+%F %T')] $*"
  logger -t camera-detection "$msg" 2>/dev/null || true
  echo "$msg" >> "$ALERT_FILE" 2>/dev/null || true
}

THRESHOLD="${THRESHOLD:-85}"
ALERT_FILE="${ALERT_FILE:-/main/app/logs/disk-alert.log}"
# ★ 2026-11-04：加入 "/" —— JAR 备份（app/*.bak-*）与发布包都落在 / 分区，
#   而 / 只有 40G（实测备份曾涨到 1.3GB）。原先只巡检 /var 与 /data，
#   / 被撑满时没有任何告警。
# ★ 2026-12-12 现场补 "/var"：MySQL 数据目录落 /var/lib/mysql，/var 写满会先表现为
#   MySQL 写失败而不是磁盘告警。现场 cron 已传 / /main /var，本默认值同步对齐，
#   避免「不传 MOUNTS 直接跑脚本」时漏掉 /var。
MOUNTS="${MOUNTS:-/ /main /var}"
BACKUP_FULL_DIR="${BACKUP_FULL_DIR:-/main/app/data/backup/db/full}"
BACKUP_MAX_AGE_H="${BACKUP_MAX_AGE_H:-26}"
DB_NAME="${DB_NAME:-wms-new}"
DB_HOST="${DB_HOST:-127.0.0.1}"

# --- THRESHOLD 合法性校验（2026-12-08 新增）-----------------------------------
# 背景：现场出现过一条「/main 使用率 3% 超过阈值 1%」的 DISK_USAGE_HIGH 告警
#   （alert_id=218，2026-11-13 08:11:46），从未恢复、一直挂在告警页最上面。
#   根因是部署当天手动带 THRESHOLD=1 跑了一次脚本 —— 1% 意味着「几乎必然告警」，
#   这条告警既不反映风险、又挤掉了真正需要看的东西，而且**永远不会自愈**。
#
# 现在两道防线：
#   1. 非法值（空/非数字/越界）直接降级为默认 85，并明确 emit，不静默；
#   2. 低于 MIN_SANE_THRESHOLD 的值视为误配 —— 拒绝采用、降级为默认并 emit，
#      因为「水位 > 1%」这种条件只会制造噪声，不可能有任何运维价值。
MIN_SANE_THRESHOLD="${MIN_SANE_THRESHOLD:-50}"
case "$THRESHOLD" in
  ''|*[!0-9]*)
    emit "WARN: THRESHOLD='${THRESHOLD}' 不是有效整数，已降级为默认 85"
    THRESHOLD=85
    ;;
esac
if [ "$THRESHOLD" -lt 1 ] || [ "$THRESHOLD" -gt 99 ]; then
  emit "WARN: THRESHOLD=${THRESHOLD}% 越界（有效范围 1-99），已降级为默认 85"
  THRESHOLD=85
elif [ "$THRESHOLD" -lt "$MIN_SANE_THRESHOLD" ]; then
  emit "WARN: THRESHOLD=${THRESHOLD}% 低于合理下限 ${MIN_SANE_THRESHOLD}%（疑似误配），已降级为默认 85"
  THRESHOLD=85
fi

# cron 环境没有已导出的变量，靠自己读（640 root:root）
if [[ -z "${MYSQL_PASSWORD:-}" && -r /etc/default/camera-detection ]]; then
  # shellcheck disable=SC1091
  . /etc/default/camera-detection
fi

RC=0

# 写告警：同类型未恢复则只更新，避免 30 分钟一条刷屏
#
# ★ 2026-11-07 修复：原实现用 UPDATE ... 然后读 ROW_COUNT() 判断「有没有命中」。
#   这是错的 —— MySQL 的 ROW_COUNT() 返回「实际被修改的行数」，不是「匹配的行数」。
#   同一秒内重复执行时 update_time=NOW() 与原值相同、其余列也没变，MySQL 认为
#   没有行被修改 → ROW_COUNT()=0 → 又会插一条新的。实测连跑两次得到 2 条。
#   现改为先 SELECT 出 alert_id 再精确 UPDATE，与「值是否变化」彻底解耦。
alert_once() {
  local type="$1" level="$2" title="$3" msg="$4" esc_t esc_m existing
  [[ -n "${MYSQL_PASSWORD:-}" ]] || { emit "WARN: 无数据库口令，告警仅落文件：[$type] $title"; return; }
  esc_t=$(printf '%s' "$title" | sed "s/'/''/g")
  esc_m=$(printf '%s' "$msg"   | sed "s/'/''/g")
  existing=$(MYSQL_PWD="$MYSQL_PASSWORD" mysql -h"$DB_HOST" -u"${DB_USER:-root}" -N -B -D "$DB_NAME" -e "
      SELECT alert_id FROM fact_anomaly_alert
       WHERE alert_type='$type' AND is_resolved=0
       ORDER BY alert_id DESC LIMIT 1;" 2>/dev/null | tail -1)
  case "${existing:-}" in ''|*[!0-9]*) existing="" ;; esac
  if [[ -n "$existing" ]]; then
    MYSQL_PWD="$MYSQL_PASSWORD" mysql -h"$DB_HOST" -u"${DB_USER:-root}" -D "$DB_NAME" -e "
      UPDATE fact_anomaly_alert
         SET update_time=NOW(), alert_message='$esc_m', message='$esc_m', alert_level='$level'
       WHERE alert_id=$existing" >/dev/null 2>&1 \
      || emit "WARN: 告警更新失败：[alert_id=$existing] $title"
  else
    MYSQL_PWD="$MYSQL_PASSWORD" mysql -h"$DB_HOST" -u"${DB_USER:-root}" -D "$DB_NAME" -e "
      INSERT INTO fact_anomaly_alert(line_id, workstation_id, detection_id, alert_type, alert_level,
            alert_title, alert_message, message, detect_time, is_resolved, create_time, update_time)
      VALUES(0, 0, NULL, '$type', '$level', '$esc_t', '$esc_m', '$esc_m', NOW(), 0, NOW(), NOW())" \
      >/dev/null 2>&1 || emit "WARN: 告警写入数据库失败：[$type] $title"
  fi
}

# 解除告警：条件恢复正常后调用（2026-12-08 新增）。
#
# 与 alert_once 对称 —— 没有解除路径的告警等于「一次性快照」，条件早已消失也仍然挂着。
# 现场实测的 DISK_USAGE_HIGH 僵尸告警（alert_id=218）就是典型：
# 阈值误配为 1% → 触发 → 再也没人/没代码把它关掉。
#
# 只关「同类型 + 未解决 + message 含指定前缀」的告警，前缀由调用方按分区/对象构造，
# 保证不会误关其它仍在超阈值的对象。
resolve_alert() {
  local type="$1" prefix="$2" esc_p affected
  [[ -n "${MYSQL_PASSWORD:-}" ]] || return 0
  esc_p=$(printf '%s' "$prefix" | sed "s/'/''/g; s/\\\\/\\\\\\\\/g; s/%/%%/g")
  affected=$(MYSQL_PWD="$MYSQL_PASSWORD" mysql -h"$DB_HOST" -u"${DB_USER:-root}" -N -B -D "$DB_NAME" -e "
      UPDATE fact_anomaly_alert
         SET is_resolved=1, update_time=NOW()
       WHERE alert_type='$type' AND is_resolved=0
         AND alert_message LIKE CONCAT('${esc_p}', '%');
      SELECT ROW_COUNT();" 2>/dev/null | tail -1)
  if [ -n "${affected:-}" ] && [ "$affected" != "0" ]; then
    emit "INFO: 已自动解除告警 [$type] 前缀='${prefix}' 影响行数=${affected}"
  fi
}

# --- 1. 磁盘水位 ----------------------------------------------------------------
for MOUNT in $MOUNTS; do
  [ -d "$MOUNT" ] || continue
  USE=$(df --output=pcent "$MOUNT" 2>/dev/null | tail -1 | tr -d ' %')
  AVAIL=$(df --output=avail "$MOUNT" 2>/dev/null | tail -1 | tr -d ' ')
  TOTAL=$(df --output=size "$MOUNT" 2>/dev/null | tail -1 | tr -d ' ')
  case "$USE" in
    ''|*[!0-9]*) continue ;;
  esac
  if [ "$USE" -gt "$THRESHOLD" ]; then
    MSG="磁盘告警: ${MOUNT} 使用率 ${USE}% 超过阈值 ${THRESHOLD}%（剩余约 $(( AVAIL / 1024 / 1024 )) MB，总容量约 $(( TOTAL / 1024 / 1024 )) MB）"
    emit "$MSG"
    alert_once "DISK_USAGE_HIGH" "HIGH" "磁盘快满了：${MOUNT} 已用 ${USE}%" "$MSG"
    RC=1
  else
    # ★ 2026-12-08：水位正常时把该分区已存在的未恢复告警置为已解决。
    #   为什么必须有：原脚本只有「告警」没有「解除」，一旦触发就永久挂在告警页。
    #   现场那条「使用率 3% 超过阈值 1%」（alert_id=218，2026-11-13）就是这么来的 ——
    #   阈值被误配 → 必然触发 → 永不恢复 → 一直占据告警页首位，反而淹没真实风险。
    #   按 MOUNT 精确匹配（alert_message 形如「磁盘告警: /main 使用率 …」），
    #   避免把其它分区仍处于超阈值的告警误关掉。
    resolve_alert "DISK_USAGE_HIGH" "磁盘告警: ${MOUNT} "
  fi
done

# --- 2. 备份新鲜度 --------------------------------------------------------------
# 26h = 每日 01:00 + RandomizedDelaySec 300s + 余量。
# 超过这个年龄只有两种可能：备份跑挂了，或者根本没跑 —— 都要人来看。
if [ -d "$BACKUP_FULL_DIR" ]; then
  LATEST=$(ls -1t "$BACKUP_FULL_DIR"/*.sql.zst 2>/dev/null | head -1)
  if [ -z "$LATEST" ]; then
    MSG="备份告警: 目录 ${BACKUP_FULL_DIR} 里还没有任何备份文件（*.sql.zst）"
    emit "$MSG"
    alert_once "BACKUP_FAILED" "HIGH" "数据库还没成功备份过" "$MSG"
    RC=1
  else
    AGE_H=$(( ( $(date +%s) - $(stat -c %Y "$LATEST") ) / 3600 ))
    if [ "$AGE_H" -gt "$BACKUP_MAX_AGE_H" ]; then
      MSG="备份告警: 最新的备份 $(basename "$LATEST") 已经 ${AGE_H} 小时没更新（最多允许 ${BACKUP_MAX_AGE_H} 小时）"
      emit "$MSG"
      alert_once "BACKUP_FAILED" "HIGH" "数据库备份太旧了：已经 ${AGE_H} 小时没更新" \
                 "$MSG。请检查定时备份是否还在运行：systemctl status camera-detection-backup.timer"
      RC=1
    fi
  fi
fi

# --- 3. 容量预测 ----------------------------------------------------------------
# 为什么百分比不够：THRESHOLD=85% 是「已经快满了」，而扩盘要走采购/停机流程，
#   需要半年以上的提前量。百分比只说「现在多满」，不说「还有多少天」，也不告诉你
#   日增正在变快。相机从 2 台扩到 10 台时日增约涨 5 倍，那时 85% 可能几个月就到。
#
# 为什么必须排除 TEST 相机：TEST 数据由 cleanup-test-cameras.sh 每小时整目录
#   回收，不累积。把它们算进日增会把结论放大一个数量级 —— 本项目实测过：
#   同一份 /data 数据，含 TEST 是 780MB/天（推得「615 天写满、必须扩盘」），
#   只算 REAL 是 128MB/天（推得「730 天约 93GB、余量 4 倍」）。前者是错的。
#
# 分母口径：近 7 天有完整数据的日子（不含今天，今天不满一天会低估日增）。
CAPACITY_WARN_DAYS="${CAPACITY_WARN_DAYS:-180}"
CAPACITY_MOUNT="${CAPACITY_MOUNT:-/main}"
# 2026-12-22：容量日增改为「按天查一次 + 本地缓存」的增量口径。
#   原实现每 30 分钟扫一次 7 天明细（现场 140 万行回表取 file_size，慢 SQL 峰值 214s）。
#   缓存文件每行「日期<TAB>字节数」，一天只算一次；稳态下 30 分钟一轮只需补「昨天」这一条
#   （单日走 capture_time 索引范围），平均只读缓存最近 7 天。
CAPACITY_CACHE="${CAPACITY_CACHE:-/main/app/data/backup/capacity_daily_bytes.tsv}"
# 每轮最多补算几天（首次上线缓存为空时避免一次性跑 7 条单日查询；之后每天只缺 1 天）
CAPACITY_BACKFILL_PER_RUN="${CAPACITY_BACKFILL_PER_RUN:-2}"
if [[ -n "${MYSQL_PASSWORD:-}" && -d "$CAPACITY_MOUNT" ]]; then
  DAILY_BYTES=""
  mkdir -p "$(dirname "$CAPACITY_CACHE")" 2>/dev/null || true
  touch "$CAPACITY_CACHE" 2>/dev/null || true
  if [ -w "$CAPACITY_CACHE" ]; then
    # ① 补齐最近 7 天（不含今天）里缺失的日期：从昨天往前，每轮最多 CAPACITY_BACKFILL_PER_RUN 天
    _filled=0
    for _off in 1 2 3 4 5 6 7; do
      [ "$_filled" -ge "$CAPACITY_BACKFILL_PER_RUN" ] && break
      _d=$(date -d "-${_off} day" '+%F')
      if awk -v d="$_d" '$1==d {f=1} END {exit !f}' "$CAPACITY_CACHE"; then
        continue
      fi
      _b=$(MYSQL_PWD="$MYSQL_PASSWORD" mysql -h"$DB_HOST" -u"${DB_USER:-root}" -N -B -D "$DB_NAME" -e "
          SELECT IFNULL(SUM(f.file_size), 0)
            FROM defect_image_file f
            JOIN dim_camera c ON c.camera_code = f.camera_id
           WHERE c.camera_type = 'REAL'
             AND IFNULL(c.is_deleted, 0) = 0
             AND f.capture_time >= '${_d} 00:00:00'
             AND f.capture_time < DATE_ADD('${_d}', INTERVAL 1 DAY)" 2>/dev/null | tail -1)
      case "${_b:-}" in ''|*[!0-9]*) _b="" ;; esac
      if [ -z "$_b" ]; then
        # 查询失败（库不可用/口令错）：本轮停止补算，保留已有缓存继续预测，避免空转 7 次
        emit "WARN: 容量日增补算失败（date=${_d}），沿用已有缓存"
        break
      fi
      printf '%s\t%s\n' "$_d" "$_b" >> "$CAPACITY_CACHE"
      _filled=$((_filled + 1))
    done
    # ② 清掉超过 8 天的旧条目，保持缓存文件很小
    _cutoff=$(date -d '-8 day' '+%F')
    _tmp=$(mktemp 2>/dev/null || true)
    if [ -n "$_tmp" ]; then
      awk -v c="$_cutoff" '$1 >= c' "$CAPACITY_CACHE" > "$_tmp" 2>/dev/null \
        && cat "$_tmp" > "$CAPACITY_CACHE" 2>/dev/null || true
      rm -f "$_tmp" 2>/dev/null || true
    fi
    # ③ 最近 7 天（不含今天）的平均日字节数
    DAILY_BYTES=$(awk -v today="$(date '+%F')" '$1 < today {s+=$2; n++} END { if (n>0) printf "%d", int(s/n); else print 0 }' "$CAPACITY_CACHE" 2>/dev/null | tail -1)
  else
    # 缓存文件不可写：退回旧的全量 SQL（保证功能不丢，只是慢）
    DAILY_BYTES=$(MYSQL_PWD="$MYSQL_PASSWORD" mysql -h"$DB_HOST" -u"${DB_USER:-root}" -N -B -D "$DB_NAME" -e "
        SELECT IFNULL(ROUND(AVG(day_bytes)), 0) FROM (
          SELECT DATE(f.capture_time) d, SUM(f.file_size) day_bytes
            FROM defect_image_file f
            JOIN dim_camera c ON c.camera_code = f.camera_id
           WHERE c.camera_type = 'REAL'
             AND IFNULL(c.is_deleted, 0) = 0
             AND f.capture_time >= DATE_SUB(CURDATE(), INTERVAL 7 DAY)
             AND DATE(f.capture_time) < CURDATE()
           GROUP BY DATE(f.capture_time)
        ) t" 2>/dev/null | tail -1)
  fi
  AVAIL_KB=$(df --output=avail "$CAPACITY_MOUNT" 2>/dev/null | tail -1 | tr -d ' ')
  case "${DAILY_BYTES:-}" in ''|*[!0-9]*) DAILY_BYTES=0 ;; esac
  case "${AVAIL_KB:-}" in ''|*[!0-9]*) AVAIL_KB=0 ;; esac
  if [ "$DAILY_BYTES" -gt 0 ] && [ "$AVAIL_KB" -gt 0 ]; then
    DAYS_LEFT=$(( AVAIL_KB * 1024 / DAILY_BYTES ))
    if [ "$DAYS_LEFT" -lt "$CAPACITY_WARN_DAYS" ]; then
      MSG="容量告警: ${CAPACITY_MOUNT} 按真实相机最近 7 天平均每天 $(( DAILY_BYTES / 1024 / 1024 )) MB 的速度，还能再写 ${DAYS_LEFT} 天（提醒阈值 ${CAPACITY_WARN_DAYS} 天）。请评估扩容，或者把 cleanup-defect-images.sh 里的 KEEP_DAYS 调小（缩短保留天数）。"
      emit "$MSG"
      alert_once "DISK_CAPACITY_LOW" "WARNING" "磁盘空间估计还能用 ${DAYS_LEFT} 天" "$MSG"
      RC=1
    fi
  else
    # 查不到日增（新部署、REAL 相机无数据）时不告警，但留痕，便于排查「为什么没预测」
    emit "INFO: 容量预测跳过（REAL 日增=${DAILY_BYTES} 字节，可用=${AVAIL_KB} KB）"
  fi
fi

exit $RC

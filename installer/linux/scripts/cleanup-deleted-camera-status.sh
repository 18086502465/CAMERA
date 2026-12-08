#!/usr/bin/env bash
# ==============================================================================
# 清理「已逻辑删除相机」在 camera_status 里残留的状态行（2026-12-08）
#
# 背景：现场实测 4 台 dim_camera.is_deleted=1 的相机在 camera_status 里仍有行：
#   id=54 DA111111(test)  is_active=0  最后心跳 2026-11-30 17:31
#   id=43 DA6090811       is_active=0  最后心跳 2026-11-16 17:08
#   id=47 DA6560408       is_active=0  最后心跳 无
#   id=46 DA6560409       is_active=0  最后心跳 2026-11-16 17:59
#
# 为什么会有残留：删相机走 CameraDirectoryRepository.softDeleteCameraStatus()，
#   只把 is_active 置 0，**从不物理删行**。而 camera_status 是「旧页面兼容相机状态表」，
#   is_active=0 的行依然会被列表/统计类查询扫到，属于纯粹的噪声。
#
# 删了会不会复生：不会。心跳路径 saveCameraStatus() 要求 camera_status 里
#   **已存在**该 camera_code 的行，找不到就抛 CameraNotConfiguredException。
#   删掉之后设备即使还在上报，也会被拒（并按 10 分钟节流记一条 WARN）。
#   现场这 4 台最后一次心跳都在 11 月中下旬，设备实际已停。
#
# 用法：
#   bash cleanup-deleted-camera-status.sh              # 只查不删（默认 dry-run）
#   bash cleanup-deleted-camera-status.sh --apply      # 备份后物理删除
#
# 纪律：
#   - 必须先备份（camera_status_bak_YYYYmmddHHMM），删完立刻核对行数；
#   - 只删 dim_camera.is_deleted=1 的行，REAL/TEST 相机一律不动；
#   - 任何一步失败即中止，不做部分删除。
# ==============================================================================
set -euo pipefail

DB_NAME="${DB_NAME:-wms-new}"
DB_HOST="${DB_HOST:-127.0.0.1}"
DB_USER="${DB_USER:-root}"
APPLY=0
[[ "${1:-}" == "--apply" ]] && APPLY=1

if [[ -z "${MYSQL_PASSWORD:-}" && -r /etc/default/camera-detection ]]; then
  # shellcheck disable=SC1091
  . /etc/default/camera-detection
fi
[[ -n "${MYSQL_PASSWORD:-}" ]] || { echo "错误：无数据库口令（MYSQL_PASSWORD 或 /etc/default/camera-detection）" >&2; exit 2; }

q() { MYSQL_PWD="$MYSQL_PASSWORD" mysql -h"$DB_HOST" -u"$DB_USER" -N -B -D "$DB_NAME" -e "$1"; }

echo "===== 1. 待清理清单（dim_camera.is_deleted=1 且 camera_status 有行）====="
q "SELECT s.id, s.camera_code, s.camera_name, s.camera_type, s.is_active,
         IFNULL(DATE_FORMAT(s.last_heartbeat_at,'%Y-%m-%d %H:%i'),'-') last_hb,
         DATE_FORMAT(s.update_time,'%Y-%m-%d %H:%i') upd
    FROM camera_status s
    JOIN dim_camera c ON c.camera_code = s.camera_code
   WHERE c.is_deleted = 1
   ORDER BY s.id;"

COUNT=$(q "SELECT COUNT(*) FROM camera_status s JOIN dim_camera c ON c.camera_code=s.camera_code WHERE c.is_deleted=1;")
echo
echo "待清理行数: ${COUNT}"

if [[ "$COUNT" == "0" ]]; then
  echo "无需清理，退出。"
  exit 0
fi

if [[ "$APPLY" != "1" ]]; then
  echo
  echo "（dry-run）确认无误后加 --apply 执行物理删除。"
  exit 0
fi

BAK="camera_status_bak_$(date +%Y%m%d%H%M)"
echo
echo "===== 2. 备份到 ${BAK} ====="
q "CREATE TABLE ${BAK} AS
   SELECT s.* FROM camera_status s
    JOIN dim_camera c ON c.camera_code = s.camera_code
   WHERE c.is_deleted = 1;"
BAKED=$(q "SELECT COUNT(*) FROM ${BAK};")
echo "已备份 ${BAKED} 行"
[[ "$BAKED" == "$COUNT" ]] || { echo "错误：备份行数(${BAKED}) 与待删行数(${COUNT}) 不一致，中止。" >&2; exit 3; }

echo
echo "===== 3. 物理删除 ====="
q "DELETE s FROM camera_status s
    JOIN dim_camera c ON c.camera_code = s.camera_code
   WHERE c.is_deleted = 1;"
LEFT=$(q "SELECT COUNT(*) FROM camera_status s JOIN dim_camera c ON c.camera_code=s.camera_code WHERE c.is_deleted=1;")
echo "删除后剩余: ${LEFT} 行"
[[ "$LEFT" == "0" ]] || { echo "错误：仍有 ${LEFT} 行未删除，请人工核查（备份表 ${BAK}）" >&2; exit 4; }

echo
echo "===== 4. 结果核对 ====="
echo "camera_status 总行数 / is_active 分布："
q "SELECT is_active, COUNT(*) FROM camera_status GROUP BY is_active;"
echo
echo "完成。回滚方式：INSERT INTO camera_status SELECT * FROM ${BAK};"

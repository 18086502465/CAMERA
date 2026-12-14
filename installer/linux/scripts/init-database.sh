#!/usr/bin/env bash
# ==============================================================================
# 产线缺陷在线AI检测系统 —— 数据库初始化（Ubuntu 22.04 LTS）
#
# 用法：
#   sudo ./init-database.sh                      # 用本机 mysql 客户端导入
#   sudo ./init-database.sh --force              # 库非空时确认清空重建（会 DROP 21 张表）
#   MYSQL_HOST=... MYSQL_USER=... MYSQL_PASSWORD=... ./init-database.sh
#
# 关键点（已实测）：
#   1. 库名带连字符，必须用反引号包起来：CREATE DATABASE `wms-new`
#      —— 在 bash 里反引号是「命令替换」，必须用单引号包住整条 SQL，
#         或写 \` 转义，否则会被当成命令执行（报 command not found）。
#   2. 必须按 01 → 02 → 03 → … → 21 全量顺序执行，不可跳步。06→21 均为幂等补丁：
#      01→02 基础表/业务表；03 设置；04 列对齐；05 相机类型；06 索引调优；07 日报快照；
#      08→12 异常告警中心（08 建 sys_exception_event → 09/11/15 改同表 → 12 补规则）；
#      13 性能索引；14 页签表（14→18/21 依赖它）；15 异常唯一键；16 统计预聚合（16→17 依赖）；
#      17 心跳小时聚合；18 对比页签；19 性能索引2；20 报表中心4表+触发器；21 报表中心页签。
#      在空库上按序执行即可一步建出与现场一致的最新 schema，无需再依赖应用启动 SchemaInitializer 兜底。
#      ★ 15_exception_event_uk.sql 含 DELETE 重复行：空库删 0 行安全；存量库禁用本脚本（02 会 DROP）。
#   3. 用 `mysql < file` 直接重定向导入，中文不会乱码
#      （bash 重定向是字节流，不做编码转换；Windows PowerShell 的管道会按 GBK 重编码）。
#   4. 02 会 DROP 并重建 21 张表 —— 只适用于空库。
# ==============================================================================
set -euo pipefail

MYSQL_HOST="${MYSQL_HOST:-127.0.0.1}"
MYSQL_PORT="${MYSQL_PORT:-3306}"
MYSQL_USER="${MYSQL_USER:-root}"
MYSQL_PASSWORD="${MYSQL_PASSWORD:-}"
DATABASE="${DATABASE:-wms-new}"
INSTALL_DIR="${INSTALL_DIR:-/main/app/dist}"
SQL_DIR="${SQL_DIR:-${INSTALL_DIR}/sql}"
FORCE_REINIT="${FORCE_REINIT:-false}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --database) DATABASE="$2"; shift 2 ;;
    --user) MYSQL_USER="$2"; shift 2 ;;
    --password) MYSQL_PASSWORD="$2"; shift 2 ;;
    --sql-dir) SQL_DIR="$2"; shift 2 ;;
    --force) FORCE_REINIT=true; shift ;;
    -h|--help) sed -n '2,24p' "$0"; exit 0 ;;
    *) echo "未知参数：$1" >&2; exit 1 ;;
  esac
done

# 库名会拼进 information_schema 查询与 CREATE DATABASE 语句，先挡掉非法字符
[[ "$DATABASE" =~ ^[A-Za-z0-9_-]+$ ]] || { echo "错误：库名含非法字符：${DATABASE}" >&2; exit 1; }

log() { printf '\033[1;36m[init-db]\033[0m %s\n' "$*"; }
ok()  { printf '\033[1;32m  ✓\033[0m %s\n' "$*"; }
die() { printf '\033[1;31m错误：\033[0m %s\n' "$*" >&2; exit 1; }

command -v mysql >/dev/null 2>&1 || die "未找到 mysql 客户端，请先安装：apt install mysql-client"

# 密码不进命令行（避免出现在 ps / shell history 里）
MYSQL_ARGS=(-h "$MYSQL_HOST" -P "$MYSQL_PORT" -u "$MYSQL_USER" --default-character-set=utf8mb4 --protocol=tcp)
if [[ -n "$MYSQL_PASSWORD" ]]; then
  export MYSQL_PWD="$MYSQL_PASSWORD"
fi

# --- 1. 建库 -----------------------------------------------------------------
# 注意库名用反引号包（MySQL 标识符），整条 SQL 用单引号包（避免 bash 命令替换）
log "创建数据库 ${DATABASE}"
mysql "${MYSQL_ARGS[@]}" -e "CREATE DATABASE IF NOT EXISTS \`${DATABASE}\` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;"
ok "数据库就绪"

# --- 1.5 空库保护 -------------------------------------------------------------
# 02_final_schema_p0.sql 含 21 处 DROP TABLE（实测），在存量库上执行会直接清空
# 业务数据。deploy.sh 早就有这个判断，本脚本此前没有 —— 而它恰好是运维手工建库
# 时最常用的入口。sys_ 前缀是 MySQL 8 自带的系统表，不计入。
EXISTING_TABLES="$(mysql "${MYSQL_ARGS[@]}" -N -B -e \
  "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='${DATABASE}' AND table_name NOT LIKE 'sys_%'" 2>/dev/null || echo 0)"
EXISTING_TABLES="${EXISTING_TABLES//[^0-9]/}"
[[ -n "$EXISTING_TABLES" ]] || EXISTING_TABLES=0

if [[ "$EXISTING_TABLES" -gt 0 ]]; then
  if [[ "$FORCE_REINIT" != "true" ]]; then
    die "数据库 ${DATABASE} 已有 ${EXISTING_TABLES} 张业务表。
  02_final_schema_p0.sql 会 DROP 并重建 21 张业务表，继续执行将丢数据。
  本脚本仅用于空库/全新部署（按 01→21 全量导入，一步建出最新 schema）。
  确认要清空重建请加 --force；存量库升级请直接用 deploy.sh 增量包，勿用本脚本。"
  fi
  log "⚠ --force 已指定：将 DROP 重建 ${DATABASE} 中的 ${EXISTING_TABLES} 张业务表"
fi

# --- 2. 逐段导入 -------------------------------------------------------------
SCRIPTS=(
  "01_init_schema_nodb:基础表与种子数据"
  "02_final_schema_p0:P0 维度表与事实表"
  "03_system_settings:系统设置"
  "04_align_entity_columns:实体类列对齐"
  "05_camera_type_migration:相机类型隔离（REAL/TEST）"
  "06_index_tuning:查询索引调优（幂等）"
  "07_daily_report:日报快照表与厂级视图"
  "08_exception_event:异常事件表 sys_exception_event + 上传日志（幂等）"
  "09_alert_rules:告警规则 sys_alert_rule + is_silenced 列（幂等，依赖08）"
  "10_task_heartbeat:定时任务心跳表 sys_task_heartbeat（幂等）"
  "11_event_ack:异常认领字段 acknowledged_by/at（幂等，依赖08）"
  "12_alert_rules_p1:慢查询/TEST混入等 P1 规则（幂等，依赖09）"
  "13_perf_index:缺陷图片排序覆盖索引（幂等）"
  "14_page_tab:页面页签表 sys_page_tab + 内置页签（幂等）"
  "15_exception_event_uk:异常事件唯一键迁移（幂等，空库安全，依赖08）"
  "16_stats_rollup:统计预聚合 agg_stats_* + 行数守卫（幂等）"
  "17_heartbeat_hour:心跳小时聚合 agg_heartbeat_hour（幂等，依赖16）"
  "18_stats_compare_tab:统计对比页签（幂等，依赖14）"
  "19_perf_index_2:相机汇总/明细/心跳覆盖索引（幂等）"
  "20_report_center:报表中心4表 + 锁版触发器（幂等）"
  "21_report_center_tab:报表中心页签（幂等，依赖14）"
)

for entry in "${SCRIPTS[@]}"; do
  FILE="${entry%%:*}"; DESC="${entry#*:}"
  PATH_TO_SQL="${SQL_DIR}/${FILE}.sql"
  [[ -f "$PATH_TO_SQL" ]] || die "缺少脚本：${PATH_TO_SQL}"

  log "导入 ${FILE}.sql（${DESC}）"
  # 用 < 直接重定向：bash 不做编码转换，中文原样进库
  if ! mysql "${MYSQL_ARGS[@]}" "$DATABASE" < "$PATH_TO_SQL"; then
    die "导入 ${FILE}.sql 失败，请检查上方错误输出"
  fi
  ok "${FILE}.sql 完成"
done

# --- 3. 校验 -----------------------------------------------------------------
TABLE_COUNT="$(mysql "${MYSQL_ARGS[@]}" -N -B -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='${DATABASE}';" 2>/dev/null | tr -d '[:space:]')"
ok "表数量：${TABLE_COUNT}"

HAS_PASSWORD_HASH="$(mysql "${MYSQL_ARGS[@]}" -N -B -e "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='${DATABASE}' AND table_name='sys_user' AND column_name='password_hash';" 2>/dev/null | tr -d '[:space:]')"
if [[ "$HAS_PASSWORD_HASH" == "1" ]]; then
  ok "sys_user.password_hash 已就位（可正常登录）"
else
  die "sys_user 缺 password_hash 列，请确认 04_align_entity_columns.sql 已执行"
fi

HAS_DIM_CAMERA="$(mysql "${MYSQL_ARGS[@]}" -N -B -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='${DATABASE}' AND table_name='dim_camera';" 2>/dev/null | tr -d '[:space:]')"
if [[ "$HAS_DIM_CAMERA" == "1" ]]; then
  ok "dim_camera 已就位（设备上报接口可用）"
else
  die "缺 dim_camera 表，设备上报接口会 500，请确认 02_final_schema_p0.sql 已执行"
fi

# 库名含连字符（wms-new）必须加反引号，否则被解析成 "wms 减 new" 语法错误；
# 且该查询失败不应静默杀脚本（pipefail + set -e），显式兜底
HAS_MAPPING="$(mysql "${MYSQL_ARGS[@]}" -N -B -e "SELECT COUNT(*) FROM \`${DATABASE}\`.cfg_camera_defect_mapping;" 2>/dev/null | tr -d '[:space:]' || true)"
ok "缺陷映射条数：${HAS_MAPPING:-查询失败（表可能未建，不影响本次部署）}"

# camera_type 是清理链路的安全阀：cleanup-test-cameras.sh 靠它算保护集。
# 缺这一列不会报错，只会让"哪些相机不能删"恒为空 —— 静默失效，必须显式校验。
CAMERA_TYPE_COLS="$(mysql "${MYSQL_ARGS[@]}" -N -B -e "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='${DATABASE}' AND column_name='camera_type' AND table_name IN ('dim_camera','camera_status');" 2>/dev/null | tr -d '[:space:]')"
if [[ "$CAMERA_TYPE_COLS" == "2" ]]; then
  ok "camera_type 已就位（dim_camera + camera_status）"
else
  die "camera_type 列缺失（应为 2 张表，实际 ${CAMERA_TYPE_COLS}），请确认 05_camera_type_migration.sql 已执行"
fi

echo
ok "数据库初始化完成"
echo "  下一步：systemctl reset-failed camera-detection && systemctl start camera-detection"
echo "  然后： ${INSTALL_DIR}/scripts/verify.sh"

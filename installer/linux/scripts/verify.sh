#!/usr/bin/env bash
# ==============================================================================
# 产线缺陷在线AI检测系统 —— 安装自检（Ubuntu 22.04 LTS）
#
# 用法：sudo ./verify.sh [--delivery] [base_url]
#   默认 base_url = http://127.0.0.1:${PORT}（PORT 取自 /etc/default/camera-detection）
#   --delivery  授权交付自检（LIC-10）：在常规自检之上追加 4 项授权断言，
#              并输出 ${WORK_DIR}/data/license/licenseSelfCheck.json。
#              常规模式对 MISSING/TRIAL 判通过；交付模式必须 VALID。
#
# 全部通过退出码 0；有失败项退出码 1。可直接接监控/流水线。
# ==============================================================================
set -uo pipefail

SERVICE_NAME="camera-detection"
INSTALL_DIR="${INSTALL_DIR:-/main/app/dist}"
WORK_DIR="${WORK_DIR:-/main/app}"

if [[ -r /etc/default/camera-detection ]]; then
  # shellcheck disable=SC1091
  . /etc/default/camera-detection
fi

PORT="${PORT:-8091}"

# --- 参数解析：--delivery 可在 base_url 前后任意位置 -------------------------
DELIVERY_MODE=false
_POSITIONAL=()
for _arg in "$@"; do
  case "$_arg" in
    --delivery) DELIVERY_MODE=true ;;
    *) _POSITIONAL+=("$_arg") ;;
  esac
done
BASE_URL="${_POSITIONAL[0]:-http://127.0.0.1:${PORT}}"

# 管理员口令：**必须显式提供**，不再用弱口令 123456 兜底（2026-11-23 决策 #1）。
# 两种提供方式（优先级从高到低）：
#   ① VERIFY_PASSWORD='实际口令' sudo -E ./verify.sh
#   ② /etc/default/camera-detection 里配置 ADMIN_PASSWORD（该文件 640，脚本自动 source）
# 没有以上任一来源时直接退出——避免现场改过口令后「用错口令却看似通过」。
ADMIN_USER="${ADMIN_USER:-admin}"
ADMIN_PASSWORD="${VERIFY_PASSWORD:-${ADMIN_PASSWORD:-}}"
if [[ -z "$ADMIN_PASSWORD" ]]; then
  printf '[verify] 错误：未提供管理员口令。请用 VERIFY_PASSWORD 环境变量，或在 /etc/default/camera-detection 配置 ADMIN_PASSWORD。\n' >&2
  exit 2
fi

PASS=0
FAIL=0
FAILED_ITEMS=()

# --- 代理免疫 -----------------------------------------------------------------
# 验收全部走 127.0.0.1 本机回环。桌面版 Ubuntu 常配 http_proxy 环境变量，
# curl 会把 127.0.0.1 的请求也交给代理 → 代理连不上 → 全部判 000，
# 表现为"应用明明就绪、验收 12 项全红"。强制绕过一切代理。
export NO_PROXY='*' no_proxy='*'
CURL_NOPROXY=('--noproxy' '*')

# --- 输出helpers -------------------------------------------------------------
if [[ -t 1 ]]; then
  C_OK=$'\033[1;32m'; C_BAD=$'\033[1;31m'; C_DIM=$'\033[2m'; C_HEAD=$'\033[1;36m'; C_OFF=$'\033[0m'
else
  C_OK=""; C_BAD=""; C_DIM=""; C_HEAD=""; C_OFF=""
fi

check() {
  local name="$1" passed="$2" detail="${3:-}"
  if [[ "$passed" == "true" ]]; then
    PASS=$((PASS+1)); printf "  ${C_OK}通过${C_OFF}  %-24s ${C_DIM}%s${C_OFF}\n" "$name" "$detail"
  else
    FAIL=$((FAIL+1)); FAILED_ITEMS+=("$name")
    printf "  ${C_BAD}失败${C_OFF}  %-24s %s\n" "$name" "$detail"
  fi
}

http_code() {
  curl -s -o /dev/null -w "%{http_code}" --max-time 10 "$@" 2>/dev/null || echo "000"
}

echo
echo "${C_HEAD}=========================================${C_OFF}"
echo "${C_HEAD}产线缺陷在线AI检测系统 - 安装自检报告${C_OFF}"
echo "${C_HEAD}=========================================${C_OFF}"
echo "  目标地址：${BASE_URL}"
echo

# --- 1. 运行环境 -------------------------------------------------------------
echo "${C_HEAD}[1] 运行环境${C_OFF}"

JAVA_BIN=""
if [[ -x "${INSTALL_DIR}/jre/bin/java" ]]; then
  JAVA_BIN="${INSTALL_DIR}/jre/bin/java"
elif [[ -n "${JAVA_HOME:-}" && -x "${JAVA_HOME}/bin/java" ]]; then
  JAVA_BIN="${JAVA_HOME}/bin/java"
elif command -v java >/dev/null 2>&1; then
  JAVA_BIN="$(command -v java)"
fi
if [[ -n "$JAVA_BIN" ]]; then
  JV="$("$JAVA_BIN" -version 2>&1 | head -1 || true)"
  check "Java 运行时" true "${JV:-已安装}"
else
  check "Java 运行时" false "未找到 java"
fi

MYSQL_BIN="$(command -v mysql 2>/dev/null || true)"
if [[ -n "$MYSQL_BIN" ]]; then
  MV="$("$MYSQL_BIN" --version 2>/dev/null | head -1 || true)"
  check "MySQL 客户端" true "${MV:-已安装}"
else
  check "MySQL 客户端" false "未找到 mysql 命令"
fi

# --- 2. 文件完整性 -----------------------------------------------------------
echo
echo "${C_HEAD}[2] 程序文件${C_OFF}"

[[ -f "${INSTALL_DIR}/app/time-bucket-demo.jar" ]] \
  && check "后端 JAR" true "${INSTALL_DIR}/app/time-bucket-demo.jar" \
  || check "后端 JAR" false "缺失"

[[ -f "${INSTALL_DIR}/config/application.yml" ]] \
  && check "外部配置" true "${INSTALL_DIR}/config/application.yml" \
  || check "外部配置" false "缺失"

[[ -f "/etc/default/camera-detection" ]] \
  && check "参数配置" true "/etc/default/camera-detection" \
  || check "参数配置" false "缺失"

# 现场 dist/sql 最低必需 6 份：01→05 建库 + 06 幂等索引补丁（全新部署应含 01→21 全量）。
# ★ 2026-11-23 修正：此前按源码 sql/deploy 的份数校验现场导致 44/45 假红，
#   改为只校验「最低必需集」——只查这些文件在不在，不数总数（build-release.sh
#   会把 21 份全打进 dist/sql，多出来的幂等补丁不影响本项）。
# ★ 2026-12-14：init-database.sh 已改为 01→21 全量建库（06→21 幂等）；现场自检仍只要求
#   最低 01→06（存量现场可能尚未补 07→21，不强制以免假红；全新部署应为 21 份）。
required_sql="01_init_schema_nodb.sql 02_final_schema_p0.sql 03_system_settings.sql 04_align_entity_columns.sql 05_camera_type_migration.sql 06_index_tuning.sql"
missing_sql=""
for _f in $required_sql; do
  [[ -f "${INSTALL_DIR}/sql/${_f}" ]] || missing_sql="${missing_sql} ${_f}"
done
sql_count=$(find "${INSTALL_DIR}/sql" -name "*.sql" 2>/dev/null | wc -l | tr -d ' ')
if [[ -z "$missing_sql" ]]; then
  check "建库脚本" true "${sql_count} 个（最低必需 01→06 齐全；全新部署应为 01→21 全量）"
else
  check "建库脚本" false "缺少:${missing_sql}（现场最低应有 01→06，找到 ${sql_count} 个）"
fi

# --- 3. 工作目录 -------------------------------------------------------------
echo
echo "${C_HEAD}[3] 工作目录${C_OFF}"

for d in "logs" "data/uploads/images"; do
  if [[ -d "${WORK_DIR}/${d}" ]]; then
    if [[ -w "${WORK_DIR}/${d}" ]]; then
      check "目录 ${d}" true "存在且可写"
    else
      check "目录 ${d}" false "存在但不可写（属主应为 cdsys）"
    fi
  else
    check "目录 ${d}" false "不存在"
  fi
done

# 缺陷图片目录：**实际落盘位置**，取自 config/application.yml 的 defect-image.upload.dir。
# 2026-10-31 修正：原来检查的是 ${WORK_DIR}/data/uploads/defect-images，
# 那是迁移前的遗留路径（应用根本不用），检查它等于检查一个永远为空的目录。
# 真正要检查的是配置里指的那个 —— 目录不存在会导致「上传返回成功但图片不落盘」。
DEFECT_IMAGE_DIR="$(sed -n 's/^[[:space:]]*dir:[[:space:]]*\(.*\)$/\1/p' \
  "${INSTALL_DIR}/config/application.yml" 2>/dev/null | grep -E '^/' | head -1)"
DEFECT_IMAGE_DIR="${DEFECT_IMAGE_DIR:-/main/app/data/images/defect-images/}"
DEFECT_IMAGE_DIR="${DEFECT_IMAGE_DIR%/}"
if [[ -d "$DEFECT_IMAGE_DIR" ]]; then
  if [[ -w "$DEFECT_IMAGE_DIR" ]]; then
    check "缺陷图片目录" true "${DEFECT_IMAGE_DIR}"
  else
    check "缺陷图片目录" false "${DEFECT_IMAGE_DIR} 存在但不可写（属主应为 cdsys）"
  fi
else
  check "缺陷图片目录" false "${DEFECT_IMAGE_DIR} 不存在 —— 图片上传会「成功但不落盘」"
fi

# --- 3a. 统一布局与数据盘（2026-11 新增）------------------------------------
# 背景：全部产品文件收敛到 /main/app，/main 是**数据盘挂载点**。
# 最危险的故障模式是「数据盘没挂上」—— 此时 /main 只是系统盘上的普通目录，
# 程序与数据静默写进系统盘，重启或修好挂载后看起来"数据全丢"，且没有任何报错。
# 因此这里把「挂载、unit 依赖、fstab、结构、图片白名单、跨盘副本」全部变成可验证项。
# 只在 /etc/default 声明了 BASE 的机器上检查（老布局机器跳过 [3a] 这 6 项，
# 因此老布局是 35 项、统一布局是 45 项；改动本文件的检查项数时两个数都要跟着改文档）。
LAYOUT_ENABLED=0
grep -q '^BASE=' /etc/default/camera-detection 2>/dev/null && LAYOUT_ENABLED=1

if [[ "$LAYOUT_ENABLED" -eq 1 ]]; then
  BASE="${BASE:-/main/app}"
  BASE_MOUNT="$(dirname "$BASE")"
  echo
  echo "${C_HEAD}[3a] 统一布局与数据盘${C_OFF}"

  MAIN_SRC="$(findmnt -n -o SOURCE --target "$BASE_MOUNT" 2>/dev/null || true)"
  ROOT_SRC="$(findmnt -n -o SOURCE --target / 2>/dev/null || true)"
  if [[ -n "$MAIN_SRC" && "$MAIN_SRC" != "$ROOT_SRC" ]]; then
    check "数据盘挂载" true "${BASE_MOUNT} ← ${MAIN_SRC}（系统盘 ${ROOT_SRC}）"
  else
    check "数据盘挂载" false "${BASE_MOUNT} 与系统盘同设备（${ROOT_SRC:-未知}）—— 数据会静默写进系统盘"
  fi

  if grep -qx "RequiresMountsFor=${BASE_MOUNT}" /etc/systemd/system/camera-detection.service 2>/dev/null; then
    check "unit 挂载依赖" true "RequiresMountsFor=${BASE_MOUNT}"
  else
    check "unit 挂载依赖" false "camera-detection.service 缺 RequiresMountsFor=${BASE_MOUNT} —— 盘未挂载时会启动并写错盘"
  fi

  FSTAB_LINE="$(awk -v m="$BASE_MOUNT" '$2==m' /etc/fstab 2>/dev/null | head -1)"
  if [[ -z "$FSTAB_LINE" ]]; then
    check "fstab 挂载项" false "/etc/fstab 无 ${BASE_MOUNT} 条目 —— 重启后不会自动挂载"
  elif [[ "$FSTAB_LINE" == *nofail* ]]; then
    check "fstab 挂载项" false "${BASE_MOUNT} 带 nofail —— 盘故障时会静默退化为系统盘目录"
  else
    check "fstab 挂载项" true "${BASE_MOUNT} 无 nofail"
  fi

  LAYOUT_MISSING=""
  for _p in "${BASE}/dist/app/time-bucket-demo.jar" "${BASE}/dist/config/application.yml" \
            "${BASE}/data/images/defect-images" "${BASE}/logs" \
            "${BASE}/data/backup/db/full" "${BASE}/run"; do
    [[ -e "$_p" ]] || LAYOUT_MISSING="${LAYOUT_MISSING} ${_p#"${BASE}"/}"
  done
  if [[ -z "$LAYOUT_MISSING" ]]; then
    check "布局完整性" true "dist / data / logs / run 齐备"
  else
    check "布局完整性" false "缺少：${LAYOUT_MISSING# }"
  fi

  case "$DEFECT_IMAGE_DIR" in
    */defect-images*) check "图片路径白名单" true "$DEFECT_IMAGE_DIR" ;;
    *) check "图片路径白名单" false "${DEFECT_IMAGE_DIR:-未配置} 不含 /defect-images/ —— Java 读图会全部 403" ;;
  esac

  # 注意：BACKUP_FULL_DIR 在 3c 才定义，这里必须自带默认值（set -u 下未定义即崩）
  OFF_DB="${OFFSITE_DIR:-/var/backups/camera-detection/db}"
  BAK_DIR_3A="${BACKUP_FULL_DIR:-/main/app/data/backup/db/full}"
  OFF_SRC="$(df --output=source "$OFF_DB" 2>/dev/null | tail -1 || true)"
  BAK_SRC="$(df --output=source "$BAK_DIR_3A" 2>/dev/null | tail -1 || true)"
  if [[ -d "$OFF_DB" && -n "$OFF_SRC" && "$OFF_SRC" != "$BAK_SRC" ]]; then
    check "跨盘副本" true "${OFF_SRC} ≠ ${BAK_SRC}（系统盘上的副本）"
  elif [[ -d "$OFF_DB" ]]; then
    check "跨盘副本" false "${OFF_DB} 与主备份同盘（${BAK_SRC:-?}）—— 不抗单盘故障"
  else
    check "跨盘副本" false "${OFF_DB} 不存在 —— 数据盘故障将同时丢失库与备份"
  fi
fi

# 从 /etc/default 读数据库口令（640 root）。**定义必须放在第一个使用点之前** ——
# 3d 与第 7 节都要用；原先定义在第 7 节，早于它的段落只能各自重复读取逻辑。
_read_db_pw() {
  local pw="${MYSQL_PASSWORD:-}"
  if [[ -z "$pw" && -r /etc/default/camera-detection ]]; then
    pw="$(sed -n 's/^MYSQL_PASSWORD=["'\'']\{0,1\}\([^"'\'']*\)["'\'']\{0,1\}$/\1/p' \
      /etc/default/camera-detection | head -1)"
  fi
  echo "$pw"
}

# --- 3b. 保留期口径一致性（v2 P0-4）-----------------------------------------
# 背景：图片归档月表按 config/application.yml 的 app.archive.images.retain-days
# （730 天）保留，磁盘上的日期目录却是由 /etc/cron.d 里的 KEEP_DAYS 删的。
# 两边口径必须一致 —— install.sh 曾经把 cron 写成 KEEP_DAYS=7，重装一次就会把
# 7 天前的图片删掉、库里记录仍在（大面积裂图）。这个检查把「跨进程的隐式契约」
# 变成可验证项：改了一边忘了另一边，verify 直接报红。
YML_FILE="${INSTALL_DIR}/config/application.yml"
# 可用环境变量覆盖，仅为便于在非现场环境做「口径不一致必须报红」的负向测试
CRON_FILE="${CRON_FILE:-/etc/cron.d/cleanup-defect-images}"

# ★ 注意「外部配置不全」是常态：Spring 按 key 合并，外部 application.yml 只覆盖它写了
#   的键，没写的走 JAR 内 BOOT-INF/classes/application.yml。现场实测外部配置 100 行里
#   一个 app.archive.* 都没有（归档任务日志里 hotDays=31 就是 JAR 默认值）。
#   所以取不到时必须回退到 JAR 内默认值 —— 否则这个检查会变成「外部配置没写就报红」，
#   那是误报，会训练人直接忽略它。
ARCHIVE_RETAIN="$(awk '/^[[:space:]]*retain-days:/{v=$2; gsub(/[^0-9]/,"",v); print v; exit}' \
  "$YML_FILE" 2>/dev/null)"
RETAIN_SOURCE="$YML_FILE"
if [[ -z "$ARCHIVE_RETAIN" && -f "${INSTALL_DIR}/app/time-bucket-demo.jar" ]] \
     && command -v unzip >/dev/null 2>&1; then
  ARCHIVE_RETAIN="$(unzip -p "${INSTALL_DIR}/app/time-bucket-demo.jar" \
    BOOT-INF/classes/application.yml 2>/dev/null \
    | awk '/^[[:space:]]*retain-days:/{v=$2; gsub(/[^0-9]/,"",v); print v; exit}')"
  RETAIN_SOURCE="JAR 内默认（外部配置未覆盖）"
fi
CRON_KEEP="$(grep -oE 'KEEP_DAYS=[0-9]+' "$CRON_FILE" 2>/dev/null | head -1 | cut -d= -f2)"

if [[ -z "$ARCHIVE_RETAIN" || -z "$CRON_KEEP" ]]; then
  check "保留期口径" false "取不到值（retain-days='${ARCHIVE_RETAIN}' 来源=${RETAIN_SOURCE}，cron KEEP_DAYS='${CRON_KEEP}'）"
elif [[ "$ARCHIVE_RETAIN" == "$CRON_KEEP" ]]; then
  check "保留期口径" true "归档与磁盘清理均为 ${CRON_KEEP} 天（${RETAIN_SOURCE}）"
else
  check "保留期口径" false "归档 ${ARCHIVE_RETAIN} 天（${RETAIN_SOURCE}）vs 磁盘清理 ${CRON_KEEP} 天 —— 不一致会导致裂图或磁盘泄漏"
fi

# /etc/cron.d/* 是 644 全局可读的，把 MYSQL_PASSWORD 写进去等于把库口令
# 公开给所有本地用户。这是 H2 的回归防线，别再写回 cron。
#
# ★ 2026-11-07 v3：从「只查 CRON_FILE 单文件」改为「遍历整个目录」。
#   实测现场残留 /etc/cron.d/cleanup-defect-images.bak-20261105 与 .bak-20261107：
#   644 root:root、`sudo -u nobody cat` 可读、内容是改造前的旧 cron 行、
#   里面躺着**当前有效**的数据库 root 口令。单文件检查对此完全看不见——
#   改造时新文件写对了，旧文件没删，防线就漏在这一步。
#   注意 find 必须带 dotfile（cron 目录里出现 .swp/.bak 是常态）。
CRON_DIR="${CRON_DIR:-$(dirname "$CRON_FILE")}"
LEAK_FILES=""
if [[ -d "$CRON_DIR" ]]; then
  while IFS= read -r _f; do
    [[ -f "$_f" ]] || continue
    if grep -q 'MYSQL_PASSWORD' "$_f" 2>/dev/null; then
      LEAK_FILES="${LEAK_FILES} $(basename "$_f")"
    fi
  done < <(find "$CRON_DIR" -maxdepth 1 -type f 2>/dev/null)
fi

if [[ -n "$LEAK_FILES" ]]; then
  check "cron 无明文口令" false "${CRON_DIR} 下这些文件含 MYSQL_PASSWORD：${LEAK_FILES} —— 应改为脚本自读 /etc/default/camera-detection"
elif [[ -d "$CRON_DIR" ]]; then
  check "cron 无明文口令" true "${CRON_DIR}（整个目录，$(find "$CRON_DIR" -maxdepth 1 -type f 2>/dev/null | wc -l) 个文件）"
fi

# --- 3b-2. cron 指向统一布局（2026-11-13）-----------------------------------
# 现场实测：三个计划任务**全部**还指着 /usr/local/bin/*.sh（迁移前的副本）。
# 后果不是"多占几个文件"，而是：
#   旧版 check-disk-usage.sh 的 MOUNTS 默认是「/ /var /data」，而 /data 早就不是挂载点
#   → `df /data` 返回的是**系统盘**（40G），500G 数据盘 /main 从未被巡检；
#   旧版 cleanup-zk54-incremental.sh 缺「调用方显式传值优先于 /etc/default」的修复。
# 根因：迁移只改了 install.sh 的**生成模板**，没有重写**已存在**的 /etc/cron.d/*，
#       而本脚本当时只查「保留期口径」和「明文口令」，两项都通过 → 40/40 全绿却漏了。
# 顺带查被调用脚本是否存在：cron 路径写错时只会静默失败，不产生任何日志。
# ★ 只在统一布局机器上判「必须指向 ${INSTALL_DIR}/scripts/」——
#   老布局机器（没声明 BASE）本来就该调 /usr/local/bin/*，判它错是假红。
LEGACY_CRON_FILES=""
MISSING_CRON_TARGETS=""
if [[ -d "$CRON_DIR" ]]; then
  while IFS= read -r _f; do
    [[ -f "$_f" ]] || continue
    if [[ "$LAYOUT_ENABLED" -eq 1 ]]; then
      grep -qE '/usr/local/bin/(cleanup|check-disk)' "$_f" 2>/dev/null \
        && LEGACY_CRON_FILES="${LEGACY_CRON_FILES} $(basename "$_f")"
    fi
    while IFS= read -r _p; do
      [[ -n "$_p" ]] || continue
      [[ -x "$_p" ]] || MISSING_CRON_TARGETS="${MISSING_CRON_TARGETS} ${_p}"
    done < <(grep -oE '/(main/app|opt|camera)[^ ]*\.sh' "$_f" 2>/dev/null)
  done < <(find "$CRON_DIR" -maxdepth 1 -type f 2>/dev/null)
fi

if [[ -n "$LEGACY_CRON_FILES" ]]; then
  check "cron 脚本路径" false "${CRON_DIR} 下仍引用 /usr/local/bin 旧副本：${LEGACY_CRON_FILES} —— 应改指 ${INSTALL_DIR}/scripts/"
elif [[ -n "$MISSING_CRON_TARGETS" ]]; then
  check "cron 脚本路径" false "cron 引用的脚本不存在：${MISSING_CRON_TARGETS} —— cron 会静默失败"
elif [[ -d "$CRON_DIR" ]]; then
  if [[ "$LAYOUT_ENABLED" -eq 1 ]]; then
    check "cron 脚本路径" true "全部指向 ${INSTALL_DIR}/scripts/ 且脚本存在"
  else
    check "cron 脚本路径" true "老布局：脚本路径存在且可执行（不校验统一布局）"
  fi
fi

# --- 3b-3. cron 调度完整性（2026-12-14，M3 现场对账）------------------------
# 背景：历史事故「只改 install.sh 的 cron 模板、没重写现场已存在的 /etc/cron.d/*」，
#       导致模板改了现场没变而全绿漏判（见 3b-2 注释）。3b-2 查的是"脚本路径是否
#       指向统一布局"，本项补查"关键调度任务是否都在、调度点是否正确"——
#       只报确定性的缺失（文件不存在 / 调度行缺失 / 明确指向废弃 /data），
#       不比对随现场布局变化的路径值，避免误报。
# ★ 三个 cron 由 install.sh 生成；老布局机器缺 cleanup-test-camera-images 属正常，
#   故该项只要求前两个"清理+磁盘巡检"必备，TEST 清理若存在则校验调度点。
CRON_SCHED_ISSUES=""
# 1) 缺陷图片清理：应存在且含 "30 3 * * *"（每日 03:30）
CLEAN_CRON="${CRON_FILE:-/etc/cron.d/cleanup-defect-images}"
if [[ ! -f "$CLEAN_CRON" ]]; then
  CRON_SCHED_ISSUES="${CRON_SCHED_ISSUES} cleanup-defect-images(缺失)"
elif ! grep -qE '^[[:space:]]*30[[:space:]]+3[[:space:]]+\*[[:space:]]+\*[[:space:]]+\*' "$CLEAN_CRON" 2>/dev/null; then
  CRON_SCHED_ISSUES="${CRON_SCHED_ISSUES} cleanup-defect-images(缺03:30调度)"
fi
# 2) 磁盘巡检：应存在且含 "*/30"（每 30 分钟）；废弃 /data 是已知事故点
DISK_CRON="${CRON_DIR:-/etc/cron.d}/check-disk-usage"
if [[ ! -f "$DISK_CRON" ]]; then
  CRON_SCHED_ISSUES="${CRON_SCHED_ISSUES} check-disk-usage(缺失)"
elif grep -qE 'CAPACITY_MOUNT=/data([^a-zA-Z0-9_]|$)' "$DISK_CRON" 2>/dev/null \
     && ! grep -qE 'CAPACITY_MOUNT=/main' "$DISK_CRON" 2>/dev/null; then
  CRON_SCHED_ISSUES="${CRON_SCHED_ISSUES} check-disk-usage(仍指向废弃/data)"
elif ! grep -qE '^\*/30[[:space:]]' "$DISK_CRON" 2>/dev/null; then
  CRON_SCHED_ISSUES="${CRON_SCHED_ISSUES} check-disk-usage(缺30分调度)"
fi
# 3) TEST 相机清理（统一布局才有）：若存在应含 "15 *"（每小时 :15）
TEST_CRON="${CRON_DIR:-/etc/cron.d}/cleanup-test-camera-images"
if [[ -f "$TEST_CRON" ]] \
   && ! grep -qE '^[[:space:]]*15[[:space:]]+\*[[:space:]]' "$TEST_CRON" 2>/dev/null; then
  CRON_SCHED_ISSUES="${CRON_SCHED_ISSUES} cleanup-test-camera-images(缺:15调度)"
fi

if [[ -n "$CRON_SCHED_ISSUES" ]]; then
  check "cron 调度完整性" false "模板与现场漂移:${CRON_SCHED_ISSUES} —— 改 install.sh 后须同步重写现场 /etc/cron.d/*"
else
  check "cron 调度完整性" true "清理(03:30)/磁盘(*/30)/TEST(:15 若存在) 调度行齐全"
fi

# --- 3b-4. 交付面完整性（2026-12-14）----------------------------------------
# 查两件"现场部署物是否就是交付包该有的样子"的事：
#  ① VERSION 文件：没有它现场回答不了"这台机器装的是哪个 commit"，故障定位第一步就卡住。
#     由 build-release.sh 在打包时写入 ${APP_DIR}/VERSION，service.sh version 直接读取。
#  ② 授权签发工具残留：LIC-08 已在 build-release.sh 排除 gen_license.py / issue_license*.py，
#     但**历史包**曾把它们装到现场。客户机器留着签发工具 = 客户能自行签发任意授权，
#     授权体系形同虚设。本项把它变成每次验收都能看见的红灯，而不是靠人记得去删。
DELIVERY_ISSUES=""
if [[ ! -f "${INSTALL_DIR}/app/VERSION" ]]; then
  DELIVERY_ISSUES="${DELIVERY_ISSUES} 缺app/VERSION(无法确认部署版本)"
fi
for _tool in gen_license.py issue_license.py issue_license_gui.py; do
  if [[ -f "${INSTALL_DIR}/scripts/${_tool}" ]]; then
    DELIVERY_ISSUES="${DELIVERY_ISSUES} 残留签发工具(${_tool})"
  fi
done

# ③ VERSION 里的 SHA256 是否还对应这台机器上**正在跑**的 jar（2026-12-14 评审新增）。
#   原来只判「VERSION 存在」——存在不代表内容是真的：增量部署换掉了 jar 却忘了回写
#   VERSION，文件还躺在那儿，记录的却是上一个包的指纹，故障定位时反而误导。
#   ★ 只在「jar 的 mtime 比 VERSION 新」时才判红：这是增量部署的特征。
#     全量部署时 build-release.sh 先写 jar 再写 VERSION，顺序相反 → 不会误报。
#     这样既不产生必然假红，又能抓住真正的"换了 jar 没更版本"。
_VJ="${INSTALL_DIR}/app/VERSION"
_VJAR="${INSTALL_DIR}/app/time-bucket-demo.jar"
if [[ -f "$_VJ" && -f "$_VJAR" ]]; then
  _REC_SHA="$(grep -oE '[0-9a-fA-F]{64}' "$_VJ" 2>/dev/null | head -1)"
  if [[ -n "$_REC_SHA" ]]; then
    _ACT_SHA="$(sha256sum "$_VJAR" 2>/dev/null | cut -d' ' -f1)"
    if [[ "$_REC_SHA" != "$_ACT_SHA" && "$_VJAR" -nt "$_VJ" ]]; then
      DELIVERY_ISSUES="${DELIVERY_ISSUES} VERSION记录的SHA256与jar不符且jar更新(增量部署后未回写VERSION)"
    fi
  fi
fi

if [[ -n "$DELIVERY_ISSUES" ]]; then
  check "交付面完整性" false "${DELIVERY_ISSUES} —— 签发工具立即删除；VERSION 由 build-release.sh 生成，重新发版或手工补写"
else
  check "交付面完整性" true "VERSION 存在且与 jar 指纹一致、无授权签发工具残留"
fi

# --- 3c. 备份新鲜度（v3 P0-4）------------------------------------------------
# 「备份文件存在」和「备份能恢复」是两件事；「备份一直在更新」是第三件事。
# timer 被 disable、机器时间漂移、有人 `systemctl stop` 了 service —— 这三种情况
# **不产生任何错误日志**，因为没有失败，只是没有发生。备份唯一的失败模式正是
# 「静默停摆」，而这个模式此前没有任何检查项能发现。
# 阈值 26h：每日 01:00 跑 + 最多 5 分钟随机延迟，留 1 小时余量。
BACKUP_FULL_DIR="${BACKUP_FULL_DIR:-/main/app/data/backup/db/full}"
BACKUP_MAX_AGE_H="${BACKUP_MAX_AGE_H:-26}"
if [[ -d "$BACKUP_FULL_DIR" ]]; then
  LATEST_BACKUP="$(ls -1t "$BACKUP_FULL_DIR"/*.sql.zst 2>/dev/null | head -1)"
  if [[ -z "$LATEST_BACKUP" ]]; then
    check "备份新鲜度" false "${BACKUP_FULL_DIR} 下没有任何 .sql.zst —— 从未成功备份过"
  else
    BACKUP_AGE_H=$(( ( $(date +%s) - $(stat -c %Y "$LATEST_BACKUP") ) / 3600 ))
    # sha256 存在则顺手校验：要证明的是「文件没坏」，不只是「文件在」
    BACKUP_SHA_STATE="未提供 .sha256"
    if [[ -f "${LATEST_BACKUP}.sha256" ]]; then
      if ( cd "$(dirname "$LATEST_BACKUP")" && sha256sum -c "$(basename "$LATEST_BACKUP").sha256" ) >/dev/null 2>&1; then
        BACKUP_SHA_STATE="sha256 通过"
      else
        BACKUP_SHA_STATE="sha256 不匹配（备份已损坏）"
      fi
    fi
    if [[ "$BACKUP_AGE_H" -le "$BACKUP_MAX_AGE_H" && "$BACKUP_SHA_STATE" != *"不匹配"* ]]; then
      check "备份新鲜度" true "$(basename "$LATEST_BACKUP")，${BACKUP_AGE_H} 小时前，${BACKUP_SHA_STATE}"
    elif [[ "$BACKUP_SHA_STATE" == *"不匹配"* ]]; then
      check "备份新鲜度" false "$(basename "$LATEST_BACKUP") ${BACKUP_SHA_STATE} —— 这份备份不可用于恢复"
    else
      check "备份新鲜度" false "最新备份已 ${BACKUP_AGE_H} 小时（阈值 ${BACKUP_MAX_AGE_H}h）—— 备份定时器可能已停止：systemctl status camera-detection-backup.timer"
    fi
  fi
fi

# --- 3c-2. binlog 副本新鲜度（2026-11-13）------------------------------------
# backup-database.sh 自 v2 P0-3（2026-11-07）就有 binlog 增量备份（mysqlbinlog
# --read-from-remote-server --raw，只取 dump 起点之后的增量，副本侧保留 14 天），
# 但**没有任何检查项验证它真的在跑**。该脚本自己的注释就记着历史状态：
#   「${BACKUP_DIR}/binlog/ 从来是空目录 —— 有能力做分钟级恢复却从没接上」
# 代码有、实际没跑 = RPO 静默退回 24 小时，且日志里什么都不报。
#
# 判据：目录非空 + 最新文件 mtime ≤ 26h（与全备同口径：01:00 + 5min 抖动 + 余量）。
# ⚠️ 假红的唯一情形：产线长时间零写入 → binlog 不轮转、已封口文件不重拷 → mtime 不更新。
#    此时看详情里的「共 N 个」即可判断机制本身是好的（N>1 说明历史增量都在）。
#
# ⚠️ 路径必须是 `/var/backups/camera-detection/db/binlog`，**不能漏掉 `db` 段**。
#    backup-database.sh 的 OFFSITE_DIR 默认是 `/var/backups/camera-detection/db`，
#    binlog 跨盘副本因此落在 `${OFFSITE_DIR}/binlog/`。本检查项最初写成
#    `/var/backups/camera-detection/binlog`（2026-11-13 上线首跑即恒红），
#    而同脚本的 IMAGES_DST 恰恰不带 `db` 段（图片副本独立在 .../images）——
#    两者不对称，抄路径时极易抄错。写死前先对 backup-database.sh 核实。
BINLOG_DST="${BINLOG_DST:-/var/backups/camera-detection/db/binlog}"
BINLOG_MAX_AGE_H="${BINLOG_MAX_AGE_H:-26}"
if [[ "$LAYOUT_ENABLED" -eq 1 ]]; then
  if [[ ! -d "$BINLOG_DST" ]]; then
    check "binlog 副本" false "${BINLOG_DST} 不存在 —— binlog 增量备份从未跑过（RPO 退回 24h）：journalctl -u camera-detection-backup -n 50"
  else
    _BINLOG_N="$(ls -1 "$BINLOG_DST" 2>/dev/null | wc -l)"
    if [[ "${_BINLOG_N:-0}" -eq 0 ]]; then
      check "binlog 副本" false "${BINLOG_DST} 是空目录 —— 备份机制存在但从未成功复制（RPO 退回 24h）"
    else
      _BINLOG_LATEST="$(ls -1t "$BINLOG_DST"/* 2>/dev/null | head -1)"
      _BINLOG_AGE_H=$(( ( $(date +%s) - $(stat -c %Y "$_BINLOG_LATEST") ) / 3600 ))
      _BINLOG_KB="$(du -sk "$BINLOG_DST" 2>/dev/null | cut -f1 || true)"
      case "${_BINLOG_KB:-}" in ''|*[!0-9]*) _BINLOG_KB=0 ;; esac
      if [[ "$_BINLOG_AGE_H" -le "$BINLOG_MAX_AGE_H" ]]; then
        check "binlog 副本" true "$(basename "$_BINLOG_LATEST")，${_BINLOG_AGE_H} 小时前，共 ${_BINLOG_N} 个 / $(( _BINLOG_KB / 1024 ))MB"
      else
        check "binlog 副本" false "最新 $(basename "$_BINLOG_LATEST") 已 ${_BINLOG_AGE_H} 小时（阈值 ${BINLOG_MAX_AGE_H}h），共 ${_BINLOG_N} 个 —— 产线长期零写入时属正常；否则查 backup-database.sh 的 backup_binlogs"
      fi
    fi
  fi
fi

# --- 3d. 图片副本不含 TEST 相机（2026-11-07）----------------------------------
# 背景：TEST 相机（压测）单日写 907MB，源侧每小时清掉；副本侧按「30 天窗口 +
# 不用 --delete」把它们全留着 → 副本 3.6G vs 源 911M，长期挤占 /var 系统盘。
# backup-database.sh 已改为排除 TEST 目录并加总量上限；这里把「副本真的干净」
# 变成可验证项 —— 改了排除逻辑而忘记验证，问题会静默重现。
# 数据库不可用时不判红（无法确定哪些是 TEST），只提示。
IMAGES_DST="${IMAGES_DST:-/var/backups/camera-detection/images}"
IMAGES_MAX_GB="${IMAGE_BACKUP_MAX_GB:-20}"
if [[ -d "$IMAGES_DST" ]]; then
  _VERIFY_DBPW="$(_read_db_pw)"
  _TEST_CODES=""
  if [[ -n "$_VERIFY_DBPW" ]]; then
    _TEST_CODES="$(MYSQL_PWD="$_VERIFY_DBPW" mysql -h127.0.0.1 -uroot -D "${VERIFY_DB_NAME:-wms-new}" -N -B -e "
      SELECT DISTINCT camera_code FROM dim_camera    WHERE camera_type='TEST' AND IFNULL(is_deleted,0)=0
      UNION
      SELECT DISTINCT camera_code FROM camera_status WHERE camera_type='TEST'" 2>/dev/null | sed '/^[[:space:]]*$/d')"
  fi
  _DIRTY=""
  for _c in $_TEST_CODES; do
    for _d in "$IMAGES_DST"/*/"$_c"; do
      [[ -d "$_d" ]] && _DIRTY="${_DIRTY} ${_d#"$IMAGES_DST"/}"
    done
  done
  _DST_KB="$(du -sk "$IMAGES_DST" 2>/dev/null | cut -f1 || true)"
  case "${_DST_KB:-}" in ''|*[!0-9]*) _DST_KB=0 ;; esac
  if [[ -n "$_DIRTY" ]]; then
    check "图片副本无 TEST 相机" false "副本残留 TEST 目录：${_DIRTY# } —— backup-database.sh 的 --exclude 未生效"
  elif [[ -z "$_TEST_CODES" ]]; then
    check "图片副本无 TEST 相机" true "无 TEST 相机（或数据库不可用），副本 $(du -sh "$IMAGES_DST" 2>/dev/null | cut -f1)"
  elif [[ "$_DST_KB" -gt $(( IMAGES_MAX_GB * 1024 * 1024 )) ]]; then
    check "图片副本无 TEST 相机" false "副本 $(( _DST_KB / 1024 / 1024 ))GB 超过上限 ${IMAGES_MAX_GB}GB —— 总量回收未生效"
  else
    check "图片副本无 TEST 相机" true "已排除 ${_TEST_CODES//$'\n'/, }；副本 $(du -sh "$IMAGES_DST" 2>/dev/null | cut -f1) / 上限 ${IMAGES_MAX_GB}GB"
  fi
fi

# --- 3b. JVM 调优参数（2026-11-19 评审新增）----------------------------------
# 背景：服务 `PrivateTmp=true`（安全加固）→ 外部 jstat/jcmd **attach 不上**
#   （服务私有 /tmp 命名空间）→ 没有 GC 日志就等于**完全没有堆诊断能力**。
#   现场实测：jstat 报 "not found"，堆长期贴着 Xmx（RSS 2.37GB vs Xmx 2GB）却无从分析。
# 本检查项保证关键参数不丢：GC 日志、G1GC、堆外上限、OOM dump。
JVM_OPTS_RAW="$(sed -n 's/^JAVA_OPTS="\(.*\)"$/\1/p' /etc/default/camera-detection 2>/dev/null | head -1)"
if [[ -n "$JVM_OPTS_RAW" ]]; then
  jvm_missing=""
  [[ "$JVM_OPTS_RAW" == *"UseG1GC"* ]]            || jvm_missing="${jvm_missing} G1GC"
  [[ "$JVM_OPTS_RAW" == *"PrintGCDetails"* ]]        || jvm_missing="${jvm_missing} GC日志"
  [[ "$JVM_OPTS_RAW" == *"MaxMetaspaceSize"* ]]      || jvm_missing="${jvm_missing} 元空间上限"
  [[ "$JVM_OPTS_RAW" == *"HeapDumpOnOutOfMemoryError"* ]] || jvm_missing="${jvm_missing} OOM转储"
  [[ "$JVM_OPTS_RAW" == *"ReservedCodeCacheSize"* ]] || jvm_missing="${jvm_missing} 代码缓存上限"
  if [[ -z "$jvm_missing" ]]; then
    jvm_heap="$(printf '%s' "$JVM_OPTS_RAW" | grep -oE '\-Xmx[0-9]+m' | head -1)"
    check "JVM 调优参数" true "G1GC / GC 日志 / 堆外上限 / OOM 转储 齐备（${jvm_heap}）"
  else
    check "JVM 调优参数" false "缺少：${jvm_missing}（PrivateTmp=true 时无 GC 日志=无法诊断堆）"
  fi
  # GC 日志目录必须可写（服务以 cdsys 运行）
  gc_log_dir="$(printf '%s' "$JVM_OPTS_RAW" | grep -oE '\-Xloggc:[^ ]+' | head -1 | cut -d: -f2 | xargs -r dirname)"
  if [[ -n "$gc_log_dir" && -d "$gc_log_dir" ]]; then
    if [[ -w "$gc_log_dir" ]]; then
      check "GC 日志目录" true "${gc_log_dir}"
    else
      check "GC 日志目录" false "${gc_log_dir} 不可写（服务用户 cdsys 写不进 → GC 日志会丢失）"
    fi
  else
    check "GC 日志目录" false "未配置 -Xloggc 或目录不存在 → 无堆诊断能力"
  fi
else
  check "JVM 调优参数" false "/etc/default/camera-detection 里没有 JAVA_OPTS"
fi

# --- 3c. logrotate 遗留配置（2026-11-19 评审 N-03 新增）----------------------
# 背景：logrotate 会加载 /etc/logrotate.d/ 下的**所有**文件（不只主配置）。
# 人工备份留下的 camera-detection.bak-20261107 仍指向旧布局，它的通配符 *.log
# 会匹配到 root 拥有的 cleanup 日志，配合 `su cdsys` + `copytruncate`（需写权限）
# → 每天 Permission denied，**logrotate 每天 exit 1**，systemd 报 Failed，
# 反而掩盖了真正的轮转失败。这个检查项让这类问题在巡检时就能发现。
if [[ -d /etc/logrotate.d ]]; then
  stale_logrotate="$(ls -1 /etc/logrotate.d/camera-detection.bak-* 2>/dev/null || true)"
  if [[ -z "$stale_logrotate" ]]; then
    check "logrotate 遗留配置" true "无 camera-detection.bak-* 残留"
  else
    check "logrotate 遗留配置" false "存在 $(echo "$stale_logrotate" | tr '\n' ' ')—— 会被 logrotate 一并加载，导致每日 exit 1（移出该目录即可）"
  fi
fi

# --- 3c. 统计聚合表体系（2026-12-11 新增）------------------------------------
# 背景：16/17 号脚本建 agg_stats_* 八张表 + agg_heartbeat_hour + sys_table_row_guard。
# 「只发版不执行 SQL」是本项目反复出现的静默失败模式 —— 聚合任务会因表不存在直接
# 失败，但**心跳小时表是唯一不可由明细重建的产物**（明细 31 天后被守卫裁剪且无归档月表），
# 漏执行一次 SQL 等于永久丢一段历史。所以把它做成 verify 的硬项。
#
# ★ 判定口径：表必须存在；行数只做**提示**不做红线 ——
#   首次部署后必须手动跑 backfill，没跑之前聚合表为 0 行是预期状态，
#   若把「0 行」判成 FAIL，会让运维在正确的部署顺序下看到假红。
_AGG_PW="$(_read_db_pw)"
if [[ -z "$_AGG_PW" ]] || ! command -v mysql >/dev/null 2>&1; then
  check "统计聚合表" false "缺少数据库口令或 mysql 客户端，无法校验"
else
  # ★ 2026-12-11 现场实测修正：GROUP_CONCAT 在「一张都不缺」时返回 SQL NULL，
  #   mysql -N -B 会把 NULL 打印成字面量 "NULL"，被下面的 `-n` 判成"有缺表"——
  #   首次部署 11 张表全齐也报红，属校验脚本自身的假阳性。
  #   用 IFNULL(...,'') 把"无缺表"落成空串；同时把字面量 NULL 兜底成空串。
  _AGG_MISSING="$(MYSQL_PWD="$_AGG_PW" mysql -h127.0.0.1 -uroot -D "${VERIFY_DB_NAME:-wms-new}" -N -B -e "
    SELECT IFNULL(GROUP_CONCAT(t.n SEPARATOR ','),'') FROM (
      SELECT 'agg_stats_quality_30m' n UNION ALL SELECT 'agg_stats_quality_day'
      UNION ALL SELECT 'agg_stats_quality_week' UNION ALL SELECT 'agg_stats_quality_month'
      UNION ALL SELECT 'agg_stats_defect_30m' UNION ALL SELECT 'agg_stats_defect_day'
      UNION ALL SELECT 'agg_stats_defect_week' UNION ALL SELECT 'agg_stats_defect_month'
      UNION ALL SELECT 'agg_heartbeat_hour' UNION ALL SELECT 'sys_table_row_guard'
      UNION ALL SELECT 'stats_rollup_job'
    ) t
    WHERE NOT EXISTS (
      SELECT 1 FROM information_schema.TABLES
       WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = t.n
    );" 2>/dev/null || echo "__QUERY_FAILED__")"
  [[ "$_AGG_MISSING" == "NULL" ]] && _AGG_MISSING=""

  if [[ "$_AGG_MISSING" == "__QUERY_FAILED__" ]]; then
    check "统计聚合表" false "查询失败（数据库不可达或无权限）"
  elif [[ -n "$_AGG_MISSING" ]]; then
    check "统计聚合表" false "缺表：${_AGG_MISSING} —— 请依次执行 16_stats_rollup.sql、17_heartbeat_hour.sql（16 必须先于 17）"
  else
    _AGG_ROWS="$(MYSQL_PWD="$_AGG_PW" mysql -h127.0.0.1 -uroot -D "${VERIFY_DB_NAME:-wms-new}" -N -B -e "
      SELECT CONCAT('质量日表 ', (SELECT COUNT(1) FROM agg_stats_quality_day),
                    ' 行 / 心跳小时表 ', (SELECT COUNT(1) FROM agg_heartbeat_hour),
                    ' 行 / 守卫配置 ', (SELECT COUNT(1) FROM sys_table_row_guard), ' 行');" 2>/dev/null || echo "计数失败")"
    check "统计聚合表" true "11 张表齐备（${_AGG_ROWS}）"
    # 行数为 0 只提示：首次部署必须手动跑 backfill，没跑之前为空是预期
    if [[ "$_AGG_ROWS" =~ 心跳小时表\ 0\ 行 ]]; then
      echo "  ${C_DIM}提示：心跳小时表为空 —— 首次部署请立即手动触发 backfill，"
      echo "        否则等 03:10 守卫裁剪 31 天前明细时，尚未聚合的那批历史会被永久删除${C_OFF}"
    fi
  fi
fi

# --- 4. 服务状态 -------------------------------------------------------------
echo
echo "${C_HEAD}[4] 服务状态${C_OFF}"

# 注意：不要用 `systemctl list-unit-files | grep -q ...` ——
# grep -q 命中后立即退出，systemctl 收到 SIGPIPE 而返回非 0，
# 配合 set -o pipefail 会把整条管道判为失败，导致明明装了服务却报"未安装"。
UNIT_COUNT="$(systemctl list-unit-files 2>/dev/null | grep -c "^${SERVICE_NAME}.service" || true)"
if [[ "${UNIT_COUNT:-0}" -gt 0 ]]; then
  check "systemd 服务" true "${SERVICE_NAME}.service"

  ACTIVE="$(systemctl is-active "$SERVICE_NAME" 2>/dev/null || echo inactive)"
  check "服务运行中" "$([[ "$ACTIVE" == "active" ]] && echo true || echo false)" "$ACTIVE"

  ENABLED="$(systemctl is-enabled "$SERVICE_NAME" 2>/dev/null || echo disabled)"
  check "开机自启" "$([[ "$ENABLED" == "enabled" ]] && echo true || echo false)" "$ENABLED"
else
  check "systemd 服务" false "未安装 ${SERVICE_NAME}.service"
fi

# --- 5. 端口监听 -------------------------------------------------------------
echo
echo "${C_HEAD}[5] 端口监听${C_OFF}"

if command -v ss >/dev/null 2>&1; then
  LISTEN="$(ss -tlnp 2>/dev/null | grep -c ":${PORT} ")"
elif command -v netstat >/dev/null 2>&1; then
  LISTEN="$(netstat -tlnp 2>/dev/null | grep -c ":${PORT} ")"
else
  LISTEN=0
fi
check "TCP ${PORT} 监听" "$([[ "$LISTEN" -gt 0 ]] && echo true || echo false)" "匹配 ${LISTEN} 条"

# --- 6. 功能自检 -------------------------------------------------------------
echo
echo "${C_HEAD}[6] 功能自检${C_OFF}"

code=$(http_code "${BASE_URL}/")
check "页面访问" "$([[ "$code" == "200" ]] && echo true || echo false)" "HTTP ${code}"

code=$(http_code "${BASE_URL}/system/config")
check "SPA 深链刷新" "$([[ "$code" == "200" ]] && echo true || echo false)" "HTTP ${code}"

LOGIN_RESP="$(curl -s --max-time 10 -X POST -H "Content-Type: application/json" \
  -d "{\"username\":\"${ADMIN_USER}\",\"password\":\"${ADMIN_PASSWORD}\"}" \
  "${BASE_URL}/api/auth/login" 2>/dev/null)"
TOKEN=""
if [[ "$LOGIN_RESP" == *'"code":200'* ]]; then
  check "登录接口" true "code:200（账号 ${ADMIN_USER}）"
  # 提取 token —— 后续的鉴权检查需要它
  TOKEN="$(printf '%s' "$LOGIN_RESP" | sed -n 's/.*"token"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')"
  [[ -z "$TOKEN" ]] && TOKEN="$(printf '%s' "$LOGIN_RESP" | grep -o '"token":"[^"]*"' | head -1 | cut -d'"' -f4)"
  [[ -n "$TOKEN" ]] && check "提取访问令牌" true "长度 ${#TOKEN}" \
                    || check "提取访问令牌" false "登录响应里没有 token 字段"
else
  check "登录接口" false "未返回 code:200 —— 若现场已改口令，请用 VERIFY_PASSWORD='实际口令' 重跑本脚本"
fi

# 鉴权有效性检查（2026-10-28 新增）
# 背景：JwtRequestFilter 曾解析 token、查用户、validateToken 全做，却**从不写入
# SecurityContext**，加上 SecurityConfig 的宽白名单，等于完全无鉴权。
# 这里用「不带 token 应 403 / 带 token 应 200」把鉴权是否真的生效验出来。
ANON_CODE=$(http_code "${BASE_URL}/api/stats/dashboard-overview")
if [[ -n "$TOKEN" ]]; then
  AUTH_CODE=$(http_code -H "Authorization: Bearer ${TOKEN}" "${BASE_URL}/api/stats/dashboard-overview")
  check "看板统计接口（带 token）" "$([[ "$AUTH_CODE" == "200" ]] && echo true || echo false)" "HTTP ${AUTH_CODE}"
  check "鉴权生效（匿名应被拒）" "$([[ "$ANON_CODE" == "403" || "$ANON_CODE" == "401" ]] && echo true || echo false)" \
        "匿名 HTTP ${ANON_CODE}（期望 401/403）"

  # 服务器监控接口（2026-11-02 新增）
  # 这个接口依赖 OSHI + JNA，是本项目唯一依赖 native 库的采集能力。
  # 若 java.io.tmpdir 不可写（JNA 无法解压 native 库），接口会返回
  # errorCode=OSHI_INIT_FAILED 而不是崩溃 —— 属于「可降级但需知晓」的状态，
  # 因此单独列一项检查，让现场一眼看出监控是否真的在跑。
  METRICS_CODE=$(http_code -H "Authorization: Bearer ${TOKEN}" "${BASE_URL}/api/v1/system/server/metrics")
  check "服务器监控接口" "$([[ "$METRICS_CODE" == "200" ]] && echo true || echo false)" \
        "HTTP ${METRICS_CODE}"
  if [[ "$METRICS_CODE" == "200" ]]; then
    METRICS_ERR=$(curl -s -m 10 -H "Authorization: Bearer ${TOKEN}" \
      "${BASE_URL}/api/v1/system/server/metrics" 2>/dev/null \
      | grep -oE '"errorCode":"[^"]*"' | head -1 | cut -d'"' -f4)
    check "服务器指标采集可用" "$([[ -z "$METRICS_ERR" || "$METRICS_ERR" == "null" ]] && echo true || echo false)" \
          "$([[ -z "$METRICS_ERR" || "$METRICS_ERR" == "null" ]] && echo "OSHI 采集正常" || echo "采集异常：${METRICS_ERR}")"
  fi

  # 页面页签配置（2026-12-11 新增）
  # 页签已从 Layout.vue 写死改为 sys_page_tab 表驱动，接口挂了前端会退化为
  # 内置默认页签（不至于白屏），但现场「隐藏某页签」的配置就失效了 ——
  # 所以要单独验一次：匿名拒绝 + 登录后能拿到页签。
  PT_ANON=$(http_code "${BASE_URL}/api/v1/system/page-tabs")
  check "页签配置接口（匿名应被拒）" "$([[ "$PT_ANON" == "403" || "$PT_ANON" == "401" ]] && echo true || echo false)" \
        "匿名 HTTP ${PT_ANON}（期望 401/403）"
  PT_JSON=$(curl -s -m 10 -H "Authorization: Bearer ${TOKEN}" \
    "${BASE_URL}/api/v1/system/page-tabs" 2>/dev/null)
  PT_COUNT=$(printf '%s' "$PT_JSON" | grep -o '"tabKey"' | wc -l | tr -d ' ')
  PT_CFG=$(printf '%s' "$PT_JSON" | grep -oE '"configured":(true|false)' | head -1 | cut -d':' -f2)
  check "页签配置下发" "$([[ "$PT_COUNT" -gt 0 ]] && echo true || echo false)" \
        "可见页签 ${PT_COUNT} 个，configured=${PT_CFG:-未知}"

  # 统计聚合运维接口（2026-12-11 新增）
  # 回补会整段 DELETE 重建聚合表、且逐月扫明细 —— 必须 ADMIN。
  # 匿名若能调用，等于把「清空并重建全部聚合表」开放给全网。
  SR_ANON=$(http_code "${BASE_URL}/api/v1/analytics/stats-rollup/backfill")
  check "统计聚合回补接口（匿名应被拒）" "$([[ "$SR_ANON" == "403" || "$SR_ANON" == "401" ]] && echo true || echo false)" \
        "匿名 HTTP ${SR_ANON}（期望 401/403）"
  SR_JSON=$(curl -s -m 10 -H "Authorization: Bearer ${TOKEN}" \
    "${BASE_URL}/api/v1/analytics/stats-rollup/status" 2>/dev/null)
  SR_WM=$(printf '%s' "$SR_JSON" | grep -oE '"heartbeatWatermark":"[^"]*"' | head -1 | cut -d'"' -f4)
  SR_EARLIEST=$(printf '%s' "$SR_JSON" | grep -oE '"heartbeatDetailEarliest":"[^"]*"' | head -1 | cut -d'"' -f4)
  check "统计聚合状态可读" "$([[ -n "$SR_WM" || "$SR_JSON" == *heartbeatWatermark* ]] && echo true || echo false)" \
        "心跳小时表水位=${SR_WM:-空（尚未回补）}，明细最早=${SR_EARLIEST:-未知}"
  if [[ -z "$SR_WM" || "$SR_WM" == "null" ]]; then
    echo "  ${C_DIM}提示：心跳小时表为空 —— 立即调用 POST /api/v1/analytics/stats-rollup/backfill 回补，"
    echo "        否则等 03:10 守卫裁剪 31 天前明细时，尚未聚合的那批历史会被永久删除${C_OFF}"
  fi

  # 统计对比页签与查询接口（2026-12-11 新增）
  # 页签行缺失 → 页面上根本没有入口，用户以为「功能没做」；
  # 接口不可用 → 点了页签白屏。两件事都要查。
  # ★ 2026-12-14 修正口径：报表中心上线后（21_report_center_tab.sql）**有意隐藏**
  #   line-analytics / daily-report / stats-compare 三个旧页签（is_visible=0），
  #   由 report-center 统一承载。而本检查读的是「可见页签」接口，隐藏行根本不会返回，
  #   原判据（stats-compare 必须可见）必然假红。改为：stats-compare 与 report-center
  #   有一即可——即「统计对比能力仍有入口」。
  SC_TAB=$(printf '%s' "$PT_JSON" | grep -c '"stats-compare"' || true)
  RC_TAB=$(printf '%s' "$PT_JSON" | grep -c '"report-center"' || true)
  check "统计对比页签已配置" "$([[ "${SC_TAB:-0}" -gt 0 || "${RC_TAB:-0}" -gt 0 ]] && echo true || echo false)" \
        "可见页签中 stats-compare=${SC_TAB:-0} / report-center=${RC_TAB:-0}（报表中心上线后旧页签有意隐藏，二者有其一即可）"
  SC_ANON=$(http_code "${BASE_URL}/api/v1/analytics/stats-compare/metadata")
  check "统计对比接口（匿名应被拒）" "$([[ "$SC_ANON" == "403" || "$SC_ANON" == "401" ]] && echo true || echo false)" \
        "匿名 HTTP ${SC_ANON}（期望 401/403）"
  SC_JSON=$(curl -s -m 20 -H "Authorization: Bearer ${TOKEN}" \
    "${BASE_URL}/api/v1/analytics/stats-compare/metadata" 2>/dev/null)
  SC_WM=$(printf '%s' "$SC_JSON" | grep -oE '"quality":"[0-9-]*"' | head -1 | cut -d'"' -f4)
  SC_TYPES=$(printf '%s' "$SC_JSON" | grep -o '"defectType"' | wc -l | tr -d ' ')
  check "统计对比元数据可读" "$([[ "$SC_JSON" == *'"factories"'* ]] && echo true || echo false)" \
        "质量水位=${SC_WM:-空}，范围内缺陷类型 ${SC_TYPES} 种"

  # 服务器授权（2026-11-12 新增）
  # 只断言「接口通 + 状态可解析」和「授权不是 INVALID」。
  # MISSING 视为通过：现场可能还没装授权，而默认策略 warn 本来就不阻断 ——
  # 这里若判红，会让每次自检都失败，把真正的问题淹掉。
  # INVALID / MACHINE_MISMATCH 才判红：那两种是「装了但不对」，必须当场处理。
  LIC_JSON=$(curl -s -m 10 -H "Authorization: Bearer ${TOKEN}" "${BASE_URL}/api/license" 2>/dev/null)
  LIC_STATUS=$(printf '%s' "$LIC_JSON" | grep -oE '"status":"[^"]*"' | head -1 | cut -d'"' -f4)
  LIC_MODE=$(printf '%s' "$LIC_JSON" | grep -oE '"expiredMode":"[^"]*"' | head -1 | cut -d'"' -f4)
  LIC_MC=$(printf '%s' "$LIC_JSON" | grep -oE '"machineCode":"[^"]*"' | head -1 | cut -d'"' -f4)
  check "授权接口" "$([[ -n "$LIC_STATUS" ]] && echo true || echo false)" \
        "status=${LIC_STATUS:-无响应}，模式=${LIC_MODE:-?}，机器码=${LIC_MC:-未采集}"

  case "$LIC_STATUS" in
    VALID|EXPIRING|DISABLED)
      check "授权可用性" true "status=${LIC_STATUS}" ;;
    MISSING)
      check "授权可用性" true "未安装授权（${LIC_MODE:-warn} 模式不阻断业务）" ;;
    *)
      check "授权可用性" false "status=${LIC_STATUS} —— 到「服务器授权」页看 message，或查 ${WORK_DIR}/data/license/" ;;
  esac

  # ---- LIC-10：交付模式专用断言（不影响常规 45 项口径） --------------------
  # 常规模式容忍 MISSING/TRIAL；交付验收必须拿到正式授权且状态 VALID。
  # 四项断言：① 状态 VALID ② 载荷关键字段齐全 ③ 机器码匹配 ④ 到期策略来源合规。
  DELIVERY_ASSERTIONS=()
  if [[ "$DELIVERY_MODE" == "true" ]]; then
    echo
    echo "  ${C_HEAD}授权交付自检（--delivery）：${C_OFF}"

    # ① 状态必须为 VALID（EXPIRING 仍可用但需续期，交付时同样不接受）
    if [[ "$LIC_STATUS" == "VALID" ]]; then
      check "交付·授权状态" true "status=VALID"
      DELIVERY_ASSERTIONS+=("status:true")
    else
      check "交付·授权状态" false "status=${LIC_STATUS:-无响应}（交付要求 VALID；MISSING/TRIAL/EXPIRING 均不接受）"
      DELIVERY_ASSERTIONS+=("status:false")
    fi

    # ② 载荷关键字段齐全：licenseId / customer / expireAt / maxCameras / machineCode
    LIC_ID=$(printf '%s' "$LIC_JSON" | grep -oE '"licenseId":"[^"]*"' | head -1 | cut -d'"' -f4)
    LIC_CUSTOMER=$(printf '%s' "$LIC_JSON" | grep -oE '"customer":"[^"]*"' | head -1 | cut -d'"' -f4)
    LIC_EXPIRE=$(printf '%s' "$LIC_JSON" | grep -oE '"expireAt":"[^"]*"' | head -1 | cut -d'"' -f4)
    LIC_MAXCAM=$(printf '%s' "$LIC_JSON" | grep -oE '"maxCameras":[0-9-]+' | head -1 | cut -d: -f2)
    if [[ -n "$LIC_ID" && -n "$LIC_CUSTOMER" && -n "$LIC_EXPIRE" && -n "$LIC_MAXCAM" && -n "$LIC_MC" ]]; then
      check "交付·载荷字段" true "id=${LIC_ID} 客户=${LIC_CUSTOMER} 到期=${LIC_EXPIRE} 相机上限=${LIC_MAXCAM}"
      DELIVERY_ASSERTIONS+=("payload:true")
    else
      check "交付·载荷字段" false "缺字段：id=${LIC_ID:-空} 客户=${LIC_CUSTOMER:-空} 到期=${LIC_EXPIRE:-空} 相机上限=${LIC_MAXCAM:-空} 机器码=${LIC_MC:-空}"
      DELIVERY_ASSERTIONS+=("payload:false")
    fi

    # ③ 机器码与本机一致：/api/license 的 machineCode 是「本机当前码」，不能自比自；
    #    真正的绑定码在 .lic 载荷里（base64url(json).base64url(hmac) 的单行文本）。
    #    这里直接读授权文件解出 payload.machineCode，再与本机码比对。
    #    "*" = 不绑定机器 —— 交付验收不接受（合同按机器码授权）。
    LIC_LOCAL_MC=$(curl -s -m 10 -H "Authorization: Bearer ${TOKEN}" \
      "${BASE_URL}/api/license/machine-code" 2>/dev/null \
      | grep -oE '"machineCode":"[^"]*"' | head -1 | cut -d'"' -f4)
    LIC_FILE=$(printf '%s' "$LIC_JSON" | grep -oE '"licenseFile":"[^"]*"' | head -1 | cut -d'"' -f4)
    LIC_BOUND_MC=""
    if [[ -n "$LIC_FILE" && -r "$LIC_FILE" ]]; then
      _lic_b64=$(head -1 "$LIC_FILE" 2>/dev/null | cut -d'.' -f1 | tr '_-' '/+' | tr -d '\r\n')
      case $(( ${#_lic_b64} % 4 )) in
        2) _lic_b64="${_lic_b64}==" ;;
        3) _lic_b64="${_lic_b64}=" ;;
      esac
      LIC_BOUND_MC=$(printf '%s' "$_lic_b64" | base64 -d 2>/dev/null \
        | grep -oE '"machineCode":"[^"]*"' | head -1 | cut -d'"' -f4)
    fi
    if [[ -n "$LIC_LOCAL_MC" && -n "$LIC_BOUND_MC" && "$LIC_BOUND_MC" != "*" && "$LIC_BOUND_MC" == "$LIC_LOCAL_MC" ]]; then
      check "交付·机器码匹配" true "授权绑定=${LIC_BOUND_MC} 本机=${LIC_LOCAL_MC}"
      DELIVERY_ASSERTIONS+=("machine:true")
    else
      check "交付·机器码匹配" false "授权绑定=${LIC_BOUND_MC:-读不到} 本机=${LIC_LOCAL_MC:-读不到} —— 绑定了别的机器/不绑定/授权文件不可读"
      DELIVERY_ASSERTIONS+=("machine:false")
    fi

    # ④ 到期策略来源：载荷 v2 的 expiredMode 优先于配置；交付需确认来源为 license，
    #    否则客户改服务器配置即可绕过合同约定的过期策略。TRIAL 态直接判失败。
    LIC_MODE_SRC=$(printf '%s' "$LIC_JSON" | grep -oE '"expiredModeSource":"[^"]*"' | head -1 | cut -d'"' -f4)
    LIC_TRIAL=$(printf '%s' "$LIC_JSON" | grep -oE '"trial":(true|false)' | head -1 | cut -d: -f2)
    if [[ "$LIC_TRIAL" == "false" && "$LIC_MODE_SRC" == "license" && -n "$LIC_MODE" ]]; then
      check "交付·过期策略来源" true "mode=${LIC_MODE} 来源=${LIC_MODE_SRC}（载荷 v2，客户改不了）"
      DELIVERY_ASSERTIONS+=("modeSource:true")
    else
      check "交付·过期策略来源" false "trial=${LIC_TRIAL:-?} mode=${LIC_MODE:-?} 来源=${LIC_MODE_SRC:-?} —— 非 v2 载荷或试用态不满足交付要求"
      DELIVERY_ASSERTIONS+=("modeSource:false")
    fi

    # 输出机器可消费的自检结果（不含密钥、不含完整机器码）
    LIC_SELFCHECK_DIR="${WORK_DIR}/data/license"
    LIC_SELFCHECK_FILE="${LIC_SELFCHECK_DIR}/licenseSelfCheck.json"
    mkdir -p "$LIC_SELFCHECK_DIR" 2>/dev/null || true
    DELIVERY_ALL_PASS=true
    for _a in "${DELIVERY_ASSERTIONS[@]}"; do
      [[ "${_a##*:}" == "true" ]] || DELIVERY_ALL_PASS=false
    done
    {
      printf '{\n'
      printf '  "checkedAt": "%s",\n' "$(date '+%Y-%m-%dT%H:%M:%S%z')"
      printf '  "mode": "delivery",\n'
      printf '  "status": "%s",\n' "${LIC_STATUS:-UNKNOWN}"
      printf '  "licenseId": "%s",\n' "${LIC_ID:-}"
      printf '  "customer": "%s",\n' "${LIC_CUSTOMER:-}"
      printf '  "expireAt": "%s",\n' "${LIC_EXPIRE:-}"
      printf '  "maxCameras": "%s",\n' "${LIC_MAXCAM:-}"
      printf '  "expiredMode": "%s",\n' "${LIC_MODE:-}"
      printf '  "expiredModeSource": "%s",\n' "${LIC_MODE_SRC:-}"
      printf '  "boundMachineMatched": %s,\n' "$([[ "${DELIVERY_ASSERTIONS[*]:-}" == *machine:true* ]] && echo true || echo false)"
      printf '  "assertions": {'
      _first=true
      for _a in "${DELIVERY_ASSERTIONS[@]}"; do
        [[ "$_first" == "true" ]] || printf ', '
        _first=false; _k="${_a%%:*}"; _v="${_a##*:}"
        printf '"%s": %s' "$_k" "$_v"
      done
      printf '},\n'
      printf '  "overall": "%s"\n' "$([[ "$DELIVERY_ALL_PASS" == "true" ]] && echo PASS || echo FAIL)"
      printf '}\n'
    } > "$LIC_SELFCHECK_FILE" 2>/dev/null || true
    echo "  ${C_DIM}自检结果：${LIC_SELFCHECK_FILE}${C_OFF}"
  fi
else
  check "看板统计接口（带 token）" false "未取到 token，无法验证"
fi

# 匿名不得访问管理端点（2026-10-31 新增）
# 背景：SecurityConfig 曾把整个 "/api/v1/**" 放进白名单，
# 而该前缀下不只有设备端点，还有系统设置、产品配置、缺陷类型、
# 映射、看板等管理端点 → 实测匿名 PUT 系统设置、匿名 POST 产品配置
# 都能改生产库。这里逐条确认它们已被挡下。
echo
echo "  匿名访问管理端点（期望全部 401/403）："
ANON_ADMIN_ALL_OK=true
for p in /api/v1/system/settings /api/v1/config/products /api/v1/config/defect-types \
         /api/v1/config/camera-defect-mappings /api/v1/analytics/metadata \
         /api/user /api/logs/operation /api/config-import/template \
         /api/v1/exceptions /api/v1/exceptions/summary /api/v1/upload-rate/window \
         /api/v1/alert-rules /api/v1/alert-rules/status; do
  c=$(http_code "${BASE_URL}${p}")
  if [[ "$c" == "403" || "$c" == "401" ]]; then
    printf "    \033[0;32m✓\033[0m %-42s HTTP %s\n" "${p}" "${c}"
  else
    printf "    \033[0;31m✗\033[0m %-42s HTTP %s（期望 401/403）\n" "${p}" "${c}"
    ANON_ADMIN_ALL_OK=false
  fi
done
check "匿名不得访问管理端点" "$ANON_ADMIN_ALL_OK" "13 个管理端点（含 2026-12-08 新增异常中心与告警规则）"

# 匿名不得执行写操作（2026-10-31 新增）
ANON_WRITE_CODE=$(http_code -X PUT -H "Content-Type: application/json" \
  -d '{"settings":[{"settingKey":"alert.cpuWarning","settingValue":"1"}]}' \
  "${BASE_URL}/api/v1/system/settings")
check "匿名不得写系统设置" "$([[ "$ANON_WRITE_CODE" == "403" || "$ANON_WRITE_CODE" == "401" ]] && echo true || echo false)" \
      "匿名 PUT HTTP ${ANON_WRITE_CODE}（期望 401/403）"

# 匿名不得把异常标记为已解决（2026-12-08 新增）
# 背景：2026-11-25 评审 H5 已经修过一次「任意登录用户都能抹掉运维故障证据」。
# 异常中心是新表新端点，必须同样确认写操作被挡下，否则等于重新开一个后门。
ANON_RESOLVE_CODE=$(http_code -X POST -H "Content-Type: application/json" \
  -d '{"comment":"verify-probe"}' \
  "${BASE_URL}/api/v1/exceptions/1/resolve")
check "匿名不得标记异常已解决" \
      "$([[ "$ANON_RESOLVE_CODE" == "403" || "$ANON_RESOLVE_CODE" == "401" ]] && echo true || echo false)" \
      "匿名 POST HTTP ${ANON_RESOLVE_CODE}（期望 401/403）"

# 匿名不得认领异常（2026-12-10 P1-8 认领三态新增）
ANON_ACK_CODE=$(http_code -X POST \
  "${BASE_URL}/api/v1/exceptions/1/acknowledge")
check "匿名不得认领异常" \
      "$([[ "$ANON_ACK_CODE" == "403" || "$ANON_ACK_CODE" == "401" ]] && echo true || echo false)" \
      "匿名 POST HTTP ${ANON_ACK_CODE}（期望 401/403）"

# 匿名不得写品牌（2026-12-11 品牌 CRUD 补齐）
# 品牌写端点原先是空壳 404，补齐后必须确认 ADMIN 规则真实生效，
# 否则等于新开一个「匿名可改主数据」的后门。
ANON_BRAND_CODE=$(http_code -X POST -H "Content-Type: application/json" \
  -d '{"brandName":"VERIFY_PROBE","brandCode":"VERIFY_PROBE"}' \
  "${BASE_URL}/api/dim-product-brand")
check "匿名不得写品牌" \
      "$([[ "$ANON_BRAND_CODE" == "403" || "$ANON_BRAND_CODE" == "401" ]] && echo true || echo false)" \
      "匿名 POST HTTP ${ANON_BRAND_CODE}（期望 401/403）"

# 匿名不得改告警规则（2026-12-08 规则入表新增）
# 规则能关掉告警：普通用户/匿名若能改阈值或静默窗口，等于把监控主权交出去。
ANON_RULE_CODE=$(http_code -X PUT -H "Content-Type: application/json" \
  -d '{"thresholdJson":{"timeoutMinutes":999}}' \
  "${BASE_URL}/api/v1/alert-rules/camera.heartbeat-timeout")
check "匿名不得修改告警规则" \
      "$([[ "$ANON_RULE_CODE" == "403" || "$ANON_RULE_CODE" == "401" ]] && echo true || echo false)" \
      "匿名 PUT HTTP ${ANON_RULE_CODE}（期望 401/403）"

# 匿名不得下载隔离样本（2026-12-08 新增）
# 隔离样本是设备端原始字节（可能含任意内容），必须 ADMIN 才能取。
ANON_SAMPLE_CODE=$(http_code "${BASE_URL}/api/v1/defect-images/quarantine/file?path=probe")
check "匿名不得下载隔离样本" \
      "$([[ "$ANON_SAMPLE_CODE" == "403" || "$ANON_SAMPLE_CODE" == "401" ]] && echo true || echo false)" \
      "匿名 GET HTTP ${ANON_SAMPLE_CODE}（期望 401/403）"

# --- 7. 冻结设备接口 ---------------------------------------------------------
echo
echo "${C_HEAD}[7] 设备上报接口${C_OFF}"

# ★ 2026-11-02 修正：相机编号与产品名原先**硬编码** CAM-001 / 产品A。
#   现场把「杭州工厂」配置删除后（只保留临平二期），
#   CAM-001 已不存在 → 批量上报恒返回 422 → 自检永远失败 1 项。
#   现在改为**从库里动态取一台真实存在的相机与产品**，换机器/换配置都不会失效。
# 口令读取见 3b 之前的 _read_db_pw()（3d 与本节共用，定义必须靠前）
db_query() {
  local pw; pw="$(_read_db_pw)"
  [[ -z "$pw" ]] && return 1
  MYSQL_PWD="$pw" mysql -h127.0.0.1 -uroot -D "${VERIFY_DB_NAME:-wms-new}" -N -e "$1" 2>/dev/null
}
# ★ 2026-11-23 决策 #5：自检写库不得污染真实相机。
#   优先找 camera_type='TEST' 的相机（不参与统计、由每小时清理任务兜底）；
#   没有 TEST 相机时**降级为只读探测**：只验证端点可达（4xx 也算端点存活），
#   绝不拿真实相机做心跳/上报 —— 此前会用 REAL 相机改写其 last_heartbeat_at/计数/product_name。
DEV_CAMERA_CODE="$(db_query "SELECT camera_code FROM dim_camera WHERE IFNULL(is_deleted,0)=0 AND UPPER(IFNULL(camera_type,''))='TEST' ORDER BY camera_id LIMIT 1;")"
DEV_PRODUCT_NAME="$(db_query "SELECT product_name FROM dim_product WHERE IFNULL(is_enabled,1)=1 ORDER BY product_id LIMIT 1;")"
WRITE_PROBE=true
if [[ -z "$DEV_CAMERA_CODE" ]]; then
  WRITE_PROBE=false
  # 只读探测仍需要一个 deviceId 让端点走到校验逻辑（不会写库）
  DEV_CAMERA_CODE="ZZTEST-VERIFY-PROBE"
  echo "  ${C_DIM}未找到 TEST 相机 → 上报链路降级为只读探测（不写库、不污染真实相机）${C_OFF}"
fi
[[ -z "$DEV_PRODUCT_NAME" ]] && DEV_PRODUCT_NAME="产品A"
echo "  自检使用相机: ${DEV_CAMERA_CODE}  产品: ${DEV_PRODUCT_NAME}  写库探测: ${WRITE_PROBE}"

if [[ "$WRITE_PROBE" == "true" ]]; then
  HB_CODE=$(http_code -X POST -H "Content-Type: application/json" \
    -H "X-Device-Id: ${DEV_CAMERA_CODE}" -H "Authorization: Bearer dev-token" \
    -d "{\"cameraName\":\"自检相机\",\"cameraCode\":\"${DEV_CAMERA_CODE}\",\"cameraStatus\":1}" \
    "${BASE_URL}/api/v1/camera/status/heartbeat")
  check "心跳上报" "$([[ "$HB_CODE" == "200" ]] && echo true || echo false)" "HTTP ${HB_CODE}（TEST 相机）"

  BU_CODE=$(http_code -X POST -H "Content-Type: application/json" \
    -H "X-Device-Id: ${DEV_CAMERA_CODE}" -H "X-Batch-Id: VERIFY-$(date +%s)" -H "Authorization: Bearer dev-token" \
    -d "{\"schemaVersion\":\"2.0\",\"batchId\":\"VERIFY\",\"cameraCode\":\"${DEV_CAMERA_CODE}\",\"productName\":\"${DEV_PRODUCT_NAME}\",\"reportTime\":\"2026-01-01 00:00:00\",\"counterMode\":\"INCREMENTAL\",\"timeRange\":{\"startTime\":\"2026-01-01 00:00:00\",\"endTime\":\"2026-01-01 00:30:00\"},\"summary\":{\"totalCount\":1,\"okCount\":1,\"ngCount\":0},\"defects\":[]}" \
    "${BASE_URL}/api/v1/camera/inspection/batch-upload")
  check "批量上报" "$([[ "$BU_CODE" == "200" ]] && echo true || echo false)" "HTTP ${BU_CODE}（TEST 相机）"

  # 未映射编码应返回 422 UNMAPPED
  UNMAPPED_CODE=$(http_code -X POST -H "Content-Type: application/json" \
    -H "X-Device-Id: ${DEV_CAMERA_CODE}" -H "X-Batch-Id: VERIFY-UNMAPPED-$(date +%s)" -H "Authorization: Bearer dev-token" \
    -d "{\"schemaVersion\":\"2.0\",\"batchId\":\"VERIFY-UNMAPPED\",\"cameraCode\":\"${DEV_CAMERA_CODE}\",\"productName\":\"${DEV_PRODUCT_NAME}\",\"reportTime\":\"2026-01-01 00:00:00\",\"counterMode\":\"INCREMENTAL\",\"timeRange\":{\"startTime\":\"2026-01-01 00:00:00\",\"endTime\":\"2026-01-01 00:30:00\"},\"summary\":{\"totalCount\":1,\"okCount\":0,\"ngCount\":1},\"defects\":[{\"sourceCode\":\"__NOT_MAPPED__\",\"count\":1}]}" \
    "${BASE_URL}/api/v1/camera/inspection/batch-upload")
  check "未映射编码拒绝" "$([[ "$UNMAPPED_CODE" == "422" ]] && echo true || echo false)" "HTTP ${UNMAPPED_CODE}（期望 422）"
else
  # 存活探测：用不存在的相机 code 打心跳，只要不是 000/404/5xx 就说明端点活着。
  # ★ 2026-12-14 修正判据：原只认 4xx，但**未建档设备返回 200 是设计行为**——
  #   "未建档设备 1h 3 次"告警正是「先收下数据再判定」，若这里要求 4xx，
  #   等于要求系统拒收未知设备，与告警设计直接矛盾，只会每次验收假红。
  PROBE_CODE=$(http_code -X POST -H "Content-Type: application/json" \
    -H "X-Device-Id: ${DEV_CAMERA_CODE}" -H "Authorization: Bearer dev-token" \
    -d '{"cameraStatus":1}' "${BASE_URL}/api/v1/camera/status/heartbeat")
  check "心跳端点可达（只读探测）" "$([[ "$PROBE_CODE" =~ ^(200|4[0-9][0-9])$ ]] && echo true || echo false)" \
        "HTTP ${PROBE_CODE}（200=未建档设备也收 / 4xx=被拒，均说明端点存活）"
  PROBE_BU=$(http_code -X POST -H "Content-Type: application/json" \
    -H "X-Device-Id: ${DEV_CAMERA_CODE}" -H "Authorization: Bearer dev-token" \
    -d '{}' "${BASE_URL}/api/v1/camera/inspection/batch-upload")
  check "上报端点可达（只读探测）" "$([[ "$PROBE_BU" =~ ^4[0-9][0-9]$ ]] && echo true || echo false)" \
        "HTTP ${PROBE_BU}（期望 4xx=端点存活且不写库）"
fi

# --- 7b. 告警二期 P1 数据面（2026-12-10）-------------------------------------
# 这三条都对应「应用自己建、自己写」的东西：建表靠 SQL/SchemaInitializer，写心跳靠任务入口。
# 它们**没有 HTTP 面可探**，只能查库 —— 但正是「任务静默停摆无人感知」的唯一证据。
# 背景：10_task_heartbeat.sql 10_task_heartbeat 表 + 11_event_ack.sql 认领字段 +
#   12_alert_rules_p1.sql 两条新规则，任一没上线都会让 P1 三项能力静默失效。
echo
echo "${C_HEAD}[7b] 告警二期 P1 数据面${C_OFF}"

# ① 心跳表有记录。刚重启时首轮调度可能还没跑（心跳最快的任务周期 1 分钟），
#    最多等 90 秒；等不到就是真没跑（@Scheduled 未生效 / 表建在别的库）。
HB_ROWS="$(db_query "SELECT COUNT(*) FROM sys_task_heartbeat;" || echo "")"
if [[ -z "$HB_ROWS" || "$HB_ROWS" == "0" ]]; then
  for _ in $(seq 1 18); do
    sleep 5
    HB_ROWS="$(db_query "SELECT COUNT(*) FROM sys_task_heartbeat;" || echo "0")"
    [[ -n "$HB_ROWS" && "$HB_ROWS" != "0" ]] && break
  done
fi
check "任务心跳已上报" "$([[ -n "$HB_ROWS" && "$HB_ROWS" != "0" ]] && echo true || echo false)" \
      "sys_task_heartbeat 行数=${HB_ROWS:-读取失败}（0=所有 @Scheduled 任务都没写心跳，失联巡检等于瞎的）"

# ② 1 分钟周期任务的心跳必须新鲜（10 分钟内），否则说明它自己先停摆了
HB_FRESH="$(db_query "SELECT COUNT(*) FROM sys_task_heartbeat WHERE task_key='device.heartbeat-watch' AND last_run_at >= DATE_SUB(NOW(), INTERVAL 10 MINUTE);" || echo "")"
check "相机心跳巡检心跳新鲜" "$([[ "$HB_FRESH" == "1" ]] && echo true || echo false)" \
      "device.heartbeat-watch 10 分钟内更新=${HB_FRESH:-读取失败}"

# ③ 认领字段（P1-8）：两列都在才算上线
ACK_COLS="$(db_query "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='sys_exception_event' AND column_name IN ('acknowledged_by','acknowledged_at');" || echo "")"
check "异常认领字段已建" "$([[ "$ACK_COLS" == "2" ]] && echo true || echo false)" \
      "sys_exception_event 的 acknowledged_* 列=${ACK_COLS:-读取失败}/2（缺列时认领按钮会 500）"

# ④ P1 三条规则齐全（规则缺行不报错，但规则页上看不到、改不动）
P1_RULES="$(db_query "SELECT COUNT(*) FROM sys_alert_rule WHERE rule_key IN ('system.task-stale','system.slow-query','business.test-camera-production');" || echo "")"
check "P1 告警规则齐全" "$([[ "$P1_RULES" == "3" ]] && echo true || echo false)" \
      "system.task-stale / system.slow-query / business.test-camera-production = ${P1_RULES:-读取失败}/3"

# ⑤ 异常事件唯一键（2026-12-11 告警解除失效修复）：必须是 uk_source_type(source_key,event_type)。
#   旧的三列键 uk_source_type_open 允许「一条未解决 + 一条已解决」并存，未解决行转已解决时
#   撞历史已解决行 → markRecovered 恒返回 0 → 告警永远解除不了（现场 P0，且失败完全静默）。
#   判红即表示 15_exception_event_uk.sql 未执行 —— 只发版不执行 SQL 问题会原样保留。
UK_NEW="$(db_query "SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='sys_exception_event' AND index_name='uk_source_type' AND non_unique=0;" || echo "")"
UK_OLD="$(db_query "SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='sys_exception_event' AND index_name='uk_source_type_open';" || echo "")"
check "异常事件唯一键已更新" "$([[ "$UK_NEW" == "1" && "$UK_OLD" == "0" ]] && echo true || echo false)" \
      "uk_source_type=${UK_NEW:-读取失败}（应 1），旧键 uk_source_type_open=${UK_OLD:-读取失败}（应 0）—— 旧键在则 15_exception_event_uk.sql 未执行，告警无法自动解除"

# --- 8. 图片超量快速拒绝 -----------------------------------------------------
OVER_CODE=$(http_code -X POST -H "X-Image-Count: 101" \
  -H "X-Device-Id: ${DEV_CAMERA_CODE}" -H "Authorization: Bearer dev-token" \
  "${BASE_URL}/api/v1/defect-images/upload")
check "图片超量拒绝" "$([[ "$OVER_CODE" == "413" ]] && echo true || echo false)" "HTTP ${OVER_CODE}"

# --- 9. 清理自检产生的测试数据 -------------------------------------------------
# ⚠️ 2026-10-31 服务器实测发现的问题：
#   上面第 7 节的两条设备端上报（VERIFY / VERIFY-UNMAPPED）**会真的写库**：
#     - fact_inspection_batch            写入一条批次记录
#     - fact_inspection_mapping_exception 写入一条 UNMAPPED 异常记录
#   这两张表**没有任何定时清理任务**（`sys_data_retention_policy` 表只是元数据，
#   代码从不读它），而自检是要人工/自动反复跑的 ——
#   实测跑一次自检，异常表就 +1 条，跑得越多污染越多。
#   这些假数据还会出现在「异常统计」里，让现场误以为设备真有映射问题。
#
#   现在自检结束后**立即清掉自己造的数据**（只按 batch_id 精确匹配，不误伤真实数据）。
echo
echo "${C_HEAD}[8] 清理自检数据${C_OFF}"

# 需要的口令来自 /etc/default/camera-detection（640 root）
MYSQL_PW="${MYSQL_PASSWORD:-}"
if [[ -z "$MYSQL_PW" && -r /etc/default/camera-detection ]]; then
  # shellcheck disable=SC1091
  MYSQL_PW="$(sed -n 's/^MYSQL_PASSWORD=["'\'']\{0,1\}\([^"'\'']*\)["'\'']\{0,1\}$/\1/p' \
    /etc/default/camera-detection | head -1)"
fi
DB_NAME="${VERIFY_DB_NAME:-wms-new}"

if [[ -z "$MYSQL_PW" ]] || ! command -v mysql >/dev/null 2>&1; then
  check "清理自检数据" false "缺少数据库口令或 mysql 客户端，无法清理"
elif ! MYSQL_PWD="$MYSQL_PW" mysql -h127.0.0.1 -uroot -D "$DB_NAME" -e "SELECT 1" >/dev/null 2>&1; then
  check "清理自检数据" false "数据库连接失败，无法清理"
else
  # 只删 batch_id 以 VERIFY 开头的记录 —— 真实设备的 batch_id 不会是这个前缀
  BEFORE_E=$(MYSQL_PWD="$MYSQL_PW" mysql -h127.0.0.1 -uroot -D "$DB_NAME" -N -e \
    "SELECT COUNT(*) FROM fact_inspection_mapping_exception WHERE batch_id LIKE 'VERIFY%'" 2>/dev/null || echo 0)
  BEFORE_B=$(MYSQL_PWD="$MYSQL_PW" mysql -h127.0.0.1 -uroot -D "$DB_NAME" -N -e \
    "SELECT COUNT(*) FROM fact_inspection_batch WHERE batch_id LIKE 'VERIFY%'" 2>/dev/null || echo 0)

  MYSQL_PWD="$MYSQL_PW" mysql -h127.0.0.1 -uroot -D "$DB_NAME" >/dev/null 2>&1 <<'SQL'
DELETE FROM fact_inspection_mapping_exception WHERE batch_id LIKE 'VERIFY%';
DELETE FROM fact_inspection_batch WHERE batch_id LIKE 'VERIFY%';
DELETE FROM fact_inspection_defect_count WHERE batch_id LIKE 'VERIFY%';
SQL

  AFTER_E=$(MYSQL_PWD="$MYSQL_PW" mysql -h127.0.0.1 -uroot -D "$DB_NAME" -N -e \
    "SELECT COUNT(*) FROM fact_inspection_mapping_exception WHERE batch_id LIKE 'VERIFY%'" 2>/dev/null || echo 0)
  AFTER_B=$(MYSQL_PWD="$MYSQL_PW" mysql -h127.0.0.1 -uroot -D "$DB_NAME" -N -e \
    "SELECT COUNT(*) FROM fact_inspection_batch WHERE batch_id LIKE 'VERIFY%'" 2>/dev/null || echo 0)
  # 2026-11-23 决策 #5：第 3 张表此前删了却不校验残留，补上
  AFTER_D=$(MYSQL_PWD="$MYSQL_PW" mysql -h127.0.0.1 -uroot -D "$DB_NAME" -N -e \
    "SELECT COUNT(*) FROM fact_inspection_defect_count WHERE batch_id LIKE 'VERIFY%'" 2>/dev/null || echo 0)

  if [[ "$AFTER_E" == "0" && "$AFTER_B" == "0" && "$AFTER_D" == "0" ]]; then
    check "清理自检数据" true "已清理 异常 ${BEFORE_E} / 批次 ${BEFORE_B} / 缺陷计数 ${AFTER_D} 条（写库探测=${WRITE_PROBE}，相机=${DEV_CAMERA_CODE}）"
  else
    check "清理自检数据" false "清理不彻底：剩余 异常 ${AFTER_E} / 批次 ${AFTER_B} / 缺陷计数 ${AFTER_D} 条"
  fi
fi

# --- 汇总 -------------------------------------------------------------------
echo
echo "${C_HEAD}=========================================${C_OFF}"
echo "  通过 ${PASS} 项，失败 ${FAIL} 项"
if [[ "$FAIL" -gt 0 ]]; then
  echo
  echo "  ${C_BAD}未通过项：${C_OFF}"
  for item in "${FAILED_ITEMS[@]}"; do echo "    - ${item}"; done
  echo
  echo "  ${C_DIM}排查：journalctl -u ${SERVICE_NAME} -n 100 --no-pager${C_OFF}"
  echo "  ${C_DIM}业务日志：${WORK_DIR}/logs/camera-detection-system.log${C_OFF}"
  echo "${C_HEAD}=========================================${C_OFF}"
  exit 1
fi
echo "  ${C_OK}全部自检通过${C_OFF}"
echo "${C_HEAD}=========================================${C_OFF}"
exit 0

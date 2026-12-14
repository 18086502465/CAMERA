#!/usr/bin/env bash
# ==============================================================================
# 产线缺陷在线AI检测系统 —— Linux 发布包构建脚本
#
# 在构建机上执行（可用 Windows + WSL/Git Bash，或 Linux）：
#   bash installer/linux/build-release.sh
#
# 产出：dist-release/linux/camera-detection-system-<版本>.tar.gz
#       解压后即为服务器上的安装源目录，直接 sudo ./install.sh 即可。
#
# 步骤：
#   ⓿ 清理历史残留 + 配置 key 对账
#   ① 前端构建        ② 前端产物并入后端静态目录
#   ③ 后端打包        ④ 契约测试
#   ⑤ 组装发布目录    ⑥ 复制建库脚本
#   ⑦ 复制 Linux 部署脚本与 systemd unit
#   ⑦b 合并离线依赖包（可选：installer/linux/offline/ 存在时并入，供 --offline 一键部署）
#   ⑧ 打包 tar.gz
#
# 在线 / 离线两种产物，同一脚本按 offline/ 是否存在自动判定：
#   - 无 offline/ → 普通全量包，deploy.sh 默认走 apt 在线装依赖；
#   - 有 offline/ → 离线全量包，deploy.sh --offline 只用包内 deb，全程不联网。
#   离线依赖由 fetch-offline-deps.sh 在联网 Ubuntu 22.04 上生成（不入库）。
# ==============================================================================
set -euo pipefail

VERSION="${VERSION:-1.0.0}"
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
FRONTEND_DIR="${ROOT_DIR}/frontend"
BACKEND_DIR="${ROOT_DIR}/fact-product"
LINUX_DIR="${ROOT_DIR}/installer/linux"
STAGE_DIR="${ROOT_DIR}/dist-release/linux/stage/camera-detection-system"
OUT_DIR="${ROOT_DIR}/dist-release/linux"

log() { printf '\033[1;36m[build]\033[0m %s\n' "$*"; }
ok()  { printf '\033[1;32m  ✓\033[0m %s\n' "$*"; }
die() { printf '\033[1;31m错误：\033[0m %s\n' "$*" >&2; exit 1; }

cd "$ROOT_DIR"

# --- ⓿a 发版 JDK 固定校验 -----------------------------------------------------
# ★ 2026-12-10 实测：本构建机默认 java/javac 是 17，而这里调 `mvn` 时不带 JAVA_HOME，
# 于是产物被 javac 17 -target 8 编译 —— 字节码 major 同为 52、能正常运行，但常量池顺序
# 与 javac 8 完全不同，**每个 .class 的 CRC 都会变**。后果有两层：
#   1) 「增量部署前逐条 CRC 比对」这条铁律直接失效（12-10 实测 407 个 classes 报 317 个 DIFF，
#      实际只改了 20 来个，差异无法判读）；
#   2) 一次把全站 classes 换成另一套编译器的产物，爆炸半径远超预期。
# CI 用 JDK 8、现场跑 JDK 8，发版也必须用 JDK 8 —— 这里硬拦，确需例外时显式放行。
JAVA_VER="$(mvn -v 2>/dev/null | sed -n 's/.*Java version: \([^,]*\).*/\1/p' | head -1)"
case "$JAVA_VER" in
  1.8*|8*) ok "构建 JDK：${JAVA_VER}" ;;
  *)
    if [[ "${BUILD_ALLOW_JDK9:-0}" == "1" ]]; then
      log "⚠ Maven 使用的 Java 为 ${JAVA_VER:-未知}（非 1.8），已按 BUILD_ALLOW_JDK9=1 放行 —— 产物无法与现场 jar 做 CRC 比对"
    else
      die "Maven 当前使用 Java ${JAVA_VER:-未知}，发版必须用 JDK 8。
  原因：javac 9+ 即便 -target 8 也会重排常量池，导致每个 class 的 CRC 都变，
        「增量部署前全量 classes 比对」失效，且一次换掉全站字节码。
  解决：JAVA_HOME='/c/Program Files/Java/jdk1.8.0_333' bash installer/linux/build-release.sh $*
  确需用高版本 JDK 构建时，显式加 BUILD_ALLOW_JDK9=1。"
    fi
    ;;
esac

# --- ⓿ 构建前清扫 -------------------------------------------------------------
# 这些目录/文件全是**中断遗留**，不清会持续吃磁盘（2026-11-12 实测累计 183MB），
# 更要命的是排障时会被当成疑点 —— 曾把 parts/ 的 base64 分片误判成"包损坏"。
log "⓿ 清理历史构建残留"
rm -rf "${OUT_DIR}/parts"
if [[ -d "${OUT_DIR}/update" ]]; then
  # 只清 7 天前的：当天刚出的包可能还要上传/回滚
  find "${OUT_DIR}/update" -maxdepth 1 -type f -name 'update-*.zip' -mtime +7 -delete 2>/dev/null || true
fi
# vite dev 启动残留（.gitignore 已排除，但会堆在 frontend/ 根目录）
find "$FRONTEND_DIR" -maxdepth 1 -type f -name 'vite.config.js.timestamp-*.mjs' -delete 2>/dev/null || true
# 手工腾 dist 时产生的备份目录，有了「清空 dist/assets」机制后不再需要
rm -rf "${FRONTEND_DIR}"/dist.bak-* "${FRONTEND_DIR}"/dist.old.* 2>/dev/null || true
# build-release.sh 的静态资源暂存目录（第 138 行 mktemp -d "${OUT_DIR}/.static-tmp.XXXXXX"）：
# 构建中断会遗留 ≈30MB/次，2026-11-22 实测 4 个共 108MB。保留最近 1 份便于排障，其余删除。
find "${OUT_DIR}" -maxdepth 1 -type d -name '.static-tmp.*' -printf '%T@ %p\n' 2>/dev/null \
  | sort -rn | tail -n +2 | cut -d' ' -f2- \
  | while IFS= read -r _tmpdir; do
      [[ -n "$_tmpdir" ]] && rm -rf "$_tmpdir"
    done || true
ok "残留已清（update 包保留 7 天内，static 暂存保留 1 份）"

# 全量包：VERSION 固定时同名覆盖，天然只有 1 份；但用 VERSION=x.y.z 构建多个版本
# 就会累积（每份 55MB）。只留最近 2 份 —— 与 deploy_jar.sh 的 JAR_BACKUP_KEEP=3
# 同一思路：本地产物随时可重造，留在构建机上只占磁盘。
if [[ -d "$OUT_DIR" ]]; then
  _OLD_TARBALLS="$(ls -1t "${OUT_DIR}"/camera-detection-system-*.tar.gz 2>/dev/null | tail -n +3 || true)"
  if [[ -n "$_OLD_TARBALLS" ]]; then
    printf '%s\n' "$_OLD_TARBALLS" | while IFS= read -r _f; do
      [[ -n "$_f" ]] && rm -f "$_f"
    done
    ok "旧全量包已清（保留最近 2 份）"
  fi
fi

# --- ⓿b 配置 key 对账 ---------------------------------------------------------
# 两份 application.yml 必须认识同一套 key（Spring 外部配置按 key 合并，不是整文件替换）。
# 只比 key 路径不比 value —— 值不同是有意的（本机 localhost/200 连接池 vs 现场 127.0.0.1/100）。
# 新增配置项漏改一边 → 现场改了不生效，且两边都不报错，只有这个守卫能拦。
log "⓿b 配置 key 对账"
python3 "${LINUX_DIR}/scripts/check_config_parity.py" || die "两份 application.yml 的 key 结构不一致，见上方差异"
ok "配置 key 结构一致"

# --- ① 前端构建 -------------------------------------------------------------
log "① 前端构建"
cd "$FRONTEND_DIR"
# ★ 只用 npm ci，不用 npm install：CI 用 npm ci，构建机若装出不同的依赖树，
#   就是「本机能构建、CI 能过、但产物不一致」。代价是必须先有 package-lock.json（本项目有）。
#   首次拉仓库没有 node_modules 时才装；已有则不重装，避免每次构建都全量重下。
[[ -d node_modules ]] || npm ci
# ★ 必须先清空 dist/assets —— vite build **不清空**输出目录，
#   会把上一次的 chunk 一起留在 dist 里。后果有两个：
#     1) 打进 JAR 的产物里混着陈旧 chunk（JAR 体积虚增、来源不明）
#     2) 「当前入口是哪个」无法判定 —— dist 里有多个 index-*.js，
#        版本识别会出错，历史 chunk 保留机制形同虚设。
rm -rf "${FRONTEND_DIR}/dist/assets"
mkdir -p "${FRONTEND_DIR}/dist/assets"
npm run build
ok "前端产物：frontend/dist"
NEW_ENTRY=$(grep -oE 'assets/index-[A-Za-z0-9_-]+\.js' "${FRONTEND_DIR}/dist/index.html" 2>/dev/null | head -1 | sed -E 's#assets/index-([A-Za-z0-9_-]+)\.js#\1#')
ok "本次构建的入口版本：${NEW_ENTRY:-未知}"

# --- ② 前端产物并入后端 ------------------------------------------------------
log "② 同步前端产物到后端 static 目录"
# ★ 发版唯一入口（2026-11-23 决策 #2）：本处是唯一带「保留 3 版历史 chunk + .versions
#   版本账本」的完整同步，正式发版只走 build-release.sh。另两套各有专职、不可替代：
#   · frontend/scripts/sync-static.mjs      —— npm run build 的 postbuild，仅空目录首填
#   · docs/scripts/sync_static_keep_legacy.py —— 人工按需同步，只补不删
#   三者策略互不相同，禁止相互替换（曾评估收敛为一套，判定为错误方向）。
# 这两份是同一份 Vite 产物的两份拷贝，必须一致，否则 JAR 里的页面会与 dist 不符
#
# ★ 2026-11-04：保留**上一版**的静态资源（与新版本共存于同一目录）
#   原因（现场故障复现）：Vite 产物的 chunk 文件名带内容哈希，
#   每次构建**全部改名**。用户浏览器里开着部署前打开的页面时，
#   它的路由懒加载仍指向旧 chunk 名（如 ImagesView-3Im0_kdo.js），
#   而新构建已把旧文件替换掉 → 404 →
#     "Failed to fetch dynamically imported module" →
#   vue-router 导航 Promise 被 reject → **点击完全没反应**（URL 不变、无后端请求）。
#
#   解法：把历史 chunk 保留在 static/assets/ 下（文件名带哈希，不会与新版本冲突），
#   旧页面便仍能命中旧 chunk —— 现场不必强制刷新页面。
#   代价：JAR 体积增加（每版约 +1.5MB），保留版数由 KEEP_STATIC_VERSIONS 控制（默认 3）。
#
#   实现：先把旧 assets 移到临时目录 → 写入新 assets → 再把旧的**平铺**拷回，
#   并用一个 .versions 清单记录每个 chunk 属于哪一版，便于按版清理。
KEEP_STATIC_VERSIONS="${KEEP_STATIC_VERSIONS:-3}"
STATIC_DIR="${BACKEND_DIR}/src/main/resources/static"
STATIC_ASSETS="${STATIC_DIR}/assets"

OLD_ASSETS_TMP=""
if [[ -d "${STATIC_ASSETS}" ]]; then
  # ★ 上一版的入口 chunk 名：
  #   static/assets 是**上一轮**同步进来的产物，其 index.html 指向的入口就是上一版入口。
  #   取它，而不是扫描 assets 里任意一个 index-*.js ——
  #   因为 static/assets 里可能并存多个历史版本的入口文件。
  PREV_ENTRY_NAME=$(grep -oE 'assets/index-[A-Za-z0-9_-]+\.js' "${STATIC_DIR}/index.html" 2>/dev/null | head -1 | sed -E 's#assets/index-([A-Za-z0-9_-]+)\.js#\1#')
  # 若 index.html 指向的入口不在 static 里（首次构建 / 已被覆盖），
  # 退而求其次：取 assets 里与本次入口**不同**的那个 index-*.js
  if [[ -z "$PREV_ENTRY_NAME" || ! -f "${STATIC_ASSETS}/index-${PREV_ENTRY_NAME}.js" ]]; then
    PREV_ENTRY_NAME=""
    while IFS= read -r cand; do
      h=$(basename "$cand" | sed -E 's#index-([A-Za-z0-9_-]+)\.js#\1#')
      if [[ "$h" != "$NEW_ENTRY" ]]; then PREV_ENTRY_NAME="$h"; break; fi
    done < <(find "${STATIC_ASSETS}" -maxdepth 1 -type f -name 'index-*.js' 2>/dev/null | sort)
  fi
  OLD_ENTRY="$PREV_ENTRY_NAME"
  if [[ -n "$OLD_ENTRY" ]]; then
    # ★ 暂存目录必须落在**仓库所在卷**，不能用裸 `mktemp -d`。
    #   原因（2026-11-13 实测，构建直接中断）：Windows + Git Bash 下
    #   `mktemp -d` 返回 `C:\Users\...\Temp/tmp.XXXX`（带盘符、混合分隔符），
    #   脚本末尾 `rm -rf` 它时会被删除守卫判为
    #   `SAFE_DELETE_INVALID_PATH: embedded drive prefix is not allowed`，
    #   set -e 直接把构建停在「②之后」，全量包根本没有产生 ——
    #   而外层若套了 `| tail`，退出码还会被管道吃掉，看起来像成功。
    #   放到 OUT_DIR 下则是 `/d/.../` 形式的纯 POSIX 路径，且同卷 cp/mv 更快。
    OLD_ASSETS_TMP="$(mktemp -d "${OUT_DIR}/.static-tmp.XXXXXX")"
    cp -r "${STATIC_ASSETS}/." "$OLD_ASSETS_TMP/" 2>/dev/null || true
    ok "已暂存上一版静态资源（版本 ${OLD_ENTRY}）"
  else
    ok "无可保留的上一版静态资源（首次构建）"
  fi
fi

rm -rf "${STATIC_ASSETS}"
mkdir -p "${STATIC_ASSETS}"
cp -r "${FRONTEND_DIR}/dist/assets/." "${STATIC_ASSETS}/"
cp "${FRONTEND_DIR}/dist/index.html" "${STATIC_DIR}/index.html"
if [[ -n "$OLD_ASSETS_TMP" && -d "$OLD_ASSETS_TMP" ]]; then
  # 先读入已有清单
  declare -A STATIC_VERSIONS=()
  # ★ 2026-11-12 修复（两个连着的 bug，导致历史 chunk 只进不出）：
  #   ① 原来从 ${STATIC_ASSETS}/.versions 读 —— 但该目录在 96 行刚被 rm -rf
  #      并用本次 dist 产物覆盖，而 vite 不生成 .versions，所以这里**永远读到空**，
  #      所有历史文件又被重新标成「上一版入口 hash」。实测 .versions 453 行里
  #      404 行同标一个版本、版本号只有 2 个，static/assets 已 34MB（index-*.js 28MB）。
  #      真实清单在 $OLD_ASSETS_TMP（上一版的完整快照）。
  #   ② 清单里的 "current" 标记不降级：上一轮的 current 到本轮就是「上一版」，
  #      不换掉的话这批文件永远带 current 标记，淘汰逻辑永远删不到它们。
  VERSIONS_SRC="${OLD_ASSETS_TMP}/.versions"
  [[ -f "$VERSIONS_SRC" ]] || VERSIONS_SRC="${STATIC_ASSETS}/.versions"
  if [[ -f "$VERSIONS_SRC" ]]; then
    while IFS='=' read -r fname ver; do
      [[ -n "$fname" && -n "$ver" ]] || continue
      if [[ "$ver" == "current" ]]; then
        ver="${OLD_ENTRY:-00000000}"
      fi
      STATIC_VERSIONS["$fname"]="$ver"
    done < "$VERSIONS_SRC"
    ok "已载入历史版本清单（${#STATIC_VERSIONS[@]} 条）"
  fi
  # 历史文件：文件名 → 版本
  # ⚠️ 顺序很关键：必须**先**标当前版本（只针对本次 dist 的文件），
  #    **再**标历史版本。否则历史文件会被后面的"标 current"覆盖成 current，
  #    导致版本统计恒为 0、淘汰逻辑失效。
  # 新版本文件（只取本次构建产物 dist 里的）
  while IFS= read -r f; do
    b=$(basename "$f")
    STATIC_VERSIONS["$b"]="current"
  done < <(find "${FRONTEND_DIR}/dist/assets" -maxdepth 1 -type f \( -name '*.js' -o -name '*.css' \) 2>/dev/null)

  # 历史文件：文件名 → 版本（不覆盖已是 current 的）
  while IFS= read -r f; do
    b=$(basename "$f")
    case "$b" in .versions) continue ;; esac
    [[ -f "${FRONTEND_DIR}/dist/assets/$b" ]] && continue   # 本次产物里已有同名（哈希相同）
    # ★ 2026-11-12 修复：原实现还有一行 `[[ -n "${STATIC_VERSIONS[$b]:-}" ]] && continue`
    #   —— 语义是「清单里已有就跳过」。在读 STATIC_ASSETS 的旧实现下它是对的（文件确实已存在），
    #   但改成从 $OLD_ASSETS_TMP 读清单后就成了 bug：文件还在快照里、没拷进新目录，
    #   却因「清单里有记录」被跳过 → 物理只剩本次产物，而 .versions 仍列着 482 条幻影记录。
    #   正确语义：**拷不拷由「本次 dist 是否已有同名」决定，标记保不保留由清单决定**。
    install -m 0644 "$f" "${STATIC_ASSETS}/$b" 2>/dev/null || true
    if [[ -z "${STATIC_VERSIONS[$b]:-}" ]]; then
      STATIC_VERSIONS["$b"]="${OLD_ENTRY}"
    fi
  done < <(find "$OLD_ASSETS_TMP" -maxdepth 1 -type f \( -name '*.js' -o -name '*.css' \) 2>/dev/null)

  # 按版本保留最近 N 版（current 永远保留）
  if [[ "${#STATIC_VERSIONS[@]}" -gt 0 ]]; then
    mapfile -t ALL_VERSIONS < <(printf '%s\n' "${STATIC_VERSIONS[@]}" | sort -u)
    # 找出需要淘汰的版本（从旧到新）
    mapfile -t HIST_VERSIONS < <(printf '%s\n' "${ALL_VERSIONS[@]}" | grep -v '^current$' | sort -u)
    if [[ "${#HIST_VERSIONS[@]}" -gt "$KEEP_STATIC_VERSIONS" ]]; then
      DROP_VERSIONS=("${HIST_VERSIONS[@]:0:$(( ${#HIST_VERSIONS[@]} - KEEP_STATIC_VERSIONS ))}")
      for v in "${DROP_VERSIONS[@]}"; do
        for fname in "${!STATIC_VERSIONS[@]}"; do
          if [[ "${STATIC_VERSIONS[$fname]}" == "$v" ]]; then
            rm -f "${STATIC_ASSETS}/${fname}"
            unset "STATIC_VERSIONS[$fname]"
          fi
        done
        ok "清理过旧静态版本: ${v}"
      done
    fi
    # 写清单
    : > "${STATIC_ASSETS}/.versions"
    for fname in "${!STATIC_VERSIONS[@]}"; do
      echo "${fname}=${STATIC_VERSIONS[$fname]}" >> "${STATIC_ASSETS}/.versions"
    done
    # 打印淘汰后的真实保留数（原来打印的是淘汰前的 HIST_VERSIONS，会偏大）
    mapfile -t HIST_AFTER < <(printf '%s\n' "${STATIC_VERSIONS[@]}" | grep -v '^current$' | sort -u)
    ok "静态资源历史版本保留数: ${#HIST_AFTER[@]}（上限 ${KEEP_STATIC_VERSIONS}），共 ${#STATIC_VERSIONS[@]} 个文件"
  fi
  rm -rf "$OLD_ASSETS_TMP"
fi

ok "已同步到 fact-product/src/main/resources/static"

# --- ③ 后端打包 -------------------------------------------------------------
log "③ 后端打包"
cd "$BACKEND_DIR"
mvn -q -DskipTests clean package
JAR="${BACKEND_DIR}/target/time-bucket-demo.jar"
[[ -f "$JAR" ]] || die "未产出 JAR：$JAR"
ok "JAR：${JAR}"

# --- ④ 契约测试 -------------------------------------------------------------
log "④ 运行测试"
mvn -q test
ok "测试通过"

# --- ④b 轻量更新包（--update-only）：只产出 classes 增量，跳过 ⑤⑥⑦⑧ ---------
#   日常"只改了后端/前端代码"的发版用这个：update-<时间戳>.zip（~2-5MB），
#   服务器端 deploy_jar.sh <update.zip> 与现有 fat jar 合成，依赖指纹不一致自动拒绝。
#   首次安装 / 依赖变更 / 发正式包时仍走全量（不带本参数）。
if [[ "${1:-}" == "--update-only" ]]; then
  log "④b 生成轻量更新包（--update-only）"
  TOOL="${LINUX_DIR}/scripts/jar_manifest.py"
  [[ -f "$TOOL" ]] || die "缺少工具 $TOOL"
  mkdir -p "${OUT_DIR}/update"
  python3 "$TOOL" make-update "$JAR" "${OUT_DIR}/update"
  ok "轻量更新包已生成 → ${OUT_DIR}/update/"
  echo ""
  echo "  升级方式："
  echo "    scp ${OUT_DIR}/update/update-*.zip lims@<服务器>:/tmp/"
  echo "    SUDO_PASSWORD='<sudo口令>' bash deploy_jar.sh /tmp/update-*.zip"
  exit 0
fi

# --- ⑤⑥⑦ 组装发布目录 -------------------------------------------------------
log "⑤ 组装发布目录"
rm -rf "$STAGE_DIR"
mkdir -p "${STAGE_DIR}/app" "${STAGE_DIR}/config" "${STAGE_DIR}/sql" \
         "${STAGE_DIR}/scripts" "${STAGE_DIR}/systemd" "${STAGE_DIR}/docs"

install -m 0644 "$JAR" "${STAGE_DIR}/app/"

# 版本标识：现场 `service.sh version` 读取 ${APP_DIR}/VERSION（APP_DIR=/main/app/dist/app）。
# 没有这个文件时现场只能靠 jar 时间戳猜版本，回答不了"这台机器装的是哪个 commit"，
# 出问题定位时第一步就卡住。构建时一次性写死，运维无需维护。
GIT_COMMIT="$(git -C "${ROOT_DIR}" rev-parse --short HEAD 2>/dev/null || echo unknown)"
GIT_BRANCH="$(git -C "${ROOT_DIR}" rev-parse --abbrev-ref HEAD 2>/dev/null || echo unknown)"
BUILD_TIME="$(date '+%Y-%m-%d %H:%M:%S %z')"
JAR_SHA="$(sha256sum "$JAR" | awk '{print $1}')"
cat > "${STAGE_DIR}/app/VERSION" <<EOF
版本号    : ${VERSION}
包类型    : 全量包（system）
构建时间  : ${BUILD_TIME}
Git 分支  : ${GIT_BRANCH}
Git 提交  : ${GIT_COMMIT}
JAR 文件  : $(basename "$JAR")
JAR SHA256: ${JAR_SHA}
EOF
ok "已写入 app/VERSION（${VERSION} / ${GIT_COMMIT}）"

# 外部配置模板：装到服务器后按现场参数修改
install -m 0644 "${ROOT_DIR}/installer/templates/application.yml" "${STAGE_DIR}/config/"
# 离线部署口令模板：交付人员复制为 offline.env 并填真实口令后，deploy.sh 会自动读取。
# 只发 .example（占位符），真实口令文件 offline.env 被 .gitignore 排除且不进包。
install -m 0644 "${ROOT_DIR}/installer/templates/offline.env.example" "${STAGE_DIR}/config/"

# 建库脚本：01→21 全部纳入 init-database.sh 的全新库顺序导入段（每段幂等）。
# 01→02 建表；03→05 设置/列/相机类型；06 索引；07 日报；08→12 异常告警中心；
# 13/19 性能索引；14→15 页签/异常唯一键；16→17 统计预聚合；18/21 页签；20 报表中心。
# 历史上这里只校验「≥4」，文档出现 4/5/7/21 多种口径；2026-12-14 扩为 01→21 全量。
REQUIRED_SQL=(
  01_init_schema_nodb.sql
  02_final_schema_p0.sql
  03_system_settings.sql
  04_align_entity_columns.sql
  05_camera_type_migration.sql
  06_index_tuning.sql
  07_daily_report.sql
  # 2026-12-08 异常告警中心：sys_exception_event + defect_image_upload_log。
  # 幂等 CREATE TABLE IF NOT EXISTS，可安全重复执行；08 亦纳入全新库 01→21 序列。
  08_exception_event.sql
  # 2026-12-08 P0 告警：sys_alert_rule + is_silenced 列 + 初始化规则（幂等）。
  09_alert_rules.sql
  # 2026-12-10 P1-2：定时任务心跳表 + TASK_STALE 规则（幂等）。
  10_task_heartbeat.sql
  # 2026-12-10 P1-8：异常事件认领字段 acknowledged_by/at（幂等动态 ALTER）。
  11_event_ack.sql
  # 2026-12-10 P1：慢查询巡检 / TEST 相机混入产线两条规则登记（幂等）。
  12_alert_rules_p1.sql
  # 2026-12-10 性能 P1：缺陷图片列表排序覆盖索引 (create_time,upload_time,image_id)（幂等）。
  13_perf_index.sql
  # 2026-12-11 页面页签配置化：sys_page_tab 建表 + 7 个内置页签（幂等）。
  14_page_tab.sql
  # 2026-12-11 告警解除失效修复：合并重复行 + 唯一键改 (source_key,event_type)（幂等）。
  # ★ 会 DELETE 重复行，部署时必须先备份 sys_exception_event，详见脚本头部注释。
  15_exception_event_uk.sql
  # 2026-12-11 统计对比预聚合：agg_stats_* 八张表 + sys_table_row_guard 行数红线
  # 守卫配置 + stats_rollup_job 任务表（纯建表与配置，无 DELETE/DROP，幂等）。
  16_stats_rollup.sql
  # 2026-12-11 心跳小时聚合：agg_heartbeat_hour + 守卫配置一行（纯建表与配置，幂等）。
  # ★ 必须排在 16 之后：它往 sys_table_row_guard 插配置行，而该表由 16 建。
  17_heartbeat_hour.sql
  # 2026-12-11 统计对比页签：sys_page_tab 插入 stats-compare（sort=45，默认展示，幂等）。
  # ★ 必须排在 14 之后：表由 14 号建。
  18_stats_compare_tab.sql
  # 2026-12-12 查询效率：相机汇总 / 图片明细窗口 / 心跳水位三组覆盖索引（幂等）。
  19_perf_index_2.sql
  # 2026-12-12 报表中心入库：4 张表（日报/月报快照、产线差异阈值配置、锁版审计）
  # + 已锁快照不可变触发器（BEFORE UPDATE）。幂等；含 DROP TRIGGER IF EXISTS，可重复执行。
  20_report_center.sql
  # 2026-12-12 报表中心页签：新增 report-center，隐藏 line-analytics/daily-report/
  # stats-compare 三个旧页签（is_visible=0，不删行）。幂等；必须排在 14 之后。
  21_report_center_tab.sql
)
log "⑥ 复制建库脚本"
install -m 0644 "${BACKEND_DIR}/src/main/resources/sql/deploy/"*.sql "${STAGE_DIR}/sql/"
for _sql in "${REQUIRED_SQL[@]}"; do
  [[ -f "${STAGE_DIR}/sql/${_sql}" ]] || die "建库脚本缺少 ${_sql}（应为 ${#REQUIRED_SQL[@]} 份，01→21 全量建库序列）"
done
SQL_COUNT=$(find "${STAGE_DIR}/sql" -name "*.sql" | wc -l | tr -d ' ')
[[ "$SQL_COUNT" -eq "${#REQUIRED_SQL[@]}" ]] || die "建库脚本应为 ${#REQUIRED_SQL[@]} 个，实际 ${SQL_COUNT} 个"
ok "建库脚本 ${SQL_COUNT} 个（01→21 全量建库序列）"

log "⑦ 复制 Linux 部署脚本与 systemd unit"
install -m 0755 "${LINUX_DIR}/scripts/"*.sh "${STAGE_DIR}/scripts/"
# fetch-offline-deps.sh 在 installer/linux/ 根（非 scripts/），随包下发便于现场在
# 有外网的机器上重新生成离线依赖；它是运维工具，不含签发密钥，不属于 LIC-08 排除范围。
if [[ -f "${LINUX_DIR}/fetch-offline-deps.sh" ]]; then
  install -m 0755 "${LINUX_DIR}/fetch-offline-deps.sh" "${STAGE_DIR}/scripts/"
fi
# *.py 也要进包：deploy_jar.sh 的 **增量模式**（*.zip）靠同目录的 jar_manifest.py
# 合成 classes 段，只复制 *.sh 会让服务器上报「缺少合成工具」→ 增量部署直接不可用。
if compgen -G "${LINUX_DIR}/scripts/*.py" > /dev/null; then
  install -m 0755 "${LINUX_DIR}/scripts/"*.py "${STAGE_DIR}/scripts/"
fi
# ★ 交付包只保留「现场运行 + 现场运维」必需的脚本。以下类别不下发：
#   (1) 一次性历史迁移 / 数据修复：现场早已执行完毕，新机用不到，留着只会让运维困惑；
#   (2) 构建期守卫：依赖源码树或构建机输入，服务器上没有输入源，跑了只会报错。
#   注意 migrate-to-main-app.sh **保留**——老布局机器升级时 deploy.sh 会提示执行它。
rm -f "${STAGE_DIR}/scripts/prune_legacy_chunks.py" \
      "${STAGE_DIR}/scripts/recover_legacy_chunks.py" \
      "${STAGE_DIR}/scripts/cleanup-deleted-camera-status.sh"
# check_config_parity.py / check_offline_parity.py 是**构建期**守卫（对账源码两份配置、
# 对账 deploy.sh 与 fetch-offline-deps.sh 的依赖清单）；现场只有一份 config/application.yml，
# 无对账对象，不进发布包，免得运维误以为是运维脚本。
rm -f "${STAGE_DIR}/scripts/check_config_parity.py" \
      "${STAGE_DIR}/scripts/check_offline_parity.py"
# LIC-08（2026-11-21）：授权签发/工具类脚本绝不进客户交付包。
# 背景：gen_license.py 内置默认密钥推导常量，客户拿到就能给自己签任意授权；
# 正式的签发工具只存在于厂商侧 installer/license-tool/（本仓库不随包分发）。
rm -f "${STAGE_DIR}/scripts/gen_license.py" \
      "${STAGE_DIR}/scripts/issue_license.py" \
      "${STAGE_DIR}/scripts/issue_license_gui.py"
[[ -f "${STAGE_DIR}/scripts/jar_manifest.py" ]] \
  || die "缺少 scripts/jar_manifest.py —— 服务器端 deploy_jar.sh 的增量模式（*.zip）会直接报「缺少合成工具」"
# 注意：除 *.service 外还要打包 *.timer（备份定时器）——
# 只匹配 *.service 会漏掉 timer，导致 install.sh 找不到它而跳过定时备份安装。
install -m 0644 "${LINUX_DIR}/systemd/"*.service "${STAGE_DIR}/systemd/"
if compgen -G "${LINUX_DIR}/systemd/*.timer" > /dev/null; then
  install -m 0644 "${LINUX_DIR}/systemd/"*.timer "${STAGE_DIR}/systemd/"
fi

# --- ⑦b 合并离线依赖包（可选）------------------------------------------------
# 若构建机上已生成 installer/linux/offline/debs/*.deb（fetch-offline-deps.sh 产出），
# 则整个 offline/ 并入发布包，deploy.sh --offline 即可无外网一键部署。
# 没有 offline/ 就产出普通在线包 —— 两种包同一构建脚本，靠目录存在与否区分。
OFFLINE_PACKED=0
if compgen -G "${LINUX_DIR}/offline/debs/*.deb" > /dev/null 2>&1; then
  log "⑦b 合并离线依赖包"
  # 自包含校验：清单、deb 都得在，且 sha256 能过（构建期就拦，别到客户机上才发现坏包）
  [[ -f "${LINUX_DIR}/offline/manifest.sha256" ]] \
    || die "offline/debs 存在但缺 manifest.sha256 —— 请重新跑 fetch-offline-deps.sh"
  (cd "${LINUX_DIR}/offline/debs" && sha256sum -c ../manifest.sha256 >/dev/null 2>&1) \
    || die "离线依赖 sha256 校验失败 —— 重新跑 fetch-offline-deps.sh"
  mkdir -p "${STAGE_DIR}/offline/debs"
  cp -r "${LINUX_DIR}/offline/debs/." "${STAGE_DIR}/offline/debs/"
  cp "${LINUX_DIR}/offline/manifest.sha256" "${STAGE_DIR}/offline/"
  [[ -f "${LINUX_DIR}/offline/README.txt" ]] && cp "${LINUX_DIR}/offline/README.txt" "${STAGE_DIR}/offline/"
  OFFLINE_PACKED=1
  ok "离线依赖已合并（$(find "${STAGE_DIR}/offline/debs" -maxdepth 1 -name '*.deb' | wc -l | tr -d ' ') 个 deb，sha256 通过）"
else
  log "⑦b 未发现 offline/debs —— 产出在线包（如需离线包，先在联网 Ubuntu 上跑 fetch-offline-deps.sh）"
fi

# 显式补执行位：部分文件系统（如 Windows 上的 Git Bash / NTFS）不保留 Unix 权限位，
# 打包到 tar 后脚本会变成 644，服务器上直接 ./install.sh 会报 Permission denied。
chmod 0755 "${STAGE_DIR}/scripts/"*.sh
chmod 0644 "${STAGE_DIR}/systemd/"*.service "${STAGE_DIR}/systemd/"*.timer 2>/dev/null || true

# 行尾必须是 LF：带 CRLF 的 shell 脚本在 Linux 上会报
#   "set: pipefail\r: invalid option name"（set -euo pipefail 那行解析失败），
#   且 shebang 会变成 "bad interpreter: /usr/bin/env bash\r"。
# 这里直接检查并失败，避免把坏包发到服务器上才发现。
# ★ 检查范围必须覆盖**所有下发到 Linux 的文本**：
#   脚本(.sh/.py)、systemd 单元(.service/.timer)、配置(config/*.yml)。
#   2026-12-14 补：此前只查 .sh 与 .service，config/application.yml 与 .py 漏检——
#   而 application.yml 会直接被 Spring 读取，值尾随 \r 属隐性故障。
# ★ 检测方式：用 tr 去掉 \r 后比字节数，**不用 `grep -qU $'\r'`**。
#   原因：`$'\r'` 依赖 ANSI-C quoting，在 sh/dash 或被层层引号包裹时可能展开为空，
#   于是 `grep -q ''` 变成"匹配任意行"——门禁要么恒真要么恒假，属静默失效。
#   tr 的方式是纯 coreutils，任何 POSIX shell 下行为一致。
CRLF_FILES=""
for f in "${STAGE_DIR}/scripts/"*.sh "${STAGE_DIR}/scripts/"*.py \
         "${STAGE_DIR}/config/"*.yml "${STAGE_DIR}/config/"*.env \
         "${STAGE_DIR}/systemd/"*.service "${STAGE_DIR}/systemd/"*.timer; do
  [[ -f "$f" ]] || continue
  if [[ "$(tr -d '\r' < "$f" | wc -c)" -ne "$(wc -c < "$f")" ]]; then
    CRLF_FILES="${CRLF_FILES} $(basename "$f")"
  fi
done
if [[ -n "$CRLF_FILES" ]]; then
  die "以下文件含 CRLF 行尾，必须转为 LF：${CRLF_FILES}
     修复：sed -i 's/\r$//' <文件>   （Windows 上编辑脚本最容易踩这个坑）"
fi
ok "脚本行尾检查通过（全部 LF）"

# 文档：现场运维需要的手册随包发出（docs/archive 是历史评审稿，不进发布包）
#
# ⚠️ 待拍板（2026-12-14 评审）：`服务器授权设计.md` 是否继续下发。
#   支持下发（2026-11-21 决策 C-8）：客户能自行核对到期日与相机数上限，减少扯皮。
#   主张不下发：该文公开 `.lic` 构造（base64url(payload)+"."+base64url(hmacSha256)）
#     与完整载荷字段表，并明写「不防逆向，反编译就能自行签发」——等于把绕过思路
#     连同最后一道门槛交给客户，与 LIC-08「签发工具绝不进包」的尺度不一致。
#   当前**维持原决策**（继续下发）；改动前先确认。
for d in "部署与运维手册.md" "服务器文件布局.md" "使用说明.md" "踩坑速查.md" "配置项清单.md" "服务器授权设计.md"; do
  [[ -f "${ROOT_DIR}/docs/$d" ]] && cp "${ROOT_DIR}/docs/$d" "${STAGE_DIR}/docs/" || true
done
cp "${ROOT_DIR}/README.md" "${STAGE_DIR}/docs/" 2>/dev/null || true

# --- ⑦c 交付物文本纯净度 + 明文口令门禁（2026-12-14 评审新增）----------------
# 背景：本轮评审在**已下发到现场**的 dist/docs 里查出两类问题，都是脚本检查盲区：
#  ① docs/配置项清单.md、docs/服务器文件布局.md 整文件 CRLF（274/314 个 CR）——
#     上面的行尾检查只覆盖 scripts/systemd/config，docs 完全没查，于是运维在
#     Linux 上 less 看到满屏 ^M、grep 行尾锚定全部失效。
#  ② docs/部署与运维手册.md 含一个**真实 NUL 字节**（示例命令写了控制字符而不是
#     字面量），整个 md 被 grep 判为 binary → 全文件内容检索失效。
# 这两类都属「肉眼看不出来、现场才发现」，必须在打包时拦住。
DOC_DIRTY=""
for f in "${STAGE_DIR}/docs/"*.md; do
  [[ -f "$f" ]] || continue
  _size=$(wc -c < "$f")
  _noseed=$(tr -d '\0' < "$f" | wc -c)
  if [[ "$_size" -ne "$_noseed" ]]; then
    DOC_DIRTY="${DOC_DIRTY} $(basename "$f")(含NUL字节)"
  fi
  if [[ "$(tr -d '\r' < "$f" | wc -c)" -ne "$_size" ]]; then
    DOC_DIRTY="${DOC_DIRTY} $(basename "$f")(CRLF)"
  fi
done
if [[ -n "$DOC_DIRTY" ]]; then
  die "交付文档不干净：${DOC_DIRTY}
     修复：CRLF 用 sed -i 's/\r\$//'；NUL 用 tr -d '\\0'（示例命令请写字面量 \\0 而不是真实控制符）"
fi
ok "交付文档检查通过（无 CRLF、无 NUL）"

# --- ⑦d 明文口令门禁 --------------------------------------------------------
# 2026-12-14 评审实证：README.md 的「默认账号」表格写过现场管理员口令，
# 而本脚本会把 README.md 复制进 dist/docs/ 下发到客户机 —— 客户拿到包即拿到口令。
# 已改为只写口令来源；这里加门禁防复发，覆盖「会下发到客户机」的全部文本。
# 注意排除：「= $VAR」「= ${VAR}」这类引用不算泄露；offline.env.example 只允许占位符。
# ★ 2026-12-14 修正（首次实跑即误报）：排除规则原为 '"?\$\{'，只认花括号写法，
#   于是 deploy.sh 的 `MYSQL_PASSWORD="$DB_PASSWORD"`、install.sh 的
#   `JWT_SECRET="$EXISTING_JWT_SECRET"` 被判成明文口令，构建卡在最后一步。
#   而这两处恰恰是**正确写法**（变量间接引用）。改为 \$
#   后同时覆盖 $VAR 与 ${VAR}、$(...) 三种引用形式；真正的字面量仍会被拦。
SECRET_HITS=""
for f in "${STAGE_DIR}/docs/"*.md "${STAGE_DIR}/scripts/"*.sh \
         "${STAGE_DIR}/scripts/"*.py "${STAGE_DIR}/config/"*.yml \
         "${STAGE_DIR}/config/"*.env "${STAGE_DIR}/config/"*.example; do
  [[ -f "$f" ]] || continue
  _hit=$(grep -nE "CCshenda889|Pass@1234|admin123|(MYSQL_PASSWORD|ADMIN_PASSWORD|JWT_SECRET|LICENSE_SECRET|SUDO_PASSWORD)[[:space:]]*=[[:space:]]*[\"']?[A-Za-z0-9@#\$%^&*_-]{4,}" "$f" 2>/dev/null | grep -vE '=[[:space:]]*"?\$[A-Za-z_{(]|=[[:space:]]*"?<|=[[:space:]]*""|=[[:space:]]*$' | head -3 || true)
  [[ -n "$_hit" ]] && SECRET_HITS="${SECRET_HITS}
  $(basename "$f"): ${_hit}"
done
if [[ -n "$SECRET_HITS" ]]; then
  die "交付物含明文口令，禁止打包：${SECRET_HITS}
     处理：文档里只写「口令见 /etc/default/camera-detection」；脚本里用 \${VAR} 引用。"
fi
ok "交付物明文口令门禁通过"

# 目录结构与 Windows 版一致（安装脚本会创建，这里预置空目录）
mkdir -p "${STAGE_DIR}/data/uploads/images" "${STAGE_DIR}/data/uploads/defect-images" "${STAGE_DIR}/logs"

# --- ⑧ 打包 -----------------------------------------------------------------
log "⑧ 打包"
mkdir -p "$OUT_DIR"
TARBALL="${OUT_DIR}/camera-detection-system-${VERSION}.tar.gz"
rm -f "$TARBALL"

# ⚠️ 为什么不用 `tar -czf`（2026-10-31 实测踩坑）：
#
#   1) **权限位丢失**：在 Windows + Git Bash 下构建时，文件系统不保留 Unix 权限位，
#      `tar -czf` 会把 scripts/*.sh 打成 **644** —— 解压到服务器后
#      `./scripts/install.sh` 直接 Permission denied。
#      （`install.sh` 内部有 `chmod 0755 *.sh` 兜底，但兜底只对**后续**脚本生效，
#      install.sh 自己本身必须是 755 才能被 sudo 执行。）
#
#   2) **路径分隔符被污染**：Windows 的 `os.path.relpath` 返回反斜杠，
#      打进 tar 后路径变成 `camera-detection-system\app\xxx.jar`，
#      Linux 解压后会生成**名字带反斜杠的单个文件**，目录结构完全塌掉。
#
#   下面用 Python 的 tarfile 手工设 mode 并强制正斜杠路径，两个坑一起解决。
if command -v python3 >/dev/null 2>&1; then
  STAGE_DIR_ABS="$STAGE_DIR" TARBALL_ABS="$TARBALL" python3 - <<'PYEOF'
import os, tarfile

stage = os.environ["STAGE_DIR_ABS"]
out = os.environ["TARBALL_ABS"]
base = os.path.dirname(stage)

def mode_for(rel):
    r = "/" + rel.replace("\\", "/")
    if "/scripts/" in r and r.endswith((".sh", ".py")):
        return 0o755
    return 0o644

with tarfile.open(out, "w:gz", compresslevel=6) as tf:
    for root, dirs, files in os.walk(stage):
        dirs.sort(); files.sort()
        for name in files:
            full = os.path.join(root, name)
            # ★ 必须转正斜杠，否则 Windows 上会打出反斜杠路径
            rel = os.path.relpath(full, base).replace("\\", "/")
            st = os.stat(full)
            ti = tarfile.TarInfo(name=rel)
            ti.size = st.st_size
            ti.mtime = int(st.st_mtime)
            ti.mode = mode_for(rel)
            ti.uid = ti.gid = 0
            ti.uname = ti.gname = "root"
            with open(full, "rb") as f:
                tf.addfile(ti, f)
print("    tarfile 打包完成，脚本权限 755")
PYEOF
else
  log "警告：未找到 python3，回退到 tar -czf（脚本权限可能不正确）"
  tar -czf "$TARBALL" -C "$(dirname "$STAGE_DIR")" "camera-detection-system"
fi

# 打包后自检：脚本必须是 755，路径必须不含反斜杠
if tar -tvzf "$TARBALL" | grep -q '\\'; then
  die "产物里出现了反斜杠路径 —— 打包逻辑有问题，中止"
fi
SH_MODE=$(tar -tvzf "$TARBALL" | grep 'scripts/install.sh' | awk '{print $1}')
# ★ 2026-11-04 修正：`tar -tv` 输出的权限位是 **10 个字符**（含文件类型位），
#   例如 `-rwxr-xr-x`。原实现拿它与 9 字符的 `rwxr-xr-x` 比较，
#   永远不相等 → 打包在最后一步误报失败（产物本身权限是正确的）。
#   现在改成去掉首位文件类型位后再比较。
SH_MODE_PERM="${SH_MODE: -9}"
if [[ "$SH_MODE_PERM" != "rwxr-xr-x" ]]; then
  die "scripts/install.sh 权限是 ${SH_MODE}（权限位 ${SH_MODE_PERM}），应为 rwxr-xr-x —— 解压后无法执行"
fi
# ★ 2026-12-08 修复：下面三处断言原先都是 `tar -tzf | grep -q ...`。
#   grep -q 命中后立刻退出 → tar 写管道收到 SIGPIPE(141) → 在 `set -o pipefail` 下
#   整条管道返回非 0。后果有两个，且都是静默的反向误判：
#     ① 「模板必须存在」断言明明命中却报缺，构建卡在最后一步；
#     ② 「签发工具不得进包」断言命中时管道非 0 → if 条件为假 → 真有签发工具也不报错。
#   改成先把目录清单读进变量，再用 grep -c（读满整段输入，不触发 SIGPIPE）。
TAR_ENTRIES=$(tar -tzf "$TARBALL")
# LIC-08 打包断言（2026-11-21）：包内绝不允许出现签发工具与默认密钥推导脚本。
# 上面 rm 只防「已复制」这一条路；这里是终检，防止将来有人加新的复制逻辑绕过。
LIC_TOOL_COUNT=$(printf '%s\n' "$TAR_ENTRIES" | grep -cE 'gen_license|issue_license' || true)
[[ "$LIC_TOOL_COUNT" -eq 0 ]] \
  || die "产物包含授权签发工具（gen_license/issue_license）—— 签发工具属厂商资产，绝不进客户交付包"
# 自检：口令模板必须在包里（交付人员据此生成 offline.env）；真实口令文件 offline.env 绝不能进包
EXAMPLE_COUNT=$(printf '%s\n' "$TAR_ENTRIES" | grep -c 'config/offline.env.example' || true)
[[ "$EXAMPLE_COUNT" -ge 1 ]] \
  || die "产物缺 config/offline.env.example —— 交付人员无法生成离线口令文件"
REAL_ENV_COUNT=$(printf '%s\n' "$TAR_ENTRIES" | grep -cE 'config/offline\.env$' || true)
[[ "$REAL_ENV_COUNT" -eq 0 ]] \
  || die "产物包含真实口令文件 config/offline.env —— 请把填好的口令文件移出发布目录后再打包"
# 离线包自检：声明离线就必须 deb + 清单齐全
if [[ "$OFFLINE_PACKED" -eq 1 ]]; then
  tar -tzf "$TARBALL" | grep -q 'offline/manifest.sha256' \
    || die "离线包缺 offline/manifest.sha256"
  local_deb_n=$(tar -tzf "$TARBALL" | grep -c 'offline/debs/.*\.deb$')
  [[ "$local_deb_n" -gt 0 ]] || die "离线包内 offline/debs 无 deb"
  ok "离线包自检通过（${local_deb_n} 个 deb + 校验清单）"
fi
ok "产物权限自检通过（install.sh 为 755，无反斜杠路径，无签发工具，无真实口令文件）"

SIZE_MB=$(du -m "$TARBALL" | cut -f1)
ok "产物：${TARBALL}（约 ${SIZE_MB} MB）"

# 打包自检全部通过后再清 stage（60MB）。放在最后而不是开头，是因为中途失败时
# stage 是唯一能看出"哪一步没进去"的现场。要查成品内容用：tar -tzf <tarball> | head -50
rm -rf "$STAGE_DIR"
ok "已清理打包中间目录 stage/（重建只需再跑一次本脚本）"

echo
log "部署到服务器："
echo "    scp ${TARBALL} user@server:/tmp/"
echo "    ssh user@server"
echo "    sudo tar -xzf /tmp/camera-detection-system-${VERSION}.tar.gz -C /tmp"
echo "    cd /tmp/camera-detection-system"
if [[ "$OFFLINE_PACKED" -eq 1 ]]; then
  echo
  echo "  ★ 这是【离线全量包】，可无外网一键部署："
  echo "    cp config/offline.env.example config/offline.env   # 填入 MYSQL_PASSWORD / ADMIN_PASSWORD"
  echo "    chmod 600 config/offline.env"
  echo "    sudo bash scripts/deploy.sh --offline --disk /dev/sdX --yes"
  echo "    （deploy 已串起装依赖→挂盘→建库→落管理员口令→验收，无需单独跑 install.sh）"
else
  echo "    sudo ./scripts/install.sh     # 在线包：或 deploy.sh --disk /dev/sdX 一键部署"
  echo "    （如需无外网部署：先在联网 Ubuntu 22.04 跑 fetch-offline-deps.sh，再重建本包）"
fi

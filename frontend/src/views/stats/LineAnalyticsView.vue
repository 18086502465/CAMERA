<template>
  <div class="line-analytics">
    <section class="hero-card">
      <div>
        <h2>{{ pageTitle }}</h2>
        <p>工厂质量看板：总览 → 趋势 → 谁最差 → 什么缺陷 → 什么时段。</p>
      </div>
      <div class="hero-actions">
        <el-select v-model="currentDashboardId" filterable placeholder="切换看板" style="width:220px" @change="loadDashboardById">
          <el-option v-for="d in dashboardList" :key="d.dashboardId" :label="d.dashboardName" :value="d.dashboardId" />
        </el-select>
        <el-dropdown trigger="click" @command="onBoardCommand">
          <el-button plain>看板设置 ▾</el-button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="create">新建模板</el-dropdown-item>
              <el-dropdown-item command="edit" :disabled="!dashboard || isBuiltinBoard">编辑模板</el-dropdown-item>
              <el-dropdown-item command="copy" :disabled="!dashboard || isBuiltinBoard">复制模板</el-dropdown-item>
              <el-dropdown-item command="saveAs" :disabled="!dashboard || isBuiltinBoard">另存为</el-dropdown-item>
              <el-dropdown-item command="present" :disabled="!visibleWidgets.length">看板大屏</el-dropdown-item>
              <el-dropdown-item command="remember" divided>{{ rememberBoard ? '✓ 记住上次看板' : '记住上次看板' }}</el-dropdown-item>
              <!-- ★ 2026-11-17：默认模板允许删除（后端为逻辑删除，删掉后按工厂会自动重建默认模板；内置看板仍不可删） -->
              <el-dropdown-item command="delete" :disabled="!dashboard || isBuiltinBoard">删除模板</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
        <el-button type="primary" :loading="loading" @click="loadData">刷新</el-button>
      </div>
    </section>

    <section class="filter-card">
      <!--
        ★ 2026-11-04：时间范围快捷选项。
        原来只有日期时间选择器，默认「今天 00:00 → 现在」，
        现场想看「昨天全天」或「近 7 天」必须手工改两次时间。
        这里补一组快捷按钮，并记忆用户上次选择。
      -->
      <el-button-group class="range-shortcuts">
        <el-button v-for="r in rangePresets" :key="r.key" size="small" :plain="activeRangeKey !== r.key" :type="activeRangeKey === r.key ? 'primary' : undefined" @click="applyRangePreset(r)">{{ r.label }}</el-button>
      </el-button-group>
      <el-date-picker v-model="timeRange" type="datetimerange" range-separator="至" start-placeholder="开始时间" end-placeholder="结束时间" value-format="YYYY-MM-DD HH:mm:ss" class="range-picker" @change="onTimeRangeChange" />
      <el-button :type="advancedFilters ? 'primary' : undefined" plain @click="advancedFilters = !advancedFilters">
        {{ advancedFilters ? '收起筛选' : '高级筛选 ▾' }}
      </el-button>
      <span v-if="!advancedFilters" class="filter-inline-note">
        {{ injectedLineLabel }} ｜ {{ summary.dataSource === 'DEFECT_IMAGE' ? '缺陷图片事实表' : '质量聚合表' }}
      </span>
      <template v-if="advancedFilters">
        <!--
          ★ 2026-11-15 P0-1：产品筛选在图片通道「物理上不生效」——
          defect_image_file/_box/_batch 都没有产品列，camera_status.product_name 只是
          当前心跳快照（贴到历史行是时间错配）。与其静默吞掉这个筛选，
          不如在下拉后面直接标出「不生效」，后端同时回传 ignoredFilters 供对账。
        -->
        <span class="filter-with-hint">
          <el-select v-model="filters.productId" clearable filterable placeholder="全部产品" class="filter-ctrl" @change="loadData">
            <el-option v-for="p in metadata.products" :key="p.productId" :label="p.productName" :value="p.productId" />
          </el-select>
          <small v-if="isDefectImageSource" class="filter-unsupported" title="缺陷图片事实表不记录产品（camera_status.product_name 只是当前快照，无历史），该筛选不会改变统计结果">不生效</small>
        </span>
        <el-select v-model="filters.shiftId" clearable placeholder="全部班次" class="filter-ctrl narrow" @change="loadData">
          <el-option v-for="s in metadata.shifts" :key="s.shiftId" :label="s.shiftName" :value="s.shiftId" />
        </el-select>
        <el-select v-model="filters.cameraId" clearable filterable placeholder="全部相机" class="filter-ctrl" @change="loadData">
          <el-option v-for="c in filteredCameras" :key="c.cameraId" :label="cameraOptionLabel(c)" :value="c.cameraId" />
        </el-select>
        <!--
          ★ 2026-11-14：缺陷类型筛选改走「现场实际上报类型」。
          dim_defect_type 的 15 个标准类型与现场上报的中文类型名（接头/小污点/胶滴…）
          完全不相交 —— 用它做选项，选中的类型在图片通道永远命中 0 张图。
          选项改由 /v1/defect-images/filter-options 提供（带图片数），参数传类型文本。
        -->
        <el-select v-model="filters.defectType" clearable filterable placeholder="全部缺陷类型" class="filter-ctrl" @change="loadData">
          <el-option v-for="t in defectTypeOptions" :key="t.defectType" :label="`${t.defectType}（${t.imageCount}）`" :value="t.defectType" />
        </el-select>
        <el-select v-model="filters.severity" clearable placeholder="全部严重度" class="filter-ctrl narrow" @change="loadData">
          <el-option v-for="s in severityOptions" :key="s.value" :label="s.label" :value="s.value" />
        </el-select>
        <el-button plain @click="resetFilters">重置筛选</el-button>
      </template>
      <!-- ★ 2026-11-17 复核修复：图片事实表是实时读，显示「30分钟聚合」属于口径误导（与下方 dataSourceMessage 自相矛盾） -->
      <el-tag :type="isDefectImageSource ? 'success' : (summary.aggregationLevel === 'DAY' ? 'warning' : 'info')">{{ isDefectImageSource ? '实时 · 图片事实表' : (summary.aggregationLevel === 'DAY' ? '日聚合' : '30分钟聚合') }}</el-tag>
    </section>

    <!-- ★ 2026-11-17：空结果显式说明。现场把「口径为空」当成「数据丢了」反复报障，
         这里直接给出时间范围 / 当前产线 / 建议动作，不再只留一片空白。 -->
    <div v-if="zeroResultTip" class="source-hint src-warning">
      <b>当前条件下没有检测记录</b>
      <span>{{ zeroResultTip }}</span>
      <el-button size="small" plain @click="applyRangePreset({ key: 'last7', label: '近7天' })">改看近7天</el-button>
    </div>

    <section class="kpi-grid" v-loading="loading">
      <!--
        ★ 2026-11-04 指标卡重排。
        原实现固定 6 张卡，其中「OK数」「良率」在缺陷图片通道下**恒为「—」**
        （现场设备只上报缺陷图，没有良品样本，结构上就算不出良率），
        导致最显眼的黄金位置有 1/3 是无效占位。
        现在按数据源自适应：
          · 有良品样本（走质量聚合表）→ 保持 6 张，OK数与良率照常显示；
          · 无良品样本（走缺陷图片事实表）→ 合并为 1 张「良品样本」状态卡，
            让 4 个真实指标（检测总数 / NG数 / 缺陷数 / 高危缺陷）占据主位，
            良率缺口用一张明确的状态卡说明原因，而不是留两个「—」让人猜。
      -->
      <template v-if="!isDefectImageSource">
        <div class="kpi-card"><span>检测总数</span><strong>{{ number(summary.kpi.totalCount) }}</strong><small>增量批次累计</small></div>
        <div class="kpi-card ok"><span>OK数</span><strong>{{ number(summary.kpi.okCount) }}</strong><small>良品数量</small></div>
        <div class="kpi-card ng"><span>NG数</span><strong>{{ number(summary.kpi.ngCount) }}</strong><small>异常数量</small></div>
        <!-- ★ 2026-11-20 复测 R-6：无数据时良率显示「—」而不是 0.00%
             （后端 yieldRate=null + yieldRateAvailable=false）。 -->
        <div class="kpi-card yield"><span>良率</span><strong>{{ summary.kpi.yieldRateAvailable === false ? '—' : percent(summary.kpi.yieldRate) }}</strong><small>{{ summary.kpi.yieldRateAvailable === false ? (summary.kpi.noDataReason || '无数据') : 'OK / 检测总数' }}</small></div>
        <div class="kpi-card warn"><span>缺陷数</span><strong>{{ number(summary.kpi.defectCount) }}</strong><small>映射后的缺陷计数</small></div>
        <div class="kpi-card high"><span>高危缺陷</span><strong>{{ number(summary.kpi.highCount) }}</strong><small>HIGH 等级缺陷</small></div>
      </template>
      <!--
        ★ 2026-11-14 厂长日报强化（看板 D）。
        图片通道每图必带缺陷且每图恰 1 框 → 旧卡「检测总数 / NG数 / 缺陷数 / 高危缺陷」
        四个数字数学上恒等（实测 6,426 = 6,426 = 6,426 = 100%），黄金位只传达了 1 个信息。
        改为 4 张互不重复的卡：
          缺陷图片数（总量）· 首要缺陷及占比（结构）· 受影响工位/相机（波及面）·
          较上一时段环比（趋势，等长前移窗口口径）；
        良率缺口仍用一张明确的状态卡说明，不留「—」让人猜。
      -->
      <template v-else>
        <div class="kpi-card"><span>缺陷图片数</span><strong>{{ number(summary.kpi.totalCount) }}</strong><small>检测事件（每图均含缺陷）</small></div>
        <div class="kpi-card top"><span>首要缺陷</span><strong class="kpi-text">{{ summary.plantOverview.topDefectName || '—' }}</strong><small>占比 {{ percent(summary.plantOverview.topDefectRate) }}（{{ number(summary.plantOverview.topDefectCount) }} 张）</small></div>
        <div class="kpi-card"><span>受影响工位</span><strong>{{ number(summary.kpi.workstationCount) }}</strong><small>涉及相机 {{ number(summary.kpi.cameraCount) }} 台</small></div>
        <div class="kpi-card" :class="dayOverDayClass">
          <span>较上一时段</span>
          <strong>{{ dayOverDayText }}</strong>
          <small v-if="summary.plantOverview.dayOverDayRate !== undefined && summary.plantOverview.dayOverDayRate !== null">{{ summary.plantOverview.dayOverDayLabel || '等长窗口环比' }}：{{ number(summary.plantOverview.dayOverDayCurrent) }} vs {{ number(summary.plantOverview.dayOverDayPrevious) }} 张</small>
          <small v-else>当前窗口未计算环比</small>
        </div>
        <div class="kpi-card pending">
          <span>良品样本</span>
          <strong>未接入</strong>
          <small>设备仅上报缺陷图，无良品样本 → 良率无法计算</small>
        </div>
      </template>
    </section>

    <div v-if="summary.dataSourceMessage" class="source-hint" :class="'src-' + String(summary.dataSource || '').toLowerCase()">
      <b>数据源：{{ summary.dataSource === 'DEFECT_IMAGE' ? '缺陷图片事实表' : '质量聚合表' }}</b>
      <span>{{ summary.dataSourceMessage }}</span>
      <em v-if="summary.trendGranularity === 'DAY'">趋势按天聚合（跨度 ≥ 3 天，避免上千个点糊成一团）</em>
    </div>
    <div v-if="summary.ignoredFilterMessage" class="source-hint src-warning">
      <b>筛选未生效</b>
      <span>{{ summary.ignoredFilterMessage }}</span>
    </div>


    <section class="builder-layout" :class="{ 'builtin-layout': isBuiltinBoard }">
      <!-- 内置看板下隐藏「组件库 / 配置面板」两侧栏：首屏只留结论，配置入口在「看板设置」 -->
      <aside v-if="!isBuiltinBoard" class="widget-palette">
        <h3>图表组件库</h3>
        <p class="panel-tip">点击添加；画布中可拖拽排序，右下角可拖拽调整尺寸。</p>
        <button v-for="w in widgetTypes" :key="w.code" class="widget-btn" @click="openWidgetDialog(w)">
          <b>{{ w.name }}</b><span>{{ w.description }}</span>
        </button>
      </aside>

      <main class="canvas">
        <div class="canvas-head">
          <div><h3>{{ dashboard?.dashboardName || '动态报表画布' }}</h3>
            <p v-if="isBuiltinBoard">内置模板固定顺序，不可原地修改；要定制请切换或另存为自己的模板。</p>
            <p v-else>保存后刷新模板与报表数据。</p>
          </div>
          <div class="canvas-actions">
            <el-tag :type="isBuiltinBoard ? 'info' : 'success'">{{ isBuiltinBoard ? '内置看板' : 'P1 动态配置' }}</el-tag>
            <el-button size="small" type="warning" plain :disabled="!visibleWidgets.length" @click="openPresentation()">大屏展示</el-button>
            <el-button v-if="isBuiltinBoard" size="small" type="primary" plain @click="openDashboardDialog()">新建自己的模板</el-button>
            <el-button v-if="!isBuiltinBoard" size="small" type="primary" plain @click="openWidgetDialog()">新增图表</el-button>
            <el-button v-if="!isBuiltinBoard" size="small" plain :disabled="!dashboard" @click="openDashboardCopyDialog('copy')">复制模板</el-button>
            <el-button v-if="!isBuiltinBoard" size="small" plain :disabled="!dashboard" @click="openDashboardCopyDialog('saveAs')">另存为</el-button>
            <el-button size="small" plain @click="refreshDashboard">刷新</el-button>
            <el-button v-if="!isBuiltinBoard" size="small" type="danger" plain :disabled="!dashboard" @click="removeDashboard(dashboard)">删除模板</el-button>
          </div>
        </div>

        <div v-if="visibleWidgets.length" class="chart-grid" v-loading="dashboardLoading">
          <article
            v-for="w in visibleWidgets"
            :key="w.widgetId"
            class="chart-card"
            :class="widgetCardClass(w)"
            :style="widgetCardStyle(w)"
            :draggable="!isBuiltinBoard"
            @dragstart="handleDragStart(w)"
            @dragover.prevent
            @drop.prevent="handleDrop(w)"
            @click="selectedWidget=w"
          >
            <div class="card-head">
              <div><h4>{{ w.widgetName }}</h4><span>{{ widgetSubtitle(w) }}</span></div>
              <div class="card-actions" @click.stop>
                <el-button size="small" type="primary" plain :disabled="isBuiltinBoard" @click="editWidget(w)">编辑</el-button>
                <el-button size="small" type="danger" plain :disabled="isBuiltinBoard" @click="removeWidget(w)">删除</el-button>
                <el-dropdown trigger="click" @command="cmd => handleWidgetCommand(cmd, w)">
                  <el-button size="small" plain>更多</el-button>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item command="present">最大化展示</el-dropdown-item>
                      <el-dropdown-item command="exportImage">导出图片</el-dropdown-item>
                      <el-dropdown-item command="exportExcel">导出Excel</el-dropdown-item>
                      <el-dropdown-item divided command="narrow" :disabled="isBuiltinBoard">缩小宽度</el-dropdown-item>
                      <el-dropdown-item command="wide" :disabled="isBuiltinBoard">放大宽度</el-dropdown-item>
                      <el-dropdown-item command="higher" :disabled="isBuiltinBoard">增加高度</el-dropdown-item>
                      <el-dropdown-item command="lower" :disabled="isBuiltinBoard">降低高度</el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
              </div>
            </div>

            <!--
              ★ 2026-11-20 复测 R-1/R-2：热力图与班次对比的返回上限会**静默截断**
              （热力图 LIMIT 360，现场实测完整 422 格 → 丢 62 格；班次对比 LIMIT 12，
              实测 37 种类型 → 丢 25 种）。后端现在如实回传真实总量与截断标记，
              这里明确提示，避免把被截断的图当成全量结论。
            -->
            <el-alert v-if="widgetTruncationHint(w)" type="warning" :closable="false" show-icon class="widget-truncation-hint">
              {{ widgetTruncationHint(w) }}
            </el-alert>

            <!--
              ★ 2026-11-15 P1：老图表配置在「当前数据源下无意义」时给出原因，
              不要留一块看起来像故障的空白（比空白更伤信任的是「图在、数是假的」）。
            -->
            <EmptyState v-if="metricUnavailableReason(widgetMetric(w))" title="该指标在当前数据源下无意义"
              :text="metricUnavailableReason(widgetMetric(w)) + '。可编辑图表改用缺陷/趋势类指标，或静默保留历史配置。'" />
            <div v-else-if="widgetMetric(w)==='plantOverview'" class="quality-mini-grid plant-overview-grid">
              <div><span>检测总量</span><b>{{ number(plantOverviewFor(w).detectionTotal) }}</b></div>
              <div><span>缺陷总数</span><b class="ng">{{ number(plantOverviewFor(w).defectTotal) }}</b></div>
              <div><span>高危缺陷</span><b class="high">{{ number(plantOverviewFor(w).highDefect) }}</b><small>占比 {{ percent(plantOverviewFor(w).highRate) }}</small></div>
              <div><span>首要缺陷</span><b class="top">{{ plantOverviewFor(w).topDefectName || '—' }}</b><small>占比 {{ percent(plantOverviewFor(w).topDefectRate) }}</small></div>
              <div><span>受影响工位</span><b>{{ number(plantOverviewFor(w).affectedWorkstation) }}</b></div>
              <div><span>涉及相机</span><b>{{ number(plantOverviewFor(w).affectedCamera) }}</b></div>
              <div><span>良率</span><b class="yield">{{ plantOverviewFor(w).yieldRateAvailable === false ? '—' : percent(plantOverviewFor(w).yieldRate) }}</b><small>{{ plantOverviewFor(w).yieldRateAvailable === false ? '无良品样本' : '' }}</small></div>
              <div><span>较上一时段</span><b :class="plantCompareFor(w).cls">{{ plantCompareFor(w).text }}</b><small>{{ plantOverviewFor(w).dayOverDayLabel || '等长窗口环比' }}</small></div>
            </div>
            <div v-else-if="widgetMetric(w)==='quality'" class="quality-mini-grid">
              <div><span>检测总数</span><b>{{ number(summaryFor(w).kpi.totalCount) }}</b></div>
              <div><span>OK数</span><b class="ok">{{ number(summaryFor(w).kpi.okCount) }}</b></div>
              <div><span>NG数</span><b class="ng">{{ number(summaryFor(w).kpi.ngCount) }}</b></div>
              <div><span>良率</span><b class="yield">{{ summaryFor(w).kpi.yieldRateAvailable === false ? '—' : percent(summaryFor(w).kpi.yieldRate) }}</b></div>
            </div>
            <div v-else-if="isChartWidget(w)" class="echart-wrap">
              <div v-if="hasChartData(w)" :ref="el=>setChartRef(w.widgetId,el)" class="echart-box"></div>
              <EmptyState v-else title="暂无图表数据" text="当前筛选条件下没有可绘制的数据。" />
            </div>
            <div v-else-if="widgetMetric(w)==='defectPivot'" class="table-wrap">
              <el-table :data="pivotRowsFor(w)" size="small" border>
                <el-table-column prop="productName" label="产品" min-width="120" fixed="left" />
                <el-table-column v-for="c in pivotColumnsFor(w)" :key="c.defectTypeId" :prop="String(c.defectTypeId)" :label="c.defectName" min-width="130" align="center">
                  <template #default="{ row }">{{ number(row[c.defectTypeId] || 0) }}</template>
                </el-table-column>
              </el-table>
            </div>
            <div v-else-if="widgetMetric(w)==='mappingExceptions'" class="table-wrap">
              <el-table :data="summaryFor(w).mappingExceptions" size="small" border>
                <el-table-column prop="createTime" label="时间" width="170" />
                <el-table-column prop="cameraCode" label="相机编号" width="120" />
                <el-table-column prop="productName" label="产品" width="110" />
                <el-table-column prop="sourceCode" label="上报编码" width="100" />
                <el-table-column prop="exceptionType" label="异常类型" width="140" />
                <el-table-column prop="exceptionMessage" label="失败原因" min-width="220" show-overflow-tooltip />
              </el-table>
            </div>
            <EmptyState v-else title="暂不支持的指标" :text="'指标 ' + widgetMetric(w) + ' 暂未接入展示组件。'" />
            <span class="resize-handle" title="拖拽调整图表尺寸" @mousedown.stop.prevent="beginResize(w,$event)"></span>
          </article>
        </div>
        <EmptyState v-else title="当前看板暂无图表" text="请从左侧组件库添加图表，或点击新增图表。">
          <el-button type="primary" @click="openWidgetDialog()">新增图表</el-button>
        </EmptyState>
      </main>

      <aside v-if="!isBuiltinBoard" class="config-panel">
        <div class="panel-title-row">
          <h3>当前图表</h3>
          <el-tag size="small" type="info">配置说明</el-tag>
        </div>
        <p class="panel-tip">
          用于解释当前选中图表的数据口径、筛选方式和布局尺寸，并提供编辑、删除、最大化等快捷操作。
        </p>
        <div v-if="selectedWidget" class="selected-widget-card">
          <div class="selected-main">
            <strong>{{ selectedWidget.widgetName }}</strong>
            <span>{{ widgetSubtitle(selectedWidget) }}</span>
          </div>
          <div class="meta-list">
            <p><label>图表类型</label><b>{{ widgetTypeText(selectedWidget) }}</b></p>
            <p><label>统计指标</label><b>{{ metricLabel(widgetMetric(selectedWidget)) }}</b></p>
            <p><label>布局尺寸</label><b>{{ widgetLayout(selectedWidget).w || 6 }}栅格 × {{ widgetLayout(selectedWidget).h || 2 }}行</b></p>
            <p><label>筛选口径</label><b>{{ Number(selectedWidget.followGlobalFilter ?? 1) === 1 ? '跟随顶部全局筛选' : independentFilterText(selectedWidget) }}</b></p>
          </div>
          <div class="quick-actions">
            <el-button size="small" type="primary" plain @click="editWidget(selectedWidget)">编辑配置</el-button>
            <el-button size="small" type="warning" plain @click="openPresentation(selectedWidget)">最大化</el-button>
            <el-button size="small" type="danger" plain @click="removeWidget(selectedWidget)">删除</el-button>
          </div>
        </div>
        <EmptyState v-else title="未选择图表" text="点击画布中的任一图表，可在这里查看配置和快捷操作。" />
        <div class="config-box dimension-box">
          <label>新增图表可选维度</label>
          <p>新增或编辑图表时，可围绕时间、产线、工位、相机、班次、缺陷类型、严重度等维度组合分析。</p>
          <!-- ★ 2026-11-19 评审 B-11：metadata 现在给每个维度带 supported 标记
               （后端 resolveDimSplit 实际只支持 6 个维度）。
               不支持的维度**明确标注**，避免"看着能选、传了却没反应"。 -->
          <el-tag v-for="d in dimensions" :key="d.code" class="dim-tag"
                  :class="{ 'dim-tag-unsupported': d.supported === false }"
                  :title="d.supported === false ? '该维度目前不支持按此拆分（传了等同不传）' : ''">
            {{ d.name }}<template v-if="d.supported === false">（暂不支持）</template>
          </el-tag>
        </div>
      </aside>
    </section>

    <section class="ops-card aggregation-card">
      <div class="aggregation-copy">
        <div class="ops-title-row">
          <h3>性能加速：日聚合</h3>
          <el-tag :type="summary.aggregationLevel === 'DAY' ? 'warning' : 'info'">
            当前：{{ summary.aggregationLevel === 'DAY' ? '日聚合查询' : '30分钟聚合查询' }}
          </el-tag>
        </div>
        <p>
          日聚合把 <b>30 分钟聚合表（agg_quality_30m / agg_defect_type_30m）</b> 按天预汇总。
          注意：现场设备走缺陷图片上报通道，<b>不写这两张 30 分钟表</b>，
          因此对当前通道日聚合没有加速收益 —— 任务会如实记为
          <b>SKIPPED</b>（而不是「成功 0 行」）。图片通道的真实加速来自
          <code>capture_time</code> 索引 + 大跨度趋势按天分桶。
        </p>
        <div v-if="aggregationJobs.length" class="job-list">
          <span v-for="job in aggregationJobs.slice(0,3)" :key="job.jobId" class="job-chip">
            <b>#{{ job.jobId }}</b>
            <em :class="'status-'+String(job.status||'').toLowerCase()">{{ job.status || '-' }}</em>
            {{ aggregationJobText(job) }}
          </span>
        </div>
        <div class="schedule-line">
          夜间自动执行：
          <b>{{ aggregationSchedule.enabled ? '已开启' : '已关闭' }}</b>
          <span>{{ aggregationSchedule.scheduleTime || '02:00' }} 执行，补算最近 {{ aggregationSchedule.lookbackDays || 7 }} 天</span>
        </div>
      </div>
      <div class="ops-actions">
        <el-button type="primary" plain :loading="aggregationRunning" @click="runAggregation">执行当前时间范围日聚合</el-button>
        <el-button plain @click="openAggregationTaskDialog">任务列表 / 定时配置</el-button>
        <el-tag v-if="lastAggregationJob" :type="jobTagType(lastAggregationJob.status)">{{ lastAggregationJob.status }} · {{ lastAggregationJob.message || '-' }}</el-tag>
      </div>
    </section>

    <el-dialog v-model="widgetDialogVisible" class="analytics-config-dialog" :title="editingWidgetId ? '编辑图表' : '新增图表'" width="920px" destroy-on-close @opened="renderPreviewChart" @closed="disposePreviewChart">
      <div class="widget-guide">
        <div class="guide-step active"><b>1</b><span>选择图表</span><small>选择展示形态</small></div>
        <div class="guide-step active"><b>2</b><span>选择指标</span><small>确定统计口径</small></div>
        <div class="guide-step active"><b>3</b><span>选择维度</span><small>决定分析方向</small></div>
        <div class="guide-step active"><b>4</b><span>预览保存</span><small>确认后生效</small></div>
      </div>
      <div class="wizard-presets">
        <div class="preset-copy"><strong>推荐配置</strong><span>按现场常用问题快速生成图表，减少误配。</span></div>
        <button v-for="preset in widgetPresets" :key="preset.key" type="button" class="preset-btn" @click="applyWidgetPreset(preset)">
          <b>{{ preset.name }}</b><small>{{ preset.description }}</small>
        </button>
      </div>
      <el-form :model="widgetForm" label-width="110px">
        <el-form-item label="图表名称" required><el-input v-model="widgetForm.widgetName" placeholder="请输入图表名称" /></el-form-item>
        <div class="form-row">
          <el-form-item label="图表类型" class="row-item"><el-select v-model="widgetForm.widgetType" style="width:100%" @change="onWidgetTypeChange"><el-option v-for="w in widgetTypes" :key="w.code" :label="w.name" :value="w.code" /></el-select></el-form-item>
          <el-form-item label="统计指标" class="row-item"><el-select v-model="widgetForm.metric" style="width:100%" @change="onMetricChange"><el-option v-for="m in visibleMetricOptions" :key="m.value" :label="m.label" :value="m.value" /></el-select></el-form-item>
        </div>
        <div class="metric-hint">
          <strong>{{ metricLabel(widgetForm.metric) }}</strong>
          <span>{{ metricDescription(widgetForm.metric) }}</span>
        </div>
        <p v-if="hiddenMetricNotice" class="form-help metric-hidden-hint">
          当前数据源下已隐藏 5 个无意义指标：{{ hiddenMetricNotice }}
        </p>
        <el-form-item label="分析维度">
          <el-checkbox-group v-model="widgetForm.dimensions" class="dimension-checks">
            <el-checkbox-button v-for="d in wizardDimOptions" :key="d.code" :label="d.code">
              {{ d.name }}
            </el-checkbox-button>
          </el-checkbox-group>
          <p class="form-help">{{ wizardDimHint }}</p>
        </el-form-item>
        <div class="form-row">
          <el-form-item label="宽度" class="row-item"><el-select v-model="widgetForm.width"><el-option label="半屏（6栅格）" :value="6" /><el-option label="整行（12栅格）" :value="12" /></el-select></el-form-item>
          <el-form-item label="高度" class="row-item"><el-select v-model="widgetForm.height"><el-option label="小（2行）" :value="2" /><el-option label="中（3行）" :value="3" /><el-option label="大（4行）" :value="4" /></el-select></el-form-item>
        </div>
        <div class="form-row">
          <el-form-item label="排序" class="row-item"><el-input-number v-model="widgetForm.sortOrder" :min="0" :step="1" style="width:100%" /></el-form-item>
          <el-form-item label="跟随筛选" class="row-item"><el-switch v-model="widgetForm.followGlobalFilter" active-text="跟随顶部" inactive-text="独立筛选" /></el-form-item>
        </div>
        <div v-if="!widgetForm.followGlobalFilter" class="independent-box">
          <div class="form-row">
            <el-form-item label="独立产品" class="row-item"><el-select v-model="widgetForm.filterProductId" clearable filterable placeholder="全部产品"><el-option v-for="p in metadata.products" :key="p.productId" :label="p.productName" :value="p.productId" /></el-select></el-form-item>
            <el-form-item label="独立相机" class="row-item"><el-select v-model="widgetForm.filterCameraId" clearable filterable placeholder="全部相机"><el-option v-for="c in metadata.cameras" :key="c.cameraId" :label="cameraOptionLabel(c)" :value="c.cameraId" /></el-select></el-form-item>
          </div>
          <div class="form-row">
            <el-form-item label="独立缺陷" class="row-item"><el-select v-model="widgetForm.filterDefectType" clearable filterable placeholder="全部缺陷类型"><el-option v-for="t in defectTypeOptions" :key="t.defectType" :label="`${t.defectType}（${t.imageCount}）`" :value="t.defectType" /></el-select></el-form-item>
            <el-form-item label="独立严重度" class="row-item"><el-select v-model="widgetForm.filterSeverity" clearable placeholder="全部严重度"><el-option v-for="s in severityOptions" :key="s.value" :label="s.label" :value="s.value" /></el-select></el-form-item>
          </div>
        </div>
      </el-form>
      <div class="preview-panel">
        <div class="preview-head"><strong>实时预览</strong><span>预览使用当前全局筛选数据，保存后按图表筛选配置生效。</span></div>
        <div v-if="widgetMetric(previewWidget)==='plantOverview'" class="quality-mini-grid plant-overview-grid preview-quality">
          <div><span>检测总量</span><b>{{ number(plantOverviewFor(previewWidget).detectionTotal) }}</b></div>
          <div><span>缺陷总数</span><b class="ng">{{ number(plantOverviewFor(previewWidget).defectTotal) }}</b></div>
          <div><span>高危缺陷</span><b class="high">{{ number(plantOverviewFor(previewWidget).highDefect) }}</b><small>占比 {{ percent(plantOverviewFor(previewWidget).highRate) }}</small></div>
          <div><span>首要缺陷</span><b class="top">{{ plantOverviewFor(previewWidget).topDefectName || '—' }}</b><small>占比 {{ percent(plantOverviewFor(previewWidget).topDefectRate) }}</small></div>
          <div><span>受影响工位</span><b>{{ number(plantOverviewFor(previewWidget).affectedWorkstation) }}</b></div>
          <div><span>涉及相机</span><b>{{ number(plantOverviewFor(previewWidget).affectedCamera) }}</b></div>
          <div><span>良率</span><b class="yield">{{ plantOverviewFor(previewWidget).yieldRateAvailable === false ? '—' : percent(plantOverviewFor(previewWidget).yieldRate) }}</b><small>{{ plantOverviewFor(previewWidget).yieldRateAvailable === false ? '无良品样本' : '' }}</small></div>
          <div><span>较上一时段</span><b :class="plantCompareFor(previewWidget).cls">{{ plantCompareFor(previewWidget).text }}</b><small>{{ plantOverviewFor(previewWidget).dayOverDayLabel || '等长窗口环比' }}</small></div>
        </div>
        <div v-else-if="widgetMetric(previewWidget)==='quality'" class="quality-mini-grid preview-quality">
          <div><span>检测总数</span><b>{{ number(summary.kpi.totalCount) }}</b></div>
          <div><span>OK数</span><b class="ok">{{ number(summary.kpi.okCount) }}</b></div>
          <div><span>NG数</span><b class="ng">{{ number(summary.kpi.ngCount) }}</b></div>
          <div><span>良率</span><b class="yield">{{ summary.kpi.yieldRateAvailable === false ? '—' : percent(summary.kpi.yieldRate) }}</b></div>
        </div>
        <div v-else-if="isChartWidget(previewWidget)" class="preview-chart-wrap"><div v-if="hasChartData(previewWidget)" ref="previewChartRef" class="preview-chart"></div><EmptyState v-else title="暂无预览数据" text="当前筛选条件下没有可绘制的数据。" /></div>
        <div v-else-if="widgetMetric(previewWidget)==='defectPivot'" class="table-wrap preview-table">
          <el-table :data="pivotRowsFor(previewWidget).slice(0,3)" size="small" border><el-table-column prop="productName" label="产品" min-width="120" fixed="left" /><el-table-column v-for="c in pivotColumnsFor(previewWidget).slice(0,6)" :key="c.defectTypeId" :prop="String(c.defectTypeId)" :label="c.defectName" min-width="120" align="center"><template #default="{ row }">{{ number(row[c.defectTypeId] || 0) }}</template></el-table-column></el-table>
        </div>
        <EmptyState v-else title="该类型暂无图形预览" text="保存后可在看板中查看完整数据。" />
      </div>
      <template #footer>
        <el-button :disabled="savingWidget" @click="widgetDialogVisible=false">取消</el-button>
        <button class="primary-save-btn" type="button" :disabled="savingWidget" @click.prevent.stop="requestSaveWidget">
          保存
        </button>
      </template>
    </el-dialog>

    <el-dialog v-model="widgetSaveConfirmVisible" class="analytics-config-dialog save-confirm-dialog" :title="pendingWidgetSave?.isEditing ? '确认保存图表修改' : '确认新增图表'" width="520px" append-to-body destroy-on-close>
      <div class="save-confirm-panel">
        <div class="save-confirm-icon">!</div>
        <div>
          <h3>{{ pendingWidgetSave?.isEditing ? '保存后将立即刷新当前看板' : '新增后将立即刷新当前看板' }}</h3>
          <p>
            图表名称：<b>{{ pendingWidgetSave?.widgetName || '-' }}</b>
          </p>
          <p>
            图表类型：<b>{{ widgetTypeText(pendingWidgetSave?.payload || {}) }}</b>
            ；统计指标：<b>{{ metricLabel(pendingWidgetSave?.payload?.metricJson?.metric) }}</b>
          </p>
          <p class="risk-tip">确认后会写入图表配置，并重新加载看板模板、图表数据和图表渲染结果。</p>
        </div>
      </div>
      <template #footer>
        <el-button :disabled="savingWidget" @click="widgetSaveConfirmVisible=false">取消</el-button>
        <el-button type="primary" :loading="savingWidget" @click="confirmSaveWidget">确认保存并刷新</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="widgetDeleteConfirmVisible" class="analytics-config-dialog save-confirm-dialog" title="确认删除图表" width="520px" append-to-body destroy-on-close>
      <div class="save-confirm-panel delete-confirm-panel">
        <div class="save-confirm-icon danger">!</div>
        <div>
          <h3>删除后将立即刷新当前看板</h3>
          <p>
            图表名称：<b>{{ pendingWidgetDelete?.widgetName || '-' }}</b>
          </p>
          <p>
            图表类型：<b>{{ widgetTypeText(pendingWidgetDelete || {}) }}</b>
            ；统计指标：<b>{{ metricLabel(widgetMetric(pendingWidgetDelete || {})) }}</b>
          </p>
          <p class="risk-tip danger">确认后该图表会从当前看板移除，历史检测数据不受影响；如误删，需要重新新增图表。</p>
        </div>
      </div>
      <template #footer>
        <el-button :disabled="deletingWidget" @click="widgetDeleteConfirmVisible=false">取消</el-button>
        <el-button type="danger" :loading="deletingWidget" @click="confirmDeleteWidget">确认删除并刷新</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="dashboardDialogVisible" class="analytics-config-dialog" :title="editingDashboardId ? '编辑看板模板' : '新建看板模板'" width="520px" destroy-on-close>
      <el-form :model="dashboardForm" label-width="100px">
        <el-form-item label="模板名称" required><el-input v-model="dashboardForm.dashboardName" placeholder="例如：杭州工厂质量日报" /></el-form-item>
        <el-form-item label="模板范围"><el-select v-model="dashboardForm.scopeType" style="width:100%"><el-option label="工厂模板" value="FACTORY" /><el-option label="个人模板" value="USER" /><el-option label="全局模板" value="GLOBAL" /></el-select></el-form-item>
        <el-form-item label="默认模板"><el-switch v-model="dashboardForm.isDefault" active-text="是" inactive-text="否" /></el-form-item>
      </el-form>
      <template #footer><el-button @click="dashboardDialogVisible=false">取消</el-button><el-button type="primary" :loading="savingDashboard" @click="saveDashboard">保存</el-button></template>
    </el-dialog>

    <el-dialog v-model="dashboardCopyDialogVisible" class="analytics-config-dialog" :title="dashboardCopyMode === 'saveAs' ? '另存为看板模板' : '复制看板模板'" width="520px" destroy-on-close>
      <el-form :model="dashboardCopyForm" label-width="100px">
        <el-form-item label="模板名称" required><el-input v-model="dashboardCopyForm.dashboardName" placeholder="请输入新模板名称" /></el-form-item>
        <el-form-item label="模板范围"><el-select v-model="dashboardCopyForm.scopeType" style="width:100%"><el-option label="工厂模板" value="FACTORY" /><el-option label="个人模板" value="USER" /><el-option label="全局模板" value="GLOBAL" /></el-select></el-form-item>
        <el-form-item label="设为默认"><el-switch v-model="dashboardCopyForm.isDefault" active-text="是" inactive-text="否" /></el-form-item>
      </el-form>
      <template #footer><el-button @click="dashboardCopyDialogVisible=false">取消</el-button><el-button type="primary" :loading="savingDashboard" @click="saveDashboardCopy">保存副本</el-button></template>
    </el-dialog>

    <el-dialog v-model="aggregationTaskDialogVisible" class="analytics-config-dialog aggregation-dialog" title="日聚合任务与夜间配置" width="980px" destroy-on-close @opened="loadAggregationJobPage">
      <section class="schedule-config-card" v-loading="aggregationScheduleLoading">
        <div class="schedule-title">
          <div><h3>夜间自动执行配置</h3><p>开启后，系统每天到达设定时间会自动补算最近 N 天日聚合，用于大范围报表加速。</p></div>
          <el-switch v-model="aggregationSchedule.enabled" active-text="开启" inactive-text="关闭" />
        </div>
        <div class="form-row">
          <el-form-item label="执行时间" class="row-item"><el-time-picker v-model="aggregationSchedule.scheduleTime" format="HH:mm" value-format="HH:mm" placeholder="选择时间" style="width:100%" /></el-form-item>
          <el-form-item label="补算天数" class="row-item"><el-input-number v-model="aggregationSchedule.lookbackDays" :min="1" :max="365" style="width:100%" /></el-form-item>
        </div>
        <div class="schedule-footer">
          <span>最近执行：{{ aggregationSchedule.lastRunDate || '暂无' }}；最近任务：{{ aggregationSchedule.lastJobId ? '#'+aggregationSchedule.lastJobId : '暂无' }}</span>
          <el-button type="primary" :loading="aggregationScheduleLoading" @click="saveAggregationSchedule">保存定时配置</el-button>
        </div>
      </section>
      <section class="job-table-card">
        <div class="job-table-head">
          <div><h3>聚合任务列表</h3><p>失败任务可展开查看错误详情，并一键重试原时间范围。</p></div>
          <div class="job-toolbar">
            <el-select v-model="aggregationJobStatus" clearable placeholder="全部状态" style="width:140px" @change="loadAggregationJobPage">
              <el-option label="RUNNING" value="RUNNING" />
              <el-option label="SUCCESS" value="SUCCESS" />
              <el-option label="FAILED" value="FAILED" />
              <el-option label="SKIPPED（源表空）" value="SKIPPED" />
            </el-select>
            <el-button plain :loading="aggregationJobLoading" @click="loadAggregationJobPage">刷新</el-button>
          </div>
        </div>
        <el-table :data="aggregationJobPage.records" border size="small" v-loading="aggregationJobLoading">
          <el-table-column type="expand">
            <template #default="{ row }">
              <div class="job-detail">
                <p><b>错误详情：</b>{{ row.errorDetail || row.message || '暂无错误详情' }}</p>
                <p><b>触发来源：</b>{{ triggerSourceText(row.triggerSource) }}；<b>重试来源：</b>{{ row.retryFromJobId ? '#'+row.retryFromJobId : '-' }}</p>
              </div>
            </template>
          </el-table-column>
          <el-table-column prop="jobId" label="任务ID" width="90" />
          <el-table-column prop="status" label="状态" width="110">
            <template #default="{ row }"><el-tag :type="jobTagType(row.status)">{{ row.status }}</el-tag></template>
          </el-table-column>
          <el-table-column label="日期范围" min-width="180">
            <template #default="{ row }">{{ row.startDate || '-' }} ~ {{ row.endDate || '-' }}</template>
          </el-table-column>
          <el-table-column prop="triggerSource" label="来源" width="110">
            <template #default="{ row }">{{ triggerSourceText(row.triggerSource) }}</template>
          </el-table-column>
          <el-table-column prop="qualityRows" label="质量行数" width="100" />
          <el-table-column prop="defectRows" label="缺陷行数" width="100" />
          <el-table-column prop="message" label="结果说明" min-width="180" show-overflow-tooltip />
          <el-table-column label="操作" width="120" fixed="right">
            <template #default="{ row }"><el-button v-if="row.status === 'FAILED'" size="small" type="primary" plain @click="retryJob(row)">重试</el-button><span v-else class="muted">-</span></template>
          </el-table-column>
        </el-table>
        <div class="pager-row">
          <el-pagination v-model:current-page="aggregationJobPage.page" v-model:page-size="aggregationJobPage.pageSize" :total="aggregationJobPage.total" :page-sizes="[10,20,50,100]" layout="total, sizes, prev, pager, next" @size-change="loadAggregationJobPage" @current-change="loadAggregationJobPage" />
        </div>
      </section>
      <template #footer><el-button @click="aggregationTaskDialogVisible=false">关闭</el-button></template>
    </el-dialog>

    <el-dialog v-model="presentationVisible" fullscreen :show-close="false" class="presentation-dialog" destroy-on-close @opened="renderPresentationCharts" @closed="disposePresentationCharts">
      <div class="presentation-shell">
        <header class="presentation-head">
          <div><p class="eyebrow">DASHBOARD PRESENTATION</p><h2>{{ presentationTitle }}</h2><p>{{ presentationSubtitle }}</p></div>
          <div class="presentation-actions"><el-button type="primary" plain :loading="loading" @click="loadData">刷新数据</el-button><el-button v-if="presentationWidget" plain @click="presentationWidget=null; renderPresentationCharts()">返回整屏</el-button><el-button type="danger" plain @click="presentationVisible=false">退出大屏</el-button></div>
        </header>
        <section class="presentation-kpis"><div><span>检测总数</span><strong>{{ number(summary.kpi.totalCount) }}</strong></div><div><span>OK数</span><strong class="ok">{{ number(summary.kpi.okCount) }}</strong></div><div><span>NG数</span><strong class="ng">{{ number(summary.kpi.ngCount) }}</strong></div><div><span>良率</span><strong class="yield">{{ summary.kpi.yieldRateAvailable === false ? '—' : percent(summary.kpi.yieldRate) }}</strong></div><div><span>缺陷数</span><strong class="warn">{{ number(summary.kpi.defectCount) }}</strong></div></section>
        <section v-if="presentationWidgets.length" class="presentation-grid" :class="{ single: presentationWidgets.length === 1 }">
          <article v-for="w in presentationWidgets" :key="'p-'+w.widgetId" class="presentation-card" :class="widgetCardClass(w)" :style="widgetCardStyle(w)">
            <div class="presentation-card-head"><div><h3>{{ w.widgetName }}</h3><p>{{ widgetSubtitle(w) }}</p></div><el-button v-if="!presentationWidget" size="small" text type="warning" @click="presentationWidget=w; renderPresentationCharts()">单图放大</el-button></div>
            <EmptyState v-if="metricUnavailableReason(widgetMetric(w))" title="该指标在当前数据源下无意义" :text="metricUnavailableReason(widgetMetric(w))" />
            <div v-else-if="widgetMetric(w)==='plantOverview'" class="presentation-quality-grid plant-overview-grid"><div><span>检测总量</span><b>{{ number(plantOverviewFor(w).detectionTotal) }}</b></div><div><span>缺陷总数</span><b class="ng">{{ number(plantOverviewFor(w).defectTotal) }}</b></div><div><span>高危缺陷</span><b class="high">{{ number(plantOverviewFor(w).highDefect) }}</b><small>占比 {{ percent(plantOverviewFor(w).highRate) }}</small></div><div><span>首要缺陷</span><b class="top">{{ plantOverviewFor(w).topDefectName || '—' }}</b><small>占比 {{ percent(plantOverviewFor(w).topDefectRate) }}</small></div><div><span>受影响工位</span><b>{{ number(plantOverviewFor(w).affectedWorkstation) }}</b></div><div><span>涉及相机</span><b>{{ number(plantOverviewFor(w).affectedCamera) }}</b></div><div><span>良率</span><b class="yield">{{ plantOverviewFor(w).yieldRateAvailable === false ? '—' : percent(plantOverviewFor(w).yieldRate) }}</b><small>{{ plantOverviewFor(w).yieldRateAvailable === false ? '无良品样本' : '' }}</small></div><div><span>较上一时段</span><b :class="plantCompareFor(w).cls">{{ plantCompareFor(w).text }}</b><small>{{ plantOverviewFor(w).dayOverDayLabel || '等长窗口环比' }}</small></div></div>
            <div v-else-if="widgetMetric(w)==='quality'" class="presentation-quality-grid"><div><span>检测总数</span><b>{{ number(summaryFor(w).kpi.totalCount) }}</b></div><div><span>OK数</span><b class="ok">{{ number(summaryFor(w).kpi.okCount) }}</b></div><div><span>NG数</span><b class="ng">{{ number(summaryFor(w).kpi.ngCount) }}</b></div><div><span>良率</span><b class="yield">{{ summaryFor(w).kpi.yieldRateAvailable === false ? '—' : percent(summaryFor(w).kpi.yieldRate) }}</b></div></div>
            <div v-else-if="isChartWidget(w)" class="presentation-chart-wrap"><div v-if="hasChartData(w)" :ref="el=>setPresentationChartRef(w.widgetId,el)" class="presentation-echart"></div><EmptyState v-else title="暂无图表数据" text="当前筛选条件下没有可绘制的数据。" /></div>
            <div v-else-if="widgetMetric(w)==='defectPivot'" class="presentation-table-wrap"><el-table :data="pivotRowsFor(w)" size="small" border height="100%"><el-table-column prop="productName" label="产品" min-width="120" fixed="left" /><el-table-column v-for="c in pivotColumnsFor(w)" :key="c.defectTypeId" :prop="String(c.defectTypeId)" :label="c.defectName" min-width="130" align="center"><template #default="{ row }">{{ number(row[c.defectTypeId] || 0) }}</template></el-table-column></el-table></div>
            <div v-else-if="widgetMetric(w)==='mappingExceptions'" class="presentation-table-wrap"><el-table :data="summaryFor(w).mappingExceptions" size="small" border height="100%"><el-table-column prop="createTime" label="时间" width="170" /><el-table-column prop="cameraCode" label="相机编号" width="120" /><el-table-column prop="productName" label="产品" width="110" /><el-table-column prop="sourceCode" label="上报编码" width="100" /><el-table-column prop="exceptionType" label="异常类型" width="140" /><el-table-column prop="exceptionMessage" label="失败原因" min-width="220" show-overflow-tooltip /></el-table></div>
            <EmptyState v-else title="暂不支持的指标" :text="'指标 ' + widgetMetric(w) + ' 暂未接入展示组件。'" />
          </article>
        </section>
        <EmptyState v-else title="当前看板暂无图表" text="请先在配置态添加图表后再进入大屏展示。" />
      </div>
    </el-dialog>
  </div>
</template>

<script setup>
import { computed, inject, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import * as echarts from '@/utils/echarts-core'
import { ElMessage, ElMessageBox } from '@/utils/message'
import { getAnalyticsMetadata, getLineAnalyticsSummary, getDefaultDashboard, getDashboards, getDashboard, createDashboard, updateDashboard, deleteDashboard, copyDashboard, createWidget, updateWidget, deleteWidget, reorderWidgets, exportWidgetExcel, runDailyAggregation, getAggregationJobs, getAggregationSchedule, updateAggregationSchedule, queryAggregationJobs, retryAggregationJob } from '@/api/analytics'
import { getDefectImageFilterOptions } from '@/api/camera'
import EmptyState from '@/components/EmptyState.vue'
import { BRAND, NEUTRAL, SERIES, STATUS } from '@/styles/chart-palette'
import { usePageTitle } from '@/composables/usePageTitle'
// 页面标题 = 顶部页签名称（2026-12-12 统一，避免页签与页面各叫一套）
const { title: pageTitle } = usePageTitle('产线分析')

const injectedFilters = inject('filterParams', ref({}))
/** 顶部级联选中的名称（产线名/工位名）——用于「收起筛选」时的当前范围说明 */
const injectedLabels = inject('filterLabels', ref({}))
const loading = ref(false)
const dashboardLoading = ref(false)
const savingWidget = ref(false)
const deletingWidget = ref(false)
const savingDashboard = ref(false)
const aggregationRunning = ref(false)
const dashboard = ref(null)
const dashboardList = ref([])
const currentDashboardId = ref(null)

/**
 * ★ 2026-11-17 首屏重构：内置「工厂质量看板」。
 *
 * 问题：原来首屏是「看板模板下拉 + 6 个筛选 + 5 个管理按钮」，等于把配置工具当首页，
 * 用户要先选模板、再调筛选，最后才看到图 —— 厂长打开这一页应该直接看到结论。
 *
 * 做法：内置看板是**代码常量**（不可编辑、不可删除、不随上次选择漂移），
 *      widget 顺序固定为「结论优先」：总览 → 趋势 → 谁最差 → 什么缺陷 → 什么时段。
 *      用户自建模板仍在「切换看板」里，两者互不污染；想改就从下拉里选自己的模板，
 *      或点「另存为」另起一份（内置看板本身不允许原地改，避免「默认看板被改坏」）。
 */
const BUILTIN_BOARD_ID = 'builtin-quality-board'
const REMEMBER_BOARD_KEY = 'line-analytics:remember-board'
const REMEMBER_BOARD_ID_KEY = 'line-analytics:board:id'
const rememberBoard = ref(readRememberBoard())

function readRememberBoard() {
  try { return localStorage.getItem(REMEMBER_BOARD_KEY) === '1' } catch (e) { return false }
}

function builtinWidget(id, name, type, metric, dims, w, h, sort) {
  return {
    widgetId: id,
    widgetName: name,
    widgetType: type,
    metricJson: JSON.stringify({ metric }),
    dimensionJson: JSON.stringify(dims),
    filterJson: '{}',
    optionJson: '{}',
    layoutJson: JSON.stringify({ w, h }),
    followGlobalFilter: 1,
    sortOrder: sort,
    isEnabled: 1
  }
}

const BUILTIN_DASHBOARD = {
  dashboardId: BUILTIN_BOARD_ID,
  dashboardName: '工厂质量看板（默认）',
  isBuiltin: 1,
  widgets: [
    // ① 一页看清规模与风险
    builtinWidget(-1, '工厂总览', 'PLANT_OVERVIEW', 'plantOverview', ['time'], 12, 1, 10),
    // ② 趋势：在收敛还是恶化，且直接按产线拆开（跨线一眼比）
    builtinWidget(-2, '缺陷量趋势（按产线）', 'LINE', 'defectTrend', ['time', 'line'], 12, 3, 20),
    // ③ 谁最差：产线排行 + 相机定位左右并列
    builtinWidget(-3, '产线缺陷排行', 'BAR', 'defectRanking', ['line'], 6, 3, 30),
    builtinWidget(-4, '责任相机定位', 'BAR', 'cameraRanking', ['camera'], 6, 3, 40),
    // ④ 什么缺陷 / 什么时段：帕累托 + 热力
    builtinWidget(-5, '缺陷类型帕累托', 'PARETO', 'defectPareto', ['defectType'], 6, 3, 50),
    builtinWidget(-6, '时段×类型热力', 'HEATMAP', 'defectHeatmap', ['time', 'defectType'], 6, 3, 60),
    // ⑤ 近自然的节律，顺带看空档（疑似停线）
    builtinWidget(-7, '缺陷日历（近 30 天）', 'CALENDAR', 'defectCalendar', ['time'], 12, 3, 70)
  ]
}

const isBuiltinBoard = computed(() => dashboard.value?.isBuiltin === 1
  || currentDashboardId.value === BUILTIN_BOARD_ID)

/** 默认进入哪个看板：记住开关关闭时永远先看工厂质量看板（保证「默认可预期」） */
function preferredBoardId() {
  if (!rememberBoard.value) return BUILTIN_BOARD_ID
  try {
    const saved = localStorage.getItem(REMEMBER_BOARD_ID_KEY)
    if (saved && dashboardList.value.some(d => String(d.dashboardId) === saved)) return saved
  } catch (e) { /* 隐私模式忽略 */ }
  return BUILTIN_BOARD_ID
}

function toggleRememberBoard() {
  rememberBoard.value = !rememberBoard.value
  try { localStorage.setItem(REMEMBER_BOARD_KEY, rememberBoard.value ? '1' : '0') } catch (e) { /* 忽略 */ }
  ElMessage.success(rememberBoard.value
    ? '已开启：下次进入沿用当前看板'
    : '已关闭：每次进入先看工厂质量看板')
}

/** 高级筛选默认收起：首屏只留「时间范围」，其余进抽屉，减少「先配后看」 */
const advancedFilters = ref(false)

/** 收起状态下仍要让用户知道「当前按哪条产线在看」（产线来自顶部布局级联） */
const injectedLineLabel = computed(() => {
  // ★ 2026-11-17 复核修复：原实现用 metadata.cameras 找 lineName（相机对象里没有该字段）
  //   → 永远退化成「产线 11」这种 ID 文案。改为取 Layout 提供的 filterLabels.lineNames。
  const names = injectedLabels.value?.lineNames || []
  if (!names.length) {
    const ids = injectedFilters.value?.lineIds || []
    return ids.length ? `产线 ${ids.join('、')}` : '全部产线'
  }
  return names.length === 1 ? `产线 ${names[0]}` : `${names.length} 条产线：${names.join('、')}`
})

/** 「看板设置」二级菜单：把 5 个管理按钮收进来，首屏只留切换 + 刷新 */
function onBoardCommand(cmd) {
  if (cmd === 'create') return openDashboardDialog()
  if (cmd === 'edit') return openDashboardDialog(dashboard.value)
  if (cmd === 'copy') return openDashboardCopyDialog('copy')
  if (cmd === 'saveAs') return openDashboardCopyDialog('saveAs')
  if (cmd === 'present') return openPresentation()
  if (cmd === 'remember') return toggleRememberBoard()
  if (cmd === 'delete') return removeDashboard(dashboard.value)
}
const widgets = ref([])
const selectedWidget = ref(null)
const widgetDialogVisible = ref(false)
const widgetSaveConfirmVisible = ref(false)
const widgetDeleteConfirmVisible = ref(false)
const dashboardDialogVisible = ref(false)
const dashboardCopyDialogVisible = ref(false)
const editingWidgetId = ref(null)
const pendingWidgetSave = ref(null)
const pendingWidgetDelete = ref(null)
const editingDashboardId = ref(null)
const dashboardCopyMode = ref('copy')
const draggedWidgetId = ref(null)
const resizingState = ref(null)
const presentationVisible = ref(false)
const presentationWidget = ref(null)
const timeRange = ref(defaultRange())
const chartRefs = new Map()
const chartInstances = new Map()
const presentationChartRefs = new Map()
const presentationChartInstances = new Map()
const previewChartRef = ref(null)
const previewChartInstance = ref(null)
const widgetData = reactive({})
const aggregationJobs = ref([])
const aggregationTaskDialogVisible = ref(false)
const aggregationScheduleLoading = ref(false)
const aggregationJobLoading = ref(false)
const aggregationJobStatus = ref('')
const aggregationJobPage = reactive({ page: 1, pageSize: 10, total: 0, records: [] })
const aggregationSchedule = reactive({ enabled: true, scheduleTime: '02:00', lookbackDays: 7, factoryId: null, lineId: null, lastRunDate: null, lastJobId: null })

const filters = reactive({ productId: null, shiftId: null, cameraId: null, defectType: null, severity: null })
const widgetForm = reactive({ widgetName: '', widgetType: 'LINE', metric: 'trend', dimensions: [], width: 12, height: 3, sortOrder: 10, followGlobalFilter: true, filterProductId: null, filterCameraId: null, filterDefectType: null, filterSeverity: null })
const dashboardForm = reactive({ dashboardName: '', scopeType: 'FACTORY', isDefault: false })
const dashboardCopyForm = reactive({ dashboardName: '', scopeType: 'FACTORY', isDefault: false })
const metadata = reactive({ products: [], defectTypes: [], positions: [], cameras: [], shifts: [], widgetTypes: [], dimensions: [] })
const summary = reactive(normalizeSummary({}))
/** 现场实际上报的缺陷类型选项（/filter-options，带图片数）—— dim_defect_type 的标准类型与现场完全不相交 */
const defectTypeOptions = ref([])

const fallbackWidgetTypes = [
  { code: 'KPI', name: '指标卡', description: '展示产量、OK、NG、良率等核心指标' },
  { code: 'LINE', name: '趋势折线', description: '按时间展示产量、NG、良率趋势' },
  { code: 'BAR', name: '柱状图', description: '按产线、工位、相机、产品对比' },
  { code: 'STACK_BAR', name: '堆叠柱状图', description: '按缺陷类型堆叠展示' },
  { code: 'RANK', name: '排行', description: '展示 Top 缺陷/工位/相机' },
  { code: 'PIVOT', name: '透视表', description: '动态生成产品缺陷列' },
  { code: 'HEATMAP', name: '时段热力图', description: '小时×缺陷类型，定位高发时段' },
  { code: 'PIE', name: '占比饼图', description: '缺陷类型/严重度占比构成（环形图）' },
  { code: 'CALENDAR', name: '日历热力图', description: '按自然日看缺陷量的节律与空档' }
]
const fallbackDimensions = [
  { code: 'time', name: '时间' }, { code: 'line', name: '产线' }, { code: 'workstation', name: '工位' }, { code: 'camera', name: '相机' }, { code: 'product', name: '产品' }, { code: 'defectType', name: '缺陷类型' }, { code: 'shift', name: '班次' }
]

/**
 * 严重度选项（★ 2026-11-04 中文显示）。
 *
 * 原来两处筛选器（顶部全局筛选 + 图表独立筛选）都直接硬编码
 * `<el-option label="HIGH" value="HIGH" />`，
 * 界面把 HIGH / MEDIUM / LOW 三个英文枚举裸露给现场用户。
 * 现场是中文环境，应显示「高危 / 中等 / 轻微」，
 * **value 保持英文不变** —— 后端 severity 字段存的就是英文枚举。
 */
const severityOptions = [
  { label: '高危', value: 'HIGH' },
  { label: '中等', value: 'MEDIUM' },
  { label: '轻微', value: 'LOW' }
]
const severityText = (v) => severityOptions.find(o => o.value === String(v || '').toUpperCase())?.label || v || '-'
const metricOptions = [
  { label: '工厂总览（厂长视角）', value: 'plantOverview' },
  { label: '核心质量指标', value: 'quality' },
  { label: '30分钟质量趋势', value: 'trend' },
  { label: '缺陷发生趋势', value: 'defectTrend' },
  { label: '缺陷类型帕累托', value: 'defectPareto' },
  { label: '缺陷类型排行', value: 'defectRanking' },
  { label: '缺陷严重度构成', value: 'severityDistribution' },
  { label: '缺陷严重度堆叠', value: 'stackDefectBySeverity' },
  { label: '责任工位定位', value: 'stationRanking' },
  { label: '责任相机定位', value: 'cameraRanking' },
  { label: '产品缺陷透视表', value: 'defectPivot' },
  { label: '映射异常明细', value: 'mappingExceptions' },
  { label: '时段×类型热力图', value: 'defectHeatmap' },
  { label: '班次缺陷对比', value: 'shiftCompare' },
  { label: '缺陷类型占比', value: 'defectTypeShare' },
  { label: '日缺陷日历', value: 'defectCalendar' }
]
/**
 * ★ 2026-11-15 P1：按数据源隐藏「物理上无意义」的指标入口。
 *
 * 缺陷图片通道只上报缺陷图、不记录产品与良品样本，所以：
 *   · quality        → OK/良率恒不可算（显示「—」或 0%，误导现场）；
 *   · defectPivot    → 产品维是假数据（图片表无产品列）；
 *   · severityDistribution / stackDefectBySeverity → 设备端 severity 恒 HIGH，
 *                      构成图永远 100% 一根，没有任何信息量；
 *   · mappingExceptions → 映射异常来自 fact_inspection_mapping_exception（批量上报通道），现场恒空。
 * 「不让勾」比「勾了没用」更诚实：入口直接不出现，已配置的老图表原位给出一条原因说明。
 */
const IMAGE_UNSUPPORTED_METRICS = {
  quality: '图片通道无良品样本，OK/良率不可计算',
  defectPivot: '图片事实表不记录产品，产品透视无数据源',
  severityDistribution: '设备端 severity 恒为 HIGH，构成图无区分度',
  stackDefectBySeverity: '设备端 severity 恒为 HIGH，堆叠无区分度',
  mappingExceptions: '映射异常属于批量上报通道，现场恒为空'
}
const visibleMetricOptions = computed(() => isDefectImageSource.value
  ? metricOptions.filter(m => !IMAGE_UNSUPPORTED_METRICS[m.value])
  : metricOptions)
const hiddenMetricNotice = computed(() => isDefectImageSource.value
  ? Object.entries(IMAGE_UNSUPPORTED_METRICS).map(([, reason]) => reason).join('；')
  : '')
/** 某指标在当前数据源下不可用的原因（可用返回空串）——已配置的老图表据此显示说明而不是空白图 */
function metricUnavailableReason(m) {
  if (!isDefectImageSource.value) return ''
  return IMAGE_UNSUPPORTED_METRICS[m] || ''
}
const widgetPresets = [
  { key: 'plantOverview', name: '工厂总览', description: '厂长视角：规模、风险等级、首要缺陷', widgetType: 'KPI', metric: 'plantOverview', dimensions: ['time'], width: 12, height: 1 },
  { key: 'defectPareto', name: '缺陷帕累托', description: '累计占比定位主要矛盾（80/20）', widgetType: 'BAR', metric: 'defectPareto', dimensions: ['defectType'], width: 8, height: 3 },
  { key: 'severityDist', name: '严重度构成', description: '高/中/低缺陷占比，看风险等级', widgetType: 'STACK_BAR', metric: 'severityDistribution', dimensions: ['severity'], width: 4, height: 3 },
  { key: 'defectTrend', name: '缺陷趋势', description: '问题是在收敛还是在恶化', widgetType: 'LINE', metric: 'defectTrend', dimensions: ['time'], width: 12, height: 3 },
  { key: 'qualityTrend', name: '质量趋势', description: '看总量、NG和良率随时间变化', widgetType: 'LINE', metric: 'trend', dimensions: ['time'], width: 12, height: 3 },
  { key: 'defectTop', name: '缺陷排行', description: '快速定位高发缺陷类型', widgetType: 'RANK', metric: 'defectRanking', dimensions: ['defectType'], width: 6, height: 3 },
  { key: 'stationTop', name: '工位异常', description: '定位 NG 最高的工位', widgetType: 'BAR', metric: 'stationRanking', dimensions: ['workstation'], width: 6, height: 3 },
  { key: 'productPivot', name: '产品缺陷矩阵', description: '按产品动态展开缺陷列', widgetType: 'PIVOT', metric: 'defectPivot', dimensions: ['product', 'defectType'], width: 12, height: 4 },
  { key: 'defectHeatmap', name: '时段热力图', description: '小时×缺陷类型，定位高发时段', widgetType: 'HEATMAP', metric: 'defectHeatmap', dimensions: ['time', 'defectType'], width: 12, height: 4 },
  { key: 'shiftCompare', name: '班次对比', description: '白班/夜班各类型缺陷对比', widgetType: 'BAR', metric: 'shiftCompare', dimensions: ['shift', 'defectType'], width: 6, height: 3 },
  { key: 'defectTypeShare', name: '类型占比', description: '缺陷类型构成（环形占比）', widgetType: 'PIE', metric: 'defectTypeShare', dimensions: ['defectType'], width: 6, height: 3 },
  { key: 'defectCalendar', name: '日缺陷日历', description: '按天看缺陷量的节律与空档', widgetType: 'CALENDAR', metric: 'defectCalendar', dimensions: ['time'], width: 12, height: 3 },
  { key: 'lineTrendCompare', name: '产线对比', description: '缺陷量趋势按产线拆分，跨线看谁在恶化', widgetType: 'LINE', metric: 'defectTrend', dimensions: ['time', 'line'], width: 12, height: 3 },
  { key: 'lineTypeCompare', name: '产线缺陷排行', description: '按产线分组统计缺陷数，跨线横向排名', widgetType: 'BAR', metric: 'defectRanking', dimensions: ['line'], width: 6, height: 3 }
]

const widgetTypes = computed(() => metadata.widgetTypes.length ? metadata.widgetTypes : fallbackWidgetTypes)
const dimensions = computed(() => metadata.dimensions.length ? metadata.dimensions : fallbackDimensions)
/**
 * ★ 2026-11-14 维度生效：向导里只展示当前指标「真正会影响数据」的维度组合。
 * 之前 10 个维度随便勾、勾了不改数据，比不让勾更伤信任。
 *  - 趋势类（trend/defectTrend）：时间（横轴）+ 一个拆分维（相机/工位/缺陷类型/班次/严重度）→ 多序列折线
 *  - 排行类（defectRanking/defectPareto/stationRanking/cameraRanking）：单一分组维
 *  - 热力图 / 班次对比：维度固定（时间×类型 / 班次×类型），不再提供勾选
 *  - 其余指标：暂不支持维度切换，只给默认组合
 */
const DIM_NAME = { time: '时间', line: '产线', workstation: '工位', camera: '相机', product: '产品', defectType: '缺陷类型', shift: '班次', severity: '严重度' }
const wizardDimOptions = computed(() => {
  const m = widgetForm.metric
  const pick = codes => codes.map(c => ({ code: c, name: DIM_NAME[c] || c }))
  if (m === 'trend' || m === 'defectTrend') return pick(['time', 'line', 'camera', 'workstation', 'defectType', 'shift', 'severity'])
  // ★ 2026-11-15 P1：defectRanking / defectPareto 的 dim 真正参与 SQL（按维度分组）；
  //   stationRanking / cameraRanking 在 SQL 里固定按工位/相机分组，勾别的维度不会改变数据，
  //   所以只保留它自己的维度 —— 与「不让勾」相比，「勾了没变」才是真正伤信任的那个。
  if (m === 'defectRanking' || m === 'defectPareto') return pick(['defectType', 'line', 'camera', 'workstation', 'shift', 'severity'])
  if (m === 'stationRanking') return pick(['workstation'])
  if (m === 'cameraRanking') return pick(['camera'])
  if (m === 'defectHeatmap') return pick(['time', 'defectType'])
  if (m === 'shiftCompare') return pick(['shift', 'defectType'])
  if (m === 'defectTypeShare') return pick(['defectType'])
  if (m === 'defectCalendar') return pick(['time'])
  return pick(['time'])
})
const wizardDimHint = computed(() => {
  const m = widgetForm.metric
  if (m === 'trend' || m === 'defectTrend') return '勾「时间」画时间趋势；再勾一个维度（产线/相机/工位/缺陷类型/班次/严重度）即按该维度拆成多条线（取第一个勾选的拆分维）。勾「产线」可做跨产线对比。'
  if (m === 'defectRanking' || m === 'defectPareto') return '勾选的维度就是排行/帕累托的分组依据（默认分组为该指标的固有维度，勾它=默认行为）。'
  if (m === 'stationRanking') return '该指标固定按「工位」分组。想看其他维度对比，请改用「缺陷类型排行」并切换到目标维度。'
  if (m === 'cameraRanking') return '该指标固定按「相机」分组。想看其他维度对比，请改用「缺陷类型排行」并切换到目标维度。'
  if (m === 'defectHeatmap') return '热力图维度固定为「时间 × 缺陷类型」，无需选择。'
  if (m === 'shiftCompare') return '班次对比维度固定为「班次 × 缺陷类型」，无需选择。'
  if (m === 'defectTypeShare') return '占比图横轴固定为缺陷类型（按当前筛选范围计算构成）。'
  if (m === 'defectCalendar') return '日历图横轴固定为自然日，跨月会自动滚动展示。'
  return '该指标的维度暂不支持切换，图表按默认口径统计。'
})
/**
 * ★ 2026-11-17 复核修复：候选相机必须覆盖**所有**所选产线/工位。
 *   旧实现只取 lineIds[0] / stationIds[0] → 多选 ZK09+ZK06 时下拉里只有 ZK09 的相机，
 *   若此前选过 ZK06 的相机，值会「悬空」（选项不存在）而请求仍带着它 → 统计恒为空。
 */
const filteredCameras = computed(() => {
  const f = injectedFilters.value || {}
  const lineIds = (f.lineIds || []).map(String)
  const stationIds = (f.stationIds || []).map(String)
  return metadata.cameras.filter(c =>
    (!lineIds.length || lineIds.includes(String(c.lineId))) &&
    (!stationIds.length || stationIds.includes(String(c.workstationId)))
  )
})
const filteredDefectTypes = computed(() => metadata.defectTypes.filter(d => !filters.productId || !d.productId || String(d.productId) === String(filters.productId)))
const visibleWidgets = computed(() => widgets.value.filter(w => Number(w.isEnabled ?? 1) === 1).slice().sort(widgetSort))
const presentationWidgets = computed(() => presentationWidget.value ? [presentationWidget.value] : visibleWidgets.value)
const presentationTitle = computed(() => presentationWidget.value ? presentationWidget.value.widgetName : (dashboard.value?.dashboardName || '默认产线统计看板'))
const presentationSubtitle = computed(() => presentationWidget.value ? widgetSubtitle(presentationWidget.value) : '只展示当前看板已配置图表，适合会议复盘、现场巡检和大屏投放。')
const lastAggregationJob = computed(() => aggregationJobs.value[0] || null)
const previewWidget = computed(() => ({ widgetId: '__preview', widgetName: widgetForm.widgetName || '预览图表', widgetType: widgetForm.widgetType, metricJson: { metric: widgetForm.metric }, layoutJson: { w: widgetForm.width, h: widgetForm.height }, followGlobalFilter: 1, sortOrder: widgetForm.sortOrder, isEnabled: 1 }))

/**
 * ★ 2026-11-17 复核修复：
 *   ① 切产线/工位后，已选相机可能已不属于新范围 → 请求 (lineId=新线, cameraId=旧线相机) 恒空。
 *      这是现场「多选几次产线数据就空了」的第二个根因（第一个是多选参数只取第一条）。
 *      这里在筛选变化时主动清除悬空相机并提示一次，避免用户对着空页面猜。
 *   ② 只有**工厂**变化才重置看板模板；切产线不该把用户自己选的模板丢掉。
 */
watch(() => injectedFilters.value, async (next, prev) => {
  pruneStaleCameraFilter()
  if (String(next?.factoryId || '') !== String(prev?.factoryId || '')) currentDashboardId.value = null
  await loadDashboards(); await loadDashboard(); await loadData()
}, { deep: true })

let staleCameraNoticeAt = 0
function pruneStaleCameraFilter() {
  if (!filters.cameraId || !metadata.cameras.length) return
  if (filteredCameras.value.some(c => String(c.cameraId) === String(filters.cameraId))) return
  const cam = metadata.cameras.find(c => String(c.cameraId) === String(filters.cameraId))
  const label = cam?.cameraName || cam?.cameraCode || filters.cameraId
  filters.cameraId = null
  if (Date.now() - staleCameraNoticeAt > 10000) {
    staleCameraNoticeAt = Date.now()
    ElMessage.warning('已清除相机筛选「' + label + '」：该相机不属于当前所选产线/工位，保留会让统计恒为空')
  }
}
watch([visibleWidgets, () => summary.trend, () => summary.defectRanking, () => summary.defectPareto, () => summary.severityDistribution, () => summary.defectTrend, () => summary.stationRanking, () => summary.cameraRanking, () => summary.defectPivot, () => summary.hourlyHeatmap, () => summary.shiftCompare, () => summary.dailyCalendar], () => renderAllCharts(), { deep: true })
watch([() => widgetDialogVisible.value, () => widgetForm.widgetType, () => widgetForm.metric, () => widgetForm.width, () => widgetForm.height, () => summary.trend, () => summary.defectRanking, () => summary.defectPareto, () => summary.severityDistribution, () => summary.defectTrend, () => summary.stationRanking, () => summary.cameraRanking, () => summary.dailyCalendar], () => renderPreviewChart(), { deep: true })

/**
 * ★ 2026-11-22 页面打开效率：首屏请求并行化。
 *   旧链路 metadata → dashboards → dashboard → summary 全串行，首屏接口
 *   往返 4~5 跳。全局 summary（最重的一跳）不依赖元数据/看板，与看板链
 *   并行发出；loadDashboard 尾部自带 loadWidgetData + renderAllCharts，
 *   看板就绪后 widget 数据与图表自然补齐，无需额外调用。
 */
onMounted(async () => { restoreRangePreset(); const dashChain=(async()=>{ await loadMetadata(); loadDefectTypeOptions(); await loadDashboards(); await loadDashboard() })(); const summaryTask=loadData().catch(()=>{}); await dashChain; await summaryTask; await loadAggregationJobs(); await loadAggregationSchedule(); window.addEventListener('resize', resizeCharts) })
onBeforeUnmount(() => { window.removeEventListener('resize', resizeCharts); window.removeEventListener('mousemove', onResizeMove); window.removeEventListener('mouseup', endResize); chartInstances.forEach(i => i.dispose()); chartInstances.clear(); disposePresentationCharts(); disposePreviewChart() })

async function loadMetadata(){ try{ const data=(await getAnalyticsMetadata()).data?.data||{}; Object.assign(metadata,{products:data.products||[],defectTypes:data.defectTypes||[],positions:data.positions||[],cameras:data.cameras||[],shifts:data.shifts||[],widgetTypes:data.widgetTypes||[],dimensions:data.dimensions||[]}) }catch(e){ ElMessage.error('加载统计元数据失败：'+errorMessage(e)) } }
/** 现场实际类型选项（带图片数）。失败置空不阻塞 —— 选项为空时下拉只是没有候选项 */
async function loadDefectTypeOptions(){ try{ const data=(await getDefectImageFilterOptions()).data?.data||{}; defectTypeOptions.value=data.defectTypes||[] }catch{ defectTypeOptions.value=[] } }
async function loadDashboards(){ const f=injectedFilters.value||{}; let remote=[]; try{ remote=(await getDashboards({factoryId:f.factoryId||undefined})).data?.data||[] }catch(e){ remote=[]; ElMessage.warning('看板模板列表加载失败，已回退到内置「工厂质量看板（默认）」：'+errorMessage(e)) } dashboardList.value=[{dashboardId:BUILTIN_BOARD_ID,dashboardName:'工厂质量看板（默认）'},...remote]; if(!currentDashboardId.value) currentDashboardId.value=preferredBoardId() }
async function loadDashboard(){ dashboardLoading.value=true; try{ let data; if(currentDashboardId.value===BUILTIN_BOARD_ID){ data=JSON.parse(JSON.stringify(BUILTIN_DASHBOARD)) } else { const f=injectedFilters.value||{}; const res=currentDashboardId.value?await getDashboard(currentDashboardId.value):await getDefaultDashboard({factoryId:f.factoryId||undefined}); data=res.data?.data||{} } dashboard.value=data; currentDashboardId.value=data.dashboardId||null; widgets.value=data.widgets||[]; selectedWidget.value=widgets.value[0]||null; if(rememberBoard.value&&data.dashboardId){ try{ localStorage.setItem(REMEMBER_BOARD_ID_KEY,String(data.dashboardId)) }catch(e){ /* 忽略 */ } } await nextTick(); await loadWidgetData(); renderAllCharts() }catch(e){ widgets.value=[]; ElMessage.error('加载动态看板失败：'+errorMessage(e)) }finally{ dashboardLoading.value=false } }
async function loadDashboardById(id){ currentDashboardId.value=id; await loadDashboard() }
async function refreshDashboard(){ await loadDashboards(); await loadDashboard() }
/**
 * ★ 2026-11-17 连续切换筛选的竞态守卫。
 * 现场实测：快速切换产线几次后页面全空 —— 旧请求（无筛选/上一条产线）响应比新请求晚到，
 * 把新数据覆盖回旧结果（甚至清空）。用单调递增序号标记「最新一次加载」，
 * 过期响应一律丢弃，不写 summary / widgetData / loading。
 */
let dataSeq = 0
async function loadData(){ const seq=++dataSeq; loading.value=true; try{ const data=(await getLineAnalyticsSummary(globalParams())).data?.data||{}; if(seq!==dataSeq) return; Object.assign(summary,normalizeSummary(data)); await loadWidgetData(seq); if(seq!==dataSeq) return; await nextTick(); renderAllCharts() }catch(e){ if(seq!==dataSeq) return; Object.assign(summary,normalizeSummary({})); ElMessage.error('加载产线统计失败：'+errorMessage(e)) }finally{ if(seq===dataSeq) loading.value=false } }
/** @param seq 竞态守卫：调用方传入本次加载的序号，过期响应不写 widgetData */
async function loadWidgetData(seq=dataSeq){ const independent=visibleWidgets.value.filter(w=>Number(w.followGlobalFilter??1)!==1||!!splitDimOf(w)); const alive=new Set(independent.map(w=>String(w.widgetId))); if(seq===dataSeq){ Object.keys(widgetData).forEach(k=>{if(!alive.has(k)) delete widgetData[k]}) } await Promise.all(independent.map(async w=>{ try{ const d=normalizeSummary((await getLineAnalyticsSummary(widgetParams(w))).data?.data||{}); if(seq!==dataSeq) return; widgetData[w.widgetId]=d }catch{ if(seq!==dataSeq) return; widgetData[w.widgetId]=normalizeSummary({}) } })) }
function normalizeSummary(data){ return {hourlyHeatmapTotalCombos:data.hourlyHeatmapTotalCombos||0,hourlyHeatmapTruncated:data.hourlyHeatmapTruncated===true,hourlyHeatmapTruncatedCount:data.hourlyHeatmapTruncatedCount||0,shiftCompareTotalTypes:data.shiftCompareTotalTypes||0,shiftCompareTruncated:data.shiftCompareTruncated===true,shiftCompareTruncatedCount:data.shiftCompareTruncatedCount||0,aggregationLevel:data.aggregationLevel||'30M',aggregationMessage:data.aggregationMessage||'',aggregationThresholdDays:data.aggregationThresholdDays||3,dataSource:data.dataSource||'AGGREGATION',dataSourceMessage:data.dataSourceMessage||'',ignoredFilters:data.ignoredFilters||[],ignoredFilterMessage:data.ignoredFilterMessage||'',trendGranularity:data.trendGranularity||'HOUR',kpi:data.kpi||{},trend:data.trend||[],defectRanking:data.defectRanking||[],stationRanking:data.stationRanking||[],cameraRanking:data.cameraRanking||[],defectPivot:data.defectPivot||[],mappingExceptions:data.mappingExceptions||[],severityDistribution:data.severityDistribution||[],defectPareto:data.defectPareto||[],plantOverview:data.plantOverview||{},defectTrend:data.defectTrend||[],hourlyHeatmap:data.hourlyHeatmap||[],shiftCompare:data.shiftCompare||[],dailyCalendar:data.dailyCalendar||[],shiftNames:data.shiftNames||{}} }
const isDefectImageSource = computed(() => summary.dataSource === 'DEFECT_IMAGE')
/**
 * 空结果说明（返回空串表示不提示）。
 * 只有「确实查出 0 条」才提示 —— 加载中、首屏未请求、接口报错都不提示，避免误报。
 */
const zeroResultTip = computed(() => {
  if (loading.value) return ''
  if (Number(summary.kpi?.totalCount || 0) > 0) return ''
  if (!summary.dataSource) return ''
  const range = [timeRange.value?.[0], timeRange.value?.[1]].filter(Boolean).map(t => String(t).slice(0, 16)).join(' ~ ')
  const scope = injectedLineLabel.value
  const cam = filters.cameraId ? '（含相机筛选）' : ''
  return `时间范围 ${range || '未设置'}，${scope}${cam}。若刚切换过产线，可先看「近7天」；仍有疑问请核对顶部产线/工位选择。`
})
function plantOverviewFor(w){ const d=summaryFor(w); return d.plantOverview||{} }
/** 环比格（plantOverview widget）：缺陷上升红、下降绿、不可计算灰 */
function plantCompareFor(w){ const d=summaryFor(w).plantOverview||{}; const v=d.dayOverDayRate; if(v===null||v===undefined) return {text:'—',cls:''}; const n=Number(v); return {text:(n>0?'+':'')+Number(n.toFixed(2))+'%',cls:n>0?'ng':'ok'} }
/**
 * ★ 2026-11-17 多产线：顶部级联可多选产线，旧实现只取 lineIds[0]
 *   →「选了 ZK09+ZK06，相机排行只有 ZK09」。多选时改传 lineIds（逗号分隔，
 *   后端 2026-11-17 起按 line_id IN 汇总）；单选保持 lineId，口径不变。
 */
function globalParams(){ const f=injectedFilters.value||{}; const lineIds=f.lineIds||[]; const stationIds=f.stationIds||[]; return {startTime:timeRange.value?.[0],endTime:timeRange.value?.[1],factoryId:f.factoryId||undefined,lineId:lineIds[0]||undefined,lineIds:lineIds.length>1?lineIds.join(','):undefined,workstationId:stationIds[0]||undefined,workstationIds:stationIds.length>1?stationIds.join(','):undefined,productId:filters.productId||undefined,shiftId:filters.shiftId||undefined,cameraId:filters.cameraId||undefined,defectType:filters.defectType||undefined,severity:filters.severity||undefined} }
/**
 * ★ 2026-11-17 修复「带拆分维的图表无视顶部产线筛选」：
 *   内置「产线缺陷排行」「缺陷量趋势（按产线）」走独立请求，旧 widgetParams
 *   只读图表自身 filterJson（内置看板恒为 '{}'）→ 选了 ZK09 它仍画全部产线，
 *   与旁边遵守筛选的图表自相矛盾，看起来像「选产线后数据丢了」。
 *   现在以注入的全局筛选为基线，图表独立筛选（filterJson）非空时覆盖。
 */
function widgetParams(w){ const f=parseJsonField(w?.filterJson,{}); const inj=injectedFilters.value||{}; const injLineIds=inj.lineIds||[]; const injStationIds=inj.stationIds||[]; const baseLineId=f.lineId||injLineIds[0]||undefined; const baseStationId=f.workstationId||injStationIds[0]||undefined; return {startTime:timeRange.value?.[0],endTime:timeRange.value?.[1],factoryId:f.factoryId||inj.factoryId||undefined,lineId:baseLineId,lineIds:(!f.lineId&&injLineIds.length>1)?injLineIds.join(','):undefined,workstationId:baseStationId,workstationIds:(!f.workstationId&&injStationIds.length>1)?injStationIds.join(','):undefined,productId:f.productId||undefined,shiftId:f.shiftId||undefined,cameraId:f.cameraId||undefined,defectType:f.defectType||undefined,severity:f.severity||undefined,dim:splitDimOf(w)||undefined} }
/**
 * ★ 2026-11-14 维度生效：从 dimensionJson 推导拆分维度（dim 参数）。
 * 趋势类指标：第一个非时间维 = 序列拆分依据（不选 = 单序列，与旧版一致）。
 * 排行类指标：选中的维度就是分组依据；与该指标默认分组一致时不传（走原逻辑）。
 */
function splitDimOf(w){
  const m=widgetMetric(w)
  // 维度固定的指标不需要拆分参数（它们自带固有分组）
  if(m==='defectHeatmap'||m==='shiftCompare'||m==='defectTypeShare'||m==='defectCalendar') return ''
  const dims=parseJsonField(w?.dimensionJson,null)
  const arr=Array.isArray(dims)?dims:defaultDimensionsByMetric(m)
  // stationRanking/cameraRanking 在 SQL 里固定分组，传别的维度只会白算一遍趋势块
  if(m==='stationRanking'||m==='cameraRanking') return ''
  const cands=(Array.isArray(arr)?arr:[]).filter(d=>['line','camera','workstation','defectType','shift','severity'].includes(d))
  if(!cands.length) return ''
  if(m==='trend'||m==='defectTrend') return cands[0]
  const defaultGroup={defectRanking:'defectType',defectPareto:'defectType'}[m]||''
  return cands[0]===defaultGroup?'':cands[0]
}

function openWidgetDialog(t){ editingWidgetId.value=null; const type=t?.code||'LINE', metric=defaultMetricByType(type); Object.assign(widgetForm,{widgetName:t?.name||'自定义图表',widgetType:type,metric,dimensions:defaultDimensionsByMetric(metric),width:type==='KPI'?12:6,height:type==='KPI'?2:3,sortOrder:Math.max(0,...widgets.value.map(w=>Number(w.sortOrder||0)))+10,followGlobalFilter:true,filterProductId:null,filterCameraId:null,filterDefectType:null,filterSeverity:null}); widgetDialogVisible.value=true }
function editWidget(w){ selectedWidget.value=w; editingWidgetId.value=w.widgetId; const l=widgetLayout(w), f=parseJsonField(w.filterJson,{}), metric=widgetMetric(w), dims=parseJsonField(w.dimensionJson,defaultDimensionsByMetric(metric)); Object.assign(widgetForm,{widgetName:w.widgetName,widgetType:w.widgetType||'LINE',metric,dimensions:Array.isArray(dims)?dims:defaultDimensionsByMetric(metric),width:Number(l.w||6),height:Number(l.h||3),sortOrder:Number(w.sortOrder||0),followGlobalFilter:Number(w.followGlobalFilter??1)===1,filterProductId:f.productId||null,filterCameraId:f.cameraId||null,filterDefectType:f.defectType||null,filterSeverity:f.severity||null}); widgetDialogVisible.value=true }
function onWidgetTypeChange(type){ widgetForm.metric=defaultMetricByType(type); widgetForm.dimensions=defaultDimensionsByMetric(widgetForm.metric) }
function onMetricChange(metric){ widgetForm.dimensions=defaultDimensionsByMetric(metric) }
function applyWidgetPreset(preset){
  widgetForm.widgetType=preset.widgetType
  widgetForm.metric=preset.metric
  widgetForm.dimensions=[...(preset.dimensions||defaultDimensionsByMetric(preset.metric))]
  widgetForm.width=preset.width||12
  widgetForm.height=preset.height||3
  if(!widgetForm.widgetName) widgetForm.widgetName=preset.name
}
function requestSaveWidget(){
  if(!dashboard.value?.dashboardId) return ElMessage.error('请先加载或创建看板模板')
  if(!String(widgetForm.widgetName||'').trim()) return ElMessage.warning('请填写图表名称')
  const isEditing=!!editingWidgetId.value
  const payload=buildWidgetPayloadFromForm()
  const targetWidgetId=editingWidgetId.value
  pendingWidgetSave.value={ isEditing, payload, targetWidgetId, widgetName: payload.widgetName }
  widgetSaveConfirmVisible.value=true
}
async function confirmSaveWidget(){
  const pending=pendingWidgetSave.value
  if(!pending?.payload) return ElMessage.warning('请先完成图表配置')
  const { isEditing, payload, targetWidgetId } = pending
  try{
    savingWidget.value=true
    const res=isEditing?await updateWidget(targetWidgetId,payload):await createWidget(payload)
    assertSuccess(res)
    const saved=res?.data?.data||{}
    widgetDialogVisible.value=false
    widgetSaveConfirmVisible.value=false
    const savedId=saved.widgetId||targetWidgetId
    await refreshDashboardAfterWidgetSave(savedId)
    pendingWidgetSave.value=null
    ElMessage.success(isEditing?'图表已更新，看板已刷新':'图表已新增，看板已刷新')
  }catch(e){ ElMessage.error('保存图表失败：'+errorMessage(e)) }finally{ savingWidget.value=false }
}
async function refreshDashboardAfterWidgetSave(savedId){
  const activeDashboardId=dashboard.value?.dashboardId||currentDashboardId.value
  if(activeDashboardId) currentDashboardId.value=activeDashboardId
  await loadDashboards()
  await loadDashboard()
  await loadData()
  await nextTick()
  if(savedId){ const current=widgets.value.find(w=>String(w.widgetId)===String(savedId)); if(current) selectedWidget.value=current }
  renderAllCharts()
}
function buildWidgetPayloadFromForm(){ const filterJson=widgetForm.followGlobalFilter?{}:compactObject({productId:widgetForm.filterProductId,cameraId:widgetForm.filterCameraId,defectType:widgetForm.filterDefectType,severity:widgetForm.filterSeverity}); return {dashboardId:dashboard.value.dashboardId,widgetName:widgetForm.widgetName.trim(),widgetType:widgetForm.widgetType,metricJson:{metric:widgetForm.metric},dimensionJson:(widgetForm.dimensions&&widgetForm.dimensions.length)?widgetForm.dimensions:defaultDimensionsByMetric(widgetForm.metric),filterJson,optionJson:{},layoutJson:{w:widgetForm.width,h:widgetForm.height},followGlobalFilter:widgetForm.followGlobalFilter?1:0,sortOrder:widgetForm.sortOrder,isEnabled:1} }
function removeWidget(w){
  if(!w?.widgetId) return ElMessage.warning('请选择要删除的图表')
  selectedWidget.value=w
  pendingWidgetDelete.value={...w}
  widgetDeleteConfirmVisible.value=true
}
async function confirmDeleteWidget(){
  const target=pendingWidgetDelete.value
  if(!target?.widgetId) return ElMessage.warning('请选择要删除的图表')
  deletingWidget.value=true
  try{
    assertSuccess(await deleteWidget(target.widgetId))
    widgetDeleteConfirmVisible.value=false
    pendingWidgetDelete.value=null
    await refreshDashboardAfterWidgetDelete(target.widgetId)
    ElMessage.success('图表已删除，看板已刷新')
  }catch(e){ ElMessage.error('删除图表失败：'+errorMessage(e)) }finally{ deletingWidget.value=false }
}
async function refreshDashboardAfterWidgetDelete(deletedId){
  const activeDashboardId=dashboard.value?.dashboardId||currentDashboardId.value
  if(activeDashboardId) currentDashboardId.value=activeDashboardId
  await loadDashboards()
  await loadDashboard()
  await loadData()
  await nextTick()
  if(deletedId && selectedWidget.value && String(selectedWidget.value.widgetId)===String(deletedId)){
    selectedWidget.value=visibleWidgets.value[0]||widgets.value[0]||null
  }
  renderAllCharts()
}
async function resizeWidget(w,dw,dh){ const l=widgetLayout(w); const next={...l,w:clamp(Number(l.w||6)+dw,6,12),h:clamp(Number(l.h||3)+dh,2,5)}; await updateWidgetConfig(w,{layoutJson:next}); ElMessage.success('尺寸已保存') }
async function updateWidgetConfig(w,patch={}){ assertSuccess(await updateWidget(w.widgetId,widgetPayloadFromWidget(w,patch))); await loadDashboard() }
function widgetPayloadFromWidget(w,patch={}){ return {dashboardId:w.dashboardId,widgetName:patch.widgetName||w.widgetName,widgetType:patch.widgetType||w.widgetType,metricJson:patch.metricJson||parseJsonField(w.metricJson,{}),dimensionJson:patch.dimensionJson||parseJsonField(w.dimensionJson,[]),filterJson:patch.filterJson||parseJsonField(w.filterJson,{}),optionJson:patch.optionJson||parseJsonField(w.optionJson,{}),layoutJson:patch.layoutJson||widgetLayout(w),followGlobalFilter:patch.followGlobalFilter??w.followGlobalFilter??1,sortOrder:patch.sortOrder??w.sortOrder??0,isEnabled:patch.isEnabled??w.isEnabled??1} }
async function handleWidgetCommand(cmd,w){ selectedWidget.value=w; if(cmd==='present') return openPresentation(w); if(cmd==='exportImage') return exportWidgetImage(w); if(cmd==='exportExcel') return downloadWidgetExcel(w); if(cmd==='narrow') return resizeWidget(w,-6,0); if(cmd==='wide') return resizeWidget(w,6,0); if(cmd==='higher') return resizeWidget(w,0,1); if(cmd==='lower') return resizeWidget(w,0,-1) }
function handleDragStart(w){ draggedWidgetId.value=w.widgetId }
async function handleDrop(target){ if(!draggedWidgetId.value||draggedWidgetId.value===target.widgetId) return; const list=visibleWidgets.value.slice(); const from=list.findIndex(w=>w.widgetId===draggedWidgetId.value), to=list.findIndex(w=>w.widgetId===target.widgetId); if(from<0||to<0) return; const moved=list.splice(from,1)[0]; list.splice(to,0,moved); widgets.value=list.map((w,i)=>({...w,sortOrder:(i+1)*10})); draggedWidgetId.value=null; try{ assertSuccess(await reorderWidgets({widgets:widgets.value.map(w=>({widgetId:w.widgetId,sortOrder:w.sortOrder,layoutJson:widgetLayout(w)}))})); ElMessage.success('布局顺序已保存') }catch(e){ ElMessage.error('保存拖拽排序失败：'+errorMessage(e)) } }
function beginResize(w,e){ const l=widgetLayout(w); selectedWidget.value=w; resizingState.value={widgetId:w.widgetId,startX:e.clientX,startY:e.clientY,startW:Number(l.w||6),startH:Number(l.h||3),lastW:Number(l.w||6),lastH:Number(l.h||3)}; window.addEventListener('mousemove', onResizeMove); window.addEventListener('mouseup', endResize) }
function onResizeMove(e){ const s=resizingState.value; if(!s) return; const nextW=clamp(s.startW + (e.clientX-s.startX>=140?6:e.clientX-s.startX<=-140?-6:0),6,12); const nextH=clamp(s.startH + Math.round((e.clientY-s.startY)/110),2,5); s.lastW=nextW; s.lastH=nextH; const idx=widgets.value.findIndex(w=>String(w.widgetId)===String(s.widgetId)); if(idx>=0){ const w=widgets.value[idx]; widgets.value.splice(idx,1,{...w,layoutJson:{...widgetLayout(w),w:nextW,h:nextH}}); nextTick(renderAllCharts) } }
async function endResize(){ const s=resizingState.value; if(!s) return; window.removeEventListener('mousemove', onResizeMove); window.removeEventListener('mouseup', endResize); resizingState.value=null; const w=widgets.value.find(x=>String(x.widgetId)===String(s.widgetId)); if(!w) return; try{ await updateWidgetConfig(w,{layoutJson:{...widgetLayout(w),w:s.lastW,h:s.lastH}}); ElMessage.success('尺寸已保存') }catch(e){ ElMessage.error('保存尺寸失败：'+errorMessage(e)); await loadDashboard() } }

function openDashboardDialog(item){ editingDashboardId.value=item?.dashboardId||null; Object.assign(dashboardForm,{dashboardName:item?.dashboardName||'',scopeType:item?.scopeType||'FACTORY',isDefault:Number(item?.isDefault||0)===1}); dashboardDialogVisible.value=true }
async function saveDashboard(){ if(!String(dashboardForm.dashboardName||'').trim()) return ElMessage.warning('请填写模板名称'); savingDashboard.value=true; try{ const f=injectedFilters.value||{}; const payload={dashboardName:dashboardForm.dashboardName.trim(),factoryId:f.factoryId||null,ownerUserId:null,scopeType:dashboardForm.scopeType,isDefault:dashboardForm.isDefault?1:0,layoutJson:{cols:12,rowHeight:120}}; const res=editingDashboardId.value?await updateDashboard(editingDashboardId.value,payload):await createDashboard(payload); assertSuccess(res); currentDashboardId.value=res.data?.data?.dashboardId||editingDashboardId.value; dashboardDialogVisible.value=false; await loadDashboards(); await loadDashboard(); ElMessage.success('看板模板已保存') }catch(e){ ElMessage.error('保存模板失败：'+errorMessage(e)) }finally{ savingDashboard.value=false } }
function openDashboardCopyDialog(mode='copy'){ if(!dashboard.value?.dashboardId) return ElMessage.warning('请先选择看板模板'); dashboardCopyMode.value=mode; Object.assign(dashboardCopyForm,{dashboardName:(dashboard.value.dashboardName||'看板模板')+(mode==='saveAs'?' 另存':' 副本'),scopeType:dashboard.value.scopeType||'FACTORY',isDefault:false}); dashboardCopyDialogVisible.value=true }
async function saveDashboardCopy(){ if(!dashboard.value?.dashboardId) return; if(!String(dashboardCopyForm.dashboardName||'').trim()) return ElMessage.warning('请填写模板名称'); savingDashboard.value=true; try{ const f=injectedFilters.value||{}; const payload={dashboardName:dashboardCopyForm.dashboardName.trim(),factoryId:f.factoryId||dashboard.value.factoryId||null,ownerUserId:null,scopeType:dashboardCopyForm.scopeType,isDefault:dashboardCopyForm.isDefault?1:0}; const res=await copyDashboard(dashboard.value.dashboardId,payload); assertSuccess(res); currentDashboardId.value=res.data?.data?.dashboardId||null; dashboardCopyDialogVisible.value=false; await loadDashboards(); await loadDashboard(); ElMessage.success(dashboardCopyMode.value==='saveAs'?'模板已另存为':'模板已复制') }catch(e){ ElMessage.error('复制模板失败：'+errorMessage(e)) }finally{ savingDashboard.value=false } }
async function removeDashboard(item){ if(!item?.dashboardId) return; const isDefaultBoard=Number(item.isDefault)===1; try{ await ElMessageBox.confirm('确认删除看板模板“'+item.dashboardName+'”吗？'+(isDefaultBoard?'该模板当前是默认模板，删除后进入页面时系统会按需自动重建一份默认模板。':'')+'下属图表配置会同步删除，历史检测数据不受影响。','删除模板',{type:'warning',confirmButtonText:'确认删除',cancelButtonText:'取消'}); assertSuccess(await deleteDashboard(item.dashboardId)); if(Number(currentDashboardId.value)===Number(item.dashboardId)) currentDashboardId.value=null; await loadDashboards(); await loadDashboard(); ElMessage.success('模板已删除') }catch(e){ if(e!=='cancel'&&e!=='close') ElMessage.error('删除模板失败：'+errorMessage(e)) } }

function openPresentation(w=null){ presentationWidget.value=w; presentationVisible.value=true; nextTick(renderPresentationCharts) }
async function runAggregation(){ aggregationRunning.value=true; try{ const f=injectedFilters.value||{}; const res=await runDailyAggregation({startDate:String(timeRange.value?.[0]||'').slice(0,10),endDate:String(timeRange.value?.[1]||'').slice(0,10),factoryId:f.factoryId||undefined,lineId:f.lineIds?.[0]}); assertSuccess(res); aggregationJobs.value=[res.data.data,...aggregationJobs.value]; ElMessage.success('日聚合任务已提交'); window.setTimeout(loadAggregationJobs,1600) }catch(e){ ElMessage.error('提交日聚合失败：'+errorMessage(e)) }finally{ aggregationRunning.value=false } }
async function loadAggregationJobs(){ try{ aggregationJobs.value=(await getAggregationJobs()).data?.data||[] }catch{ aggregationJobs.value=[] } }
async function loadAggregationSchedule(){ aggregationScheduleLoading.value=true; try{ const data=(await getAggregationSchedule()).data?.data||{}; Object.assign(aggregationSchedule,{enabled:!!data.enabled,scheduleTime:data.scheduleTime||'02:00',lookbackDays:Number(data.lookbackDays||7),factoryId:data.factoryId||null,lineId:data.lineId||null,lastRunDate:data.lastRunDate||null,lastJobId:data.lastJobId||null}) }catch(e){ ElMessage.error('加载日聚合定时配置失败：'+errorMessage(e)) }finally{ aggregationScheduleLoading.value=false } }
async function saveAggregationSchedule(){ aggregationScheduleLoading.value=true; try{ const res=await updateAggregationSchedule({enabled:aggregationSchedule.enabled,scheduleTime:aggregationSchedule.scheduleTime||'02:00',lookbackDays:aggregationSchedule.lookbackDays||7,factoryId:aggregationSchedule.factoryId||null,lineId:aggregationSchedule.lineId||null}); assertSuccess(res); const data=res.data?.data||{}; Object.assign(aggregationSchedule,{enabled:!!data.enabled,scheduleTime:data.scheduleTime||'02:00',lookbackDays:Number(data.lookbackDays||7),factoryId:data.factoryId||null,lineId:data.lineId||null,lastRunDate:data.lastRunDate||null,lastJobId:data.lastJobId||null}); ElMessage.success('夜间自动执行配置已保存') }catch(e){ ElMessage.error('保存定时配置失败：'+errorMessage(e)) }finally{ aggregationScheduleLoading.value=false } }
async function openAggregationTaskDialog(){ aggregationTaskDialogVisible.value=true; await loadAggregationSchedule(); await loadAggregationJobPage() }
async function loadAggregationJobPage(){ aggregationJobLoading.value=true; try{ const data=(await queryAggregationJobs({page:aggregationJobPage.page,pageSize:aggregationJobPage.pageSize,status:aggregationJobStatus.value||undefined})).data?.data||{}; aggregationJobPage.records=data.records||[]; aggregationJobPage.total=Number(data.total||0); aggregationJobPage.page=Number(data.page||aggregationJobPage.page); aggregationJobPage.pageSize=Number(data.pageSize||aggregationJobPage.pageSize) }catch(e){ ElMessage.error('加载聚合任务列表失败：'+errorMessage(e)) }finally{ aggregationJobLoading.value=false } }
async function retryJob(row){ try{ await ElMessageBox.confirm('确认重试聚合任务 #'+row.jobId+' 吗？系统将按原日期范围重新提交日聚合。','重试聚合任务',{type:'warning',confirmButtonText:'确认重试',cancelButtonText:'取消'}); assertSuccess(await retryAggregationJob(row.jobId)); ElMessage.success('重试任务已提交'); await loadAggregationJobs(); await loadAggregationJobPage() }catch(e){ if(e!=='cancel'&&e!=='close') ElMessage.error('重试失败：'+errorMessage(e)) } }
async function downloadWidgetExcel(w){ if(!w?.widgetId) return; try{ const params=Number(w.followGlobalFilter??1)===1?globalParams():widgetParams(w); const res=await exportWidgetExcel(w.widgetId,params); const blob=new Blob([res.data],{type:'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'}); downloadBlob(blob,(w.widgetName||'图表')+'-'+formatCompactDate(new Date())+'.xlsx'); ElMessage.success('Excel已导出') }catch(e){ ElMessage.error('导出Excel失败：'+errorMessage(e)) } }
function exportWidgetImage(w){ if(!isChartWidget(w)) return ElMessage.warning('该图表类型暂不支持图片导出，请使用Excel导出'); const ins=chartInstances.get(String(w.widgetId)); if(!ins) return ElMessage.warning('图表尚未渲染，请刷新后重试'); const url=ins.getDataURL({type:'png',pixelRatio:2,backgroundColor:NEUTRAL.white}); downloadUrl(url,(w.widgetName||'图表')+'-'+formatCompactDate(new Date())+'.png'); ElMessage.success('图片已导出') }
function downloadBlob(blob,filename){ const url=URL.createObjectURL(blob); downloadUrl(url,filename,()=>URL.revokeObjectURL(url)) }
function downloadUrl(url,filename,after){ const a=document.createElement('a'); a.href=url; a.download=filename; document.body.appendChild(a); a.click(); document.body.removeChild(a); if(after) window.setTimeout(after,300) }
function formatCompactDate(d){ const pad=n=>String(n).padStart(2,'0'); return d.getFullYear()+pad(d.getMonth()+1)+pad(d.getDate())+'-'+pad(d.getHours())+pad(d.getMinutes())+pad(d.getSeconds()) }

function setChartRef(id,el){ if(el) chartRefs.set(String(id),el); else chartRefs.delete(String(id)) }
function setPresentationChartRef(id,el){ if(el) presentationChartRefs.set(String(id),el); else presentationChartRefs.delete(String(id)) }
function renderAllCharts(){ nextTick(()=>{ visibleWidgets.value.filter(isChartWidget).forEach(renderChart); if(presentationVisible.value) renderPresentationCharts() }) }
function resizeCharts(){ chartInstances.forEach(i=>i.resize()); presentationChartInstances.forEach(i=>i.resize()) }
/**
 * ★ 2026-11-15：setOption 安全包装。
 *
 * ECharts 在「同一实例被快速连续 setOption + 容器尺寸同时变化」时，偶发在
 * requestAnimationFrame 里抛 `Cannot read properties of undefined (reading 'type')`。
 * 异常发生在动画帧内部，调用方 try/catch 抓不到，只能表现为全局 JS 错误，
 * 让人误以为页面坏了（实测打开配置弹窗时必现一次）。
 * 处理：首帧失败后延迟 120ms 用同一份 option 重试一次 —— 竞态消失即可正常渲染；
 * 仍失败则降级为 warn（带图表名），不污染全局错误，也不白屏整页。
 */
function safeSetOption(ins,option,label){
  if(!ins||!option) return
  // 诊断用：记录最近若干次渲染的序列构成，出错时可定位是哪张图（不影响行为）
  try{
    const hist = window.__chartHistory || (window.__chartHistory = [])
    hist.push({ t: Date.now(), label, series: (option.series||[]).map(x=>String(x.type)+'/'+String(x.coordinateSystem||'')).join(','), n: (option.series||[]).reduce((a,x)=>a+((x.data||[]).length),0) })
    if (hist.length > 30) hist.shift()
  }catch(e){}
  try{ ins.setOption(option,true) }
  catch(e){ window.setTimeout(()=>{ try{ ins.setOption(option,true) }catch(e2){ console.warn('[chart] 渲染失败：',label,e2&&e2.message) } },120) }
}
function renderChart(w){ const id=String(w.widgetId); const el=chartRefs.get(id); if(!el||!hasChartData(w)){ const stale=chartInstances.get(id); if(stale){ stale.dispose(); chartInstances.delete(id) } return } const ins=chartInstances.get(id)||echarts.init(el); chartInstances.set(id,ins); safeSetOption(ins,chartOption(w),w.widgetName||id); ins.resize() }
function renderPresentationCharts(){ nextTick(()=>presentationWidgets.value.filter(isChartWidget).forEach(renderPresentationChart)) }
function renderPresentationChart(w){ const id=String(w.widgetId); const el=presentationChartRefs.get(id); if(!el||!hasChartData(w)){ const stale=presentationChartInstances.get(id); if(stale){ stale.dispose(); presentationChartInstances.delete(id) } return } const ins=presentationChartInstances.get(id)||echarts.init(el); presentationChartInstances.set(id,ins); safeSetOption(ins,chartOption(w),w.widgetName||id); ins.resize() }
/**
 * ★ 2026-11-15：预览图**每次都重建实例**。
 *
 * 复用同一个 ECharts 实例在「折线 → 饼图 → 日历热力图」之间切换时，
 * 上一族的增量渲染任务（`_doProgress`，跑在 requestAnimationFrame 里）会跨 option 残留，
 * 表现为控制台一条 "Cannot read properties of undefined (reading 'type')"，
 * 而图看起来又是好的 —— 属于最难定位的一类问题。重建实例最彻底，代价可忽略
 * （只在配置弹窗里、由用户操作触发）。
 */
function renderPreviewChart(){ nextTick(()=>{ if(!widgetDialogVisible.value || !isChartWidget(previewWidget.value) || !hasChartData(previewWidget.value) || !previewChartRef.value) return; if(previewChartInstance.value){ previewChartInstance.value.dispose(); previewChartInstance.value=null } const ins=echarts.init(previewChartRef.value); previewChartInstance.value=ins; safeSetOption(ins,chartOption(previewWidget.value),'预览图表'); ins.resize() }) }
function disposePreviewChart(){ if(previewChartInstance.value){ previewChartInstance.value.dispose(); previewChartInstance.value=null } }
function disposePresentationCharts(){ presentationChartInstances.forEach(i=>i.dispose()); presentationChartInstances.clear(); presentationChartRefs.clear(); presentationWidget.value=null }
function chartOption(w){ const data=summaryFor(w), m=widgetMetric(w); if(m==='defectPareto') return paretoOption(data.defectPareto||data.defectRanking||[]); if(m==='severityDistribution') return severityPieOption(data.severityDistribution||[]); if(m==='defectTrend'){ const rows=data.defectTrend||data.trend||[]; if(rows.some(r=>r&&r.seriesKey!==undefined&&r.seriesKey!==null)) return groupedTrendOption(rows); return baseOption({tooltip:{trigger:'axis'},legend:{top:0,data:['缺陷数','异常数']},xAxis:{type:'category',data:rows.map(r=>shortTime(r.timeBucket))},yAxis:{type:'value'},series:[{name:'缺陷数',type:'bar',data:rows.map(r=>Number(r.defectCount||r.totalCount||0))},{name:'异常数',type:'line',smooth:true,data:rows.map(r=>Number(r.ngCount||0))}]}) } if(m==='trend'){ const rows=data.trend||[]; if(rows.some(r=>r&&r.seriesKey!==undefined&&r.seriesKey!==null)) return groupedTrendOption(rows);
  // ★ 2026-11-05：缺陷图片事实表通道只上报缺陷图，**没有良品样本** → 良率不可计算。
  //   该源下不画良率线（否则会画出一条 0% 的假曲线，误导现场）。
  const noYield = data.dataSource==='DEFECT_IMAGE';
  const series=[{name:'检测总数',type:'line',smooth:true,data:rows.map(r=>Number(r.totalCount||0))},{name:'NG数',type:'line',smooth:true,data:rows.map(r=>Number(r.ngCount||0))}];
  if(!noYield) series.push({name:'良率',type:'line',smooth:true,yAxisIndex:1,data:rows.map(r=>Number(r.yieldRate||0))});
  return baseOption({tooltip:{trigger:'axis'},legend:{top:0,data:noYield?['检测总数','NG数']:['检测总数','NG数','良率']},xAxis:{type:'category',data:rows.map(r=>shortTime(r.timeBucket))},yAxis:noYield?[{type:'value'}]:[{type:'value'},{type:'value',axisLabel:{formatter:'{value}%'}}],series}) } if(m==='defectRanking') return rankingBarOption(data.defectRanking||[],'defectName','defectCount','缺陷数'); if(m==='stationRanking') return rankingBarOption(data.stationRanking||[],'workstationName','ngCount','NG数'); if(m==='cameraRanking') return rankingBarOption((data.cameraRanking||[]).map(r=>({...r,cameraName:r.cameraCode||r.cameraName||'未命名'})),'cameraName','ngCount','NG数'); if(m==='stackDefectBySeverity') return stackSeverityOption(data.defectRanking||[]); if(m==='defectHeatmap') return heatmapOption(data.hourlyHeatmap||[]); if(m==='shiftCompare') return shiftCompareOption(data.shiftCompare||[],data.shiftNames||{}); if(m==='defectTypeShare') return typeShareOption(data.defectRanking||[]); if(m==='defectCalendar') return calendarOption(data.dailyCalendar||[]); return {} }
function baseOption(o){ return {grid:{left:40,right:42,top:42,bottom:34,containLabel:true},color:[BRAND.primary,STATUS.error,STATUS.successDeep,STATUS.warning],...o} }
// ★ 2026-11-23 决策 #9：后端排行放开（快聚合全量 / SQL 30），前端不再 slice(0,12) 硬截断。
//   现场 37 种缺陷类型，12 条会隐藏 25 种。改为：全部数据都进图表，>15 条时用 y 轴
//   dataZoom 滚动（初始窗口显示 Top15，滚轮平移看全部）；barWidth 随窗口条数自适应防重叠。
function rankingBarOption(rows,nameKey,valueKey,seriesName){
  const all=(rows||[]).slice().reverse()   // 升序 → ECharts 横向条形图最大的在最上
  const n=all.length, showN=Math.min(n,15)
  const startPct=n>showN?Math.max(0,Math.round((n-showN)/n*100)):0
  return baseOption({
    tooltip:{trigger:'axis'},
    grid:{left:40,right:42,top:42,bottom:34,containLabel:true},
    dataZoom:n>showN?[{type:'slider',yAxisIndex:0,left:6,width:14,start:startPct,end:100,
                       zoomLock:true,moveOnMouseWheel:true,zoomOnMouseWheel:false,showDataShadow:false}]:[],
    xAxis:{type:'value'},
    yAxis:{type:'category',data:all.map(r=>r[nameKey]||r.cameraCode||'未命名')},
    series:[{name:seriesName,type:'bar',barWidth:showN>10?10:14,data:all.map(r=>Number(r[valueKey]||0))}]
  })
}
/** ★ 2026-11-14 维度生效：趋势行带 seriesKey 时按序列拆多条线（Top6，其余并入「其他」省略） */
function groupedTrendOption(rows){
  const list=rows||[]
  const keyOf=r=>String(r.seriesKey==null||r.seriesKey===''?'未知':r.seriesKey)
  const totals=new Map()
  list.forEach(r=>{ const k=keyOf(r); totals.set(k,(totals.get(k)||0)+Number(r.defectCount||r.totalCount||0)) })
  const top=Array.from(totals.entries()).sort((a,b)=>b[1]-a[1]).slice(0,6).map(e=>e[0])
  const buckets=Array.from(new Set(list.map(r=>r.timeBucket))).sort()
  const series=top.map(k=>({name:k,type:'line',smooth:true,data:buckets.map(b=>{ const hit=list.find(r=>r.timeBucket===b&&keyOf(r)===k); return hit?Number(hit.defectCount||hit.totalCount||0):0 })}))
  return baseOption({tooltip:{trigger:'axis'},legend:{top:0,type:'scroll',data:top},xAxis:{type:'category',data:buckets.map(shortTime)},yAxis:{type:'value'},series})
}
function stackSeverityOption(rows){ const names=Array.from(new Set(rows.slice(0,12).map(r=>r.defectName||'未知缺陷'))); const values=sev=>names.map(n=>rows.filter(r=>(r.defectName||'未知缺陷')===n&&String(r.severity||'').toUpperCase()===sev).reduce((s,r)=>s+Number(r.defectCount||0),0)); return baseOption({tooltip:{trigger:'axis'},legend:{top:0,data:['HIGH','MEDIUM','LOW']},xAxis:{type:'category',data:names},yAxis:{type:'value'},series:[{name:'HIGH',type:'bar',stack:'severity',data:values('HIGH')},{name:'MEDIUM',type:'bar',stack:'severity',data:values('MEDIUM')},{name:'LOW',type:'bar',stack:'severity',data:values('LOW')}]}) }
function summaryFor(w){ if(String(w?.widgetId)==='__preview') return summary; if(widgetData[w.widgetId]) return widgetData[w.widgetId]; return Number(w?.followGlobalFilter??1)===1?summary:normalizeSummary({}) }
function isChartWidget(w){ return ['trend','defectTrend','defectRanking','defectPareto','severityDistribution','stationRanking','cameraRanking','stackDefectBySeverity','defectHeatmap','shiftCompare','defectTypeShare','defectCalendar'].includes(widgetMetric(w)) }
function hasChartData(w){ const d=summaryFor(w),m=widgetMetric(w); if(m==='trend') return (d.trend||[]).length>0; if(m==='defectTrend') return (d.defectTrend||d.trend||[]).length>0; if(m==='defectRanking'||m==='stackDefectBySeverity'||m==='defectTypeShare') return (d.defectRanking||[]).length>0; if(m==='defectPareto') return (d.defectPareto||d.defectRanking||[]).length>0; if(m==='severityDistribution') return (d.severityDistribution||[]).length>0; if(m==='stationRanking') return (d.stationRanking||[]).length>0; if(m==='cameraRanking') return (d.cameraRanking||[]).length>0; if(m==='defectHeatmap') return (d.hourlyHeatmap||[]).length>0; if(m==='shiftCompare') return (d.shiftCompare||[]).length>0; if(m==='defectCalendar') return (d.dailyCalendar||[]).length>0; return false }
/** 帕累托图：柱状（缺陷数）+ 折线（累计占比%），一眼看出主要矛盾 */
/** 严重度构成饼图 */
/**
 * ★ 2026-11-14 看板 A：时段×缺陷类型热力图。
 * 横轴取总量 Top12 的缺陷类型，纵轴 0-23 小时；颜色越深缺陷越集中。
 * 数据来自 line-summary 的 hourlyHeatmap 块（后端 JOIN box，天然排除孤儿框）。
 */
function heatmapOption(rows){
  const list=rows||[]
  const totals=new Map()
  list.forEach(r=>{ const t=String(r.defectType||'未知'); totals.set(t,(totals.get(t)||0)+Number(r.defectCount||0)) })
  const topTypes=Array.from(totals.entries()).sort((a,b)=>b[1]-a[1]).slice(0,12).map(e=>e[0])
  const hours=[]; for(let h=0;h<24;h++) hours.push(String(h))
  const idx=new Map(topTypes.map((t,i)=>[t,i]))
  const data=[]; let max=0
  list.forEach(r=>{ const ti=idx.get(String(r.defectType||'未知')); if(ti===undefined) return; const c=Number(r.defectCount||0); if(c>max) max=c; data.push([ti,Number(r.hourOfDay),c]) })
  return baseOption({
    tooltip:{position:'top',formatter:p=>`${topTypes[p.value[0]]} ${p.value[1]}点：${p.value[2]} 张`},
    grid:{left:40,right:70,top:16,bottom:70,containLabel:true},
    xAxis:{type:'category',data:topTypes,splitArea:{show:true},axisLabel:{interval:0,rotate:topTypes.length>6?30:0,fontSize:11}},
    yAxis:{type:'category',data:hours,splitArea:{show:true}},
    visualMap:{min:0,max:max||1,calculable:true,orient:'vertical',right:4,top:'center',inRange:{color:[BRAND.primaryUltralight,BRAND.primaryLight,BRAND.primary,BRAND.primaryDeep]}},
    series:[{type:'heatmap',data,label:{show:false},emphasis:{itemStyle:{shadowBlur:6,shadowColor:'rgba(0,0,0,0.35)'}}}]
  })
}

/** ★ 2026-11-14 看板 A：班次×缺陷类型对比（白班/夜班分组柱状，班次名来自后端 dim_shift） */
function shiftCompareOption(rows,shiftNames){
  const list=(rows||[]).slice(0,12)
  const dayName=shiftNames?.day||'白班', nightName=shiftNames?.night||'夜班'
  return baseOption({
    tooltip:{trigger:'axis'},
    legend:{top:0,data:[dayName,nightName]},
    grid:{left:50,right:20,top:42,bottom:70,containLabel:true},
    xAxis:{type:'category',data:list.map(r=>r.defectType||'未知'),axisLabel:{interval:0,rotate:list.length>6?24:0,fontSize:11}},
    yAxis:{type:'value'},
    series:[
      {name:dayName,type:'bar',barMaxWidth:26,data:list.map(r=>Number(r.dayCount||0)),itemStyle:{color:BRAND.primary}},
      {name:nightName,type:'bar',barMaxWidth:26,data:list.map(r=>Number(r.nightCount||0)),itemStyle:{color:BRAND.accent}}
    ]
  })
}

/**
 * ★ 2026-11-15 P2：缺陷类型占比（环形饼图）。
 * 数据直接复用 defectRanking（按类型计缺陷框数），不额外查库。
 */
function typeShareOption(rows){
  const list=(rows||[]).slice(0,10).map(r=>({ name:String(r.defectName||r.defectCode||'未知'), value:Number(r.defectCount||0) }))
  const palette=[BRAND.primary,STATUS.error,STATUS.successDeep,STATUS.warning,SERIES.violet,STATUS.info,SERIES.pink,SERIES.lime,SERIES.orange,NEUTRAL.textMuted]
  return baseOption({
    tooltip:{trigger:'item',formatter:'{b}: {c} ({d}%)'},
    legend:{type:'scroll',bottom:0,data:list.map(r=>r.name)},
    series:[{type:'pie',radius:['40%','66%'],center:['50%','44%'],avoidLabelOverlap:true,
      label:{formatter:'{b} {d}%',fontSize:11},
      itemStyle:{borderColor:NEUTRAL.white,borderWidth:1},
      data:list.map((r,i)=>({ ...r, itemStyle:{color:palette[i%palette.length]} }))}]
  })
}

/**
 * ★ 2026-11-15 P2：日缺陷日历热力图。
 * 跨月/跨年时按年份切片，最多展示最近 12 个月（日历坐标系一次只画一个 year）。
 * 无数据的日期不传坐标（ECharts 自然不会着色），一眼能看停机空档。
 */
function calendarOption(rows){
  const list=(rows||[]).filter(r=>r&&r.dayKey)
  if(!list.length) return baseOption({calendar:[],series:[]})
  const days=list.map(r=>String(r.dayKey))
  const maxDay=days[days.length-1]
  const year=Number(maxDay.slice(0,4))||new Date().getFullYear()
  const inYear=list.filter(r=>String(r.dayKey).startsWith(String(year)))
  const range=[`${year}-01-01`,`${year}-12-31`]
  const max=inYear.reduce((m,r)=>Math.max(m,Number(r.imageCount||0)),0)||1
  return baseOption({
    tooltip:{formatter:p=>`${p.value[0]}：${p.value[1]} 张缺陷图`},
    visualMap:{min:0,max,calculable:true,orient:'horizontal',left:'center',bottom:6,
      inRange:{color:[BRAND.primaryUltralight,BRAND.primaryPale,BRAND.primarySoft,BRAND.primary,BRAND.primaryDeep]}},
    calendar:{top:20,left:40,right:20,range,cellSize:['auto',14],
      yearLabel:{show:true,position:'top'},
      dayLabel:{firstDay:1,nameMap:'ZH'},
      monthLabel:{nameMap:'ZH'},
      itemStyle:{borderWidth:1,borderColor:NEUTRAL.grid}},
    series:[{type:'heatmap',coordinateSystem:'calendar',
      data:inYear.map(r=>[String(r.dayKey),Number(r.imageCount||0)])}]
  })
}

/** ★ 2026-11-14 看板 D：环比展示。缺陷上升=红（ng）、下降=绿（ok）、不可计算=灰（—） */
const dayOverDayRate=computed(()=>{ const v=summary.plantOverview?.dayOverDayRate; return (v===null||v===undefined)?null:Number(v) })
const dayOverDayText=computed(()=>{ if(dayOverDayRate.value===null) return '—'; const v=dayOverDayRate.value; return (v>0?'+':'')+Number(v.toFixed(2))+'%' })
const dayOverDayClass=computed(()=>dayOverDayRate.value===null?'':(dayOverDayRate.value>0?'ng':'ok'))
function severityPieOption(rows){
  const list=rows||[]
  const colors={HIGH:STATUS.error,MEDIUM:STATUS.warning,LOW:BRAND.primaryMid,UNKNOWN:NEUTRAL.axis}
  const pieData=list.map(r=>({name:r.severity||'UNKNOWN',value:Number(r.defectCount||0),itemStyle:{color:colors[String(r.severity||'UNKNOWN').toUpperCase()]||NEUTRAL.axis}}))
  return baseOption({
    tooltip:{trigger:'item',formatter:'{b}: {c} ({d}%)'},
    legend:{bottom:0,data:list.map(r=>r.severity||'UNKNOWN')},
    series:[{type:'pie',radius:['42%','66%'],center:['50%','45%'],avoidLabelOverlap:true,label:{formatter:'{b} {c}'},data:pieData}]
  })
}
function paretoOption(rows){
  const list=(rows||[]).slice(0,12)
  const names=list.map(r=>r.defectName||r.defectCode||'-')
  const counts=list.map(r=>Number(r.defectCount||0))
  const rates=list.map(r=>Number(r.accumulatedRate||0))
  return baseOption({
    tooltip:{trigger:'axis',axisPointer:{type:'shadow'}},
    legend:{top:0,data:['缺陷数','累计占比']},
    grid:{left:50,right:56,top:42,bottom:66,containLabel:true},
    xAxis:{type:'category',data:names,axisLabel:{interval:0,rotate:list.length>6?24:0,fontSize:11}},
    yAxis:[{type:'value',name:'缺陷数'},{type:'value',name:'累计占比(%)',max:100,axisLabel:{formatter:'{value}%'}}],
    series:[
      {name:'缺陷数',type:'bar',barMaxWidth:44,data:counts,itemStyle:{color:BRAND.primary}},
      {name:'累计占比',type:'line',yAxisIndex:1,smooth:true,data:rates,itemStyle:{color:BRAND.accent},lineStyle:{width:2},
       markLine:{silent:true,symbol:'none',data:[{yAxis:80,label:{formatter:'80%'}}],lineStyle:{color:STATUS.error,type:'dashed'}}}
    ]
  })
}
function pivotColumnsFor(w){ const d=summaryFor(w); const src=(d.defectPivot||[]).map(r=>({defectTypeId:r.defectTypeId,defectName:r.defectName})); const source=src.length?src:filteredDefectTypes.value; const map=new Map(); source.forEach(x=>map.set(x.defectTypeId,x)); return Array.from(map.values()).slice(0,30) }
function pivotRowsFor(w){ const d=summaryFor(w); const productMap=new Map(metadata.products.map(p=>[p.productId,p.productName])); const rows=new Map(); (d.defectPivot||[]).forEach(item=>{ const pid=item.productId||filters.productId||0; if(!rows.has(pid)) rows.set(pid,{productId:pid,productName:productMap.get(pid)||item.productName||'当前产品'}); rows.get(pid)[item.defectTypeId]=item.defectCount }); if(!rows.size&&filters.productId) rows.set(filters.productId,{productId:filters.productId,productName:productMap.get(filters.productId)||'当前产品'}); return Array.from(rows.values()) }

function resetFilters(){ timeRange.value=defaultRange(); activeRangeKey.value='today'; Object.assign(filters,{productId:null,shiftId:null,cameraId:null,defectType:null,severity:null}); loadData() }
function defaultRange(){ const now=new Date(), start=new Date(now.getFullYear(),now.getMonth(),now.getDate(),0,0,0); return [formatDate(start),formatDateMinute(now)] }

/**
 * ★ 2026-11-04：时间范围快捷选项。
 *
 * 现场常用「昨天全天」「近 7 天」这类口径，原来只能手工改两次时间。
 * 这里提供 5 个快捷档位，并把用户最后选择记到 localStorage，
 * 下次进入页面直接恢复（现场看板是每日固定打开的）。
 */
const RANGE_PRESET_KEY = 'camera-analytics-range-preset'
const rangePresets = [
  { key: 'today', label: '今天' },
  { key: 'yesterday', label: '昨天' },
  { key: 'last7', label: '近7天' },
  { key: 'last30', label: '近30天' },
  { key: 'thisMonth', label: '本月' }
]
const activeRangeKey = ref('today')

function rangeOfPreset(key){
  const now = new Date()
  const dayStart = (d) => new Date(d.getFullYear(), d.getMonth(), d.getDate(), 0, 0, 0)
  if (key === 'yesterday') {
    const y = new Date(now.getFullYear(), now.getMonth(), now.getDate() - 1)
    return [formatDate(dayStart(y)), formatDate(new Date(y.getFullYear(), y.getMonth(), y.getDate(), 23, 59, 59))]
  }
  if (key === 'last7') {
    const s = new Date(now.getFullYear(), now.getMonth(), now.getDate() - 6)
    return [formatDate(dayStart(s)), formatDateMinute(now)]
  }
  if (key === 'last30') {
    const s = new Date(now.getFullYear(), now.getMonth(), now.getDate() - 29)
    return [formatDate(dayStart(s)), formatDateMinute(now)]
  }
  if (key === 'thisMonth') {
    return [formatDate(new Date(now.getFullYear(), now.getMonth(), 1)), formatDateMinute(now)]
  }
  return defaultRange()
}

function applyRangePreset(preset){
  activeRangeKey.value = preset.key
  timeRange.value = rangeOfPreset(preset.key)
  try { localStorage.setItem(RANGE_PRESET_KEY, preset.key) } catch (e) { /* 隐私模式忽略 */ }
  loadData()
}

/** 手工改时间后，快捷按钮不再高亮（避免"看起来是近7天其实不是"） */
function onTimeRangeChange(){
  activeRangeKey.value = ''
  loadData()
}

/** 恢复上次使用的快捷档位 */
function restoreRangePreset(){
  let key = ''
  try { key = localStorage.getItem(RANGE_PRESET_KEY) || '' } catch (e) { key = '' }
  if (rangePresets.some(r => r.key === key)) {
    activeRangeKey.value = key
    timeRange.value = rangeOfPreset(key)
  }
}
function formatDate(d){ const pad=n=>String(n).padStart(2,'0'); return d.getFullYear()+'-'+pad(d.getMonth()+1)+'-'+pad(d.getDate())+' '+pad(d.getHours())+':'+pad(d.getMinutes())+':'+pad(d.getSeconds()) }
/** ★ 2026-11-21 性能 P0-1：动态 end 固定到整分钟，配合后端缓存键归一化，避免刷新穿透。 */
function formatDateMinute(d){ const pad=n=>String(n).padStart(2,'0'); return d.getFullYear()+'-'+pad(d.getMonth()+1)+'-'+pad(d.getDate())+' '+pad(d.getHours())+':'+pad(d.getMinutes())+':00' }
function parseJsonField(v,f){ if(v==null||v==='') return f; if(typeof v==='object') return v; try{return JSON.parse(v)}catch{return f} }
function widgetMetric(w){ return parseJsonField(w?.metricJson,{}).metric||defaultMetricByType(w?.widgetType) }
function widgetLayout(w){ return parseJsonField(w?.layoutJson,{w:6,h:3}) }
function widgetCardClass(w){ const l=widgetLayout(w); return {wide:Number(l.w||6)>=12,tall:Number(l.h||3)>=4,selected:selectedWidget.value?.widgetId===w.widgetId} }
function widgetCardStyle(w){ const h=Number(widgetLayout(w).h||3); return {'--chart-height': Math.max(220,h*110)+'px', minHeight: Math.max(260,h*120)+'px'} }
function widgetSubtitle(w){ const typeName=widgetTypes.value.find(t=>t.code===w.widgetType)?.name||w.widgetType||'图表'; return typeName+' · '+metricLabel(widgetMetric(w))+' · '+(Number(w.followGlobalFilter??1)===1?'跟随全局筛选':'独立筛选') }
function widgetTypeText(w){ return widgetTypes.value.find(t=>t.code===w?.widgetType)?.name||w?.widgetType||'图表' }
/**
 * 图表数据被截断时的提示文案（★ 2026-11-20 复测 R-1/R-2）。
 *
 * 后端对热力图（小时×类型）与班次对比（类型×班次）有返回上限，
 * 超出的组合/类型会被丢掉。以前**没有任何提示** → 用户把被截断的图当全量结论。
 * 现在后端回传真实总量与截断数量，这里如实告知。
 */
function widgetTruncationHint(w) {
  const m = widgetMetric(w)
  if (m === 'defectHeatmap' && summary.hourlyHeatmapTruncated) {
    return `热力图有 ${summary.hourlyHeatmapTotalCombos} 个「时段×类型」组合，已显示前 ${summary.hourlyHeatmap.length} 个（另有 ${summary.hourlyHeatmapTruncatedCount} 个组合未显示）`
  }
  if (m === 'shiftCompare' && summary.shiftCompareTruncated) {
    return `班次对比共 ${summary.shiftCompareTotalTypes} 种缺陷类型，已显示前 ${summary.shiftCompare.length} 种（另有 ${summary.shiftCompareTruncatedCount} 种未显示）`
  }
  return ''
}

function metricLabel(m){ return {plantOverview:'工厂总览（厂长视角）',quality:'核心质量指标',trend:'30分钟质量趋势',defectTrend:'缺陷发生趋势',defectPareto:'缺陷类型帕累托',defectRanking:'缺陷类型排行',severityDistribution:'缺陷严重度构成',stationRanking:'责任工位定位',cameraRanking:'责任相机定位',stackDefectBySeverity:'缺陷严重度堆叠',defectPivot:'产品缺陷透视表',mappingExceptions:'映射异常明细',defectHeatmap:'时段×缺陷类型热力图',shiftCompare:'班次缺陷对比',defectTypeShare:'缺陷类型占比',defectCalendar:'日缺陷日历'}[m]||'自定义指标' }
function metricDescription(m){ return {quality:'适合负责人快速查看检测总数、OK、NG、良率等总体质量表现。',trend:'按时间观察产量、NG数和良率波动，适合班次复盘和异常追溯。',defectRanking:'按缺陷类型统计 Top 问题，适合定位产品质量主要矛盾。',stationRanking:'按工位统计异常数量，适合定位产线瓶颈。',cameraRanking:'按相机统计异常数量，适合排查设备或视角问题。',stackDefectBySeverity:'按严重度堆叠缺陷类型，适合区分高危/中危/低危问题。',defectPivot:'按产品动态生成缺陷列，适合产品维度横向对比。',mappingExceptions:'展示未能完成映射的数据，适合维护配置和接口联调。',defectHeatmap:'小时×缺陷类型的热力分布，一眼定位缺陷高发时段。',shiftCompare:'白班/夜班各缺陷类型对比，适合班组质量横向排名。',defectTypeShare:'缺陷类型构成占比（环形图），适合报周会一页看清主要矛盾。',defectCalendar:'按自然日的缺陷量日历热力图，看节律、看空档、找停机。'}[m]||'用于自定义统计口径，保存后在看板中生效。' }
function defaultMetricByType(t){ return {KPI:'quality',LINE:'trend',BAR:'stationRanking',STACK_BAR:'stackDefectBySeverity',RANK:'defectRanking',PIVOT:'defectPivot',PLANT_OVERVIEW:'plantOverview',PARETO:'defectPareto',SEVERITY:'severityDistribution',HEATMAP:'defectHeatmap',PIE:'defectTypeShare',CALENDAR:'defectCalendar'}[t]||'trend' }
function defaultDimensionsByMetric(m){ return {plantOverview:['time'],quality:['time'],trend:['time'],defectTrend:['time'],defectPareto:['defectType'],defectRanking:['defectType'],severityDistribution:['severity'],stationRanking:['workstation'],cameraRanking:['camera'],stackDefectBySeverity:['defectType','severity'],defectPivot:['product','defectType'],mappingExceptions:['camera','product','defectType'],defectHeatmap:['time','defectType'],shiftCompare:['shift','defectType'],defectTypeShare:['defectType'],defectCalendar:['time']}[m]||[] }
function widgetSort(a,b){ return Number(a.sortOrder||0)-Number(b.sortOrder||0)||Number(a.widgetId||0)-Number(b.widgetId||0) }
function cameraOptionLabel(c){ return (c.cameraName||c.cameraCode||'未命名相机')+(c.cameraCode?'（'+c.cameraCode+'）':'') }
function independentFilterText(w){ const f=parseJsonField(w.filterJson,{}), names=[]; if(f.productId) names.push('产品='+idName(metadata.products,'productId','productName',f.productId)); if(f.cameraId) names.push('相机='+idName(metadata.cameras,'cameraId','cameraName',f.cameraId)); if(f.defectType) names.push('缺陷='+f.defectType); if(f.severity) names.push('严重度='+severityText(f.severity)); return names.length?names.join(' / '):'独立筛选：全部范围' }
function idName(list,idKey,nameKey,id){ return list.find(x=>String(x[idKey])===String(id))?.[nameKey]||id }
function compactObject(obj){ const out={}; Object.keys(obj).forEach(k=>{ if(obj[k]!==null&&obj[k]!==undefined&&obj[k]!=='') out[k]=obj[k] }); return out }
function assertSuccess(res){ const body=res?.data||{}; if(body.code&&Number(body.code)!==200) throw new Error(body.message||'接口返回失败') }
function errorMessage(e){ return e.response?.data?.message||e.message||String(e) }
function clamp(v,min,max){ return Math.max(min,Math.min(max,v)) }
function number(v){ return Number(v||0).toLocaleString() }
function percent(v){ return Number(v||0).toFixed(2)+'%' }
function shortTime(v){ return String(v||'').replace('T',' ').slice(5,16) }
function jobTagType(s){ return {RUNNING:'warning',SUCCESS:'success',FAILED:'danger',SKIPPED:'info'}[s]||'info' }
function aggregationJobText(job){ const range=[job.startDate,job.endDate].filter(Boolean).join(' ~ ')||'未设置时间范围'; const rows=[]; if(job.qualityRows!=null) rows.push('质量'+number(job.qualityRows)); if(job.defectRows!=null) rows.push('缺陷'+number(job.defectRows)); return range+(rows.length?' · '+rows.join(' / '):'') }
function triggerSourceText(s){ return {MANUAL:'手动执行',SCHEDULE:'夜间自动',RETRY:'失败重试'}[s]||s||'-' }
</script>

<style scoped>
.line-analytics{display:flex;flex-direction:column;gap:18px}
.line-analytics{display:flex;flex-direction:column;gap:16px}
.hero-card{display:flex;justify-content:space-between;gap:16px;align-items:flex-start;padding:0;border:none;background:none;box-shadow:none}
.hero-card h2{margin:0 0 4px;font-size:20px;font-weight:700;line-height:1.3;color:var(--color-text)}.hero-card p{margin:0;font-size:12px;color:var(--color-text-secondary)}
.hero-actions,.filter-card,.ops-actions,.canvas-actions,.card-actions{display:flex;align-items:center;gap:10px;flex-wrap:wrap}.hero-actions{justify-content:flex-end}
.filter-card,.ops-card{display:flex;flex-wrap:wrap;align-items:center;gap:12px;padding:12px 14px;border-radius:14px;background:var(--color-bg-card);border:1px solid var(--color-border)}.ops-card{justify-content:space-between}.ops-card h3{margin:0 0 4px;color:var(--color-text);font-size:16px}.ops-card p{margin:0;color:var(--color-text-secondary);font-size:13px}
/* ★ 2026-11-04：时间范围快捷按钮组 + 日期选择器响应式宽度 */
.range-shortcuts{display:inline-flex;flex-shrink:0}
.range-picker{width:380px;max-width:100%}
/* ★ 2026-11-04：筛选控件自适应宽度（原为固定 px，窄屏必然溢出/换行错乱） */
.filter-ctrl{flex:1 1 180px;min-width:150px;max-width:220px}
.filter-ctrl.narrow{flex:0 1 140px;min-width:120px;max-width:150px}
/* P0-1：图片通道下「产品」筛选物理上不生效，就地标注，不静默吞掉 */
.filter-with-hint{display:inline-flex;align-items:center;gap:6px;flex:1 1 180px;min-width:150px;max-width:260px}
.filter-with-hint .filter-ctrl{min-width:0;max-width:none;flex:1 1 auto}
.filter-unsupported{flex:0 0 auto;padding:2px 6px;border-radius:6px;background:var(--color-warning-bg);color:var(--color-warning-text);font-size:11px;font-weight:700;cursor:help;white-space:nowrap}
/* P1：向导里已隐藏的指标给出汇总说明，避免用户以为「功能丢了」 */
.metric-hidden-hint{margin:-6px 0 14px 110px;padding:8px 12px;border-radius:10px;background:var(--color-bg-page);border:1px dashed var(--color-border-light);color:var(--color-text-secondary)}
.aggregation-card{align-items:flex-start;background:linear-gradient(135deg,var(--color-white) 0%,var(--color-bg-glow) 58%,var(--color-bg-page) 100%);border-color:var(--color-primary-lighter)}.aggregation-copy{max-width:860px}.ops-title-row,.panel-title-row{display:flex;align-items:center;justify-content:space-between;gap:10px;margin-bottom:6px}.job-list{display:flex;flex-wrap:wrap;gap:8px;margin-top:10px}.job-chip{display:inline-flex;align-items:center;gap:6px;padding:6px 9px;border-radius:999px;background:var(--color-bg-subtle);border:1px solid var(--color-border-strong);color:var(--color-text-muted);font-size:12px}.job-chip b{color:var(--color-text)}.job-chip em{font-style:normal;font-weight:800}.job-chip .status-success{color:var(--color-success)}.job-chip .status-running{color:var(--color-warning-dark)}.job-chip .status-failed{color:var(--color-error)}.job-chip .status-skipped{color:var(--color-text-secondary)}.schedule-line{display:flex;flex-wrap:wrap;gap:8px;margin-top:10px;color:var(--color-text-secondary);font-size:12px}.schedule-line b{color:var(--color-primary)}
/* ★ 2026-11-04：指标卡网格改为自适应列数。
   原来固定 repeat(6,1fr)，在「无良品样本」形态下只有 5 张卡 → 末尾留一格空白。
   改用 auto-fit + minmax，卡片数量变化时自动均分铺满，不留空位。 */
.kpi-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(168px,1fr));gap:12px}.kpi-card{padding:14px 16px;border-radius:14px;background:var(--color-bg-card);border:1px solid var(--color-border)}.kpi-card span{display:block;color:var(--color-text-secondary);font-size:12px;font-weight:600;margin-bottom:6px}.kpi-card strong{display:block;color:var(--color-text);font-size:28px;font-weight:700;line-height:1}.kpi-card small{display:block;margin-top:9px;color:var(--color-text-placeholder)}.kpi-card.ok strong{color:var(--color-success)}.kpi-card.ng strong,.kpi-card.warn strong{color:var(--color-error)}.kpi-card.yield strong{color:var(--color-primary)}.kpi-card.high strong{color:var(--color-error-dark)}.kpi-card.top .kpi-text{font-size:19px;line-height:1.25;word-break:break-all}
/* ★ 2026-11-04：良品样本未接入的状态卡（灰色中性态，与其它彩色指标卡区分） */
.kpi-card.pending{border-style:dashed;border-color:var(--color-border-light);background:var(--color-bg-page)}
.kpi-card.pending strong{color:var(--color-text-secondary);font-size:20px;line-height:1.3}
.kpi-card.pending small{color:var(--color-text-placeholder);line-height:1.5}.source-hint{display:flex;align-items:center;gap:10px;margin:-4px 0 4px;padding:9px 14px;border-radius:10px;font-size:12px;line-height:1.5;border:1px solid var(--color-primary-lighter);background:var(--color-primary-bg);color:var(--color-primary-active)}.source-hint b{font-weight:700;white-space:nowrap}.source-hint.src-defect_image{border-color:var(--color-warning-border-soft);background:var(--color-warning-bg-tint);color:#c2410c}.source-hint em{font-style:normal;color:var(--color-text-secondary)}.source-hint.src-warning{border-color:var(--color-warning-border);background:var(--color-warning-bg-soft);color:var(--color-warning-text)}.plant-overview-grid{grid-template-columns:repeat(7,minmax(0,1fr))}.plant-overview-grid b.high{color:var(--color-error)}.plant-overview-grid b.top{color:#c2410c;font-size:16px}.plant-overview-grid small{display:block;margin-top:4px;color:var(--color-text-placeholder);font-size:11px;font-weight:400}.presentation-quality-grid.plant-overview-grid{grid-template-columns:repeat(7,minmax(0,1fr))}.presentation-quality-grid b.high{color:var(--color-error)}.presentation-quality-grid b.top{color:#c2410c;font-size:22px}.presentation-quality-grid small{display:block;margin-top:6px;color:var(--color-text-placeholder);font-size:12px;font-weight:400}
.builder-layout{display:grid;grid-template-columns:220px minmax(0,1fr) 260px;gap:16px;align-items:start}.widget-palette,.config-panel,.canvas{border-radius:14px;background:var(--color-bg-card);border:1px solid var(--color-border)}.widget-palette,.config-panel{padding:16px;position:sticky;top:140px}.canvas{padding:16px;min-width:0}.widget-palette h3,.config-panel h3{margin:0 0 12px;font-size:16px;color:var(--color-text)}.panel-tip{margin:-4px 0 12px;color:var(--color-text-secondary);font-size:12px;line-height:1.6}
.widget-btn{width:100%;border:1px solid var(--color-border);background:var(--color-bg-page);border-radius:14px;padding:12px;text-align:left;margin-bottom:10px;cursor:pointer;transition:.15s}.widget-btn:hover{border-color:#93c5fd;background:var(--color-primary-bg);transform:translateY(-1px)}.widget-btn b{display:block;color:var(--color-text);margin-bottom:4px}.widget-btn span{color:var(--color-text-secondary);font-size:12px;line-height:1.5}
.canvas-head{display:flex;justify-content:space-between;align-items:flex-start;gap:12px;margin-bottom:14px}.canvas-head h3{margin:0 0 4px;font-size:15px;color:var(--color-text)}.canvas-head p{margin:0;color:var(--color-text-secondary);font-size:13px}.chart-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:14px}
/* ★ R-1/R-2：截断提示样式（暖色，提示"数据不完整"） */
.widget-truncation-hint{margin:-4px 0 10px}
.widget-truncation-hint :deep(.el-alert__content){font-size:12px;line-height:1.6}
.chart-card{position:relative;border:1px solid var(--color-border);border-radius:14px;padding:14px;background:var(--color-bg-card);min-height:280px;transition:.15s;overflow:hidden;cursor:grab}.chart-card:hover{border-color:var(--color-primary-light)}.chart-card.selected{border-color:#60a5fa;box-shadow:0 0 0 3px rgba(96,165,250,.18)}.chart-card.wide{grid-column:span 2}.chart-card.tall{min-height:380px}
.card-head{display:flex;justify-content:space-between;align-items:flex-start;gap:10px;margin-bottom:12px}.card-head h4{margin:0;color:var(--color-text);font-size:15px}.card-head span{display:block;margin-top:4px;color:var(--color-text-placeholder);font-size:12px}.card-actions{justify-content:flex-end;gap:6px;flex-shrink:0;padding:4px;border-radius:12px;background:var(--color-bg-page);border:1px solid var(--color-bg-hover)}.card-actions :deep(.el-button){margin-left:0}.echart-wrap,.table-wrap{min-height:220px}.echart-box{width:100%;height:var(--chart-height,260px)}
.quality-mini-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:10px}.quality-mini-grid div{padding:14px 12px;border-radius:14px;background:var(--color-bg-page);border:1px solid #edf2f7}.quality-mini-grid span{display:block;color:var(--color-text-secondary);font-size:12px;margin-bottom:8px}.quality-mini-grid b{color:var(--color-text);font-size:22px}.quality-mini-grid b.ok{color:var(--color-success)}.quality-mini-grid b.ng{color:var(--color-error)}.quality-mini-grid b.yield{color:var(--color-primary)}
.resize-handle{position:absolute;right:8px;bottom:8px;width:18px;height:18px;border-radius:6px;cursor:nwse-resize;background:linear-gradient(135deg,transparent 0 45%,var(--color-primary-light) 46% 55%,transparent 56%),linear-gradient(135deg,transparent 0 62%,#60a5fa 63% 72%,transparent 73%);opacity:.8}.selected-widget-card{padding:14px;border-radius:16px;background:linear-gradient(135deg,var(--color-primary-bg),var(--color-white));border:1px solid var(--color-primary-light);margin-bottom:12px}.selected-main strong{display:block;color:var(--color-text);font-size:15px;margin-bottom:5px}.selected-main span{display:block;color:var(--color-text-secondary);font-size:12px;line-height:1.5}.meta-list{display:flex;flex-direction:column;gap:8px;margin:12px 0}.meta-list p{display:flex;align-items:flex-start;justify-content:space-between;gap:10px;margin:0;padding:8px 0;border-top:1px dashed var(--color-primary-lighter)}.meta-list label{color:var(--color-text-secondary);font-size:12px;white-space:nowrap}.meta-list b{color:var(--color-text);font-size:12px;text-align:right;font-weight:800;line-height:1.5}.quick-actions{display:grid;grid-template-columns:1fr;gap:8px}.quick-actions :deep(.el-button){width:100%;margin-left:0}.config-box{padding:12px;border-radius:14px;background:var(--color-bg-page);border:1px solid var(--color-bg-hover);margin-bottom:12px}.config-box label{display:block;color:var(--color-text-secondary);font-size:12px;margin-bottom:6px}.config-box p{margin:6px 0 10px;color:var(--color-text-secondary);font-size:12px;line-height:1.6}.dimension-box{background:var(--color-bg-card)}.dim-tag{margin:0 6px 6px 0}.form-row{display:grid;grid-template-columns:1fr 1fr;gap:12px}.row-item{margin-bottom:18px}.independent-box{padding:12px;border-radius:12px;border:1px dashed var(--color-primary-light);background:var(--color-primary-bg);margin-bottom:8px}
.widget-guide{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:10px;margin-bottom:14px}.guide-step{display:flex;align-items:center;gap:8px;padding:10px;border-radius:14px;background:var(--color-bg-page);border:1px solid var(--color-border)}.guide-step b{display:grid;place-items:center;width:24px;height:24px;border-radius:50%;background:var(--color-primary);color:var(--color-white);font-size:12px}.guide-step span{display:block;color:var(--color-text);font-weight:800;font-size:13px}.guide-step small{display:block;color:var(--color-text-placeholder);font-size:11px}.metric-hint{display:flex;gap:8px;align-items:flex-start;padding:10px 12px;margin:-4px 0 14px 110px;border-radius:12px;background:var(--color-bg-page);border:1px solid var(--color-bg-hover)}.metric-hint strong{white-space:nowrap;color:var(--color-primary)}.metric-hint span{color:var(--color-text-secondary);font-size:13px;line-height:1.6}.dimension-checks{display:flex;flex-wrap:wrap;gap:8px}.dimension-checks :deep(.el-checkbox-button__inner){border-radius:999px!important;border:1px solid var(--color-primary-lighter)!important;box-shadow:none!important}.form-help{margin:8px 0 0;color:var(--color-text-placeholder);font-size:12px;line-height:1.6}.preview-panel{margin-top:4px;padding:14px;border-radius:14px;border:1px solid var(--color-primary-lighter);background:linear-gradient(135deg,var(--color-bg-glow),var(--color-white))}.preview-head{display:flex;justify-content:space-between;align-items:center;gap:12px;margin-bottom:12px}.preview-chart{width:100%;height:260px}.preview-table{max-height:260px;overflow:auto}
.primary-save-btn{display:inline-flex;align-items:center;justify-content:center;height:32px;padding:8px 15px;border:1px solid var(--color-primary);border-radius:4px;background:var(--color-primary);color:var(--color-white);font-size:14px;line-height:1;cursor:pointer;transition:.15s;margin-left:12px}.primary-save-btn:hover{background:var(--color-primary-active);border-color:var(--color-primary-active)}.primary-save-btn:disabled{cursor:not-allowed;opacity:.65}.save-confirm-panel{display:flex;gap:14px;padding:4px 2px}.save-confirm-icon{flex:0 0 38px;width:38px;height:38px;border-radius:50%;display:grid;place-items:center;background:var(--color-warning-bg);color:var(--color-warning-dark);font-weight:900;font-size:22px}.save-confirm-panel h3{margin:0 0 10px;color:var(--color-text);font-size:17px}.save-confirm-panel p{margin:8px 0;color:var(--color-text-muted);line-height:1.7}.save-confirm-panel b{color:var(--color-text)}.save-confirm-panel .risk-tip{padding:10px 12px;border-radius:12px;background:var(--color-primary-bg);border:1px solid var(--color-primary-light);color:var(--color-primary);font-size:13px}
.save-confirm-icon.danger{background:var(--color-error-bg);color:var(--color-error)}.save-confirm-panel .risk-tip.danger{background:var(--color-error-bg-tint);border-color:#fecdd3;color:#be123c}
.schedule-config-card,.job-table-card{padding:14px;border-radius:16px;border:1px solid var(--color-border);background:var(--color-bg-card);margin-bottom:14px}.schedule-config-card{background:linear-gradient(135deg,var(--color-primary-bg),var(--color-white))}.schedule-title,.job-table-head,.schedule-footer{display:flex;align-items:flex-start;justify-content:space-between;gap:14px}.schedule-title h3,.job-table-head h3{margin:0 0 4px;color:var(--color-text);font-size:16px}.schedule-title p,.job-table-head p{margin:0;color:var(--color-text-secondary);font-size:13px;line-height:1.6}.schedule-footer{align-items:center;color:var(--color-text-secondary);font-size:13px}.job-toolbar{display:flex;gap:10px;align-items:center}.job-detail{padding:10px 14px;border-radius:12px;background:var(--color-bg-page);color:var(--color-text-muted);line-height:1.7;white-space:pre-wrap}.job-detail p{margin:0 0 6px}.muted{color:var(--color-text-placeholder)}.pager-row{display:flex;justify-content:flex-end;margin-top:12px}
:global(.analytics-config-dialog.el-dialog),:global(.analytics-config-dialog .el-dialog){width:min(920px,calc(100vw - 32px))!important;max-height:92vh;display:flex;flex-direction:column}
:global(.analytics-config-dialog .el-dialog__body){overflow:auto;max-height:calc(92vh - 126px);padding-bottom:14px}
:global(.analytics-config-dialog .el-dialog__footer){position:sticky;bottom:0;z-index:2;background:var(--color-bg-card);border-top:1px solid var(--color-bg-hover);padding:12px 20px}
.presentation-dialog :deep(.el-dialog__header){display:none}.presentation-dialog :deep(.el-dialog__body){height:100vh;padding:0;background:#08111f}.presentation-shell{min-height:100vh;padding:22px;background:linear-gradient(135deg,#08111f 0%,var(--color-text) 54%,var(--color-neutral-900) 100%);color:var(--color-border)}.presentation-head{display:flex;justify-content:space-between;gap:20px;margin-bottom:16px;padding:16px 18px;border:1px solid rgba(148,163,184,.22);border-radius:20px;background:rgba(15,23,42,.72)}.presentation-head h2{margin:0 0 6px;font-size:26px;color:var(--color-white)}.presentation-head p{margin:0;color:var(--color-text-placeholder)}.presentation-actions{display:flex;gap:10px;flex-wrap:wrap}.presentation-kpis{display:grid;grid-template-columns:repeat(5,minmax(0,1fr));gap:12px;margin-bottom:16px}.presentation-kpis div{padding:15px 16px;border-radius:18px;background:rgba(255,255,255,.08);border:1px solid rgba(148,163,184,.18)}.presentation-kpis span{display:block;color:var(--color-text-placeholder);font-size:12px;margin-bottom:8px}.presentation-kpis strong{font-size:28px;color:var(--color-white)}.presentation-kpis .ok{color:#4ade80}.presentation-kpis .ng,.presentation-kpis .warn{color:#fb7185}.presentation-kpis .yield{color:#60a5fa}.presentation-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:16px}.presentation-grid.single{grid-template-columns:1fr}.presentation-card{padding:16px;border-radius:20px;background:rgba(255,255,255,.96);border:1px solid rgba(226,232,240,.9);min-height:360px;overflow:hidden;box-shadow:0 18px 36px rgba(0,0,0,.18)}.presentation-card.wide{grid-column:span 2}.presentation-card-head{display:flex;justify-content:space-between;align-items:flex-start;gap:12px;margin-bottom:10px}.presentation-card-head h3{margin:0;color:var(--color-text)}.presentation-card-head p{margin:4px 0 0;color:var(--color-text-secondary);font-size:12px}.presentation-echart{width:100%;height:var(--chart-height,330px)}.presentation-table-wrap{height:var(--chart-height,330px);min-height:260px}.presentation-quality-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:12px}.presentation-quality-grid div{padding:18px;border-radius:16px;background:var(--color-bg-page);border:1px solid var(--color-border-strong)}.presentation-quality-grid span{display:block;color:var(--color-text-secondary);font-size:13px;margin-bottom:10px}.presentation-quality-grid b{font-size:30px;color:var(--color-text)}.presentation-quality-grid b.ok{color:var(--color-success)}.presentation-quality-grid b.ng{color:var(--color-error)}.presentation-quality-grid b.yield{color:var(--color-primary)}
@media(max-width:1500px){.plant-overview-grid,.presentation-quality-grid.plant-overview-grid{grid-template-columns:repeat(4,minmax(0,1fr))}}@media(max-width:1280px){.builder-layout{grid-template-columns:1fr}.widget-palette,.config-panel{position:static}.kpi-grid{grid-template-columns:repeat(auto-fit,minmax(150px,1fr))}.presentation-grid{grid-template-columns:1fr}.presentation-card.wide{grid-column:span 1}}@media(max-width:760px){.hero-card,.canvas-head,.presentation-head,.schedule-title,.job-table-head,.schedule-footer{flex-direction:column}.chart-grid,.form-row,.widget-guide{grid-template-columns:1fr}.metric-hint{margin-left:0}.chart-card.wide{grid-column:span 1}.quality-mini-grid,.presentation-quality-grid{grid-template-columns:1fr}.presentation-kpis{grid-template-columns:repeat(2,minmax(0,1fr))}}

.wizard-presets { display: grid; grid-template-columns: 150px repeat(4, minmax(0, 1fr)); gap: 10px; align-items: stretch; margin: 12px 0 16px; padding: 12px; border: 1px solid var(--color-primary-lighter); border-radius: 14px; background: var(--color-bg-glow); }
.preset-copy { display: flex; flex-direction: column; justify-content: center; gap: 4px; }
.preset-copy strong { color: var(--color-primary-active); font-size: 14px; }
.preset-copy span { color: var(--color-text-secondary); font-size: 12px; line-height: 1.5; }
.preset-btn { text-align: left; border: 1px solid var(--color-primary-light); background: var(--color-bg-card); border-radius: 12px; padding: 10px 12px; cursor: pointer; transition: all .2s; }
.preset-btn:hover { border-color: var(--color-primary); box-shadow: 0 8px 18px rgba(37,99,235,.12); transform: translateY(-1px); }
.preset-btn b { display: block; color: var(--color-text); font-size: 13px; margin-bottom: 4px; }
.preset-btn small { color: var(--color-text-secondary); line-height: 1.5; }
@media (max-width: 1100px) { .wizard-presets { grid-template-columns: repeat(2, minmax(0, 1fr)); } }

/* 2026-11-17：内置工厂质量看板 —— 隐藏两侧配置栏后画布占满宽度 */
.builder-layout.builtin-layout{grid-template-columns:minmax(0,1fr)}
/* 高级筛选收起时的状态提示（当前产线 + 数据源），替代一排下拉占满一行 */
.filter-inline-note{font-size:12px;color:var(--color-text-secondary);margin-left:4px}
</style>

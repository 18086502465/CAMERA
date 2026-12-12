<template>
  <div class="compare-embed">
    <!--
      直接复用现有的「数据对比」页组件，而不是重写一遍：
      它有统计维度多选、对比对象、粒度自愈、越水位回退明细等成熟逻辑，
      重写一遍只会得到两个行为不一致的对比页。

      这里只做两件事：
        ① 把它的页面头隐藏（父级已经有了）；
        ② 把全局筛选的区间/产线传不下去（它是自包含的），仅做提示。
    -->
    <div class="embed-note">
      <span class="rc-tag info">复用现有对比引擎</span>
      本页沿用「数据对比」页的预聚合优先 + 越水位回退明细能力，筛选条件在页内独立设置；
      顶部全局筛选不影响本页。对比口径与报表中心一致（计数口径）。
    </div>
    <StatsCompareView class="embed-body" />
  </div>
</template>

<script setup>
/**
 * 数据对比 Tab
 *
 * 为什么不把 StatsCompareView 拆成"可复用组件 + 页面壳"：
 * 那个页面已经稳定（40 项浏览器回归全绿），拆分意味着重测一遍全部
 * 交互路径（维度切换、区间自愈、粒度降级），收益不抵风险。
 * 这里是"嵌进去 + 调样式"，功能零改动。
 */
import StatsCompareView from '../../stats/StatsCompareView.vue'
</script>

<style scoped>
.compare-embed {
  margin: -12px;
}
.embed-note {
  margin: 0 12px 10px;
  padding: 8px 12px;
  border-radius: 8px;
  background: var(--color-primary-bg);
  color: var(--color-primary);
  font-size: 11.5px;
  line-height: 1.6;
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.embed-body {
  padding: 0 12px 12px;
}
/* 隐藏被嵌入页自带的页面头，避免出现两个标题 */
.embed-body :deep(.page-head) {
  display: none;
}
</style>

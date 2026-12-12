package com.wms.system.api;

import com.wms.shared.common.ResultVO;
import com.wms.system.infra.repository.PageTabRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 页面页签展示配置 API（2026-12-11 新增）。
 *
 * <p>设计要点：
 * <ul>
 *   <li><b>读</b>：{@code GET /api/v1/system/page-tabs} —— 登录用户均可读，只返回
 *       「当前用户可见」的页签；管理员带 {@code ?all=1} 可看到含隐藏项的全量列表
 *       （用于排查"页签怎么不见了"）。</li>
 *   <li><b>写</b>：{@code PUT /api/v1/system/page-tabs/{tabKey}} —— 仅管理员。
 *       {@code /api/v1/system/**} 在 SecurityConfig 里已限定 PUT 需 ADMIN，这里是双保险。</li>
 *   <li><b>生效时机</b>：前端只在**登录时**拉取并本地缓存，因此改库/调接口后
 *       必须重新登录才生效 —— 刻意如此，避免管理员改一行配置把在线用户正在用的
 *       页面顶掉（见 {@code 14_page_tab.sql} 表注释）。</li>
 * </ul>
 *
 * <p>返回结构：{@code {configured: boolean, tabs: [...]}}。
 * {@code configured=false} 表示表内一行都没有（未初始化），前端据此回退内置默认页签 ——
 * 这个标记不能省，否则「管理员把页签全隐藏」会被前端误判成「没配置」而全部放出来。
 */
@RestController
@RequestMapping("/api/v1/system/page-tabs")
public class PageTabController {

    private static final Logger log = LoggerFactory.getLogger(PageTabController.class);

    /** 图标白名单：必须与前端 {@code utils/page-tabs.js} 的 PAGE_TAB_ICONS 一致。 */
    private static final List<String> ICON_WHITELIST = Arrays.asList(
            "camera", "image", "chart", "calendar", "alert", "server", "license", "compare", "report");

    @Autowired
    private PageTabRepository pageTabRepository;

    /**
     * 读取页签配置。
     *
     * @param all 管理员传 true/1 时返回含隐藏项的全量列表（普通用户该参数被忽略）
     */
    @GetMapping
    public ResultVO<Map<String, Object>> list(@RequestParam(value = "all", required = false) String all) {
        pageTabRepository.ensureTable();
        boolean admin = isAdmin();

        List<Map<String, Object>> tabs;
        if (admin && isTruthy(all)) {
            tabs = pageTabRepository.listAll();
        } else {
            tabs = pageTabRepository.listVisibleForRole(admin);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        // 空表 = 未初始化（前端回退内置默认）；非空但 tabs 为空 = 管理员全部隐藏（前端什么都不显示）
        data.put("configured", pageTabRepository.hasAnyRow());
        data.put("tabs", tabs);
        return ResultVO.success(data);
    }

    /**
     * 修改单个页签（隐藏/展示、排序、名称、图标、最低角色）。仅管理员。
     *
     * <p>不提供 DELETE：删行会让页签彻底消失且无法在前端恢复，隐藏用 {@code isVisible=0}。
     */
    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping("/{tabKey}")
    public ResultVO<Map<String, Object>> update(@PathVariable("tabKey") String tabKey,
                                                @RequestBody Map<String, Object> body) {
        pageTabRepository.ensureTable();
        if (tabKey == null || tabKey.trim().isEmpty()) {
            return ResultVO.fail(422, "tabKey 不能为空", null);
        }
        if (body == null) {
            return ResultVO.fail(422, "请求体不能为空", null);
        }

        Integer isVisible = intValue(body.get("isVisible"));
        Integer minRole = intValue(body.get("minRole"));
        Integer sortOrder = intValue(body.get("sortOrder"));
        String tabName = str(body.get("tabName"));
        String routePath = str(body.get("routePath"));
        String iconKey = str(body.get("iconKey"));

        if (isVisible != null && isVisible != 0 && isVisible != 1) {
            return ResultVO.fail(422, "isVisible 仅支持 0 或 1", null);
        }
        if (minRole != null && minRole != 0 && minRole != 1) {
            return ResultVO.fail(422, "minRole 仅支持 0（所有登录用户）或 1（仅管理员）", null);
        }
        if (routePath != null) {
            String p = routePath.trim();
            if (!p.startsWith("/") || p.startsWith("//")) {
                return ResultVO.fail(422, "routePath 必须以单个 / 开头，例如 /camera-status", null);
            }
        }
        if (iconKey != null && !iconKey.trim().isEmpty() && !ICON_WHITELIST.contains(iconKey.trim())) {
            return ResultVO.fail(422, "iconKey 仅支持：" + String.join(" / ", ICON_WHITELIST), null);
        }
        if (tabName != null && tabName.trim().isEmpty()) {
            return ResultVO.fail(422, "tabName 不能为空", null);
        }

        int updated;
        try {
            updated = pageTabRepository.updateTab(
                    tabKey.trim(), isVisible, sortOrder,
                    tabName == null ? null : tabName.trim(),
                    routePath == null ? null : routePath.trim(),
                    iconKey == null ? null : (iconKey.trim().isEmpty() ? "" : iconKey.trim()),
                    minRole);
        } catch (Exception e) {
            log.error("[page-tabs] 更新页签失败 tabKey={}: {}", tabKey, e.getMessage(), e);
            return ResultVO.fail(500, "更新失败：" + e.getMessage(), null);
        }

        if (updated == 0) {
            return ResultVO.fail(404, "页签不存在：" + tabKey, null);
        }

        Map<String, Object> data = new HashMap<>();
        data.put("updated", updated);
        data.put("tabKey", tabKey);
        return ResultVO.success(data, "已保存，用户重新登录后生效");
    }

    // ==================== 内部工具 ====================

    private boolean isAdmin() {
        try {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth == null || !auth.isAuthenticated()) {
                return false;
            }
            for (GrantedAuthority authority : auth.getAuthorities()) {
                if ("ROLE_ADMIN".equals(authority.getAuthority())) {
                    return true;
                }
            }
        } catch (Exception e) {
            log.debug("获取当前用户角色失败: {}", e.getMessage());
        }
        return false;
    }

    private static boolean isTruthy(String value) {
        if (value == null) {
            return false;
        }
        String v = value.trim();
        return "1".equals(v) || "true".equalsIgnoreCase(v) || "yes".equalsIgnoreCase(v);
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Integer intValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        try {
            String s = String.valueOf(value).trim();
            return s.isEmpty() ? null : Integer.valueOf(s);
        } catch (Exception e) {
            return null;
        }
    }
}

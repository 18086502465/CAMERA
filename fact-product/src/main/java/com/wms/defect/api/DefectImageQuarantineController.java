package com.wms.defect.api;

import com.wms.defect.app.DefectImageQuarantine;
import com.wms.defect.app.ImageMagic;
import com.wms.shared.common.ResultVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 缺陷图片「校验失败样本」隔离区诊断接口（2026-12-08 新增）。
 *
 * <p><b>为什么存在</b>：上传通道在 {@code ImageIO.read} 返回 null 时会拒绝图片，
 * 原实现顺手把已落盘文件删掉 —— 现场 14 天 4174 次失败，样本全毁，研发无法定性。
 * 现在失败样本移入隔离目录，本接口提供「看得到、拿得到」的取证通道：
 * <ul>
 *   <li>{@code GET /quarantine} 列表：每条带魔数探测结论（真实格式、是否截断、能否被浏览器渲染）；</li>
 *   <li>{@code GET /quarantine/file?path=...} 下载原始字节，供本地用 {@code file}/{@code exiftool} 复核。</li>
 * </ul>
 *
 * <p><b>鉴权</b>：两个端点都要求 {@code ROLE_ADMIN}。隔离样本是「设备端原始字节」，
 * 可能含任意内容，绝不能像 {@code /defect-images/file/**} 那样 permitAll；
 * 且隔离目录刻意放在 {@code upload.dir} <b>之外</b>，从物理上也不在免鉴权读取路径内。
 */
@RestController
@RequestMapping("/api/v1/defect-images/quarantine")
@Slf4j
public class DefectImageQuarantineController {

    @Autowired
    private DefectImageQuarantine quarantine;

    /**
     * 列出隔离样本（最新在前）。
     *
     * @param limit 返回条数上限，默认 200，硬上限 2000
     */
    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<ResultVO<Map<String, Object>>> list(
            @RequestParam(value = "limit", required = false, defaultValue = "200") int limit) {
        List<DefectImageQuarantine.QuarantineRecord> records = quarantine.list(limit);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("enabled", quarantine.isEnabled());
        data.put("root", quarantine.root().toString());
        data.put("total", records.size());
        data.put("records", records);
        return ResponseEntity.ok(ResultVO.success(data));
    }

    /**
     * 下载隔离样本的原始字节。
     *
     * <p>响应头 {@code Content-Disposition: attachment} —— 强制下载而不是内联渲染：
     * 隔离样本是「未通过校验的原始字节」，可能是截断文件、HEIF、甚至根本不是图片，
     * 内联渲染有 XSS/内容嗅探风险（与 SEC-01 移除 svg 的同一条理由）。
     *
     * @param path 相对隔离根目录的路径（取自列表接口的 {@code relativePath}）
     */
    @GetMapping("/file")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Resource> download(@RequestParam("path") String path) {
        Path target = quarantine.resolveInside(path);
        if (target == null || !Files.isRegularFile(target)) {
            return ResponseEntity.notFound().build();
        }
        // 绝不提供 sidecar JSON 以外的任意文件：只允许样本本体与其 sidecar
        String name = target.getFileName().toString();
        if (name.endsWith(".json")) {
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\""
                            + UriUtils.encode(name, StandardCharsets.UTF_8) + "\"")
                    .body(new FileSystemResource(target));
        }
        String detected = detectFormatOf(target);
        if (detected == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\""
                        + UriUtils.encode(name, StandardCharsets.UTF_8) + "\"")
                .header("X-Detected-Format", detected)
                .body(new FileSystemResource(target));
    }

    /**
     * 复核一次：读样本头部字节重新探测格式。
     *
     * <p>下载响应里带 {@code X-Detected-Format}，让研发用浏览器「另存为」之前
     * 就知道这个文件到底是什么 —— 免得拿到一堆截断 JPEG 还在猜相机编码。
     */
    private String detectFormatOf(Path file) {
        try {
            byte[] head = new byte[32];
            int n;
            try (java.io.InputStream in = Files.newInputStream(file)) {
                int total = 0;
                int r;
                while (total < head.length && (r = in.read(head, total, head.length - total)) > 0) {
                    total += r;
                }
                n = total;
            }
            if (n <= 0 || !StringUtils.hasText(file.getFileName().toString())) {
                return null;
            }
            return ImageMagic.detect(head, n);
        } catch (Exception e) {
            log.warn("隔离样本格式复核失败: {} {}", file, e.getMessage());
            return null;
        }
    }
}

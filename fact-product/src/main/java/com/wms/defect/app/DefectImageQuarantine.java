package com.wms.defect.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

/**
 * 缺陷图片「校验失败样本」隔离区。
 *
 * <p><b>2026-12-08 新增（现场排查 P0）。</b>原实现 {@code DefectImageServiceImpl#saveFile}
 * 在 {@code ImageIO.read} 返回 null 时抛异常并 {@code Files.deleteIfExists(target)}
 * <b>销毁已落盘文件</b>。现场实测 14 天 4174 次失败（460/480 工位），但因为样本被删，
 * 研发<b>永远拿不到证据</b>去判断到底是：
 * <ul>
 *   <li>相机输出的格式不被 JDK8 ImageIO 支持（会 100% 稳定失败）；还是</li>
 *   <li>传输截断 / multipart 边界错位（会间歇爆发 —— 现场数据支持这一种：
 *       12-07 全天 0 失败，而 12-05/12-06 失败率 41%~53%）。</li>
 * </ul>
 * 本类把失败样本<b>移入隔离目录而不是删除</b>，同时写一份 sidecar JSON 记录魔数探测结论，
 * 让「下次再失败时能直接定性」。
 *
 * <p><b>目录位置</b>：默认取 {@code defect-image.upload.dir} 的<b>兄弟目录</b>
 * {@code defect-images-quarantine}。两个原因：
 * <ol>
 *   <li>与图片同盘（现场是 500G 数据盘），移动是同文件系统 rename，不产生额外 I/O 放大；</li>
 *   <li><b>不能</b>放在 upload.dir 内部 —— {@code GET /api/v1/defect-images/file/**} 是
 *       <b>permitAll</b>（见 {@code SecurityConfig}），隔离样本一旦落在其下就等于
 *       对全网免鉴权暴露。</li>
 * </ol>
 *
 * <p><b>容量</b>：按 {@code retain-days}（默认 14 天）自动清理日期目录，写入时低频触发
 * （每小时至多一次），不需要额外 cron。
 */
@Component
@Slf4j
public class DefectImageQuarantine {

    private static final DateTimeFormatter DAY_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final int HEAD_BYTES = 32;
    private static final int TAIL_BYTES = 16;
    /** 清理动作的最小间隔：每小时至多扫一次日期目录 */
    private static final long PURGE_INTERVAL_MS = 60 * 60 * 1000L;

    /** 是否启用隔离（关闭则退化为原行为：删除失败文件） */
    @Value("${defect-image.quarantine.enabled:true}")
    private boolean enabled;

    /** 隔离根目录。留空则取 upload.dir 的兄弟目录 defect-images-quarantine */
    @Value("${defect-image.quarantine.dir:}")
    private String configuredDir;

    /** 隔离样本保留天数，默认 14（足够覆盖一个排查周期，又不会撑爆磁盘） */
    @Value("${defect-image.quarantine.retain-days:14}")
    private int retainDays;

    @Value("${defect-image.upload.dir:D:/45344/runtime/uploads/defect-images/}")
    private String uploadDir;

    @Autowired
    private ObjectMapper objectMapper;

    private volatile long lastPurgeAt = 0L;

    /** 隔离一条记录的结果，供调用方写日志/入库。 */
    public static class QuarantineRecord {
        public String originalFileName;
        public String savedFileName;
        public String cameraId;
        public String declaredExtension;
        public long fileSize;
        public String detectedFormat;
        public boolean truncated;
        public boolean browserRenderable;
        public boolean jdk8Decodable;
        public String headHex;
        public String tailHex;
        public String reason;
        public String errorMessage;
        public String quarantinedAt;
        /** 相对隔离根目录的路径（正斜杠） */
        public String relativePath;
        /** 绝对路径 */
        public String absolutePath;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 隔离根目录（绝对、规范化）。
     *
     * <p>未显式配置时取 {@code upload.dir} 的兄弟目录，保证与图片同盘且不在
     * permitAll 读取路径之内。
     */
    public Path root() {
        if (StringUtils.hasText(configuredDir)) {
            return Paths.get(configuredDir).toAbsolutePath().normalize();
        }
        Path upload = Paths.get(uploadDir).toAbsolutePath().normalize();
        Path parent = upload.getParent();
        if (parent == null) {
            // upload.dir 就是根目录这种极端配置：退到其下一级隐藏目录
            return upload.resolve(".quarantine").normalize();
        }
        return parent.resolve(upload.getFileName().toString() + "-quarantine").normalize();
    }

    /**
     * 把校验失败的文件移入隔离区，并写 sidecar 诊断信息。
     *
     * @param failedFile  已落盘但校验失败的文件
     * @param original    设备端原始文件名
     * @param cameraId    相机编码
     * @param reason      失败分类码（如 IMAGE_CONTENT_INVALID）
     * @param errorMessage 原始异常信息
     * @return 隔离记录；未启用或隔离失败返回 {@code null}
     */
    public QuarantineRecord quarantine(Path failedFile, String original, String cameraId,
                                       String reason, String errorMessage) {
        if (!enabled || failedFile == null || !Files.exists(failedFile)) {
            return null;
        }
        try {
            Path root = root();
            Path dir = root.resolve(LocalDateTime.now().format(DAY_FORMATTER))
                           .resolve(sanitize(cameraId));
            Files.createDirectories(dir);

            QuarantineRecord rec = new QuarantineRecord();
            rec.originalFileName = original;
            rec.savedFileName = failedFile.getFileName().toString();
            rec.cameraId = cameraId;
            rec.declaredExtension = extensionOf(original);
            rec.reason = reason;
            rec.errorMessage = errorMessage;
            rec.quarantinedAt = LocalDateTime.now().toString();

            byte[] head = new byte[HEAD_BYTES];
            byte[] tail = new byte[TAIL_BYTES];
            int headLen = readHead(failedFile, head);
            int tailLen = readTail(failedFile, tail);
            rec.fileSize = Files.size(failedFile);
            rec.detectedFormat = ImageMagic.detect(head, headLen);
            rec.truncated = ImageMagic.looksTruncated(rec.detectedFormat, tail, tailLen, rec.fileSize);
            rec.browserRenderable = ImageMagic.browserRenderable(rec.detectedFormat);
            rec.jdk8Decodable = ImageMagic.jdk8ImageIoDecodable(rec.detectedFormat);
            rec.headHex = ImageMagic.hexPrefix(head, headLen, 12);
            rec.tailHex = ImageMagic.hexPrefix(tail, tailLen, 8);

            Path target = dir.resolve(rec.savedFileName);
            move(failedFile, target);
            rec.absolutePath = target.toString();
            rec.relativePath = root.relativize(target).toString().replace('\\', '/');

            Path sidecar = dir.resolve(rec.savedFileName + ".json");
            try {
                objectMapper.writerWithDefaultPrettyPrinter().writeValue(sidecar.toFile(), rec);
            } catch (Exception sidecarEx) {
                log.warn("隔离样本 sidecar 写入失败（样本本身已保留）: {}", sidecarEx.getMessage());
            }

            log.warn("缺陷图片校验失败样本已隔离: camera={} file={} reason={} size={}B detected={} "
                            + "truncated={} browserRenderable={} jdk8Decodable={} head=[{}] quarantine={}",
                    cameraId, original, reason, rec.fileSize, rec.detectedFormat,
                    rec.truncated ? "YES" : "NO", rec.browserRenderable ? "YES" : "NO",
                    rec.jdk8Decodable ? "YES" : "NO", rec.headHex, rec.relativePath);

            purgeExpiredIfDue(root);
            return rec;
        } catch (Exception e) {
            // 隔离失败绝不能让失败文件无限堆积：兜底删除，保持原有「不留垃圾」语义
            log.warn("隔离失败样本时出错，改为删除以免堆积: {}", e.getMessage());
            try {
                Files.deleteIfExists(failedFile);
            } catch (IOException ignore) {
                log.warn("隔离失败后的兜底删除也失败: {}", failedFile);
            }
            return null;
        }
    }

    /** 列出隔离样本（按 sidecar mtime 倒序），供诊断接口使用。 */
    public List<QuarantineRecord> list(int limit) {
        Path root = root();
        if (!Files.isDirectory(root)) {
            return Collections.emptyList();
        }
        int cap = limit <= 0 ? 200 : Math.min(limit, 2000);
        List<QuarantineRecord> out = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(root, 3)) {
            List<Path> sidecars = new ArrayList<>();
            stream.filter(p -> p.getFileName().toString().endsWith(".json"))
                  .forEach(sidecars::add);
            sidecars.sort((a, b) -> Long.compare(lastModified(b), lastModified(a)));
            for (int i = 0; i < sidecars.size() && out.size() < cap; i++) {
                try {
                    QuarantineRecord rec = objectMapper.readValue(sidecars.get(i).toFile(), QuarantineRecord.class);
                    out.add(rec);
                } catch (Exception readEx) {
                    log.debug("隔离 sidecar 解析失败: {} {}", sidecars.get(i), readEx.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("列出隔离样本失败: {}", e.getMessage());
        }
        return out;
    }

    /** 把相对路径解析为隔离区内的绝对路径；越界（路径穿越）返回 {@code null}。 */
    public Path resolveInside(String relative) {
        if (!StringUtils.hasText(relative)) {
            return null;
        }
        Path root = root();
        Path target = root.resolve(relative.replace('\\', '/')).normalize();
        return target.startsWith(root) ? target : null;
    }

    /** 清理超过 retain-days 的日期目录（低频触发）。 */
    private void purgeExpiredIfDue(Path root) {
        long now = System.currentTimeMillis();
        if (now - lastPurgeAt < PURGE_INTERVAL_MS) {
            return;
        }
        lastPurgeAt = now;
        try {
            if (!Files.isDirectory(root)) {
                return;
            }
            LocalDate deadline = LocalDate.now().minusDays(Math.max(1, retainDays));
            List<Path> expired = new ArrayList<>();
            try (Stream<Path> days = Files.list(root)) {
                days.filter(Files::isDirectory).forEach(p -> {
                    String name = p.getFileName().toString();
                    try {
                        LocalDate d = LocalDate.parse(name, DAY_FORMATTER);
                        if (d.isBefore(deadline)) {
                            expired.add(p);
                        }
                    } catch (Exception ignore) {
                        // 非日期目录（例如误放的文件）一律不动
                    }
                });
            }
            for (Path p : expired) {
                deleteRecursively(p);
                log.info("隔离样本超期清理: {}（保留 {} 天）", p.getFileName(), retainDays);
            }
        } catch (Exception e) {
            log.warn("隔离区清理失败（不影响上传主流程）: {}", e.getMessage());
        }
    }

    private void deleteRecursively(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> all = new ArrayList<>();
            walk.forEach(all::add);
            Collections.reverse(all);
            for (Path p : all) {
                Files.deleteIfExists(p);
            }
        }
    }

    private void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException moveEx) {
            // 跨文件系统时 move 会失败，退化为 copy + delete
            Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
            Files.deleteIfExists(from);
        }
    }

    private int readHead(Path file, byte[] buf) {
        try (InputStream in = Files.newInputStream(file)) {
            int n = 0;
            while (n < buf.length) {
                int r = in.read(buf, n, buf.length - n);
                if (r < 0) {
                    break;
                }
                n += r;
            }
            return n;
        } catch (IOException e) {
            return 0;
        }
    }

    private int readTail(Path file, byte[] buf) {
        try {
            long size = Files.size(file);
            if (size <= 0) {
                return 0;
            }
            long start = Math.max(0L, size - buf.length);
            try (InputStream in = Files.newInputStream(file)) {
                long skipped = 0L;
                while (skipped < start) {
                    long s = in.skip(start - skipped);
                    if (s <= 0) {
                        break;
                    }
                    skipped += s;
                }
                int n = 0;
                while (n < buf.length) {
                    int r = in.read(buf, n, buf.length - n);
                    if (r < 0) {
                        break;
                    }
                    n += r;
                }
                return n;
            }
        } catch (IOException e) {
            return 0;
        }
    }

    private long lastModified(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private String extensionOf(String name) {
        if (name == null) {
            return "";
        }
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase();
    }

    private String sanitize(String segment) {
        if (!StringUtils.hasText(segment)) {
            return "unknown-camera";
        }
        return segment.replaceAll("[\\\\/:*?\"<>|]", "_");
    }
}

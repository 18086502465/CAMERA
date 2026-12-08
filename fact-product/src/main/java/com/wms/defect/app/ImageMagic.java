package com.wms.defect.app;

import java.nio.charset.StandardCharsets;

/**
 * 图片文件魔数（magic number）探测器。
 *
 * <p><b>为什么需要</b>：2026-12-08 现场排查发现，460/480 工位存在大量
 * 「扩展名是 {@code .jpg} 但 {@code ImageIO.read} 返回 null」的上传失败
 * （14 天 4174 次）。原实现在校验失败后直接 {@code Files.deleteIfExists}，
 * 失败样本被销毁，导致<b>永远无法定性到底是「格式不兼容」还是「传输截断」</b>。
 *
 * <p>本类只做一件事：只看文件头/文件尾的字节，回答两个问题——
 * <ol>
 *   <li>这个文件<b>自称</b>是什么格式（不看扩展名）；</li>
 *   <li>它是否<b>完整</b>（JPEG 有没有 {@code FFD9} 结束符、PNG 有没有 {@code IEND}）。</li>
 * </ol>
 * 第二个问题正是区分「相机输出格式不被 JDK8 ImageIO 支持」与
 * 「网络/缓冲区导致传输截断」的关键判据 —— 前者会 100% 稳定失败，
 * 后者呈间歇性爆发（现场实测 12-07 全天 0 失败、12-05/12-06 失败率 41%~53%）。
 *
 * <p><b>纯函数、无状态、无外部依赖</b>，便于单测与在任意位置复用。
 */
public final class ImageMagic {

    /** 无法识别的格式 */
    public static final String UNKNOWN = "UNKNOWN";
    /** 文件长度不足以判断（通常 < 4 字节） */
    public static final String TOO_SHORT = "TOO_SHORT";
    /** 文件内容全为 0x00（典型于「写入未完成」或磁盘/缓冲区异常） */
    public static final String ALL_ZERO = "ALL_ZERO";

    private ImageMagic() {
    }

    /**
     * 按文件头字节识别真实格式（<b>不看扩展名</b>）。
     *
     * @param head 文件头字节（建议至少 16 字节）
     * @param len  有效字节数
     * @return 格式名，如 {@code JPEG} / {@code PNG} / {@code HEIF}；无法识别返回 {@link #UNKNOWN}
     */
    public static String detect(byte[] head, int len) {
        if (head == null || len < 4) {
            return TOO_SHORT;
        }
        if (isAllZero(head, len)) {
            return ALL_ZERO;
        }
        // JPEG：FF D8 FF
        if (u8(head, 0) == 0xFF && u8(head, 1) == 0xD8 && u8(head, 2) == 0xFF) {
            return "JPEG";
        }
        // PNG：89 50 4E 47 0D 0A 1A 0A
        if (len >= 8 && u8(head, 0) == 0x89 && u8(head, 1) == 0x50 && u8(head, 2) == 0x4E
                && u8(head, 3) == 0x47 && u8(head, 4) == 0x0D && u8(head, 5) == 0x0A
                && u8(head, 6) == 0x1A && u8(head, 7) == 0x0A) {
            return "PNG";
        }
        // GIF：GIF87a / GIF89a
        if (u8(head, 0) == 0x47 && u8(head, 1) == 0x49 && u8(head, 2) == 0x46 && u8(head, 3) == 0x38) {
            return "GIF";
        }
        // BMP：BM
        if (u8(head, 0) == 0x42 && u8(head, 1) == 0x4D) {
            return "BMP";
        }
        // RIFF 容器：WEBP / AVI / WAV
        if (len >= 12 && u8(head, 0) == 0x52 && u8(head, 1) == 0x49 && u8(head, 2) == 0x46 && u8(head, 3) == 0x46) {
            String tag = ascii(head, 8, 4);
            if ("WEBP".equals(tag)) {
                return "WEBP";
            }
            if ("AVI ".equals(tag)) {
                return "AVI";
            }
            if ("WAVE".equals(tag)) {
                return "WAV";
            }
            return "RIFF_" + tag.trim();
        }
        // JPEG 2000：00 00 00 0C 6A 50 20 20
        if (len >= 8 && u8(head, 0) == 0x00 && u8(head, 1) == 0x00 && u8(head, 2) == 0x00 && u8(head, 3) == 0x0C
                && u8(head, 4) == 0x6A && u8(head, 5) == 0x50) {
            return "JPEG2000";
        }
        // TIFF：II*\0 或 MM\0*
        if ((u8(head, 0) == 0x49 && u8(head, 1) == 0x49 && u8(head, 2) == 0x2A && u8(head, 3) == 0x00)
                || (u8(head, 0) == 0x4D && u8(head, 1) == 0x4D && u8(head, 2) == 0x00 && u8(head, 3) == 0x2A)) {
            return "TIFF";
        }
        // ISO-BMFF 容器（offset 4 = "ftyp"）：HEIF/HEIC/AVIF/MP4
        if (len >= 12 && ascii(head, 4, 4).equals("ftyp")) {
            String brand = ascii(head, 8, 4).toLowerCase();
            if (brand.startsWith("hei") || brand.startsWith("mif") || brand.startsWith("msf")) {
                return "HEIF";
            }
            if (brand.startsWith("avif") || brand.startsWith("avis")) {
                return "AVIF";
            }
            if (brand.startsWith("mp4") || brand.startsWith("isom") || brand.startsWith("iso2")) {
                return "MP4";
            }
            return "ISOBMFF_" + brand;
        }
        // Matroska / WebM：1A 45 DF A3
        if (u8(head, 0) == 0x1A && u8(head, 1) == 0x45 && u8(head, 2) == 0xDF && u8(head, 3) == 0xA3) {
            return "MATROSKA";
        }
        // MPEG 视频：00 00 01 BA / 00 00 01 B3
        if (u8(head, 0) == 0x00 && u8(head, 1) == 0x00 && u8(head, 2) == 0x01
                && (u8(head, 3) == 0xBA || u8(head, 3) == 0xB3)) {
            return "MPEG";
        }
        // 以下为「根本不是图片」，多为传输层串流或代理污染
        if (len >= 4 && u8(head, 0) == 0x50 && u8(head, 1) == 0x4B && u8(head, 2) == 0x03 && u8(head, 3) == 0x04) {
            return "ZIP";
        }
        if (len >= 4 && u8(head, 0) == 0x25 && u8(head, 1) == 0x50 && u8(head, 2) == 0x44 && u8(head, 3) == 0x46) {
            return "PDF";
        }
        if (startsWithAscii(head, len, "<!DO") || startsWithAscii(head, len, "<htm") || startsWithAscii(head, len, "<xml")) {
            return "HTML_OR_XML";
        }
        if (startsWithAscii(head, len, "{\"") || startsWithAscii(head, len, "{ \"") || startsWithAscii(head, len, "[")) {
            return "JSON";
        }
        if (startsWithAscii(head, len, "HTTP")) {
            return "HTTP_RESPONSE";
        }
        return UNKNOWN;
    }

    /**
     * 判断文件是否<b>疑似截断</b>。
     *
     * <p>判据是格式的结束标记：JPEG 必须以 {@code FF D9} 结尾，PNG 末尾 8 字节必须是
     * {@code IEND} 块（含 CRC）。缺失结束标记几乎只意味着一件事 ——
     * <b>字节流没写完</b>（传输中断、相机缓冲区被覆盖、multipart 边界错位）。
     *
     * @param format   {@link #detect} 的结果
     * @param tail     文件尾部字节（建议最后 12 字节）
     * @param tailLen  有效字节数
     * @param fileSize 文件总字节数
     * @return true 表示高度疑似截断
     */
    public static boolean looksTruncated(String format, byte[] tail, int tailLen, long fileSize) {
        if (tail == null || tailLen < 2) {
            return true;
        }
        if (TOO_SHORT.equals(format) || ALL_ZERO.equals(format)) {
            return true;
        }
        if ("JPEG".equals(format)) {
            return !(u8(tail, tailLen - 2) == 0xFF && u8(tail, tailLen - 1) == 0xD9);
        }
        if ("PNG".equals(format)) {
            // IEND 块：00 00 00 00 49 45 4E 44 AE 42 60 82
            return !containsAscii(tail, tailLen, "IEND");
        }
        if ("GIF".equals(format)) {
            return u8(tail, tailLen - 1) != 0x3B;
        }
        // 其余格式无可靠的结束标记，不做截断判定
        return false;
    }

    /**
     * 该格式能否被浏览器 {@code <img>} 直接渲染。
     *
     * <p>用于回答「隔离样本是否可以展示」：只有这里返回 true 的格式，
     * 前端才允许直接预览；其余格式必须先转码（HEIF/TIFF/JPEG2000）或
     * 只能看十六进制（截断文件）。
     */
    public static boolean browserRenderable(String format) {
        if (format == null) {
            return false;
        }
        return "JPEG".equals(format) || "PNG".equals(format) || "GIF".equals(format)
                || "BMP".equals(format) || "WEBP".equals(format);
    }

    /** JDK8 {@code ImageIO} 默认 reader 能否解码（JDK8 无 HEIF/AVIF/TIFF/WebP reader）。 */
    public static boolean jdk8ImageIoDecodable(String format) {
        if (format == null) {
            return false;
        }
        return "JPEG".equals(format) || "PNG".equals(format) || "GIF".equals(format) || "BMP".equals(format);
    }

    /** 文件头十六进制字符串（用于日志与 sidecar，最多取前 n 字节）。 */
    public static String hexPrefix(byte[] head, int len, int n) {
        int take = Math.min(len, n);
        StringBuilder sb = new StringBuilder(take * 3);
        for (int i = 0; i < take; i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(String.format("%02X", head[i] & 0xFF));
        }
        return sb.toString();
    }

    private static boolean isAllZero(byte[] b, int len) {
        for (int i = 0; i < len; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean startsWithAscii(byte[] b, int len, String prefix) {
        if (len < prefix.length()) {
            return false;
        }
        return ascii(b, 0, prefix.length()).equalsIgnoreCase(prefix);
    }

    private static boolean containsAscii(byte[] b, int len, String needle) {
        if (len < needle.length()) {
            return false;
        }
        for (int i = 0; i + needle.length() <= len; i++) {
            if (ascii(b, i, needle.length()).equals(needle)) {
                return true;
            }
        }
        return false;
    }

    private static String ascii(byte[] b, int off, int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = off; i < off + n && i < b.length; i++) {
            sb.append((char) (b[i] & 0xFF));
        }
        return sb.toString();
    }

    private static int u8(byte[] b, int i) {
        return b[i] & 0xFF;
    }

    /** 便于日志输出：把探测结论压成一行。 */
    public static String describe(byte[] head, int headLen, byte[] tail, int tailLen, long fileSize) {
        String fmt = detect(head, headLen);
        return "detected=" + fmt
                + " truncated=" + (looksTruncated(fmt, tail, tailLen, fileSize) ? "YES" : "NO")
                + " browserRenderable=" + (browserRenderable(fmt) ? "YES" : "NO")
                + " jdk8Decodable=" + (jdk8ImageIoDecodable(fmt) ? "YES" : "NO")
                + " head=[" + hexPrefix(head, headLen, 12) + "]"
                + " size=" + fileSize;
    }

    /** 仅供测试：把字符串按 ASCII 字节解析（保留以便构造样本）。 */
    static byte[] asciiBytes(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }
}

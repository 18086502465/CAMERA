package com.wms.defect.app;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 图片魔数探测器契约测试（2026-12-08）。
 *
 * <p>锁定三条对排查结论起决定作用的判据：
 * <ol>
 *   <li>「扩展名是 .jpg 但内容不是 JPEG」必须被识别出来（否则永远查不出格式不兼容）；</li>
 *   <li>「JPEG 缺 FFD9 结束符」必须判为截断（否则永远查不出传输中断）；</li>
 *   <li>「HEIF/TIFF 这类 JDK8 ImageIO 不认的格式」必须被判为不可解码（这是失败根因的第一嫌疑）。</li>
 * </ol>
 */
class ImageMagicTest {

    private static byte[] bytes(int... values) {
        byte[] b = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            b[i] = (byte) values[i];
        }
        return b;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    @Test
    @DisplayName("标准 JPEG 头可识别，且以 FFD9 结尾时不算截断")
    void detectsCompleteJpeg() {
        byte[] head = bytes(0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01);
        byte[] tail = bytes(0x00, 0x00, 0xFF, 0xD9);

        String fmt = ImageMagic.detect(head, head.length);
        assertEquals("JPEG", fmt);
        assertFalse(ImageMagic.looksTruncated(fmt, tail, tail.length, 1024L));
        assertTrue(ImageMagic.browserRenderable(fmt));
        assertTrue(ImageMagic.jdk8ImageIoDecodable(fmt));
    }

    @Test
    @DisplayName("JPEG 缺 FFD9 结束符 → 判为截断（传输中断的第一判据）")
    void detectsTruncatedJpeg() {
        byte[] head = bytes(0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01);
        byte[] tail = bytes(0x12, 0x34, 0x56, 0x78);

        String fmt = ImageMagic.detect(head, head.length);
        assertEquals("JPEG", fmt);
        assertTrue(ImageMagic.looksTruncated(fmt, tail, tail.length, 512L),
                "尾部不是 FFD9 时必须判为截断");
    }

    @Test
    @DisplayName("PNG 头与 IEND 尾判定")
    void detectsPng() {
        byte[] head = bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D);
        byte[] tailWithIend = concat(ascii("IEND"), bytes(0xAE, 0x42, 0x60, 0x82));
        byte[] tailWithout = bytes(0x11, 0x22, 0x33, 0x44);

        String fmt = ImageMagic.detect(head, head.length);
        assertEquals("PNG", fmt);
        assertFalse(ImageMagic.looksTruncated(fmt, tailWithIend, tailWithIend.length, 2048L));
        assertTrue(ImageMagic.looksTruncated(fmt, tailWithout, tailWithout.length, 2048L));
        assertTrue(ImageMagic.browserRenderable(fmt));
    }

    @Test
    @DisplayName("HEIF（海康/苹果设备常见输出）可识别，但 JDK8 ImageIO 解不了、浏览器也不认")
    void detectsHeif() {
        byte[] head = concat(concat(bytes(0x00, 0x00, 0x00, 0x18), ascii("ftyp")), ascii("heic"));

        String fmt = ImageMagic.detect(head, head.length);
        assertEquals("HEIF", fmt);
        assertFalse(ImageMagic.jdk8ImageIoDecodable(fmt), "JDK8 无 HEIF reader，这正是 ImageIO 返回 null 的典型原因");
        assertFalse(ImageMagic.browserRenderable(fmt), "主流浏览器不能直接渲染 HEIF");
    }

    @Test
    @DisplayName("AVIF / TIFF / JPEG2000 / WEBP 各自识别")
    void detectsOtherFormats() {
        byte[] avif = concat(concat(bytes(0x00, 0x00, 0x00, 0x20), ascii("ftyp")), ascii("avif"));
        assertEquals("AVIF", ImageMagic.detect(avif, avif.length));

        byte[] tiffLE = bytes(0x49, 0x49, 0x2A, 0x00, 0x08, 0x00, 0x00, 0x00);
        assertEquals("TIFF", ImageMagic.detect(tiffLE, tiffLE.length));

        byte[] jp2 = bytes(0x00, 0x00, 0x00, 0x0C, 0x6A, 0x50, 0x20, 0x20, 0x0D, 0x0A, 0x87, 0x0A);
        assertEquals("JPEG2000", ImageMagic.detect(jp2, jp2.length));

        byte[] webp = concat(concat(ascii("RIFF"), bytes(0x24, 0x00, 0x00, 0x00)), ascii("WEBP"));
        assertEquals("WEBP", ImageMagic.detect(webp, webp.length));
        assertTrue(ImageMagic.browserRenderable("WEBP"));
        assertFalse(ImageMagic.jdk8ImageIoDecodable("WEBP"), "JDK8 无 WEBP reader");
    }

    @Test
    @DisplayName("空文件 / 全零 / 极短文件判为不可用")
    void detectsEmptyAndZero() {
        assertEquals(ImageMagic.TOO_SHORT, ImageMagic.detect(new byte[0], 0));
        assertEquals(ImageMagic.TOO_SHORT, ImageMagic.detect(bytes(0xFF, 0xD8), 2));

        byte[] zeros = new byte[16];
        assertEquals(ImageMagic.ALL_ZERO, ImageMagic.detect(zeros, zeros.length));
        assertTrue(ImageMagic.looksTruncated(ImageMagic.ALL_ZERO, zeros, zeros.length, 16L));
        assertFalse(ImageMagic.browserRenderable(ImageMagic.ALL_ZERO));
    }

    @Test
    @DisplayName("「根本不是图片」的内容也要能说出来（串流/代理污染）")
    void detectsNonImagePayload() {
        byte[] html = ascii("<!DOCTYPE html><html><body>502 Bad Gateway");
        assertEquals("HTML_OR_XML", ImageMagic.detect(html, html.length));

        byte[] json = ascii("{\"code\":500,\"msg\":\"upstream error\"}");
        assertEquals("JSON", ImageMagic.detect(json, json.length));

        byte[] zip = bytes(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00);
        assertEquals("ZIP", ImageMagic.detect(zip, zip.length));

        byte[] http = ascii("HTTP/1.1 200 OK\r\n");
        assertEquals("HTTP_RESPONSE", ImageMagic.detect(http, http.length));
    }

    @Test
    @DisplayName("未知内容返回 UNKNOWN 且不谎报可渲染")
    void unknownIsNotRenderable() {
        byte[] junk = bytes(0x13, 0x37, 0xAB, 0xCD, 0xEF, 0x01, 0x02, 0x03);
        String fmt = ImageMagic.detect(junk, junk.length);
        assertEquals(ImageMagic.UNKNOWN, fmt);
        assertFalse(ImageMagic.browserRenderable(fmt));
        assertFalse(ImageMagic.jdk8ImageIoDecodable(fmt));
    }

    @Test
    @DisplayName("describe() 输出一行可读结论，便于日志检索")
    void describeProducesSingleLine() {
        byte[] head = bytes(0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10);
        byte[] tail = bytes(0x00, 0xFF, 0xD9);
        String line = ImageMagic.describe(head, head.length, tail, tail.length, 2048L);

        assertTrue(line.contains("detected=JPEG"), line);
        assertTrue(line.contains("truncated=NO"), line);
        assertTrue(line.contains("browserRenderable=YES"), line);
        assertTrue(line.contains("size=2048"), line);
    }

    @Test
    @DisplayName("GIF 以 0x3B 结尾才算完整")
    void gifTrailer() {
        byte[] head = ascii("GIF89a");
        byte[] goodTail = bytes(0x00, 0x00, 0x3B);
        byte[] badTail = bytes(0x00, 0x00, 0x00);

        String fmt = ImageMagic.detect(head, head.length);
        assertEquals("GIF", fmt);
        assertFalse(ImageMagic.looksTruncated(fmt, goodTail, goodTail.length, 64L));
        assertTrue(ImageMagic.looksTruncated(fmt, badTail, badTail.length, 64L));
    }
}

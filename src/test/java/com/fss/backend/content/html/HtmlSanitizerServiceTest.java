package com.fss.backend.content.html;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HtmlSanitizerServiceTest {
    private final HtmlSanitizerService sanitizer = new HtmlSanitizerService("", "/files");

    @Test
    void sanitizeShouldRemoveScriptTags() {
        String html = sanitizer.sanitize("<p>Hello</p><script>alert(1)</script>");

        assertTrue(html.contains("<p>Hello</p>"));
        assertFalse(html.contains("<script"));
        assertFalse(html.contains("alert(1)"));
    }

    @Test
    void sanitizeShouldRemoveEventHandlers() {
        String html = sanitizer.sanitize("<img src=\"/files/2026-05-06/a.png\" onerror=\"alert(1)\">");

        assertTrue(html.contains("src=\"/files/2026-05-06/a.png\""));
        assertFalse(html.contains("onerror"));
    }

    @Test
    void sanitizeShouldRemoveJavascriptHref() {
        String html = sanitizer.sanitize("<a href=\"javascript:alert(1)\">x</a>");

        assertTrue(html.contains("<a"));
        assertFalse(html.contains("javascript:"));
        assertFalse(html.contains("href="));
    }

    @Test
    void sanitizeShouldAllowCommonTinyMceTagsAndLocalImages() {
        String html = sanitizer.sanitize("<p>Mô tả <strong>sản phẩm</strong></p><ul><li>Êm chân</li></ul>"
                + "<img src=\"/files/2026-05-06/image.png\" alt=\"\">");

        assertTrue(html.contains("<p>"));
        assertTrue(html.contains("<strong>sản phẩm</strong>"));
        assertTrue(html.contains("<ul>"));
        assertTrue(html.contains("<li>Êm chân</li>"));
        assertTrue(html.contains("src=\"/files/2026-05-06/image.png\""));
    }

    @Test
    void sanitizeShouldAllowAbsoluteLocalImageUrlsWithSpaces() {
        HtmlSanitizerService localSanitizer = new HtmlSanitizerService("localhost", "/files");

        String html = localSanitizer.sanitize("""
                <p><img src="http://localhost:8080/files/2026-07-27/c60b717b-Screenshot from 2026-07-23.png"
                        alt="" width="206" height="94"></p>
                """);

        assertTrue(html.contains("<img"));
        assertTrue(html.contains("src=\"http://localhost:8080/files/2026-07-27/c60b717b-Screenshot from 2026-07-23.png\""));
        assertTrue(html.contains("width=\"206\""));
        assertTrue(html.contains("height=\"94\""));
    }

    @Test
    void sanitizeShouldAllowAbsoluteLocalImageUrlsWithEncodedSpaces() {
        HtmlSanitizerService localSanitizer = new HtmlSanitizerService("localhost", "/files");

        String html = localSanitizer.sanitize("""
                <p><img src="http://localhost:8080/files/2026-07-27/c60b717b-Screenshot%20from%202026-07-23.png"></p>
                """);

        assertTrue(html.contains("<img"));
        assertTrue(html.contains("src=\"http://localhost:8080/files/2026-07-27/c60b717b-Screenshot%20from%202026-07-23.png\""));
    }

    @Test
    void sanitizeShouldRemoveUnsupportedImageSources() {
        String html = sanitizer.sanitize("<img src=\"data:image/png;base64,abc\"><img src=\"https://evil.example/a.png\">");

        assertFalse(html.contains("<img"));
    }

    @Test
    void sanitizeShouldAllowBasicInlineStyles() {
        String html = sanitizer.sanitize("""
                <p style="color: #ff0000; background: rgb(1, 2, 3); text-align: center;
                          font-size: 16px; font-family: Arial, 'Helvetica Neue'; font-weight: bold;
                          font-style: italic; text-decoration: underline;">Text</p>
                """);

        assertTrue(html.contains("color: #ff0000;"));
        assertTrue(html.contains("background-color: rgb(1, 2, 3);"));
        assertTrue(html.contains("text-align: center;"));
        assertTrue(html.contains("font-size: 16px;"));
        assertTrue(html.contains("font-family: Arial, 'Helvetica Neue';"));
        assertTrue(html.contains("font-weight: bold;"));
        assertTrue(html.contains("font-style: italic;"));
        assertTrue(html.contains("text-decoration: underline;"));
    }

    @Test
    void sanitizeShouldRemoveUnsafeInlineStyles() {
        String html = sanitizer.sanitize("""
                <p style="background: url(javascript:alert(1)); position: fixed; color: red;">Text</p>
                """);

        assertTrue(html.contains("color: red;"));
        assertFalse(html.contains("url("));
        assertFalse(html.contains("javascript:"));
        assertFalse(html.contains("position"));
    }

    // ------------------------------------------------------------------ output of the Tiptap editor

    @Test
    void sanitizeShouldKeepFigureImageWithCaptionAlignmentAndSpacing() {
        String html = sanitizer.sanitize("""
                <figure data-align="wrap-right" style="text-align: right; --image-hspace: 16px; --image-vspace: 8px">\
                <a href="/collections/sale" target="_blank" rel="noopener noreferrer">\
                <img src="/files/2026-12-01/shoe.webp" alt="Giày" title="Giày da" width="320" height="240" \
                style="width: 320px; max-width: 100%; height: auto; border-radius: 12px; border: 2px solid #1f2937"></a>\
                <figcaption>Chú thích ảnh</figcaption></figure>""");

        Element figure = Jsoup.parseBodyFragment(html).selectFirst("figure");
        assertEquals("wrap-right", figure.attr("data-align"));
        assertEquals("text-align: right; --image-hspace: 16px; --image-vspace: 8px;", figure.attr("style"));
        Element image = figure.selectFirst("a > img");
        assertEquals("/files/2026-12-01/shoe.webp", image.attr("src"));
        assertEquals("Giày", image.attr("alt"));
        assertEquals("Giày da", image.attr("title"));
        assertEquals("320", image.attr("width"));
        assertEquals("240", image.attr("height"));
        // max-width is not in the whitelist: the pages showing the content set it themselves.
        assertEquals("width: 320px; height: auto; border-radius: 12px; border: 2px solid #1f2937;", image.attr("style"));
        Element link = figure.selectFirst("a");
        assertEquals("/collections/sale", link.attr("href"));
        assertEquals("_blank", link.attr("target"));
        assertEquals("noopener noreferrer", link.attr("rel"));
        assertEquals("Chú thích ảnh", figure.selectFirst("figcaption").text());
    }

    @Test
    void sanitizedFigureImageIsStillTrackedAsContentImage() {
        String html = sanitizer.sanitize("""
                <figure data-align="center" style="text-align: center"><img src="/files/2026-12-01/a b.webp">\
                <figcaption>Ảnh</figcaption></figure><p><img src="/files/2026-12-02/c.png"></p>""");

        assertEquals(Set.of("2026-12-01/a b.webp", "2026-12-02/c.png"),
                new HtmlContentImageUsageService(org.mockito.Mockito.mock(com.fss.backend.file.FileAssetRepository.class), null).extractFilePaths(html));
    }

    @Test
    void sanitizeShouldRemoveFigureWhoseImageIsNotAllowed() {
        String html = sanitizer.sanitize("""
                <p>Trước</p><figure data-align="left"><img src="https://evil.example/a.png">\
                <figcaption>Chú thích</figcaption></figure><p>Sau</p>""");

        assertEquals("<p>Trước</p><p>Sau</p>", html);
    }

    @Test
    void sanitizeShouldKeepImageSpacingAndRadiusOnlyWhereTheEditorWritesThem() {
        String html = sanitizer.sanitize("""
                <p style="--image-hspace: 16px; border-radius: 8px">a</p>\
                <figure style="--image-hspace: 9999px; --image-vspace: 4px"><img src="/files/a.png" style="border-radius: 50%"></figure>""");

        assertEquals("<p>a</p><figure style=\"--image-vspace: 4px;\"><img src=\"/files/a.png\"></figure>", html);
    }

    @Test
    void sanitizeShouldKeepTableLayout() {
        String html = sanitizer.sanitize("""
                <table style="width: 100%" data-borderless="true" data-align="center" width="600">\
                <colgroup><col style="width: 120px"><col style="min-width: 25px" width="200"></colgroup>\
                <thead><tr style="height: 40px"><th colspan="2" rowspan="1" colwidth="120,200" \
                style="background-color: #f3f4f6; border-width: 1px 2px; border-style: solid; border-color: #d1d5db; \
                padding: 4px 8px; vertical-align: middle; width: 320px"><p>Bảng size</p></th></tr></thead>\
                <tbody><tr><td colspan="1" rowspan="2" colwidth="120" style="background-color: rgb(254, 240, 138)"><p>40</p></td>\
                <td style="border-color: transparent"><p>25 cm</p></td></tr><tr><td><p>25.5 cm</p></td></tr></tbody>\
                <tfoot><tr><td colspan="2"><p>Ghi chú</p></td></tr></tfoot></table>""");

        Document document = Jsoup.parseBodyFragment(html);
        Element table = document.selectFirst("table");
        assertEquals("width: 100%;", table.attr("style"));
        assertEquals("true", table.attr("data-borderless"));
        assertEquals("center", table.attr("data-align"));
        assertEquals("600", table.attr("width"));
        assertEquals("width: 120px;", document.select("colgroup > col").get(0).attr("style"));
        assertFalse(document.select("colgroup > col").get(1).hasAttr("style"), "min-width is not in the whitelist");
        assertEquals("200", document.select("colgroup > col").get(1).attr("width"));
        assertEquals("height: 40px;", document.selectFirst("thead > tr").attr("style"));
        Element header = document.selectFirst("thead th");
        assertEquals("2", header.attr("colspan"));
        assertEquals("1", header.attr("rowspan"));
        assertEquals("120,200", header.attr("colwidth"));
        assertEquals("background-color: #f3f4f6; border-width: 1px 2px; border-style: solid; border-color: #d1d5db; "
                + "padding: 4px 8px; vertical-align: middle; width: 320px;", header.attr("style"));
        Element merged = document.selectFirst("tbody td");
        assertEquals("2", merged.attr("rowspan"));
        assertEquals("120", merged.attr("colwidth"));
        assertEquals("background-color: rgb(254, 240, 138);", merged.attr("style"));
        assertEquals("border-color: transparent;", document.select("tbody td").get(1).attr("style"));
        assertEquals("Ghi chú", document.selectFirst("tfoot td").text());
    }

    @Test
    void sanitizeShouldKeepYoutubeEmbeds() {
        String html = sanitizer.sanitize("""
                <div data-youtube-video=""><iframe width="640" height="360" allowfullscreen="true" autoplay="false" \
                loop="false" src="https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ?controls=0" start="0"></iframe></div>\
                <div data-youtube-video><iframe src="https://www.youtube.com/embed/abc"></iframe></div>\
                <div data-youtube-video><iframe src="https://youtube.com/embed/def">fallback<script>alert(1)</script></iframe></div>""");

        Document document = Jsoup.parseBodyFragment(html);
        assertEquals(3, document.select("div[data-youtube-video] > iframe").size());
        Element frame = document.selectFirst("iframe");
        assertEquals("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ?controls=0", frame.attr("src"));
        assertEquals("640", frame.attr("width"));
        assertEquals("360", frame.attr("height"));
        assertEquals("true", frame.attr("allowfullscreen"));
        // Player options are not attributes of a frame: only src, width, height and allowfullscreen are kept.
        assertEquals(4, frame.attributes().size());
        assertFalse(html.contains("fallback"));
        assertFalse(html.contains("alert(1)"));
    }

    @Test
    void sanitizeShouldRemoveFramesThatAreNotYoutube() {
        for (String src : new String[]{
                "https://evil.example/embed/x",
                "http://www.youtube.com/embed/x",
                "//www.youtube.com/embed/x",
                "/embed/x",
                "https://www.youtube.com.evil.example/embed/x",
                "https://www.youtube.com@evil.example/embed/x",
                "https://evil.example\\@www.youtube.com/embed/x",
                "https://m.youtube.com/embed/x",
                "javascript:alert(1)",
                "data:text/html,<script>alert(1)</script>",
                ""}) {
            String html = sanitizer.sanitize("<p>a</p><div data-youtube-video=\"\"><iframe src=\"" + src
                    + "\" width=\"640\" height=\"360\"></iframe></div><p>b</p>");

            assertEquals("<p>a</p><p>b</p>", html, src);
        }
        assertEquals("<p>a</p>", sanitizer.sanitize("<p>a</p><iframe></iframe>"));
    }

    @Test
    void sanitizeShouldDropSrcdocOfFrames() {
        String html = sanitizer.sanitize("<iframe srcdoc=\"<script>alert(1)</script>\" sandbox=\"allow-scripts\" "
                + "onload=\"alert(1)\" src=\"https://www.youtube.com/embed/abc\"></iframe>"
                + "<iframe srcdoc=\"<script>alert(2)</script>\"></iframe>");

        assertEquals("<iframe src=\"https://www.youtube.com/embed/abc\"></iframe>", html);
    }

    @Test
    void sanitizeShouldKeepTextStyles() {
        String html = sanitizer.sanitize("""
                <p style="line-height: 1.8; margin-left: 48px" dir="rtl" id="mo-ta">\
                <span style="color: #e11d48; font-size: 18px; font-family: &quot;Times New Roman&quot;, serif; \
                background-color: rgb(254, 240, 138); letter-spacing: 0.5px; font-weight: 700">Chữ</span>\
                <span style="color: #FFFA; font-size: 1.25rem; line-height: 24px; letter-spacing: -0.02em">nhỏ</span></p>""");

        Document document = Jsoup.parseBodyFragment(html);
        Element paragraph = document.selectFirst("p");
        assertEquals("line-height: 1.8; margin-left: 48px;", paragraph.attr("style"));
        assertEquals("rtl", paragraph.attr("dir"));
        assertEquals("mo-ta", paragraph.attr("id"));
        assertEquals("color: #e11d48; font-size: 18px; font-family: \"Times New Roman\", serif; "
                + "background-color: rgb(254, 240, 138); letter-spacing: 0.5px; font-weight: 700;",
                document.select("span").get(0).attr("style"));
        assertEquals("color: #FFFA; font-size: 1.25rem; line-height: 24px; letter-spacing: -0.02em;",
                document.select("span").get(1).attr("style"));
    }

    @Test
    void sanitizeShouldKeepTextAlignment() {
        String html = sanitizer.sanitize("<h2 style=\"text-align: center\">A</h2><p style=\"text-align: justify\">B</p>"
                + "<p style=\"text-align: right\">C</p><p style=\"text-align: left\">D</p>");

        assertEquals("<h2 style=\"text-align: center;\">A</h2><p style=\"text-align: justify;\">B</p>"
                + "<p style=\"text-align: right;\">C</p><p style=\"text-align: left;\">D</p>", html);
    }

    @Test
    void sanitizeShouldKeepSpecialContainer() {
        String html = sanitizer.sanitize("<div data-special-container=\"true\" data-align=\"center\" "
                + "style=\"background-color: #eeeeee; border: 1px solid #cccccc; padding: 5px 10px; width: 60%;\">"
                + "<p>Lưu ý</p></div>");

        assertEquals("<div data-special-container=\"true\" data-align=\"center\" "
                + "style=\"background-color: #eeeeee; border: 1px solid #cccccc; padding: 5px 10px; width: 60%;\">"
                + "<p>Lưu ý</p></div>", html);
    }

    @Test
    void sanitizeShouldKeepPageBreak() {
        String html = sanitizer.sanitize("<div data-page-break=\"true\" style=\"page-break-after: always\" "
                + "class=\"rte-page-break evil\"></div><div class=\"evil\">x</div><p class=\"rte-page-break\">y</p>");

        assertEquals("<div data-page-break=\"true\" style=\"page-break-after: always;\" class=\"rte-page-break\"></div>"
                + "<div>x</div><p>y</p>", html);
    }

    @Test
    void sanitizeShouldKeepInlineAndBlockTagsOfTheEditor() {
        String html = sanitizer.sanitize("<h5>Năm</h5><h6>Sáu</h6><hr><p>H<sub>2</sub>O, m<sup>2</sup>, "
                + "<mark>đánh dấu</mark>, <span>chữ</span></p><ol start=\"3\"><li><p>Ba</p></li></ol>"
                + "<blockquote><p>Trích</p></blockquote><pre><code>code</code></pre>");

        assertEquals("<h5>Năm</h5><h6>Sáu</h6><hr><p>H<sub>2</sub>O, m<sup>2</sup>, "
                + "<mark>đánh dấu</mark>, <span>chữ</span></p><ol start=\"3\"><li><p>Ba</p></li></ol>"
                + "<blockquote><p>Trích</p></blockquote><pre><code>code</code></pre>", html);
    }

    @Test
    void sanitizeShouldKeepRelativeLinksButNotProtocolRelativeOnes() {
        String html = sanitizer.sanitize("<a href=\"/products/giay\">a</a><a href=\"#size\">b</a>"
                + "<a href=\"https://example.com/x?y=1\">c</a><a href=\"mailto:shop@example.com\">d</a>"
                + "<a href=\"tel:0900000000\">e</a><a href=\"//evil.example/x\">f</a><a href=\"/\\evil.example\">g</a>");

        Document document = Jsoup.parseBodyFragment(html);
        assertEquals(7, document.select("a").size());
        assertEquals(List.of("/products/giay", "#size", "https://example.com/x?y=1", "mailto:shop@example.com",
                "tel:0900000000"), document.select("a[href]").eachAttr("href"));
    }

    // ------------------------------------------------------------------ attacks

    @Test
    void sanitizeShouldDropStylesThatLoadOrRunSomething() {
        String html = sanitizer.sanitize("""
                <div style="background-color: url(javascript:alert(1)); width: expression(alert(1)); \
                border: 1px solid url(https://evil.example/x); height: 10px">a</div>\
                <span style="color: red; font-family: x\\3b color: blue; background: #fff url('https://evil.example/t.gif')">b</span>\
                <p style="width: calc(100% - 1px); position: fixed; z-index: 9999; margin-left: -9999px; \
                padding: 1px 2px 3px 4px 5px; line-height: 1.5 !important; behavior: url(x.htc)">c</p>\
                <figure style="--image-hspace: var(--x); --evil: 1px"><img src="/files/a.png" style="border-radius: 4px; \
                border: 1px solid javascript:alert(1)"></figure>""");

        assertEquals("<div style=\"height: 10px;\">a</div><span style=\"color: red;\">b</span><p>c</p>"
                + "<figure><img src=\"/files/a.png\" style=\"border-radius: 4px;\"></figure>", html);
    }

    @Test
    void sanitizeShouldDropEventHandlersOnEveryTag() {
        String html = sanitizer.sanitize("<figure onclick=\"alert(1)\"><img src=\"/files/a.png\" onerror=\"alert(1)\" "
                + "onload=\"alert(1)\"></figure><div onmouseover=\"alert(1)\" data-special-container=\"true\">x</div>"
                + "<table onfocus=\"alert(1)\"><tbody><tr><td onpointerenter=\"alert(1)\">y</td></tr></tbody></table>");

        assertFalse(html.matches("(?s).*\\bon[a-z]+=.*"), html);
        assertFalse(html.contains("alert"));
        assertTrue(html.contains("<img src=\"/files/a.png\">"));
    }

    @Test
    void sanitizeShouldDropScriptableLinks() {
        String html = sanitizer.sanitize("<a href=\"javascript:alert(1)\">a</a><a href=\"JaVa\tScRiPt:alert(1)\">b</a>"
                + "<a href=\" javascript:alert(1)\">c</a><a href=\"data:text/html,<script>alert(1)</script>\">d</a>"
                + "<a href=\"vbscript:msgbox(1)\">e</a><a href=\"&#106;avascript:alert(1)\">f</a>");

        Document document = Jsoup.parseBodyFragment(html);
        assertEquals(6, document.select("a").size());
        assertEquals(0, document.select("a[href]").size(), html);
        assertFalse(html.toLowerCase().contains("script:"));
    }

    @Test
    void sanitizeShouldDropTagsAndAttributesOutsideTheWhitelist() {
        String html = sanitizer.sanitize("<div id=\"x\" data-evil=\"1\" contenteditable=\"true\">a</div>"
                + "<object data=\"x\"></object><embed src=\"x\"><form action=\"/x\"><input name=\"q\"></form>"
                + "<style>p{color:red}</style><svg><script>alert(1)</script></svg><video src=\"x\"></video>"
                + "<img src=\"/files/a.png\" srcset=\"https://evil.example/a.png 2x\" class=\"x\" data-align=\"left\">"
                + "<span dir=\"rtl\" id=\"y\">b</span>");

        assertEquals("<div>a</div><img src=\"/files/a.png\"><span>b</span>", html);
    }
}

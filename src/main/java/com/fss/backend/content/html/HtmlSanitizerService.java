package com.fss.backend.content.html;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.safety.Cleaner;
import org.jsoup.safety.Safelist;
import com.fss.backend.file.FileUrlService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cleans rich text saved by the admin editor (Tiptap; older content comes from TinyMCE). The whitelist is documented in
 * {@code docs/API.md} ("HTML rich text"): the frontend sanitizer mirrors it, so change both together.
 */
@Service
public class HtmlSanitizerService {
    private static final Set<String> SAFE_LINK_SCHEMES = Set.of("http", "https", "mailto", "tel");
    private static final String[] TAGS = {"p", "br", "hr", "div", "span", "h1", "h2", "h3", "h4", "h5", "h6",
            "strong", "b", "em", "i", "u", "s", "mark", "sub", "sup", "code", "pre", "ul", "ol", "li", "blockquote",
            "a", "img", "figure", "figcaption", "table", "colgroup", "col", "thead", "tbody", "tfoot", "tr", "th", "td",
            "iframe"};
    /** Blocks the editor lets the author mark as right-to-left or give an anchor id. */
    private static final String[] TEXT_BLOCK_TAGS = {"p", "h1", "h2", "h3", "h4", "h5", "h6"};
    /** Classes kept on {@code <div>}: only the page break of the editor has one. */
    private static final Set<String> ALLOWED_CLASSES = Set.of("rte-page-break");
    /** Video embeds of the editor: {@code <div data-youtube-video><iframe src="https://www.youtube.com/embed/...">}. */
    private static final Set<String> IFRAME_HOSTS = Set.of("www.youtube.com", "youtube.com", "www.youtube-nocookie.com");
    private static final Pattern IFRAME_SRC =
            Pattern.compile("https://([a-z0-9.-]+)(?::443)?(?:[/?#][\\x21-\\x7e]*)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern URL_SCHEME = Pattern.compile("^([a-zA-Z][a-zA-Z0-9+.\\-]*):");
    /** Never requested: only gives jsoup something to resolve relative links against, see {@link #sanitize}. */
    private static final String RELATIVE_LINK_BASE = "https://relative.invalid/";

    private static final Set<String> TEXT_ALIGN_VALUES = Set.of("left", "right", "center", "justify", "start", "end");
    private static final Set<String> FONT_WEIGHT_VALUES = Set.of("normal", "bold", "bolder", "lighter",
            "100", "200", "300", "400", "500", "600", "700", "800", "900");
    private static final Set<String> FONT_STYLE_VALUES = Set.of("normal", "italic", "oblique");
    private static final Set<String> TEXT_DECORATION_VALUES = Set.of("none", "underline", "line-through", "overline");
    private static final Set<String> FONT_SIZE_KEYWORDS = Set.of("xx-small", "x-small", "small", "medium",
            "large", "x-large", "xx-large", "smaller", "larger");
    private static final Set<String> BORDER_STYLE_VALUES = Set.of("none", "solid", "dashed", "dotted", "double");
    private static final Set<String> VERTICAL_ALIGN_VALUES = Set.of("top", "middle", "bottom", "baseline");
    private static final Set<String> PAGE_BREAK_VALUES = Set.of("always", "auto", "avoid");

    private static final String NUMBER = "\\d+(?:\\.\\d+)?";
    private static final Pattern FONT_SIZE = Pattern.compile(NUMBER + "(?:px|rem|em|%)");
    private static final Pattern LINE_HEIGHT = Pattern.compile("normal|" + NUMBER + "(?:px|rem|em|%)?");
    private static final Pattern LETTER_SPACING = Pattern.compile("-?" + NUMBER + "(?:px|rem|em)");
    private static final Pattern BOX_SIZE = Pattern.compile("auto|" + NUMBER + "(?:px|rem|em|%)");
    private static final Pattern MARGIN = Pattern.compile(NUMBER + "(?:px|rem|em|%)");
    private static final Pattern PADDING = Pattern.compile(NUMBER + "(?:px|rem|em)(?:\\s+" + NUMBER + "(?:px|rem|em)){0,3}");
    private static final Pattern BORDER_WIDTH = Pattern.compile(NUMBER + "px(?:\\s+" + NUMBER + "px){0,3}");
    private static final Pattern BORDER = Pattern.compile(NUMBER + "px\\s+(?:solid|dashed|dotted|double|none)\\s+(\\S.*)");
    private static final Pattern IMAGE_RADIUS = Pattern.compile("\\d{1,3}(?:\\.\\d+)?px");
    private static final Pattern IMAGE_SPACE = Pattern.compile("\\d{1,3}px");

    private final Safelist safelist;
    private final Set<String> allowedImageHosts;

    @Autowired
    public HtmlSanitizerService(@Value("${app.content.allowed-image-hosts:localhost,127.0.0.1}") String allowedImageHosts,
                                FileUrlService fileUrlService) {
        this(allowedImageHosts, fileUrlService.baseUrl());
    }

    /**
     * @param allowedImageHosts hosts whose {@code /files/<path>} images are accepted (old domains, CDN, R2 domain)
     * @param cdnBaseUrl        current public file base URL; its host is always allowed
     */
    public HtmlSanitizerService(String allowedImageHosts, String cdnBaseUrl) {
        this.allowedImageHosts = parseHosts(allowedImageHosts);
        addHostFromUrl(cdnBaseUrl, this.allowedImageHosts);
        this.safelist = new Safelist()
                .addTags(TAGS)
                .addAttributes(":all", "style")
                .addAttributes("a", "href", "title", "target")
                .addAttributes("img", "src", "alt", "title", "width", "height")
                .addAttributes("figure", "data-align")
                .addAttributes("div", "data-youtube-video", "data-special-container", "data-page-break", "data-align", "class")
                .addAttributes("iframe", "src", "width", "height", "allowfullscreen")
                .addAttributes("ol", "start")
                .addAttributes("table", "data-borderless", "data-align", "width")
                .addAttributes("col", "width")
                .addAttributes("th", "colspan", "rowspan", "colwidth")
                .addAttributes("td", "colspan", "rowspan", "colwidth")
                .addProtocols("a", "href", "http", "https", "mailto", "tel")
                .addProtocols("iframe", "src", "https")
                .addEnforcedAttribute("a", "rel", "noopener noreferrer")
                .preserveRelativeLinks(true);
        for (String tag : TEXT_BLOCK_TAGS) {
            this.safelist.addAttributes(tag, "dir", "id");
        }
    }

    public String sanitize(String html) {
        if (html == null || html.isBlank()) {
            return null;
        }

        // jsoup only keeps a relative link it can resolve to an allowed protocol, so it needs a base URI; the links
        // themselves stay relative (preserveRelativeLinks).
        Document dirty = Jsoup.parseBodyFragment(html, RELATIVE_LINK_BASE);
        Document clean = new Cleaner(safelist).clean(dirty);
        clean.outputSettings().prettyPrint(false);
        clean.select("img").forEach(this::removeUnsafeImage);
        clean.select("iframe").forEach(this::sanitizeIframe);
        clean.select("a[href]").forEach(this::removeUnsafeLink);
        clean.select("a[target=_blank]").attr("rel", "noopener noreferrer");
        clean.select("[class]").forEach(this::sanitizeClass);
        clean.select("[style]").forEach(this::sanitizeStyle);
        return clean.body().html();
    }

    private void sanitizeStyle(Element element) {
        String sanitized = sanitizeStyleAttribute(element.normalName(), element.attr("style"));
        if (sanitized.isBlank()) {
            element.removeAttr("style");
        } else {
            element.attr("style", sanitized);
        }
    }

    private String sanitizeStyleAttribute(String tag, String style) {
        if (style == null || style.isBlank()) {
            return "";
        }
        StringBuilder result = new StringBuilder();
        for (String declaration : style.split(";")) {
            int colon = declaration.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String property = declaration.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = declaration.substring(colon + 1).trim();
            String safeValue = safeStyleValue(tag, property, value);
            if (safeValue == null) {
                continue;
            }
            if (!result.isEmpty()) {
                result.append(' ');
            }
            result.append("background".equals(property) ? "background-color" : property)
                    .append(": ")
                    .append(safeValue)
                    .append(';');
        }
        return result.toString();
    }

    /** The value to keep for a declaration, or null to drop it. Every property has its own closed set of values. */
    private String safeStyleValue(String tag, String property, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim();
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (lower.contains("url(") || lower.contains("expression(") || lower.contains("@import")
                || lower.contains("javascript:") || lower.contains("data:") || lower.contains("<")
                || lower.contains("\\") || lower.contains("/*")) {
            return null;
        }
        return switch (property) {
            case "color", "background", "background-color", "border-color" -> isSafeColor(normalized) ? normalized : null;
            case "text-align" -> TEXT_ALIGN_VALUES.contains(lower) ? lower : null;
            case "font-size" -> isSafeFontSize(lower) ? lower : null;
            case "font-family" -> isSafeFontFamily(normalized) ? normalized : null;
            case "font-weight" -> FONT_WEIGHT_VALUES.contains(lower) ? lower : null;
            case "font-style" -> FONT_STYLE_VALUES.contains(lower) ? lower : null;
            case "text-decoration", "text-decoration-line" -> isSafeTextDecoration(lower) ? lower : null;
            case "line-height" -> matches(LINE_HEIGHT, lower);
            case "letter-spacing" -> matches(LETTER_SPACING, lower);
            case "width", "height" -> matches(BOX_SIZE, lower);
            case "margin-left" -> matches(MARGIN, lower);
            case "padding" -> matches(PADDING, lower);
            case "border" -> isSafeBorder(lower) ? lower : null;
            case "border-width" -> matches(BORDER_WIDTH, lower);
            case "border-style" -> BORDER_STYLE_VALUES.contains(lower) ? lower : null;
            case "vertical-align" -> VERTICAL_ALIGN_VALUES.contains(lower) ? lower : null;
            case "page-break-after" -> PAGE_BREAK_VALUES.contains(lower) ? lower : null;
            // Rounded corners the editor offers for images only.
            case "border-radius" -> "img".equals(tag) ? matches(IMAGE_RADIUS, lower) : null;
            // Space around an image, kept on its figure: the pages showing it turn these into margins.
            case "--image-hspace", "--image-vspace" -> "figure".equals(tag) ? matches(IMAGE_SPACE, lower) : null;
            default -> null;
        };
    }

    private static String matches(Pattern pattern, String value) {
        return pattern.matcher(value).matches() ? value : null;
    }

    private boolean isSafeColor(String value) {
        String lower = value.toLowerCase(Locale.ROOT);
        return lower.matches("#(?:[0-9a-f]{3,4}|[0-9a-f]{6}|[0-9a-f]{8})")
                || lower.matches("rgba?\\(\\s*\\d{1,3}\\s*,\\s*\\d{1,3}\\s*,\\s*\\d{1,3}\\s*(,\\s*(\\d+(\\.\\d+)?|\\.\\d+)\\s*)?\\)")
                || lower.matches("hsla?\\(\\s*\\d{1,3}\\s*,\\s*\\d{1,3}%\\s*,\\s*\\d{1,3}%\\s*(,\\s*(\\d+(\\.\\d+)?|\\.\\d+)\\s*)?\\)")
                || lower.matches("[a-z]{3,20}");
    }

    private boolean isSafeFontSize(String value) {
        return FONT_SIZE_KEYWORDS.contains(value) || FONT_SIZE.matcher(value).matches();
    }

    private boolean isSafeFontFamily(String value) {
        return value.length() <= 160 && value.matches("[\\p{L}\\p{N}\\s,'\"\\-]+");
    }

    private boolean isSafeTextDecoration(String value) {
        for (String token : value.split("\\s+")) {
            if (!TEXT_DECORATION_VALUES.contains(token)) {
                return false;
            }
        }
        return true;
    }

    /** {@code none}, {@code 0} or {@code <width>px <style> <color>}, as the editor writes a frame. */
    private boolean isSafeBorder(String value) {
        if ("none".equals(value) || "0".equals(value)) {
            return true;
        }
        Matcher border = BORDER.matcher(value);
        return border.matches() && isSafeColor(border.group(1));
    }

    private void sanitizeClass(Element element) {
        Set<String> kept = new LinkedHashSet<>(element.classNames());
        kept.retainAll(ALLOWED_CLASSES);
        if (kept.isEmpty()) {
            element.removeAttr("class");
        } else {
            element.attr("class", String.join(" ", kept));
        }
    }

    private void removeUnsafeImage(Element image) {
        if (isAllowedImageSrc(image.attr("src"))) {
            return;
        }
        Element figure = image.closest("figure");
        image.remove();
        // A figure is an image with its caption: once the image is gone the caption describes nothing.
        if (figure != null && figure.selectFirst("img") == null) {
            figure.remove();
        }
    }

    private boolean isAllowedImageSrc(String src) {
        return imagePath(src) != null;
    }

    /** Relative file path for an image source this app manages ({@code /files/<path>} on an allowed host), else null. */
    public String imagePath(String src) {
        return HtmlFilePathUtils.localFilePath(src, allowedImageHosts);
    }

    /** Only YouTube players are embedded; any other frame is removed with the wrapper the editor puts around it. */
    private void sanitizeIframe(Element iframe) {
        if (isAllowedIframeSrc(iframe.attr("src"))) {
            // Fallback content of a frame is never shown, and browsers read it as raw text.
            iframe.empty();
            return;
        }
        Element wrapper = iframe.parent();
        iframe.remove();
        if (wrapper != null && wrapper.hasAttr("data-youtube-video") && wrapper.children().isEmpty() && !wrapper.hasText()) {
            wrapper.remove();
        }
    }

    private boolean isAllowedIframeSrc(String src) {
        Matcher url = IFRAME_SRC.matcher(src == null ? "" : src.trim());
        return url.matches() && IFRAME_HOSTS.contains(url.group(1).toLowerCase(Locale.ROOT));
    }

    private void removeUnsafeLink(Element link) {
        if (!isSafeHref(link.attr("href"))) {
            link.removeAttr("href");
        }
    }

    /** An absolute URL needs an allowed scheme. Relative ones are kept, except protocol-relative ({@code //host}). */
    private boolean isSafeHref(String href) {
        // Browsers drop control characters and whitespace while parsing a URL: check what they would follow.
        String value = href == null ? "" : href.replaceAll("[\\u0000-\\u0020]+", "");
        Matcher scheme = URL_SCHEME.matcher(value);
        if (scheme.find()) {
            return SAFE_LINK_SCHEMES.contains(scheme.group(1).toLowerCase(Locale.ROOT));
        }
        // "\" counts as "/" in a browser, so "/\host" and "\\host" leave the site too.
        return !(value.startsWith("//") || value.startsWith("\\") || value.startsWith("/\\"));
    }

    private Set<String> parseHosts(String hosts) {
        Set<String> result = new HashSet<>();
        if (hosts == null || hosts.isBlank()) {
            return result;
        }
        for (String host : hosts.split(",")) {
            String normalized = host.trim().toLowerCase();
            if (!normalized.isBlank()) {
                result.add(normalized);
            }
        }
        return result;
    }

    private void addHostFromUrl(String url, Set<String> hosts) {
        if (url == null || url.isBlank() || url.startsWith("/")) {
            return;
        }
        try {
            String host = URI.create(url).getHost();
            if (host != null && !host.isBlank()) {
                hosts.add(host.toLowerCase());
            }
        } catch (IllegalArgumentException ignored) {
            // Invalid config should not disable local /files sanitizing.
        }
    }
}

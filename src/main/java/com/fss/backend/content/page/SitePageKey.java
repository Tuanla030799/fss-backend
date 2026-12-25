package com.fss.backend.content.page;

/**
 * The fixed set of editable storefront pages, in the order the admin lists them, with their default titles. A page
 * may also come with default text (a classpath resource), shown until an admin saves the page for the first time.
 */
public enum SitePageKey {
    ABOUT("about", "Về chúng tôi", null, null),
    PURCHASE_SHIPPING("purchase-shipping", "Cách mua hàng và hình thức vận chuyển", null, null),
    PRIVACY_POLICY("privacy-policy", "Chính sách bảo mật",
            "Cách The Pocket Shoes thu thập, sử dụng và bảo vệ thông tin cá nhân của khách hàng.",
            "site-pages/privacy-policy.html");

    private final String key;
    private final String defaultTitle;
    private final String defaultSummary;
    private final String defaultContentResource;

    SitePageKey(String key, String defaultTitle, String defaultSummary, String defaultContentResource) {
        this.key = key;
        this.defaultTitle = defaultTitle;
        this.defaultSummary = defaultSummary;
        this.defaultContentResource = defaultContentResource;
    }

    public String key() {
        return key;
    }

    public String defaultTitle() {
        return defaultTitle;
    }

    /** {@code null} for a page without default text. */
    public String defaultSummary() {
        return defaultSummary;
    }

    /** Classpath location of the default HTML, {@code null} for a page without default text. */
    public String defaultContentResource() {
        return defaultContentResource;
    }

    /** The page for a key from the URL, or {@code null} when the key is unknown. */
    public static SitePageKey fromKey(String key) {
        for (SitePageKey page : values()) {
            if (page.key.equals(key)) return page;
        }
        return null;
    }
}

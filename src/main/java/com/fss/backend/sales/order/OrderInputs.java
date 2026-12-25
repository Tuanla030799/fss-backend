package com.fss.backend.sales.order;

import com.fss.backend.common.ApiException;
import com.fss.backend.common.ErrorCode;

import java.util.regex.Pattern;

/** Cleans up what a customer typed at checkout. */
final class OrderInputs {
    private static final Pattern SEPARATORS = Pattern.compile("[\\s.()\\-]");
    /** Mobile ranges handed out in Vietnam: 03x, 05x, 07x, 08x and 09x, ten digits in total. */
    private static final Pattern VIETNAMESE_MOBILE = Pattern.compile("0(3[2-9]|5[25689]|7[06-9]|8[1-9]|9[0-46-9])\\d{7}");
    /** 0900000000, 0911111111, ...: typed to get past the form, practically never a customer's number. */
    private static final Pattern SEVEN_REPEATED_DIGITS = Pattern.compile(".*(\\d)\\1{6}");

    private OrderInputs() {
    }

    /**
     * The phone number as ten digits starting with 0, so one customer always has the same number whether they typed
     * {@code +84 90 123 4567} or {@code 0901.234.567}.
     */
    static String phone(String raw) {
        String digits = SEPARATORS.matcher(raw == null ? "" : raw).replaceAll("");
        if (digits.startsWith("+84")) digits = "0" + digits.substring(3);
        else if (digits.startsWith("84") && digits.length() == 11) digits = "0" + digits.substring(2);
        if (!VIETNAMESE_MOBILE.matcher(digits).matches() || SEVEN_REPEATED_DIGITS.matcher(digits).matches()) {
            throw new ApiException(ErrorCode.INVALID_PHONE,
                    "Số điện thoại không hợp lệ. Vui lòng nhập số di động Việt Nam, ví dụ 0901234567.");
        }
        return digits;
    }

    /** Trimmed text, or null when nothing was entered. */
    static String optional(String raw) {
        return raw == null || raw.isBlank() ? null : raw.trim();
    }
}

package com.fss.backend.sales.order;

import com.fss.backend.common.ApiException;
import com.fss.backend.common.ErrorCode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OrderInputsTest {
    @ParameterizedTest
    @CsvSource({
            "0901234567, 0901234567",
            "'  090 123 45 67 ', 0901234567",
            "0901.234.567, 0901234567",
            "(090) 123-4567, 0901234567",
            "+84901234567, 0901234567",
            "+84 90 123 4567, 0901234567",
            "84901234567, 0901234567",
            "0321234567, 0321234567",
            "0561234567, 0561234567",
            "0701234567, 0701234567",
            "0811234567, 0811234567",
            "0991234567, 0991234567",
            // Starts with 84 but is already a complete ten-digit number.
            "0841234567, 0841234567",
    })
    void acceptsVietnameseMobileNumbersInAnyCommonNotation(String typed, String stored) {
        assertEquals(stored, OrderInputs.phone(typed));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
            "", "   ", "abc", "090123456", "09012345678", "0123456789", "1234567890", "0212345678", "0301234567",
            "0511234567", "0721234567", "0801234567", "0951234567", "+85901234567", "090123456a", "0901234567x",
            "0900000000", "0911111111", "0988888888", "+84900000000",
            // Vietnamese digits only: other scripts' digits are not a phone number here.
            "٠٩٠١٢٣٤٥٦٧"
    })
    void rejectsEverythingElse(String typed) {
        ApiException error = assertThrows(ApiException.class, () -> OrderInputs.phone(typed));
        assertEquals(ErrorCode.INVALID_PHONE, error.code());
        assertEquals(400, error.status().value());
    }
}

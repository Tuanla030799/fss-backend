package com.fss.backend.common;

import jakarta.servlet.http.HttpServletRequestWrapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ClientAddressTest {
    @Test
    void usesTheEntryAddedByOurOwnProxy() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("10.0.0.1");
        request.addHeader("X-Forwarded-For", "1.2.3.4, 5.6.7.8");
        request.addHeader("X-Forwarded-For", " 203.0.113.9 ");
        assertEquals("203.0.113.9", ClientAddress.of(request));
    }

    @Test
    void readsThroughWrappersThatHideTheForwardedHeaders() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Forwarded-For", "1.2.3.4, 203.0.113.9");
        HttpServletRequestWrapper hiding = new HttpServletRequestWrapper(request) {
            @Override
            public java.util.Enumeration<String> getHeaders(String name) {
                return java.util.Collections.emptyEnumeration();
            }

            @Override
            public String getRemoteAddr() {
                return "1.2.3.4";
            }
        };
        assertEquals("203.0.113.9", ClientAddress.of(new HttpServletRequestWrapper(hiding)));
    }

    @Test
    void fallsBackToTheConnectionWithoutAProxy() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("192.0.2.7");
        assertEquals("192.0.2.7", ClientAddress.of(request));
        request.addHeader("X-Forwarded-For", " , ");
        assertEquals("192.0.2.7", ClientAddress.of(request));
    }
}

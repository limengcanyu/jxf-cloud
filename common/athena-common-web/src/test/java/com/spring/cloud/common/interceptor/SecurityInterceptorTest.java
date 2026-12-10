package com.spring.cloud.common.interceptor;

import com.spring.cloud.common.constant.TokenConst;
import com.spring.cloud.common.entity.User;
import com.spring.cloud.common.util.ThreadContextUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecurityInterceptorTest {

    private final SecurityInterceptor interceptor = new SecurityInterceptor();

    @AfterEach
    void clearContext() {
        ThreadContextUtil.clear();
    }

    @Test
    @DisplayName("请求头中的租户与用户信息写入线程上下文")
    void putsHeadersIntoThreadContext() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(TokenConst.TENANT_ID, "T000001");
        request.addHeader(TokenConst.COMPANY_ID, "C000001");
        request.addHeader(TokenConst.USER_ID, "U000001");
        request.addHeader(TokenConst.VERIFY_SIGNATURE, "succed");

        boolean allowed = interceptor.preHandle(request, new MockHttpServletResponse(), new Object());

        assertTrue(allowed);
        User user = ThreadContextUtil.getUser();
        assertEquals("T000001", user.getTenantId());
        assertEquals("C000001", user.getCompanyId());
        assertEquals("U000001", user.getUserId());
    }

    @Test
    @DisplayName("请求结束后清理线程上下文，避免线程复用串号")
    void clearsThreadContextAfterCompletion() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(TokenConst.USER_ID, "U000001");
        interceptor.preHandle(request, new MockHttpServletResponse(), new Object());

        interceptor.afterCompletion(request, new MockHttpServletResponse(), new Object(), null);

        assertNull(ThreadContextUtil.getUser());
    }
}

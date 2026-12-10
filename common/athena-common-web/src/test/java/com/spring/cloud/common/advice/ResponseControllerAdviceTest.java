package com.spring.cloud.common.advice;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.common.exception.MyException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ResponseControllerAdviceTest {

    @RestController
    static class DemoController {

        @GetMapping("/api/business")
        public String business() {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "未登录或登录已过期");
        }

        @GetMapping("/api/permission")
        public String permission() {
            throw new com.spring.cloud.common.exception.PermissionException("无权访问");
        }

        @GetMapping("/api/unknown")
        public String unknown() {
            throw new MyException("未知错误");
        }
    }

    private final MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new DemoController())
            .setControllerAdvice(new ResponseControllerAdvice())
            .build();

    @Test
    @DisplayName("业务异常按自身状态码返回")
    void handleApiException() throws Exception {
        mockMvc.perform(get("/api/business"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string(containsString("\"code\":\"401\"")))
                .andExpect(content().string(containsString("未登录或登录已过期")));
    }

    @Test
    @DisplayName("权限异常返回 403")
    void handlePermissionException() throws Exception {
        mockMvc.perform(get("/api/permission"))
                .andExpect(status().isForbidden())
                .andExpect(content().string(containsString("\"code\":\"403\"")));
    }

    @Test
    @DisplayName("未分类异常返回 500")
    void handleUnknownException() throws Exception {
        mockMvc.perform(get("/api/unknown"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().string(containsString("\"code\":\"500\"")));
    }
}

package com.wms;

import com.wms.utils.JwtUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M10：真实 HTTP 状态码。403 映射为 HTTP 403；401 按约定保留 HTTP 200 + body code=401。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("it")
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "wms.it", matches = "true")
class ExceptionStatusTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtUtils jwtUtils;

    @Test
    @DisplayName("E1 越权写接口返回 HTTP 403，body 仍带 code=403")
    void forbiddenReturnsHttp403() throws Exception {
        String guestToken = jwtUtils.createToken(4L, "guest");
        mockMvc.perform(post("/base/warehouse/add")
                        .header("Authorization", "Bearer " + guestToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"warehouseCode\":\"WH-E1\",\"warehouseName\":\"E1\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }

    @Test
    @DisplayName("E2 未登录保留 HTTP 200 + code=401（前端据此跳登录）")
    void unauthorizedStaysHttp200() throws Exception {
        mockMvc.perform(get("/base/warehouse/page"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(401));
    }
}

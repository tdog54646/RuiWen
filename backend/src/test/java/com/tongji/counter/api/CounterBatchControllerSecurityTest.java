package com.tongji.counter.api;

import com.tongji.auth.config.JwtRoleAuthenticationConverter;
import com.tongji.auth.config.SecurityConfig;
import com.tongji.auth.token.JwtService;
import com.tongji.counter.service.CounterService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(CounterBatchController.class)
@Import(SecurityConfig.class)
class CounterBatchControllerSecurityTest {

    @Autowired
    private MockMvc mvc;

    @MockBean
    private CounterService counterService;

    @MockBean
    private JwtService jwtService;

    @MockBean
    private JwtRoleAuthenticationConverter jwtRoleAuthenticationConverter;

    @MockBean
    private JwtDecoder jwtDecoder;

    @Test
    void batchRejectsUnauthenticatedRequests() throws Exception {
        mvc.perform(post("/api/counter/knowpost/batch")
                        .contentType("application/json")
                        .content("{\"ids\":[\"12\"]}"))
                .andExpect(status().isUnauthorized());
    }
}

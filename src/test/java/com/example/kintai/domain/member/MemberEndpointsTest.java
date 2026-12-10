package com.example.kintai.domain.member;

import com.example.kintai.domain.member.controller.MemberController;
import com.example.kintai.domain.member.dto.MemberDto;
import com.example.kintai.domain.member.mapper.MemberMapper;
import com.example.kintai.domain.member.service.MemberService;
import com.example.kintai.global.exception.GlobalExceptionHandler;
import com.example.kintai.config.SecurityConfig;
import com.example.kintai.global.security.CustomAccessDeniedHandler;
import com.example.kintai.global.security.CustomAuthenticationEntryPoint;
import com.example.kintai.global.security.CustomAuthenticationSuccessHandler;
import com.example.kintai.global.security.CustomUserDetailsService;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.List;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class MemberEndpointsTest {
    private final MemberMapper members = mock(MemberMapper.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new MemberController(new MemberService(members)))
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test
    void listAndDetailSerializeIdentityWithoutPassword() throws Exception {
        var member = new MemberDto();
        member.setMemberId(7L);
        member.setPassword("private-hash");
        when(members.findById(7L)).thenReturn(member);
        when(members.findAll()).thenReturn(List.of(member));
        mvc.perform(get("/api/members/7")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.memberId").value(7)).andExpect(jsonPath("$.data.password").doesNotHaveJsonPath());
        mvc.perform(get("/api/members")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].memberId").value(7)).andExpect(jsonPath("$.data[0].password").doesNotHaveJsonPath());
        mvc.perform(get("/members/sample")).andExpect(view().name("member/sample"))
                .andExpect(model().attribute("members", List.of(member)));
    }

    @Nested
    @WebMvcTest(MemberController.class)
    @Import({SecurityConfig.class, CustomAccessDeniedHandler.class, CustomAuthenticationEntryPoint.class})
    class AccessRules {
        @Autowired private MockMvc securedMvc;
        @MockitoBean private MemberService memberService;
        @MockitoBean private CustomUserDetailsService userDetailsService;
        @MockitoBean private CustomAuthenticationSuccessHandler successHandler;

        @ParameterizedTest
        @ValueSource(strings = {"/api/members", "/api/members/7"})
        void anonymousMemberApiRequestsRequireAuthentication(String path) throws Exception {
            securedMvc.perform(get(path).accept(MediaType.APPLICATION_JSON))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error").value("UNAUTHORIZED"));
            verifyNoInteractions(memberService);
        }

        @ParameterizedTest
        @ValueSource(strings = {"/api/members", "/api/members/7"})
        void staffMemberApiRequestsAreForbidden(String path) throws Exception {
            securedMvc.perform(get(path).accept(MediaType.APPLICATION_JSON).with(user("staff").roles("STAFF")))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.status").value(403));
            verifyNoInteractions(memberService);
        }

        @Test
        void anonymousMemberSampleRedirectsToLogin() throws Exception {
            securedMvc.perform(get("/members/sample").accept(MediaType.TEXT_HTML))
                    .andExpect(status().isFound()).andExpect(redirectedUrl("/login"));
            verifyNoInteractions(memberService);
        }

        @Test
        void staffMemberSampleRedirectsToDeniedLogin() throws Exception {
            securedMvc.perform(get("/members/sample").accept(MediaType.TEXT_HTML).with(user("staff").roles("STAFF")))
                    .andExpect(status().isFound()).andExpect(redirectedUrl("/login?denied=true"));
            verifyNoInteractions(memberService);
        }
    }

    @Test
    void missingMemberReturnsBusinessError() throws Exception {
        mvc.perform(get("/api/members/17")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message", org.hamcrest.Matchers.containsString("17")));
    }
}

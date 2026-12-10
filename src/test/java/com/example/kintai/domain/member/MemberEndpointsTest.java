package com.example.kintai.domain.member;

import com.example.kintai.domain.member.controller.MemberController;
import com.example.kintai.domain.member.dto.MemberDto;
import com.example.kintai.domain.member.mapper.MemberMapper;
import com.example.kintai.domain.member.service.MemberService;
import com.example.kintai.config.SecurityConfig;
import com.example.kintai.global.security.CustomAccessDeniedHandler;
import com.example.kintai.global.security.CustomAuthenticationEntryPoint;
import com.example.kintai.global.security.CustomAuthenticationSuccessHandler;
import com.example.kintai.global.security.CustomUserDetailsService;
import com.example.kintai.global.security.CustomUserDetails;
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
import java.util.List;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(MemberController.class)
@Import({MemberService.class, SecurityConfig.class, CustomAccessDeniedHandler.class, CustomAuthenticationEntryPoint.class})
class MemberEndpointsTest {
    @Autowired private MockMvc mvc;
    @MockitoBean private MemberMapper members;
    @MockitoBean private CustomUserDetailsService userDetailsService;
    @MockitoBean private CustomAuthenticationSuccessHandler successHandler;

    private CustomUserDetails owner(Long storeId) {
        var owner = new MemberDto();
        owner.setMemberId(1L);
        owner.setEmail("owner@example.test");
        owner.setRole("ROLE_OWNER");
        owner.setIsActive(true);
        return new CustomUserDetails(owner, null, storeId);
    }

    @Test
    void sameStoreListDetailAndSampleUseAuthenticatedStore() throws Exception {
        var member = new MemberDto();
        member.setMemberId(7L);
        member.setPassword("private-hash");
        member.setIsActive(true);
        var principal = user(owner(10L));
        when(members.findByStoreAndId(10L, 7L)).thenReturn(member);
        when(members.findByStore(10L)).thenReturn(List.of(member));

        mvc.perform(get("/api/members/7").with(principal)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.memberId").value(7))
                .andExpect(jsonPath("$.data.password").doesNotHaveJsonPath());
        mvc.perform(get("/api/members").with(principal)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].memberId").value(7))
                .andExpect(jsonPath("$.data[0].password").doesNotHaveJsonPath());
        mvc.perform(get("/members/sample").with(principal)).andExpect(status().isOk())
                .andExpect(view().name("member/sample")).andExpect(model().attribute("members", List.of(member)));
    }

    @Test
    void memberOfAnotherStoreIsForbidden() throws Exception {
        var member = new MemberDto();
        member.setMemberId(17L);
        when(members.findByStoreAndId(20L, 17L)).thenReturn(member);
        mvc.perform(get("/api/members/17").with(user(owner(20L)))).andExpect(status().isOk());
        mvc.perform(get("/api/members/17").with(user(owner(10L)))).andExpect(status().isForbidden());
        verify(members).findByStoreAndId(10L, 17L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/members", "/api/members/7", "/members/sample"})
    void ownerWithoutAStoreIsForbidden(String path) throws Exception {
        mvc.perform(get(path).with(user(owner(null)))).andExpect(status().isForbidden());
        verifyNoInteractions(members);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/members", "/api/members/7"})
    void anonymousMemberApiRequestsRequireAuthentication(String path) throws Exception {
        mvc.perform(get(path).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"));
        verifyNoInteractions(members);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/members", "/api/members/7"})
    void staffMemberApiRequestsAreForbidden(String path) throws Exception {
        mvc.perform(get(path).accept(MediaType.APPLICATION_JSON).with(user("staff").roles("STAFF")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));
        verifyNoInteractions(members);
    }

    @Test
    void anonymousMemberSampleRedirectsToLogin() throws Exception {
        mvc.perform(get("/members/sample").accept(MediaType.TEXT_HTML))
                .andExpect(status().isFound()).andExpect(redirectedUrl("/login"));
        verifyNoInteractions(members);
    }

    @Test
    void staffMemberSampleRedirectsToDeniedLogin() throws Exception {
        mvc.perform(get("/members/sample").accept(MediaType.TEXT_HTML).with(user("staff").roles("STAFF")))
                .andExpect(status().isFound()).andExpect(redirectedUrl("/login?denied=true"));
        verifyNoInteractions(members);
    }
}

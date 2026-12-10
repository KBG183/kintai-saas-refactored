package com.example.kintai.global.security;

import com.example.kintai.domain.member.dto.MemberDto;
import com.example.kintai.domain.member.mapper.MemberMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UsernameNotFoundException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LoginIdentityTest {
    private final MemberMapper members = mock(MemberMapper.class);
    private final CustomUserDetailsService service = new CustomUserDetailsService(members);
    private final String email = "worker@example.invalid";

    private MemberDto account(String role, Boolean active) {
        MemberDto member = new MemberDto();
        member.setMemberId(11L);
        member.setEmail(email);
        member.setPassword("stored-hash");
        member.setRole(role);
        member.setIsActive(active);
        when(members.findByEmail(email)).thenReturn(member);
        return member;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingAndDeactivatedAccountsStopBeforeStoreLookup(boolean exists) {
        if (exists) {
            account("ROLE_STAFF", false);
        }
        assertThatThrownBy(() -> service.loadUserByUsername(email))
                .isInstanceOf(UsernameNotFoundException.class);
        verify(members).findByEmail(email);
        verifyNoMoreInteractions(members);
    }

    @Test
    void staffPrincipalCarriesOnlyItsAssignedStoreAndAuthority() {
        account("ROLE_STAFF", true);
        StaffStoreInfoDto assignment = new StaffStoreInfoDto();
        assignment.setStoreStaffId(17L);
        assignment.setStoreId(8L);
        when(members.findStaffStoreInfoByMemberId(11L)).thenReturn(assignment);
        var user = (CustomUserDetails) service.loadUserByUsername(email);
        assertThat(user.getUsername()).isEqualTo(email);
        assertThat(user.getPassword()).isEqualTo("stored-hash");
        assertThat(user.isEnabled()).isTrue();
        assertThat(user.getStoreStaffId()).isEqualTo(17L);
        assertThat(user.getStoreId()).isEqualTo(8L);
        assertThat(user.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_STAFF");
        verify(members, never()).findStoreIdByOwnerMemberId(anyLong());
    }

    @Test
    void unassignedStaffHasNoTenantIdentity() {
        account("ROLE_STAFF", true);
        var user = (CustomUserDetails) service.loadUserByUsername(email);
        assertThat(user.getStoreId()).isNull();
        assertThat(user.getStoreStaffId()).isNull();
    }

    @Test
    void ownerUsesOwnershipLookupWithoutAcquiringAStaffIdentity() {
        account("ROLE_OWNER", true);
        when(members.findStoreIdByOwnerMemberId(11L)).thenReturn(9L);
        var user = (CustomUserDetails) service.loadUserByUsername(email);
        assertThat(user.getStoreId()).isEqualTo(9L);
        assertThat(user.getStoreStaffId()).isNull();
        verify(members, never()).findStaffStoreInfoByMemberId(anyLong());
    }
}

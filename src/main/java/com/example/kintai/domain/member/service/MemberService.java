package com.example.kintai.domain.member.service;

import com.example.kintai.domain.member.dto.MemberDto;
import com.example.kintai.domain.member.mapper.MemberMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class MemberService {

    private final MemberMapper memberMapper;

    public MemberDto getMemberById(Long storeId, Long memberId) {
        MemberDto member = memberMapper.findByStoreAndId(storeId, memberId);
        if (member == null) {
            throw new AccessDeniedException("対象会員を参照する権限がありません。");
        }
        return member;
    }

    public List<MemberDto> getMembersByStore(Long storeId) {
        return memberMapper.findByStore(storeId);
    }
}

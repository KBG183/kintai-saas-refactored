package com.example.kintai.domain.member.controller;

import com.example.kintai.domain.member.dto.MemberDto;
import com.example.kintai.domain.member.service.MemberService;
import com.example.kintai.global.common.ApiResponse;
import com.example.kintai.global.security.CustomUserDetails;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Controller
@RequiredArgsConstructor
public class MemberController {

    private final MemberService memberService;

    /**
     * 【画面サンプル】Thymeleaf共通レイアウトおよびデータバインディング確認
     * URL: GET /members/sample
     */
    @GetMapping("/members/sample")
    public String memberSampleView(Model model, @AuthenticationPrincipal CustomUserDetails owner) {
        List<MemberDto> members = memberService.getMembersByStore(ownerStoreId(owner));
        model.addAttribute("members", members);
        return "member/sample";
    }

    /**
     * 【REST API】店舗のスタッフ・オーナー一覧取得 (JSON)
     * URL: GET /api/members
     */
    @GetMapping("/api/members")
    @ResponseBody
    public ApiResponse<List<MemberDto>> getAllMembersApi(@AuthenticationPrincipal CustomUserDetails owner) {
        return ApiResponse.ok(memberService.getMembersByStore(ownerStoreId(owner)));
    }

    /**
     * 【REST API】単一会員情報取得
     * URL: GET /api/members/{id}
     */
    @GetMapping("/api/members/{id}")
    @ResponseBody
    public ApiResponse<MemberDto> getMemberApi(@PathVariable("id") Long id, @AuthenticationPrincipal CustomUserDetails owner) {
        return ApiResponse.ok(memberService.getMemberById(ownerStoreId(owner), id));
    }

    private Long ownerStoreId(CustomUserDetails owner) {
        if (owner == null || !"ROLE_OWNER".equals(owner.getRole()) || owner.getStoreId() == null) {
            throw new AccessDeniedException("所属店舗のオーナー権限が必要です。");
        }
        return owner.getStoreId();
    }
}

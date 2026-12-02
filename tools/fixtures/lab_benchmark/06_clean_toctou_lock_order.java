package com.example.kintai.lab;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CleanToctouLockOrder {
    private final ModRequestMapper modMapper;

    public CleanToctouLockOrder(ModRequestMapper modMapper) {
        this.modMapper = modMapper;
    }

    @Transactional
    public void approveMod(Long modRequestId, Long storeId) {
        ModRequestDto initial = modMapper.findById(modRequestId);
        if (initial == null) {
            throw new IllegalArgumentException("Not found");
        }
        if (!storeId.equals(initial.getStoreId())) {
            throw new AccessDeniedException("Forbidden store");
        }
        modMapper.lockStoreStaffForUpdate(initial.getStoreStaffId());
        ModRequestDto locked = modMapper.findByIdForUpdate(modRequestId);
        if (locked == null || !"PENDING".equals(locked.getApprovalStatus())) {
            throw new IllegalStateException("Already processed");
        }
        modMapper.updateApprovalStatus(modRequestId, storeId, "APPROVED");
    }
}

package com.example.kintai.lab;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BugToctouLockOrder {
    private final ModRequestMapper modMapper;

    public BugToctouLockOrder(ModRequestMapper modMapper) {
        this.modMapper = modMapper;
    }

    @Transactional
    public void approveMod(Long modRequestId, Long storeId) {
        // BUG: reads and validates PENDING status BEFORE acquiring pessimistic lock (TOCTOU race)
        ModRequestDto req = modMapper.findById(modRequestId);
        if (req == null || !"PENDING".equals(req.getApprovalStatus())) {
            throw new IllegalStateException("Already processed");
        }
        modMapper.lockStoreStaffForUpdate(req.getStoreStaffId());
        modMapper.updateApprovalStatus(modRequestId, storeId, "APPROVED");
    }
}

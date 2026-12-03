package com.example.kintai.domain.shift.mapper;

import com.example.kintai.domain.shift.dto.ShiftDto;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface ShiftMapper {

    List<ShiftDto> findShiftEvents(
            @Param("storeId") Long storeId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate
    );

    ShiftDto findById(@Param("shiftId") Long shiftId);

    ShiftDto findByIdForUpdate(@Param("shiftId") Long shiftId, @Param("storeId") Long storeId);

    List<ShiftDto> findByIds(
            @Param("shiftIds") List<Long> shiftIds,
            @Param("storeId") Long storeId
    );

    List<ShiftDto> findShiftsByIdsForUpdate(
            @Param("shiftIds") List<Long> shiftIds,
            @Param("storeId") Long storeId
    );

    Long findStoreIdByStoreStaffId(@Param("storeStaffId") Long storeStaffId);

    int insertShift(ShiftDto shift);

    int updateShiftConfirm(ShiftDto shift);

    int updateShiftReject(
            @Param("shiftId") Long shiftId,
            @Param("storeId") Long storeId,
            @Param("ownerMemo") String ownerMemo
    );

    boolean existsOverlapShift(
            @Param("storeStaffId") Long storeStaffId,
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime,
            @Param("excludeShiftId") Long excludeShiftId
    );

    // 排他制御: 同時更新防止のための悲観的ロック (SELECT ... FOR UPDATE)
    void lockStoreStaffForUpdate(@Param("storeStaffId") Long storeStaffId);

    List<Long> lockStoreStaffsByIdsForUpdate(
            @Param("storeStaffIds") List<Long> storeStaffIds,
            @Param("storeId") Long storeId
    );
}

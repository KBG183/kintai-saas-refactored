package com.example.kintai.domain.attendance.mapper;

import java.util.HashMap;
import java.util.List;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.ClassPathResource;
import static org.assertj.core.api.Assertions.assertThat;

class ModificationListSqlTest {
    private static final Configuration configuration = new Configuration();

    @BeforeAll
    static void parseMapper() throws Exception {
        var resource = new ClassPathResource("mapper/attendance/AttendanceMapper.xml");
        try (var stream = resource.getInputStream()) {
            new XMLMapperBuilder(stream, configuration, resource.getPath(), configuration.getSqlFragments()).parse();
        }
    }

    @ParameterizedTest
    @CsvSource({"findModRequestsByStoreId,storeId,store_id,", "findModRequestsByStoreId,storeId,store_id,PENDING",
            "findModRequestsByStoreStaffId,storeStaffId,store_staff_id,''",
            "findModRequestsByStoreStaffId,storeStaffId,store_staff_id,REJECTED"})
    void optionalStatusPreservesTenantPredicate(String query, String id, String column, String status) {
        var parameters = new HashMap<String, Object>();
        parameters.put(id, 11L);
        parameters.put("status", status);
        var sql = configuration.getMappedStatement(AttendanceMapper.class.getName() + "." + query).getBoundSql(parameters);
        String where = "WHERE r." + column + " = ?";
        boolean filtered = status != null && !status.isEmpty();
        if (filtered) {
            where += " AND r.approval_status = ?";
        }
        assertThat(sql.getSql().replaceAll("\\s+", " ").trim()).endsWith(where + " ORDER BY r.mod_request_id DESC");
        assertThat(sql.getParameterMappings()).extracting(ParameterMapping::getProperty)
                .containsExactlyElementsOf(filtered ? List.of(id, "status") : List.of(id));
    }
}

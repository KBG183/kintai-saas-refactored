package com.example.kintai.domain.payroll.mapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PayrollMapperSqlTest {

    private static Configuration configuration;

    @BeforeAll
    static void loadMapper() throws Exception {
        configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(PayrollMapper.class);
        ClassPathResource xmlResource = new ClassPathResource("mapper/payroll/PayrollMapper.xml");
        try (InputStream is = xmlResource.getInputStream()) {
            new XMLMapperBuilder(is, configuration, xmlResource.getPath(), configuration.getSqlFragments()).parse();
        }
    }

    @Test
    @DisplayName("findPayrollsByStaff binds storeStaffId only and sorts descending when targetYearMonth is null")
    void findPayrollsByStaffWithoutMonthBindsOnlyStaffId() {
        MappedStatement ms = configuration.getMappedStatement(PayrollMapper.class.getName() + ".findPayrollsByStaff");
        Map<String, Object> params = new HashMap<>();
        params.put("storeStaffId", 10L);
        params.put("targetYearMonth", null);

        BoundSql boundSql = ms.getBoundSql(params);
        String normalizedSql = boundSql.getSql().replaceAll("\\s+", " ").trim();

        assertThat(normalizedSql).contains("WHERE p.store_staff_id = ?");
        assertThat(normalizedSql).doesNotContain("AND p.target_year_month = ?");
        assertThat(normalizedSql).contains("ORDER BY p.target_year_month DESC, p.payroll_id DESC");
        List<String> properties = boundSql.getParameterMappings().stream()
                .map(ParameterMapping::getProperty)
                .toList();
        assertThat(properties).containsExactly("storeStaffId");
    }

    @Test
    @DisplayName("findPayrollsByStaff binds both storeStaffId and targetYearMonth when month filter is given")
    void findPayrollsByStaffWithMonthBindsBothParameters() {
        MappedStatement ms = configuration.getMappedStatement(PayrollMapper.class.getName() + ".findPayrollsByStaff");
        Map<String, Object> params = new HashMap<>();
        params.put("storeStaffId", 10L);
        params.put("targetYearMonth", "2026-12");

        BoundSql boundSql = ms.getBoundSql(params);
        String normalizedSql = boundSql.getSql().replaceAll("\\s+", " ").trim();

        assertThat(normalizedSql).contains("WHERE p.store_staff_id = ? AND p.target_year_month = ?");
        assertThat(normalizedSql).contains("ORDER BY p.target_year_month DESC, p.payroll_id DESC");
        List<String> properties = boundSql.getParameterMappings().stream()
                .map(ParameterMapping::getProperty)
                .toList();
        assertThat(properties).containsExactly("storeStaffId", "targetYearMonth");
    }
}

package com.example.kintai.domain.member.mapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.ClassPathResource;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class MemberLookupSqlTest {
    private static final Configuration configuration = new Configuration();

    @BeforeAll
    static void parseMapper() throws Exception {
        var resource = new ClassPathResource("mapper/member/MemberMapper.xml");
        try (var stream = resource.getInputStream()) {
            new XMLMapperBuilder(stream, configuration, resource.getPath(), configuration.getSqlFragments()).parse();
        }
    }

    @ParameterizedTest
    @CsvSource({"findByStore,ORDER BY m.member_id DESC", "findByStoreAndId,AND m.member_id = ?"})
    void memberLookupScopesBothOwnerAndStaffToStore(String query, String suffix) {
        var mapped = configuration.getMappedStatement(MemberMapper.class.getName() + "." + query);
        var sql = mapped.getBoundSql(Map.of("storeId", 10L, "memberId", 7L));
        assertThat(sql.getSql().replaceAll("\\s+", " ").trim()).endsWith(
                "WHERE m.member_id IN ( SELECT owner_id FROM store WHERE store_id = ? UNION ALL "
                        + "SELECT member_id FROM store_staff WHERE store_id = ? ) " + suffix);
        var parameters = sql.getParameterMappings().stream().map(ParameterMapping::getProperty).toList();
        assertThat(parameters).isEqualTo(query.equals("findByStore")
                ? java.util.List.of("storeId", "storeId") : java.util.List.of("storeId", "storeId", "memberId"));
    }

    @ParameterizedTest
    @CsvSource({"findStoreStaffIdByMemberId,member_id", "findStaffStoreInfoByMemberId,member_id",
            "findStoreIdByOwnerMemberId,owner_id"})
    void principalLookupBindsMemberAndScopesStaffToActiveEmployment(String lookup, String column) {
        var mapped = configuration.getMappedStatement(MemberMapper.class.getName() + "." + lookup);
        var sql = mapped.getBoundSql(Map.of("memberId", 12L));
        String expected = "WHERE " + column + " = ?";
        String orderColumn = column.equals("member_id") ? "store_staff_id" : "store_id";
        if (column.equals("member_id")) {
            expected += " AND employment_status = 'ACTIVE'";
        }
        assertThat(sql.getSql().replaceAll("\\s+", " ").trim())
                .endsWith(expected + " ORDER BY " + orderColumn + " ASC LIMIT 1");
        assertThat(sql.getParameterMappings()).extracting(ParameterMapping::getProperty).containsExactly("memberId");
    }
}

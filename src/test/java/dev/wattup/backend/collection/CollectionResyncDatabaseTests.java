package dev.wattup.backend.collection;

import dev.wattup.backend.WattUpApplication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 수집이 끊기면 다음 정시 전체 조회를 기다리지 않고 바로 전체 조회로 다시 맞추는지 확인한다. */
@EnabledIfEnvironmentVariable(named = "WATTUP_TEST_DB_URL", matches = ".+")
class CollectionResyncDatabaseTests {

    @Test
    void asksForAFullSnapshotOnlyWhenTheChainIsBrokenAndNoFullRunIsRecent() {
        String url = System.getenv("WATTUP_TEST_DB_URL");
        if (!url.matches("jdbc:mysql://[^/?#]+/wattup_test(?:\\?[^#]*)?")) {
            throw new IllegalArgumentException("WATTUP_TEST_DB_URL must point to wattup_test");
        }
        try (var context = new SpringApplicationBuilder(WattUpApplication.class).web(WebApplicationType.NONE)
                .run("--spring.datasource.url=" + url, "--wattup.collection.enabled=false")) {
            var jdbc = context.getBean(JdbcTemplate.class);
            var runs = new CollectionRunRepository(jdbc);
            var now = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
            List<String> regions = List.of("91", "90", "89", "88");
            try {
                insert(jdbc, "91", now, 45, List.of(40, 35, 30, 25, 20, 15, 10, 5), null);   // 정상
                insert(jdbc, "90", now, 45, List.of(40, 35, 30, 25, 20, 15, 10, 5), 10);     // 10분 전 실패
                insert(jdbc, "89", now, 45, List.of(40, 35, 30, 25, 20), null);              // 20분째 공백
                insert(jdbc, "88", now, 8, List.of(5), 5);                                   // 실패했지만 전체 조회가 최근

                assertThat(runs.needsFullResync("91")).isFalse();
                assertThat(runs.needsFullResync("90")).isTrue();
                assertThat(runs.needsFullResync("89")).isTrue();
                assertThat(runs.needsFullResync("88")).isFalse();
            } finally {
                for (String region : regions) {
                    jdbc.update("DELETE FROM collection_runs WHERE region_code = ?", region);
                }
            }
        }
    }

    private static void insert(JdbcTemplate jdbc, String region, LocalDateTime now, int fullMinutesAgo,
                               List<Integer> deltaMinutesAgo, Integer failedMinutesAgo) {
        run(jdbc, region, "STATUS_FULL", "SUCCEEDED", now.minusMinutes(fullMinutesAgo));
        for (int minutes : deltaMinutesAgo) {
            boolean failed = failedMinutesAgo != null && failedMinutesAgo == minutes;
            run(jdbc, region, "STATUS_DELTA", failed ? "FAILED" : "SUCCEEDED", now.minusMinutes(minutes));
        }
    }

    private static void run(JdbcTemplate jdbc, String region, String type, String status, LocalDateTime startedAt) {
        jdbc.update("""
                INSERT INTO collection_runs (run_type, status, region_code, started_at, completed_at, is_complete)
                VALUES (?, ?, ?, ?, ?, ?)
                """, type, status, region, startedAt, startedAt.plusSeconds(30), status.equals("SUCCEEDED"));
    }
}

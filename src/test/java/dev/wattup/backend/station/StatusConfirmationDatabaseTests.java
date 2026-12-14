package dev.wattup.backend.station;

import dev.wattup.backend.WattUpApplication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;

import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 변경 조회에 나오지 않은(상태가 그대로인) 충전기를 끊김 없는 수집 체인 안에서는 최신 확인으로 보는지 검증한다.
 */
@EnabledIfEnvironmentVariable(named = "WATTUP_TEST_DB_URL", matches = ".+")
class StatusConfirmationDatabaseTests {
    private static final ChargerFilter ALL = ChargerFilter.forStation("ALL", null, null);

    @Test
    void unchangedChargerStaysFreshOnlyWhileTheCollectionChainIsUnbroken() {
        String url = System.getenv("WATTUP_TEST_DB_URL");
        if (!url.matches("jdbc:mysql://[^/?#]+/wattup_test(?:\\?[^#]*)?")) {
            throw new IllegalArgumentException("WATTUP_TEST_DB_URL must point to wattup_test");
        }
        try (var context = new SpringApplicationBuilder(WattUpApplication.class).web(WebApplicationType.NONE)
                .run("--spring.datasource.url=" + url, "--wattup.collection.enabled=false")) {
            var fixture = new Fixture(context.getBean(JdbcTemplate.class));
            var service = context.getBean(ChargingStationService.class);
            try {
                String healthy = fixture.region("97", 45, List.of(40, 35, 30, 25, 20, 15, 10, 5), List.of());
                String gap = fixture.region("96", 45, List.of(40, 35, 30, 25, 10, 5), List.of());
                String failed = fixture.region("95", 45, List.of(40, 35, 30, 25, 20, 15, 10, 5), List.of(20));
                String noDelta = fixture.region("94", 45, List.of(), List.of());

                assertThat(service.status(healthy, ALL).freshness()).isEqualTo(StationViews.Freshness.FRESH);
                assertThat(service.status(gap, ALL).freshness()).isEqualTo(StationViews.Freshness.STALE);
                assertThat(service.status(failed, ALL).freshness()).isEqualTo(StationViews.Freshness.STALE);
                assertThat(service.status(noDelta, ALL).freshness()).isEqualTo(StationViews.Freshness.STALE);

                // 공단이 '상태미확인'으로 보낸 지 오래된 충전기는 이용 불가로, 막 미확인이 된 충전기는 미확인으로 센다
                String dead = fixture.region("93", 45, List.of(40, 35, 30, 25, 20, 15, 10, 5), List.of());
                fixture.setStatus(dead, "9", "UNKNOWN", 48 * 60);
                String brief = fixture.region("92", 45, List.of(40, 35, 30, 25, 20, 15, 10, 5), List.of());
                fixture.setStatus(brief, "9", "UNKNOWN", 30);
                var deadCurrent = service.status(dead, ALL).current();
                assertThat(deadCurrent.unknownCount()).isZero();
                assertThat(deadCurrent.otherCount()).isEqualTo(1);
                assertThat(service.status(brief, ALL).current().unknownCount()).isEqualTo(1);
            } finally {
                fixture.cleanUp();
            }
        }
    }

    private static final class Fixture {
        private final JdbcTemplate jdbc;
        private final LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
        private final String prefix = "KECO:S" + UUID.randomUUID().toString().substring(0, 8);
        private final List<String> regions = new ArrayList<>();
        private final List<String> stations = new ArrayList<>();

        Fixture(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        /** 지역마다 전체 조회 1회와 변경 조회들을 넣고, 전체 조회에서만 관측된 충전기 1대를 둔 충전소 ID를 돌려준다. */
        String region(String code, int fullMinutesAgo, List<Integer> deltaMinutesAgo, List<Integer> failedMinutesAgo) {
            regions.add(code);
            LocalDateTime fullAt = now.minusMinutes(fullMinutesAgo);
            long fullRun = run(code, "STATUS_FULL", "SUCCEEDED", fullAt);
            for (int minutes : deltaMinutesAgo) {
                run(code, "STATUS_DELTA", failedMinutesAgo.contains(minutes) ? "FAILED" : "SUCCEEDED",
                        now.minusMinutes(minutes));
            }
            String station = prefix + code;
            stations.add(station);
            jdbc.update("""
                    INSERT INTO charging_stations (station_id, source_station_id, station_name, latitude, longitude)
                    VALUES (?, ?, 'Confirmation test', 34.1, 128.1)
                    """, station, station);
            long charger = insert("""
                    INSERT INTO chargers (station_id, source_charger_id, charger_type_code, output_kw, inventory_region)
                    VALUES (?, '01', '04', 50, ?)
                    """, station, code);
            LocalDateTime observedAt = fullAt.plusSeconds(10);
            long observation = insert("""
                    INSERT INTO charger_status_observations (charger_id, collection_run_id, raw_status_code,
                      normalized_status, observed_at, source_event_fingerprint)
                    VALUES (?, ?, '2', 'AVAILABLE', ?, ?)
                    """, charger, fullRun, observedAt, "0".repeat(64));
            jdbc.update("""
                    INSERT INTO charger_current_status (charger_id, latest_observation_id, raw_status_code,
                      normalized_status, last_observed_at)
                    VALUES (?, ?, '2', 'AVAILABLE', ?)
                    """, charger, observation, observedAt);
            return station;
        }

        void setStatus(String station, String raw, String normalized, int providerMinutesAgo) {
            jdbc.update("""
                    UPDATE charger_current_status cs JOIN chargers c ON c.charger_id = cs.charger_id
                    SET cs.raw_status_code = ?, cs.normalized_status = ?, cs.provider_status_updated_at = ?
                    WHERE c.station_id = ?
                    """, raw, normalized, now.minusMinutes(providerMinutesAgo), station);
        }

        private long run(String code, String type, String status, LocalDateTime startedAt) {
            return insert("""
                    INSERT INTO collection_runs (run_type, status, region_code, started_at, completed_at, is_complete)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """, type, status, code, startedAt, startedAt.plusSeconds(30), status.equals("SUCCEEDED"));
        }

        private long insert(String sql, Object... values) {
            var key = new GeneratedKeyHolder();
            jdbc.update(connection -> {
                var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
                for (int i = 0; i < values.length; i++) {
                    statement.setObject(i + 1, values[i]);
                }
                return statement;
            }, key);
            return Objects.requireNonNull(key.getKey()).longValue();
        }

        void cleanUp() {
            for (String station : stations) {
                jdbc.update("""
                        DELETE cs FROM charger_current_status cs JOIN chargers c ON c.charger_id = cs.charger_id
                        WHERE c.station_id = ?
                        """, station);
                jdbc.update("""
                        DELETE o FROM charger_status_observations o JOIN chargers c ON c.charger_id = o.charger_id
                        WHERE c.station_id = ?
                        """, station);
                jdbc.update("DELETE FROM chargers WHERE station_id = ?", station);
                jdbc.update("DELETE FROM charging_stations WHERE station_id = ?", station);
            }
            for (String code : regions) {
                jdbc.update("DELETE FROM collection_runs WHERE region_code = ?", code);
            }
        }
    }
}

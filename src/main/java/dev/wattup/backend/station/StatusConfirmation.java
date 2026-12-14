package dev.wattup.backend.station;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/**
 * 충전기 상태를 마지막으로 "확인한" 시각을 계산하는 SQL 조각.
 *
 * <p>변경 상태 조회(STATUS_DELTA)는 최근 10분 안에 상태가 바뀐 충전기만 돌려준다. 그래서 상태가 그대로인
 * 충전기는 {@code last_observed_at}이 마지막 전체 조회(STATUS_FULL) 시각에 머물고, 10분이 지나면 실제로는
 * 정상인데도 오래된 정보로 판정됐다.
 *
 * <p>여기서는 지역별로 마지막 성공 전체 조회 이후의 수집이 끊김 없이 이어졌는지 확인한다. 실패하거나 일부만 받은
 * 수집이 없고, 성공한 수집 사이 간격이 변경 조회 창(10분)을 넘지 않았다면, 그 사이 응답에 없던 충전기는
 * 상태가 바뀌지 않은 것으로 보고 마지막 성공 변경 조회의 완료 시각까지 확인된 것으로 본다. 체인이 끊기면
 * 기존처럼 {@code last_observed_at}만 쓴다.
 */
public final class StatusConfirmation {
    /** 변경 조회 창. {@code CollectionRunRepository#start}의 window_from과 같아야 한다. */
    static final int DELTA_WINDOW_SECONDS = 600;
    /**
     * 공단이 '상태미확인(9)'·'통신이상(1)'으로 보낸 지 이만큼 지난 충전기는 일시적 오류가 아니라 사용할 수 없는 충전기로 본다.
     * 2026-11 대구 수집에서 이 상태의 97%는 6시간 안에 풀렸고, 남은 충전기 대부분은 7일 넘게 그대로였다.
     */
    public static final Duration LONG_UNKNOWN = Duration.ofHours(6);
    /** 전체 조회는 1시간마다 실행된다. 여유를 두고 3시간 안의 수집 기록만 본다. */
    private static final long LOOKBACK_HOURS = 3;

    /** WITH 절에 넣는 CTE. 이름: region_confirmation(region_code, full_started, confirmed_at). */
    public static final String REGION_CTE = """
            confirmation_runs AS (
              SELECT run_id, region_code, run_type, started_at, completed_at,
                TIMESTAMPDIFF(SECOND,
                  LAG(started_at) OVER (PARTITION BY region_code ORDER BY started_at, run_id),
                  started_at) AS gap_s
              FROM collection_runs
              WHERE run_type IN ('STATUS_FULL', 'STATUS_DELTA') AND status = 'SUCCEEDED' AND is_complete = TRUE
                AND started_at >= :confirmSince
            ), confirmation_full AS (
              SELECT region_code, MAX(started_at) AS full_started
              FROM confirmation_runs WHERE run_type = 'STATUS_FULL'
              GROUP BY region_code
            ), region_confirmation AS (
              SELECT f.region_code, f.full_started, MAX(d.completed_at) AS confirmed_at
              FROM confirmation_full f
              JOIN confirmation_runs d ON d.region_code = f.region_code AND d.run_type = 'STATUS_DELTA'
                AND d.started_at > f.full_started
              WHERE NOT EXISTS (
                  SELECT 1 FROM confirmation_runs g
                  WHERE g.region_code = f.region_code AND g.started_at > f.full_started
                    AND g.started_at <= d.started_at AND g.gap_s > %d
                ) AND NOT EXISTS (
                  SELECT 1 FROM collection_runs bad
                  WHERE bad.region_code = f.region_code AND bad.run_type IN ('STATUS_FULL', 'STATUS_DELTA')
                    AND bad.status IN ('PARTIAL', 'FAILED')
                    AND bad.started_at >= f.full_started AND bad.started_at <= d.started_at
                )
              GROUP BY f.region_code, f.full_started
            )""".formatted(DELTA_WINDOW_SECONDS);

    /** chargers 별칭 c 기준 조인. */
    public static final String JOIN = "LEFT JOIN region_confirmation rc ON rc.region_code = c.inventory_region";

    /** charger_current_status 별칭 cs, region_confirmation 별칭 rc 기준 확인 시각. */
    public static final String CONFIRMED_AT = """
            (CASE WHEN rc.confirmed_at IS NOT NULL AND cs.last_observed_at >= rc.full_started
                  THEN GREATEST(cs.last_observed_at, rc.confirmed_at)
                  ELSE cs.last_observed_at END)""";

    /**
     * charger_current_status 별칭 cs 기준 화면용 상태. 오래 미확인인 충전기는 'UNAVAILABLE'(이용 불가)로 센다.
     * 파라미터 :longUnknownBefore 가 필요하다({@link #longUnknownBefore(Instant)}).
     */
    public static final String EFFECTIVE_STATUS = """
            (CASE WHEN cs.normalized_status = 'UNKNOWN' AND cs.provider_status_updated_at IS NOT NULL
                       AND cs.provider_status_updated_at < :longUnknownBefore THEN 'UNAVAILABLE'
                  ELSE cs.normalized_status END)""";

    private StatusConfirmation() {
    }

    public static LocalDateTime longUnknownBefore(Instant now) {
        return LocalDateTime.ofInstant(now.minus(LONG_UNKNOWN), ZoneOffset.UTC);
    }

    public static LocalDateTime since(Instant now) {
        return LocalDateTime.ofInstant(now.minus(LOOKBACK_HOURS, ChronoUnit.HOURS), ZoneOffset.UTC);
    }
}

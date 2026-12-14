package dev.wattup.backend.collection;

import org.springframework.scheduling.annotation.Scheduled;

import java.util.concurrent.TimeUnit;

final class KecoCollectionSchedule {
    private final KecoCollector collector;
    private final CollectionRunRepository runs;
    private final String region;
    private final boolean manualEnabled;

    KecoCollectionSchedule(KecoCollector collector, CollectionRunRepository runs, String region, boolean manualEnabled) {
        this.collector = collector;
        this.runs = runs;
        this.region = region;
        this.manualEnabled = manualEnabled;
    }

    @Scheduled(initialDelay = 0, fixedDelay = 1, timeUnit = TimeUnit.HOURS)
    void refreshFullSnapshot() {
        collector.collect(KecoEndpoint.FULL_INVENTORY);
    }

    @Scheduled(cron = "0 */5 * * * *", zone = "Asia/Seoul")
    void refreshChangedStatuses() {
        if (!runs.hasFullSnapshot(region)) {
            return;
        }
        // 실패한 수집이나 10분 넘는 공백이 있으면 변경 조회만으로는 상태를 확인할 수 없다.
        // 다음 정시 전체 조회(최대 1시간)를 기다리지 않고 바로 전체 조회로 다시 맞춘다.
        collector.collect(runs.needsFullResync(region) ? KecoEndpoint.FULL_INVENTORY : KecoEndpoint.CHANGED_STATUS);
    }

    @Scheduled(fixedDelay = 5, timeUnit = TimeUnit.SECONDS)
    void runManualRequests() {
        if (manualEnabled) {
            collector.collectQueued();
        }
    }
}

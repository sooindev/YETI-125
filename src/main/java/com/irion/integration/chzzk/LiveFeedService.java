package com.irion.integration.chzzk;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BinaryOperator;
import java.util.function.Supplier;

/**
 * 치지직 목록 캐시. 만료 시 한 스레드만 갱신.
 *
 * 만료된 값이 있으면 그 값을 바로 돌려주고 갱신은 뒤에서 한다(stale-while-revalidate).
 * 예전에는 갱신하는 동안 같은 목록을 원하는 요청이 전부 락 앞에서 치지직 응답을 기다렸다.
 * 값이 아예 없을 때(기동 직후, 첫 수신 실패)만 요청이 직접 받아 온다
 */
@Service
public class LiveFeedService implements DisposableBean {

    private static final Logger logger = LoggerFactory.getLogger(LiveFeedService.class);

    private static final long CACHE_DURATION = 10 * 60 * 1000; // 10분 (클립/비디오)
    private static final long LIVE_CACHE_DURATION = 1 * 60 * 1000; // 1분 (방송 상태)

    // 실패 후 재시도 간격. 없으면 요청마다 5초 타임아웃 재대기.
    // 가장 짧은 TTL(1분)보다 짧게 — 복구 감지가 늦어지면 안 됨
    private static final long FAILURE_BACKOFF = 30 * 1000; // 30초

    private static final int CLIP_INITIAL_PAGES = 2;   // 첫 요청에 미리 담아둘 분량
    public static final int CLIP_MAX = 3000;           // 메모리 상한
    private static final int CLIP_PAGES_PER_REQUEST = 10; // 한 요청이 외부에 낼 수 있는 최대 호출

    // 상한까지 채우는 확장 횟수. extendClips 는 한 번에 10장까지
    private static final int FULL_LOAD_ROUNDS =
            (CLIP_MAX + CLIP_PAGES_PER_REQUEST * ChzzkClient.CLIP_PAGE_SIZE - 1)
                    / (CLIP_PAGES_PER_REQUEST * ChzzkClient.CLIP_PAGE_SIZE);

    // 다시보기 페이지 상한 — 쌓이면 한 페이지를 넘음
    private static final int VIDEO_MAX_PAGES = 20;

    /** 이 사이트에서만 감출 다시보기. 제목은 바뀌므로 videoNo 기준 */
    private static final Set<String> HIDDEN_VIDEO_NOS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList(
                    "319019" // 이리온의 재채기.mp4 (2024-02-29)
            )));

    @Autowired
    private ChzzkClient chzzk;

    // 싱글턴 — 참조만 교체, 갱신은 락으로 한 스레드만
    private final AtomicReference<Snapshot<Map<String, Object>>> liveStatusCache = new AtomicReference<>();
    private final AtomicReference<Snapshot<ClipFeed>> clipsCache = new AtomicReference<>();
    private final AtomicReference<Snapshot<List<Map<String, Object>>>> videosCache = new AtomicReference<>();

    private final Object liveStatusLock = new Object();
    private final Object clipsLock = new Object();
    private final Object videosLock = new Object();

    /** 확장 진행 중 여부. 확장은 락 밖에서, 겹치면 있는 만큼만 */
    private final AtomicBoolean clipsExtending = new AtomicBoolean(false);

    /** 뒤에서 도는 갱신이 있는지. 캐시마다 하나만 — 몰려도 예약은 한 번 */
    private final AtomicBoolean liveStatusRefreshing = new AtomicBoolean(false);
    private final AtomicBoolean clipsRefreshing = new AtomicBoolean(false);
    private final AtomicBoolean videosRefreshing = new AtomicBoolean(false);

    /**
     * 뒤에서 하는 갱신용. 캐시 셋이 각자 한 번에 하나씩만 돌아 셋이면 충분하다.
     * 클립 전량 갱신(수 초)이 방송 상태 갱신을 붙잡지 않게 한 줄로 세우지 않는다.
     * 데몬 스레드 — 종료 처리를 놓쳐도 톰캣이 내려가는 것을 막지 않는다
     */
    private final ExecutorService refreshPool = Executors.newFixedThreadPool(3, new java.util.concurrent.ThreadFactory() {
        private final AtomicInteger seq = new AtomicInteger();

        @Override
        public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, "chzzk-refresh-" + seq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    });

    /** 테스트가 바꿔 끼운다 — 그 자리에서 돌리거나, 쌓아 두었다가 원하는 때 돌린다 */
    private Executor refresher = refreshPool;

    @Override
    public void destroy() {
        refreshPool.shutdownNow();
    }

    /** 클립 조각과 다음 커서. chzzk 페이징은 offset 이 아니라 커서 */
    public static final class ClipFeed {
        private final List<Map<String, Object>> clips;
        private final String nextClipUID;
        private final String nextReadCount;

        /** clipId → 클립. 상세 화면의 단건 조회용 */
        private final Map<String, Map<String, Object>> byId;

        ClipFeed(List<Map<String, Object>> clips, String nextClipUID, String nextReadCount) {
            this.clips = clips;
            this.nextClipUID = nextClipUID;
            this.nextReadCount = nextReadCount;

            Map<String, Map<String, Object>> index =
                    new HashMap<String, Map<String, Object>>(Math.max(16, clips.size() * 2));
            for (Map<String, Object> clip : clips) {
                Object id = clip.get("clipId");
                if (id instanceof String) {
                    index.put((String) id, clip);
                }
            }
            this.byId = index;
        }

        public List<Map<String, Object>> getClips() {
            return clips;
        }

        /** 목록에 있으면 클립, 없으면 null */
        public Map<String, Object> get(String clipId) {
            return (clipId == null) ? null : byId.get(clipId);
        }

        public int size() {
            return clips.size();
        }

        boolean hasNext() {
            return nextClipUID != null && !nextClipUID.isEmpty();
        }

        /** 커서 남음 + 상한 미도달 */
        public boolean canGrow() {
            return hasNext() && clips.size() < CLIP_MAX;
        }
    }

    /** 방송 상태. 실패 시 null */
    public Map<String, Object> getLiveStatus() {
        return cached("방송 상태", liveStatusCache, liveStatusLock, liveStatusRefreshing,
                LIVE_CACHE_DURATION, chzzk::fetchLiveStatus, null);
    }

    /** 클립을 need 개까지. 실패 시 null */
    public ClipFeed getClips(int need) {
        ClipFeed feed = cached("클립", clipsCache, clipsLock, clipsRefreshing,
                CACHE_DURATION, this::loadClips, LiveFeedService::deeperFeed);
        return (feed == null) ? null : extendClips(feed, need);
    }

    /**
     * 클립 조회 결과 — "없음" 과 "아직 모름" 의 구분.
     * 구분하지 않으면 목록을 덜 받은 순간의 멀쩡한 주소가 404 → 색인 삭제
     */
    public static final class ClipLookup {
        private final Map<String, Object> clip;
        private final boolean complete;

        ClipLookup(Map<String, Object> clip, boolean complete) {
            this.clip = clip;
            this.complete = complete;
        }

        /** 찾은 클립, 없으면 null */
        public Map<String, Object> getClip() {
            return clip;
        }

        /**
         * 목록을 끝까지 받았는지. 거짓이면 "없음" 으로 단정 불가.
         * 상한(CLIP_MAX) 도달도 참 — 상한을 넘는 클립은 오래된 것부터 조회 불가
         */
        public boolean isComplete() {
            return complete;
        }
    }

    /**
     * 클립 한 건 + 우리 채널 소유 확인.
     * 치지직 단건 API 는 채널을 주지 않아, 우리 목록에 있는지가 유일한 판단 근거
     */
    public ClipLookup findClip(String clipId) {
        if (clipId == null || clipId.isEmpty()) {
            // 아이디 모양 아님 — 더 받아도 없음
            return new ClipLookup(null, true);
        }

        ClipFeed feed = fullClips();
        if (feed == null) {
            // 목록 자체가 없음 — 클립이 없다는 뜻은 아님
            return new ClipLookup(null, false);
        }

        return new ClipLookup(feed.get(clipId), !feed.canGrow());
    }

    /** 클립 전량. 최신순 · 검색 · 사이트맵용. 실패 시 null */
    public ClipFeed getAllClips() {
        return fullClips();
    }

    /**
     * 커서가 마를 때까지 적재. 34페이지에 3초쯤, 이후 10분은 캐시.
     * 다른 스레드가 확장 중이면 크기 그대로 반환 — 대기 없이 있는 만큼만
     */
    private ClipFeed fullClips() {
        ClipFeed feed = getClips(CLIP_MAX);

        for (int round = 0; round < FULL_LOAD_ROUNDS && feed != null && feed.canGrow(); round++) {
            int before = feed.size();
            feed = getClips(CLIP_MAX);
            if (feed == null || feed.size() == before) {
                break;
            }
        }
        return feed;
    }

    /** 다시보기 목록. 실패 시 null */
    public List<Map<String, Object>> getVideos() {
        return cached("다시보기", videosCache, videosLock, videosRefreshing,
                CACHE_DURATION, this::loadVideos, null);
    }

    /**
     * 클립 목록 적재 — 처음이면 첫 묶음, 갱신이면 받아 둔 깊이까지.
     *
     * 예전에는 갱신 때도 첫 묶음(100개)만 받아 전량 목록을 갈아치웠다. 그러면 10분마다
     * 목록이 100개로 줄어, 다시 채워지는 몇 초 사이 클립 상세는 503,
     * 사이트맵은 일부만 나갔다. 이제는 이전 목록만큼 다 받은 뒤에야 바꾼다
     */
    private ClipFeed loadClips() {
        Snapshot<ClipFeed> snapshot = clipsCache.get();
        ClipFeed previous = (snapshot != null) ? snapshot.value : null;

        ClipFeed empty = new ClipFeed(new ArrayList<Map<String, Object>>(), null, null);

        if (previous == null) {
            ClipFeed feed = fetchMoreClips(empty, CLIP_INITIAL_PAGES);
            // 빈 목록 캐시 금지 — 장애가 10분간 굳음
            return feed.clips.isEmpty() ? null : feed;
        }

        // 끝까지 받아 둔 목록이면 이번에도 끝까지 — 그사이 늘어난 클립까지 담는다
        int target = previous.canGrow()
                ? Math.max(previous.size(), CLIP_INITIAL_PAGES * ChzzkClient.CLIP_PAGE_SIZE)
                : CLIP_MAX;
        int pages = (target + ChzzkClient.CLIP_PAGE_SIZE - 1) / ChzzkClient.CLIP_PAGE_SIZE;

        ClipFeed feed = fetchMoreClips(empty, pages);

        // 중간에 끊겼으면 실패로 친다 — 덜 받은 목록으로 바꾸면 고치려던 일이 그대로 난다.
        // null 이면 cached() 가 이전 목록을 유지하고 백오프 후 다시 시도한다
        if (feed.clips.isEmpty() || (feed.size() < target && feed.canGrow())) {
            return null;
        }
        return feed;
    }

    /**
     * 갱신 결과와 그사이 캐시에 놓인 목록 중 깊은 쪽.
     * 갱신이 받는 동안 다른 요청이 목록을 더 늘려 두었으면 그것을 남긴다 —
     * 얕은 쪽으로 바꾸면 다음 상세 요청이 다시 전량을 받으러 간다.
     * 남긴 목록은 다음 갱신 때 그 깊이로 새로 받는다
     */
    private static ClipFeed deeperFeed(ClipFeed current, ClipFeed loaded) {
        return (current != null && current.size() > loaded.size()) ? current : loaded;
    }

    /** need 개까지 확장. 적재 시각 갱신으로 더보기 중 TTL 만료 방지 */
    private ClipFeed extendClips(ClipFeed feed, int need) {
        if (feed.clips.size() >= need || !feed.hasNext() || feed.clips.size() >= CLIP_MAX) {
            return feed;
        }

        // 시작 지점만 락 안에서 결정
        ClipFeed base;
        synchronized (clipsLock) {
            Snapshot<ClipFeed> snapshot = clipsCache.get();
            base = (snapshot != null && snapshot.value != null) ? snapshot.value : feed;

            if (base.clips.size() >= need || !base.hasNext()) {
                return base;
            }
            // 이미 확장 중이면 대기하지 않음
            if (!clipsExtending.compareAndSet(false, true)) {
                return base;
            }
        }

        int shortfall = need - base.clips.size();
        int pages = Math.min((shortfall + ChzzkClient.CLIP_PAGE_SIZE - 1) / ChzzkClient.CLIP_PAGE_SIZE,
                CLIP_PAGES_PER_REQUEST);

        try {
            // 외부 호출은 락 밖에서 — 가장 오래 걸리는 구간
            ClipFeed grown = fetchMoreClips(base, pages);

            synchronized (clipsLock) {
                Snapshot<ClipFeed> snapshot = clipsCache.get();
                ClipFeed current = (snapshot != null) ? snapshot.value : null;

                // 받는 사이 목록이 교체됐으면 우리 커서는 지난 세대
                if (current != null && current != base) {
                    return current;
                }

                // 성공 — 실패 기록도 제거
                clipsCache.set(new Snapshot<ClipFeed>(grown, System.currentTimeMillis(), 0L));
                return grown;
            }
        } finally {
            clipsExtending.set(false);
        }
    }

    /** 커서를 따라 pages 만큼 적재 후 뒤에 추가 */
    private ClipFeed fetchMoreClips(ClipFeed feed, int pages) {
        List<Map<String, Object>> clips = new ArrayList<Map<String, Object>>(feed.clips);

        Set<String> ids = new HashSet<String>();
        for (Map<String, Object> clip : clips) {
            ids.add((String) clip.get("clipId"));
        }

        String uid = feed.nextClipUID;
        String readCount = feed.nextReadCount;
        boolean first = clips.isEmpty();

        for (int page = 0; page < pages && clips.size() < CLIP_MAX; page++) {
            if (!first && (uid == null || uid.isEmpty()))
                break;

            ChzzkClient.ClipPage fetched = chzzk.fetchClipPage(uid, readCount);
            if (fetched == null)
                break;

            int before = clips.size();
            for (Map<String, Object> clip : fetched.getClips()) {
                String id = (String) clip.get("clipId");
                if (id != null && ids.add(id)) {
                    clips.add(clip);
                }
            }

            uid = fetched.getNextClipUID();
            readCount = fetched.getNextReadCount();
            first = false;

            // 같은 페이지 반복 시 무한 루프 방지
            if (clips.size() == before)
                break;
        }

        if (clips.size() > CLIP_MAX)
            clips = new ArrayList<Map<String, Object>>(clips.subList(0, CLIP_MAX));

        return new ClipFeed(clips, uid, readCount);
    }

    /** 다시보기 적재. 빈 페이지가 나올 때까지 */
    private List<Map<String, Object>> loadVideos() {
        List<Map<String, Object>> videos = new ArrayList<Map<String, Object>>();
        Set<String> ids = new HashSet<String>();

        for (int page = 0; page < VIDEO_MAX_PAGES; page++) {
            List<Map<String, Object>> batch = chzzk.fetchVideoPage(page);
            if (batch == null || batch.isEmpty())
                break;

            for (Map<String, Object> video : batch) {
                String no = (String) video.get("videoNo");
                if (no == null || HIDDEN_VIDEO_NOS.contains(no))
                    continue;
                if (ids.add(no)) {
                    videos.add(video);
                }
            }

            // 마지막 페이지
            if (batch.size() < ChzzkClient.VIDEO_PAGE_SIZE)
                break;
        }

        // 첫 페이지부터 실패 시 만료 캐시로 폴백
        return videos.isEmpty() ? null : videos;
    }

    /** 값 · 적재 시각 · 마지막 실패 시각. 따로 두면 "새 값 + 옛 시각" 조합이 생김 */
    private static final class Snapshot<T> {
        final T value;
        final long loadedAt;

        /** 마지막 실패 시각. 없으면 0 */
        final long failedAt;

        Snapshot(T value, long loadedAt, long failedAt) {
            this.value = value;
            this.loadedAt = loadedAt;
            this.failedAt = failedAt;
        }

        /** 실패 기록은 값 없이도 남으므로 value 도 확인 */
        boolean isFresh(long ttl) {
            return value != null && System.currentTimeMillis() - loadedAt <= ttl;
        }

        /** 백오프 중 — 재호출 금지 */
        boolean inBackoff() {
            return failedAt != 0 && System.currentTimeMillis() - failedAt < FAILURE_BACKOFF;
        }
    }

    /** 지금 값을 그대로 써도 되는가 — 신선하거나, 백오프 중이라 다시 부르면 안 되거나 */
    private static <T> boolean usable(Snapshot<T> snapshot, long ttl) {
        return snapshot != null && (snapshot.isFresh(ttl) || snapshot.inBackoff());
    }

    /**
     * 만료 시 갱신. 한 스레드만 외부를 부르고, 실패하면 만료값이라도 반환.
     *
     * 만료값이 있으면 기다리지 않는다 — 그 값을 바로 돌려주고 갱신은 뒤로 넘긴다.
     * 값이 아예 없을 때만 요청이 직접 받아 오며, 그때는 한 스레드만 들어가고 나머지는
     * 락 앞에서 그 결과를 기다린다. 락 안에서도 백오프 확인 — 줄 서 있던 스레드가
     * 첫 실패를 보고 물러나야 함
     *
     * @param keep 갱신 결과와 그사이 캐시에 놓인 값 중 무엇을 남길지. null 이면 갱신 결과
     */
    private <T> T cached(String name, AtomicReference<Snapshot<T>> ref, Object lock,
                         AtomicBoolean refreshing, long ttl, Supplier<T> loader,
                         BinaryOperator<T> keep) {

        Snapshot<T> snapshot = ref.get();
        if (usable(snapshot, ttl)) {
            return snapshot.value;
        }

        if (snapshot != null && snapshot.value != null) {
            refreshInBackground(name, ref, lock, refreshing, ttl, loader, keep);

            // 갱신이 그 자리에서 끝났으면(테스트의 실행기) 새 값, 아니면 만료값
            Snapshot<T> latest = ref.get();
            return (latest != null && latest.value != null) ? latest.value : snapshot.value;
        }

        synchronized (lock) {
            // 대기 중 다른 스레드가 갱신했거나 실패했을 수 있음
            snapshot = ref.get();
            if (usable(snapshot, ttl)) {
                return snapshot.value;
            }
            return load(name, ref, lock, loader, keep);
        }
    }

    /**
     * 갱신을 뒤로 예약. 이미 돌고 있으면 아무것도 하지 않는다 —
     * 만료 직후 요청이 몰려도 외부 호출은 한 번
     */
    private <T> void refreshInBackground(String name, AtomicReference<Snapshot<T>> ref, Object lock,
                                         AtomicBoolean refreshing, long ttl, Supplier<T> loader,
                                         BinaryOperator<T> keep) {

        if (!refreshing.compareAndSet(false, true)) {
            return;
        }

        Runnable task = () -> {
            try {
                // 예약과 실행 사이에 다른 갱신이 끝났을 수 있다
                if (!usable(ref.get(), ttl)) {
                    load(name, ref, lock, loader, keep);
                }
            } catch (Throwable t) {
                // 여기서 새면 실행기 스레드가 조용히 죽고 원인도 남지 않는다
                logger.warn("치지직 {} 갱신 중 예기치 못한 오류", name, t);
            } finally {
                refreshing.set(false);
            }
        };

        try {
            refresher.execute(task);
        } catch (RejectedExecutionException e) {
            // 톰캣이 내려가는 중 — 만료값으로 버틴다
            refreshing.set(false);
        }
    }

    /**
     * 외부 호출은 락 밖에서, 결과 반영만 락 안에서.
     * 받는 데 수 초가 걸려도(클립 전량) 같은 락을 잠깐 쓰는 확장이 그동안 묶이지 않는다
     */
    private <T> T load(String name, AtomicReference<Snapshot<T>> ref, Object lock,
                       Supplier<T> loader, BinaryOperator<T> keep) {

        T loaded = null;
        String thrown = null;

        try {
            loaded = loader.get();
        } catch (Exception e) {
            // 여기까지 왔으면 호출이 아니라 파싱이 깨진 것 — 원인을 들고 간다
            thrown = e.getClass().getSimpleName()
                    + (e.getMessage() != null ? ": " + e.getMessage() : "");
        }

        synchronized (lock) {
            Snapshot<T> current = ref.get();

            // 상태 전환 시에만 로그를 남기려고 확인
            boolean wasFailing = current != null && current.failedAt != 0;

            if (loaded != null) {
                if (wasFailing) {
                    logger.info("치지직 {} 갱신이 다시 됩니다", name);
                }
                T kept = (keep != null && current != null && current.value != null)
                        ? keep.apply(current.value, loaded)
                        : loaded;

                // 성공 — 실패 기록 제거
                ref.set(new Snapshot<>(kept, System.currentTimeMillis(), 0L));
                return kept;
            }

            // 값 유지, 실패 시각만 갱신. 버리면 백오프 동안 화면이 빔
            T stale = (current != null) ? current.value : null;
            long staleAt = (current != null) ? current.loadedAt : 0L;

            // 실패 시작 시에만. 매번 남기면 장애 하루에 수천 줄
            if (!wasFailing) {
                logFailureStarted(name, stale, staleAt, thrown);
            }

            ref.set(new Snapshot<>(stale, staleAt, System.currentTimeMillis()));
            return stale;
        }
    }

    /** 무엇이 · 언제부터 · 왜 안 되는지 한 줄로 */
    private void logFailureStarted(String name, Object stale, long staleAt, String thrown) {
        String cause = (thrown != null) ? thrown : "치지직이 값을 주지 않았습니다";

        if (stale == null) {
            logger.warn("치지직 {} 를 아직 한 번도 받지 못했습니다 — {}", name, cause);
            return;
        }

        long minutes = (System.currentTimeMillis() - staleAt) / 60000;
        logger.warn("치지직 {} 갱신 실패 — {}분 전 값으로 버팁니다 ({})", name, minutes, cause);
    }
}

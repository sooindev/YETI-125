package com.irion.integration.chzzk;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 치지직 목록 캐시 — TTL 폴백 · 커서 페이징 · 확장 중복 방지 · 무한루프 차단.
 *
 * 지키려는 것 둘 — 치지직이 죽어도 화면이 죽지 않을 것(만료값 폴백),
 * 한 요청이 외부 API 를 무제한 호출하지 않을 것.
 *
 * 외부 호출은 ChzzkClient 상속 대역으로. 진짜 HTTP 는 ChzzkClientTest
 */
public class LiveFeedServiceTest {

    // ── 방송 상태 캐시 ────────────────────────────────────────

    @Test
    public void 캐시가_살아_있으면_외부를_다시_부르지_않는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.liveStatus = liveStatus(true);
        LiveFeedService service = serviceWith(chzzk);

        service.getLiveStatus();
        service.getLiveStatus();
        service.getLiveStatus();

        assertEquals("TTL 안에서는 한 번만 받아와야 한다", 1, chzzk.liveCalls.get());
    }

    @Test
    public void 캐시가_만료되면_다시_받아온다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.liveStatus = liveStatus(true);
        LiveFeedService service = serviceWith(chzzk);

        service.getLiveStatus();
        expire(service, "liveStatusCache");
        service.getLiveStatus();

        assertEquals(2, chzzk.liveCalls.get());
    }

    /** 치지직 장애 시 "오류" 가 아니라 낡은 값이 남아야 한다 */
    @Test
    public void 외부가_죽으면_만료된_값이라도_돌려준다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.liveStatus = liveStatus(true);
        LiveFeedService service = serviceWith(chzzk);

        service.getLiveStatus();
        expire(service, "liveStatusCache");
        chzzk.liveStatus = null; // 치지직 장애

        Map<String, Object> fallback = service.getLiveStatus();

        assertNotNull("만료된 값으로 물러나야 한다 — null 이면 화면이 오류로 떨어진다", fallback);
        assertEquals(Boolean.TRUE, fallback.get("isLive"));
    }

    /** 로더 예외도 마찬가지 — 호출부까지 올라가면 안 됨 */
    @Test
    public void 로더가_예외를_던져도_만료된_값으로_물러난다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.liveStatus = liveStatus(true);
        LiveFeedService service = serviceWith(chzzk);

        service.getLiveStatus();
        expire(service, "liveStatusCache");
        chzzk.liveFailure = new RuntimeException("치지직 타임아웃");

        Map<String, Object> fallback = service.getLiveStatus();

        assertNotNull("예외가 나도 만료된 값이 남아야 한다", fallback);
        assertEquals(Boolean.TRUE, fallback.get("isLive"));
    }

    /** 폴백할 값도 없는 첫 호출은 null. 실패 응답은 호출부가 만든다 */
    @Test
    public void 물러날_값이_없으면_null_이다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.liveStatus = null;

        assertNull(serviceWith(chzzk).getLiveStatus());
    }

    /** 갱신은 한 스레드만 — 나머지는 결과 공유 */
    @Test
    public void 동시에_몰려도_외부는_한_번만_부른다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.liveStatus = liveStatus(true);
        chzzk.liveDelayMillis = 50; // 겹칠 틈을 만든다
        LiveFeedService service = serviceWith(chzzk);

        int threads = 12;
        runConcurrently(threads, service::getLiveStatus);

        assertEquals(threads + " 개가 동시에 들어와도 외부 호출은 한 번이어야 한다",
                1, chzzk.liveCalls.get());
    }

    // ── 장애 백오프 ───────────────────────────────────────────

    /** 실패를 안 적으면 요청마다 락 안에서 5초 타임아웃 재대기 */
    @Test
    public void 실패한_직후에는_다시_두드리지_않는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.liveStatus = liveStatus(true);
        LiveFeedService service = serviceWith(chzzk);

        service.getLiveStatus();
        expire(service, "liveStatusCache");
        chzzk.liveStatus = null; // 치지직 장애

        service.getLiveStatus(); // 여기서 한 번 실패한다
        int afterFailure = chzzk.liveCalls.get();

        for (int i = 0; i < 10; i++) {
            service.getLiveStatus();
        }

        assertEquals("실패 뒤 10번을 더 불러도 외부 호출은 그대로여야 한다",
                afterFailure, chzzk.liveCalls.get());
    }

    /** 백오프 중에도 낡은 값은 계속 제공 — 화면이 비면 안 됨 */
    @Test
    public void 백오프_중에도_만료된_값은_계속_돌려준다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.liveStatus = liveStatus(true);
        LiveFeedService service = serviceWith(chzzk);

        service.getLiveStatus();
        expire(service, "liveStatusCache");
        chzzk.liveStatus = null;

        for (int i = 0; i < 5; i++) {
            Map<String, Object> status = service.getLiveStatus();
            assertNotNull("백오프 중에 null 이 나오면 화면이 오류로 떨어진다", status);
            assertEquals(Boolean.TRUE, status.get("isLive"));
        }
    }

    /** 백오프 경과 후 재시도 — 복구를 알아채야 한다 */
    @Test
    public void 백오프가_지나면_다시_시도한다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.liveStatus = liveStatus(true);
        LiveFeedService service = serviceWith(chzzk);

        service.getLiveStatus();
        expire(service, "liveStatusCache");
        chzzk.liveStatus = null;
        service.getLiveStatus(); // 실패
        int afterFailure = chzzk.liveCalls.get();

        expireBackoff(service, "liveStatusCache");
        chzzk.liveStatus = liveStatus(false); // 치지직 복구

        Map<String, Object> status = service.getLiveStatus();

        assertTrue("백오프가 지났으면 다시 불러야 한다", chzzk.liveCalls.get() > afterFailure);
        assertEquals("새로 받은 값이어야 한다", Boolean.FALSE, status.get("isLive"));
    }

    /** 복구 시 실패 기록 제거 — 안 지우면 다음 장애 때 백오프가 이미 지나 있다 */
    @Test
    public void 복구되면_실패_기록이_지워진다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.liveStatus = liveStatus(true);
        LiveFeedService service = serviceWith(chzzk);

        service.getLiveStatus();
        expire(service, "liveStatusCache");
        chzzk.liveStatus = null;
        service.getLiveStatus();

        assertTrue("실패가 기록돼야 한다", failedAt(service, "liveStatusCache") > 0);

        expireBackoff(service, "liveStatusCache");
        chzzk.liveStatus = liveStatus(true); // 복구
        service.getLiveStatus();

        assertEquals("성공했으면 실패 기록이 지워져야 한다",
                0L, failedAt(service, "liveStatusCache"));
    }

    /** 백오프가 막으려는 상황 — 장애 중 요청이 몰리면 스레드마다 타임아웃 재대기 */
    @Test
    public void 장애_중_동시에_몰려도_외부는_한_번만_부른다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.liveStatus = null;        // 치지직 장애
        chzzk.liveDelayMillis = 200;    // 타임아웃 대역을 줄여서 흉내낸다
        LiveFeedService service = serviceWith(chzzk);

        int threads = 20;
        runConcurrently(threads, service::getLiveStatus);

        assertEquals("장애 중 " + threads + " 건이 몰려도 외부 호출은 한 번이어야 한다",
                1, chzzk.liveCalls.get());
    }

    // ── 클립 ──────────────────────────────────────────────────

    /** 첫 요청에 두 페이지 선적재(CLIP_INITIAL_PAGES) */
    @Test
    public void 클립_첫_로드는_두_페이지를_받는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = endlessClipPages();
        LiveFeedService service = serviceWith(chzzk);

        LiveFeedService.ClipFeed feed = service.getClips(6);

        assertEquals(2, chzzk.clipCalls.get());
        assertEquals(2 * ChzzkClient.CLIP_PAGE_SIZE, feed.getClips().size());
        assertNull("첫 페이지는 커서 없이 부른다", chzzk.clipCursors.get(0));
        assertNotNull("두 번째부터는 커서를 실어야 한다", chzzk.clipCursors.get(1));
    }

    @Test
    public void 필요한_만큼만_이어_받는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = endlessClipPages();
        LiveFeedService service = serviceWith(chzzk);

        int loaded = 2 * ChzzkClient.CLIP_PAGE_SIZE;
        LiveFeedService.ClipFeed feed = service.getClips(loaded + 1);

        assertEquals("한 페이지만 더 받으면 된다", 3, chzzk.clipCalls.get());
        assertEquals(loaded + ChzzkClient.CLIP_PAGE_SIZE, feed.getClips().size());
    }

    /** 상한이 없으면 ?offset=2999 하나로 수십 번 호출됨 — CLIP_PAGES_PER_REQUEST 까지 */
    @Test
    public void 한_요청이_낼_수_있는_외부_호출에_상한이_있다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = endlessClipPages();
        LiveFeedService service = serviceWith(chzzk);

        LiveFeedService.ClipFeed feed = service.getClips(LiveFeedService.CLIP_MAX);

        assertEquals("첫 로드 2 + 확장 10 이 상한이다", 12, chzzk.clipCalls.get());
        assertEquals(12 * ChzzkClient.CLIP_PAGE_SIZE, feed.getClips().size());
        assertTrue("아직 더 남았다고 알려야 한다", feed.canGrow());
    }

    /** 두 페이지에 걸쳐 와도 한 번만 */
    @Test
    public void 같은_클립은_한_번만_담는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = call -> (call == 0)
                ? clipPage(0, 10, "cursor-1")
                : clipPage(5, 10, "cursor-2"); // 5..9 가 겹친다

        LiveFeedService service = serviceWith(chzzk);

        assertEquals(15, service.getClips(6).getClips().size());
    }

    /** 같은 페이지가 계속 오면 상한까지 헛돈다 — 진전 없으면 중단 */
    @Test
    public void 커서가_돌지_않으면_그_자리에서_멈춘다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        // 첫 두 페이지는 정상, 이후로는 본 것만 반복
        chzzk.clipPage = call -> (call < 2)
                ? clipPage(call * ChzzkClient.CLIP_PAGE_SIZE, ChzzkClient.CLIP_PAGE_SIZE, "cursor")
                : clipPage(0, ChzzkClient.CLIP_PAGE_SIZE, "cursor");

        LiveFeedService service = serviceWith(chzzk);
        service.getClips(LiveFeedService.CLIP_MAX);

        assertEquals("진전 없는 페이지를 받으면 즉시 멈춰야 한다 (상한 10 까지 헛돌면 12)",
                3, chzzk.clipCalls.get());
    }

    /** 빈 목록을 캐시하면 장애가 TTL(10분) 내내 굳는다 — 백오프(30초) 후 재시도 */
    @Test
    public void 클립이_비면_TTL_만큼_굳지_않는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = call -> null; // 치지직 장애
        LiveFeedService service = serviceWith(chzzk);

        assertNull(service.getClips(6));
        int afterFirst = chzzk.clipCalls.get();

        assertNull(service.getClips(6));
        assertEquals("실패 직후에는 다시 두드리면 안 된다", afterFirst, chzzk.clipCalls.get());

        expireBackoff(service, "clipsCache");
        assertNull(service.getClips(6));
        assertTrue("백오프가 지나면 다시 시도해야 한다 — TTL 10분을 기다리면 안 된다",
                chzzk.clipCalls.get() > afterFirst);
    }

    /** 확장 실패해도 기존 목록은 유지 */
    @Test
    public void 확장이_실패해도_받아둔_목록은_남는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = call -> (call < 2)
                ? clipPage(call * ChzzkClient.CLIP_PAGE_SIZE, ChzzkClient.CLIP_PAGE_SIZE, "cursor")
                : null; // 확장 시점에 치지직이 죽는다

        LiveFeedService service = serviceWith(chzzk);
        int loaded = 2 * ChzzkClient.CLIP_PAGE_SIZE;

        assertEquals(loaded, service.getClips(loaded + 50).getClips().size());
    }

    // ── 다시보기 ──────────────────────────────────────────────

    /** 한 페이지로 맞추면 쌓였을 때 잘림 — 마지막까지 적재 */
    @Test
    public void 다시보기는_마지막_페이지까지_이어_받는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.videoPage = page -> (page == 0)
                ? videos(0, ChzzkClient.VIDEO_PAGE_SIZE)  // 꽉 찬 페이지 — 더 있다
                : videos(100, 20);                        // 덜 찬 페이지 — 여기가 끝

        LiveFeedService service = serviceWith(chzzk);

        assertEquals(ChzzkClient.VIDEO_PAGE_SIZE + 20, service.getVideos().size());
        assertEquals("덜 찬 페이지를 만나면 멈춘다", 2, chzzk.videoCalls.get());
    }

    /** 페이지가 끝없이 와도 VIDEO_MAX_PAGES 에서 중단 */
    @Test
    public void 다시보기_페이지_수에_상한이_있다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.videoPage = page -> videos(page * ChzzkClient.VIDEO_PAGE_SIZE,
                ChzzkClient.VIDEO_PAGE_SIZE);

        LiveFeedService service = serviceWith(chzzk);
        service.getVideos();

        assertEquals(20, chzzk.videoCalls.get());
    }

    /** HIDDEN_VIDEO_NOS — 삭제가 아니라 이 사이트에서만 숨김 */
    @Test
    public void 감춘_다시보기는_목록에서_빠진다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.videoPage = page -> (page == 0)
                ? list(video("319019"), video("100"), video("101"))
                : null;

        List<Map<String, Object>> videos = serviceWith(chzzk).getVideos();

        assertEquals(2, videos.size());
        assertFalse("감춘 videoNo 가 목록에 남아 있다", videoNos(videos).contains("319019"));
        assertTrue(videoNos(videos).contains("100"));
    }

    @Test
    public void 같은_다시보기는_한_번만_담는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.videoPage = page -> (page == 0)
                ? videos(0, ChzzkClient.VIDEO_PAGE_SIZE)
                : videos(ChzzkClient.VIDEO_PAGE_SIZE - 10, 20); // 10개가 겹친다

        assertEquals(ChzzkClient.VIDEO_PAGE_SIZE + 10, serviceWith(chzzk).getVideos().size());
    }

    /** 첫 페이지부터 실패 시 만료 캐시로 폴백 */
    @Test
    public void 다시보기가_비면_TTL_만큼_굳지_않는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.videoPage = page -> null;
        LiveFeedService service = serviceWith(chzzk);

        assertNull(service.getVideos());
        int afterFirst = chzzk.videoCalls.get();

        assertNull(service.getVideos());
        assertEquals("실패 직후에는 다시 두드리면 안 된다", afterFirst, chzzk.videoCalls.get());

        expireBackoff(service, "videosCache");
        assertNull(service.getVideos());
        assertTrue("백오프가 지나면 다시 시도해야 한다", chzzk.videoCalls.get() > afterFirst);
    }

    @Test
    public void 다시보기도_외부가_죽으면_만료된_값을_돌려준다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.videoPage = page -> (page == 0) ? videos(0, 3) : null;
        LiveFeedService service = serviceWith(chzzk);

        assertEquals(3, service.getVideos().size());

        expire(service, "videosCache");
        chzzk.videoPage = page -> null; // 치지직 장애

        List<Map<String, Object>> fallback = service.getVideos();
        assertNotNull("만료된 값으로 물러나야 한다", fallback);
        assertEquals(3, fallback.size());
    }


    // ── 대역 ──────────────────────────────────────────────────

    // ── 로그 ─────────────────────────────────────────────────
    // 장애를 알아채는 유일한 통로. 적으면 놓치고, 많으면 "언제 시작됐나" 가 묻힌다

    @Test
    public void 실패가_시작될_때_한_번만_경고를_남긴다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.liveStatus = liveStatus(true);
        LiveFeedService service = serviceWith(chzzk);
        service.getLiveStatus();                       // 한 번은 성공시켜 둔다

        ListAppender<ILoggingEvent> log = captureLog();
        try {
            chzzk.liveStatus = null;                   // 여기서부터 치지직이 죽는다

            expire(service, "liveStatusCache");   // 낡았지만 아직 실패한 적은 없다
            service.getLiveStatus();              // 첫 실패 — 이 한 줄이 남아야 한다

            // 장애 지속 상태: 값 낡음(TTL 만료) + 실패 기록 있음 + 백오프만 경과.
            // expire() 는 실패 기록까지 지워 "처음 실패" 로 보이고,
            // expireBackoff() 는 적재 시각을 둬 캐시가 신선하다며 호출하지 않는다
            for (int i = 0; i < 9; i++) {
                long longAgo = System.currentTimeMillis() - LONG_AGO_MILLIS;
                rewriteSnapshot(service, "liveStatusCache", longAgo, longAgo);
                service.getLiveStatus();
            }

            assertEquals("실패가 이어지는 동안에는 한 줄만 남아야 한다",
                    1, warnings(log).size());
            assertTrue("무엇이 안 되는지 적혀 있어야 한다: " + warnings(log),
                    warnings(log).get(0).contains("방송 상태"));
        } finally {
            releaseLog(log);
        }
    }

    @Test
    public void 한_번도_못_받은_것과_낡은_값으로_버티는_것을_가른다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        LiveFeedService service = serviceWith(chzzk);   // 처음부터 실패한다

        ListAppender<ILoggingEvent> log = captureLog();
        try {
            service.getLiveStatus();
            assertTrue("첫 수신 실패는 따로 알려야 한다: " + warnings(log),
                    warnings(log).get(0).contains("한 번도 받지 못했습니다"));
        } finally {
            releaseLog(log);
        }
    }

    @Test
    public void 복구되면_알린다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        LiveFeedService service = serviceWith(chzzk);
        service.getLiveStatus();                       // 실패 상태로 만든다

        ListAppender<ILoggingEvent> log = captureLog();
        try {
            chzzk.liveStatus = liveStatus(true);
            expireBackoff(service, "liveStatusCache");
            service.getLiveStatus();

            boolean recovered = false;
            for (ILoggingEvent event : log.list) {
                if (event.getFormattedMessage().contains("다시 됩니다")) {
                    recovered = true;
                }
            }
            assertTrue("복구를 알리지 않으면 아직 죽은 줄 안다", recovered);
        } finally {
            releaseLog(log);
        }
    }

    /** 파싱 예외와 빈 응답은 원인이 다르다 */
    @Test
    public void 예외로_실패하면_원인을_남긴다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.liveFailure = new IllegalStateException("응답 모양이 바뀌었다");
        LiveFeedService service = serviceWith(chzzk);

        ListAppender<ILoggingEvent> log = captureLog();
        try {
            service.getLiveStatus();
            assertTrue("예외 내용이 로그에 없다: " + warnings(log),
                    warnings(log).get(0).contains("응답 모양이 바뀌었다"));
        } finally {
            releaseLog(log);
        }
    }

    // ── 클립 한 건 찾기 (상세 화면) ──────────────────────

    /**
     * 첫 적재는 두 페이지(100개)뿐 — 그 뒤에 있는 클립도 찾아내야 한다.
     * 404 를 내면 검색엔진에 올린 주소가 갑자기 없는 쪽이 된다
     */
    @Test
    public void 첫_묶음_너머의_클립도_찾아낸다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = finiteClipPages(6);   // 300개
        LiveFeedService service = serviceWith(chzzk);

        LiveFeedService.ClipLookup found = service.findClip("clip-250");

        assertNotNull("첫 두 페이지 밖에 있어도 찾아야 한다", found.getClip());
        assertEquals("클립 250", found.getClip().get("clipTitle"));
    }

    @Test
    public void 우리_채널에_없는_클립은_못_찾는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = finiteClipPages(2);
        LiveFeedService service = serviceWith(chzzk);

        LiveFeedService.ClipLookup missing = service.findClip("남의클립");

        assertNull("남의 채널 클립이 우리 주소로 열리면 안 된다", missing.getClip());
        assertTrue("목록을 끝까지 받았으니 없다고 단정해도 된다 (404)", missing.isComplete());
    }

    @Test
    public void 빈_clipId_는_치지직을_두드리지도_않는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = finiteClipPages(2);
        LiveFeedService service = serviceWith(chzzk);

        assertNull(service.findClip(null).getClip());
        assertNull(service.findClip("").getClip());
        assertTrue("모양부터 아니니 더 받아도 소용없다", service.findClip("").isComplete());
        assertEquals(0, chzzk.clipCalls.get());
    }

    /** 치지직 장애는 "없음" 이 아니라 "모름" — 404 가 아니라 503 이고, 근거가 isComplete */
    @Test
    public void 치지직이_죽어_있으면_없다고_단정하지_않는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();   // 모든 페이지가 실패한다
        LiveFeedService service = serviceWith(chzzk);

        LiveFeedService.ClipLookup unknown = service.findClip("clip-0");

        assertNull(unknown.getClip());
        assertFalse("목록이 아예 없다 — 없다고 단정할 수 없다", unknown.isComplete());
    }

    /** 커서가 남았는데 못 찾은 것도 "모름" */
    @Test
    public void 목록을_덜_받았으면_없다고_단정하지_않는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = endlessClipPages();   // 커서가 마르지 않는다
        LiveFeedService service = serviceWith(chzzk);

        // 상한(CLIP_MAX)까지 받으면 커서가 남아도 더 받지 않는다
        LiveFeedService.ClipLookup capped = service.findClip("clip-99999");

        assertNull(capped.getClip());
        assertTrue("상한에 닿았으면 우리로서는 끝까지 받은 것이다", capped.isComplete());
    }

    /** 한 번 채우면 다음 상세는 치지직을 다시 부르지 않는다 */
    @Test
    public void 채워둔_목록은_다시_받지_않는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = finiteClipPages(6);
        LiveFeedService service = serviceWith(chzzk);

        service.findClip("clip-250");
        int afterFirst = chzzk.clipCalls.get();

        service.findClip("clip-10");
        service.findClip("clip-299");

        assertEquals("TTL 안에서는 더 부르지 않는다", afterFirst, chzzk.clipCalls.get());
    }

    // ── 전량 적재 (최신순 · 검색 · 사이트맵) ─────────────

    @Test
    public void 커서가_마를_때까지_이어_받는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = finiteClipPages(34);   // 실제 채널과 비슷한 분량
        LiveFeedService service = serviceWith(chzzk);

        LiveFeedService.ClipFeed feed = service.getAllClips();

        assertNotNull(feed);
        assertEquals(34 * ChzzkClient.CLIP_PAGE_SIZE, feed.size());
        assertFalse("다 받았으면 더 늘 것이 없다", feed.canGrow());
    }

    /** 끝나지 않는 목록이어도 CLIP_MAX 에서 중단 — 안 그러면 2GB 서버가 클립으로 찬다 */
    @Test
    public void 전량_적재도_상한을_넘지_않는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = endlessClipPages();
        LiveFeedService service = serviceWith(chzzk);

        LiveFeedService.ClipFeed feed = service.getAllClips();

        assertNotNull(feed);
        assertEquals(LiveFeedService.CLIP_MAX, feed.size());
    }

    // ── 뒤에서 갱신 (stale-while-revalidate) ─────────────
    // 만료값이 있으면 요청은 치지직을 기다리지 않는다. 갱신은 한 번만, 뒤에서

    @Test
    public void 만료된_값이_있으면_기다리지_않고_바로_돌려준다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.liveStatus = liveStatus(true);
        HeldRefreshes held = new HeldRefreshes();
        LiveFeedService service = serviceWith(chzzk, held);

        service.getLiveStatus();
        expire(service, "liveStatusCache");
        chzzk.liveStatus = liveStatus(false);

        Map<String, Object> status = service.getLiveStatus();

        assertEquals("요청 스레드가 치지직을 부르면 안 된다", 1, chzzk.liveCalls.get());
        assertEquals("갱신이 끝나기 전에는 만료값", Boolean.TRUE, status.get("isLive"));
        assertEquals("갱신은 뒤로 예약돼야 한다", 1, held.queued.size());

        held.runAll();

        assertEquals(2, chzzk.liveCalls.get());
        assertEquals("갱신이 끝나면 새 값", Boolean.FALSE, service.getLiveStatus().get("isLive"));
    }

    @Test
    public void 만료_직후_몰려도_갱신은_한_번만_예약한다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.liveStatus = liveStatus(true);
        HeldRefreshes held = new HeldRefreshes();
        LiveFeedService service = serviceWith(chzzk, held);

        service.getLiveStatus();
        expire(service, "liveStatusCache");

        runConcurrently(20, service::getLiveStatus);

        assertEquals("20 건이 몰려도 예약은 한 번이어야 한다", 1, held.queued.size());
        held.runAll();
        assertEquals(2, chzzk.liveCalls.get());
    }

    /**
     * 고치려던 장애 그대로 — 예전에는 만료되면 목록이 첫 묶음(100개)으로 바뀌어
     * 다시 채워지는 동안 101번째 이후 클립 상세가 503, 사이트맵은 일부만 나갔다
     */
    @Test
    public void 뒤에서_갱신하는_동안에도_전량_목록이_줄지_않는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = finiteClipPages(34);
        HeldRefreshes held = new HeldRefreshes();
        LiveFeedService service = serviceWith(chzzk, held);

        int full = 34 * ChzzkClient.CLIP_PAGE_SIZE;
        assertEquals(full, service.getAllClips().size());
        int callsBefore = chzzk.clipCalls.get();

        expire(service, "clipsCache");
        chzzk.clipPage = finiteClipPagesFrom(callsBefore, 34);

        LiveFeedService.ClipLookup lookup = service.findClip("clip-1500");
        assertNotNull("만료 직후에도 깊은 곳의 클립을 찾아야 한다 (503 이면 안 된다)", lookup.getClip());
        assertTrue(lookup.isComplete());
        assertEquals("사이트맵·최신순이 일부만 받으면 안 된다", full, service.getAllClips().size());
        assertEquals("요청 스레드가 다시 받으러 가면 안 된다", callsBefore, chzzk.clipCalls.get());

        held.runAll();

        assertEquals("갱신은 전량을 한 번에 다시 받는다", callsBefore + 34, chzzk.clipCalls.get());
        LiveFeedService.ClipFeed refreshed = service.getAllClips();
        assertEquals(full, refreshed.size());
        assertFalse(refreshed.canGrow());
    }

    @Test
    public void 만료된_뒤에도_목록이_첫_묶음으로_줄지_않는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = finiteClipPages(34);
        LiveFeedService service = serviceWith(chzzk);

        int full = 34 * ChzzkClient.CLIP_PAGE_SIZE;
        service.getAllClips();

        expire(service, "clipsCache");
        chzzk.clipPage = finiteClipPagesFrom(chzzk.clipCalls.get(), 34);

        // 홈의 인기 클립 6개 요청이 갱신을 일으켜도 전량은 남는다
        assertEquals(full, service.getClips(6).size());
    }

    /** 덜 받은 목록으로 바꾸면 고치려던 일이 그대로 난다 — 실패로 치고 이전 목록을 둔다 */
    @Test
    public void 갱신이_중간에_끊기면_이전_목록을_유지한다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = finiteClipPages(34);
        LiveFeedService service = serviceWith(chzzk);

        int full = 34 * ChzzkClient.CLIP_PAGE_SIZE;
        service.getAllClips();

        expire(service, "clipsCache");
        int from = chzzk.clipCalls.get();
        chzzk.clipPage = call -> (call - from < 5)
                ? clipPage((call - from) * ChzzkClient.CLIP_PAGE_SIZE, ChzzkClient.CLIP_PAGE_SIZE, "cursor")
                : null; // 다섯 장째에서 치지직이 죽는다

        assertEquals(full, service.getAllClips().size());
        assertTrue("실패로 기록돼야 백오프 후 다시 시도한다", failedAt(service, "clipsCache") > 0);

        LiveFeedService.ClipLookup lookup = service.findClip("clip-1500");
        assertNotNull(lookup.getClip());
        assertTrue(lookup.isComplete());
    }

    /** 홈만 본 목록(100개)을 갱신할 때 전량을 받을 이유는 없다 */
    @Test
    public void 덜_받은_목록은_그_깊이만큼만_다시_받는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = endlessClipPages();
        LiveFeedService service = serviceWith(chzzk);

        service.getClips(6);
        assertEquals(2, chzzk.clipCalls.get());

        expire(service, "clipsCache");
        LiveFeedService.ClipFeed feed = service.getClips(6);

        assertEquals("받아 둔 두 장만큼만 다시", 4, chzzk.clipCalls.get());
        assertEquals(2 * ChzzkClient.CLIP_PAGE_SIZE, feed.size());
    }

    /** 갱신이 예약된 사이 다른 요청이 목록을 늘렸으면, 갱신이 그것을 얕은 목록으로 덮지 않는다 */
    @Test
    public void 갱신이_그사이_늘린_목록을_줄이지_않는다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.clipPage = endlessClipPages();
        HeldRefreshes held = new HeldRefreshes();
        LiveFeedService service = serviceWith(chzzk, held);

        service.getClips(6);
        expire(service, "clipsCache");
        service.getClips(6);                  // 100개 깊이의 갱신이 예약된다
        assertEquals(1, held.queued.size());

        service.getAllClips();                // 그사이 상세·사이트맵이 전량으로 늘린다
        held.runAll();

        assertEquals(LiveFeedService.CLIP_MAX, service.getAllClips().size());
    }

    /** 실행기가 내려간 뒤(톰캣 종료 중)에도 요청은 만료값으로 답한다 */
    @Test
    public void 갱신을_예약할_수_없어도_만료값으로_답한다() throws Exception {
        FakeChzzk chzzk = new FakeChzzk();
        chzzk.liveStatus = liveStatus(true);
        LiveFeedService service = serviceWith(chzzk, task -> {
            throw new java.util.concurrent.RejectedExecutionException("shut down");
        });

        // 첫 수신은 요청이 직접 — 실행기를 거치지 않는다
        assertNotNull(service.getLiveStatus());
        expire(service, "liveStatusCache");

        Map<String, Object> status = service.getLiveStatus();
        assertNotNull(status);
        assertEquals(Boolean.TRUE, status.get("isLive"));
    }

    private static ListAppender<ILoggingEvent> captureLog() {
        ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();
        appender.start();

        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                LoggerFactory.getLogger(LiveFeedService.class);
        logger.setLevel(Level.INFO);   // logback-test.xml 이 WARN 이라 복구(INFO)가 안 잡힌다
        logger.addAppender(appender);
        return appender;
    }

    private static void releaseLog(ListAppender<ILoggingEvent> appender) {
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                LoggerFactory.getLogger(LiveFeedService.class);
        logger.detachAppender(appender);
        logger.setLevel(null);
    }

    private static List<String> warnings(ListAppender<ILoggingEvent> appender) {
        List<String> messages = new ArrayList<String>();
        for (ILoggingEvent event : appender.list) {
            if (event.getLevel() == Level.WARN) {
                messages.add(event.getFormattedMessage());
            }
        }
        return messages;
    }


    /** ChzzkClient 상속 대역. 호출 커서도 기록 */
    private static final class FakeChzzk extends ChzzkClient {

        final AtomicInteger liveCalls = new AtomicInteger();
        final AtomicInteger clipCalls = new AtomicInteger();
        final AtomicInteger videoCalls = new AtomicInteger();

        /** 호출 시 실린 clipUID(첫 페이지는 null) */
        final List<String> clipCursors = new ArrayList<String>();

        Map<String, Object> liveStatus;
        RuntimeException liveFailure;
        long liveDelayMillis;

        /** 호출 순번 → 페이지. null = 실패 */
        IntFunction<ChzzkClient.ClipPage> clipPage = call -> null;

        /** 페이지 번호 → 목록. null = 실패 */
        IntFunction<List<Map<String, Object>>> videoPage = page -> null;

        @Override
        public Map<String, Object> fetchLiveStatus() {
            liveCalls.incrementAndGet();
            if (liveDelayMillis > 0) {
                try {
                    Thread.sleep(liveDelayMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (liveFailure != null) {
                throw liveFailure;
            }
            return liveStatus;
        }

        @Override
        public ChzzkClient.ClipPage fetchClipPage(String clipUID, String readCount) {
            synchronized (clipCursors) {
                clipCursors.add(clipUID);
            }
            return clipPage.apply(clipCalls.getAndIncrement());
        }

        @Override
        public List<Map<String, Object>> fetchVideoPage(int page) {
            videoCalls.incrementAndGet();
            return videoPage.apply(page);
        }
    }


    // ── 거들 ──────────────────────────────────────────────────

    /** 여러 스레드를 동시에 풀고 전부 끝날 때까지 대기 */
    private static void runConcurrently(int threads, Runnable task) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<Thread> pool = new ArrayList<Thread>();

        for (int i = 0; i < threads; i++) {
            Thread thread = new Thread(() -> {
                try {
                    start.await();
                    task.run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
            pool.add(thread);
            thread.start();
        }

        start.countDown();
        assertTrue("스레드가 제시간에 끝나지 않았다", done.await(10, TimeUnit.SECONDS));
        for (Thread thread : pool) {
            thread.join();
        }
    }

    /**
     * 뒤의 갱신을 그 자리에서 돌린다 — 만료 뒤 첫 호출이 곧바로 새 값을 보여 주므로
     * 갱신 결과를 따지는 테스트가 기다릴 필요가 없다. 기다리지 않음 자체는 HeldRefreshes 로
     */
    private static LiveFeedService serviceWith(FakeChzzk chzzk) throws Exception {
        return serviceWith(chzzk, Runnable::run);
    }

    private static LiveFeedService serviceWith(FakeChzzk chzzk, Executor refresher) throws Exception {
        LiveFeedService service = new LiveFeedService();
        Field field = LiveFeedService.class.getDeclaredField("chzzk");
        field.setAccessible(true);
        field.set(service, chzzk);

        Field executor = LiveFeedService.class.getDeclaredField("refresher");
        executor.setAccessible(true);
        executor.set(service, refresher);

        // 테스트마다 만든 서비스의 기본 스레드를 남기지 않는다
        service.destroy();
        return service;
    }

    /** 예약된 갱신을 쌓아만 두는 실행기 — "요청은 기다리지 않았다" 를 보이려고 */
    private static final class HeldRefreshes implements Executor {
        final List<Runnable> queued = new ArrayList<Runnable>();

        @Override
        public synchronized void execute(Runnable task) {
            queued.add(task);
        }

        synchronized void runAll() {
            List<Runnable> tasks = new ArrayList<Runnable>(queued);
            queued.clear();
            for (Runnable task : tasks) {
                task.run();
            }
        }
    }

    /** firstCall 번째 호출부터 pages 장을 주는 유한 목록 — 갱신이 처음부터 다시 받는 모습 */
    private static IntFunction<ChzzkClient.ClipPage> finiteClipPagesFrom(int firstCall, int pages) {
        IntFunction<ChzzkClient.ClipPage> finite = finiteClipPages(pages);
        return call -> finite.apply(call - firstCall);
    }

    /** 가장 긴 TTL(10분)·백오프(30초)보다 충분히 과거 */
    private static final long LONG_AGO_MILLIS = TimeUnit.HOURS.toMillis(1);

    /**
     * 캐시 만료. TTL 이 1~10분이라 적재 시각만 과거로 돌린다.
     * 실패 기록도 제거 — 만료와 백오프가 겹치면 원인을 가릴 수 없다
     */
    private static void expire(LiveFeedService service, String cacheField) throws Exception {
        rewriteSnapshot(service, cacheField,
                System.currentTimeMillis() - LONG_AGO_MILLIS, 0L);
    }

    /** 백오프만 해제. 적재 시각은 유지 */
    private static void expireBackoff(LiveFeedService service, String cacheField) throws Exception {
        rewriteSnapshot(service, cacheField,
                snapshotLong(service, cacheField, "loadedAt"),
                System.currentTimeMillis() - LONG_AGO_MILLIS);
    }

    /** 실패 기록 유무 — 복구 후 제거 확인용 */
    private static long failedAt(LiveFeedService service, String cacheField) throws Exception {
        return snapshotLong(service, cacheField, "failedAt");
    }

    /** 값은 유지하고 시각만 바꿔 Snapshot 교체 */
    private static void rewriteSnapshot(LiveFeedService service, String cacheField,
                                        long loadedAt, long failedAt) throws Exception {
        Object snapshot = snapshotOf(service, cacheField);

        Field valueField = snapshot.getClass().getDeclaredField("value");
        valueField.setAccessible(true);

        Constructor<?> constructor = snapshot.getClass()
                .getDeclaredConstructor(Object.class, long.class, long.class);
        constructor.setAccessible(true);

        cacheRef(service, cacheField).set(
                constructor.newInstance(valueField.get(snapshot), loadedAt, failedAt));
    }

    private static long snapshotLong(LiveFeedService service, String cacheField, String name)
            throws Exception {
        Object snapshot = snapshotOf(service, cacheField);
        Field field = snapshot.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.getLong(snapshot);
    }

    private static Object snapshotOf(LiveFeedService service, String cacheField) throws Exception {
        Object snapshot = cacheRef(service, cacheField).get();
        assertNotNull(cacheField + " 이 아직 비어 있다 — 손댈 값이 없다", snapshot);
        return snapshot;
    }

    @SuppressWarnings("unchecked")
    private static AtomicReference<Object> cacheRef(LiveFeedService service, String cacheField)
            throws Exception {
        Field field = LiveFeedService.class.getDeclaredField(cacheField);
        field.setAccessible(true);
        return (AtomicReference<Object>) field.get(service);
    }

    /** pages 장까지만 주고 커서를 끊는 유한 목록 */
    private static IntFunction<ChzzkClient.ClipPage> finiteClipPages(int pages) {
        return call -> {
            if (call >= pages) {
                return null;
            }
            boolean last = (call == pages - 1);
            return clipPage(call * ChzzkClient.CLIP_PAGE_SIZE,
                    ChzzkClient.CLIP_PAGE_SIZE, last ? null : "cursor-" + call);
        };
    }

    /** 매번 새 클립 50개와 커서를 주는 무한 목록 */
    private static IntFunction<ChzzkClient.ClipPage> endlessClipPages() {
        return call -> clipPage(call * ChzzkClient.CLIP_PAGE_SIZE,
                ChzzkClient.CLIP_PAGE_SIZE, "cursor-" + call);
    }

    private static ChzzkClient.ClipPage clipPage(int from, int count, String nextClipUID) {
        List<Map<String, Object>> clips = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < count; i++) {
            Map<String, Object> clip = new HashMap<String, Object>();
            clip.put("clipId", "clip-" + (from + i));
            clip.put("clipTitle", "클립 " + (from + i));
            clips.add(clip);
        }
        return new ChzzkClient.ClipPage(clips, nextClipUID, "100");
    }

    private static List<Map<String, Object>> videos(int from, int count) {
        List<Map<String, Object>> videos = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < count; i++) {
            videos.add(video(String.valueOf(from + i)));
        }
        return videos;
    }

    private static Map<String, Object> video(String videoNo) {
        Map<String, Object> video = new HashMap<String, Object>();
        video.put("videoNo", videoNo);
        video.put("videoTitle", "다시보기 " + videoNo);
        return video;
    }

    private static List<String> videoNos(List<Map<String, Object>> videos) {
        List<String> nos = new ArrayList<String>();
        for (Map<String, Object> video : videos) {
            nos.add((String) video.get("videoNo"));
        }
        return nos;
    }

    private static Map<String, Object> liveStatus(boolean isLive) {
        Map<String, Object> status = new HashMap<String, Object>();
        status.put("isLive", isLive);
        status.put("channelId", ChzzkClient.CHANNEL_ID);
        return status;
    }

    @SafeVarargs
    private static <T> List<T> list(T... items) {
        List<T> result = new ArrayList<T>();
        for (T item : items) {
            result.add(item);
        }
        return result;
    }
}

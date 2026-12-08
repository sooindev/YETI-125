/* 스크롤 등장 애니메이션 (Intersection Observer)

   부드럽게 보이려고 세 단계로 나눈다.
   1) 준비 — 화면 600px 앞에 오면 GPU 층을 미리 만들고(.reveal-ready → will-change)
      썸네일을 미리 해독한다. 등장 첫 프레임에 층 만들기·이미지 해독이 몰리면 툭 끊긴다.
   2) 등장 — 화면에 들어오면 .is-visible. 썸네일 해독이 덜 끝났으면 잠깐(최대 250ms) 기다린다.
   3) 정리 — 등장이 끝나면 등장 클래스를 모두 뗀다. will-change 가 남지 않고(카드 수백 장이
      GPU 층으로 남으면 모바일 메모리가 모자란다), 카드는 원래 호버 transition 으로 돌아간다. */

(function() {
    'use strict';

    const REVEAL_CLASSES = ['scroll-animate', 'fade-in', 'slide-up', 'scale-in', 'is-visible', 'reveal-ready'];
    const DECODE_WAIT_MS = 250;

    function decodeImages(el) {
        const imgs = el.querySelectorAll('img');
        return Promise.all(Array.prototype.map.call(imgs, function (img) {
            if (img.loading === 'lazy') img.loading = 'eager';   // 곧 보일 것 — 지금 받는다
            return img.decode ? img.decode().catch(function () {}) : Promise.resolve();
        }));
    }

    function finish(el) {
        REVEAL_CLASSES.forEach(function (c) { el.classList.remove(c); });
    }

    function reveal(el) {
        el.classList.add('is-visible');
        let done = false;
        function end() {
            if (done) return;
            done = true;
            el.removeEventListener('transitionend', onEnd);
            finish(el);
        }
        function onEnd(e) {
            if (e.target === el && e.propertyName === 'opacity') end();
        }
        el.addEventListener('transitionend', onEnd);
        // transition 이 꺼진 환경(동작 줄이기 등)에서는 transitionend 가 오지 않는다
        setTimeout(end, 1600);
    }

    const prepare = new IntersectionObserver(function (entries) {
        entries.forEach(function (entry) {
            if (!entry.isIntersecting) return;
            prepare.unobserve(entry.target);
            entry.target.classList.add('reveal-ready');
            entry.target._decoded = decodeImages(entry.target);
        });
    }, { rootMargin: '0px 0px 600px 0px' });

    const show = new IntersectionObserver(function (entries) {
        entries.forEach(function (entry) {
            if (!entry.isIntersecting) return;
            const el = entry.target;
            show.unobserve(el);
            prepare.unobserve(el);
            if (!el.classList.contains('reveal-ready')) {
                el.classList.add('reveal-ready');
                el._decoded = decodeImages(el);
            }
            const wait = new Promise(function (r) { setTimeout(r, DECODE_WAIT_MS); });
            Promise.race([el._decoded, wait]).then(function () {
                // 층이 만들어진 다음 프레임에 시작
                requestAnimationFrame(function () { reveal(el); });
            });
        });
    }, { threshold: 0.15, rootMargin: '0px 0px -50px 0px' });

    function observe(el) {
        if (el.classList.contains('is-visible') || el._revealObserved) return;
        el._revealObserved = true;
        prepare.observe(el);
        show.observe(el);
    }

    function init() {
        document.querySelectorAll('.scroll-animate').forEach(observe);
    }

    window.observeNewElements = function() {
        document.querySelectorAll('.scroll-animate').forEach(observe);
    };

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init);
    } else {
        init();
    }

})();

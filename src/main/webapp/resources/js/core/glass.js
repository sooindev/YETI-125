/*
  리퀴드 글래스 — liquidglass.dev 컴포넌트(js/vendor/liquidglass, MIT)를 붙이는 진입점.
  ES 모듈이라 <script type="module"> 로 싣는다(자동으로 defer).

  불러오기만 하면 페이지의 lg-navbar · lg-segmented 가 유리로 바뀐다.
  여기서 더 하는 일
    1) 토스트 — common.js 의 showToast() 가 YetiGlass.toast 를 찾으면 라이브러리 토스트로 띄운다.
       모듈이 실리지 않았으면(구형 브라우저) 원래 #toast 를 쓴다.

  라이브러리 파일을 바꿀 때는 liquidglass.dev 의 새 판을 통째로 덮어쓴다. 필터 코드는 엔진마다
  측정으로 맞춘 값이라 손으로 고치면 사파리에서 빈칸이 되기 쉽다.
*/
import { toast } from '../vendor/liquidglass/components.js';

window.YetiGlass = {
    /** type: 'success' | 'error' — common.js 의 showToast 와 같은 약속 */
    toast(message, type) {
        const t = toast(message, {
            icon: type === 'error' ? 'alert' : 'check',
            tone: 'light',
            duration: 3000,
        });
        t.element.dataset.type = type || 'success';
        return t;
    },
};

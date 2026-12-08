<%@ page pageEncoding="UTF-8" %>
<%-- 공개 상단바. 현재 페이지는 active 파라미터 — index / clips / schedule / info
     메뉴는 liquidglass.dev 의 lg-navbar(js/core/glass.js 가 불러온다). 렌즈는 aria-current 에 머문다.
     좁은 화면에서는 같은 메뉴가 화면 아래 떠 있는 탭바가 된다(liquid-glass.css) — 햄버거 없음 --%>
<header class="header">
  <div class="header-inner">
    <a href="/" class="logo">
      <span class="logo-text">YETI</span>
      <span class="logo-sub">125</span>
    </a>
    <lg-navbar class="site-nav" tone="light" aria-label="주요 메뉴">
      <a href="/"${param.active == 'index' ? ' aria-current="page"' : ''}>Index</a>
      <a href="/clips"${param.active == 'clips' ? ' aria-current="page"' : ''}>Clips</a>
      <a href="/schedule"${param.active == 'schedule' ? ' aria-current="page"' : ''}>Schedule</a>
      <a href="/info"${param.active == 'info' ? ' aria-current="page"' : ''}>Profile</a>
    </lg-navbar>
    <jsp:include page="/WEB-INF/views/layout/theme-toggle.jsp"/>
  </div>
</header>

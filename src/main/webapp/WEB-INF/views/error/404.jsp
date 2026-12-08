<%@ page contentType="text/html; charset=UTF-8" pageEncoding="UTF-8" %>
<!DOCTYPE html>
<html lang="ko">
<head>
  <meta charset="UTF-8">
  <meta name="viewport" content="width=device-width, initial-scale=1.0, viewport-fit=cover">
  <title>페이지를 찾을 수 없습니다 — YETI-125</title>
  <meta name="robots" content="noindex">

<jsp:include page="/WEB-INF/views/layout/head-assets.jsp"/>
  <link rel="stylesheet" href="/resources/css/base/common.css">
  <link rel="stylesheet" href="/resources/css/pages/error.css">
  <%-- 리퀴드 글래스 재질 — 페이지 CSS 뒤에 와야 덮는다 --%>
  <link rel="stylesheet" href="/resources/css/base/liquid-glass.css">
  <script type="module" src="/resources/js/core/glass.js"></script>
</head>
<body>

<main class="error-stage">
  <div class="shell error-shell">
    <span class="kicker">Error / 404</span>

    <h1 class="error-code display">404</h1>
    <p class="error-title">페이지를 찾을 수 없습니다</p>

    <p class="error-desc">
      주소가 바뀌었거나 삭제된 페이지일 수 있습니다.
      아래에서 원하는 곳으로 이동해 주세요.
    </p>

    <div class="error-actions">
      <a href="/" class="btn btn-primary">홈으로 <span class="btn-arrow">→</span></a>
      <a href="/schedule" class="btn">방송 일정</a>
      <a href="/info" class="btn">프로필</a>
    </div>

    <p class="error-meta idx">YETI-125 · IRION ARCHIVE</p>
  </div>
</main>

</body>
</html>

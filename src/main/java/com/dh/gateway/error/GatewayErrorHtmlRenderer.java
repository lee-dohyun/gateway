package com.dh.gateway.error;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.server.ServerWebExchange;

/**
 * 게이트웨이에서 직접 생성하는 오류 응답(400·401·403·404·429·500·502·503·504)을
 * PosSelect 브랜드 HTML 에러 페이지 또는 정제된 JSON 으로 렌더링한다(gateway#400).
 *
 * <p>브라우저 페이지 요청({@code Accept: text/html} 이고 {@code /api/**}·크롤러·헬스체크 경로가 아닌 요청)에만
 * HTML 을 반환하고, API 호출·JSON 클라이언트·헬스 프로브에는 기존 JSON/빈 본문 계약을 그대로 유지한다.
 * 스택 트레이스·예외 클래스명·클러스터 내부 서비스 호스트명은 응답에 절대 포함하지 않는다.
 */
public final class GatewayErrorHtmlRenderer {

    public static final MediaType TEXT_HTML_UTF8 = new MediaType("text", "html", StandardCharsets.UTF_8);
    public static final MediaType APPLICATION_JSON_UTF8 = new MediaType("application", "json", StandardCharsets.UTF_8);
    public static final String HOME_URL = "https://www.posselect.com";

    private record ErrorCopy(String title, String description) {
    }

    private static final ErrorCopy DEFAULT_COPY = new ErrorCopy(
            "오류가 발생했습니다",
            "요청을 처리하는 중 문제가 발생했습니다. 잠시 후 다시 시도해 주세요.");

    private static final Map<Integer, ErrorCopy> ERROR_COPIES = Map.of(
            400, new ErrorCopy(
                    "잘못된 요청입니다",
                    "요청 형식이 올바르지 않습니다. 입력하신 주소나 내용을 다시 확인해 주세요."),
            401, new ErrorCopy(
                    "로그인이 필요합니다",
                    "인증이 필요한 페이지입니다. 로그인 후 다시 이용해 주세요."),
            403, new ErrorCopy(
                    "접근 권한이 없습니다",
                    "이 페이지에 접근하거나 요청을 처리할 권한이 없습니다."),
            404, new ErrorCopy(
                    "페이지를 찾을 수 없습니다",
                    "요청하신 페이지가 존재하지 않거나 주소가 변경되었습니다."),
            429, new ErrorCopy(
                    "요청이 너무 많습니다",
                    "짧은 시간 동안 너무 많은 요청이 발생했습니다. 잠시 후 다시 시도해 주세요."),
            500, new ErrorCopy(
                    "일시적인 오류가 발생했습니다",
                    "서버에서 요청을 처리하는 중 문제가 발생했습니다. 잠시 후 다시 시도해 주세요."),
            502, new ErrorCopy(
                    "서비스 연결이 원활하지 않습니다",
                    "일시적으로 서비스에 연결할 수 없습니다. 잠시 후 다시 시도해 주세요."),
            503, new ErrorCopy(
                    "서비스 점검 또는 일시적 장애입니다",
                    "현재 요청을 처리할 수 없습니다. 잠시 후 다시 시도해 주세요."),
            504, new ErrorCopy(
                    "응답 시간이 초과되었습니다",
                    "서비스 응답이 지연되고 있습니다. 잠시 후 다시 시도해 주세요."));

    private static final Set<Integer> RENDERABLE_STATUSES = ERROR_COPIES.keySet();

    private GatewayErrorHtmlRenderer() {
    }

    /**
     * 요청이 브라우저 HTML 에러 페이지 대상인지 판정한다.
     *
     * <p>{@code /api/**}, {@code /robots.txt}, {@code /sitemap.xml}, {@code /actuator/**}, {@code /health}
     * 경로는 항상 {@code false} 이며, {@code Accept} 헤더에 {@code text/html} 이 명시(와일드카드 {@code *&#47;*} 제외,
     * {@code q > 0})된 경우에만 {@code true} 를 반환한다.
     */
    public static boolean wantsHtml(ServerHttpRequest request) {
        if (request == null) {
            return false;
        }
        if (isExcludedPath(request.getURI().getPath())) {
            return false;
        }
        return acceptsTextHtml(request);
    }

    /**
     * 서킷브레이커 {@code forward:/fallback} 등 내부 포워딩이 발생한 경우에도 원래 요청 URI 를 함께 검사해
     * {@code /api/**} 요청이 HTML 로 바뀌지 않도록 보장한다.
     */
    public static boolean wantsHtml(ServerWebExchange exchange) {
        if (exchange == null || !wantsHtml(exchange.getRequest())) {
            return false;
        }
        Object originalUrls = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ORIGINAL_REQUEST_URL_ATTR);
        if (originalUrls instanceof Collection<?> uris) {
            for (Object entry : uris) {
                if (entry instanceof URI uri && isExcludedPath(uri.getPath())) {
                    return false;
                }
            }
        }
        return true;
    }

    public static boolean isRenderableErrorStatus(int statusCode) {
        return RENDERABLE_STATUSES.contains(statusCode);
    }

    /** PosSelect 브랜드 컬러(#f2f2f3, #1d1f20, #234e95)를 적용한 자체 완결형 HTML 에러 페이지를 생성한다. */
    public static String render(int statusCode) {
        ErrorCopy copy = ERROR_COPIES.getOrDefault(statusCode, DEFAULT_COPY);
        return """
                <!DOCTYPE html>
                <html lang="ko">
                <head>
                  <meta charset="UTF-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1.0">
                  <meta name="robots" content="noindex, nofollow">
                  <title>%d %s | PosSelect</title>
                  <style>
                    * { box-sizing: border-box; margin: 0; padding: 0; }
                    body {
                      min-height: 100vh;
                      display: flex;
                      align-items: center;
                      justify-content: center;
                      padding: 24px 16px;
                      background-color: #f2f2f3;
                      color: #1d1f20;
                      font-family: -apple-system, BlinkMacSystemFont, "Apple SD Gothic Neo", "Pretendard", "Noto Sans KR", "Segoe UI", sans-serif;
                      line-height: 1.6;
                    }
                    .card {
                      width: 100%%;
                      max-width: 480px;
                      background-color: #ffffff;
                      border: 1px solid #e2e4e8;
                      border-radius: 16px;
                      padding: 40px 32px;
                      text-align: center;
                      box-shadow: 0 8px 24px rgba(29, 31, 32, 0.06);
                    }
                    .brand {
                      display: inline-block;
                      font-size: 20px;
                      font-weight: 800;
                      letter-spacing: -0.02em;
                      color: #234e95;
                      text-decoration: none;
                      margin-bottom: 24px;
                    }
                    .status-badge {
                      display: inline-block;
                      padding: 4px 14px;
                      border-radius: 999px;
                      background-color: rgba(35, 78, 149, 0.1);
                      color: #234e95;
                      font-size: 14px;
                      font-weight: 700;
                      letter-spacing: 0.04em;
                      margin-bottom: 16px;
                    }
                    h1 {
                      font-size: 22px;
                      font-weight: 700;
                      color: #1d1f20;
                      margin-bottom: 12px;
                      word-break: keep-all;
                    }
                    p {
                      font-size: 15px;
                      color: #52565c;
                      margin-bottom: 32px;
                      word-break: keep-all;
                    }
                    .actions {
                      display: flex;
                      gap: 12px;
                      justify-content: center;
                      flex-wrap: wrap;
                    }
                    .btn {
                      display: inline-flex;
                      align-items: center;
                      justify-content: center;
                      min-width: 132px;
                      padding: 12px 20px;
                      border-radius: 10px;
                      font-size: 14px;
                      font-weight: 600;
                      text-decoration: none;
                      cursor: pointer;
                      transition: background-color 0.15s ease, border-color 0.15s ease;
                    }
                    .btn-secondary {
                      background-color: #ffffff;
                      color: #1d1f20;
                      border: 1px solid #d1d5db;
                    }
                    .btn-secondary:hover {
                      background-color: #f2f2f3;
                    }
                    .btn-primary {
                      background-color: #234e95;
                      color: #ffffff;
                      border: 1px solid #234e95;
                    }
                    .btn-primary:hover {
                      background-color: #1b3d76;
                      border-color: #1b3d76;
                    }
                    @media (max-width: 480px) {
                      .card { padding: 32px 20px; }
                      h1 { font-size: 20px; }
                      .actions { flex-direction: column; }
                      .btn { width: 100%%; }
                    }
                  </style>
                </head>
                <body>
                  <main class="card" role="main">
                    <a class="brand" href="%s">PosSelect</a>
                    <div><span class="status-badge">ERROR %d</span></div>
                    <h1>%s</h1>
                    <p>%s</p>
                    <div class="actions">
                      <button type="button" class="btn btn-secondary" onclick="history.back()">이전 페이지</button>
                      <a class="btn btn-primary" href="%s">홈으로 이동</a>
                    </div>
                  </main>
                </body>
                </html>
                """.formatted(statusCode, copy.title(), HOME_URL, statusCode, copy.title(), copy.description(), HOME_URL);
    }

    /** 예외 메시지나 내부 호스트명 없이 상태 코드에 대응하는 정제된 JSON 본문을 생성한다. */
    public static String renderJson(int statusCode) {
        HttpStatus resolved = HttpStatus.resolve(statusCode);
        String reason = resolved != null ? resolved.getReasonPhrase() : "Error";
        ErrorCopy copy = ERROR_COPIES.getOrDefault(statusCode, DEFAULT_COPY);
        return "{\"status\":" + statusCode
                + ",\"error\":\"" + escapeJson(reason)
                + "\",\"message\":\"" + escapeJson(copy.title()) + "\"}";
    }

    private static boolean isExcludedPath(String path) {
        if (path == null) {
            return false;
        }
        return "/api".equals(path)
                || path.startsWith("/api/")
                || "/robots.txt".equals(path)
                || "/sitemap.xml".equals(path)
                || "/actuator".equals(path)
                || path.startsWith("/actuator/")
                || "/health".equals(path)
                || path.startsWith("/health/");
    }

    private static boolean acceptsTextHtml(ServerHttpRequest request) {
        List<MediaType> accepted;
        try {
            accepted = request.getHeaders().getAccept();
        } catch (InvalidMediaTypeException ex) {
            return false;
        }
        for (MediaType mediaType : accepted) {
            if (!mediaType.isWildcardType()
                    && !mediaType.isWildcardSubtype()
                    && "text".equalsIgnoreCase(mediaType.getType())
                    && "html".equalsIgnoreCase(mediaType.getSubtype())
                    && mediaType.getQualityValue() > 0.0) {
                return true;
            }
        }
        return false;
    }

    private static String escapeJson(String value) {
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }
}

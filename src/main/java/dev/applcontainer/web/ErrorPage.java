package dev.applcontainer.web;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;

import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.web.bind.annotation.RequestMapping;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.servlet.ModelAndView;

import java.util.Map;

@Controller
public class ErrorPage implements ErrorController {
    private final ObjectMapper json;

    public ErrorPage(ObjectMapper json) {
        this.json = json;
    }

    private record Message(String title, String description) {}

    private Message message(HttpStatus status, boolean missing) {
        if (missing) return new Message("필수 초기 데이터가 없습니다",
                "DB 담당자에게 아래 요청 ID를 전달해 주세요.\n초기 데이터 등록 후 다시 로그인해 주세요.");
        return switch (status.value()) {
            case 400 -> new Message("잘못된 요청입니다", "주소와 입력한 내용을 확인한 뒤 다시 시도해 주세요.");
            case 401 -> new Message("로그인이 필요합니다", "로그인한 뒤 다시 이용해 주세요.");
            case 403 -> new Message("접근 권한이 없습니다", "이 페이지를 이용하려면 관리자에게 접근 권한을 요청해 주세요.");
            case 404, 410 -> new Message("페이지를 찾을 수 없습니다", "입력한 주소를 확인하거나 홈에서 다시 찾아보세요.");
            case 405 -> new Message("지원하지 않는 요청입니다", "메뉴에서 해당 페이지를 다시 열어 주세요.");
            case 409 -> new Message("데이터가 변경되었습니다", "최신 데이터를 확인한 뒤 다시 시도해 주세요.");
            case 413 -> new Message("요청 용량이 너무 큽니다", "파일 크기나 한 번에 전송하는 데이터 양을 줄여 주세요.");
            case 429 -> new Message("요청이 너무 많습니다", "잠시 기다린 뒤 다시 시도해 주세요.");
            case 408, 504 -> new Message("응답 시간이 초과되었습니다", "처리 결과를 확인한 뒤 다시 시도해 주세요.");
            case 502, 503 -> new Message("서비스에 연결할 수 없습니다", "잠시 후 다시 시도해 주세요. 문제가 계속되면 관리자에게 문의해 주세요.");
            default -> status.is5xxServerError()
                    ? new Message("서버 오류가 발생했습니다", "잠시 후 다시 시도해 주세요.\n문제가 계속되면 관리자에게 요청 ID를 전달해 주세요.")
                    : new Message("요청을 처리할 수 없습니다", "입력한 내용을 확인한 뒤 다시 시도해 주세요.");
        };
    }

    @RequestMapping("/error")
    public ModelAndView error(HttpServletRequest request, HttpServletResponse response) throws java.io.IOException {
        Object code = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        var status = code instanceof Integer value ? HttpStatus.resolve(value) : null;
        if (status == null) status = HttpStatus.INTERNAL_SERVER_ERROR;
        response.setStatus(status.value());
        String path = String.valueOf(request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI));
        String accept = request.getHeader("Accept");
        boolean missing = Boolean.TRUE.equals(request.getAttribute("appl.missingInitialData"));
        var message = message(status, missing);
        if (path.equals(request.getContextPath() + "/api") || path.startsWith(request.getContextPath() + "/api/")
                || accept != null && accept.contains("application/json") && !accept.contains("text/html")) {
            response.setContentType("application/json");
            json.writeValue(response.getOutputStream(), Map.of("status", status.value(),
                    "message", message.title(), "requestId",
                    java.util.Objects.toString(request.getAttribute("appl.requestId"), "")));
            return null;
        }
        boolean login = missing || status == HttpStatus.UNAUTHORIZED || (request.getContextPath() + "/login")
                .equals(request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI));
        return new ModelAndView("error-page")
                .addObject("status", status.value())
                .addObject("title", message.title())
                .addObject("description", message.description())
                .addObject("login", login)
                .addObject("requestId", request.getAttribute("appl.requestId"));
    }
}

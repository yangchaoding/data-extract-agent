package com.cb.agent.api.http;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;

/**
 * 所有 {@code /api/} 下的请求先过这里，限制请求的大小。
 *
 * <p>请求体会整个读进内存，所以在读之前就按 {@code Content-Length} 拦下太大的（413）。
 * 没有 {@code Content-Length} 的（分块发送）没法事先知道大小，直接拒绝（411），让调用方换成带长度的发法。
 *
 * <p>这里不核对调用方的身份：接口不需要令牌，请求里带不带 {@code Authorization} 都一样。
 * 谁能连到这个服务由部署来管（监听的地址、网络、网关），见 application.yml 里 {@code server.address} 的说明。
 *
 * <p>健康检查和指标（{@code /actuator/}）不经过这里：它们没有请求体。
 */
@Component
public class RequestSizeFilter extends OncePerRequestFilter {

    private static final String PREFIX = "/api/";

    private final long maxBodyBytes;
    private final JsonMapper json = JsonMapper.builder().build();

    /**
     * @param maxRequestBytes 一次请求里的文件加起来最多多少字节（和 {@code UploadLimits} 用的是同一项配置）
     */
    public RequestSizeFilter(@Value("${agent.api.max-request-bytes:33554432}") long maxRequestBytes) {
        // 文件放在 JSON 里时是 base64，比原来大三分之一；再留一点给文件之外的东西
        this.maxBodyBytes = maxRequestBytes / 3 * 4 + 1024 * 1024;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !path.startsWith(PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String method = request.getMethod();
        if (method.equals("POST") || method.equals("PUT") || method.equals("PATCH")) {
            long length = request.getContentLengthLong();
            if (length < 0) {
                if (request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null) {
                    reject(response, 411, "length_required", "请求要带 Content-Length，不接受分块发送（Transfer-Encoding: chunked）");
                    return;
                }
                // 既没有长度也不是分块：没有请求体（比如取消任务的那个 POST），放行
            } else if (length > maxBodyBytes) {
                reject(response, 413, "too_large", "请求有 " + length + " 字节，超过了上限 " + maxBodyBytes
                        + " 字节（由配置 agent.api.max-request-bytes 算出）。分几次提交");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    private void reject(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getOutputStream().write(json.writeValueAsBytes(ApiExceptionHandler.body(code, message)));
    }
}

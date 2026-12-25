package com.huazie.fleamgmt.springmvc.common;

import com.huazie.fleamgmt.constant.FleamgmtConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.ModelAndView;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import java.io.PrintWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * <p> CSRF 防护拦截器 </p>
 *
 * <p> 项目基于 Session Cookie 鉴权，浏览器携带 Cookie 的跨站伪造请求与正常请求
 * 在服务端无法区分，这里采用双防线校验写请求（POST）：</p>
 * <ol>
 *     <li>同源校验：浏览器对 POST 请求总会携带 Origin（跨站）或 Referer（同源表单），
 *     其主机必须与请求的 Host 一致，跨站请求在此被拒绝；</li>
 *     <li>令牌校验：登录成功时生成随机令牌下发前端（前端持久化并在请求头携带），
 *     与 Session 中的令牌比对，防止仅靠头部信息构造的伪造请求。</li>
 * </ol>
 *
 * <p> 登录、注册、Session 检查接口在登录前无令牌，仅做同源校验；
 * GET 请求为幂等读操作，不在 CSRF 校验范围。 </p>
 *
 * @author huazie
 * @version 1.0.0
 * @since 1.0.0
 */
public class CsrfInterceptor implements HandlerInterceptor {

    private static final Logger LOGGER = LoggerFactory.getLogger(CsrfInterceptor.class);

    /** 业务接口地址模式：/business/{action}!{method}.flea */
    private static final Pattern BUSINESS_URL_PATTERN = Pattern.compile("^/business/([^/!]+)!([^/]+)\\.flea$");

    /** 前端携带令牌的请求头名称 */
    private static final String CSRF_TOKEN_HEADER = "X-CSRF-Token";

    /** 登录前无令牌的业务 action（登录/注册/Session 检查），仅做同源校验 */
    private static final Set<String> EXEMPT_TOKEN_ACTIONS = new HashSet<>(Arrays.asList(
            "fleamgmtLogin", "fleamgmtSignUp"));

    /** 跨站请求拒绝消息 */
    private static final String DENY_ORIGIN_MESSAGE = "非法请求来源，已被拒绝";

    /** 令牌无效拒绝消息 */
    private static final String DENY_TOKEN_MESSAGE = "请求令牌无效，请刷新页面后重试";

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {

        // 仅校验写请求：GET 等幂等操作不做 CSRF 校验
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            return true;
        }

        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (uri != null && contextPath != null && uri.startsWith(contextPath)) {
            uri = uri.substring(contextPath.length());
        }

        Matcher matcher = BUSINESS_URL_PATTERN.matcher(uri == null ? "" : uri);
        // 非业务接口不在此校验（页面/静态资源等不进 DispatcherServlet 的已由容器处理）
        if (!matcher.matches()) {
            return true;
        }

        // 防线一：同源校验（Origin 优先，Referer 兜底）
        if (!checkSameOrigin(request)) {
            LOGGER.warn("CSRF same-origin check denied, uri = {}, origin = {}, referer = {}",
                    uri, request.getHeader("Origin"), request.getHeader("Referer"));
            return deny(response, DENY_ORIGIN_MESSAGE);
        }

        // 防线二：令牌校验（登录/注册接口除外）
        String action = matcher.group(1);
        if (!EXEMPT_TOKEN_ACTIONS.contains(action) && !checkToken(request)) {
            LOGGER.warn("CSRF token check denied, uri = {}, account = {}", uri, request.getRemoteUser());
            return deny(response, DENY_TOKEN_MESSAGE);
        }

        return true;
    }

    /**
     * <p> 同源校验 </p>
     *
     * <p> 取 Origin（跨站请求必带）或 Referer（无 Origin 的请求兜底）中的源主机，
     * 与请求的 Host 头比对：现代浏览器对 POST 请求总携带两者之一，
     * 均缺失视为非法请求（fail-closed）。 </p>
     *
     * @param request 当前请求
     * @return true=同源放行；false=跨站或来源缺失
     * @since 1.0.0
     */
    private boolean checkSameOrigin(HttpServletRequest request) {
        String source = request.getHeader("Origin");
        if (source == null || source.trim().isEmpty()) {
            source = request.getHeader("Referer");
        }
        if (source == null || source.trim().isEmpty()) {
            return false;
        }
        String host = request.getHeader("Host");
        if (host == null || host.trim().isEmpty()) {
            // HTTP/1.1 请求必有 Host 头，缺失按异常处理
            return false;
        }
        try {
            URI sourceUri = new URI(source.trim());
            String sourceHost = sourceUri.getHost();
            // Origin 省略默认端口（URI.getPort() 返回 -1）时按协议规范化，
            // 与 Host 头省略端口的写法对齐（http=80、https=443）
            int sourcePort = sourceUri.getPort() != -1
                    ? sourceUri.getPort()
                    : parsePort(null, sourceUri.getScheme());
            // Host 头格式 host[:port]，与来源 host+port 规范化比对（默认端口在 Host 头中同样省略）
            int hostPortIndex = host.indexOf(':');
            String requestHost = hostPortIndex > 0 ? host.substring(0, hostPortIndex) : host;
            String requestPort = hostPortIndex > 0 ? host.substring(hostPortIndex + 1) : null;
            return sourceHost != null && sourceHost.equalsIgnoreCase(requestHost)
                    && sourcePort == parsePort(requestPort, sourceUri.getScheme());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * <p> 解析请求 Host 头中的端口 </p>
     *
     * <p> Host 头未带端口时按协议默认端口处理：http=80、https=443，
     * 与 Origin 中省略默认端口的写法对齐。 </p>
     *
     * @param portStr Host 头中的端口文本（可能为 null）
     * @param scheme  来源协议
     * @return 端口号；无法解析时返回 -1（比对必不相等）
     * @since 1.0.0
     */
    private int parsePort(String portStr, String scheme) {
        if (portStr == null || portStr.isEmpty()) {
            if ("https".equalsIgnoreCase(scheme)) {
                return 443;
            }
            return "http".equalsIgnoreCase(scheme) ? 80 : -1;
        }
        try {
            return Integer.parseInt(portStr);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * <p> 令牌校验 </p>
     *
     * <p> 前端请求头携带的令牌必须与 Session 中登录时生成的令牌一致，
     * 令牌缺失（未登录/伪造请求）或不一致（会话已刷新）均拒绝。 </p>
     *
     * @param request 当前请求
     * @return true=令牌有效；false=缺失或不一致
     * @since 1.0.0
     */
    private boolean checkToken(HttpServletRequest request) {
        String token = request.getHeader(CSRF_TOKEN_HEADER);
        if (token == null || token.trim().isEmpty()) {
            return false;
        }
        HttpSession session = request.getSession(false);
        if (session == null) {
            return false;
        }
        Object sessionToken = session.getAttribute(FleamgmtConstants.SessionConstants.SESSION_CSRF_TOKEN);
        return sessionToken instanceof String && token.trim().equals(sessionToken);
    }

    /**
     * <p> 输出拒绝响应 </p>
     *
     * <p> 保持 HTTP 200 + 业务失败码，与前端 retCode 统一处理逻辑兼容 </p>
     *
     * @param response 当前响应
     * @param message  拒绝消息
     * @return 固定返回 false，中断请求处理
     * @since 1.0.0
     */
    private boolean deny(HttpServletResponse response, String message) throws Exception {
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        PrintWriter writer = response.getWriter();
        writer.write("{\"retCode\":\"" + FleamgmtConstants.ReturnCodeConstants.RETURN_CODE_F
                + "\",\"retMess\":\"" + message + "\"}");
        writer.flush();
        return false;
    }

    @Override
    public void postHandle(HttpServletRequest request, HttpServletResponse response, Object handler, ModelAndView modelAndView) {
        // 无需后置处理
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        // 无需完成处理
    }
}

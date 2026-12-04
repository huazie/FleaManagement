package com.huazie.fleamgmt.web.filter;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * 静态资源分层缓存策略。
 * <p> 页面（HTML）与未带版本号的静态资源统一禁用强缓存，保证发布后浏览器能拿到最新内容；
 * 构建打包时已为 js/css/图片/字体引用追加 {@code v=构建版本号}，这类带版本号的静态资源内容不会变化，
 * 因此启用一年期强缓存（immutable），避免重复校验。
 *
 * @since 1.0.0
 */
public class NoCacheFilter implements Filter {

    /** 带版本号资源的缓存时长（秒），一年 */
    private static final String LONG_CACHE = "public, max-age=31536000, immutable";

    /** 页面与无版本资源：每次都向服务器校验 */
    private static final String NO_CACHE = "no-cache, must-revalidate";

    @Override
    public void init(FilterConfig filterConfig) {
        // 无需初始化
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (response instanceof HttpServletResponse) {
            HttpServletResponse httpResponse = (HttpServletResponse) response;
            if (isVersionedResource((HttpServletRequest) request)) {
                // 构建期已追加版本号，资源路径随版本变化，可长期缓存
                httpResponse.setHeader("Cache-Control", LONG_CACHE);
            } else {
                httpResponse.setHeader("Cache-Control", NO_CACHE);
                httpResponse.setHeader("Pragma", "no-cache");
                httpResponse.setDateHeader("Expires", 0);
            }
        }
        chain.doFilter(request, response);
    }

    /**
     * 是否为带版本号的静态资源请求。
     *
     * @param request HTTP请求
     * @return true：/resources/ 下且查询串包含 v 参数
     */
    private boolean isVersionedResource(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (uri == null || !uri.startsWith(contextPath + "/resources/")) {
            return false;
        }
        String query = request.getQueryString();
        if (query == null) {
            return false;
        }
        for (String param : query.split("&")) {
            if (param.startsWith("v=") && param.length() > 2) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void destroy() {
        // 无需销毁
    }
}

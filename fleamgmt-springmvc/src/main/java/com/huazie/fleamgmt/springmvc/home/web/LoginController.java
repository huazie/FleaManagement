package com.huazie.fleamgmt.springmvc.home.web;

import com.huazie.fleaframework.common.slf4j.FleaLogger;
import com.huazie.fleaframework.common.slf4j.impl.FleaLoggerProxy;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * <p> 登录页路由Controller </p>
 *
 * <p> 不继承 BusinessController（避免类级 /business 前缀），
 * 使登录页 URL 显示为 /login；实际转发到 WEB-INF 下的静态 login.html 副本，
 * 原 login.html 路径以 301 重定向归一 </p>
 *
 * @author huazie
 * @version 1.0.0
 * @since 1.0.0
 */
@Controller
public class LoginController {

    private static final FleaLogger LOGGER = FleaLoggerProxy.getProxyInstance(LoginController.class);

    /**
     * <p> 登录页路由 </p>
     *
     * <p> 转发到 WEB-INF 下的副本而非根路径 login.html：
     * Spring 默认后缀模式匹配会把 /login.html 再次路由到本方法造成 forward 死循环，
     * WEB-INF 下路径无法被 URL 直接访问，从根上避免循环 </p>
     *
     * @return 登录页
     * @since 1.0.0
     */
    @RequestMapping("/login")
    public String login() {
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("Just For jumping to login.html");
        }
        return "WEB-INF/views/login.html";
    }

    /**
     * <p> 旧登录页地址归一 </p>
     *
     * <p> /login 规范化后，旧路径 login.html 以 301 永久重定向归一：
     * 旧收藏夹与历史链接自动跟随规范入口，浏览器会更新收藏地址 </p>
     *
     * @param request  当前请求
     * @param response 当前响应
     * @throws IOException 写响应头异常
     * @since 1.0.0
     */
    @RequestMapping("/login.html")
    public void loginHtml(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_MOVED_PERMANENTLY);
        response.setHeader("Location", request.getContextPath() + "/login");
    }
}

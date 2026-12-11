package com.huazie.fleamgmt.springmvc.common;

import com.huazie.fleaframework.auth.base.function.entity.FleaMenu;
import com.huazie.fleaframework.auth.util.FleaMenuTree;
import com.huazie.fleaframework.common.FleaSessionManager;
import com.huazie.fleaframework.common.IFleaUser;
import com.huazie.fleaframework.common.util.CollectionUtils;
import com.huazie.fleaframework.common.util.ObjectUtils;
import com.huazie.fleaframework.common.util.StringUtils;
import com.huazie.fleamgmt.constant.FleamgmtConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.ModelAndView;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * <p> 接口级操作权限拦截器 </p>
 *
 * <p> 框架过滤器链仅校验登录态，/business 下的业务接口对任意登录用户开放；
 * 本拦截器按外置映射表 authz-mapping.properties 做操作权限校验：
 * 登录用户仅当持有对应接口任一叶子菜单授权时方可调用。
 * method 级映射精确匹配优先（写类接口收紧到对应菜单），未命中回落 action 级
 * （查类接口模块内任一授权即可），两级都无则拒绝（fail-closed）。
 * 页面级权限仍由 PageController 的菜单校验兜底，两者互补。 </p>
 *
 * @author huazie
 * @version 1.0.0
 * @since 1.0.0
 */
public class AuthzInterceptor implements HandlerInterceptor {

    private static final Logger LOGGER = LoggerFactory.getLogger(AuthzInterceptor.class);

    /** 权限映射配置文件（fleamgmt-config 的 flea 配置目录，随 config jar 发布） */
    private static final String MAPPING_RESOURCE = "flea/authz-mapping.properties";

    /** action 级映射配置前缀 */
    private static final String PREFIX_ACTION = "authz.action.";

    /** method 级映射配置前缀 */
    private static final String PREFIX_METHOD = "authz.method.";

    /** 业务接口地址模式：/business/{action}!{method}.flea */
    private static final Pattern BUSINESS_URL_PATTERN = Pattern.compile("^/business/([^/!]+)!([^/]+)\\.flea$");

    /** 拒绝响应消息 */
    private static final String DENY_MESSAGE = "无权访问该功能";

    /** 无需操作权限校验的业务 action（登录/注册/首页自身） */
    private static final Set<String> EXEMPT_ACTIONS = new HashSet<>(Arrays.asList(
            "fleamgmtLogin", "fleamgmtSignUp", "fleamgmtIndex"));

    /** 菜单收藏：find 仅读本人收藏，免校验；isFavorites/collect/cancel 需校验 menuCode 归属 */
    private static final String MENU_FAVORITES_ACTION = "menuFavorites";

    /** action 级映射：action → 允许调用的叶子菜单编码集 */
    private static final Map<String, Set<String>> ACTION_MENUS = new HashMap<>();

    /** method 级映射：action!method → 允许调用的叶子菜单编码集 */
    private static final Map<String, Set<String>> METHOD_MENUS = new HashMap<>();

    static {
        loadMapping();
    }

    /**
     * <p> 加载权限映射配置 </p>
     *
     * <p> 配置缺失或解析失败时抛出异常阻断启动：fail-closed 下所有业务接口会被拒绝，
     * 应用看似存活实则不可用，必须在启动期暴露而非静默运行 </p>
     *
     * @since 1.0.0
     */
    private static void loadMapping() {
        try (InputStream in = AuthzInterceptor.class.getClassLoader().getResourceAsStream(MAPPING_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("权限映射配置缺失：" + MAPPING_RESOURCE);
            }
            Properties props = new Properties();
            props.load(new InputStreamReader(in, StandardCharsets.UTF_8));

            for (String key : props.stringPropertyNames()) {
                Set<String> menuCodes = new HashSet<>();
                for (String code : props.getProperty(key).split(",")) {
                    if (StringUtils.isNotBlank(code)) {
                        menuCodes.add(code.trim());
                    }
                }
                if (menuCodes.isEmpty()) {
                    continue;
                }
                if (key.startsWith(PREFIX_METHOD)) {
                    METHOD_MENUS.put(key.substring(PREFIX_METHOD.length()), menuCodes);
                } else if (key.startsWith(PREFIX_ACTION)) {
                    ACTION_MENUS.put(key.substring(PREFIX_ACTION.length()), menuCodes);
                }
            }

            LOGGER.info("Authz mapping loaded, actions = {}, methods = {}", ACTION_MENUS.size(), METHOD_MENUS.size());
        } catch (Exception e) {
            throw new IllegalStateException("权限映射配置加载失败：" + MAPPING_RESOURCE, e);
        }
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {

        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (StringUtils.isNotBlank(contextPath) && uri.startsWith(contextPath)) {
            uri = uri.substring(contextPath.length());
        }

        Matcher matcher = BUSINESS_URL_PATTERN.matcher(uri);
        // 非业务接口（页面/静态资源等）不做接口级校验
        if (!matcher.matches()) {
            return true;
        }

        String action = matcher.group(1);
        String method = matcher.group(2);
        // 登录、注册、首页自身接口免校验
        if (EXEMPT_ACTIONS.contains(action)) {
            return true;
        }

        // 菜单收藏：查询本人收藏列表免校验；其余操作要求目标菜单在授权范围内
        if (MENU_FAVORITES_ACTION.equals(action)) {
            if ("find".equals(method)) {
                return true;
            }
            return checkMenuFavorites(request, response);
        }

        // method 级精确匹配优先，未命中回落 action 级
        Set<String> requiredMenus = METHOD_MENUS.get(action + "!" + method);
        if (ObjectUtils.isEmpty(requiredMenus)) {
            requiredMenus = ACTION_MENUS.get(action);
        }

        // 未登记的业务接口一律拒绝，防止新增模块漏配权限
        if (ObjectUtils.isEmpty(requiredMenus)) {
            LOGGER.warn("Unregistered business interface denied, uri = {}", uri);
            return deny(response);
        }

        Set<String> ownedMenus = getUserLeafMenuCodes();
        if (ownedMenus == null) {
            // 用户信息缺失（理论上过滤器已拦截）时拒绝
            return deny(response);
        }

        for (String menuCode : requiredMenus) {
            if (ownedMenus.contains(menuCode)) {
                return true;
            }
        }

        LOGGER.warn("Business interface denied, uri = {}, account = {}",
                uri, FleaSessionManager.getAccountId());
        return deny(response);
    }

    /**
     * <p> 菜单收藏操作校验：请求参数 menuCode 必须是当前用户已授权的叶子菜单 </p>
     *
     * @param request  当前请求
     * @param response 当前响应
     * @return true=放行；false=已输出拒绝响应
     * @since 1.0.0
     */
    private boolean checkMenuFavorites(HttpServletRequest request, HttpServletResponse response) throws Exception {
        String menuCode = request.getParameter("menuCode");
        Set<String> ownedMenus = getUserLeafMenuCodes();
        if (StringUtils.isNotBlank(menuCode) && ownedMenus != null && ownedMenus.contains(menuCode)) {
            return true;
        }
        LOGGER.warn("Menu favorites denied, menuCode = {}, account = {}",
                menuCode, FleaSessionManager.getAccountId());
        return deny(response);
    }

    /**
     * <p> 获取当前登录用户已授权的叶子菜单编码集 </p>
     *
     * @return 叶子菜单编码集；用户信息或菜单树缺失时返回 null
     * @since 1.0.0
     */
    private Set<String> getUserLeafMenuCodes() {
        IFleaUser fleaUser = FleaSessionManager.getUserInfo();
        if (ObjectUtils.isEmpty(fleaUser)) {
            return null;
        }
        FleaMenuTree fleaMenuTree = fleaUser.get(FleaMenuTree.MENU_TREE, FleaMenuTree.class);
        if (ObjectUtils.isEmpty(fleaMenuTree)) {
            return null;
        }
        List<FleaMenu> leafMenuList = fleaMenuTree.getAllTreeLeafElement();
        if (CollectionUtils.isEmpty(leafMenuList)) {
            return null;
        }
        Set<String> menuCodes = new HashSet<>();
        for (FleaMenu fleaMenu : leafMenuList) {
            menuCodes.add(fleaMenu.getMenuCode());
        }
        return menuCodes;
    }

    /**
     * <p> 输出拒绝响应 </p>
     *
     * <p> 保持 HTTP 200 + 业务失败码，与前端 retCode 统一处理逻辑兼容 </p>
     *
     * @param response 当前响应
     * @return 固定返回 false，中断请求处理
     * @since 1.0.0
     */
    private boolean deny(HttpServletResponse response) throws Exception {
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        PrintWriter writer = response.getWriter();
        writer.write("{\"retCode\":\"" + FleamgmtConstants.ReturnCodeConstants.RETURN_CODE_F
                + "\",\"retMess\":\"" + DENY_MESSAGE + "\"}");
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

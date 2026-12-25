package com.huazie.fleamgmt.springmvc.login.web;

import com.huazie.fleaframework.auth.base.user.entity.FleaAccount;
import com.huazie.fleaframework.auth.common.pojo.user.login.FleaUserLoginPOJO;
import com.huazie.fleaframework.auth.common.service.interfaces.IFleaUserModuleSV;
import com.huazie.fleaframework.auth.util.FleaAuthAsyncTask;
import com.huazie.fleaframework.auth.util.FleaAuthLogger;
import com.huazie.fleaframework.auth.util.FleaMenuTree;
import com.huazie.fleaframework.auth.common.UserStateEnum;
import com.huazie.fleaframework.common.FleaSessionManager;
import com.huazie.fleaframework.common.IFleaUser;
import com.huazie.fleaframework.common.exceptions.CommonException;
import com.huazie.fleaframework.common.pojo.OutputCommonData;
import com.huazie.fleaframework.common.slf4j.FleaLogger;
import com.huazie.fleaframework.common.slf4j.impl.FleaLoggerProxy;
import com.huazie.fleaframework.core.request.FleaRequestUtil;
import com.huazie.fleaframework.jersey.common.FleaJerseyConfig;
import com.huazie.fleaframework.jersey.common.FleaUserImplObjectFactory;
import com.huazie.fleamgmt.constant.FleamgmtConstants;
import com.huazie.fleamgmt.module.home.pojo.OutputUserInfo;
import com.huazie.fleamgmt.springmvc.base.web.BusinessController;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <p> 登录Controller </p>
 *
 * @author huazie
 * @version 1.0.0
 * @since 1.0.0
 */
@Controller
public class FleamgmtLoginController extends BusinessController {

    private static final FleaLogger LOGGER = FleaLoggerProxy.getProxyInstance(FleamgmtLoginController.class);

    /** 用户Session异步初始化状态标记 */
    private static final String SESSION_INIT_STATE_KEY = "FLEAMGMT_SESSION_INIT_STATE";

    /** 初始化已提交，尚未完成 */
    private static final String SESSION_INIT_STATE_DOING = "0";

    /** 初始化完成 */
    private static final String SESSION_INIT_STATE_DONE = "1";

    /** 初始化失败 */
    private static final String SESSION_INIT_STATE_FAILED = "2";

    /** 初始化开始时间戳 key：供 checkSession 识别卡死的进行中状态 */
    private static final String SESSION_INIT_STARTED_KEY = "FLEAMGMT_SESSION_INIT_STARTED";

    /** 初始化进行中超时阈值（毫秒）：超时视为框架异步任务已失败，自愈为失败状态 */
    private static final long INIT_TIMEOUT_MILLIS = 60 * 1000L;

    private IFleaUserModuleSV fleaUserModuleSV;

    /** 登录失败计数表：key=账号，value=[失败次数, 锁定截止时间戳, 最近失败时间戳]（单机内存实现） */
    private static final ConcurrentHashMap<String, long[]> LOGIN_FAIL_COUNTS = new ConcurrentHashMap<>();

    /** 最大连续失败次数，达到后临时锁定 */
    private static final int MAX_FAIL_COUNT = 5;

    /** 锁定时长（毫秒）：10 分钟 */
    private static final long LOCK_MILLIS = 10 * 60 * 1000L;

    /** 失败计数重置窗口（毫秒）：30 分钟无失败尝试则清零 */
    private static final long RESET_MILLIS = 30 * 60 * 1000L;

    @Resource(name = "fleaUserModuleSV")
    public void setFleaUserModuleSV(IFleaUserModuleSV fleaUserModuleSV) {
        this.fleaUserModuleSV = fleaUserModuleSV;
    }

    @PostMapping("fleamgmtLogin!login.flea")
    @ResponseBody
    public OutputUserInfo login(FleaUserLoginPOJO fleaUserLoginPOJO, HttpServletRequest request, final HttpSession session) throws CommonException {

        OutputUserInfo result = new OutputUserInfo();
        String accountCode = fleaUserLoginPOJO.getAccountCode();
        long now = System.currentTimeMillis();

        // 锁定检查：连续失败达到上限的账号，锁定期内直接拒绝
        long[] failState = accountCode == null ? null : LOGIN_FAIL_COUNTS.get(accountCode);
        if (failState != null && failState[1] > now) {
            long remainMinutes = (failState[1] - now) / (60 * 1000L) + 1;
            result.setRetCode(FleamgmtConstants.ReturnCodeConstants.RETURN_CODE_N);
            result.setRetMess("登录失败次数过多，账号已临时锁定，请约 " + remainMinutes + " 分钟后再试");
            return result;
        }

        FleaAccount fleaAccount;
        try {
            // 用户登录验证
            fleaAccount = fleaUserModuleSV.login(fleaUserLoginPOJO);
        } catch (CommonException e) {
            // 登录失败：累计失败次数，达到上限则锁定
            if (accountCode != null) {
                recordLoginFail(accountCode, now);
                long[] state = LOGIN_FAIL_COUNTS.get(accountCode);
                if (state[1] > now) {
                    result.setRetCode(FleamgmtConstants.ReturnCodeConstants.RETURN_CODE_N);
                    result.setRetMess("登录失败次数过多，账号已锁定 10 分钟，请稍后再试");
                    return result;
                }
                result.setRetCode(FleamgmtConstants.ReturnCodeConstants.RETURN_CODE_N);
                result.setRetMess(e.getMessage() + "（还可尝试 " + (MAX_FAIL_COUNT - (int) state[0]) + " 次）");
                return result;
            }
            throw e;
        }

        // 登录成功：清除该账号的失败计数
        if (accountCode != null) {
            LOGIN_FAIL_COUNTS.remove(accountCode);
        }

        // 账户状态校验：密码正确但非正常状态（待审核/禁用）的账号直接拒绝，
        // 不进入初始化流程（框架初始化只认正常状态账号，放行会导致 Session 初始化卡死）
        Integer accountState = fleaAccount.getAccountState();
        if (accountState == null || accountState != UserStateEnum.IN_USE.getState()) {
            result.setRetCode(FleamgmtConstants.ReturnCodeConstants.RETURN_CODE_N);
            if (accountState != null && accountState == UserStateEnum.IN_AUDITING.getState()) {
                result.setRetMess("亲，您的账号待审核，请等待管理员审核通过后再登录呦");
            } else {
                result.setRetMess("亲，您的账号已被禁用，请联系管理员");
            }
            return result;
        }

        // 标记异步初始化开始，供 checkSession 识别进行中状态
        session.setAttribute(SESSION_INIT_STATE_KEY, SESSION_INIT_STATE_DOING);
        session.setAttribute(SESSION_INIT_STARTED_KEY, System.currentTimeMillis());

        // 异步初始化用户信息（含菜单等耗时数据）
        // 通过 FleaUserImplObjectFactory 回调，在异步任务完成后将用户信息写入 Session
        FleaAuthAsyncTask.asyncInitUserInfo(fleaUserModuleSV, fleaAccount.getAccountId(), FleaJerseyConfig.getSystemAccountId(Long.class),
                null, new FleaUserImplObjectFactory() {
                    @Override
                    public void initObject(IFleaUser fleaUser) {
                        // 异步任务完成后，将用户信息写入 Session
                        initFleaUserSession(session, fleaUser);
                    }
                });

        // 记录登陆日志 (异步)
        FleaAuthLogger.asyncSaveLoginLog(fleaUserModuleSV, fleaAccount.getAccountId(), request);

        // 生成 CSRF 防护令牌：写入 Session 供拦截器比对，同时下发前端持久化携带
        String csrfToken = UUID.randomUUID().toString().replace("-", "");
        session.setAttribute(FleamgmtConstants.SessionConstants.SESSION_CSRF_TOKEN, csrfToken);

        result.setRetCode(FleamgmtConstants.ReturnCodeConstants.RETURN_CODE_Y);
        result.setRetMess("亲，恭喜您登录成功呦");
        result.setToken(csrfToken);

        return result;
    }

    /**
     * <p> 记录一次登录失败 </p>
     *
     * <p> 超过重置窗口的失败计数先归零；累计达到 {@link #MAX_FAIL_COUNT} 时设置锁定截止时间 </p>
     *
     * @param accountCode 账号
     * @param now         当前时间戳
     * @since 1.0.0
     */
    private void recordLoginFail(String accountCode, long now) {
        // 用同步块保证失败计数的读改写原子性
        synchronized (LOGIN_FAIL_COUNTS) {
            long[] old = LOGIN_FAIL_COUNTS.get(accountCode);
            // 重置窗口内的失败延续计数，否则归零重计
            long count = (old != null && old[2] > 0 && now - old[2] <= RESET_MILLIS) ? old[0] : 0;
            count++;
            long lockUntil = count >= MAX_FAIL_COUNT ? now + LOCK_MILLIS : 0L;
            LOGIN_FAIL_COUNTS.put(accountCode, new long[]{count, lockUntil, now});
        }
    }

    /**
     * <p> 检查用户Session是否初始化完成 </p>
     *
     * <p> 解决首次登录时，异步初始化用户信息未完成导致首页无法获取用户数据的问题 </p>
     *
     * @param session HttpSession对象
     * @return 检查结果
     * @since 1.0.0
     */
    @RequestMapping(value = "fleamgmtLogin!checkSession.flea", method = {RequestMethod.GET, RequestMethod.POST})
    @ResponseBody
    public OutputCommonData checkSession(final HttpSession session) {
        OutputCommonData result = new OutputCommonData();

        // 初始化状态：Y 就绪 / N 进行中 / F 失败
        Object state = session.getAttribute(SESSION_INIT_STATE_KEY);

        if (SESSION_INIT_STATE_DONE.equals(state) && session.getAttribute(FleaRequestUtil.getUserSessionKey()) != null) {
            // Session 中已有用户信息，说明异步初始化已完成
            result.setRetCode(FleamgmtConstants.ReturnCodeConstants.RETURN_CODE_Y);
            result.setRetMess("用户Session初始化完成");
        } else if (SESSION_INIT_STATE_FAILED.equals(state)) {
            // 异步初始化失败
            result.setRetCode(FleamgmtConstants.ReturnCodeConstants.RETURN_CODE_F);
            result.setRetMess("用户Session初始化失败，请重新登录");
        } else if (SESSION_INIT_STATE_DOING.equals(state) && initTimeout(session)) {
            // 进行中超时：框架异步任务失败前不会回调，状态永远停在 DOING，这里自愈为失败
            // 并清除框架可能残留的半套用户数据，避免过滤器放行坏 Session
            cleanupInitSession(session);
            result.setRetCode(FleamgmtConstants.ReturnCodeConstants.RETURN_CODE_F);
            result.setRetMess("用户Session初始化失败，请重新登录");
        } else {
            // 尚未完成（状态缺失视为进行中，兼容服务重启等场景）
            result.setRetCode(FleamgmtConstants.ReturnCodeConstants.RETURN_CODE_N);
            result.setRetMess("用户Session初始化中，请稍候...");
        }

        return result;
    }

    /**
     * <p> 初始化是否已超时 </p>
     *
     * @param session HttpSession对象
     * @return true=进行中已超过 {@link #INIT_TIMEOUT_MILLIS}
     * @since 1.0.0
     */
    private boolean initTimeout(HttpSession session) {
        Object started = session.getAttribute(SESSION_INIT_STARTED_KEY);
        // 无开始时间戳（如服务重启后的旧会话）不判定超时，走前端轮询超时兜底
        return started instanceof Long && System.currentTimeMillis() - (Long) started > INIT_TIMEOUT_MILLIS;
    }

    /**
     * <p> 清除初始化相关的 Session 数据 </p>
     *
     * <p> 失败自愈时调用：移除进行中标记、开始时间戳，以及框架异步任务可能已写入的半套用户数据 </p>
     *
     * @param session HttpSession对象
     * @since 1.0.0
     */
    private void cleanupInitSession(HttpSession session) {
        session.setAttribute(SESSION_INIT_STATE_KEY, SESSION_INIT_STATE_FAILED);
        session.removeAttribute(SESSION_INIT_STARTED_KEY);
        session.removeAttribute(FleaRequestUtil.getUserSessionKey());
    }

    /**
     * <p> 初始化用户Session信息 </p>
     *
     * @param session   HttpSession对象
     * @param fleaUser Flea用户信息对象
     * @since 1.0.0
     */
    private void initFleaUserSession(HttpSession session, IFleaUser fleaUser) {
        try {
            // 完整性校验：菜单树缺失或结构损坏（如构建窗口期缓存数据异常导致的坏节点）
            // 都不能写入 Session，否则首页 getUserSession 将持续 NPE
            FleaMenuTree menuTree = fleaUser.get(FleaMenuTree.MENU_TREE, FleaMenuTree.class);
            menuTree.toMapList(false);
        } catch (Exception e) {
            // 校验失败：标记初始化失败，不写入用户数据，前端轮询会收到 F 并引导重新登录
            cleanupInitSession(session);
            if (LOGGER.isErrorEnabled()) {
                LOGGER.error("User data is incomplete or corrupted, init rollback", e);
            }
            return;
        }
        try {
            // 将用户的信息写入到session中,并在跳转到主界面获取这个用户的信息
            // 这是用户的浏览器与web服务器建立的一次会话,会话结束后,该信息也就消失了
            session.setAttribute(FleaRequestUtil.getUserSessionKey(), fleaUser);
            // 标记初始化完成，供 checkSession 判定就绪
            session.setAttribute(SESSION_INIT_STATE_KEY, SESSION_INIT_STATE_DONE);
        } catch (Exception e) {
            // 写入失败时标记初始化失败（Session 已失效等场景下该标记可能写不进去，由前端轮询超时兜底）
            try {
                session.setAttribute(SESSION_INIT_STATE_KEY, SESSION_INIT_STATE_FAILED);
            } catch (Exception ignored) {
                // Session 已失效，无法写入失败标记
            }
            if (LOGGER.isErrorEnabled()) {
                LOGGER.error("Init User Session occurs exception", e);
            }
        }
    }

}

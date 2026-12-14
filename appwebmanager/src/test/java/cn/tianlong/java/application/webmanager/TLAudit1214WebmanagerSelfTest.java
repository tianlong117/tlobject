package cn.tianlong.java.application.webmanager;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.RSAUtils;
import org.apache.commons.codec.digest.DigestUtils;

import javax.servlet.http.HttpServletRequest;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 消息对象分析1214-1 appwebmanager 修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：regist 用 getRequest() 取 IP、changePassword 用登录用户、解密异常不 500、
 * PBKDF2 哈希与旧 md5 兼容迁移、Long 数值强转、error 无 client 不 NPE。
 */
public class TLAudit1214WebmanagerSelfTest {
    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        testPasswordUtils();
        testDecryptAndPasswordFlows();
        testRegistRequestIp();
        testNumericCastAndErrorNullClient();
        testAdminAuthAndNullFixes();
        System.out.println("\n==== TLAudit1214WebmanagerSelfTest: passed=" + passed + ", failed=" + failed + " ====");
        if (failed > 0)
            System.exit(1);
    }

    static class ProbeControl extends managerControl {
        String loginUser = "alice";
        TLMsg memberReply = new TLMsg().setParam("status", "1");
        TLMsg menuReply;
        String lastPutModule;
        TLMsg lastPutMsg;
        String lastCode;
        String lastMsg;
        HttpServletRequest fakeRequest;

        ProbeControl() {
            super("probeControl");
        }

        void setParamsMap(HashMap<String, String> p) {
            this.params = p;
        }

        @Override protected String getUserid() { return loginUser; }

        @Override protected TLMsg putMsgIfMissingOk(String moduleName, TLMsg msg) {
            lastPutModule = moduleName;
            lastPutMsg = msg;
            return memberReply;
        }

        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            if ("menuManagerControl".equals(moduleName))
                return menuReply;
            return new TLMsg().setParam("status", "1");
        }

        @Override protected TLMsg putVar(String message, String dataid) {
            lastCode = message;
            lastMsg = dataid;
            return null;
        }

        @Override protected HttpServletRequest getRequest() {
            return fakeRequest;
        }

        @Override public void putLog(String content, LogLevel level) { }
        @Override public void putLog(String content, LogLevel level, String tag) { }
        @Override public void putLog(Exception e, LogLevel level, String tag) { }
    }

    static HttpServletRequest fakeRequest(final String remoteAddr) {
        return (HttpServletRequest) Proxy.newProxyInstance(
                TLAudit1214WebmanagerSelfTest.class.getClassLoader(),
                new Class[]{HttpServletRequest.class},
                (proxy, method, args) -> {
                    if ("getRemoteAddr".equals(method.getName()))
                        return remoteAddr;
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) return false;
                    if (rt == int.class) return 0;
                    if (rt == long.class) return 0L;
                    return null;
                });
    }

    static String encrypt(String plain, String publicKey) throws Exception {
        RSAPublicKey pub = RSAUtils.getPublicKey(publicKey);
        return RSAUtils.publicEncrypt(plain, pub);
    }

    static Object invokePrivate(Object target, Class<?> cls, String name, Class<?>[] types, Object... args)
            throws Exception {
        Method m = cls.getDeclaredMethod(name, types);
        m.setAccessible(true);
        try {
            return m.invoke(target, args);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception)
                throw (Exception) e.getCause();
            throw new RuntimeException(e.getCause());
        }
    }

    static void testPasswordUtils() {
        String h1 = PasswordUtils.hash("secret123");
        String h2 = PasswordUtils.hash("secret123");
        check("PBKDF2 哈希格式带前缀", h1.startsWith("pbkdf2$"));
        check("随机盐：相同密码两次哈希不同", !h1.equals(h2));
        check("PBKDF2 正确密码校验通过", PasswordUtils.verify("secret123", "alice", h1));
        check("PBKDF2 错误密码校验失败", !PasswordUtils.verify("wrong", "alice", h1));
        check("PBKDF2 哈希不需要升级", !PasswordUtils.needsUpgrade(h1));

        String legacy = DigestUtils.md5Hex("secret123" + "alice");
        check("旧 md5Hex 哈希兼容校验", PasswordUtils.verify("secret123", "alice", legacy));
        check("旧 md5Hex 错误密码失败", !PasswordUtils.verify("bad", "alice", legacy));
        check("旧 md5Hex 标记需要升级", PasswordUtils.needsUpgrade(legacy));
        check("null/畸形哈希校验失败不抛异常",
                !PasswordUtils.verify("x", "u", null)
                        && !PasswordUtils.verify("x", "u", "pbkdf2$bad")
                        && !PasswordUtils.verify("x", "u", "pbkdf2$abc$def$ghi"));
    }

    static void testDecryptAndPasswordFlows() throws Exception {
        Map<String, String> keys = RSAUtils.createKeys(1024);
        HashMap<String, String> params = new HashMap<>();
        params.put("privateKey", keys.get("privateKey"));
        ProbeControl ctrl = new ProbeControl();
        ctrl.setParamsMap(params);

        String enc = encrypt("oldpass", keys.get("publicKey"));
        Object dec = invokePrivate(ctrl, managerControl.class, "decryptPasswd",
                new Class[]{String.class}, enc);
        check("合法密文解密成功", "oldpass".equals(dec));
        Object bad = invokePrivate(ctrl, managerControl.class, "decryptPasswd",
                new Class[]{String.class}, "not-a-valid-cipher-text");
        check("畸形密文返回 null 不抛 RuntimeException", bad == null);
        Object empty = invokePrivate(ctrl, managerControl.class, "decryptPasswd",
                new Class[]{String.class}, (Object) null);
        check("null 密文返回 null", empty == null);

        // changePassword 必须使用登录用户，忽略请求里的 userid
        String encNew = encrypt("newpass", keys.get("publicKey"));
        TLMsg msg = ctrl.createMsg().setAction("changePassword")
                .setParam("encryptedpasswd", enc)
                .setParam("newEncodedpasswd", encNew)
                .setParam("userid", "victim");
        ctrl.memberReply = new TLMsg().setParam("status", "1");
        invokePrivate(ctrl, managerControl.class, "changePassword",
                new Class[]{Object.class, TLMsg.class}, null, msg);
        check("changePassword 发给 memberModule 的 userid 是登录用户",
                ctrl.lastPutMsg != null
                        && "alice".equals(ctrl.lastPutMsg.getParam("userid"))
                        && !"victim".equals(ctrl.lastPutMsg.getParam("userid")));
        check("changePassword 明文密码正确传递",
                "oldpass".equals(ctrl.lastPutMsg.getParam("password"))
                        && "newpass".equals(ctrl.lastPutMsg.getParam("newPassword")));
        check("changePassword 成功返回 0000", "0000".equals(ctrl.lastCode));

        ctrl.memberReply = null;
        invokePrivate(ctrl, managerControl.class, "changePassword",
                new Class[]{Object.class, TLMsg.class}, null, msg);
        check("changePassword 模块无响应返回失败不 NPE", "1003".equals(ctrl.lastCode));

        ctrl.memberReply = new TLMsg().setParam("status", "0");
        invokePrivate(ctrl, managerControl.class, "changePassword",
                new Class[]{Object.class, TLMsg.class}, null, msg);
        check("changePassword status=0 返回密码错误", "1003".equals(ctrl.lastCode)
                && "密码错误".equals(ctrl.lastMsg));

        ctrl.memberReply = new TLMsg().setParam("result", false);
        invokePrivate(ctrl, managerControl.class, "changePassword",
                new Class[]{Object.class, TLMsg.class}, null, msg);
        check("changePassword status 缺失且 RESULT=false 返回失败", "1003".equals(ctrl.lastCode));
    }

    static void testRegistRequestIp() throws Exception {
        Map<String, String> keys = RSAUtils.createKeys(1024);
        HashMap<String, String> params = new HashMap<>();
        params.put("privateKey", keys.get("privateKey"));
        ProbeControl ctrl = new ProbeControl();
        ctrl.setParamsMap(params);
        ctrl.fakeRequest = fakeRequest("10.0.0.9");
        ctrl.memberReply = new TLMsg().setParam("status", "taken");
        String enc = encrypt("regpass", keys.get("publicKey"));
        TLMsg msg = ctrl.createMsg().setAction("regist")
                .setParam("encryptedpasswd", enc)
                .setParam("userid", "bob")
                .setParam("username", "Bob");
        invokePrivate(ctrl, managerControl.class, "regist",
                new Class[]{Object.class, TLMsg.class}, null, msg);
        check("regist 用 getRequest() 取 remoteAddr（不再 CCE）",
                ctrl.lastPutMsg != null
                        && "10.0.0.9".equals(ctrl.lastPutMsg.getParam("registip"))
                        && "bob".equals(ctrl.lastPutMsg.getParam("userid")));
        check("regist 用户名已存在返回 1002", "1002".equals(ctrl.lastCode));

        ctrl.memberReply = null;
        invokePrivate(ctrl, managerControl.class, "regist",
                new Class[]{Object.class, TLMsg.class}, null, msg);
        check("regist memberModule 缺失返回注册失败不关停", "1002".equals(ctrl.lastCode)
                && "注册失败".equals(ctrl.lastMsg));

        ctrl.memberReply = new TLMsg().setParam("status", "taken");
        TLMsg badMsg = ctrl.createMsg().setAction("regist")
                .setParam("encryptedpasswd", "garbage")
                .setParam("userid", "bob").setParam("username", "Bob");
        invokePrivate(ctrl, managerControl.class, "regist",
                new Class[]{Object.class, TLMsg.class}, null, badMsg);
        check("regist 畸形密文返回解密错误不 500", "1001".equals(ctrl.lastCode));
    }

    static void testNumericCastAndErrorNullClient() throws Exception {
        ProbeControl ctrl = new ProbeControl();
        HashMap<String, String> params = new HashMap<>();
        ctrl.setParamsMap(params);
        ArrayList<Map> list = new ArrayList<>();
        HashMap<String, Object> m0 = new HashMap<>();
        m0.put("type", 1L);
        m0.put("id", 0L);
        HashMap<String, Object> m1 = new HashMap<>();
        m1.put("type", 2L);
        m1.put("id", 1L);
        list.add(m0);
        list.add(m1);
        ctrl.menuReply = new TLMsg().setParam("result", list);
        try {
            invokePrivate(ctrl, managerControl.class, "initInfo",
                    new Class[]{Object.class, TLMsg.class}, null,
                    ctrl.createMsg().setAction("initInfo"));
            check("initInfo 对 Long 类型 type 不 CCE", true);
        } catch (Throwable t) {
            check("initInfo 对 Long 类型 type 不 CCE（异常：" + t + "）", false);
        }

        try {
            // error() 在无 client 上下文（getClient()==null）时不应 NPE
            invokePrivate(ctrl, managerControl.class, "error",
                    new Class[]{Object.class, TLMsg.class}, null,
                    ctrl.createMsg().setAction("error").setParam("msg", "noauth"));
            check("error 无 client 上下文不 NPE", true);
        } catch (Throwable t) {
            check("error 无 client 上下文不 NPE（异常：" + t + "）", false);
        }
    }

    // ==================== 1214-2：控制器鉴权与空指针/Long 比较 ====================
    static class FakeRolesTable extends cn.tianlong.tlobject.db.dbdata.BeanTable {
        final Map<String, Map<String, Object>> byKey = new HashMap<>();
        final ArrayList<Map<String, Object>> all = new ArrayList<>();

        FakeRolesTable() {
            super(new cn.tianlong.tlobject.db.TLTable("fakeRolesTable"), "id");
        }

        @Override public Map<String, Object> get(Object primaryKeyValue) {
            return byKey.get(String.valueOf(primaryKeyValue));
        }

        @Override public ArrayList<Map<String, Object>> getAll() {
            return all;
        }

        @Override public ArrayList<Map<String, Object>> getAll(String fieldName, Object value) {
            return all;
        }
    }

    static class ManagersProbe extends managersManagerControl {
        String loginUser = "alice";
        TLMsg managerReply;
        TLMsg rolesReply;

        ManagersProbe() { super("managersProbeTest"); }

        void initParams() { params = new HashMap<>(); }
        void setRoles(FakeRolesTable roles) { this.rolesIndb = roles; }
        void setLoginUser(String u) { loginUser = u; }

        @Override protected String getUserid() { return loginUser; }
        @Override protected String getUserObjName() { return null; }

        @Override protected TLMsg putMsgIfMissingOk(String moduleName, TLMsg msg) {
            if ("getRolesList".equals(msg.getAction()))
                return rolesReply;
            return managerReply;
        }

        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            return managerReply != null ? managerReply : new TLMsg();
        }

        @Override public void putLog(String content, LogLevel level) { }
        @Override public void putLog(String content, LogLevel level, String tag) { }
        @Override public void putLog(Exception e, LogLevel level, String tag) { }
    }

    static class RolesProbe extends rolesManagerControl {
        String loginUser = "alice";
        RolesProbe() { super("rolesProbeTest"); }
        void initParams() { params = new HashMap<>(); }
        void setLoginUser(String u) { loginUser = u; }
        @Override protected String getUserid() { return loginUser; }
        @Override protected String getUserObjName() { return null; }
        @Override public void putLog(String content, LogLevel level) { }
        @Override public void putLog(String content, LogLevel level, String tag) { }
        @Override public void putLog(Exception e, LogLevel level, String tag) { }
    }

    static void testAdminAuthAndNullFixes() throws Exception {
        // 1) 未登录访问各后台控制器入口被拒（纵深防御）
        ManagersProbe noLoginMgr = new ManagersProbe();
        noLoginMgr.initParams();
        noLoginMgr.setLoginUser(null);
        TLMsg r1 = noLoginMgr.checkMsgAction(null, noLoginMgr.createMsg().setAction("managersList"));
        check("未登录 managersManagerControl 被拒",
                r1 != null && !r1.parseBoolean("result", true));

        RolesProbe noLoginRoles = new RolesProbe();
        noLoginRoles.initParams();
        noLoginRoles.setLoginUser(null);
        TLMsg r2 = noLoginRoles.checkMsgAction(null, noLoginRoles.createMsg().setAction("rolesList"));
        check("未登录 rolesManagerControl 被拒",
                r2 != null && !r2.parseBoolean("result", true));

        menuManagerControl noLoginMenu = new menuManagerControl("menuNoLoginProbe") {
            @Override protected String getUserid() { return null; }
            @Override protected String getUserObjName() { return null; }
            @Override public void putLog(String content, LogLevel level) { }
            @Override public void putLog(String content, LogLevel level, String tag) { }
        };
        java.lang.reflect.Field pf = cn.tianlong.tlobject.base.TLBaseModule.class.getDeclaredField("params");
        pf.setAccessible(true);
        pf.set(noLoginMenu, new HashMap<String, String>());
        TLMsg r3 = noLoginMenu.checkMsgAction(null, noLoginMenu.createMsg().setAction("menuList"));
        check("未登录 menuManagerControl 被拒",
                r3 != null && !r3.parseBoolean("result", true));

        // 2) checkUser：登录态 null / 角色不存在不 NPE
        RolesProbe roles = new RolesProbe();
        roles.initParams();
        roles.superUser = "admin";
        FakeRolesTable rolesTable = new FakeRolesTable();
        roles.rolesIndb = rolesTable;
        Method checkUser = rolesManagerControl.class.getDeclaredMethod("checkUser", TLMsg.class);
        checkUser.setAccessible(true);
        roles.setLoginUser(null);
        TLMsg cuMsg = roles.createMsg().setParam("id", "missingRole");
        check("checkUser userid=null 返回 false 不 NPE",
                Boolean.FALSE.equals(checkUser.invoke(roles, cuMsg)));
        roles.setLoginUser("alice");
        check("checkUser 角色不存在返回 false 不 NPE",
                Boolean.FALSE.equals(checkUser.invoke(roles, cuMsg)));
        Map<String, Object> owned = new HashMap<>();
        owned.put("id", 1L);
        owned.put("creator", "alice");
        rolesTable.byKey.put("1", owned);
        check("checkUser 角色归属匹配返回 true",
                Boolean.TRUE.equals(checkUser.invoke(roles, roles.createMsg().setParam("id", "1"))));

        // 3) managersList：无角色用户 roleid=null 不 NPE，role 表 id 为 Long 不 CCE
        ManagersProbe mgr = new ManagersProbe();
        mgr.initParams();
        FakeRolesTable managerRoles = new FakeRolesTable();
        Map<String, Object> roleRow = new HashMap<>();
        roleRow.put("id", 1L);
        roleRow.put("name", "管理员");
        managerRoles.all.add(roleRow);
        mgr.setRoles(managerRoles);
        ArrayList<Map<String, Object>> managers = new ArrayList<>();
        Map<String, Object> noRoleUser = new HashMap<>();
        noRoleUser.put("userid", "bob");
        noRoleUser.put("roleid", null);
        managers.add(noRoleUser);
        Map<String, Object> withRoleUser = new HashMap<>();
        withRoleUser.put("userid", "carol");
        withRoleUser.put("roleid", "1");
        managers.add(withRoleUser);
        mgr.managerReply = new TLMsg().setParam("dbresult", managers).setParam("number", 2L);
        try {
            mgr.checkMsgAction(null, mgr.createMsg().setAction("managersList"));
            check("managersList 无角色用户不 NPE", true);
            check("managersList Long 角色 id 不 CCE 且角色名映射成功",
                    "管理员".equals(String.valueOf(roleRow.get("name")))
                            && "管理员".equals(String.valueOf(withRoleUser.get("roleid"))));
            check("managersList 无角色用户 roleid 为空串",
                    "".equals(String.valueOf(noRoleUser.get("roleid"))));
        } catch (Throwable t) {
            check("managersList 无角色用户不 NPE（异常：" + t + "）", false);
        }

        // 4) getManagerForEdit：Long 角色 id 正确勾选
        ManagersProbe edit = new ManagersProbe();
        edit.initParams();
        FakeRolesTable editRoles = new FakeRolesTable();
        Map<String, Object> editRole = new HashMap<>();
        editRole.put("id", 2L);
        editRole.put("name", "编辑角色");
        editRoles.all.add(editRole);
        edit.setRoles(editRoles);
        Map<String, Object> targetUser = new HashMap<>();
        targetUser.put("userid", "bob");
        targetUser.put("roleid", "2");
        edit.managerReply = new TLMsg().setParam("dbresult", targetUser);
        edit.rolesReply = new TLMsg().setParam("result", editRoles.all);
        try {
            edit.checkMsgAction(null, edit.createMsg().setAction("getManagerForEdit")
                    .setParam("userid", "bob"));
            check("getManagerForEdit Long 角色 id 被勾选",
                    "true".equals(String.valueOf(editRole.get("LAY_CHECKED"))));
        } catch (Throwable t) {
            check("getManagerForEdit Long 角色 id 被勾选（异常：" + t + "）", false);
        }
    }

    static void check(String desc, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("[PASS] " + desc);
        } else {
            failed++;
            System.out.println("[FAIL] " + desc);
        }
    }
}

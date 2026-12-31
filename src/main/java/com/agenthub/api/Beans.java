package com.agenthub.api;

import com.agenthub.authz.ApprovalService;
import com.agenthub.authz.Secrets;
import com.agenthub.artifact.PatchRepair;
import com.agenthub.cfg.Config;
import com.agenthub.orchest.ModelCatalog;
import com.agenthub.orchest.SessionService;
import com.agenthub.orchest.TaskService;
import com.agenthub.notify.Notifier;
import com.agenthub.router.Router;
import com.agenthub.store.Db;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.file.Files;
import java.nio.file.Path;

/** 手工装配全部组件（不依赖组件扫描的顺序魔法）。 */
@Configuration
public class Beans {

    /** 运行根：见 {@link com.agenthub.cfg.Home}（与源码工程 agenthub/ 分开，不靠 CWD 猜）。 */
    public static Path root() { return com.agenthub.cfg.Home.resolve(); }

    @Bean Config config() throws Exception {
        Config cfg = Config.load(root());
        cfg.ensureDirs();
        org.slf4j.LoggerFactory.getLogger(Beans.class).info(
            "AgentHub 启动根目录={} 数据={} 日志={} 档案={} 网关={} model={} 并发={} 审批超时={}s verbose={} 赛马汇总={}",
            cfg.root, cfg.dataDir, cfg.logDir, cfg.archiveDir, cfg.gatewayBaseUrl, cfg.gatewayModel,
            cfg.maxRunning, cfg.approvalTimeoutSec, cfg.verbose, cfg.fanoutSummary);
        // ACP 的三档超时单独一行：这曾经是写死的 480 秒整轮墙，出帧再勤也会被掐，
        // 而「谁把它改了」这种事必须开机就能看见，不能让人去猜配置文件现在的实际生效值。
        org.slf4j.LoggerFactory.getLogger(Beans.class).info(
            "ACP 超时口径：握手={}s 静默={}s（连续不出声才判卡死） 运行上限={}（{}）",
            cfg.acpHandshakeTimeoutSec, cfg.acpIdleTimeoutSec,
            cfg.acpMaxRuntimeSec <= 0 ? "不限" : cfg.acpMaxRuntimeSec + "s",
            cfg.acpMaxRuntimeSec <= 0 ? "acp.max-runtime-seconds=0" : "到点收口并保住部分产出");
        return cfg;
    }

    @Bean Db db(Config cfg) throws Exception {
        return new Db(cfg.dataDir.resolve("agenthub.db"));
    }

    @Bean Secrets secrets() { return new Secrets(); }

    /** 桌面通知（W4）：通道判定一次说清，界面通过 /api/notify/status 查同一个对象。 */
    @Bean Notifier notifier(Config cfg) {
        Notifier n = new Notifier(cfg);
        org.slf4j.LoggerFactory.getLogger(Beans.class).info(
            "桌面通知：通道={} 开关={} 任务终态={} 审批={} 提前提醒={}s（审批超时 {}s）",
            n.channel(), cfg.notifyEnabled, cfg.notifyOnFinish, cfg.notifyOnApproval,
            cfg.notifyApprovalLeadSec, cfg.approvalTimeoutSec);
        return n;
    }

    @Bean ApprovalService approvals(Db db, Config cfg, Notifier n) { return new ApprovalService(db, cfg, n); }

    @Bean Router router(Config cfg) { return new Router(cfg); }

    /**
     * 连接器宿主（第七批）：平台托管 MCP 连接器进程，统一桥从这里取工具清单。
     * initMethod 预热所有启用连接器（后台虚拟线程，不拖启动）；destroy 收整棵进程树。
     */
    @Bean(initMethod = "warmAsync", destroyMethod = "stopAll")
    com.agenthub.cfg.ConnectorHub connectorHub(Config cfg) { return new com.agenthub.cfg.ConnectorHub(cfg); }

    @Bean TaskService taskService(Config cfg, Db db, Router r, ApprovalService a, Secrets s, Notifier n,
                                  com.agenthub.cfg.ConnectorHub hub) {
        return new TaskService(cfg, db, r, a, s, n, hub);
    }

    /** 连带删除磁盘档案（预演＋围栏）：TaskService 管单条任务，这里管「一批任务加它们的档案」。 */
    @Bean com.agenthub.orchest.Purge purge(Config cfg, Db db, TaskService t) { return new com.agenthub.orchest.Purge(cfg, db, t); }

    /**
     * 模型候选（网关实时 + 各家 CLI／ACP 的现场读取）。
     * initMethod 里的 start() 会先读 runtime/data/model-cache.json（界面首屏立刻有名单），
     * 再起后台串行预取线程；destroyMethod 收掉定时器。
     */
    @Bean(initMethod = "start", destroyMethod = "stop")
    ModelCatalog modelCatalog(Config cfg) { return new ModelCatalog(cfg); }

    /**
     * 集成中心的数据源：打进 jar 的静态目录（catalog/integrations.yaml）+ 可选的 config/integrations.yaml 覆盖层。
     * 启动时读一次即可——它是名单，不是状态；本机装没装是每个请求现场探的。
     */
    @Bean com.agenthub.cfg.Integrations integrations(Config cfg) {
        com.agenthub.cfg.Integrations it = com.agenthub.cfg.Integrations.load(cfg.root);
        org.slf4j.LoggerFactory.getLogger(Beans.class).info(
            "集成目录：{} 条（核对日期 {}，来源 {}）", it.entries().size(), it.catalogVersion(), it.source());
        return it;
    }

    /**
     * 查更新（Z3）：按名单里登记过 update.pkg 的那几家，定时向更新源问一次 latest 版本号。
     * 只问版本号、不下载不执行（平台红线），所以这个 bean 唯一的对外动作是一个 GET；
     * 关了就一个请求都不发（update-check.enabled=false）。
     * initMethod 里的 15 秒延迟是为了不跟启动阶段抢时间，首轮跑完后按 interval 循环。
     */
    @Bean(initMethod = "start", destroyMethod = "stop")
    com.agenthub.cfg.UpdateCheck updateCheck(Config cfg, com.agenthub.cfg.Integrations integrations) {
        com.agenthub.cfg.UpdateCheck uc = new com.agenthub.cfg.UpdateCheck(cfg, integrations);
        org.slf4j.LoggerFactory.getLogger(Beans.class).info(
            "查更新：开关={} 间隔={} 分钟 单次超时={}s 更新源={}（留空＝跟着 ~/.npmrc 走）",
            cfg.updateCheckEnabled, cfg.updateCheckIntervalMin, cfg.updateCheckTimeoutSec,
            cfg.updateCheckRegistry.isEmpty() ? "自动" : cfg.updateCheckRegistry);
        return uc;
    }

    /**
     * 会话与记忆。TaskService 与 SessionService 互相需要对方（任务收尾要写回会话，
     * 会话提问要下发任务），所以在装配方法里当场把手风琴接上，不做构造期注入。
     */
    @Bean SessionService sessionService(Config cfg, Db db, TaskService t) {
        SessionService s = new SessionService(cfg, db);
        s.setTaskService(t);
        t.setSessionService(s);
        return s;
    }

    /** 会话上的「方案 → 实现」偏好：自己的小表，走短事务通道（第九十七批）；控制器改、会话下发读，同一个对象。 */
    @Bean com.agenthub.orchest.ChainPrefs chainPrefs(com.agenthub.sq.SqJdbc jdbc, SessionService s) throws Exception {
        com.agenthub.orchest.ChainPrefs prefs = new com.agenthub.orchest.ChainPrefs(jdbc);
        s.setChainPrefs(prefs);
        return prefs;
    }

    // ---------------------------------------------------------------- 需求台（独立菜单，表名 req_*）

    /**
     * 需求台复用平台库短事务通道（SqJdbc），不跟任务落盘抢同一条连接；
     * 调研/查证照旧走会话与任务管线，initMethod 里的 reconcile 只补「服务重启时任务已经跑完」那一段。
     */
    @Bean com.agenthub.req.ReqDao reqDao(com.agenthub.sq.SqJdbc jdbc) throws Exception {
        com.agenthub.req.ReqDao dao = new com.agenthub.req.ReqDao(jdbc);
        dao.ensureSchema();
        return dao;
    }

    @Bean(initMethod = "reconcile")
    com.agenthub.req.ReqService reqService(Config cfg, com.agenthub.req.ReqDao dao, Db db,
                                           SessionService sessions, TaskService t) {
        com.agenthub.req.ReqService s = new com.agenthub.req.ReqService(cfg, dao, db, sessions);
        t.setRequirementHook(s::onTaskDone);
        return s;
    }

    /**
     * HTTP 边界（docs/10 §6.1-S1/S5）：Host 与 Origin 只认本机回环，其余一律 403。
     * 打在 Filter 层而不是每个端点里，是因为「哪个端点算写」这件事以后一定会变，而「这条闸该盖住全部」不会变——
     * 漏掉一个端点就是漏掉全部。注册成最高优先级，早于任何业务处理。
     * <p>{@code /proxy/*} 是第三十八批新加的 {@link CodexTransit} 那条转发口，一开始没列进来：
     * 它不在 {@code /api} 命名空间下，等于绕开这道闸多开了一扇门。它自己不带凭证、又能把请求转成
     * 真打网关的一发调用，正属于「任意网页进不来」这条判据要罩住的范围，所以按前缀收进覆盖面。
     */
    @Bean com.agenthub.authz.LanAuth lanAuth(Config cfg) { return new com.agenthub.authz.LanAuth(cfg); }

    @Bean HttpBoundary httpBoundary(Config cfg, com.agenthub.authz.LanAuth lanAuth) { return new HttpBoundary(cfg, lanAuth); }

    @Bean org.springframework.boot.web.servlet.FilterRegistrationBean<HttpBoundary> httpBoundaryFilter(HttpBoundary b) {
        org.springframework.boot.web.servlet.FilterRegistrationBean<HttpBoundary> reg =
            new org.springframework.boot.web.servlet.FilterRegistrationBean<>(b);
        // 平台模式（第六十三批补）：统一平台把 AgentHub 全部控制器挂在 /hub 前缀下
        // （见 unifiedplatform 的 PlatformWebConfig#addPathPrefix），若只注册 /api/* 这几个，
        // /hub/api/* 就整片绕过这道闸——无令牌、任意 Host 都能读文件、起任务、git push。
        // 实测：Host=evil.example.com 无令牌打 /hub/api/fs/list 在修前是 200。
        // 注意：不能写粗粒度 "/hub/*"——/hub/web/ 下的静态资源（index.html/app.js/style.css）
        // 是首次访问、还没有 cookie 时就要能加载的，拦了它们页面渲染不出来、令牌也无处写入。
        // 所以精确到：入口 /hub、全部业务路径（api/proxy/manual/screenshots）、以及它们带 /hub 前缀的样子。
        reg.addUrlPatterns("/api/*", "/proxy/*", "/manual", "/screenshots/*",
            "/hub", "/hub/", "/hub/api/*", "/hub/proxy/*", "/hub/manual", "/hub/screenshots/*");
        reg.setOrder(org.springframework.core.Ordered.HIGHEST_PRECEDENCE);
        reg.setName("httpBoundary");
        return reg;
    }

    /**
     * 高危写操作二次确认 ＋ 审计留痕（删文件 / 提交推送 / 撤授权 / 删任务会话工作区等）：
     * 必须带 X-AH-Confirm 头才放行，每次放行或拦截都追加写 runtime/data/audit.log。
     * 排在 HTTP 边界之后：先判来源是不是自己人，再判这一发有没有用户明确确认。
     */
    @Bean HighRiskAudit highRiskAudit(Config cfg) { return new HighRiskAudit(cfg); }

    @Bean org.springframework.boot.web.servlet.FilterRegistrationBean<HighRiskAudit> highRiskAuditFilter(HighRiskAudit a) {
        org.springframework.boot.web.servlet.FilterRegistrationBean<HighRiskAudit> reg =
            new org.springframework.boot.web.servlet.FilterRegistrationBean<>(a);
        reg.addUrlPatterns("/api/*", "/hub/api/*");
        reg.setOrder(org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 10);
        reg.setName("highRiskAudit");
        return reg;
    }

    /**
     * 监听地址由代码兜底（S6）：以前「只绑 127.0.0.1」只写在 config/application.yaml 的一句注释里，
     * 那行漏写或者被改成 0.0.0.0，72 个无认证端点就摊到局域网上了——配置文件是可被手改的，代码判断不是。
     * 只有 net.allow-non-loopback=true 且 server.address 明确配成非回环地址时才尊重该地址；其余情况一律强制
     * 127.0.0.1。network.lan-access 只控制令牌校验，不能单独把监听范围放开。
     */
    @Bean org.springframework.boot.web.server.WebServerFactoryCustomizer<
        org.springframework.boot.web.servlet.server.ConfigurableServletWebServerFactory> loopbackFirst(
        Config cfg, org.springframework.core.env.Environment env) {
        return factory -> {
            String configured = env.getProperty("server.address", "");
            java.net.InetAddress addr;
            try { addr = configured.isBlank() ? null : java.net.InetAddress.getByName(configured); }
            catch (Exception e) { addr = null; }
            if (addr != null && !addr.isLoopbackAddress() && cfg.allowNonLoopback) {
                org.slf4j.LoggerFactory.getLogger(Beans.class).warn(
                    "监听地址：net.allow-non-loopback=true 且 server.address={}，尊重显式配置；"
                        + "此时服务对局域网可达，请确认 net.allowed-hosts 与 network.lan-access 的访问策略", configured);
                return;
            }
            try {
                factory.setAddress(java.net.InetAddress.getByName("127.0.0.1"));
            } catch (Exception e) {
                throw new IllegalStateException("回环地址 127.0.0.1 都解析不出来，这台机器不对劲", e);
            }
            if (configured.isBlank()) {
                org.slf4j.LoggerFactory.getLogger(Beans.class).info(
                    "监听地址：config/application.yaml 没写 server.address，代码按 127.0.0.1 钉死（只绑本机回环）");
            } else if (addr == null) {
                org.slf4j.LoggerFactory.getLogger(Beans.class).warn(
                    "监听地址：server.address={} 无法解析，本次强制只绑 127.0.0.1", configured);
            } else if (!addr.isLoopbackAddress()) {
                org.slf4j.LoggerFactory.getLogger(Beans.class).warn(
                    "监听地址：配置里写的是 {}，但 net.allow-non-loopback=false，本次仍强制只绑 127.0.0.1。"
                        + "确实要对外提供服务，两条一起改：server.address 与 agenthub.yaml 的 net.allow-non-loopback",
                    configured);
            } else {
                org.slf4j.LoggerFactory.getLogger(Beans.class).info(
                    "监听地址：配置为回环地址 {}，按安全默认绑定 127.0.0.1", configured);
            }
            if (cfg.lanAccess) {
                org.slf4j.LoggerFactory.getLogger(Beans.class).warn(
                    "network.lan-access=true 不会自行改变监听地址；手机/局域网访问还必须显式设置非回环 "
                        + "server.address 与 net.allow-non-loopback=true，本次仍只监听 127.0.0.1");
            }
        };
    }

    @Bean WebMvcConfigurer web(Config cfg) {
        return new WebMvcConfigurer() {
            /** 只挂 classpath 下的 web/ 到 {前缀}/web/**：API 与 SSE 那些路径不走这一条，别顺手在这里加 handler。
             *  平台模式（path-prefix=/hub）下前缀由配置注入；独立运行时为空，路径与原来一致。
             *  缓存期设 0 的理由见下面那段行内注释——它是「换了 jar 界面却还跑旧前端」唯一的那道防线，
             *  去掉不会报错，只会让下一次改动看起来没生效。 */
            @Override
            public void addResourceHandlers(ResourceHandlerRegistry reg) {
                // 前端三件套打进 jar，但响应里原来没有任何缓存头：浏览器按 Last-Modified 做启发式缓存，
                // 于是重装新 jar 后界面照旧跑旧 app.js/style.css，"改了却没生效"（实测 U23 就是这么被坑的）。
                // max-age=0 让每次加载都回源校验：文件没变服务端回 304，变了立刻拿新的。
                reg.addResourceHandler(cfg.pathPrefix + "/web/**")
                   .addResourceLocations("classpath:/web/")
                   .setCachePeriod(0);
            }
        };
    }

    /**
     * 老 patch 的路径回位（一次性、幂等）：修解码之前存下来的 patch，头部路径行里是 irreversible 的 U+FFFD，
     * 改动清单显示成乱码、全文对比直接取不到改前正文。启动后在后台扫一遍 {@code patches/*.diff}，
     * 按没坏的文件名回工作目录定位真名（唯一命中才换，见 {@link PatchRepair}），原件先备份到 {@code patches/pre-repair/}。
     * 正文一行都不动：重取一次 diff 拿到的是今天的基线，那等于篡改当时那一轮。
     */
    @Bean ApplicationListener<ApplicationReadyEvent> repairOldPatches(Config cfg, Db db) {
        return ev -> {
            Thread t = new Thread(() -> {
                try {
                    var r = new PatchRepair(cfg.patchDir, id -> {
                        var tk = db.getTask(id);
                        return tk == null ? null : tk.workdir;
                    }).run();
                    if (r.repaired() > 0 || !r.skipped().isEmpty())
                        org.slf4j.LoggerFactory.getLogger(Beans.class).info(
                            "历史 patch 体检：扫了 {} 份，回位路径 {} 条（改过 {} 份，原件备份在 {}）{}",
                            r.scanned(), r.repaired(), r.touched(), cfg.patchDir.resolve(PatchRepair.BACKUP),
                            r.skipped().isEmpty() ? "" : "；放弃 " + r.skipped().size() + " 条："
                                + String.join(" / ", r.skipped().subList(0, Math.min(5, r.skipped().size()))));
                } catch (Exception e) {
                    org.slf4j.LoggerFactory.getLogger(Beans.class).warn("历史 patch 回位没跑成：{}", e.toString());
                }
            }, "patch-repair");
            t.setDaemon(true);
            t.start();
        };
    }

    @Bean ApplicationListener<ApplicationReadyEvent> openBrowser(Config cfg) {
        return ev -> {
            if (!cfg.openBrowser) return;
            try {
                new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler",
                    cfg.publicBaseUrl + "/").start();
            } catch (Exception ignore) { }
        };
    }

    // ---------------------------------------------------------------- SQL 台（独立菜单，表名 sq_*）

    /**
     * SQL 台自己的平台库通道：与 {@link Db} 同库不同连接（短事务，不和任务落盘抢锁）。
     * 建表与外部 JDBC 驱动装载都在这里做一次：驱动放在 runtime/data/drivers/*.jar，重启即生效。
     */
    @Bean com.agenthub.sq.SqJdbc sqJdbc(Config cfg) throws Exception {
        com.agenthub.sq.DriverLoader.load(cfg.dataDir);
        com.agenthub.sq.SqJdbc j = new com.agenthub.sq.SqJdbc(cfg.dataDir.resolve("agenthub.db"));
        j.ensureSchema();
        return j;
    }

    @Bean com.agenthub.sq.CryptoService sqCrypto(Config cfg) {
        return new com.agenthub.sq.CryptoService(cfg.dataDir);
    }

    @Bean com.agenthub.sq.SqlConsoleService sqlConsole(Config cfg) {
        return new com.agenthub.sq.SqlConsoleService(cfg.dataDir);
    }

    @Bean com.agenthub.sq.DbExecutorService dbExecutor(com.agenthub.sq.CryptoService crypto,
                                                       com.agenthub.sq.SqJdbc jdbc,
                                                       com.agenthub.sq.SqlConsoleService console) {
        return new com.agenthub.sq.DbExecutorService(crypto, jdbc, console);
    }

    @Bean com.agenthub.sq.SourceLocatorService sourceLocator(com.agenthub.sq.CryptoService crypto,
                                                             com.agenthub.sq.SqJdbc jdbc) {
        return new com.agenthub.sq.SourceLocatorService(crypto, jdbc);
    }

    /** 调试服务：单步（Oracle／达梦 DBMS_DEBUG）＋六库跟踪执行，与执行器共用同一张出参类型表。 */
    @Bean com.agenthub.sq.DbDebugService dbDebug(com.agenthub.sq.CryptoService crypto,
                                                 com.agenthub.sq.SqJdbc jdbc) {
        return new com.agenthub.sq.DbDebugService(jdbc, crypto);
    }

    // ---------------------------------------------------------------- Redis 操作台（独立菜单，表名 redis_*）

    /**
     * Redis 连接登记：和 SQL 台共用同一条平台库通道（{@link com.agenthub.sq.SqJdbc}），
     * 口令沿用同一个 AES-GCM 保险库（{@code sqCrypto}）——不为新模块再造一套密钥。
     */
    @Bean com.agenthub.redis.RedisDao redisDao(com.agenthub.sq.SqJdbc jdbc) throws Exception {
        com.agenthub.redis.RedisDao dao = new com.agenthub.redis.RedisDao(jdbc);
        dao.ensureSchema();
        return dao;
    }

    @Bean com.agenthub.redis.RedisService redisService(com.agenthub.redis.RedisDao dao,
                                                       com.agenthub.sq.CryptoService crypto) {
        return new com.agenthub.redis.RedisService(dao, crypto);
    }

    // ---------------------------------------------------------------- SSH 终端（独立菜单，表名 ssh_*）

    /**
     * SSH 连接登记：同样复用平台库短事务通道与 SQL 台的 AES-GCM 保险库——
     * 口令、私钥、私钥口令都走 {@code sqCrypto}，不另起密钥。
     */
    @Bean com.agenthub.ssh.SshDao sshDao(com.agenthub.sq.SqJdbc jdbc) throws Exception {
        com.agenthub.ssh.SshDao dao = new com.agenthub.ssh.SshDao(jdbc);
        dao.ensureSchema();
        return dao;
    }

    @Bean com.agenthub.ssh.SshService sshService(com.agenthub.ssh.SshDao dao,
                                                 com.agenthub.sq.CryptoService crypto) {
        return new com.agenthub.ssh.SshService(dao, crypto);
    }
}

package com.agenthub.cli;

import com.agenthub.adapter.AgentAdapter;
import com.agenthub.authz.ApprovalService;
import com.agenthub.authz.Secrets;
import com.agenthub.cfg.Config;
import com.agenthub.cfg.Home;
import com.agenthub.core.Errors;
import com.agenthub.core.Models.AgentEvent;
import com.agenthub.core.Models.Task;
import com.agenthub.orchest.TaskService;
import com.agenthub.router.Router;
import com.agenthub.store.Db;

import java.io.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

/** 无 Spring 的轻量命令：run（本地直跑+控制台流式） / status / doctor。 */
public final class CliRunner {

    /**
     * 非 serve 分支的分发口。调用方（AgentHubApp.main）只在 args 非空且 args[0] 不是 "serve" 时才走进来，
     * 所以这里可以直接读 args[0]，不必再判长度；"serve" 故意不归这儿管，它走 Spring Boot。
     * 认不出的子命令把用法打在 stdout 并回 2——deploy\bin\doctor.bat 会把 jar 的退出码原样接走，
     * 这里回几就是脚本回几。
     */
    public static int dispatch(String[] args) throws Exception {
        String cmd = args[0];
        return switch (cmd) {
            case "run" -> run(Arrays.copyOfRange(args, 1, args.length));
            case "status" -> status(Arrays.copyOfRange(args, 1, args.length));
            case "doctor" -> doctor(Arrays.copyOfRange(args, 1, args.length));
            default -> { System.out.println("用法: java -jar agenthub.jar [serve|run|status|doctor]"); yield 2; }
        };
    }

    /**
     * 在终端里直跑一条任务并把时间线打出来——它不开 HTTP、不经过接口，
     * 但走的是和界面同一条 {@link TaskService} 链路（同一套路由、同一套档案、同一套交付物口径），
     * 所以这里看到的终态与 patch 就是网页上会看到的那一份。
     * 读事件靠游标：每轮取 eventsAfter 的一批（100 条）并把游标推进到最后一条的 seq，
     * 400 毫秒一轮，同一条事件不会被重印，也不会漏掉跑动中新长出来的那些。
     * 审批请求就在这一轮里读 stdin 处置：回车或 r＝拒绝，把 optionId 打进去＝按它答；
     * 没有交互终端（管道里跑、stdin 读不动）就跳过这一条，交给审批自己的超时去收口，绝不在这儿死等。
     * 退出码只有两个口径：0＝succeeded，1＝其它任何终态（失败和取消都算 1）——
     * 脚本里能分清「跑完了」和「跑成功了」，但分不清是哪一种，要看打印出来的那行终态。
     */
    private static int run(String[] args) throws Exception {
        Map<String, String> opt = parseOpts(args);
        String prompt = args.length > 0 && !args[0].startsWith("-") ? args[0] : opt.getOrDefault("prompt", "");
        if (prompt.isEmpty()) { System.out.println("用法: run \"<指令>\" [--agent id] [--model 模型名] [--dir 路径] [--budget-zero] [--fanout] [--allow-write] [--no-brief] [--image 图片文件]（--image 可重复）"); return 2; }

        Path root = Home.resolve();
        Config cfg = Config.load(root);
        cfg.ensureDirs();
        Db db = new Db(cfg.dataDir.resolve("agenthub.db"));
        com.agenthub.notify.Notifier notifier = new com.agenthub.notify.Notifier(cfg);
        ApprovalService approvals = new ApprovalService(db, cfg, notifier);
        TaskService svc = new TaskService(cfg, db, new Router(cfg), approvals, new Secrets(), notifier);

        // --image 收的是**本地文件路径**（终端里贴图不方便，指一个截图文件更顺手）。
        // 读不进／类型不认识都在这里当场退出，不留一条永远不到终态的任务：
        // 走的是和界面同一条 createAndStart，闸门判不过也会在这儿抛出来，两种失败都该看见同一句话。
        List<AgentAdapter.Image> imgs;
        try {
            imgs = imagesFromFiles(cfg, args);
        } catch (Exception e) {
            System.out.println("[agenthub] 带图没能收进来：" + e.getMessage());
            return 1;
        }

        Task t = svc.createAndStart(new TaskService.NewTask(prompt, opt.get("agent"), opt.get("dir"),
            opt.containsKey("budget-zero"), opt.containsKey("fanout"), null,
            opt.containsKey("allow-write"), opt.get("model"), null, null, false, null,
            opt.containsKey("no-brief") ? Boolean.FALSE : null, imgs));
        System.out.println("[agenthub] 任务 " + t.id + " → " + t.agentId
            + "（写权限=" + (opt.containsKey("allow-write") ? "已放开" : "只读")
            + "，项目说明=" + (opt.containsKey("no-brief") ? "本条点名不注入" : "跟随配置 project-brief.enabled")
            + (imgs.isEmpty() ? "" : "，带图 " + imgs.size() + " 张")
            + "，档案 " + cfg.taskArchive(t.id) + "）");

        long cursor = 0;
        Scanner in = new Scanner(System.in);
        Thread approvalLoop = Thread.ofVirtual().start(() -> { });
        while (true) {
            for (AgentEvent e : db.eventsAfter(t.id, cursor, 100)) {
                cursor = e.seq();
                print(e);
            }
            for (String[] a : db.pendingApprovals()) {
                System.out.println("\n[审批请求 " + a[0] + "] " + a[2] + "\n  选项: " + a[3]);
                String sel = null;
                try {
                    System.out.print("  输入 optionId（直接回车或 r=拒绝）: ");
                    String in2 = in.nextLine().trim();
                    sel = in2.isEmpty() || in2.equals("r") ? null : in2;
                } catch (Exception noTty) {
                    System.out.println("  （无交互终端，等待超时自动拒绝）");
                    continue;
                }
                approvals.decide(a[0], sel);
            }
            Task now = db.getTask(t.id);
            if (now != null && now.state.terminal()) {
                System.out.println("\n[agenthub] 终态: " + now.state + (now.error != null ? " | " + now.error : "")
                    + (now.patchFile != null ? " | patch: " + now.patchFile : ""));
                approvalLoop.interrupt();
                return now.state.name().equals("succeeded") ? 0 : 1;
            }
            Thread.sleep(400);
        }
    }

    /** 一种事件一个符号，只为终端读得顺（│ 正文 / ◇ 思考 / ⚙ 工具 / ≡ 汇总 / ± 变更…），内容取舍一概不管。
     *  没列进 switch 的类型（worktree、chain、partial_result、project_brief 等）静默不打——
     *  终端只挑要人立刻看见的那几种，库里那些行一条不少。
     *  error 那一档两个来源要分清：打出来的分类码取自 data 里的 kind（没 data 就读成 unknown），
     *  而那句建议是拿事件正文再 classify 一次得来的——正文才是依据，码只是上一轮落下来的标签。 */
    private static void print(AgentEvent e) {
        switch (e.type()) {
            case "message" -> System.out.println("│ " + (e.text() == null ? "" : e.text().replace("\n", "\n│ ")));
            case "thought" -> System.out.println("◇ 思考: " + trim(e.text()));
            case "tool_call" -> System.out.println("⚙ 工具: " + trim(e.text() == null ? e.data() : e.text()));
            case "status" -> System.out.println("· " + trim(e.text()));
            case "usage" -> System.out.println("· 用量: " + trim(e.data()));
            case "summary" -> System.out.println("≡ 赛马汇总:\n" + trim(e.text()));
            case "changed_files" -> System.out.println("± 变更文件: " + trim(e.text()));
            case "fs_write_denied" -> System.out.println("⛔ 写文件被拦（未勾选 --allow-write）: " + trim(e.text()));
            case "error" -> {
                System.out.println("✗ " + trim(e.text()));
                String kind = e.data() == null ? "unknown" : trimField(e.data(), "kind");
                System.out.println("  分类: " + kind + " — " + Errors.classify(e.text()).advice());
            }
            case "artifact" -> System.out.println("交付物 patch: " + trim(e.text()));
            default -> { }
        }
    }

    /** 从事件的 data JSON 里取一个字段当标签用。读不动（不是 JSON、没这个键、data 为 null）一律回 "unknown"，
     *  绝不往外抛——一行终端输出不该因为一条畸形 JSON 就把整轮打印打断。
     *  这里不做「没这个键」和「键值是 null」的分别，终端只是标注，落库的口径不靠它。 */
    private static String trimField(String json, String field) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(json).path(field).asText("unknown");
        } catch (Exception e) { return "unknown"; }
    }

    /** 终端一行的排版：连续空白（含换行）折成一个空格，超过 220 字截断加省略号。
     *  null 回空串而不是 "null"——那一行的前缀符号（· ◇ ⚙）照样要打出来，缺的只是内容。
     *  这里只负责排版：全文一直在那条事件行里，别把它当「内容没了」的证据。 */
    private static String trim(String s) {
        if (s == null) return "";
        s = s.replaceAll("\\s+", " ");
        return s.length() > 220 ? s.substring(0, 220) + "…" : s;
    }

    /**
     * 回答「本机有没有 agenthub 服务在应答」这一个问题（args 一概不看）：地址按 config 的 publicBaseUrl
     * （独立运行＝http://127.0.0.1:8321，平台模式＝http://127.0.0.1:8317/hub；配置读不动就用 8321），
     * 打 GET {base}/api/overview 的状态码和一行响应摘要，3 秒为限。
     * 退出码口径要注意：只要 HTTP 请求发出去并拿到了应答就回 0——401、500 都算 0，
     * 因为它回答的是「有没有服务」，不是「服务好不好」；连不上/超时才回 1。
     * 状态码本身照样打印出来，好与不好让人自己看那一行。
     */
    private static int status(String[] args) throws Exception {
        Path root = Home.resolve();
        String base = "http://127.0.0.1:8321";
        try { base = Config.load(root).publicBaseUrl; } catch (Exception ignore) { }
        try {
            var req = HttpRequest.newBuilder(URI.create(base + "/api/overview"))
                .timeout(Duration.ofSeconds(3)).GET().build();
            var resp = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
            System.out.println("UP " + resp.statusCode() + " " + trim(resp.body()));
            return 0;
        } catch (Exception e) {
            System.out.println("DOWN — agenthub 服务未在 " + base + " 运行");
            return 1;
        }
    }

    /** 服务在跑时它实际用的通知通道名；没在跑或答不上来就返回 null。 */
    private static String liveNotifyMode(Config cfg) {
        try {
            var req = HttpRequest.newBuilder(URI.create(cfg.publicBaseUrl + "/api/notify/status"))
                .timeout(Duration.ofSeconds(2)).GET().build();
            var resp = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return null;
            var m = java.util.regex.Pattern.compile("\"mode\"\\s*:\\s*\"([a-z-]+)\"").matcher(resp.body());
            return m.find() ? m.group(1) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 体检：配置文件在不在、目录可写不可写、存储实际落在哪块盘、通知走的哪条通道、
     * 项目说明注入的口径、网关可达否、各 Agent 的命令找不找得到、近期失败都是哪一类。
     * 每一项只打一行结论（[ok]/[MISS]/[WARN]/[FAIL]/[info]），探不通也继续往下走——
     * 体检要的是「一次看全」，抛在半路等于后面那几档永远没人看过。唯一的例外是 Config.load：
     * 它不在 try 里，配置读不动时异常直接抛到 main，后面那些行一条也不会打印。
     * 正常走完只回 0（结论好坏不改码），脚本别拿它判体检有没有发现问题；
     * 桌面通知那一档为什么以运行中的服务为准，见下面的行注。
     */
    private static int doctor(String[] args) throws Exception {
        Path root = Home.resolve();
        System.out.println("java   : " + System.getProperty("java.version"));
        System.out.println("root   : " + root.toAbsolutePath());
        for (String f : List.of("config/agenthub.yaml", "config/agents.yaml", "config/routes.yaml", "config/application.yaml")) {
            System.out.println((Files.exists(root.resolve(f)) ? "[ok]   " : "[MISS] ") + f);
        }
        // 源码目录按 v0.2 抬一级后的真实位置判：agenthub/ 才是能导入 IDE 的 Maven 工程。
        // 早先这里写的是 root 下的 src/main/java，目录搬走后它就永远报 MISS（体检自己先失准）。
        for (String f : List.of("deploy/bin", "deploy/lib", "agenthub/src/main/java")) {
            System.out.println((Files.isDirectory(root.resolve(f)) ? "[ok]   " : "[MISS] ") + f + "/");
        }
        Config cfg = Config.load(root);
        cfg.ensureDirs();
        System.out.println((Files.isWritable(cfg.dataDir) ? "[ok]   " : "[FAIL] ") + "数据目录可写: " + cfg.dataDir);
        System.out.println((Files.isWritable(cfg.logDir) ? "[ok]   " : "[FAIL] ") + "日志目录可写: " + cfg.logDir);
        System.out.println("[info]  运行档案目录: " + cfg.archiveDir + "（详细日志 verbose=" + cfg.verbose + "）");
        // 存储体检：paths.* 改了要立刻在这里看得见，界面与这里共用 Storage 一份口径。
        // 目录是否存在也一并报——换盘第一步就是「配置改了但目录还没搬」，那时 SQLite 会新建一个空库，
        // 用户以为搬完了、实际看到的是全新平台。
        var st = com.agenthub.workspace.Storage.report(cfg);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> stItems = (List<Map<String, Object>>) st.getOrDefault("items", List.of());
        System.out.println("[info]  存储体检（实际生效路径，不是配置里的那一行字）：合计 " + st.get("totalHuman")
            + "，数据落在 " + st.get("dataDrive") + " 盘"
            + (Boolean.TRUE.equals(st.get("onSystemDrive")) ? "（⚠ 系统盘，空间紧张就按下面的办法换盘）" : "（不是系统盘）"));
        for (Map<String, Object> x : stItems) {
            System.out.println("        - " + x.get("label") + " = " + x.get("path")
                + " · " + x.get("human") + " · 剩 " + x.get("freeHuman")
                + (Boolean.TRUE.equals(x.get("exists")) ? "" : " · [MISS] 目录还没建")
                + "（改 " + x.get("key") + "）");
        }
        for (String line : String.valueOf(st.get("howToMove")).split("\r?\n")) {
            if (!line.isBlank()) System.out.println("[info]  换盘 " + line.trim());
        }
        var ns = new com.agenthub.notify.Notifier(cfg).status();
        // 通道是「这个进程能不能拉起 PowerShell」的结论，而策略按进程树拦，所以命令行
        // 里探到的和服务里探到的可能不同（本机实测：服务被拦、走托盘；doctor 能起）。
        // 服务在跑时以它的结论为准，否则用户会看到「doctor 说 Toast、网页说托盘」。
        String live = liveNotifyMode(cfg);
        System.out.println("[info]  桌面通知: 通道=" + (live == null ? ns.mode() : live)
            + " 总开关=" + (ns.enabled() ? "开" : "关")
            + " 任务终态=" + (ns.onFinish() ? "弹" : "不弹") + " 审批=" + (ns.onApproval() ? "弹" : "不弹")
            + " 提前提醒=" + ns.leadSec() + "s（审批超时 " + ns.timeoutSec() + "s，提醒在第 "
            + (ns.timeoutSec() - ns.leadSec()) + " 秒到）"
            + (live == null
                ? "\n[info]  └ 这条通道是 doctor 进程自己探的（" + cfg.publicBaseUrl + " 上没有服务在应答）"
                : "\n[info]  └ 以运行中的服务为准（doctor 进程自己探到的是 " + ns.mode() + "，安全策略按进程树拦，两边可以不同）")
            + (ns.note().isEmpty() ? "" : "\n[info]  └ 通道说明: " + ns.note())
            + " · 实发验证用网页审批视图的「发一条测试通知」");
        // 项目说明注入（W5）：doctor 报配置口径 + 拿运行根现场探一遍，两个数分开说，别让人以为探的是自己的工作目录
        var pbj = com.agenthub.workspace.ProjectBrief.build(root.toString(),
            cfg.projectBriefEnabled, cfg.projectBriefFiles, cfg.projectBriefMaxChars);
        System.out.println("[info]  项目说明注入: 全局=" + (cfg.projectBriefEnabled ? "开" : "关")
            + " 预算=" + cfg.projectBriefMaxChars + " 字符（本轮共用） 找 " + String.join(" / ", cfg.projectBriefFiles)
            + "\n[info]  └ 运行根现场探一遍：" + pbj.stateText() + " · " + com.agenthub.workspace.ProjectBrief.describe(pbj)
            + "\n[info]  └ 每条任务真正带的是什么，看网页工作台的恒显行，"
            + "或 GET /api/project-brief?workdir=<目录>；任务留痕看时间线那条「项目说明」");
        var req = HttpRequest.newBuilder(URI.create(cfg.gatewayOverviewUrl)).timeout(Duration.ofSeconds(3)).GET().build();
        try {
            var resp = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
            System.out.println((resp.statusCode() == 200 ? "[ok]   " : "[WARN] ") + "llmGateway: " + trim(resp.body()));
        } catch (Exception e) { System.out.println("[WARN] llmGateway 不可达: " + cfg.gatewayOverviewUrl); }
        for (var p : cfg.agents.values()) {
            boolean file = new File(p.command()).exists();
            String cmdState = p.command().isBlank() ? "(无需命令)" : (file || which(p.command()) ? "找到" : "缺失: " + p.command());
            System.out.println("[agent] " + p.id() + " kind=" + p.kind() + " enabled=" + p.enabled()
                + " 命令=" + cmdState + " 只读档=" + (p.readArgs().isEmpty() ? "无(靠审批/能力声明)" : p.readArgs().size() + " 个参数")
                + " 可指定模型=" + (p.modelSelectable() ? "是（名单 " + p.models().size() + " 个）" : "否（用其默认模型）"));
        }
        Secrets s = new Secrets();
        String k = s.gatewayKey(cfg.gatewayKeyFile);
        System.out.println((k.isEmpty() ? "[FAIL] " : "[ok]   ") + "网关 Key: " + Secrets.mask(k) + "（不落盘、日志脱敏）");

        // 登录态没法远程探测（在各 Agent 自己的终端里），但历史失败原因可以作证。
        Db db = new Db(cfg.dataDir.resolve("agenthub.db"));
        Map<String, Object> sum = db.metricsSummary(200);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> kinds = (List<Map<String, Object>>) sum.getOrDefault("errorKinds", List.of());
        if (kinds.isEmpty()) {
            System.out.println("[ok]   近期任务没有失败记录（登录态若失效，任务失败时会给出处置建议）");
        } else {
            for (Map<String, Object> e : kinds) {
                Errors.Classified c = Errors.classify(String.valueOf(e.get("kind")));
                System.out.println("[hint] 近期失败 " + e.get("count") + " 次，分类=" + e.get("kind")
                    + "（" + c.title() + "）→ " + c.advice());
            }
        }
        return 0;
    }

    /** 在 PATH 的每个目录里找一个命令名，依次试原名、.exe、.cmd（Windows 上各家 Agent 常是 .cmd 包装）。
     *  只看文件存不存在：不查能不能执行、也不跑 --version，所以「装了但起不来」这一档它答不出来——
     *  那种情况只能在任务真跑失败时由错误分类给出。name 是绝对路径时不该交给它（调用方自己先判过一遍）。 */
    private static boolean which(String name) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) return false;
        for (String dir : pathEnv.split(File.pathSeparator))
            if (new File(dir, name).exists() || new File(dir, name + ".exe").exists() || new File(dir, name + ".cmd").exists()) return true;
        return false;
    }

    /**
     * 把 `--k v` 取成键值、光秃秃的 `--k` 取成空串。所以开关一律用 containsKey 判、取值才用 get：
     * 「没写这个选项」和「写了但没给值」的分别是靠 containsKey 留住的，改成判值空不空就把这两种混成一种了。
     * 值只要以 -- 开头就被当成下一个开关看，故 `--agent --foo` 会读成「agent 没给值」而不是 agent=--foo。
     * 不以 -- 开头的参数一律不进来（那是指令本体，由调用方自己取 args[0]）；同名选项后写的覆盖前写的。
     */
    private static Map<String, String> parseOpts(String[] args) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith("--")) {
                String k = args[i].substring(2);
                if (i + 1 < args.length && !args[i + 1].startsWith("--")) m.put(k, args[++i]);
                else m.put(k, "");
            }
        }
        return m;
    }

    /**
     * 把命令行里每一个 {@code --image <本地文件>} 收成一张图，顺序就是写下来的顺序。
     * <p>为什么不走 {@link #parseOpts}：那份 Map 同名键后写覆盖前写，而 --image 天生要重复，
     * 用它就只能带一张。所以这里直接扫 args。
     * <p>三种失败都在这儿当场退出、不留一条永远不到终态的任务：写了旗标没给路径、路径读不到（终端里打错最常见）、
     * 扩展名不在附件表里。单张字节上限也在这儿按 config 的 vision.max-image-kb 先判一遍——同一个数字
     * {@code TaskService.attachmentProblem} 还会再判，先判不是为了换个口径，是为了不把一张几十兆的文件
     * base64 进内存才去问闸门。
     */
    private static List<AgentAdapter.Image> imagesFromFiles(Config cfg, String[] args) throws Exception {
        List<AgentAdapter.Image> out = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (!args[i].equals("--image")) continue;
            if (i + 1 >= args.length || args[i + 1].startsWith("--")) {
                throw new IllegalArgumentException("写了 --image 但没给文件路径（用法 --image D:/tmp/1.png，可重复多次）");
            }
            String raw = args[++i];
            Path f = Path.of(raw);
            if (!Files.isRegularFile(f)) {
                throw new IllegalArgumentException("图片文件读不到：" + raw
                    + "（路径按当前工作目录解析；--image 收的是本地截图文件，不是网址）");
            }
            String mime = mimeByExt(f.getFileName().toString());
            if (mime == null) {
                throw new IllegalArgumentException("不认识的图片类型：" + f.getFileName()
                    + "（平台只收 " + String.join("/", com.agenthub.core.Models.VISION_MIME_EXT.values())
                    + "；别的格式先在截图工具里另存成 png）");
            }
            long size = Files.size(f);
            if (size > cfg.visionMaxImageKb * 1024L) {
                throw new IllegalArgumentException(f.getFileName() + " 有 " + (size / 1024) + "KB，超过单张 "
                    + cfg.visionMaxImageKb + "KB（改 config 的 vision.max-image-kb 可以放宽）");
            }
            out.add(new AgentAdapter.Image(f.getFileName().toString(),
                "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(Files.readAllBytes(f))));
        }
        return out;
    }

    /** 扩展名 → MIME，反向用的就是落盘那张表（{@link com.agenthub.core.Models#VISION_MIME_EXT}），不另立名单。
     *  没扩展名或对不上回 null，由调用方把支持哪几种念清楚——这里绝不猜成 png。 */
    private static String mimeByExt(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) return null;
        String ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        for (Map.Entry<String, String> en : com.agenthub.core.Models.VISION_MIME_EXT.entrySet())
            if (en.getValue().equals(ext)) return en.getKey();
        return null;
    }
}

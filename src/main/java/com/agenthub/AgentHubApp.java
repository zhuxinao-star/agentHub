package com.agenthub;

import com.agenthub.cfg.Config;
import com.agenthub.cfg.Home;
import com.agenthub.cli.CliRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.nio.file.Path;

/**
 * 桌面版唯一的进程入口：一份代码两种跑法——起 Spring 服务（界面 + /api），或直接当 CLI 跑完就退出。
 * 两条路共用同一份运行根与同一份 config，所以「脚本起的服务」和「命令行问的一句」看到的是同一批数据。
 * 先钉 {@code agenthub.home} 再起 Spring 是刻意的：晚一步，日志和 config/ 就会跟着启动时的当前目录漂移。
 */
@SpringBootApplication
public class AgentHubApp {
    /**
     * 走哪条路由第一个参数决定：没有参数、或第一个是 serve → 起服务；其余（run/status/doctor）→ CLI，
     * 并把它的退出码原样 System.exit 带出去（脚本据此判成败）。只看 args[0]，serve 后面还跟着别的参数时照旧起服。
     * 起服之前三个系统属性必须就位：
     * agenthub.home 定运行根；java.awt.headless=false 是给桌面通知的备用通道（系统托盘气泡）放行——
     * Spring 默认把进程设成 headless，那样托盘直接不可用；
     * logging.file.name 只在外面没给时才按配置里的日志目录补，且配置读不出来就 catch 掉，
     * 让 Spring 用默认值把服起起来——坏配置的报错该由 Config.load 的调用方说清楚，不能在这里闷掉启动。
     */
    public static void main(String[] args) throws Exception {
        Path home = Home.resolve();
        // 先把运行根钉成绝对路径：日志与 config/ 都不该随启动目录漂移
        System.setProperty("agenthub.home", home.toString());
        // 桌面通知的备用通道是 JDK 自带的系统托盘气泡（java.awt.SystemTray），它要求 AWT 可用；
        // Spring 默认会把进程设成 headless=true，那样托盘直接不可用，所以在这里显式放行。
        System.setProperty("java.awt.headless", "false");
        if (System.getProperty("logging.file.name") == null) {
            try {
                System.setProperty("logging.file.name",
                    Config.load(home).logDir.resolve("agenthub.log").toString().replace('\\', '/'));
            } catch (Exception ignore) {
                // 配置坏了就让 Spring 用默认值，坏配置由 Config.load 的调用方报清楚
            }
        }
        if (args.length > 0 && !args[0].equals("serve")) {
            System.exit(CliRunner.dispatch(args));   // run / status / doctor
            return;
        }
        SpringApplication.run(AgentHubApp.class, args);
    }
}

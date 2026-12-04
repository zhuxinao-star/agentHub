package com.agenthub.cfg;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 运行根（AH_HOME）解析：config/ docs/ deploy/ runtime/ 所在的那一层。
 * 源码工程（agenthub/ 里的 pom.xml + src）与运行根分开，所以不能只信 user.dir——
 * 从哪个文件夹启动、IDE 里跑还是 java -jar 跑，都必须落到同一个根。
 */
public final class Home {
    private Home() {}

    /** -Dagenthub.home → 环境变量 AGENTHUB_HOME → user.dir 及其向上三级，取第一个含 config/agenthub.yaml 的。 */
    public static Path resolve() {
        for (String cand : new String[] { System.getProperty("agenthub.home"), System.getenv("AGENTHUB_HOME") }) {
            if (cand == null || cand.isBlank()) continue;
            Path p = Path.of(cand).toAbsolutePath().normalize();
            if (hasConfig(p)) return p;
        }
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        for (int up = 0; up <= 3 && dir != null; up++, dir = dir.getParent()) {
            if (hasConfig(dir)) return dir;
        }
        return Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
    }

    /**
     * 认根的唯一判据：这一层下面 <b>config/agenthub.yaml 得是个普通文件</b>。
     * 不看目录名、不看 pom.xml、也不看有没有 runtime/——向上找的时候上一级也可能恰好有个 config/，
     * 只认目录名会把无关的父目录认成运行根，之后 dataDir/logDir/archiveDir/worktreeDir 全落错地方，
     * 库里读到的还是一份空数据，比启动就报错难查得多。
     * {@code dir} 为 null 直接算不命中（{@link #resolve()} 那两级候选可能是没设过的环境变量），不抛。
     */
    private static boolean hasConfig(Path dir) {
        return dir != null && Files.isRegularFile(dir.resolve("config").resolve("agenthub.yaml"));
    }
}

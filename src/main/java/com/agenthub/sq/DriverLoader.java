package com.agenthub.sq;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.ServiceLoader;

/**
 * 外部 JDBC 驱动的运行期加载器。
 *
 * <p>为什么要外部目录：达梦/MySQL/Oracle 等驱动不全是 Apache/MIT/BSD，不能打进本平台 jar
 * （本工程的许可证白名单只管仓库与产物）。做法与部署包 lib 同一条口径——驱动是部署资产，
 * 放在 runtime/data/drivers/*.jar，启动时扫描并用独立 ClassLoader 载入；DriverManager 不认
 * 其它 ClassLoader 注册的驱动，所以每个真实驱动外面套一层 {@link Shim} 再注册。
 *
 * <p>驱动放进来后重启平台即可，不需要重新打包。一个 jar 载入失败不影响其它 jar，失败原因写进日志。
 */
public final class DriverLoader {

    private static final Logger LOG = LoggerFactory.getLogger(DriverLoader.class);
    private static volatile boolean loaded;

    private DriverLoader() {}

    /** 默认目录：runtime/data/drivers；可用 -Dagenthub.sq.drivers=<dir> 覆盖。 */
    public static Path dir(Path dataDir) {
        String p = System.getProperty("agenthub.sq.drivers");
        return (p == null || p.isBlank()) ? dataDir.resolve("drivers") : Path.of(p);
    }

    public static synchronized void load(Path dataDir) {
        if (loaded) return;
        loaded = true;
        Path dir = dir(dataDir);
        if (!Files.isDirectory(dir)) {
            LOG.info("SQL 台：驱动目录不存在（{}），按需把 JDBC 驱动 jar 放进去后重启平台", dir);
            return;
        }
        List<URL> urls = new ArrayList<>();
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.jar")) {
            for (Path p : ds) {
                try {
                    urls.add(p.toUri().toURL());
                    names.add(p.getFileName().toString());
                } catch (IOException e) {
                    LOG.warn("SQL 台：驱动 jar 地址无法解析 {}：{}", p, e.toString());
                }
            }
        } catch (IOException e) {
            LOG.warn("SQL 台：驱动目录读取失败 {}：{}", dir, e.toString());
            return;
        }
        if (urls.isEmpty()) {
            LOG.info("SQL 台：驱动目录 {} 里没有 jar（达梦等驱动请放进来再重启）", dir);
            return;
        }
        URLClassLoader cl = new URLClassLoader(urls.toArray(URL[]::new), DriverLoader.class.getClassLoader());
        int n = 0;
        for (Driver d : ServiceLoader.load(Driver.class, cl)) {
            try {
                DriverManager.registerDriver(new Shim(d, cl));
                n++;
                LOG.info("SQL 台：已加载 JDBC 驱动 {}（{}）", d.getClass().getName(), d.getMajorVersion() + "." + d.getMinorVersion());
            } catch (SQLException e) {
                LOG.warn("SQL 台：驱动注册失败 {}：{}", d.getClass().getName(), e.toString());
            }
        }
        if (n == 0) {
            LOG.warn("SQL 台：{} 个 jar 里没有找到 java.sql.Driver 服务声明（{}）——驱动 jar 可能不对", names.size(), dir);
        } else {
            LOG.info("SQL 台：驱动目录 {}（{} 个 jar，注册 {} 个驱动）", dir, names.size(), n);
        }
    }

    /** 把外部 ClassLoader 里载入的驱动转交给 DriverManager（后者只认自己看得见的驱动类）。 */
    private static final class Shim implements Driver {
        private final Driver d;
        private final ClassLoader cl;

        Shim(Driver d, ClassLoader cl) {
            this.d = d;
            this.cl = cl;
        }

        @Override public Connection connect(String url, Properties info) throws SQLException {
            ClassLoader old = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(cl);
            try {
                return d.connect(url, info);
            } finally {
                Thread.currentThread().setContextClassLoader(old);
            }
        }

        @Override public boolean acceptsURL(String url) throws SQLException { return d.acceptsURL(url); }
        @Override public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) throws SQLException { return d.getPropertyInfo(url, info); }
        @Override public int getMajorVersion() { return d.getMajorVersion(); }
        @Override public int getMinorVersion() { return d.getMinorVersion(); }
        @Override public boolean jdbcCompliant() { return d.jdbcCompliant(); }
        @Override public java.util.logging.Logger getParentLogger() throws SQLFeatureNotSupportedException { return d.getParentLogger(); }
    }
}

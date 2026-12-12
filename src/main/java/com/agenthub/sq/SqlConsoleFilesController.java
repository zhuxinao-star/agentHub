package com.agenthub.sq;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * SQL 台自己的只读元数据与 .sql 文件端点（原 PreFlight {@code SqlConsoleController}）。
 * 执行不在这里——与手写执行共用 {@code POST /api/db-test}。
 */
@RestController
@RequestMapping("/api/sql-console")
public class SqlConsoleFilesController {

    private final SqlConsoleService console;

    public SqlConsoleFilesController(SqlConsoleService console) {
        this.console = console;
    }

    /** 各库的 DDL 可回滚性、存储过程支持、列注释通路、语法骨架与两个上限 */
    @GetMapping("/dialects")
    public Map<String, Object> dialects() {
        return console.dialects();
    }

    @GetMapping("/files")
    public Map<String, Object> listSqlFiles() {
        return console.listSqlFiles();
    }

    @GetMapping("/files/{name}")
    public Map<String, Object> readSqlFile(@PathVariable String name) {
        try {
            return console.readSqlFile(name);
        } catch (Exception e) {
            return Map.of("ok", false, "error", String.valueOf(e.getMessage()));
        }
    }

    @PostMapping("/files")
    public Map<String, Object> saveSqlFile(@RequestBody Map<String, Object> body) {
        try {
            return console.saveSqlFile(String.valueOf(body.getOrDefault("name", "")),
                    body.get("content") == null ? "" : String.valueOf(body.get("content")),
                    body.get("charset") == null ? "" : String.valueOf(body.get("charset")));
        } catch (Exception e) {
            return Map.of("ok", false, "error", String.valueOf(e.getMessage()));
        }
    }

    @DeleteMapping("/files/{name}")
    public Map<String, Object> deleteSqlFile(@PathVariable String name) {
        try {
            return console.deleteSqlFile(name);
        } catch (Exception e) {
            return Map.of("ok", false, "error", String.valueOf(e.getMessage()));
        }
    }
}

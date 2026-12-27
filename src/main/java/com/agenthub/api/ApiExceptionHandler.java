package com.agenthub.api;

import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 全局异常兜底（审查修复）：全平台接口约定是 {@code {error:...}} 的中文 Map——前端 jget/jpost
 * 只认这个形状。任何未被各端点自己处理的异常（SQL 异常、并发删档导致的读丢失、路径脏数据…）
 * 在没有兜底时会落到 Spring 默认的 {timestamp,status,error,path} 500 JSON——前端拿到约定外的
 * 形状只会显示「失败」，用户不知道发生了什么、日志里也未必留痕。
 * 这里统一折成约定形状返回（200 + error 字段，与各端点自己的失败返回同构），完整堆栈仍进日志。
 * 注意：这层是兜底不是常规路径——能预判的失败各端点仍应自己 return fail(...) 给出中文原因。
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(Exception.class)
    public Object any(Exception e) {
        String cn = e.getClass().getName();
        String msg = String.valueOf(e.getMessage());
        // 两类不是真异常，别按 ERROR 打整段堆栈（原来 console.log 60 万行里 2,482 次「接口未捕获异常」，
        // 1,595 次是 /props 404、约 440 次是浏览器关页面的 SSE 断连，纯噪音还刷爆日志）：
        //   ① 客户端主动断开（SSE / 长轮询关页面）；
        //   ② 不存在的路径（/props、/favicon.ico 这类浏览器自动请求）。
        boolean gone = cn.contains("AsyncRequestNotUsable") || cn.contains("ClientAbort")
            || msg.contains("Broken pipe") || msg.contains("Connection reset") || msg.contains("ServletOutputStream");
        boolean notFound = cn.contains("NoHandlerFound") || cn.contains("NoResourceFound");
        if (gone || notFound) {
            LoggerFactory.getLogger(ApiExceptionHandler.class).debug("请求已断开或路径不存在（{}）: {}", cn, msg);
            return java.util.Map.of("ok", false, "error", notFound ? "接口不存在" : "请求已断开");
        }
        LoggerFactory.getLogger(ApiExceptionHandler.class).error("接口未捕获异常", e);
        String why = String.valueOf(e.getMessage());
        if (why == null || why.isBlank() || "null".equals(why)) why = e.getClass().getSimpleName();
        return java.util.Map.of(
            "ok", false,
            "error", "服务内部错误（已记日志）：" + why,
            "hint", "详情见服务日志 console.log；操作若涉及写盘，请先确认盘上实际状态再重试");
    }
}

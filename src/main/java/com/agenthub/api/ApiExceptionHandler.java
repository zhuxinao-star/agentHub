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
        LoggerFactory.getLogger(ApiExceptionHandler.class).error("接口未捕获异常", e);
        String why = String.valueOf(e.getMessage());
        if (why == null || why.isBlank() || "null".equals(why)) why = e.getClass().getSimpleName();
        return java.util.Map.of(
            "ok", false,
            "error", "服务内部错误（已记日志）：" + why,
            "hint", "详情见服务日志 console.log；操作若涉及写盘，请先确认盘上实际状态再重试");
    }
}

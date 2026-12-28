package com.codepulse.aspect;

import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

/**
 * Controller 接口耗时观测切面。
 */
@Slf4j
@Aspect
@Component
public class ApiTimingAspect {

    /**
     * 环绕统计 {@code com.codepulse.controller} 包下全部接口的耗时与执行状态。
     *
     * @param joinPoint 切入点
     * @return 原方法返回值
     * @throws Throwable 透传原方法抛出的异常
     */
    @Around("execution(* com.codepulse.controller..*(..))")
    public Object measureControllerTiming(ProceedingJoinPoint joinPoint) throws Throwable {
        long startNanos = System.nanoTime();
        String signature = joinPoint.getSignature().getDeclaringType().getSimpleName()
                + "." + joinPoint.getSignature().getName() + "()";
        String status = "SUCCESS";
        try {
            return joinPoint.proceed();
        } catch (Throwable ex) {
            status = "FAILED";
            throw ex;
        } finally {
            long costMs = (System.nanoTime() - startNanos) / 1_000_000;
            log.info("[API-TIMING] {} status={} cost={}ms", signature, status, costMs);
        }
    }
}

package com.github.obhen233.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 日志门面：统一封装 SLF4J，业务代码通过 {@link #get(Class)} 获取日志器。
 */
public final class Log {

    private Log() {
    }

    public static Logger get(Class<?> clazz) {
        return LoggerFactory.getLogger(clazz);
    }

    public static Logger get(String name) {
        return LoggerFactory.getLogger(name);
    }
}

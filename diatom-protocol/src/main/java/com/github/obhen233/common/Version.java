package com.github.obhen233.common;

/**
 * diatom-db 版本常量（唯一事实源，P28）：{@code VERSION()} 函数与
 * {@code information_schema.VERSION / SERVER_SETTINGS} 视图均取自本常量，
 * 供网络/CLI 与协议共同使用。版本号与 pom.xml 的 project.version 保持一致。
 */
public final class Version {

    /** 当前版本号（语义化）。 */
    public static final String VERSION = "0.0.1";

    private Version() {
    }
}

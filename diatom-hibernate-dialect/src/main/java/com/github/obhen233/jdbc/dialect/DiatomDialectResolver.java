package com.github.obhen233.jdbc.dialect;

import org.hibernate.dialect.Dialect;
import org.hibernate.engine.jdbc.dialect.spi.DialectResolutionInfo;
import org.hibernate.engine.jdbc.dialect.spi.DialectResolver;

/**
 * P32 Hibernate 方言自动解析：经 {@code META-INF/services/org.hibernate.engine.jdbc.dialect.spi.DialectResolver}
 * 被 Hibernate ServiceLoader 发现，依据 JDBC {@link java.sql.DatabaseMetaData#getDatabaseProductName()}
 * （DiatomDriver 返回 "DiatomDB"）命中 {@link DiatomDialect}，应用无需显式配置
 * {@code hibernate.dialect} 即可自动选用。
 *
 * <p>未命中返回 null，Hibernate 回落默认解析链（其它方言）。
 */
public class DiatomDialectResolver implements DialectResolver {

    @Override
    public Dialect resolveDialect(DialectResolutionInfo info) {
        if (info == null || info.getDatabaseName() == null) {
            return null;
        }
        if (info.getDatabaseName().toLowerCase().contains("diatom")) {
            return new DiatomDialect();
        }
        return null;
    }
}

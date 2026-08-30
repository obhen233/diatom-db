package com.github.obhen233.jdbc.dialect;

import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.engine.jdbc.dialect.spi.DialectResolver;
import org.hibernate.service.spi.ServiceContributor;

/**
 * P32 方言自动解析的生效通道：经
 * {@code META-INF/services/org.hibernate.service.spi.ServiceContributor} 被 Hibernate
 * ServiceLoader 发现，向 StandardServiceRegistry 提供 {@link DialectResolver} 服务（provided
 * service 优先于默认 {@code DialectResolverInitiator}，后者在 Hibernate 5.6 只读
 * {@code hibernate.dialect_resolvers} 配置 + 内置 StandardDialectResolver，并不会
 * ServiceLoader 扫描 DialectResolver）。
 *
 * <p>效果：应用无需显式配置 {@code hibernate.dialect} 或 {@code hibernate.dialect_resolvers}，
 * 仅凭 JDBC {@link java.sql.DatabaseMetaData#getDatabaseProductName()}（DiatomDriver 返回
 * "DiatomDB"）即可命中 {@link DiatomDialect}。
 */
public class DiatomServiceContributor implements ServiceContributor {

    @Override
    public void contribute(StandardServiceRegistryBuilder serviceRegistryBuilder) {
        serviceRegistryBuilder.addService(DialectResolver.class, new DiatomDialectResolver());
    }
}

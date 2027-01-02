package com.whitelistmanager.bot;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

public final class Database implements AutoCloseable {
    private final HikariDataSource dataSource;

    public Database(String url, String user, String password) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(12);
        this.dataSource = new HikariDataSource(config);
    }

    public void migrate() {
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .load()
                .migrate();
    }

    public Connection connection() throws SQLException {
        return dataSource.getConnection();
    }

    public int update(String sql, StatementBinder binder) throws SQLException {
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            binder.bind(statement);
            return statement.executeUpdate();
        }
    }

    public <T> T query(String sql, StatementBinder binder, ResultHandler<T> handler) throws SQLException {
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            binder.bind(statement);
            try (ResultSet result = statement.executeQuery()) {
                return handler.handle(result);
            }
        }
    }

    public <T> T query(String sql, ResultHandler<T> handler) throws SQLException {
        return query(sql, statement -> {
        }, handler);
    }

    @FunctionalInterface
    public interface StatementBinder {
        void bind(PreparedStatement statement) throws SQLException;
    }

    @FunctionalInterface
    public interface ResultHandler<T> {
        T handle(ResultSet result) throws SQLException;
    }

    @Override
    public void close() {
        dataSource.close();
    }
}

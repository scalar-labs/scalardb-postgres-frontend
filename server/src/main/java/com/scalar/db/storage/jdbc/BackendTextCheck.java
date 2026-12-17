package com.scalar.db.storage.jdbc;

import com.scalar.db.api.TableMetadata;
import com.scalar.db.config.DatabaseConfig;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import javax.annotation.Nullable;

/**
 * What keeps a backing JDBC database from comparing TEXT as ScalarDB does, read by ScalarDB's own
 * engine for the database: its database-wide text settings, and the TEXT columns of the given
 * tables. In ScalarDB's package because the readings it uses are package-private.
 *
 * <p>ponytail: reaches into core internals (DatabaseTextIssue's getters, JdbcAdmin's warning
 * builder); a public check in core replaces this class.
 */
public final class BackendTextCheck {
  private BackendTextCheck() {}

  /** A further check on the same connection. */
  public interface Check {
    @Nullable String problem(Connection connection) throws SQLException;
  }

  /**
   * One sentence per problem, empty when there is none.
   *
   * @param tables each table's metadata, keyed by namespace and table name
   * @param more a further check, or null
   */
  public static List<String> problems(
      Properties properties, Map<String, Map<String, TableMetadata>> tables, @Nullable Check more)
      throws SQLException, ClassNotFoundException {
    JdbcConfig config = new JdbcConfig(new DatabaseConfig(properties));
    RdbEngineStrategy engine = RdbEngineFactory.create(config);
    // as ScalarDB connects: its driver, which the shaded jar does not register by ServiceLoader,
    // and its URL (the MariaDB driver it uses for MySQL takes jdbc:mysql: only when told to).
    // ponytail: user and password only; an AWS JDBC wrapper URL is then not checked
    Class.forName(engine.getDriverClassName());
    List<String> problems = new ArrayList<>();
    try (Connection connection =
        DriverManager.getConnection(
            engine.adjustJdbcUrl(config.getJdbcUrl()),
            config.getUsername().orElse(null),
            config.getPassword().orElse(null))) {
      for (DatabaseTextIssue issue : engine.getDatabaseTextIssues(connection)) {
        problems.add(databaseProblem(issue));
      }
      for (Map.Entry<String, Map<String, TableMetadata>> namespace : tables.entrySet()) {
        for (Map.Entry<String, TableMetadata> table : namespace.getValue().entrySet()) {
          problems.addAll(
              JdbcAdmin.buildImportTextColumnWarnings(
                  namespace.getKey() + "." + table.getKey(),
                  table.getValue(),
                  engine.getTextColumnCollations(connection, namespace.getKey(), table.getKey()),
                  engine));
        }
      }
      String problem = more == null ? null : more.problem(connection);
      if (problem != null) {
        problems.add(problem);
      }
    }
    return problems;
  }

  private static String databaseProblem(DatabaseTextIssue issue) {
    switch (issue.getKind()) {
      case PARTIAL_CHARACTER_SET:
        return "The database encoding is "
            + issue.getSetting()
            + ", which cannot store every Unicode character and orders text differently from"
            + " ScalarDB";
      case ENCODING_BYTE_ORDER:
        return "The database encoding is "
            + issue.getSetting()
            + ", whose byte order is not Unicode code point order like ScalarDB's";
      case NON_BINARY_COLLATION:
        return "The database collation is "
            + issue.getSetting()
            + ", not binary, and the columns cannot declare another";
      default:
        throw new AssertionError(issue);
    }
  }
}

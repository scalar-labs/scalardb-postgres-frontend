package com.scalar.db.storage.jdbc;

import com.scalar.db.api.TableMetadata;
import com.scalar.db.config.DatabaseConfig;
import com.scalar.db.io.DataType;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;
import javax.annotation.Nullable;

/**
 * What keeps a backing JDBC database from comparing TEXT as ScalarDB does, read by ScalarDB's own
 * engine for the database: its database-wide text settings, and the TEXT columns of the given
 * tables, with how to fix each. In ScalarDB's package because the readings it uses are
 * package-private.
 *
 * <p>ponytail: reaches into core internals (DatabaseTextIssue's getters, JdbcAdmin's warning
 * builder); a public check in core replaces this class.
 */
public final class BackendTextCheck {
  public static final String GUIDE = "docs/user/operations.md#starting-with-imported-tables";

  // PostgreSQL types whose collation ALTER COLUMN ... TYPE <same type> COLLATE changes in place
  private static final Pattern POSTGRES_PLAIN_TYPE =
      Pattern.compile("text|character varying(\\(\\d+\\))?|character\\(\\d+\\)");
  // MySQL column types a MODIFY restates exactly
  private static final Pattern MYSQL_PLAIN_TYPE =
      Pattern.compile("(var)?char\\(\\d+\\)|(tiny|medium|long)?text", Pattern.CASE_INSENSITIVE);
  // names that need no escaping inside quotes: ScalarDB's enclose() escapes nothing, and a name
  // with a quote would break out of the statement the operator is asked to run
  private static final Pattern PLAIN_NAME = Pattern.compile("[\\p{L}\\p{N}_$]+");

  private BackendTextCheck() {}

  /** A further check on the same connection. */
  public interface Check {
    @Nullable String problem(Connection connection) throws SQLException;
  }

  /**
   * The problems, one sentence each; how to fix them, one log line each; and the tables that could
   * not be read, each with why.
   */
  public static final class Report {
    public final List<String> problems = new ArrayList<>();
    public final List<String> fixes = new ArrayList<>();
    public final List<String> unchecked = new ArrayList<>();
  }

  /**
   * Reads the database's text settings and the given tables' TEXT columns.
   *
   * @param tables each table's metadata, keyed by namespace and table name
   * @param more a further check, or null
   */
  public static Report check(
      Properties properties, Map<String, Map<String, TableMetadata>> tables, @Nullable Check more)
      throws SQLException, ClassNotFoundException {
    JdbcConfig config = new JdbcConfig(new DatabaseConfig(properties));
    RdbEngineStrategy engine = RdbEngineFactory.create(config);
    // as ScalarDB connects: its driver, which the shaded jar does not register by ServiceLoader,
    // and its URL (the MariaDB driver it uses for MySQL takes jdbc:mysql: only when told to).
    // ponytail: user and password only; an AWS JDBC wrapper URL is then not checked
    Class.forName(engine.getDriverClassName());
    Report report = new Report();
    try (Connection connection =
        DriverManager.getConnection(
            engine.adjustJdbcUrl(config.getJdbcUrl()),
            config.getUsername().orElse(null),
            config.getPassword().orElse(null))) {
      for (DatabaseTextIssue issue : engine.getDatabaseTextIssues(connection)) {
        String problem = databaseProblem(issue);
        report.problems.add(problem);
        report.fixes.add("-- " + problem + ": the database itself must change, see " + GUIDE);
      }
      if (!report.problems.isEmpty()) {
        // a database-wide encoding or character set flags every column too, and no column change
        // fixes it: the columns are listed once the database is right
        report.fixes.add(
            "-- Fix the database first and restart: the frontend then lists the columns, if any,"
                + " that still need a change");
      } else {
        for (Map.Entry<String, Map<String, TableMetadata>> namespace : tables.entrySet()) {
          for (Map.Entry<String, TableMetadata> table : namespace.getValue().entrySet()) {
            String ns = namespace.getKey();
            String name = table.getKey();
            try {
              Map<String, TextColumnCollation> collations =
                  engine.getTextColumnCollations(connection, ns, name);
              List<String> warnings =
                  JdbcAdmin.buildImportTextColumnWarnings(
                      ns + "." + name, table.getValue(), collations, engine);
              if (!warnings.isEmpty()) {
                List<String> fixes =
                    fixes(
                        connection,
                        engine,
                        ns,
                        name,
                        offending(table.getValue(), collations, engine));
                report.problems.addAll(warnings);
                report.fixes.addAll(fixes);
              }
            } catch (SQLException | RuntimeException e) {
              report.unchecked.add(ns + "." + name + ": " + e.getMessage());
            }
          }
        }
      }
      String problem = more == null ? null : more.problem(connection);
      if (problem != null) {
        report.problems.add(problem);
        report.fixes.add("-- " + problem);
      }
    }
    return report;
  }

  /** The TEXT columns that do not compare in code point order, as JdbcAdmin's warnings judge. */
  private static Map<String, TextColumnCollation> offending(
      TableMetadata metadata,
      Map<String, TextColumnCollation> collations,
      RdbEngineStrategy engine) {
    Map<String, TextColumnCollation> offending = new LinkedHashMap<>();
    collations.forEach(
        (column, collation) -> {
          if (metadata.getColumnDataType(column) == DataType.TEXT
              && engine.classify(collation) != TextColumnCollationKind.CODE_POINT_ORDER) {
            offending.put(column, collation);
          }
        });
    return offending;
  }

  /**
   * Log lines that fix one table: ALTER statements on PostgreSQL and MySQL, where the column's
   * definition can be read back exactly, and a comment naming what to do elsewhere.
   */
  private static List<String> fixes(
      Connection connection,
      RdbEngineStrategy engine,
      String namespace,
      String table,
      Map<String, TextColumnCollation> columns)
      throws SQLException {
    String fullName = namespace + "." + table;
    List<String> fixes = new ArrayList<>();
    if (engine instanceof RdbEnginePostgresql || engine instanceof RdbEngineMysql) {
      boolean postgres = engine instanceof RdbEnginePostgresql;
      Map<String, String> definitions = new LinkedHashMap<>();
      List<String> byHand = new ArrayList<>();
      boolean plainTable = plainName(namespace) && plainName(table);
      for (String column : columns.keySet()) {
        String definition =
            !plainTable || !plainName(column)
                ? null
                : postgres
                    ? postgresType(
                        connection, engine.encloseFullTableName(namespace, table), column)
                    : mysqlDefinition(connection, namespace, table, column);
        if (definition == null) {
          byHand.add(column);
        } else {
          definitions.put(column, definition);
        }
      }
      if (!definitions.isEmpty()) {
        fixes.add(
            "-- "
                + (postgres
                    ? "Locks "
                        + fullName
                        + " and rebuilds its indexes on these columns; drop and recreate any view"
                        + " on them around it"
                    : "Copies " + fullName + " under a lock")
                + "; other applications then see code point order too");
        fixes.add(alter(engine, namespace, table, definitions, postgres));
      }
      if (!byHand.isEmpty()) {
        fixes.add(
            "-- "
                + fullName
                + " "
                + String.join(", ", byHand)
                + ": not a plain column or name, so declare "
                + engine.getBinaryTextCollationClause()
                + " on it by hand, see "
                + GUIDE);
      }
      return fixes;
    }
    boolean session =
        engine instanceof RdbEngineOracle
            && columns.values().stream().allMatch(c -> c.getResolvedDefault() != null);
    fixes.add(
        "-- "
            + fullName
            + " "
            + String.join(", ", columns.keySet())
            + (session
                ? ": they follow the session's NLS_SORT, so start the frontend's JVM with"
                    + " -Duser.language=en"
                : ": declare " + engine.getBinaryTextCollationClause() + " on them")
            + ", see "
            + GUIDE);
    return fixes;
  }

  /**
   * One ALTER TABLE for a table's columns: on PostgreSQL each definition is the column's type, on
   * MySQL its type with {collation} where the collation goes, then its nullability.
   */
  static String alter(
      RdbEngineStrategy engine,
      String namespace,
      String table,
      Map<String, String> definitions,
      boolean postgres) {
    List<String> changes = new ArrayList<>();
    definitions.forEach(
        (column, definition) ->
            changes.add(
                postgres
                    ? "ALTER COLUMN "
                        + engine.enclose(column)
                        + " TYPE "
                        + definition
                        + " "
                        + engine.getBinaryTextCollationClause()
                    : "MODIFY "
                        + engine.enclose(column)
                        + " "
                        + definition.replace(
                            "{collation}", engine.getBinaryTextCollationClause())));
    return "ALTER TABLE "
        + engine.encloseFullTableName(namespace, table)
        + " "
        + String.join(", ", changes)
        + ";";
  }

  /** The column's type, when ALTER COLUMN ... TYPE keeps everything else; null otherwise. */
  @Nullable private static String postgresType(Connection connection, String fullName, String column)
      throws SQLException {
    try (PreparedStatement st =
        connection.prepareStatement(
            "SELECT format_type(atttypid, atttypmod) FROM pg_attribute"
                + " WHERE attrelid = to_regclass(?) AND attname = ?")) {
      st.setString(1, fullName);
      st.setString(2, column);
      try (ResultSet rs = st.executeQuery()) {
        String type = rs.next() ? rs.getString(1) : null;
        return type != null && POSTGRES_PLAIN_TYPE.matcher(type).matches() ? type : null;
      }
    }
  }

  /**
   * The column's definition for MODIFY, for a plain column only: MODIFY restates the whole
   * definition, and a default, generation, comment or extra attribute left out would be dropped.
   */
  @Nullable private static String mysqlDefinition(
      Connection connection, String namespace, String table, String column) throws SQLException {
    try (PreparedStatement st =
        connection.prepareStatement(
            "SELECT COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, EXTRA, COLUMN_COMMENT,"
                + " GENERATION_EXPRESSION FROM information_schema.COLUMNS"
                + " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND COLUMN_NAME = ?")) {
      st.setString(1, namespace);
      st.setString(2, table);
      st.setString(3, column);
      try (ResultSet rs = st.executeQuery()) {
        if (!rs.next()
            || !MYSQL_PLAIN_TYPE.matcher(rs.getString(1)).matches()
            || rs.getString(3) != null
            || !isEmpty(rs.getString(4))
            || !isEmpty(rs.getString(5))
            || !isEmpty(rs.getString(6))) {
          return null;
        }
        return rs.getString(1)
            + " {collation}"
            + ("NO".equalsIgnoreCase(rs.getString(2)) ? " NOT NULL" : " NULL");
      }
    }
  }

  /** Whether a name can go between quotes as it is. */
  static boolean plainName(String name) {
    return PLAIN_NAME.matcher(name).matches();
  }

  private static boolean isEmpty(@Nullable String s) {
    return s == null || s.isEmpty();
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

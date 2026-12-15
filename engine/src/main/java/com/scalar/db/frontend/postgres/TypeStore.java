package com.scalar.db.frontend.postgres;

import com.scalar.db.api.AuthAdmin;
import com.scalar.db.api.Delete;
import com.scalar.db.api.DistributedTransaction;
import com.scalar.db.api.DistributedTransactionAdmin;
import com.scalar.db.api.DistributedTransactionManager;
import com.scalar.db.api.Get;
import com.scalar.db.api.Result;
import com.scalar.db.api.Scan;
import com.scalar.db.api.TableMetadata;
import com.scalar.db.api.Upsert;
import com.scalar.db.api.UpsertBuilder;
import com.scalar.db.exception.storage.ExecutionException;
import com.scalar.db.exception.transaction.CommitConflictException;
import com.scalar.db.exception.transaction.CrudConflictException;
import com.scalar.db.exception.transaction.TransactionException;
import com.scalar.db.io.DataType;
import com.scalar.db.io.Key;
import com.scalar.db.util.ThrowableSupplier;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import javax.annotation.Nullable;

/**
 * The declared types of columns, one row per column in {@code
 * scalardb_postgres_frontend.column_types} for the whole deployment (docs/type-encoding.md is the
 * format). The table is created by {@code CREATE FRONTEND METADATA TABLES} only. With Cluster
 * authentication on, the rows are the frontend's, not any session user's: a host with an identity
 * of its own (a Cluster node, see {@link Authenticator#frontend}) reads and writes them under it,
 * and the standalone server, through the client SDK, as the service user named in the properties,
 * whose credentials go on each operation, so they work whatever auth type the sessions use. Without
 * authentication they are read and written as the configured ScalarDB user, like every other call.
 *
 * <p>A row is used only while its column exists with the ScalarDB type the row names: a row left by
 * a dropped table, or by a DDL that failed half way, is inert. DDL writes rows before it changes
 * the table and deletes them after, so a failure leaves such a row rather than a column without its
 * type (see {@link #write} and {@link #undo}).
 */
class TypeStore {
  static final String NAMESPACE = "scalardb_postgres_frontend";
  static final String TABLE = "column_types";
  static final String DEFAULT_USER = "scalardb_postgres_frontend";
  // a column's DEFAULT; added to a table created before it by CREATE FRONTEND METADATA TABLES
  static final String DEFAULT_COLUMN = "column_default";

  static final TableMetadata METADATA =
      TableMetadata.newBuilder()
          .addColumn("full_table_name", DataType.TEXT)
          .addColumn("column_name", DataType.TEXT)
          .addColumn("sql_type", DataType.TEXT)
          .addColumn("type_precision", DataType.INT)
          .addColumn("type_scale", DataType.INT)
          .addColumn("type_length", DataType.INT)
          .addColumn("encoding", DataType.TEXT)
          .addColumn("data_type", DataType.TEXT)
          .addColumn("created_by", DataType.TEXT)
          .addColumn(DEFAULT_COLUMN, DataType.TEXT)
          .addPartitionKey("full_table_name")
          .addClusteringKey("column_name")
          .build();

  /**
   * Advisory locks across frontend processes (see {@link AdvisoryLocks}): a row is a lock its owner
   * holds until {@code expires_at} (epoch milliseconds), which the owner keeps moving ahead.
   */
  static final String LOCKS = "advisory_locks";

  static final TableMetadata LOCKS_METADATA =
      TableMetadata.newBuilder()
          .addColumn("lock_key", DataType.TEXT)
          .addColumn("owner", DataType.TEXT)
          .addColumn("expires_at", DataType.BIGINT)
          .addPartitionKey("lock_key")
          .build();

  /** No store at all: nothing is read, and declaring a type fails. For tests and tools. */
  static final TypeStore NONE = new TypeStore();

  private static final SecureRandom RANDOM = new SecureRandom();

  @Nullable private final DistributedTransactionManager manager;
  @Nullable private final DistributedTransactionAdmin admin;
  private final boolean auth; // Cluster authentication: rows are the frontend's, not the session's
  private final boolean serviceUser; // auth through the client SDK: rows are the service user's
  private final String user;
  @Nullable private final Map<String, String> attributes; // null: auth on, no password configured
  // what rows are read and written as, when the host has an identity of its own (a Cluster node)
  @Nullable private final Authenticator.Identity frontend;
  private volatile boolean exists; // once seen, assumed to stay
  private volatile boolean locksExist; // likewise
  private volatile boolean defaultsExist; // likewise

  private TypeStore() {
    this.manager = null;
    this.admin = null;
    this.auth = false;
    this.serviceUser = false;
    this.user = DEFAULT_USER;
    this.attributes = Collections.emptyMap();
    this.frontend = null;
  }

  TypeStore(
      DistributedTransactionManager manager,
      DistributedTransactionAdmin admin,
      Properties properties) {
    this(manager, admin, properties, null);
  }

  /**
   * The store of a deployment: {@code scalar.db.postgres.auth} says whether rows are the frontend's
   * own rather than the session user's. With {@code frontend} (see {@link Authenticator#frontend})
   * they are read and written under that identity, the host's own authority, and no service user is
   * involved; without it, through the client SDK, as the service user {@code
   * scalar.db.postgres.metadata_user} and {@code metadata_password} name, whose credentials go on
   * each operation.
   */
  TypeStore(
      DistributedTransactionManager manager,
      DistributedTransactionAdmin admin,
      Properties properties,
      @Nullable Authenticator.Identity frontend) {
    this.manager = manager;
    this.admin = admin;
    this.frontend = frontend;
    this.auth =
        !properties
            .getProperty("scalar.db.postgres.auth", "none")
            .trim()
            .toLowerCase(Locale.ROOT)
            .equals("none");
    this.serviceUser = auth && frontend == null;
    this.user = properties.getProperty("scalar.db.postgres.metadata_user", DEFAULT_USER).trim();
    String password = properties.getProperty("scalar.db.postgres.metadata_password");
    if (!serviceUser) {
      this.attributes = Collections.emptyMap();
    } else if (password == null) {
      this.attributes = null;
    } else {
      Map<String, String> a = new HashMap<>();
      a.put("auth-type", "userpass"); // the Cluster SDK's AuthOperationAttributes
      a.put("auth-userpass-username", user);
      a.put("auth-userpass-password", password);
      this.attributes = Collections.unmodifiableMap(a);
    }
  }

  /**
   * True when the rows are read and written as a service user, whose properties the setup command
   * prints: authentication through the client SDK, with no host identity of the frontend's own.
   */
  boolean needsServiceUser() {
    return serviceUser;
  }

  /** True once {@code CREATE FRONTEND METADATA TABLES} has run. */
  boolean exists() throws ExecutionException {
    if (!exists && admin != null) {
      // ponytail: checked on each read until it exists; negative caching if it shows in profiles
      exists = admin.tableExists(NAMESPACE, TABLE);
    }
    return exists;
  }

  /** Refuses a declared type until the table exists. */
  void requireTable() throws ExecutionException {
    if (!exists()) {
      throw new PgException.Argument(
          "55000",
          "a column type this frontend must record (NUMERIC, DECIMAL, VARCHAR(n), CHAR(n),"
              + " SMALLINT, JSON, JSONB, UUID, TIMESTAMP(p)) needs its metadata table: run CREATE FRONTEND METADATA"
              + " TABLES as a superuser first");
    }
  }

  /** True once the table has its column for DEFAULTs. */
  private boolean defaultsExist() throws ExecutionException {
    if (!defaultsExist && admin != null) {
      TableMetadata m = admin.getTableMetadata(NAMESPACE, TABLE);
      defaultsExist = m != null && m.getColumnNames().contains(DEFAULT_COLUMN);
    }
    return defaultsExist;
  }

  /** Refuses a DEFAULT until the table has its column for it. */
  private void requireDefaults() throws ExecutionException {
    if (!defaultsExist()) {
      throw new PgException.Argument(
          "55000",
          "a column DEFAULT needs the column "
              + DEFAULT_COLUMN
              + " of the frontend's metadata table: run CREATE FRONTEND METADATA TABLES as a"
              + " superuser first");
    }
  }

  /**
   * The declared types of a table's columns, by column name. A row whose column is gone, or now has
   * another ScalarDB type, is ignored.
   */
  Map<String, ColumnType> read(String namespace, String table, TableMetadata stored)
      throws ExecutionException {
    Map<String, ColumnType> types = new HashMap<>();
    if (!exists()) {
      return types;
    }
    for (Result row : scan(namespace, table)) {
      String column = row.getText("column_name");
      if (column == null || !stored.getColumnNames().contains(column)) {
        continue;
      }
      DataType type = stored.getColumnDataType(column);
      if (!type.name().equals(row.getText("data_type"))) {
        continue;
      }
      types.put(
          column,
          ColumnType.fromRow(
                  String.valueOf(row.getText("sql_type")),
                  integer(row, "type_precision"),
                  integer(row, "type_scale"),
                  integer(row, "type_length"),
                  String.valueOf(row.getText("encoding")),
                  type)
              .withDefault(row.contains(DEFAULT_COLUMN) ? row.getText(DEFAULT_COLUMN) : null));
    }
    return types;
  }

  /**
   * Writes the rows of {@code types} for a table, as DDL {@code token}, before the DDL changes the
   * table: in one transaction, replacing the rows of the columns in {@code scope} (every row of the
   * table when null) and removing those of them {@code types} has none for, which an earlier table
   * or column of that name left. Returns what it replaced or removed, for {@link #undo}.
   */
  Map<String, Result> write(
      String namespace,
      String table,
      Map<String, ColumnType> types,
      @Nullable Collection<String> scope,
      String token)
      throws ExecutionException {
    String full = namespace + "." + table;
    boolean withDefaults = types.values().stream().anyMatch(t -> t.columnDefault != null);
    if (withDefaults) {
      requireDefaults();
    }
    boolean clearDefaults = defaultsExist(); // a row written over an older one drops its DEFAULT
    return java.util.Objects.requireNonNull(
        inTransaction(
            tx -> {
              Map<String, Result> previous = new LinkedHashMap<>();
              for (Result row : rows(tx, full)) {
                String column = String.valueOf(row.getText("column_name"));
                if (scope == null || scope.contains(column) || types.containsKey(column)) {
                  previous.put(column, row);
                  if (!types.containsKey(column)) {
                    tx.delete(delete(full, column));
                  }
                }
              }
              for (Map.Entry<String, ColumnType> e : types.entrySet()) {
                ColumnType t = e.getValue();
                UpsertBuilder.Buildable b =
                    upsert(full, e.getKey())
                        .textValue("sql_type", t.sqlType())
                        .intValue("type_precision", t.rowPrecision())
                        .intValue("type_scale", t.rowScale())
                        .intValue("type_length", t.rowLength())
                        .textValue("encoding", t.encoding())
                        .textValue("data_type", t.storage.name())
                        .textValue("created_by", token);
                if (clearDefaults) {
                  b.textValue(DEFAULT_COLUMN, t.columnDefault);
                }
                tx.upsert(b.build());
              }
              return previous;
            }));
  }

  /**
   * After the DDL that {@link #write} prepared failed: deletes the rows still {@code token}'s, and
   * with {@code restore} (the table or column turned out to exist, made by someone else) puts back
   * the rows {@code write} replaced or removed, where nobody has written since.
   */
  void undo(
      String namespace,
      String table,
      Collection<String> columns,
      String token,
      Map<String, Result> previous,
      boolean restore)
      throws ExecutionException {
    String full = namespace + "." + table;
    inTransaction(
        tx -> {
          Map<String, Result> now = new HashMap<>();
          for (Result row : rows(tx, full)) {
            now.put(String.valueOf(row.getText("column_name")), row);
          }
          for (String column : columns) {
            Result row = now.get(column);
            if (row != null && token.equals(row.getText("created_by"))) {
              Result before = restore ? previous.get(column) : null;
              if (before != null) {
                tx.upsert(copy(full, column, before)); // over ours, not after deleting it
              } else {
                tx.delete(delete(full, column));
              }
              now.put(column, before != null ? before : row);
            }
          }
          if (restore) {
            for (Map.Entry<String, Result> e : previous.entrySet()) {
              if (!now.containsKey(e.getKey())) {
                tx.upsert(copy(full, e.getKey(), e.getValue()));
              }
            }
          }
          return null;
        });
  }

  /**
   * The DDL token of each row of a table, taken before a DDL that ends by deleting rows, so that
   * {@link #deleteUnchanged} leaves alone a row another session wrote in between.
   */
  Map<String, String> tokens(String namespace, String table) throws ExecutionException {
    Map<String, String> tokens = new HashMap<>();
    if (exists()) {
      for (Result row : scan(namespace, table)) {
        tokens.put(
            String.valueOf(row.getText("column_name")), String.valueOf(row.getText("created_by")));
      }
    }
    return tokens;
  }

  /**
   * Deletes the rows of {@code tokens} that still carry the token they had: a table's, after it is
   * dropped, or a column's, after it is renamed away. A row rewritten since (the same name created
   * again by another session) is kept.
   */
  void deleteUnchanged(String namespace, String table, Map<String, String> tokens)
      throws ExecutionException {
    if (tokens.isEmpty()) {
      return;
    }
    String full = namespace + "." + table;
    inTransaction(
        tx -> {
          for (Result row : rows(tx, full)) {
            String name = String.valueOf(row.getText("column_name"));
            if (tokens.containsKey(name) && tokens.get(name).equals(row.getText("created_by"))) {
              tx.delete(delete(full, name));
            }
          }
          return null;
        });
  }

  /**
   * {@code CREATE FRONTEND METADATA TABLES}: the namespace and the table and, when the rows need a
   * service user (see {@link #needsServiceUser}), that user with a random password and a grant on
   * this table only. Creates only what is missing: an existing user keeps its password. Returns the
   * properties to add, when there are.
   */
  List<Map<String, Object>> create() throws ExecutionException {
    if (admin == null) {
      throw new IllegalStateException("No ScalarDB admin to create the metadata table with");
    }
    admin.createNamespace(NAMESPACE, true);
    admin.createTable(NAMESPACE, TABLE, METADATA, true);
    TableMetadata types = admin.getTableMetadata(NAMESPACE, TABLE);
    if (types != null && !types.getColumnNames().contains(DEFAULT_COLUMN)) {
      admin.addNewColumnToTable(NAMESPACE, TABLE, DEFAULT_COLUMN, DataType.TEXT); // made before it
    }
    defaultsExist = true;
    admin.createTable(NAMESPACE, LOCKS, LOCKS_METADATA, true);
    exists = true;
    locksExist = true;
    List<Map<String, Object>> rows = new ArrayList<>();
    if (!needsServiceUser()) {
      return rows; // a host with its own identity needs no user, password or property
    }
    String password = null;
    if (!admin.getUser(user).isPresent()) {
      byte[] bytes = new byte[32];
      RANDOM.nextBytes(bytes);
      password = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
      admin.createUser(user, password);
    }
    for (String table : new String[] {TABLE, LOCKS}) {
      admin.grant(
          user,
          NAMESPACE,
          table,
          AuthAdmin.Privilege.READ,
          AuthAdmin.Privilege.WRITE,
          AuthAdmin.Privilege.DELETE);
    }
    rows.add(property("scalar.db.postgres.metadata_user", user));
    rows.add(
        property(
            "scalar.db.postgres.metadata_password",
            password != null
                ? password
                : "(unchanged: the user existed; ALTER USER "
                    + user
                    + " PASSWORD sets a new one)"));
    return rows;
  }

  // ---- advisory locks ----

  /**
   * Takes the lock {@code key} for {@code owner} until {@code expiresAt}, unless another owner
   * holds it past {@code now}. False when it does, or when another taker's transaction won the race
   * (a conflict on the row: ScalarDB lets only one of two writers of a record commit).
   */
  boolean tryLock(String key, String owner, long now, long expiresAt) throws ExecutionException {
    requireLocks();
    try {
      return Boolean.TRUE.equals(
          inTransaction(
              tx -> {
                Optional<Result> row = tx.get(lockGet(key));
                if (row.isPresent()
                    && !owner.equals(row.get().getText("owner"))
                    && row.get().getBigInt("expires_at") > now) {
                  return false;
                }
                tx.upsert(lockUpsert(key, owner, expiresAt));
                return true;
              }));
    } catch (ExecutionException e) {
      if (conflict(e)) {
        return false;
      }
      throw e;
    }
  }

  /** Whether the transaction lost to another writer of the same row. */
  private static boolean conflict(ExecutionException e) {
    return e.getCause() instanceof CrudConflictException
        || e.getCause() instanceof CommitConflictException;
  }

  /** Moves the lease of {@code owner}'s lock ahead to {@code expiresAt}; false if it lost it. */
  boolean renewLock(String key, String owner, long expiresAt) throws ExecutionException {
    return Boolean.TRUE.equals(
        inTransaction(
            tx -> {
              Optional<Result> row = tx.get(lockGet(key));
              if (!row.isPresent() || !owner.equals(row.get().getText("owner"))) {
                return false;
              }
              tx.upsert(lockUpsert(key, owner, expiresAt));
              return true;
            }));
  }

  /**
   * Releases {@code owner}'s lock; one another owner took after it expired stays. Retried when it
   * conflicts: with this process's own renewal of the lease, most likely, which writes the same
   * row.
   */
  void unlock(String key, String owner) throws ExecutionException {
    for (int attempt = 1; ; attempt++) {
      try {
        deleteLock(key, owner);
        return;
      } catch (ExecutionException e) {
        if (!conflict(e) || attempt == 5) {
          throw e;
        }
      }
      try {
        Thread.sleep(10L * attempt);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new ExecutionException("interrupted while releasing advisory lock " + key, e);
      }
    }
  }

  private void deleteLock(String key, String owner) throws ExecutionException {
    inTransaction(
        tx -> {
          Optional<Result> row = tx.get(lockGet(key));
          if (row.isPresent() && owner.equals(row.get().getText("owner"))) {
            tx.delete(
                Delete.newBuilder()
                    .namespace(NAMESPACE)
                    .table(LOCKS)
                    .partitionKey(Key.ofText("lock_key", key))
                    .build());
          }
          return null;
        });
  }

  private void requireLocks() throws ExecutionException {
    if (!locksExist && admin != null) {
      locksExist = admin.tableExists(NAMESPACE, LOCKS);
    }
    if (!locksExist) {
      throw new PgException.Argument(
          "55000",
          "advisory locks need the frontend's metadata table "
              + NAMESPACE
              + "."
              + LOCKS
              + ": run CREATE FRONTEND METADATA TABLES as a superuser first");
    }
  }

  private static Get lockGet(String key) {
    return Get.newBuilder()
        .namespace(NAMESPACE)
        .table(LOCKS)
        .partitionKey(Key.ofText("lock_key", key))
        .build();
  }

  private static Upsert lockUpsert(String key, String owner, long expiresAt) {
    return Upsert.newBuilder()
        .namespace(NAMESPACE)
        .table(LOCKS)
        .partitionKey(Key.ofText("lock_key", key))
        .textValue("owner", owner)
        .bigIntValue("expires_at", expiresAt)
        .build();
  }

  // ---- rows ----

  private interface Body<R> {
    @Nullable R run(DistributedTransaction tx) throws TransactionException;
  }

  /** Runs {@code call} as the {@link #frontend} identity when there is one. */
  @Nullable private <R> R asFrontend(ThrowableSupplier<R, ExecutionException> call)
      throws ExecutionException {
    return frontend == null ? call.get() : frontend.run(call);
  }

  @Nullable private <R> R inTransaction(Body<R> body) throws ExecutionException {
    return asFrontend(() -> transaction(body));
  }

  @Nullable private <R> R transaction(Body<R> body) throws ExecutionException {
    if (manager == null) {
      throw new IllegalStateException("No ScalarDB transaction manager for the metadata table");
    }
    DistributedTransaction tx;
    try {
      tx = manager.begin(credentials());
    } catch (TransactionException e) {
      throw failed(e);
    }
    try {
      R result = body.run(tx);
      tx.commit();
      return result;
    } catch (TransactionException e) {
      rollback(tx);
      throw failed(e);
    } catch (RuntimeException e) {
      rollback(tx);
      throw e;
    }
  }

  private static void rollback(DistributedTransaction tx) {
    try {
      tx.rollback();
    } catch (TransactionException | RuntimeException ignored) {
      // the failure that led here is what the caller needs to see
    }
  }

  private List<Result> scan(String namespace, String table) throws ExecutionException {
    DistributedTransactionManager m = manager;
    if (m == null) {
      return Collections.emptyList();
    }
    List<Result> rows =
        asFrontend(
            () -> {
              try {
                return m.scan(
                    Scan.newBuilder()
                        .namespace(NAMESPACE)
                        .table(TABLE)
                        .partitionKey(Key.ofText("full_table_name", namespace + "." + table))
                        .attributes(credentials())
                        .build());
              } catch (TransactionException e) {
                throw failed(e);
              }
            });
    return rows == null ? Collections.emptyList() : rows;
  }

  private static List<Result> rows(DistributedTransaction tx, String full)
      throws TransactionException {
    return tx.scan(
        Scan.newBuilder()
            .namespace(NAMESPACE)
            .table(TABLE)
            .partitionKey(Key.ofText("full_table_name", full))
            .build());
  }

  private Map<String, String> credentials() {
    if (attributes == null) {
      throw new PgException.Argument(
          "55000",
          "the frontend's metadata table needs its service user: set"
              + " scalar.db.postgres.metadata_password (CREATE FRONTEND METADATA TABLES, run as a"
              + " superuser, prints it)");
    }
    return attributes;
  }

  private ExecutionException failed(TransactionException e) {
    return new ExecutionException(
        "the frontend's metadata in " + NAMESPACE + ": " + e.getMessage(), e);
  }

  private static UpsertBuilder.Buildable upsert(String full, String column) {
    return Upsert.newBuilder()
        .namespace(NAMESPACE)
        .table(TABLE)
        .partitionKey(Key.ofText("full_table_name", full))
        .clusteringKey(Key.ofText("column_name", column));
  }

  private static Upsert copy(String full, String column, Result row) {
    UpsertBuilder.Buildable b =
        upsert(full, column)
            .textValue("sql_type", row.getText("sql_type"))
            .intValue("type_precision", integer(row, "type_precision"))
            .intValue("type_scale", integer(row, "type_scale"))
            .intValue("type_length", integer(row, "type_length"))
            .textValue("encoding", row.getText("encoding"))
            .textValue("data_type", row.getText("data_type"))
            .textValue("created_by", row.getText("created_by"));
    if (row.contains(DEFAULT_COLUMN)) {
      b.textValue(DEFAULT_COLUMN, row.getText(DEFAULT_COLUMN));
    }
    return b.build();
  }

  private static Delete delete(String full, String column) {
    return Delete.newBuilder()
        .namespace(NAMESPACE)
        .table(TABLE)
        .partitionKey(Key.ofText("full_table_name", full))
        .clusteringKey(Key.ofText("column_name", column))
        .build();
  }

  @Nullable private static Integer integer(Result row, String column) {
    return row.isNull(column) ? null : row.getInt(column);
  }

  private static Map<String, Object> property(String name, String value) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("property", name);
    row.put("value", value);
    return row;
  }
}

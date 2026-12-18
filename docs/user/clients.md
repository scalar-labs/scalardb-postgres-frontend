# Clients and tools

The frontend speaks the PostgreSQL wire protocol, version 3, so PostgreSQL's drivers and tools connect to it
as they connect to PostgreSQL. This page lists the clients that have been tested and what to know about each.

## Connecting

Connect as you would connect to PostgreSQL, with the following values:

| Setting | Value |
|---------|-------|
| Host and port | The ScalarDB Cluster node's address and `scalar.db.postgres.port` (`5432` by default). With Kubernetes, the address of a Service in front of the nodes. |
| Database | A ScalarDB namespace. The client sees it as the schema `public`. |
| User and password | A ScalarDB Cluster user, with authentication enabled. For details, see [Security](security.md). |
| TLS | Required with authentication enabled. Use `sslmode=verify-full` in production. |

For example, the JDBC URL for the namespace `sales` is the following:

```text
jdbc:postgresql://pg.example.com:5432/sales?sslmode=verify-full&sslrootcert=/path/to/ca.pem
```

### In the same process

A Java application that embeds the frontend's engine can serve its own pgJDBC connections in its own
process, without opening a TCP port. No other process can then reach the engine, so the application needs
no authentication or TLS between itself and the engine. Create the server without a port, register it under
a name, and name it in the JDBC URL:

```java
PostgresServer server = new PostgresServer(transactionManager, transactionAdmin);
server.configure(scalarDbProperties);
InProcessSocketFactory.register("app", server);

Connection connection = DriverManager.getConnection(
    "jdbc:postgresql://localhost/sales"
        + "?socketFactory=com.scalar.db.frontend.postgres.InProcessSocketFactory"
        + "&inProcessServer=app",
    "app_user", "");
```

The host and port in the URL are not used. Connection pools and frameworks such as Spring Data JDBC take
the same URL. The application builds the ScalarDB properties itself, so it must also set the ones that
the frontend needs, above all the three `scalar.db.cross_partition_scan` properties; without them, a
query that does not specify a table's partition key fails. For the list, see
[ScalarDB properties that matter](configuration.md#scalardb-properties-that-matter).

The following points apply to these sessions:

- Without an authenticator, which is the case with ScalarDB itself rather than ScalarDB Cluster, every
  session runs with the access of the ScalarDB user that the transaction manager is configured with. With
  an authenticator that the application sets, sessions log in with a password, as over TCP, but TLS is not
  required of them, even with `scalar.db.postgres.ssl.require=true`, which applies to TCP clients.
- The sessions count against `scalar.db.postgres.max_connections`. Cancelling a statement and
  `pg_stat_activity` work as over TCP; `pg_stat_activity` shows no client address, as PostgreSQL does
  for a Unix-socket client.
- `close()` on the server ends its sessions and its registration.

A server created with a port, as the standalone server is, also accepts these sessions once registered.

## Tested clients

The following drivers, ORMs and tools have been tested against the frontend. Each driver ran a typical
application session: connecting, reading the schema, creating a table, inserting with parameters, querying,
updating, deleting and running a transaction.

| Client | Status |
|--------|--------|
| psql | Works, including the describe commands (`\d`, `\dt`, `\di`, `\du`, `\dp` and the rest). |
| pgjdbc (PostgreSQL JDBC driver) | Works, including `DatabaseMetaData` for tables, columns, primary keys, indexes and type information. |
| psycopg 3 (Python) | Works. |
| SQLAlchemy 2 (Python) | Works, including declarative models and reflection. See [Reading rows that the transaction wrote](#reading-rows-that-the-transaction-wrote). |
| node-postgres (Node.js) | Works. |
| Sequelize 6 (Node.js) | Works, including `sync` and `describeTable`. See [Reading rows that the transaction wrote](#reading-rows-that-the-transaction-wrote). |
| pgx v5 (Go) | Works, with parameters and results in binary format. |
| pg and ActiveRecord 7 (Ruby) | Works, with primary keys that the application supplies and timestamps declared with `precision: 3`. See [Timestamps](#timestamps). |
| Npgsql (.NET) | Works, including prepared statements on pooled connections. |
| Entity Framework Core 10 (.NET) | Works, with `Guid` primary keys, which EF Core generates, or keys that the application supplies, and timestamps declared with `HasPrecision(3)`. `ExecuteUpdate` and `ExecuteDelete` with a filter on anything but the key fail while the key column's name isn't lower case, which EF Core's default naming (`"Id"`) makes it (#45); map the key to a lower-case name, such as with `HasColumnName("id")`. See [Timestamps](#timestamps) and [Reading rows that the transaction wrote](#reading-rows-that-the-transaction-wrote). |
| Spring Data JDBC, Spring Data JPA (Hibernate 6) and MyBatis 3 (Java) | Work, with primary keys that the application supplies, such as `@GeneratedValue(strategy = GenerationType.UUID)`. Hibernate's `ddl-auto=update` creates tables. See [Reading rows that the transaction wrote](#reading-rows-that-the-transaction-wrote). |
| Prisma 6 | `prisma db pull` reads the schema. |
| DBeaver 26 | Browses tables, columns, keys and indexes, and edits rows in the data grid. |
| Flyway 13 | Migrates, also from several instances at once. A failed migration needs a manual cleanup; see [Schema migrations](#schema-migrations). |
| BenchBase | Runs TPC-C with two small patches: one for a catalog query, one that reorders two statements to avoid reading rows the transaction wrote. See `bench/tpcc/README.md`. |

pgAdmin and DataGrip have not been tested.

<!-- TODO: Add Liquibase once tested. -->

## What to know

### Reading rows that the transaction wrote

Within a transaction, ScalarDB refuses a scan over records that the transaction has already written, and the
error message contains `DB-CORE-10106`. ORMs trigger this when they insert rows and then query the same
table in one transaction, such as SQLAlchemy's `create_all` followed by an insert and a select, or a Sequelize
transaction that reads back what it wrote. Hibernate flushes pending inserts before a query in the same
transaction, so a JPQL query after `save` fails the same way. Read by primary key, use `RETURNING`, or commit before the query.
For details, see [Transactions](transactions.md#reading-rows-that-the-transaction-wrote).

### Schema migrations

DDL takes effect immediately and is not undone by `ROLLBACK`, so a migration that fails halfway leaves the
changes made before the failure. The rows it wrote are rolled back, but not the tables, columns and indexes
it created.

Flyway runs each migration in one transaction on PostgreSQL and expects a failure to leave no trace. After a
migration fails, its DDL is still in effect, but `flyway_schema_history` has no row for it. `flyway repair` finds no failed migration, and `flyway migrate` runs the migration again from
the start, failing on what is already there, such as `42P07` for a table that exists. To recover, undo the
migration's DDL by hand, such as with `DROP TABLE`, fix the migration, and run `flyway migrate` again. Writing
`CREATE TABLE IF NOT EXISTS`, or giving each DDL statement a migration of its own, makes a rerun safe.

ScalarDB caches table metadata, so a migration tool that changes a table and
then uses it needs `scalar.db.metadata.cache_expiration_time_secs` set to 5 seconds or less; for details, see
[Configuration](configuration.md#scalardb-properties-that-matter). `ALTER TABLE` supports only `ADD COLUMN`,
`RENAME COLUMN`, and `ADD PRIMARY KEY` on a table created without one in the same session.

### Generated values and defaults

`serial` columns do not generate values. ORMs that rely on the database to assign IDs, such as an
auto-increment primary key, need the application to supply them instead, for example as UUIDs. A column
`DEFAULT` without columns or subqueries in it, such as a constant or `now()`, fills an omitted column, as in
PostgreSQL.

### Timestamps

Timestamps keep milliseconds, and a value with a finer fraction is refused unless the column is declared
`timestamp(3)`, which rounds it. ORMs that stamp the current time send microseconds, such as Rails'
`created_at` and `updated_at`: declare those columns with `precision: 3`, or with `HasPrecision(3)` in
Entity Framework Core. For details, see
[SQL reference](sql-reference.md).

### Decimal columns

ORMs often declare decimal columns with a large precision, such as Prisma's `Decimal`, which is
`DECIMAL(65,30)`, or Rails' `decimal` without options. Such columns are exact, but every condition on them
runs in the frontend. Declare a precision of 18 or less, such as `@db.Decimal(12,2)` in Prisma or
`precision: 12, scale: 2` in Rails, for columns that queries filter on.

### Passwords

The frontend asks clients for a password in clear text, inside TLS. libpq's `require_auth=scram-sha-256`
refuses that; use `require_auth=password` if you set it. psql's `\password` is refused; use
`ALTER USER ... PASSWORD` instead.

### Result metadata

A query result does not say which table its columns come from (`ResultSetMetaData.getTableName` in JDBC is
empty). Tools that rely on it to edit rows in a result grid treat the grid as read-only. DBeaver finds the
table from the query instead.

### Connection lifetime

With authentication enabled, a session ends when its login token expires (one day by default). Set your
connection pool's maximum lifetime below `scalar.db.cluster.auth.auth_token_expiration_time_minutes`.

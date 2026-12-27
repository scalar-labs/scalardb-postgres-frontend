# Operations

This page covers what is specific to running the PostgreSQL frontend in ScalarDB Cluster nodes: how client
connections spread over the nodes, how to size the frontend's limits, how to see what sessions are doing,
how to upgrade, and how to troubleshoot common errors. For deploying, scaling, monitoring and upgrading the
ScalarDB Cluster nodes themselves, see the ScalarDB Cluster documentation.

## Connections across nodes

Each ScalarDB Cluster node with `scalar.db.postgres.enabled=true` runs its own frontend on
`scalar.db.postgres.port`. A PostgreSQL connection stays on the node that it connected to for its whole life,
and that node runs all of the session's statements itself.

PostgreSQL connections usually last a long time, because applications keep them in connection pools.
Connections therefore spread over the nodes only as well as new connections do. Put a load balancer or a
Kubernetes Service in front of the nodes' PostgreSQL port, and set your connection pool's maximum connection
lifetime, for example to 30 minutes, so that connections move to nodes that were added later.

<!-- TODO: Document the Helm chart's values for the PostgreSQL port and Service once the chart supports them. -->

When a node stops, such as during scale-in or a rolling restart, its sessions end, and a transaction open on
it is not committed. Applications reconnect through the pool and retry, as they would after a PostgreSQL
restart.

<!-- TODO: Update once the node waits for open sessions when it is decommissioned. -->

## Sizing the limits

The frontend shares the node's memory with ScalarDB Cluster. Three properties limit what one node's frontend
can take:

- **`scalar.db.postgres.max_connections`** (100 by default) limits the sessions per node. The total across the
  nodes must cover the connection pools of every application instance. A connection beyond the limit fails
  with SQLSTATE `53300`.
- **`scalar.db.postgres.max_rows_in_memory`** (one million by default) limits the rows that one sort,
  aggregate, window or join input holds. Several sessions can each hold that many rows at once, so lower it
  if queries that sort or group large tables run concurrently. A query beyond the limit fails with SQLSTATE
  `54000`.
- **`scalar.db.postgres.max_rows_per_write_ceiling`** caps how far a session may raise
  `scalardb.max_rows_per_write` (10,000 rows by default). Set it to keep any session from writing an unlimited
  number of rows in one statement.

For the properties, see [Configuration](configuration.md#properties-of-the-frontend).

## Seeing what sessions do

`pg_stat_activity` lists the sessions of the node that you are connected to, with their user, client address,
state and current query. As in PostgreSQL, another user's query and state are shown only to a superuser.
`pg_backend_pid()` returns the session's own ID. A client's cancel request (Ctrl+C in psql,
`Statement.cancel()` in JDBC) and `statement_timeout` stop a running statement with SQLSTATE `57014`.
`pg_cancel_backend()` and `pg_terminate_backend()` are not supported.

Sessions on other nodes are not listed. Nothing waits for a lock, so `pg_locks` does not exist and
`pg_blocking_pids()` always returns an empty array.

To see where a slow query spends its time, run it with `EXPLAIN ANALYZE`, which shows the rows and the
ScalarDB reads of each operation. For details, see
[Designing tables and queries](schema-and-queries.md#check-a-query-with-explain).

The frontend logs a statement that fails at the `INFO` level, in the node's log.

## Changing tables in production

ScalarDB caches table metadata for `scalar.db.metadata.cache_expiration_time_secs` (60 seconds by default) in
every node and does not refresh it after DDL. For that long after `ALTER TABLE`, `DROP TABLE` or an index
change, statements on other nodes use the old definition. Set the same value on every node. A short value,
such as 1 second, makes changes visible quickly, as migration tools need, but makes every node read table
metadata from the backing database more often: about three reads per table in use per expiry.

## Starting with imported tables

### Data types

An import gives each column a ScalarDB type, and the frontend shows that type, not the one the backing
database declares. It keeps declarations such as `varchar(20)` only for columns created through the frontend
([type-encoding.md](../type-encoding.md)). `CREATE FRONTEND METADATA TABLES` does not add them for imported
columns, and `ALTER COLUMN ... TYPE` is refused. Columns that you add to an imported table through the frontend
do keep their declared types.

For tables imported from PostgreSQL:

| Column in the database | Clients see |
|---|---|
| `smallint`, `integer` | `integer` |
| `bigint` | `bigint` |
| `real`, `double precision` | the same |
| `char(n)`, `varchar(n)`, `text` | `text` |
| `boolean`, `bytea`, `date`, `time` | the same |
| `timestamp(p)`, `timestamptz(p)` | `timestamp`, `timestamptz` |
| `numeric`, `uuid`, `json`, `jsonb`, `timetz`, arrays | ScalarDB refuses to import the table |

Other databases have their own mappings. On Oracle, for example, `NUMBER(p,s)` with a scale and up to 18 digits
is imported as DOUBLE, so clients see `double precision` and arithmetic on it is not exact.

Check these before you import:

- **Timestamps finer than a millisecond.** The import succeeds, but every query that reads such a value fails
  (`DB-CORE-10161`, or `DB-CORE-10163` for `timestamptz`), because ScalarDB keeps milliseconds: one such row
  fails a scan of the whole table. PostgreSQL's `now()` normally produces microseconds. This finds the affected
  rows:

  ```sql
  SELECT count(*) FROM orders WHERE created_at <> date_trunc('milliseconds', created_at);
  ```

  `ALTER TABLE orders ALTER COLUMN created_at TYPE timestamp(3)` (`timestamptz(3)` for a `timestamptz` column),
  run in PostgreSQL, rounds the stored values and those that other applications write later. It discards the
  microseconds and locks the table while it runs.
- **Lengths and ranges.** The frontend does not check the `n` of `varchar(n)` or the range of `smallint`. The
  database still does, so the write fails there, with the database's own SQLSTATE and message. Inside `BEGIN`,
  that is at `COMMIT`, not at the statement.
- **`char(n)`.** Clients see `text`, so the padding spaces appear in results and count in comparisons:
  in a `char(5)` column holding `ab`, `SELECT c = 'ab'` is false.

### Text collation

ScalarDB compares text in Unicode code point order. ScalarDB 3.20.2 and later declare a binary collation on
every TEXT column that they create, so their tables match. A table imported into ScalarDB keeps its columns'
collation, as does a table created before 3.20.2 or with `scalar.db.jdbc.column_collation.enabled=false`. Most
databases' default collations order text differently, and on MySQL, MariaDB and SQL Server they also treat
`a` and `A` as equal. The frontend refuses to start on such a column, because the database and ScalarDB would
answer the same query differently (see [LIMITATIONS.md](../../LIMITATIONS.md)).

When it refuses, the frontend logs at the `ERROR` level, for each problem, the statement or step that fixes
it. It runs none of them. Before you run them, consider these effects:

- Other applications that use the same tables then see code point order, and on MySQL, MariaDB and SQL Server
  case-sensitive and accent-sensitive comparisons: `WHERE name = 'smith'` no longer finds `'Smith'`.
- Changing a column takes a lock on the table for the duration. Run it in a maintenance window.
- Converting to a binary collation never creates duplicate keys, because binary equality is stricter than
  any other collation's. You can convert back with the same statement and the old collation.

What to do, by database:

| Database | What the log shows | Notes |
|---|---|---|
| PostgreSQL | `ALTER TABLE ... ALTER COLUMN ... TYPE <same type> COLLATE "C"` | Rebuilds the column's indexes. Fails if a view depends on the column, as a ScalarDB virtual table does on its sources: drop the view, run the statement, and create the view again from its saved definition (`pg_get_viewdef`). |
| MySQL, MariaDB | `ALTER TABLE ... MODIFY <column> <same type> CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin <same nullability>`; `utf8mb4_nopad_bin` on MariaDB | Copies the table. A `utf8mb3` key column longer than 768 characters exceeds the 3,072-byte index limit as `utf8mb4`. |
| SQL Server | The collation to declare, `Latin1_General_100_BIN2_UTF8` | Drop the primary key, indexes and foreign keys on the column, run `ALTER TABLE ... ALTER COLUMN <column> <same type> COLLATE Latin1_General_100_BIN2_UTF8 <same nullability>`, and recreate them. |
| Oracle | `-Duser.language=en` when a column follows the session's sort | The Oracle driver sets the session's `NLS_SORT` from the JVM's locale. Start the frontend with an English locale and the columns sort as `BINARY`, without a table change. A column declared with its own collation needs `MAX_STRING_SIZE=EXTENDED` and `ALTER TABLE ... MODIFY <column> COLLATE BINARY`. |
| SQLite | The collation to declare, `BINARY` | SQLite cannot alter a column: create the table again with `COLLATE BINARY`, copy the rows, and rename it. |

For a MySQL or MariaDB column the log marks as not plain, one with a default, a generation expression, a
comment or an extra attribute, declare the collation by hand: `MODIFY` restates the whole column, and the
frontend does not write one that could drop an attribute. The same holds on any database for a namespace,
table or column whose name has characters other than letters, digits, `_` and `$`: write that statement by
hand, quoting the name as the database requires.

Some problems are database-wide, and no table change fixes them. The frontend then lists no column statements: fix the database, restart, and it lists the columns that still need a change.

- PostgreSQL: an encoding other than `UTF8`. Create a database with `ENCODING 'UTF8'` and reload the data.
- SQL Server: a default collation that is not UTF-8. ScalarDB sends text in the database's code page, so
  characters outside it become `?` whatever the column's collation. Change it with `ALTER DATABASE ... COLLATE
  Latin1_General_100_CI_AS_SC_UTF8`, which needs exclusive access to the database.
- Oracle: a database character set other than `AL32UTF8`. Migrate the character set.
- Db2: a database collation other than `IDENTITY`. Create the database again with `IDENTITY` and reload the
  data.

If you cannot change the tables yet, set `scalar.db.postgres.backend_collation_check=false`. The frontend then
starts, and queries that compare text in those columns by range, by sort order or, on case-insensitive
collations, by equality can return wrong results.

## Upgrading

The first time that you enable the frontend, connect as a superuser once and run `CREATE FRONTEND METADATA
TABLES`. The nodes need no new configuration and no restart: the frontend reads and writes the table under
the node's own authority.

Before upgrading, read the release's entry in [CHANGELOG.md](../../CHANGELOG.md): a change that needs you to
act is marked `[BREAKING]`.

## Troubleshooting

### A connection fails with 28P01

The user name or password is wrong, or the user does not exist in ScalarDB Cluster. The frontend waits one
second before it answers. Check the user with `\du` as a superuser.

### The node warns that clients log in without a password

`scalar.db.postgres.auth` asks for `userpass` or `oidc_jwt`, but `scalar.db.cluster.auth.enabled` is not
`true`, so the frontend trusts every connection. Enable ScalarDB Cluster's authentication, or remove the
property.

### A connection fails with 28000 before the password is asked for

The client stated with `scalardb.auth` a kind of secret that `scalar.db.postgres.auth` does not allow, or
an unknown kind. Remove the option or correct it.

### A connection fails because TLS is required

With authentication enabled, the frontend refuses connections without TLS. Connect with `sslmode=require` or
`sslmode=verify-full`.

### A connection fails with 53300

The node already has `scalar.db.postgres.max_connections` sessions. Lower the connection pool sizes, add
nodes, or raise the limit.

### A statement fails with 55000

The frontend's metadata table is missing. Run `CREATE FRONTEND METADATA TABLES` as a superuser. On a
standalone server with authentication, the cause can also be a missing `scalar.db.postgres.metadata_password`;
see [Security](security.md#the-frontends-metadata-table).

### A statement fails with 42501

The user lacks a privilege that the statement needs. The error message names the missing ScalarDB privilege.
Grant it, as described in [Security](security.md#privileges).

### A statement fails with 40001

The transaction conflicted with another one. Retry the whole transaction. For details, see
[Transactions](transactions.md#retry-on-40001).

### A statement fails with 54000

A sort, aggregate, window or join input needed more rows than `scalar.db.postgres.max_rows_in_memory`.
Narrow the query with a key, an index or `LIMIT`.

### A query fails because a cross-partition scan is not enabled

A query that does not fix a table's partition key needs a cross-partition scan. Set
`scalar.db.cross_partition_scan.enabled`, `filtering.enabled` and `ordering.enabled` to `true` on the nodes.

### A statement fails with DB-CORE-10106

The error has SQLSTATE `0A000` (feature not supported). The transaction scanned records that it had already written. Read by primary key, read before writing, or use
`RETURNING`. For details, see [Transactions](transactions.md#reading-rows-that-the-transaction-wrote).

### A new column is missing, or an insert into it fails

The table's metadata is still cached on the node that ran the statement. Wait for
`scalar.db.metadata.cache_expiration_time_secs` to pass, or set it lower on every node.

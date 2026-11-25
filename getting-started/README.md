# Getting started: ScalarDB through the PostgreSQL frontend

The frontend speaks the PostgreSQL wire protocol and runs SQL as ScalarDB transactions, so psql,
the PostgreSQL JDBC driver and other PostgreSQL clients can use ScalarDB. This guide builds the
frontend, starts it on top of ScalarDB on PostgreSQL, loads three tables of 10,000 rows each, and
connects with psql and JDBC. `tour.sql` then shows what the frontend does, section by section.

| File | What |
|---|---|
| `scalardb.properties` | ScalarDB settings for the frontend (ScalarDB on PostgreSQL) |
| `schema.sql` | three tables (`customers`, `items`, `orders`) with ScalarDB partition and clustering keys and two secondary indexes |
| `data.sql` | 10,000 rows per table as multi-row INSERTs; regenerate with `python3 gen_data.py` |
| `tour.sql` | the tour, 15 numbered sections; every statement stands on its own |
| `types.sql` | types ScalarDB lacks (`NUMERIC(p,s)`, `NUMERIC`, `CHAR(n)`, `VARCHAR(n)`, `SMALLINT`): rounding, exact sums, PostgreSQL's errors, pushdown, and what is stored underneath |

## Prerequisites

- **JDK 25** to build the frontend (the build's toolchain) and **Java 17** or
  later to run it: the jar targets Java 17.
- **A PostgreSQL server** to hold ScalarDB's data, with an empty database for it, e.g.
  `createdb scalardb`. Any database ScalarDB supports works; PostgreSQL is used here.
- **psql** (any recent version), and optionally a Java application with the PostgreSQL JDBC driver.

## 1. Build

The frontend builds against ScalarDB `3.21.0-SNAPSHOT`, which the build downloads from ScalarDB's
snapshot repository. To build against your own ScalarDB checkout instead, run
`./gradlew :core:publishToMavenLocal` on its `3` branch first: a core in your local Maven repository wins. Build
the frontend from the root of this repository:

```sh
./gradlew shadowJar
```

This creates `server/build/libs/scalardb-postgres-frontend.jar`, a self-contained jar.

## 2. Configure

Edit `scalardb.properties` in this directory so that it points at your PostgreSQL database:

```properties
scalar.db.storage=jdbc
scalar.db.contact_points=jdbc:postgresql://localhost:5432/scalardb
scalar.db.username=postgres
scalar.db.password=postgres
scalar.db.transaction_manager=consensus-commit
scalar.db.consensus_commit.one_phase_commit.enabled=true
scalar.db.cross_partition_scan.enabled=true
scalar.db.cross_partition_scan.filtering.enabled=true
scalar.db.cross_partition_scan.ordering.enabled=true
```

The three cross-partition scan settings are what let queries without a key work, such as
`SELECT ... WHERE price > 199`.

The same file takes the frontend's own settings, all optional:

| Property | Default | What it does |
|---|---|---|
| `scalar.db.postgres.listen_address` | every interface | The one address to listen on, such as `127.0.0.1` |
| `scalar.db.postgres.max_connections` | `100` | Sessions at once; one more is refused with `53300`, as in PostgreSQL |
| `scalar.db.postgres.max_rows_per_write_ceiling` | none | The most a client may raise `scalardb.max_rows_per_write` to; `0` (no cap) and higher values are refused with `42501` |
| `scalar.db.postgres.allow_drop_coordinator_tables` | `false` | Let any session run `DROP COORDINATOR TABLES`; otherwise only a Cluster superuser may (`42501`) |
| `scalar.db.postgres.max_rows_in_memory` | `1000000` | Rows one sort, aggregate, window or join side may hold; past it the statement fails with `54000` |
| `scalar.db.postgres.timing_log_interval` | `0` (off) | For benchmarks: every this many seconds, log how much of the sessions' time went to waiting on ScalarDB and how much to the frontend's own work (parsing, planning, evaluating, encoding) |
| `scalar.db.postgres.ssl.cert`, `scalar.db.postgres.ssl.key` | none | PEM certificate chain and key, to accept TLS |
| `scalar.db.postgres.ssl.require` | `false` | Refuse clients that do not use TLS |

One ScalarDB setting gets a different default from the frontend, unless the file sets it:
`scalar.db.scan_fetch_size` is `1000` (not 10), so a scan fetches 1000 rows per round trip to the
database instead of 10.

The sample file sets `scalar.db.metadata.cache_expiration_time_secs=1`. ScalarDB caches table metadata
for that long (60 s by default) and does not refresh it after DDL. With 5 seconds or less, the frontend
answers `ALTER TABLE`, `DROP TABLE` and index DDL only once the cache has expired, so the next statement,
as a migration tool or ORM sends it, sees the change; each such statement takes that long. With a longer
cache it answers at once, with a NOTICE saying when the change takes effect.

The frontend also enforces fixed limits that protect it from a single client:

| Limit | Value | Past it |
|---|---|---|
| Time from connecting to finishing the startup and login | 60 s | The connection is closed |
| One protocol message | 64 MiB | `08P01`, and the session ends |
| Prepared statements, and portals, per session | 10,000 each | `53000` |
| SQL text and bound values held by a session's prepared statements and portals | 64 MiB | `53000`; close some to make room |
| Regular expression matching (`~`, `SIMILAR TO`, `LIKE`) in one statement, over all its rows | 5 s | `2201B` |

## 3. Start the frontend

From this directory (`getting-started`), give it the properties file and the
port to listen on:

```sh
java -jar ../server/build/libs/scalardb-postgres-frontend.jar scalardb.properties 15432
```

It logs `Listening on port 15432` when it is ready. Leave it running in its own terminal.

If the checkout is in a folder that a sync tool such as Dropbox rewrites, copy the jar elsewhere
first and run the copy: a running jar that gets rewritten fails with class loading errors.

### Or run it in a container

The image holds the frontend on a Java 25 runtime. Build it from the root of this repository:

```sh
./gradlew :server:dockerBuild    # scalardb-postgres-frontend:3.21.0-SNAPSHOT, in the local Docker
```

`./gradlew :server:dockerContext` alone assembles the build context in `server/build/docker`, for
`docker build` or a CI build of other platforms.

Releases are also published as `ghcr.io/scalar-labs/scalardb-postgres-frontend:<version>`, for
`linux/amd64` and `linux/arm64`, signed and with an SBOM ([RELEASING.md](../RELEASING.md)); use that
name in place of `scalardb-postgres-frontend:3.20.0` below to run a released version without building
it.

Mount the properties file at `/scalardb-postgres-frontend/scalardb.properties`. Any value in it may
read the environment as `${env:NAME}`, or `${env:NAME:-default}`, which keeps passwords out of the
file:

```properties
scalar.db.contact_points=jdbc:postgresql://${env:PG_HOST}:5432/scalardb
scalar.db.password=${env:PG_PASSWORD}
```

```sh
docker run -d -p 127.0.0.1:15432:5432 -e PG_HOST=host.docker.internal -e PG_PASSWORD=postgres \
  -v "$PWD/scalardb.properties:/scalardb-postgres-frontend/scalardb.properties:ro" \
  scalardb-postgres-frontend:3.21.0-SNAPSHOT
```

`localhost` inside the container is the container itself: `host.docker.internal` reaches a database
on the host with Docker Desktop. `-p 127.0.0.1:15432:5432` publishes the port on the host's
loopback only: plain `-p 15432:5432` would open it, with no authentication, to the whole network.
The server listens on 5432 in the container, on every interface as a container must, so it logs
the no-authentication warning even then. It runs as uid and gid 201, which Kubernetes'
`runAsNonRoot` accepts. Mount TLS files the same way, readable by uid 201, and point
`scalar.db.postgres.ssl.cert` and `.key` at them. The heap may use 75% of the container's memory,
and running out of it ends the process. Both come from `JAVA_TOOL_OPTIONS`,
together with `--enable-native-access=ALL-UNNAMED`: setting it replaces all three, so repeat the ones
to keep.

## 4. Create the tables and load the data

In another terminal, from this directory:

```sh
psql -h localhost -p 15432 -d demo -f schema.sql -f data.sql
```

The database name in the connection (`demo`) is the ScalarDB namespace. `schema.sql` creates
ScalarDB's coordinator tables (`CREATE COORDINATOR TABLES IF NOT EXISTS`), the frontend's metadata
table (`CREATE FRONTEND METADATA TABLES`) and the namespace if needed, and it drops and recreates the
three tables, so running this step again starts over. For your own schema, run `CREATE FRONTEND
METADATA TABLES` once before the first `CREATE TABLE` that declares `NUMERIC`, `VARCHAR(n)`,
`CHAR(n)`, `SMALLINT`, `JSON` or `JSONB`: the frontend records those declared types there
([docs/type-encoding.md](../docs/type-encoding.md)), and refuses such a column with `55000` until
the table exists. Running it again creates only what is missing. Loading takes 10 to 15 seconds on a local database, longer against a container or a remote one.

Any user name works and no password is asked for: see [Users, encrypted columns and row-level
access](#users-encrypted-columns-and-row-level-access).

## 5. Connect

With psql:

```sh
psql -h localhost -p 15432 -d demo
```

```sql
\dt
SELECT * FROM customers WHERE id = 6509;
EXPLAIN SELECT * FROM customers WHERE id = 6509;
```

`EXPLAIN` shows the ScalarDB operations a statement turns into; here, one Get. Lines that start with
`ScalarDB` (Get, Scan, ScanAll, with their `conditions`) run in the database; every other line (Filter,
Sort, Aggregate, joins) runs in the frontend over the rows those reads return. A condition shown under
Filter rather than in `conditions` could not be handed to ScalarDB, for example because it calls a
function or compares a column ScalarDB stores in another form.

With JDBC (the standard PostgreSQL driver, `org.postgresql:postgresql`):

```java
try (Connection c =
        DriverManager.getConnection("jdbc:postgresql://localhost:15432/demo", "user", "");
    PreparedStatement ps = c.prepareStatement("SELECT name, balance FROM customers WHERE id = ?")) {
  ps.setInt(1, 6509);
  try (ResultSet rs = ps.executeQuery()) {
    while (rs.next()) {
      System.out.println(rs.getString("name") + " " + rs.getDouble("balance"));
    }
  }
}
```

Transactions work as usual: `setAutoCommit(false)`, then `commit()` or `rollback()`.

## 6. Take the tour

Open psql and paste from `tour.sql`, or run it all with `psql -h localhost -p 15432 -d demo -f tour.sql`.
`\timing on` is its first line.

1. psql's `\dt`, `\d`, `\di` answered from ScalarDB metadata
2. a point read is one ScalarDB Get (`EXPLAIN` shows the operations)
3. one partition in clustering order, with range, ORDER BY and LIMIT pushed down
4. a secondary index, with the other conditions pushed to ScalarDB
5. a cross-partition scan, with the conditions pushed down
6. `IN` on the key becomes lookups; `OR` on one table is pushed down as a disjunction
7. a lookup join by key, and a LEFT JOIN feeding an aggregate
8. aggregates, GROUP BY, HAVING, DISTINCT
9. expressions, CASE, subqueries, a CTE, UNION
10. INSERT ... RETURNING, UPDATE by key and by scan, UPSERT, DELETE
11. a write over the row cap (10,000 by default) is refused; `SET scalardb.max_rows_per_write = n`
    changes it for the session (`0` for no limit, `SHOW` and `RESET` work as for other settings)
12. transactions: COMMIT, ROLLBACK, the aborted state after an error, `BEGIN READ ONLY`
13. `EXPLAIN ANALYZE` with rows and ScalarDB reads per operator
14. `$1` parameters bound with psql's `\bind`, and `current_user` / `current_catalog`
15. cleanup of the rows the tour inserted

Sections 11 and 12 show errors on purpose: the refused write, a statement on a missing table, and
the statement after it that the aborted transaction ignores.

## A conflict, with two psql windows

ScalarDB aborts a transaction whose rows another transaction changed first. The frontend reports
it as SQLSTATE 40001 (serialization failure), which applications retry.

```sql
-- window A                                        -- window B
BEGIN;
UPDATE customers SET balance = 1 WHERE id = 5;
                                                   BEGIN;
                                                   UPDATE customers SET balance = 2 WHERE id = 5;
                                                   COMMIT;
COMMIT;   -- fails: the row changed under A
```

## Users, encrypted columns and row-level access

This server trusts every connection: it has no users, and every client has the full access of the
ScalarDB user in the properties file. Logging clients in as ScalarDB Cluster users, with Cluster's
privileges, encryption and attribute-based access control (ABAC) applied to what they run, needs the
frontend inside a ScalarDB Cluster node: see [docs/user/quick-start.md](../docs/user/quick-start.md)
and [docs/user/security.md](../docs/user/security.md).

## Limitations to know

What the frontend refuses, announces with a `NOTICE`, or does differently from PostgreSQL is listed
in [LIMITATIONS.md](../LIMITATIONS.md).

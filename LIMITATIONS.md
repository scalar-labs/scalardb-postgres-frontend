# Limitations to know

The rule the frontend follows: what it cannot do raises an error, and what it accepts but cannot fully
honor is announced with a `NOTICE`. It does not silently return a different result from PostgreSQL,
except in the cases gathered under [Results that can differ without an error](#results-that-can-differ-without-an-error)
at the end of this section.

- **Authentication only in a ScalarDB Cluster node.** With `scalar.db.postgres.auth` set to `auto`,
  `userpass` or `oidc_jwt` on a node ([docs/user/security.md](docs/user/security.md)), clients log in as
  Cluster users over TLS, every
  call of the session runs as that user, and Cluster enforces privileges (`42501`). The password crosses
  the wire in clear text inside TLS, as PostgreSQL itself does for LDAP and RADIUS, because Cluster must
  see it; libpq's `require_auth=scram-sha-256` refuses that. The standalone server has no user store:
  it trusts every connection and `current_user` echoes the name the client gave. With
  authentication on, the catalog lists every table whatever the user's privileges, by design: PostgreSQL
  does the same, and reading the data is what fails. `\du`, `\drg` and `\dp` list Cluster's users, roles
  and grants, but `\dp` shows only what has a PostgreSQL table privilege letter (not `CREATE`, `DROP` or
  `ALTER`), merges namespace grants into each table's, names `scalardb` as every grantor, and costs
  Cluster two calls per grantee and table. Still open: an OIDC session outlives its token and ends with
  `28000` when it expires. A Cluster bug lets an old password keep logging in for up to the token
  lifetime (`scalar.db.cluster.auth.auth_token_expiration_time_minutes`, a day by default) after `ALTER
  USER ... PASSWORD` or after the user is dropped and re-created, as long as it logged in through this
  frontend process before: shorten that setting on the nodes, or restart the frontend after such a
  change ([details](difftest/cluster-auth/cluster-issue-stale-passwords.md)).
- **Users, roles and privileges are Cluster's.** With authentication on, `CREATE USER`/`ROLE`,
  `ALTER USER`/`ROLE`, `DROP USER`/`ROLE`, `GRANT` and `REVOKE` act on Cluster's users through
  `AuthAdmin`; with `auth=none` they fail with `0A000`. Privileges mean what they mean in ScalarDB
  SQL: `INSERT` and `UPDATE` are one ScalarDB privilege (WRITE) and must be granted and revoked
  together, `UPDATE` and `DELETE` need `SELECT`, and `CREATE`, `DROP` and `ALTER` may be granted on a
  table (`0LP01` otherwise). `GRANT ... ON ALL TABLES IN SCHEMA` is a namespace grant, which also
  covers tables created later; `USAGE` on a schema is accepted and does nothing. A role without
  `LOGIN` is a ScalarDB role, which cannot have a password or be a superuser. psql's `\password`
  sends a client-hashed verifier, which is refused: use `ALTER USER name PASSWORD '...'`. Not
  supported (`0A000`): `PUBLIC`, column privileges, `CASCADE`, `GRANTED BY`, other object kinds than
  tables and schemas, and role options other than `PASSWORD`, `SUPERUSER` and `LOGIN`. Dropping
  several names is not atomic.
- **Encryption and ABAC are Cluster's, and partly outside SQL.** `CREATE TABLE ... WITH (encrypted =
  'a, b')` encrypts columns, but `ALTER TABLE ADD COLUMN` cannot add an encrypted one, and an encrypted
  column cannot be a key, be indexed, be renamed or change type. A condition or sort on an encrypted
  column runs in the frontend, after the read: `WHERE ssn = '...'` alone reads the whole table. ABAC
  policies and user tags are managed with ScalarDB SQL or `AbacAdmin`, not SQL here, and the data tag
  column cannot be filtered or sorted on (`0A000`, Cluster's refusal). Per-statement read and write
  tags (Cluster's `abac-read-tag-*` and `abac-write-tag-*` operation attributes) cannot be set: every
  statement runs with the user's own tags. See [Encrypted columns and row-level
  access](getting-started/README.md#encrypted-columns-and-row-level-access).
- **`COPY` is not supported;** load data with INSERTs.
- **Resource limits PostgreSQL does not have.** A sort, aggregate, window or join side holds its
  rows in memory, so one of them may hold at most a million rows
  (`scalar.db.postgres.max_rows_in_memory`); past that the statement fails with `54000` rather than
  exhausting the memory every session shares. A session may hold at most 64 MiB of prepared
  statements and portals, a statement may spend at most 5 seconds matching regular expressions
  over all its rows, `lpad` and `rpad` may build at most 10 million characters, and a connection
  must finish its startup and login within 60 seconds. The
  [settings table](getting-started/README.md#2-configure) lists them all.
- **Window functions and recursive CTEs** work, except `RANGE`/`GROUPS` frames with offsets,
  `DISTINCT` inside a window aggregate, and a recursive CTE whose body is not
  `anchor UNION [ALL] step`.
- **Key conditions written with arithmetic** (`order_id >= $1 - 20`) are evaluated in the
  frontend instead of being pushed down to ScalarDB.
- **Which key columns are the partition key** is not part of PostgreSQL's catalog: a query
  reads one partition only when it fixes the whole partition key, and scans the table otherwise.
  The table comment says which they are, as `\dt+` and `obj_description(oid, 'pg_class')` show
  (`ScalarDB partition key (w_id, d_id), clustering key (o_id DESC)`). Table sizes are unknown
  and show empty.
- **A catalog query answers the truth or fails.** psql's describe commands (`\l`, `\dn`, `\dt`,
  `\d`, `\di`, `\du`, `\dp` and the rest, with `+`), the drivers' metadata and the ORMs'
  reflection read `pg_catalog` and `information_schema` as the frontend builds them from ScalarDB's
  metadata. A catalog relation the frontend does not have fails with `42P01`, as an unknown table
  does, instead of answering no rows; so do the system views it lacks, such as
  `pg_locks` and `pg_stat_user_tables`. `pg_stat_activity` lists this frontend's sessions, by the
  process ID each was given at connect, which `pg_backend_pid()` returns; as in PostgreSQL, another
  user's session shows its query and state only to a superuser. Its `client_addr` is `text`, there
  being no `inet` type, and without Cluster's users `usesysid` is NULL, as the name a client gives
  is no role. The wait events and transaction IDs are NULL, and `pg_blocking_pids()` is always empty,
  since nothing waits for a lock. These relations exist and are empty,
  because nothing of their kind exists here:

  | Catalog relations | Empty because |
  |---|---|
  | `pg_trigger`, `pg_event_trigger` | no triggers |
  | `pg_rewrite`, `pg_matviews` | no rules or materialized views; the catalog views are built in |
  | `information_schema.triggers`, `sequences`, `referential_constraints` | no triggers, sequences or foreign keys |
  | `pg_policy`, `pg_policies` | no row-level security |
  | `pg_inherits` | no table inheritance or partitions |
  | `pg_enum`, `pg_range` | no enum or range types |
  | `pg_sequence`, `pg_sequences` | no sequences |
  | `pg_extension`, `pg_available_extensions` | no extensions |
  | `pg_publication`, `pg_publication_rel`, `pg_publication_namespace`, `pg_subscription` | no replication |
  | `pg_foreign_data_wrapper`, `pg_foreign_server`, `pg_foreign_table`, `pg_user_mappings` | no foreign data |
  | `pg_ts_config`, `pg_ts_dict`, `pg_ts_parser`, `pg_ts_template` | no text search |
  | `pg_stats`, `pg_statistic_ext` | no statistics are gathered |
  | `pg_amop`, `pg_amproc` | the operator families' members are not exposed |
  | `pg_conversion` | the server encoding is UTF8 only |
  | `pg_auth_members` | no role memberships, unless ScalarDB Cluster's roles have them |
  | `pg_default_acl`, `pg_parameter_acl`, `pg_db_role_setting`, `pg_shdescription`, `pg_prepared_xacts`, `pg_largeobject_metadata` | no such privileges, settings, comments, two-phase transactions or large objects |

  `pg_proc`, `pg_aggregate`, `pg_operator` and `pg_cast` list the functions, operators and casts the
  frontend implements, with PostgreSQL 16's OIDs and descriptions, so `\df`, `\do`, `\dC`, JDBC's
  `getFunctions` and `regproc` see only those; a call outside them fails with `0A000`. `to_char` writes
  timestamps, dates and numbers as PostgreSQL 16 does under an English locale, but not intervals or the
  number patterns `RN`, `EEEE` and `L`, nor a NaN or infinite float (`0A000`); its `TZ` is Java's abbreviation for the zone, which
  for a zone without a common one can differ from PostgreSQL's (`BRT` for `-03`). Functions whose
  results depend on rules the frontend has not ported are refused rather than approximated:
  `regexp_replace` and the other regular-expression functions that return what matched (PostgreSQL's
  engine takes the longest match where Java's takes the first), `to_number`, `sqrt(numeric)`, and
  `make_timestamptz` with a time zone argument. The functions a
  cast or an operator is carried out by, such as `int4(bigint)` and `int4pl`, are not among them, so
  `\dC` shows no function name. The catalog lists itself: the `pg_catalog` and `information_schema`
  relations the frontend has are in `pg_class`, `pg_tables`, `pg_views` and `information_schema.tables`
  with PostgreSQL 16's OIDs, and their columns, as the frontend has them, in `pg_attribute` and
  `information_schema.columns`; they have no indexes or row types here, and a view's definition is
  NULL, since the frontend's views are code. `information_schema`'s domains (`sql_identifier`, ...) are
  in `pg_type`. `pg_collation` lists the collations `COLLATE` accepts, and `pg_depend` how tables, keys
  and indexes depend on each other. `information_schema` views the frontend lacks, such as
  `check_constraints`, `table_privileges` and `element_types`, fail with `42P01`. Database and table
  sizes show empty.
- **The search path decides what is visible.** As in PostgreSQL, `\dt`, `pg_table_is_visible` and
  an unqualified name see only the namespaces on `search_path`. The default path shows the
  connected namespace, as schema `public`; `SET search_path = public, sales` or `\dt sales.*`
  shows another namespace's tables. `$user` stands for the connected namespace, not a namespace
  named after the role. Because `public` names the connected namespace, a ScalarDB namespace
  literally named `public` can be read only by connecting to it.
- **JDBC metadata and DBeaver's PostgreSQL driver read the same catalog.** pgjdbc's
  `DatabaseMetaData` (tables, columns, primary keys, indexes, keywords, type info) and the queries
  DBeaver's PostgreSQL mode sends to connect and browse a table are tested against the frontend,
  and DBeaver 26.2 browses tables, columns, keys and indexes and edits rows in its data grid;
  pgAdmin and DataGrip have not been tried. A result set does not say which table its columns
  come from (`ResultSetMetaData.getTableName` is empty, as for a computed column); DBeaver finds
  the table from the query instead, but a tool that relies on the driver for it treats a result
  grid as read-only.
- **Large sorts and aggregations run in the frontend's memory.** A query that sorts or groups a
  very large table without a key holds all its rows in the frontend.
- **Inside a transaction, a query that scans rows the transaction already wrote fails**
  (`DB-CORE-10106`, SQLSTATE `0A000`). This is a ScalarDB limitation; reads by primary key work.
- **DDL inside a transaction takes effect at once** and is not undone by `ROLLBACK`. A migration tool
  that relies on transactional DDL, as Flyway does on PostgreSQL, keeps no record of a migration that
  failed halfway, while its DDL stays: the DDL is undone by hand before the migration runs again
  (`docs/user/clients.md`).
- **DDL on an existing table takes effect only when ScalarDB's table metadata cache expires.** ScalarDB
  caches table metadata for `scalar.db.metadata.cache_expiration_time_secs` (60 s by default) and does
  not refresh it after DDL, so for that long after `ALTER TABLE`, `DROP TABLE` or an index change,
  statements use the old definition: an insert into a new column fails with `DB-CORE-10017`. The
  statement answers with a NOTICE saying so. Migration tools and ORMs that use a change on the next
  statement need the cache set to 5 s or less (the sample configuration sets 1); the frontend then
  answers such DDL only after the cache has expired, which takes that long per statement. A short
  cache also costs database load: ScalarDB rereads each table's metadata about three times per
  expiry in every frontend process and Cluster node, and the frontend reads it once more to notice
  DDL from other processes, so 1,000 tables in use at 1 s are a few thousand metadata queries per
  second per process.
- **Against ScalarDB Cluster, the nodes' metadata cache must be as short as the frontend's.** The nodes
  run the reads and writes with their own cache, so after `ALTER TABLE` on an existing table they keep
  using the old columns (`DB-CORE-30040`, column not found) until it expires; set
  `scalar.db.metadata.cache_expiration_time_secs` to the same value on the nodes and the frontend.
- **`SAVEPOINT` is accepted, but `ROLLBACK TO SAVEPOINT` works only while nothing was written
  since the savepoint.** After a write it fails, and that error aborts the whole transaction, so
  the writes before the savepoint are lost too when the transaction ends.
- **`UPDATE` of a primary-key column** deletes the row under its old key and inserts it under the
  new one, in the statement's transaction (ScalarDB cannot change a key in place). A new key that
  another row has, or that another row of the same statement moves to or from (`SET id = id + 1`
  over adjacent keys), fails with `23505`: PostgreSQL's outcome there depends on the order it
  updates the rows in, and it often fails too. `ON CONFLICT DO UPDATE SET` on a key column is
  refused.
- **Constraints other than the primary key are not enforced.** `NOT NULL` on non-key columns,
  `UNIQUE`, `CHECK` and `REFERENCES` are accepted by `CREATE TABLE` with a `NOTICE`
  (visible in psql and as a driver warning) and then ignored: violating rows are stored.
  `serial` columns do not generate values.
- **Column defaults are kept by the frontend.** A `DEFAULT` in `CREATE TABLE` is recorded, as
  written, in the column's row of `scalardb_postgres_frontend.column_types`, and `INSERT` (also
  `INSERT ... SELECT`, `ON CONFLICT` and `MERGE`) and `SET col = DEFAULT` evaluate it for each row.
  It must be an expression without columns or subqueries, such as a constant or `now()`, and it
  is shown as written by `information_schema.columns.column_default` and `pg_get_expr` (PostgreSQL
  adds casts, as `'x'::text`). Other ScalarDB clients do not see defaults, and a frontend release
  without them leaves such a column unwritable rather than filling it with `NULL`. A deployment
  whose metadata table predates defaults runs `CREATE FRONTEND METADATA TABLES` again to add its
  `column_default` column, and then restarts every frontend process before declaring one.
  ScalarDB caches table metadata (`scalar.db.metadata.cache_expiration_time_secs`, 60 seconds by
  default, never expiring with `-1`), and until a process sees the new column it refuses
  `CREATE TABLE` with a `DEFAULT` and inserts `NULL`, without an error, where a default belongs.
- **A table without a primary key lasts only until its session adds one.** ScalarDB tables need a
  key, so `CREATE TABLE` without one is kept in the session, with a `NOTICE`, and created when
  `ALTER TABLE ... ADD PRIMARY KEY` names its key, as Flyway creates its history table. Until then
  other sessions do not see it, any statement on it in its session fails with `0A000`, and it is
  gone when the session ends;
  `DROP TABLE` drops it. `ADD PRIMARY KEY` on a table that exists is refused (`0A000`).
- **Declared types are recorded in the frontend's metadata table** (`docs/type-encoding.md`): `CHAR(n)`,
  `VARCHAR(n)`, `SMALLINT`, `NUMERIC`, `JSON`, `JSONB` and `UUID` keep their declaration and PostgreSQL's rules for it
  (`amount NUMERIC(10,2)` is a ScalarDB `BIGINT` column `amount` holding cents, and a row in
  `scalardb_postgres_frontend.column_types` saying so). The table is created once with `CREATE FRONTEND
  METADATA TABLES`; until then such a declaration is refused (`55000`). With Cluster authentication the
  frontend reads and writes it under its own authority: a node's, or in the standalone server as a service
  user whose password is the `scalar.db.postgres.metadata_password` property. Other ScalarDB clients see the
  stored values (1990, not 19.90) unless they read that table. A
  column's type cannot be changed afterwards
  (`ALTER COLUMN ... TYPE` is refused with `0A000`; RENAME COLUMN keeps the type). Columns created by an
  earlier release keep their plain ScalarDB types. A modifier PostgreSQL itself rejects
  (`VARCHAR(10485761)`, `CHAR(0)`, `NUMERIC(1001)`) is refused with `22023`. Known differences for
  `CHAR(n)`: it is stored without its padding and padded back when a column is returned as such, so
  `octet_length`, `concat` and `to_json` see no padding, and a value passed through an aggregate,
  expression or `UNION` (`max(c)`, `COALESCE(c, 'x')`) comes back unpadded; a parameter declared `text`
  compares with it as if it were untyped, ignoring trailing spaces.
- **`NUMERIC` and `DECIMAL` are exact, with two limits** (`docs/type-encoding.md`). Up to 18 digits
  (15 on Cosmos DB, object storage and in Cluster mode) a column is a scaled `BIGINT`, which cannot
  hold `NaN` (`0A000`). Without a precision, or with more digits, it is stored as text: every
  comparison, `ORDER BY` and `GROUP BY` on it runs in the frontend rather than in the database, so a
  filter on it reads the whole partition or table, and it cannot be a key or index column (`0A000`,
  naming the fix: declare `NUMERIC(p,s)` with p up to 18). ORMs often declare such columns by default:
  Prisma's `Decimal` is `DECIMAL(65,30)` and Rails' `decimal` without options is `NUMERIC`; give them a
  precision of 18 or less (`@db.Decimal(12,2)`, `precision: 12, scale: 2`) where a filter on the column
  should be pushed down. Columns created before this release stay `double precision`. This changes
  earlier releases' behaviour: `id NUMERIC PRIMARY KEY` and `id NUMERIC(20) PRIMARY KEY`, which used to
  be accepted as `double precision`, are now refused.
- **`TIMESTAMP` and `TIMESTAMPTZ` keep milliseconds, not microseconds,** which is ScalarDB's
  precision: writing a value with a finer fraction fails with `0A000` (a comparison with one is exact),
  and `CREATE TABLE` says so with a `NOTICE` unless the column is declared `TIMESTAMP(3)` or coarser,
  which rounds on write as PostgreSQL does. `now()` and the other clocks read to the millisecond, so
  they can be stored. `TIME` keeps microseconds as in PostgreSQL.
  `DATE` and `TIMESTAMP` values must fall in the years 1000 to 9999 (`22008` otherwise).
- **Names are shorter than PostgreSQL's.** A table or schema name over 63 bytes, or a column name
  over 56, is refused (`42622`) rather than truncated as PostgreSQL does: ScalarDB keeps the full
  name and reads columns back by it, and stores a `before_` copy of each column, so a truncated
  name would leave a table that cannot be read. A table has at most 1600 columns as in PostgreSQL,
  and on a PostgreSQL backend the `before_` copies halve what fits. A schema, table, column or index
  name may not contain a quote (`'`, `"`, a backquote), a bracket, a backslash, a semicolon or a
  control character (`42602`): PostgreSQL allows them in quoted identifiers, but ScalarDB's JDBC
  storage writes names into SQL without escaping them. A table or schema name may not contain a dot
  either (`42602`): ScalarDB, and the frontend's metadata table, key tables by `namespace.table`.
- **Seven words PostgreSQL takes as names must be quoted.** `between`, `current`, `exclude`, `exists`,
  `set`, `unbounded` and `unknown` are refused (`42601`) as unquoted column, table or alias names in
  most places, since PostgreSQL's own syntax uses them where a name could stand; write `"current"`.
  So does `if` as a table name in `CREATE TABLE`.
  Other words the frontend's SQL parser reserves for other dialects, such as `sample`, `csv`, `uuid`,
  `int` or `blob`, are read as names as PostgreSQL reads them.
- **Keys, and the MySQL backend.** ScalarDB refuses an empty string as a partition key value
  (`22023`). On MySQL, ScalarDB creates key and indexed `TEXT` columns as `varchar(128)`
  (`scalar.db.jdbc.mysql.variable_key_column_size`), so a longer value fails at commit (`22001`),
  `CREATE INDEX` on a column already holding longer values fails, and a composite `TEXT` key can
  exceed MySQL's 3072-byte index limit; `NaN`, `Infinity` and `-0` cannot be stored in `DOUBLE`
  columns there.
- **While a backing database is unreachable, `COMMIT` waits** 60 to 150 seconds before it fails,
  with `40003` when the outcome is unknown. Data stays consistent, but a client timeout shorter than
  that must be treated as an unknown outcome, not a failure.
- **Isolation levels.** ScalarDB's `READ_COMMITTED` and `SNAPSHOT` read each record's committed
  version without a snapshot across records, which `SHOW transaction_isolation` reports as
  `read committed`; `scalar.db.consensus_commit.isolation_level=SERIALIZABLE` reports `serializable`. A request for a
  stronger level than the engine runs at (`BEGIN ISOLATION LEVEL SERIALIZABLE`,
  `SET TRANSACTION ...`) is refused with `0A000` rather than ignored.
- **One collation for all text: ScalarDB's byte order**, PostgreSQL's `C` collation (by code point, which
  is UTF-8 byte order). The backing database must be set up to compare the same way, since keys and
  pushed-down conditions are compared there.
- **Cursors (`DECLARE`, `FETCH`, `WHERE CURRENT OF`), `COPY` and views are not supported** and
  fail with a clear error.
- **`MERGE` runs PostgreSQL 17's forms**: `WHEN MATCHED`, `WHEN NOT MATCHED [BY TARGET]` and `WHEN
  NOT MATCHED BY SOURCE`, each with `AND` conditions, and `RETURNING` with `merge_action()`. When `ON`
  gives the target's whole primary key and no clause is `BY SOURCE`, each source row reads one target
  row; otherwise the statement scans the target (with `BY SOURCE`, the whole target, as it must).
  Each row a `NOT MATCHED` clause inserts costs a read of its key, so that an existing key is `23505`
  as in PostgreSQL. A source other than a table or a subquery (a parenthesized join, a function)
  needs an alias, which PostgreSQL does not require (`0A000`). Rows are written in the order the join
  returns them: an `UPDATE SET` of a key onto one that a later row of the statement deletes or moves
  away fails with `23505`, where PostgreSQL can succeed. A subquery in `RETURNING` that reads the
  target table, directly or through a `WITH` query, is refused (`0A000`): it would see the
  statement's own writes, where PostgreSQL's sees the table as it was. So is `merge_action()` inside
  a subquery of `RETURNING` (directly in `RETURNING` it works). A concurrent writer is found out at commit
  (`40001`), where PostgreSQL's `READ COMMITTED` would wait for it and re-check the row.
- **`time` 24:00:00 cannot be stored** in a column (`0A000`): ScalarDB's TIME ends at 23:59:59.999999.
  As a value (`'24:00'::time`, or input that rounds to it) it works as in PostgreSQL.
- **A column merged by a RIGHT or FULL JOIN USING** can be read through `SELECT *`, qualified
  (`a.x`, `b.x`) or as `COALESCE(a.x, b.x)`; an unqualified reference to it, and a further `USING` join
  on it, are refused with `0A000`. After INNER and LEFT joins it works as in PostgreSQL.
- **Outer joins nested without parentheses** (`a LEFT JOIN b LEFT JOIN c ON x ON y`) are refused with
  `0A000`; the same nesting of inner joins works, and so does a parenthesized join in `FROM`
  (`x LEFT JOIN (a JOIN b ON ...) ON ...`). Without an alias on the parentheses, `a.x` and a bare `x`
  reach the inner tables' columns, but three references PostgreSQL accepts fail with `42703`: `a.id`
  for a column the inner join merged with `USING (id)` (a bare `id` works), a column of a join nested
  inside the parentheses, and `a.*` (todo 152).
- **Ordered-set aggregates are refused** (`percentile_cont`, `percentile_disc`, `mode` and the hypothetical
  `rank`/`percent_rank`/`cume_dist` with `WITHIN GROUP`), with `0A000`.
- **Array column types are refused** (`int[]`, `text[][]` in CREATE TABLE and ADD COLUMN), with `0A000`:
  ScalarDB has no array type. Arrays work as values in queries.
- **Assigning to a subscript is refused** (`UPDATE t SET j['a'] = v`, `SET a[2] = v`, the same in
  `INSERT ... (col[1])` and `ON CONFLICT DO UPDATE`), with `0A000`; assign the whole new value instead.
  Reading a jsonb subscript (`j['a'][0]`) works as in PostgreSQL.
- **An ambiguous operator over no rows.** PostgreSQL fails while planning when two operators fit
  equally well (`time_col + time '00:01'`: `time + interval` and `interval + time` through the
  implicit cast, "operator is not unique", `42725`). The frontend picks one, so over an empty table
  it answers with no rows; with a row the evaluation fails, as in PostgreSQL. Constant
  subexpressions PostgreSQL's planner evaluates (`1/0` in a `CASE` arm no row reaches) do fail here
  while planning, as there.
- **Refused rather than approximated:** `TABLESAMPLE`, a `COLLATE` naming a collation other than
  ScalarDB's (`"C"`, `POSIX`, `ucs_basic` or `"default"`), a
  `COLLATE` other than `"default"` in a column definition,
  `CREATE TEMP TABLE` (a table created here would be permanent), `SELECT ... INTO table`, a
  data-modifying statement inside `WITH` that is nested, under `WITH RECURSIVE`, or whose table the
  statement reads or writes elsewhere (PostgreSQL runs them on one snapshot, so the rest of the
  statement would see the table unmodified; here they run first, in the statement's transaction),
  an expression index (`CREATE INDEX ... ON t (lower(name))`),
  a `DEFAULT` other than `DEFAULT NULL` on a column that `ALTER TABLE ... ADD COLUMN` adds (the
  existing rows would read NULL rather than the default), and a comparison of a text column with a number (`name = 1`),
  which PostgreSQL rejects too.
  `CREATE UNIQUE INDEX` and a partial index (`... WHERE ...`) are created as plain indexes with a
  `NOTICE`: uniqueness is not enforced and the `WHERE` is not kept.
- **Session settings.** `SET TIME ZONE` shapes how `timestamptz` values are read and printed, as in
  PostgreSQL; `search_path` decides where an unqualified table name is looked up; `SET LOCAL`
  reverts at the end of the transaction and only warns outside one, and `ROLLBACK` undoes a
  transaction's `SET`s, as `ROLLBACK TO SAVEPOINT` undoes those since the savepoint. `statement_timeout` and
  a cancel request (psql's Ctrl-C, JDBC's `Statement.cancel()`) stop a statement with `57014`, as in
  PostgreSQL; `lock_timeout` is accepted but has nothing to time, since nothing waits for a lock.
  `IntervalStyle` shapes how intervals are printed, as in PostgreSQL. A setting name the frontend does not have fails with `42704`, as in
  PostgreSQL, unless it is a custom dotted name such as `myapp.x`.
- **`SELECT ... FOR UPDATE` / `FOR SHARE` take no lock.** ScalarDB is optimistic: the statement
  is accepted, and a concurrent writer is found out at commit time (`40001`), not blocked.
- **Advisory locks are exclusive locks in a table, with a lease.** `pg_advisory_lock`,
  `pg_try_advisory_lock`, their `_xact` forms, `pg_advisory_unlock` and `pg_advisory_unlock_all` exclude
  sessions on every frontend process on the same ScalarDB, so that tools such as Flyway can migrate
  from several instances at once. Each held lock is a row of `scalardb_postgres_frontend.advisory_locks`,
  which `CREATE FRONTEND METADATA TABLES` creates; until then the functions fail with `55000`. Its
  process renews the lock every 10 seconds, so a lock whose process stops without releasing it
  frees itself within 30 seconds, and the processes' clocks must agree to within that. A waiting
  `pg_advisory_lock` polls rather than queues, and the `_shared` forms are not supported (`0A000`).
  The sessions of one frontend process hold at most 100 advisory locks together, as it renews them
  one after another and the last must be renewed within the lease even at about 200 ms a renewal;
  one more fails with `53200`.

### Results that can differ without an error

Every other limitation above shows up as an error or a `NOTICE`. These do not: the statement succeeds and
the result is not what PostgreSQL would return.

- **`NUMERIC` and `DECIMAL` columns created by an earlier release**, which are `double precision`
  (new ones are exact). On such a column `SELECT price * qty`
  carries floating-point noise (`19.90 * 3` is `59.699999999999996`), `WHERE price * 3 = 0.3` finds
  nothing, a value is stored unrounded (`1.005` stays `1.005` in `NUMERIC(10,2)`) and prints without
  its scale (`19.9`). `sum()` and `avg()` over any `double precision` column are computed exactly and
  rounded once, so their last digit can differ from PostgreSQL's running float sum. `SMALLINT`
  arithmetic does not overflow at 32767 (`s + s` on 20000 is 40000, where PostgreSQL errors).
- **Tables whose key columns were not declared first, created by an earlier release or another
  ScalarDB client.** ScalarDB stores the partition and clustering key columns first, so such a table
  lists its columns in that order: `SELECT *`, `INSERT` without a column list and `attnum` follow it,
  not the declared order. `CREATE TABLE` now refuses a declared order that differs (todo 122).
- **A RENAME COLUMN interrupted midway.** ScalarDB renames a column and its transaction before-image
  column in two steps. If the frontend or the database stops between them, the table is left with
  the new column and the old before-image: clients see an extra column named `before_<old name>`,
  and writes to the table can fail. Repair it outside the frontend by renaming that before-image column
  to `before_<new ScalarDB name>` in the backing database (todo 054).
- **Two sessions creating the same table at once.** When `CREATE TABLE` with declared types loses a race
  to another session's `CREATE TABLE` of the same name, it fails, but for a few milliseconds before it
  does, the winner's table is read with the loser's declared types; the winner's are restored when the
  loser's statement fails, or never, if the frontend stops in between. The fix needs ScalarDB to create
  a table and record its declared types in one step (todo 151).
- **Text when the backing database's collation is not ScalarDB's.** Where a column does not compare
  in Unicode code point order, whatever is pushed down follows the column's collation while the same
  expression evaluated in the frontend follows ScalarDB's, so one query can answer differently
  depending on the path it takes. ScalarDB 3.20.2 and later declare a binary collation on each TEXT
  column they create, unless `scalar.db.jdbc.column_collation.enabled=false`; tables created before,
  imported tables, and database-wide settings such as the encoding are not changed. With the JDBC
  storage, on any database ScalarDB supports, the frontend reads at startup, through ScalarDB, the
  database-wide text settings and the collation of every TEXT column of every table, and refuses to
  start on a mismatch, unless `scalar.db.postgres.backend_collation_check=false`. On SQL Server, the
  database's default collation must be a UTF-8 one, such as `Latin1_General_100_CI_AS_SC_UTF8`:
  ScalarDB sends text through its code page, so CP1252, the usual default, loses other characters even
  in UTF-8 columns, and the frontend refuses it. Not checked: the
  other storages, multi-storage, ScalarDB Cluster, SQLite's column collations (ScalarDB reads only
  its encoding), and, with `column_collation.enabled=false`, the database default that later tables
  get, except on PostgreSQL and MySQL.
  Affected shapes: a range predicate on text (`WHERE name < 'a'`), `ORDER BY`
  on a clustering key, a lookup by text key or secondary index (`WHERE k = 'a'` matches the row `'A'`
  on MySQL), and a `JOIN` whose inner side is such a lookup (`JOIN t ON t.k = s.k` pairs `'a'` with
  `'A'`, while the same join with the sides swapped pairs nothing). Set the backing database up to
  compare in byte order: when the frontend refuses, it logs the statements that convert each column,
  and [Starting with imported tables](docs/user/operations.md#starting-with-imported-tables) explains
  them.
- **Reads are per record, not per statement, under `SNAPSHOT`.** A multi-row read next to a
  concurrent writer can see some rows from before that writer's commit and some from after:
  `SELECT sum(balance) FROM accounts` during a transfer can report a total that never existed.
  PostgreSQL's `READ COMMITTED` gives each statement one snapshot. ScalarDB's `SERIALIZABLE`
  (`scalar.db.consensus_commit.isolation_level`) validates the read at commit and fails it instead.
  A statement outside `BEGIN` is one ScalarDB transaction, all of its reads included, so this holds
  for it too.
- **A read inside a batch splits it.** Writes outside `BEGIN` sent together, as one Query string
  (`psql -c "INSERT ...; INSERT ..."`) or as a pgjdbc batch, run in one implicit transaction, as in
  PostgreSQL: one failing write undoes the others. A read or any other statement among them commits
  the writes before it and runs on its own, so a later failure no longer undoes those earlier writes.
  The reason is that ScalarDB refuses a scan over records its transaction already wrote
  (`DB-CORE-10106`). Inside `BEGIN` ... `COMMIT` the mix stays atomic, but such a scan fails.
  Most syntax errors are found before anything runs, as in PostgreSQL: if a statement of a Query
  string is refused by the SQL parser, or the string ends inside a quote or a comment, none of its
  statements run. Some are found only when they run, after the statements before them:
  - statements the frontend reads without its SQL parser: `BEGIN`, `COMMIT`, `ROLLBACK`,
    `SAVEPOINT`, `RELEASE`, `SET`, `RESET`, `SHOW`, `DISCARD`, `CLOSE`, `UNLISTEN`, `DEALLOCATE`,
    `EXPLAIN`, `VACUUM`, users and privileges;
  - PostgreSQL commands the frontend does not support (`LISTEN`, `COPY`, `LOCK`, `DO`, `CALL`,
    `CREATE EXTENSION`, ...), and text the parser takes for one of them, such as a `DROP` or
    `ALTER` it cannot read: these are refused as unsupported when they run.
- **A value where PostgreSQL raises an error.** `REAL` arithmetic runs in double precision, so a
  product beyond `3.4e38` is returned rather than refused; an aggregate that would overflow in a
  group that `HAVING` discards is never evaluated; `round(double, n)` and `max(boolean)` are
  accepted.
- **`||` between an array and a typed NULL.** A NULL's declared type is not kept, so
  `NULL::int[] || 5` is NULL where PostgreSQL gives `{5}`, and `ARRAY[1] || NULL::int` is `{1}`
  where PostgreSQL gives `{1,NULL}`.
- **Character case follows Unicode, not the database's ctype.** `upper('é')` is `'É'` here;
  PostgreSQL under the `C` locale leaves it unchanged.
- **Unenforced constraints and locks**, listed above: a row violating `UNIQUE`, `CHECK` or a non-key
  `NOT NULL` is stored, and `SELECT ... FOR UPDATE` does not block a concurrent writer.

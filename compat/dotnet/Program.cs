// A typical application session through Npgsql and Entity Framework Core against a frontend on port 15444,
// database `orm`. Each step prints `ok` or `FAIL`. Pass a connection string to use another frontend.
using System.Data;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Infrastructure;
using Microsoft.EntityFrameworkCore.Storage;
using Npgsql;

var cs = args.Length > 0 ? args[0] : "Host=localhost;Port=15444;Database=orm;Username=postgres";

static async Task Step(string name, Func<Task<object?>> body)
{
    try
    {
        var r = Convert.ToString(await body()) ?? "";
        Console.WriteLine("ok   " + name + " " + r[..Math.Min(200, r.Length)]);
    }
    catch (Exception e)
    {
        var root = e;
        while (root.InnerException is not null) root = root.InnerException;
        var m = (root is PostgresException pe ? pe.SqlState + " " + pe.MessageText : root.Message).Split('\n')[0];
        Console.WriteLine("FAIL " + name + " " + root.GetType().Name + ": " + m[..Math.Min(200, m.Length)]);
    }
}

static async Task<object?> Scalar(NpgsqlConnection c, string sql, params object[] ps)
{
    await using var cmd = new NpgsqlCommand(sql, c);
    foreach (var p in ps) cmd.Parameters.AddWithValue(p);
    return await cmd.ExecuteScalarAsync();
}

static async Task<int> Exec(NpgsqlConnection c, string sql, params object[] ps)
{
    await using var cmd = new NpgsqlCommand(sql, c);
    foreach (var p in ps) cmd.Parameters.AddWithValue(p);
    return await cmd.ExecuteNonQueryAsync();
}

var g1 = Guid.Parse("0b6c1b3e-6f2e-4d6a-9a43-2f1f3c1d0a01");
var g2 = Guid.Parse("0b6c1b3e-6f2e-4d6a-9a43-2f1f3c1d0a02");
var t0 = new DateTime(2024, 1, 1, 0, 0, 0, DateTimeKind.Utc);

// Npgsql
await using (var conn = new NpgsqlConnection(cs))
{
    await conn.OpenAsync();
    await Step("version", async () => $"{conn.PostgreSqlVersion} {await Scalar(conn, "SELECT version()")}");
    await Step("create", async () =>
    {
        await Exec(conn, "DROP TABLE IF EXISTS cs_items");
        return await Exec(conn, "CREATE TABLE cs_items (id int PRIMARY KEY, name text, qty bigint, price numeric(10,2), created timestamptz(3), active boolean, uid uuid, data bytea)");
    });
    await Step("insert binary params", async () =>
        await Exec(conn, "INSERT INTO cs_items (id, name, qty, price, created, active, uid, data) VALUES ($1, $2, $3, $4, $5, $6, $7, $8)",
            1, "a", 10L, 1.50m, t0, true, g1, new byte[] { 1, 2 })
        + await Exec(conn, "INSERT INTO cs_items (id, name, qty, price, created, active, uid, data) VALUES ($1, $2, $3, $4, $5, $6, $7, $8)",
            2, "b", 20L, 2.50m, t0.AddMonths(5).AddHours(12.5), false, g2, new byte[] { 3 }));
    await Step("any int4 array", async () =>
    {
        await using var cmd = new NpgsqlCommand("SELECT id, name, qty, price, created, active, uid, data FROM cs_items WHERE id = ANY($1) ORDER BY id", conn);
        cmd.Parameters.AddWithValue(new[] { 1, 2 });
        await using var r = await cmd.ExecuteReaderAsync();
        var rows = new List<string>();
        while (await r.ReadAsync())
            rows.Add($"{r.GetInt32(0)}:{r.GetString(1)}:{r.GetInt64(2)}:{r.GetDecimal(3)}:{r.GetFieldValue<DateTime>(4):O}:{r.GetBoolean(5)}:{r.GetFieldValue<Guid>(6)}:{r.GetFieldValue<byte[]>(7).Length}");
        return string.Join(" ", rows);
    });
    await Step("uuid param and result", async () =>
    {
        await using var cmd = new NpgsqlCommand("SELECT uid FROM cs_items WHERE uid = $1", conn);
        cmd.Parameters.AddWithValue(g2);
        await using var r = await cmd.ExecuteReaderAsync();
        if (!await r.ReadAsync()) throw new Exception("no row");
        var type = r.GetDataTypeName(0);
        if (type != "uuid" || r.GetFieldValue<Guid>(0) != g2) throw new Exception($"type {type}");
        return $"{type} {r.GetFieldValue<Guid>(0)}";
    });
    await Step("tx", async () =>
    {
        await using var tx = await conn.BeginTransactionAsync();
        await Exec(conn, "UPDATE cs_items SET qty = qty + 1 WHERE id = $1", 1);
        await tx.CommitAsync();
        return await Scalar(conn, "SELECT qty FROM cs_items WHERE id = 1");
    });
    await Step("batch", async () =>
    {
        await using var batch = new NpgsqlBatch(conn)
        {
            BatchCommands = { new("SELECT name FROM cs_items WHERE id = $1") { Parameters = { new() { Value = 1 } } },
                              new("SELECT qty FROM cs_items WHERE id = $1") { Parameters = { new() { Value = 2 } } } },
        };
        await using var r = await batch.ExecuteReaderAsync();
        await r.ReadAsync();
        var name = r.GetString(0);
        await r.NextResultAsync();
        await r.ReadAsync();
        return $"{name} {r.GetInt64(0)}";
    });
    await Step("returning", async () =>
        await Scalar(conn, "INSERT INTO cs_items (id, name, qty) VALUES ($1, $2, $3) RETURNING name", 3, "c", 0L));
    await Step("GetSchema(Tables)", async () =>
    {
        var t = await conn.GetSchemaAsync("Tables");
        var names = t.Rows.Cast<DataRow>().Select(r => (string)r["table_name"]).Where(n => n.StartsWith("cs_")).Order();
        return string.Join(",", names);
    });
    await Step("delete", async () => await Exec(conn, "DELETE FROM cs_items WHERE id = $1", 3));
}

// Pooled connections. Npgsql resets a connection when it goes back to the pool; with prepared statements on it,
// that reset is `SET SESSION AUTHORIZATION DEFAULT; RESET ALL; CLOSE ALL; UNLISTEN *;
// SELECT pg_advisory_unlock_all(); DISCARD SEQUENCES; DISCARD TEMP` instead of `DISCARD ALL`.
// One connection in the pool, so each open reuses the same physical connection unless a reset failed.
async Task<int> Pid(NpgsqlDataSource ds)
{
    await using var c = await ds.OpenConnectionAsync();
    return c.ProcessID;
}
await Step("prepared, then pooled reuse", async () =>
{
    await using var ds = NpgsqlDataSource.Create(new NpgsqlConnectionStringBuilder(cs) { MaxPoolSize = 1 }.ConnectionString);
    int pid;
    await using (var c = await ds.OpenConnectionAsync())
    {
        pid = c.ProcessID;
        await using var cmd = new NpgsqlCommand("SELECT name FROM cs_items WHERE id = $1", c);
        cmd.Parameters.AddWithValue(1);
        await cmd.PrepareAsync();
        await cmd.ExecuteScalarAsync();
    }
    for (int i = 0; i < 3; i++)
    {
        await using var c = await ds.OpenConnectionAsync();
        await Scalar(c, "SELECT count(*) FROM cs_items");
        if (c.ProcessID != pid) throw new Exception($"reuse {i}: the connection was replaced");
    }
    return "3 reuses of one connection";
});
await Step("auto-prepared, then pooled reuse", async () =>
{
    await using var ds = NpgsqlDataSource.Create(
        new NpgsqlConnectionStringBuilder(cs) { MaxPoolSize = 1, MaxAutoPrepare = 10, AutoPrepareMinUsages = 2 }.ConnectionString);
    var pid = await Pid(ds);
    for (int i = 0; i < 6; i++)
    {
        await using var c = await ds.OpenConnectionAsync();
        var prepared = false;
        for (int k = 0; k < 3; k++)
        {
            await using var cmd = new NpgsqlCommand("SELECT name FROM cs_items WHERE id = $1", c);
            cmd.Parameters.AddWithValue(1);
            await cmd.ExecuteScalarAsync();
            prepared |= cmd.IsPrepared;
        }
        if (!prepared) throw new Exception($"use {i}: not auto-prepared");
        if (c.ProcessID != pid) throw new Exception($"use {i}: the connection was replaced");
    }
    return "6 uses of one connection, auto-prepared";
});
await Step("pooled reuse clears SET", async () =>
{
    await using var ds = NpgsqlDataSource.Create(new NpgsqlConnectionStringBuilder(cs) { MaxPoolSize = 1 }.ConnectionString);
    int pid;
    await using (var c = await ds.OpenConnectionAsync())
    {
        pid = c.ProcessID;
        await Exec(c, "SET application_name = 'cs_compat'");
        await using var cmd = new NpgsqlCommand("SELECT 1", c);
        await cmd.PrepareAsync();
        await cmd.ExecuteScalarAsync();
    }
    await using (var c = await ds.OpenConnectionAsync())
    {
        var v = (string?)await Scalar(c, "SHOW application_name");
        if (v == "cs_compat") throw new Exception("the setting carried over to the next user");
        // A replaced connection would have a clean setting without showing that the reset cleared it.
        if (c.ProcessID != pid) throw new Exception("the connection was replaced");
        return $"application_name '{v}' on the same connection";
    }
});

// Entity Framework Core
await using (var conn = new NpgsqlConnection(cs))
{
    await conn.OpenAsync();
    foreach (var t in new[] { "cs_widgets", "cs_events", "cs_autos" }) await Exec(conn, $"DROP TABLE IF EXISTS {t}");
}
var options = new DbContextOptionsBuilder<CompatContext>().UseNpgsql(cs).Options;
await Step("ef create tables", async () =>
{
    // EnsureCreated() creates nothing when the database already has a table, as against PostgreSQL;
    // database `orm` holds the other runs' tables, so create this model's tables directly.
    await using var db = new CompatContext(options);
    await db.GetService<IRelationalDatabaseCreator>().CreateTablesAsync();
    return string.Join(",", await db.Database.SqlQueryRaw<string>(
        "SELECT table_name AS \"Value\" FROM information_schema.tables WHERE table_name LIKE 'cs\\_%' ESCAPE '\\' ORDER BY 1").ToListAsync());
});
await Step("ef add (Guid key from EF)", async () =>
{
    await using var db = new CompatContext(options);
    db.Widgets.AddRange(new Widget { Id = g1, Name = "a", Price = 1.50m, Active = true, At = t0 },
                        new Widget { Name = "b", Price = 2.50m, Active = false, At = t0 });
    return await db.SaveChangesAsync();
});
await Step("ef query", async () =>
{
    await using var db = new CompatContext(options);
    var names = new[] { "a", "b", "zz" };
    return string.Join(",", await db.Widgets.Where(w => names.Contains(w.Name) && w.Price > 1m).OrderBy(w => w.Name).Take(5)
        .Select(w => w.Name + ":" + w.Price).ToListAsync());
});
await Step("ef find by Guid key", async () =>
{
    await using var db = new CompatContext(options);
    var w = await db.Widgets.FindAsync(g1) ?? throw new Exception("not found");
    return $"{w.Id} {w.Name} {w.At:O}";
});
await Step("ef update", async () =>
{
    await using var db = new CompatContext(options);
    var w = await db.Widgets.SingleAsync(x => x.Id == g1);
    w.Price = 9.50m;
    await db.SaveChangesAsync();
    return await db.Widgets.Where(x => x.Id == g1).Select(x => x.Price).SingleAsync();
});
// Regression coverage for #45: EF Core quotes the mixed-case key column as "Id".
await Step("ef ExecuteUpdate", async () =>
{
    await using var db = new CompatContext(options);
    var n = await db.Widgets.Where(w => w.Name == "b").ExecuteUpdateAsync(s => s.SetProperty(w => w.Active, true));
    return n == 1 ? n : throw new Exception($"{n} rows updated, expected 1");
});
await Step("ef ExecuteDelete", async () =>
{
    await using var db = new CompatContext(options);
    var n = await db.Widgets.Where(w => w.Name == "b").ExecuteDeleteAsync();
    return n == 1 ? n : throw new Exception($"{n} rows deleted, expected 1");
});
await Step("ef transaction", async () =>
{
    await using var db = new CompatContext(options);
    await using var tx = await db.Database.BeginTransactionAsync();
    db.Widgets.Add(new Widget { Id = g2, Name = "c", Price = 3m, Active = true, At = t0 });
    await db.SaveChangesAsync();
    await tx.CommitAsync();
    return await db.Widgets.CountAsync();
});
await Step("ef rollback", async () =>
{
    await using var db = new CompatContext(options);
    await using (var tx = await db.Database.BeginTransactionAsync())
    {
        db.Widgets.Add(new Widget { Name = "d", Price = 4m, Active = true, At = t0 });
        await db.SaveChangesAsync();
        await tx.RollbackAsync();
    }
    var n = await db.Widgets.CountAsync(w => w.Name == "d");
    return n == 0 ? n : throw new Exception($"{n} rows after the rollback, expected 0");
});
// The steps below show a limit and fail on purpose.
await Step("ef transaction: insert, then query", async () =>
{
    await using var db = new CompatContext(options);
    await using var tx = await db.Database.BeginTransactionAsync();
    db.Widgets.Add(new Widget { Name = "e", Price = 5m, Active = true, At = t0 });
    await db.SaveChangesAsync();
    var n = await db.Widgets.CountAsync(w => w.Name == "e");
    await tx.CommitAsync();
    return n;
});
await Step("ef default id (identity)", async () =>
{
    await using var db = new CompatContext(options);
    db.Autos.Add(new Auto { Name = "a" });
    await db.SaveChangesAsync();
    return db.Autos.Local.Single().Id;
});
await Step("ef default-precision timestamp", async () =>
{
    await using var db = new CompatContext(options);
    // A fixed value with a fraction finer than a millisecond, so the result doesn't depend on the clock.
    db.Events.Add(new Event { At = t0.AddTicks(1_234_567) });
    return await db.SaveChangesAsync();
});

class Widget
{
    public Guid Id { get; set; }
    public string Name { get; set; } = "";
    public decimal Price { get; set; }
    public bool Active { get; set; }
    public DateTime At { get; set; }
}

class Event
{
    public Guid Id { get; set; }
    public DateTime At { get; set; }
}

class Auto
{
    public int Id { get; set; }
    public string Name { get; set; } = "";
}

class CompatContext(DbContextOptions<CompatContext> options) : DbContext(options)
{
    public DbSet<Widget> Widgets => Set<Widget>();
    public DbSet<Event> Events => Set<Event>();
    public DbSet<Auto> Autos => Set<Auto>();

    protected override void OnModelCreating(ModelBuilder b)
    {
        b.Entity<Widget>(e =>
        {
            e.ToTable("cs_widgets");
            e.Property(w => w.Price).HasPrecision(10, 2);
            e.Property(w => w.At).HasPrecision(3);
        });
        b.Entity<Event>().ToTable("cs_events");
        b.Entity<Auto>().ToTable("cs_autos");
    }
}

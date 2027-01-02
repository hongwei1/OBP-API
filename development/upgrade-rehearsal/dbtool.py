#!/usr/bin/env python3
"""The PostgreSQL, MySQL and Oracle side of the upgrade rehearsal. It does for them what the .sql
files do for SQL Server.

  seed         adds rows the newer schema cannot take as they are (see README.md)
  nulls        sets the nullable columns to NULL (PostgreSQL only)
  rows         writes every row to a file (PostgreSQL only)
  compare-rows names the columns in which two such files differ
  schema       checks that the upgraded database has every unique index and NOT NULL column
  fingerprint  writes the row count and a checksum of every table to a file
  data         compares two fingerprints and names the tables that lost or changed rows

For PostgreSQL it runs psql inside the database container, so it needs no driver. For MySQL it needs
PyMySQL[rsa] and for Oracle python-oracledb; the port and password come from DB_PORT and DB_PASSWORD.
"""
import argparse, collections, csv, hashlib, io, json, os, re, subprocess, sys

# Tables the legacy migration scripts copy aside, named after the moment they ran.
BACKUP = re.compile(r"_backup_\d{4}_\d{2}_\d{2}_\d{2}_\d{2}_\d{2}_\d+$")
# Columns a database built from scratch has and an upgraded one may lack, with the reason.
UNUSED = {("mappedentitlement", "process"): "a column the older builds stopped writing; nothing reads it"}

UNIQUE = """
SELECT t.relname, string_agg(a.attname, ',' ORDER BY a.attname)
FROM pg_index i JOIN pg_class t ON t.oid = i.indrelid JOIN pg_namespace n ON n.oid = t.relnamespace
JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = ANY(i.indkey)
WHERE i.indisunique AND NOT i.indisprimary AND n.nspname = 'public' GROUP BY t.relname, i.indexrelid"""
COLUMNS = """
SELECT table_name, column_name, data_type, coalesce(character_maximum_length, 0), is_nullable, coalesce(column_default, '')
FROM information_schema.columns JOIN information_schema.tables USING (table_schema, table_name)
WHERE table_schema = 'public' AND table_type = 'BASE TABLE' ORDER BY table_name, ordinal_position"""


MYSQL_UNIQUE = """SELECT table_name, index_name, column_name FROM information_schema.statistics
WHERE table_schema = DATABASE() AND non_unique = 0 AND index_name <> 'PRIMARY'"""
MYSQL_COLUMNS = """SELECT c.table_name, c.column_name, c.data_type, coalesce(c.character_maximum_length, 0),
c.is_nullable, coalesce(c.column_default, ''), c.extra, c.column_key
FROM information_schema.columns c JOIN information_schema.tables t
ON t.table_schema = c.table_schema AND t.table_name = c.table_name
WHERE c.table_schema = DATABASE() AND t.table_type = 'BASE TABLE' ORDER BY c.table_name, c.ordinal_position"""
ORACLE_UNIQUE = """SELECT i.table_name, i.index_name, c.column_name FROM user_indexes i
JOIN user_ind_columns c ON c.index_name = i.index_name
WHERE i.uniqueness = 'UNIQUE' AND i.index_name NOT IN
(SELECT index_name FROM user_constraints WHERE constraint_type = 'P' AND index_name IS NOT NULL)"""
ORACLE_COLUMNS = """SELECT c.table_name, c.column_name, c.data_type,
CASE WHEN c.char_length > 0 THEN c.char_length ELSE coalesce(c.data_precision, 0) END,
c.nullable, c.data_default, c.identity_column,
CASE WHEN EXISTS (SELECT 1 FROM user_constraints k JOIN user_cons_columns kc ON kc.constraint_name = k.constraint_name
  WHERE k.constraint_type = 'P' AND k.table_name = c.table_name AND kc.column_name = c.column_name) THEN 'PRI' ELSE '' END
FROM user_tab_columns c JOIN user_tables t ON t.table_name = c.table_name ORDER BY c.table_name, c.column_id"""


# One connection for each database. A new one for every query uses up the processes of Oracle Free.
CONNECTIONS = {}


def connect(vendor, db):
    if db not in CONNECTIONS:
        CONNECTIONS[db] = open_connection(vendor, db)
    return CONNECTIONS[db]


def open_connection(vendor, db):
    port, password = int(os.environ["DB_PORT"]), os.environ["DB_PASSWORD"]
    if vendor == "mysql":
        import pymysql
        return pymysql.connect(host="127.0.0.1", port=port, user="root", password=password, database=db, charset="utf8mb4")
    import oracledb
    oracledb.defaults.fetch_lobs = False
    # On Oracle the tables live in the schema of the user that creates them, so a "database" is a user.
    return oracledb.connect(user=db, password=password, dsn=f"127.0.0.1:{port}/FREEPDB1")


def run(args, db, statements):
    """Runs the statements in one transaction and returns the rows of the last one that has any."""
    if args.vendor == "postgres":
        sql = "\n".join(statements)
        out = subprocess.run(["docker", "exec", "-i", args.container, "psql", "-U", "postgres", "-d", db, "-v", "ON_ERROR_STOP=1", "-q", "--csv", "-t"],
                             input=sql, capture_output=True, text=True)
        if out.returncode:
            raise RuntimeError(out.stderr.strip())
        return [row for row in csv.reader(io.StringIO(out.stdout)) if row]
    connection = connect(args.vendor, db)
    try:
        cursor, rows = connection.cursor(), []
        for statement in statements:
            cursor.execute(statement.rstrip().rstrip(";"))
            if cursor.description:
                rows = cursor.fetchall()
        connection.commit()
        return rows
    except Exception as e:
        connection.rollback()
        raise RuntimeError(str(e)) from e


def query(args, db, sql):
    return run(args, db, [sql])


def layout(args, db):
    """Unique indexes as (table, columns) and the columns of every table. Names are lower case here;
    "name" and "table" keep the spelling of the database, for use in SQL."""
    columns, indexes = {}, {}
    if args.vendor == "postgres":
        unique = {(t, c) for t, c in query(args, db, UNIQUE)}
        for table, column, kind, size, nullable, default in query(args, db, COLUMNS):
            columns.setdefault(table, {})[column] = {"kind": kind, "size": int(size), "nullable": nullable == "YES", "default": default,
                                                     "auto": "nextval" in default, "pk": False, "name": column, "table": table}
        return unique, columns
    for table, index, column in query(args, db, MYSQL_UNIQUE if args.vendor == "mysql" else ORACLE_UNIQUE):
        if column:
            indexes.setdefault((table.lower(), index), []).append(column.lower())
    for table, column, kind, size, nullable, default, extra, key in query(args, db, MYSQL_COLUMNS if args.vendor == "mysql" else ORACLE_COLUMNS):
        columns.setdefault(table.lower(), {})[column.lower()] = {
            "kind": kind.lower(), "size": int(size or 0), "nullable": nullable in ("YES", "Y"), "default": str(default or "").strip(),
            "auto": "auto_increment" in str(extra).lower() or extra == "YES", "pk": key == "PRI", "name": column, "table": table}
    return {(table, ",".join(sorted(cs))) for (table, _), cs in indexes.items()}, columns


def quote(vendor, name):
    return f"`{name}`" if vendor == "mysql" else f'"{name}"'


NUMBERS = ("bigint", "integer", "int", "smallint", "tinyint", "mediumint", "numeric", "decimal", "number",
           "double precision", "double", "float", "real", "binary_double", "binary_float", "bit")


def value(vendor, column, role, row):
    """role: 'key' is the same in both rows, 'other' differs because another unique index has it,
    'pk' is a primary key the database does not fill in, 'plain' is what Mapper writes."""
    kind, size = column["kind"], column["size"]
    if role == "pk" and kind in NUMBERS:
        return str(900000 + row)
    if any(word in kind for word in ("char", "text", "clob")):
        content = {"key": "rehearsal", "other": f"r{row}" + "x" * 30, "pk": f"r{row}" + "x" * 30, "plain": ""}[role]
        return "'" + (content[:size] if size else content) + "'"
    if kind in NUMBERS:
        small = kind == "bit" or (kind == "tinyint") or (kind == "number" and 0 < size <= 3)
        return {"key": "1", "other": str(row if small else 900000 + row), "plain": "0"}[role]
    if kind == "boolean":
        return "true" if role == "key" else "false"
    if "timestamp" in kind or kind in ("date", "datetime"):
        day = {"key": "2020-01-01", "other": f"2020-01-0{row}", "pk": f"2020-01-0{row}", "plain": None}[role]
        if day is None:
            return "NULL"
        return f"TIMESTAMP '{day} 00:00:00'" if vendor == "oracle" else f"'{day}'"
    return "NULL"


def insert(args, table_columns, rows):
    """Inserts rows, each a dict of lower case column name to SQL literal, all or none. A primary key
    that the database does not fill in gets a number of its own."""
    statements = []
    for number, row in enumerate(rows, 1):
        row = dict(row)
        for name, column in table_columns.items():
            if column["pk"] and not column["auto"] and not column["default"] and name not in row:
                row[name] = value(args.vendor, column, "pk", number)
        table = next(iter(table_columns.values()))["table"]
        names = ", ".join(quote(args.vendor, table_columns[c]["name"] if c in table_columns else c) for c in row)
        statements.append(f"INSERT INTO {quote(args.vendor, table)} ({names}) VALUES ({', '.join(row.values())});")
    if args.vendor == "postgres":
        # psql commits each statement by itself unless told otherwise.
        statements = ["BEGIN;", *statements, "COMMIT;"]
    run(args, args.upgrade, statements)


def seed(args):
    old_unique, old = layout(args, args.upgrade)
    new_unique, new = layout(args, args.reference)
    wanted = [(t, c, "new unique index") for t, c in sorted(new_unique - old_unique) if t in old]
    for table, columns in new.items():
        for name, column in columns.items():
            if table in old and not column["nullable"] and not column["default"] and not column["auto"] and (
                    name not in old[table] or old[table][name]["nullable"]):
                wanted.append((table, "", f"NOT NULL column {name}"))
    for table, key, reason in wanted:
        print(f"CANDIDATE|{table}|{key}|{reason}")
        keys, others = set(key.split(",")), {c for t, cs in old_unique if t == table for c in cs.split(",")}
        rows = [{name: value(args.vendor, column, "key" if name in keys else "other" if name in others else "plain", row)
                 for name, column in old[table].items() if not column["auto"] and not column["pk"]} for row in (1, 2)]
        try:
            insert(args, old[table], rows)
            print(f"SEEDED|{table}|{key}|2 rows with the same key")
        except RuntimeError as e:
            print(f"SKIPPED|{table}|{key}|the older schema refuses it: {str(e).splitlines()[0]}")

    # Cases the comparison of the two schemas cannot find; add one when a changeset or a migration needs it.
    text = lambda content: "'" + content + "'"
    no = "false" if args.vendor == "postgres" else "0"
    # Too long to index and too random to compress. An Oracle literal ends at 4000 characters.
    url = "".join(hashlib.sha256(str(i).encode()).hexdigest()[:32] for i in range(200))[:3999 if args.vendor == "oracle" else None]
    for name, table, rows in [
        # Pull request 3018: the older build keys a record by space, entity and record id.
        ("the same record id in two Dynamic Entities", "dynamicdata",
         [{"dynamicdataid": text("rehearsal-same-id"), "dynamicentityname": text(entity), "datajson": text("{}"), "ispersonalentity": no}
          for entity in ("rehearsal_one", "rehearsal_two")]),
        # The older build keys a grant by space, entity, record and user.
        ("the same record id and user in two Dynamic Entities' access lists", "dynamicdataaccess",
         [{"dynamicdataid": text("rehearsal-same-id"), "userid": text("rehearsal-user"), "entityname": text(entity)}
          for entity in ("rehearsal_one", "rehearsal_two")]),
        # The older build no longer has the unique index on the social media handle.
        ("the same social media handle at two banks", "mappedsocialmedia",
         [{"bank": text(bank), "mcustomernumber": text("rehearsal-1"), "mtype": text("t"), "mhandle": text("h")}
          for bank in ("obp-bank-x-gh", "obp-bank-y-gh")]),
        ("a metric url longer than an index can hold", "metricarchive",
         [{"url": text(url), "correlationid": text("rehearsal")}]),
    ]:
        try:
            if table not in old:
                raise RuntimeError(f"the older schema has no table {table}")
            insert(args, old[table], rows)
            print(f"SEEDED|{name}|known case")
        except RuntimeError as e:
            print(f"SKIPPED|{name}|{str(e).splitlines()[0]}")


def schema(args):
    unique, columns = layout(args, args.upgrade)
    wanted_unique, wanted = layout(args, args.reference)
    missing = [f"unique index|{t}|{c}" for t, c in sorted(wanted_unique - unique)]
    notes = [f"unique index|{t}|{c}" for t, c in sorted(unique - wanted_unique)]
    for table, cols in wanted.items():
        if BACKUP.search(table):
            continue
        if table not in columns:
            missing.append(f"table|{table}|")
            continue
        for name, column in cols.items():
            kind, size, nullable = column["kind"], column["size"], column["nullable"]
            have = columns[table].get(name)
            if have is None and (table, name) in UNUSED:
                notes.append(f"column not added|{table}|{name}: {UNUSED[table, name]}")
            elif have is None:
                missing.append(f"column|{table}|{name}")
            elif not nullable and have["nullable"]:
                missing.append(f"NOT NULL column|{table}|{name}")
            elif (have["kind"], have["size"]) != (kind, size):
                notes.append(f"column type|{table}|{name}: upgraded {have['kind']}({have['size']}), from scratch {kind}({size})")
    notes += [f"table|{t}|" for t in sorted(set(columns) - set(wanted)) if not BACKUP.search(t)]
    for line in missing:
        print("MISSING|" + line)
    for line in notes:
        print("ONLYUPGRADED|" + line)
    if missing:
        sys.exit(1)
    print(f"OK|{len(wanted)} tables, {len(wanted_unique)} unique indexes and every NOT NULL column are in the upgraded database")


# Columns that say which row is which. Nulling them only hides the row from both builds. An API product
# attribute is only shown under the API product that its apiproductcode names.
KEYS = re.compile(r"(id|uuid|guid|permalink)_*$|^m?(bank|account)(_c)?$|^apiproductcode$")
# Tables that a caller needs to get in, and stored code and settings that the older build cannot run
# with NULL in them. Of these only the descriptive columns are nulled.
ACCESS = {"authuser", "resourceuser", "consumer", "token", "nonce", "mappedentitlement", "viewdefinition",
          "viewpermission", "accountaccess", "mappedscope",
          "abacrule", "connectormethod", "dynamicdata", "dynamicentity", "dynamicresourcedoc", "methodrouting"}
# The older build fails on an account without a currency.
NEEDED = re.compile(r"currency")
DESCRIPTIVE = re.compile(r"first_?name|last_?name|locale|timezone|description|company|logo|url|certificate|createdby|"
                         r"lastmarketing|lastused|mobile|createdat|updatedat|metadataview|hide|alias")
# Liquibase's own tables and the record of the migration scripts.
BOOKKEEPING = {"databasechangelog", "databasechangeloglock", "migrationscriptlog"}


def nulls(args):
    """Sets the nullable columns to NULL, as in rows written before a column existed."""
    unique, tables = layout(args, args.db)
    indexed = {(t, c) for t, cs in unique for c in cs.split(",")}
    columns = 0
    for table, fields in sorted(tables.items()):
        if table in BOOKKEEPING:
            continue
        chosen = [f for name, f in sorted(fields.items()) if f["nullable"] and not f["pk"] and not f["auto"]
                  and (table, name) not in indexed and not KEYS.search(name.lower()) and not NEEDED.search(name.lower())
                  and (table not in ACCESS or DESCRIPTIVE.search(name.lower()))]
        if not chosen:
            continue
        assignments = ", ".join(f'{quote("postgres", f["name"])} = NULL' for f in chosen)
        rows = query(args, args.db, f'WITH changed AS (UPDATE {quote("postgres", chosen[0]["table"])} SET {assignments} '
                                    "RETURNING 1) SELECT count(*) FROM changed;")
        if int(rows[0][0]):
            columns += len(chosen)
            print(f"NULLED|{table}|{rows[0][0]} rows|{','.join(f['name'] for f in chosen)}")
    print(f"NULLEDSUMMARY|{columns} columns set to NULL")
    if not columns:
        sys.exit("no row was changed, so the rehearsal would test nothing")


# Values that each build makes up for itself.
MADE_UP = [(re.compile(r"_vrp-[0-9a-f-]+"), "<vrp view>"), (re.compile(r"ALIAS_[0-9A-F]{6}"), "<alias>"),
           (re.compile(r"\b[0-9a-f]{64}\b"), "<sha256>"),
           (re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"), "<uuid>"),
           (re.compile(r"\d{4}-\d\d-\d\d[T ]\d\d:\d\d:\d\d(\.\d+)?([+-]\d\d(:?\d\d)?|Z)?"), "<time>"),
           (re.compile(r"\$2[aby]\$\d\d\$[./A-Za-z0-9]+"), "<hash>"),
           (re.compile(r"\b(?=[A-Za-z0-9_-]*\d)(?=[A-Za-z0-9_-]*[a-z])(?=[A-Za-z0-9_-]*[A-Z])[A-Za-z0-9_-]{16,}\b"), "<random>")]


def rows(args):
    """Writes every row of every table to a file, without what differs from one build to the next."""
    _, tables = layout(args, args.db)
    result = {}
    for table, fields in tables.items():
        if table in BOOKKEEPING or BACKUP.search(table):
            continue
        real = next(iter(fields.values()))["table"]
        skipped = {f["name"] for f in fields.values() if f["pk"] or f["auto"]}
        found = []
        for line in query(args, args.db, f'SELECT row_to_json(t) FROM {quote("postgres", real)} t;'):
            row = {}
            for name, content in json.loads(line[0]).items():
                if name in skipped:
                    continue
                if isinstance(content, str):
                    for pattern, label in MADE_UP:
                        content = pattern.sub(label, content)
                row[name] = content
            found.append(row)
        result[table] = found
    with open(args.out, "w") as f:
        json.dump(result, f)


def compare_rows(args):
    with open(args.first) as f:
        first = json.load(f)
    with open(args.new) as f:
        new = json.load(f)
    lines = []
    for table in sorted(set(first) & set(new)):
        a, b = first[table], new[table]
        if len(a) != len(b):
            lines.append(f"ROWCOUNT|{table}|older {len(a)}, newer {len(b)}")
        for column in sorted({c for r in a for c in r} & {c for r in b for c in r}):
            old, now = [collections.Counter(json.dumps(r.get(column), sort_keys=True)[:200] for r in side) for side in (a, b)]
            if old != now:
                only_old, only_new = old - now, now - old
                lines.append(f"ROWVALUE|{table}.{column}|only older {dict(only_old.most_common(4))}|only newer {dict(only_new.most_common(4))}")
    for table in sorted(set(new) - set(first)):
        if new[table]:
            lines.append(f"NEWTABLE|{table}|{len(new[table])} rows")
    summary = f"ROWCOMPARE|{len(set(first) & set(new))} tables, {len(lines)} differences"
    with open(args.out, "w") as f:
        f.write("\n".join([summary] + lines) + "\n")
    print(summary)


def digest(content):
    return hashlib.sha256(content.encode()).hexdigest()


def fingerprint(args):
    _, columns = layout(args, args.db)
    like = json.load(open(args.like)) if args.like else {}
    result = {}
    for table, cols in columns.items():
        # Columns by name, so that a column the newer build adds does not change the checksums.
        names = [n for n in (like[table]["columns"] if table in like else sorted(cols)) if n in cols]
        real = next(iter(cols.values()))["table"]
        selected = [quote(args.vendor, cols[n]["name"]) for n in names]
        if args.vendor == "postgres":
            selected = [f"coalesce({c}::text, '<null>')" for c in selected]
        rows = query(args, args.db, f"SELECT {', '.join(selected)} FROM {quote(args.vendor, real)};")
        rows = [["<null>" if v is None else v.hex() if isinstance(v, bytes) else str(v) for v in row] for row in rows]
        result[table] = {"rows": len(rows), "digest": digest("".join(sorted(digest("|".join(row)) for row in rows))), "columns": names,
                         "sums": {n: digest("".join(sorted(digest(row[i]) for row in rows))) for i, n in enumerate(names)}}
    with open(args.out, "w") as f:
        json.dump(result, f)


def data(args):
    """Rows are counted against the database before the duplicate rows were added, so that removing
    those is not a loss. Content is compared with the database as the upgrade found it."""
    seeded, before, after = (json.load(open(p)) for p in (args.unseeded, args.before, args.after))
    lost = same = 0
    for table, was in sorted(before.items()):
        now, minimum = after.get(table), seeded.get(table, {"rows": 0})["rows"]
        if now is None:
            print(f"DATA|{table}|the table is gone; it had {was['rows']} rows")
            lost += 1
        elif now["rows"] < minimum:
            print(f"DATA|{table}|rows went from {was['rows']} to {now['rows']}; {minimum} were there before the duplicates")
            lost += 1
        elif now["digest"] != was["digest"]:
            changed = [n for n, digest in was["sums"].items() if now["sums"].get(n) != digest]
            print(f"DATA|{table}|rows {was['rows']} -> {now['rows']}|columns that differ: {', '.join(changed)}")
        else:
            same += 1
    print(f"DATA|{same} of {len(before)} tables are exactly as before; {lost} lost rows")


parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
sub = parser.add_subparsers(required=True)
for name, function, options in [("seed", seed, ["container", "upgrade", "reference"]), ("schema", schema, ["container", "upgrade", "reference"]),
                                ("fingerprint", fingerprint, ["container", "db", "out"]),
                                ("nulls", nulls, ["container", "db"]),
                                ("rows", rows, ["container", "db", "out"]), ("compare-rows", compare_rows, ["first", "new", "out"]), ("data", data, ["unseeded", "before", "after"])]:
    p = sub.add_parser(name)
    p.set_defaults(run=function)
    if name not in ("data", "compare-rows"):
        p.add_argument("--vendor", choices=["postgres", "mysql", "oracle"], default="postgres")
    for option in options:
        p.add_argument(f"--{option}", required=True)
    if name == "fingerprint":
        p.add_argument("--like")
arguments = parser.parse_args()
arguments.run(arguments)

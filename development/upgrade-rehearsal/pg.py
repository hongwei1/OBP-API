#!/usr/bin/env python3
"""PostgreSQL side of the upgrade rehearsal. It does for Postgres what the .sql files do for SQL Server.

  seed         adds rows the newer schema cannot take as they are (see README.md)
  schema       checks that the upgraded database has every unique index and NOT NULL column
  fingerprint  writes the row count and a checksum of every table to a file
  data         compares two fingerprints and names the tables that lost or changed rows

It runs psql inside the database container, so it needs no driver.
"""
import argparse, csv, io, json, re, subprocess, sys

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


def query(container, db, sql):
    out = subprocess.run(["docker", "exec", "-i", container, "psql", "-U", "postgres", "-d", db, "-v", "ON_ERROR_STOP=1", "-q", "--csv", "-t"],
                         input=sql, capture_output=True, text=True)
    if out.returncode:
        raise RuntimeError(out.stderr.strip())
    return [row for row in csv.reader(io.StringIO(out.stdout)) if row]


def layout(container, db):
    unique = {(t, c) for t, c in query(container, db, UNIQUE)}
    columns = {}
    for table, column, kind, size, nullable, default in query(container, db, COLUMNS):
        columns.setdefault(table, {})[column] = (kind, int(size), nullable == "YES", default)
    return unique, columns


def value(kind, size, role, row):
    """role: 'key' is the same in both rows, 'other' differs because another unique index has it, 'plain' is what Mapper writes."""
    text, number = "char" in kind or kind == "text", kind in ("bigint", "integer", "smallint", "numeric", "double precision", "real")
    if text:
        content = {"key": "rehearsal", "other": f"r{row}" + "x" * 30, "plain": ""}[role]
        return "'" + (content[:size] if size else content) + "'"
    if number:
        return {"key": "1", "other": str(900000 + row), "plain": "0"}[role]
    if kind == "boolean":
        return "true" if role == "key" else "false"
    if "timestamp" in kind or kind == "date":
        return {"key": "'2020-01-01'", "other": f"'2020-01-0{row}'", "plain": "NULL"}[role]
    return "NULL"


def seed(args):
    old_unique, old = layout(args.container, args.upgrade)
    new_unique, new = layout(args.container, args.reference)
    wanted = [(t, c, "new unique index") for t, c in sorted(new_unique - old_unique) if t in old]
    for table, columns in new.items():
        for name, (_, _, nullable, default) in columns.items():
            if table in old and not nullable and not default and (name not in old[table] or old[table][name][2]):
                wanted.append((table, "", f"NOT NULL column {name}"))
    for table, key, reason in wanted:
        print(f"CANDIDATE|{table}|{key}|{reason}")
        keys, others = set(key.split(",")), {c for t, cs in old_unique if t == table for c in cs.split(",")}
        names = [c for c, (_, _, _, default) in old[table].items() if "nextval" not in default]
        rows = []
        for row in (1, 2):
            rows.append("(" + ", ".join(value(*old[table][c][:2], "key" if c in keys else "other" if c in others else "plain", row) for c in names) + ")")
        columns = ", ".join(f'"{c}"' for c in names)
        try:
            query(args.container, args.upgrade, f'INSERT INTO "{table}" ({columns}) VALUES {", ".join(rows)};')
            print(f"SEEDED|{table}|{key}|2 rows with the same key")
        except RuntimeError as e:
            print(f"SKIPPED|{table}|{key}|the older schema refuses it: {str(e).splitlines()[0]}")

    # Cases the comparison of the two schemas cannot find; add one when a changeset or a migration needs it.
    for name, sql in {
        # Pull request 3018: the older build keys a record by space, entity and record id.
        "the same record id in two Dynamic Entities": """
            INSERT INTO dynamicdata (dynamicdataid, dynamicentityname, datajson, ispersonalentity)
            VALUES ('rehearsal-same-id', 'rehearsal_one', '{"name":"a"}', false), ('rehearsal-same-id', 'rehearsal_two', '{"name":"b"}', false);""",
        # The older build keys a grant by space, entity, record and user.
        "the same record id and user in two Dynamic Entities' access lists": """
            INSERT INTO dynamicdataaccess (dynamicdataid, userid, entityname)
            VALUES ('rehearsal-same-id', 'rehearsal-user', 'rehearsal_one'), ('rehearsal-same-id', 'rehearsal-user', 'rehearsal_two');""",
        # The older build no longer has the unique index on the social media handle.
        "the same social media handle at two banks": """
            INSERT INTO mappedsocialmedia (mbank, mcustomernumber, mtype, mhandle)
            VALUES ('obp-bank-x-gh', 'rehearsal-1', 't', 'h'), ('obp-bank-y-gh', 'rehearsal-1', 't', 'h');""",
        "a metric url longer than an index can hold": """
            INSERT INTO metricarchive (url, correlationid) SELECT string_agg(md5(i::text), ''), 'rehearsal' FROM generate_series(1, 200) i;""",
    }.items():
        try:
            query(args.container, args.upgrade, sql)
            print(f"SEEDED|{name}|known case")
        except RuntimeError as e:
            print(f"SKIPPED|{name}|{str(e).splitlines()[0]}")


def schema(args):
    unique, columns = layout(args.container, args.upgrade)
    wanted_unique, wanted = layout(args.container, args.reference)
    missing = [f"unique index|{t}|{c}" for t, c in sorted(wanted_unique - unique)]
    notes = [f"unique index|{t}|{c}" for t, c in sorted(unique - wanted_unique)]
    for table, cols in wanted.items():
        if BACKUP.search(table):
            continue
        if table not in columns:
            missing.append(f"table|{table}|")
            continue
        for name, (kind, size, nullable, _) in cols.items():
            have = columns[table].get(name)
            if have is None and (table, name) in UNUSED:
                notes.append(f"column not added|{table}|{name}: {UNUSED[table, name]}")
            elif have is None:
                missing.append(f"column|{table}|{name}")
            elif not nullable and have[2]:
                missing.append(f"NOT NULL column|{table}|{name}")
            elif have[:2] != (kind, size):
                notes.append(f"column type|{table}|{name}: upgraded {have[0]}({have[1]}), from scratch {kind}({size})")
    notes += [f"table|{t}|" for t in sorted(set(columns) - set(wanted)) if not BACKUP.search(t)]
    for line in missing:
        print("MISSING|" + line)
    for line in notes:
        print("ONLYUPGRADED|" + line)
    if missing:
        sys.exit(1)
    print(f"OK|{len(wanted)} tables, {len(wanted_unique)} unique indexes and every NOT NULL column are in the upgraded database")


def fingerprint(args):
    _, columns = layout(args.container, args.db)
    like = json.load(open(args.like)) if args.like else {}
    result = {}
    for table, cols in columns.items():
        # Columns by name, so that a column the newer build adds does not change the checksums.
        names = [n for n in (like[table]["columns"] if table in like else sorted(cols)) if n in cols]
        sums = ", ".join(f'coalesce(md5(string_agg(md5(coalesce("{n}"::text, \'<null>\')), \'\' ORDER BY md5(coalesce("{n}"::text, \'<null>\')))), \'\')' for n in names)
        row = " || '|' || ".join(f'coalesce("{n}"::text, \'<null>\')' for n in names)
        count, digest = query(args.container, args.db, f'SELECT count(*), coalesce(md5(string_agg(md5(r), \'\' ORDER BY md5(r))), \'\') FROM (SELECT {row} AS r FROM "{table}") x;')[0]
        per_column = query(args.container, args.db, f'SELECT {sums} FROM "{table}";')[0]
        result[table] = {"rows": int(count), "md5": digest, "columns": names, "sums": dict(zip(names, per_column))}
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
        elif now["md5"] != was["md5"]:
            changed = [n for n, digest in was["sums"].items() if now["sums"].get(n) != digest]
            print(f"DATA|{table}|rows {was['rows']} -> {now['rows']}|columns that differ: {', '.join(changed)}")
        else:
            same += 1
    print(f"DATA|{same} of {len(before)} tables are exactly as before; {lost} lost rows")


parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
sub = parser.add_subparsers(required=True)
for name, function, options in [("seed", seed, ["container", "upgrade", "reference"]), ("schema", schema, ["container", "upgrade", "reference"]),
                                ("fingerprint", fingerprint, ["container", "db", "out"]), ("data", data, ["unseeded", "before", "after"])]:
    p = sub.add_parser(name)
    p.set_defaults(run=function)
    for option in options:
        p.add_argument(f"--{option}", required=True)
    if name == "fingerprint":
        p.add_argument("--like")
arguments = parser.parse_args()
arguments.run(arguments)

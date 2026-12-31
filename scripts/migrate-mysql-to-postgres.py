#!/usr/bin/env python3
"""
Idempotent MySQL -> PostgreSQL business-data migration for java-harness.

Design:
  * Reads the source MySQL database inside a consistent read-only snapshot
    (never writes/deletes source rows or the source database).
  * Preserves all source primary keys / IDs (including users admin=1,
    Cruise=3, mofete=4), then resets PostgreSQL sequences to MAX(id)+1.
  * Idempotent/re-runnable: every table is upserted with
    INSERT ... ON CONFLICT (<primary key>) DO UPDATE; each table runs in its
    own PostgreSQL transaction, so a failed table is rolled back cleanly and
    can be resumed by re-running the same command.
  * Verifies per-table row counts and order-independent SHA-256 checksums of
    canonicalized rows; resets and verifies sequences.
  * Existing pgvector derived index: optionally copies public.harness_vector_index
    from another database on the same PostgreSQL instance (e.g. the old
    `postgres` database containing 23 knowledge + 38 memory vectors) into the
    target database before/after business data import; validates row counts
    and source_id coverage. Missing vectors can be rebuilt by the application
    endpoints POST /api/knowledge/vectors/rebuild and
    POST /api/memory/vectors/rebuild.
  * Special/legacy tables: `test_case` (historical empty table) is migrated for
    table parity. Legacy PostgreSQL `public.vector_store` and
    `public.knowledge_chunk_vec` are NOT business truth tables and are left
    untouched in their old database as archive; current derived vectors live in
    harness_vector_index.

Environment/CLI credentials (no hardcoded passwords):
  MySQL: MYSQL_HOST, MYSQL_PORT, MYSQL_USER, MYSQL_PASSWORD, MYSQL_DATABASE
  PG:    POSTGRES_HOST/PGHOST, POSTGRES_PORT/PGPORT,
         POSTGRES_USER/PGUSER, POSTGRES_PASSWORD/PGPASSWORD,
         POSTGRES_DB/PGDATABASE

Examples:
  MYSQL_PASSWORD=*** POSTGRES_PASSWORD=*** \
  python scripts/migrate-mysql-to-postgres.py --dry-run

  MYSQL_HOST=127.0.0.1 MYSQL_PORT=3306 MYSQL_USER=root MYSQL_PASSWORD=*** \
  POSTGRES_HOST=127.0.0.1 POSTGRES_PORT=5433 POSTGRES_USER=postgres \
  POSTGRES_PASSWORD=*** POSTGRES_DB=uct8086_ai \
  python scripts/migrate-mysql-to-postgres.py \
      --copy-vector-from-db postgres
"""
from __future__ import annotations

import argparse
import datetime as dt
import decimal
import hashlib
import json
import os
import sys
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple

try:
    import pymysql
    import psycopg2
    from psycopg2.extras import execute_values
except ImportError as exc:  # pragma: no cover
    print(
        "[migrate] ERROR: missing Python dependency: %s. Install pymysql and psycopg2-binary." % exc,
        file=sys.stderr,
    )
    raise SystemExit(2)


DEFAULT_EXCLUDES = {
    # Legacy PG-only tables are not in MySQL; if a MySQL DB ever has these names
    # they are derived/rebuildable and intentionally not treated as truth tables.
    "vector_store",
    "knowledge_chunk_vec",
}
VECTOR_TABLE = "harness_vector_index"
VECTOR_COLUMNS = [
    "id",
    "source_type",
    "source_id",
    "document_id",
    "memory_id",
    "user_id",
    "visibility",
    "collection",
    "status",
    "scope_type",
    "scope_id",
    "category",
    "kind",
    "embedding_model",
    "dimensions",
    "content_hash",
    "version",
    "metadata",
    "embedding",
    "created_at",
    "updated_at",
]


def qident(name: str) -> str:
    return '"' + name.replace('"', '""') + '"'


def qi(schema: str, table: str) -> str:
    return qident(schema) + "." + qident(table)


def env_first(*names: str, default: Optional[str] = None) -> Optional[str]:
    for name in names:
        value = os.environ.get(name)
        if value is not None and value != "":
            return value
    return default


def parse_args(argv: Sequence[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Idempotent MySQL -> PostgreSQL business data migration (preserve IDs)."
    )
    parser.add_argument("--mysql-host", default=env_first("MYSQL_HOST", default="127.0.0.1"))
    parser.add_argument("--mysql-port", type=int, default=int(env_first("MYSQL_PORT", default="3306")))
    parser.add_argument("--mysql-user", default=env_first("MYSQL_USER", default="root"))
    parser.add_argument("--mysql-password", default=env_first("MYSQL_PASSWORD", "MYSQL_PWD", default=""))
    parser.add_argument("--mysql-database", default=env_first("MYSQL_DATABASE", default="uct8086_ai"))
    parser.add_argument(
        "--pg-host", "--postgres-host",
        dest="pg_host",
        default=env_first("POSTGRES_HOST", "PGHOST", default="127.0.0.1"),
    )
    parser.add_argument(
        "--pg-port", "--postgres-port",
        dest="pg_port",
        type=int,
        default=int(env_first("POSTGRES_PORT", "PGPORT", default="5432")),
    )
    parser.add_argument(
        "--pg-user", "--postgres-user",
        dest="pg_user",
        default=env_first("POSTGRES_USER", "PGUSER", default="postgres"),
    )
    parser.add_argument(
        "--pg-password", "--postgres-password",
        dest="pg_password",
        default=env_first("POSTGRES_PASSWORD", "PGPASSWORD", default=""),
    )
    parser.add_argument(
        "--pg-database", "--postgres-db",
        dest="pg_db",
        default=env_first("POSTGRES_DB", "PGDATABASE", default="uct8086_ai"),
    )
    parser.add_argument("--tables", default="", help="Comma-separated table allow-list (default: all source base tables).")
    parser.add_argument("--exclude", default="", help="Comma-separated extra tables to skip.")
    parser.add_argument("--dry-run", action="store_true", help="Only inspect row counts / target schema; write nothing.")
    parser.add_argument("--skip-verify", action="store_true", help="Skip row count/checksum verification.")
    parser.add_argument(
        "--copy-vector-from-db",
        default="",
        help="Optional source database on the same PostgreSQL instance containing public.harness_vector_index to copy.",
    )
    parser.add_argument(
        "--truncate-target",
        action="store_true",
        help="Destructive opt-in: TRUNCATE selected target tables before loading (for an exact clean re-sync).",
    )
    parser.add_argument("--batch-size", type=int, default=500)
    return parser.parse_args(argv)


def connect_mysql(args: argparse.Namespace):
    conn = pymysql.connect(
        host=args.mysql_host,
        port=args.mysql_port,
        user=args.mysql_user,
        password=args.mysql_password,
        database=args.mysql_database,
        charset="utf8mb4",
        autocommit=False,
    )
    with conn.cursor() as cur:
        cur.execute("SET SESSION TRANSACTION ISOLATION LEVEL REPEATABLE READ")
        cur.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT")
    return conn


def connect_pg(args: argparse.Namespace, dbname: Optional[str] = None):
    return psycopg2.connect(
        host=args.pg_host,
        port=args.pg_port,
        user=args.pg_user,
        password=args.pg_password,
        dbname=dbname or args.pg_db,
        connect_timeout=10,
    )


def list_mysql_tables(mysql_conn, database: str) -> List[str]:
    with mysql_conn.cursor() as cur:
        cur.execute(
            "SELECT TABLE_NAME FROM information_schema.TABLES "
            "WHERE TABLE_SCHEMA=%s AND TABLE_TYPE='BASE TABLE' ORDER BY TABLE_NAME",
            (database,),
        )
        return [row[0] for row in cur.fetchall()]


def list_mysql_columns(mysql_conn, database: str, table: str) -> List[str]:
    with mysql_conn.cursor() as cur:
        cur.execute(
            "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
            "WHERE TABLE_SCHEMA=%s AND TABLE_NAME=%s ORDER BY ORDINAL_POSITION",
            (database, table),
        )
        return [row[0] for row in cur.fetchall()]


def list_mysql_pk(mysql_conn, database: str, table: str) -> List[str]:
    with mysql_conn.cursor() as cur:
        cur.execute(
            "SELECT COLUMN_NAME FROM information_schema.STATISTICS "
            "WHERE TABLE_SCHEMA=%s AND TABLE_NAME=%s AND INDEX_NAME='PRIMARY' "
            "ORDER BY SEQ_IN_INDEX",
            (database, table),
        )
        return [row[0] for row in cur.fetchall()]


def pg_table_columns(pg_conn, table: str) -> Dict[str, str]:
    with pg_conn.cursor() as cur:
        cur.execute(
            "SELECT column_name, data_type FROM information_schema.columns "
            "WHERE table_schema='public' AND table_name=%s ORDER BY ordinal_position",
            (table,),
        )
        return {row[0]: row[1] for row in cur.fetchall()}


def pg_primary_key(pg_conn, table: str) -> List[str]:
    with pg_conn.cursor() as cur:
        cur.execute(
            "SELECT kcu.column_name "
            "FROM information_schema.table_constraints tc "
            "JOIN information_schema.key_column_usage kcu "
            "  ON tc.constraint_name = kcu.constraint_name "
            " AND tc.table_schema = kcu.table_schema "
            " AND tc.table_name = kcu.table_name "
            "WHERE tc.table_schema='public' AND tc.table_name=%s "
            "  AND tc.constraint_type='PRIMARY KEY' "
            "ORDER BY kcu.ordinal_position",
            (table,),
        )
        return [row[0] for row in cur.fetchall()]


def convert_value(value: Any, pg_type: str) -> Any:
    if value is None:
        return None
    if pg_type == "boolean":
        if isinstance(value, bool):
            return value
        if isinstance(value, (bytes, bytearray)):
            value = value.decode("utf-8", "ignore")
        if isinstance(value, str):
            return value.strip().lower() in ("1", "true", "t", "yes", "y")
        return bool(value)
    if pg_type in ("timestamp without time zone", "timestamp with time zone", "date"):
        if isinstance(value, str):
            text = value.strip()
            if text in ("", "0000-00-00", "0000-00-00 00:00:00"):
                return None
            try:
                parsed = dt.datetime.fromisoformat(text.replace("Z", "+00:00"))
                if pg_type == "timestamp without time zone" and parsed.tzinfo is not None:
                    parsed = parsed.replace(tzinfo=None)
                return parsed if pg_type != "date" else parsed.date()
            except ValueError:
                return None
        if isinstance(value, dt.datetime) and pg_type == "timestamp without time zone" and value.tzinfo is not None:
            return value.replace(tzinfo=None)
        return value
    if pg_type in ("double precision", "real"):
        try:
            return float(value)
        except (TypeError, ValueError):
            return None
    if pg_type in ("bigint", "integer", "smallint"):
        if isinstance(value, bool):
            return int(value)
        try:
            return int(value)
        except (TypeError, ValueError):
            return None
    if pg_type in ("numeric", "decimal"):
        if isinstance(value, decimal.Decimal):
            return value
        return decimal.Decimal(str(value))
    return value


def canonical(value: Any) -> Any:
    """Deterministic, type-normalised representation for checksum comparison."""
    if value is None:
        return None
    if isinstance(value, bool):
        return ["bool", value]
    if isinstance(value, decimal.Decimal):
        return ["num", format(value, "f")]
    if isinstance(value, float):
        return ["float", repr(value)]
    if isinstance(value, dt.datetime):
        return ["ts", value.replace(tzinfo=None).isoformat(sep=" ", timespec="microseconds")]
    if isinstance(value, dt.date):
        return ["date", value.isoformat()]
    if isinstance(value, (bytes, bytearray)):
        return ["bytes", bytes(value).hex()]
    if isinstance(value, memoryview):
        return ["bytes", bytes(value).hex()]
    if isinstance(value, str):
        return ["str", value]
    if isinstance(value, int):
        return ["int", value]
    return ["other", str(value)]


def table_checksum(rows: Iterable[Sequence[Any]], columns: Sequence[str]) -> Tuple[int, str]:
    digest = hashlib.sha256()
    count = 0
    for row in rows:
        payload = [columns[i] + "=" + json.dumps(canonical(v), ensure_ascii=False, separators=(",", ":"))
                   for i, v in enumerate(row)]
        digest.update(("\x1f".join(payload) + "\x1e").encode("utf-8"))
        count += 1
    return count, digest.hexdigest()


def fetch_rows(conn, schema: str, table: str, columns: Sequence[str], order_by: Sequence[str], is_mysql: bool):
    if is_mysql:
        col_sql = ", ".join("`" + c.replace("`", "``") + "`" for c in columns)
        order_sql = ", ".join("`" + c.replace("`", "``") + "`" for c in order_by)
        sql = f"SELECT {col_sql} FROM `{table}`" + (f" ORDER BY {order_sql}" if order_by else "")
        with conn.cursor() as cur:
            cur.execute(sql)
            return cur.fetchall()
    col_sql = ", ".join(qident(c) for c in columns)
    order_sql = ", ".join(qident(c) for c in order_by)
    sql = f"SELECT {col_sql} FROM {qi(schema, table)}" + (f" ORDER BY {order_sql}" if order_by else "")
    with conn.cursor() as cur:
        cur.execute(sql)
        return cur.fetchall()


def migrate_table(mysql_conn, mysql_db: str, pg_conn, table: str, batch_size: int, args) -> Dict[str, Any]:
    src_cols = list_mysql_columns(mysql_conn, mysql_db, table)
    src_pk = list_mysql_pk(mysql_conn, mysql_db, table)
    tgt_types = pg_table_columns(pg_conn, table)
    if not tgt_types:
        raise RuntimeError(
            f"target PostgreSQL table public.{table} does not exist; run docker/postgres/init "
            f"scripts (or docker/postgres/migrate.sh) first"
        )
    missing_cols = [c for c in src_cols if c not in tgt_types]
    if missing_cols:
        raise RuntimeError(
            f"target PostgreSQL table public.{table} is missing columns {missing_cols}; "
            f"apply the latest docker/postgres/init schema first"
        )
    columns = src_cols
    tgt_pk = pg_primary_key(pg_conn, table)
    pk = tgt_pk or src_pk
    if not pk:
        raise RuntimeError(f"table {table} has no primary key; refusing non-idempotent load")

    order_by = pk
    # Fetch in PK order for deterministic checksum.
    with mysql_conn.cursor() as cur:
        col_sql = ", ".join("`" + c.replace("`", "``") + "`" for c in columns)
        order_sql = ", ".join("`" + c.replace("`", "``") + "`" for c in order_by)
        cur.execute(f"SELECT {col_sql} FROM `{table}` ORDER BY {order_sql}")
        raw_rows = cur.fetchall()
    rows = [
        [convert_value(value, tgt_types[col]) for value, col in zip(row, columns)]
        for row in raw_rows
    ]
    if args.dry_run:
        return {"table": table, "rows": len(rows), "columns": len(columns), "pk": pk}

    pk_idx = [columns.index(c) for c in pk]
    non_pk = [c for c in columns if c not in pk]
    cols_sql = ", ".join(qident(c) for c in columns)
    pk_sql = ", ".join(qident(c) for c in pk)
    if non_pk:
        update_sql = ", ".join(f"{qident(c)} = EXCLUDED.{qident(c)}" for c in non_pk)
        conflict_sql = f"ON CONFLICT ({pk_sql}) DO UPDATE SET {update_sql}"
    else:
        conflict_sql = f"ON CONFLICT ({pk_sql}) DO NOTHING"
    insert_sql = f"INSERT INTO {qi('public', table)} ({cols_sql}) VALUES %s {conflict_sql}"

    with pg_conn:
        with pg_conn.cursor() as cur:
            if rows:
                for start in range(0, len(rows), max(1, batch_size)):
                    batch_rows = rows[start:start + max(1, batch_size)]
                    execute_values(cur, insert_sql, batch_rows, page_size=max(1, batch_size))
    return {"table": table, "rows": len(rows), "columns": len(columns), "pk": pk}


def reset_sequences(pg_conn, tables: Sequence[str]) -> List[Tuple[str, str]]:
    results: List[Tuple[str, str]] = []
    with pg_conn:
        with pg_conn.cursor() as cur:
            for table in tables:
                cur.execute(
                    "SELECT column_name FROM information_schema.columns "
                    "WHERE table_schema='public' AND table_name=%s AND column_name='id'",
                    (table,),
                )
                if not cur.fetchone():
                    continue
                cur.execute("SELECT pg_get_serial_sequence(%s, 'id')", (f"public.{table}",))
                row = cur.fetchone()
                seq = row[0] if row else None
                if not seq:
                    continue
                cur.execute(f"SELECT COALESCE(MAX(id), 0) FROM {qi('public', table)}")
                max_id = cur.fetchone()[0] or 0
                next_val = int(max_id) + 1
                cur.execute("SELECT setval(%s, %s, false)", (seq, next_val))
                results.append((table, f"next={next_val}"))
    return results


def verify_tables(mysql_conn, mysql_db: str, pg_conn, tables: Sequence[str], pg_types_by_table) -> List[Dict[str, Any]]:
    failures: List[Dict[str, Any]] = []
    reports: List[Dict[str, Any]] = []
    for table in tables:
        src_cols = list_mysql_columns(mysql_conn, mysql_db, table)
        tgt_types = pg_types_by_table[table]
        src_pk = list_mysql_pk(mysql_conn, mysql_db, table)
        tgt_pk = pg_primary_key(pg_conn, table) or src_pk
        with mysql_conn.cursor() as cur:
            col_sql = ", ".join("`" + c.replace("`", "``") + "`" for c in src_cols)
            order_sql = ", ".join("`" + c.replace("`", "``") + "`" for c in tgt_pk)
            cur.execute(f"SELECT {col_sql} FROM `{table}` ORDER BY {order_sql}")
            src_rows_raw = cur.fetchall()
        src_rows = [
            tuple(convert_value(v, tgt_types[c]) for v, c in zip(row, src_cols))
            for row in src_rows_raw
        ]
        with pg_conn.cursor() as cur:
            tgt_col_sql = ", ".join(qident(c) for c in src_cols)
            tgt_order_sql = ", ".join(qident(c) for c in tgt_pk)
            cur.execute(
                f"SELECT {tgt_col_sql} FROM {qi('public', table)} ORDER BY {tgt_order_sql}"
            )
            tgt_rows = cur.fetchall()
        src_count, src_sum = table_checksum(src_rows, src_cols)
        tgt_count, tgt_sum = table_checksum(tgt_rows, src_cols)
        ok = src_count == tgt_count and src_sum == tgt_sum
        reports.append({
            "table": table,
            "source_rows": src_count,
            "target_rows": tgt_count,
            "checksum": tgt_sum[:16],
            "ok": ok,
        })
        if not ok:
            failures.append(reports[-1])
    if failures:
        raise RuntimeError(f"verification failed for tables: {[f['table'] for f in failures]}")
    return reports


def copy_vector_index(args: argparse.Namespace, target_pg) -> Dict[str, Any]:
    src_db = args.copy_vector_from_db
    if not src_db:
        return {}
    if src_db == args.pg_db:
        raise RuntimeError("--copy-vector-from-db must differ from target POSTGRES_DB")
    src_pg = connect_pg(args, dbname=src_db)
    try:
        with src_pg.cursor() as cur:
            cur.execute("SELECT to_regclass('public.harness_vector_index')")
            if not cur.fetchone()[0]:
                raise RuntimeError(f"source database '{src_db}' has no public.harness_vector_index table")
            cur.execute(
                "SELECT " + ", ".join(
                    "metadata::text" if c == "metadata" else
                    "embedding::text" if c == "embedding" else qident(c)
                    for c in VECTOR_COLUMNS
                ) + " FROM public.harness_vector_index ORDER BY id"
            )
            rows = cur.fetchall()
            cur.execute(
                "SELECT source_type, COUNT(*) FROM public.harness_vector_index GROUP BY source_type ORDER BY source_type"
            )
            src_dist = {row[0]: row[1] for row in cur.fetchall()}
            cur.execute("SELECT source_type, source_id FROM public.harness_vector_index")
            src_ids = {(row[0], row[1]) for row in cur.fetchall()}
            cur.execute("SELECT pg_get_serial_sequence('public.harness_vector_index', 'id')")
            src_seq = cur.fetchone()[0]
    finally:
        src_pg.close()
    if not rows:
        return {"source_db": src_db, "copied": 0, "distribution": {}, "note": "source vector table is empty"}

    # Target vector table schema may have its own sequence name; use vector id from source
    # only when no conflicting row exists, otherwise update all derived fields by unique key.
    cols_sql = ", ".join(
        qident(c) if c not in ("metadata", "embedding") else qident(c)
        for c in VECTOR_COLUMNS
    )
    placeholders = []
    for c in VECTOR_COLUMNS:
        if c == "metadata":
            placeholders.append("%s::jsonb")
        elif c == "embedding":
            placeholders.append("%s::vector")
        else:
            placeholders.append("%s")
    template = "(" + ", ".join(placeholders) + ")"
    non_pk = [c for c in VECTOR_COLUMNS if c not in ("id", "source_type", "source_id")]
    update_sql = ", ".join(f"{qident(c)} = EXCLUDED.{qident(c)}" for c in non_pk)
    sql = (
        f"INSERT INTO public.harness_vector_index ({cols_sql}) VALUES %s "
        f"ON CONFLICT (source_type, source_id) DO UPDATE SET {update_sql}"
    )
    with target_pg:
        with target_pg.cursor() as cur:
            # Avoid PK(id) collisions on re-run with a partially populated target:
            # if a different source key already owns the same id, let the target
            # sequence allocate a new id and keep the existing row id.
            cur.execute("SELECT id, source_type, source_id FROM public.harness_vector_index")
            existing_rows = cur.fetchall()
            existing = {(r[1], r[2]): r[0] for r in existing_rows}
            existing_ids = {r[0] for r in existing_rows}
            next_id = (max(existing_ids) if existing_ids else 0) + 1
            effective_rows = []
            for row in rows:
                row_list = list(row)
                key = (row_list[1], row_list[2])
                if key not in existing and row_list[0] in existing_ids:
                    # Never overwrite a different vector row's primary key on re-run:
                    # allocate the next id while upserting by (source_type, source_id).
                    row_list[0] = next_id
                    next_id += 1
                effective_rows.append(row_list)
            if effective_rows:
                execute_values(cur, sql, effective_rows, template=template, page_size=200)

    with target_pg.cursor() as cur:
        cur.execute(
            "SELECT source_type, COUNT(*) FROM public.harness_vector_index GROUP BY source_type ORDER BY source_type"
        )
        tgt_dist = {row[0]: row[1] for row in cur.fetchall()}
        cur.execute("SELECT source_type, source_id FROM public.harness_vector_index")
        tgt_ids = {(row[0], row[1]) for row in cur.fetchall()}
    missing = src_ids - tgt_ids
    if missing:
        raise RuntimeError(f"vector copy incomplete: missing {len(missing)} (source_type, source_id) rows")
    if tgt_dist != src_dist:
        raise RuntimeError(f"vector distribution mismatch source={src_dist} target={tgt_dist}")
    return {
        "source_db": src_db,
        "copied": len(rows),
        "distribution": tgt_dist,
        "source_sequence": src_seq,
    }


def main(argv: Sequence[str]) -> int:
    args = parse_args(argv)
    if args.mysql_database == args.pg_db and args.mysql_host == args.pg_host and args.mysql_port == args.pg_port:
        print("[migrate] ERROR: source MySQL and target PostgreSQL point to the same endpoint", file=sys.stderr)
        return 2
    if not args.pg_password:
        print("[migrate] ERROR: POSTGRES_PASSWORD (or --pg-password) is required", file=sys.stderr)
        return 2
    if not args.mysql_password:
        print("[migrate] ERROR: MYSQL_PASSWORD (or --mysql-password) is required (read-only source access)", file=sys.stderr)
        return 2

    print(
        f"[migrate] source MySQL {args.mysql_host}:{args.mysql_port}/{args.mysql_database} "
        f"-> target PostgreSQL {args.pg_host}:{args.pg_port}/{args.pg_db} (dryRun={args.dry_run})"
    )
    mysql_conn = connect_mysql(args)
    pg_conn = connect_pg(args)
    try:
        with pg_conn.cursor() as cur:
            cur.execute("SELECT current_database(), current_schema()")
            db_name, schema = cur.fetchone()
            if db_name != args.pg_db:
                raise RuntimeError(f"connected PostgreSQL database '{db_name}' != requested '{args.pg_db}'")
            cur.execute("SELECT to_regclass('public.auth_user') IS NOT NULL")
            if not cur.fetchone()[0]:
                raise RuntimeError(
                    "target PostgreSQL schema is not initialized; run docker/postgres/init scripts "
                    "or docker/postgres/migrate.sh first"
                )
        all_tables = list_mysql_tables(mysql_conn, args.mysql_database)
        if args.tables.strip():
            requested = [t.strip() for t in args.tables.split(",") if t.strip()]
            unknown = [t for t in requested if t not in all_tables]
            if unknown:
                raise RuntimeError(f"--tables contains unknown source MySQL tables: {unknown}")
            tables = [t for t in all_tables if t in requested]
        else:
            tables = list(all_tables)
        excludes = set(DEFAULT_EXCLUDES)
        excludes.update(t.strip() for t in args.exclude.split(",") if t.strip())
        tables = [t for t in tables if t not in excludes]
        print(f"[migrate] tables ({len(tables)}): {', '.join(tables)}")

        pg_types_by_table = {t: pg_table_columns(pg_conn, t) for t in tables}
        for t in tables:
            if not pg_types_by_table[t]:
                raise RuntimeError(f"target table public.{t} is missing; initialize PostgreSQL schema first")

        if args.truncate_target and not args.dry_run:
            # Ordered TRUNCATE ... CASCADE on the selected target tables only, in one
            # transaction. Opt-in for exact re-sync; normal re-runs are idempotent upserts.
            with pg_conn:
                with pg_conn.cursor() as cur:
                    target_list = ", ".join(qi("public", t) for t in tables)
                    cur.execute(f"TRUNCATE TABLE {target_list} RESTART IDENTITY")
            print(f"[migrate] truncated {len(tables)} target tables (--truncate-target)")

        results = []
        for table in tables:
            info = migrate_table(mysql_conn, args.mysql_database, pg_conn, table, args.batch_size, args)
            results.append(info)
            print(f"[migrate] {'would migrate' if args.dry_run else 'migrated'} {table}: rows={info['rows']} columns={info['columns']} pk={info['pk']}")

        if not args.dry_run:
            seqs = reset_sequences(pg_conn, tables)
            for table, desc in seqs:
                print(f"[migrate] sequence reset {table}.id ({desc})")

            if not args.skip_verify:
                report = verify_tables(mysql_conn, args.mysql_database, pg_conn, tables, pg_types_by_table)
                for item in report:
                    mark = "OK" if item["ok"] else "MISMATCH"
                    print(
                        f"[verify] {item['table']}: source={item['source_rows']} target={item['target_rows']} "
                        f"sha256={item['checksum']} {mark}"
                    )
                print(f"[verify] all {len(report)} tables match row count + canonical checksum")

            vector_info = copy_vector_index(args, pg_conn)
            if vector_info:
                print(
                    f"[vector] copied public.harness_vector_index from '{vector_info['source_db']}': "
                    f"rows={vector_info['copied']} distribution={vector_info['distribution']}"
                )
                # Return sequence is owned by target table id column if any ids were backfilled.
                reset_sequences(pg_conn, [VECTOR_TABLE])
            with pg_conn.cursor() as cur:
                cur.execute(
                    "SELECT source_type, COUNT(*) FROM public.harness_vector_index "
                    "GROUP BY source_type ORDER BY source_type"
                )
                dist = {r[0]: r[1] for r in cur.fetchall()}
                cur.execute(
                    "SELECT COUNT(*) FROM harness_knowledge_chunk WHERE level='child' AND status='active'"
                )
                expected_knowledge = cur.fetchone()[0]
                cur.execute("SELECT COUNT(*) FROM harness_memory WHERE status='active' AND deleted_at IS NULL")
                expected_memory = cur.fetchone()[0]
            print(
                f"[vector] target harness_vector_index distribution={dist}; "
                f"business active child chunks={expected_knowledge}, active memories={expected_memory}"
            )
            print("[migrate] NOTE: source MySQL data was left unchanged (read-only snapshot).")
            print(
                "[migrate] If the target vector rows are missing/partial, rebuild them after switch via "
                "POST /api/knowledge/vectors/rebuild and POST /api/memory/vectors/rebuild."
            )
        else:
            print("[migrate] dry-run complete; nothing was written to PostgreSQL or MySQL.")
        mysql_conn.rollback()
        return 0
    except Exception as exc:
        try:
            mysql_conn.rollback()
        except Exception:
            pass
        try:
            pg_conn.rollback()
        except Exception:
            pass
        print(f"[migrate] ERROR: {exc}", file=sys.stderr)
        print(
            "[migrate] rollback guidance: source MySQL was not modified; the failing PostgreSQL table "
            "transaction was rolled back. Fix the error and re-run the same command (idempotent upsert). "
            "For a full restart of target tables, restore from an earlier PostgreSQL backup or drop/recreate "
            "the target database and re-apply docker/postgres/init then re-run this migration.",
            file=sys.stderr,
        )
        return 1
    finally:
        mysql_conn.close()
        pg_conn.close()


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))

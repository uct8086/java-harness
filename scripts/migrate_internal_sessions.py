"""One-off maintenance helper: mark legacy sub-agent sessions as internal.

Originally written for MySQL; now operates on the single PostgreSQL truth source.

1. Ensure `harness_session.internal` exists (idempotent ADD COLUMN IF NOT EXISTS;
   the normal schema in docker/postgres/init/03-business-schema.sql already has it).
2. Show recent sessions so sub-agent sessions can be identified.
3. Mark candidate sessions by id (dry-run by default; pass --apply to write).
4. Clear Redis session-list ZSET cache so the list rebuilds from DB.

Credentials come from the environment (POSTGRES_HOST/PORT/USER/PASSWORD/DB,
or PGHOST/PGPORT/PGUSER/PGPASSWORD/PGDATABASE); no password is hardcoded.
"""
import os
import sys

import psycopg2


def _env(*names, default=""):
    for name in names:
        value = os.environ.get(name)
        if value is not None and value != "":
            return value
    return default


POSTGRES = dict(
    host=_env("POSTGRES_HOST", "PGHOST", default="127.0.0.1"),
    port=int(_env("POSTGRES_PORT", "PGPORT", default="5432")),
    user=_env("POSTGRES_USER", "PGUSER", default="postgres"),
    password=_env("POSTGRES_PASSWORD", "PGPASSWORD", default=""),
    dbname=_env("POSTGRES_DB", "PGDATABASE", default="uct8086_ai"),
)
REDIS_HOST = _env("REDIS_HOST", default="127.0.0.1")
REDIS_PORT = int(_env("REDIS_PORT", default="6379"))


def main():
    if not POSTGRES["password"]:
        raise SystemExit("POSTGRES_PASSWORD (or PGPASSWORD) is required")
    apply = "--apply" in sys.argv
    conn = psycopg2.connect(**POSTGRES)
    cursor = conn.cursor()

    # 1. ensure column exists (idempotent PostgreSQL DDL)
    cursor.execute(
        "ALTER TABLE harness_session ADD COLUMN IF NOT EXISTS internal BOOLEAN NOT NULL DEFAULT FALSE"
    )
    conn.commit()
    print("[OK] column harness_session.internal ensured")

    # 2. show recent sessions
    cursor.execute(
        "SELECT id, name, message_count, internal, created_at FROM harness_session "
        "ORDER BY created_at DESC LIMIT 20"
    )
    rows = cursor.fetchall()
    print("\nrecent sessions (id | name | msg_count | internal | created_at):")
    for r in rows:
        print(" ", r[0], "|", r[1], "|", r[2], "|", r[3], "|", r[4])

    # 3. mark sub-agent sessions: created by old AgentTool code, name LIKE 'session-%'
    #    with few messages, exclude any explicitly named sessions. Dry-run first.
    cursor.execute(
        "SELECT id, name, message_count FROM harness_session "
        "WHERE internal = FALSE AND name LIKE 'session-%' AND message_count <= 4"
    )
    candidates = cursor.fetchall()
    print("\ncandidate sub-agent sessions to hide:")
    for r in candidates:
        print(" ", r[0], "|", r[1], "|", r[2])

    if apply and candidates:
        ids = [r[0] for r in candidates]
        fmt = ",".join(["%s"] * len(ids))
        cursor.execute(f"UPDATE harness_session SET internal = TRUE WHERE id IN ({fmt})", ids)
        conn.commit()
        print(f"[OK] marked {cursor.rowcount} sessions internal=true")
    conn.close()

    # 4. clear redis session-list cache (best effort)
    if apply:
        try:
            import redis
            r = redis.Redis(host=REDIS_HOST, port=REDIS_PORT, decode_responses=True)
            keys = list(r.scan_iter("harness:session:zset:*"))
            if keys:
                r.delete(*keys)
            print(f"[OK] cleared {len(keys)} redis zset keys")
        except Exception as e:
            print(f"[WARN] redis cleanup skipped: {e}")

    print("\ndone" + (" (applied)" if apply else " (dry-run, re-run with --apply)"))


if __name__ == "__main__":
    main()

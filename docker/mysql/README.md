# Legacy MySQL schema (reference only)

This directory is kept only as the historical MySQL 8 source-schema reference for
backup/rollback and for cross-checking the PostgreSQL migration.

The application no longer depends on MySQL at runtime:

- Authoritative schema/seed/index SQL lives in `docker/postgres/init/`.
- Application data source is PostgreSQL (`POSTGRES_*` / `SPRING_DATASOURCE_*`).
- Data migration tool: `scripts/migrate-mysql-to-postgres.py`.
- Source backup tool: `scripts/backup-mysql.sh`.

Do not mount or execute these MySQL scripts in the current deployment.

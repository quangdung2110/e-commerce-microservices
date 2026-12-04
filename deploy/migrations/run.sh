#!/bin/sh
# Up only. Application rollbacks never run database down migrations.
set -eu
case "${MIGRATION_SERVICE:-}" in
  product-service|review-service|promotion-service|inventory-service|order-service|payment-service)
    : "${FLYWAY_URL:?required}" "${FLYWAY_USER:?required}" "${FLYWAY_PASSWORD:?required}"
    export FLYWAY_LOCATIONS="filesystem:/sql/java/$MIGRATION_SERVICE"
    export FLYWAY_CLEAN_DISABLED=true FLYWAY_CONNECT_RETRIES=30 FLYWAY_VALIDATE_MIGRATION_NAMING=true
    case "$MIGRATION_SERVICE" in
      product-service|order-service|promotion-service) migration-tools preflight ;;
      review-service) export FLYWAY_INIT_SQL="${FLYWAY_INIT_SQL:-SET lock_timeout = '2s'}" ;;
    esac
    if /flyway/flyway migrate > /tmp/migration.log 2>&1; then
      if [ "$MIGRATION_SERVICE" = review-service ]; then
        migration-tools review-backfill
      fi
      echo 'Flyway migration completed'
    else
      echo 'Flyway migration failed; database connection details redacted' >&2
      exit 1
    fi
    ;;
  auth-service|user-service|notification-service)
    : "${MIGRATE_DATABASE_URL:?required}"
    case "$MIGRATION_SERVICE" in
      user-service|notification-service) migration-tools preflight ;;
    esac
    if /usr/local/bin/migrate -path "/sql/go/$MIGRATION_SERVICE" -database "$MIGRATE_DATABASE_URL" up > /tmp/migration.log 2>&1; then
      if [ "$MIGRATION_SERVICE" = user-service ]; then
        migration-tools verify-schema
      fi
      echo 'Go migration completed'
    else
      echo 'Go migration failed; database connection details redacted' >&2
      exit 1
    fi
    ;;
  *) echo 'Unknown migration owner; refusing to run' >&2; exit 2 ;;
esac

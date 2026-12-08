package main

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"net/url"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/lib/pq"
)

const (
	batchSizeDefault  = 500
	batchDelayDefault = 100
)

func main() {
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	if len(os.Args) != 2 {
		fmt.Fprintln(os.Stderr, "Expected preflight, verify-schema, or review-backfill")
		os.Exit(2)
	}
	if err := execute(ctx, os.Getenv("MIGRATION_SERVICE"), os.Args[1]); err != nil {
		var pgError *pq.Error
		var diagnostic diagnosticError
		switch {
		case errors.As(err, &pgError):
			fmt.Fprintf(os.Stderr, "Migration database check failed (SQLSTATE %s)\n", pgError.Code)
		case errors.As(err, &diagnostic):
			fmt.Fprintln(os.Stderr, diagnostic)
		default:
			fmt.Fprintln(os.Stderr, "Migration database check interrupted or connection unavailable")
		}
		os.Exit(1)
	}
}

type diagnosticError string

func (e diagnosticError) Error() string { return string(e) }

func execute(ctx context.Context, service, operation string) error {
	dsn, fallbackDSN, err := databaseURLs(service)
	if err != nil {
		return err
	}
	db, err := openDatabase(ctx, dsn, fallbackDSN)
	if err != nil {
		return err
	}
	defer db.Close()

	switch operation {
	case "preflight":
		return preflight(ctx, db, service)
	case "verify-schema":
		var ready bool
		if err := db.QueryRowContext(ctx, `
			SELECT to_regclass('"user".user_profiles') IS NOT NULL
				AND to_regclass('"user".user_addresses') IS NOT NULL
				AND EXISTS (
					SELECT 1 FROM pg_attribute
					WHERE attrelid = to_regclass('"user".user_preferences')
					  AND attname = 'revision' AND NOT attisdropped
				)
		`).Scan(&ready); err != nil {
			return err
		}
		if !ready {
			return diagnosticError("User schema verification failed: the canonical tables or preference revision are missing")
		}
		return nil
	case "review-backfill":
		return reviewBackfill(ctx, db)
	default:
		return diagnosticError("Unknown migration check")
	}
}

func openDatabase(ctx context.Context, dsn, fallbackDSN string) (*sql.DB, error) {
	connect, cancel := context.WithTimeout(ctx, 45*time.Second)
	defer cancel()
	for {
		db, err := sql.Open("postgres", dsn)
		if err != nil {
			return nil, err
		}
		db.SetMaxOpenConns(1)
		err = db.PingContext(connect)
		if err == nil {
			return db, nil
		}
		db.Close()
		if fallbackDSN != "" && errors.Is(err, pq.ErrSSLNotSupported) {
			dsn, fallbackDSN = fallbackDSN, ""
			continue
		}
		if connect.Err() != nil {
			return nil, err
		}
		if err := wait(connect, time.Second); err != nil {
			return nil, err
		}
	}
}

func databaseURLs(service string) (dsn, fallbackDSN string, err error) {
	fromJDBC := service != "user-service" && service != "notification-service"
	raw := os.Getenv("MIGRATE_DATABASE_URL")
	if fromJDBC {
		raw = strings.TrimPrefix(os.Getenv("FLYWAY_URL"), "jdbc:")
	}
	parsed, err := url.Parse(raw)
	if err != nil || (parsed.Scheme != "postgresql" && parsed.Scheme != "postgres") || parsed.Host == "" {
		return "", "", diagnosticError("Migration checks require a PostgreSQL connection URL")
	}
	params, err := url.ParseQuery(parsed.RawQuery)
	if err != nil {
		return "", "", diagnosticError("Invalid PostgreSQL connection options")
	}
	if fromJDBC {
		// The release DSN uses JDBC currentSchema and libpq takes search_path.
		if schema := params.Get("currentSchema"); schema != "" {
			params.Set("search_path", schema)
			params.Del("currentSchema")
		}
		if timeout := params.Get("connectTimeout"); timeout != "" {
			params.Set("connect_timeout", timeout)
			params.Del("connectTimeout")
		}
		if appName := params.Get("ApplicationName"); appName != "" {
			params.Set("application_name", appName)
			params.Del("ApplicationName")
		}
		if params.Get("sslmode") == "" && strings.EqualFold(params.Get("ssl"), "true") {
			params.Set("sslmode", "verify-full")
		}
		params.Del("ssl")
		parsed.User = url.UserPassword(os.Getenv("FLYWAY_USER"), os.Getenv("FLYWAY_PASSWORD"))
	} else {
		for key := range params {
			if strings.HasPrefix(key, "x-") {
				params.Del(key)
			}
		}
	}
	if params.Get("connect_timeout") == "" {
		params.Set("connect_timeout", "5")
	}
	// Match JDBC's default and explicit prefer mode. Verification modes never
	// fall back, including when certificate or hostname verification fails.
	prefer := fromJDBC && (params.Get("sslmode") == "" || params.Get("sslmode") == "prefer")
	if prefer {
		params.Set("sslmode", "disable")
		parsed.RawQuery = params.Encode()
		fallbackDSN = parsed.String()
		params.Set("sslmode", "require")
	}
	parsed.RawQuery = params.Encode()
	return parsed.String(), fallbackDSN, nil
}

func preflight(ctx context.Context, db *sql.DB, service string) error {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()

	switch service {
	case "user-service":
		var legacy bool
		if err := db.QueryRowContext(ctx, `
			SELECT to_regclass('public.user_profiles') IS NOT NULL
				OR to_regclass('public.user_preferences') IS NOT NULL
		`).Scan(&legacy); err != nil {
			return err
		}
		if legacy {
			return diagnosticError("Legacy User schema detected: the public tables need a reviewed data upgrade before migrate up")
		}
		var pendingConsentChange bool
		if err := db.QueryRowContext(ctx, `
			SELECT EXISTS (
				SELECT 1 FROM pg_attribute a
				JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
				WHERE a.attrelid = to_regclass('"user".user_preferences')
				  AND a.attname = 'marketing_enabled' AND NOT a.attisdropped
				  AND pg_get_expr(d.adbin, d.adrelid) = 'true'
			)
		`).Scan(&pendingConsentChange); err != nil {
			return err
		}
		return requireQuiescence(pendingConsentChange, service)
	case "product-service":
		var history bool
		if err := db.QueryRowContext(ctx, "SELECT to_regclass('flyway_schema_history') IS NOT NULL").Scan(&history); err != nil {
			return err
		}
		if history {
			var legacy bool
			if err := db.QueryRowContext(ctx, `
				SELECT EXISTS (
					SELECT 1 FROM flyway_schema_history
					WHERE success AND script IN (
						'V1__initial_schema.sql', 'V2__add_outbox_partition_index.sql', 'V3__add_debezium_metadata.sql'
					)
				)
			`).Scan(&legacy); err != nil {
				return err
			}
			if legacy {
				return diagnosticError("Legacy Product Flyway history detected: the deployed V1-V3 need a reviewed data upgrade")
			}
		}
		return requireMaintenance(ctx, db, "product_markdown_projection", "inactive_reason", service)
	case "order-service":
		return requireMaintenance(ctx, db, "order_item_lines", "delivery_reference", service)
	case "promotion-service":
		return requireMaintenance(ctx, db, "promotion_command_receipts", "migration_record_id", service)
	case "notification-service":
		return requireMaintenance(ctx, db, "notification_delivery", "source", service)
	default:
		return diagnosticError("Unknown migration owner for preflight")
	}
}

func requireMaintenance(ctx context.Context, db *sql.DB, table, requiredColumn, service string) error {
	var pending bool
	if err := db.QueryRowContext(ctx, `
		SELECT to_regclass($1) IS NOT NULL AND NOT EXISTS (
			SELECT 1 FROM pg_attribute
			WHERE attrelid = to_regclass($1) AND attname = $2 AND NOT attisdropped
		)
	`, table, requiredColumn).Scan(&pending); err != nil {
		return err
	}
	return requireQuiescence(pending, service)
}

func requireQuiescence(pending bool, service string) error {
	if pending && os.Getenv("MIGRATION_LEGACY_WRITERS_QUIESCED") != "true" {
		return diagnosticError(service + ": pending migration is incompatible with old writers; drain the old workloads before the maintenance upgrade")
	}
	return nil
}

type reviewProgress struct {
	phase                           string
	repaired, unresolved, conflicts int64
}

func reviewBackfill(ctx context.Context, db *sql.DB) error {
	size, err := intSetting("MIGRATION_REVIEW_BATCH_SIZE", batchSizeDefault, 1, 5000)
	if err != nil {
		return err
	}
	delay, err := intSetting("MIGRATION_REVIEW_BATCH_DELAY_MS", batchDelayDefault, 0, 10000)
	if err != nil {
		return err
	}
	failures := 0
	for {
		progress, err := reviewBatch(ctx, db, size)
		if err != nil {
			failures++
			if failures >= 5 || !retryableBatchError(err) {
				return err
			}
			fmt.Fprintln(os.Stderr, "Review backfill batch rolled back; retrying from its durable checkpoint")
			if err := wait(ctx, time.Duration(failures)*time.Second); err != nil {
				return err
			}
			size = max(1, size/2)
			continue
		}
		failures = 0
		if progress.phase == "done" {
			fmt.Printf("Review edit timestamps: %d repaired, %d without unique evidence, %d conflicts\n",
				progress.repaired, progress.unresolved, progress.conflicts)
			if progress.conflicts != 0 {
				return diagnosticError("Review backfill found conflicting timestamps; reconcile the evidence before rollout")
			}
			return nil
		}
		if err := wait(ctx, time.Duration(delay)*time.Millisecond); err != nil {
			return err
		}
	}
}

func retryableBatchError(err error) bool {
	var pgError *pq.Error
	if !errors.As(err, &pgError) {
		return false
	}
	switch pgError.Code {
	case "55P03", "40P01", "40001", "57014":
		return true
	default:
		return false
	}
}

func reviewBatch(ctx context.Context, db *sql.DB, size int) (reviewProgress, error) {
	var progress reviewProgress
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return progress, err
	}
	defer tx.Rollback()
	if _, err := tx.ExecContext(ctx, "SET LOCAL lock_timeout = '2s'; SET LOCAL statement_timeout = '30s'"); err != nil {
		return progress, err
	}
	if err := tx.QueryRowContext(ctx,
		"SELECT phase, repaired, unresolved, conflicts FROM review.backfill_content_edits($1)", size,
	).Scan(&progress.phase, &progress.repaired, &progress.unresolved, &progress.conflicts); err != nil {
		return progress, err
	}
	return progress, tx.Commit()
}

func intSetting(name string, fallback, min, max int) (int, error) {
	if raw := os.Getenv(name); raw != "" {
		value, err := strconv.Atoi(raw)
		if err != nil || value < min || value > max {
			return 0, diagnosticError(fmt.Sprintf("%s must be between %d and %d", name, min, max))
		}
		return value, nil
	}
	return fallback, nil
}

func wait(ctx context.Context, duration time.Duration) error {
	timer := time.NewTimer(duration)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return nil
	}
}

-- Existing databases only. Run via D1 migrations after schema.sql and the
-- targetless-UPSERT Worker. Wrangler applies the entire migration atomically.
-- Copy both tables before replacing either. No rows are merged or discarded.
CREATE TABLE daily_stats_next (
    day TEXT NOT NULL,
    version_code INTEGER NOT NULL,
    version_name TEXT NOT NULL,
    android_api INTEGER NOT NULL,
    webview_major TEXT NOT NULL,
    abi TEXT NOT NULL,
    lang TEXT NOT NULL,
    dau INTEGER NOT NULL DEFAULT 0,
    mau INTEGER NOT NULL DEFAULT 0,
    first_installs INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (day, version_code, version_name, android_api, webview_major, abi, lang)
);
INSERT INTO daily_stats_next SELECT
    day, version_code, version_name, android_api, webview_major, abi, lang, dau, mau, first_installs
FROM daily_stats;

CREATE TABLE crash_groups_next (
    fingerprint TEXT NOT NULL,
    version_code INTEGER NOT NULL,
    kind TEXT NOT NULL,
    version_name TEXT NOT NULL,
    exception_class TEXT NOT NULL,
    sample_message TEXT NOT NULL,
    sample_stack TEXT NOT NULL,
    android_api INTEGER NOT NULL,
    webview_major TEXT NOT NULL,
    abi TEXT NOT NULL DEFAULT 'unknown',
    last_screen TEXT NOT NULL,
    count INTEGER NOT NULL DEFAULT 1,
    first_seen TEXT NOT NULL,
    last_seen TEXT NOT NULL,
    PRIMARY KEY (fingerprint, version_code, version_name)
);
INSERT INTO crash_groups_next SELECT
    fingerprint, version_code, kind, version_name, exception_class, sample_message, sample_stack,
    android_api, webview_major, abi, last_screen, count, first_seen, last_seen
FROM crash_groups;

DROP TABLE daily_stats;
DROP TABLE crash_groups;
ALTER TABLE daily_stats_next RENAME TO daily_stats;
ALTER TABLE crash_groups_next RENAME TO crash_groups;
CREATE INDEX idx_daily_stats_day ON daily_stats(day DESC);
CREATE INDEX idx_crash_groups_last_seen ON crash_groups(last_seen DESC);
CREATE INDEX idx_crash_groups_count ON crash_groups(count DESC);

-- A legacy database may still contain text samples awaiting retention cleanup.
-- Enforce the same constraints as a fresh schema on all new or changed samples.
CREATE TRIGGER check_crash_insert BEFORE INSERT ON crash_groups
WHEN NEW.sample_message != '' OR NOT json_valid(NEW.sample_stack) OR json_type(NEW.sample_stack) != 'array'
BEGIN
    SELECT RAISE(ABORT, 'Invalid crash sample');
END;
CREATE TRIGGER check_crash_update BEFORE UPDATE OF sample_message, sample_stack ON crash_groups
WHEN NEW.sample_message != '' OR NOT json_valid(NEW.sample_stack) OR json_type(NEW.sample_stack) != 'array'
BEGIN
    SELECT RAISE(ABORT, 'Invalid crash sample');
END;

CREATE TRIGGER daily_bucket_added AFTER INSERT ON daily_stats BEGIN
    UPDATE telemetry_row_counts SET rows_used = rows_used + 1 WHERE metric = 'daily';
END;
CREATE TRIGGER daily_bucket_removed AFTER DELETE ON daily_stats BEGIN
    UPDATE telemetry_row_counts SET rows_used = rows_used - 1 WHERE metric = 'daily';
END;
CREATE TRIGGER crash_group_added AFTER INSERT ON crash_groups BEGIN
    UPDATE telemetry_row_counts SET rows_used = rows_used + 1 WHERE metric = 'crash';
END;
CREATE TRIGGER crash_group_removed AFTER DELETE ON crash_groups BEGIN
    UPDATE telemetry_row_counts SET rows_used = rows_used - 1 WHERE metric = 'crash';
END;
INSERT OR REPLACE INTO telemetry_row_counts SELECT 'daily', COUNT(*) FROM daily_stats;
INSERT OR REPLACE INTO telemetry_row_counts SELECT 'crash', COUNT(*) FROM crash_groups;

-- Pure Browser anonymous telemetry & crash aggregation schema.
-- Privacy invariant: zero IP addresses, zero device IDs, zero browsing URLs or user content.
-- CREATE TABLE does not change older keys. After updating the Worker, existing
-- databases also need migrations/0001_version_identity.sql via D1 migrations.

CREATE TABLE IF NOT EXISTS daily_stats (
    day TEXT NOT NULL,
    version_code INTEGER NOT NULL,
    version_name TEXT NOT NULL,
    android_api INTEGER NOT NULL,
    webview_major TEXT NOT NULL,
    abi TEXT NOT NULL,
    lang TEXT NOT NULL,
    dau INTEGER NOT NULL DEFAULT 0,
    mau INTEGER NOT NULL DEFAULT 0,
    -- Legacy column name. Counts the first local report, including upgrades and data resets.
    first_installs INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (day, version_code, version_name, android_api, webview_major, abi, lang)
);

CREATE INDEX IF NOT EXISTS idx_daily_stats_day ON daily_stats(day DESC);

CREATE TABLE IF NOT EXISTS crash_groups (
    fingerprint TEXT NOT NULL,
    version_code INTEGER NOT NULL,
    kind TEXT NOT NULL,
    version_name TEXT NOT NULL,
    exception_class TEXT NOT NULL,
    -- Existing D1 databases use these column names. Store only an empty placeholder and frames.
    sample_message TEXT NOT NULL CHECK (sample_message = ''),
    sample_stack TEXT NOT NULL CHECK (json_valid(sample_stack) AND json_type(sample_stack) = 'array'),
    android_api INTEGER NOT NULL,
    webview_major TEXT NOT NULL,
    abi TEXT NOT NULL DEFAULT 'unknown',
    last_screen TEXT NOT NULL,
    count INTEGER NOT NULL DEFAULT 1,
    first_seen TEXT NOT NULL,
    last_seen TEXT NOT NULL,
    PRIMARY KEY (fingerprint, version_code, version_name)
);

CREATE INDEX IF NOT EXISTS idx_crash_groups_last_seen ON crash_groups(last_seen DESC);
CREATE INDEX IF NOT EXISTS idx_crash_groups_count ON crash_groups(count DESC);

-- Bound distinct rows across all isolates. Existing buckets can still be incremented when full.
CREATE TABLE IF NOT EXISTS telemetry_row_counts (
    metric TEXT PRIMARY KEY,
    rows_used INTEGER NOT NULL
);
CREATE TRIGGER IF NOT EXISTS daily_bucket_added AFTER INSERT ON daily_stats BEGIN
    UPDATE telemetry_row_counts SET rows_used = rows_used + 1 WHERE metric = 'daily';
END;
CREATE TRIGGER IF NOT EXISTS daily_bucket_removed AFTER DELETE ON daily_stats BEGIN
    UPDATE telemetry_row_counts SET rows_used = rows_used - 1 WHERE metric = 'daily';
END;
CREATE TRIGGER IF NOT EXISTS crash_group_added AFTER INSERT ON crash_groups BEGIN
    UPDATE telemetry_row_counts SET rows_used = rows_used + 1 WHERE metric = 'crash';
END;
CREATE TRIGGER IF NOT EXISTS crash_group_removed AFTER DELETE ON crash_groups BEGIN
    UPDATE telemetry_row_counts SET rows_used = rows_used - 1 WHERE metric = 'crash';
END;

-- Initialize after the triggers exist so an upgrade also accounts for preexisting rows.
INSERT OR REPLACE INTO telemetry_row_counts SELECT 'daily', COUNT(*) FROM daily_stats;
INSERT OR REPLACE INTO telemetry_row_counts SELECT 'crash', COUNT(*) FROM crash_groups;

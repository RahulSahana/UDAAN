package com.example.demoFde_01.crawl;

import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class CrawlTrackingRepository {

    private final JdbcTemplate jdbcTemplate;

    private final RowMapper<CrawlRecord> rowMapper = (rs, rowNum) -> {
        Timestamp checkedTs = rs.getTimestamp("last_checked_at");
        Timestamp changedTs = rs.getTimestamp("last_changed_at");
        return new CrawlRecord(
                rs.getString("url"),
                rs.getString("content_hash"),
                rs.getString("title"),
                CrawlStatus.valueOf(rs.getString("status")),
                checkedTs != null ? checkedTs.toInstant() : null,
                changedTs != null ? changedTs.toInstant() : null,
                rs.getInt("chunk_count"),
                rs.getString("error_message")
        );
    };

    public CrawlTrackingRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    public void initSchema() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS crawl_records (
                    url VARCHAR(2048) PRIMARY KEY,
                    content_hash VARCHAR(64),
                    title VARCHAR(1024),
                    status VARCHAR(32) NOT NULL,
                    last_checked_at TIMESTAMP NOT NULL,
                    last_changed_at TIMESTAMP,
                    chunk_count INT NOT NULL DEFAULT 0,
                    error_message VARCHAR(4000)
                )
                """);
        jdbcTemplate.execute("""
                CREATE INDEX IF NOT EXISTS idx_crawl_records_hash
                ON crawl_records(content_hash)
                """);
    }

    public Optional<CrawlRecord> findByUrl(String url) {
        List<CrawlRecord> results = jdbcTemplate.query(
                "SELECT * FROM crawl_records WHERE url = ?",
                rowMapper,
                url
        );
        return results.stream().findFirst();
    }

    public Optional<CrawlRecord> findFirstOkByContentHash(String contentHash) {
        if (contentHash == null || contentHash.isBlank()) {
            return Optional.empty();
        }
        List<CrawlRecord> results = jdbcTemplate.query(
                "SELECT * FROM crawl_records WHERE content_hash = ? AND status = 'OK' LIMIT 1",
                rowMapper,
                contentHash
        );
        return results.stream().findFirst();
    }

    public List<CrawlRecord> findAllActive() {
        return jdbcTemplate.query(
                "SELECT * FROM crawl_records WHERE status <> 'REMOVED'",
                rowMapper
        );
    }

    public List<CrawlRecord> findByStatus(CrawlStatus status) {
        return jdbcTemplate.query(
                "SELECT * FROM crawl_records WHERE status = ? ORDER BY last_checked_at DESC",
                rowMapper,
                status.name()
        );
    }

    public void upsert(CrawlRecord record) {
        int updated = jdbcTemplate.update("""
                UPDATE crawl_records
                SET content_hash = ?,
                    title = ?,
                    status = ?,
                    last_checked_at = ?,
                    last_changed_at = ?,
                    chunk_count = ?,
                    error_message = ?
                WHERE url = ?
                """,
                record.contentHash(),
                record.title(),
                record.status().name(),
                toTimestamp(record.lastCheckedAt()),
                toTimestamp(record.lastChangedAt()),
                record.chunkCount(),
                record.errorMessage(),
                record.url()
        );

        if (updated == 0) {
            jdbcTemplate.update("""
                    INSERT INTO crawl_records (
                        url, content_hash, title, status,
                        last_checked_at, last_changed_at, chunk_count, error_message
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    record.url(),
                    record.contentHash(),
                    record.title(),
                    record.status().name(),
                    toTimestamp(record.lastCheckedAt()),
                    toTimestamp(record.lastChangedAt()),
                    record.chunkCount(),
                    record.errorMessage()
            );
        }
    }

    public void touchLastChecked(String url, Instant checkedAt) {
        jdbcTemplate.update(
                "UPDATE crawl_records SET last_checked_at = ? WHERE url = ?",
                toTimestamp(checkedAt),
                url
        );
    }

    private Timestamp toTimestamp(Instant instant) {
        return instant != null ? Timestamp.from(instant) : null;
    }
}

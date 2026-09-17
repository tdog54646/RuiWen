-- Additive migration; run explicitly against an existing database before the new backend.
CREATE TABLE IF NOT EXISTS search_documents (
    post_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
    title VARCHAR(256) NULL,
    body MEDIUMTEXT NOT NULL,
    content_sha256 CHAR(64) NULL,
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS rag_index_state (
    post_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
    generation BIGINT UNSIGNED NOT NULL DEFAULT 0,
    active_version VARCHAR(64) NULL,
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS rag_chunks (
    point_id CHAR(36) NOT NULL PRIMARY KEY,
    post_id BIGINT UNSIGNED NOT NULL,
    version VARCHAR(64) NOT NULL,
    position INT NOT NULL,
    content MEDIUMTEXT NOT NULL,
    title VARCHAR(256) NULL,
    visible VARCHAR(32) NOT NULL,
    creator_id BIGINT UNSIGNED NOT NULL,
    content_sha256 CHAR(64) NULL,
    content_etag VARCHAR(128) NULL,
    content_url TEXT NULL,
    content_object_key VARCHAR(512) NULL,
    KEY ix_rag_chunks_post_version (post_id, version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

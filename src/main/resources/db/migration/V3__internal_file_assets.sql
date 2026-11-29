-- Internal-only file store. Storage no longer exposes a public REST API, so the
-- asset model moves to numeric owner ids that match Auth/User account ids.
--
-- The older `assets` and `asset_access` tables from V2 are left untouched: they
-- are not dropped and no rows are deleted, they are simply no longer used by the
-- service. New code reads and writes the tables below.

CREATE TABLE file_assets (
    file_id UUID PRIMARY KEY,
    owner_user_id BIGINT NOT NULL CHECK (owner_user_id > 0),
    visibility VARCHAR(10) NOT NULL CHECK (visibility IN ('PUBLIC', 'PRIVATE')),
    purpose VARCHAR(30) NOT NULL CHECK (purpose IN
        ('PROFILE_IMAGE', 'COACH_CERTIFICATE', 'ATHLETE_PROGRAM', 'INTERNAL_DOCUMENT')),
    status VARCHAR(10) NOT NULL CHECK (status IN ('ACTIVE', 'DELETED')),
    object_key VARCHAR(80) NOT NULL UNIQUE,
    storage_backend VARCHAR(20) NOT NULL CHECK (storage_backend IN ('filesystem', 's3')),
    original_filename VARCHAR(255) NOT NULL,
    content_type VARCHAR(150) NOT NULL,
    size_bytes BIGINT NOT NULL CHECK (size_bytes > 0 AND size_bytes <= 20971520),
    checksum_sha256 VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    deleted_at TIMESTAMPTZ
);

CREATE INDEX file_assets_owner ON file_assets (owner_user_id, created_at DESC)
    WHERE status = 'ACTIVE';
CREATE INDEX file_assets_purpose ON file_assets (owner_user_id, purpose)
    WHERE status = 'ACTIVE';

-- Explicit read grants for private files. Business services decide who gets one;
-- Storage only records it so a repeated download stays consistent.
CREATE TABLE file_asset_grants (
    file_id UUID NOT NULL REFERENCES file_assets(file_id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL CHECK (user_id > 0),
    granted_by BIGINT NOT NULL CHECK (granted_by > 0),
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (file_id, user_id)
);

CREATE INDEX file_asset_grants_user ON file_asset_grants (user_id, file_id);

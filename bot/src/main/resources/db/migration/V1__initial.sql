CREATE TABLE minecraft_instances (
    id UUID PRIMARY KEY,
    name TEXT NOT NULL UNIQUE,
    ip TEXT NOT NULL,
    port INTEGER NOT NULL,
    modpack TEXT NOT NULL,
    token_hash TEXT NOT NULL,
    category_id TEXT,
    general_channel_id TEXT,
    info_channel_id TEXT,
    connected_channel_id TEXT,
    online BOOLEAN NOT NULL DEFAULT FALSE,
    last_seen_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE applications (
    id UUID PRIMARY KEY,
    discord_user_id TEXT NOT NULL,
    minecraft_name TEXT NOT NULL,
    minecraft_uuid UUID NOT NULL,
    answers JSONB NOT NULL DEFAULT '{}'::jsonb,
    status TEXT NOT NULL,
    deprecated_migration BOOLEAN NOT NULL DEFAULT FALSE,
    staff_votes JSONB NOT NULL DEFAULT '{}'::jsonb,
    applications_channel_id TEXT,
    applications_message_id TEXT,
    submitted_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    decided_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ NOT NULL,
    decision_reason TEXT
);

CREATE UNIQUE INDEX one_open_application_per_user
    ON applications(discord_user_id)
    WHERE status = 'open';

CREATE TABLE whitelist_links (
    discord_user_id TEXT PRIMARY KEY,
    minecraft_uuid UUID NOT NULL UNIQUE,
    minecraft_name TEXT NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    staff_revoked BOOLEAN NOT NULL DEFAULT FALSE,
    approved_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE interaction_logs (
    id BIGSERIAL PRIMARY KEY,
    instance_id UUID NOT NULL,
    minecraft_uuid UUID,
    minecraft_name TEXT,
    action TEXT NOT NULL,
    dimension TEXT,
    x DOUBLE PRECISION,
    y DOUBLE PRECISION,
    z DOUBLE PRECISION,
    target TEXT,
    details JSONB NOT NULL DEFAULT '{}'::jsonb,
    occurred_at TIMESTAMPTZ NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX interaction_logs_query_idx
    ON interaction_logs(instance_id, minecraft_uuid, action, occurred_at DESC);

CREATE TABLE moderation_actions (
    id UUID PRIMARY KEY,
    discord_user_id TEXT NOT NULL,
    guild_id TEXT NOT NULL,
    channel_id TEXT NOT NULL,
    action TEXT NOT NULL,
    success BOOLEAN NOT NULL,
    detail TEXT,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

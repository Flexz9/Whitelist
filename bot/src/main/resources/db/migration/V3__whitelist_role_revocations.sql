ALTER TABLE whitelist_links
    ADD COLUMN staff_revoked BOOLEAN NOT NULL DEFAULT FALSE;

DROP TABLE discord_members;

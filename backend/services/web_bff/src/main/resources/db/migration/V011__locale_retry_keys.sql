-- At most one unresolved write per supported language per browser session.
-- Destroy retries with the session, including on account erasure.
CREATE TABLE web_bff.locale_commands (
    session_hash text NOT NULL REFERENCES web_bff.sessions(session_hash) ON DELETE CASCADE,
    locale text NOT NULL CHECK (locale IN ('ru', 'en')),
    profile_version bigint NOT NULL CHECK (profile_version > 0),
    command_key uuid NOT NULL,
    PRIMARY KEY (session_hash, locale)
);
GRANT SELECT, INSERT, UPDATE, DELETE ON web_bff.locale_commands TO web_bff_app;

-- Authenticated reads must not scan unrelated anonymous sessions to confirm delivery.
CREATE UNIQUE INDEX login_intents_delivery ON web_bff.login_intents (session_hash) WHERE session_hash IS NOT NULL;

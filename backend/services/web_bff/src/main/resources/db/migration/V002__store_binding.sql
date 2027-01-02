CREATE TABLE web_bff.store_binding (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    realm text NOT NULL CHECK (realm IN ('site', 'admin')),
    key_verifier text NOT NULL CHECK (key_verifier ~ '^[A-Za-z0-9_-]{43}$')
);

INSERT INTO web_bff.store_binding (realm, key_verifier) VALUES ('${storeRealm}', '${storeVerifier}');
REVOKE ALL ON web_bff.store_binding FROM PUBLIC, web_bff_app;
GRANT SELECT ON web_bff.store_binding TO web_bff_app;

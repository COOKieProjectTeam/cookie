-- Historical publications do not participate in discovery. Use the existing
-- variant PK for the join to each current revision. Selected metrics and
-- calculated match scores share a sort, and title tokens use substring search.
-- See docs/reviews/recipe-service.md for the 300-card EXPLAIN / write sample.
CREATE INDEX recipes_current ON recipes(status,current_version);

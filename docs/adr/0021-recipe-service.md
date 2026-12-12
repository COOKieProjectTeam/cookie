# 0021. Recipe Service

Accepted 2026-12-12. First installation starts empty.

Recipe owns its culinary dictionary, independent of Food Catalog. Fixed-origin
Identity JWKS enables access without synchronous account reads. Deletion uses
one durable pull consumer. The local account lock precedes both tombstone and
receipt checks. ACK follows commit. Invalid envelopes retain metadata only.

Editors will prepare drafts separately from immutable publications. Each
version freezes its local groups, variants, five nutrient values per line and
calculation version. Purchases use whole servings and exact ratios. A historical
session keeps the composition after entitlement expiry. New uses recheck rights.
No Recipe event producer, cross-service SQL, deployed ingress or diary writes.
See [invariants](../../backend/services/recipe/README.md).

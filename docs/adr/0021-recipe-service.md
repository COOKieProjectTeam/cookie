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

## 2026-12-12 · provider_ready (ADR 0020)

A callee may ship a generated per-service client before the caller when a
workload-restricted endpoint, delegated user validation and HTTP contract tests
exist. The callee may use its own client in tests. Production dependencies
require an implemented edge and explicit permission. Recipe resolves catalog
selections and completed sessions for Nutrition. The diary consumer remains
planned. The same distinction applies to Mobile BFF and Progress.

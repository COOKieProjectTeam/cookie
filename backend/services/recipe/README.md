# Recipe Service

First launch uses an empty database. Base 5786486bcc53f1e16dda6cac9af40088e78310eb.
Food Catalog #61 remained open at 5fa615be7e720405b17a016475cf588239e90f95 on 2026-12-12.

## Invariants

- R01 Culinary ingredients have no Food Catalog identifiers, lookups or events.
- R02 A publication reproduces every amount and nutrient after dictionary edits.
- R03 Each publication has variants and exactly one default.
- R04 One canonical selection fixes lines, steps, quantities, allergens, nutrients and yield.
- R05 Each included line contributes once, including repeated ingredients.
- R06 Cooking and purchasing require whole standard servings in 1..9999.
- R07 A committed account command replay never executes the mutation again.
- R08 One active session per account and card, including simultaneous starts.
- R09 Correcting yield leaves the original batch and downstream facts unchanged.
- R10 Every new use of a protected composition checks current rights.
- R11 Verified account owns each personal resource. Foreign sessions look absent.
- R12 Account reads share a transaction lock. Writes and deletion take it exclusively.
- R13 Checking the tombstone after acquiring that lock prevents resurrection, including replay.
- R14 ACK follows committed inbox and erasure or durable metadata-only quarantine.
- R15 Editorial mutations require independent operator credentials and atomic audit.
- R16 Failure to publish one reviewed draft rolls back the selected group.
- R17 History and immutable revisions resolve without mutable dictionary data.
- R18 Internal resolution requires verified workload and delegated user.

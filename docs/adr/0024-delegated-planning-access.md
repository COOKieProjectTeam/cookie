# Delegated planning access

Status: Accepted

User owns the effective calendar, mandatory exclusions and accepted goals. Recipe owns reviewed configurations.
Planner may ask for one seven-day window per background duty. Every provider independently
authenticates the workload and exactly one of a delegated user token or a planning grant.
Only Recipe with delegated user authority may request the minimal cooking restrictions.

A planning grant is an ES256 JWT of type planning-grant+jwt with a separate issuer and public keys.
It names one audience, one scope, a UUIDv7 account, authorized party meal_planner, subscription period,
grant ID and revision, token ID, issue and expiry times. Lifetime is at most five minutes and ends
no later than the Pro period. A full grant also binds job ID, cycle ID and both inclusive week dates.
Only the activation-scoped user.planning.calendar grant omits the job and dates.
Verify before entering the transaction. Recheck the earliest token or cache expiry after the account lock.
Never persist bearer tokens, raw requests, private issuer keys or claims in job logs.

Pro access and grant issuance have separate contracts. A Pro snapshot never assigns a job.
Planner chooses the cycle, job, grant ID and week. The issuer must independently authorize the
account, current revision, requested scope and window before signing. Recheck the local revision
and request a fresh publication grant before publishing. Previously issued tokens remain usable
until expiry unless an online revision check is available.

Only the dev/test fixture issues grants today. It checks the period against an operator-owned
manifest, limits dates by its own clock and binds a job to its first authorized request in memory.
Production still requires durable duty authorization against the effective User calendar.
No public Planner ingress is authorized by this decision. See ADR 0025 for Pro event delivery.

A shared account lock and a separate tombstone read guard each provider snapshot.
User reads accepted goals by effective date even during a pending assessment. Missing, legacy or
NO_CALORIE_GOAL targets do not authorize generation. User rejects an incomplete commit prefix.
A version digest detects changes between reads. It cannot provide a transaction across services.
Recheck safety at each new use and refuse when it cannot be verified.

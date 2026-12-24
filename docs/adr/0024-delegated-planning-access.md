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

Only the test fixture issues grants today. Its operator-owned manifest lists synthetic period revisions
and preauthorized duties. Read the current revision again before publication. Previously issued tokens
remain usable until expiry unless an online revision check is available. Production has no issuer yet.
No public Planner ingress is authorized by this decision.

A shared account lock and a separate tombstone read guard each provider snapshot.
User reads accepted goals by effective date even during a pending assessment. Missing, legacy or
NO_CALORIE_GOAL targets do not authorize generation. User rejects an incomplete commit prefix.
A version digest detects changes between reads. It cannot provide a transaction across services.
Recheck safety at each new use and refuse when it cannot be verified.

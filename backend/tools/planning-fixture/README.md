# Local planning issuer

Run the planning-fixture application only in a separate dev or test JVM. It binds to loopback
on PORT (default 8099). Set SPRING_PROFILES_ACTIVE exactly to dev or test. Mount a private
ES256 JWK with a key ID at FIXTURE_SIGNING_JWK and a random 32+ character bearer credential
at FIXTURE_CREDENTIAL. Mount only the public JWKS in User and Recipe. Never commit the files.
Use https://planning.fixture.test as the grant issuer.

FIXTURE_MANIFEST points to a JSON array with one synthetic object per account. Each object has
accountId, subscriptionPeriodId, validFrom and validUntil (UTC instants), revision (positive integer),
active (boolean) and assignments (array). Each assignment has jobId, grantId, cycleId, weekStart
and weekEnd. Supply UUIDs, a UUIDv7 account and inclusive ISO dates seven days apart by count.
Replace the file atomically and increase revision to simulate renewal or withdrawal.

Authenticated GET /periods returns that manifest. POST /grant accepts accountId, revision, scope
and an approved jobId (omitted for the initial calendar read). The issuer derives the dates,
cycle and period from the manifest. Each response is bound to a single audience. The fixture
does not represent a production subscription service.

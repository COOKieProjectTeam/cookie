-- Each account has at most one current snapshot. Older periods remain FK targets for closed cycles.
ALTER TABLE subscription_periods DROP CONSTRAINT subscription_periods_status_check,
    ADD CONSTRAINT subscription_periods_status_check CHECK (status IN ('ACTIVE','EXPIRED','REVOKED','CLOSED')),
    ADD COLUMN valid_from_submicro_ns smallint NOT NULL DEFAULT 0 CHECK (valid_from_submicro_ns BETWEEN 0 AND 999),
    ADD COLUMN check_after timestamptz NOT NULL DEFAULT '-infinity';

UPDATE subscription_periods s SET status='CLOSED'
 WHERE status='ACTIVE' AND EXISTS (SELECT FROM subscription_periods newer
      WHERE newer.account_id=s.account_id AND newer.revision>s.revision);
CREATE UNIQUE INDEX one_current_pro_snapshot ON subscription_periods(account_id) WHERE status<>'CLOSED';
CREATE INDEX due_pro_accounts ON subscription_periods(check_after,account_id) WHERE status='ACTIVE';

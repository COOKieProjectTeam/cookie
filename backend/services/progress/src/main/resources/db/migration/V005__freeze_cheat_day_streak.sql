-- Closed results are immutable. Keep CHEAT_DAY_CREDIT readable for older cuts.
ALTER TABLE day_results
    DROP CONSTRAINT day_results_outcome_check,
    ADD CONSTRAINT day_results_outcome_check CHECK (
        outcome IN ('MACROS_MET', 'CHEAT_DAY_CREDIT', 'OUT_OF_TARGET', 'INSUFFICIENT_DATA', 'NOT_APPLICABLE')
        OR (outcome = 'CHEAT_DAY_FROZEN' AND cheat_day AND credit = 0
            AND streak_before IS NOT NULL AND streak_after IS NOT DISTINCT FROM streak_before)
    );

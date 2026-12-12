package com.cookie.identity.persistence

import com.cookie.identity.application.ports.TransactionRunner
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/** Recovery for consumers that missed a deletion beyond the stream's retention window. */
@Component
class AccountDeletionReconciliationJob(
    private val outbox: JdbcOutboxRepository,
    private val transactions: TransactionRunner,
) {
    @Scheduled(fixedDelayString = "\${cookie.identity.deletion-reconciliation-delay:PT30S}")
    fun reconcile() {
        transactions.requiredUnit { outbox.reconcilePendingDeletions() }
    }
}

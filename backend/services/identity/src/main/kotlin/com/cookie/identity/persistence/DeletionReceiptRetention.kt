package com.cookie.identity.persistence

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

@Component
class DeletionReceiptRetention(private val jdbc: JdbcTemplate) {
    @Scheduled(fixedDelayString = "PT1H")
    fun expireReceipts() {
        jdbc.queryForObject("SELECT prune_identity_deletion_receipts()", Int::class.java)
    }
}

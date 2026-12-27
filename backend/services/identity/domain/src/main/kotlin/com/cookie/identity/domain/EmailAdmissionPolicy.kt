package com.cookie.identity.domain

/** Read at admission time. A previous admission must never depend on today's policy. */
class RussianEmailAdmissionPolicy(private val russianDomainsOnly: () -> Boolean = { false }) {
    fun validate(email: CanonicalEmail) {
        if ('.' !in email.asciiDomain || (russianDomainsOnly() && email.topLevelDomain !in RUSSIAN_TLDS)) {
            throw EmailDomainNotAllowedException()
        }
    }

    private companion object {
        val RUSSIAN_TLDS = setOf("ru", "xn--p1ai")
    }
}

class EmailDomainNotAllowedException : InvalidInputException("Email top-level domain is not supported")

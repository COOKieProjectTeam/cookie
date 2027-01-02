package com.cookie.health.persistence

import com.cookie.health.HealthFailure
import com.cookie.platform.web.outgoingTrace
import com.cookie.health.config.HealthProperties
import com.cookie.user.client.UserPlanningClient
import com.cookie.user.client.UserPlanningFailure
import com.cookie.user.client.generated.model.HealthProfile
import com.cookie.user.client.generated.model.HealthProfileQuery
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.stereotype.Component
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

fun interface HealthProfiles {
    fun read(account: UUID, history: Boolean): HealthProfile
}

@Component
class UserHealthProfiles(private val properties: HealthProperties, environment: Environment) : HealthProfiles {
    private val local = environment.acceptsProfiles(Profiles.of("dev", "test"))
    private val users = properties.userOrigin.takeIf { it.isNotBlank() }?.let { UserPlanningClient(URI.create(it), local) }

    override fun read(account: UUID, history: Boolean): HealthProfile = try {
        val file = Path.of(properties.userTokenPath)
        require(Files.isRegularFile(file) && Files.size(file) in 1..16384)
        val token = Files.readString(file).trim()
        val client = requireNotNull(users)
        val trace = outgoingTrace()
        fun page(cursor: Long) = client.call(token) { it.getHealthProfile(HealthProfileQuery(account, history, cursor), trace) }
            .also { require(it.accountId == account && it.profileVersion > 0) }
        val first = page(0L)
        val goals = first.legacyGoals.toMutableList()
        val water = first.legacyHydration.toMutableList()
        var after = 0L
        var next = first.nextRevision
        while (next != null) {
            require(history && next > after)
            after = next
            val continuation = page(after)
            require(continuation.profileVersion == first.profileVersion)
            goals.addAll(continuation.legacyGoals)
            water.addAll(continuation.legacyHydration)
            next = continuation.nextRevision
        }
        first.copy(legacyGoals = goals, legacyHydration = water, nextRevision = null)
    } catch (failure: UserPlanningFailure) {
        when (failure.status) {
            404 -> missing()
            409 -> conflict("PROFILE_INCOMPLETE")
            else -> throw HealthFailure("PROFILE_UNAVAILABLE", 503)
        }
    } catch (_: Exception) {
        throw HealthFailure("PROFILE_UNAVAILABLE", 503)
    }
}

package com.cookie.notification.delivery

import com.cookie.notification.security.EmailAction
import com.cookie.notification.security.VerificationEmail
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class EmailContent(val subject: String, val text: String, val html: String) {
    override fun toString(): String = "EmailContent([redacted])"
}

data class PushContent(val title: String, val body: String)

class NotificationTemplates(private val verificationBase: URI) {
    init {
        require(verificationBase.scheme == "https" && !verificationBase.host.isNullOrBlank())
        require(verificationBase.userInfo == null && verificationBase.query == null && verificationBase.fragment == null)
    }
    fun verification(email: VerificationEmail): EmailContent {
        val en = email.locale.startsWith("en", ignoreCase = true)
        val action = email.action
        val title = when (action) {
            null -> if (en) "Confirm your COOKie email" else "Подтвердите email в COOKie"
            EmailAction.SIGNUP -> if (en) "Finish signing up for Ritoma" else "Завершите регистрацию в Ritoma"
            EmailAction.RESET -> if (en) "Reset your Ritoma password" else "Восстановите пароль Ritoma"
            EmailAction.CHANGE -> if (en) "Verify your new Ritoma email" else "Подтвердите новый email в Ritoma"
            EmailAction.LOGIN -> if (en) "New sign-in to Ritoma" else "Новый вход в Ritoma"
            EmailAction.PASSWORD_CHANGED -> if (en) "Your Ritoma password changed" else "Пароль Ritoma изменён"
            EmailAction.EMAIL_CHANGED -> if (en) "Your Ritoma email changed" else "Адрес для входа в Ritoma изменён"
            EmailAction.FACTOR_CHANGED -> if (en) "Ritoma two-factor settings changed" else "Изменены настройки двухфакторной защиты Ritoma"
        }
        val link: String?
        val instruction: String
        when (action) {
            null -> {
                link = verificationBase.toASCIIString() + "#token=" + URLEncoder.encode(email.token, StandardCharsets.UTF_8)
                instruction = if (en) "Open this link in the browser or app where you signed up."
                    else "Откройте ссылку в браузере или приложении, где начали регистрацию."
            }
            EmailAction.SIGNUP, EmailAction.RESET -> {
                val code = requireNotNull(email.code)
                val challenge = requireNotNull(email.challengeId)
                link = verificationBase.toASCIIString() + "#action=${action.name.lowercase()}&challengeId=$challenge&code=$code"
                instruction = if (en) "Open the link on any device. Or enter the code $code in Ritoma. It expires in 15 minutes. Never share it."
                    else "Ссылку можно открыть на любом устройстве. Или введите в Ritoma код $code. Он действует 15 минут. Никому его не сообщайте."
            }
            EmailAction.CHANGE -> {
                val code = requireNotNull(email.code)
                link = null
                instruction = if (en) "To change your email, enter the one-time code $code in Ritoma. It expires in 15 minutes. Never share it."
                    else "Чтобы сменить почту, введите в Ritoma одноразовый код $code. Он действует 15 минут. Никому его не сообщайте."
            }
            else -> {
                // Security notices may have no language hint. The account owner
                // can read either supported language without a call to User.
                val english = when (action) {
                    EmailAction.LOGIN -> "New sign-in to Ritoma"
                    EmailAction.PASSWORD_CHANGED -> "Your Ritoma password changed"
                    EmailAction.EMAIL_CHANGED -> "Your Ritoma email changed"
                    EmailAction.FACTOR_CHANGED -> "Ritoma two-factor settings changed"
                }
                val helpEn = "If this wasn’t you, open Ritoma directly, reset your password and review your sessions. If you lost access, contact support."
                val helpRu = "Если это были не вы, откройте Ritoma, смените пароль и проверьте сеансы. Если доступ потерян, обратитесь в поддержку."
                val lines = if (en) listOf(title, helpEn) else listOf(title, helpRu, english, helpEn)
                val html = lines.joinToString("") { "<p>${escape(it)}</p>" }
                return EmailContent(title, lines.joinToString("\n\n"), "<html><body>$html</body></html>")
            }
        }
        val ignore = if (en) "If you did not request this email, you can ignore it." else "Если вы не запрашивали письмо, проигнорируйте его."
        val textLink = link?.let { "\n$it" }.orEmpty()
        val htmlLink = link?.let { "<p><a href=\"${escape(it)}\">${escape(title)}</a></p>" }.orEmpty()
        return EmailContent(
            title,
            "$instruction$textLink\n\n$ignore",
            "<html><body><p>${escape(instruction)}</p>$htmlLink<p>${escape(ignore)}</p></body></html>",
        )
    }

    fun push(kind: String, locale: String): PushContent {
        val english = locale.startsWith("en", ignoreCase = true)
        val body = when (kind) {
            "FIRST_PLAN_READY" -> if (english) "Your first menu is ready." else "Ваш первый план готов."
            "NEXT_PLAN_READY" -> if (english) "Your next menu is ready." else "План на следующую неделю готов."
            "PLAN_GENERATION_FAILED" -> if (english) "Review your planning settings." else "Проверьте настройки планирования."
            "FOOD" -> if (english) "Remember to log your meal." else "Не забудьте записать приём пищи."
            "WATER" -> if (english) "You can log any water you drank." else "Можно записать выпитую воду."
            "WEIGH" -> if (english) "Remember to log your weight." else "Не забудьте записать вес."
            "CALORIES_EXCEEDED" -> if (english) "Your daily calorie goal has been exceeded." else "Дневная цель по калориям превышена."
            "CALORIES_UNDER_TARGET" -> if (english) "Check your progress towards today's calorie goal." else "Проверьте прогресс по дневной цели калорий."
            else -> error("Unknown notification template")
        }
        return PushContent("COOKie", body)
    }
    private fun escape(value: String): String = value.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
}

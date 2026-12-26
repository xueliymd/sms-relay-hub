package io.smsrelay.collector

import android.app.Notification
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.Person

/** Converts platform MessagingStyle / legacy extras into pure RcsMessageCore inputs. */
object RcsNotificationParser {
    data class Extracted(
        val candidates: List<RcsMessageCore.RawCandidate>,
        val fallbackTitle: String?,
        val fallbackBodies: List<String?>,
    )

    fun extract(notification: Notification): Extracted {
        val extras = notification.extras ?: Bundle()
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
        val fallbackBodies = mutableListOf<String?>()
        fallbackBodies.add(extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString())
        fallbackBodies.add(extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        runCatching {
            val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            if (!lines.isNullOrEmpty()) fallbackBodies.add(lines.joinToString("\n") { it?.toString().orEmpty() })
        }
        notification.tickerText?.toString()?.let { fallbackBodies.add(it) }

        val styleResult = runCatching {
            val style: NotificationCompat.MessagingStyle? =
                NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
            if (style != null) {
                val userPerson = runCatching { style.user }.getOrNull()
                val list = style.messages.map { msg ->
                    val person = runCatching { msg.person }.getOrNull()
                    RcsMessageCore.RawCandidate(
                        sender = senderFromPerson(person),
                        body = msg.text?.toString(),
                        timestampMs = msg.timestamp,
                        personPresent = person != null,
                        isUserPerson = userPerson != null && person != null && person == userPerson,
                    )
                }
                list to style.conversationTitle?.toString()
            } else {
                null
            }
        }.getOrNull()

        if (styleResult != null && styleResult.first.isNotEmpty()) {
            val styleConversation = styleResult.second
            return Extracted(styleResult.first, title ?: styleConversation, fallbackBodies)
        }

        // Fallback for ROMs that attach EXTRA_MESSAGES bundles without a standard MessagingStyle template.
        val bundleCandidates = ArrayList<RcsMessageCore.RawCandidate>()
        runCatching {
            val rawMessages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            if (rawMessages != null) {
                for (entry in rawMessages) {
                    val bundle = entry as? Bundle ?: continue
                    val text = bundle.getCharSequence("text")?.toString() ?: continue
                    val time = bundle.getLong("time", 0L)
                    var sender: String? = bundle.getCharSequence("sender")?.toString()
                    var personPresent = !sender.isNullOrBlank()
                    if (sender.isNullOrBlank()) {
                        val personBundle = bundle.getBundle("person")
                        if (personBundle != null) {
                            sender = personBundle.getCharSequence("name")?.toString()
                            personPresent = !sender.isNullOrBlank()
                        }
                    }
                    bundleCandidates.add(
                        RcsMessageCore.RawCandidate(
                            sender = sender,
                            body = text,
                            timestampMs = time,
                            personPresent = personPresent,
                            isUserPerson = false,
                        ),
                    )
                }
            }
        }
        return Extracted(bundleCandidates.takeLast(8), title, fallbackBodies)
    }

    private fun senderFromPerson(person: Person?): String? {
        person ?: return null
        val uri = runCatching { person.uri }.getOrNull()?.trim().orEmpty()
        if (uri.startsWith("tel:", ignoreCase = true)) {
            val number = runCatching { android.net.Uri.decode(uri.substring(4)) }.getOrDefault(uri.substring(4))
                .trim()
            if (number.isNotEmpty()) return number
        }
        if (uri.startsWith("sip:", ignoreCase = true)) return uri.take(200)
        return person.name?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    }
}

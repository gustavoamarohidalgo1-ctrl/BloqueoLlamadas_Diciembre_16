package com.gustavo.silenciollamadas

import android.app.Notification
import android.app.Person
import android.os.Build
import android.os.Bundle
import java.util.Locale

/** Call metadata only. Never put the optional Person key or URI into the log or history. */
internal class WhatsAppCaller private constructor(
    val label: String,
    private val key: String?,
    private val uri: String?,
) {
    // Comparing two missing identifiers must never count as a match.
    private fun sameIdentity(other: WhatsAppCaller): Boolean? = when {
        key != null && other.key != null -> key == other.key
        uri != null && other.uri != null -> uri == other.uri
        else -> null
    }

    fun differsFrom(other: WhatsAppCaller): Boolean =
        sameIdentity(other)?.not() ?: (label.isNotEmpty() && other.label.isNotEmpty() && label != other.label)

    fun matchesMissed(other: WhatsAppCaller): Boolean =
        sameIdentity(other) ?: (label.isNotEmpty() && label == other.label)

    /** Fill in missing fields on a partial post, without overwriting the first caller. */
    fun completedBy(other: WhatsAppCaller): WhatsAppCaller {
        if ((label.isNotEmpty() || other.label.isEmpty()) &&
            (key != null || other.key == null) && (uri != null || other.uri == null)
        ) return this
        if (differsFrom(other)) return this
        return WhatsAppCaller(label.ifEmpty { other.label }, key ?: other.key, uri ?: other.uri)
    }

    companion object {
        private const val CALL_PERSON = "android.callPerson"
        private val genericTitles = setOf(
            "whatsapp", "whatsapp business", "llamada", "videollamada", "llamada entrante",
            "videollamada entrante", "llamada perdida", "videollamada perdida", "incoming call",
            "incoming video call", "missed call", "missed video call", "unknown", "desconocido",
        )

        fun from(notification: Notification): WhatsAppCaller {
            val extras = notification.extras ?: Bundle.EMPTY
            val title = runCatching {
                extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            }.getOrDefault("")
            // Never infer a hidden caller's display name from Person or the notification text.
            val label = if (title.lowercase(Locale.ROOT) in genericTitles) "" else title
            // CallStyle provides a dedicated person. A subsequent missed notice may
            // be a plain notification with a single participant. Never pick from a group.
            val person = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    extras.getParcelable(CALL_PERSON, Person::class.java)
                        ?: extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST, Person::class.java)?.singleOrNull()
                } else {
                    @Suppress("DEPRECATION")
                    (extras.getParcelable<android.os.Parcelable>(CALL_PERSON) as? Person)
                        ?: (extras.getParcelableArrayList<android.os.Parcelable>(Notification.EXTRA_PEOPLE_LIST)
                            ?.singleOrNull() as? Person)
                }
            }.getOrNull()
            return WhatsAppCaller(label, person?.key?.takeIf { it.isNotBlank() }, person?.uri?.takeIf { it.isNotBlank() })
        }
    }
}

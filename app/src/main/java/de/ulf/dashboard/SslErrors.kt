package de.ulf.dashboard

import android.net.http.SslError

/** Board-readable reason for a rejected certificate, so a blank page never hides why it did not load. */
object SslErrors {
    fun describe(primaryError: Int): String =
        when (primaryError) {
            SslError.SSL_UNTRUSTED -> "Zertifikat nicht vertrauenswürdig (unbekannte Zertifizierungsstelle, z.B. Proxy mit eigenem Zertifikat)"
            SslError.SSL_EXPIRED -> "Zertifikat abgelaufen"
            SslError.SSL_NOTYETVALID -> "Zertifikat noch nicht gültig - Uhrzeit des Boards prüfen"
            SslError.SSL_DATE_INVALID -> "Zertifikatsdatum ungültig - Uhrzeit des Boards prüfen"
            SslError.SSL_IDMISMATCH -> "Zertifikat passt nicht zum Hostnamen"
            else -> "Zertifikat ungültig"
        }
}

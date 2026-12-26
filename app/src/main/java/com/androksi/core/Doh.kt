package com.androksi.core

import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.regex.Pattern

/**
 * DNS-over-HTTPS resolver used as a last resort when system DNS fails or is
 * polluted. Mirrors the reference implementation's DoH fallback.
 */
object Doh {

    private val PROVIDERS = listOf(
        "https://cloudflare-dns.com/dns-query?name=%s&type=A",
        "https://dns.google/resolve?name=%s&type=A",
    )

    private val IP_IN_ANSWER = Pattern.compile("\"data\"\\s*:\\s*\"(\\d{1,3}(?:\\.\\d{1,3}){3})\"")

    /** Extract the first A-record IPv4 from a DoH JSON response. */
    internal fun parseFirstIp(json: String): String? {
        val m = IP_IN_ANSWER.matcher(json)
        return if (m.find()) m.group(1) else null
    }

    fun resolve(domain: String): String? {
        for (tpl in PROVIDERS) {
            try {
                val conn = (URL(tpl.format(domain)).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4000
                    readTimeout = 4000
                    requestMethod = "GET"
                    setRequestProperty("Accept", "application/dns-json")
                }
                if (conn.responseCode == 200) {
                    val body = conn.inputStream.bufferedReader().use(BufferedReader::readText)
                    conn.disconnect()
                    val ip = parseFirstIp(body)
                    if (ip != null) return ip
                } else {
                    conn.disconnect()
                }
            } catch (_: Exception) {
                // try next provider
            }
        }
        return null
    }
}
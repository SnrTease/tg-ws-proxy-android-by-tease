package com.tgwsproxy.android.links

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Converts blocked Telegram web links (`t.me`, `telegram.me`, `telegram.dog`)
 * into native `tg://` deep links so they open directly inside the Telegram app
 * without hitting the blocked HTTPS web frontend.
 */
object TelegramLinkConverter {
    private val TELEGRAM_HOSTS = setOf(
        "t.me",
        "www.t.me",
        "telegram.me",
        "www.telegram.me",
        "telegram.dog",
        "www.telegram.dog",
    )

    fun isTelegramShortHost(host: String?): Boolean =
        host != null && host.lowercase() in TELEGRAM_HOSTS

    fun toTgUri(rawUrl: String): String? {
        val uri = try {
            URI(rawUrl.trim())
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme == "tg") return rawUrl.trim()
        if (scheme != "http" && scheme != "https") return null
        if (!isTelegramShortHost(uri.host)) return null

        val rawPath = uri.rawPath.orEmpty().trim('/')
        val queryParams = parseQuery(uri.rawQuery)
        if (rawPath.isEmpty()) return null

        val segments = rawPath.split('/').filter { it.isNotEmpty() }.map(::decodePath)
        if (segments.isEmpty()) return null

        val first = segments[0]
        val firstLower = first.lowercase()

        // Invite links: t.me/+HASH or t.me/joinchat/HASH
        if (first.startsWith("+") && first.length > 1) {
            return "tg://join?invite=${encode(first.substring(1))}"
        }
        if (firstLower == "joinchat" && segments.size >= 2) {
            return "tg://join?invite=${encode(segments[1])}"
        }

        // Proxy / SOCKS links
        if (firstLower == "proxy" || firstLower == "socks") {
            val q = uri.rawQuery.orEmpty()
            return if (q.isNotEmpty()) "tg://$firstLower?$q" else "tg://$firstLower"
        }

        // Stickers / Emoji / Chat folders
        if ((firstLower == "addstickers" || firstLower == "addemoji") && segments.size >= 2) {
            return "tg://$firstLower?set=${encode(segments[1])}"
        }
        if (firstLower == "addlist" && segments.size >= 2) {
            return "tg://addlist?slug=${encode(segments[1])}"
        }

        // Share link: t.me/share/url?url=...&text=...
        if (firstLower == "share") {
            val out = ArrayList<String>()
            queryParams["url"]?.let { out.add("url=${encode(it)}") }
            queryParams["text"]?.let { out.add("text=${encode(it)}") }
            return if (out.isNotEmpty()) "tg://msg_url?${out.joinToString("&")}" else null
        }

        // Private channel post: t.me/c/CHANNEL_ID/POST_ID
        if (firstLower == "c" && segments.size >= 3) {
            val out = mutableListOf(
                "channel=${encode(segments[1])}",
                "post=${encode(segments[2])}",
            )
            appendIfPresent(out, queryParams, "thread")
            appendIfPresent(out, queryParams, "comment")
            if ("single" in queryParams) out.add("single")
            return "tg://privatepost?${out.joinToString("&")}"
        }

        // NFT / Boost / Login
        if (firstLower == "nft" && segments.size >= 2) {
            return "tg://nft?slug=${encode(segments[1])}"
        }
        if (firstLower == "boost" && segments.size >= 2) {
            return "tg://resolve?domain=${encode(segments[1])}&boost"
        }
        if (firstLower == "login" && segments.size >= 2) {
            return "tg://login?code=${encode(segments[1])}"
        }

        // Public preview: t.me/s/USERNAME[/POST_ID]
        val domain: String
        val post: String?
        if (firstLower == "s" && segments.size >= 2) {
            domain = segments[1]
            post = segments.getOrNull(2)
        } else if (firstLower == "s") {
            return null
        } else {
            domain = first
            post = segments.getOrNull(1)
        }

        val out = mutableListOf("domain=${encode(domain)}")
        if (post != null && post.all(Char::isDigit)) {
            out.add("post=${encode(post)}")
        }
        for (key in listOf("start", "startapp", "startattach", "attach", "thread", "comment", "text", "voicechat", "livestream", "profile", "appname")) {
            appendIfPresent(out, queryParams, key)
        }
        if ("single" in queryParams) out.add("single")
        if ("boost" in queryParams) out.add("boost")
        return "tg://resolve?${out.joinToString("&")}"
    }

    private fun appendIfPresent(out: MutableList<String>, params: Map<String, String>, key: String) {
        params[key]?.let { out.add("$key=${encode(it)}") }
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (part in rawQuery.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            if (eq < 0) {
                out[decode(part)] = ""
            } else {
                out[decode(part.substring(0, eq))] = decode(part.substring(eq + 1))
            }
        }
        return out
    }

    private fun decodePath(s: String): String = try {
        URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
    } catch (_: Exception) {
        s
    }

    private fun decode(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (_: Exception) {
        s
    }

    private fun encode(s: String): String = try {
        URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    } catch (_: Exception) {
        s
    }
}
